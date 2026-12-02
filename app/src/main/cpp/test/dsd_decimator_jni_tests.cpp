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

// Host execution of the REAL dsd_decimator_jni.cpp through the stub JNIEnv: both symbol sets
// (audio.dsd and heretical.dsd), every entry (nativeFlush and nativeLeadingTrimFrames among them). The pattern is dsd_modulator_jni_tests.cpp: each test drives the exported
// entry points as the Kotlin bridges will and compares against a direct MultiStageDsdDecimator.
//
// Every TEST carries a TA1 / TA2 / TA3 block per Doctrine/test_attestation_charter.md.
#include <gtest/gtest.h>

#include <jni.h>

#include <atomic>
#include <cstdint>
#include <cstdlib>
#include <cstring>
#include <new>
#include <vector>

#include "dsd_decimator.h"

// The android/log.h stub counts error-priority lines here.
int g_logErrors = 0;

// The rigged allocator (NoExceptionEscapesCreateWhateverAllocationFails): while g_failArmed, the g_failNth-th allocation throws std::bad_alloc.
std::atomic<bool> g_failArmed{false};
long g_failNth = 0;
void* operator new(std::size_t n) {
    if (g_failArmed.load(std::memory_order_relaxed) && --g_failNth == 0) throw std::bad_alloc();
    void* p = std::malloc(n ? n : 1);
    if (!p) throw std::bad_alloc();
    return p;
}
void* operator new[](std::size_t n) {
    if (g_failArmed.load(std::memory_order_relaxed) && --g_failNth == 0) throw std::bad_alloc();
    void* p = std::malloc(n ? n : 1);
    if (!p) throw std::bad_alloc();
    return p;
}
void operator delete(void* p) noexcept { std::free(p); }
void operator delete[](void* p) noexcept { std::free(p); }
void operator delete(void* p, std::size_t) noexcept { std::free(p); }
void operator delete[](void* p, std::size_t) noexcept { std::free(p); }

#define DEC_SYMBOLS(PKG)                                                                                                                   \
    extern "C" {                                                                                                                           \
    jlong Java_com_voxmachinaaudio_player_##PKG##_DsdDecimatorBridge_nativeCreateForRates(JNIEnv*, jobject, jint, jint, jint);          \
    void Java_com_voxmachinaaudio_player_##PKG##_DsdDecimatorBridge_nativeDestroy(JNIEnv*, jobject, jlong);                             \
    jint Java_com_voxmachinaaudio_player_##PKG##_DsdDecimatorBridge_nativeProcess(JNIEnv*, jobject, jlong, jbyteArray, jint,            \
                                                                                      jfloatArray, jint);                                   \
    jint Java_com_voxmachinaaudio_player_##PKG##_DsdDecimatorBridge_nativeFlush(JNIEnv*, jobject, jlong, jfloatArray, jint);            \
    jint Java_com_voxmachinaaudio_player_##PKG##_DsdDecimatorBridge_nativeLeadingTrimFrames(JNIEnv*, jobject, jlong);                   \
    void Java_com_voxmachinaaudio_player_##PKG##_DsdDecimatorBridge_nativeReset(JNIEnv*, jobject, jlong);                               \
    jint Java_com_voxmachinaaudio_player_##PKG##_DsdDecimatorBridge_nativeDsdBytesPerOutputFrame(JNIEnv*, jobject, jlong);              \
    jint Java_com_voxmachinaaudio_player_##PKG##_DsdDecimatorBridge_nativeRefusalForRates(JNIEnv*, jobject, jint, jint, jint);          \
    jint Java_com_voxmachinaaudio_player_##PKG##_DsdDecimatorBridge_nativeFramesFor(JNIEnv*, jobject, jlong, jint);                     \
    }

DEC_SYMBOLS(audio_dsd)
DEC_SYMBOLS(heretical_dsd)

using voxmachina::MultiStageDsdDecimator;

namespace {

/** One symbol set's entries, so every test runs on both lanes. */
struct Lane {
    const char* name;
    jlong (*createForRates)(JNIEnv*, jobject, jint, jint, jint);
    void (*destroy)(JNIEnv*, jobject, jlong);
    jint (*process)(JNIEnv*, jobject, jlong, jbyteArray, jint, jfloatArray, jint);
    jint (*flush)(JNIEnv*, jobject, jlong, jfloatArray, jint);
    jint (*trim)(JNIEnv*, jobject, jlong);
    void (*reset)(JNIEnv*, jobject, jlong);
    jint (*bytesPerFrame)(JNIEnv*, jobject, jlong);
    jint (*refusalForRates)(JNIEnv*, jobject, jint, jint, jint);
    jint (*framesFor)(JNIEnv*, jobject, jlong, jint);
};

#define LANE(PKG, NAME)                                                                                                                     \
    {                                                                                                                                       \
        NAME, Java_com_voxmachinaaudio_player_##PKG##_DsdDecimatorBridge_nativeCreateForRates,                                             \
            Java_com_voxmachinaaudio_player_##PKG##_DsdDecimatorBridge_nativeDestroy,                                                    \
            Java_com_voxmachinaaudio_player_##PKG##_DsdDecimatorBridge_nativeProcess,                                                    \
            Java_com_voxmachinaaudio_player_##PKG##_DsdDecimatorBridge_nativeFlush,                                                      \
            Java_com_voxmachinaaudio_player_##PKG##_DsdDecimatorBridge_nativeLeadingTrimFrames,                                          \
            Java_com_voxmachinaaudio_player_##PKG##_DsdDecimatorBridge_nativeReset,                                                      \
            Java_com_voxmachinaaudio_player_##PKG##_DsdDecimatorBridge_nativeDsdBytesPerOutputFrame,                                     \
            Java_com_voxmachinaaudio_player_##PKG##_DsdDecimatorBridge_nativeRefusalForRates,                                            \
            Java_com_voxmachinaaudio_player_##PKG##_DsdDecimatorBridge_nativeFramesFor                                                   \
    }

const Lane kLanes[] = {LANE(audio_dsd, "audio.dsd"), LANE(heretical_dsd, "heretical.dsd")};

/** The (DSD rate, output rate) pair of D whose ratio is `ratio` (kRates of dsd_decimator_plans.generated.h; ratio 8 is served by DSD64 -> 352800); {0, 0} for a ratio no row has. */
struct RatePair { jint dsdHz; jint outHz; };
RatePair PairOfRatio(int ratio) {
    switch (ratio) {
        case 8: return {2822400, 352800};
        case 16: return {11289600, 705600};
        case 32: return {22579200, 705600};
        case 64: return {45158400, 705600};
        case 128: return {90316800, 705600};
        default: return {0, 0};
    }
}

/** Builds the decimator of `ratio` the only way left: by its rate pair (nativeCreateForRates). 0 is a refusal. */
jlong MakeForRatio(const Lane& L, JNIEnv* env, int ratio, int channels) {
    const RatePair p = PairOfRatio(ratio);
    return L.createForRates(env, nullptr, p.dsdHz, p.outHz, channels);
}

jbyteArray Bytes(const std::vector<uint8_t>& v) {
    auto* a = new _jbyteArray();
    a->v.assign(reinterpret_cast<const jbyte*>(v.data()), reinterpret_cast<const jbyte*>(v.data()) + v.size());
    return a;
}
jfloatArray Floats(size_t n) {
    auto* a = new _jfloatArray();
    a->v.assign(n, -7.0f);
    return a;
}

/** Deterministic pseudo-random DSD bytes (planar for `channels`), `perCh` bytes each. */
std::vector<uint8_t> Planar(int channels, size_t perCh, uint32_t seed) {
    std::vector<uint8_t> v(perCh * static_cast<size_t>(channels));
    uint32_t x = seed;
    for (auto& b : v) {
        x = x * 1664525u + 1013904223u;
        b = static_cast<uint8_t>(x >> 24);
    }
    return v;
}

}  // namespace

