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
 * JNI bridge for FLAC decoder wrapper.
 *
 * Doctrine anchor: jni_fd_ownership_charter.md
 *
 * FD ownership contract:
 *   - Kotlin calls ContentResolver.openFileDescriptor().detachFd()
 *   - The detached FD is passed to nativeOpenFromFd()
 *   - Native takes ownership of the FD once nativeOpenFromFd has entered C++;
 *     the FLAC wrapper performs `dup`-then-`close` of the detached FD as its
 *     first act (see flac_decoder_wrapper.cpp), so on every success or failure
 *     branch the caller's FD is consumed before return.
 *   - Bridge-side reclaim: on the pre-entry VM-throwable path (e.g.
 *     UnsatisfiedLinkError raised before nativeOpenFromFd executes),
 *     native did NOT take ownership; FlacNativeBridge.openFromFd reclaims
 *     the detached FD via the safeNative onError hook.
 *   - Kotlin MUST NOT touch the FD after detachFd() on any other path.
 *   - This eliminates double-close and FD leak risks.
 *
 * Heretical fork:
 *   Shared *_impl() helpers extracted so both the engine-package
 *   (audio.decode.*) and heretical-package (heretical.decode.*) entry
 *   points delegate to the same C++ decode core — no decode logic is
 *   duplicated.  The GetSourceInfo and ReadFrames / ReadFramesInteger impls
 *   accept the target JNI class name as a parameter so each symbol block
 *   constructs the correct Kotlin data class for its own package.
 *
 * Stream ownership:
 *   nativeOpenFromStream takes a Kotlin-owned numeric handle into
 *   network.stream.StreamHandleRegistry — NOT an FD. Native never dups,
 *   closes, or otherwise takes ownership of anything; see
 *   flac_decoder_wrapper.cpp's OpenFromStream for the full contract.
 *   Engine-package only — the heretical fork does not gain this symbol.
 */
#include <jni.h>
#include <android/log.h>

#include <algorithm>
#include <cstdlib>
#include <string>

#include "handle_registry.h"
#include "third_party/codecs/flac/wrapper/flac_decoder_wrapper.h"

namespace {

// Each JNI thread has private g_flac_last_error via thread_local.
// Concurrent FLAC decoder instances on different threads are supported —
// error diagnostics isolate per-thread. JNI entry points reset to empty
// at start of body (via SetLastError("")) to prevent stale-error reuse
// across JVM thread reuse on Dispatchers.IO pool.
thread_local std::string g_flac_last_error = "flac_native_idle";

void SetLastError(const std::string& error) {
    g_flac_last_error = error;
}

std::string GetLastError() {
    return g_flac_last_error;
}

// Opaque handle IDs replace raw reinterpret_cast<jlong>(ptr).
// Per-handle mutex serializes concurrent read/close from producer + engine threads.
voxmachina::HandleRegistry<voxmachina::flac::FlacDecoderWrapper>& FlacRegistry() {
    static voxmachina::HandleRegistry<voxmachina::flac::FlacDecoderWrapper> instance;
    return instance;
}

}  // namespace

// ============================================================
// Lockstep helper — engine-package only.
// Called from seal_check.cpp JNI_OnLoad to crash-on-load on
// constructor signature mismatch rather than NoSuchMethodError.
// The heretical-package FlacNativeSourceInfo is NOT asserted here:
// it belongs to a separately classloaded codepath and may not be
// present at .so load time.
// ============================================================

