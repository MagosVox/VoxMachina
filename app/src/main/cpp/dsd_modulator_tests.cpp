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

// Host bench + tests for the PCM -> DSD modulator and its oversampler.
//
// Every TEST carries a TA1 / TA2 / TA3 block per Doctrine/test_attestation_charter.md:
//   TA1  the mechanical assertion,
//   TA2  the user-observable behaviour it protects,
//   TA3  the governing invariant.
// Figures are MEASURED here and printed with the "[bench]" prefix; nothing in this
// file claims anything about listening.

#define _USE_MATH_DEFINES
#include <gtest/gtest.h>

#include <algorithm>
#include <atomic>
#include <chrono>
#include <cmath>
#include <complex>
#include <cstdint>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <fstream>
#include <functional>
#include <limits>
#include <memory>
#include <new>
#include <stdexcept>
#include <string>
#include <tuple>
#include <vector>

#include "dsd_modulator.h"
#include "dsd_modulator_tables.h"
#include "dsd_oversampler.h"

using namespace voxmachina;

// ---------------------------------------------------------------------------
// Allocation census: replaces the global operator new for this binary so a test
// can prove that a call allocates nothing (admission, process, finish).
// ---------------------------------------------------------------------------
namespace {
std::atomic<bool> g_countAllocs{false};
std::atomic<size_t> g_allocCount{0};

struct AllocWindow {
    AllocWindow() {
        g_allocCount.store(0);
        g_countAllocs.store(true);
    }
    ~AllocWindow() { g_countAllocs.store(false); }
    size_t count() const { return g_allocCount.load(); }
};
}  // namespace

// noinline: g++ (-Wmismatched-new-delete under -Werror) inlines the replacement delete's free() into callers that
// still see the allocation as the library's operator new, and rejects the pair; out of line, each stays a pair.
__attribute__((noinline)) void* operator new(std::size_t n) {
    if (g_countAllocs.load(std::memory_order_relaxed)) g_allocCount.fetch_add(1, std::memory_order_relaxed);
    void* p = std::malloc(n == 0 ? 1 : n);
    if (p == nullptr) throw std::bad_alloc();
    return p;
}
__attribute__((noinline)) void operator delete(void* p) noexcept { std::free(p); }
__attribute__((noinline)) void operator delete(void* p, std::size_t) noexcept { std::free(p); }

// Test-only hook, reached through the friend declaration in DsdModulator: the production API
// carries no setter for it.
namespace voxmachina {
class DsdModulatorTestAccess {
public:
    /** Replaces the loop-input clamp (the bench provokes a genuine loop overload with it). */
    static void SetInputClamp(DsdModulator& m, double clamp) { m.inputClamp_ = clamp; }

    /** Completed bytes per channel the unit holds but has not delivered (the pending output queue). */
    static size_t QueuedBytes(const DsdModulator& m) { return m.fifoLen_ - m.fifoPos_; }

    /** Overwrites one lane's loop state: state[0] = first, state[1..7] = rest (the loop reads state[0..order-1]). */
    static void SeedLaneState(DsdModulator& m, int lane, double first, double rest) {
        double* s = m.ch_[static_cast<size_t>(lane)].state;
        s[0] = first;
        for (int k = 1; k < 8; ++k) s[k] = rest;
    }

    static double LaneState(const DsdModulator& m, int lane, int k) { return m.ch_[static_cast<size_t>(lane)].state[k]; }

    /**
     * Appends one lane's loop input (after headroom, oversampler and clamp, i.e. exactly what the quantiser
     * saw, BEFORE the leading trim, which only withholds delivered bytes) for the chunk the last process() ran.
     * One process() call of at most chunkFrames() frames runs exactly one chunk.
     */
    static void AppendLoopInput(const DsdModulator& m, int lane, std::vector<double>* out) {
        const auto& ch = m.ch_[static_cast<size_t>(lane)];
        out->insert(out->end(), ch.bits.begin(), ch.bits.begin() + static_cast<std::ptrdiff_t>(m.fifoLen_ * 8));
    }
};
}  // namespace voxmachina

namespace {

constexpr double kPi = 3.14159265358979323846;

// Power of a PCM full-scale sine seen in the +-1 bit domain: amplitude kHeadroom, power A^2/2.
constexpr double kPcmFullScalePower = DsdModulator::kHeadroomLinear * DsdModulator::kHeadroomLinear / 2.0;

constexpr uint32_t kDsd64 = 2822400;
constexpr uint32_t kDsd128 = 5644800;
constexpr uint32_t kDsd256 = 11289600;
constexpr uint32_t kDsd512 = 22579200;
constexpr uint32_t kDsd1024 = 45158400;

const char* RateName(uint32_t t) {
    switch (t) {
        case kDsd64: return "DSD64";
        case kDsd128: return "DSD128";
        case kDsd256: return "DSD256";
        case kDsd512: return "DSD512";
        case kDsd1024: return "DSD1024";
        default: return "DSD?";
    }
}

// ---------------------------------------------------------------------------
// FFT (real input via an N/2 complex transform) -- accurate twiddles, test-local.
// ---------------------------------------------------------------------------
using cd = std::complex<double>;

void FftInPlace(std::vector<cd>& a) {
    const size_t n = a.size();
    for (size_t i = 1, j = 0; i < n; ++i) {
        size_t bit = n >> 1;
        for (; j & bit; bit >>= 1) j ^= bit;
        j ^= bit;
        if (i < j) std::swap(a[i], a[j]);
    }
    std::vector<cd> tw(n / 2);
    for (size_t k = 0; k < n / 2; ++k) {
        const double ang = -2.0 * kPi * static_cast<double>(k) / static_cast<double>(n);
        tw[k] = cd(std::cos(ang), std::sin(ang));
    }
    for (size_t len = 2; len <= n; len <<= 1) {
        const size_t half = len / 2;
        const size_t step = n / len;
        for (size_t i = 0; i < n; i += len) {
            for (size_t j = 0; j < half; ++j) {
                const cd u = a[i + j];
                const cd v = a[i + j + half] * tw[j * step];
                a[i + j] = u + v;
                a[i + j + half] = u - v;
            }
        }
    }
}

/** One-sided spectrum bins 0..maxBin of a real signal x (size N, power of two). */
std::vector<cd> RealSpectrum(const std::vector<double>& x, size_t maxBin) {
    const size_t n = x.size();
    const size_t m = n / 2;
    std::vector<cd> z(m);
    for (size_t k = 0; k < m; ++k) z[k] = cd(x[2 * k], x[2 * k + 1]);
    FftInPlace(z);
    std::vector<cd> out(maxBin + 1);
    for (size_t k = 0; k <= maxBin && k <= m; ++k) {
        const cd zk = z[k % m];
        const cd zc = std::conj(z[(m - k) % m]);
        const cd e = 0.5 * (zk + zc);
        const cd o = (zk - zc) / cd(0.0, 2.0);
        const double ang = -2.0 * kPi * static_cast<double>(k) / static_cast<double>(n);
        out[k] = e + cd(std::cos(ang), std::sin(ang)) * o;
    }
    return out;
}

struct Spectrum {
    double toneDbfs = -300.0;      // 3-bin tone power, dB re PCM full-scale sine
    double noiseDbfs = -300.0;     // 20 Hz..20 kHz noise power excluding the tone, dB re PCM full-scale sine
    double lineDbfs = -300.0;      // strongest 3-bin in-band line excluding the tone
    double lineHz = 0.0;
};

double Db(double power) { return 10.0 * std::log10(std::max(power, 1e-300) / kPcmFullScalePower); }

/** Hann-windowed spectrum of N samples (values already +-1 or float64) at rate fs. toneBin < 0: no tone. */
Spectrum Analyse(std::vector<double> x, double fs, long toneBin) {
    const size_t n = x.size();
    for (size_t i = 0; i < n; ++i) {
        x[i] *= 0.5 - 0.5 * std::cos(2.0 * kPi * static_cast<double>(i) / static_cast<double>(n));
    }
    const size_t binHi = static_cast<size_t>(20000.0 * static_cast<double>(n) / fs);
    const size_t binLo = static_cast<size_t>(std::ceil(20.0 * static_cast<double>(n) / fs));
    const std::vector<cd> sp = RealSpectrum(x, binHi + 8);
    const double norm = 2.0 / (static_cast<double>(n) * 3.0 * static_cast<double>(n) / 8.0);
    auto p = [&](size_t k) { return std::norm(sp[k]) * norm; };

    Spectrum r;
    double noise = 0.0;
    double bestLine = 0.0;
    size_t bestBin = 0;
    for (size_t k = std::max<size_t>(binLo, 3); k <= binHi; ++k) {
        if (toneBin >= 0 && std::labs(static_cast<long>(k) - toneBin) <= 4) continue;
        noise += p(k);
        const double line = p(k - 1) + p(k) + p(k + 1);
        if (line > bestLine) {
            bestLine = line;
            bestBin = k;
        }
    }
    if (toneBin >= 0) {
        const size_t t = static_cast<size_t>(toneBin);
        r.toneDbfs = Db(p(t - 1) + p(t) + p(t + 1));
    }
    r.noiseDbfs = Db(noise);
    r.lineDbfs = Db(bestLine);
    r.lineHz = static_cast<double>(bestBin) * fs / static_cast<double>(n);
    return r;
}

std::vector<double> BitsToSignal(const std::vector<uint8_t>& bytes, size_t startBit, size_t n) {
    std::vector<double> x(n);
    for (size_t i = 0; i < n; ++i) {
        const size_t b = startBit + i;
        x[i] = ((bytes[b / 8] >> (7 - (b % 8))) & 1) ? 1.0 : -1.0;
    }
    return x;
}

// ---------------------------------------------------------------------------
// Signal sources and a driver that feeds the unit exactly as a reader would.
// ---------------------------------------------------------------------------
using Gen = std::function<float(size_t frame, int ch)>;

struct Capture {
    std::vector<std::vector<uint8_t>> bytes;  // per channel
    double seconds = 0.0;                     // time spent inside process()
};

Capture Feed(DsdModulator& m, size_t frames, const Gen& gen, size_t blockFrames = 2048, size_t outBudget = 4096,
         bool keepBytes = true) {
    Capture run;
    const int ch = m.channels();
    run.bytes.resize(static_cast<size_t>(ch));
    std::vector<float> pcm(blockFrames * static_cast<size_t>(ch));
    std::vector<uint8_t> out(outBudget * static_cast<size_t>(ch));
    size_t done = 0;
    while (done < frames) {
        const size_t n = std::min(blockFrames, frames - done);
        for (size_t i = 0; i < n; ++i)
            for (int c = 0; c < ch; ++c) pcm[i * static_cast<size_t>(ch) + static_cast<size_t>(c)] = gen(done + i, c);
        size_t off = 0;
        for (;;) {
            const auto t0 = std::chrono::steady_clock::now();
            const auto r = m.process(pcm.data() + off * static_cast<size_t>(ch), n - off, out.data(), outBudget);
            run.seconds += std::chrono::duration<double>(std::chrono::steady_clock::now() - t0).count();
            if (keepBytes) {
                for (int c = 0; c < ch; ++c) {
                    const uint8_t* src = out.data() + static_cast<size_t>(c) * r.bytesPerChannel;
                    run.bytes[static_cast<size_t>(c)].insert(run.bytes[static_cast<size_t>(c)].end(), src,
                                                             src + r.bytesPerChannel);
                }
            }
            off += r.framesConsumed;
            if (off >= n) break;
        }
        done += n;
    }
    // Pure drain: bytes completed by the last chunk but not yet delivered.
    for (;;) {
        const auto t0 = std::chrono::steady_clock::now();
        const auto r = m.process(nullptr, 0, out.data(), outBudget);
        run.seconds += std::chrono::duration<double>(std::chrono::steady_clock::now() - t0).count();
        if (r.bytesPerChannel == 0) break;
        if (keepBytes) {
            for (int c = 0; c < ch; ++c) {
                const uint8_t* src = out.data() + static_cast<size_t>(c) * r.bytesPerChannel;
                run.bytes[static_cast<size_t>(c)].insert(run.bytes[static_cast<size_t>(c)].end(), src, src + r.bytesPerChannel);
            }
        }
    }
    return run;
}

Gen Sine(double rate, double hz, double amp, int onlyChannel = -1, double phase = 0.0) {
    return [=](size_t i, int c) -> float {
        if (onlyChannel >= 0 && c != onlyChannel) return 0.0f;
        return static_cast<float>(amp * std::sin(2.0 * kPi * hz * static_cast<double>(i) / rate + phase));
    };
}

std::string CpuModel() {
    std::ifstream f("/proc/cpuinfo");
    std::string line;
    while (std::getline(f, line)) {
        if (line.rfind("model name", 0) == 0) {
            const auto pos = line.find(':');
            return pos == std::string::npos ? line : line.substr(pos + 2);
        }
    }
    return "unknown (no /proc/cpuinfo)";
}

size_t FftSizeFor(uint32_t target) {
    // ~2.7 Hz bins at every rate.
    switch (target) {
        case kDsd64: return size_t{1} << 20;
        case kDsd128: return size_t{1} << 21;
        case kDsd256: return size_t{1} << 22;
        case kDsd512: return size_t{1} << 23;
        default: return size_t{1} << 24;
    }
}

constexpr size_t kWarmBits = size_t{1} << 18;

/** Band (dB) inside which a recovered loop's in-band residue must match a fresh instance's (measured spread in the [bench] recovery rows). */
constexpr double kRecoveryBandDb = 0.5;

/** Coherent odd tone bin near 1 kHz and its frequency. */
std::pair<long, double> CoherentTone(uint32_t target, size_t n) {
    long bin = std::lround(1000.0 * static_cast<double>(n) / static_cast<double>(target));
    if ((bin & 1) == 0) ++bin;
    return {bin, static_cast<double>(bin) * static_cast<double>(target) / static_cast<double>(n)};
}

}  // namespace

// ===========================================================================
// Admission and refusal
// ===========================================================================

// TA1: Supports() returns the typed status for every supported pair, every
//      pair below the minimum oversampling ratio, every unsupported source,
//      target and channel count; the constructor throws on a refused pair.
// TA2: a DAC/rate/track combination that cannot be modulated within the
//      measured design range is refused with a named reason; the track is never
//      modulated outside it.
// TA3: typed refusal, never silent (a minimum oversampling ratio below which the
//      track is refused typed).
TEST(DsdModulatorAdmission, TypedStatusForEveryPair) {
    struct Case {
        uint32_t src, tgt;
        int ch;
        DsdModulatorStatus want;
    };
    const Case cases[] = {
        {44100, kDsd64, 2, DsdModulatorStatus::kOk},
        {48000, kDsd64, 2, DsdModulatorStatus::kOk},
        {96000, kDsd64, 2, DsdModulatorStatus::kOk},
        {192000, kDsd64, 2, DsdModulatorStatus::kOk},
        {352800, kDsd64, 2, DsdModulatorStatus::kOk},      // exactly 8x
        {384000, kDsd64, 2, DsdModulatorStatus::kOsrBelowMinimum},
        {705600, kDsd64, 2, DsdModulatorStatus::kOsrBelowMinimum},
        {768000, kDsd64, 2, DsdModulatorStatus::kOsrBelowMinimum},
        {705600, kDsd128, 2, DsdModulatorStatus::kOk},     // exactly 8x
        {768000, kDsd128, 2, DsdModulatorStatus::kOsrBelowMinimum},
        {768000, kDsd256, 2, DsdModulatorStatus::kOk},
        {705600, kDsd512, 2, DsdModulatorStatus::kOk},
        {768000, kDsd512, 1, DsdModulatorStatus::kOk},
        {22050, kDsd64, 2, DsdModulatorStatus::kOk},
        {32000, kDsd64, 2, DsdModulatorStatus::kUnsupportedSourceRate},
        {44101, kDsd64, 2, DsdModulatorStatus::kUnsupportedSourceRate},
        {8000, kDsd512, 2, DsdModulatorStatus::kUnsupportedSourceRate},
        {44100, kDsd1024, 2, DsdModulatorStatus::kOk},                 // DSD1024 is a modulator target
        {11025, kDsd1024, 2, DsdModulatorStatus::kOk},                 // the deepest chain: 12 x2 stages
        {12000, kDsd1024, 1, DsdModulatorStatus::kOk},
        {768000, kDsd1024, 2, DsdModulatorStatus::kOk},
        {44100, 90316800, 2, DsdModulatorStatus::kUnsupportedTargetRate},   // DSD2048 not offered
        {44100, 3000000, 2, DsdModulatorStatus::kUnsupportedTargetRate},
        {44100, kDsd64, 0, DsdModulatorStatus::kUnsupportedChannelCount},
        {44100, kDsd64, 3, DsdModulatorStatus::kUnsupportedChannelCount},
    };
    for (const auto& c : cases) {
        EXPECT_EQ(DsdModulator::Supports(c.src, c.tgt, c.ch), c.want)
            << "src=" << c.src << " tgt=" << c.tgt << " ch=" << c.ch;
        std::printf("[bench] admission src=%u target=%s ch=%d -> status %d\n", c.src, RateName(c.tgt), c.ch,
                    static_cast<int>(DsdModulator::Supports(c.src, c.tgt, c.ch)));
    }
    EXPECT_THROW(DsdModulator(768000, kDsd64, 2), std::invalid_argument);
    EXPECT_THROW(DsdModulator(32000, kDsd64, 2), std::invalid_argument);
    EXPECT_NO_THROW(DsdModulator(44100, kDsd64, 2));
}

// ===========================================================================
// Byte layout contract and chunking invariance
// ===========================================================================

// TA1: at digital silence the unit's bytes are bit-identical to a reference
//      loop written in the test from the generated tables and packed
//      MSB-first (first step = bit 7 of byte 0); the unit's first delivered byte is
//      the reference loop's byte number leadingTrimSteps()/8 (the leading delay is
//      discarded, the loop having run through it).
// TA2: the bits the DAC receives are in the order the transport expects; no
//      downstream bit reversal is needed, and a wrong order would play the
//      music backwards in time within every byte.
// TA3: MSB-first packing (DsdBitOrder default); charter.C5
//      (the layout is the Engine's native-DSD layout).
TEST(DsdModulatorLayout, MsbFirstMatchesReferenceLoopAtSilence) {
    for (uint32_t target : {kDsd64, kDsd128, kDsd256, kDsd512, kDsd1024}) {
        const dsdtables::LoopDesign* design = nullptr;
        for (const auto& d : dsdtables::kLoops) {
            if (d.bitRateHz == static_cast<long long>(target)) design = &d;
        }
        ASSERT_NE(design, nullptr);
        DsdModulator m(44100, target, 1);
        const size_t frames = 200;
        const auto run = Feed(m, frames, [](size_t, int) { return 0.0f; });
        const std::vector<uint8_t>& got = run.bytes[0];
        ASSERT_GE(got.size(), 40u);
        const size_t trimBytes = m.leadingTrimSteps() / 8;

        // Reference: zero input, zero state, error-feedback loop, MSB-first packing, from step 0.
        std::vector<double> s(9, 0.0);
        std::vector<uint8_t> ref(trimBytes + got.size(), 0);
        for (size_t bit = 0; bit < ref.size() * 8; ++bit) {
            const double w = s[0];
            const double v = 0.0 + w;
            const bool pos = v >= 0.0;
            const double e = (pos ? 1.0 : -1.0) - v;
            for (int k = 0; k < design->order; ++k) {
                s[k] = (s[k + 1] - design->a[k] * w) + design->b[k] * e;
            }
            s[design->order] = 0.0;
            if (pos) ref[bit / 8] |= static_cast<uint8_t>(0x80u >> (bit % 8));
        }
        size_t firstMismatch = got.size();
        for (size_t i = 0; i < got.size(); ++i) {
            if (got[i] != ref[trimBytes + i]) {
                firstMismatch = i;
                break;
            }
        }
        std::printf("[bench] layout-reference target=%s bytes=%zu trim_bytes=%zu first_mismatch_byte=%zu\n", RateName(target), got.size(), trimBytes, firstMismatch);
        EXPECT_GE(firstMismatch, 32u) << RateName(target) << ": the first 256 steps must match the reference loop exactly";
        EXPECT_EQ(got[0], ref[trimBytes]) << "the first delivered byte is the reference loop's byte after the trim";
        EXPECT_EQ(ref[0] & 0x80, 0x80) << "first step (v = 0 -> +1) must be bit 7 of byte 0 of the undiscarded stream";
    }
}

