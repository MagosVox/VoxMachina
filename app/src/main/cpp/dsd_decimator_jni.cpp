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

#include <jni.h>
#include <android/log.h>
#include <cstdint>
#include <new>
#include "dsd_decimator.h"
#include "handle_registry.h"

#define TAG "DsdDecimatorJNI"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, TAG, __VA_ARGS__)

/**
 * JNI bridge for the sovereign DSD→PCM decimator.
 *
 * Opaque handle IDs replace raw reinterpret_cast<jlong>(ptr).
 * Per-handle mutex serializes concurrent process/destroy.
 *
 * Shared *_impl() helpers let both the
 * engine-package (audio.dsd.*) and heretical-package (heretical.dsd.*) entry
 * points delegate to the same C++ core — no DSP logic is duplicated.
 *
 * The core is a decimation cascade with a double face, a carried
 * remainder, a flush and a declared group delay. The entries (nativeCreateForRates,
 * nativeRefusalForRates, nativeFramesFor, nativeFlush,
 * nativeLeadingTrimFrames) exist on BOTH symbol sets. Their Kotlin `external`
 * declarations are in DsdDecimatorBridge, one per lane.
 * nativeCreateForRates returns 0 for a refused handle (a rate pair no plan was designed for, a handle over the 1 MiB ceiling, an
 * allocation failure): a valid handle id is always > 0. It is the only create entry.
 * REFUSAL READOUT: the typed create refusal is a STATIC entry, nativeRefusalForRates(dsdRateHz, outputRateHz, numChannels), which returns the
 * Refusal code a create would get (0 = it would be built) without allocating; create keeps its contract (a valid id is > 0, a refusal is 0). The
 * process entries return the core's codes: >= 0 frames, -2 room below framesFor (retry with nativeFramesFor), -1 any other
 * refusal (argsOk failures are -1).
 * Every process / flush entry runs argsOk() BEFORE it pins an array: null arrays, negative counts, a
 * byte count past its array, a byte count that is not whole channels, or room for fewer than
 * maxOutputFrames x channels values all answer -1 with nothing pinned and nothing consumed.
 */

namespace {

voxmachina::HandleRegistry<voxmachina::MultiStageDsdDecimator>& DsdRegistry() {
    static voxmachina::HandleRegistry<voxmachina::MultiStageDsdDecimator> instance;
    return instance;
}

// The one argument guard of every process / flush entry (hasInput false: flush has no input array). True when the call may proceed.
template <typename OutArray>
bool argsOk(JNIEnv* env, const voxmachina::MultiStageDsdDecimator* dec, bool hasInput, jint dsdBytes, jbyteArray dsdArr,
            jint maxFrames, OutArray outArr) {
    if (outArr == nullptr || (hasInput && dsdArr == nullptr)) return false;
    if (maxFrames < 0) return false;
    const int64_t channels = dec->numChannels();
    if (hasInput) {
        if (dsdBytes < 0 || static_cast<int64_t>(dsdBytes) > static_cast<int64_t>(env->GetArrayLength(dsdArr))) return false;
        if (static_cast<int64_t>(dsdBytes) % channels != 0) return false;
    }
    return static_cast<int64_t>(maxFrames) * channels <= static_cast<int64_t>(env->GetArrayLength(outArr));
}

// Registers a constructed decimator, or answers 0 (and frees it) when it is not valid.
jlong registerOrRefuse(voxmachina::MultiStageDsdDecimator* decimator, const char* what) {
    if (decimator == nullptr) {
        LOGE("%s: allocation failed", what);
        return 0;
    }
    if (!decimator->valid()) {
        LOGE("%s: refused, reason=%d", what, static_cast<int>(decimator->refusal()));
        delete decimator;
        return 0;
    }
    // The figures to log are read BEFORE Register(): once published, another thread may Destroy the handle and the pointer is no longer ours to read.
    const int ratio = decimator->totalRatio(), channels = decimator->numChannels(), stages = decimator->stageCount();
    const int taps = decimator->filterTaps(), delayBits = decimator->groupDelayBits();
    int64_t id = 0;
    try {
        id = DsdRegistry().Register(decimator);      // allocates (the entry, the map node): a bad_alloc must not leave the JNI frame
    } catch (...) {
        delete decimator;
        LOGE("%s: registration failed (allocation)", what);
        return 0;
    }
    LOGI("%s: created ratio=%d ch=%d stages=%d taps=%d delayBits=%d id=%lld", what, ratio, channels, stages, taps, delayBits, (long long)id);
    return static_cast<jlong>(id);
}

}  // namespace

