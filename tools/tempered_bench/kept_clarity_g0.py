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

"""NOTE: this bench models the law as FIRST proposed (true-peak `P_high`, a stored-peak bound route); the law as built (no hold, bound 2g*P_full, `P_high` a sample-peak marker) differs.

The bench of the proposed upper-band law.

Run from the repository root (about 4 minutes, 8 workers):

  python -I -X utf8 tools/tempered_bench/kept_clarity_g0.py [--measure-only]

--measure-only writes no audio and no key: the figures only (out/kept_clarity_g0.json).

For each track, at notch 10, tier 2 off:
  1. renders the proposed law  y = H_t·(x + a·LP1(x) + k·d·LP1(x) + g·HP1(x)),  1 + g = sqrt(E0),  HP1 first order at F_H,
     E0 the K-weighted gated energy of tiers 1 and 3 re the dry file (MEASURED here, where the product models it);
  2. measures P_high (the true peak of HP1(x)) and prices both peak routes;
  3. writes a blind trio (the proposed law, the second-order series shelf, today's behaviour) and a
     dry reference, each as the product would play it (normalisation to -18 LUFS plus the give-back, boosts capped at the
     file's true peak), to C:\\t\\listen\\kept_clarity_g0\\ with a sealed key.

Approximations, as in the earlier scratch renders: the shelf products c and d are ungated whole-track sums; credits come
from measured loudness. Reads D:\\Music and C:\\t\\listen\\in read-only; writes only the output folder and out/.
"""
from __future__ import annotations

import csv
import json
import math
import os
import random
import sys
from multiprocessing import Pool

import numpy as np
import soundfile as sf
from scipy import signal

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, HERE)
from measure import measure_array  # noqa: E402
from render import lp1_sos  # noqa: E402
import g1_bench  # noqa: E402
import g3b_golden  # noqa: E402

OUT = "C:/t/listen/kept_clarity_g0"
LISTEN_IN = "C:/t/listen/in"
NOTCH, FULL_TARGET, FC, F_H = 10, 1.7527, 120.0, 3000.0
A_MAX = 10 ** (12 / 20) - 1
COST = 10 ** (3.0 * NOTCH / 10 / 20) - 1
DELTA_D = 20 * math.log10(1.01)
TARGET_LUFS = -18.0
START_S, LEN_S, FADE_S = 60.0, 40.0, 0.010
BANDS = {"lowmid_200_500": (200, 500), "mid_500_2k": (500, 2000), "pres_2k_5k": (2000, 5000),
         "air_5k_16k": (5000, 16000), "highs_2k_16k": (2000, 16000)}

WAVS = {"alesso": "02.wav", "smoke_mood": "03.wav", "katrina": "05.wav", "arcadia": "07.wav"}
LIBRARY = {
    "ybwm_taylors_version": "06. You Belong With Me (Taylor\u2019s Version).flac",
    "ybwm_fearless": "Taylor Swift_Fearless_12_You Belong With Me.flac",
    "corrs_so_young": "14. The Corrs - So Young [1998].flac",
    "corrs_breathless": "01 - Breathless.flac",
    "corrs_summer_sunshine": "The Corrs - 10 - Summer Sunshine.flac",
    "bsb_i_want_it_that_way": "Backstreet Boys - Millennium - 02 - I Want It That Way.flac",
    "accidentally_in_love": "01. Counting Crows - Accidentally in Love.flac",
    "mr_brightside": "01-02 Mr. Brightside.flac",
    "dancing_in_the_moonlight": "20. Toploader - Dancing in the Moonlight.flac",
    "all_star": "01 - All Star.flac",
}


def lin(v):
    return 10 ** (v / 20)


def db(v):
    return 20 * math.log10(v)


