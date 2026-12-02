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
 * JNI bridge for the native EQ processor.
 *
 * Thin wrappers around eq_processor.h API. GetPrimitiveArrayCritical
 * for the hot-path float buffer (zero-copy). GetFloatArrayRegion for
 * configuration arrays (small, copy is fine).
 *
 * Shared static helpers serve both the engine-package
 * (audio.*) and heretical-package (heretical.native.*) entry points; both
 * delegate to the same C++ core — no DSP math is duplicated.
 */

#include <jni.h>
#include "eq_processor.h"

// ============================================================
// Shared implementation helpers — called by BOTH symbol sets.
// Not exported; static linkage keeps them translation-unit local.
// ============================================================

static jlong eqNativeCreate_impl(jint maxBands, jint channelCount, jint sampleRateHz) {
    auto* state = eq_create(maxBands, channelCount, sampleRateHz);
    return reinterpret_cast<jlong>(state);
}

static void eqNativeDestroy_impl(jlong handle) {
    if (handle == 0) return;
    eq_destroy(reinterpret_cast<NativeEqState*>(handle));
}

static void eqNativeConfigure_impl(
        JNIEnv* env,
        jlong handle,
        jfloatArray jFrequencies, jfloatArray jGainsDb, jfloatArray jQValues,
        jintArray jFilterTypes, jbooleanArray jEnabled, jint bandCount,
        jfloat preampDb, jfloat headroomDb,
        jint mode) {
    if (handle == 0) return;
    auto* state = reinterpret_cast<NativeEqState*>(handle);

    int count = bandCount;
    if (count > EQ_MAX_BANDS) count = EQ_MAX_BANDS;

    // Small arrays — copy is fine (not hot path)
    float frequencies[EQ_MAX_BANDS];
    float gains_db[EQ_MAX_BANDS];
    float q_values[EQ_MAX_BANDS];
    int filter_types[EQ_MAX_BANDS];
    bool enabled[EQ_MAX_BANDS];

    env->GetFloatArrayRegion(jFrequencies, 0, count, frequencies);
    env->GetFloatArrayRegion(jGainsDb, 0, count, gains_db);
    env->GetFloatArrayRegion(jQValues, 0, count, q_values);

    // int[] and boolean[] need intermediate buffers
    jint jtypes[EQ_MAX_BANDS];
    env->GetIntArrayRegion(jFilterTypes, 0, count, jtypes);
    for (int i = 0; i < count; i++) filter_types[i] = jtypes[i];

    jboolean jenabled[EQ_MAX_BANDS];
    env->GetBooleanArrayRegion(jEnabled, 0, count, jenabled);
    for (int i = 0; i < count; i++) enabled[i] = jenabled[i];

    eq_configure(state, frequencies, gains_db, q_values, filter_types,
                 enabled, count, preampDb, headroomDb, (int)mode);
}

static void eqNativeProcess_impl(JNIEnv* env, jlong handle,
        jfloatArray jBuffer, jint sampleCount) {
    if (handle == 0) return;
    auto* state = reinterpret_cast<NativeEqState*>(handle);

    // GetPrimitiveArrayCritical — zero-copy if VM supports it.
    // Critical section: no JNI calls, no allocation, no blocking.
    // eq_process is pure computation — safe.
    float* buffer = static_cast<float*>(
        env->GetPrimitiveArrayCritical(jBuffer, nullptr));
    if (buffer == nullptr) return;

    eq_process(state, buffer, sampleCount);

    // Release with 0 = commit changes back to Java array
    env->ReleasePrimitiveArrayCritical(jBuffer, buffer, 0);
}

static void eqNativeResetState_impl(jlong handle) {
    if (handle == 0) return;
    eq_reset(reinterpret_cast<NativeEqState*>(handle));
}

static jfloat eqNativePeakGainDb_impl(jlong handle) {
    if (handle == 0) return 0.0f;
    return eq_peak_gain_db(reinterpret_cast<NativeEqState*>(handle));
}

static jfloat eqNativeEffectivePreGainDb_impl(jlong handle) {
    if (handle == 0) return 0.0f;
    return eq_effective_pre_gain_db(reinterpret_cast<NativeEqState*>(handle));
}

