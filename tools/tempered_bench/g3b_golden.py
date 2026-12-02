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

"""Basshead's Benediction golden vectors: the whole stage with its three tiers, and the
scan's net-level inputs, by an independent whole-array scipy reference on closed-form synthetic signals only.

    python -I tools/tempered_bench/g3b_golden.py app/src/test/resources/tempered/g3b_golden_vectors.json

Sections of the fixture:
- "stage": `render.stage` with the stage's DECLARED production rules on stereo tone-and-kick signals:
  y = H·(x + σ·post(halve(I, Q)) + (a + k·d(t))·LP1(x)), from rest, where
    - `halve` is the phase-halving divider (`phase_halver.divide`: A = sqrt(I² + Q²), out = s·sqrt(A·(A + I)/2),
      s toggled where I < 0 and the sign of Q changes), I and Q the two all-pass branches of the quadrature pair on the
      source band (`phase_halver.front`); P_A is the peak of A over the whole signal from rest, both channels,
    - `d(t)` is `render.shaper_d`'s punch path on the channel mean with the two declared differences: the
      causal return to full rate (the bench's interpolation delayed by one decimated period) and the slow follower
      seeded from the fast one at the first decimated update,
    - a, σ, k and H are given per case (the resolver's job is proven elsewhere; here they are chosen to exercise
      every tier at once, with H = P_full / B so the output sits inside the file's own peak).
  The output is sampled every `stride` frames (both channels) with the whole output's RMS and 4× true peak, the
  input's P_full, P_low, P_A and P_shape, and the bound
  B = P_full + |a|·P_low + σ·‖h‖₁·(P_A·(1 + ε_A) + √2·P_full·R(gate)) + k·P_shape with ‖h‖₁ the post-filter's own ℓ1
  norm at the rate (the production figure is the per-corner supremum, ≥ this), ε_A = `phase_halver.EPSILON_A` and
  R(gate) = SOURCE_GATE_TAIL.
- "reset": the stage after a MID-TRACK reset at frame n0 of a stereo signal whose bass fades in and then holds (the
  regime where P_shape is the steady state's own figure and the bound has no slack), with the stage's declared rules:
  the synthesiser, LP1 and the follower from rest at n0; tier 1 fades in over L frames
  (CrossfadeWindow.MIN_MS at the rate) by the complementary linear ramp g(n) = min(1, (n + 0.5) / L); tier 3's d is
  held at 0 for the settle window W = ceil(ln(10^(60/20)) / -ln(r) + 0.150·ln(L1 / (0.01·1e-4))·fs) frames, r the
  dominant pole radius of the follower's band-pass + anti-alias chain and L1 the pinned supremum of that chain's ℓ1
  norm (PUNCH_CHAIN_L1_SUPREMUM, checked here against the impulse walk at the rate), and then fades in by the same
  ramp from W. a, σ and H as given, k from the whole track's P_shape
  from rest (the scan's figure). Sampled every `stride` frames from n0. Two rules:
  the follower's decimation phase is ALIGNED to the track's frame, its updates on frames ≡ 0 (mod dec)
  of the whole track, so its first update after n0 falls at segment frame (−n0) mod dec; and the DIVIDER IS GATED,
  fed zeros for the first G frames after n0, G the first frame at which BOTH composite fronts' (the source band then
  each all-pass branch) impulse-response ℓ1 tails Σ_{k>G}|h(k)| fall to SOURCE_GATE_TAIL (1e-3; `gate_frames` in the
  fixture), the source and both branches themselves running on.
- "scan": on the golden signals (g1_golden.SIGNALS), the scan's net-level inputs: the 100/125 Hz
  power-mean reference re K0 (dB), and the shaping's three K products at k = 1 with s = d·LP1(x) (d the production
  follower above): xs = <K(x)·K(s)>/K0, ls = <K(LP1 x)·K(s)>/K0, ss = <K(s)²>/K0 over the loudness gate's final
  block set.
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
import g3a_golden as g3a  # noqa: E402
from measure import k_weighting_sos  # noqa: E402
from render import lp1_sos  # noqa: E402
import phase_halver as ph  # noqa: E402

F_T, F_C, D_MAX = 40.0, 120.0, 12.0
# TemperedConstants: the follower chain's l1 supremum, the band term, the gap target re the slow floor.
PUNCH_CHAIN_L1_SUPREMUM = 1.6415
SETTLE_BAND_DECAY_DB = 60.0
SETTLE_GAP_RE_FLOOR = 0.01
# TemperedConstants.DIVIDER_GATE_TAIL_L1: the divider's gate lifts once both composite fronts' l1 tails are at this.
SOURCE_GATE_TAIL = ph.SOURCE_GATE_TAIL
SQRT2 = math.sqrt(2.0)


def t2_bound_term(sigma, l1, p_a, p_full):
    """TemperedResolution.synthesisBoundTerm: σ·‖h‖₁·(P_A·(1 + ε_A) + √2·P_full·R(gate))."""
    return sigma * l1 * (p_a * (1.0 + ph.EPSILON_A) + SQRT2 * p_full * SOURCE_GATE_TAIL)


def production_d(x, fs, track_frame=0):
    """The production follower's d over x, which starts at the track's frame `track_frame` (0: the whole track): the
    updates fall on the track's frames ≡ 0 (mod dec), so the first falls at x's frame (−track_frame) mod dec."""
    dec = max(1, int(round(fs / g3a.PUNCH_FS_TARGET)))
    offset = (-track_frame) % dec
    _, d_prod, dec = g3a.follower_d(x, fs, offset=offset)
    return g3a.d_full_production(d_prod, dec, x.shape[0], offset=offset)


def stage_production(x, fs, corner, a, sigma, k):
    """The declared production stage from rest; returns y (before H), LP1, the shaping and P_A (the peak of the divider's A)."""
    lp1 = signal.sosfilt(lp1_sos(F_C, fs), x, axis=0)
    d = production_d(x, fs)
    synth, env, _ = ph.synth(x, fs, corner)
    p_a = float(env.max())
    shaping = d[:, None] * lp1
    y = x + sigma * synth + (a + k * d[:, None]) * lp1
    return y, lp1, shaping, p_a


def kick_and_tones(fs, seconds, tones, hits, f0, decay, level, channels=2):
    n = int(round(seconds * fs))
    t = np.arange(n) / fs
    x = np.zeros((n, channels))
    for c in range(channels):
        for k, (f, a) in enumerate(tones):
            x[:, c] += a * np.sin(2 * np.pi * f * t + 0.37 * k * (c + 1))
        for h0 in hits:
            m = t >= h0
            x[m, c] += level * (1.0 - 0.1 * c) * np.exp(-(t[m] - h0) / decay) * np.sin(2 * np.pi * f0 * (t[m] - h0))
    return x.astype(np.float32).astype(np.float64)


CASES = [
    {"fs": 48000, "corner_hz": 63, "seconds": 2.0, "tones": [[90, 0.25], [130, 0.15], [1000, 0.1]],
     "hits": [0.3, 0.9, 1.5], "f0": 55.0, "decay": 0.08, "level": 0.5, "a": 1.2, "sigma": 0.8, "cost_db": 3.0},
    {"fs": 44100, "corner_hz": 50, "seconds": 2.0, "tones": [[82, 0.3], [97, 0.2], [500, 0.1]],
     "hits": [0.25, 0.8, 1.4], "f0": 48.0, "decay": 0.06, "level": 0.4, "a": -0.5, "sigma": 1.5, "cost_db": 3.0},
    {"fs": 96000, "corner_hz": 100, "seconds": 1.5, "tones": [[85, 0.2], [150, 0.25], [190, 0.1], [2000, 0.1]],
     "hits": [0.2, 0.7, 1.2], "f0": 60.0, "decay": 0.07, "level": 0.45, "a": 2.5, "sigma": 0.5, "cost_db": 1.5},
    {"fs": 192000, "corner_hz": 80, "seconds": 1.0, "tones": [[100, 0.2], [125, 0.2], [1000, 0.15]],
     "hits": [0.15, 0.6], "f0": 52.0, "decay": 0.05, "level": 0.5, "a": 0.6, "sigma": 1.0, "cost_db": 3.0},
]


def stage_vectors():
    out = []
    for cse in CASES:
        fs, corner = cse["fs"], cse["corner_hz"]
        x = kick_and_tones(fs, cse["seconds"], cse["tones"], cse["hits"], cse["f0"], cse["decay"], cse["level"])
        p_full = g1.true_peak(x)
        lp1 = signal.sosfilt(lp1_sos(F_C, fs), x, axis=0)
        p_low = g1.true_peak(lp1)
        y_raw, _, shaping, p_a = stage_production(x, fs, corner, cse["a"], cse["sigma"], 0.0)
        p_shape = g1.true_peak(shaping)
        k = (10 ** (cse["cost_db"] / 20) - 1) * p_full / p_shape
        y_raw, _, _, _ = stage_production(x, fs, corner, cse["a"], cse["sigma"], k)
        l1 = ph.impulse_l1(ph.post_sos(corner, fs), fs, 6.0)
        bound = p_full + abs(cse["a"]) * p_low + t2_bound_term(cse["sigma"], l1, p_a, p_full) + k * p_shape
        h = min(1.0, p_full / bound)
        y = (h * y_raw).astype(np.float32).astype(np.float64)
        stride = max(1, x.shape[0] // 400)
        out.append({**cse, "channels": 2, "k": k, "headroom": h, "stride": stride,
                    "p_full": p_full, "p_low": p_low, "p_a": p_a, "p_shape": p_shape, "l1_norm": l1,
                    "bound": bound, "out_sampled": y[::stride].tolist(),
                    "out_rms": float(np.sqrt(np.mean(y ** 2))), "out_true_peak": g1.true_peak(y)})
    return out


def settle_frames(fs):
    """PunchFollower.settleFrames: 60 dB of the band-pass chain's free decay at its dominant pole radius, then the slow
    envelope's memory gap from the chain's l1 ceiling down to 1 % of the slow floor at the slow release."""
    dec = max(1, int(round(fs / g3a.PUNCH_FS_TARGET)))
    fs_d = fs / dec
    band = signal.butter(2, list(g3a.PUNCH_BAND_HZ), "bandpass", fs=fs, output="sos")
    sos = band
    r = np.abs(signal.sos2zpk(band)[1]).max()
    if dec > 1:
        aa = signal.butter(4, 0.4 * fs_d, fs=fs, output="sos")
        r = max(r, np.abs(signal.sos2zpk(aa)[1]).max())
        sos = np.vstack([band, aa])
    imp = np.zeros(int(fs * 1.5))
    imp[0] = 1.0
    l1 = float(np.abs(signal.sosfilt(sos, imp)).sum())
    assert l1 <= PUNCH_CHAIN_L1_SUPREMUM, (fs, l1)
    gap_s = g3a.PUNCH_REL_SLOW * math.log(PUNCH_CHAIN_L1_SUPREMUM / (SETTLE_GAP_RE_FLOOR * g3a.PUNCH_E_SLOW_FLOOR))
    return int(math.ceil(math.log(10 ** (SETTLE_BAND_DECAY_DB / 20)) / -math.log(r) + gap_s * fs))


def fade_in_bass(fs, seconds, fade_s, tones, bass_hz, bass_level, hits, f0, decay, level, channels=2):
    """Tones with per-channel phases, a bass that fades in linearly over fade_s then holds, and decaying kicks."""
    x = kick_and_tones(fs, seconds, tones, hits, f0, decay, level, channels)
    n = x.shape[0]
    t = np.arange(n) / fs
    env = np.clip(t / fade_s, 0.0, 1.0)
    for c in range(channels):
        x[:, c] += env * bass_level * np.sin(2 * np.pi * bass_hz * t + 0.2 * c)
    return x.astype(np.float32).astype(np.float64)


# The signal outlasts the window from the latest reset (2.21 s) by the fade and a passage of kicks, so tier 3's hold,
# its fade and its shaping in force are all in the golden.
RESET_CASES = [
    {"fs": 48000, "corner_hz": 63, "seconds": 5.0, "fade_s": 1.5, "tones": [[100, 0.12], [125, 0.12], [80, 0.10], [1000, 0.1]],
     "bass_hz": 60.0, "bass_level": 0.45, "hits": [2.3, 3.5, 4.3, 4.7], "f0": 55.0, "decay": 0.08, "level": 0.3,
     "a": 1.2, "sigma": 0.8, "cost_db": 3.0, "reset_at_s": [1.0, 2.0, 2.4321]},
    {"fs": 44100, "corner_hz": 50, "seconds": 5.0, "fade_s": 1.5, "tones": [[100, 0.12], [125, 0.12], [80, 0.10], [500, 0.1]],
     "bass_hz": 60.0, "bass_level": 0.45, "hits": [2.4, 4.5, 4.8], "f0": 48.0, "decay": 0.06, "level": 0.3,
     "a": -0.5, "sigma": 1.5, "cost_db": 3.0, "reset_at_s": [2.1]},
]


def reset_vectors():
    out = []
    for cse in RESET_CASES:
        fs, corner = cse["fs"], cse["corner_hz"]
        x = fade_in_bass(fs, cse["seconds"], cse["fade_s"], cse["tones"], cse["bass_hz"], cse["bass_level"],
                         cse["hits"], cse["f0"], cse["decay"], cse["level"])
        p_full = g1.true_peak(x)
        lp1 = signal.sosfilt(lp1_sos(F_C, fs), x, axis=0)
        p_low = g1.true_peak(lp1)
        _, _, shaping, p_a = stage_production(x, fs, corner, cse["a"], cse["sigma"], 0.0)
        p_shape = g1.true_peak(shaping)
        k = (10 ** (cse["cost_db"] / 20) - 1) * p_full / p_shape
        l1 = ph.impulse_l1(ph.post_sos(corner, fs), fs, 6.0)
        bound = p_full + abs(cse["a"]) * p_low + t2_bound_term(cse["sigma"], l1, p_a, p_full) + k * p_shape
        h = min(1.0, p_full / bound)
        fade = max(fs * 10 // 1000, 1)
        w = settle_frames(fs)
        gate = ph.gate_frames(corner, fs)
        resets = []
        for at_s in cse["reset_at_s"]:
            n0 = int(round(at_s * fs))
            seg = x[n0:]
            n = seg.shape[0]
            # From rest at n0: the synthesiser at the track's h with the divider gated for `gate` frames (the source
            # running on), LP1, the follower (seed rule as the scan's) on the track's decimation grid.
            synth = ph.synth(seg, fs, corner, gate=gate)[0]
            lp = signal.sosfilt(lp1_sos(F_C, fs), seg, axis=0)
            d = production_d(seg, fs, track_frame=n0)
            idx = np.arange(n)
            g1r = np.minimum(1.0, (idx + 0.5) / fade)
            g3r = np.where(idx < w, 0.0, np.minimum(1.0, (idx - w + 0.5) / fade))
            y = h * (seg + cse["sigma"] * synth + (g1r * cse["a"] + g3r * k * d)[:, None] * lp)
            y = y.astype(np.float32).astype(np.float64)
            stride = max(1, n // 800)
            resets.append({"at_frame": n0, "stride": stride, "out_sampled": y[::stride].tolist(),
                           "out_rms": float(np.sqrt(np.mean(y ** 2))), "out_true_peak": g1.true_peak(y),
                           "settled_true_peak": g1.true_peak(y[w + fade:])})
        out.append({**cse, "channels": 2, "k": k, "headroom": h, "p_full": p_full, "p_low": p_low, "p_a": p_a,
                    "p_shape": p_shape, "l1_norm": l1, "bound": bound, "fade_frames": fade, "settle_frames": w,
                    "gate_frames": gate, "resets": resets})
    return out


def scan_vectors():
    out = []
    for sig in g1.SIGNALS:
        x = g1.make(sig)
        fs = sig["fs"]
        r = g1.reference(x, fs)
        gate = g3a.gate_final_set(x, fs)
        rec = {"name": sig["name"]}
        if gate is None:
            rec.update(band_reference_db=None, shaping_loudness_cross=None, shaping_shelf_loudness_cross=None,
                       shaping_loudness_power=None)
            out.append(rec)
            continue
        k0 = gate[3]
        bands = r["band_levels_db"]
        ref = 10 * math.log10((10 ** (bands[7] / 10) + 10 ** (bands[8] / 10)) / 2)
        rec["band_reference_db"] = ref if math.isfinite(ref) else None
        lp1 = g1.filt(lp1_sos(F_C, fs), x)
        s = production_d(x, fs)[:, None] * lp1
        ksos = k_weighting_sos(fs)
        kx, kl, ks = g1.filt(ksos, x), g1.filt(ksos, lp1), g1.filt(ksos, s)
        rec["shaping_loudness_cross"] = g3a.gated_mean(np.sum(kx * ks, axis=1), gate) / k0
        rec["shaping_shelf_loudness_cross"] = g3a.gated_mean(np.sum(kl * ks, axis=1), gate) / k0
        rec["shaping_loudness_power"] = g3a.gated_mean(np.sum(ks ** 2, axis=1), gate) / k0
        out.append(rec)
    return out


def main(path):
    doc = {"what": __doc__.strip().splitlines()[0],
           "scipy": __import__("scipy").__version__, "numpy": np.__version__,
           "stage": stage_vectors(), "reset": reset_vectors(), "scan": scan_vectors()}
    for s in doc["stage"]:
        print("stage", s["fs"], s["corner_hz"], "a %.3f sigma %.3f k %.4f H %.4f" % (s["a"], s["sigma"], s["k"], s["headroom"]),
              "P_full %.4f P_low %.4f P_A %.4f P_shape %.4f l1 %.4f B %.4f peak %.4f" % (
                  s["p_full"], s["p_low"], s["p_a"], s["p_shape"], s["l1_norm"], s["bound"], s["out_true_peak"]))
    for s in doc["reset"]:
        print("reset", s["fs"], s["corner_hz"], "W", s["settle_frames"], "L", s["fade_frames"], "G", s["gate_frames"],
              "k %.4f H %.4f P_shape %.4f B %.4f" % (s["k"], s["headroom"], s["p_shape"], s["bound"]),
              ["at %d peak %.4f settled %.4f" % (r["at_frame"], r["out_true_peak"], r["settled_true_peak"]) for r in s["resets"]])
    for s in doc["scan"]:
        print("scan", s)
    os.makedirs(os.path.dirname(os.path.abspath(path)), exist_ok=True)
    with open(path, "w", encoding="utf-8") as f:
        json.dump(doc, f, indent=None, allow_nan=False)
        f.write("\n")


if __name__ == "__main__":
    main(sys.argv[1])
