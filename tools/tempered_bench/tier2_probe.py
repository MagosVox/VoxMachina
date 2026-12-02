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

"""Tier 2 probe (report only, not a golden).

Compares the production sub-octave path (render.synth_filters + render.halve), the gentle post-filter, and a
phase-halving divider (an all-pass pair for quadrature, out = sign*sqrt(A*(A+I)/2), a low-order post-filter).
Reads the listening inputs under C:/t/listen/in only. Usage: python tier2_probe.py [tones|music]
"""
import math
import sys

import numpy as np
from scipy import optimize, signal

FT = 40.0
TOP = 2 ** (-1 / 6)


def src_sos(fc, fs):
    return signal.butter(4, [2 * FT, 2 * fc * TOP], "bandpass", fs=fs, output="sos")


def post_sos(fc, fs, gentle=False):
    wp = [FT, fc * TOP]
    ws = [FT * 2 ** -0.5, fc * (2 ** (1 / 3) if gentle else 1.0)]
    att = 40 if gentle else 60
    n, wn = signal.ellipord(wp, ws, 0.5, att, fs=fs)
    return signal.ellip(n, 0.5, att, wn, "bandpass", fs=fs, output="sos")


def mild_sos(fc, fs, order=2):
    """The phase-halver's post-filter: Butterworth high-pass at the stop floor and low-pass at the corner."""
    hp = signal.butter(order, FT * 2 ** -0.5, "highpass", fs=fs, output="sos")
    lp = signal.butter(order, fc, "lowpass", fs=fs, output="sos")
    return np.vstack([hp, lp])


def halve(b):
    up = np.zeros_like(b, dtype=bool)
    up[1:] = (b[:-1] < 0) & (b[1:] >= 0)
    return np.abs(b) * (1.0 - 2.0 * (np.cumsum(up) % 2))


def ap_coeff(fb, fs):
    t = math.tan(math.pi * fb / fs)
    return (t - 1.0) / (t + 1.0)


def ap_run(x, fbs, fs):
    y = x
    for fb in fbs:
        a = ap_coeff(fb, fs)
        y = signal.lfilter([a, 1.0], [1.0, a], y)
    return y


def ap_phase(f, fbs, fs):
    z = np.exp(1j * 2 * np.pi * f / fs)
    h = np.ones_like(z)
    for fb in fbs:
        a = ap_coeff(fb, fs)
        h = h * (a + 1 / z) / (1 + a / z)
    return np.unwrap(np.angle(h))


def design_pair(lo, hi, fs=48000, n=2):
    f = np.geomspace(lo, hi, 200)

    def err(p):
        d = ap_phase(f, np.exp(p[:n]), fs) - ap_phase(f, np.exp(p[n:]), fs)
        return np.max(np.abs(np.degrees(d) - 90.0))

    best = None
    rng = np.random.default_rng(1)
    for _ in range(60):
        p0 = np.log(np.sort(rng.uniform(10, 1500, 2 * n)))
        r = optimize.minimize(err, p0, method="Nelder-Mead", options={"xatol": 1e-6, "fatol": 1e-7, "maxiter": 6000})
        if best is None or r.fun < best.fun:
            best = r
    return np.exp(best.x[:n]), np.exp(best.x[n:]), best.fun


def phase_halve(band, fa, fb, fs):
    i = ap_run(band, fa, fs)
    q = ap_run(band, fb, fs)
    a = np.hypot(i, q)
    wrap = np.zeros_like(band, dtype=bool)
    wrap[1:] = (i[1:] < 0) & (np.signbit(q[1:]) != np.signbit(q[:-1]))
    sign = 1.0 - 2.0 * (np.cumsum(wrap) % 2)
    return sign * np.sqrt(np.maximum(a * (a + i) / 2.0, 0.0)), a


def post_for(kind, fc, fs):
    if kind == "prod":
        return post_sos(fc, fs)
    if kind == "gentle":
        return post_sos(fc, fs, True)
    return mild_sos(fc, fs)


def chain(x, fc, fs, kind, pair):
    b = signal.sosfilt(src_sos(fc, fs), x)
    if kind in ("prod", "gentle"):
        return signal.sosfilt(post_for(kind, fc, fs), halve(b)), np.max(np.abs(b))
    y, a = phase_halve(b, pair[0], pair[1], fs)
    return signal.sosfilt(post_for(kind, fc, fs), y), np.max(a)


def l1(sos, fs):
    imp = np.zeros(fs * 20)
    imp[0] = 1
    return np.abs(signal.sosfilt(sos, imp)).sum()


def env(y):
    return np.abs(signal.hilbert(y))


