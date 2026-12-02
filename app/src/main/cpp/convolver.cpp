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
 * Partitioned overlap-save convolution engine; whole-unit float64.
 *
 * Uses the resampler's own real FFT (resampler_fft::RealFft, linked unedited) for the per-block FORWARD transforms (the inverse transforms
 * are the convolver-private compensated ones of convolver_cfft.h; the IR spectra are computed once at create in double-double) and the spelled
 * complex multiply of deep_simd.h (cmulRe / cmulIm over the two-lane v2d) for the frequency-domain multiply-accumulate. The math is
 * textbook overlap-save (Stockham 1966, Gardner 1995) with a rotating frequency-domain delay line (FDL) that lets convolution with an
 * arbitrary-length IR run in O(P * F log F) per block instead of O(L * N) where L = IR length, N = block size, F = FFT size. For IRs
 * much longer than the block size this is a large speedup.
 *
 * Sizes: F = max(2 N, RealFft::kMinSize). A partition is L = F - N taps (the longest segment the overlap-save window holds exactly:
 * the circular wrap of an L-tap segment reaches only the first L - 1 outputs, and the last N are kept, so L - 1 <= F - N). It is
 * zero-padded to F; the time-domain overlap holds the F - N past input samples. At block 1024 (F = 2048) L = N; at block 256
 * (F = 1024) L = 768 = 3 N, so a partition spans R = L / N input hops and the FDL keeps S = (P - 1) R + 1 input spectra.
 *
 * Algorithm per block:
 *   1. Build the F-sample time-domain input: [overlap_prev (F - N) | new_input (N)]
 *   2. Forward-FFT it into FDL slot at fdl_head (split re/im half spectra, bins 0 .. F/2)
 *   3. Zero a complex accumulator
 *   4. For each partition p in [0, P):
 *        accumulator += FDL[(fdl_head + p R) mod S] * ir_spectra[p]
 *      where FDL[s] is the frequency-domain block from s blocks ago. Four partitions at a time are summed as a balanced tree
 *      and added to the accumulator once; the remaining partitions (P mod 4) are added one by one.
 *   5. Inverse-FFT the accumulator (the 1/F normalisation is inside CompensatedInverse::inverseRange), keeping only the last N samples
 *   6. Save the last F - N samples of the input window as overlap_prev for the next block
 *   7. Decrement fdl_head (modulo S)
 *
 * Numeric contract: compiled -ffp-contract=off -fno-fast-math; every fused multiply-add is spelled; the accumulation is
 * plain double adds in a fixed order (groups of four partitions, a balanced tree within each group, then the groups and the
 * remainder in p order), so the bits are the same on every IEEE-754 platform. The vector multiply-accumulate is elementwise, and
 * -DEQUAL_DEPTH_SCALAR compiles it out to a scalar loop that computes the same bits.
 *
 * Four measures bring the transform and the sum under the float64 peers' error; they cost process time (the compensated
 * inverse most of all), never an allocation:
 *   - The IR partition spectra are computed once at create in double-double (dd_math.h; ddSinVers twiddles, + - * only) and
 *     rounded once to double, so the stored kernel carries no transform rounding.
 *   - The sum over partitions is the four-way tree above (shorter add chains, fewer accumulator passes).
 *   - Each forward transform (RealFft) is the mean of the transform of the window and the conjugate transform of the time-reversed
 *     window: the same value by a different rounding path, so the two roundings average. This costs one extra real transform per channel
 *     per block. The inverse is NOT averaged: one compensated inverse per channel per block.
 *   - The inverse transforms are the convolver-private compensated real FFT of convolver_cfft.h (pair data, double-double twiddles
 *     from the same octant table as the IR transform, twoSum adds, fma-corrected products; scalar twin under EQUAL_DEPTH_SCALAR,
 *     bit-identical): about 0.43 u rms against RealFft's 1.85 u. RealFft remains only the forward pair.
 *
 * For stereo signals the above runs twice (once per channel). The FFT plan, overlap buffers, FDL, and IR spectra are channel-indexed;
 * the scratch buffers are sized for a single channel and reused per channel.
 *
 * No atomics, no mutexes, no thread-safety guarantees. Audio thread only, except the kernel prepare and free (any thread, no live state).
 * The IR lives in a ConvKernel (the IR spectra of one geometry): a kernel is PREPARED off the audio path and COMMITTED in O(1)
 * (convolver_commit_kernel: a pointer exchange); the FDL, the overlap and the head are kept, so the swap is heard at the next block. The FDL
 * is sized at the block to the 65,536-tap cap by the legacy entries (convolver_create, _double), to the room's own kernel by the room's
 * entries (convolver_create_room, _double, up to kConvolverMaxRoomTaps), or to the EQ's own tap count; the multiply-accumulate loop and the
 * four-way tree run over the LIVE KERNEL's own partition count, so a fresh build and a swap give bit-identical output for the same kernel. The EQ's graphic path
 * builds a fresh instance on eq_configure (session build) and commits a kernel into it only with no live session (eq_commit_graphic_plan);
 * every live change is a warm flip to a second state, never a commit (a commit at a block boundary is a step).
 */

#include "convolver.h"

#if defined(__FAST_MATH__) || (defined(__FINITE_MATH_ONLY__) && __FINITE_MATH_ONLY__) || defined(__ARM_FP_FAST)
#error "convolver.cpp is byte-pinned: build with -ffp-contract=off -fno-fast-math, never -ffast-math (or -ffinite-math-only); the guard macros do not detect -funsafe-math-optimizations alone, so the CMake option line (-fno-fast-math) is the fence for that flag"
#endif
#if defined(__clang__)
#pragma clang fp contract(off)
#endif

#include "convolver_cfft.h"
#include "dd_math.h"
#include "deep_simd.h"
#include "fir_synthesis.h"
#include "resampler_fft.h"
#include "resampler_trig.h"

#include <algorithm>
#include <cfloat>
#include <cmath>
#include <cstddef>
#include <cstdlib>
#include <cstring>
#include <limits>
#include <memory>
#include <new>
#include <utility>
#include <vector>
#include <android/log.h>

#define CONV_LOG_TAG "Convolver"
#define CONV_LOGI(...) __android_log_print(ANDROID_LOG_INFO,  CONV_LOG_TAG, __VA_ARGS__)
#define CONV_LOGE(...) __android_log_print(ANDROID_LOG_ERROR, CONV_LOG_TAG, __VA_ARGS__)

using voxmachina::resampler_fft::RealFft;