// TA1: for one input, the bytes are identical regardless of (a) how the input
//      is cut into calls, (b) how the output budget is cut, (c) mono vs the
//      same channel inside a stereo pair; the output is PLANAR and compacted:
//      for a call that produces fewer bytes than its budget the stride between
//      channel 0 and channel 1 equals the bytes produced.
// TA2: the stream delivered to the DAC does not depend on buffer sizes the
//      pipeline happens to use; a chunk seam never injects a discontinuity.
// TA3: loop instance continuity within a track;
//      (reader contract: DsdByteReader.readBytes planar [ch0 N][ch1 N]).
//      Mutation: process() writes channel 1 at the budget stride instead of the
//      produced stride, or restarts the loop at a call seam -> bytes differ.
TEST(DsdModulatorLayout, ChunkingInvarianceAndPlanarCompaction) {
    for (uint32_t source : {44100u, 48000u, 96000u}) {
        const uint32_t target = kDsd128;
        const size_t frames = 4000;
        auto gen = [&](size_t i, int c) -> float {
            return static_cast<float>(0.7 * std::sin(2.0 * kPi * (c == 0 ? 997.0 : 3331.0) * static_cast<double>(i) / source));
        };
        // Reference: stereo, large blocks.
        DsdModulator ref(source, target, 2);
        const Capture base = Feed(ref, frames, gen, 2048, 4096);
        // (a)+(b): tiny blocks and tiny budgets (odd sizes).
        DsdModulator odd(source, target, 2);
        const Capture oddRun = Feed(odd, frames, gen, 7, 5);
        EXPECT_EQ(base.bytes[0].size(), oddRun.bytes[0].size()) << source;
        EXPECT_EQ(base.bytes, oddRun.bytes) << "chunking changed the bytes at source " << source;
        // (c): mono equals channel 0 of the stereo pair.
        DsdModulator mono(source, target, 1);
        const Capture monoRun = Feed(mono, frames, [&](size_t i, int) { return gen(i, 0); }, 333, 100);
        EXPECT_EQ(monoRun.bytes[0], base.bytes[0]);
        // Planar compaction when fewer bytes are produced than the budget.
        std::vector<float> pcm(frames * 2);
        for (size_t i = 0; i < frames; ++i) {
            pcm[2 * i] = gen(i, 0);
            pcm[2 * i + 1] = gen(i, 1);
        }
        DsdModulator pl(source, target, 2);
        std::vector<uint8_t> outp(65536 * 2, 0xEE);
        const auto rp = pl.process(pcm.data(), frames, outp.data(), 65536);
        ASSERT_EQ(rp.framesConsumed, frames);
        ASSERT_LE(rp.bytesPerChannel, 65536u);
        ASSERT_GE(rp.bytesPerChannel, 64u);
        for (size_t i = 0; i < rp.bytesPerChannel; ++i) {
            ASSERT_EQ(outp[i], base.bytes[0][i]) << "planar ch0 byte " << i;
            ASSERT_EQ(outp[rp.bytesPerChannel + i], base.bytes[1][i]) << "planar ch1 byte " << i;
        }
    }
}

// TA1: reset() returns the unit to a state byte-identical to a freshly built
//      one: the bytes produced after reset() equal a new instance's bytes for
//      the same input, including the leading-delay trim.
// TA2: after a seek or a track change the stream begins from a settled zero
//      state; no residue of the previous position survives.
// TA3: the loop resets at every splice and seek from a settled zero state.
TEST(DsdModulatorSplice, ResetEqualsFreshInstance) {
    for (uint32_t source : {44100u, 48000u}) {
        for (uint32_t target : {kDsd64, kDsd256}) {
            auto loud = Sine(source, 1234.5, 0.9);
            auto quiet = Sine(source, 777.0, 0.3);
            DsdModulator used(source, target, 2);
            Feed(used, 5000, loud);                  // dirty every state (Feed drains fully: a reset with bytes still queued is DsdModulatorSplice.ResetDiscardsAPendingOutputQueue)
            used.reset();
            DsdModulator fresh(source, target, 2);
            const Capture a = Feed(used, 3000, quiet);
            const Capture b = Feed(fresh, 3000, quiet);
            EXPECT_EQ(a.bytes, b.bytes) << RateName(target) << " src " << source;
        }
    }
}

// ===========================================================================
// Oversampler: front-end figures (vi)
// ===========================================================================

namespace {

struct Response {
    double stopDb;
    double rippleDb;
};

double RatioDb(double v) { return 20.0 * std::log10(std::max(v, 1e-300)); }

/** Halfband interpolator figures from the as-built taps; rho = carried edge / stage input rate. */
Response HalfbandFigures(const std::vector<double>& c, double rho) {
    auto mag = [&](double f) {
        double h = 1.0;
        for (size_t j = 0; j < c.size(); ++j) h += 2.0 * c[j] * std::cos(2.0 * kPi * f * static_cast<double>(2 * j + 1));
        return std::fabs(h) / 2.0;
    };
    Response r{300.0, 0.0};
    for (int i = 0; i <= 4096; ++i) r.rippleDb = std::max(r.rippleDb, std::fabs(RatioDb(mag(rho / 2.0 * i / 4096.0))));
    double worst = 0.0;
    for (int i = 0; i <= 16384; ++i) worst = std::max(worst, mag((1.0 - rho) / 2.0 + (0.5 - (1.0 - rho) / 2.0) * i / 16384.0));
    r.stopDb = -RatioDb(worst);
    return r;
}

/**
 * |H|/2 of a symmetric linear-phase x2 interpolator (taps h, length 2M+1, DC gain 2) at f cycles per OUTPUT sample.
 * Direct cosine sum: independent of the unit's polyphase kernel.
 */
double FirMag(const std::vector<double>& h, double f) {
    const size_t m = (h.size() - 1) / 2;
    double acc = h[m];
    for (size_t i = 1; i <= m; ++i) acc += 2.0 * h[m + i] * std::cos(2.0 * kPi * f * static_cast<double>(i));
    return std::fabs(acc) / 2.0;
}

}  // namespace

// TA1: the whole shaped interpolation chain meets its design figures, measured from the as-built taps by direct
//      DTFT (independent of the unit's kernels), in both families and across the reachable stage depths (sources
//      11025/12000 to DSD1024 reach the deepest stages):
//        (a) the 44.1 kHz family's stage 0 is the general FIR (2M+1 = 681 taps, DC gain 2, symmetric): passband
//            deviation over 0..0.4535*S <= kTailPassRippleDb, response <= -(kTailStopAttenDb - 4) dB from
//            (1 - 0.4535)*S upward AND from the declared stop edge kStage0StopEdgeHz44 upward;
//        (b) the 48 kHz family's 147/80 prototype: 330 taps per phase, the same two stopband figures from
//            kRationalStopEdgeHz upward, passband deviation <= 2.8e-6 dB;
//        (c) EVERY later halfband stage: stopband >= kTailStopAttenDb and passband deviation <=
//            kTailPassRippleDb, each sized to the ABSOLUTE stop edge of the stage in front of it
//            (rho_s = edge / (stage-0-family rate * 2^s)); a later stage sized to the content edge alone
//            fails here at the first stage whose input octave carries the edge.
// TA2: the chain adds no image of the carried top octave below the stage-0 stopband, and no stage passes the
//      listener's band with measurable ripple: what the loop is handed is the programme, band-limited
//      where the design says, with no leak the loop would then fold into the stream.
// TA3: soxr-class stage-0 placement (libsoxr VHQ as acceptance) and later stages sized to
//      the stage in front, tools/dsd_filter_design.py (the as-built taps equal the designed taps; the sizing
//      constants come from the generated header, never restated here). Mutation: stage 0 replaced by the old
//      halfband, or a later halfband sized to the content edge again -> a figure below the ceiling.
TEST(DsdOversamplerFilters, FrontEndAndStageFigures) {
    const double passFraction = 20000.0 / 44100.0;
    const double tailStop = dsdtables::kTailStopAttenDb;
    const double edgeGuard = dsdtables::kTailStopAttenDb - 4.0;   // the generator's own assertion on a stage's declared edge
    // 147/80 prototype, evaluated by direct DTFT on dense grids.
    auto plan48 = DsdInterpolationPlan::Create(48000, kDsd64);
    ASSERT_NE(plan48, nullptr);
    const std::vector<double> h = plan48->rationalPrototype();
    ASSERT_EQ(h.size(), static_cast<size_t>(plan48->rationalTapsPerPhase()) * 147u);
    ASSERT_EQ(plan48->rationalTapsPerPhase(), 330);
    auto resp = [&](double f /*cycles per sample at 147*S*/) {
        // Goertzel-free direct sum (33.8k taps) -- grid is a few thousand points.
        double re = 0.0, im = 0.0;
        for (size_t i = 0; i < h.size(); ++i) {
            const double a = -2.0 * kPi * f * static_cast<double>(i);
            re += h[i] * std::cos(a);
            im += h[i] * std::sin(a);
        }
        return std::sqrt(re * re + im * im) / 147.0;
    };
    double ripple = 0.0;
    for (int i = 0; i <= 2000; ++i) ripple = std::max(ripple, std::fabs(RatioDb(resp(passFraction / 147.0 * i / 2000.0))));
    auto worstFrom = [&](double startRel /*cycles per sample at 147*S*/) {
        double worst = 0.0;
        for (int i = 0; i <= 6000; ++i) {
            // dense near the edge, coarse out to the half-rate: quadratic spacing
            const double u = static_cast<double>(i) / 6000.0;
            worst = std::max(worst, resp(startRel + (0.5 - startRel) * u * u));
        }
        return -RatioDb(worst);
    };
    const double stopContent = worstFrom((1.0 - passFraction) / 147.0);
    const double stopEdge = worstFrom(dsdtables::kRationalStopEdgeHz / (48000.0 * 147.0));
    std::printf("[bench] front-end 48k-family 147/80: taps/phase=%d total=%zu passband_ripple_dB=%.7f stopband_atten_dB=%.2f beyond_edge_%.0fHz_atten_dB=%.2f\n",
                plan48->rationalTapsPerPhase(), h.size(), ripple, stopContent, dsdtables::kRationalStopEdgeHz, stopEdge);
    EXPECT_LE(ripple, 2.8e-6);
    EXPECT_GE(stopContent, edgeGuard);
    // The declared edge sits on a slope of about 0.5 dB per Hz: the generator reads it on a 3.4 Hz FFT grid (-186.8 dB),
    // the exact edge frequency read here is a point value 1.7 dB higher. The ceiling is the tail figure less 5 dB; the
    // content-edge row above carries the -(kTailStopAttenDb - 4) figure.
    EXPECT_GE(stopEdge, tailStop - 5.0);

    // Every x2 stage of both families, down to the deepest reachable stage (11025 / 12000 -> DSD1024, all 12 x2 stages).
    for (uint32_t source : {44100u, 48000u, 11025u, 12000u}) {
        auto plan = DsdInterpolationPlan::Create(source, kDsd1024);
        ASSERT_NE(plan, nullptr);
        const bool rational = plan->hasRationalFrontEnd();
        for (int s = 0; s < plan->halfbandStageCount(); ++s) {
            if (plan->stageIsGeneralFir(s)) {
                // Only the 44.1 kHz family's stage 0; the response is read in cycles per OUTPUT sample (rate 2S).
                ASSERT_FALSE(rational);
                ASSERT_EQ(s, 0);
                const std::vector<double> fir = plan->generalFirTaps(s);
                ASSERT_EQ(fir.size(), static_cast<size_t>(plan->halfbandLength(s)));
                ASSERT_EQ(fir.size(), 681u);
                EXPECT_TRUE(plan->halfbandTaps(s).empty());
                double sum = 0.0;
                for (size_t i = 0; i < fir.size(); ++i) {
                    sum += fir[i];
                    EXPECT_EQ(fir[i], fir[fir.size() - 1 - i]) << "linear phase: tap " << i;
                }
                EXPECT_NEAR(sum, 2.0, 1e-12) << "DC gain of the x2 interpolator";
                double rip = 0.0;
                for (int i = 0; i <= 4096; ++i) rip = std::max(rip, std::fabs(RatioDb(FirMag(fir, passFraction / 2.0 * i / 4096.0))));
                double stopA = 0.0, stopB = 0.0;
                const double edgeRel = dsdtables::kStage0StopEdgeHz44 / 44100.0;
                for (int i = 0; i <= 40000; ++i) {
                    const double u = static_cast<double>(i) / 40000.0;
                    stopA = std::max(stopA, FirMag(fir, (1.0 - passFraction) / 2.0 + (0.5 - (1.0 - passFraction) / 2.0) * u));
                    stopB = std::max(stopB, FirMag(fir, edgeRel / 2.0 + (0.5 - edgeRel / 2.0) * u));
                }
                std::printf("[bench] fir-stage src=%u stage=0 taps=%zu passband_ripple_dB=%.3e stopband_atten_dB=%.2f beyond_edge_%.0fHz_atten_dB=%.2f\n", source,
                            fir.size(), rip, -RatioDb(stopA), dsdtables::kStage0StopEdgeHz44, -RatioDb(stopB));
                EXPECT_LE(rip, dsdtables::kTailPassRippleDb) << "src " << source;
                EXPECT_GE(-RatioDb(stopA), edgeGuard) << "src " << source;
                EXPECT_GE(-RatioDb(stopB), edgeGuard) << "src " << source;
                continue;
            }
            // Halfband stage s: its input rate is (family base rate) * 2^s; the carried edge it must pass is the
            // absolute stop edge of the stage in front of it.
            const double baseRate = rational ? 48000.0 * 147.0 / 80.0 : 44100.0;
            const double edgeHz = rational ? dsdtables::kRationalStopEdgeHz : dsdtables::kStage0StopEdgeHz44;
            const Response r = HalfbandFigures(plan->halfbandTaps(s), edgeHz / (baseRate * std::pow(2.0, s)));
            std::printf("[bench] halfband src=%u stage=%d taps=%d passband_ripple_dB=%.7f stopband_atten_dB=%.2f\n", source, s,
                        plan->halfbandLength(s), r.rippleDb, r.stopDb);
            EXPECT_GE(r.stopDb, tailStop) << "src " << source << " stage " << s;
            EXPECT_LE(r.rippleDb, dsdtables::kTailPassRippleDb) << "src " << source << " stage " << s;
        }
    }
}

// TA1: a 15 kHz sine through the oversampler alone (both families) reproduces
//      its amplitude within 0.001 dB and leaves no spectral line (images, rate
//      conversion products) above -120 dB re the tone over 20 Hz..1 MHz.
// TA2: the interpolation chain adds no in-band (20 Hz..20 kHz) artifact of its
//      own beyond the printed strongest-spur figure, and the 48 kHz family is
//      converted exactly (no phase-truncation line above that figure).
// TA3: the chain's in-band artifact figure is measured, not claimed.
TEST(DsdOversamplerFilters, ToneAmplitudeAndImageResidue) {
    for (uint32_t source : {44100u, 48000u, 96000u, 192000u}) {
        const uint32_t target = kDsd64;
        auto plan = DsdInterpolationPlan::Create(source, target);
        ASSERT_NE(plan, nullptr);
        const size_t n = size_t{1} << 20;
        auto [bin, hz] = CoherentTone(target, n);
        // Pick a tone near 15 kHz instead of 1 kHz for the image test.
        long bin15 = std::lround(15000.0 * static_cast<double>(n) / target) | 1;
        const double f = static_cast<double>(bin15) * target / static_cast<double>(n);
        (void)bin;
        (void)hz;
        DsdOversampler os(plan);
        std::vector<double> in(plan->chunkFrames()), chunkOut(plan->maxOutputSamples());
        std::vector<double> sig;
        sig.reserve(n + (size_t{1} << 17));
        size_t frame = 0;
        while (sig.size() < n + (size_t{1} << 17)) {
            for (size_t i = 0; i < in.size(); ++i, ++frame) in[i] = std::sin(2.0 * kPi * f * static_cast<double>(frame) / source);
            const size_t got = os.process(in.data(), in.size(), chunkOut.data());
            sig.insert(sig.end(), chunkOut.begin(), chunkOut.begin() + static_cast<long>(got));
        }
        std::vector<double> x(sig.begin() + (1 << 17), sig.begin() + (1 << 17) + static_cast<long>(n));
        for (size_t i = 0; i < n; ++i) x[i] *= 0.5 - 0.5 * std::cos(2.0 * kPi * static_cast<double>(i) / static_cast<double>(n));
        const size_t binMax = static_cast<size_t>(1.0e6 * static_cast<double>(n) / target);
        const auto sp = RealSpectrum(x, binMax + 4);
        const double norm = 2.0 / (static_cast<double>(n) * 3.0 * static_cast<double>(n) / 8.0);
        auto p = [&](size_t k) { return std::norm(sp[k]) * norm; };
        const size_t t = static_cast<size_t>(bin15);
        const double tone = p(t - 1) + p(t) + p(t + 1);   // unit amplitude sine -> 0.5
        double worst = 0.0;
        for (size_t k = 3; k <= binMax; ++k) {
            if (std::labs(static_cast<long>(k) - bin15) <= 4) continue;
            worst = std::max(worst, p(k - 1) + p(k) + p(k + 1));
        }
        const double ampErrDb = 10.0 * std::log10(tone / 0.5);
        const double spurDb = 10.0 * std::log10(worst / tone);
        std::printf("[bench] oversampler src=%u target=DSD64 tone=15k amplitude_error_dB=%.6f strongest_spur_dBc(20Hz..1MHz)=%.1f group_delay_ms=%.3f\n",
                    source, ampErrDb, spurDb, plan->groupDelaySeconds() * 1e3);
        EXPECT_LT(std::fabs(ampErrDb), 0.001) << source;
        EXPECT_LT(spurDb, -120.0) << source;
    }
}

// TA1: after the last real frame, tailFlushFrames() zero frames make the chain
//      emit its whole memory: the final samples of the flushed output are
//      below 1e-9 (-180 dBFS), while with half that flush they are still at signal level.
// TA2: the last milliseconds of a track are delivered, not dropped inside the
//      interpolation chain at the end of the stream.
// TA3: per-track loop instance (the tail of a track belongs to it)
//      and track boundaries (no sample dropped at a splice).
TEST(DsdOversamplerFilters, TailFlushEmptiesTheChain) {
    for (uint32_t source : {44100u, 48000u, 192000u}) {
        auto plan = DsdInterpolationPlan::Create(source, kDsd128);
        ASSERT_NE(plan, nullptr);
        const size_t flush = plan->tailFlushFrames();
        auto run = [&](size_t zeros) {
            DsdOversampler os(plan);
            std::vector<double> in(plan->chunkFrames()), out(plan->maxOutputSamples()), all;
            const size_t total = 2000 + zeros;
            for (size_t done = 0; done < total;) {
                const size_t n = std::min(in.size(), total - done);
                for (size_t i = 0; i < n; ++i) in[i] = (done + i < 2000) ? 0.9 * std::sin(0.3 * static_cast<double>(done + i)) : 0.0;
                const size_t got = os.process(in.data(), n, out.data());
                all.insert(all.end(), out.begin(), out.begin() + static_cast<long>(got));
                done += n;
            }
            return all;
        };
        const std::vector<double> full = run(flush);
        const size_t guard = 4 * (plan->outputBound(1));   // a few frames' worth of outputs
        double tailMax = 0.0;
        for (size_t i = full.size() - guard; i < full.size(); ++i) tailMax = std::max(tailMax, std::fabs(full[i]));
        const std::vector<double> shortRun = run(flush / 2);
        double shortTail = 0.0;
        for (size_t i = shortRun.size() - guard; i < shortRun.size(); ++i) shortTail = std::max(shortTail, std::fabs(shortRun[i]));
        std::printf("[bench] tail-flush src=%u flush_frames=%zu (%.3f ms) final_samples_max_abs=%.3e half_flush_final_max_abs=%.3e\n", source, flush,
                    1e3 * static_cast<double>(flush) / source, tailMax, shortTail);
        EXPECT_LT(tailMax, 1e-9) << source;   // -180 dB re full scale; the chain is empty for every practical purpose
        EXPECT_GT(shortTail, 0.0) << source;
    }
}

// ===========================================================================
// Quality bench: in-band noise floor (i)
// ===========================================================================

class DsdModulatorNoise : public ::testing::TestWithParam<std::tuple<uint32_t, uint32_t>> {};

// TA1: for each permitted (target, source) pair, a coherent 1 kHz sine at
//      -6.02 dBFS yields a tone within 0.02 dB of nominal and an in-band
//      (20 Hz..20 kHz) noise-plus-distortion power at or below the per-rate ceiling
//      of the shaped loops (DSD64 -142, DSD128 / DSD256 / DSD512 / DSD1024 -156 dBFS).
// TA2: the DSD stream carries the program with a measured noise floor: the
//      in-band error of the delivered stream is bounded by the printed figure.
// TA3: order/topology/OBG chosen against a measured floor;
//      figures measured on the bench.
TEST_P(DsdModulatorNoise, InBandFloorAtMinusSixDbfs) {
    const uint32_t target = std::get<0>(GetParam());
    const uint32_t source = std::get<1>(GetParam());
    const size_t n = FftSizeFor(target);
    auto [bin, hz] = CoherentTone(target, n);
    DsdModulator m(source, target, 1);
    const size_t bitsNeeded = n + kWarmBits + 4096;
    const size_t frames = bitsNeeded * source / target + 4096;
    const Capture run = Feed(m, frames, Sine(source, hz, 0.5));
    ASSERT_GE(run.bytes[0].size() * 8, kWarmBits + n);
    // The stream starts at the first real sample (the leading delay is discarded), so the window at
    // kWarmBits of the undiscarded stream starts leadingTrimSteps() earlier.
    const Spectrum sp = Analyse(BitsToSignal(run.bytes[0], kWarmBits - m.leadingTrimSteps(), n), target, bin);
    std::printf("[bench] noise target=%s order=%d src=%u tone=%.1fHz tone_dBFS=%.3f noise_20Hz-20kHz_dBFS=%.2f snr_dB=%.2f strongest_line_dBFS=%.1f@%.0fHz overloads=%llu clips=%llu\n",
                RateName(target), m.loopOrder(), source, hz, sp.toneDbfs, sp.noiseDbfs, sp.toneDbfs - sp.noiseDbfs, sp.lineDbfs, sp.lineHz,
                static_cast<unsigned long long>(m.overloadCount()), static_cast<unsigned long long>(m.clipCount()));
    EXPECT_NEAR(sp.toneDbfs, -6.0206, 0.02);
    // Per-rate ceilings of the shaped loops, about 4 dB above the lowest measured floor of the pairs below (3.7 dB at DSD128) (44.1 kHz source:
    // DSD64 -146.1, DSD128 -159.7, DSD256 / DSD512 / DSD1024 -160.1 dBFS): a regression to a weaker loop
    // (about -119.5 dBFS at DSD64, -148.4 dBFS at DSD128) cannot hide under a loose bound.
    const double ceiling = (target == kDsd64) ? -142.0 : -156.0;
    EXPECT_LE(sp.noiseDbfs, ceiling);
    EXPECT_EQ(m.overloadCount(), 0u);
    EXPECT_EQ(m.clipCount(), 0u);
}

