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

// THE DETERMINISTIC READER of the strict gate: the C++ twin of tools/resampler_bench/strict_reader.py, agreeing with it BIT FOR BIT on the
// stimulus, the window, the transform and the spectrum, so the frozen IDEAL / yardstick readings (Python) and the live Engine readings (this file) come from ONE reader.
//
// WHY ITS OWN ARITHMETIC. IDEAL is a generated tone read at -250 .. -340 dBFS: the Kaiser window's own sidelobe leakage plus the roundoff of the sine, the window and the FFT.
// A libm sin, a library Bessel function or FFT differs from numpy's in the last bit, and at that level a last-bit difference moves a reading by 1e-3 dB. So nothing here calls
// libm's transcendentals or a library transform: only IEEE-754 binary64 + - * / and sqrt, in a fixed order, with contraction OFF (so an fmadd on arm64 cannot change a bit;
// the host and the device read the same IDEAL). The constants are the generated header's (strict_emit.py), derived from strict_reader.py.
// WHAT IS NOT BIT-EXACT, stated: the final log10 of each reading is libm's (std::log10) and numpy's differs from it in the last bit, and the sums over bins are sequential here and
// pairwise in numpy. Both are ~1e-16 relative, i.e. ~1e-15 dB on a reading; the observed maximum disagreement on the ideal stimulus is 2.274e-13 dB (the gtest prints it).
// The dither mix and the 24-bit quantiser the readings consume live in the gtest, inside their own contraction-off region (resampler_tests.cpp).
//
// The last section adds the own-phase reader and the window / verdict (see strict_reader.py for every derivation).
//
// Everything is `inline` in namespace voxmachina::resampler_strict_reader; the translation unit includes this after test/resampler_strict.generated.h.
#pragma once

#include <algorithm>
#include <cmath>
#include <cstddef>
#include <cstdint>
#include <limits>
#include <map>
#include <numeric>
#include <utility>
#include <vector>

#if defined(__clang__)
#pragma clang fp contract(off)
#endif

