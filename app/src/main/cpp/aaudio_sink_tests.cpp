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

/**
 * aaudio_sink_tests.cpp — host-GTest harness for device-independent AAudio sink logic.
 *
 * HOST-ONLY: compiles with -DVOX_AAUDIO_HOST_TEST which stubs out the AAudio
 * C API and android/log.h.  Tests exercise only the device-independent logic:
 *   - Ring sizing table
 *   - estimatedRingLatencyMs format-independence
 *   - SPSC ring: wraparound, byte-stride, back-pressure signal, flush
 *   - Zero-fill: short-ring callback path, zeroFillCount increment
 *   - Watchdog FSM: startup-deadline, absolute check, mid-session delta,
 *     intentional-pause non-fire, error-return exit
 *
 * Build (see CMakeLists.txt AAUDIO_SINK_TESTS option):
 *   cmake -S app/src/main/cpp -B build_host \
 *         -DAAUDIO_SINK_TESTS=ON -DCMAKE_BUILD_TYPE=Debug \
 *         -DCMAKE_CXX_STANDARD=20
 *   cmake --build build_host --target aaudio_sink_tests
 *   ./build_host/aaudio_sink_tests
 */

#include "aaudio_sink.h"

#include <gtest/gtest.h>
#include <cstring>
#include <cstdint>

using namespace voxmachina::heretical::aaudio;

// ============================================================
// Ring sizing table tests
// ============================================================

// NOTE: computeRingCapacityFrames takes 3 args:
//   (framesPerBurst, realizedSampleRateHz, floorMs)
// Burst-derived cases pass floorMs=0 (timeFloor=0) so burst-derived always wins.

TEST(RingSizing, Burst96TightFloor) {
    // burst < 128 → max(96×8, 512) = max(768, 512) = 768; floorMs=0 → floor inactive
    EXPECT_EQ(computeRingCapacityFrames(96, 48000, 0), 768);
}

TEST(RingSizing, Burst127TightFloorBelowThreshold) {
    // burst 127 → max(127×8, 512) = max(1016, 512) = 1016; floorMs=0 → floor inactive
    EXPECT_EQ(computeRingCapacityFrames(127, 48000, 0), 1016);
}

TEST(RingSizing, Burst128Threshold) {
    // burst == 128 → 128×4 = 512.
    // Step-down at threshold (1016→512) is documented, not a bug.  floorMs=0 → floor inactive.
    EXPECT_EQ(computeRingCapacityFrames(128, 48000, 0), 512);
}

TEST(RingSizing, Burst256Typical) {
    // 256×4 = 1024; floorMs=0 → floor inactive
    EXPECT_EQ(computeRingCapacityFrames(256, 48000, 0), 1024);
}

TEST(RingSizing, Burst480TypicalPixel) {
    // 480×4 = 1920; floorMs=0 → floor inactive
    EXPECT_EQ(computeRingCapacityFrames(480, 48000, 0), 1920);
}

TEST(RingSizing, Burst768NowUncapped) {
    // 768×4 = 3072 (no cap).
    // ring ≥ framesPerBurst: 3072 ≥ 768 ✓; floorMs=0 → floor inactive
    EXPECT_EQ(computeRingCapacityFrames(768, 48000, 0), 3072);
}

TEST(RingSizing, Burst1024NowUncapped) {
    // 1024×4 = 4096 (no cap).
    // ring ≥ framesPerBurst: 4096 ≥ 1024 ✓; floorMs=0 → floor inactive
    EXPECT_EQ(computeRingCapacityFrames(1024, 48000, 0), 4096);
}

// ============================================================
// Ring-starvation cases.
//
// Field defect: 352.8 kHz with a 20 ms legacy burst → framesPerBurst = 7056.
// A 2048 cap would give min(7056×4=28224, 2048) = 2048 → ring < framesPerBurst → 100% zero-fill.
// Uncapped: 7056×4 = 28224 → ring ≥ framesPerBurst ✓ — happy path structurally reachable.
//
// Invariant under test: computeRingCapacityFrames(burst) ≥ burst for all inputs in the
// supported cohort.  This is the primary correctness property of the sizing formula.
// ============================================================

TEST(RingSizingGateH, Burst882RingGeqBurst) {
    // 44.1k @ 20ms = 882 frames/burst; 882×4 = 3528 ≥ 882 ✓; floorMs=0 → burst-derived wins
    int32_t burst = 882;
    int32_t ring  = computeRingCapacityFrames(burst, 44100, 0);
    EXPECT_EQ(ring, 3528);
    EXPECT_GE(ring, burst);
}

TEST(RingSizingGateH, Burst3528RingGeqBurst) {
    // 176.4k @ 20ms = 3528 frames/burst; 3528×4 = 14112 ≥ 3528 ✓; floorMs=0 → burst-derived wins
    int32_t burst = 3528;
    int32_t ring  = computeRingCapacityFrames(burst, 176400, 0);
    EXPECT_EQ(ring, 14112);
    EXPECT_GE(ring, burst);
}

TEST(RingSizingGateH, Burst7056RingGeqBurst_FieldDefect) {
    // 352.8k @ 20ms = 7056 frames/burst — the EXACT field defect burst.
    // A 2048 cap would give min(28224, 2048) = 2048 < 7056 → ring starvation → 100% zero-fill.
    // Uncapped: 7056×4 = 28224 ≥ 7056 ✓ — happy path reachable.  floorMs=0 → burst-derived wins.
    int32_t burst = 7056;
    int32_t ring  = computeRingCapacityFrames(burst, 352800, 0);
    EXPECT_EQ(ring, 28224);
    EXPECT_GE(ring, burst);
}

TEST(RingSizingGateH, Burst15360RingGeqBurst) {
    // 768k @ 20ms = 15360 frames/burst; 15360×4 = 61440 ≥ 15360 ✓; floorMs=0 → burst-derived wins
    int32_t burst = 15360;
    int32_t ring  = computeRingCapacityFrames(burst, 768000, 0);
    EXPECT_EQ(ring, 61440);
    EXPECT_GE(ring, burst);
}

TEST(RingSizingGateH, Burst20000CeilingClamp) {
    // Pathological HAL: framesPerBurst_ = 20000 → clamped to 16384 before computeRingCapacityFrames.
    // This test exercises the inline formula directly (the clamp lives in open(), not in
    // computeRingCapacityFrames itself) — document that 20000 UNCLAMPED yields 80000, which
    // would be ~10 MB @ PCM_FLOAT stereo.  The ceiling in open() must cap it before calling
    // compute.  Source-structural witness that the formula is unbounded beyond 16384 (so the
    // ceiling in open() is load-bearing).  floorMs=0 → burst-derived wins in both calls.
    int32_t unclamped = computeRingCapacityFrames(20000, 48000, 0);
    EXPECT_EQ(unclamped, 80000);    // formula is unbounded; open() must apply the ceiling first
    // After the clamp (framesPerBurst_ → 16384), the ring is 65536 ≥ 16384:
    int32_t clamped = computeRingCapacityFrames(16384, 48000, 0);
    EXPECT_EQ(clamped, 65536);
    EXPECT_GE(clamped, 16384);      // ring ≥ framesPerBurst_ after ceiling clamp ✓
}

TEST(RingSizing, Burst64TightFloor512) {
    // 64×8 = 512 → exactly hits floor; floorMs=0 → burst-derived wins
    EXPECT_EQ(computeRingCapacityFrames(64, 48000, 0), 512);
}

TEST(RingSizing, Burst48TightFloor512) {
    // 48×8 = 384 < 512 → floor applies → 512; floorMs=0 → burst-derived wins
    EXPECT_EQ(computeRingCapacityFrames(48, 48000, 0), 512);
}

