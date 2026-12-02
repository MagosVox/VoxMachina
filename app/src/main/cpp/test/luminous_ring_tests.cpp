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

// luminous_ring_tests.cpp -- host gtests for the Luminous ring and reducer.
//
// Written against the ring's spec and the Test Attestation Charter. Every expected value below is derived from the spec and
// from arithmetic stated beside it, never from the implementation. The implementation is reached only through
// luminous_ring_adapter.h (a translation-only seam, bound in luminous_ring_binding.cpp).
//
// Conventions (adapter header): values normalised as code / 2^(n-1) at the effective depth n; Pt::stamp is the
// producer-domain frame index of the slice's first frame; side = (L - R) / 2.
//
// Tolerances, once:
//   * min/max: half an LSB of the effective depth (the oracle is exact in codes; a neighbouring code differs by one LSB).
//   * RMS: 1e-5 absolute on values in [0, 1] (the production reducer may accumulate in float32 over at most a few hundred
//     samples: relative error ~1e-7 per operation).
//   * Stamps: at most 1 frame from the ideal (see FixedSpan: a fractional accumulator is within one frame at every k; a
//     per-slice rounding drifts linearly, by 0.5 frame per slice at 44.1 kHz).

#include <gtest/gtest.h>

#include <algorithm>
#include <atomic>
#include <chrono>
#include <cmath>
#include <cstdint>
#include <cstring>
#include <functional>
#include <mutex>
#include <random>
#include <string>
#include <thread>
#include <vector>

#include "luminous_ring_adapter.h"

using lt::Fmt;
using lt::Pt;
using lt::Producer;
using lt::Reader;

namespace {

// ----- format arithmetic, from the spec and usb_iso_transport.cpp's justification table -----

struct FmtInfo { int bytesPerSample; int depth; };

FmtInfo Info(Fmt f) {
    switch (f) {
        case Fmt::S16:            return {2, 16};
        case Fmt::S24_3LE:        return {3, 24};
        case Fmt::S24_IN_32_MSB:  return {4, 24};
        case Fmt::S24_IN_32_LSB:  return {4, 24};
        case Fmt::S16_IN_S24_3LE: return {3, 16};
        case Fmt::S16_IN_32:      return {4, 16};
        case Fmt::F32:            return {4, 32};
    }
    return {0, 0};
}

int32_t PosFs(Fmt f) { return (int32_t)((int64_t(1) << (Info(f).depth - 1)) - 1); }
int32_t NegFs(Fmt f) { return (int32_t)(-(int64_t(1) << (Info(f).depth - 1))); }

// Writes one integer sample (a code in [-2^(n-1), 2^(n-1)-1]) in the container the format names, little-endian.
void PutCode(uint8_t* d, Fmt f, int32_t code) {
    int64_t container = 0;
    switch (f) {
        case Fmt::S16:            container = code; break;
        case Fmt::S24_3LE:        container = code; break;
        case Fmt::S24_IN_32_MSB:  container = int64_t(code) * 256; break;       // code << 8
        case Fmt::S24_IN_32_LSB:  container = code; break;                      // sign-extended
        case Fmt::S16_IN_S24_3LE: container = int64_t(code) * 256; break;       // code << 8, 3 bytes
        case Fmt::S16_IN_32:      container = int64_t(code) * 65536; break;     // code << 16
        case Fmt::F32:            return;
    }
    const uint64_t u = (uint64_t)container;
    const int n = Info(f).bytesPerSample;
    for (int i = 0; i < n; ++i) d[i] = (uint8_t)((u >> (8 * i)) & 0xFF);
}

using Sig = std::function<int32_t(int64_t frame, int ch)>;   // codes at the format's effective depth

std::vector<uint8_t> Encode(Fmt f, const Sig& s, int64_t start, size_t n) {
    const int bps = Info(f).bytesPerSample;
    std::vector<uint8_t> out(n * 2 * bps);
    for (size_t i = 0; i < n; ++i)
        for (int c = 0; c < 2; ++c) PutCode(&out[(i * 2 + c) * bps], f, s(start + (int64_t)i, c));
    return out;
}

std::vector<uint8_t> EncodeF32(const std::function<float(int64_t, int)>& s, int64_t start, size_t n) {
    std::vector<uint8_t> out(n * 2 * 4);
    for (size_t i = 0; i < n; ++i)
        for (int c = 0; c < 2; ++c) {
            const float v = s(start + (int64_t)i, c);
            std::memcpy(&out[(i * 2 + c) * 4], &v, 4);
        }
    return out;
}

void FeedSig(Producer& p, Fmt f, const Sig& s, int64_t start, size_t n) {
    auto b = Encode(f, s, start, n);
    p.Feed(b.data(), n);
}

// ----- the oracle: brute force over a frame range, in exact integer codes -----

struct Truth { double mn[2], mx[2], rms[2], side; };

Truth Oracle(const Sig& s, double scale, int64_t a, int64_t b) {
    Truth t{};
    double sq[2] = {0, 0}, sqSide = 0;
    t.mn[0] = t.mn[1] = 1e9;
    t.mx[0] = t.mx[1] = -1e9;
    for (int64_t i = a; i < b; ++i) {
        double v[2];
        for (int c = 0; c < 2; ++c) {
            v[c] = s(i, c) / scale;
            t.mn[c] = std::min(t.mn[c], v[c]);
            t.mx[c] = std::max(t.mx[c], v[c]);
            sq[c] += v[c] * v[c];
        }
        const double sd = (v[0] - v[1]) / 2.0;
        sqSide += sd * sd;
    }
    const double n = double(b - a);
    for (int c = 0; c < 2; ++c) t.rms[c] = std::sqrt(sq[c] / n);
    t.side = std::sqrt(sqSide / n);
    return t;
}

// Deterministic pseudo-random codes, |code| <= 32000, a pure function of the frame index (so any frame range is checkable).
int32_t Hash16(int64_t i) {
    uint64_t x = uint64_t(i) * 0x9E3779B97F4A7C15ull;
    x ^= x >> 29; x *= 0xBF58476D1CE4E5B9ull; x ^= x >> 32;
    return int32_t(x % 64001u) - 32000;
}

constexpr int kRates[] = {44100, 48000, 88200, 176400, 384000};

// Drains the reader, appending to `all`.
void Drain(Reader& r, std::vector<Pt>& all) {
    auto res = r.Read();
    all.insert(all.end(), res.pts.begin(), res.pts.end());
}

double RS(int rate) { return rate * lt::SliceSeconds(); }   // frames per slice, real-valued

// The reader facade's documented rule (Kotlin LuminousRingReader, proved on the JVM): a reader never draws across an epoch,
// so only the entries of the ring's CURRENT epoch are drawn. The entries of that epoch are a suffix of the copy.
std::vector<Pt> Current(const lt::ReadResult& r) {
    std::vector<Pt> out;
    for (const Pt& p : r.pts) if (p.epoch == r.epoch) out.push_back(p);
    return out;
}

size_t FramesForSlices(int rate, double slices) { return (size_t)std::ceil(slices * RS(rate)) + 8; }

class LumRing : public ::testing::Test {
protected:
    void SetUp() override { lt::ResetWorld(); }
};

}  // namespace