/** The compensated inverse transform's face: the scalar twin under -DEQUAL_DEPTH_SCALAR, else the two-lane v2d (identical bits). */
#if defined(EQUAL_DEPTH_SCALAR)
using CompInverse = voxmachina::convolver_cfft::CompensatedInverse<double>;
#else
using CompInverse = voxmachina::convolver_cfft::CompensatedInverse<voxmachina::deep_simd::v2d>;
#endif

static constexpr int kMaxIrTaps = kConvolverMaxIrTaps;
static constexpr int kMaxRoomTaps = kConvolverMaxRoomTaps;
static_assert(static_cast<long long>(kConvolverMaxRoomTaps) * 8 == voxmachina::resampler_fft::kMaxSize, "the room's 8x-padded peak measurement must exactly fit resampler_fft::kMaxSize");
static constexpr int kMinBlockSize = 16;

/** Partitions summed per tree sweep of the bins. */
static constexpr int kGroup = 4;

/** ln 10 (hex-float, exact double): log10(y) is resampler_trig::log(y) / kLn10 (no libm). */
static constexpr double kLn10 = 0x1.26bb1bbb55516p+1;

namespace {
using voxmachina::deep_simd::cmulIm;
using voxmachina::deep_simd::cmulRe;
using voxmachina::deep_simd::v2d;

#if !defined(EQUAL_DEPTH_SCALAR)
inline v2d ld2(const double* p) {
    v2d v;
    std::memcpy(&v, p, sizeof v);
    return v;
}
inline void st2(double* p, v2d v) { std::memcpy(p, &v, sizeof v); }
#endif

/** acc += x * h over `bins` complex bins (split re/im): the spelled complex multiply, then one plain double add per part. */
inline void mac_partition(double* ar, double* ai, const double* xr, const double* xi, const double* hr, const double* hi, int bins) {
    int k = 0;
#if !defined(EQUAL_DEPTH_SCALAR)
    for (; k + 2 <= bins; k += 2) {
        const v2d x_r = ld2(xr + k), x_i = ld2(xi + k), h_r = ld2(hr + k), h_i = ld2(hi + k);
        st2(ar + k, ld2(ar + k) + cmulRe(x_r, x_i, h_r, h_i));
        st2(ai + k, ld2(ai + k) + cmulIm(x_r, x_i, h_r, h_i));
    }
#endif
    for (; k < bins; ++k) {
        ar[k] += cmulRe(xr[k], xi[k], hr[k], hi[k]);
        ai[k] += cmulIm(xr[k], xi[k], hr[k], hi[k]);
    }
}

/** The four partitions of one tree sweep: input-spectrum and IR-spectrum rows, split re/im. */
struct Group {
    const double* xr[kGroup];
    const double* xi[kGroup];
    const double* hr[kGroup];
    const double* hi[kGroup];
};

/** acc += ((x0 h0 + x1 h1) + (x2 h2 + x3 h3)) over `bins` complex bins: each product spelled, summed as a balanced tree, added once. */
inline void mac_group(double* ar, double* ai, const Group& g, int bins) {
    int k = 0;
#if !defined(EQUAL_DEPTH_SCALAR)
    for (; k + 2 <= bins; k += 2) {
        v2d pr[kGroup], pi[kGroup];
        for (int j = 0; j < kGroup; ++j) {
            const v2d x_r = ld2(g.xr[j] + k), x_i = ld2(g.xi[j] + k), h_r = ld2(g.hr[j] + k), h_i = ld2(g.hi[j] + k);
            pr[j] = cmulRe(x_r, x_i, h_r, h_i);
            pi[j] = cmulIm(x_r, x_i, h_r, h_i);
        }
        st2(ar + k, ld2(ar + k) + ((pr[0] + pr[1]) + (pr[2] + pr[3])));
        st2(ai + k, ld2(ai + k) + ((pi[0] + pi[1]) + (pi[2] + pi[3])));
    }
#endif
    for (; k < bins; ++k) {
        double pr[kGroup], pi[kGroup];
        for (int j = 0; j < kGroup; ++j) {
            pr[j] = cmulRe(g.xr[j][k], g.xi[j][k], g.hr[j][k], g.hi[j][k]);
            pi[j] = cmulIm(g.xr[j][k], g.xi[j][k], g.hr[j][k], g.hi[j][k]);
        }
        ar[k] += (pr[0] + pr[1]) + (pr[2] + pr[3]);
        ai[k] += (pi[0] + pi[1]) + (pi[2] + pi[3]);
    }
}

// ---------------------------------------------------------------------------------------------------------------------------------
// The IR partition spectra, designed in double-double and rounded ONCE to double (create time only; the process path never sees it).
// A radix-2 decimation-in-time complex FFT of size F in dd_math arithmetic, twiddles from convolver_cfft::ddTwiddles (ddSinVers on an octant of
// directly evaluated angles, the rest by exact symmetry; the compensated inverse shares the same table), two real partitions per transform (z = a + i b). Deterministic: + - * only, no libm
// transcendental, no fma.
// ---------------------------------------------------------------------------------------------------------------------------------
using voxmachina::dd_math::DD;
using voxmachina::dd_math::ddAdd;
using voxmachina::dd_math::ddMul;
using voxmachina::dd_math::ddNeg;
using voxmachina::dd_math::ddOf;
using voxmachina::dd_math::ddSub;

struct DdFft {
    int F;
    const voxmachina::convolver_cfft::DdTwiddles& tw;   // cos / sin (2 pi k / F), k in [0, F/2]: the instance's ONE table, shared with the compensated inverse
    DdFft(int f, const voxmachina::convolver_cfft::DdTwiddles& t) : F(f), tw(t) {}
    /** Forward transform (e^{-i}), in place, size F. */
    void forward(DD* re, DD* im) const {
        for (int i = 1, j = 0; i < F; ++i) {
            int bit = F >> 1;
            for (; j & bit; bit >>= 1) j ^= bit;
            j ^= bit;
            if (i < j) { std::swap(re[i], re[j]); std::swap(im[i], im[j]); }
        }
        for (int len = 2; len <= F; len <<= 1) {
            const int half = len / 2, step = F / len;
            for (int i = 0; i < F; i += len)
                for (int j = 0; j < half; ++j) {
                    const int k = j * step;
                    DD vr, vi;
                    const DD xr = re[i + j + half], xi = im[i + j + half];
                    if (k == 0) { vr = xr; vi = xi; }
                    else {
                        const DD wr = tw.cos[static_cast<size_t>(k)], wi = ddNeg(tw.sin[static_cast<size_t>(k)]);
                        vr = ddSub(ddMul(xr, wr), ddMul(xi, wi));
                        vi = ddAdd(ddMul(xr, wi), ddMul(xi, wr));
                    }
                    const DD ur = re[i + j], ui = im[i + j];
                    re[i + j] = ddAdd(ur, vr); im[i + j] = ddAdd(ui, vi);
                    re[i + j + half] = ddSub(ur, vr); im[i + j + half] = ddSub(ui, vi);
                }
        }
    }
};
}  // namespace