TEST(RingSizing, Burst1DefensiveFloor) {
    // Degenerate HAL: framesPerBurst=1 → 1×8=8 < 512 → 512; floorMs=0 → burst-derived wins
    EXPECT_EQ(computeRingCapacityFrames(1, 48000, 0), 512);
}

TEST(RingSizing, Burst0DefensiveFloor) {
    // framesPerBurst=0: defensive floor; floorMs=0 → burst-derived wins
    EXPECT_EQ(computeRingCapacityFrames(0, 48000, 0), 512);
}

// ============================================================
// Time-floor cases (realizedSampleRateHz × floorMs / 1000).
//
// All cases use a small burst (96 frames, tight branch → burstDerived = 768) so the
// time-floor at 150 ms dominates for any rate ≥ 48000 Hz.  This proves max() picks the
// floor.  Final case uses a huge burst to prove burst-derived can still dominate the floor.
// ============================================================

TEST(RingSizingFedRing, TimeFloor44100Hz_150ms) {
    // 44100 × 150 / 1000 = 6615 frames.  burstDerived(96) = 768 < 6615 → floor wins.
    EXPECT_EQ(computeRingCapacityFrames(96, 44100, 150), 6615);
}

TEST(RingSizingFedRing, TimeFloor48000Hz_150ms) {
    // 48000 × 150 / 1000 = 7200 frames.  burstDerived(96) = 768 < 7200 → floor wins.
    EXPECT_EQ(computeRingCapacityFrames(96, 48000, 150), 7200);
}

TEST(RingSizingFedRing, TimeFloor96000Hz_150ms) {
    // 96000 × 150 / 1000 = 14400 frames.  burstDerived(96) = 768 < 14400 → floor wins.
    EXPECT_EQ(computeRingCapacityFrames(96, 96000, 150), 14400);
}

TEST(RingSizingFedRing, TimeFloor176400Hz_150ms) {
    // 176400 × 150 / 1000 = 26460 frames.  burstDerived(96) = 768 < 26460 → floor wins.
    EXPECT_EQ(computeRingCapacityFrames(96, 176400, 150), 26460);
}

TEST(RingSizingFedRing, TimeFloor352800Hz_150ms) {
    // 352800 × 150 / 1000 = 52920 frames.  burstDerived(96) = 768 < 52920 → floor wins.
    EXPECT_EQ(computeRingCapacityFrames(96, 352800, 150), 52920);
}

TEST(RingSizingFedRing, BurstDominatesFloor) {
    // Large burst (7056, 352.8k@20ms): burstDerived = 28224; timeFloor(352800, 50ms) = 17640.
    // 28224 > 17640 → burst-derived wins.
    EXPECT_EQ(computeRingCapacityFrames(7056, 352800, 50), 28224);
}

TEST(RingSizingFedRing, ZeroRateInactivatesFloor) {
    // realizedSampleRateHz=0: timeFloor = 0; burst-derived always wins.
    EXPECT_EQ(computeRingCapacityFrames(96, 0, 150), 768);
}

TEST(RingSizingFedRing, ZeroFloorMsInactivatesFloor) {
    // floorMs=0: timeFloor = 0; burst-derived always wins.
    EXPECT_EQ(computeRingCapacityFrames(96, 48000, 0), 768);
}

// ============================================================
// estimatedRingLatencyMs — format-independence (ring unit)
// ============================================================

TEST(RingLatency, FormatIndependence) {
    // Same ringCapacityFrames at 48000 Hz → same latency regardless of format.
    // bytesPerFrame is NOT a parameter to estimatedRingLatencyMs.
    int32_t frames = 1024;
    int32_t sr     = 48000;
    int64_t ms     = estimatedRingLatencyMs(frames, sr);  // = 1024000/48000 = 21 ms

    // Verify the same formula holds for all byte widths conceptually:
    // the function ignores bytes-per-frame by design.
    EXPECT_EQ(ms, 21LL);  // floor division: 1024×1000/48000 = 21
}

TEST(RingLatency, Burst96TightFloor768Frames) {
    // burst=96 → ring=768 frames at 48k → 768000/48000 = 16 ms
    int64_t ms = estimatedRingLatencyMs(768, 48000);
    EXPECT_EQ(ms, 16LL);
}

TEST(RingLatency, Burst480Ring1920Frames) {
    // burst=480 → ring=1920 → 1920000/48000 = 40 ms
    EXPECT_EQ(estimatedRingLatencyMs(1920, 48000), 40LL);
}

TEST(RingLatency, ZeroSampleRateGuard) {
    // sampleRate=0 → return 0 (no divide-by-zero)
    EXPECT_EQ(estimatedRingLatencyMs(1024, 0), 0LL);
}

// ============================================================
// SPSC ring: wraparound, byte-stride, back-pressure, flush
//
// Tests exercise the SHIPPED consumeFramesWithZeroFill() free function
// (extracted from dataCallback) directly.  The harness builds
// ring state independently of AAudioSink (avoids open() which is device-bound)
// and calls the production function — no manually maintained transcription.
// ============================================================

// Ring-level test harness: builds ring state directly without AAudioSink.
// head/tail are int64 matching the promoted ring counters.
struct SpscRingTestHarness {
    static constexpr int32_t kCapacity      = 16;  // frames
    static constexpr int32_t kBytesPerFrame = 8;   // stereo float
    static constexpr int32_t kBurst         = 4;   // frames per callback

    std::unique_ptr<uint8_t[]> buf;
    std::atomic<int64_t> head{0};  // int64 — matches promoted ring counters
    std::atomic<int64_t> tail{0};  // int64 — matches promoted ring counters
    std::atomic<int64_t> zeroFillCount{0};
    // Deliberate-drain silence counter and flag.
    std::atomic<int64_t> drainZeroFillCount{0};
    std::atomic<bool>    draining{false};

    SpscRingTestHarness() : buf(std::make_unique<uint8_t[]>(kCapacity * kBytesPerFrame)) {
        std::memset(buf.get(), 0, kCapacity * kBytesPerFrame);
    }

    // Write frameCount frames of value `val` into the ring.
    void producerWrite(int32_t frameCount, uint8_t val) {
        for (int32_t f = 0; f < frameCount; ++f) {
            int64_t t    = tail.load(std::memory_order_relaxed);
            int32_t slot = static_cast<int32_t>(t % kCapacity);
            std::memset(buf.get() + slot * kBytesPerFrame, val, kBytesPerFrame);
            tail.fetch_add(1, std::memory_order_release);
        }
    }

    // Consume one burst via the SHIPPED consumeFramesWithZeroFill function.
    // Returns the output buffer.  Uses the current draining flag state.
    std::vector<uint8_t> consumeBurst() {
        std::vector<uint8_t> out(static_cast<size_t>(kBurst * kBytesPerFrame), 0);
        consumeFramesWithZeroFill(
            buf.get(), head, tail,
            kCapacity, kBurst, kBytesPerFrame,
            out.data(), zeroFillCount, drainZeroFillCount, draining);
        return out;
    }

    int32_t available() const {
        int64_t t = tail.load(std::memory_order_acquire);
        int64_t h = head.load(std::memory_order_relaxed);
        int64_t a = t - h;
        if (a > kCapacity) a = kCapacity;
        if (a < 0) a = 0;
        return static_cast<int32_t>(a);
    }

    void flush() {
        head.store(0, std::memory_order_relaxed);
        tail.store(0, std::memory_order_relaxed);
        std::memset(buf.get(), 0, kCapacity * kBytesPerFrame);
    }
};

TEST(SpscRing, HappyPathExactBurst) {
    SpscRingTestHarness h;
    // Write exactly one burst worth (4 frames) of value 0xAB.
    h.producerWrite(h.kBurst, 0xAB);
    auto out = h.consumeBurst();
    ASSERT_EQ(static_cast<int32_t>(out.size()), h.kBurst * h.kBytesPerFrame);
    for (uint8_t b : out) {
        EXPECT_EQ(b, 0xAB);
    }
    EXPECT_EQ(h.zeroFillCount.load(), 0LL);
}

