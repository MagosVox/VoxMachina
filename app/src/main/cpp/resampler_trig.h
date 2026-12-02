/*
 * Vox Machina
 * Copyright (C) 2026 MagosVox
 *
 * This file is part of Vox Machina. Vox Machina is free software: you can
 * redistribute it and/or modify it under the terms of the GNU General
 * Public License, version 3 only, as published by the Free Software
 * Foundation, with the additional terms and the additional permission in
 * ADDITIONAL-TERMS.md.
 *
 * Vox Machina is distributed WITHOUT ANY WARRANTY; without even the implied
 * warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the
 * GNU General Public License for more details.
 *
 * SPDX-License-Identifier: GPL-3.0-only
 */

/**
 * Deterministic sin / cos / log / exp for the resampler's TABLE SYNTHESIS and its
 * minimum-phase transform.
 *
 * Why this TU exists. The cascade synthesises every coefficient table at create (Kaiser-windowed sinc arguments in
 * resampler_cascade.cpp, the FFT twiddles in resampler_fft.cpp). std::sin / std::cos are libm calls: their last bit differs
 * between libm builds (bionic, glibc, the MSVC UCRT), so a table built on the phone and the same table built by the host
 * oracle could differ in the last place and the "same bits on every platform" contract would hold only by luck.
 * These functions are pure IEEE-754 double arithmetic (+ - * and one conversion to integer) in a FIXED order, built with
 * -ffp-contract=off -fno-fast-math, so the result is the same bits on every IEEE-754 platform by construction.
 *
 * Method. Cody-Waite argument reduction by pi/2 in three 33-bit pieces plus a double tail (n * piece is exact for
 * |n| < 2^20, so the reduced argument carries the full precision of x, as a double-double hi + lo), then minimax kernels
 * on [-pi/4, pi/4] evaluated by Horner in a fixed order: sin = r + r^3 S(r^2), S of degree 5 (terms r^3 .. r^13); cos =
 * 1 - r^2/2 + r^4 C(r^2), C of degree 5 (terms r^4 .. r^14). The correction lo is folded in at first order. The constants
 * are derived by Remez (mpmath, 70 digits) and live in the .cpp as exact hex-float literals.
 *
 * log / exp (for resampler_minphase.cpp's cepstral transform): log(x) = e ln2 + log(m) for x = m 2^e by bit-twiddling (m centred on
 * [sqrt(1/2), sqrt 2)), with the fdlibm arrangement log(1 + f) = f - (f^2/2 - s (f^2/2 + R(z))), s = f / (2 + f), z = s^2, R a degree-7
 * minimax in z (z (L1 + .. + L7 z^6)); exp(x) = 2^k exp(r), k the nearest integer to x / ln2, r = x - k ln2 by Cody-Waite (ln2 = Hi + Lo, Hi 33 bits so k Hi is
 * exact), exp(r) = (1 + r) + r^2 Q(r) with Q a degree-9 minimax and 1 + r formed with its rounding error recovered. 2^k is built from the
 * exponent bits. Every constant is derived by tools/resampler_trig_design.py (mpmath, 70 digits; `--check` re-derives them and diffs
 * them against resampler_trig.cpp). Domain: log of a positive finite x (subnormals included), NaN otherwise; exp for |x| <
 * kMaxExpArgument (700), NaN otherwise. Measured accuracy is stated in resampler_trig.cpp.
 *
 * Domain and accuracy. |x| < kMaxArgument (1e6 rad; the synthesis sites reach about 1e4): max error measured
 * against 70-digit mpmath over >= 1e6 arguments spanning both sites' ranges is stated in resampler_trig.cpp. Outside the
 * domain, and for non-finite x, the result is a quiet NaN (loud, never a silently wrong table).
 */
#pragma once

namespace voxmachina::resampler_trig {

/** |x| must be below this; beyond it sin / cos return NaN. */
constexpr double kMaxArgument = 1.0e6;

/** |x| must be below this; beyond it exp returns NaN (the result would leave the range of a normal double with room to scale). */
constexpr double kMaxExpArgument = 700.0;

double sin(double x);
double cos(double x);
/** Both at once (one reduction). */
void sincos(double x, double* s, double* c);

/** Natural logarithm of a positive finite x (subnormals included); NaN for x <= 0, NaN and +infinity. */
double log(double x);
/** e^x for |x| < kMaxExpArgument; NaN outside it and for NaN. */
double exp(double x);

}  // namespace voxmachina::resampler_trig
