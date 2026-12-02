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
 * JNI bridge for FfmpegDecoderWrapper.
 *
 * Doctrine anchor: jni_fd_ownership_charter.md
 *
 * FD ownership contract:
 *   - Kotlin calls ContentResolver.openFileDescriptor().detachFd()
 *   - The detached FD is passed to nativeOpenFromFd()
 *   - Native layer takes sole ownership of the FD once nativeOpenFromFd
 *     has entered C++; every failure branch inside OpenFromFd closes the
 *     FD before returning, and nativeClose() destroys the decoder (the
 *     destructor calls ::close(fd) on success paths).
 *   - Bridge-side reclaim: on the pre-entry VM-throwable path (e.g.
 *     UnsatisfiedLinkError raised before nativeOpenFromFd executes),
 *     native did NOT take ownership; FfmpegNativeBridge.openFromFd
 *     reclaims the detached FD via the safeNative onError hook.
 *   - Kotlin MUST NOT touch the FD after detachFd() on any other path.
 *   - This eliminates double-close and FD leak risks
 *
 * Error model: each JNI thread has its own thread_local g_ffmpeg_last_error.
 * Concurrent FFmpeg decoder instances on different threads are supported —
 * error diagnostics isolate per-thread. JNI entry points reset to empty at
 * start of body (via SetLastError("")) to prevent stale-error reuse across
 * JVM thread reuse on Dispatchers.IO pool.
 *
 * Heretical fork:
 *   Shared *_impl() helpers extracted so both the engine-package
 *   (audio.decode.*) and heretical-package (heretical.decode.*) entry
 *   points delegate to the same C++ decode core — no decode logic is
 *   duplicated.  The GetSourceInfo and ReadFrames impls accept the target
 *   JNI class name as a parameter so each symbol block constructs the
 *   correct Kotlin data class for its own package.
 *
 *   JNI_OnLoad lockstep self-test asserts BOTH packages' FfmpegNativeSourceInfo
 *   classes against the one constructor signature (kSourceInfoCtorSignature).
 *
 *   Integer path (nativeIsIntegerEligible / nativeReadFramesInteger) IS forked into
 *   the heretical block — both symbol blocks
 *   delegate to the same package-agnostic *_impl() helpers, constructing their own
 *   package's FfmpegNativeIntegerReadResult. This serves WAV/ALAC (and other
 *   integer-native FFmpeg codecs) untouched passthrough on the PENITENT path.
 */
#include <jni.h>
#include <android/log.h>

#include <algorithm>
#include <cstdlib>
#include <string>

#include "handle_registry.h"
#include "third_party/codecs/ffmpeg/wrapper/ffmpeg_decoder_wrapper.h"
#include "third_party/codecs/ffmpeg/wrapper/ffmpeg_payload_witness.h"

namespace {

thread_local std::string g_ffmpeg_last_error = "ffmpeg_native_idle";

void SetLastError(const std::string& error) {
    g_ffmpeg_last_error = error;
}

std::string GetLastError() {
    return g_ffmpeg_last_error;
}

// Opaque handle IDs replace raw reinterpret_cast<jlong>(ptr).
// Separate .so (voxmachina_ffmpeg) — own static registry instance.
voxmachina::HandleRegistry<voxmachina::ffmpeg::FfmpegDecoderWrapper>& FfmpegRegistry() {
    static voxmachina::HandleRegistry<voxmachina::ffmpeg::FfmpegDecoderWrapper> instance;
    return instance;
}

// The one constructor signature of both FfmpegNativeSourceInfo classes (engine and heretical
// packages), in field order: codecName, containerFormat, sampleRate, channels, totalFrames,
// durationUs, bitDepth, initialPadding, trailingPadding, bitrateBps, the four ReplayGain floats,
// title, artist, album, year (boxed Integer, nullable), profile. Read by JNI_OnLoad's check for
// both classes and by GetSourceInfo; MUST stay in lockstep with both Kotlin data classes.
constexpr const char* kSourceInfoCtorSignature =
    "(Ljava/lang/String;Ljava/lang/String;IIJJIIIIFFFFLjava/lang/String;Ljava/lang/String;"
    "Ljava/lang/String;Ljava/lang/Integer;I)V";

constexpr const char* kSourceInfoClasses[] = {
    "com/voxmachinaaudio/player/audio/decode/FfmpegNativeSourceInfo",
    "com/voxmachinaaudio/player/heretical/decode/FfmpegNativeSourceInfo",
};

}  // namespace

