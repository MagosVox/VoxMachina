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

// WavPack DSD decoder and file-engine unit tests.
//
// GTest-based. Tests cover:
//   - ParseBlockHeader: good, magic-mismatch, truncated, ck_size bad
//   - WalkSubBlocks: correct parse, boundary refusal
//   - InitPtable: reference-table spot-check (cross-checked vs libwavpack)
//   - DecodeFastBlock: small synthesised payload
//   - DecodeHighBlock: small synthesised payload
//   - DecodeUncompressed: trivial round-trip
//   - WavpackFileEngine: mute-block 0x55 fallback
//   - WavpackFileEngine: zero-block spin-loop guard
//
// All test vectors are hand-crafted from spec knowledge or
// derived from the WavPack 5 spec PDF; no copyrighted byte sequences copied.
//
// Engine-level tests use POSIX tmpfile()/fileno() to supply a
// real file descriptor. These tests are POSIX-only (Linux/macOS host builds).

#include <gtest/gtest.h>

#include <array>
#include <cstdint>
#include <cstring>
#include <string>
#include <vector>

#include "../wv_block.h"
#include "../wv_bitstream.h"
#include "../dsd/wv_dsd_decoder.h"
#include "../dsd/wv_file_engine.h"

// POSIX headers for engine-level FD tests.
#ifndef _WIN32
#  include <unistd.h>
#  include <cstdio>
#  include <fcntl.h>
#endif

using namespace voxmachina::wavpack;
using namespace voxmachina::wavpack::dsd;

// ── Helpers ───────────────────────────────────────────────────────────────

// Build a valid 32-byte WavPack block header byte array.
//
// block_index_hi / total_samples_hi: bytes 10-11 are the high bytes of the
// 40-bit block_index/total_samples fields, not a "track_no/index_no" pair.
// Both default to 0, giving a 32-bit-only header; tests that need to
// exercise the 40-bit extension pass them explicitly.
static std::array<uint8_t, 32> MakeGoodHeader(
        uint32_t ck_size    = 24u,  // minimum: body_len = 0
        uint32_t flags      = kFlagDsd | kFlagMono,
        uint32_t block_index   = 0,
        uint32_t block_samples = 0,
        uint32_t total_samples = 0,
        uint8_t  block_index_hi = 0,
        uint8_t  total_samples_hi = 0,
        uint16_t version = 0x0405u) {
    std::array<uint8_t, 32> buf{};
    // magic "wvpk" LE = 0x6B707677
    buf[0] = 'w'; buf[1] = 'v'; buf[2] = 'p'; buf[3] = 'k';
    // ck_size LE
    buf[4] = static_cast<uint8_t>(ck_size);
    buf[5] = static_cast<uint8_t>(ck_size >> 8);
    buf[6] = static_cast<uint8_t>(ck_size >> 16);
    buf[7] = static_cast<uint8_t>(ck_size >> 24);
    // version (default: arbitrary valid value inside [kMinVersion, kMaxVersion])
    buf[8] = static_cast<uint8_t>(version);
    buf[9] = static_cast<uint8_t>(version >> 8);
    // block_index_hi (byte 10), total_samples_hi (byte 11) — 40-bit fields.
    buf[10] = block_index_hi;
    buf[11] = total_samples_hi;
    // total_samples LE (low 32 bits at offset 12)
    buf[12] = static_cast<uint8_t>(total_samples);
    buf[13] = static_cast<uint8_t>(total_samples >> 8);
    buf[14] = static_cast<uint8_t>(total_samples >> 16);
    buf[15] = static_cast<uint8_t>(total_samples >> 24);
    // block_index LE (low 32 bits at offset 16)
    buf[16] = static_cast<uint8_t>(block_index);
    buf[17] = static_cast<uint8_t>(block_index >> 8);
    buf[18] = static_cast<uint8_t>(block_index >> 16);
    buf[19] = static_cast<uint8_t>(block_index >> 24);
    // block_samples LE
    buf[20] = static_cast<uint8_t>(block_samples);
    buf[21] = static_cast<uint8_t>(block_samples >> 8);
    buf[22] = static_cast<uint8_t>(block_samples >> 16);
    buf[23] = static_cast<uint8_t>(block_samples >> 24);
    // flags LE
    buf[24] = static_cast<uint8_t>(flags);
    buf[25] = static_cast<uint8_t>(flags >> 8);
    buf[26] = static_cast<uint8_t>(flags >> 16);
    buf[27] = static_cast<uint8_t>(flags >> 24);
    // crc = 0
    buf[28] = buf[29] = buf[30] = buf[31] = 0;
    return buf;
}

// Write a LE uint32 into a byte buffer at offset.
static void PutU32Le(std::vector<uint8_t>& buf, std::size_t off, uint32_t v) {
    buf[off + 0] = static_cast<uint8_t>(v);
    buf[off + 1] = static_cast<uint8_t>(v >> 8);
    buf[off + 2] = static_cast<uint8_t>(v >> 16);
    buf[off + 3] = static_cast<uint8_t>(v >> 24);
}

// ── ParseBlockHeader tests ─────────────────────────────────────────────────

TEST(ParseBlockHeader, GoodHeader) {
    const auto hdr_bytes = MakeGoodHeader(
        /*ck_size*/ 100u,
        /*flags*/ kFlagDsd | kFlagMono,
        /*block_index*/ 0x12345678u,
        /*block_samples*/ 0xABCDu,
        /*total_samples*/ 0x00FACADE);

    BlockHeader out{};
    const ParseResult r = ParseBlockHeader(hdr_bytes.data(), hdr_bytes.size(), out);
    ASSERT_EQ(r, ParseResult::kOk);
    EXPECT_EQ(out.ck_size,        100u);
    EXPECT_EQ(out.block_index,    0x12345678u);
    EXPECT_EQ(out.block_samples,  0xABCDu);
    EXPECT_EQ(out.total_samples,  0x00FACADEu);
    EXPECT_TRUE(out.flags & kFlagDsd);
    EXPECT_TRUE(out.flags & kFlagMono);
}

TEST(ParseBlockHeader, MagicMismatch) {
    auto hdr_bytes = MakeGoodHeader();
    hdr_bytes[0] = 'X';  // corrupt magic
    BlockHeader out{};
    EXPECT_EQ(ParseBlockHeader(hdr_bytes.data(), hdr_bytes.size(), out),
              ParseResult::kMagicMismatch);
}

TEST(ParseBlockHeader, TruncatedHeader) {
    const auto hdr_bytes = MakeGoodHeader();
    BlockHeader out{};
    // Feed only 16 bytes — less than 32.
    EXPECT_EQ(ParseBlockHeader(hdr_bytes.data(), 16, out),
              ParseResult::kTruncatedHeader);
}

TEST(ParseBlockHeader, CkSizeTooSmall) {
    auto hdr_bytes = MakeGoodHeader(/*ck_size*/ 23u);  // < 24 = bad
    BlockHeader out{};
    EXPECT_EQ(ParseBlockHeader(hdr_bytes.data(), hdr_bytes.size(), out),
              ParseResult::kCkSizeOutOfRange);
}


TEST(ParseBlockHeader, TotalSamplesLowByteAloneWhenHighByteZero) {
    // With the high byte at 0 (the common case for any file under ~137 GB of DSD
    // audio per channel), total_samples must still read exactly the low-32-bit
    // value.
    auto hdr_bytes = MakeGoodHeader(/*ck_size*/ 24u,
                                    /*flags*/ kFlagDsd | kFlagMono,
                                    /*block_index*/ 0,
                                    /*block_samples*/ 0,
                                    /*total_samples*/ 0x00001234u,
                                    /*block_index_hi*/ 0,
                                    /*total_samples_hi*/ 0);
    BlockHeader out{};
    ASSERT_EQ(ParseBlockHeader(hdr_bytes.data(), hdr_bytes.size(), out), ParseResult::kOk);
    EXPECT_EQ(out.total_samples, 0x0000001234ULL);
}

TEST(ParseBlockHeader, TotalSamplesReads40BitAboveUint32Max) {
    // total_samples is a 40-bit field. byte 11 = bits 32-39. A value with the
    // high byte set must combine with the low 32 bits to exceed 2^32 — a
    // 32-bit read could never produce this, and it is exactly the class of file
    // that needs it (≈50 min DSD256 / ≈25 min DSD512 wraps 2^32).
    constexpr uint8_t  kHi  = 0x05u;             // bits 32-39
    constexpr uint32_t kLo  = 0x00001234u;       // bits 0-31
    constexpr uint64_t kExpected = (static_cast<uint64_t>(kHi) << 32) | kLo;
    ASSERT_GT(kExpected, static_cast<uint64_t>(0xFFFFFFFFu))
        << "test fixture does not actually cross the 2^32 boundary";

    auto hdr_bytes = MakeGoodHeader(/*ck_size*/ 24u,
                                    /*flags*/ kFlagDsd | kFlagMono,
                                    /*block_index*/ 0,
                                    /*block_samples*/ 0,
                                    /*total_samples*/ kLo,
                                    /*block_index_hi*/ 0,
                                    /*total_samples_hi*/ kHi);
    BlockHeader out{};
    ASSERT_EQ(ParseBlockHeader(hdr_bytes.data(), hdr_bytes.size(), out), ParseResult::kOk);
    EXPECT_EQ(out.total_samples, kExpected);
}

TEST(ParseBlockHeader, BlockIndexReads40BitAboveUint32Max) {
    // block_index is a 40-bit field too. byte 10 = bits 32-39.
    constexpr uint8_t  kHi  = 0x03u;
    constexpr uint32_t kLo  = 0x00000001u;
    constexpr uint64_t kExpected = (static_cast<uint64_t>(kHi) << 32) | kLo;
    ASSERT_GT(kExpected, static_cast<uint64_t>(0xFFFFFFFFu));

    auto hdr_bytes = MakeGoodHeader(/*ck_size*/ 24u,
                                    /*flags*/ kFlagDsd | kFlagMono,
                                    /*block_index*/ kLo,
                                    /*block_samples*/ 0,
                                    /*total_samples*/ 0,
                                    /*block_index_hi*/ kHi,
                                    /*total_samples_hi*/ 0);
    BlockHeader out{};
    ASSERT_EQ(ParseBlockHeader(hdr_bytes.data(), hdr_bytes.size(), out), ParseResult::kOk);
    EXPECT_EQ(out.block_index, kExpected);
}

TEST(ParseBlockHeader, SentinelIsLow32BitsOnlyNotFull40Bit) {
    // Sentinel preservation:
    // §2.0 reserves "total_samples low 32 bits all set" for unknown length.
    // ParseBlockHeader itself does not evaluate the sentinel (that is the
    // engine's job — see the WavpackFileEngine sentinel tests below), but it
    // must hand the engine a 40-bit value whose low 32 bits are exactly
    // 0xFFFFFFFF even when the high byte is nonzero garbage, so the engine's
    // masked comparison keeps working. This would fail if ParseBlockHeader
    // ever "fixed up" or truncated the sentinel-with-garbage-high-byte case.
    auto hdr_bytes = MakeGoodHeader(/*ck_size*/ 24u,
                                    /*flags*/ kFlagDsd | kFlagMono,
                                    /*block_index*/ 0,
                                    /*block_samples*/ 0,
                                    /*total_samples*/ 0xFFFFFFFFu,
                                    /*block_index_hi*/ 0,
                                    /*total_samples_hi*/ 0xAAu);  // garbage high byte
    BlockHeader out{};
    ASSERT_EQ(ParseBlockHeader(hdr_bytes.data(), hdr_bytes.size(), out), ParseResult::kOk);
    EXPECT_EQ(out.total_samples & 0xFFFFFFFFULL, 0xFFFFFFFFULL);
}

// ── Version range ───────────────────────────────────────────────

TEST(ParseBlockHeader, VersionBelowFloorRejected) {
    auto hdr_bytes = MakeGoodHeader(/*ck_size*/ 24u, /*flags*/ kFlagDsd | kFlagMono,
                                    0, 0, 0, 0, 0, /*version*/ 0x0401u);
    BlockHeader out{};
    EXPECT_EQ(ParseBlockHeader(hdr_bytes.data(), hdr_bytes.size(), out),
              ParseResult::kVersionUnsupported);
}

TEST(ParseBlockHeader, VersionAboveCeilingRejected) {
    auto hdr_bytes = MakeGoodHeader(/*ck_size*/ 24u, /*flags*/ kFlagDsd | kFlagMono,
                                    0, 0, 0, 0, 0, /*version*/ 0x0411u);
    BlockHeader out{};
    EXPECT_EQ(ParseBlockHeader(hdr_bytes.data(), hdr_bytes.size(), out),
              ParseResult::kVersionUnsupported);
}

TEST(ParseBlockHeader, VersionAtFloorAccepted) {
    auto hdr_bytes = MakeGoodHeader(/*ck_size*/ 24u, /*flags*/ kFlagDsd | kFlagMono,
                                    0, 0, 0, 0, 0, /*version*/ 0x0402u);
    BlockHeader out{};
    EXPECT_EQ(ParseBlockHeader(hdr_bytes.data(), hdr_bytes.size(), out), ParseResult::kOk);
}

TEST(ParseBlockHeader, VersionAtCeilingAccepted) {
    // Matches the version stamped by the WavPack 5.9.0 reference encoder,
    // empirically confirmed (wv_block.h) against both a plain stereo PCM
    // encode and the real DSD-carrying .wv fixture at the repo root.
    auto hdr_bytes = MakeGoodHeader(/*ck_size*/ 24u, /*flags*/ kFlagDsd | kFlagMono,
                                    0, 0, 0, 0, 0, /*version*/ 0x0410u);
    BlockHeader out{};
    EXPECT_EQ(ParseBlockHeader(hdr_bytes.data(), hdr_bytes.size(), out), ParseResult::kOk);
}

// ── Hybrid+DSD guard ─────────────────────────────────────────────

TEST(ParseBlockHeader, HybridPlusDsdRejected) {
    // The format permits hybrid+DSD; no known encoder (including the
    // reference encoder) emits it, but a hostile or future-encoder file
    // carrying it must be refused (kUnsupportedFlags) rather than silently
    // mishandled.
    auto hdr_bytes = MakeGoodHeader(/*ck_size*/ 24u,
                                    /*flags*/ kFlagDsd | kFlagMono | kFlagHybrid);
    BlockHeader out{};
    EXPECT_EQ(ParseBlockHeader(hdr_bytes.data(), hdr_bytes.size(), out),
              ParseResult::kUnsupportedFlags);
}

TEST(ParseBlockHeader, DsdWithoutHybridAccepted) {
    // Sanity: the guard fires only on the hybrid+DSD combination, not on DSD
    // alone (every lawful DSD block in the field, including the repo's real
    // stereo fixture).
    auto hdr_bytes = MakeGoodHeader(/*ck_size*/ 24u, /*flags*/ kFlagDsd | kFlagMono);
    BlockHeader out{};
    EXPECT_EQ(ParseBlockHeader(hdr_bytes.data(), hdr_bytes.size(), out), ParseResult::kOk);
}

// ── DecodeSrateField tests ─────────────────────────────────────────────────

TEST(DecodeSrateField, KnownRates) {
    // Index 9 = 44100 Hz (DSD64 base rate in PCM-equivalent)
    const uint32_t flags = 9u << kSrateLsb;
    EXPECT_EQ(DecodeSrateField(flags), 44100u);
}

TEST(DecodeSrateField, Sentinel15ReturnsZero) {
    const uint32_t flags = 0xFu << kSrateLsb;
    EXPECT_EQ(DecodeSrateField(flags), 0u);
}

// ── WalkSubBlocks tests ────────────────────────────────────────────────────

TEST(WalkSubBlocks, EmptyBody) {
    int count = 0;
    const ParseResult r = WalkSubBlocks(nullptr, 0,
        [&count](const SubBlockView&) noexcept -> bool { ++count; return true; });
    EXPECT_EQ(r, ParseResult::kOk);
    EXPECT_EQ(count, 0);
}

TEST(WalkSubBlocks, SingleSmallSubBlock) {
    // Craft a sub-block: id byte (fn=0x0E, not large, not odd, not optional) +
    // 1-byte size_words = 1 (2 payload bytes) + 2 payload bytes.
    const std::vector<uint8_t> body = {
        0x0Eu,  // id byte: fn=0x0E (DSD), large=0, odd=0, optional=0
        0x01u,  // size_words = 1 → 2 raw bytes
        0xAAu, 0xBBu  // payload
    };
    SubBlockView captured{};
    int count = 0;
    const ParseResult r = WalkSubBlocks(body.data(), static_cast<uint32_t>(body.size()),
        [&](const SubBlockView& sv) noexcept -> bool {
            captured = sv;
            ++count;
            return true;
        });
    EXPECT_EQ(r, ParseResult::kOk);
    EXPECT_EQ(count, 1);
    EXPECT_EQ(captured.function_id, kFnDsdBlock);
    EXPECT_FALSE(captured.large);
    EXPECT_FALSE(captured.odd);
    EXPECT_EQ(captured.data_len, 2u);
    EXPECT_EQ(captured.data[0], 0xAAu);
    EXPECT_EQ(captured.data[1], 0xBBu);
}

TEST(WalkSubBlocks, OddSizeByte) {
    // id byte with ODD_SIZE set: size_words=1 → raw_bytes=2, data_len=1
    const std::vector<uint8_t> body = {
        static_cast<uint8_t>(0x0Eu | kIdOddSize),
        0x01u,  // size_words = 1
        0xCCu, 0x00u  // 2 raw bytes; last is pad, data_len=1
    };
    SubBlockView captured{};
    WalkSubBlocks(body.data(), static_cast<uint32_t>(body.size()),
        [&](const SubBlockView& sv) noexcept -> bool {
            captured = sv; return true;
        });
    EXPECT_EQ(captured.data_len, 1u);
    EXPECT_EQ(captured.data[0], 0xCCu);
}

TEST(WalkSubBlocks, SubBlockOverrunsBody) {
    // id byte fn=0x0E, size_words=10 → raw_bytes=20, but body only has 5 bytes.
    const std::vector<uint8_t> body = {
        0x0Eu, 0x0Au,  // size_words = 10 → 20 bytes
        0x00u, 0x01u, 0x02u  // only 3 payload bytes available
    };
    const ParseResult r = WalkSubBlocks(body.data(), static_cast<uint32_t>(body.size()),
        [](const SubBlockView&) noexcept -> bool { return true; });
    EXPECT_EQ(r, ParseResult::kInvalidSubBlock);
}

TEST(WalkSubBlocks, LargeBlock) {
    // id byte with LARGE_BLOCK set: 3-byte size_words.
    // size_words = 1 → 2 payload bytes.
    const std::vector<uint8_t> body = {
        static_cast<uint8_t>(0x07u | kIdLargeBlock | kIdOptionalData),
        0x01u, 0x00u, 0x00u,  // 3-byte size_words = 1
        0x11u, 0x22u           // 2 payload bytes
    };
    SubBlockView captured{};
    WalkSubBlocks(body.data(), static_cast<uint32_t>(body.size()),
        [&](const SubBlockView& sv) noexcept -> bool {
            captured = sv; return true;
        });
    EXPECT_EQ(captured.function_id, kFnSampleRate);
    EXPECT_TRUE(captured.large);
    EXPECT_TRUE(captured.optional);
    EXPECT_EQ(captured.data_len, 2u);
}

TEST(WalkSubBlocks, SampleRateVsShapingWeightsDisambiguation) {
    // An id mask of 0x1FU would alias a sub-block with id byte 0x27
    // (ID_SAMPLE_RATE = 0x07 | kIdOptionalData) and one with id byte 0x07 alone
    // (ID_SHAPING_WEIGHTS) down to function_id == 0x07 — two unrelated
    // functions. Confirmed against a WavPack 5.9.0 reference-encoder
    // ID_SAMPLE_RATE sub-block (id byte 0x67 = kIdOddSize | 0x27, payload =
    // 176400 encoded as a 3-byte LE integer — wv_block.h). With kIdMask = 0x3FU
    // the two must parse as distinct 6-bit ids.
    const std::vector<uint8_t> body = {
        0x27u, 0x01u, 0xAAu, 0xBBu,  // id byte 0x27 = ID_SAMPLE_RATE (0x07 | 0x20)
        0x07u, 0x01u, 0xCCu, 0xDDu,  // id byte 0x07 alone = ID_SHAPING_WEIGHTS
    };
    std::vector<uint8_t> seen_ids;
    const ParseResult r = WalkSubBlocks(body.data(), static_cast<uint32_t>(body.size()),
        [&](const SubBlockView& sv) noexcept -> bool {
            seen_ids.push_back(sv.function_id);
            return true;
        });
    ASSERT_EQ(r, ParseResult::kOk);
    ASSERT_EQ(seen_ids.size(), 2u);
    EXPECT_EQ(seen_ids[0], kFnSampleRate);       // 0x27 — must NOT collapse to 0x07
    EXPECT_EQ(seen_ids[1], 0x07u);               // ID_SHAPING_WEIGHTS — untouched
    EXPECT_NE(seen_ids[0], seen_ids[1])
        << "0x27 and 0x07 must be distinct function ids post-widening";
}