TEST(SpscRing, WraparoundCorrectness) {
    SpscRingTestHarness h;
    // Fill the ring completely (16 frames).
    h.producerWrite(h.kCapacity, 0x11);
    EXPECT_EQ(h.available(), h.kCapacity);

    // Drain half (4 bursts of 4 frames).
    for (int i = 0; i < h.kCapacity / h.kBurst; ++i) {
        auto out = h.consumeBurst();
        for (uint8_t b : out) EXPECT_EQ(b, 0x11);
    }
    EXPECT_EQ(h.available(), 0);

    // Fill again (exercises physical wraparound since head is not 0).
    h.producerWrite(h.kCapacity, 0x22);
    EXPECT_EQ(h.available(), h.kCapacity);
    for (int i = 0; i < h.kCapacity / h.kBurst; ++i) {
        auto out = h.consumeBurst();
        for (uint8_t b : out) EXPECT_EQ(b, 0x22);
    }
    EXPECT_EQ(h.zeroFillCount.load(), 0LL);
}

TEST(SpscRing, ZeroFillOnShortRing) {
    SpscRingTestHarness h;
    // Write only 2 frames (< burst of 4).
    h.producerWrite(2, 0xFF);
    EXPECT_EQ(h.available(), 2);

    auto out = h.consumeBurst();
    ASSERT_EQ(static_cast<int32_t>(out.size()), h.kBurst * h.kBytesPerFrame);

    // First 2 frames should be 0xFF.
    for (int f = 0; f < 2; ++f) {
        for (int b = 0; b < h.kBytesPerFrame; ++b) {
            EXPECT_EQ(out[static_cast<size_t>(f * h.kBytesPerFrame + b)], 0xFF)
                << "frame=" << f << " byte=" << b;
        }
    }
    // Last 2 frames (shortfall) should be zero-filled.
    for (int f = 2; f < h.kBurst; ++f) {
        for (int b = 0; b < h.kBytesPerFrame; ++b) {
            EXPECT_EQ(out[static_cast<size_t>(f * h.kBytesPerFrame + b)], 0)
                << "frame=" << f << " byte=" << b;
        }
    }
    // zeroFillCount incremented exactly once.
    EXPECT_EQ(h.zeroFillCount.load(), 1LL);
}

TEST(SpscRing, ZeroFillCountIncrements) {
    SpscRingTestHarness h;
    // Three consecutive short-ring callbacks.
    for (int i = 0; i < 3; ++i) {
        h.producerWrite(1, 0xCC);  // 1 frame, burst is 4
        h.consumeBurst();
    }
    EXPECT_EQ(h.zeroFillCount.load(), 3LL);
}

TEST(SpscRing, FlushResetsIndices) {
    SpscRingTestHarness h;
    h.producerWrite(8, 0xDD);
    h.consumeBurst();  // partial drain
    EXPECT_NE(h.head.load(), 0);
    EXPECT_NE(h.tail.load(), 0);

    h.flush();

    EXPECT_EQ(h.head.load(), 0);
    EXPECT_EQ(h.tail.load(), 0);
    EXPECT_EQ(h.available(), 0);
}

TEST(SpscRing, ByteStrideAdvance) {
    // Verify byte-stride: each frame occupies exactly bytesPerFrame bytes in the ring.
    SpscRingTestHarness h;
    // Write frame 0 with 0x01, frame 1 with 0x02 — check byte boundaries.
    h.producerWrite(1, 0x01);
    h.producerWrite(1, 0x02);

    auto out = h.consumeBurst();  // burst=4; 2 real frames + 2 zero-filled

    // Frame 0: all bytes == 0x01
    for (int b = 0; b < h.kBytesPerFrame; ++b) {
        EXPECT_EQ(out[static_cast<size_t>(b)], 0x01) << "byte " << b << " of frame 0";
    }
    // Frame 1: all bytes == 0x02
    for (int b = 0; b < h.kBytesPerFrame; ++b) {
        EXPECT_EQ(out[static_cast<size_t>(h.kBytesPerFrame + b)], 0x02)
            << "byte " << b << " of frame 1";
    }
    // Frames 2 and 3: zero-filled
    for (int f = 2; f < h.kBurst; ++f) {
        for (int b = 0; b < h.kBytesPerFrame; ++b) {
            EXPECT_EQ(out[static_cast<size_t>(f * h.kBytesPerFrame + b)], 0)
                << "byte " << b << " of frame " << f;
        }
    }
}

// ============================================================
// Watchdog FSM tests
// ============================================================

// Helper: build a WatchdogSnapshot with given parameters.
static WatchdogSnapshot makeSnap(
        int64_t offeredToRing,
        int64_t framesRead,
        int64_t startedMs,
        int64_t nowMs_,
        int64_t prevOffered = 0,
        int64_t prevFramesRead = 0,
        int32_t burst = 256,
        int32_t consecutiveStallPolls = 0) {
    return WatchdogSnapshot{
        .framesOfferedToRing = offeredToRing,
        .framesRead          = framesRead,
        .startedTimestampMs  = startedMs,
        .nowMs               = nowMs_,
        .prevOffered         = prevOffered,
        .prevFramesRead      = prevFramesRead,
        .framesPerBurst      = burst,
        .consecutiveStallPolls = consecutiveStallPolls,
    };
}

// Startup phase: no trip when both counters are 0 and within burst×8 threshold.
TEST(WatchdogFSM, StartupPhaseNoFalseTrip_Quiescent) {
    // t = 100 ms (< 500 ms); offered = 0 (≤ burst×8=2048); framesRead = 0.
    auto snap = makeSnap(0, 0, 0, 100, 0, 0, 256);
    EXPECT_FALSE(shouldWatchdogTrip(WatchdogPhase::Startup, snap));
}

TEST(WatchdogFSM, StartupPhaseNoFalseTrip_OfferedBelowThreshold) {
    // t = 200 ms; offered = burst×8 - 1 = 2047; framesRead = 0.
    // Should NOT trip (offered is at the threshold, not exceeding it).
    auto snap = makeSnap(256*8 - 1, 0, 0, 200, 0, 0, 256);
    EXPECT_FALSE(shouldWatchdogTrip(WatchdogPhase::Startup, snap));
}

TEST(WatchdogFSM, StartupPhaseTrips_OfferedExceedsThresholdWhileCallbackSilent) {
    // t = 100 ms; offered > burst×8; framesRead = 0 → trip.
    auto snap = makeSnap(256*8 + 1, 0, 0, 100, 0, 0, 256);
    EXPECT_TRUE(shouldWatchdogTrip(WatchdogPhase::Startup, snap));
}

TEST(WatchdogFSM, StartupPhaseNoTripWhenCallbackHasFired) {
    // t = 100 ms; offered > burst×8 BUT framesRead > 0 → no trip.
    auto snap = makeSnap(256*8 + 1, 100, 0, 100, 0, 0, 256);
    EXPECT_FALSE(shouldWatchdogTrip(WatchdogPhase::Startup, snap));
}

// Absolute phase (t >= 500 ms): trip if framesRead == 0 at ANY poll.
TEST(WatchdogFSM, AbsolutePhaseTrips_FramesReadZero) {
    // t = 600 ms; framesRead = 0 → trip.
    auto snap = makeSnap(0, 0, 0, 600, 0, 0, 256);
    EXPECT_TRUE(shouldWatchdogTrip(WatchdogPhase::Absolute, snap));
}

TEST(WatchdogFSM, AbsolutePhaseNoTrip_FramesReadPositive) {
    // t = 600 ms; framesRead > 0 → no trip.
    auto snap = makeSnap(1024, 512, 0, 600, 0, 0, 256);
    EXPECT_FALSE(shouldWatchdogTrip(WatchdogPhase::Absolute, snap));
}

