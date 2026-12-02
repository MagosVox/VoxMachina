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

// DST decoder golden test: the bit-exactness spine.
//
// Freezes the DST decoder's output so that any change to the prediction FIR
// (e.g. a byte-table kernel in dst_source_model.{h,cpp}) that alters one decoded bit is
// caught. DST is lossless; one divergent bit is a fidelity violation.
//
// Seam: whole DST Audio_Frames are synthesized by a test-side bit writer (raw 9-bit
// coefficients, raw 7-bit P-tables, then A_Data) and decoded through the production
// FrameDecoder::Decode. Nothing in production is hooked or edited.
//
// What is asserted:
//   1. Golden: for every corpus frame, (status, observed frame length, FNV-1a-64 of the whole
//      sentinel-prefilled out[] buffer including guard bytes) equals the frozen digest in
//      dst_golden_digests.h, as is the digest of the synthesized input bytes (so a changed
//      corpus generator cannot pass silently). Run on a fresh decoder per frame, on ONE decoder
//      reused across the scripted order, and on ONE decoder over a seeded shuffled order.
//   2. Lockstep: the production SourceModel + ArithDecoder run bit by bit beside a test-side
//      re-implementation of the scalar formula (its own linear history, its own segment
//      lookup, arithmetic int16 wrap). P, F and X are compared on every bit; the first
//      divergence is named by (frame, channel, bit). The lockstep's packed bytes must equal
//      Decode's out[], so the coverage counters below describe the real path.
//   3. Coverage: the corpus actually reaches filter-segment switches (incl. A->B->A), N%8!=0
//      across a boundary, Z_acc wrap (|Z_acc| > 32767 truncated), INT16_MIN (wrapped and
//      native), the |Z| clamp at L-1, Half_Prob on and off, mono / stereo / 3 / 6 channels,
//      DSD64 and DSD128 frame lengths, and every error status followed by a good frame.
//
// Determinism: every random byte comes from a hand-rolled splitmix64 (no <random>
// distributions, no std::shuffle — their output differs between the host STL and the NDK's
// libc++), so the same digests must hold on an arm64 NDK build. The test prints
// "VOX_DST_GOLDEN_AGGREGATE 0x..." for that on-device comparison.
//
// Regeneration (ONLY while the decode path is the committed scalar one):
//   First confirm the decode path is the committed one:
//     git diff --quiet HEAD -- app/src/main/cpp/audio/dsd/dst ':!app/src/main/cpp/audio/dsd/dst/test'
//   then set VOX_DST_GOLDEN_EMIT=<path> and VOX_DST_GOLDEN_HEAD=<git rev-parse --short HEAD> and run
//     vox_dst_tests --gtest_filter=DstGolden.*
//   The fresh-decoder test writes a complete dst_golden_digests.h to <path>; copy it over
//   test/dst_golden_digests.h. The emitted header records VOX_DST_GOLDEN_HEAD ("(unrecorded)"
//   if unset: never check in an unrecorded cut).
//   REGENERATION IS FORBIDDEN once the DST decode path has been edited:
//   the golden is the scalar decoder's output, and re-cutting it from a modified decoder
//   would bless the very divergence it exists to catch. A corpus change after that point
//   requires a fresh cut from the last commit before the decode-path edit, never from the working tree.

#if defined(_WIN32) && !defined(_CRT_SECURE_NO_WARNINGS)
#define _CRT_SECURE_NO_WARNINGS 1  // host build only: std::getenv / std::fopen are standard C++
#endif

#include <gtest/gtest.h>

#include <cstdint>
#include <cstdio>
#include <cstdlib>
#include <memory>
#include <string>
#include <vector>

#include "../dst_arith_decoder.h"
#include "../dst_bitstream.h"
#include "../dst_frame_decoder.h"
#include "../dst_frame_header.h"
#include "../dst_ptable.h"
#include "../dst_source_model.h"
#include "dst_golden_digests.h"

using namespace voxmachina::dsd::dst;
namespace golden = voxmachina::dsd::dst::golden;

