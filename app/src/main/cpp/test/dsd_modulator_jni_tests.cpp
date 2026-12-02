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

// Host execution of the REAL dsd_modulator_jni.cpp through a stub JNIEnv.
//
// This target is the JNI translation unit's execution witness. It kills plausible bridge mutants:
// (a 31-bit shift in the packed result, the output array released with JNI_ABORT, the counters-length
// check removed, a leaked pcm pin on the output-pin failure path, frames < 0 admitted, a 32-bit frames x channels
// product, a stale handle answering 0). Each test below drives the exported entry points exactly
// as the Kotlin bridge (audio.dsd.DsdModulatorBridge) calls them and compares against a direct DsdModulator.
//
// Every TEST carries a TA1 / TA2 / TA3 block per Doctrine/test_attestation_charter.md:
//   TA1  the mechanical assertion,
//   TA2  the user-observable behaviour it protects,
//   TA3  the governing invariant.
#include <gtest/gtest.h>

#include <jni.h>

#include <atomic>
#include <chrono>
#include <cmath>
#include <cstdint>
#include <cstdio>
#include <thread>
#include <vector>

#include "dsd_modulator.h"

// The android/log.h stub counts error-priority lines here.
int g_logErrors = 0;

extern "C" {
jlong Java_com_voxmachinaaudio_player_audio_dsd_DsdModulatorBridge_nativeCreate(JNIEnv*, jobject, jint, jint, jint);
void Java_com_voxmachinaaudio_player_audio_dsd_DsdModulatorBridge_nativeDestroy(JNIEnv*, jobject, jlong);
jlong Java_com_voxmachinaaudio_player_audio_dsd_DsdModulatorBridge_nativeProcess(JNIEnv*, jobject, jlong, jfloatArray, jint, jbyteArray, jint,
                                                                                     jlongArray);
jlong Java_com_voxmachinaaudio_player_audio_dsd_DsdModulatorBridge_nativeFinish(JNIEnv*, jobject, jlong, jbyteArray, jint, jlongArray);
jint Java_com_voxmachinaaudio_player_audio_dsd_DsdModulatorBridge_nativeReset(JNIEnv*, jobject, jlong);
jint Java_com_voxmachinaaudio_player_audio_dsd_DsdModulatorBridge_nativeSupports(JNIEnv*, jclass, jint, jint, jint);
jdoubleArray Java_com_voxmachinaaudio_player_audio_dsd_DsdModulatorBridge_nativeDescribe(JNIEnv*, jclass, jint, jint);
}

#define JNI(x) Java_com_voxmachinaaudio_player_audio_dsd_DsdModulatorBridge_##x

using namespace voxmachina;

namespace {

constexpr jint kDsd64 = 2822400;
constexpr jint kDsd512 = 22579200;

jfloatArray FloatArray(size_t n, float v = 0.0f) {
    auto* a = new _jfloatArray();
    a->v.assign(n, v);
    return a;
}
jbyteArray ByteArray(size_t n) {
    auto* a = new _jbyteArray();
    a->v.assign(n, static_cast<jbyte>(0x5A));   // a sentinel: bytes beyond the written region must keep it
    return a;
}
jlongArray LongArray(size_t n) {
    auto* a = new _jlongArray();
    a->v.assign(n, -77);                         // a sentinel: counters must not be written on an error
    return a;
}

/** A 0.5-amplitude stereo sine, `frames` frames interleaved. */
jfloatArray StereoSine(int frames) {
    auto* a = FloatArray(static_cast<size_t>(frames) * 2);
    for (int i = 0; i < frames * 2; ++i) a->v[static_cast<size_t>(i)] = 0.5f * static_cast<float>(std::sin(0.02 * i));
    return a;
}

}  // namespace