extern "C" void VoxMachinaFlacAssertSourceInfoLockstep(JNIEnv* env) {
    if (env == nullptr) {
        __android_log_assert(
            "FlacNativeSourceInfoLockstep",
            "VoxMachinaFlacJni",
            "lockstep: env null; FLAC bridge cannot self-test"
        );
        return;
    }
    jclass cls = env->FindClass("com/voxmachinaaudio/player/audio/decode/FlacNativeSourceInfo");
    if (cls == nullptr) {
        if (env->ExceptionCheck()) env->ExceptionClear();
        __android_log_print(ANDROID_LOG_FATAL, "VoxMachinaFlacJni",
            "lockstep: FlacNativeSourceInfo class not found");
        abort();
    }
    jmethodID ctor = env->GetMethodID(
        cls,
        "<init>",
        "(Ljava/lang/String;Ljava/lang/String;IIIJFFFFLjava/lang/String;Ljava/lang/String;Ljava/lang/String;Ljava/lang/Integer;)V"
    );
    if (ctor == nullptr) {
        if (env->ExceptionCheck()) env->ExceptionClear();
        env->DeleteLocalRef(cls);
        __android_log_print(ANDROID_LOG_FATAL, "VoxMachinaFlacJni",
            "lockstep: FlacNativeSourceInfo ctor signature mismatch");
        abort();
    }
    env->DeleteLocalRef(cls);
}

// ============================================================
// Shared implementation helpers — called by BOTH symbol sets.
// Not exported; static linkage keeps them translation-unit local.
//
// GetSourceInfo and ReadFrames / ReadFramesInteger accept the JNI
// class name of the result type so each caller block resolves its
// own package's Kotlin data class (engine vs heretical).  All other
// helpers are package-agnostic and need no such parameter.
// ============================================================

static jboolean flacNativeIsFlacDecoderAvailable_impl() {
    SetLastError("");
    return JNI_TRUE;
}

static jlong flacNativeOpenFromFd_impl(jint detached_fd) {
    SetLastError("");
    auto* decoder = new voxmachina::flac::FlacDecoderWrapper();
    std::string error;
    if (!decoder->OpenFromFd(static_cast<int>(detached_fd), &error)) {
        SetLastError(error.empty() ? "flac_open_failed" : error);
        delete decoder;
        return 0;
    }

    SetLastError("");
    return static_cast<jlong>(FlacRegistry().Register(decoder));
}

// streamHandle is a Kotlin-owned key
// into StreamHandleRegistry — NOT an FD. No dup/close, no FD ownership: the
// wrapper only ever holds the numeric handle (see flac_decoder_wrapper.cpp's
// OpenFromStream KDoc). Engine-package only —
// the heretical fork does not gain a stream entry point.
static jlong flacNativeOpenFromStream_impl(JNIEnv* env, jlong stream_handle) {
    SetLastError("");
    auto* decoder = new voxmachina::flac::FlacDecoderWrapper();
    std::string error;
    if (!decoder->OpenFromStream(env, static_cast<int64_t>(stream_handle), &error)) {
        SetLastError(error.empty() ? "flac_stream_open_failed" : error);
        delete decoder;
        return 0;
    }

    SetLastError("");
    return static_cast<jlong>(FlacRegistry().Register(decoder));
}

