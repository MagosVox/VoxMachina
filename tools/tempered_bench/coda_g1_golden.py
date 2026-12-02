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

"""Basshead's Coda golden vectors: the five upper-band scan figures of the scan, by an
independent whole-array scipy reference, on closed-form synthetic signals only.

    python -I -X utf8 tools/tempered_bench/coda_g1_golden.py app/src/test/resources/tempered/coda_g1_golden_vectors.json

The upper band is `HP1`, the first-order high-pass at `f_h` = 3000 Hz (`scipy.signal.butter(1, f_h, 'highpass', fs=fs)`,
the bilinear design `ButterworthDesign.highPass(1, ...)` mirrors), applied per channel from rest, with, over the
loudness gate's final block set (`g3a_golden.gate_final_set`, the set `g1_golden.reference` forms) and re the dry `K0`
(the gated mean-square of the K-weighted signal), `K` the BS.1770 weighting, `LP1` the production shelf's one-pole
low-pass at 120 Hz and `s = d(t)·LP1(x)` the shaping at k = 1 (`d` the production follower of `g3b_golden.production_d`):
- `upper_peak_dbtp`: the plain SAMPLE peak of `HP1(x)` over channels and samples, dB (the row's "upper band measured" marker, not a true peak and not a bound;
  measured on every pass, present when no
  block survived the gate; floored at 1e-12 linear);
- `upper_loudness_cross`        = <K(x)·K(HP1 x)> / K0
- `upper_shelf_loudness_cross`  = <K(LP1 x)·K(HP1 x)> / K0
- `upper_shaping_loudness_cross`= <K(s)·K(HP1 x)> / K0
- `upper_loudness_power`        = <K(HP1 x)²> / K0
  (each channel-summed per sample, then block-averaged over the gated blocks; null when no block survived the gate).

Each vector also carries `base`, `g1_golden.reference`'s figures of the same signal (the pre-existing scalars), so the
Kotlin test can show the new series leaves them where the independent reference puts them.

Sections:
- "vectors": rates 44.1, 48 and 96 kHz; a signal with its energy between 120 Hz and 3 kHz (`mid_heavy_44k`, and the
  mono `between_corners_48k` concentrated between the two corners, where `Re(LP1*·HP1) < 0`), one above 3 kHz
  (`high_heavy_48k`), one with a tone at the corner itself (`corner_tone_96k`), a gated one and a faint one (the empty
  gate: the peak is measured, the four products are null).
- "nyquist": rates whose Nyquist is at or below the corner (6 kHz: exactly at; 4 kHz: below); `base` only (the five
  upper figures are absent by construction).
"""
from __future__ import annotations

import json
import math
import os
import sys

import numpy as np
from scipy import signal

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, HERE)

import g1_golden as g1  # noqa: E402
import g3a_golden as g3a  # noqa: E402
import g3b_golden as g3b  # noqa: E402
from measure import k_weighting_sos  # noqa: E402
from render import lp1_sos  # noqa: E402

F_H = 3000.0

SIGNALS = [
    {"name": "mid_heavy_44k", "fs": 44100, "channels": 2, "envelope": "steady",
     "tones": [[60, 0.1], [100, 0.1], [250, 0.25], [800, 0.25], [2000, 0.2]]},
    {"name": "high_heavy_48k", "fs": 48000, "channels": 2, "envelope": "steady",
     "tones": [[60, 0.1], [100, 0.1], [1000, 0.1], [4000, 0.25], [8000, 0.2], [15000, 0.1]]},
    {"name": "corner_tone_96k", "fs": 96000, "channels": 2, "envelope": "steady",
     "tones": [[50, 0.15], [125, 0.1], [1500, 0.2], [3000, 0.15], [6000, 0.15], [20000, 0.05]]},
    {"name": "between_corners_48k", "fs": 48000, "channels": 1, "envelope": "steady",
     "tones": [[300, 0.3], [600, 0.3], [1000, 0.2], [1500, 0.15]]},
    {"name": "gated_highs_48k", "fs": 48000, "channels": 2, "envelope": "loud_then_quiet",
     "tones": [[63, 0.15], [100, 0.1], [900, 0.15], [5000, 0.2], [9000, 0.1]]},
    {"name": "faint_48k", "fs": 48000, "channels": 2, "envelope": "faint",
     "tones": [[50, 0.3], [100, 0.15], [1000, 0.2], [4000, 0.05]]},
]

