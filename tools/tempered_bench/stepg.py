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

"""Tempered Foundation bench: the remaining constants at f_c = 120 Hz, the later listening-session pairs, the renders.

Run from the repository root, in order:

  python tools/tempered_bench/stepg.py kappa     the median record (B_t120): kappa so shaping at s = 1 costs 3 dB of true peak
                                                 beyond its tier-1 render (the peak-cost ceiling, met there by construction)
  python tools/tempered_bench/stepg.py library   one streamed pass per lossless de-duplicated track: shaping peak cost,
                                                 synthesis band peak P_S, band energies, containment, pitch fidelity, the
                                                 excerpt window; then sigma's constant, H_req(1) for T1 and Full -> out/fit.json
                                                 section "step_g", per track -> out/step_g_tracks.json
  python tools/tempered_bench/stepg.py pairs     excerpt-level engagement on a candidate pool, then 16 + 2 pairs
                                                 -> out/step_g_pairs.json
  python tools/tempered_bench/stepg.py render    the later listening sessions -> C:\\t\\tempered_ab\\sitting2|3\\, keys -> out/

Bench tooling (the bench is an engine): no tests of itself; its readings must be true. Reads D:\\Music read-only and
out/scan.csv (never rescans). No raw streams to disk. One numeric thread per worker, <= 8 workers. Never limited.
"""
from __future__ import annotations

import os

for _v in ("OMP_NUM_THREADS", "OPENBLAS_NUM_THREADS", "MKL_NUM_THREADS"):
    os.environ[_v] = "1"

import argparse  # noqa: E402
import csv  # noqa: E402
import json  # noqa: E402
import math  # noqa: E402
import sys  # noqa: E402
import time  # noqa: E402
from multiprocessing import Pool  # noqa: E402

import numpy as np  # noqa: E402
import soundfile as sf  # noqa: E402
from scipy import signal  # noqa: E402

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from measure import (PUNCH_ATT_FAST, PUNCH_ATT_SLOW, PUNCH_BAND_HZ, PUNCH_E_SLOW_FLOOR, PUNCH_FS_TARGET,  # noqa: E402
                     PUNCH_GATE_DBFS, PUNCH_REL_FAST, PUNCH_REL_SLOW, TAPS, _TP_MATRIX, BAND_CENTRES_HZ, TrackMeter,
                     k_weighting_sos, measure_array)
from render import (BAND_HZ, BANDS, CHUNK, EXCERPT_S, FADE_S, M_DB, OUT, PCM24_MAX, PREROLL_S,  # noqa: E402
                    SAFETY_NET_HEADROOM_DB, _dist, _gated, base_rows, f_corner_of, halve, load_rows, lp1_sos,
                    normalisation_gain, shaper_d, synth, synth_filters)

FIT_JSON = os.path.join(OUT, "fit.json")
TRACKS_JSON = os.path.join(OUT, "step_g_tracks.json")
KAPPA_JSON = os.path.join(OUT, "step_g_kappa.json")
PAIRS_JSON = os.path.join(OUT, "step_g_pairs.json")
SITTING_DIRS = {2: r"C:\t\tempered_ab\sitting2", 3: r"C:\t\tempered_ab\sitting3"}
MAX_WORKERS = 8
FC = 120                       # f_c, fixed after the first listening session
D_MAX = 12.0                   # the shaper clamp (d clipped at 12 dB before k·d·LP)
K3_PEAK_COST_DB = 3.0          # the peak-cost ceiling: shaping at s = 1 on the median record, beyond tier 1's render
ENGAGE_DB = 0.5                # a tier "engages" when it moves the excerpt's B_t120 (fixed reference) by >= 0.5 dB
IMMATERIAL_DB = 0.2            # ... and "does not materially" when it moves it by < 0.2 dB (between: neither)
VOLUME_STEP = -22


def fit_inputs():
    fit = json.load(open(FIT_JSON, encoding="utf-8"))
    v = fit["eta"]["per_corner"][str(FC)]["vs_bt"]
    return fit, float(fit["T"][str(FC)]), (float(v["intercept"]), float(v["slope_per_db"])), float(fit["f_T"]), int(fit["X"])


FIT, T120, ETA_FIT, F_T, X_DB = fit_inputs()
MED_REL = FIT["modern_median_band_levels_re_ref_db"]  # keys "40", "50", "63", "80", ...


def eta120(b):
    return max(ETA_FIT[0] + ETA_FIT[1] * b, 0.05)


def tier1_lift_db(b, s=1.0):
    """Commanded lift at slider s: s·(T120 - B_t120)/η(B_t120), the FIXED-reference η fit at 120 Hz (cuts allowed)."""
    return s * (T120 - b) / eta120(b)


def a_of(lift_db):
    return 10 ** (lift_db / 20) - 1


def band_key(hz):
    return "31.5" if hz == 31.5 else str(int(hz))


def empty_bands(fcorner):
    return [b for b in BAND_HZ if F_T <= b < fcorner]


class TruePeak:
    """The Engine's Annex 2 4x interpolator (measure.TrackMeter's), streamed over (C, N) chunks."""

    def __init__(self, ch):
        self.h = np.zeros((ch, TAPS - 1))
        self.peak = 0.0

    def feed(self, x):
        ext = np.concatenate([self.h, x], axis=1)
        ph = np.lib.stride_tricks.sliding_window_view(ext, TAPS, axis=1) @ _TP_MATRIX
        self.peak = max(self.peak, float(np.max(np.abs(x))), float(np.max(np.abs(ph))))
        self.h = ext[:, -(TAPS - 1):].copy()


class Sos:
    def __init__(self, sos, ch):
        self.sos, self.zi = sos, np.zeros((sos.shape[0], ch, 2))

    def __call__(self, x):
        y, self.zi = signal.sosfilt(self.sos, x, axis=-1, zi=self.zi)
        return y


class SynthStream:
    """render.synth streamed: source band-pass [2 f_T, 2 f_corner·2^(-1/6)], zero-crossing halving (parity carried), post-filter."""

    def __init__(self, fs, ch, fcorner):
        src, post, _ = synth_filters(F_T, fcorner, fs)
        self.src, self.post = Sos(src, ch), Sos(post, ch)
        self.prev = np.zeros(ch)
        self.parity = np.zeros(ch, dtype=np.int64)

    def __call__(self, x):
        b = self.src(x)
        ext = np.concatenate([self.prev[:, None], b], axis=1)
        up = (ext[:, :-1] < 0) & (ext[:, 1:] >= 0)
        cnt = np.cumsum(up, axis=1) + self.parity[:, None]
        h = np.abs(b) * (1.0 - 2.0 * (cnt % 2))
        self.parity = cnt[:, -1] % 2
        self.prev = b[:, -1].copy()
        return b, self.post(h)


def d_and_onsets(path, need_d, need_onsets=True):
    """Decode 1: the scan's onset detector (render.onsets_and_window, exactly) and, when shaping engages, the shaper's
    envelope d at the decimated rate, computed exactly as render.shaper_d does on a whole array."""
    with sf.SoundFile(path) as f:
        fs, ch, nfr = f.samplerate, f.channels, f.frames
        m = TrackMeter(fs, ch)
        bp = Sos(signal.butter(2, list(PUNCH_BAND_HZ), "bandpass", fs=fs, output="sos"), 1)
        dec = max(1, int(round(fs / PUNCH_FS_TARGET)))
        fs_d = fs / dec
        aa = Sos(signal.butter(4, 0.4 * fs_d, fs=fs, output="sos"), 1) if dec > 1 else None
        pieces, c0 = [], 0
        while True:
            c = f.read(CHUNK, dtype="float32", always_2d=True)
            if c.shape[0] == 0:
                break
            x = np.ascontiguousarray(c.T, dtype=np.float64)
            mid = np.mean(x, axis=0, keepdims=True)
            if need_onsets:
                m._punch(m.punch_bp(mid), c0, x.shape[1])
            if need_d:
                pb = bp(mid)
                if aa is not None:
                    pb = aa(pb)
                pieces.append(np.abs(pb[0, (-c0) % dec::dec]))
            c0 += x.shape[1]
    if not need_onsets:
        win = None
    else:
        win = window_of(m, fs, nfr)
    if not need_d:
        return win, None, dec
    return win, *_d_from(pieces, fs_d), dec


