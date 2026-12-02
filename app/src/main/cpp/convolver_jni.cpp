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
 * JNI bridge for the partitioned overlap-save
 * convolution engine.
 *
 * Thin wrappers around convolver.h. The IR is supplied at create time and
 * copied into the convolver's internal partition spectra during the create
 * call — once create returns, the caller's array can be released. A running
 * convolver's IR is replaced by a stage FLIP (Kotlin builds a second state with nativeCreate and warms it with nativeWarmFromHistory).
 *
 *   - GetFloatArrayElements for the IR data on create (cold path, allocates
 *     internally inside convolver_create_room — NOT safe inside a critical section).
 *   - GetPrimitiveArrayCritical for the buffer on process (hot path, pure
 *     compute, zero-copy when supported by the VM).
 *
 * Mirrors eq_processor_jni.cpp's binding pattern verbatim — same handle
 * marshalling, same null-handle short-circuits, same section ordering.
 *
 * Shared static helpers let both the engine-package (audio.*) and
 * heretical-package (heretical.native.*) entry points delegate to the same C++ core — no DSP math is duplicated.
 */

#include <jni.h>
#include <cmath>
#include "convolver.h"
#include "fir_synthesis.h"

// ============================================================
// Shared implementation helpers — called by BOTH symbol sets.
// Not exported; static linkage keeps them translation-unit local.
// ============================================================

static jlong convolverNativeCreate_impl(
        JNIEnv* env,
        jint sampleRateHz, jint channelCount, jint blockSize,
        jfloatArray jIrData, jint irTaps, jint irChannels) {
    if (jIrData == nullptr) return 0;

    // Cold path — copy or pin the IR data for the duration of the create
    // call. convolver_create_room reads the IR (allocates partition spectra and
    // FFTs each one) and does not retain the pointer, so JNI_ABORT on
    // release is safe and avoids the copy-back path.
    jfloat* irData = env->GetFloatArrayElements(jIrData, nullptr);
    if (irData == nullptr) return 0;

    // The room's own door (kMaxRoomTaps = 131,072): its FDL is sized to its own kernel, and its peak gain is measured as before.
    auto* state = convolver_create_room(sampleRateHz, channelCount, blockSize,
                                         irData, irTaps, irChannels);

    env->ReleaseFloatArrayElements(jIrData, irData, JNI_ABORT);

    return reinterpret_cast<jlong>(state);
}

static void convolverNativeDestroy_impl(jlong handle) {
    if (handle == 0) return;
    convolver_destroy(reinterpret_cast<ConvolverState*>(handle));
}

static void convolverNativeProcess_impl(JNIEnv* env, jlong handle,
        jfloatArray jBuffer, jint frames) {
    if (handle == 0) return;
    auto* state = reinterpret_cast<ConvolverState*>(handle);

    // GetPrimitiveArrayCritical — zero-copy if VM supports it.
    // Critical section: no JNI calls, no allocation, no blocking.
    // convolver_process is pure computation — safe.
    float* buffer = static_cast<float*>(
        env->GetPrimitiveArrayCritical(jBuffer, nullptr));
    if (buffer == nullptr) return;

    convolver_process(state, buffer, frames);

    // Release with 0 = commit changes back to Java array
    env->ReleasePrimitiveArrayCritical(jBuffer, buffer, 0);
}

static void convolverNativeReset_impl(jlong handle) {
    if (handle == 0) return;
    convolver_reset(reinterpret_cast<ConvolverState*>(handle));
}

static jint convolverNativeGetPartitionCount_impl(jlong handle) {
    if (handle == 0) return 0;
    return convolver_get_partition_count(reinterpret_cast<const ConvolverState*>(handle));
}

static jint convolverNativeGetIrTaps_impl(jlong handle) {
    if (handle == 0) return 0;
    return convolver_get_ir_taps(reinterpret_cast<const ConvolverState*>(handle));
}

static jfloat convolverNativeGetPeakIrGainDb_impl(jlong handle) {
    if (handle == 0) return 0.0f;
    return convolver_get_peak_ir_gain_db(reinterpret_cast<const ConvolverState*>(handle));
}

static jfloat convolverNativeGetPeakIrFrequencyFraction_impl(jlong handle) {
    if (handle == 0) return NAN;
    return convolver_get_peak_ir_frequency_fraction(reinterpret_cast<const ConvolverState*>(handle));
}

/** Units remaining (>= 0; 0 = done), or -1 when the history cannot be used (bad arguments, or the array cannot be pinned): the caller takes the declared cold start.
 *  The room's flip warms its INCOMING state with this (engine package only: the heretical lane has no flip). */