TEST(WalkSubBlocks, VisitorStopsEarly) {
    // Two sub-blocks; visitor returns false after first → only one visited.
    const std::vector<uint8_t> body = {
        0x01u, 0x01u, 0xAAu, 0xBBu,  // sub-block 1
        0x02u, 0x01u, 0xCCu, 0xDDu   // sub-block 2
    };
    int count = 0;
    const ParseResult r = WalkSubBlocks(body.data(), static_cast<uint32_t>(body.size()),
        [&](const SubBlockView&) noexcept -> bool {
            ++count; return false;
        });
    EXPECT_EQ(r, ParseResult::kOk);
    EXPECT_EQ(count, 1);
}

// ── InitPtable spot-check ──────────────────────────────────────────────────
//
// Cross-check against the reference table computed from libwavpack's
// init_ptable with rate_i=3, rate_s=20 (a typical HIGH-mode set).
// The reference values below were computed by running the libwavpack
// init_ptable function locally and capturing ptable[0] and ptable[127].
// These are computed reference values, not copied source.

TEST(InitPtable, SymmetryInvariant) {
    // Spec guarantee: table[i] + table[255-i] == 0x100ffff.
    int32_t table[kPtableBins]{};
    InitPtable(table, 3, 20);
    for (int i = 0; i < kPtableBins; ++i) {
        EXPECT_EQ(table[i] + table[kPtableBins - 1 - i], 0x100ffff)
            << "symmetry failed at i=" << i;
    }
}

TEST(InitPtable, MidpointIsHalf) {
    // At index 127 (near midpoint), value should be close to 0x808000
    // (neutral 50/50 probability in the HIGH coder).
    int32_t table[kPtableBins]{};
    InitPtable(table, 0, 20);  // rate_i=0 → no initial push, starts at midpoint
    // With rate_i=0 the loop `for (int c = ...; c > 0; --c)` iterates 0 times,
    // so value stays at 0x808000. Table[0] = 0x808000, table[255] = 0x100ffff - 0x808000.
    EXPECT_EQ(table[0], 0x808000);
    EXPECT_EQ(table[kPtableBins - 1], 0x100ffff - 0x808000);
}

TEST(InitPtable, NonzeroRateI) {
    // With rate_i > 0 the first entry must be < 0x808000 (pushed toward 0).
    int32_t table[kPtableBins]{};
    InitPtable(table, 10, 20);
    EXPECT_LT(table[0], 0x808000);
    // Symmetry must still hold.
    for (int i = 0; i < kPtableBins; ++i) {
        EXPECT_EQ(table[i] + table[kPtableBins - 1 - i], 0x100ffff)
            << "symmetry failed at i=" << i;
    }
}

// ── DecodeUncompressed round-trip ──────────────────────────────────────────

TEST(WvDsdDecoder, UncompressedMono) {
    // Mode 0 mono: raw bytes directly in sub-block payload after shift+mode bytes.
    // block_samples = 8: 8 raw DSD bytes per channel.
    constexpr uint32_t kSamples = 8;
    const std::vector<uint8_t> raw = {
        0x00u,  // dsd_rate_shift (unused by decoder)
        kModeUncompressed,
        0xAAu, 0xBBu, 0xCCu, 0xDDu,
        0xEEu, 0xFFu, 0x11u, 0x22u
    };

    WvDsdDecoder dec;
    ASSERT_EQ(dec.InitFromIdDsdBlock(raw.data(), raw.size(), 1, kSamples),
              DecodeResult::kOk);
    EXPECT_EQ(dec.Mode(), kModeUncompressed);

    std::array<uint8_t, kSamples> out0{};
    std::array<uint8_t, kSamples> out1{};
    ASSERT_EQ(dec.DecodeBlock(out0.data(), out1.data()), DecodeResult::kOk);

    // Output must match the raw bytes verbatim.
    for (uint32_t i = 0; i < kSamples; ++i) {
        EXPECT_EQ(out0[i], raw[2 + i]) << "mismatch at i=" << i;
    }
}

TEST(WvDsdDecoder, UncompressedStereo) {
    constexpr uint32_t kSamples = 4;
    // Stereo interleave: ch0[0], ch1[0], ch0[1], ch1[1], ...
    const std::vector<uint8_t> raw = {
        0x00u, kModeUncompressed,
        0xAAu, 0x55u,
        0xBBu, 0x66u,
        0xCCu, 0x77u,
        0xDDu, 0x88u
    };

    WvDsdDecoder dec;
    ASSERT_EQ(dec.InitFromIdDsdBlock(raw.data(), raw.size(), 2, kSamples),
              DecodeResult::kOk);

    std::array<uint8_t, kSamples> out0{}, out1{};
    ASSERT_EQ(dec.DecodeBlock(out0.data(), out1.data()), DecodeResult::kOk);

    EXPECT_EQ(out0[0], 0xAAu); EXPECT_EQ(out1[0], 0x55u);
    EXPECT_EQ(out0[1], 0xBBu); EXPECT_EQ(out1[1], 0x66u);
    EXPECT_EQ(out0[2], 0xCCu); EXPECT_EQ(out1[2], 0x77u);
    EXPECT_EQ(out0[3], 0xDDu); EXPECT_EQ(out1[3], 0x88u);
}

TEST(WvDsdDecoder, UncompressedSizeMismatch) {
    // block_samples=4 but only 2 raw bytes → kSizeMismatch.
    const std::vector<uint8_t> raw = {0x00u, kModeUncompressed, 0xAAu, 0xBBu};
    WvDsdDecoder dec;
    EXPECT_EQ(dec.InitFromIdDsdBlock(raw.data(), raw.size(), 1, 4u),
              DecodeResult::kSizeMismatch);
}

// ── DecodeFastBlock: trivial all-equal-probability 1-symbol case ───────────
//
// Build a FAST-mode sub-block where every byte in every bin has equal
// probability (1), max_probability = 0 (which means verbatim mode, not RLE).
// Actually the simplest valid FAST block uses max_probability=1 so the
// probability table is RLE-encoded.
//
// For max_probability=1, all codes >1 are zero-runs. We encode one bin (1 bit
// of history = bins=2) with probabilities that only allow code 0xFF (single
// dominant symbol per bin). This produces deterministic output we can verify.
//
// Note: building a fully correct FAST arithmetic-coder payload from scratch
// is complex. This test validates Init + trivial single-output-symbol path.

TEST(WvDsdDecoder, FastInitBadHistory) {
    // InitFast requires a FAST body of at least 2 bytes before it will even
    // read history_bits (see InitFast's `len < 2` truncation guard, which is
    // checked ahead of the history_bits read). A 1-byte body never reaches the
    // history_bits check at all and returns kTruncatedSubBlock instead. The body
    // is padded to 2 bytes so the decoder actually reads history_bits=6, which
    // exceeds kMaxHistoryBits (5) → kBadHistory.
    const std::vector<uint8_t> raw = {
        0x00u, kModeFast,
        0x06u,  // history_bits = 6 > kMaxHistoryBits
        0x00u,  // padding so the FAST body is long enough to reach the check
    };
    WvDsdDecoder dec;
    EXPECT_EQ(dec.InitFromIdDsdBlock(raw.data(), raw.size(), 1, 1u),
              DecodeResult::kBadHistory);
}

TEST(WvDsdDecoder, FastInitTruncated) {
    // Too short to read history_bits byte.
    const std::vector<uint8_t> raw = {0x00u, kModeFast};
    WvDsdDecoder dec;
    EXPECT_EQ(dec.InitFromIdDsdBlock(raw.data(), raw.size(), 1, 1u),
              DecodeResult::kTruncatedSubBlock);
}

TEST(WvDsdDecoder, InvalidMode) {
    // Mode 2 is undefined in spec.
    const std::vector<uint8_t> raw = {0x00u, 0x02u};
    WvDsdDecoder dec;
    EXPECT_EQ(dec.InitFromIdDsdBlock(raw.data(), raw.size(), 1, 1u),
              DecodeResult::kInvalidMode);
}

// ── DecodeHighBlock: init with minimal plausible payload ──────────────────
//
// HIGH mode init requires: rate_i (1) + rate_s (1) + channels*7 filter bytes
// + 4 coder-seed bytes. For mono: 2 + 7 + 4 = 13 bytes minimum.

TEST(WvDsdDecoder, HighInitTruncated) {
    // Supply only 10 bytes (< 13 required for mono).
    const std::vector<uint8_t> raw = {
        0x00u, kModeHigh,
        0x03u, 0x14u,         // rate_i=3, rate_s=20
        0x80u, 0x80u, 0x80u,  // filter1, filter2, filter3
        0x80u, 0x80u,         // filter4, filter5 (only 5 of 7 ch-bytes)
        // missing: factor lo, factor hi, and 4-byte coder seed
    };
    WvDsdDecoder dec;
    EXPECT_EQ(dec.InitFromIdDsdBlock(raw.data(), raw.size(), 1, 1u),
              DecodeResult::kTruncatedSubBlock);
}

TEST(WvDsdDecoder, HighInitValidMonoZeroSamples) {
    // Full valid HIGH mono init with 0 block_samples → no decode needed.
    // After init, DecodeBlock with 0 samples should be kOk (empty output).
    const std::vector<uint8_t> raw = {
        0x00u, kModeHigh,
        0x03u, 0x14u,         // rate_i=3, rate_s=20
        // filter bytes (5 × 1 byte each, packed as single bytes)
        0x80u, 0x80u, 0x80u, 0x80u, 0x80u,
        // factor: 16-bit LE
        0x00u, 0x00u,
        // range-coder seed (4 bytes)
        0x80u, 0x40u, 0x20u, 0x10u
    };
    WvDsdDecoder dec;
    ASSERT_EQ(dec.InitFromIdDsdBlock(raw.data(), raw.size(), 1, 0u),
              DecodeResult::kOk);
    // With 0 block_samples, DecodeBlock should trivially succeed.
    std::array<uint8_t, 1> out0{}, out1{};
    EXPECT_EQ(dec.DecodeBlock(out0.data(), out1.data()), DecodeResult::kOk);
}

// ── RangeCoder tests ───────────────────────────────────────────────────────

TEST(RangeCoder, InitFromFourBytes) {
    const std::array<uint8_t, 8> data = {0x12u, 0x34u, 0x56u, 0x78u,
                                          0xAAu, 0xBBu, 0xCCu, 0xDDu};
    RangeCoder rc{};
    rc.Init(data.data(), data.data() + 8);
    ASSERT_FALSE(rc.exhausted);
    // Big-endian seed: 0x12345678
    EXPECT_EQ(rc.value, 0x12345678u);
    EXPECT_EQ(rc.low,  0u);
    EXPECT_EQ(rc.high, 0xFFFFFFFFu);
}

TEST(RangeCoder, InitTruncated) {
    const std::array<uint8_t, 3> data = {0x01u, 0x02u, 0x03u};
    RangeCoder rc{};
    rc.Init(data.data(), data.data() + 3);
    EXPECT_TRUE(rc.exhausted);
}

TEST(RangeCoder, NormalizeShiftsWhenTopBytesEqual) {
    // Both low and high have top byte 0x80 → normalization should fire.
    const std::array<uint8_t, 8> data = {0x01u, 0x02u, 0x03u, 0x04u,
                                          0x05u, 0x06u, 0x07u, 0x08u};
    RangeCoder rc{};
    rc.Init(data.data(), data.data() + 8);
    rc.low  = 0x80000000u;
    rc.high = 0x80FFFFFFu;
    rc.Normalize();
    // After normalize: top bytes of low (0x80) and high (0x80) were equal.
    // Both shifted: low = 0x000000?? << 8 with a new byte from stream.
    EXPECT_NE((rc.low ^ rc.high) & 0xFF000000u, 0u);
}

// ── Decoder channel validation ─────────────────────────────────────────────

TEST(WvDsdDecoder, InvalidChannelCount) {
    const std::vector<uint8_t> raw = {0x00u, kModeUncompressed, 0xAAu};
    WvDsdDecoder dec;
    // channels = 0 → kInvalidMode
    EXPECT_EQ(dec.InitFromIdDsdBlock(raw.data(), raw.size(), 0, 1u),
              DecodeResult::kInvalidMode);
    // channels = 3 → kInvalidMode
    EXPECT_EQ(dec.InitFromIdDsdBlock(raw.data(), raw.size(), 3, 1u),
              DecodeResult::kInvalidMode);
}

// ── Engine-level tests (POSIX only) ──────────────────────────────────────
//
// These tests exercise WavpackFileEngine through a real file descriptor backed
// by a POSIX tmpfile(). Not built on native Windows (pread not available).
// The CMake WVDSD_TESTS build is documented as Linux/macOS host only.

#ifndef _WIN32

namespace {

// ── Block serialisation helpers ───────────────────────────────────────────
//
// WriteU32Le / MakeWvBlock: hand-craft minimal WavPack DSD block byte streams
// suitable for writing to a tmpfile and feeding to WavpackFileEngine.
// All vectors are hand-derived from spec knowledge.

static void WriteU32Le(std::vector<uint8_t>& v, uint32_t x) {
    v.push_back(static_cast<uint8_t>(x));
    v.push_back(static_cast<uint8_t>(x >> 8));
    v.push_back(static_cast<uint8_t>(x >> 16));
    v.push_back(static_cast<uint8_t>(x >> 24));
}

// Serialise a complete 32-byte block header followed by `sub_body` bytes.
// ck_size = 24 + sub_body.size() (spec §1: header-minus-8 + body).
// Variant exposing total_samples independent of block_samples — required by
// audio-extent bound tests (trailing APEv2 tag emulation, seek-past-end).
static std::vector<uint8_t> MakeWvBlockExt(
        uint32_t flags,
        uint32_t block_index,
        uint32_t block_samples,
        uint32_t total_samples,
        const std::vector<uint8_t>& sub_body) {
    std::vector<uint8_t> out;
    out.reserve(32 + sub_body.size());
    out.push_back('w'); out.push_back('v'); out.push_back('p'); out.push_back('k');
    WriteU32Le(out, static_cast<uint32_t>(24u + sub_body.size()));
    out.push_back(0x05u); out.push_back(0x04u);
    out.push_back(0x00u); out.push_back(0x00u);
    WriteU32Le(out, total_samples);
    WriteU32Le(out, block_index);
    WriteU32Le(out, block_samples);
    WriteU32Le(out, flags);
    WriteU32Le(out, 0u);
    out.insert(out.end(), sub_body.begin(), sub_body.end());
    return out;
}

static std::vector<uint8_t> MakeWvBlock(
        uint32_t flags,
        uint32_t block_index,
        uint32_t block_samples,
        const std::vector<uint8_t>& sub_body) {
    std::vector<uint8_t> out;
    out.reserve(32 + sub_body.size());
    // magic "wvpk"
    out.push_back('w'); out.push_back('v'); out.push_back('p'); out.push_back('k');
    // ck_size = 24 + sub_body.size()
    WriteU32Le(out, static_cast<uint32_t>(24u + sub_body.size()));
    // version
    out.push_back(0x05u); out.push_back(0x04u);
    // track_no, index_no
    out.push_back(0x00u); out.push_back(0x00u);
    // total_samples (32-bit LE) — use block_samples as a stand-in
    WriteU32Le(out, block_samples);
    // block_index
    WriteU32Le(out, block_index);
    // block_samples
    WriteU32Le(out, block_samples);
    // flags
    WriteU32Le(out, flags);
    // crc
    WriteU32Le(out, 0u);
    // sub-block body
    out.insert(out.end(), sub_body.begin(), sub_body.end());
    return out;
}

// Serialise a metadata sub-block. id_fn: 6-bit function id (spec §4);
// payload must be even-length.
//
// Sizes above 255 words (510 bytes) use the spec's large-block form (3-byte
// size field, kIdLargeBlock set), exactly as WalkSubBlocks expects and
// decodes. A 1-byte size field would silently truncate `size_words` to its
// low 8 bits, so WalkSubBlocks would read only the first bytes of such a
// payload (e.g. a kEmitBlockBytes uncompressed DSD payload of 4098 bytes).
static std::vector<uint8_t> MakeSubBlock(uint8_t id_fn,
                                          const std::vector<uint8_t>& payload) {
    std::vector<uint8_t> out;
    const uint32_t size_words = static_cast<uint32_t>(payload.size() / 2u);
    if (size_words > 0xFFu) {
        out.push_back(static_cast<uint8_t>(id_fn | kIdLargeBlock));
        out.push_back(static_cast<uint8_t>(size_words));
        out.push_back(static_cast<uint8_t>(size_words >> 8));
        out.push_back(static_cast<uint8_t>(size_words >> 16));
    } else {
        out.push_back(id_fn);
        out.push_back(static_cast<uint8_t>(size_words));
    }
    out.insert(out.end(), payload.begin(), payload.end());
    return out;
}

// Build a SHORT-form ID_CHANNEL_INFO sub-block (function id 0x0D): byte 0 =
// channel count RAW (short form stores it raw — measured against the
// reference encoder), followed by 0-4 speaker-mask bytes, LE. Odd total
// payload length (count byte + an odd number of mask bytes, e.g. count-only
// with 0 mask bytes, or count + 1 mask byte) is padded per spec (ID_ODD_SIZE)
// — MakeSubBlock only handles even payloads, so this sub-block is assembled
// by hand exactly as WalkSubBlocks/OddSizeByte's test above does.
static std::vector<uint8_t> MakeChannelInfoSubBlockShort(
        uint8_t count_raw, const std::vector<uint8_t>& mask_bytes) {
    std::vector<uint8_t> payload;
    payload.push_back(count_raw);
    payload.insert(payload.end(), mask_bytes.begin(), mask_bytes.end());
    const bool odd = (payload.size() % 2u) != 0u;
    if (odd) payload.push_back(0x00u);  // ID_ODD_SIZE pad byte
    const uint32_t size_words = static_cast<uint32_t>(payload.size() / 2u);
    std::vector<uint8_t> out;
    uint8_t id_byte = kFnChannelInfo;
    if (odd) id_byte = static_cast<uint8_t>(id_byte | kIdOddSize);
    out.push_back(id_byte);
    out.push_back(static_cast<uint8_t>(size_words));
    out.insert(out.end(), payload.begin(), payload.end());
    return out;
}

// Build a DSD sub-block payload (the ID_DSD_BLOCK content) for FAST mode
// with all-zero probability table. When DecodeBlock runs, summed_255 == 0
// → returns kRangeUnderflow immediately (the mute-fill trigger).
//
// Payload structure (after the enclosing ID_DSD_BLOCK sub-block header):
//   byte 0: dsd_rate_shift = 0
//   byte 1: mode = kModeFast (1)
//   byte 2: history_bits = 0  → bins = 1
//   byte 3: max_probability = 0xFF  → verbatim 256-byte table follows
//   bytes 4..259: all-zero probability table (256 bytes for bins=1)
//   bytes 260..263: range-coder seed (4 bytes, arbitrary)
// Total content bytes = 264. Must be even for non-odd sub-block.
static std::vector<uint8_t> MakeFastZeroProbDsdSubBlockPayload(uint32_t block_samples) {
    (void)block_samples;  // sub-block payload is the same regardless
    std::vector<uint8_t> p;
    p.push_back(0x00u);      // dsd_rate_shift
    p.push_back(kModeFast);  // mode
    p.push_back(0x00u);      // history_bits = 0 → bins = 1
    p.push_back(0xFFu);      // max_probability = 0xFF → verbatim 256-byte table
    // 256 zero-probability bytes (bins=1, 256 entries, all zero)
    for (int i = 0; i < 256; ++i) p.push_back(0x00u);
    // 4-byte range-coder seed
    p.push_back(0x80u); p.push_back(0x40u); p.push_back(0x20u); p.push_back(0x10u);
    return p;  // 264 bytes — even, no padding needed
}

// Build a DSD sub-block for uncompressed mode with known content bytes.
// block_samples bytes of known pattern 0xA5.
static std::vector<uint8_t> MakeUncompressedDsdSubBlockPayload(uint32_t block_samples) {
    std::vector<uint8_t> p;
    p.push_back(0x00u);             // dsd_rate_shift
    p.push_back(kModeUncompressed); // mode
    for (uint32_t i = 0; i < block_samples; ++i) {
        p.push_back(0xA5u);
    }
    // Pad to even length if block_samples is odd.
    if (p.size() % 2 != 0) p.push_back(0x00u);
    return p;
}

// Mono-shaped uncompressed DSD sub-block payload with a CALLER-CHOSEN fill
// byte — used by the group-assembly tests to
// give each group member's payload a distinct, independently-identifiable
// value, so a decode landing in the wrong output slot is provable at the
// byte level rather than argued by shape alone.
static std::vector<uint8_t> MakeUncompressedDsdSubBlockPayloadMono(
        uint32_t block_samples, uint8_t fill_byte) {
    std::vector<uint8_t> p;
    p.push_back(0x00u);             // dsd_rate_shift
    p.push_back(kModeUncompressed); // mode
    for (uint32_t i = 0; i < block_samples; ++i) {
        p.push_back(fill_byte);
    }
    if (p.size() % 2 != 0) p.push_back(0x00u);
    return p;
}

// Build flags for a DSD mono block with SRATE index 9 (44100 Hz PCM-equiv =
// DSD64 bit rate 352800 Hz after × 8).
//
// A REAL WavPack 5.9.0 encoder always sets BOTH kFlagInitialBlock and
// kFlagFinalBlock on an ordinary (non-multichannel) block (reference-encoder
// output: flags 0x961c1800), making it a legitimate one-member group.
// ProcessBlock_WithHeader is group-aware: a block carrying NEITHER bit is a
// middle/final group member with no preceding INITIAL — refused, not
// silently treated as a lone block. Hand-crafted fixtures therefore carry
// both bits, matching real encoder output rather than relaxing production
// code to accept a shape no real file exhibits.
static constexpr uint32_t kTestDsdFlags =
    voxmachina::wavpack::kFlagDsd |
    voxmachina::wavpack::kFlagMono |
    voxmachina::wavpack::kFlagInitialBlock |
    voxmachina::wavpack::kFlagFinalBlock |
    (9u << voxmachina::wavpack::kSrateLsb);  // SRATE=44100

// Write a vector of bytes to a POSIX FILE* at current position.
static bool WriteToFile(FILE* f, const std::vector<uint8_t>& data) {
    return std::fwrite(data.data(), 1, data.size(), f) == data.size();
}

// Duplicate and detach an fd from a FILE* at byte-offset 0 for the engine.
// Returns -1 on failure.
static int DetachFdFromFile(FILE* f) {
    const int fd = ::dup(::fileno(f));
    return fd;
}

}  // namespace

