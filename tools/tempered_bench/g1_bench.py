# Vox Machina
# Copyright (C) 2026 MagosVox
#
# This file is part of Vox Machina. Vox Machina is free software: you can
# redistribute it and/or modify it under the terms of the GNU General
# Public License, version 3 only, as published by the Free Software
# Foundation, with the additional terms and the additional permission in
# ADDITIONAL-TERMS.md.
#
# Vox Machina is distributed WITHOUT ANY WARRANTY; without even the implied
# warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the
# GNU General Public License for more details.
#
# SPDX-License-Identifier: GPL-3.0-only

"""Tier 1 bench: tier 1's bound against the true output peak, on a
spread of the library (read-only), and the bound's ε against rate conversion and the continuous peak.

Per track (picked at evenly spaced ranks of B_t120 over the de-duplicated lossless base, `render.py`'s
`pick_spread`), with tier 1 at full slider (s = 1: lift = (T − B_t)/η dB, a = 10^(lift/20) − 1, y = x + a·LP1(x)):
- streamed over the whole track at the source rate: P_full = TP4(x), P_low = TP4(LP1 x), and the output's TP4(y);
- the bound B = P_full + |a|·P_low, its slack 20·log10(B / TP4(y)), and the GIVE-AWAY: how much lower the track plays
  under H_t = min(1, P_full/B) than under the oracle min(1, P_full/TP4(y)), in dB;
- on a 20 s excerpt centred on the output's peak (2 s of filter warm-up before it):
  - continuous: the 16x-oversampled peak of y against B (ε_cont, positive when it exceeds the bound);
  - rate: x resampled (scipy resample_poly) to the other rate family at the same multiple and to 768/705.6 kHz,
    the stage run there with LP1 designed there, and TP4 of that output against the source-rate B (ε_rate).

Usage: python g1_bench.py <out.json> [--n 40] [--workers 6]
"""
from __future__ import annotations

import argparse
import json
import math
import os
import time
from fractions import Fraction
from multiprocessing import Pool

import numpy as np
import soundfile as sf
from scipy import signal

from measure import TRUE_PEAK_PHASES
from render import base_rows, load_rows, pick_spread

T_DB, ETA0, ETA1, F_C = -0.844, 0.8415, 0.0129, 120.0
CHUNK = 1 << 17
EXCERPT_S, WARMUP_S = 20.0, 2.0
MAX_WORKERS = 8


class StreamTP:
    """4x true peak over a stream, 12-sample history from silence, per channel."""

    def __init__(self, ch):
        self.hist = np.zeros((ch, 11))
        self.peak = 0.0
        self.where = 0  # frame index of the running peak

    def feed(self, y, c0):  # y: (C, N)
        ext = np.concatenate([self.hist, y], axis=1)
        win = np.lib.stride_tricks.sliding_window_view(ext, 12, axis=1)
        ph = np.abs(win @ TRUE_PEAK_PHASES[:, ::-1].T)  # (C, N, 4)
        m = np.maximum(np.abs(y), ph.max(axis=2)).max(axis=0)
        i = int(np.argmax(m))
        if m[i] > self.peak:
            self.peak, self.where = float(m[i]), c0 + i
        self.hist = ext[:, -11:].copy()


def tp4(y):  # y: (N, C)
    t = StreamTP(y.shape[1])
    t.feed(np.ascontiguousarray(y.T), 0)
    return t.peak


def lift_a(bt):
    lift = (T_DB - bt) / (ETA0 + ETA1 * bt)
    return lift, 10 ** (lift / 20) - 1


def db(v):
    return 20 * math.log10(max(v, 1e-12))


def stage(x, fs, a):
    return x + a * signal.sosfilt(signal.butter(1, F_C, fs=fs, output="sos"), x, axis=0)


def other_family(fs):
    return fs * 48000 // 44100 if fs % 44100 == 0 else fs * 44100 // 48000


def top_rate(fs):
    return 705600 if fs % 44100 == 0 else 768000