// ===========================================================================================================
// 0. The point is a fixed time span: 21 ms across the screen over 168 points.
// ===========================================================================================================

/**
 * TA1 (what tested): reads the point span the ring declares and asserts 168 points span 21 ms (span = 0.125 ms to 1e-9 s),
 *   and that at each of 44.1/48/88.2/176.4/384 kHz a point folds rate*span frames (5.5125, 6, 11.025, 22.05, 48).
 * TA2 (user-observable): the stage shows one fixed ~21 ms of music across the screen at every sample rate, in 168 points; a
 *   higher rate folds more samples into a point and is never drawn finer.
 * TA3 (semantics): about 21 ms ACROSS THE SCREEN over 168 points of 1/8 ms.
 */
TEST_F(LumRing, SliceSpan_Is21msOver168Points_AtEveryRate) {
    EXPECT_NEAR(lt::SliceSeconds(), 0.021 / 168.0, 1e-9);
    EXPECT_NEAR(168 * lt::SliceSeconds(), 0.021, 1e-9);
    const double want[] = {5.5125, 6.0, 11.025, 22.05, 48.0};
    for (int k = 0; k < 5; ++k) EXPECT_NEAR(RS(kRates[k]), want[k], 1e-6) << kRates[k];
}

// ===========================================================================================================
// 1. Reducer: true min/max, a single-sample spike survives, every entry matches the brute-force oracle.
// ===========================================================================================================

/**
 * TA1 (what tested): at each of 44.1/48/88.2/176.4/384 kHz, feeds a 2-channel S16 signal (pseudo-random, |code| <= 4000)
 *   carrying ONE +20000 sample in channel 0 and ONE -30000 sample in channel 1, each a single frame wide; drains the ring and
 *   asserts (a) the entry covering each spike reports exactly +20000/32768 as max[0] and -30000/32768 as min[1], and (b) every
 *   complete entry's min, max, RMS and side RMS equal a brute-force computation over the frame range [stamp_k, stamp_{k+1}).
 * TA2 (user-observable): a single sharp transient (a snare crack, a click) appears on the waveform at its true height at every
 *   sample rate; the line never "understates peaks" by averaging, so the full-scale ring and the line agree.
 * TA3 (semantics): true min/max per point; an entry carries min and max per channel, RMS, side RMS.
 *   Expected values: the spike codes themselves divided by 2^15; everything else the oracle over the codes, in doubles.
 */
TEST_F(LumRing, MinMax_IsTheTrueExtreme_SingleSampleSpikeSurvives_AtEveryRate) {
    for (int rate : kRates) {
        SCOPED_TRACE("rate " + std::to_string(rate));
        lt::ResetWorld();
        Reader reader; reader.Read();
        Producer p;
        ASSERT_TRUE(p.Open(rate, 2, Fmt::S16));
        const int64_t spikeL = 5000, spikeR = 7003;
        Sig sig = [&](int64_t i, int c) -> int32_t {
            if (c == 0 && i == spikeL) return 20000;
            if (c == 1 && i == spikeR) return -30000;
            return Hash16(i * 2 + c) / 8;     // |code| <= 4000
        };
        const size_t n = std::max<size_t>(FramesForSlices(rate, 30), 12000);   // covers both spike frames at every rate
        FeedSig(p, Fmt::S16, sig, 0, n);
        std::vector<Pt> pts; Drain(reader, pts);
        ASSERT_GT(pts.size(), 20u);
        const double lsb = 1.0 / 65536.0;     // half an LSB at depth 16
        bool sawL = false, sawR = false;
        for (size_t k = 0; k + 1 < pts.size(); ++k) {
            const int64_t a = pts[k].stamp, b = pts[k + 1].stamp;
            ASSERT_LT(a, b);
            const Truth t = Oracle(sig, 32768.0, a, b);
            for (int c = 0; c < 2; ++c) {
                EXPECT_NEAR(pts[k].mn[c], t.mn[c], lsb) << "k=" << k << " ch=" << c;
                EXPECT_NEAR(pts[k].mx[c], t.mx[c], lsb) << "k=" << k << " ch=" << c;
                EXPECT_NEAR(pts[k].rms[c], t.rms[c], 1e-5) << "k=" << k << " ch=" << c;
            }
            EXPECT_NEAR(pts[k].side, t.side, 1e-5) << "k=" << k;
            if (a <= spikeL && spikeL < b) { sawL = true; EXPECT_NEAR(pts[k].mx[0], 20000.0 / 32768.0, lsb); }
            if (a <= spikeR && spikeR < b) { sawR = true; EXPECT_NEAR(pts[k].mn[1], -30000.0 / 32768.0, lsb); }
        }
        EXPECT_TRUE(sawL) << "no complete entry covered the +20000 spike";
        EXPECT_TRUE(sawR) << "no complete entry covered the -30000 spike";
    }
}

// ===========================================================================================================
// 2. A fixed time span at every rate; the fractional accumulator does not drift.
// ===========================================================================================================

/**
 * TA1 (what tested): for each of 44.1/48/88.2/176.4/384 kHz feeds 120 s of audio in pseudo-random chunk sizes (1..2048
 *   frames, so a slice boundary regularly falls inside a Feed call), draining the ring after every chunk. Asserts for every
 *   entry k that |stamp_k - k * rate * sliceSeconds| <= 1 frame, that consecutive stamps differ by floor or ceil of
 *   rate * sliceSeconds, and that the entry count equals floor(N / (rate * sliceSeconds)) to within 1.
 * TA2 (user-observable): the same ~21 ms of music is drawn at 44.1 kHz and at 384 kHz and the picture stays locked to the
 *   audio over a long track; the line does not slowly slide against the sound.
 * TA3 (semantics): the slice is a fixed time span and a fractional accumulator keeps it exact at the 44.1k
 *   family. Tolerance of 1 frame: with a fractional accumulator the k-th boundary is round(k*R*S) or its
 *   floor, an error < 1 frame at every k; any per-slice rounding (e.g. 5 or 6 frames for 5.5125) drifts by up to 0.51
 *   frames per slice, passing 1 frame by the 3rd slice, so the bound separates the two with no ambiguity.
 */
