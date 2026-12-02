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

"""Basshead's Benediction golden vectors: the shared units and the scan's tier inputs,
by an independent whole-array scipy reference, on closed-form synthetic signals only.

    python tools/tempered_bench/g3a_golden.py app/src/test/resources/tempered/g3a_golden_vectors.json

Sections of the fixture:
- "synthesiser": `phase_halver.synth` (source band-pass, the all-pass quadrature pair, the phase-halving divider,
  the Butterworth post-filter; no gate) on a stereo tone signal, sampled every `stride` frames: the source band, I, Q,
  A, the divider's output and the post-filtered output, with the whole output's RMS and peak and the peak of A.
- "quadrature": for every family rate, the worst departure of the pair's DIGITAL phase difference from 90 degrees
  over 80 .. 178.2 Hz, and the post-filter's impulse-response l1 norm per corner (8 s walk), the figures the
  constants `QUADRATURE_ERROR_*` and `POST_FILTER_L1_SUPREMUM` pin.
- "follower": the bench's `render.shaper_d` punch path at d_max = 12 dB with the two DECLARED production
  differences: (1) the decimated envelope is brought back to full rate CAUSALLY, the bench's linear
  interpolation delayed by one decimated period (the production value at frame n is the bench's at n − dec);
  (2) the slow follower is seeded from the fast one at the first decimated update after a reset (the bench starts
  it at 0). The raw bench's value is kept beside it so the test can report the distance between the two.
- "scan": on the golden signals (g1_golden.SIGNALS), the scan's tier inputs: the empty-band levels
  E_b (40, 50, 63, 80 Hz) re the 100/125 Hz power-mean reference, the synthesis band energies S_b at σ = 1 through
  the track's own corner's chain re the same reference, over the loudness gate's final block set, and P_shape, the
  true peak of d(t)·LP1(x) at k = 1 with d from the follower above.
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
from measure import (ABSOLUTE_GATE_LUFS, BAND_CENTRES_HZ, PUNCH_ATT_FAST, PUNCH_ATT_SLOW, PUNCH_BAND_HZ,  # noqa: E402
                     PUNCH_E_SLOW_FLOOR, PUNCH_FS_TARGET, PUNCH_GATE_DBFS, PUNCH_REL_FAST, PUNCH_REL_SLOW,
                     RELATIVE_GATE_OFFSET_LU, k_weighting_sos)
from render import lp1_sos  # noqa: E402
import allpass_pair  # noqa: E402
import phase_halver as ph  # noqa: E402

F_T, F_C, D_MAX = 40.0, 120.0, 12.0
RATES = (8000, 11025, 12000, 16000, 22050, 24000, 32000, 44100, 48000, 88200, 96000, 176400, 192000, 352800, 384000,
         705600, 768000)
ADMISSIBLE = (50, 63, 80, 100)
NOMINAL = (20, 25, 31.5, 40, 50, 63, 80, 100, 125)
EMPTY_BANDS = (40, 50, 63, 80)


def tone_signal(fs, seconds, tones, channels=2, am_hz=0.0):
    n = int(round(seconds * fs))
    t = np.arange(n) / fs
    x = np.zeros((n, channels))
    for c in range(channels):
        for k, (f, a) in enumerate(tones):
            x[:, c] += a * np.sin(2 * np.pi * f * t + 0.37 * k * (c + 1))
    if am_hz > 0:
        x *= (0.6 + 0.4 * np.sin(2 * np.pi * am_hz * t))[:, None]
    return x.astype(np.float32).astype(np.float64)


def synthesiser_vectors():
    out = []
    cases = [(48000, 63, [[90, 0.3], [130, 0.2], [1000, 0.1]], 1.5),
             (192000, 100, [[85, 0.25], [150, 0.25], [190, 0.1], [2000, 0.1]], 0.7),
             (44100, 50, [[82, 0.3], [97, 0.2], [500, 0.1]], 0.0)]
    for fs, fc, tones, am in cases:
        x = tone_signal(fs, 2.0, tones, am_hz=am)
        band, i, q = ph.front(x, fc, fs)
        h, a = ph.divide(i, q)
        y = signal.sosfilt(ph.post_sos(fc, fs), h, axis=0)
        stride = max(1, x.shape[0] // 400)
        out.append({"fs": fs, "corner_hz": fc, "seconds": 2.0, "tones": tones, "am_hz": am, "channels": 2,
                    "stride": stride,
                    "band_sampled": band[::stride].tolist(), "i_sampled": i[::stride].tolist(),
                    "q_sampled": q[::stride].tolist(), "a_sampled": a[::stride].tolist(),
                    "halved_sampled": h[::stride].tolist(), "out_sampled": y[::stride].tolist(),
                    "out_rms": float(np.sqrt(np.mean(y ** 2))), "out_peak": float(np.abs(y).max()),
                    "band_peak": float(np.abs(band).max()), "a_peak": float(a.max())})
    return out


def quadrature_vectors():
    out = {"errors": [], "l1": []}
    for fs in RATES:
        out["errors"].append({"fs": fs, "worst_error_deg": allpass_pair.worst_error_deg(allpass_pair.FA, allpass_pair.FB, fs)})
        for fc in ADMISSIBLE:
            out["l1"].append({"fs": fs, "corner_hz": fc, "l1_norm": ph.impulse_l1(ph.post_sos(fc, fs), fs, 8.0)})
    return out


def follower_d(x, fs, d_max=D_MAX, offset=0):
    """render.shaper_d's punch path on (N, C), returning the decimated d (after the 2 ms smoother) for the bench
    (slow follower from 0) and for the production rule (slow seeded from the fast at the first update), plus dec.
    `offset` (the aligned phase): the first update falls on frame `offset` of x (0 ≤ offset < dec), the frames
    before it reading nothing; the whole-track run is offset 0."""
    mid = np.mean(x, axis=1)
    pb = signal.sosfilt(signal.butter(2, list(PUNCH_BAND_HZ), "bandpass", fs=fs, output="sos"), mid)
    dec = max(1, int(round(fs / PUNCH_FS_TARGET)))
    fs_d = fs / dec
    if dec > 1:
        pb = signal.sosfilt(signal.butter(4, 0.4 * fs_d, fs=fs, output="sos"), pb)
    xd = np.abs(pb[offset::dec])
    caf, crf = math.exp(-1 / (PUNCH_ATT_FAST * fs_d)), math.exp(-1 / (PUNCH_REL_FAST * fs_d))
    cas, crs = math.exp(-1 / (PUNCH_ATT_SLOW * fs_d)), math.exp(-1 / (PUNCH_REL_SLOW * fs_d))
    res = []
    for seeded in (False, True):
        ef_o, es_o = np.empty(xd.size), np.empty(xd.size)
        ef = es = 0.0
        for j, a in enumerate(xd.tolist()):
            c = caf if a > ef else crf
            ef = c * ef + (1 - c) * a
            if seeded and j == 0:
                es = ef
            else:
                c = cas if a > es else crs
                es = c * es + (1 - c) * a
            ef_o[j], es_o[j] = ef, es
        d = np.clip(20 * np.log10(np.maximum(ef_o, 1e-9) / np.maximum(es_o, PUNCH_E_SLOW_FLOOR)), 0, d_max)
        d[ef_o <= 10 ** (PUNCH_GATE_DBFS / 20)] = 0.0
        c = math.exp(-1 / (0.002 * fs_d))
        res.append(signal.lfilter([1 - c], [1, -c], d))
    return res[0], res[1], dec


def d_full_bench(d, dec, n):
    return np.interp(np.arange(n), np.arange(d.size) * dec, d)


def d_full_production(d, dec, n, offset=0):
    """The declared causal rule: at frame n in [j·dec, (j+1)·dec) the value interpolates d[j−1] → d[j] (d[−1] = 0).
    With `offset`, the grid is shifted: frame n in [offset + j·dec, offset + (j+1)·dec); frames before `offset`
    (j = −1) read 0, as the production follower's `previous` and `current` are 0 until its first update."""
    dprev = np.concatenate([[0.0], d[:-1]])
    idx = np.arange(n) - offset
    j = np.floor_divide(idx, dec)
    frac = (idx - j * dec) / dec
    j = np.minimum(j, d.size - 1)
    out = dprev[j] + (d[j] - dprev[j]) * frac
    out[idx < 0] = 0.0
    return out


