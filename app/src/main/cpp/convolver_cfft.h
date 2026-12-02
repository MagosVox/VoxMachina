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

// The convolver's private compensated inverse real FFT, and the shared double-double twiddle table.
//
// WHY IT EXISTS
//   The overlap-save output of the convolver is the inverse transform of a sum of many products. resampler_fft::RealFft, the Furnace's transform,
//   carries about 1.85 u rms of error each way (linked unedited). Doing the inverse in a compensated arithmetic -- every datum an unevaluated
//   pair (hi, lo), every twiddle a double-double pair, every add a twoSum, every product fma-corrected -- brings the inverse to about 0.43 u rms at
//   the convolver's sizes (N = 1024 / 2048), at a cost of roughly 10x RealFft's per transform. It is convolver-PRIVATE: no
//   Furnace file is edited, and the forward transform stays the averaged RealFft pair.
//
// SHAPE
//   Radix-2 Stockham autosort on N/2 complex points (contiguous inner loops), then the real unpack pass in (k, N/2 - k) pairs. One template over the
//   lane type: double is the scalar twin, v2d (deep_simd.h) the two-lane face. Every operation is elementwise (+ - * and fma), so the two faces
//   compute the same bits under -ffp-contract=off (the convolver's EQUAL_DEPTH_SCALAR build selects the scalar twin).
//
// THE TWIDDLE TABLE IS SHARED
//   ddTwiddles(N) is THE octant scheme (an eighth of the angles evaluated directly by ddSinVers, the rest by exact symmetry). The convolver's
//   double-double IR transform (convolver.cpp, DdFft) and this transform both take their twiddles from it; there is no second octant routine.
//
// ARITHMETIC DISCIPLINE
//   + - * and std::fma only; no libm transcendental. All tables and scratch are allocated by the constructor (create time); inverseRange allocates nothing.
//   The file carries the same fast-math guards as dd_math.h and deep_simd.h: a re-associating compiler would erase the low words.
#pragma once

#if defined(__FAST_MATH__) || (defined(__FINITE_MATH_ONLY__) && __FINITE_MATH_ONLY__) || defined(__ARM_FP_FAST)
#error "convolver_cfft.h is an error-free-transformation kernel: build with -ffp-contract=off -fno-fast-math, never -ffast-math (or -ffinite-math-only); the guard macros do not detect -funsafe-math-optimizations alone, so the CMake option line (-fno-fast-math) is the fence for that flag"
#endif
#if defined(__clang__)
#pragma clang fp contract(off)
#endif

#include "dd_math.h"
#include "deep_simd.h"

#include <cmath>
#include <cstddef>
#include <cstring>
#include <utility>
#include <vector>