// ============================================================================
// ConvKernel — the IR spectra: the part a hot swap replaces (arch.DSP.1(c))
// ============================================================================

/** The IR partition spectra of one kernel, for a given (block, signal channels, taps). Immutable after prepare; owned by exactly one holder at a
 *  time: the caller (prepared, or retired by a commit), or the ConvolverState that serves it. Its own partition count P governs the MAC loop. */
struct ConvKernel {
    int sample_rate_hz;
    int channel_count;      // signal channel count C: the spectra are laid out per signal channel (a mono IR is replicated)
    int block_size;         // N
    int fft_size;           // F = max(2N, RealFft::kMinSize)
    int bins;               // H = F/2 + 1
    int seg_len;            // L = F - N
    int hop;                // R = L / N
    int ir_taps;            // per-channel IR length in samples, as supplied
    int ir_channels;        // 1 or 2, as supplied
    int partition_count;    // P = ceil(ir_taps / L): THIS kernel's own
    double* ir_re;          // [P * C * H]: spectrum (p, c) starts at ((p * C) + c) * H
    double* ir_im;
    // Room kernels only: the kernel's peak gain, 20 log10 of max|H|, set at room creation (convolver_create / convolver_create_double).
    // Until then it holds the tap peak that precompute_ir_spectra scans. The graphic EQ's kernels keep that tap peak and never read it.
    float peak_ir_gain_db;
    // Room kernels only: the frequency of that peak as a fraction of the sample rate (k/n of the measurer's padded transform), written
    // with the dB. NaN until then and for an all-zero kernel.
    float peak_ir_frequency_fraction;
};

static inline size_t ir_offset(const ConvKernel* k, int p, int c) {
    return (static_cast<size_t>(p) * static_cast<size_t>(k->channel_count) + static_cast<size_t>(c)) * static_cast<size_t>(k->bins);
}

// ============================================================================
// ConvolverState
// ============================================================================

struct ConvolverState {
    int sample_rate_hz;
    int channel_count;      // signal channel count (1 or 2)
    int block_size;         // N
    int fft_size;           // F = max(2N, RealFft::kMinSize)
    int bins;               // H = F/2 + 1 (half-spectrum bins)
    int seg_len;            // L = F - N: taps per partition
    int hop;                // R = L / N: input-spectrum hops between neighbouring partitions
    int partition_cap;      // the partition count the FDL is sized for (a kernel of up to this many partitions can be committed)
    int fdl_slots;          // S = (partition_cap - 1) R + 1: input spectra held (the ring modulus; constant for the life of the state)

    ConvKernel* kernel;     // the LIVE kernel (owned): the MAC loop and the tree run over ITS partition_count

    RealFft* fft;           // the resampler's real FFT plan (owned): the forward transforms (window and its reversed twin)
    CompInverse* ifft;      // the convolver-private compensated inverse (owned): the overlap-save output, transformed once

    // Input spectra, split re/im (the RealFft layout: bins 0 .. F/2): input spectrum (s, c) starts at ((s * C) + c) * H.
    double* fdl_re;         // [S * C * H]
    double* fdl_im;
    int fdl_head;           // ring head; write here, then decrement (mod S)

    // Time-domain overlap: the last (F - N) samples of the previous input window, per channel.
    double* time_overlap;   // [C * (F - N)]

    // Per-channel scratch, sized for ONE channel and reused across channels: the F-sample input window, and the accumulator.
    double* scratch_time;   // [F]
    double* acc_re;         // [H]
    double* acc_im;         // [H]

    // The reversed-twin forward transform (averaging), likewise one channel's worth.
    double* twin_td;        // [F] the time-reversed window
    double* twin_re;        // [H] its spectrum
    double* twin_im;        // [H]

    // Deinterleave scratch: per-channel input and output blocks, both [C * N]. Also where the float entry widens to and casts from.
    double* deint_in;
    double* deint_out;

    // Warm fill (convolver_warm_from_history): history blocks done / needed; -1 = idle (the next call begins a fill). Pacing thread only.
    int warm_cursor;
    int warm_total;
};

static inline size_t spec_offset(const ConvolverState* s, int slot, int c) {
    return (static_cast<size_t>(slot) * static_cast<size_t>(s->channel_count) + static_cast<size_t>(c)) * static_cast<size_t>(s->bins);
}

// ============================================================================
// IR partition precompute
// ============================================================================

/**
 * For each pair of partitions in [0, partition_count):
 *   - Copy seg_len (or fewer, for the last partition) samples of each IR slice into the real and imaginary parts of one
 *     zero-padded fft_size double-double buffer; each tap enters as a double-double and, when `gain` is not 1.0, is MULTIPLIED by `gain` in
 *     double-double (the pre-gain FOLD of the graphic EQ: the product is carried to about 106 bits and rounded once, with the spectrum)
 *   - Forward-transform it in double-double, split the two real spectra, round each bin once to double
 * Mono IR replicates across both channel slots when channel_count = 2.
 * Stereo IR uses the L and R strides of the interleaved source.
 */
