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
 * aaudio_sink_jni.cpp — JNI bridge for the Penitent native AAudio sink.
 *
 * Convention: follows dsd_decimator_jni.cpp / resampler_jni.cpp exactly:
 *   - Static registry function returning HandleRegistry<AAudioSink>&.
 *   - Shared _impl() helpers for any dual-package entry points (none here,
 *     but the pattern is maintained for future parity).
 *   - JNIEXPORT signatures under extern "C".
 *   - HandleRegistry::Acquire returns RAII Guard; graceful nullptr on dead handle.
 *
 * Kotlin class: com.voxmachinaaudio.player.heretical.session.HereticalAAudioSink
 * JNI function names follow: Java_com_voxmachinaaudio_player_heretical_session_HereticalAAudioSink_native<Op>
 *
 * FIDELITY DISCLAIMER: this bridge does not claim bit-perfect delivery.
 * See aaudio_sink.h for the full doctrinal statement.
 */

#include "aaudio_sink.h"
#include "handle_registry.h"

#include <jni.h>
#include <android/log.h>
#include <stdexcept>   // std::exception — JNI crash firewall

#define TAG "AAudioSinkJNI"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO,  TAG, __VA_ARGS__)
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN,  TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, TAG, __VA_ARGS__)

using voxmachina::HandleRegistry;
using voxmachina::heretical::aaudio::AAudioSink;
using voxmachina::heretical::aaudio::WriteResult;

namespace {

/**
 * Per-translation-unit singleton registry for AAudioSink handles.
 * Thread-safe; idempotent concurrent Destroy (HandleRegistry contract).
 */
HandleRegistry<AAudioSink>& SinkRegistry() {
    static HandleRegistry<AAudioSink> instance;
    return instance;
}

// WriteResult int codes returned to Kotlin:
//   0 = Consumed, 1 = Closed, 2 = Reconnecting, 3 = Error
// These must match the Kotlin sealed-class ordinals.
static constexpr jint kWriteConsumed     = 0;
static constexpr jint kWriteClosed       = 1;
static constexpr jint kWriteReconnecting = 2;
static constexpr jint kWriteError        = 3;

static jint writeResultToJni(WriteResult r) noexcept {
    switch (r) {
        case WriteResult::Consumed:     return kWriteConsumed;
        case WriteResult::Closed:       return kWriteClosed;
        case WriteResult::Reconnecting: return kWriteReconnecting;
        case WriteResult::Error:        return kWriteError;
    }
    return kWriteError;
}

}  // namespace

// ============================================================
// JNI entry points
// Kotlin: com.voxmachinaaudio.player.heretical.session.HereticalAAudioSink
// ============================================================