namespace {

// ── Deterministic primitives ────────────────────────────────────────────────

class SplitMix64 {
public:
    explicit SplitMix64(uint64_t seed) : s_(seed) {}
    uint64_t Next() {
        uint64_t z = (s_ += 0x9E3779B97F4A7C15ull);
        z = (z ^ (z >> 30)) * 0xBF58476D1CE4E5B9ull;
        z = (z ^ (z >> 27)) * 0x94D049BB133111EBull;
        return z ^ (z >> 31);
    }
    // Uniform in [0, n) by multiply-shift; identical on every platform.
    uint32_t Below(uint32_t n) {
        return static_cast<uint32_t>(((Next() >> 32) * static_cast<uint64_t>(n)) >> 32);
    }
    uint8_t Byte() { return static_cast<uint8_t>(Next() >> 56); }

private:
    uint64_t s_;
};

constexpr uint64_t kFnvOffset = 0xCBF29CE484222325ull;
constexpr uint64_t kFnvPrime  = 0x00000100000001B3ull;

uint64_t Fnv1a(const uint8_t* p, std::size_t n, uint64_t h = kFnvOffset) {
    for (std::size_t i = 0; i < n; ++i) {
        h ^= static_cast<uint64_t>(p[i]);
        h *= kFnvPrime;
    }
    return h;
}

uint64_t FnvU64(uint64_t v, uint64_t h) {
    uint8_t b[8];
    for (unsigned i = 0; i < 8u; ++i) b[i] = static_cast<uint8_t>(v >> (8u * i));
    return Fnv1a(b, 8, h);
}

class BitWriter {
public:
    void Write(uint32_t value, unsigned n) {
        for (unsigned i = 0; i < n; ++i) {
            const uint32_t bit = (value >> (n - 1u - i)) & 0x1u;
            const std::size_t byte_idx = bits_ / 8u;
            if (byte_idx >= buf_.size()) buf_.push_back(0);
            buf_[byte_idx] = static_cast<uint8_t>(buf_[byte_idx] | (bit << (7u - (bits_ % 8u))));
            ++bits_;
        }
    }
    void AlignToByte() { while ((bits_ & 0x7u) != 0u) Write(0, 1); }
    std::size_t bits() const { return bits_; }
    std::vector<uint8_t>& bytes() { return buf_; }

private:
    std::vector<uint8_t> buf_;
    std::size_t bits_ = 0;
};

// Mirror of the parser's field widths (dst_frame_header.cpp BitsForRange / BitsForElement).
unsigned BitLength(uint32_t v) {
    unsigned n = 0;
    while (v > 0u) { ++n; v >>= 1; }
    return n;
}
unsigned BitsForRange(uint32_t range) { return range <= 1u ? 1u : BitLength(range); }

// ── Corpus description ──────────────────────────────────────────────────────

enum class Kind : uint8_t {
    kCoded,                 // valid DST-coded frame
    kCodedBadPcMethod,      // full header, then PC_Method == 3 in the first P-table
    kCodedHeaderTruncated,  // valid header cut mid-coefficients
    kCodedArithLeadingOne,  // A_Data leading bit == 1
    kUncoded,               // Processing_Mode == 0, full DSD payload
    kUncodedTruncated,      // Processing_Mode == 0, payload short
    kUncodedReservedNonZero,
};

enum class AData : uint8_t {
    kZero,    // E == 0 on every bit, so X == F (predictor-follow)
    kRandom,  // splitmix bytes
    kSparse,  // zeros with one random byte every `sparse_every` bytes
};

struct Filter {
    unsigned N;
    std::vector<int16_t> coef;  // size N, each in [-256, 255]
};

// One role's segmentation: per-channel explicit segment lengths (all but the last, in bytes).
struct RoleSeg {
    bool same_all = true;
    uint32_t resolution = 1;
    std::vector<std::vector<uint32_t>> lens;  // [ch] (only [0] when same_all)
};

// One role's mapping: element per (channel, segment).
struct RoleMap {
    bool same_all = true;
    std::vector<std::vector<uint8_t>> elems;  // [ch][seg] (only [0] when same_all)
};

struct FrameSpec {
    std::string name;
    Kind kind = Kind::kCoded;
    unsigned n_ch = 2;
    uint32_t frame_length = 4704;
    bool same_segmentation = true;
    bool same_mapping = true;
    RoleSeg filter_seg;
    RoleSeg ptable_seg;  // used when !same_segmentation
    RoleMap filter_map;
    RoleMap ptable_map;  // used when !same_mapping
    std::vector<uint8_t> half_prob;
    std::vector<Filter> filters;
    std::vector<std::vector<uint8_t>> ptables;  // P_one values in [1, 128]
    AData adata = AData::kRandom;
    std::size_t adata_bytes = 0;
    unsigned sparse_every = 97;
    uint64_t seed = 1;
};

struct Frame {
    std::string name;
    Kind kind;
    FrameHeaderContext ctx;
    std::vector<uint8_t> bytes;
};

void WriteSeg(BitWriter& w, const RoleSeg& rs, unsigned n_ch, uint32_t fl, unsigned min_len) {
    w.Write(rs.same_all ? 1u : 0u, 1);
    bool res_written = false;
    const unsigned chans = rs.same_all ? 1u : n_ch;
    for (unsigned ch = 0; ch < chans; ++ch) {
        uint32_t start = 0;
        for (uint32_t len : rs.lens[ch]) {
            w.Write(0, 1);  // End_Of_Channel_Segm = 0
            if (!res_written) {
                w.Write(rs.resolution, 13);
                res_written = true;
            }
            const uint32_t remaining = fl - start;
            const uint32_t range_raw = (remaining - min_len) / rs.resolution;
            const uint32_t range = range_raw == 0u ? 1u : range_raw;
            const uint32_t scaled = len / rs.resolution;
            if (len % rs.resolution != 0u || scaled == 0u || len < min_len ||
                len > remaining - min_len || BitLength(scaled) > BitsForRange(range)) {
                std::fprintf(stderr, "corpus segment spec invalid (len %u)\n", len);
                std::abort();
            }
            w.Write(scaled, BitsForRange(range));
            start += len;
        }
        w.Write(1, 1);  // End_Of_Channel_Segm = 1
    }
}

unsigned WriteMap(BitWriter& w, const RoleMap& rm, unsigned n_ch) {
    w.Write(rm.same_all ? 1u : 0u, 1);
    unsigned nr = 0;
    const unsigned chans = rm.same_all ? 1u : n_ch;
    for (unsigned ch = 0; ch < chans; ++ch) {
        for (uint8_t e : rm.elems[ch]) {
            if (e > nr) { std::fprintf(stderr, "corpus map spec invalid\n"); std::abort(); }
            const unsigned bits = BitLength(nr);
            if (bits > 0u) w.Write(e, bits);
            if (e == nr) ++nr;
        }
    }
    return nr;
}

Frame BuildFrame(const FrameSpec& s) {
    Frame f;
    f.name = s.name;
    f.kind = s.kind;
    f.ctx = FrameHeaderContext{s.n_ch, s.frame_length};
    SplitMix64 rng(s.seed);
    BitWriter w;

    if (s.kind == Kind::kUncoded || s.kind == Kind::kUncodedTruncated ||
        s.kind == Kind::kUncodedReservedNonZero) {
        w.Write(0, 1);                         // Processing_Mode = 0
        w.Write(rng.Below(2), 1);              // DST_X_Bit
        w.Write(s.kind == Kind::kUncodedReservedNonZero ? 0x05u : 0u, 6);  // Reserved
        std::size_t n = static_cast<std::size_t>(s.frame_length) * s.n_ch;
        if (s.kind == Kind::kUncodedTruncated) n -= 3u * s.n_ch + 1u;
        for (std::size_t i = 0; i < n; ++i) w.Write(rng.Byte(), 8);
        f.bytes = std::move(w.bytes());
        return f;
    }

    w.Write(1, 1);  // Processing_Mode = 1
    w.Write(s.same_segmentation ? 1u : 0u, 1);
    WriteSeg(w, s.filter_seg, s.n_ch, s.frame_length, 128u);
    if (!s.same_segmentation) WriteSeg(w, s.ptable_seg, s.n_ch, s.frame_length, 4u);
    w.Write(s.same_mapping ? 1u : 0u, 1);
    const unsigned nf = WriteMap(w, s.filter_map, s.n_ch);
    const unsigned np = s.same_mapping ? nf : WriteMap(w, s.ptable_map, s.n_ch);
    if (nf != s.filters.size() || np != s.ptables.size()) {
        std::fprintf(stderr, "corpus %s: map counts disagree with filters/ptables\n", s.name.c_str());
        std::abort();
    }
    for (unsigned ch = 0; ch < s.n_ch; ++ch) w.Write(s.half_prob[ch], 1);
    for (const Filter& fl : s.filters) {
        w.Write(fl.N - 1u, 7);
        w.Write(0, 1);  // Coded_Filter_Coef_Set = 0 (plain)
        for (unsigned k = 0; k < fl.N; ++k) {
            w.Write(static_cast<uint32_t>(fl.coef[k]) & 0x1FFu, 9);
        }
    }
    const std::size_t coef_end_bits = w.bits();
    for (std::size_t p = 0; p < s.ptables.size(); ++p) {
        const auto& t = s.ptables[p];
        w.Write(static_cast<uint32_t>(t.size() - 1u), 6);
        if (t.size() == 1u) continue;
        if (s.kind == Kind::kCodedBadPcMethod && p == 0u) {
            w.Write(1, 1);  // Coded_Ptable = 1
            w.Write(3, 2);  // PC_Method = 11 (reserved) -> kPTableForwarded
            break;
        }
        w.Write(0, 1);      // Coded_Ptable = 0 (plain)
        for (uint8_t v : t) w.Write(static_cast<uint32_t>(v) - 1u, 7);
    }
    if (s.kind == Kind::kCodedBadPcMethod) {
        for (unsigned i = 0; i < 64u; ++i) w.Write(rng.Byte(), 8);
        f.bytes = std::move(w.bytes());
        return f;
    }
    // A_Data.
    w.Write(s.kind == Kind::kCodedArithLeadingOne ? 1u : 0u, 1);
    for (std::size_t i = 0; i < s.adata_bytes; ++i) {
        uint8_t b = 0;
        if (s.adata == AData::kRandom) b = rng.Byte();
        else if (s.adata == AData::kSparse) b = (i % s.sparse_every == s.sparse_every - 1u) ? rng.Byte() : 0u;
        w.Write(b, 8);
    }
    w.AlignToByte();
    f.bytes = std::move(w.bytes());
    if (s.kind == Kind::kCodedHeaderTruncated) {
        f.bytes.resize(coef_end_bits / 16u);  // cut inside the coefficient sets
    }
    return f;
}

// ── Corpus construction helpers ─────────────────────────────────────────────

Filter RandFilter(SplitMix64& r, unsigned N) {
    Filter f{N, {}};
    for (unsigned k = 0; k < N; ++k) f.coef.push_back(static_cast<int16_t>(static_cast<int32_t>(r.Below(512)) - 256));
    return f;
}
Filter ExtremeFilter(SplitMix64& r, unsigned N) {
    Filter f{N, {}};
    for (unsigned k = 0; k < N; ++k) f.coef.push_back(r.Below(2) ? int16_t{255} : int16_t{-256});
    return f;
}
Filter ConstFilter(unsigned N, int16_t c) { return Filter{N, std::vector<int16_t>(N, c)}; }

std::vector<uint8_t> RandPtable(SplitMix64& r, unsigned L) {
    std::vector<uint8_t> t;
    for (unsigned i = 0; i < L; ++i) t.push_back(static_cast<uint8_t>(1u + r.Below(128)));
    return t;
}

RoleSeg OneSeg() { RoleSeg s; s.same_all = true; s.lens = {{}}; return s; }
RoleMap MapAll(std::vector<uint8_t> e) { RoleMap m; m.same_all = true; m.elems = {std::move(e)}; return m; }

// A plain single-segment frame: `per_ch_filter` true gives every channel its own filter.
FrameSpec Simple(const std::string& name, unsigned n_ch, uint32_t fl, unsigned N,
                 std::vector<uint8_t> hp, uint64_t seed, bool per_ch_filter = false) {
    SplitMix64 r(seed ^ 0xA11CEull);
    FrameSpec s;
    s.name = name;
    s.n_ch = n_ch;
    s.frame_length = fl;
    s.filter_seg = OneSeg();
    if (per_ch_filter) {
        s.filter_map.same_all = false;
        for (unsigned ch = 0; ch < n_ch; ++ch) {
            s.filter_map.elems.push_back({static_cast<uint8_t>(ch)});
            s.filters.push_back(RandFilter(r, N));
            s.ptables.push_back(RandPtable(r, 1u + r.Below(64)));
        }
    } else {
        s.filter_map = MapAll({0});
        s.filters.push_back(RandFilter(r, N));
        s.ptables.push_back(RandPtable(r, 1u + r.Below(64)));
    }
    s.half_prob = std::move(hp);
    s.adata = AData::kRandom;
    s.adata_bytes = static_cast<std::size_t>(fl) * n_ch / 2u;
    s.seed = seed;
    return s;
}

std::vector<FrameSpec> CorpusSpecs() {
    std::vector<FrameSpec> c;
    SplitMix64 r(0x5EED0A11u);

    // Filter lengths N in {1,7,8,9,20,127,128}; mono + stereo; Half_Prob on and off.
    c.push_back(Simple("n1_mono_dsd64", 1, 4704, 1, {0}, 101));
    c.push_back(Simple("n7_stereo_hp", 2, 4704, 7, {1, 1}, 102));
    c.push_back(Simple("n8_stereo_hp_ch0", 2, 4704, 8, {1, 0}, 103));
    c.push_back(Simple("n9_stereo", 2, 4704, 9, {0, 0}, 104, true));
    c.push_back(Simple("n20_stereo_perch", 2, 4704, 20, {0, 1}, 105, true));
    c.push_back(Simple("n127_stereo_hp", 2, 4704, 127, {1, 1}, 106));
    c.push_back(Simple("n128_stereo_dsd128", 2, 9408, 128, {0, 0}, 107));

    // One decoder, same filter number 0, changed coefficients, descending N.
    const unsigned desc[] = {128, 20, 9, 7, 1};
    for (unsigned i = 0; i < 5u; ++i) {
        c.push_back(Simple("desc_n" + std::to_string(desc[i]), 2, 4704, desc[i],
                           {static_cast<uint8_t>(i & 1u), 1}, 200 + i));
    }

    // Multi-segment A->B->A, filter and ptable segmentation distinct, per-channel boundaries.
    {
        FrameSpec s;
        s.name = "multiseg_aba_stereo";
        s.n_ch = 2;
        s.frame_length = 4704;
        s.same_segmentation = false;
        s.same_mapping = false;
        s.filter_seg.same_all = false;
        s.filter_seg.resolution = 8;
        s.filter_seg.lens = {{1200, 1504}, {800, 2000, 512}};
        s.filter_map.same_all = false;
        s.filter_map.elems = {{0, 1, 0}, {1, 0, 1, 2}};  // A B A | B A B C
        s.filters = {RandFilter(r, 20), RandFilter(r, 9), RandFilter(r, 128)};
        s.ptable_seg.same_all = false;
        s.ptable_seg.resolution = 4;
        s.ptable_seg.lens = {{400, 1000, 36, 2000}, {2352}};
        s.ptable_map.same_all = false;
        s.ptable_map.elems = {{0, 1, 2, 1, 0}, {2, 3}};
        s.ptables = {RandPtable(r, 64), RandPtable(r, 7), RandPtable(r, 1), RandPtable(r, 33)};
        s.half_prob = {0, 1};
        s.adata = AData::kRandom;
        s.adata_bytes = 4704;
        s.seed = 301;
        c.push_back(s);
    }

    // Three channels sharing filters on different boundaries (shared segmentation + mapping).
    {
        FrameSpec s;
        s.name = "three_ch_shared";
        s.n_ch = 3;
        s.frame_length = 4704;
        s.same_segmentation = true;
        s.same_mapping = true;
        s.filter_seg.same_all = false;
        s.filter_seg.resolution = 4;
        s.filter_seg.lens = {{1000}, {700, 1700}, {3000}};
        s.filter_map.same_all = false;
        s.filter_map.elems = {{0, 1}, {1, 0, 2}, {2, 0}};
        s.filters = {RandFilter(r, 13), RandFilter(r, 128), RandFilter(r, 7)};
        s.ptables = {RandPtable(r, 40), RandPtable(r, 64), RandPtable(r, 3)};
        s.half_prob = {0, 0, 1};
        s.adata = AData::kRandom;
        s.adata_bytes = 7056;
        s.seed = 302;
        c.push_back(s);
    }

    // 5.1: six channels, one segmentation for all, per-channel mapping of two segments.
    {
        FrameSpec s;
        s.name = "six_ch_two_seg";
        s.n_ch = 6;
        s.frame_length = 4704;
        s.filter_seg.same_all = true;
        s.filter_seg.resolution = 16;
        s.filter_seg.lens = {{2048}};
        s.filter_map.same_all = false;
        s.filter_map.elems = {{0, 1}, {1, 0}, {2, 2}, {0, 3}, {3, 1}, {2, 0}};
        s.filters = {RandFilter(r, 5), RandFilter(r, 16), RandFilter(r, 31), RandFilter(r, 64)};
        s.ptables = {RandPtable(r, 9), RandPtable(r, 64), RandPtable(r, 2), RandPtable(r, 17)};
        s.half_prob = {1, 0, 1, 0, 1, 0};
        s.adata = AData::kRandom;
        s.adata_bytes = 14112;
        s.seed = 303;
        c.push_back(s);
    }

    // Range extremes. With A_Data all zero, E == 0 on every bit, so X == F:
    //   ch0: [N=1, H=+255] holds every bit at 0 (Y = -1); the switch to [N=128, H=-256] then
    //        gives Z_acc = +32768, which wraps to INT16_MIN (F = 0) and holds there; a third
    //        segment of +/-extreme taps follows.
    //   ch1: [N=1, H=0] holds every bit at 1 (Y = +1); the switch to the same -256 filter gives
    //        a native Z_acc = -32768 (INT16_MIN without wrap).
    //   low_p: P-table entries in [1, 3] (the boot tables and the -256 table's clamp entry are 1),
    //   so with random A_Data E == 1 is rare (about 1 bit in 256): the N=1 segments hold a sticky
    //   sign, the switch usually lands on INT16_MIN, and there the arithmetic decision genuinely
    //   depends on P (counted as int16_min_p_sensitive / z_wrap_p_sensitive).
    auto low_p_table = [](SplitMix64& g, unsigned L) {
        std::vector<uint8_t> t;
        for (unsigned i = 0; i < L; ++i) t.push_back(static_cast<uint8_t>(1u + g.Below(3)));
        return t;
    };
    auto extremes = [&](const std::string& name, AData ad, uint64_t seed, bool low_p) {
        FrameSpec s;
        s.name = name;
        s.n_ch = 2;
        s.frame_length = 4704;
        s.same_segmentation = true;
        s.same_mapping = false;
        s.filter_seg.same_all = false;
        s.filter_seg.resolution = 8;
        s.filter_seg.lens = {{1024, 1536}, {512}};
        s.filter_map.same_all = false;
        s.filter_map.elems = {{0, 1, 2}, {3, 1}};
        SplitMix64 rr(seed);
        s.filters = {ConstFilter(1, 255), ConstFilter(128, -256), ExtremeFilter(rr, 128), ConstFilter(1, 0)};
        s.ptable_map.same_all = false;
        s.ptable_map.elems = {{0, 1, 0}, {1, 2}};
        s.ptables = {RandPtable(rr, 64), RandPtable(rr, 64), RandPtable(rr, 5)};
        if (low_p) {
            s.ptables = {std::vector<uint8_t>(64, 1), low_p_table(rr, 64), std::vector<uint8_t>(5, 1)};
            s.ptables[1].back() = 1;
        }
        s.half_prob = {0, 0};
        s.adata = ad;
        s.adata_bytes = (ad == AData::kZero) ? 0u : 4704u;
        s.seed = seed;
        return s;
    };
    c.push_back(extremes("extremes_zero_adata", AData::kZero, 401, false));
    c.push_back(extremes("extremes_sparse_adata", AData::kSparse, 402, false));
    for (unsigned v = 0; v < 4u; ++v) {
        c.push_back(extremes("extremes_low_p_random_adata_" + std::to_string(v), AData::kRandom, 404 + v, true));
    }
    {
        FrameSpec s = Simple("extremes_random_taps_hp", 2, 4704, 128, {1, 0}, 403);
        SplitMix64 rr(403);
        s.filters[0] = ExtremeFilter(rr, 128);
        c.push_back(s);
    }

    // Each error status followed by a good frame on the same decoder.
    {
        // Same filter number 0 with different coefficients, parsed in full, then rejected in
        // the P-tables: header_ is overwritten and ResetFrame is skipped.
        FrameSpec s = Simple("err_header_late_ptable", 2, 4704, 50, {1, 1}, 501);
        s.kind = Kind::kCodedBadPcMethod;
        s.ptables[0] = RandPtable(r, 12);
        c.push_back(s);
        c.push_back(Simple("good_after_late_reject", 2, 4704, 33, {0, 0}, 502));
    }
    {
        FrameSpec s = Simple("err_reserved_nonzero", 2, 4704, 1, {0, 0}, 503);
        s.kind = Kind::kUncodedReservedNonZero;
        c.push_back(s);
        c.push_back(Simple("good_after_reserved", 2, 4704, 64, {1, 0}, 504));
    }
    {
        FrameSpec s = Simple("uncoded_stereo_dsd64", 2, 4704, 1, {0, 0}, 505);
        s.kind = Kind::kUncoded;
        c.push_back(s);
        c.push_back(Simple("good_after_uncoded", 2, 4704, 128, {0, 1}, 506));
    }
    {
        FrameSpec s = Simple("err_length_mismatch", 2, 4704, 1, {0, 0}, 507);
        s.kind = Kind::kUncodedTruncated;
        c.push_back(s);
        c.push_back(Simple("good_after_mismatch", 2, 4704, 15, {1, 1}, 508, true));
    }
    {
        FrameSpec s = Simple("err_arith_leading_one", 2, 4704, 24, {0, 0}, 509);
        s.kind = Kind::kCodedArithLeadingOne;
        c.push_back(s);
        c.push_back(Simple("good_after_arith_reject", 2, 4704, 24, {0, 0}, 510));
    }
    {
        FrameSpec s = Simple("err_header_truncated", 2, 4704, 100, {0, 0}, 511);
        s.kind = Kind::kCodedHeaderTruncated;
        c.push_back(s);
        c.push_back(Simple("good_after_truncated", 2, 4704, 100, {0, 0}, 512));
    }
    {
        FrameSpec s = Simple("uncoded_mono_dsd128", 1, 9408, 1, {0}, 513);
        s.kind = Kind::kUncoded;
        c.push_back(s);
        c.push_back(Simple("n64_mono_dsd128_hp", 1, 9408, 64, {1}, 514));
    }
    return c;
}

const std::vector<Frame>& Corpus() {
    static const std::vector<Frame> corpus = [] {
        std::vector<Frame> v;
        for (const FrameSpec& s : CorpusSpecs()) v.push_back(BuildFrame(s));
        return v;
    }();
    return corpus;
}

// ── Golden digest of one decode ─────────────────────────────────────────────

constexpr uint8_t kSentinel = 0xA5u;
constexpr std::size_t kGuardBytes = 16;

struct Digest {
    uint8_t status;
    uint32_t observed_length;
    uint64_t output_digest;
};

Digest DecodeDigest(FrameDecoder& dec, const Frame& f, std::vector<uint8_t>* out_copy = nullptr) {
    const std::size_t need = static_cast<std::size_t>(f.ctx.frame_length) * f.ctx.n_channels;
    std::vector<uint8_t> out(need + kGuardBytes, kSentinel);
    const DecodeStatus st = dec.Decode(f.bytes.data(), f.bytes.size(), f.ctx, out.data(), need);
    if (out_copy != nullptr) *out_copy = out;
    return Digest{static_cast<uint8_t>(st), static_cast<uint32_t>(dec.observed_frame_length()),
                  Fnv1a(out.data(), out.size())};
}

uint64_t InputDigest(const Frame& f) {
    uint64_t h = FnvU64(f.ctx.n_channels, kFnvOffset);
    h = FnvU64(f.ctx.frame_length, h);
    return Fnv1a(f.bytes.data(), f.bytes.size(), h);
}

uint64_t Aggregate(const std::vector<Digest>& d) {
    uint64_t h = kFnvOffset;
    for (const Digest& x : d) {
        h = FnvU64(x.status, h);
        h = FnvU64(x.observed_length, h);
        h = FnvU64(x.output_digest, h);
    }
    return h;
}

void ExpectGolden(const Frame& f, std::size_t i, const Digest& d, const char* run) {
    ASSERT_LT(i, golden::kDstGoldenCount);
    const golden::DstGoldenEntry& g = golden::kDstGolden[i];
    EXPECT_EQ(f.name, std::string(g.name)) << run << " frame " << i;
    EXPECT_EQ(InputDigest(f), g.input_digest) << run << " " << f.name << ": corpus input changed";
    EXPECT_EQ(d.status, g.status) << run << " " << f.name << ": status";
    EXPECT_EQ(d.observed_length, g.observed_length) << run << " " << f.name << ": observed frame length";
    EXPECT_EQ(d.output_digest, g.output_digest) << run << " " << f.name << ": out[] digest";
}

void EmitGolden(const char* path, const std::vector<Frame>& corpus, const std::vector<Digest>& d) {
    FILE* fp = std::fopen(path, "wb");
    ASSERT_NE(fp, nullptr) << "cannot open " << path;
    const char* head = std::getenv("VOX_DST_GOLDEN_HEAD");
    std::fprintf(fp,
        "// FROZEN golden digests of the scalar DST decoder.\n"
        "// Emitted by dst_golden_tests.cpp (VOX_DST_GOLDEN_EMIT). Cut from HEAD %s (VOX_DST_GOLDEN_HEAD),\n"
        "// after `git diff --quiet HEAD` over app/src/main/cpp/audio/dsd/dst/ (excluding test/) held.\n"
        "//\n"
        "// Regenerate ONLY before any edit of the DST decode path begins: VOX_DST_GOLDEN_EMIT=<path> VOX_DST_GOLDEN_HEAD=<HEAD>\n"
        "// vox_dst_tests --gtest_filter=DstGolden.*, then copy <path> here. REGENERATION IS FORBIDDEN once such an\n"
        "// edit has begun; see dst_golden_tests.cpp.\n"
        "//\n"
        "// Per frame: status = DecodeStatus, observed_length = FrameDecoder::observed_frame_length(),\n"
        "// input_digest = FNV-1a-64 of (n_channels, frame_length, frame bytes), output_digest = FNV-1a-64\n"
        "// of the whole out[] buffer (prefilled 0xA5, plus 16 guard bytes).\n"
        "#pragma once\n\n#include <cstddef>\n#include <cstdint>\n\n"
        "namespace voxmachina::dsd::dst::golden {\n\n"
        "struct DstGoldenEntry {\n    const char* name;\n    uint8_t     status;\n"
        "    uint32_t    observed_length;\n    uint64_t    input_digest;\n    uint64_t    output_digest;\n};\n\n"
        "inline constexpr bool kDstGoldenFrozen = true;\n\n"
        "inline constexpr DstGoldenEntry kDstGolden[] = {\n",
        head != nullptr ? head : "(unrecorded)");
    for (std::size_t i = 0; i < corpus.size(); ++i) {
        std::fprintf(fp, "    {\"%s\", %uu, %uu, 0x%016llXull, 0x%016llXull},\n", corpus[i].name.c_str(),
                     static_cast<unsigned>(d[i].status), static_cast<unsigned>(d[i].observed_length),
                     static_cast<unsigned long long>(InputDigest(corpus[i])),
                     static_cast<unsigned long long>(d[i].output_digest));
    }
    std::fprintf(fp,
        "};\n\ninline constexpr std::size_t kDstGoldenCount = sizeof(kDstGolden) / sizeof(kDstGolden[0]);\n"
        "inline constexpr uint64_t kDstGoldenAggregate = 0x%016llXull;\n\n"
        "}  // namespace voxmachina::dsd::dst::golden\n",
        static_cast<unsigned long long>(Aggregate(d)));
    std::fclose(fp);
}

// ── Test-side reference of the scalar source model ──────────────────────

struct Coverage {
    uint64_t coded_frames = 0;
    uint64_t bits = 0;
    uint64_t filter_switches = 0;
    uint64_t aba_returns = 0;             // a channel returns to a filter after another ran
    uint64_t switches_n_mod8 = 0;         // switch where the incoming or outgoing N % 8 != 0
    uint64_t bits_n_mod8 = 0;
    uint64_t ptable_switches = 0;
    uint64_t z_wrap = 0;                  // Z_acc outside int16 (|Z_acc| > 32767 truncated)
    uint64_t int16_min = 0;               // truncated predictor == INT16_MIN
    uint64_t int16_min_native = 0;        // Z_acc == -32768 (no wrap)
    uint64_t int16_min_p_sensitive = 0;   // INT16_MIN where the arith decision depends on P
                                          // (P = 1 and P = 128 would decode different E)
    uint64_t z_wrap_p_sensitive = 0;      // the same, on a wrapped Z_acc
    uint64_t clamp_l_minus_1 = 0;         // |Z| >> 3 clamped to L-1 (L > 1)
    uint64_t half_prob_bits = 0;
    uint64_t half_prob_off_boot_bits = 0; // boot window bits with Half_Prob off
    uint64_t shared_filter_frames = 0;    // >= 3 channels with a filter shared across channels
};

class RefModel {
public:
    // Negative control only: saturate instead of wrapping (the NEON vqmovn hazard).
    bool saturate = false;