def tones(pair, fs=48000):
    print("== bursts and tones, 48 kHz ==")
    for fc in (50, 63, 80, 100):
        lo, hi = FT, fc * TOP
        c = math.sqrt(lo * hi)
        n = fs * 4
        t = np.arange(n) / fs
        on = fs // 2
        dur = int(0.2 * fs)
        xl = np.sin(2 * np.pi * 2 * c * t)
        xb = np.zeros(n)
        xb[on:on + dur] = np.sin(2 * np.pi * 2 * c * (t[on:on + dur] - t[on]))
        for kind in ("prod", "gentle", "phase"):
            seg = chain(xl, fc, fs, kind, pair)[0][fs * 2:]
            ss = np.median(env(seg)[fs // 4:-fs // 4])
            w = np.hanning(seg.size)
            y2 = np.abs(np.fft.rfft(seg * w)) ** 2
            f = np.fft.rfftfreq(seg.size, 1 / fs)
            res = 10 * math.log10(y2[f > fc].sum() / y2[(f >= lo * 0.9) & (f <= fc)].sum())
            e = env(chain(xb, fc, fs, kind, pair)[0])
            t50 = np.argmax(e[on:] >= 0.5 * ss) / fs * 1000 if e.max() >= 0.5 * ss else float("nan")
            idx = np.where(e[on + dur:] > 0.1 * ss)[0]
            tail = idx.max() / fs * 1000 if idx.size else 0
            print(f"corner {fc:>3} {kind:>6}: sub level {20 * math.log10(ss):+.2f} dB re the note; 50% at {t50:.0f} ms; "
                  f"ring {tail:.0f} ms; l1 {l1(post_for(kind, fc, fs), fs):.3f}; residue above corner {res:+.1f} dB")
    print("== two notes at once, corner 100 (share of in-band energy: half of first / half of second / other) ==")
    fc = 100
    n = fs * 20
    t = np.arange(n) / fs
    for f1, f2 in ((90, 120), (100, 126), (88, 110), (85, 160)):
        for a2 in (1.0, 0.5, 0.25):
            x = np.sin(2 * np.pi * f1 * t) + a2 * np.sin(2 * np.pi * f2 * t + 0.7)
            row = []
            for kind in ("prod", "phase"):
                y = chain(x, fc, fs, kind, pair)[0][fs * 2:]
                w = np.hanning(y.size)
                y2 = np.abs(np.fft.rfft(y * w)) ** 2
                f = np.fft.rfftfreq(y.size, 1 / fs)
                tot = y2[(f >= 30) & (f <= 110)].sum()

                def b(f0):
                    return y2[(f > f0 - 0.4) & (f < f0 + 0.4)].sum()

                row.append(f"{kind} {100 * b(f1 / 2) / tot:.0f}% / {100 * b(f2 / 2) / tot:.0f}% / "
                           f"{100 * (1 - (b(f1 / 2) + b(f2 / 2)) / tot):.0f}%")
            print(f"{f1}+{f2} Hz, second {20 * math.log10(a2):+.0f} dB: " + "; ".join(row))


def third_octave_corner(x, fs):
    f, p = signal.welch(x, fs, nperseg=1 << 16)
    nom = [20, 25, 31.5, 40, 50, 63, 80, 100, 125]
    b = []
    for c in nom:
        m = (f >= c * 2 ** (-1 / 6)) & (f < c * 2 ** (1 / 6))
        b.append(10 * math.log10(p[m].sum() + 1e-30))
    ref = 10 * math.log10((10 ** (b[7] / 10) + 10 ** (b[8] / 10)) / 2)
    idx = 7
    for i in range(6, -1, -1):
        if b[i] >= ref - 8.0:
            idx = i
        else:
            break
    return nom[idx]


def music(pair):
    import soundfile as sf
    print("== music (left channel, 60 s from 60 s in; corner by an ungated estimate, not the scan's) ==")
    for n in range(1, 9):
        path = "C:/t/listen/in/%02d.wav" % n
        fs = sf.info(path).samplerate
        whole, _ = sf.read(path, dtype="float64", always_2d=True)
        fc = third_octave_corner(whole.mean(axis=1), fs)
        if fc not in (50, 63, 80, 100):
            print(f"{n:02d}: corner {fc} Hz, tier 2 inadmissible")
            continue
        x = whole[60 * fs:120 * fs, 0]
        srcb = signal.sosfilt(src_sos(fc, fs), x)
        dec = max(1, fs // 2000)
        smooth = signal.butter(2, 30, fs=fs, output="sos")
        es = signal.sosfilt(smooth, np.abs(srcb))[::dec]
        print(f"{n:02d}: fs {fs}, corner {fc}")
        for kind in ("prod", "gentle", "phase"):
            y, p = chain(x, fc, fs, kind, pair)
            big = l1(post_for(kind, fc, fs), fs)
            ey = signal.sosfilt(smooth, np.abs(y))[::dec]
            a, b = es - es.mean(), ey - ey.mean()
            cc = [np.dot(a[:a.size - k], b[k:]) for k in range(0, int(0.8 * fs / dec))]
            lag = int(np.argmax(cc)) * dec / fs * 1000
            f, pw = signal.welch(y, fs, nperseg=1 << 16)
            inb = pw[(f >= FT * 0.9) & (f <= fc)].sum()
            res = 10 * math.log10(pw[f > fc].sum() / inb)
            below = 10 * math.log10(pw[f < FT * 2 ** -0.5].sum() / inb)
            eff = 20 * math.log10(math.sqrt(inb * (f[1] - f[0])) / (big * p))
            print(f"   {kind:>6}: lag {lag:.0f} ms; residue above corner {res:+.1f} dB, below 28 Hz {below:+.1f} dB; "
                  f"peak/bound {20 * math.log10(np.max(np.abs(y)) / (big * p)):+.1f} dB; sub per unit of bound {eff:+.1f} dB")


if __name__ == "__main__":
    fa, fb, e = design_pair(80.0, 2 * 100 * TOP)
    print("all-pass pair for 80-178 Hz: branch A", np.round(np.sort(fa), 2), "Hz, branch B", np.round(np.sort(fb), 2),
          f"Hz, worst error {e:.2f} deg")
    for rate in (44100, 96000, 768000):
        fg = np.geomspace(80, 178.2, 200)
        d = np.degrees(ap_phase(fg, fa, rate) - ap_phase(fg, fb, rate)) - 90
        print(f"  same break frequencies at {rate}: worst error {np.max(np.abs(d)):.2f} deg")
    what = sys.argv[1] if len(sys.argv) > 1 else "all"
    if what in ("tones", "all"):
        tones((fa, fb))
    if what in ("music", "all"):
        music((fa, fb))