static std::vector<std::tuple<uint32_t, uint32_t>> NoiseCases() {
    std::vector<std::tuple<uint32_t, uint32_t>> v;
    for (uint32_t target : {kDsd64, kDsd128, kDsd256, kDsd512, kDsd1024}) {
        for (uint32_t source : {44100u, 96000u, 192000u, 48000u, 768000u}) {
            if (DsdModulator::Supports(source, target, 1) == DsdModulatorStatus::kOk) v.emplace_back(target, source);
        }
    }
    return v;
}

INSTANTIATE_TEST_SUITE_P(PerPair, DsdModulatorNoise, ::testing::ValuesIn(NoiseCases()),
                         [](const ::testing::TestParamInfo<std::tuple<uint32_t, uint32_t>>& info) {
                             return std::string(RateName(std::get<0>(info.param))) + "_from_" + std::to_string(std::get<1>(info.param));
                         });

// ===========================================================================
// Stability (ii)
// ===========================================================================

class DsdModulatorStability : public ::testing::TestWithParam<uint32_t> {};

// TA1: over 10 s of stereo signal the loop reports overloadCount() == 0 at
//      (a) 0 dBFS PCM full scale (loop input 0.5) and (b) the headroom-scaled
//      loop ceiling (PCM amplitude kInputClamp / headroom), and 1 s each of: DC
//      +-1.0, a full-scale square, and full-scale uniform noise. For (c) a PCM
//      amplitude far beyond (3.0, content above the clamp) NO zero is required:
//      the input clamp takes the excess (clipCount() > 0), nothing
//      is non-finite, every overload is a counted event, and the loop RECOVERS:
//      a 0 dBFS 1 kHz passage of 1.5 s fed straight after, on the SAME instance,
//      adds 0 overloads and its in-band noise-plus-distortion matches a fresh
//      instance's within the printed band (a 0 dBFS tone of nominal level).
// TA2: stability is owed up to the clamp and on the synthetic battery: loud passages, hard-clipped masters and DC
//      never cause the loop to blow up into a burst of garbage in the DSD
//      stream; content held at or above the clamp may overload the loop, and
//      then the listener is told (every overload is counted for the E19 confession (loop-stability resets);
//      clips are counted in the diagnostics) and the very next music is clean.
// TA3: dsd_modulator.h "Stability" and
//      "Overload" (the counter is cumulative and never silent).
//      Mutation: the overload branch does not zero the lane state (the
//      loop stays past the threshold and keeps counting) -> the recovery
//      passage adds overloads and the residue departs.
TEST_P(DsdModulatorStability, TenSecondsAtFullScaleAndBeyond) {
    const uint32_t target = GetParam();
    const uint32_t source = 44100;
    auto runCase = [&](const char* name, size_t seconds, const Gen& gen, bool aboveClamp) {
        auto m = std::make_unique<DsdModulator>(source, target, 2);
        Feed(*m, static_cast<size_t>(source) * seconds, gen, 4096, 8192, /*keepBytes=*/false);
        std::printf("[bench] stability target=%s case=%s seconds=%zu overloads=%llu clip_steps=%llu non_finite=%llu\n", RateName(target), name,
                    seconds, static_cast<unsigned long long>(m->overloadCount()), static_cast<unsigned long long>(m->clipCount()),
                    static_cast<unsigned long long>(m->nonFiniteCount()));
        EXPECT_EQ(m->nonFiniteCount(), 0u) << name;
        if (aboveClamp) {
            EXPECT_GT(m->clipCount(), 0u) << name << ": the clamp, not the loop, takes the excess";
        } else {
            EXPECT_EQ(m->overloadCount(), 0u) << name;
        }
        return m;
    };
    auto two = [&](double hzL, double hzR, double amp) {
        return [=](size_t i, int c) -> float {
            return static_cast<float>(amp * std::sin(2.0 * kPi * (c == 0 ? hzL : hzR) * static_cast<double>(i) / source));
        };
    };
    runCase("sine_0dBFS_1k+19.3k", 10, two(1000.0, 19300.0, 1.0), false);
    runCase("sine_loop_ceiling_1k+19.3k", 10, two(1000.0, 19300.0, DsdModulator::kInputClamp / DsdModulator::kHeadroomLinear), false);
    {
        // Content above the clamp: overloads are allowed, counted, and recovered from.
        const auto over = runCase("sine_x3.0_1k+19.3k", 10, two(1000.0, 19300.0, 3.0), true);
        const uint64_t overloadsAfterOverPassage = over->overloadCount();
        const size_t n = FftSizeFor(target);
        const auto [bin, hz] = CoherentTone(target, n);
        const size_t frames = static_cast<size_t>(source) * 3 / 2;   // 1.5 s, at least 1 s
        ASSERT_GE((frames * (target / source)), kWarmBits + n + 4096);
        const Gen zeroDb = Sine(source, hz, 1.0);
        const Capture recovered = Feed(*over, frames, zeroDb);
        DsdModulator fresh(source, target, 2);
        const Capture reference = Feed(fresh, frames, zeroDb);
        EXPECT_EQ(over->overloadCount(), overloadsAfterOverPassage) << "the recovery passage adds no overload";
        EXPECT_EQ(fresh.overloadCount(), 0u);
        EXPECT_EQ(over->nonFiniteCount(), 0u);
        for (int lane = 0; lane < 2; ++lane) {
            const auto l = static_cast<size_t>(lane);
            ASSERT_GE(recovered.bytes[l].size() * 8, kWarmBits + n);
            ASSERT_GE(reference.bytes[l].size() * 8, kWarmBits + n);
            const Spectrum after = Analyse(BitsToSignal(recovered.bytes[l], kWarmBits, n), target, bin);
            const Spectrum clean = Analyse(BitsToSignal(reference.bytes[l], kWarmBits - fresh.leadingTrimSteps(), n), target, bin);
            std::printf("[bench] recovery target=%s lane=%d overloads_before=%llu tone_dBFS=%.3f/%.3f noise_20Hz-20kHz_dBFS=%.2f(recovered)/%.2f(fresh) diff_dB=%.2f\n",
                        RateName(target), lane, static_cast<unsigned long long>(overloadsAfterOverPassage), after.toneDbfs, clean.toneDbfs,
                        after.noiseDbfs, clean.noiseDbfs, after.noiseDbfs - clean.noiseDbfs);
            EXPECT_NEAR(after.toneDbfs, 0.0, 0.02) << "lane " << lane;
            EXPECT_NEAR(clean.toneDbfs, 0.0, 0.02) << "lane " << lane;
            EXPECT_NEAR(after.noiseDbfs, clean.noiseDbfs, kRecoveryBandDb) << "lane " << lane << ": the recovered loop's residue is the fresh loop's";
        }
    }
    runCase("dc_plus_minus_1.0", 1, [](size_t i, int c) -> float { return (c == 0) ? 1.0f : -1.0f + 0.0f * static_cast<float>(i); }, false);
    runCase("square_0dBFS_997Hz", 1, [](size_t i, int c) -> float {
        const double ph = std::fmod(997.0 * static_cast<double>(i) / source + (c ? 0.25 : 0.0), 1.0);
        return ph < 0.5 ? 1.0f : -1.0f;
    }, false);
    runCase("uniform_noise_full_scale", 1, [](size_t i, int c) -> float {
        uint64_t z = (i + 1) * 0x9E3779B97F4A7C15ull + static_cast<uint64_t>(c) * 0xD1B54A32D192ED03ull;
        z = (z ^ (z >> 30)) * 0xBF58476D1CE4E5B9ull;
        z = (z ^ (z >> 27)) * 0x94D049BB133111EBull;
        z ^= z >> 31;
        return static_cast<float>(static_cast<double>(z >> 11) / 9007199254740992.0 * 2.0 - 1.0);
    }, false);
}

INSTANTIATE_TEST_SUITE_P(PerRate, DsdModulatorStability, ::testing::Values(kDsd64, kDsd128, kDsd256, kDsd512, kDsd1024),
                         [](const ::testing::TestParamInfo<uint32_t>& info) { return std::string(RateName(info.param)); });

// TA1: non-finite input samples are replaced by zero and counted; the loop
//      stays finite (overloadCount 0, bytes keep a ~50% density at silence);
//      a test-only hook (friend access) that lifts the input clamp provokes a genuine loop overload,
//      which is counted, and the unit recovers (valid, finite output after).
// TA2: a corrupt sample in a file never turns the rest of the track into
//      noise, and a loop failure is never silent: the caller can read it.
// TA3: a runtime failure is named, never silent.
TEST(DsdModulatorFaults, NonFiniteAndOverloadAreCountedNotSilent) {
    DsdModulator m(44100, kDsd64, 1);
    auto bad = [](size_t i, int) -> float {
        if (i == 100) return std::nanf("");
        if (i == 200) return std::numeric_limits<float>::infinity();
        return 0.25f;
    };
    const Capture run = Feed(m, 2000, bad);
    EXPECT_EQ(m.nonFiniteCount(), 2u);
    EXPECT_EQ(m.overloadCount(), 0u);
    size_t ones = 0;
    for (uint8_t b : run.bytes[0]) ones += static_cast<size_t>(__builtin_popcount(b));
    const double density = static_cast<double>(ones) / static_cast<double>(run.bytes[0].size() * 8);
    EXPECT_GT(density, 0.05);
    EXPECT_LT(density, 0.95);

    // Provoke a real overload: lift the clamp and drive past the stable range.
    DsdModulator hot(44100, kDsd64, 1);
    DsdModulatorTestAccess::SetInputClamp(hot, 5.0);
    Feed(hot, 4000, [](size_t, int) { return 1.9f; });   // loop input 0.95 DC: beyond the 8th-order (DSD64) stable range
    EXPECT_GT(hot.overloadCount(), 0u);
    const uint64_t before = hot.overloadCount();
    hot.reset();
    DsdModulatorTestAccess::SetInputClamp(hot, DsdModulator::kInputClamp);
    Feed(hot, 4000, Sine(44100, 1000.0, 1.0));
    EXPECT_EQ(hot.overloadCount(), before) << "recovered loop must stay stable after reset";
}

// ===========================================================================
// Idle (iii)
// ===========================================================================

class DsdModulatorIdle : public ::testing::TestWithParam<uint32_t> {};

// TA1: with digital silence (and, separately, with a -80 dBFS DC offset) the
//      strongest 3-bin in-band line (20 Hz..20 kHz) is printed; at exact
//      silence it is at or below -110 dBFS, and with the offset at or below
//      -100 dBFS.
// TA2: a paused or silent passage carries no in-band line above the printed
//      idle line level (digital silence <= -110 dBFS, -80 dBFS offset <= -100 dBFS).
// TA3: the idle-tone treatment is stated and measured.
TEST_P(DsdModulatorIdle, StrongestInBandLine) {
    const uint32_t target = GetParam();
    const size_t n = FftSizeFor(target);
    for (double dc : {0.0, 1e-4}) {
        DsdModulator m(44100, target, 1);
        const size_t frames = (n + kWarmBits + 4096) * 44100 / target + 4096;
        const Capture run = Feed(m, frames, [dc](size_t, int) { return static_cast<float>(dc); });
        const Spectrum sp = Analyse(BitsToSignal(run.bytes[0], kWarmBits - m.leadingTrimSteps(), n), target, -1);
        std::printf("[bench] idle target=%s input=%s noise_20Hz-20kHz_dBFS=%.2f strongest_line_dBFS=%.1f@%.0fHz\n", RateName(target),
                    dc == 0.0 ? "digital_silence" : "dc_-80dBFS", sp.noiseDbfs, sp.lineDbfs, sp.lineHz);
        EXPECT_LE(sp.lineDbfs, dc == 0.0 ? -110.0 : -100.0);
        EXPECT_EQ(m.overloadCount(), 0u);
    }
}

INSTANTIATE_TEST_SUITE_P(PerRate, DsdModulatorIdle, ::testing::Values(kDsd64, kDsd128, kDsd256, kDsd512, kDsd1024),
                         [](const ::testing::TestParamInfo<uint32_t>& info) { return std::string(RateName(info.param)); });

// ===========================================================================
// CPU cost (v)
// ===========================================================================

class DsdModulatorCpu : public ::testing::TestWithParam<uint32_t> {};

// TA1: stereo 44.1 kHz material is run through the unit at every rate on the host and
//      the per-step cost and implied core share are PRINTED. Nothing is asserted on
//      the wall clock: this is a bench row, not a gate (a correctness suite must not
//      go red because the host was busy); the only assertion is that the timed run took
//      non-zero wall time (its bytes are discarded; correctness is pinned elsewhere).
// TA2: the dropdown's eligibility (witnessed at play) rests on a known cost
//      model; the bench records what one stream costs on a stated CPU. The host
//      figure is load-dependent and is not an arm64 figure.
// TA3: host CPU cost per rate is recorded, and the load
//      model (two loops run concurrently during prewarm: the printed share x2);
//      wall-clock gates are not correctness gates.
TEST_P(DsdModulatorCpu, StepsPerSecondAndCoreShare) {
    const uint32_t target = GetParam();
    DsdModulator m(44100, target, 2);
    const double audioSeconds = (target >= kDsd256) ? 2.0 : 4.0;
    const size_t frames = static_cast<size_t>(44100 * audioSeconds);
    Feed(m, 4410, Sine(44100, 1000.0, 0.5), 2048, 4096, false);   // warm caches / page in
    DsdModulator timed(44100, target, 2);
    const Capture run = Feed(timed, frames, Sine(44100, 1000.0, 0.5), 2048, 4096, false);
    ASSERT_GT(run.seconds, 0.0);
    const double steps = static_cast<double>(frames) * static_cast<double>(target) / 44100.0;   // per channel
    const double nsPerStep = run.seconds * 1e9 / (steps * 2.0);
    const double share = run.seconds / audioSeconds * 100.0;
    std::printf("[bench] cpu model=\"%s\" target=%s order=%d channels=2 channel_steps_per_s=%.3e ns_per_channel_step=%.2f core_share_pct=%.1f (two concurrent streams: %.1f)\n",
                CpuModel().c_str(), RateName(target), timed.loopOrder(), 2.0 * steps / run.seconds, nsPerStep, share, 2.0 * share);
    // Deliberately NO wall-clock expectation: the figure above is informational (host, load-dependent).
}

INSTANTIATE_TEST_SUITE_P(PerRate, DsdModulatorCpu, ::testing::Values(kDsd64, kDsd128, kDsd256, kDsd512, kDsd1024),
                         [](const ::testing::TestParamInfo<uint32_t>& info) { return std::string(RateName(info.param)); });

// ===========================================================================
// Typed status, pure admission, one plan, describe(), finish(),
// byte accounting, allocation census, composite boundary
// ===========================================================================

namespace {

/** Every source rate the admission question is asked about: both families, i in -3..5, plus off-family rates. */
std::vector<uint32_t> CandidateSources() {
    std::vector<uint32_t> v = {8000, 32000, 37800, 44101, 50000, 64000, 6000, 5512};
    for (uint32_t base : {44100u, 48000u}) {
        for (int i = -2; i <= 5; ++i) v.push_back(i >= 0 ? base << i : base >> (-i));
    }
    return v;
}

constexpr uint32_t kAllTargets[] = {kDsd64, kDsd128, kDsd256, kDsd512, kDsd1024};

/** Run finish() to done with a fixed per-call budget, appending the planar bytes to `run`; returns the call count. */
size_t FinishInto(DsdModulator& m, Capture& run, size_t budget) {
    const int ch = m.channels();
    if (run.bytes.size() < static_cast<size_t>(ch)) run.bytes.resize(static_cast<size_t>(ch));
    std::vector<uint8_t> out(budget * static_cast<size_t>(ch));
    size_t calls = 0;
    for (;;) {
        const auto f = m.finish(out.data(), budget);
        ++calls;
        for (int c = 0; c < ch; ++c) {
            const uint8_t* src = out.data() + static_cast<size_t>(c) * f.bytesPerChannel;
            run.bytes[static_cast<size_t>(c)].insert(run.bytes[static_cast<size_t>(c)].end(), src, src + f.bytesPerChannel);
        }
        if (f.done) return calls;
        if (calls > 50000000) {
            ADD_FAILURE() << "finish() did not reach done";
            return calls;
        }
    }
}

}  // namespace

// TA1: every DsdModulatorStatus value has the integer that DsdModulatorBridge.Status
//      mirrors (0..5), the sentinel count is 6, and Supports() never returns the
//      construction-failure status or the sentinel for any combination swept.
// TA2: the refusal reason the Signal Path names is the reason the native unit gave:
//      a renumbered status would make the stream's refusal read as a different cause.
// TA3: typed refusals (native <->
//      Kotlin status parity pinned). Mutation: renumber or insert a status without
//      changing DsdModulatorBridge.Status -> the table below and the static_asserts in
//      dsd_modulator.h trip.
TEST(DsdModulatorAdmission, StatusCodesArePinned) {
    const std::pair<DsdModulatorStatus, int> table[] = {
        {DsdModulatorStatus::kOk, 0},
        {DsdModulatorStatus::kUnsupportedChannelCount, 1},
        {DsdModulatorStatus::kUnsupportedTargetRate, 2},
        {DsdModulatorStatus::kUnsupportedSourceRate, 3},
        {DsdModulatorStatus::kOsrBelowMinimum, 4},
        {DsdModulatorStatus::kInternalFailure, 5},
    };
    for (const auto& [status, code] : table) EXPECT_EQ(static_cast<int>(status), code);
    EXPECT_EQ(static_cast<int>(DsdModulatorStatus::kCount), 6);
    std::printf("[bench] status-pin kOk=0 kUnsupportedChannelCount=1 kUnsupportedTargetRate=2 kUnsupportedSourceRate=3 kOsrBelowMinimum=4 kInternalFailure=5 count=6 (Kotlin Status mirrors these)\n");
    for (uint32_t src : CandidateSources()) {
        for (uint32_t tgt : kAllTargets) {
            for (int ch = 0; ch <= 3; ++ch) {
                const auto st = DsdModulator::Supports(src, tgt, ch);
                EXPECT_NE(st, DsdModulatorStatus::kInternalFailure);
                EXPECT_NE(st, DsdModulatorStatus::kCount);
            }
        }
    }
}

// TA1: the admitted source set is exactly 44.1 k and 48 k times 2^i for i in -2..4;
//      one step outside either end (i = -3, i = 5), a sibling-family rate (32 k, 64 k)
//      and a near miss (44101) are kUnsupportedSourceRate, while a supported rate
//      whose oversampling ratio is below 8 is kOsrBelowMinimum - the two stay
//      distinct; Create() is null exactly when Supports() says the pair is not
//      reachable.
// TA2: a track whose rate the chain cannot convert exactly is refused with the
//      reason that names the rate, not mislabelled as a ratio problem or accepted.
// TA3: unsupported-family refusal class (E36); minimum OSR
//      refusal. Mutation: widen the i range or merge the two
//      statuses -> a row below flips.
TEST(DsdModulatorAdmission, SourceFamilyBoundariesAndPlanAgreement) {
    EXPECT_EQ(DsdModulator::Supports(11025, kDsd64, 2), DsdModulatorStatus::kOk);          // 44.1 k * 2^-2
    EXPECT_EQ(DsdModulator::Supports(12000, kDsd64, 2), DsdModulatorStatus::kOk);          // 48 k * 2^-2
    EXPECT_EQ(DsdModulator::Supports(5512, kDsd64, 2), DsdModulatorStatus::kUnsupportedSourceRate);
    EXPECT_EQ(DsdModulator::Supports(6000, kDsd64, 2), DsdModulatorStatus::kUnsupportedSourceRate);    // 48 k * 2^-3
    EXPECT_EQ(DsdModulator::Supports(1411200, kDsd512, 2), DsdModulatorStatus::kUnsupportedSourceRate);  // 44.1 k * 2^5
    EXPECT_EQ(DsdModulator::Supports(1411200, kDsd1024, 2), DsdModulatorStatus::kUnsupportedSourceRate);
    EXPECT_EQ(DsdModulator::Supports(1536000, kDsd512, 2), DsdModulatorStatus::kUnsupportedSourceRate);  // 48 k * 2^5
    EXPECT_EQ(DsdModulator::Supports(705600, kDsd64, 2), DsdModulatorStatus::kOsrBelowMinimum);
    EXPECT_EQ(DsdModulator::Supports(64000, kDsd512, 2), DsdModulatorStatus::kUnsupportedSourceRate);
    for (uint32_t src : CandidateSources()) {
        for (uint32_t tgt : kAllTargets) {
            const bool reachable = DsdInterpolationPlan::Supports(src, tgt);
            EXPECT_EQ(DsdInterpolationPlan::Create(src, tgt) != nullptr, reachable) << src << " -> " << tgt;
            if (DsdModulator::Supports(src, tgt, 2) == DsdModulatorStatus::kOk) {
                EXPECT_TRUE(reachable);
            }
        }
    }
}