static bool precompute_ir_spectra(ConvKernel* kernel,
                                  const voxmachina::convolver_cfft::DdTwiddles& twiddles,
                                  const double* ir_data,
                                  double gain) {
    const int F = kernel->fft_size;
    const int H = kernel->bins;
    const int C = kernel->channel_count;
    const int P = kernel->partition_count;
    const int ir_taps = kernel->ir_taps;
    const int ir_channels = kernel->ir_channels;
    const bool fold = (gain != 1.0);

    // Tap peak scan (time-domain absolute max across all supplied IR samples, mono or stereo). A room kernel's convolver_create /
    // convolver_create_double overwrite the result with the kernel's measured peak gain; the graphic EQ never reads it.
    double peak_abs = 0.0;
    const int total_ir_samples = ir_taps * ir_channels;
    for (int i = 0; i < total_ir_samples; i++) {
        const double v = ir_data[i];
        const double a = v < 0 ? -v : v;
        if (a > peak_abs) peak_abs = a;
    }
    if (peak_abs <= 0.0) {
        kernel->peak_ir_gain_db = -INFINITY;
    } else {   // the prepare has already refused a non-finite tap, so peak_abs is finite here
        kernel->peak_ir_gain_db = static_cast<float>(20.0 * (voxmachina::resampler_trig::log(peak_abs) / kLn10));
    }

    const bool mono = (ir_channels == 1);
    try {
        const DdFft plan(F, twiddles);
        std::vector<DD> zr(static_cast<size_t>(F)), zi(static_cast<size_t>(F));
        for (int c = 0; c < C; c++) {
            if (c == 1 && mono) {   // identical bytes: the same IR slice, the same deterministic transform
                for (int p = 0; p < P; p++) {
                    std::memcpy(kernel->ir_re + ir_offset(kernel, p, 1), kernel->ir_re + ir_offset(kernel, p, 0), sizeof(double) * static_cast<size_t>(H));
                    std::memcpy(kernel->ir_im + ir_offset(kernel, p, 1), kernel->ir_im + ir_offset(kernel, p, 0), sizeof(double) * static_cast<size_t>(H));
                }
                continue;
            }
            for (int p = 0; p < P; p += 2) {
                const bool pair = (p + 1 < P);
                for (int i = 0; i < F; i++) { zr[static_cast<size_t>(i)] = ddOf(0.0); zi[static_cast<size_t>(i)] = ddOf(0.0); }
                for (int part = 0; part < (pair ? 2 : 1); ++part) {
                    const int p_start = (p + part) * kernel->seg_len;
                    const int p_len = std::min(p_start + kernel->seg_len, ir_taps) - p_start;
                    for (int i = 0; i < p_len; i++) {
                        const double v = mono ? ir_data[p_start + i] : ir_data[(p_start + i) * ir_channels + c];
                        (part ? zi : zr)[static_cast<size_t>(i)] = fold ? voxmachina::dd_math::ddMulD(ddOf(v), gain) : ddOf(v);
                    }
                }
                plan.forward(zr.data(), zi.data());
                for (int k = 0; k < H; ++k) {
                    const size_t kk = static_cast<size_t>(k), mk = static_cast<size_t>((F - k) % F);
                    // A_k = (Z_k + conj Z_{F-k}) / 2, B_k = (Z_k - conj Z_{F-k}) / (2 i)
                    const DD ar = voxmachina::dd_math::ddScale(ddAdd(zr[kk], zr[mk]), 0.5), ai = voxmachina::dd_math::ddScale(ddSub(zi[kk], zi[mk]), 0.5);
                    const DD br = voxmachina::dd_math::ddScale(ddAdd(zi[kk], zi[mk]), 0.5), bi = voxmachina::dd_math::ddScale(ddSub(zr[mk], zr[kk]), 0.5);
                    const bool edge = (k == 0 || k == F / 2);
                    size_t off = ir_offset(kernel, p, c) + kk;
                    kernel->ir_re[off] = ar.hi; kernel->ir_im[off] = edge ? 0.0 : ai.hi;
                    if (pair) {
                        off = ir_offset(kernel, p + 1, c) + kk;
                        kernel->ir_re[off] = br.hi; kernel->ir_im[off] = edge ? 0.0 : bi.hi;
                    }
                }
            }
        }
    } catch (const std::bad_alloc&) {
        return false;
    }
    return true;
}

// ============================================================================
// Kernel prepare / free (thread-safe: no shared state is touched)
// ============================================================================

void convolver_kernel_free(ConvKernel* kernel) {
    if (!kernel) return;
    delete[] kernel->ir_re;
    delete[] kernel->ir_im;
    delete kernel;
}

/** The one kernel preparation: `max_taps` is the longest IR the caller's door admits (kMaxIrTaps for the EQ and the legacy entries, kMaxRoomTaps for the room's). */
static ConvKernel* prepare_kernel_double_gain_impl(int sample_rate_hz,
                                                   int channel_count,
                                                   int block_size,
                                                   const double* ir_data,
                                                   int ir_taps,
                                                   int ir_channels,
                                                   double gain,
                                                   int max_taps,
                                                   const char* who) {
    if (sample_rate_hz <= 0) {
        CONV_LOGE("%s: invalid sample_rate_hz=%d", who, sample_rate_hz);
        return nullptr;
    }
    if (channel_count != 1 && channel_count != 2) {
        CONV_LOGE("%s: channel_count must be 1 or 2, got %d", who, channel_count);
        return nullptr;
    }
    if (block_size < kMinBlockSize || (block_size & (block_size - 1)) != 0) {
        CONV_LOGE("%s: block_size must be pow2 >= %d, got %d", who,
                  kMinBlockSize, block_size);
        return nullptr;
    }
    if (!ir_data || ir_taps <= 0 || ir_taps > max_taps) {
        CONV_LOGE("%s: invalid ir_taps=%d (must be in [1, %d])", who,
                  ir_taps, max_taps);
        return nullptr;
    }
    if (ir_channels != 1 && ir_channels != 2) {
        CONV_LOGE("%s: ir_channels must be 1 or 2, got %d", who, ir_channels);
        return nullptr;
    }
    if (ir_channels == 2 && channel_count == 1) {
        CONV_LOGE("%s: stereo IR with mono signal is not supported", who);
        return nullptr;
    }
    if (!(std::fabs(gain) <= DBL_MAX)) {
        CONV_LOGE("%s: non-finite folded gain", who);
        return nullptr;
    }
    {   // A NaN or infinite tap would poison every spectrum (and the peak scan cannot see a NaN): refuse the IR whole.
        const size_t total = static_cast<size_t>(ir_taps) * static_cast<size_t>(ir_channels);
        for (size_t i = 0; i < total; ++i) {
            if (!(std::fabs(ir_data[i]) <= DBL_MAX)) {
                CONV_LOGE("%s: non-finite IR tap at index %zu", who, i);
                return nullptr;
            }
        }
    }

    // F = max(2N, RealFft::kMinSize), formed in 64 bits (a power-of-two block can reach 2^30) and then held to RealFft's range.
    const long long wanted = std::max<long long>(2LL * block_size, voxmachina::resampler_fft::kMinSize);
    if (wanted > voxmachina::resampler_fft::kMaxSize || !RealFft::validSize(static_cast<int>(wanted))) {
        CONV_LOGE("%s: block_size=%d needs an unsupported FFT size", who, block_size);
        return nullptr;
    }
    const int fft_size = static_cast<int>(wanted);
    const int bins = fft_size / 2 + 1;
    const int seg_len = fft_size - block_size;   // exact overlap-save: a segment of up to F - N + 1 taps would still be exact
    const int partition_count = (ir_taps + seg_len - 1) / seg_len;
    const size_t ir_spectra = static_cast<size_t>(partition_count) * static_cast<size_t>(channel_count) * static_cast<size_t>(bins);

    auto* kernel = new (std::nothrow) ConvKernel;
    if (!kernel) return nullptr;
    kernel->sample_rate_hz = sample_rate_hz;
    kernel->channel_count = channel_count;
    kernel->block_size = block_size;
    kernel->fft_size = fft_size;
    kernel->bins = bins;
    kernel->seg_len = seg_len;
    kernel->hop = seg_len / block_size;          // F is a power of two >= 2N, so L = F - N is a multiple of N
    kernel->ir_taps = ir_taps;
    kernel->ir_channels = ir_channels;
    kernel->partition_count = partition_count;
    kernel->ir_re = new (std::nothrow) double[ir_spectra]();
    kernel->ir_im = new (std::nothrow) double[ir_spectra]();
    kernel->peak_ir_gain_db = -INFINITY;
    kernel->peak_ir_frequency_fraction = std::numeric_limits<float>::quiet_NaN();
    if (!kernel->ir_re || !kernel->ir_im) { convolver_kernel_free(kernel); return nullptr; }

    // The double-double twiddle table is built here, read in place by the IR transform, and freed on return.
    try {
        const voxmachina::convolver_cfft::DdTwiddles twiddles = voxmachina::convolver_cfft::ddTwiddles(fft_size);
        if (!precompute_ir_spectra(kernel, twiddles, ir_data, gain)) {
            CONV_LOGE("%s: IR precompute failed", who);
            convolver_kernel_free(kernel);
            return nullptr;
        }
    } catch (const std::bad_alloc&) {
        CONV_LOGE("%s: IR precompute failed (twiddles)", who);
        convolver_kernel_free(kernel);
        return nullptr;
    }
    return kernel;
}