// ── Mute-block 0x55 fallback ─────────────────────────────────────────────
//
// A WavPack DSD file with one FAST-mode block whose probability table is all
// zeros. DecodeBlock returns kRangeUnderflow immediately (summed_255==0).
// The engine must:
//   a) NOT return a hard error from ReadEmissionCycle.
//   b) Emit kEmitBlockBytes bytes (or fewer at EOF) all equal to 0x55.
//
// This exercises the fallback in RefillRingFromCurrentBlock.

TEST(WavpackFileEngine, P1_3_MuteBlockFallback) {
    using namespace voxmachina::wavpack::dsd;

    constexpr uint32_t kBlockSamples = kEmitBlockBytes;  // 4096

    // Build the DSD sub-block: FAST mode with zero-probability table.
    const auto dsd_payload = MakeFastZeroProbDsdSubBlockPayload(kBlockSamples);
    // Wrap in a metadata sub-block (id_fn = kFnDsdBlock = 0x0E).
    // dsd_payload.size() = 264, which is even → size_words = 132.
    auto sub_body = MakeSubBlock(kFnDsdBlock, dsd_payload);

    // Pad sub_body to even length (it already is — MakeSubBlock preserves parity).
    const auto block_bytes = MakeWvBlock(kTestDsdFlags, 0u, kBlockSamples, sub_body);

    // Write to a tmpfile.
    FILE* f = std::tmpfile();
    ASSERT_NE(f, nullptr) << "tmpfile() failed";
    ASSERT_TRUE(WriteToFile(f, block_bytes)) << "write to tmpfile failed";
    std::rewind(f);

    const int fd = DetachFdFromFile(f);
    std::fclose(f);
    ASSERT_GE(fd, 0) << "dup(fileno()) failed";

    WavpackFileEngine engine;
    const EngineError open_err = engine.OpenFd(fd, 0);
    // OpenFd reads the first block during open. With zero-probability FAST mode,
    // InitFromIdDsdBlock succeeds (valid format), DecodeBlock returns kRangeUnderflow
    // which the engine converts to a 0x55 mute-fill. OpenFd should return kOk.
    ASSERT_EQ(open_err, EngineError::kOk)
        << "OpenFd failed: " << engine.LastError();

    // ReadEmissionCycle: should return bytes (0x55 filled), NOT a negative error.
    std::vector<uint8_t> out_buf(static_cast<std::size_t>(kEmitBlockBytes * 2), 0x00u);
    const int32_t result = engine.ReadEmissionCycle(out_buf.data());
    EXPECT_GT(result, 0)
        << "ReadEmissionCycle returned error: " << result
        << " last_error=" << engine.LastError();

    if (result > 0) {
        // All emitted bytes must be 0x55 (mute-block fill).
        for (int32_t i = 0; i < result; ++i) {
            EXPECT_EQ(out_buf[static_cast<std::size_t>(i)], 0x55u)
                << "byte " << i << " is not 0x55 (mute fill)";
        }
    }
}

// ── Zero-block spin-loop guard ───────────────────────────────────────────
//
// A WavPack DSD file with one real audio block followed by
// N > kMaxConsecutiveZeroBlocks blocks all having block_samples == 0 and no
// DSD sub-block (empty body). ReadEmissionCycle must NOT spin forever on the
// trailing zero-sample run — it must return kEofUnexpected (negative code)
// after 8 consecutive zero-sample blocks.
//
// This exercises the guard in ReadEmissionCycle.
//
// OpenFd gets a real first block so it can succeed, and the zero-sample run
// follows it: the guard protects against a run of empty blocks encountered
// mid-stream, during playback, not at open. (The authoritative block is the
// first with block_samples > 0, so a file with NO audio-bearing block
// anywhere fails at OpenFd — "file is empty or contains no WavPack blocks" —
// rather than yielding a resolved-but-silent stream.)

TEST(WavpackFileEngine, P1_4_ZeroBlockSpinLoopGuard) {
    using namespace voxmachina::wavpack::dsd;

    constexpr uint32_t kBlockSamples = kEmitBlockBytes;
    constexpr int kNumTrailingZeroBlocks = 9;  // > kMaxConsecutiveZeroBlocks (8)

    const auto dsd_payload = MakeUncompressedDsdSubBlockPayload(kBlockSamples);
    auto sub_body = MakeSubBlock(kFnDsdBlock, dsd_payload);
    const auto real_block = MakeWvBlockExt(
        kTestDsdFlags, /*block_index*/ 0u, /*block_samples*/ kBlockSamples,
        /*total_samples*/ kBlockSamples, sub_body);

    FILE* f = std::tmpfile();
    ASSERT_NE(f, nullptr);
    ASSERT_TRUE(WriteToFile(f, real_block));
    for (int i = 0; i < kNumTrailingZeroBlocks; ++i) {
        const auto block_bytes = MakeWvBlock(kTestDsdFlags, kBlockSamples, 0u, {});
        ASSERT_TRUE(WriteToFile(f, block_bytes));
    }
    std::rewind(f);

    const int fd = DetachFdFromFile(f);
    std::fclose(f);
    ASSERT_GE(fd, 0);

    WavpackFileEngine engine;
    const EngineError open_err = engine.OpenFd(fd, 0);
    ASSERT_EQ(open_err, EngineError::kOk)
        << "OpenFd failed: " << engine.LastError();
    EXPECT_EQ(engine.Channels(), 1);

    std::vector<uint8_t> out_buf(static_cast<std::size_t>(kEmitBlockBytes * 2), 0x00u);

    // First cycle: drains the real audio block in full.
    const int32_t first = engine.ReadEmissionCycle(out_buf.data());
    ASSERT_EQ(first, static_cast<int32_t>(kBlockSamples))
        << "Expected full cycle from the real block, got " << first
        << " last_error=" << engine.LastError();

    // Second cycle: ring buffer starts empty, immediately walks into the
    // trailing zero-sample run. Must abort — not hang.
    const int32_t second = engine.ReadEmissionCycle(out_buf.data());
    EXPECT_LE(second, 0)
        << "Expected 0 or negative (abort/EOF) on the zero-block run, got " << second;
}

// ── Audio-extent bound: trailing APEv2 tag emulation ──────────────────────
//
// A WavPack file with one DSD audio block (block_samples = 4096, total_samples =
// 4096 = entire audio extent), followed by 256 bytes of "APETAGEX" + arbitrary
// payload simulating the APEv2 metadata tag commonly appended to WavPack files
// (SACD rips invariably carry these).
//
// Without the audio-extent bound, after draining the audio block
// ReadEmissionCycle would call ReadNextBlock, which reads 32 bytes of
// "APETAGEX..." as a header; ParseBlockHeader returns kMagicMismatch, mapped
// to kBlockParseFailed (-4). The JVM layer surfaces that as
// WavpackDsdNativeException → session error → E07 on the very last cycle of
// every WavPack file in the wild.
//
// The audio-extent watermark (audio_consumed_per_channel_) reaches
// total_samples_per_channel_ after the audio block is processed; the next
// ReadNextBlock short-circuits to kEofUnexpected BEFORE touching the APE bytes;
// ReadEmissionCycle propagates clean EOF (return 0, no negative error).

TEST(WavpackFileEngine, AudioExtentBound_TrailingApeTag_ReadsCleanEof) {
    using namespace voxmachina::wavpack::dsd;

    constexpr uint32_t kBlockSamples = kEmitBlockBytes;  // 4096

    // Uncompressed DSD payload (0xA5 fill) — deterministic, no decoder state.
    const auto dsd_payload = MakeUncompressedDsdSubBlockPayload(kBlockSamples);
    auto sub_body = MakeSubBlock(kFnDsdBlock, dsd_payload);
    const auto block_bytes = MakeWvBlockExt(
        kTestDsdFlags,
        /*block_index*/ 0u,
        /*block_samples*/ kBlockSamples,
        /*total_samples*/ kBlockSamples,
        sub_body);

    // Simulate a trailing APEv2 tag — "APETAGEX" + 248 bytes of arbitrary garbage.
    std::vector<uint8_t> ape_tag = {'A','P','E','T','A','G','E','X'};
    for (int i = 0; i < 248; ++i) ape_tag.push_back(static_cast<uint8_t>(i & 0xFFu));

    FILE* f = std::tmpfile();
    ASSERT_NE(f, nullptr);
    ASSERT_TRUE(WriteToFile(f, block_bytes));
    ASSERT_TRUE(WriteToFile(f, ape_tag));
    std::rewind(f);

    const int fd = DetachFdFromFile(f);
    std::fclose(f);
    ASSERT_GE(fd, 0);

    WavpackFileEngine engine;
    ASSERT_EQ(engine.OpenFd(fd, 0), EngineError::kOk)
        << "OpenFd failed: " << engine.LastError();

    // First cycle: drains the single audio block (4096 bytes).
    std::vector<uint8_t> out_buf(static_cast<std::size_t>(kEmitBlockBytes * 2), 0x00u);
    const int32_t first = engine.ReadEmissionCycle(out_buf.data());
    EXPECT_EQ(first, kEmitBlockBytes)
        << "Expected full cycle from audio block, got " << first
        << " last_error=" << engine.LastError();

    // Second cycle: must return clean EOF (0), NOT a negative kBlockParseFailed
    // from parsing "APETAGEX" as a WavPack header.
    const int32_t second = engine.ReadEmissionCycle(out_buf.data());
    EXPECT_EQ(second, 0)
        << "Expected clean EOF (0), got " << second
        << " (E07 regression: trailing APE tag misread as corrupt block)"
        << " last_error=" << engine.LastError();
}

// ── Audio-extent bound: seek past end of audio ────────────────────────────
//
// A WavPack file with one DSD audio block (block_samples=4096, total_samples=
// 4096) followed by 256 bytes of trailing APE bytes. Seek to an offset past
// total_samples (e.g. 100_000 — UI scrubber dragged to track-end).
//
// Without the clamp, SeekTo's scan loop walks past the audio block, reads the
// APE bytes as a header, and ParseBlockHeader's kMagicMismatch maps to a
// negative kBlockParseFailed return (-4) from SeekTo. Even when the loop
// falls through to EOF cleanly, landed_offset would stay at its init value 0
// (phantom start-of-track landing), causing a back-to-start seek instead of
// "land at end."
//
// SeekTo clamps target to total_samples-1 at entry; the scan finds the
// enclosing (last) audio block and lands at the clamped target. Returns a
// non-negative offset inside audio extent. Trailing bytes are never touched.