// TA1: nativeCreate returns the NEGATED typed status for every refused combination -- 3 channels -> -1, target
//      12345 -> -2, source 44123 -> -3, 705.6 kHz into DSD64 (below the minimum oversampling ratio) -> -4, a negative
//      source -> -3, a negative target -> -2, INT_MAX source -> -3 -- and a positive handle for a supported pair;
//      nativeSupports returns the same statuses non-negated.
// TA2: a track the modulator cannot take is refused with the reason that names it (the Signal Path and the typed
//      error read these codes), never with a handle that later misbehaves.
// TA3: dsd_modulator_jni.cpp return conventions; DsdModulatorStatus is pinned and mirrored by
//      DsdModulatorBridge.Status (typed refusal, never silent). Mutation: a stale or
//      wrong-sign status (create returns +status or 0) -> a row flips.
TEST(DsdModulatorJni, CreateRefusalsAreTheNegatedTypedStatus) {
    JNIEnv env;
    const jlong h = JNI(nativeCreate)(&env, nullptr, 44100, kDsd64, 2);
    EXPECT_GT(h, 0);
    EXPECT_EQ(JNI(nativeCreate)(&env, nullptr, 44100, kDsd64, 3), -1);
    EXPECT_EQ(JNI(nativeCreate)(&env, nullptr, 44100, 12345, 2), -2);
    EXPECT_EQ(JNI(nativeCreate)(&env, nullptr, 44123, kDsd64, 2), -3);
    EXPECT_EQ(JNI(nativeCreate)(&env, nullptr, 705600, kDsd64, 2), -4);
    EXPECT_EQ(JNI(nativeCreate)(&env, nullptr, -5, kDsd64, 2), -3);
    EXPECT_EQ(JNI(nativeCreate)(&env, nullptr, 44100, -1, 2), -2);
    EXPECT_EQ(JNI(nativeCreate)(&env, nullptr, 2147483647, kDsd64, 2), -3);
    EXPECT_EQ(JNI(nativeSupports)(&env, nullptr, 44100, kDsd64, 3), 1);
    EXPECT_EQ(JNI(nativeSupports)(&env, nullptr, 44100, kDsd64, 2), 0);
    EXPECT_EQ(JNI(nativeSupports)(&env, nullptr, 705600, kDsd64, 2), 4);
    JNI(nativeDestroy)(&env, nullptr, h);
}

// TA1: nativeProcess on a live handle returns (framesConsumed << 32) | bytesPerChannel equal to a direct
//      DsdModulator's ProcessResult for the same input, the output bytes equal the direct unit's planar bytes, the
//      bytes of the output array beyond the written region are untouched (the whole array is copied back by the
//      pin, with the unit's bytes only where it wrote), no pin is left outstanding, and the counters array is
//      written with the unit's (zero) overload / clip / non-finite counts.
// TA2: the bytes a listener's DAC receives through the JVM bridge are the bytes the unit produced: the bridge
//      neither shifts, truncates, drops nor invents any of them.
// TA3: dsd_modulator_jni.cpp "COUNTERS TRAVEL IN THE RESULT" and the planar byte-layout contract of dsd_modulator.h.
//      Mutations: the packed result shifted by 31 instead of 32; the output pin released with JNI_ABORT; a counter
//      written to the wrong slot -> a row flips.
TEST(DsdModulatorJni, ProcessIsTheDirectUnitWithItsResultPackedAndCountersWritten) {
    JNIEnv env;
    const jlong h = JNI(nativeCreate)(&env, nullptr, 44100, kDsd64, 2);
    ASSERT_GT(h, 0);
    const int frames = 3000;
    jfloatArray pcm = StereoSine(frames);
    DsdModulator direct(44100, kDsd64, 2);
    std::vector<uint8_t> want(40000);
    const auto rr = direct.process(pcm->v.data(), frames, want.data(), 20000);

    jbyteArray out = ByteArray(40000);
    jlongArray counters = LongArray(3);
    const jlong packed = JNI(nativeProcess)(&env, nullptr, h, pcm, frames, out, 20000, counters);
    ASSERT_GE(packed, 0);
    EXPECT_EQ(packed >> 32, static_cast<jlong>(rr.framesConsumed));
    EXPECT_EQ(packed & 0xffffffffLL, static_cast<jlong>(rr.bytesPerChannel));
    const size_t nb = static_cast<size_t>(packed & 0xffffffffLL);
    ASSERT_GT(nb, 0u);
    size_t mismatches = 0;
    for (size_t c = 0; c < 2; ++c) {
        for (size_t b = 0; b < nb; ++b) {
            if (static_cast<uint8_t>(out->v[c * nb + b]) != want[c * nb + b]) ++mismatches;
        }
    }
    EXPECT_EQ(mismatches, 0u) << "the JVM-visible bytes differ from the direct unit's";
    size_t touched = 0;
    for (size_t i = nb * 2; i < out->v.size(); ++i) {
        if (out->v[i] != static_cast<jbyte>(0x5A)) ++touched;
    }
    EXPECT_EQ(touched, 0u) << "bytes beyond the written region were modified";
    EXPECT_EQ(env.pendingGets, 0) << "a pin was leaked";
    EXPECT_EQ(counters->v[0], 0);
    EXPECT_EQ(counters->v[1], 0);
    EXPECT_EQ(counters->v[2], 0);
    JNI(nativeDestroy)(&env, nullptr, h);
}