TEST_F(LumRing, FixedSpan_NoDrift_OverLongRuns_AtEveryRate) {
    for (int rate : kRates) {
        SCOPED_TRACE("rate " + std::to_string(rate));
        lt::ResetWorld();
        Reader reader; reader.Read();
        Producer p;
        ASSERT_TRUE(p.Open(rate, 2, Fmt::S16));
        const double rs = RS(rate);
        const int64_t total = int64_t(rate) * 120;
        std::mt19937 rng(12345);
        std::vector<uint8_t> zeros(2048 * 2 * 2, 0);
        int64_t fed = 0, count = 0, lastStamp = -1;
        bool bad = false;
        std::vector<Pt> pts;
        while (fed < total && !bad) {
            size_t n = (rng() % 8 == 0) ? 1 + rng() % 3 : 1 + rng() % 2048;
            n = (size_t)std::min<int64_t>(n, total - fed);
            p.Feed(zeros.data(), n);
            fed += (int64_t)n;
            pts.clear(); Drain(reader, pts);
            for (const Pt& pt : pts) {
                const double ideal = double(count) * rs;
                if (std::fabs(double(pt.stamp) - ideal) > 1.0) {
                    ADD_FAILURE() << "drift: entry " << count << " stamp " << pt.stamp << " ideal " << ideal;
                    bad = true; break;
                }
                if (lastStamp >= 0) {
                    const int64_t gap = pt.stamp - lastStamp;
                    if (gap != (int64_t)std::floor(rs) && gap != (int64_t)std::ceil(rs)) {
                        ADD_FAILURE() << "gap " << gap << " at entry " << count << " for slice " << rs << " frames";
                        bad = true; break;
                    }
                }
                lastStamp = pt.stamp;
                ++count;
            }
        }
        EXPECT_NEAR(double(count), std::floor(double(total) / rs), 1.0) << "entry count over " << total << " frames";
        EXPECT_GT(count, 1000);
    }
}

/**
 * TA1 (what tested): at each rate feeds a pseudo-random stereo signal (L = Hash/4, R = Hash'/4 independent) and, over the first
 *   168 consecutive complete points (one screen), sums each point's sum-of-squares fields (L, R, side) and asserts the sums
 *   equal the brute-force sum of x^2 and ((L-R)/2)^2 over the same frames [stamp_0, stamp_168), and that
 *   sqrt(sum / frames) is the whole-screen RMS to 1e-5.
 * TA2 (user-observable): the stage's overall level and stereo width computed across a whole screen of points are the true
 *   level and width of those ~21 ms of music, not an average of rounded per-point figures.
 * TA3 (semantics): an entry's RMS and side RMS must be additive across points so a screen-wide figure is exact; the
 *   brute-force oracle is in doubles over integer codes. Tolerance 1e-5 relative: each point's sum is a float32 over <= 48 terms.
 */
TEST_F(LumRing, SumSquares_AreAdditiveAcrossPoints_SoAScreenRmsIsExact) {
    for (int rate : kRates) {
        SCOPED_TRACE("rate " + std::to_string(rate));
        lt::ResetWorld();
        Reader reader; reader.Read();
        Producer p; ASSERT_TRUE(p.Open(rate, 2, Fmt::S16));
        Sig sig = [](int64_t i, int c) -> int32_t { return Hash16(i * 2 + c) / 4; };
        FeedSig(p, Fmt::S16, sig, 0, FramesForSlices(rate, 200));
        std::vector<Pt> pts; Drain(reader, pts);
        ASSERT_GE(pts.size(), 169u);
        double sl = 0, sr = 0, ss = 0;
        for (size_t k = 0; k < 168; ++k) { sl += pts[k].sumSq[0]; sr += pts[k].sumSq[1]; ss += pts[k].sumSqSide; }
        const int64_t a = pts[0].stamp, b = pts[168].stamp;
        double ol = 0, orr = 0, os = 0;
        for (int64_t i = a; i < b; ++i) {
            const double l = sig(i, 0) / 32768.0, r = sig(i, 1) / 32768.0, sd = (l - r) / 2;
            ol += l * l; orr += r * r; os += sd * sd;
        }
        EXPECT_NEAR(sl, ol, 1e-5 * ol);
        EXPECT_NEAR(sr, orr, 1e-5 * orr);
        EXPECT_NEAR(ss, os, 1e-5 * os);
        const double frames = double(b - a);
        EXPECT_NEAR(std::sqrt(sl / frames), std::sqrt(ol / frames), 1e-5);
        // the 168 points span 21 ms of music, to within one point's worth of rounding
        EXPECT_NEAR(double(b - a) / rate, 0.021, 1.0 / rate + 1e-9);
    }
}

// ===========================================================================================================
// 3. Full scale, exactly, at the effective depth.
// ===========================================================================================================

namespace {

// Feeds a frame carrying `code` in channel `ch` (all else 0), followed by silence for several slices; returns the OR of the
// full-scale flags per channel over all complete entries, and how many entries were seen (non-vacuity).
struct FsRun { bool fs[2]; size_t entries; };

FsRun RunCode(Fmt f, int ch, int32_t code) {
    lt::ResetWorld();
    Reader reader; reader.Read();
    Producer p;
    EXPECT_TRUE(p.Open(48000, 2, f));
    Sig sig = [&](int64_t i, int c) -> int32_t { return (i == 3 && c == ch) ? code : 0; };
    FeedSig(p, f, sig, 0, FramesForSlices(48000, 6));
    std::vector<Pt> pts; Drain(reader, pts);
    FsRun r{{false, false}, pts.size()};
    for (const Pt& pt : pts) { r.fs[0] = r.fs[0] || pt.fs[0]; r.fs[1] = r.fs[1] || pt.fs[1]; }
    return r;
}

FsRun RunFloat(int ch, float v) {
    lt::ResetWorld();
    Reader reader; reader.Read();
    Producer p;
    EXPECT_TRUE(p.Open(48000, 2, Fmt::F32));
    auto s = [&](int64_t i, int c) -> float { return (i == 3 && c == ch) ? v : 0.0f; };
    auto b = EncodeF32(s, 0, FramesForSlices(48000, 6));
    p.Feed(b.data(), b.size() / 8);
    std::vector<Pt> pts; Drain(reader, pts);
    FsRun r{{false, false}, pts.size()};
    for (const Pt& pt : pts) { r.fs[0] = r.fs[0] || pt.fs[0]; r.fs[1] = r.fs[1] || pt.fs[1]; }
    return r;
}

const Fmt kIntFormats[] = {Fmt::S16, Fmt::S24_3LE, Fmt::S24_IN_32_MSB, Fmt::S24_IN_32_LSB, Fmt::S16_IN_S24_3LE, Fmt::S16_IN_32};

const char* Name(Fmt f) {
    switch (f) {
        case Fmt::S16: return "S16"; case Fmt::S24_3LE: return "S24_3LE"; case Fmt::S24_IN_32_MSB: return "S24_IN_32_MSB";
        case Fmt::S24_IN_32_LSB: return "S24_IN_32_LSB"; case Fmt::S16_IN_S24_3LE: return "S16_IN_S24_3LE";
        case Fmt::S16_IN_32: return "S16_IN_32"; case Fmt::F32: return "F32";
    }
    return "?";
}

}  // namespace