// source_info_class_name: JNI slash-separated FQCN of the SourceInfo data class
// to construct.  Engine callers pass "com/voxmachinaaudio/player/audio/decode/FlacNativeSourceInfo";
// heretical callers pass "com/voxmachinaaudio/player/heretical/decode/FlacNativeSourceInfo".
static jobject flacNativeGetSourceInfo_impl(
    JNIEnv* env,
    jlong handle,
    const char* source_info_class_name
) {
    SetLastError("");
    auto guard = FlacRegistry().Acquire(static_cast<int64_t>(handle));
    auto* decoder = guard.get();
    if (decoder == nullptr) {
        SetLastError("flac_handle_invalid");
        return nullptr;
    }

    const auto& info = decoder->SourceInfo();

    jclass result_class = env->FindClass(source_info_class_name);
    if (result_class == nullptr) {
        SetLastError("flac_jni_source_class_missing");
        return nullptr;
    }

    // Signature: (String containerFormat, String codecName, int sampleRate,
    //             int channels, int bitDepth, long totalSamples,
    //             float rgTrackGainDb, float rgAlbumGainDb,
    //             float rgTrackPeakLinear, float rgAlbumPeakLinear,
    //             String title, String artist, String album, Integer year)V
    // 4 float RG fields.
    // 3 String tag fields + 1 boxed Integer year (nullable).
    // MUST stay in lockstep with FlacNativeSourceInfo Kotlin data class order.
    jmethodID ctor = env->GetMethodID(
        result_class,
        "<init>",
        "(Ljava/lang/String;Ljava/lang/String;IIIJFFFFLjava/lang/String;Ljava/lang/String;Ljava/lang/String;Ljava/lang/Integer;)V"
    );
    if (ctor == nullptr) {
        SetLastError("flac_jni_source_ctor_missing");
        env->DeleteLocalRef(result_class);
        return nullptr;
    }

    auto utf8_or_empty = [&](const std::string& s) -> jstring {
        // Defensive: NewStringUTF requires modified UTF-8. On invalid bytes (e.g. CP1252
        // tagged FLAC), fall back to empty string — matches absent-sentinel behavior.
        // Best-effort gate: scan for embedded null bytes (would truncate the modified-UTF-8 string mid-codepoint). Other invalid sequences are caught by NewStringUTF + ExceptionCheck below. We cannot fully validate
        // modified UTF-8 here, but emptying clearly-invalid bytes prevents JVM crash.
        for (unsigned char c : s) {
            if (c == 0) {
                return env->NewStringUTF("");
            }
        }
        jstring js = env->NewStringUTF(s.c_str());
        if (env->ExceptionCheck()) {
            env->ExceptionClear();
            return env->NewStringUTF("");
        }
        return js;
    };

    jstring container = utf8_or_empty(info.container_format);
    jstring codec = utf8_or_empty(info.codec_name);
    jstring jtitle = utf8_or_empty(info.title);
    jstring jartist = utf8_or_empty(info.artist);
    jstring jalbum = utf8_or_empty(info.album);

    jobject jyear = nullptr;
    if (info.year_present) {
        jclass int_cls = env->FindClass("java/lang/Integer");
        if (int_cls != nullptr) {
            jmethodID int_ctor = env->GetMethodID(int_cls, "<init>", "(I)V");
            if (int_ctor != nullptr) {
                jyear = env->NewObject(int_cls, int_ctor, static_cast<jint>(info.year_value));
            }
            env->DeleteLocalRef(int_cls);
        }
    }

    jobject result = env->NewObject(
        result_class,
        ctor,
        container,
        codec,
        static_cast<jint>(info.sample_rate_hz),
        static_cast<jint>(info.channels),
        static_cast<jint>(info.bit_depth),
        static_cast<jlong>(info.total_samples),
        static_cast<jfloat>(info.rg_track_gain_db),
        static_cast<jfloat>(info.rg_album_gain_db),
        static_cast<jfloat>(info.rg_track_peak_linear),
        static_cast<jfloat>(info.rg_album_peak_linear),
        jtitle,
        jartist,
        jalbum,
        jyear
    );

    env->DeleteLocalRef(container);
    env->DeleteLocalRef(codec);
    env->DeleteLocalRef(jtitle);
    env->DeleteLocalRef(jartist);
    env->DeleteLocalRef(jalbum);
    if (jyear != nullptr) env->DeleteLocalRef(jyear);
    env->DeleteLocalRef(result_class);

    if (result == nullptr) {
        SetLastError("flac_jni_source_alloc_failed");
        return nullptr;
    }

    SetLastError("");
    return result;
}

