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

"""Basshead's Coda golden vectors: the stage's FOUR-term output from rest, by an
independent whole-array scipy reference, on closed-form synthetic signals only.

    python -I -X utf8 tools/tempered_bench/coda_g2_golden.py app/src/test/resources/tempered/coda_g2_golden_vectors.json

The stage form (from rest, so no fade and no gate):

    y = H·(x + σ·post(halve(I, Q)) + (a + k·d(t))·LP1(x) + g·HP1(x))

with the first three terms exactly the declared production rules of `g3b_golden.stage_production` (the reference of the stage's
tiers 1 to 3, reused, not re-derived), and `HP1` the first-order high-pass at f_h = 3000 Hz, `scipy.signal.butter(1, f_h,
'highpass', fs=fs)` (the bilinear design `ButterworthDesign.highPass(1, ...)` mirrors; the same call `coda_g1_golden.py` uses), applied per
channel from rest, seeded with the first sample (the stage's from-rest prehistory held at `x[0]`). `a`, σ, `k` and `g` are given per case (the resolver's job is proven elsewhere; here they are chosen to exercise every
term at once), `H = P_full / B` so the output sits inside the file's own peak, with the bound

    B = P_full + |a|·P_low + T2 + k·P_shape + T4,

T2 as `g3b_golden.t2_bound_term` (its same-rate form; the golden runs at the file's own rate), and T4 = `2·g·P_full` at EVERY session rate (`‖h‖₁ < 2`; the stored
`P_high` is recorded in the fixture but no longer enters the bound; here it is the 4x true peak of `HP1(x)`, a reference figure only, where the product's row keeps a SAMPLE peak as a presence marker).

Each case: the output sampled every `stride` frames (both channels), the whole output's RMS and 4× true peak, the input's P_full, P_low, P_A,
P_shape and P_high, and the bound pieces.
"""
import json
import math
import os
import sys

import numpy as np
from scipy import signal

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, HERE)

import g1_golden as g1  # noqa: E402
import g3b_golden as g3b  # noqa: E402
from render import lp1_sos  # noqa: E402
import phase_halver as ph  # noqa: E402

F_H = 3000.0

CASES = [
    {"fs": 44100, "corner_hz": 50, "seconds": 2.0, "tones": [[82, 0.3], [97, 0.2], [500, 0.1], [5000, 0.2], [9000, 0.08]],
     "hits": [0.25, 0.8, 1.4], "f0": 48.0, "decay": 0.06, "level": 0.4, "a": 0.9, "sigma": 1.2, "cost_db": 3.0, "g": 0.45},
    {"fs": 48000, "corner_hz": 63, "seconds": 2.0, "tones": [[90, 0.25], [130, 0.15], [1000, 0.1], [4000, 0.15], [12000, 0.1]],
     "hits": [0.3, 0.9, 1.5], "f0": 55.0, "decay": 0.08, "level": 0.5, "a": 1.2, "sigma": 0.8, "cost_db": 3.0, "g": 0.6},
    {"fs": 48000, "corner_hz": 80, "seconds": 1.5, "tones": [[100, 0.2], [125, 0.2], [1500, 0.1], [7000, 0.2]],
     "hits": [0.2, 0.8], "f0": 52.0, "decay": 0.05, "level": 0.45, "a": 0.5, "sigma": 1.0, "cost_db": 1.5, "g": 0.3},
    {"fs": 96000, "corner_hz": 100, "seconds": 1.5, "tones": [[85, 0.2], [150, 0.25], [190, 0.1], [2000, 0.1], [6000, 0.15], [20000, 0.08]],
     "hits": [0.2, 0.7, 1.2], "f0": 60.0, "decay": 0.07, "level": 0.45, "a": 1.8, "sigma": 0.5, "cost_db": 1.5, "g": 0.5},
]


def hp1_sos(fs):
    return signal.butter(1, F_H, btype="highpass", fs=fs, output="sos")


def stage_vectors():
    out = []
    for cse in CASES:
        fs, corner = cse["fs"], cse["corner_hz"]
        x = g3b.kick_and_tones(fs, cse["seconds"], cse["tones"], cse["hits"], cse["f0"], cse["decay"], cse["level"])
        p_full = g1.true_peak(x)
        lp1 = signal.sosfilt(lp1_sos(g3b.F_C, fs), x, axis=0)
        p_low = g1.true_peak(lp1)
        hp_sos = hp1_sos(fs)
        # The stage seeds the term's filter at a from-rest reset with the first sample (prehistory held at x[0]): the steady state for a constant.
        zi = signal.sosfilt_zi(hp_sos)[:, :, None] * x[0][None, None, :]
        hp = signal.sosfilt(hp_sos, x, axis=0, zi=zi)[0]
        p_high = g1.true_peak(hp)
        _, _, shaping, p_a = g3b.stage_production(x, fs, corner, cse["a"], cse["sigma"], 0.0)
        p_shape = g1.true_peak(shaping)
        k = (10 ** (cse["cost_db"] / 20) - 1) * p_full / p_shape
        y3, _, _, _ = g3b.stage_production(x, fs, corner, cse["a"], cse["sigma"], k)
        y_raw = y3 + cse["g"] * hp
        l1 = ph.impulse_l1(ph.post_sos(corner, fs), fs, 6.0)
        t4 = 2.0 * cse["g"] * p_full
        bound = (p_full + abs(cse["a"]) * p_low + g3b.t2_bound_term(cse["sigma"], l1, p_a, p_full) + k * p_shape + t4)
        h = min(1.0, p_full / bound)
        y = (h * y_raw).astype(np.float32).astype(np.float64)
        stride = max(1, x.shape[0] // 400)
        out.append({**cse, "channels": 2, "k": k, "headroom": h, "stride": stride,
                    "p_full": p_full, "p_low": p_low, "p_a": p_a, "p_shape": p_shape, "p_high": p_high, "l1_norm": l1,
                    "t4_term": t4, "bound": bound, "out_sampled": y[::stride].tolist(),
                    "out_rms": float(np.sqrt(np.mean(y ** 2))), "out_true_peak": g1.true_peak(y),
                    "hp_only_rms": float(np.sqrt(np.mean((cse["g"] * h * hp) ** 2)))})
    return out


def main(path):
    doc = {"what": __doc__.strip().splitlines()[0], "scipy": __import__("scipy").__version__, "numpy": np.__version__,
           "stage": stage_vectors()}
    for s in doc["stage"]:
        print("stage", s["fs"], s["corner_hz"], "a %.3f sigma %.3f k %.4f g %.3f H %.4f" % (s["a"], s["sigma"], s["k"], s["g"], s["headroom"]),
              "P_full %.4f P_high %.4f T4 %.4f B %.4f peak %.4f" % (s["p_full"], s["p_high"], s["t4_term"], s["bound"], s["out_true_peak"]))
    os.makedirs(os.path.dirname(os.path.abspath(path)), exist_ok=True)
    with open(path, "w", encoding="utf-8") as f:
        json.dump(doc, f, indent=None, allow_nan=False)
        f.write("\n")


if __name__ == "__main__":
    main(sys.argv[1])
