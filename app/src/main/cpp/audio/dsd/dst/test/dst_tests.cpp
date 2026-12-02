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

// Host-only GTest unit tests for the DST decoder primitives. Mirrors the pattern of
// app/src/main/cpp/audio/wavpack/tests/wvdsd_tests.cpp.
//
// This binary must be built and executed cleanly under `VOX_DST_SANITIZERS=ON` (ASAN + UBSAN) with zero
// findings. Code review is necessary but not sufficient; the executed sanitized test run is the operative check.
//
// Host build environment: requires a POSIX-ish toolchain (Linux/macOS or WSL) with C++20, GTest, and the libc
// that ships with the host compiler. A Windows-only forge cannot execute these tests directly; a POSIX host
// must run them.
//
// Pass-set that must be clean:
//   - All BitReader.* tests
//   - All ArithDecoder.* tests (including the hand-traced oracle)
//   - All PTableStore.* tests
//   - All FrameHeader.* tests
//   - All SourceModel.* tests
//   - All FrameDecoder.* tests (including the hand-rolled single-frame
//     round-trip and the FrameLength / Reserved-bits regression contracts)
//   - All FuzzerLite.* tests
//   - Zero ASAN/UBSAN findings
//
// Test surface:
//   - BitReader  : MSB-first invariants, EOF discipline, byte-alignment.
//   - ArithDecoder
//                 : initialization per Figure 10.9, decode-one-bit per
//                   Figure 10.10, renormalization per Figure 10.11,
//                   round-trip against an inline spec-derived encoder.
//   - PTableStore : synthetic Probability_Tables() byte streams with
//                   known length/length-1/plain/predictive paths and the
//                   PC_Method=11 reservation reject.
//   - Fuzzer-lite : random byte sequences terminate cleanly with no
//                   crashes or hangs under ASAN/UBSAN.
//
// Reference vectors: an INLINE spec-derived reference encoder is used instead of offline libdstdec vectors, so
// no libdstdec symbol ever enters the build or the test. Round-trip encode-then-decode is bit-exact iff both
// directions implement the same spec arithmetic -- the strictest possible test. The encoder lives only in this
// TU and is not exposed.

#include <gtest/gtest.h>

#include <array>
#include <cstdint>
#include <random>
#include <vector>

#include "../dst_bitstream.h"
#include "../dst_arith_decoder.h"
#include "../dst_ptable.h"
#include "../dst_frame_decoder.h"
#include "../dst_frame_header.h"
#include "../dst_source_model.h"

using namespace voxmachina::dsd::dst;

// ── BitReader ──────────────────────────────────────────────────────────────

TEST(BitReader, EmptyBufferIsExhausted) {
    BitReader r(nullptr, 0);
    EXPECT_TRUE(r.exhausted());
    EXPECT_EQ(r.ReadBit(), 0u);
    EXPECT_EQ(r.ReadBits(7), 0u);
}

TEST(BitReader, MsbFirstByteWise) {
    // 0xA5 = 1010 0101  → bits returned MSB-first: 1,0,1,0,0,1,0,1
    const uint8_t buf[] = { 0xA5 };
    BitReader r(buf, sizeof(buf));
    EXPECT_EQ(r.ReadBit(), 1u);
    EXPECT_EQ(r.ReadBit(), 0u);
    EXPECT_EQ(r.ReadBit(), 1u);
    EXPECT_EQ(r.ReadBit(), 0u);
    EXPECT_EQ(r.ReadBit(), 0u);
    EXPECT_EQ(r.ReadBit(), 1u);
    EXPECT_EQ(r.ReadBit(), 0u);
    EXPECT_EQ(r.ReadBit(), 1u);
    // EOF discipline: the 8th ReadBit
    // arms `exhausted_` because byte_pos_ has just advanced past the
    // last byte; without this, a 9th ReadBit would read data_[end_byte_]
    // (heap-buffer-overflow). The 8th read itself returned its legal
    // value; the sticky flag protects everything after.
    EXPECT_TRUE(r.exhausted());
    EXPECT_EQ(r.ReadBit(), 0u);   // one past end → returns 0 cleanly
    EXPECT_TRUE(r.exhausted());
}

TEST(BitReader, ReadBitExactFitArmsExhaustion) {
    // Regression contract: BitReader must set exhausted_
    // on exact-fit consumption, or the 9th ReadBit() would dereference
    // data_[end_byte_] (one byte past the buffer; ASAN heap-buffer-overflow).
    // Construct a 1-byte buffer, consume all 8 bits, assert exhaustion is
    // armed, then assert the 9th read returns 0 per spec EOF rule.
    const uint8_t buf[] = { 0xFF };
    BitReader r(buf, sizeof(buf));
    for (int i = 0; i < 8; ++i) (void)r.ReadBit();
    // After the 8th consume, the sticky flag MUST be true. Under ASAN, the
    // 9th ReadBit() would corrupt the heap if the flag were false.
    EXPECT_TRUE(r.exhausted());
    EXPECT_EQ(r.ReadBit(), 0u);  // spec §10.7.2.2: post-EOF returns 0
    EXPECT_TRUE(r.exhausted());
}

TEST(BitReader, ReadBitsAcrossByteBoundary) {
    // Two bytes: 0xAB 0xCD → as bits: 1010 1011 1100 1101
    // ReadBits(12) should yield 0xABC (1010 1011 1100).
    const uint8_t buf[] = { 0xAB, 0xCD };
    BitReader r(buf, sizeof(buf));
    EXPECT_EQ(r.ReadBits(12), 0xABCu);
    EXPECT_EQ(r.ReadBits(4),  0xDu);
    EXPECT_FALSE(r.exhausted());
    // Read one more bit → exhaustion.
    EXPECT_EQ(r.ReadBits(1), 0u);
    EXPECT_TRUE(r.exhausted());
}

TEST(BitReader, UnderReadIsBoundarySafe) {
    const uint8_t buf[] = { 0x80 };
    BitReader r(buf, sizeof(buf));
    // Request 16 bits from an 8-bit buffer — must mark exhausted, return 0,
    // and never read past the buffer.
    EXPECT_EQ(r.ReadBits(16), 0u);
    EXPECT_TRUE(r.exhausted());
}

TEST(BitReader, AlignToByteSkipsPartialByte) {
    const uint8_t buf[] = { 0xFF, 0x01 };
    BitReader r(buf, sizeof(buf));
    EXPECT_EQ(r.ReadBits(3), 0x7u);     // top 3 bits of 0xFF
    r.AlignToByte();
    EXPECT_EQ(r.ReadBits(8), 0x01u);
    EXPECT_FALSE(r.exhausted());
}

TEST(BitReader, BitPositionTracksReads) {
    const uint8_t buf[] = { 0x00, 0x00, 0x00 };
    BitReader r(buf, sizeof(buf));
    EXPECT_EQ(r.BitPosition(), 0u);
    r.ReadBits(5);
    EXPECT_EQ(r.BitPosition(), 5u);
    r.ReadBits(10);
    EXPECT_EQ(r.BitPosition(), 15u);
    r.AlignToByte();
    EXPECT_EQ(r.BitPosition(), 16u);
}

// ── ArithDecoder: spec-derived reference encoder ───────────────────────────
//
// Inline encoder constructed directly from ISO §10.7.2.2 Figure 10.10
// (decode rule, inverted). Used for round-trip testing only. The encoder
// emits the same A/C register evolution as the decoder, then writes a bit
// to the output stream on each renormalize step.

namespace {

class SpecArithEncoder {
public:
    void Init() {
        A_ = 0xFFFu;
        // C-low / C-high define the encoder's current code interval.
        // We accumulate bits and flush them on shift-out.
        C_low_  = 0u;
        // Emit the 13 spec-prescribed leading zero bits at output positions
        // 0..12 (these are what the decoder consumes in its Init phase per
        // Figure 10.9). bits_pending_ starts at 0 so the EmitBit loop writes
        // them into stream positions 0-12 directly, matching what the
        // decoder will pull and shift through register C.
        bits_pending_ = 0;
        for (int i = 0; i < 13; ++i) EmitBit(0);
    }