namespace voxmachina::convolver_cfft {

using voxmachina::deep_simd::v2d;
using voxmachina::deep_simd::vfma;
using voxmachina::dd_math::DD;

/** cos and sin of 2 pi k / N for k in [0, N/2], double-double. N is a multiple of 8 (the convolver's sizes are powers of two >= 1024). */
struct DdTwiddles {
    std::vector<DD> cos;
    std::vector<DD> sin;
};

/** The octant scheme: angles k = 0 .. N/8 by ddSinVers, k up to N/4 by the swap symmetry, k up to N/2 by the quarter-turn shift. */
inline DdTwiddles ddTwiddles(int N) {
    using namespace voxmachina::dd_math;
    const int h = N / 2, q = N / 4, e = N / 8;
    std::vector<DD> c(static_cast<size_t>(q) + 1), s(static_cast<size_t>(q) + 1);
    for (int k = 0; k <= e; ++k) {
        const DD ang = ddScale(ddMulD(kPi, static_cast<double>(k)), 2.0 / static_cast<double>(N));
        DD sv, vv;
        ddSinVers(ang, &sv, &vv);
        s[static_cast<size_t>(k)] = sv;
        c[static_cast<size_t>(k)] = ddSub(ddOf(1.0), vv);
    }
    for (int k = e + 1; k <= q; ++k) {
        c[static_cast<size_t>(k)] = s[static_cast<size_t>(q - k)];
        s[static_cast<size_t>(k)] = c[static_cast<size_t>(q - k)];
    }
    DdTwiddles t;
    t.cos.resize(static_cast<size_t>(h) + 1);
    t.sin.resize(static_cast<size_t>(h) + 1);
    for (int k = 0; k <= h; ++k) {
        const size_t kk = static_cast<size_t>(k);
        if (k <= q) { t.cos[kk] = c[kk]; t.sin[kk] = s[kk]; }
        else if (k < h) { t.cos[kk] = ddNeg(s[static_cast<size_t>(k - q)]); t.sin[kk] = c[static_cast<size_t>(k - q)]; }
        else { t.cos[kk] = ddOf(-1.0); t.sin[kk] = ddOf(0.0); }
    }
    return t;
}

namespace detail {

template <class T> inline T fmaT(T a, T b, T c);
template <> inline double fmaT<double>(double a, double b, double c) { return std::fma(a, b, c); }
template <> inline v2d fmaT<v2d>(v2d a, v2d b, v2d c) { return vfma(a, b, c); }
template <class T> inline T splat(double d) { if constexpr (sizeof(T) == 8) return d; else return T{d, d}; }
template <class T> inline T ld(const double* p) { T v; std::memcpy(&v, p, sizeof v); return v; }
template <class T> inline void st(double* p, T v) { std::memcpy(p, &v, sizeof v); }
inline double lane(double v, int) { return v; }
inline double lane(v2d v, int l) { return v[l]; }

/** An unevaluated pair: value = h + l, |l| <= ulp(h)/2. */
template <class T> struct Pair { T h, l; };

/** The exact product of two lane values as a sum p + e, by ONE fused multiply-add: p = a b rounded, e = fma(a, b, -p) = a b - p exactly.
 *  PRECONDITION: e is the exact error only if the product does not overflow (|a b| <= DBL_MAX) and does not underflow, i.e. |a b| is at least
 *  about 2^-969 (below that the error term falls under the smallest subnormal and is rounded). On violation p stays the correctly rounded
 *  product and e is merely close (or inf/NaN on overflow); nothing traps. At the convolver's magnitudes (audio-scale data against twiddle words
 *  of at most 1) a lost e is below 2^-1021 absolute, which no output can resolve; a data word near DBL_MAX is outside the audio range.
 *  NOTE: this differs from dd_math.h, whose twoProd is the Dekker split (no fma, so the kit is exact without a fused instruction). Here the fma is
 *  the point: it is spelled (std::fma / vfma, never contracted), identical on the scalar and vector faces, and costs one op instead of seventeen. */
template <class T> struct Prod { T p, e; };
template <class T> inline Prod<T> twoProdFma(T a, T b) {
    const T p = a * b;
    return {p, fmaT<T>(a, b, -p)};
}

template <class T> inline Pair<T> add(Pair<T> a, Pair<T> b) {   // twoSum on the high words, the low words and the error joined
    const T s = a.h + b.h, bb = s - a.h;
    return {s, ((a.h - (s - bb)) + (b.h - bb)) + (a.l + b.l)};
}
template <class T> inline Pair<T> sub(Pair<T> a, Pair<T> b) {
    const T s = a.h - b.h, bb = s - a.h;
    return {s, ((a.h - (s - bb)) + (-b.h - bb)) + (a.l - b.l)};
}
/** a * (wh + wl): the high product exactly, plus the two cross terms. */
template <class T> inline Pair<T> mulw(Pair<T> a, T wh, T wl) {
    const Prod<T> pr = twoProdFma<T>(a.h, wh);
    return {pr.p, pr.e + (a.h * wl + a.l * wh)};
}
template <class T> inline Pair<T> half(Pair<T> a) { return {a.h * splat<T>(0.5), a.l * splat<T>(0.5)}; }

}  // namespace detail

/**
 * Compensated inverse real FFT of size N (N/2 complex points). inverseRange(re, im, out, first, count) takes the half spectrum (bins 0 .. N/2, split
 * re/im, the RealFft layout) and writes out[i] = x[first + i] for i in [0, count), scaled by 1/N. T is double (scalar twin) or v2d (two-lane face).
 */
template <class T>
class CompensatedInverse {
    static constexpr int W = static_cast<int>(sizeof(T) / 8);

public:
    /** Builds its own twiddle table (tests, one-off use). The convolver builds ONE table per instance and passes it to the constructor below. */
    explicit CompensatedInverse(int N) : CompensatedInverse(N, ddTwiddles(N)) {}

