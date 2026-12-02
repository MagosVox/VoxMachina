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
 * The resampler-owned real FFT (see resampler_fft.h for the design).
 *
 * Complex kernel: Stockham autosort, decimation in frequency, radix 4 (a closing radix-2 pass when log2(N/2) is odd).
 * With x -> y per pass, n the subsequence length, s the stride, m = n/4:
 *     y[q + s(4p + 0)] =        (a + c) + (b + d)
 *     y[q + s(4p + 1)] = w1^p * ((a - c) - i (b - d))
 *     y[q + s(4p + 2)] = w2^p * ((a + c) - (b + d))
 *     y[q + s(4p + 3)] = w3^p * ((a - c) + i (b - d))
 * where a, b, c, d = x[q + s(p + {0, m, 2m, 3m})] and w^p = exp(-2 pi i p / n). The next pass runs on (n/4, 4s).
 * The inner loop over q is contiguous in both arrays, two lanes wide; the first pass (s == 1, a one-iteration q loop) is
 * vectorised over p instead and fuses the real packing (forward) into its loads.
 */

#include "resampler_fft.h"

#include <cmath>
#include <cstring>
#include <utility>

#include "resampler_trig.h"

#if defined(__FAST_MATH__)
#error "resampler_fft.cpp is byte-pinned (F-RS-I): build with -ffp-contract=off -fno-fast-math, never -ffast-math"
#endif
#if defined(__clang__)
#pragma clang fp contract(off)
#endif