    void Reset(const ParsedFrameHeader& h, const FrameHeaderContext& ctx) {
        h_ = &h;
        const uint32_t bits = ctx.frame_length * 8u;
        for (unsigned ch = 0; ch < ctx.n_channels; ++ch) {
            unsigned max_n = 1;
            for (unsigned s = 0; s < h.filter_seg.nr_of_segments[ch]; ++s) {
                const unsigned n = h.filters.pred_order[h.filter_map.element[ch][s]];
                if (n > max_n) max_n = n;
            }
            base_[ch] = max_n;
            hist_[ch].assign(max_n + bits, 0);
            for (unsigned i = 0; i < max_n; ++i) hist_[ch][max_n - 1u - i] = (i % 2u == 0u) ? -1 : 1;
            last_filter_[ch] = -1;
            last_ptable_[ch] = -1;
            used_[ch] = 0;
        }
    }

    static unsigned Seg(const SegmentationResult& seg, unsigned ch, uint32_t n) {
        const uint32_t byte = n / 8u;
        unsigned s = 0;
        while (s + 1u < seg.nr_of_segments[ch] && seg.start[ch][s + 1u] <= byte) ++s;
        return s;
    }

    // The scalar formula, restated: P, F for bit n of channel ch.
    uint32_t Compute(unsigned ch, uint32_t n, uint8_t* F, Coverage& cov, int32_t* z_out) {
        const unsigned fnr = h_->filter_map.element[ch][Seg(h_->filter_seg, ch, n)];
        const unsigned N = h_->filters.pred_order[fnr];
        const int16_t* H = h_->filters.coef[fnr];
        const int8_t* y = hist_[ch].data() + base_[ch] + n;  // y[-1] is the newest
        int32_t z_acc = 0;
        for (unsigned i = 0; i < N; ++i) z_acc += static_cast<int32_t>(y[-1 - static_cast<int>(i)]) * H[i];
        int32_t z = ((z_acc + 32768) & 0xFFFF) - 32768;  // arithmetic int16 wrap
        if (saturate) z = z_acc > 32767 ? 32767 : (z_acc < -32768 ? -32768 : z_acc);
        *F = z >= 0 ? 1u : 0u;
        *z_out = z;

        ++cov.bits;
        if (N % 8u != 0u) ++cov.bits_n_mod8;
        last_wrapped_ = (z != z_acc);
        if (last_wrapped_) ++cov.z_wrap;
        if (z == -32768) {
            ++cov.int16_min;
        }
        if (z_acc == -32768) ++cov.int16_min_native;
        if (last_filter_[ch] >= 0 && static_cast<unsigned>(last_filter_[ch]) != fnr) {
            ++cov.filter_switches;
            if ((N % 8u) != 0u || (h_->filters.pred_order[last_filter_[ch]] % 8u) != 0u) ++cov.switches_n_mod8;
            if ((used_[ch] >> fnr) & 1u) ++cov.aba_returns;
        }
        used_[ch] |= 1u << fnr;
        last_filter_[ch] = static_cast<int>(fnr);

        const unsigned pnr = h_->ptable_map.element[ch][Seg(h_->ptable_seg, ch, n)];
        if (last_ptable_[ch] >= 0 && static_cast<unsigned>(last_ptable_[ch]) != pnr) ++cov.ptable_switches;
        last_ptable_[ch] = static_cast<int>(pnr);

        if (n < N) {
            if (h_->half_prob[ch] == 1u) {
                ++cov.half_prob_bits;
                return 128u;
            }
            ++cov.half_prob_off_boot_bits;
        }
        const unsigned L = h_->ptables->Len(pnr);
        const uint32_t mag = static_cast<uint32_t>(z < 0 ? -z : z);
        uint32_t entry = mag >> 3;
        if (entry > L - 1u) {
            entry = L - 1u;
            if (L > 1u) ++cov.clamp_l_minus_1;
        }
        return static_cast<uint32_t>(h_->ptables->POne(pnr, entry));
    }