// TA1: the counters array carries the unit's cumulative counts: PCM of +-3.0 with two NaN samples through the
//      bridge gives counters[1] (clips) equal to a direct unit's clipCount() > 0 and counters[2] (non-finite)
//      exactly 2, and counters[0] equal to the direct unit's overloadCount().
// TA2: the clip and non-finite counts the diagnostics and confession paths read are the counts the unit made, in the slots the
//      Kotlin bridge reads them from ([overloads, clips, non-finite]).
// TA3: dsd_modulator_jni.cpp counter-slot convention; DsdModulatorBridge.COUNTER_FIELDS (the clip count is
//      counted in the diagnostics only, while the non-finite count is still confessed). Mutation: slots swapped or one count left unwritten -> a slot
//      differs from the direct unit.
TEST(DsdModulatorJni, CountersCarryOverloadsClipsAndNonFiniteInTheirSlots) {
    JNIEnv env;
    const jlong h = JNI(nativeCreate)(&env, nullptr, 44100, kDsd64, 1);
    ASSERT_GT(h, 0);
    const int frames = 1500;
    jfloatArray pcm = FloatArray(static_cast<size_t>(frames));
    for (int i = 0; i < frames; ++i) pcm->v[static_cast<size_t>(i)] = 3.0f * static_cast<float>(std::sin(0.05 * i));
    pcm->v[100] = std::nanf("");
    pcm->v[900] = std::nanf("");
    DsdModulator direct(44100, kDsd64, 1);
    std::vector<uint8_t> want(40000);
    direct.process(pcm->v.data(), frames, want.data(), 40000);
    jbyteArray out = ByteArray(40000);
    jlongArray counters = LongArray(3);
    ASSERT_GE(JNI(nativeProcess)(&env, nullptr, h, pcm, frames, out, 40000, counters), 0);
    EXPECT_GT(direct.clipCount(), 0u);
    EXPECT_EQ(counters->v[0], static_cast<jlong>(direct.overloadCount()));
    EXPECT_EQ(counters->v[1], static_cast<jlong>(direct.clipCount()));
    EXPECT_EQ(counters->v[2], 2);
    JNI(nativeDestroy)(&env, nullptr, h);
}