def window_of(m, fs, nfr):
    t = np.array(m.onset_index, float) * m.dec / fs
    dur = nfr / fs
    starts = np.arange(0.0, max(dur - EXCERPT_S, 0.0) + 1e-9, 0.25)
    counts = np.searchsorted(t, starts + EXCERPT_S) - np.searchsorted(t, starts)
    best = counts.max()
    cand = starts[counts == best]
    return {"onsets_total": int(t.size), "window_start_s": float(cand[np.argmin(np.abs(cand + EXCERPT_S / 2 - dur / 2))]),
            "window_onsets": int(best), "duration_s": dur}


def _d_from(pieces, fs_d):
    xd = np.concatenate(pieces)
    caf, crf = math.exp(-1 / (PUNCH_ATT_FAST * fs_d)), math.exp(-1 / (PUNCH_REL_FAST * fs_d))
    cas, crs = math.exp(-1 / (PUNCH_ATT_SLOW * fs_d)), math.exp(-1 / (PUNCH_REL_SLOW * fs_d))
    ef_o, es_o = np.empty(xd.size), np.empty(xd.size)
    ef = es = 0.0
    for j, a in enumerate(xd.tolist()):
        c = caf if a > ef else crf
        ef = c * ef + (1 - c) * a
        c = cas if a > es else crs
        es = c * es + (1 - c) * a
        ef_o[j], es_o[j] = ef, es
    d = np.clip(20 * np.log10(np.maximum(ef_o, 1e-9) / np.maximum(es_o, PUNCH_E_SLOW_FLOOR)), 0, D_MAX)
    d[ef_o <= 10 ** (PUNCH_GATE_DBFS / 20)] = 0.0
    c = math.exp(-1 / (0.002 * fs_d))
    return (signal.lfilter([1 - c], [1, -c], d),)


def d_full(d, dec, c0, n):
    return np.interp(np.arange(c0, c0 + n), np.arange(d.size) * dec, d)


def median_record(base):
    med = float(np.median([r["bt120_db"] for r in base]))
    return min(base, key=lambda r: (abs(r["bt120_db"] - med), r["path"])), med


def peaks_on_grid(path, a, ks, d, dec):
    """True peak of x + a·l + k·d·l for every k in ks (k = 0 first: tier 1's own render), streamed. H = 0, no
    normalisation: the peak ratio is scale-free, and the post-stage gain is one scalar."""
    with sf.SoundFile(path) as f:
        fs, ch = f.samplerate, f.channels
        lp = Sos(lp1_sos(FC, fs), ch)
        tps = [TruePeak(ch) for _ in ks]
        c0 = 0
        while True:
            c = f.read(1 << 15, dtype="float32", always_2d=True)
            if c.shape[0] == 0:
                break
            x = np.ascontiguousarray(c.T, dtype=np.float64)
            n = x.shape[1]
            l = lp(x)
            y1 = x + a * l
            dl = d_full(d, dec, c0, n) * l
            for k, tp in zip(ks, tps):
                tp.feed(y1 + k * dl)
            c0 += n
    return [tp.peak for tp in tps]


def cmd_kappa(a):
    base = [r for r in base_rows(load_rows()) if math.isfinite(r["bt120_db"])]
    r, med = median_record(base)
    gap = max(0.0, T120 - r["bt120_db"])
    lift = tier1_lift_db(r["bt120_db"])
    av = a_of(lift)
    t0 = time.perf_counter()
    _, d, dec = d_and_onsets(r["path"], True)
    kgrid = [0.0] + list(np.geomspace(1e-3, 1.0, 49))
    pk = peaks_on_grid(r["path"], av, [gap * k for k in kgrid], d, dec)
    cost = [20 * math.log10(p / pk[0]) for p in pk]
    # first crossing of 3 dB on the grid, then two finer linear grids across that interval, then an exact verification
    j = next(i for i in range(1, len(cost)) if cost[i] >= K3_PEAK_COST_DB)
    lo, hi = kgrid[j - 1], kgrid[j]
    for _ in range(2):
        g = list(np.linspace(lo, hi, 11))
        pg = peaks_on_grid(r["path"], av, [0.0] + [gap * k for k in g], d, dec)
        cg = [20 * math.log10(p / pg[0]) for p in pg[1:]]
        i = next(i for i in range(len(cg)) if cg[i] >= K3_PEAK_COST_DB)
        lo, hi = (g[i - 1], g[i]) if i > 0 else (g[0], g[0])
        clo, chi = (cg[i - 1], cg[i]) if i > 0 else (cg[0], cg[0])
    kappa = lo + (K3_PEAK_COST_DB - clo) / (chi - clo) * (hi - lo) if hi > lo else lo
    p = peaks_on_grid(r["path"], av, [0.0, gap * kappa], d, dec)
    c = 20 * math.log10(p[1] / p[0])
    out = {"median_record": {"path": r["path"], "artist": r["artist"], "title": r["title"], "bt120": r["bt120_db"],
                             "library_median_bt120": med, "gap_db": gap, "tier1_lift_db": lift, "a": av,
                             "tp_tier1_dbtp_at_H0": 20 * math.log10(p[0])},
           "d_max_db": D_MAX, "kappa": kappa, "k_median": gap * kappa, "k_dmax_median": gap * kappa * D_MAX,
           "verified_cost_db": c, "grid": [{"kappa": k, "cost_db": v} for k, v in zip(kgrid, cost)],
           "wall_s": time.perf_counter() - t0,
           "rule": "kappa such that shaping at s = 1 on the median record (B_t120 nearest the library median) costs "
                   "exactly 3 dB of true peak (Annex 2 4x) beyond that record's tier-1 render; K3's peak criterion is "
                   "therefore met at the median BY CONSTRUCTION"}
    json.dump(out, open(KAPPA_JSON, "w", encoding="utf-8"), indent=1, ensure_ascii=False)
    print(f"median record {r['artist']} - {r['title']} (B_t120 {r['bt120_db']:+.3f}, library median {med:+.3f}); gap "
          f"{gap:.3f} dB, tier-1 lift {lift:+.3f} dB; kappa {kappa:.5f} (k {gap * kappa:.5f}, k·d_max {gap * kappa * D_MAX:.4f}); "
          f"verified cost {c:+.3f} dB; {out['wall_s']:.1f} s")
    return 0