// ============================================================
// JNI_OnLoad self-test asserts that BOTH FfmpegNativeSourceInfo classes (engine
// and heretical packages) and their constructors remain in lockstep with the
// JNI emit signature (kSourceInfoCtorSignature). Mismatch = crash-on-load rather
// than silent UnsatisfiedLinkError or NoSuchMethodError at first probe.
// ============================================================

extern "C" JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM* vm, void*) {
    JNIEnv* env = nullptr;
    if (vm->GetEnv(reinterpret_cast<void**>(&env), JNI_VERSION_1_6) != JNI_OK || env == nullptr) {
        __android_log_assert(
            "FfmpegNativeSourceInfoLockstep",
            "VoxMachinaFfmpegJni",
            "JNI_OnLoad: GetEnv failed; FFmpeg bridge cannot self-test"
        );
        return JNI_ERR;
    }
    for (const char* class_name : kSourceInfoClasses) {
        jclass cls = env->FindClass(class_name);
        if (cls == nullptr) {
            if (env->ExceptionCheck()) env->ExceptionClear();
            __android_log_print(ANDROID_LOG_FATAL, "VoxMachinaFfmpegJni",
                "JNI_OnLoad: %s class not found", class_name);
            abort();
        }
        jmethodID ctor = env->GetMethodID(cls, "<init>", kSourceInfoCtorSignature);
        if (ctor == nullptr) {
            if (env->ExceptionCheck()) env->ExceptionClear();
            env->DeleteLocalRef(cls);
            __android_log_print(ANDROID_LOG_FATAL, "VoxMachinaFfmpegJni",
                "JNI_OnLoad: %s ctor signature mismatch", class_name);
            abort();
        }
        env->DeleteLocalRef(cls);
    }
    return JNI_VERSION_1_6;
}

// ============================================================
// Shared implementation helpers — called by BOTH symbol sets.
// Not exported; static linkage keeps them translation-unit local.
//
// GetSourceInfo and ReadFrames accept the JNI class name of the result
// type so each caller block resolves its own package's Kotlin data class
// (engine vs heretical).  All other helpers are package-agnostic.
//
// Integer path helpers (IsIntegerEligible / ReadFramesInteger) are called by
// BOTH the engine-package and the heretical-package blocks — they are
// package-agnostic; ReadFramesInteger takes the result class FQCN as a parameter.
// ============================================================

static jboolean ffmpegNativeIsAvailable_impl() {
    SetLastError("");
    return JNI_TRUE;
}

// [map_chained] false: the single-link open, with no chained-Ogg map (FfmpegDecoderWrapper::OpenFromFd).
static jlong ffmpegNativeOpenFromFd_impl(jint fd, bool map_chained) {
    SetLastError("");
    auto* decoder = new voxmachina::ffmpeg::FfmpegDecoderWrapper();
    std::string error;
    if (!decoder->OpenFromFd(static_cast<int>(fd), &error, map_chained)) {
        SetLastError(error.empty() ? "ffmpeg_open_failed" : error);
        delete decoder;
        return 0;
    }

    SetLastError("");
    return static_cast<jlong>(FfmpegRegistry().Register(decoder));
}

/*
 * Opens an FFmpeg decoder backed by a Kotlin NetworkInputStream referenced
 * via streamHandle in StreamHandleRegistry. The handle is a jlong numeric
 * key; native never holds a JNI global ref to any Kotlin stream object.
 *
 * Returns an opaque decoder handle (>0) on success, or 0L on failure.
 * Existing nativeClose / nativeGetSourceInfo / nativeSeekToFrame / nativeReadFrames
 * / nativeReadFramesInteger entry points work identically on stream-backed handles.
 */
