#!/usr/bin/env python3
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

"""
DSD→PCM FIR filter coefficient generator.

Generates Kaiser-windowed sinc lowpass filter coefficients for the
sovereign DSD decimator. Outputs can be verified against the native
C++ implementation's runtime-computed coefficients.

Usage:
    python dsd_filter_design.py [--taps 256] [--ratio 64] [--beta 8.0]

Reproducible filter design.
"""

import argparse
import math
import os
import sys


def bessel_i0(x: float) -> float:
    """Modified Bessel function of the first kind, order 0."""
    total = 1.0
    term = 1.0
    for k in range(1, 200):
        term *= (x * x) / (4.0 * k * k)
        total += term
        if term < 1e-12 * total:
            break
    return total


def design_kaiser_sinc(taps: int, decimation_ratio: int, beta: float) -> list:
    """
    Design a Kaiser-windowed sinc lowpass FIR filter.

    Args:
        taps: Number of filter coefficients (must be multiple of 8).
        decimation_ratio: DSD bits per output PCM sample.
        beta: Kaiser window shape parameter.

    Returns:
        List of normalized float coefficients (unity DC gain).
    """
    cutoff = 0.45 / decimation_ratio
    M = taps - 1
    I0_beta = bessel_i0(beta)

    coeffs = []
    for n in range(taps):
        x = n - M / 2.0
        if abs(x) < 1e-10:
            sinc = 2.0 * cutoff
        else:
            sinc = math.sin(2.0 * math.pi * cutoff * x) / (math.pi * x)

        window_arg = 2.0 * n / M - 1.0
        window = bessel_i0(beta * math.sqrt(1.0 - window_arg * window_arg)) / I0_beta
        coeffs.append(sinc * window)

    # Normalize to unity DC gain
    total = sum(coeffs)
    coeffs = [c / total for c in coeffs]
    return coeffs


def analyze_filter(coeffs: list, decimation_ratio: int):
    """Print filter analysis: passband, stopband, transition width."""
    import numpy as np

    taps = len(coeffs)
    # Frequency response via FFT (zero-padded for resolution)
    nfft = 8192
    H = np.fft.rfft(coeffs, n=nfft)
    mag = 20 * np.log10(np.abs(H) + 1e-20)
    freqs = np.arange(len(H)) / nfft  # normalized frequency (0 to 0.5)

    # Find -3dB point
    passband_idx = np.where(mag < -3.0)[0]
    if len(passband_idx) > 0:
        f_3db = freqs[passband_idx[0]]
        print(f"  -3dB frequency: {f_3db:.6f} (normalized)")
        print(f"  -3dB at output: {f_3db * decimation_ratio * 44100:.0f} Hz (if output=44.1kHz)")

    # Stopband attenuation (above 0.5/decimation_ratio)
    stopband_start = int(0.5 / decimation_ratio * nfft)
    if stopband_start < len(mag):
        stopband_atten = np.min(mag[stopband_start:])
        print(f"  Stopband attenuation: {stopband_atten:.1f} dB")

    # Passband ripple
    passband_end = int(0.4 / decimation_ratio * nfft)
    if passband_end > 0:
        passband_ripple = np.max(mag[:passband_end]) - np.min(mag[:passband_end])
        print(f"  Passband ripple: {passband_ripple:.3f} dB")


# ---------------------------------------------------------------------------
# PCM -> DSD modulator design tooling.
#
# Everything below designs the two NOVEL native units' constants:
#   * the delta-sigma noise transfer functions (one per DSD rate), and
#   * the multistage interpolation chain (halfband x2 stages + the exact
#     147/80 rational front end for the 48 kHz family).
# `--modulator-tables` prints the design report; `--emit-tables PATH` writes
# the generated C++ header consumed by dsd_modulator.cpp / dsd_oversampler.cpp;
# `--check-tables PATH` regenerates in memory and compares with the header at PATH
# byte for byte (exit status 1 on a difference) -- the regeneration check that pins
# every coefficient literal the loops depend on.
# Two table profiles exist. "shaped" (the default) is the current design: tuned
# loops, a soxr-class general-FIR stage 0 in the 44.1 kHz family, a soxr-class
# 147/80 prototype and 190 dB halfband tails sized to the absolute stopband
# start of stage 0. "--as-built" selects the as-built constants and regenerates
# the as-built header byte-for-byte (kept so that property can be checked).
# The C++ units rebuild the FIR prototypes at create() from the (K, beta) /
# (Lp, beta) rows emitted here, with the SAME formulas as halfband_taps() and
# rational_prototype() below (the dsd_decimator precedent: runtime design,
# tool verification). Requires numpy.
# ---------------------------------------------------------------------------

#: Audio band the whole chain is specified over (Hz).
AUDIO_BAND_HZ = 20000.0
#: Passband edge as a fraction of the SOURCE rate: 20 kHz of a 44.1 kHz source.
PASS_FRACTION = AUDIO_BAND_HZ / 44100.0
#: Stopband attenuation every interpolation stage must reach (dB).
STOP_ATTEN_DB = 130.0
#: Passband ripple ceiling, peak deviation from unity gain (dB).
PASS_RIPPLE_DB = 5.0e-4
#: Rational front end of the 48 kHz family: 48 k * 147/80 = 88.2 k.
RATIONAL_P = 147
RATIONAL_Q = 80

# ---- the "shaped" profile ----------------------------------------------------------------
#: Stopband attenuation of every halfband tail stage (dB) and its passband ripple ceiling (dB).
SHAPED_STOP_ATTEN_DB = 190.0
SHAPED_PASS_RIPPLE_DB = 1e-07
#: Kaiser beta search ceiling of the shaped halfband tails (the as-built search stops at 17).
SHAPED_BETA_MAX = 26.0
#: Carried-band edge as a fraction of the source rate used by the shaped checks (matches the bench's 0.4535).
SHAPED_EDGE_FRACTION = 0.4535
#: Reference rates of the two families (Hz).
RATE_44 = 44100.0
RATE_48 = 48000.0
#: Stage 0 of the 44.1 kHz family: a general linear-phase x2 FIR at 88.2 kHz (N = 2*M + 1 taps, DC gain 2),
#: Kaiser-windowed sinc with cutoff FC_HZ. Its transition is placed where libsoxr VHQ's lies: the carried
#: top octave (gain at 20.5/21/21.5/22 kHz at or above soxr's) with mirror images at or below soxr's.
#: STOP_EDGE_HZ is the absolute frequency beyond which |H0| <= -(SHAPED_STOP_ATTEN_DB - 4) dB (asserted
#: in verify_stage0); the halfband tails are sized to carry that edge.
STAGE0_44 = dict(m=340, fc_hz=21214.0, beta=20.25, stop_edge_hz=22107.0)
#: The 147/80 prototype of the 48 kHz family: taps per phase, Kaiser beta, cutoff as a fraction of the source
#: Nyquist, and its absolute stopband start (asserted in verify_rational).
RATIONAL_SHAPED = dict(lp=330, beta=21.0, cut=0.9594, stop_edge_hz=24000.0)

#: DSD bit rates and the chosen loop (order, out-of-band gain) per rate.
DSD_LOOPS = (
    ("DSD64", 2822400.0, 7, 1.3),
    ("DSD128", 5644800.0, 4, 1.3),
    ("DSD256", 11289600.0, 3, 1.3),
    ("DSD512", 22579200.0, 3, 1.3),
)

#: The tuned loops of the "shaped" profile, one per DSD rate. A loop is fixed by its NTF zeros and poles:
#: zeros on the unit circle at +-ZEROS_HZ (plus a zero at DC when the order is odd); poles as conjugate
#: pairs r*exp(+-j*theta) given as (r, theta rad), plus one real pole when the order is odd.
#: The values are literal design data, FROZEN here (the toolbox OZ2 precedent): they were found offline by an
#: optimiser (minimising max|NTF| -- the out-of-band gain, hence the largest stable input -- subject to a mask on
#: max|NTF| over 0.5..19.5 kHz, a ceiling on mean|NTF|^2 over 20..100 kHz and pole radius <= 0.99),
#: and the optimiser is NOT run here: --emit-tables needs numpy only,
#: and the table regenerates byte-for-byte. Replacing a row (a different design for one rate) is a change to this
#: table and a regeneration, nothing else: the unit is data-driven for orders 3..8.
#: DSD128/256/512 rows (ladder-2 search): minimise mean|NTF|^2 over 20..100 kHz subject to max|NTF| <= an OBG cap, the same in-band mask and pole radius <= 0.99; the cap is
#: set so that the ramp sweep minimum (36 points, lifted clamp) is >= 0.6325 = the input clamp 0.62 + one resolution step.
#: Row: (name, bit rate Hz, order, zeros_hz, poles, real_pole).
TUNED_LOOPS = (
    ('DSD64', 2822400.0, 8,  # mask -122 dB, u20 ceiling -1.5 dB, radius <= 0.99
     (4054.893596121615, 16482.71433428791, 11266.492490145447, 19170.19856109101),
     ((0.7890307731055375, 0.12609974479160577), (0.9378761632586161, 0.17649505664986614), (0.9900119025814884, 0.095745815099239), (0.9900119025814885, 0.09484116534341575)),
     None),
    ('DSD128', 5644800.0, 7,  # C1 row: OBG cap 1.38, mean|NTF|^2 20..100 kHz <= -29.5 dB, in band -144.8 dB, ramp sweep minimum 0.6541, radius <= 0.99
     (15404.869361953746, 8740.40258551934, 19175.927016166792),
     ((0.8761614111660767, 0.21366470930024298), (0.9865174680834127, 0.15005752127124994), (0.99, 0.03962621356778267)),
     0.7154162488194229),
    ('DSD256', 11289600.0, 6,  # C1 row: OBG cap 1.31, mean|NTF|^2 20..100 kHz <= -60 dB, in band -170.6 dB, ramp sweep minimum 0.7266, radius <= 0.99
     (4788.614262529727, 18679.358437663534, 13262.151538410386),
     ((0.99, 0.10630237495631892), (0.8068628385230516, 0.1363064436451729), (0.9564600203982718, 0.14213014792216647)),
     None),
    ('DSD512', 22579200.0, 6,  # C1 row: OBG cap 1.31, mean|NTF|^2 20..100 kHz <= -98 dB, in band -200.4 dB, ramp sweep minimum 0.7137, radius <= 0.99
     (18675.087362124228, 4781.0754510126835, 13247.916613114743),
     ((0.9573855225322803, 0.13927862808844474), (0.99, 0.10704047277433903), (0.806855779475169, 0.14165361761406384)),
     None),
    ('DSD1024', 45158400.0, 6,  # C1 row: OBG cap 1.285, mean|NTF|^2 20..100 kHz <= -151 dB, in band -173.5 dB, ramp sweep minimum 0.7470, radius <= 0.99
     (51093.28405868353, 11099.264538862273, 91871.83908943516),
     ((0.8207109399381102, 0.12556442200179851), (0.9586494468579118, 0.12960219325748545), (0.99, 0.10071112725118853)),
     None),
)