    bool last_wrapped() const { return last_wrapped_; }

    void Commit(unsigned ch, uint32_t n, uint8_t X) {
        hist_[ch][base_[ch] + n] = X ? 1 : -1;
    }

private:
    const ParsedFrameHeader* h_ = nullptr;
    bool last_wrapped_ = false;
    unsigned base_[kMaxChannels] = {};
    std::vector<int8_t> hist_[kMaxChannels];
    int last_filter_[kMaxChannels] = {};
    int last_ptable_[kMaxChannels] = {};
    uint32_t used_[kMaxChannels] = {};
};

struct Divergence {
    bool found = false;
    std::string where;
};

// Mirror of FrameDecoder::DecodeCodedBody with production SourceModel/ArithDecoder in lockstep
// with RefModel. The SourceModel is shared across frames, as inside one FrameDecoder.
void LockstepFrame(const Frame& f, SourceModel& sm, ParsedFrameHeader& hdr, PTableStore& pts,
                   Coverage& cov, std::vector<uint8_t>& out, Divergence& div, bool saturating_ref = false) {
    BitReader reader(f.bytes.data(), f.bytes.size());
    hdr.dst_coded = true;
    hdr.ptables = &pts;
    FrameHeaderParser parser;
    ASSERT_EQ(parser.Parse(reader, f.ctx, hdr), FrameHeaderStatus::kOk) << f.name;
    ASSERT_TRUE(hdr.processing_mode) << f.name;
    ArithDecoder arith;
    arith.Init(&reader);
    ASSERT_FALSE(arith.reserved_nonzero()) << f.name;

    sm.ResetFrame(hdr, f.ctx);
    auto ref = std::make_unique<RefModel>();
    ref->Reset(hdr, f.ctx);
    ref->saturate = saturating_ref;
    ++cov.coded_frames;
    if (f.ctx.n_channels >= 3u) {
        bool shared = false;
        for (unsigned a = 0; a < f.ctx.n_channels && !shared; ++a)
            for (unsigned b = a + 1u; b < f.ctx.n_channels && !shared; ++b)
                for (unsigned i = 0; i < hdr.filter_seg.nr_of_segments[a] && !shared; ++i)
                    for (unsigned j = 0; j < hdr.filter_seg.nr_of_segments[b] && !shared; ++j)
                        shared = hdr.filter_map.element[a][i] == hdr.filter_map.element[b][j];
        if (shared) ++cov.shared_filter_frames;
    }

    {
        const uint32_t c00 = hdr.filters.nr_of_filters > 0u
                                 ? static_cast<uint32_t>(hdr.filters.coef[0][0] & 0x7F) : 0u;
        uint32_t rev = 0;
        for (unsigned i = 0; i < 7u; ++i) rev |= ((c00 >> i) & 1u) << (6u - i);
        (void)arith.DecodeBit(rev + 1u);  // DST_X_Bit, discarded
    }

    const unsigned n_ch = f.ctx.n_channels;
    const uint32_t bits = f.ctx.frame_length * 8u;
    out.assign(static_cast<std::size_t>(f.ctx.frame_length) * n_ch, 0);
    for (uint32_t n = 0; n < bits; ++n) {
        for (unsigned ch = 0; ch < n_ch; ++ch) {
            uint8_t F = 0, Fr = 0;
            const uint32_t P = sm.ComputeP(ch, n, &F);
            int32_t z = 0;
            const uint32_t Pr = ref->Compute(ch, n, &Fr, cov, &z);
            if (z == -32768) {
                const uint32_t A = arith.A(), C = arith.C();
                const uint32_t K = (A >> 8) | ((A >> 7) & 0x1u);
                if ((C >= A - K) != (C >= A - K * 128u)) {
                    ++cov.int16_min_p_sensitive;
                    if (ref->last_wrapped()) ++cov.z_wrap_p_sensitive;
                }
            }
            if (!div.found && (P != Pr || F != Fr)) {
                div.found = true;
                div.where = f.name + " ch " + std::to_string(ch) + " bit " + std::to_string(n) +
                            ": P " + std::to_string(P) + " vs ref " + std::to_string(Pr) +
                            ", F " + std::to_string(F) + " vs ref " + std::to_string(Fr);
            }
            const uint8_t E = static_cast<uint8_t>(arith.DecodeBit(P));
            const uint8_t X = sm.CommitBit(ch, E, F);
            const uint8_t Xr = static_cast<uint8_t>(E ^ Fr);
            if (!div.found && X != Xr) {
                div.found = true;
                div.where = f.name + " ch " + std::to_string(ch) + " bit " + std::to_string(n) + ": X";
            }
            ref->Commit(ch, n, Xr);
            uint8_t& o = out[static_cast<std::size_t>(n / 8u) * n_ch + ch];
            o = static_cast<uint8_t>((o << 1) | (X & 1u));
        }
        if (div.found) return;
    }
}

bool IsCoded(Kind k) { return k == Kind::kCoded; }

}  // namespace

