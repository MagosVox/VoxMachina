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

"""Golden vectors: the scan scalars of synthetic signals, computed
by an independent whole-array reference of the scan's definitions (scipy designs, scipy sosfilt), for the Kotlin scan
(`LowBandScanSeries` inside `LoudnessAccumulator`) to reproduce.

Synthetic signals only, defined in closed form so the Kotlin test regenerates them sample for sample: per channel c,
x[n] = env(n) * sum_k A_k sin(2 pi f_k n / fs + 0.37 k (c + 1)), computed in double and rounded to float32. The
envelope is 1, or 1 for the first 60% and 0.01 after (the relative gate then drops the quiet blocks), or 1e-5 (every
block below the absolute gate).

The reference follows LoudnessAccumulator's block bookkeeping (a block opened every hop from frame 0, retired after
`block` frames; a tail block scored when it saw at least block // 2 frames; a block scored only when its K-weighted
mean-square is above 0), its gates, and the BS.1770-5 Annex 2 4x true peak with a 12-sample history from silence.

Usage: python g1_golden.py <out.json>
"""
from __future__ import annotations

import json
import math
import os
import sys

import numpy as np
from scipy import signal

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))  # so `python -I` finds measure.py and phase_halver.py

import phase_halver  # noqa: E402
from measure import (ABSOLUTE_GATE_LUFS, BAND_CENTRES_HZ, RELATIVE_GATE_OFFSET_LU, TRUE_PEAK_PHASES,
                     k_weighting_sos)

F_C, F_T, X_DB, NO_LOW_BAND_DBTP = 120.0, 40.0, 8.0, -90.0
NOMINAL = (20, 25, 31.5, 40, 50, 63, 80, 100, 125)
ADMISSIBLE = (50, 63, 80, 100)
SECONDS = 6.0

SIGNALS = [
    {"name": "kick_bass", "fs": 48000, "channels": 2, "envelope": "steady",
     "tones": [[50, 0.3], [100, 0.15], [1000, 0.2], [3000, 0.05], [7000, 0.03]]},
    {"name": "lean_mono", "fs": 44100, "channels": 1, "envelope": "steady",
     "tones": [[125, 0.1], [400, 0.2], [1000, 0.25], [5000, 0.05]]},
    {"name": "deep_gated", "fs": 96000, "channels": 2, "envelope": "loud_then_quiet",
     "tones": [[31.5, 0.25], [45, 0.2], [63, 0.15], [100, 0.1], [125, 0.1], [800, 0.2]]},
    {"name": "faint", "fs": 48000, "channels": 2, "envelope": "faint",
     "tones": [[50, 0.3], [100, 0.15], [1000, 0.2], [3000, 0.05], [7000, 0.03]]},
    {"name": "mid_corner", "fs": 44100, "channels": 2, "envelope": "steady",
     "tones": [[63, 0.2], [80, 0.2], [100, 0.15], [125, 0.15], [2000, 0.2]]},
    {"name": "hires_192k", "fs": 192000, "channels": 2, "envelope": "steady",
     "tones": [[40, 0.2], [80, 0.25], [200, 0.1], [1000, 0.2], [12000, 0.05]]},
    {"name": "corner_50", "fs": 48000, "channels": 2, "envelope": "steady",
     "tones": [[50, 0.12], [63, 0.12], [80, 0.12], [100, 0.12], [125, 0.12], [1500, 0.2]]},
    {"name": "dsd_rate_705k", "fs": 705600, "channels": 2, "envelope": "steady",
     "tones": [[50, 0.2], [63, 0.15], [100, 0.15], [125, 0.1], [1000, 0.2], [30000, 0.02]]},
    {"name": "corner_80", "fs": 88200, "channels": 2, "envelope": "steady",
     "tones": [[80, 0.15], [100, 0.15], [125, 0.15], [600, 0.2], [4000, 0.05]]},
]


def make(sig) -> np.ndarray:
    fs, ch = sig["fs"], sig["channels"]
    n = int(round(SECONDS * fs))
    t = np.arange(n, dtype=np.float64)
    if sig["envelope"] == "steady":
        env = np.ones(n)
    elif sig["envelope"] == "loud_then_quiet":
        env = np.where(t < int(0.6 * n), 1.0, 0.01)
    elif sig["envelope"] == "faint":
        env = np.full(n, 1e-5)
    else:
        raise ValueError(sig["envelope"])
    out = np.zeros((n, ch))
    for c in range(ch):
        acc = np.zeros(n)
        for k, (f, a) in enumerate(sig["tones"]):
            acc += a * np.sin(2.0 * math.pi * f * t / fs + 0.37 * k * (c + 1))
        out[:, c] = env * acc
    return out.astype(np.float32).astype(np.float64)


def true_peak(y: np.ndarray) -> float:
    """Max over channels of |sample| and the four Annex 2 phases, history from silence."""
    best = 0.0
    for c in range(y.shape[1]):
        x = np.concatenate([np.zeros(11), y[:, c]])
        best = max(best, float(np.max(np.abs(y[:, c]))))
        for ph in TRUE_PEAK_PHASES:
            best = max(best, float(np.max(np.abs(np.convolve(x, ph, mode="valid")))))
    return best


def filt(sos, x):
    return signal.sosfilt(sos, x, axis=0)


def db20(v):
    return 20.0 * math.log10(max(v, 1e-12))


def ratio_db(num, den):
    return 10.0 * math.log10(num / den) if num > 0 and den > 0 else float("nan")