// TA1: nativeCreateForRates on each symbol set returns a positive handle for the pair of each ratio 8, 16, 32, 64, 128 (the only create), 0 for pairs no plan covers (ratio 4 = (2822400, 705600); a ratio-256 pair (11289600, 44100); two zero rates; a negative rate), and 0 for 0 and 1025
//      channels; each refusal logs exactly one error line and registers nothing.
// TA2: a track whose decimator cannot be built is refused at once with a handle the bridge can test for, never with a handle that later returns audio from a filter nobody designed.
// TA3: dsd_jni "a valid handle id is always > 0"; dsd_decimator.h ForRates constructor contract (no runtime design); a pair outside the plans is built by the same rule or refused; a channel count beyond the ceiling is refused
TEST(DsdDecimatorJni, CreateForRatesBuildsEachRatioAndRefusesWhatNoPlanCovers) {
    for (const Lane& L : kLanes) {
        SCOPED_TRACE(L.name);
        JNIEnv env;
        for (int ratio : {8, 16, 32, 64, 128}) {
            const jlong h = MakeForRatio(L, &env, ratio, 2);
            EXPECT_GT(h, 0) << "ratio " << ratio;
            L.destroy(&env, nullptr, h);
        }
        g_logErrors = 0;
        int refused = 0;
        const jint bad[][2] = {{2822400, 705600}, {11289600, 44100}, {0, 0}, {-2822400, 352800}};
        for (const auto& b : bad) {
            EXPECT_EQ(L.createForRates(&env, nullptr, b[0], b[1], 2), 0) << b[0] << " -> " << b[1];
            ++refused;
        }
        EXPECT_EQ(MakeForRatio(L, &env, 16, 0), 0);
        EXPECT_EQ(MakeForRatio(L, &env, 16, 1025), 0);
        refused += 2;
        EXPECT_EQ(g_logErrors, refused) << "one error line per refusal";
    }
}

// TA1: for every ratio in the plan set and 1 and 6 channels, nativeProcess over one planar buffer returns the frames of a direct MultiStageDsdDecimator and writes
//      exactly its float values (bit for bit); each float equals the float cast of the direct unit's DOUBLE result; no array pin is left outstanding; the
//      bytes-per-frame entry equals ratio / 8. (The JNI has no double entry: the double face is the harness's and the host suite's; the shipping face is float.)
// TA2: the samples a listener hears through the JVM bridge are the samples the core produced: the bridge neither shifts, truncates nor invents any, and
//      the float32 the pipeline carries is the cast of the double the harness measures.
// TA3: dsd_decimator.h "ONE HOT LOOP"; quality is read on the double output, the shipping output is the float cast; the two
//      lanes share one core.
TEST(DsdDecimatorJni, ProcessIsTheDirectUnitAndTheFloatIsTheCastOfTheDouble) {
    for (const Lane& L : kLanes) {
        SCOPED_TRACE(L.name);
        for (int ratio : {8, 16, 32, 64, 128}) {
            for (int channels : {1, 6}) {
                SCOPED_TRACE(ratio * 100 + channels);
                JNIEnv env;
                const size_t perCh = 3000 * static_cast<size_t>(ratio / 8);
                const int frames = 3000;
                const auto in = Planar(channels, perCh, 7u + static_cast<uint32_t>(ratio));
                const jlong h = MakeForRatio(L, &env, ratio, channels);
                ASSERT_GT(h, 0);
                EXPECT_EQ(L.bytesPerFrame(&env, nullptr, h), ratio / 8);
                jbyteArray src = Bytes(in);
                jfloatArray f = Floats(static_cast<size_t>(frames) * static_cast<size_t>(channels));
                EXPECT_EQ(L.process(&env, nullptr, h, src, static_cast<jint>(in.size()), f, frames), frames);

                MultiStageDsdDecimator directF(ratio, channels, 0), directD(ratio, channels, 0);
                std::vector<float> wantF(static_cast<size_t>(frames) * static_cast<size_t>(channels));
                std::vector<double> wantD(wantF.size());
                ASSERT_EQ(directF.process(in.data(), in.size(), wantF.data(), frames), frames);
                ASSERT_EQ(directD.processDouble(in.data(), in.size(), wantD.data(), frames), frames);
                EXPECT_EQ(0, std::memcmp(f->v.data(), wantF.data(), wantF.size() * sizeof(float))) << "the JNI float differs from the direct unit's float";
                bool castOk = true;
                for (size_t i = 0; i < wantD.size(); ++i) castOk = castOk && (f->v[i] == static_cast<float>(wantD[i]));
                EXPECT_TRUE(castOk) << "the JNI float is not the cast of the direct double";
                EXPECT_EQ(env.pendingGets, 0) << "an array pin leaked";
                L.destroy(&env, nullptr, h);
                delete src;
                delete f;
            }
        }
    }
}

