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

#pragma once

#include <cstdint>

/**
 * Single-precision real FFT engine for the Sacred Imprint convolver.
 *
 * First-principles, NEON-tuned on ARM64, canonical output layout. Built hand-
 * in-hand with the correctness harness in spikes/fft_real_spike.cpp, which
 * validates it against a double-precision reference: the resampler cascade's own
 * real FFT, resampler_fft::RealFft (built into the Debug fft_spike beside this
 * engine; this engine is the convolver's).
 *
 * Doctrine:
 *   - WE design the layout, so there is no layout mystery.
 *   - WE own every line, matching the rest of Vox's signal-chain doctrine
 *     (the resampler cascade, EQ biquads, DSD decimator, USB iso
 *     transport are all first-principles).
 *   - Hot-path single-precision; init-time coefficient generation in double
 *     precision (twiddles computed in double, stored as float32).
 *
 * Canonical output layout of rfft_forward(N):
 *   out[0]   = real(DC bin),      out[1]   = 0.0f              (DC, imag always 0)
 *   out[2]   = real(bin 1),       out[3]   = imag(bin 1)
 *   out[4]   = real(bin 2),       out[5]   = imag(bin 2)
 *   ...
 *   out[N]   = real(bin N/2),     out[N+1] = 0.0f              (Nyquist, imag always 0)
 *
 * So rfft_forward writes N+2 floats total (N/2+1 complex bins, interleaved
 * real/imag). This is the standard "canonical" interleaved real/imag layout
 * that DSP textbooks use. Unlike PFFFT's SIMD-friendly opaque ordering, this
 * is directly usable by frequency-domain code without any layout puzzle.
 *
 * rfft_inverse consumes the same N+2-float layout and writes N real samples,
 * with a 1/N normalization folded in so that
 *     rfft_inverse(rfft_forward(x)) == x  (within float epsilon, after /N)
 *
 * rfft_cmul_accumulate performs an element-wise frequency-domain complex
 * multiply-accumulate on two spectra in canonical layout and a canonical
 * layout accumulator:
 *     acc[k] += a[k] * b[k]   for k in [0, N/2]
 * where each "k" is a complex number (two adjacent floats). This is the hot
 * primitive the partitioned convolver uses to accumulate partition
 * spectra into the output FDL slot.
 */

struct RealFftSetup;  // opaque, defined in fft_real.cpp

/**
 * Allocate and precompute an FFT setup for transform length n.
 *
 * @param n  transform length; must be a power of 2 and n >= 32. Sacred Imprint
 *           will use n = 2048 (fft_size = 2 * block_size for overlap-save).
 * @return   pointer to the allocated setup, or nullptr on invalid n or OOM
 */
RealFftSetup* rfft_setup_create(int n);

/**
 * Release an FFT setup.
 */
void rfft_setup_destroy(RealFftSetup* setup);

/**
 * Forward real FFT.
 *
 * @param setup  setup returned by rfft_setup_create
 * @param in     N real input samples (N = setup->n)
 * @param out    N+2 output floats in canonical interleaved real/imag layout
 *               (N/2+1 complex bins; DC at out[0..1], Nyquist at out[N..N+1],
 *                both with imag = 0)
 *
 * in and out must not alias.
 */
void rfft_forward(const RealFftSetup* setup, const float* in, float* out);

/**
 * Inverse real FFT (includes 1/N normalization).
 *
 * @param setup  setup returned by rfft_setup_create
 * @param in     N+2 input floats in canonical interleaved real/imag layout
 * @param out    N real output samples
 *
 * in and out must not alias.
 */
void rfft_inverse(const RealFftSetup* setup, const float* in, float* out);

/**
 * Frequency-domain complex multiply-accumulate.
 *
 *     acc[k] += a[k] * b[k]   for each complex bin k in [0, N/2]
 *
 * Operates on canonical interleaved real/imag layouts. Each of a, b, and acc
 * is an N+2-float buffer holding N/2+1 complex bins. The DC and Nyquist bins
 * have imag = 0, which the multiply step handles naturally (0 * anything = 0).
 *
 * @param setup  setup returned by rfft_setup_create
 * @param a      first operand spectrum (N+2 floats, canonical layout)
 * @param b      second operand spectrum (N+2 floats, canonical layout)
 * @param acc    accumulator (N+2 floats, canonical layout) — modified in-place
 *
 * acc may alias neither a nor b.
 */
void rfft_cmul_accumulate(const RealFftSetup* setup,
                          const float* a,
                          const float* b,
                          float* acc);

/**
 * Introspection: return the transform length n for a given setup.
 * Useful for the correctness harness and future convolver state management.
 */
int rfft_setup_n(const RealFftSetup* setup);