def halfband_taps(k: int, beta: float) -> list:
    """Odd-offset taps c_j (offsets 1,3,..,2k+1) of a Kaiser-windowed halfband
    interpolator, length 4k+3, centre tap 1. Normalised so 1 + 2*sum(c) == 2
    (unity gain after the zero-stuffing loss)."""
    mid = 2 * k + 1
    i0b = bessel_i0(beta)
    taps = []
    for j in range(k + 1):
        i = 2 * j + 1
        sinc = ((-1.0) ** j) / (math.pi * i / 2.0)
        arg = i / mid
        win = bessel_i0(beta * math.sqrt(max(0.0, 1.0 - arg * arg))) / i0b
        taps.append(sinc * win)
    total = sum(taps)
    return [t * 0.5 / total for t in taps]


def halfband_response(taps: list, freqs):
    """|H| / 2 of the halfband at freqs (cycles per OUTPUT sample, 0..0.5)."""
    import numpy as np
    f = np.asarray(freqs, dtype=float)
    h = np.ones_like(f)
    for j, c in enumerate(taps):
        h = h + 2.0 * c * np.cos(2.0 * np.pi * f * (2 * j + 1))
    return np.abs(h) / 2.0


def halfband_margins(taps: list, rho: float):
    """(stop attenuation dB, passband peak deviation dB) for a stage whose
    content edge is rho * (stage input rate)."""
    import numpy as np
    fp = rho / 2.0
    fs = (1.0 - rho) / 2.0
    pb = halfband_response(taps, np.linspace(0.0, fp, 4096))
    sb = halfband_response(taps, np.linspace(fs, 0.5, 16384))
    stop = -20.0 * np.log10(np.max(sb) + 1e-300)
    ripple = float(np.max(np.abs(20.0 * np.log10(pb))))
    return stop, ripple


def design_halfband_stage(rho: float, stop_db=None, ripple_db=None, beta_max: float = 17.0):
    """Smallest K (then best beta) meeting stop_db / ripple_db (default STOP_ATTEN_DB / PASS_RIPPLE_DB; beta
    searched on a 0.125 grid from 2 to beta_max)."""
    stop_db = STOP_ATTEN_DB if stop_db is None else stop_db
    ripple_db = PASS_RIPPLE_DB if ripple_db is None else ripple_db
    nbeta = int(round((beta_max - 2.0) / 0.125)) + 1
    for k in range(0, 200):
        best = None
        for step in range(0, nbeta):
            beta = 2.0 + 0.125 * step
            taps = halfband_taps(k, beta)
            stop, ripple = halfband_margins(taps, rho)
            if stop >= stop_db and ripple <= ripple_db:
                margin = min(stop - stop_db, 20.0 * (ripple_db - ripple) / ripple_db)
                if best is None or margin > best[0]:
                    best = (margin, beta, stop, ripple)
        if best is not None:
            return k, best[1], best[2], best[3]
    raise RuntimeError("no halfband meets the spec for rho=%g" % rho)


def rational_prototype(lp: int, beta: float, cut: float = 1.0) -> list:
    """Kaiser-windowed sinc prototype for the exact P/Q front end, length
    lp*P at the P-times-upsampled rate, cutoff at cut * the source Nyquist
    (cut = 1 is the as-built prototype), normalised to sum P (unity passband gain per phase)."""
    n = lp * RATIONAL_P
    c = (n - 1) / 2.0
    i0b = bessel_i0(beta)
    h = []
    for i in range(n):
        x = i - c
        t = x / RATIONAL_P
        sinc = 1.0 if abs(t) < 1e-12 else math.sin(math.pi * cut * t) / (math.pi * cut * t)
        arg = (i - c) / c
        win = bessel_i0(beta * math.sqrt(max(0.0, 1.0 - arg * arg))) / i0b
        h.append(sinc * win)
    total = sum(h)
    return [v * RATIONAL_P / total for v in h]


def rational_margins(h: list):
    """(stop attenuation dB, passband peak deviation dB) of the rational
    prototype; passband 0..PASS_FRACTION*S, stopband (1-PASS_FRACTION)*S..."""
    import numpy as np
    nfft = 1 << 21
    spec = np.abs(np.fft.rfft(np.asarray(h), n=nfft)) / RATIONAL_P
    freq = np.arange(len(spec)) / nfft           # cycles per sample at P*S
    pb = spec[freq <= PASS_FRACTION / RATIONAL_P]
    sb = spec[freq >= (1.0 - PASS_FRACTION) / RATIONAL_P]
    stop = -20.0 * np.log10(np.max(sb) + 1e-300)
    ripple = float(np.max(np.abs(20.0 * np.log10(pb))))
    return stop, ripple


def design_rational_stage():
    """Smallest taps-per-phase Lp (then best beta) meeting the spec."""
    for lp in range(40, 400, 2):
        best = None
        for step in range(0, 25):
            beta = 11.0 + 0.5 * step
            h = rational_prototype(lp, beta)
            stop, ripple = rational_margins(h)
            if stop >= STOP_ATTEN_DB and ripple <= PASS_RIPPLE_DB:
                margin = min(stop - STOP_ATTEN_DB, 20.0 * (PASS_RIPPLE_DB - ripple) / PASS_RIPPLE_DB)
                if best is None or margin > best[0]:
                    best = (margin, beta, stop, ripple)
        if best is not None:
            return lp, best[1], best[2], best[3]
    raise RuntimeError("no rational prototype meets the spec")


def butterworth_hp_poles(order: int, wc: float) -> list:
    """z-plane poles of a digital Butterworth high-pass (bilinear transform,
    cutoff wc rad/sample)."""
    import numpy as np
    omega = math.tan(wc / 2.0)
    poles = []
    for k in range(order):
        s_lp = np.exp(1j * math.pi * (2 * k + order + 1) / (2.0 * order))
        s_hp = omega / s_lp
        poles.append((1.0 + s_hp) / (1.0 - s_hp))
    return poles


def design_ntf(order: int, fs: float, obg: float, band_hz: float = AUDIO_BAND_HZ):
    """Delta-sigma NTF: unit-circle zeros at the scaled Legendre roots (minimum
    in-band energy), Butterworth high-pass poles bisected so max|NTF| == obg.
    Returns (num, den, wc): monic polynomials, highest power first."""
    import numpy as np
    from numpy.polynomial import legendre
    wb = 2.0 * math.pi * band_hz / fs
    c = np.zeros(order + 1)
    c[order] = 1.0
    zeros = np.exp(1j * wb * np.sort(legendre.legroots(c)))
    grid = np.exp(1j * np.linspace(1e-4, math.pi, 20000))
    num_v = np.ones_like(grid)
    for z in zeros:
        num_v = num_v * (grid - z)

    def peak(wc):
        den_v = np.ones_like(grid)
        for p in butterworth_hp_poles(order, wc):
            den_v = den_v * (grid - p)
        return float(np.max(np.abs(num_v / den_v)))

    # peak() is U-shaped in wc; bisect on the rising branch only.
    probe = np.geomspace(0.02, 3.0, 200)
    lo = float(probe[int(np.argmin([peak(w) for w in probe]))])
    hi = 3.0
    for _ in range(100):
        mid = 0.5 * (lo + hi)
        if peak(mid) > obg:
            hi = mid
        else:
            lo = mid
    wc = 0.5 * (lo + hi)
    num = np.real(np.poly(zeros))
    den = np.real(np.poly(butterworth_hp_poles(order, wc)))
    return num, den, wc


def ntf_inband_mean_db(num, den, fs: float) -> float:
    import numpy as np
    f = np.linspace(20.0, AUDIO_BAND_HZ, 20000)
    z = np.exp(2j * np.pi * f / fs)
    h = np.polyval(num, z) / np.polyval(den, z)
    return 10.0 * math.log10(float(np.mean(np.abs(h) ** 2)))