static jboolean eqNativeIsFlat_impl(jlong handle) {
    if (handle == 0) return JNI_TRUE;
    return eq_is_flat(reinterpret_cast<NativeEqState*>(handle)) ? JNI_TRUE : JNI_FALSE;
}

static jint eqNativeTailFrames_impl(jlong handle) {
    if (handle == 0) return 0;
    return static_cast<jint>(eq_get_tail_frames(reinterpret_cast<const NativeEqState*>(handle)));
}

// ---- The graphic kernel hot swap (arch.DSP.1(c)(i)): prepare / peak / free / commit / warm ----

static jlong eqNativePrepareGraphicPlan_impl(
        JNIEnv* env,
        jint sampleRateHz, jint channelCount,
        jfloatArray jFrequencies, jfloatArray jGainsDb, jfloatArray jQValues,
        jintArray jFilterTypes, jbooleanArray jEnabled, jint bandCount,
        jfloat preampDb, jfloat headroomDb) {
    if (!jFrequencies || !jGainsDb || !jQValues || !jFilterTypes || !jEnabled) return 0;
    int count = bandCount;
    if (count > EQ_MAX_BANDS) count = EQ_MAX_BANDS;
    // Never read past the shortest array.
    const jsize lens[5] = {env->GetArrayLength(jFrequencies), env->GetArrayLength(jGainsDb), env->GetArrayLength(jQValues),
                           env->GetArrayLength(jFilterTypes), env->GetArrayLength(jEnabled)};
    for (int i = 0; i < 5; i++) if (count > lens[i]) count = lens[i];
    if (count <= 0) return 0;

    float frequencies[EQ_MAX_BANDS];
    float gains_db[EQ_MAX_BANDS];
    float q_values[EQ_MAX_BANDS];
    int filter_types[EQ_MAX_BANDS];
    bool enabled[EQ_MAX_BANDS];
    env->GetFloatArrayRegion(jFrequencies, 0, count, frequencies);
    env->GetFloatArrayRegion(jGainsDb, 0, count, gains_db);
    env->GetFloatArrayRegion(jQValues, 0, count, q_values);
    jint jtypes[EQ_MAX_BANDS];
    env->GetIntArrayRegion(jFilterTypes, 0, count, jtypes);
    for (int i = 0; i < count; i++) filter_types[i] = jtypes[i];
    jboolean jenabled[EQ_MAX_BANDS];
    env->GetBooleanArrayRegion(jEnabled, 0, count, jenabled);
    for (int i = 0; i < count; i++) enabled[i] = jenabled[i];

    // Cold, heavy (synthesis + the double-double spectra): callable on any thread, touches no live state.
    return reinterpret_cast<jlong>(eq_prepare_graphic_plan(sampleRateHz, channelCount, frequencies, gains_db, q_values,
                                                          filter_types, enabled, count, preampDb, headroomDb));
}

static jfloat eqNativePlanPeakGainDb_impl(jlong plan) {
    if (plan == 0) return 0.0f;
    return eq_plan_peak_gain_db(reinterpret_cast<const EqKernelPlan*>(plan));
}

static void eqNativeFreePlan_impl(jlong plan) {
    if (plan == 0) return;
    eq_plan_free(reinterpret_cast<EqKernelPlan*>(plan));
}

/** Status, never a handle compared by sign (arm64 Android 11+ tags the top byte of heap pointers, so a handle can be negative as a jlong).
 *  0 = committed: outOld[0] is the previous plan handle (0 for none), which the caller frees off-thread when nonzero.
 *  Nonzero = refused (or the out array unusable): outOld is untouched and the caller still owns the plan. */
static jint eqNativeCommitGraphicPlan_impl(JNIEnv* env, jlong handle, jlong plan, jlongArray jOutOld) {
    if (handle == 0 || plan == 0 || jOutOld == nullptr || env->GetArrayLength(jOutOld) < 1) return -1;
    EqKernelPlan* old = nullptr;
    const int rc = eq_commit_graphic_plan(reinterpret_cast<NativeEqState*>(handle), reinterpret_cast<EqKernelPlan*>(plan), &old);
    if (rc != 0) return rc;
    const jlong oldHandle = reinterpret_cast<jlong>(old);
    env->SetLongArrayRegion(jOutOld, 0, 1, &oldHandle);
    return 0;
}