// TA1: every argument error answers -3 and writes NO counters: frames < 0, outBytesPerChannel < 0, frames > 0 with
//      outBytesPerChannel == 0, a pcm array shorter than frames x channels, an output array shorter than
//      outBytesPerChannel x channels, a counters array of length 2, a null counters array, and -- the 32-bit
//      product trap -- frames = 1.2e9 against a pcm array that CLAIMS length INT_MAX on a 2-channel unit; the
//      legitimate drain (frames == 0, outBytesPerChannel == 0) is allowed (>= 0). nativeFinish answers -3 for a
//      budget of 0, a negative budget and an output array shorter than the budget x channels.
// TA2: a malformed call from the JVM is refused loudly and early, never a memory write past an array or a silent
//      no-op the playback chain would mistake for progress.
// TA3: dsd_modulator_jni.cpp "Return conventions"; memory safety of the JNI boundary. Mutations: the length check
//      removed or done in int32 arithmetic; frames < 0 admitted -> a row flips.
TEST(DsdModulatorJni, ArgumentErrorsAreMinusThreeAndWriteNoCounters) {
    JNIEnv env;
    const jlong h = JNI(nativeCreate)(&env, nullptr, 44100, kDsd64, 2);
    ASSERT_GT(h, 0);
    const int frames = 3000;
    jfloatArray pcm = StereoSine(frames);
    jbyteArray out = ByteArray(40000);
    jlongArray c3 = LongArray(3);
    EXPECT_EQ(JNI(nativeProcess)(&env, nullptr, h, pcm, -1, out, 10, c3), -3) << "frames < 0";
    EXPECT_EQ(JNI(nativeProcess)(&env, nullptr, h, pcm, 10, out, -1, c3), -3) << "out < 0";
    EXPECT_EQ(JNI(nativeProcess)(&env, nullptr, h, pcm, 10, out, 0, c3), -3) << "frames > 0, out 0";
    EXPECT_EQ(JNI(nativeProcess)(&env, nullptr, h, pcm, frames + 1, out, 10, c3), -3) << "pcm short";
    EXPECT_EQ(JNI(nativeProcess)(&env, nullptr, h, pcm, 10, out, 20001, c3), -3) << "out short";
    jlongArray c2 = LongArray(2);
    EXPECT_EQ(JNI(nativeProcess)(&env, nullptr, h, pcm, 10, out, 10, c2), -3) << "counters short";
    EXPECT_EQ(JNI(nativeProcess)(&env, nullptr, h, pcm, 10, out, 10, nullptr), -3) << "counters null";
    EXPECT_EQ(c3->v[0], -77);
    EXPECT_EQ(c3->v[1], -77);
    EXPECT_EQ(c3->v[2], -77);
    EXPECT_GE(JNI(nativeProcess)(&env, nullptr, h, pcm, 0, out, 0, c3), 0) << "a pure drain is legal";
    EXPECT_EQ(JNI(nativeFinish)(&env, nullptr, h, out, 0, c3), -3) << "finish budget 0";
    EXPECT_EQ(JNI(nativeFinish)(&env, nullptr, h, out, -5, c3), -3) << "finish budget < 0";
    EXPECT_EQ(JNI(nativeFinish)(&env, nullptr, h, out, 30000, c3), -3) << "finish out short";
    EXPECT_EQ(env.pendingGets, 0) << "a pin was taken on an argument-error path";

    jfloatArray liar = FloatArray(64);
    liar->lie = 2147483647;
    EXPECT_EQ(JNI(nativeProcess)(&env, nullptr, h, liar, 1200000000, out, 4, c3), -3) << "frames x channels beyond int32";
    JNI(nativeDestroy)(&env, nullptr, h);
}