/**
 * TA1 (what tested): for each integer format (S16; S24 in 24; S24 in 32 MSB-aligned and LSB-aligned; S16 in a 3-byte and a
 *   4-byte container) feeds one frame holding exactly +(2^(n-1)-1) (then exactly -2^(n-1)) in one channel, n the EFFECTIVE
 *   depth, and asserts that channel's full-scale flag sets and the other channel's does not. The container bytes are built
 *   from the spec's justification rules (S24-in-32 MSB +FS = 0x7FFFFF00; LSB +FS = 0x007FFFFF; S16-in-24 = code<<8;
 *   S16-in-32 = code<<16).
 * TA2 (user-observable): the full-scale ring on the stage lights for a sample at digital full scale on a master of any
 *   delivery format, including 16-bit files inside a 24- or 32-bit stream, and never lights for a clipped container the
 *   file did not fill.
 * TA3 (semantics): full scale is a code at full scale, exactly: n is the
 *   effective depth, not the container width.
 */
TEST_F(LumRing, FullScale_ExactAtEffectiveDepth_BothPolarities_AllIntegerFormats) {
    for (Fmt f : kIntFormats) {
        for (int ch = 0; ch < 2; ++ch) {
            for (int pol = 0; pol < 2; ++pol) {
                const int32_t code = pol == 0 ? PosFs(f) : NegFs(f);
                SCOPED_TRACE(std::string(Name(f)) + " ch" + std::to_string(ch) + (pol == 0 ? " +FS " : " -FS ") + std::to_string(code));
                const FsRun r = RunCode(f, ch, code);
                ASSERT_GT(r.entries, 2u);
                EXPECT_TRUE(r.fs[ch]) << "full scale must flag";
                EXPECT_FALSE(r.fs[1 - ch]) << "the other channel carried silence";
            }
        }
    }
}

/**
 * TA1 (what tested): for each integer format feeds one code BELOW full scale, +FS-1 and -FS+1 at the effective depth (and a
 *   mid-scale +0x4000-style code), and asserts no full-scale flag in either channel.
 * TA2 (user-observable): a master peaking one code under full scale does not light the full-scale ring: the ring is a
 *   witness of clipping at digital full scale, not of "loud".
 * TA3 (semantics): the full-scale ring means a code at full scale, exactly (a code at
 *   +(2^(n-1)-1) or -2^(n-1) sets the flag, nothing else does).
 */
TEST_F(LumRing, FullScale_OneCodeBelow_DoesNotFlag_AllIntegerFormats) {
    for (Fmt f : kIntFormats) {
        const int32_t codes[] = {PosFs(f) - 1, NegFs(f) + 1, PosFs(f) / 2};
        for (int32_t code : codes) {
            SCOPED_TRACE(std::string(Name(f)) + " code " + std::to_string(code));
            const FsRun r = RunCode(f, 0, code);
            ASSERT_GT(r.entries, 2u);
            EXPECT_FALSE(r.fs[0]);
            EXPECT_FALSE(r.fs[1]);
        }
    }
}

/**
 * TA1 (what tested): the container-width trap. Feeds an S16-in-32 stream whose sample is the 16-bit full-scale code
 *   (container 0x7FFF0000, which is only 0.99997 of the container's range) and asserts it flags, while the 16-bit code one
 *   below (0x7FFE0000) does not; likewise S24-in-32 LSB at 0x007FFFFF (a 0.0039 fraction of the container) flags.
 * TA2 (user-observable): a 16-bit CD rip played through a 32-bit stream lights the full-scale ring when, and only when,
 *   the music truly reaches 16-bit full scale, rather than never (container-width key) or always.
 * TA3 (semantics): n is the effective depth, not the container width.
 */
TEST_F(LumRing, FullScale_KeyedOnEffectiveDepth_NotContainerWidth) {
    EXPECT_TRUE(RunCode(Fmt::S16_IN_32, 0, 32767).fs[0]);
    EXPECT_FALSE(RunCode(Fmt::S16_IN_32, 0, 32766).fs[0]);
    EXPECT_TRUE(RunCode(Fmt::S24_IN_32_LSB, 1, 8388607).fs[1]);
    EXPECT_FALSE(RunCode(Fmt::S24_IN_32_LSB, 1, 8388606).fs[1]);
    EXPECT_TRUE(RunCode(Fmt::S16_IN_S24_3LE, 0, -32768).fs[0]);
    EXPECT_FALSE(RunCode(Fmt::S16_IN_S24_3LE, 0, -32767).fs[0]);
}

/**
 * TA1 (what tested): float32 samples. Feeds +1.0f, -1.0f, +1.25f (a heretical write beyond 1.0, before Android clamps) and
 *   asserts the flag; feeds 0.9999f, -0.9999f and nextafterf(1.0f, 0.0f) and asserts no flag.
 * TA2 (user-observable): a float master that reaches or overshoots digital full scale lights the ring; one that stops a hair
 *   below does not.
 * TA3 (semantics): Float: |x| >= 1.0 (heretical writes can exceed 1.0 before Android clamps).
 */
TEST_F(LumRing, FullScale_Float_FlagsAtOrAboveOne_NotBelow) {
    EXPECT_TRUE(RunFloat(0, 1.0f).fs[0]);
    EXPECT_TRUE(RunFloat(1, -1.0f).fs[1]);
    EXPECT_TRUE(RunFloat(0, 1.25f).fs[0]);
    EXPECT_TRUE(RunFloat(1, -3.0f).fs[1]);
    for (float v : {0.9999f, -0.9999f, std::nextafterf(1.0f, 0.0f), -std::nextafterf(1.0f, 0.0f)}) {
        SCOPED_TRACE(v);
        const FsRun r = RunFloat(0, v);
        ASSERT_GT(r.entries, 2u);
        EXPECT_FALSE(r.fs[0]);
        EXPECT_FALSE(r.fs[1]);
    }
}

// ===========================================================================================================
// 4. RMS and side RMS against hand-computed signals.
// ===========================================================================================================

/**
 * TA1 (what tested): three hand-built signals in S16 at 48 kHz. (1) Mono: L = R = a square wave of +/-16384 (flipping every
 *   frame): every entry has rms[0] = rms[1] = 0.5 and side = 0. (2) Anti-phase: R = -L: rms = 0.5 and side = 0.5 (side
 *   equals the RMS). (3) One-sided: L = 16384, R = 0 (DC): rms[0] = 0.5, rms[1] = 0, side = 0.25.
 * TA2 (user-observable): a mono recording draws a thin ribbon, an anti-phase one the widest, a hard-panned one a ribbon of
 *   half the pan's amplitude; the width on the stage is the stereo width of the music.
 * TA3 (semantics): side RMS is the stereo width that sets the ribbon's thickness; mono gives side 0 and anti-phase
 *   gives side = RMS. Hand values: a +/-A square has RMS exactly A = 16384/32768 = 0.5 in any
 *   window; side = rms((L-R)/2): mono 0; anti-phase |L| so 0.5; one-sided |A/2| = 0.25. The definition (L-R)/2 is the one
 *   consistent with anti-phase side == RMS.
 */
