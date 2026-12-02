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
 * The resampler-owned real FFT.
 *
 * Power-of-two real-input transform, double precision, for the cascade's overlap-save stages
 * (resampler_cascade.cpp) and the minimum-phase cepstral transform (resampler_minphase.cpp), and as the double-precision
 * reference of the Debug fft_spike (spikes/fft_real_spike.cpp); fft_real.* (single precision, the convolver's) is untouched.
 *
 * Shape:
 *   - a Stockham autosort radix-4 complex FFT of N/2 points (one radix-2 pass when log2(N/2) is odd), no bit
 *     reversal, structure-of-arrays, every pass a contiguous inner loop two lanes wide (a GCC/clang vector
 *     extension: SSE2 on the host, NEON float64x2 on arm64; elementwise, each lane computing exactly what one scalar butterfly would -- this TU has no separate scalar build);
 *   - every twiddle read from a PRECOMPUTED per-pass table (no serial recurrence), each entry a direct cos/sin of a
 *     reduced octant angle;
 *   - real input packed as N/2 complex points, split/merged by one pass with the N-point twiddle table;
 *   - the inverse is the forward kernel on swapped re/im arrays, 1/(N/2) folded into the merge pass.
 *
 * Numeric contract: -ffp-contract=off -fno-fast-math (byte-pinned; resampler_fft.cpp #errors under
 * __FAST_MATH__); the radix-4 butterflies' twiddle products are fused multiply-adds SPELLED explicitly (std::fma lane by
 * lane, never contraction); the real split / merge pass multiplies then adds. Deterministic: no data-dependent branching, no
 * threads, no allocation after construction.
 *
 * Not thread-safe: forward/inverse use the object's scratch arrays. One object per stage.
 */
#pragma once

#include <cstddef>
#include <vector>

namespace voxmachina::resampler_fft {

constexpr int kMinSize = 1024;      ///< smallest real transform size N
constexpr int kMaxSize = 1 << 20;   ///< largest real transform size N (the rule reaches 32768 in S; larger sizes exist so the
                                    ///< memory ceiling, not an FFT limit, is what refuses an extreme pair)

class RealFft {
public:
    /** True for a power of two in [kMinSize, kMaxSize]. */
    static bool validSize(int n);

    /** Bytes the object holds for a transform of real size n (the figure bytes() reports once built). */
    static size_t bytesFor(int n);

    /** Builds every table and scratch array. Precondition: validSize(n). */
    explicit RealFft(int n);

    int size() const { return n_; }
    size_t bytes() const { return bytesFor(n_); }

    /** x[0..n) -> re[0..n/2], im[0..n/2] (bin 0 and bin n/2 have im == 0). Unnormalised. */
    void forward(const double* x, double* re, double* im);

    /** re/im[0..n/2] (Hermitian half spectrum) -> x[0..n); includes the 1/n normalisation. */
    void inverse(const double* re, const double* im, double* x);

    /** The same inverse, writing only x[first .. first + count) to out[0 .. count) (an overlap-save stage keeps the tail). */
    void inverseRange(const double* re, const double* im, double* out, int first, int count);

private:
    struct Pass {
        int n;          ///< length of the subsequence this pass splits
        int s;          ///< stride (number of interleaved subsequences)
        bool radix2;    ///< final n == 2 pass, no twiddles
        size_t tw;      ///< offset of this pass's six twiddle arrays in tw_ (m doubles each), radix-4 only
    };

    /** Runs passes [first, end) from the (ar, ai) or (br, bi) pair, the other as ping-pong; true when the result is in (ar, ai). */
    bool runPasses(size_t first, bool srcInA);

    int n_;                       ///< real size N
    int m_;                       ///< complex size N/2
    std::vector<Pass> passes_;
    std::vector<double> tw_;      ///< per radix-4 pass: w1r | w1i | w2r | w2i | w3r | w3i, m = n/4 entries each
    std::vector<double> wr_, wi_; ///< e^{-2 pi i k / N}, k in [0, N/4]
    std::vector<double> ar_, ai_, br_, bi_;   ///< ping-pong complex arrays, m_ each
};

}  // namespace voxmachina::resampler_fft