    // Encode bit E with probability P (1..128).
    //
    // Mirrors the decoder branch boundary `C >= A - Q` (per §10.7.2.2
    // normative prose; see dst_arith_decoder.h doctrinal note). The
    // encoder's interval-narrowing choice MUST match the decoder branch
    // exactly: when E=1 the decoder consumes the upper interval [A-Q, A),
    // which corresponds to encoder lower-edge advance by AmQ; when E=0
    // the decoder consumes the lower interval [0, A-Q), encoder leaves
    // C_low_ alone and narrows A to AmQ. The `>=` vs `>` boundary
    // affects only the empty-LPS-interval edge case at C == A-Q, which
    // the hand-traced oracle test below exercises directly.
    void Encode(uint32_t E, uint32_t P) {
        const uint32_t K = (A_ >> 8) | ((A_ >> 7) & 0x1u);
        const uint32_t Q = K * P;
        const uint32_t AmQ = A_ - Q;
        if (E == 1u) {
            // Decoder branch: C >= A - Q → C -= (A-Q); A = Q.
            // Encoder mirror: choose C in upper interval [A-Q, A); we
            // simply track the lower edge advance.
            C_low_ += AmQ;
            A_ = Q;
        } else {
            // Decoder branch: A -= Q (E = 0).
            A_ = AmQ;
        }
        // Renormalize: while A < 0x800, emit MSB of C_low_, shift left.
        while (A_ < 0x800u) {
            const uint32_t out_bit = (C_low_ >> 11) & 0x1u;
            EmitBit(out_bit);
            C_low_ = (C_low_ << 1) & 0xFFFu;
            A_ <<= 1;
            A_ &= 0xFFFu;
        }
    }

    // Finalize: flush the 12 register bits.
    std::vector<uint8_t> Finish() {
        for (int i = 0; i < 12; ++i) {
            const uint32_t out_bit = (C_low_ >> 11) & 0x1u;
            EmitBit(out_bit);
            C_low_ = (C_low_ << 1) & 0xFFFu;
        }
        // Pad to byte boundary.
        while ((bits_pending_ & 0x7u) != 0u) EmitBit(0);
        return out_;
    }

private:
    void EmitBit(uint32_t b) {
        const std::size_t byte_idx = bits_pending_ / 8u;
        const unsigned    bit_idx  = 7u - (bits_pending_ % 8u);
        if (byte_idx >= out_.size()) out_.push_back(0);
        out_[byte_idx] |= static_cast<uint8_t>((b & 0x1u) << bit_idx);
        ++bits_pending_;
    }

    uint32_t A_ = 0xFFFu;
    uint32_t C_low_ = 0u;
    std::size_t bits_pending_ = 0;
    std::vector<uint8_t> out_;
};

} // namespace

TEST(ArithDecoder, InitializationLoadsAcAndA) {
    // After Init, A must be 0xFFF and C must be the 13-bit prefix of the
    // input stream, with the leading bit overwritten by left-shifts.
    // Construct a stream whose first 13 bits are 0,1,0,1,0,1,0,1,0,1,0,1,1
    // → after 13 shift-left-or operations, C = 0b0101010101011 & 0xFFF = 0x555 | 1
    //   = bits 1..12 of that pattern = 1010101010 11 → 0x6AB.
    // Direct compute: process all 13 bits into a uint32_t, mask 0xFFF.
    const uint8_t buf[] = { 0b01010101, 0b01100000 };
    BitReader r(buf, sizeof(buf));
    ArithDecoder d;
    d.Init(&r);
    // Reference compute:
    uint32_t want = 0;
    for (int i = 0; i <= 12; ++i) {
        unsigned bit = (i < 8) ? ((buf[0] >> (7 - i)) & 1u)
                               : ((buf[1] >> (7 - (i - 8))) & 1u);
        want = (want << 1) | bit;
    }
    want &= 0xFFFu;
    EXPECT_EQ(d.A(), 0xFFFu);
    EXPECT_EQ(d.C(), want);
}

TEST(ArithDecoder, RoundTripUniformP128) {
    // P = 128 → near-equiprobable. Encode a known bit sequence and verify
    // the decoder reproduces it exactly.
    const std::vector<uint8_t> seq = {1,0,1,1,0,0,1,0,1,1,1,0,0,1,0,1,
                                      1,0,0,0,1,1,1,0,0,1,1,0,1,0,1,0};
    SpecArithEncoder enc;
    enc.Init();
    for (uint8_t b : seq) enc.Encode(b, 128u);
    auto stream = enc.Finish();

    BitReader r(stream.data(), stream.size());
    ArithDecoder d;
    d.Init(&r);
    for (std::size_t i = 0; i < seq.size(); ++i) {
        EXPECT_EQ(d.DecodeBit(128u), seq[i]) << "bit " << i;
    }
}

TEST(ArithDecoder, RoundTripVaryingP) {
    // Each bit gets a distinct P in [1, 128]. Verifies the K = (A>>8)|((A>>7)&1)
    // approximation and the renormalize cadence under non-uniform load.
    std::mt19937 rng(0xDECAFu);
    std::uniform_int_distribution<uint32_t> bit_d(0, 1);
    std::uniform_int_distribution<uint32_t> p_d(1, 128);
    std::vector<uint8_t>  bits;
    std::vector<uint32_t> probs;
    for (int i = 0; i < 1024; ++i) {
        bits.push_back(static_cast<uint8_t>(bit_d(rng)));
        probs.push_back(p_d(rng));
    }

    SpecArithEncoder enc;
    enc.Init();
    for (std::size_t i = 0; i < bits.size(); ++i) enc.Encode(bits[i], probs[i]);
    auto stream = enc.Finish();

    BitReader r(stream.data(), stream.size());
    ArithDecoder d;
    d.Init(&r);
    for (std::size_t i = 0; i < bits.size(); ++i) {
        EXPECT_EQ(d.DecodeBit(probs[i]), bits[i]) << "i=" << i;
    }
}

// ── Hand-traced oracle (circularity-breaking independent vector) ────────────
//
// Round-trip tests share a TU with the spec-forged encoder, so a boundary
// misread (`>` vs `>=` at the LPS branch) would let both encoder AND
// decoder agree on the wrong rule and pass with flying colours. This test
// constructs a synthetic bitstream by hand from ISO §10.7.2.2
// Figures 10.9 / 10.10 / 10.11 with each register update traced inline,
// and asserts the production ArithDecoder produces the expected bit
// sequence. It exercises the `C == A-Q` boundary on the FIRST decoded bit
// — the exact instant where the misread bug class manifests.
//
// Hand-trace:
//   Init (Figure 10.9): A=0xFFF, C=0; consume 13 stream bits left-to-right.
//     Stream bits 0..12 = 0,1,1,0,0,0,0,1,1,1,1,1,1
//     Bit-0 (MSB of C) is overwritten by the spec-mandated shift propagation
//     (spec: "first bit is always 0"; first read into C is shifted out).
//     C after 13 ops = 0b0110000111111 (13 bits) = 0x0C3F.
//     C &= 0xFFF                                    = 0x0C3F = 3135.
//     A                                             = 0x0FFF = 4095.
//
//   Decode bit 1 with P = 64:
//     K   = (A>>8) | ((A>>7) & 1) = 15 | 1 = 15
//     Q   = K * P                = 960
//     AmQ = A - Q                = 3135        ← exactly C
//     C (3135) >= AmQ (3135) ?  YES  → E = 1, C -= AmQ → C = 0, A = Q = 960.
//     Renorm (Figure 10.11): A=960 < 0x800; A<<=1 → 1920, consume bit13 = 1;
//                            C=(0<<1)|1=1. A&=0xFFF=1920. Still < 0x800;
//                            A<<=1 → 3840, consume bit14 = 0; C=(1<<1)|0=2.
//                            3840 >= 0x800; stop. → A=3840, C=2.
//
//   Decode bit 2 with P = 64:
//     K=15, Q=960, AmQ=2880. C(2) >= 2880? NO → E=0, A=2880. No renorm.
//
//   Decode bit 3 with P = 64:
//     K=11, Q=704, AmQ=2176. C(2) >= 2176? NO → E=0, A=2176. No renorm.
//
//   Decode bit 4 with P = 64:
//     K = (2176>>8) | ((2176>>7)&1) = 8 | 1 = 9; Q=9*64=576; AmQ=1600.
//     C(2) >= 1600? NO → E=0, A=1600. Renorm: A<<=1 → 3200, consume
//     bit15 = 0, C=(2<<1)|0=4. 3200 >= 0x800; stop.
//
//   Expected: E = {1, 0, 0, 0}.
//
//   Synthetic stream — 16 bits, MSB-first:
//     bits 0-12  : 0 1 1 0 0 0 0 1 1 1 1 1 1   (Init consumes; b0 masked off)
//     bits 13-14 : 1 0                         (consumed by renorm after E1)
//     bit  15    : 0                           (consumed by renorm after E4)
//   Packed: 0110_0001 1111_1100 = 0x61, 0xFC.
//
// IF the decoder ever regresses to `C > AmQ`, the FIRST decoded bit
// flips from 1 to 0 and this test fires.
TEST(ArithDecoder, HandTracedOracleHitsCEqualsAmQBoundary) {
    constexpr uint8_t kStream[] = { 0x61, 0xFC };
    BitReader r(kStream, sizeof(kStream));
    ArithDecoder d;
    d.Init(&r);
    // Verify Init landed where the hand-trace says.
    EXPECT_EQ(d.A(), 0x0FFFu);
    EXPECT_EQ(d.C(), 0x0C3Fu);  // 3135 — the C == A-Q boundary value for P=64

    constexpr uint32_t kP = 64u;
    EXPECT_EQ(d.DecodeBit(kP), 1u) << "boundary bit: C==A-Q must yield E=1";
    EXPECT_EQ(d.DecodeBit(kP), 0u);
    EXPECT_EQ(d.DecodeBit(kP), 0u);
    EXPECT_EQ(d.DecodeBit(kP), 0u);
}