// TA1: when the first array pin fails (OOM) nativeProcess answers -1 and holds no pin; when the SECOND pin (the
//      output) fails the first (pcm) pin is released; a failed output pin in nativeFinish answers -1 with nothing
//      held.
// TA2: a low-memory moment in the JVM costs one refused call, never a pinned array the garbage collector can no
//      longer move.
// TA3: dsd_modulator_jni.cpp pin discipline (Get / Release pairs on every path). Mutation: the pcm pin is not
//      released on the output-pin failure path -> pendingGets stays 1.
TEST(DsdModulatorJni, PinFailuresReleaseWhatWasPinned) {
    JNIEnv env;
    const jlong h = JNI(nativeCreate)(&env, nullptr, 44100, kDsd64, 2);
    ASSERT_GT(h, 0);
    jfloatArray pcm = StereoSine(500);
    jbyteArray out = ByteArray(40000);
    jlongArray counters = LongArray(3);
    env.failOnGetNumber = 1;
    EXPECT_EQ(JNI(nativeProcess)(&env, nullptr, h, pcm, 10, out, 10, counters), -1) << "pcm pin fails";
    EXPECT_EQ(env.pendingGets, 0);
    env.failOnGetNumber = 2;
    EXPECT_EQ(JNI(nativeProcess)(&env, nullptr, h, pcm, 10, out, 10, counters), -1) << "output pin fails";
    EXPECT_EQ(env.pendingGets, 0) << "the pcm pin must be released when the output pin fails";
    env.failOnGetNumber = 1;
    EXPECT_EQ(JNI(nativeFinish)(&env, nullptr, h, out, 10, counters), -1) << "finish output pin fails";
    EXPECT_EQ(env.pendingGets, 0);
    JNI(nativeDestroy)(&env, nullptr, h);
}

// TA1: nativeFinish called repeatedly with a 500-byte budget reaches done == 1, every call non-negative, the
//      counters written (overloads and non-finite zero); the concatenated tail equals a direct unit's finish()
//      stream byte for byte.
// TA2: the final milliseconds of a track reach the DAC through the bridge and the drain terminates: no tail is
//      left inside the chain and no loop of calls runs forever.
// TA3: dsd_modulator.h "Track lifecycle" (finish() is how the LAST music leaves the chain) and dsd_modulator_jni.cpp
//      nativeFinish ((done << 32) | bytesPerChannel). Mutation: done packed in the wrong bit, or the tail
//      bytes not copied back -> the drain never completes or the bytes differ.
TEST(DsdModulatorJni, FinishDrainsToDoneWithTheDirectUnitsTail) {
    JNIEnv env;
    const jlong h = JNI(nativeCreate)(&env, nullptr, 44100, kDsd64, 1);
    ASSERT_GT(h, 0);
    DsdModulator direct(44100, kDsd64, 1);
    jfloatArray pcm = FloatArray(2000);
    for (int i = 0; i < 2000; ++i) pcm->v[static_cast<size_t>(i)] = 0.4f * static_cast<float>(std::sin(0.03 * i));
    jbyteArray out = ByteArray(40000);
    jlongArray counters = LongArray(3);
    ASSERT_GE(JNI(nativeProcess)(&env, nullptr, h, pcm, 2000, out, 40000, counters), 0);
    std::vector<uint8_t> sink(40000);
    direct.process(pcm->v.data(), 2000, sink.data(), 40000);

    std::vector<uint8_t> got, want;
    jbyteArray fo = ByteArray(500);
    bool done = false;
    for (int calls = 0; !done && calls < 100000; ++calls) {
        const jlong r = JNI(nativeFinish)(&env, nullptr, h, fo, 500, counters);
        ASSERT_GE(r, 0) << "finish call " << calls;
        const size_t n = static_cast<size_t>(r & 0xffffffffLL);
        for (size_t i = 0; i < n; ++i) got.push_back(static_cast<uint8_t>(fo->v[i]));
        done = ((r >> 32) & 1) == 1;
    }
    EXPECT_TRUE(done) << "finish never reached done";
    std::vector<uint8_t> chunk(500);
    for (bool d = false; !d;) {
        const auto f = direct.finish(chunk.data(), 500);
        want.insert(want.end(), chunk.begin(), chunk.begin() + static_cast<long>(f.bytesPerChannel));
        d = f.done;
    }
    EXPECT_EQ(got, want);
    EXPECT_EQ(counters->v[0], 0);
    EXPECT_EQ(counters->v[2], 0);
    JNI(nativeDestroy)(&env, nullptr, h);
}