// ── Tests ───────────────────────────────────────────────────────────────────

TEST(DstGolden, CorpusMatchesFrozenDigestsOnFreshDecoders) {
    const auto& corpus = Corpus();
    std::vector<Digest> d;
    for (const Frame& f : corpus) {
        auto dec = std::make_unique<FrameDecoder>();
        d.push_back(DecodeDigest(*dec, f));
    }
    std::printf("VOX_DST_GOLDEN_AGGREGATE 0x%016llX (%zu frames)\n",
                static_cast<unsigned long long>(Aggregate(d)), corpus.size());
    if (const char* path = std::getenv("VOX_DST_GOLDEN_EMIT")) {
        EmitGolden(path, corpus, d);
        std::printf("golden emitted to %s\n", path);
        return;
    }
    ASSERT_TRUE(golden::kDstGoldenFrozen) << "golden not frozen; see Regeneration in this file";
    ASSERT_EQ(corpus.size(), golden::kDstGoldenCount);
    for (std::size_t i = 0; i < corpus.size(); ++i) ExpectGolden(corpus[i], i, d[i], "fresh");
    EXPECT_EQ(Aggregate(d), golden::kDstGoldenAggregate);
}

TEST(DstGolden, OneDecoderReusedInScriptedOrderMatchesGolden) {
    if (std::getenv("VOX_DST_GOLDEN_EMIT") != nullptr) GTEST_SKIP() << "emit mode";
    ASSERT_TRUE(golden::kDstGoldenFrozen);
    const auto& corpus = Corpus();
    ASSERT_EQ(corpus.size(), golden::kDstGoldenCount);
    auto dec = std::make_unique<FrameDecoder>();
    for (std::size_t i = 0; i < corpus.size(); ++i) ExpectGolden(corpus[i], i, DecodeDigest(*dec, corpus[i]), "reused");
}

