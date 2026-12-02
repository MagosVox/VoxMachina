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

// WavPack range-coder bitstream reader.
// Used by both DSD FAST (Mode 1) and DSD HIGH (Mode 3) decoders. Clean-room from
// WavPack 5 spec §5 + libwavpack unpack_dsd.c reference (BSD-3-Clause, read-only).

#pragma once

#include <cstdint>
#include <cstddef>

namespace voxmachina::wavpack {

// 32-bit range coder state shared across FAST and HIGH DSD decoders.
// Big-endian byte feed: successive bytes shift into the LSB of `value`.
// Normalization fires whenever the top byte of `(low ^ high)` is zero.
struct RangeCoder {
    uint32_t low;     // window lower bound, init 0
    uint32_t high;    // window upper bound, init 0xFFFFFFFF
    uint32_t value;   // current symbol value, seeded from 4 input bytes
    const uint8_t* ptr;   // points one past the most recently consumed byte
    const uint8_t* end;   // hard end of the compressed body
    bool exhausted;       // true once `ptr` would advance past `end`

    // Seed the decoder by consuming 4 leading bytes from [`ptr`, `end`).
    // Sets `exhausted` if fewer than 4 bytes are available; caller MUST check.
    void Init(const uint8_t* p, const uint8_t* e) noexcept;

    // Renormalize: while top bytes of low/high are equal, shift them out and
    // pull one new byte into `value`. Sets `exhausted` if `ptr >= end` during
    // refill — caller should treat exhausted state as EOF.
    inline void Normalize() noexcept {
        while (((low ^ high) & 0xFF000000u) == 0u) {
            if (ptr >= end) {
                exhausted = true;
                // Don't keep refilling past EOF; freeze state so the decoder
                // produces a deterministic last-block trailing output.
                return;
            }
            value = (value << 8) | *ptr++;
            high  = (high << 8) | 0xFFu;
            low <<= 8;
        }
    }

    // Refill helper for the "mult == 0" underflow case in FAST mode: reseed
    // the window and read 4 more bytes. Mirrors libwavpack's recovery shape.
    void Refill() noexcept;
};

} // namespace voxmachina::wavpack