def track_job(job):
    """Decode 1 (onsets, d), decode 2 (tier-1 and shaped true peaks; synthesis at σ = 1: P_S, gated band energies on the
    file's own K gate, the LP2_120 cross terms, containment and pitch-fidelity spectra). All streamed."""
    r, kappa = job["row"], job["kappa"]
    path = r["path"]
    b = r["bt120_db"]
    lift = tier1_lift_db(b)
    av = a_of(lift)
    k = max(0.0, T120 - b) * kappa
    fcorner = f_corner_of(r, X_DB)
    adm = fcorner > F_T
    out = {"path": path, "lift_db": lift, "a": av, "k": k, "f_corner": fcorner, "admissible": bool(adm)}
    t0 = time.perf_counter()
    win, d, dec = d_and_onsets(path, k > 0, need_onsets=False)
    if k <= 0 and not adm:
        out["wall_s"] = time.perf_counter() - t0
        return out
    with sf.SoundFile(path) as f:
        fs, ch = f.samplerate, f.channels
        hop = int(fs * 0.1)
        assert int(fs * 0.4) == 4 * hop
        kf = Sos(k_weighting_sos(fs), ch)
        lp = Sos(lp1_sos(FC, fs), ch)
        lp2 = signal.butter(2, FC, fs=fs, output="sos")
        lp2x, lp2y, lp2dl, lp2s = Sos(lp2, ch), Sos(lp2, ch), Sos(lp2, ch), Sos(lp2, ch)
        tp1, tp3 = TruePeak(ch), TruePeak(ch)
        if adm:
            syn = SynthStream(fs, ch, fcorner)
            eb = empty_bands(fcorner)
            bandf = [Sos(signal.butter(3, [c * 10 ** (-1 / 20), c * 10 ** (1 / 20)], "bandpass", fs=fs, output="sos"), ch)
                     for c, nom in zip(BAND_CENTRES_HZ, BAND_HZ) if nom in eb]
            adec = max(1, int(round(fs / PUNCH_FS_TARGET)))
            fs_a = fs / adec
            aa_b = Sos(signal.butter(8, 0.4 * fs_a, fs=fs, output="sos"), 1) if adec > 1 else None
            aa_s = Sos(signal.butter(8, 0.4 * fs_a, fs=fs, output="sos"), 1) if adec > 1 else None
            dec_b, dec_s = [], []
            ps = 0.0
        series, frames, carry = [], [], None
        c0 = 0
        while True:
            c = f.read(CHUNK, dtype="float32", always_2d=True)
            if c.shape[0] == 0:
                break
            x = np.ascontiguousarray(c.T, dtype=np.float64)
            n = x.shape[1]
            l = lp(x)
            y1 = x + av * l
            tp1.feed(y1)
            Ly = lp2y(y1)
            e = [np.sum(kf(x) ** 2, axis=0), np.sum(lp2x(x) ** 2, axis=0), np.sum(Ly ** 2, axis=0)]
            if k > 0:
                dl = d_full(d, dec, c0, n) * l
                tp3.feed(y1 + k * dl)
                Ld = lp2dl(dl)
                e += [np.sum(Ly * Ld, axis=0), np.sum(Ld ** 2, axis=0)]
            else:
                Ld = None
                e += [np.zeros(n), np.zeros(n)]
            if adm:
                bb, s = syn(x)
                ps = max(ps, float(np.max(np.abs(s))))
                Ls = lp2s(s)
                e += [np.sum(Ly * Ls, axis=0), np.sum(Ls ** 2, axis=0),
                      np.sum(Ld * Ls, axis=0) if Ld is not None else np.zeros(n)]
                e += [np.sum(bf(s) ** 2, axis=0) for bf in bandf]
                mb, ms_ = np.mean(bb, axis=0, keepdims=True), np.mean(s, axis=0, keepdims=True)
                if aa_b is not None:
                    mb, ms_ = aa_b(mb), aa_s(ms_)
                off = (-c0) % adec
                dec_b.append(mb[0, off::adec])
                dec_s.append(ms_[0, off::adec])
            e = np.array(e)
            if carry is not None:
                e = np.concatenate([carry, e], axis=1)
            nseg = e.shape[1] // hop
            if nseg:
                series.append(e[:, :nseg * hop].reshape(e.shape[0], nseg, hop).sum(axis=2))
                frames += [hop] * nseg
            carry = e[:, nseg * hop:]
            c0 += n
        if carry is not None and carry.shape[1]:
            series.append(carry.sum(axis=1, keepdims=True))
            frames.append(carry.shape[1])
    S = np.concatenate(series, axis=1)
    g = _gated(S, np.array(frames))
    K = g[0]
    out.update(fs=fs, bt120_x_check=10 * math.log10(g[1] / K), Y1=g[2] / K, C1d=g[3] / K, Dd=g[4] / K,
               tp_tier1=tp1.peak, tp_shaped=tp3.peak if k > 0 else None,
               shaping_peak_cost_db=20 * math.log10(tp3.peak / tp1.peak) if k > 0 else 0.0)
    if adm:
        out.update(C1s=g[5] / K, Ss=g[6] / K, Cds=g[7] / K, P_S=ps,
                   synth_band_re_k={band_key(nom): float(v / K) for nom, v in zip(eb, g[8:8 + len(eb)])})
        out.update(synth_quality(np.concatenate(dec_b), np.concatenate(dec_s), fs_a, fcorner))
    out["wall_s"] = time.perf_counter() - t0
    return out


def synth_quality(bsrc, s, fs_a, fcorner):
    """Two figures. Containment: synthesised energy outside [f_T, f_corner] re the in-band energy (and the part
    above f_corner alone), from 4 s Blackman-Harris segments. Pitch fidelity: per 400 ms block, the share of the
    synthesised in-band energy within ±1/6 octave of half the frequency of the source band's spectral peaks (local
    maxima in [2 f_T, 2 f_corner] within 10 dB of the block's largest, at most 4), energy-weighted over blocks."""
    nseg = int(round(4 * fs_a))
    acc = None
    w = signal.windows.blackmanharris(nseg)
    for i in range(0, s.size - nseg + 1, nseg):
        p = np.abs(np.fft.rfft(s[i:i + nseg] * w)) ** 2
        acc = p if acc is None else acc + p
    res = {}
    if acc is not None:
        f = np.fft.rfftfreq(nseg, 1 / fs_a)
        inb = acc[(f >= F_T) & (f <= fcorner)].sum()
        above, below = acc[f > fcorner].sum(), acc[f < F_T].sum()
        res["containment_db"] = 10 * math.log10((above + below) / inb) if inb > 0 else float("nan")
        res["residue_above_db"] = 10 * math.log10(above / inb) if inb > 0 and above > 0 else float("nan")
    nb = int(round(0.4 * fs_a))
    nfft = 1 << int(math.ceil(math.log2(4 * nb)))
    f = np.fft.rfftfreq(nfft, 1 / fs_a)
    hw = np.hanning(nb)
    inband = (f >= F_T) & (f <= fcorner)
    srcband = np.nonzero((f >= 2 * F_T) & (f <= 2 * fcorner))[0]
    num = den = 0.0
    for i in range(0, s.size - nb + 1, nb):
        S = np.abs(np.fft.rfft(s[i:i + nb] * hw, nfft)) ** 2
        B = np.abs(np.fft.rfft(bsrc[i:i + nb] * hw, nfft)) ** 2
        wgt = S[inband].sum()
        bs = B[srcband]
        if wgt <= 0 or bs.max() <= 0:
            continue
        loc = np.nonzero((bs[1:-1] >= bs[:-2]) & (bs[1:-1] > bs[2:]) & (bs[1:-1] >= 0.1 * bs.max()))[0] + 1
        if loc.size == 0:
            loc = np.array([int(np.argmax(bs))])
        loc = loc[np.argsort(bs[loc])[::-1][:4]]
        mask = np.zeros(f.size, bool)
        for pf in f[srcband[loc]]:
            mask |= (f >= pf / 2 * 2 ** (-1 / 6)) & (f <= pf / 2 * 2 ** (1 / 6))
        num += S[inband & mask].sum()
        den += wgt
    res["pitch_fidelity"] = num / den if den > 0 else float("nan")
    return res


def sigma_ceiling(r, t):
    """σ at which synthesis (s = 1) brings the most constrained empty band in [f_T, f_corner) to the modern median
    record's level at that band (re the track's own L_ref, the 100/125 Hz power mean), assuming the synthesised band
    adds in power to the track's own (uncorrelated)."""
    L = {bk: float(r[f"band{bk}_db"]) for bk in BANDS}
    lref = 10 * math.log10((10 ** (L["100"] / 10) + 10 ** (L["125"] / 10)) / 2)
    sig = []
    for nom in empty_bands(t["f_corner"]):
        bk = band_key(nom)
        E = 10 ** (L[bk.replace(".", "p")] / 10)
        M = 10 ** ((lref + MED_REL[bk]) / 10)
        Sb = t["synth_band_re_k"][bk]
        sig.append(math.sqrt(max(0.0, M - E) / Sb) if Sb > 0 else float("inf"))
    return min(sig) if sig else 0.0