    /** `tw` must be ddTwiddles(N) (the same N); it is read here and not kept. */
    CompensatedInverse(int N, const DdTwiddles& tw) : M_(N / 2) {
        const size_t span = static_cast<size_t>(M_) + 4;
        for (auto* v : {&ch_, &cl_, &sh_, &sl_}) v->assign(span, 0.0);
        for (int k = 0; k <= M_; ++k) {
            const size_t kk = static_cast<size_t>(k);
            ch_[kk] = tw.cos[kk].hi; cl_[kk] = tw.cos[kk].lo; sh_[kk] = tw.sin[kk].hi; sl_[kk] = tw.sin[kk].lo;
        }
        for (auto* v : {&ah_, &al_, &bh_, &bl_, &xh_, &xl_, &yh_, &yl_}) v->assign(static_cast<size_t>(M_) + 2, 0.0);
        for (int c = 0; c < 2; ++c) { ebuf_[c].assign(span, 0.0); pbuf_[c].assign(span, 0.0); E_[c] = ebuf_[c].data(); Pm_[c] = pbuf_[c].data(); }
        // the s == 1 pass twiddles, contiguous in p: W_M^p = T[2p] (only the two-lane face reads them)
        for (int p = 0; p < M_ / 2; ++p) {
            const size_t t2 = static_cast<size_t>(2 * p);
            f_[0].push_back(ch_[t2]); f_[1].push_back(cl_[t2]); f_[2].push_back(-sh_[t2]); f_[3].push_back(-sl_[t2]);
        }
        // pad so a two-lane load at the last p stays inside the vector
        for (auto& v : f_) v.resize(v.size() + 2, 0.0);
    }

    CompensatedInverse(const CompensatedInverse&) = delete;
    CompensatedInverse& operator=(const CompensatedInverse&) = delete;