// ============================================================
// Shared implementation helpers — called by BOTH symbol sets.
// Not exported; static linkage keeps them translation-unit local.
// ============================================================

// The pairing-aware create: refuses a (DSD rate, output rate) pair no plan was designed for.
static jlong dsdNativeCreateForRates_impl(
        jint dsdRateHz, jint outputRateHz, jint numChannels) {
    voxmachina::MultiStageDsdDecimator* decimator = nullptr;
    try {
        decimator = new (std::nothrow) voxmachina::MultiStageDsdDecimator(
                voxmachina::MultiStageDsdDecimator::ForRates{}, dsdRateHz, outputRateHz, numChannels);
    } catch (...) {
        decimator = nullptr;
    }
    return registerOrRefuse(decimator, "nativeCreateForRates");
}

static void dsdNativeDestroy_impl(jlong handle) {
    // Destroy blocks until any in-flight Acquire guard releases, then
    // deletes the decimator. Idempotent.
    bool destroyed = DsdRegistry().Destroy(static_cast<int64_t>(handle));
    if (destroyed) {
        LOGI("Destroyed DSD decimator");
    }
}

static jint dsdNativeProcess_impl(
        JNIEnv* env, jlong handle,
        jbyteArray dsdData, jint dsdBytes,
        jfloatArray pcmOut, jint maxOutputFrames) {
    auto guard = DsdRegistry().Acquire(static_cast<int64_t>(handle));
    auto* decimator = guard.get();
    if (decimator == nullptr) {
        LOGE("nativeProcess: handle invalid or destroyed");
        return -1;
    }
    if (!argsOk(env, decimator, true, dsdBytes, dsdData, maxOutputFrames, pcmOut)) {
        LOGE("nativeProcess: argument out of range");
        return -1;
    }

    jbyte* dsd = env->GetByteArrayElements(dsdData, nullptr);
    if (!dsd) {
        LOGE("GetByteArrayElements(dsdData) returned null (OOM or invalid array)");
        return -1;
    }
    jfloat* pcm = env->GetFloatArrayElements(pcmOut, nullptr);
    if (!pcm) {
        LOGE("GetFloatArrayElements(pcmOut) returned null (OOM or invalid array)");
        env->ReleaseByteArrayElements(dsdData, dsd, JNI_ABORT);
        return -1;
    }

    int framesProduced = decimator->process(
        reinterpret_cast<const uint8_t*>(dsd), static_cast<size_t>(dsdBytes),
        pcm, maxOutputFrames
    );

    env->ReleaseByteArrayElements(dsdData, dsd, JNI_ABORT);  // read-only
    env->ReleaseFloatArrayElements(pcmOut, pcm, 0);  // copy back

    return framesProduced;
}

// Drain the tail: completes a carried partial frame with the 0x55 seed and emits the owed frames (the trim, plus 1 if a partial frame was completed) over
// as many calls as the buffer needs; 0 when done, -1 on failure.
// Flush is terminal until reset(): process / processDouble answer -1 once it has begun.
static jint dsdNativeFlush_impl(JNIEnv* env, jlong handle, jfloatArray pcmOut, jint maxOutputFrames) {
    auto guard = DsdRegistry().Acquire(static_cast<int64_t>(handle));
    auto* decimator = guard.get();
    if (decimator == nullptr) {
        LOGE("nativeFlush: handle invalid or destroyed");
        return -1;
    }
    if (!argsOk(env, decimator, false, 0, nullptr, maxOutputFrames, pcmOut)) {
        LOGE("nativeFlush: argument out of range");
        return -1;
    }
    jfloat* pcm = env->GetFloatArrayElements(pcmOut, nullptr);
    if (!pcm) {
        LOGE("GetFloatArrayElements(pcmOut) returned null (OOM or invalid array)");
        return -1;
    }
    int frames = decimator->flush(pcm, maxOutputFrames);
    env->ReleaseFloatArrayElements(pcmOut, pcm, 0);  // copy back
    return frames;
}

static void dsdNativeReset_impl(jlong handle) {
    auto guard = DsdRegistry().Acquire(static_cast<int64_t>(handle));
    auto* decimator = guard.get();
    if (decimator == nullptr) {
        LOGE("nativeReset: handle invalid or destroyed");
        return;
    }
    decimator->reset();
}