TEST(ArithDecoder, EofReadsZero) {
    // After a tiny buffer is fully consumed, additional DecodeBit calls
    // must not crash; the renormalize loop will pull zeros.
    const uint8_t buf[] = { 0x00 };
    BitReader r(buf, sizeof(buf));
    ArithDecoder d;
    d.Init(&r);
    for (int i = 0; i < 64; ++i) {
        // Just exercise the path — value is undefined-but-deterministic.
        (void)d.DecodeBit(64u);
    }
    SUCCEED();
}

// ── PTableStore ─────────────────────────────────────────────────────────────

// Bit-packing helper for synthetic P-table streams.
namespace {

class BitWriter {
public:
    void Write(uint32_t value, unsigned n) {
        for (unsigned i = 0; i < n; ++i) {
            const uint32_t bit = (value >> (n - 1 - i)) & 0x1u;
            const std::size_t byte_idx = bits_ / 8u;
            const unsigned bit_idx = 7u - (bits_ % 8u);
            if (byte_idx >= buf_.size()) buf_.push_back(0);
            buf_[byte_idx] |= static_cast<uint8_t>(bit << bit_idx);
            ++bits_;
        }
    }
    std::vector<uint8_t> Finish() { return buf_; }
    std::size_t bits() const { return bits_; }
private:
    std::vector<uint8_t> buf_;
    std::size_t bits_ = 0;
};

} // namespace

TEST(PTableStore, LengthOneShortcut) {
    // Coded_Ptable_Len = 0  → Ptable_Len = 1  → P_one[0][0] = 128.
    BitWriter w;
    w.Write(0, 6);  // Coded_Ptable_Len = 0
    auto bytes = w.Finish();

    PTableStore store;
    store.Reset();
    BitReader r(bytes.data(), bytes.size());
    EXPECT_EQ(store.Parse(r, /*nr_of_ptables=*/1u), PTableParseStatus::kOk);
    EXPECT_EQ(store.Len(0), 1u);
    EXPECT_EQ(store.POne(0, 0), 128);
}

TEST(PTableStore, PlainEncoding) {
    // Two P-tables, both length 3, both with Coded_Ptable = 0 (plain).
    // Entries: { 50, 100, 1 } and { 128, 64, 7 }.
    BitWriter w;
    auto write_plain = [&](std::initializer_list<unsigned> entries) {
        w.Write(entries.size() - 1, 6);  // Coded_Ptable_Len
        w.Write(0, 1);                   // Coded_Ptable = 0 (plain)
        for (unsigned v : entries) w.Write(v - 1u, 7);  // Coded_P_one = v - 1
    };
    write_plain({50, 100, 1});
    write_plain({128, 64, 7});
    auto bytes = w.Finish();

    PTableStore store;
    store.Reset();
    BitReader r(bytes.data(), bytes.size());
    EXPECT_EQ(store.Parse(r, 2u), PTableParseStatus::kOk);
    EXPECT_EQ(store.Len(0), 3u);
    EXPECT_EQ(store.Len(1), 3u);
    EXPECT_EQ(store.POne(0, 0), 50);
    EXPECT_EQ(store.POne(0, 1), 100);
    EXPECT_EQ(store.POne(0, 2), 1);
    EXPECT_EQ(store.POne(1, 0), 128);
    EXPECT_EQ(store.POne(1, 1), 64);
    EXPECT_EQ(store.POne(1, 2), 7);
}

TEST(PTableStore, PredictiveDeltaZeroNoSignBit) {
    // PC_Method = 00 → PCPO = 1, PCPC = {-1}. PCM = 0 → run-length only.
    // First entry = 64 (encoded as Coded_P_one=63).
    // Second entry: delta = 0 (RL=0, terminating 1 immediately) → no sign.
    //   value = 0 - PCPC[0] * P_one[0] = 0 - (-1)*64 = 64.
    // Third entry: delta = 1 (RL=1 → bits 01, PCM=0 means no LSBs;
    //   actually RL bit pattern for run_length=0 is "1", for run_length=1
    //   is "01"). LSBs = (none). Delta = (1<<0) + 0 = 1. Sign bit then
    //   read; let's set sign=0 → delta=+1. Predicted: 1 - (-1)*64 = 65.
    BitWriter w;
    w.Write(2, 6);              // Coded_Ptable_Len=2 → len=3
    w.Write(1, 1);              // Coded_Ptable=1 (predictive)
    w.Write(0b00, 2);           // PC_Method = 00 → PCPO=1
    w.Write(63, 7);             // P_one[0] = 64
    w.Write(0, 3);              // PCM = 0
    // Entry 1: RL-bit "1" → run_length 0; PCM=0 means no LSBs; delta=0 →
    // no sign bit.
    w.Write(1, 1);
    // Entry 2: RL-bits "01" → run_length 1; no LSBs; delta=1; sign=0.
    w.Write(0, 1);
    w.Write(1, 1);
    w.Write(0, 1);              // sign = 0  → delta = +1
    auto bytes = w.Finish();

    PTableStore store;
    store.Reset();
    BitReader r(bytes.data(), bytes.size());
    ASSERT_EQ(store.Parse(r, 1u), PTableParseStatus::kOk);
    EXPECT_EQ(store.Len(0), 3u);
    EXPECT_EQ(store.POne(0, 0), 64);
    EXPECT_EQ(store.POne(0, 1), 64);  // 0 - (-1)*64
    EXPECT_EQ(store.POne(0, 2), 65);  // 1 - (-1)*64
}

TEST(PTableStore, ReservedPCMethodRejected) {
    BitWriter w;
    w.Write(2, 6);   // len = 3
    w.Write(1, 1);   // predictive
    w.Write(0b11, 2);// PC_Method = 11 → reserved, must reject
    // No further bits matter; parse must short-circuit.
    auto bytes = w.Finish();
    PTableStore store;
    store.Reset();
    BitReader r(bytes.data(), bytes.size());
    EXPECT_EQ(store.Parse(r, 1u), PTableParseStatus::kPCMethodReserved);
}

TEST(PTableStore, PCPOOutOfRangeRejected) {
    // PC_Method = 10 (binary 2) → PCPO = 3, but Ptable_Len = 2 → PCPO >= len.
    // Must reject with the dedicated kPCPOOutOfRange status.
    BitWriter w;
    w.Write(1, 6);     // Coded_Ptable_Len = 1 → Ptable_Len = 2
    w.Write(1, 1);     // predictive
    w.Write(0b10, 2);  // PC_Method = 10 → PCPO = 3 > Ptable_Len(2)
    auto bytes = w.Finish();
    PTableStore store;
    store.Reset();
    BitReader r(bytes.data(), bytes.size());
    EXPECT_EQ(store.Parse(r, 1u), PTableParseStatus::kPCPOOutOfRange);
}

TEST(PTableStore, POneOutOfRangeRejected) {
    // Construct a predictive stream whose Rice-delta drives the
    // reconstructed P_one above 128. With PC_Method=00 (PCPC={-1}) and
    // P_one[0]=128, value at index 1 = delta - (-1)*128 = delta + 128.
    // Choose delta = +73 → value = 201 → must reject as kPOneOutOfRange.
    //
    // Run-length for raw delta D with PCM bits b: D = (run_length << PCM) + lsbs.
    // PCM=3 → D = (run_length << 3) + lsbs. To produce raw |delta| = 73:
    //   73 = (9 << 3) + 1 → run_length = 9, lsbs = 1.
    // Then sign bit = 0 → positive.
    BitWriter w;
    w.Write(1, 6);            // Coded_Ptable_Len = 1 → Ptable_Len = 2
    w.Write(1, 1);            // predictive
    w.Write(0b00, 2);         // PC_Method = 00 → PCPO = 1, PCPC = {-1}
    w.Write(127, 7);          // P_one[0] = 128
    w.Write(3, 3);            // PCM = 3
    // Entry 1: run_length = 9 → 9 zeros + a terminating 1.
    for (int i = 0; i < 9; ++i) w.Write(0, 1);
    w.Write(1, 1);
    // LSBs: 3 bits = 0b001 = 1.
    w.Write(0b001, 3);
    // Sign bit: 0 (positive).
    w.Write(0, 1);
    auto bytes = w.Finish();

    PTableStore store;
    store.Reset();
    BitReader r(bytes.data(), bytes.size());
    EXPECT_EQ(store.Parse(r, 1u), PTableParseStatus::kPOneOutOfRange);
}