// TA1: Supports() and Describe() are pure: over every candidate pair and channel
//      count they perform zero heap allocations (counted by the replaced global
//      operator new), and Describe() leaves its output untouched for a refused pair.
// TA2: asking whether a track can be modulated (the admission and the Signal Path
//      read) costs no memory and builds no filter, so it is safe on every track
//      change and every picker refresh.
// TA3: admission checks allocate nothing and build no plan.
//      Mutation: Supports() or Describe() builds a plan or a vector -> count > 0.
TEST(DsdModulatorAdmission, SupportsAndDescribeAllocateNothing) {
    const std::vector<uint32_t> sources = CandidateSources();
    DsdModulatorDescription desc{};
    size_t calls = 0;
    size_t allocs = 0;
    {
        AllocWindow window;
        for (uint32_t src : sources) {
            for (uint32_t tgt : kAllTargets) {
                for (int ch = 0; ch <= 3; ++ch) {
                    calls += DsdModulator::Supports(src, tgt, ch) == DsdModulatorStatus::kOk ? 1u : 0u;
                }
                calls += DsdModulator::Describe(src, tgt, &desc) == DsdModulatorStatus::kOk ? 1u : 0u;
            }
        }
        allocs = window.count();
    }
    EXPECT_EQ(allocs, 0u);
    EXPECT_GT(calls, 0u);
    const DsdModulatorDescription sentinel{-1.0, -1, true, -1, -1, -1, -1.0, -1.0, false, -1};
    DsdModulatorDescription untouched = sentinel;
    EXPECT_EQ(DsdModulator::Describe(32000, kDsd64, &untouched), DsdModulatorStatus::kUnsupportedSourceRate);
    EXPECT_EQ(untouched.loopOrder, -1);
    EXPECT_EQ(DsdModulator::Describe(768000, kDsd64, &untouched), DsdModulatorStatus::kOsrBelowMinimum);
    EXPECT_EQ(untouched.loopOrder, -1);
    EXPECT_EQ(DsdModulator::Describe(44100, 3000000, &untouched), DsdModulatorStatus::kUnsupportedTargetRate);
    std::printf("[bench] admission-census calls_ok=%zu allocations=%zu\n", calls, allocs);
}

// TA1: a modulator built from a plan shares that plan (the same object, no copy),
//      two modulators over one plan share it, a null plan, a stereo-plus channel
//      count and a plan whose pair is below the minimum OSR are refused by the
//      constructor with std::invalid_argument.
// TA2: the chain's coefficient set is built once per stream; a refused track never
//      leaves a half-built unit behind.
// TA3: the plan is built once at create. Mutation: the
//      constructor rebuilds the plan -> the address check fails.
TEST(DsdModulatorAdmission, PlanIsBuiltOnceAndShared) {
    auto plan = DsdInterpolationPlan::Create(44100, kDsd64);
    ASSERT_NE(plan, nullptr);
    DsdModulator a(plan, 2);
    DsdModulator b(plan, 1);
    EXPECT_EQ(&a.plan(), plan.get());
    EXPECT_EQ(&b.plan(), plan.get());
    EXPECT_EQ(a.sourceRateHz(), 44100u);
    EXPECT_EQ(a.targetRateHz(), kDsd64);
    EXPECT_THROW(DsdModulator(std::shared_ptr<const DsdInterpolationPlan>(), 2), std::invalid_argument);
    EXPECT_THROW(DsdModulator(plan, 3), std::invalid_argument);
    auto tooFast = DsdInterpolationPlan::Create(705600, kDsd64);   // reachable by x2 stages, below 8x
    ASSERT_NE(tooFast, nullptr);
    EXPECT_THROW(DsdModulator(tooFast, 2), std::invalid_argument);
}

// TA1: Describe() agrees with the as-built chain for every supported pair: headroom
//      equals 20 log10 of the unit's intrinsic gain (-6.02 dB), loop order equals the
//      constructed unit's, the rational front end flag and 147/80 pair follow the
//      source family, the stage count equals both the plan's and an independent
//      arithmetic count (log2 of target over source, or over source x 147/80), and the
//      group delay (frames and ms) equals the plan's.
// TA2: the Signal Path tells the truth about the chain the stream passes through:
//      the headroom, loop order, conversion stages and delay it shows are the
//      as-built ones.
// TA3: headroom lives inside the unit, the only one; describe() reports headroom,
//      chain and group-delay truth. Mutation:
//      Describe() reports a constant or a wrong family -> a field mismatches.
TEST(DsdModulatorDescribe, ReportsTheAsBuiltChain) {
    const int expectedOrder[] = {8, 7, 6, 6, 6};   // loop order: DSD64 8, DSD128 7, DSD256 / DSD512 / DSD1024 6
    size_t pairs = 0;
    for (uint32_t src : CandidateSources()) {
        for (size_t ti = 0; ti < 5; ++ti) {
            const uint32_t tgt = kAllTargets[ti];
            DsdModulatorDescription d{};
            const auto st = DsdModulator::Describe(src, tgt, &d);
            EXPECT_EQ(st, DsdModulator::Supports(src, tgt, 1));
            if (st != DsdModulatorStatus::kOk) continue;
            ++pairs;
            DsdModulator m(src, tgt, 1);
            const auto& plan = m.plan();
            EXPECT_DOUBLE_EQ(d.headroomDb, 20.0 * std::log10(DsdModulator::kHeadroomLinear));
            EXPECT_NEAR(d.headroomDb, -6.0206, 1e-4);
            EXPECT_EQ(d.loopOrder, m.loopOrder());
            EXPECT_EQ(d.loopOrder, expectedOrder[ti]);
            EXPECT_EQ(d.rationalFrontEnd, plan.hasRationalFrontEnd());
            const bool is48 = (src % 48000u) == 0u || (48000u % src) == 0u;   // 12000/24000/48000/... family
            EXPECT_EQ(d.rationalFrontEnd, is48) << src;
            EXPECT_EQ(d.rationalP, d.rationalFrontEnd ? 147 : 0);
            EXPECT_EQ(d.rationalQ, d.rationalFrontEnd ? 80 : 0);
            EXPECT_EQ(d.stageCount, plan.halfbandStageCount());
            const double base = d.rationalFrontEnd ? static_cast<double>(src) * 147.0 / 80.0 : static_cast<double>(src);
            EXPECT_EQ(std::pow(2.0, d.stageCount) * base, static_cast<double>(tgt)) << src << " -> " << tgt;
            EXPECT_DOUBLE_EQ(d.groupDelayFrames, plan.groupDelaySeconds() * src);
            EXPECT_DOUBLE_EQ(d.groupDelayMs, plan.groupDelaySeconds() * 1e3);
            EXPECT_TRUE(d.leadingDelayTrimmed);
            EXPECT_EQ(static_cast<size_t>(d.tailFlushFrames), m.tailFlushFrames());
            if (src == 44100 || src == 48000) {
                std::printf("[bench] describe src=%u target=%s headroom_dB=%.4f order=%d rational=%d(%d/%d) stages=%d group_delay=%.2f frames (%.3f ms)\n", src,
                            RateName(tgt), d.headroomDb, d.loopOrder, d.rationalFrontEnd ? 1 : 0, d.rationalP, d.rationalQ, d.stageCount,
                            d.groupDelayFrames, d.groupDelayMs);
            }
        }
    }
    EXPECT_GT(pairs, 20u);
}

// ===========================================================================
// finish(): the last music leaves the chain
// ===========================================================================

// TA1: process(N real frames) then finish() to done yields exactly the bytes of
//      process(N real frames + tailFlushFrames() explicit zero frames), for every
//      per-call finish budget (1, 37, 4096 bytes); finish() with a zero budget
//      makes no progress and loses nothing; after done, finish() returns {0, true}
//      forever; the first call under a 1-byte budget is not done; process() after
//      done consumes frames again and a later finish() flushes afresh.
// TA2: the final milliseconds of a track are delivered to the DAC stream, not left
//      inside the interpolation chain when the track ends; the drain a caller runs
//      before end-of-stream terminates.
// TA3: no sample dropped at a splice (the last ~1.2 ms of every track leaves the
//      chain). Mutation:
//      finish() flushes nothing, flushes half, or reports done early -> the byte
//      streams differ or the done flag is wrong.
TEST(DsdModulatorFinish, FlushesTheTailAndEqualsExplicitZeros) {
    for (uint32_t source : {44100u, 48000u, 192000u}) {
        for (uint32_t target : {kDsd64, kDsd256}) {
            const size_t frames = 3000;
            const Gen real = Sine(source, 1234.5, 0.9);
            DsdModulator probe(source, target, 2);
            const size_t tail = probe.tailFlushFrames();
            ASSERT_GT(tail, 0u);
            // Reference: the tail pushed as explicit zero frames.
            DsdModulator refUnit(source, target, 2);
            const Capture ref = Feed(refUnit, frames + tail, [&](size_t i, int c) { return i < frames ? real(i, c) : 0.0f; });
            for (size_t budget : {size_t{1}, size_t{37}, size_t{4096}}) {
                DsdModulator unit(source, target, 2);
                Capture run = Feed(unit, frames, real);
                const size_t before = run.bytes[0].size();
                const auto zero = [&] {
                    std::vector<uint8_t> scratch(2);
                    return unit.finish(scratch.data(), 0);
                }();
                EXPECT_EQ(zero.bytesPerChannel, 0u);
                EXPECT_FALSE(zero.done) << "a zero budget with a tail outstanding is no progress, not done";
                const size_t calls = FinishInto(unit, run, budget);
                EXPECT_EQ(run.bytes, ref.bytes) << "source " << source << " " << RateName(target) << " budget " << budget;
                if (budget == 1) {
                    EXPECT_GT(calls, 1u);
                }
                if (budget == 4096) {
                    std::printf("[bench] finish src=%u target=%s tail_flush_frames=%zu bytes_per_channel_after_last_frame=%zu finish_calls=%zu\n", source,
                                RateName(target), tail, run.bytes[0].size() - before, calls);
                }
                std::vector<uint8_t> out(16 * 2);
                for (int k = 0; k < 3; ++k) {
                    const auto again = unit.finish(out.data(), 16);
                    EXPECT_EQ(again.bytesPerChannel, 0u);
                    EXPECT_TRUE(again.done);
                }
                if (budget == 37) {
                    // New music after a finish continues the stream; the next finish flushes afresh.
                    std::vector<float> pcm(200, 0.25f);
                    std::vector<uint8_t> big(4096 * 2);
                    const auto r = unit.process(pcm.data(), 100, big.data(), 4096);
                    EXPECT_EQ(r.framesConsumed, 100u);
                    Capture more;
                    EXPECT_GT(FinishInto(unit, more, 64), 0u);
                    EXPECT_GE(more.bytes[0].size() + r.bytesPerChannel, tail * target / source / 8);
                }
            }
        }
    }
}

// TA1: after finish() has run to done, reset() returns the unit to a state
//      byte-identical to a freshly built one: the next track's bytes equal a new
//      instance's bytes for the same input.
// TA2: the first bytes of every track after a track that ended through finish() carry
//      no residue of the previous track's flush.
// TA3: reset at every splice from a settled zero state. Mutation:
//      reset() leaves chain or loop state behind -> the streams differ; reset()
//      leaves the finished flag set -> an immediate finish() of a new, empty track
//      flushes nothing and the silent streams differ.
TEST(DsdModulatorFinish, ResetAfterFinishEqualsFreshInstance) {
    for (uint32_t source : {44100u, 48000u}) {
        DsdModulator used(source, kDsd128, 2);
        Capture first = Feed(used, 1500, Sine(source, 500.0, 0.9));
        FinishInto(used, first, 128);
        used.reset();
        Capture silent;
        FinishInto(used, silent, 64);
        DsdModulator fresh(source, kDsd128, 2);
        Capture reference;
        FinishInto(fresh, reference, 64);
        EXPECT_GT(reference.bytes[0].size(), 0u) << "an empty track still flushes its (silent) tail";
        EXPECT_EQ(silent.bytes, reference.bytes) << source;
    }
    for (uint32_t source : {44100u, 48000u}) {
        for (uint32_t target : {kDsd64, kDsd512}) {
            DsdModulator used(source, target, 2);
            Capture first = Feed(used, 4000, Sine(source, 1234.5, 0.9));
            FinishInto(used, first, 128);
            used.reset();
            DsdModulator fresh(source, target, 2);
            Capture a = Feed(used, 2500, Sine(source, 777.0, 0.3));
            Capture b = Feed(fresh, 2500, Sine(source, 777.0, 0.3));
            EXPECT_EQ(a.bytes, b.bytes) << RateName(target) << " src " << source;
            FinishInto(used, a, 128);
            FinishInto(fresh, b, 999);
            EXPECT_EQ(a.bytes, b.bytes) << "finish after the reset track must match too";
        }
    }
}

// TA1: for every supported (source, target) pair, (a) the oversampler emits a whole
//      multiple of 8 steps for EVERY chunk length 1..chunkFrames, (b) the cascade has
//      at least three x2 stages (2^m a multiple of 8), and (c) the bytes the modulator
//      delivers for N real frames plus the finish() tail, times 8, equal the number of
//      bit-steps the chain produces for that many frames less the discarded leading
//      delay (ceil(147 n / 80) x 2^m for
//      the 48 kHz family, n x 2^m otherwise).
// TA2: no bit-step is lost to a partial byte and no byte is padded: the stream the
//      DAC receives is exactly the modulated steps.
// TA3: dsd_modulator.h byte-alignment contract and the static_assert on
//      kMinOversamplingRatio. Mutation:
//      lower the minimum OSR below 8x or change the cascade length rule -> (a)/(b)/(c)
//      fail for the pair that stops being byte-aligned.
TEST(DsdModulatorAccounting, BytesTimesEightEqualBitStepsForEverySupportedPair) {
    size_t pairs = 0;
    for (uint32_t source : CandidateSources()) {
        for (uint32_t target : kAllTargets) {
            if (DsdModulator::Supports(source, target, 1) != DsdModulatorStatus::kOk) continue;
            ++pairs;
            auto plan = DsdInterpolationPlan::Create(source, target);
            ASSERT_NE(plan, nullptr);
            EXPECT_GE(plan->halfbandStageCount(), 3) << source << " -> " << target;
            DsdOversampler os(plan);
            std::vector<double> in(plan->chunkFrames(), 0.25), out(plan->maxOutputSamples());
            for (size_t n = 1; n <= plan->chunkFrames(); ++n) {
                const size_t got = os.process(in.data(), n, out.data());
                EXPECT_EQ(got % 8, 0u) << source << " -> " << target << " chunk " << n;
            }
            DsdModulator m(plan, 1);
            const size_t realFrames = 1237;
            Capture run = Feed(m, realFrames, Sine(source, 1000.0, 0.5));
            FinishInto(m, run, 61);
            const size_t totalFrames = realFrames + m.tailFlushFrames();
            const size_t rationalSamples = plan->hasRationalFrontEnd() ? (totalFrames * 147 + 79) / 80 : totalFrames;
            const size_t steps = (rationalSamples << plan->halfbandStageCount()) - m.leadingTrimSteps();   // the discarded lead is not delivered
            EXPECT_EQ(run.bytes[0].size() * 8, steps) << source << " -> " << target;
        }
    }
    EXPECT_GT(pairs, 20u);
    std::printf("[bench] byte-accounting pairs_checked=%zu\n", pairs);
}

// TA1: after warm-up, process() (including a pure drain) and finish() perform zero
//      heap allocations (counted by the replaced global operator new).
// TA2: the producer thread that feeds the DAC never stalls in the allocator while
//      the stream is playing or ending.
// TA3: dsd_modulator.h threading note (process() and finish() allocate nothing).
//      Mutation: any vector growth or temporary allocation on the hot path -> count > 0.
TEST(DsdModulatorAllocation, ProcessAndFinishAllocateNothing) {
    for (uint32_t source : {44100u, 48000u}) {
        DsdModulator m(source, kDsd128, 2);
        Feed(m, 3000, Sine(source, 1000.0, 0.5), 2048, 4096, false);
        m.reset();
        std::vector<float> pcm(2 * 5000, 0.3f);
        std::vector<uint8_t> out(2 * 512);
        size_t allocs = 0;
        size_t guard = 0;
        {
            AllocWindow window;
            size_t off = 0;
            while (off < 5000 && guard++ < 100000) off += m.process(pcm.data() + 2 * off, 5000 - off, out.data(), 512).framesConsumed;
            m.process(nullptr, 0, out.data(), 512);
            while (!m.finish(out.data(), 512).done && guard++ < 100000) {
            }
            allocs = window.count();
        }
        EXPECT_EQ(allocs, 0u) << source;
        EXPECT_LT(guard, 100000u);
    }
}

// ===========================================================================
// Leading-delay trim and the composite boundary bench
// ===========================================================================
// The unit alters no input sample at either edge of a track. After construction and after
// every reset() it discards the chain's group delay (quantised to whole bytes) from the start
// of its output, so the first real sample leaves at output position 0; finish() flushes zeros
// only. The stream a DAC receives at a gapless boundary is A's bytes followed by B's bytes.

namespace {

/** Kaiser lowpass + decimation of a +-1 bit stream to source-rate frames; centred, so frame j sits at stream time j. */
class BenchDecoder {
public:
    explicit BenchDecoder(double bitsPerFrame) : ratio_(bitsPerFrame) {
        half_ = static_cast<size_t>(std::llround(39.0 * ratio_));
        const size_t len = 2 * half_ + 1;
        h_.resize(len);
        const double fc = 0.45 / ratio_;   // cycles per bit: 0.45 of the source rate
        const double beta = 12.26;         // ~120 dB stopband
        const double i0b = DsdInterpolationPlan::BesselI0(beta);
        double sum = 0.0;
        for (size_t k = 0; k < len; ++k) {
            const double x = static_cast<double>(k) - static_cast<double>(half_);
            const double sinc = (x == 0.0) ? 2.0 * fc : std::sin(2.0 * kPi * fc * x) / (kPi * x);
            const double r = x / static_cast<double>(half_);
            h_[k] = sinc * DsdInterpolationPlan::BesselI0(beta * std::sqrt(std::max(0.0, 1.0 - r * r))) / i0b;
            sum += h_[k];
        }
        for (double& v : h_) v /= sum;
    }