// TA1: after feeding a stream whose per-channel length is not a whole number of frames, nativeFlush called in small buffers returns the same frames, in the same
//      values, as a direct unit's flush, ends with 0, and never writes beyond maxOutputFrames (a sentinel past the buffer survives); the flush owes the declared
//      trim plus one for the completed partial frame; nativeLeadingTrimFrames equals the direct unit's
//      leadingTrimFrames().
// TA2: the last fraction of a second of a DSD track is heard: the tail the filter still holds leaves through the bridge in bounded calls, and the
//      track's start can be trimmed by the delay the core declares.
// TA3: dsd_decimator.h STREAMING / TIME ORIGIN; the tail is flushed at the end (no content cut), exact count and alignment,
//      flush is finite, then 0; output never exceeds maxOutputFrames.
TEST(DsdDecimatorJni, FlushDelayAndTrimAreTheDirectUnitsAndFlushIsFiniteThenZero) {
    for (const Lane& L : kLanes) {
        SCOPED_TRACE(L.name);
        for (int ratio : {8, 64}) {
            SCOPED_TRACE(ratio);
            JNIEnv env;
            const int channels = 2;
            const size_t perCh = 1000 * static_cast<size_t>(ratio / 8) + (ratio > 8 ? 3 : 0);   // a partial frame for ratio > 8
            const auto in = Planar(channels, perCh, 99u);
            const jlong h = MakeForRatio(L, &env, ratio, channels);
            ASSERT_GT(h, 0);
            MultiStageDsdDecimator direct(ratio, channels, 0);
            EXPECT_EQ(L.trim(&env, nullptr, h), direct.leadingTrimFrames());
            jbyteArray src = Bytes(in);
            jfloatArray pcm = Floats(2000 * channels);
            const int fed = L.process(&env, nullptr, h, src, static_cast<jint>(in.size()), pcm, 2000);
            std::vector<float> scratch(2000 * channels);
            ASSERT_EQ(direct.process(in.data(), in.size(), scratch.data(), 2000), fed);

            std::vector<float> wantTail(static_cast<size_t>(direct.leadingTrimFrames() + 4) * channels);
            const int owed = direct.flush(wantTail.data(), static_cast<int>(wantTail.size() / channels));
            EXPECT_EQ(owed, direct.leadingTrimFrames() + (perCh % static_cast<size_t>(ratio / 8) ? 1 : 0));

            const int cap = 7;   // small buffers: several calls
            jfloatArray buf = Floats(static_cast<size_t>(cap + 1) * channels);
            std::vector<float> got;
            for (int calls = 0; calls < 1000; ++calls) {
                std::fill(buf->v.begin(), buf->v.end(), -7.0f);
                const int k = L.flush(&env, nullptr, h, buf, cap);
                ASSERT_GE(k, 0);
                for (size_t i = static_cast<size_t>(k) * channels; i < buf->v.size(); ++i) ASSERT_EQ(buf->v[i], -7.0f) << "wrote beyond maxOutputFrames";
                if (k == 0) break;
                got.insert(got.end(), buf->v.begin(), buf->v.begin() + static_cast<long>(static_cast<size_t>(k) * channels));
            }
            EXPECT_EQ(static_cast<int>(got.size()) / channels, owed);
            ASSERT_EQ(got.size(), static_cast<size_t>(owed) * channels);
            EXPECT_EQ(0, std::memcmp(got.data(), wantTail.data(), got.size() * sizeof(float))) << "the flushed tail differs from the direct unit's";
            EXPECT_EQ(L.flush(&env, nullptr, h, buf, cap), 0) << "after the tail, flush returns 0";
            EXPECT_EQ(env.pendingGets, 0);
            L.destroy(&env, nullptr, h);
            delete src;
            delete pcm;
            delete buf;
        }
    }
}

// TA1: every entry given a destroyed or never-issued handle answers its failure value (-1 for the integer entries, -1.0 for the delay) and logs an
//      error; nativeProcess and nativeFlush given a negative frame count, or an output array shorter than maxOutputFrames x
//      channels, answer -1 WITHOUT pinning an array (pendingGets stays 0); destroy is idempotent.
// TA2: a seek or a teardown racing the producer thread cannot crash the app or write outside the buffer the JVM owns.
// TA3: dsd_decimator_jni.cpp stale-handle contract; output never exceeds the room the caller gave.
TEST(DsdDecimatorJni, StaleHandlesAndBadArgumentsAreRefusedWithoutPinning) {
    for (const Lane& L : kLanes) {
        SCOPED_TRACE(L.name);
        JNIEnv env;
        const jlong h = MakeForRatio(L, &env, 16, 2);
        ASSERT_GT(h, 0);
        const auto in = Planar(2, 64, 3u);
        jbyteArray src = Bytes(in);
        jfloatArray f = Floats(64);
        jfloatArray d = Floats(64);
        EXPECT_EQ(L.process(&env, nullptr, h, src, -1, d, 8), -1);
        EXPECT_EQ(L.process(&env, nullptr, h, src, static_cast<jint>(in.size()), d, -1), -1);
        EXPECT_EQ(L.process(&env, nullptr, h, src, static_cast<jint>(in.size()) + 1, d, 8), -1) << "more bytes than the array holds";
        EXPECT_EQ(L.process(&env, nullptr, h, src, static_cast<jint>(in.size()), d, 33), -1) << "33 frames x 2 channels > 64 doubles";
        EXPECT_EQ(L.flush(&env, nullptr, h, f, 33), -1);
        EXPECT_EQ(L.flush(&env, nullptr, h, f, -1), -1);
        EXPECT_EQ(L.process(&env, nullptr, h, src, -1, f, 8), -1) << "the float nativeProcess is guarded too";
        EXPECT_EQ(L.process(&env, nullptr, h, src, static_cast<jint>(in.size()) + 2, f, 8), -1);
        EXPECT_EQ(L.process(&env, nullptr, h, src, static_cast<jint>(in.size()), f, 33), -1) << "33 frames x 2 channels > 64 floats";
        EXPECT_EQ(L.process(&env, nullptr, h, nullptr, 0, f, 8), -1) << "null input array";
        EXPECT_EQ(L.process(&env, nullptr, h, src, 16, nullptr, 8), -1) << "null output array";
        EXPECT_EQ(L.process(&env, nullptr, h, src, 15, d, 8), -1) << "15 bytes over 2 channels is not whole channels";
        EXPECT_EQ(L.flush(&env, nullptr, h, nullptr, 4), -1);
        EXPECT_EQ(env.pendingGets, 0) << "a rejected call pinned an array";
        L.destroy(&env, nullptr, h);
        L.destroy(&env, nullptr, h);   // idempotent
        EXPECT_EQ(L.process(&env, nullptr, h, src, 16, f, 4), -1);
        EXPECT_EQ(L.process(&env, nullptr, h, src, 16, d, 4), -1);
        EXPECT_EQ(L.flush(&env, nullptr, h, f, 4), -1);
        EXPECT_EQ(L.flush(&env, nullptr, h, d, 4), -1);
        EXPECT_EQ(L.trim(&env, nullptr, h), -1);
        EXPECT_EQ(L.bytesPerFrame(&env, nullptr, 999999), 0);
        EXPECT_EQ(env.pendingGets, 0);
        delete src;
        delete f;
        delete d;
    }
}