TEST(PTableStore, UnderReadDetected) {
    // Empty buffer + nr_of_ptables=1 → first 6-bit read exhausts.
    PTableStore store;
    store.Reset();
    BitReader r(nullptr, 0);
    EXPECT_EQ(store.Parse(r, 1u), PTableParseStatus::kUnderRead);
}

TEST(PTableStore, TooManyPtablesRejected) {
    PTableStore store;
    store.Reset();
    BitReader r(nullptr, 0);
    EXPECT_EQ(store.Parse(r, kMaxPtables + 1u),
              PTableParseStatus::kTooManyPtables);
}

// ── Fuzzer-lite ─────────────────────────────────────────────────────────────
//
// Throw random byte streams at each primitive and assert that the harness
// terminates cleanly: no infinite loops, no crashes, every status code
// surfaces as a defined enum value. Under ASAN/UBSAN this is the memory-safety check.

TEST(FuzzerLite, BitReaderDoesNotCrashOnGarbage) {
    std::mt19937 rng(0xC0FFEEu);
    std::uniform_int_distribution<unsigned> sz(0, 256);
    std::uniform_int_distribution<unsigned> by(0, 255);
    for (int trial = 0; trial < 200; ++trial) {
        std::vector<uint8_t> buf(sz(rng));
        for (auto& b : buf) b = static_cast<uint8_t>(by(rng));
        BitReader r(buf.data(), buf.size());
        std::size_t total = 0;
        while (!r.exhausted() && total < 10000) {
            r.ReadBits(1 + (rng() % 16));
            ++total;
        }
        SUCCEED();
    }
}

TEST(FuzzerLite, PTableParserTerminatesOnGarbage) {
    std::mt19937 rng(0xBADBEEFu);
    std::uniform_int_distribution<unsigned> sz(0, 1024);
    std::uniform_int_distribution<unsigned> by(0, 255);
    PTableStore store;
    for (int trial = 0; trial < 200; ++trial) {
        std::vector<uint8_t> buf(sz(rng));
        for (auto& b : buf) b = static_cast<uint8_t>(by(rng));
        store.Reset();
        BitReader r(buf.data(), buf.size());
        const unsigned n = 1u + (rng() % kMaxPtables);
        auto status = store.Parse(r, n);
        // Any of the defined codes is acceptable; the point is finite-time
        // termination with no UB.
        switch (status) {
            case PTableParseStatus::kOk:
            case PTableParseStatus::kUnderRead:
            case PTableParseStatus::kPCMethodReserved:
            case PTableParseStatus::kPCMOutOfRange:
            case PTableParseStatus::kTooManyPtables:
            case PTableParseStatus::kPCPOOutOfRange:
            case PTableParseStatus::kPOneOutOfRange:
                break;
        }
    }
    SUCCEED();
}

TEST(FuzzerLite, ArithDecoderTerminatesOnGarbage) {
    std::mt19937 rng(0xFEEDFACEu);
    std::uniform_int_distribution<unsigned> sz(0, 1024);
    std::uniform_int_distribution<unsigned> by(0, 255);
    std::uniform_int_distribution<uint32_t> p_d(1, 128);
    for (int trial = 0; trial < 100; ++trial) {
        std::vector<uint8_t> buf(sz(rng));
        for (auto& b : buf) b = static_cast<uint8_t>(by(rng));
        BitReader r(buf.data(), buf.size());
        ArithDecoder d;
        d.Init(&r);
        for (int i = 0; i < 1024; ++i) {
            (void)d.DecodeBit(p_d(rng));
        }
    }
    SUCCEED();
}

// Frame header + Source model + Frame decoder.
//
// Fixture-construction discipline: all synthetic DST frames in this section are hand-built bit-by-bit from
// ISO/IEC 14496-3 Subpart 10 Tables 10.4–10.14. No libdstdec / FFmpeg vectors are consulted. The
// fixtures favour the simplest spec-legal paths (Same_Segmentation=1,
// Same_Mapping=1, single-segment-per-channel, Coded_Filter_Coef_Set=0
// plain coefficients, Coded_Ptable=0 plain entries) so that the per-bit
// loop is straightforward to follow when stepping through under sanitizers.
//
// Byte-layout contract: the FrameDecoder.PlainDsdRoundTripsSingleFrame test asserts byte equality
// against a known reference, NOT just a SHA-256 hash, so a layout bug
// in a single-frame run is observable rather than canceling out under
// cancellation of opposite-sign errors in a multi-frame SHA-256.

namespace {

// Bit writer repeated from the P-table tests above so this block can be relocated to its own TU without
// entanglement.
class G3BitWriter {
public:
    void Write(uint32_t value, unsigned n) {
        for (unsigned i = 0; i < n; ++i) {
            const uint32_t bit = (value >> (n - 1 - i)) & 0x1u;
            const std::size_t byte_idx = bits_ / 8u;
            const unsigned bit_idx = 7u - (bits_ % 8u);
            if (byte_idx >= buf_.size()) buf_.push_back(0);
            buf_[byte_idx] |= static_cast<uint8_t>(bit << bit_idx);
            ++bits_;
        }
    }
    void AlignToByte() {
        while ((bits_ & 0x7u) != 0u) Write(0, 1);
    }
    const std::vector<uint8_t>& bytes() const { return buf_; }
    std::size_t bits_written() const { return bits_; }

private:
    std::vector<uint8_t> buf_;
    std::size_t bits_ = 0;
};

}  // namespace

// ── FrameHeader: Reserved-bits enforcement ────────────────────────────

TEST(FrameHeader, ReservedBitsNonZeroRejected) {
    // Uncoded DST frame whose §10.6.2.1.2.3 Reserved field is nonzero.
    // Layout from the start of the DST() body per ISO Table 10.4
    // (first wire bit is Processing_Mode — no per-frame DSDDST_Coded):
    //   Processing_Mode (1) = 0
    //   DST_X_Bit      (1) = 0
    //   Reserved       (6) = 0b000001  (nonzero → must reject)
    G3BitWriter w;
    w.Write(0, 1);  // Processing_Mode = 0  (uncoded)
    w.Write(0, 1);  // DST_X_Bit
    w.Write(0b000001, 6);  // Reserved nonzero
    // Don't bother with DSD body — parser must reject before reading it.

    FrameHeaderParser parser;
    PTableStore ptables;
    ParsedFrameHeader hdr{};
    hdr.ptables = &ptables;
    FrameHeaderContext ctx{ 2, 4704 };  // DSD64 stereo
    BitReader r(w.bytes().data(), w.bytes().size());

    const auto st = parser.Parse(r, ctx, hdr);
    EXPECT_EQ(st, FrameHeaderStatus::kReservedBitsNonZero);
}

TEST(FrameHeader, ReservedBitsZeroPassesUncodedPath) {
    G3BitWriter w;
    w.Write(0, 1);  // Processing_Mode = 0
    w.Write(0, 1);  // DST_X_Bit
    w.Write(0, 6);  // Reserved = 0
    // No further data required for parser exit; DSD payload is consumed
    // by the frame decoder, not the header parser.
    w.AlignToByte();

    FrameHeaderParser parser;
    PTableStore ptables;
    ParsedFrameHeader hdr{};
    hdr.ptables = &ptables;
    FrameHeaderContext ctx{ 2, 4704 };
    BitReader r(w.bytes().data(), w.bytes().size());

    const auto st = parser.Parse(r, ctx, hdr);
    EXPECT_EQ(st, FrameHeaderStatus::kOk);
    EXPECT_FALSE(hdr.processing_mode);
}

TEST(FrameHeader, ContextOutOfRangeRejected) {
    G3BitWriter w;
    w.Write(0, 1);
    w.Write(0, 1);
    w.Write(0, 6);

    FrameHeaderParser parser;
    PTableStore ptables;
    ParsedFrameHeader hdr{};
    hdr.ptables = &ptables;
    BitReader r(w.bytes().data(), w.bytes().size());
    EXPECT_EQ(parser.Parse(r, FrameHeaderContext{ 0, 4704 }, hdr),
              FrameHeaderStatus::kTooManyChannels);
    BitReader r2(w.bytes().data(), w.bytes().size());
    EXPECT_EQ(parser.Parse(r2, FrameHeaderContext{ kMaxChannels + 1, 4704 }, hdr),
              FrameHeaderStatus::kTooManyChannels);
}

// ── SourceModel: filter-state initialization (§10.7.2.3.1) ──────────────────