namespace voxmachina::resampler_fft {

namespace {

constexpr double kPi = 3.14159265358979323846;

typedef double v2d __attribute__((vector_size(16)));

inline v2d ld2(const double* p) {
    v2d v;
    std::memcpy(&v, p, sizeof v);
    return v;
}
inline void st2(double* p, v2d v) { std::memcpy(p, &v, sizeof v); }

inline v2d splat(double x) { return v2d{x, x}; }

// Never contracted; host == device == scalar == vector. The means: vfma is std::fma lane by lane (one rounding).
inline v2d vfma(v2d a, v2d b, v2d c) {
#if defined(__clang__)
    return __builtin_elementwise_fma(a, b, c);
#else
    return v2d{std::fma(a[0], b[0], c[0]), std::fma(a[1], b[1], c[1])};
#endif
}
// The twiddle product (ar + i ai)(br + i bi), each part one fused multiply-add on the rounded first product:
// re = fma(-ai, bi, ar br), im = fma(ai, br, ar bi) -- resampler_cascade.cpp's cmul spelling.
inline v2d cmulRe(v2d ar, v2d ai, v2d br, v2d bi) { return vfma(-ai, bi, ar * br); }
inline v2d cmulIm(v2d ar, v2d ai, v2d br, v2d bi) { return vfma(ai, br, ar * bi); }

#if defined(__clang__)
inline v2d lo2(v2d a, v2d b) { return __builtin_shufflevector(a, b, 0, 2); }   // {a0, b0}
inline v2d hi2(v2d a, v2d b) { return __builtin_shufflevector(a, b, 1, 3); }   // {a1, b1}
inline v2d rev2(v2d a) { return __builtin_shufflevector(a, a, 1, 0); }         // {a1, a0}
#else
typedef long long v2i __attribute__((vector_size(16)));
inline v2d lo2(v2d a, v2d b) { return __builtin_shuffle(a, b, v2i{0, 2}); }
inline v2d hi2(v2d a, v2d b) { return __builtin_shuffle(a, b, v2i{1, 3}); }
inline v2d rev2(v2d a) { return __builtin_shuffle(a, v2i{1, 0}); }
#endif

/** cos and sin of 2 pi k / n for 0 <= k < n, n a multiple of 8: one cos/sin of an angle in [0, pi/4]. */
void unitRoot(long k, long n, double* c, double* s) {
    bool negS = false, negC = false, swap = false;
    if (2 * k > n) { k = n - k; negS = true; }
    if (4 * k > n) { k = n / 2 - k; negC = true; }
    if (8 * k > n) { k = n / 4 - k; swap = true; }
    const double a = 2.0 * kPi * static_cast<double>(k) / static_cast<double>(n);
    double cc, ss;
    resampler_trig::sincos(a, &ss, &cc);   // deterministic (resampler_trig.h): the table bits do not depend on the platform libm
    if (swap) std::swap(cc, ss);
    if (negC) cc = -cc;
    if (negS) ss = -ss;
    *c = cc;
    *s = ss;
}

template <class V, bool kTw>
inline __attribute__((always_inline)) void bfly4(V ar, V ai, V br, V bi, V cr, V ci, V dr, V di,
                                                 V w1r, V w1i, V w2r, V w2i, V w3r, V w3i,
                                                 V& y0r, V& y0i, V& y1r, V& y1i, V& y2r, V& y2i, V& y3r, V& y3i) {
    const V apcr = ar + cr, apci = ai + ci;
    const V amcr = ar - cr, amci = ai - ci;
    const V bpdr = br + dr, bpdi = bi + di;
    const V bmdr = br - dr, bmdi = bi - di;
    y0r = apcr + bpdr;
    y0i = apci + bpdi;
    const V t1r = amcr + bmdi, t1i = amci - bmdr;   // (a - c) - i (b - d)
    const V t2r = apcr - bpdr, t2i = apci - bpdi;   // (a + c) - (b + d)
    const V t3r = amcr - bmdi, t3i = amci + bmdr;   // (a - c) + i (b - d)
    if constexpr (kTw) {
        y1r = cmulRe(w1r, w1i, t1r, t1i);
        y1i = cmulIm(w1r, w1i, t1r, t1i);
        y2r = cmulRe(w2r, w2i, t2r, t2i);
        y2i = cmulIm(w2r, w2i, t2r, t2i);
        y3r = cmulRe(w3r, w3i, t3r, t3i);
        y3i = cmulIm(w3r, w3i, t3r, t3i);
    } else {
        (void)w1r; (void)w1i; (void)w2r; (void)w2i; (void)w3r; (void)w3i;
        y1r = t1r; y1i = t1i; y2r = t2r; y2i = t2i; y3r = t3r; y3i = t3i;
    }
}

/**
 * The first radix-4 pass (s == 1, n == M, m = M/4 even), two points per iteration in v2d lanes over p. kInterleaved: the
 * input is the real signal, x[2p] and x[2p+1] the Re and Im of point p (the real packing is fused here); otherwise
 * (xa, xb) are the re and im arrays. The four outputs of a butterfly land at y[4p .. 4p+3] (scalar stores: stride 4).
 */
template <bool kInterleaved>
void passFirst(int m, const double* tw, const double* xa, const double* xb, double* __restrict yr, double* __restrict yi) {
    const double* w1r = tw;
    const double* w1i = tw + m;
    const double* w2r = tw + 2 * m;
    const double* w2i = tw + 3 * m;
    const double* w3r = tw + 4 * m;
    const double* w3i = tw + 5 * m;
    auto load = [&](int idx, v2d& re, v2d& im) {
        if constexpr (kInterleaved) {
            const v2d u = ld2(xa + 2 * idx), v = ld2(xa + 2 * idx + 2);
            re = lo2(u, v);
            im = hi2(u, v);
        } else {
            re = ld2(xa + idx);
            im = ld2(xb + idx);
        }
    };
    for (int p = 0; p < m; p += 2) {
        v2d ar, ai, br, bi, cr, ci, dr, di;
        load(p, ar, ai);
        load(p + m, br, bi);
        load(p + 2 * m, cr, ci);
        load(p + 3 * m, dr, di);
        v2d y0r, y0i, y1r, y1i, y2r, y2i, y3r, y3i;
        bfly4<v2d, true>(ar, ai, br, bi, cr, ci, dr, di, ld2(w1r + p), ld2(w1i + p), ld2(w2r + p), ld2(w2i + p), ld2(w3r + p), ld2(w3i + p),
                         y0r, y0i, y1r, y1i, y2r, y2i, y3r, y3i);
        double* o = yr + 4 * p;
        double* q = yi + 4 * p;
        o[0] = y0r[0]; q[0] = y0i[0]; o[1] = y1r[0]; q[1] = y1i[0]; o[2] = y2r[0]; q[2] = y2i[0]; o[3] = y3r[0]; q[3] = y3i[0];
        o[4] = y0r[1]; q[4] = y0i[1]; o[5] = y1r[1]; q[5] = y1i[1]; o[6] = y2r[1]; q[6] = y2i[1]; o[7] = y3r[1]; q[7] = y3i[1];
    }
}

/** One radix-4 pass with s >= 4 (q loop two lanes wide). tw == nullptr: the twiddle-free closing pass (m == 1). */
void pass4(int n, int s, const double* tw, const double* __restrict xr, const double* __restrict xi,
           double* __restrict yr, double* __restrict yi) {
    const int m = n / 4;
    const double* w1r = tw;
    const double* w1i = tw ? tw + m : nullptr;
    const double* w2r = tw ? tw + 2 * m : nullptr;
    const double* w2i = tw ? tw + 3 * m : nullptr;
    const double* w3r = tw ? tw + 4 * m : nullptr;
    const double* w3i = tw ? tw + 5 * m : nullptr;
    const size_t ss = static_cast<size_t>(s);
    const size_t mm = static_cast<size_t>(m);
    for (int p = 0; p < m; ++p) {
        const size_t pp = static_cast<size_t>(p);
        const double* ar = xr + ss * pp;
        const double* ai = xi + ss * pp;
        const double* br = ar + ss * mm;
        const double* bi = ai + ss * mm;
        const double* cr = br + ss * mm;
        const double* ci = bi + ss * mm;
        const double* dr = cr + ss * mm;
        const double* di = ci + ss * mm;
        double* o0r = yr + ss * 4 * pp;
        double* o0i = yi + ss * 4 * pp;
        double* o1r = o0r + ss;
        double* o1i = o0i + ss;
        double* o2r = o1r + ss;
        double* o2i = o1i + ss;
        double* o3r = o2r + ss;
        double* o3i = o2i + ss;
        if (tw) {
            const v2d W1r = splat(w1r[p]), W1i = splat(w1i[p]);
            const v2d W2r = splat(w2r[p]), W2i = splat(w2i[p]);
            const v2d W3r = splat(w3r[p]), W3i = splat(w3i[p]);
            for (size_t q = 0; q < ss; q += 2) {
                v2d y0r, y0i, y1r, y1i, y2r, y2i, y3r, y3i;
                bfly4<v2d, true>(ld2(ar + q), ld2(ai + q), ld2(br + q), ld2(bi + q), ld2(cr + q), ld2(ci + q), ld2(dr + q), ld2(di + q),
                                 W1r, W1i, W2r, W2i, W3r, W3i, y0r, y0i, y1r, y1i, y2r, y2i, y3r, y3i);
                st2(o0r + q, y0r); st2(o0i + q, y0i);
                st2(o1r + q, y1r); st2(o1i + q, y1i);
                st2(o2r + q, y2r); st2(o2i + q, y2i);
                st2(o3r + q, y3r); st2(o3i + q, y3i);
            }
        } else {
            const v2d z = splat(0.0);
            for (size_t q = 0; q < ss; q += 2) {
                v2d y0r, y0i, y1r, y1i, y2r, y2i, y3r, y3i;
                bfly4<v2d, false>(ld2(ar + q), ld2(ai + q), ld2(br + q), ld2(bi + q), ld2(cr + q), ld2(ci + q), ld2(dr + q), ld2(di + q),
                                  z, z, z, z, z, z, y0r, y0i, y1r, y1i, y2r, y2i, y3r, y3i);
                st2(o0r + q, y0r); st2(o0i + q, y0i);
                st2(o1r + q, y1r); st2(o1i + q, y1i);
                st2(o2r + q, y2r); st2(o2i + q, y2i);
                st2(o3r + q, y3r); st2(o3i + q, y3i);
            }
        }
    }
}

/** The closing radix-2 pass (n == 2): y[q] = x[q] + x[q + s], y[q + s] = x[q] - x[q + s]. */
void pass2(int s, const double* __restrict xr, const double* __restrict xi, double* __restrict yr, double* __restrict yi) {
    const size_t ss = static_cast<size_t>(s);
    for (size_t q = 0; q < ss; q += 2) {
        const v2d ar = ld2(xr + q), ai = ld2(xi + q), br = ld2(xr + q + ss), bi = ld2(xi + q + ss);
        st2(yr + q, ar + br);
        st2(yi + q, ai + bi);
        st2(yr + q + ss, ar - br);
        st2(yi + q + ss, ai - bi);
    }
}

}  // namespace

bool RealFft::validSize(int n) {
    return n >= kMinSize && n <= kMaxSize && (n & (n - 1)) == 0;
}

size_t RealFft::bytesFor(int n) {
    if (!validSize(n)) return 0;
    const size_t m = static_cast<size_t>(n) / 2;
    // twiddles: six arrays of m/4 entries on the first radix-4 pass, a quarter of that on the next, and so on (< 2 m)
    size_t tw = 0;
    for (size_t nn = m; nn >= 8; nn /= 4) tw += 6 * (nn / 4);
    const size_t split = 2 * (static_cast<size_t>(n) / 4 + 1);
    return (tw + split + 4 * m) * sizeof(double);
}

RealFft::RealFft(int n) : n_(n), m_(n / 2) {
    int nn = m_;
    int s = 1;
    size_t twTotal = 0;
    while (nn > 1) {
        Pass p{};
        p.n = nn;
        p.s = s;
        if (nn == 2) {
            p.radix2 = true;
            p.tw = 0;
            passes_.push_back(p);
            break;
        }
        p.radix2 = false;
        p.tw = twTotal;
        if (nn > 4) twTotal += 6 * static_cast<size_t>(nn / 4);
        passes_.push_back(p);
        nn /= 4;
        s *= 4;
    }
    tw_.assign(twTotal, 0.0);
    for (const Pass& p : passes_) {
        if (p.radix2 || p.n <= 4) continue;
        const int m = p.n / 4;
        double* t = tw_.data() + p.tw;
        for (int k = 0; k < m; ++k) {
            double c, sn;
            unitRoot(k, p.n, &c, &sn);
            t[k] = c;
            t[m + k] = -sn;
            unitRoot(2L * k, p.n, &c, &sn);
            t[2 * m + k] = c;
            t[3 * m + k] = -sn;
            unitRoot(3L * k, p.n, &c, &sn);
            t[4 * m + k] = c;
            t[5 * m + k] = -sn;
        }
    }
    // split / merge twiddles e^{-2 pi i k / N}, k = 0 .. N/4
    const int h = n_ / 4;
    wr_.assign(static_cast<size_t>(h) + 1, 0.0);
    wi_.assign(static_cast<size_t>(h) + 1, 0.0);
    for (int k = 0; k <= h; ++k) {
        double c, sn;
        unitRoot(k, n_, &c, &sn);
        wr_[static_cast<size_t>(k)] = c;
        wi_[static_cast<size_t>(k)] = -sn;
    }
    ar_.assign(static_cast<size_t>(m_), 0.0);
    ai_.assign(static_cast<size_t>(m_), 0.0);
    br_.assign(static_cast<size_t>(m_), 0.0);
    bi_.assign(static_cast<size_t>(m_), 0.0);
}

bool RealFft::runPasses(size_t first, bool srcInA) {
    double* sr = srcInA ? ar_.data() : br_.data();
    double* si = srcInA ? ai_.data() : bi_.data();
    double* dr = srcInA ? br_.data() : ar_.data();
    double* di = srcInA ? bi_.data() : ai_.data();
    for (size_t i = first; i < passes_.size(); ++i) {
        const Pass& p = passes_[i];
        if (p.radix2) pass2(p.s, sr, si, dr, di);
        else pass4(p.n, p.s, p.n > 4 ? tw_.data() + p.tw : nullptr, sr, si, dr, di);
        std::swap(sr, dr);
        std::swap(si, di);
    }
    return sr == ar_.data();
}

void RealFft::forward(const double* x, double* re, double* im) {
    const int M = m_;
    // pass 0 reads the interleaved real signal (the packing x[2k] + i x[2k+1] is fused into its loads) and writes B
    passFirst<true>(M / 4, tw_.data() + passes_[0].tw, x, nullptr, br_.data(), bi_.data());
    const bool inA = runPasses(1, /*srcInA=*/false);
    const double* zr = inA ? ar_.data() : br_.data();
    const double* zi = inA ? ai_.data() : bi_.data();
    re[0] = zr[0] + zi[0];
    im[0] = 0.0;
    re[M] = zr[0] - zi[0];
    im[M] = 0.0;
    const double* wr = wr_.data();
    const double* wi = wi_.data();
    const v2d half = splat(0.5), mhalf = splat(-0.5);
    int k = 1;
    // pairs (k, k+1) against their mirrors (M-k, M-k-1), two lanes at a time, while both k and k+1 stay below M/2
    for (; k + 1 < M / 2; k += 2) {
        const int j = M - k - 1;   // the mirror block [j, j+1] holds {Z[M-k-1], Z[M-k]}
        const v2d zkr = ld2(zr + k), zki = ld2(zi + k);
        const v2d zjr = rev2(ld2(zr + j)), zji = rev2(ld2(zi + j));
        const v2d er = half * (zkr + zjr);
        const v2d ei = half * (zki - zji);
        const v2d orr = half * (zki + zji);
        const v2d oi = mhalf * (zkr - zjr);
        const v2d cr = ld2(wr + k), ci = ld2(wi + k);
        const v2d tr = orr * cr - oi * ci;
        const v2d ti = orr * ci + oi * cr;
        st2(re + k, er + tr);
        st2(im + k, ei + ti);
        st2(re + j, rev2(er - tr));
        st2(im + j, rev2(ti - ei));
    }
    for (; k <= M / 2; ++k) {
        const int j = M - k;
        const double zkr = zr[k], zki = zi[k], zjr = zr[j], zji = zi[j];
        const double er = 0.5 * (zkr + zjr);
        const double ei = 0.5 * (zki - zji);
        const double orr = 0.5 * (zki + zji);
        const double oi = -0.5 * (zkr - zjr);
        const double tr = orr * wr[k] - oi * wi[k];
        const double ti = orr * wi[k] + oi * wr[k];
        re[k] = er + tr;
        im[k] = ei + ti;
        re[j] = er - tr;
        im[j] = ti - ei;
    }
}

void RealFft::inverse(const double* re, const double* im, double* x) { inverseRange(re, im, x, 0, n_); }

void RealFft::inverseRange(const double* re, const double* im, double* out, int first, int count) {
    const int M = m_;
    // Z[k] = E[k] + i F[k], written with re/im swapped (the forward kernel then yields the inverse: y = swap(FFT(swap(Z)))).
    double* zr = ai_.data();   // swapped: the FFT's "imaginary" input array holds Re Z
    double* zi = ar_.data();   // and its "real" input array holds Im Z
    const double sc = 0.5 / static_cast<double>(M);   // 1/(2M): the 0.5 of E, O and the 1/M of the inverse, a power of two
    const double* wr = wr_.data();
    const double* wi = wi_.data();
    {   // k = 0: X[0] and X[M] (W^0 = 1)
        const double xr = re[0], xi = im[0], cr = re[M], ci = -im[M];
        const double er = sc * (xr + cr), ei = sc * (xi + ci);
        const double orr = sc * (xr - cr), oi = sc * (xi - ci);
        zr[0] = er - oi;
        zi[0] = ei + orr;
    }
    const v2d S = splat(sc);
    const v2d zero = splat(0.0);
    int k = 1;
    for (; k + 1 < M / 2; k += 2) {
        const int j = M - k - 1;
        const v2d xkr = ld2(re + k), xki = ld2(im + k);
        const v2d xjr = rev2(ld2(re + j)), xji = rev2(ld2(im + j));
        const v2d wcr = ld2(wr + k), wci = zero - ld2(wi + k);   // conj(W^k) = (cos, +sin)
        {   // Z[k]
            const v2d er = S * (xkr + xjr), ei = S * (xki - xji);
            const v2d orr = S * (xkr - xjr), oi = S * (xki + xji);
            const v2d fr = orr * wcr - oi * wci;
            const v2d fi = orr * wci + oi * wcr;
            st2(zr + k, er - fi);
            st2(zi + k, ei + fr);
        }
        {   // Z[M-k]: E[j] = conj E[k], O[j] = -conj O[k], conj(W^j) = -W^k = (-cos, +sin)
            const v2d er = S * (xjr + xkr), ei = S * (xji - xki);
            const v2d orr = S * (xjr - xkr), oi = S * (xji + xki);
            const v2d nwcr = zero - wcr;
            const v2d fr = orr * nwcr - oi * wci;
            const v2d fi = orr * wci + oi * nwcr;
            st2(zr + j, rev2(er - fi));
            st2(zi + j, rev2(ei + fr));
        }
    }
    for (; k <= M / 2; ++k) {
        const int j = M - k;
        const double xkr = re[k], xki = im[k], xjr = re[j], xji = im[j];
        const double wcr = wr[k], wci = -wi[k];   // conj(W^k) = (cos, +sin)
        {   // Z[k]
            const double er = sc * (xkr + xjr), ei = sc * (xki - xji);
            const double orr = sc * (xkr - xjr), oi = sc * (xki + xji);
            const double fr = orr * wcr - oi * wci;
            const double fi = orr * wci + oi * wcr;
            zr[k] = er - fi;
            zi[k] = ei + fr;
        }
        if (j != k) {
            const double er = sc * (xjr + xkr), ei = sc * (xji - xki);
            const double orr = sc * (xjr - xkr), oi = sc * (xji + xki);
            const double fr = orr * (-wcr) - oi * wci;
            const double fi = orr * wci + oi * (-wcr);
            zr[j] = er - fi;
            zi[j] = ei + fr;
        }
    }
    passFirst<false>(M / 4, tw_.data() + passes_[0].tw, ar_.data(), ai_.data(), br_.data(), bi_.data());
    const bool inA = runPasses(1, /*srcInA=*/false);
    // y = swap(result): y_r = the result's "imaginary" array, y_i = its "real" array; interleave into x
    const double* yr = inA ? ai_.data() : bi_.data();
    const double* yi = inA ? ar_.data() : br_.data();
    // out[i] = x[first + i] with x[2k] = yr[k], x[2k+1] = yi[k]
    int i = 0;
    if ((first & 1) != 0 && count > 0) {
        out[i++] = yi[first >> 1];
    }
    int kk = (first + i) >> 1;   // first + i is even here
    for (; i + 4 <= count; i += 4, kk += 2) {
        const v2d a = ld2(yr + kk), b = ld2(yi + kk);
        st2(out + i, lo2(a, b));
        st2(out + i + 2, hi2(a, b));
    }
    for (; i < count; ++i) {
        const int idx = first + i;
        out[i] = (idx & 1) ? yi[idx >> 1] : yr[idx >> 1];
    }
}

}  // namespace voxmachina::resampler_fft