def cookbook_high_shelf(f0, gain_db, fs, q=0.7071):
    A = 10 ** (gain_db / 40)
    w = 2 * math.pi * f0 / fs
    al, cs, sq = math.sin(w) / (2 * q), math.cos(w), math.sqrt(A)
    a0 = (A + 1) - (A - 1) * cs + 2 * sq * al
    b = [A * ((A + 1) + (A - 1) * cs + 2 * sq * al), -2 * A * ((A - 1) + (A + 1) * cs), A * ((A + 1) + (A - 1) * cs - 2 * sq * al)]
    a = [a0, 2 * ((A - 1) - (A + 1) * cs), (A + 1) - (A - 1) * cs - 2 * sq * al]
    return np.array(b) / a0, np.array(a) / a0


def band_db(v, fs, lo, hi):
    sos = signal.butter(4, (lo, hi), "bandpass", fs=fs, output="sos")
    return 10 * math.log10(float(np.mean(signal.sosfilt(sos, v, axis=0) ** 2)))


def work(job):
    tid, path, labels, measure_only = job
    x, fs = sf.read(path, dtype="float64")
    m = measure_array(x, fs)
    bt, lufs, tp = m["bt120_db"], m["lufs"], m["tp_dbtp"]
    want = FULL_TARGET - (10 - NOTCH) - bt
    if want <= 0:
        return tid, None, {"track": tid, "identity": "AT_OR_ABOVE_TARGET"}
    l = signal.sosfilt(lp1_sos(FC, fs), x, axis=0)
    b2 = signal.butter(2, FC, fs=fs, output="sos")
    bx, bl = signal.sosfilt(b2, x, axis=0), signal.sosfilt(b2, l, axis=0)
    exx = float(np.sum(bx * bx))
    c, d = float(np.sum(bx * bl)) / exx, float(np.sum(bl * bl)) / exx
    R = 10 ** (want / 10)
    a = min((R - 1) / (c + math.sqrt(c * c + d * (R - 1))), A_MAX)
    shape = g3b_golden.production_d(x, fs)[:, None] * l
    hp = signal.sosfilt(signal.butter(1, F_H, "highpass", fs=fs, output="sos"), x, axis=0)
    p_full, p_low, p_shape, p_high = g1_bench.tp4(x), g1_bench.tp4(l), g1_bench.tp4(shape), g1_bench.tp4(hp)
    k = COST * p_full / p_shape
    y0 = x + a * l + k * shape                                  # tiers 1 and 3, before H_t
    e0_db = measure_array(y0, fs)["lufs"] - lufs                # 10·log10(E0), measured
    g = lin(e0_db) - 1.0                                        # 1 + g = sqrt(E0)
    b0 = p_full + a * p_low + k * (p_shape + DELTA_D * p_low)
    h_now = min(1.0, p_full / b0)
    h_stored = min(1.0, p_full / (b0 + g * p_high))
    h_free = min(1.0, p_full / (b0 + 2.0 * g * p_full))
    y1 = y0 + g * hp                                            # the proposed law, before H_t
    e1_db = measure_array(y1, fs)["lufs"] - lufs
    norm = TARGET_LUFS - lufs

    def played(net_db):                                         # normalisation + give-back, boost capped at the file's true peak
        want_db = norm + max(0.0, -net_db)
        return (min(want_db, -tp), want_db > -tp) if want_db > 0 else (want_db, False)

    g_now, cap_now = played(e0_db + db(h_now))
    g_new, cap_new = played(e1_db + db(h_stored))
    g_free, cap_free = played(e1_db + db(h_free))
    variants = {"NOW": (h_now * y0, g_now), "PARALLEL1": (h_stored * y1, g_new)}
    if not measure_only:
        bb, aa = cookbook_high_shelf(F_H, e0_db, fs)
        y_old = signal.lfilter(bb, aa, h_now * y0, axis=0)
        variants["SERIES2"] = (y_old, played(measure_array(y_old, fs)["lufs"] - lufs)[0])

    s0, n, nf = int(START_S * fs), int(LEN_S * fs), int(FADE_S * fs)
    win = np.ones(n)
    ramp = 0.5 - 0.5 * np.cos(np.pi * np.arange(nf) / nf)
    win[:nf], win[-nf:] = ramp, ramp[::-1]
    dry = x[s0:s0 + n] * lin(norm) * win[:, None]
    if not measure_only:
        sf.write(os.path.join(OUT, f"{tid}_DRY.wav"), dry.astype(np.float32), fs, subtype="FLOAT")
    dry_lufs = measure_array(dry, fs)["lufs"]
    dry_bands = {b: band_db(dry, fs, *r) for b, r in BANDS.items()}
    key, heard = {}, {}
    for label, (tag, (y, gain)) in zip(labels, variants.items()):
        seg = y[s0:s0 + n] * lin(gain) * win[:, None]
        if not measure_only:
            sf.write(os.path.join(OUT, f"{tid}_{label}.wav"), seg.astype(np.float32), fs, subtype="FLOAT")
        key[label] = tag
        heard[tag] = {"loudness_re_dry": round(measure_array(seg, fs)["lufs"] - dry_lufs, 2),
                      **{b: round(band_db(seg, fs, *r) - dry_bands[b], 2) for b, r in BANDS.items()},
                      "whole_track_peak": round(float(np.max(np.abs(y))) * lin(gain), 3)}
    row = {
        "track": tid, "fs": fs, "lift_db": round(db(1 + a), 2), "deficit_E0_db": round(e0_db, 2), "g": round(g, 3),
        "comp_own_loudness_db": round(e1_db - e0_db, 2),
        "P_high_re_P_full": round(p_high / p_full, 3),
        "H_now_db": round(db(h_now), 2), "H_stored_db": round(db(h_stored), 2), "H_scanfree_db": round(db(h_free), 2),
        "bound_slack_stored_db": round(db((b0 + g * p_high) / g1_bench.tp4(y1)), 2),
        "bound_slack_now_db": round(db(b0 / g1_bench.tp4(y0)), 2),
        "cap_binds": {"now": cap_now, "stored": cap_new, "scanfree": cap_free},
        "scanfree_level_shortfall_db": round(g_new + db(h_stored) - (g_free + db(h_free)), 2),
        # the upper band's final level re dry at the shelf's top (never above 0)
        "I4_top_re_dry_db": round(db(h_stored) + db(1 + g) + g_new - norm, 2),
        "heard": heard,
    }
    return tid, key, row