def kick_signal(fs, seconds=2.5, hits=(0.3, 0.9, 1.4, 2.0), f0=60.0, decay=0.08, level=0.8, bed=0.05):
    n = int(round(seconds * fs))
    t = np.arange(n) / fs
    x = bed * np.sin(2 * np.pi * 440 * t)
    for h0 in hits:
        m = t >= h0
        x[m] += level * np.exp(-(t[m] - h0) / decay) * np.sin(2 * np.pi * f0 * (t[m] - h0))
    return np.stack([x, 0.9 * x], axis=1).astype(np.float32).astype(np.float64)


def follower_vectors():
    out = []
    for fs in (44100, 96000):
        x = kick_signal(fs)
        d_bench, d_prod, dec = follower_d(x, fs)
        n = x.shape[0]
        full_prod = d_full_production(d_prod, dec, n)
        full_bench = d_full_bench(d_bench, dec, n)
        stride = max(1, n // 500)
        shifted = np.concatenate([np.zeros(dec), full_bench[:-dec]])
        out.append({"fs": fs, "seconds": 2.5, "dec": dec, "channels": 2, "stride": stride,
                    "d_sampled": full_prod[::stride].tolist(), "d_max": float(full_prod.max()),
                    "bench_shifted_max_abs_diff": float(np.abs(full_prod - shifted).max()),
                    "lp1_shaped_peak_dbtp": float(g1.db20(g1.true_peak(
                        full_prod[:, None] * signal.sosfilt(lp1_sos(F_C, fs), x, axis=0))))})
    return out


def gate_final_set(x, fs):
    """The loudness gate's final block set, exactly as g1_golden.reference forms it (K-weighted, 400 ms / 100 ms)."""
    n = x.shape[0]
    block, hop = max(int(fs * 0.4), 1), max(int(fs * 0.1), 1)
    k = g1.filt(k_weighting_sos(fs), x)
    energy = np.sum(k ** 2, axis=1)
    cs = np.concatenate([[0.0], np.cumsum(energy)])
    starts = np.arange(0, n, hop)
    ends = np.minimum(starts + block, n)
    seen = ends - starts
    keep = (seen >= block) | (seen >= block // 2)
    starts, ends, seen = starts[keep], ends[keep], seen[keep]
    ms = (cs[ends] - cs[starts]) / seen
    scored = ms > 0.0
    starts, ends, seen, ms = starts[scored], ends[scored], seen[scored], ms[scored]
    loud = -0.691 + 10.0 * np.log10(ms)
    absm = loud > ABSOLUTE_GATE_LUFS
    if not absm.any():
        return None
    ungated = float(np.mean(10 ** ((loud[absm] + 0.691) / 10)))
    thr = -0.691 + 10 * math.log10(max(ungated, 1e-15)) - RELATIVE_GATE_OFFSET_LU
    rel = absm & (loud > thr)
    final = rel if rel.any() else absm
    return starts[final], ends[final], seen[final], float(np.mean(ms[final]))


def gated_mean(series_energy, gate):
    starts, ends, seen, _ = gate
    cs = np.concatenate([[0.0], np.cumsum(series_energy)])
    return float(np.mean((cs[ends] - cs[starts]) / seen))


def band_sos(fcen, fs):
    return signal.butter(3, [fcen * 10 ** (-1 / 20), fcen * 10 ** (1 / 20)], "bandpass", fs=fs, output="sos")


def scan_vectors():
    out = []
    for sig in g1.SIGNALS:
        x = g1.make(sig)  # (N, C)
        fs = sig["fs"]
        r = g1.reference(x, fs)
        gate = gate_final_set(x, fs)
        d_bench, d_prod, dec = follower_d(x, fs)
        lp1 = g1.filt(lp1_sos(F_C, fs), x)
        shaped = d_full_production(d_prod, dec, x.shape[0])[:, None] * lp1
        rec = {"name": sig["name"], "shaping_peak_dbtp": g1.db20(g1.true_peak(shaped))}
        if gate is None or r.get("corner_hz") is None:
            rec.update(empty_band_db={str(b): None for b in EMPTY_BANDS}, synth_band_db={str(b): None for b in EMPTY_BANDS})
            out.append(rec)
            continue
        k0 = gate[3]
        bands = r["band_levels_db"]
        ref = 10 * math.log10((10 ** (bands[7] / 10) + 10 ** (bands[8] / 10)) / 2)
        emp = {}
        for b in EMPTY_BANDS:
            lv = bands[NOMINAL.index(b)]
            emp[str(b)] = (lv - ref) if math.isfinite(lv) and math.isfinite(ref) else None
        rec["empty_band_db"] = emp
        corner = r["corner_hz"]
        syn = {str(b): None for b in EMPTY_BANDS}
        if corner in ADMISSIBLE:
            s = ph.synth(x, fs, corner)[0]
            for b in EMPTY_BANDS:
                if b < corner:
                    e = np.sum(g1.filt(band_sos(BAND_CENTRES_HZ[NOMINAL.index(b)], fs), s) ** 2, axis=1)
                    gm = gated_mean(e, gate)
                    syn[str(b)] = (10 * math.log10(gm / k0) - ref) if gm > 0 and math.isfinite(ref) else None
        rec["synth_band_db"] = syn
        rec["corner_hz"] = corner
        out.append(rec)
    return out


def main(path):
    doc = {"what": __doc__.strip().splitlines()[0],
           "scipy": __import__("scipy").__version__, "numpy": np.__version__,
           "synthesiser": synthesiser_vectors(), "quadrature": quadrature_vectors(),
           "follower": follower_vectors(), "scan": scan_vectors()}
    for e in doc["quadrature"]["errors"]:
        print("quadrature", e["fs"], "worst error %.5f deg" % e["worst_error_deg"])
    for e in doc["quadrature"]["l1"]:
        print("post l1", e["fs"], e["corner_hz"], "%.6f" % e["l1_norm"])
    for f in doc["follower"]:
        print("follower", f["fs"], "dec", f["dec"], "d_max %.3f" % f["d_max"], "shifted-bench diff %.2e" % f["bench_shifted_max_abs_diff"])
    for s in doc["scan"]:
        print("scan", s["name"], s)
    os.makedirs(os.path.dirname(os.path.abspath(path)), exist_ok=True)
    with open(path, "w", encoding="utf-8") as f:
        json.dump(doc, f, indent=None, allow_nan=False)
        f.write("\n")


if __name__ == "__main__":
    main(sys.argv[1])