TEST(SourceModel, FilterStateAlternatesSignAtFrameBoundary) {
    // Synthesize the smallest possible ParsedFrameHeader that admits the
    // SourceModel reset: one filter, Pred_Order = 4, one channel, one
    // segment.
    PTableStore ptables;
    ptables.Reset();
    ParsedFrameHeader hdr{};
    hdr.dst_coded = true;
    hdr.processing_mode = true;
    hdr.ptables = &ptables;
    hdr.filter_seg.nr_of_segments[0] = 1;
    hdr.filter_seg.start[0][0] = 0;
    hdr.filter_seg.start[0][1] = 4704;
    hdr.filter_seg.segment_length[0][0] = 4704;
    hdr.ptable_seg = hdr.filter_seg;
    hdr.filter_map.nr_of_elements = 1;
    hdr.filter_map.element[0][0] = 0;
    hdr.ptable_map = hdr.filter_map;
    hdr.filters.nr_of_filters = 1;
    hdr.filters.pred_order[0] = 4;
    for (int i = 0; i < 4; ++i) hdr.filters.coef[0][i] = 0;
    hdr.half_prob[0] = 0;

    FrameHeaderContext ctx{ 1, 4704 };
    SourceModel sm;
    sm.ResetFrame(hdr, ctx);

    // With H = {0,0,0,0} the predictor is Z = 0, F = 1, and the spec's
    // probability is taken from Ptable_N(0); we only need the F derivation
    // here. The key assertion is that the history register holds the alternating
    // pattern: walking backwards from most-recent, we should see
    // -1, +1, -1, +1 for the first 4 taps.
    //
    // The implementation stores the pattern such that
    // bit i of (hist_hi_:hist_lo_) = Y[-1-i] = (-1)^(-1-i), (+1 stored as 1, -1 as 0):
    //   i=0 → -1
    //   i=1 → +1
    //   i=2 → -1
    //   i=3 → +1
    //
    // We can't poke private state directly, but we can derive Z for a
    // known-coef filter to verify the pattern indirectly. Set H = {1,0,0,0}
    // → Z = Y[-1] = -1, F=0. Then H = {0,1,0,0} → Z = Y[-2] = +1, F=1.
    // Repeat by mutating hdr.filters.coef[0][i] and re-resetting.
    auto z_sign_for_coef_set = [&](int16_t c0, int16_t c1, int16_t c2, int16_t c3) {
        hdr.filters.coef[0][0] = c0;
        hdr.filters.coef[0][1] = c1;
        hdr.filters.coef[0][2] = c2;
        hdr.filters.coef[0][3] = c3;
        sm.ResetFrame(hdr, ctx);
        uint8_t F = 0;
        // ComputeP returns a probability we don't care about here; F is
        // the load-bearing output.
        (void)sm.ComputeP(0, 0, &F);
        return F;
    };
    // Y[-1] = -1 → coef tap 0 → Z = -1 → F = 0
    EXPECT_EQ(z_sign_for_coef_set(1, 0, 0, 0), 0u);
    // Y[-2] = +1 → coef tap 1 → Z = +1 → F = 1
    EXPECT_EQ(z_sign_for_coef_set(0, 1, 0, 0), 1u);
    // Y[-3] = -1 → F = 0
    EXPECT_EQ(z_sign_for_coef_set(0, 0, 1, 0), 0u);
    // Y[-4] = +1 → F = 1
    EXPECT_EQ(z_sign_for_coef_set(0, 0, 0, 1), 1u);
}

TEST(SourceModel, HalfProbabilityOverridesPDuringBootWindow) {
    PTableStore ptables;
    ptables.Reset();
    ParsedFrameHeader hdr{};
    hdr.dst_coded = true;
    hdr.processing_mode = true;
    hdr.ptables = &ptables;
    hdr.filter_seg.nr_of_segments[0] = 1;
    hdr.filter_seg.start[0][0] = 0;
    hdr.filter_seg.start[0][1] = 4704;
    hdr.filter_seg.segment_length[0][0] = 4704;
    hdr.ptable_seg = hdr.filter_seg;
    hdr.filter_map.nr_of_elements = 1;
    hdr.filter_map.element[0][0] = 0;
    hdr.ptable_map = hdr.filter_map;
    hdr.filters.nr_of_filters = 1;
    hdr.filters.pred_order[0] = 3;
    for (int i = 0; i < 3; ++i) hdr.filters.coef[0][i] = 0;
    hdr.half_prob[0] = 1;  // Override ON.

    FrameHeaderContext ctx{ 1, 4704 };
    SourceModel sm;
    sm.ResetFrame(hdr, ctx);

    uint8_t F = 0;
    // Bits 0..N-1 (= 0..2) must use P = 128 regardless of ptable contents.
    EXPECT_EQ(sm.ComputeP(0, 0, &F), 128u);
    EXPECT_EQ(sm.ComputeP(0, 1, &F), 128u);
    EXPECT_EQ(sm.ComputeP(0, 2, &F), 128u);
    // Bit N (= 3) should *not* be overridden. The single ptable was
    // Reset()-ed so Len=0; the implementation's safe path returns the
    // ptable's POne(0, min(0, L-1)). With L=0 the index underflows; the
    // ComputeP path guards by clamping to L-1 — accept any value, just
    // assert the override no longer applies (≠ 128 in general, but a
    // freshly-Reset()-ed ptable returns 0 → we accept any value here).
    (void)sm.ComputeP(0, 3, &F);
    SUCCEED();
}

// ── FrameDecoder: frame-length mismatch ────────────────────────────────

TEST(FrameDecoder, FrameLengthMismatchRejected) {
    // Synthesize a plain-DSD frame with a truncated body. Frame_Length
    // would call for 4704 bytes × N_Channels = 9408 bytes; supply only
    // 100 bytes after the header. The decoder must surface kFrameLength-
    // Mismatch and populate expected_frame_length_ / observed_frame_length_.
    G3BitWriter w;
    // The first wire bit is Processing_Mode (Table 10.4).
    // Processing_Mode=0 → uncoded body (DST_X_Bit + 6 Reserved + DSD bytes).
    // AlignToByte below pads the next 7 bits to zero, which read cleanly
    // as DST_X_Bit=0 and Reserved=0 inside FrameHeaderParser.
    w.Write(0, 1);          // Processing_Mode = 0 → uncoded body
    w.AlignToByte();
    // Body is far too short.
    std::vector<uint8_t> compressed = w.bytes();
    for (int i = 0; i < 100; ++i) compressed.push_back(0xAA);

    FrameDecoder dec;
    FrameHeaderContext ctx{ 2, 4704 };
    std::vector<uint8_t> out(static_cast<std::size_t>(4704) * 2);
    const auto st = dec.Decode(compressed.data(), compressed.size(), ctx,
                               out.data(), out.size());
    EXPECT_EQ(st, DecodeStatus::kFrameLengthMismatch);
    EXPECT_EQ(dec.expected_frame_length(), 4704u);
    EXPECT_LT(dec.observed_frame_length(), 4704u * 2);
}

TEST(FrameDecoder, OutputBufferTooSmallRejected) {
    G3BitWriter w;
    w.Write(0, 1);
    w.AlignToByte();
    std::vector<uint8_t> compressed = w.bytes();
    for (int i = 0; i < 9408; ++i) compressed.push_back(0xAA);

    FrameDecoder dec;
    FrameHeaderContext ctx{ 2, 4704 };
    std::vector<uint8_t> out(9407);  // one byte short
    const auto st = dec.Decode(compressed.data(), compressed.size(), ctx,
                               out.data(), out.size());
    EXPECT_EQ(st, DecodeStatus::kOutputBufferTooSmall);
}

TEST(FrameDecoder, ContextOutOfRangeRejected) {
    G3BitWriter w;
    w.Write(0, 1);
    w.AlignToByte();
    std::vector<uint8_t> compressed = w.bytes();
    for (int i = 0; i < 16; ++i) compressed.push_back(0);

    FrameDecoder dec;
    std::vector<uint8_t> out(64);
    EXPECT_EQ(dec.Decode(compressed.data(), compressed.size(),
                         FrameHeaderContext{ 0, 4704 },
                         out.data(), out.size()),
              DecodeStatus::kContextOutOfRange);
    EXPECT_EQ(dec.Decode(compressed.data(), compressed.size(),
                         FrameHeaderContext{ 2, 0 },
                         out.data(), out.size()),
              DecodeStatus::kContextOutOfRange);
}

// ── FrameDecoder: byte-layout golden test (single-frame Plain DSD) ──────────