// The whole leading frames to discard at start and after every seek (the frames the flush owes are this, plus 1 if it completes a partial frame: equal only with an empty carry), or -1 for a stale handle.
static jint dsdNativeLeadingTrimFrames_impl(jlong handle) {
    auto guard = DsdRegistry().Acquire(static_cast<int64_t>(handle));
    auto* decimator = guard.get();
    if (decimator == nullptr) {
        LOGE("nativeLeadingTrimFrames: handle invalid or destroyed");
        return -1;
    }
    return decimator->leadingTrimFrames();
}

// The typed refusal a (DSD rate, output rate, channels) create WOULD get, with no allocation: 0 = it would be built, else the Refusal code of
// dsd_decimator.h (1 filterTaps, 2 channels, 3 ratio, 4 memory, 5 rate pair; 6 is reserved). Static: no handle.
static jint dsdNativeRefusalForRates_impl(jint dsdRateHz, jint outputRateHz, jint numChannels) {
    return static_cast<jint>(voxmachina::MultiStageDsdDecimator::refusalForRates(dsdRateHz, outputRateHz, numChannels));
}

// The room that carries nothing over for a call of dsdBytes total bytes (-1 for a stale handle or a negative count). DsdToPcmSource sizes maxOutputFrames with it.
static jint dsdNativeFramesFor_impl(jlong handle, jint dsdBytes) {
    auto guard = DsdRegistry().Acquire(static_cast<int64_t>(handle));
    auto* decimator = guard.get();
    if (decimator == nullptr || dsdBytes < 0) {
        LOGE("nativeFramesFor: handle invalid or negative byte count");
        return -1;
    }
    return decimator->framesFor(static_cast<size_t>(dsdBytes));
}

static jint dsdNativeDsdBytesPerOutputFrame_impl(jlong handle) {
    auto guard = DsdRegistry().Acquire(static_cast<int64_t>(handle));
    auto* decimator = guard.get();
    if (decimator == nullptr) {
        LOGE("nativeDsdBytesPerOutputFrame: handle invalid or destroyed");
        return 0;
    }
    return decimator->dsdBytesPerOutputFrame();
}

// ============================================================
// Engine-package symbols — com.voxmachinaaudio.player.audio.dsd
// ============================================================

extern "C" {

JNIEXPORT jlong JNICALL
Java_com_voxmachinaaudio_player_audio_dsd_DsdDecimatorBridge_nativeCreateForRates(
        JNIEnv* /* env */, jobject /* thiz */,
        jint dsdRateHz, jint outputRateHz, jint numChannels) {
    return dsdNativeCreateForRates_impl(dsdRateHz, outputRateHz, numChannels);
}

JNIEXPORT void JNICALL
Java_com_voxmachinaaudio_player_audio_dsd_DsdDecimatorBridge_nativeDestroy(
        JNIEnv* /* env */, jobject /* thiz */, jlong handle) {
    dsdNativeDestroy_impl(handle);
}

JNIEXPORT jint JNICALL
Java_com_voxmachinaaudio_player_audio_dsd_DsdDecimatorBridge_nativeProcess(
        JNIEnv* env, jobject /* thiz */, jlong handle,
        jbyteArray dsdData, jint dsdBytes,
        jfloatArray pcmOut, jint maxOutputFrames) {
    return dsdNativeProcess_impl(env, handle, dsdData, dsdBytes, pcmOut, maxOutputFrames);
}

JNIEXPORT jint JNICALL
Java_com_voxmachinaaudio_player_audio_dsd_DsdDecimatorBridge_nativeFlush(
        JNIEnv* env, jobject /* thiz */, jlong handle,
        jfloatArray pcmOut, jint maxOutputFrames) {
    return dsdNativeFlush_impl(env, handle, pcmOut, maxOutputFrames);
}

JNIEXPORT void JNICALL
Java_com_voxmachinaaudio_player_audio_dsd_DsdDecimatorBridge_nativeReset(
        JNIEnv* /* env */, jobject /* thiz */, jlong handle) {
    dsdNativeReset_impl(handle);
}

JNIEXPORT jint JNICALL
Java_com_voxmachinaaudio_player_audio_dsd_DsdDecimatorBridge_nativeLeadingTrimFrames(
        JNIEnv* /* env */, jobject /* thiz */, jlong handle) {
    return dsdNativeLeadingTrimFrames_impl(handle);
}

JNIEXPORT jint JNICALL
Java_com_voxmachinaaudio_player_audio_dsd_DsdDecimatorBridge_nativeRefusalForRates(
        JNIEnv* /* env */, jobject /* thiz */, jint dsdRateHz, jint outputRateHz, jint numChannels) {
    return dsdNativeRefusalForRates_impl(dsdRateHz, outputRateHz, numChannels);
}

JNIEXPORT jint JNICALL
Java_com_voxmachinaaudio_player_audio_dsd_DsdDecimatorBridge_nativeFramesFor(
        JNIEnv* /* env */, jobject /* thiz */, jlong handle, jint dsdBytes) {
    return dsdNativeFramesFor_impl(handle, dsdBytes);
}

JNIEXPORT jint JNICALL
Java_com_voxmachinaaudio_player_audio_dsd_DsdDecimatorBridge_nativeDsdBytesPerOutputFrame(
        JNIEnv* /* env */, jobject /* thiz */, jlong handle) {
    return dsdNativeDsdBytesPerOutputFrame_impl(handle);
}

}  // extern "C" — engine-package block