def db_shift(t, k_scale=0.0, sigma=0.0):
    """B_t120 shift (dB, fixed pre-stage reference) of adding shaping (k_scale·k) and/or synthesis (σ) to tier 1."""
    k = k_scale * t["k"]
    e = t["Y1"] + 2 * k * t["C1d"] + k * k * t["Dd"]
    if sigma and t["admissible"]:
        e += 2 * sigma * t["C1s"] + sigma ** 2 * t["Ss"] + 2 * k * sigma * t["Cds"]
    return 10 * math.log10(e / t["Y1"])


def cmd_library(a):
    rows = load_rows()
    base = [r for r in base_rows(rows) if math.isfinite(r["bt120_db"])]
    kap = json.load(open(KAPPA_JSON, encoding="utf-8"))
    kappa = kap["kappa"]
    t0 = time.perf_counter()
    # Decoded: every synthesis-admissible track (P_S, band energies, containment, pitch; their shaping cost too) and a
    # shaping-cost sample of 64 non-admissible shaped tracks at evenly spaced ranks of the gap T - B_t. Every other
    # figure (tier-1 lift, k, H_req(1)'s bound) is analytic from scan.csv and covers all 934.
    light = []
    for r in base:
        b = r["bt120_db"]
        fcn = f_corner_of(r, X_DB)
        light.append({"path": r["path"], "lift_db": tier1_lift_db(b), "a": a_of(tier1_lift_db(b)),
                      "k": max(0.0, T120 - b) * kappa, "f_corner": fcn, "admissible": bool(fcn > F_T), "decoded": False})
    shaped_na = sorted([t for t in light if t["k"] > 0 and not t["admissible"]], key=lambda t: t["k"])
    sample = {shaped_na[int((i + 0.5) / 64 * len(shaped_na))]["path"] for i in range(64)}
    by = {r["path"]: r for r in base}
    todo = [t["path"] for t in light if t["admissible"] or t["path"] in sample]
    jobs = sorted(({"row": by[p], "kappa": kappa} for p in todo), key=lambda j: -j["row"]["duration_s"] * int(j["row"]["fs"]))
    with Pool(min(a.workers, MAX_WORKERS)) as pool:
        dec_res = {t["path"]: t for t in pool.map(track_job, jobs, chunksize=1)}
    wall = time.perf_counter() - t0
    res = []
    for t in light:
        if t["path"] in dec_res:
            t = {**dec_res[t["path"]], "decoded": True, "in_shaping_sample": t["path"] in sample}
        res.append(t)
    # reading truth: the streamed LP2_120 band against the scan's bt120 (same gate, same filter)
    json.dump({"wall_s": wall, "n_decoded": len(dec_res), "tracks": res}, open(TRACKS_JSON + ".raw", "w", encoding="utf-8"),
              indent=0, ensure_ascii=False)
    return finalize(a)


def cmd_constants(a):
    return finalize(a)


