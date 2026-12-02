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

"""Tier 2's phase-halving divider and its post-filter, the bench's reference.

The production units (`SubOctaveSynthesiser`, `PhaseHalvingDivider`) computed whole-array in scipy, for the golden vectors
(`g3a_golden.py`, `g3b_golden.py`, `g1_golden.py`), the renderer (`render.synth`) and the rate-term bench (`eps_a_bench.py`):

    source band   Butterworth band-pass, 4th order, [2·f_T, 2·f_corner·2^(-1/6)]
    quadrature    I = AP_I(band), Q = AP_Q(band): two first-order all-pass sections per branch folded into one biquad,
                  break frequencies `allpass_pair.FA` / `allpass_pair.FB`, `a = (tan(pi·fb/fs) - 1)/(tan(pi·fb/fs) + 1)`
    divider       A = sqrt(I² + Q²); out = s·sqrt(max(A·(A + I)/2, 0)); s toggled at every sample where I < 0 and the
                  sign of Q differs from the previous sample's (the previous sign starts non-negative); s starts at +1
    post-filter   Butterworth high-pass, 2nd order, at f_T·2^(-1/2), then Butterworth low-pass, 8th order, at f_corner·2^(-1/6)

`|out| <= A` at every sample for any state of s (|I| <= A), with no gain that depends on level: not a limiter.
Every function takes (N, C) or (N,) arrays, channels independent, from rest.
"""
import math
import os
import sys

import numpy as np
from scipy import signal

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, HERE)

from allpass_pair import FA, FB  # noqa: E402

F_T = 40.0
TOP = 2.0 ** (-1.0 / 6.0)
SOURCE_ORDER = 4
POST_HIGH_PASS_ORDER = 2
POST_LOW_PASS_ORDER = 8
POST_HIGH_PASS_HZ = F_T * 2.0 ** (-0.5)
SOURCE_GATE_TAIL = 1.0e-3  # TemperedConstants.DIVIDER_GATE_TAIL_L1
EPSILON_A = 0.006  # TemperedConstants.EPSILON_A, pinned from eps_a_bench.py (the bound's rate term)


def src_sos(f_corner, fs):
    return signal.butter(SOURCE_ORDER, [2 * F_T, 2 * f_corner * TOP], "bandpass", fs=fs, output="sos")


def post_sos(f_corner, fs):
    hp = signal.butter(POST_HIGH_PASS_ORDER, POST_HIGH_PASS_HZ, "highpass", fs=fs, output="sos")
    lp = signal.butter(POST_LOW_PASS_ORDER, f_corner * TOP, "lowpass", fs=fs, output="sos")
    return np.vstack([hp, lp])


def ap_coeff(fb, fs):
    t = math.tan(math.pi * fb / fs)
    return (t - 1.0) / (t + 1.0)


def ap_ba(fbs, fs):
    """One branch as a biquad: (a1·a2 + (a1+a2) z^-1 + z^-2) / (1 + (a1+a2) z^-1 + a1·a2 z^-2)."""
    a1, a2 = ap_coeff(fbs[0], fs), ap_coeff(fbs[1], fs)
    return [a1 * a2, a1 + a2, 1.0], [1.0, a1 + a2, a1 * a2]


def ap_run(x, fbs, fs):
    b, a = ap_ba(fbs, fs)
    return signal.lfilter(b, a, x, axis=0)


def front(x, f_corner, fs):
    """The source band and the quadrature pair: (band, I, Q)."""
    band = signal.sosfilt(src_sos(f_corner, fs), x, axis=0)
    return band, ap_run(band, FA, fs), ap_run(band, FB, fs)


def divide(i, q):
    """PhaseHalvingDivider over whole arrays: returns (out, A). Per channel, from the from-rest state."""
    a = np.sqrt(i * i + q * q)
    qneg = q < 0.0
    prev = np.zeros_like(qneg)
    prev[1:] = qneg[:-1]
    wrap = (i < 0.0) & (qneg != prev)
    sign = 1.0 - 2.0 * (np.cumsum(wrap, axis=0) % 2)
    return sign * np.sqrt(np.maximum(a * (a + i) * 0.5, 0.0)), a


def synth(x, fs, f_corner, gate=0):
    """Tier 2 at sigma = 1 from rest: (output, A, band). `gate` frames of the divider's input are zero (the source and
    both branches run on; the divider and post-filter see zeros), as after a mid-track reset."""
    band, i, q = front(x, f_corner, fs)
    if gate:
        i = i.copy()
        q = q.copy()
        i[:gate] = 0.0
        q[:gate] = 0.0
    out, a = divide(i, q)
    return signal.sosfilt(post_sos(f_corner, fs), out, axis=0), a, band


def impulse_l1(sos, fs, seconds=8.0):
    imp = np.zeros(int(fs * seconds))
    imp[0] = 1.0
    return float(np.abs(signal.sosfilt(sos, imp)).sum())


def gate_frames(f_corner, fs, tail=SOURCE_GATE_TAIL):
    """SubOctaveSynthesiser.gateFrames: the first g with BOTH composite fronts' impulse-response l1 tails
    Σ_{k>g}|h(k)| <= tail (the source band then each branch), from an 8 s impulse walk."""
    imp = np.zeros(int(fs * 8.0))
    imp[0] = 1.0
    band = signal.sosfilt(src_sos(f_corner, fs), imp)
    gates = []
    for fbs in (FA, FB):
        mags = np.abs(ap_run(band, fbs, fs))
        suffix = mags.sum() - np.cumsum(mags)  # suffix[g] = Σ_{k>g} |h(k)|
        gates.append(int(np.argmax(suffix <= tail)))
    return max(gates)