ConvKernel* convolver_prepare_kernel_double_gain(int sample_rate_hz,
                                                 int channel_count,
                                                 int block_size,
                                                 const double* ir_data,
                                                 int ir_taps,
                                                 int ir_channels,
                                                 double gain) {
    return prepare_kernel_double_gain_impl(sample_rate_hz, channel_count, block_size, ir_data, ir_taps, ir_channels, gain, kMaxIrTaps, "convolver_create");
}

ConvKernel* convolver_prepare_kernel_double(int sample_rate_hz, int channel_count, int block_size,
                                            const double* ir_data, int ir_taps, int ir_channels) {
    return convolver_prepare_kernel_double_gain(sample_rate_hz, channel_count, block_size, ir_data, ir_taps, ir_channels, 1.0);
}

/** The float face of the preparation, for a door of `max_taps`: the validation of the double face is authoritative; widen only an IR that can be read at all. */
static ConvKernel* prepare_kernel_impl(int sample_rate_hz, int channel_count, int block_size,
                                       const float* ir_data, int ir_taps, int ir_channels, int max_taps, const char* who) {
    if (!ir_data || ir_taps <= 0 || ir_taps > max_taps || (ir_channels != 1 && ir_channels != 2)) {
        return prepare_kernel_double_gain_impl(sample_rate_hz, channel_count, block_size, nullptr, ir_taps, ir_channels, 1.0, max_taps, who);
    }
    const size_t n = static_cast<size_t>(ir_taps) * static_cast<size_t>(ir_channels);
    std::unique_ptr<double[]> wide(new (std::nothrow) double[n]);   // cold path: the IR is widened once, here
    if (!wide) return nullptr;
    for (size_t i = 0; i < n; i++) wide[i] = static_cast<double>(ir_data[i]);
    return prepare_kernel_double_gain_impl(sample_rate_hz, channel_count, block_size, wide.get(), ir_taps, ir_channels, 1.0, max_taps, who);
}

ConvKernel* convolver_prepare_kernel(int sample_rate_hz, int channel_count, int block_size,
                                     const float* ir_data, int ir_taps, int ir_channels) {
    return prepare_kernel_impl(sample_rate_hz, channel_count, block_size, ir_data, ir_taps, ir_channels, kMaxIrTaps, "convolver_create");
}

// ============================================================================
// Create / destroy
// ============================================================================

/** The one state construction: `max_taps` is the longest FDL reach the caller's door admits (kMaxIrTaps for the EQ and the legacy entries, kMaxRoomTaps for the room's). */
static ConvolverState* create_from_kernel_impl(ConvKernel* kernel, int fdl_taps, int max_taps, const char* who) {
    if (!kernel) return nullptr;
    if (fdl_taps < kernel->ir_taps || fdl_taps > max_taps) {
        CONV_LOGE("%s: fdl_taps=%d outside [%d, %d]", who, fdl_taps, kernel->ir_taps, max_taps);
        return nullptr;
    }
    const int block_size = kernel->block_size;
    const int channel_count = kernel->channel_count;
    const int fft_size = kernel->fft_size;
    const int bins = kernel->bins;
    const int seg_len = kernel->seg_len;
    const int hop = kernel->hop;
    const int partition_cap = (fdl_taps + seg_len - 1) / seg_len;
    const int fdl_slots = (partition_cap - 1) * hop + 1;
    const size_t fdl_spectra = static_cast<size_t>(fdl_slots) * static_cast<size_t>(channel_count) * static_cast<size_t>(bins);
    const size_t overlap = static_cast<size_t>(channel_count) * static_cast<size_t>(fft_size - block_size);
    const size_t deint = static_cast<size_t>(channel_count) * static_cast<size_t>(block_size);

    auto* state = new (std::nothrow) ConvolverState;
    if (!state) return nullptr;
    state->sample_rate_hz = kernel->sample_rate_hz;
    state->channel_count  = channel_count;
    state->block_size     = block_size;
    state->fft_size       = fft_size;
    state->bins           = bins;
    state->seg_len        = seg_len;
    state->hop            = hop;
    state->partition_cap  = partition_cap;
    state->fdl_slots      = fdl_slots;
    state->kernel         = nullptr;   // adopted only once every allocation has succeeded (a failure leaves the kernel with the caller)
    state->fft            = nullptr;
    state->ifft           = nullptr;
    state->fdl_re         = nullptr;
    state->fdl_im         = nullptr;
    state->fdl_head       = 0;
    state->time_overlap   = nullptr;
    state->scratch_time   = nullptr;
    state->acc_re         = nullptr;
    state->acc_im         = nullptr;
    state->twin_td        = nullptr;
    state->twin_re        = nullptr;
    state->twin_im        = nullptr;
    state->deint_in       = nullptr;
    state->deint_out      = nullptr;
    state->warm_cursor    = -1;
    state->warm_total     = 0;

    // Allocate the FFT plans (one per instance; every table is built here, nothing is allocated on the audio thread). The double-double twiddle
    // table is built for this F: the compensated inverse copies its words; it is freed on return.
    try {
        const voxmachina::convolver_cfft::DdTwiddles twiddles = voxmachina::convolver_cfft::ddTwiddles(fft_size);
        state->fft = new RealFft(fft_size);
        state->ifft = new CompInverse(fft_size, twiddles);
    } catch (const std::bad_alloc&) {
        // destroy deletes whichever was built
    }
    if (!state->fft || !state->ifft) {
        CONV_LOGE("%s: the FFT plans (%d) failed", who, fft_size);
        convolver_destroy(state);
        return nullptr;
    }

    // FDL (S * C * H doubles each), zeroed, re and im apart.
    state->fdl_re = new (std::nothrow) double[fdl_spectra]();
    state->fdl_im = new (std::nothrow) double[fdl_spectra]();
    if (!state->fdl_re || !state->fdl_im) { convolver_destroy(state); return nullptr; }

    state->time_overlap = new (std::nothrow) double[overlap]();
    state->scratch_time = new (std::nothrow) double[static_cast<size_t>(fft_size)]();
    state->acc_re       = new (std::nothrow) double[static_cast<size_t>(bins)]();
    state->acc_im       = new (std::nothrow) double[static_cast<size_t>(bins)]();
    state->twin_td      = new (std::nothrow) double[static_cast<size_t>(fft_size)]();
    state->twin_re      = new (std::nothrow) double[static_cast<size_t>(bins)]();
    state->twin_im      = new (std::nothrow) double[static_cast<size_t>(bins)]();
    state->deint_in     = new (std::nothrow) double[deint]();
    state->deint_out    = new (std::nothrow) double[deint]();
    if (!state->time_overlap || !state->scratch_time || !state->acc_re || !state->acc_im ||
        !state->twin_td || !state->twin_re || !state->twin_im || !state->deint_in || !state->deint_out) {
        convolver_destroy(state);
        return nullptr;
    }

    state->kernel = kernel;   // ownership passes to the state

    CONV_LOGI("%s: rate=%d ch=%d block=%d fft=%d P=%d ir_taps=%d room_peak_gain=%.2f dB", who,
              kernel->sample_rate_hz, channel_count, block_size, fft_size,
              kernel->partition_count, kernel->ir_taps, static_cast<double>(kernel->peak_ir_gain_db));

    return state;
}