TEST_F(LumRing, Rms_And_SideRms_MatchHandComputedSignals) {
    struct Case { const char* name; Sig sig; double rms0, rms1, side; };
    auto sq = [](int64_t i) -> int32_t { return (i & 1) ? -16384 : 16384; };
    const Case cases[] = {
        {"mono",       [&](int64_t i, int) { return sq(i); }, 0.5, 0.5, 0.0},
        {"anti-phase", [&](int64_t i, int c) { return c == 0 ? sq(i) : -sq(i); }, 0.5, 0.5, 0.5},
        {"one-sided",  [&](int64_t, int c) { return c == 0 ? 16384 : 0; }, 0.5, 0.0, 0.25},
    };
    for (const Case& cs : cases) {
        SCOPED_TRACE(cs.name);
        lt::ResetWorld();
        Reader reader; reader.Read();
        Producer p;
        ASSERT_TRUE(p.Open(48000, 2, Fmt::S16));
        FeedSig(p, Fmt::S16, cs.sig, 0, FramesForSlices(48000, 20));
        std::vector<Pt> pts; Drain(reader, pts);
        ASSERT_GT(pts.size(), 10u);
        for (const Pt& pt : pts) {
            EXPECT_NEAR(pt.rms[0], cs.rms0, 1e-5);
            EXPECT_NEAR(pt.rms[1], cs.rms1, 1e-5);
            EXPECT_NEAR(pt.side, cs.side, 1e-5);
        }
    }
}

/**
 * TA1 (what tested): feeds a rapidly alternating signal (+/-8192 flipping every frame) and a DC signal (+8192), and asserts
 *   the alternating signal's zero-crossing measure is strictly greater than the DC signal's (which must be 0).
 * TA2 (user-observable): bright, hissy material tints the stage differently from a bass-heavy tone; a steady DC-like
 *   offset never reads as bright.
 * TA3 (semantics): an entry carries a zero-crossing rate as the brightness proxy for the colour blend. Only the
 *   ordering is asserted: the spec fixes no unit.
 */
TEST_F(LumRing, ZeroCrossing_AlternatingExceedsDc) {
    auto run = [&](const Sig& s) {
        lt::ResetWorld();
        Reader reader; reader.Read();
        Producer p; EXPECT_TRUE(p.Open(48000, 2, Fmt::S16));
        FeedSig(p, Fmt::S16, s, 0, FramesForSlices(48000, 20));
        std::vector<Pt> pts; Drain(reader, pts);
        EXPECT_GT(pts.size(), 10u);
        double m = 0; for (const Pt& pt : pts) m += pt.zcr;
        return pts.empty() ? 0.0 : m / double(pts.size());
    };
    const double alt = run([](int64_t i, int) { return (i & 1) ? -8192 : 8192; });
    const double dc = run([](int64_t, int) { return 8192; });
    EXPECT_EQ(dc, 0.0);
    EXPECT_GT(alt, dc);
}

// ===========================================================================================================
// 5. Epochs.
// ===========================================================================================================

/**
 * TA1 (what tested): feeds 10 slices of DC +0.25 (epoch A), bumps the epoch WITHOUT the reader having read, feeds 3 slices of
 *   DC -0.25, reads once. Asserts the entries of the CURRENT epoch (the reader's rule) number 2..4 and all hold -0.25 (the
 *   producer dropped its open partial slice at the bump, so no +0.25 content reaches the new epoch), that any older entries
 *   carry a strictly older epoch (so the reader discards them), and that epochChanged is set. The reader's own drop is
 *   proved on the JVM (LuminousRingReaderEpochTest).
 * TA2 (user-observable): after a seek or a track change, the waveform shows only what is now being heard; content that was
 *   decoded, then discarded and never played, never flashes on the stage.
 * TA3 (semantics): a reader never draws across an epoch, so content that was discarded and never heard is
 *   never shown.
 */
TEST_F(LumRing, Epoch_Bump_DropsTheUnreadPriorEpochsPoints) {
    Reader reader; reader.Read();
    Producer p; ASSERT_TRUE(p.Open(48000, 2, Fmt::S16));
    const size_t ten = FramesForSlices(48000, 10), three = FramesForSlices(48000, 3);
    FeedSig(p, Fmt::S16, [](int64_t, int) { return 8192; }, 0, ten);     // +0.25
    p.BumpEpoch();
    FeedSig(p, Fmt::S16, [](int64_t, int) { return -8192; }, 0, three);  // -0.25
    auto res = reader.Read();
    EXPECT_TRUE(res.epochChanged);
    const auto cur = Current(res);
    ASSERT_GE(cur.size(), 2u);
    EXPECT_LE(cur.size(), 4u);
    for (const Pt& pt : cur) {
        EXPECT_NEAR(pt.mx[0], -0.25, 1e-4) << "content of the discarded epoch leaked into the new epoch's points";
        EXPECT_NEAR(pt.mn[0], -0.25, 1e-4);
    }
    // The prior epoch's entries (if the ring holds them at all) carry an OLDER epoch, so the reader's rule discards them.
    for (const Pt& pt : res.pts) if (pt.epoch != res.epoch) EXPECT_LT(pt.epoch, res.epoch);
}

/**
 * TA1 (what tested): reads the points of one epoch, bumps the epoch with nothing new fed, reads again. Asserts the second
 *   read returns no points and reports epochChanged with a different epoch; a third read reports no change.
 * TA2 (user-observable): on a seek the old trace clears at once and the stage does not redraw the abandoned position.
 * TA3 (semantics): a reader never draws across an epoch.
 */
TEST_F(LumRing, Epoch_Bump_ClearsAlreadyReadHistory_AndIsReportedOnce) {
    Reader reader; reader.Read();
    Producer p; ASSERT_TRUE(p.Open(48000, 2, Fmt::S16));
    FeedSig(p, Fmt::S16, [](int64_t, int) { return 8192; }, 0, FramesForSlices(48000, 10));
    auto first = reader.Read();
    ASSERT_GE(Current(first).size(), 5u);
    p.BumpEpoch();
    auto second = reader.Read();
    EXPECT_TRUE(second.epochChanged);
    EXPECT_TRUE(Current(second).empty());
    EXPECT_NE(second.epoch, first.epoch);
    auto third = reader.Read();
    EXPECT_FALSE(third.epochChanged);
}