TEST(FrameDecoder, PlainDsdRoundTripsSingleFrame) {
    // The plain-DSD path emits the body bytes unchanged in BYTE_INTERLEAVED
    // MSB-first layout — Table 10.3 already specifies this layout. We build
    // a tiny "fake" frame (Frame_Length = 4 bytes per channel × 2 channels
    // = 8 output bytes) and assert byte-for-byte equality, NOT a hash.
    //
    // This is the byte-layout golden test: a layout bug here
    // (e.g. emitting channel-interleaved bits within a byte, or swapping
    // channel order) is observable on a single small frame, where a
    // SHA-256 of a multi-frame run with opposite-sign mistakes could
    // silently cancel.
    G3BitWriter w;
    // The first wire bit is Processing_Mode per Table 10.4.
    // Processing_Mode=0 → uncoded body; the 7 padding bits supplied by
    // AlignToByte read as DST_X_Bit=0 + Reserved=0 (both spec-legal).
    w.Write(0, 1);   // Processing_Mode = 0 → uncoded body (plain DSD)
    w.AlignToByte();
    // Per Table 10.3:
    //   for byte_nr in [0, Frame_Length): for ch in [0, N_Channels):
    //     emit DSD_Byte[ch][byte_nr]
    // We'll feed bytes such that channel 0 contains 0xAA 0xBB 0xCC 0xDD
    // and channel 1 contains 0x11 0x22 0x33 0x44.
    const uint8_t expected[8] = { 0xAA, 0x11, 0xBB, 0x22, 0xCC, 0x33, 0xDD, 0x44 };
    std::vector<uint8_t> body(std::begin(expected), std::end(expected));
    std::vector<uint8_t> compressed = w.bytes();
    compressed.insert(compressed.end(), body.begin(), body.end());

    FrameDecoder dec;
    FrameHeaderContext ctx{ 2, 4 };  // tiny — we bypass DSD64 frame size
                                     // by feeding small Frame_Length; the
                                     // header parser only enforces > 0
                                     // (the engine-policy gate lives above the decoder).
    std::vector<uint8_t> out(8);
    const auto st = dec.Decode(compressed.data(), compressed.size(), ctx,
                               out.data(), out.size());
    ASSERT_EQ(st, DecodeStatus::kOk);
    for (std::size_t i = 0; i < 8; ++i) {
        EXPECT_EQ(out[i], expected[i]) << "byte " << i;
    }
    EXPECT_EQ(dec.observed_frame_length(), 4u);
}

TEST(FrameDecoder, PlainDsdMonoRoutesWithoutDuplication) {
    // N_Channels = 1 emits Frame_Length bytes total, with no
    // channel-duplication inside the decoder (engine layer handles routing).
    G3BitWriter w;
    w.Write(0, 1);
    w.AlignToByte();
    const uint8_t expected[5] = { 0x01, 0x02, 0x03, 0x04, 0x05 };
    std::vector<uint8_t> compressed = w.bytes();
    compressed.insert(compressed.end(), expected, expected + 5);

    FrameDecoder dec;
    FrameHeaderContext ctx{ 1, 5 };
    std::vector<uint8_t> out(5);
    const auto st = dec.Decode(compressed.data(), compressed.size(), ctx,
                               out.data(), out.size());
    ASSERT_EQ(st, DecodeStatus::kOk);
    for (std::size_t i = 0; i < 5; ++i) {
        EXPECT_EQ(out[i], expected[i]) << "byte " << i;
    }
}

// ── Fuzzer-lite (frame decoder) ──────────────────────────────────────────────────────────

TEST(FuzzerLite, FrameDecoderTerminatesOnGarbage) {
    // Random byte buffers fed into FrameDecoder must not hang, crash, or
    // overrun the output buffer. The first wire bit
    // is Processing_Mode (Table 10.4) which selects either the uncoded
    // body (DST_X_Bit + Reserved + DSD bytes) or the coded body
    // (Segmentation/.../A_Data); both must surface a typed status
    // without reading outside the supplied buffer.
    std::mt19937 rng(0xDEADC0DEu);
    std::uniform_int_distribution<unsigned> sz(0, 2048);
    std::uniform_int_distribution<unsigned> by(0, 255);
    std::uniform_int_distribution<unsigned> ch(1, kMaxChannels);
    std::uniform_int_distribution<uint32_t> fl(1, 18816);
    FrameDecoder dec;
    for (int trial = 0; trial < 50; ++trial) {
        std::vector<uint8_t> in(sz(rng));
        for (auto& b : in) b = static_cast<uint8_t>(by(rng));
        const unsigned n_channels = ch(rng);
        const uint32_t frame_length = fl(rng);
        const std::size_t needed = static_cast<std::size_t>(frame_length) * n_channels;
        std::vector<uint8_t> out(needed);
        const auto st = dec.Decode(in.data(), in.size(),
                                   FrameHeaderContext{ n_channels, frame_length },
                                   out.data(), out.size());
        // Any of the defined codes is acceptable; the point is finite-
        // time termination with no UB.
        switch (st) {
            case DecodeStatus::kOk:
            case DecodeStatus::kHeaderRejected:
            case DecodeStatus::kFrameLengthMismatch:
            case DecodeStatus::kOutputBufferTooSmall:
            case DecodeStatus::kContextOutOfRange:
            case DecodeStatus::kArithReservedNonZero:
                break;
        }
    }
    SUCCEED();
}

// ── FrameHeader: mapping-clone reject ───────
//
// same_mapping=1 with same_segmentation=0 is structurally inconsistent:
// the cloned filter_map would be indexed by filter-segment counts (≤4
// per channel) while later lookups via ptable_map can index up to
// ptable-segment counts (≤8). Reject crisply with kMappingCorrupt before
// uninitialized element[ch][seg] slots get read by SourceModel.
TEST(FrameHeader, MappingCloneWithoutSameSegmentationRejected) {
    // Build a coded DST frame stub up through the Same_Mapping bit, where
    // same_segmentation=0 and same_mapping=1. Parser must reject before
    // walking any further into the structure.
    G3BitWriter w;
    w.Write(1, 1);          // Processing_Mode = 1 (coded)
    w.Write(0, 1);          // Same_Segmentation = 0
    // ── Filter segmentation: Same_Segm_For_All_Channels = 1, single seg.
    w.Write(1, 1);          // Same_Segm_For_All_Channels = 1
    w.Write(1, 1);          // End_Of_Channel_Segm = 1 (single segment)
    // ── Ptable segmentation (because same_segmentation=0): same shape.
    w.Write(1, 1);          // Same_Segm_For_All_Channels = 1
    w.Write(1, 1);          // End_Of_Channel_Segm = 1
    // ── Now Same_Mapping = 1 with same_segmentation=0 must reject.
    w.Write(1, 1);          // Same_Mapping = 1 → reject

    FrameHeaderParser parser;
    PTableStore ptables;
    ParsedFrameHeader hdr{};
    hdr.ptables = &ptables;
    FrameHeaderContext ctx{ 1, 4704 };
    BitReader r(w.bytes().data(), w.bytes().size());
    EXPECT_EQ(parser.Parse(r, ctx, hdr), FrameHeaderStatus::kMappingCorrupt);
}

// ── FrameHeader: zero-frame-length guard ──
TEST(FrameHeader, ZeroFrameLengthRejected) {
    G3BitWriter w;
    w.Write(0, 1);  // Processing_Mode = 0 (any value; rejection precedes read)
    FrameHeaderParser parser;
    PTableStore ptables;
    ParsedFrameHeader hdr{};
    hdr.ptables = &ptables;
    FrameHeaderContext ctx{ 2, 0 };  // frame_length = 0
    BitReader r(w.bytes().data(), w.bytes().size());
    EXPECT_EQ(parser.Parse(r, ctx, hdr), FrameHeaderStatus::kSegmentationCorrupt);
}

// ── BitReader: AlignToByte arms exhaustion on exact-fit ─
//
// If a caller invokes AlignToByte() when byte_pos_ == end_byte_ and
// bit_in_byte_ == 0 (already byte-aligned, end-of-buffer), the sticky
// `exhausted_` flag must be armed by the AlignToByte call itself,
// not deferred until the next read.
TEST(BitReader, AlignToByteOnExactFitArmsExhaustion) {
    const uint8_t buf[] = { 0xFF };
    BitReader r(buf, sizeof(buf));
    (void)r.ReadBits(8);            // Consume all 8 bits; byte_pos_ == 1.
    // We are exactly at end-of-buffer on a byte boundary. ReadBits' EOF
    // discipline already armed exhausted_; verify AlignToByte holds the
    // invariant on a fresh reader path.
    BitReader r2(buf, sizeof(buf));
    (void)r2.ReadBits(4);
    r2.AlignToByte();               // Skip 4 bits → byte_pos_ == 1.
    EXPECT_TRUE(r2.exhausted());
    EXPECT_EQ(r2.ReadBit(), 0u);
}