ConvolverState* convolver_create_from_kernel(ConvKernel* kernel, int fdl_taps) {
    return create_from_kernel_impl(kernel, fdl_taps, kMaxIrTaps, "convolver_create");
}

/** A room kernel's peak gain is measured, not read off its taps: false (the caller frees the kernel) when the measurement cannot run. */
template <typename Sample>
static bool set_room_peak_gain(ConvKernel* kernel, const Sample* ir_data, int ir_taps, int ir_channels, const char* who) {
    double db = 0.0;
    double fraction = 0.0;
    if (!compute_kernel_peak_gain_db(ir_data, static_cast<size_t>(ir_taps), ir_channels, &db, &fraction)) {
        CONV_LOGE("%s: the peak-gain measurement failed", who);
        return false;
    }
    kernel->peak_ir_gain_db = static_cast<float>(db);
    kernel->peak_ir_frequency_fraction = static_cast<float>(fraction);
    return true;
}

ConvolverState* convolver_create_double(int sample_rate_hz,
                                        int channel_count,
                                        int block_size,
                                        const double* ir_data,
                                        int ir_taps,
                                        int ir_channels) {
    ConvKernel* kernel = convolver_prepare_kernel_double(sample_rate_hz, channel_count, block_size, ir_data, ir_taps, ir_channels);
    if (!kernel) return nullptr;
    if (!set_room_peak_gain(kernel, ir_data, ir_taps, ir_channels, "convolver_create")) { convolver_kernel_free(kernel); return nullptr; }
    // The legacy entries (this and convolver_create) are kept frozen as the witnesses of the original geometry: the FDL is sized to the
    // cap (kConvolverMaxIrTaps) at this block, so a kernel of any length up to it can later be committed. Rooms go through convolver_create_room.
    ConvolverState* state = convolver_create_from_kernel(kernel, kMaxIrTaps);
    if (!state) convolver_kernel_free(kernel);
    return state;
}

ConvolverState* convolver_create(int sample_rate_hz,
                                 int channel_count,
                                 int block_size,
                                 const float* ir_data,
                                 int ir_taps,
                                 int ir_channels) {
    ConvKernel* kernel = convolver_prepare_kernel(sample_rate_hz, channel_count, block_size, ir_data, ir_taps, ir_channels);
    if (!kernel) return nullptr;
    if (!set_room_peak_gain(kernel, ir_data, ir_taps, ir_channels, "convolver_create")) { convolver_kernel_free(kernel); return nullptr; }
    ConvolverState* state = convolver_create_from_kernel(kernel, kMaxIrTaps);
    if (!state) convolver_kernel_free(kernel);
    return state;
}

ConvolverState* convolver_create_room_double(int sample_rate_hz,
                                             int channel_count,
                                             int block_size,
                                             const double* ir_data,
                                             int ir_taps,
                                             int ir_channels) {
    ConvKernel* kernel = prepare_kernel_double_gain_impl(sample_rate_hz, channel_count, block_size, ir_data, ir_taps, ir_channels, 1.0, kMaxRoomTaps, "convolver_create_room");
    if (!kernel) return nullptr;
    if (!set_room_peak_gain(kernel, ir_data, ir_taps, ir_channels, "convolver_create_room")) { convolver_kernel_free(kernel); return nullptr; }
    // The room's FDL is sized to its own kernel: a room never commits into a live state (a live IR change builds a fresh one).
    ConvolverState* state = create_from_kernel_impl(kernel, ir_taps, kMaxRoomTaps, "convolver_create_room");
    if (!state) convolver_kernel_free(kernel);
    return state;
}

ConvolverState* convolver_create_room(int sample_rate_hz,
                                      int channel_count,
                                      int block_size,
                                      const float* ir_data,
                                      int ir_taps,
                                      int ir_channels) {
    ConvKernel* kernel = prepare_kernel_impl(sample_rate_hz, channel_count, block_size, ir_data, ir_taps, ir_channels, kMaxRoomTaps, "convolver_create_room");
    if (!kernel) return nullptr;
    if (!set_room_peak_gain(kernel, ir_data, ir_taps, ir_channels, "convolver_create_room")) { convolver_kernel_free(kernel); return nullptr; }
    ConvolverState* state = create_from_kernel_impl(kernel, ir_taps, kMaxRoomTaps, "convolver_create_room");
    if (!state) convolver_kernel_free(kernel);
    return state;
}

