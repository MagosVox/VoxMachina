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

// MSB-first bit reader over a contiguous, externally-owned byte buffer.
// Authored from ISO/IEC 14496-3 Subpart 10 §10.3.5 (DSD bit order),
// §10.4.1 (BsMsbf), §10.4.4 (UiMsbf): all multi-bit fields are read MSB-first
// from the byte stream, the first sampled bit of a byte residing at the MSB.
//
// Design notes:
//   - cannot under-read. Calling ReadBit / ReadBits past end-of-buffer
//     sets `exhausted` and returns 0 — never reads outside the buffer.
//   - zero allocation. State is fixed-size POD. The buffer is owned by
//     the caller; this class only borrows.
//
// Scope: wholly originated from the spec text. No libdstdec or FFmpeg structure
// was lifted. MSB-first packing is universal; the loop shape is the
// obvious shape for an MSB-first bit reader and is not derivative.
//
// No JNI surface. No Android dependency. Pure C++20.

#pragma once

#include <cstddef>
#include <cstdint>

namespace voxmachina::dsd::dst {

// Reads up to 32 bits at a time from a byte stream, most-significant bit
// first. The reader is non-owning — `buf` must outlive the reader.
//
// Internal state:
//   - byte_pos_      : index of the *next* byte that will be touched
//   - bit_in_byte_   : 0..7, count of bits already consumed from buf[byte_pos_]
//                      (0 means none consumed yet, 8 means roll to next byte
//                       — normalised to 0 + byte_pos_++ at end of each op)
//   - exhausted_     : sticky flag set once any read would cross end_byte_
//
// After `exhausted_` becomes true, all subsequent reads return 0. Callers
// MUST check `exhausted()` after the read to distinguish a legitimate zero
// payload from an under-read.
class BitReader {
public:
    constexpr BitReader() noexcept = default;

    // `data`/`size` is the byte window the reader operates over. `size == 0`
    // is legal and immediately exhausted.
    BitReader(const uint8_t* data, std::size_t size) noexcept
        : data_(data), end_byte_(size), byte_pos_(0), bit_in_byte_(0),
          exhausted_(size == 0) {}

    void Reset(const uint8_t* data, std::size_t size) noexcept {
        data_ = data;
        end_byte_ = size;
        byte_pos_ = 0;
        bit_in_byte_ = 0;
        exhausted_ = (size == 0);
    }

    // Reads one bit MSB-first. Returns 0 if exhausted.
    //
    // EOF discipline: when the final bit of the final byte has just been
    // consumed (`byte_pos_ == end_byte_` after increment), we set
    // `exhausted_` immediately. Without this, a subsequent ReadBit() would
    // pass the `if (exhausted_)` guard and dereference `data_[end_byte_]`,
    // which is one byte past the buffer — a heap-buffer-overflow under
    // ASAN.
    inline uint32_t ReadBit() noexcept {
        if (exhausted_) return 0;
        const uint32_t bit = (data_[byte_pos_] >> (7u - bit_in_byte_)) & 0x1u;
        if (++bit_in_byte_ == 8u) {
            bit_in_byte_ = 0;
            ++byte_pos_;
            if (byte_pos_ >= end_byte_) {
                // Final bit of buffer just consumed; arm the sticky flag so
                // the next ReadBit() returns 0 without out-of-bounds access.
                exhausted_ = true;
            }
        }
        return bit;
    }

    // Reads `n` bits (1..32) MSB-first into a uint32_t. If the read would
    // cross end-of-buffer, returns 0 and sets `exhausted_`.
    inline uint32_t ReadBits(unsigned n) noexcept {
        // Defensive: zero-width read returns 0 cleanly.
        if (n == 0) return 0;
        // Up-front capacity check avoids loop-internal branching and keeps
        // the under-read invariant crisp.
        if (exhausted_ || !HasBits(n)) {
            exhausted_ = true;
            return 0;
        }
        uint32_t v = 0;
        for (unsigned i = 0; i < n; ++i) {
            const uint32_t b = (data_[byte_pos_] >> (7u - bit_in_byte_)) & 0x1u;
            v = (v << 1) | b;
            if (++bit_in_byte_ == 8u) {
                bit_in_byte_ = 0;
                ++byte_pos_;
            }
        }
        return v;
    }

    // Returns true iff at least `n` further bits remain unread.
    inline bool HasBits(unsigned n) const noexcept {
        if (exhausted_) return false;
        const std::size_t remaining_bits =
            (end_byte_ - byte_pos_) * 8u - bit_in_byte_;
        return remaining_bits >= n;
    }

    // Bits remaining in the buffer (clamped at 0 once exhausted).
    inline std::size_t BitsRemaining() const noexcept {
        if (exhausted_ || byte_pos_ >= end_byte_) return 0;
        return (end_byte_ - byte_pos_) * 8u - bit_in_byte_;
    }

    // Byte-align: skips 0..7 bits so the next read begins on a byte boundary.
    // Uses `>=` to fire exhaustion on the exact-fit boundary (we have just
    // advanced past the last byte), symmetric with ReadBit's EOF handling.
    //
    // The no-op path (bit_in_byte_ == 0) also re-checks exhaustion, so a caller
    // invoking when byte_pos_ == end_byte_ && bit_in_byte_ == 0 arms the sticky flag
    // immediately rather than waiting for the next ReadBit() to do so.
    inline void AlignToByte() noexcept {
        if (bit_in_byte_ != 0) {
            bit_in_byte_ = 0;
            ++byte_pos_;
        }
        if (byte_pos_ >= end_byte_) exhausted_ = true;
    }

    inline bool exhausted() const noexcept { return exhausted_; }

    // Current position, in bits, from the start of the buffer. Useful for
    // tests that want to assert "we consumed exactly N bits".
    inline std::size_t BitPosition() const noexcept {
        return byte_pos_ * 8u + bit_in_byte_;
    }

private:
    const uint8_t* data_ = nullptr;
    std::size_t end_byte_ = 0;
    std::size_t byte_pos_ = 0;
    unsigned bit_in_byte_ = 0;  // 0..7
    bool exhausted_ = true;
};

} // namespace voxmachina::dsd::dst