/**
 * TA1 (what tested): Open bumps the epoch: the epoch of points after a first Open differs from the epoch after Close then a
 *   second Open, and each Open's points carry a stamp domain restarting near 0.
 * TA2 (user-observable): starting a new session (a new DAC, a new route) never continues the previous session's trace.
 * TA3 (semantics): transport open bumps the epoch; the content stamp is in the producer's own domain.
 */
TEST_F(LumRing, Epoch_TransportOpen_Bumps_AndRestartsTheStampDomain) {
    Reader reader; reader.Read();
    uint32_t firstEpoch = 0;
    {
        Producer p; ASSERT_TRUE(p.Open(48000, 2, Fmt::S16));
        FeedSig(p, Fmt::S16, [](int64_t, int) { return 1000; }, 0, FramesForSlices(48000, 8));
        auto r = reader.Read();
        ASSERT_GE(Current(r).size(), 4u);
        firstEpoch = r.epoch;
        p.Close();
    }
    Producer q; ASSERT_TRUE(q.Open(48000, 2, Fmt::S16));
    FeedSig(q, Fmt::S16, [](int64_t, int) { return 1000; }, 0, FramesForSlices(48000, 8));
    auto r2 = reader.Read();
    const auto cur2 = Current(r2);
    ASSERT_GE(cur2.size(), 4u);
    EXPECT_TRUE(r2.epochChanged);
    EXPECT_GT(r2.epoch, firstEpoch);
    EXPECT_LE(cur2.front().stamp, 1) << "the new open's stamp domain starts at its own first frame";
}

/**
 * TA1 (what tested): models an AudioTrack recreate. A chunk of 5 slices is accepted by the tap, the track is recreated (epoch
 *   bump) and the sink re-issues the SAME chunk, which the tap accepts again. Asserts the reader sees that content once:
 *   4..6 points (one chunk's worth), not 8..12.
 * TA2 (user-observable): when the output stream is rebuilt and a chunk is re-sent, the waveform does not show the same
 *   audio twice (a doubled trace or a visible hiccup).
 * TA3 (semantics): an AudioTrack recreate bumps the epoch, so the re-issued chunk is not tapped twice.
 */
TEST_F(LumRing, Epoch_AudioTrackRecreate_ReissuedChunkIsDrawnOnce) {
    Reader reader; reader.Read();
    Producer p; ASSERT_TRUE(p.Open(48000, 2, Fmt::S16));
    const size_t chunk = (size_t)std::llround(5.0 * RS(48000));
    FeedSig(p, Fmt::S16, [](int64_t, int) { return 4096; }, 0, chunk);
    p.BumpEpoch();
    FeedSig(p, Fmt::S16, [](int64_t, int) { return 4096; }, 0, chunk);
    auto r = reader.Read();
    const auto cur = Current(r);
    EXPECT_GE(cur.size(), 4u);
    EXPECT_LE(cur.size(), 6u);
}

/**
 * TA1 (what tested): a CONTIGUOUS feed of only real frames: 3 slices of DC +0.5, then 2 more slices handed over directly after
 *   (the caller's cursor continues, as the AudioTrack path's does). Asserts 4..6 points, every one at +0.5 (the reducer invents
 *   no zero point) and stamps contiguous. NOTE: this does NOT model the AAudio underrun; production advances the AAudio stream
 *   cursor across the zero-fill (a forward cursor gap, which surfaces as PARTIAL points). That path is proved by
 *   LuminousPartial.AnAAudioUnderrunSurfacesAsPartialPoints_AndNeverAsSilence and the extracted LuminousAAudioTap tests.
 * TA2 (user-observable): a continuous run of real audio draws as a continuous run of points with nothing added.
 * TA3 (semantics): slice grid and fractional accumulator (one point per grid slice, no invented content).
 */
TEST_F(LumRing, Reducer_ContiguousRealFrames_HaveNoGapAndNoInventedSilence) {
    Reader reader; reader.Read();
    Producer p; ASSERT_TRUE(p.Open(48000, 2, Fmt::S16));
    const auto dc = [](int64_t, int) { return 16384; };
    FeedSig(p, Fmt::S16, dc, 0, (size_t)std::llround(3.0 * RS(48000)));
    // (ten slices of zero fill: not handed to the tap)
    FeedSig(p, Fmt::S16, dc, 0, (size_t)std::llround(2.0 * RS(48000)));
    auto r = reader.Read();
    const auto cur = Current(r);
    ASSERT_GE(cur.size(), 4u);
    EXPECT_LE(cur.size(), 6u);
    for (size_t k = 0; k < cur.size(); ++k) {
        EXPECT_NEAR(cur[k].mn[0], 0.5, 1e-4);
        EXPECT_NEAR(cur[k].mx[0], 0.5, 1e-4);
        if (k > 0) EXPECT_LE(cur[k].stamp - cur[k - 1].stamp, (int64_t)std::ceil(RS(48000)));
    }
}

// ===========================================================================================================
// 6. The seqlock reader: no torn entries under a concurrent producer; an overrun reports loss.
// ===========================================================================================================

/**
 * TA1 (what tested): a producer thread feeds 12,000,000 frames of 48 kHz S16 in random chunks (L = Hash16(i), R = -L: an
 *   anti-phase signal that is a pure function of the frame index) while a reader thread spins on Read(). For every returned
 *   point it asserts the anti-phase identities (min[1] = -max[0], max[1] = -min[0], rms[1] = rms[0], side = rms[0]) which a
 *   torn entry (fields of two slices) violates; for every consecutive contiguous pair it asserts min/max/RMS equal the
 *   brute-force oracle over [stamp_k, stamp_{k+1}); and stamps strictly increase over the whole run. It requires that real
 *   work happened (many reads, thousands of verified entries).
 * TA2 (user-observable): the live waveform never flickers a wrong spike or a half-updated point while the music plays, even
 *   when the screen thread and the audio thread race.
 * TA3 (semantics): the reader is a native copySince that does the seqlock read in C++ (the
 *   checkpoint seqlock). Real threads, real races: the producer feeds small chunks and the reader (which sometimes stalls)
 *   shares the ring with it. The race at the entry level, on the overwrite frontier, is proved directly on the Ring in
 *   luminous_ring_seqlock_tests.cpp.
 */
