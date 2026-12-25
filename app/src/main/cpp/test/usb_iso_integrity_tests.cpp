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
 * usb_iso_integrity_tests.cpp — on-device GTest harness for the integrity witness.
 * Pins the invariants that the
 * native relocation of the mono-dupe L/R witness (post-gain straddle branch)
 * must hold:
 *
 *   Mono-dupe stride (native half) — at unity, the modeled padded per-channel
 *     reference is byte-identical to the native post-gain L/R stride, for
 *     ALL THREE padded tokens (S24_IN_32, S16_IN_S24_3LE, S16_IN_4BYTE_SUBSLOT).
 *   Transport-CRC parity — the accumulation is byte-identical whether
 *     or not the mono-dupe L/R path (do_lr) fires. Highest-consequence guard:
 *     the relocation shares the general BP path's straddle branch.
 *   Checkpoint coverage — the checkpoint L/R/transport CRC
 *     snapshots taken AT the straddle boundary are asserted directly, not
 *     just the post-boundary running totals.
 *   Post-gain tap proof — under ASYMMETRIC non-unity gain, a mono-dupe
 *     buffer's post-gain L and R strides genuinely diverge, proving the tap
 *     reads post-gain dithered bytes rather than a pre-gain snapshot (the
 *     scenario the whole relocation exists for — MonoDupeInvariant1 at unity
 *     alone cannot distinguish a post-gain tap from a pre-gain one, since
 *     unity gain is a byte-exact no-op for both).
 *   Reset coherence — two entry-points by writer context:
 *     pacing sites (ZeroRunningIntegrityCrcs) zero ONLY the running accumulators,
 *     NOT the checkpoint snapshot; worker sites (ResetIntegrityWorkerSide, the sole
 *     snapshot writer) zero the seqlocked snapshot — asserted precisely per site,
 *     not blanket-zeroed.
 *
 * Runs ON DEVICE (NDK cross-compiled ANDROID binary): usb_iso_transport.cpp
 * includes linux/usb/ch9.h, linux/usbdevice_fs.h, and android/log.h, so this
 * cannot be a host build. Cross-compile it for Android and push/run it with adb.
 *
 * This file links against usb_iso_transport.cpp compiled with
 * INTEGRITY_TEST_HARNESS_ENABLED (CMakeLists.txt, usb_iso_integrity_tests
 * target), which unlocks a block of plain extern "C" TestHarness_* functions
 * appended to that file. Each hook is documented there as DIRECT (calls the
 * real, unmodified production function/static) or REPLICATED (site-specific
 * surrounding control flow that cannot itself be shared — e.g. a guard or a
 * live-JNI-entry precondition — reproduced verbatim; the substantive logic
 * each site shares with its siblings is a pure free function called by
 * BOTH the worker and this harness).
 * This file states which is used at each call site below.
 */

#include <gtest/gtest.h>
#include <jni.h>
#include <zlib.h>
#include <algorithm>
#include <atomic>
#include <chrono>
#include <cmath>
#include <cfloat>
#include <climits>
#include <cstdint>
#include <cstdio>
#include <cstring>
#include <functional>
#include <string>
#include <thread>
#include <utility>
#include <vector>
#include <fcntl.h>
#include <sys/resource.h>
#include <sys/syscall.h>
#include <unistd.h>

extern "C" {
void TestHarness_SetSubslotSize(int bps);
uLong TestHarness_UpdateLChannelCrc(uLong crc_in, const uint8_t* buf, int byte_count);
uLong TestHarness_UpdateRChannelCrc(uLong crc_in, const uint8_t* buf, int byte_count);
void TestHarness_ApplyGain(int subslotSize, int gainShiftBits, float gainLeft,
                            float gainRight, int channelCount, int bytesPerFrame,
                            unsigned long long ditherSeed,
                            uint8_t* buf, int byteCount);
// Pending-normalization promotion bench hooks.
void  TestHarness_SetNormLive(float factor);
float TestHarness_GetNormLive();
void  TestHarness_StageNormAtWritten(float factor);
void  TestHarness_UpdatePendingNorm(float factor);
void  TestHarness_PromoteNewestPendingNorm();
int   TestHarness_GetPendingNormCount();
void  TestHarness_ClearPendingNorm();
long long TestHarness_GetCumulativeDrainedBytes();
void  TestHarness_SetCumulativeDrainedBytes(long long bytes);
void  TestHarness_ApplyGainAcrossPendingNorm(int subslotSize, int gainShiftBits, float gainLeft,
                                             float gainRight, int channelCount, int bytesPerFrame,
                                             unsigned long long ditherSeed,
                                             uint8_t* buf, int byteCount, long long drainedBefore);
// Real-reservoir coherence hooks: the REAL InitReservoir /
// AppendToReservoir / ReadFromReservoir (worker out-param) / DestroyReservoir.
void  TestHarness_InitReservoir(int capacityBytes, int bytesPerMs);
int   TestHarness_AppendToReservoir(const uint8_t* data, int length);
int   TestHarness_ReadFromReservoir(uint8_t* dest, int length, long long* drainedBeforeOut);
void  TestHarness_DestroyReservoir();
long long TestHarness_GetCumulativeWrittenBytes();
void TestHarness_HashChunkWithStraddle(
        const uint8_t* hash_buf, int hash_bytes, int interval,
        long long content_before, uLong transport_crc_in,
        int do_lr, uLong l_crc_in, uLong r_crc_in,
        uLong* transport_crc_out, uLong* l_crc_out, uLong* r_crc_out,
        int* checkpoint_hit_out, long long* checkpoint_bytes_out,
        uLong* checkpoint_crc_out, uLong* checkpoint_l_out, uLong* checkpoint_r_out);
void TestHarness_PokeNonzeroIntegrityState();
void TestHarness_SetIntegrityEligible(int eligible);
void TestHarness_SetCumulativeWrittenBytes(long long bytes);
void TestHarness_SetReservoirFill(int fill);
void TestHarness_CallFlushReservoir();
// The real JNI flush / clear bodies,
// the production capacity alignment, and the JNI-seam factor guard.
int   TestHarness_CallNativeFlushReservoir();
void  TestHarness_CallNativeClearBoundaryMarkers();
int   TestHarness_AlignReservoirCapacityToFrame(int capacityBytes, int bytesPerFrame);
// The in-flight cap the open stored. Native's sizing function and the open (with a
// caller-chosen in-flight figure) are reached through their JNI exports (declared below).
int   TestHarness_GetMaxInflightMs();
int   TestHarness_GetReservoirCapacityBytes();
// Calls the REAL nativeGetReservoirCapacityBytes JNI body (the ledger's sizing read).
int   TestHarness_CallNativeGetReservoirCapacityBytes();
int   TestHarness_GetBytesPerFrame();
float TestHarness_SanitizeNormalizationFactor(float factor);
int32_t TestHarness_CallBumpIntegrityGenerationOnly();
void TestHarness_CallResetIntegrityWorkerSide(int gen);
// The pure JNI export of ReservoirCapacityFor (no transport, no state). It
// takes the rate and frame size and ceils bytes-per-ms exactly as the open site does.
extern "C" jint Java_com_voxmachinaaudio_player_audio_UsbIsoJniBridge_nativeReservoirCapacityFor(
        JNIEnv* env, jclass clazz, jint sampleRateHz, jint bytesPerFrame, jint overrideBytes);
// The real open, with every argument the caller chooses (TestHarness_OpenIsoOutputOnFd fixes the in-flight figure at 100).
// The 34 parameters after JNIEnv / jclass are the Kotlin external fun's, in order (pinned by ReservoirTrueSourceGrepTest).
extern "C" jboolean Java_com_voxmachinaaudio_player_audio_UsbIsoJniBridge_nativeOpenIsoOutput(
        JNIEnv* env, jclass clazz,
        jint deviceFd, jint interfaceNumber, jint alternateSetting, jint endpointAddress,
        jint feedbackEndpointAddress, jint feedbackMaxPacketSize, jint feedbackEndpointInterval,
        jint endpointSyncType, jint maxPacketSize, jint sampleRateHz, jint channelCount, jint subslotSize,
        jint bytesPerFrame, jint endpointInterval, jint packetRateHz, jint feedbackPacketSize,
        jint clockSourceId, jint acInterfaceNumber, jint maxInflightMs, jint reservoirCapacityOverrideBytes,
        jint pipelineDomain, jint gainShiftBits, jint integrityEligible, jint integrityCheckpointInterval,
        jint postSetInterfaceDelayMs, jint setInterfaceRetryCount, jboolean forceIfaceReset,
        jint feedbackDiscoveryPermitted, jint captureInterfaceNumber, jint captureAlternateSetting,
        jint captureEndpointAddress, jint captureMaxPacketSize, jint captureBytesPerFrame,
        jint answeringPermitted);
void TestHarness_ReplicatedGenChangedReset(int gen);
void TestHarness_ReplicatedSessionOpenReset();
uLong TestHarness_GetSourceCrc();
uLong TestHarness_GetTransportCrc();
long long TestHarness_GetBytesHashed();
long long TestHarness_GetChunksHashed();
uLong TestHarness_GetCheckpointCrc();
long long TestHarness_GetCheckpointBytes();
int TestHarness_GetCheckpointGeneration();
int TestHarness_GetSnapshotGeneration();
uLong TestHarness_GetLChannelCrc();
uLong TestHarness_GetRChannelCrc();
uLong TestHarness_GetCheckpointLChannelCrc();
uLong TestHarness_GetCheckpointRChannelCrc();
long long TestHarness_GetArmWatermark();
int TestHarness_GetMonoDupeSession();
void TestHarness_SetMonoDupeSession(int on);
void TestHarness_AssembleIntegrityBuf(jlong buf[10]);
void TestHarness_WriteCheckpointSnapshotSeqlocked(uint64_t crc, long long bytes,
                                                   int do_lr, uint64_t l, uint64_t r, int gen);
void TestHarness_ReadCheckpointSnapshotSeqlocked(int64_t* out_crc, int64_t* out_bytes,
                                                  int64_t* out_l, int64_t* out_r,
                                                  int64_t* out_gen, int* out_spins);
int TestHarness_GetSeqlockMaxSpins();
void TestHarness_ForceCheckpointSeqPermanentlyOdd();

// Feedback-cadence harness accessors.
void TestHarness_SetSampleRateHz(int hz);
void TestHarness_SetFeedbackDiscoveryPermitted(int permitted);
void TestHarness_ResetFeedbackTrustState();
void TestHarness_FeedFeedbackSample(const uint8_t* buf, int len);
void TestHarness_SetFeedbackDiscoveryState(int state);
void TestHarness_SetFeedbackShift(int shift);
void TestHarness_SetDiagFeedbackWidthArrived(int width);
int TestHarness_GetFeedbackTrusted();
int TestHarness_GetFeedbackConvergenceCount();
// EMA seed readback — proves the wrong-lock EMA seed does not
// survive a re-lock on a different shift (case (xxiv)).
double TestHarness_GetFeedbackSmoothedHz();
int TestHarness_GetFeedbackDiscoveryState();
int TestHarness_GetFeedbackShift();
// Trust is a one-way latch, so there is no re-arm budget or stable-lock counter
// and no harness accessor for either.
int TestHarness_GetFeedbackAnomalyStreak();
long long TestHarness_GetDiagFeedbackAnomalies();
long long TestHarness_GetDiagFeedbackEmptyReaps();
int TestHarness_GetDiagFeedbackWidthArrived();
void TestHarness_FillDiagnosticsArray(jlong* arr, int len);

// Native pins of the feedback follower.
void TestHarness_SetBytesPerFrame(int raw);
void TestHarness_SetMaxPacketSize(int size);
void TestHarness_SetPacketPeriodHz(int hz);
int TestHarness_ComputeNextIsoPacketLength();
int TestHarness_ConfigureFeedbackDrainForSyncType(int syncType);

// Native pins for the wMaxPacketSize decode and the packet-clamp witness.
int TestHarness_GetMaxPacketSize();
int TestHarness_OpenIsoOutputOnFd(int fd, int max_packet_size, int bytes_per_frame);
const char* TestHarness_GetLastError();
long long TestHarness_GetDiagPacketClampCount();
// The DVC saturation witness (count-only detector).
long long TestHarness_GetDiagDvcClampCount();
// The harness's ApplyGain brackets the counter (save / restore): the saturated samples of the LAST harness gain call are read here, not as a counter delta.
long long TestHarness_GetLastGainDvcClamped();
}

namespace {

uLong Crc0() { return crc32(0L, Z_NULL, 0); }

// Independent (test-local) per-channel stride extraction — written separately
// from UpdateLChannelCrc/UpdateRChannelCrc so it serves as a real oracle for
// the production stride math, not a restatement of it.
uLong HandComputedChannelCrc(const std::vector<uint8_t>& stereo, int bps,
                              int numFrames, bool leftChannel) {
    uLong crc = Crc0();
    int frameBytes = 2 * bps;
    for (int i = 0; i < numFrames; i++) {
        const uint8_t* base = stereo.data() + i * frameBytes + (leftChannel ? 0 : bps);
        crc = crc32(crc, base, static_cast<uInt>(bps));
    }
    return crc;
}

// Thin wrapper giving the new multi-out-param harness call the same
// ergonomics as the struct it mirrors (IntegrityHashDelta).
struct HashDelta {
    uLong transport_crc = 0;
    uLong l_crc = 0;
    uLong r_crc = 0;
    bool checkpoint_hit = false;
    long long checkpoint_bytes = 0;
    uLong checkpoint_crc = 0;
    uLong checkpoint_l = 0;
    uLong checkpoint_r = 0;
};

HashDelta CallHashChunkWithStraddle(const uint8_t* hash_buf, int hash_bytes, int interval,
                                     long long content_before, uLong transport_crc_in,
                                     bool do_lr, uLong l_crc_in, uLong r_crc_in) {
    HashDelta d;
    int hit = 0;
    TestHarness_HashChunkWithStraddle(
        hash_buf, hash_bytes, interval, content_before, transport_crc_in,
        do_lr ? 1 : 0, l_crc_in, r_crc_in,
        &d.transport_crc, &d.l_crc, &d.r_crc,
        &hit, &d.checkpoint_bytes, &d.checkpoint_crc, &d.checkpoint_l, &d.checkpoint_r);
    d.checkpoint_hit = (hit != 0);
    return d;
}

// Padded-token descriptor for the parameterized MonoDupeInvariant1 test —
// mirrors BytePassthroughFormatter.formatWithPadding's per-token layout
// (app/src/main/java/.../audio/BytePassthroughFormatter.kt).
struct PaddedTokenSpec {
    const char* name;
    int sourceBps;
    int transportBps;
    int padBytes;       // pad bytes at the front (LSB position, MSB-justified)
    int gainShiftBits;  // NativeUsbByteSink.gainShiftBits() table value
};

// =====================================================================
// Helpers, mirror constants, fixture.
// =====================================================================

// Mirrors of the native discovery-state enum (usb_iso_transport.cpp,
// internal linkage there — this test names the harness getter's returned
// int values for readability; the getter itself proves the mapping, not
// these local names).
constexpr int kDiscoveryNotPermitted = 0;
constexpr int kDiscoveryUndiscovered = 1;
constexpr int kDiscoveryLocked       = 2;

// Encode a feedback sample the way a real DAC would, for the DecodeFeedbackSample
// rules, which decode BY ARRIVED LENGTH: 4 bytes -> 16.16 high-speed
// samples-per-microframe (rateHz = raw/2^16 x 8000); 3 bytes -> 10.14
// full-speed samples-per-frame (rateHz = raw/2^14 x 1000). Little-endian, as
// the production decode reads it.
std::vector<uint8_t> EncodeFourByteFeedback(double rateHz) {
    uint32_t raw = static_cast<uint32_t>(std::llround(rateHz * 65536.0 / 8000.0));
    return {
        static_cast<uint8_t>(raw & 0xFF),
        static_cast<uint8_t>((raw >> 8) & 0xFF),
        static_cast<uint8_t>((raw >> 16) & 0xFF),
        static_cast<uint8_t>((raw >> 24) & 0xFF),
    };
}

std::vector<uint8_t> EncodeThreeByteFeedback(double rateHz) {
    uint32_t raw = static_cast<uint32_t>(std::llround(rateHz * 16384.0 / 1000.0));
    return {
        static_cast<uint8_t>(raw & 0xFF),
        static_cast<uint8_t>((raw >> 8) & 0xFF),
        static_cast<uint8_t>((raw >> 16) & 0xFF),
    };
}

// Bracket every case (TestHarness_ApplyGain precedent, :4137-4169): fresh
// sample rate + discovery-permission + trust/discovery state before AND
// after every test, so registration order (not guaranteed across TEST/
// TEST_F macros in this file) cannot leak state between cases.
class DiscernedCadenceTest : public ::testing::Test {
protected:
    void SetUp() override {
        TestHarness_SetSampleRateHz(0);
        TestHarness_SetFeedbackDiscoveryPermitted(0);
        TestHarness_ResetFeedbackTrustState();
    }
    void TearDown() override {
        TestHarness_SetSampleRateHz(0);
        TestHarness_SetFeedbackDiscoveryPermitted(0);
        TestHarness_ResetFeedbackTrustState();
    }
};

}  // namespace

// =====================================================================
// Test 1 — stride correctness (off-by-bps guard), all three subslot widths.
// Uses DIRECT calls to the real UpdateLChannelCrc/UpdateRChannelCrc.
// =====================================================================

class StrideCorrectnessTest : public ::testing::TestWithParam<int> {};

TEST_P(StrideCorrectnessTest, LAndRPickCorrectSlotNoContamination) {
    const int bps = GetParam();
    const int numFrames = 6;
    const int frameBytes = 2 * bps;
    std::vector<uint8_t> stereo(static_cast<size_t>(numFrames * frameBytes));

    // Strongly distinguishable markers: every L byte is 0xAA, every R byte
    // is 0xBB. If the stride offset were wrong (e.g. off-by-bps, reading R
    // when asked for L), the resulting CRC would match the OTHER channel's
    // hand-computed value instead — a swap is unmistakable, not a near-miss.
    for (int i = 0; i < numFrames; i++) {
        uint8_t* frame = stereo.data() + i * frameBytes;
        for (int b = 0; b < bps; b++) frame[b] = 0xAA;
        for (int b = 0; b < bps; b++) frame[bps + b] = 0xBB;
    }

    TestHarness_SetSubslotSize(bps);
    uLong lCrc = TestHarness_UpdateLChannelCrc(Crc0(), stereo.data(), static_cast<int>(stereo.size()));
    uLong rCrc = TestHarness_UpdateRChannelCrc(Crc0(), stereo.data(), static_cast<int>(stereo.size()));

    uLong expectedL = HandComputedChannelCrc(stereo, bps, numFrames, /*leftChannel=*/true);
    uLong expectedR = HandComputedChannelCrc(stereo, bps, numFrames, /*leftChannel=*/false);

    EXPECT_EQ(lCrc, expectedL) << "bps=" << bps << " L-stride mismatch";
    EXPECT_EQ(rCrc, expectedR) << "bps=" << bps << " R-stride mismatch";
    EXPECT_NE(lCrc, rCrc) << "bps=" << bps << " L and R must diverge for distinct marker bytes";
}

TEST_P(StrideCorrectnessTest, NonMarkerSequentialBytesAlsoMatchHandComputed) {
    // Second, less-adversarial fixture: sequential distinct bytes (not a
    // uniform marker), catching any bug the marker fixture's uniformity
    // could mask (e.g. an off-by-one within a >1-byte subslot).
    const int bps = GetParam();
    const int numFrames = 5;
    const int frameBytes = 2 * bps;
    std::vector<uint8_t> stereo(static_cast<size_t>(numFrames * frameBytes));
    for (size_t i = 0; i < stereo.size(); i++) {
        stereo[i] = static_cast<uint8_t>(i * 7 + 3);  // arbitrary distinct-ish pattern
    }

    TestHarness_SetSubslotSize(bps);
    uLong lCrc = TestHarness_UpdateLChannelCrc(Crc0(), stereo.data(), static_cast<int>(stereo.size()));
    uLong rCrc = TestHarness_UpdateRChannelCrc(Crc0(), stereo.data(), static_cast<int>(stereo.size()));

    EXPECT_EQ(lCrc, HandComputedChannelCrc(stereo, bps, numFrames, true));
    EXPECT_EQ(rCrc, HandComputedChannelCrc(stereo, bps, numFrames, false));
}

INSTANTIATE_TEST_SUITE_P(SubslotWidths, StrideCorrectnessTest, ::testing::Values(2, 3, 4));

// =====================================================================
// Test 2 — general-path (non-mono-dupe) transport_crc parity,
// plus checkpoint-snapshot coverage.
// Uses TestHarness_HashChunkWithStraddle — DIRECT call to the real, pure
// HashChunkWithStraddle function. The
// worker's while loop and this gtest call the SAME code; there is no
// hand-copied replica of the straddle-split math left to drift.
// =====================================================================

TEST(StraddleSplitInvariant4, DoLrTrueOrFalseYieldsIdenticalTransportCrc) {
    const int bps = 2;
    TestHarness_SetSubslotSize(bps);
    const int numFrames = 20;
    const int frameBytes = 2 * bps;
    std::vector<uint8_t> buf(static_cast<size_t>(numFrames * frameBytes));
    for (size_t i = 0; i < buf.size(); i++) buf[i] = static_cast<uint8_t>(i * 13 + 1);

    const int interval = 24;          // straddle boundary inside this buffer
    const long long contentBefore = 8; // 8 < 24 <= 8+80 -> Case C triggers

    HashDelta general = CallHashChunkWithStraddle(
        buf.data(), static_cast<int>(buf.size()), interval, contentBefore,
        Crc0(), /*do_lr=*/false, 0, 0);

    HashDelta monoDupe = CallHashChunkWithStraddle(
        buf.data(), static_cast<int>(buf.size()), interval, contentBefore,
        Crc0(), /*do_lr=*/true, Crc0(), Crc0());

    EXPECT_EQ(general.transport_crc, monoDupe.transport_crc)
        << "transport_crc must be byte-identical regardless of do_lr — "
           "Invariant 4 (general-path regression guard)";
    // The checkpoint transport-CRC snapshot must ALSO be identical regardless
    // of do_lr — it is taken from the same transport_crc accumulation.
    ASSERT_TRUE(general.checkpoint_hit);
    ASSERT_TRUE(monoDupe.checkpoint_hit);
    EXPECT_EQ(general.checkpoint_crc, monoDupe.checkpoint_crc);
    EXPECT_EQ(general.checkpoint_bytes, monoDupe.checkpoint_bytes);
}

TEST(StraddleSplitInvariant4, NoIntervalStraightHashMatchesPlainCrc32) {
    // interval<=0 branch: no checkpoint splitting, should equal a single
    // crc32 call over the whole buffer (Case: integrity disabled path shape).
    std::vector<uint8_t> buf(50);
    for (size_t i = 0; i < buf.size(); i++) buf[i] = static_cast<uint8_t>(i * 3 + 5);

    HashDelta d = CallHashChunkWithStraddle(
        buf.data(), static_cast<int>(buf.size()), /*interval=*/0, /*content_before=*/0,
        Crc0(), /*do_lr=*/false, 0, 0);

    uLong expected = crc32(Crc0(), buf.data(), static_cast<uInt>(buf.size()));
    EXPECT_EQ(d.transport_crc, expected);
    EXPECT_FALSE(d.checkpoint_hit) << "interval<=0 must never report a checkpoint hit";
}

TEST(StraddleSplitInvariant4, StraddleFirstPartPlusRemainderEqualsWholeBufferCrc) {
    // Case C (straddle): splitting the hash into first_part + remainder via
    // two crc32 calls must equal one crc32 call over the whole buffer —
    // proves the split doesn't drop, duplicate, or reorder bytes.
    std::vector<uint8_t> buf(64);
    for (size_t i = 0; i < buf.size(); i++) buf[i] = static_cast<uint8_t>(i);

    const int interval = 40;
    const long long contentBefore = 30;  // 30 < 40 <= 30+64 -> straddle

    HashDelta d = CallHashChunkWithStraddle(
        buf.data(), static_cast<int>(buf.size()), interval, contentBefore,
        Crc0(), /*do_lr=*/false, 0, 0);

    uLong whole = crc32(Crc0(), buf.data(), static_cast<uInt>(buf.size()));
    EXPECT_EQ(d.transport_crc, whole);
    ASSERT_TRUE(d.checkpoint_hit);
    EXPECT_EQ(d.checkpoint_bytes, 40) << "checkpoint boundary must be the interval multiple crossed";
}

TEST(StraddleSplitInvariant4, MonoDupeLAndRChannelCrcsIndependentlyCorrect) {
    // Edge coverage (native half): confirm the L/R CRCs
    // returned by HashChunkWithStraddle match the hand-computed per-channel
    // CRC over the same straddled buffer — i.e. the split doesn't corrupt
    // the L/R accumulation either, only the transport accumulation was
    // checked above.
    const int bps = 4;
    TestHarness_SetSubslotSize(bps);
    const int numFrames = 10;
    const int frameBytes = 2 * bps;
    std::vector<uint8_t> buf(static_cast<size_t>(numFrames * frameBytes));
    for (size_t i = 0; i < buf.size(); i++) buf[i] = static_cast<uint8_t>(i * 5 + 2);

    const int interval = 32;
    const long long contentBefore = 16;  // straddles within this 80-byte buffer

    HashDelta d = CallHashChunkWithStraddle(
        buf.data(), static_cast<int>(buf.size()), interval, contentBefore,
        Crc0(), /*do_lr=*/true, Crc0(), Crc0());

    EXPECT_EQ(d.l_crc, HandComputedChannelCrc(buf, bps, numFrames, true));
    EXPECT_EQ(d.r_crc, HandComputedChannelCrc(buf, bps, numFrames, false));
}

// =====================================================================
// Test 2b — checkpoint-snapshot coverage. The checkpoint L/R CRC stores
// (usb_iso_transport.cpp, inside the do_lr branch of the straddle split)
// are checked directly, not only through the running-total L/R CRCs.
// These tests assert on the
// checkpoint_hit/checkpoint_crc/checkpoint_l/checkpoint_r outputs themselves.
// =====================================================================

TEST(CheckpointSnapshotCoverage, NonStraddleChunkReportsNoCheckpointHit) {
    const int bps = 2;
    TestHarness_SetSubslotSize(bps);
    std::vector<uint8_t> buf(20);
    for (size_t i = 0; i < buf.size(); i++) buf[i] = static_cast<uint8_t>(i + 1);

    // interval large enough that this chunk never reaches a boundary.
    HashDelta d = CallHashChunkWithStraddle(
        buf.data(), static_cast<int>(buf.size()), /*interval=*/1000, /*content_before=*/0,
        Crc0(), /*do_lr=*/true, Crc0(), Crc0());

    EXPECT_FALSE(d.checkpoint_hit);
    EXPECT_EQ(d.checkpoint_bytes, 0);
    EXPECT_EQ(d.checkpoint_crc, 0u);
    EXPECT_EQ(d.checkpoint_l, 0u);
    EXPECT_EQ(d.checkpoint_r, 0u);
}

TEST(CheckpointSnapshotCoverage, StraddleHitSnapshotsCrcsExactlyAtBoundaryNotAfterRemainder) {
    const int bps = 2;
    TestHarness_SetSubslotSize(bps);
    const int numFrames = 16;
    const int frameBytes = 2 * bps;
    std::vector<uint8_t> buf(static_cast<size_t>(numFrames * frameBytes));
    for (size_t i = 0; i < buf.size(); i++) buf[i] = static_cast<uint8_t>(i * 11 + 4);

    const int interval = 20;
    const long long contentBefore = 12;  // boundary at 20; buffer is 64 bytes -> straddles

    HashDelta d = CallHashChunkWithStraddle(
        buf.data(), static_cast<int>(buf.size()), interval, contentBefore,
        Crc0(), /*do_lr=*/true, Crc0(), Crc0());

    ASSERT_TRUE(d.checkpoint_hit);
    EXPECT_EQ(d.checkpoint_bytes, 20);

    // Independently recompute what the checkpoint snapshot SHOULD be: the
    // transport/L/R CRC over only the first (next_boundary - content_before)
    // bytes of the buffer — i.e. BEFORE the remainder is folded in. If the
    // production code snapshotted after folding in the remainder (or at the
    // wrong offset), this independent recomputation would diverge from
    // d.checkpoint_*.
    const int firstPart = static_cast<int>(interval - (contentBefore % interval));
    uLong expectedCheckpointTransport = crc32(Crc0(), buf.data(), static_cast<uInt>(firstPart));
    EXPECT_EQ(d.checkpoint_crc, expectedCheckpointTransport)
        << "checkpoint transport CRC must be snapshotted AT the boundary, not after the remainder";

    uLong expectedCheckpointL = TestHarness_UpdateLChannelCrc(Crc0(), buf.data(), firstPart);
    uLong expectedCheckpointR = TestHarness_UpdateRChannelCrc(Crc0(), buf.data(), firstPart);
    EXPECT_EQ(d.checkpoint_l, expectedCheckpointL)
        << "checkpoint L CRC must be snapshotted AT the boundary (FINDING-2 coverage)";
    EXPECT_EQ(d.checkpoint_r, expectedCheckpointR)
        << "checkpoint R CRC must be snapshotted AT the boundary (FINDING-2 coverage)";

    // And the checkpoint snapshot must differ from the final running total
    // whenever a non-empty remainder exists after the boundary — otherwise
    // a bug that snapshots post-remainder would go undetected by equality
    // alone (this buffer's remainder is non-empty by construction).
    EXPECT_NE(d.checkpoint_crc, d.transport_crc);
    EXPECT_NE(d.checkpoint_l, d.l_crc);
    EXPECT_NE(d.checkpoint_r, d.r_crc);
}

TEST(CheckpointSnapshotCoverage, NonMonoDupeStraddleHitLeavesCheckpointLRAtZero) {
    // do_lr == false: the checkpoint transport CRC still snapshots (general
    // path always tracks checkpoints), but checkpoint_l/checkpoint_r must
    // stay at their input default (0) — the worker only stores them when
    // do_lr is true (see usb_iso_transport.cpp checkpoint-store call site).
    const int bps = 2;
    TestHarness_SetSubslotSize(bps);
    std::vector<uint8_t> buf(64);
    for (size_t i = 0; i < buf.size(); i++) buf[i] = static_cast<uint8_t>(i);

    HashDelta d = CallHashChunkWithStraddle(
        buf.data(), static_cast<int>(buf.size()), /*interval=*/40, /*content_before=*/30,
        Crc0(), /*do_lr=*/false, 0, 0);

    ASSERT_TRUE(d.checkpoint_hit);
    EXPECT_NE(d.checkpoint_crc, 0u);
    EXPECT_EQ(d.checkpoint_l, 0u);
    EXPECT_EQ(d.checkpoint_r, 0u);
}

// =====================================================================
// Test 3 — mono-dupe stride (native half): mono-dupe post-gain stride equals the
// modeled padded per-channel reference at unity, for ALL THREE padded
// tokens (S24_IN_32, S16_IN_S24_3LE, S16_IN_4BYTE_SUBSLOT) per
// BytePassthroughFormatter.formatWithPadding's per-token layout.
// ApplyGain is called DIRECTLY (real production function); at gain==1.0f
// the gain loop's `if (g == 1.0f) continue` makes it a byte-exact no-op,
// so post-gain == pre-gain at unity.
// =====================================================================

class MonoDupeInvariant1 : public ::testing::TestWithParam<PaddedTokenSpec> {};

TEST_P(MonoDupeInvariant1, PostGainStrideMatchesModeledPaddedReferenceAtUnity) {
    const PaddedTokenSpec spec = GetParam();
    const int sourceBps = spec.sourceBps;
    const int transportBps = spec.transportBps;
    const int numFrames = 4;

    // Mono source samples (LE), arbitrary non-trivial values, sized per token.
    std::vector<std::vector<uint8_t>> monoSource(numFrames, std::vector<uint8_t>(sourceBps));
    for (int i = 0; i < numFrames; i++) {
        for (int b = 0; b < sourceBps; b++) {
            monoSource[i][b] = static_cast<uint8_t>((i + 1) * 3 + b);
        }
    }

    // Modeled padded reference per formatWithPadding's MSB-justified arm for
    // this token: padBytes zero bytes at the front, then the source bytes.
    std::vector<std::vector<uint8_t>> modeledPadded(numFrames, std::vector<uint8_t>(transportBps));
    for (int i = 0; i < numFrames; i++) {
        for (int p = 0; p < spec.padBytes; p++) modeledPadded[i][p] = 0x00;
        std::memcpy(modeledPadded[i].data() + spec.padBytes, monoSource[i].data(), sourceBps);
    }

    // Mono-dupe: build the interleaved stereo wire buffer with the SAME
    // padded bytes in both L and R (what a correct duplication must carry).
    std::vector<uint8_t> stereo(static_cast<size_t>(numFrames * 2 * transportBps));
    for (int i = 0; i < numFrames; i++) {
        uint8_t* frame = stereo.data() + i * 2 * transportBps;
        std::memcpy(frame, modeledPadded[i].data(), transportBps);                 // L
        std::memcpy(frame + transportBps, modeledPadded[i].data(), transportBps);  // R
    }
    std::vector<uint8_t> preGainSnapshot = stereo;

    // DIRECT: real ApplyGain(), unity gain, gainShiftBits per token's table value.
    TestHarness_ApplyGain(/*subslotSize=*/transportBps, /*gainShiftBits=*/spec.gainShiftBits,
                          /*gainLeft=*/1.0f, /*gainRight=*/1.0f,
                          /*channelCount=*/2, /*bytesPerFrame=*/2 * transportBps,
                          /*ditherSeed=*/0, stereo.data(), static_cast<int>(stereo.size()));

    ASSERT_EQ(stereo, preGainSnapshot)
        << spec.name << ": unity gain must be a byte-exact no-op (g==1.0f short-circuit)";

    TestHarness_SetSubslotSize(transportBps);
    uLong lCrc = TestHarness_UpdateLChannelCrc(Crc0(), stereo.data(), static_cast<int>(stereo.size()));
    uLong rCrc = TestHarness_UpdateRChannelCrc(Crc0(), stereo.data(), static_cast<int>(stereo.size()));

    // Independent CRC over the modeled padded reference, computed without
    // going through the production stride helper at all.
    uLong expected = Crc0();
    for (int i = 0; i < numFrames; i++) {
        expected = crc32(expected, modeledPadded[i].data(), static_cast<uInt>(transportBps));
    }

    EXPECT_EQ(lCrc, expected) << spec.name << ": post-gain L stride must equal modeled padded reference at unity";
    EXPECT_EQ(rCrc, expected) << spec.name << ": post-gain R stride must equal modeled padded reference at unity";
    EXPECT_EQ(lCrc, rCrc) << spec.name << ": mono-dupe: L and R must be identical for a correct duplication";
}

INSTANTIATE_TEST_SUITE_P(
    PaddedTokens, MonoDupeInvariant1,
    ::testing::Values(
        // WL-FC1/WL-FC1b Case A/B: [0x00, b0, b1, b2].
        PaddedTokenSpec{"S24_IN_32", /*sourceBps=*/3, /*transportBps=*/4, /*padBytes=*/1, /*gainShiftBits=*/8},
        // WL-FC2 Case C: [0x00, b0, b1].
        PaddedTokenSpec{"S16_IN_S24_3LE", /*sourceBps=*/2, /*transportBps=*/3, /*padBytes=*/1, /*gainShiftBits=*/8},
        // WL-FC2 Case D: [0x00, 0x00, b0, b1].
        PaddedTokenSpec{"S16_IN_4BYTE_SUBSLOT", /*sourceBps=*/2, /*transportBps=*/4, /*padBytes=*/2, /*gainShiftBits=*/16}),
    [](const ::testing::TestParamInfo<PaddedTokenSpec>& info) { return std::string(info.param.name); });

// =====================================================================
// Test 3b — the post-gain tap proof. MonoDupeInvariant1 at unity gain
// CANNOT distinguish a post-gain tap from a pre-gain one (unity is a
// byte-exact no-op for both). This test drives ASYMMETRIC, UNEQUAL,
// non-unity gains on a mono-dupe (L==R pre-gain) buffer and confirms the
// post-gain L and R strides now DIVERGE — proving the tap genuinely reads
// post-gain dithered bytes. This is the exact scenario the post-gain L/R tap
// exists to serve; a pre-gain tap would have reported L==R here too, masking a real per-channel
// gain divergence.
// =====================================================================

TEST(PostGainTapProof, AsymmetricUnequalGainOnMonoDupeMakesLAndRDivergePostGain) {
    const int transportBps = 4;  // S24_IN_32, padBytes=1, gainShiftBits=8
    const int numFrames = 6;

    std::vector<uint8_t> stereo(static_cast<size_t>(numFrames * 2 * transportBps));
    for (int i = 0; i < numFrames; i++) {
        uint8_t* frame = stereo.data() + i * 2 * transportBps;
        // Modeled padded mono sample: [0x00, b0, b1, b2].
        uint8_t padded[4] = {0x00,
                              static_cast<uint8_t>(0x10 + i),
                              static_cast<uint8_t>(0x20 + i),
                              static_cast<uint8_t>(0x30 + i)};
        std::memcpy(frame, padded, transportBps);                 // L
        std::memcpy(frame + transportBps, padded, transportBps);  // R
    }
    std::vector<uint8_t> preGainSnapshot = stereo;

    // Asymmetric, unequal, non-unity gains — the scenario that short-circuits
    // at unity and was therefore untested by MonoDupeInvariant1 alone.
    TestHarness_ApplyGain(/*subslotSize=*/transportBps, /*gainShiftBits=*/8,
                          /*gainLeft=*/0.9f, /*gainRight=*/0.95f,
                          /*channelCount=*/2, /*bytesPerFrame=*/2 * transportBps,
                          /*ditherSeed=*/12345ULL, stereo.data(), static_cast<int>(stereo.size()));

    EXPECT_NE(stereo, preGainSnapshot)
        << "non-unity gain must actually mutate the buffer (sanity: dither/gain path fired)";

    TestHarness_SetSubslotSize(transportBps);
    uLong lCrc = TestHarness_UpdateLChannelCrc(Crc0(), stereo.data(), static_cast<int>(stereo.size()));
    uLong rCrc = TestHarness_UpdateRChannelCrc(Crc0(), stereo.data(), static_cast<int>(stereo.size()));

    EXPECT_NE(lCrc, rCrc)
        << "post-gain L and R strides must DIVERGE under asymmetric gain — proves the "
           "witness tap reads post-gain bytes, not a pre-gain (channel-blind) snapshot";

    // Direct byte-level confirmation as well (not just CRC divergence): the
    // gain-shifted effective sample bytes at offsets 1-3 of each L/R frame
    // half must differ between L and R (byte 0 stays the zero pad in both).
    bool sawByteDivergence = false;
    for (int i = 0; i < numFrames; i++) {
        const uint8_t* frame = stereo.data() + i * 2 * transportBps;
        const uint8_t* l = frame;
        const uint8_t* r = frame + transportBps;
        EXPECT_EQ(l[0], 0x00) << "L zero-pad byte must remain 0x00 after gain (MSB-justified repack)";
        EXPECT_EQ(r[0], 0x00) << "R zero-pad byte must remain 0x00 after gain (MSB-justified repack)";
        if (std::memcmp(l + 1, r + 1, transportBps - 1) != 0) sawByteDivergence = true;
    }
    EXPECT_TRUE(sawByteDivergence) << "expected at least one frame with L != R post-gain bytes";
}

// =====================================================================
// Test 4 — reset coherence: TWO entry-points by writer context.
// Pacing sites 1 (FlushReservoir) and 2 (BumpIntegrityGenerationOnly) call
// ZeroRunningIntegrityCrcs() — running accumulators ONLY, the checkpoint snapshot
// is NEVER touched (proving pacing cannot race the snapshot). Worker sites 3 (gen_changed
// re-reset) and 4 (nativeOpenIsoOutput post-join) call ResetIntegrityWorkerSide() — the
// SOLE snapshot-zeroing path, via the seqlocked writer. These tests assert the split
// directly: pacing = snapshot untouched, worker = snapshot stamped/zeroed. Sites 3/4
// reproduce only their site-specific guard/extras (inline in a live-thread loop / behind a
// live-device JNI entry, not independently unit-callable); the zeroing itself is DIRECT.
// =====================================================================

class ResetCoherenceTest : public ::testing::Test {
protected:
    void SetUp() override {
        TestHarness_SetIntegrityEligible(1);
        TestHarness_PokeNonzeroIntegrityState();
    }
};

TEST_F(ResetCoherenceTest, FlushReservoirZeroesRunningCrcsOnlyNotTheCheckpointSnapshot) {
    TestHarness_SetCumulativeWrittenBytes(12345);
    TestHarness_SetReservoirFill(0);
    int snapshotGenBefore = TestHarness_GetSnapshotGeneration();

    TestHarness_CallFlushReservoir();  // DIRECT — real FlushReservoir()

    EXPECT_EQ(TestHarness_GetSourceCrc(), Crc0());
    EXPECT_EQ(TestHarness_GetTransportCrc(), Crc0());
    EXPECT_EQ(TestHarness_GetBytesHashed(), 0);
    EXPECT_EQ(TestHarness_GetChunksHashed(), 0);
    // FlushReservoir is a PACING-thread reset site — it must
    // NOT touch the checkpoint snapshot (crc/bytes/l/r/generation) AT ALL.
    // Only the worker's ResetIntegrityWorkerSide may zero the snapshot
    // (single-writer invariant). The snapshot fields (poked non-zero by
    // SetUp's PokeNonzeroIntegrityState) must survive this call UNCHANGED.
    EXPECT_NE(TestHarness_GetCheckpointCrc(), Crc0())
        << "pacing-thread reset must NOT zero the checkpoint snapshot — only "
           "the worker's ResetIntegrityWorkerSide may (single-writer invariant)";
    EXPECT_EQ(TestHarness_GetCheckpointBytes(), 555);
    EXPECT_EQ(TestHarness_GetCheckpointLChannelCrc(), static_cast<uLong>(0x66666666UL));
    EXPECT_EQ(TestHarness_GetCheckpointRChannelCrc(), static_cast<uLong>(0x77777777UL));
    EXPECT_EQ(TestHarness_GetSnapshotGeneration(), snapshotGenBefore)
        << "the snapshot generation (buf index 9) must be untouched by a pacing-thread reset";
    // FlushReservoir re-arms the watermark to the rebased cumulative-written
    // position — NOT to zero — and re-bases the ONE true drain cursor to the same
    // position (fill is 0, so written == drained). The
    // drained readback is g_cumulative_drained_bytes, the only drain cursor.
    // Asserted precisely, not blanket-zeroed.
    EXPECT_EQ(TestHarness_GetArmWatermark(), 12345);
    EXPECT_EQ(TestHarness_GetCumulativeDrainedBytes(), 12345);
}

// TA1 (what tested): with the reservoir at written 2000 / fill 500 / true drain cursor 1500, the real
//   BumpIntegrityGenerationOnly runs; the live generation advances by one, the running CRCs and hashed counters
//   zero, the watermark becomes 2000 (written, in real drain units), the true drain cursor stays 1500, and the
//   checkpoint snapshot (crc/bytes/l/r/generation) is untouched.
// TA2 (user-observable): after a gapless track change the old track's last bytes are not counted into the new
//   track's integrity evidence, so the Sealed Witness reads VERIFIED across the change instead of a false
//   MISMATCH; the readout never shows a snapshot torn by a pacing-thread write.
// TA3 (semantics): queue.TR6(c) (watermark = written, no second
//   cursor); one drain cursor and coherent coordinates; single-writer snapshot
//   (pacing sites never touch the snapshot). The drain cursor is stored as
//   written - fill; the assertion on that cursor reads
//   TestHarness_GetCumulativeDrainedBytes.
TEST_F(ResetCoherenceTest, BumpIntegrityGenerationOnlyZeroesCrcAndCheckpointState) {
    TestHarness_SetCumulativeWrittenBytes(2000);
    TestHarness_SetReservoirFill(500);
    TestHarness_SetCumulativeDrainedBytes(1500);  // written - fill: the reservoir invariant
    int startGen = TestHarness_GetCheckpointGeneration();
    int snapshotGenBefore = TestHarness_GetSnapshotGeneration();

    int32_t newGen = TestHarness_CallBumpIntegrityGenerationOnly();  // DIRECT

    EXPECT_EQ(newGen, startGen + 1);
    EXPECT_EQ(TestHarness_GetCheckpointGeneration(), startGen + 1);
    EXPECT_EQ(TestHarness_GetSourceCrc(), Crc0());
    EXPECT_EQ(TestHarness_GetTransportCrc(), Crc0());
    EXPECT_EQ(TestHarness_GetBytesHashed(), 0);
    EXPECT_EQ(TestHarness_GetChunksHashed(), 0);
    // queue.TR6(c): the watermark is stored in
    // real drain units, = cumulative written (2000), NOT written + fill (2500): the
    // reservoir's 500 resident bytes lie below it (old track), every later append at
    // or above it. The bump moves no drain cursor (there is only one, the true one).
    EXPECT_EQ(TestHarness_GetArmWatermark(), 2000);
    EXPECT_EQ(TestHarness_GetCumulativeDrainedBytes(), 1500) << "the bump must not move the true drain cursor";
    // This pacing-thread site (BumpIntegrityGenerationOnly)
    // bumps ONLY the LIVE generation — it must NOT touch the checkpoint
    // snapshot (crc/bytes/l/r/generation) AT ALL. This is the single-writer
    // invariant made testable: the snapshot fields (poked non-zero by
    // SetUp's PokeNonzeroIntegrityState) must survive this call UNCHANGED.
    EXPECT_NE(TestHarness_GetCheckpointCrc(), Crc0())
        << "pacing-thread reset must NOT zero the checkpoint snapshot — only "
           "the worker's ResetIntegrityWorkerSide may (single-writer invariant)";
    EXPECT_EQ(TestHarness_GetCheckpointBytes(), 555);
    EXPECT_EQ(TestHarness_GetCheckpointLChannelCrc(), static_cast<uLong>(0x66666666UL));
    EXPECT_EQ(TestHarness_GetCheckpointRChannelCrc(), static_cast<uLong>(0x77777777UL));
    EXPECT_EQ(TestHarness_GetSnapshotGeneration(), snapshotGenBefore)
        << "the snapshot generation (buf index 9) must be untouched by a pacing-thread reset";
}

// TA1 (what tested): the real worker-side reset, called as the gen_changed branch calls it with generation 42,
//   zeroes the running CRCs, counters and the checkpoint snapshot, stamps the snapshot generation to 42, and
//   leaves the watermark and the live generation as they were.
// TA2 (user-observable): after a seek or gapless bump the readout shows no integrity figure until the new
//   generation's first checkpoint, rather than pairing the new generation with stale bytes (no false MISMATCH).
// TA3 (semantics): the worker is the sole snapshot-zeroing writer (seqlocked); queue.TR6(c) (the gen_changed
//   re-reset erases the one transient misclassification of the chunk in flight; the watermark is not touched
//   by this site).
TEST_F(ResetCoherenceTest, GenChangedReplicatedResetZeroesSnapshotAndStampsItsGeneration) {
    long long armBefore = TestHarness_GetArmWatermark();
    int liveGenBefore = TestHarness_GetCheckpointGeneration();
    const int newGen = 42;  // arbitrary, distinct from any sentinel poked above

    TestHarness_ReplicatedGenChangedReset(newGen);  // guard REPLICATED, reset DIRECT

    EXPECT_EQ(TestHarness_GetSourceCrc(), Crc0());
    EXPECT_EQ(TestHarness_GetTransportCrc(), Crc0());
    EXPECT_EQ(TestHarness_GetBytesHashed(), 0);
    EXPECT_EQ(TestHarness_GetChunksHashed(), 0);
    EXPECT_EQ(TestHarness_GetCheckpointCrc(), Crc0());
    EXPECT_EQ(TestHarness_GetCheckpointBytes(), 0);
    EXPECT_EQ(TestHarness_GetLChannelCrc(), Crc0());
    EXPECT_EQ(TestHarness_GetRChannelCrc(), Crc0());
    EXPECT_EQ(TestHarness_GetCheckpointLChannelCrc(), Crc0());
    EXPECT_EQ(TestHarness_GetCheckpointRChannelCrc(), Crc0());
    // The real site does NOT touch the watermark — only undoes stale-chunk CRC
    // contamination and re-zeroes the snapshot.
    EXPECT_EQ(TestHarness_GetArmWatermark(), armBefore);
    // The LIVE generation (buf index 6) is untouched by this worker-context
    // site — only the pacing-thread sites bump it.
    EXPECT_EQ(TestHarness_GetCheckpointGeneration(), liveGenBefore);
    // The load-bearing assertion: the SNAPSHOT
    // generation (buf index 9) is stamped to the gen this call was given,
    // seqlocked alongside the zeroed bytes/crc/l/r — the fix for the
    // false-MISMATCH-on-seek tear. A reader can never see this new
    // generation paired with anything but bytes==0 (declined by
    // buildIntegrity's existing null guard) until the worker's next real
    // checkpoint fires at this same generation.
    EXPECT_EQ(TestHarness_GetSnapshotGeneration(), newGen);
}

TEST_F(ResetCoherenceTest, GenChangedReplicatedResetIsNoOpWhenNotEligible) {
    // Regression guard for a dropped guard:
    // when g_integrity_eligible is false, the real site does NOT zero
    // anything (the `if (g_integrity_eligible)` guard must still gate the
    // call).
    TestHarness_SetIntegrityEligible(0);
    TestHarness_PokeNonzeroIntegrityState();  // re-poke non-zero sentinels
    int snapshotGenBefore = TestHarness_GetSnapshotGeneration();

    TestHarness_ReplicatedGenChangedReset(99);

    EXPECT_NE(TestHarness_GetSourceCrc(), Crc0());
    EXPECT_NE(TestHarness_GetTransportCrc(), Crc0());
    EXPECT_NE(TestHarness_GetLChannelCrc(), Crc0());
    EXPECT_NE(TestHarness_GetRChannelCrc(), Crc0());
    EXPECT_EQ(TestHarness_GetSnapshotGeneration(), snapshotGenBefore)
        << "not-eligible guard must also prevent the snapshot-generation stamp";
}

// TA1 (what tested): the session-open integrity reset, run as nativeOpenIsoOutput runs it, zeroes the running
//   CRCs, counters, the checkpoint snapshot and both generations, disarms the watermark to -1, and clears the
//   mono-dupe session flag.
// TA2 (user-observable): a new session starts with no integrity evidence from the previous one, and a prior
//   mono-dupe session never colours the next session's readout.
// TA3 (semantics): queue.TR6(c); one drain cursor (its open reset is ResetTransportLocked, not this integrity
//   reset); the snapshot generation is stamped to 0 with the live one.
TEST_F(ResetCoherenceTest, SessionOpenReplicatedResetZeroesEverythingIncludingMonoDupeFlag) {
    TestHarness_SetMonoDupeSession(1);

    TestHarness_ReplicatedSessionOpenReset();  // extras REPLICATED, reset DIRECT

    EXPECT_EQ(TestHarness_GetSourceCrc(), Crc0());
    EXPECT_EQ(TestHarness_GetTransportCrc(), Crc0());
    EXPECT_EQ(TestHarness_GetBytesHashed(), 0);
    EXPECT_EQ(TestHarness_GetChunksHashed(), 0);
    EXPECT_EQ(TestHarness_GetArmWatermark(), -1);
    // The true cursor's open reset is ResetTransportLocked, which this replicated integrity-reset
    // site does not call.
    EXPECT_EQ(TestHarness_GetCheckpointCrc(), Crc0());
    EXPECT_EQ(TestHarness_GetCheckpointBytes(), 0);
    EXPECT_EQ(TestHarness_GetCheckpointGeneration(), 0);
    EXPECT_EQ(TestHarness_GetSnapshotGeneration(), 0)
        << "nativeOpenIsoOutput's session-open reset stamps the snapshot generation to 0, "
           "matching the live generation it also zeroes";
    EXPECT_EQ(TestHarness_GetLChannelCrc(), Crc0());
    EXPECT_EQ(TestHarness_GetRChannelCrc(), Crc0());
    EXPECT_EQ(TestHarness_GetCheckpointLChannelCrc(), Crc0());
    EXPECT_EQ(TestHarness_GetCheckpointRChannelCrc(), Crc0());
    // Load-bearing: prevents a prior mono-dupe session from
    // bleeding into a subsequent non-mono-dupe session.
    EXPECT_EQ(TestHarness_GetMonoDupeSession(), 0);
}

// =====================================================================
// Test 5 — buf[10] index-mapping pin. Uses
// DIRECT calls to the real AssembleIntegrityBuf() (the same function
// nativeGetIntegrityCrcs calls) via TestHarness_AssembleIntegrityBuf — no
// hand-copied replica of the buf[0..9] index mapping to drift. Pokes
// distinct, individually-recognizable sentinel values into every one of the
// ten underlying globals (TestHarness_PokeNonzeroIntegrityState — each field
// gets its own unique marker) and asserts each buf[i] lands on the SAME
// field's sentinel, not a neighbor's — a transposition (e.g. buf[7]/buf[8]
// swapped, or buf[6]/buf[9] — live vs snapshot generation — swapped) would
// be unmistakable, not a near-miss. The buf[6]/buf[9] pin is the
// load-bearing addition: these two generations must never be
// confused at any call site, and this test proves AssembleIntegrityBuf
// itself keeps them apart.
// =====================================================================

TEST(IntegrityBufIndexMapping, AllTenIndicesMapToTheirOwnGlobalNotASwappedNeighbor) {
    TestHarness_SetIntegrityEligible(1);
    TestHarness_PokeNonzeroIntegrityState();

    jlong buf[10] = {0, 0, 0, 0, 0, 0, 0, 0, 0, 0};
    TestHarness_AssembleIntegrityBuf(buf);

    EXPECT_EQ(buf[0], static_cast<jlong>(0x11111111UL)) << "buf[0] must be source_crc";
    EXPECT_EQ(buf[1], static_cast<jlong>(0x22222222UL)) << "buf[1] must be transport_crc";
    EXPECT_EQ(buf[2], 999) << "buf[2] must be bytes_hashed";
    EXPECT_EQ(buf[3], 7) << "buf[3] must be chunks_hashed";
    EXPECT_EQ(buf[4], static_cast<jlong>(0x33333333UL)) << "buf[4] must be checkpoint_crc";
    EXPECT_EQ(buf[5], 555) << "buf[5] must be checkpoint_bytes";
    EXPECT_EQ(buf[6], 3) << "buf[6] must be the LIVE generation, not the snapshot generation";
    // The load-bearing pin: buf[7] is L, buf[8] is R — NOT swapped. L and R
    // sentinels (0x66666666 / 0x77777777) are individually distinguishable,
    // so a transposition here fails loudly rather than passing by symmetry.
    EXPECT_EQ(buf[7], static_cast<jlong>(0x66666666UL))
        << "buf[7] must be checkpoint L-channel CRC, not R (index-swap regression guard)";
    EXPECT_EQ(buf[8], static_cast<jlong>(0x77777777UL))
        << "buf[8] must be checkpoint R-channel CRC, not L (index-swap regression guard)";
    // buf[9] is the SNAPSHOT generation (66), distinct from
    // buf[6]'s live generation (3) — the two are never confused. A build that
    // accidentally read the live generation into buf[9] (or vice versa)
    // fails this assertion loudly, not by a near-miss.
    EXPECT_EQ(buf[9], 66) << "buf[9] must be the checkpoint's OWN snapshot generation, "
                             "NOT the live generation (buf[6]) — HAZARD A regression guard";
}

// =====================================================================
// Test 6 — bps>4 guard. Drives
// UpdateLChannelCrc/UpdateRChannelCrc via a corrupted/future g_subslot_size
// (5 — one past the largest real format, S32_LE at bps=4) and asserts the
// guard (usb_iso_transport.cpp: `if (bps <= 0 || bps > 4) return crc_in;`)
// returns the INPUT crc unchanged — a graceful no-op — rather than writing
// past the fixed 4-byte `scratch` stack buffer (which would be a stack
// buffer overflow under a corrupted/future bps, the defect this guard
// exists to prevent). Also covers the symmetric bps<=0 branch (0 and a
// negative sentinel) since the guard is a single compound condition.
// =====================================================================

TEST(BpsGuard, BpsGreaterThanFourIsGracefulNoOpForBothChannels) {
    TestHarness_SetSubslotSize(5);  // one past the largest real format (bps=4)
    std::vector<uint8_t> buf(40, 0xCD);  // content is irrelevant — guard must fire first
    const uLong crcIn = 0xDEADBEEFUL;

    EXPECT_EQ(TestHarness_UpdateLChannelCrc(crcIn, buf.data(), static_cast<int>(buf.size())), crcIn)
        << "bps=5 must be a graceful no-op (input CRC echoed back), not a stack write past scratch[4]";
    EXPECT_EQ(TestHarness_UpdateRChannelCrc(crcIn, buf.data(), static_cast<int>(buf.size())), crcIn)
        << "bps=5 must be a graceful no-op (input CRC echoed back), not a stack write past scratch[4]";
}

TEST(BpsGuard, BpsZeroOrNegativeIsAlsoGracefulNoOp) {
    std::vector<uint8_t> buf(40, 0xCD);
    const uLong crcIn = 0xC0FFEEUL;

    TestHarness_SetSubslotSize(0);
    EXPECT_EQ(TestHarness_UpdateLChannelCrc(crcIn, buf.data(), static_cast<int>(buf.size())), crcIn);
    EXPECT_EQ(TestHarness_UpdateRChannelCrc(crcIn, buf.data(), static_cast<int>(buf.size())), crcIn);

    TestHarness_SetSubslotSize(-1);
    EXPECT_EQ(TestHarness_UpdateLChannelCrc(crcIn, buf.data(), static_cast<int>(buf.size())), crcIn);
    EXPECT_EQ(TestHarness_UpdateRChannelCrc(crcIn, buf.data(), static_cast<int>(buf.size())), crcIn);
}

// =====================================================================
// Test 7 — seqlock concurrency proof over
// the 5-TUPLE (crc, bytes, l, r, generation). A background thread hammers
// TestHarness_WriteCheckpointSnapshotSeqlocked (DIRECT call to the real
// WriteCheckpointSnapshotSeqlocked — the same function TransportWorkerThread's
// checkpoint_hit block calls) with a rapid sequence of "generations," each
// generation's five values internally self-consistent (bytes = crc+1,
// l = crc+2, r = crc+3, gen = crc/4, all derived from a single monotonically
// increasing crc). The main thread concurrently calls
// TestHarness_ReadCheckpointSnapshotSeqlocked (the SAME reader
// AssembleIntegrityBuf calls) in a tight loop and classifies every read by
// its reported spin count:
//   - RESOLVED (spins < the bound): the seqlock's retry loop converged on a
//     stable, single-checkpoint-instant snapshot on its own — this MUST be
//     internally consistent as a coherent 5-tuple, zero tolerance. A failure
//     here is a genuine seqlock defect — specifically:
//     the generation must never be observed paired with bytes from a
//     DIFFERENT checkpoint instant.
//   - EXHAUSTED (spins == the bound): the writer was caught mid-critical-
//     section for longer than the retry budget — the documented, accepted
//     DECLINE fallback: bytes is UNCONDITIONALLY
//     forced to 0, never a torn nonzero read.
// This is a fair proof: it does not demand the impossible (a busy-spin
// bound providing a hard guarantee against unbounded writer-side
// scheduler preemption, which no bounded retry can provide on any platform)
// while still proving the seqlock's actual closure of the store-adjacency
// tear (five-wide) on every read it is able to resolve within its own
// stated budget, and the decline contract on every read it cannot.
// =====================================================================

// TA1 (what tested): while a writer thread stamps 3000 self-consistent five-tuples through the real
//   WriteCheckpointSnapshotSeqlocked, a reader thread calls the real ReadCheckpointSnapshotSeqlocked in a loop;
//   every read must be a coherent tuple of this test's encoding or the bytes==0 decline, and the decline rate
//   must stay under 1%.
// TA2 (user-observable): the integrity readout the listener sees never pairs a seek's new generation with the
//   bytes of a different checkpoint, so a seek never shows a false MISMATCH; a stalled writer shows nothing
//   rather than a wrong figure.
// TA3 (semantics): seqlock; decline = bytes forced to 0.
//   The snapshot is process-global, and the reader could resolve, before the writer's
//   first write, the sentinel state IntegrityBufIndexMapping leaves (bytes=555, gen=66, via
//   TestHarness_PokeNonzeroIntegrityState); that is a clean seqlock read, but
//   outside this test's encoding, so it would be counted torn (isolation starts from
//   zeros, which read as a decline). The test seeds the
//   snapshot in its own encoding before the threads start; the torn assertion still
//   fails on any real tear (a mixed-instant tuple matches neither encoding nor bytes==0).
TEST(SeqlockConcurrency, ResolvedReadsAreAlwaysCoherentFiveTuplesExhaustedReadsForceBytesZero) {
    // Realistic-cadence writer: real checkpoint writes fire once per
    // reservoir-chunk boundary (milliseconds apart), each write itself only
    // a handful of relaxed-atomic stores (nanoseconds) — the production
    // retry bound is sized for that ratio (writer mostly idle between
    // writes; a diagnostics reader's few-nanosecond read window is the only
    // thing that ever actually contends), not for a zero-gap write hammer.
    //
    // Classification note: a read's OWN spin count is an internal retry
    // detail, not part of the reader-visible contract — a read that happens
    // to converge on its LAST permitted try (spins == the bound) is still a
    // genuine RESOLVED (self-consistent) read, indistinguishable from one
    // that converged on try 1. So this test classifies every read by VALUE,
    // not by spin count: every read must be either (a) a coherent
    // self-consistent 5-tuple (bytes=crc+1, l=crc+2, r=crc+3, gen=crc/4 — the
    // writer's synthetic per-generation encoding), or (b) the decline signal
    // (bytes forced to exactly 0 — this writer never legitimately writes
    // bytes=0, so any bytes==0 observed here IS the decline path firing).
    // Anything else is a genuine torn read — a seqlock defect.
    // Seed in this test's own encoding before the threads start (TA3).
    TestHarness_WriteCheckpointSnapshotSeqlocked(
        0, 1, /*do_lr=*/1, 2, 3, 0);
    constexpr int kGenerations = 3000;
    std::atomic<bool> writerDone{false};
    std::atomic<int> tornReads{0};
    std::atomic<int> consistentReads{0};
    std::atomic<int> declinedReads{0};
    std::atomic<int> totalReads{0};

    std::thread writer([&] {
        // Mirror production: TransportWorkerThread boosts itself to
        // nice(-19) (THREAD_PRIORITY_URGENT_AUDIO-equivalent) precisely so
        // its checkpoint-store critical section is rarely starved of CPU —
        // the property the bounded retry is sized against. Best-effort.
        setpriority(PRIO_PROCESS, static_cast<id_t>(syscall(SYS_gettid)), -19);
        for (int gen = 0; gen < kGenerations; gen++) {
            uint64_t crc = static_cast<uint64_t>(gen) * 4;
            TestHarness_WriteCheckpointSnapshotSeqlocked(
                crc, static_cast<long long>(crc + 1), /*do_lr=*/1, crc + 2, crc + 3, gen);
            std::this_thread::sleep_for(std::chrono::microseconds(50));
        }
        writerDone.store(true, std::memory_order_release);
    });

    std::thread reader([&] {
        while (!writerDone.load(std::memory_order_acquire)) {
            int64_t crcVal = 0, bytesVal = 0, lVal = 0, rVal = 0, genVal = 0;
            int spins = 0;
            TestHarness_ReadCheckpointSnapshotSeqlocked(&crcVal, &bytesVal, &lVal, &rVal, &genVal, &spins);
            totalReads.fetch_add(1, std::memory_order_relaxed);
            uint64_t crc = static_cast<uint64_t>(crcVal);
            // The load-bearing check: gen must ALSO match the same
            // checkpoint instant as crc/bytes/l/r — not just the quartet.
            bool consistent = (bytesVal == static_cast<int64_t>(crc + 1)) &&
                               (lVal == static_cast<int64_t>(crc + 2)) &&
                               (rVal == static_cast<int64_t>(crc + 3)) &&
                               (genVal == static_cast<int64_t>(crc / 4));
            if (consistent) {
                consistentReads.fetch_add(1, std::memory_order_relaxed);
            } else if (bytesVal == 0) {
                // This writer never legitimately
                // writes bytes=0, so this IS the decline signal firing.
                declinedReads.fetch_add(1, std::memory_order_relaxed);
            } else {
                tornReads.fetch_add(1, std::memory_order_relaxed);
            }
        }
    });

    writer.join();
    reader.join();

    EXPECT_GT(totalReads.load(), 0) << "sanity: reader thread must have actually read something";
    EXPECT_GT(consistentReads.load(), 0)
        << "sanity: the vast majority of reads must be self-consistent "
           "(the seqlock's whole reason for existing) — if this is 0, the test setup "
           "itself is wrong, not the seqlock";

    // The load-bearing assertion: every read must be either self-consistent
    // (a genuine coherent 5-tuple) or the decline signal (bytes==0) — NEVER
    // anything else. In particular, never a generation paired with bytes
    // from a different checkpoint instant. This is airtight regardless of
    // scheduler jitter or exactly how many spins a read took — it is exactly
    // the property WriteCheckpointSnapshotSeqlocked / ReadCheckpointSnapshot-
    // Seqlocked exist to guarantee, and the exact mechanism
    // the false-MISMATCH-on-seek bug exploited.
    EXPECT_EQ(tornReads.load(), 0)
        << "every read must be either a coherent self-consistent 5-tuple or the "
           "decline signal (bytes==0) — " << tornReads.load() << " out of " << totalReads.load()
        << " reads were neither; this is a genuine seqlock (or decline) defect";

    // The decline path exists for pathological writer stalls and is expected
    // to be RARE under the realistic (sleep-gapped, boosted-priority) cadence
    // this test drives — not the common case. A high decline rate would
    // indicate the bound is mis-sized for real production timing, worth
    // escalating even though not a hard failure.
    if (declinedReads.load() > 0) {
        double declineRate =
            static_cast<double>(declinedReads.load()) / static_cast<double>(totalReads.load());
        EXPECT_LT(declineRate, 0.01)
            << "decline rate " << declineRate << " is unexpectedly high ("
            << declinedReads.load() << "/" << totalReads.load() << ") for the realistic "
               "(sleep-gapped) write cadence this test drives — worth escalating.";
    }
}

// =====================================================================
// Test 8 — the CORE invariant this test exists to
// prove, stated directly rather than as a byproduct of Test 7's synthetic
// generation encoding. A writer thread ALTERNATES between real checkpoint
// writes (WriteCheckpointSnapshotSeqlocked, mirroring checkpoint_hit) and
// worker-side RESETS (TestHarness_CallResetIntegrityWorkerSide, the DIRECT,
// unmodified ResetIntegrityWorkerSide — mirroring the gen_changed re-reset a
// real seek triggers), while a reader thread concurrently reads. Every
// RESOLVED read must be either:
//   (a) a genuine reset snapshot (bytes == 0 exactly), or
//   (b) a genuine checkpoint write, self-consistent per this test's own
//       synthetic encoding (bytes=crc+1, l=crc+2, r=crc+3, gen=crc/4) —
// and NEVER anything else — in particular NEVER a fresh/reset generation
// paired with a stale nonzero bytes value from a DIFFERENT checkpoint
// instant (the exact false-MISMATCH-on-seek mechanism).
// =====================================================================

// TA1 (what tested): a writer alternating real checkpoint writes with the real ResetIntegrityWorkerSide races
//   a reader; every read resolved within the spin bound must be a reset snapshot (bytes==0) or a coherent
//   tuple of this test's encoding.
// TA2 (user-observable): after a seek, the readout never shows the new generation with the old checkpoint's
//   bytes (no false MISMATCH on seek).
// TA3 (semantics): the generation is inside the seqlock. ORDER HAZARD:
//   same as the Test 7 block above, leftover process-global snapshot from an earlier test read before the
//   writer's first write. The seed makes it independent of leftover sentinel
//   snapshots from earlier tests (TestHarness_PokeNonzeroIntegrityState); it does not survive a run after
//   SeqlockDecline (Test 9), which leaves the sequence counter odd, so it relies on definition order
//   relative to Test 9.
TEST(SeqlockConcurrency, ResetViaWorkerPathNeverYieldsNewGenerationPairedWithStaleBytes) {
    // Seed in this test's own encoding before the threads start (TA3).
    TestHarness_WriteCheckpointSnapshotSeqlocked(
        0, 1, /*do_lr=*/1, 2, 3, 0);
    constexpr int kIterations = 3000;
    std::atomic<bool> writerDone{false};
    std::atomic<int> resolvedReads{0};
    std::atomic<int> resolvedTorn{0};
    const int maxSpins = TestHarness_GetSeqlockMaxSpins();

    std::thread writer([&] {
        setpriority(PRIO_PROCESS, static_cast<id_t>(syscall(SYS_gettid)), -19);
        for (int i = 0; i < kIterations; i++) {
            const int gen = i;
            if (i % 3 == 2) {
                // Simulate a seek: the worker's gen_changed re-reset path,
                // stamping THIS gen with a fully-zeroed snapshot.
                TestHarness_CallResetIntegrityWorkerSide(gen);
            } else {
                uint64_t crc = static_cast<uint64_t>(gen) * 4;
                TestHarness_WriteCheckpointSnapshotSeqlocked(
                    crc, static_cast<long long>(crc + 1), /*do_lr=*/1, crc + 2, crc + 3, gen);
            }
            std::this_thread::sleep_for(std::chrono::microseconds(50));
        }
        writerDone.store(true, std::memory_order_release);
    });

    std::thread reader([&] {
        while (!writerDone.load(std::memory_order_acquire)) {
            int64_t crcVal = 0, bytesVal = 0, lVal = 0, rVal = 0, genVal = 0;
            int spins = 0;
            TestHarness_ReadCheckpointSnapshotSeqlocked(&crcVal, &bytesVal, &lVal, &rVal, &genVal, &spins);
            if (spins < maxSpins) {
                resolvedReads.fetch_add(1, std::memory_order_relaxed);
                uint64_t crc = static_cast<uint64_t>(crcVal);
                bool isResetSnapshot = (bytesVal == 0);
                bool isRealCheckpoint = (bytesVal == static_cast<int64_t>(crc + 1)) &&
                                        (lVal == static_cast<int64_t>(crc + 2)) &&
                                        (rVal == static_cast<int64_t>(crc + 3)) &&
                                        (genVal == static_cast<int64_t>(crc / 4));
                if (!isResetSnapshot && !isRealCheckpoint) {
                    resolvedTorn.fetch_add(1, std::memory_order_relaxed);
                }
            }
            // Exhausted reads are covered by Test 7's decline assertion —
            // this test's sole focus is the RESOLVED-read invariant.
        }
    });

    writer.join();
    reader.join();

    EXPECT_GT(resolvedReads.load(), 0) << "sanity: reader must have resolved at least one read";
    EXPECT_EQ(resolvedTorn.load(), 0)
        << "a RESET-via-worker-path thread racing a reader must NEVER yield a "
           "{new-gen, stale-bytes} pair — " << resolvedTorn.load() << " out of "
        << resolvedReads.load() << " resolved reads were neither a genuine reset "
           "snapshot (bytes==0) nor a genuine self-consistent checkpoint write; this "
           "is the exact false-MISMATCH-on-seek mechanism this gate exists to close";
}

// =====================================================================
// Test 9 — decline-on-exhaustion, driven by an explicit
// perturbation (TestHarness_ForceCheckpointSeqPermanentlyOdd) rather than
// relying on rare scheduler-preemption luck. Proves the decline
// contract directly: forcing the seqlock sequence permanently odd
// (as if a writer were frozen mid-critical-section forever) makes EVERY
// subsequent read exhaust its retry bound and get bytes forced to 0 — never
// a torn nonzero value from the real (nonzero) checkpoint state poked just
// before the perturbation.
// =====================================================================

TEST(SeqlockDecline, PerturbedPermanentlyOddSequenceForcesBytesZeroNotATornRead) {
    // Real, recognizable nonzero checkpoint state — if the decline path ever
    // regressed to "accept the last torn read," these sentinels would leak
    // through instead of the forced 0.
    TestHarness_WriteCheckpointSnapshotSeqlocked(
        0xAAAAAAAAULL, 12345, /*do_lr=*/1, 0xBBBBBBBBULL, 0xCCCCCCCCULL, /*gen=*/7);
    ASSERT_NE(TestHarness_GetCheckpointBytes(), 0)
        << "sanity: real checkpoint bytes must be nonzero before the perturbation";

    TestHarness_ForceCheckpointSeqPermanentlyOdd();

    int64_t crcVal = 0, bytesVal = -1, lVal = 0, rVal = 0, genVal = -1;
    int spins = 0;
    TestHarness_ReadCheckpointSnapshotSeqlocked(&crcVal, &bytesVal, &lVal, &rVal, &genVal, &spins);

    EXPECT_EQ(spins, TestHarness_GetSeqlockMaxSpins())
        << "a permanently-odd sequence must exhaust the retry bound every time";
    EXPECT_EQ(bytesVal, 0)
        << "FINAL STRUCTURE item 4: exhaustion must UNCONDITIONALLY force bytes=0 — "
           "the single decline signal — never propagate the torn/stale nonzero "
           "checkpoint bytes (12345) that was live before the perturbation";

    // Cleanup zeroes the snapshot fields but cannot restore an even sequence from an odd one: the
    // seqlocked writer preserves parity, so from the forced seq=1 it ends on seq=3 (odd). Every
    // seqlock read after this test in the same process declines; this is safe only because it runs
    // after the other seqlock readers in definition order.
    TestHarness_WriteCheckpointSnapshotSeqlocked(0, 0, /*do_lr=*/1, 0, 0, 0);
}

// =====================================================================
// Feedback-decode cases (i)-(xvi).
// Drives ProcessFeedbackSampleLocked DIRECT via TestHarness_FeedFeedbackSample
// (no replicated logic — the SAME body ProcessReapedFeedbackUrb calls).
// =====================================================================

// (i) truthful HS 4-byte device: locks shift 0 on its first sample (which is
// also its first convergence sample), trusts on exactly the 64th reap.
TEST_F(DiscernedCadenceTest, TruthfulHighSpeed4ByteLocksShiftZeroAndTrustsOnThe64thReap) {
    const double nominal = 44100.0;
    TestHarness_SetSampleRateHz(static_cast<int>(nominal));
    TestHarness_SetFeedbackDiscoveryPermitted(1);
    TestHarness_ResetFeedbackTrustState();

    auto sample = EncodeFourByteFeedback(nominal);
    for (int i = 1; i <= 64; i++) {
        TestHarness_FeedFeedbackSample(sample.data(), static_cast<int>(sample.size()));
        if (i < 64) {
            EXPECT_FALSE(TestHarness_GetFeedbackTrusted()) << "reap " << i;
        }
    }
    EXPECT_EQ(TestHarness_GetFeedbackDiscoveryState(), kDiscoveryLocked);
    EXPECT_EQ(TestHarness_GetFeedbackShift(), 0);
    EXPECT_TRUE(TestHarness_GetFeedbackTrusted())
        << "INV-1: a truthful device must trust on exactly the 64th reap";
    EXPECT_EQ(TestHarness_GetFeedbackConvergenceCount(), 64);
}

// (ii) truthful FS 3-byte device — same shape as (i) under the 10.14 rule.
TEST_F(DiscernedCadenceTest, TruthfulFullSpeed3ByteLocksShiftZeroAndTrustsOnThe64thReap) {
    const double nominal = 48000.0;
    TestHarness_SetSampleRateHz(static_cast<int>(nominal));
    TestHarness_SetFeedbackDiscoveryPermitted(1);
    TestHarness_ResetFeedbackTrustState();

    auto sample = EncodeThreeByteFeedback(nominal);
    for (int i = 1; i <= 64; i++) {
        TestHarness_FeedFeedbackSample(sample.data(), static_cast<int>(sample.size()));
        if (i < 64) {
            EXPECT_FALSE(TestHarness_GetFeedbackTrusted()) << "reap " << i;
        }
    }
    EXPECT_EQ(TestHarness_GetFeedbackDiscoveryState(), kDiscoveryLocked);
    EXPECT_EQ(TestHarness_GetFeedbackShift(), 0);
    EXPECT_TRUE(TestHarness_GetFeedbackTrusted());
    EXPECT_EQ(TestHarness_GetFeedbackConvergenceCount(), 64);
}

// (iii) declared 4 / arrived 3 => decoded as 10.14. The decode is driven
// purely by the ARRIVED length passed to TestHarness_FeedFeedbackSample —
// there is no "declared width" input to this call at all (the declared/
// requested width lives only in g_feedback_packet_size_actual, URB request
// sizing in InitFeedbackDrainLocked, which does not gate the decode).
TEST_F(DiscernedCadenceTest, ArrivedThreeByteDecodesAs1014RegardlessOfAnyDeclaredWidth) {
    const double nominal = 48000.0;
    TestHarness_SetSampleRateHz(static_cast<int>(nominal));
    TestHarness_SetFeedbackDiscoveryPermitted(0);
    TestHarness_ResetFeedbackTrustState();
    // g_diag_feedback_anomalies/g_diag_feedback_empty_reaps are lifetime
    // diagnostic counters (matching production — InitFeedbackDrainLocked's
    // own reset does not zero them either); TestHarness_ResetFeedbackTrustState
    // does not reset them. Assert deltas, not absolutes — registration order
    // across TEST_F macros in this file is not guaranteed (see precedent
    // comments elsewhere in this file).
    const long long emptyReapsBefore = TestHarness_GetDiagFeedbackEmptyReaps();
    const long long anomaliesBefore = TestHarness_GetDiagFeedbackAnomalies();

    auto sample = EncodeThreeByteFeedback(nominal);
    TestHarness_FeedFeedbackSample(sample.data(), static_cast<int>(sample.size()));

    EXPECT_EQ(TestHarness_GetDiagFeedbackWidthArrived(), 3);
    EXPECT_EQ(TestHarness_GetDiagFeedbackEmptyReaps(), emptyReapsBefore);
    EXPECT_EQ(TestHarness_GetDiagFeedbackAnomalies(), anomaliesBefore)
        << "a truthful 3-byte arrival at nominal must decode in-band via the "
           "10.14 rule, not fall through to an empty reap or anomaly";
    EXPECT_EQ(TestHarness_GetFeedbackAnomalyStreak(), 0);
}

// (iv) HS device reporting samples-per-frame (x8 too high under the 16.16
// rule) => discovery locks shift -3 (2^-3 = 1/8), in band after.
TEST_F(DiscernedCadenceTest, HighSpeedSamplesPerFrameOctaveLiarLocksShiftMinus3) {
    const double nominal = 44100.0;
    TestHarness_SetSampleRateHz(static_cast<int>(nominal));
    TestHarness_SetFeedbackDiscoveryPermitted(1);
    TestHarness_ResetFeedbackTrustState();
    // Delta, not absolute — see ArrivedThreeByteDecodesAs1014... above.
    const long long anomaliesBefore = TestHarness_GetDiagFeedbackAnomalies();

    auto sample = EncodeFourByteFeedback(8.0 * nominal);
    TestHarness_FeedFeedbackSample(sample.data(), static_cast<int>(sample.size()));

    EXPECT_EQ(TestHarness_GetFeedbackDiscoveryState(), kDiscoveryLocked);
    EXPECT_EQ(TestHarness_GetFeedbackShift(), -3);
    EXPECT_EQ(TestHarness_GetDiagFeedbackAnomalies(), anomaliesBefore)
        << "the shifted interpretation must land in-band on the lock sample itself";
}

// (v) FS device reporting in 16.16-style scale (÷4 too low under the 10.14
// rule) => discovery locks shift +2 (2^2 = 4).
TEST_F(DiscernedCadenceTest, FullSpeedSixteenSixteenLiarLocksShiftPlus2) {
    const double nominal = 48000.0;
    TestHarness_SetSampleRateHz(static_cast<int>(nominal));
    TestHarness_SetFeedbackDiscoveryPermitted(1);
    TestHarness_ResetFeedbackTrustState();
    // Delta, not absolute — see ArrivedThreeByteDecodesAs1014... above.
    const long long anomaliesBefore = TestHarness_GetDiagFeedbackAnomalies();

    auto sample = EncodeThreeByteFeedback(nominal / 4.0);
    TestHarness_FeedFeedbackSample(sample.data(), static_cast<int>(sample.size()));

    EXPECT_EQ(TestHarness_GetFeedbackDiscoveryState(), kDiscoveryLocked);
    EXPECT_EQ(TestHarness_GetFeedbackShift(), 2);
    EXPECT_EQ(TestHarness_GetDiagFeedbackAnomalies(), anomaliesBefore);
}

// (vi) a value with no candidate anywhere in [-5,+5] stays a band anomaly;
// discovery state is untouched (still UNDISCOVERED, tried again next sample).
TEST_F(DiscernedCadenceTest, NoCandidateInWindowStaysAnomalyDiscoveryStateUnchanged) {
    const double nominal = 44100.0;
    TestHarness_SetSampleRateHz(static_cast<int>(nominal));
    TestHarness_SetFeedbackDiscoveryPermitted(1);
    TestHarness_ResetFeedbackTrustState();
    // Delta, not absolute — see ArrivedThreeByteDecodesAs1014... above.
    const long long anomaliesBefore = TestHarness_GetDiagFeedbackAnomalies();

    // 100x nominal: the union of every k in [-5,+5] candidate window spans
    // roughly [0.0234, 48]x nominal (the windows tile with no gaps) — 100x
    // sits outside that whole span, so no k lands.
    auto sample = EncodeFourByteFeedback(100.0 * nominal);
    TestHarness_FeedFeedbackSample(sample.data(), static_cast<int>(sample.size()));

    EXPECT_EQ(TestHarness_GetFeedbackDiscoveryState(), kDiscoveryUndiscovered);
    EXPECT_EQ(TestHarness_GetDiagFeedbackAnomalies(), anomaliesBefore + 1);
    EXPECT_EQ(TestHarness_GetFeedbackAnomalyStreak(), 1);
}

// (vii) zero arrived length => empty reap (the width gate), never an anomaly.
TEST_F(DiscernedCadenceTest, ZeroArrivedLengthIsEmptyReap) {
    TestHarness_SetSampleRateHz(44100);
    TestHarness_SetFeedbackDiscoveryPermitted(1);
    TestHarness_ResetFeedbackTrustState();
    // Delta, not absolute — see ArrivedThreeByteDecodesAs1014... above.
    const long long emptyReapsBefore = TestHarness_GetDiagFeedbackEmptyReaps();
    const long long anomaliesBefore = TestHarness_GetDiagFeedbackAnomalies();

    TestHarness_FeedFeedbackSample(nullptr, 0);

    EXPECT_EQ(TestHarness_GetDiagFeedbackEmptyReaps(), emptyReapsBefore + 1);
    EXPECT_EQ(TestHarness_GetDiagFeedbackAnomalies(), anomaliesBefore);
    EXPECT_EQ(TestHarness_GetFeedbackDiscoveryState(), kDiscoveryUndiscovered);
}

// (viii) a 5-byte length in a LOCKED, TRUSTED session is diagnostic-only:
// the anomaly streak and convergence count are unmoved, trust is kept
// (a malformed-length reap never spends the trust-loss budget or
// the convergence count).
TEST_F(DiscernedCadenceTest, MalformedLengthInLockedTrustedSessionIsDiagnosticOnlyTrustKept) {
    const double nominal = 44100.0;
    TestHarness_SetSampleRateHz(static_cast<int>(nominal));
    TestHarness_SetFeedbackDiscoveryPermitted(1);
    TestHarness_ResetFeedbackTrustState();

    auto sample = EncodeFourByteFeedback(nominal);
    for (int i = 0; i < 64; i++) {
        TestHarness_FeedFeedbackSample(sample.data(), static_cast<int>(sample.size()));
    }
    ASSERT_TRUE(TestHarness_GetFeedbackTrusted());
    const int convergenceBefore = TestHarness_GetFeedbackConvergenceCount();
    const int streakBefore = TestHarness_GetFeedbackAnomalyStreak();
    const long long anomaliesBefore = TestHarness_GetDiagFeedbackAnomalies();

    std::vector<uint8_t> malformed(5, 0x42);
    TestHarness_FeedFeedbackSample(malformed.data(), static_cast<int>(malformed.size()));

    EXPECT_TRUE(TestHarness_GetFeedbackTrusted());
    EXPECT_EQ(TestHarness_GetFeedbackAnomalyStreak(), streakBefore);
    EXPECT_EQ(TestHarness_GetFeedbackConvergenceCount(), convergenceBefore);
    EXPECT_EQ(TestHarness_GetDiagFeedbackAnomalies(), anomaliesBefore + 1);
}


// (xi) NOT_PERMITTED never shifts — an x2 sample stays an anomaly, discovery
// state never leaves NOT_PERMITTED.
TEST_F(DiscernedCadenceTest, NotPermittedNeverShiftsStaysAnomaly) {
    const double nominal = 44100.0;
    TestHarness_SetSampleRateHz(static_cast<int>(nominal));
    TestHarness_SetFeedbackDiscoveryPermitted(0);
    TestHarness_ResetFeedbackTrustState();
    ASSERT_EQ(TestHarness_GetFeedbackDiscoveryState(), kDiscoveryNotPermitted);
    // Delta, not absolute — see ArrivedThreeByteDecodesAs1014... above.
    const long long anomaliesBefore = TestHarness_GetDiagFeedbackAnomalies();

    auto doubled = EncodeFourByteFeedback(2.0 * nominal);
    TestHarness_FeedFeedbackSample(doubled.data(), static_cast<int>(doubled.size()));

    EXPECT_EQ(TestHarness_GetFeedbackDiscoveryState(), kDiscoveryNotPermitted);
    EXPECT_EQ(TestHarness_GetFeedbackShift(), 0);
    EXPECT_EQ(TestHarness_GetDiagFeedbackAnomalies(), anomaliesBefore + 1);
}

// (xii) one degenerate window-boundary case: rateHz = 32x nominal — only
// k=-5, the FAR EDGE of the candidate search range (kMaxShift), brings this
// into [0.75,1.5]x nominal.
TEST_F(DiscernedCadenceTest, DegenerateWindowBoundaryExtremeShiftMinus5IsFound) {
    const double nominal = 44100.0;
    TestHarness_SetSampleRateHz(static_cast<int>(nominal));
    TestHarness_SetFeedbackDiscoveryPermitted(1);
    TestHarness_ResetFeedbackTrustState();

    auto sample = EncodeFourByteFeedback(32.0 * nominal);
    TestHarness_FeedFeedbackSample(sample.data(), static_cast<int>(sample.size()));

    EXPECT_EQ(TestHarness_GetFeedbackDiscoveryState(), kDiscoveryLocked);
    EXPECT_EQ(TestHarness_GetFeedbackShift(), -5);
}

// (xiii) uniform-garbage 3-byte injection: a lock may occur, but trust is
// NEVER established across 10 000 samples (a lock may occur,
// but 64 in-band hits without a 16-anomaly gap does not occur; a garbage
// pipe's per-sample post-lock in-band probability is on the order of 1-3%,
// so surviving 63 consecutive 16-anomaly gaps between hits is astronomically
// unlikely — a probabilistic, not structural, guarantee).
TEST_F(DiscernedCadenceTest, UniformGarbageThreeByteNeverEstablishesTrustAcrossTenThousandSamples) {
    TestHarness_SetSampleRateHz(44100);
    TestHarness_SetFeedbackDiscoveryPermitted(1);
    TestHarness_ResetFeedbackTrustState();

    // Deterministic LCG — reproducible across runs, no external entropy.
    uint32_t lcgState = 0x2545F491u;
    for (int i = 0; i < 10000; i++) {
        lcgState = lcgState * 1664525u + 1013904223u;
        uint8_t buf[3] = {
            static_cast<uint8_t>(lcgState & 0xFF),
            static_cast<uint8_t>((lcgState >> 8) & 0xFF),
            static_cast<uint8_t>((lcgState >> 16) & 0xFF),
        };
        TestHarness_FeedFeedbackSample(buf, 3);
        ASSERT_FALSE(TestHarness_GetFeedbackTrusted())
            << "uniform garbage must never sustain 64 in-band samples "
               "without a 16-anomaly gap — sample " << i;
    }
}

// (xiv) a pre-trust band rejection breaks convergence
// only when the pre-trust anomaly streak reaches kTrustLossThreshold (16); a
// streak of 15 leaves it untouched. Isolated from shift discovery by running NOT_PERMITTED
// (shift stays 0 throughout).
TEST_F(DiscernedCadenceTest, PreTrustAnomalyResetsConvergenceOnlyOnASixteenStreak) {
    const double nominal = 44100.0;
    TestHarness_SetSampleRateHz(static_cast<int>(nominal));
    TestHarness_SetFeedbackDiscoveryPermitted(0);
    TestHarness_ResetFeedbackTrustState();

    auto truthful = EncodeFourByteFeedback(nominal);
    auto outOfBand = EncodeFourByteFeedback(2.0 * nominal);

    for (int i = 0; i < 10; i++) {
        TestHarness_FeedFeedbackSample(truthful.data(), static_cast<int>(truthful.size()));
    }
    ASSERT_EQ(TestHarness_GetFeedbackConvergenceCount(), 10);
    ASSERT_FALSE(TestHarness_GetFeedbackTrusted());

    // 15 consecutive pre-trust band rejections — the streak (15) stays
    // strictly below kTrustLossThreshold (16), so the anomaly-gap reset never fires;
    // convergence stays at the 10 it held before the run began.
    for (int i = 0; i < 15; i++) {
        TestHarness_FeedFeedbackSample(outOfBand.data(), static_cast<int>(outOfBand.size()));
        EXPECT_EQ(TestHarness_GetFeedbackConvergenceCount(), 10) << "rejection " << (i + 1);
    }
    EXPECT_EQ(TestHarness_GetFeedbackAnomalyStreak(), 15);
    EXPECT_FALSE(TestHarness_GetFeedbackTrusted());

    // The 16th consecutive rejection crosses the threshold — the anomaly-gap reset fires.
    TestHarness_FeedFeedbackSample(outOfBand.data(), static_cast<int>(outOfBand.size()));
    EXPECT_EQ(TestHarness_GetFeedbackConvergenceCount(), 0);
    EXPECT_FALSE(TestHarness_GetFeedbackTrusted());
}

// (xv) inactive drain: discovery state reads NOT_PERMITTED whatever the
// permitted flag is. An inactive-drain open (no feedback endpoint,
// or non-ASYNC sync type) never reaches InitFeedbackDrainLocked's active
// branch, the ONLY place that ever claims UNDISCOVERED; this harness has no
// hook for a live endpoint/sync-type configuration (on-device but USB-free),
// so this proves the invariant at its true root: without a call into the
// active-branch mirror (TestHarness_ResetFeedbackTrustState), discovery
// stays at its unconditional-reset default regardless of the flag's value.
TEST_F(DiscernedCadenceTest, InactiveDrainReadsNotPermittedWhateverThePermittedFlag) {
    TestHarness_SetFeedbackDiscoveryPermitted(0);
    EXPECT_EQ(TestHarness_GetFeedbackDiscoveryState(), kDiscoveryNotPermitted);

    TestHarness_SetFeedbackDiscoveryPermitted(1);
    EXPECT_EQ(TestHarness_GetFeedbackDiscoveryState(), kDiscoveryNotPermitted)
        << "flipping the permitted flag alone (no active-branch reset) must "
           "not retroactively activate discovery";
}

// (xvii) a provisional lock is not a verdict — and neither
// is the convergence credit it earns before it is disproved. A first sample
// at 0.5x nominal (a DAC reporting the previous rate for a moment after a
// power-of-two rate change, or a PLL still settling) false-locks shift +1 —
// the only candidate whose window-clamped delta from nominal is zero — and,
// because it lands in-band at that wrong shift, earns one convergence
// sample. The very next sample, at the DAC's true nominal rate, is
// interpreted through that wrong shift (2x nominal) and is band-rejected: a
// BARE re-arm to UNDISCOVERED, with nothing spent (no trust was ever held
// to lose) and the stray credit left
// standing (streak is only 1, far below kTrustLossThreshold). The following
// nominal sample re-locks shift 0; the shift-scoped purge fires here, PURGING that stray
// credit (and its EMA seed) because the re-lock is on a DIFFERENT shift than
// the one it accrued under, then counts this sample as convergence's first.
// 64 consecutive truthful samples from the re-lock — not 63 — therefore
// reach trust, exactly the baseline behaviour a truthful device has always had.
// Without the bare re-arm, the false lock would be permanent for the rest of the
// transport open; without the purge, the wrong lock's stray credit would let
// trust land one sample early (the counterexample this case pins).
TEST_F(DiscernedCadenceTest, ProvisionalWrongLockRearmsWithoutSpendingBudgetOrStrayCredit) {
    const double nominal = 44100.0;
    TestHarness_SetSampleRateHz(static_cast<int>(nominal));
    TestHarness_SetFeedbackDiscoveryPermitted(1);
    TestHarness_ResetFeedbackTrustState();

    auto previousRate = EncodeFourByteFeedback(0.5 * nominal);
    TestHarness_FeedFeedbackSample(previousRate.data(), static_cast<int>(previousRate.size()));
    ASSERT_EQ(TestHarness_GetFeedbackDiscoveryState(), kDiscoveryLocked);
    ASSERT_EQ(TestHarness_GetFeedbackShift(), 1);
    ASSERT_EQ(TestHarness_GetFeedbackConvergenceCount(), 1)
        << "the false lock lands in-band at its own (wrong) shift and earns "
           "one convergence sample — F-13 purges it on the NEXT re-lock, not "
           "retroactively";

    auto truthful = EncodeFourByteFeedback(nominal);
    TestHarness_FeedFeedbackSample(truthful.data(), static_cast<int>(truthful.size()));
    EXPECT_EQ(TestHarness_GetFeedbackDiscoveryState(), kDiscoveryUndiscovered)
        << "a band-rejected LOCKED-but-not-yet-trusted sample must bare re-arm";
    EXPECT_EQ(TestHarness_GetFeedbackShift(), 0);
    EXPECT_EQ(TestHarness_GetFeedbackConvergenceCount(), 1)
        << "B8 alone leaves the stray credit standing here (streak is only 1, "
           "far below kTrustLossThreshold) — F-13 purges it at the NEXT lock, "
           "not at this bare re-arm";

    TestHarness_FeedFeedbackSample(truthful.data(), static_cast<int>(truthful.size()));
    ASSERT_EQ(TestHarness_GetFeedbackDiscoveryState(), kDiscoveryLocked);
    ASSERT_EQ(TestHarness_GetFeedbackShift(), 0);
    ASSERT_EQ(TestHarness_GetFeedbackConvergenceCount(), 1)
        << "F-13: this re-lock is on shift 0, DIFFERENT from the shift (1) the "
           "stray credit accrued under — it is purged, then this sample is "
           "counted as convergence's first";

    for (int i = 0; i < 62; i++) {
        TestHarness_FeedFeedbackSample(truthful.data(), static_cast<int>(truthful.size()));
    }
    EXPECT_FALSE(TestHarness_GetFeedbackTrusted())
        << "F-13: the purge means only 63 correct-shift samples have been "
           "counted here (1 at the re-lock + 62 more) — the wrong lock's "
           "stray credit must NOT let trust land one sample early";
    TestHarness_FeedFeedbackSample(truthful.data(), static_cast<int>(truthful.size()));
    EXPECT_TRUE(TestHarness_GetFeedbackTrusted())
        << "64 consecutive truthful samples counted from the re-lock (purged "
           "once, then recounted from 1) reach trust, exactly as a truthful "
           "device does at HEAD";
}

// (xviii) a well-formed 4-byte payload whose raw fixed-point value
// is literally 0 decodes to rateHz = 0.0 — but the caller gates on the
// ARRIVED LENGTH (actual), never on the decoded value, so this is neither
// an empty reap (actual != 0) nor a malformed length (actual == 4): it
// reaches the band test like any other value and is rejected as a genuine
// anomaly (a stuck-at-zero feedback pipe stays visible to the trust
// machine, matching the long-standing behaviour for this one input).
TEST_F(DiscernedCadenceTest, WellFormedZeroPayloadIsABandAnomalyNotAnEmptyReapOrMalformedLength) {
    TestHarness_SetSampleRateHz(44100);
    TestHarness_SetFeedbackDiscoveryPermitted(0);
    TestHarness_ResetFeedbackTrustState();
    const long long emptyReapsBefore = TestHarness_GetDiagFeedbackEmptyReaps();
    const long long anomaliesBefore = TestHarness_GetDiagFeedbackAnomalies();

    uint8_t zeroPayload[4] = {0, 0, 0, 0};
    TestHarness_FeedFeedbackSample(zeroPayload, 4);

    EXPECT_EQ(TestHarness_GetDiagFeedbackEmptyReaps(), emptyReapsBefore)
        << "a 4-byte all-zero payload is NOT an empty reap (actual != 0)";
    EXPECT_EQ(TestHarness_GetDiagFeedbackAnomalies(), anomaliesBefore + 1)
        << "a raw-zero value must reach the band test as a genuine anomaly, "
           "not be misrouted to the malformed-length diagnostic-only path";
    EXPECT_EQ(TestHarness_GetFeedbackAnomalyStreak(), 1);
}


// (xx) same-call form: (xvii)
// proves the ACROSS-CALL re-arm (a false lock survives one call, then is
// band-rejected and re-armed on the NEXT sample). Because the discovery
// window (ratio 2: [0.75n, 1.5n]) is wider than the +/-2% acceptance band,
// a lock can also fail the band in the SAME call that establishes it — a
// structurally different path: the 0.6x-nominal
// PLL-settling cohort, alongside the previous-rate cohort (xvii)
// already covers. Arithmetic for a single 4-byte sample at 0.6 x nominal:
//   k=0:  0.6n         — below the window floor (0.75n), not a candidate.
//   k=+1: 0.6n * 2 = 1.2n — inside [0.75n, 1.5n], delta |1.2n - n| = 0.2n —
//         the ONLY in-window candidate, so DiscoverFeedbackShift locks +1.
//   k=+2: 0.6n * 4 = 2.4n — above the window ceiling (1.5n), not a candidate.
// The lock-establishing sample is then shifted and falls through to the
// band test in this SAME call (the same-call fall-through, the same
// mechanism a truthful device's 64th-reap trust relies on).
// interpreted = 0.6n * 2^(+1) = 1.2n = 1.2 x nominal, which fails the +/-2%
// band ([0.98n, 1.02n]) by a wide margin — so the bare re-arm in the
// band-rejection branch of ProcessFeedbackSampleLocked fires within THIS
// SAME invocation, before the call ever returns: discovery
// drops back to UNDISCOVERED, shift resets to 0 (and the cached factor to
// 1.0). The one band rejection still bumps the raw
// anomaly diagnostic and the anomaly streak exactly once, same as any other
// out-of-band sample. Net emergent invariant, provable from (xvii) and (xx)
// together: a LOCKED state can only outlive the call that established it if
// the shifted candidate already landed inside the +/-2% band — otherwise it
// is corrected before that call's caller ever observes LOCKED.
TEST_F(DiscernedCadenceTest, SameCallReArmWhenShiftedValueFailsTheBand) {
    const double nominal = 44100.0;
    TestHarness_SetSampleRateHz(static_cast<int>(nominal));
    TestHarness_SetFeedbackDiscoveryPermitted(1);
    TestHarness_ResetFeedbackTrustState();
    const long long anomaliesBefore = TestHarness_GetDiagFeedbackAnomalies();

    auto settlingRate = EncodeFourByteFeedback(0.6 * nominal);
    TestHarness_FeedFeedbackSample(settlingRate.data(), static_cast<int>(settlingRate.size()));

    EXPECT_EQ(TestHarness_GetFeedbackDiscoveryState(), kDiscoveryUndiscovered)
        << "the +1 lock and its band rejection both happen inside this ONE call — "
           "1.2x nominal fails the +/-2% band immediately, and the pre-trust bare "
           "re-arm fires in the same invocation that established the lock";
    EXPECT_EQ(TestHarness_GetFeedbackShift(), 0);
    EXPECT_EQ(TestHarness_GetDiagFeedbackAnomalies(), anomaliesBefore + 1);
    EXPECT_EQ(TestHarness_GetFeedbackAnomalyStreak(), 1);
    EXPECT_FALSE(TestHarness_GetFeedbackTrusted());

    // The machine still recovers exactly as (xvii) proves for the
    // across-call form: truthful samples from here re-lock at shift 0 and
    // reach trust on the 64th, unaffected by the settling transient.
    auto truthful = EncodeFourByteFeedback(nominal);
    for (int i = 0; i < 64; i++) {
        TestHarness_FeedFeedbackSample(truthful.data(), static_cast<int>(truthful.size()));
    }
    EXPECT_EQ(TestHarness_GetFeedbackShift(), 0);
    EXPECT_TRUE(TestHarness_GetFeedbackTrusted())
        << "64 consecutive truthful samples after the same-call re-arm reach trust, "
           "exactly as a truthful device does at HEAD";
}

// =====================================================================
// The sparse-persistent cohort, the shift-scoped credit purge, and
// the previous-rate-then-nominal counterexample.
// =====================================================================

// (xxi) the sparse-persistent cohort trusts: a
// firmware whose feedback carries one out-of-band sample per <64, steadily,
// never accumulates 64 CONSECUTIVE in-band hits under strictly consecutive counting and would run
// open-loop for the rest of the album; the anomaly-gap rule restores convergence
// up to a 15-anomaly gap.
// NOT_PERMITTED (shift stays 0 throughout) isolates this from shift discovery and the shift-scoped purge.
TEST_F(DiscernedCadenceTest, SparsePersistentAnomalyCohortStillTrusts) {
    const double nominal = 44100.0;
    TestHarness_SetSampleRateHz(static_cast<int>(nominal));
    TestHarness_SetFeedbackDiscoveryPermitted(0);
    TestHarness_ResetFeedbackTrustState();

    auto truthful = EncodeFourByteFeedback(nominal);
    auto outOfBand = EncodeFourByteFeedback(2.0 * nominal);

    int inBandFed = 0;
    while (inBandFed < 64) {
        for (int i = 0; i < 5 && inBandFed < 64; i++) {
            TestHarness_FeedFeedbackSample(truthful.data(), static_cast<int>(truthful.size()));
            inBandFed++;
            EXPECT_EQ(TestHarness_GetFeedbackConvergenceCount(), inBandFed);
        }
        if (inBandFed < 64) {
            ASSERT_FALSE(TestHarness_GetFeedbackTrusted()) << "in-band fed so far: " << inBandFed;
            TestHarness_FeedFeedbackSample(outOfBand.data(), static_cast<int>(outOfBand.size()));
            EXPECT_EQ(TestHarness_GetFeedbackConvergenceCount(), inBandFed)
                << "one isolated out-of-band sample (streak 1, far below "
                   "kTrustLossThreshold) must not drop convergence";
        }
    }
    EXPECT_TRUE(TestHarness_GetFeedbackTrusted())
        << "sparse persistent anomalies (5 in-band, 1 out-of-band, repeated) "
           "must not prevent 64 in-band hits from ever accumulating "
           "(Errant §13)";
}

// (xxii) sparse blips under a NON-ZERO lock: a stable lock's
// occasional blip must not purge convergence, because the bare re-arm's
// very next sample re-locks on the SAME shift (the purge's same-shift no-op).
// 3-byte 10.14 samples, shift lock != 0 (the same construction as (v)'s
// FullSpeedSixteenSixteenLiar), pattern {5 in-band, 1 out-of-band blip}
// repeated.
TEST_F(DiscernedCadenceTest, SparseBlipsUnderANonZeroLockNeverDropConvergence) {
    const double nominal = 48000.0;
    TestHarness_SetSampleRateHz(static_cast<int>(nominal));
    TestHarness_SetFeedbackDiscoveryPermitted(1);
    TestHarness_ResetFeedbackTrustState();

    // Locks shift +2 (2^2 = 4) — same construction as (v).
    auto truthful = EncodeThreeByteFeedback(nominal / 4.0);
    // Fed undivided: interpreted via the cached x4 factor lands at 4x
    // nominal, far outside the +/-2% band — a blip, not a re-interpretation.
    auto blip = EncodeThreeByteFeedback(nominal);

    int inBandFed = 0;
    while (inBandFed < 64) {
        for (int i = 0; i < 5 && inBandFed < 64; i++) {
            TestHarness_FeedFeedbackSample(truthful.data(), static_cast<int>(truthful.size()));
            inBandFed++;
            EXPECT_EQ(TestHarness_GetFeedbackDiscoveryState(), kDiscoveryLocked);
            EXPECT_EQ(TestHarness_GetFeedbackShift(), 2);
            EXPECT_EQ(TestHarness_GetFeedbackConvergenceCount(), inBandFed);
        }
        if (inBandFed < 64) {
            const int convergenceBeforeBlip = TestHarness_GetFeedbackConvergenceCount();
            TestHarness_FeedFeedbackSample(blip.data(), static_cast<int>(blip.size()));
            EXPECT_EQ(TestHarness_GetFeedbackDiscoveryState(), kDiscoveryUndiscovered)
                << "a blip on a correct lock bare re-arms";
            EXPECT_EQ(TestHarness_GetFeedbackConvergenceCount(), convergenceBeforeBlip)
                << "the blip alone must not drop convergence — the purge (if "
                   "any) happens only at the NEXT lock, and only on a shift "
                   "change (F-13)";
        }
    }
    EXPECT_TRUE(TestHarness_GetFeedbackTrusted())
        << "sparse blips under a stable non-zero lock (F-13's same-shift "
           "no-op) must not prevent convergence — the Errant §13 cohort, "
           "proven here at a non-zero shift";
}


// (xxiv) the previous-rate-then-nominal counterexample, pinned verbatim: a
// previous-rate-then-nominal sample pair at a rate NONE of the earlier
// cases happen to use (88200, not 44100/48000) proves the purge is not
// special-cased to a particular shift. Sample 1 (44761, near but NOT
// exactly the previous rate) locks shift +1 (44761 * 2^1 = 89522, the only
// in-window candidate) and earns one convergence sample, seeding the EMA at
// 89522 — a value distinct from nominal, chosen precisely so the purge
// assertion below cannot pass by coincidence. Sample 2 (88200, the true
// rate) is interpreted through the wrong shift (88200 * 2 = 176400) and
// rejected: bare re-arm, which leaves the stray credit standing (streak 1).
// The EMA is NEVER touched by sample 2 — the EMA update runs only inside
// the in-band branch, and sample 2 is band-rejected before it ever reaches
// that branch — so the stale seed a missing purge would carry forward is
// sample 1's in-band interpreted value, 89522, NOT 176400 (the EMA never
// holds the wrong-shift interpretation itself, only an in-band sample's
// contribution). Sample 3 (88200 again) re-locks shift 0 (exact match) —
// the purge removes the stray credit AND its EMA seed (89522 must not survive),
// then counts this sample as convergence's first, seeding the EMA fresh
// from the correctly-interpreted rate (88200). Without the seed purge,
// sample 3 would BLEND instead of cold-seed: 0.99*89522 + 0.01*88200 ≈
// 89509 — a ~1309 Hz gap the EMA assertion below is built to catch. 64
// consecutive 88200 samples from there — not 63 — reach trust.
TEST_F(DiscernedCadenceTest, WrongLockCorrectionPurgesCreditAndEmaSeedAtAnyShift) {
    const double nominal = 88200.0;
    TestHarness_SetSampleRateHz(static_cast<int>(nominal));
    TestHarness_SetFeedbackDiscoveryPermitted(1);
    TestHarness_ResetFeedbackTrustState();

    // Sample 1: near the previous rate (44761, not exactly 44100) — locks
    // shift +1 while landing in-band at a value distinct from nominal
    // (89522, 1.5% high), so the EMA seed it cold-starts is provably NOT
    // what a correct re-lock would produce (88200) — required for the
    // purge assertion below to discriminate rather than pass vacuously.
    auto previousRate = EncodeFourByteFeedback(44761.0);
    TestHarness_FeedFeedbackSample(previousRate.data(), static_cast<int>(previousRate.size()));
    ASSERT_EQ(TestHarness_GetFeedbackDiscoveryState(), kDiscoveryLocked);
    ASSERT_EQ(TestHarness_GetFeedbackShift(), 1);
    ASSERT_EQ(TestHarness_GetFeedbackConvergenceCount(), 1)
        << "the false lock lands in-band (44761*2=89522, 1.5% off nominal, "
           "within the ±2% band) at its own (wrong) shift and earns one "
           "convergence sample";

    // Sample 2: the true rate (88200) interpreted through the wrong shift
    // (176400) — band-rejected, bare re-arm, which leaves the stray credit.
    auto trueRate = EncodeFourByteFeedback(nominal);
    TestHarness_FeedFeedbackSample(trueRate.data(), static_cast<int>(trueRate.size()));
    EXPECT_EQ(TestHarness_GetFeedbackDiscoveryState(), kDiscoveryUndiscovered);
    EXPECT_EQ(TestHarness_GetFeedbackAnomalyStreak(), 1);
    EXPECT_EQ(TestHarness_GetFeedbackConvergenceCount(), 1)
        << "B8 leaves the stray credit standing (streak 1, far below "
           "kTrustLossThreshold) — F-13 purges it at the NEXT lock, not "
           "at this bare re-arm";

    // Sample 3: 88200 again — re-locks shift 0. The shift-scoped purge fires: shift (0) !=
    // g_convergence_shift (1), purges the credit and the EMA seed, then
    // counts this sample.
    TestHarness_FeedFeedbackSample(trueRate.data(), static_cast<int>(trueRate.size()));
    ASSERT_EQ(TestHarness_GetFeedbackDiscoveryState(), kDiscoveryLocked);
    ASSERT_EQ(TestHarness_GetFeedbackShift(), 0);
    ASSERT_EQ(TestHarness_GetFeedbackConvergenceCount(), 1)
        << "F-13: purged (this re-lock is on a different shift than the "
           "credit accrued under), then this sample counted — net 1, not 2";
    EXPECT_NEAR(TestHarness_GetFeedbackSmoothedHz(), nominal, 1.0)
        << "the EMA must be re-seeded from THIS sample's correctly-"
           "interpreted rate (88200 Hz), not carry forward the wrong-lock "
           "sample's stale seed (89522 Hz, sample 1's in-band interpreted "
           "value — the EMA never held 176400; sample 2 was band-rejected "
           "before the EMA update ever ran), which the purge discards. "
           "Without the purge this would blend to ~89509 Hz "
           "(0.99*89522 + 0.01*88200), failing this bound";

    // 64 consecutive 88200 samples counted from the re-lock (not 63) reach trust.
    for (int i = 0; i < 62; i++) {
        TestHarness_FeedFeedbackSample(trueRate.data(), static_cast<int>(trueRate.size()));
    }
    EXPECT_FALSE(TestHarness_GetFeedbackTrusted())
        << "63 correct-shift samples counted (1 at the re-lock + 62 more) "
           "must not yet trust";
    TestHarness_FeedFeedbackSample(trueRate.data(), static_cast<int>(trueRate.size()));
    EXPECT_TRUE(TestHarness_GetFeedbackTrusted())
        << "the 64th correct-shift sample, exactly, must reach trust";
}

// =====================================================================
// The five native pins of the one-way latch, beyond the cases above.
// =====================================================================

// (a) One-way latch: once trusted, an unbounded out-of-band burst never
// clears g_feedback_trusted and never changes the held g_feedback_smoothed
// value (hold-last) — the core claim of the latch.
TEST_F(DiscernedCadenceTest, OneWayLatchSurvivesATenThousandSampleOutOfBandBurst) {
    const double nominal = 44100.0;
    TestHarness_SetSampleRateHz(static_cast<int>(nominal));
    TestHarness_SetFeedbackDiscoveryPermitted(1);
    TestHarness_ResetFeedbackTrustState();

    auto truthful = EncodeFourByteFeedback(nominal);
    for (int i = 0; i < 64; i++) {
        TestHarness_FeedFeedbackSample(truthful.data(), static_cast<int>(truthful.size()));
    }
    ASSERT_TRUE(TestHarness_GetFeedbackTrusted());
    const double heldHz = TestHarness_GetFeedbackSmoothedHz();

    auto outOfBand = EncodeFourByteFeedback(2.0 * nominal);
    for (int i = 0; i < 10000; i++) {
        TestHarness_FeedFeedbackSample(outOfBand.data(), static_cast<int>(outOfBand.size()));
        ASSERT_TRUE(TestHarness_GetFeedbackTrusted())
            << "STICKY-BAND: trust is a one-way latch — no rejection run, "
               "however long, clears it — sample " << i;
    }
    EXPECT_TRUE(TestHarness_GetFeedbackTrusted());
    EXPECT_DOUBLE_EQ(TestHarness_GetFeedbackSmoothedHz(), heldHz)
        << "hold-last (S2/INV-2): a trusted rejection updates diagnostics "
           "only — the sizer keeps pacing on the value trusted at "
           "convergence, never zeroed or drifted by a rejection";
}

// (b) Pre-trust re-arm still works under the one-way latch:
// a wrong provisional lock, band-rejected, bare re-arms discovery while
// untrusted, and recovery to trust still proceeds — the standalone
// restatement of what (xvii)/(xx) already prove.
TEST_F(DiscernedCadenceTest, PreTrustReArmStillWorksUnderTheOneWayLatch) {
    const double nominal = 44100.0;
    TestHarness_SetSampleRateHz(static_cast<int>(nominal));
    TestHarness_SetFeedbackDiscoveryPermitted(1);
    TestHarness_ResetFeedbackTrustState();

    auto previousRate = EncodeFourByteFeedback(0.5 * nominal);
    TestHarness_FeedFeedbackSample(previousRate.data(), static_cast<int>(previousRate.size()));
    ASSERT_EQ(TestHarness_GetFeedbackDiscoveryState(), kDiscoveryLocked);
    ASSERT_EQ(TestHarness_GetFeedbackShift(), 1);
    ASSERT_FALSE(TestHarness_GetFeedbackTrusted());

    auto truthful = EncodeFourByteFeedback(nominal);
    TestHarness_FeedFeedbackSample(truthful.data(), static_cast<int>(truthful.size()));
    EXPECT_EQ(TestHarness_GetFeedbackDiscoveryState(), kDiscoveryUndiscovered)
        << "a band-rejected LOCKED-but-not-yet-trusted sample must still "
           "bare re-arm under the one-way latch (S6, unchanged)";
    EXPECT_EQ(TestHarness_GetFeedbackShift(), 0);
    EXPECT_FALSE(TestHarness_GetFeedbackTrusted());

    for (int i = 0; i < 64; i++) {
        TestHarness_FeedFeedbackSample(truthful.data(), static_cast<int>(truthful.size()));
    }
    EXPECT_TRUE(TestHarness_GetFeedbackTrusted())
        << "recovery to trust after the pre-trust re-arm must still work";
}

// (c) ADAPTIVE/SYNC/no-sync no-op:
// a non-ASYNC open is driven through
// InitFeedbackDrainLocked's drain-inactive path, proving via the REAL
// production gate (DIRECT), that the feedback drain never activates for
// these classes, which is the ONLY reason g_feedback_trusted can never arm
// for them (its sole setter lives inside ProcessFeedbackSampleLocked,
// reached only via a reaped feedback URB, reached only when the drain is
// active).
TEST(FeedbackAllDacClasses, NonAsyncSyncTypeLeavesFeedbackDrainInactive) {
    // 0 = none, 2 = ADAPTIVE, 3 = SYNC — only 1 (ASYNC) activates the drain.
    for (int syncType : {0, 2, 3}) {
        TestHarness_SetFeedbackDiscoveryPermitted(0);
        TestHarness_ResetFeedbackTrustState();
        EXPECT_EQ(TestHarness_ConfigureFeedbackDrainForSyncType(syncType), 0)
            << "sync type " << syncType << " must leave the feedback drain inactive";
        EXPECT_FALSE(TestHarness_GetFeedbackTrusted()) << "sync type " << syncType;
        EXPECT_EQ(TestHarness_GetFeedbackDiscoveryState(), kDiscoveryNotPermitted)
            << "an inactive-drain open leaves discovery at its per-open reset "
               "default (INV-6), sync type " << syncType;
    }
    // Contrast: ASYNC (1) activates the drain — proves this helper (and the
    // gate it exercises) is not vacuously true for every input.
    TestHarness_ResetFeedbackTrustState();
    EXPECT_NE(TestHarness_ConfigureFeedbackDrainForSyncType(1), 0)
        << "sanity: ASYNC must activate the drain";
    TestHarness_ResetFeedbackTrustState();
}

// (d) DSD/DoP frame alignment survives the held-adaptive pacing
// (never falls back to nominal once trusted): every packet
// length ComputeNextIsoPacketLengthLocked
// returns while trusted is a whole multiple of bytesPerFrame, for a spread
// of in-band feedback values that vary the adaptive accumulator's per-packet
// frame count — the invariant DoP marker alternation (packed upstream, in
// PackDsdToDop) depends on.
TEST_F(DiscernedCadenceTest, DsdFrameAlignmentHoldsAcrossAdaptivePacketSizes) {
    const int bytesPerFrame = 12;  // e.g. DSD256 stereo, 6 bytes/channel
    TestHarness_SetBytesPerFrame(bytesPerFrame);
    TestHarness_SetMaxPacketSize(4096);
    TestHarness_SetPacketPeriodHz(8000);

    const double nominal = 176400.0;
    TestHarness_SetSampleRateHz(static_cast<int>(nominal));
    TestHarness_SetFeedbackDiscoveryPermitted(1);
    TestHarness_ResetFeedbackTrustState();

    auto sample = EncodeFourByteFeedback(nominal);
    for (int i = 0; i < 64; i++) {
        TestHarness_FeedFeedbackSample(sample.data(), static_cast<int>(sample.size()));
    }
    ASSERT_TRUE(TestHarness_GetFeedbackTrusted());

    const double ratesHz[] = {
        nominal * 0.99, nominal * 1.0, nominal * 1.01, nominal * 0.995, nominal * 1.015,
    };
    for (double r : ratesHz) {
        auto s = EncodeFourByteFeedback(r);
        TestHarness_FeedFeedbackSample(s.data(), static_cast<int>(s.size()));
        ASSERT_TRUE(TestHarness_GetFeedbackTrusted());
        int len = TestHarness_ComputeNextIsoPacketLength();
        EXPECT_EQ(len % bytesPerFrame, 0)
            << "packet length " << len << " is not a whole multiple of "
               "bytesPerFrame " << bytesPerFrame << " at feedback rate " << r
               << " — a partial-frame packet would desync the DoP marker sequence";
    }
}

// (e) divide-guard — NO RUNTIME PIN: a pin driven through
// TestHarness_SetBytesPerFrame would hit the harness's own std::max(1, raw)
// clamp, exercising the harness clamp — never the production guard — and would
// pass even with the :nativeOpenIsoOutput clamp removed. The guard
// is provably unreachable in production: nativeOpenIsoOutput fail-closes
// on bytes_per_frame <= 0 BEFORE the std::max assignment, and the
// window-cap divide in ComputeNextIsoPacketLengthLocked trusts the
// resulting g_bytes_per_frame >= 1 invariant. No production path can
// drive the clamp at runtime, so the correct pin is a source-grep presence
// check on both open-time enforcers (fail-close + clamp) in
// StickyFollowerSourceGrepTest.kt.

// (xvi) TestHarness_FillDiagnosticsArray write-through proof:
// seed state/shift/arrived-width via direct pokes, fill, assert
// indices 32-34 read back exactly the seeded values — proving the native
// side actually WRITES these indices.
TEST(DiscernedCadenceDiagnostics, IndicesThirtyTwoToThirtyFourReadBackSeededValues) {
    TestHarness_SetDiagFeedbackWidthArrived(3);
    TestHarness_SetFeedbackShift(-2);
    TestHarness_SetFeedbackDiscoveryState(kDiscoveryLocked);

    jlong buf[38] = {};
    TestHarness_FillDiagnosticsArray(buf, 38);

    EXPECT_EQ(buf[32], 3);
    EXPECT_EQ(buf[33], -2);
    EXPECT_EQ(buf[34], kDiscoveryLocked);

    // Cleanup — registration order is not guaranteed across TEST macros.
    TestHarness_SetDiagFeedbackWidthArrived(0);
    TestHarness_SetFeedbackShift(0);
    TestHarness_SetFeedbackDiscoveryState(kDiscoveryNotPermitted);
}

// =====================================================================
// wMaxPacketSize is decoded once
// =====================================================================

namespace {

// Drives the REAL nativeOpenIsoOutput on /dev/null: every pre-ioctl check runs and the geometry is
// stored; the SET_INTERFACE ioctl then fails typed (not a USB node), before any worker or URB exists.
int OpenOnDevNull(int maxPacketSize, int bytesPerFrame) {
    int fd = ::open("/dev/null", O_RDWR);
    EXPECT_GE(fd, 0);
    int ok = TestHarness_OpenIsoOutputOnFd(fd, maxPacketSize, bytesPerFrame);
    if (fd >= 0) ::close(fd);
    return ok;
}

}  // namespace

// TA1 (what tested): nativeOpenIsoOutput stores the max_packet_size it is given into g_max_packet_size
//   without decoding it again, for 2048 (0x0800), 3072 (0x0C00), 1024 and 708 -- the values Kotlin's single
//   decode (DescriptorScanner.normalizeMaxPacketSize) produces for a 2048-byte, a 3072-byte high-bandwidth,
//   a 1024-byte and a 708-byte endpoint.
// TA2 (user-observable): a DAC whose endpoint carries 2048 or 3072 bytes per interval (the DSD512 and
//   DSD1024 native geometries) opens with the packet buffer its descriptor promised; a second decode turned
//   2048 into a zero-byte allocation followed by a 64-byte write, and 3072 into 2048.
// TA3 (semantics): single decode site; USB 2.0 s.5.6.3
//   and UAC wMaxPacketSize encoding (bits 10:0 payload, 12:11 additional transactions).
TEST(OpenGeometry, DecodedPacketSizeReachesTheTransportUnchanged) {
    for (int size : {2048, 3072, 1024, 708}) {
        TestHarness_SetMaxPacketSize(-1);
        EXPECT_EQ(OpenOnDevNull(size, 8), 0) << "/dev/null is not a USB device; the open must fail at SET_INTERFACE";
        EXPECT_EQ(std::string(TestHarness_GetLastError()).rfind("setinterface_failed", 0), 0u)
            << "size " << size << ": the open must pass the geometry checks and stop at the ioctl; got "
            << TestHarness_GetLastError();
        EXPECT_EQ(TestHarness_GetMaxPacketSize(), size) << "the stored packet size must equal the size given";
    }
    TestHarness_SetMaxPacketSize(0);
}

// TA1 (what tested): nativeOpenIsoOutput refuses, typed, a max_packet_size smaller than one frame
//   (bytes_per_frame), with g_last_error "max_packet_size_below_one_frame" and a false return, before the
//   descriptor is duplicated or anything is allocated; a packet of exactly one frame is not refused.
// TA2 (user-observable): a geometry that cannot carry one whole frame ends in a refused open with a named
//   reason, never in a zero-byte allocation or a written-past buffer, so playback fails clean, not corrupt.
// TA3 (semantics): refuse the open typed, never allocate zero
//   bytes; Doctrine/charter.md fidelity truth -- no silent clamp of a stream the endpoint cannot carry.
TEST(OpenGeometry, PacketSmallerThanOneFrameIsRefusedTyped) {
    TestHarness_SetMaxPacketSize(-1);
    EXPECT_EQ(OpenOnDevNull(7, 8), 0);
    EXPECT_STREQ(TestHarness_GetLastError(), "max_packet_size_below_one_frame");
    EXPECT_EQ(TestHarness_GetMaxPacketSize(), 0)
        << "a refused open must leave no stored packet size (the transport was reset, nothing was stored)";

    // Contrast: exactly one frame passes the gate and reaches the SET_INTERFACE ioctl.
    EXPECT_EQ(OpenOnDevNull(8, 8), 0);
    EXPECT_EQ(std::string(TestHarness_GetLastError()).rfind("setinterface_failed", 0), 0u)
        << "one whole frame must not be refused; got " << TestHarness_GetLastError();
    TestHarness_SetMaxPacketSize(0);
}

// =====================================================================
// The packet clamp is witnessed
// =====================================================================

// TA1 (what tested): ComputeNextIsoPacketLengthLocked increments the per-open clamp counter exactly when it
//   cuts a packet down to g_max_packet_size, leaves it unchanged for a packet that fits, and the count
//   reads back at diagnostics index 35 through FillDiagnosticsArrayLocked.
// TA2 (user-observable): a stream sent in packets smaller than its rate asks for is counted in the
//   diagnostics rather than clamped silently, so the listener's export names the cut.
// TA3 (semantics): witness for the silent packet clamp;
//   Doctrine/charter.md -- never hide truth.
TEST(PacketClamp, ClampIsCountedAndReadsBackAtIndexThirtyFive) {
    TestHarness_SetBytesPerFrame(8);
    TestHarness_SetPacketPeriodHz(8000);
    TestHarness_SetSampleRateHz(192000);        // 24 frames = 192 bytes per packet
    TestHarness_ResetFeedbackTrustState();      // nominal integer path

    TestHarness_SetMaxPacketSize(4096);
    const long long base = TestHarness_GetDiagPacketClampCount();
    EXPECT_EQ(TestHarness_ComputeNextIsoPacketLength(), 192);
    EXPECT_EQ(TestHarness_GetDiagPacketClampCount(), base) << "a packet that fits must not be counted";

    TestHarness_SetMaxPacketSize(24);           // three frames fit
    EXPECT_EQ(TestHarness_ComputeNextIsoPacketLength(), 24);
    EXPECT_EQ(TestHarness_GetDiagPacketClampCount(), base + 1) << "a clamped packet must be counted";
    EXPECT_EQ(TestHarness_ComputeNextIsoPacketLength(), 24);
    EXPECT_EQ(TestHarness_GetDiagPacketClampCount(), base + 2);

    jlong buf[38] = {};
    TestHarness_FillDiagnosticsArray(buf, 38);
    EXPECT_EQ(buf[35], base + 2) << "diagnostics index 35 must carry the clamp count";

    TestHarness_SetMaxPacketSize(0);
}

// =====================================================================
// The DVC clamp count is witnessed at diagnostics index 36 (array length 37)
// =====================================================================

// TA1 (what tested): after one real ApplyGain over a constructed buffer in which exactly 3 of 4 S16 samples saturate (gain 2.0 on +20000, -20000, +30000 and 0), the harness's per-call witness reads 3
//   (TestHarness_GetLastGainDvcClamped: the harness brackets the counter and leaves it as found), the diagnostics array filled by the
//   real FillDiagnosticsArrayLocked carries, at index 36, the counter's value (unchanged by the bracketed call), the packet-clamp witness at 35 is untouched by the gain call, and a 36-slot buffer is REFUSED by the fill (len <
//   kDiagArrayLength leaves the array untouched: the version-skew guard of the array length).
// TA2 (user-observable): the listener's export names the digital volume control's clamps from the one index the transport reports them at; a stale 36-wide reader reads nothing rather than a shifted wrong value.
// TA3 (semantics): kDiagDvcClampCount = 36, kDiagArrayLength = 38 (index 37 is the capture-source bit); Doctrine/charter.md -- never hide truth.
TEST(DvcClampCount, ReadsBackAtIndexThirtySix_AndAShortArrayIsRefused) {
    TestHarness_SetNormLive(1.0f);
    const long long base = TestHarness_GetDiagDvcClampCount();
    const long long packetBase = TestHarness_GetDiagPacketClampCount();
    int16_t samples[4] = {20000, -20000, 30000, 0};
    TestHarness_ApplyGain(2, 0, 2.0f, 2.0f, 2, 4, 99ULL, reinterpret_cast<uint8_t*>(samples), sizeof(samples));
    EXPECT_EQ(TestHarness_GetLastGainDvcClamped(), 3) << "the call's three saturated samples are read through the harness's per-call witness";
    EXPECT_EQ(TestHarness_GetDiagDvcClampCount(), base) << "the harness brackets the counter: it leaves it as it found it";
    EXPECT_EQ(samples[0], 32767); EXPECT_EQ(samples[1], -32768); EXPECT_EQ(samples[2], 32767);

    jlong buf[38] = {};
    TestHarness_FillDiagnosticsArray(buf, 38);
    EXPECT_EQ(buf[36], base) << "diagnostics index 36 must carry the DVC clamp count (the counter itself: the harness does not leave a call's clamps in it)";
    EXPECT_EQ(buf[35], packetBase) << "the packet-clamp witness at 35 is untouched";

    jlong shortBuf[36];
    for (auto& v : shortBuf) v = -7;
    TestHarness_FillDiagnosticsArray(shortBuf, 36);
    for (jlong v : shortBuf) EXPECT_EQ(v, -7) << "a 36-wide array is refused: nothing is written";
}

// TA1: the S24_IN_32_LSB arm (LSB-justified 24-bit sample in an int32 slot, gain_shift_bits = -24) CLAMPS AND COUNTS at +/-2^23: samples {+6,000,000, -6,000,000, +2,000,000, 0} at gain 2.0 read back
//   {+8,388,607, -8,388,608, ~4,000,000 (dither +/-2), ~0} and the harness's per-call witness reads exactly 2; the same bytes at gain_shift_bits = 0 (the S32 arm) are NOT clamped (12,000,000 and
//   -12,000,000 survive, count 0), which is the positive control that -24 is what selects the 24-bit rails. Every output value lies inside [-2^23, 2^23 - 1].
// TA2: a listener on a DAC that takes 24 bits right-justified in 32 hears a boosted peak wrap around the 24-bit word (a +12,000,000 sample read as a negative value: a full-scale click) when the arm
//   multiplies in the full int32 range and the sink keeps the low 24 bits; the arm clamps at the rails and the export confesses the count.
// TA3: usb_iso_transport.cpp ApplyGain S24_IN_32_LSB arm (SetGainShiftEncoded: -N = LSB-justified, N effective bits); NativeUsbByteSink.gainShiftBits() (S24_IN_32_LSB -> -24); "no clipping goes unconfessed".
// Fails if: the LSB arm multiplies in full int32 with no 24-bit rail (the wrap), or clamps without counting.
TEST(DvcClampCount, S24In32LsbClampsAndCountsAtTheTwentyFourBitRails) {
    TestHarness_SetNormLive(1.0f);
    int32_t lsb[4] = {6000000, -6000000, 2000000, 0};
    TestHarness_ApplyGain(4, -24, 2.0f, 2.0f, 2, 8, 99ULL, reinterpret_cast<uint8_t*>(lsb), sizeof(lsb));
    EXPECT_EQ(TestHarness_GetLastGainDvcClamped(), 2) << "exactly the two boosted peaks saturate the 24-bit word";
    EXPECT_EQ(lsb[0], 8388607);
    EXPECT_EQ(lsb[1], -8388608);
    EXPECT_NEAR(lsb[2], 4000000, 2);
    EXPECT_NEAR(lsb[3], 0, 2);
    for (int32_t v : lsb) { EXPECT_LE(v, 8388607); EXPECT_GE(v, -8388608); }

    int32_t full[4] = {6000000, -6000000, 2000000, 0};   // POSITIVE CONTROL: the same bytes through the S32 arm are not 24-bit clamped
    TestHarness_ApplyGain(4, 0, 2.0f, 2.0f, 2, 8, 99ULL, reinterpret_cast<uint8_t*>(full), sizeof(full));
    EXPECT_EQ(TestHarness_GetLastGainDvcClamped(), 0);
    EXPECT_EQ(full[0], 12000000);
    EXPECT_EQ(full[1], -12000000);
}

// =====================================================================
// The digital normalization factor lands at the audible boundary byte (native, byte-exact, hard step).
//
// Hooks are DIRECT: the real SetNormalizationLive /
// Stage / Update / PromoteNewest helpers, the real ApplyGainAcrossPendingNorm the
// worker calls at assembly, the real reservoir (Append / Read with the worker's
// drained-before out-param / FlushReservoir), and the real JNI bodies for flush,
// marker clear, reconfigure and the three normalization entries. Expected bytes are
// hand-computed: the S32_LE arm is dither-exempt and truncating, so with samples that
// are multiples of 1024 and factors that are powers of two every expected sample is a
// literal below (or an explicit per-byte factor rule), never ApplyGain's own output.
//
// Per-test attestation (Doctrine/test_attestation_charter.md): each test carries its
// own TA1 / TA2 / TA3 and a "Fails if" naming the production line it pins.
//
// ON-DEVICE ONLY: this suite is compile-checked on the host and runs on the emulator or a
// device.
// =====================================================================

extern "C" {
// The three JNI entry points are exported by the transport object this binary links;
// declared here so the JNI-seam test calls the real bodies (JNIEnv and jclass unused).
void Java_com_voxmachinaaudio_player_audio_UsbIsoJniBridge_nativeSetNormalization(
        JNIEnv* env, jclass clazz, jfloat factor, jfloat ceiling);
void Java_com_voxmachinaaudio_player_audio_UsbIsoJniBridge_nativeStageNormalizationAtBoundary(
        JNIEnv* env, jclass clazz, jfloat factor, jfloat ceiling);
void Java_com_voxmachinaaudio_player_audio_UsbIsoJniBridge_nativeUpdatePendingNormalization(
        JNIEnv* env, jclass clazz, jfloat factor, jfloat ceiling);
}

namespace {

// S32_LE stereo (subslot 4, shift 0): EXEMPT from dither, truncating, so a sample s
// under effective gain g is trunc(s * g) exactly. Samples: 1024 * (i + 1), odd
// indices negated (i = 0..2*frames-1), i.e. 1024, -2048, 3072, -4096, 5120, ...
std::vector<uint8_t> MakeS32Stereo(int frames) {
    std::vector<uint8_t> buf(static_cast<size_t>(frames * 2 * 4));
    auto* s = reinterpret_cast<int32_t*>(buf.data());
    for (int i = 0; i < frames * 2; i++) {
        int32_t v = 1024 * (i + 1);                 // multiples of 1024: exact under powers of two
        s[i] = (i & 1) ? -v : v;
    }
    return buf;
}

// The rule the literals follow: double multiply, truncate toward zero.
int32_t ExpectS32(int32_t sample, float g) {
    double v = static_cast<double>(sample) * g;
    return static_cast<int32_t>(v);
}

std::vector<int32_t> AsS32(const std::vector<uint8_t>& bytes) {
    std::vector<int32_t> out(bytes.size() / 4);
    std::memcpy(out.data(), bytes.data(), out.size() * 4);
    return out;
}

// Run the worker's assembly-time call over one chunk at the given drain cursor.
void AssembleS32(std::vector<uint8_t>& buf, long long drainedBefore, float gl = 1.0f, float gr = 1.0f,
                 int channels = 2) {
    TestHarness_ApplyGainAcrossPendingNorm(/*subslotSize=*/4, /*gainShiftBits=*/0, gl, gr,
                                           /*channelCount=*/channels, /*bytesPerFrame=*/4 * channels,
                                           /*ditherSeed=*/777ULL, buf.data(),
                                           static_cast<int>(buf.size()), drainedBefore);
}

class TrueBoundaryNormTest : public ::testing::Test {
protected:
    void Reset() {
        TestHarness_SetNormLive(1.0f);
        TestHarness_ClearPendingNorm();
        TestHarness_SetCumulativeWrittenBytes(0);
        TestHarness_SetCumulativeDrainedBytes(0);
        TestHarness_SetReservoirFill(0);
    }
    void SetUp() override { Reset(); }
    void TearDown() override { Reset(); }
    // Stage a factor on a written-byte threshold exactly as the JNI does
    // (threshold = g_cumulative_written_bytes at the call).
    void StageAt(long long threshold, float factor) {
        TestHarness_SetCumulativeWrittenBytes(threshold);
        TestHarness_StageNormAtWritten(factor);
    }
};

}  // namespace

// TA1: the defect's shape with literal bytes. 8 frames of S32 stereo (64 bytes,
//   samples 1024, -2048, 3072, ... -16384). A LIVE write of the incoming factor 0.5
//   before assembly yields 512, -1024, 1536, -2048, 2560, -3072, 3584, -4096 over the
//   first eight samples (the outgoing track's bytes contaminated); a STAGED 0.5 on
//   threshold 32 (sample 8, mid-chunk) leaves samples 0..7 exactly as authored and
//   yields 4608, -5120, 5632, -6144, 6656, -7168, 7680, -8192 for samples 8..15.
// TA2: two consecutive tracks of differing normalization change level exactly where the
//   record changes, not up to 30 s early over the outgoing track's reservoir tail.
// TA3: byte-exact at the boundary byte, hard step; queue_charter section
//   TR6(a) item 5 / TR6(b) item 6.
// Fails if: ApplyGainAcrossPendingNorm's split (the `first_part` ApplyGain before the
//   promotion) is removed, or SetNormalizationLive is made to act on staged writes.
TEST_F(TrueBoundaryNormTest, G0LiveWriteContaminatesOutgoingBytesButStagedWriteSplitsAtTheThreshold) {
    const int frames = 8;
    const std::vector<uint8_t> original = MakeS32Stereo(frames);
    const std::vector<int32_t> authored = {1024, -2048, 3072, -4096, 5120, -6144, 7168, -8192,
                                           9216, -10240, 11264, -12288, 13312, -14336, 15360, -16384};
    ASSERT_EQ(AsS32(original), authored) << "fixture sanity: the authored samples";

    std::vector<uint8_t> live = original;
    TestHarness_SetNormLive(0.5f);
    AssembleS32(live, /*drainedBefore=*/0);
    const std::vector<int32_t> liveHead = {512, -1024, 1536, -2048, 2560, -3072, 3584, -4096};
    const std::vector<int32_t> liveSamples = AsS32(live);
    EXPECT_EQ(std::vector<int32_t>(liveSamples.begin(), liveSamples.begin() + 8), liveHead)
        << "G0: a live write reaches the outgoing track's bytes";
    TestHarness_SetNormLive(1.0f);

    std::vector<uint8_t> staged = original;
    StageAt(32, 0.5f);
    EXPECT_EQ(TestHarness_GetPendingNormCount(), 1);
    AssembleS32(staged, /*drainedBefore=*/0);
    const std::vector<int32_t> expected = {1024, -2048, 3072, -4096, 5120, -6144, 7168, -8192,
                                           4608, -5120, 5632, -6144, 6656, -7168, 7680, -8192};
    EXPECT_EQ(AsS32(staged), expected) << "factor 1.0 before byte 32, 0.5 from it";
    EXPECT_FLOAT_EQ(TestHarness_GetNormLive(), 0.5f) << "promoted at the split";
    EXPECT_EQ(TestHarness_GetPendingNormCount(), 0);
}

// TA1: a threshold AT a chunk start (threshold == drained_before) promotes before the
//   chunk and gains the whole chunk; a threshold in a LATER chunk leaves the earlier
//   chunk untouched (bytes equal the authored fixture) and stays queued until that
//   chunk is assembled. Chunks of 4 frames (32 bytes); threshold 32.
// TA2: the level change lands on the first byte of the new track whichever URB-sized
//   chunk it falls in; the outgoing track's last chunk is never touched.
// TA3: byte-exact at the boundary byte; the Frame-law check at nativeWrite* (usb_iso_transport.cpp, "Native-side frame law invariant").
// Fails if: the `threshold < drained_before + chunk_bytes` loop bound is changed to <= or the
//   promotion is applied to the earlier chunk.
TEST_F(TrueBoundaryNormTest, ThresholdAtChunkStartAndInALaterChunk) {
    const int frames = 4;
    std::vector<uint8_t> original = MakeS32Stereo(frames);
    const auto* in = reinterpret_cast<const int32_t*>(original.data());

    StageAt(32, 0.5f);
    std::vector<uint8_t> chunk0 = original;
    AssembleS32(chunk0, /*drainedBefore=*/0);
    EXPECT_EQ(chunk0, original) << "the chunk before the threshold is untouched";
    EXPECT_EQ(TestHarness_GetPendingNormCount(), 1) << "still queued";
    EXPECT_FLOAT_EQ(TestHarness_GetNormLive(), 1.0f);

    std::vector<uint8_t> chunk1 = original;
    AssembleS32(chunk1, /*drainedBefore=*/32);
    const auto* out = reinterpret_cast<const int32_t*>(chunk1.data());
    for (int i = 0; i < frames * 2; i++) EXPECT_EQ(out[i], ExpectS32(in[i], 0.5f));
    EXPECT_EQ(out[0], 512) << "hand: 1024 * 0.5";
    EXPECT_EQ(out[7], -4096) << "hand: -8192 * 0.5";
    EXPECT_EQ(TestHarness_GetPendingNormCount(), 0);
    EXPECT_FLOAT_EQ(TestHarness_GetNormLive(), 0.5f);
}

// TA1: with a DITHERED format (S16_LE, subslot 2) the split is byte-identical to the
//   un-split ApplyGain over the post-threshold bytes alone with the same seed: the
//   unity head consumes no dither, so the sequence is unchanged by the split. The
//   reference runs the levers at 0.5 with the factor reset to unity (the
//   product-on-the-lever shape).
// TA2: a dithered 16-bit track loses none of its dither decorrelation across a boundary
//   and gains none of a seam at it.
// TA3: arch.DSP.5 (dither unchanged); byte-exact at the boundary byte.
// Fails if: the split consumes or reseeds the dither stream (e.g. ApplyGain is called on the
//   unity head with a non-unity product).
TEST_F(TrueBoundaryNormTest, SplitOnADitheredFormatIsByteIdenticalToTheUnsplitApplyOverTheTail) {
    const int frames = 8;                      // S16 stereo: bpf 4, 32 bytes, threshold 16
    std::vector<uint8_t> original(frames * 4);
    auto* s = reinterpret_cast<int16_t*>(original.data());
    for (int i = 0; i < frames * 2; i++) s[i] = static_cast<int16_t>((i & 1) ? -(1000 + 37 * i) : (1000 + 37 * i));

    std::vector<uint8_t> split = original;
    StageAt(16, 0.5f);
    TestHarness_ApplyGainAcrossPendingNorm(2, 0, 1.0f, 1.0f, 2, 4, 4242ULL, split.data(), 32, /*drainedBefore=*/0);
    EXPECT_FLOAT_EQ(TestHarness_GetNormLive(), 0.5f) << "the split promoted 0.5 to live";

    TestHarness_SetNormLive(1.0f);
    std::vector<uint8_t> tail(original.begin() + 16, original.end());
    TestHarness_ApplyGain(2, 0, 0.5f, 0.5f, 2, 4, 4242ULL, tail.data(), 16);

    EXPECT_EQ(0, std::memcmp(split.data(), original.data(), 16)) << "head untouched";
    EXPECT_EQ(0, std::memcmp(split.data() + 16, tail.data(), 16))
        << "post-threshold bytes, dither included, equal the unsplit reference";
    EXPECT_NE(0, std::memcmp(split.data() + 16, original.data() + 16, 16)) << "sanity: the tail did change";
    TestHarness_SetNormLive(1.0f);
}

// TA1: a factor of exactly 1.0f leaves ApplyGain's output bit-identical to the pre-split
//   ApplyGain on the same input, levers and seed (non-unity levers on a dithered
//   24-in-32 format); levers 1.0 x staged 1.0 leave the buffer untouched; and the
//   bypass tests the PRODUCT: levers 2.0 x a staged 0.5 (product exactly 1.0) leave it
//   untouched, while levers 1.0 x 0.5 (a lever-only bypass would skip) DO act.
//   (The early return itself is not observable in bytes; the product test and the
//   JVM structural pin on ApplyGain's order hold it.)
// TA2: a swap between two tracks with no gain change leaves every byte, the dither and the
//   unity bypass exactly as before: no step, no added noise.
// TA3: no field changes meaning; arch.DSP.5 (dither unchanged); float product order.
// Fails if: the product becomes `lever + norm` or the bypass reads the lever alone.
TEST_F(TrueBoundaryNormTest, FactorExactlyOneIsBitIdenticalAndKeepsTheUnityBypass) {
    const int frames = 6;
    std::vector<uint8_t> original(frames * 2 * 4);
    for (size_t i = 0; i < original.size(); i++) original[i] = static_cast<uint8_t>(0x11 * (i % 13) + (i / 4));

    std::vector<uint8_t> reference = original;
    TestHarness_ApplyGain(4, 8, 0.9f, 0.95f, 2, 8, 12345ULL, reference.data(), static_cast<int>(reference.size()));

    std::vector<uint8_t> viaSplit = original;
    StageAt(0, 1.0f);
    TestHarness_ApplyGainAcrossPendingNorm(4, 8, 0.9f, 0.95f, 2, 8, 12345ULL, viaSplit.data(),
                                           static_cast<int>(viaSplit.size()), /*drainedBefore=*/0);
    EXPECT_EQ(viaSplit, reference) << "lever x 1.0f must be the lever bit-for-bit (dither sequence identical)";
    EXPECT_NE(viaSplit, original) << "sanity: the non-unity levers did act";

    std::vector<uint8_t> untouched = original;
    TestHarness_ApplyGainAcrossPendingNorm(4, 8, 1.0f, 1.0f, 2, 8, 12345ULL, untouched.data(),
                                           static_cast<int>(untouched.size()), /*drainedBefore=*/0);
    EXPECT_EQ(untouched, original) << "unity levers x 1.0f: untouched";

    // The product is what the bypass tests: 2.0 x 0.5 == 1.0 exactly.
    TestHarness_SetNormLive(0.5f);
    std::vector<uint8_t> productUnity = original;
    TestHarness_ApplyGainAcrossPendingNorm(4, 8, 2.0f, 2.0f, 2, 8, 12345ULL, productUnity.data(),
                                           static_cast<int>(productUnity.size()), /*drainedBefore=*/0);
    EXPECT_EQ(productUnity, original) << "levers 2.0 x factor 0.5 (product 1.0): untouched";

    // ...and unity levers do NOT bypass a non-unity factor.
    std::vector<uint8_t> factorActs = original;
    TestHarness_ApplyGainAcrossPendingNorm(4, 8, 1.0f, 1.0f, 2, 8, 12345ULL, factorActs.data(),
                                           static_cast<int>(factorActs.size()), /*drainedBefore=*/0);
    EXPECT_NE(factorActs, original) << "levers 1.0 x factor 0.5 must attenuate (the bypass tests the product)";
    TestHarness_SetNormLive(1.0f);
}

// TA1: stacked swaps -- two entries are promoted in FIFO order, each at its own threshold,
//   inside one 64-byte chunk: samples 0..3 at 1.0 (as authored), 4..11 at 0.5 (2560,
//   -3072, 3584, -4096, 4608, -5120, 5632, -6144), 12..15 at 0.25 (3328, -3584, 3840,
//   -4096); live ends at 0.25 and the FIFO is empty.
// TA2: a short track between two others is neither skipped nor smeared: each boundary
//   changes the level at its own byte.
// TA3: stacked swaps: one entry per marker, each promoted at its own threshold.
// Fails if: the loop promotes only the front entry or pops without applying the first_part.
TEST_F(TrueBoundaryNormTest, StackedEntriesPromoteInOrderAtTheirOwnThresholds) {
    const int frames = 8;
    std::vector<uint8_t> original = MakeS32Stereo(frames);
    StageAt(16, 0.5f);
    StageAt(48, 0.25f);
    EXPECT_EQ(TestHarness_GetPendingNormCount(), 2);

    std::vector<uint8_t> out = original;
    AssembleS32(out, /*drainedBefore=*/0);
    const std::vector<int32_t> expected = {1024, -2048, 3072, -4096,
                                           2560, -3072, 3584, -4096, 4608, -5120, 5632, -6144,
                                           3328, -3584, 3840, -4096};
    EXPECT_EQ(AsS32(out), expected);
    EXPECT_FLOAT_EQ(TestHarness_GetNormLive(), 0.25f);
    EXPECT_EQ(TestHarness_GetPendingNormCount(), 0);
}

// TA1 (what tested): marker loss, through the REAL JNI bodies -- with two entries pending,
//   nativeClearBoundaryMarkers leaves the FIFO and the live factor UNTOUCHED (the clear runs
//   on Main ahead of the pacing thread's flush; the outgoing tail is still on the wire),
//   and nativeFlushReservoir promotes the NEWEST entry and empties the FIFO; the bare
//   promotion is idempotent on an empty FIFO; FlushReservoir re-bases the drain cursor to
//   the re-based write cursor -- proved with a preset drain cursor (450) that is
//   INCONSISTENT with the post-flush write cursor (1000 - 400 = 600): deleting the re-base
//   leaves 450, not 600.
// TA2: a skip 5 s after a gapless commit re-levels at the cut, never a dispatch latency early
//   over the outgoing track's tail; nothing is left pending after the cut.
// TA3: the marker-loss rule (a pending factor
//   is promoted only when the bytes it waits behind cease to exist: flush, transport reset);
//   the comment at nativeClearBoundaryMarkers (UsbIsoJniBridge.kt:309: the clear keeps its marker-only meaning); queue_charter.md section TR6(b) item 6.
// Fails if: nativeClearBoundaryMarkers promotes, nativeFlushReservoir stops promoting, or
//   FlushReservoir's `g_cumulative_drained_bytes = g_cumulative_written_bytes` is removed.
TEST_F(TrueBoundaryNormTest, FlushPromotesTheNewestAndEmptiesTheFifoButTheClearDoesNot) {
    StageAt(100, 0.5f);
    StageAt(200, 0.25f);
    TestHarness_CallNativeClearBoundaryMarkers();
    EXPECT_FLOAT_EQ(TestHarness_GetNormLive(), 1.0f) << "the clear must not promote: the tail is still playing";
    EXPECT_EQ(TestHarness_GetPendingNormCount(), 2) << "the clear must leave the pending FIFO untouched";

    TestHarness_SetIntegrityEligible(0);
    EXPECT_EQ(TestHarness_CallNativeFlushReservoir(), 1);
    EXPECT_FLOAT_EQ(TestHarness_GetNormLive(), 0.25f) << "the flush promotes the newest entry -- the source already playing";
    EXPECT_EQ(TestHarness_GetPendingNormCount(), 0);
    TestHarness_PromoteNewestPendingNorm();         // empty: a no-op
    EXPECT_FLOAT_EQ(TestHarness_GetNormLive(), 0.25f);

    TestHarness_SetCumulativeWrittenBytes(1000);
    TestHarness_SetCumulativeDrainedBytes(450);
    TestHarness_SetReservoirFill(400);
    TestHarness_SetIntegrityEligible(0);
    TestHarness_CallFlushReservoir();               // written -> 600, fill 0
    EXPECT_EQ(TestHarness_GetCumulativeDrainedBytes(), 600)
        << "after a flush the drain cursor is re-based to the re-based write cursor";
}

// TA1: mono (channels == 1) reads gain_left only -- the staged factor multiplies the left
//   lever (0.5) and the right lever (0.125) is never consulted; the split lands at the mono
//   frame boundary (byte 16 = sample 4): samples 4096 * (i + 1) are 2048, 4096, 6144, 8192
//   (x0.5) then 5120, 6144, 7168, 8192 (x0.25) -- hand: 20480 * .25 = 5120 etc.
// TA2: a mono file's level changes at its boundary exactly as a stereo file's does.
// TA3: the mono rule (balance_right is never composed into a mono session).
// Fails if: the product reads gain_right for mono or the split misaligns on bpf 4.
TEST_F(TrueBoundaryNormTest, MonoReadsLeftLeverTimesTheFactor) {
    const int frames = 8;                      // S32 mono: bpf 4, 32 bytes, threshold 16
    std::vector<uint8_t> buf(frames * 4);
    auto* s = reinterpret_cast<int32_t*>(buf.data());
    for (int i = 0; i < frames; i++) s[i] = 4096 * (i + 1);

    StageAt(16, 0.5f);
    AssembleS32(buf, /*drainedBefore=*/0, /*gl=*/0.5f, /*gr=*/0.125f, /*channels=*/1);
    const std::vector<int32_t> expected = {2048, 4096, 6144, 8192, 5120, 6144, 7168, 8192};
    EXPECT_EQ(AsS32(buf), expected);
}

// TA1: levers stay live across the split, per channel: left lever 0.5, right lever
//   0.25, factor 0.5 staged at byte 32. Hand (samples 1024*(i+1), odd negated): head
//   L x0.5 / R x0.25 = 512, -512, 1536, -1024, 2560, -1536, 3584, -2048; tail
//   L x0.25 / R x0.125 = 2304, -1280, 2816, -1536, 3328, -1792, 3840, -2048.
// TA2: balance and volume trims keep their per-channel effect on both sides of a track
//   boundary; only the normalization step is added at the boundary.
// TA3: per-channel levers stay live; no field changes meaning.
// Fails if: the factor is applied to one channel only, or replaces the lever on the tail.
TEST_F(TrueBoundaryNormTest, LeversStayLivePerChannelAcrossTheSplit) {
    std::vector<uint8_t> buf = MakeS32Stereo(8);
    StageAt(32, 0.5f);
    AssembleS32(buf, /*drainedBefore=*/0, /*gl=*/0.5f, /*gr=*/0.25f);
    const std::vector<int32_t> expected = {512, -512, 1536, -1024, 2560, -1536, 3584, -2048,
                                           2304, -1280, 2816, -1536, 3328, -1792, 3840, -2048};
    EXPECT_EQ(AsS32(buf), expected);
}

// TA1: the diagnostics report the EFFECTIVE product lever x factor at indices 26/27: with
//   levers at unity and the factor 0.5 the field reads 0.5 * 65536 = 32768; at factor 1.0 it
//   reads 65536 (hand literals).
// TA2: the diagnostics card's "native gain" reading keeps its meaning (what multiplies the
//   samples now).
// TA3: no readout changes meaning; only its value becomes true.
// Fails if: FillDiagnosticsArrayLocked reads the lever without the factor.
TEST_F(TrueBoundaryNormTest, DiagnosticsReportTheEffectiveProduct) {
    jlong buf[38] = {};
    TestHarness_SetNormLive(0.5f);
    TestHarness_FillDiagnosticsArray(buf, 38);
    EXPECT_EQ(buf[26], 32768);
    EXPECT_EQ(buf[27], 32768);
    TestHarness_SetNormLive(1.0f);
    TestHarness_FillDiagnosticsArray(buf, 38);
    EXPECT_EQ(buf[26], 65536);
    EXPECT_EQ(buf[27], 65536);
}

namespace {
// The real open on [fd] with the geometry of TestHarness_OpenIsoOutputOnFd (48 kHz, stereo, 4-byte slots) and a caller-chosen in-flight figure.
bool OpenWithInflight(int fd, int maxPacketSize, int bytesPerFrame, int maxInflightMs) {
    return Java_com_voxmachinaaudio_player_audio_UsbIsoJniBridge_nativeOpenIsoOutput(
        nullptr, nullptr, fd, /*interface*/ 1, /*alt*/ 1, /*endpoint*/ 0x01, /*fb endpoint*/ 0,
        /*fb max packet*/ 0, /*fb interval*/ 1, /*sync*/ 0, maxPacketSize, /*rate*/ 48000,
        /*channels*/ 2, /*subslot*/ 4, bytesPerFrame, /*interval*/ 1, /*packet rate*/ 8000,
        /*fb size*/ 4, /*clock*/ 0, /*ac iface*/ 0, maxInflightMs, /*reservoir override*/ 0, /*domain*/ 0,
        /*gain shift*/ 0, /*integrity*/ 0, /*ckpt interval*/ 0, /*post delay*/ 0, /*retries*/ 1,
        /*force reset*/ JNI_FALSE, /*discovery*/ 0, /*capture iface*/ -1, /*capture alt*/ -1,
        /*capture ep*/ -1, /*capture max packet*/ 0, /*capture bytes per frame*/ 0, /*answering*/ 0) != JNI_FALSE;
}
}  // namespace

namespace {
// NativeRingFor: ReservoirCapacityFor through its pure JNI export: the ring native would hold for this rate, frame size and override.
int NativeRingFor(int sampleRateHz, int bytesPerFrame, int overrideBytes) {
    return Java_com_voxmachinaaudio_player_audio_UsbIsoJniBridge_nativeReservoirCapacityFor(
        nullptr, nullptr, sampleRateHz, bytesPerFrame, overrideBytes);
}
}  // namespace

// TA1 (what tested): the production capacity alignment the one sizing site calls -- the 384 kHz x
//   6-byte-frame geometry caps at 50 MB = 52,428,800 (NOT a multiple of 6) and the sized ring is
//   52,428,798 (hand literal); aligned input is unchanged; a zero frame size leaves the capacity as
//   given. The same 52,428,798 comes out of ReservoirCapacityFor (through its pure JNI export) at 384 kHz x
//   6-byte frames, with no override and with an override of INT_MAX (the open site's call to it is pinned
//   structurally in the JVM suite).
// TA2: a nearly-full reservoir can never accept a partial append that is not a whole frame, so
//   a staged threshold (and the marker beside it) never lands mid-frame.
// TA3: the Frame-law check at nativeWrite* (usb_iso_transport.cpp, "Native-side frame law invariant"): every append frame-aligned;
//   the held ring is frame-aligned, never above 50 MB.
// Fails if: AlignReservoirCapacityToFrame is dropped from ReservoirCapacityFor or its remainder
//   arithmetic changes.
TEST_F(TrueBoundaryNormTest, ReservoirCapacityIsFrameAlignedAtTheOneSizingSite) {
    constexpr int kCapBytes = 50 * 1024 * 1024;                      // the sizing site's 50 MB cap
    ASSERT_EQ(kCapBytes % 6, 2) << "the fixture needs a cap that is not a multiple of the frame";
    EXPECT_EQ(TestHarness_AlignReservoirCapacityToFrame(kCapBytes, 6), 52428798);
    EXPECT_EQ(TestHarness_AlignReservoirCapacityToFrame(52428798, 6), 52428798) << "aligned input is unchanged";
    EXPECT_EQ(TestHarness_AlignReservoirCapacityToFrame(1201, 0), 1201) << "no frame size: as given";

    // 384 kHz x 24-bit x 2 ch: 6-byte frames, 2304 bytes/ms, 60 s = 138,240,000 -> capped, then aligned.
    EXPECT_EQ(NativeRingFor(/*rate=*/384000, /*bytesPerFrame=*/6, /*override=*/0), 52428798);
    EXPECT_EQ(NativeRingFor(384000, 6, /*override=*/INT_MAX), 52428798);
}

// TA1 (what tested): ReservoirCapacityFor (native's one sizing function, reached through its pure JNI
//   export, which ceils bytes_per_ms) against hand-computed rings.
//   default = align(min(bytes_per_ms x 60000, 52,428,800)); result = override > default ?
//   align(min(override, 52,428,800)) : default. Geometries (rate, frame -> bytes_per_ms):
//   44.1 kHz/16/2 (4 B frame) = ceil(176.4) = 177 B/ms, default 10,620,000; 96/32/2 (8 B) = 768 B/ms,
//   default 46,080,000; 768/32/2 (8 B) = 6144 B/ms, default capped 52,428,800; 44.1 kHz x 6 B frame =
//   ceil(264.6) = 265 B/ms, default 15,900,000. Override cases: 0 -> default; below the default (5,242,880) -> default; equal to
//   the default -> default; one byte above -> aligns back to the default; one frame above -> exactly
//   that; above (20,971,520) -> exactly that; 20,000,000 at a 6-byte frame -> 19,999,998 (aligned);
//   above 50 MB (62,914,560) -> 52,428,800; one frame and one byte -> default; INT_MAX -> the cap; at
//   the capped 768 kHz default every override gives 52,428,800.
// TA2 (user-observable): the Reservoir Depth slider can only add depth -- a value at or below the
//   stream's default gives the default; above it gives exactly that ring up to 50 MB; nothing larger
//   than 50 MB is ever allocated, and the diagnostics readout names the same figure because it calls
//   this function.
// TA3: the ring is never smaller than the default and never larger than 50 MB, from one sizing site.
// Fails if: the default stops being the floor, the cap is not applied to the override, the alignment is
//   skipped on either branch, the 60 s / bytes-per-ms arithmetic changes, or INT_MAX overflows.
TEST(ReservoirCapacityForTest, SizesTheRingPerTheTrueReservoirInvariant) {
    constexpr int kCap = 50 * 1024 * 1024;   // 52,428,800
    ASSERT_EQ(kCap, 52428800);

    // 44.1 kHz / 16-bit / stereo.
    EXPECT_EQ(NativeRingFor(44100, 4, 0), 10620000) << "no override: the default";
    EXPECT_EQ(NativeRingFor(44100, 4, 5242880), 10620000) << "below the default: the default";
    EXPECT_EQ(NativeRingFor(44100, 4, 10620000), 10620000) << "equal to the default";
    EXPECT_EQ(NativeRingFor(44100, 4, 10620001), 10620000) << "one byte above: aligns back to the default";
    EXPECT_EQ(NativeRingFor(44100, 4, 10620004), 10620004) << "one frame above: exactly that";
    EXPECT_EQ(NativeRingFor(44100, 4, 20971520), 20971520) << "above the default: exactly that ring";
    EXPECT_EQ(NativeRingFor(44100, 4, 62914560), 52428800) << "above 50 MB: the cap";
    EXPECT_EQ(NativeRingFor(44100, 4, kCap), 52428800) << "exactly the cap";
    EXPECT_EQ(NativeRingFor(44100, 4, 4), 10620000) << "one frame: the default";
    EXPECT_EQ(NativeRingFor(44100, 4, 1), 10620000) << "one byte: the default";
    EXPECT_EQ(NativeRingFor(44100, 4, INT_MAX), 52428800) << "INT_MAX: the cap, no overflow";

    // 96 kHz / 32-bit / stereo: below 50 MB only the 50 MB stop acts.
    EXPECT_EQ(NativeRingFor(96000, 8, 0), 46080000);
    EXPECT_EQ(NativeRingFor(96000, 8, 20971520), 46080000);
    EXPECT_EQ(NativeRingFor(96000, 8, kCap), 52428800);
    EXPECT_EQ(NativeRingFor(96000, 8, INT_MAX), 52428800);

    // 768 kHz / 32-bit / stereo: the default is already the cap; no override changes it.
    EXPECT_EQ(NativeRingFor(768000, 8, 0), 52428800);
    EXPECT_EQ(NativeRingFor(768000, 8, 20971520), 52428800);
    EXPECT_EQ(NativeRingFor(768000, 8, INT_MAX), 52428800);

    // 6-byte frame (24-bit packed stereo): the default and the override both align down to whole frames.
    EXPECT_EQ(NativeRingFor(44100, 6, 0), 15900000);
    EXPECT_EQ(NativeRingFor(44100, 6, 15900000), 15900000);
    EXPECT_EQ(NativeRingFor(44100, 6, 20000000), 19999998) << "an override aligns to a whole frame";
    EXPECT_EQ(NativeRingFor(44100, 6, 62914560), 52428798) << "the cap aligns to a whole frame";
    EXPECT_EQ(NativeRingFor(44100, 6, 6), 15900000) << "one 6-byte frame: the default";
}

// TA1 (what tested): the REAL nativeGetReservoirCapacityBytes JNI body returns the reservoir's own
//   capacity: after InitReservoir(ReservoirCapacityFor(44100, 6, 0) = 15,900,000, 265) it reads 15,900,000
//   and equals TestHarness_GetReservoirCapacityBytes(); after a destroy and a re-init at the
//   ReservoirCapacityFor figure for an override of 20,000,000 (aligned to 19,999,998) it reads that
//   figure -- the held ring, not the default; after the reservoir is destroyed it reads 0.
// TA2: the Pipeline Card's INTEGRITY stage and the Advanced Diagnostics block stay on screen for
//   the whole session, because the integrity ledger is sized from the capacity native actually holds.
// TA3: the ledger is sized from native's own capacity; the ring is sized once, at open, and
//   never resized; charter.md fidelity truth (a
//   diagnostic never silently vanishes).
// Fails if: the getter reads a different field than g_reservoir.capacity_bytes, or InitReservoir stores
//   a capacity other than the one it is given.
TEST_F(TrueBoundaryNormTest, ReservoirCapacityGetterReadsTheHeldCapacity) {
    const int saved_bpf = TestHarness_GetBytesPerFrame();
    TestHarness_SetBytesPerFrame(6);
    const int defaultCap = NativeRingFor(/*rate=*/44100, /*bytesPerFrame=*/6, /*override=*/0);
    ASSERT_EQ(defaultCap, 15900000);
    TestHarness_InitReservoir(defaultCap, /*bytesPerMs=*/265);
    EXPECT_EQ(TestHarness_CallNativeGetReservoirCapacityBytes(), 15900000);
    EXPECT_EQ(TestHarness_CallNativeGetReservoirCapacityBytes(), TestHarness_GetReservoirCapacityBytes());
    TestHarness_DestroyReservoir();

    const int overrideCap = NativeRingFor(44100, 6, /*override=*/20000000);
    ASSERT_EQ(overrideCap, 19999998);
    TestHarness_InitReservoir(overrideCap, 265);
    EXPECT_EQ(TestHarness_GetReservoirCapacityBytes(), 19999998) << "the ring holds the sized figure";
    EXPECT_EQ(TestHarness_CallNativeGetReservoirCapacityBytes(), 19999998);
    EXPECT_EQ(TestHarness_CallNativeGetReservoirCapacityBytes(), TestHarness_GetReservoirCapacityBytes());
    TestHarness_DestroyReservoir();
    EXPECT_EQ(TestHarness_CallNativeGetReservoirCapacityBytes(), 0) << "no reservoir open reads 0";
    TestHarness_SetBytesPerFrame(saved_bpf);
}

// TA1 (what tested): the open stores the in-flight cap clamped at the assignment -- the real
//   nativeOpenIsoOutput driven on /dev/null (it fails typed at SET_INTERFACE after the budget block;
//   the real JNI export is called directly, as TestHarness_OpenIsoOutputOnFd fixes the figure at 100)
//   with max_inflight_ms 300 leaves g_max_inflight_ms at 100 (hand literal, kMaxInflightMs); 101 gives
//   100; 100 stays 100; 50 stays 50; 1 stays 1; 0 and -5 floor at 1.
// TA2 (user-observable): a synchronous DAC sends at most 100 ms ahead, as every other sync type does.
// TA3: one in-flight cap, 100 ms, clamped where the budget value is
//   assigned so every reader sees the clamped value.
// Fails if: the clamp is removed, is applied only to ADAPTIVE, or kMaxInflightMs is not 100.
TEST(OpenGeometry, InflightCapIsClampedToOneHundredAtTheAssignment) {
    const int cases[][2] = {{300, 100}, {101, 100}, {100, 100}, {50, 50}, {1, 1}, {0, 1}, {-5, 1}};
    for (const auto& c : cases) {
        int fd = ::open("/dev/null", O_RDWR);
        ASSERT_GE(fd, 0);
        EXPECT_FALSE(OpenWithInflight(fd, 1024, 8, c[0]))
            << "/dev/null is not a USB device; the open must fail at SET_INTERFACE";
        ::close(fd);
        EXPECT_EQ(TestHarness_GetMaxInflightMs(), c[1]) << "budget " << c[0] << " ms";
    }
    // Leave the cap as the other open tests expect it.
    int fd = ::open("/dev/null", O_RDWR);
    ASSERT_GE(fd, 0);
    TestHarness_OpenIsoOutputOnFd(fd, 1024, 8);
    ::close(fd);
    EXPECT_EQ(TestHarness_GetMaxInflightMs(), 100);
}

// TA1 (what tested): the sanitiser -- a positive finite factor passes unchanged; a finite
//   factor of 0 or below is clamped to the 1e-5 floor (-100 dB), never to unity; NaN and
//   +-infinity are clamped to unity.
// TA2: a corrupt gain tag that reaches the wire as zero or negative MUTES the track rather than
//   blasting it at full level; a tag that carries no level at all leaves the lever pair alone.
// TA3: Doctrine/charter.md fidelity truth (no inverted or NaN-poisoned samples on the wire);
//   floor, not unity, for a non-positive factor.
// Fails if: either clamp arm is swapped or removed.
TEST_F(TrueBoundaryNormTest, SanitizerFloorsANonPositiveFactorAndUnitiesANonFiniteOne) {
    EXPECT_FLOAT_EQ(TestHarness_SanitizeNormalizationFactor(0.5f), 0.5f);
    EXPECT_FLOAT_EQ(TestHarness_SanitizeNormalizationFactor(1.0f), 1.0f);
    EXPECT_FLOAT_EQ(TestHarness_SanitizeNormalizationFactor(0.0f), 1e-5f);
    EXPECT_FLOAT_EQ(TestHarness_SanitizeNormalizationFactor(-0.7f), 1e-5f);
    EXPECT_FLOAT_EQ(TestHarness_SanitizeNormalizationFactor(2e-6f), 2e-6f) << "below the floor but positive: kept";
    EXPECT_FLOAT_EQ(TestHarness_SanitizeNormalizationFactor(NAN), 1.0f);
    EXPECT_FLOAT_EQ(TestHarness_SanitizeNormalizationFactor(INFINITY), 1.0f);
    EXPECT_FLOAT_EQ(TestHarness_SanitizeNormalizationFactor(-INFINITY), 1.0f);
}

// TA1 (the JNI seam itself): the three REAL entry points route and sanitise -- SetNormalization
//   (-0.7) stores the 1e-5 floor live, (0.5) stores 0.5; StageNormalizationAtBoundary(NaN)
//   stages UNITY on the current written cursor and (0.0) stages the floor (promoted at the
//   split, observed as the live factor); UpdatePendingNormalization(+inf) with an EMPTY FIFO
//   writes unity live, and with a staged 0.5 on threshold 32 overwrites only that entry
//   (count stays 1, live stays unity, the tail is gained by 0.25 -- hand: sample 8 is
//   9216 * 0.25 = 2304).
// TA2: a corrupt tag mutes rather than blasts, and a late measurement re-levels the incoming
//   track only.
// TA3: the sanitiser sits at the JNI seam.
// Fails if: a JNI entry bypasses SanitizeNormalizationFactor or maps to the wrong helper.
TEST_F(TrueBoundaryNormTest, JniSeamSanitisesAndRoutesTheThreeEntries) {
    Java_com_voxmachinaaudio_player_audio_UsbIsoJniBridge_nativeSetNormalization(nullptr, nullptr, -0.7f, FLT_MAX);
    EXPECT_FLOAT_EQ(TestHarness_GetNormLive(), 1e-5f);
    Java_com_voxmachinaaudio_player_audio_UsbIsoJniBridge_nativeSetNormalization(nullptr, nullptr, 0.5f, FLT_MAX);
    EXPECT_FLOAT_EQ(TestHarness_GetNormLive(), 0.5f);
    TestHarness_SetNormLive(1.0f);

    Java_com_voxmachinaaudio_player_audio_UsbIsoJniBridge_nativeStageNormalizationAtBoundary(nullptr, nullptr, NAN, FLT_MAX);
    EXPECT_EQ(TestHarness_GetPendingNormCount(), 1);
    std::vector<uint8_t> buf = MakeS32Stereo(4);
    AssembleS32(buf, /*drainedBefore=*/0);
    EXPECT_FLOAT_EQ(TestHarness_GetNormLive(), 1.0f) << "NaN staged as unity";
    EXPECT_EQ(buf, MakeS32Stereo(4));

    Java_com_voxmachinaaudio_player_audio_UsbIsoJniBridge_nativeStageNormalizationAtBoundary(nullptr, nullptr, 0.0f, FLT_MAX);
    AssembleS32(buf, /*drainedBefore=*/0);
    EXPECT_FLOAT_EQ(TestHarness_GetNormLive(), 1e-5f) << "zero staged as the floor";
    TestHarness_SetNormLive(1.0f);
    TestHarness_ClearPendingNorm();

    TestHarness_SetNormLive(0.7f);                 // pre-set away from unity: a no-op update cannot pass
    Java_com_voxmachinaaudio_player_audio_UsbIsoJniBridge_nativeUpdatePendingNormalization(nullptr, nullptr, INFINITY, FLT_MAX);
    EXPECT_FLOAT_EQ(TestHarness_GetNormLive(), 1.0f) << "empty FIFO: a live write of the sanitised unity";

    TestHarness_SetCumulativeWrittenBytes(32);
    Java_com_voxmachinaaudio_player_audio_UsbIsoJniBridge_nativeStageNormalizationAtBoundary(nullptr, nullptr, 0.5f, FLT_MAX);
    Java_com_voxmachinaaudio_player_audio_UsbIsoJniBridge_nativeUpdatePendingNormalization(nullptr, nullptr, 0.25f, FLT_MAX);
    EXPECT_EQ(TestHarness_GetPendingNormCount(), 1);
    EXPECT_FLOAT_EQ(TestHarness_GetNormLive(), 1.0f);
    std::vector<uint8_t> two = MakeS32Stereo(8);
    AssembleS32(two, /*drainedBefore=*/0);
    EXPECT_EQ(AsS32(two)[8], 2304) << "hand: 9216 * 0.25";
    EXPECT_EQ(AsS32(two)[7], -8192) << "head untouched";
}

// TA1: nativeUpdatePendingNormalization (the helper) overwrites the NEWEST entry only -- the
//   older one is promoted unchanged at its own threshold -- and is a live write when the FIFO
//   is empty. Stage 0.5 at 16 and 0.25 at 48, update to 0.125: samples 4..11 carry 0.5
//   (2560, -3072, 3584, -4096, 4608, -5120, 5632, -6144), samples 12..15 carry 0.125
//   (1664, -1792, 1920, -2048).
// TA2: a late measurement re-levels the incoming track only; the track between is unharmed.
// TA3: one owner for the pending write.
// Fails if: UpdatePendingNormalizationLocked writes front() or live while entries exist.
TEST_F(TrueBoundaryNormTest, UpdatePendingOverwritesTheNewestOnlyAndFallsBackToLive) {
    TestHarness_UpdatePendingNorm(0.7f);
    EXPECT_FLOAT_EQ(TestHarness_GetNormLive(), 0.7f) << "empty FIFO: a live write";
    EXPECT_EQ(TestHarness_GetPendingNormCount(), 0);
    TestHarness_SetNormLive(1.0f);

    std::vector<uint8_t> out = MakeS32Stereo(8);
    StageAt(16, 0.5f);
    StageAt(48, 0.25f);
    TestHarness_UpdatePendingNorm(0.125f);
    EXPECT_EQ(TestHarness_GetPendingNormCount(), 2) << "an update adds nothing";
    EXPECT_FLOAT_EQ(TestHarness_GetNormLive(), 1.0f) << "an update with entries pending is not live";

    AssembleS32(out, /*drainedBefore=*/0);
    const std::vector<int32_t> expected = {1024, -2048, 3072, -4096,
                                           2560, -3072, 3584, -4096, 4608, -5120, 5632, -6144,
                                           1664, -1792, 1920, -2048};
    EXPECT_EQ(AsS32(out), expected);
}

// ---------------------------------------------------------------------
// The real-reservoir coherence proofs and the
// threshold edge cases (stale, equal pair, mid-frame).
// ---------------------------------------------------------------------

namespace {

// Hand rule: byte b of the concatenated stream carries `factor_at(b)` (S32 samples,
// double multiply, truncate) -- NOT ApplyGain as an oracle.
std::vector<uint8_t> ExpectS32Stream(const std::vector<uint8_t>& stream,
                                     const std::function<float(long long)>& factor_at) {
    std::vector<uint8_t> expected(stream.size());
    const auto* in = reinterpret_cast<const int32_t*>(stream.data());
    auto* out = reinterpret_cast<int32_t*>(expected.data());
    for (size_t i = 0; i < stream.size() / 4; i++) {
        out[i] = ExpectS32(in[i], factor_at(static_cast<long long>(i * 4)));
    }
    return expected;
}

// Drain the REAL reservoir in chunks of `chunk` bytes through the worker's out-param,
// running the REAL assembly-time promotion on each, and return the concatenated bytes.
std::vector<uint8_t> DrainAndAssembleS32(int chunk) {
    std::vector<uint8_t> assembled;
    std::vector<uint8_t> buf(static_cast<size_t>(chunk));
    for (;;) {
        long long drained_before = -1;
        int actual_read = TestHarness_ReadFromReservoir(buf.data(), chunk, &drained_before);
        if (actual_read <= 0) break;
        EXPECT_EQ(drained_before, static_cast<long long>(assembled.size()))
            << "the REAL drain cursor advances by exactly the bytes handed out";
        // The worker passes actual_read, not the requested chunk size.
        TestHarness_ApplyGainAcrossPendingNorm(4, 0, 1.0f, 1.0f, 2, 8, 777ULL,
                                               buf.data(), actual_read, drained_before);
        assembled.insert(assembled.end(), buf.begin(), buf.begin() + actual_read);
    }
    return assembled;
}

}  // namespace

// TA1: the whole chain the worker runs, on the REAL reservoir, with no cursor
//   setter in the body -- Append N=40 bytes of track A, STAGE through the real stage path
//   (threshold read from the REAL written cursor under the reservoir mutex), Append M=56 bytes
//   of track B, Read in 24-byte chunks that straddle N through the real out-param,
//   ApplyGainAcrossPendingNorm on each with actual_read -- every byte before N carries 1.0
//   and every byte from N carries 0.5, against the hand rule.
// TA2: a gapless boundary changes level at exactly the boundary byte through the same reservoir
//   path the transport uses, with chunking that does not align to the boundary.
// TA3: threshold in written-byte units == drain cursor in the same units.
// Fails if: ReadFromReservoir's drained_before capture/increment, the stage's written-cursor
//   read, or the promotion split is wrong or removed.
TEST_F(TrueBoundaryNormTest, RealReservoirStageFromTheRealWrittenCursorIsByteExactAtN) {
    TestHarness_InitReservoir(/*capacityBytes=*/256, /*bytesPerMs=*/8);   // S32 stereo, bpf 8
    const int N = 40;                              // 5 frames of track A
    const int M = 56;                              // 7 frames of track B
    std::vector<uint8_t> trackA = MakeS32Stereo(N / 8);
    std::vector<uint8_t> trackB = MakeS32Stereo(M / 8);
    for (auto& b : trackB) b ^= 0x10;              // a different pattern, so A and B are distinguishable

    EXPECT_EQ(TestHarness_AppendToReservoir(trackA.data(), N), N);
    EXPECT_EQ(TestHarness_GetCumulativeWrittenBytes(), N) << "the REAL written cursor stands at N";
    TestHarness_StageNormAtWritten(0.5f);          // the TR6(a) stage, from the REAL cursor
    EXPECT_EQ(TestHarness_GetPendingNormCount(), 1);
    EXPECT_EQ(TestHarness_AppendToReservoir(trackB.data(), M), M);
    EXPECT_EQ(TestHarness_GetCumulativeWrittenBytes(), N + M);

    std::vector<uint8_t> stream(trackA);
    stream.insert(stream.end(), trackB.begin(), trackB.end());
    // Chunks of 24 bytes (3 frames): [0,24) [24,48) straddles N=40, [48,72), [72,96).
    std::vector<uint8_t> assembled = DrainAndAssembleS32(24);
    ASSERT_EQ(assembled.size(), stream.size());
    std::vector<uint8_t> expected = ExpectS32Stream(stream, [N](long long b) { return b < N ? 1.0f : 0.5f; });
    EXPECT_EQ(assembled, expected) << "byte-exact at N through the real reservoir";
    EXPECT_EQ(0, std::memcmp(assembled.data(), trackA.data(), N)) << "track A untouched";
    EXPECT_EQ(TestHarness_GetPendingNormCount(), 0);
    EXPECT_FLOAT_EQ(TestHarness_GetNormLive(), 0.5f);
    EXPECT_EQ(TestHarness_GetCumulativeDrainedBytes(), N + M) << "written == drained once empty";
    TestHarness_DestroyReservoir();
}

// TA1 (the flush half, through the REAL JNI flush with no cursor setter): Append A
//   (40) and B (56), Stage on A's end (threshold 40), Read one 24-byte chunk (below the
//   threshold, factor 1.0, entry queued), then nativeFlushReservoir (re-base + promote-newest +
//   FIFO emptied): written and drained cursors both read 24, the FIFO is empty, live is 0.5;
//   a 32-byte post-flush chunk [24,56) -- which the stale threshold 40 would have split at byte
//   16 -- starts at drained_before 24 and carries 0.5 on EVERY byte against the hand rule. (The
//   re-base arithmetic itself is pinned by the preset-cursor test above: with consistent
//   cursors it is a numerical no-op, so this test proves the promote and the dead stale
//   threshold, not the re-base.)
// TA2: a seek after a gapless commit plays the seek target at the incoming track's level from its
//   first byte, not split at a threshold that belonged to bytes already thrown away.
// TA3: flush: the waited-behind bytes cease to exist, promote-newest.
// Fails if: nativeFlushReservoir stops promoting/clearing the FIFO (the stale entry would split
//   the post-flush chunk or the head would play at 1.0).
TEST_F(TrueBoundaryNormTest, RealReservoirFlushPromotesAndTheFirstPostFlushChunkCarriesTheNewest) {
    TestHarness_InitReservoir(/*capacityBytes=*/256, /*bytesPerMs=*/8);
    const int N = 40, M = 56;
    std::vector<uint8_t> trackA = MakeS32Stereo(N / 8);
    std::vector<uint8_t> trackB = MakeS32Stereo(M / 8);
    EXPECT_EQ(TestHarness_AppendToReservoir(trackA.data(), N), N);
    TestHarness_StageNormAtWritten(0.5f);          // threshold 40
    EXPECT_EQ(TestHarness_AppendToReservoir(trackB.data(), M), M);

    std::vector<uint8_t> chunk(24);
    long long drained_before = -1;
    ASSERT_EQ(TestHarness_ReadFromReservoir(chunk.data(), 24, &drained_before), 24);
    EXPECT_EQ(drained_before, 0);
    TestHarness_ApplyGainAcrossPendingNorm(4, 0, 1.0f, 1.0f, 2, 8, 777ULL, chunk.data(), 24, drained_before);
    EXPECT_EQ(0, std::memcmp(chunk.data(), trackA.data(), 24));
    EXPECT_EQ(TestHarness_GetPendingNormCount(), 1);

    TestHarness_SetIntegrityEligible(0);
    EXPECT_EQ(TestHarness_CallNativeFlushReservoir(), 1);   // fill 72 flushed: written 96 -> 24
    EXPECT_EQ(TestHarness_GetCumulativeWrittenBytes(), 24);
    EXPECT_EQ(TestHarness_GetCumulativeDrainedBytes(), 24);
    EXPECT_EQ(TestHarness_GetPendingNormCount(), 0) << "the stale threshold is gone";
    EXPECT_FLOAT_EQ(TestHarness_GetNormLive(), 0.5f) << "the newest factor is live";

    std::vector<uint8_t> trackC = MakeS32Stereo(4);
    for (auto& b : trackC) b ^= 0x20;
    EXPECT_EQ(TestHarness_AppendToReservoir(trackC.data(), 32), 32);
    std::vector<uint8_t> post(32);
    ASSERT_EQ(TestHarness_ReadFromReservoir(post.data(), 32, &drained_before), 32);
    EXPECT_EQ(drained_before, 24) << "the first post-flush chunk starts at the re-based cursor";
    TestHarness_ApplyGainAcrossPendingNorm(4, 0, 1.0f, 1.0f, 2, 8, 777ULL, post.data(), 32, drained_before);
    std::vector<uint8_t> expected = ExpectS32Stream(trackC, [](long long) { return 0.5f; });
    EXPECT_EQ(post, expected) << "every post-flush byte, including [0,16), carries the promoted newest 0.5";
    TestHarness_DestroyReservoir();
}

// =====================================================================
// The reservoir contract the Sealed Witness's worker relies on.
//
// The worker classifies each chunk by norm_drained_before (the true drain cursor ReadFromReservoir
// captures inside its hold) and by the arm watermark, which the arm, the bump and the flush all store in
// those same real drain units. These tests drive the REAL reservoir, the REAL bump and the REAL flush
// SEQUENTIALLY (the idiom of the flush test above) and assert the coordinate contract with literals.
//
// DISCLOSED LIMIT (all three tests): a sequential test proves the contract; it cannot stage the
// interleave of a bump landing between a read and the worker's next step. That interleave
// is unreachable by construction: no second persistent cursor exists to fall out of
// step. No replica of the worker's step is written here; the worker glue's order is pinned by
// SingleHoldSourceGrepTest. The window arithmetic itself is inline in the worker and is not extracted,
// so each test asserts the three window facts (below / straddle offset / at-or-above)
// from the real chunk positions and the real watermark.
// =====================================================================

class SingleHoldContractTest : public ::testing::Test {
protected:
    void SetUp() override {
        TestHarness_SetIntegrityEligible(1);
        TestHarness_SetCumulativeWrittenBytes(0);
        TestHarness_SetCumulativeDrainedBytes(0);
        TestHarness_SetReservoirFill(0);
        TestHarness_InitReservoir(/*capacityBytes=*/256, /*bytesPerMs=*/8);
    }
    void TearDown() override {
        TestHarness_DestroyReservoir();
        TestHarness_SetIntegrityEligible(0);
        TestHarness_SetCumulativeWrittenBytes(0);
        TestHarness_SetCumulativeDrainedBytes(0);
        TestHarness_ReplicatedSessionOpenReset();  // watermark back to -1, live generation to 0
    }
};

// TA1: Append track A (96 bytes), read one 24-byte chunk (drained_before 0; written 96, drained 24, fill 72),
//   then the REAL BumpIntegrityGenerationOnly: the watermark reads 96 (= written, real drain units, not
//   written + fill) and the drain cursor still reads 24. The rest of A drains as one 72-byte read starting
//   at 24: its end (96) is at or below the watermark, wholly the old generation. Then track B (32 bytes) is
//   appended: the written cursor before the append equals the watermark exactly, and B's first read starts
//   at drained_before == watermark (at or above it, wholly the new generation), with B's own bytes.
// TA2: after a gapless track change the old track's last bytes are never counted into the new track's
//   integrity evidence, and the new track's first byte is: the Sealed Witness reads VERIFIED across the
//   change instead of a false MISMATCH on a clean stream.
// TA3: queue_charter TR6(c): the
//   bump stores the watermark in real drain units, the old tail lies below it, every later append at or
//   above it. Limit: sequential; it cannot stage a bump landing between a read and the worker's next step
//   (unreachable by construction).
// Fails if: the bump stores written + fill (the new track's head would fall below the watermark and go
//   unhashed), or stores less than written (the old tail would be hashed), or moves the drain cursor.
TEST_F(SingleHoldContractTest, ReadThenBumpPutsTheOldTailBelowTheWatermarkAndTheFirstNewByteAtIt) {
    const int A = 96, B = 32;
    std::vector<uint8_t> trackA = MakeS32Stereo(A / 8);
    std::vector<uint8_t> trackB = MakeS32Stereo(B / 8);
    for (auto& b : trackB) b ^= 0x10;               // distinguishable from A
    ASSERT_EQ(TestHarness_AppendToReservoir(trackA.data(), A), A);

    std::vector<uint8_t> first(24);
    long long drained_before = -1;
    ASSERT_EQ(TestHarness_ReadFromReservoir(first.data(), 24, &drained_before), 24);
    EXPECT_EQ(drained_before, 0);
    EXPECT_EQ(TestHarness_GetCumulativeDrainedBytes(), 24);

    TestHarness_CallBumpIntegrityGenerationOnly();  // DIRECT -- the real bump, fill is 72 here
    const long long wm = TestHarness_GetArmWatermark();
    EXPECT_EQ(wm, 96) << "the watermark is the written cursor in drain units, not written + fill (168)";
    EXPECT_EQ(TestHarness_GetCumulativeDrainedBytes(), 24) << "the bump moves no drain cursor";

    // The old track's tail, drained after the bump: [24, 96) -- wholly below (or at) the watermark.
    std::vector<uint8_t> tail(72);
    ASSERT_EQ(TestHarness_ReadFromReservoir(tail.data(), 72, &drained_before), 72);
    EXPECT_EQ(drained_before, 24);
    EXPECT_LE(drained_before + 72, wm) << "the old tail lies wholly below the bump's watermark";
    EXPECT_EQ(0, std::memcmp(tail.data(), trackA.data() + 24, 72)) << "and those bytes are track A's";

    // The first byte appended after the bump lands at the watermark exactly.
    EXPECT_EQ(TestHarness_GetCumulativeWrittenBytes(), wm) << "the next appended byte's position IS the watermark";
    ASSERT_EQ(TestHarness_AppendToReservoir(trackB.data(), B), B);
    std::vector<uint8_t> head(32);
    ASSERT_EQ(TestHarness_ReadFromReservoir(head.data(), 32, &drained_before), 32);
    EXPECT_EQ(drained_before, wm) << "the first new-track chunk starts at the watermark: wholly at or above it";
    EXPECT_EQ(0, std::memcmp(head.data(), trackB.data(), 32)) << "and it is track B's first byte onward";
}

// TA1: Append track A (40 bytes: fill 40), the REAL bump (watermark 40, the written cursor in drain units),
//   then append track B (56 bytes) and drain in 24-byte chunks. Chunk 0 starts at 0 (end 24 <= 40: wholly
//   below); chunk 1 starts at 24 (end 48): it straddles the watermark and the window offset into it is
//   watermark - chunk_start = 16, and the byte at that offset is track B's first byte; chunk 2 starts at 48
//   (>= 40: wholly at or above). The three starts are the real drain cursor as ReadFromReservoir captured it.
// TA2: on a track change that happens mid-chunk the witness counts the old track's last 16 bytes out and the
//   new track's first 8 in, to the byte, so a clean gapless stream reads VERIFIED across the seam.
// TA3: queue_charter TR6(c) Case C. Limit: sequential; the
//   window arithmetic is inline in the worker (not extracted), so the offset is the
//   hand figure watermark - drained_before computed from the real values, not the worker's own expression.
// Fails if: the bump's watermark moves off written (40), or the true cursor captured by the read is shifted
//   (the straddle would land at a different offset and the byte at the offset would not be B's first).
TEST_F(SingleHoldContractTest, BumpThenReadPlacesTheStraddleOffsetAtWatermarkMinusChunkStart) {
    const int A = 40, B = 56;
    std::vector<uint8_t> trackA = MakeS32Stereo(A / 8);
    std::vector<uint8_t> trackB = MakeS32Stereo(B / 8);
    for (auto& b : trackB) b ^= 0x10;
    ASSERT_EQ(TestHarness_AppendToReservoir(trackA.data(), A), A);   // fill 40 at the bump

    TestHarness_CallBumpIntegrityGenerationOnly();  // DIRECT
    const long long wm = TestHarness_GetArmWatermark();
    EXPECT_EQ(wm, 40);
    ASSERT_EQ(TestHarness_AppendToReservoir(trackB.data(), B), B);

    std::vector<uint8_t> c0(24), c1(24), c2(24);
    long long s0 = -1, s1 = -1, s2 = -1;
    ASSERT_EQ(TestHarness_ReadFromReservoir(c0.data(), 24, &s0), 24);
    ASSERT_EQ(TestHarness_ReadFromReservoir(c1.data(), 24, &s1), 24);
    ASSERT_EQ(TestHarness_ReadFromReservoir(c2.data(), 24, &s2), 24);
    EXPECT_EQ(s0, 0);
    EXPECT_EQ(s1, 24);
    EXPECT_EQ(s2, 48);

    EXPECT_LE(s0 + 24, wm) << "chunk 0 [0,24) lies wholly below the watermark (old track)";
    EXPECT_LT(s1, wm);
    EXPECT_GT(s1 + 24, wm) << "chunk 1 [24,48) straddles the watermark";
    EXPECT_EQ(wm - s1, 16) << "the straddle's window offset is watermark - chunk_start";
    EXPECT_GE(s2, wm) << "chunk 2 [48,72) lies wholly at or above the watermark (new track)";

    // The byte at the straddle offset is track B's first byte; the 16 before it are track A's last.
    EXPECT_EQ(0, std::memcmp(c1.data(), trackA.data() + 24, 16)) << "the 16 bytes below the offset are track A's tail";
    EXPECT_EQ(0, std::memcmp(c1.data() + 16, trackB.data(), 8)) << "the byte at the offset is track B's first";
    EXPECT_EQ(0, std::memcmp(c2.data(), trackB.data() + 8, 24));
}

// TA1: Append 96 bytes, read one 24-byte chunk (written 96, drained 24, fill 72), then the REAL
//   FlushReservoir with integrity eligible: the 72 resident bytes are discarded, the written cursor re-bases
//   to 24, the true drain cursor reads 24, and the watermark reads 24 -- all three equal. The next chunk
//   appended after the flush starts at drained_before == watermark (wholly at or above it).
// TA2: after a seek the new position is counted into the witness from its first byte on, and nothing of the
//   discarded pre-seek bytes is; the witness reads VERIFIED over the seeked stretch.
// TA3: the flush stores the watermark in real drain
//   units.
//   Limit: sequential; a flush landing between a read and the worker's next step is, at worst, the one chunk
//   in flight classified Case A and skipped, not staged here.
// Fails if: the flush stores a watermark other than the re-based written cursor, or the true drain cursor
//   is not re-based to it.
TEST_F(SingleHoldContractTest, ReadThenFlushLeavesTheWatermarkTheTrueDrainCursorAndTheWrittenCursorEqual) {
    const int A = 96;
    std::vector<uint8_t> trackA = MakeS32Stereo(A / 8);
    ASSERT_EQ(TestHarness_AppendToReservoir(trackA.data(), A), A);
    std::vector<uint8_t> first(24);
    long long drained_before = -1;
    ASSERT_EQ(TestHarness_ReadFromReservoir(first.data(), 24, &drained_before), 24);
    EXPECT_EQ(TestHarness_GetCumulativeWrittenBytes(), 96);
    EXPECT_EQ(TestHarness_GetCumulativeDrainedBytes(), 24);

    TestHarness_CallFlushReservoir();  // DIRECT -- the real flush (eligible)

    EXPECT_EQ(TestHarness_GetCumulativeWrittenBytes(), 24) << "72 resident bytes discarded: written re-bases 96 -> 24";
    EXPECT_EQ(TestHarness_GetCumulativeDrainedBytes(), 24);
    EXPECT_EQ(TestHarness_GetArmWatermark(), 24) << "the watermark is the re-based cursor, in drain units";
    EXPECT_EQ(TestHarness_GetArmWatermark(), TestHarness_GetCumulativeDrainedBytes());
    EXPECT_EQ(TestHarness_GetArmWatermark(), TestHarness_GetCumulativeWrittenBytes());

    std::vector<uint8_t> trackC = MakeS32Stereo(4);
    for (auto& b : trackC) b ^= 0x20;
    ASSERT_EQ(TestHarness_AppendToReservoir(trackC.data(), 32), 32);
    std::vector<uint8_t> post(32);
    ASSERT_EQ(TestHarness_ReadFromReservoir(post.data(), 32, &drained_before), 32);
    EXPECT_EQ(drained_before, 24) << "the first post-flush chunk starts at the watermark: wholly at or above it";
    EXPECT_EQ(0, std::memcmp(post.data(), trackC.data(), 32));
}

// TA1: a STALE threshold (T=8 < drained_before=32 -- the waited-behind bytes are already gone,
//   e.g. a stage that raced a drain) promotes immediately and gains the whole chunk:
//   512, -1024, 1536, -2048, 2560, -3072, 3584, -4096; nothing is left queued.
// TA2: a late-arriving stage never leaves the incoming track at the outgoing level.
// TA3: when the waited-behind bytes cease to exist, promote at once.
// Fails if: a threshold behind the drain cursor stops promoting at once (the chunk would be
//   gained at the outgoing level or split at a wrong point). NOTE: the `split < 0` clamp itself is
//   behaviourally dead here (a negative first_part already fails the `first_part > offset` guard),
//   so this test does not pin that line.
TEST_F(TrueBoundaryNormTest, StaleThresholdBelowTheDrainCursorPromotesImmediately) {
    std::vector<uint8_t> out = MakeS32Stereo(4);
    StageAt(8, 0.5f);
    AssembleS32(out, /*drainedBefore=*/32);        // chunk covers [32,64); T=8 is behind it
    const std::vector<int32_t> expected = {512, -1024, 1536, -2048, 2560, -3072, 3584, -4096};
    EXPECT_EQ(AsS32(out), expected) << "whole chunk at the promoted factor";
    EXPECT_EQ(TestHarness_GetPendingNormCount(), 0);
    EXPECT_FLOAT_EQ(TestHarness_GetNormLive(), 0.5f);
}

// TA1: an EQUAL-threshold pair (0.5 and 0.25, both at byte 16 -- two commits with no append
//   between) is promoted in order at the same byte: the older entry's segment is zero-length
//   and the newest wins from that byte on: samples 0..3 as authored, samples 4..15 at 0.25.
// TA2: two tracks that begin at the same instant (a zero-length one between) leave the audible
//   one at its own level.
// TA3: stacked swaps; newest wins.
// Fails if: the loop stops after one entry per call or applies the older factor to bytes.
TEST_F(TrueBoundaryNormTest, EqualThresholdPairPromotesBothAtTheSameByteNewestWins) {
    std::vector<uint8_t> out = MakeS32Stereo(8);
    StageAt(16, 0.5f);
    StageAt(16, 0.25f);
    EXPECT_EQ(TestHarness_GetPendingNormCount(), 2);
    AssembleS32(out, /*drainedBefore=*/0);
    const std::vector<int32_t> expected = {1024, -2048, 3072, -4096,
                                           1280, -1536, 1792, -2048, 2304, -2560, 2816, -3072,
                                           3328, -3584, 3840, -4096};
    EXPECT_EQ(AsS32(out), expected);
    EXPECT_EQ(TestHarness_GetPendingNormCount(), 0);
    EXPECT_FLOAT_EQ(TestHarness_GetNormLive(), 0.25f);
}

// TA1: a mid-frame threshold is UNREACHABLE by the capacity invariant -- with a frame-multiple
//   capacity (64, bpf 8) every partial append (capacity - fill = 24 of 48) is itself
//   frame-aligned, so the REAL written cursor, and a threshold staged from it, is always a
//   whole number of frames; the threshold (64) is at the chunk end, nothing splits and the
//   entry stays queued.
// TA2: a level change at a track boundary is always on a frame edge, never inside a sample.
// TA3: the Frame-law check at nativeWrite* (usb_iso_transport.cpp, "Native-side frame law invariant").
// Fails if: AppendToReservoir accepts a non-frame-multiple partial append.
TEST_F(TrueBoundaryNormTest, MidFrameThresholdIsUnreachableBecauseTheCapacityIsAFrameMultiple) {
    const int bpf = 8;
    TestHarness_InitReservoir(/*capacityBytes=*/64, /*bytesPerMs=*/bpf);
    std::vector<uint8_t> a = MakeS32Stereo(5);     // 40 bytes
    std::vector<uint8_t> b = MakeS32Stereo(6);     // 48 bytes -- only 24 fit
    EXPECT_EQ(TestHarness_AppendToReservoir(a.data(), 40), 40);
    EXPECT_EQ(TestHarness_AppendToReservoir(b.data(), 48), 24) << "the partial append is capacity - fill";
    EXPECT_EQ(TestHarness_GetCumulativeWrittenBytes() % bpf, 0) << "the written cursor stays frame-aligned";
    TestHarness_StageNormAtWritten(0.5f);
    std::vector<uint8_t> chunk(64);
    long long drained_before = -1;
    ASSERT_EQ(TestHarness_ReadFromReservoir(chunk.data(), 64, &drained_before), 64);
    TestHarness_ApplyGainAcrossPendingNorm(4, 0, 1.0f, 1.0f, 2, bpf, 777ULL, chunk.data(), 64, drained_before);
    EXPECT_EQ(TestHarness_GetPendingNormCount(), 1);
    EXPECT_FLOAT_EQ(TestHarness_GetNormLive(), 1.0f);
    TestHarness_DestroyReservoir();
}

// TA1 (defensive pin, the branch the invariant above makes unreachable): should a mid-frame
//   threshold (13, bpf 8) ever be staged, the split is aligned DOWN to the frame (byte 8):
//   frame 0 (samples 0,1) as authored, samples 2..7 at 0.5 (1536, -2048, 2560, -3072, 3584,
//   -4096) -- no sample is half-gained.
// TA2: even a corrupted cursor cannot put a half-gained sample on the wire.
// TA3: the Frame-law check at nativeWrite* (usb_iso_transport.cpp, "Native-side frame law invariant").
// Fails if: the `first_part % bpf` alignment is removed.
TEST_F(TrueBoundaryNormTest, AMidFrameThresholdIsAlignedDownToTheFrameNeverSplitInsideASample) {
    std::vector<uint8_t> out = MakeS32Stereo(4);   // 32 bytes, bpf 8
    StageAt(13, 0.5f);
    AssembleS32(out, /*drainedBefore=*/0);
    const std::vector<int32_t> expected = {1024, -2048, 1536, -2048, 2560, -3072, 3584, -4096};
    EXPECT_EQ(AsS32(out), expected);
    EXPECT_EQ(TestHarness_GetPendingNormCount(), 0);
}


// =====================================================================
// The DVC saturation witness.
//
// ApplyGain's integer clamp is the FORCER; g_diag_dvc_clamp_count is a DETECTOR that must read what the forcer did and
// change nothing. Two claims, each asserted against an INDEPENDENT model of the pre-change arithmetic (the same expression
// shapes as ApplyGain, the 48-bit LCG replicated here, never the production function):
//   (a) the counter increments by the EXACT number of saturated samples, on every one of the six DVC wire formats
//       (S16, S24_3LE, S16_IN_S24_3LE, S24_IN_32, S16_IN_4BYTE_SUBSLOT, S32);
//   (b) the OUTPUT BYTES equal the model's bit for bit (count-only: a counter that moved one output byte would diverge).
// Gains of 2.0 / 0.5 make every product exact, so the constructed over/under samples are far from the threshold and the
// hand-count (two of every four samples over) needs no model; the near-unity case, where the dither alone decides the
// clamp, is counted by the model's LCG replay.
// =====================================================================
namespace {

struct DvcFormat {
    const char* name;
    int subslot;
    int shift;
    int effBits;
};

const DvcFormat kDvcFormats[] = {
    {"S16",                  2, 0,  16},
    {"S24_3LE",              3, 0,  24},
    {"S16_IN_S24_3LE",       3, 8,  16},
    {"S24_IN_32",            4, 8,  24},
    {"S16_IN_4BYTE_SUBSLOT", 4, 16, 16},
    {"S32",                  4, 0,  32},
};

int64_t DvcMax(const DvcFormat& f) { return (int64_t{1} << (f.effBits - 1)) - 1; }
int64_t DvcMin(const DvcFormat& f) { return -(int64_t{1} << (f.effBits - 1)); }

// Writes the EFFECTIVE sample value e at sample index i, in the format's wire layout (little-endian).
void DvcPut(std::vector<uint8_t>& buf, const DvcFormat& f, int i, int64_t e) {
    const int64_t wire = e * (int64_t{1} << f.shift);
    const uint32_t u = static_cast<uint32_t>(wire);
    for (int b = 0; b < f.subslot; b++) buf[static_cast<size_t>(i * f.subslot + b)] = static_cast<uint8_t>((u >> (8 * b)) & 0xFF);
}

// Reads the effective sample value back (sign-extended, un-shifted).
int64_t DvcGet(const std::vector<uint8_t>& buf, const DvcFormat& f, int i) {
    uint32_t u = 0;
    for (int b = 0; b < f.subslot; b++) u |= static_cast<uint32_t>(buf[static_cast<size_t>(i * f.subslot + b)]) << (8 * b);
    int32_t wire;
    if (f.subslot == 2) wire = static_cast<int16_t>(u);
    else if (f.subslot == 3) wire = static_cast<int32_t>(u << 8) >> 8;
    else wire = static_cast<int32_t>(u);
    return static_cast<int64_t>(wire) >> f.shift;
}

// The independent model of the pre-change ApplyGain arm for one format: clamps and dither exactly as the production arm
// spells them (v = x*g + tpdf in float; the S32 arm in double with no dither). Returns the number of saturated samples.
class DvcModel {
public:
    explicit DvcModel(uint64_t seed) : seed_(seed) {}
    float Uniform() {
        seed_ = (seed_ * 0x5DEECE66DULL + 0xBULL) & 0xFFFFFFFFFFFFULL;
        return static_cast<float>((seed_ >> 24) & 0xFFFFFF) / static_cast<float>(1 << 24);
    }
    float Tpdf() { const float a = Uniform(); const float b = Uniform(); return a - b; }  // production reads the left operand first

    // Applies gain to the effective values in place; returns the saturated count.
    long long Apply(const DvcFormat& f, std::vector<int64_t>& eff, float gl, float gr) {
        long long clamped = 0;
        for (size_t i = 0; i < eff.size(); i++) {
            const float g = (i & 1) ? gr : gl;
            if (g == 1.0f) continue;
            if (f.effBits == 32) {
                const double v = static_cast<double>(static_cast<int32_t>(eff[i])) * g;
                clamped += (v > 2147483647.0) | (v < -2147483648.0);
                eff[i] = v > 2147483647.0 ? 2147483647LL : (v < -2147483648.0 ? -2147483648LL : static_cast<int32_t>(v));
            } else {
                const float hi = static_cast<float>(DvcMax(f));
                const float lo = static_cast<float>(DvcMin(f));
                const float v = static_cast<float>(static_cast<int32_t>(eff[i])) * g + Tpdf();
                clamped += (v > hi) | (v < lo);
                eff[i] = v > hi ? DvcMax(f) : (v < lo ? DvcMin(f) : static_cast<int32_t>(v));
            }
        }
        return clamped;
    }
private:
    uint64_t seed_;
};

constexpr uint64_t kClipSeed = 0xC11BULL;
constexpr int kClipFrames = 64;   // 128 samples, stereo

// A constructed buffer: pattern by sample index mod 4 -> +0.75 full scale (over at x2), -0.75 (over at x2), +0.25, 0 (never over).
// At the near-unity case every sample is +full scale instead.
std::vector<int64_t> ClipEffective(const DvcFormat& f, bool allFullScale) {
    std::vector<int64_t> eff(static_cast<size_t>(kClipFrames * 2));
    const int64_t M = DvcMax(f);
    for (size_t i = 0; i < eff.size(); i++) {
        if (allFullScale) { eff[i] = M; continue; }
        switch (i % 4) {
            case 0: eff[i] = M / 4 * 3; break;
            case 1: eff[i] = -(M / 4 * 3); break;
            case 2: eff[i] = M / 4; break;
            default: eff[i] = 0; break;
        }
    }
    return eff;
}

struct DvcRun {
    long long delta;                 // the one ApplyGain call's saturated-sample count (TestHarness_GetLastGainDvcClamped)
    std::vector<int64_t> produced;   // effective values read back from the wire bytes
    std::vector<int64_t> modelled;   // the independent model's effective values
    long long modelClamped;          // the model's saturated-sample count
};

DvcRun RunDvc(const DvcFormat& f, const std::vector<int64_t>& eff, float gl, float gr) {
    std::vector<uint8_t> buf(static_cast<size_t>(eff.size() * f.subslot));
    for (size_t i = 0; i < eff.size(); i++) DvcPut(buf, f, static_cast<int>(i), eff[i]);
    TestHarness_SetNormLive(1.0f);
    TestHarness_ClearPendingNorm();
    TestHarness_ApplyGain(f.subslot, f.shift, gl, gr, 2, 2 * f.subslot, kClipSeed, buf.data(), static_cast<int>(buf.size()));
    DvcRun r;
    r.delta = TestHarness_GetLastGainDvcClamped();   // the harness brackets the counter; the call's own saturated count is read here
    for (size_t i = 0; i < eff.size(); i++) r.produced.push_back(DvcGet(buf, f, static_cast<int>(i)));
    r.modelled = eff;
    DvcModel model(kClipSeed);
    r.modelClamped = model.Apply(f, r.modelled, gl, gr);
    return r;
}

}  // namespace

// TA1: a constructed over -- every fourth and second-of-four sample is +/-0.75 of full scale at gain 2.0 (1.5 full scale) -- on EACH of the six wire formats:
//   the counter increments by EXACTLY half the samples (hand count, 64 of 128), equal to the independent model's count; the saturated samples read back
//   as the rail (+max / min); and every output sample (dithered under-samples included) equals the model's bit for bit.
// TA2: a listener whose gain stage clips is told so with the true number; a count that is off by one, or an output byte moved by the counting, is a lie on a
//   fidelity surface.
// TA3: the ApplyGain detector; the DVC arms of usb_iso_transport.cpp (S16 / S24_3LE / S16_IN_S24_3LE / S24_IN_32 / S16_IN_4BYTE / S32).
// Fails if: a clamp arm is not counted, is counted twice, counts the under-samples, or if the counting alters a stored byte.
TEST(DvcClampCount, ConstructedOverIsCountedExactlyAndTheOutputBytesAreTheModels_EverySixFormat) {
    for (const DvcFormat& f : kDvcFormats) {
        const DvcRun r = RunDvc(f, ClipEffective(f, false), 2.0f, 2.0f);
        EXPECT_EQ(r.delta, kClipFrames) << f.name << ": exactly the 64 constructed-over samples are counted";
        EXPECT_EQ(r.delta, r.modelClamped) << f.name << ": the counter equals the independent model's saturated count";
        ASSERT_EQ(r.produced.size(), r.modelled.size());
        for (size_t i = 0; i < r.produced.size(); i++) {
            ASSERT_EQ(r.produced[i], r.modelled[i]) << f.name << ": output sample " << i << " differs from the pre-change arithmetic";
            if (i % 4 == 0) EXPECT_EQ(r.produced[i], DvcMax(f)) << f.name << ": +over reads the +rail at " << i;
            if (i % 4 == 1) EXPECT_EQ(r.produced[i], DvcMin(f)) << f.name << ": -over reads the -rail at " << i;
        }
    }
}

// TA1: the control, nothing over (gain 0.5 on the same buffer): the counter does not move, on all six formats -- the measure reads zero when nothing saturated,
//   so the test above counts clips and not calls. Output bytes again equal the model's.
// TA2: a clean play must never carry a clip confession.
// TA3: the DVC arms of usb_iso_transport.cpp.
// Fails if: a non-saturating sample is counted (e.g. an unconditional increment).
TEST(DvcClampCount, NoSampleOver_TheCounterDoesNotMove_EverySixFormat) {
    for (const DvcFormat& f : kDvcFormats) {
        const DvcRun r = RunDvc(f, ClipEffective(f, false), 0.5f, 0.5f);
        EXPECT_EQ(r.delta, 0) << f.name;
        EXPECT_EQ(r.modelClamped, 0) << f.name;
        EXPECT_EQ(r.produced, r.modelled) << f.name << ": output bytes equal the pre-change arithmetic";
    }
}

// TA1: unity bypass (both gains 1.0): ApplyGain returns before any arm -- the counter does not move and the buffer is byte-identical to its input.
// TA2: a bit-perfect, unity-gain play is the engine's reason for being; it can never be touched or counted.
// TA3: charter bit-perfect path; ApplyGain's unity bypass.
TEST(DvcClampCount, UnityGain_IsBypassed_NeitherCountedNorTouched) {
    for (const DvcFormat& f : kDvcFormats) {
        const std::vector<int64_t> eff = ClipEffective(f, true);
        const DvcRun r = RunDvc(f, eff, 1.0f, 1.0f);
        EXPECT_EQ(r.delta, 0) << f.name;
        EXPECT_EQ(r.produced, eff) << f.name << ": unity leaves every byte untouched";
    }
}

// TA1: asymmetric gains (L 2.0, R 0.5): only the LEFT channel can saturate. Of the 64 left samples (even indices: patterns +0.75, +0.25), exactly the +0.75 ones
//   are over: 32. The count follows the per-channel gain.
// TA2: a balance-offset play clips on one side only; the confession's number must say how many samples.
// TA3: channel balance in ApplyGain.
TEST(DvcClampCount, AsymmetricGain_CountsOnlyTheChannelThatSaturates) {
    for (const DvcFormat& f : kDvcFormats) {
        const DvcRun r = RunDvc(f, ClipEffective(f, false), 2.0f, 0.5f);
        EXPECT_EQ(r.delta, kClipFrames / 2) << f.name << ": the 32 left +0.75 samples; the right channel (gain 0.5) never saturates";
        EXPECT_EQ(r.delta, r.modelClamped) << f.name;
        EXPECT_EQ(r.produced, r.modelled) << f.name << ": output bytes equal the pre-change arithmetic";
    }
}

// TA1: the DITHER-AT-NEAR-UNITY case: every sample is +full scale at gain 1 - 2^-24 -- the product sits a hair below the rail, so ONLY the TPDF dither decides
//   whether the pre-clamp value passes it. The counter equals the independent model's LCG replay (the dither counted: the clamp sees the dithered value), is
//   strictly between 0 and 128 on the dithered formats (non-vacuous: the dither pushes some over and not all), and is 0 on S32, which has no dither (a gain
//   below 1 on full scale cannot exceed the int32 rail). Output bytes equal the model's.
// TA2: a loud, near-unity play whose peaks the dither carries over the rail has clipped; the confession counts it, and a no-dither format never confesses falsely.
// TA3: ApplyGain's dither (arch.DSP.5); S32 dither exemption.
TEST(DvcClampCount, DitherAtNearUnity_IsCountedAfterTheDither_AndS32HasNone) {
    const float nearUnity = 1.0f - 1.0f / 16777216.0f;  // 0.99999994f
    for (const DvcFormat& f : kDvcFormats) {
        const DvcRun r = RunDvc(f, ClipEffective(f, true), nearUnity, nearUnity);
        EXPECT_EQ(r.delta, r.modelClamped) << f.name << ": the counter equals the model's replay of the dither";
        EXPECT_EQ(r.produced, r.modelled) << f.name << ": output bytes equal the pre-change arithmetic";
        if (f.effBits == 32) {
            EXPECT_EQ(r.delta, 0) << f.name << ": no dither, product below the rail";
        } else {
            EXPECT_GT(r.delta, 0) << f.name << ": the dither carries some full-scale samples over the rail";
            EXPECT_LT(r.delta, kClipFrames * 2) << f.name << ": and not all of them";
        }
    }
}

// =====================================================================
// The skip fade: the reservoir WITHDRAWAL, step 1 of the T14 cut for
// a Wide float RESERVOIR skip. Hooks are DIRECT: TestHarness_CallWithdrawReservoirCore is the real
// WithdrawReservoirLocked under g_transport_mutex; TestHarness_CallWithdrawOrFlush is the real JNI body
// with its flush fallback; the reservoir, the written/drained cursors and the pending-normalization
// FIFO are the real ones. Expected bytes and cursors are hand-figured below (frame = 8 bytes, S32
// stereo; the ring is 256 bytes), never read back from the code under test.
//
// ON-DEVICE ONLY (declared reach): like the normalization suite above, this binary is NDK
// cross-compiled and runs on the device. It is
// compile-checked by the native build.
//
// Per-test attestation (Doctrine/test_attestation_charter.md): TA1 / TA2 / TA3 on every test.
// =====================================================================

extern "C" {
// Withdrawal hooks (usb_iso_transport.cpp, INTEGRITY_TEST_HARNESS_ENABLED block).
void TestHarness_PushPendingNorm(long long threshold, float factor);
int  TestHarness_GetPendingNormAt(int index, long long* thresholdOut, float* factorOut);
int  TestHarness_CallWithdrawReservoirCore(int guardBytes, int maxBytes, int minBytes, uint8_t* out, int outCapacity);
int  TestHarness_CallWithdrawOrFlush(int guardBytes, int maxBytes, int minBytes, uint8_t* out, int outCapacity);
void TestHarness_SetSeekActive(int active);
void TestHarness_SetGainApplicable(int applicable);
void      TestHarness_PushBoundaryMarker(long long threshold, int epoch);
int       TestHarness_GetBoundaryMarkerCount();
long long TestHarness_GetBoundaryMarkerThresholdAt(int i);   // -1 when out of range
}

namespace {

constexpr int kWdCap = 256;          // ring capacity, bytes (32 frames of 8)
constexpr int kWdBpf = 8;            // S32 stereo
constexpr long long kWdBase = 1000;  // written == drained at the start of most cases (non-zero on purpose)

using FifoVec = std::vector<std::pair<long long, float>>;

// Distinct, non-repeating byte pattern: byte i of a run seeded `seed` is (seed + 7 i) & 0xFF.
std::vector<uint8_t> WdPattern(int n, int seed) {
    std::vector<uint8_t> v(static_cast<size_t>(n));
    for (int i = 0; i < n; i++) v[static_cast<size_t>(i)] = static_cast<uint8_t>((seed + 7 * i) & 0xFF);
    return v;
}

std::vector<uint8_t> WdSlice(const std::vector<uint8_t>& v, int from, int to) {
    return std::vector<uint8_t>(v.begin() + from, v.begin() + to);
}

class WovenWithdrawTest : public ::testing::Test {
protected:
    void Prepare(long long base) {
        TestHarness_SetBytesPerFrame(kWdBpf);
        TestHarness_SetIntegrityEligible(0);   // Wide: integrity is a no-op
        TestHarness_SetSeekActive(0);
        TestHarness_SetGainApplicable(1);      // a PCM wire: the withdrawal refuses DoP and native DSD
        TestHarness_CallNativeClearBoundaryMarkers();
        TestHarness_SetNormLive(1.0f);
        TestHarness_ClearPendingNorm();
        TestHarness_InitReservoir(kWdCap, kWdBpf);
        TestHarness_SetCumulativeWrittenBytes(base);
        TestHarness_SetCumulativeDrainedBytes(base);
    }
    // Tear the ring down and stand a fresh one (a new case inside one test).
    void Restart(long long base) {
        TestHarness_DestroyReservoir();
        Prepare(base);
    }
    void SetUp() override { Prepare(kWdBase); }
    void TearDown() override {
        TestHarness_DestroyReservoir();
        TestHarness_SetSeekActive(0);
        TestHarness_SetGainApplicable(0);
        TestHarness_CallNativeClearBoundaryMarkers();
        TestHarness_SetNormLive(1.0f);
        TestHarness_ClearPendingNorm();
        TestHarness_SetCumulativeWrittenBytes(0);
        TestHarness_SetCumulativeDrainedBytes(0);
    }
    void Append(const std::vector<uint8_t>& v) {
        ASSERT_EQ(TestHarness_AppendToReservoir(v.data(), static_cast<int>(v.size())), static_cast<int>(v.size()));
    }
    // Drain whatever the ring holds, the way the worker would.
    std::vector<uint8_t> DrainAll(long long* drainedBefore = nullptr) {
        std::vector<uint8_t> buf(kWdCap);
        long long db = -1;
        const int n = TestHarness_ReadFromReservoir(buf.data(), kWdCap, &db);
        if (drainedBefore) *drainedBefore = db;
        buf.resize(static_cast<size_t>(std::max(n, 0)));
        return buf;
    }
    int Withdraw(int guard, int maxBytes, std::vector<uint8_t>& out) {
        return TestHarness_CallWithdrawReservoirCore(guard, maxBytes, 0, out.data(), static_cast<int>(out.size()));
    }
    FifoVec Fifo() {
        FifoVec v;
        long long t = 0;
        float f = 0.0f;
        for (int i = 0; TestHarness_GetPendingNormAt(i, &t, &f); i++) v.emplace_back(t, f);
        return v;
    }
};

}  // namespace

// TA1 (what tested): Append 200 bytes P (base cursors 1000/1000), withdraw guard 40, max 1000, out 256: the
//   call returns 160 and the out bytes [0,160) equal P[40,200) exactly (bytes past 160 keep their 0xEE
//   sentinel); the written cursor is 1040 and the drained cursor 1000 (written - drained == 40 == the ring's
//   fill); draining the ring then yields exactly P[0,40) -- the guard, byte for byte -- with drained_before
//   1000, and the cursors meet at 1040. A guard of 41 is aligned UP to the frame (cut 48): 152 bytes
//   P[48,200); a guard of 0 withdraws all 200 and leaves the ring empty. The integrity generation does not
//   move (ineligible).
// TA2 (user-observable): On a skip, the first 40 bytes the DAC is still owed of the outgoing track play out
//   unbroken (no click where the cut falls), and the rest of its audio is handed to the mixer in order.
// TA3 (semantics; native, ON-DEVICE gtest -- not run by the JVM slice): "the guard is under A's factor";
//   charter bit-perfect path (the guard bytes are the ring's own, untouched). Fails if the cut is computed
//   from the wrong cursor, is not frame-aligned up, copies from the wrong offset, or the truncation leaves
//   fill / written inconsistent.
TEST_F(WovenWithdrawTest, TheGuardIsByteExactAndTheWithdrawnBytesAreTheReservoirsFromTheCut) {
    const std::vector<uint8_t> P = WdPattern(200, 3);
    Append(P);
    const int gen0 = TestHarness_GetCheckpointGeneration();
    std::vector<uint8_t> out(kWdCap, 0xEE);
    ASSERT_EQ(Withdraw(40, 1000, out), 160);
    EXPECT_EQ(WdSlice(out, 0, 160), WdSlice(P, 40, 200));
    for (int i = 160; i < kWdCap; i++) ASSERT_EQ(out[static_cast<size_t>(i)], 0xEE) << "no write past the copy at " << i;
    EXPECT_EQ(TestHarness_GetCumulativeWrittenBytes(), kWdBase + 40);
    EXPECT_EQ(TestHarness_GetCumulativeDrainedBytes(), kWdBase) << "the drain cursor does not move";
    long long db = -1;
    EXPECT_EQ(DrainAll(&db), WdSlice(P, 0, 40)) << "the guard is the reservoir's first 40 bytes, byte for byte";
    EXPECT_EQ(db, kWdBase);
    EXPECT_EQ(TestHarness_GetCumulativeDrainedBytes(), kWdBase + 40);
    EXPECT_EQ(TestHarness_GetCumulativeWrittenBytes(), kWdBase + 40);
    EXPECT_EQ(TestHarness_GetCheckpointGeneration(), gen0) << "integrity is a no-op when ineligible (Wide)";

    // Frame alignment: a guard of 41 is a floor, aligned UP to 48.
    Restart(kWdBase);
    Append(P);
    std::fill(out.begin(), out.end(), 0xEE);
    ASSERT_EQ(Withdraw(41, 1000, out), 152);
    EXPECT_EQ(WdSlice(out, 0, 152), WdSlice(P, 48, 200));
    EXPECT_EQ(DrainAll(), WdSlice(P, 0, 48));

    // A guard of 0 withdraws everything and leaves nothing.
    Restart(kWdBase);
    Append(P);
    ASSERT_EQ(Withdraw(0, 1000, out), 200);
    EXPECT_EQ(WdSlice(out, 0, 200), P);
    EXPECT_TRUE(DrainAll().empty());
    EXPECT_EQ(TestHarness_GetCumulativeWrittenBytes(), kWdBase);
}

// TA1 (what tested): The ring wraps. Append 200 and drain 200 (read_pos 200), then append Q (180 bytes: 56 at
//   the end of the ring, 124 from its start). Withdraw guard 24 (frame-aligned already, cut 24): fill 180, so
//   180 - 24 = 156 bytes lie beyond the cut, but the withdrawal FLOORS the count to whole frames
//   (n = (156 / 8) * 8 = 152; 156 is not a multiple of kWdBpf = 8), so 152 bytes come out equal to Q[24,176),
//   copied across the wrap (start = (200 + 24) % 256 = 224; 32 bytes to the end, 120 from the start). The
//   4 bytes beyond (Q[176,180)) are discarded with the rest of the truncation, never left in the ring. The
//   guard reads back Q[0,24). A further append R (80 bytes) lands where the truncation left the write
//   cursor (at the cut, 224, itself wrapping) and drains right behind the guard: Q[0,24) then R.
// TA2 (user-observable): The skip fade works wherever the ring's cursor happens to stand, not only when its
//   bytes are contiguous: the outgoing audio is neither shuffled nor cut at the ring's seam.
// TA3 (semantics; native, ON-DEVICE gtest): the wrap-aware copy and the write-cursor truncation of the
//   withdrawal. Fails if the copy ignores the wrap, or write_pos is not set to the cut (R would land
//   elsewhere and read back wrong).
TEST_F(WovenWithdrawTest, TheCopyIsWrapAwareAndTheWriteCursorResumesAtTheCut) {
    Append(WdPattern(200, 1));
    ASSERT_EQ(DrainAll().size(), 200u);
    const std::vector<uint8_t> Q = WdPattern(180, 9);
    Append(Q);   // 56 bytes at [200,256), 124 bytes at [0,124)
    std::vector<uint8_t> out(kWdCap, 0xEE);
    ASSERT_EQ(Withdraw(24, 1000, out), 152) << "156 beyond the cut, floored to whole 8-byte frames";
    EXPECT_EQ(WdSlice(out, 0, 152), WdSlice(Q, 24, 176)) << "the copy crosses the wrap in order";
    const std::vector<uint8_t> R = WdPattern(80, 77);
    Append(R);
    const std::vector<uint8_t> drained = DrainAll();
    std::vector<uint8_t> expected = WdSlice(Q, 0, 24);
    expected.insert(expected.end(), R.begin(), R.end());
    EXPECT_EQ(drained, expected) << "guard, then the next append, adjacent: the write cursor was at the cut";
}

// TA1 (what tested): With 200 bytes in the ring: (a) max_bytes 64 returns 64 (bytes P[40,104)) and the rest of
//   the ring beyond the cut is DISCARDED, not kept: draining yields only the 40 guard bytes, and
//   written - drained == 40; (b) max_bytes 60 (not a frame multiple) returns 56; (c) an out buffer of 32 bytes
//   returns 32; (d) a request for exactly the available 160 returns 160. Rebase: after (a) the written cursor
//   is 1040 although 200 were written (the 160 un-deployed bytes are re-based away).
// TA2 (user-observable): The skip fade never mixes more of the outgoing track than the session asked for; the
//   remainder is not left behind to play later, so no stale fragment of the old track follows the new one.
// TA3 (semantics; native, ON-DEVICE gtest): the truncation/rebase of the withdrawal (written -
//   drained == fill). Fails if the ring beyond the cut survives a limited withdrawal, if the count is not
//   frame-aligned down, or if out_capacity is ignored.
TEST_F(WovenWithdrawTest, AShortLimitStillTruncatesAtTheCutAndRebasesTheWrittenCursor) {
    const std::vector<uint8_t> P = WdPattern(200, 5);
    struct Case { int maxBytes; int outSize; int expect; };
    const Case cases[] = {{64, kWdCap, 64}, {60, kWdCap, 56}, {1000, 32, 32}, {160, kWdCap, 160}};
    for (const Case& c : cases) {
        Restart(kWdBase);
        Append(P);
        std::vector<uint8_t> out(static_cast<size_t>(c.outSize), 0xEE);
        ASSERT_EQ(Withdraw(40, c.maxBytes, out), c.expect) << "max " << c.maxBytes << " out " << c.outSize;
        EXPECT_EQ(WdSlice(out, 0, c.expect), WdSlice(P, 40, 40 + c.expect));
        EXPECT_EQ(TestHarness_GetCumulativeWrittenBytes(), kWdBase + 40) << "rebased to the cut however little was copied";
        EXPECT_EQ(TestHarness_GetCumulativeWrittenBytes() - TestHarness_GetCumulativeDrainedBytes(), 40);
        EXPECT_EQ(DrainAll(), WdSlice(P, 0, 40)) << "only the guard remains; nothing beyond the cut survives";
    }
}

// TA1 (what tested): 200 bytes in a ring drained to 184, withdraw guard 40 with max 64: 64 bytes are copied,
//   while the written cursor, read before and after, drops by 144 = fill - guard, and the cursor after the call
//   is the cut: drained + guard.
// TA2 (user-observable): A skip that takes over less than what it discards still knows where in the song the
//   outgoing track was cut.
// TA3 (semantics; native, ON-DEVICE gtest): the discarded count is the difference of the written cursor, never
//   the copied count, and the fill it rests on is the one the withdrawal itself saw.
TEST_F(WovenWithdrawTest, TheWrittenCursorDropsByTheBytesDiscardedNotTheBytesCopied) {
    const std::vector<uint8_t> P = WdPattern(200, 5);
    Append(P);
    std::vector<uint8_t> chunk(16);
    long long db = -1;
    ASSERT_EQ(TestHarness_ReadFromReservoir(chunk.data(), 16, &db), 16);
    const long long before = TestHarness_GetCumulativeWrittenBytes();
    std::vector<uint8_t> out(kWdCap, 0xEE);
    const int copied = Withdraw(40, 64, out);
    const long long after = TestHarness_GetCumulativeWrittenBytes();
    ASSERT_EQ(copied, 64);
    EXPECT_EQ(before - after, 184 - 40) << "discarded = fill - guard";
    EXPECT_GT(before - after, copied);
    EXPECT_EQ(after, TestHarness_GetCumulativeDrainedBytes() + 40) << "the cursor after the call is the cut";
    EXPECT_EQ(WdSlice(out, 0, 64), WdSlice(P, 56, 120));
}

// TA1 (what tested): (a) With g_seek_active set, the withdrawal returns -1 and changes nothing (cursors
//   1200/1000; the pending FIFO unchanged). (b) The invalid calls -- negative guard, max_bytes 0, a null out,
//   an out smaller than one frame -- each return -1 with the cursors untouched. (c) Two successive
//   withdrawals both succeed (160 then, with guard 16 on the 40 left, 24): had the first raised
//   g_seek_active the second would be refused -- the withdrawal sets no seek flag and drains no URB.
// TA2 (user-observable): A skip during a seek never mixes a half-drained ring: it plays today's flush. And a
//   skip fade does not stall the transport the way a seek's flush does (no silent gap while URBs drain).
// TA3 (semantics; native, ON-DEVICE gtest): `g_seek_active` takes S = 0 and "no
//   g_seek_active"; the in-flight URBs are not observable here (no worker), so "no URB drained" is proven
//   only by the absence of the flag. Fails if the refusal guard is dropped or the withdrawal raises the flag.
TEST_F(WovenWithdrawTest, ASeekInFlightRefusesUntouchedAndAWithdrawalRaisesNoSeekFlag) {
    const std::vector<uint8_t> P = WdPattern(200, 11);
    Append(P);
    TestHarness_PushPendingNorm(kWdBase + 100, 0.5f);
    std::vector<uint8_t> out(kWdCap, 0xEE);

    TestHarness_SetSeekActive(1);
    EXPECT_EQ(Withdraw(40, 1000, out), -1);
    TestHarness_SetSeekActive(0);
    EXPECT_EQ(TestHarness_GetCumulativeWrittenBytes(), kWdBase + 200);
    EXPECT_EQ(Fifo(), (FifoVec{{kWdBase + 100, 0.5f}}));

    EXPECT_EQ(TestHarness_CallWithdrawReservoirCore(-1, 1000, 0, out.data(), kWdCap), -1);
    EXPECT_EQ(TestHarness_CallWithdrawReservoirCore(40, 0, 0, out.data(), kWdCap), -1);
    EXPECT_EQ(TestHarness_CallWithdrawReservoirCore(40, 1000, 0, nullptr, kWdCap), -1);
    EXPECT_EQ(TestHarness_CallWithdrawReservoirCore(40, 1000, 0, out.data(), kWdBpf - 1), -1);
    EXPECT_EQ(TestHarness_GetCumulativeWrittenBytes(), kWdBase + 200) << "no refused call changed a cursor";
    EXPECT_EQ(Fifo().size(), 1u);

    ASSERT_EQ(Withdraw(40, 1000, out), 160);
    ASSERT_EQ(Withdraw(16, 1000, out), 24) << "the first withdrawal left no seek flag behind";
    EXPECT_EQ(WdSlice(out, 0, 24), WdSlice(P, 16, 40));
    EXPECT_EQ(DrainAll(), WdSlice(P, 0, 16));
}

// TA1 (what tested): Written/drained 1000/1000, 200 bytes appended (written 1200), the FIFO seeded with
//   (1010, 0.9) (1040, 0.8) (1100, 0.7) (1150, 0.6) and live 1.0; a withdrawal at guard 40 (cut 1040) leaves
//   the FIFO [(1010,0.9) (1040,0.8) (1040,0.8)]: the entries at or before the cut are kept (1040 is "at"), the two
//   beyond are dropped, and the one staged at the cut carries the newest kept factor 0.8; the live factor is
//   STILL 1.0 -- nothing was promoted (neither 0.7 nor 0.6 nor 0.8).
// TA2 (user-observable): The next track's volume is never applied early to the outgoing guard, and a level that
//   belonged to bytes the skip threw away never leaks onto the next track.
// TA3 (semantics; native, ON-DEVICE gtest): "pending entries at or before the cut kept, beyond
//   dropped, none promoted" and the marker-loss promotion belongs to the FLUSH, not
//   here. Fails if a dropped entry is promoted to live, an entry at the cut is dropped, or an entry beyond
//   the cut survives.
TEST_F(WovenWithdrawTest, PendingEntriesAtOrBeforeTheCutAreKeptThoseBeyondAreDroppedNoneIsPromoted) {
    Append(WdPattern(200, 2));
    TestHarness_PushPendingNorm(kWdBase + 10, 0.9f);
    TestHarness_PushPendingNorm(kWdBase + 40, 0.8f);
    TestHarness_PushPendingNorm(kWdBase + 100, 0.7f);
    TestHarness_PushPendingNorm(kWdBase + 150, 0.6f);
    std::vector<uint8_t> out(kWdCap, 0xEE);
    ASSERT_EQ(Withdraw(40, 1000, out), 160);
    const FifoVec expected = {{kWdBase + 10, 0.9f}, {kWdBase + 40, 0.8f}, {kWdBase + 40, 0.8f}};
    EXPECT_EQ(Fifo(), expected);
    EXPECT_FLOAT_EQ(TestHarness_GetNormLive(), 1.0f) << "none promoted";
}

// TA1 (what tested): The cut entry's factor. (a) FIFO empty, live 0.75: the withdrawal stages exactly one entry,
//   (cut 1040, 0.75) -- the live factor in force at the cut; live is unchanged. (b) FIFO holding only an entry
//   BEYOND the cut (1150, 0.6) with live 0.75: that entry is dropped and the staged one is again
//   (1040, 0.75). (c) FIFO holding (1020, 0.5): kept, and the staged entry is (1040, 0.5).
// TA2 (user-observable): The guard plays at the outgoing track's own level whichever of those states the
//   session was in when the listener pressed skip.
// TA3 (semantics; native, ON-DEVICE gtest): "the cut entry's factor" and the "empty
//   FIFO" case (the staged entry exists even with nothing pending, so the T14 seed's UPDATE_PENDING write
//   rewrites it rather than falling to a live write that would re-level the guard). Fails if the staged factor
//   is the wrong source, or no entry is staged when the FIFO is empty.
TEST_F(WovenWithdrawTest, TheCutEntryCarriesTheFactorInForceAtTheCut) {
    std::vector<uint8_t> out(kWdCap, 0xEE);
    const std::vector<uint8_t> P = WdPattern(200, 4);

    TestHarness_SetNormLive(0.75f);
    Append(P);
    ASSERT_EQ(Withdraw(40, 1000, out), 160);
    EXPECT_EQ(Fifo(), (FifoVec{{kWdBase + 40, 0.75f}}));
    EXPECT_FLOAT_EQ(TestHarness_GetNormLive(), 0.75f);

    Restart(kWdBase);
    TestHarness_SetNormLive(0.75f);
    Append(P);
    TestHarness_PushPendingNorm(kWdBase + 150, 0.6f);
    ASSERT_EQ(Withdraw(40, 1000, out), 160);
    EXPECT_EQ(Fifo(), (FifoVec{{kWdBase + 40, 0.75f}}));

    Restart(kWdBase);
    TestHarness_SetNormLive(0.75f);
    Append(P);
    TestHarness_PushPendingNorm(kWdBase + 20, 0.5f);
    ASSERT_EQ(Withdraw(40, 1000, out), 160);
    EXPECT_EQ(Fifo(), (FifoVec{{kWdBase + 20, 0.5f}, {kWdBase + 40, 0.5f}}));
}

// TA1 (what tested): Cursors at 0/0. A = 25 frames of S32 stereo (200 bytes), live factor 0.75; withdraw guard 40
//   (empty FIFO: one entry (40, 0.75) staged); the T14 seed's UPDATE_PENDING write 0.5 then rewrites the cut
//   entry to (40, 0.5) and leaves live at 0.75; B (7 frames, 56 bytes) is appended behind the guard; the real
//   worker path (ReadFromReservoir in 24-byte chunks + ApplyGainAcrossPendingNorm, straddling byte 40) yields
//   bytes [0,40) = A's guard under 0.75 and bytes [40,96) = B under 0.5, against the hand rule
//   trunc(sample * g) (samples are multiples of 1024, 0.75 and 0.5 exact).
// TA2 (user-observable): After a skip fade the next track plays at ITS level from the cut onward and the
//   outgoing guard at its own: no loudness jump at the joint, and no level of one track on the other.
// TA3 (semantics; native, ON-DEVICE gtest): "the guard bytes are under A's factor, and every byte from the
//   cut is under the target's" and the skip gain route's native half (UPDATE_PENDING lands on the
//   staged cut entry). The Kotlin routing that issues that write is proven on the JVM in the gain-route test.
TEST_F(WovenWithdrawTest, AnUpdatePendingAfterTheWithdrawalRelevelsEverythingFromTheCutButNotTheGuard) {
    Restart(0);
    TestHarness_SetNormLive(0.75f);
    const std::vector<uint8_t> A = MakeS32Stereo(25);
    std::vector<uint8_t> B = MakeS32Stereo(7);
    for (auto& b : B) b ^= 0x10;
    Append(A);
    std::vector<uint8_t> out(kWdCap, 0xEE);
    ASSERT_EQ(Withdraw(40, 1000, out), 160);
    TestHarness_UpdatePendingNorm(0.5f);
    EXPECT_EQ(Fifo(), (FifoVec{{40, 0.5f}}));
    EXPECT_FLOAT_EQ(TestHarness_GetNormLive(), 0.75f) << "the seed's write did not go live";
    Append(B);

    std::vector<uint8_t> stream = WdSlice(A, 0, 40);
    stream.insert(stream.end(), B.begin(), B.end());
    const std::vector<uint8_t> assembled = DrainAndAssembleS32(24);
    ASSERT_EQ(assembled.size(), stream.size());
    EXPECT_EQ(assembled, ExpectS32Stream(stream, [](long long b) { return b < 40 ? 0.75f : 0.5f; }));
}

// TA1 (what tested): Nothing withdrawable returns 0 and today's flush runs. Ring holding 24 bytes, guard 40 (and
//   again guard 24 == fill): the core call returns 0 with the ring and FIFO untouched; the JNI body (core +
//   flush fallback) then returns 0 with the ring FLUSHED (draining yields nothing; the flush REBASES the
//   written cursor back to the drained one, as today's FlushReservoir does: written == drained == kWdBase
//   1000, not 1024), the FIFO emptied and its newest factor promoted to live (0.6), as nativeFlushReservoir does. An
//   empty ring returns 0 as well. A refused call (seek flag set) through the JNI body returns -1 and also
//   flushes. The seek flag is restored after the harness call.
// TA2 (user-observable): A skip with too little left in the buffer to fade behaves exactly as a skip does today
//   (the next track starts at once), with no half-state.
// TA3 (semantics; native, ON-DEVICE gtest): "nothing withdrawable -> 0 and a flush" and the "S = 0,
//   today's flush" contract; the Kotlin handling of 0 / negative is a source pin on the
//   JVM. Fails if the fallback flush is skipped on 0, runs after a successful withdrawal, or the core call
//   mutates state on 0.
TEST_F(WovenWithdrawTest, NothingWithdrawableReturnsZeroAndTheFallbackFlushRuns) {
    const std::vector<uint8_t> P = WdPattern(24, 6);
    std::vector<uint8_t> out(kWdCap, 0xEE);

    for (int guard : {40, 24}) {
        Restart(kWdBase);
        Append(P);
        TestHarness_PushPendingNorm(kWdBase + 10, 0.6f);
        EXPECT_EQ(Withdraw(guard, 1000, out), 0) << "guard " << guard;
        EXPECT_EQ(TestHarness_GetCumulativeWrittenBytes(), kWdBase + 24);
        EXPECT_EQ(Fifo().size(), 1u) << "the core call changed nothing";
        EXPECT_EQ(TestHarness_CallWithdrawOrFlush(guard, 1000, 0, out.data(), kWdCap), 0) << "guard " << guard;
        EXPECT_TRUE(DrainAll().empty()) << "the ring was flushed";
        EXPECT_EQ(TestHarness_GetCumulativeWrittenBytes(), kWdBase) << "rebased to drained, as today's flush (1024 - 24)";
        EXPECT_EQ(TestHarness_GetCumulativeDrainedBytes(), kWdBase) << "flush: written == drained";
        EXPECT_EQ(TestHarness_GetPendingNormCount(), 0);
        EXPECT_FLOAT_EQ(TestHarness_GetNormLive(), 0.6f) << "the flush promoted the newest";
    }

    Restart(kWdBase);
    EXPECT_EQ(Withdraw(0, 1000, out), 0) << "an empty ring has nothing to withdraw";

    Restart(kWdBase);
    Append(WdPattern(200, 8));
    TestHarness_SetSeekActive(1);
    EXPECT_EQ(TestHarness_CallWithdrawOrFlush(40, 1000, 0, out.data(), kWdCap), -1);
    EXPECT_TRUE(DrainAll().empty()) << "the refusal falls to the flush";
    TestHarness_SetSeekActive(0);
}

// TA1 (what tested): Append 200 bytes (base 1000/1000); withdraw guard 40 with minBytes 161: the beyond-the-cut
//   span is 160 bytes, under the floor, so the core call returns 0 and the ring is UNTOUCHED -- written cursor
//   1200, drained 1000, the pending entry still queued, and a drain yields exactly P[0,200) (the whole ring,
//   not a truncated one). The same ring with minBytes 160 (exactly the span) withdraws 160 and truncates at
//   the cut (written 1040). The full JNI body with minBytes 161 on a fresh 200-byte ring returns 0 and has
//   FLUSHED it (drain empty; rebased to drained as today's flush does: written == drained == kWdBase 1000, the
//   1200 - 200 of the flushed bytes).
// TA2 (user-observable): A skip whose fade would be shorter than the floor (under 20 ms, or one chunk) is the
//   plain skip: the old track is cut cleanly, with no sliver of a fade and no half-truncated buffer.
// TA3 (semantics; native, ON-DEVICE gtest): the floor "fewer bytes than minBytes beyond the cut returns 0
//   and today's flush runs", the "nothing is modified on 0" contract. Fails if the floor is ignored, is applied
//   after the truncation, or the refusal mutates the ring.
TEST_F(WovenWithdrawTest, FewerBytesThanTheFloorRefuseUntouchedThenFlush) {
    const std::vector<uint8_t> P = WdPattern(200, 11);
    std::vector<uint8_t> out(kWdCap, 0xEE);
    Append(P);
    TestHarness_PushPendingNorm(kWdBase + 20, 0.5f);
    ASSERT_EQ(TestHarness_CallWithdrawReservoirCore(40, 1000, 161, out.data(), kWdCap), 0);
    EXPECT_EQ(TestHarness_GetCumulativeWrittenBytes(), kWdBase + 200);
    EXPECT_EQ(TestHarness_GetCumulativeDrainedBytes(), kWdBase);
    EXPECT_EQ(Fifo().size(), 1u) << "the refusal changed nothing";
    EXPECT_EQ(out[0], 0xEE) << "nothing was copied out";
    EXPECT_EQ(DrainAll(), P) << "the whole ring is intact";

    Restart(kWdBase);
    Append(P);
    ASSERT_EQ(TestHarness_CallWithdrawReservoirCore(40, 1000, 160, out.data(), kWdCap), 160);
    EXPECT_EQ(TestHarness_GetCumulativeWrittenBytes(), kWdBase + 40);

    Restart(kWdBase);
    Append(P);
    EXPECT_EQ(TestHarness_CallWithdrawOrFlush(40, 1000, 161, out.data(), kWdCap), 0);
    EXPECT_TRUE(DrainAll().empty()) << "the refusal fell to the flush";
    EXPECT_EQ(TestHarness_GetCumulativeWrittenBytes(), kWdBase) << "rebased to drained, as today's flush (1200 - 200)";
    EXPECT_EQ(TestHarness_GetCumulativeDrainedBytes(), kWdBase) << "flush: written == drained";
}

// TA1 (what tested): With the wire declared non-PCM (g_gain_applicable false: DoP or native DSD) and 200 bytes
//   in the ring, the core withdrawal (guard 40, max 1000, min 0) returns -1 and the ring is untouched (written
//   1200, a drain yields P[0,200)); the full JNI body returns -1 and flushes. With the wire PCM again the same
//   call withdraws 160.
// TA2 (user-observable): On a DSD path a skip never mixes two tracks' bits: it is the plain cut of today.
// TA3 (semantics; native, ON-DEVICE gtest): "refuses DoP and native DSD"; the charter's bit-perfect DSD
//   path is never run through a fade. Fails if a DSD wire can be withdrawn.
TEST_F(WovenWithdrawTest, ADopOrNativeDsdWireIsRefusedUntouchedAndFlushed) {
    const std::vector<uint8_t> P = WdPattern(200, 13);
    std::vector<uint8_t> out(kWdCap, 0xEE);
    Append(P);
    TestHarness_SetGainApplicable(0);
    EXPECT_EQ(Withdraw(40, 1000, out), -1);
    EXPECT_EQ(TestHarness_GetCumulativeWrittenBytes(), kWdBase + 200);
    EXPECT_EQ(DrainAll(), P) << "the refusal left the ring whole";

    Restart(kWdBase);
    TestHarness_SetGainApplicable(0);
    Append(P);
    EXPECT_EQ(TestHarness_CallWithdrawOrFlush(40, 1000, 0, out.data(), kWdCap), -1);
    EXPECT_TRUE(DrainAll().empty()) << "the refusal fell to the flush";

    Restart(kWdBase);
    Append(P);
    EXPECT_EQ(Withdraw(40, 1000, out), 160) << "a PCM wire withdraws";
}

// TA1 (what tested): Append 200 bytes (base 1000/1000) and push boundary markers at written thresholds 1020, 1040,
//   1100 and 1200 (epochs 1..4). Withdraw guard 40 (cut at written 1040): the call returns 160 and exactly the markers
//   AT OR BEFORE the cut survive -- count 2, thresholds 1020 and 1040 in order; the two beyond (1100, 1200) name bytes
//   that will never be deployed and are gone. A refused withdrawal (minBytes 161 over the 160-byte span) leaves all
//   four markers in place (count 4).
// TA2 (user-observable): After a skip fade, the old track's end-of-track marker never fires on the new track's bytes:
//   the queue does not advance a second time, and the new track's time display is not disturbed.
// TA3 (semantics; native, ON-DEVICE gtest): fold 2 item 8 "the native code clears the boundary markers beyond the
//   cut"; queue.TR6(b) marker discipline (a marker is a threshold in the written cursor). Fails if a marker beyond the
//   cut survives, one at or before it is dropped, or a refusal mutates the markers.
TEST_F(WovenWithdrawTest, BoundaryMarkersBeyondTheCutAreDroppedThoseAtOrBeforeSurviveAndARefusalKeepsAll) {
    const std::vector<uint8_t> P = WdPattern(200, 17);
    std::vector<uint8_t> out(kWdCap, 0xEE);
    Append(P);
    const long long thresholds[] = {kWdBase + 20, kWdBase + 40, kWdBase + 100, kWdBase + 200};
    int epoch = 1;
    for (long long t : thresholds) TestHarness_PushBoundaryMarker(t, epoch++);
    ASSERT_EQ(TestHarness_GetBoundaryMarkerCount(), 4);

    ASSERT_EQ(TestHarness_CallWithdrawReservoirCore(40, 1000, 161, out.data(), kWdCap), 0);
    EXPECT_EQ(TestHarness_GetBoundaryMarkerCount(), 4) << "a refusal changes nothing";

    ASSERT_EQ(Withdraw(40, 1000, out), 160);
    ASSERT_EQ(TestHarness_GetBoundaryMarkerCount(), 2);
    EXPECT_EQ(TestHarness_GetBoundaryMarkerThresholdAt(0), kWdBase + 20);
    EXPECT_EQ(TestHarness_GetBoundaryMarkerThresholdAt(1), kWdBase + 40);
    EXPECT_EQ(TestHarness_GetBoundaryMarkerThresholdAt(2), -1);
}

// =====================================================================
// The native digital limit: the (factor, ceiling) PAIR.
//
// The normalization factor and its per-track ceiling are ONE unit in the transport (g_norm_live packs both in a single
// atomic word). ApplyGain forms the louder channel's gain as min(lever x factor, ceiling) and keeps the balance ratio; a ceiling of
// FLT_MAX is the pass-through sentinel (lever x factor, bit-exact); the unity bypass tests the EFFECTIVE product.
// Every number below is HAND-FIGURED in exact binary fractions (powers of two), never read back from the code under test.
// Tolerances are stated where a float division is involved (the parity table: 2e-6 relative, a few ulp).
//
// ON-DEVICE ONLY (declared reach): this binary is NDK cross-compiled and runs on the device
// (the JVM suite cannot reach it).
//
// Per-test attestation (Doctrine/test_attestation_charter.md): TA1 / TA2 / TA3 on every test.
// =====================================================================

extern "C" {
// Normalization-pair hooks (usb_iso_transport.cpp, INTEGRITY_TEST_HARNESS_ENABLED block).
void  TestHarness_SetNormLivePair(float factor, float ceiling);
float TestHarness_GetNormCeilingLive();
void  TestHarness_StageNormAtWrittenPair(float factor, float ceiling);
void  TestHarness_UpdatePendingNormPair(float factor, float ceiling);
void  TestHarness_PushPendingNormPair(long long threshold, float factor, float ceiling);
int   TestHarness_GetPendingNormCeilingAt(int index, float* ceilingOut);
float TestHarness_EffectiveNormLive(float gainLeft, float gainRight);
void  TestHarness_EffectiveGainPairLive(float gainLeft, float gainRight, float* outLeft, float* outRight);
float TestHarness_SanitizeNormalizationCeiling(float ceiling);
}

namespace {

// The returned-level chunk: 12 frames of S32 stereo (96 bytes): threshold 32 is frame 4, threshold 64 is frame 8.
constexpr int kRlFrames = 12;

class ReturnedLevelNativeTest : public ::testing::Test {
protected:
    void Reset() {
        TestHarness_SetNormLivePair(1.0f, FLT_MAX);
        TestHarness_ClearPendingNorm();
        TestHarness_SetCumulativeWrittenBytes(0);
        TestHarness_SetCumulativeDrainedBytes(0);
        TestHarness_SetReservoirFill(0);
    }
    void SetUp() override { Reset(); }
    void TearDown() override { Reset(); }
    // The pair staged exactly as the JNI does (threshold = g_cumulative_written_bytes at the call).
    void StagePairAt(long long threshold, float factor, float ceiling) {
        TestHarness_SetCumulativeWrittenBytes(threshold);
        TestHarness_StageNormAtWrittenPair(factor, ceiling);
    }
    // Expected stream: per-sample gain by (byte offset, channel), double multiply truncated toward zero (ExpectS32).
    static std::vector<int32_t> Expect(const std::vector<uint8_t>& in,
                                       const std::function<float(long long, int)>& gainAt) {
        std::vector<int32_t> out(in.size() / 4);
        const auto* s = reinterpret_cast<const int32_t*>(in.data());
        for (size_t i = 0; i < out.size(); i++) {
            out[i] = ExpectS32(s[i], gainAt(static_cast<long long>(i) * 4, static_cast<int>(i & 1)));
        }
        return out;
    }
};

}  // namespace

// TA1 (what tested): the REAL worker assembly path (ApplyGainAcrossPendingNorm) over one 96-byte chunk of S32 stereo with levers
//   (0.5, 0.5) and the live pair (1.0, FLT_MAX); a pair (4.0, 0.25) staged at byte 32 and a pair (1.5, 4.0) staged at byte 64.
//   Hand figures: bytes [0,32): norm 1, gain 0.5 x 1 = 0.5. Bytes [32,64): the louder channel is bounded at ceiling 0.25, so the gain is
//   exactly 0.25 (NOT the unbounded 0.5 x 4 = 2.0). Bytes [64,96): ceiling 4.0 / lever 0.5 = 8 does not bind factor 1.5, so the gain
//   is 0.5 x 1.5 = 0.75. The live pair ends (1.5, 4.0) and the FIFO is empty.
// TA2: a boost that would have lifted the file's own true peak past full scale is held where the file allows, at the byte where
//   its track begins, and a quiet track is granted its whole want: the ceiling travels with its factor across the boundary.
// TA3: factor and ceiling are ONE unit; byte-exact at the boundary byte.
// Fails if: the ceiling is not carried through StageNormalizationAtWrittenLocked / the promotion, or ApplyGain stops forming the min.
TEST_F(ReturnedLevelNativeTest, TheCeilingBoundsTheProductAcrossAThresholdThroughTheRealAssemblyPath) {
    std::vector<uint8_t> chunk = MakeS32Stereo(kRlFrames);
    const std::vector<uint8_t> original = chunk;
    StagePairAt(32, 4.0f, 0.25f);
    StagePairAt(64, 1.5f, 4.0f);
    float ceiling = 0.0f;
    ASSERT_EQ(TestHarness_GetPendingNormCount(), 2);
    ASSERT_EQ(TestHarness_GetPendingNormCeilingAt(0, &ceiling), 1);
    EXPECT_EQ(ceiling, 0.25f) << "the staged ceiling rides its entry";
    ASSERT_EQ(TestHarness_GetPendingNormCeilingAt(1, &ceiling), 1);
    EXPECT_EQ(ceiling, 4.0f);
    EXPECT_EQ(TestHarness_GetPendingNormCeilingAt(2, &ceiling), 0);

    AssembleS32(chunk, /*drainedBefore=*/0, 0.5f, 0.5f);

    const std::vector<int32_t> expected = Expect(original, [](long long b, int) { return b < 32 ? 0.5f : (b < 64 ? 0.25f : 0.75f); });
    EXPECT_EQ(AsS32(chunk), expected);
    EXPECT_EQ(TestHarness_GetPendingNormCount(), 0);
    EXPECT_EQ(TestHarness_GetNormLive(), 1.5f);
    EXPECT_EQ(TestHarness_GetNormCeilingLive(), 4.0f) << "the ceiling was promoted with its factor";
}

// TA1: levers (0.5, 0.25) and the live pair (4.0, 0.25): the louder (left) channel is bounded at exactly 0.25 and the right channel
//   keeps the lever ratio: 0.25 x (0.25 / 0.5) = 0.125. Hand: left x0.25, right x0.125 (a 2:1 ratio, as the levers). Mirrored (right louder):
//   levers (0.25, 0.5): left x0.125, right x0.25. The pair probe returns the same effective gains.
// TA2: the stereo image the listener balanced is the image the limit leaves: the limit never collapses a balance setting to one value.
// TA3: balance preserved at the limit.
// Fails if: the bound is applied per channel (both channels forced to the ceiling) or the ratio is lost.
TEST_F(ReturnedLevelNativeTest, TheBalanceRatioIsPreservedAtTheLimit) {
    TestHarness_SetNormLivePair(4.0f, 0.25f);
    const std::vector<uint8_t> original = MakeS32Stereo(kRlFrames);

    std::vector<uint8_t> leftLouder = original;
    AssembleS32(leftLouder, 0, 0.5f, 0.25f);
    EXPECT_EQ(AsS32(leftLouder), Expect(original, [](long long, int ch) { return ch == 0 ? 0.25f : 0.125f; }));

    std::vector<uint8_t> rightLouder = original;
    AssembleS32(rightLouder, 0, 0.25f, 0.5f);
    EXPECT_EQ(AsS32(rightLouder), Expect(original, [](long long, int ch) { return ch == 0 ? 0.125f : 0.25f; }));

    float l = 0.0f, r = 0.0f;
    TestHarness_EffectiveGainPairLive(0.5f, 0.25f, &l, &r);
    EXPECT_EQ(l, 0.25f);
    EXPECT_EQ(r, 0.125f);
}

// TA1: the sentinel passes bit-exactly: the live pair (0.8f, FLT_MAX) assembled with levers (0.9f, 0.7f) is byte-identical to the
//   one-argument factor 0.8f (TestHarness_SetNormLive) on the same dither seed, and the probe returns exactly 0.9f x 0.8f and
//   0.7f x 0.8f (compared by bits). A tiny lever pair (1e-30) with factor 3 gives the finite 3e-30, never inf from FLT_MAX / 1e-30.
// TA2: a cut, a SafeDuck, a ReplayGain or a NONE level sounds exactly as it did before the ceiling existed.
// TA3: the sentinel skips the division; other surfaces are untouched.
// Fails if: the sentinel runs through the division, or the pair path rounds differently from lever x factor.
TEST_F(ReturnedLevelNativeTest, TheSentinelPassesBitExactlyAndNeverDividesIntoInfinity) {
    const std::vector<uint8_t> original = MakeS32Stereo(kRlFrames);
    TestHarness_SetNormLivePair(0.8f, FLT_MAX);
    std::vector<uint8_t> viaPair = original;
    TestHarness_ApplyGainAcrossPendingNorm(4, 0, 0.9f, 0.7f, 2, 8, 777ULL, viaPair.data(), static_cast<int>(viaPair.size()), 0);
    TestHarness_SetNormLivePair(1.0f, FLT_MAX);
    TestHarness_SetNormLive(0.8f);
    std::vector<uint8_t> viaOneArg = original;
    TestHarness_ApplyGainAcrossPendingNorm(4, 0, 0.9f, 0.7f, 2, 8, 777ULL, viaOneArg.data(), static_cast<int>(viaOneArg.size()), 0);
    EXPECT_EQ(viaPair, viaOneArg);
    EXPECT_NE(viaPair, original) << "sanity: the product acted";

    TestHarness_SetNormLivePair(0.8f, FLT_MAX);
    float l = 0.0f, r = 0.0f;
    TestHarness_EffectiveGainPairLive(0.9f, 0.7f, &l, &r);
    const float wantL = 0.9f * 0.8f, wantR = 0.7f * 0.8f;
    EXPECT_EQ(0, std::memcmp(&l, &wantL, sizeof l)) << "lever x factor, bit for bit";
    EXPECT_EQ(0, std::memcmp(&r, &wantR, sizeof r));

    TestHarness_SetNormLivePair(3.0f, FLT_MAX);
    TestHarness_EffectiveGainPairLive(1e-30f, 1e-30f, &l, &r);
    EXPECT_TRUE(std::isfinite(l) && std::isfinite(r)) << "no inf from FLT_MAX / 1e-30";
    EXPECT_NEAR(l, 3e-30f, 1e-35f);
}

// TA1: the unity bypass tests the EFFECTIVE product. Levers (0.5, 0.5), pair (4.0, 1.0): the louder gain is exactly the ceiling 1.0
//   (norm min(4, 1.0 / 0.5 = 2) = 2, 0.5 x 2 = 1.0): the chunk is byte-for-byte UNTOUCHED. Asymmetric levers (0.5, 0.25) with the same pair:
//   left gain exactly 1.0 (its samples untouched, the per-sample bypass), right 1.0 x (0.25 / 0.5) = 0.5 (halved). Control: levers (0.5, 0.5)
//   with the pair (1.0, FLT_MAX) (product 0.5) DO act.
// TA2: a track the file's peak allows at exactly unity does not run a dither-and-clamp pass over bit-perfect bytes.
// TA3: the unity bypass tests the product, not the lever.
// Fails if: the bypass is tested on the lever alone, or the bound is applied after it.
TEST_F(ReturnedLevelNativeTest, AFactorThatBoundsToExactlyUnityTakesTheBypass) {
    const std::vector<uint8_t> original = MakeS32Stereo(kRlFrames);
    TestHarness_SetNormLivePair(4.0f, 1.0f);

    std::vector<uint8_t> exact = original;
    AssembleS32(exact, 0, 0.5f, 0.5f);
    EXPECT_EQ(exact, original) << "effective product exactly 1.0: bypass, bytes untouched";

    std::vector<uint8_t> asym = original;
    AssembleS32(asym, 0, 0.5f, 0.25f);
    EXPECT_EQ(AsS32(asym), Expect(original, [](long long, int ch) { return ch == 0 ? 1.0f : 0.5f; }))
        << "left exact unity (untouched), right keeps the lever ratio";

    TestHarness_SetNormLivePair(1.0f, FLT_MAX);
    std::vector<uint8_t> control = original;
    AssembleS32(control, 0, 0.5f, 0.5f);
    EXPECT_NE(control, original);
}

// TA1: a muted lever pair makes no NaN and no inf. Levers (0, 0) under the pair (4.0, 0.5): effective gains 0 and 0 (the division is skipped),
//   the chunk assembles to all zeros, the norm probe reads finite. One channel muted, (0.5, 0): left bounded at 0.5, right 0. Mirrored (0, 0.5).
// TA2: a listener who mutes the output never gets a burst, and a one-sided mute stays one-sided.
// TA3: no division by a zero lever.
// Fails if: the bound divides by max(gL, gR) = 0 (NaN / inf).
TEST_F(ReturnedLevelNativeTest, AMutedLeverPairProducesNoNaNAndStaysMuted) {
    const std::vector<uint8_t> original = MakeS32Stereo(kRlFrames);
    TestHarness_SetNormLivePair(4.0f, 0.5f);
    float l = -1.0f, r = -1.0f;
    TestHarness_EffectiveGainPairLive(0.0f, 0.0f, &l, &r);
    EXPECT_EQ(l, 0.0f);
    EXPECT_EQ(r, 0.0f);
    EXPECT_TRUE(std::isfinite(TestHarness_EffectiveNormLive(0.0f, 0.0f)));
    std::vector<uint8_t> muted = original;
    AssembleS32(muted, 0, 0.0f, 0.0f);
    EXPECT_EQ(AsS32(muted), std::vector<int32_t>(muted.size() / 4, 0));

    std::vector<uint8_t> leftOnly = original;
    AssembleS32(leftOnly, 0, 0.5f, 0.0f);
    EXPECT_EQ(AsS32(leftOnly), Expect(original, [](long long, int ch) { return ch == 0 ? 0.5f : 0.0f; }));
    std::vector<uint8_t> rightOnly = original;
    AssembleS32(rightOnly, 0, 0.0f, 0.5f);
    EXPECT_EQ(AsS32(rightOnly), Expect(original, [](long long, int ch) { return ch == 0 ? 0.0f : 0.5f; }));
}

// TA1: the ceiling sanitizer: NaN, +inf, -inf, 0, -0.5 and -0.0 all become 1.0 (never the sentinel); FLT_MAX, 1.0, 0.5 and 2.0 pass unchanged.
// TA2: a corrupt ceiling can only ever hold the level at unity, never lift the limit or mute the track.
// TA3: a corrupt ceiling is 1.0, never the sentinel.
// Fails if: a corrupt ceiling maps to FLT_MAX (an unbounded boost) or a valid one is altered.
TEST_F(ReturnedLevelNativeTest, TheCeilingSanitizerMapsCorruptValuesToOneAndNeverToTheSentinel) {
    for (float bad : {NAN, INFINITY, -INFINITY, 0.0f, -0.5f, -0.0f}) {
        EXPECT_EQ(TestHarness_SanitizeNormalizationCeiling(bad), 1.0f) << "input " << bad;
    }
    for (float good : {FLT_MAX, 1.0f, 0.5f, 2.0f}) {
        EXPECT_EQ(TestHarness_SanitizeNormalizationCeiling(good), good) << "input " << good;
    }
}

// TA1: the unit through the FIFO. (a) A staged pair reads back factor AND ceiling from its entry. (b) UpdatePendingNormPair overwrites the
//   NEWEST entry's both halves and leaves the older entry whole; with an EMPTY FIFO it writes the live pair. (c) The promote-newest moves BOTH
//   halves to live and empties the FIFO. (d) The real reservoir flush does the same.
// TA2: a mode toggle landing while a boundary is staged re-levels the incoming track with its own ceiling; the outgoing track keeps its own.
// TA3: every carrier moves the pair.
// Fails if: any of stage / update / promote / flush moves the factor without the ceiling, or the update touches the older entry.
TEST_F(ReturnedLevelNativeTest, StageUpdateAndPromoteMoveTheCeilingWithItsFactor) {
    StagePairAt(40, 3.0f, 0.5f);
    StagePairAt(80, 2.0f, 1.5f);
    long long t = 0;
    float f = 0.0f, c = 0.0f;
    ASSERT_EQ(TestHarness_GetPendingNormAt(0, &t, &f), 1);
    ASSERT_EQ(TestHarness_GetPendingNormCeilingAt(0, &c), 1);
    EXPECT_EQ(t, 40);
    EXPECT_EQ(f, 3.0f);
    EXPECT_EQ(c, 0.5f);

    TestHarness_UpdatePendingNormPair(5.0f, 0.75f);
    ASSERT_EQ(TestHarness_GetPendingNormCount(), 2);
    ASSERT_EQ(TestHarness_GetPendingNormAt(1, &t, &f), 1);
    ASSERT_EQ(TestHarness_GetPendingNormCeilingAt(1, &c), 1);
    EXPECT_EQ(t, 80) << "the threshold is the stage's, untouched";
    EXPECT_EQ(f, 5.0f);
    EXPECT_EQ(c, 0.75f) << "the newest entry's ceiling moved with its factor";
    ASSERT_EQ(TestHarness_GetPendingNormAt(0, &t, &f), 1);
    ASSERT_EQ(TestHarness_GetPendingNormCeilingAt(0, &c), 1);
    EXPECT_EQ(f, 3.0f) << "the older entry is whole";
    EXPECT_EQ(c, 0.5f);
    EXPECT_EQ(TestHarness_GetNormLive(), 1.0f);
    EXPECT_EQ(TestHarness_GetNormCeilingLive(), FLT_MAX) << "an update with a pending entry never touches the live pair";

    TestHarness_PromoteNewestPendingNorm();
    EXPECT_EQ(TestHarness_GetPendingNormCount(), 0);
    EXPECT_EQ(TestHarness_GetNormLive(), 5.0f);
    EXPECT_EQ(TestHarness_GetNormCeilingLive(), 0.75f);

    TestHarness_UpdatePendingNormPair(2.0f, 0.125f);   // nothing pending: the live pair
    EXPECT_EQ(TestHarness_GetNormLive(), 2.0f);
    EXPECT_EQ(TestHarness_GetNormCeilingLive(), 0.125f);

    // (d) the real reservoir flush (re-base + promote-newest) carries the staged pair
    TestHarness_SetNormLivePair(1.0f, FLT_MAX);
    TestHarness_InitReservoir(/*capacityBytes=*/256, /*bytesPerMs=*/8);
    std::vector<uint8_t> a = MakeS32Stereo(5);
    EXPECT_EQ(TestHarness_AppendToReservoir(a.data(), static_cast<int>(a.size())), static_cast<int>(a.size()));
    TestHarness_StageNormAtWrittenPair(6.0f, 0.375f);
    EXPECT_EQ(TestHarness_GetPendingNormCount(), 1);
    EXPECT_EQ(TestHarness_CallNativeFlushReservoir(), 1);
    EXPECT_EQ(TestHarness_GetPendingNormCount(), 0);
    EXPECT_EQ(TestHarness_GetNormLive(), 6.0f);
    EXPECT_EQ(TestHarness_GetNormCeilingLive(), 0.375f) << "the flush promoted the ceiling with the factor";
    TestHarness_DestroyReservoir();
}

// TA1: the reservoir WITHDRAWAL (the skip fade's step 1) stages the entry at the cut carrying the pair IN FORCE there. (a) no entries, live
//   pair (1.5, 0.75): the cut entry is (1.5, 0.75). (b) entries (base+10, 2.0, 0.5) kept and (base+100, 3.0, 0.25) dropped: the cut entry is
//   (2.0, 0.5), the newest KEPT entry's pair, and the dropped entry's ceiling does not survive.
// TA2: the guard bytes of the outgoing track play under the outgoing track's own limit, the faded-in track under its own.
// TA3: the withdrawal moves the pair; the cut entry carries what is in force.
// Fails if: the withdrawal re-stages the factor with the sentinel or the default ceiling.
TEST_F(WovenWithdrawTest, TheCutEntryCarriesTheCeilingInForceAtTheCut) {
    const std::vector<uint8_t> P = WdPattern(200, 5);
    TestHarness_SetNormLivePair(1.5f, 0.75f);
    Append(P);
    std::vector<uint8_t> out(kWdCap, 0xEE);
    ASSERT_EQ(Withdraw(40, 1000, out), 160);
    long long t = 0;
    float f = 0.0f, c = 0.0f;
    ASSERT_EQ(TestHarness_GetPendingNormCount(), 1);
    ASSERT_EQ(TestHarness_GetPendingNormAt(0, &t, &f), 1);
    ASSERT_EQ(TestHarness_GetPendingNormCeilingAt(0, &c), 1);
    EXPECT_EQ(t, kWdBase + 40);
    EXPECT_EQ(f, 1.5f);
    EXPECT_EQ(c, 0.75f) << "no entries: the live pair's ceiling";

    Restart(kWdBase);
    TestHarness_SetNormLivePair(1.5f, 0.75f);
    Append(P);
    TestHarness_PushPendingNormPair(kWdBase + 10, 2.0f, 0.5f);
    TestHarness_PushPendingNormPair(kWdBase + 100, 3.0f, 0.25f);
    ASSERT_EQ(Withdraw(40, 1000, out), 160);
    ASSERT_EQ(TestHarness_GetPendingNormCount(), 2) << "the kept entry and the cut entry";
    ASSERT_EQ(TestHarness_GetPendingNormAt(1, &t, &f), 1);
    ASSERT_EQ(TestHarness_GetPendingNormCeilingAt(1, &c), 1);
    EXPECT_EQ(t, kWdBase + 40);
    EXPECT_EQ(f, 2.0f);
    EXPECT_EQ(c, 0.5f) << "the newest kept entry's ceiling, not the dropped entry's 0.25 nor the live 0.75";
    ASSERT_EQ(TestHarness_GetPendingNormCeilingAt(0, &c), 1);
    EXPECT_EQ(c, 0.5f);
    EXPECT_EQ(TestHarness_GetNormCeilingLive(), 0.75f) << "none promoted";
}

// TA1: the transport reset restores (1.0, FLT_MAX): with the live pair (4.0, 0.125) and a pending entry (64, 2.0, 0.25), the REAL
//   nativeOpenIsoOutput (on /dev/null; it runs ResetTransportLocked first, then fails typed at the ioctl) leaves live factor 1.0, live
//   ceiling FLT_MAX and an empty FIFO.
// TA2: a new session never inherits the last track's limit nor its factor; the Kotlin session re-pushes the pair right after open.
// TA3: resets restore the sentinel.
// Fails if: the reset restores the factor alone (a stale finite ceiling would silently bound the next session) or the sentinel is not FLT_MAX.
TEST_F(ReturnedLevelNativeTest, TheTransportResetRestoresUnityAndTheSentinel) {
    TestHarness_SetNormLivePair(4.0f, 0.125f);
    TestHarness_PushPendingNormPair(64, 2.0f, 0.25f);
    ASSERT_EQ(TestHarness_GetPendingNormCount(), 1);
    EXPECT_EQ(OpenOnDevNull(2048, 8), 0) << "/dev/null is not a USB device; the open fails after its reset";
    EXPECT_EQ(TestHarness_GetNormLive(), 1.0f);
    EXPECT_EQ(TestHarness_GetNormCeilingLive(), FLT_MAX);
    EXPECT_EQ(TestHarness_GetPendingNormCount(), 0);
}

// TA1: the parity table. For 105 rows (factor, ceiling, gL, gR) the native EffectiveNormLive(gL, gR) -- the louder channel's effective gain divided by
//   its lever, i.e. the effective norm -- equals the Kotlin law's value min(factor, ceiling / max(gL, gR)) (the factor itself for the FLT_MAX
//   sentinel), the expected column hard-coded from that formula in double precision over the float inputs. Tolerance 2e-6 relative (a float division
//   and a float multiply: a few ulp). The same 105 rows are asserted against appliedNormalization's DIGITAL arm in the JVM suite
//   (GainControllerReturnedLevelG2Test), within 1e-5 relative (dB / double).
//   Rows are the pairs Kotlin can produce: a boost with a finite ceiling, or any factor with the sentinel (a cut, ReplayGain, NONE).
// TA2: the readout and the Pipeline Card state the level the native stage applies, not an approximation of it.
// TA3: displayed = applied; the Kotlin mirror.
// Fails if: the native formation and the Kotlin mirror diverge by more than the stated tolerance on any row.
TEST_F(ReturnedLevelNativeTest, EffectiveNormEqualsTheKotlinLawAcrossTheParityTable) {
    struct Row { float factor, ceiling, gL, gR, expected; };
    static const Row kRows[] = {
    {1.25f, 0.5f, 1.0f, 1.0f, 0.5f},
    {1.25f, 0.5f, 0.5f, 0.5f, 1.0f},
    {1.25f, 0.5f, 0.316227764f, 0.316227764f, 1.25f},
    {1.25f, 0.5f, 0.800000012f, 0.400000006f, 0.624999991f},
    {1.25f, 0.5f, 0.400000006f, 0.800000012f, 0.624999991f},
    {1.25f, 1.0f, 1.0f, 1.0f, 1.0f},
    {1.25f, 1.0f, 0.5f, 0.5f, 1.25f},
    {1.25f, 1.0f, 0.316227764f, 0.316227764f, 1.25f},
    {1.25f, 1.0f, 0.800000012f, 0.400000006f, 1.24999998f},
    {1.25f, 1.0f, 0.400000006f, 0.800000012f, 1.24999998f},
    {1.25f, 1.41253757f, 1.0f, 1.0f, 1.25f},
    {1.25f, 1.41253757f, 0.5f, 0.5f, 1.25f},
    {1.25f, 1.41253757f, 0.316227764f, 0.316227764f, 1.25f},
    {1.25f, 1.41253757f, 0.800000012f, 0.400000006f, 1.25f},
    {1.25f, 1.41253757f, 0.400000006f, 0.800000012f, 1.25f},
    {1.25f, 2.0f, 1.0f, 1.0f, 1.25f},
    {1.25f, 2.0f, 0.5f, 0.5f, 1.25f},
    {1.25f, 2.0f, 0.316227764f, 0.316227764f, 1.25f},
    {1.25f, 2.0f, 0.800000012f, 0.400000006f, 1.25f},
    {1.25f, 2.0f, 0.400000006f, 0.800000012f, 1.25f},
    {2.0f, 0.5f, 1.0f, 1.0f, 0.5f},
    {2.0f, 0.5f, 0.5f, 0.5f, 1.0f},
    {2.0f, 0.5f, 0.316227764f, 0.316227764f, 1.58113884f},
    {2.0f, 0.5f, 0.800000012f, 0.400000006f, 0.624999991f},
    {2.0f, 0.5f, 0.400000006f, 0.800000012f, 0.624999991f},
    {2.0f, 1.0f, 1.0f, 1.0f, 1.0f},
    {2.0f, 1.0f, 0.5f, 0.5f, 2.0f},
    {2.0f, 1.0f, 0.316227764f, 0.316227764f, 2.0f},
    {2.0f, 1.0f, 0.800000012f, 0.400000006f, 1.24999998f},
    {2.0f, 1.0f, 0.400000006f, 0.800000012f, 1.24999998f},
    {2.0f, 1.41253757f, 1.0f, 1.0f, 1.41253757f},
    {2.0f, 1.41253757f, 0.5f, 0.5f, 2.0f},
    {2.0f, 1.41253757f, 0.316227764f, 0.316227764f, 2.0f},
    {2.0f, 1.41253757f, 0.800000012f, 0.400000006f, 1.76567194f},
    {2.0f, 1.41253757f, 0.400000006f, 0.800000012f, 1.76567194f},
    {2.0f, 2.0f, 1.0f, 1.0f, 2.0f},
    {2.0f, 2.0f, 0.5f, 0.5f, 2.0f},
    {2.0f, 2.0f, 0.316227764f, 0.316227764f, 2.0f},
    {2.0f, 2.0f, 0.800000012f, 0.400000006f, 2.0f},
    {2.0f, 2.0f, 0.400000006f, 0.800000012f, 2.0f},
    {4.0f, 0.5f, 1.0f, 1.0f, 0.5f},
    {4.0f, 0.5f, 0.5f, 0.5f, 1.0f},
    {4.0f, 0.5f, 0.316227764f, 0.316227764f, 1.58113884f},
    {4.0f, 0.5f, 0.800000012f, 0.400000006f, 0.624999991f},
    {4.0f, 0.5f, 0.400000006f, 0.800000012f, 0.624999991f},
    {4.0f, 1.0f, 1.0f, 1.0f, 1.0f},
    {4.0f, 1.0f, 0.5f, 0.5f, 2.0f},
    {4.0f, 1.0f, 0.316227764f, 0.316227764f, 3.16227768f},
    {4.0f, 1.0f, 0.800000012f, 0.400000006f, 1.24999998f},
    {4.0f, 1.0f, 0.400000006f, 0.800000012f, 1.24999998f},
    {4.0f, 1.41253757f, 1.0f, 1.0f, 1.41253757f},
    {4.0f, 1.41253757f, 0.5f, 0.5f, 2.82507515f},
    {4.0f, 1.41253757f, 0.316227764f, 0.316227764f, 4.0f},
    {4.0f, 1.41253757f, 0.800000012f, 0.400000006f, 1.76567194f},
    {4.0f, 1.41253757f, 0.400000006f, 0.800000012f, 1.76567194f},
    {4.0f, 2.0f, 1.0f, 1.0f, 2.0f},
    {4.0f, 2.0f, 0.5f, 0.5f, 4.0f},
    {4.0f, 2.0f, 0.316227764f, 0.316227764f, 4.0f},
    {4.0f, 2.0f, 0.800000012f, 0.400000006f, 2.49999996f},
    {4.0f, 2.0f, 0.400000006f, 0.800000012f, 2.49999996f},
    {8.0f, 0.5f, 1.0f, 1.0f, 0.5f},
    {8.0f, 0.5f, 0.5f, 0.5f, 1.0f},
    {8.0f, 0.5f, 0.316227764f, 0.316227764f, 1.58113884f},
    {8.0f, 0.5f, 0.800000012f, 0.400000006f, 0.624999991f},
    {8.0f, 0.5f, 0.400000006f, 0.800000012f, 0.624999991f},
    {8.0f, 1.0f, 1.0f, 1.0f, 1.0f},
    {8.0f, 1.0f, 0.5f, 0.5f, 2.0f},
    {8.0f, 1.0f, 0.316227764f, 0.316227764f, 3.16227768f},
    {8.0f, 1.0f, 0.800000012f, 0.400000006f, 1.24999998f},
    {8.0f, 1.0f, 0.400000006f, 0.800000012f, 1.24999998f},
    {8.0f, 1.41253757f, 1.0f, 1.0f, 1.41253757f},
    {8.0f, 1.41253757f, 0.5f, 0.5f, 2.82507515f},
    {8.0f, 1.41253757f, 0.316227764f, 0.316227764f, 4.46683605f},
    {8.0f, 1.41253757f, 0.800000012f, 0.400000006f, 1.76567194f},
    {8.0f, 1.41253757f, 0.400000006f, 0.800000012f, 1.76567194f},
    {8.0f, 2.0f, 1.0f, 1.0f, 2.0f},
    {8.0f, 2.0f, 0.5f, 0.5f, 4.0f},
    {8.0f, 2.0f, 0.316227764f, 0.316227764f, 6.32455536f},
    {8.0f, 2.0f, 0.800000012f, 0.400000006f, 2.49999996f},
    {8.0f, 2.0f, 0.400000006f, 0.800000012f, 2.49999996f},
    {0.25f, FLT_MAX, 1.0f, 1.0f, 0.25f},
    {0.25f, FLT_MAX, 0.5f, 0.5f, 0.25f},
    {0.25f, FLT_MAX, 0.316227764f, 0.316227764f, 0.25f},
    {0.25f, FLT_MAX, 0.800000012f, 0.400000006f, 0.25f},
    {0.25f, FLT_MAX, 0.400000006f, 0.800000012f, 0.25f},
    {0.5f, FLT_MAX, 1.0f, 1.0f, 0.5f},
    {0.5f, FLT_MAX, 0.5f, 0.5f, 0.5f},
    {0.5f, FLT_MAX, 0.316227764f, 0.316227764f, 0.5f},
    {0.5f, FLT_MAX, 0.800000012f, 0.400000006f, 0.5f},
    {0.5f, FLT_MAX, 0.400000006f, 0.800000012f, 0.5f},
    {1.0f, FLT_MAX, 1.0f, 1.0f, 1.0f},
    {1.0f, FLT_MAX, 0.5f, 0.5f, 1.0f},
    {1.0f, FLT_MAX, 0.316227764f, 0.316227764f, 1.0f},
    {1.0f, FLT_MAX, 0.800000012f, 0.400000006f, 1.0f},
    {1.0f, FLT_MAX, 0.400000006f, 0.800000012f, 1.0f},
    {2.0f, FLT_MAX, 1.0f, 1.0f, 2.0f},
    {2.0f, FLT_MAX, 0.5f, 0.5f, 2.0f},
    {2.0f, FLT_MAX, 0.316227764f, 0.316227764f, 2.0f},
    {2.0f, FLT_MAX, 0.800000012f, 0.400000006f, 2.0f},
    {2.0f, FLT_MAX, 0.400000006f, 0.800000012f, 2.0f},
    {4.0f, FLT_MAX, 1.0f, 1.0f, 4.0f},
    {4.0f, FLT_MAX, 0.5f, 0.5f, 4.0f},
    {4.0f, FLT_MAX, 0.316227764f, 0.316227764f, 4.0f},
    {4.0f, FLT_MAX, 0.800000012f, 0.400000006f, 4.0f},
    {4.0f, FLT_MAX, 0.400000006f, 0.800000012f, 4.0f},
    };
    for (const Row& row : kRows) {
        TestHarness_SetNormLivePair(row.factor, row.ceiling);
        const float got = TestHarness_EffectiveNormLive(row.gL, row.gR);
        const float tol = 2e-6f * row.expected;
        EXPECT_NEAR(got, row.expected, tol) << "factor " << row.factor << " ceiling " << row.ceiling << " gL " << row.gL << " gR " << row.gR;
    }
}

// =====================================================================
// The duck is applied in full AFTER the bound, and the ceiling is exact.
//
// The lever pair (g_gain_left / g_gain_right) INCLUDES the audio-focus duck; the duck's own scale travels separately
// (nativeSetDuckScale) so the ceiling is formed against the USER lever: product = duck x min(user x factor, ceiling), never a
// refund of the duck. When the bound engages, the louder channel's gain is EXACTLY ceiling x duck.
// Hand figures use exact binary fractions (ceiling 1.125 = +1.02 dB, duck 0.25, levers 0.25 / 0.5) so every product is exact.
//
// ON-DEVICE ONLY (declared reach), as the suite above. Per-test attestation: TA1 / TA2 / TA3 on every test.
// =====================================================================

extern "C" {
void  TestHarness_SetDuckScale(float scale);
float TestHarness_GetDuckScale();
void Java_com_voxmachinaaudio_player_audio_UsbIsoJniBridge_nativeSetDuckScale(JNIEnv* env, jclass clazz, jfloat scale);
void Java_com_voxmachinaaudio_player_audio_UsbIsoJniBridge_nativeSetGain(JNIEnv* env, jclass clazz, jfloat left, jfloat right);
}

namespace {

class ReturnedLevelDuckTest : public ::testing::Test {
protected:
    void Reset() {
        TestHarness_SetNormLivePair(1.0f, FLT_MAX);
        TestHarness_SetDuckScale(1.0f);
        TestHarness_ClearPendingNorm();
        TestHarness_SetCumulativeWrittenBytes(0);
        TestHarness_SetCumulativeDrainedBytes(0);
        TestHarness_SetReservoirFill(0);
    }
    void SetUp() override { Reset(); }
    void TearDown() override { Reset(); }
    static float Louder(float gl, float gr) {
        float l = 0.0f, r = 0.0f;
        TestHarness_EffectiveGainPairLive(gl, gr, &l, &r);
        return gl >= gr ? l : r;
    }
    static bool SameBits(float a, float b) { return std::memcmp(&a, &b, sizeof a) == 0; }
};

}  // namespace

// TA1: duck scale 0.25 (the -12 dB focus duck, exact), user lever 1.0 so the lever pair is the user x duck = 0.25, pair (4.0 = +12 dB,
//   1.125 = +1 dB): the bound engages (ceiling 1.125 / user 1.0 < 4) and the louder gain is exactly ceiling x duck = 0.28125 (NOT the
//   unbounded 0.25 x 4.0 = 1.0, which would have refunded the duck). Assembled on the real path: samples x0.28125 (hand: 1024 x 9/32 = 288 per
//   unit). Then the un-ducked case: scale 1.0, user lever 0.25, factor 8.0 (+18 dB): bound 1.125 / 0.25 = 4.5 < 8 engages and the gain is the
//   ceiling 1.125 (the give-back: the quiet volume leaves the room); with factor 4.0 it does NOT engage (4.5 >= 4) and the whole want lands:
//   0.25 x 4.0 = 1.0.
// TA2: a phone call or a navigation prompt ducks the music and the level the normalizer gives back never refunds the duck; the user's own
//   lowered volume gives the normalizer room as before.
// TA3: never above the file's ceiling.
// Fails if: the bound is formed against the lever that already contains the duck.
TEST_F(ReturnedLevelDuckTest, TheDuckIsAppliedInFullAfterTheBoundAndAUserVolumeStillGivesRoom) {
    TestHarness_SetDuckScale(0.25f);
    TestHarness_SetNormLivePair(4.0f, 1.125f);
    EXPECT_EQ(Louder(0.25f, 0.25f), 0.28125f) << "ceiling x duck, not lever x factor (1.0)";
    const std::vector<uint8_t> original = MakeS32Stereo(kRlFrames);
    std::vector<uint8_t> ducked = original;
    AssembleS32(ducked, 0, 0.25f, 0.25f);
    EXPECT_EQ(AsS32(ducked), std::vector<int32_t>([&] {
        std::vector<int32_t> e(original.size() / 4);
        const auto* s = reinterpret_cast<const int32_t*>(original.data());
        for (size_t i = 0; i < e.size(); i++) e[i] = ExpectS32(s[i], 0.28125f);
        return e;
    }()));

    TestHarness_SetDuckScale(1.0f);
    TestHarness_SetNormLivePair(8.0f, 1.125f);
    EXPECT_EQ(Louder(0.25f, 0.25f), 1.125f) << "user volume 0.25, no duck: the give-back is held at the ceiling";
    TestHarness_SetNormLivePair(4.0f, 1.125f);
    EXPECT_EQ(Louder(0.25f, 0.25f), 1.0f) << "the whole want fits under the ceiling: 0.25 x 4.0, bound not engaged";
}

// TA1 (the tear): the scale and the lever are two stores. Un-ducking pushes the LEVER first and the scale second; ducking the scale
//   first. Pair (4.0, 1.125); the four intermediate states of one duck then one unduck, each checked against ceiling x scale_STORED:
//   duck: (scale 0.25, lever 1.0) -> 0.28125; (scale 0.25, lever 0.25) -> 0.28125. unduck: (scale 0.25, lever 1.0) -> 0.28125;
//   (scale 1.0, lever 1.0) -> 1.125. Every state is <= ceiling x stored scale and <= the ceiling: a tear can only under-boost, never exceed.
//   The reverse order is NOT asserted safe: (scale 1.0, lever 0.25) gives 1.0 (still <= ceiling 1.125, shown as a documentation bound).
// TA2: a duck that lands half-applied never lets a boost through above the file's peak.
// TA3: push order; the tear note at FormEffectiveGains.
// Fails if: the bound uses a stale scale larger than the lever-implied one in the push order the Kotlin side uses.
TEST_F(ReturnedLevelDuckTest, TheDuckPushOrderNeverLetsATearExceedTheCeilingTimesTheStoredScale) {
    TestHarness_SetNormLivePair(4.0f, 1.125f);
    struct State { float scale, lever, expectMax; };
    const State order[] = {
        {0.25f, 1.0f, 1.125f * 0.25f},    // duck, step 1: scale pushed first, lever still 1.0
        {0.25f, 0.25f, 1.125f * 0.25f},   // duck, step 2: the lever follows
        {0.25f, 1.0f, 1.125f * 0.25f},    // unduck, step 1: the lever pushed first, scale still 0.25
        {1.0f, 1.0f, 1.125f * 1.0f},      // unduck, step 2: the scale follows
    };
    for (const State& st : order) {
        TestHarness_SetDuckScale(st.scale);
        const float gain = Louder(st.lever, st.lever);
        EXPECT_LE(gain, st.expectMax) << "scale " << st.scale << " lever " << st.lever;
        EXPECT_LE(gain, 1.125f);
    }
    TestHarness_SetDuckScale(1.0f);
    EXPECT_EQ(Louder(0.25f, 0.25f), 1.0f) << "documentation: the reverse order still never exceeds the ceiling";
}

// TA1: the transport open and reset restore the duck scale 1.0 (the real nativeOpenIsoOutput on /dev/null runs ResetTransportLocked);
//   the JNI entry sanitizes: 0.25 stored; NaN, +inf, 0, -0.5 and 1.5 (a corrupt or growing scale could exceed the bound) store 1.0.
// TA2: a new session never opens ducked by the last session's duck; the Kotlin session re-pushes the scale right after open.
// TA3: "reset/open restore the duck scale".
// Fails if: the reset forgets the scale (a stale duck bounds the next session) or the seam stores an unsanitized scale.
TEST_F(ReturnedLevelDuckTest, TheOpenRestoresTheDuckScaleAndTheJniSeamSanitizesIt) {
    Java_com_voxmachinaaudio_player_audio_UsbIsoJniBridge_nativeSetDuckScale(nullptr, nullptr, 0.25f);
    EXPECT_EQ(TestHarness_GetDuckScale(), 0.25f);
    for (float bad : {NAN, INFINITY, 0.0f, -0.5f, 1.5f}) {
        Java_com_voxmachinaaudio_player_audio_UsbIsoJniBridge_nativeSetDuckScale(nullptr, nullptr, bad);
        EXPECT_EQ(TestHarness_GetDuckScale(), 1.0f) << "input " << bad;
    }
    TestHarness_SetDuckScale(0.25f);
    EXPECT_EQ(OpenOnDevNull(2048, 8), 0);
    EXPECT_EQ(TestHarness_GetDuckScale(), 1.0f) << "restored by the reset the open runs";
}

// TA1: when the bound engages the louder channel's gain is EXACTLY ceiling x duck, compared by BITS, over a grid of levers below 1 and
//   ceilings and two duck scales, with a factor (1000) the bound always engages against. The grid includes lever values where the naive
//   lever x (ceiling / lever) is NOT the ceiling in float (asserted as the premise: at least one grid point differs). The other channel keeps
//   the lever ratio to within 1 ulp. Ceiling 1.0 at duck 1.0 lands exactly 1.0 and the real assembly takes the unity bypass (bytes untouched).
// TA2: a track the file's own peak allows at exactly full scale is not rounded a hair over it, nor pushed through a dither-and-clamp pass.
// TA3: the exact bound; never above the file's ceiling; the unity bypass.
// Fails if: the bound is formed as lever x (ceiling / lever) (an ulp over the ceiling at some levers) or the unity bypass is not taken at 1.0.
TEST_F(ReturnedLevelDuckTest, TheEngagedBoundIsExactlyCeilingTimesDuckAndAOneCeilingTakesTheBypass) {
    const float levers[] = {0.3f, 0.7f, 0.9f, 0.123f, 0.0123f, 0.5f, 0.99f, 0.333333f, 0.05f, 0.8f};
    const float ceilings[] = {0.9f, 1.0f, 1.1f, 1.4125376f, 2.0f};
    const float ducks[] = {1.0f, 0.2511886f};
    int naiveDiffers = 0;
    TestHarness_SetNormLivePair(1000.0f, 1.0f);
    for (float duck : ducks) {
        TestHarness_SetDuckScale(duck);
        for (float c : ceilings) {
            TestHarness_SetNormLivePair(1000.0f, c);
            for (float user : levers) {
                const float lever = user * duck;   // the lever pair includes the duck
                float l = 0.0f, r = 0.0f;
                TestHarness_EffectiveGainPairLive(lever, lever * 0.5f, &l, &r);
                const float want = c * duck;
                EXPECT_TRUE(SameBits(l, want)) << "ceiling " << c << " duck " << duck << " user " << user << ": got " << l << " want " << want;
                const float exactR = static_cast<float>(static_cast<double>(l) * (static_cast<double>(lever * 0.5f) / static_cast<double>(lever)));
                EXPECT_LE(std::fabs(r - exactR), std::nextafter(exactR, INFINITY) - exactR + 0.0f) << "L/R ratio within 1 ulp";
                if (duck == 1.0f && !SameBits(lever * (c / lever), c)) naiveDiffers++;
            }
        }
    }
    EXPECT_GT(naiveDiffers, 0) << "premise: the grid includes levers where lever x (ceiling / lever) != ceiling in float";

    TestHarness_SetDuckScale(1.0f);
    TestHarness_SetNormLivePair(1000.0f, 1.0f);
    const std::vector<uint8_t> original = MakeS32Stereo(kRlFrames);
    for (float lever : {0.3f, 0.7f, 0.123f}) {
        std::vector<uint8_t> chunk = original;
        AssembleS32(chunk, 0, lever, lever);
        EXPECT_EQ(chunk, original) << "ceiling 1.0 at duck 1.0: exactly unity, bypass, lever " << lever;
    }
}

// TA1: the one formation, pinned by SOURCE in the JVM suite (GainControllerReturnedLevelG2CureTest): ApplyGain, FillDiagnosticsArrayLocked and
//   the harness probe each call FormEffectiveGains and nothing else forms lever x norm. Here the BEHAVIOUR: the diagnostics' native gain slots equal
//   the effective gains the real ApplyGain applies, bounded or not. Levers (0.25, 0.25), duck 0.25, pair (4.0, 1.125): slots 0.28125 x 65536 = 18432
//   on both channels (hand: 9/32 x 65536); with the pair (0.5, FLT_MAX) at levers (1.0, 0.5): slots 32768 and 16384.
// TA2: the field readout shows the limit the stage applies, when it engages.
// TA3: displayed = applied.
// Fails if: the diagnostics form the gain differently from ApplyGain.
TEST_F(ReturnedLevelDuckTest, TheDiagnosticsSlotsReportTheEffectiveGainsTheStageApplies) {
    jlong buf[38] = {};
    TestHarness_SetDuckScale(0.25f);
    TestHarness_SetNormLivePair(4.0f, 1.125f);
    Java_com_voxmachinaaudio_player_audio_UsbIsoJniBridge_nativeSetGain(nullptr, nullptr, 0.25f, 0.25f);
    TestHarness_FillDiagnosticsArray(buf, 38);
    EXPECT_EQ(buf[26], 18432);
    EXPECT_EQ(buf[27], 18432);
    TestHarness_SetDuckScale(1.0f);
    TestHarness_SetNormLivePair(0.5f, FLT_MAX);
    Java_com_voxmachinaaudio_player_audio_UsbIsoJniBridge_nativeSetGain(nullptr, nullptr, 1.0f, 0.5f);
    TestHarness_FillDiagnosticsArray(buf, 38);
    EXPECT_EQ(buf[26], 32768);
    EXPECT_EQ(buf[27], 16384);
    Java_com_voxmachinaaudio_player_audio_UsbIsoJniBridge_nativeSetGain(nullptr, nullptr, 1.0f, 1.0f);
}

// =====================================================================
// The native threshold move and the skip's entry.
//
// Every expected value below is HAND-FIGURED (frame =
// 8 bytes, S32 stereo; factors are powers of two, so every sample is trunc(s * g) exactly; thresholds are
// written-cursor byte counts), never read back from the code under test.
//
// Hooks are DIRECT (usb_iso_transport.cpp, INTEGRITY_TEST_HARNESS_ENABLED block): the real threshold move, the
// real withdrawal core with the hold flag and the cut-pair out-pointers, over the real reservoir, FIFO, drain
// cursor and assembly-time promotion. The GlHook adapter below is the one place the hook shapes are named.
//
// ON-DEVICE ONLY (declared reach): NDK cross-compiled, run on a device through adb.
//
// Per-test attestation (Doctrine/test_attestation_charter.md): TA1 / TA2 / TA3 on every test.
// =====================================================================

extern "C" {
// Threshold-move hooks (usb_iso_transport.cpp, INTEGRITY_TEST_HARNESS_ENABLED block).
long long TestHarness_MoveNewestPendingNormBy(long long deltaFrames);
void TestHarness_PushPendingNormMoved(long long threshold, float factor, float ceiling, int moved);
int TestHarness_GetPendingNormMovedAt(int index);
// The extended OrFlush harness (hold flag and cut-pair out pointers through the real WithdrawOrFlush).
int TestHarness_CallWithdrawOrFlushHold(int guardBytes, int maxBytes, int minBytes, uint8_t* out, int outCapacity,
                                        int hold, float* cutPairOut);
int TestHarness_CallWithdrawReservoirCoreHold(int guardBytes, int maxBytes, int minBytes,
                                              uint8_t* out, int outCapacity, int hold, float* cutFactorOut, float* cutCeilingOut);
}

namespace {

constexpr long long kGlSentinel = INT64_MAX;   // LLONG_MAX: the unplaced entry's threshold
constexpr float kGlUntouchedFactor = -7.0f;    // pre-fill of the out array: a failure must leave it as is
constexpr float kGlUntouchedCeiling = -9.0f;

struct GlCut {
    int rc = 0;
    float pair[2] = {kGlUntouchedFactor, kGlUntouchedCeiling};
};

class GlidingLevelTest : public WovenWithdrawTest {
protected:
    void SetUp() override { Prepare(0); }   // base 0: every threshold is a plain byte count

    long long MoveBy(long long deltaFrames) { return TestHarness_MoveNewestPendingNormBy(deltaFrames); }

    GlCut Withdraw(int guard, int maxBytes, int minBytes, bool hold, std::vector<uint8_t>& out) {
        GlCut c;
        c.rc = TestHarness_CallWithdrawReservoirCoreHold(guard, maxBytes, minBytes, out.data(),
                                                         static_cast<int>(out.size()), hold ? 1 : 0, &c.pair[0], &c.pair[1]);
        return c;
    }

    void AppendRange(const std::vector<uint8_t>& v, int from, int to) { Append(WdSlice(v, from, to)); }

    // Drain the REAL ring in `chunk`-byte reads through the worker's out-param, running the REAL assembly-time
    // promotion on each; append the raw bytes to `rawOut` and the assembled bytes to `wireOut`. `drainedSoFar`
    // is the expected drain cursor going in and is advanced.
    void DrainAssemble(int chunk, long long& drainedSoFar, std::vector<uint8_t>& wireOut) {
        std::vector<uint8_t> buf(static_cast<size_t>(chunk));
        for (;;) {
            long long drainedBefore = -1;
            const int n = TestHarness_ReadFromReservoir(buf.data(), chunk, &drainedBefore);
            if (n <= 0) break;
            EXPECT_EQ(drainedBefore, drainedSoFar) << "the REAL drain cursor advances by exactly the bytes handed out";
            TestHarness_ApplyGainAcrossPendingNorm(4, 0, 1.0f, 1.0f, 2, 8, 777ULL, buf.data(), n, drainedBefore);
            wireOut.insert(wireOut.end(), buf.begin(), buf.begin() + n);
            drainedSoFar += n;
        }
    }

    long long ThresholdAt(int i) {
        long long t = -2;
        float f = 0.0f;
        return TestHarness_GetPendingNormAt(i, &t, &f) ? t : -2;
    }
    float FactorAt(int i) {
        long long t = 0;
        float f = -1.0f;
        TestHarness_GetPendingNormAt(i, &t, &f);
        return f;
    }
    float CeilingAt(int i) {
        float c = -1.0f;
        TestHarness_GetPendingNormCeilingAt(i, &c);
        return c;
    }
};

}  // namespace

// ---------------------------------------------------------------------
// Proof 1: a moved entry promotes exactly at its new threshold; an unmoved entry is today's.
// ---------------------------------------------------------------------

// TA1 (what tested): Written cursor 0; append A (40 bytes, 5 frames), stage 0.5 at the written cursor (entry
//   threshold 40), move that entry to 104 (the cursor still 40, so the target is ahead), then append B (80
//   bytes, written 120). Drain the real ring in chunks of 8, 24, 40 and 56 bytes (104 falls on a chunk start for
//   8, mid-chunk for 24 [96,120), 40 [80,120) and 56 [56,112)) through the real assembly-time promotion. Hand
//   rule: every byte below 104 carries factor 1.0, every byte from 104 carries 0.5; the live factor reads 1.0
//   before the chunk holding 104 and 0.5 after; the FIFO is empty at the end. In particular bytes [40,104), where
//   the entry sat before the move, stay at 1.0.
// TA2 (user-observable): Into a quieter track the incoming track's level change lands on the last byte of the
//   crossfade, not at its start: the outgoing track is not stepped down early, whichever URB-sized chunk the edge
//   falls in.
// TA3 (semantics; native, ON-DEVICE gtest): the threshold move, "the
//   split loop promotes it only at its threshold, by the compare-before-subtract"; byte-exactness
//   (queue_charter TR6(a)). Fails if the move does not rewrite the threshold, or the split is taken at the old one.
TEST_F(GlidingLevelTest, AMovedEntryPromotesExactlyAtItsNewThresholdAcrossChunkSplits) {
    for (int chunk : {8, 24, 40, 56}) {
        Restart(0);
        const std::vector<uint8_t> A = MakeS32Stereo(5);
        std::vector<uint8_t> B = MakeS32Stereo(10);
        for (auto& b : B) b ^= 0x10;
        Append(A);
        TestHarness_StageNormAtWritten(0.5f);
        ASSERT_EQ(MoveBy(8), 8) << "chunk " << chunk;
        ASSERT_EQ(Fifo(), (FifoVec{{104, 0.5f}}));
        Append(B);

        std::vector<uint8_t> stream(A);
        stream.insert(stream.end(), B.begin(), B.end());
        std::vector<uint8_t> wire;
        long long drained = 0;
        DrainAssemble(chunk, drained, wire);
        ASSERT_EQ(wire.size(), stream.size()) << "chunk " << chunk;
        EXPECT_EQ(wire, ExpectS32Stream(stream, [](long long b) { return b < 104 ? 1.0f : 0.5f; }))
            << "1.0 before byte 104, 0.5 from it; chunk " << chunk;
        EXPECT_EQ(TestHarness_GetPendingNormCount(), 0);
        EXPECT_FLOAT_EQ(TestHarness_GetNormLive(), 0.5f);
    }
}

// TA1 (what tested): The short read. Append A (40), stage 0.5, move to 104, append 40 more (written 80); one read
//   of 128 bytes returns the 80 the ring holds (a short read) and promotes nothing: the entry stays queued at 104,
//   live 1.0, all 80 bytes at 1.0. Then append 40 more (written 120) and read again from drained 80: the chunk
//   [80,120) splits at 104 (24 bytes at 1.0, 16 at 0.5), the live factor ends at 0.5, the FIFO empty.
// TA2 (user-observable): However little the reservoir holds when the worker reads, the level change still lands on
//   the byte named by the crossfade's edge, neither early at the short read nor late at the next.
// TA3 (semantics; native, ON-DEVICE gtest): "across chunk splits and a short read";
//   Fails if a short read promotes or discards the entry, or the second chunk is split at the wrong offset.
TEST_F(GlidingLevelTest, AMovedEntryAcrossAShortReadStaysQueuedThenPromotesAtItsThreshold) {
    const std::vector<uint8_t> S = MakeS32Stereo(15);   // 120 bytes of source
    AppendRange(S, 0, 40);
    TestHarness_StageNormAtWritten(0.5f);
    ASSERT_EQ(MoveBy(8), 8);
    AppendRange(S, 40, 80);
    std::vector<uint8_t> wire;
    long long drained = 0;
    DrainAssemble(128, drained, wire);
    ASSERT_EQ(wire.size(), 80u) << "a short read: the ring held 80";
    EXPECT_EQ(wire, WdSlice(S, 0, 80)) << "every byte still at 1.0";
    EXPECT_EQ(Fifo(), (FifoVec{{104, 0.5f}})) << "still queued";
    EXPECT_FLOAT_EQ(TestHarness_GetNormLive(), 1.0f);

    AppendRange(S, 80, 120);
    DrainAssemble(128, drained, wire);
    ASSERT_EQ(wire.size(), 120u);
    EXPECT_EQ(wire, ExpectS32Stream(S, [](long long b) { return b < 104 ? 1.0f : 0.5f; }));
    EXPECT_EQ(TestHarness_GetPendingNormCount(), 0);
    EXPECT_FLOAT_EQ(TestHarness_GetNormLive(), 0.5f);
}

// TA1 (what tested): The control. The same A (40) / B (80) stream with the entry staged at 40 and NEVER moved,
//   drained in chunks of 8, 24, 40 and 56 bytes: factor 1.0 below byte 40 and 0.5 from it, byte for byte against the
//   hand rule, live 0.5 and the FIFO empty at the end.
// TA2 (user-observable): A gapless track change (no crossfade, no move) changes level at exactly the boundary byte,
//   exactly as it always has.
// TA3 (semantics; native, ON-DEVICE gtest): no moved or unplaced entry: every boundary is unchanged, bit for bit;
//   Fails if the move machinery changes the unmoved entry's behaviour.
TEST_F(GlidingLevelTest, AnUnmovedEntryBehavesAsToday) {
    for (int chunk : {8, 24, 40, 56}) {
        Restart(0);
        const std::vector<uint8_t> A = MakeS32Stereo(5);
        std::vector<uint8_t> B = MakeS32Stereo(10);
        for (auto& b : B) b ^= 0x10;
        Append(A);
        TestHarness_StageNormAtWritten(0.5f);
        Append(B);
        std::vector<uint8_t> stream(A);
        stream.insert(stream.end(), B.begin(), B.end());
        std::vector<uint8_t> wire;
        long long drained = 0;
        DrainAssemble(chunk, drained, wire);
        ASSERT_EQ(wire.size(), stream.size());
        EXPECT_EQ(wire, ExpectS32Stream(stream, [](long long b) { return b < 40 ? 1.0f : 0.5f; })) << "chunk " << chunk;
        EXPECT_EQ(TestHarness_GetPendingNormCount(), 0);
        EXPECT_FLOAT_EQ(TestHarness_GetNormLive(), 0.5f);
    }
}

// ---------------------------------------------------------------------
// Proof 2: the move's return.
// ---------------------------------------------------------------------

// TA1 (what tested): Move by frames: the newest entry is matched only when it is the sentinel or sits exactly at the
//   written cursor; the threshold becomes written + delta * 8 and the return is delta. On an EMPTY FIFO, MoveBy(8)
//   returns -1. With 40 bytes appended (written 40), (16, 0.9) pushed and 0.5 staged (entry 40 = written): MoveBy(-1)
//   returns -1, FIFO unchanged; MoveBy(0) returns 0 (placed at the cursor, 40, still at the cursor); MoveBy(8) then
//   returns 8 and the newest is (104, 0.5), the older (16, 0.9) untouched and its moved bit 0, the newest's 1; a second MoveBy(8) returns -1
//   (the newest sits at 104, neither the sentinel nor the cursor 40). A newest entry BEHIND the cursor (0.5 staged at
//   40, then 16 more bytes appended, written 56) returns -1 for MoveBy(8), FIFO unchanged. For deltas 1..6 on a fresh
//   entry the new threshold is exactly written + 8 * delta, a multiple of the 8-byte frame.
// TA2 (user-observable): When a crossfade cannot be placed the session is told so, and plays today's level law with
//   no half-moved level change at a wrong byte; a placed crossfade's level change is never mid-frame (no click).
// TA3 (semantics; native, ON-DEVICE gtest): the move "returns the threshold applied, or -1
//   when nothing matched. The float law follows that return, never the request"; at most one entry ahead of the
//   cursor, the newest. Fails if the return echoes anything but the applied delta, an entry behind the cursor or a
//   negative delta is moved, an older entry is matched, or the threshold is not whole frames.
TEST_F(GlidingLevelTest, TheMoveReturnsTheDeltaAppliedAndMinusOneWhenNothingMatchesTheEntryIsBehindOrTheDeltaIsNegative) {
    EXPECT_EQ(MoveBy(8), -1) << "an empty FIFO matches nothing";
    EXPECT_EQ(TestHarness_GetPendingNormCount(), 0);

    AppendRange(WdPattern(40, 1), 0, 40);
    TestHarness_PushPendingNorm(16, 0.9f);
    TestHarness_StageNormAtWritten(0.5f);
    const FifoVec before = {{16, 0.9f}, {40, 0.5f}};
    ASSERT_EQ(Fifo(), before);

    EXPECT_EQ(MoveBy(-1), -1) << "a negative delta";
    EXPECT_EQ(Fifo(), before);
    EXPECT_EQ(TestHarness_GetPendingNormMovedAt(1), 0) << "a refused move sets no moved bit";

    EXPECT_EQ(MoveBy(0), 0) << "placed at the cursor itself";
    EXPECT_EQ(Fifo(), before);
    EXPECT_EQ(MoveBy(8), 8);
    EXPECT_EQ(Fifo(), (FifoVec{{16, 0.9f}, {104, 0.5f}}));
    EXPECT_EQ(TestHarness_GetPendingNormMovedAt(0), 0);
    EXPECT_EQ(TestHarness_GetPendingNormMovedAt(1), 1);
    EXPECT_EQ(MoveBy(8), -1) << "the newest sits at 104, neither the sentinel nor the cursor 40";
    EXPECT_EQ(Fifo(), (FifoVec{{16, 0.9f}, {104, 0.5f}}));
    EXPECT_FLOAT_EQ(TestHarness_GetNormLive(), 1.0f) << "a move promotes nothing";

    // A newest entry behind the cursor.
    Restart(0);
    AppendRange(WdPattern(40, 1), 0, 40);
    TestHarness_StageNormAtWritten(0.5f);
    AppendRange(WdPattern(16, 2), 0, 16);
    ASSERT_EQ(TestHarness_GetCumulativeWrittenBytes(), 56);
    EXPECT_EQ(MoveBy(8), -1) << "bytes already written past it";
    EXPECT_EQ(Fifo(), (FifoVec{{40, 0.5f}}));

    // The moved threshold is always whole frames.
    for (long long d = 1; d <= 6; d++) {
        Restart(0);
        AppendRange(WdPattern(40, 1), 0, 40);
        TestHarness_StageNormAtWritten(0.5f);
        ASSERT_EQ(MoveBy(d), d);
        EXPECT_EQ(ThresholdAt(0), 40 + 8 * d);
        EXPECT_EQ(ThresholdAt(0) % 8, 0);
    }
}

// ---------------------------------------------------------------------
// Proof 3: the skip's native sequence end to end.
// ---------------------------------------------------------------------

namespace {

struct GlSkipCase {
    bool louder;     // the next track is louder (gB > gA): the edge is W; quieter: the edge is W + R
    int prefix;      // P, raw outgoing bytes between the cut and W (a whole number of frames)
    int chunk;       // the worker's read size
};

}  // namespace

// The helper behind the four sequence tests. A: 200 source bytes at pair gA; withdrawal guard 40 with the hold
// flag; UPDATE_PENDING gB into the unplaced entry; P raw prefix bytes appended; the move at W = 40 + P; the mix
// (40 bytes, R = 5 frames) and 24 post-edge bytes appended; the whole wire drained and compared with the hand rule.
#define GL_SKIP_SEQUENCE(louder_, prefix_)                                                                          \
    do {                                                                                                            \
        for (int chunk : {8, 24, 40, 56, 128}) {                                                                    \
            RunSkipSequence(GlSkipCase{(louder_), (prefix_), chunk});                                               \
            if (HasFatalFailure()) return;                                                                          \
        }                                                                                                           \
    } while (0)

namespace {

class GlidingSkipTest : public GlidingLevelTest {
protected:
    void RunSkipSequence(const GlSkipCase& c) {
        SCOPED_TRACE(testing::Message() << "louder " << c.louder << " prefix " << c.prefix << " chunk " << c.chunk);
        Restart(0);
        const float gA = c.louder ? 0.25f : 0.5f;
        const float gB = c.louder ? 0.5f : 0.25f;
        const int kCut = 40;
        const int kMix = 40;     // R = 5 frames
        const int kPost = 24;    // B bytes after the edge
        TestHarness_SetNormLive(gA);
        const std::vector<uint8_t> A = MakeS32Stereo(25);
        Append(A);

        std::vector<uint8_t> out(kWdCap, 0xEE);
        GlCut cut = Withdraw(kCut, 1000, 0, /*hold=*/true, out);
        ASSERT_EQ(cut.rc, 160);
        EXPECT_FLOAT_EQ(cut.pair[0], gA) << "the cut pair is the pair in force: A's";
        EXPECT_FLOAT_EQ(cut.pair[1], FLT_MAX);
        // No entry promoted at the cut: ONE unplaced entry at the sentinel carrying A's pair; the live pair is A's.
        ASSERT_EQ(TestHarness_GetPendingNormCount(), 1);
        EXPECT_EQ(ThresholdAt(0), kGlSentinel);
        EXPECT_FLOAT_EQ(FactorAt(0), gA);
        EXPECT_FLOAT_EQ(TestHarness_GetNormLive(), gA);

        // The seed's write: UPDATE_PENDING lands in the unplaced entry, never live.
        TestHarness_UpdatePendingNorm(gB);
        ASSERT_EQ(TestHarness_GetPendingNormCount(), 1);
        EXPECT_EQ(ThresholdAt(0), kGlSentinel);
        EXPECT_FLOAT_EQ(FactorAt(0), gB);
        EXPECT_FLOAT_EQ(TestHarness_GetNormLive(), gA) << "the live pair stays A's";

        // The raw prefix: A's own bytes (the first P of the copy), under A's pair.
        const int W = kCut + c.prefix;
        std::vector<uint8_t> prefix = WdSlice(out, 0, c.prefix);
        if (c.prefix > 0) Append(prefix);
        ASSERT_EQ(TestHarness_GetCumulativeWrittenBytes(), W);

        // The move at W, to W (louder) or W + R (quieter).
        const long long edge = c.louder ? W : W + kMix;
        ASSERT_EQ(MoveBy(c.louder ? 0 : kMix / 8), c.louder ? 0 : kMix / 8);
        EXPECT_EQ(ThresholdAt(0), edge);
        EXPECT_FLOAT_EQ(FactorAt(0), gB) << "the move carries no pair";

        std::vector<uint8_t> mix = MakeS32Stereo(kMix / 8);
        for (auto& b : mix) b ^= 0x21;
        std::vector<uint8_t> post = MakeS32Stereo(kPost / 8);
        for (auto& b : post) b ^= 0x10;
        Append(mix);
        Append(post);

        std::vector<uint8_t> stream = WdSlice(A, 0, kCut);
        stream.insert(stream.end(), prefix.begin(), prefix.end());
        stream.insert(stream.end(), mix.begin(), mix.end());
        stream.insert(stream.end(), post.begin(), post.end());

        std::vector<uint8_t> wire;
        long long drained = 0;
        DrainAssemble(c.chunk, drained, wire);
        ASSERT_EQ(wire.size(), stream.size());
        // A's level through the guard, the cut and the prefix; then U = max(gA, gB); then gB from the edge.
        const float U = std::max(gA, gB);
        EXPECT_EQ(wire, ExpectS32Stream(stream, [=](long long b) {
            return b < W ? gA : (b < edge ? U : gB);
        }));
        EXPECT_EQ(TestHarness_GetPendingNormCount(), 0);
        EXPECT_FLOAT_EQ(TestHarness_GetNormLive(), gB) << "gB from the edge";
    }
};

}  // namespace

// TA1 (what tested): The skip into a LOUDER track (gA 0.25, gB 0.5), prefix P = 0. A = 200 bytes under live 0.25;
//   the withdrawal at guard 40 with the hold flag returns 160, returns the cut pair (0.25, FLT_MAX) through the
//   out pointers, and stages ONE entry at the sentinel threshold (INT64_MAX) holding 0.25, the live factor still
//   0.25; UPDATE_PENDING 0.5 rewrites that entry and not live; the move at W = 40 (written 40) to 40 returns 40;
//   a 40-byte mix and 24 post bytes are appended and the wire drained in chunks of 8, 24, 40, 56 and 128 bytes.
//   Hand rule: factor 0.25 for bytes [0,40) (the guard), 0.5 from byte 40 (U = gB = the edge's level, so
//   the wire holds there); live 0.5 at the end.
// TA2 (user-observable): Skipping into a louder track: the outgoing track's last moments play at its own level,
//   and the next track's level arrives at the first byte of the crossfade, with no step at the press.
// TA3 (semantics; native, ON-DEVICE gtest): the hold-flag withdrawal (stages one unplaced
//   entry, no entry promotes at the cut, the live pair carries the guard, the cut and the prefix). Fails if
//   the cut entry promotes at the cut, the pair is mis-returned, or UPDATE_PENDING misses the unplaced entry.
TEST_F(GlidingSkipTest, TheSkipSequenceIntoALouderTrackWithNoPrefix) { GL_SKIP_SEQUENCE(true, 0); }

// TA1 (what tested): As above, louder, prefix P = 24 (three raw frames of A appended after the cut): W = 64. The
//   wire is 0.25 for bytes [0,64) (guard 40 plus the prefix 24), 0.5 from byte 64; the move at W = 64 returns 64.
// TA2 (user-observable): The raw tail of the outgoing track that precedes the crossfade still plays at its own level.
// TA3 (semantics; native, ON-DEVICE gtest): P > 0: "the live pair (A's) carries the guard,
//   the cut and the whole raw prefix". Fails if the unplaced entry promotes inside the prefix.
TEST_F(GlidingSkipTest, TheSkipSequenceIntoALouderTrackWithAPrefix) { GL_SKIP_SEQUENCE(true, 24); }

// TA1 (what tested): The skip into a QUIETER track (gA 0.5, gB 0.25), P = 0: the move at W = 40 goes to W + R =
//   80 (R = 5 frames = 40 bytes) and returns 80. Wire: 0.5 for bytes [0,80) (guard, then U = gA through the whole
//   40-byte mix), 0.25 from byte 80; live 0.25 at the end. The unplaced entry never promotes before byte 80.
// TA2 (user-observable): Skipping into a quieter track: the outgoing track keeps its own level through the crossfade
//   (the mix is shaped in the float stage), and the level change lands once, at the crossfade's edge.
// TA3 (semantics; native, ON-DEVICE gtest): the wire is at U through the crossfade and gB from
//   the edge; the move goes to W + R. Fails if the entry is placed at W or promotes at the cut.
TEST_F(GlidingSkipTest, TheSkipSequenceIntoAQuieterTrackWithNoPrefix) { GL_SKIP_SEQUENCE(false, 0); }

// TA1 (what tested): Quieter, P = 24: W = 64, the move goes to W + R = 104 and returns 104. Wire 0.5 for bytes
//   [0,104), 0.25 from byte 104.
// TA2 (user-observable): As the quieter row, with the raw prefix before the crossfade at the outgoing track's level.
// TA3 (semantics; native, ON-DEVICE gtest): P > 0, quieter. Fails if the entry is placed from
//   the cut (40) rather than from W, or the prefix is attributed to B's level.
TEST_F(GlidingSkipTest, TheSkipSequenceIntoAQuieterTrackWithAPrefix) { GL_SKIP_SEQUENCE(false, 24); }

// TA1 (what tested): The cut pair through the out array. (a) Live pair (0.25, 1.5), FIFO empty: the hold withdrawal
//   returns 160 and the out array reads (0.25, 1.5), and the unplaced entry carries that pair (sentinel, 0.25,
//   1.5). (b) FIFO holding (20, 0.125, ceiling 1.25) before the cut and (100, 0.5, 1.0) beyond it, live (1.0,
//   FLT_MAX): the out array reads (0.125, 1.25), the beyond entry is gone, the unplaced entry carries (0.125, 1.25),
//   the live pair is unchanged. Failures leave the out array exactly as the caller filled it (-7, -9): the seek flag
//   set (-1), a null out buffer (-1), a non-PCM wire (-1), minBytes 161 over the 160-byte span (0).
// TA2 (user-observable): The level the outgoing track was playing at when skip was pressed is the level the session
//   holds it at through the crossfade, however the normalization state stood at the press.
// TA3 (semantics; native, ON-DEVICE gtest): "the cut pair is returned through a caller-owned FloatArray(2):
//   length checked before any change, written only on success". Fails if the pair is the live pair when an entry is
//   in force, the ceiling is dropped, or a refused call writes the array.
TEST_F(GlidingSkipTest, TheCutPairReturnedEqualsThePairInForceAndTheOutArrayIsUntouchedOnFailure) {
    const std::vector<uint8_t> P = WdPattern(200, 3);
    std::vector<uint8_t> out(kWdCap, 0xEE);

    TestHarness_SetNormLivePair(0.25f, 1.5f);
    Append(P);
    GlCut a = Withdraw(40, 1000, 0, true, out);
    ASSERT_EQ(a.rc, 160);
    EXPECT_FLOAT_EQ(a.pair[0], 0.25f);
    EXPECT_FLOAT_EQ(a.pair[1], 1.5f);
    ASSERT_EQ(TestHarness_GetPendingNormCount(), 1);
    EXPECT_EQ(ThresholdAt(0), kGlSentinel);
    EXPECT_FLOAT_EQ(FactorAt(0), 0.25f);
    EXPECT_FLOAT_EQ(CeilingAt(0), 1.5f);

    Restart(0);
    Append(P);
    TestHarness_PushPendingNormPair(20, 0.125f, 1.25f);
    TestHarness_PushPendingNormPair(100, 0.5f, 1.0f);
    GlCut b = Withdraw(40, 1000, 0, true, out);
    ASSERT_EQ(b.rc, 160);
    EXPECT_FLOAT_EQ(b.pair[0], 0.125f);
    EXPECT_FLOAT_EQ(b.pair[1], 1.25f);
    ASSERT_EQ(TestHarness_GetPendingNormCount(), 2);
    EXPECT_EQ(ThresholdAt(0), 20);
    EXPECT_EQ(ThresholdAt(1), kGlSentinel);
    EXPECT_FLOAT_EQ(FactorAt(1), 0.125f);
    EXPECT_FLOAT_EQ(CeilingAt(1), 1.25f);
    EXPECT_FLOAT_EQ(TestHarness_GetNormLive(), 1.0f) << "nothing promoted";

    // Failures: the out array is exactly as the caller filled it.
    auto expectUntouched = [](const GlCut& c) {
        EXPECT_EQ(c.pair[0], kGlUntouchedFactor);
        EXPECT_EQ(c.pair[1], kGlUntouchedCeiling);
    };
    Restart(0);
    Append(P);
    TestHarness_SetSeekActive(1);
    GlCut seek = Withdraw(40, 1000, 0, true, out);
    TestHarness_SetSeekActive(0);
    EXPECT_EQ(seek.rc, -1);
    expectUntouched(seek);

    GlCut nullOut;
    nullOut.rc = TestHarness_CallWithdrawReservoirCoreHold(40, 1000, 0, nullptr, kWdCap, 1, &nullOut.pair[0], &nullOut.pair[1]);
    EXPECT_EQ(nullOut.rc, -1);
    expectUntouched(nullOut);

    TestHarness_SetGainApplicable(0);
    GlCut dsd = Withdraw(40, 1000, 0, true, out);
    TestHarness_SetGainApplicable(1);
    EXPECT_EQ(dsd.rc, -1);
    expectUntouched(dsd);

    GlCut floor = Withdraw(40, 1000, 161, true, out);
    EXPECT_EQ(floor.rc, 0);
    expectUntouched(floor);
    EXPECT_EQ(TestHarness_GetCumulativeWrittenBytes(), 200) << "the refusals changed nothing";
    EXPECT_EQ(TestHarness_GetPendingNormCount(), 0);
}

// ---------------------------------------------------------------------
// Proof 4: how each FIFO consumer treats an entry ahead of the written cursor.
// ---------------------------------------------------------------------

// TA1 (what tested): The split loop never promotes the sentinel. Live 0.25; the hold withdrawal (guard 40) stages the
//   unplaced entry; UPDATE_PENDING 0.5; 96 raw bytes are appended (written 136) and the ring drained to empty in
//   chunks of 24 bytes (and again in one read of 256). The entry is still queued with threshold INT64_MAX and
//   factor 0.5 after every chunk; live is still 0.25; every one of the 136 wire bytes is at 0.25.
// TA2 (user-observable): While a skip's crossfade is not yet placed, the outgoing track keeps playing at its own
//   level: the next track's level never leaks onto it.
// TA3 (semantics; native, ON-DEVICE gtest): "the split loop: promotes it only at its threshold, by the
//   compare-before-subtract; never the sentinel". Fails if the loop promotes an entry beyond the cursor (an
//   overflowing subtract, or a promote-when-ahead path).
TEST_F(GlidingSkipTest, TheSplitLoopNeverPromotesTheSentinel) {
    for (int chunk : {24, 256}) {
        Restart(0);
        TestHarness_SetNormLive(0.25f);
        const std::vector<uint8_t> A = MakeS32Stereo(25);
        Append(A);
        std::vector<uint8_t> out(kWdCap, 0xEE);
        ASSERT_EQ(Withdraw(40, 1000, 0, true, out).rc, 160);
        TestHarness_UpdatePendingNorm(0.5f);
        const std::vector<uint8_t> raw = MakeS32Stereo(12);
        Append(raw);
        std::vector<uint8_t> stream = WdSlice(A, 0, 40);
        stream.insert(stream.end(), raw.begin(), raw.end());
        std::vector<uint8_t> wire;
        long long drained = 0;
        DrainAssemble(chunk, drained, wire);
        ASSERT_EQ(wire.size(), 136u);
        EXPECT_EQ(wire, ExpectS32Stream(stream, [](long long) { return 0.25f; })) << "chunk " << chunk;
        ASSERT_EQ(TestHarness_GetPendingNormCount(), 1);
        EXPECT_EQ(ThresholdAt(0), kGlSentinel);
        EXPECT_FLOAT_EQ(FactorAt(0), 0.5f);
        EXPECT_FLOAT_EQ(TestHarness_GetNormLive(), 0.25f);
    }
}

// TA1 (what tested): A flush promotes the sentinel entry; a reset drops it. (a) After the hold withdrawal and
//   UPDATE_PENDING 0.5, the real JNI flush (TestHarness_CallNativeFlushReservoir) leaves the FIFO empty and live at
//   0.5 (B's pair). (b) After the same sequence, clearing the FIFO (the reset's effect on it) leaves it empty with
//   live still 0.25, and a move matched on the sentinel returns -1.
// TA2 (user-observable): A seek into the next track during a skip's crossfade plays the target at the next track's own
//   level from its first byte; a stop or restart leaves no stale level change waiting to fire on the next session.
// TA3 (semantics; native, ON-DEVICE gtest): "A flush: promotes it (B's pair; right for a seek into B)"
//   and "A reset: drops it"; marker-loss promotion belongs to the flush. Declared weakness: the production reset is
//   `g_pending_norm.clear()` inside the transport open/close bodies, which no hook reaches without a USB fd, so the
//   reset half pins only the FIFO clear and the unplaced entry's absence afterwards, not the open path itself.
TEST_F(GlidingSkipTest, AFlushPromotesTheSentinelEntryAndAResetDropsIt) {
    std::vector<uint8_t> out(kWdCap, 0xEE);
    TestHarness_SetNormLive(0.25f);
    Append(MakeS32Stereo(25));
    ASSERT_EQ(Withdraw(40, 1000, 0, true, out).rc, 160);
    TestHarness_UpdatePendingNorm(0.5f);
    EXPECT_EQ(TestHarness_CallNativeFlushReservoir(), 1);
    EXPECT_EQ(TestHarness_GetPendingNormCount(), 0);
    EXPECT_FLOAT_EQ(TestHarness_GetNormLive(), 0.5f) << "B's pair, promoted by the flush";

    Restart(0);
    TestHarness_SetNormLive(0.25f);
    Append(MakeS32Stereo(25));
    ASSERT_EQ(Withdraw(40, 1000, 0, true, out).rc, 160);
    TestHarness_UpdatePendingNorm(0.5f);
    TestHarness_ClearPendingNorm();
    EXPECT_EQ(TestHarness_GetPendingNormCount(), 0);
    EXPECT_FLOAT_EQ(TestHarness_GetNormLive(), 0.25f);
    EXPECT_EQ(MoveBy(0), -1) << "nothing left to move";
}

// TA1 (what tested): A stage behind an entry ahead of the cursor moves it first, then stages. (a) The unplaced entry:
//   hold withdrawal (written 40, entry at the sentinel holding 0.25), UPDATE_PENDING 0.5, then
//   TestHarness_StageNormAtWritten(0.125): the FIFO is [(40, 0.5), (40, 0.125)] -- two entries, nothing refused --
//   with moved bits (1, 0); after 16 more bytes are written a MoveBy(8) returns -1 with the FIFO unchanged. (b) A moved natural entry: 40
//   bytes appended, stage 0.5 at 40, move to 104, then a stage 0.125 while the cursor stands at 40: FIFO [(40, 0.5),
//   (40, 0.125)] with moved bits (1, 0), and after 16 more bytes a MoveBy(8) returns -1.
// TA2 (user-observable): A lying duration tag (a fade longer than half the track) never loses a level change: the
//   track plays at its own pair rather than leaving a normalization entry stranded.
// TA3 (semantics; native, ON-DEVICE gtest): "first moves it to that stage's threshold, then stages
//   as today. Nothing is refused, so the lockstep of one entry per commit holds ... and a later move matched on the
//   old threshold returns -1"; "it ends at ... a stage behind it". Fails if the stage is refused, the entry
//   stays ahead of the cursor, or the FIFO count is not one entry per commit.
TEST_F(GlidingSkipTest, AStageBehindAnEntryAheadOfTheCursorMovesItFirstThenStages) {
    std::vector<uint8_t> out(kWdCap, 0xEE);
    TestHarness_SetNormLive(0.25f);
    Append(MakeS32Stereo(25));
    ASSERT_EQ(Withdraw(40, 1000, 0, true, out).rc, 160);
    TestHarness_UpdatePendingNorm(0.5f);
    TestHarness_StageNormAtWritten(0.125f);
    EXPECT_EQ(Fifo(), (FifoVec{{40, 0.5f}, {40, 0.125f}}));
    EXPECT_EQ(TestHarness_GetPendingNormMovedAt(0), 1) << "the entry that was ahead was moved";
    EXPECT_EQ(TestHarness_GetPendingNormMovedAt(1), 0) << "the stage itself is unmoved";
    Append(WdPattern(16, 4));   // bytes written past both entries: the old sentinel's move is gone
    EXPECT_EQ(MoveBy(8), -1) << "a later move on the old sentinel finds nothing";
    EXPECT_EQ(Fifo(), (FifoVec{{40, 0.5f}, {40, 0.125f}}));
    EXPECT_FLOAT_EQ(TestHarness_GetNormLive(), 0.25f);

    Restart(0);
    Append(MakeS32Stereo(5));
    TestHarness_StageNormAtWritten(0.5f);
    ASSERT_EQ(MoveBy(8), 8);
    TestHarness_StageNormAtWritten(0.125f);
    EXPECT_EQ(Fifo(), (FifoVec{{40, 0.5f}, {40, 0.125f}}));
    EXPECT_EQ(TestHarness_GetPendingNormMovedAt(0), 1);
    EXPECT_EQ(TestHarness_GetPendingNormMovedAt(1), 0);
    Append(WdPattern(16, 4));
    EXPECT_EQ(MoveBy(8), -1) << "a later move matched on the old threshold finds nothing";
    EXPECT_EQ(Fifo(), (FifoVec{{40, 0.5f}, {40, 0.125f}}));
}

// ---------------------------------------------------------------------
// Proof 5: the clamp.
// ---------------------------------------------------------------------

namespace {

// 200 bytes P across the ring (base 0, cut guard 40) with the supplied entries built through the REAL stage and
// move paths, in written order: `stages` is a list of {append-up-to byte, factor, moveTo (0 = unmoved)}.
struct GlStage { int upTo; float factor; long long moveTo; };

class GlidingClampTest : public GlidingLevelTest {
protected:
    // Append P in segments, staging (and moving) each entry at the written cursor it reaches; the rest follows.
    void Build(const std::vector<uint8_t>& P, const std::vector<GlStage>& stages) {
        int at = 0;
        for (const GlStage& s : stages) {
            AppendRange(P, at, s.upTo);
            at = s.upTo;
            TestHarness_StageNormAtWritten(s.factor);
            if (s.moveTo != 0) ASSERT_EQ(MoveBy((s.moveTo - s.upTo) / 8), (s.moveTo - s.upTo) / 8);
        }
        AppendRange(P, at, static_cast<int>(P.size()));
    }
};

}  // namespace

// TA1 (what tested): P = 200 bytes (base 0); A's tail to byte 40, B's entry staged at 40 and moved to 120 (W + R),
//   the rest appended (written 200). Withdrawal guard 40 (cut 40), for hold = false and hold = true: it returns 80
//   (not 160) and the out bytes [0,80) equal P[40,120), the bytes past 80 keep their 0xEE sentinel; the written
//   cursor is 40 and the drain cursor 0; the ring then drains to exactly P[0,40); the popped moved entry is gone
//   and the FIFO is [(40, 1.0)] (hold false) or [(INT64_MAX, 1.0)] (hold true). A moved entry at or before the cut
//   is NOT popped: with the cut at guard 136 (the entry at 120 kept) the withdrawal returns 64 (all that lies beyond,
//   P[136,200)), unclamped.
// TA2 (user-observable): A skip pressed during a natural crossfade into a quieter track never replays the next
//   track's own bytes under the outgoing track's level: the crossfade's remainder is not heard at the wrong volume.
// TA3 (semantics; native, ON-DEVICE gtest): "The copy is clamped at a moved entry ... the copy ends at that
//   entry's threshold: the bytes past it were written for B's level under a held factor and must not replay under
//   the cut pair"; "the withdrawal's copy is clamped only at a popped moved entry". Fails if the clamp is
//   missing (the copy would be 160), the clamp applies to a kept entry, or the flag changes the clamp.
TEST_F(GlidingClampTest, AWithdrawalWhoseCopySpansAMovedEntryStopsAtItsThreshold) {
    const std::vector<uint8_t> P = WdPattern(200, 5);
    for (bool hold : {false, true}) {
        SCOPED_TRACE(hold ? "hold" : "no hold");
        Restart(0);
        Build(P, {{40, 0.5f, 120}});
        ASSERT_EQ(Fifo(), (FifoVec{{120, 0.5f}}));
        std::vector<uint8_t> out(kWdCap, 0xEE);
        GlCut c = Withdraw(40, 1000, 0, hold, out);
        ASSERT_EQ(c.rc, 80) << "stops at the moved entry's threshold, not at 160";
        EXPECT_EQ(WdSlice(out, 0, 80), WdSlice(P, 40, 120));
        for (int i = 80; i < kWdCap; i++) ASSERT_EQ(out[static_cast<size_t>(i)], 0xEE) << "no write past the clamp at " << i;
        EXPECT_EQ(TestHarness_GetCumulativeWrittenBytes(), 40);
        EXPECT_EQ(TestHarness_GetCumulativeDrainedBytes(), 0);
        EXPECT_EQ(Fifo(), hold ? (FifoVec{{kGlSentinel, 1.0f}}) : (FifoVec{{40, 1.0f}}))
            << "the popped moved entry is gone; the cut's own entry stands";
        EXPECT_EQ(DrainAll(), WdSlice(P, 0, 40));
    }

    // A moved entry at or before the cut is not popped: no clamp.
    Restart(0);
    Build(P, {{40, 0.5f, 120}});
    std::vector<uint8_t> out(kWdCap, 0xEE);
    GlCut kept = Withdraw(136, 1000, 0, false, out);
    ASSERT_EQ(kept.rc, 64);
    EXPECT_EQ(WdSlice(out, 0, 64), WdSlice(P, 136, 200));
    EXPECT_EQ(Fifo(), (FifoVec{{120, 0.5f}, {136, 0.5f}})) << "the kept entry, then the cut's entry carrying its factor";
}

// TA1 (what tested): The floor. Same ring (moved entry at 120, written 200, cut 40): a withdrawal with minBytes 81
//   (the clamped copy is 80) returns 0 and leaves everything untouched -- written 200, drained 0, the FIFO still
//   [(120, 0.5)] (the moved entry intact), the out buffer all 0xEE, the cut-pair out array as filled (-7, -9), and the
//   ring draining to exactly P[0,200). With minBytes 80 the same ring withdraws 80. Both flag settings.
// TA2 (user-observable): A skip whose clamped fade would be shorter than the floor is the plain skip of today
//   (the flush fallback runs): nothing half-withdrawn, the next track's level promoted at once.
// TA3 (semantics; native, ON-DEVICE gtest): "The clamp is evaluated before any change ... If the clamped
//   length falls below the floor, it returns nothing with the ring untouched, as the header promises". Fails if the
//   floor is checked against the unclamped length, or the ring/FIFO is touched before the refusal.
TEST_F(GlidingClampTest, AClampBelowTheFloorReturnsNothingWithRingFillAndFifoUntouched) {
    const std::vector<uint8_t> P = WdPattern(200, 6);
    for (bool hold : {false, true}) {
        SCOPED_TRACE(hold ? "hold" : "no hold");
        Restart(0);
        Build(P, {{40, 0.5f, 120}});
        std::vector<uint8_t> out(kWdCap, 0xEE);
        GlCut c = Withdraw(40, 1000, 81, hold, out);
        EXPECT_EQ(c.rc, 0);
        EXPECT_EQ(c.pair[0], kGlUntouchedFactor);
        EXPECT_EQ(c.pair[1], kGlUntouchedCeiling);
        for (int i = 0; i < kWdCap; i++) ASSERT_EQ(out[static_cast<size_t>(i)], 0xEE) << "nothing copied at " << i;
        EXPECT_EQ(TestHarness_GetCumulativeWrittenBytes(), 200);
        EXPECT_EQ(TestHarness_GetCumulativeDrainedBytes(), 0);
        EXPECT_EQ(Fifo(), (FifoVec{{120, 0.5f}})) << "the moved entry intact";
        EXPECT_EQ(DrainAll(), P) << "the whole ring, not a truncated one";

        Restart(0);
        Build(P, {{40, 0.5f, 120}});
        EXPECT_EQ(Withdraw(40, 1000, 80, hold, out).rc, 80) << "exactly the floor withdraws";
    }
}

// TA1 (what tested): An UNMOVED entry the copy spans (a gapless successor): A's tail to byte 120, an entry staged at
//   120 and never moved, the rest appended. The withdrawal at guard 40 returns 160 (no clamp), out P[40,200), written
//   cursor 40, drain cursor 0; with hold false the FIFO is [(40, 1.0)] (the entry beyond the cut dropped and the
//   cut's own staged), with hold true [(INT64_MAX, 1.0)]; the ring drains to P[0,40). Hand figures taken from the
//   earlier withdrawal tests (160 beyond a guard of 40 in a 200-byte ring).
// TA2 (user-observable): A skip over a gapless album boundary behaves exactly as it does today.
// TA3 (semantics; native, ON-DEVICE gtest): "An unmoved popped entry, such as a gapless successor's,
//   is today's, bit for bit". Fails if the clamp keys on any popped entry rather than on the moved bit.
TEST_F(GlidingClampTest, AWithdrawalSpanningAnUnmovedGaplessEntryIsTodaysBitForBit) {
    const std::vector<uint8_t> P = WdPattern(200, 7);
    for (bool hold : {false, true}) {
        SCOPED_TRACE(hold ? "hold" : "no hold");
        Restart(0);
        Build(P, {{120, 0.5f, 0}});
        ASSERT_EQ(Fifo(), (FifoVec{{120, 0.5f}}));
        std::vector<uint8_t> out(kWdCap, 0xEE);
        GlCut c = Withdraw(40, 1000, 0, hold, out);
        ASSERT_EQ(c.rc, 160);
        EXPECT_EQ(WdSlice(out, 0, 160), WdSlice(P, 40, 200));
        EXPECT_EQ(TestHarness_GetCumulativeWrittenBytes(), 40);
        EXPECT_EQ(TestHarness_GetCumulativeDrainedBytes(), 0);
        EXPECT_EQ(Fifo(), hold ? (FifoVec{{kGlSentinel, 1.0f}}) : (FifoVec{{40, 1.0f}}));
        EXPECT_EQ(DrainAll(), WdSlice(P, 0, 40));
    }
}

// TA1 (what tested): Two moved entries in the copy. A's tail to 40, entry 0.5 staged and moved to 120; B's bytes to
//   128, entry 0.25 staged at 128 and moved to 176; the rest appended (written 200); FIFO [(120, 0.5), (176, 0.25)].
//   Withdrawal guard 40: returns 80 (the EARLIER, 120), out P[40,120). Then, an unmoved entry first and a moved one
//   later: entry 0.5 staged at 120 unmoved, bytes to 128, entry 0.25 staged at 128 and moved to 176: the
//   withdrawal returns 136 (stops at the moved 176, spanning the unmoved 120), out P[40,176).
// TA2 (user-observable): With back-to-back crossfades pending, a skip never replays bytes written for a later level
//   under the earlier track's pair.
// TA3 (semantics; native, ON-DEVICE gtest): "In a chain with two moved entries, the earliest governs"; the
//   moved bit, not mere presence, keys the clamp. Fails if the clamp takes the newest moved entry, or the first
//   popped entry whether moved or not.
TEST_F(GlidingClampTest, WithTwoMovedEntriesTheCopyStopsAtTheEarlierAndAnUnmovedOneDoesNotStopIt) {
    const std::vector<uint8_t> P = WdPattern(200, 8);
    std::vector<uint8_t> out(kWdCap, 0xEE);

    Build(P, {{40, 0.5f, 120}, {128, 0.25f, 176}});
    ASSERT_EQ(Fifo(), (FifoVec{{120, 0.5f}, {176, 0.25f}}));
    ASSERT_EQ(Withdraw(40, 1000, 0, false, out).rc, 80);
    EXPECT_EQ(WdSlice(out, 0, 80), WdSlice(P, 40, 120));

    Restart(0);
    std::fill(out.begin(), out.end(), 0xEE);
    Build(P, {{120, 0.5f, 0}, {128, 0.25f, 176}});
    ASSERT_EQ(Fifo(), (FifoVec{{120, 0.5f}, {176, 0.25f}}));
    ASSERT_EQ(Withdraw(40, 1000, 0, false, out).rc, 136);
    EXPECT_EQ(WdSlice(out, 0, 136), WdSlice(P, 40, 176));
}

// ---------------------------------------------------------------------
// Proof 6: the flag off.
// ---------------------------------------------------------------------

// TA1 (what tested): With the hold flag off and no moved entry, the withdrawal is today's, against the figures of the
//   earlier withdrawal cases: (a) FIFO (10,0.9) (40,0.8) (100,0.7) (150,0.6), live 1.0, guard 40: returns 160,
//   FIFO [(10,0.9),(40,0.8),(40,0.8)], live 1.0, an entry staged AT the cut (not the sentinel); (b) FIFO empty, live
//   0.75: [(40, 0.75)]; (c) the end-to-end stream: live 0.75, A = 25 frames, guard 40, UPDATE_PENDING 0.5, B (7
//   frames) appended: bytes [0,40) at 0.75 and [40,96) at 0.5 in 24-byte chunks (the cut entry PROMOTES at the cut).
// TA2 (user-observable): Every skip that is not a held skip fade (a hard-cut skip, a non-DVC sink) plays exactly as it
//   always has.
// TA3 (semantics; native, ON-DEVICE gtest): "The flag off gives today's withdrawal, bit for bit".
//   Fails if the flag-off path stages the sentinel, skips the cut entry, or changes the FIFO or the copy.
TEST_F(GlidingSkipTest, TheFlagOffGivesTodaysWithdrawalBitForBit) {
    std::vector<uint8_t> out(kWdCap, 0xEE);
    const std::vector<uint8_t> P = WdPattern(200, 2);
    Append(P);
    TestHarness_PushPendingNorm(10, 0.9f);
    TestHarness_PushPendingNorm(40, 0.8f);
    TestHarness_PushPendingNorm(100, 0.7f);
    TestHarness_PushPendingNorm(150, 0.6f);
    ASSERT_EQ(Withdraw(40, 1000, 0, false, out).rc, 160);
    EXPECT_EQ(WdSlice(out, 0, 160), WdSlice(P, 40, 200));
    EXPECT_EQ(Fifo(), (FifoVec{{10, 0.9f}, {40, 0.8f}, {40, 0.8f}}));
    EXPECT_FLOAT_EQ(TestHarness_GetNormLive(), 1.0f);

    Restart(0);
    TestHarness_SetNormLive(0.75f);
    Append(P);
    ASSERT_EQ(Withdraw(40, 1000, 0, false, out).rc, 160);
    EXPECT_EQ(Fifo(), (FifoVec{{40, 0.75f}}));
    EXPECT_FLOAT_EQ(TestHarness_GetNormLive(), 0.75f);

    Restart(0);
    TestHarness_SetNormLive(0.75f);
    const std::vector<uint8_t> A = MakeS32Stereo(25);
    std::vector<uint8_t> B = MakeS32Stereo(7);
    for (auto& b : B) b ^= 0x10;
    Append(A);
    ASSERT_EQ(Withdraw(40, 1000, 0, false, out).rc, 160);
    TestHarness_UpdatePendingNorm(0.5f);
    Append(B);
    std::vector<uint8_t> stream = WdSlice(A, 0, 40);
    stream.insert(stream.end(), B.begin(), B.end());
    std::vector<uint8_t> wire;
    long long drained = 0;
    DrainAssemble(24, drained, wire);
    ASSERT_EQ(wire.size(), stream.size());
    EXPECT_EQ(wire, ExpectS32Stream(stream, [](long long b) { return b < 40 ? 0.75f : 0.5f; }));
}

// ---------------------------------------------------------------------
// The cut boundary, the double withdrawal, and the OrFlush pointer forwarding.
// ---------------------------------------------------------------------

// TA1 (what tested): A moved entry exactly AT the cut. Ring of 200 bytes (base 0), a moved entry seeded at 40 with
//   PushPendingNormMoved(40, 0.5, 1.25, moved = 1), guard 40 (cut_abs 40), both hold settings: the entry is neither
//   popped nor clamped (a popped entry is one strictly beyond the cut), so the withdrawal returns 160 with out
//   P[40,200); the cut pair is that entry's pair (0.5, 1.25); the FIFO keeps it and adds the cut's entry: [(40, 0.5),
//   (40, 0.5)] (hold false) or [(40, 0.5), (INT64_MAX, 0.5)] (hold true).
// TA2 (user-observable): A skip pressed exactly where the next track's level change falls plays the outgoing guard at
//   the level that change names and the whole fade, not a truncated one.
// TA3 (semantics; native, ON-DEVICE gtest): the clamp keys on an entry that "would be popped", and the pop is
//   `threshold > cut_abs` (as today). Fails if the clamp or the pop uses `>=` (the copy would be 0 and refused).
TEST_F(GlidingClampTest, AMovedEntryExactlyAtTheCutIsNeitherClampedNorPoppedAndItsPairIsTheCutPair) {
    const std::vector<uint8_t> P = WdPattern(200, 9);
    for (bool hold : {false, true}) {
        SCOPED_TRACE(hold ? "hold" : "no hold");
        Restart(0);
        Append(P);
        TestHarness_PushPendingNormMoved(40, 0.5f, 1.25f, 1);
        std::vector<uint8_t> out(kWdCap, 0xEE);
        GlCut c = Withdraw(40, 1000, 0, hold, out);
        ASSERT_EQ(c.rc, 160);
        EXPECT_EQ(WdSlice(out, 0, 160), WdSlice(P, 40, 200));
        EXPECT_FLOAT_EQ(c.pair[0], 0.5f);
        EXPECT_FLOAT_EQ(c.pair[1], 1.25f);
        EXPECT_EQ(Fifo(), hold ? (FifoVec{{40, 0.5f}, {kGlSentinel, 0.5f}}) : (FifoVec{{40, 0.5f}, {40, 0.5f}}));
    }
}

// TA1 (what tested): A second withdrawal over a pending sentinel. Live 0.25, 200 bytes, hold withdrawal at guard 40
//   (sentinel entry), UPDATE_PENDING 0.5, 64 raw bytes appended (written 104), then a second hold withdrawal at
//   guard 72 (cut_abs 72): it returns 32, pops the old sentinel (B's 0.5 is dropped), pushes ONE fresh sentinel, and
//   the cut pair is the live pair (0.25, FLT_MAX), so the FIFO is [(INT64_MAX, 0.25)] with count 1 and live 0.25.
//   Variant: with (20, 0.125) kept before the cut, the second pair is (0.125, FLT_MAX) and the FIFO
//   [(20, 0.125), (INT64_MAX, 0.125)] -- never more than one entry ahead of the cursor.
// TA2 (user-observable): Pressing skip twice in quick succession holds the outgoing track at its own level for the new
//   cut and never carries the abandoned next track's level into it.
// TA3 (semantics; native, ON-DEVICE gtest): at most one entry ahead of the written cursor, the newest; and
//   (the cut pair is the pair in force at the cut: the newest KEPT entry, else the live pair). Fails if the old sentinel
//   survives, two sentinels stand, or the pair is taken from the popped entry.
TEST_F(GlidingSkipTest, ASecondWithdrawalOverAPendingSentinelPopsItAndPushesOneFreshSentinel) {
    std::vector<uint8_t> out(kWdCap, 0xEE);
    for (bool kept : {false, true}) {
        SCOPED_TRACE(kept ? "kept entry" : "live pair");
        Restart(0);
        TestHarness_SetNormLive(0.25f);
        Append(MakeS32Stereo(25));
        if (kept) TestHarness_PushPendingNormPair(20, 0.125f, FLT_MAX);
        ASSERT_EQ(Withdraw(40, 1000, 0, true, out).rc, 160);
        TestHarness_UpdatePendingNorm(0.5f);
        Append(WdPattern(64, 3));
        ASSERT_EQ(TestHarness_GetCumulativeWrittenBytes(), 104);
        GlCut second = Withdraw(72, 1000, 0, true, out);
        ASSERT_EQ(second.rc, 32);
        const float expected = kept ? 0.125f : 0.25f;
        EXPECT_FLOAT_EQ(second.pair[0], expected);
        EXPECT_FLOAT_EQ(second.pair[1], FLT_MAX);
        EXPECT_EQ(Fifo(), kept ? (FifoVec{{20, 0.125f}, {kGlSentinel, 0.125f}}) : (FifoVec{{kGlSentinel, 0.25f}}));
        EXPECT_FLOAT_EQ(TestHarness_GetNormLive(), 0.25f);
    }
}

// TA1 (what tested): The pointer forwarding of WithdrawOrFlush, through the extended hold-and-pair harness over the real
//   function. Live pair (0.25, 1.5), 200 bytes, hold on: it returns 160 and the out pair reads (0.25, 1.5), with the
//   unplaced entry staged. Refusals: minBytes 161 over the 160-byte span (0; the flush then ran), and the seek flag
//   set (-1), each leave the out pair exactly as filled (-7, -9).
// TA2 (user-observable): A skip that cannot fade falls to today's flush with no cut level handed to the session.
// TA3 (semantics; native, ON-DEVICE gtest): "written only on success"; the forwarding is
//   exercised, not assumed. Fails if the pair pointers are not forwarded, or are written on a refusal.
TEST_F(GlidingSkipTest, WithdrawOrFlushForwardsThePairOnSuccessAndLeavesItUntouchedOnRefusal) {
    std::vector<uint8_t> out(kWdCap, 0xEE);
    const std::vector<uint8_t> P = WdPattern(200, 3);
    GlCut ok;
    TestHarness_SetNormLivePair(0.25f, 1.5f);
    Append(P);
    ok.rc = TestHarness_CallWithdrawOrFlushHold(40, 1000, 0, out.data(), kWdCap, 1, ok.pair);
    ASSERT_EQ(ok.rc, 160);
    EXPECT_FLOAT_EQ(ok.pair[0], 0.25f);
    EXPECT_FLOAT_EQ(ok.pair[1], 1.5f);
    ASSERT_EQ(TestHarness_GetPendingNormCount(), 1);
    EXPECT_EQ(ThresholdAt(0), kGlSentinel);

    Restart(0);
    Append(P);
    GlCut floorRefusal;
    floorRefusal.rc = TestHarness_CallWithdrawOrFlushHold(40, 1000, 161, out.data(), kWdCap, 1, floorRefusal.pair);
    EXPECT_EQ(floorRefusal.rc, 0);
    EXPECT_EQ(floorRefusal.pair[0], kGlUntouchedFactor);
    EXPECT_EQ(floorRefusal.pair[1], kGlUntouchedCeiling);

    Restart(0);
    Append(P);
    TestHarness_SetSeekActive(1);
    GlCut seek;
    seek.rc = TestHarness_CallWithdrawOrFlushHold(40, 1000, 0, out.data(), kWdCap, 1, seek.pair);
    TestHarness_SetSeekActive(0);
    EXPECT_EQ(seek.rc, -1);
    EXPECT_EQ(seek.pair[0], kGlUntouchedFactor);
    EXPECT_EQ(seek.pair[1], kGlUntouchedCeiling);
}

// =====================================================================
// The join. The ONE fixture file shared with the JVM
// (app/src/main/cpp/test/fixtures/gliding_level/gliding_level_join.fixture), PRODUCED by
// GlidingLevelJoinFixtureTest from the real PassageMix output. Push it with the binary:
//   adb -s <the LG G8's serial> push app/src/main/cpp/test/fixtures/gliding_level/gliding_level_join.fixture /data/local/tmp/
// (or set VOX_GL_JOIN_FIXTURE to its path). A missing or empty fixture FAILS the test; it never skips.
// ON-DEVICE ONLY (declared reach), the LG G8 only.
// =====================================================================

#include <fstream>
#include <sstream>

namespace {

struct GlJoinCase {
    std::string name;
    float gA = 0, gB = 0;
    int R = 0, W = 0, edge = 0, post = 0;
    long long move = -2;                    // R, or -2 for "none" (no move is made into a louder track)
    int32_t a[2] = {0, 0}, b[2] = {0, 0};
    std::vector<int32_t> mix;               // 2 * R samples, interleaved
};

std::vector<GlJoinCase> LoadGlJoinFixture(std::string* error) {
    const char* env = std::getenv("VOX_GL_JOIN_FIXTURE");
    const std::string path = env ? env : "/data/local/tmp/gliding_level_join.fixture";
    std::ifstream in(path);
    std::vector<GlJoinCase> cases;
    if (!in.good()) { *error = "fixture not found: " + path; return cases; }
    std::string line;
    GlJoinCase cur;
    while (std::getline(in, line)) {
        // Git may convert the file to CRLF on checkout (.gitattributes `* text=auto`): the trailing CR is stripped
        // before the empty and comment tests, so a CRLF copy parses exactly as the LF one (and "none\r" is "none").
        if (!line.empty() && line.back() == '\r') line.pop_back();
        if (line.empty() || line[0] == '#') continue;
        std::istringstream ls(line);
        std::string key;
        ls >> key;
        if (key == "case") { cur = GlJoinCase(); ls >> cur.name; }
        else if (key == "gA") ls >> cur.gA;
        else if (key == "gB") ls >> cur.gB;
        else if (key == "R") ls >> cur.R;
        else if (key == "W") ls >> cur.W;
        else if (key == "edge") ls >> cur.edge;
        else if (key == "post") ls >> cur.post;
        else if (key == "move") { std::string v; ls >> v; cur.move = (v == "none") ? -2 : std::stoll(v); }
        else if (key == "a") ls >> cur.a[0] >> cur.a[1];
        else if (key == "b") ls >> cur.b[0] >> cur.b[1];
        else if (key == "m") { int32_t l, r; ls >> l >> r; cur.mix.push_back(l); cur.mix.push_back(r); }
        else if (key == "end") cases.push_back(cur);
    }
    if (cases.empty()) *error = "fixture holds no case: " + path;
    return cases;
}

std::vector<uint8_t> GlFrames(const int32_t pair[2], int frames) {
    std::vector<uint8_t> out(static_cast<size_t>(frames) * 8);
    auto* s = reinterpret_cast<int32_t*>(out.data());
    for (int f = 0; f < frames; f++) { s[2 * f] = pair[0]; s[2 * f + 1] = pair[1]; }
    return out;
}

}  // namespace

// TA1 (what tested): Every case of the shared fixture (0.5 -> 0.25, 1.0 -> 0.25, 0.25 -> 0.5, 0.25 -> 1.0; R = 6, W = 8, 4 post frames) is replayed through
//   the REAL reservoir, FIFO, stage, threshold move and assembly-time promotion: live pair set to gA; A (W frames, the fixture's constant frame) appended, so
//   the written cursor is W * 8 bytes = the fixture's W (the mix's first frame index against W); the natural bracket's stage of gB at the written cursor;
//   for the quieter cases the move by Delta = R (the fixture's `move`), which must return R and leave the entry at the fixture's edge * 8 bytes; none for the
//   louder cases (the entry stays at W * 8 = the fixture's edge * 8); then the fixture's R mixed frames and the B frames are appended and the wire drained in
//   chunks of 8, 24, 40, 56 and 128 bytes. Hand rule, exact for powers of two: factor gA for bytes below W * 8, U = max(gA, gB) for bytes from W * 8 to
//   edge * 8, gB from edge * 8; each wire sample is trunc(sample * factor) in double. The FIFO ends empty and live is gB.
// TA2 (user-observable): The level changes the JVM mix was built around (the wire held at the louder level through the crossfade, then one step at its edge)
//   are the changes the transport applies to the same bytes: the heard crossfade is the designed one, not two separately tuned halves.
// TA3 (semantics; native, ON-DEVICE gtest): the join (pairs, R, mix index against W, edge threshold; one copy), the move
//   with Delta = R, U through the crossfade, gB from the edge. Fails if the fixture's edge, W or move disagree with the wire, if the move does not return R,
//   or if any wire byte is not the hand rule's.
TEST_F(GlidingLevelTest, TheSharedJoinFixtureReplaysToTheHandRuleOnTheWire) {
    std::string error;
    const std::vector<GlJoinCase> cases = LoadGlJoinFixture(&error);
    ASSERT_FALSE(cases.empty()) << error;
    ASSERT_EQ(cases.size(), 4u);
    for (const GlJoinCase& c : cases) {
        for (int chunk : {8, 24, 40, 56, 128}) {
            SCOPED_TRACE(testing::Message() << c.name << " chunk " << chunk);
            ASSERT_EQ(static_cast<int>(c.mix.size()), 2 * c.R);
            Restart(0);
            TestHarness_SetNormLive(c.gA);
            const std::vector<uint8_t> A = GlFrames(c.a, c.W);
            Append(A);
            ASSERT_EQ(TestHarness_GetCumulativeWrittenBytes(), static_cast<long long>(c.W) * 8)
                << "the mix's first frame is frame W of the stream";
            TestHarness_StageNormAtWritten(c.gB);
            if (c.move != -2) {
                ASSERT_EQ(MoveBy(c.move), c.move) << "the move by Delta = R returns R";
                ASSERT_EQ(c.move, c.R);
            } else {
                ASSERT_LE(c.gA, c.gB) << "a fade with no move is into a louder track";
            }
            ASSERT_EQ(ThresholdAt(0), static_cast<long long>(c.edge) * 8) << "the edge threshold, in bytes";
            ASSERT_FLOAT_EQ(FactorAt(0), c.gB);

            std::vector<uint8_t> mix(static_cast<size_t>(c.R) * 8);
            std::memcpy(mix.data(), c.mix.data(), mix.size());
            const std::vector<uint8_t> B = GlFrames(c.b, c.post);
            Append(mix);
            Append(B);

            std::vector<uint8_t> stream = A;
            stream.insert(stream.end(), mix.begin(), mix.end());
            stream.insert(stream.end(), B.begin(), B.end());
            std::vector<uint8_t> wire;
            long long drained = 0;
            DrainAssemble(chunk, drained, wire);
            ASSERT_EQ(wire.size(), stream.size());
            const float U = std::max(c.gA, c.gB);
            const long long wBytes = static_cast<long long>(c.W) * 8;
            const long long edgeBytes = static_cast<long long>(c.edge) * 8;
            EXPECT_EQ(wire, ExpectS32Stream(stream, [=](long long b) {
                return b < wBytes ? c.gA : (b < edgeBytes ? U : c.gB);
            }));
            EXPECT_EQ(TestHarness_GetPendingNormCount(), 0);
            EXPECT_FLOAT_EQ(TestHarness_GetNormLive(), c.gB);
        }
    }
}