def stage_tables(shaped: bool = False):
    """All interpolation-stage rows: (family, stage, rho, K, beta, stop, ripple).
    As-built profile: rho is the carried band (0.4535 * S) over the stage's input rate. Shaped profile: stage s's
    passband is sized to the ABSOLUTE stopband start of the stage in front of it -- stage 0's declared
    edge for the 44.1 kHz family (whose stage 0 is the general FIR, so its rows start at stage 1) and the
    rational prototype's for the 48 kHz family -- at SHAPED_STOP_ATTEN_DB."""
    rows = []
    if not shaped:
        rho_44 = PASS_FRACTION
        rho_48 = PASS_FRACTION * RATIONAL_Q / RATIONAL_P
        for family, rho0, count in (("44", rho_44, 12), ("48", rho_48, 12)):
            for stage in range(count):
                rho = rho0 / (2 ** stage)
                k, beta, stop, ripple = design_halfband_stage(rho)
                rows.append((family, stage, rho, k, beta, stop, ripple))
        return rows
    base_48 = RATE_48 * RATIONAL_P / RATIONAL_Q
    for family, stages, edge, base in (("44", range(1, 12), STAGE0_44["stop_edge_hz"], RATE_44),
                                       ("48", range(0, 12), RATIONAL_SHAPED["stop_edge_hz"], base_48)):
        for stage in stages:
            rho = edge / (base * (2 ** stage))
            k, beta, stop, ripple = design_halfband_stage(rho, SHAPED_STOP_ATTEN_DB, SHAPED_PASS_RIPPLE_DB, SHAPED_BETA_MAX)
            rows.append((family, stage, rho, k, beta, stop, ripple))
    return rows


# ---------------------------------------------------------------------------
# The "shaped" profile: designs and checks
# ---------------------------------------------------------------------------

def stage0_44_taps(m: int, fc_hz: float, beta: float, rate_hz: float = 2.0 * RATE_44) -> list:
    """Full N = 2*m + 1 taps of the 44.1 kHz family's stage-0 interpolator: Kaiser-windowed sinc, cutoff
    fc_hz, at the stage's OUTPUT rate (88.2 kHz), normalised to DC gain 2 (zero-stuffing loss restored).
    Plain Python arithmetic (math.sin / bessel_i0): the taps are emitted as literals, so the device never
    evaluates a sine for this family."""
    x = 2.0 * fc_hz / rate_hz
    i0b = bessel_i0(beta)
    h = []
    for n in range(-m, m + 1):
        t = x * n
        sinc = 1.0 if n == 0 else math.sin(math.pi * t) / (math.pi * t)
        arg = n / m
        win = bessel_i0(beta * math.sqrt(max(0.0, 1.0 - arg * arg))) / i0b
        h.append(x * sinc * win)
    total = 0.0
    for v in h:
        total += v
    return [v * 2.0 / total for v in h]


def fir_response(h: list, freqs, rate_hz: float):
    """|H| / 2 of a symmetric odd-length x2 interpolator (DC gain 2) at freqs (Hz), output rate rate_hz."""
    import numpy as np
    m = (len(h) - 1) // 2
    f = np.asarray(freqs, dtype=float)
    acc = np.full_like(f, h[m])
    for i in range(1, m + 1):
        acc = acc + 2.0 * h[m + i] * np.cos(2.0 * np.pi * f / rate_hz * i)
    return np.abs(acc) / 2.0


def verify_stage0(h: list):
    """Asserts the stage-0 claims the tails and the tables rely on; returns (ripple dB to 0.4535*S, max |H| dB beyond
    S - 20 kHz, max |H| dB beyond the declared stop edge). Raises AssertionError on any violation."""
    import numpy as np
    r0 = 2.0 * RATE_44
    pb = fir_response(h, np.linspace(0.0, SHAPED_EDGE_FRACTION * RATE_44, 2048), r0)
    ripple = float(np.max(np.abs(20.0 * np.log10(pb))))
    sb = fir_response(h, np.linspace(RATE_44 - AUDIO_BAND_HZ, RATE_44, 40001), r0)
    stop = float(20.0 * np.log10(np.max(sb)))
    edge = fir_response(h, np.linspace(STAGE0_44["stop_edge_hz"], RATE_44, 40001), r0)
    beyond = float(20.0 * np.log10(np.max(edge)))
    assert ripple <= 3.4e-6, "stage-0 passband ripple %.3g dB exceeds the Gate-1 figure" % ripple
    assert stop <= -(SHAPED_STOP_ATTEN_DB - 4.0), "stage-0 stopband %.1f dB" % stop
    assert beyond <= -(SHAPED_STOP_ATTEN_DB - 4.0), "stage-0 response beyond its declared stop edge: %.1f dB" % beyond
    return ripple, stop, beyond


def verify_rational(h: list):
    """Asserts the rational prototype's declared stop edge; returns (ripple dB to 0.4535*S, max |H| dB beyond S - 20 kHz)."""
    import numpy as np
    nfft = 1 << 21
    spec = np.abs(np.fft.rfft(np.asarray(h), n=nfft)) / RATIONAL_P
    freq = np.arange(len(spec)) * (RATIONAL_P * RATE_48 / nfft)
    pb = spec[freq <= SHAPED_EDGE_FRACTION * RATE_48]
    ripple = float(np.max(np.abs(20.0 * np.log10(pb))))
    stop = float(20.0 * np.log10(np.max(spec[freq >= RATE_48 - AUDIO_BAND_HZ])))
    beyond = float(20.0 * np.log10(np.max(spec[freq >= RATIONAL_SHAPED["stop_edge_hz"]])))
    assert ripple <= 2.8e-6, "rational passband ripple %.3g dB exceeds the Gate-1 figure" % ripple
    assert stop <= -(SHAPED_STOP_ATTEN_DB - 4.0), "rational stopband %.1f dB" % stop
    assert beyond <= -(SHAPED_STOP_ATTEN_DB - 4.0), "rational response beyond its declared stop edge: %.1f dB" % beyond
    return ripple, stop, beyond


def design_ntf_tuned(order: int, fs: float, zeros_hz, poles, real_pole):
    """NTF from literal design data (TUNED_LOOPS): unit-circle zeros at +-zeros_hz (plus DC for odd orders),
    conjugate pole pairs r*exp(+-j*theta), one real pole for odd orders. Returns (num, den, peak) with monic
    polynomials (highest power first) and peak = max |NTF| over a dense grid (the out-of-band gain)."""
    import numpy as np
    zs = [1.0 + 0.0j] if order % 2 else []
    for f in zeros_hz:
        a = 2.0 * math.pi * f / fs
        zs += [np.exp(1j * a), np.exp(-1j * a)]
    ps = []
    for r, th in poles:
        ps += [r * np.exp(1j * th), r * np.exp(-1j * th)]
    if order % 2:
        ps.append(complex(real_pole, 0.0))
    assert len(zs) == order and len(ps) == order, "tuned loop: %d zeros / %d poles for order %d" % (len(zs), len(ps), order)
    assert max(abs(p) for p in ps) < 1.0, "tuned loop has a pole on or outside the unit circle"
    num = np.real(np.poly(np.array(zs)))
    den = np.real(np.poly(np.array(ps)))
    grid = np.exp(1j * np.linspace(1e-4, math.pi, 200001))
    peak = float(np.max(np.abs(np.polyval(num, grid) / np.polyval(den, grid))))
    return num, den, peak



