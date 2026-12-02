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

"""The DETERMINISTIC READER of the strict gate: the Python half of a reader whose C++ twin
(app/src/main/cpp/test/resampler_strict_reader.h) agrees with it BIT FOR BIT, so that the frozen IDEAL / yardstick readings (Python) and the live
Engine readings (C++) come from ONE reader.

WHY. IDEAL is a generated tone read at -250 .. -340 dBFS: that is the Kaiser window's own sidelobe leakage plus the roundoff of the sine, the window and
the FFT. numpy's sin / kaiser / pocketfft and the C++ libm / series / radix-2 differ in the last bit; at that level a last-bit difference moves a reading by
1e-3 dB, as large as the tie margins. The cure is arithmetic both sides can spell identically: ONLY IEEE-754 binary64 + - * / and sqrt, in a fixed order
(no libm transcendental, no FMA, no library FFT):
  * det_sincos      Cody-Waite reduction by pi/2 (three constants) in double-double, then Taylor polynomials; no libm.
  * kaiser_det      I0 by the power series run a FIXED number of terms; window = I0(beta sqrt(1 - r^2)) / I0(beta).
  * fft_det         complex radix-2 decimation in time, bit-reversed input, twiddles from det_sincos; the butterflies spelled in real arithmetic.
  * spectrum_det    power per bin, 2 (re^2 + im^2) / (N s2), s2 the sequential sum of w^2, the DC bin halved.
The C++ twin is compiled with contraction off. Only the SUMS over bins (np.sum is pairwise, the twin sequential) and log10 differ, at 1e-16 relative.
The own-phase IDEAL and the PH window add, in the same alphabet (+ - * / sqrt, sums sequential via np.cumsum, which is a left-to-right accumulate): det_basis / sine_ab (the tone as a sin + b cos), fit_quad (the
quadrature projection), tone_gain (a contestant's own complex gain at f0, from its own impulse response), and the PH window constants / window / verdict (ph_window_frames, support_adequate, ph_verdict). No atan2 anywhere
in a judged quantity: a complex gain is carried as the pair (re, im) and a phase DIFFERENCE as the ratio cross / dot.
Acceptance tooling only; nothing here is an input to the Engine or to resampler_filter_design.py."""
from fractions import Fraction
from functools import lru_cache
import math
import os

import numpy as np

# pi to 70 digits (exact enough that the three reduction constants carry ~159 bits)
_PI = Fraction("3.1415926535897932384626433832795028841971693993751058209749445923078164")
_PIO2 = _PI / 2
PI = float(_PI)
assert PI == math.pi == np.pi


def _round_bits(fr, bits):
    """fr rounded to `bits` significant bits (Fraction -> Fraction)"""
    if fr == 0:
        return Fraction(0)
    neg = fr < 0
    a = -fr if neg else fr
    e = 0
    while a >= 2:
        a /= 2
        e += 1
    while a < 1:
        a *= 2
        e -= 1
    m = round(a * (1 << (bits - 1)))
    out = Fraction(m, 1 << (bits - 1)) * (Fraction(2) ** e)
    return -out if neg else out


_P1 = _round_bits(_PIO2, 33)
_P2 = _round_bits(_PIO2 - _P1, 33)
_P3 = _round_bits(_PIO2 - _P1 - _P2, 53)
PIO2_1, PIO2_2, PIO2_3 = float(_P1), float(_P2), float(_P3)
INV_PIO2 = float(1 / _PIO2)
SIN_K, COS_K = 13, 13
# sin x = x + x z (a1 + z (a2 + ...)), a_k = (-1)^k / (2k+1)!        cos x = 1 - z/2 + z^2 (b2 + z (b3 + ...)), b_k = (-1)^k / (2k)!
SIN_COEF = [float(Fraction((-1) ** k, math.factorial(2 * k + 1))) for k in range(1, SIN_K + 1)]
COS_COEF = [float(Fraction((-1) ** k, math.factorial(2 * k))) for k in range(2, COS_K + 1)]
I0_TERMS = 100            # the series terms run for every argument (beta = 30: the 100th term is 1e-80 of the sum)