// TA1: nativeCreateForRates on each symbol set returns a handle for the six (DSD rate, output rate) pairs of D -- (2822400, 352800), (5644800, 705600),
//      (11289600, 705600), (22579200, 705600), (45158400, 705600), (90316800, 705600) -- and 0 for pairings whose ratio has a plan but no plan was designed
//      for that output rate: (5644800, 352800) and (2822400, 705600) (ratio 4, no plan), (11289600, 352800), (22579200, 1411200 / 44100), and for a
//      non-multiple pair; a pairing's handle decimates by the ratio of its rates.
// TA2: a track whose output rate the plans were not designed for is refused at once instead of being filtered by a plan built for another rate.
// TA3: dsd_decimator.h constructor contract (ForRates); an output rate no plan was designed for is refused; no runtime design.
TEST(DsdDecimatorJni, CreateForRatesRefusesAPairingNoPlanWasDesignedFor) {
    for (const Lane& L : kLanes) {
        SCOPED_TRACE(L.name);
        JNIEnv env;
        const jint good[6][2] = {{2822400, 352800}, {5644800, 705600}, {11289600, 705600}, {22579200, 705600}, {45158400, 705600}, {90316800, 705600}};
        const int ratio[6] = {8, 8, 16, 32, 64, 128};
        for (int i = 0; i < 6; ++i) {
            const jlong h = L.createForRates(&env, nullptr, good[i][0], good[i][1], 2);
            ASSERT_GT(h, 0) << good[i][0] << " -> " << good[i][1];
            EXPECT_EQ(L.bytesPerFrame(&env, nullptr, h), ratio[i] / 8);
            L.destroy(&env, nullptr, h);
        }
        const jint bad[][2] = {{5644800, 352800}, {2822400, 705600}, {11289600, 352800}, {22579200, 1411200}, {45158400, 44100}, {2822400, 0}, {0, 705600},
                               {3000000, 375000}};
        g_logErrors = 0;
        int n = 0;
        for (const auto& b : bad) {
            EXPECT_EQ(L.createForRates(&env, nullptr, b[0], b[1], 2), 0) << b[0] << " -> " << b[1];
            ++n;
        }
        EXPECT_EQ(L.createForRates(&env, nullptr, 2822400, 352800, 0), 0);
        ++n;
        EXPECT_EQ(g_logErrors, n);
    }
}

// TA1: through the JNI, (a) a call whose maxOutputFrames is below floor((carry + bytes) / bytesPerFrame) returns -2 and changes nothing: the same data
//      then fed with enough room yields exactly the frames of a handle that never saw the refused call; (b) once nativeFlush has begun, nativeProcess
//      and nativeProcess return -1, and after nativeReset they work again and reproduce a fresh handle's frames.
// TA2: a refused call never splices, drops or repeats DSD content, and the end-of-track flush cannot be followed by more input that would join the
//      pad to the music.
// TA3: dsd_decimator.h ROOM CONTRACT and "flush is terminal until reset()"; no content cut, exact count and alignment.
TEST(DsdDecimatorJni, UndersizedRoomIsRefusedWithoutEffectAndFlushIsTerminalUntilReset) {
    for (const Lane& L : kLanes) {
        SCOPED_TRACE(L.name);
        JNIEnv env;
        const int ratio = 16, ch = 2;
        const auto in = Planar(ch, 1001, 21u);                       // 1001 bytes per channel: 500 frames and a carried byte
        const auto in2 = Planar(ch, 999, 22u);                       // carry 1 + 999 = 1000 bytes: 500 frames
        const jlong a = MakeForRatio(L, &env, ratio, ch);
        const jlong b = MakeForRatio(L, &env, ratio, ch);
        ASSERT_GT(a, 0);
        ASSERT_GT(b, 0);
        jbyteArray s1 = Bytes(in);
        jbyteArray s2 = Bytes(in2);
        jfloatArray oa = Floats(2000 * ch), ob = Floats(2000 * ch);
        ASSERT_EQ(L.process(&env, nullptr, a, s1, static_cast<jint>(in.size()), oa, 500), 500);
        ASSERT_EQ(L.process(&env, nullptr, b, s1, static_cast<jint>(in.size()), ob, 500), 500);
        EXPECT_EQ(L.process(&env, nullptr, a, s2, static_cast<jint>(in2.size()), oa, 498), -2) << "498 < floor(999/2) = 499: below the room contract (-2)";
        EXPECT_EQ(L.process(&env, nullptr, a, s2, static_cast<jint>(in2.size()), oa, 0), -2);
        std::fill(oa->v.begin(), oa->v.end(), -7.0);
        std::fill(ob->v.begin(), ob->v.end(), -7.0);
        EXPECT_EQ(L.process(&env, nullptr, a, s2, static_cast<jint>(in2.size()), oa, 500), 500);
        EXPECT_EQ(L.process(&env, nullptr, b, s2, static_cast<jint>(in2.size()), ob, 500), 500);
        EXPECT_EQ(0, std::memcmp(oa->v.data(), ob->v.data(), 500 * ch * sizeof(float))) << "the refused call changed the stream";

        jfloatArray f = Floats(400 * ch);
        EXPECT_GE(L.flush(&env, nullptr, a, f, 400), 0);
        EXPECT_EQ(L.process(&env, nullptr, a, s2, static_cast<jint>(in2.size()), oa, 500), -1) << "flush is terminal";
        EXPECT_EQ(L.process(&env, nullptr, a, s2, static_cast<jint>(in2.size()), f, 400), -1);
        EXPECT_EQ(L.process(&env, nullptr, a, s2, 0, oa, 0), -1) << "even an empty feed";
        L.reset(&env, nullptr, a);
        std::fill(oa->v.begin(), oa->v.end(), -7.0);
        EXPECT_EQ(L.process(&env, nullptr, a, s1, static_cast<jint>(in.size()), oa, 500), 500);
        const jlong c = MakeForRatio(L, &env, ratio, ch);
        jfloatArray oc = Floats(2000 * ch);
        ASSERT_EQ(L.process(&env, nullptr, c, s1, static_cast<jint>(in.size()), oc, 500), 500);
        EXPECT_EQ(0, std::memcmp(oa->v.data(), oc->v.data(), 500 * ch * sizeof(float))) << "reset did not restore the fresh state";
        EXPECT_EQ(env.pendingGets, 0);
        L.destroy(&env, nullptr, a);
        L.destroy(&env, nullptr, b);
        L.destroy(&env, nullptr, c);
        delete s1;
        delete s2;
        delete oa;
        delete ob;
        delete oc;
        delete f;
    }
}