def modulator_design_report(emit_path=None, shaped=True, check_path=None):
    '''Prints the design report; writes the header to emit_path, or compares it against check_path (returns that
    comparison's result; True when neither is requested).'''
    import numpy as np
    rows = stage_tables(shaped)
    shaped_data = None
    if shaped:
        lp, rbeta, rcut = RATIONAL_SHAPED["lp"], RATIONAL_SHAPED["beta"], RATIONAL_SHAPED["cut"]
        rproto = rational_prototype(lp, rbeta, rcut)
        rripple, rstop, rbeyond = verify_rational(rproto)
        h0 = stage0_44_taps(STAGE0_44["m"], STAGE0_44["fc_hz"], STAGE0_44["beta"])
        s0ripple, s0stop, s0beyond = verify_stage0(h0)
        print("Interpolation chain (shaped profile: tails stop >= %.0f dB, ripple <= %g dB, sized to the stage in front, F-2):"
              % (SHAPED_STOP_ATTEN_DB, SHAPED_PASS_RIPPLE_DB))
        print("  44.1 kHz family stage 0: general FIR M=%d (%d taps) fc=%.4f Hz beta=%.4f, ripple %.2e dB, stop %.1f dB, beyond %.0f Hz %.1f dB"
              % (STAGE0_44["m"], len(h0), STAGE0_44["fc_hz"], STAGE0_44["beta"], s0ripple, s0stop, STAGE0_44["stop_edge_hz"], s0beyond))
        print("  48 kHz family, exact %d/%d front end: Lp=%d taps/phase (%d total), beta=%.4f, cut=%.6f, ripple %.2e dB, stop %.1f dB, beyond %.0f Hz %.1f dB"
              % (RATIONAL_P, RATIONAL_Q, lp, lp * RATIONAL_P, rbeta, rcut, rripple, rstop, RATIONAL_SHAPED["stop_edge_hz"], rbeyond))
        shaped_data = (h0, rcut)
    else:
        lp, rbeta, rstop, rripple = design_rational_stage()
        print("Interpolation chain (stop >= %.0f dB, ripple <= %g dB):" % (STOP_ATTEN_DB, PASS_RIPPLE_DB))
        print("  48 kHz family, exact %d/%d front end: Lp=%d taps/phase (%d total), beta=%.3f, stop %.2f dB, ripple %.5f dB"
              % (RATIONAL_P, RATIONAL_Q, lp, lp * RATIONAL_P, rbeta, rstop, rripple))
    for family, stage, rho, k, beta, stop, ripple in rows:
        print("  family %s stage %2d: rho=%.5f  L=%3d (K=%2d) beta=%.3f stop %.2f dB ripple %.6f dB"
              % (family, stage, rho, 4 * k + 3, k, beta, stop, ripple))
    loops = []
    print("Delta-sigma loops (error-feedback form, STF = 1):")
    if shaped:
        for name, fs, order, zeros_hz, poles, real_pole in TUNED_LOOPS:
            num, den, peak = design_ntf_tuned(order, fs, zeros_hz, poles, real_pole)
            b = [float(x) for x in (num - den)[1:]]
            a = [float(x) for x in den[1:]]
            loops.append((name, fs, order, peak, b, a))
            print("  %-6s fs=%.1f  order %d  OBG %.3f  pole radius %.4f  max|a| %.1f  mean|NTF|^2 in band %.1f dB"
                  % (name, fs, order, peak, float(np.max(np.abs(np.roots(den)))), max(abs(x) for x in a),
                     ntf_inband_mean_db(num, den, fs)))
    else:
        for name, fs, order, obg in DSD_LOOPS:
            num, den, wc = design_ntf(order, fs, obg)
            b = [float(x) for x in (num - den)[1:]]
            a = [float(x) for x in den[1:]]
            loops.append((name, fs, order, obg, b, a))
            print("  %-6s fs=%.1f  order %d  OBG %.2f  butterworth wc=%.4f rad  mean|NTF|^2 in band %.1f dB"
                  % (name, fs, order, obg, wc, ntf_inband_mean_db(num, den, fs)))
    if emit_path:
        write_tables_header(emit_path, rows, (lp, rbeta), loops, shaped_data)
        print("Tables written to %s" % emit_path)
    if check_path:
        ok = check_tables_header(check_path, render_tables_header(rows, (lp, rbeta), loops, shaped_data))
        print("Tables check %s: %s" % ("PASSED" if ok else "FAILED", check_path))
        return ok
    return True


def render_tables_header(rows, rational, loops, shaped_data=None):
    '''The generated C++ header as text (LF line ends, newline-terminated).'''
    lines = []
    w = lines.append
    w("// GENERATED by tools/dsd_filter_design.py --emit-tables -- do not edit by hand.")
    if shaped_data is None:
        w("// DSD modulator tables. Regenerate with:")
        w("//   python tools/dsd_filter_design.py --emit-tables app/src/main/cpp/dsd_modulator_tables.h")
        w("// Specs: stopband >= %.0f dB, passband peak deviation <= %g dB, audio band %.0f Hz." %
          (STOP_ATTEN_DB, PASS_RIPPLE_DB, AUDIO_BAND_HZ))
    else:
        w("// DSD modulator tables (shaped profile). Regenerate with:")
        w("//   python tools/dsd_filter_design.py --emit-tables app/src/main/cpp/dsd_modulator_tables.h")
        w("// Specs: halfband tails stopband >= %.0f dB, passband peak deviation <= %g dB, sized to the stopband" %
          (SHAPED_STOP_ATTEN_DB, SHAPED_PASS_RIPPLE_DB))
        w("// start of the stage in front of them; audio band %.0f Hz." % AUDIO_BAND_HZ)
    w("#pragma once")
    w("")
    w("#include <cstddef>")
    w("")
    w("namespace voxmachina::dsdtables {")
    w("")
    if shaped_data is None:
        w("// Halfband x2 interpolation stages: taps at odd offsets 1,3,..,2K+1 (length 4K+3),")
        w("// Kaiser beta. Row index = stage position counted from the chain's first x2 stage.")
    else:
        w("// Halfband x2 interpolation stages: taps at odd offsets 1,3,..,2K+1 (length 4K+3),")
        w("// Kaiser beta. 48 kHz family: row index = stage position counted from the chain's first x2 stage.")
        w("// 44.1 kHz family: the first x2 stage is the general FIR below; row index = stage position - 1.")
    w("struct HalfbandRow { int k; double beta; };")
    for family in ("44", "48"):
        w("inline constexpr HalfbandRow kHalfband%s[] = {" % family)
        for fam, stage, rho, k, beta, stop, ripple in rows:
            if fam == family:
                w("    {%d, %.17g},  // stage %d  rho=%.5f  stop %.2f dB  ripple %.6f dB"
                  % (k, beta, stage, rho, stop, ripple))
        w("};")
    if shaped_data is None:
        w("inline constexpr std::size_t kHalfbandStages = %d;" % sum(1 for r in rows if r[0] == "44"))
    else:
        w("inline constexpr std::size_t kHalfbandStages = %d;  // x2 stages the table can serve, the FIR stage included (44.1 kHz family)"
          % (1 + sum(1 for r in rows if r[0] == "44")))
        h0 = shaped_data[0]
        m0 = (len(h0) - 1) // 2
        w("")
        w("// 44.1 kHz family stage 0: general linear-phase x2 FIR at the stage's OUTPUT rate (88.2 kHz), N = 2M+1 taps,")
        w("// DC gain 2 (Kaiser-windowed sinc, fc %.4f Hz, beta %.4f). kStage0Fir44 holds the centre tap h[M], then the" %
          (STAGE0_44["fc_hz"], STAGE0_44["beta"]))
        w("// right half h[M+1..2M]; the left half is its mirror image.")
        w("inline constexpr int kStage0TapsM44 = %d;" % m0)
        w("inline constexpr double kStage0Fir44[] = {")
        for i in range(m0, len(h0), 4):
            w("    " + ", ".join("%.17g" % v for v in h0[i:i + 4]) + ",")
        w("};")
        w("")
        w("// The sizing specification the tables were designed to: the absolute frequency beyond which the stage in")
        w("// front of the halfband tails has fallen to the tail stopband figure, and the tails' own figures. The host suite")
        w("// re-derives every later stage's attenuation and ripple from these (it never restates them).")
        w("inline constexpr double kStage0StopEdgeHz44 = %.17g;" % STAGE0_44["stop_edge_hz"])
        w("inline constexpr double kRationalStopEdgeHz = %.17g;" % RATIONAL_SHAPED["stop_edge_hz"])
        w("inline constexpr double kTailStopAttenDb = %.17g;" % SHAPED_STOP_ATTEN_DB)
        w("inline constexpr double kTailPassRippleDb = %.17g;" % SHAPED_PASS_RIPPLE_DB)
    w("")
    w("// Exact %d/%d rational front end (48 kHz family -> 44.1 kHz family x2):" % (RATIONAL_P, RATIONAL_Q))
    w("inline constexpr int    kRationalP = %d;" % RATIONAL_P)
    w("inline constexpr int    kRationalQ = %d;" % RATIONAL_Q)
    w("inline constexpr int    kRationalTapsPerPhase = %d;" % rational[0])
    w("inline constexpr double kRationalBeta = %.17g;" % rational[1])
    if shaped_data is not None:
        w("// Prototype cutoff as a fraction of the source Nyquist (sinc argument pi * cut * t; 1 = the as-built prototype).")
        w("inline constexpr double kRationalCut = %.17g;" % shaped_data[1])
    w("")
    w("// Delta-sigma loops. Error-feedback form: v = u + w, y = sign(v), e = y - v,")
    w("// transposed direct form II on H = NTF - 1 = B/A with B(z) = num - den.")
    w("// b[i], a[i] are the coefficients of z^-(i+1) (the monic leading terms are implicit).")
    w("struct LoopDesign {")
    w("    long long bitRateHz;")
    w("    int order;")
    w("    double obg;")
    w("    double b[8];")
    w("    double a[8];")
    w("};")
    w("inline constexpr LoopDesign kLoops[] = {")
    for name, fs, order, obg, b, a in loops:
        bs = ", ".join("%.17g" % x for x in b + [0.0] * (8 - len(b)))
        as_ = ", ".join("%.17g" % x for x in a + [0.0] * (8 - len(a)))
        w("    {%dLL, %d, %.2f,  // %s" % (int(fs), order, obg, name))
        w("     {%s}," % bs)
        w("     {%s}}," % as_)
    w("};")
    w("")
    w("}  // namespace voxmachina::dsdtables")
    return "\n".join(lines) + "\n"


def write_tables_header(path, rows, rational, loops, shaped_data=None):
    with open(path, "w", encoding="utf-8", newline="\n") as f:
        f.write(render_tables_header(rows, rational, loops, shaped_data))


