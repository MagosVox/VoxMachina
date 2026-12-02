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

// WavPack 5 block header parser implementation.

#include "wv_block.h"

namespace voxmachina::wavpack {

namespace {

// 4-bit SRATE index → Hz (15 entries; index 15 = non-standard / ID_SAMPLE_RATE).
// Verbatim from libwavpack `common_utils.c` (BSD-3-Clause cross-reference, not vendored).
constexpr uint32_t kSampleRates[15] = {
    6000, 8000, 9600, 11025, 12000, 16000, 22050,
    24000, 32000, 44100, 48000, 64000, 88200, 96000, 192000,
};

} // namespace

ParseResult ParseBlockHeader(const uint8_t* data, std::size_t len, BlockHeader& out) noexcept {
    if (len < kBlockHeaderSize) return ParseResult::kTruncatedHeader;

    const uint32_t magic = ReadU32Le(data);
    if (magic != kBlockMagic) return ParseResult::kMagicMismatch;

    out.ck_size = ReadU32Le(data + 4);
    if (out.ck_size < 24) return ParseResult::kCkSizeOutOfRange;  // body_len = ck_size - 24

    out.version = ReadU16Le(data + 8);
    if (out.version < kMinVersion || out.version > kMaxVersion) {
        return ParseResult::kVersionUnsupported;
    }

    // WavPack 5 File Format Spec §1: total_samples and block_index are 40-bit
    // fields. bytes 10-11 are the high bytes of these two fields — byte 10 is
    // block_index's bits 32-39, byte 11 is total_samples' bits 32-39 — NOT a
    // "track_no"/"index_no" annotation pair. (Confirmed against a WavPack 5.9.0
    // reference-encoder header dump — see wv_block.h.)
    //
    // The sentinel for "unknown/streaming length" is defined on the LOW 32
    // bits of total_samples only (spec §2.0: "lower 32 bits all set"). We
    // preserve that by reading the low 32 bits first and keeping the
    // combination arithmetic separate from any sentinel comparison — callers
    // must mask (& 0xFFFFFFFFULL) before testing for the sentinel; this
    // function does not perform that comparison itself.
    const uint32_t total_samples_lo = ReadU32Le(data + 12);
    const uint32_t block_index_lo   = ReadU32Le(data + 16);
    out.total_samples = (static_cast<uint64_t>(data[11]) << 32) | total_samples_lo;
    out.block_index   = (static_cast<uint64_t>(data[10]) << 32) | block_index_lo;

    out.block_samples = ReadU32Le(data + 20);
    out.flags         = ReadU32Le(data + 24);
    out.crc           = ReadU32Le(data + 28);

    // A block may declare both kFlagHybrid and kFlagDsd; no known encoder emits
    // it, but a hostile or future file carrying it must be refused rather than
    // silently handed to a decoder that assumes lossless-only DSD blocks.
    if ((out.flags & kFlagDsd) != 0 && (out.flags & kFlagHybrid) != 0) {
        return ParseResult::kUnsupportedFlags;
    }

    return ParseResult::kOk;
}

uint32_t DecodeSrateField(uint32_t flags) noexcept {
    const uint32_t idx = (flags & kFlagSrateMask) >> kSrateLsb;
    if (idx == 0xF) return 0;  // non-standard sentinel — caller resolves via sub-block
    return kSampleRates[idx];
}

} // namespace voxmachina::wavpack
