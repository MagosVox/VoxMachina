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
 * The two-lane float64 vocabulary of the equalizer and convolver kernels: v2d, vfma and cmulRe/cmulIm (scalar and vector).
 * Consumed by eq_processor.cpp and convolver.cpp.
 *
 * THIS IS A COPY of the resampler's spelled idiom, deliberately NOT shared: resampler_cascade.cpp:69-84 (v2d, vfma, the scalar and
 * vector cmulRe/cmulIm) and resampler_fft.cpp:53-75 (v2d, vfma, the vector cmulRe/cmulIm). The resampler's frozen strict verdicts
 * are keyed to the bytes of resampler_*.{cpp,h}, so no resampler file may change.
 * The copies must stay identical in SEMANTICS with the resampler's: same operations, same operand order, one rounding per fma.
 *
 * NUMERIC CONTRACT: every including translation unit is compiled with -ffp-contract=off -fno-fast-math (CMake flag site
 * RESAMPLER_CASCADE_COMPILE_OPTIONS) and carries `#pragma clang fp contract(off)`; every fused multiply-add is SPELLED (std::fma
 * scalar, vfma two-lane), never left to the compiler. Every vector operation is elementwise, so a vector loop and its scalar
 * spelling are bit-identical.
 */
#pragma once

#include <cmath>

#if defined(__FAST_MATH__)
#error "deep_simd.h is byte-pinned (F-RS-I): build with -ffp-contract=off -fno-fast-math, never -ffast-math"
#endif

namespace voxmachina::deep_simd {

// Two-lane double vectors (GCC/clang vector extension: float64x2 NEON on arm64, SSE2 on the host). Every operation is
// elementwise, so a vector loop and its scalar spelling are bit-identical under -ffp-contract=off.
typedef double v2d __attribute__((vector_size(16)));
// Never contracted; host == device == scalar == vector. The means: fused multiply-adds are spelled -- vfma is std::fma lane by lane (a * b + c, one
// rounding), so a kernel written with std::fma in the scalar build and vfma in the vector build keeps the two bit-identical.
inline v2d vfma(v2d a, v2d b, v2d c) {
#if defined(__clang__)
    return __builtin_elementwise_fma(a, b, c);
#else
    return v2d{std::fma(a[0], b[0], c[0]), std::fma(a[1], b[1], c[1])};
#endif
}
// The complex product (ar + i ai)(br + i bi), each part one fused multiply-add on the rounded first product:
// re = fma(-ai, bi, ar br), im = fma(ai, br, ar bi). ONE spelling for the vector lanes and the scalar bins.
inline double cmulRe(double ar, double ai, double br, double bi) { return std::fma(-ai, bi, ar * br); }
inline double cmulIm(double ar, double ai, double br, double bi) { return std::fma(ai, br, ar * bi); }
inline v2d cmulRe(v2d ar, v2d ai, v2d br, v2d bi) { return vfma(-ai, bi, ar * br); }
inline v2d cmulIm(v2d ar, v2d ai, v2d br, v2d bi) { return vfma(ai, br, ar * bi); }

}  // namespace voxmachina::deep_simd