def bench_track(job):
    path, bt = job
    t0 = time.perf_counter()
    lift, a = lift_a(bt)
    with sf.SoundFile(path) as f:
        fs, ch, frames = f.samplerate, f.channels, f.frames
        sos = signal.butter(1, F_C, fs=fs, output="sos")
        zi = np.zeros((1, ch, 2))
        tx, tl, ty = StreamTP(ch), StreamTP(ch), StreamTP(ch)
        c0 = 0
        while True:
            chunk = f.read(CHUNK, dtype="float32", always_2d=True)
            if chunk.shape[0] == 0:
                break
            x = np.ascontiguousarray(chunk.T, dtype=np.float64)
            l, zi = signal.sosfilt(sos, x, axis=-1, zi=zi)
            tx.feed(x, c0); tl.feed(l, c0); ty.feed(x + a * l, c0)
            c0 += x.shape[1]
        p_full, p_low, p_out = tx.peak, tl.peak, ty.peak
        B = p_full + abs(a) * p_low
        h_t = min(1.0, p_full / B)
        h_oracle = min(1.0, p_full / p_out)
        # excerpt around the output peak
        half = int(EXCERPT_S * fs / 2)
        start = max(0, ty.where - half - int(WARMUP_S * fs))
        stop = min(frames, ty.where + half)
        f.seek(start)
        xe = f.read(stop - start, dtype="float32", always_2d=True).astype(np.float64)
    warm = min(int(WARMUP_S * fs), ty.where - start)
    ye = stage(xe, fs, a)[warm:]
    cont = float(np.max(np.abs(signal.resample_poly(ye, 16, 1, axis=0))))
    cont_dry = float(np.max(np.abs(signal.resample_poly(xe[warm:], 16, 1, axis=0))))
    rates, rates_dry = {}, {}
    for r in (other_family(fs), top_rate(fs)):
        q = Fraction(r, fs)
        xr = signal.resample_poly(xe, q.numerator, q.denominator, axis=0)
        wr = int(round(warm * r / fs))
        rates[str(r)] = db(tp4(stage(xr, r, a)[wr:])) - db(B)
        rates_dry[str(r)] = db(tp4(xr[wr:])) - db(p_full)
    return {
        "path": path, "fs": fs, "channels": ch, "duration_s": frames / fs, "bt120_db": bt, "lift_db": lift, "a": a,
        "p_full_dbtp": db(p_full), "p_low_dbtp": db(p_low), "p_out_dbtp": db(p_out), "bound_dbtp": db(B),
        "slack_db": db(B) - db(p_out), "h_t_db": db(h_t), "give_away_db": db(h_oracle) - db(h_t),
        "eps_cont_db": db(cont) - db(B), "eps_rate_db": rates,
        # The dry track's own excess by the same measure: the 4x meter's P_full under-reads its continuous and
        # rate-converted peaks too, and every downstream ceiling already lives with that.
        "dry_cont_db": db(cont_dry) - db(p_full), "dry_rate_db": rates_dry,
        "stage_cont_db": (db(cont) - db(B)) - max(0.0, db(cont_dry) - db(p_full)),
        "stage_rate_db": {k: rates[k] - max(0.0, rates_dry[k]) for k in rates}, "wall_s": time.perf_counter() - t0,
    }


def dist(v):
    v = np.asarray(v)
    return {"n": int(v.size), "min": float(v.min()), "p5": float(np.percentile(v, 5)), "p50": float(np.median(v)),
            "p95": float(np.percentile(v, 95)), "max": float(v.max())}


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("out")
    ap.add_argument("--n", type=int, default=40)
    ap.add_argument("--workers", type=int, default=6)
    a = ap.parse_args()
    base = [r for r in base_rows(load_rows()) if math.isfinite(r["bt120_db"])]
    picks = pick_spread(base, a.n, "bt120_db")
    t0 = time.perf_counter()
    with Pool(max(1, min(a.workers, MAX_WORKERS))) as pool:
        res = pool.map(bench_track, [(r["path"], r["bt120_db"]) for r in picks], chunksize=1)
    wall = time.perf_counter() - t0
    eps_rate = [v for r in res for v in r["eps_rate_db"].values()]
    summary = {
        "what": "Tempered Foundation bench: tier 1 at s = 1 (tools/tempered_bench/g1_bench.py)",
        "tracks": len(res), "wall_s": wall, "lift_db": dist([r["lift_db"] for r in res]),
        "slack_db": dist([r["slack_db"] for r in res]), "h_t_db": dist([r["h_t_db"] for r in res]),
        "give_away_db": dist([r["give_away_db"] for r in res]), "eps_cont_db": dist([r["eps_cont_db"] for r in res]),
        "eps_rate_db": dist(eps_rate),
        "dry_cont_db": dist([r["dry_cont_db"] for r in res]),
        "dry_rate_db": dist([v for r in res for v in r["dry_rate_db"].values()]),
        "stage_cont_db": dist([r["stage_cont_db"] for r in res]),
        "stage_rate_db": dist([v for r in res for v in r["stage_rate_db"].values()]),
        "p_full_over_p_low_db": dist([r["p_full_dbtp"] - r["p_low_dbtp"] for r in res]),
        "per_track": res,
    }
    with open(a.out, "w", encoding="utf-8") as f:
        json.dump(summary, f, indent=1)
    for k in ("lift_db", "slack_db", "h_t_db", "give_away_db", "eps_cont_db", "eps_rate_db", "dry_cont_db",
              "dry_rate_db", "stage_cont_db", "stage_rate_db", "p_full_over_p_low_db"):
        print(k, {kk: round(vv, 4) for kk, vv in summary[k].items()})
    print("wall_s", round(wall, 1))


if __name__ == "__main__":
    main()
