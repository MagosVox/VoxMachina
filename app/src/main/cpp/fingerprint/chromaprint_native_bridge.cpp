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
 * JNI bridge for the vendored Chromaprint library (AcoustID audio
 * fingerprinting, LGPL 2.1 — `third_party/fingerprint/chromaprint/upstream`,
 * pinned v1.5.1, built against the bundled KissFFT backend — see
 * `CMakeLists.txt`'s `vox_chromaprint_core` target for the exact compiled
 * subset). Compiled into its OWN dynamically-linked shared library
 * (`voxmachina_chromaprint`), separate from the main transport `.so` —
 * mirrors the existing `voxmachina_ffmpeg` precedent: each LGPL native lib
 * ships standalone so a listener can substitute their own build.
 *
 * Handle-based API, mirrors `resampler_jni.cpp` / `dsd_decimator_jni.cpp`:
 *   nativeCreate()                          -> jlong (ChromaprintContext*)
 *   nativeStart(handle, sampleRate, ch)     -> jboolean
 *   nativeFeed(handle, pcm16, length)       -> jboolean
 *   nativeFinish(handle)                    -> jboolean
 *   nativeGetFingerprint(handle)            -> jstring (compact base64 form
 *                                               — the AcoustID lookup
 *                                               fingerprint string)
 *   nativeDestroy(handle)                   -> void
 *
 * **Ownership contract** (mirrors every other handle-based bridge in this
 * tree — `jni_fd_ownership_charter` does not apply here; no fd crosses,
 * this is a plain opaque-pointer handle). `nativeCreate()` allocates via
 * `chromaprint_new()`; the JVM caller owns the handle from that point and
 * MUST call `nativeDestroy()` exactly once, even on a failed/aborted
 * attempt — no other path frees it. A handle of 0 (or any native-side null)
 * is treated as a no-op by every method (defensive null-check, matching
 * `NativeResamplerBridge`'s idiom).
 *
 * **This bridge does NOT downmix or resample the input itself.** Chromaprint's own
 * `AudioProcessor` (`audio_processor.cpp`, compiled into
 * `vox_chromaprint_core`) downmixes an arbitrary channel count to mono and
 * resamples to its internal target rate (11025 Hz) INSIDE
 * `chromaprint_start()`/`chromaprint_feed()` — confirmed by reading
 * `audio_processor.h`/`.cpp` and the public API doc in `chromaprint.h`
 * ("The audio can have any sampling rate and any number of channels").
 * This bridge therefore passes the DECODE-NATIVE sample rate and channel
 * count exactly as they come off the tapped loudness decode, and int16 PCM
 * at that same native rate/channel layout — never a second,
 * independently-built resampler/downmixer duplicating logic the vendored
 * library already owns, tests, and correctly performs. The Kotlin-side tap
 * ([com.voxmachinaaudio.player.audio.fingerprint.ChromaprintFingerprinter])
 * only does the int16 conversion (float32 -> int16, matching Chromaprint's
 * own documented input contract) and the ~120s frame cap.
 */
#include "chromaprint.h"

#include <jni.h>
#include <android/log.h>
#include <cstdint>

#define LOG_TAG "ChromaprintJNI"
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

static inline ChromaprintContext* HandleToCtx(jlong handle) {
    return reinterpret_cast<ChromaprintContext*>(handle);
}

extern "C" {

JNIEXPORT jlong JNICALL
Java_com_voxmachinaaudio_player_audio_fingerprint_ChromaprintNativeBridge_nativeCreate(
        JNIEnv* /*env*/, jobject /*thiz*/) {
    ChromaprintContext* ctx = chromaprint_new(CHROMAPRINT_ALGORITHM_DEFAULT);
    if (!ctx) {
        LOGE("chromaprint_new failed");
    }
    return reinterpret_cast<jlong>(ctx);
}

JNIEXPORT jboolean JNICALL
Java_com_voxmachinaaudio_player_audio_fingerprint_ChromaprintNativeBridge_nativeStart(
        JNIEnv* /*env*/, jobject /*thiz*/, jlong handle, jint sampleRate, jint numChannels) {
    auto* ctx = HandleToCtx(handle);
    if (!ctx) return JNI_FALSE;
    if (!chromaprint_start(ctx, sampleRate, numChannels)) {
        LOGE("chromaprint_start(%d, %d) failed", sampleRate, numChannels);
        return JNI_FALSE;
    }
    return JNI_TRUE;
}

JNIEXPORT jboolean JNICALL
Java_com_voxmachinaaudio_player_audio_fingerprint_ChromaprintNativeBridge_nativeFeed(
        JNIEnv* env, jobject /*thiz*/, jlong handle, jshortArray pcm, jint length) {
    auto* ctx = HandleToCtx(handle);
    if (!ctx || !pcm) return JNI_FALSE;
    if (length <= 0) return JNI_TRUE;  // nothing to feed is not a failure

    // Defensive over-read guard — clamp the caller-supplied length to the ARRAY's
    // actual element count before it ever reaches chromaprint_feed. The
    // Kotlin side always passes pcm16.size (ChromaprintFingerprinter's own
    // toInt16 output), so this should never trigger in practice — but this
    // bridge has no way to verify that invariant holds at every future call
    // site, and a mismatched length would otherwise let chromaprint_feed
    // read past the JNI array's backing buffer.
    const jsize arrayLength = env->GetArrayLength(pcm);
    const jint clampedLength = (length > arrayLength) ? arrayLength : length;
    if (clampedLength <= 0) return JNI_TRUE;

    jshort* data = env->GetShortArrayElements(pcm, nullptr);
    if (!data) {
        LOGE("Failed to get PCM array elements");
        return JNI_FALSE;
    }

    // jshort is a signed 16-bit type on every ABI this project targets
    // (arm64-v8a / x86_64 JNI headers) — safe to alias to int16_t, exactly
    // as chromaprint_feed's own documented contract ("16-bit signed
    // integers in native byte-order") expects.
    static_assert(sizeof(jshort) == sizeof(int16_t), "jshort must be 16-bit to alias int16_t");
    const int result = chromaprint_feed(ctx, reinterpret_cast<const int16_t*>(data), clampedLength);

    env->ReleaseShortArrayElements(pcm, data, JNI_ABORT);  // input not modified, no writeback needed

    if (!result) {
        LOGE("chromaprint_feed failed for %d samples", clampedLength);
        return JNI_FALSE;
    }
    return JNI_TRUE;
}

JNIEXPORT jboolean JNICALL
Java_com_voxmachinaaudio_player_audio_fingerprint_ChromaprintNativeBridge_nativeFinish(
        JNIEnv* /*env*/, jobject /*thiz*/, jlong handle) {
    auto* ctx = HandleToCtx(handle);
    if (!ctx) return JNI_FALSE;
    if (!chromaprint_finish(ctx)) {
        LOGE("chromaprint_finish failed");
        return JNI_FALSE;
    }
    return JNI_TRUE;
}

JNIEXPORT jstring JNICALL
Java_com_voxmachinaaudio_player_audio_fingerprint_ChromaprintNativeBridge_nativeGetFingerprint(
        JNIEnv* env, jobject /*thiz*/, jlong handle) {
    auto* ctx = HandleToCtx(handle);
    if (!ctx) return nullptr;

    char* fingerprint = nullptr;
    if (!chromaprint_get_fingerprint(ctx, &fingerprint) || !fingerprint) {
        LOGE("chromaprint_get_fingerprint failed");
        return nullptr;
    }

    jstring result = env->NewStringUTF(fingerprint);
    chromaprint_dealloc(fingerprint);
    return result;
}

JNIEXPORT void JNICALL
Java_com_voxmachinaaudio_player_audio_fingerprint_ChromaprintNativeBridge_nativeDestroy(
        JNIEnv* /*env*/, jobject /*thiz*/, jlong handle) {
    auto* ctx = HandleToCtx(handle);
    if (ctx) chromaprint_free(ctx);
}

} // extern "C"