// Startup → Absolute phase transition at t >= 500 ms.
TEST(WatchdogFSM, StartupTransitionsToAbsoluteAt500ms) {
    // At t = 500 ms with framesRead = 0: Startup falls through to Absolute logic.
    auto snap = makeSnap(0, 0, 0, 500, 0, 0, 256);
    // shouldWatchdogTrip with Startup phase at t=500 uses Absolute logic → trips.
    EXPECT_TRUE(shouldWatchdogTrip(WatchdogPhase::Startup, snap));
}

TEST(WatchdogFSM, StartupPhaseNoTrip_Exactly499ms) {
    // t = 499 ms: still in startup relaxed window; offered = 0, framesRead = 0 → no trip.
    auto snap = makeSnap(0, 0, 0, 499, 0, 0, 256);
    EXPECT_FALSE(shouldWatchdogTrip(WatchdogPhase::Startup, snap));
}

// Running phase: time-normalised K-consecutive-stall trip.
// A "stall" poll = offered advanced while framesRead did not. Trip only on the K-th
// (kWatchdogRunningStallTripPolls) CONSECUTIVE stall — a single stale read cannot false-trip,
// and the trip is rate-independent (no burst×4 frame magnitude).

TEST(WatchdogFSM, RunningPhaseNoTrip_SingleStall) {
    // First stall (consecutiveStallPolls = 0): offered advanced, framesRead stalled → NO trip.
    // (A single stalled poll must not trip: that would be a false-trip vector.)
    int32_t burst = 256;
    auto snap = makeSnap(/*offered*/ 5000, /*framesRead*/ 500, 0, 1000,
                         /*prevO*/ 1000, /*prevR*/ 500, burst, /*streak*/ 0);
    EXPECT_FALSE(shouldWatchdogTrip(WatchdogPhase::Running, snap));
}

TEST(WatchdogFSM, RunningPhaseNoTrip_BelowConsecutiveThreshold) {
    // K-2 prior consecutive stalls + this stall = K-1 < K → still NO trip.
    int32_t burst = 256;
    auto snap = makeSnap(5000, 500, 0, 1000, 1000, 500, burst,
                         /*streak*/ kWatchdogRunningStallTripPolls - 2);
    EXPECT_FALSE(shouldWatchdogTrip(WatchdogPhase::Running, snap));
}

TEST(WatchdogFSM, RunningPhaseTrips_KthConsecutiveStall) {
    // K-1 prior consecutive stalls + this stall = K → TRIP. A genuine wedge persists this long.
    int32_t burst = 256;
    auto snap = makeSnap(5000, 500, 0, 1000, 1000, 500, burst,
                         /*streak*/ kWatchdogRunningStallTripPolls - 1);
    EXPECT_TRUE(shouldWatchdogTrip(WatchdogPhase::Running, snap));
}

TEST(WatchdogFSM, RunningPhaseNoTrip_BothAdvance) {
    // Both offered and framesRead advance → not a stall → no trip, even at a high streak.
    int32_t burst = 256;
    int64_t prevO = 1000, nowO = 2000;
    int64_t prevR = 500,  nowR = 800;
    auto snap = makeSnap(nowO, nowR, 0, 1000, prevO, prevR, burst,
                         /*streak*/ kWatchdogRunningStallTripPolls - 1);
    EXPECT_FALSE(shouldWatchdogTrip(WatchdogPhase::Running, snap));
}

TEST(WatchdogFSM, RunningPhaseNoTrip_PauseResetsStreak) {
    // Intentional pause → offeredDelta == 0 → NOT a stall → no trip, even if the
    // prior streak was K-1 (the runWatchdog bookkeeping then resets the streak to 0).
    int32_t burst = 256;
    int64_t prev = 1000;
    auto snap = makeSnap(prev, 500, 0, 1000, prev, 500, burst,
                         /*streak*/ kWatchdogRunningStallTripPolls - 1);
    EXPECT_FALSE(shouldWatchdogTrip(WatchdogPhase::Running, snap));
}

// Phase transitions.
TEST(WatchdogFSM, PhaseTransition_StartupToRunning) {
    // framesRead > 0 → Startup transitions to Running.
    auto snap = makeSnap(100, 1, 0, 100, 0, 0, 256);
    EXPECT_EQ(nextWatchdogPhase(WatchdogPhase::Startup, snap), WatchdogPhase::Running);
}

TEST(WatchdogFSM, PhaseTransition_StartupToAbsolute) {
    // t >= 500 ms, framesRead == 0 → Startup → Absolute.
    auto snap = makeSnap(0, 0, 0, 500, 0, 0, 256);
    EXPECT_EQ(nextWatchdogPhase(WatchdogPhase::Startup, snap), WatchdogPhase::Absolute);
}

TEST(WatchdogFSM, PhaseTransition_AbsoluteToRunning) {
    // framesRead > 0 in Absolute phase → transitions to Running.
    auto snap = makeSnap(100, 50, 0, 600, 0, 0, 256);
    EXPECT_EQ(nextWatchdogPhase(WatchdogPhase::Absolute, snap), WatchdogPhase::Running);
}

TEST(WatchdogFSM, PhaseTransition_RunningStaysRunning) {
    auto snap = makeSnap(1000, 500, 0, 1000, 0, 0, 256);
    EXPECT_EQ(nextWatchdogPhase(WatchdogPhase::Running, snap), WatchdogPhase::Running);
}

// ============================================================
// Reap-and-rearm coverage.
//
// A resume re-start retires the welded-Running COMMIT watchdog and spawns a FRESH one
// (re-entering Startup with a re-stamped deadline). These FSM-level cases prove (a) the fresh
// Startup watchdog restores the never-produces coverage the welded-Running watchdog lacked,
// and (b) why start() MUST reset framesOfferedToRing_ in the reap block — without it a fresh
// Startup watchdog false-trips a healthy resume in the warm-start window.
// ============================================================

// (a) Coverage restored: a fresh watchdog on a resumed start that confirms STARTED
// but never delivers frames (framesRead==0) trips once past the 500 ms Absolute
// deadline. This is exactly what the welded-Running watchdog could NOT catch
// (its Running delta-trip is starved to no-trip once the ring saturates).
TEST(WatchdogFSM, Sentinel_FreshStartupCatchesNeverProducesResume) {
    // Fresh watchdog, re-stamped deadline (startedMs=0), t=600 ms, framesRead=0.
    auto snap = makeSnap(/*offered*/0, /*framesRead*/0, /*startedMs*/0, /*now*/600, 0, 0, 256);
    EXPECT_TRUE(shouldWatchdogTrip(WatchdogPhase::Startup, snap));   // falls through to Absolute
    EXPECT_TRUE(shouldWatchdogTrip(WatchdogPhase::Absolute, snap));
}

// (b1) WITH the offered-reset: a fresh watchdog over a clean baseline (offered=0)
// does NOT trip in the warm-start window (t<500 ms) while the HAL re-arms — even
// before the first frame is read. This is the healthy-resume happy path the reset
// protects.
TEST(WatchdogFSM, Sentinel_OfferedResetPreventsWarmStartFalseTrip) {
    // Post-reset offered=0; t=100 ms (warm-start window); framesRead=0.
    auto snap = makeSnap(/*offered*/0, /*framesRead*/0, /*startedMs*/0, /*now*/100, 0, 0, 256);
    EXPECT_FALSE(shouldWatchdogTrip(WatchdogPhase::Startup, snap));
}