static jlong ffmpegNativeOpenFromStream_impl(JNIEnv* env, jlong streamHandle) {
    SetLastError("");
    auto* decoder = new voxmachina::ffmpeg::FfmpegDecoderWrapper();
    std::string error;
    if (!decoder->OpenFromStream(env, streamHandle, &error)) {
        SetLastError(error.empty() ? "ffmpeg_stream_open_failed" : error);
        delete decoder;
        return 0;
    }

    SetLastError("");
    return static_cast<jlong>(FfmpegRegistry().Register(decoder));
}

// source_info_class_name: JNI slash-separated FQCN of the SourceInfo data class
// to construct.  Engine callers pass "com/voxmachinaaudio/player/audio/decode/FfmpegNativeSourceInfo";
// heretical callers pass "com/voxmachinaaudio/player/heretical/decode/FfmpegNativeSourceInfo".
static jobject ffmpegNativeGetSourceInfo_impl(
    JNIEnv* env,
    jlong handle,
    const char* source_info_class_name
) {
    SetLastError("");
    auto guard = FfmpegRegistry().Acquire(static_cast<int64_t>(handle));
    auto* decoder = guard.get();
    if (decoder == nullptr) {
        SetLastError("ffmpeg_handle_invalid");
        return nullptr;
    }

    const auto& info = decoder->SourceInfo();

    jclass cls = env->FindClass(source_info_class_name);
    if (cls == nullptr) {
        SetLastError("ffmpeg_jni_source_class_missing");
        return nullptr;
    }

    // (String codecName, String containerFormat, int sampleRate, int channels,
    //  long totalFrames, long durationUs, int bitDepth,
    //  int initialPadding, int trailingPadding, int bitrateBps,
    //  float rgTrackGainDb, float rgAlbumGainDb,
    //  float rgTrackPeakLinear, float rgAlbumPeakLinear,
    //  String title, String artist, String album, Integer year, int profile)V
    // 4 float RG fields.
    // 3 String tag fields + 1 boxed Integer year (nullable).
    // The codec profile, trailing.
    // MUST stay in lockstep with FfmpegNativeSourceInfo Kotlin data class order.
    jmethodID ctor = env->GetMethodID(cls, "<init>", kSourceInfoCtorSignature);
    if (ctor == nullptr) {
        SetLastError("ffmpeg_jni_source_ctor_missing");
        env->DeleteLocalRef(cls);
        return nullptr;
    }

    auto utf8_or_empty = [&](const std::string& s) -> jstring {
        // Defensive: NewStringUTF requires modified UTF-8. On invalid bytes (e.g. CP1252
        // tagged container), fall back to empty string — matches absent-sentinel behavior.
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

    jstring codecName = utf8_or_empty(info.codec_name);
    jstring containerFormat = utf8_or_empty(info.container_format);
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
        cls, ctor,
        codecName,
        containerFormat,
        static_cast<jint>(info.sample_rate_hz),
        static_cast<jint>(info.channels),
        static_cast<jlong>(info.total_frames),
        static_cast<jlong>(info.duration_us),
        static_cast<jint>(info.bit_depth),
        static_cast<jint>(info.initial_padding),
        static_cast<jint>(info.trailing_padding),
        static_cast<jint>(info.bitrate_bps),
        static_cast<jfloat>(info.rg_track_gain_db),
        static_cast<jfloat>(info.rg_album_gain_db),
        static_cast<jfloat>(info.rg_track_peak_linear),
        static_cast<jfloat>(info.rg_album_peak_linear),
        jtitle,
        jartist,
        jalbum,
        jyear,
        static_cast<jint>(info.profile)
    );

    env->DeleteLocalRef(codecName);
    env->DeleteLocalRef(containerFormat);
    env->DeleteLocalRef(jtitle);
    env->DeleteLocalRef(jartist);
    env->DeleteLocalRef(jalbum);
    if (jyear != nullptr) env->DeleteLocalRef(jyear);
    env->DeleteLocalRef(cls);

    if (result == nullptr) {
        SetLastError("ffmpeg_jni_source_alloc_failed");
        return nullptr;
    }

    SetLastError("");
    return result;
}