    std::vector<double> Decode(const std::vector<uint8_t>& bytes) const {
        const size_t bits = bytes.size() * 8;
        std::vector<double> x(bits);
        for (size_t i = 0; i < bits; ++i) x[i] = ((bytes[i / 8] >> (7 - (i % 8))) & 1) ? 1.0 : -1.0;
        const size_t frames = static_cast<size_t>(static_cast<double>(bits) / ratio_);
        std::vector<double> y(frames, 0.0);
        const long len = static_cast<long>(h_.size());
        for (size_t j = 0; j < frames; ++j) {
            const long c = std::lround(static_cast<double>(j) * ratio_);
            const long k0 = std::max<long>(0, static_cast<long>(half_) - c);
            const long k1 = std::min<long>(len - 1, static_cast<long>(bits) - 1 + static_cast<long>(half_) - c);
            double acc = 0.0;
            for (long k = k0; k <= k1; ++k) acc += h_[static_cast<size_t>(k)] * x[static_cast<size_t>(c + k - static_cast<long>(half_))];
            y[j] = acc;
        }
        return y;
    }

private:
    double ratio_;
    size_t half_;
    std::vector<double> h_;
};

/** One mono track through process() then finish() to done; bytes appended to `bytes`. */
void RunMonoTrack(DsdModulator& m, const std::vector<float>& frames, std::vector<uint8_t>& bytes) {
    std::vector<uint8_t> out(256);
    size_t off = 0;
    while (off < frames.size()) {
        const auto r = m.process(frames.data() + off, frames.size() - off, out.data(), out.size());
        bytes.insert(bytes.end(), out.begin(), out.begin() + static_cast<long>(r.bytesPerChannel));
        off += r.framesConsumed;
        if (r.framesConsumed == 0 && r.bytesPerChannel == 0) {
            ADD_FAILURE() << "process() made no progress";
            return;
        }
    }
    for (size_t guard = 0; guard < 10000000; ++guard) {
        const auto f = m.finish(out.data(), out.size());
        bytes.insert(bytes.end(), out.begin(), out.begin() + static_cast<long>(f.bytesPerChannel));
        if (f.done) return;
    }
    ADD_FAILURE() << "finish() did not reach done";
}

/** What the loop saw: an independent replica of the unit's chain and loop (NO trim: every step), byte-checked against the unit. */
struct Replica {
    std::vector<double> u;       // loop input per step (after the clamp)
    std::vector<double> absV;    // |v| per step
    std::vector<uint8_t> bytes;  // every step packed, before the leading trim
    size_t stepsAfterReal = 0;   // steps produced by the real frames (the flush follows)
    uint64_t clips = 0;
    uint64_t overloads = 0;
};

Replica RunReplica(uint32_t source, uint32_t target, const std::vector<float>& real, size_t tailFrames) {
    Replica rep;
    auto plan = DsdInterpolationPlan::Create(source, target);
    DsdOversampler os(plan);
    const dsdtables::LoopDesign* design = nullptr;
    for (const auto& d : dsdtables::kLoops) {
        if (d.bitRateHz == static_cast<long long>(target)) design = &d;
    }
    const int order = design->order;
    double s[9] = {};
    uint8_t acc = 0;
    int accBits = 0;
    std::vector<double> in(plan->chunkFrames()), out(plan->maxOutputSamples());
    auto feed = [&](const float* pcm, size_t n) {
        for (size_t i = 0; i < n; ++i) in[i] = (pcm == nullptr ? 0.0 : static_cast<double>(pcm[i])) * DsdModulator::kHeadroomLinear;
        const size_t got = os.process(in.data(), n, out.data());
        for (size_t i = 0; i < got; ++i) {
            double u = out[i];
            if (u > DsdModulator::kInputClamp) {
                u = DsdModulator::kInputClamp;
                ++rep.clips;
            } else if (u < -DsdModulator::kInputClamp) {
                u = -DsdModulator::kInputClamp;
                ++rep.clips;
            }
            const double w = s[0];
            const double v = u + w;
            const bool positive = v >= 0.0;
            const double e = (positive ? 1.0 : -1.0) - v;
            if (!(std::fabs(v) <= DsdModulator::kOverloadThreshold)) {
                ++rep.overloads;
                for (int k = 0; k < order; ++k) s[k] = 0.0;
            } else {
                for (int k = 0; k < order - 1; ++k) s[k] = (s[k + 1] - design->a[k] * w) + design->b[k] * e;
                s[order - 1] = (0.0 - design->a[order - 1] * w) + design->b[order - 1] * e;
            }
            acc = static_cast<uint8_t>((acc << 1) | (positive ? 1u : 0u));
            if (++accBits == 8) {
                rep.bytes.push_back(acc);
                acc = 0;
                accBits = 0;
            }
            rep.u.push_back(u);
            rep.absV.push_back(std::fabs(v));
        }
    };
    for (size_t off = 0; off < real.size();) {
        const size_t n = std::min(plan->chunkFrames(), real.size() - off);
        feed(real.data() + off, n);
        off += n;
    }
    rep.stepsAfterReal = rep.u.size();
    for (size_t done = 0; done < tailFrames;) {
        const size_t n = std::min(plan->chunkFrames(), tailFrames - done);
        feed(nullptr, n);
        done += n;
    }
    return rep;
}

/** True when the unit's bytes equal the replica's bytes after the replica's first trimBytes bytes. */
bool EqualsReplicaAfterTrim(const std::vector<uint8_t>& unitBytes, const Replica& rep, size_t trimBytes) {
    if (rep.bytes.size() < trimBytes || rep.bytes.size() - trimBytes != unitBytes.size()) return false;
    return std::equal(unitBytes.begin(), unitBytes.end(), rep.bytes.begin() + static_cast<long>(trimBytes));
}

double MaxAbs(const std::vector<double>& v, size_t lo, size_t hi) {
    double m = 0.0;
    for (size_t i = lo; i < std::min(hi, v.size()); ++i) m = std::max(m, std::fabs(v[i]));
    return m;
}

double MaxStep(const std::vector<double>& v, size_t lo, size_t hi) {
    double m = 0.0;
    for (size_t i = lo; i + 1 < std::min(hi, v.size()); ++i) m = std::max(m, std::fabs(v[i + 1] - v[i]));
    return m;
}

size_t Idx(double frames) { return static_cast<size_t>(std::max(0.0, std::floor(frames))); }

/** Parabolic peak of |d| near `centre` (frames): position and height. */
double PeakNear(const std::vector<double>& d, double centre, double* height) {
    const long c = std::lround(centre);
    long best = c;
    for (long i = c - 3; i <= c + 3; ++i) {
        if (i >= 1 && static_cast<size_t>(i + 1) < d.size() && std::fabs(d[static_cast<size_t>(i)]) > std::fabs(d[static_cast<size_t>(best)])) best = i;
    }
    const double y0 = std::fabs(d[static_cast<size_t>(best - 1)]);
    const double y1 = std::fabs(d[static_cast<size_t>(best)]);
    const double y2 = std::fabs(d[static_cast<size_t>(best + 1)]);
    const double denom = y0 - 2.0 * y1 + y2;
    const double delta = (denom == 0.0) ? 0.0 : 0.5 * (y0 - y2) / denom;
    *height = y1 - 0.25 * (y0 - y2) * delta;
    return static_cast<double>(best) + delta;
}

constexpr size_t kPeriod = 44;          // sine period in frames at every source rate (f = fs / 44)
constexpr size_t kTrackFrames = 540;    // 12 + 44 * 12: the last index sits on a sine peak
constexpr size_t kZeroEndFrames = 529;  // 1 + 44 * 12: the last index sits on a zero crossing

/** Where the chain leaves a real sample relative to its source position, in source frames: delay not covered by the trim. */
double ResidualLead(const DsdModulator& m) {
    const double ratio = static_cast<double>(m.targetRateHz()) / static_cast<double>(m.sourceRateHz());
    return m.groupDelaySeconds() * m.sourceRateHz() - static_cast<double>(m.leadingTrimSteps()) / ratio;
}

struct GapFigures {
    double gdPlanFrames = 0.0;
    double trimFrames = 0.0;
    double lead = 0.0;             // analytic residual: group delay - trim, source frames
    double leadMeasured = 0.0;     // A's last real sample: where it leaves, minus its source position
    double tail = 0.0;
    double gap = 0.0;              // frames between A's last real input frame and B's first real output
    double gapFromBytes = 0.0;     // the same quantity from A's byte count and the analytic residual
    double leaveToLeave = 0.0;     // A's last real sample leaving -> B's first real sample leaving
    double bFirstPos = 0.0;        // B's first real sample: leaving position relative to B's first output step
    double markerRatio = 0.0;      // decoded last-frame marker / decoded mid-track marker
};

/** Impulse markers: where does the last real sample of A leave, and where does the first real sample of B leave. */
GapFigures MeasureGap(uint32_t source, uint32_t target) {
    GapFigures g;
    const size_t n = kTrackFrames;
    const size_t kB = 20;
    std::vector<float> a(n, 0.0f), b(n, 0.0f);
    a[n - 1 - 150] = 0.8f;
    a[n - 1] = 0.8f;
    b[kB] = 0.8f;
    DsdModulator m(source, target, 1);
    std::vector<uint8_t> bytesA, bytesB;
    RunMonoTrack(m, a, bytesA);
    m.reset();
    RunMonoTrack(m, b, bytesB);
    std::vector<uint8_t> stream = bytesA;
    stream.insert(stream.end(), bytesB.begin(), bytesB.end());
    const double ratio = static_cast<double>(target) / static_cast<double>(source);
    const std::vector<double> d = BenchDecoder(ratio).Decode(stream);
    g.gdPlanFrames = m.groupDelaySeconds() * source;
    g.trimFrames = static_cast<double>(m.leadingTrimSteps()) / ratio;
    g.lead = ResidualLead(m);
    g.tail = static_cast<double>(m.tailFlushFrames());
    const double startB = static_cast<double>(bytesA.size() * 8) / ratio;
    double hLast = 0.0, hMid = 0.0, hB = 0.0;
    const double pLast = PeakNear(d, static_cast<double>(n - 1) + g.lead, &hLast);
    PeakNear(d, static_cast<double>(n - 1 - 150) + g.lead, &hMid);
    const double pB = PeakNear(d, startB + static_cast<double>(kB) + g.lead, &hB);
    g.leadMeasured = pLast - static_cast<double>(n - 1);
    const double firstOutB = pB - static_cast<double>(kB);
    g.bFirstPos = firstOutB - startB;
    g.gap = firstOutB - static_cast<double>(n);
    g.gapFromBytes = startB + g.lead - static_cast<double>(n);
    g.leaveToLeave = firstOutB - pLast;
    g.markerRatio = hLast / hMid;
    const Replica ra = RunReplica(source, target, a, m.tailFlushFrames());
    const Replica rb = RunReplica(source, target, b, m.tailFlushFrames());
    const size_t trimBytes = m.leadingTrimSteps() / 8;
    const bool match = EqualsReplicaAfterTrim(bytesA, ra, trimBytes) && EqualsReplicaAfterTrim(bytesB, rb, trimBytes);
    std::printf("[bench] composite-gap target=%s src=%u gd=%.2f trim=%.2f frames (%zu steps) residual_lead=%.3f first_sample_position_A_last=%.3f first_sample_position_B=%.3f tail_flush=%.0f gap_frames=%.2f (tail-gd=%.2f, bytes-derived %.2f) leave_to_leave=%.2f (tail-gd+1=%.2f) last_marker/mid_marker=%.4f overloads=%llu clips=%llu non_finite=%llu replica_matches_unit=%d\n",
                RateName(target), source, g.gdPlanFrames, g.trimFrames, m.leadingTrimSteps(), g.lead, g.leadMeasured, g.bFirstPos, g.tail, g.gap,
                g.tail - g.gdPlanFrames, g.gapFromBytes, g.leaveToLeave, g.tail - g.gdPlanFrames + 1.0, g.markerRatio,
                static_cast<unsigned long long>(m.overloadCount()), static_cast<unsigned long long>(m.clipCount()),
                static_cast<unsigned long long>(m.nonFiniteCount()), match ? 1 : 0);
    EXPECT_TRUE(match) << "the byte-checked replica must reproduce the unit exactly (after the trim)";
    EXPECT_EQ(m.nonFiniteCount(), 0u);
    EXPECT_EQ(m.overloadCount(), 0u);
    EXPECT_LE(std::fabs(g.leadMeasured), 0.5) << "A's last real sample must leave within 0.5 source frame of its position";
    EXPECT_LE(std::fabs(g.bFirstPos), 0.5) << "B's first real sample must leave within 0.5 source frame of output position 0";
    EXPECT_NEAR(g.gap, g.gapFromBytes, 0.75);
    EXPECT_NEAR(g.gap, g.tail - g.gdPlanFrames, 2.0);
    EXPECT_NEAR(g.leaveToLeave, g.tail - g.gdPlanFrames + 1.0, 2.0);
    EXPECT_GE(g.markerRatio, 0.9) << "the last real frame must leave the chain at the level of a mid-track frame";
    return g;
}

/** A continuous sine across A -> finish() -> reset() -> B; prints the boundary figures. */
void MeasureSineBoundary(uint32_t source, uint32_t target, bool endAtPeak, const GapFigures& gap) {
    const size_t n = endAtPeak ? kTrackFrames : kZeroEndFrames;
    const double amp = 1.0;
    std::vector<float> a(n), b(kTrackFrames);
    for (size_t i = 0; i < n; ++i) a[i] = static_cast<float>(amp * std::sin(2.0 * kPi * static_cast<double>(i) / kPeriod));
    for (size_t i = 0; i < kTrackFrames; ++i) b[i] = static_cast<float>(amp * std::sin(2.0 * kPi * static_cast<double>(n + i) / kPeriod));

    DsdModulator m(source, target, 1);
    std::vector<uint8_t> bytesA, bytesB;
    RunMonoTrack(m, a, bytesA);
    m.reset();
    RunMonoTrack(m, b, bytesB);
    std::vector<uint8_t> stream = bytesA;
    stream.insert(stream.end(), bytesB.begin(), bytesB.end());

    const double ratio = static_cast<double>(target) / static_cast<double>(source);
    const std::vector<double> d = BenchDecoder(ratio).Decode(stream);
    const double gd = gap.gdPlanFrames;
    const double lead = gap.lead;
    const double startB = static_cast<double>(bytesA.size() * 8) / ratio;
    const double env = DsdModulator::kHeadroomLinear * amp;   // the sine's decoded amplitude

    // Decoded-domain figures (re the sine's own amplitude); stream time j == source time within the track.
    const double endLo = static_cast<double>(n - 1) + lead - 3.0;
    const double endHi = static_cast<double>(n) + lead + 8.0;
    const double onLo = startB + lead - 3.0;
    const double onHi = startB + lead + 10.0;
    const double endStep = MaxStep(d, Idx(endLo), Idx(endHi));
    const double onStep = MaxStep(d, Idx(onLo), Idx(onHi));
    const double overshoot = MaxAbs(d, Idx(endLo), Idx(onHi));
    const double natural = 2.0 * std::sin(kPi / static_cast<double>(kPeriod)) * env;
    auto db = [&](double x) { return 20.0 * std::log10(std::max(x, 1e-12) / env); };

    // Loop-side figures from the replica (the production loop carries no instrumentation).
    const Replica ra = RunReplica(source, target, a, m.tailFlushFrames());
    const Replica rb = RunReplica(source, target, b, m.tailFlushFrames());
    const size_t trimSteps = m.leadingTrimSteps();
    const bool match = EqualsReplicaAfterTrim(bytesA, ra, trimSteps / 8) && EqualsReplicaAfterTrim(bytesB, rb, trimSteps / 8);
    double maxVflush = 0.0, maxVb2ms = 0.0, maxVsteady = 0.0, maxVlead = 0.0;
    for (size_t i = ra.stepsAfterReal; i < ra.absV.size(); ++i) maxVflush = std::max(maxVflush, ra.absV[i]);
    const size_t twoMs = static_cast<size_t>(std::llround(0.002 * static_cast<double>(target)));
    for (size_t i = 0; i < std::min(trimSteps, rb.absV.size()); ++i) maxVlead = std::max(maxVlead, rb.absV[i]);
    for (size_t i = trimSteps; i < std::min(trimSteps + twoMs, rb.absV.size()); ++i) maxVb2ms = std::max(maxVb2ms, rb.absV[i]);
    for (size_t i = Idx((gd + 200.0) * ratio); i < Idx((gd + static_cast<double>(n) - 60.0) * ratio); ++i) maxVsteady = std::max(maxVsteady, ra.absV[i]);

    // The loop input across the hard edge (replica indices are untrimmed: the edge sits gd frames later).
    const size_t edgeLo = Idx(((static_cast<double>(n - 1) + gd) - 3.0) * ratio);
    const size_t edgeHi = Idx((static_cast<double>(n) + gd + 10.0) * ratio);
    double loopPeak = 0.0;
    for (size_t i = edgeLo; i < std::min(edgeHi, ra.u.size()); ++i) loopPeak = std::max(loopPeak, std::fabs(ra.u[i]));
    const double level = env * std::sin(2.0 * kPi * static_cast<double>(n - 1) / kPeriod);
    double fallUs = -1.0;
    if (endAtPeak) {
        size_t t90 = 0, t10 = 0;
        for (size_t i = edgeLo; i < std::min(edgeHi, ra.u.size()); ++i) {
            if (t90 == 0 && ra.u[i] <= 0.9 * level) t90 = i;
            if (t90 != 0 && t10 == 0 && ra.u[i] <= 0.1 * level) {
                t10 = i;
                break;
            }
        }
        if (t90 != 0 && t10 != 0) fallUs = static_cast<double>(t10 - t90) / static_cast<double>(target) * 1e6;
    }
    // B's onset in the loop input: 10 -> 90 % rise of the first sample's level.
    double riseUs = -1.0;
    {
        const double lb = env * std::sin(2.0 * kPi * static_cast<double>(n) / kPeriod);
        size_t r10 = 0, r90 = 0;
        const size_t hi = std::min(rb.u.size(), Idx((gd + 12.0) * ratio));
        for (size_t i = 0; i < hi; ++i) {
            if (r10 == 0 && rb.u[i] >= 0.1 * lb) r10 = i + 1;
            if (r10 != 0 && r90 == 0 && rb.u[i] >= 0.9 * lb) {
                r90 = i + 1;
                break;
            }
        }
        if (r10 != 0 && r90 != 0 && endAtPeak) riseUs = static_cast<double>(r90 - r10) / static_cast<double>(target) * 1e6;
    }

    std::printf("[bench] composite-sine target=%s src=%u end=%s gap_frames=%.2f leave_to_leave=%.2f first_sample_residual=%.3f step_end_dB_re_sine=%.2f step_onset_dB_re_sine=%.2f (sine natural step %.2f dB) max_|decoded|_over_envelope_dB=%.2f overloads=%llu clips=%llu non_finite=%llu max|v|_flush=%.3f max|v|_B_first2ms=%.3f max|v|_trimmed_lead=%.3f max|v|_steady_A=%.3f loop_input_peak_at_edge=%.3f (sine peak %.3f) loop_input_fall_90-10_us=%.2f loop_input_onset_rise_10-90_us=%.2f replica_matches_unit=%d\n",
                RateName(target), source, endAtPeak ? "peak" : "zero", gap.gap, gap.leaveToLeave, gap.bFirstPos, db(endStep), db(onStep), db(natural), db(overshoot),
                static_cast<unsigned long long>(m.overloadCount()), static_cast<unsigned long long>(m.clipCount()),
                static_cast<unsigned long long>(m.nonFiniteCount()), maxVflush, maxVb2ms, maxVlead, maxVsteady, loopPeak, env, fallUs, riseUs, match ? 1 : 0);

    EXPECT_EQ(m.nonFiniteCount(), 0u);
    EXPECT_EQ(m.overloadCount(), 0u);
    EXPECT_TRUE(match) << "the byte-checked replica must reproduce the unit exactly (after the trim)";
}

}  // namespace

class DsdModulatorComposite : public ::testing::TestWithParam<std::tuple<uint32_t, uint32_t>> {};

// TA1: track A (a continuous sine, full scale, 44 samples per period) runs through
//      process() and finish() to done, the unit is reset(), and track B (the same
//      sine, phase-continuous as if the file simply continued) runs the same way; the
//      concatenated bytes are decoded (Kaiser lowpass at 0.45 of the source rate,
//      decimated to source-rate frames) and measured, with impulse markers for the gap:
//      where A's last real sample leaves (within 0.5 source frame of its position), where
//      B's first real sample leaves (within 0.5 source frame of B's first output step),
//      the gap between A's last real input frame and B's first real output (equal to
//      tail flush minus group delay within 2 frames, and to the byte-count-derived
//      figure within 0.75), leave-to-leave (tail flush minus group delay plus 1, within
//      2 frames), and the peak decoded step at each edge in dB re the sine, the decoded
//      overshoot over the sine's envelope, and, from a replica of the loop checked equal
//      to the unit byte for byte on EVERY run (after the leading trim), the loop input's
//      peak and 90-10 % fall time across the end edge and the largest |v| during the
//      flush, the discarded lead and B's first 2 ms. Asserted: no non-finite sample, no
//      overload, the replica equality, the position and gap relations above, and the last
//      real frame leaving at the level of a mid-track frame. Every figure is printed.
// TA2: at a gapless track boundary the stream delivers A's last real sample, a measured
//      gap, and B's first real sample at output position 0; nothing is dropped or
//      altered, and the edge transients are recorded as figures.
// TA3: the COMPOSITE boundary is measured, never claimed:
//      flush only, leading delay trimmed, no sample altered.
//      Mutation: finish() flushes too little (the last marker is lost), the trim is not
//      applied or is applied twice (the position and gap relations and the replica
//      equality break), or reset() leaves chain residue (the replica equality breaks).
TEST_P(DsdModulatorComposite, BoundaryAfterTheTrim) {
    const uint32_t target = std::get<0>(GetParam());
    const uint32_t source = std::get<1>(GetParam());
    const GapFigures gap = MeasureGap(source, target);
    for (bool endAtPeak : {true, false}) MeasureSineBoundary(source, target, endAtPeak, gap);
}

INSTANTIATE_TEST_SUITE_P(PerPair, DsdModulatorComposite,
                         ::testing::Combine(::testing::Values(kDsd64, kDsd128, kDsd256, kDsd512, kDsd1024), ::testing::Values(44100u, 48000u)),
                         [](const ::testing::TestParamInfo<std::tuple<uint32_t, uint32_t>>& info) {
                             return std::string(RateName(std::get<0>(info.param))) + "_from_" + std::to_string(std::get<1>(info.param));
                         });

// TA1: for every supported pair the unit's leading trim equals 8 x round(group delay x
//      target rate / 8) steps (the quantisation rule: whole bytes nearest to the delay),
//      a multiple of 8, and within 4 steps (at most 0.5 source frame) of the exact
//      delay; the printed residual is the delay the trim does not cover.
// TA2: the discarded start-up response is exactly the chain's delay to within half a
//      source frame, so a track's first real sample leaves at output position 0 and
//      no real sample is discarded.
// TA3: dsd_modulator.h "Splice" (quantisation rule; the leading delay is trimmed).
//      Mutation: the trim is computed from a different delay, rounded to a different
//      grid, or not a whole number of bytes -> the equality or the 4-step bound trips.
TEST(DsdModulatorLeadingTrim, QuantisationRuleAndResidual) {
    size_t pairs = 0;
    for (uint32_t source : CandidateSources()) {
        for (uint32_t target : kAllTargets) {
            if (DsdModulator::Supports(source, target, 1) != DsdModulatorStatus::kOk) continue;
            ++pairs;
            DsdModulator m(source, target, 1);
            DsdModulatorDescription d{};
            ASSERT_EQ(DsdModulator::Describe(source, target, &d), DsdModulatorStatus::kOk);
            const double ratio = static_cast<double>(target) / static_cast<double>(source);
            const size_t trim = m.leadingTrimSteps();
            EXPECT_EQ(trim, static_cast<size_t>(8 * std::llround(d.groupDelayFrames * ratio / 8.0))) << source << " -> " << target;
            EXPECT_EQ(trim % 8, 0u);
            const double exactSteps = d.groupDelayFrames * ratio;
            EXPECT_LE(std::fabs(static_cast<double>(trim) - exactSteps), 4.0 + 1e-9) << source << " -> " << target;
            EXPECT_LE(std::fabs(ResidualLead(m)), 0.5 + 1e-9);
            EXPECT_TRUE(d.leadingDelayTrimmed);
            EXPECT_EQ(static_cast<size_t>(d.tailFlushFrames), m.tailFlushFrames());
            if (source == 44100 || source == 48000) {
                std::printf("[bench] trim src=%u target=%s group_delay=%.4f frames exact_steps=%.2f trim_steps=%zu residual_lead_frames=%+.4f tail_flush=%d\n",
                            source, RateName(target), d.groupDelayFrames, exactSteps, trim, ResidualLead(m), d.tailFlushFrames);
            }
        }
    }
    EXPECT_GT(pairs, 20u);
}

