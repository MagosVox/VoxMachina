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

// luminous_dsd_tests.cpp -- the Luminous ring's DSD reducer (native / DoP / ENCODING_DSD), DoP framing, WIRE placement, the USB
// TapFormat derivation, and the USB tap's armed/epoch contracts.
//
// Local Ring per test with the injectable lease clock. Every expected value is hand arithmetic on inputs chosen here: a DSD
// density is popcount/bits drawn as x = 2p - 1; a point's min/max are the extremes of x over its sub-slices (one per channel
// word); the sums are Σx², Σ((L-R)/2)², over the same x.
#include <gtest/gtest.h>

#include <algorithm>
#include <atomic>
#include <cmath>
#include <cstdint>
#include <cstring>
#include <functional>
#include <memory>
#include <random>
#include <vector>

#include "luminous_ring.h"

namespace L = voxmachina::luminous;

namespace {

std::atomic<int64_t> g_now{1'000'000'000};
int64_t Clock() { return g_now.load(std::memory_order_relaxed); }
constexpr size_t kBufEntries = 8192;
constexpr int64_t kSec = 1'000'000'000;

struct Poll {
    int32_t n = 0;
    uint32_t flags = 0, epoch = 0, presEpoch = 0;
    uint64_t next = 0, heard = 0, atNs = 0;
    uint8_t kind = 0, playing = 0, valid = 0;
    uint32_t presSps = 0;   // the published stamps per second (copy header kPresSps), as the Kotlin reader receives it
    std::vector<uint8_t> buf;
    uint32_t W(int i, uint32_t word) const {
        uint32_t v; std::memcpy(&v, &buf[L::kCopyHeaderBytes + size_t(i) * L::kEntryBytes + 4 * word], 4); return v;
    }
    float F(int i, uint32_t word) const { uint32_t v = W(i, word); float f; std::memcpy(&f, &v, 4); return f; }
    int64_t Stamp(int i) const { return int64_t(uint64_t(W(i, L::entry::kStampLo)) | (uint64_t(W(i, L::entry::kStampHi)) << 32)); }
    uint32_t Info(int i) const { return W(i, L::entry::kInfo); }
    uint8_t EFlags(int i) const { return uint8_t((Info(i) >> 8) & 0xFF); }
    uint32_t Mode(int i) const { return Info(i) >> 24; }
    uint32_t Span(int i) const { return W(i, L::entry::kSpanFrames); }
    uint32_t Meta(int i) const { return W(i, L::entry::kDsdMeta); }
};

Poll DoPoll(L::Ring& ring, uint64_t seq) {
    Poll p;
    p.buf.assign(L::kCopyHeaderBytes + kBufEntries * L::kEntryBytes, 0);
    p.n = ring.CopySince(seq, p.buf.data(), p.buf.size(), Clock());
    const uint8_t* b = p.buf.data();
    auto u32 = [&](uint32_t o) { uint32_t v; std::memcpy(&v, b + o, 4); return v; };
    auto u64 = [&](uint32_t o) { uint64_t v; std::memcpy(&v, b + o, 8); return v; };
    p.flags = u32(L::copy_off::kFlags); p.epoch = u32(L::copy_off::kEpoch); p.next = u64(L::copy_off::kNextSeq);
    p.presEpoch = u32(L::copy_off::kPresEpoch);
    p.kind = b[L::copy_off::kPresKind]; p.playing = b[L::copy_off::kPresPlaying]; p.valid = b[L::copy_off::kPresValid];
    p.presSps = u32(L::copy_off::kPresSps);
    p.heard = u64(L::copy_off::kPresHeardStamp); p.atNs = u64(L::copy_off::kPresAtNs);
    return p;
}

struct World {
    std::unique_ptr<L::Ring> ring{new L::Ring()};
    std::unique_ptr<L::Producer> prod;
    uint64_t seq = 0;
    World() { g_now = 1'000'000'000; ring->SetClockForTest(&Clock); }
    bool Open(L::SampleKind k, uint32_t rate, uint8_t route = L::kRouteUsb, uint8_t ch = 2) {
        L::TapFormat f; f.route = route; f.kind = k; f.channels = ch; f.sampleRate = rate;
        prod.reset(new L::Producer(*ring));
        return prod->Open(f);
    }
    Poll Arm() { Poll p = DoPoll(*ring, 0); seq = p.next; return p; }
    Poll Next() { Poll p = DoPoll(*ring, seq); seq = p.next; return p; }
};

// ---- frame builders (little-endian), one frame = both channels ----
using WordFn = std::function<uint32_t(int64_t frame, int ch)>;

std::vector<uint8_t> NativeFrames(int64_t start, int n, const WordFn& w) {
    std::vector<uint8_t> out(size_t(n) * 8);
    for (int i = 0; i < n; ++i) for (int c = 0; c < 2; ++c) { uint32_t v = w(start + i, c); std::memcpy(&out[size_t(i) * 8 + 4 * c], &v, 4); }
    return out;
}
std::vector<uint8_t> ByteFrames(int64_t start, int n, const WordFn& w) {
    std::vector<uint8_t> out(size_t(n) * 2);
    for (int i = 0; i < n; ++i) for (int c = 0; c < 2; ++c) out[size_t(i) * 2 + c] = uint8_t(w(start + i, c));
    return out;
}
// DoP: per channel [low, high, marker]; `w` gives the 16 data bits (low | high << 8); `marker(frame, ch)` gives the marker byte.
using MarkerFn = std::function<uint8_t(int64_t frame, int ch)>;
uint8_t GoodMarker(int64_t f, int) { return (f % 2 == 0) ? 0x05 : 0xFA; }
std::vector<uint8_t> DopFrames(int64_t start, int n, const WordFn& w, const MarkerFn& m = GoodMarker) {
    std::vector<uint8_t> out(size_t(n) * 6);
    for (int i = 0; i < n; ++i) for (int c = 0; c < 2; ++c) {
        const uint32_t d = w(start + i, c);
        out[size_t(i) * 6 + 3 * c] = uint8_t(d & 0xFF);
        out[size_t(i) * 6 + 3 * c + 1] = uint8_t((d >> 8) & 0xFF);
        out[size_t(i) * 6 + 3 * c + 2] = m(start + i, c);
    }
    return out;
}

int Pop(uint32_t v) { int c = 0; while (v) { c += v & 1; v >>= 1; } return c; }
double X(uint32_t word, int bits) { return 2.0 * Pop(word) / bits - 1.0; }   // the density mapping

const L::SampleKind kKinds[] = {L::kDsdNative, L::kDsdDop, L::kDsdByte};
int Bits(L::SampleKind k) { return k == L::kDsdNative ? 32 : (k == L::kDsdDop ? 16 : 8); }
uint32_t Mask(L::SampleKind k) { return k == L::kDsdNative ? 0xFFFFFFFFu : (k == L::kDsdDop ? 0xFFFFu : 0xFFu); }
const char* KName(L::SampleKind k) { return k == L::kDsdNative ? "native" : (k == L::kDsdDop ? "DoP" : "byte"); }

// Feed `n` frames of a per-channel data-word function in the framing `k` at cursor `start`.
void FeedKind(L::Producer& p, L::SampleKind k, int64_t start, int n, const WordFn& w) {
    std::vector<uint8_t> b = k == L::kDsdNative ? NativeFrames(start, n, w) : (k == L::kDsdDop ? DopFrames(start, n, w) : ByteFrames(start, n, w));
    p.Tap(b.data(), n, start);
}
uint32_t Rate(L::SampleKind k) { return k == L::kDsdNative ? 88200 : (k == L::kDsdDop ? 176400 : 352800); }   // DSD64

}  // namespace

// ===========================================================================================================
// (a) DSD density per framing.
// ===========================================================================================================

/**
 * TA1 (what tested): for each framing (native 32-bit words, DoP 16 data bits with markers, ENCODING_DSD bytes) at its DSD64 rate,
 *   feeds words that are all ones, all zeros, and the alternating 0x55../0xAA.. pattern, on both channels. Asserts every point's
 *   min = max on both channels equal +1 (all ones), -1 (all zeros) and 0 (0x55/0xAA: half the bits set), and that the sum-of-squares
 *   equal span*x^2 (span for +/-1, 0 for the midpoint).
 * TA2 (user-observable): a DSD stream at full pulse density draws at the top, silence-pattern idle at the bottom, and the DSD idle
 *   tone (0x69-class, half density) at the centre line, identically in every transport framing.
 * TA3 (semantics): DSD draws pulse density; the ring's DSD density contract (luminous_ring.h). Hand values: x = 2*pop/bits - 1.
 */
TEST(LuminousDsd, Density_AllOnes_AllZeros_Alternating_AtEveryFraming) {
    for (L::SampleKind k : kKinds) {
        SCOPED_TRACE(KName(k));
        struct C { const char* name; WordFn w; double x; };
        const uint32_t m = Mask(k);
        const uint32_t a55 = k == L::kDsdNative ? 0x55555555u : (k == L::kDsdDop ? 0x5555u : 0x55u);
        const uint32_t aAA = a55 << 1 & m;
        const C cases[] = {
            {"ones", [m](int64_t, int) { return m; }, 1.0},
            {"zeros", [](int64_t, int) { return 0u; }, -1.0},
            {"55/AA", [=](int64_t f, int) { return (f & 1) ? aAA : a55; }, 0.0},
        };
        for (const C& c : cases) {
            SCOPED_TRACE(c.name);
            World w; ASSERT_TRUE(w.Open(k, Rate(k))); w.Arm();
            FeedKind(*w.prod, k, 0, 1500, c.w);
            Poll p = w.Next();
            ASSERT_GT(p.n, 10);
            for (int i = 0; i < p.n; ++i) {
                EXPECT_FLOAT_EQ(p.F(i, L::entry::kMinL), float(c.x)); EXPECT_FLOAT_EQ(p.F(i, L::entry::kMaxL), float(c.x));
                EXPECT_FLOAT_EQ(p.F(i, L::entry::kMinR), float(c.x)); EXPECT_FLOAT_EQ(p.F(i, L::entry::kMaxR), float(c.x));
                EXPECT_NEAR(p.F(i, L::entry::kSumSqL), c.x * c.x * p.Span(i), 1e-4);
                EXPECT_NEAR(p.F(i, L::entry::kSumSqSide), 0.0, 1e-6);
            }
        }
    }
}

/**
 * TA1 (what tested): known mixed patterns with hand-computed densities, constant per channel. Native: L = 0x000000FF (8 of 32 ones,
 *   p = 0.25, x = -0.5), R = 0xFFFFFF00 (24 of 32, p = 0.75, x = +0.5). DoP data: L = 0x000F (4 of 16, x = -0.5), R = 0x3FFF (14 of 16,
 *   p = 0.875, x = +0.75). Byte: L = 0x07 (3 of 8, x = -0.25), R = 0xFE (7 of 8, x = +0.75). Asserts min = max per channel at those
 *   exact values and sumSqSide = span * ((L-R)/2)^2 (native: (-0.5-0.5)/2 = -0.5 -> 0.25*span; DoP: (-0.5-0.75)/2 = -0.625 -> 0.390625*span;
 *   byte: (-0.25-0.75)/2 = -0.5 -> 0.25*span).
 * TA2 (user-observable): the drawn density is the true density of the pulse stream, and a hard-panned or unequal pair draws a ribbon
 *   of the right width.
 * TA3 (semantics): the ring's DSD density contract (popcount/bits, x = 2p-1; side = (L-R)/2).
 */
TEST(LuminousDsd, Density_KnownMixedPatterns_ExactValues) {
    struct C { L::SampleKind k; uint32_t l, r; double xl, xr; };
    const C cases[] = {
        {L::kDsdNative, 0x000000FFu, 0xFFFFFF00u, -0.5, 0.5},
        {L::kDsdDop, 0x000Fu, 0x3FFFu, -0.5, 0.75},
        {L::kDsdByte, 0x07u, 0xFEu, -0.25, 0.75},
    };
    for (const C& c : cases) {
        SCOPED_TRACE(KName(c.k));
        World w; ASSERT_TRUE(w.Open(c.k, Rate(c.k))); w.Arm();
        FeedKind(*w.prod, c.k, 0, 300, [&](int64_t, int ch) { return ch == 0 ? c.l : c.r; });
        Poll p = w.Next();
        ASSERT_GT(p.n, 5);
        const double side = (c.xl - c.xr) / 2;
        for (int i = 0; i < p.n; ++i) {
            EXPECT_FLOAT_EQ(p.F(i, L::entry::kMinL), float(c.xl)); EXPECT_FLOAT_EQ(p.F(i, L::entry::kMaxL), float(c.xl));
            EXPECT_FLOAT_EQ(p.F(i, L::entry::kMinR), float(c.xr)); EXPECT_FLOAT_EQ(p.F(i, L::entry::kMaxR), float(c.xr));
            EXPECT_NEAR(p.F(i, L::entry::kSumSqL), c.xl * c.xl * p.Span(i), 1e-4);
            EXPECT_NEAR(p.F(i, L::entry::kSumSqR), c.xr * c.xr * p.Span(i), 1e-4);
            EXPECT_NEAR(p.F(i, L::entry::kSumSqSide), side * side * p.Span(i), 1e-4);
        }
    }
}

/**
 * TA1 (what tested): within one point the min and max are the extremes over its sub-slices (the channel words). Native words at
 *   88200 Hz (11 or 12 words per point): L cycles 0x00000000 (x=-1), 0x0000FFFF (0), 0xFFFFFFFF (+1), 0x000000FF (-0.5); R is
 *   0x0000FFFF (0) except frame 5, 0x00FFFFFF (24 ones, +0.5). Every point (all contain a full L cycle) must show minL -1, maxL +1; the
 *   point covering frame 5 must show maxR +0.5 and minR 0; every other point maxR 0. Each entry also equals a brute-force min/max
 *   over [stamp_k, stamp_k+1).
 *   R-CURE A (1-2-1): the expected values are re-derived: the drawn value of window f is (x[f-2] + 2 x[f-1] + x[f]) / 4 with the edge clamp
 *   (max(0, .)), and the point's min/max are the extremes of THOSE; the brute force below uses that form, not the raw word density.
 * TA2 (user-observable): a burst of dense pulses inside one drawn point keeps its (smoothed) peak.
 * TA3 (semantics): true min/max per point applied to DSD (per-channel density min/max over
 *   sub-slices).
 */
TEST(LuminousDsd, MinMaxOverSubSlices_WithinOnePoint) {
    World w; ASSERT_TRUE(w.Open(L::kDsdNative, 88200)); w.Arm();
    const uint32_t cyc[4] = {0x00000000u, 0x0000FFFFu, 0xFFFFFFFFu, 0x000000FFu};
    WordFn wf = [&](int64_t f, int ch) -> uint32_t { return ch == 0 ? cyc[f % 4] : (f == 5 ? 0x00FFFFFFu : 0x0000FFFFu); };
    FeedKind(*w.prod, L::kDsdNative, 0, 200, wf);
    Poll p = w.Next();
    ASSERT_GT(p.n, 10);
    // At DSD64 native a window is one word, so the window value is x(word). The DRAWN value is the 1-2-1 weighting of three consecutive
    // windows with the edge clamp (a missing predecessor takes the earliest window): d(f) = (x(max(0,f-2)) + 2 x(max(0,f-1)) + x(f)) / 4.
    auto d = [&](int64_t f, int ch) { return (X(wf(std::max<int64_t>(0, f - 2), ch), 32) + 2 * X(wf(std::max<int64_t>(0, f - 1), ch), 32) + X(wf(f, ch), 32)) / 4.0; };
    bool sawSpike = false;
    for (int i = 0; i + 1 < p.n; ++i) {
        const int64_t a = p.Stamp(i), b = p.Stamp(i + 1);
        double mnL = 9, mxL = -9, mnR = 9, mxR = -9;
        for (int64_t f = a; f < b; ++f) {
            mnL = std::min(mnL, d(f, 0)); mxL = std::max(mxL, d(f, 0));
            mnR = std::min(mnR, d(f, 1)); mxR = std::max(mxR, d(f, 1));
        }
        EXPECT_NEAR(p.F(i, L::entry::kMinL), mnL, 1e-6); EXPECT_NEAR(p.F(i, L::entry::kMaxL), mxL, 1e-6);
        EXPECT_NEAR(p.F(i, L::entry::kMinR), mnR, 1e-6); EXPECT_NEAR(p.F(i, L::entry::kMaxR), mxR, 1e-6);
        // The L cycle (-1, 0, +1, -0.5) weighted 1-2-1 is a bounded ripple, never wider than the raw cycle: strictly inside (-1, +1).
        if (i > 0) { EXPECT_GT(p.F(i, L::entry::kMinL), -1.0f); EXPECT_LT(p.F(i, L::entry::kMaxL), 1.0f); }   // point 0 holds the edge-clamped window 0 = -1
        if (a <= 5 && 5 < b) { sawSpike = true; EXPECT_GT(p.F(i, L::entry::kMaxR), 0.0f) << "the spike on R survives the weighting as a smaller bump"; }
        else if (a > 8) EXPECT_FLOAT_EQ(p.F(i, L::entry::kMaxR), 0.0f);
    }
    EXPECT_TRUE(sawSpike);
}

/**
 * TA1 (what tested): bit-order invariance. For each framing feeds a pseudo-random stream, then the SAME stream with every word's bits
 *   reversed (native: the 32-bit word; byte: the byte; DoP: each data byte reversed, markers untouched) into a second fresh ring.
 *   Asserts every entry is identical word for word (epoch excepted): min, max, sums, zero-crossings, meta.
 * TA2 (user-observable): DSF (LSB-first) and DFF (MSB-first) files draw the same picture; the stage never depends on bit order.
 * TA3 (semantics): popcount is invariant to the bit reversal; the ring's DSD density contract.
 */
TEST(LuminousDsd, BitReversalOfEveryWord_GivesIdenticalEntries) {
    auto rev = [](uint32_t v, int bits) { uint32_t r = 0; for (int i = 0; i < bits; ++i) if (v & (1u << i)) r |= 1u << (bits - 1 - i); return r; };
    for (L::SampleKind k : kKinds) {
        SCOPED_TRACE(KName(k));
        const uint32_t m = Mask(k);
        auto base = [&](int64_t f, int ch) -> uint32_t {
            uint64_t x = uint64_t(f * 2 + ch) * 0x9E3779B97F4A7C15ull; x ^= x >> 29; x *= 0xBF58476D1CE4E5B9ull; x ^= x >> 32;
            return uint32_t(x) & m;
        };
        auto reversed = [&](int64_t f, int ch) -> uint32_t {
            const uint32_t v = base(f, ch);
            if (k == L::kDsdDop) return rev(v & 0xFF, 8) | (rev((v >> 8) & 0xFF, 8) << 8);
            return rev(v, Bits(k));
        };
        World a, b;
        ASSERT_TRUE(a.Open(k, Rate(k))); ASSERT_TRUE(b.Open(k, Rate(k))); a.Arm(); b.Arm();
        FeedKind(*a.prod, k, 0, 1500, base); FeedKind(*b.prod, k, 0, 1500, reversed);
        Poll pa = a.Next(), pb = b.Next();
        ASSERT_GT(pa.n, 20); ASSERT_EQ(pa.n, pb.n);
        for (int i = 0; i < pa.n; ++i)
            for (uint32_t wd = 0; wd < L::kEntryWords; ++wd)
                if (wd != L::entry::kEpoch) EXPECT_EQ(pa.W(i, wd), pb.W(i, wd)) << "entry " << i << " word " << wd;
    }
}

/**
 * TA1 (what tested): DSD never raises a full-scale flag. For each framing feeds all-ones words (and all-zeros), then asserts every
 *   entry's flag bits 0x0F are clear and the full-scale-count word is 0. (The same bytes read as 24-bit PCM would be full scale.)
 * TA2 (user-observable): a DSD stream never lights the full-scale clipping ring: density 1.0 is not clipping.
 * TA3 (semantics): for DSD: per-channel density min/max over sub-slices; no full-scale flag.
 */
TEST(LuminousDsd, NeverRaisesAFullScaleFlag_EvenAtAllOnes) {
    for (L::SampleKind k : kKinds) {
        SCOPED_TRACE(KName(k));
        for (uint32_t v : {Mask(k), 0u}) {
            World w; ASSERT_TRUE(w.Open(k, Rate(k))); w.Arm();
            FeedKind(*w.prod, k, 0, 300, [v](int64_t, int) { return v; });
            Poll p = w.Next();
            ASSERT_GT(p.n, 5);
            for (int i = 0; i < p.n; ++i) {
                EXPECT_EQ(p.EFlags(i) & 0x0F, 0) << "entry " << i;
                EXPECT_EQ(p.W(i, L::entry::kFullScaleCount), 0u);
            }
        }
    }
}

/**
 * TA1 (what tested): the mode bits (info word bits 24-31) are 1 (native), 2 (DoP), 3 (byte); route (bits 0-7) is USB for native and
 *   DoP (AudioTrack for the byte path); tapped channels (bits 16-23) is 2; kDsdMeta = the number of density WINDOWS that closed inside the
 *   point (capped at 255) | data bytes per word << 8, with data bytes 4, 2, 1. At DSD64 the window is 32 bit-periods = 1 native word, 2 DoP
 *   words, 4 byte words, so a point's window count is span / W: native 88200 Hz (W = 1) 11-12 windows, DoP 176400 Hz (W = 2) 11-12, byte
 *   352800 Hz (W = 4) 11-12, and byte at DSD512 (2,822,400 byte frames/s, W = 32) also 11-12 windows of 32 words = span 352 or 384. The
 *   count never reaches the 255 cap (a point is 0.125 ms = about 11 windows of 11.34 us at every rate), which is itself asserted.
 * TA2 (user-observable): the stage knows which framing it is drawing and how many fixed-time density windows each point folds.
 * TA3 (semantics): the mode flag carries the word width; meta = windows closed | word bytes << 8;
 *   a window is a fixed time: 32 bit-periods at the DSD64 rate.
 */
TEST(LuminousDsd, ModeBits_Route_Channels_AndMeta_AreExact) {
    struct C { L::SampleKind k; uint32_t rate; uint32_t mode, bytes, W; };
    const C cases[] = {{L::kDsdNative, 88200, 1, 4, 1}, {L::kDsdDop, 176400, 2, 2, 2}, {L::kDsdByte, 352800, 3, 1, 4}, {L::kDsdByte, 2822400, 3, 1, 32}};
    for (const C& c : cases) {
        SCOPED_TRACE(std::to_string(c.mode) + "@" + std::to_string(c.rate));
        World w; ASSERT_TRUE(w.Open(c.k, c.rate, c.k == L::kDsdByte ? L::kRouteAudioTrack : L::kRouteUsb)); w.Arm();
        FeedKind(*w.prod, c.k, 0, int(c.rate / 100), [](int64_t f, int) { return uint32_t(f * 2654435761u); });
        Poll p = w.Next();
        ASSERT_GT(p.n, 5);
        for (int i = 0; i < p.n; ++i) {
            EXPECT_EQ(p.Mode(i), c.mode);
            EXPECT_EQ(p.Info(i) & 0xFF, c.k == L::kDsdByte ? uint32_t(L::kRouteAudioTrack) : uint32_t(L::kRouteUsb));
            EXPECT_EQ((p.Info(i) >> 16) & 0xFF, 2u);
            EXPECT_EQ(p.Meta(i) >> 8, c.bytes);
            const uint32_t windows = p.Meta(i) & 0xFF;
            EXPECT_EQ(p.Span(i), windows * c.W) << "span is the words of the closed windows";
            EXPECT_GE(windows, 10u); EXPECT_LE(windows, 12u) << "about 11 windows of 11.34 us per 0.125 ms point at every rate";
        }
    }
}

/**
 * TA1 (what tested): the 0.125 ms point grid and the fixed-time window at DSD64, DSD256 and DSD512 for native (88.2k, 352.8k, 705.6k
 *   words/s), DoP (176.4k, 705.6k, 1411.2k) and byte (352.8k, 1411.2k, 2822.4k) rates. Window words W = 32*(bitRate/2.8224M)/bitsPerWord:
 *   native 1, 4, 8; DoP 2, 8, 16; byte 4, 16, 32 (hand-derived). Feeds in odd chunks and asserts for every emitted point k: its stamp is
 *   floor(k*rate*125/1e6) (the grid, in exact integer arithmetic); the windows that CLOSED inside it number floor(b(k+1)/W) - floor(b(k)/W)
 *   (a window of words [mW, (m+1)W) closes at word (m+1)W - 1, inside point k iff b(k) <= that < b(k+1)); the meta count equals that and the
 *   span is W times it. The 11-12 windows per point at every rate/framing is the "same ~21 ms across 168 points" claim in window terms.
 * TA2 (user-observable): the same ~21 ms of music spans the stage at every DSD rate; a DSD512 file is not drawn finer, just folded into the
 *   same 168 points of ~11 fixed-time windows.
 * TA3 (semantics): grid in the channel-WORD domain; the window is a FIXED TIME; span is the words of the windows closed in the point.
 */
TEST(LuminousDsd, TheGridIs0p125ms_AtDsd64_256_512_ForNativeDopAndByte) {
    struct C { L::SampleKind k; uint32_t rate; int W; };
    const C cases[] = {{L::kDsdNative, 88200, 1}, {L::kDsdNative, 352800, 4}, {L::kDsdNative, 705600, 8},
                       {L::kDsdDop, 176400, 2}, {L::kDsdDop, 705600, 8}, {L::kDsdDop, 1411200, 16},
                       {L::kDsdByte, 352800, 4}, {L::kDsdByte, 1411200, 16}, {L::kDsdByte, 2822400, 32}};
    for (const C& c : cases) {
        SCOPED_TRACE(std::string(KName(c.k)) + "@" + std::to_string(c.rate));
        World w; ASSERT_TRUE(w.Open(c.k, c.rate)); w.Arm();
        std::mt19937 rng(7);
        int64_t fed = 0;
        const int64_t total = std::max<int64_t>(5000, int64_t(c.rate) / 200);
        while (fed < total) {
            const int n = int(std::min<int64_t>(1 + rng() % 997, total - fed));
            FeedKind(*w.prod, c.k, fed, n, [](int64_t f, int ch) { return uint32_t((f + ch) * 40503u); });
            fed += n;
        }
        Poll p = w.Next();
        ASSERT_GT(p.n, 20);
        auto b = [&](int64_t k) { return (k * int64_t(c.rate) * 125) / 1000000; };
        for (int i = 0; i < p.n; ++i) {
            ASSERT_EQ(p.Stamp(i), b(i)) << "point " << i;
            const int64_t windows = b(i + 1) / c.W - b(i) / c.W;
            ASSERT_EQ(int64_t(p.Meta(i) & 0xFF), windows) << "point " << i;
            ASSERT_EQ(int64_t(p.Span(i)), windows * c.W) << "point " << i;
            EXPECT_GE(windows, 10); EXPECT_LE(windows, 12);
        }
    }
}

/**
 * TA1 (what tested): with the ring disarmed (no reader holds the lease) a DSD producer's Tap publishes nothing; after a reader arms
 *   the ring the next taps publish; `WantsTap()` is false disarmed and true armed-and-open. (This is the USB worker's gate.)
 * TA2 (user-observable): with the stage off screen the DSD path does no display work.
 * TA3 (semantics): arm by lease (disarmed: one relaxed load).
 */
TEST(LuminousDsd, ADisarmedTapPublishesNothing_AndWantsTapFollowsTheLease) {
    World w; ASSERT_TRUE(w.Open(L::kDsdNative, 88200));
    EXPECT_FALSE(w.prod->WantsTap());
    const uint64_t h0 = w.ring->Head();
    FeedKind(*w.prod, L::kDsdNative, 0, 400, [](int64_t, int) { return 0xFFFFFFFFu; });
    EXPECT_EQ(w.ring->Head(), h0);
    w.Arm();
    EXPECT_TRUE(w.prod->WantsTap());
    FeedKind(*w.prod, L::kDsdNative, 400, 400, [](int64_t, int) { return 0xFFFFFFFFu; });
    EXPECT_GT(w.ring->Head(), h0);
}

// ===========================================================================================================
// (b) DoP framing.
// ===========================================================================================================

/**
 * TA1 (what tested): DoP with correct 0x05/0xFA alternation (even frames 0x05, odd 0xFA, same on both channels) over 200 frames at
 *   176.4 kHz (DSD64 DoP, window W = 2 words): every frame is accepted. Asserts DsdFramingMismatches() is 0, no point is PARTIAL, and each
 *   point's window count (meta low byte) times W equals its span.
 * TA2 (user-observable): a clean DoP stream draws every pulse word.
 * TA3 (semantics): DoP is USB only (DOP_24, marker in byte 2); the count is windows.
 */
TEST(LuminousDop, CorrectAlternationIsAccepted) {
    World w; ASSERT_TRUE(w.Open(L::kDsdDop, 176400)); w.Arm();
    FeedKind(*w.prod, L::kDsdDop, 0, 200, [](int64_t, int) { return 0x00FFu; });
    Poll p = w.Next();
    ASSERT_GT(p.n, 5);
    EXPECT_EQ(w.prod->DsdFramingMismatches(), 0u);
    for (int i = 0; i < p.n; ++i) { EXPECT_EQ((p.Meta(i) & 0xFF) * 2, p.Span(i)); EXPECT_EQ(p.EFlags(i) & L::kEntryPartial, 0); }
}

/**
 * TA1 (what tested): three framing faults at 176.4 kHz (DoP DSD64, window W = 2 words, windows tile from word 0), each in a fresh stream of
 *   100 frames of all-ones data (x = +1 where drawn): (1) a bad marker 0x77 on both channels at frame 40; (2) a cross-channel mismatch (L 0x05,
 *   R 0xFA) at frame 40; (3) an out-of-alternation frame (0x05 repeated) at frame 41. Derived from the rules (alternation is judged against the
 *   last ACCEPTED frame; an invalid marker does not move the phase; a valid-but-wrong marker re-syncs to the observed marker):
 *   (1) frame 40 (0x77) is skipped without moving the phase, so frame 41 (0xFA against an expected 0x05) is skipped and re-synced: counter 2,
 *   both in window 20 (words 40,41): ONE window voided; (2) frame 40 is skipped, re-synced to L's 0x05, frame 41 is good: counter 1, window 20
 *   voided; (3) frame 41 skipped (window 20), re-synced to 0x05 expecting 0xFA at 42 but the stream gives 0x05, skipped (window 21, words 42,43), then
 *   0xFA at 43 good: counter 2, TWO windows voided (20 and 21). The grid points end at 22, 44, 66, 88 (frames fed to 99 close points 0..3);
 *   the faulty windows all close in point 1 [22,44). Asserts the counter; that the sum of window counts over the emitted points is 44 (the
 *   windows of 88 words) minus the voided windows (1, 1, 2); the span is 2 words per good window; that PARTIAL is set on point 1 ONLY (the
 *   faulted point) and clear on points 0, 2 and 3; and that no value leaves +1.
 * TA2 (user-observable): a glitch in a DoP stream drops a few fixed-time windows from the picture and marks that one point; the picture recovers
 *   at once and never paints a PCM-like spike from marker bits.
 * TA3 (semantics): DoP markers: a frame out of alternation is a framing mismatch: counted, the phase re-synced, its
 *   window VOIDED (never drawn, the point marked kEntryPartial); nothing is invented. The skipped frame voids one window,
 *   it does not just lose a word; PARTIAL marks the point.
 */
TEST(LuminousDop, BadMarker_CrossChannelMismatch_AndOutOfAlternation_AreSkippedCountedAndResynced) {
    struct C { const char* name; MarkerFn m; uint64_t want; int voided; };
    const C cases[] = {
        {"bad marker", [](int64_t f, int c) -> uint8_t { return f == 40 ? 0x77 : GoodMarker(f, c); }, 2, 1},
        {"cross-channel", [](int64_t f, int c) -> uint8_t { return f == 40 ? (c == 0 ? 0x05 : 0xFA) : GoodMarker(f, c); }, 1, 1},
        {"out of alternation", [](int64_t f, int c) -> uint8_t { return f == 41 ? 0x05 : GoodMarker(f, c); }, 2, 2},
    };
    for (const C& c : cases) {
        SCOPED_TRACE(c.name);
        World w; ASSERT_TRUE(w.Open(L::kDsdDop, 176400)); w.Arm();
        auto b = DopFrames(0, 100, [](int64_t, int) { return 0xFFFFu; }, c.m);
        w.prod->Tap(b.data(), 100, 0);
        Poll p = w.Next();
        ASSERT_EQ(p.n, 4);
        EXPECT_EQ(w.prod->DsdFramingMismatches(), c.want);
        uint64_t windows = 0;
        for (int i = 0; i < p.n; ++i) {
            windows += p.Meta(i) & 0xFF;
            EXPECT_EQ(p.Span(i), (p.Meta(i) & 0xFF) * 2u);
            EXPECT_EQ((p.EFlags(i) & L::kEntryPartial) != 0, p.Stamp(i) == 22) << "PARTIAL only on the faulted point (stamp 22), point " << i;
            EXPECT_FLOAT_EQ(p.F(i, L::entry::kMinL), 1.0f); EXPECT_FLOAT_EQ(p.F(i, L::entry::kMaxL), 1.0f);
            EXPECT_FLOAT_EQ(p.F(i, L::entry::kMinR), 1.0f); EXPECT_FLOAT_EQ(p.F(i, L::entry::kMaxR), 1.0f);
        }
        EXPECT_EQ(int64_t(windows), 44 - c.voided) << "good windows = windows of 88 words minus the voided";
    }
}

/**
 * TA1 (what tested): a point made ONLY of skipped frames is not emitted. At 176.4 kHz the grid points are [0,22), [22,44), [44,66). Frames
 *   0..21 are valid, frames 22..43 carry the invalid marker 0x00, frames 44..65 are valid (alternation continues across the 22-frame
 *   gap because 22 is even). Asserts there is an entry with stamp 0 and one with stamp 44, NO entry with stamp 22, and the counter is 22.
 * TA2 (user-observable): a burst of corrupt DoP frames draws a gap, not an invented flat line.
 * TA3 (semantics): a point with every frame skipped is not emitted (nothing invented).
 */
TEST(LuminousDop, APointOfOnlySkippedFramesIsNotEmitted) {
    World w; ASSERT_TRUE(w.Open(L::kDsdDop, 176400)); w.Arm();
    MarkerFn m = [](int64_t f, int c) -> uint8_t { return (f >= 22 && f < 44) ? 0x00 : GoodMarker(f, c); };
    auto b = DopFrames(0, 66, [](int64_t, int) { return 0x1234u; }, m);
    w.prod->Tap(b.data(), 66, 0);
    Poll p = w.Next();
    std::vector<int64_t> stamps;
    for (int i = 0; i < p.n; ++i) stamps.push_back(p.Stamp(i));
    EXPECT_NE(std::find(stamps.begin(), stamps.end(), 0), stamps.end());
    EXPECT_NE(std::find(stamps.begin(), stamps.end(), 44), stamps.end());
    EXPECT_EQ(std::find(stamps.begin(), stamps.end(), 22), stamps.end()) << "a point of only skipped frames must not be emitted";
    EXPECT_EQ(w.prod->DsdFramingMismatches(), 22u);
}

/**
 * TA1 (what tested): no PCM is invented from DoP (176.4 kHz, W = 2 words per window). (1) Data bits all ZERO under the real markers (0x05 has 2
 *   ones, 0xFA has 5): every point reads exactly x = -1 (min = max = -1), not influenced by marker bits. (2) A skipped frame's data is excluded:
 *   zero data with ONE bad-marker frame (50) carrying all-ones data stays at exactly -1 in every point (the voided window is not drawn; its
 *   good half is not drawn either). (3) For a random stream every entry's min/max equals the brute-force extreme of the WINDOW densities
 *   2*pop(data of both words)/(16*2) - 1 over the windows (frames 2m, 2m+1) closing inside the point, never outside [-1, 1].
 * TA2 (user-observable): DoP audio never paints the marker pattern; only the DSD data draws.
 * TA3 (semantics): 16 data bits per channel word; the marker is stripped, not counted; the density is per fixed-time window.
 *   The oracle is per window (two words), not per word.
 */
TEST(LuminousDop, NoPcmIsInvented_MarkersAreStripped_SkippedDataIsExcluded) {
    {
        World w; ASSERT_TRUE(w.Open(L::kDsdDop, 176400)); w.Arm();
        FeedKind(*w.prod, L::kDsdDop, 0, 200, [](int64_t, int) { return 0u; });
        Poll p = w.Next(); ASSERT_GT(p.n, 5);
        for (int i = 0; i < p.n; ++i) { EXPECT_FLOAT_EQ(p.F(i, L::entry::kMinL), -1.0f); EXPECT_FLOAT_EQ(p.F(i, L::entry::kMaxR), -1.0f); }
    }
    {
        World w; ASSERT_TRUE(w.Open(L::kDsdDop, 176400)); w.Arm();
        MarkerFn m = [](int64_t f, int c) -> uint8_t { return f == 50 ? 0x00 : GoodMarker(f, c); };
        auto b = DopFrames(0, 200, [](int64_t f, int) { return f == 50 ? 0xFFFFu : 0u; }, m);
        w.prod->Tap(b.data(), 200, 0);
        Poll p = w.Next(); ASSERT_GT(p.n, 5);
        for (int i = 0; i < p.n; ++i) { EXPECT_FLOAT_EQ(p.F(i, L::entry::kMaxL), -1.0f) << "the skipped frame's data leaked at point " << i; EXPECT_FLOAT_EQ(p.F(i, L::entry::kMaxR), -1.0f); }
    }
    {
        World w; ASSERT_TRUE(w.Open(L::kDsdDop, 176400)); w.Arm();
        WordFn wf = [](int64_t f, int ch) -> uint32_t { uint64_t x = uint64_t(f * 2 + ch) * 0x9E3779B97F4A7C15ull; x ^= x >> 29; return uint32_t(x) & 0xFFFF; };
        FeedKind(*w.prod, L::kDsdDop, 0, 400, wf);
        Poll p = w.Next(); ASSERT_GT(p.n, 10);
        auto bnd = [](int64_t k) { return (k * 176400LL * 125) / 1000000; };
        for (int i = 0; i < p.n; ++i) {
            double mn = 9, mx = -9;
            auto wv = [&](int64_t m) { m = std::max<int64_t>(0, m); return 2.0 * (Pop(wf(2 * m, 0)) + Pop(wf(2 * m + 1, 0))) / 32.0 - 1.0; };
            for (int64_t m = bnd(i) / 2; m < bnd(i + 1) / 2; ++m) {     // windows closing in [b(i), b(i+1)): (m+1)*2 in (b(i), b(i+1)]
                const double x = (wv(m - 2) + 2 * wv(m - 1) + wv(m)) / 4.0;   // the drawn value: 1-2-1 over three windows, edge clamped
                mn = std::min(mn, x); mx = std::max(mx, x);
            }
            EXPECT_NEAR(p.F(i, L::entry::kMinL), mn, 1e-6) << "point " << i; EXPECT_NEAR(p.F(i, L::entry::kMaxL), mx, 1e-6) << "point " << i;
            EXPECT_GE(p.F(i, L::entry::kMinL), -1.0f); EXPECT_LE(p.F(i, L::entry::kMaxL), 1.0f);
        }
    }
}

/**
 * TA1 (what tested): the additive-denominator contract in the presence of a skipped frame. A DoP stream of all-ones data (x = +1) at 176.4 kHz
 *   (W = 2) with ONE bad-marker frame (10): frames 10 and 11 are both skipped (11 is out of alternation), i.e. ONE window (word pair 10,11) is
 *   voided. Grid point 0 is [0,22) with windows 0..10 closing inside it: 11 windows, 10 good: span 20, meta count 10, sqrt(sumSq/span) = 1.0.
 *   Asserts that for every point sumSq/span = 1.0 and span = 2 * count, that point 0 has span 20, count 10 and PARTIAL, that every other point
 *   is clean (PARTIAL clear), that every stamp is the grid boundary floor(k*176400*125/1e6) (point 0's stamp stays 0), and that the sum of
 *   sumSq over all points equals the sum of spans.
 * TA2 (user-observable): a corrupt frame does not make the DSD level dip: the RMS of a full-density stream stays at full density.
 * TA3 (semantics): spanFrames is the additive denominator; a screen RMS formed from 168 points is exact (additivity
 *   applied to DSD). The count is windows (10), not words (20).
 */
TEST(LuminousDop, SkippedFramesDoNotDiluteTheAdditiveDenominator) {
    World w; ASSERT_TRUE(w.Open(L::kDsdDop, 176400)); w.Arm();
    MarkerFn m = [](int64_t f, int c) -> uint8_t { return f == 10 ? 0x77 : GoodMarker(f, c); };
    auto b = DopFrames(0, 200, [](int64_t, int) { return 0xFFFFu; }, m);
    w.prod->Tap(b.data(), 200, 0);
    Poll p = w.Next();
    ASSERT_GT(p.n, 5);
    double sumSq = 0, spans = 0;
    for (int i = 0; i < p.n; ++i) {
        sumSq += p.F(i, L::entry::kSumSqL); spans += p.Span(i);
        EXPECT_NEAR(p.F(i, L::entry::kSumSqL) / p.Span(i), 1.0, 1e-6) << "point " << i << ": span must be the denominator of the sums";
        EXPECT_EQ(p.Span(i), (p.Meta(i) & 0xFF) * 2u) << "point " << i;
        EXPECT_EQ(p.Stamp(i), (int64_t(i) * 176400 * 125) / 1000000) << "stamp unchanged at point " << i;
        if (i > 0) EXPECT_EQ(p.EFlags(i) & L::kEntryPartial, 0) << "clean point " << i;
    }
    EXPECT_NEAR(sumSq, spans, 1e-3);
    EXPECT_EQ(p.Span(0), 20u);
    EXPECT_EQ(p.Meta(0) & 0xFF, 10u);
    EXPECT_NEAR(std::sqrt(p.F(0, L::entry::kSumSqL) / p.Span(0)), 1.0, 1e-6);
    EXPECT_NE(p.EFlags(0) & L::kEntryPartial, 0) << "a voided window must mark the point PARTIAL";
}

/**
 * TA1 (what tested): an epoch bump (the USB reservoir flush) resets the DoP marker phase and drops the open point. Sync the stream on
 *   0x05, bump the epoch, then restart with 0xFA as the FIRST marker (a legitimate new stream phase): every frame is accepted
 *   (0 mismatches), the first new-epoch entries carry the new epoch only.
 * TA2 (user-observable): after a seek the DoP stream's phase is learned afresh; the first frames after a seek are not dropped.
 * TA3 (semantics): a flush bumps the epoch; discarded content is never shown; re-sync.
 */
TEST(LuminousDop, AnEpochBumpResetsTheMarkerPhase) {
    World w; ASSERT_TRUE(w.Open(L::kDsdDop, 176400)); w.Arm();
    FeedKind(*w.prod, L::kDsdDop, 0, 100, [](int64_t, int) { return 0xFFFFu; });
    w.Next();
    w.prod->BumpEpoch();
    MarkerFn flipped = [](int64_t f, int) -> uint8_t { return (f % 2 == 0) ? 0xFA : 0x05; };
    auto b = DopFrames(0, 100, [](int64_t, int) { return 0xFFFFu; }, flipped);
    w.prod->Tap(b.data(), 100, 0);
    Poll p = w.Next();
    EXPECT_EQ(w.prod->DsdFramingMismatches(), 0u);
    ASSERT_GT(p.n, 3);
    for (int i = 0; i < p.n; ++i) EXPECT_EQ(p.W(i, L::entry::kEpoch), p.epoch);
}

// ===========================================================================================================
// (c) USB producer contracts reachable on the host: the flush is an epoch, a drain swap is not, TapFormat derivation.
// ===========================================================================================================

/**
 * TA1 (what tested): the USB tap's epoch contract at the Producer: a continuous cursor (the drain cursor continuing across the gapless
 *   drain swap) yields contiguous stamps and an UNCHANGED epoch; a BumpEpoch (the reservoir flush) changes the epoch, drops the open
 *   point, and entries of the new epoch carry the new epoch value only.
 * TA2 (user-observable): a gapless track change draws one continuous trace; a seek restarts it and nothing of the discarded content shows.
 * TA3 (semantics): epochs: a reservoir flush (seek) bumps; a drain swap is not an epoch
 *   for the USB stamp domain, whose cursor continues; track splits come from the boundary markers.
 */
TEST(LuminousUsbTap, ADrainSwapKeepsEpochAndContiguity_AFlushIsAnEpoch) {
    World w; ASSERT_TRUE(w.Open(L::kDsdNative, 88200)); w.Arm();
    WordFn ones = [](int64_t, int) { return 0xFFFFFFFFu; };
    FeedKind(*w.prod, L::kDsdNative, 0, 600, ones);              // track A drained
    FeedKind(*w.prod, L::kDsdNative, 600, 600, [](int64_t, int) { return 0u; });   // track B: the drain cursor simply continues
    Poll a = w.Next();
    ASSERT_GT(a.n, 20);
    uint32_t e0 = a.W(0, L::entry::kEpoch);
    for (int i = 0; i < a.n; ++i) { EXPECT_EQ(a.W(i, L::entry::kEpoch), e0); if (i + 1 < a.n) EXPECT_EQ(a.Stamp(i) + a.Span(i), a.Stamp(i + 1)); }
    w.prod->BumpEpoch();                                         // nativeFlushReservoir
    FeedKind(*w.prod, L::kDsdNative, 1200, 600, ones);
    Poll b = w.Next();
    EXPECT_GT(b.epoch, a.epoch);
    ASSERT_GT(b.n, 10);
    for (int i = 0; i < b.n; ++i) EXPECT_EQ(b.W(i, L::entry::kEpoch), b.epoch);
}

namespace {

// The USB payload-format rule, written from the gain stage's documented encoding (usb_iso_transport.cpp g_gain_shift_bits /
// SetGainShiftEncoded): s > 0 -> MSB-justified, n = C - s; s < 0 -> LSB-justified, n = -s; s == 0 -> the sample fills the container.
// Pipeline domain 1 -> DoP, 2 -> native DSD.
L::TapFormat DeriveUsbTapFormat(int domain, int subslot, int shift) {
    L::TapFormat f; f.route = L::kRouteUsb; f.channels = 2; f.sampleRate = 48000;
    if (domain == 1) { f.kind = L::kDsdDop; return f; }
    if (domain == 2) { f.kind = L::kDsdNative; return f; }
    const int c = subslot * 8;
    f.kind = subslot == 2 ? L::kS16 : subslot == 3 ? L::kS24Packed : L::kS32;
    f.depthBits = uint8_t(shift > 0 ? c - shift : (shift < 0 ? -shift : c));
    f.msbJustified = shift > 0;
    return f;
}

void PutWord(uint8_t* d, int bytes, int64_t v) { for (int i = 0; i < bytes; ++i) d[i] = uint8_t((uint64_t(v) >> (8 * i)) & 0xFF); }

// Flags seen when one frame of left-channel `code` (an n-bit signed code, container-justified per the format) is tapped.
uint8_t FlagsOfCode(const L::TapFormat& f, int64_t code) {
    World w; w.ring->SetClockForTest(&Clock);
    w.prod.reset(new L::Producer(*w.ring)); EXPECT_TRUE(w.prod->Open(f)); w.Arm();
    const int bytes = f.containerBytes();
    int64_t container = f.msbJustified ? code * (int64_t(1) << (bytes * 8 - f.depthBits)) : code;
    std::vector<uint8_t> fr(size_t(24) * 2 * bytes, 0);
    PutWord(&fr[size_t(1) * 2 * bytes], bytes, container);   // frame 1, left
    w.prod->Tap(fr.data(), 24, 0);
    Poll p = w.Next();
    uint8_t fl = 0; for (int i = 0; i < p.n; ++i) fl |= p.EFlags(i);
    return fl & 0x0F;
}

}  // namespace

/**
 * TA1 (what tested): the USB TapFormat derivation as a pure function of (pipeline domain, subslot, encoded shift) for the seven
 *   payloads: (0,4,+8) 24-in-32 MSB -> S32 n=24 msb; (0,4,-24) 24-in-32 LSB -> S32 n=24 lsb; (0,4,+16) 16-in-32 -> S32 n=16 msb; (0,3,+8)
 *   16-in-24 -> S24 n=16 msb; (0,4,0) full container -> S32 n=32; (1,*,*) -> DoP; (2,*,*) -> native. Asserts the derived kind, depth and
 *   justification, and that the resulting Producer flags EXACTLY the full-scale codes at n: +(2^(n-1)-1) and -2^(n-1) flag, one code
 *   below each does not (container words built by hand: MSB code<<(C-n), LSB the sign-extended code).
 * TA2 (user-observable): on USB the full-scale ring lights at exactly 0 dBFS of the file's real depth, for every payload the transport
 *   uses.
 * TA3 (semantics): full scale exactly (n is the effective depth, not the container width); USB
 *   keyed on the open's payload format. The rule is written here from the gain stage's documented shift encoding and is cross-
 *   checked against the production function text by LuminousUsbSourceStructureTest (JVM) .
 */
TEST(LuminousUsbTap, TapFormatDerivation_AndExactFullScale_ForEveryPayload) {
    struct C { int domain, subslot, shift; L::SampleKind kind; int depth; bool msb; };
    const C cases[] = {
        {0, 4, 8, L::kS32, 24, true}, {0, 4, -24, L::kS32, 24, false}, {0, 4, 16, L::kS32, 16, true},
        {0, 3, 8, L::kS24Packed, 16, true}, {0, 4, 0, L::kS32, 32, false}, {0, 2, 0, L::kS16, 16, false}, {0, 3, 0, L::kS24Packed, 24, false},
    };
    for (const C& c : cases) {
        SCOPED_TRACE("subslot " + std::to_string(c.subslot) + " shift " + std::to_string(c.shift));
        L::TapFormat f = DeriveUsbTapFormat(c.domain, c.subslot, c.shift);
        EXPECT_EQ(f.kind, c.kind); EXPECT_EQ(f.depthBits, c.depth);
        if (c.shift != 0) EXPECT_EQ(f.msbJustified, c.msb);
        const int64_t pos = (int64_t(1) << (c.depth - 1)) - 1, neg = -(int64_t(1) << (c.depth - 1));
        EXPECT_NE(FlagsOfCode(f, pos) & (L::kFsPosL), 0) << "+FS must flag";
        EXPECT_NE(FlagsOfCode(f, neg) & (L::kFsNegL), 0) << "-FS must flag";
        EXPECT_EQ(FlagsOfCode(f, pos - 1), 0) << "one code below +FS must not flag";
        EXPECT_EQ(FlagsOfCode(f, neg + 1), 0) << "one code above -FS must not flag";
    }
    EXPECT_EQ(DeriveUsbTapFormat(1, 3, 0).kind, L::kDsdDop);
    EXPECT_EQ(DeriveUsbTapFormat(2, 4, 0).kind, L::kDsdNative);
}

// ===========================================================================================================
// (d) WIRE placement.
// ===========================================================================================================

/**
 * TA1 (what tested): WIRE publishes through the DIRECT path, `PublishPresentation(kPresentationWire, playing, heard, at)` (the USB worker's
 *   `LumUsbPublishWire`; the placement latch is not involved). Publishes (frame 4410, at 2 s, playing) on a DSD64 native producer (88200 words/s,
 *   so 4410 words = 50 ms): the copy-out header carries kind 3, valid, heard 4410, at 2e9, playing 1, sps 88200, route USB. A second publish
 *   with playing = false keeps kind 3 (a pause is WIRE, never HEAD or TIMESTAMP) and the new position. A publish with a LOWER frame is simply
 *   the last record (no latch floor exists on this path: the reader's clock is what holds, tested in the clock suite).
 * TA2 (user-observable): the USB stage is placed by the wire position and holds while paused.
 * TA3 (semantics): the USB wire cursor (the existing one, published at most every 20 ms, lease gated);
 *   Producer::PublishPresentation. These tests drive the direct path.
 */
TEST(LuminousWire, WirePublishesThroughTheDirectPath_HeaderCarriesKind3_PauseKeepsWire) {
    World w; ASSERT_TRUE(w.Open(L::kDsdNative, 88200)); w.Arm();
    w.prod->PublishPresentation(L::kPresentationWire, true, 4410, 2 * kSec);
    Poll a = w.Next();
    EXPECT_EQ(a.kind, 3); EXPECT_EQ(a.valid, 1); EXPECT_EQ(a.heard, 4410u); EXPECT_EQ(a.atNs, uint64_t(2 * kSec)); EXPECT_EQ(a.playing, 1);
    EXPECT_NE(a.flags & L::kCopyPresentationValid, 0u);
    w.prod->PublishPresentation(L::kPresentationWire, false, 4410, 3 * kSec);
    Poll b = w.Next();
    EXPECT_EQ(b.kind, 3); EXPECT_EQ(b.playing, 0); EXPECT_EQ(b.heard, 4410u); EXPECT_EQ(b.atNs, uint64_t(3 * kSec));
    w.prod->PublishPresentation(L::kPresentationWire, true, 100, 4 * kSec);
    Poll c = w.Next();
    EXPECT_EQ(c.kind, 3); EXPECT_EQ(c.heard, 100u);
}

/**
 * TA1 (what tested): the WIRE record is bound to its epoch. After a valid WIRE publish, the reservoir flush (an epoch bump) makes the record
 *   invalid (PRES_VALID clear; the raw presentation epoch still names the old epoch) until the worker's next publish, which is valid again with
 *   kind 3 and the new epoch.
 * TA2 (user-observable): after a seek on USB the stage is never placed by the pre-seek wire position, and is re-placed at the next publish.
 * TA3 (semantics): a presentation of a finished epoch places nothing; the flush is the USB epoch.
 */
TEST(LuminousWire, TheWireRecordIsStaleAfterAFlush_AndValidAfterTheNextPublish) {
    World w; ASSERT_TRUE(w.Open(L::kDsdNative, 88200)); w.Arm();
    w.prod->PublishPresentation(L::kPresentationWire, true, 5000, 2 * kSec);
    Poll a = w.Next();
    ASSERT_EQ(a.valid, 1);
    w.prod->BumpEpoch();
    Poll b = w.Next();
    EXPECT_EQ(b.valid, 0); EXPECT_EQ(b.flags & L::kCopyPresentationValid, 0u); EXPECT_EQ(b.presEpoch, a.epoch); EXPECT_GT(b.epoch, a.epoch);
    w.prod->PublishPresentation(L::kPresentationWire, true, 5100, 2'100'000'000);
    Poll c = w.Next();
    EXPECT_EQ(c.valid, 1); EXPECT_EQ(c.kind, 3); EXPECT_EQ(c.presEpoch, c.epoch); EXPECT_EQ(c.heard, 5100u);
}

// ===========================================================================================================
// (A2) The fixed-time density window.
// ===========================================================================================================

/**
 * TA1 (what tested): `Producer::DsdWindowWords` and `Open` for the window rule W = 32 * (bitRate / dsd64Rate) / bitsPerWord. 44.1k family
 *   (bitRate = words/s * bits): native 88200/176400/352800/705600 Hz give W 1/2/4/8 (DSD64/128/256/512); DoP 176400..1411200 give 2/4/8/16; byte
 *   352800..2822400 give 4/8/16/32. 48k family: native 96000/192000/384000 give 1/2/4, DoP 192000 gives 2, byte 384000 gives 4. DSD1024 native
 *   (1,411,200 words/s) gives 16. Every one of these opens.
 * TA2 (user-observable): every DSD rate the DAC list can offer is drawn on the same ~11-window-per-point time scale.
 * TA3 (semantics): the ring's DSD density contract; no hi-res looks finer. Hand values: bitRate/2.8224M is 2^k, 32*2^k/bits.
 */
TEST(LuminousDsdWindow, TheWindowWordsFollowTheFixedTimeRule_AndEveryFamilyRateOpens) {
    struct C { L::SampleKind k; uint32_t rate; int W; };
    const C cases[] = {
        {L::kDsdNative, 88200, 1}, {L::kDsdNative, 176400, 2}, {L::kDsdNative, 352800, 4}, {L::kDsdNative, 705600, 8},
        {L::kDsdDop, 176400, 2}, {L::kDsdDop, 352800, 4}, {L::kDsdDop, 705600, 8}, {L::kDsdDop, 1411200, 16},
        {L::kDsdByte, 352800, 4}, {L::kDsdByte, 705600, 8}, {L::kDsdByte, 1411200, 16}, {L::kDsdByte, 2822400, 32},
        {L::kDsdNative, 96000, 1}, {L::kDsdNative, 192000, 2}, {L::kDsdNative, 384000, 4}, {L::kDsdDop, 192000, 2}, {L::kDsdByte, 384000, 4},
        {L::kDsdNative, 1411200, 16},
    };
    for (const C& c : cases) {
        SCOPED_TRACE(std::string(KName(c.k)) + "@" + std::to_string(c.rate));
        L::TapFormat f; f.route = L::kRouteUsb; f.kind = c.k; f.channels = 2; f.sampleRate = c.rate;
        EXPECT_EQ(L::Producer::DsdWindowWords(f), c.W);
        World w; EXPECT_TRUE(w.Open(c.k, c.rate));
    }
}

/**
 * TA1 (what tested): a rate that is not a power-of-two multiple of a family DSD64 rate REFUSES Open (never approximated). Native 44100 (1.4112M
 *   bits/s, below DSD64), 264600 (3 x DSD64), 300000, 96000*3 = 288000 (3 x the 48k family), byte 300000, DoP 100000 and sample rate 0 all
 *   return false and the producer holds no token; a refused producer's Tap writes nothing.
 * TA2 (user-observable): an unrecognised DSD stream draws nothing rather than a wrong-scale picture.
 * TA3 (semantics): a bit rate that is not a power-of-two multiple of a family DSD64 rate REFUSES the tap.
 */
TEST(LuminousDsdWindow, ANonFamilyRateRefusesOpen_AndTheRefusedProducerWritesNothing) {
    struct C { L::SampleKind k; uint32_t rate; };
    const C cases[] = {{L::kDsdNative, 44100}, {L::kDsdNative, 264600}, {L::kDsdNative, 300000}, {L::kDsdNative, 288000},
                       {L::kDsdByte, 300000}, {L::kDsdDop, 100000}};
    for (const C& c : cases) {
        SCOPED_TRACE(std::string(KName(c.k)) + "@" + std::to_string(c.rate));
        World w; w.Arm();
        w.prod.reset(new L::Producer(*w.ring));
        L::TapFormat f; f.route = L::kRouteUsb; f.kind = c.k; f.channels = 2; f.sampleRate = c.rate;
        EXPECT_FALSE(w.prod->Open(f));
        EXPECT_FALSE(w.prod->IsOpen());
        const uint64_t h0 = w.ring->Head();
        FeedKind(*w.prod, c.k, 0, 400, [](int64_t, int) { return 0xFFFFFFFFu; });
        EXPECT_EQ(w.ring->Head(), h0);
    }
    World w; w.Arm();
    EXPECT_FALSE(w.Open(L::kDsdNative, 0));
}

/**
 * TA1 (what tested): windows tile the stamp domain from 0 and a MID-WINDOW start voids that window. Native DSD128 (176400 words/s, W = 2): words
 *   0..29 are tapped (aligned), then a forward gap to cursor 45 (odd: the middle of window 22 = words 44,45) and words 45..90 of all-ones. Window 22
 *   is voided (only its second word is present) and closes at word 45 inside point 2 [44,66). Asserts the point stamped 45 (the gap resumed
 *   mid-grid) has PARTIAL set and its closed good windows are 23..32 (closing at words 47..65): count 10, span 20, not 22; and the value is +1.
 *   A fresh stream started at an ODD cursor (3) likewise leaves its first window out: the first point's count excludes window 1.
 * TA2 (user-observable): a seek or a gap that lands inside a density window never draws a half-window as a full one.
 * TA3 (semantics): windows tile the stamp domain from 0; a mid-window start voids that window; the gap contract.
 */
TEST(LuminousDsdWindow, AMidWindowStartVoidsThatWindow) {
    World w; ASSERT_TRUE(w.Open(L::kDsdNative, 176400)); w.Arm();
    WordFn ones = [](int64_t, int) { return 0xFFFFFFFFu; };
    FeedKind(*w.prod, L::kDsdNative, 0, 30, ones);
    FeedKind(*w.prod, L::kDsdNative, 45, 46, ones);
    Poll p = w.Next();
    int found = -1;
    for (int i = 0; i < p.n; ++i) if (p.Stamp(i) == 45) found = i;
    ASSERT_GE(found, 0) << "the point that resumed at cursor 45";
    EXPECT_NE(p.EFlags(found) & L::kEntryPartial, 0);
    EXPECT_EQ(p.Meta(found) & 0xFF, 10u);
    EXPECT_EQ(p.Span(found), 20u);
    EXPECT_FLOAT_EQ(p.F(found, L::entry::kMinL), 1.0f); EXPECT_FLOAT_EQ(p.F(found, L::entry::kMaxL), 1.0f);

    World v; ASSERT_TRUE(v.Open(L::kDsdNative, 176400)); v.Arm();
    FeedKind(*v.prod, L::kDsdNative, 3, 40, ones);                 // starts mid-window 1 (words 2,3)
    Poll q = v.Next();
    ASSERT_GT(q.n, 0);
    EXPECT_EQ(q.Stamp(0), 3);
    // point 0 = [0,22): windows closing there are 1..10, but window 1 is voided (word 2 was never seen): 9 good windows
    EXPECT_EQ(q.Meta(0) & 0xFF, 9u);
    EXPECT_EQ(q.Span(0), 18u);
}

// ===========================================================================================================
// (c) Fixed-time equality across framings and rates.
// ===========================================================================================================

namespace {

// A DSD "musical" stream in blocks of constant density. Block b lasts `kBlockBits` bit-periods at the stream's DSD rate multiple m (DSD64 * m);
// its 32-bit pattern is blockPat[b], repeated. The SAME bit stream is packed three ways (see PackStream).
constexpr int kBlocks = 5;
const uint32_t kBlockPat[kBlocks] = {0x00000000u, 0xFFFFFFFFu, 0x0000FFFFu, 0x000000FFu, 0xFFFFFF00u};   // x = -1, +1, 0, -0.5, +0.5
const double kBlockX[kBlocks] = {-1.0, 1.0, 0.0, -0.5, 0.5};

// Words of the stream in framing `k` (32-bit groups: native 1 word, DoP 2 words (lo16, hi16), byte 4 words (b0..b3)).
// `groupsPerBlock` = number of 32-bit groups per block.
void FeedStream(L::Producer& p, L::SampleKind k, int groupsPerBlock) {
    const int per = k == L::kDsdNative ? 1 : (k == L::kDsdDop ? 2 : 4);
    int64_t word = 0;
    for (int b = 0; b < kBlocks; ++b) {
        const uint32_t pat = kBlockPat[b];
        const int64_t words = int64_t(groupsPerBlock) * per;
        WordFn wf = [&](int64_t i, int) -> uint32_t {
            const int sub = int(i % per);
            if (k == L::kDsdNative) return pat;
            if (k == L::kDsdDop) return sub == 0 ? (pat & 0xFFFFu) : (pat >> 16);
            return (pat >> (8 * sub)) & 0xFFu;
        };
        // feed in 1000-word chunks so the producer's carry across Tap calls is exercised
        for (int64_t i = 0; i < words; i += 1000) {
            const int n = int(std::min<int64_t>(1000, words - i));
            FeedKind(p, k, word + i, n, [&](int64_t f, int ch) { return wf(f - word, ch); });
        }
        word += words;
    }
}

}  // namespace

/**
 * TA1 (what tested): the SAME bit stream presented as native, DoP and byte words at the same DSD rate gives the same picture. Five 4.08 ms
 *   blocks (11520 bit-periods at DSD64 = 360 32-bit groups; 4x that at DSD256) of constant density (x = -1, +1, 0, -0.5, +0.5 from the 32-bit patterns
 *   0x00000000, 0xFFFFFFFF, 0x0000FFFF, 0x000000FF, 0xFFFFFF00, repeated; DoP words are the two 16-bit halves, byte words the four bytes). For
 *   each framing (DSD64: 88200 / 176400 / 352800 words/s) every point lying wholly inside a block (0.3 ms away from the block edges) reads
 *   min = max = the block's x on both channels, sumSq/span = x^2, and its window count is 11 or 12 with its time span (windows * 11.34 us) within one
 *   window of 125 us. The three framings' interior points are asserted equal to each other (min, max, sumSq/span, window count within 1).
 *   The same is repeated at DSD256 (native 352800, DoP 705600, byte 1411200 words/s): the envelope values are identical to DSD64 and the window count
 *   per point is again 11 or 12.
 * TA2 (user-observable): a DSD file looks the same whether the transport carries it as native words, DoP or bytes, and the same music at DSD64 and
 *   DSD256 draws the same envelope: higher rates are not drawn finer.
 * TA3 (semantics): no hi-res looks finer (a fixed-time density window: 32 bit-periods at the DSD64 rate).
 */
TEST(LuminousDsdWindow, TheSameBitStreamDrawsTheSamePicture_InEveryFramingAndAtDsd64And256) {
    struct R { int mult; uint32_t nat, dop, byt; };
    const R rates[] = {{1, 88200, 176400, 352800}, {4, 352800, 705600, 1411200}};
    for (const R& r : rates) {
        const int groupsPerBlock = 360 * r.mult;
        struct Pt { float mn, mx; double msq; int windows; double us; };
        std::vector<Pt> perFraming[3];
        const L::SampleKind kinds[3] = {L::kDsdNative, L::kDsdDop, L::kDsdByte};
        const uint32_t rate[3] = {r.nat, r.dop, r.byt};
        for (int f = 0; f < 3; ++f) {
            SCOPED_TRACE(std::string(KName(kinds[f])) + " mult " + std::to_string(r.mult));
            World w; ASSERT_TRUE(w.Open(kinds[f], rate[f])); w.Arm();
            FeedStream(*w.prod, kinds[f], groupsPerBlock);
            Poll p = w.Next();
            ASSERT_GT(p.n, 100);
            const double blockUs = 11520.0 / 2.8224;                        // 4081.6 us per block (any rate: the time is fixed)
            for (int i = 0; i < p.n; ++i) {
                const double t0 = double(p.Stamp(i)) / rate[f] * 1e6, t1 = t0 + double(p.Span(i)) / rate[f] * 1e6;
                const int b = int(t0 / blockUs);
                if (b >= kBlocks) continue;
                const double bs = b * blockUs, be = (b + 1) * blockUs;
                if (t0 < bs + 300 || t1 > be - 300) continue;               // interior points only
                const int windows = int(p.Meta(i) & 0xFF);
                const double winUs = 32.0 / 2.8224;
                EXPECT_GE(windows, 11); EXPECT_LE(windows, 12);
                EXPECT_NEAR(windows * winUs, 125.0, winUs) << "span in time";
                EXPECT_FLOAT_EQ(p.F(i, L::entry::kMinL), float(kBlockX[b])); EXPECT_FLOAT_EQ(p.F(i, L::entry::kMaxL), float(kBlockX[b]));
                EXPECT_FLOAT_EQ(p.F(i, L::entry::kMinR), float(kBlockX[b])); EXPECT_FLOAT_EQ(p.F(i, L::entry::kMaxR), float(kBlockX[b]));
                EXPECT_NEAR(p.F(i, L::entry::kSumSqL) / p.Span(i), kBlockX[b] * kBlockX[b], 1e-5);
                perFraming[f].push_back({p.F(i, L::entry::kMinL), p.F(i, L::entry::kMaxL), p.F(i, L::entry::kSumSqL) / p.Span(i), windows, windows * winUs});
            }
            EXPECT_GT(perFraming[f].size(), 100u) << "interior points per framing";
        }
        // equality across framings: the interior envelope, block by block (the same sequence of (min, max, mean square))
        auto distinct = [](const std::vector<Pt>& v) { std::vector<std::pair<float, float>> d; for (const Pt& x : v) if (d.empty() || d.back() != std::make_pair(x.mn, x.mx)) d.push_back({x.mn, x.mx}); return d; };
        EXPECT_EQ(distinct(perFraming[0]), distinct(perFraming[1]));
        EXPECT_EQ(distinct(perFraming[0]), distinct(perFraming[2]));
    }
}

// ===========================================================================================================
// (e) The 1-2-1 drawn value, the history's reset rule, brightness, and a REAL modulated stream.
// ===========================================================================================================

namespace {

// A second-order delta-sigma modulator (Boser-Wooley coefficients 0.5/0.5), one bit per step, written here (no production code reused).
std::vector<uint8_t> ModulateSine(int64_t nBits, double bitRate, double hz, double amp) {
    std::vector<uint8_t> bits(static_cast<size_t>(nBits));
    double x1 = 0, x2 = 0;
    const double kTwoPi = 6.283185307179586;
    for (int64_t i = 0; i < nBits; ++i) {
        const double u = amp * std::sin(kTwoPi * hz * double(i) / bitRate);
        const double v = x2 >= 0 ? 1.0 : -1.0;
        x1 += 0.5 * (u - v);
        x2 += 0.5 * (x1 - v);
        bits[size_t(i)] = v > 0 ? 1 : 0;
    }
    return bits;
}

// The data word of `bitsPerWord` stream bits starting at bit index f * bitsPerWord (bit order is irrelevant to a popcount).
uint32_t PackWord(const std::vector<uint8_t>& bits, int64_t f, int bitsPerWord) {
    uint32_t v = 0;
    for (int b = 0; b < bitsPerWord; ++b) v |= uint32_t(bits[size_t(f * bitsPerWord + b)]) << b;
    return v;
}

// The reference formula: per-window densities (good windows) -> drawn values. Edge clamp: a missing predecessor takes the earliest window.
std::vector<double> Weighted(const std::vector<double>& w) {
    std::vector<double> d(w.size());
    for (size_t m = 0; m < w.size(); ++m) {
        const size_t a = m >= 2 ? m - 2 : 0, b = m >= 1 ? m - 1 : 0;
        d[m] = (w[a] + 2 * w[b] + w[m]) / 4.0;
    }
    return d;
}

uint32_t ZeroCrossSum(const Poll& p) { uint32_t s = 0; for (int i = 0; i < p.n; ++i) s += p.W(i, L::entry::kZeroCross); return s; }

}  // namespace

/**
 * TA1 (what tested): constant density draws exactly 2p - 1 (the 1-2-1 weighting of equal values is the value). For every
 *   framing and EVERY popcount 0..bits of the word (L carries `pop` ones, R carries bits - pop), the stream is constant, so every point's
 *   min = max = 2*pop/bits - 1 on L and 2*(bits-pop)/bits - 1 on R, exactly (EXPECT_FLOAT_EQ), and the sums are span * x^2. The mid is the
 *   same constant, so no crossing is ever counted.
 * TA2 (user-observable): a steady tone density draws a flat line at its true level, not a ripple; the weighting adds no level error.
 * TA3 (semantics): the 1-2-1 weighting of equal values is the value; the edge clamp makes even the first windows exact.
 */
TEST(LuminousDsd, ConstantDensityDrawsExactlyTwoPMinusOne_EveryPopcount_EveryFraming) {
    for (L::SampleKind k : kKinds) {
        const int bits = Bits(k);
        for (int pop = 0; pop <= bits; ++pop) {
            SCOPED_TRACE(std::string(KName(k)) + " pop " + std::to_string(pop));
            const uint32_t lo = pop == 32 ? 0xFFFFFFFFu : ((1u << pop) - 1u);
            const uint32_t hiR = (pop == bits) ? 0u : (Mask(k) & ~lo);   // R carries the other (bits - pop) ones
            World w; ASSERT_TRUE(w.Open(k, Rate(k))); w.Arm();
            FeedKind(*w.prod, k, 0, 800, [&](int64_t, int ch) { return ch == 0 ? lo : hiR; });
            Poll p = w.Next();
            ASSERT_GT(p.n, 10);
            const double xl = 2.0 * pop / bits - 1.0, xr = 2.0 * (bits - pop) / bits - 1.0;
            for (int i = 0; i < p.n; ++i) {
                EXPECT_FLOAT_EQ(p.F(i, L::entry::kMinL), float(xl)); EXPECT_FLOAT_EQ(p.F(i, L::entry::kMaxL), float(xl));
                EXPECT_FLOAT_EQ(p.F(i, L::entry::kMinR), float(xr)); EXPECT_FLOAT_EQ(p.F(i, L::entry::kMaxR), float(xr));
                EXPECT_NEAR(p.F(i, L::entry::kSumSqL), xl * xl * p.Span(i), 1e-4);
            }
        }
    }
}

/**
 * TA1 (what tested): the edge clamp, isolated by the point grid. Native DSD64 (window = 1 word, points [0,11), [11,22), ... in words,
 *   stamps floor(k*11.025)); the stream STARTS at cursor 10, so the history is empty at word 10: window 10 is the first window (draws w0
 *   itself) and sits ALONE in its point [10,11); window 11 is the second and opens point [11,22). Window values: w10 = +1 (all ones),
 *   w11 = 0 (16 ones) and every later window 0. Drawn: d10 = w10 = +1; d11 = (w10 + 2 w10 + w11)/4 = 0.75; d12 = (w10 + 2 w11 + w12)/4 = 0.25;
 *   then 0. Asserts the point stamped 10 has min = max = +1 exactly, and the point stamped 11 has max = 0.75 exactly and min = 0.
 * TA2 (user-observable): after a seek or a start the first drawn windows are neither dimmed (zero-padded) nor invented: they are the edge.
 * TA3 (semantics): edge clamp "first window draws w0, second (3 w0 + w1)/4, then the full form", mirroring the ribbon FIR's max(0,k-2).
 */
TEST(LuminousDsd, EdgeClamp_FirstWindowDrawsItself_SecondDrawsThreeW0PlusW1Over4) {
    World w; ASSERT_TRUE(w.Open(L::kDsdNative, 88200)); w.Arm();
    FeedKind(*w.prod, L::kDsdNative, 10, 100, [](int64_t f, int) { return f == 10 ? 0xFFFFFFFFu : 0x0000FFFFu; });
    Poll p = w.Next();
    ASSERT_GT(p.n, 3);
    int seen = 0;
    for (int i = 0; i < p.n; ++i) {
        if (p.Stamp(i) == 10) {
            ++seen;
            EXPECT_FLOAT_EQ(p.F(i, L::entry::kMinL), 1.0f); EXPECT_FLOAT_EQ(p.F(i, L::entry::kMaxL), 1.0f);
            EXPECT_FLOAT_EQ(p.F(i, L::entry::kMinR), 1.0f); EXPECT_FLOAT_EQ(p.F(i, L::entry::kMaxR), 1.0f);
        } else if (p.Stamp(i) == 11) {
            ++seen;
            EXPECT_FLOAT_EQ(p.F(i, L::entry::kMaxL), 0.75f); EXPECT_FLOAT_EQ(p.F(i, L::entry::kMinL), 0.0f);
        }
    }
    EXPECT_EQ(seen, 2) << "points stamped 10 and 11 must both exist";
}

/**
 * TA1 (what tested): the drawn value equals the spec oracle for random streams at EVERY framing and at DSD64 and DSD128 (native 88.2k/176.4k
 *   words/s, DoP 176.4k/352.8k, byte 352.8k/705.6k): per-window density w[m] from the bit stream (a window is 32 bit-periods at DSD64, 64 at
 *   DSD128; W words), drawn d[m] = (w[m-2] + 2 w[m-1] + w[m]) / 4 with the edge clamp, and every point k's min/max over the windows closing in
 *   [b(k), b(k+1)) equals the oracle to 1e-6, on both channels. Also: windows per point unchanged (meta = floor(b(k+1)/W) - floor(b(k)/W)) and
 *   span = W * windows.
 * TA2 (user-observable): every framing and DSD rate draws the same envelope for the same bit stream: the one oracle, written on the bit
 *   stream alone, matches all six.
 * TA3 (semantics): the 1-2-1 drawn value; span = W * windows; the same analog signal at each rate and framing.
 */
TEST(LuminousDsd, DrawnValueIsTheOneTwoOneOracle_AtEveryFramingAndRate_WithCountsUnchanged) {
    struct C { L::SampleKind k; int q; };
    const C cases[] = {{L::kDsdNative, 1}, {L::kDsdNative, 2}, {L::kDsdDop, 1}, {L::kDsdDop, 2}, {L::kDsdByte, 1}, {L::kDsdByte, 2}};
    for (const C& c : cases) {
        SCOPED_TRACE(std::string(KName(c.k)) + " DSD" + std::to_string(64 * c.q));
        const int B = Bits(c.k), winBits = 32 * c.q, W = winBits / B;
        const uint32_t rate = Rate(c.k) * c.q;
        const int nWin = 600;
        const int64_t nWords = int64_t(nWin) * W;
        std::mt19937_64 rng(42u + uint64_t(c.q) * 7 + uint64_t(c.k));
        std::vector<uint8_t> bits[2];
        for (int ch = 0; ch < 2; ++ch) { bits[ch].resize(size_t(nWords) * B); for (auto& b : bits[ch]) b = uint8_t(rng() & 1); }
        World w; ASSERT_TRUE(w.Open(c.k, rate)); w.Arm();
        FeedKind(*w.prod, c.k, 0, int(nWords), [&](int64_t f, int ch) { return PackWord(bits[ch], f, B); });
        Poll p = w.Next();
        ASSERT_GT(p.n, 40);
        std::vector<double> d[2];
        for (int ch = 0; ch < 2; ++ch) {
            std::vector<double> wd(nWin);
            for (int m = 0; m < nWin; ++m) { int pop = 0; for (int b = 0; b < winBits; ++b) pop += bits[ch][size_t(m) * winBits + b]; wd[m] = 2.0 * pop / winBits - 1.0; }
            d[ch] = Weighted(wd);
        }
        auto bnd = [&](int64_t k) { return (k * int64_t(rate) * 125) / 1000000; };
        for (int i = 0; i < p.n; ++i) {
            const int64_t m0 = bnd(i) / W, m1 = bnd(i + 1) / W;
            ASSERT_LE(m1, nWin);
            EXPECT_EQ(int64_t(p.Meta(i) & 0xFF), m1 - m0) << "window count unchanged, point " << i;
            EXPECT_EQ(int64_t(p.Span(i)), (m1 - m0) * W) << "span unchanged, point " << i;
            for (int ch = 0; ch < 2; ++ch) {
                double mn = 9, mx = -9;
                for (int64_t m = m0; m < m1; ++m) { mn = std::min(mn, d[ch][size_t(m)]); mx = std::max(mx, d[ch][size_t(m)]); }
                EXPECT_NEAR(p.F(i, ch == 0 ? L::entry::kMinL : L::entry::kMinR), mn, 1e-6) << "point " << i << " ch " << ch;
                EXPECT_NEAR(p.F(i, ch == 0 ? L::entry::kMaxL : L::entry::kMaxR), mx, 1e-6) << "point " << i << " ch " << ch;
            }
        }
    }
}

/**
 * TA1 (what tested): a REAL delta-sigma modulated stream (a 2nd-order modulator written in the test; amplitude 0.5, a 3 kHz sine, both channels
 *   the same stream, 40 ms) at DSD64 and DSD128, in all three framings. Asserts, per case: (1) the drawn envelope tracks the sine: for every point
 *   after the first three (the modulator's start-up), the analog value at the point's centre lies within [min - 0.1, max + 0.1] of the point,
 *   and the global peak of the maxima is 0.5 +/- 0.1 and of the minima -0.5 +/- 0.1; (2) the drawn heights are many more than the 17 a single
 *   32-bit window can give over this range: at least 25 distinct values among the points' min and max; (3) the zero-crossing count is nonzero and
 *   plausible: the sine crosses 2 * 3000 * 0.04 = 240 times; a deliberately tolerant band 50% to 125% (120..300) is pinned. The native weighted
 *   reading measures 239 of the 240 on this clean sine in every case (native, DoP and byte at DSD64 and DSD128; see the brightness-unit test
 *   below, which pins that to 2987.5 Hz).
 * TA2 (user-observable): a real DSD track draws its true waveform, finely stepped, and its colour sees its true pitch.
 * TA3 (semantics): a real modulated stream belongs in the proof; steps; crossings counted on the weighted value;
 *   the same analog signal at each rate and framing.
 */
TEST(LuminousDsd, RealModulatedSine_EnvelopeTracks_ManyHeights_PlausibleCrossings_AtDsd64AndDsd128) {
    struct C { L::SampleKind k; int q; };
    const C cases[] = {{L::kDsdNative, 1}, {L::kDsdNative, 2}, {L::kDsdDop, 1}, {L::kDsdDop, 2}, {L::kDsdByte, 1}, {L::kDsdByte, 2}};
    const double kHz = 3000.0, kAmp = 0.5;
    for (const C& c : cases) {
        SCOPED_TRACE(std::string(KName(c.k)) + " DSD" + std::to_string(64 * c.q));
        const int B = Bits(c.k), winBits = 32 * c.q, W = winBits / B;
        const uint32_t rate = Rate(c.k) * c.q;
        const double bitRate = 2822400.0 * c.q;
        const int nWin = 3528;                                          // 40 ms of windows (88200 per second)
        const int64_t nWords = int64_t(nWin) * W;
        const std::vector<uint8_t> bits = ModulateSine(nWords * B, bitRate, kHz, kAmp);
        World w; ASSERT_TRUE(w.Open(c.k, rate)); w.Arm();
        FeedKind(*w.prod, c.k, 0, int(nWords), [&](int64_t f, int) { return PackWord(bits, f, B); });
        Poll p = w.Next();
        ASSERT_GT(p.n, 300);
        std::vector<float> heights;
        float peak = -9, trough = 9;
        for (int i = 0; i < p.n; ++i) {
            const float mn = p.F(i, L::entry::kMinL), mx = p.F(i, L::entry::kMaxL);
            heights.push_back(mn); heights.push_back(mx);
            peak = std::max(peak, mx); trough = std::min(trough, mn);
            if (i >= 3) {
                const double tc = (i + 0.5) * 125e-6;
                const double s = kAmp * std::sin(6.283185307179586 * kHz * tc);
                EXPECT_GE(s, mn - 0.1) << "point " << i; EXPECT_LE(s, mx + 0.1) << "point " << i;
            }
        }
        EXPECT_NEAR(peak, 0.5f, 0.1f); EXPECT_NEAR(trough, -0.5f, 0.1f);
        std::sort(heights.begin(), heights.end());
        const size_t distinct = size_t(std::unique(heights.begin(), heights.end()) - heights.begin());
        EXPECT_GE(distinct, 25u) << "more than the 17 heights one window can draw over this range";
        const uint32_t zc = ZeroCrossSum(p);
        EXPECT_GE(zc, 120u); EXPECT_LE(zc, 300u);
    }
}

/**
 * TA1 (what tested): the brightness UNIT, joined natively through the ring's PUBLISHED fields. The same real modulated 3 kHz sine as above
 *   (amplitude 0.5, 40 ms, both channels) at DSD64 and DSD128 in native, DoP and byte framing. After the feed the producer publishes a
 *   presentation (as the USB worker does) and the test polls the copy exactly as the Kotlin reader does: it sums each entry's kZeroCross word
 *   and its kSpanFrames word (the reader's zeroCrossAt / framesAt) and takes the published kPresSps (its stampsPerSecond). The reader's
 *   formula is applied unchanged and the resulting frequency is asserted (1) equal across the three framings of one rate within 1%, (2) equal
 *   between DSD64 and DSD128 within 1%, and (3) inside 2850..3150 Hz (3 kHz +/- 5%). Band derivation: this stream's measured counts are 239
 *   zero crossings over 40 ms (the true 240) in every one of the six cases, and span-frames sums of exactly nWords (3528 / 7056 / 14112 /
 *   28224), so the formula gives 0.5 * 239/nWords * sps = 2987.5 Hz in all six (0.4% low); the band is that value with a 5% margin. A unit
 *   error is far outside it (counting bits not words, or a stamp rate off by the framing, is a factor of 2 to 32). The older test's 120..300
 *   count band is loose by design; this one pins the unit. Also asserted: the published stamps per second equals the word rate (88200 /
 *   176400 / 352800 at DSD64, doubled at DSD128), and the span-frames sum is in words (within 5% of the stream's word count).
 *   MIRRORS the brightness loop in LuminousLight's update: `val f = 0.5f * (zc.toFloat() / fr.toFloat()) * stampsPerSecond.toFloat()` with zc = sum of
 *   history.zeroCrossAt(idx) and fr = sum of history.framesAt(idx) over the visible points. A change there
 *   must be mirrored here by review.
 * TA2 (user-observable): the colour of a DSD track reads its pitch in the same unit whatever the transport framing or DSD rate, so a 3 kHz
 *   tone does not drift in colour between native, DoP and byte, nor between DSD64 and DSD128.
 * TA3 (semantics): DSD crossings per word times words per second is a rate; a sine of f crosses zero 2f per second.
 *   UNJOINED: the Kotlin arithmetic itself (float widening, the log-centroid mapping, the visible-point window) is not run here; the JVM tests
 *   own it. This test pins the native half of the join: the published fields and the unit they carry.
 */
TEST(LuminousDsd, BrightnessUnit_ThePublishedFieldsGiveTheSameFrequency_AtEveryFramingAndRate) {
    struct C { L::SampleKind k; int q; };
    const C cases[] = {{L::kDsdNative, 1}, {L::kDsdDop, 1}, {L::kDsdByte, 1}, {L::kDsdNative, 2}, {L::kDsdDop, 2}, {L::kDsdByte, 2}};
    double f[6];
    for (int ci = 0; ci < 6; ++ci) {
        const C& c = cases[ci];
        SCOPED_TRACE(std::string(KName(c.k)) + " DSD" + std::to_string(64 * c.q));
        const int B = Bits(c.k), winBits = 32 * c.q, W = winBits / B;
        const uint32_t rate = Rate(c.k) * c.q;
        const int nWin = 3528;
        const int64_t nWords = int64_t(nWin) * W;
        const std::vector<uint8_t> bits = ModulateSine(nWords * B, 2822400.0 * c.q, 3000.0, 0.5);
        World w; ASSERT_TRUE(w.Open(c.k, rate)); w.Arm();
        FeedKind(*w.prod, c.k, 0, int(nWords), [&](int64_t fr, int) { return PackWord(bits, fr, B); });
        Poll p = w.Next();
        ASSERT_GT(p.n, 300);
        w.prod->PublishPresentation(L::kPresentationWire, true, uint64_t(nWords), 2 * kSec);
        Poll head = DoPoll(*w.ring, w.seq);                       // the header as the reader gets it (no further entries)
        EXPECT_EQ(head.presSps, rate) << "the published stamps per second is the word rate";
        int64_t zc = 0, fr = 0;
        for (int i = 0; i < p.n; ++i) { zc += p.W(i, L::entry::kZeroCross); fr += p.Span(i); }
        EXPECT_GT(zc, 0); EXPECT_GT(fr, 0);
        EXPECT_NEAR(double(fr), double(nWords), double(nWords) * 0.05) << "span frames are words";
        f[ci] = 0.5 * (double(zc) / double(fr)) * double(head.presSps);   // the reader's formula (LuminousLight update, brightness loop: `val f = 0.5f * (zc / fr) * stampsPerSecond`)
        RecordProperty(std::string("hz_") + KName(c.k) + "_dsd" + std::to_string(64 * c.q), std::to_string(f[ci]));
        std::printf("brightness-unit %s DSD%d: zc=%lld fr=%lld sps=%u f=%.1f Hz\n", KName(c.k), 64 * c.q, (long long)zc, (long long)fr, head.presSps, f[ci]);
        EXPECT_GE(f[ci], 2850.0); EXPECT_LE(f[ci], 3150.0);
    }
    for (int base : {0, 3}) for (int j = 1; j < 3; ++j) EXPECT_NEAR(f[base + j], f[base], f[base] * 0.01) << "framings of one rate";
    EXPECT_NEAR(f[3], f[0], f[0] * 0.01) << "DSD128 vs DSD64";
}

/**
 * TA1 (what tested): the history is never mixed across a gap, a void or an epoch, and no crossing spans one. Each case is a
 *   stream of ALL-ONES words (x = +1) then ALL-ZEROS words (x = -1) on both channels: (a) native, a forward cursor gap (frames 0..99 ones, then
 *   frames 200..299 zeros; AlignWindow clears even when no window is voided, W = 1); (b) byte DSD64 (W = 4), a gap to cursor 802 (mid-window,
 *   so the straddling window is voided as well as the history cleared); (c) DoP, a gap to cursor 200 (even, so the marker phase stays valid);
 *   (d) DoP, a bad marker at frame 40 (a voided close: window 20 voided) with ones before and zeros from frame 40 on; (e) native, BumpEpoch between
 *   ones and zeros (ResetState). In each, once the history is cleared the zeros window draws exactly -1: NO point holds an intermediate value
 *   (every min/max is +1 or -1), and the sum of the zero-crossing words is 0 (the sign change +1 -> -1 spans the clear and must not count).
 *   The CONTROL (f): the same stream CONTIGUOUS (no gap) shows an intermediate value and exactly one crossing, proving the counter and the
 *   weighting are live.
 * TA2 (user-observable): a seek, a gap or a skipped window never paints a bridge or a spurious colour flick between unrelated content.
 * TA3 (semantics): reset rule (ResetState, AlignWindow, voided close); prevMidSign_ cleared with the history.
 */
TEST(LuminousDsd, NothingIsMixedOrCrossedAcrossAGap_AVoid_OrAnEpoch) {
    auto expectOnlyPlusMinusOne = [](const Poll& p, bool wantPlus, bool wantMinus) {
        bool plus = false, minus = false;
        for (int i = 0; i < p.n; ++i) {
            for (uint32_t wd : {L::entry::kMinL, L::entry::kMaxL, L::entry::kMinR, L::entry::kMaxR}) {
                const float v = p.F(i, wd);
                EXPECT_TRUE(v == 1.0f || v == -1.0f) << "point " << i << " word " << wd << " drew " << v;
                (v == 1.0f ? plus : minus) = true;
            }
        }
        EXPECT_EQ(plus, wantPlus); EXPECT_EQ(minus, wantMinus);
        EXPECT_EQ(ZeroCrossSum(p), 0u);
    };
    {   // (a) native gap
        SCOPED_TRACE("native gap");
        World w; ASSERT_TRUE(w.Open(L::kDsdNative, 88200)); w.Arm();
        FeedKind(*w.prod, L::kDsdNative, 0, 100, [](int64_t, int) { return 0xFFFFFFFFu; });
        FeedKind(*w.prod, L::kDsdNative, 200, 100, [](int64_t, int) { return 0u; });
        Poll p = w.Next(); ASSERT_GT(p.n, 10);
        expectOnlyPlusMinusOne(p, true, true);
    }
    {   // (b) byte gap into mid-window (voids a window)
        SCOPED_TRACE("byte gap to 802");
        World w; ASSERT_TRUE(w.Open(L::kDsdByte, 352800)); w.Arm();
        FeedKind(*w.prod, L::kDsdByte, 0, 400, [](int64_t, int) { return 0xFFu; });
        FeedKind(*w.prod, L::kDsdByte, 802, 400, [](int64_t, int) { return 0u; });
        Poll p = w.Next(); ASSERT_GT(p.n, 10);
        expectOnlyPlusMinusOne(p, true, true);
    }
    {   // (c) DoP gap to an even cursor
        SCOPED_TRACE("DoP gap to 200");
        World w; ASSERT_TRUE(w.Open(L::kDsdDop, 176400)); w.Arm();
        FeedKind(*w.prod, L::kDsdDop, 0, 100, [](int64_t, int) { return 0xFFFFu; });
        FeedKind(*w.prod, L::kDsdDop, 200, 100, [](int64_t, int) { return 0u; });
        Poll p = w.Next(); ASSERT_GT(p.n, 6);
        expectOnlyPlusMinusOne(p, true, true);
    }
    {   // (d) DoP voided close
        SCOPED_TRACE("DoP voided window");
        World w; ASSERT_TRUE(w.Open(L::kDsdDop, 176400)); w.Arm();
        MarkerFn m = [](int64_t f, int c) -> uint8_t { return f == 40 ? 0x77 : GoodMarker(f, c); };
        auto b = DopFrames(0, 200, [](int64_t f, int) { return f < 40 ? 0xFFFFu : 0u; }, m);
        w.prod->Tap(b.data(), 200, 0);
        Poll p = w.Next(); ASSERT_GT(p.n, 6);
        expectOnlyPlusMinusOne(p, true, true);
    }
    {   // (e) epoch
        SCOPED_TRACE("epoch");
        World w; ASSERT_TRUE(w.Open(L::kDsdNative, 88200)); w.Arm();
        FeedKind(*w.prod, L::kDsdNative, 0, 100, [](int64_t, int) { return 0xFFFFFFFFu; });
        w.Next();
        w.prod->BumpEpoch();
        FeedKind(*w.prod, L::kDsdNative, 100, 100, [](int64_t, int) { return 0u; });
        Poll p = w.Next(); ASSERT_GT(p.n, 5);
        expectOnlyPlusMinusOne(p, false, true);
    }
    {   // (f) control: contiguous
        SCOPED_TRACE("control");
        World w; ASSERT_TRUE(w.Open(L::kDsdNative, 88200)); w.Arm();
        FeedKind(*w.prod, L::kDsdNative, 0, 100, [](int64_t, int) { return 0xFFFFFFFFu; });
        FeedKind(*w.prod, L::kDsdNative, 100, 100, [](int64_t, int) { return 0u; });
        Poll p = w.Next(); ASSERT_GT(p.n, 10);
        bool straddle = false;   // a point holding the transition spans -1..+1 (no gap cut it); the weighted crossing is counted once
        for (int i = 0; i < p.n; ++i) if (p.F(i, L::entry::kMinL) == -1.0f && p.F(i, L::entry::kMaxL) == 1.0f) straddle = true;
        EXPECT_TRUE(straddle) << "the contiguous transition lives inside one point";
        EXPECT_EQ(ZeroCrossSum(p), 1u);
    }
}

/**
 * TA1 (what tested): DSD brightness input. A native stream whose window density alternates sign every 4 windows (pop 24 -> x = +0.5
 *   for 4 words, pop 8 -> x = -0.5 for 4 words), both channels: the weighted series crosses zero near each sign change, so over 500 words the
 *   crossing count is nonzero and close to 500/4 = 125 (band 100..130), and no full-scale flag is raised (flags 0x0F clear, count word 0).
 * TA2 (user-observable): a DSD track's colour follows its content; DSD never lights the clipping ring.
 * TA3 (semantics): Accumulate counts on the weighted value.
 */
TEST(LuminousDsd, WeightedValueDrivesTheCrossingCount_AndNoFullScaleFlagIsRaised) {
    World w; ASSERT_TRUE(w.Open(L::kDsdNative, 88200)); w.Arm();
    FeedKind(*w.prod, L::kDsdNative, 0, 500, [](int64_t f, int) { return ((f / 4) % 2 == 0) ? 0x00FFFFFFu : 0x000000FFu; });
    Poll p = w.Next(); ASSERT_GT(p.n, 20);
    const uint32_t zc = ZeroCrossSum(p);
    EXPECT_GE(zc, 100u); EXPECT_LE(zc, 130u);
    for (int i = 0; i < p.n; ++i) { EXPECT_EQ(p.EFlags(i) & 0x0F, 0); EXPECT_EQ(p.W(i, L::entry::kFullScaleCount), 0u); }
}