def finalize(a):
    """Every constant from the decoded figures (out/step_g_tracks.json.raw); re-runnable without decoding."""
    raw = json.load(open(TRACKS_JSON + ".raw", encoding="utf-8"))
    res, wall, n_dec = raw["tracks"], raw["wall_s"], raw["n_decoded"]
    dec_res = range(n_dec)
    base = [r for r in base_rows(load_rows()) if math.isfinite(r["bt120_db"])]
    by = {r["path"]: r for r in base}
    kap = json.load(open(KAPPA_JSON, encoding="utf-8"))
    kappa = kap["kappa"]
    chk = [abs(t["bt120_x_check"] - by[t["path"]]["bt120_db"]) for t in res if "bt120_x_check" in t]
    # sigma's constant
    adm = [t for t in res if t["admissible"]]
    for t in adm:
        t["sigma_ceiling"] = sigma_ceiling(by[t["path"]], t)
        span = t["f_corner"] - F_T
        t["varsigma_t"] = t["sigma_ceiling"] / span
    vs = [t["varsigma_t"] for t in adm]
    # The strict letter (one constant, no track ever above the modern median level) is ς = min ς_t: recorded, NOT used,
    # because one outlier sets it ~10x under the median and synthesis then moves nothing. Used: the
    # clamped σ: ς = the median ς_t, σ_t = min(s·(f_corner - f_T)·ς,
    # s·σ_ceiling_t), so synthesis at s = 1 brings the empty band AT MOST to the modern median level on every track,
    # and exactly to it on the median admissible track and on every track the clamp holds.
    varsigma_strict = min(vs)
    varsigma = float(np.median(vs))
    for t in res:
        if t["admissible"]:
            t["sigma_unclamped"] = (t["f_corner"] - F_T) * varsigma
            t["sigma"] = min(t["sigma_unclamped"], t["sigma_ceiling"])
            t["sigma_clamped"] = t["sigma_unclamped"] > t["sigma_ceiling"]
            t["synth_shift_strict_db"] = db_shift(t, 0.0, (t["f_corner"] - F_T) * varsigma_strict)
        else:
            t["sigma"] = 0.0
        dec_ = "Y1" in t
        t["synth_shift_db"] = db_shift(t, 0.0, t["sigma"]) if t["admissible"] else 0.0
        t["shape_shift_db"] = (db_shift(t, 1.0, 0.0) if t["k"] > 0 else 0.0) if dec_ else (0.0 if t["k"] <= 0 else None)
        t["full_shift_db"] = db_shift(t, 1.0, t["sigma"]) if dec_ else None
    # H_req(1): per-track triangle bound at s = 1, 95% coverage (5th percentile), m = 1 dB PROVISIONAL
    h1, hf, h1c, hfc = [], [], [], []
    for t in res:
        r = by[t["path"]]
        pf, pl = 10 ** (r["tp_dbtp"] / 20), 10 ** (r[f"p_low{FC}_dbfs"] / 20)
        b1 = pf + abs(t["a"]) * pl
        bf = b1 + t["k"] * D_MAX * pl + t["sigma"] * t.get("P_S", 0.0)
        g, _ = normalisation_gain(r["lufs"], r["tp_dbtp"])
        t["H1_db"], t["Hfull_db"] = -(20 * math.log10(b1) + M_DB), -(20 * math.log10(bf) + M_DB)
        h1.append(t["H1_db"]); hf.append(t["Hfull_db"])
        h1c.append(t["H1_db"] - max(g, 0.0)); hfc.append(t["Hfull_db"] - max(g, 0.0))
    H = {"T1": float(np.percentile(h1, 5)), "Full": float(np.percentile(hf, 5)),
         "T1_chain": float(np.percentile(h1c, 5)), "Full_chain": float(np.percentile(hfc, 5)),
         "T1_median_track": float(np.median(h1)), "Full_median_track": float(np.median(hf))}
    shp = [t for t in res if t["k"] > 0 and t["decoded"]]
    costs = [t["shaping_peak_cost_db"] for t in shp]
    pctl = lambda v, q: float(np.percentile(v, q))
    def eng(key, pop):
        v = [t[key] for t in pop]
        return {"n": len(v), "n_ge_engage": sum(1 for x in v if x >= ENGAGE_DB),
                "n_lt_immaterial": sum(1 for x in v if x < IMMATERIAL_DB),
                "n_between": sum(1 for x in v if IMMATERIAL_DB <= x < ENGAGE_DB)}
    # cost at the records sitting at the 75th and 95th percentile of the gap (the shaper scales with T - B_t)
    gaps = sorted(shp, key=lambda t: t["k"])
    at_q = {f"p{q}": {"bt120": by[gaps[int(q / 100 * (len(gaps) - 1))]["path"]]["bt120_db"],
                      "cost_db": gaps[int(q / 100 * (len(gaps) - 1))]["shaping_peak_cost_db"]} for q in (50, 75, 95)}
    lifts = [t["lift_db"] for t in res]
    step_g = {
        "what": "Step G (2026-11-10): constants at f_c = 120 Hz for Sittings 2-3 (tier 1; tier 2 synthesis; tier 3 "
                "shaping steered by B_t per F5 (b)); H_req(1) per condition",
        "f_c": FC, "T120": T120, "eta120_fit": {"intercept": ETA_FIT[0], "slope_per_db": ETA_FIT[1]},
        "tier1": {"rule": "lift_t = s·(T120 - B_t120)/η(B_t120), η the fixed-reference fit at 120 Hz; cuts allowed",
                  "lift_db_at_s1": _dist(lifts), "n_cut": sum(1 for v in lifts if v < 0)},
        "tier2": {"f_T": F_T, "X": X_DB, "post_filter": "as built (render.synth_filters: elliptic band-pass, passband "
                  "[f_T, f_corner·2^-1/6] 0.5 dB ripple, 60 dB stopband from f_corner and below f_T/√2)",
                  "n_admissible": len(adm), "varsigma": varsigma, "varsigma_strict_letter_unused": varsigma_strict,
                  "n_sigma_clamped": sum(1 for t in adm if t["sigma_clamped"]),
                  "strict_letter_engagement_whole_file_admissible": eng("synth_shift_strict_db", adm),
                  "strict_letter_synth_shift_db_dist": _dist([t["synth_shift_strict_db"] for t in adm]),
                  "varsigma_rule": "σ_t = min(s·(f_corner - f_T)·ς, s·σ_ceiling_t); σ_ceiling_t = the σ at which synthesis "
                                   "brings the most constrained empty band in [f_T, f_corner) to the modern median record's "
                                   "level there; ς = median over admissible tracks of σ_ceiling_t/(f_corner - f_T). The "
                                   "strict single-constant letter (ς = min, no clamp) is recorded as unused",
                  "varsigma_t_dist": _dist(vs), "binding_track": min(adm, key=lambda t: t["varsigma_t"])["path"],
                  "sigma_dist": _dist([t["sigma"] for t in adm]),
                  "P_S_dbfs_dist": _dist([20 * math.log10(t["P_S"]) for t in adm if t["P_S"] > 0]),
                  "sigmaP_S_dbfs_dist": _dist([20 * math.log10(t["sigma"] * t["P_S"]) for t in adm if t["P_S"] > 0 and t["sigma"] > 0]),
                  "containment_db_dist": _dist([t["containment_db"] for t in adm]),
                  "residue_above_db_dist": _dist([t["residue_above_db"] for t in adm]),
                  "pitch_fidelity_dist": _dist([t["pitch_fidelity"] for t in adm]),
                  "share_containment_le_m40": sum(1 for t in adm if t["containment_db"] <= -40) / len(adm),
                  "share_residue_above_le_m40": sum(1 for t in adm if t["residue_above_db"] <= -40) / len(adm),
                  "share_pitch_ge_0p5": sum(1 for t in adm if t["pitch_fidelity"] >= 0.5) / len(adm),
                  "share_pitch_ge_0p8": sum(1 for t in adm if t["pitch_fidelity"] >= 0.8) / len(adm),
                  "synth_shift_db_dist": _dist([t["synth_shift_db"] for t in adm]),
                  "engagement_whole_file_admissible": eng("synth_shift_db", adm)},
        "tier3": {"rule": "k_t = s·max(0, T120 - B_t120)·κ; live envelope d(t) = the fast/slow low-band excess "
                          "(render.shaper_d), clamped at d_max", "d_max_db": D_MAX, "kappa": kappa,
                  "kappa_record": kap["median_record"], "verified_median_cost_db": kap["verified_cost_db"],
                  "declaration": "K3's peak criterion (<= 3 dB beyond tier 1 at the median record) is met at the median "
                                 "BY CONSTRUCTION: κ was chosen to make that cost exactly 3 dB",
                  "n_shaped": len(shp), "peak_cost_db_dist": _dist(costs),
                  "peak_cost_db_p50_p75_p95": [pctl(costs, 50), pctl(costs, 75), pctl(costs, 95)],
                  "peak_cost_at_gap_quantile_records": at_q,
                  "share_cost_gt_3db": sum(1 for v in costs if v > 3) / len(costs),
                  "shape_shift_db_dist": _dist([t["shape_shift_db"] for t in shp]),
                  "engagement_whole_file_decoded_shaped": eng("shape_shift_db", shp),
                  "n_shaped_library": sum(1 for t in res if t["k"] > 0),
                  "cost_population": "all decoded shaped tracks: the admissible ones plus the 64-track gap-spread sample"},
        "H_req1": {**H, "m_db": M_DB, "rule": "per-track triangle bound at s = 1: P_full + (|a| + k·d_max)·P_low120 + "
                   "σ·P_S, -(20 log10 + m); 5th percentile = 95% coverage; '_chain' also subtracts the positive part of "
                   "the post-stage normalisation gain; PROVISIONAL with m",
                   "U_H_eff_db": SAFETY_NET_HEADROOM_DB,
                   "level_gap_U_minus_T1_db": SAFETY_NET_HEADROOM_DB - H["T1"],
                   "level_gap_U_minus_Full_db": SAFETY_NET_HEADROOM_DB - H["Full"]},
        "engage_thresholds_db": {"engages": ENGAGE_DB, "immaterial_below": IMMATERIAL_DB,
                                 "metric": "B_t120 shift of the tier added to tier 1, against the fixed pre-stage K reference"},
        "reading_truth_bt120_stream_vs_scan_max_abs_db": max(chk), "wall_s": wall, "n_tracks": len(res),
        "n_decoded": len(dec_res),
    }
    fit = json.load(open(FIT_JSON, encoding="utf-8"))
    fit["step_g"] = step_g
    json.dump(fit, open(FIT_JSON, "w", encoding="utf-8"), indent=1, ensure_ascii=False)
    json.dump(res, open(TRACKS_JSON, "w", encoding="utf-8"), indent=0, ensure_ascii=False)
    print(json.dumps({k: v for k, v in step_g.items() if k not in ("tier2", "tier3")}, indent=1, ensure_ascii=False))
    t2 = {k: v for k, v in step_g["tier2"].items() if not k.endswith("rule")}
    print(json.dumps(t2, indent=1, ensure_ascii=False))
    print(json.dumps(step_g["tier3"], indent=1, ensure_ascii=False))
    return 0


def read_excerpt(path, start):
    with sf.SoundFile(path) as f:
        fs = f.samplerate
        pre = min(PREROLL_S, start)
        f.seek(int(round((start - pre) * fs)))
        x = f.read(int(round((pre + EXCERPT_S) * fs)), dtype="float32", always_2d=True).astype(np.float64)
    return x, fs, int(round(pre * fs))


def bt120_fixed(xin, y, fs, npre):
    """B_t120 of y (from npre on) against xin's K-weighted reference and gate (the excerpt as measured, pre-stage)."""
    hop = int(fs * 0.1)
    lp2 = signal.butter(2, FC, fs=fs, output="sos")
    kx = signal.sosfilt(k_weighting_sos(fs), xin, axis=0)[npre:]
    ly = signal.sosfilt(lp2, y, axis=0)[npre:]
    e = np.vstack([np.sum(kx ** 2, axis=1), np.sum(ly ** 2, axis=1)])
    nseg = e.shape[1] // hop
    seg = e[:, :nseg * hop].reshape(2, nseg, hop).sum(axis=2)
    g = _gated(seg, np.full(nseg, hop))
    return 10 * math.log10(g[1] / g[0])