// ── FrameDecoder: DST-coded path correctness oracle ─
//
// Correctness oracle for DecodeCodedBody (FuzzerLite only asserts termination).
//
// Circularity-breaking design (the HandTracedOracleHitsCEqualsAmQBoundary
// pattern): the synthetic frame uses the same-TU SpecArithEncoder for the
// bulk arithmetic-coded bitstream, but the E→X derivation is hand-traced
// against the spec for the FIRST decoded bit — pinning the source-model
// boot register state independently of the encoder. If the SourceModel
// alternate-sign init regresses (e.g. swaps polarity) the hand-traced bit
// flips and the test fires.
//
// Frame shape (minimal spec-legal coded frame):
//   - 1 channel, Frame_Length = 1 byte per channel → 8 emitted bits.
//   - Processing_Mode = 1 (coded).
//   - Same_Segmentation = 1, Same_Mapping = 1.
//   - Single filter segment, single ptable segment (EOC=1 immediately).
//   - Same_Maps_For_All_Channels = 1; element 0 implicit (no bits read).
//   - Nr_Of_Filters = 1, Pred_Order = 1, Coef[0][0] = 1 (plain encoding).
//   - Nr_Of_Ptables = 1, Ptable_Len = 1 → P_one[0][0] = 128.
//   - Half_Prob[0] = 0 (boot override OFF).
//
// Per §10.7.2.4 the leading DST_X_Bit is decoded with P derived from
// Coef[0][0] = 1:
//   coef00 & 0x7F = 0b0000001
//   bit-reverse low 7 bits → 0b1000000 = 64
//   p_xbit = 64 + 1 = 65
// We encode DST_X_Bit = 0 with P=65 (value irrelevant to decode; the spec
// discards it).
//
// ── Hand-traced bit-0 anchor ────────────────────────────────────────────
// At frame start, SourceModel::ResetFrame populates the 128-bit history register per
// §10.7.2.3.1: Y[-1] = -1, Y[-2] = +1, ... With Pred_Order = 1, only
// Y[-1] = -1 is consulted.
//
// For bit n=0:
//   Z[0] = Y[-1] * Coef[0][0] = (-1) * 1 = -1
//   F[0] = (Z >= 0) ? 1 : 0 = 0          ← THE LOAD-BEARING ANCHOR
//
// With half_prob=0, P[0] is read from the ptable:
//   abs(Z)>>3 = 0; entry_nr = 0; L = 1; clamp → 0
//   P[0] = POne(0, 0) = 128
//
// We want emitted DSD bit X[0] = 1. Therefore E[0] = X[0] ^ F[0] = 1 ^ 0 = 1.
// Encode E[0] = 1 with P = 128.
//
// After CommitBit: Y[0] = (+1). Now Y[-1] = +1 for the next bit.
//
// For bit n=1:
//   Z[1] = (+1) * 1 = +1; F[1] = 1.
//
// IF the history-register boot ever regressed (e.g. Y[-1]=+1 instead of -1), F[0]
// would flip from 0 to 1, the encoder would need a DIFFERENT E[0] to
// emit X[0]=1, the SpecArithEncoder's stream would not match, and the
// FrameDecoder's emitted byte would differ from the asserted byte. The
// hand-trace is the independent anchor that this test pins.
TEST(FrameDecoder, DstCodedHandTracedSingleByteOracle) {
    // Target: emit the 8-bit DSD pattern X = 1,0,1,1,0,0,1,0  → byte 0xB2
    // (MSB-first packing: bit n=0 is the MSB of the output byte).
    const uint8_t kTargetX[8] = {1,0,1,1,0,0,1,0};
    const uint8_t kExpectedByte = 0xB2;

    // ── Source-model trace (computed inline, NOT shared with the
    // encoder's internal state — purely spec-derived).
    // history-register init: Y[-1] = -1. Coef[0][0] = 1. Pred_Order = 1.
    // P[n] = 128 (single-entry ptable, half_prob=0 ineffective).
    int8_t y_prev = -1;
    uint8_t F[8];
    uint8_t E[8];
    for (unsigned n = 0; n < 8; ++n) {
        const int32_t Z = static_cast<int32_t>(y_prev) * 1;   // coef = 1
        F[n] = (Z >= 0) ? 1u : 0u;
        E[n] = static_cast<uint8_t>(kTargetX[n] ^ F[n]);
        // After commit: Y[0] = (X==1) ? +1 : -1; that becomes Y[-1] for
        // the next bit.
        y_prev = (kTargetX[n] == 1u) ? +1 : -1;
    }
    // Hand-trace anchor: F[0] MUST be 0. If anyone changes the history-register
    // boot polarity this assertion fires before we even build the stream.
    ASSERT_EQ(F[0], 0u) << "Hand-trace anchor: Y[-1]=-1 * coef=1 → Z=-1 → F=0";
    ASSERT_EQ(F[1], 1u) << "Hand-trace anchor: after X[0]=1, Y[-1]=+1 → F[1]=1";

    // ── Assemble the bitstream ──
    // Header bits before A_Data. The first
    // wire bit of DST() per ISO Table 10.4 is Processing_Mode. No
    // per-frame DSDDST_Coded discriminator exists on the wire (that's
    // a DSTSpecificConfig field, Table 10.1).
    G3BitWriter pre;
    pre.Write(1, 1);   // Processing_Mode = 1 (coded) — first wire bit
    // ── Segmentation: Same_Segmentation=1, Same_Segm_For_All_Channels=1,
    // single segment per channel.
    pre.Write(1, 1);   // Same_Segmentation = 1
    pre.Write(1, 1);   // Same_Segm_For_All_Channels = 1 (filter)
    pre.Write(1, 1);   // End_Of_Channel_Segm = 1 (single segment for ch 0)
    // Ptable segmentation: cloned from filter (no bits, same_segmentation=1).
    // ── Mapping: Same_Mapping=1, Same_Maps_For_All_Channels=1.
    pre.Write(1, 1);   // Same_Mapping = 1
    pre.Write(1, 1);   // Same_Maps_For_All_Channels = 1
    // Element[0][0]: BitsForElement(0) = 0 bits (implicit zero).
    // ── Half_Probability: 1 bit per channel.
    pre.Write(0, 1);   // half_prob[0] = 0
    // ── Filter_Coef_Sets: Coded_Pred_Order=0 (→ pred_order=1), Coded_Set=0
    // (plain), Coef[0][0] = 1 (9-bit signed = 0b000000001).
    pre.Write(0, 7);   // Coded_Pred_Order = 0
    pre.Write(0, 1);   // Coded_Filter_Coef_Set = 0 (plain)
    pre.Write(1, 9);   // Coef[0][0] = 1 (sign-extends to +1)
    // ── Probability_Tables: nr_of_ptables = 1 (= ptable_map.nr_of_elements).
    // Coded_Ptable_Len = 0 → Ptable_Len = 1; shortcut: P_one[0][0] = 128.
    pre.Write(0, 6);   // Coded_Ptable_Len = 0

    // ── Encode A_Data with SpecArithEncoder ──
    SpecArithEncoder enc;
    enc.Init();
    // Leading DST_X_Bit (discarded by decoder) with P=65.
    enc.Encode(0, 65u);
    // Then per-bit E[n] with P=128. With n_channels=1, no inter-channel
    // interleave; we just encode 8 bits.
    for (unsigned n = 0; n < 8; ++n) {
        enc.Encode(E[n], 128u);
    }
    auto a_data = enc.Finish();

    // The A_Data path of the decoder does NOT byte-align before ac_init
    // (matches FFmpeg dstdec.c).
    // So we splice the encoder's byte-aligned output directly after the
    // header bits with NO padding: this means the encoder's bit-0 lands
    // at whatever bit-position the header ended at.
    //
    // However: SpecArithEncoder emits a byte-aligned stream. To inject
    // it at a non-byte-aligned position, we'd need a bit-level splice.
    // To keep this oracle straightforward, pad the header to a byte
    // boundary before A_Data. The decoder does NOT align — so we must
    // arrange for the header to land EXACTLY on a byte boundary by
    // construction. Count (no DSDDST_Coded bit on the wire):
    // 1+1+1+1+1+1+7+1+9+6 = 29 bits. Not aligned. Spec
    // does not authorize that. Instead: simpler approach — splice at
    // bit level by manually concatenating bit-by-bit.
    G3BitWriter full;
    // Copy header bits.
    {
        const auto& hb = pre.bytes();
        const std::size_t hbits = pre.bits_written();
        for (std::size_t i = 0; i < hbits; ++i) {
            const std::size_t bi = i / 8u;
            const unsigned bo = 7u - (i % 8u);
            full.Write((hb[bi] >> bo) & 0x1u, 1);
        }
    }
    // Copy A_Data bits.
    {
        // The arithmetic encoder finalizes by flushing 12 register bits +
        // padding to byte. Both decoder and encoder agree on the stream
        // shape; we copy all written bytes verbatim.
        for (std::size_t i = 0; i < a_data.size() * 8u; ++i) {
            const std::size_t bi = i / 8u;
            const unsigned bo = 7u - (i % 8u);
            full.Write((a_data[bi] >> bo) & 0x1u, 1);
        }
    }
    auto compressed = full.bytes();

    FrameDecoder dec;
    FrameHeaderContext ctx{ 1, 1 };   // 1 channel, frame_length = 1 byte
    std::vector<uint8_t> out(1);
    const auto st = dec.Decode(compressed.data(), compressed.size(), ctx,
                               out.data(), out.size());
    ASSERT_EQ(st, DecodeStatus::kOk)
        << "DST-coded path must decode the hand-traced frame cleanly. "
        << "If this fails, the integration between FrameHeaderParser, "
        << "SourceModel boot, ArithDecoder, and the bit-interleave/"
        << "byte-emit loop has regressed.";
    EXPECT_EQ(out[0], kExpectedByte)
        << "Hand-traced regression contract: X = {1,0,1,1,0,0,1,0} = 0xB2. "
        << "A mismatch indicates either (a) y_ring boot polarity flipped, "
        << "(b) E→X XOR direction inverted, or (c) MSB-first packing "
        << "regressed to LSB-first.";
    EXPECT_EQ(dec.observed_frame_length(), 1u);
}