// TA1: for each target and both source families, a track holding one impulse at frame
//      40 (after a fresh construction, and again after a reset() that follows a loud
//      track) is decoded: the impulse leaves within 0.5 source frame of frame 40 (the
//      exact residual is printed), and an impulse at frame 0 leaves within the first two
//      decoded frames; the unit's bytes equal the replica's steps from the trim onward.
// TA2: after construction and after every reset or seek the first real sample of the
//      stream leaves at output position 0, not a chain delay later.
// TA3: the leading delay is trimmed after reset().
//      Mutation: reset() does not re-arm the trim, or the trim is dropped -> the position
//      is a group delay (about 53 frames) late and the assertions trip.
TEST(DsdModulatorLeadingTrim, FirstRealSampleLeavesAtPositionZero) {
    for (uint32_t target : kAllTargets) {
        for (uint32_t source : {44100u, 48000u}) {
            const double ratio = static_cast<double>(target) / static_cast<double>(source);
            const BenchDecoder decoder(ratio);
            auto runImpulse = [&](DsdModulator& m, size_t at, std::vector<uint8_t>* bytesOut) {
                std::vector<float> frames(300, 0.0f);
                frames[at] = 0.8f;
                std::vector<uint8_t> bytes;
                RunMonoTrack(m, frames, bytes);
                const std::vector<double> d = decoder.Decode(bytes);
                if (bytesOut != nullptr) *bytesOut = bytes;
                return d;
            };
            DsdModulator fresh(source, target, 1);
            double h = 0.0;
            std::vector<uint8_t> freshBytes;
            const double posFresh = PeakNear(runImpulse(fresh, 40, &freshBytes), 40.0, &h) - 40.0;
            const Replica rep = [&] {
                std::vector<float> frames(300, 0.0f);
                frames[40] = 0.8f;
                return RunReplica(source, target, frames, fresh.tailFlushFrames());
            }();
            EXPECT_TRUE(EqualsReplicaAfterTrim(freshBytes, rep, fresh.leadingTrimSteps() / 8)) << RateName(target) << " " << source;
            DsdModulator used(source, target, 1);
            Capture loud = Feed(used, 3000, Sine(source, 1234.5, 0.9));
            used.reset();
            std::vector<uint8_t> usedBytes;
            const double posUsed = PeakNear(runImpulse(used, 40, &usedBytes), 40.0, &h) - 40.0;
            EXPECT_EQ(usedBytes, freshBytes) << "after reset() the stream equals a fresh unit's";
            DsdModulator zero(source, target, 1);
            const std::vector<double> d0 = runImpulse(zero, 0, nullptr);
            size_t argmax = 0;
            for (size_t j = 0; j < 5; ++j) {
                if (std::fabs(d0[j]) > std::fabs(d0[argmax])) argmax = j;
            }
            std::printf("[bench] first-sample target=%s src=%u impulse@40 position_residual fresh=%+.3f after_reset=%+.3f (analytic lead %+.3f) impulse@0 argmax_frame=%zu\n",
                        RateName(target), source, posFresh, posUsed, ResidualLead(fresh), argmax);
            EXPECT_LE(std::fabs(posFresh), 0.5);
            EXPECT_LE(std::fabs(posUsed), 0.5);
            EXPECT_LE(argmax, 1u);
        }
    }
}

// TA1: process() with pcm == nullptr and frames > 0 is rejected: it returns {0, 0},
//      consumes nothing and delivers nothing, and the unit's next output equals a
//      fresh unit's (no silent zero feed advanced the chain); process(nullptr, 0)
//      remains the pure drain.
// TA2: a caller bug (a null buffer) can never put silence into the stream.
// TA3: the public path must not carry finish()'s zero feed.
//      Mutation: process() treats a null pcm as zeros -> frames are consumed and the
//      streams differ.
TEST(DsdModulatorAdmission, NullPcmWithFramesIsRejectedNotZeroFed) {
    DsdModulator a(44100, kDsd128, 2);
    std::vector<uint8_t> out(64 * 2, 0xEE);
    const auto r = a.process(nullptr, 500, out.data(), 64);
    EXPECT_EQ(r.framesConsumed, 0u);
    EXPECT_EQ(r.bytesPerChannel, 0u);
    EXPECT_EQ(out[0], 0xEE);
    const auto drain = a.process(nullptr, 0, out.data(), 64);
    EXPECT_EQ(drain.framesConsumed, 0u);
    EXPECT_EQ(drain.bytesPerChannel, 0u);
    DsdModulator fresh(44100, kDsd128, 2);
    const Capture x = Feed(a, 2500, Sine(44100, 777.0, 0.3));
    const Capture y = Feed(fresh, 2500, Sine(44100, 777.0, 0.3));
    EXPECT_EQ(x.bytes, y.bytes);
}

// TA1: Supports() classifies in the order channel count, target rate, source rate,
//      minimum OSR, and a zero or non-representable rate is a plain refusal:
//      Supports(44100, 0, 2) is kUnsupportedTargetRate, Supports(0, DSD64, 5) is
//      kUnsupportedChannelCount, Supports(0, DSD64, 2) is kUnsupportedSourceRate,
//      Supports(0, 0, 2) is kUnsupportedTargetRate.
// TA2: the refusal reason the Signal Path names is the one the unit itself gives, for
//      every malformed request the platform layer can pass.
// TA3: the JNI layer must not pre-classify (non-positive
//      rates are handed to Supports as 0). Mutation: reorder the checks or let a zero
//      source rate reach the ratio test -> a row flips.
TEST(DsdModulatorAdmission, ZeroRatesAndClassificationOrder) {
    EXPECT_EQ(DsdModulator::Supports(44100, 0, 2), DsdModulatorStatus::kUnsupportedTargetRate);
    EXPECT_EQ(DsdModulator::Supports(0, kDsd64, 5), DsdModulatorStatus::kUnsupportedChannelCount);
    EXPECT_EQ(DsdModulator::Supports(0, kDsd64, 2), DsdModulatorStatus::kUnsupportedSourceRate);
    EXPECT_EQ(DsdModulator::Supports(0, 0, 2), DsdModulatorStatus::kUnsupportedTargetRate);
    EXPECT_EQ(DsdModulator::Supports(44100, 0, 0), DsdModulatorStatus::kUnsupportedChannelCount);
    DsdModulatorDescription d{};
    EXPECT_EQ(DsdModulator::Describe(0, kDsd64, &d), DsdModulatorStatus::kUnsupportedSourceRate);
    EXPECT_EQ(DsdModulator::Describe(44100, 0, &d), DsdModulatorStatus::kUnsupportedTargetRate);
}

// ===========================================================================
// Stereo lanes, in-loop overload
// recovery, reset with a queued output, delay and trim by MEASUREMENT, clamp
// symmetry. Every test below carries TA1 / TA2 / TA3 per
// Doctrine/test_attestation_charter.md (attestation.TA1..TA3).
// ===========================================================================

namespace {

bool BitAt(const std::vector<uint8_t>& bytes, size_t i) { return ((bytes[i / 8] >> (7 - (i % 8))) & 1) != 0; }

/**
 * Runs `frames` frames through the unit one CHUNK per process() call and returns lane `lane`'s loop input
 * (after headroom, oversampler and clamp: exactly what the quantiser saw) from step 0 of the unit, i.e.
 * BEFORE the leading trim, which only withholds delivered bytes (read through the test-only friend).
 */
std::vector<double> RunTapped(DsdModulator& m, size_t frames, const Gen& gen, int lane) {
    const size_t chunk = m.plan().chunkFrames();
    const size_t budget = m.plan().maxOutputSamples() / 8 + 2;
    const size_t ch = static_cast<size_t>(m.channels());
    std::vector<float> pcm(chunk * ch);
    std::vector<uint8_t> out(budget * ch);
    std::vector<double> u;
    for (size_t done = 0; done < frames;) {
        const size_t n = std::min(chunk, frames - done);
        for (size_t i = 0; i < n; ++i)
            for (size_t c = 0; c < ch; ++c) pcm[i * ch + c] = gen(done + i, static_cast<int>(c));
        const auto r = m.process(pcm.data(), n, out.data(), budget);
        if (r.framesConsumed != n) {
            ADD_FAILURE() << "one chunk per call expected (consumed " << r.framesConsumed << " of " << n << ")";
            return u;
        }
        DsdModulatorTestAccess::AppendLoopInput(m, lane, &u);
        done += n;
    }
    return u;
}

/** DTFT of y (samples at `target` Hz) at fHz: phase in radians and magnitude. */
double DtftPhase(const std::vector<double>& y, uint32_t target, double fHz, double* magnitude) {
    const double w = 2.0 * kPi * fHz / static_cast<double>(target);
    double re = 0.0;
    double im = 0.0;
    for (size_t n = 0; n < y.size(); ++n) {
        const double a = w * static_cast<double>(n);
        re += y[n] * std::cos(a);
        im -= y[n] * std::sin(a);
    }
    if (magnitude != nullptr) *magnitude = std::sqrt(re * re + im * im);
    return std::atan2(im, re);
}

/**
 * Delay, in SOURCE frames, of an impulse response y (target-rate samples; the impulse entered at source frame 0)
 * from the phase of its DTFT: arg X(f) = -2 pi f D for a linear-phase chain. Independent of the plan's group-delay
 * formula (it never reads it). A coarse reading at 50 Hz (D < 20 ms for every supported pair, so unambiguous: the
 * longest chain, the 44.1 kHz family at 11.025 kHz, delays about 16 ms through its 681-tap stage 0) selects the
 * cycle count of the fine reading at 1 kHz, whose phase error from the stopband residue is twenty times smaller in
 * time. `magnitude` is |X| at 100 Hz.
 */
double PhaseDelayFrames(const std::vector<double>& y, uint32_t source, uint32_t target, double* magnitude) {
    constexpr double kCoarseHz = 50.0;
    constexpr double kFineHz = 1000.0;
    constexpr double kMagnitudeHz = 100.0;
    if (magnitude != nullptr) DtftPhase(y, target, kMagnitudeHz, magnitude);
    double secondsCoarse = -DtftPhase(y, target, kCoarseHz, nullptr) / (2.0 * kPi * kCoarseHz);
    if (secondsCoarse < 0.0) secondsCoarse += 1.0 / kCoarseHz;
    double secondsFine = -DtftPhase(y, target, kFineHz, nullptr) / (2.0 * kPi * kFineHz);
    secondsFine += std::round((secondsCoarse - secondsFine) * kFineHz) / kFineHz;
    return secondsFine * static_cast<double>(source);
}

}  // namespace

// TA1: for each of seven (source, target) pairs (four from the 48 kHz family: 48k->DSD64,
//      48k->DSD128, 96k->DSD128, 192k->DSD256; three from the 44.1 kHz family: 44.1k->DSD64,
//      44.1k->DSD256 and 352.8k->DSD64, the last at the minimum oversampling ratio), a stereo unit fed DIFFERENT left and right
//      programs (997 Hz and 3331 Hz sines, different amplitudes and phase) delivers lane 0 equal
//      byte for byte to an independent MONO unit fed the left program and lane 1 equal byte for
//      byte to an independent mono unit fed the right program (the mono units use different call
//      and budget sizes), and the two lanes differ from each other.
// TA2: the left and right channels of a stereo track reach the DAC as each channel's own
//      music; a lane that read the other lane's samples or oversampler output would play one
//      channel's music in both ears (a mono collapse of the stereo image).
// TA3: stereo lockstep (per-lane arithmetic identical for LANES = 1 and 2)
//      and the dsd_modulator.cpp kernel contract (a mono stream equals channel 0 of a stereo
//      pair exactly). Mutation: lane 1 reads lane
//      0's loop input or the PCM de-interleave always reads lane 0 -> lane 1 equals
//      the LEFT mono stream and the right-lane equality fails.
TEST(DsdModulatorLanes, StereoLanesEqualIndependentMonoUnits) {
    struct Pair {
        uint32_t source, target;
    };
    const Pair pairs[] = {{44100, kDsd64},  {44100, kDsd256}, {48000, kDsd64}, {48000, kDsd128},
                          {96000, kDsd128}, {192000, kDsd256}, {352800, kDsd64}};
    for (const Pair& p : pairs) {
        ASSERT_EQ(DsdModulator::Supports(p.source, p.target, 2), DsdModulatorStatus::kOk);
        const uint32_t source = p.source;
        const Gen gen = [source](size_t i, int c) -> float {
            const double hz = (c == 0) ? 997.0 : 3331.0;
            const double amp = (c == 0) ? 0.7 : 0.55;
            return static_cast<float>(amp * std::sin(2.0 * kPi * hz * static_cast<double>(i) / source + (c == 0 ? 0.0 : 0.4)));
        };
        const size_t frames = 6000;
        DsdModulator stereo(p.source, p.target, 2);
        DsdModulator monoL(p.source, p.target, 1);
        DsdModulator monoR(p.source, p.target, 1);
        const Capture st = Feed(stereo, frames, gen, 2048, 4096);
        const Capture l = Feed(monoL, frames, [&](size_t i, int) { return gen(i, 0); }, 333, 100);
        const Capture r = Feed(monoR, frames, [&](size_t i, int) { return gen(i, 1); }, 777, 250);
        ASSERT_GE(st.bytes[0].size(), 64u) << p.source << " -> " << p.target;
        EXPECT_EQ(st.bytes[0], l.bytes[0]) << "lane 0 != mono(L): " << p.source << " -> " << RateName(p.target);
        EXPECT_EQ(st.bytes[1], r.bytes[0]) << "lane 1 != mono(R): " << p.source << " -> " << RateName(p.target);
        EXPECT_NE(st.bytes[0], st.bytes[1]) << "the two lanes carry different programs: " << p.source << " -> " << RateName(p.target);
        EXPECT_NE(l.bytes[0], r.bytes[0]);
    }
}

// TA1: at EACH of the five targets (44.1 kHz source, 3 s) a stereo unit (the lane-packed kernel) is fed two DIFFERENT
//      programs that provoke every counted event: a loud 19.3 kHz sine on the left (three times full scale for half of
//      every half second, so the clamp bites and the loop overloads at the rates where it can), a burst of 40
//      alternating +-1e6 samples and one NaN; on the right a 1 kHz + 15 kHz sum at 1.9 times full scale, one +infinity
//      and a burst of 11 FLT_MAX samples. Two independent MONO units (the scalar kernel; different call and budget
//      sizes) are fed the left and right programs. Asserted: lane 0 equals mono(L) and lane 1 equals mono(R) byte for
//      byte through finish(), and the stereo unit's overload, clip and non-finite counters each equal the sum of the
//      two mono units' (the non-finite sum is exactly 2); at DSD64 the overload counter is non-zero (the overload
//      path of the packed kernel was exercised).
// TA2: the two kernels count and recover from a loop overload, a clamp, a NaN and an infinity identically, so a
//      listener's stereo stream carries exactly the confessions and exactly the bits two independent channels would
//      (a lane that skipped an overload's state reset, or counted it twice, would play different bytes in one ear and
//      confess a different number).
// TA3: the lane-packed loop of dsd_modulator.cpp (every operation element-wise IEEE in the scalar
//      kernel's order) beside the scalar kernel that remains for mono, and the counters the caller confesses (E19 overload, E41 non-finite) or counts in the diagnostics (clips).
//      Mutation: one lane's state update in the packed kernel in another order, or its overload reset dropped ->
//      the bytes or the sums differ.
TEST(DsdModulatorLanes, PackedStereoEqualsScalarMonoUnderOverloadsClipsAndNonFinite) {
    constexpr uint32_t source = 44100;
    const size_t frames = 3 * static_cast<size_t>(source);
    const Gen gen = [](size_t i, int c) -> float {
        const double t = static_cast<double>(i) / source;
        if (c == 0) {
            if (i >= 20000 && i < 20040) return (i & 1u) ? 1.0e6f : -1.0e6f;
            if (i == 50000) return std::numeric_limits<float>::quiet_NaN();
            const double hot = (i / 11025) % 2 == 0 ? 3.0 : 0.75;
            return static_cast<float>(hot * std::sin(2.0 * kPi * 19300.0 * t));
        }
        if (i == 60000) return std::numeric_limits<float>::infinity();
        if (i >= 90000 && i < 90011) return std::numeric_limits<float>::max();
        return static_cast<float>(1.0 * std::sin(2.0 * kPi * 1000.0 * t) + 0.9 * std::sin(2.0 * kPi * 15000.0 * t + 0.7));
    };
    uint64_t overloadsAtDsd64 = 0;
    for (uint32_t target : kAllTargets) {
        ASSERT_EQ(DsdModulator::Supports(source, target, 2), DsdModulatorStatus::kOk);
        DsdModulator stereo(source, target, 2);
        DsdModulator monoL(source, target, 1);
        DsdModulator monoR(source, target, 1);
        Capture st = Feed(stereo, frames, gen, 2048, 4096);
        FinishInto(stereo, st, 4096);
        Capture l = Feed(monoL, frames, [&](size_t i, int) { return gen(i, 0); }, 333, 100);
        FinishInto(monoL, l, 77);
        Capture r = Feed(monoR, frames, [&](size_t i, int) { return gen(i, 1); }, 777, 250);
        FinishInto(monoR, r, 131);
        ASSERT_GE(st.bytes[0].size(), 1000u) << RateName(target);
        EXPECT_EQ(st.bytes[0], l.bytes[0]) << "lane 0 != mono(L): " << RateName(target);
        EXPECT_EQ(st.bytes[1], r.bytes[0]) << "lane 1 != mono(R): " << RateName(target);
        EXPECT_EQ(stereo.overloadCount(), monoL.overloadCount() + monoR.overloadCount()) << RateName(target);
        EXPECT_EQ(stereo.clipCount(), monoL.clipCount() + monoR.clipCount()) << RateName(target);
        EXPECT_EQ(stereo.nonFiniteCount(), monoL.nonFiniteCount() + monoR.nonFiniteCount()) << RateName(target);
        EXPECT_EQ(stereo.nonFiniteCount(), 2u) << RateName(target);
        EXPECT_GT(stereo.clipCount(), 0u) << RateName(target);
        std::printf("[bench] packed-vs-scalar target=%s overloads L=%llu R=%llu stereo=%llu clips=%llu non_finite=%llu\n", RateName(target),
                    static_cast<unsigned long long>(monoL.overloadCount()), static_cast<unsigned long long>(monoR.overloadCount()),
                    static_cast<unsigned long long>(stereo.overloadCount()), static_cast<unsigned long long>(stereo.clipCount()),
                    static_cast<unsigned long long>(stereo.nonFiniteCount()));
        if (target == kDsd64) overloadsAtDsd64 = stereo.overloadCount();
    }
    EXPECT_GT(overloadsAtDsd64, 0u) << "the DSD64 program must provoke a loop overload so the packed overload path is exercised";
}

// TA1: for each of the five targets (loop orders 8, 7, 6, 6, 6), before the first process() call,
//      lane 1 of a STEREO unit has its loop state overwritten through the test-only friend with
//      a value beyond the overload threshold (state[0] = 100, state[1..7] = 3), lane 0 being
//      left at the settled zero. Zero input is then fed. Asserted: the
//      unit's overload counter advanced by exactly 1 (the loop itself detected and counted the
//      event at step 0), lane 1's delivered bit stream from bit i + 1 equals a fresh mono
//      unit's stream from bit i for the whole run (the state was zeroed by the loop at the
//      overload step and the lane continued from the settled zero, with no reset() from the
//      test), lane 0 equals the fresh mono stream exactly (the neighbour lane was untouched),
//      every lane state stays finite, and kOverloadThreshold is pinned to 4.0.
// TA2: a loop failure in one channel is cleared by the loop itself, counted so the caller can
//      surface it, and does not become a burst of garbage or a mute channel; the other
//      channel is not disturbed.
// TA3: dsd_modulator.h "Overload" (|v| > 4 resets the loop state to zero, increments
//      overloadCount() and continues; none is silent).
//      Mutation: the overload branch does not
//      zero the state -> the counter exceeds 1 and the bits differ; the threshold is
//      raised to 400 -> no overload is counted at all and the pin trips.
TEST(DsdModulatorFaults, OverloadZeroesTheLaneStateInsideTheLoop) {
    EXPECT_EQ(DsdModulator::kOverloadThreshold, 4.0);
    for (uint32_t target : kAllTargets) {
        DsdModulator seeded(44100, target, 2);
        DsdModulator fresh(44100, target, 1);
        DsdModulatorTestAccess::SeedLaneState(seeded, 1, 100.0, 3.0);
        const Gen zero = [](size_t, int) { return 0.0f; };
        const Capture a = Feed(seeded, 400, zero);
        const Capture f = Feed(fresh, 400, zero);
        EXPECT_EQ(seeded.overloadCount(), 1u) << RateName(target) << ": exactly one overload, at step 0, counted by the loop";
        EXPECT_EQ(fresh.overloadCount(), 0u);
        ASSERT_GE(f.bytes[0].size(), 256u);
        ASSERT_EQ(a.bytes[0].size(), f.bytes[0].size());
        EXPECT_EQ(a.bytes[0], f.bytes[0]) << RateName(target) << ": the untouched lane equals the fresh mono unit";
        const size_t bits = f.bytes[0].size() * 8;
        size_t firstMismatch = bits;
        for (size_t i = 0; i + 1 < bits; ++i) {
            if (BitAt(a.bytes[1], i + 1) != BitAt(f.bytes[0], i)) {
                firstMismatch = i;
                break;
            }
        }
        EXPECT_EQ(firstMismatch, bits) << RateName(target) << ": lane 1 must continue from the settled zero one step after the overload";
        for (int lane = 0; lane < 2; ++lane) {
            for (int k = 0; k < seeded.loopOrder(); ++k) {
                EXPECT_TRUE(std::isfinite(DsdModulatorTestAccess::LaneState(seeded, lane, k))) << RateName(target) << " lane " << lane << " k " << k;
            }
        }
        std::printf("[bench] overload-in-loop target=%s order=%d overloads=%llu lane1_first_mismatch_bit=%zu of %zu\n", RateName(target),
                    seeded.loopOrder(), static_cast<unsigned long long>(seeded.overloadCount()), firstMismatch, bits);
    }
}

