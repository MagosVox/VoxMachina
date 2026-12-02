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
 * Deterministic sin / cos / log / exp (see resampler_trig.h for the contract).
 *
 * Every constant below is DERIVED by tools/resampler_trig_design.py (`--check` re-derives each and diffs it against this file).
 *
 * Constants (all exact hex-float literals), derived with mpmath at 70 digits:
 *   pi/2 = kPio2A + kPio2B + kPio2C + kPio2T  (A, B, C: 33 significant bits each, so n * A, n * B, n * C are exact for
 *          |n| < 2^20; T = the remainder rounded to a double)
 *   kernels: Remez minimax on z = r^2 in [0, (pi/4)^2], weight r^3 (sin) and z^2 (cos), i.e. the absolute error of the
 *          kernel function is minimised: sin: max |sin r - (r + r^3 S(z))| = 1.56e-18 (about 2^-58.8) on [-pi/4, pi/4];
 *          cos: max |cos r - (1 - z/2 + z^2 C(z))| = 4.66e-20 (about 2^-64.2).
 *
 * MEASURED ACCURACY (against mpmath at 60 digits, 1,036,399 arguments: the kaiserSinc argument pi * cut * x / over of
 * every dft and poly stage of S (53,617), the unitRoot angles 2 pi k / n for n = 8 .. 2^17 (32,782), uniform [0, 2e3]
 * (600,000), uniform [-pi/4, pi/4] (100,000), 150,000 points within 1e-9..1e-2 of a multiple of pi/2 up to 2e3, and uniform
 * [2e3, 2e4] (100,000)): max error 0.768 ulp (sin) and 0.780 ulp (cos) of the true value; 96.85 % of results are the
 * correctly rounded double, 99.999 % are within 0.75 ulp. The output is bit-identical at clang -O0, -O2 and -O3
 * (sha-256 of all 4 x 1,036,399 results equal), and sin / cos agree bit for bit with sincos.
 *
 * LOG / EXP. Fits: log: R(z) = (log(1 + f) - 2 s) / s = 2 sum z^k / (2k + 1) = z (L1 + .. + L7 z^6), Remez minimax of R(z) / z on
 * [0, ((sqrt 2 - 1) / (sqrt 2 + 1))^2] weight z, max |error of R| 2.46e-18 (2^-58.5); exp: Q(r) = E0 + .. + E9 r^9, minimax of
 * (exp r - 1 - r) / r^2 on [-ln2/2, ln2/2] weight r^2, max |error of exp r| 1.71e-18 (2^-59.0). MEASURED ACCURACY (against mpmath at
 * 60 digits): log over 1,197,000 arguments (|H|/peak in [2^-100, 2] log-uniform, uniform [0.5, 2], 1 +- 10^-u for u in 1..16, 140,000
 * random normal bit patterns, 7,000 subnormals, 70,000 within 1e-6 of the sqrt 2 split): max 0.8713 ulp; exp over 1,330,000 arguments
 * (uniform [-75, 50] the call site's range, [-1, 1], within 1e-6 of k ln2, uniform [-700, 700], |x| < 1e-6): max 0.9282 ulp. The output
 * is bit-identical at clang -O0, -O2 and -O3: sha-256 of all 5,054,000 results (log and exp of every argument, domain edges included)
 * is 34be4d29a2b6d6b0ec415d01f882b02becdd546938aec25b7c18c7cf385516a1 on all three. Out of domain (x <= 0, NaN, +inf for log; |x| >= 700,
 * NaN for exp) the result is a quiet NaN.
 *
 * Byte-pinned like the other synthesis TUs: -ffp-contract=off -fno-fast-math; no libm call in this file.
 */

#include "resampler_trig.h"

#include <cstdint>
#include <cstring>
#include <limits>

#if defined(__FAST_MATH__)
#error "resampler_trig.cpp is byte-pinned (F-RS-I): build with -ffp-contract=off -fno-fast-math, never -ffast-math"
#endif
#if defined(__clang__)
#pragma clang fp contract(off)
#endif

namespace voxmachina::resampler_trig {

namespace {

constexpr double kTwoOverPi = 0x1.45f306dc9c883p-1;
constexpr double kPio2A = 0x1.921fb54400000p+0;
constexpr double kPio2B = 0x1.0b4611a600000p-34;
constexpr double kPio2C = 0x1.3198a2e000000p-69;
constexpr double kPio2T = 0x1.b839a252049c1p-104;

// sin r = r + r^3 * (S0 + S1 z + .. + S5 z^5), z = r^2
constexpr double kS0 = -0x1.555555555553dp-3;
constexpr double kS1 = 0x1.111111110eb1fp-7;
constexpr double kS2 = -0x1.a01a019ab4affp-13;
constexpr double kS3 = 0x1.71de34756621fp-19;
constexpr double kS4 = -0x1.ae5db4799cab4p-26;
constexpr double kS5 = 0x1.5d64c9828b735p-33;
// cos r = 1 - z/2 + z^2 * (C0 + C1 z + .. + C5 z^5)
constexpr double kC0 = 0x1.555555555554cp-5;
constexpr double kC1 = -0x1.6c16c16c15184p-10;
constexpr double kC2 = 0x1.a01a019cb26fbp-16;
constexpr double kC3 = -0x1.27e4f80a76e2fp-22;
constexpr double kC4 = 0x1.1ee9ec4814d69p-29;
constexpr double kC5 = -0x1.8faecf6483045p-37;

// ln 2 = kLn2Hi + kLn2Lo (Hi: 33 significant bits, so k * kLn2Hi is exact for |k| < 2^20), 1 / ln 2
constexpr double kLn2Hi = 0x1.62e42fef00000p-1;
constexpr double kLn2Lo = 0x1.473de6af278edp-34;
constexpr double kInvLn2 = 0x1.71547652b82fep+0;
// log(1 + f) = f - (f^2/2 - s (f^2/2 + R(z))), s = f / (2 + f), z = s^2, R(z) = z (L1 + L2 z + .. + L7 z^6)
constexpr double kL1 = 0x1.5555555555592p-1;
constexpr double kL2 = 0x1.999999997fdb8p-2;
constexpr double kL3 = 0x1.24924941f123ap-2;
constexpr double kL4 = 0x1.c71c52095dfa3p-3;
constexpr double kL5 = 0x1.74663ee846c12p-3;
constexpr double kL6 = 0x1.39a1bababab7bp-3;
constexpr double kL7 = 0x1.2f0563674ab91p-3;
// exp r = 1 + (r + r^2 (E0 + E1 r + .. + E9 r^9)), |r| <= ln2/2
constexpr double kE0 = 0x1.0000000000002p-1;
constexpr double kE1 = 0x1.5555555555634p-3;
constexpr double kE2 = 0x1.55555555535ccp-5;
constexpr double kE3 = 0x1.11111110c8d6cp-7;
constexpr double kE4 = 0x1.6c16c17a71956p-10;
constexpr double kE5 = 0x1.a01a036f9ea4dp-13;
constexpr double kE6 = 0x1.a019b2ae22b5cp-16;
constexpr double kE7 = 0x1.71d9b0ed25ebcp-19;
constexpr double kE8 = 0x1.2898a23b188a6p-22;
constexpr double kE9 = 0x1.b67ffe8a04152p-26;
// sqrt 2 (the log's mantissa split point) is derived like the rest
constexpr double kSqrt2 = 0x1.6a09e667f3bcdp+0;
constexpr double kTwo54 = 18014398509481984.0;   // 2^54: lifts a subnormal into the normal range (exact)

/** x reduced by n * pi/2: x = n * pi/2 + (hi + lo), |hi| <= pi/4 (+ rounding slack), |lo| <= ulp(hi). */
struct Reduced {
    double hi;
    double lo;
    unsigned quadrant;   // n mod 4
};

inline Reduced reduce(double x) {
    const double t = x * kTwoOverPi;
    const long long n = static_cast<long long>(t < 0.0 ? t - 0.5 : t + 0.5);   // nearest integer (ties are harmless: |r| <= pi/4 + 1e-16)
    const double fn = static_cast<double>(n);
    const double a = x - fn * kPio2A;      // exact: fn * kPio2A is exact and the difference is within one binade of x's remainder
    const double b = -(fn * kPio2B);       // exact
    // TwoSum (Knuth): s + e == a + b exactly
    const double s = a + b;
    const double bb = s - a;
    const double e = (a - (s - bb)) + (b - bb);
    const double lo0 = (e - fn * kPio2C) - fn * kPio2T;   // fn * kPio2C exact; fn * kPio2T rounded (below 2^-100 n)
    // renormalise: hi + lo == s + lo0 (TwoSum again: |s| may be smaller than |lo0| near multiples of pi/2)
    const double hi = s + lo0;
    const double bb2 = hi - s;
    const double lo = (s - (hi - bb2)) + (lo0 - bb2);
    return Reduced{hi, lo, static_cast<unsigned>(n & 3)};
}

/** sin(hi + lo), the kernel; |hi| <= pi/4. */
inline double sinKernel(double r, double lo) {
    const double z = r * r;
    double p = kS5;
    p = p * z + kS4;
    p = p * z + kS3;
    p = p * z + kS2;
    p = p * z + kS1;
    p = p * z + kS0;
    const double tail = (r * z) * p;
    const double corr = lo * (1.0 - 0.5 * z);   // d/dr sin r = cos r = 1 - z/2 + ..., first order in lo
    return r + (tail + corr);
}

/** cos(hi + lo), the kernel; |hi| <= pi/4. */
inline double cosKernel(double r, double lo) {
    const double z = r * r;
    double p = kC5;
    p = p * z + kC4;
    p = p * z + kC3;
    p = p * z + kC2;
    p = p * z + kC1;
    p = p * z + kC0;
    const double hz = 0.5 * z;
    const double w = 1.0 - hz;
    // (1 - w) - hz is the rounding error of w; z^2 p is the polynomial tail; r * lo is the first-order lo term (d/dr cos = -sin ~ -r)
    return w + (((1.0 - w) - hz) + ((z * z) * p - r * lo));
}

inline bool inDomain(double x) { return x > -kMaxArgument && x < kMaxArgument; }   // false for NaN and the infinities

inline double nan() { return std::numeric_limits<double>::quiet_NaN(); }

}  // namespace

double sin(double x) {
    if (!inDomain(x)) return nan();
    const Reduced q = reduce(x);
    switch (q.quadrant) {
        case 0: return sinKernel(q.hi, q.lo);
        case 1: return cosKernel(q.hi, q.lo);
        case 2: return -sinKernel(q.hi, q.lo);
        default: return -cosKernel(q.hi, q.lo);
    }
}

double cos(double x) {
    if (!inDomain(x)) return nan();
    const Reduced q = reduce(x);
    switch (q.quadrant) {
        case 0: return cosKernel(q.hi, q.lo);
        case 1: return -sinKernel(q.hi, q.lo);
        case 2: return -cosKernel(q.hi, q.lo);
        default: return sinKernel(q.hi, q.lo);
    }
}

double log(double x) {
    if (!(x > 0.0) || x > std::numeric_limits<double>::max()) return nan();   // NaN, zero, negatives, +inf
    std::uint64_t bits;
    int e = 0;
    if (x < std::numeric_limits<double>::min()) {   // subnormal: lift into the normal range
        x *= kTwo54;
        e = -54;
    }
    std::memcpy(&bits, &x, sizeof bits);
    e += static_cast<int>((bits >> 52) & 0x7ffu) - 1023;
    bits = (bits & 0x000fffffffffffffull) | 0x3ff0000000000000ull;   // m = x / 2^e in [1, 2)
    double m;
    std::memcpy(&m, &bits, sizeof m);
    if (m >= kSqrt2) {   // m in [sqrt(1/2), sqrt 2): exact halving
        m *= 0.5;
        ++e;
    }
    const double f = m - 1.0;   // exact (Sterbenz)
    const double s = f / (2.0 + f);
    const double z = s * s;
    double q = kL7;
    q = q * z + kL6;
    q = q * z + kL5;
    q = q * z + kL4;
    q = q * z + kL3;
    q = q * z + kL2;
    q = q * z + kL1;
    const double rr = z * q;
    const double hfsq = 0.5 * f * f;
    if (e == 0) return f - (hfsq - s * (hfsq + rr));
    const double dk = static_cast<double>(e);
    return dk * kLn2Hi - ((hfsq - (s * (hfsq + rr) + dk * kLn2Lo)) - f);
}

double exp(double x) {
    if (!(x > -kMaxExpArgument && x < kMaxExpArgument)) return nan();   // false for NaN and the infinities
    const double t = x * kInvLn2;
    const long long k = static_cast<long long>(t < 0.0 ? t - 0.5 : t + 0.5);   // nearest integer (ties are harmless)
    const double fk = static_cast<double>(k);
    const double hi = x - fk * kLn2Hi;   // exact: fk * kLn2Hi is exact and the difference is within a binade of it
    const double lo = fk * kLn2Lo;
    // r = hi - lo, with its rounding error recovered (TwoSum): exp(r + err) = exp(r) (1 + err)
    const double r = hi - lo;
    const double bb = r - hi;
    const double err = (hi - (r - bb)) + (-lo - bb);
    double q = kE9;
    q = q * r + kE8;
    q = q * r + kE7;
    q = q * r + kE6;
    q = q * r + kE5;
    q = q * r + kE4;
    q = q * r + kE3;
    q = q * r + kE2;
    q = q * r + kE1;
    q = q * r + kE0;
    // exp r = (1 + r) + c, c = r^2 Q(r) + err: 1 + r is formed with its rounding error recovered (Fast2Sum, |r| < 1), so the one
    // rounding left in the result is the last addition
    const double c = (r * r) * q + err;
    const double s1 = 1.0 + r;
    const double e1 = r - (s1 - 1.0);
    const std::uint64_t sb = static_cast<std::uint64_t>(k + 1023) << 52;   // 2^k, |k| <= 1010: a normal double
    double scale;
    std::memcpy(&scale, &sb, sizeof scale);
    return (s1 + (c + e1)) * scale;
}

void sincos(double x, double* s, double* c) {
    if (!inDomain(x)) {
        *s = *c = nan();
        return;
    }
    const Reduced q = reduce(x);
    const double sk = sinKernel(q.hi, q.lo), ck = cosKernel(q.hi, q.lo);
    switch (q.quadrant) {
        case 0: *s = sk; *c = ck; break;
        case 1: *s = ck; *c = -sk; break;
        case 2: *s = -sk; *c = -ck; break;
        default: *s = -ck; *c = sk; break;
    }
}

}  // namespace voxmachina::resampler_trig
