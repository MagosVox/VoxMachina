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

"""Tier 2 two-band probe (report only, not a golden).

The source band [2*FT, 2*fc*TOP] split at its geometric midpoint into two Butterworth band-passes, each
halved by its own phase-halving divider (its own all-pass quadrature pair), the two halves summed, then the single-band
post-filter (2nd-order high-pass at FT/sqrt2, 6th-order low-pass at the corner).
Bound for the two-band form = l1(post) * (peak A1 + peak A2). Compared against production and the single-band form.
Imports tier2_probe beside it. Reads C:/t/listen/in only. Usage: python -I tier2_probe_d.py [tones|music|all]
"""
import math
import os
import sys

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import numpy as np  # noqa: E402
from scipy import signal  # noqa: E402

import tier2_probe as t2  # noqa: E402

FT, TOP = t2.FT, t2.TOP
_pairs = {}


def post6(fc, fs):
    hp = signal.butter(2, FT * 2 ** -0.5, "highpass", fs=fs, output="sos")
    lp = signal.butter(6, fc, "lowpass", fs=fs, output="sos")
    return np.vstack([hp, lp])


def edges(fc):
    lo, hi = 2 * FT, 2 * fc * TOP
    return lo, math.sqrt(lo * hi), hi


def pair_for(lo, hi):
    key = (round(lo, 3), round(hi, 3))
    if key not in _pairs:
        fa, fb, e = t2.design_pair(lo, hi)
        _pairs[key] = (fa, fb, e)
        print(f"  [pair {lo:.1f}-{hi:.1f} Hz: worst error {e:.2f} deg]")
    return _pairs[key][:2]


def run(x, fc, fs, kind):
    """Returns (y, peak sum of the dividers' input envelopes, post-filter)."""
    if kind == "prod":
        b = signal.sosfilt(t2.src_sos(fc, fs), x)
        post = t2.post_sos(fc, fs)
        return signal.sosfilt(post, t2.halve(b)), np.max(np.abs(b)), post
    post = post6(fc, fs)
    lo, mid, hi = edges(fc)
    if kind == "A":
        b = signal.sosfilt(t2.src_sos(fc, fs), x)
        y, a = t2.phase_halve(b, *pair_for(lo, hi), fs)
        return signal.sosfilt(post, y), np.max(a), post
    y = np.zeros_like(x)
    pk = 0.0
    for l, h in ((lo, mid), (mid, hi)):
        b = signal.sosfilt(signal.butter(4, [l, h], "bandpass", fs=fs, output="sos"), x)
        yy, a = t2.phase_halve(b, *pair_for(l, h), fs)
        y += yy
        pk += np.max(a)
    return signal.sosfilt(post, y), pk, post


KINDS = ("prod", "A", "D")