// TA1: on a stereo DSD64 unit with the input clamp lifted (test-only friend), lane 0 is driven
//      with a +1.9 DC (loop input 0.95, beyond the stable range) and lane 1 with a 1 kHz sine;
//      the overload counter advances, lane 1 equals an independent mono unit run under the same
//      lifted clamp (the neighbour lane is isolated from the failing lane), and every state of
//      both lanes is finite afterwards. The clamp is then restored and benign sines are fed to
//      both lanes WITHOUT any reset(): after a settling window the overload counter stops
//      advancing, the states stay finite and the delivered bit density stays between 5 % and 95 %.
// TA2: after a hard overload (a corrupt or extreme passage) the stream recovers by itself to
//      normal music on both channels, with no reset, no burst of noise left behind and no
//      permanently failing loop.
// TA3: dsd_modulator.h "Overload" and "Stability" (every overload resets the loop state and is
//      counted). Mutation: the overload branch does not zero the state ->
//      the loop keeps overloading after the clamp is restored (the counter never settles).
TEST(DsdModulatorFaults, HotLaneRecoversWithoutAResetAndTheNeighbourIsIsolated) {
    const uint32_t source = 44100;
    const Gen hot = [](size_t i, int c) -> float {
        if (c == 0) return 1.9f;
        return static_cast<float>(0.5 * std::sin(2.0 * kPi * 1000.0 * static_cast<double>(i) / source));
    };
    DsdModulator m(source, kDsd64, 2);
    DsdModulatorTestAccess::SetInputClamp(m, 5.0);
    const Capture hotRun = Feed(m, 4000, hot);
    const uint64_t afterHot = m.overloadCount();
    EXPECT_GT(afterHot, 0u);
    DsdModulator monoR(source, kDsd64, 1);
    DsdModulatorTestAccess::SetInputClamp(monoR, 5.0);
    const Capture rRun = Feed(monoR, 4000, [&](size_t i, int) { return hot(i, 1); });
    EXPECT_EQ(hotRun.bytes[1], rRun.bytes[0]) << "the healthy lane must be unaffected by its neighbour's overloads";
    for (int lane = 0; lane < 2; ++lane) {
        for (int k = 0; k < m.loopOrder(); ++k) EXPECT_TRUE(std::isfinite(DsdModulatorTestAccess::LaneState(m, lane, k)));
    }

    DsdModulatorTestAccess::SetInputClamp(m, DsdModulator::kInputClamp);
    const Gen benign = [](size_t i, int c) -> float {
        return static_cast<float>(0.5 * std::sin(2.0 * kPi * (c == 0 ? 1000.0 : 1500.0) * static_cast<double>(i) / source));
    };
    Feed(m, 2000, benign);   // settling window
    const uint64_t settled = m.overloadCount();
    const Capture tail = Feed(m, 4000, benign);
    EXPECT_EQ(m.overloadCount(), settled) << "the loop must stop overloading once the input is back in range (no reset() was called)";
    for (int lane = 0; lane < 2; ++lane) {
        for (int k = 0; k < m.loopOrder(); ++k) EXPECT_TRUE(std::isfinite(DsdModulatorTestAccess::LaneState(m, lane, k)));
        size_t ones = 0;
        for (uint8_t b : tail.bytes[static_cast<size_t>(lane)]) ones += static_cast<size_t>(__builtin_popcount(b));
        const double density = static_cast<double>(ones) / static_cast<double>(tail.bytes[static_cast<size_t>(lane)].size() * 8);
        EXPECT_GT(density, 0.05) << "lane " << lane;
        EXPECT_LT(density, 0.95) << "lane " << lane;
    }
    std::printf("[bench] hot-lane-recovery overloads_after_hot=%llu overloads_after_settle=%llu overloads_at_end=%llu\n",
                static_cast<unsigned long long>(afterHot), static_cast<unsigned long long>(settled),
                static_cast<unsigned long long>(m.overloadCount()));
}

// TA1: for two sources (44.1 kHz and 48 kHz families) and two targets, a stereo unit is fed
//      3000 loud frames through a 16-byte output budget, so bytes completed by the chunk remain
//      QUEUED (verified through the test-only friend: queued > 0, and fewer frames were consumed
//      than offered); reset() is called with that queue pending (the friend then reads 0 queued);
//      the unit is then fed quieter material and its bytes must equal a FRESH unit fed the same.
// TA2: a seek or a track change taken while the previous position still has audio queued never
//      plays a stale fragment of the old position at the start of the new one.
// TA3: dsd_modulator.h "Splice" (reset() restores zero loop state, empty interpolation
//      histories and empty pending bytes); a production seek is exactly
//      reset-with-queue-pending. Mutation: reset() leaves
//      the queued bytes -> they are delivered first after the reset and the streams differ.
TEST(DsdModulatorSplice, ResetDiscardsAPendingOutputQueue) {
    for (uint32_t source : {44100u, 48000u}) {
        for (uint32_t target : {kDsd64, kDsd256}) {
            const size_t frames = 3000;
            const Gen loud = [source](size_t i, int c) -> float {
                return static_cast<float>(0.9 * std::sin(2.0 * kPi * (c == 0 ? 1234.5 : 2222.0) * static_cast<double>(i) / source));
            };
            std::vector<float> pcm(frames * 2);
            for (size_t i = 0; i < frames; ++i) {
                pcm[2 * i] = loud(i, 0);
                pcm[2 * i + 1] = loud(i, 1);
            }
            DsdModulator used(source, target, 2);
            std::vector<uint8_t> out(16 * 2);
            const auto r = used.process(pcm.data(), frames, out.data(), 16);
            EXPECT_EQ(r.bytesPerChannel, 16u);
            EXPECT_LT(r.framesConsumed, frames) << "the byte budget, not the input, must have stopped the call";
            const size_t queued = DsdModulatorTestAccess::QueuedBytes(used);
            EXPECT_GT(queued, 0u) << "bytes must still be queued when reset() is called: " << source << " " << RateName(target);
            used.reset();
            EXPECT_EQ(DsdModulatorTestAccess::QueuedBytes(used), 0u);
            DsdModulator fresh(source, target, 2);
            const Gen quiet = Sine(source, 777.0, 0.3);
            const Capture a = Feed(used, 3000, quiet);
            const Capture b = Feed(fresh, 3000, quiet);
            EXPECT_EQ(a.bytes, b.bytes) << RateName(target) << " src " << source << " (queued at reset: " << queued << " bytes per channel)";
            std::printf("[bench] reset-with-queue src=%u target=%s queued_bytes_per_channel_at_reset=%zu frames_consumed=%zu of %zu\n", source,
                        RateName(target), queued, r.framesConsumed, frames);
        }
    }
}

// TA1: for EVERY supported (source, target) pair (both families, every rate in -2..4 octaves),
//      a mono unit is fed a single impulse at source frame 0 followed by tailFlushFrames() + 24
//      zero frames (the WINDOW length is taken from the plan's flush figure with a 24-frame
//      margin; the plan's delay figure is never read to measure), one chunk per call, and the loop input it produced (read through the
//      test-only friend, from step 0, BEFORE the trim) is analysed by the phase of its DTFT
//      (a coarse reading at 100 Hz picks the cycle count of the fine reading at 1 kHz). Asserted: (1) the measured delay equals the plan's group-delay figure within
//      1e-6 source frame (the figure is not read to measure; it is only compared); (2) the
//      response's magnitude at 100 Hz equals the interpolator's DC gain (ratio x impulse x
//      headroom) within 1e-4; (3)
//      the delay the trim leaves undiscarded, measured delay x ratio - leadingTrimSteps(),
//      is within 4 lane-steps and within 0.5 source frame, for every pair.
// TA2: the first real sample of every track leaves the DAC stream at output position 0 to
//      within half a source frame and the chain's start-up silence is the length the unit
//      claims; no real sample is discarded and no start-up residue is kept.
// TA3: dsd_modulator.h "Splice" (trim = whole bytes nearest groupDelaySeconds() x target rate,
//      never more than 4 steps from the exact figure, at most 0.5 source frame at the minimum
//      oversampling ratio) and the Signal Path group-delay figure; the trim and
//      describe() tests are measured, not recomputed from the same plan figure.
//      The coarse phase reading is taken at 50 Hz (D < 20 ms), because the shaped chain's 681-tap
//      stage 0 lengthens the delay beyond the 10 ms a 100 Hz reading could resolve at the lowest
//      sources (11.025 kHz, 12 kHz). The two stated figures below are the stage-0 delays:
//      the 44.1 kHz family at DSD64 180.859375 source frames (4.101 ms), the 48 kHz
//      family 177.360544 frames (3.695 ms), each pinned against the MEASURED delay, not the plan's.
//      Mutation: the stage-0 delay term is off by half a frame (the FIR's M, or the 48 kHz
//      family's first halfband) or the 147/80 centre is off by half a frame -> the plan
//      figure leaves the measured figure by 0.5 frame, far beyond 1e-6.
TEST(DsdModulatorLeadingTrim, DelayAndTrimAreMeasuredNotRecomputed) {
    size_t pairs = 0;
    double worstDelayErr = 0.0;
    double worstResidualSteps = 0.0;
    double worstResidualFrames = 0.0;
    for (uint32_t source : CandidateSources()) {
        for (uint32_t target : kAllTargets) {
            if (DsdModulator::Supports(source, target, 1) != DsdModulatorStatus::kOk) continue;
            ++pairs;
            DsdModulator m(source, target, 1);
            const float amp = 0.2f;
            const size_t frames = 1 + m.tailFlushFrames() + 24;
            const std::vector<double> y = RunTapped(m, frames, [amp](size_t i, int) { return i == 0 ? amp : 0.0f; }, 0);
            ASSERT_FALSE(y.empty());
            double mag = 0.0;
            const double measured = PhaseDelayFrames(y, source, target, &mag);
            const double ratio = static_cast<double>(target) / static_cast<double>(source);
            const double planFrames = m.groupDelaySeconds() * static_cast<double>(source);
            EXPECT_NEAR(measured, planFrames, 1e-6) << source << " -> " << RateName(target);
            EXPECT_NEAR(mag / (ratio * static_cast<double>(amp) * DsdModulator::kHeadroomLinear), 1.0, 1e-4) << source << " -> " << RateName(target);
            const double residualSteps = measured * ratio - static_cast<double>(m.leadingTrimSteps());
            EXPECT_LE(std::fabs(residualSteps), 4.0 + 1e-6) << source << " -> " << RateName(target);
            EXPECT_LE(std::fabs(residualSteps) / ratio, 0.5) << source << " -> " << RateName(target);
            if (std::fabs(measured - planFrames) > 1e-7) {
                std::printf("[bench] measured-delay src=%u target=%s |measured-plan|=%.3e frames (above 1e-7; the assertion is 1e-6)\n", source,
                            RateName(target), std::fabs(measured - planFrames));
            }
            if (target == kDsd64 && source == 44100) {
                EXPECT_NEAR(measured, 180.859375, 1e-6) << "44.1 kHz family, F-AB (b) stage 0";
            }
            if (target == kDsd64 && source == 48000) {
                EXPECT_NEAR(measured, 177.360544, 1e-6) << "48 kHz family, F-AB (b) front end";
            }
            worstDelayErr = std::max(worstDelayErr, std::fabs(measured - planFrames));
            worstResidualSteps = std::max(worstResidualSteps, std::fabs(residualSteps));
            worstResidualFrames = std::max(worstResidualFrames, std::fabs(residualSteps) / ratio);
            if (source == 44100 || source == 48000) {
                std::printf("[bench] measured-delay src=%u target=%s measured=%.9f plan=%.9f frames err=%.2e trim_steps=%zu residual_steps=%+.4f (%+.5f frames)\n",
                            source, RateName(target), measured, planFrames, measured - planFrames, m.leadingTrimSteps(), residualSteps,
                            residualSteps / ratio);
            }
        }
    }
    EXPECT_GT(pairs, 20u);
    std::printf("[bench] measured-delay pairs=%zu worst_|measured-plan|=%.3e frames worst_residual_steps=%.4f worst_residual_frames=%.5f\n", pairs,
                worstDelayErr, worstResidualSteps, worstResidualFrames);
}

// TA1: constant inputs of +A and -A (A = 1.24, which puts the loop input exactly at the
//      clamp bound after the 0.5 headroom, and A = 1.5, 3.0 beyond it) are run through a
//      mono unit each, chunk by chunk with the loop input read through the test-only friend.
//      Asserted: the clip counters of the +A and -A runs are equal and non-zero; the loop
//      input of the +A run never exceeds +0.62 and that of the -A run never falls below -0.62,
//      and each reaches its bound exactly (+0.62 and -0.62); and kInputClamp is pinned to 0.62 (kHeadroomLinear to 0.5).
// TA2: a loud passage clips the same on the positive and the negative half-wave: a track is
//      not given a DC offset or an asymmetric distortion by the unit's clamp, and every
//      clipped step is counted so the diagnostics' clip count is complete.
// TA3: dsd_modulator.h "Input clamp" (+-0.62, every clamped step counted, nothing goes
//      uncounted). Mutation:
//      the negative clamp is not counted -> the counts differ; the negative clamp
//      engages only below -0.67 -> samples between -0.62 and -0.67 reach the loop and
//      the counts and the lower bound differ.
TEST(DsdModulatorClamp, NegativeClipIsCountedAndTheBoundIsSymmetric) {
    EXPECT_EQ(DsdModulator::kInputClamp, 0.62);
    EXPECT_EQ(DsdModulator::kHeadroomLinear, 0.5);
    for (double amp : {1.24, 1.5, 3.0}) {
        uint64_t clips[2] = {0, 0};
        double hi[2] = {0.0, 0.0};
        double lo[2] = {0.0, 0.0};
        for (int side = 0; side < 2; ++side) {
            const float level = static_cast<float>(side == 0 ? amp : -amp);
            DsdModulator m(44100, kDsd64, 1);
            const std::vector<double> u = RunTapped(m, 3000, [level](size_t, int) { return level; }, 0);
            ASSERT_FALSE(u.empty());
            clips[side] = m.clipCount();
            hi[side] = *std::max_element(u.begin(), u.end());
            lo[side] = *std::min_element(u.begin(), u.end());
        }
        EXPECT_GT(clips[0], 0u) << "A=" << amp;
        EXPECT_GT(clips[1], 0u) << "A=" << amp << ": the negative half must be counted too";
        EXPECT_EQ(clips[0], clips[1]) << "A=" << amp;
        EXPECT_LE(hi[0], 0.62) << "A=" << amp;
        EXPECT_GE(lo[1], -0.62) << "A=" << amp;
        EXPECT_EQ(hi[0], 0.62) << "A=" << amp << ": the positive run reaches the bound exactly";
        EXPECT_EQ(lo[1], -0.62) << "A=" << amp << ": the negative run reaches the bound exactly";
        std::printf("[bench] clamp-symmetry A=%.2f clips(+)=%llu clips(-)=%llu max(+)=%.17g min(-)=%.17g\n", amp,
                    static_cast<unsigned long long>(clips[0]), static_cast<unsigned long long>(clips[1]), hi[0], lo[1]);
    }
}

// ===========================================================================
// The clamp counts every step at every magnitude, non-finite
// input becomes zero and nothing else, the designed stream is pinned per rate, the oversampler's top octave is
// measured against its peers. Every test carries TA1 / TA2 / TA3 per Doctrine/test_attestation_charter.md.
// ===========================================================================

namespace {

/**
 * Independent replica of everything between the PCM and the clamp: the production oversampler fed the headroom-scaled
 * input chunk by chunk exactly as runChunk() does, returning the UNCLAMPED loop-rate samples.
 */
std::vector<double> ReplicaUnclampedLoopInput(uint32_t source, uint32_t target, size_t frames, const Gen& gen) {
    auto plan = DsdInterpolationPlan::Create(source, target);
    DsdOversampler os(plan);
    const size_t chunk = plan->chunkFrames();
    std::vector<double> in(chunk), out(plan->maxOutputSamples()), all;
    for (size_t done = 0; done < frames;) {
        const size_t n = std::min(chunk, frames - done);
        for (size_t i = 0; i < n; ++i) in[i] = static_cast<double>(gen(done + i, 0)) * DsdModulator::kHeadroomLinear;
        const size_t got = os.process(in.data(), n, out.data());
        all.insert(all.end(), out.begin(), out.begin() + static_cast<long>(got));
        done += n;
    }
    return all;
}

/** Compares the unit's tapped (clamped) loop input with the clamp applied to the replica; returns the replica's clamped-step count. */
uint64_t CompareClamp(const std::vector<double>& loop, const std::vector<double>& raw, const std::string& what) {
    EXPECT_EQ(loop.size(), raw.size()) << what;
    uint64_t expected = 0;
    size_t mismatches = 0;
    for (size_t k = 0; k < std::min(loop.size(), raw.size()); ++k) {
        const double c = std::min(std::max(raw[k], -DsdModulator::kInputClamp), DsdModulator::kInputClamp);
        if (c != raw[k]) ++expected;
        if (loop[k] != c) ++mismatches;
    }
    EXPECT_EQ(mismatches, 0u) << what << ": the clamp is the ONLY change between the oversampler and the loop";
    return expected;
}

}  // namespace

// TA1: for constant PCM of +A and -A, A in {1.3, 2.0, 10, 1e6, FLT_MAX} (every magnitude, far beyond the +-1.24 at which
//      the loop input first meets the clamp), at DSD64 and DSD512 from 44.1 kHz, a mono unit's loop input (read through
//      the test-only hook) equals, bit for bit, the clamp applied to an independent replica of the oversampler's output,
//      and clipCount() equals the replica's count of clamped steps EXACTLY; for A = 1.3 and A = 2.0 over 8820 frames
//      at least 97 % of all steps are counted (the settled stream is clamped on every step; the chain's 4.1 ms
//      group-delay ramp accounts for the rest). The loop's own overloads at the clamp boundary are the loop's business
//      and are counted separately (printed, not asserted here).
// TA2: a loud or corrupt-but-finite passage never loses a clipped step from the count whatever its size: the clip
//      count the diagnostics carries is complete, and no clamp before the unit hides an over from it.
// TA3: dsd_modulator.h "Input clamp" (every clamped step is counted, nothing goes uncounted);
//      the clip is counted in the diagnostics only. Mutation: an extra silent
//      clamp before the oversampler at +-1.24 PCM -> the count falls to a few percent and the loop input leaves
//      the replica's clamp.
TEST(DsdModulatorClamp, EveryClampedStepIsCountedAtEveryMagnitude) {
    for (uint32_t target : {kDsd64, kDsd512}) {
        for (float amp : {1.3f, 2.0f, 10.0f, 1.0e6f, std::numeric_limits<float>::max()}) {
            for (float sign : {1.0f, -1.0f}) {
                const float level = sign * amp;
                const Gen dc = [level](size_t, int) { return level; };
                const size_t frames = 8820;
                DsdModulator m(44100, target, 1);
                const std::vector<double> loop = RunTapped(m, frames, dc, 0);
                const std::vector<double> raw = ReplicaUnclampedLoopInput(44100, target, frames, dc);
                const std::string what = std::string(RateName(target)) + " level " + std::to_string(level);
                const uint64_t expected = CompareClamp(loop, raw, what);
                EXPECT_EQ(m.clipCount(), expected) << what;
                if (amp == 1.3f || amp == 2.0f) {
                    EXPECT_GE(static_cast<double>(m.clipCount()), 0.97 * static_cast<double>(loop.size())) << what;
                }
                if (sign > 0.0f) {
                    std::printf("[bench] clamp-count target=%s amp=%g steps=%zu clipped=%llu (%.2f %%) loop_overloads=%llu\n", RateName(target),
                                static_cast<double>(amp), loop.size(), static_cast<unsigned long long>(m.clipCount()),
                                100.0 * static_cast<double>(m.clipCount()) / static_cast<double>(loop.size()),
                                static_cast<unsigned long long>(m.overloadCount()));
                }
            }
        }
    }
}

// TA1: a LONE over (one PCM frame of +-2.0 among zeros) placed at every frame position 0..40 of a 200-frame run (it
//      crosses chunk seams and every remainder length of the clamp pass) is counted exactly as the replica counts it
//      (always at least one step), and the loop input equals the replica's clamped output bit for bit.
// TA2: a single inter-sample peak is never missed by the clamp, wherever it falls in a chunk: a click is counted,
//      not silently cut.
// TA3: dsd_modulator.h "Input clamp" (ONE branchless pass, no
//      peak pre-scan or conditional second pass; every clamped step is counted).
//      Mutation: the pass skips its tail elements or counts only positive overs -> a position's count differs.
TEST(DsdModulatorClamp, ALoneOverIsCountedWhateverItsPosition) {
    for (size_t p = 0; p <= 40; ++p) {
        for (float sign : {1.0f, -1.0f}) {
            const Gen spike = [p, sign](size_t i, int) { return i == p ? 2.0f * sign : 0.0f; };
            DsdModulator m(44100, kDsd64, 1);
            const std::vector<double> loop = RunTapped(m, 400, spike, 0);
            const std::vector<double> raw = ReplicaUnclampedLoopInput(44100, kDsd64, 400, spike);
            const uint64_t expected = CompareClamp(loop, raw, "spike at " + std::to_string(p));
            EXPECT_GT(expected, 0u) << "a +-2.0 PCM spike must exceed the clamp: p=" << p;
            EXPECT_EQ(m.clipCount(), expected) << "p=" << p << " sign=" << sign;
        }
    }
}