// read_result_class_name: JNI slash-separated FQCN of FlacNativeReadResult.
// Engine callers pass "com/voxmachinaaudio/player/audio/decode/FlacNativeReadResult";
// heretical callers pass "com/voxmachinaaudio/player/heretical/decode/FlacNativeReadResult".
static jobject flacNativeReadFrames_impl(
    JNIEnv* env,
    jlong handle,
    jint max_frames,
    const char* read_result_class_name
) {
    SetLastError("");
    auto guard = FlacRegistry().Acquire(static_cast<int64_t>(handle));
    auto* decoder = guard.get();
    if (decoder == nullptr) {
        SetLastError("flac_handle_invalid");
        return nullptr;
    }

    voxmachina::flac::FlacDecodeChunk chunk;
    std::string error;
    if (!decoder->ReadFrames(static_cast<size_t>(std::max(1, max_frames)), &chunk, &error)) {
        SetLastError(error.empty() ? "flac_read_failed" : error);
        return nullptr;
    }

    const jsize float_count = static_cast<jsize>(chunk.pcm_float_interleaved.size());
    jfloatArray pcm_array = env->NewFloatArray(float_count);
    if (pcm_array == nullptr) {
        SetLastError("flac_jni_pcm_alloc_failed");
        return nullptr;
    }

    if (float_count > 0) {
        env->SetFloatArrayRegion(pcm_array, 0, float_count, chunk.pcm_float_interleaved.data());
    }

    jclass result_class = env->FindClass(read_result_class_name);
    if (result_class == nullptr) {
        SetLastError("flac_jni_read_class_missing");
        env->DeleteLocalRef(pcm_array);
        return nullptr;
    }

    jmethodID ctor = env->GetMethodID(result_class, "<init>", "([FIIIIJZ)V");
    if (ctor == nullptr) {
        SetLastError("flac_jni_read_ctor_missing");
        env->DeleteLocalRef(pcm_array);
        env->DeleteLocalRef(result_class);
        return nullptr;
    }

    jobject result = env->NewObject(
        result_class,
        ctor,
        pcm_array,
        static_cast<jint>(chunk.frame_count),
        static_cast<jint>(chunk.sample_rate_hz),
        static_cast<jint>(chunk.channels),
        static_cast<jint>(chunk.bit_depth),
        static_cast<jlong>(chunk.presentation_time_us),
        static_cast<jboolean>(chunk.end_of_stream ? JNI_TRUE : JNI_FALSE)
    );

    env->DeleteLocalRef(pcm_array);
    env->DeleteLocalRef(result_class);

    if (result == nullptr) {
        SetLastError("flac_jni_read_alloc_failed");
        return nullptr;
    }

    SetLastError("");
    return result;
}

// integer_read_result_class_name: JNI slash-separated FQCN of FlacNativeIntegerReadResult.
// Engine callers pass "com/voxmachinaaudio/player/audio/decode/FlacNativeIntegerReadResult";
// heretical callers pass "com/voxmachinaaudio/player/heretical/decode/FlacNativeIntegerReadResult".
static jobject flacNativeReadFramesInteger_impl(
    JNIEnv* env,
    jlong handle,
    jint max_frames,
    const char* integer_read_result_class_name
) {
    SetLastError("");
    auto guard = FlacRegistry().Acquire(static_cast<int64_t>(handle));
    auto* decoder = guard.get();
    if (decoder == nullptr) {
        SetLastError("flac_handle_invalid");
        return nullptr;
    }

    voxmachina::flac::FlacIntegerDecodeChunk chunk;
    std::string error;
    if (!decoder->ReadFramesInteger(static_cast<size_t>(std::max(1, max_frames)), &chunk, &error)) {
        SetLastError(error.empty() ? "flac_read_integer_failed" : error);
        return nullptr;
    }

    const jsize byte_count = static_cast<jsize>(chunk.pcm_bytes.size());
    jbyteArray pcm_array = env->NewByteArray(byte_count);
    if (pcm_array == nullptr) {
        SetLastError("flac_jni_pcm_integer_alloc_failed");
        return nullptr;
    }

    if (byte_count > 0) {
        env->SetByteArrayRegion(pcm_array, 0, byte_count,
            reinterpret_cast<const jbyte*>(chunk.pcm_bytes.data()));
    }

    jclass result_class = env->FindClass(integer_read_result_class_name);
    if (result_class == nullptr) {
        SetLastError("flac_jni_integer_read_class_missing");
        env->DeleteLocalRef(pcm_array);
        return nullptr;
    }

    // Constructor: ([BIIIIIJZ)V
    // pcmBytes, frameCount, sampleRate, channels, bitDepth, bytesPerSample, presentationTimeUs, endOfStream
    jmethodID ctor = env->GetMethodID(result_class, "<init>", "([BIIIIIJZ)V");
    if (ctor == nullptr) {
        SetLastError("flac_jni_integer_read_ctor_missing");
        env->DeleteLocalRef(pcm_array);
        env->DeleteLocalRef(result_class);
        return nullptr;
    }

    jobject result = env->NewObject(
        result_class,
        ctor,
        pcm_array,
        static_cast<jint>(chunk.frame_count),
        static_cast<jint>(chunk.sample_rate_hz),
        static_cast<jint>(chunk.channels),
        static_cast<jint>(chunk.bit_depth),
        static_cast<jint>(chunk.bytes_per_sample),
        static_cast<jlong>(chunk.presentation_time_us),
        static_cast<jboolean>(chunk.end_of_stream ? JNI_TRUE : JNI_FALSE)
    );

    env->DeleteLocalRef(pcm_array);
    env->DeleteLocalRef(result_class);

    if (result == nullptr) {
        SetLastError("flac_jni_integer_read_alloc_failed");
        return nullptr;
    }

    SetLastError("");
    return result;
}