// (b2) WITHOUT the offered-reset (rationale for the reset): framesOfferedToRing_ is
// cumulative-since-construction; at a real resume it is already >> burst×8. A fresh
// Startup watchdog reading that un-reset value with framesRead briefly 0 (warm-start
// window) would TRIP a perfectly healthy resume. This is the spurious-reconnect
// hazard the start() reset prevents — proven here at the predicate level.
TEST(WatchdogFSM, Sentinel_WithoutOfferedResetStartupWouldFalseTrip) {
    // Un-reset cumulative offered (132300 ≈ 3 s @ 44.1k), t=100 ms, framesRead=0.
    auto snap = makeSnap(/*offered*/132300, /*framesRead*/0, /*startedMs*/0, /*now*/100, 0, 0, 256);
    EXPECT_TRUE(shouldWatchdogTrip(WatchdogPhase::Startup, snap));
}

// (b3) The stop()+start() restart-in-place analog: requestStop zeroes getFramesRead,
// so even the coincidence that saves the un-reset pause/resume path (cumulative
// framesRead) is gone. Un-reset offered + framesRead==0 → false trip; the reset is
// what makes the restart-in-place pattern safe.
TEST(WatchdogFSM, Sentinel_StopStartAnalog_NeedsOfferedReset) {
    auto snap = makeSnap(/*offered*/132300, /*framesRead*/0, /*startedMs*/0, /*now*/100, 0, 0, 256);
    EXPECT_TRUE(shouldWatchdogTrip(WatchdogPhase::Startup, snap));   // un-reset → trips
    auto reset = makeSnap(/*offered*/0, /*framesRead*/0, /*startedMs*/0, /*now*/100, 0, 0, 256);
    EXPECT_FALSE(shouldWatchdogTrip(WatchdogPhase::Startup, reset)); // post-reset → clean
}

// bytesPerSampleForFormat helper.
TEST(FormatBytes, Float) {
    EXPECT_EQ(bytesPerSampleForFormat(AAUDIO_FORMAT_PCM_FLOAT), 4);
}

TEST(FormatBytes, I16) {
    EXPECT_EQ(bytesPerSampleForFormat(AAUDIO_FORMAT_PCM_I16), 2);
}

TEST(FormatBytes, Invalid) {
    EXPECT_EQ(bytesPerSampleForFormat(AAUDIO_FORMAT_INVALID), 0);
}

// ============================================================
// int64 ring counter overflow-boundary test
//
// Advance head/tail beyond INT32_MAX and confirm:
//   - No negative slot (slot = counter % capacity, always non-negative with int64 >= 0).
//   - Correct available count.
//   - consumeFramesWithZeroFill still delivers valid output.
// ============================================================

TEST(SpscRing, Int64OverflowBoundary) {
    // Construct harness with head/tail seeded near INT32_MAX.
    SpscRingTestHarness h;
    // Seed counters beyond INT32_MAX to simulate long-running session.
    const int64_t base = static_cast<int64_t>(INT32_MAX) - 2;
    h.head.store(base, std::memory_order_relaxed);
    h.tail.store(base, std::memory_order_relaxed);

    // Write 4 frames (one burst's worth) across the INT32_MAX boundary.
    h.producerWrite(h.kBurst, 0x5A);

    // Available should be exactly kBurst (4) — no wrapping artefact.
    EXPECT_EQ(h.available(), h.kBurst);

    // Slot indices must remain non-negative and in [0, kCapacity).
    int64_t t = h.tail.load(std::memory_order_acquire);
    int64_t he = h.head.load(std::memory_order_relaxed);
    EXPECT_GE(t % h.kCapacity, 0);
    EXPECT_LT(t % h.kCapacity, h.kCapacity);
    EXPECT_GE(he % h.kCapacity, 0);
    EXPECT_LT(he % h.kCapacity, h.kCapacity);

    // Consume the burst and verify data integrity.
    auto out = h.consumeBurst();
    ASSERT_EQ(static_cast<int32_t>(out.size()), h.kBurst * h.kBytesPerFrame);
    for (uint8_t b : out) {
        EXPECT_EQ(b, 0x5A);
    }
    EXPECT_EQ(h.zeroFillCount.load(), 0LL);

    // Push well beyond INT32_MAX+INT32_MAX to confirm long-term stability.
    const int64_t far_base = static_cast<int64_t>(INT32_MAX) * 3;
    h.head.store(far_base, std::memory_order_relaxed);
    h.tail.store(far_base, std::memory_order_relaxed);
    h.producerWrite(2, 0xAB);
    EXPECT_EQ(h.available(), 2);
    auto out2 = h.consumeBurst();  // 2 real + 2 zero-fill
    EXPECT_EQ(h.zeroFillCount.load(), 1LL);
    for (int f = 0; f < 2; ++f) {
        for (int b = 0; b < h.kBytesPerFrame; ++b) {
            EXPECT_EQ(out2[static_cast<size_t>(f * h.kBytesPerFrame + b)], 0xAB);
        }
    }
}

// ============================================================
// WatchdogDecision tests (ExitStreamGone is host-testable)
// ============================================================

TEST(WatchdogDecisionFn, Continue) {
    // Healthy snapshot: framesRead > 0, no stall.
    auto snap = makeSnap(1024, 512, 0, 1000, 900, 400, 256);
    EXPECT_EQ(watchdogDecision(WatchdogPhase::Running, snap),
              WatchdogDecision::Continue);
}

TEST(WatchdogDecisionFn, Trip) {
    // Mid-session wedge: offered advanced, framesRead stalled, on the K-th CONSECUTIVE stall
    // (prior streak = kWatchdogRunningStallTripPolls - 1) → Trip.
    int32_t burst = 256;
    int64_t prev  = 1000;
    int64_t now   = prev + 1;  // any positive offered delta is a stall while framesRead == 0
    auto snap = makeSnap(now, 500, 0, 1000, prev, 500, burst,
                         /*streak*/ kWatchdogRunningStallTripPolls - 1);
    EXPECT_EQ(watchdogDecision(WatchdogPhase::Running, snap),
              WatchdogDecision::Trip);
}

TEST(WatchdogDecisionFn, ExitStreamGone) {
    // framesRead negative — getFramesRead() error return means stream handle gone.
    // Must be ExitStreamGone regardless of phase or other counters.
    auto snap = makeSnap(0, -1, 0, 100, 0, 0, 256);
    EXPECT_EQ(watchdogDecision(WatchdogPhase::Startup, snap),
              WatchdogDecision::ExitStreamGone);

    auto snap2 = makeSnap(2000, -1, 0, 1000, 1000, 0, 256);
    EXPECT_EQ(watchdogDecision(WatchdogPhase::Running, snap2),
              WatchdogDecision::ExitStreamGone);

    auto snap3 = makeSnap(0, -42, 0, 600, 0, 0, 256);
    EXPECT_EQ(watchdogDecision(WatchdogPhase::Absolute, snap3),
              WatchdogDecision::ExitStreamGone);
}

// ============================================================
// EOF-drain done-condition tier-split
//
// Tests call the SHIPPED drainDone() free function directly rather than
// reconstructing the arithmetic inline.  drainDone() is the same code that runs
// inside drainToEmpty() on device, so these tests exercise production logic.
// ============================================================

// EXCLUSIVE done-condition: ring is empty (tail - head == 0).

TEST(Gate2Drain, Exclusive_DoneCondition_EmptyRing) {
    // Ring empty: tail == head → drainDone(exclusive=true) returns true.
    EXPECT_TRUE(drainDone(/*exclusive*/ true,
                          /*ringTail*/  100,
                          /*ringHead*/  100,
                          /*framesRead*/ 0LL,   // ignored on EXCLUSIVE path
                          /*offered*/   5000LL))
        << "EXCLUSIVE: empty ring (tail==head) must be the done condition";
}

TEST(Gate2Drain, Exclusive_NotDone_WhenRingHasFrames) {
    // Ring not empty: tail > head → drainDone(exclusive=true) returns false.
    EXPECT_FALSE(drainDone(/*exclusive*/ true,
                           /*ringTail*/  150,
                           /*ringHead*/  100,
                           /*framesRead*/ 0LL,
                           /*offered*/   5000LL))
        << "EXCLUSIVE: non-empty ring must NOT be done";
}