def check_tables_header(path, text):
    '''Regeneration check: True when the file at `path` equals the freshly generated `text` byte for byte. A working-tree
    checkout may carry CRLF line ends (git autocrlf); the comparison normalises those to LF -- the form git stores and
    this tool writes -- and nothing else. On a mismatch the first differing line is printed.'''
    with open(path, "rb") as f:
        have = f.read().replace(b"\r\n", b"\n")
    want = text.encode("utf-8")
    if have == want:
        return True
    hl, wl = have.split(b"\n"), want.split(b"\n")
    for i in range(max(len(hl), len(wl))):
        a = hl[i] if i < len(hl) else b"<end of file>"
        b = wl[i] if i < len(wl) else b"<end of file>"
        if a != b:
            print("tables check FAILED at line %d:\n  file:      %s\n  generated: %s" % (i + 1, a.decode("utf-8", "replace"), b.decode("utf-8", "replace")))
            break
    return False


# ---------------------------------------------------------------------------
# The DSD -> PCM decimator's CASCADE design (candidate shapes).
#
# FIRST PRINCIPLES. Everything below follows from three textbook facts; no peer's stage plan, filter or coefficient enters:
#
#   1. The noble identity. A cascade (FIR_1, decimate r_1, FIR_2, decimate r_2, ...) is exactly ONE linear filter at the input rate,
#         H_eq(f) = H_1(f) . H_2(f) . H_3(f) ...        (stage k is periodic in its own input rate f_{k-1}: it repeats every f_{k-1}),
#      followed by decimation by R = r_1 r_2 ... So the held cells (passband, -3 dB point, ALI, STOP) are read off H_eq, and a stage may rely on
#      its LATER stages only where they are already stopping.
#   2. What each stage must stop. Let fo be the output rate and f_k the rate after stage k. The stages after k pass the band around every
#      multiple of f_k (their periodic images) out to fo/2 and stop everything else. So stage k has to attenuate, to the full target,
#      only  [m f_k - fo/2, m f_k + fo/2]  (m >= 1) -- the images of the band 0 .. fo/2 that its decimation would fold onto it. Its
#      transition is therefore  fo/2 .. f_k - fo/2, width  f_k - fo , which is WIDE for every stage but the last (f_k >= 2 fo): a short filter.
#      The LAST stage (f_k = fo) must put its whole transition between the -3 dB point and fo/2: that is the only sharp filter in the cascade,
#      and it runs at 2 fo (the lowest rate that can still stop [fo/2, fo]): its cost per output sample is ~ N_last multiply-accumulates.
#   3. Kaiser's design rule (the Engine's own method): a linear-phase lowpass with transition width Df (cycles/sample) and stopband
#      attenuation A dB needs  N ~= (A - 7.95) / (14.36 Df) + 1  taps, window beta ~= 0.1102 (A - 8.7). Every stage is sized by it; the numeric
#      search then tightens N and moves the cutoff until the CELLS (not the formula) are met on H_eq.
# The first stage reads a 1-bit stream, so it is a byte-LUT FIR (one table lookup per 8 taps); every later stage is a multibit FIR in double.
# Nothing is ever re-quantized to one bit between stages.
# ---------------------------------------------------------------------------

def kaiser_beta(a_db: float) -> float:
    """Kaiser's window shape for a stopband attenuation of a_db (a_db > 50)."""
    return 0.1102 * (a_db - 8.7)


def kaiser_order(a_db: float, delta_norm: float) -> int:
    """Kaiser's tap-count rule for a transition width delta_norm (cycles per sample at the stage's input rate), rounded up to an odd count
    (type-I linear phase, an integer-sample group delay)."""
    n = int(math.ceil((a_db - 7.95) / (14.36 * delta_norm))) + 1
    return n | 1


def kaiser_lowpass_taps(n: int, fc_norm: float, beta: float):
    """Windowed-sinc lowpass: n taps (odd), cutoff fc_norm (cycles per sample), Kaiser window beta; unity DC gain. numpy array, time order."""
    import numpy as np
    k = np.arange(n) - (n - 1) / 2.0
    h = 2.0 * fc_norm * np.sinc(2.0 * fc_norm * k) * np.kaiser(n, beta)
    return h / h.sum()


def remez_lowpass_taps(n: int, fs_hz: float, bands, desired, weights):
    """Parks-McClellan equiripple design (textbook) of n taps (odd) at rate fs_hz; bands = [f0, f1, f2, f3, ...] in Hz, desired per band,
    weights per band. Normalised to unity DC gain."""
    from scipy import signal
    h = signal.remez(n, bands, desired, weight=weights, fs=fs_hz, maxiter=400, grid_density=64)
    return h / h.sum()


def _db(x):
    import numpy as np
    return 20.0 * np.log10(np.maximum(x, 1e-30))


def stage_gain(h, n_fft: int):
    """|H| of one stage on n_fft/2 + 1 bins of ITS OWN input rate (bin spacing = rate / n_fft)."""
    import numpy as np
    return np.abs(np.fft.rfft(np.asarray(h), n_fft))


