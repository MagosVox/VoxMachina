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
 * The minimum-phase transform. See resampler_minphase.h for the method and the contract.
 */

#include "resampler_minphase.h"

#include <algorithm>
#include <cmath>

#include "resampler_fft.h"
#include "resampler_trig.h"

#if defined(__FAST_MATH__)
#error "resampler_minphase.cpp is byte-pinned (F-RS-I): build with -ffp-contract=off -fno-fast-math, never -ffast-math"
#endif
#if defined(__clang__)
#pragma clang fp contract(off)
#endif

namespace voxmachina::resampler_minphase {

uint64_t workBytes(int nfft) {
    if (!resampler_fft::RealFft::validSize(nfft)) return 0;
    const uint64_t n = static_cast<uint64_t>(nfft);
    return resampler_fft::RealFft::bytesFor(nfft) + (n + 2 * (n / 2 + 1)) * sizeof(double);
}

bool minimumPhase(const std::vector<double>& h, int nfft, std::vector<double>* out, double* maxAbsPhase, double stopEdge, double aliasWidth,
                  double floorBelowStopband, double outNoise, double* floorOut) {
    const size_t n = h.size();
    if (!(floorBelowStopband > 0.0) || !std::isfinite(floorBelowStopband)) return false;
    if (!(stopEdge > 0.0) || !(stopEdge <= 0.5)) return false;      // also refuses NaN
    if (!(aliasWidth > 0.0) || !(aliasWidth <= 0.5)) return false;
    if (!(outNoise > 0.0) || !std::isfinite(outNoise)) return false;
    if (n == 0 || !resampler_fft::RealFft::validSize(nfft) || n > static_cast<size_t>(nfft)) return false;
    const size_t half = static_cast<size_t>(nfft) / 2;
    // the stopband's first bin: the smallest k with k / nfft >= stopEdge; stopEdge <= 0.5 leaves at least the Nyquist bin
    const size_t first = static_cast<size_t>(std::ceil(stopEdge * static_cast<double>(nfft)));

    double total = 0.0;   // the gain to restore
    for (double v : h) total += v;
    if (!std::isfinite(total) || total == 0.0) return false;

    resampler_fft::RealFft fft(nfft);
    std::vector<double> x(static_cast<size_t>(nfft), 0.0);
    std::vector<double> re(half + 1, 0.0), im(half + 1, 0.0);
    std::copy(h.begin(), h.end(), x.begin());

    // 1-2. log |X| (floored at the F_hi energy floor below) as a real half-spectrum -> the real cepstrum
    fft.forward(x.data(), re.data(), im.data());
    // No extra array (workBytes counts exactly re, im and x): re[k] becomes |X_k| and im[k] holds |X_k|^2, the energy the stopband windows sum
    // (im is set to 0 again below, after the windows are read); x, the zero-padded input, is free after the forward transform and holds the block sums.
    double peak = 0.0;
    for (size_t k = 0; k <= half; ++k) {
        const double p = re[k] * re[k] + im[k] * im[k];
        const double mag = std::sqrt(p);
        re[k] = mag;
        im[k] = p;
        peak = std::max(peak, mag);
    }
    if (!std::isfinite(peak) || peak == 0.0) return false;
    // F_hi: the lowest stopband-window reference, window = eight blocks of g bins (width aliasWidth x nfft), slid one block at a time;
    // a window's reference is sqrt(mean |X|^2 + L^2), L the output arithmetic noise in |X| units (the stage's DC gain is |total|).
    const size_t nb = half + 1 - first;
    const size_t g = std::max<size_t>(1, static_cast<size_t>(std::ceil(aliasWidth * static_cast<double>(nfft) / 8.0)));
    const double lc = outNoise * std::fabs(total);
    double rmsMin = 0.0;
    if (nb < 8 * g) {   // a stopband narrower than one window: that one window
        double e = 0.0;
        for (size_t k = first; k <= half; ++k) e += im[k];
        rmsMin = std::sqrt(e / static_cast<double>(nb) + lc * lc);
    } else {
        const size_t nBlocks = nb / g;   // the last block absorbs the remainder: it holds nb - g (nBlocks - 1) bins, every other block g
        const size_t lastCount = nb - g * (nBlocks - 1);
        double* bs = x.data();           // nBlocks <= nb <= nfft: the block sums live in the (now free) padded input
        for (size_t i = 0; i < nBlocks; ++i) {
            const size_t lo = first + i * g;
            const size_t hiEnd = lo + (i + 1 == nBlocks ? lastCount : g);
            double e = 0.0;
            for (size_t k = lo; k < hiEnd; ++k) e += im[k];
            bs[i] = e;
        }
        rmsMin = -1.0;
        for (size_t w = 0; w + 8 <= nBlocks; ++w) {
            double e = 0.0;
            size_t c = 0;
            for (size_t i = w; i < w + 8; ++i) { e += bs[i]; c += (i + 1 == nBlocks ? lastCount : g); }
            const double r = std::sqrt(e / static_cast<double>(c) + lc * lc);
            if (rmsMin < 0.0 || r < rmsMin) rmsMin = r;
        }
    }
    const double floorMag = rmsMin * floorBelowStopband;
    if (floorOut) *floorOut = floorMag / peak;
    for (size_t k = 0; k <= half; ++k) {
        re[k] = resampler_trig::log(std::max(re[k], floorMag));
        im[k] = 0.0;
    }
    fft.inverse(re.data(), im.data(), x.data());

    // 3. fold: the causal lifter
    for (size_t i = 1; i < half; ++i) x[i] *= 2.0;
    for (size_t i = half + 1; i < static_cast<size_t>(nfft); ++i) x[i] = 0.0;

    // 4-5. log H_min -> H_min
    fft.forward(x.data(), re.data(), im.data());
    double phaseMax = 0.0;
    for (size_t k = 0; k <= half; ++k) {
        phaseMax = std::max(phaseMax, std::fabs(im[k]));
        const double mag = resampler_trig::exp(std::min(re[k], kMaxLogNepers));
        double s, c;
        resampler_trig::sincos(im[k], &s, &c);
        re[k] = mag * c;
        im[k] = mag * s;
        if (!std::isfinite(re[k]) || !std::isfinite(im[k])) return false;
    }

    if (maxAbsPhase) *maxAbsPhase = phaseMax;

    // 6. the minimum-phase impulse response; the first n samples, at h's gain
    fft.inverse(re.data(), im.data(), x.data());
    double got = 0.0;
    for (size_t i = 0; i < n; ++i) got += x[i];
    if (!std::isfinite(got) || got == 0.0) return false;
    const double scale = total / got;
    if (!std::isfinite(scale)) return false;
    out->resize(n);
    for (size_t i = 0; i < n; ++i) (*out)[i] = x[i] * scale;
    return true;
}

}  // namespace voxmachina::resampler_minphase