static jint convolverNativeWarmFromHistory_impl(JNIEnv* env, jlong handle, jfloatArray jInterleaved, jint frames, jint maxUnits) {
    if (handle == 0 || jInterleaved == nullptr || frames < 0 || maxUnits < 0) return -1;
    auto* state = reinterpret_cast<ConvolverState*>(handle);
    // Never read past the array: frames is held to what the array holds.
    const jsize len = env->GetArrayLength(jInterleaved);
    int channels = convolver_get_channel_count(state);
    if (channels < 1) channels = 1;
    int usable = frames;
    if (usable > static_cast<int>(len) / channels) usable = static_cast<int>(len) / channels;
    if (usable < 0) usable = 0;
    // Pure compute, no allocation, no JNI calls: a critical section, zero-copy where the VM allows.
    float* history = static_cast<float*>(env->GetPrimitiveArrayCritical(jInterleaved, nullptr));
    if (history == nullptr) return -1;
    const int remaining = convolver_warm_from_history(state, history, usable, maxUnits);
    env->ReleasePrimitiveArrayCritical(jInterleaved, history, JNI_ABORT);   // read-only: nothing to copy back
    return static_cast<jint>(remaining);
}

// ============================================================
// Engine-package symbols — com.voxmachinaaudio.player.audio
// ============================================================

// ---- Lifecycle ----

extern "C" JNIEXPORT jlong JNICALL
Java_com_voxmachinaaudio_player_audio_NativeConvolverBridge_nativeCreate(
        JNIEnv* env, jobject,
        jint sampleRateHz, jint channelCount, jint blockSize,
        jfloatArray jIrData, jint irTaps, jint irChannels) {
    return convolverNativeCreate_impl(env, sampleRateHz, channelCount, blockSize,
                                      jIrData, irTaps, irChannels);
}

extern "C" JNIEXPORT void JNICALL
Java_com_voxmachinaaudio_player_audio_NativeConvolverBridge_nativeDestroy(
        JNIEnv*, jobject, jlong handle) {
    convolverNativeDestroy_impl(handle);
}

// ---- Processing (hot path) ----

extern "C" JNIEXPORT void JNICALL
Java_com_voxmachinaaudio_player_audio_NativeConvolverBridge_nativeProcess(
        JNIEnv* env, jobject, jlong handle,
        jfloatArray jBuffer, jint frames) {
    convolverNativeProcess_impl(env, handle, jBuffer, frames);
}

// ---- State reset ----

extern "C" JNIEXPORT void JNICALL
Java_com_voxmachinaaudio_player_audio_NativeConvolverBridge_nativeReset(
        JNIEnv*, jobject, jlong handle) {
    convolverNativeReset_impl(handle);
}

// ---- Diagnostics (any thread, read-only of immutable config) ----

extern "C" JNIEXPORT jint JNICALL
Java_com_voxmachinaaudio_player_audio_NativeConvolverBridge_nativeGetPartitionCount(
        JNIEnv*, jobject, jlong handle) {
    return convolverNativeGetPartitionCount_impl(handle);
}

extern "C" JNIEXPORT jint JNICALL
Java_com_voxmachinaaudio_player_audio_NativeConvolverBridge_nativeGetIrTaps(
        JNIEnv*, jobject, jlong handle) {
    return convolverNativeGetIrTaps_impl(handle);
}

extern "C" JNIEXPORT jfloat JNICALL
Java_com_voxmachinaaudio_player_audio_NativeConvolverBridge_nativeGetPeakIrGainDb(
        JNIEnv*, jobject, jlong handle) {
    return convolverNativeGetPeakIrGainDb_impl(handle);
}

extern "C" JNIEXPORT jfloat JNICALL
Java_com_voxmachinaaudio_player_audio_NativeConvolverBridge_nativeGetPeakIrFrequencyFraction(
        JNIEnv*, jobject, jlong handle) {
    return convolverNativeGetPeakIrFrequencyFraction_impl(handle);
}

// ---- Peak-gain measurement of an IR before any convolver exists (engine package only) ----

/** The kernel's peak gain and its frequency, a float array {dB, fraction of the sample rate}: the dB is -infinity for an all-zero IR
 *  (whose fraction is NaN). Null only when the measurement cannot run (allocation failure, an unreadable array, a non-finite tap, or
 *  arguments outside the measurer's range: frames in [1, 131072], channels 1 or 2). Cold path, any thread. */