// ============================================================
// Heretical-package symbols — com.voxmachinaaudio.player.heretical.dsd
// Delegate to the same shared helpers above.
// DSP logic is NOT forked — single source of truth via DsdRegistry().
// ============================================================

extern "C" {

JNIEXPORT jlong JNICALL
Java_com_voxmachinaaudio_player_heretical_dsd_DsdDecimatorBridge_nativeCreateForRates(
        JNIEnv* /* env */, jobject /* thiz */,
        jint dsdRateHz, jint outputRateHz, jint numChannels) {
    return dsdNativeCreateForRates_impl(dsdRateHz, outputRateHz, numChannels);
}

JNIEXPORT void JNICALL
Java_com_voxmachinaaudio_player_heretical_dsd_DsdDecimatorBridge_nativeDestroy(
        JNIEnv* /* env */, jobject /* thiz */, jlong handle) {
    dsdNativeDestroy_impl(handle);
}

JNIEXPORT jint JNICALL
Java_com_voxmachinaaudio_player_heretical_dsd_DsdDecimatorBridge_nativeProcess(
        JNIEnv* env, jobject /* thiz */, jlong handle,
        jbyteArray dsdData, jint dsdBytes,
        jfloatArray pcmOut, jint maxOutputFrames) {
    return dsdNativeProcess_impl(env, handle, dsdData, dsdBytes, pcmOut, maxOutputFrames);
}

JNIEXPORT jint JNICALL
Java_com_voxmachinaaudio_player_heretical_dsd_DsdDecimatorBridge_nativeFlush(
        JNIEnv* env, jobject /* thiz */, jlong handle,
        jfloatArray pcmOut, jint maxOutputFrames) {
    return dsdNativeFlush_impl(env, handle, pcmOut, maxOutputFrames);
}

JNIEXPORT void JNICALL
Java_com_voxmachinaaudio_player_heretical_dsd_DsdDecimatorBridge_nativeReset(
        JNIEnv* /* env */, jobject /* thiz */, jlong handle) {
    dsdNativeReset_impl(handle);
}

JNIEXPORT jint JNICALL
Java_com_voxmachinaaudio_player_heretical_dsd_DsdDecimatorBridge_nativeLeadingTrimFrames(
        JNIEnv* /* env */, jobject /* thiz */, jlong handle) {
    return dsdNativeLeadingTrimFrames_impl(handle);
}

JNIEXPORT jint JNICALL
Java_com_voxmachinaaudio_player_heretical_dsd_DsdDecimatorBridge_nativeRefusalForRates(
        JNIEnv* /* env */, jobject /* thiz */, jint dsdRateHz, jint outputRateHz, jint numChannels) {
    return dsdNativeRefusalForRates_impl(dsdRateHz, outputRateHz, numChannels);
}

JNIEXPORT jint JNICALL
Java_com_voxmachinaaudio_player_heretical_dsd_DsdDecimatorBridge_nativeFramesFor(
        JNIEnv* /* env */, jobject /* thiz */, jlong handle, jint dsdBytes) {
    return dsdNativeFramesFor_impl(handle, dsdBytes);
}

JNIEXPORT jint JNICALL
Java_com_voxmachinaaudio_player_heretical_dsd_DsdDecimatorBridge_nativeDsdBytesPerOutputFrame(
        JNIEnv* /* env */, jobject /* thiz */, jlong handle) {
    return dsdNativeDsdBytesPerOutputFrame_impl(handle);
}

}  // extern "C" — heretical-package block