// read_result_class_name: JNI slash-separated FQCN of FfmpegNativeReadResult.
// Engine callers pass "com/voxmachinaaudio/player/audio/decode/FfmpegNativeReadResult";
// heretical callers pass "com/voxmachinaaudio/player/heretical/decode/FfmpegNativeReadResult".
static jobject ffmpegNativeReadFrames_impl(
    JNIEnv* env,
    jlong handle,
    jint max_frames,
    const char* read_result_class_name
) {
    SetLastError("");
    auto guard = FfmpegRegistry().Acquire(static_cast<int64_t>(handle));
    auto* decoder = guard.get();
    if (decoder == nullptr) {
        SetLastError("ffmpeg_handle_invalid");
        return nullptr;
    }

    voxmachina::ffmpeg::FfmpegDecodeChunk chunk;
    std::string error;
    if (!decoder->ReadFrames(
        static_cast<size_t>(std::max(1, static_cast<int>(max_frames))),
        &chunk, &error
    )) {
        SetLastError(error.empty() ? "ffmpeg_read_failed" : error);
        return nullptr;
    }

    const jsize float_count = static_cast<jsize>(chunk.pcm_float_interleaved.size());
    jfloatArray pcm_array = env->NewFloatArray(float_count);
    if (pcm_array == nullptr) {
        SetLastError("ffmpeg_jni_pcm_alloc_failed");
        return nullptr;
    }

    if (float_count > 0) {
        env->SetFloatArrayRegion(
            pcm_array, 0, float_count,
            chunk.pcm_float_interleaved.data()
        );
    }

    jclass cls = env->FindClass(read_result_class_name);
    if (cls == nullptr) {
        SetLastError("ffmpeg_jni_read_class_missing");
        env->DeleteLocalRef(pcm_array);
        return nullptr;
    }

    // ([FIZ)V — FloatArray, int frameCount, boolean endOfStream
    jmethodID ctor = env->GetMethodID(cls, "<init>", "([FIZ)V");
    if (ctor == nullptr) {
        SetLastError("ffmpeg_jni_read_ctor_missing");
        env->DeleteLocalRef(pcm_array);
        env->DeleteLocalRef(cls);
        return nullptr;
    }

    jobject result = env->NewObject(
        cls, ctor,
        pcm_array,
        static_cast<jint>(chunk.frame_count),
        static_cast<jboolean>(chunk.end_of_stream ? JNI_TRUE : JNI_FALSE)
    );

    env->DeleteLocalRef(pcm_array);
    env->DeleteLocalRef(cls);

    if (result == nullptr) {
        SetLastError("ffmpeg_jni_read_alloc_failed");
        return nullptr;
    }

    SetLastError("");
    return result;
}

static jboolean ffmpegNativeIsIntegerEligible_impl(jlong handle) {
    SetLastError("");
    auto guard = FfmpegRegistry().Acquire(static_cast<int64_t>(handle));
    auto* decoder = guard.get();
    if (decoder == nullptr) {
        return JNI_FALSE;
    }
    return decoder->IsIntegerEligible() ? JNI_TRUE : JNI_FALSE;
}