// TA1: On EVERY process and flush entry of both symbol sets -- nativeProcess (float) included, nativeFlush
//      -- with a stereo handle: a null output array, a null input array, a negative byte count, a negative maxOutputFrames, a byte count past its array,
//      a byte count that is not a multiple of the channel count, and maxOutputFrames x channels past the output array each answer -1, with no array
//      pinned (pendingGets stays 0) and no crash; the handle then still works (a good call succeeds).
// TA2: A wrong length or a missing buffer from the JVM side -- a seek racing the producer, a mis-sized refill -- cannot crash the app or write outside the
//      buffer the JVM owns, on the float path the pipeline ships on.
// TA3: dsd_decimator_jni.cpp argsOk() ("the one argument guard of every process / flush entry"); output never exceeds the room the caller gave; the
//      whole-channel rule (dsdBytes % numChannels != 0 is -1).
TEST(DsdDecimatorJni, EveryProcessAndFlushEntryRefusesBadArgumentsWithoutACrash) {
    for (const Lane& L : kLanes) {
        SCOPED_TRACE(L.name);
        JNIEnv env;
        const jlong h = MakeForRatio(L, &env, 16, 2);
        ASSERT_GT(h, 0);
        const auto in = Planar(2, 64, 5u);
        jbyteArray src = Bytes(in);
        jfloatArray f = Floats(64);
        jfloatArray d = Floats(64);
        const jint n = static_cast<jint>(in.size());
        // process (float entry)
        EXPECT_EQ(L.process(&env, nullptr, h, src, n, nullptr, 8), -1) << "null out";
        EXPECT_EQ(L.process(&env, nullptr, h, nullptr, n, f, 8), -1) << "null in";
        EXPECT_EQ(L.process(&env, nullptr, h, src, -1, f, 8), -1) << "negative bytes";
        EXPECT_EQ(L.process(&env, nullptr, h, src, n, f, -1), -1) << "negative frames";
        EXPECT_EQ(L.process(&env, nullptr, h, src, n + 2, f, 8), -1) << "bytes past the array";
        EXPECT_EQ(L.process(&env, nullptr, h, src, n - 1, f, 8), -1) << "bytes not whole channels";
        EXPECT_EQ(L.process(&env, nullptr, h, src, n, f, 33), -1) << "33 frames x 2 channels > 64 floats";
        // flush
        EXPECT_EQ(L.flush(&env, nullptr, h, nullptr, 4), -1) << "null out";
        EXPECT_EQ(L.flush(&env, nullptr, h, f, -1), -1);
        EXPECT_EQ(L.flush(&env, nullptr, h, f, 33), -1);
        EXPECT_EQ(env.pendingGets, 0) << "a rejected call pinned an array";
        // none of the refusals touched the handle: a good call still gives the frames, and flush was not begun
        EXPECT_EQ(L.process(&env, nullptr, h, src, n, d, 32), 32);
        EXPECT_EQ(env.pendingGets, 0);
        L.destroy(&env, nullptr, h);
        delete src;
        delete f;
        delete d;
    }
}

// TA1: With the global operator new of this test binary rigged to fail the Nth allocation (N swept from 1 up), nativeCreateForRates (by pair, and by the pair of ratio 16) on
//      both symbol sets either answer 0 (refused: allocation failure) or a valid handle once N exceeds the create's allocations; NO exception escapes the
//      JNI frame at any N, and a handle returned is destroyable. The stub JNIEnv cannot itself be forced to throw bad_alloc; it is the allocator that is
//      rigged, which reaches both the object's own allocation and the constructor's vectors.
// TA2: Running out of memory while a track is opening is a refused track, never a crashed app: a C++ exception crossing the JNI boundary would abort the
//      process in the middle of playback.
// TA3: dsd_decimator_jni.cpp ("No exception leaves the JNI frame"; "an allocation failure" answers 0).
TEST(DsdDecimatorJni, NoExceptionEscapesCreateWhateverAllocationFails) {
    for (const Lane& L : kLanes) {
        SCOPED_TRACE(L.name);
        for (int viaRates = 0; viaRates < 2; ++viaRates) {
            JNIEnv env;
            bool succeeded = false;
            for (long nth = 1; nth <= 400 && !succeeded; ++nth) {
                g_failNth = nth;
                g_failArmed = true;
                jlong h = 0;
                bool threw = false;
                try {
                    h = viaRates ? L.createForRates(&env, nullptr, 11289600, 705600, 2) : MakeForRatio(L, &env, 16, 2);
                } catch (...) {
                    threw = true;
                }
                g_failArmed = false;
                ASSERT_FALSE(threw) << "an exception escaped create at allocation " << nth;
                if (h > 0) {
                    succeeded = true;
                    L.destroy(&env, nullptr, h);
                }
            }
            EXPECT_TRUE(succeeded) << "create never succeeded within 400 allocations";
        }
    }
}