TEST_F(LumRing, SeqlockReader_NeverReturnsATornEntry_UnderAConcurrentProducer) {
    Reader reader; reader.Read();
    constexpr int64_t kFrames = 12000000;
    Sig sig = [](int64_t i, int c) -> int32_t { const int32_t v = Hash16(i); return c == 0 ? v : -v; };
    std::atomic<bool> done{false};
    std::thread prod([&] {
        Producer p;
        if (!p.Open(48000, 2, Fmt::S16)) { done = true; return; }
        std::mt19937 rng(777);
        int64_t fed = 0;
        std::vector<uint8_t> buf;
        while (fed < kFrames) {
            const size_t n = (size_t)std::min<int64_t>(1 + rng() % 96, kFrames - fed);
            buf = Encode(Fmt::S16, sig, fed, n);
            p.Feed(buf.data(), n);
            fed += (int64_t)n;
        }
        p.Close();
        done = true;
    });
    std::mutex failMu; std::string firstFail;
    auto fail = [&](const std::string& m) { std::lock_guard<std::mutex> g(failMu); if (firstFail.empty()) firstFail = m; };
    int64_t lastStamp = -1, reads = 0, checked = 0, oracleChecked = 0;
    uint32_t curEpoch = 0; bool haveEpoch = false;
    const double lsb = 1.0 / 65536.0;
    auto drainOnce = [&] {
        auto res = reader.Read();
        ++reads;
        for (size_t k = 0; k < res.pts.size(); ++k) {
            const Pt& a = res.pts[k];
            if (haveEpoch && a.epoch != curEpoch) { lastStamp = -1; }
            curEpoch = a.epoch; haveEpoch = true;
            if (a.stamp <= lastStamp) fail("stamp not strictly increasing: " + std::to_string(a.stamp) + " after " + std::to_string(lastStamp));
            lastStamp = a.stamp;
            if (std::fabs(a.mn[1] + a.mx[0]) > 1e-9 || std::fabs(a.mx[1] + a.mn[0]) > 1e-9) fail("torn: mn/mx anti-phase broken at stamp " + std::to_string(a.stamp));
            if (std::fabs(a.rms[1] - a.rms[0]) > 1e-9 || std::fabs(a.side - a.rms[0]) > 1e-5) fail("torn: rms/side broken at stamp " + std::to_string(a.stamp));
            ++checked;
            if (k + 1 < res.pts.size() && res.pts[k + 1].epoch == a.epoch &&
                res.pts[k + 1].stamp - a.stamp <= (int64_t)std::ceil(RS(48000))) {
                const Truth t = Oracle(sig, 32768.0, a.stamp, res.pts[k + 1].stamp);
                if (std::fabs(a.mn[0] - t.mn[0]) > lsb || std::fabs(a.mx[0] - t.mx[0]) > lsb || std::fabs(a.rms[0] - t.rms[0]) > 1e-5)
                    fail("torn: entry disagrees with the signal at stamp " + std::to_string(a.stamp));
                ++oracleChecked;
            }
        }
    };
    // A reader that sometimes stalls (a dropped frame) lags to within reach of the producer's wrap, which is exactly where a
    // non-seqlock copy tears; a reader that never lags could not provoke the race the seqlock exists for.
    std::mt19937 lagRng(99);
    while (!done.load()) {
        drainOnce();
        if (reads % 16 == 0) {
            const auto until = std::chrono::steady_clock::now() + std::chrono::microseconds(lagRng() % 8000);
            while (std::chrono::steady_clock::now() < until) {}
        }
    }
    drainOnce();
    prod.join();
    EXPECT_EQ(firstFail, "");
    EXPECT_GT(reads, 20);
    EXPECT_GT(checked, 3000) << "the race must have produced real entries";
    EXPECT_GT(oracleChecked, 1000);
}

/**
 * TA1 (what tested): the producer feeds 12,000,000 frames (about 12,000 slices, more than any ring this design could hold)
 *   while the reader reads nothing, then the reader reads once. Asserts loss is reported; the points returned are a
 *   contiguous run (consecutive stamps differ by one slice), match the brute-force oracle on the signal, and end at the NEWEST
 *   slice (within 2 slices of the frame count); and an immediate second read returns nothing and reports no loss.
 * TA2 (user-observable): if the screen thread stalls (a dropped frame, a backgrounded tab), the waveform resumes with the
 *   current music, never with stale content from seconds ago presented as live.
 * TA3 (semantics): an overrun reports loss rather than returning stale data.
 */
TEST_F(LumRing, SeqlockReader_Overrun_ReportsLoss_AndNeverReturnsStaleData) {
    Reader reader; reader.Read();
    Producer p; ASSERT_TRUE(p.Open(48000, 2, Fmt::S16));
    Sig sig = [](int64_t i, int c) -> int32_t { return Hash16(i * 2 + c); };
    constexpr int64_t kFrames = 12000000;
    Reader keeper; keeper.Read();   // a second reader keeps the lease alive (the tested reader deliberately does not read)
    for (int64_t fed = 0; fed < kFrames; fed += 1000) {
        FeedSig(p, Fmt::S16, sig, fed, 1000);
        if ((fed / 1000) % 500 == 0) keeper.Read();
    }
    auto res = reader.Read();
    EXPECT_TRUE(res.lost);
    ASSERT_GT(res.pts.size(), 2u);
    const double rs = RS(48000);
    EXPECT_GE(res.pts.front().stamp, 1) << "the oldest content was overrun and must not be returned";
    for (size_t k = 0; k + 1 < res.pts.size(); ++k) {
        const int64_t gap = res.pts[k + 1].stamp - res.pts[k].stamp;
        ASSERT_TRUE(gap == (int64_t)std::floor(rs) || gap == (int64_t)std::ceil(rs)) << "non-contiguous at k=" << k << " gap " << gap;
        const Truth t = Oracle(sig, 32768.0, res.pts[k].stamp, res.pts[k + 1].stamp);
        EXPECT_NEAR(res.pts[k].mx[0], t.mx[0], 1.0 / 65536.0) << "k=" << k;
        EXPECT_NEAR(res.pts[k].mn[1], t.mn[1], 1.0 / 65536.0) << "k=" << k;
    }
    EXPECT_GE(res.pts.back().stamp, kFrames - 2 * (int64_t)std::ceil(rs) - 1);
    EXPECT_LE(res.pts.back().stamp, kFrames);
    auto again = reader.Read();
    EXPECT_TRUE(again.pts.empty());
    EXPECT_FALSE(again.lost);
}

// ===========================================================================================================
// 7. The lease. (Virtual time: the ring's injectable clock.)
// ===========================================================================================================

/**
 * TA1 (what tested): the reader reads (arming the producer); the producer feeds and the points appear. A read, 250 ms of
 *   virtual time, then a feed: still armed and drawn (250 ms after the renewing read). Then 650 ms with no read and a feed: the
 *   producer has disarmed, Armed() is false and a following read returns NONE of that feed's points. That read re-arms: the
 *   next feed produces points again.
 * TA2 (user-observable): if the screen dies while the music plays on (the activity gone, the service alive), the audio
 *   thread stops paying for a waveform no one sees, and the waveform comes back the instant the screen reads again.
 * TA3 (semantics): arm by lease: with no read for 500 ms, the producer disarms itself; disarmed, the producer
 *   pays one relaxed load. 250 ms and 650 ms are chosen well either side of the 500 ms edge, so the test does not
 *   pin whether the edge itself is inclusive and tolerates scheduler jitter of a couple of hundred ms.
 */