/** Units remaining (>= 0; 0 = done), or -1 when the history cannot be used (bad arguments, or the array cannot be pinned): the caller takes the declared cold start. */
static jint eqNativeWarmFromHistory_impl(JNIEnv* env, jlong handle, jfloatArray jInterleaved, jint frames, jint maxUnits) {
    if (handle == 0 || jInterleaved == nullptr || frames < 0 || maxUnits < 0) return -1;
    auto* state = reinterpret_cast<NativeEqState*>(handle);
    // Never read past the array: frames is held to what the array holds.
    const jsize len = env->GetArrayLength(jInterleaved);
    const int channels = state->channel_count > 0 ? state->channel_count : 1;
    int usable = frames;
    if (usable > static_cast<int>(len) / channels) usable = static_cast<int>(len) / channels;
    if (usable < 0) usable = 0;
    // Pure compute, no allocation, no JNI calls: a critical section, zero-copy where the VM allows.
    float* history = static_cast<float*>(env->GetPrimitiveArrayCritical(jInterleaved, nullptr));
    if (history == nullptr) return -1;
    const int remaining = eq_warm_from_history(state, history, usable, maxUnits);
    env->ReleasePrimitiveArrayCritical(jInterleaved, history, JNI_ABORT);   // read-only: nothing to copy back
    return static_cast<jint>(remaining);
}

static jint eqNativeFirTaps_impl(jlong handle) {
    if (handle == 0) return 0;
    return static_cast<jint>(eq_get_fir_taps(reinterpret_cast<const NativeEqState*>(handle)));
}

// ============================================================
// Engine-package symbols — com.voxmachinaaudio.player.audio
// ============================================================

// ---- Lifecycle ----

extern "C" JNIEXPORT jlong JNICALL
Java_com_voxmachinaaudio_player_audio_NativeEqBridge_nativeCreate(
        JNIEnv*, jobject, jint maxBands, jint channelCount, jint sampleRateHz) {
    return eqNativeCreate_impl(maxBands, channelCount, sampleRateHz);
}

extern "C" JNIEXPORT void JNICALL
Java_com_voxmachinaaudio_player_audio_NativeEqBridge_nativeDestroy(
        JNIEnv*, jobject, jlong handle) {
    eqNativeDestroy_impl(handle);
}

// ---- Configuration ----

extern "C" JNIEXPORT void JNICALL
Java_com_voxmachinaaudio_player_audio_NativeEqBridge_nativeConfigure(
        JNIEnv* env, jobject,
        jlong handle,
        jfloatArray jFrequencies, jfloatArray jGainsDb, jfloatArray jQValues,
        jintArray jFilterTypes, jbooleanArray jEnabled, jint bandCount,
        jfloat preampDb, jfloat headroomDb,
        jint mode) {
    eqNativeConfigure_impl(env, handle, jFrequencies, jGainsDb, jQValues,
                           jFilterTypes, jEnabled, bandCount, preampDb, headroomDb, mode);
}

// ---- Processing (hot path) ----

extern "C" JNIEXPORT void JNICALL
Java_com_voxmachinaaudio_player_audio_NativeEqBridge_nativeProcess(
        JNIEnv* env, jobject, jlong handle,
        jfloatArray jBuffer, jint sampleCount) {
    eqNativeProcess_impl(env, handle, jBuffer, sampleCount);
}

// ---- State reset ----

extern "C" JNIEXPORT void JNICALL
Java_com_voxmachinaaudio_player_audio_NativeEqBridge_nativeResetState(
        JNIEnv*, jobject, jlong handle) {
    eqNativeResetState_impl(handle);
}

// ---- Diagnostics ----

extern "C" JNIEXPORT jfloat JNICALL
Java_com_voxmachinaaudio_player_audio_NativeEqBridge_nativePeakGainDb(
        JNIEnv*, jobject, jlong handle) {
    return eqNativePeakGainDb_impl(handle);
}