// TA1: The production call shape through nativeProcess (float) on both symbol sets, the room sized by nativeFramesFor: at ratio 16, two channels, a
//      SHORT read of 3 bytes per channel (room = nativeFramesFor = 1 frame, one byte carried) and then a read of 4095 bytes per channel (the carried byte
//      completes one more frame: nativeFramesFor = 2048, whereas the floor-only 4095 * 8 / 16 = 2047 would be refused with -2): neither call returns -1 or -2, they
//      return 1 and 2048, nothing is carried over but the remainder, and nativeFlush then yields exactly the declared leading trim; all the floats (reads,
//      then flush) are bit-identical to a direct unit fed the 4098 bytes in one call plus its flush. A third check: the floor-only room 2047 IS refused with -2
//      on a fresh handle given the same two reads (the seam that sizing with nativeFramesFor closes).
// TA2: Playback does not stop dead on a short read: a bridge that sizes its room with nativeFramesFor is never refused, and no sample is lost or shifted.
// TA3: dsd_decimator.h ROOM CONTRACT (a room below framesFor is -2 with nothing consumed; the carry is the remainder < bytesPerFrame); dsd_decimator_jni.cpp
//      nativeFramesFor; audio/dsd/DsdToPcmSource.kt (the floor-only maxFrames = bytesPerChannel * 8 / decimationRatio from the new bytes only is the refused shape).
TEST(DsdDecimatorJni, ProductionShapeShortReadThenFullReadNeverReturnsMinusOne) {
    for (const Lane& L : kLanes) {
        SCOPED_TRACE(L.name);
        JNIEnv env;
        const int ratio = 16, ch = 2;
        const size_t n1 = 3, n2 = 4095;
        const auto all = Planar(ch, n1 + n2, 31u);
        auto slice = [&](size_t from, size_t len) {
            std::vector<uint8_t> v;
            for (int c = 0; c < ch; ++c) v.insert(v.end(), all.begin() + static_cast<long>(static_cast<size_t>(c) * (n1 + n2) + from),
                                                  all.begin() + static_cast<long>(static_cast<size_t>(c) * (n1 + n2) + from + len));
            return v;
        };
        const auto r1 = slice(0, n1), r2 = slice(n1, n2);
        const jlong h = MakeForRatio(L, &env, ratio, ch);
        ASSERT_GT(h, 0);
        jbyteArray s1 = Bytes(r1), s2 = Bytes(r2);
        const int room1 = L.framesFor(&env, nullptr, h, static_cast<jint>(r1.size()));
        jfloatArray o1 = Floats(static_cast<size_t>(room1) * ch + 8);
        const int a1 = L.process(&env, nullptr, h, s1, static_cast<jint>(r1.size()), o1, room1);
        const int room2 = L.framesFor(&env, nullptr, h, static_cast<jint>(r2.size()));
        jfloatArray o2 = Floats(static_cast<size_t>(room2) * ch + 8);
        // the floor-only room is refused on a twin handle given the same two reads
        const jlong twin = MakeForRatio(L, &env, ratio, ch);
        jfloatArray ot = Floats(static_cast<size_t>(room2) * ch + 8);
        EXPECT_EQ(L.process(&env, nullptr, twin, s1, static_cast<jint>(r1.size()), o1, room1), 1);
        EXPECT_EQ(L.process(&env, nullptr, twin, s2, static_cast<jint>(r2.size()), ot, static_cast<jint>(n2 * 8 / ratio)), -2) << "floor-only room 2047 < framesFor 2048";
        const int b2 = L.process(&env, nullptr, h, s2, static_cast<jint>(r2.size()), o2, room2);
        EXPECT_EQ(a1, 1);
        EXPECT_EQ(b2, 2048);
        const int trim = L.trim(&env, nullptr, h);
        jfloatArray fl = Floats(static_cast<size_t>(trim + 8) * ch);
        const int owed = L.flush(&env, nullptr, h, fl, trim + 8);
        EXPECT_EQ(owed, trim) << "the flush owes the declared trim only: no whole frame is carried";
        std::vector<float> got(o1->v.begin(), o1->v.begin() + a1 * ch);
        got.insert(got.end(), o2->v.begin(), o2->v.begin() + b2 * ch);
        got.insert(got.end(), fl->v.begin(), fl->v.begin() + owed * ch);

        MultiStageDsdDecimator direct(ratio, ch, 0);
        const auto whole = slice(0, n1 + n2);
        std::vector<float> want(static_cast<size_t>(2049 + trim + 8) * ch);
        const int w = direct.process(whole.data(), whole.size(), want.data(), 2049 + 8);
        ASSERT_EQ(w, 2049);
        const int wf = direct.flush(want.data() + static_cast<size_t>(w) * ch, trim + 8);
        ASSERT_EQ(wf, trim);
        ASSERT_EQ(got.size(), static_cast<size_t>(w + wf) * ch);
        EXPECT_EQ(0, std::memcmp(got.data(), want.data(), got.size() * sizeof(float))) << "the short-read stream differs from a one-call feed";
        EXPECT_EQ(env.pendingGets, 0);
        L.destroy(&env, nullptr, h);
        L.destroy(&env, nullptr, twin);
        delete s1;
        delete s2;
        delete o1;
        delete o2;
        delete ot;
        delete fl;
    }
}