def cap_factor(t, r, H, g, a, k, sigma):
    """The per-track cap at s = 1 (the triangle bound, the chain form with g+): the cap REDUCES the stage's lift,
    never limits. With several tiers it scales the slider for the track (all tiers together); with tier 1 alone this is
    render.per_track_cap's reduction of a. Returns (factor in [0, 1], binds)."""
    pf, pl = 10 ** (r["tp_dbtp"] / 20), 10 ** (r[f"p_low{FC}_dbfs"] / 20)
    room = 10 ** (-(M_DB + H + max(g, 0.0)) / 20) - pf
    need = abs(a) * pl + k * D_MAX * pl + sigma * t.get("P_S", 0.0)
    if need <= room:
        return 1.0, False
    return max(room, 0.0) / need, True


def render_excerpt(job):
    """One (track, condition) excerpt in the product's order: H_eff, then the stage, then the normalisation gain taken
    from the file as measured (boost refusal mirrored); 10 ms half-cosine edge fades; never limited."""
    r, t, cond, start, H = job["row"], job["t"], job["cond"], job["start"], job["H"]
    x, fs, npre = read_excerpt(r["path"], start)
    xin = x * 10 ** (H / 20)
    g, refused = normalisation_gain(r["lufs"], r["tp_dbtp"])
    a = t["a"] if cond in ("T1", "Full") else 0.0
    k = t["k"] if cond == "Full" else 0.0
    sigma = t["sigma"] if cond == "Full" else 0.0
    fac, binds = cap_factor(t, r, H, g, a, k, sigma) if cond != "U" else (1.0, False)
    a, k, sigma = a * fac, k * fac, sigma * fac
    if cond == "U":
        ystage = xin
    else:
        fcorner = t["f_corner"] if sigma > 0 else None
        ystage = stage_exact(xin, fs, a, k, sigma, fcorner)
    amounts = {}
    if cond != "U":
        y1 = xin + a * signal.sosfilt(lp1_sos(FC, fs), xin, axis=0)
        b0 = bt120_fixed(xin, xin, fs, npre)
        b1 = bt120_fixed(xin, y1, fs, npre)
        amounts["tier1_shift_db"] = b1 - b0
        if cond == "Full":
            yk = y1 + k * shaper_d(xin, fs, D_MAX)[:, None] * signal.sosfilt(lp1_sos(FC, fs), xin, axis=0) if k > 0 else y1
            ys = y1 + sigma * synth(xin, fs, F_T, t["f_corner"]) if sigma > 0 else y1
            amounts["shaping_shift_db"] = bt120_fixed(xin, yk, fs, npre) - b1 if k > 0 else 0.0
            amounts["synthesis_shift_db"] = bt120_fixed(xin, ys, fs, npre) - b1 if sigma > 0 else 0.0
            amounts["full_shift_db"] = bt120_fixed(xin, ystage, fs, npre) - b1
    xin_e, ys_e = xin[npre:], ystage[npre:]
    y = ys_e * 10 ** (g / 20)
    nf = int(FADE_S * fs)
    ramp = 0.5 - 0.5 * np.cos(np.pi * np.arange(nf) / nf)
    y[:nf] *= ramp[:, None]
    y[-nf:] *= ramp[::-1, None]
    before, after = measure_array(xin_e, fs), measure_array(ys_e, fs)
    peak = float(np.max(np.abs(y)))
    clipped = int(np.sum(np.abs(y) > PCM24_MAX))
    final = measure_array(y, fs)
    pick = lambda m: {"lufs": m["lufs"], "bt120": m["bt120_db"], "bt100": m["bt100_db"], "bt80": m["bt80_db"]}
    log = {"path": r["path"], "cond": cond, "fs": fs, "window_start_s": start, "H_eff_db": H, "norm_gain_db": g,
           "boost_refused": refused, "a": a, "k": k, "sigma": sigma, "cap_factor": fac, "cap_binds": binds,
           "f_corner": t["f_corner"], "amounts_fixed_ref_db": amounts,
           "excerpt_before_stage": pick(before), "excerpt_after_stage": pick(after),
           "final_lufs": final["lufs"], "final_tp_dbtp": final["tp_dbtp"],
           "final_sample_peak_dbfs": 20 * math.log10(peak), "clipped_samples": clipped}
    if job.get("write"):
        for p in job["write"]:
            sf.write(p, y, fs, subtype="PCM_24", format="FLAC")
        log["bytes"] = [os.path.getsize(p) for p in job["write"]]
    return log


def stage_exact(x, fs, a, k, sigma, fcorner):
    """render.stage at f_c = 120 Hz with d_max = 12 (the shelf, the shaper, synthesis), unchanged."""
    from render import stage
    return stage(x, fs, FC, a, k, D_MAX, sigma, F_T if fcorner else None, fcorner)


NAMED = {"kokomo": "01 - Kokomo.flac", "teenage": "Katy Perry_Teenage Dream_01_Teenage Dream.flac",
         "ybwm_tv": "06. You Belong With Me (Taylor’s Version).flac",
         "ybwm_fearless": "Taylor Swift_Fearless_12_You Belong With Me.flac",
         "game_of_love": "1715. Santana Ft. Michelle Branch - The Game Of Love [2002].flac"}


def coarse_genre(g):
    g = (g or "").casefold()
    if not g.strip():
        return "unknown"
    if "rock" in g:
        return "rock"
    if any(w in g for w in ("dance", "house", "electr", "lectronique", "elektro", "trance", "edm", "techno", "garage",
                            "drum", "disco", "energy")):
        return "electronic"
    if any(w in g for w in ("ambient", "lounge", "downtempo", "chill", "balearic", "jazz", "easy")):
        return "chill"
    if "pop" in g or "top 40" in g:
        return "pop"
    if "soundtrack" in g:
        return "soundtrack"
    if any(w in g for w in ("r&b", "rnb", "soul", "hip", "rap")):
        return "urban"
    return "other"