void convolver_destroy(ConvolverState* state) {
    if (!state) return;
    convolver_kernel_free(state->kernel);
    delete[] state->fdl_re;
    delete[] state->fdl_im;
    delete[] state->time_overlap;
    delete[] state->scratch_time;
    delete[] state->acc_re;
    delete[] state->acc_im;
    delete[] state->twin_td;
    delete[] state->twin_re;
    delete[] state->twin_im;
    delete[] state->deint_in;
    delete[] state->deint_out;
    delete state->fft;
    delete state->ifft;
    delete state;
}

// ============================================================================
// Kernel commit (the hot swap: O(1), no allocation)
// ============================================================================

int convolver_commit_kernel(ConvolverState* state, ConvKernel* kernel, ConvKernel** out_old) {
    if (!state || !kernel || !out_old || !state->kernel || kernel == state->kernel) return -1;
    // The geometry of the FDL and the overlap must match: the same block (hence the same F, H, L, R) and the same signal channel count; the
    // kernel's own P must fit the ring the FDL was sized for.
    if (kernel->block_size != state->block_size || kernel->channel_count != state->channel_count ||
        kernel->fft_size != state->fft_size) return 1;
    if (kernel->partition_count > state->partition_cap) return 2;
    *out_old = state->kernel;
    state->kernel = kernel;
    return 0;
}

// ============================================================================
// Process
// ============================================================================

/** The forward transform of the F-sample window `td` into the spectrum (xr, xi): the mean of FFT(x) and the conjugate of FFT(reverse x)
 *  (the same spectrum by a different rounding path). One body for the process path and the warm fill, so the two agree bit for bit. */
static void forward_spectrum(ConvolverState* state, const double* td, double* xr, double* xi) {
    const int F = state->fft_size;
    const int H = state->bins;
    state->fft->forward(td, xr, xi);
    double* rv = state->twin_td;
    rv[0] = td[0];
    for (int n = 1; n < F; ++n) rv[n] = td[F - n];
    state->fft->forward(rv, state->twin_re, state->twin_im);
    for (int k = 0; k < H; ++k) {
        xr[k] = 0.5 * (xr[k] + state->twin_re[k]);
        xi[k] = 0.5 * (xi[k] - state->twin_im[k]);
    }
}

/**
 * Process one channel's contribution to the current block.
 *
 * `new_input` is the block_size new samples for this channel (already
 * deinterleaved if the caller handles stereo deinterleave). `output` is
 * where the filtered block_size samples land.
 *
 * Steps:
 *   1. Build the F-sample time-domain window: [overlap[channel] (F - N) | new_input (N)] → scratch_time
 *   2. Save the window's last F - N samples as the next block's overlap[channel]
 *   3. Forward FFT scratch_time → FDL[fdl_head][channel], averaged with the conjugate transform of the reversed window
 *   4. Zero the per-channel accumulator
 *   5. Accumulate cmul across the LIVE KERNEL's partitions: FDL[(head + p R) % S][c] * ir_spectra[p][c], four partitions per tree sweep
 *   6. Inverse FFT the accumulator, keeping the last N samples (the first F - N are the circular-convolution wrap and are never
 *      formed), once, with the compensated inverse
 */
static void process_channel(ConvolverState* state,
                            int c,
                            const double* new_input,
                            double* output) {
    const int N = state->block_size;
    const int F = state->fft_size;
    const int H = state->bins;
    const ConvKernel* kernel = state->kernel;
    const int P = kernel->partition_count;   // the kernel's own P: the loop and the tree never run over the FDL's capacity
    const int ov = F - N;

    // Step 1: [overlap[c] | new_input] → scratch_time
    double* td = state->scratch_time;
    double* overlap = state->time_overlap + static_cast<size_t>(c) * static_cast<size_t>(ov);
    std::memcpy(td,      overlap,   sizeof(double) * static_cast<size_t>(ov));
    std::memcpy(td + ov, new_input, sizeof(double) * static_cast<size_t>(N));

    // Step 2: the next block's overlap is the window's last F - N samples (td + N .. td + F); F - N >= N, so this includes new_input
    std::memcpy(overlap, td + N, sizeof(double) * static_cast<size_t>(ov));

    // Step 3: forward FFT into the FDL slot at fdl_head, this channel
    const size_t head_off = spec_offset(state, state->fdl_head, c);
    double* xr = state->fdl_re + head_off;
    double* xi = state->fdl_im + head_off;
    forward_spectrum(state, td, xr, xi);

    std::memset(state->acc_re, 0, sizeof(double) * static_cast<size_t>(H));
    std::memset(state->acc_im, 0, sizeof(double) * static_cast<size_t>(H));

    // Step 4: partition accumulation, four at a time (tree), then the remainder one by one, in p order
    {
        int p = 0;
        for (; p + kGroup <= P; p += kGroup) {
            Group g;
            for (int j = 0; j < kGroup; ++j) {
                const size_t in_off = spec_offset(state, (state->fdl_head + (p + j) * state->hop) % state->fdl_slots, c);
                const size_t ir_off = ir_offset(kernel, p + j, c);
                g.xr[j] = state->fdl_re + in_off; g.xi[j] = state->fdl_im + in_off;
                g.hr[j] = kernel->ir_re + ir_off;  g.hi[j] = kernel->ir_im + ir_off;
            }
            mac_group(state->acc_re, state->acc_im, g, H);
        }
        for (; p < P; p++) {
            const size_t in_off = spec_offset(state, (state->fdl_head + p * state->hop) % state->fdl_slots, c);
            const size_t ir_off = ir_offset(kernel, p, c);
            mac_partition(state->acc_re, state->acc_im,
                          state->fdl_re + in_off, state->fdl_im + in_off,
                          kernel->ir_re + ir_off, kernel->ir_im + ir_off, H);
        }
    }

    // Step 5: inverse FFT (includes the 1/F normalisation), the last N outputs only; the compensated inverse is used once, with no reversed twin
    state->ifft->inverseRange(state->acc_re, state->acc_im, output, ov, N);
}

/** One block: the float and double entries both widen / copy into deint_in first and read deint_out last. */
static void run_block(ConvolverState* state) {
    const int N = state->block_size;
    const int C = state->channel_count;

    // Process each channel independently. process_channel reads from its input argument and writes to its output argument.
    for (int c = 0; c < C; c++) {
        process_channel(state, c,
                        state->deint_in  + static_cast<size_t>(c) * N,
                        state->deint_out + static_cast<size_t>(c) * N);
    }

    // Decrement fdl_head (mod S) — after both channels have written into
    // the current slot, the slot is considered "full" and we rotate.
    state->fdl_head = (state->fdl_head - 1 + state->fdl_slots) % state->fdl_slots;
}