// integer_read_result_class_name: JNI slash-separated FQCN of FfmpegNativeIntegerReadResult.
// Both the engine-package block and the heretical-package block call this function,
// each supplying their own package-specific result class FQCN.
static jobject ffmpegNativeReadFramesInteger_impl(
    JNIEnv* env,
    jlong handle,
    jint max_frames,
    const char* integer_read_result_class_name
) {
    SetLastError("");
    auto guard = FfmpegRegistry().Acquire(static_cast<int64_t>(handle));
    auto* decoder = guard.get();
    if (decoder == nullptr) {
        SetLastError("ffmpeg_handle_invalid");
        return nullptr;
    }

    voxmachina::ffmpeg::FfmpegIntegerDecodeChunk chunk;
    std::string error;
    if (!decoder->ReadFramesInteger(
        static_cast<size_t>(std::max(1, static_cast<int>(max_frames))),
        &chunk, &error
    )) {
        SetLastError(error.empty() ? "ffmpeg_read_integer_failed" : error);
        return nullptr;
    }

    const jsize byte_count = static_cast<jsize>(chunk.pcm_bytes.size());
    jbyteArray pcm_array = env->NewByteArray(byte_count);
    if (pcm_array == nullptr) {
        SetLastError("ffmpeg_jni_pcm_integer_alloc_failed");
        return nullptr;
    }

    if (byte_count > 0) {
        env->SetByteArrayRegion(pcm_array, 0, byte_count,
            reinterpret_cast<const jbyte*>(chunk.pcm_bytes.data()));
    }

    jclass cls = env->FindClass(integer_read_result_class_name);
    if (cls == nullptr) {
        SetLastError("ffmpeg_jni_integer_read_class_missing");
        env->DeleteLocalRef(pcm_array);
        return nullptr;
    }

    // ([BIIIIIJZ)V — pcmBytes, frameCount, sampleRate, channels, bitDepth,
    //                bytesPerSample, presentationTimeUs, endOfStream
    jmethodID ctor = env->GetMethodID(cls, "<init>", "([BIIIIIJZ)V");
    if (ctor == nullptr) {
        SetLastError("ffmpeg_jni_integer_read_ctor_missing");
        env->DeleteLocalRef(pcm_array);
        env->DeleteLocalRef(cls);
        return nullptr;
    }

    jobject result = env->NewObject(
        cls, ctor,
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
    env->DeleteLocalRef(cls);

    if (result == nullptr) {
        SetLastError("ffmpeg_jni_integer_read_alloc_failed");
        return nullptr;
    }

    SetLastError("");
    return result;
}

static jboolean ffmpegNativeSeekToFrame_impl(jlong handle, jlong frame_position) {
    SetLastError("");
    auto guard = FfmpegRegistry().Acquire(static_cast<int64_t>(handle));
    auto* decoder = guard.get();
    if (decoder == nullptr) {
        SetLastError("ffmpeg_handle_invalid");
        return JNI_FALSE;
    }

    std::string error;
    const bool success = decoder->SeekToFrame(
        static_cast<int64_t>(frame_position), &error
    );
    if (!success) {
        SetLastError(error.empty() ? "ffmpeg_seek_failed" : error);
        return JNI_FALSE;
    }

    SetLastError("");
    return JNI_TRUE;
}

static jboolean ffmpegNativeClose_impl(jlong handle) {
    SetLastError("");
    // Destroy blocks until any in-flight Acquire guard releases, then
    // deletes the decoder (destructor calls Close()). Idempotent.
    return FfmpegRegistry().Destroy(static_cast<int64_t>(handle)) ? JNI_TRUE : JNI_FALSE;
}

// Per-handle end-of-stream reason (FfmpegDecoderWrapper::EndReason): 0 none, 1 the stream ended
// where a decoded frame changed shape. 0 for an unknown handle.
static jint ffmpegNativeGetEndReason_impl(jlong handle) {
    auto guard = FfmpegRegistry().Acquire(static_cast<int64_t>(handle));
    auto* decoder = guard.get();
    if (decoder == nullptr) return 0;
    return static_cast<jint>(decoder->EndReason());
}

static jstring ffmpegNativeGetLastError_impl(JNIEnv* env) {
    // Snapshot first, then clear: this is a read-and-consume entry point.
    const std::string error = GetLastError();
    SetLastError("");
    return env->NewStringUTF(error.c_str());
}

// ============================================================
// Engine-package symbols — com.voxmachinaaudio.player.audio.decode
// ============================================================

extern "C" JNIEXPORT jboolean JNICALL
Java_com_voxmachinaaudio_player_audio_decode_FfmpegNativeBridge_nativeIsAvailable(
    JNIEnv*,
    jobject
) {
    return ffmpegNativeIsAvailable_impl();
}

extern "C" JNIEXPORT jlong JNICALL
Java_com_voxmachinaaudio_player_audio_decode_FfmpegNativeBridge_nativeOpenFromFd(
    JNIEnv*,
    jobject,
    jint fd
) {
    return ffmpegNativeOpenFromFd_impl(fd, true);
}

// The single-link open, for the mount witness probe only (engine package only;
// the heretical fork has no such entry).
extern "C" JNIEXPORT jlong JNICALL
Java_com_voxmachinaaudio_player_audio_decode_FfmpegNativeBridge_nativeOpenFromFdSingleLink(
    JNIEnv*,
    jobject,
    jint fd
) {
    return ffmpegNativeOpenFromFd_impl(fd, false);
}

// Stream-backed open (engine package only; the
// heretical bridge has no network path and declares no stream entry point).
extern "C" JNIEXPORT jlong JNICALL
Java_com_voxmachinaaudio_player_audio_decode_FfmpegNativeBridge_nativeOpenFromStream(
    JNIEnv* env,
    jobject,
    jlong streamHandle
) {
    return ffmpegNativeOpenFromStream_impl(env, streamHandle);
}

extern "C" JNIEXPORT jobject JNICALL
Java_com_voxmachinaaudio_player_audio_decode_FfmpegNativeBridge_nativeGetSourceInfo(
    JNIEnv* env,
    jobject,
    jlong handle
) {
    return ffmpegNativeGetSourceInfo_impl(
        env, handle,
        "com/voxmachinaaudio/player/audio/decode/FfmpegNativeSourceInfo"
    );
}

extern "C" JNIEXPORT jobject JNICALL
Java_com_voxmachinaaudio_player_audio_decode_FfmpegNativeBridge_nativeReadFrames(
    JNIEnv* env,
    jobject,
    jlong handle,
    jint max_frames
) {
    return ffmpegNativeReadFrames_impl(
        env, handle, max_frames,
        "com/voxmachinaaudio/player/audio/decode/FfmpegNativeReadResult"
    );
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_voxmachinaaudio_player_audio_decode_FfmpegNativeBridge_nativeIsIntegerEligible(
    JNIEnv*,
    jobject,
    jlong handle
) {
    return ffmpegNativeIsIntegerEligible_impl(handle);
}

extern "C" JNIEXPORT jobject JNICALL
Java_com_voxmachinaaudio_player_audio_decode_FfmpegNativeBridge_nativeReadFramesInteger(
    JNIEnv* env,
    jobject,
    jlong handle,
    jint max_frames
) {
    return ffmpegNativeReadFramesInteger_impl(
        env, handle, max_frames,
        "com/voxmachinaaudio/player/audio/decode/FfmpegNativeIntegerReadResult"
    );
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_voxmachinaaudio_player_audio_decode_FfmpegNativeBridge_nativeSeekToFrame(
    JNIEnv*,
    jobject,
    jlong handle,
    jlong frame_position
) {
    return ffmpegNativeSeekToFrame_impl(handle, frame_position);
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_voxmachinaaudio_player_audio_decode_FfmpegNativeBridge_nativeClose(
    JNIEnv*,
    jobject,
    jlong handle
) {
    return ffmpegNativeClose_impl(handle);
}

extern "C" JNIEXPORT jint JNICALL
Java_com_voxmachinaaudio_player_audio_decode_FfmpegNativeBridge_nativeGetEndReason(
    JNIEnv*,
    jobject,
    jlong handle
) {
    return ffmpegNativeGetEndReason_impl(handle);
}

// The sample count of a TrueHD, MLP or DTS stream, read
// without decoding through the payload witness's packet walk. Takes ownership of [fd] (closed on every
// path). Returns the count, or -1 when the stream is none of the three or the walk failed (never a
// partial count).
// Engine package only: the library scan (MediaAnnalist.extractViaFfmpegUri) is its one caller.
extern "C" JNIEXPORT jlong JNICALL
Java_com_voxmachinaaudio_player_audio_decode_FfmpegNativeBridge_nativeCountRawStreamSamples(
    JNIEnv*,
    jobject,
    jint fd
) {
    int64_t samples = 0;
    std::string error;
    if (!voxmachina::ffmpeg::CountRawStreamSamples(static_cast<int>(fd), &samples, &error)) {
        SetLastError(error);
        return -1;
    }
    SetLastError("");
    return static_cast<jlong>(samples);
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_voxmachinaaudio_player_audio_decode_FfmpegNativeBridge_nativeGetLastError(
    JNIEnv* env,
    jobject
) {
    return ffmpegNativeGetLastError_impl(env);
}

// ============================================================
// Heretical-package symbols — com.voxmachinaaudio.player.heretical.decode
// Delegate to the same shared helpers above.
// Decode logic is NOT forked — single source of truth via FfmpegRegistry().
//
// Integer path (nativeIsIntegerEligible / nativeReadFramesInteger) IS
// exposed here. The two
// heretical symbols delegate to the same _impl helpers as the engine-package
// block, supplying the heretical FfmpegNativeIntegerReadResult FQCN so the
// JNI frame finds the correct class in the heretical package.
// ============================================================

extern "C" JNIEXPORT jboolean JNICALL
Java_com_voxmachinaaudio_player_heretical_decode_FfmpegNativeBridge_nativeIsAvailable(
    JNIEnv*,
    jobject
) {
    return ffmpegNativeIsAvailable_impl();
}

extern "C" JNIEXPORT jlong JNICALL
Java_com_voxmachinaaudio_player_heretical_decode_FfmpegNativeBridge_nativeOpenFromFd(
    JNIEnv*,
    jobject,
    jint fd
) {
    return ffmpegNativeOpenFromFd_impl(fd, true);
}

extern "C" JNIEXPORT jobject JNICALL
Java_com_voxmachinaaudio_player_heretical_decode_FfmpegNativeBridge_nativeGetSourceInfo(
    JNIEnv* env,
    jobject,
    jlong handle
) {
    return ffmpegNativeGetSourceInfo_impl(
        env, handle,
        "com/voxmachinaaudio/player/heretical/decode/FfmpegNativeSourceInfo"
    );
}

extern "C" JNIEXPORT jobject JNICALL
Java_com_voxmachinaaudio_player_heretical_decode_FfmpegNativeBridge_nativeReadFrames(
    JNIEnv* env,
    jobject,
    jlong handle,
    jint max_frames
) {
    return ffmpegNativeReadFrames_impl(
        env, handle, max_frames,
        "com/voxmachinaaudio/player/heretical/decode/FfmpegNativeReadResult"
    );
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_voxmachinaaudio_player_heretical_decode_FfmpegNativeBridge_nativeIsIntegerEligible(
    JNIEnv*,
    jobject,
    jlong handle
) {
    return ffmpegNativeIsIntegerEligible_impl(handle);
}

extern "C" JNIEXPORT jobject JNICALL
Java_com_voxmachinaaudio_player_heretical_decode_FfmpegNativeBridge_nativeReadFramesInteger(
    JNIEnv* env,
    jobject,
    jlong handle,
    jint max_frames
) {
    return ffmpegNativeReadFramesInteger_impl(
        env, handle, max_frames,
        "com/voxmachinaaudio/player/heretical/decode/FfmpegNativeIntegerReadResult"
    );
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_voxmachinaaudio_player_heretical_decode_FfmpegNativeBridge_nativeSeekToFrame(
    JNIEnv*,
    jobject,
    jlong handle,
    jlong frame_position
) {
    return ffmpegNativeSeekToFrame_impl(handle, frame_position);
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_voxmachinaaudio_player_heretical_decode_FfmpegNativeBridge_nativeClose(
    JNIEnv*,
    jobject,
    jlong handle
) {
    return ffmpegNativeClose_impl(handle);
}

extern "C" JNIEXPORT jint JNICALL
Java_com_voxmachinaaudio_player_heretical_decode_FfmpegNativeBridge_nativeGetEndReason(
    JNIEnv*,
    jobject,
    jlong handle
) {
    return ffmpegNativeGetEndReason_impl(handle);
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_voxmachinaaudio_player_heretical_decode_FfmpegNativeBridge_nativeGetLastError(
    JNIEnv* env,
    jobject
) {
    return ffmpegNativeGetLastError_impl(env);
}