def cmd_pairs(a):
    rows = load_rows()
    base = [r for r in base_rows(rows) if math.isfinite(r["bt120_db"])]
    by = {r["path"]: r for r in base}
    tracks = {t["path"]: t for t in json.load(open(TRACKS_JSON, encoding="utf-8"))}
    fit = json.load(open(FIT_JSON, encoding="utf-8"))
    H = fit["step_g"]["H_req1"]
    s1 = {e["path"] for e in json.load(open(os.path.join(OUT, "sitting1_key.json"), encoding="utf-8"))["tracks"]}
    named = {}
    for key, fn in NAMED.items():
        c = [p for p in by if os.path.basename(p) == fn]
        assert c, key
        named[key] = sorted(c)[0]
    # candidate pool for excerpt-level engagement (excerpts are what is heard): every admissible track with σ > 0 and
    # no material whole-file shaping (synthesis-only candidates), every shaped track with no synthesis (shaping-only
    # candidates, the 60 largest whole-file shaping shifts), the thinnest and bassiest 12 per coarse genre, 12 middle
    # controls, and the named tracks.
    pool = set(named.values())
    syn_c = [t for t in tracks.values() if t["admissible"] and t["sigma"] > 0 and t["shape_shift_db"] < ENGAGE_DB]
    pool |= {t["path"] for t in syn_c}
    shp_c = sorted([t for t in tracks.values() if t["k"] > 0 and not t["admissible"]], key=lambda t: -t["k"])[:60]
    pool |= {t["path"] for t in shp_c}
    for gname in ("pop", "rock", "electronic", "soundtrack", "chill"):
        mem = sorted([r for r in base if coarse_genre(r["genre"]) == gname and r["duration_s"] >= 60], key=lambda r: r["bt120_db"])
        pool |= {r["path"] for r in mem[:12] + mem[-12:]}
    med = float(np.median([r["bt120_db"] for r in base]))
    pool |= {r["path"] for r in sorted(base, key=lambda r: abs(r["bt120_db"] - med))[:12]}
    pool = sorted(p for p in pool if by[p]["duration_s"] >= 60)
    t0 = time.perf_counter()
    with Pool(min(a.workers, MAX_WORKERS)) as pool_:
        wins = dict(zip(pool, pool_.starmap(d_and_onsets, [(p, False, True) for p in pool], chunksize=1)))
        wins = {p: w[0] for p, w in wins.items()}
        jobs = [{"row": by[p], "t": tracks[p], "cond": "Full", "start": wins[p]["window_start_s"], "H": H["Full"]}
                for p in pool]
        logs = pool_.map(render_excerpt, jobs, chunksize=1)
    wall = time.perf_counter() - t0
    ex = {l["path"]: l for l in logs}
    clipped = [l["path"] for l in logs if l["clipped_samples"]]

    def eng(p):
        am = ex[p]["amounts_fixed_ref_db"]
        return am["synthesis_shift_db"], am["shaping_shift_db"]

    def cls(p):
        s, k = eng(p)
        return {"syn": s >= ENGAGE_DB, "syn_imm": s < IMMATERIAL_DB, "shp": k >= ENGAGE_DB, "shp_imm": k < IMMATERIAL_DB}

    def pair_kind(p, q):
        A, B = cls(p), cls(q)
        if (A["syn"] or B["syn"]) and A["shp_imm"] and B["shp_imm"]:
            return "synthesis_only"
        if (A["shp"] or B["shp"]) and A["syn_imm"] and B["syn_imm"]:
            return "shaping_only"
        if (A["syn"] or B["syn"]) and (A["shp"] or B["shp"]):
            return "both (Full evidence only)"
        return "neither tier 2 nor 3"

    used = set()
    pairs = []

    def add(p, q, role):
        pairs.append({"A": p, "B": q, "role": role, "kind": pair_kind(p, q)})
        used.update({p, q})

    add(named["kokomo"], named["teenage"], "named: Kokomo vs Teenage Dream")
    add(named["ybwm_fearless"], named["ybwm_tv"], "named: YBWM Fearless file vs Taylor's Version")
    add(named["game_of_love"], named["ybwm_fearless"], "named: The Game of Love vs YBWM Fearless file")
    fresh = lambda p: p not in s1 and p not in used

    def best_partner(p, cands, prefer_genre=True):
        g = coarse_genre(by[p]["genre"])
        cs = [q for q in cands if q != p and fresh(q)]
        if prefer_genre:
            same = [q for q in cs if coarse_genre(by[q]["genre"]) == g and g != "unknown"]
            cs = same or cs
        return max(cs, key=lambda q: abs(by[q]["bt120_db"] - by[p]["bt120_db"])) if cs else None

    # synthesis-only: an engaging synthesis side, partnered with the most different track (B_t120) on which neither
    # tier 2 nor tier 3 moves anything material, both sides with immaterial shaping
    syn_side = sorted([p for p in ex if cls(p)["syn"] and cls(p)["shp_imm"] and fresh(p)], key=lambda p: -eng(p)[0])
    quiet = [p for p in ex if cls(p)["shp_imm"] and cls(p)["syn_imm"]]
    n_syn = 0
    for p in syn_side:
        if n_syn >= 4 or not fresh(p):
            continue
        q = best_partner(p, quiet + [s for s in syn_side if s != p])
        if q is None:
            continue
        add(p, q, "synthesis-only")
        n_syn += 1
    if n_syn < 4:  # supply of fresh synthesis-only tracks exhausted: admit first-session tracks on the synthesis side
        for p in sorted([p for p in ex if cls(p)["syn"] and cls(p)["shp_imm"] and p not in used], key=lambda p: -eng(p)[0]):
            if n_syn >= 4:
                break
            q = best_partner(p, quiet)
            if q is None:
                continue
            add(p, q, "synthesis-only (synthesis side heard in Sitting 1)")
            n_syn += 1
    shp_side = sorted([p for p in ex if cls(p)["shp"] and cls(p)["syn_imm"] and fresh(p)], key=lambda p: -eng(p)[1])
    calm = [p for p in ex if cls(p)["syn_imm"]]
    n_shp = 0
    for p in shp_side:
        if n_shp >= 4 or not fresh(p):
            continue
        q = best_partner(p, calm)
        if q is None:
            continue
        add(p, q, "shaping-only")
        n_shp += 1
    # thinnest vs bassiest at matched coarse genre, then middle controls, to 16
    n_rest = 16 - len(pairs)
    n_thin = max(0, n_rest - 2)
    for gname in ("pop", "rock", "electronic", "soundtrack", "chill"):
        if n_thin <= 0:
            break
        mem = sorted([p for p in ex if coarse_genre(by[p]["genre"]) == gname and fresh(p)], key=lambda p: by[p]["bt120_db"])
        if len(mem) >= 2:
            add(mem[0], mem[-1], f"thinnest vs bassiest, {gname}")
            n_thin -= 1
    mids = sorted([p for p in ex if fresh(p)], key=lambda p: abs(by[p]["bt120_db"] - med))
    while len(pairs) < 16 and len(mids) >= 2:
        p = mids.pop(0)
        q = next(q for q in mids if coarse_genre(by[q]["genre"]) == coarse_genre(by[p]["genre"])) if any(
            coarse_genre(by[q]["genre"]) == coarse_genre(by[p]["genre"]) for q in mids) else mids[0]
        mids.remove(q)
        add(p, q, "middle control")
    # null pairs: one track both sides; one thin record where every tier works, one middle record
    full_eng = sorted([p for p in ex if fresh(p) and cls(p)["syn"] and cls(p)["shp"]], key=lambda p: by[p]["bt120_db"])
    nul1 = full_eng[0] if full_eng else sorted([p for p in ex if fresh(p)], key=lambda p: by[p]["bt120_db"])[0]
    pairs.append({"A": nul1, "B": nul1, "role": "null (one track both sides)", "kind": pair_kind(nul1, nul1)}); used.add(nul1)
    nul2 = next(p for p in mids if fresh(p))
    pairs.append({"A": nul2, "B": nul2, "role": "null (one track both sides)", "kind": pair_kind(nul2, nul2)}); used.add(nul2)
    rng = np.random.default_rng(20261111)
    for pr in pairs:  # A/B order: named pairs as named; others random (fixed for both sittings)
        if not pr["role"].startswith("named") and rng.random() < 0.5 and pr["A"] != pr["B"]:
            pr["A"], pr["B"] = pr["B"], pr["A"]
        for side in ("A", "B"):
            p = pr[side]
            pr[side + "_info"] = {"artist": by[p]["artist"], "title": by[p]["title"], "year": by[p]["year"],
                                  "genre": by[p]["genre"], "coarse": coarse_genre(by[p]["genre"]), "bt120": by[p]["bt120_db"],
                                  "f_corner": tracks[p]["f_corner"], "lift_db": tracks[p]["lift_db"],
                                  "excerpt_synth_shift_db": eng(p)[0], "excerpt_shape_shift_db": eng(p)[1],
                                  "in_sitting1": p in s1}
    kinds = [p["kind"] for p in pairs[:16]]
    pool_cls = [cls(p) for p in ex]
    out = {"what": "Step G pair selection", "pool_size": len(ex), "pool_wall_s": wall, "pool_clipped": clipped,
           "engage_thresholds_db": {"engages": ENGAGE_DB, "immaterial_below": IMMATERIAL_DB},
           "pool_counts": {"synthesis_engages": sum(c["syn"] for c in pool_cls), "shaping_engages": sum(c["shp"] for c in pool_cls),
                           "both_engage": sum(c["syn"] and c["shp"] for c in pool_cls),
                           "synthesis_only_tracks": sum(c["syn"] and c["shp_imm"] for c in pool_cls),
                           "shaping_only_tracks": sum(c["shp"] and c["syn_imm"] for c in pool_cls)},
           "exclusive_pairs": {"synthesis_only": kinds.count("synthesis_only"), "shaping_only": kinds.count("shaping_only"),
                               "both": kinds.count("both (Full evidence only)")},
           "n_tracks_in_sitting1": sum(1 for p in used if p in s1),
           "pairs": pairs, "windows": {p: wins[p] for p in sorted(used)}, "pool_excerpts": logs}
    json.dump(out, open(PAIRS_JSON, "w", encoding="utf-8"), indent=1, ensure_ascii=False)
    for i, pr in enumerate(pairs):
        A, B = pr["A_info"], pr["B_info"]
        print(f"{i + 1:2d} [{pr['kind']}] {pr['role']}: {A['artist']} - {A['title']} ({A['bt120']:+.2f}, syn {A['excerpt_synth_shift_db']:.2f}, "
              f"shp {A['excerpt_shape_shift_db']:.2f}) | {B['artist']} - {B['title']} ({B['bt120']:+.2f}, syn {B['excerpt_synth_shift_db']:.2f}, "
              f"shp {B['excerpt_shape_shift_db']:.2f})")
    print(json.dumps({k: out[k] for k in ("pool_size", "pool_wall_s", "pool_clipped", "pool_counts", "exclusive_pairs",
                                          "n_tracks_in_sitting1")}, indent=1))
    return 1 if clipped else 0