TEST(DstGolden, OneDecoderReusedInShuffledOrderMatchesGolden) {
    if (std::getenv("VOX_DST_GOLDEN_EMIT") != nullptr) GTEST_SKIP() << "emit mode";
    ASSERT_TRUE(golden::kDstGoldenFrozen);
    const auto& corpus = Corpus();
    ASSERT_EQ(corpus.size(), golden::kDstGoldenCount);
    std::vector<std::size_t> order(corpus.size());
    for (std::size_t i = 0; i < order.size(); ++i) order[i] = i;
    SplitMix64 r(0x5F0FF1Eull);
    for (std::size_t i = order.size() - 1u; i > 0u; --i) {
        const std::size_t j = r.Below(static_cast<uint32_t>(i + 1u));
        const std::size_t t = order[i]; order[i] = order[j]; order[j] = t;
    }
    auto dec = std::make_unique<FrameDecoder>();
    for (std::size_t i : order) ExpectGolden(corpus[i], i, DecodeDigest(*dec, corpus[i]), "shuffled");
}

TEST(DstGolden, SourceModelLockstepWithScalarReferenceAndCoverage) {
    const auto& corpus = Corpus();
    auto sm = std::make_unique<SourceModel>();
    auto hdr = std::make_unique<ParsedFrameHeader>();
    auto pts = std::make_unique<PTableStore>();
    auto dec = std::make_unique<FrameDecoder>();
    Coverage cov;
    Divergence div;
    std::size_t err_then_good = 0;
    bool dsd64 = false, dsd128 = false, mono = false, stereo = false, hp_on = false, hp_off = false;
    for (std::size_t i = 0; i < corpus.size(); ++i) {
        const Frame& f = corpus[i];
        std::vector<uint8_t> dec_out;
        const Digest d = DecodeDigest(*dec, f, &dec_out);
        if (!IsCoded(f.kind)) {
            if (f.kind != Kind::kUncoded) {
                EXPECT_NE(d.status, static_cast<uint8_t>(DecodeStatus::kOk)) << f.name;
            }
            // Every error frame and every uncoded frame is followed by a good coded frame.
            if (i + 1u < corpus.size() && IsCoded(corpus[i + 1u].kind)) ++err_then_good;
            continue;
        }
        ASSERT_EQ(d.status, static_cast<uint8_t>(DecodeStatus::kOk)) << f.name;
        std::vector<uint8_t> ls_out;
        LockstepFrame(f, *sm, *hdr, *pts, cov, ls_out, div);
        ASSERT_FALSE(div.found) << "first divergent bit: " << div.where;
        ASSERT_EQ(ls_out.size() + kGuardBytes, dec_out.size());
        for (std::size_t k = 0; k < ls_out.size(); ++k) {
            ASSERT_EQ(ls_out[k], dec_out[k]) << f.name << ": lockstep byte " << k << " differs from Decode out[]";
        }
        for (std::size_t k = ls_out.size(); k < dec_out.size(); ++k) ASSERT_EQ(dec_out[k], kSentinel);
        dsd64 |= f.ctx.frame_length == 4704u;
        dsd128 |= f.ctx.frame_length == 9408u;
        mono |= f.ctx.n_channels == 1u;
        stereo |= f.ctx.n_channels == 2u;
        for (unsigned ch = 0; ch < f.ctx.n_channels; ++ch) (hdr->half_prob[ch] ? hp_on : hp_off) = true;
    }
    std::printf("coverage: coded_frames=%llu bits=%llu filter_switches=%llu aba_returns=%llu "
                "switches_n_mod8=%llu bits_n_mod8=%llu ptable_switches=%llu z_wrap=%llu int16_min=%llu "
                "int16_min_native=%llu int16_min_p_sensitive=%llu z_wrap_p_sensitive=%llu clamp_l_minus_1=%llu half_prob_bits=%llu "
                "half_prob_off_boot_bits=%llu shared_filter_frames=%llu err_then_good=%zu\n",
                (unsigned long long)cov.coded_frames, (unsigned long long)cov.bits,
                (unsigned long long)cov.filter_switches, (unsigned long long)cov.aba_returns,
                (unsigned long long)cov.switches_n_mod8, (unsigned long long)cov.bits_n_mod8,
                (unsigned long long)cov.ptable_switches, (unsigned long long)cov.z_wrap,
                (unsigned long long)cov.int16_min, (unsigned long long)cov.int16_min_native,
                (unsigned long long)cov.int16_min_p_sensitive, (unsigned long long)cov.z_wrap_p_sensitive, (unsigned long long)cov.clamp_l_minus_1,
                (unsigned long long)cov.half_prob_bits, (unsigned long long)cov.half_prob_off_boot_bits,
                (unsigned long long)cov.shared_filter_frames, err_then_good);
    EXPECT_GT(cov.filter_switches, 0u);
    EXPECT_GT(cov.aba_returns, 0u);
    EXPECT_GT(cov.switches_n_mod8, 0u);
    EXPECT_GT(cov.bits_n_mod8, 0u);
    EXPECT_GT(cov.ptable_switches, 0u);
    EXPECT_GT(cov.z_wrap, 0u);
    EXPECT_GT(cov.int16_min, 0u);
    EXPECT_GT(cov.int16_min_native, 0u);
    EXPECT_GT(cov.int16_min_p_sensitive, 0u);
    EXPECT_GT(cov.z_wrap_p_sensitive, 0u);
    EXPECT_GT(cov.clamp_l_minus_1, 0u);
    EXPECT_GT(cov.half_prob_bits, 0u);
    EXPECT_GT(cov.half_prob_off_boot_bits, 0u);
    EXPECT_GT(cov.shared_filter_frames, 0u);
    EXPECT_EQ(err_then_good, 7u);
    EXPECT_TRUE(dsd64 && dsd128 && mono && stereo && hp_on && hp_off);
}