def cascade_response(stages, fo: float, ratio: int, exp: int = 14):
    """The equivalent input-rate response of a cascade, by the noble identity: H_eq(f) = prod_k H_k(f), each H_k periodic in its own input
    rate. stages = [(taps, r), ...], stage 1 first. -> (f_hz, |H_eq|) on a grid of fo / 2^exp, up to R fo / 2 (the 1-bit stream's Nyquist)."""
    import numpy as np
    df = fo / float(1 << exp)
    n0 = ratio << exp                                    # stage 1's FFT length: its input rate / df
    f = np.arange(n0 // 2 + 1) * df
    H = np.ones(f.size)
    rate_mult = ratio                                    # input rate of stage k, in units of fo
    for h, r in stages:
        nk = rate_mult << exp
        g = stage_gain(h, nk)                            # bins spaced df: index i is f = i df, for i <= nk/2
        idx = np.arange(f.size) % nk
        idx = np.where(idx > nk // 2, nk - idx, idx)     # the periodic mirror: |H(f)| is even and periodic in the stage's input rate
        H = H * g[idx]
        rate_mult //= r
    return f, H


def cascade_cells(f, H, fo: float):
    """The held FILTER cells of tools/resampler_bench/dsd_metrics.py read on a response grid (design loop; the harness is the authority):
    RIP (max |dB| over 0..20 kHz re DC), F3 (-3 dB point, Hz), ALI (max dB over k fo +- 20 kHz), STOP (max dB at and above fo/2)."""
    import numpy as np
    Hn = H / H[0]
    d = _db(Hn)
    i20 = int(np.searchsorted(f, 20000.0))
    rip = float(np.abs(d[:i20 + 1]).max())
    i3 = int(np.argmax(Hn < 10 ** (-3 / 20)))
    f3 = float(f[i3 - 1] + (d[i3 - 1] + 3.0) / (d[i3 - 1] - d[i3]) * (f[i3] - f[i3 - 1]))
    stop = float(d[int(np.searchsorted(f, fo / 2.0)):].max())
    ali = -300.0
    k = 1
    while k * fo - 20000.0 < f[-1]:
        a = int(np.searchsorted(f, k * fo - 20000.0))
        b = int(np.searchsorted(f, k * fo + 20000.0, side="right"))
        if b > a:
            ali = max(ali, float(d[a:b].max()))
        k += 1
    return {"RIP": rip, "F3": f3, "ALI": ali, "STOP": stop}


def meets(cells, tgt, margin_db: float = 0.0, margin_hz: float = 0.0) -> bool:
    return (cells["RIP"] <= tgt["rip"] and cells["F3"] >= tgt["f3"] + margin_hz and cells["STOP"] <= tgt["stop"] - margin_db
            and cells["ALI"] <= tgt["ali"] - margin_db)


def design_intermediate(fo: float, f_in: float, r: int, a_db: float):
    """Stage k (not the last): pass 0..fo/2, stop f_out - fo/2 .. f_in/2 at a_db, where f_out = f_in / r (fact 2 above): a Kaiser lowpass
    centred in that transition. -> taps (numpy, odd length)."""
    f_out = f_in / r
    delta = (f_out - fo) / f_in
    n = kaiser_order(a_db, delta)
    return kaiser_lowpass_taps(n, (f_out / 2.0) / f_in, kaiser_beta(a_db))


def _cells_of_gain(H, f, fo: float):
    """RIP / F3 / STOP / ALI of a single stage's |H| on its own first Nyquist zone f (f[-1] = f_in / 2)."""
    import numpy as np
    d = _db(H)
    i20 = int(np.searchsorted(f, 20000.0))
    i_stop = int(np.searchsorted(f, fo / 2.0))
    i3 = int(np.argmax(H < 10 ** (-3 / 20)))
    cells = {"RIP": float(np.abs(d[:i20 + 1]).max()), "STOP": float(d[i_stop:].max()),
             "F3": float(f[i3 - 1] + (d[i3 - 1] + 3.0) / (d[i3 - 1] - d[i3]) * (f[i3] - f[i3 - 1]))}
    ali = -300.0
    k = 1
    while k * fo - 20000.0 < f[-1]:
        a = int(np.searchsorted(f, k * fo - 20000.0))
        b = int(np.searchsorted(f, k * fo + 20000.0, side="right"))
        if b > a:
            ali = max(ali, float(d[a:b].max()))
        k += 1
    cells["ALI"] = ali
    return cells


def design_final_kaiser(fo: float, f_in: float, tgt, ns, betas=None, fcs=None, margin_db: float = 0.5, margin_hz: float = 200.0,
                        n_fft: int = 1 << 17):
    """The sharp stage, standalone at rate f_in (>= 2 fo): for each odd N of `ns`, ascending, the first (Kaiser beta, cutoff) whose own response
    meets the cells on its first Nyquist zone: RIP, F3, STOP (fo/2 .. f_in/2), ALI. -> (taps, info) or None."""
    import numpy as np
    betas = betas if betas is not None else np.arange(12.0, 26.0, 1.0)
    fcs = fcs if fcs is not None else np.arange(tgt["f3"], fo / 2.0, 250.0)
    f = np.arange(n_fft // 2 + 1) * f_in / n_fft
    for n in ns:
        n |= 1
        for beta in betas:
            for fc in fcs:
                h = kaiser_lowpass_taps(n, fc / f_in, beta)
                H = np.abs(np.fft.rfft(h, n_fft))
                c = _cells_of_gain(H, f, fo)
                if c["STOP"] <= tgt["stop"] - margin_db and c["ALI"] <= tgt["ali"] - margin_db and c["RIP"] <= tgt["rip"] \
                        and c["F3"] >= tgt["f3"] + margin_hz:
                    return h, {"n": n, "beta": float(beta), "fc": float(fc), **c}
    return None


def write_plan(path: str, ratio: int, stages, comment: str = ""):
    """The plan file of tools/resampler_bench/src/dsd_candidates.h: stages = [(kind 'lut'|'fir', r, taps), ...], stage 1 first."""
    with open(path, "w", newline="\n") as fh:
        if comment:
            fh.write("# " + comment.replace("\n", " ") + "\n")
        fh.write(f"ratio {ratio}\n")
        for kind, r, h in stages:
            fh.write(f"stage {kind} {r} {len(h)}\n")
            for c in h:
                fh.write(f"{float(c):.17e}\n")


# ---------------------------------------------------------------------------
# The DSD -> PCM decimator's PLANS (the generated header the production core reads).
#
# The shape (chosen on the harness's numbers): stage 1 a byte-LUT FIR on the 1-bit stream, decimating by r1 into
# multibit samples (int64 tables built at construction from the Q58 integer coefficients below); then 2:1 Kaiser stages in double; the last a 2:1
# Kaiser-windowed stage at 2 fo (the one sharp stage). The design reasoning is the section above this one (noble identity, image bands, Kaiser's rule).
#
# THE PINNED DESIGN RECORD below holds the few numbers the minutes-long searches of tools/resampler_bench/dsd_candidates.py settled (the attenuation
# the intermediate stages are sized for, and the sharp stage's tap count, passband edge and mid-band weight). From them the taps are DERIVED here,
# deterministically, in seconds: no search runs when the header is emitted or checked. NOTHING is designed at runtime: the production core only
# reads the header.
#
# Ratio 8 serves DSD64 (352.8 kHz) AND DSD128 (705.6 kHz): the core is keyed by the DSD bits per output frame, so one plan serves both. It is designed at
# DSD64's edge, the harder of the two (the audio band is the larger fraction of the output rate); a frequency scaling shows it meets DSD128's cells
# (DSD128's 0..20 kHz, +-20 kHz about k fo and scaled -3 dB band are the DSD64 plan's 0..10 kHz, +-10 kHz and half the band). The harness measures it.
#
# The taps are FROZEN in tools/dsd_decimator_plan_record.json (as the DSD modulator's tables are: exact data, a check that cannot drift). --emit-decimator-plans and
# --check-decimator-plans read only that record (no optimiser, no scipy). --redesign-decimator-plans re-derives it with the pinned scipy / numpy (it REFUSES,
# exit 2, loudly, on any other version) and is never run by a test.
# ---------------------------------------------------------------------------

DECIMATOR_PLANS_SCIPY = "1.18.1"
DECIMATOR_PLANS_NUMPY = "2.5.4"
DECIMATOR_STAGE1_FRAC_BITS = 58            # stage-1 coefficients (and so the tables) at Q58; the precision study: Q32 fails the stopband, Q40 is exact
DECIMATOR_SLICE_BYTES = 4096               # bytes per channel per slice: the production refill (DsdToPcmSource), and the core's scratch geometry
DECIMATOR_MEMORY_CEILING = 1 << 20         # tables + state + scratch of one handle
DECIMATOR_MAX_STAGES = 4
DECIMATOR_RATE_ROWS = (                    # (name, DSD bit rate, output rate, bits per output frame): the ratio D
    ("DSD64", 2822400, 352800, 8), ("DSD128", 5644800, 705600, 8), ("DSD256", 11289600, 705600, 16),
    ("DSD512", 22579200, 705600, 32), ("DSD1024", 45158400, 705600, 64), ("DSD2048", 90316800, 705600, 128),
)
DECIMATOR_PLAN_RECORD = (
    # The sharp stage is a Kaiser-windowed sinc (n odd, beta, cutoff fc in Hz) at 2 fo: first-principles. The quality peer's measured figures on this harness are
    # ACCEPTANCE THRESHOLDS only never a design input: (n, beta, fc) were searched until every held cell
    # met or beat its threshold, and the figures below are what the chosen stage MEASURES (not VHQ's): the 0..20 kHz and 20 kHz..0.45 fo ripple in the 1e-10 dB
    # class, the -3 dB point above 0.95 fo/2, the stopband beyond -188 dB. a_int (the intermediate stages' attenuation) is 208 dB so their images and passband
    # ripple sit far under it.
    dict(ratio=8, design_fo=352800, ratios=(4, 2), a_int=208.0, final=dict(method="kaiser", n=601, beta=20.0, fc=168903.0)),
    dict(ratio=16, design_fo=705600, ratios=(8, 2), a_int=208.0, final=dict(method="kaiser", n=613, beta=20.0, fc=337806.0)),
    dict(ratio=32, design_fo=705600, ratios=(8, 2, 2), a_int=208.0, final=dict(method="kaiser", n=617, beta=20.5, fc=337806.0)),
    dict(ratio=64, design_fo=705600, ratios=(16, 2, 2), a_int=208.0, final=dict(method="kaiser", n=615, beta=20.5, fc=337806.0)),
    dict(ratio=128, design_fo=705600, ratios=(16, 2, 2, 2), a_int=208.0, final=dict(method="kaiser", n=631, beta=21.0, fc=337806.0)),
)


DECIMATOR_RECORD_PATH = os.path.join(os.path.dirname(os.path.abspath(__file__)), "dsd_decimator_plan_record.json")


def decimator_toolchain_ok() -> bool:
    """True when scipy and numpy are the pinned versions; otherwise prints a loud refusal and returns False (the caller exits 2)."""
    try:
        import numpy
        import scipy
    except ImportError as e:
        print("DECIMATOR PLANS REFUSED: numpy and scipy are required (%s)" % e, file=sys.stderr)
        return False
    have = (scipy.__version__, numpy.__version__)
    want = (DECIMATOR_PLANS_SCIPY, DECIMATOR_PLANS_NUMPY)
    if have != want:
        print("DECIMATOR PLANS REFUSED: scipy %s / numpy %s found, scipy %s / numpy %s pinned (tools/resampler_bench/requirements.txt). "
              "The frozen record was designed on the pinned versions; a redesign on any other is refused. Install them; nothing was written."
              % (have + want), file=sys.stderr)
        return False
    return True


def _round_half_away(x: float) -> int:
    f = math.floor(x)
    d = x - f
    if x >= 0:
        return f + (1 if d >= 0.5 else 0)
    return f + (1 if d > 0.5 else 0)       # -2.5 -> -3: half away from zero, as C llround


def redesign_decimator_plans(path) -> bool:
    """EXPLICIT re-derivation (never run by a test or by emit / check): designs every plan from DECIMATOR_PLAN_RECORD's parameters with the pinned scipy / numpy
    and rewrites the FROZEN RECORD at `path` (exact data: stage-1 Q58 integers, later stages as hex floats). The header is then emitted from the record."""
    if not decimator_toolchain_ok():
        return False
    import json
    import numpy
    import scipy
    plans = []
    for rec in DECIMATOR_PLAN_RECORD:
        taps = decimator_plan_stages(rec)
        plans.append(dict(ratio=rec["ratio"], design_fo=rec["design_fo"], ratios=list(rec["ratios"]), a_int=rec["a_int"], final=dict(rec["final"]),
                          stage1_q=decimator_stage1_q(taps[0]), stages=[[float(c).hex() for c in t] for t in taps[1:]]))
    doc = dict(schema=1, note="FROZEN design record of the Sovereign Decimator's plans (tools/dsd_filter_design.py --redesign-decimator-plans). Exact data: "
                              "stage1_q = stage 1 at Q%d, oldest tap first; stages = stages 2.. as hex floats. Emit and check read ONLY this file." % DECIMATOR_STAGE1_FRAC_BITS,
               designed_with=dict(scipy=scipy.__version__, numpy=numpy.__version__), plans=plans)
    with open(path, "w", encoding="utf-8", newline="\n") as f:
        json.dump(doc, f, indent=1)
        f.write("\n")
    print("wrote %s (%d plans, scipy %s, numpy %s)" % (path, len(plans), scipy.__version__, numpy.__version__))
    return True


def load_decimator_record(path):
    """The frozen record -> (designed_with, [dict(ratio, design_fo, ratios, taps=[stage1 Q ints, stage 2 doubles, ...])]). Standard library only."""
    import json
    with open(path, "r", encoding="utf-8") as f:
        doc = json.load(f)
    plans = []
    for r in doc["plans"]:
        taps = [r["stage1_q"]] + [[float.fromhex(x) for x in st] for st in r["stages"]]
        plans.append(dict(ratio=r["ratio"], design_fo=r["design_fo"], ratios=tuple(r["ratios"]), taps=taps))
    return doc["designed_with"], plans


def decimator_plan_stages(rec):
    """The taps of one plan from its design parameters: -> [numpy arrays, stage 1 first]. Stage k (not the last): design_intermediate (Kaiser, sized for a_int);
    the last: a Kaiser-windowed sinc (n odd, beta, cutoff fc in Hz) at 2 fo, whose own response sets the 0..20 kHz and 20 kHz..0.45 fo ripple, the -3 dB point and the
    stopband beyond fo/2 (chosen by a search over (n, beta, fc) against the quality peer's figures as acceptance targets only, never as a design input). Used by
    --redesign-decimator-plans only."""
    fo = rec["design_fo"]
    f_in = float(rec["ratio"] * fo)
    stages = []
    for r in rec["ratios"][:-1]:
        stages.append(design_intermediate(float(fo), f_in, r, rec["a_int"]))
        f_in /= r
    fin = rec["final"]
    if fin["method"] != "kaiser":
        raise ValueError("unknown final-stage method " + fin["method"])
    stages.append(kaiser_lowpass_taps(fin["n"], fin["fc"] / f_in, fin["beta"]))
    return stages


def decimator_stage1_q(h):
    """Stage 1's taps at Q58, oldest first, half away from zero, the centre tap carrying the residue so the integer sum is exactly 2^58 (exact DC gain)."""
    import numpy as np
    one = 1 << DECIMATOR_STAGE1_FRAC_BITS
    q = [_round_half_away(math.ldexp(float(c), DECIMATOR_STAGE1_FRAC_BITS)) for c in np.asarray(h)]
    assert len(q) % 2 == 1
    q[len(q) // 2] += one - sum(q)
    assert sum(q) == one
    return q


def _lut_geometry(r: int, n: int, stage_count: int):
    """-> (lanes p, groups G, vec4 rows or 0). The byte-LUT stage's table geometry (the core builds exactly this; it asserts it)."""
    assert r in (4, 8, 16) and stage_count >= 2, "the core carries the kernels for r1 in {4, 8, 16} with at least two stages"
    p = 1 if r % 8 == 0 else 8 // r
    G = 0
    while True:
        any_tap = False
        for i in range(p):
            for b in range(8):
                k = (8 * G + 7 - b) if p == 1 else (r * (i + 1) - 1 + 8 * G - b)
                if 0 <= k < n:
                    any_tap = True
        if not any_tap:
            break
        G += 1
    rows = G + 3 * (r // 8) if p == 1 else 0
    return p, G, rows


def decimator_plan_figures(rec, taps):
    """The declared figures of a plan (all derived from the stage ratios and lengths; the core's memory is checked against these at construction)."""
    R = rec["ratio"]
    ratios = list(rec["ratios"])
    ns = [len(t) for t in taps]
    assert all(n % 2 == 1 for n in ns), "every stage is odd-length (type-I linear phase): an integer-bit group delay, no half-sample offset"
    assert math.prod(ratios) == R and len(ratios) <= DECIMATOR_MAX_STAGES
    bits_in = [math.prod(ratios[:k]) for k in range(len(ratios))]            # input samples (bits) per sample at the input of stage k
    delay_bits = (ns[0] - 1) // 2 + sum((ns[k] - 1) // 2 * bits_in[k] for k in range(1, len(ns)))
    equivalent = (ns[0] - 1) + sum((ns[k] - 1) * bits_in[k] for k in range(1, len(ns))) + 1
    lead = (delay_bits + 1 - R) / R                                          # the frame lag of an impulse's peak (a bit n0 peaks at output n0/R + lead)
    trim = int(math.floor(lead + 0.5))
    p, G, rows = _lut_geometry(ratios[0], ns[0], len(ns))
    m = ratios[0] // 8
    lanes = 4 if rows else p
    stride = 256 * lanes + 8                                                 # each table row is padded by 64 bytes (8 words): see dsd_decimator.cpp build()
    content = (rows if rows else G) * stride
    nps = [(n + 7) // 8 * 8 for n in ns]
    bpf = R // 8
    S = DECIMATOR_SLICE_BYTES
    slice_frames = S // bpf
    table_bytes = (content + 8) * 8 + sum(nps[k] * 8 for k in range(1, len(ns)))
    transient = (G * 256 * 8 if rows else 0) + ns[0] * 8                       # the table build's temporaries above the finished tables: t1 (4-lane rows) + the coefficient copy
    state = G + sum((ns[k] - 1) * 8 for k in range(1, len(ns))) + bpf                # + the carry: a partial frame, < bpf bytes
    n_in = [S * 8 // bits_in[k] for k in range(len(ns))]                     # samples entering stage k per slice
    scratch = (G + S + (3 * m if rows else 0)) + sum(((ns[k] - 1) + n_in[k] + 8) * 8 for k in range(1, len(ns))) + slice_frames * 8
    out_per_frame = R / ratios[0]
    lookups = out_per_frame * rows / 4.0 if rows else out_per_frame * G / p
    macs = 0.0
    for k in range(1, len(ns)):
        out_per_frame /= ratios[k]
        macs += out_per_frame * ns[k]
    return dict(stage_ratio=ratios, stage_taps=ns, lanes=p, groups=G, rows=rows, equivalent_taps=equivalent, delay_bits=delay_bits,
                delay_frames=delay_bits / R, trim=trim, residual=lead - trim, lookups=lookups, macs=macs, table_bytes=table_bytes,
                state_bytes=state, scratch_bytes=scratch, transient=transient)


def _cxx_double(x: float) -> str:
    return float(x).hex()


def _cxx_array_body(items, per_line):
    lines = []
    for i in range(0, len(items), per_line):
        lines.append("    " + ", ".join(items[i:i + per_line]) + ",")
    return "\n".join(lines)


def render_decimator_plans_header(record_path=None) -> str:
    """The generated header, byte for byte (LF line ends, no timestamp), from the FROZEN record only: no optimiser, no numpy, no scipy."""
    designed_with, recs = load_decimator_record(record_path or DECIMATOR_RECORD_PATH)
    o = []
    w = o.append
    w("// GENERATED by tools/dsd_filter_design.py --emit-decimator-plans from tools/dsd_decimator_plan_record.json -- DO NOT EDIT. Regenerate with that command; the\n"
      "// check is --check-decimator-plans (or --check-tables on this file). The Sovereign Decimator's plans, one per\n"
      "// DSD-bits-per-output-frame ratio.\n"
      "//\n"
      "// The taps are FROZEN data in the record (designed with scipy %s, numpy %s by --redesign-decimator-plans, the only step that runs an optimiser);\n"
      "// this header is a pure rendering of the record, so the check cannot drift with a platform.\n"
      "// Shape: stage 1 a byte-LUT FIR by r1 on the 1-bit stream into multibit samples (Q%d integer coefficients, centre tap exact so the sum is 2^%d;\n"
      "// the core builds its int64 tables from them at construction); stages 2.. multibit FIRs in double (exact coefficients, hex-float); the last is\n"
      "// the sharp Kaiser-windowed stage at 2 fo. Every stage is odd-length linear phase: the group delay is an integer number of input bits.\n"
      "// Coefficients are listed oldest tap first (time order). Nothing is designed at runtime.\n"
      "//\n"
      "// DECLARED FIGURES (tied by test to the core): equivalentTaps = length of the equivalent input-rate response, in bits; delayBits = the group delay in\n"
      "// input bits, exact; delayFrames = delayBits / ratio; leadingTrimFrames = round((delayBits + 1 - ratio) / ratio), the frames discarded so that an\n"
      "// impulse at source bit n0 peaks at output frame n0/ratio; alignResidualFrames = what that rounding leaves (|.| <= 0.5 frame, positive = late);\n"
      "// lookups / macs per output frame per channel; tableBytes / stateBytesPerChannel / scratchBytes: the core's memory (handle = tables +\n"
      "// channels x state + scratch), under kMemoryCeilingBytes; tableBuildTransientBytes: the table build's temporaries above the finished tables (the\n"
      "// construction peak is tableBytes + this, or the resident total, whichever is larger). Table rows are padded by 64 bytes (see the core).\n"
      % (designed_with["scipy"], designed_with["numpy"], DECIMATOR_STAGE1_FRAC_BITS, DECIMATOR_STAGE1_FRAC_BITS))
    w("#pragma once\n\n#include <cstdint>\n\nnamespace voxmachina {\nnamespace dsd_decimator_plans {\n\n")
    w("constexpr int kStage1FracBits = %d;\n" % DECIMATOR_STAGE1_FRAC_BITS)
    w("constexpr int kMaxStages = %d;\n" % DECIMATOR_MAX_STAGES)
    w("constexpr int kSliceBytes = %d;\n" % DECIMATOR_SLICE_BYTES)
    w("constexpr int kMemoryCeilingBytes = %d;\n" % DECIMATOR_MEMORY_CEILING)
    w("constexpr int kPlanCount = %d;\n\n" % len(recs))
    plans = []
    for rec in recs:
        taps = rec["taps"]
        fig = decimator_plan_figures(rec, taps)
        q = taps[0]
        R = rec["ratio"]
        assert sum(q) == (1 << DECIMATOR_STAGE1_FRAC_BITS), "the record's stage 1 must sum to exactly 2^Q"
        w("// ---- ratio %d: stages %s, taps %s, designed at fo = %d Hz\n" % (R, "+".join(str(x) for x in rec["ratios"]), fig["stage_taps"], rec["design_fo"]))
        w("constexpr int64_t kStage1Q_R%d[%d] = {\n%s\n};\n" % (R, len(q), _cxx_array_body([str(v) + "LL" for v in q], 4)))
        for k in range(1, len(taps)):
            w("constexpr double kStageH_R%d_S%d[%d] = {\n%s\n};\n" % (R, k + 1, len(taps[k]), _cxx_array_body([_cxx_double(c) for c in taps[k]], 3)))
        w("\n")
        plans.append((rec, fig))
    w("struct DecimatorPlan {\n"
      "    int ratio;                      // DSD bits per output frame: the key\n"
      "    int stageCount;\n"
      "    int stageRatio[kMaxStages];\n"
      "    int stageTaps[kMaxStages];\n"
      "    const int64_t* stage1Q;         // stage 1, Q kStage1FracBits, oldest tap first\n"
      "    const double* stageH[kMaxStages];  // stages 2.., oldest tap first ([0] unused)\n"
      "    int lutLanes;                   // stage 1 outputs per table lookup: 2 (r1 = 4) or 1 (vec4 rows)\n"
      "    int lutGroups;                  // stage 1 byte groups (the history, in bytes)\n"
      "    int lutRows;                    // vec4 table rows (0 when the scalar-lane tables are used)\n"
      "    int equivalentTaps;\n"
      "    int delayBits;\n"
      "    double delayFrames;\n"
      "    int leadingTrimFrames;\n"
      "    double alignResidualFrames;\n"
      "    double lookupsPerFrame;\n"
      "    double macsPerFrame;\n"
      "    int tableBytes;\n"
      "    int stateBytesPerChannel;\n"
      "    int scratchBytes;\n"
      "    int tableBuildTransientBytes;\n"
      "};\n\n")
    w("constexpr DecimatorPlan kPlans[kPlanCount] = {\n")
    for rec, fig in plans:
        R = rec["ratio"]
        n = len(fig["stage_ratio"])
        pad = lambda xs: ", ".join([str(x) for x in xs] + ["0"] * (DECIMATOR_MAX_STAGES - len(xs)))
        hs = ", ".join(["nullptr"] + ["kStageH_R%d_S%d" % (R, k + 1) for k in range(1, n)] + ["nullptr"] * (DECIMATOR_MAX_STAGES - n))
        w("    {%d, %d, {%s}, {%s}, kStage1Q_R%d, {%s},\n" % (R, n, pad(fig["stage_ratio"]), pad(fig["stage_taps"]), R, hs))
        w("     %d, %d, %d, %d, %d, %s, %d, %s, %s, %s, %d, %d, %d, %d},\n" % (
            fig["lanes"], fig["groups"], fig["rows"], fig["equivalent_taps"], fig["delay_bits"], repr(fig["delay_frames"]), fig["trim"],
            repr(fig["residual"]), repr(fig["lookups"]), repr(fig["macs"]), fig["table_bytes"], fig["state_bytes"], fig["scratch_bytes"], fig["transient"]))
    w("};\n\n")
    w("struct RateRow {\n    const char* name;\n    int dsdHz;\n    int outHz;\n    int ratio;\n    double delaySeconds;   // delayBits / dsdHz\n};\n\n")
    w("constexpr int kRateCount = %d;\n" % len(DECIMATOR_RATE_ROWS))
    w("constexpr RateRow kRates[kRateCount] = {\n")
    by_ratio = {rec["ratio"]: fig for rec, fig in plans}
    for name, fs, fo, R in DECIMATOR_RATE_ROWS:
        w("    {\"%s\", %d, %d, %d, %s},\n" % (name, fs, fo, R, repr(by_ratio[R]["delay_bits"] / fs)))
    w("};\n\n}  // namespace dsd_decimator_plans\n}  // namespace voxmachina\n")
    return "".join(o)


def decimator_plans_emit(path) -> bool:
    text = render_decimator_plans_header()
    with open(path, "w", encoding="utf-8", newline="\n") as f:
        f.write(text)
    print("wrote %s (%d bytes, %d plans)" % (path, len(text.encode("utf-8")), len(DECIMATOR_PLAN_RECORD)))
    return True


def decimator_plans_check(path) -> bool:
    ok = check_tables_header(path, render_decimator_plans_header())
    print("decimator plans check %s: %s" % ("OK" if ok else "FAILED", path))
    if not ok:
        print("The header differs from the frozen record's rendering. The record governs: re-emit (--emit-decimator-plans) only for a deliberate record or format change, and re-measure I1.", file=sys.stderr)
    return ok


def main():
    parser = argparse.ArgumentParser(description="DSD FIR filter coefficient generator")
    parser.add_argument("--taps", type=int, default=256, help="Number of filter taps (multiple of 8)")
    parser.add_argument("--ratio", type=int, default=64, help="Decimation ratio (64, 128, 256)")
    parser.add_argument("--beta", type=float, default=8.0, help="Kaiser window beta parameter")
    parser.add_argument("--halfband", action="store_true", help="Generate half-band 2:1 pre-decimation filter")
    parser.add_argument("--analyze", action="store_true", help="Print frequency response analysis (requires numpy)")
    parser.add_argument("--output", type=str, help="Write coefficients to file")
    parser.add_argument("--modulator-tables", action="store_true",
                        help="Design the PCM->DSD modulator loops and interpolation chain")
    parser.add_argument("--emit-tables", type=str, metavar="PATH",
                        help="Like --modulator-tables, and write the generated C++ header to PATH")
    parser.add_argument("--check-tables", type=str, metavar="PATH",
                        help="Regenerate the tables in memory and compare them with the header at PATH byte for byte "
                             "(CRLF checkouts normalised); exit status 1 on any difference. Writes nothing.")
    parser.add_argument("--emit-decimator-plans", type=str, metavar="PATH",
                        help="Write the Sovereign Decimator's generated plans header to PATH, from the frozen record only (no scipy needed).")
    parser.add_argument("--redesign-decimator-plans", action="store_true",
                        help="Re-derive the Sovereign Decimator's plans with the pinned scipy/numpy and REWRITE the frozen record (tools/dsd_decimator_plan_record.json). "
                             "Explicit; never run by a test; emit the header afterwards and re-measure I1.")
    parser.add_argument("--check-decimator-plans", type=str, metavar="PATH",
                        help="Render the decimator plans header from the frozen record in memory and compare it with PATH byte for byte (CRLF checkouts normalised); "
                             "exit 1 on a difference (it needs no scipy, so it cannot fail on a toolchain). Also reached by --check-tables on that file.")
    parser.add_argument("--as-built", action="store_true",
                        help="With --modulator-tables/--emit-tables: the Gate-1 profile (regenerates the Gate-1 header byte-for-byte)")
    args = parser.parse_args()

    if args.redesign_decimator_plans:
        if not redesign_decimator_plans(DECIMATOR_RECORD_PATH):
            sys.exit(2)
        return
    if args.emit_decimator_plans:
        if not decimator_plans_emit(args.emit_decimator_plans):
            sys.exit(2)
        return
    if args.check_decimator_plans or (args.check_tables and os.path.basename(args.check_tables).startswith("dsd_decimator_plans")):
        path = args.check_decimator_plans or args.check_tables
        if not decimator_plans_check(path):
            sys.exit(1)
        return

    if args.modulator_tables or args.emit_tables or args.check_tables:
        if not modulator_design_report(args.emit_tables, shaped=not args.as_built, check_path=args.check_tables):
            sys.exit(1)
        return

    if args.taps % 8 != 0:
        print(f"Error: taps must be multiple of 8 (got {args.taps})", file=sys.stderr)
        sys.exit(1)

    if args.halfband:
        print(f"Half-band 2:1 pre-decimation filter:")
        print(f"  Taps: 64, Beta: 6.0, Cutoff: 0.25")
        coeffs = design_kaiser_sinc(64, 2, 6.0)  # cutoff 0.25 = 0.45/2 ≈ half-band
    else:
        print(f"Main decimation filter:")
        print(f"  Taps: {args.taps}, Ratio: {args.ratio}, Beta: {args.beta}")
        print(f"  Cutoff: {0.45 / args.ratio:.6f} (normalized)")
        coeffs = design_kaiser_sinc(args.taps, args.ratio, args.beta)

    print(f"  DC gain (sum): {sum(coeffs):.10f}")
    print(f"  Peak coefficient: {max(coeffs):.10f}")
    print(f"  Min coefficient: {min(coeffs):.10f}")

    if args.analyze:
        try:
            analyze_filter(coeffs, args.ratio if not args.halfband else 2)
        except ImportError:
            print("  (numpy not available — skipping frequency analysis)")

    if args.output:
        with open(args.output, "w") as f:
            for i, c in enumerate(coeffs):
                f.write(f"{c:.15e}\n")
        print(f"  Coefficients written to {args.output}")
    else:
        print(f"\nFirst 8 coefficients:")
        for i in range(min(8, len(coeffs))):
            print(f"  [{i:3d}] {coeffs[i]:.15e}")
        print(f"  ...")
        print(f"  [{len(coeffs)-1:3d}] {coeffs[-1]:.15e}")


if __name__ == "__main__":
    main()
