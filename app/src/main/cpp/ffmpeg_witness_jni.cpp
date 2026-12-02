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
 * JNI bridge for the demux-only audio-payload checksum. Backs
 * `com.voxmachinaaudio.player.data.enrichment.writeback.AudioPayloadWitness.Real`
 * via `FfmpegPayloadWitnessBridge.kt`.
 *
 * Same shared library as `ffmpeg_decoder_jni.cpp` (`voxmachina_ffmpeg`) —
 * this is a thin second JNI entry point onto the SAME already-linked
 * FFmpeg .so, not a new library (`voxmachina_ffmpeg`'s CMake target already
 * pulls in libavformat/libavcodec/libavutil/libswresample).
 *
 * **Main process, not `:tagworker`.** Per `AudioPayloadWitness.kt`'s class
 * KDoc: the witness reuses the FIELDED FFmpeg demuxer (whose corruption-
 * recovery posture is MEASURED — the same threat-model asymmetry that lets
 * the chromaprint fingerprint path run in main) rather than taglib — routing
 * this through `:tagworker` would gain nothing (FFmpeg's demuxer is not the
 * untrusted-parse surface `:tagworker` isolates) and would cost a needless
 * Binder round-trip on every single write.
 *
 * Doctrine anchor: `Doctrine/jni_fd_ownership_charter.md`.
 *
 * FD ownership contract (jni.fd1/jni.fd2/jni.fd3/jni.fd4):
 *   - Kotlin calls ContentResolver.openFileDescriptor(uri, "r").detachFd().
 *   - The detached fd is passed to nativeChecksumFromFd().
 *   - Native takes sole ownership of the fd once nativeChecksumFromFd_impl
 *     has entered C++; ComputeAudioPayloadChecksum (ffmpeg_payload_witness.cpp)
 *     closes the fd on every return path — success or any demux-failure
 *     branch. There is no longer-lived native owner to transfer to; this is
 *     a single-shot call, not a handle-based session like FfmpegDecoderWrapper.
 *   - Bridge-side reclaim: on the pre-entry VM-throwable path (e.g.
 *     UnsatisfiedLinkError raised before nativeChecksumFromFd executes),
 *     native did NOT take ownership; FfmpegPayloadWitnessBridge.checksumFromFd
 *     reclaims the detached fd via its own pre-entry reclaim hook.
 *   - Kotlin MUST NOT touch the fd after detachFd() on any other path.
 *
 * Error model: thread_local last-error string, same pattern as
 * ffmpeg_decoder_jni.cpp's g_ffmpeg_last_error — but namespaced separately
 * (this is a different translation unit; internal linkage via the unnamed
 * namespace prevents any symbol collision at link time regardless).
 */
#include <jni.h>
#include <android/log.h>

#include <string>

#include "third_party/codecs/ffmpeg/wrapper/ffmpeg_payload_witness.h"

namespace {

thread_local std::string g_ffmpeg_witness_last_error = "ffmpeg_witness_idle";

void SetLastError(const std::string& error) {
    g_ffmpeg_witness_last_error = error;
}

std::string GetLastError() {
    return g_ffmpeg_witness_last_error;
}

}  // namespace

extern "C" JNIEXPORT jobject JNICALL
Java_com_voxmachinaaudio_player_data_enrichment_writeback_FfmpegPayloadWitnessBridge_nativeChecksumFromFd(
    JNIEnv* env,
    jobject,
    jint fd
) {
    SetLastError("");

    uint64_t checksum = 0;
    std::string error;
    const bool ok = voxmachina::ffmpeg::ComputeAudioPayloadChecksum(
        static_cast<int>(fd), &checksum, &error
    );
    if (!ok) {
        SetLastError(error.empty() ? "ffmpeg_witness_checksum_failed" : error);
        return nullptr;
    }

    jclass long_cls = env->FindClass("java/lang/Long");
    if (long_cls == nullptr) {
        SetLastError("ffmpeg_witness_jni_long_class_missing");
        return nullptr;
    }
    jmethodID long_ctor = env->GetMethodID(long_cls, "<init>", "(J)V");
    if (long_ctor == nullptr) {
        SetLastError("ffmpeg_witness_jni_long_ctor_missing");
        env->DeleteLocalRef(long_cls);
        return nullptr;
    }

    jobject result = env->NewObject(long_cls, long_ctor, static_cast<jlong>(checksum));
    env->DeleteLocalRef(long_cls);

    if (result == nullptr) {
        SetLastError("ffmpeg_witness_jni_long_alloc_failed");
        return nullptr;
    }

    SetLastError("");
    return result;
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_voxmachinaaudio_player_data_enrichment_writeback_FfmpegPayloadWitnessBridge_nativeGetLastError(
    JNIEnv* env,
    jobject
) {
    // Snapshot first, then clear: read-and-consume entry point, matching
    // ffmpeg_decoder_jni.cpp's ffmpegNativeGetLastError_impl idiom.
    const std::string error = GetLastError();
    SetLastError("");
    return env->NewStringUTF(error.c_str());
}