// TA1: a mono unit fed a 0.3 sine with NaN, +inf, -inf and a negative-quiet NaN at five frame positions delivers, byte
//      for byte, the same stream as a second unit fed the same sine with 0.0f at those five positions; the first
//      unit's nonFiniteCount() is exactly 5 and the second's 0; clip and overload counts are equal (zero) -- at
//      DSD64 and DSD512.
// TA2: a corrupt sample in a file is silence for that frame and never a click: the stream after a NaN is the stream
//      of a clean zero, not full scale, not a held value; and the replacement is counted, so the confession can say
//      so.
// TA3: dsd_modulator.h "Input clamp" (non-finite input samples are replaced by 0 and counted; never
//      silent). Mutation: a NaN is replaced by +1.0 -> the
//      two streams differ from that frame on.
TEST(DsdModulatorFaults, NonFiniteSamplesBecomeZeroAndNothingElse) {
    const size_t at[] = {37, 38, 500, 1203, 2999};
    const float bad[] = {std::nanf(""), std::numeric_limits<float>::infinity(), -std::numeric_limits<float>::infinity(), -std::nanf(""),
                         std::nanf("")};
    for (uint32_t target : {kDsd64, kDsd512}) {
        const Gen base = Sine(44100, 997.0, 0.3);
        const Gen withBad = [&](size_t i, int c) -> float {
            for (size_t j = 0; j < 5; ++j) {
                if (i == at[j]) return bad[j];
            }
            return base(i, c);
        };
        const Gen withZero = [&](size_t i, int c) -> float {
            for (size_t j = 0; j < 5; ++j) {
                if (i == at[j]) return 0.0f;
            }
            return base(i, c);
        };
        DsdModulator a(44100, target, 1);
        DsdModulator b(44100, target, 1);
        const Capture ra = Feed(a, 3000, withBad);
        const Capture rb = Feed(b, 3000, withZero);
        EXPECT_EQ(ra.bytes, rb.bytes) << RateName(target) << ": a non-finite sample must be exactly a zero sample";
        EXPECT_EQ(a.nonFiniteCount(), 5u) << RateName(target);
        EXPECT_EQ(b.nonFiniteCount(), 0u) << RateName(target);
        EXPECT_EQ(a.clipCount(), b.clipCount()) << RateName(target);
        EXPECT_EQ(a.overloadCount(), 0u) << RateName(target);
    }
}

namespace {

/** RFC 1321 MD5, test-local: the golden digests below are the design seat's md5 of the benched streams. */
class Md5 {
public:
    Md5() = default;
    void update(const uint8_t* p, size_t n) {
        total_ += n;
        while (n > 0) {
            const size_t take = std::min<size_t>(64 - fill_, n);
            std::memcpy(buf_ + fill_, p, take);
            fill_ += take;
            p += take;
            n -= take;
            if (fill_ == 64) {
                block(buf_);
                fill_ = 0;
            }
        }
    }
    std::string hex() {
        const uint64_t bits = total_ * 8;
        const uint8_t pad = 0x80;
        update(&pad, 1);
        const uint8_t zero = 0;
        while (fill_ != 56) update(&zero, 1);
        uint8_t len[8];
        for (int i = 0; i < 8; ++i) len[i] = static_cast<uint8_t>(bits >> (8 * i));
        update(len, 8);
        static const char* digits = "0123456789abcdef";
        std::string s;
        const uint32_t w[4] = {a_, b_, c_, d_};
        for (uint32_t v : w) {
            for (int i = 0; i < 4; ++i) {
                const uint8_t byte = static_cast<uint8_t>(v >> (8 * i));
                s.push_back(digits[byte >> 4]);
                s.push_back(digits[byte & 15]);
            }
        }
        return s;
    }

private:
    static uint32_t Rol(uint32_t x, int c) { return (x << c) | (x >> (32 - c)); }
    void block(const uint8_t* p) {
        static const uint32_t K[64] = {
            0xd76aa478, 0xe8c7b756, 0x242070db, 0xc1bdceee, 0xf57c0faf, 0x4787c62a, 0xa8304613, 0xfd469501,
            0x698098d8, 0x8b44f7af, 0xffff5bb1, 0x895cd7be, 0x6b901122, 0xfd987193, 0xa679438e, 0x49b40821,
            0xf61e2562, 0xc040b340, 0x265e5a51, 0xe9b6c7aa, 0xd62f105d, 0x02441453, 0xd8a1e681, 0xe7d3fbc8,
            0x21e1cde6, 0xc33707d6, 0xf4d50d87, 0x455a14ed, 0xa9e3e905, 0xfcefa3f8, 0x676f02d9, 0x8d2a4c8a,
            0xfffa3942, 0x8771f681, 0x6d9d6122, 0xfde5380c, 0xa4beea44, 0x4bdecfa9, 0xf6bb4b60, 0xbebfbc70,
            0x289b7ec6, 0xeaa127fa, 0xd4ef3085, 0x04881d05, 0xd9d4d039, 0xe6db99e5, 0x1fa27cf8, 0xc4ac5665,
            0xf4292244, 0x432aff97, 0xab9423a7, 0xfc93a039, 0x655b59c3, 0x8f0ccc92, 0xffeff47d, 0x85845dd1,
            0x6fa87e4f, 0xfe2ce6e0, 0xa3014314, 0x4e0811a1, 0xf7537e82, 0xbd3af235, 0x2ad7d2bb, 0xeb86d391};
        static const int R[64] = {7, 12, 17, 22, 7, 12, 17, 22, 7, 12, 17, 22, 7, 12, 17, 22, 5, 9,  14, 20, 5, 9,
                                  14, 20, 5, 9,  14, 20, 5, 9,  14, 20, 4, 11, 16, 23, 4, 11, 16, 23, 4, 11, 16, 23,
                                  4, 11, 16, 23, 6, 10, 15, 21, 6, 10, 15, 21, 6, 10, 15, 21, 6, 10, 15, 21};
        uint32_t m[16];
        for (int i = 0; i < 16; ++i) {
            m[i] = static_cast<uint32_t>(p[4 * i]) | (static_cast<uint32_t>(p[4 * i + 1]) << 8) | (static_cast<uint32_t>(p[4 * i + 2]) << 16) |
                   (static_cast<uint32_t>(p[4 * i + 3]) << 24);
        }
        uint32_t a = a_, b = b_, c = c_, d = d_;
        for (int i = 0; i < 64; ++i) {
            uint32_t f;
            int g;
            if (i < 16) {
                f = (b & c) | (~b & d);
                g = i;
            } else if (i < 32) {
                f = (d & b) | (~d & c);
                g = (5 * i + 1) % 16;
            } else if (i < 48) {
                f = b ^ c ^ d;
                g = (3 * i + 5) % 16;
            } else {
                f = c ^ (b | ~d);
                g = (7 * i) % 16;
            }
            const uint32_t tmp = d;
            d = c;
            c = b;
            b = b + Rol(a + f + K[i] + m[g], R[i]);
            a = tmp;
        }
        a_ += a;
        b_ += b;
        c_ += c;
        d_ += d;
    }
    uint32_t a_ = 0x67452301, b_ = 0xefcdab89, c_ = 0x98badcfe, d_ = 0x10325476;
    uint8_t buf_[64] = {};
    size_t fill_ = 0;
    uint64_t total_ = 0;
};

std::string Md5Hex(const std::string& s) {
    Md5 h;
    h.update(reinterpret_cast<const uint8_t*>(s.data()), s.size());
    return h.hex();
}

/** Frames of the designed input: 2.5 s at 44.1 kHz. */
constexpr uint32_t kDesignedSourceRate = 44100;
constexpr size_t kDesignedFrames = static_cast<size_t>(2.5 * kDesignedSourceRate);

/** Sample i of the designed input: float(10^(-6/20) * sin(2 pi 1000 i / 44100)), the ONE expression both the stream and its input pin read. */
float DesignedInputSample(size_t i) {
    static const double amp = std::pow(10.0, -6.0 / 20.0);
    return static_cast<float>(amp * std::sin(2.0 * kPi * 1000.0 * static_cast<double>(i) / kDesignedSourceRate));
}

/**
 * The designed stream of one rate: a MONO unit, 44.1 kHz source, 2.5 s of a 1 kHz -6 dBFS sine
 * float(10^(-6/20) * sin(2 pi 1000 i / 44100)), fed one plan chunk per call, then finish() to done; the bytes in
 * delivery order. The design seat benched exactly this stream (its mkstream tool) and recorded the md5.
 */
std::vector<uint8_t> DesignedStream(uint32_t target) {
    constexpr uint32_t kSrc = kDesignedSourceRate;
    const size_t frames = kDesignedFrames;
    DsdModulator m(kSrc, target, 1);
    const size_t chunk = m.plan().chunkFrames();
    std::vector<float> in(chunk);
    std::vector<uint8_t> out(m.plan().outputBound(chunk) / 8 + 64), all;
    for (size_t pos = 0; pos < frames; pos += chunk) {
        const size_t n = std::min(chunk, frames - pos);
        for (size_t i = 0; i < n; ++i) in[i] = DesignedInputSample(pos + i);
        size_t done = 0;
        while (done < n) {
            const auto r = m.process(in.data() + done, n - done, out.data(), out.size());
            done += r.framesConsumed;
            all.insert(all.end(), out.begin(), out.begin() + static_cast<long>(r.bytesPerChannel));
            if (r.framesConsumed == 0 && r.bytesPerChannel == 0) break;
        }
    }
    for (;;) {
        const auto r = m.finish(out.data(), out.size());
        all.insert(all.end(), out.begin(), out.begin() + static_cast<long>(r.bytesPerChannel));
        if (r.done) break;
    }
    EXPECT_EQ(m.overloadCount(), 0u);
    EXPECT_EQ(m.clipCount(), 0u);
    EXPECT_EQ(m.nonFiniteCount(), 0u);
    return all;
}

struct GoldenRow {
    uint32_t target;
    size_t bytes;
    const char* md5;
};
// The designed streams, built with no override hooks.
constexpr GoldenRow kGolden[] = {
    {kDsd64, 883465, "5a8612f4aad3ebaf8b2f7f3de475510c"},
    {kDsd128, 1766929, "e909d871fd07f9cc1bd47414697dec77"},
    {kDsd256, 3533888, "c32f751210a18f94b6bb5dda0762366f"},
    {kDsd512, 7067774, "796826eaac192d638ae1b109a54740fc"},
    // The DSD1024 row (mono, 44.1 kHz source, the same 2.5 s sine).
    {kDsd1024, 14135548, "288fd2ccb27e2680a8d483cd2ef37b0c"},
};

}  // namespace

// TA1: the md5 routine this file carries returns the RFC 1321 answers for "", "abc" and the quick-brown-fox sentence
//      (and across a 64-byte block boundary), so the golden digests below are digests of the stream and not of a
//      mistyped table.
// TA2: none directly (test infrastructure); it protects the meaning of the golden-digest tests.
// TA3: Doctrine/test_attestation_charter.md, section "TA2": "If TA2 is wrong (i.e., the test passes but
//      the protected behavior doesn't actually require the test's mechanical assertion), the test gives false
//      confidence." A golden digest compared through a mistyped md5 routine would give exactly that, so the routine is
//      itself pinned to published answers.
TEST(DsdModulatorGolden, Md5MatchesTheRfcAnswers) {
    EXPECT_EQ(Md5Hex(""), "d41d8cd98f00b204e9800998ecf8427e");
    EXPECT_EQ(Md5Hex("abc"), "900150983cd24fb0d6963f7d28e17f72");
    EXPECT_EQ(Md5Hex("The quick brown fox jumps over the lazy dog"), "9e107d9d372bb6826bd81d3542a419d6");
    EXPECT_EQ(Md5Hex("12345678901234567890123456789012345678901234567890123456789012345678901234567890"),
              "57edf4a22be3c955ac49da2e2107b67a");
}

class DsdModulatorGolden : public ::testing::TestWithParam<GoldenRow> {};

// TA1: the stream of a mono unit, 44.1 kHz source, 2.5 s of a 1 kHz -6 dBFS sine (+ finish), is byte-for-byte the
//      designed stream: length and md5 equal the stored golden, at each of DSD64 (order 8),
//      DSD128 (order 7), DSD256 and DSD512 (order 6) and DSD1024 (order 6); zero overloads, clips and non-finite events.
// TA2: the bits a listener's DAC receives from the designed loops are the bits the design was proven on. The DSD64
//      and DSD128 loops tolerate about 1-2 ulp of coefficient error (a 1e-12 relative perturbation breaks their
//      in-band floor): any table digit, kernel re-association or filter change that moves the stream trips this
//      before it reaches a listener. A fused multiply-add trips it only where fusion EXISTS: the CMake host targets
//      compile with -mfma -mavx2 on x86_64 (VOX_DSD_MODULATOR_HOST_ISA_OPTIONS), so a lost -ffp-contract=off moves
//      the digests under g++ (gnu++20 contracts by default) and under an explicit -ffp-contract=fast; clang's
//      default contraction is held off in source by the FP_CONTRACT pragma, so there only losing BOTH moves them.
//      These digests are the MONO (scalar-kernel) stream; DsdModulatorLanes pins the lane-packed stereo kernel to it.
// TA3: numeric-sensitivity guard (the literals reach the
//      loop EXACTLY; the arithmetic is never re-associated or fused): this is the digest guard beside the
//      target-scoped -ffp-contract=off flags and the byte-for-byte table regeneration check. HOST-ONLY: the 44.1 kHz
//      family uses no libm in the unit (stored FIR, basic operations only), the input is rounded to float32; an
//      arm64 build is compared against these digests on device, never asserted here. Mutations: a table digit,
//      `case 8:` removed, stage 0 replaced by the old halfband, a later halfband re-sized to the
//      content edge -> the digest differs.
TEST_P(DsdModulatorGolden, StreamDigestIsTheDesignedStream) {
    const GoldenRow row = GetParam();
    const std::vector<uint8_t> bytes = DesignedStream(row.target);
    Md5 h;
    h.update(bytes.data(), bytes.size());
    const std::string digest = h.hex();
    std::printf("[bench] golden target=%s bytes=%zu md5=%s\n", RateName(row.target), bytes.size(), digest.c_str());
    EXPECT_EQ(bytes.size(), row.bytes) << RateName(row.target);
    EXPECT_EQ(digest, row.md5) << RateName(row.target);
}

INSTANTIATE_TEST_SUITE_P(PerRate, DsdModulatorGolden, ::testing::ValuesIn(kGolden),
                         [](const ::testing::TestParamInfo<GoldenRow>& info) { return std::string(RateName(info.param.target)); });

namespace {
/** md5 of the designed input's float32 little-endian bytes (110 250 samples = 441 000 bytes); the same digest the on-device instance-JNI golden asserts BEFORE its output digest. */
constexpr const char* kDesignedInputMd5 = "3a8c3f2ac179f90f128c054802ed2fd9";
}  // namespace

// TA1: the designed input the golden streams are fed (2.5 s at 44.1 kHz of float(10^(-6/20) * sin(2 pi 1000 i / 44100)),
//      the ONE DesignedInputSample expression DesignedStream reads) is 110 250 float32 samples whose little-endian bytes
//      have the pinned md5; the digest is computed over the exact samples, in order, as bytes (memcpy; the host is
//      little-endian, asserted).
// TA2: none directly (test infrastructure); it protects the meaning of the golden-digest tests on a phone: the on-device
//      instance-JNI golden (DsdModulatorInstanceGoldenTest, androidTest) generates the same input with StrictMath (specified
//      as fdlibm; a difference on arm64 would fail safe, as an input-digest mismatch) and asserts THIS digest before it
//      compares the output digest, so a phone's modulator is never blamed for a libm that rounded one input sample
//      differently.
// TA3: Doctrine/test_attestation_charter.md, section "TA2": "If TA2 is wrong (i.e., the test passes but the protected behavior doesn't
//      actually require the test's mechanical assertion), the test gives false confidence." (an output digest compared
//      over an unproven input would give that); the DsdModulatorGolden TA3 above
//      (the 44.1 kHz-family unit uses no libm; the INPUT is the only libm-touched quantity, so it is pinned on its own).
//      Mutation: one input sample moved by one ulp -> the digest differs.
TEST(DsdModulatorGolden, DesignedInputDigestIsPinned) {
    const uint16_t probe = 1;
    uint8_t firstByte = 0;
    std::memcpy(&firstByte, &probe, 1);
    ASSERT_EQ(firstByte, 1) << "the digest is over little-endian float32 bytes; this host is big-endian";
    static_assert(sizeof(float) == 4, "float32 expected");
    std::vector<uint8_t> bytes(kDesignedFrames * sizeof(float));
    for (size_t i = 0; i < kDesignedFrames; ++i) {
        const float v = DesignedInputSample(i);
        std::memcpy(bytes.data() + i * sizeof(float), &v, sizeof(float));
    }
    EXPECT_EQ(bytes.size(), 441000u);
    Md5 h;
    h.update(bytes.data(), bytes.size());
    const std::string digest = h.hex();
    std::printf("[bench] designed-input samples=%zu md5=%s\n", kDesignedFrames, digest.c_str());
    EXPECT_EQ(digest, kDesignedInputMd5);
}

namespace {

struct ToneRow {
    double hz;
    double soxrGainDb;     // libsoxr VHQ, the design seat's method (identical input, one chain)
    double soxrMirrorDbc;
};

/** |X| of y (rate `rate`) at f Hz over y exactly (rectangular window: all lines are periodic in y), amplitude-normalised (a unit sine gives 1). */
double LineAmplitude(const std::vector<double>& y, double rate, double f) {
    double re = 0.0, im = 0.0;
    const double w = 2.0 * kPi * f / rate;
    for (size_t n = 0; n < y.size(); ++n) {
        const double a = w * static_cast<double>(n);
        re += y[n] * std::cos(a);
        im += y[n] * std::sin(a);
    }
    return 2.0 * std::sqrt(re * re + im * im) / static_cast<double>(y.size());
}

/** Gain (dB) and first-image level (dBc) of a tone of f Hz (a multiple of 100 Hz) through the oversampler alone, source -> DSD64. */
std::pair<double, double> ToneGainAndMirror(uint32_t source, double f) {
    auto plan = DsdInterpolationPlan::Create(source, kDsd64);
    DsdOversampler os(plan);
    const double rate = static_cast<double>(kDsd64);
    // 64 whole periods of 100 Hz at the output rate: every tone and its image (S - f) are exact multiples of 100 Hz,
    // so the rectangular window below is coherent for both lines and for every other line the chain can produce.
    const size_t analysis = static_cast<size_t>(rate / 100.0) * 64;   // 1,806,336 output samples
    const size_t skipOut = size_t{1} << 19;                            // the chain's start-up transient is long gone
    std::vector<double> in(plan->chunkFrames()), chunkOut(plan->maxOutputSamples()), all;
    all.reserve(skipOut + analysis + chunkOut.size());
    for (size_t done = 0; all.size() < skipOut + analysis;) {
        for (size_t i = 0; i < in.size(); ++i) in[i] = std::sin(2.0 * kPi * f * static_cast<double>(done + i) / source);
        const size_t got = os.process(in.data(), in.size(), chunkOut.data());
        all.insert(all.end(), chunkOut.begin(), chunkOut.begin() + static_cast<long>(got));
        done += in.size();
    }
    const std::vector<double> y(all.begin() + static_cast<long>(skipOut), all.begin() + static_cast<long>(skipOut + analysis));
    const double tone = LineAmplitude(y, rate, f);
    const double image = LineAmplitude(y, rate, static_cast<double>(source) - f);
    return {20.0 * std::log10(tone), 20.0 * std::log10(image / tone)};
}

}  // namespace

// TA1: through the oversampler alone (44.1 kHz and 48 kHz sources to DSD64), a tone's gain and the level of its
//      first mirror image (at S - f, in dBc of the tone), read by exact rectangular DTFT over whole periods, are AT OR
//      BEYOND libsoxr VHQ's figures for the same input at every tone: gain >= soxr's (carriage; 0.005 dB tolerance for
//      the rounding of soxr's printed figure) and mirror <= soxr's -- 44.1 kHz at 20.5/21/21.5/22 kHz, 48 kHz at
//      21/22.5/23/23.5 kHz.
// TA2: the top octave of the programme (content between 0.4535 S and S/2) is carried at least as far as the best open
//      resampler carries it, and what the chain cannot carry does not fold back into the band as a mirror image the
//      listener would hear as inharmonic tones: transparency is a MEASURED residue, never claimed.
// TA3: peer parity is the floor, superiority the target; every audio-transformation unit is
//      benchmarked against runnable peers on identical input; the libsoxr VHQ
//      constants are measured rows, restated here as the acceptance floor.
//      Mutation: stage 0 replaced by the old halfband -> the 21.5 kHz mirror (-14.4 dBc) and carriage fail.
TEST(DsdOversamplerFilters, TopOctaveCarriageAndMirrorsAreAtOrBeyondLibsoxrVhq) {
    const ToneRow row44[] = {{20500.0, -0.031, -197.2}, {21000.0, -4.055, -184.3}, {21500.0, -32.09, -161.2}, {22000.0, -137.44, -44.4}};
    const ToneRow row48[] = {{21000.0, 0.0, -204.5}, {22500.0, -0.28, -193.4}, {23000.0, -8.10, -195.6}, {23500.0, -43.15, -148.3}};
    for (const ToneRow& r : row44) {
        const auto [gain, mirror] = ToneGainAndMirror(44100, r.hz);
        std::printf("[bench] top-octave src=44100 tone=%.0fHz gain_dB=%.3f (soxr %.3f) mirror_dBc=%.1f (soxr %.1f)\n", r.hz, gain, r.soxrGainDb, mirror,
                    r.soxrMirrorDbc);
        EXPECT_GE(gain, r.soxrGainDb - 0.005) << r.hz;
        EXPECT_LE(mirror, r.soxrMirrorDbc) << r.hz;
    }
    for (const ToneRow& r : row48) {
        const auto [gain, mirror] = ToneGainAndMirror(48000, r.hz);
        std::printf("[bench] top-octave src=48000 tone=%.0fHz gain_dB=%.3f (soxr %.3f) mirror_dBc=%.1f (soxr %.1f)\n", r.hz, gain, r.soxrGainDb, mirror,
                    r.soxrMirrorDbc);
        EXPECT_GE(gain, r.soxrGainDb - 0.005) << r.hz;
        EXPECT_LE(mirror, r.soxrMirrorDbc) << r.hz;
    }
}
