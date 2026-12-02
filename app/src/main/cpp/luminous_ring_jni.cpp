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
 * luminous_ring_jni.cpp -- JNI bridges of the Luminous ring.
 *
 * Two Kotlin classes, one native core (the convolver bridge's dual-package pattern):
 *   - com.voxmachinaaudio.player.audio.NativeLuminousBridge            (the READER: copySince)
 *   - com.voxmachinaaudio.player.heretical.native.NativeLuminousBridge (the heretical PRODUCER: the
 *     AudioTrack pacing thread's tap; the AAudio tap lives inside aaudio_sink.cpp and needs no JNI)
 *
 * The reader's copySince is the seqlock read in C++ with a copy-out into a Kotlin-owned direct buffer (Kotlin
 * has no acquire semantics on a ByteBuffer at minSdk 29). Nothing here allocates on a hot path.
 *
 * JNI crash firewall (mirrors aaudio_sink_jni.cpp): every entry point catches std::exception and `...`.
 * No exception crosses the boundary; a producer-side fault reports failure so Kotlin kills only the display tap,
 * never playback.
 */
#include <jni.h>

#include <new>        // std::nothrow
#include <stdexcept>

#include "handle_registry.h"
#include "luminous_ring.h"

using voxmachina::HandleRegistry;
using voxmachina::luminous::MonotonicNowNs;
using voxmachina::luminous::PresentationKind;
using voxmachina::luminous::Producer;
using voxmachina::luminous::Ring;
using voxmachina::luminous::SampleKind;
using voxmachina::luminous::TapFormat;

namespace {

HandleRegistry<Producer>& ProducerRegistry() {
    static HandleRegistry<Producer> instance;
    return instance;
}

jint copySince_impl(JNIEnv* env, jlong seq, jobject buffer) {
    if (buffer == nullptr) return -1;
    void* dst = env->GetDirectBufferAddress(buffer);
    const jlong cap = env->GetDirectBufferCapacity(buffer);
    if (dst == nullptr || cap < 0) return -1;
    return Ring::Global().CopySince(static_cast<uint64_t>(seq), dst, static_cast<size_t>(cap), MonotonicNowNs());
}

jlong producerOpen_impl(jint route, jint sampleRateHz, jint channelCount, jint kind, jint depthBits,
                        jboolean msbJustified, jint originDepthBits) {
    TapFormat fmt;
    fmt.route = static_cast<uint8_t>(route);
    fmt.kind = static_cast<SampleKind>(kind);
    fmt.depthBits = static_cast<uint8_t>(depthBits);
    fmt.originDepthBits = static_cast<uint8_t>(originDepthBits < 0 || originDepthBits > 32 ? 0 : originDepthBits);
    fmt.msbJustified = msbJustified == JNI_TRUE;
    fmt.channels = static_cast<uint8_t>(channelCount < 1 ? 1 : (channelCount > 255 ? 255 : channelCount));
    fmt.sampleRate = sampleRateHz > 0 ? static_cast<uint32_t>(sampleRateHz) : 0u;
    auto* producer = new (std::nothrow) Producer(Ring::Global());
    if (producer == nullptr) return 0;
    if (!producer->Open(fmt)) {
        delete producer;
        return 0;
    }
    return static_cast<jlong>(ProducerRegistry().Register(producer));
}

void producerClose_impl(jlong handle) {
    ProducerRegistry().Destroy(static_cast<int64_t>(handle));  // ~Producer releases the token
}

/**
 * Returns whether the ring is armed (a reader holds the lease): the caller may skip its own work when false.
 * Not under the real-time guarantee: see luminous_ring.h I3 (this bridge, and tapBytes_impl, take locks and a critical region).
 */
jboolean tapFloats_impl(JNIEnv* env, jlong handle, jfloatArray buf, jint offsetFloats, jint frames,
                        jlong cursorFrames) {
    if (buf == nullptr || frames <= 0 || offsetFloats < 0) return JNI_FALSE;
    auto guard = ProducerRegistry().Acquire(static_cast<int64_t>(handle));
    Producer* p = guard.get();
    if (p == nullptr || !p->WantsTap()) return JNI_FALSE;      // disarmed: do not even pin the array
    const jlong needed = static_cast<jlong>(offsetFloats) +
                         static_cast<jlong>(frames) * static_cast<jlong>(p->format().channels);
    if (needed > env->GetArrayLength(buf)) return JNI_TRUE;
    void* raw = env->GetPrimitiveArrayCritical(buf, nullptr);
    if (raw == nullptr) return JNI_TRUE;
    p->Tap(static_cast<const float*>(raw) + offsetFloats, frames, static_cast<int64_t>(cursorFrames));
    env->ReleasePrimitiveArrayCritical(buf, raw, JNI_ABORT);   // read-only (I2)
    return p->WantsTap() ? JNI_TRUE : JNI_FALSE;
}

jboolean tapBytes_impl(JNIEnv* env, jlong handle, jbyteArray buf, jint offsetBytes, jint frames,
                       jlong cursorFrames) {
    if (buf == nullptr || frames <= 0 || offsetBytes < 0) return JNI_FALSE;
    auto guard = ProducerRegistry().Acquire(static_cast<int64_t>(handle));
    Producer* p = guard.get();
    if (p == nullptr || !p->WantsTap()) return JNI_FALSE;
    const jlong needed = static_cast<jlong>(offsetBytes) +
                         static_cast<jlong>(frames) * static_cast<jlong>(p->format().containerBytes()) *
                             static_cast<jlong>(p->format().channels);
    if (needed > env->GetArrayLength(buf)) return JNI_TRUE;
    void* raw = env->GetPrimitiveArrayCritical(buf, nullptr);
    if (raw == nullptr) return JNI_TRUE;
    p->Tap(static_cast<const uint8_t*>(raw) + offsetBytes, frames, static_cast<int64_t>(cursorFrames));
    env->ReleasePrimitiveArrayCritical(buf, raw, JNI_ABORT);
    return p->WantsTap() ? JNI_TRUE : JNI_FALSE;
}

void bumpEpoch_impl(jlong handle) {
    auto guard = ProducerRegistry().Acquire(static_cast<int64_t>(handle));
    if (Producer* p = guard.get()) p->BumpEpoch();
}

/** Placement with the per-epoch latch (see Producer::PublishPlacement). Returns whether the ring is armed. */
jboolean publishPlacement_impl(jlong handle, jboolean haveTs, jlong tsFrame, jlong tsTimeNs,
                               jboolean haveFallback, jlong fallbackFrame, jboolean playing, jlong nowNs,
                               jlong writtenFrames, jlong playStartNs) {
    auto guard = ProducerRegistry().Acquire(static_cast<int64_t>(handle));
    Producer* p = guard.get();
    if (p == nullptr) return JNI_FALSE;
    Producer::PlacementSample s;
    s.haveTimestamp = haveTs == JNI_TRUE;
    s.tsFrame = static_cast<int64_t>(tsFrame);
    s.tsTimeNs = static_cast<int64_t>(tsTimeNs);
    s.haveFallback = haveFallback == JNI_TRUE;
    s.fallbackFrame = static_cast<int64_t>(fallbackFrame);
    p->PublishPlacement(s, playing == JNI_TRUE, static_cast<int64_t>(nowNs), static_cast<int64_t>(writtenFrames),
                        static_cast<int64_t>(playStartNs));
    return p->WantsTap() ? JNI_TRUE : JNI_FALSE;
}

/** Whether the ring is armed right now (one relaxed load); the caller skips timestamp reads when false. */
jboolean isArmed_impl(jlong handle) {
    auto guard = ProducerRegistry().Acquire(static_cast<int64_t>(handle));
    Producer* p = guard.get();
    return (p != nullptr && p->WantsTap()) ? JNI_TRUE : JNI_FALSE;
}

}  // namespace

// ============================================================
// Reader -- com.voxmachinaaudio.player.audio.NativeLuminousBridge
// ============================================================

extern "C" JNIEXPORT jint JNICALL
Java_com_voxmachinaaudio_player_audio_NativeLuminousBridge_nativeCopySince(
        JNIEnv* env, jobject, jlong seq, jobject buffer) {
    try {
        return copySince_impl(env, seq, buffer);
    } catch (const std::exception&) {
        return -1;
    } catch (...) {
        return -1;
    }
}

// ============================================================
// Heretical producer -- com.voxmachinaaudio.player.heretical.native.NativeLuminousBridge
// ============================================================

extern "C" JNIEXPORT jlong JNICALL
Java_com_voxmachinaaudio_player_heretical_native_NativeLuminousBridge_nativeProducerOpen(
        JNIEnv*, jobject, jint route, jint sampleRateHz, jint channelCount, jint kind, jint depthBits,
        jboolean msbJustified, jint originDepthBits) {
    try {
        return producerOpen_impl(route, sampleRateHz, channelCount, kind, depthBits, msbJustified,
                                 originDepthBits);
    } catch (const std::exception&) {
        return 0;
    } catch (...) {
        return 0;
    }
}

extern "C" JNIEXPORT void JNICALL
Java_com_voxmachinaaudio_player_heretical_native_NativeLuminousBridge_nativeProducerClose(
        JNIEnv*, jobject, jlong handle) {
    try {
        producerClose_impl(handle);
    } catch (const std::exception&) {
    } catch (...) {
    }
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_voxmachinaaudio_player_heretical_native_NativeLuminousBridge_nativeTapFloats(
        JNIEnv* env, jobject, jlong handle, jfloatArray buf, jint offsetFloats, jint frames,
        jlong cursorFrames) {
    try {
        return tapFloats_impl(env, handle, buf, offsetFloats, frames, cursorFrames);
    } catch (const std::exception&) {
        return JNI_FALSE;
    } catch (...) {
        return JNI_FALSE;
    }
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_voxmachinaaudio_player_heretical_native_NativeLuminousBridge_nativeTapBytes(
        JNIEnv* env, jobject, jlong handle, jbyteArray buf, jint offsetBytes, jint frames,
        jlong cursorFrames) {
    try {
        return tapBytes_impl(env, handle, buf, offsetBytes, frames, cursorFrames);
    } catch (const std::exception&) {
        return JNI_FALSE;
    } catch (...) {
        return JNI_FALSE;
    }
}

extern "C" JNIEXPORT void JNICALL
Java_com_voxmachinaaudio_player_heretical_native_NativeLuminousBridge_nativeProducerBumpEpoch(
        JNIEnv*, jobject, jlong handle) {
    try {
        bumpEpoch_impl(handle);
    } catch (const std::exception&) {
    } catch (...) {
    }
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_voxmachinaaudio_player_heretical_native_NativeLuminousBridge_nativePublishPlacement(
        JNIEnv*, jobject, jlong handle, jboolean haveTs, jlong tsFrame, jlong tsTimeNs, jboolean haveFallback,
        jlong fallbackFrame, jboolean playing, jlong nowNs, jlong writtenFrames, jlong playStartNs) {
    try {
        return publishPlacement_impl(handle, haveTs, tsFrame, tsTimeNs, haveFallback, fallbackFrame, playing,
                                     nowNs, writtenFrames, playStartNs);
    } catch (const std::exception&) {
        return JNI_FALSE;
    } catch (...) {
        return JNI_FALSE;
    }
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_voxmachinaaudio_player_heretical_native_NativeLuminousBridge_nativeIsArmed(
        JNIEnv*, jobject, jlong handle) {
    try {
        return isArmed_impl(handle);
    } catch (const std::exception&) {
        return JNI_FALSE;
    } catch (...) {
        return JNI_FALSE;
    }
}