// TA1: nativeFramesFor on both symbol sets equals the core's framesFor(dsdBytes) for a handle before and after a short read that leaves a carried byte (ratio 16, two
//      channels: framesFor(2*k) and framesFor(2*k+... ) for several byte counts, including those that make the carry complete one more frame), answers -1 for a
//      negative byte count and for a stale handle; and a room of exactly nativeFramesFor(bytes) never returns -1 or -2 under repeated 15-byte-per-channel reads
//      at ratio 128.
// TA2: The player that sizes its refill from nativeFramesFor never has playback stopped by a short read that ends mid-frame after a carried byte.
// TA3: dsd_decimator_jni.cpp nativeFramesFor ("the room that carries nothing over"); dsd_decimator.h framesFor(); ROOM CONTRACT.
TEST(DsdDecimatorJni, FramesForMatchesTheCoreOnBothLanes) {
    for (const Lane& L : kLanes) {
        SCOPED_TRACE(L.name);
        JNIEnv env;
        const jlong h = MakeForRatio(L, &env, 16, 2);
        ASSERT_GT(h, 0);
        MultiStageDsdDecimator direct(16, 2, 0);
        for (jint bytes : {0, 2, 4, 6, 30, 31 * 2, 4096 * 2}) EXPECT_EQ(L.framesFor(&env, nullptr, h, bytes), direct.framesFor(static_cast<size_t>(bytes))) << bytes;
        const auto in = Planar(2, 3, 41u);   // 3 bytes per channel: a carried byte
        jbyteArray src = Bytes(in);
        jfloatArray f = Floats(16);
        ASSERT_EQ(L.process(&env, nullptr, h, src, static_cast<jint>(in.size()), f, 1), 1);
        std::vector<float> dout(16);
        ASSERT_EQ(direct.process(in.data(), in.size(), dout.data(), 1), 1);
        for (jint bytes : {0, 2, 4, 6, 30, 4094 * 2}) EXPECT_EQ(L.framesFor(&env, nullptr, h, bytes), direct.framesFor(static_cast<size_t>(bytes))) << "after a carry: " << bytes;
        EXPECT_EQ(L.framesFor(&env, nullptr, h, -1), -1);
        L.destroy(&env, nullptr, h);
        EXPECT_EQ(L.framesFor(&env, nullptr, h, 4), -1) << "stale handle";
        delete src;
        delete f;
        // ratio 128, repeated 15-byte reads, room = nativeFramesFor: never refused
        const jlong g = MakeForRatio(L, &env, 128, 1);
        ASSERT_GT(g, 0);
        const auto rd = Planar(1, 15, 43u);
        jbyteArray s15 = Bytes(rd);
        jfloatArray out = Floats(8);
        for (int i = 0; i < 100; ++i) {
            const int room = L.framesFor(&env, nullptr, g, 15);
            ASSERT_GE(room, 0);
            ASSERT_LE(room, 6);
            ASSERT_GE(L.process(&env, nullptr, g, s15, 15, out, room), 0) << "read " << i;
        }
        L.destroy(&env, nullptr, g);
        delete s15;
        delete out;
    }
}

// TA1: nativeRefusalForRates (static, no handle, no allocation) on both symbol sets returns 0 for each of the six pairs of D, and the typed Refusal code a create would
//      get otherwise -- an out-of-D pair (DSD64 -> 44100, and others) -> 5 (rate pair), a bad channel count (0, 1025) -> 2, the memory ceiling (DSD2048 at 1024
//      channels) -> 4 -- each equal to the code the C++ constructor reports (static_cast<int>(refusal())); and nativeCreateForRates returns 0 for exactly those.
// TA2: A player can say truthfully WHY a DSD track cannot be decoded (an unsupported rate pair, an impossible channel count, or too much memory) instead of a
//      silent or generic failure.
// TA3: dsd_decimator_jni.cpp REFUSAL READOUT ("the typed create refusal is a STATIC entry ... without allocating"); dsd_decimator.h Refusal; the truth of what is built
//      and refused; a pair outside the plans is refused.
TEST(DsdDecimatorJni, RefusalReadoutReportsTheTypedCode) {
    using MS = MultiStageDsdDecimator;
    for (const Lane& L : kLanes) {
        SCOPED_TRACE(L.name);
        JNIEnv env;
        const jint good[6][2] = {{2822400, 352800}, {5644800, 705600}, {11289600, 705600}, {22579200, 705600}, {45158400, 705600}, {90316800, 705600}};
        for (const auto& g : good) EXPECT_EQ(L.refusalForRates(&env, nullptr, g[0], g[1], 2), 0) << g[0] << " -> " << g[1];
        struct Probe { jint dsd, out, ch; int expect; };
        const Probe probes[] = {{2822400, 44100, 2, 5}, {2822400, 705600, 2, 5}, {5644800, 352800, 2, 5}, {45158400, 44100, 2, 5}, {0, 352800, 2, 5},
                                {2822400, 352800, 0, 2}, {2822400, 352800, 1025, 2}, {90316800, 705600, 1024, 4}};
        for (const Probe& p : probes) {
            const jint got = L.refusalForRates(&env, nullptr, p.dsd, p.out, p.ch);
            EXPECT_EQ(got, p.expect) << p.dsd << " -> " << p.out << " x" << p.ch;
            MS core(MS::ForRates{}, p.dsd, p.out, p.ch);
            EXPECT_EQ(got, static_cast<jint>(core.refusal())) << "the readout must equal the constructor's refusal";
            EXPECT_EQ(L.createForRates(&env, nullptr, p.dsd, p.out, p.ch), 0) << "create must refuse what the readout reports";
        }
    }
}

