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
 * Mode-aware equalizer engine.
 *
 * Hosts both:
 *   - PARAMETRIC: biquad cascade (Audio EQ Cookbook + DF-II-T), float64:
 *     spelled fused multiply-adds, the stereo
 *     pair as one two-lane vector (deep_simd.h), scalar twin EQUAL_DEPTH_SCALAR.
 *   - GRAPHIC: minimum-phase FIR via
 *     fir_synthesis.h + a dedicated partitioned-overlap-save Convolver
 *     instance (convolver.h, library reuse — arch.DSP.3: not shared with the
 *     DspStage.CONVOLVER stage's instance). Float64 end to end:
 *     widen once, pre-gain, double taps, the double convolver face and its double rings, cast once.
 *
 * Mode is selected at configure time (eq_configure's mode parameter).
 * Both sub-engines coexist inside one native handle; a mode-switch is a
 * configure call, not a destroy/recreate. Inactive engine state is reset
 * on switch (mode-switch hygiene).
 */

#include "eq_processor.h"

#if defined(__FAST_MATH__)
#error "eq_processor.cpp is byte-pinned: build with -ffp-contract=off -fno-fast-math, never -ffast-math"
#endif
#if defined(__clang__)
#pragma clang fp contract(off)
#endif

#include "deep_simd.h"
#include "fir_synthesis.h"
#include "convolver.h"
#include "dd_math.h"
#include "resampler_trig.h"

#include <climits>
#include <cstdlib>
#include <cstring>
#include <cmath>
#include <utility>
#include <algorithm>
#if defined(_WIN32)
#include <thread>    // std::this_thread::yield (host build)
#else
#include <unistd.h>  // usleep
#endif

// Tap counts are 4096..EQ_FIR_MAX_TAPS (see the tap-count table in fir_synthesis.h).
// synthesize_graphic_fir writes `actual` (size_t) into a buffer then passes it
// to convolver_create's int parameter. Verify the ceiling fits in int so the
// narrowing cast is always safe; this fires at compile time if EQ_FIR_MAX_TAPS
// is ever raised past INT_MAX.
static_assert(static_cast<unsigned long long>(EQ_FIR_MAX_TAPS) <=
              static_cast<unsigned long long>(INT_MAX),
              "EQ_FIR_MAX_TAPS must fit in int for convolver_create() parameter");
static_assert(EQ_FIR_MAX_TAPS == kConvolverMaxIrTaps,
              "EQ_FIR_MAX_TAPS must equal kConvolverMaxIrTaps — raise both together");

namespace {
using voxmachina::deep_simd::v2d;
using voxmachina::deep_simd::vfma;

#if !defined(EQUAL_DEPTH_SCALAR)
inline v2d ld2(const double* p) {
    v2d v;
    std::memcpy(&v, p, sizeof v);
    return v;
}
inline void st2(double* p, v2d v) { std::memcpy(p, &v, sizeof v); }
inline v2d splat(double x) { return v2d{x, x}; }
#endif

/** Cooperative wait for the configure() spin: a short sleep on the device, a yield on the Windows host. */
inline void eq_spin_pause() {
#if defined(_WIN32)
    std::this_thread::yield();
#else
    usleep(100);
#endif
}

/** Cookbook band gain / preamp ceiling (dB): resampler_trig returns NaN outside its domain, and NaN in a recursive state never clears. */
constexpr double kEqGainClampDb = 200.0;
/** A gain in dB held to [-kEqGainClampDb, +kEqGainClampDb]; NaN becomes 0 dB (a recursive state never clears a NaN). */
inline double clamp_db(double db) {
    if (db != db) return 0.0;
    return db < -kEqGainClampDb ? -kEqGainClampDb : (db > kEqGainClampDb ? kEqGainClampDb : db);
}
}  // namespace

// ---- Coefficient computation (Audio EQ Cookbook, Robert Bristow-Johnson) ----
// The five coefficients are DESIGNED in double-double (dd_math.h), the exact Cookbook values of the band parameters to about 106 bits; then the nearest
// FILTER among the +-1-ulp lattice around the correctly rounded set is published (nearest_filter_round, below). Arithmetic is + - * / and sqrt, each IEEE-754 correctly rounded, plus only the exact library calls (nextafter,
// isfinite, nearbyint, ldexp): no transcendental, no fma. The result is bit-identical on every IEEE-754 platform.

/** ln 10 (hex-float, exact double): the ten-power of x is resampler_trig::exp of x times this (the pre-gain, below). */
static constexpr double LN10 = 0x1.26bb1bbb55516p+1;

static EqCoeffs compute_unity() {
    return {1.0, 0.0, 0.0, 0.0, 0.0};
}

namespace {

using voxmachina::dd_math::DD;

/** a < b in double-double (hi words first, then lo: both operands are normalised). */
inline bool dd_less(const DD& a, const DD& b) { return a.hi < b.hi || (a.hi == b.hi && a.lo < b.lo); }
inline double dd_abs_hi(const DD& a) { return a.hi < 0.0 ? -a.hi : a.hi; }

/**
 * Nearest-filter rounding.
 *
 * WHY CORRECT ROUNDING IS NOT ENOUGH. Rounding each of the five coefficients to its nearest double minimises each coefficient's own error, but the
 * listener hears the error of the FILTER, and the five errors do not act alone. Where a pole sits near z = 1 (a low corner frequency at a high sample
 * rate), the response is dominated by 1 / A(z)^2 and is enormously sensitive to the particular combination in which the numerator and denominator
 * errors fall: coefficient errors that are individually half an ulp can add into a large error of the response, or cancel into a small one. Among the
 * doubles adjacent to the exact design, some combinations are therefore much closer to the exact FILTER than the correctly rounded point is.
 *
 * THE CRITERION, from first principles. Write the exact design H = B / A (B = b0 + b1 z^-1 + b2 z^-2, A = 1 + a1 z^-1 + a2 z^-2, normalised by a0) and a
 * candidate H' = (B + dB) / (A + dA), with dB = (d0, d1, d2) and dA = (0, d3, d4) the coefficient deviations d_j = c_j - ex_j. To first order,
 *     H' - H = (dB A - dA B) / A^2 = N / A^2,    N = dB A - dA B  (a polynomial of degree 4 in z^-1, five coefficients n).
 * The output error for a unit-variance white input has energy equal to the squared l2 norm of the impulse response of N / A^2.
 *
 * THE SHIFTED LYAPUNOV FORM. That energy is unchanged; only its evaluation is. The impulse response of N / D (D = A * A, monic, degree 4) is the output of
 * a four-state system, and its energy is R X R^T + d^2 with X the controllability Gramian, the solution of a discrete Lyapunov equation. Posed in z, that
 * equation is hopeless where the poles crowd z0 = +1 (or -1): D has a near-quadruple root there, and the Yule-Walker form (the autocorrelation of the
 * response of 1 / D) loses every digit to cancellation. So the polynomials are re-expressed in w = z - z0, where the small quantities A(z0) and A'(z0),
 * which vanish as the poles approach z0, are carried DIRECTLY: Aw = [A(z0), A'(z0), 1] = [1 + z0 a1 + a2, 2 z0 + a1, 1] is formed from the
 * double-double coefficients, Pw = Aw * Aw is D in w, and the state matrix is z0 I + F with F the companion of Pw. The Lyapunov equation then reads
 *     z0 (F X + X F^T) + F X F^T = -e4 e4^T,
 * a linear system of ten unknowns (the upper triangle of the symmetric 4 x 4 X), solved ONCE per band by Gaussian elimination with partial pivoting,
 * entirely in double-double. The numerator, as a polynomial in z (Nz[j] = n[4 - j]), is shifted to w by the binomial theorem, Nw[j] = sum_{k>=j}
 * Nz[k] C(k, j) z0^(k-j); the shift is linear, so it is applied once to each coefficient's contribution vectors, not to each candidate. With d = Nw[4]
 * and R[k] = Nw[k] - d Pw[k] (k = 0..3), the energy is R X R^T + d^2.
 * The expansion point z0 is the side of the pole centre: +1 when -a1 >= 0 (the poles' mean real part, -a1 / 2, lies at or right of the origin), else -1.
 * For every type but the shelves a1 = -2 cos w0, the sign of cos w0; for the shelves the pole centre still marks which of the two points the poles approach.
 *
 * THE LATTICE. Each coefficient takes its correctly rounded value and the two adjacent doubles: 3^5 = 243 candidates (for a PEAK, a1 is tied to b1 --
 * the kernel selector compares them bit for bit -- so 3^4 = 81). The least energy wins. An exact tie (equal double-double energies) goes to the
 * lexicographically first step tuple in the order (-1, 0, +1) per coefficient, b0 first. The correctly rounded set is itself a lattice point, so in the
 * computed measure the published filter is never farther from the exact one than correct rounding. A 0 dB shelf publishes unity before it gets here (as a
 * 0 dB peak does), so the noise-decided plateau of a 0 dB shelf never arises and ties are only the rare exact ones.
 *
 * THE FALLBACK. HARD failures only: the correctly rounded set (the lattice centre) is published unchanged when a pivot of the ten-by-ten solve is
 * exactly zero or non-finite, when an entry of X is non-finite, when X[3][3] <= 0, or when a candidate energy is non-finite or negative. X[3][3] >= 1 by
 * construction (X >= e4 e4^T, the Gramian dominates its first input term), so X[3][3] <= 0 proves a failed solve. R^T X R + d^2 >= 0 mathematically, so a
 * negative energy proves lost precision. The fallback is deterministic (pure arithmetic on the design). "Never worse than correct rounding" holds in the
 * computed measure: the solve is validated to rank correctly over the clamped domain (Q <= 1e6, see compute_coefficients), and a hard failure publishes
 * correct rounding itself.
 *
 * THE COST. Per band: one 10 x 10 double-double solve, the 25 shifted building-block vectors, and 243 evaluations (a five-term sum into Nw, then a
 * 4 x 4 quadratic form) of some hundred double-double operations each. Measured on the LG G8: about 95-99 us per band on a big core and 333 us on a
 * little core, so a 31-band configure takes about 3.0 ms and 10.3 ms. It runs in eq_configure on the configure (control) thread (the back buffer is
 * written, then swapped). The Kotlin EqProcessor's nativeCallLock makes process() wait for the duration of a configure; the transport's in-flight depth
 * (100 ms on every sync type) plus the reservoir (60 s by default) absorbs that; the reservoir, not the in-flight depth, gives the margin of
 * more than 10x over the ~10.3 ms configure.
 *
 * `ex` are the exact normalised coefficients (b0, b1, b2, a1, a2); `out` receives the published set; `tie_a1_to_b1` selects the PEAK lattice.
 */
void nearest_filter_round(const DD ex[5], bool tie_a1_to_b1, double out[5]) {
    using namespace voxmachina::dd_math;
    for (int j = 0; j < 5; ++j) out[j] = ex[j].hi;  // the correctly rounded set: the lattice centre and the fallback
    if (tie_a1_to_b1) out[3] = out[1];

    const DD zero = ddOf(0.0), one = ddOf(1.0);
    const double z0 = (-ex[3].hi >= 0.0) ? 1.0 : -1.0;  // expansion point: the pole centre's side (see THE SHIFTED LYAPUNOV FORM)

    // A in w = z - z0: Aw = [A(z0), A'(z0), 1], formed from the double-double coefficients. Pw = Aw * Aw (monic, degree 4).
    const DD Aw[3] = {ddAdd(ddAdd(one, ddMulD(ex[3], z0)), ex[4]), ddAdd(ddOf(2.0 * z0), ex[3]), one};
    DD Pw[5] = {zero, zero, zero, zero, zero};
    for (int i = 0; i < 3; ++i)
        for (int k = 0; k < 3; ++k) Pw[i + k] = ddAdd(Pw[i + k], ddMul(Aw[i], Aw[k]));

    // The companion F of Pw (x' = w x): F[i][i+1] = 1, F[3][j] = -Pw[j]. The Lyapunov equation, entrywise over the upper triangle (i <= j):
    //   sum_k z0 F[i][k] X[k][j] + sum_k z0 F[j][k] X[i][k] + sum_kl F[i][k] F[j][l] X[k][l] = -(i == j == 3).
    DD F[4][4];
    for (int i = 0; i < 4; ++i)
        for (int j = 0; j < 4; ++j) F[i][j] = zero;
    for (int i = 0; i < 3; ++i) F[i][i + 1] = one;
    for (int j = 0; j < 4; ++j) F[3][j] = ddNeg(Pw[j]);
    auto nonzero = [](const DD& a) { return a.hi != 0.0 || a.lo != 0.0; };

    int keyOf[4][4], nUnknown = 0;
    for (int i = 0; i < 4; ++i)
        for (int j = i; j < 4; ++j) keyOf[i][j] = keyOf[j][i] = nUnknown++;  // 10 unknowns
    DD S[10][11];  // the augmented system [M | rhs]
    for (int r = 0; r < 10; ++r)
        for (int c = 0; c < 11; ++c) S[r][c] = zero;
    for (int i = 0; i < 4; ++i)
        for (int j = i; j < 4; ++j) {
            const int row = keyOf[i][j];
            for (int k = 0; k < 4; ++k) {
                if (nonzero(F[i][k])) S[row][keyOf[k][j]] = ddAdd(S[row][keyOf[k][j]], ddMulD(F[i][k], z0));
                if (nonzero(F[j][k])) S[row][keyOf[i][k]] = ddAdd(S[row][keyOf[i][k]], ddMulD(F[j][k], z0));
            }
            for (int k = 0; k < 4; ++k) {
                if (!nonzero(F[i][k])) continue;
                for (int l = 0; l < 4; ++l)
                    if (nonzero(F[j][l])) S[row][keyOf[k][l]] = ddAdd(S[row][keyOf[k][l]], ddMul(F[i][k], F[j][l]));
            }
            S[row][10] = (i == 3 && j == 3) ? ddOf(-1.0) : zero;
        }
    // Gaussian elimination with partial pivoting in double-double, then back-substitution.
    for (int c = 0; c < 10; ++c) {
        int p = c;
        for (int row = c + 1; row < 10; ++row)
            if (dd_abs_hi(S[row][c]) > dd_abs_hi(S[p][c])) p = row;
        if (!(dd_abs_hi(S[p][c]) > 0.0) || !std::isfinite(S[p][c].hi)) return;  // exactly singular or non-finite: fall back
        if (p != c)
            for (int cc = 0; cc < 11; ++cc) std::swap(S[p][cc], S[c][cc]);
        for (int row = c + 1; row < 10; ++row) {
            const DD m = ddDiv(S[row][c], S[c][c]);
            for (int cc = c; cc < 11; ++cc) S[row][cc] = ddSub(S[row][cc], ddMul(m, S[c][cc]));
        }
    }
    DD xs[10];
    for (int i = 9; i >= 0; --i) {
        DD acc = S[i][10];
        for (int j = i + 1; j < 10; ++j) acc = ddSub(acc, ddMul(S[i][j], xs[j]));
        xs[i] = ddDiv(acc, S[i][i]);
    }
    DD X[4][4];
    for (int i = 0; i < 4; ++i)
        for (int j = 0; j < 4; ++j) {
            X[i][j] = xs[keyOf[i][j]];
            if (!std::isfinite(X[i][j].hi) || !std::isfinite(X[i][j].lo)) return;
        }
    if (!(X[3][3].hi > 0.0)) return;  // X[3][3] >= 1 by construction (X >= e4 e4^T): <= 0 proves a failed solve

    // Building blocks: N = sum_j d_j G_j, G_0..2 = A shifted by 0..2 (dB A), G_3,4 = -B shifted by 1,2 (-dA B); n[k] is the coefficient of z^-k.
    const DD A[3] = {one, ex[3], ex[4]};
    const DD B[3] = {ex[0], ex[1], ex[2]};
    DD G[5][5];
    for (int j = 0; j < 5; ++j)
        for (int k = 0; k < 5; ++k) G[j][k] = zero;
    for (int j = 0; j < 3; ++j)
        for (int i = 0; i < 3; ++i) G[j][i + j] = A[i];
    for (int j = 3; j < 5; ++j)
        for (int i = 0; i < 3; ++i) G[j][i + (j - 2)] = ddNeg(B[i]);

    // Per coefficient, per step (-1, 0, +1): the double and its contribution d * G_j to N, already shifted to w: with Nz[k] = n[4 - k] (ascending in z),
    // Nw[m] = sum_{k>=m} Nz[k] C(k, m) z0^(k-m). The binomials are small integers, z0^p = +-1: the scalings by 3, 4 and 6 are double-double-accurate (not exact), those by 1 and 2 exact.
    static const double kBinom[5][5] = {{1, 0, 0, 0, 0}, {1, 1, 0, 0, 0}, {1, 2, 1, 0, 0}, {1, 3, 3, 1, 0}, {1, 4, 6, 4, 1}};
    double value[5][3];
    DD contrib[5][3][5];
    for (int j = 0; j < 5; ++j) {
        const double centre = ex[j].hi;
        value[j][0] = std::nextafter(centre, -HUGE_VAL);
        value[j][1] = centre;
        value[j][2] = std::nextafter(centre, HUGE_VAL);
        for (int s = 0; s < 3; ++s) {
            const DD d = ddSub(ddOf(value[j][s]), ex[j]);
            DD Nz[5];
            for (int k = 0; k < 5; ++k) Nz[k] = ddMul(d, G[j][4 - k]);
            for (int m = 0; m < 5; ++m) {
                DD acc = zero;
                double zp = 1.0;  // z0^(k-m)
                for (int k = m; k < 5; ++k) {
                    acc = ddAdd(acc, ddMulD(Nz[k], kBinom[k][m] * zp));
                    zp *= z0;
                }
                contrib[j][s][m] = acc;
            }
        }
    }

    // The lattice argmin. Strict less-than keeps the lexicographically first tuple on a tie; a non-finite or negative energy is a hard failure.
    const int a1Range = tie_a1_to_b1 ? 1 : 3;
    bool have = false;
    DD best = zero;
    int st[5], bestStep[5] = {1, 1, 1, 1, 1};
    for (st[0] = 0; st[0] < 3; ++st[0])
    for (st[1] = 0; st[1] < 3; ++st[1])
    for (st[2] = 0; st[2] < 3; ++st[2])
    for (int s3 = 0; s3 < a1Range; ++s3)
    for (st[4] = 0; st[4] < 3; ++st[4]) {
        st[3] = tie_a1_to_b1 ? st[1] : s3;
        DD Nw[5];
        for (int m = 0; m < 5; ++m) {
            DD acc = contrib[0][st[0]][m];
            for (int j = 1; j < 5; ++j) acc = ddAdd(acc, contrib[j][st[j]][m]);
            Nw[m] = acc;
        }
        const DD d = Nw[4];
        DD R[4];
        for (int k = 0; k < 4; ++k) R[k] = ddSub(Nw[k], ddMul(d, Pw[k]));
        DD energy = ddMul(d, d);
        for (int i = 0; i < 4; ++i) {
            DD row = zero;
            for (int j = 0; j < 4; ++j) row = ddAdd(row, ddMul(X[i][j], R[j]));
            energy = ddAdd(energy, ddMul(R[i], row));
        }
        if (!std::isfinite(energy.hi) || energy.hi < 0.0) return;  // R^T X R + d^2 >= 0: a negative value proves lost precision
        if (!have || dd_less(energy, best)) {
            have = true;
            best = energy;
            for (int j = 0; j < 5; ++j) bestStep[j] = st[j];
        }
    }
    if (!have) return;
    for (int j = 0; j < 5; ++j) out[j] = value[j][bestStep[j]];
}

}  // namespace

static EqCoeffs compute_coefficients(float frequency, double gain_db, float q,
                                      int filter_type, int sample_rate_hz) {
    using namespace voxmachina::dd_math;

    // A 0 dB peak or shelf is the identity (A = 1): publish unity exactly, so no noise-decided plateau of near-identity lattice points arises.
    if (gain_db == 0.0 && (filter_type == EQ_FILTER_PEAK || filter_type == EQ_FILTER_LOW_SHELF || filter_type == EQ_FILTER_HIGH_SHELF)) {
        return compute_unity();
    }

    const double fs = sample_rate_hz;
    const double f0 = std::max(1.0, std::min((double)frequency, fs / 2.0 - 1.0));
    const double g = gain_db;
    // The UI range is 0.1-20; 1e6 is far inside the validated domain (the delta solve ranks correctly to about Q 1e11). std::max order maps NaN to 0.01.
    const double qv = std::min(std::max(0.01, (double)q), 1e6);

    // w0 = 2 pi f0 / fs; cos w0 is carried as 1 - vers w0 so that it keeps its relative precision at a tiny w0.
    const DD one = ddOf(1.0);
    const DD w0 = ddDiv(ddMulD(ddMulD(kPi, 2.0), f0), ddOf(fs));
    DD sin_w0, vers_w0;
    ddSinVers(w0, &sin_w0, &vers_w0);
    const DD cos_w0 = ddSub(one, vers_w0);
    const DD alpha = ddDiv(sin_w0, ddOf(2.0 * qv));
    const DD A = ddExp(ddDiv(ddMulD(kLn10, g), ddOf(40.0)));

    DD b0, b1, b2, a0, a1, a2;
    // The peak's a1 IS its b1 (one double): the kernel selector compares the two bit for bit to choose the Q2 spelling.
    bool a1_is_b1 = false;

    switch (filter_type) {
        case EQ_FILTER_PEAK: {
            const DD alpha_A = ddMul(alpha, A);
            const DD alpha_over_A = ddDiv(alpha, A);
            b0 = ddAdd(one, alpha_A);
            b1 = ddMulD(cos_w0, -2.0);
            b2 = ddSub(one, alpha_A);
            a0 = ddAdd(one, alpha_over_A);
            a1 = b1;
            a2 = ddSub(one, alpha_over_A);
            a1_is_b1 = true;
            break;
        }

        case EQ_FILTER_LOW_SHELF:
        case EQ_FILTER_HIGH_SHELF: {
            const DD sqrtA = ddSqrt(A);
            const DD two_sqrt_a_alpha = ddMul(ddMulD(sqrtA, 2.0), alpha);
            const DD Ap1 = ddAdd(A, one);
            const DD Am1 = ddSub(A, one);
            const DD Am1_cos = ddMul(Am1, cos_w0);
            const DD Ap1_cos = ddMul(Ap1, cos_w0);
            if (filter_type == EQ_FILTER_LOW_SHELF) {
                b0 = ddMul(A, ddAdd(ddSub(Ap1, Am1_cos), two_sqrt_a_alpha));
                b1 = ddMul(ddMulD(A, 2.0), ddSub(Am1, Ap1_cos));
                b2 = ddMul(A, ddSub(ddSub(Ap1, Am1_cos), two_sqrt_a_alpha));
                a0 = ddAdd(ddAdd(Ap1, Am1_cos), two_sqrt_a_alpha);
                a1 = ddMulD(ddAdd(Am1, Ap1_cos), -2.0);
                a2 = ddSub(ddAdd(Ap1, Am1_cos), two_sqrt_a_alpha);
            } else {
                b0 = ddMul(A, ddAdd(ddAdd(Ap1, Am1_cos), two_sqrt_a_alpha));
                b1 = ddMul(ddMulD(A, -2.0), ddAdd(Am1, Ap1_cos));
                b2 = ddMul(A, ddSub(ddAdd(Ap1, Am1_cos), two_sqrt_a_alpha));
                a0 = ddAdd(ddSub(Ap1, Am1_cos), two_sqrt_a_alpha);
                a1 = ddMulD(ddSub(Am1, Ap1_cos), 2.0);
                a2 = ddSub(ddSub(Ap1, Am1_cos), two_sqrt_a_alpha);
            }
            break;
        }

        case EQ_FILTER_HIGH_PASS: {
            const DD one_plus_cos = ddAdd(one, cos_w0);
            b0 = ddScale(one_plus_cos, 0.5);
            b1 = ddNeg(one_plus_cos);
            b2 = b0;
            a0 = ddAdd(one, alpha);
            a1 = ddMulD(cos_w0, -2.0);
            a2 = ddSub(one, alpha);
            break;
        }

        case EQ_FILTER_LOW_PASS: {
            const DD one_minus_cos = ddSub(one, cos_w0);
            b0 = ddScale(one_minus_cos, 0.5);
            b1 = one_minus_cos;
            b2 = b0;
            a0 = ddAdd(one, alpha);
            a1 = ddMulD(cos_w0, -2.0);
            a2 = ddSub(one, alpha);
            break;
        }

        default:
            return compute_unity();
    }

    // Normalise by a0 in double-double (the exact coefficients), then choose the published doubles: the nearest FILTER among the neighbours of the
    // correctly rounded set (see nearest_filter_round). The peak's a1 is the same value as its b1 by construction.
    DD ex[5] = {ddDiv(b0, a0), ddDiv(b1, a0), ddDiv(b2, a0), ddDiv(a1, a0), ddDiv(a2, a0)};
    if (a1_is_b1) ex[3] = ex[1];
    double c[5];
    nearest_filter_round(ex, a1_is_b1, c);
    // A NaN never clears from a recursive state: any non-finite published coefficient becomes unity.
    for (int j = 0; j < 5; ++j)
        if (!std::isfinite(c[j])) return compute_unity();
    return {c[0], c[1], c[2], c[3], c[4]};
}

// ---- The graphic kernel plan (arch.DSP.1(c)) ----
//
// A graphic FIR kernel is DESIGNED off the live state (eq_design_graphic: synthesis, the measured peak, the pre-gain, then the convolver's
// double-double spectra with the pre-gain FOLDED in: each tap times the gain in double-double, one rounding with the spectrum) and then either
// built into a fresh convolver (eq_configure, session build) or committed into a running one (eq_commit_graphic_plan, O(1)). The two paths
// share this one design function, so a fresh build and a swap give the same kernel bit for bit. The fold is graphic-only; the parametric
// cascade keeps its own pre-gain multiply.

/** The combined EQ pre-gain (preamp + headroom + the auto-attenuation of a positive peak), as a linear double: the one expression behind both
 *  the snapshot pre_gain_linear and the factor folded into the kernel. */
static double eq_combined_pre_gain_linear(double preamp_db, double headroom_db, float reported_peak_db) {
    const float auto_atten = (reported_peak_db > 0.0f) ? -reported_peak_db : 0.0f;
    const double combined_db = preamp_db + headroom_db + (double)auto_atten;
    return (combined_db != 0.0) ? voxmachina::resampler_trig::exp(combined_db / 20.0 * LN10) : 1.0;
}

/** A prepared graphic kernel and what the snapshot needs about it. */
struct EqGraphicDesign {
    ConvKernel* kernel = nullptr;     // the pre-gain folded in; owned by the holder of the design
    int taps = 0;
    float peak_db = 0.0f;             // the FIR measured peak (before the fold), the one cast to float
    double pre_gain_linear = 1.0;     // the folded factor
};

/** Design the graphic kernel for a non-flat band table. Returns 0 on success, 1 on a tap-buffer allocation failure, 2 when the kernel could not be prepared. */
static int eq_design_graphic(const BiquadBandRaw* raw_bands, int raw_count, int sample_rate_hz, int channels, int block,
                             double preamp_clamped_db, double headroom_clamped_db, EqGraphicDesign* design) {
    design->kernel = nullptr;
    design->taps = 0;
    const size_t tap_count = compute_fir_tap_count(sample_rate_hz);
    double* taps = (double*)calloc(tap_count, sizeof(double));
    if (!taps) return 1;
    size_t actual = 0;
    synthesize_graphic_fir(raw_bands, raw_count, sample_rate_hz, taps, &actual);
    design->taps = (int)actual;
    design->peak_db = (float)compute_fir_peak_db(taps, actual);
    design->pre_gain_linear = eq_combined_pre_gain_linear(preamp_clamped_db, headroom_clamped_db, design->peak_db);
    design->kernel = convolver_prepare_kernel_double_gain(sample_rate_hz, channels, block, taps, (int)actual, /*ir_channels*/ 1,
                                                          design->pre_gain_linear);
    free(taps);
    return design->kernel ? 0 : 2;
}

/** The opaque plan: a kernel, the numbers the snapshot and the diagnostics need, and the graphic snapshot a commit publishes. The kernel is owned
 *  by the plan until a commit moves it into the convolver (kernel_live: the convolver owns it, the plan does not free it); a plan RETIRED by a
 *  later commit gets its old kernel back (kernel_live false) and frees it with eq_plan_free. */
struct EqKernelPlan {
    ConvKernel* kernel;
    bool kernel_live;
    int sample_rate_hz;
    int channels;
    int block;
    int taps;
    float peak_db;
    float pre_gain_db;           // preamp + headroom + auto-attenuation (diagnostic), as eq_effective_pre_gain_db reports
    EqConfigSnapshot snap;       // the graphic snapshot (biquad coefficients are NOT carried: a flip to parametric goes through eq_configure)
};

/** The plan that stands for the kernel a freshly built convolver was created with (kernel_live: the convolver owns the kernel). nullptr on allocation failure. */
static EqKernelPlan* eq_make_live_plan(int sample_rate_hz, int channels, int block, const EqGraphicDesign& design) {
    auto* plan = new (std::nothrow) EqKernelPlan();
    if (!plan) return nullptr;
    plan->kernel = design.kernel;
    plan->kernel_live = true;
    plan->sample_rate_hz = sample_rate_hz;
    plan->channels = channels;
    plan->block = block;
    plan->taps = design.taps;
    plan->peak_db = design.peak_db;
    plan->pre_gain_db = 0.0f;
    return plan;
}

void eq_plan_free(EqKernelPlan* plan) {
    if (!plan) return;
    if (!plan->kernel_live) convolver_kernel_free(plan->kernel);
    delete plan;
}

/** Tear down the graphic convolver and its live-plan shell (the convolver frees the live kernel). */
static void eq_drop_fir(NativeEqState* state) {
    if (state->fir_convolver) {
        convolver_destroy(state->fir_convolver);
        state->fir_convolver = nullptr;
    }
    if (state->fir_plan) {
        eq_plan_free(state->fir_plan);   // kernel_live: only the shell is freed
        state->fir_plan = nullptr;
    }
    state->fir_convolver_taps = 0;
}

// ---- Lifecycle ----

NativeEqState* eq_create(int /*max_bands*/, int channel_count, int sample_rate_hz) {
    // calloc zero-inits, then placement-new the atomics and mutex for proper initialization.
    auto* mem = calloc(1, sizeof(NativeEqState));
    // Top-level allocation null-check. Without this, placement-new on a null buffer
    // dereferences before any later graceful-failure path can run, defeating
    // the rest of the allocation hardening below.
    if (!mem) return nullptr;
    auto* state = new (mem) NativeEqState();
    state->sample_rate_hz = sample_rate_hz;
    state->channel_count = std::min(channel_count, EQ_MAX_CHANNELS);
    state->front_index.store(0);
    state->reading_buffer.store(-1);
    state->config_generation.store(0);
    state->last_seen_generation = -1;
    state->smoothing_remaining = 0;
    state->smoothing_block_size = 0;
    for (int i = 0; i < 2; i++) {
        state->buffers[i].band_count = 0;
        state->buffers[i].pre_gain_linear = 1.0;
        state->buffers[i].peak_gain_db = 0.0f;
        state->buffers[i].mode = EQ_MODE_PARAMETRIC;
        state->buffers[i].band_table_flat = true;
        state->buffers[i].bands_identity = true;
    }
    for (int b = 0; b < EQ_MAX_BANDS; b++) {
        state->current_coeffs[b] = compute_unity();
    }
    // FIR sub-engine: lazy-allocated on first graphic configure. Ring buffers
    // are allocated up-front so eq_process never touches the heap.
    state->fir_convolver = nullptr;
    state->fir_plan = nullptr;
    state->fir_convolver_taps = 0;
    state->fir_peak_gain_db = 0.0f;
    // The block is chosen once, here, from the (invariant) sample rate; both rings are allocated for the largest block so a tier
    // never allocates, reallocates or resizes after this point.
    state->fir_block = eq_fir_block_for_rate(sample_rate_hz);
    state->fir_input_ring  = (double*)calloc(EQ_FIR_BLOCK_MAX * EQ_MAX_CHANNELS, sizeof(double));
    // Parametric double scratch: allocated here so eq_process never touches the heap.
    state->parametric_scratch = (double*)calloc(
        (size_t)EQ_PROCESS_BLOCK_FRAMES * EQ_MAX_CHANNELS, sizeof(double));
    // Scale output ring to the session's sample rate. At high rates (705.6 kHz+)
    // framesPerChunk exceeds a static 4096 — the ring must hold pre-roll +
    // a full chunk's convolved output before phase-2 drain.
    const int chunk_estimate = std::max(1, sample_rate_hz / 100);
    const int ring_need = chunk_estimate + 4 * EQ_FIR_BLOCK_MAX;
    const int ring_frames = ((std::max(NativeEqState::FIR_OUTPUT_RING_MIN_FRAMES, ring_need)
                              + EQ_FIR_BLOCK_MAX - 1) / EQ_FIR_BLOCK_MAX) * EQ_FIR_BLOCK_MAX;
    state->fir_output_ring_capacity = ring_frames;
    state->fir_output_ring = (double*)calloc(
        ring_frames * EQ_MAX_CHANNELS, sizeof(double));
    // Ring-buffer allocation failure
    // would otherwise let a null pointer reach memcpy/memset on the audio hot path.
    // Probability is vanishingly low for the input ring (16 KB stereo, doubles); the output ring
    // scales with sample rate (80 KB stereo at 48 kHz, 176 KiB at 705.6 kHz, 192 KiB at 768 kHz, doubles).
    // Graceful null-handle return preserves the use-after-free / null-deref invariant.
    // Caller (eq_create JNI binding) propagates null as a failed handle.
    if (!state->fir_input_ring || !state->fir_output_ring || !state->parametric_scratch) {
        if (state->fir_input_ring)   free(state->fir_input_ring);
        if (state->fir_output_ring)  free(state->fir_output_ring);
        if (state->parametric_scratch) free(state->parametric_scratch);
        state->~NativeEqState();
        free(state);
        return nullptr;
    }
    state->fir_input_count  = 0;
    state->fir_output_head  = 0;
    state->fir_output_tail  = 0;
    state->fir_pre_rolled   = false;
    return state;
}

void eq_destroy(NativeEqState* state) {
    if (!state) return;
    eq_drop_fir(state);
    if (state->fir_input_ring)   free(state->fir_input_ring);
    if (state->fir_output_ring)  free(state->fir_output_ring);
    if (state->parametric_scratch) free(state->parametric_scratch);
    state->~NativeEqState();
    free(state);
}

// ---- Configuration ----

void eq_configure(NativeEqState* state,
                  const float* frequencies, const float* gains_db,
                  const float* q_values, const int* filter_types,
                  const bool* enabled, int band_count,
                  float preamp_db, float headroom_db,
                  int mode) {
    if (!state) return;

    // Serialize concurrent configure() calls. Not held by process() — no priority inversion.
    std::lock_guard<std::mutex> lock(state->configure_mutex);

    int count = std::min(band_count, EQ_MAX_BANDS);

    // Write to back buffer. Spin-wait if process() is currently reading it.
    // Bounded by one chunk period (~10ms). Called from UI/IO thread — acceptable.
    int back = 1 - state->front_index.load(std::memory_order_acquire);
    while (state->reading_buffer.load(std::memory_order_acquire) == back) {
        eq_spin_pause();
    }
    EqConfigSnapshot* snap = &state->buffers[back];

    snap->band_count = count;
    // NaN rule: the design transcendentals return NaN outside their domain, and a NaN in a recursive
    // state never clears, so each band gain, the preamp and the headroom are held to +-200 dB before design (absurd inputs only).
    const double preamp_clamped_db = clamp_db(preamp_db);
    const double headroom_clamped_db = clamp_db(headroom_db);
    snap->preamp_db = (float)preamp_clamped_db;
    snap->headroom_db = (float)headroom_clamped_db;
    snap->mode = (mode == EQ_MODE_GRAPHIC) ? EQ_MODE_GRAPHIC : EQ_MODE_PARAMETRIC;

    // Always compute biquad coefficients — keeps the parametric path correct
    // for an immediate mode-flip back without an extra configure round-trip.
    float peak_gain = 0.0f;
    bool has_enabled_cut = false;   // an enabled HIGH_PASS / LOW_PASS band: never identity, whatever its stored gain
    for (int i = 0; i < count; i++) {
        snap->enabled[i] = enabled[i];
        snap->filter_type[i] = enabled[i] ? filter_types[i] : -1;  // kernel selection; -1 = unity, kernel E
        if (enabled[i]) {
            const double band_gain_db = clamp_db(gains_db[i]);
            snap->coeffs[i] = compute_coefficients(
                frequencies[i], band_gain_db, q_values[i],
                filter_types[i], state->sample_rate_hz);
            // A cut band's stored gain is ignored by its filter: it must not lower the level for nothing.
            const bool is_cut = filter_types[i] == EQ_FILTER_HIGH_PASS || filter_types[i] == EQ_FILTER_LOW_PASS;
            if (is_cut) {
                has_enabled_cut = true;
            } else if (band_gain_db > peak_gain) {
                peak_gain = (float)band_gain_db;
            }
        } else {
            snap->coeffs[i] = compute_unity();
        }
    }
    for (int i = count; i < EQ_MAX_BANDS; i++) {
        snap->enabled[i] = false;
        snap->filter_type[i] = -1;
        snap->coeffs[i] = compute_unity();
    }

    // ---- Build the BiquadBandRaw view for the FIR predicates ----
    BiquadBandRaw raw_bands[FIR_SYNTH_MAX_BANDS];
    int raw_count = std::min(count, (int)FIR_SYNTH_MAX_BANDS);
    for (int i = 0; i < raw_count; i++) {
        raw_bands[i].frequency = frequencies[i];
        raw_bands[i].gain_db   = (float)clamp_db(gains_db[i]);   // the NaN rule: resampler_trig::exp is NaN beyond its domain
        raw_bands[i].q         = q_values[i];
        raw_bands[i].enabled   = enabled[i];
    }
    snap->band_table_flat = is_band_table_flat(raw_bands, raw_count);
    // Type-aware identity (the rule of compute_coefficients: a band is identity iff disabled, or gain 0 on a peak or shelf;
    // HP/LP are never identity). Answers eq_is_flat ONLY; band_table_flat stays gain-only and gates every graphic FIR use (graphic bands are all PEAK).
    snap->bands_identity = snap->band_table_flat && !has_enabled_cut;

    if (snap->mode == EQ_MODE_GRAPHIC) {
        // Graphic: synthesize FIR + rebuild convolver if there is gain to apply.
        // Flat band tables are NOT synthesized — eq_process gates on
        // band_table_flat and routes through unmodified (chain-membership gate
        // semantics). We still leave fir_convolver non-null if it was
        // already allocated; resetting its state below keeps re-engagement clean.
        if (!snap->band_table_flat) {
            // The kernel is designed OFF the live state (synthesis, the peak, the pre-gain, the double-double spectra with the pre-gain FOLDED in:
            // one rounding, universal from session build on); then the old convolver is torn down and the new one built around it.
            EqGraphicDesign design;
            const int built = eq_design_graphic(raw_bands, raw_count, state->sample_rate_hz, state->channel_count, state->fir_block,
                                                preamp_clamped_db, headroom_clamped_db, &design);
            eq_drop_fir(state);
            if (built == 0) {
                state->fir_convolver = convolver_create_from_kernel(design.kernel, design.taps);
                if (!state->fir_convolver) {
                    convolver_kernel_free(design.kernel);
                } else {
                    state->fir_plan = eq_make_live_plan(state->sample_rate_hz, state->channel_count, state->fir_block, design);
                    if (!state->fir_plan) {   // no shell for the commit protocol: refuse the whole build, as a failed convolver
                        convolver_destroy(state->fir_convolver);
                        state->fir_convolver = nullptr;
                    }
                }
            }
            if (state->fir_convolver) {
                state->fir_convolver_taps = design.taps;
                state->fir_peak_gain_db = design.peak_db;   // measured in double; the one cast to the float field

                // Pre-roll: seed the output ring with one block of zero-padded
                // input convolution. Ensures phase-2 drain in eq_process_graphic_fir
                // can satisfy the first call's `frames` even when chunk-size doesn't
                // divide block-size (e.g., 480-frame USB-iso chunk vs 256-frame block, state->fir_block).
                //
                // Without pre-roll: Call 1 enters with output ring empty, phase-1
                // produces floor(frames/block) blocks, phase-2 drains `frames` →
                // under-fill of `frames - floor(frames/block)*block` (e.g., 224 frames
                // for frames=480, block=256). The under-fill manifests as a periodic
                // ~5ms silence injection — audible as ~188 Hz static.
                //
                // With pre-roll: output ring carries `block` frames at first call,
                // satisfying the worst-case under-fill. Trade-off is a one-block
                // latency delay (fir_block frames: 5.3 ms at 48 kHz; 1.3 ms at 768 kHz with block 1024) on EQ engagement, acceptable.
                state->fir_input_count  = 0;
                state->fir_output_head  = 0;
                state->fir_output_tail  = 0;
                // Zero-pad the input ring (already zero from calloc / prior reset)
                // and run one convolve into the output ring.
                memset(state->fir_input_ring, 0,
                       EQ_FIR_BLOCK_MAX * EQ_MAX_CHANNELS * sizeof(double));
                memcpy(state->fir_output_ring, state->fir_input_ring,
                       state->fir_block * EQ_MAX_CHANNELS * sizeof(double));
                convolver_process_double(state->fir_convolver,
                                         state->fir_output_ring, state->fir_block);
                state->fir_output_tail = state->fir_block;
                state->fir_pre_rolled  = true;
            } else if (built == 1) {
                // Allocation failure: no convolver, fallback to unity (eq_process
                // will treat band_table_flat as the gate, but we already set it false;
                // be safe and force flat).
                snap->band_table_flat = true;
                snap->bands_identity = true;   // forced flat, as eq_is_flat answers here
                state->fir_peak_gain_db = 0.0f;
            } else {
                state->fir_convolver_taps = 0;
                state->fir_peak_gain_db = 0.0f;
                state->fir_pre_rolled = false;
            }
        } else {
            // Flat graphic config: keep any existing convolver allocation but
            // reset its filter state so re-engagement is glitch-free.
            if (state->fir_convolver) {
                convolver_reset(state->fir_convolver);
            }
            state->fir_peak_gain_db = 0.0f;
        }
        // State hygiene: clear biquad delay-line state so a future flip back to
        // PARAMETRIC starts from silence rather than stale state.
        memset(state->w1, 0, sizeof(state->w1));
        memset(state->w2, 0, sizeof(state->w2));
    } else {
        // Parametric: reset FIR sub-engine state so a future flip into GRAPHIC
        // starts from silence rather than stale partition history.
        if (state->fir_convolver) {
            convolver_reset(state->fir_convolver);
        }
        state->fir_input_count = 0;
        state->fir_output_head = 0;
        state->fir_output_tail = 0;
        // Clear pre-roll flag — flip back to GRAPHIC will trigger fresh pre-roll
        // on the next eq_configure(GRAPHIC) call.
        state->fir_pre_rolled  = false;
    }

    // ---- Peak gain (mode-aware) ----
    // Parametric peak comes from the band-table max gain (existing behavior).
    // Graphic peak comes from the synthesized FIR's magnitude spectrum after
    // min-phase conversion (auto-attenuation sees the actual rendered peak).
    float reported_peak_db;
    if (snap->mode == EQ_MODE_GRAPHIC) {
        // For flat-graphic config the peak is 0 dB; otherwise use the cached
        // post-min-phase peak we just computed.
        reported_peak_db = snap->band_table_flat ? 0.0f : state->fir_peak_gain_db;
    } else {
        reported_peak_db = peak_gain;
    }
    snap->peak_gain_db = reported_peak_db;

    // The one expression behind the snapshot factor and the factor folded into the graphic kernel above.
    snap->pre_gain_linear = eq_combined_pre_gain_linear(preamp_clamped_db, headroom_clamped_db, reported_peak_db);

    // Atomic swap + generation bump — publish to processing thread
    state->front_index.store(back, std::memory_order_release);
    state->config_generation.fetch_add(1, std::memory_order_release);
}

// ---- Processing ----

static inline void lerp_coeffs(EqCoeffs* out, const EqCoeffs* from,
                                const EqCoeffs* to, double t) {
    out->b0 = from->b0 + (to->b0 - from->b0) * t;
    out->b1 = from->b1 + (to->b1 - from->b1) * t;
    out->b2 = from->b2 + (to->b2 - from->b2) * t;
    out->a1 = from->a1 + (to->a1 - from->a1) * t;
    out->a2 = from->a2 + (to->a2 - from->a2) * t;
}

static void eq_process_graphic_fir(NativeEqState* state,
                                   double* buffer, int frames, int channels);

// ---- The parametric kernels (float64 DF-II-T, fused multiply-adds SPELLED) ----
//
// The spelling is chosen PER BAND from its configured filter type, per call, OUTSIDE the per-sample loop. Every spelling is
// written ONCE as a template over the lane type T (double, or the two-lane v2d), so the scalar kernel and the stereo vector kernel
// are the same operations by construction and bit-identical. p_i = b_i * x is each its own rounded product; fma(a, b, c) is one
// rounding; the parenthesisation below is the spelling. Per-sample, per-channel op counts in brackets.
//
//   E  (LOW_SHELF, HIGH_SHELF, unity, anything else; and PEAK when b1 != a1)       [4 fma + 1 mul = 5 ops]
//        y = fma(b0, x, w1);  nw1 = fma(-a1, y, fma(b1, x, w2));  nw2 = fma(-a2, y, b2 * x)
//   K3 (HIGH_PASS): the spelling that suited p1 = -2 p0; nearest-filter rounding publishes b0, b1, b2 independently, so that relation no longer holds
//        in most bands (the DC leak it costs is <= -299 dB for HP, and <= -307 dB at Nyquist for LP).
//        K3 is retained as a correct kernel for any coefficients.
//                                                                                  [3 mul + 2 add + 2 fma = 7 ops]
//        y = p0 + w1;  nw1 = fma(-a1, y, p1) + w2;  nw2 = fma(-a2, y, p2)
//   K2 (LOW_PASS)                                                                  [3 mul + 2 add + 2 fma = 7 ops]
//        y = p0 + w1;  nw1 = fma(-a1, y, w2) + p1;  nw2 = fma(-a2, y, p2)
//   Q2 (PEAK, ONLY when b1 and a1 are bit-identical in this call, -0.0 vs +0.0 compared as bits; else E)
//                                                                                  [3 fma + 1 sub + 1 mul = 5 ops]
//        y = fma(b0, x, w1);  d = x - y;  nw1 = fma(b1, d, w2);  nw2 = fma(-a2, y, b2 * x)
//        (the exact identity b1*x - a1*y = b1*(x - y) when b1 == a1)
//
// K2 and K3 are correct for any coefficients; Q2 is guarded. The kernel follows the band's CURRENT configured type in the snapshot, so a
// type change runs the previous coefficients for one call under the new type's kernel (lawful: the smoothing t is always 0 for a
// type-changing coefficient set, and K2/K3 hold for any coefficients, Q2 is guarded by the bit test).
// Every spelling is followed by the software denormal flush (below EQ_DENORMAL_THRESHOLD in magnitude -> +0.0) on nw1 and nw2.
// Stereo is one v2d (lane 0 = L, lane 1 = R); mono, and any channel count other than 2, runs scalar.
// EQUAL_DEPTH_SCALAR compiles the vector path out so stereo runs the scalar spelling too.

enum EqKernel { EQ_KERNEL_E = 0, EQ_KERNEL_K2, EQ_KERNEL_K3, EQ_KERNEL_Q2 };

/** The kernel for one band this call, from its configured type and (for PEAK) the bit-identity of b1 and a1. */
static inline EqKernel eq_choose_kernel(int filter_type, const EqCoeffs& c) {
    switch (filter_type) {
        case EQ_FILTER_HIGH_PASS: return EQ_KERNEL_K3;
        case EQ_FILTER_LOW_PASS:  return EQ_KERNEL_K2;
        case EQ_FILTER_PEAK:
            return (std::memcmp(&c.b1, &c.a1, sizeof(double)) == 0) ? EQ_KERNEL_Q2 : EQ_KERNEL_E;
        default:                  return EQ_KERNEL_E;
    }
}

static inline double eq_flush(double w) {
    return (std::fabs(w) < EQ_DENORMAL_THRESHOLD) ? 0.0 : w;
}

// Lane-type shims: ONE spelling, two instantiations.
static inline double efma(double a, double b, double c) { return std::fma(a, b, c); }
#if !defined(EQUAL_DEPTH_SCALAR)
static inline v2d efma(v2d a, v2d b, v2d c) { return vfma(a, b, c); }
static inline v2d eq_flush2(v2d w) { return v2d{eq_flush(w[0]), eq_flush(w[1])}; }
#endif
static inline double eq_flush2(double w) { return eq_flush(w); }

/** A band's coefficients in lane type T; the feedback terms are held negated (exact). */
template <class T>
struct EqLaneCoeffs {
    T b0, b1, b2, na1, na2;
};

/** One sample, one spelling K: returns y and updates w1, w2 (flushed). */
template <EqKernel K, class T>
static inline T eq_step(const EqLaneCoeffs<T>& c, T x, T& w1, T& w2) {
    T y, nw1, nw2;
    if constexpr (K == EQ_KERNEL_K3) {
        const T p0 = c.b0 * x, p1 = c.b1 * x, p2 = c.b2 * x;
        y = p0 + w1;
        nw1 = efma(c.na1, y, p1) + w2;
        nw2 = efma(c.na2, y, p2);
    } else if constexpr (K == EQ_KERNEL_K2) {
        const T p0 = c.b0 * x, p1 = c.b1 * x, p2 = c.b2 * x;
        y = p0 + w1;
        nw1 = efma(c.na1, y, w2) + p1;
        nw2 = efma(c.na2, y, p2);
    } else if constexpr (K == EQ_KERNEL_Q2) {
        y = efma(c.b0, x, w1);
        const T d = x - y;
        nw1 = efma(c.b1, d, w2);
        nw2 = efma(c.na2, y, c.b2 * x);
    } else {
        y = efma(c.b0, x, w1);
        nw1 = efma(c.na1, y, efma(c.b1, x, w2));
        nw2 = efma(c.na2, y, c.b2 * x);
    }
    w1 = eq_flush2(nw1);
    w2 = eq_flush2(nw2);
    return y;
}

template <EqKernel K>
static void eq_band_scalar_k(const EqCoeffs& cc, double* bw1, double* bw2, double* buf, int frames, int channels) {
    const EqLaneCoeffs<double> c{cc.b0, cc.b1, cc.b2, -cc.a1, -cc.a2};
    for (int f = 0; f < frames; f++) {
        for (int ch = 0; ch < channels; ch++) {
            const int idx = f * channels + ch;
            buf[idx] = eq_step<K, double>(c, buf[idx], bw1[ch], bw2[ch]);
        }
    }
}

static void eq_band_scalar(EqKernel k, const EqCoeffs& c, double* bw1, double* bw2,
                           double* buf, int frames, int channels) {
    switch (k) {
        case EQ_KERNEL_K3: eq_band_scalar_k<EQ_KERNEL_K3>(c, bw1, bw2, buf, frames, channels); break;
        case EQ_KERNEL_K2: eq_band_scalar_k<EQ_KERNEL_K2>(c, bw1, bw2, buf, frames, channels); break;
        case EQ_KERNEL_Q2: eq_band_scalar_k<EQ_KERNEL_Q2>(c, bw1, bw2, buf, frames, channels); break;
        default:           eq_band_scalar_k<EQ_KERNEL_E>(c, bw1, bw2, buf, frames, channels); break;
    }
}

#if !defined(EQUAL_DEPTH_SCALAR)
template <EqKernel K>
static void eq_band_stereo_k(const EqCoeffs& cc, double* bw1, double* bw2, double* buf, int frames) {
    const EqLaneCoeffs<v2d> c{splat(cc.b0), splat(cc.b1), splat(cc.b2), splat(-cc.a1), splat(-cc.a2)};
    v2d w1 = ld2(bw1);
    v2d w2 = ld2(bw2);
    for (int f = 0; f < frames; f++) {
        double* ptr = buf + f * 2;
        st2(ptr, eq_step<K, v2d>(c, ld2(ptr), w1, w2));
    }
    st2(bw1, w1);
    st2(bw2, w2);
}

static void eq_band_stereo(EqKernel k, const EqCoeffs& c, double* bw1, double* bw2, double* buf, int frames) {
    switch (k) {
        case EQ_KERNEL_K3: eq_band_stereo_k<EQ_KERNEL_K3>(c, bw1, bw2, buf, frames); break;
        case EQ_KERNEL_K2: eq_band_stereo_k<EQ_KERNEL_K2>(c, bw1, bw2, buf, frames); break;
        case EQ_KERNEL_Q2: eq_band_stereo_k<EQ_KERNEL_Q2>(c, bw1, bw2, buf, frames); break;
        default:           eq_band_stereo_k<EQ_KERNEL_E>(c, bw1, bw2, buf, frames); break;
    }
}
#endif

// One call plan: the front snapshot, its frame accounting and the per-band coefficients, formed ONCE per call
// (before any sub-blocking) on the smoothing schedule: t is constant within a call.
struct EqCallPlan {
    const EqConfigSnapshot* cfg;
    int channels;
    int frames;
    EqCoeffs coeffs[EQ_MAX_BANDS];
};

/** Open a call. Returns false (guard already released) when there is nothing to do. */
static bool eq_begin_call(NativeEqState* state, int sample_count, EqCallPlan* plan) {
    // Read front buffer — atomic load. Publish reading_buffer so configure() avoids it.
    int front = state->front_index.load(std::memory_order_acquire);
    state->reading_buffer.store(front, std::memory_order_release);
    const EqConfigSnapshot* cfg = &state->buffers[front];
    if (cfg->band_count == 0) {
        state->reading_buffer.store(-1, std::memory_order_release);
        return false;
    }

    int channels = state->channel_count;
    int frames = sample_count / channels;
    if (frames == 0) {
        state->reading_buffer.store(-1, std::memory_order_release);
        return false;
    }

    // Detect new config via generation counter (avoids ABA on double-swap)
    int gen = state->config_generation.load(std::memory_order_acquire);
    if (gen != state->last_seen_generation) {
        state->last_seen_generation = gen;
        state->smoothing_block_size = frames;
        state->smoothing_remaining = frames;
    }

    plan->cfg = cfg;
    plan->channels = channels;
    plan->frames = frames;

    // PARAMETRIC: per-band coefficients, smoothed or not, once for the whole call.
    if (cfg->mode != EQ_MODE_GRAPHIC) {
        const bool smoothing = state->smoothing_remaining > 0;
        const double t = smoothing
            ? 1.0 - ((double)state->smoothing_remaining / (double)state->smoothing_block_size)
            : 0.0;
        for (int band = 0; band < cfg->band_count; band++) {
            if (!cfg->enabled[band]) continue;
            if (smoothing) {
                lerp_coeffs(&plan->coeffs[band], &state->current_coeffs[band], &cfg->coeffs[band], t);
            } else {
                plan->coeffs[band] = cfg->coeffs[band];
                state->current_coeffs[band] = plan->coeffs[band];
            }
        }
    }
    return true;
}

/** Close a call: advance the smoothing schedule and release the reading guard. */
static void eq_end_call(NativeEqState* state, const EqCallPlan& plan) {
    const EqConfigSnapshot* cfg = plan.cfg;
    if (cfg->mode == EQ_MODE_GRAPHIC) {
        // Smoothing-counter advance: graphic mode does not use coefficient
        // smoothing (the convolver handles its own state), but the legacy
        // biquad smoothing accounting needs to drain so that a future flip
        // back to parametric does not re-trigger smoothing on a stale gen.
        if (state->smoothing_remaining > 0) {
            state->smoothing_remaining -= plan.frames;
            if (state->smoothing_remaining < 0) state->smoothing_remaining = 0;
        }
    } else if (state->smoothing_remaining > 0) {
        state->smoothing_remaining -= plan.frames;
        if (state->smoothing_remaining <= 0) {
            state->smoothing_remaining = 0;
            for (int i = 0; i < cfg->band_count; i++) {
                state->current_coeffs[i] = cfg->coeffs[i];
            }
        }
    }
    // Release reading guard — configure() may now write to this buffer
    state->reading_buffer.store(-1, std::memory_order_release);
}

/** The EQ's pre-gain (both modes): one double multiply per sample, over `frames` frames of doubles. */
static void eq_pre_gain(const EqConfigSnapshot* cfg, double* buf, int sample_count) {
    if (cfg->pre_gain_linear == 1.0) return;
    const double g = cfg->pre_gain_linear;
    for (int i = 0; i < sample_count; i++) buf[i] *= g;
}

/** THE parametric core, shared by the float and double entries: pre-gain, then every band in sequence, on `frames` frames of doubles. */
static void eq_parametric_core(NativeEqState* state, const EqCallPlan& plan, double* buf, int frames) {
    const EqConfigSnapshot* cfg = plan.cfg;
    const int channels = plan.channels;

    eq_pre_gain(cfg, buf, frames * channels);

    for (int band = 0; band < cfg->band_count; band++) {
        if (!cfg->enabled[band]) continue;
        double* bw1 = state->w1[band];
        double* bw2 = state->w2[band];
        const EqKernel kern = eq_choose_kernel(cfg->filter_type[band], plan.coeffs[band]);
#if !defined(EQUAL_DEPTH_SCALAR)
        if (channels == 2) {
            eq_band_stereo(kern, plan.coeffs[band], bw1, bw2, buf, frames);
            continue;
        }
#endif
        eq_band_scalar(kern, plan.coeffs[band], bw1, bw2, buf, frames, channels);
    }
}

/** THE graphic core, shared by the float and double entries: (when the table is non-flat) the FIR path, whose kernel carries the pre-gain, else
 *  the pre-gain in double, on `frames` frames of doubles. GRAPHIC mode with a non-flat band table runs the synthesized FIR via the engine's internal
 *  partitioned-overlap-save convolver instance. GRAPHIC-flat (band-table-flat) passes through (the cascade was a no-op there). */
static void eq_graphic_core(NativeEqState* state, const EqCallPlan& plan, double* buf, int frames) {
    const EqConfigSnapshot* cfg = plan.cfg;
    if (!cfg->band_table_flat && state->fir_convolver != nullptr) {
        // The pre-gain is FOLDED into the kernel (eq_design_graphic): no separate multiply on this path, so it is applied exactly once.
        eq_process_graphic_fir(state, buf, frames, plan.channels);
    } else {
        eq_pre_gain(cfg, buf, frames * plan.channels);   // flat table (or no convolver): the pre-gain alone
    }
}

// The one body behind both entries: exactly one of fbuf / dbuf is non-null. Widen once (float entry) -> pre-gain -> the mode's core ->
// cast once, in sub-blocks of at most EQ_PROCESS_BLOCK_FRAMES. The FIR path's output stream does not depend on how a call is split.
static void eq_process_impl(NativeEqState* state, float* fbuf, double* dbuf, int sample_count) {
    if (!state || sample_count <= 0) return;
    EqCallPlan plan;
    if (!eq_begin_call(state, sample_count, &plan)) return;
    const EqConfigSnapshot* cfg = plan.cfg;
    const int channels = plan.channels;
    const bool graphic = (cfg->mode == EQ_MODE_GRAPHIC);

    for (int done = 0; done < plan.frames; done += EQ_PROCESS_BLOCK_FRAMES) {
        const int n = std::min(EQ_PROCESS_BLOCK_FRAMES, plan.frames - done);
        const int count = n * channels;
        if (dbuf) {
            double* d = dbuf + (size_t)done * channels;
            if (graphic) eq_graphic_core(state, plan, d, n);
            else eq_parametric_core(state, plan, d, n);
        } else {
            float* f = fbuf + (size_t)done * channels;
            double* d = state->parametric_scratch;
            for (int i = 0; i < count; i++) d[i] = (double)f[i];
            if (graphic) eq_graphic_core(state, plan, d, n);
            else eq_parametric_core(state, plan, d, n);
            for (int i = 0; i < count; i++) f[i] = (float)d[i];
        }
    }
    // A trailing partial frame (sample_count not a multiple of channels) takes the pre-gain only.
    if (cfg->pre_gain_linear != 1.0) {
        for (int i = plan.frames * channels; i < sample_count; i++) {
            if (dbuf) dbuf[i] *= cfg->pre_gain_linear;
            else fbuf[i] = (float)((double)fbuf[i] * cfg->pre_gain_linear);
        }
    }

    eq_end_call(state, plan);
}

void eq_process(NativeEqState* state, float* buffer, int sample_count) {
    if (!buffer) return;
    eq_process_impl(state, buffer, nullptr, sample_count);
}

void eq_process_double(NativeEqState* state, double* buffer, int sample_count) {
    if (!buffer) return;
    eq_process_impl(state, nullptr, buffer, sample_count);
}

// ---- Graphic-mode FIR processing (block-aligned ring-buffer wrapper) -------
//
// The convolver consumes exactly state->fir_block frames per call (256, or 1024 at the top 65,536-tap tier). eq_process
// is given arbitrary sample counts. We accumulate input frames in
// fir_input_ring; when full, run the convolution; append the result to
// fir_output_ring; emit at most `frames` frames from the output ring back
// into `buffer`. Until the steady-state delay (one block) is filled, the
// emitted samples are silence — arch.DSP.4 frame-count preservation holds (we
// always write exactly `frames * channels` samples back), with intrinsic
// block-size latency.
static void eq_process_graphic_fir(NativeEqState* state,
                                   double* buffer, int frames, int channels) {
    const int block = state->fir_block;
    double* in_ring  = state->fir_input_ring;
    double* out_ring = state->fir_output_ring;

    // Phase-separated consume/produce avoids the steady-state silence-injection bug that
    // produces audible static when chunk-size does not divide block-size.
    //
    // Background: USB-isochronous PCM sessions deliver framesPerChunk in 1/100
    // second alignments — 441 / 480 / 882 / 960 / 1764 / 1920 frames per call.
    // None of these divide the block (256, or 1024 at the top tiers). An interleaved
    // drain/fill loop exits with `produced == frames` met, but with unread
    // input remaining in the buffer. That input is lost (the next call overwrites
    // it). Periodic input loss → discontinuity → ~30 ms repeating glitches →
    // continuous broadband static. (DSD-decimated paths happened to deliver
    // block-aligned chunks in some configurations and were unaffected.)
    //
    // Scheme:
    //   Phase 1: consume ALL `frames` of input from `buffer` into the input
    //            ring, running convolves as blocks fill. Output stacks into
    //            the output ring. Buffer is read-only here.
    //   Phase 2: drain exactly `frames` of output from the output ring into
    //            `buffer`. Buffer is write-only here.
    //
    // Phase 1 reads buffer entirely before Phase 2 writes — no input/output
    // overlap. Pre-roll at eq_configure (one zero-padded convolve) seeds the
    // output ring so Phase 2 can satisfy `frames` even on the first call.
    //
    // No per-call stash is needed: Phase 1's complete consume happens before
    // any write to buffer.

    if (frames <= 0) return;

    // ---------- Phase 1: consume all `frames` of input ----------
    int consumed = 0;
    while (consumed < frames) {
        int in_need = block - state->fir_input_count;
        int in_remaining = frames - consumed;
        int copy = (in_need < in_remaining) ? in_need : in_remaining;

        memcpy(in_ring + state->fir_input_count * channels,
               buffer + consumed * channels,
               copy * channels * sizeof(double));
        state->fir_input_count += copy;
        consumed += copy;

        if (state->fir_input_count == block) {
            int tail_cap = state->fir_output_ring_capacity;
            // Defensive overflow guard — if output ring is full, drop oldest
            // queued block (head jumps forward). In normal operation this
            // never fires; the ring is sized for worst-case framesPerChunk.
            if (state->fir_output_tail + block > tail_cap) {
                int overflow = (state->fir_output_tail + block) - tail_cap;
                if (state->fir_output_head + overflow >= state->fir_output_tail) {
                    state->fir_output_head = 0;
                    state->fir_output_tail = 0;
                } else {
                    state->fir_output_head += overflow;
                    int queued = state->fir_output_tail - state->fir_output_head;
                    memmove(out_ring,
                            out_ring + state->fir_output_head * channels,
                            queued * channels * sizeof(double));
                    state->fir_output_head = 0;
                    state->fir_output_tail = queued;
                }
            }
            double* dst = out_ring + state->fir_output_tail * channels;
            memcpy(dst, in_ring, block * channels * sizeof(double));
            convolver_process_double(state->fir_convolver, dst, block);
            state->fir_output_tail += block;
            state->fir_input_count = 0;
        }
    }

    // ---------- Phase 2: drain `frames` of output ----------
    int out_avail = state->fir_output_tail - state->fir_output_head;
    int produced = 0;
    if (out_avail >= frames) {
        memcpy(buffer,
               out_ring + state->fir_output_head * channels,
               frames * channels * sizeof(double));
        state->fir_output_head += frames;
        produced = frames;
    } else {
        // Under-filled output. Should only happen if pre-roll was skipped
        // (allocation failure path) or in a rare cold-start before pre-roll
        // ran. Drain what we have, emit silence for the rest.
        if (out_avail > 0) {
            memcpy(buffer,
                   out_ring + state->fir_output_head * channels,
                   out_avail * channels * sizeof(double));
            state->fir_output_head += out_avail;
            produced = out_avail;
        }
        if (produced < frames) {
            memset(buffer + produced * channels, 0,
                   (frames - produced) * channels * sizeof(double));
        }
    }

    // Compact the ring if fully drained (avoids runaway indices over time).
    if (state->fir_output_head >= state->fir_output_tail) {
        state->fir_output_head = 0;
        state->fir_output_tail = 0;
    } else if (state->fir_output_head > state->fir_output_ring_capacity / 2) {
        // Periodic compaction to keep head/tail indices bounded.
        int queued = state->fir_output_tail - state->fir_output_head;
        memmove(out_ring,
                out_ring + state->fir_output_head * channels,
                queued * channels * sizeof(double));
        state->fir_output_head = 0;
        state->fir_output_tail = queued;
    }
}

// ---- State reset ----

void eq_reset(NativeEqState* state) {
    memset(state->w1, 0, sizeof(state->w1));
    memset(state->w2, 0, sizeof(state->w2));
    for (int i = 0; i < EQ_MAX_BANDS; i++) {
        state->current_coeffs[i] = compute_unity();
    }
    state->smoothing_remaining = 0;
    state->smoothing_block_size = 0;
    state->last_seen_generation = -1;

    // FIR sub-engine (reset both engines uniformly).
    if (state->fir_convolver) {
        convolver_reset(state->fir_convolver);
    }
    state->fir_input_count = 0;
    state->fir_output_head = 0;
    state->fir_output_tail = 0;
    state->fir_pre_rolled  = false;
    if (state->fir_input_ring) {
        memset(state->fir_input_ring, 0,
               EQ_FIR_BLOCK_MAX * EQ_MAX_CHANNELS * sizeof(double));
    }
    if (state->fir_output_ring) {
        memset(state->fir_output_ring, 0,
               state->fir_output_ring_capacity * EQ_MAX_CHANNELS * sizeof(double));
    }

    // Re-seed FIR pre-roll for live graphic non-flat sessions.
    // eq_reset() is called on real seek paths from
    // SessionCreationDispatcher (and the Kotlin EqProcessor.resetState())
    // WITHOUT a subsequent eq_configure(). If we leave the output ring empty
    // and `fir_pre_rolled = false`, the next eq_process call hits the
    // under-fill / silence-injection path described in the eq_configure
    // pre-roll comment — periodic ~5 ms gaps audible as ~188 Hz static.
    //
    // Mirror the pre-roll seed from eq_configure (lines ~691–717):
    // zero-padded input convolved one block forward, output ring carries
    // `block` frames at the next eq_process call. Trade-off is the same
    // one-block latency (5.3 ms @ 48 kHz) on the post-seek resumption.
    //
    // Read the front buffer to decide. eq_reset is pacing-thread only per
    // the header contract; the front-index acquire-load is the same pattern
    // eq_process uses to read the active config.
    const EqConfigSnapshot* cfg =
        &state->buffers[state->front_index.load(std::memory_order_acquire)];
    if (cfg->mode == EQ_MODE_GRAPHIC && !cfg->band_table_flat &&
        state->fir_convolver && state->fir_input_ring && state->fir_output_ring) {
        // fir_input_ring is already zero from the memset above.
        memcpy(state->fir_output_ring, state->fir_input_ring,
               state->fir_block * EQ_MAX_CHANNELS * sizeof(double));
        convolver_process_double(state->fir_convolver,
                                 state->fir_output_ring, state->fir_block);
        state->fir_output_tail = state->fir_block;
        state->fir_pre_rolled  = true;
    }
}

// ---- Diagnostics ----

float eq_peak_gain_db(const NativeEqState* state) {
    const EqConfigSnapshot* cfg = &state->buffers[state->front_index.load(std::memory_order_acquire)];
    return cfg->peak_gain_db;
}

float eq_effective_pre_gain_db(const NativeEqState* state) {
    const EqConfigSnapshot* cfg = &state->buffers[state->front_index.load(std::memory_order_acquire)];
    float auto_atten = (cfg->peak_gain_db > 0.0f) ? -cfg->peak_gain_db : 0.0f;
    return cfg->preamp_db + cfg->headroom_db + auto_atten;
}

int eq_get_tail_frames(const NativeEqState* state) {
    if (!state) return 0;
    const EqConfigSnapshot* cfg = &state->buffers[state->front_index.load(std::memory_order_acquire)];
    const bool graphic_live = cfg->mode == EQ_MODE_GRAPHIC && cfg->band_count != 0 && !cfg->band_table_flat && state->fir_convolver != nullptr;
    return graphic_live ? state->fir_block : 0;
}

// ---- The graphic kernel plan API: prepare, commit, free, warm (arch.DSP.1(c)) ----

EqKernelPlan* eq_prepare_graphic_plan(int sample_rate_hz, int channel_count,
                                      const float* freqs, const float* gains_db, const float* qs, const int* types, const bool* enabled,
                                      int count, float preamp_db, float headroom_db) {
    // qs is optional here: the graphic FIR synthesis does not read Q (BiquadBandRaw.q is kept for struct symmetry only).
    if (sample_rate_hz <= 0 || channel_count < 1 || !freqs || !gains_db || !types || !enabled || count <= 0) return nullptr;
    const int channels = std::min(channel_count, EQ_MAX_CHANNELS);
    const int n = std::min(count, EQ_MAX_BANDS);

    // The same NaN rule and band view as eq_configure.
    const double preamp_clamped_db = clamp_db(preamp_db);
    const double headroom_clamped_db = clamp_db(headroom_db);
    BiquadBandRaw raw_bands[FIR_SYNTH_MAX_BANDS];
    const int raw_count = std::min(n, (int)FIR_SYNTH_MAX_BANDS);
    for (int i = 0; i < raw_count; i++) {
        raw_bands[i].frequency = freqs[i];
        raw_bands[i].gain_db   = (float)clamp_db(gains_db[i]);
        raw_bands[i].q         = qs ? qs[i] : 0.0f;
        raw_bands[i].enabled   = enabled[i];
    }
    if (is_band_table_flat(raw_bands, raw_count)) return nullptr;   // flat: no kernel (the chain-membership gate)

    const int block = eq_fir_block_for_rate(sample_rate_hz);
    EqGraphicDesign design;
    if (eq_design_graphic(raw_bands, raw_count, sample_rate_hz, channels, block, preamp_clamped_db, headroom_clamped_db, &design) != 0) return nullptr;

    auto* plan = new (std::nothrow) EqKernelPlan();
    if (!plan) {
        convolver_kernel_free(design.kernel);
        return nullptr;
    }
    plan->kernel = design.kernel;
    plan->kernel_live = false;
    plan->sample_rate_hz = sample_rate_hz;
    plan->channels = channels;
    plan->block = block;
    plan->taps = design.taps;
    plan->peak_db = design.peak_db;
    const float auto_atten = (design.peak_db > 0.0f) ? -design.peak_db : 0.0f;
    plan->pre_gain_db = (float)preamp_clamped_db + (float)headroom_clamped_db + auto_atten;

    // The graphic snapshot a commit publishes: the same fields eq_configure writes for GRAPHIC mode with a non-flat table.
    EqConfigSnapshot& snap = plan->snap;
    snap.band_count = n;
    snap.preamp_db = (float)preamp_clamped_db;
    snap.headroom_db = (float)headroom_clamped_db;
    snap.mode = EQ_MODE_GRAPHIC;
    snap.band_table_flat = false;
    snap.bands_identity = false;   // graphic, non-flat (all PEAK): the same answer eq_is_flat gave from band_table_flat
    snap.peak_gain_db = design.peak_db;
    snap.pre_gain_linear = design.pre_gain_linear;
    for (int i = 0; i < EQ_MAX_BANDS; i++) {
        const bool live = i < n && enabled[i];
        snap.enabled[i] = live;
        snap.filter_type[i] = live ? types[i] : -1;
        snap.coeffs[i] = compute_unity();
    }
    return plan;
}

float eq_plan_peak_gain_db(const EqKernelPlan* plan) {
    return plan ? plan->peak_db : 0.0f;
}

float eq_plan_effective_pre_gain_db(const EqKernelPlan* plan) {
    return plan ? plan->pre_gain_db : 0.0f;
}

int eq_commit_graphic_plan(NativeEqState* state, EqKernelPlan* plan, EqKernelPlan** out_old) {
    if (!state || !plan || !out_old) return -1;
    if (plan->kernel_live || !plan->kernel) return -1;

    // Serialised against eq_configure (never taken by process); the Kotlin caller also holds nativeCallLock, so process is not running.
    std::lock_guard<std::mutex> lock(state->configure_mutex);

    const int front = state->front_index.load(std::memory_order_acquire);
    const EqConfigSnapshot& live = state->buffers[front];
    const bool graphic_live = live.mode == EQ_MODE_GRAPHIC && live.band_count != 0 && !live.band_table_flat &&
                              state->fir_convolver != nullptr && state->fir_plan != nullptr;
    if (!graphic_live) return 1;   // not graphic-live: the plan stays the caller's
    if (plan->block != state->fir_block || plan->taps != state->fir_convolver_taps ||
        plan->channels != state->channel_count || plan->sample_rate_hz != state->sample_rate_hz) return 2;

    // The back buffer must not be the one process() is reading (it is not, under the caller's lock; the wait is the same bounded one eq_configure has).
    const int back = 1 - front;
    while (state->reading_buffer.load(std::memory_order_acquire) == back) {
        eq_spin_pause();
    }

    ConvKernel* old_kernel = nullptr;
    if (convolver_commit_kernel(state->fir_convolver, plan->kernel, &old_kernel) != 0) return 3;   // nothing has changed

    // The kernel is the convolver now; the plan that stood for the old one takes the old kernel back and is handed out for the caller to free.
    EqKernelPlan* old_plan = state->fir_plan;
    old_plan->kernel = old_kernel;
    old_plan->kernel_live = false;
    plan->kernel_live = true;
    state->fir_plan = plan;
    *out_old = old_plan;

    // Publish the snapshot (the peak, the factor, the band table) and the cached peak: the FDL, the partial-block rings and the output ring are kept.
    state->buffers[back] = plan->snap;
    state->fir_peak_gain_db = plan->peak_db;
    state->front_index.store(back, std::memory_order_release);
    state->config_generation.fetch_add(1, std::memory_order_release);
    return 0;
}

int eq_warm_from_history(NativeEqState* state, const float* interleaved, int frames, int max_units) {
    if (!state || !state->fir_convolver) return 0;
    // The convolver block grid ends before the frames waiting in the EQ input ring (none at a fresh build).
    const int history = std::max(0, frames - state->fir_input_count);
    return convolver_warm_from_history(state->fir_convolver, interleaved, history, max_units);
}

int eq_get_fir_taps(const NativeEqState* state) {
    if (!state) return 0;
    return (int)compute_fir_tap_count(state->sample_rate_hz);
}

bool eq_is_flat(const NativeEqState* state) {
    const EqConfigSnapshot* cfg = &state->buffers[state->front_index.load(std::memory_order_acquire)];
    // Pre-synthesis predicate — mode-blind. The band-table flatness was
    // computed at configure time via is_band_table_flat() (gain-only, stored in
    // band_table_flat for the graphic FIR gate) and, for this status answer, widened
    // type-aware in bands_identity: an enabled
    // HIGH_PASS / LOW_PASS band is never identity, whatever its gain (matches
    // EqConfiguration.isFlat()).
    // Inspecting biquad coefficients post-compute would also return true for
    // an all-flat parametric config, but for graphic mode the synthesized
    // FIR is never numerically bit-flat (windowing + min-phase introduce
    // float noise), so the canonical test is on the band table itself.
    return cfg->bands_identity;
}