def det_sincos(theta):
    """(sin theta, cos theta) of a float64 array theta >= 0, theta < 1e3 (the reduction multiple n stays small enough that n * PIO2_1 is exact)"""
    th = np.asarray(theta, dtype=np.float64)
    n = np.floor(th * INV_PIO2 + 0.5)
    r1 = th - n * PIO2_1                       # exact (Sterbenz-class: n * PIO2_1 carries 33 + log2(n) bits)
    t = n * PIO2_2                             # exact
    s = r1 - t
    bb = s - r1
    err = (r1 - (s - bb)) + (-t - bb)         # two-sum of r1 - t
    lo = err - n * PIO2_3
    x = s + lo
    y = lo - (x - s)                           # x + y = the reduced argument, |x| <= pi/4
    z = x * x
    ps = SIN_COEF[-1]
    for c in reversed(SIN_COEF[:-1]):
        ps = c + z * ps
    sk = x + ((x * z) * ps + y * (1.0 - 0.5 * z))
    pc = COS_COEF[-1]
    for c in reversed(COS_COEF[:-1]):
        pc = c + z * pc
    ck = (1.0 - 0.5 * z) + ((z * z) * pc - x * y)
    q = n.astype(np.int64) & 3
    sin = np.where(q == 0, sk, np.where(q == 1, ck, np.where(q == 2, -sk, -ck)))
    cos = np.where(q == 0, ck, np.where(q == 1, -sk, np.where(q == 2, -ck, sk)))
    return sin, cos


def det_sine_py(f, A, n, S, phase=0.0):
    """chain.sine with det_sincos in place of np.sin: the phase ((k F) mod (1000 S)) / (1000 S) is chain.sine's exact integer reduction, theta = 2 pi ph + phase"""
    F = int(round(f * 1000.0))
    k = np.arange(n, dtype=np.int64)
    ph = ((k * F) % (1000 * int(S))).astype(np.float64) / float(1000 * int(S))
    return A * det_sincos(2.0 * PI * ph + phase)[0]


def _i0(x):
    q = x * x / 4.0
    term = np.ones_like(q)
    total = np.ones_like(q)
    for k in range(1, I0_TERMS + 1):
        term = term * (q / float(k * k))
        total = total + term
    return total


@lru_cache(maxsize=8)
def kaiser_det(n, beta=30.0):
    """-> (w, s2): the window and the sequential sum of its squares"""
    half = (float(n) - 1.0) / 2.0
    r = (np.arange(n, dtype=np.float64) - half) / half
    d = _i0(np.array([beta]))[0]
    w = _i0(beta * np.sqrt(np.maximum(0.0, 1.0 - r * r))) / d
    s2 = float(np.cumsum(w * w)[-1])
    return w, s2