TEST_F(LumRing, Lease_DisarmsAfter500msWithoutARead_RearmsOnRead_AndDisarmedWritesNothing) {
    Reader reader; reader.Read();
    Producer p; ASSERT_TRUE(p.Open(48000, 2, Fmt::S16));
    const auto dc = [](int64_t, int) { return 4096; };
    const size_t six = FramesForSlices(48000, 6);
    FeedSig(p, Fmt::S16, dc, 0, six);
    EXPECT_GE(Current(reader.Read()).size(), 4u);              // armed, points flow
    lt::AdvanceMs(250);
    FeedSig(p, Fmt::S16, dc, 0, six);
    EXPECT_TRUE(lt::Armed());
    EXPECT_GE(Current(reader.Read()).size(), 4u);              // 250 ms after the renewing read: still drawn
    lt::AdvanceMs(650);                                        // 650 ms with no read
    FeedSig(p, Fmt::S16, dc, 0, six);
    EXPECT_FALSE(lt::Armed()) << "no read for 650 ms: the producer must have disarmed";
    EXPECT_TRUE(Current(reader.Read()).empty()) << "disarmed: nothing may have been written";
    EXPECT_TRUE(lt::Armed()) << "the read renewed the lease";
    FeedSig(p, Fmt::S16, dc, 0, six);
    EXPECT_GE(Current(reader.Read()).size(), 4u);              // re-armed: points flow again
}

/**
 * TA1 (what tested): steady use. Six times: let 250 ms pass, feed, read. The reader's own read renews the lease each time, so
 *   the producer never disarms across 1.5 s (three times the lease) and every feed's points arrive.
 * TA2 (user-observable): while the stage is on screen and read every frame, the waveform never stutters off.
 * TA3 (semantics): the reader's copy renews the lease.
 */
TEST_F(LumRing, Lease_AReaderThatKeepsReading_KeepsTheProducerArmed) {
    Reader reader; reader.Read();
    Producer p; ASSERT_TRUE(p.Open(48000, 2, Fmt::S16));
    const size_t four = FramesForSlices(48000, 4);
    for (int step = 1; step <= 6; ++step) {
        lt::AdvanceMs(250);
        FeedSig(p, Fmt::S16, [](int64_t, int) { return 4096; }, 0, four);
        EXPECT_TRUE(lt::Armed()) << "step " << step;
        EXPECT_GE(Current(reader.Read()).size(), 2u) << "step " << step;
    }
}

// ===========================================================================================================
// 8. The owner token.
// ===========================================================================================================

/**
 * TA1 (what tested): producer A opens and holds the token and its DC +0.25 points flow. Producer B then opens: exactly one of
 *   A and B holds the token afterwards (B displaces A: lifecycle order is not trusted). Both then feed, interleaved, DC +0.25
 *   (A) and DC -0.5 (B): only the holder's content reaches the ring (no point carries the loser's value). The loser's Close
 *   does not release the holder; the holder's Close leaves nobody holding, after which neither producer's feed writes.
 * TA2 (user-observable): when two audio sessions overlap during a route change, the waveform shows the live session, never an
 *   interleaving of both, and a late teardown of the old session never blanks the new one.
 * TA3 (semantics): single producer, enforced by an atomic owner token taken at session open and
 *   released at close; lifecycle order is not trusted: at no time do two producers write.
 */
TEST_F(LumRing, OwnerToken_OnlyTheHolderWrites_LateCloseOfTheLoserIsHarmless) {
    Reader reader; reader.Read();
    Producer a, b;
    const size_t six = FramesForSlices(48000, 6);
    ASSERT_TRUE(a.Open(48000, 2, Fmt::S16));
    EXPECT_TRUE(a.Holds());
    FeedSig(a, Fmt::S16, [](int64_t, int) { return 8192; }, 0, six);
    ASSERT_GE(Current(reader.Read()).size(), 4u);

    ASSERT_TRUE(b.Open(48000, 2, Fmt::S16));
    ASSERT_NE(a.Holds(), b.Holds()) << "exactly one producer holds the token";
    Producer& winner = b.Holds() ? b : a;
    Producer& loser = b.Holds() ? a : b;
    const int winnerCode = b.Holds() ? -16384 : 8192;   // B writes -0.5, A writes +0.25
    const int loserCode = b.Holds() ? 8192 : -16384;
    reader.Read();
    FeedSig(loser, Fmt::S16, [&](int64_t, int) { return loserCode; }, 0, six);
    FeedSig(winner, Fmt::S16, [&](int64_t, int) { return winnerCode; }, 0, six);
    FeedSig(loser, Fmt::S16, [&](int64_t, int) { return loserCode; }, 0, six);
    auto r = reader.Read();
    const auto cur = Current(r);
    ASSERT_GE(cur.size(), 4u);
    for (const Pt& pt : cur) {
        EXPECT_NEAR(pt.mx[0], winnerCode / 32768.0, 1e-4) << "the loser's content reached the ring";
        EXPECT_NEAR(pt.mn[0], winnerCode / 32768.0, 1e-4);
    }

    loser.Close();                                        // a late teardown of the displaced session
    EXPECT_TRUE(winner.Holds());
    FeedSig(winner, Fmt::S16, [&](int64_t, int) { return winnerCode; }, 0, six);
    EXPECT_GE(Current(reader.Read()).size(), 4u) << "the loser's close must not silence the holder";

    winner.Close();
    EXPECT_FALSE(a.Holds());
    EXPECT_FALSE(b.Holds());
    FeedSig(a, Fmt::S16, [](int64_t, int) { return 8192; }, 0, six);
    FeedSig(b, Fmt::S16, [](int64_t, int) { return -16384; }, 0, six);
    EXPECT_TRUE(Current(reader.Read()).empty()) << "nobody holds the token: nothing may be written";
}

/**
 * TA1 (what tested): a producer that never opened (no token), and a producer that closed, each Feed; the reader sees nothing.
 * TA2 (user-observable): audio handed to the tap by a dying or not-yet-open session paints nothing.
 * TA3 (semantics): ownership (the token is taken at open and released at close; writes require it).
 */
TEST_F(LumRing, OwnerToken_UnopenedOrClosedProducerWritesNothing) {
    Reader reader; reader.Read();
    Producer p;
    const size_t six = FramesForSlices(48000, 6);
    FeedSig(p, Fmt::S16, [](int64_t, int) { return 4096; }, 0, six);
    EXPECT_TRUE(Current(reader.Read()).empty());
    ASSERT_TRUE(p.Open(48000, 2, Fmt::S16));
    p.Close();
    FeedSig(p, Fmt::S16, [](int64_t, int) { return 4096; }, 0, six);
    EXPECT_TRUE(Current(reader.Read()).empty());
}
