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

"""The divider's rate term ε_A.

    python -I tools/tempered_bench/eps_a_bench.py [--no-wav] [--wav-seconds 12] [--rates 8000,44100,...]

The scan measures P_A, the peak of the phase-halving divider's envelope A = sqrt(I² + Q²), at the FILE's rate; the stage
runs at the session's. A is not the same figure at two rates: the all-pass pair's quadrature error moves with the bilinear
warp (0.022 deg at 768 kHz, 0.51 deg at 8 kHz), the source band-pass's edges warp, and the two sampling grids meet a note's
peak at different phases. ε_A is the supremum over the family rates of

    peak(A at the spec rate) / P_A(at the source rate) - 1,

and since a file may sit at any family rate and a session at any other, the supremum over ordered rate pairs of a signal is
max over rates of P_A / min over rates of P_A, per signal and corner. Signals (each through all four admissible corners'
chains, the source band alone selecting what reaches the divider):
  - synthetic, closed-form so they sample identically at every rate: tones at both edges of the source band and on its
    skirts, at the centre; bursts (40 ms, 200 ms); two-tone (equal level, and 2:1); a kick train (a chirp falling 105 -> 45 Hz
    under an exponential decay); noise (120 fixed random-phase sinusoids 20-450 Hz, normalised by the sum of their amplitudes so the same at every rate);
  - the eight listening inputs under C:/t/listen/in (read only those), a window of --wav-seconds from 60 s in, both channels
    (P_A is the larger channel's peak), resampled from the file's rate to every family rate by `resample_poly`.
Both the family-wide figure (max over rates / min over rates) and, for the WAVs, the file-rate-to-spec-rate supremum are
reported. The pinned constant is `TemperedConstants.EPSILON_A`. Never reads D:\\Music.
"""
import math
import os
import sys
import time
from fractions import Fraction

import numpy as np
from scipy import signal

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, HERE)

import phase_halver as ph  # noqa: E402

RATES = (8000, 11025, 12000, 16000, 22050, 24000, 32000, 44100, 48000, 88200, 96000, 176400, 192000, 352800, 384000,
         705600, 768000)
CORNERS = (50.0, 63.0, 80.0, 100.0)
WAV_DIR = "C:/t/listen/in"


def peak_a(x, fs, corner):
    """P_A of one channel x at rate fs: the sample peak of A through the production units' scipy reference."""
    _, a, _ = ph.synth(x[:, None] if x.ndim == 1 else x, fs, corner)
    return float(a.max())


def synthetic(fs, corner):
    """name -> mono signal at fs, closed form in t (so every rate samples the same continuous-time signal)."""
    lo, hi = 2 * ph.F_T, 2 * corner * ph.TOP
    mid = math.sqrt(lo * hi)
    out = {}

    def tone(f, secs=2.0, a=0.5, phase=0.0):
        t = np.arange(int(secs * fs)) / fs
        return a * np.sin(2 * np.pi * f * t + phase)

    out["tone at the band's low edge"] = tone(lo)
    out["tone at the band's high edge"] = tone(hi)
    out["tone on the low skirt"] = tone(lo * 0.85)
    out["tone on the high skirt"] = tone(hi * 1.15)
    out["tone at the centre"] = tone(mid)
    out["tone at the centre, odd phase"] = tone(mid, phase=1.234)
    for ms in (40, 200):
        t = np.arange(int(1.0 * fs)) / fs
        x = np.zeros_like(t)
        on = (t >= 0.2) & (t < 0.2 + ms / 1000.0)
        x[on] = 0.5 * np.sin(2 * np.pi * mid * (t[on] - 0.2))
        out["burst %d ms at the centre" % ms] = x
    t = np.arange(int(3.0 * fs)) / fs
    out["two tones, equal"] = 0.25 * np.sin(2 * np.pi * mid * 0.9 * t) + 0.25 * np.sin(2 * np.pi * mid * 1.1 * t + 0.7)
    out["two tones, 2:1"] = 0.33 * np.sin(2 * np.pi * mid * 0.85 * t) + 0.17 * np.sin(2 * np.pi * mid * 1.2 * t + 0.7)
    x = np.zeros_like(t)
    for h0 in np.arange(0.05, 2.9, 0.25):
        m = t >= h0
        tt = t[m] - h0
        ph_ = 2 * np.pi * (45.0 * tt + 60.0 * 0.02 * (1.0 - np.exp(-tt / 0.02)))
        x[m] += 0.6 * np.exp(-tt / 0.07) * np.sin(ph_)
    out["kick train"] = x
    out["noise"] = noise(fs)
    return out


_NOISE = {}