@lru_cache(maxsize=8)
def _plan(n):
    """(bit-reversal permutation, twiddle cos, twiddle -sin) for a size-n transform"""
    bits = n.bit_length() - 1
    assert 1 << bits == n
    idx = np.arange(n, dtype=np.int64)
    rev = np.zeros(n, dtype=np.int64)
    for b in range(bits):
        rev |= ((idx >> b) & 1) << (bits - 1 - b)
    j = np.arange(n // 2, dtype=np.float64)
    sn, cs = det_sincos(2.0 * PI * (j / float(n)))
    return rev, cs, -sn


def fft_det(re, im):
    """complex radix-2 DIT of (re, im) (float64 arrays, length a power of two); returns new (re, im); the butterfly arithmetic is the C++ twin's, op for op"""
    n = re.size
    rev, wc, ws = _plan(n)
    a, b = re[rev].copy(), im[rev].copy()
    ln = 2
    while ln <= n:
        h, step = ln // 2, n // ln
        wr, wi = wc[:h * step:step], ws[:h * step:step]
        a2, b2 = a.reshape(-1, ln), b.reshape(-1, ln)
        ur, ui = a2[:, :h].copy(), b2[:, :h].copy()
        xr, xi = a2[:, h:], b2[:, h:]
        vr = xr * wr - xi * wi
        vi = xr * wi + xi * wr
        a2[:, :h] = ur + vr
        b2[:, :h] = ui + vi
        a2[:, h:] = ur - vr
        b2[:, h:] = ui - vi
        ln <<= 1
    return a, b


@lru_cache(maxsize=8)
def _real_split_twiddles(n):
    """W_n^k = (cos, -sin) of 2 pi k / n for k = 0 .. n/2 - 1, then W_n^(n/2) = (-1, 0) exactly (the C++ twin's RealTables.wr / wi)"""
    j = np.arange(n // 2, dtype=np.float64)
    sn, cs = det_sincos(2.0 * PI * (j / float(n)))
    return np.append(cs, -1.0), np.append(-sn, 0.0)


def real_bins(zr, zi, n):
    """the bins 0 .. n/2 of the transform of the real sequence x of n points from z[j] = x[2 j] + i x[2 j + 1] (zr = x[0::2], zi = x[1::2]): an n/2-point complex FFT and the split E = (Z[k] + conj Z[m-k]) / 2,
    O = (Z[k] - conj Z[m-k]) / (2 i), X = E + W_n^k O -- the C++ twin's RealFftBins, op for op. (Xr, Xi)"""
    m = n // 2
    Zr, Zi = fft_det(zr, zi)
    k = np.arange(m + 1)
    kk, k2 = k % m, (m - k) % m
    a, b, c, d = Zr[kk], Zi[kk], Zr[k2], Zi[k2]
    xer, xei = 0.5 * (a + c), 0.5 * (b - d)
    xor_, xoi = 0.5 * (b + d), 0.5 * (c - a)
    wr, wi = _real_split_twiddles(n)
    tr = wr * xor_ - wi * xoi
    ti = wr * xoi + wi * xor_
    return xer + tr, xei + ti


def spectrum_py(seg):
    """power per bin 0 .. N/2 of the Kaiser(30)-windowed segment (chain.spectrum's definition, on the deterministic arithmetic), by the real-input transform"""
    n = seg.size
    w, s2 = kaiser_det(n)
    x = w * seg
    xr, xi = real_bins(x[0::2], x[1::2], n)
    p = 2.0 * (xr * xr + xi * xi) / (float(n) * s2)
    p[0] *= 0.5
    return p


# Own-phase IDEAL (every contestant's IDEAL is generated at its OWN tone amplitude and phase) and the PH reader's window and its declared arithmetic floor.
# The own-phase IDEAL applies to the Engine and every yardstick alike. Acceptance tooling only.
# The own-phase IDEAL, the shape that cannot hide a defect:
#  (a) the REFERENCE complex gain of a contestant at a tone f0 is read from the contestant's OWN impulse response (tone_gain; the impulse reader, six offsets, the window below), NEVER fitted to the
#      output under test;
#  (b) a quadrature projection of the output on (sin, cos) of the tone, per segment (fit_quad; the normal equations, + - * / only), must agree with that reference to FIT_TOL_REL (relative, complex), else the cell FAILS;
#  (c) the fitted phase must be constant over the 32 segments to PHASE_SPREAD_TOL (a ratio cross / dot, no atan2), else the cell FAILS;
#  (d) INVARIANT: for a contestant whose reference gain is exactly (1, 0) -- a linear-phase contestant with unit gain at f0 -- sine_ab(f0, A, 0, ...) is BIT-IDENTICAL to det_sine(f0, A, ...) (b * c is an exact zero
#      term), so the own-phase IDEAL is the earlier zero-phase IDEAL; for any other linear-phase contestant the two differ by its passband gain error only (|G - 1| of the order 1e-9 for libsoxr, 1e-12 for the Engine).
# A contestant's IDEAL tone is  a0 sin(theta) + b0 cos(theta),  (a0, b0) = A (Re G, Im G),  theta = 2 pi f0 t + (the stimulus phase): amplitude and phase ride in the pair, so nothing here needs atan2.
#
# The tolerances (derived, not tuned):
#  FIT_TOL_REL  = 1e-8. Measured through the real pipeline (paired.read_contestant: own gain from six impulses at the PH window, fit of the output), both tones, both stimulus phases, 32 segments each, all seven contestants
#                 (E0..E3, VHQ_LIN / MP / P33): over 18 pairs (14 of the 24-pair iteration subset in order, plus the deep decimators 192->8, 352.8->22.05, 88.2->8, 384->44.1 kHz) the fitted phasor agrees with the
#                 contestant's own gain to <= 1.9e-11 (Engine) and <= 6.1e-10 (VHQ_LIN / MP; <= 1.5e-11 VHQ_P33); over the full 24-pair subset the yardsticks' own gain varies by <= 1.1e-9 between impulse offsets
#                 (VHQ_LIN, libsoxr's polyphase is time-varying at that level; VHQ_MP 6.4e-10, VHQ_P33 4.4e-11). 1e-8 is 9x the largest of all of these. At the previous window the Engine's
#                 E1 / E3 disagreed with their own gain by 6e-4 / 5e-5 at the deep decimators: the truncated tail, which the PH window rule removes. Sensitivity bound: a phasor error d moves a signal reading
#                 by at most 20 log10(1 + d) = 8.7 d dB (the absolute FLOOR cell; the dBc cells move less), i.e. <= 8.7e-8 dB at the tolerance, below the 5th percentile (9e-7 dB) of the record's tie floors floor_y.
#  PHASE_SPREAD_TOL = 1e-10 rad (max - min over the 32 segments of the phase difference to segment 0, tan(dphi) = cross / dot). Observed <= 3.2e-12 (yardsticks, at the deep decimators; <= 1.3e-13 elsewhere) and
#                 <= 4.4e-14 (Engine): 31x headroom over the largest. It is tighter than FIT_TOL_REL on purpose, because it is a self-consistency test needing no reference, and a clock or delay drift between segments
#                 shows up there first.
FIT_TOL_REL = 1e-8
PHASE_SPREAD_TOL = 1e-10
OWN_OFFSETS = (0, 1, 3, 7, 19, 37)       # the impulse offsets of the harness (metrics.IR_OFFSETS); the reference gain is their MEAN (the response of a time-varying polyphase to a tone, over its phases)
OWN_IMPULSE_AMPLITUDE = 0.5              # the impulse's height (metrics.impulse_response); h is the output / this

# The PH reader's WINDOW. The previous rule (metrics.ir_n_in) fixed the INPUT frames by the ratio class (R/S <= 4: 2^16, <= 12: 2^14, else 2^13). The mechanism of the truncation is the OUTPUT length of a decimator:
# 2^16 input frames at R/S = 1/96 are 683 output samples, and the Engine's decimating kernels run 844 (E0) .. 1688 (E3) output samples (supports at IR_TAIL_THETA, 272 pairs x 7 contestants,
# the longest decimating support of any contestant is 1734 samples, VHQ_P33 16000 -> 8000). The upsampling 2^13 branch (> 12x) gives >= 98304 output samples: never short.
# THE RULE (the same for every contestant, a function of (S, R) alone, so that the Engine and the yardsticks are read through one window): the window is at least IR_OUT_MIN output samples, i.e. the input frames are
# max(the previous ladder, the next power of two >= IR_OUT_MIN S / R). IR_OUT_MIN = 2^13: the criterion "the response's support lies inside the CENTRAL HALF of the window" needs an output window >= 4 x the longest support
# (4 x 1734 = 6936), the next power of two is 8192. The rule never shortens the previous window; it grows it at 46 of 272 pairs (decimation by more than 8).
# SELF-CHECK (support_adequate, applied to every impulse the PH and gain readers take): the support of h -- the samples with |h| > IR_TAIL_THETA max|h| -- lies in the central half [n/4, n - n/4); a window that fails it
# yields NO reading (the cell fails closed). IR_TAIL_THETA = 1e-15: the arithmetic noise of the overlap-save / polyphase engines outside the support is <= 2.1e-16 of the peak (maximum over the same 1904 impulse responses),
# so 1e-15 sits 4.8x above the noise and below every real tap.
IR_OUT_MIN = 1 << 13
IR_TAIL_THETA = 1e-15

# The declared ARITHMETIC FLOOR of the PH cell. PH is the maximum deviation, over the 20 Hz .. 0.9 nl band, of the unwrapped phase of an FFT from its best straight line. For an exactly linear-phase kernel
# that deviation is the arithmetic of the reader: the phase error of one FFT bin is about u sqrt(log2 NFFT) radians (u = 2^-53 the unit roundoff, NFFT <= 2^23 here, log2 = 23), the maximum over the ~10^5 bins of the band
# is a small multiple of it. PH_TIE_DEG = (180 / pi) u sqrt(23) x 32 = 9.76e-13 degrees; the multiple 32 is 8.8x the largest floor-class reading (1.11e-13 deg: of the 66 red PH cells of the frozen document, 46 have BOTH
# sides at or below it).
# PH BELOW THIS ON BOTH SIDES IS A TIE (neither contestant is superior at the arithmetic of the reader); above it on either side the cell is judged as before. The claim states this openly (README_strict.md).
PH_TIE_DEG = math.degrees(2.0 ** -53 * 32.0 * math.sqrt(23.0))


def ph_window_frames(S, R):
    """The input frames of the PH / gain impulse run at the pair (S -> R): max(the previous ratio ladder, the next power of two >= IR_OUT_MIN S / R). Integer arithmetic only (no float ceil)."""
    ratio = R / S
    legacy = 1 << 16 if ratio <= 4 else (1 << 14 if ratio <= 12 else 1 << 13)
    need = (IR_OUT_MIN * int(S) + int(R) - 1) // int(R)
    p = 1
    while p < need:
        p <<= 1
    return max(legacy, p)


def support_adequate(h):
    """Self-check: the samples with |h| > IR_TAIL_THETA max|h| lie in [n/4, n - n/4) (integer n/4). False for an empty / NaN / all-zero response."""
    a = np.abs(np.asarray(h, dtype=np.float64))
    if a.size == 0 or not np.all(np.isfinite(a)):
        return False
    pk = float(a.max())
    if not pk > 0.0:
        return False
    idx = np.nonzero(a > IR_TAIL_THETA * pk)[0]
    n = a.size
    return bool(idx[0] >= n // 4 and idx[-1] < n - n // 4)


def ph_verdict(eng, yard):
    """The PH cell's verdict of an Engine reading against a yardstick reading (degrees): TIE when BOTH are at or below PH_TIE_DEG; else MEETS when eng <= yard, TRAILS otherwise (NaN: TRAILS).
    Equivalent to the Lower-kind comparison against max(yard, PH_TIE_DEG): the C++ gate applies the floor in StrictFloorOf."""
    if math.isnan(eng) or math.isnan(yard):
        return "TRAILS"
    if eng <= PH_TIE_DEG and yard <= PH_TIE_DEG:
        return "TIE"
    return "MEETS" if eng <= yard else "TRAILS"


def seq_sum(x):
    """the sequential (left-to-right) sum of a float64 array: np.cumsum is an accumulate, not pairwise; the C++ twin adds in the same order"""
    x = np.asarray(x, dtype=np.float64)
    return float(np.cumsum(x)[-1]) if x.size else 0.0


def det_basis_py(f, n, S, phase=0.0, start=0):
    """(sin theta, cos theta) at samples start .. start + n - 1 of the tone f at rate S: chain.sine's exactly reduced phase, theta = 2 pi ph + phase (det_sine's argument, both functions)"""
    F = int(round(f * 1000.0))
    k = np.arange(start, start + n, dtype=np.int64)
    ph = ((k * F) % (1000 * int(S))).astype(np.float64) / float(1000 * int(S))
    return det_sincos(2.0 * PI * ph + phase)


def sine_ab(f, a, b, n, S, phase=0.0, start=0):
    """the tone  a sin(theta) + b cos(theta)  (the own-phase IDEAL). With b == 0.0 and a == A it is BIT-IDENTICAL to A det_sine(...) (invariant (d) above): the term b * c is an exact zero."""
    s, c = det_basis(f, n, S, phase, start)
    return a * s + b * c


def fit_quad(y, s, c):
    """the least-squares (a, b) of  y ~ a s + b c  over the samples (the 2x2 normal equations; sequential sums; + - * / only)"""
    sss, scc, ssc = seq_sum(s * s), seq_sum(c * c), seq_sum(s * c)
    sys_, syc = seq_sum(y * s), seq_sum(y * c)
    d = sss * scc - ssc * ssc
    return (sys_ * scc - syc * ssc) / d, (syc * sss - sys_ * ssc) / d


def tone_gain_py(h, S, R, f, p_imp):
    """a contestant's OWN complex gain at the tone f from its impulse response h (output rate R, unit-impulse response: output / the impulse height) of an impulse at input frame p_imp (rate S):
    G = (S / R) e^{+j 2 pi f p_imp / S} sum_m h[m] e^{-j 2 pi f m / R}   -> (re, im). The phase of every term is exactly reduced; the sum is sequential."""
    h = np.asarray(h, dtype=np.float64)
    F = int(round(f * 1000.0))
    m = np.arange(h.size, dtype=np.int64)
    ph = ((m * F) % (1000 * int(R))).astype(np.float64) / float(1000 * int(R))
    s, c = det_sincos(2.0 * PI * ph)
    re, im = seq_sum(h * c), -seq_sum(h * s)
    ph0 = float((int(p_imp) * F) % (1000 * int(S))) / float(1000 * int(S))
    s0, c0 = det_sincos(np.array([2.0 * PI * ph0]))
    s0, c0 = float(s0[0]), float(c0[0])
    k = float(S) / float(R)
    return k * (c0 * re - s0 * im), k * (c0 * im + s0 * re)


def mean_gain(gains):
    """the offset-mean of complex gains [(re, im), ...]: sequential adds, one division"""
    re = im = 0.0
    for g in gains:
        re += g[0]
        im += g[1]
    n = float(len(gains))
    return re / n, im / n


def coefficients_header():
    """the constants the C++ twin compiles in, as C++ hex-float literals (strict_emit.render_strict_header)"""
    return {"pio2_1": PIO2_1.hex(), "pio2_2": PIO2_2.hex(), "pio2_3": PIO2_3.hex(), "inv_pio2": INV_PIO2.hex(),
            "sin": [c.hex() for c in SIN_COEF], "cos": [c.hex() for c in COS_COEF]}


def cpp_constants_block():
    """the constants of namespace voxmachina::resampler_strict that the C++ reader needs, as C++ (shared by the strict header's emission and the native library's build)"""
    import paired as P
    c = coefficients_header()
    return "\n".join([
        "inline constexpr double kKaiserBeta = %r;" % 30.0,
        "// the own-phase IDEAL, and the PH window with its arithmetic floor; strict_reader.py documents each derivation",
        "inline constexpr double kFitTolRel = %s, kPhaseSpreadTol = %s;" % (FIT_TOL_REL.hex(), PHASE_SPREAD_TOL.hex()),
        "inline constexpr int kIrOutMin = %d;" % IR_OUT_MIN,
        "inline constexpr double kIrTailTheta = %s;" % IR_TAIL_THETA.hex(),
        "inline constexpr double kPhTieDeg = %s;" % PH_TIE_DEG.hex(),
        "inline constexpr int kOwnOffsetCount = %d;" % len(OWN_OFFSETS),
        "inline constexpr int kOwnOffsets[kOwnOffsetCount] = {%s};" % ", ".join(str(o) for o in OWN_OFFSETS),
        "inline constexpr double kOwnImpulseAmplitude = %s;" % OWN_IMPULSE_AMPLITUDE.hex(),
        "inline constexpr int kExclusionBins = %d;" % P.C.EXC,
        "inline constexpr double kLowToneAmplitude = %s;" % P.LOW_TONE_A.hex(),
        "inline constexpr double kPio2_1 = %s, kPio2_2 = %s, kPio2_3 = %s, kInvPio2 = %s;" % (c["pio2_1"], c["pio2_2"], c["pio2_3"], c["inv_pio2"]),
        "inline constexpr int kSinTerms = %d, kCosTerms = %d, kI0Terms = %d;" % (len(c["sin"]), len(c["cos"]), I0_TERMS),
        "inline constexpr double kSinCoef[kSinTerms] = {%s};" % ", ".join(c["sin"]),
        "inline constexpr double kCosCoef[kCosTerms] = {%s};" % ", ".join(c["cos"]),
    ])


# ---------------------------------------------------------------- the native library (the SAME source as the gtest's reader), the fast path
_NATIVE = None
_NATIVE_TRIED = False


def native_paths(paths):
    import sys
    return os.path.join(paths.bin_dir, "strict_reader" + (".dll" if sys.platform == "win32" else ".so"))


def build_native(paths, cxx=None, log=print):
    """compile src/strict_reader_lib.cpp (+ test/resampler_strict_reader.h) into bin/strict_reader.dll|.so; a recipe stamp skips an unchanged build"""
    import hashlib
    import json
    import sys
    from build import compiler, run_cc
    paths.ensure_work()
    consts = os.path.join(paths.work_dir, "strict_reader_consts.h")
    text = ("// written by strict_reader.build_native; the namespace constants the generated strict header also carries\n#pragma once\n"
            "namespace voxmachina::resampler_strict {\n" + cpp_constants_block() + "\n}\n")
    open(consts, "w", newline="\n").write(text)
    src = os.path.join(paths.src_dir, "strict_reader_lib.cpp")
    hdr = os.path.join(paths.cpp_dir, "test", "resampler_strict_reader.h")
    out = native_paths(paths)
    prefix, vcvars = compiler(cxx)
    flags = ["-O2", "-std=c++20", "-shared", "-ffp-contract=off", "-fno-fast-math"] + (["-fPIC"] if sys.platform != "win32" else ["-D_CRT_SECURE_NO_WARNINGS"])
    stamp = out + ".recipe.json"
    sha = hashlib.sha256()
    for f in (src, hdr, consts):
        sha.update(open(f, "rb").read().replace(b"\r\n", b"\n"))
    recipe = {"compiler": " ".join(prefix), "flags": flags, "sources_sha256": sha.hexdigest()}
    if os.path.exists(out) and os.path.exists(stamp) and json.load(open(stamp)) == recipe:
        log(f"[strict_reader] up to date: {out}")
        return out
    log(f"[build] strict_reader <- {' '.join(prefix)} {' '.join(flags)}")
    msg = run_cc(prefix, vcvars, flags + ["-I", os.path.join(paths.cpp_dir, "test"), "-I", paths.work_dir, src, "-o", out])
    if msg.strip():
        log(msg.strip())
    json.dump(recipe, open(stamp, "w"))
    return out


def use_native(paths):
    """load the native library if built (and not disabled by RSBENCH_PURE_PY=1); idempotent. -> True if the native path is live"""
    global _NATIVE, _NATIVE_TRIED
    import ctypes
    if _NATIVE_TRIED:
        return _NATIVE is not None
    _NATIVE_TRIED = True
    if os.environ.get("RSBENCH_PURE_PY") == "1":
        return False
    p = native_paths(paths)
    if not os.path.exists(p):
        return False
    lib = ctypes.CDLL(p)
    dp = ctypes.POINTER(ctypes.c_double)
    lib.sr_sine.argtypes = [ctypes.c_double, ctypes.c_double, ctypes.c_int64, ctypes.c_double, ctypes.c_double, dp]
    lib.sr_sine.restype = None
    lib.sr_spectrum.argtypes = [dp, ctypes.c_int64, dp]
    lib.sr_spectrum.restype = None
    lib.sr_sincos.argtypes = [ctypes.c_double, dp, dp]
    lib.sr_sincos.restype = None
    lib.sr_basis.argtypes = [ctypes.c_double, ctypes.c_int64, ctypes.c_int64, ctypes.c_double, ctypes.c_double, dp, dp]
    lib.sr_basis.restype = None
    lib.sr_sine_ab.argtypes = [ctypes.c_double, ctypes.c_double, ctypes.c_double, ctypes.c_int64, ctypes.c_int64, ctypes.c_double, ctypes.c_double, dp]
    lib.sr_sine_ab.restype = None
    lib.sr_fit.argtypes = [dp, dp, dp, ctypes.c_int64, dp]
    lib.sr_fit.restype = None
    lib.sr_gain.argtypes = [dp, ctypes.c_int64, ctypes.c_int64, ctypes.c_int64, ctypes.c_double, ctypes.c_int64, dp]
    lib.sr_gain.restype = None
    lib.sr_window.argtypes = [ctypes.c_int64, ctypes.c_int64]
    lib.sr_window.restype = ctypes.c_int64
    lib.sr_adequate.argtypes = [dp, ctypes.c_int64]
    lib.sr_adequate.restype = ctypes.c_int
    _NATIVE = lib
    return True


def _dp(a):
    import ctypes
    return a.ctypes.data_as(ctypes.POINTER(ctypes.c_double))


def det_sine_native(f, A, n, S, phase=0.0):
    out = np.empty(n, dtype=np.float64)
    _NATIVE.sr_sine(float(f), float(A), int(n), float(S), float(phase), _dp(out))
    return out


def spectrum_native(seg):
    seg = np.ascontiguousarray(seg, dtype=np.float64)
    out = np.empty(seg.size // 2 + 1, dtype=np.float64)
    _NATIVE.sr_spectrum(_dp(seg), seg.size, _dp(out))
    return out


def det_sine(f, A, n, S, phase=0.0):
    """the sine of the strict gate: the native library when loaded (use_native), else the pure-numpy twin; the two are bit-identical (paired.py reader-parity)"""
    return det_sine_native(f, A, n, S, phase) if _NATIVE is not None else det_sine_py(f, A, n, S, phase)


def det_basis_native(f, n, S, phase=0.0, start=0):
    s, c = np.empty(n, dtype=np.float64), np.empty(n, dtype=np.float64)
    _NATIVE.sr_basis(float(f), int(start), int(n), float(S), float(phase), _dp(s), _dp(c))
    return s, c


def det_basis(f, n, S, phase=0.0, start=0):
    """(sin, cos) of the tone at samples start .. start + n - 1: native when loaded, else the numpy twin (bit-identical, paired.py reader-parity)"""
    return det_basis_native(f, n, S, phase, start) if _NATIVE is not None else det_basis_py(f, n, S, phase, start)


def tone_gain(h, S, R, f, p_imp):
    """the own complex gain of a contestant from its impulse response (tone_gain_py; the native twin is checked by reader-parity)"""
    return tone_gain_py(h, S, R, f, p_imp)


def spectrum_det(seg):
    return spectrum_native(seg) if _NATIVE is not None else spectrum_py(seg)