TEST(DstGolden, ErrorFramesReachEveryRejectStatus) {
    const auto& corpus = Corpus();
    auto dec = std::make_unique<FrameDecoder>();
    bool seen[6] = {};
    for (const Frame& f : corpus) {
        const Digest d = DecodeDigest(*dec, f);
        if (static_cast<unsigned>(d.status) < 6u) seen[d.status] = true;
        if (f.kind == Kind::kCodedBadPcMethod) {
            EXPECT_EQ(dec->last_header_status(), FrameHeaderStatus::kPTableForwarded) << f.name;
            EXPECT_EQ(dec->last_ptable_status(), PTableParseStatus::kPCMethodReserved) << f.name;
        }
        if (f.kind == Kind::kCodedHeaderTruncated) {
            EXPECT_EQ(dec->last_header_status(), FrameHeaderStatus::kUnderRead) << f.name;
        }
        if (f.kind == Kind::kUncodedReservedNonZero) {
            EXPECT_EQ(dec->last_header_status(), FrameHeaderStatus::kReservedBitsNonZero) << f.name;
        }
    }
    EXPECT_TRUE(seen[static_cast<unsigned>(DecodeStatus::kOk)]);
    EXPECT_TRUE(seen[static_cast<unsigned>(DecodeStatus::kHeaderRejected)]);
    EXPECT_TRUE(seen[static_cast<unsigned>(DecodeStatus::kFrameLengthMismatch)]);
    EXPECT_TRUE(seen[static_cast<unsigned>(DecodeStatus::kArithReservedNonZero)]);
}

// Negative control: the lockstep must catch, and name, a predictor that saturates instead of
// wrapping. The first such bit is the switch onto the -256 filter in extremes_zero_adata, ch 0,
// bit 8192 (right after the 1024-byte N=1 segment).
TEST(DstGolden, LockstepNamesFirstDivergentBitOfASaturatingReference) {
    const auto& corpus = Corpus();
    auto sm = std::make_unique<SourceModel>();
    auto hdr = std::make_unique<ParsedFrameHeader>();
    auto pts = std::make_unique<PTableStore>();
    Coverage cov;
    Divergence div;
    for (const Frame& f : corpus) {
        if (!IsCoded(f.kind)) continue;
        std::vector<uint8_t> out;
        LockstepFrame(f, *sm, *hdr, *pts, cov, out, div, /*saturating_ref=*/true);
        if (div.found) break;
    }
    ASSERT_TRUE(div.found) << "a saturating predictor went unnoticed";
    EXPECT_EQ(div.where.rfind("extremes_zero_adata ch 0 bit 8192:", 0), 0u) << div.where;
}