    /** The transform of the half spectrum (re, im), the samples first .. first + count - 1 of the 1/N-scaled result. Allocates nothing. */
    void inverseRange(const double* re, const double* im, double* out, int first, int count) {
        using namespace detail;
        for (int k = 0; k < M_ + W; ++k) {
            const int r = M_ - k;
            E_[0][k] = k < M_ ? re[k] : 0.0;
            E_[1][k] = (k == 0 || k >= M_) ? 0.0 : im[k];
            Pm_[0][k] = (r >= 0) ? re[r] : 0.0;
            Pm_[1][k] = (r <= 0 || r >= M_) ? 0.0 : -im[r];
            if (k == 0) Pm_[1][k] = 0.0;
        }
        for (int k = 0; k < M_; k += W) {
            const Pair<T> xr = {ld<T>(E_[0] + k), splat<T>(0.0)}, xi = {ld<T>(E_[1] + k), splat<T>(0.0)};
            const Pair<T> yr = {ld<T>(Pm_[0] + k), splat<T>(0.0)}, yi = {ld<T>(Pm_[1] + k), splat<T>(0.0)};
            const Pair<T> er = add(xr, yr), ei = add(xi, yi), dr = sub(xr, yr), di = sub(xi, yi);
            const T ch = ld<T>(ch_.data() + k), cl = ld<T>(cl_.data() + k), sh = ld<T>(sh_.data() + k), sl = ld<T>(sl_.data() + k);
            const Pair<T> orr = sub(mulw(dr, ch, cl), mulw(di, sh, sl)), oi = add(mulw(dr, sh, sl), mulw(di, ch, cl));
            const Pair<T> zr = sub(half(er), half(oi)), zi = add(half(ei), half(orr));
            st<T>(bh_.data() + k, zr.h); st<T>(bl_.data() + k, zr.l); st<T>(ah_.data() + k, zi.h); st<T>(al_.data() + k, zi.l);
        }
        complexFft();
        const double sc = 1.0 / M_;
        for (int i = 0; i < count; ++i) {
            const int n = first + i, m = n >> 1;
            out[i] = (n & 1) ? (R_[0][m] + R_[1][m]) * sc : (R_[2][m] + R_[3][m]) * sc;
        }
    }

private:
    void pass(double* const* x, double* const* y, int n, int s) {
        using namespace detail;
        const int hf = n / 2;
        if (s >= W) {
            for (int p = 0; p < hf; ++p) {
                const size_t ti = static_cast<size_t>(2 * p * s);
                const T wh = splat<T>(ch_[ti]), wl = splat<T>(cl_[ti]), vh = splat<T>(-sh_[ti]), vl = splat<T>(-sl_[ti]);
                for (int q = 0; q < s; q += W) {
                    const int i0 = q + s * p, i1 = q + s * (p + hf), o0 = q + s * (2 * p), o1 = o0 + s;
                    const Pair<T> ar = {ld<T>(x[0] + i0), ld<T>(x[1] + i0)}, ai = {ld<T>(x[2] + i0), ld<T>(x[3] + i0)};
                    const Pair<T> br = {ld<T>(x[0] + i1), ld<T>(x[1] + i1)}, bi = {ld<T>(x[2] + i1), ld<T>(x[3] + i1)};
                    const Pair<T> sr = add(ar, br), si = add(ai, bi), dr = sub(ar, br), di = sub(ai, bi);
                    st<T>(y[0] + o0, sr.h); st<T>(y[1] + o0, sr.l); st<T>(y[2] + o0, si.h); st<T>(y[3] + o0, si.l);
                    const Pair<T> tr = sub(mulw(dr, wh, wl), mulw(di, vh, vl)), ti2 = add(mulw(dr, vh, vl), mulw(di, wh, wl));
                    st<T>(y[0] + o1, tr.h); st<T>(y[1] + o1, tr.l); st<T>(y[2] + o1, ti2.h); st<T>(y[3] + o1, ti2.l);
                }
            }
        } else {   // s == 1 on the two-lane face: lanes run along p
            for (int p = 0; p < hf; p += W) {
                const Pair<T> ar = {ld<T>(x[0] + p), ld<T>(x[1] + p)}, ai = {ld<T>(x[2] + p), ld<T>(x[3] + p)};
                const Pair<T> br = {ld<T>(x[0] + p + hf), ld<T>(x[1] + p + hf)}, bi = {ld<T>(x[2] + p + hf), ld<T>(x[3] + p + hf)};
                const T wh = ld<T>(f_[0].data() + p), wl = ld<T>(f_[1].data() + p), vh = ld<T>(f_[2].data() + p), vl = ld<T>(f_[3].data() + p);
                const Pair<T> sr = add(ar, br), si = add(ai, bi), dr = sub(ar, br), di = sub(ai, bi);
                const Pair<T> tr = sub(mulw(dr, wh, wl), mulw(di, vh, vl)), ti2 = add(mulw(dr, vh, vl), mulw(di, wh, wl));
                for (int l = 0; l < W; ++l) {
                    const int o = 2 * (p + l);
                    y[0][o] = lane(sr.h, l); y[1][o] = lane(sr.l, l); y[2][o] = lane(si.h, l); y[3][o] = lane(si.l, l);
                    y[0][o + 1] = lane(tr.h, l); y[1][o + 1] = lane(tr.l, l); y[2][o + 1] = lane(ti2.h, l); y[3][o + 1] = lane(ti2.l, l);
                }
            }
        }
    }

    /** The N/2-point complex transform of (a + i b) held as pairs; the result lands in R_ (which buffer depends on the pass count). */
    void complexFft() {
        double* x[4] = {ah_.data(), al_.data(), bh_.data(), bl_.data()};
        double* y[4] = {xh_.data(), xl_.data(), yh_.data(), yl_.data()};
        for (int n = M_, s = 1; n >= 2; n >>= 1, s <<= 1) {
            pass(x, y, n, s);
            for (int i = 0; i < 4; ++i) std::swap(x[i], y[i]);
        }
        for (int i = 0; i < 4; ++i) R_[i] = x[i];
    }

    int M_;
    std::vector<double> ch_, cl_, sh_, sl_;                 // cos / sin (2 pi k / N), k in [0, N/2], (hi, lo)
    std::vector<double> ah_, al_, bh_, bl_, xh_, xl_, yh_, yl_;   // the ping-pong pair buffers
    std::vector<double> f_[4];
    std::vector<double> ebuf_[2], pbuf_[2];
    double* E_[2] = {nullptr, nullptr};                     // [0] re, [1] im of the spectrum
    double* Pm_[2] = {nullptr, nullptr};                    // the same, reversed (bin N/2 - k)
    double* R_[4] = {nullptr, nullptr, nullptr, nullptr};
};

}  // namespace voxmachina::convolver_cfft