static jboolean flacNativeSeekToUs_impl(jlong handle, jlong position_us) {
    SetLastError("");
    auto guard = FlacRegistry().Acquire(static_cast<int64_t>(handle));
    auto* decoder = guard.get();
    if (decoder == nullptr) {
        SetLastError("flac_handle_invalid");
        return JNI_FALSE;
    }

    std::string error;
    const bool success = decoder->SeekToUs(static_cast<int64_t>(position_us), &error);
    if (!success) {
        SetLastError(error.empty() ? "flac_seek_failed" : error);
        return JNI_FALSE;
    }

    SetLastError("");
    return JNI_TRUE;
}

static jboolean flacNativeClose_impl(jlong handle) {
    SetLastError("");
    // Destroy blocks until any in-flight Acquire guard releases, then
    // deletes the decoder (destructor calls Close()). Idempotent.
    return FlacRegistry().Destroy(static_cast<int64_t>(handle)) ? JNI_TRUE : JNI_FALSE;
}

static jstring flacNativeGetLastError_impl(JNIEnv* env) {
    // Snapshot first, then clear: this is a read-and-consume entry point.
    // Resetting before the read would always yield empty.
    const std::string error = GetLastError();
    SetLastError("");
    return env->NewStringUTF(error.c_str());
}

// ============================================================
// Engine-package symbols — com.voxmachinaaudio.player.audio.decode
// ============================================================

extern "C" JNIEXPORT jboolean JNICALL
Java_com_voxmachinaaudio_player_audio_decode_FlacNativeBridge_nativeIsFlacDecoderAvailable(
    JNIEnv*,
    jobject
) {
    return flacNativeIsFlacDecoderAvailable_impl();
}

extern "C" JNIEXPORT jlong JNICALL
Java_com_voxmachinaaudio_player_audio_decode_FlacNativeBridge_nativeOpenFromFd(
    JNIEnv*,
    jobject,
    jint detached_fd
) {
    return flacNativeOpenFromFd_impl(detached_fd);
}

extern "C" JNIEXPORT jlong JNICALL
Java_com_voxmachinaaudio_player_audio_decode_FlacNativeBridge_nativeOpenFromStream(
    JNIEnv* env,
    jobject,
    jlong stream_handle
) {
    return flacNativeOpenFromStream_impl(env, stream_handle);
}

extern "C" JNIEXPORT jobject JNICALL
Java_com_voxmachinaaudio_player_audio_decode_FlacNativeBridge_nativeGetSourceInfo(
    JNIEnv* env,
    jobject,
    jlong handle
) {
    return flacNativeGetSourceInfo_impl(
        env, handle,
        "com/voxmachinaaudio/player/audio/decode/FlacNativeSourceInfo"
    );
}

extern "C" JNIEXPORT jobject JNICALL
Java_com_voxmachinaaudio_player_audio_decode_FlacNativeBridge_nativeReadFrames(
    JNIEnv* env,
    jobject,
    jlong handle,
    jint max_frames
) {
    return flacNativeReadFrames_impl(
        env, handle, max_frames,
        "com/voxmachinaaudio/player/audio/decode/FlacNativeReadResult"
    );
}

