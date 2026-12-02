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

// Double-double arithmetic kit: correctly rounded, configure-time design constants.
//
// WHY IT EXISTS
//   A coefficient the listener's filter will carry for a whole session ought to be the double NEAREST to the exact design, not whatever a chain of
//   rounded double operations happens to land on (the pre-cure parametric design landed up to 3.6 ulp away). Designing in double-double (about 106
//   bits) and rounding ONCE, at publication, gives the correctly rounded coefficient, and does so identically on every IEEE-754 platform:
//     * only + - * / and sqrt, each IEEE-754 correctly rounded, are used on the hot path of the kit;
//     * no libm transcendental (exp and sin/cos are built here from Taylor series and exact doublings); std::nearbyint and std::ldexp are exact;
//     * no std::fma: the products are formed by the Dekker split (below), which is exact without a fused instruction;
//     * every including translation unit MUST be compiled with -ffp-contract=off (and never -ffast-math); the pragma below enforces it under clang.
//
// DOMAINS
//   ddSinVers: |x| < 8 (the argument is scaled by 1/128 and the Taylor series carried to degree 21; the result is accurate to well under 2^-100).
//   ddExp:     arguments whose reduction k = nearbyint(a / ln 2) keeps 2^k a normal double (|a| of a few hundred); callers clamp their arguments.
//   dekkerSplit: t = (2^27 + 1) a cannot overflow at the magnitudes used here (|a| far below 2^996); beyond that the split would, and the kit is not for it.
//
// PROVENANCE
//   Promoted from the test reference (test/equal_depth_reference.h) and moved, not copied: the
//   arithmetic is the SAME text the 300-bit mpmath oracle (EqualDepthReference.DoubleDoubleDesignMatchesMpmathOracle) verifies. The production
//   design (eq_processor.cpp) and the test's reference design (equal_depth_reference.h designDD) remain two separate transcriptions of the Cookbook.
#pragma once

// The guard sees what the compiler announces: __FAST_MATH__ (-ffast-math), __FINITE_MATH_ONLY__ (-ffinite-math-only; clang defines it as 0 normally, so its
// VALUE is tested) and, on arm, __ARM_FP_FAST. MSVC cl is refused outright (it ignores the contraction pragma below), and FLT_EVAL_METHOD must be 0 (excess
// precision breaks the error-free transforms). The file-scope `#pragma clang fp contract(off)` below governs the REST of every including translation unit.
#if defined(__FAST_MATH__) || (defined(__FINITE_MATH_ONLY__) && __FINITE_MATH_ONLY__) || defined(__ARM_FP_FAST)
#error "dd_math.h is an error-free-transformation kit: build with -ffp-contract=off -fno-fast-math, never -ffast-math (or -ffinite-math-only, -funsafe-math-optimizations); it would re-associate away the low words"
#endif
#if defined(_MSC_VER) && !defined(__clang__)
#error "dd_math.h needs clang or gcc: cl ignores the fp contract pragma, and contraction would fuse away the error-free transforms"
#endif

#include <cfloat>
#include <cmath>

static_assert(FLT_EVAL_METHOD == 0, "dd_math.h needs FLT_EVAL_METHOD == 0: excess precision breaks the error-free transforms");

#if defined(__clang__)
#pragma clang fp contract(off)
#endif