// TA1: nativeReset on a LIVE handle returns 0 and restores the settled state (the stream after reset equals a
//      fresh unit's for the same input); on a destroyed handle it returns -2, as nativeProcess and nativeFinish do;
//      destroying twice is harmless; process / finish on a destroyed, zero and negative handle answer -2; a handle id
//      is never reused by the next create.
// TA2: a seek or splice that resets a unit the engine no longer owns is told so (the reader turns it into a typed
//      failure), and a stale handle can never reach another unit's memory.
// TA3: dsd_modulator_jni.cpp "nativeReset : 0, or -2" (no silent
//      void reset on a stale id); the HandleRegistry guarantees (no use-after-free, graceful stale rejection).
//      Mutation: nativeReset returns void/0 on a stale handle, or a stale handle answers 0 -> a row flips.
TEST(DsdModulatorJni, StaleHandlesAreTypedAndResetReportsIt) {
    JNIEnv env;
    const jlong h = JNI(nativeCreate)(&env, nullptr, 44100, kDsd64, 2);
    ASSERT_GT(h, 0);
    jfloatArray pcm = StereoSine(800);
    jbyteArray out = ByteArray(40000);
    jlongArray counters = LongArray(3);

    // Reset on a live handle: dirty the state, reset, and compare with a fresh unit.
    ASSERT_GE(JNI(nativeProcess)(&env, nullptr, h, pcm, 800, out, 20000, counters), 0);
    EXPECT_EQ(JNI(nativeReset)(&env, nullptr, h), 0);
    const jlong h2 = JNI(nativeCreate)(&env, nullptr, 44100, kDsd64, 2);
    ASSERT_GT(h2, h) << "ids are monotonic and never reused";
    jbyteArray a = ByteArray(40000);
    jbyteArray b = ByteArray(40000);
    const jlong pa = JNI(nativeProcess)(&env, nullptr, h, pcm, 800, a, 20000, counters);
    const jlong pb = JNI(nativeProcess)(&env, nullptr, h2, pcm, 800, b, 20000, counters);
    EXPECT_EQ(pa, pb);
    EXPECT_EQ(a->v, b->v) << "after reset the stream equals a fresh unit's";
    JNI(nativeDestroy)(&env, nullptr, h2);

    JNI(nativeDestroy)(&env, nullptr, h);
    JNI(nativeDestroy)(&env, nullptr, h);   // idempotent
    EXPECT_EQ(JNI(nativeProcess)(&env, nullptr, h, pcm, 10, out, 10, counters), -2) << "stale process";
    EXPECT_EQ(JNI(nativeFinish)(&env, nullptr, h, out, 10, counters), -2) << "stale finish";
    EXPECT_EQ(JNI(nativeReset)(&env, nullptr, h), -2) << "stale reset";
    EXPECT_EQ(JNI(nativeReset)(&env, nullptr, 0), -2);
    EXPECT_EQ(JNI(nativeReset)(&env, nullptr, -1), -2);
    EXPECT_EQ(JNI(nativeProcess)(&env, nullptr, 0, pcm, 10, out, 10, counters), -2) << "handle 0";
    EXPECT_EQ(JNI(nativeProcess)(&env, nullptr, -1, pcm, 10, out, 10, counters), -2) << "handle -1";
    EXPECT_EQ(env.pendingGets, 0);
}