extern "C" JNIEXPORT jfloatArray JNICALL
Java_com_voxmachinaaudio_player_audio_NativeConvolverBridge_nativeMeasurePeakGainDb(
        JNIEnv* env, jobject, jfloatArray jIr, jint frames, jint channels) {
    if (jIr == nullptr || frames <= 0 || (channels != 1 && channels != 2)) return nullptr;
    if (static_cast<jlong>(env->GetArrayLength(jIr)) < static_cast<jlong>(frames) * channels) return nullptr;
    jfloat* ir = env->GetFloatArrayElements(jIr, nullptr);
    if (ir == nullptr) {
        env->ExceptionClear();  // an OutOfMemoryError may be pending: Kotlin reads null, as documented, never a thrown error
        return nullptr;
    }
    double db = 0.0;
    double fraction = 0.0;
    const bool ok = compute_kernel_peak_gain_db(ir, static_cast<size_t>(frames), channels, &db, &fraction);
    env->ReleaseFloatArrayElements(jIr, ir, JNI_ABORT);
    if (!ok) return nullptr;
    jfloatArray out = env->NewFloatArray(2);
    if (out == nullptr) {
        env->ExceptionClear();  // an OutOfMemoryError may be pending: Kotlin reads null, as documented
        return nullptr;
    }
    const jfloat pair[2] = {static_cast<jfloat>(db), static_cast<jfloat>(fraction)};
    env->SetFloatArrayRegion(out, 0, 2, pair);
    return out;
}

// ---- The room flip's warm (engine package only) ----

extern "C" JNIEXPORT jint JNICALL
Java_com_voxmachinaaudio_player_audio_NativeConvolverBridge_nativeWarmFromHistory(
        JNIEnv* env, jobject, jlong handle, jfloatArray interleaved, jint frames, jint maxUnits) {
    return convolverNativeWarmFromHistory_impl(env, handle, interleaved, frames, maxUnits);
}

// ============================================================
// Heretical-package symbols — com.voxmachinaaudio.player.heretical.native
// Delegate to the same shared helpers above.
// DSP math is NOT forked — single source of truth.
// ============================================================

// ---- Lifecycle ----

extern "C" JNIEXPORT jlong JNICALL
Java_com_voxmachinaaudio_player_heretical_native_NativeConvolverBridge_nativeCreate(
        JNIEnv* env, jobject,
        jint sampleRateHz, jint channelCount, jint blockSize,
        jfloatArray jIrData, jint irTaps, jint irChannels) {
    return convolverNativeCreate_impl(env, sampleRateHz, channelCount, blockSize,
                                      jIrData, irTaps, irChannels);
}

extern "C" JNIEXPORT void JNICALL
Java_com_voxmachinaaudio_player_heretical_native_NativeConvolverBridge_nativeDestroy(
        JNIEnv*, jobject, jlong handle) {
    convolverNativeDestroy_impl(handle);
}

// ---- Processing (hot path) ----

extern "C" JNIEXPORT void JNICALL
Java_com_voxmachinaaudio_player_heretical_native_NativeConvolverBridge_nativeProcess(
        JNIEnv* env, jobject, jlong handle,
        jfloatArray jBuffer, jint frames) {
    convolverNativeProcess_impl(env, handle, jBuffer, frames);
}

// ---- State reset ----

extern "C" JNIEXPORT void JNICALL
Java_com_voxmachinaaudio_player_heretical_native_NativeConvolverBridge_nativeReset(
        JNIEnv*, jobject, jlong handle) {
    convolverNativeReset_impl(handle);
}

// ---- Diagnostics (any thread, read-only of immutable config) ----

extern "C" JNIEXPORT jint JNICALL
Java_com_voxmachinaaudio_player_heretical_native_NativeConvolverBridge_nativeGetPartitionCount(
        JNIEnv*, jobject, jlong handle) {
    return convolverNativeGetPartitionCount_impl(handle);
}

extern "C" JNIEXPORT jint JNICALL
Java_com_voxmachinaaudio_player_heretical_native_NativeConvolverBridge_nativeGetIrTaps(
        JNIEnv*, jobject, jlong handle) {
    return convolverNativeGetIrTaps_impl(handle);
}

extern "C" JNIEXPORT jfloat JNICALL
Java_com_voxmachinaaudio_player_heretical_native_NativeConvolverBridge_nativeGetPeakIrGainDb(
        JNIEnv*, jobject, jlong handle) {
    return convolverNativeGetPeakIrGainDb_impl(handle);
}