/** The one body behind both faces: T is float (widen in, cast out) or double (neither). */
template <typename T>
static void process_impl(ConvolverState* state, T* buffer, int frames) {
    if (!state || !buffer) return;
    if (frames != state->block_size) {
        CONV_LOGE("convolver_process: frames=%d mismatches block_size=%d",
                  frames, state->block_size);
        return;
    }

    const int N = state->block_size;
    const int C = state->channel_count;

    if (C == 1) {
        for (int i = 0; i < N; i++) state->deint_in[i] = static_cast<double>(buffer[i]);
    } else {
        // C == 2, interleaved [L, R, L, R, ...]
        for (int i = 0; i < N; i++) {
            state->deint_in[0 * N + i] = static_cast<double>(buffer[2 * i    ]);
            state->deint_in[1 * N + i] = static_cast<double>(buffer[2 * i + 1]);
        }
    }

    run_block(state);

    if (C == 1) {
        for (int i = 0; i < N; i++) buffer[i] = static_cast<T>(state->deint_out[i]);
    } else {
        for (int i = 0; i < N; i++) {
            buffer[2 * i    ] = static_cast<T>(state->deint_out[0 * N + i]);
            buffer[2 * i + 1] = static_cast<T>(state->deint_out[1 * N + i]);
        }
    }
}

void convolver_process(ConvolverState* state, float* buffer, int frames) {
    process_impl<float>(state, buffer, frames);
}

void convolver_process_double(ConvolverState* state, double* buffer, int frames) {
    process_impl<double>(state, buffer, frames);
}

// ============================================================================
// Reset
// ============================================================================

void convolver_reset(ConvolverState* state) {
    if (!state) return;
    const size_t spectra = static_cast<size_t>(state->fdl_slots) * static_cast<size_t>(state->channel_count) * static_cast<size_t>(state->bins);
    std::memset(state->fdl_re, 0, sizeof(double) * spectra);
    std::memset(state->fdl_im, 0, sizeof(double) * spectra);
    std::memset(state->time_overlap, 0,
                sizeof(double) * static_cast<size_t>(state->channel_count) * static_cast<size_t>(state->fft_size - state->block_size));
    state->fdl_head = 0;
    state->warm_cursor = -1;   // a fill in progress is abandoned: the next warm call begins afresh
}

// ============================================================================
// Warm fill from input history (forward transforms only)
// ============================================================================

int convolver_warm_from_history(ConvolverState* state, const float* interleaved, int frames, int max_units) {
    if (!state || !state->kernel) return 0;
    const int N = state->block_size;
    const int F = state->fft_size;
    const int C = state->channel_count;
    const int ov = F - N;
    const bool have = (interleaved != nullptr && frames > 0);
    if (!have) frames = 0;
    if (max_units < 0) max_units = 0;

    if (state->warm_cursor < 0) {   // begin a fill: a clean FDL, overlap and head; the history blocks of age 1 .. B are written below
        convolver_reset(state);
        state->warm_cursor = 0;
        // B = the history blocks the live kernel reads: ages 1 .. (P - 1) R (age 0 is the block the next process call writes)
        state->warm_total = (state->kernel->partition_count - 1) * state->hop;
    }

    // A history block of age a spans the frames [frames - a N, frames - (a - 1) N); its window is the F samples ending where it ends, the
    // very window the process path would have transformed (zero before the start of the history). It lands in slot a: the next process call
    // writes slot 0 (fdl_head is 0 after reset) and reads the age-a spectrum at slot a (a <= B <= S - 1).
    int units = 0;
    while (state->warm_cursor < state->warm_total && units < max_units) {
        const int age = state->warm_cursor + 1;
        const long long end = static_cast<long long>(frames) - static_cast<long long>(age - 1) * N;
        if (end > 0) {
            for (int c = 0; c < C; ++c) {
                double* td = state->scratch_time;
                for (int i = 0; i < F; ++i) {
                    const long long idx = end - F + i;
                    td[i] = (idx >= 0) ? static_cast<double>(interleaved[static_cast<size_t>(idx) * static_cast<size_t>(C) + static_cast<size_t>(c)]) : 0.0;
                }
                const size_t off = spec_offset(state, age % state->fdl_slots, c);
                forward_spectrum(state, td, state->fdl_re + off, state->fdl_im + off);
            }
        }   // end <= 0: the block lies wholly before the history: its spectrum is zero, as reset left it
        ++state->warm_cursor;
        ++units;
    }

    if (state->warm_cursor < state->warm_total) return state->warm_total - state->warm_cursor;

    // Done: the overlap is the history's last F - N samples (zero before its start); the next block starts where the history ends.
    for (int c = 0; c < C; ++c) {
        double* overlap = state->time_overlap + static_cast<size_t>(c) * static_cast<size_t>(ov);
        for (int i = 0; i < ov; ++i) {
            const long long idx = static_cast<long long>(frames) - ov + i;
            overlap[i] = (idx >= 0) ? static_cast<double>(interleaved[static_cast<size_t>(idx) * static_cast<size_t>(C) + static_cast<size_t>(c)]) : 0.0;
        }
    }
    state->fdl_head = 0;
    state->warm_cursor = -1;
    return 0;
}

// ============================================================================
// Diagnostics
// ============================================================================

int convolver_get_partition_count(const ConvolverState* state) {
    return (state && state->kernel) ? state->kernel->partition_count : 0;
}

int convolver_get_ir_taps(const ConvolverState* state) {
    return (state && state->kernel) ? state->kernel->ir_taps : 0;
}

int convolver_get_channel_count(const ConvolverState* state) {
    return state ? state->channel_count : 0;
}

float convolver_get_peak_ir_gain_db(const ConvolverState* state) {
    return (state && state->kernel) ? state->kernel->peak_ir_gain_db : -INFINITY;
}

float convolver_get_peak_ir_frequency_fraction(const ConvolverState* state) {
    return (state && state->kernel) ? state->kernel->peak_ir_frequency_fraction : std::numeric_limits<float>::quiet_NaN();
}

int convolver_kernel_taps(const ConvKernel* kernel) {
    return kernel ? kernel->ir_taps : 0;
}

int convolver_kernel_block(const ConvKernel* kernel) {
    return kernel ? kernel->block_size : 0;
}
