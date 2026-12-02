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

// WavPack 5 block parser + metadata sub-block walker. Clean-room from the
// WavPack 5 File Format Specification §1–§5, cross-referenced against libwavpack
// (BSD-3-Clause, read-only). No vendored source.
//
// Single-translation-unit, C++20, no exceptions on the hot path.

#pragma once

#include <cstddef>
#include <cstdint>

namespace voxmachina::wavpack {

// ── Block header layout (32 bytes, little-endian) per spec §1 ──────────────
constexpr uint32_t kBlockMagic = 0x6B707677U; // "wvpk" LE
constexpr int kBlockHeaderSize = 32;

// Lawful version range per spec §2.0. Empirically confirmed against a
// WavPack 5.9.0 reference-encoder block header:
// a plain stereo PCM encode and a real DSD-carrying .wv both
// stamp version = 0x0410 at header bytes 8-9. The floor (0x0402) is the
// spec's stated minimum for the 40-bit block_index/total_samples extension
// this parser depends on; anything below it cannot be trusted to carry
// those high bytes meaningfully. Anything above the ceiling (0x0410) is a
// format revision this parser has not been proven against and must refuse
// rather than silently misparse.
constexpr uint16_t kMinVersion = 0x0402U;
constexpr uint16_t kMaxVersion = 0x0410U;

// Flag bits per WavPack 5 spec §6 + libwavpack `wavpack.h` cross-reference.
constexpr uint32_t kFlagBytesStored   = 0x00000003U; // bits 0–1: bytes/sample − 1
constexpr uint32_t kFlagMono          = 0x00000004U; // bit 2
constexpr uint32_t kFlagHybrid        = 0x00000008U; // bit 3
constexpr uint32_t kFlagJointStereo   = 0x00000010U; // bit 4
constexpr uint32_t kFlagCrossDecorr   = 0x00000020U; // bit 5
constexpr uint32_t kFlagHybridShape   = 0x00000040U; // bit 6
constexpr uint32_t kFlagFloat         = 0x00000080U; // bit 7
constexpr uint32_t kFlagInt32         = 0x00000100U; // bit 8
constexpr uint32_t kFlagHybridBitrate = 0x00000200U; // bit 9
constexpr uint32_t kFlagHybridBalance = 0x00000400U; // bit 10
constexpr uint32_t kFlagInitialBlock  = 0x00000800U; // bit 11
constexpr uint32_t kFlagFinalBlock    = 0x00001000U; // bit 12
constexpr int      kSrateLsb          = 23;
constexpr uint32_t kFlagSrateMask     = 0x0FU << kSrateLsb;
constexpr uint32_t kFlagFalseStereo   = 0x40000000U; // bit 30
constexpr uint32_t kFlagDsd           = 0x80000000U; // bit 31

// ── Metadata sub-block id-byte flags per spec §4 ──────────────────────────
//
// The function id is a flat
// 6-bit space (mask 0x3F) — bit 5 (0x20) is NOT an independent "this
// sub-block is optional" modifier layered on top of a 5-bit code; it is the
// high bit of the id itself, and specific bit patterns are assigned distinct
// meanings that differ only in that bit (e.g. 0x27 = ID_SAMPLE_RATE vs
// 0x07 = ID_SHAPING_WEIGHTS — two unrelated functions). A 5-bit mask (0x1F) would
// strip bit 5 out of every function id before comparison, so any sub-block encoded
// as (base | 0x20) would collide with its base-only sibling.
//
// Empirically confirmed: encoding a WAV at a non-table sample
// rate (176400 Hz, forcing the SRATE=15 sentinel) produced a real ID_SAMPLE_RATE
// sub-block with id byte 0x67 = (kIdOddSize | 0x27); masking with 0x3F yields
// 0x27 exactly, and its 3-byte payload decoded to 176400 — the same value
// encoded. Every other sub-block observed in that same file (id bytes 0x21,
// 0x25, 0x28/0x68, 0x2A, 0x2F) likewise carries bit 5 as part of a distinct
// 6-bit identity, not as a orthogonal modifier.
//
// SubBlockView::optional is an independent bitwise read of id_byte, not derived from
// `fn`; it is simply redundant with bit 5 of function_id. kFnDsdBlock (0x0E) and
// kFnChannelInfo (0x0D) never carry bit 5 set in observed output.
constexpr uint8_t kIdMask          = 0x3FU; // bits 0–5: function id (6-bit, spec §4)
constexpr uint8_t kIdOptionalData  = 0x20U; // bit 5 — folded into kIdMask; retained
                                             // only as the documented name for that bit
constexpr uint8_t kIdOddSize       = 0x40U; // bit 6
constexpr uint8_t kIdLargeBlock    = 0x80U; // bit 7

// Function ids relevant to the DSD decode path (6-bit, spec §4).
constexpr uint8_t kFnDsdBlock      = 0x0EU;
constexpr uint8_t kFnChannelInfo   = 0x0DU;
constexpr uint8_t kFnSampleRate    = 0x27U; // ID_SAMPLE_RATE's true 6-bit id;
                                             // 0x07 alone is ID_SHAPING_WEIGHTS,
                                             // a different function

// Two more sub-block functions relevant to speaker layout. Neither has a byte layout
// the spec defines — the ids themselves are the only part confirmed against
// reference-encoder output. kFnNewConfigBlock was empty in every PCM/WAV-sourced
// measurement (including a deliberately SCRAMBLED --channel-order encode), but carries
// a fixed 2-byte, non-reorder-related payload on DSF-sourced files (verified directly
// against the real mc51.wv fixture; see wv_file_engine.cpp's kFnNewConfigBlock
// handling for the length-gate this forced).
constexpr uint8_t kFnNewConfigBlock    = 0x2AU; // ID_NEW_CONFIG_BLOCK — reorder array, if any
constexpr uint8_t kFnChannelIdentities = 0x2BU; // ID_CHANNEL_IDENTITIES — one byte per channel

// Parsed 32-byte block header.
//
// total_samples and block_index are 40-bit fields in the WavPack 5 file format, not
// 32-bit. Bytes 10-11 of the 32-byte header are NOT a "track_no / index_no"
// annotation pair; they are the high bytes of these two fields:
// byte 10 = block_index's bits 32-39, byte 11 = total_samples's bits 32-39.
// Bytes 12-15 carry total_samples' low 32 bits; bytes 16-19 carry
// block_index's low 32 bits.
//
// Empirically confirmed (WavPack 5.9.0 reference encoder):
// encoding a 10-block stereo file and dumping every header showed
// total_samples constant at bytes 12-15 across all 10 blocks (matching the
// file-wide sample count) while block_index at bytes 16-19 incremented by
// each block's block_samples — i.e. exactly the roles the spec assigns, with
// bytes 10-11 reading 0 throughout (consistent with both fields fitting in
// 32 bits in that fixture, so this run does not by itself disambiguate which
// of bytes 10/11 belongs to which field — that assignment is taken from the
// spec's own layout, not inferred from this fixture).
//
// Sentinel: §2.0 reserves "total_samples low 32 bits all set" (0xFFFFFFFF)
// as the unknown-length/streaming marker. That comparison is on the LOW
// 32 bits only and must never become a 40-bit comparison.
struct BlockHeader {
    uint32_t ck_size;          // (block size − 8)
    uint16_t version;
    uint64_t total_samples;    // 40-bit per WavPack 5 spec §1: (byte[11] << 32) | LE32(bytes 12-15).
                               // Sentinel (unknown length) is "low 32 bits == 0xFFFFFFFF" —
                               // callers must mask (& 0xFFFFFFFFULL) before comparing to it.
    uint64_t block_index;      // 40-bit per WavPack 5 spec §1: (byte[10] << 32) | LE32(bytes 16-19).
    uint32_t block_samples;
    uint32_t flags;
    uint32_t crc;
};

// Lightweight metadata sub-block view. `data` points into the parent block body;
// lifetime is bounded by the BlockBody buffer the parser owns.
struct SubBlockView {
    uint8_t  function_id;        // 6-bit function id (kIdMask of id byte, spec §4)
    bool     optional;           // ID_OPTIONAL_DATA bit — same bit as function_id's
                                  // bit 5; retained for callers that want it named
    bool     large;              // ID_LARGE_BLOCK bit
    bool     odd;                // ID_ODD_SIZE bit — size×2 carried one pad byte
    const uint8_t* data;
    uint32_t data_len;           // bytes, after subtracting ID_ODD_SIZE pad
};

// Result codes for parser entry points. Truth-bearing — every non-OK is a typed
// failure with a specific cause; the JNI bridge maps to typed Java exceptions
// (no silent partial output).
enum class ParseResult : int32_t {
    kOk                  = 0,
    kMagicMismatch       = 1,   // first 4 bytes != "wvpk"
    kTruncatedHeader     = 2,
    kTruncatedBody       = 3,
    kInvalidSubBlock     = 4,   // sub-block size overruns block remainder
    kCkSizeOutOfRange    = 5,
    kCrcMismatch         = 6,   // reserved — CRC validation is optional
    // Returned by ParseBlockHeader below. The format permits
    // hybrid+DSD (kFlagHybrid set alongside kFlagDsd); no known encoder
    // (including the reference encoder) produces it, but a hostile or
    // future-encoder file carrying it must be refused, not silently
    // processed by a decoder that assumes lossless-only DSD blocks.
    kUnsupportedFlags    = 7,
    kEof                 = 8,
    // Version outside the spec §2.0 range [kMinVersion, kMaxVersion].
    kVersionUnsupported  = 9,
};

// Parse 32-byte block header from `data` (must point to ≥ 32 bytes). Populates
// `out` with the parsed fields. Returns kOk on success, otherwise a specific
// error code. Does NOT validate `ck_size` against any outer file constraint —
// that's the walker's job.
ParseResult ParseBlockHeader(const uint8_t* data, std::size_t len, BlockHeader& out) noexcept;

// Walk the metadata sub-block table that begins immediately after the 32-byte
// block header and runs for `body_len = ck_size − 24` bytes. The visitor is
// called once per sub-block in order; if it returns false, the walk stops with
// kOk. If a sub-block declares a size exceeding the body, the walk halts with
// kInvalidSubBlock. Bounded by `body_len`; never reads past it.
//
// Visitor signature: bool(const SubBlockView&). Templated to keep zero-overhead.
template <class V>
ParseResult WalkSubBlocks(const uint8_t* body, uint32_t body_len, V&& visit) noexcept {
    uint32_t off = 0;
    while (off < body_len) {
        // The while condition `off < body_len` already guarantees off + 1 <= body_len
        // (unsigned arithmetic), so the id_byte read at body[off++] is in bounds.
        // The reachable truncation guards are below: at the +3 size-word read for
        // large blocks (line below), the +1 size-word read for small blocks, and
        // the raw_bytes-fits check after size_words is parsed.
        const uint8_t id_byte = body[off++];
        const bool large = (id_byte & kIdLargeBlock) != 0;
        const bool odd   = (id_byte & kIdOddSize) != 0;
        const bool opt   = (id_byte & kIdOptionalData) != 0;
        const uint8_t fn = static_cast<uint8_t>(id_byte & kIdMask);

        uint32_t size_words = 0;
        if (large) {
            if (off + 3 > body_len) return ParseResult::kInvalidSubBlock;
            size_words = static_cast<uint32_t>(body[off])
                       | (static_cast<uint32_t>(body[off + 1]) << 8)
                       | (static_cast<uint32_t>(body[off + 2]) << 16);
            off += 3;
        } else {
            if (off + 1 > body_len) return ParseResult::kInvalidSubBlock;
            size_words = body[off++];
        }
        const uint32_t raw_bytes = size_words * 2u;
        if (raw_bytes < (odd ? 1u : 0u)) return ParseResult::kInvalidSubBlock;
        const uint32_t data_len = raw_bytes - (odd ? 1u : 0u);
        if (off > body_len || raw_bytes > body_len - off) {
            return ParseResult::kInvalidSubBlock;
        }
        SubBlockView v{fn, opt, large, odd, body + off, data_len};
        if (!visit(v)) {
            return ParseResult::kOk;
        }
        off += raw_bytes;
    }
    return ParseResult::kOk;
}

// Decode the SRATE field of a flag word to Hz, or 0 when the index is the
// non-standard sentinel (15). Caller must look up the ID_SAMPLE_RATE
// sub-block when 0 is returned.
uint32_t DecodeSrateField(uint32_t flags) noexcept;

// LE int read helpers — bounds-checked at call sites.
inline uint32_t ReadU32Le(const uint8_t* p) noexcept {
    return static_cast<uint32_t>(p[0])
         | (static_cast<uint32_t>(p[1]) << 8)
         | (static_cast<uint32_t>(p[2]) << 16)
         | (static_cast<uint32_t>(p[3]) << 24);
}
inline uint16_t ReadU16Le(const uint8_t* p) noexcept {
    return static_cast<uint16_t>(p[0])
         | static_cast<uint16_t>(static_cast<uint16_t>(p[1]) << 8);
}

} // namespace voxmachina::wavpack