// SHARED done-condition: getFramesRead() >= framesOfferedToRing_.

TEST(Gate2Drain, Shared_DoneCondition_FramesReadGEOffered) {
    // SHARED: framesRead >= offered → done.
    EXPECT_TRUE(drainDone(/*exclusive*/ false,
                          /*ringTail*/  0, /*ringHead*/ 0,  // ignored on SHARED path
                          /*framesRead*/ 5000LL,
                          /*offered*/    5000LL))
        << "SHARED: framesRead >= offered must be the done condition";
}

TEST(Gate2Drain, Shared_DoneCondition_FramesReadExceedsOffered) {
    // SHARED: framesRead > offered (AudioFlinger residual read-ahead) → also done.
    EXPECT_TRUE(drainDone(/*exclusive*/ false,
                          /*ringTail*/  0, /*ringHead*/ 0,
                          /*framesRead*/ 5040LL,   // ~40 ms AF residual
                          /*offered*/    5000LL));
}

TEST(Gate2Drain, Shared_NotDone_FramesReadBelowOffered) {
    // SHARED: framesRead < offered → NOT done yet.
    EXPECT_FALSE(drainDone(/*exclusive*/ false,
                           /*ringTail*/  0, /*ringHead*/ 0,
                           /*framesRead*/ 4800LL,
                           /*offered*/    5000LL))
        << "SHARED: framesRead < offered must NOT be done";
}

TEST(Gate2Drain, Shared_NotDone_NegativeFramesRead_StreamGone) {
    // SHARED: negative framesRead (stream gone / getFramesRead error) → NOT done.
    // The timeout-or-closing_ exit owns the error path; drainDone must not misread it
    // as "done = framesRead(-1) >= offered(5000)" (which (-1) >= 5000 is false anyway,
    // but the explicit framesRead >= 0 guard makes the intent clear and testable here).
    EXPECT_FALSE(drainDone(/*exclusive*/ false,
                           /*ringTail*/  0, /*ringHead*/ 0,
                           /*framesRead*/ -1LL,
                           /*offered*/    5000LL))
        << "SHARED: negative framesRead must NOT satisfy done condition";
}

// Timeout: neither done-condition fires → timeout must own the exit (not drainDone).
TEST(Gate2Drain, Timeout_LogicBranch_StuckHAL) {
    // EXCLUSIVE: ring not empty (tail > head).
    EXPECT_FALSE(drainDone(/*exclusive*/ true,
                           /*ringTail*/  200, /*ringHead*/ 100,
                           /*framesRead*/ 0LL,
                           /*offered*/    1000LL))
        << "EXCLUSIVE: non-empty ring → not done → timeout must fire";
    // SHARED: framesRead stalled below offered.
    EXPECT_FALSE(drainDone(/*exclusive*/ false,
                           /*ringTail*/  200, /*ringHead*/ 100,
                           /*framesRead*/ 500LL,
                           /*offered*/    1000LL))
        << "SHARED: framesRead < offered → not done → timeout must fire";
}

// Timeout-vs-done precedence: drainDone returning true is the COMPLETION exit;
// drainDone returning false when the deadline is past is the TIMEOUT exit.
// These two states are mutually exclusive by the loop invariant in drainToEmpty().
// This test proves that drainDone(true) is never confused with "timeout fired".
TEST(Gate2Drain, TimeoutVsDonePrecedence) {
    // Done-before-timeout: ring empties before deadline expires.
    // drainDone must return true immediately; timeout branch is never reached.
    EXPECT_TRUE(drainDone(/*exclusive*/ true,
                          /*ringTail*/  100, /*ringHead*/ 100,
                          /*framesRead*/ 0LL, /*offered*/ 1000LL))
        << "drainDone returns true → loop exits via DONE branch, not TIMEOUT";

    // Timeout-before-done: ring still has frames when the clock expires.
    // drainDone returns false; the caller (drainToEmpty) exits via the timeout branch.
    EXPECT_FALSE(drainDone(/*exclusive*/ true,
                           /*ringTail*/  120, /*ringHead*/ 100,
                           /*framesRead*/ 0LL, /*offered*/ 1000LL))
        << "drainDone returns false → loop exits via TIMEOUT branch";
}

// kEofDrainTimeoutMs constant: must be >= 250 ms.
TEST(Gate2Drain, TimeoutConstant_MinimumSpec) {
    EXPECT_GE(AAudioSink::kEofDrainTimeoutMs, 250)
        << "kEofDrainTimeoutMs must be >= 250 ms (150ms ring + 2 AudioFlinger periods + safety)";
}

// Runtime floor: clamp drainToEmpty's timeoutMs < 250 to 250 is the behaviour enforced
// in drainToEmpty() before the poll loop runs.  We cannot call drainToEmpty() in the host
// build (it is #ifndef VOX_AAUDIO_HOST_TEST-gated), so this assertion documents the floor
// against the constant — the clamp is covered by code review and the KDoc requirement.
// A caller passing kEofDrainTimeoutMs (300) always clears the floor.
TEST(Gate2Drain, TimeoutClampFloor_DocumentedBy_kEofDrainTimeoutMs) {
    // kEofDrainTimeoutMs >= 250 → the standard call site never triggers the clamp.
    // This test is a compile-time document: if kEofDrainTimeoutMs is ever lowered below
    // 250 ms this test catches it, making the clamp's intent visible in the test suite.
    EXPECT_GE(AAudioSink::kEofDrainTimeoutMs, 250)
        << "FIX 3: kEofDrainTimeoutMs is the primary call site; it must exceed the 250ms floor "
           "so the clamp in drainToEmpty() never fires on the standard path";
}

// ============================================================
// draining_ flag routes zero-fills to drainZeroFillCount.
// ============================================================

TEST(Gate2ZeroFillSplit, DrainingFlagRoutesToDrainCounter) {
    // When draining=true and the ring is short, drainZeroFillCount must be incremented
    // and starvation zeroFillCount must NOT be incremented.
    SpscRingTestHarness h;
    h.draining.store(true, std::memory_order_relaxed);

    // Write only 1 frame (< burst of 4) — guaranteed zero-fill.
    h.producerWrite(1, 0xBB);
    h.consumeBurst();

    EXPECT_EQ(h.drainZeroFillCount.load(), 1LL)
        << "draining=true: zero-fill must increment drainZeroFillCount";
    EXPECT_EQ(h.zeroFillCount.load(), 0LL)
        << "draining=true: starvation zeroFillCount must NOT be incremented";

    h.draining.store(false, std::memory_order_relaxed);
}

TEST(Gate2ZeroFillSplit, NotDrainingRoutesToStarvationCounter) {
    // When draining=false (normal operation), starvation zeroFillCount must be
    // incremented and drainZeroFillCount must NOT.
    SpscRingTestHarness h;
    h.draining.store(false, std::memory_order_relaxed);

    // Write only 1 frame (< burst of 4).
    h.producerWrite(1, 0xCC);
    h.consumeBurst();

    EXPECT_EQ(h.zeroFillCount.load(), 1LL)
        << "draining=false: starvation counter must be incremented";
    EXPECT_EQ(h.drainZeroFillCount.load(), 0LL)
        << "draining=false: drainZeroFillCount must NOT be incremented";
}