def corner_of(bands_db):
    ref = 10.0 * math.log10((10 ** (bands_db[7] / 10) + 10 ** (bands_db[8] / 10)) / 2)
    idx = 7
    for i in range(6, -1, -1):
        if bands_db[i] >= ref - X_DB:
            idx = i
        else:
            break
    return float(NOMINAL[idx])


def reference(x: np.ndarray, fs: int) -> dict:
    n = x.shape[0]
    block, hop = max(int(fs * 0.4), 1), max(int(fs * 0.1), 1)
    series = [filt(k_weighting_sos(fs), x), filt(signal.butter(2, F_C, fs=fs, output="sos"), x)]
    for fcen in BAND_CENTRES_HZ:
        series.append(filt(signal.butter(3, [fcen * 10 ** (-1 / 20), fcen * 10 ** (1 / 20)], "bandpass", fs=fs,
                                         output="sos"), x))
    energy = [np.sum(s ** 2, axis=1) for s in series]  # channel-summed
    # The shelf's four products, LP1's output seen through the B_t low-pass and through K-weighting.
    lp1 = filt(signal.butter(1, F_C, fs=fs, output="sos"), x)
    shelf_low = filt(signal.butter(2, F_C, fs=fs, output="sos"), lp1)
    shelf_k = filt(k_weighting_sos(fs), lp1)
    energy += [np.sum(series[1] * shelf_low, axis=1), np.sum(shelf_low ** 2, axis=1),
               np.sum(series[0] * shelf_k, axis=1), np.sum(shelf_k ** 2, axis=1)]
    energy = np.stack(energy)  # (S, n)
    cs = np.concatenate([np.zeros((energy.shape[0], 1)), np.cumsum(energy, axis=1)], axis=1)
    starts = np.arange(0, n, hop)
    ends = np.minimum(starts + block, n)
    seen = ends - starts
    keep = (seen >= block) | (seen >= block // 2)
    starts, ends, seen = starts[keep], ends[keep], seen[keep]
    ms = (cs[:, ends] - cs[:, starts]) / seen
    ms = ms[:, ms[0] > 0.0]
    loud = -0.691 + 10.0 * np.log10(ms[0])
    out = {"true_peak_dbtp": db20(true_peak(x))}
    out["low_peak_dbtp"] = db20(true_peak(filt(signal.butter(1, F_C, fs=fs, output="sos"), x)))
    src_peaks = {}
    for fc in ADMISSIBLE:
        # P_A: the peak of the phase-halving divider's envelope A = sqrt(I² + Q²) through the source band
        # [2 f_T, 2 f_corner·2^(-1/6)] and the quadrature pair (phase_halver.front), over both channels (a sample peak).
        src_peaks[fc] = db20(float(phase_halver.synth(x, fs, fc)[1].max()))
    out["source_envelope_peaks_dbtp"] = {str(k): v for k, v in src_peaks.items()}
    absm = loud > ABSOLUTE_GATE_LUFS
    if not absm.any():
        out.update(integrated_lufs=ABSOLUTE_GATE_LUFS, low_band_level_db=None, corner_hz=None,
                   source_envelope_peak_dbtp=None, shelf_low_cross=None, shelf_low_power=None,
                   shelf_loudness_cross=None, shelf_loudness_power=None)
        return out
    ungated = float(np.mean(10 ** ((loud[absm] + 0.691) / 10)))
    thr = -0.691 + 10 * math.log10(max(ungated, 1e-15)) - RELATIVE_GATE_OFFSET_LU
    rel = absm & (loud > thr)
    final = rel if rel.any() else absm
    out["integrated_lufs"] = -0.691 + 10 * math.log10(max(float(np.mean(10 ** ((loud[final] + 0.691) / 10))), 1e-15))
    out["gated_blocks"] = int(final.sum())
    out["scored_blocks"] = int(loud.size)
    g = ms[:, final].mean(axis=1)
    out["low_band_level_db"] = ratio_db(g[1], g[0])
    bands = [ratio_db(g[2 + i], g[0]) for i in range(9)]
    out["band_levels_db"] = bands
    corner = corner_of(bands)
    out["corner_hz"] = corner
    out["source_envelope_peak_dbtp"] = src_peaks[int(corner)] if corner in ADMISSIBLE else None
    out["shelf_low_cross"] = float(g[11] / g[1]) if g[1] > 0 else None
    out["shelf_low_power"] = float(g[12] / g[1]) if g[1] > 0 else None
    out["shelf_loudness_cross"] = float(g[13] / g[0])
    out["shelf_loudness_power"] = float(g[14] / g[0])
    return out


def main(path):
    vectors = []
    for sig in SIGNALS:
        x = make(sig)
        r = reference(x, sig["fs"])
        vectors.append({**sig, "seconds": SECONDS, **r})
        print(sig["name"], {k: r[k] for k in ("integrated_lufs", "low_band_level_db", "corner_hz", "low_peak_dbtp",
                                              "source_envelope_peak_dbtp", "shelf_low_cross", "shelf_low_power",
                                              "shelf_loudness_cross", "shelf_loudness_power")})
    doc = {"what": "Tempered Foundation golden vectors: the scan-scalar definitions "
                   "and the four shelf ratios "
                   "over closed-form synthetic signals, by an independent whole-array scipy reference "
                   "(tools/tempered_bench/g1_golden.py).",
           "scipy": __import__("scipy").__version__, "numpy": np.__version__, "vectors": vectors}
    with open(path, "w", encoding="utf-8") as f:
        json.dump(doc, f, indent=1, allow_nan=False, default=lambda o: None)
        f.write("\n")


if __name__ == "__main__":
    main(sys.argv[1])