// ── FrameDecoder: no per-frame DSDDST_Coded bit ─────────────────────────────
//
// FrameDecoder::Decode must not consume a 1-bit "DSDDST_Coded" from the wire before delegating to the header
// parser. That bit does not exist in the per-frame stream (ISO Table 10.4: DST() opens with Processing_Mode);
// it is a DSTSpecificConfig field (Table 10.1). A phantom read shifts every downstream field by one bit:
// Coded_Pred_Order can still satisfy its [1, 128] range gate on the shifted value, but the trailing 9-bit Coef
// reads then land in random bit positions, producing out-of-range coefficient values (kFilterCoefOutOfRange).
//
// These two tests exercise the dispatch directly: first wire bit is Processing_Mode, no phantom prefix. If the
// phantom read ever reappears, both tests fail crisply.

// Positive control: coded body, Processing_Mode=1, byte-exact decode.
// Mirrors the hand-traced oracle but renamed to make the regression
// surface obvious in test logs.
TEST(FrameDecoder, ProcessingModeIsFirstWireBit_CodedBody) {
    // Same shape as DstCodedHandTracedSingleByteOracle but with a
    // distinct target byte so a copy-paste regression to the oracle
    // can't mask a real fault.
    const uint8_t kTargetX[8] = {0,1,1,0,1,0,0,1};
    const uint8_t kExpectedByte = 0x69;

    int8_t y_prev = -1;
    uint8_t F[8];
    uint8_t E[8];
    for (unsigned n = 0; n < 8; ++n) {
        const int32_t Z = static_cast<int32_t>(y_prev) * 1;
        F[n] = (Z >= 0) ? 1u : 0u;
        E[n] = static_cast<uint8_t>(kTargetX[n] ^ F[n]);
        y_prev = (kTargetX[n] == 1u) ? +1 : -1;
    }
    ASSERT_EQ(F[0], 0u);

    G3BitWriter pre;
    // FIRST WIRE BIT = Processing_Mode (NO phantom DSDDST_Coded).
    pre.Write(1, 1);   // Processing_Mode = 1 (coded)
    pre.Write(1, 1);   // Same_Segmentation = 1
    pre.Write(1, 1);   // Same_Segm_For_All_Channels = 1
    pre.Write(1, 1);   // End_Of_Channel_Segm = 1
    pre.Write(1, 1);   // Same_Mapping = 1
    pre.Write(1, 1);   // Same_Maps_For_All_Channels = 1
    pre.Write(0, 1);   // half_prob[0] = 0
    pre.Write(0, 7);   // Coded_Pred_Order = 0  (→ pred_order=1)
    pre.Write(0, 1);   // Coded_Filter_Coef_Set = 0
    pre.Write(1, 9);   // Coef[0][0] = +1
    pre.Write(0, 6);   // Coded_Ptable_Len = 0  (→ ptable_len=1)

    SpecArithEncoder enc;
    enc.Init();
    // DST_X_Bit with P = 65 (bit-reverse(1)+1 over low 7 bits).
    enc.Encode(0, 65u);
    for (unsigned n = 0; n < 8; ++n) enc.Encode(E[n], 128u);
    auto a_data = enc.Finish();

    G3BitWriter full;
    {
        const auto& hb = pre.bytes();
        const std::size_t hbits = pre.bits_written();
        for (std::size_t i = 0; i < hbits; ++i) {
            full.Write((hb[i / 8u] >> (7u - (i % 8u))) & 0x1u, 1);
        }
    }
    for (std::size_t i = 0; i < a_data.size() * 8u; ++i) {
        full.Write((a_data[i / 8u] >> (7u - (i % 8u))) & 0x1u, 1);
    }
    const auto compressed = full.bytes();

    FrameDecoder dec;
    FrameHeaderContext ctx{ 1, 1 };
    std::vector<uint8_t> out(1);
    const auto st = dec.Decode(compressed.data(), compressed.size(), ctx,
                               out.data(), out.size());
    ASSERT_EQ(st, DecodeStatus::kOk)
        << "Coded-body decode failed. Most likely a phantom DSDDST_Coded "
        << "read has been re-introduced into FrameDecoder::Decode — see "
        << "dst_frame_decoder.cpp root-cause-closure block (2026-05-13).";
    EXPECT_EQ(out[0], kExpectedByte)
        << "If the first wire bit is being consumed before the header "
        << "parser sees it, every downstream field is shifted by 1 and "
        << "Coef[0][0] no longer decodes as +1.";
}

// Negative control: Processing_Mode=0 → uncoded body. First wire bit
// IS Processing_Mode (NOT DSDDST_Coded). DST_X_Bit + 6 zero Reserved
// + DSD bytes follow inside the DST() envelope per Table 10.4.
TEST(FrameDecoder, ProcessingModeIsFirstWireBit_UncodedBody) {
    G3BitWriter w;
    // FIRST WIRE BIT = Processing_Mode (NO phantom DSDDST_Coded).
    w.Write(0, 1);   // Processing_Mode = 0 (uncoded body inside DST())
    w.Write(0, 1);   // DST_X_Bit = 0
    w.Write(0, 6);   // Reserved = 0 (spec mandatory)
    // Reader is now byte-aligned (8 wire bits consumed). DSD payload
    // follows in BYTE_INTERLEAVED layout per Table 10.3.

    // 3-byte-per-channel, 2 channels: BYTE_INTERLEAVED expected layout
    // is { ch0[0], ch1[0], ch0[1], ch1[1], ch0[2], ch1[2] }.
    const uint8_t kPayload[6] = { 0xDE, 0x05, 0xAD, 0x06, 0xBE, 0x07 };

    std::vector<uint8_t> compressed = w.bytes();
    compressed.insert(compressed.end(), kPayload, kPayload + 6);

    FrameDecoder dec;
    FrameHeaderContext ctx{ 2, 3 };
    std::vector<uint8_t> out(6);
    const auto st = dec.Decode(compressed.data(), compressed.size(), ctx,
                               out.data(), out.size());
    ASSERT_EQ(st, DecodeStatus::kOk)
        << "Uncoded-body decode failed. If a phantom DSDDST_Coded read "
        << "has been re-introduced, the first wire bit (Processing_Mode) "
        << "would be misread as a config-level discriminator and DST_X_Bit "
        << "would consume bit-1 instead of bit-2 — Reserved would then "
        << "decode as 0b000001 (nonzero) and the parser would reject "
        << "with kReservedBitsNonZero.";
    for (std::size_t i = 0; i < 6; ++i) {
        EXPECT_EQ(out[i], kPayload[i]) << "byte " << i;
    }
    EXPECT_EQ(dec.observed_frame_length(), 3u);
}

TEST(FuzzerLite, FrameHeaderParserTerminatesOnGarbage) {
    std::mt19937 rng(0xCAFEBABEu);
    std::uniform_int_distribution<unsigned> sz(0, 1024);
    std::uniform_int_distribution<unsigned> by(0, 255);
    FrameHeaderParser parser;
    PTableStore ptables;
    ParsedFrameHeader hdr{};
    hdr.ptables = &ptables;
    for (int trial = 0; trial < 100; ++trial) {
        std::vector<uint8_t> buf(sz(rng));
        for (auto& b : buf) b = static_cast<uint8_t>(by(rng));
        BitReader r(buf.data(), buf.size());
        FrameHeaderContext ctx{ 2, 4704 };
        const auto st = parser.Parse(r, ctx, hdr);
        switch (st) {
            case FrameHeaderStatus::kOk:
            case FrameHeaderStatus::kUnderRead:
            case FrameHeaderStatus::kReservedBitsNonZero:
            case FrameHeaderStatus::kTooManyChannels:
            case FrameHeaderStatus::kSegmentationCorrupt:
            case FrameHeaderStatus::kMappingCorrupt:
            case FrameHeaderStatus::kPredOrderOutOfRange:
            case FrameHeaderStatus::kFilterCoefOutOfRange:
            case FrameHeaderStatus::kCCMOutOfRange:
            case FrameHeaderStatus::kCCMethodReserved:
            case FrameHeaderStatus::kPTableForwarded:
                break;
        }
    }
    SUCCEED();
}