TEST(Gate2ZeroFillSplit, FlagTransition_StarvationThenDrainThenStarvation) {
    // Verify the split across multiple phases: starvation → drain → starvation.
    SpscRingTestHarness h;

    // Phase 1: starvation (draining=false).
    h.draining.store(false, std::memory_order_relaxed);
    h.producerWrite(1, 0x11);
    h.consumeBurst();
    EXPECT_EQ(h.zeroFillCount.load(), 1LL);
    EXPECT_EQ(h.drainZeroFillCount.load(), 0LL);

    // Phase 2: drain (draining=true).
    h.draining.store(true, std::memory_order_relaxed);
    h.producerWrite(1, 0x22);
    h.consumeBurst();
    EXPECT_EQ(h.zeroFillCount.load(), 1LL)      << "starvation counter must not grow during drain";
    EXPECT_EQ(h.drainZeroFillCount.load(), 1LL) << "drain counter must have grown";

    // Phase 3: back to starvation (draining=false).
    h.draining.store(false, std::memory_order_relaxed);
    h.producerWrite(1, 0x33);
    h.consumeBurst();
    EXPECT_EQ(h.zeroFillCount.load(), 2LL)      << "starvation counter must grow again";
    EXPECT_EQ(h.drainZeroFillCount.load(), 1LL) << "drain counter must remain unchanged";
}

// ============================================================
// effectiveDrainTimeoutMs (content-aware timeout cap).
//
// Verifies that the drain wait is capped at (contentTime + marginMs) and can
// never cut a still-draining tail (result >= marginMs always).
// ============================================================

TEST(DrainTimeoutCap, TypicalCase_150msRingAt48k) {
    // 150 ms of fill at 48 kHz = 7200 frames.
    // contentMs = 7200 * 1000 / 48000 = 150 ms.
    // cap = 150 + 50 (kDrainMarginMs) = 200 ms < 300 ms (passed) → 200.
    const int64_t fill = static_cast<int64_t>(48000) * 150 / 1000;  // 7200
    EXPECT_EQ(effectiveDrainTimeoutMs(fill, 48000, 300, kDrainMarginMs), 200)
        << "150 ms ring @ 48k: cap = 200 ms (content 150 + margin 50)";
}

TEST(DrainTimeoutCap, NearEmptyRing_FloorIsMargin) {
    // Nearly empty ring (1 frame at 48k = ~0 ms content).
    // cap = 0 + 50 = 50 ms < 300 ms → 50.
    EXPECT_EQ(effectiveDrainTimeoutMs(1LL, 48000, 300, kDrainMarginMs), kDrainMarginMs)
        << "near-empty ring: result is the margin floor (kDrainMarginMs)";
}

TEST(DrainTimeoutCap, ZeroFillFrames_FloorIsMargin) {
    // Zero fill (already empty at drain entry).
    // cap = 0 + 50 = 50 ms < 300 ms → 50.
    EXPECT_EQ(effectiveDrainTimeoutMs(0LL, 48000, 300, kDrainMarginMs), kDrainMarginMs)
        << "empty ring: result is the margin floor";
}

TEST(DrainTimeoutCap, RateZeroGuard_ReturnPassedTimeout) {
    // Rate guard: realizedSampleRateHz <= 0 → cannot compute content time → return passedTimeoutMs.
    EXPECT_EQ(effectiveDrainTimeoutMs(7200LL, 0, 300, kDrainMarginMs), 300)
        << "rate=0: guard fires, return passedTimeoutMs unchanged";
    EXPECT_EQ(effectiveDrainTimeoutMs(7200LL, -1, 300, kDrainMarginMs), 300)
        << "rate<0: guard fires, return passedTimeoutMs unchanged";
}

TEST(DrainTimeoutCap, LargeRing_PassedTimeoutDominates) {
    // Very large ring (3 seconds at 48k = 144000 frames → contentMs = 3000 ms).
    // cap = 3000 + 50 = 3050 ms > 300 ms (passed) → passedTimeoutMs wins.
    EXPECT_EQ(effectiveDrainTimeoutMs(144000LL, 48000, 300, kDrainMarginMs), 300)
        << "large ring: passedTimeoutMs dominates when content > passed";
}

TEST(DrainTimeoutCap, ExactlyAtPassedTimeout_CapEqualsPassedTimeout) {
    // Content time = passedTimeoutMs - margin so cap == passedTimeoutMs exactly.
    // passedTimeout = 300, margin = 50 → content = 250 ms → cap = 300 ms.
    const int64_t fill = static_cast<int64_t>(48000) * 250 / 1000;  // 12000 frames @ 48k = 250 ms
    EXPECT_EQ(effectiveDrainTimeoutMs(fill, 48000, 300, kDrainMarginMs), 300)
        << "cap exactly equals passedTimeoutMs when content = passed - margin";
}

// ============================================================
// drainDoneOrStalled (SHARED stall-detection).
//
// The real drainToEmpty loop calls this function directly (not inline arithmetic).
// Tests verify:
//   (1) EXCLUSIVE: stall counter is ignored — tail==head is the only condition.
//   (2) SHARED: exits on framesRead >= offered (normal completion).
//   (3) SHARED: exits on stallPolls >= kDrainStallPolls (stall-plateau exit).
//   (4) SHARED: waits when neither condition fires.
// ============================================================

TEST(DrainDoneOrStalled, Exclusive_IgnoresStallCounter_Done) {
    // EXCLUSIVE: tail == head → done regardless of stall counter.
    EXPECT_TRUE(drainDoneOrStalled(
        /*exclusive*/ true,
        /*ringTail*/ 100, /*ringHead*/ 100,
        /*framesRead*/ 0LL, /*offered*/ 5000LL,
        /*stallPolls*/ kDrainStallPolls + 10,  // irrelevant on EXCLUSIVE
        kDrainStallPolls))
        << "EXCLUSIVE: tail==head → done (stall counter ignored)";
}

TEST(DrainDoneOrStalled, Exclusive_IgnoresStallCounter_NotDone) {
    // EXCLUSIVE: tail > head → NOT done, even with a large stall counter.
    EXPECT_FALSE(drainDoneOrStalled(
        /*exclusive*/ true,
        /*ringTail*/ 150, /*ringHead*/ 100,
        /*framesRead*/ 0LL, /*offered*/ 5000LL,
        /*stallPolls*/ kDrainStallPolls + 10,  // irrelevant on EXCLUSIVE
        kDrainStallPolls))
        << "EXCLUSIVE: non-empty ring → NOT done (stall counter ignored)";
}

TEST(DrainDoneOrStalled, Shared_NormalCompletion_FramesReadGEOffered) {
    // SHARED: framesRead >= offered → done (normal path; no stall).
    EXPECT_TRUE(drainDoneOrStalled(
        /*exclusive*/ false,
        /*ringTail*/ 0, /*ringHead*/ 0,
        /*framesRead*/ 5000LL, /*offered*/ 5000LL,
        /*stallPolls*/ 0, kDrainStallPolls))
        << "SHARED: framesRead >= offered → done";
}

TEST(DrainDoneOrStalled, Shared_StallExit_StallPolls_GELimit) {
    // SHARED: framesRead < offered BUT stallPolls >= kDrainStallPolls → done (stall-plateau exit).
    EXPECT_TRUE(drainDoneOrStalled(
        /*exclusive*/ false,
        /*ringTail*/ 0, /*ringHead*/ 0,
        /*framesRead*/ 4800LL, /*offered*/ 5000LL,
        /*stallPolls*/ kDrainStallPolls, kDrainStallPolls))
        << "SHARED: stallPolls >= limit → stall-plateau exit";
}

TEST(DrainDoneOrStalled, Shared_StillWaiting_NeitherConditionFires) {
    // SHARED: framesRead < offered AND stallPolls < kDrainStallPolls → NOT done (keep waiting).
    EXPECT_FALSE(drainDoneOrStalled(
        /*exclusive*/ false,
        /*ringTail*/ 0, /*ringHead*/ 0,
        /*framesRead*/ 4800LL, /*offered*/ 5000LL,
        /*stallPolls*/ kDrainStallPolls - 1, kDrainStallPolls))
        << "SHARED: framesRead < offered AND stall < limit → keep waiting";
}