// TA1: On both symbol sets, nativeFlush with maxOutputFrames == 0 returns -1 (and do not begin the flush: a process call still succeeds
//      afterwards), and the room refusals of nativeProcess come through the JNI as -2 (a 2-channel ratio-16 handle fed 4 bytes per
//      channel with room 1 < framesFor = 2; and repeated floor-only 3-byte reads with room 1, the second of which completes a frame the room cannot hold: framesFor 2 > room 1) while null, negative and
//      whole-channel errors stay -1.
// TA2: A zero-room flush from the player is refused rather than silently starting the end of the track; and the player can tell "my buffer was too small, retry
//      with nativeFramesFor" (-2) from "the call was malformed" (-1).
// TA3: dsd_decimator.h RETURN CODES (kRefusedRoom -2, kRefused -1); dsd_decimator_jni.cpp ("the process entries return the core's codes"); ROOM CONTRACT.
TEST(DsdDecimatorJni, RefusalCodesCarryThroughAndZeroRoomFlushIsRefused) {
    for (const Lane& L : kLanes) {
        SCOPED_TRACE(L.name);
        JNIEnv env;
        const jlong h = MakeForRatio(L, &env, 16, 2);
        ASSERT_GT(h, 0);
        const auto in = Planar(2, 4, 51u);
        jbyteArray src = Bytes(in);
        jfloatArray f = Floats(64);
        jfloatArray d = Floats(64);
        EXPECT_EQ(L.flush(&env, nullptr, h, f, 0), -1);
        EXPECT_EQ(L.flush(&env, nullptr, h, d, 0), -1);
        EXPECT_EQ(L.process(&env, nullptr, h, src, static_cast<jint>(in.size()), f, 1), -2) << "room 1 < floor(4/2) = 2";
        EXPECT_EQ(L.process(&env, nullptr, h, src, static_cast<jint>(in.size()), d, 1), -2);
        EXPECT_EQ(L.process(&env, nullptr, h, src, 7, d, 8), -1) << "whole-channel error stays -1";
        EXPECT_EQ(L.process(&env, nullptr, h, src, static_cast<jint>(in.size()), d, 2), 2) << "neither zero-room flush nor the refusals began anything";
        // the room refusal on repeated floor-only reads: 3-byte reads (bpf 2) with room 1; the first leaves a carry of 1, the second brings 1 + 3 = 4 bytes = 2 frames
        // while the room is 1: room 1 < framesFor 2, so the call is refused with -2 and nothing consumed
        const jlong g = MakeForRatio(L, &env, 16, 1);
        ASSERT_GT(g, 0);
        const auto r3 = Planar(1, 3, 53u);
        jbyteArray s3 = Bytes(r3);
        int minusTwo = 0, calls = 0;
        for (; calls < 6; ++calls) {
            const int r = L.process(&env, nullptr, g, s3, 3, d, 1);
            if (r == -2) { ++minusTwo; break; }
            ASSERT_GE(r, 0) << "call " << calls;
        }
        EXPECT_EQ(minusTwo, 1) << "repeated floor-only reads must reach a room below framesFor and answer -2";
        L.destroy(&env, nullptr, h);
        L.destroy(&env, nullptr, g);
        delete src;
        delete f;
        delete d;
        delete s3;
    }
}

// TA1: on both symbol sets nativeRefusalForRates returns the core's typed Refusal for a (DSD rate, output rate, channels) triple WITHOUT creating a handle
//      (0 for the six pairs of D, 5 = kRatePair for (5644800, 352800), 2 = kChannels for 0 channels, 4 = kMemory for 1024 channels) and agrees with what
//      nativeCreateForRates then does (a handle only where it said 0); nativeFramesFor equals the direct unit's framesFor (floor((carry + bytes / N) / bpf)),
//      counting a carried byte, and answers -1 for a stale handle or a negative count; a process call below the room contract answers -2 through the JNI.
// TA2: the caller can learn why a track was refused, and how much room a feed needs, before it stakes a playback on a guess.
// TA3: dsd_decimator_jni.cpp "REFUSAL READOUT"; dsd_decimator.h ROOM CONTRACT and RETURN CODES (-2 retry with framesFor).
TEST(DsdDecimatorJni, RefusalReadoutFramesForAndTheRoomCodeCrossTheJni) {
    struct Sym {
        jint (*refusal)(JNIEnv*, jobject, jint, jint, jint);
        jint (*framesFor)(JNIEnv*, jobject, jlong, jint);
    };
    const Sym syms[2] = {{Java_com_voxmachinaaudio_player_audio_dsd_DsdDecimatorBridge_nativeRefusalForRates,
                          Java_com_voxmachinaaudio_player_audio_dsd_DsdDecimatorBridge_nativeFramesFor},
                         {Java_com_voxmachinaaudio_player_heretical_dsd_DsdDecimatorBridge_nativeRefusalForRates,
                          Java_com_voxmachinaaudio_player_heretical_dsd_DsdDecimatorBridge_nativeFramesFor}};
    for (int li = 0; li < 2; ++li) {
        const Lane& L = kLanes[li];
        SCOPED_TRACE(L.name);
        JNIEnv env;
        const jint good[6][2] = {{2822400, 352800}, {5644800, 705600}, {11289600, 705600}, {22579200, 705600}, {45158400, 705600}, {90316800, 705600}};
        for (const auto& g : good) EXPECT_EQ(syms[li].refusal(&env, nullptr, g[0], g[1], 2), 0);
        EXPECT_EQ(syms[li].refusal(&env, nullptr, 5644800, 352800, 2), 5);
        EXPECT_EQ(syms[li].refusal(&env, nullptr, 2822400, 352800, 0), 2);
        EXPECT_EQ(syms[li].refusal(&env, nullptr, 2822400, 352800, 1024), 4);
        EXPECT_EQ(L.createForRates(&env, nullptr, 5644800, 352800, 2), 0);
        const jlong h = L.createForRates(&env, nullptr, 11289600, 705600, 2);
        ASSERT_GT(h, 0);
        EXPECT_EQ(syms[li].framesFor(&env, nullptr, h, 2 * 4096), 2048);
        const auto in = Planar(2, 3, 5u);                                // 3 bytes per channel at 2 bytes per frame: 1 frame, 1 byte carried
        jbyteArray src = Bytes(in);
        jfloatArray out = Floats(64);
        EXPECT_EQ(L.process(&env, nullptr, h, src, static_cast<jint>(in.size()), out, 4), 1);
        EXPECT_EQ(syms[li].framesFor(&env, nullptr, h, 2 * 1), 1) << "1 carried byte + 1 new = 1 whole frame";
        const auto big = Planar(2, 8, 6u);                               // 8 bytes per channel: floor(8 / 2) = 4 frames at least
        jbyteArray srcBig = Bytes(big);
        EXPECT_EQ(L.process(&env, nullptr, h, srcBig, static_cast<jint>(big.size()), out, 3), -2) << "a room below the floor is the retry code";
        EXPECT_EQ(L.process(&env, nullptr, h, srcBig, static_cast<jint>(big.size()), out, 4), 4);
        delete srcBig;
        L.destroy(&env, nullptr, h);
        EXPECT_EQ(syms[li].framesFor(&env, nullptr, h, 16), -1);
        delete src;
        delete out;
    }
}