extern "C" JNIEXPORT jfloat JNICALL
Java_com_voxmachinaaudio_player_audio_NativeEqBridge_nativeEffectivePreGainDb(
        JNIEnv*, jobject, jlong handle) {
    return eqNativeEffectivePreGainDb_impl(handle);
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_voxmachinaaudio_player_audio_NativeEqBridge_nativeIsFlat(
        JNIEnv*, jobject, jlong handle) {
    return eqNativeIsFlat_impl(handle);
}

extern "C" JNIEXPORT jint JNICALL
Java_com_voxmachinaaudio_player_audio_NativeEqBridge_nativeTailFrames(
        JNIEnv*, jobject, jlong handle) {
    return eqNativeTailFrames_impl(handle);
}

// ---- The graphic kernel hot swap (arch.DSP.1(c)(i)) ----

extern "C" JNIEXPORT jlong JNICALL
Java_com_voxmachinaaudio_player_audio_NativeEqBridge_nativePrepareGraphicPlan(
        JNIEnv* env, jobject,
        jint sampleRateHz, jint channelCount,
        jfloatArray jFrequencies, jfloatArray jGainsDb, jfloatArray jQValues,
        jintArray jFilterTypes, jbooleanArray jEnabled, jint bandCount,
        jfloat preampDb, jfloat headroomDb) {
    return eqNativePrepareGraphicPlan_impl(env, sampleRateHz, channelCount, jFrequencies, jGainsDb, jQValues,
                                           jFilterTypes, jEnabled, bandCount, preampDb, headroomDb);
}

extern "C" JNIEXPORT jfloat JNICALL
Java_com_voxmachinaaudio_player_audio_NativeEqBridge_nativePlanPeakGainDb(
        JNIEnv*, jobject, jlong plan) {
    return eqNativePlanPeakGainDb_impl(plan);
}

extern "C" JNIEXPORT void JNICALL
Java_com_voxmachinaaudio_player_audio_NativeEqBridge_nativeFreePlan(
        JNIEnv*, jobject, jlong plan) {
    eqNativeFreePlan_impl(plan);
}

extern "C" JNIEXPORT jint JNICALL
Java_com_voxmachinaaudio_player_audio_NativeEqBridge_nativeCommitGraphicPlan(
        JNIEnv* env, jobject, jlong handle, jlong plan, jlongArray outOld) {
    return eqNativeCommitGraphicPlan_impl(env, handle, plan, outOld);
}

extern "C" JNIEXPORT jint JNICALL
Java_com_voxmachinaaudio_player_audio_NativeEqBridge_nativeWarmFromHistory(
        JNIEnv* env, jobject, jlong handle, jfloatArray jInterleaved, jint frames, jint maxUnits) {
    return eqNativeWarmFromHistory_impl(env, handle, jInterleaved, frames, maxUnits);
}

extern "C" JNIEXPORT jint JNICALL
Java_com_voxmachinaaudio_player_audio_NativeEqBridge_nativeFirTaps(
        JNIEnv*, jobject, jlong handle) {
    return eqNativeFirTaps_impl(handle);
}

// ============================================================
// Heretical-package symbols — com.voxmachinaaudio.player.heretical.native
// Delegate to the same shared helpers above.
// DSP math is NOT forked — single source of truth.
// ============================================================

// ---- Lifecycle ----

extern "C" JNIEXPORT jlong JNICALL
Java_com_voxmachinaaudio_player_heretical_native_NativeEqBridge_nativeCreate(
        JNIEnv*, jobject, jint maxBands, jint channelCount, jint sampleRateHz) {
    return eqNativeCreate_impl(maxBands, channelCount, sampleRateHz);
}

extern "C" JNIEXPORT void JNICALL
Java_com_voxmachinaaudio_player_heretical_native_NativeEqBridge_nativeDestroy(
        JNIEnv*, jobject, jlong handle) {
    eqNativeDestroy_impl(handle);
}

// ---- Configuration ----

extern "C" JNIEXPORT void JNICALL
Java_com_voxmachinaaudio_player_heretical_native_NativeEqBridge_nativeConfigure(
        JNIEnv* env, jobject,
        jlong handle,
        jfloatArray jFrequencies, jfloatArray jGainsDb, jfloatArray jQValues,
        jintArray jFilterTypes, jbooleanArray jEnabled, jint bandCount,
        jfloat preampDb, jfloat headroomDb,
        jint mode) {
    eqNativeConfigure_impl(env, handle, jFrequencies, jGainsDb, jQValues,
                           jFilterTypes, jEnabled, bandCount, preampDb, headroomDb, mode);
}

// ---- Processing (hot path) ----

extern "C" JNIEXPORT void JNICALL
Java_com_voxmachinaaudio_player_heretical_native_NativeEqBridge_nativeProcess(
        JNIEnv* env, jobject, jlong handle,
        jfloatArray jBuffer, jint sampleCount) {
    eqNativeProcess_impl(env, handle, jBuffer, sampleCount);
}

// ---- State reset ----

extern "C" JNIEXPORT void JNICALL
Java_com_voxmachinaaudio_player_heretical_native_NativeEqBridge_nativeResetState(
        JNIEnv*, jobject, jlong handle) {
    eqNativeResetState_impl(handle);
}

// ---- Diagnostics ----

extern "C" JNIEXPORT jfloat JNICALL
Java_com_voxmachinaaudio_player_heretical_native_NativeEqBridge_nativePeakGainDb(
        JNIEnv*, jobject, jlong handle) {
    return eqNativePeakGainDb_impl(handle);
}

extern "C" JNIEXPORT jfloat JNICALL
Java_com_voxmachinaaudio_player_heretical_native_NativeEqBridge_nativeEffectivePreGainDb(
        JNIEnv*, jobject, jlong handle) {
    return eqNativeEffectivePreGainDb_impl(handle);
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_voxmachinaaudio_player_heretical_native_NativeEqBridge_nativeIsFlat(
        JNIEnv*, jobject, jlong handle) {
    return eqNativeIsFlat_impl(handle);
}

extern "C" JNIEXPORT jint JNICALL
Java_com_voxmachinaaudio_player_heretical_native_NativeEqBridge_nativeTailFrames(
        JNIEnv*, jobject, jlong handle) {
    return eqNativeTailFrames_impl(handle);
}

// ---- The graphic kernel hot swap (arch.DSP.1(c)(i)) ----

extern "C" JNIEXPORT jlong JNICALL
Java_com_voxmachinaaudio_player_heretical_native_NativeEqBridge_nativePrepareGraphicPlan(
        JNIEnv* env, jobject,
        jint sampleRateHz, jint channelCount,
        jfloatArray jFrequencies, jfloatArray jGainsDb, jfloatArray jQValues,
        jintArray jFilterTypes, jbooleanArray jEnabled, jint bandCount,
        jfloat preampDb, jfloat headroomDb) {
    return eqNativePrepareGraphicPlan_impl(env, sampleRateHz, channelCount, jFrequencies, jGainsDb, jQValues,
                                           jFilterTypes, jEnabled, bandCount, preampDb, headroomDb);
}

extern "C" JNIEXPORT jfloat JNICALL
Java_com_voxmachinaaudio_player_heretical_native_NativeEqBridge_nativePlanPeakGainDb(
        JNIEnv*, jobject, jlong plan) {
    return eqNativePlanPeakGainDb_impl(plan);
}

extern "C" JNIEXPORT void JNICALL
Java_com_voxmachinaaudio_player_heretical_native_NativeEqBridge_nativeFreePlan(
        JNIEnv*, jobject, jlong plan) {
    eqNativeFreePlan_impl(plan);
}

extern "C" JNIEXPORT jint JNICALL
Java_com_voxmachinaaudio_player_heretical_native_NativeEqBridge_nativeCommitGraphicPlan(
        JNIEnv* env, jobject, jlong handle, jlong plan, jlongArray outOld) {
    return eqNativeCommitGraphicPlan_impl(env, handle, plan, outOld);
}

extern "C" JNIEXPORT jint JNICALL
Java_com_voxmachinaaudio_player_heretical_native_NativeEqBridge_nativeWarmFromHistory(
        JNIEnv* env, jobject, jlong handle, jfloatArray jInterleaved, jint frames, jint maxUnits) {
    return eqNativeWarmFromHistory_impl(env, handle, jInterleaved, frames, maxUnits);
}

extern "C" JNIEXPORT jint JNICALL
Java_com_voxmachinaaudio_player_heretical_native_NativeEqBridge_nativeFirTaps(
        JNIEnv*, jobject, jlong handle) {
    return eqNativeFirTaps_impl(handle);
}
