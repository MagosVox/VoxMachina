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
 * JNI bridge for the native cascade resampler (one kernel, all four modes).
 *
 * Follows dsd_decimator_jni.cpp's handle pattern: the handle is an OPAQUE ID issued by
 * voxmachina::HandleRegistry<Resampler> (handle_registry.h), never a pointer.
 *   nativeCreate → jlong (0 on a typed refusal or failure)
 *   nativeProcess / nativeFlush / nativeReset / nativeDroppedFrames (handle, ...) → resolved through Acquire; a dead, destroyed
 *     or unknown handle is rejected (0 returned, nothing touched): no use-after-free, per-handle calls serialised
 *   nativeDestroy(handle) → void (idempotent; blocks until an in-flight call on the handle returns, then deletes)
 *
 * MATHEMATICAL (0), MINIMUM_PHASE (1), APODIZING (2) and BRICKWALL (3) all create the cascade (resampler_cascade.h).
 *
 * Shared static helpers let both the engine-package (audio.*) and
 * heretical-package (heretical.native.*) entry points delegate to the same C++ core — no DSP math is duplicated.
 *
 * Every array length is checked against what the call will read or write BEFORE the
 * array is pinned; a call that would overrun is rejected (0 returned, nothing touched), never executed.
 *
 * nativeDescribe(src, tgt, mode, channels) — handle-less, returns a double[] (layout version 3, resampler_cascade.h kDescribe*):
 *   header (18): [0] layout version (3) [1] status (0 ok, 1 invalid argument, 2 MEMORY CEILING = the SOLE refusal signal,
 *   4 out of memory; 6 non-finite table is a create-time status, never returned here) [2] stage count [3] stage stride (13)
 *   [4] group delay, source frames [5] FFT block latency, source frames [6] table bytes [7] working-set bytes (at `channels`)
 *   [8] per-channel bytes [9] ceiling bytes (the 32 MB working-set ceiling ONLY; minimum-phase modes 1 and 2 are also refused when [12] peakBuildBytes exceeds the 48 MB build-peak ceiling, kBuildPeakCeilingBytes) [10] ratio P [11] ratio Q (reduced tgt/src) [12] peakBuildBytes (the most memory
 *   create holds at any instant) [13] channels [14] FIR span, source frames (the warm-replay window)
 *   [15] passbandRippleDb [16] minus3dBHz [17] phaseDeviationDeg: the DECLARED figures of the pair under the mode (the harness
 *   baseline's RIP / F3 / PH, all four modes; NaN = unmeasured, a pair outside S);
 *   then per stage (13): [0] kind (0 halfband up, 1 halfband down, 2 poly, 3 dft lowpass, 4 dft x2, 5 dft xN) [1] p [2] q
 *   [3] rateIn [4] rateOut [5] taps [6] block [7] lp [8] cut [9] beta [10] delay (stage input samples; 0 in minimum phase)
 *   [11] table bytes [12] engine (0 symmetric halfband, 1 dense polyphase, 2 overlap-save, 3 pure decimator).
 *   Status 2 is the admission refusal (existing skip code E23): the figures that caused it are still returned, as computed. When the
 *   refusal was reached before the output ring was sized (the tables and state alone exceed the ceiling), the working-set
 *   figure is a LOWER BOUND that still exceeds the ceiling. The one exception: a refusal from `beyondAnyCeiling` (a stage
 *   unrepresentable in 32-bit sizes, or an FFT beyond resampler_fft's range) returns EMPTY stages and the SENTINEL 4.0e18 for
 *   table / working-set / peak bytes, not a figure as computed.
 * No C++ exception leaves an extern "C" frame: nativeCreate returns 0, nativeDescribe returns a status-4 header (or null if
 *   even that cannot be allocated), nativeDesignTaps returns 0.
 * nativeDesignTaps(src, tgt, mode, stageIndex, float[]) — handle-less — writes ONE stage's as-built taps in time order (regenerated
 *   deterministically from the pair and mode: the bits the engine is built from, narrowed to float) and returns the tap count; a
 *   too-short array is not truncated: nothing is written and the NEGATED required length is returned; a stageIndex outside the
 *   stage list (or a refused / invalid pair) returns 0. The whole cascade's description is nativeDescribe's alone.
 * nativeDroppedFrames(handle) → long: the INPUT frames the handle has lost (resampler_cascade.h droppedFrames): process() just returns
 *   fewer frames when the output ring cannot take a block, so this counter is the ONLY sign of the loss (0 for a dead handle). The
 *   one-shot LOGE on the first loss is kept.
 */

#include "resampler_cascade.h"
#include "handle_registry.h"

#include <jni.h>
#include <android/log.h>

#include <vector>

#define LOG_TAG "ResamplerJNI"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

namespace rc = voxmachina::resampler_cascade;

namespace {

voxmachina::HandleRegistry<rc::Resampler>& ResamplerRegistry() {
    static voxmachina::HandleRegistry<rc::Resampler> instance;
    return instance;
}

}  // namespace

// ============================================================
// Shared implementation helpers — called by BOTH symbol sets.
// Not exported; static linkage keeps them translation-unit local.
// ============================================================

static jlong resamplerNativeCreate_impl(
        jint sourceRate, jint targetRate, jint channelCount, jint mode) {
    rc::Resampler* r = nullptr;
    try {
        r = rc::Resampler::create(sourceRate, targetRate, channelCount, mode, nullptr);
        if (!r) return 0;   // a typed refusal or failure (create logs the status)
        return static_cast<jlong>(ResamplerRegistry().Register(r));
    } catch (...) {
        delete r;   // registered nowhere if Register threw (the entry is built before it is mapped)
        LOGE("create failed: a C++ exception was contained at the JNI boundary");
        return 0;
    }
}

static jint resamplerNativeProcess_impl(
        JNIEnv* env, jlong handle,
        jfloatArray inputArray, jint inputFrames,
        jfloatArray outputArray, jint maxOutputFrames) {
    auto guard = ResamplerRegistry().Acquire(static_cast<int64_t>(handle));
    rc::Resampler* r = guard.get();
    if (!r) return 0;   // a dead, destroyed or unknown handle
    if (!inputArray || !outputArray || inputFrames < 0 || maxOutputFrames < 0) {
        LOGE("process rejected: null array or negative count");
        return 0;
    }
    // What the call will read and write, in 64 bits, against the arrays' real lengths
    const long long channels = r->channels();
    if (static_cast<long long>(inputFrames) * channels > static_cast<long long>(env->GetArrayLength(inputArray)) ||
        static_cast<long long>(maxOutputFrames) * channels > static_cast<long long>(env->GetArrayLength(outputArray))) {
        LOGE("process rejected: %d input / %d output frames x %lld ch exceed the array lengths", inputFrames, maxOutputFrames, channels);
        return 0;
    }

    jfloat* input = env->GetFloatArrayElements(inputArray, nullptr);
    if (!input) { LOGE("Failed to get input array"); return 0; }

    jfloat* output = env->GetFloatArrayElements(outputArray, nullptr);
    if (!output) {
        env->ReleaseFloatArrayElements(inputArray, input, JNI_ABORT);
        LOGE("Failed to get output array");
        return 0;
    }

    int produced = r->process(input, inputFrames, output, maxOutputFrames);

    env->ReleaseFloatArrayElements(inputArray, input, JNI_ABORT);  // input not modified
    env->ReleaseFloatArrayElements(outputArray, output, 0);

    return produced;
}

static jint resamplerNativeFlush_impl(
        JNIEnv* env, jlong handle,
        jfloatArray outputArray, jint maxOutputFrames) {
    auto guard = ResamplerRegistry().Acquire(static_cast<int64_t>(handle));
    rc::Resampler* r = guard.get();
    if (!r) return 0;
    if (!outputArray || maxOutputFrames < 0) {
        LOGE("flush rejected: null array or negative count");
        return 0;
    }
    const long long channels = r->channels();
    if (static_cast<long long>(maxOutputFrames) * channels > static_cast<long long>(env->GetArrayLength(outputArray))) {
        LOGE("flush rejected: %d output frames x %lld ch exceed the array length", maxOutputFrames, channels);
        return 0;
    }

    jfloat* output = env->GetFloatArrayElements(outputArray, nullptr);
    if (!output) { LOGE("Failed to get output array for flush"); return 0; }

    int produced = r->flush(output, maxOutputFrames);

    env->ReleaseFloatArrayElements(outputArray, output, 0);

    return produced;
}

static void resamplerNativeReset_impl(jlong handle) {
    auto guard = ResamplerRegistry().Acquire(static_cast<int64_t>(handle));
    if (rc::Resampler* r = guard.get()) r->reset();
}

static void resamplerNativeDestroy_impl(jlong handle) {
    // Destroy blocks until any in-flight Acquire guard releases, then deletes the resampler. Idempotent.
    ResamplerRegistry().Destroy(static_cast<int64_t>(handle));
}

/** INPUT frames the handle has lost (see resampler_cascade.h droppedFrames); 0 for a dead handle. */
static jlong resamplerNativeDroppedFrames_impl(jlong handle) {
    auto guard = ResamplerRegistry().Acquire(static_cast<int64_t>(handle));
    rc::Resampler* r = guard.get();
    return r ? static_cast<jlong>(r->droppedFrames()) : 0;
}

/** One stage's as-built taps as floats, handle-less: the count; the NEGATED required length when the array is too short (nothing
 *  written); 0 for a null array, an out-of-range stage, a refused or invalid pair, or a failed regeneration. */
static jint resamplerNativeDesignTaps_impl(
        JNIEnv* env, jint src, jint tgt, jint mode, jint stageIndex, jfloatArray outArray) {
    if (!outArray) return 0;
    try {
        std::vector<double> taps;
        if (rc::designTaps(src, tgt, mode, static_cast<int>(stageIndex), false, &taps) != rc::Status::kOk) return 0;
        const jint maxLen = env->GetArrayLength(outArray);
        if (static_cast<size_t>(maxLen) < taps.size()) return -static_cast<jint>(taps.size());
        jfloat* buf = env->GetFloatArrayElements(outArray, nullptr);
        if (!buf) { LOGE("Failed to get taps output array"); return 0; }
        for (size_t i = 0; i < taps.size(); ++i) buf[i] = static_cast<jfloat>(taps[i]);
        env->ReleaseFloatArrayElements(outArray, buf, 0);
        return static_cast<jint>(taps.size());
    } catch (...) {
        LOGE("designTaps failed: a C++ exception was contained at the JNI boundary");
        return 0;
    }
}

/** Handle-less description of a pair under a mode at `channels` channels: the flat double[] documented at the top of this file. */
static jdoubleArray resamplerNativeDescribe_impl(JNIEnv* env, jint src, jint tgt, jint mode, jint channels) {
    try {
        rc::Description d;
        rc::describe(src, tgt, mode, channels, &d);
        std::vector<jdouble> flat(rc::describeEncodedLength(d));
        rc::encodeDescription(d, flat.data());
        jdoubleArray result = env->NewDoubleArray(static_cast<jsize>(flat.size()));
        if (!result) return nullptr;
        env->SetDoubleArrayRegion(result, 0, static_cast<jsize>(flat.size()), flat.data());
        return result;
    } catch (...) {
        LOGE("describe failed: a C++ exception was contained at the JNI boundary");
    }
    try {   // the status word: a header-only record, status kOutOfMemory, no stages
        rc::Description failed;
        failed.src = src;
        failed.tgt = tgt;
        failed.mode = mode;
        failed.channels = channels;
        failed.status = rc::Status::kOutOfMemory;
        std::vector<jdouble> flat(rc::describeEncodedLength(failed));
        rc::encodeDescription(failed, flat.data());
        jdoubleArray result = env->NewDoubleArray(static_cast<jsize>(flat.size()));
        if (!result) return nullptr;
        env->SetDoubleArrayRegion(result, 0, static_cast<jsize>(flat.size()), flat.data());
        return result;
    } catch (...) {
        return nullptr;
    }
}

// ============================================================
// Engine-package symbols — com.voxmachinaaudio.player.audio
// ============================================================

extern "C" {

JNIEXPORT jlong JNICALL
Java_com_voxmachinaaudio_player_audio_NativeResamplerBridge_nativeCreate(
        JNIEnv* /*env*/, jobject /*thiz*/,
        jint sourceRate, jint targetRate, jint channelCount, jint mode) {
    return resamplerNativeCreate_impl(sourceRate, targetRate, channelCount, mode);
}

JNIEXPORT jint JNICALL
Java_com_voxmachinaaudio_player_audio_NativeResamplerBridge_nativeProcess(
        JNIEnv* env, jobject /*thiz*/, jlong handle,
        jfloatArray inputArray, jint inputFrames,
        jfloatArray outputArray, jint maxOutputFrames) {
    return resamplerNativeProcess_impl(env, handle, inputArray, inputFrames,
                                       outputArray, maxOutputFrames);
}

JNIEXPORT jint JNICALL
Java_com_voxmachinaaudio_player_audio_NativeResamplerBridge_nativeFlush(
        JNIEnv* env, jobject /*thiz*/, jlong handle,
        jfloatArray outputArray, jint maxOutputFrames) {
    return resamplerNativeFlush_impl(env, handle, outputArray, maxOutputFrames);
}

JNIEXPORT void JNICALL
Java_com_voxmachinaaudio_player_audio_NativeResamplerBridge_nativeReset(
        JNIEnv* /*env*/, jobject /*thiz*/, jlong handle) {
    resamplerNativeReset_impl(handle);
}

JNIEXPORT void JNICALL
Java_com_voxmachinaaudio_player_audio_NativeResamplerBridge_nativeDestroy(
        JNIEnv* /*env*/, jobject /*thiz*/, jlong handle) {
    resamplerNativeDestroy_impl(handle);
}

JNIEXPORT jlong JNICALL
Java_com_voxmachinaaudio_player_audio_NativeResamplerBridge_nativeDroppedFrames(
        JNIEnv* /*env*/, jobject /*thiz*/, jlong handle) {
    return resamplerNativeDroppedFrames_impl(handle);
}

JNIEXPORT jint JNICALL
Java_com_voxmachinaaudio_player_audio_NativeResamplerBridge_nativeDesignTaps(
        JNIEnv* env, jobject /*thiz*/, jint src, jint tgt, jint mode, jint stageIndex, jfloatArray outArray) {
    return resamplerNativeDesignTaps_impl(env, src, tgt, mode, stageIndex, outArray);
}

JNIEXPORT jdoubleArray JNICALL
Java_com_voxmachinaaudio_player_audio_NativeResamplerBridge_nativeDescribe(
        JNIEnv* env, jobject /*thiz*/, jint src, jint tgt, jint mode, jint channels) {
    return resamplerNativeDescribe_impl(env, src, tgt, mode, channels);
}

} // extern "C" — engine-package block

// ============================================================
// Heretical-package symbols — com.voxmachinaaudio.player.heretical.native
// Delegate to the same shared helpers above.
// DSP math is NOT forked — single source of truth.
// ============================================================

extern "C" {

JNIEXPORT jlong JNICALL
Java_com_voxmachinaaudio_player_heretical_native_NativeResamplerBridge_nativeCreate(
        JNIEnv* /*env*/, jobject /*thiz*/,
        jint sourceRate, jint targetRate, jint channelCount, jint mode) {
    return resamplerNativeCreate_impl(sourceRate, targetRate, channelCount, mode);
}

JNIEXPORT jint JNICALL
Java_com_voxmachinaaudio_player_heretical_native_NativeResamplerBridge_nativeProcess(
        JNIEnv* env, jobject /*thiz*/, jlong handle,
        jfloatArray inputArray, jint inputFrames,
        jfloatArray outputArray, jint maxOutputFrames) {
    return resamplerNativeProcess_impl(env, handle, inputArray, inputFrames,
                                       outputArray, maxOutputFrames);
}

JNIEXPORT jint JNICALL
Java_com_voxmachinaaudio_player_heretical_native_NativeResamplerBridge_nativeFlush(
        JNIEnv* env, jobject /*thiz*/, jlong handle,
        jfloatArray outputArray, jint maxOutputFrames) {
    return resamplerNativeFlush_impl(env, handle, outputArray, maxOutputFrames);
}

JNIEXPORT void JNICALL
Java_com_voxmachinaaudio_player_heretical_native_NativeResamplerBridge_nativeReset(
        JNIEnv* /*env*/, jobject /*thiz*/, jlong handle) {
    resamplerNativeReset_impl(handle);
}

JNIEXPORT void JNICALL
Java_com_voxmachinaaudio_player_heretical_native_NativeResamplerBridge_nativeDestroy(
        JNIEnv* /*env*/, jobject /*thiz*/, jlong handle) {
    resamplerNativeDestroy_impl(handle);
}

JNIEXPORT jlong JNICALL
Java_com_voxmachinaaudio_player_heretical_native_NativeResamplerBridge_nativeDroppedFrames(
        JNIEnv* /*env*/, jobject /*thiz*/, jlong handle) {
    return resamplerNativeDroppedFrames_impl(handle);
}

JNIEXPORT jint JNICALL
Java_com_voxmachinaaudio_player_heretical_native_NativeResamplerBridge_nativeDesignTaps(
        JNIEnv* env, jobject /*thiz*/, jint src, jint tgt, jint mode, jint stageIndex, jfloatArray outArray) {
    return resamplerNativeDesignTaps_impl(env, src, tgt, mode, stageIndex, outArray);
}

JNIEXPORT jdoubleArray JNICALL
Java_com_voxmachinaaudio_player_heretical_native_NativeResamplerBridge_nativeDescribe(
        JNIEnv* env, jobject /*thiz*/, jint src, jint tgt, jint mode, jint channels) {
    return resamplerNativeDescribe_impl(env, src, tgt, mode, channels);
}

} // extern "C" — heretical-package block