namespace voxmachina::dd_math {

struct DD {
    double hi;
    double lo;
};

inline DD quickTwoSum(double a, double b) {
    const double s = a + b;
    return {s, b - (s - a)};
}
inline DD twoSum(double a, double b) {
    const double s = a + b;
    const double bb = s - a;
    return {s, (a - (s - bb)) + (b - bb)};
}
inline void dekkerSplit(double a, double* hi, double* lo) {
    const double t = 134217729.0 * a;  // 2^27 + 1
    *hi = t - (t - a);
    *lo = a - *hi;
}
inline DD twoProd(double a, double b) {
    const double p = a * b;
    double ah, al, bh, bl;
    dekkerSplit(a, &ah, &al);
    dekkerSplit(b, &bh, &bl);
    return {p, ((ah * bh - p) + ah * bl + al * bh) + al * bl};
}

inline DD ddOf(double a) { return {a, 0.0}; }
inline DD ddNeg(DD a) { return {-a.hi, -a.lo}; }
inline DD ddAdd(DD a, DD b) {
    DD s = twoSum(a.hi, b.hi);
    const DD t = twoSum(a.lo, b.lo);
    s.lo += t.hi;
    s = quickTwoSum(s.hi, s.lo);
    s.lo += t.lo;
    return quickTwoSum(s.hi, s.lo);
}
inline DD ddSub(DD a, DD b) { return ddAdd(a, ddNeg(b)); }
inline DD ddMul(DD a, DD b) {
    DD p = twoProd(a.hi, b.hi);
    p.lo += a.hi * b.lo + a.lo * b.hi;
    return quickTwoSum(p.hi, p.lo);
}
inline DD ddMulD(DD a, double b) {
    DD p = twoProd(a.hi, b);
    p.lo += a.lo * b;
    return quickTwoSum(p.hi, p.lo);
}
inline DD ddScale(DD a, double pow2) { return {a.hi * pow2, a.lo * pow2}; }  // pow2 is an exact power of two
inline DD ddDiv(DD a, DD b) {
    const double q1 = a.hi / b.hi;
    DD r = ddSub(a, ddMulD(b, q1));
    const double q2 = r.hi / b.hi;
    r = ddSub(r, ddMulD(b, q2));
    const double q3 = r.hi / b.hi;
    return ddAdd(quickTwoSum(q1, q2), ddOf(q3));
}
inline DD ddSqrt(DD a) {
    if (a.hi <= 0.0) return ddOf(0.0);
    const double x = 1.0 / std::sqrt(a.hi);
    const double ax = a.hi * x;
    const DD d = ddSub(a, twoProd(ax, ax));
    return ddAdd(ddOf(ax), ddOf(d.hi * (x * 0.5)));
}

// pi, ln 2, ln 10 as double-double constants (hi + lo). Verified against mpmath at 60 digits by EqualDepthReference.DoubleDoubleDesignMatchesMpmathOracle.
constexpr DD kPi = {3.141592653589793116e+00, 1.224646799147353207e-16};
constexpr DD kLn2 = {6.931471805599452862e-01, 2.319046813846299558e-17};
constexpr DD kLn10 = {2.302585092994045901e+00, -2.170756223382249351e-16};

/** e^a. Reduction a = k ln2 + r, r scaled by 2^-9, expm1 Taylor to degree 12, nine squarings (2s + s^2). */
inline DD ddExp(DD a) {
    const double k = std::nearbyint(a.hi / kLn2.hi);
    DD r = ddSub(a, ddMulD(kLn2, k));
    r = ddScale(r, 1.0 / 512.0);
    DD term = r;
    DD sum = r;
    for (int n = 2; n <= 12; ++n) {
        term = ddDiv(ddMul(term, r), ddOf(static_cast<double>(n)));
        sum = ddAdd(sum, term);
    }
    for (int i = 0; i < 9; ++i) sum = ddAdd(ddScale(sum, 2.0), ddMul(sum, sum));
    const DD one_plus = ddAdd(ddOf(1.0), sum);
    return {std::ldexp(one_plus.hi, static_cast<int>(k)), std::ldexp(one_plus.lo, static_cast<int>(k))};
}

/** sin x and v = 1 - cos x for |x| < 8, by Taylor on x / 128 and seven doublings:
 *  s' = 2 s (1 - v), v' = 2 v (2 - v)  (1 - cos 2x = 2 (1 - cos x)(1 + cos x)). The versine keeps its RELATIVE accuracy at tiny x. */
inline void ddSinVers(DD x, DD* sinOut, DD* versOut) {
    const int kHalvings = 7;
    DD xs = ddScale(x, 1.0 / 128.0);
    const DD x2 = ddMul(xs, xs);
    DD term = xs;
    DD s = xs;
    for (int k = 1; k <= 10; ++k) {
        term = ddNeg(ddDiv(ddMul(term, x2), ddOf(static_cast<double>((2 * k) * (2 * k + 1)))));
        s = ddAdd(s, term);
    }
    term = ddScale(x2, 0.5);
    DD v = term;
    for (int k = 2; k <= 10; ++k) {
        term = ddNeg(ddDiv(ddMul(term, x2), ddOf(static_cast<double>((2 * k - 1) * (2 * k)))));
        v = ddAdd(v, term);
    }
    for (int i = 0; i < kHalvings; ++i) {
        const DD one_minus_v = ddSub(ddOf(1.0), v);
        s = ddScale(ddMul(s, one_minus_v), 2.0);
        v = ddScale(ddMul(v, ddSub(ddOf(2.0), v)), 2.0);
    }
    *sinOut = s;
    *versOut = v;
}

}  // namespace voxmachina::dd_math