extern "C" {

/**
 * nativeOpen(sampleRate: Int, format: Int, channelCount: Int, deviceId: Int, originDepthBits: Int): Long
 *
 * Constructs a new AAudioSink for the requested parameters and opens the AAudio
 * stream.  Returns a positive handle ID on success; 0 on failure.
 *
 * format codes (matching aaudio/AAudio.h constants passed from Kotlin):
 *   AAUDIO_FORMAT_PCM_I16 = 1, AAUDIO_FORMAT_PCM_FLOAT = 2,
 *   AAUDIO_FORMAT_PCM_I24_PACKED = 3, AAUDIO_FORMAT_PCM_I32 = 4.
 *
 * deviceId must be > 0 (charter.PE2: never pass 0/no-preference).
 */
JNIEXPORT jlong JNICALL
Java_com_voxmachinaaudio_player_heretical_session_HereticalAAudioSink_nativeOpen(
        JNIEnv* /* env */, jobject /* thiz */,
        jint sampleRate, jint format, jint channelCount, jint deviceId, jint originDepthBits) {

    if (deviceId <= 0) {
        LOGE("nativeOpen: deviceId=%d — Charter PE2 violation (must be > 0)", deviceId);
        return 0L;
    }
    if (channelCount <= 0) {
        LOGE("nativeOpen: channelCount=%d — invalid (must be > 0); bytesPerFrame_ would be 0",
             channelCount);
        return 0L;
    }

    auto* sink = new AAudioSink(
        static_cast<int32_t>(sampleRate),
        static_cast<aaudio_format_t>(format),
        static_cast<int32_t>(channelCount),
        static_cast<int32_t>(deviceId),
        static_cast<int32_t>(originDepthBits));

    aaudio_result_t result = sink->open();
    if (result != AAUDIO_OK) {
        LOGE("nativeOpen: sink->open() failed with %d", result);
        AAudioSink::setLastError(result);
        delete sink;
        return 0L;
    }

    int64_t id = SinkRegistry().Register(sink);
    LOGI("nativeOpen: handle=%lld sampleRate=%d format=%d channelCount=%d deviceId=%d",
         (long long)id, sampleRate, format, channelCount, deviceId);
    return static_cast<jlong>(id);
}

/**
 * nativeResetRouteCache(): void   [static — no handle]
 *
 * Clears the process-lifetime route-outcome cache that the sequenced petition consults (keyed on
 * (deviceId, sourceRate, sourceFormat)). The Kotlin side invokes it at the mid-session route-change /
 * session-boundary demotion path (swapSink lineage) so a stale 'Neither' or winning-mode entry for the
 * PRIOR route can never mis-route the next petition (the native last-seen-deviceId guard only catches
 * an id CHANGE; a swapped physical device behind the SAME id is the session boundary's to clear).
 *
 * Static: operates on the process-global cache, not any sink instance — bound to the companion
 * `external fun`, so it takes no handle.
 */
JNIEXPORT void JNICALL
Java_com_voxmachinaaudio_player_heretical_session_HereticalAAudioSink_00024Companion_nativeResetRouteCache(
        JNIEnv* /* env */, jobject /* thiz */) {
    AAudioSink::resetRouteCache();
    LOGI("nativeResetRouteCache: route-outcome cache cleared");
}

/**
 * nativeStart(handle: Long): Int
 * Returns AAUDIO_OK (0) on success; negative error code on failure.
 *
 * JNI crash firewall (scope: ctor-throw ONLY):
 * The watchdog std::thread CONSTRUCTOR in AAudioSink::start() can throw
 * std::system_error if pthread_create fails with EAGAIN (thread-resource
 * exhaustion).  Without a catch here that std::exception crosses the extern "C"
 * JNI boundary → std::terminate → SIGABRT.  We catch it and return an error code.
 *
 * This firewall does NOT — and structurally CANNOT — cover the move-assign-onto-
 * joinable crash mode: assigning a std::thread over
 * a still-joinable one calls std::terminate() DIRECTLY, not via an exception, so no
 * catch can intercept it.  That mode is prevented at the SOURCE by start()'s
 * reap-and-rearm: the prior watchdog is joined — made non-joinable — before the
 * move-assign, so the assignment is well-defined and never terminates.
 *
 * NO in-catch teardown: Kotlin start() failure already calls aaudioSink.close()
 * (the start-failure branch in HereticalSessionFactory.createForPenitent).  close()
 * joins the watchdog via its joinable() guard and requestStop+closes the ALREADY-STARTED
 * stream + frees ring/wake.  Adding teardown here would double-tear-down.
 */
JNIEXPORT jint JNICALL
Java_com_voxmachinaaudio_player_heretical_session_HereticalAAudioSink_nativeStart(
        JNIEnv* /* env */, jobject /* thiz */, jlong handle) {
    auto guard = SinkRegistry().Acquire(static_cast<int64_t>(handle));
    auto* sink = guard.get();
    if (!sink) {
        LOGE("nativeStart: invalid handle %lld", (long long)handle);
        return -1;
    }
    try {
        aaudio_result_t result = sink->start();
        if (result != AAUDIO_OK) {
            LOGE("nativeStart: start() failed with %d", result);
        }
        return static_cast<jint>(result);
    } catch (const std::exception& e) {
        // JNI crash firewall: std::system_error from watchdog thread ctor (pthread_create
        // EAGAIN) or any other std::exception from start() — must not cross extern "C" boundary.
        // Record the error so the Kotlin side can surface it; return -1 (non-AAUDIO_OK).
        LOGE("nativeStart: std::exception caught at JNI boundary — %s; returning error", e.what());
        AAudioSink::setLastError(-1);
        return -1;
    }
}

/**
 * nativePause(handle: Long): Int
 */
JNIEXPORT jint JNICALL
Java_com_voxmachinaaudio_player_heretical_session_HereticalAAudioSink_nativePause(
        JNIEnv* /* env */, jobject /* thiz */, jlong handle) {
    auto guard = SinkRegistry().Acquire(static_cast<int64_t>(handle));
    auto* sink = guard.get();
    if (!sink) {
        LOGE("nativePause: invalid handle %lld", (long long)handle);
        return -1;
    }
    return static_cast<jint>(sink->pause());
}

/**
 * nativeStop(handle: Long): Int
 */
JNIEXPORT jint JNICALL
Java_com_voxmachinaaudio_player_heretical_session_HereticalAAudioSink_nativeStop(
        JNIEnv* /* env */, jobject /* thiz */, jlong handle) {
    auto guard = SinkRegistry().Acquire(static_cast<int64_t>(handle));
    auto* sink = guard.get();
    if (!sink) {
        LOGE("nativeStop: invalid handle %lld", (long long)handle);
        return -1;
    }
    return static_cast<jint>(sink->stop());
}

/**
 * nativeClose(handle: Long)
 *
 * Closes the sink and removes it from the registry.  Idempotent — safe to call
 * multiple times on the same handle (HandleRegistry::Destroy is idempotent;
 * sink->close() is idempotent).
 *
 * Sequence: close() runs the full close sequence (wake pacing thread,
 * join watchdog, flush ring, stop+close AAudio stream); then Destroy() removes
 * the handle from the registry and deletes the sink object.
 */
JNIEXPORT void JNICALL
Java_com_voxmachinaaudio_player_heretical_session_HereticalAAudioSink_nativeClose(
        JNIEnv* /* env */, jobject /* thiz */, jlong handle) {
    // Acquire + close while holding the guard (prevents concurrent open on same handle).
    {
        auto guard = SinkRegistry().Acquire(static_cast<int64_t>(handle));
        auto* sink = guard.get();
        if (sink) {
            sink->close();
        }
        // Guard destructor releases entry mutex.
    }
    // Now erase from registry and delete.
    bool destroyed = SinkRegistry().Destroy(static_cast<int64_t>(handle));
    if (destroyed) {
        LOGI("nativeClose: handle=%lld destroyed", (long long)handle);
    }
}

/**
 * nativeWriteFloat(handle: Long, frames: FloatArray, offset: Int, count: Int): Int
 *
 * Writes `count` frames from frames[offset..] into the SPSC ring.
 * Blocks when ring is full (sem_wait / eventfd_read).
 * Returns WriteResult ordinal: 0=Consumed, 1=Closed, 2=Reconnecting, 3=Error.
 *
 * UNIT CONTRACT — `offset` is in FRAMES (frame-major, matching the frame-unit
 * ring API).  The pointer advances by offset * channelCount floats.
 * The native writeFloat() signature takes (const float* frames, int32_t frameCount)
 * where `frames` already points to the start of the slice — so the JNI bridge
 * multiplies by channelCount via pointer arithmetic on the float*.
 *
 * The caller MUST pass offset in FRAMES, not in floats or bytes.
 * Contrast with nativeWriteBytes where offset is in BYTES.
 */
JNIEXPORT jint JNICALL
Java_com_voxmachinaaudio_player_heretical_session_HereticalAAudioSink_nativeWriteFloat(
        JNIEnv* env, jobject /* thiz */,
        jlong handle, jfloatArray frames, jint offset, jint count) {
    auto guard = SinkRegistry().Acquire(static_cast<int64_t>(handle));
    auto* sink = guard.get();
    if (!sink) {
        LOGE("nativeWriteFloat: invalid handle %lld", (long long)handle);
        return kWriteError;
    }

    jfloat* data = env->GetFloatArrayElements(frames, nullptr);
    if (!data) {
        LOGE("nativeWriteFloat: GetFloatArrayElements returned null");
        return kWriteError;
    }

    // offset is in FRAMES (frame-major contract).
    // Each frame occupies channelCount floats in the interleaved array.
    // Advance data by offset * channelCount floats to reach frame[offset].
    const int32_t channelCount = sink->getChannelCount();
    WriteResult r = sink->writeFloat(
        data + static_cast<ptrdiff_t>(offset) * channelCount,
        static_cast<int32_t>(count));

    env->ReleaseFloatArrayElements(frames, data, JNI_ABORT);  // read-only
    return writeResultToJni(r);
}

/**
 * nativeWriteBytes(handle: Long, bytes: ByteArray, offset: Int, count: Int): Int
 *
 * Writes `count` bytes from bytes[offset..] into the SPSC ring.
 * Used for the writeFloat=false (integer / packed-byte) pacing-loop arm.
 * Returns WriteResult ordinal.
 *
 * UNIT CONTRACT — `offset` is in BYTES.  The native writeBytes() signature
 * takes (const uint8_t* bytes, int32_t byteCount); the pointer advance is
 * offset bytes directly.
 *
 * Contrast with nativeWriteFloat where offset is in FRAMES.
 * The caller MUST pass offset in BYTES for this method.
 */
JNIEXPORT jint JNICALL
Java_com_voxmachinaaudio_player_heretical_session_HereticalAAudioSink_nativeWriteBytes(
        JNIEnv* env, jobject /* thiz */,
        jlong handle, jbyteArray bytes, jint offset, jint count) {
    auto guard = SinkRegistry().Acquire(static_cast<int64_t>(handle));
    auto* sink = guard.get();
    if (!sink) {
        LOGE("nativeWriteBytes: invalid handle %lld", (long long)handle);
        return kWriteError;
    }

    jbyte* data = env->GetByteArrayElements(bytes, nullptr);
    if (!data) {
        LOGE("nativeWriteBytes: GetByteArrayElements returned null");
        return kWriteError;
    }

    // offset is in BYTES — advance the byte pointer directly.
    WriteResult r = sink->writeBytes(
        reinterpret_cast<const uint8_t*>(data + static_cast<ptrdiff_t>(offset)),
        static_cast<int32_t>(count));

    env->ReleaseByteArrayElements(bytes, data, JNI_ABORT);  // read-only
    return writeResultToJni(r);
}

// ============================================================
// Primitive getters — all return jlong / jint primitives.
// No boxing; zero GC pressure.
// ============================================================

/** nativeGetFramesRead(handle: Long): Long
 *  Returns AAudioStream_getFramesRead; negative on error/closed.
 */
JNIEXPORT jlong JNICALL
Java_com_voxmachinaaudio_player_heretical_session_HereticalAAudioSink_nativeGetFramesRead(
        JNIEnv* /* env */, jobject /* thiz */, jlong handle) {
    auto guard = SinkRegistry().Acquire(static_cast<int64_t>(handle));
    auto* sink = guard.get();
    if (!sink) return -1L;
    return static_cast<jlong>(sink->getFramesRead());
}

/** nativeGetFramesOffered(handle: Long): Long
 *  Returns framesOfferedToRing (monotonically increasing producer counter).
 */
JNIEXPORT jlong JNICALL
Java_com_voxmachinaaudio_player_heretical_session_HereticalAAudioSink_nativeGetFramesOffered(
        JNIEnv* /* env */, jobject /* thiz */, jlong handle) {
    auto guard = SinkRegistry().Acquire(static_cast<int64_t>(handle));
    auto* sink = guard.get();
    if (!sink) return 0L;
    return static_cast<jlong>(sink->getFramesOfferedToRing());
}

/** nativeGetFramesPerBurst(handle: Long): Int */
JNIEXPORT jint JNICALL
Java_com_voxmachinaaudio_player_heretical_session_HereticalAAudioSink_nativeGetFramesPerBurst(
        JNIEnv* /* env */, jobject /* thiz */, jlong handle) {
    auto guard = SinkRegistry().Acquire(static_cast<int64_t>(handle));
    auto* sink = guard.get();
    if (!sink) return 0;
    return static_cast<jint>(sink->getFramesPerBurst());
}

/** nativeGetSharingMode(handle: Long): Int
 *  AAUDIO_SHARING_MODE_EXCLUSIVE=0, AAUDIO_SHARING_MODE_SHARED=1 — matches NDK AAudio.h enum order.
 *  Dead/expired handle -> returns SHARED (1): the conservative fallback (never falsely claims EXCLUSIVE).
 */
JNIEXPORT jint JNICALL
Java_com_voxmachinaaudio_player_heretical_session_HereticalAAudioSink_nativeGetSharingMode(
        JNIEnv* /* env */, jobject /* thiz */, jlong handle) {
    auto guard = SinkRegistry().Acquire(static_cast<int64_t>(handle));
    auto* sink = guard.get();
    if (!sink) return AAUDIO_SHARING_MODE_SHARED;
    return static_cast<jint>(sink->getSharingMode());
}

/** nativeGetPerformanceMode(handle: Long): Int
 *  Realized performance mode. LOW_LATENCY=12, POWER_SAVING=11, NONE=10.
 *  ASSERTED-register signal only (see aaudio_sink.h) — NOT proof of mixer bypass.
 *  Returns AAUDIO_PERFORMANCE_MODE_NONE on invalid handle.
 */
JNIEXPORT jint JNICALL
Java_com_voxmachinaaudio_player_heretical_session_HereticalAAudioSink_nativeGetPerformanceMode(
        JNIEnv* /* env */, jobject /* thiz */, jlong handle) {
    auto guard = SinkRegistry().Acquire(static_cast<int64_t>(handle));
    auto* sink = guard.get();
    if (!sink) return AAUDIO_PERFORMANCE_MODE_NONE;
    return static_cast<jint>(sink->getPerformanceMode());
}

/** nativeGetFrameworkConversion(handle: Long): Int
 *  Framework-conversion disqualifier: 0=unknown(pre-API-34) 1=matched 2=diverged.
 *  Value 2 is a WITNESSED-NEGATIVE (framework converting → mixer in path). Returns 0 on invalid handle.
 */
JNIEXPORT jint JNICALL
Java_com_voxmachinaaudio_player_heretical_session_HereticalAAudioSink_nativeGetFrameworkConversion(
        JNIEnv* /* env */, jobject /* thiz */, jlong handle) {
    auto guard = SinkRegistry().Acquire(static_cast<int64_t>(handle));
    auto* sink = guard.get();
    if (!sink) return 0;
    return static_cast<jint>(sink->getFrameworkConversion());
}

/** nativeGetSynchronousOpenError(): Int
 *  Returns the thread_local same-thread error code (tls_lastError) set by the most recent
 *  synchronous native call on THIS thread — including a failed nativeOpen() that returned 0
 *  (handle gone). Handle-INDEPENDENT by design: the cross-thread member-atomic getter
 *  (nativeGetLastErrorCode) cannot reach the code after the sink is deleted on open failure.
 *  Ends the universal-INTERNAL collapse for hard
 *  native open failures by surfacing the real AAUDIO code to AAudioRefusalReason.Other(code).
 */
JNIEXPORT jint JNICALL
Java_com_voxmachinaaudio_player_heretical_session_HereticalAAudioSink_nativeGetSynchronousOpenError(
        JNIEnv* /* env */, jobject /* thiz */) {
    return static_cast<jint>(AAudioSink::getLastError());
}

/** nativeGetLastDeclinedRealizedRate(): Int
 *
 * Handle-INDEPENDENT TLS getter.
 *
 * Returns the realized sample rate of the LAST mode that was declined by the native
 * per-mode rate gate (realizedSampleRate_ != requestedSampleRate_) during the most
 * recent nativeOpen() call on THIS thread.
 *
 *   0  = no rate-miss occurred (hard open/builder failure, or every miss was on FORMAT
 *        rather than rate) — Kotlin must fall back to CODEC_FALLBACK_SAMPLE_RATE_HZ.
 *   >0 = the realized sample rate; non-zero IS the "RATE_NOT_HONORED" flag.  Kotlin maps
 *        it to AAudioRefusalReason.RATE_NOT_HONORED + discoveredRealizedRateHz.
 *
 * Handle-INDEPENDENT rationale (mirrors nativeGetSynchronousOpenError):
 * On a total-miss the AAudioSink is deleted and the handle is 0 before Kotlin reads back.
 * A handle-keyed SinkRegistry().Acquire(0) returns nullptr → getter returns 0 → the rate
 * vanishes → blind CODEC_FALLBACK, which is exactly what the rate gate must avoid.  TLS survives
 * the sink deletion on the same thread.
 *
 * The TLS slot is reset to 0 at the NEXT open() entry — it is valid to read it once,
 * immediately after nativeOpen() returns 0.
 */
JNIEXPORT jint JNICALL
Java_com_voxmachinaaudio_player_heretical_session_HereticalAAudioSink_nativeGetLastDeclinedRealizedRate(
        JNIEnv* /* env */, jobject /* thiz */) {
    return static_cast<jint>(voxmachina::heretical::aaudio::AAudioSink::getLastDeclinedRealizedRate());
}

/** nativeGetSampleRate(handle: Long): Int */
JNIEXPORT jint JNICALL
Java_com_voxmachinaaudio_player_heretical_session_HereticalAAudioSink_nativeGetSampleRate(
        JNIEnv* /* env */, jobject /* thiz */, jlong handle) {
    auto guard = SinkRegistry().Acquire(static_cast<int64_t>(handle));
    auto* sink = guard.get();
    if (!sink) return 0;
    return static_cast<jint>(sink->getSampleRate());
}

/** nativeGetFormat(handle: Long): Int */
JNIEXPORT jint JNICALL
Java_com_voxmachinaaudio_player_heretical_session_HereticalAAudioSink_nativeGetFormat(
        JNIEnv* /* env */, jobject /* thiz */, jlong handle) {
    auto guard = SinkRegistry().Acquire(static_cast<int64_t>(handle));
    auto* sink = guard.get();
    if (!sink) return AAUDIO_FORMAT_INVALID;
    return static_cast<jint>(sink->getFormat());
}

/** nativeGetHardwareSampleRate(handle: Long): Int
 *  The hardware-endpoint rate (API 34+; 0 = unknown /
 *  pre-34). A REPORTED lower-layer witness. Returns 0 on invalid handle. */
JNIEXPORT jint JNICALL
Java_com_voxmachinaaudio_player_heretical_session_HereticalAAudioSink_nativeGetHardwareSampleRate(
        JNIEnv* /* env */, jobject /* thiz */, jlong handle) {
    auto guard = SinkRegistry().Acquire(static_cast<int64_t>(handle));
    auto* sink = guard.get();
    if (!sink) return 0;
    return static_cast<jint>(sink->getHardwareSampleRate());
}

/** nativeGetHardwareFormat(handle: Long): Int
 *  The hardware-endpoint format as a RAW aaudio_format_t
 *  (API 34+; 0 = unknown / pre-34) — translated to AudioFormat ENCODING_* once in Kotlin. Returns 0
 *  on invalid handle. */
JNIEXPORT jint JNICALL
Java_com_voxmachinaaudio_player_heretical_session_HereticalAAudioSink_nativeGetHardwareFormat(
        JNIEnv* /* env */, jobject /* thiz */, jlong handle) {
    auto guard = SinkRegistry().Acquire(static_cast<int64_t>(handle));
    auto* sink = guard.get();
    if (!sink) return 0;
    return static_cast<jint>(sink->getHardwareFormat());
}

/**
 * nativeDrainToEmpty(handle: Long, timeoutMs: Int): Unit
 *
 * Blocks until the SPSC ring is empty (EXCLUSIVE tier)
 * or getFramesRead() >= framesOfferedToRing_ (SHARED tier), OR timeoutMs elapses.
 *
 * MUST be called ONLY on genuine EOF and ONLY after the producer pacing loop has stopped
 * writing (framesOfferedToRing_ is frozen).  Do NOT call on user-stop, seek, or abort
 * (exit classifier in the Kotlin pacing layer owns this gate).
 *
 * The recommended timeoutMs value is AAudioSink::kEofDrainTimeoutMs (300 ms).
 */
JNIEXPORT void JNICALL
Java_com_voxmachinaaudio_player_heretical_session_HereticalAAudioSink_nativeDrainToEmpty(
        JNIEnv* /* env */, jobject /* thiz */, jlong handle, jint timeoutMs) {
    auto guard = SinkRegistry().Acquire(static_cast<int64_t>(handle));
    auto* sink = guard.get();
    if (!sink) {
        LOGW("nativeDrainToEmpty: invalid handle %lld — no-op", (long long)handle);
        return;
    }
    sink->drainToEmpty(static_cast<int32_t>(timeoutMs));
}

/**
 * nativeGetDrainZeroFillCount(handle: Long): Long
 *
 * Returns the count of data-callback zero-fills that occurred during deliberate
 * EOF drain (draining_==true).  Distinct from nativeGetZeroFillCount (starvation events).
 */
JNIEXPORT jlong JNICALL
Java_com_voxmachinaaudio_player_heretical_session_HereticalAAudioSink_nativeGetDrainZeroFillCount(
        JNIEnv* /* env */, jobject /* thiz */, jlong handle) {
    auto guard = SinkRegistry().Acquire(static_cast<int64_t>(handle));
    auto* sink = guard.get();
    if (!sink) return 0L;
    return static_cast<jlong>(sink->getDrainZeroFillCount());
}

/** nativeGetZeroFillCount(handle: Long): Long */
JNIEXPORT jlong JNICALL
Java_com_voxmachinaaudio_player_heretical_session_HereticalAAudioSink_nativeGetZeroFillCount(
        JNIEnv* /* env */, jobject /* thiz */, jlong handle) {
    auto guard = SinkRegistry().Acquire(static_cast<int64_t>(handle));
    auto* sink = guard.get();
    if (!sink) return 0L;
    return static_cast<jlong>(sink->getZeroFillCount());
}

/** nativeIsWatchdogTripped(handle: Long): Boolean */
JNIEXPORT jboolean JNICALL
Java_com_voxmachinaaudio_player_heretical_session_HereticalAAudioSink_nativeIsWatchdogTripped(
        JNIEnv* /* env */, jobject /* thiz */, jlong handle) {
    auto guard = SinkRegistry().Acquire(static_cast<int64_t>(handle));
    auto* sink = guard.get();
    if (!sink) return JNI_FALSE;
    return sink->isWatchdogTripped() ? JNI_TRUE : JNI_FALSE;
}

/**
 * nativeTryAcquireReconnect(handle: Long): Boolean
 *
 * Dedup CAS — CAS-acquires reconnectInFlight_ (false → true).
 * Returns true to EXACTLY ONE caller across the watchdog-trip and errorCallback
 * race; all subsequent callers get false until close() resets the flag.
 *
 * Not called by the Kotlin reconnect worker (see aaudio_sink.h tryAcquireReconnect).
 * The native side only deduplicates the signal; the reconnect (close + open +
 * start) is owned entirely by the Kotlin side.
 */
JNIEXPORT jboolean JNICALL
Java_com_voxmachinaaudio_player_heretical_session_HereticalAAudioSink_nativeTryAcquireReconnect(
        JNIEnv* /* env */, jobject /* thiz */, jlong handle) {
    auto guard = SinkRegistry().Acquire(static_cast<int64_t>(handle));
    auto* sink = guard.get();
    if (!sink) return JNI_FALSE;
    return sink->tryAcquireReconnect() ? JNI_TRUE : JNI_FALSE;
}

/**
 * nativeGetLastErrorCode(handle: Long): Int
 *
 * Returns the last AAudio error code written by errorCallback() to the
 * cross-thread member atomic.  Distinct from the thread_local getLastError()
 * (same-thread synchronous errors only).  Returns AAUDIO_OK (0) if no error
 * has been signalled on this sink.
 *
 * Kotlin may read this after tryAcquireReconnect() returns true to diagnose
 * whether the disconnect was a normal AAUDIO_ERROR_DISCONNECTED or something
 * harder (e.g. AAUDIO_ERROR_INTERNAL).
 */
JNIEXPORT jint JNICALL
Java_com_voxmachinaaudio_player_heretical_session_HereticalAAudioSink_nativeGetLastErrorCode(
        JNIEnv* /* env */, jobject /* thiz */, jlong handle) {
    auto guard = SinkRegistry().Acquire(static_cast<int64_t>(handle));
    auto* sink = guard.get();
    if (!sink) return 0;  // AAUDIO_OK
    return static_cast<jint>(sink->getLastErrorCode());
}

}  // extern "C"