TEST(DrainDoneOrStalled, Shared_NegativeFramesRead_NotDone) {
    // SHARED: negative framesRead (stream gone / getFramesRead error) → NOT done
    // even if stall < limit.  The timeout-or-closing_ exit owns the error path.
    EXPECT_FALSE(drainDoneOrStalled(
        /*exclusive*/ false,
        /*ringTail*/ 0, /*ringHead*/ 0,
        /*framesRead*/ -1LL, /*offered*/ 5000LL,
        /*stallPolls*/ 0, kDrainStallPolls))
        << "SHARED: negative framesRead must NOT satisfy done condition";
}

TEST(DrainDoneOrStalled, Shared_NegativeFramesRead_StallNotReached_NotDone) {
    // SHARED: negative framesRead AND stall count below threshold → NOT done.
    EXPECT_FALSE(drainDoneOrStalled(
        /*exclusive*/ false,
        /*ringTail*/ 0, /*ringHead*/ 0,
        /*framesRead*/ -1LL, /*offered*/ 5000LL,
        /*stallPolls*/ kDrainStallPolls - 1, kDrainStallPolls))
        << "SHARED: negative framesRead with stall < limit → NOT done";
}

TEST(DrainDoneOrStalled, kDrainStallPolls_MatchesWatchdogTripPolls) {
    // Invariant: kDrainStallPolls == kWatchdogRunningStallTripPolls (both = 4).
    // The drain stall limit is intentionally aligned with the watchdog's trip
    // threshold — a consistent plateau definition across the sink's judgments.
    EXPECT_EQ(kDrainStallPolls, kWatchdogRunningStallTripPolls)
        << "kDrainStallPolls must equal kWatchdogRunningStallTripPolls";
}


// ============================================================
// The AAudio tap's consume count.
//
// dataCallback itself is excluded from host tests (it needs a live AAudio stream); the tap's input is
// what consumeFramesWithZeroFill reports it consumed, and this part IS host-testable. The device leg
// covers the three lines inside dataCallback.
// ============================================================

/**
 * TA1 (what tested): drives the SHIPPED consumeFramesWithZeroFill with a 16-frame ring and a 4-frame burst through four
 *   states (a full burst, a 3-frame short burst, an empty ring, then 6 frames pending across two bursts) and asserts the
 *   returned count equals the number of frames genuinely consumed from the ring (4, 3, 0, then 4 and 2), while the
 *   remaining frames of the burst buffer are zero.
 * TA2 (user-observable): when the speaker path underruns, the stage is told how much real music the callback delivered, so
 *   silence the device was handed to fill the gap is never drawn as part of the music.
 * TA3 (semantics): zero-filled frames are excluded; the consume call reports its count.
 */
TEST(LuminousAAudioTap, ConsumeReportsExactlyTheFramesTakenFromTheRing) {
    SpscRingTestHarness h;
    auto consume = [&](std::vector<uint8_t>& out) {
        out.assign(static_cast<size_t>(h.kBurst * h.kBytesPerFrame), 0xEE);   // poison: zero-fill must overwrite it
        return consumeFramesWithZeroFill(h.buf.get(), h.head, h.tail, h.kCapacity, h.kBurst, h.kBytesPerFrame,
                                         out.data(), h.zeroFillCount, h.drainZeroFillCount, h.draining);
    };
    std::vector<uint8_t> out;
    h.producerWrite(4, 0x11);
    EXPECT_EQ(consume(out), 4);
    h.producerWrite(3, 0x22);
    EXPECT_EQ(consume(out), 3);
    for (int f = 0; f < 3 * h.kBytesPerFrame; ++f) EXPECT_EQ(out[f], 0x22) << "consumed frames carry the ring's data";
    for (int f = 3 * h.kBytesPerFrame; f < 4 * h.kBytesPerFrame; ++f) EXPECT_EQ(out[f], 0) << "the shortfall is zero-filled";
    EXPECT_EQ(consume(out), 0);
    h.producerWrite(6, 0x33);
    EXPECT_EQ(consume(out), 4);
    EXPECT_EQ(consume(out), 2);
}

/**
 * TA1 (what tested): runs the callback's own sequence (consume, then Tap the consumed frames only at the callback's stream
 *   cursor, cursor += burst) for 4,000 bursts of a stereo-float DC +0.5 signal in which every 5th burst underruns (1 real
 *   frame, 3 zero-filled), against the real Luminous ring and a reader. Asserts every point returned has min = max = 0.5 on
 *   both channels (no zero-fill ever reduced into a point) and that points were produced (non-vacuous).
 * TA2 (user-observable): a speaker or Bluetooth underrun does not draw dropouts into the waveform that are not in the music.
 * TA3 (semantics): frames consumed only, the same reducer call the callback makes; the three
 *   callback lines themselves are covered by the device leg.
 */
TEST(LuminousAAudioTap, TappingOnlyConsumedFrames_NeverReducesZeroFillIntoAPoint) {
    namespace L = voxmachina::luminous;
    L::Ring& ring = L::Ring::Global();
    std::vector<uint8_t> copy(L::kCopyHeaderBytes + 64 * L::kEntryBytes, 0);
    ring.CopySince(ring.Head(), copy.data(), copy.size(), L::MonotonicNowNs());   // arm the producers
    uint64_t seq = ring.Head();

    L::Producer prod(ring);
    L::TapFormat fmt;
    fmt.route = L::kRouteAAudio; fmt.kind = L::kF32; fmt.channels = 2; fmt.sampleRate = 48000;
    ASSERT_TRUE(prod.Open(fmt));

    SpscRingTestHarness h;           // 8 bytes per frame: stereo float
    int64_t cursor = 0;
    std::vector<uint8_t> out(static_cast<size_t>(h.kBurst * h.kBytesPerFrame));
    const float half = 0.5f;
    int64_t points = 0, bad = 0;
    for (int burst = 0; burst < 4000; ++burst) {
        const int32_t real = (burst % 5 == 4) ? 1 : h.kBurst;
        for (int32_t f = 0; f < real; ++f) {
            int64_t t = h.tail.load(std::memory_order_relaxed);
            uint8_t* slot = h.buf.get() + static_cast<int32_t>(t % h.kCapacity) * h.kBytesPerFrame;
            std::memcpy(slot, &half, 4); std::memcpy(slot + 4, &half, 4);
            h.tail.fetch_add(1, std::memory_order_release);
        }
        const int32_t consumed = consumeFramesWithZeroFill(h.buf.get(), h.head, h.tail, h.kCapacity, h.kBurst,
                                                           h.kBytesPerFrame, out.data(), h.zeroFillCount,
                                                           h.drainZeroFillCount, h.draining);
        prod.Tap(out.data(), consumed, cursor);   // exactly the callback's call
        cursor += h.kBurst;
        if (burst % 50 == 49) {
            for (;;) {
                const int32_t n = ring.CopySince(seq, copy.data(), copy.size(), L::MonotonicNowNs());
                ASSERT_GE(n, 0);
                uint64_t next; std::memcpy(&next, copy.data() + L::copy_off::kNextSeq, 8);
                for (int32_t i = 0; i < n; ++i) {
                    const uint8_t* e = copy.data() + L::kCopyHeaderBytes + static_cast<size_t>(i) * L::kEntryBytes;
                    float mn[2], mx[2];
                    std::memcpy(&mn[0], e + 4 * L::entry::kMinL, 4); std::memcpy(&mx[0], e + 4 * L::entry::kMaxL, 4);
                    std::memcpy(&mn[1], e + 4 * L::entry::kMinR, 4); std::memcpy(&mx[1], e + 4 * L::entry::kMaxR, 4);
                    ++points;
                    for (int c = 0; c < 2; ++c) if (mn[c] != 0.5f || mx[c] != 0.5f) ++bad;
                }
                seq = next;
                if (n == 0) break;
            }
        }
    }
    prod.Close();
    EXPECT_GT(points, 10) << "the tap must have produced points";
    EXPECT_EQ(bad, 0) << "a zero-filled frame was reduced into a point";
}