// TA1: nativeDescribe returns a 10-field array equal to DsdModulator::Describe for 44.1 kHz and 48 kHz into DSD64
//      and pins the shaped chain's figures: order 8; 44.1 kHz family group delay 180.859375 frames, tail flush 364
//      frames, no rational front end, 6 stages; 48 kHz family group delay 177.360544 frames, tail flush 357, the
//      147/80 front end, 5 stages; headroom -6.0206 dB; the delay is trimmed; a refused pair returns null.
// TA2: the Signal Path tells the listener the chain the stream really passes through, and the Kotlin side restates
//      no delay figure of its own.
// TA3: the leading delay (the trim formula reads the native figure) and order 8 at DSD64. Mutation: the
//      group-delay term of the FIR stage dropped or order 8 falling to the order-7 kernel -> a field differs.
TEST(DsdModulatorJni, DescribeCarriesTheShapedChainFigures) {
    JNIEnv env;
    jdoubleArray d44 = JNI(nativeDescribe)(&env, nullptr, 44100, kDsd64);
    ASSERT_NE(d44, nullptr);
    ASSERT_EQ(d44->v.size(), 10u);
    DsdModulatorDescription direct{};
    ASSERT_EQ(DsdModulator::Describe(44100, kDsd64, &direct), DsdModulatorStatus::kOk);
    EXPECT_NEAR(d44->v[0], -6.0206, 1e-4);
    EXPECT_EQ(d44->v[1], 8.0);
    EXPECT_EQ(d44->v[1], static_cast<double>(direct.loopOrder));
    EXPECT_EQ(d44->v[2], 0.0);
    EXPECT_EQ(d44->v[5], 6.0);
    EXPECT_NEAR(d44->v[6], 180.859375, 1e-6);
    EXPECT_EQ(d44->v[6], direct.groupDelayFrames);
    EXPECT_NEAR(d44->v[7], 4.1011, 1e-3);
    EXPECT_EQ(d44->v[8], 1.0);
    EXPECT_EQ(d44->v[9], 364.0);

    jdoubleArray d48 = JNI(nativeDescribe)(&env, nullptr, 48000, kDsd64);
    ASSERT_NE(d48, nullptr);
    ASSERT_EQ(d48->v.size(), 10u);
    EXPECT_EQ(d48->v[1], 8.0);
    EXPECT_EQ(d48->v[2], 1.0);
    EXPECT_EQ(d48->v[3], 147.0);
    EXPECT_EQ(d48->v[4], 80.0);
    EXPECT_EQ(d48->v[5], 5.0);
    EXPECT_NEAR(d48->v[6], 177.360544, 1e-6);
    EXPECT_NEAR(d48->v[7], 3.6950, 1e-3);
    EXPECT_EQ(d48->v[9], 357.0);

    EXPECT_EQ(JNI(nativeDescribe)(&env, nullptr, 705600, kDsd64), nullptr) << "a refused pair describes nothing";
}

// TA1: destroying a handle while a 19,200-frame stereo DSD512 process() is in flight on another thread waits for
//      the call (the per-handle mutex is held for the whole native call): the call returns either a valid
//      non-negative result or -2 (it lost the race before acquiring), never garbage and never a crash; the handle is
//      stale afterwards.
// TA2: a seek that tears a unit down under a producer mid-call never frees memory the producer is still reading.
// TA3: handle_registry.h guarantee 1 (no use-after-free: Destroy blocks until in-flight guards release) at the real
//      JNI entry points.
TEST(DsdModulatorJni, DestroyDuringAnInFlightProcessWaitsForIt) {
    JNIEnv env;
    const jlong h = JNI(nativeCreate)(&env, nullptr, 192000, kDsd512, 2);
    ASSERT_GT(h, 0);
    jfloatArray big = FloatArray(2 * 19200, 0.3f);
    jbyteArray out = ByteArray(2 * 2822400);
    jlongArray counters = LongArray(3);
    std::atomic<int> state{0};
    jlong result = -99;
    std::thread worker([&] {
        state = 1;
        result = JNI(nativeProcess)(&env, nullptr, h, big, 19200, out, 2822400, counters);
        state = 2;
    });
    while (state.load() == 0) {
    }
    std::this_thread::sleep_for(std::chrono::milliseconds(2));
    JNI(nativeDestroy)(&env, nullptr, h);
    worker.join();
    EXPECT_TRUE(result >= 0 || result == -2) << "result " << result;
    EXPECT_EQ(JNI(nativeProcess)(&env, nullptr, h, big, 10, out, 10, counters), -2);
    std::printf("[bench] jni destroy-during-process result=%lld\n", static_cast<long long>(result));
}