NYQUIST_SIGNALS = [
    {"name": "rate_6k_nyquist_at_corner", "fs": 6000, "channels": 2, "envelope": "steady",
     "tones": [[50, 0.3], [100, 0.15], [1000, 0.2]]},
    {"name": "rate_4k_nyquist_below_corner", "fs": 4000, "channels": 2, "envelope": "steady",
     "tones": [[50, 0.3], [100, 0.15], [1000, 0.2]]},
]

BASE_KEYS = ("integrated_lufs", "true_peak_dbtp", "low_peak_dbtp", "low_band_level_db", "corner_hz",
             "source_envelope_peak_dbtp", "shelf_low_cross", "shelf_low_power", "shelf_loudness_cross",
             "shelf_loudness_power")


def upper_figures(x: np.ndarray, fs: int) -> dict:
    hp = signal.butter(1, F_H, "highpass", fs=fs, output="sos")
    h = g1.filt(hp, x)
    out = {"upper_peak_dbtp": g1.db20(float(np.max(np.abs(h))))}
    gate = g3a.gate_final_set(x, fs)
    keys = ("upper_loudness_cross", "upper_shelf_loudness_cross", "upper_shaping_loudness_cross", "upper_loudness_power")
    if gate is None:
        out.update({k: None for k in keys})
        return out
    k0 = gate[3]
    lp1 = g1.filt(lp1_sos(g3b.F_C, fs), x)
    s = g3b.production_d(x, fs)[:, None] * lp1
    ksos = k_weighting_sos(fs)
    kx, kl, ks, kh = g1.filt(ksos, x), g1.filt(ksos, lp1), g1.filt(ksos, s), g1.filt(ksos, h)
    out["upper_loudness_cross"] = g3a.gated_mean(np.sum(kx * kh, axis=1), gate) / k0
    out["upper_shelf_loudness_cross"] = g3a.gated_mean(np.sum(kl * kh, axis=1), gate) / k0
    out["upper_shaping_loudness_cross"] = g3a.gated_mean(np.sum(ks * kh, axis=1), gate) / k0
    out["upper_loudness_power"] = g3a.gated_mean(np.sum(kh * kh, axis=1), gate) / k0
    return out


def record(sig: dict, with_upper: bool) -> dict:
    x = g1.make(sig)
    fs = sig["fs"]
    r = g1.reference(x, fs)
    rec = {**sig, "seconds": g1.SECONDS, "base": {k: r.get(k) for k in BASE_KEYS}}
    if with_upper:
        rec.update(upper_figures(x, fs))
    return rec


def main(path: str) -> None:
    vectors = [record(s, True) for s in SIGNALS]
    nyquist = [record(s, False) for s in NYQUIST_SIGNALS]
    for v in vectors:
        print(v["name"], {k: v[k] for k in v if k.startswith("upper_")})
    for v in nyquist:
        print(v["name"], v["base"])
    doc = {"what": __doc__.strip().splitlines()[0],
           "scipy": __import__("scipy").__version__, "numpy": np.__version__,
           "vectors": vectors, "nyquist": nyquist}
    os.makedirs(os.path.dirname(os.path.abspath(path)), exist_ok=True)
    with open(path, "w", encoding="utf-8") as f:
        json.dump(doc, f, indent=None, allow_nan=False)
        f.write("\n")


if __name__ == "__main__":
    main(sys.argv[1])