def noise(fs):
    """120 fixed random-phase sinusoids 20-450 Hz, 2 s: the same continuous-time signal at every rate (cached per rate)."""
    if fs not in _NOISE:
        rng = np.random.default_rng(20261113)
        freqs = rng.uniform(20.0, 450.0, 120)
        phases = rng.uniform(0.0, 2 * np.pi, 120)
        amps = rng.uniform(0.5, 1.0, 120)
        tt = np.arange(int(2.0 * fs)) / fs
        x = np.zeros(tt.size)
        for f, p, a in zip(freqs, phases, amps):
            x += a * np.sin(2 * np.pi * f * tt + p)
        _NOISE[fs] = 0.5 * x / (amps.sum())
    return _NOISE[fs]


def read_wav(path, seconds):
    import soundfile as sf
    info = sf.info(path)
    start = min(60 * info.samplerate, max(0, info.frames - int(seconds * info.samplerate)))
    x, fs = sf.read(path, start=start, frames=int(seconds * info.samplerate), dtype="float64", always_2d=True)
    return x, fs


def resample(x, fs_from, fs_to):
    if fs_from == fs_to:
        return x
    r = Fraction(fs_to, fs_from)
    return signal.resample_poly(x, r.numerator, r.denominator, axis=0)


def wav_job(arg):
    """One listening input through all four corners at every rate: (n, file rate, family-wide ε, file-rate-to-any-rate ε, where)."""
    n, seconds, rates = arg
    x, fs0 = read_wav("%s/%02d.wav" % (WAV_DIR, n), seconds)
    resampled = {fs: resample(x, fs0, fs) for fs in sorted(set(rates) | {fs0})}
    fam = nat = 0.0
    line_at = ""
    for corner in CORNERS:
        pa = {fs: max(peak_a(y[:, c], fs, corner) for c in range(y.shape[1])) for fs, y in resampled.items()}
        v = [pa[f] for f in rates]
        fam = max(fam, max(v) / min(v) - 1.0)
        nat_c = max(pa[f] / pa[fs0] for f in rates) - 1.0
        if nat_c > nat:
            nat = nat_c
            line_at = "corner %d" % corner
    return n, fs0, fam, nat, line_at


def main():
    args = sys.argv[1:]
    rates = RATES
    wav_seconds = 12.0
    do_wav = "--no-wav" not in args
    if "--wav-seconds" in args:
        wav_seconds = float(args[args.index("--wav-seconds") + 1])
    if "--rates" in args:
        rates = tuple(int(v) for v in args[args.index("--rates") + 1].split(","))
    started = time.time()
    worst = (0.0, "")
    print("== synthetic: family-wide max P_A / min P_A - 1, per kind (worst corner) ==")
    table = {}
    for corner in CORNERS:
        per_rate = {}
        for fs in rates:
            for name, x in synthetic(fs, corner).items():
                per_rate.setdefault(name, []).append(peak_a(x, fs, corner))
        for name, v in per_rate.items():
            r = max(v) / min(v) - 1.0
            table.setdefault(name, []).append((r, corner, rates[int(np.argmax(v))], rates[int(np.argmin(v))]))
            if r > worst[0]:
                worst = (r, "synthetic '%s', corner %d, max at %d Hz, min at %d Hz" % (name, corner, rates[int(np.argmax(v))], rates[int(np.argmin(v))]))
    for name, rows in table.items():
        r, corner, hi_rate, lo_rate = max(rows)
        print("  %-32s %+.5f  (corner %d: max at %d Hz, min at %d Hz)" % (name, r, corner, hi_rate, lo_rate))
    synthetic_worst = worst[0]
    print("synthetic worst: %+.5f  [%s]  (%.0f s)" % (worst[0], worst[1], time.time() - started))
    native_worst = 0.0
    if do_wav:
        print("== the listening inputs (%.0f s from 60 s in, both channels) ==" % wav_seconds)
        from concurrent.futures import ProcessPoolExecutor
        with ProcessPoolExecutor(max_workers=8) as pool:
            results = list(pool.map(wav_job, [(n, wav_seconds, rates) for n in range(1, 9)]))
        for n, fs0, fam, nat, line_at in results:
            print("  %02d: file rate %6d Hz  family-wide %+.5f   file-rate -> any rate %+.5f (%s)" % (n, fs0, fam, nat, line_at))
            if fam > worst[0]:
                worst = (fam, "wav %02d" % n)
            native_worst = max(native_worst, nat)
    print("EPSILON_A_MEASURED (family-wide supremum): %+.5f  [%s]" % (worst[0], worst[1]))
    print("  of which synthetic %+.5f; the listening inputs' file-rate -> any rate %+.5f" % (synthetic_worst, native_worst))
    print("total %.0f s" % (time.time() - started))


if __name__ == "__main__":
    main()