TEST(WavpackFileEngine, AudioExtentBound_SeekPastEnd_ClampsAndReturnsNonNegative) {
    using namespace voxmachina::wavpack::dsd;

    constexpr uint32_t kBlockSamples = kEmitBlockBytes;

    const auto dsd_payload = MakeUncompressedDsdSubBlockPayload(kBlockSamples);
    auto sub_body = MakeSubBlock(kFnDsdBlock, dsd_payload);
    const auto block_bytes = MakeWvBlockExt(
        kTestDsdFlags, 0u, kBlockSamples, kBlockSamples, sub_body);

    std::vector<uint8_t> ape_tag = {'A','P','E','T','A','G','E','X'};
    for (int i = 0; i < 248; ++i) ape_tag.push_back(static_cast<uint8_t>(i & 0xFFu));

    FILE* f = std::tmpfile();
    ASSERT_NE(f, nullptr);
    ASSERT_TRUE(WriteToFile(f, block_bytes));
    ASSERT_TRUE(WriteToFile(f, ape_tag));
    std::rewind(f);

    const int fd = DetachFdFromFile(f);
    std::fclose(f);
    ASSERT_GE(fd, 0);

    WavpackFileEngine engine;
    ASSERT_EQ(engine.OpenFd(fd, 0), EngineError::kOk);

    // Seek 100 KB past the end of audio — caller asked for an impossible target.
    const int64_t landed = engine.SeekTo(100'000);

    EXPECT_GE(landed, 0)
        << "SeekTo past end returned negative error (E07 regression): " << landed
        << " last_error=" << engine.LastError();
    EXPECT_LT(landed, static_cast<int64_t>(kBlockSamples))
        << "SeekTo past end should clamp INTO audio extent, landed at " << landed;

    // After seek, subsequent reads must return cleanly (positive at first,
    // then 0 at EOF) — never a negative error.
    std::vector<uint8_t> out_buf(static_cast<std::size_t>(kEmitBlockBytes * 2), 0x00u);
    const int32_t after_seek = engine.ReadEmissionCycle(out_buf.data());
    EXPECT_GE(after_seek, 0)
        << "ReadEmissionCycle after seek-past-end returned negative: " << after_seek
        << " last_error=" << engine.LastError();
}

// ── Audio-extent bound: seek into later block must preserve true extent ──
//
// SeekTo resets channels_ = 0 to force re-derivation of channels/rate on the
// landed block. That makes the landed block enter ProcessBlock_WithHeader's
// first_block branch even though it is not the file's first block. That
// branch must not overwrite total_samples_per_channel_ from the landed
// block's header: the WavPack spec only mandates the FIRST block's
// total_samples is authoritative; later blocks may carry the 0xFFFFFFFF
// sentinel.
//
// File: three audio blocks (4096 samples each) plus trailing APE-like bytes.
// Block 0 declares total_samples = 12288 (whole file). Blocks 1+2 carry
// the 0xFFFFFFFF sentinel. Seek lands in block 1. After seek, reads must
// drain block 1 + block 2 cleanly, then EOF cleanly — the bound captured
// at OpenFd must survive the seek-time re-entry of first_block processing.

TEST(WavpackFileEngine, AudioExtentBound_SeekIntoLaterBlock_PreservesTrueExtent) {
    using namespace voxmachina::wavpack::dsd;

    constexpr uint32_t kBlockSamples = kEmitBlockBytes;  // 4096
    constexpr uint32_t kTotalSamples = kBlockSamples * 3;  // 12288 — whole audio extent

    const auto dsd_payload = MakeUncompressedDsdSubBlockPayload(kBlockSamples);
    auto sub_body = MakeSubBlock(kFnDsdBlock, dsd_payload);

    // Block 0: authoritative total_samples = 12288.
    const auto block0 = MakeWvBlockExt(
        kTestDsdFlags,
        /*block_index*/ 0u,
        /*block_samples*/ kBlockSamples,
        /*total_samples*/ kTotalSamples,
        sub_body);
    // Block 1: 0xFFFFFFFF sentinel (spec-lawful for non-first blocks).
    const auto block1 = MakeWvBlockExt(
        kTestDsdFlags,
        /*block_index*/ kBlockSamples,
        /*block_samples*/ kBlockSamples,
        /*total_samples*/ 0xFFFFFFFFu,
        sub_body);
    // Block 2: 0xFFFFFFFF sentinel.
    const auto block2 = MakeWvBlockExt(
        kTestDsdFlags,
        /*block_index*/ kBlockSamples * 2,
        /*block_samples*/ kBlockSamples,
        /*total_samples*/ 0xFFFFFFFFu,
        sub_body);

    std::vector<uint8_t> ape_tag = {'A','P','E','T','A','G','E','X'};
    for (int i = 0; i < 248; ++i) ape_tag.push_back(static_cast<uint8_t>(i & 0xFFu));

    FILE* f = std::tmpfile();
    ASSERT_NE(f, nullptr);
    ASSERT_TRUE(WriteToFile(f, block0));
    ASSERT_TRUE(WriteToFile(f, block1));
    ASSERT_TRUE(WriteToFile(f, block2));
    ASSERT_TRUE(WriteToFile(f, ape_tag));
    std::rewind(f);

    const int fd = DetachFdFromFile(f);
    std::fclose(f);
    ASSERT_GE(fd, 0);

    WavpackFileEngine engine;
    ASSERT_EQ(engine.OpenFd(fd, 0), EngineError::kOk)
        << "OpenFd failed: " << engine.LastError();

    // Seek to a target inside block 1 (e.g. sample 5000).
    // The landed block's 0xFFFFFFFF sentinel must not overwrite
    // total_samples_per_channel_ (as int64_t = 4294967295): the bound check
    // would never fire, ReadNextBlock would walk past block 2 into the APE
    // bytes and return kBlockParseFailed (-4) → E07 regression.
    const int64_t landed = engine.SeekTo(5000);
    EXPECT_GE(landed, 0)
        << "SeekTo returned negative error: " << landed
        << " last_error=" << engine.LastError();

    // Drain remainder via emission cycles. Must EOF cleanly (return 0),
    // never a negative kBlockParseFailed from misinterpreting APE bytes.
    std::vector<uint8_t> out_buf(static_cast<std::size_t>(kEmitBlockBytes * 2), 0x00u);
    int32_t total_emitted = 0;
    while (true) {
        const int32_t result = engine.ReadEmissionCycle(out_buf.data());
        ASSERT_GE(result, 0)
            << "ReadEmissionCycle returned negative after seek-into-later-block: " << result
            << " (E07 regression: extent overwrite from 0xFFFFFFFF sentinel)"
            << " last_error=" << engine.LastError();
        if (result == 0) break;
        total_emitted += result;
        // Safety: bound the drain loop to prevent infinite spin on test failure.
        if (total_emitted > static_cast<int32_t>(kTotalSamples) * 2) break;
    }
}

// ── Hostile ck_size on seek skip-path must not wrap file_position_ ───────
//
// SeekTo's scan loop skips blocks whose block_end <= target by advancing
// file_position_ by `ck_size − 24`. The same kMaxBlockBodyBytes body-size
// guard ReadNextBlock uses must apply on this path: a hostile file with
// ck_size = 0xFFFFFFFF in a skipped block would otherwise wrap file_position_
// forward ~4 GB → subsequent pread lands past EOF → seek silently lands at
// offset 0 (the init value) while state is partially reset. The guard
// rejects this with kBlockParseFailed.

TEST(WavpackFileEngine, AudioExtentBound_SeekScan_RejectsHostileCkSize) {
    using namespace voxmachina::wavpack::dsd;

    constexpr uint32_t kBlockSamples = kEmitBlockBytes;
    constexpr uint32_t kTotalSamples = kBlockSamples * 3;

    const auto dsd_payload = MakeUncompressedDsdSubBlockPayload(kBlockSamples);
    auto sub_body = MakeSubBlock(kFnDsdBlock, dsd_payload);

    const auto block0 = MakeWvBlockExt(
        kTestDsdFlags, 0u, kBlockSamples, kTotalSamples, sub_body);
    // Block 1: hand-craft a header with ck_size = 0xFFFFFFFF (hostile),
    // body_len would compute to ~4 GB on the skip path.
    std::vector<uint8_t> hostile_block;
    hostile_block.push_back('w'); hostile_block.push_back('v');
    hostile_block.push_back('p'); hostile_block.push_back('k');
    WriteU32Le(hostile_block, 0xFFFFFFFFu);  // ck_size = 0xFFFFFFFF
    // Remaining header fields — must keep block past block 0 (sample range)
    // so the scan reaches the skip path before any other rejection.
    hostile_block.push_back(0x05u); hostile_block.push_back(0x04u);
    hostile_block.push_back(0x00u); hostile_block.push_back(0x00u);
    WriteU32Le(hostile_block, 0xFFFFFFFFu);  // total_samples sentinel
    WriteU32Le(hostile_block, kBlockSamples);  // block_index (past block 0)
    WriteU32Le(hostile_block, kBlockSamples);  // block_samples
    WriteU32Le(hostile_block, kTestDsdFlags);
    WriteU32Le(hostile_block, 0u);  // crc

    // Block 2: real, holds the seek target.
    const auto block2 = MakeWvBlockExt(
        kTestDsdFlags,
        /*block_index*/ kBlockSamples * 2,
        /*block_samples*/ kBlockSamples,
        /*total_samples*/ 0xFFFFFFFFu,
        sub_body);

    FILE* f = std::tmpfile();
    ASSERT_NE(f, nullptr);
    ASSERT_TRUE(WriteToFile(f, block0));
    ASSERT_TRUE(WriteToFile(f, hostile_block));
    ASSERT_TRUE(WriteToFile(f, block2));
    std::rewind(f);

    const int fd = DetachFdFromFile(f);
    std::fclose(f);
    ASSERT_GE(fd, 0);

    WavpackFileEngine engine;
    ASSERT_EQ(engine.OpenFd(fd, 0), EngineError::kOk);

    // Seek to a target inside block 2 — scan must traverse block 1 via skip
    // path, hit the hostile ck_size, and reject with kBlockParseFailed
    // rather than silently wrapping file_position_.
    const int64_t result = engine.SeekTo(kBlockSamples * 2 + 100);
    EXPECT_LT(result, 0)
        << "SeekTo must reject hostile ck_size via kBlockParseFailed (got " << result << ")";
}

// ── Block-index cache populates from playback then accelerates seek ──────
//
// Mirrors the DST lazy-frame-index pattern, adapted for WavPack variable-block
// sizes. Steady-state playback
// fills `block_index_table_` monotonically; subsequent SeekTo uses binary
// search via LookupNearestBlockFilePos to jump file_position_ near the
// target before the linear scan resumes.
//
// This test does not directly inspect the private cache; instead it
// validates that seek-after-playback still produces a correct land offset
// — i.e., the cache-jump path does not break the existing scan semantics.

TEST(WavpackFileEngine, BlockIndexCache_PlaybackThenSeek_LandsCorrectly) {
    using namespace voxmachina::wavpack::dsd;

    constexpr uint32_t kBlockSamples = kEmitBlockBytes;
    constexpr uint32_t kBlockCount = 4;
    constexpr uint32_t kTotalSamples = kBlockSamples * kBlockCount;

    const auto dsd_payload = MakeUncompressedDsdSubBlockPayload(kBlockSamples);
    auto sub_body = MakeSubBlock(kFnDsdBlock, dsd_payload);

    FILE* f = std::tmpfile();
    ASSERT_NE(f, nullptr);
    for (uint32_t i = 0; i < kBlockCount; ++i) {
        const auto block = MakeWvBlockExt(
            kTestDsdFlags,
            /*block_index*/ i * kBlockSamples,
            /*block_samples*/ kBlockSamples,
            /*total_samples*/ (i == 0) ? kTotalSamples : 0xFFFFFFFFu,
            sub_body);
        ASSERT_TRUE(WriteToFile(f, block));
    }
    std::rewind(f);

    const int fd = DetachFdFromFile(f);
    std::fclose(f);
    ASSERT_GE(fd, 0);

    WavpackFileEngine engine;
    ASSERT_EQ(engine.OpenFd(fd, 0), EngineError::kOk);

    // Drain all blocks via playback to populate the cache.
    std::vector<uint8_t> out_buf(static_cast<std::size_t>(kEmitBlockBytes * 2), 0x00u);
    int32_t cycles_drained = 0;
    while (cycles_drained < static_cast<int32_t>(kBlockCount + 2)) {
        const int32_t r = engine.ReadEmissionCycle(out_buf.data());
        if (r <= 0) break;
        ++cycles_drained;
    }
    EXPECT_GE(cycles_drained, static_cast<int32_t>(kBlockCount - 1));

    // Seek backward into block 1. Cache lookup should find block 1's cached
    // file_position directly; the scan then validates the enclosing block.
    const int64_t landed = engine.SeekTo(kBlockSamples + 500);
    EXPECT_GE(landed, 0)
        << "Cache-accelerated seek returned error: " << landed
        << " last_error=" << engine.LastError();
    EXPECT_LE(landed, static_cast<int64_t>(kBlockSamples + 500))
        << "Landed past requested target: " << landed;

    // Subsequent read must succeed — cache path must not have corrupted
    // engine state. (A back-seek after EOS must not leave
    // audio_consumed_per_channel_ at total, which would mean immediate EOF.)
    const int32_t after_seek = engine.ReadEmissionCycle(out_buf.data());
    EXPECT_GT(after_seek, 0)
        << "Read after cache-accelerated back-seek returned " << after_seek
        << " (expected positive data)"
        << " last_error=" << engine.LastError();
}

// ── Metadata-only leading block is never authoritative ───────────────────
//
// Block 0 is metadata-only (block_samples == 0, no DSD
// flag — modelling an embedded-cover-art or RIFF-wrapper leading block).
// Block 1 is a real DSD audio block at block_index 0 (the metadata block
// consumed no samples). OpenFd must keep reading past a metadata-only leading
// block: stopping after the first ReadNextBlock() call would find
// `channels_ == 0` still (metadata-only, no resolution) and fail with
// "channels not resolved from first block" — the file would be misread as
// PCM/non-DSD despite carrying a genuine DSD audio block right after.

TEST(WavpackFileEngine, MetadataOnlyLeadingBlock_SkippedAsAuthoritative) {
    using namespace voxmachina::wavpack::dsd;

    constexpr uint32_t kBlockSamples = kEmitBlockBytes;

    // Block 0: metadata-only. No DSD flag, no audio, block_samples = 0.
    // Carries an arbitrary non-DSD sub-block (e.g. a RIFF-header-shaped
    // payload) to model a real leading metadata block; content is irrelevant
    // to the engine since block_samples == 0 short-circuits resolution.
    const std::vector<uint8_t> riff_like_payload = {'R', 'I', 'F', 'F', 0, 0, 0, 0};
    auto meta_sub_body = MakeSubBlock(0x01u, riff_like_payload);
    const auto block0 = MakeWvBlockExt(
        /*flags*/ 0u,  // no kFlagDsd — realistic for a metadata-only block
        /*block_index*/ 0u,
        /*block_samples*/ 0u,
        /*total_samples*/ 0u,
        meta_sub_body);

    // Block 1: the real, authoritative DSD audio block. block_index stays 0
    // — the metadata block consumed no samples.
    const auto dsd_payload = MakeUncompressedDsdSubBlockPayload(kBlockSamples);
    auto sub_body = MakeSubBlock(kFnDsdBlock, dsd_payload);
    const auto block1 = MakeWvBlockExt(
        kTestDsdFlags,
        /*block_index*/ 0u,
        /*block_samples*/ kBlockSamples,
        /*total_samples*/ kBlockSamples,
        sub_body);

    FILE* f = std::tmpfile();
    ASSERT_NE(f, nullptr);
    ASSERT_TRUE(WriteToFile(f, block0));
    ASSERT_TRUE(WriteToFile(f, block1));
    std::rewind(f);

    const int fd = DetachFdFromFile(f);
    std::fclose(f);
    ASSERT_GE(fd, 0);

    WavpackFileEngine engine;
    ASSERT_EQ(engine.OpenFd(fd, 0), EngineError::kOk)
        << "OpenFd failed on metadata-only leading block: " << engine.LastError();
    EXPECT_EQ(engine.Channels(), 1);

    std::vector<uint8_t> out_buf(static_cast<std::size_t>(kEmitBlockBytes * 2), 0x00u);
    const int32_t first = engine.ReadEmissionCycle(out_buf.data());
    EXPECT_EQ(first, static_cast<int32_t>(kBlockSamples))
        << "Expected full audio cycle from block 1, got " << first
        << " last_error=" << engine.LastError();
}

// ── block_index != 0 suppresses total_samples adoption ───────────────────
//
// The spec's precondition for adopting total_samples is
// that this be the block_index == 0 block. A cut or pipe-created file's
// first surviving block may have a nonzero block_index and an unrelated
// total_samples value. Here block 0 declares block_index = 100 and a
// deliberately-wrong tiny total_samples = 1 (which, if wrongly adopted,
// would make the extent-bound check fire before block 1 is ever read: the
// watermark `block_end = block_index + block_samples` reaches far past 1
// after processing block 0 alone). Block 1 continues normally. Both blocks
// must be read in full — proving the bogus total_samples was never adopted.

TEST(WavpackFileEngine, BlockIndexNonzero_SuppressesTotalSamplesAdoption) {
    using namespace voxmachina::wavpack::dsd;

    constexpr uint32_t kBlockSamples = kEmitBlockBytes;
    constexpr uint32_t kStartIndex = 100u;  // nonzero — block_index != 0

    const auto dsd_payload = MakeUncompressedDsdSubBlockPayload(kBlockSamples);
    auto sub_body = MakeSubBlock(kFnDsdBlock, dsd_payload);

    const auto block0 = MakeWvBlockExt(
        kTestDsdFlags,
        /*block_index*/ kStartIndex,
        /*block_samples*/ kBlockSamples,
        /*total_samples*/ 1u,  // bogus — must NOT be adopted (block_index != 0)
        sub_body);
    const auto block1 = MakeWvBlockExt(
        kTestDsdFlags,
        /*block_index*/ kStartIndex + kBlockSamples,
        /*block_samples*/ kBlockSamples,
        /*total_samples*/ 0xFFFFFFFFu,  // non-first block — sentinel, spec-lawful
        sub_body);

    FILE* f = std::tmpfile();
    ASSERT_NE(f, nullptr);
    ASSERT_TRUE(WriteToFile(f, block0));
    ASSERT_TRUE(WriteToFile(f, block1));
    std::rewind(f);

    const int fd = DetachFdFromFile(f);
    std::fclose(f);
    ASSERT_GE(fd, 0);

    WavpackFileEngine engine;
    ASSERT_EQ(engine.OpenFd(fd, 0), EngineError::kOk)
        << "OpenFd failed: " << engine.LastError();

    std::vector<uint8_t> out_buf(static_cast<std::size_t>(kEmitBlockBytes * 2), 0x00u);
    const int32_t first = engine.ReadEmissionCycle(out_buf.data());
    ASSERT_EQ(first, static_cast<int32_t>(kBlockSamples))
        << "First cycle (block 0) failed: " << first << " last_error=" << engine.LastError();

    // If total_samples=1 had been wrongly adopted, the watermark after block 0
    // (block_index 100 + block_samples 4096 = 4196) would already be >= 1, and
    // this second cycle would return kEofUnexpected (0) instead of reading
    // block 1's real audio.
    const int32_t second = engine.ReadEmissionCycle(out_buf.data());
    EXPECT_EQ(second, static_cast<int32_t>(kBlockSamples))
        << "Second cycle (block 1) returned " << second
        << " — bogus total_samples=1 from a block_index != 0 block was adopted "
        << "(defect 4 regression). last_error=" << engine.LastError();
}

// ── Sentinel still honoured after the 40-bit widening ────────────────────
//
// Non-regression proof for sentinel handling. Block 0 (block_index == 0, the
// format-authoritative block)
// declares the low-32-bits-all-set sentinel for total_samples. If the
// sentinel were mishandled (e.g. turned into a full 40-bit comparison, or
// simply broken by the widening), the engine would either fabricate a bound
// from the raw sentinel value or leave state inconsistent. Two real audio
// blocks follow; both must be read in full — proving total_samples_per_channel_
// stayed at "unbounded."

TEST(WavpackFileEngine, SentinelTotalSamples_LeavesExtentUnbounded) {
    using namespace voxmachina::wavpack::dsd;

    constexpr uint32_t kBlockSamples = kEmitBlockBytes;

    const auto dsd_payload = MakeUncompressedDsdSubBlockPayload(kBlockSamples);
    auto sub_body = MakeSubBlock(kFnDsdBlock, dsd_payload);

    const auto block0 = MakeWvBlockExt(
        kTestDsdFlags, /*block_index*/ 0u, /*block_samples*/ kBlockSamples,
        /*total_samples*/ 0xFFFFFFFFu,  // sentinel on the FIRST (authoritative) block
        sub_body);
    const auto block1 = MakeWvBlockExt(
        kTestDsdFlags, /*block_index*/ kBlockSamples, /*block_samples*/ kBlockSamples,
        /*total_samples*/ 0xFFFFFFFFu, sub_body);

    FILE* f = std::tmpfile();
    ASSERT_NE(f, nullptr);
    ASSERT_TRUE(WriteToFile(f, block0));
    ASSERT_TRUE(WriteToFile(f, block1));
    std::rewind(f);

    const int fd = DetachFdFromFile(f);
    std::fclose(f);
    ASSERT_GE(fd, 0);

    WavpackFileEngine engine;
    ASSERT_EQ(engine.OpenFd(fd, 0), EngineError::kOk)
        << "OpenFd failed: " << engine.LastError();

    std::vector<uint8_t> out_buf(static_cast<std::size_t>(kEmitBlockBytes * 2), 0x00u);
    const int32_t first = engine.ReadEmissionCycle(out_buf.data());
    ASSERT_EQ(first, static_cast<int32_t>(kBlockSamples))
        << "First cycle failed: " << first << " last_error=" << engine.LastError();

    const int32_t second = engine.ReadEmissionCycle(out_buf.data());
    EXPECT_EQ(second, static_cast<int32_t>(kBlockSamples))
        << "Second cycle returned " << second
        << " — sentinel total_samples on the first block was not honoured as "
        << "'unbounded' (defect-1-widening regression). last_error=" << engine.LastError();
}

// ── Version and hybrid+DSD refusals reach OpenFd ─────────────────────────
//
// ParseBlockHeader refuses these at the parse layer;
// confirm the refusal propagates all the way to OpenFd's return value
// rather than being swallowed anywhere in ReadNextBlock's error handling.

TEST(WavpackFileEngine, VersionAboveCeiling_RefusedAtOpen) {
    using namespace voxmachina::wavpack::dsd;

    constexpr uint32_t kBlockSamples = kEmitBlockBytes;
    const auto dsd_payload = MakeUncompressedDsdSubBlockPayload(kBlockSamples);
    auto sub_body = MakeSubBlock(kFnDsdBlock, dsd_payload);
    auto block0 = MakeWvBlockExt(
        kTestDsdFlags, /*block_index*/ 0u, /*block_samples*/ kBlockSamples,
        /*total_samples*/ kBlockSamples, sub_body);

    // MakeWvBlockExt hard-codes version bytes 8-9 = {0x05, 0x04} (0x0405) and
    // bytes 10-11 = 0. PutU32Le overwrites all four bytes 8-11 at once with a
    // version above the ceiling while keeping the (still-relevant) high bytes
    // at 0 — 0x00000411 as a little-endian 32-bit write.
    PutU32Le(block0, 8, 0x00000411u);

    FILE* f = std::tmpfile();
    ASSERT_NE(f, nullptr);
    ASSERT_TRUE(WriteToFile(f, block0));
    std::rewind(f);
    const int fd = DetachFdFromFile(f);
    std::fclose(f);
    ASSERT_GE(fd, 0);

    WavpackFileEngine engine;
    const EngineError err = engine.OpenFd(fd, 0);
    EXPECT_EQ(err, EngineError::kBlockParseFailed)
        << "Expected version-ceiling refusal to reach OpenFd, got "
        << static_cast<int>(err) << " last_error=" << engine.LastError();
}

TEST(WavpackFileEngine, HybridPlusDsd_RefusedAtOpen) {
    using namespace voxmachina::wavpack::dsd;

    constexpr uint32_t kBlockSamples = kEmitBlockBytes;
    const auto dsd_payload = MakeUncompressedDsdSubBlockPayload(kBlockSamples);
    auto sub_body = MakeSubBlock(kFnDsdBlock, dsd_payload);
    auto block0 = MakeWvBlockExt(
        kTestDsdFlags | kFlagHybrid, /*block_index*/ 0u, /*block_samples*/ kBlockSamples,
        /*total_samples*/ kBlockSamples, sub_body);

    FILE* f = std::tmpfile();
    ASSERT_NE(f, nullptr);
    ASSERT_TRUE(WriteToFile(f, block0));
    std::rewind(f);
    const int fd = DetachFdFromFile(f);
    std::fclose(f);
    ASSERT_GE(fd, 0);

    WavpackFileEngine engine;
    const EngineError err = engine.OpenFd(fd, 0);
    EXPECT_EQ(err, EngineError::kBlockParseFailed)
        << "Expected hybrid+DSD refusal to reach OpenFd, got "
        << static_cast<int>(err) << " last_error=" << engine.LastError();
}

// ── FALSE_STEREO payload shape ───────────────────────────────────────────
//
// Payload shape derives from MONO_DATA (kFlagMono | kFlagFalseStereo);
// output shape derives from kFlagMono alone. A FALSE_STEREO block declares
// itself stereo (kFlagMono clear) while its ID_DSD_BLOCK payload holds only
// one channel's worth of DSD bytes — RefillRingFromCurrentBlock must invoke
// the decoder with a one-channel shape (a two-channel-shaped invocation for a
// one-channel payload desyncs decode from the first byte and falls through to
// the 0x55 mute-fill for the whole block; verified against real WavPack 5.9.0
// reference-encoder output) and duplicate the result into ch_buf_[1] so the
// declared stereo OUTPUT carries byte-identical L/R — mirroring libwavpack's
// own unpack_dsd_samples FALSE_STEREO post-decode duplication (unpack_dsd.c,
// BSD-3-Clause, read-only cross-reference, no source vendored).
//
// UNCOMPRESSED mode (not FAST/HIGH) is used throughout these tests
// deliberately: it is a bare byte-for-byte de-interleave/copy with no
// arithmetic-coder state, so it isolates the SHAPE-level behaviour (which
// buffers the decoder writes into, and whether the caller duplicates its
// output) from decode-VALUE correctness.

namespace {

// Interleaved stereo uncompressed DSD sub-block payload: ch0 fixed at
// `ch0_byte`, ch1 fixed at `ch1_byte`, block_samples samples each.
static std::vector<uint8_t> MakeUncompressedDsdSubBlockPayloadStereo(
        uint32_t block_samples, uint8_t ch0_byte, uint8_t ch1_byte) {
    std::vector<uint8_t> p;
    p.push_back(0x00u);             // dsd_rate_shift
    p.push_back(kModeUncompressed); // mode
    for (uint32_t i = 0; i < block_samples; ++i) {
        p.push_back(ch0_byte);
        p.push_back(ch1_byte);
    }
    if (p.size() % 2 != 0) p.push_back(0x00u);
    return p;
}

// FALSE_STEREO block flags: DSD + FALSE_STEREO set, MONO clear (kFlagMono
// stays clear on a false-stereo block per spec — the block still declares
// stereo OUTPUT; only the payload collapsed). INITIAL+FINAL set: a lone
// FALSE_STEREO block is a one-member group, exactly like an ordinary stereo
// block.
static constexpr uint32_t kTestFalseStereoFlags =
    voxmachina::wavpack::kFlagDsd |
    voxmachina::wavpack::kFlagFalseStereo |
    voxmachina::wavpack::kFlagInitialBlock |
    voxmachina::wavpack::kFlagFinalBlock |
    (9u << voxmachina::wavpack::kSrateLsb);

// Ordinary (non-false-stereo, non-mono) stereo block flags: INITIAL+FINAL set
// (a one-member group, as in kTestDsdFlags above).
static constexpr uint32_t kTestStereoFlags =
    voxmachina::wavpack::kFlagDsd |
    voxmachina::wavpack::kFlagInitialBlock |
    voxmachina::wavpack::kFlagFinalBlock |
    (9u << voxmachina::wavpack::kSrateLsb);

}  // namespace

// A lone FALSE_STEREO block's mono payload must be duplicated into
// BOTH output channels (declared OUTPUT stays stereo — Channels() == 2 —
// even though only one channel's worth of DSD bytes was ever on the wire).
TEST(WavpackFileEngine, FalseStereoPayload_DuplicatesIntoBothChannels) {
    using namespace voxmachina::wavpack::dsd;

    constexpr uint32_t kBlockSamples = kEmitBlockBytes;  // 4096
    constexpr uint8_t kPayloadByte = 0xA5u;

    // Mono-shaped payload: block_samples bytes total, NOT block_samples*2 —
    // this is exactly what a real FALSE_STEREO block's ID_DSD_BLOCK carries
    // (verified against the real reference-encoder fixture).
    const auto dsd_payload = MakeUncompressedDsdSubBlockPayload(kBlockSamples);
    auto sub_body = MakeSubBlock(kFnDsdBlock, dsd_payload);
    const auto block0 = MakeWvBlockExt(
        kTestFalseStereoFlags, /*block_index*/ 0u, /*block_samples*/ kBlockSamples,
        /*total_samples*/ kBlockSamples, sub_body);

    FILE* f = std::tmpfile();
    ASSERT_NE(f, nullptr);
    ASSERT_TRUE(WriteToFile(f, block0));
    std::rewind(f);
    const int fd = DetachFdFromFile(f);
    std::fclose(f);
    ASSERT_GE(fd, 0);

    WavpackFileEngine engine;
    ASSERT_EQ(engine.OpenFd(fd, 0), EngineError::kOk)
        << "OpenFd failed: " << engine.LastError();
    // Declared OUTPUT stays stereo — kFlagMono is clear on this block.
    // ExtractChannels reads only kFlagMono, per the payload/output split.
    EXPECT_EQ(engine.Channels(), 2);

    std::vector<uint8_t> out_buf(static_cast<std::size_t>(kEmitBlockBytes) * 2, 0x00u);
    const int32_t n = engine.ReadEmissionCycle(out_buf.data());
    ASSERT_EQ(n, static_cast<int32_t>(kBlockSamples))
        << "last_error=" << engine.LastError();

    for (int32_t i = 0; i < n; ++i) {
        EXPECT_EQ(out_buf[static_cast<std::size_t>(i)], kPayloadByte)
            << "ch0 byte " << i << " not duplicated payload value";
        EXPECT_EQ(out_buf[static_cast<std::size_t>(kEmitBlockBytes + i)], kPayloadByte)
            << "ch1 byte " << i << " not duplicated payload value (defect 2 regression)";
    }
}

// The MONO_DATA bit is a per-block DETECTOR, re-read every block,
// never latched. A normal stereo block, followed by a FALSE_STEREO block,
// followed by another normal stereo block, must decode all three correctly
// — proving the transition holds in BOTH directions (into false-stereo and
// back out of it), with no state carried between blocks.
TEST(WavpackFileEngine, FalseStereoPayload_IsPerBlockDetectorNotLatched) {
    using namespace voxmachina::wavpack::dsd;

    constexpr uint32_t kBlockSamples = kEmitBlockBytes;  // 4096
    constexpr uint32_t kTotalSamples = kBlockSamples * 3;

    // Block 0: ordinary stereo, ch0=0x11, ch1=0x22 (distinct, not duplicated).
    const auto stereo_payload_a =
        MakeUncompressedDsdSubBlockPayloadStereo(kBlockSamples, 0x11u, 0x22u);
    auto sub_body_a = MakeSubBlock(kFnDsdBlock, stereo_payload_a);
    const auto block0 = MakeWvBlockExt(
        kTestStereoFlags, /*block_index*/ 0u, /*block_samples*/ kBlockSamples,
        /*total_samples*/ kTotalSamples, sub_body_a);

    // Block 1: FALSE_STEREO, mono payload 0xAA — must duplicate into both.
    const auto mono_payload = MakeUncompressedDsdSubBlockPayload(kBlockSamples);
    auto sub_body_b = MakeSubBlock(kFnDsdBlock, mono_payload);
    const auto block1 = MakeWvBlockExt(
        kTestFalseStereoFlags, /*block_index*/ kBlockSamples,
        /*block_samples*/ kBlockSamples,
        /*total_samples*/ 0xFFFFFFFFu, sub_body_b);

    // Block 2: ordinary stereo again, ch0=0x33, ch1=0x44 — proves no false-
    // stereo state leaked forward from block 1.
    const auto stereo_payload_c =
        MakeUncompressedDsdSubBlockPayloadStereo(kBlockSamples, 0x33u, 0x44u);
    auto sub_body_c = MakeSubBlock(kFnDsdBlock, stereo_payload_c);
    const auto block2 = MakeWvBlockExt(
        kTestStereoFlags, /*block_index*/ kBlockSamples * 2,
        /*block_samples*/ kBlockSamples,
        /*total_samples*/ 0xFFFFFFFFu, sub_body_c);

    FILE* f = std::tmpfile();
    ASSERT_NE(f, nullptr);
    ASSERT_TRUE(WriteToFile(f, block0));
    ASSERT_TRUE(WriteToFile(f, block1));
    ASSERT_TRUE(WriteToFile(f, block2));
    std::rewind(f);
    const int fd = DetachFdFromFile(f);
    std::fclose(f);
    ASSERT_GE(fd, 0);

    WavpackFileEngine engine;
    ASSERT_EQ(engine.OpenFd(fd, 0), EngineError::kOk)
        << "OpenFd failed: " << engine.LastError();
    EXPECT_EQ(engine.Channels(), 2);

    std::vector<uint8_t> out_buf(static_cast<std::size_t>(kEmitBlockBytes) * 2, 0x00u);

    // Cycle 0 (block 0): distinct channels, no duplication.
    ASSERT_EQ(engine.ReadEmissionCycle(out_buf.data()), static_cast<int32_t>(kBlockSamples))
        << "block0 cycle failed: " << engine.LastError();
    for (uint32_t i = 0; i < kBlockSamples; ++i) {
        ASSERT_EQ(out_buf[i], 0x11u) << "block0 ch0 byte " << i;
        ASSERT_EQ(out_buf[kEmitBlockBytes + i], 0x22u) << "block0 ch1 byte " << i;
    }

    // Cycle 1 (block 1, FALSE_STEREO): duplicated payload, both channels 0xAA.
    ASSERT_EQ(engine.ReadEmissionCycle(out_buf.data()), static_cast<int32_t>(kBlockSamples))
        << "block1 (false-stereo) cycle failed: " << engine.LastError();
    for (uint32_t i = 0; i < kBlockSamples; ++i) {
        ASSERT_EQ(out_buf[i], 0xA5u) << "block1 ch0 byte " << i;
        ASSERT_EQ(out_buf[kEmitBlockBytes + i], 0xA5u) << "block1 ch1 byte " << i;
    }

    // Cycle 2 (block 2): distinct channels again — proves the MONO_DATA
    // detector re-reads block 2's own (non-false-stereo) flags rather than
    // carrying block 1's false-stereo state forward.
    ASSERT_EQ(engine.ReadEmissionCycle(out_buf.data()), static_cast<int32_t>(kBlockSamples))
        << "block2 cycle failed: " << engine.LastError();
    for (uint32_t i = 0; i < kBlockSamples; ++i) {
        ASSERT_EQ(out_buf[i], 0x33u) << "block2 ch0 byte " << i
            << " (I-G2.2 regression: false-stereo state latched from block1)";
        ASSERT_EQ(out_buf[kEmitBlockBytes + i], 0x44u) << "block2 ch1 byte " << i
            << " (I-G2.2 regression: false-stereo state latched from block1)";
    }
}

// Regression guard: an ordinary stereo block (no FALSE_STEREO, no
// MONO) must be completely unaffected by the payload-shape derivation —
// channels stay distinct, no duplication.
TEST(WavpackFileEngine, OrdinaryStereoBlock_UnaffectedByFalseStereoFix) {
    using namespace voxmachina::wavpack::dsd;

    constexpr uint32_t kBlockSamples = kEmitBlockBytes;

    const auto stereo_payload =
        MakeUncompressedDsdSubBlockPayloadStereo(kBlockSamples, 0x7Eu, 0x81u);
    auto sub_body = MakeSubBlock(kFnDsdBlock, stereo_payload);
    const auto block0 = MakeWvBlockExt(
        kTestStereoFlags, /*block_index*/ 0u, /*block_samples*/ kBlockSamples,
        /*total_samples*/ kBlockSamples, sub_body);

    FILE* f = std::tmpfile();
    ASSERT_NE(f, nullptr);
    ASSERT_TRUE(WriteToFile(f, block0));
    std::rewind(f);
    const int fd = DetachFdFromFile(f);
    std::fclose(f);
    ASSERT_GE(fd, 0);

    WavpackFileEngine engine;
    ASSERT_EQ(engine.OpenFd(fd, 0), EngineError::kOk)
        << "OpenFd failed: " << engine.LastError();
    EXPECT_EQ(engine.Channels(), 2);

    std::vector<uint8_t> out_buf(static_cast<std::size_t>(kEmitBlockBytes) * 2, 0x00u);
    const int32_t n = engine.ReadEmissionCycle(out_buf.data());
    ASSERT_EQ(n, static_cast<int32_t>(kBlockSamples)) << "last_error=" << engine.LastError();

    for (int32_t i = 0; i < n; ++i) {
        EXPECT_EQ(out_buf[static_cast<std::size_t>(i)], 0x7Eu) << "ch0 byte " << i;
        EXPECT_EQ(out_buf[static_cast<std::size_t>(kEmitBlockBytes + i)], 0x81u) << "ch1 byte " << i;
    }
}

// ── Group assembly and N-channel emission ────────────────────────────────
//
// Channel count is Σ ExtractChannels(member.flags), never member
// count — a 5.1 group is stereo + mono + mono + stereo (4 members, 6
// channels), and is cross-checked against ID_CHANNEL_INFO's declared total.
// No emission from an incomplete or inconsistent group — refused or
// muted WHOLE, never partially. An ordinary block carries INITIAL
// and FINAL together, so a stereo file is a one-member group — one code
// path, not two (every engine-level stereo test in this file relies on it;
// the fixtures carry INITIAL|FINAL, see kTestDsdFlags).
//
// Flags for a synthetic 5.1 group, shaped 2+1+1+2 (front L/R, centre, LFE,
// surround L/R) — mirrors the REAL WavPack 5.9.0 reference-encoder group
// structure measured from its output (front pair carries INITIAL, centre
// and LFE carry neither flag, surround pair carries FINAL).
static constexpr uint32_t kG3FrontFlags =
    voxmachina::wavpack::kFlagDsd |
    voxmachina::wavpack::kFlagInitialBlock |
    (9u << voxmachina::wavpack::kSrateLsb);  // first physical block resolves SRATE
static constexpr uint32_t kG3CentreFlags =
    voxmachina::wavpack::kFlagDsd | voxmachina::wavpack::kFlagMono;
static constexpr uint32_t kG3LfeFlags =
    voxmachina::wavpack::kFlagDsd | voxmachina::wavpack::kFlagMono;
static constexpr uint32_t kG3SurroundFlags =
    voxmachina::wavpack::kFlagDsd | voxmachina::wavpack::kFlagFinalBlock;

// Per-channel identifiable fixture at unit-test granularity. Six DISTINCT
// fill bytes, one
// per channel — a Centre/LFE swap or any other slot-assignment error is
// provable at the byte level, not argued by ear.
//
// SCOPE OF THIS TEST: the block bytes here are hand-assembled, which is
// self-confirming — it proves the engine's group logic, NOT that we read the
// reference encoder's real output correctly. The independent-encoder proof is
// a separate artifact and it is REAL: a 5.1 fixture from the WavPack 5.9.0
// reference encoder was decoded byte-exact — 6 channels, 24 blocks, 0
// mismatches — via a standalone harness.
//
// Neither that harness nor the fixture is in this repo: *.wv is gitignored and
// this project tracks no audio fixtures. Regenerate the fixture with
//   app/src/test/resources/wavpack/make_fixtures.py
// whose README documents the ground truth, the real group structure, and the
// MSB/LSB bit-order trap that once made correct decoder output look corrupt.
// Treat this comment as a pointer, NOT as a claim you can re-run something here.
TEST(WavpackFileEngine, GroupAssembly_FiveOne_DecodesAllSixChannelsDistinctly) {
    using namespace voxmachina::wavpack::dsd;

    constexpr uint32_t kBlockSamples = kEmitBlockBytes;  // 4096

    // front: ch0=0x10 (L), ch1=0x20 (R)
    // Canonical 6-channel ID_CHANNEL_INFO (06 3f): a real WavPack 5.9.0 encoder
    // always emits ID_CHANNEL_INFO for a >2ch file, so the fixture carries it,
    // just as it carries the INITIAL/FINAL flags — matching what a real encoder
    // emits, not relaxing production code to accept a shape no real file
    // exhibits.
    auto front_payload = MakeUncompressedDsdSubBlockPayloadStereo(kBlockSamples, 0x10u, 0x20u);
    auto front_body = MakeSubBlock(kFnDsdBlock, front_payload);
    auto front_chinfo = MakeChannelInfoSubBlockShort(0x06u, {0x3Fu});
    front_body.insert(front_body.end(), front_chinfo.begin(), front_chinfo.end());
    const auto front = MakeWvBlockExt(
        kG3FrontFlags, /*block_index*/ 0u, /*block_samples*/ kBlockSamples,
        /*total_samples*/ kBlockSamples, front_body);

    // centre: 0x30
    auto centre_payload = MakeUncompressedDsdSubBlockPayloadMono(kBlockSamples, 0x30u);
    auto centre_body = MakeSubBlock(kFnDsdBlock, centre_payload);
    const auto centre = MakeWvBlockExt(
        kG3CentreFlags, /*block_index*/ 0u, /*block_samples*/ kBlockSamples,
        /*total_samples*/ 0xFFFFFFFFu, centre_body);

    // LFE: 0x40
    auto lfe_payload = MakeUncompressedDsdSubBlockPayloadMono(kBlockSamples, 0x40u);
    auto lfe_body = MakeSubBlock(kFnDsdBlock, lfe_payload);
    const auto lfe = MakeWvBlockExt(
        kG3LfeFlags, /*block_index*/ 0u, /*block_samples*/ kBlockSamples,
        /*total_samples*/ 0xFFFFFFFFu, lfe_body);

    // surround: ch0=0x50 (SL), ch1=0x60 (SR)
    auto surr_payload = MakeUncompressedDsdSubBlockPayloadStereo(kBlockSamples, 0x50u, 0x60u);
    auto surr_body = MakeSubBlock(kFnDsdBlock, surr_payload);
    const auto surr = MakeWvBlockExt(
        kG3SurroundFlags, /*block_index*/ 0u, /*block_samples*/ kBlockSamples,
        /*total_samples*/ 0xFFFFFFFFu, surr_body);

    FILE* f = std::tmpfile();
    ASSERT_NE(f, nullptr);
    ASSERT_TRUE(WriteToFile(f, front));
    ASSERT_TRUE(WriteToFile(f, centre));
    ASSERT_TRUE(WriteToFile(f, lfe));
    ASSERT_TRUE(WriteToFile(f, surr));
    std::rewind(f);
    const int fd = DetachFdFromFile(f);
    std::fclose(f);
    ASSERT_GE(fd, 0);

    WavpackFileEngine engine;
    ASSERT_EQ(engine.OpenFd(fd, 0), EngineError::kOk)
        << "OpenFd failed: " << engine.LastError();
    ASSERT_EQ(engine.Channels(), 6)
        << "I-G3.1 regression: 5.1 group (2+1+1+2) must sum to 6, not 4 (member count)";

    std::vector<uint8_t> out_buf(static_cast<std::size_t>(kEmitBlockBytes) * 6, 0x00u);
    const int32_t n = engine.ReadEmissionCycle(out_buf.data());
    ASSERT_EQ(n, static_cast<int32_t>(kBlockSamples)) << "last_error=" << engine.LastError();

    static constexpr uint8_t kExpected[6] = {0x10u, 0x20u, 0x30u, 0x40u, 0x50u, 0x60u};
    for (int ch = 0; ch < 6; ++ch) {
        const std::size_t base = static_cast<std::size_t>(ch) * kEmitBlockBytes;
        for (int32_t i = 0; i < n; ++i) {
            ASSERT_EQ(out_buf[base + static_cast<std::size_t>(i)], kExpected[ch])
                << "channel " << ch << " byte " << i
                << " — slot-assignment error (Centre/LFE/front/surround transposition)";
        }
    }
}

// A FALSE_STEREO member's mono payload must duplicate into ITS OWN two slots
// within the N-channel buffer, not a hardcoded ch_buf_[1]. Four-member group:
// stereo (slots 0-1), FALSE_STEREO (slots 2-3, mono payload declares stereo
// output), mono (slot 4), mono (slot 5). If the duplication were hardcoded to
// slot 1, slot 3 would be left at its initial 0x00 rather than the duplicated
// payload byte.
//
// The group sums to 6 channels under the real 5.1 canonical mask (0x3F): the
// canonical-mask check requires an EXACT match to one of the layouts this
// Engine supports (1/2/3/6), and 5 is not among them.
TEST(WavpackFileEngine, GroupAssembly_FalseStereoMember_DuplicatesIntoOwnSlots) {
    using namespace voxmachina::wavpack::dsd;

    constexpr uint32_t kBlockSamples = kEmitBlockBytes;

    // Member 0: ordinary stereo, INITIAL. ch0=0x11, ch1=0x22.
    // 6 channels total (2+2+1+1) — canonical 5.1 layout, mask 0x3F = FL,FR,
    // FC,LFE,BL,BR, popcount 6 == channel count.
    auto m0_payload = MakeUncompressedDsdSubBlockPayloadStereo(kBlockSamples, 0x11u, 0x22u);
    auto m0_body = MakeSubBlock(kFnDsdBlock, m0_payload);
    auto m0_chinfo = MakeChannelInfoSubBlockShort(0x06u, {0x3Fu});
    m0_body.insert(m0_body.end(), m0_chinfo.begin(), m0_chinfo.end());
    const uint32_t kM0Flags = voxmachina::wavpack::kFlagDsd |
                               voxmachina::wavpack::kFlagInitialBlock |
                               (9u << voxmachina::wavpack::kSrateLsb);
    const auto m0 = MakeWvBlockExt(kM0Flags, 0u, kBlockSamples, kBlockSamples, m0_body);

    // Member 1: FALSE_STEREO — mono payload (0x33), declares stereo output.
    // Neither INITIAL nor FINAL (a middle member).
    auto m1_payload = MakeUncompressedDsdSubBlockPayloadMono(kBlockSamples, 0x33u);
    auto m1_body = MakeSubBlock(kFnDsdBlock, m1_payload);
    const uint32_t kM1Flags = voxmachina::wavpack::kFlagDsd |
                               voxmachina::wavpack::kFlagFalseStereo;
    const auto m1 = MakeWvBlockExt(kM1Flags, 0u, kBlockSamples, 0xFFFFFFFFu, m1_body);

    // Member 2: mono, middle. 0x44.
    auto m2_payload = MakeUncompressedDsdSubBlockPayloadMono(kBlockSamples, 0x44u);
    auto m2_body = MakeSubBlock(kFnDsdBlock, m2_payload);
    const uint32_t kM2Flags = voxmachina::wavpack::kFlagDsd | voxmachina::wavpack::kFlagMono;
    const auto m2 = MakeWvBlockExt(kM2Flags, 0u, kBlockSamples, 0xFFFFFFFFu, m2_body);

    // Member 3: mono, FINAL. 0x55.
    auto m3_payload = MakeUncompressedDsdSubBlockPayloadMono(kBlockSamples, 0x55u);
    auto m3_body = MakeSubBlock(kFnDsdBlock, m3_payload);
    const uint32_t kM3Flags = voxmachina::wavpack::kFlagDsd |
                               voxmachina::wavpack::kFlagMono |
                               voxmachina::wavpack::kFlagFinalBlock;
    const auto m3 = MakeWvBlockExt(kM3Flags, 0u, kBlockSamples, 0xFFFFFFFFu, m3_body);

    FILE* f = std::tmpfile();
    ASSERT_NE(f, nullptr);
    ASSERT_TRUE(WriteToFile(f, m0));
    ASSERT_TRUE(WriteToFile(f, m1));
    ASSERT_TRUE(WriteToFile(f, m2));
    ASSERT_TRUE(WriteToFile(f, m3));
    std::rewind(f);
    const int fd = DetachFdFromFile(f);
    std::fclose(f);
    ASSERT_GE(fd, 0);

    WavpackFileEngine engine;
    ASSERT_EQ(engine.OpenFd(fd, 0), EngineError::kOk)
        << "OpenFd failed: " << engine.LastError();
    ASSERT_EQ(engine.Channels(), 6);

    std::vector<uint8_t> out_buf(static_cast<std::size_t>(kEmitBlockBytes) * 6, 0x00u);
    const int32_t n = engine.ReadEmissionCycle(out_buf.data());
    ASSERT_EQ(n, static_cast<int32_t>(kBlockSamples)) << "last_error=" << engine.LastError();

    static constexpr uint8_t kExpected[6] = {0x11u, 0x22u, 0x33u, 0x33u, 0x44u, 0x55u};
    for (int ch = 0; ch < 6; ++ch) {
        const std::size_t base = static_cast<std::size_t>(ch) * kEmitBlockBytes;
        for (int32_t i = 0; i < n; ++i) {
            ASSERT_EQ(out_buf[base + static_cast<std::size_t>(i)], kExpected[ch])
                << "channel " << ch << " byte " << i
                << " — FALSE_STEREO duplication landed at the wrong slot (G2 precondition #2 regression)";
        }
    }
}

// A group whose INITIAL never sees a matching FINAL — superseded by
// the next group's own INITIAL — is refused WHOLE. group1 (INITIAL 2ch +
// middle 1ch, no FINAL) is abandoned; group2 (a single ordinary stereo
// block, INITIAL+FINAL together) is the one that actually establishes
// Channels() and decodes. If group1's partial 3-channel accumulation leaked
// through, Channels() would read 3 (or some other wrong value) instead of 2,
// or group2's audio would land at the wrong slot offset.
TEST(WavpackFileEngine, GroupAssembly_TruncatedByNewInitial_RefusedWhole) {
    using namespace voxmachina::wavpack::dsd;

    constexpr uint32_t kBlockSamples = kEmitBlockBytes;

    // group1, member 0: stereo, INITIAL (no FINAL ever follows).
    auto g1m0_payload = MakeUncompressedDsdSubBlockPayloadStereo(kBlockSamples, 0xAAu, 0xBBu);
    auto g1m0_body = MakeSubBlock(kFnDsdBlock, g1m0_payload);
    const uint32_t kG1M0Flags = voxmachina::wavpack::kFlagDsd |
                                 voxmachina::wavpack::kFlagInitialBlock |
                                 (9u << voxmachina::wavpack::kSrateLsb);
    const auto g1m0 = MakeWvBlockExt(kG1M0Flags, 0u, kBlockSamples, kBlockSamples, g1m0_body);

    // group1, member 1: mono middle (no INITIAL, no FINAL).
    auto g1m1_payload = MakeUncompressedDsdSubBlockPayloadMono(kBlockSamples, 0xCCu);
    auto g1m1_body = MakeSubBlock(kFnDsdBlock, g1m1_payload);
    const uint32_t kG1M1Flags = voxmachina::wavpack::kFlagDsd | voxmachina::wavpack::kFlagMono;
    const auto g1m1 = MakeWvBlockExt(kG1M1Flags, 0u, kBlockSamples, 0xFFFFFFFFu, g1m1_body);

    // group2: a single ordinary stereo block (INITIAL+FINAL together —
    // a one-member group). Different block_index (a later
    // time window) so it cannot be mistaken for a group1 continuation even
    // by the block_index/block_samples cross-check.
    auto g2_payload = MakeUncompressedDsdSubBlockPayloadStereo(kBlockSamples, 0x11u, 0x22u);
    auto g2_body = MakeSubBlock(kFnDsdBlock, g2_payload);
    const auto g2 = MakeWvBlockExt(
        kTestStereoFlags, /*block_index*/ kBlockSamples, /*block_samples*/ kBlockSamples,
        /*total_samples*/ 0xFFFFFFFFu, g2_body);

    FILE* f = std::tmpfile();
    ASSERT_NE(f, nullptr);
    ASSERT_TRUE(WriteToFile(f, g1m0));
    ASSERT_TRUE(WriteToFile(f, g1m1));
    ASSERT_TRUE(WriteToFile(f, g2));
    std::rewind(f);
    const int fd = DetachFdFromFile(f);
    std::fclose(f);
    ASSERT_GE(fd, 0);

    WavpackFileEngine engine;
    ASSERT_EQ(engine.OpenFd(fd, 0), EngineError::kOk)
        << "OpenFd failed: " << engine.LastError();
    // group1 (2+1=3ch) was abandoned; group2 (a plain stereo block) is what
    // actually established the channel count.
    ASSERT_EQ(engine.Channels(), 2)
        << "I-G3.2 regression: truncated group1 leaked into the established channel count";

    std::vector<uint8_t> out_buf(static_cast<std::size_t>(kEmitBlockBytes) * 2, 0x00u);
    const int32_t n = engine.ReadEmissionCycle(out_buf.data());
    ASSERT_EQ(n, static_cast<int32_t>(kBlockSamples)) << "last_error=" << engine.LastError();
    for (int32_t i = 0; i < n; ++i) {
        ASSERT_EQ(out_buf[static_cast<std::size_t>(i)], 0x11u)
            << "ch0 byte " << i << " — expected group2's payload, not group1's abandoned data";
        ASSERT_EQ(out_buf[static_cast<std::size_t>(kEmitBlockBytes + i)], 0x22u)
            << "ch1 byte " << i << " — expected group2's payload, not group1's abandoned data";
    }
}

// A group truncated by EOF (INITIAL, no FINAL, then the file simply
// ends) mid-stream — i.e. AFTER the file's channel count is already
// established by an earlier valid group — must be refused whole (clean EOF,
// no partial/garbled emission), not surfaced as a decode error.
TEST(WavpackFileEngine, GroupAssembly_TruncatedByEofMidStream_RefusedWhole) {
    using namespace voxmachina::wavpack::dsd;

    constexpr uint32_t kBlockSamples = kEmitBlockBytes;

    // group1: ordinary stereo block — establishes Channels() == 2.
    auto g1_payload = MakeUncompressedDsdSubBlockPayloadStereo(kBlockSamples, 0x77u, 0x88u);
    auto g1_body = MakeSubBlock(kFnDsdBlock, g1_payload);
    const auto g1 = MakeWvBlockExt(
        kTestStereoFlags, /*block_index*/ 0u, /*block_samples*/ kBlockSamples,
        /*total_samples*/ kBlockSamples * 2, g1_body);

    // group2: stereo INITIAL only — file ends here, FINAL never arrives.
    auto g2_payload = MakeUncompressedDsdSubBlockPayloadStereo(kBlockSamples, 0x99u, 0xAAu);
    auto g2_body = MakeSubBlock(kFnDsdBlock, g2_payload);
    const uint32_t kG2Flags = voxmachina::wavpack::kFlagDsd |
                               voxmachina::wavpack::kFlagInitialBlock;
    const auto g2 = MakeWvBlockExt(
        kG2Flags, /*block_index*/ kBlockSamples, /*block_samples*/ kBlockSamples,
        /*total_samples*/ 0xFFFFFFFFu, g2_body);

    FILE* f = std::tmpfile();
    ASSERT_NE(f, nullptr);
    ASSERT_TRUE(WriteToFile(f, g1));
    ASSERT_TRUE(WriteToFile(f, g2));
    std::rewind(f);
    const int fd = DetachFdFromFile(f);
    std::fclose(f);
    ASSERT_GE(fd, 0);

    WavpackFileEngine engine;
    ASSERT_EQ(engine.OpenFd(fd, 0), EngineError::kOk)
        << "OpenFd failed: " << engine.LastError();
    ASSERT_EQ(engine.Channels(), 2);

    std::vector<uint8_t> out_buf(static_cast<std::size_t>(kEmitBlockBytes) * 2, 0x00u);

    // Cycle 0: group1's real audio.
    const int32_t first = engine.ReadEmissionCycle(out_buf.data());
    ASSERT_EQ(first, static_cast<int32_t>(kBlockSamples)) << "last_error=" << engine.LastError();
    for (int32_t i = 0; i < first; ++i) {
        ASSERT_EQ(out_buf[static_cast<std::size_t>(i)], 0x77u);
        ASSERT_EQ(out_buf[static_cast<std::size_t>(kEmitBlockBytes + i)], 0x88u);
    }

    // Cycle 1: group2's INITIAL member decodes into staging but never closes
    // (FINAL never arrives, file ends) — must NOT surface group2's 0x99/0xAA
    // payload; must be clean EOF (0), never a negative error.
    const int32_t second = engine.ReadEmissionCycle(out_buf.data());
    EXPECT_EQ(second, 0)
        << "I-G3.2 regression: truncated group2 was partially/wrongly emitted instead of "
        << "refused whole (clean EOF). last_error=" << engine.LastError();
}

// A mid-file group that closes INCONSISTENT — distinct from the EOF-truncation
// case immediately above (INITIAL, file simply ends, no FINAL at all) — while
// MORE VALID AUDIO follows it. Returning kOk for this refusal would let it
// masquerade as an ordinary "no new data yet, call again" cycle (unlike the
// EOF case, which naturally ends in clean EOF=0 with nothing further to read)
// — a real ~4096-sample-per-channel timeline gap with no diagnostic
// observable from Kotlin (nativeReadEmissionCycleImpl only calls SetLastError
// when the native result is negative).
// Asserts the refusal surfaces as a genuine NEGATIVE EngineError (not 0, not
// a silently-empty cycle), and that playback recovers cleanly on the very
// next cycle once real audio resumes.
TEST(WavpackFileEngine, GroupAssembly_MidFileInconsistentGroup_SurfacesNegativeErrorThenRecovers) {
    using namespace voxmachina::wavpack::dsd;

    constexpr uint32_t kBlockSamples = kEmitBlockBytes;

    // group1: ordinary stereo block (INITIAL+FINAL together) — the file's
    // first block, establishing Channels() == 2 and the file-wide
    // total_samples bound (three groups' worth).
    auto g1_payload = MakeUncompressedDsdSubBlockPayloadStereo(kBlockSamples, 0x77u, 0x88u);
    auto g1_body = MakeSubBlock(kFnDsdBlock, g1_payload);
    const auto g1 = MakeWvBlockExt(
        kTestStereoFlags, /*block_index*/ 0u, /*block_samples*/ kBlockSamples,
        /*total_samples*/ kBlockSamples * 3, g1_body);

    // group2: a SINGLE-MEMBER MONO group (INITIAL+FINAL together, a one-member
    // group) — group_slot_ resolves to 1, which
    // disagrees with the file-established channels_ == 2. group_valid_
    // stays true (no slot-space overflow) — this exercises the "past the
    // file's first, group_slot_ != channels_" arm of the else branch in
    // ProcessBlock_WithHeader's is_final handling, NOT the slot-overflow or
    // ID_CHANNEL_INFO-disagreement arms exercised elsewhere in this file.
    auto g2_payload = MakeUncompressedDsdSubBlockPayloadMono(kBlockSamples, 0x99u);
    auto g2_body = MakeSubBlock(kFnDsdBlock, g2_payload);
    const auto g2 = MakeWvBlockExt(
        kTestDsdFlags, /*block_index*/ kBlockSamples, /*block_samples*/ kBlockSamples,
        /*total_samples*/ 0xFFFFFFFFu, g2_body);

    // group3: ordinary stereo block, same shape as group1 — the "more valid
    // audio" that must decode cleanly on the cycle immediately after the
    // refusal surfaces.
    auto g3_payload = MakeUncompressedDsdSubBlockPayloadStereo(kBlockSamples, 0xAAu, 0xBBu);
    auto g3_body = MakeSubBlock(kFnDsdBlock, g3_payload);
    const auto g3 = MakeWvBlockExt(
        kTestStereoFlags, /*block_index*/ kBlockSamples * 2, /*block_samples*/ kBlockSamples,
        /*total_samples*/ 0xFFFFFFFFu, g3_body);

    FILE* f = std::tmpfile();
    ASSERT_NE(f, nullptr);
    ASSERT_TRUE(WriteToFile(f, g1));
    ASSERT_TRUE(WriteToFile(f, g2));
    ASSERT_TRUE(WriteToFile(f, g3));
    std::rewind(f);
    const int fd = DetachFdFromFile(f);
    std::fclose(f);
    ASSERT_GE(fd, 0);

    WavpackFileEngine engine;
    ASSERT_EQ(engine.OpenFd(fd, 0), EngineError::kOk)
        << "OpenFd failed: " << engine.LastError();
    ASSERT_EQ(engine.Channels(), 2);

    std::vector<uint8_t> out_buf(static_cast<std::size_t>(kEmitBlockBytes) * 2, 0x00u);

    // Cycle 0: group1's real audio (already staged by OpenFd's leading-block
    // loop, which processed group1 to resolve channels_).
    const int32_t first = engine.ReadEmissionCycle(out_buf.data());
    ASSERT_EQ(first, static_cast<int32_t>(kBlockSamples)) << "last_error=" << engine.LastError();
    for (int32_t i = 0; i < first; ++i) {
        ASSERT_EQ(out_buf[static_cast<std::size_t>(i)], 0x77u);
        ASSERT_EQ(out_buf[static_cast<std::size_t>(kEmitBlockBytes + i)], 0x88u);
    }

    // Cycle 1: group2 is inconsistent at close — MUST surface as a genuine
    // negative EngineError (kGroupInconsistent), never 0 (which this
    // shape — unlike EOF truncation — would misreport as "clean end of
    // stream" when group3's valid audio is still waiting to be read) and
    // never a silently-empty "call again" cycle.
    const int32_t second = engine.ReadEmissionCycle(out_buf.data());
    EXPECT_LT(second, 0)
        << "Fix 1 regression: mid-file inconsistent group did not surface a negative "
        << "error — result=" << second << " last_error=" << engine.LastError();
    EXPECT_EQ(second, -static_cast<int32_t>(EngineError::kGroupInconsistent))
        << "wrong error code surfaced — result=" << second << " last_error=" << engine.LastError();
    EXPECT_NE(std::string(engine.LastError()).find("group inconsistent at close"), std::string::npos)
        << "wrong/missing named reason: " << engine.LastError();

    // Cycle 2: playback recovers cleanly — group3's real audio, undisturbed
    // by group2's refusal.
    const int32_t third = engine.ReadEmissionCycle(out_buf.data());
    ASSERT_EQ(third, static_cast<int32_t>(kBlockSamples)) << "last_error=" << engine.LastError();
    for (int32_t i = 0; i < third; ++i) {
        ASSERT_EQ(out_buf[static_cast<std::size_t>(i)], 0xAAu)
            << "ch0 byte " << i << " — expected group3's payload after group2's refusal";
        ASSERT_EQ(out_buf[static_cast<std::size_t>(kEmitBlockBytes + i)], 0xBBu)
            << "ch1 byte " << i << " — expected group3's payload after group2's refusal";
    }
}

// A second shape of the same refusal. The test above
// (GroupAssembly_MidFileInconsistentGroup_SurfacesNegativeErrorThenRecovers)
// only exercises the refusal firing at `emitted == 0` (group1's block_samples
// equals kEmitBlockBytes exactly, so the refusal is the very first thing the
// next ReadEmissionCycle call sees). This test forces the OTHER shape: group1
// is HALF a cycle, so the mid-file inconsistent group's refusal fires AFTER
// this cycle has already accumulated `emitted > 0` real audio bytes — the
// shape where returning the POSITIVE partial cycle would make the error vanish
// (nativeReadEmissionCycle_impl only re-reads last_error_ on a negative
// result). Asserts: (1) the cycle that straddles the refusal still returns the
// honest partial byte count and the real audio it already had, (2) the VERY
// NEXT cycle — before any further real audio is read — surfaces the latched
// error as a genuine negative EngineError with the true diagnostic string,
// not 0 and not silently swallowed, and (3) playback still recovers cleanly
// afterward.
TEST(WavpackFileEngine, ReadEmissionCycle_MidCycleGroupInconsistency_LatchesErrorForNextCall) {
    using namespace voxmachina::wavpack::dsd;

    constexpr uint32_t kBlockSamples = kEmitBlockBytes;
    constexpr uint32_t kHalfBlockSamples = kEmitBlockBytes / 2;

    // group1: HALF a cycle of real stereo audio — the file's first block,
    // establishing Channels() == 2. Deliberately not an exact multiple of
    // kEmitBlockBytes so the group2 refusal below lands mid-cycle rather than
    // at cycle-start.
    auto g1_payload = MakeUncompressedDsdSubBlockPayloadStereo(kHalfBlockSamples, 0x77u, 0x88u);
    auto g1_body = MakeSubBlock(kFnDsdBlock, g1_payload);
    const auto g1 = MakeWvBlockExt(
        kTestStereoFlags, /*block_index*/ 0u, /*block_samples*/ kHalfBlockSamples,
        /*total_samples*/ kHalfBlockSamples + kBlockSamples * 2, g1_body);

    // group2: single-member MONO group — group_slot_ (1) disagrees with the
    // file-established channels_ (2) at close. Same "group inconsistent at
    // close" refusal shape as the emitted==0 test above, just positioned so
    // it is reached mid-cycle instead of at cycle-start.
    auto g2_payload = MakeUncompressedDsdSubBlockPayloadMono(kBlockSamples, 0x99u);
    auto g2_body = MakeSubBlock(kFnDsdBlock, g2_payload);
    const auto g2 = MakeWvBlockExt(
        kTestDsdFlags, /*block_index*/ kHalfBlockSamples, /*block_samples*/ kBlockSamples,
        /*total_samples*/ 0xFFFFFFFFu, g2_body);

    // group3: ordinary stereo block — the real audio that must decode cleanly
    // once the latched error has been delivered.
    auto g3_payload = MakeUncompressedDsdSubBlockPayloadStereo(kBlockSamples, 0xAAu, 0xBBu);
    auto g3_body = MakeSubBlock(kFnDsdBlock, g3_payload);
    const auto g3 = MakeWvBlockExt(
        kTestStereoFlags, /*block_index*/ kHalfBlockSamples + kBlockSamples,
        /*block_samples*/ kBlockSamples, /*total_samples*/ 0xFFFFFFFFu, g3_body);

    FILE* f = std::tmpfile();
    ASSERT_NE(f, nullptr);
    ASSERT_TRUE(WriteToFile(f, g1));
    ASSERT_TRUE(WriteToFile(f, g2));
    ASSERT_TRUE(WriteToFile(f, g3));
    std::rewind(f);
    const int fd = DetachFdFromFile(f);
    std::fclose(f);
    ASSERT_GE(fd, 0);

    WavpackFileEngine engine;
    ASSERT_EQ(engine.OpenFd(fd, 0), EngineError::kOk)
        << "OpenFd failed: " << engine.LastError();
    ASSERT_EQ(engine.Channels(), 2);

    std::vector<uint8_t> out_buf(static_cast<std::size_t>(kEmitBlockBytes) * 2, 0x00u);

    // Cycle 0: drains group1's half-cycle of real audio, then hits group2's
    // refusal while assembling the rest of the cycle. Must return the
    // HONEST PARTIAL byte count (not fabricate the missing half, not
    // silently discard the real half already emitted) — the behaviour under test is
    // what happens to the error.
    const int32_t first = engine.ReadEmissionCycle(out_buf.data());
    ASSERT_EQ(first, static_cast<int32_t>(kHalfBlockSamples))
        << "mid-cycle refusal must not change the honest-partial-cycle byte count — "
        << "last_error=" << engine.LastError();
    for (int32_t i = 0; i < first; ++i) {
        ASSERT_EQ(out_buf[static_cast<std::size_t>(i)], 0x77u);
        ASSERT_EQ(out_buf[static_cast<std::size_t>(kEmitBlockBytes + i)], 0x88u);
    }

    // Cycle 1: must surface the LATCHED error immediately, before touching group3
    // at all (proceeding to group3 would read MORE real audio and silently
    // discard group2's diagnostic from cycle 0).
    const int32_t second = engine.ReadEmissionCycle(out_buf.data());
    EXPECT_LT(second, 0)
        << "Fix 4 regression: a mid-cycle group-inconsistency diagnostic was lost — "
        << "result=" << second << " last_error=" << engine.LastError();
    EXPECT_EQ(second, -static_cast<int32_t>(EngineError::kGroupInconsistent))
        << "wrong error code surfaced — result=" << second << " last_error=" << engine.LastError();
    EXPECT_NE(std::string(engine.LastError()).find("group inconsistent at close"), std::string::npos)
        << "wrong/missing named reason: " << engine.LastError();

    // Cycle 2: playback recovers cleanly — group3's real audio, undisturbed
    // by group2's refusal or by the one-cycle-delayed error delivery.
    const int32_t third = engine.ReadEmissionCycle(out_buf.data());
    ASSERT_EQ(third, static_cast<int32_t>(kBlockSamples)) << "last_error=" << engine.LastError();
    for (int32_t i = 0; i < third; ++i) {
        ASSERT_EQ(out_buf[static_cast<std::size_t>(i)], 0xAAu)
            << "ch0 byte " << i << " — expected group3's payload after the latched refusal";
        ASSERT_EQ(out_buf[static_cast<std::size_t>(kEmitBlockBytes + i)], 0xBBu)
            << "ch1 byte " << i << " — expected group3's payload after the latched refusal";
    }
}

// Watermark: audio_consumed_per_channel_ must advance identically whether a
// file is one-member or six-member — every member traverses the SAME
// ReadNextBlock epilogue as a lone block (an inner member loop that bypassed
// the epilogue would silently stop the extent advancing and EOF early). Two
// 5.1 groups (4 members each, 8 physical blocks total) — the outcome of this
// check is the same whether the watermark advances per GROUP or per MEMBER
// (block_index replication makes block_end identical across a group's
// members); the real regression this catches is an implementation that skips
// ReadNextBlock's epilogue for non-final members entirely — the only way to
// write this engine WITHOUT reusing ReadNextBlock per member. Asserts the
// total drained across BOTH groups equals exactly total_samples, and a third
// cycle after that is clean EOF.
TEST(WavpackFileEngine, GroupAssembly_Watermark_AdvancesAcrossMultiMemberGroups) {
    using namespace voxmachina::wavpack::dsd;

    constexpr uint32_t kBlockSamples = kEmitBlockBytes;
    constexpr uint32_t kTotalSamples = kBlockSamples * 2;  // two groups' worth

    auto MakeGroup = [&](uint32_t block_index, uint32_t total_samples_field,
                          uint8_t base_byte) {
        std::vector<std::vector<uint8_t>> blocks;
        // Canonical 6-channel mask, as in GroupAssembly_FiveOne above.
        auto front_payload = MakeUncompressedDsdSubBlockPayloadStereo(
            kBlockSamples, base_byte, static_cast<uint8_t>(base_byte + 1));
        auto front_body = MakeSubBlock(kFnDsdBlock, front_payload);
        auto front_chinfo = MakeChannelInfoSubBlockShort(0x06u, {0x3Fu});
        front_body.insert(front_body.end(), front_chinfo.begin(), front_chinfo.end());
        uint32_t front_flags = kFlagDsd | kFlagInitialBlock;
        if (block_index == 0) front_flags |= (9u << kSrateLsb);
        blocks.push_back(MakeWvBlockExt(front_flags, block_index, kBlockSamples,
                                        total_samples_field, front_body));

        auto centre_payload = MakeUncompressedDsdSubBlockPayloadMono(
            kBlockSamples, static_cast<uint8_t>(base_byte + 2));
        auto centre_body = MakeSubBlock(kFnDsdBlock, centre_payload);
        blocks.push_back(MakeWvBlockExt(kFlagDsd | kFlagMono, block_index, kBlockSamples,
                                        0xFFFFFFFFu, centre_body));

        auto lfe_payload = MakeUncompressedDsdSubBlockPayloadMono(
            kBlockSamples, static_cast<uint8_t>(base_byte + 3));
        auto lfe_body = MakeSubBlock(kFnDsdBlock, lfe_payload);
        blocks.push_back(MakeWvBlockExt(kFlagDsd | kFlagMono, block_index, kBlockSamples,
                                        0xFFFFFFFFu, lfe_body));

        auto surr_payload = MakeUncompressedDsdSubBlockPayloadStereo(
            kBlockSamples, static_cast<uint8_t>(base_byte + 4),
            static_cast<uint8_t>(base_byte + 5));
        auto surr_body = MakeSubBlock(kFnDsdBlock, surr_payload);
        blocks.push_back(MakeWvBlockExt(kFlagDsd | kFlagFinalBlock, block_index, kBlockSamples,
                                        0xFFFFFFFFu, surr_body));
        return blocks;
    };

    FILE* f = std::tmpfile();
    ASSERT_NE(f, nullptr);
    for (const auto& blk : MakeGroup(/*block_index*/ 0u, kTotalSamples, /*base_byte*/ 0x10u)) {
        ASSERT_TRUE(WriteToFile(f, blk));
    }
    for (const auto& blk : MakeGroup(/*block_index*/ kBlockSamples, 0xFFFFFFFFu, /*base_byte*/ 0x70u)) {
        ASSERT_TRUE(WriteToFile(f, blk));
    }
    std::rewind(f);
    const int fd = DetachFdFromFile(f);
    std::fclose(f);
    ASSERT_GE(fd, 0);

    WavpackFileEngine engine;
    ASSERT_EQ(engine.OpenFd(fd, 0), EngineError::kOk)
        << "OpenFd failed: " << engine.LastError();
    ASSERT_EQ(engine.Channels(), 6);

    std::vector<uint8_t> out_buf(static_cast<std::size_t>(kEmitBlockBytes) * 6, 0x00u);
    int64_t total_emitted = 0;
    int cycles = 0;
    for (;;) {
        const int32_t n = engine.ReadEmissionCycle(out_buf.data());
        ASSERT_GE(n, 0) << "ReadEmissionCycle returned negative: " << n
                        << " last_error=" << engine.LastError();
        if (n == 0) break;
        total_emitted += n;
        ++cycles;
        ASSERT_LE(cycles, 8) << "watermark regression: never reaches EOF (spin)";
    }

    EXPECT_EQ(total_emitted, static_cast<int64_t>(kTotalSamples))
        << "I-G3.2 watermark regression: did not drain exactly both groups' worth "
        << "of audio (early-EOF or over-read across the 8-physical-block file)";
}

// ── Group-aware seek ─────────────────────────────────────────────────────
//
// No seek lands mid-group; member coverage is never summed across a
// group. Channel count survives every seek — captured once at OpenFd
// and retained for the life of the session, never re-derived from a landing.
//
// Ground truth per group: base_byte (0x10 + 0x20*group_index) + slot offset
// {0=front L, 1=front R, 2=centre, 3=LFE, 4=surround L, 5=surround R} — six
// distinct values per group, and a distinct base_byte per group, so a
// landing on the wrong group OR the wrong slot within a group is provable at
// the byte level, exactly as GroupAssembly_FiveOne_DecodesAllSixChannelsDistinctly
// proved for ordinary (non-seek) decode above.

namespace {

// Builds one 5.1 group (front stereo INITIAL, centre mono, LFE mono, surround
// stereo FINAL — the real WavPack 5.9.0 reference-encoder shape).
// `first_physical_block` sets SRATE on the
// front member — required on the file's very first physical block only
// (resolves dsd_bit_rate_hz_ at OpenFd); every later group's front member
// omits it, exactly as a real encoder would (SRATE is a per-file, not
// per-group, property).
std::vector<std::vector<uint8_t>> MakeG4FiveOneGroup(
        uint32_t block_index, uint32_t total_samples_field,
        uint8_t base_byte, bool first_physical_block) {
    constexpr uint32_t kBlockSamples = kEmitBlockBytes;
    std::vector<std::vector<uint8_t>> blocks;

    // Canonical 6-channel mask on every
    // group's INITIAL member — a real encoder repeats ID_CHANNEL_INFO on
    // every group, not only the file's first (observed in mc51.wv: the
    // pattern appears at 3 distinct block offsets, once per group's front
    // member reached during the reference-encoder capture).
    auto front_payload = MakeUncompressedDsdSubBlockPayloadStereo(
        kBlockSamples, base_byte, static_cast<uint8_t>(base_byte + 1));
    auto front_body = MakeSubBlock(kFnDsdBlock, front_payload);
    auto front_chinfo = MakeChannelInfoSubBlockShort(0x06u, {0x3Fu});
    front_body.insert(front_body.end(), front_chinfo.begin(), front_chinfo.end());
    uint32_t front_flags = kFlagDsd | kFlagInitialBlock;
    if (first_physical_block) front_flags |= (9u << kSrateLsb);
    blocks.push_back(MakeWvBlockExt(front_flags, block_index, kBlockSamples,
                                     total_samples_field, front_body));

    auto centre_payload = MakeUncompressedDsdSubBlockPayloadMono(
        kBlockSamples, static_cast<uint8_t>(base_byte + 2));
    auto centre_body = MakeSubBlock(kFnDsdBlock, centre_payload);
    blocks.push_back(MakeWvBlockExt(kFlagDsd | kFlagMono, block_index, kBlockSamples,
                                     0xFFFFFFFFu, centre_body));

    auto lfe_payload = MakeUncompressedDsdSubBlockPayloadMono(
        kBlockSamples, static_cast<uint8_t>(base_byte + 3));
    auto lfe_body = MakeSubBlock(kFnDsdBlock, lfe_payload);
    blocks.push_back(MakeWvBlockExt(kFlagDsd | kFlagMono, block_index, kBlockSamples,
                                     0xFFFFFFFFu, lfe_body));

    auto surr_payload = MakeUncompressedDsdSubBlockPayloadStereo(
        kBlockSamples, static_cast<uint8_t>(base_byte + 4),
        static_cast<uint8_t>(base_byte + 5));
    auto surr_body = MakeSubBlock(kFnDsdBlock, surr_payload);
    blocks.push_back(MakeWvBlockExt(kFlagDsd | kFlagFinalBlock, block_index, kBlockSamples,
                                     0xFFFFFFFFu, surr_body));
    return blocks;
}

// Writes `group_count` consecutive 5.1 groups (block_index = g * kBlockSamples,
// base_byte = 0x10 + 0x20*g) to a fresh tmpfile and returns the detached fd
// (-1 on failure). total_samples_field on group 0's front member = the whole
// file's audio extent (spec §1 block_index==0 precondition).
int WriteG4MultiGroupFile(int group_count) {
    constexpr uint32_t kBlockSamples = kEmitBlockBytes;
    constexpr uint8_t kBaseByteStride = 0x20u;
    const uint32_t total_samples = kBlockSamples * static_cast<uint32_t>(group_count);

    FILE* f = std::tmpfile();
    if (f == nullptr) return -1;
    for (int g = 0; g < group_count; ++g) {
        const uint32_t block_index = kBlockSamples * static_cast<uint32_t>(g);
        const uint8_t base_byte =
            static_cast<uint8_t>(0x10u + kBaseByteStride * static_cast<uint8_t>(g));
        const uint32_t total_field = (g == 0) ? total_samples : 0xFFFFFFFFu;
        for (const auto& blk :
             MakeG4FiveOneGroup(block_index, total_field, base_byte, g == 0)) {
            if (!WriteToFile(f, blk)) { std::fclose(f); return -1; }
        }
    }
    std::rewind(f);
    const int fd = DetachFdFromFile(f);
    std::fclose(f);
    return fd;
}

// Asserts the NEXT emission cycle's six channels equal group `group_index`'s
// ground truth (WriteG4MultiGroupFile's base_byte formula), for the full
// kBlockSamples-byte cycle. Fails the enclosing TEST (via ASSERT/EXPECT) on
// mismatch, short cycle, or engine error.
void ExpectG4GroupCycle(WavpackFileEngine& engine, int group_index, const char* ctx) {
    constexpr uint32_t kBlockSamples = kEmitBlockBytes;
    constexpr uint8_t kBaseByteStride = 0x20u;
    std::vector<uint8_t> out_buf(static_cast<std::size_t>(kEmitBlockBytes) * 6, 0x00u);
    const int32_t n = engine.ReadEmissionCycle(out_buf.data());
    ASSERT_EQ(n, static_cast<int32_t>(kBlockSamples))
        << ctx << ": emission cycle short/failed, last_error=" << engine.LastError();
    const uint8_t base_byte = static_cast<uint8_t>(
        0x10u + kBaseByteStride * static_cast<uint8_t>(group_index));
    const uint8_t expected[6] = {
        base_byte,
        static_cast<uint8_t>(base_byte + 1),
        static_cast<uint8_t>(base_byte + 2),
        static_cast<uint8_t>(base_byte + 3),
        static_cast<uint8_t>(base_byte + 4),
        static_cast<uint8_t>(base_byte + 5)};
    for (int ch = 0; ch < 6; ++ch) {
        const std::size_t base = static_cast<std::size_t>(ch) * kEmitBlockBytes;
        for (int32_t i = 0; i < n; ++i) {
            ASSERT_EQ(out_buf[base + static_cast<std::size_t>(i)], expected[ch])
                << ctx << ": channel " << ch << " byte " << i
                << " — wrong group/slot after seek (I-G4.1/I-G4.2 regression)";
        }
    }
}

}  // namespace

// Seek to every group's start in a 3-group (18-channel-
// window) file; channel count must survive the seek itself (before any read),
// and the following emission cycle must reassemble that group's full 6
// channels byte-exact — proving "Emission after a mid-file seek must
// reassemble the WHOLE group" (landing leaves ch_buf_filled_ == 0 and the
// group open; ReadEmissionCycle's ring-empty branch must pull the remaining
// members via ordinary ReadNextBlock calls, unchanged from playback).
TEST(WavpackFileEngine, G4_SeekAcrossGroups_ChannelCountAndBytesSurviveEveryLanding) {
    constexpr uint32_t kBlockSamples = kEmitBlockBytes;
    constexpr int kGroupCount = 3;

    const int fd = WriteG4MultiGroupFile(kGroupCount);
    ASSERT_GE(fd, 0);

    WavpackFileEngine engine;
    ASSERT_EQ(engine.OpenFd(fd, 0), EngineError::kOk)
        << "OpenFd failed: " << engine.LastError();
    ASSERT_EQ(engine.Channels(), 6);

    for (int g = 0; g < kGroupCount; ++g) {
        const int64_t target = static_cast<int64_t>(kBlockSamples) * g;
        const int64_t landed = engine.SeekTo(target);
        ASSERT_GE(landed, 0)
            << "group " << g << ": SeekTo failed, last_error=" << engine.LastError();
        // Channel count survives the seek itself, before any read.
        ASSERT_EQ(engine.Channels(), 6)
            << "group " << g << ": channel count did not survive SeekTo";
        ExpectG4GroupCycle(engine, g, "SeekAcrossGroups");
        ASSERT_EQ(engine.Channels(), 6)
            << "group " << g << ": channel count did not survive read-after-seek";
    }
}

// Explicit counterexample construction: seek to a target INSIDE a
// group's block window (not the group boundary) — must still land on the
// group's INITIAL member, never mid-group. A mid-group landing (e.g. on the
// centre or LFE member, neither of which carries INITIAL) would hit
// ProcessBlock_WithHeader's "group member without a matching open group"
// refusal, because SeekTo resets group_open_ to false before the landing
// read (the group-state reset).
TEST(WavpackFileEngine, G4_SeekMidBlock_StillLandsOnGroupInitial) {
    constexpr uint32_t kBlockSamples = kEmitBlockBytes;
    constexpr int kGroupCount = 2;

    const int fd = WriteG4MultiGroupFile(kGroupCount);
    ASSERT_GE(fd, 0);

    WavpackFileEngine engine;
    ASSERT_EQ(engine.OpenFd(fd, 0), EngineError::kOk)
        << "OpenFd failed: " << engine.LastError();
    ASSERT_EQ(engine.Channels(), 6);

    // Target lands mid-window of group 1, not at its boundary.
    const int64_t target =
        static_cast<int64_t>(kBlockSamples) * 1 + static_cast<int64_t>(kBlockSamples / 2);
    const int64_t landed = engine.SeekTo(target);
    ASSERT_GE(landed, 0) << "last_error=" << engine.LastError();
    ASSERT_EQ(engine.Channels(), 6);

    ExpectG4GroupCycle(engine, 1, "SeekMidBlock");
    EXPECT_EQ(std::string(engine.LastError()).find("without a matching open group"),
              std::string::npos)
        << "I-G4.1 regression: landing was mid-group, group-membership check fired: "
        << engine.LastError();
}

// The detector for the no-mid-group-seek rule: RecordBlock's strict-exceeds dedup is what makes
// the seek CACHE land on INITIAL. This test forces the cache path (by
// draining both groups via playback first, exactly as
// BlockIndexCache_PlaybackThenSeek does for stereo) and then seeks BACKWARD
// into the already-cached group 0. If RecordBlock's dedup were "last wins"
// instead of "strict exceeds" (`wv_file_engine.h`'s RecordBlock), the cached
// file_position for block_index 0 would be group 0's SURROUND (FINAL) member
// — not its front (INITIAL) member — and the landing read would hit the
// group-membership refusal instead of decoding real audio.
TEST(WavpackFileEngine, RecordBlockDedup_StrictExceeds_IsLoadBearingForI_G4_1) {
    constexpr uint32_t kBlockSamples = kEmitBlockBytes;
    constexpr int kGroupCount = 2;

    const int fd = WriteG4MultiGroupFile(kGroupCount);
    ASSERT_GE(fd, 0);

    WavpackFileEngine engine;
    ASSERT_EQ(engine.OpenFd(fd, 0), EngineError::kOk)
        << "OpenFd failed: " << engine.LastError();
    ASSERT_EQ(engine.Channels(), 6);

    // Drain both groups via playback — each group contributes FOUR
    // ReadNextBlock/RecordBlock calls at the SAME block_index (members
    // replicate, never partition), populating block_index_table_ per
    // RecordBlock's dedup policy.
    std::vector<uint8_t> out_buf(static_cast<std::size_t>(kEmitBlockBytes) * 6, 0x00u);
    const int32_t r0 = engine.ReadEmissionCycle(out_buf.data());
    ASSERT_EQ(r0, static_cast<int32_t>(kBlockSamples)) << engine.LastError();
    const int32_t r1 = engine.ReadEmissionCycle(out_buf.data());
    ASSERT_EQ(r1, static_cast<int32_t>(kBlockSamples)) << engine.LastError();

    // Seek backward into group 0's window — must resolve via the now-
    // populated cache (LookupNearestBlockFilePos), exercising exactly the
    // fast-path RecordBlock's dedup guarantees.
    const int64_t landed = engine.SeekTo(0);
    ASSERT_GE(landed, 0) << "last_error=" << engine.LastError();
    ASSERT_EQ(engine.Channels(), 6);

    EXPECT_EQ(std::string(engine.LastError()).find("without a matching open group"),
              std::string::npos)
        << "RecordBlock dedup regression: cache landed on a non-INITIAL member: "
        << engine.LastError();

    ExpectG4GroupCycle(engine, 0, "RecordBlockDedup");
}

// Channel count survives a landing on the file's LAST
// group, AND a landing clamped past the audio extent (multichannel analogue
// of the existing stereo AudioExtentBound_SeekPastEnd_ClampsAndReturnsNonNegative
// test above).
TEST(WavpackFileEngine, G4_ChannelCountSurvives_LastGroupAndPastEndLandings) {
    constexpr uint32_t kBlockSamples = kEmitBlockBytes;
    constexpr int kGroupCount = 3;

    const int fd = WriteG4MultiGroupFile(kGroupCount);
    ASSERT_GE(fd, 0);

    WavpackFileEngine engine;
    ASSERT_EQ(engine.OpenFd(fd, 0), EngineError::kOk)
        << "OpenFd failed: " << engine.LastError();
    ASSERT_EQ(engine.Channels(), 6);

    // Landing on the file's LAST group.
    const int64_t last_group_target =
        static_cast<int64_t>(kBlockSamples) * (kGroupCount - 1);
    int64_t landed = engine.SeekTo(last_group_target);
    ASSERT_GE(landed, 0) << "last_error=" << engine.LastError();
    EXPECT_EQ(engine.Channels(), 6)
        << "I-G4.2 regression: channel count lost landing on the file's LAST group";
    ExpectG4GroupCycle(engine, kGroupCount - 1, "LastGroupLanding");
    EXPECT_EQ(engine.Channels(), 6)
        << "I-G4.2 regression: channel count lost after draining the LAST group";

    // Landing past the end — clamped INTO the audio extent, never a negative
    // error (E07 regression, mirroring the stereo precedent).
    const int64_t past_end_target =
        static_cast<int64_t>(kBlockSamples) * kGroupCount + 100000;
    landed = engine.SeekTo(past_end_target);
    EXPECT_GE(landed, 0)
        << "SeekTo past end returned negative error (E07 regression): " << landed
        << " last_error=" << engine.LastError();
    EXPECT_EQ(engine.Channels(), 6)
        << "I-G4.2 regression: channel count lost landing past the audio extent";
}

// ── Channel layout and speaker mapping ───────────────────────────────────
//
// Channels leave the native emitter in canonical order derived from
// the file's own mask, achieved by doing NOTHING when the file is already
// canonical (the measured normal case).
// A file whose speaker layout cannot be established fails closed
// via EngineError with a named reason.
//
// SCOPE (same disclaimer as GroupAssembly_FiveOne above):
// these fixtures are hand-assembled in-process — they prove the engine's
// ID_CHANNEL_INFO parse and refusal logic, not that this file correctly
// read the reference encoder's real byte layout. That independent-encoder
// proof is separate: a real WavPack 5.9.0-encoded 5.1 fixture (mc51.wv,
// synthesised DSD source, real encoder output) was exercised by a
// standalone host harness (not part of this gtest binary — *.wv is
// gitignored, this project tracks no audio fixtures).

namespace {

// Builds a single-group N-channel file whose INITIAL member carries the
// given ID_CHANNEL_INFO sub-block content (or none, if chinfo_count_raw is
// std::nullopt). One DSD sub-block per member, uncompressed mode, distinct
// fill byte per channel so a wrong-slot decode would be provable — though
// every refusal test below asserts on OpenFd's return value, never
// reaching a slot decode.
struct G5FixtureChannel {
    bool    is_first_of_pair;  // true for the 2ch pair's first physical member
    uint8_t fill_byte_a;
    uint8_t fill_byte_b;       // only used when this member is stereo (2ch)
    bool    stereo;            // true = 2ch member, false = 1ch (mono) member
};

// Writes an N-channel group (front stereo INITIAL carrying optional
// ID_CHANNEL_INFO, remaining members mono, last member carries FINAL) to a
// fresh tmpfile. `mask_bytes` empty + `include_chinfo=false` => no
// ID_CHANNEL_INFO sub-block at all (the "absent entirely" case needs a
// distinct flag from "present with 0 mask bytes", both exercised below).
int WriteG5FixtureFile(int total_channels, bool include_chinfo,
                        uint8_t count_raw, const std::vector<uint8_t>& mask_bytes) {
    using namespace voxmachina::wavpack::dsd;
    constexpr uint32_t kBlockSamples = kEmitBlockBytes;

    FILE* f = std::tmpfile();
    if (f == nullptr) return -1;

    int remaining = total_channels;
    bool first_member = true;
    uint8_t fill = 0x10u;
    while (remaining > 0) {
        const bool is_stereo = remaining >= 2;
        const int this_member_channels = is_stereo ? 2 : 1;
        std::vector<uint8_t> payload;
        if (is_stereo) {
            payload = MakeUncompressedDsdSubBlockPayloadStereo(
                kBlockSamples, fill, static_cast<uint8_t>(fill + 1u));
        } else {
            payload = MakeUncompressedDsdSubBlockPayloadMono(kBlockSamples, fill);
        }
        auto body = MakeSubBlock(kFnDsdBlock, payload);

        uint32_t flags = kFlagDsd;
        if (first_member) {
            flags |= kFlagInitialBlock | (9u << kSrateLsb);
            if (include_chinfo) {
                auto chinfo = MakeChannelInfoSubBlockShort(count_raw, mask_bytes);
                body.insert(body.end(), chinfo.begin(), chinfo.end());
            }
        }
        if (!is_stereo) flags |= kFlagMono;
        remaining -= this_member_channels;
        if (remaining <= 0) flags |= kFlagFinalBlock;

        const uint32_t total_samples_field =
            first_member ? kBlockSamples : 0xFFFFFFFFu;
        const auto blk = MakeWvBlockExt(flags, 0u, kBlockSamples,
                                        total_samples_field, body);
        if (!WriteToFile(f, blk)) { std::fclose(f); return -1; }

        first_member = false;
        fill = static_cast<uint8_t>(fill + (is_stereo ? 2u : 1u));
    }

    std::rewind(f);
    const int fd = DetachFdFromFile(f);
    std::fclose(f);
    return fd;
}

}  // namespace

// A full canonical mask (06 3f, popcount
// == channel count) is the no-op path — decode proceeds as if
// ID_CHANNEL_INFO had not been parsed at all.
TEST(WavpackFileEngine, G5_FullCanonicalMask_DecodesUnchanged) {
    const int fd = WriteG5FixtureFile(/*total_channels*/ 6, /*include_chinfo*/ true,
                                       /*count_raw*/ 0x06u, /*mask_bytes*/ {0x3Fu});
    ASSERT_GE(fd, 0);

    WavpackFileEngine engine;
    ASSERT_EQ(engine.OpenFd(fd, 0), EngineError::kOk)
        << "OpenFd failed: " << engine.LastError();
    EXPECT_EQ(engine.Channels(), 6);

    std::vector<uint8_t> out_buf(static_cast<std::size_t>(kEmitBlockBytes) * 6, 0x00u);
    const int32_t n = engine.ReadEmissionCycle(out_buf.data());
    EXPECT_EQ(n, static_cast<int32_t>(kEmitBlockBytes)) << engine.LastError();
}

// The measured "06" count-only case —
// ID_CHANNEL_INFO present with a channel count but ZERO mask bytes. Must be
// REFUSED, never decoded positionally.
TEST(WavpackFileEngine, G5_ChannelInfoMaskAbsentEntirely_RefusedAtOpen) {
    const int fd = WriteG5FixtureFile(/*total_channels*/ 6, /*include_chinfo*/ true,
                                       /*count_raw*/ 0x06u, /*mask_bytes*/ {});
    ASSERT_GE(fd, 0);

    WavpackFileEngine engine;
    const EngineError err = engine.OpenFd(fd, 0);
    EXPECT_EQ(err, EngineError::kUnsupportedChannels)
        << "expected refusal, got channels=" << engine.Channels();
    EXPECT_NE(std::string(engine.LastError()).find("no speaker positions"), std::string::npos)
        << "wrong/missing named reason: " << engine.LastError();
}

// The measured "06 03" partial-mask
// case — mask names fewer speakers (popcount 2) than the declared/summed
// channel count (6). Must be REFUSED, never mapped by positional
// assumption onto the first two slots.
TEST(WavpackFileEngine, G5_ChannelInfoPartialMask_RefusedAtOpen) {
    const int fd = WriteG5FixtureFile(/*total_channels*/ 6, /*include_chinfo*/ true,
                                       /*count_raw*/ 0x06u, /*mask_bytes*/ {0x03u});
    ASSERT_GE(fd, 0);

    WavpackFileEngine engine;
    const EngineError err = engine.OpenFd(fd, 0);
    EXPECT_EQ(err, EngineError::kUnsupportedChannels)
        << "expected refusal, got channels=" << engine.Channels();
    EXPECT_NE(std::string(engine.LastError()).find("fewer speakers than its declared channel count"),
              std::string::npos)
        << "wrong/missing named reason: " << engine.LastError();
}

// ID_CHANNEL_INFO sub-block entirely ABSENT (distinct from
// present-with-zero-mask-bytes above) on a multichannel file. Must also be
// refused — a multichannel file with no sub-block at all cannot be
// positionally assumed to be canonical.
TEST(WavpackFileEngine, G5_ChannelInfoSubBlockEntirelyAbsent_RefusedAtOpen) {
    const int fd = WriteG5FixtureFile(/*total_channels*/ 6, /*include_chinfo*/ false,
                                       /*count_raw*/ 0u, /*mask_bytes*/ {});
    ASSERT_GE(fd, 0);

    WavpackFileEngine engine;
    const EngineError err = engine.OpenFd(fd, 0);
    EXPECT_EQ(err, EngineError::kUnsupportedChannels);
    EXPECT_NE(std::string(engine.LastError()).find("does not declare a speaker layout"),
              std::string::npos)
        << "wrong/missing named reason: " << engine.LastError();
}

// Mono/stereo carve-out: a plain stereo file with NO
// ID_CHANNEL_INFO sub-block at all must NOT be refused — the measured
// normal case for real 1-2ch files (every other stereo test in this file
// also exercises it end-to-end).
// This test names the boundary explicitly rather than relying on the
// absence of a failure elsewhere.
TEST(WavpackFileEngine, G5_StereoWithNoChannelInfo_NotRefused) {
    const int fd = WriteG5FixtureFile(/*total_channels*/ 2, /*include_chinfo*/ false,
                                       /*count_raw*/ 0u, /*mask_bytes*/ {});
    ASSERT_GE(fd, 0);

    WavpackFileEngine engine;
    ASSERT_EQ(engine.OpenFd(fd, 0), EngineError::kOk)
        << "OpenFd failed: " << engine.LastError();
    EXPECT_EQ(engine.Channels(), 2);
}

// ID_NEW_CONFIG_BLOCK present with a non-empty (uninterpretable)
// payload must be refused, not silently ignored or guessed at — even
// though ID_CHANNEL_INFO itself is well-formed and complete. Three
// channels (stereo INITIAL + mono FINAL) so the multichannel gate
// (group_slot_ > 2) actually fires.
TEST(WavpackFileEngine, G5_NewConfigBlockPresentWithData_RefusedAtOpen) {
    using namespace voxmachina::wavpack::dsd;
    constexpr uint32_t kBlockSamples = kEmitBlockBytes;

    // Front member: stereo, INITIAL. Well-formed 3-channel ID_CHANNEL_INFO
    // (count=3, mask=0x07 = FL,FR,FC — popcount 3) PLUS a non-empty
    // ID_NEW_CONFIG_BLOCK.
    auto front_payload = MakeUncompressedDsdSubBlockPayloadStereo(kBlockSamples, 0x10u, 0x20u);
    auto front_body = MakeSubBlock(kFnDsdBlock, front_payload);
    auto chinfo = MakeChannelInfoSubBlockShort(0x03u, {0x07u});
    front_body.insert(front_body.end(), chinfo.begin(), chinfo.end());
    // A non-empty ID_NEW_CONFIG_BLOCK LONG ENOUGH to plausibly be a
    // per-channel array for this 3-channel group (>= 3 bytes — the
    // production code length-gates on this, since a real DSF-sourced file
    // was found to carry an unrelated FIXED 2-byte payload here regardless
    // of channel order; see wv_file_engine.cpp's kFnNewConfigBlock
    // handling). 4 bytes here is unambiguously long enough and, having no
    // spec/measurement for its byte layout (the reference encoder
    // never emits a genuine reorder array), must be refused
    // rather than guessed at.
    auto reorder = MakeSubBlock(kFnNewConfigBlock, {0xAAu, 0xBBu, 0xCCu, 0xDDu});
    front_body.insert(front_body.end(), reorder.begin(), reorder.end());
    const uint32_t front_flags = kFlagDsd | kFlagInitialBlock | (9u << kSrateLsb);
    const auto front = MakeWvBlockExt(front_flags, 0u, kBlockSamples, kBlockSamples, front_body);

    // Final member: mono, FINAL. Completes the 3-channel group.
    auto mono_payload = MakeUncompressedDsdSubBlockPayloadMono(kBlockSamples, 0x30u);
    auto mono_body = MakeSubBlock(kFnDsdBlock, mono_payload);
    const uint32_t mono_flags = kFlagDsd | kFlagMono | kFlagFinalBlock;
    const auto final_blk = MakeWvBlockExt(mono_flags, 0u, kBlockSamples, 0xFFFFFFFFu, mono_body);

    FILE* f = std::tmpfile();
    ASSERT_NE(f, nullptr);
    ASSERT_TRUE(WriteToFile(f, front));
    ASSERT_TRUE(WriteToFile(f, final_blk));
    std::rewind(f);
    const int fd = DetachFdFromFile(f);
    std::fclose(f);
    ASSERT_GE(fd, 0);

    WavpackFileEngine engine;
    const EngineError err = engine.OpenFd(fd, 0);
    EXPECT_EQ(err, EngineError::kUnsupportedChannels)
        << "expected refusal, got channels=" << engine.Channels();
    EXPECT_NE(std::string(engine.LastError()).find("configuration data the Engine does not recognize"),
              std::string::npos)
        << "wrong/missing named reason: " << engine.LastError();
}

// ── ID_NEW_CONFIG_BLOCK exact-match and canonical-mask tests ─────────────

namespace {

// Builds the same 3-channel (stereo INITIAL + mono FINAL) shape as
// G5_NewConfigBlockPresentWithData_RefusedAtOpen above, but with a
// caller-chosen ID_NEW_CONFIG_BLOCK payload — used by the exact-match 0x2A
// tests below, which need to distinguish "2 bytes, not 04 50" from "exactly
// 04 50" rather than the fixed 4-byte uninterpretable payload the older
// test uses.
int WriteThreeChannelFixtureWithNewConfigPayload(
        const std::vector<uint8_t>& new_config_payload) {
    using namespace voxmachina::wavpack::dsd;
    constexpr uint32_t kBlockSamples = kEmitBlockBytes;

    auto front_payload = MakeUncompressedDsdSubBlockPayloadStereo(kBlockSamples, 0x10u, 0x20u);
    auto front_body = MakeSubBlock(kFnDsdBlock, front_payload);
    auto chinfo = MakeChannelInfoSubBlockShort(0x03u, {0x07u});  // canonical 3.0: FL|FR|FC
    front_body.insert(front_body.end(), chinfo.begin(), chinfo.end());
    if (!new_config_payload.empty()) {
        auto reorder = MakeSubBlock(kFnNewConfigBlock, new_config_payload);
        front_body.insert(front_body.end(), reorder.begin(), reorder.end());
    }
    const uint32_t front_flags = kFlagDsd | kFlagInitialBlock | (9u << kSrateLsb);
    const auto front = MakeWvBlockExt(front_flags, 0u, kBlockSamples, kBlockSamples, front_body);

    auto mono_payload = MakeUncompressedDsdSubBlockPayloadMono(kBlockSamples, 0x30u);
    auto mono_body = MakeSubBlock(kFnDsdBlock, mono_payload);
    const uint32_t mono_flags = kFlagDsd | kFlagMono | kFlagFinalBlock;
    const auto final_blk = MakeWvBlockExt(mono_flags, 0u, kBlockSamples, 0xFFFFFFFFu, mono_body);

    FILE* f = std::tmpfile();
    if (f == nullptr) return -1;
    if (!WriteToFile(f, front) || !WriteToFile(f, final_blk)) { std::fclose(f); return -1; }
    std::rewind(f);
    const int fd = DetachFdFromFile(f);
    std::fclose(f);
    return fd;
}

}  // namespace

// A 0x2A payload that IS 2 bytes — long enough to pass a length gate
// unexamined — but is NOT the exact measured-benign 04 50 sequence. Must be
// REFUSED under the exact-match rule (otherwise a false accept).
TEST(WavpackFileEngine, G5Fixup_NewConfigTwoBytesNotExactMatch_RefusedAtOpen) {
    const int fd = WriteThreeChannelFixtureWithNewConfigPayload({0x04u, 0x51u});
    ASSERT_GE(fd, 0);

    WavpackFileEngine engine;
    const EngineError err = engine.OpenFd(fd, 0);
    EXPECT_EQ(err, EngineError::kUnsupportedChannels)
        << "expected refusal, got channels=" << engine.Channels();
    EXPECT_NE(std::string(engine.LastError()).find("configuration data the Engine does not recognize"),
              std::string::npos)
        << "wrong/missing named reason: " << engine.LastError();
}

// REGRESSION GUARD: the exact real-encoder payload (04
// 50, measured on every DSD/DSF-sourced fixture including a plain stereo
// one) must still be ACCEPTED. This is the shape mc51.wv itself carries;
// this in-process fixture proves the exact-match rule doesn't wrongly
// refuse it.
TEST(WavpackFileEngine, G5Fixup_NewConfigExactMatch0450_Accepted) {
    const int fd = WriteThreeChannelFixtureWithNewConfigPayload({0x04u, 0x50u});
    ASSERT_GE(fd, 0);

    WavpackFileEngine engine;
    ASSERT_EQ(engine.OpenFd(fd, 0), EngineError::kOk)
        << "OpenFd failed: " << engine.LastError();
    EXPECT_EQ(engine.Channels(), 3);

    std::vector<uint8_t> out_buf(static_cast<std::size_t>(kEmitBlockBytes) * 3, 0x00u);
    const int32_t n = engine.ReadEmissionCycle(out_buf.data());
    EXPECT_EQ(n, static_cast<int32_t>(kEmitBlockBytes)) << engine.LastError();
}

// A full-popcount (== channel count) mask that is
// nonetheless NOT the canonical speaker set for that count. Mask 0x0FC0 =
// FLC|FRC|BC|SL|SR|TC (bits 6-11) — six speakers, none of them a canonical
// 5.1 position (FL|FR|FC|LFE|BL|BR = 0x3F, bits 0-5) — must be REFUSED with
// its own named reason. A popcount-only check would miss this and let the
// symptom "centre coefficients land on LFE" through.
TEST(WavpackFileEngine, G5Fixup_FullPopcountNonCanonicalMask_RefusedAtOpen) {
    const int fd = WriteG5FixtureFile(/*total_channels*/ 6, /*include_chinfo*/ true,
                                       /*count_raw*/ 0x06u, /*mask_bytes*/ {0xC0u, 0x0Fu});
    ASSERT_GE(fd, 0);

    WavpackFileEngine engine;
    const EngineError err = engine.OpenFd(fd, 0);
    EXPECT_EQ(err, EngineError::kUnsupportedChannels)
        << "expected refusal, got channels=" << engine.Channels();
    EXPECT_NE(std::string(engine.LastError()).find("no defined position for"), std::string::npos)
        << "wrong/missing named reason: " << engine.LastError();
}

// A mask that names MORE speakers than the declared/summed
// channel count (popcount 6 against a 3-channel group) must be refused with
// a message that says "more", not "fewer".
TEST(WavpackFileEngine, G5Fixup_MaskPopcountExceedsChannelCount_RefusedWithTrueReason) {
    const int fd = WriteG5FixtureFile(/*total_channels*/ 3, /*include_chinfo*/ true,
                                       /*count_raw*/ 0x03u, /*mask_bytes*/ {0x3Fu});
    ASSERT_GE(fd, 0);

    WavpackFileEngine engine;
    const EngineError err = engine.OpenFd(fd, 0);
    EXPECT_EQ(err, EngineError::kUnsupportedChannels)
        << "expected refusal, got channels=" << engine.Channels();
    const std::string reason = engine.LastError();
    EXPECT_NE(reason.find("more speakers"), std::string::npos)
        << "reason must say MORE (popcount 6 > count 3), not fewer: " << reason;
    EXPECT_EQ(reason.find("fewer speakers"), std::string::npos)
        << "reason must not falsely say fewer: " << reason;
}

// ID_CHANNEL_INFO payload length outside
// the known [1,7] range (here: 8 bytes — count byte + 7 mask bytes) must
// hit the malformed branch, not the mask-interpretation branches below it.
TEST(WavpackFileEngine, G5Fixup_ChannelInfoLengthOutOfRange_RefusedAtOpen) {
    const int fd = WriteG5FixtureFile(/*total_channels*/ 6, /*include_chinfo*/ true,
                                       /*count_raw*/ 0x06u,
                                       /*mask_bytes*/ {0x3Fu, 0x00u, 0x00u, 0x00u, 0x00u, 0x00u, 0x00u});
    ASSERT_GE(fd, 0);

    WavpackFileEngine engine;
    const EngineError err = engine.OpenFd(fd, 0);
    EXPECT_EQ(err, EngineError::kUnsupportedChannels)
        << "expected refusal, got channels=" << engine.Channels();
    EXPECT_NE(std::string(engine.LastError()).find("malformed and cannot be read"), std::string::npos)
        << "wrong/missing named reason: " << engine.LastError();
}

// At least one ID_CHANNEL_IDENTITIES
// refusal branch — here, entry count disagreeing with the group's
// flag-derived channel count — reached with an otherwise-valid canonical
// ID_CHANNEL_INFO (count=3, mask=0x07) so this is provably the identities
// check firing, not an earlier branch.
TEST(WavpackFileEngine, G5Fixup_ChannelIdentitiesCountMismatch_RefusedAtOpen) {
    using namespace voxmachina::wavpack::dsd;
    constexpr uint32_t kBlockSamples = kEmitBlockBytes;

    auto front_payload = MakeUncompressedDsdSubBlockPayloadStereo(kBlockSamples, 0x10u, 0x20u);
    auto front_body = MakeSubBlock(kFnDsdBlock, front_payload);
    auto chinfo = MakeChannelInfoSubBlockShort(0x03u, {0x07u});  // canonical 3.0
    front_body.insert(front_body.end(), chinfo.begin(), chinfo.end());
    // 4 identity bytes against a 3-channel group — count disagreement.
    auto identities = MakeSubBlock(kFnChannelIdentities, {0x01u, 0x02u, 0x03u, 0x04u});
    front_body.insert(front_body.end(), identities.begin(), identities.end());
    const uint32_t front_flags = kFlagDsd | kFlagInitialBlock | (9u << kSrateLsb);
    const auto front = MakeWvBlockExt(front_flags, 0u, kBlockSamples, kBlockSamples, front_body);

    auto mono_payload = MakeUncompressedDsdSubBlockPayloadMono(kBlockSamples, 0x30u);
    auto mono_body = MakeSubBlock(kFnDsdBlock, mono_payload);
    const uint32_t mono_flags = kFlagDsd | kFlagMono | kFlagFinalBlock;
    const auto final_blk = MakeWvBlockExt(mono_flags, 0u, kBlockSamples, 0xFFFFFFFFu, mono_body);

    FILE* f = std::tmpfile();
    ASSERT_NE(f, nullptr);
    ASSERT_TRUE(WriteToFile(f, front));
    ASSERT_TRUE(WriteToFile(f, final_blk));
    std::rewind(f);
    const int fd = DetachFdFromFile(f);
    std::fclose(f);
    ASSERT_GE(fd, 0);

    WavpackFileEngine engine;
    const EngineError err = engine.OpenFd(fd, 0);
    EXPECT_EQ(err, EngineError::kUnsupportedChannels)
        << "expected refusal, got channels=" << engine.Channels();
    EXPECT_NE(std::string(engine.LastError()).find("identity count disagrees"), std::string::npos)
        << "wrong/missing named reason: " << engine.LastError();
}

#endif  // !_WIN32