CONDS = ("U", "T1", "Full")


def cmd_render(a):
    rows = load_rows()
    by = {r["path"]: r for r in base_rows(rows)}
    tracks = {t["path"]: t for t in json.load(open(TRACKS_JSON, encoding="utf-8"))}
    H = json.load(open(FIT_JSON, encoding="utf-8"))["step_g"]["H_req1"]
    Hc = {"U": SAFETY_NET_HEADROOM_DB, "T1": H["T1"], "Full": H["Full"]}
    sel = json.load(open(PAIRS_JSON, encoding="utf-8"))
    pairs = sel["pairs"]
    assert len(pairs) == 18
    items = [(i, c) for i in range(len(pairs)) for c in CONDS]
    plans = {}
    for sit, seed in ((2, 20261112), (3, 20261113)):
        rng = np.random.default_rng(seed)
        while True:  # items of one pair at least 3 apart
            order = [items[j] for j in rng.permutation(len(items))]
            pos = {}
            for n, (i, _) in enumerate(order):
                pos.setdefault(i, []).append(n)
            if all(min(np.diff(v)) >= 3 for v in pos.values()):
                break
        plans[sit] = {"seed": seed, "order": order, "labels": [f"{sit}-{n + 1:02d}" for n in range(len(order))]}
    for d in SITTING_DIRS.values():
        os.makedirs(d, exist_ok=True)
    # one render per (track, condition); written to every file that carries it in both sittings
    writes = {}
    for sit, pl in plans.items():
        for lab, (i, c) in zip(pl["labels"], pl["order"]):
            for slot, side in ((1, "A"), (2, "B")):
                writes.setdefault((pairs[i][side], c), []).append(os.path.join(SITTING_DIRS[sit], f"{lab}_{slot}.flac"))
    jobs = [{"row": by[p], "t": tracks[p], "cond": c, "start": sel["windows"][p]["window_start_s"], "H": Hc[c], "write": w}
            for (p, c), w in writes.items()]
    t0 = time.perf_counter()
    with Pool(min(a.workers, MAX_WORKERS)) as pool:
        logs = pool.map(render_excerpt, jobs, chunksize=1)
    wall = time.perf_counter() - t0
    L = {(l["path"], l["cond"]): l for l in logs}
    clipped = [(l["path"], l["cond"], l["clipped_samples"]) for l in logs if l["clipped_samples"]]
    for sit, pl in plans.items():
        d = SITTING_DIRS[sit]
        with open(os.path.join(d, "ratings.csv"), "w", newline="", encoding="utf-8") as fh:
            w = csv.writer(fh)
            w.writerow(["volume_step", "", "", ""])
            w.writerow(["label", "alike_1_to_5", "artefact_y_n", "notes"])
            for lab in pl["labels"]:
                w.writerow([lab, "", "", ""])
        with open(os.path.join(d, "instructions.txt"), "w", encoding="utf-8") as fh:
            fh.write(
                f"Sitting {sit}: how alike the low ends hit. There are {len(pl['labels'])} items, {pl['labels'][0]} to "
                f"{pl['labels'][-1]}. Each item is two 20-second excerpts, played one straight after the other: first "
                f"<label>_1.flac, then <label>_2.flac. Play the items in order, each once through.\n\n"
                "For each item, rate in the alike_1_to_5 column of ratings.csv how alike the two excerpts' low ends hit: "
                "1 = they hit entirely differently, 5 = they hit the same. Judge the low end only, not the songs, the "
                "vocals or the overall loudness. If either excerpt carries an artefact (a click, a buzz, a smear, a wrong "
                "note, a pumping or anything that sounds made rather than recorded), write y in artefact_y_n, otherwise n, "
                "and say what you heard in notes.\n\n"
                f"Use the same volume step as Sitting 1: {VOLUME_STEP}. Write it on the sheet's first line (volume_step) "
                "and do not change it during the sitting. Play in the Engine under BIT_PERFECT, so the files reach the DAC "
                "untouched. Some items are quieter than others; that is part of the test, do not adjust the volume.\n")
        key = {"what": f"Sitting {sit} key. Not to be read until the sheet is in.", "shuffle_seed": pl["seed"],
               "conditions": {"U": f"H_eff {Hc['U']:+.3f} dB (safety net), no stage",
                              "T1": f"H_eff {Hc['T1']:+.3f} dB (library H_req(1) for T1), shelf only",
                              "Full": f"H_eff {Hc['Full']:+.3f} dB (library H_req(1) for Full), shelf + synthesis + shaping"},
               "items": {}}
        for lab, (i, c) in zip(pl["labels"], pl["order"]):
            pr = pairs[i]
            key["items"][lab] = {"pair_index": i, "role": pr["role"], "kind": pr["kind"], "condition": c,
                                 "A": pr["A"], "B": pr["B"], "files": [f"{lab}_1.flac", f"{lab}_2.flac"],
                                 "A_log": L[(pr["A"], c)], "B_log": L[(pr["B"], c)]}
        key["pairs"] = pairs
        json.dump(key, open(os.path.join(OUT, f"sitting{sit}_key.json"), "w", encoding="utf-8"), indent=1, ensure_ascii=False)
    sizes = {sit: sum(os.path.getsize(os.path.join(SITTING_DIRS[sit], f)) for f in os.listdir(SITTING_DIRS[sit])) for sit in plans}
    summ = {"renders": len(logs), "wall_s": wall, "sizes_mib": {s: v / 2 ** 20 for s, v in sizes.items()},
            "clipped": clipped, "boost_refused": sorted({l["path"] for l in logs if l["boost_refused"]}),
            "cap_binds": [(l["path"], l["cond"], l["cap_factor"]) for l in logs if l["cap_binds"]],
            "final_lufs_by_cond": {c: _dist([l["final_lufs"] for l in logs if l["cond"] == c]) for c in CONDS},
            "final_peak_dbfs_max_by_cond": {c: max(l["final_sample_peak_dbfs"] for l in logs if l["cond"] == c) for c in CONDS}}
    json.dump(summ, open(os.path.join(OUT, "step_g_render_summary.json"), "w", encoding="utf-8"), indent=1, ensure_ascii=False)
    print(json.dumps(summ, indent=1, ensure_ascii=False))
    return 1 if clipped else 0


def main():
    sys.stdout.reconfigure(encoding="utf-8")
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--workers", type=int, default=MAX_WORKERS)
    sub = ap.add_subparsers(dest="cmd", required=True)
    for c in ("kappa", "library", "constants", "pairs", "render"):
        sub.add_parser(c)
    a = ap.parse_args()
    if a.workers > MAX_WORKERS:
        ap.error(f"--workers is capped at {MAX_WORKERS}")
    return {"kappa": cmd_kappa, "library": cmd_library, "constants": cmd_constants, "pairs": cmd_pairs, "render": cmd_render}[a.cmd](a) or 0


if __name__ == "__main__":
    sys.exit(main())