namespace voxmachina::resampler_strict_reader {
namespace rst = voxmachina::resampler_strict;

inline constexpr double kTwoPi = 2.0 * 3.141592653589793238462643383279502884;

/** sin and cos of theta >= 0 (< 1e3): Cody-Waite reduction by pi/2 in double-double, then Taylor polynomials (strict_reader.det_sincos). */
inline void SinCos(double theta, double* sOut, double* cOut) {
    const double n = std::floor(theta * rst::kInvPio2 + 0.5);
    const double r1 = theta - n * rst::kPio2_1;
    const double t = n * rst::kPio2_2;
    const double s = r1 - t;
    const double bb = s - r1;
    const double err = (r1 - (s - bb)) + (-t - bb);
    const double lo = err - n * rst::kPio2_3;
    const double x = s + lo;
    const double y = lo - (x - s);
    const double z = x * x;
    double ps = rst::kSinCoef[rst::kSinTerms - 1];
    for (int i = rst::kSinTerms - 2; i >= 0; --i) ps = rst::kSinCoef[i] + z * ps;
    const double sk = x + ((x * z) * ps + y * (1.0 - 0.5 * z));
    double pc = rst::kCosCoef[rst::kCosTerms - 1];
    for (int i = rst::kCosTerms - 2; i >= 0; --i) pc = rst::kCosCoef[i] + z * pc;
    const double ck = (1.0 - 0.5 * z) + ((z * z) * pc - x * y);
    switch (static_cast<int64_t>(n) & 3) {
        case 0: *sOut = sk; *cOut = ck; break;
        case 1: *sOut = ck; *cOut = -sk; break;
        case 2: *sOut = -sk; *cOut = -ck; break;
        default: *sOut = -ck; *cOut = sk; break;
    }
}

/** sin(theta) alone: SinCos's sine, computing only the kernel its quadrant selects (the value is bit for bit SinCos's *sOut: the same expressions, the other kernel is simply not evaluated). */
inline double SinOnly(double theta) {
    const double n = std::floor(theta * rst::kInvPio2 + 0.5);
    const double r1 = theta - n * rst::kPio2_1;
    const double t = n * rst::kPio2_2;
    const double s = r1 - t;
    const double bb = s - r1;
    const double err = (r1 - (s - bb)) + (-t - bb);
    const double lo = err - n * rst::kPio2_3;
    const double x = s + lo;
    const double y = lo - (x - s);
    const double z = x * x;
    const int64_t q = static_cast<int64_t>(n) & 3;
    if ((q & 1) == 0) {
        double ps = rst::kSinCoef[rst::kSinTerms - 1];
        for (int i = rst::kSinTerms - 2; i >= 0; --i) ps = rst::kSinCoef[i] + z * ps;
        const double sk = x + ((x * z) * ps + y * (1.0 - 0.5 * z));
        return q == 0 ? sk : -sk;
    }
    double pc = rst::kCosCoef[rst::kCosTerms - 1];
    for (int i = rst::kCosTerms - 2; i >= 0; --i) pc = rst::kCosCoef[i] + z * pc;
    const double ck = (1.0 - 0.5 * z) + ((z * z) * pc - x * y);
    return q == 1 ? ck : -ck;
}

/** strict_reader.det_sine: chain.sine's exactly reduced phase, theta = 2 pi ph + phaseRad, value = amp * sin(theta) by SinCos's sine. The integer phase (i F) mod M advances by F mod M with one conditional
 *  subtract (equal to (i F) mod M for every i), and the tone is periodic with period M / gcd(F mod M, M) samples, so only one period is evaluated and the rest copied (the same doubles). */
inline std::vector<double> Sine(double f, double amp, size_t n, double rate, double phaseRad) {
    const int64_t F = std::llround(f * 1000.0);
    const int64_t M = 1000 * std::llround(rate);
    const int64_t Fm = F % M;
    const int64_t period = M / std::gcd(Fm, M);
    const size_t lim = static_cast<uint64_t>(period) < n ? static_cast<size_t>(period) : n;
    std::vector<double> x(n);
    int64_t r = 0;
    for (size_t i = 0; i < lim; ++i) {
        const double ph = static_cast<double>(r) / static_cast<double>(M);
        x[i] = amp * SinOnly(kTwoPi * ph + phaseRad);
        r += Fm;
        if (r >= M) r -= M;
    }
    for (size_t i = lim; i < n; ++i) x[i] = x[i - lim];
    return x;
}

inline double I0Series(double x) {
    const double q = x * x / 4.0;
    double term = 1.0, total = 1.0;
    for (int k = 1; k <= rst::kI0Terms; ++k) {
        term = term * (q / static_cast<double>(k * k));
        total = total + term;
    }
    return total;
}

struct Window {
    std::vector<double> w;
    double s2 = 0.0;
};

inline const Window& KaiserWindow(size_t n) {
    static std::map<size_t, Window> cache;
    auto it = cache.find(n);
    if (it != cache.end()) return it->second;
    Window win;
    win.w.resize(n);
    const double half = (static_cast<double>(n) - 1.0) / 2.0;
    const double d = I0Series(rst::kKaiserBeta);
    double s2 = 0.0;
    for (size_t i = 0; i < n; ++i) {
        const double r = (static_cast<double>(i) - half) / half;
        win.w[i] = I0Series(rst::kKaiserBeta * std::sqrt(std::max(0.0, 1.0 - r * r))) / d;
        s2 = s2 + win.w[i] * win.w[i];
    }
    win.s2 = s2;
    return cache.emplace(n, std::move(win)).first->second;
}

struct FftPlan {
    std::vector<uint32_t> rev;
    std::vector<double> twc, tws;   // the stage twiddles, contiguous: the stage of half-length h reads twc[h + k], tws[h + k] = cos and -sin of 2 pi (k n / (2 h)) / n, k < h
};

/** The contiguous stage twiddles of an n-point transform from the half table wc, ws (j < n / 2): twc[h + k] = wc[k n / (2 h)] (the same doubles, laid out for unit-stride reads). */
inline void StageTwiddles(size_t n, const std::vector<double>& wc, const std::vector<double>& ws, std::vector<double>* twc, std::vector<double>* tws) {
    twc->assign(n, 0.0);
    tws->assign(n, 0.0);
    for (size_t h = 1; h < n; h <<= 1) {
        const size_t step = n / (2 * h);
        for (size_t k = 0; k < h; ++k) { (*twc)[h + k] = wc[k * step]; (*tws)[h + k] = ws[k * step]; }
    }
}

/** One radix-2 decimation-in-time stage of half-length h over the elements [lo, hi) (hi - lo a multiple of 2 h) of the bit-reversed split arrays a (real) and b (imaginary). The butterfly is the plain
 *  (xr wr - xi wi, xr wi + xi wr) complex product and sum, contraction off: unit-stride loads, so the compiler vectorises it; every output is the same IEEE-754 result as the textbook loop. */
inline void FftStage(double* __restrict a, double* __restrict b, const double* __restrict twc, const double* __restrict tws, size_t lo, size_t hi, size_t h) {
    const double* __restrict wr = twc + h;
    const double* __restrict wi = tws + h;
    for (size_t i = lo; i < hi; i += 2 * h) {
        double* __restrict ar = a + i;
        double* __restrict br = b + i;
        double* __restrict ahr = a + i + h;
        double* __restrict bhr = b + i + h;
        for (size_t k = 0; k < h; ++k) {
            const double xr = ahr[k], xi = bhr[k];
            const double vr = xr * wr[k] - xi * wi[k];
            const double vi = xr * wi[k] + xi * wr[k];
            const double ur = ar[k], ui = br[k];
            ar[k] = ur + vr;
            br[k] = ui + vi;
            ahr[k] = ur - vr;
            bhr[k] = ui - vi;
        }
    }
}

/** Two consecutive stages (half-lengths h and 2 h) fused over [lo, hi) (hi - lo a multiple of 4 h): each group of four elements (k, k + h, k + 2 h, k + 3 h) takes the two stages' four butterflies in their dependency
 *  order, so the data crosses the memory system once for two stages. The four butterflies are exactly the ones the stage-by-stage loops make (stage h: (0,1) and (2,3) at twiddle h + k; stage 2 h: (0,2) at 2 h + k and (1,3)
 *  at 3 h + k). */
inline void FftStage2(double* __restrict a, double* __restrict b, const double* __restrict twc, const double* __restrict tws, size_t lo, size_t hi, size_t h) {
    const double* __restrict w1r = twc + h;
    const double* __restrict w1i = tws + h;
    const double* __restrict w2r = twc + 2 * h;
    const double* __restrict w2i = tws + 2 * h;
    const double* __restrict w3r = twc + 3 * h;
    const double* __restrict w3i = tws + 3 * h;
    for (size_t j = lo; j < hi; j += 4 * h) {
        double* __restrict a0 = a + j;
        double* __restrict a1 = a + j + h;
        double* __restrict a2 = a + j + 2 * h;
        double* __restrict a3 = a + j + 3 * h;
        double* __restrict b0 = b + j;
        double* __restrict b1 = b + j + h;
        double* __restrict b2 = b + j + 2 * h;
        double* __restrict b3 = b + j + 3 * h;
        for (size_t k = 0; k < h; ++k) {
            double x0r = a0[k], x0i = b0[k], x1r = a1[k], x1i = b1[k], x2r = a2[k], x2i = b2[k], x3r = a3[k], x3i = b3[k];
            {   // stage h: (0, 1) and (2, 3) at twiddle h + k
                const double vr = x1r * w1r[k] - x1i * w1i[k], vi = x1r * w1i[k] + x1i * w1r[k];
                const double ur = x0r, ui = x0i;
                x0r = ur + vr; x0i = ui + vi; x1r = ur - vr; x1i = ui - vi;
            }
            {
                const double vr = x3r * w1r[k] - x3i * w1i[k], vi = x3r * w1i[k] + x3i * w1r[k];
                const double ur = x2r, ui = x2i;
                x2r = ur + vr; x2i = ui + vi; x3r = ur - vr; x3i = ui - vi;
            }
            {   // stage 2 h: (0, 2) at twiddle 2 h + k, (1, 3) at twiddle 2 h + h + k
                const double vr = x2r * w2r[k] - x2i * w2i[k], vi = x2r * w2i[k] + x2i * w2r[k];
                const double ur = x0r, ui = x0i;
                a0[k] = ur + vr; b0[k] = ui + vi; a2[k] = ur - vr; b2[k] = ui - vi;
            }
            {
                const double vr = x3r * w3r[k] - x3i * w3i[k], vi = x3r * w3i[k] + x3i * w3r[k];
                const double ur = x1r, ui = x1i;
                a1[k] = ur + vr; b1[k] = ui + vi; a3[k] = ur - vr; b3[k] = ui - vi;
            }
        }
    }
}

/** All the stages of an n-point transform on bit-reversed split arrays, two stages per pass: the first stages block by block (2^12 points, cache-resident), the rest across the array. Each butterfly's operands and result
 *  are those of the textbook stage-by-stage order (only the visiting order of independent butterflies changes). */
inline void FftStages(double* a, double* b, size_t n, const double* twc, const double* tws) {
    const size_t blockN = std::min<size_t>(n, size_t{1} << 12);
    for (size_t b0 = 0; b0 < n; b0 += blockN) {
        size_t h = 1;
        for (; 4 * h <= blockN; h <<= 2) FftStage2(a, b, twc, tws, b0, b0 + blockN, h);
        if (2 * h <= blockN) FftStage(a, b, twc, tws, b0, b0 + blockN, h);
    }
    size_t h = blockN;
    for (; 4 * h <= n; h <<= 2) FftStage2(a, b, twc, tws, 0, n, h);
    if (2 * h <= n) FftStage(a, b, twc, tws, 0, n, h);
}

inline const FftPlan& PlanFor(size_t n) {
    static std::map<size_t, FftPlan> cache;
    auto it = cache.find(n);
    if (it != cache.end()) return it->second;
    FftPlan p;
    int bits = 0;
    while ((size_t{1} << bits) < n) ++bits;
    p.rev.resize(n);
    for (size_t i = 0; i < n; ++i) {
        uint32_t r = 0;
        for (int b = 0; b < bits; ++b) r |= static_cast<uint32_t>((i >> b) & 1U) << (bits - 1 - b);
        p.rev[i] = r;
    }
    std::vector<double> wc(n / 2), ws(n / 2);
    for (size_t j = 0; j < n / 2; ++j) {
        double s = 0.0, c = 0.0;
        SinCos(kTwoPi * (static_cast<double>(j) / static_cast<double>(n)), &s, &c);
        wc[j] = c;
        ws[j] = -s;
    }
    StageTwiddles(n, wc, ws, &p.twc, &p.tws);
    return cache.emplace(n, std::move(p)).first->second;
}

/** Complex radix-2 decimation in time (strict_reader.fft_det): input in (re, im), result in (re, im). n a power of two. */
inline void Fft(std::vector<double>* re, std::vector<double>* im) {
    const size_t n = re->size();
    const FftPlan& plan = PlanFor(n);
    std::vector<double> a(n), b(n);
    for (size_t i = 0; i < n; ++i) { a[i] = (*re)[plan.rev[i]]; b[i] = (*im)[plan.rev[i]]; }
    FftStages(a.data(), b.data(), n, plan.twc.data(), plan.tws.data());
    *re = std::move(a);
    *im = std::move(b);
}

/** The tables of the REAL-input transform of n points (n a power of two, n >= 4): the m = n/2 point complex plan (bit reversal and stage twiddles, from the n-point twiddle table W_n^j = (wc[j], ws[j]), j < n/2:
 *  W_m^j = W_n^(2 j)) and the split twiddles wr[k], wi[k] = W_n^k, k < m, with W_n^m = (-1, 0) exactly. */
struct RealTables {
    std::vector<uint32_t> rev;
    std::vector<double> twc, tws;
    std::vector<double> wr, wi;
};

inline RealTables MakeRealTables(size_t n, const std::vector<double>& wc, const std::vector<double>& ws) {
    RealTables t;
    const size_t m = n / 2;
    int bits = 0;
    while ((size_t{1} << bits) < m) ++bits;
    t.rev.resize(m);
    for (size_t i = 0; i < m; ++i) {
        uint32_t r = 0;
        for (int b = 0; b < bits; ++b) r |= static_cast<uint32_t>((i >> b) & 1U) << (bits - 1 - b);
        t.rev[i] = r;
    }
    std::vector<double> wcm(m / 2), wsm(m / 2);
    for (size_t j = 0; j < m / 2; ++j) { wcm[j] = wc[2 * j]; wsm[j] = ws[2 * j]; }
    StageTwiddles(m, wcm, wsm, &t.twc, &t.tws);
    t.wr.assign(wc.begin(), wc.begin() + static_cast<long>(m));
    t.wi.assign(ws.begin(), ws.begin() + static_cast<long>(m));
    t.wr.push_back(-1.0);
    t.wi.push_back(0.0);
    return t;
}

/** The transform of the real sequence x of n points, from its half-length complex transform: z[j] = x[2 j] + i x[2 j + 1] is given BIT-REVERSED in (zr, zi) (m = n/2 points; destroyed). Calls f(k, Xr, Xi) for the bins k = 0 .. m of
 *  X[k] = E[k] + W_n^k O[k], E = (Z[k] + conj Z[m-k]) / 2, O = (Z[k] - conj Z[m-k]) / (2 i); the operation order is fixed (strict_reader.real_bins is its numpy twin). */
template <class F>
inline void RealFftBins(double* zr, double* zi, size_t n, const RealTables& t, F&& f) {
    const size_t m = n / 2;
    FftStages(zr, zi, m, t.twc.data(), t.tws.data());
    for (size_t k = 0; k <= m; ++k) {
        const size_t k2 = (m - k) % m;
        const double a = zr[k % m], b = zi[k % m], c = zr[k2], d = zi[k2];
        const double xer = 0.5 * (a + c), xei = 0.5 * (b - d);
        const double xor_ = 0.5 * (b + d), xoi = 0.5 * (c - a);
        const double tr = t.wr[k] * xor_ - t.wi[k] * xoi;
        const double ti = t.wr[k] * xoi + t.wi[k] * xor_;
        f(k, xer + tr, xei + ti);
    }
}

inline const RealTables& RealTablesFor(size_t n) {
    static std::map<size_t, RealTables> cache;
    auto it = cache.find(n);
    if (it != cache.end()) return it->second;
    std::vector<double> wc(n / 2), ws(n / 2);
    for (size_t j = 0; j < n / 2; ++j) {
        double s = 0.0, c = 0.0;
        SinCos(kTwoPi * (static_cast<double>(j) / static_cast<double>(n)), &s, &c);
        wc[j] = c;
        ws[j] = -s;
    }
    return cache.emplace(n, MakeRealTables(n, wc, ws)).first->second;
}

/** strict_reader.spectrum_det: power per bin 0 .. n/2 of the Kaiser-windowed segment seg[0, n), by the real-input transform (an n/2-point complex FFT and a split). */
inline std::vector<double> Spectrum(const double* seg, size_t n) {
    const Window& win = KaiserWindow(n);
    const RealTables& t = RealTablesFor(n);
    const size_t m = n / 2;
    std::vector<double> zr(m), zi(m);
    for (size_t i = 0; i < m; ++i) { const size_t j = 2 * static_cast<size_t>(t.rev[i]); zr[i] = win.w[j] * seg[j]; zi[i] = win.w[j + 1] * seg[j + 1]; }
    std::vector<double> p(m + 1);
    const double scale = static_cast<double>(n) * win.s2;
    RealFftBins(zr.data(), zi.data(), n, t, [&](size_t k, double xr, double xi) { p[k] = 2.0 * (xr * xr + xi * xi) / scale; });
    p[0] *= 0.5;
    return p;
}

struct ThdnReading {
    double thdnDbc = 0.0, noiseDbfs = 0.0;
};

/** paired.thdn_of: THD+N (dBc) and noise (dBFS) of tone f0 over 20 Hz .. fHi, exclusion +-kExclusionBins around the tone (and its harmonics 2..10 for the noise). */
inline ThdnReading ThdnOf(const std::vector<double>& p, double rate, size_t n, double f0, double fHi) {
    const double bw = rate / static_cast<double>(n);
    const long exc = rst::kExclusionBins;
    const size_t a = static_cast<size_t>(std::ceil(20.0 / bw));
    const size_t b = std::min(static_cast<size_t>(fHi / bw), p.size() - 1);
    std::vector<char> excl(p.size(), 0), ex2;
    auto mark = [&](std::vector<char>& v, double f) {
        const long k = std::lround(f / bw);
        for (long i = std::max(k - exc, 0L); i <= std::min(k + exc, static_cast<long>(v.size()) - 1); ++i) v[static_cast<size_t>(i)] = 1;
    };
    mark(excl, f0);
    ex2 = excl;
    for (int h = 2; h <= 10; ++h) {
        const double fh = h * f0;
        if (fh >= rate / 2.0 - 100.0) break;
        mark(ex2, fh);
    }
    double tone = 0.0, thdn = 0.0, noise = 0.0;
    for (size_t i = 0; i < p.size(); ++i) if (excl[i]) tone += p[i];
    for (size_t i = a; i <= b; ++i) {
        if (!excl[i]) thdn += p[i];
        if (!ex2[i]) noise += p[i];
    }
    ThdnReading r;
    r.thdnDbc = 10.0 * std::log10(std::max(thdn, 1e-300) / tone);
    r.noiseDbfs = 10.0 * std::log10(std::max(noise, 1e-300) / 0.5);
    return r;
}

/** paired.thdn_band_bins: B, the number of bins ThdnOf sums into its THD+N numerator (the band 20 Hz .. fHi less the tone's +-kExclusionBins), for a spectrum of n/2 + 1 bins. beta = 2 B / n is the fraction of
 *  Nyquist the reading spans (THDN24's tie band reads it: Thdn24Band in resampler_tests.cpp). TEST-side header: not in the Engine's FNV set. */
inline size_t ThdnBandBins(double rate, size_t n, double f0, double fHi) {
    if (!(fHi > 0.0) || n < 2) return 0;
    const size_t size = n / 2 + 1;
    const double bw = rate / static_cast<double>(n);
    const long exc = rst::kExclusionBins;
    const long a = static_cast<long>(std::ceil(20.0 / bw));
    const long b = static_cast<long>(std::min(static_cast<size_t>(fHi / bw), size - 1));
    if (b < a) return 0;
    const long k = std::lround(f0 / bw);
    const long lo = std::max(k - exc, 0L), hi = std::min(k + exc, static_cast<long>(size) - 1);
    const long overlap = std::max(0L, std::min(b, hi) - std::max(a, lo) + 1);
    return static_cast<size_t>((b - a + 1) - overlap);
}

/** paired.thdn24_beta: beta = 2 B / n; NaN for an empty numerator (the band is then NaN and the cell fails closed). */
inline double ThdnBandFraction(double rate, size_t n, double f0, double fHi) {
    const size_t bins = ThdnBandBins(rate, n, f0, fHi);
    return bins == 0 ? std::numeric_limits<double>::quiet_NaN() : 2.0 * static_cast<double>(bins) / static_cast<double>(n);
}

/** paired.line_of: the strongest 3-bin line outside +-kExclusionBins of the folded tone and above 20 Hz, in dBc re the tone. */
inline double LineOf(const std::vector<double>& p, double rate, size_t n, double f) {
    const double bw = rate / static_cast<double>(n);
    const long exc = rst::kExclusionBins;
    const double fo = std::fabs(f - rate * std::round(f / rate));
    const long k = std::lround(fo / bw);
    const long lo = std::max(k - exc, 0L), hi = std::min(k + exc, static_cast<long>(p.size()) - 1);
    double tone = 0.0;
    for (long i = lo; i <= hi; ++i) tone += p[static_cast<size_t>(i)];
    std::vector<double> q = p;
    for (long i = lo; i <= hi; ++i) q[static_cast<size_t>(i)] = 0.0;
    const size_t dc = static_cast<size_t>(std::ceil(20.0 / bw));
    for (size_t i = 0; i < std::min(dc, q.size()); ++i) q[i] = 0.0;
    double best = 0.0;
    for (size_t i = 0; i + 2 < q.size(); ++i) {
        const double v = q[i] + q[i + 1] + q[i + 2];
        if (v > best) best = v;
    }
    return 10.0 * std::log10(std::max(best, 1e-300) / std::max(tone, 1e-300));
}

// ================================================================================================================================================================================
// OWN-PHASE READER -- every contestant's IDEAL is generated at its OWN tone amplitude and phase, and the PH reader's window and its declared arithmetic floor. The C++ twin of the section
// of tools/resampler_bench/strict_reader.py that covers the same ground, where every derivation lives (FIT_TOL_REL, PHASE_SPREAD_TOL, IR_OUT_MIN, IR_TAIL_THETA, PH_TIE_DEG); the constants are the generated
// header's (kFitTolRel, kPhaseSpreadTol, kIrOutMin, kIrTailTheta, kPhTieDeg). The alphabet is + - * / sqrt and SinCos; every sum is sequential; contraction is off. No atan2 in a judged quantity.
// ================================================================================================================================================================================

/** strict_reader.det_basis: sin and cos of theta_i = 2 pi ph_i + phaseRad for the samples start .. start + n - 1 of the tone f at `rate` (the exactly reduced phase of Sine, both functions). */
inline void Basis(double f, int64_t start, size_t n, double rate, double phaseRad, std::vector<double>* sn, std::vector<double>* cs) {
    const int64_t F = std::llround(f * 1000.0);
    const int64_t M = 1000 * std::llround(rate);
    const int64_t Fm = F % M;
    const int64_t period = M / std::gcd(Fm, M);
    const size_t lim = static_cast<uint64_t>(period) < n ? static_cast<size_t>(period) : n;
    sn->resize(n);
    cs->resize(n);
    int64_t r = (start * F) % M;   // the integer phase at sample `start`, then advanced by F mod M with one conditional subtract
    for (size_t j = 0; j < lim; ++j) {
        const double ph = static_cast<double>(r) / static_cast<double>(M);
        SinCos(kTwoPi * ph + phaseRad, &(*sn)[j], &(*cs)[j]);
        r += Fm;
        if (r >= M) r -= M;
    }
    for (size_t j = lim; j < n; ++j) { (*sn)[j] = (*sn)[j - lim]; (*cs)[j] = (*cs)[j - lim]; }   // periodic in the sample index
}

/** strict_reader.sine_ab: the own-phase IDEAL tone  a sin(theta) + b cos(theta). With b == 0 and a == A it is bit-identical to Sine(f, A, ...). */
inline std::vector<double> SineAB(double f, double a, double b, int64_t start, size_t n, double rate, double phaseRad) {
    std::vector<double> sn, cs;
    Basis(f, start, n, rate, phaseRad, &sn, &cs);
    std::vector<double> x(n);
    for (size_t j = 0; j < n; ++j) x[j] = a * sn[j] + b * cs[j];
    return x;
}

/** strict_reader.fit_quad: the least-squares (a, b) of y ~ a s + b c over n samples (the 2x2 normal equations, sequential sums). */
inline void FitQuad(const double* y, const double* sn, const double* cs, size_t n, double* aOut, double* bOut) {
    double sss = 0.0, scc = 0.0, ssc = 0.0, sy = 0.0, cy = 0.0;
    for (size_t i = 0; i < n; ++i) sss = sss + sn[i] * sn[i];
    for (size_t i = 0; i < n; ++i) scc = scc + cs[i] * cs[i];
    for (size_t i = 0; i < n; ++i) ssc = ssc + sn[i] * cs[i];
    for (size_t i = 0; i < n; ++i) sy = sy + y[i] * sn[i];
    for (size_t i = 0; i < n; ++i) cy = cy + y[i] * cs[i];
    const double d = sss * scc - ssc * ssc;
    *aOut = (sy * scc - cy * ssc) / d;
    *bOut = (cy * sss - sy * ssc) / d;
}

struct ToneGainValue {
    double re = 0.0, im = 0.0;
};

/** strict_reader.tone_gain: a contestant's OWN complex gain at the tone f from its impulse response h (output rate R; output / the impulse height) of an impulse at input frame pImp (rate S):
 *  (S / R) e^{+j 2 pi f pImp / S} sum_m h[m] e^{-j 2 pi f m / R}. Every phase exactly reduced; the sums sequential. */
inline ToneGainValue ToneGain(const std::vector<double>& h, int S, int R, double f, int64_t pImp) {
    const int64_t F = std::llround(f * 1000.0);
    const int64_t MR = 1000 * static_cast<int64_t>(R);
    const int64_t MS = 1000 * static_cast<int64_t>(S);
    double sc = 0.0, ss = 0.0;
    for (size_t m = 0; m < h.size(); ++m) {
        const double ph = static_cast<double>((static_cast<int64_t>(m) * F) % MR) / static_cast<double>(MR);
        double s = 0.0, c = 0.0;
        SinCos(kTwoPi * ph, &s, &c);
        sc = sc + h[m] * c;
        ss = ss + h[m] * s;
    }
    const double re = sc, im = -ss;
    const double ph0 = static_cast<double>((pImp * F) % MS) / static_cast<double>(MS);
    double s0 = 0.0, c0 = 0.0;
    SinCos(kTwoPi * ph0, &s0, &c0);
    const double k = static_cast<double>(S) / static_cast<double>(R);
    ToneGainValue g;
    g.re = k * (c0 * re - s0 * im);
    g.im = k * (c0 * im + s0 * re);
    return g;
}

/** strict_reader.mean_gain: the offset-mean of complex gains (sequential adds, one division). */
inline ToneGainValue MeanGain(const std::vector<ToneGainValue>& gs) {
    double re = 0.0, im = 0.0;
    for (const ToneGainValue& g : gs) { re = re + g.re; im = im + g.im; }
    ToneGainValue m;
    m.re = re / static_cast<double>(gs.size());
    m.im = im / static_cast<double>(gs.size());
    return m;
}

/** strict_reader.ph_window_frames: the input frames of the PH / gain impulse run at the pair (S -> R): max(the original ratio ladder, the next power of two >= kIrOutMin S / R). Integer arithmetic. */
inline size_t PhWindowFrames(int S, int R) {
    const double ratio = static_cast<double>(R) / static_cast<double>(S);
    const size_t legacy = ratio <= 4.0 ? (size_t{1} << 16) : (ratio <= 12.0 ? (size_t{1} << 14) : (size_t{1} << 13));
    const int64_t need = (static_cast<int64_t>(rst::kIrOutMin) * S + R - 1) / R;
    size_t p = 1;
    while (static_cast<int64_t>(p) < need) p <<= 1;
    return std::max(legacy, p);
}

/** strict_reader.support_adequate: the samples with |h| > kIrTailTheta max|h| lie in [n/4, n - n/4). False for an empty / non-finite / all-zero response. */
inline bool SupportAdequate(const std::vector<double>& h) {
    const size_t n = h.size();
    if (n == 0) return false;
    double pk = 0.0;
    for (double v : h) {
        if (!std::isfinite(v)) return false;
        pk = std::max(pk, std::fabs(v));
    }
    if (!(pk > 0.0)) return false;
    const double lim = rst::kIrTailTheta * pk;
    size_t lo = n, hi = 0;
    for (size_t i = 0; i < n; ++i) {
        if (std::fabs(h[i]) > lim) { lo = std::min(lo, i); hi = i; }
    }
    return lo >= n / 4 && hi < n - n / 4;
}

enum class PhClass { Tie, Meets, Trails };

/** strict_reader.ph_verdict: TIE when BOTH readings (degrees) are at or below kPhTieDeg; else MEETS when eng <= yard, TRAILS otherwise (NaN: TRAILS). */
inline PhClass PhVerdict(double eng, double yard) {
    if (std::isnan(eng) || std::isnan(yard)) return PhClass::Trails;
    if (eng <= rst::kPhTieDeg && yard <= rst::kPhTieDeg) return PhClass::Tie;
    return eng <= yard ? PhClass::Meets : PhClass::Trails;
}

/** The admissibility of one tone: the per-segment quadrature fit (a_k, b_k) of the output against the contestant's OWN reference phasor (a0, b0) = A (Re G, Im G).
 *  relMax = max_k |fit_k - ref| / |ref| (complex, relative);  spread = max_k t_k - min_k t_k with t_k = (a_0 b_k - b_0 a_k) / (a_0 a_k + b_0 b_k) = tan(phase_k - phase_0) (segment 0's fit is the reference direction; no atan2).
 *  ok iff both are within kFitTolRel / kPhaseSpreadTol; a NaN anywhere is NOT ok. `y` is the output over the whole judged range (segs * n samples), (sn, cs) the basis over the same range. */
struct ToneFit {
    bool ok = false;
    double relMax = std::numeric_limits<double>::quiet_NaN();
    double spread = std::numeric_limits<double>::quiet_NaN();
    double a = 0.0, b = 0.0;   // the fit over the whole judged range (amplitude / phase of the run)
};

inline ToneFit FitAgainstReference(const double* y, const double* sn, const double* cs, size_t n, int segs, double a0, double b0) {
    ToneFit r;
    const double refMag = std::sqrt(a0 * a0 + b0 * b0);
    double af0 = 0.0, bf0 = 0.0;
    double rel = 0.0, tMax = 0.0, tMin = 0.0;
    bool anyNan = false;
    for (int k = 0; k < segs; ++k) {
        const size_t o = static_cast<size_t>(k) * n;
        double a = 0.0, b = 0.0;
        FitQuad(y + o, sn + o, cs + o, n, &a, &b);
        const double da = a - a0, db = b - b0;
        const double e = std::sqrt(da * da + db * db) / refMag;
        if (k == 0) { af0 = a; bf0 = b; }
        const double t = (af0 * b - bf0 * a) / (af0 * a + bf0 * b);
        if (std::isnan(e) || std::isnan(t)) anyNan = true;
        rel = std::max(rel, e);
        tMax = std::max(tMax, t);
        tMin = std::min(tMin, t);
    }
    r.relMax = anyNan ? std::numeric_limits<double>::quiet_NaN() : rel;
    r.spread = anyNan ? std::numeric_limits<double>::quiet_NaN() : tMax - tMin;
    FitQuad(y, sn, cs, n * static_cast<size_t>(segs), &r.a, &r.b);
    r.ok = !anyNan && (r.relMax <= rst::kFitTolRel) && (r.spread <= rst::kPhaseSpreadTol);
    return r;
}

}  // namespace voxmachina::resampler_strict_reader

#if defined(__clang__)
#pragma clang fp contract(on)
#endif