extern "C" JNIEXPORT jobject JNICALL
Java_com_voxmachinaaudio_player_audio_decode_FlacNativeBridge_nativeReadFramesInteger(
    JNIEnv* env,
    jobject,
    jlong handle,
    jint max_frames
) {
    return flacNativeReadFramesInteger_impl(
        env, handle, max_frames,
        "com/voxmachinaaudio/player/audio/decode/FlacNativeIntegerReadResult"
    );
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_voxmachinaaudio_player_audio_decode_FlacNativeBridge_nativeSeekToUs(
    JNIEnv*,
    jobject,
    jlong handle,
    jlong position_us
) {
    return flacNativeSeekToUs_impl(handle, position_us);
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_voxmachinaaudio_player_audio_decode_FlacNativeBridge_nativeClose(
    JNIEnv*,
    jobject,
    jlong handle
) {
    return flacNativeClose_impl(handle);
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_voxmachinaaudio_player_audio_decode_FlacNativeBridge_nativeGetLastError(
    JNIEnv* env,
    jobject
) {
    return flacNativeGetLastError_impl(env);
}

// ============================================================
// Heretical-package symbols — com.voxmachinaaudio.player.heretical.decode
// Delegate to the same shared helpers above.
// Decode logic is NOT forked — single source of truth via FlacRegistry().
//
// nativeReadFramesInteger IS forked here for symmetry: the heretical caller
// does not use the integer passthrough path in normal operation, but the
// symbol is present so the heretical FlacNativeBridge Kotlin class can mirror
// the engine class's full API contract without linker surprises on reflection.
// ============================================================

extern "C" JNIEXPORT jboolean JNICALL
Java_com_voxmachinaaudio_player_heretical_decode_FlacNativeBridge_nativeIsFlacDecoderAvailable(
    JNIEnv*,
    jobject
) {
    return flacNativeIsFlacDecoderAvailable_impl();
}

extern "C" JNIEXPORT jlong JNICALL
Java_com_voxmachinaaudio_player_heretical_decode_FlacNativeBridge_nativeOpenFromFd(
    JNIEnv*,
    jobject,
    jint detached_fd
) {
    return flacNativeOpenFromFd_impl(detached_fd);
}

extern "C" JNIEXPORT jobject JNICALL
Java_com_voxmachinaaudio_player_heretical_decode_FlacNativeBridge_nativeGetSourceInfo(
    JNIEnv* env,
    jobject,
    jlong handle
) {
    return flacNativeGetSourceInfo_impl(
        env, handle,
        "com/voxmachinaaudio/player/heretical/decode/FlacNativeSourceInfo"
    );
}

extern "C" JNIEXPORT jobject JNICALL
Java_com_voxmachinaaudio_player_heretical_decode_FlacNativeBridge_nativeReadFrames(
    JNIEnv* env,
    jobject,
    jlong handle,
    jint max_frames
) {
    return flacNativeReadFrames_impl(
        env, handle, max_frames,
        "com/voxmachinaaudio/player/heretical/decode/FlacNativeReadResult"
    );
}

extern "C" JNIEXPORT jobject JNICALL
Java_com_voxmachinaaudio_player_heretical_decode_FlacNativeBridge_nativeReadFramesInteger(
    JNIEnv* env,
    jobject,
    jlong handle,
    jint max_frames
) {
    return flacNativeReadFramesInteger_impl(
        env, handle, max_frames,
        "com/voxmachinaaudio/player/heretical/decode/FlacNativeIntegerReadResult"
    );
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_voxmachinaaudio_player_heretical_decode_FlacNativeBridge_nativeSeekToUs(
    JNIEnv*,
    jobject,
    jlong handle,
    jlong position_us
) {
    return flacNativeSeekToUs_impl(handle, position_us);
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_voxmachinaaudio_player_heretical_decode_FlacNativeBridge_nativeClose(
    JNIEnv*,
    jobject,
    jlong handle
) {
    return flacNativeClose_impl(handle);
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_voxmachinaaudio_player_heretical_decode_FlacNativeBridge_nativeGetLastError(
    JNIEnv* env,
    jobject
) {
    return flacNativeGetLastError_impl(env);
}
