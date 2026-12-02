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

// Arithmetic decoder out-of-line definitions.

#include "dst_arith_decoder.h"

namespace voxmachina::dsd::dst {

void ArithDecoder::Init(BitReader* reader) noexcept {
    reader_ = reader;
    // Spec Figure 10.9:
    //   A = '1111 1111 1111' (= 0xFFF, 12-bit max)
    //   C = '0000 0000 0000'
    //   for i in 0..12 : C = (C << 1) | next_bit  (13 iterations)
    // The first bit shifted in is later overwritten by subsequent shifts,
    // which the spec notes is intentional because it is always 0.
    //
    // Reserved-zero validity gate (FFmpeg `libavcodec/dstdec.c:312-315`, read-only cross-reference,
    // no code derived):
    // FFmpeg treats a non-zero leading A_Data bit as AVERROR_INVALIDDATA;
    // we do the same. We read the leading bit AS a discrete validity
    // check, then read 12 more bits into C_. The spec's "first bit is
    // always 0" convention thus becomes an enforced gate rather than a
    // silently-overwritten side-effect: corrupt streams reject loud via
    // reserved_nonzero() instead of absorbing the bad bit.
    A_ = 0xFFFu;
    C_ = 0u;
    reserved_nonzero_ = false;
    const uint32_t leading = reader_->ReadBit();
    if (leading != 0u) {
        reserved_nonzero_ = true;
        // Continue initialization deterministically so the decoder is in a
        // usable POD state even on rejection; callers gate on the flag.
    }
    for (unsigned i = 0; i < 12u; ++i) {
        C_ = (C_ << 1) | reader_->ReadBit();
    }
    // Mask to 12 bits — defensive; 12 shifts of single-bit input stay in
    // range, but the explicit mask preserves the spec's modular arithmetic.
    C_ &= 0xFFFu;
}

} // namespace voxmachina::dsd::dst