def main():
    measure_only = "--measure-only" in sys.argv
    if not measure_only:
        os.makedirs(OUT, exist_ok=True)
    paths = {t: os.path.join(LISTEN_IN, w) for t, w in WAVS.items()}
    by_base = {}
    for r in csv.DictReader(open(os.path.join(HERE, "out", "scan.csv"), encoding="utf-8")):
        by_base.setdefault(os.path.basename(r["path"]), r["path"])
    paths.update({t: by_base[b] for t, b in LIBRARY.items()})
    rng = random.Random(2026111505)
    jobs = []
    for tid in sorted(paths):
        labels = ["A", "B", "C"]
        rng.shuffle(labels)
        jobs.append((tid, paths[tid], labels, measure_only))
    with Pool(8) as pool:
        results = pool.map(work, jobs, chunksize=1)
    key = {tid: k for tid, k, _ in results if k}
    rows = [row for _, _, row in results]
    if not measure_only:
        with open(os.path.join(OUT, "key_do_not_open_until_heard.json"), "w") as f:
            json.dump(key, f, indent=2)
    with open(os.path.join(HERE, "out", "kept_clarity_g0.json"), "w") as f:
        json.dump(rows, f, indent=2)
    for row in rows:
        print(json.dumps({k: v for k, v in row.items() if k != "heard"}))
        for tag, v in row.get("heard", {}).items():
            print("    ", tag.ljust(9), v)


if __name__ == "__main__":
    main()