def tones(fs=48000):
    print("== bursts at the band centre, 48 kHz ==")
    for fc in (50, 63, 80, 100):
        lo, mid, hi = edges(fc)
        c = math.sqrt(lo * hi)
        n = fs * 4
        t = np.arange(n) / fs
        on, dur = fs // 2, int(0.2 * fs)
        xl = np.sin(2 * np.pi * c * t)
        xb = np.zeros(n)
        xb[on:on + dur] = np.sin(2 * np.pi * c * (t[on:on + dur] - t[on]))
        print(f"corner {fc}: source {lo:.0f}-{hi:.1f} Hz, split at {mid:.1f} Hz, test note {c:.1f} Hz")
        for kind in KINDS:
            seg = run(xl, fc, fs, kind)[0][fs * 2:]
            ss = np.median(t2.env(seg)[fs // 4:-fs // 4])
            w = np.hanning(seg.size)
            y2 = np.abs(np.fft.rfft(seg * w)) ** 2
            f = np.fft.rfftfreq(seg.size, 1 / fs)
            inb = y2[(f >= FT * 0.9) & (f <= fc)].sum()
            res = 10 * math.log10(y2[f > fc].sum() / inb)
            res3 = 10 * math.log10(y2[f > fc * 2 ** (1 / 3)].sum() / inb)
            e = t2.env(run(xb, fc, fs, kind)[0])
            t50 = np.argmax(e[on:] >= 0.5 * ss) / fs * 1000 if e.max() >= 0.5 * ss else float("nan")
            idx = np.where(e[on + dur:] > 0.1 * ss)[0]
            tail = idx.max() / fs * 1000 if idx.size else 0
            print(f"   {kind:>4}: sub {20 * math.log10(ss):+.2f} dB re the note; 50% at {t50:.0f} ms; ring {tail:.0f} ms; "
                  f"residue above corner {res:+.1f} dB, above a third-octave over it {res3:+.1f} dB")
    print("== two notes at once, corner 100 (share of 30-110 Hz energy: half of first / half of second / other) ==")
    fc = 100
    lo, mid, hi = edges(fc)
    print(f"   (D splits at {mid:.1f} Hz; a pair on one side of the split shares one divider)")
    n = fs * 20
    t = np.arange(n) / fs
    for f1, f2 in ((90, 120), (100, 126), (88, 110), (85, 160)):
        for a2 in (1.0, 0.5, 0.25):
            x = np.sin(2 * np.pi * f1 * t) + a2 * np.sin(2 * np.pi * f2 * t + 0.7)
            row = []
            for kind in KINDS:
                y = run(x, fc, fs, kind)[0][fs * 2:]
                w = np.hanning(y.size)
                y2 = np.abs(np.fft.rfft(y * w)) ** 2
                f = np.fft.rfftfreq(y.size, 1 / fs)
                tot = y2[(f >= 30) & (f <= 110)].sum()

                def b(f0):
                    return y2[(f > f0 - 0.4) & (f < f0 + 0.4)].sum()

                row.append(f"{kind} {100 * b(f1 / 2) / tot:.0f}/{100 * b(f2 / 2) / tot:.0f}/"
                           f"{100 * (1 - (b(f1 / 2) + b(f2 / 2)) / tot):.0f}")
            side = "split" if (f1 < mid) != (f2 < mid) else "same side"
            print(f"   {f1}+{f2} Hz ({side}), second {20 * math.log10(a2):+.0f} dB: " + "; ".join(row))


def music():
    import soundfile as sf
    print("== music: tracks 04, 05, 08, left channel, 60 s from 60 s in; corner by the ungated estimate ==")
    for n in (4, 5, 8):
        path = "C:/t/listen/in/%02d.wav" % n
        fs = sf.info(path).samplerate
        whole, _ = sf.read(path, dtype="float64", always_2d=True)
        fc = t2.third_octave_corner(whole.mean(axis=1), fs)
        if fc not in (50, 63, 80, 100):
            print(f"{n:02d}: corner {fc} Hz, tier 2 inadmissible")
            continue
        x = whole[60 * fs:120 * fs, 0]
        srcb = signal.sosfilt(t2.src_sos(fc, fs), x)
        dec = max(1, fs // 2000)
        smooth = signal.butter(2, 30, fs=fs, output="sos")
        es = signal.sosfilt(smooth, np.abs(srcb))[::dec]
        print(f"{n:02d}: fs {fs}, corner {fc}")
        for kind in KINDS:
            y, p, post = run(x, fc, fs, kind)
            big = t2.l1(post, fs)
            ey = signal.sosfilt(smooth, np.abs(y))[::dec]
            a, b = es - es.mean(), ey - ey.mean()
            cc = [np.dot(a[:a.size - k], b[k:]) for k in range(0, int(0.8 * fs / dec))]
            lag = int(np.argmax(cc)) * dec / fs * 1000
            f, pw = signal.welch(y, fs, nperseg=1 << 16)
            inb = pw[(f >= FT * 0.9) & (f <= fc)].sum()
            res3 = 10 * math.log10(pw[f > fc * 2 ** (1 / 3)].sum() / inb)
            sub = 20 * math.log10(math.sqrt(inb * (f[1] - f[0])))
            eff = sub - 20 * math.log10(big * p)
            print(f"   {kind:>4}: lag {lag:.0f} ms; residue above a third-octave over the corner {res3:+.1f} dB; "
                  f"sub {sub:+.1f} dBFS rms; bound {20 * math.log10(big * p):+.1f} dB; peak/bound "
                  f"{20 * math.log10(np.max(np.abs(y)) / (big * p)):+.1f} dB; sub per unit of bound {eff:+.1f} dB")


if __name__ == "__main__":
    what = sys.argv[1] if len(sys.argv) > 1 else "all"
    if what in ("tones", "all"):
        tones()
    if what in ("music", "all"):
        music()
