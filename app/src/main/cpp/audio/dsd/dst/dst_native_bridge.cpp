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

// Doctrine anchor: jni_fd_ownership_charter.md
//
// JNI surface for DstNativeBridge.kt. Lifecycle pattern mirrors
// wvdsd_native_bridge.cpp:
//   - thread_local error string, reset to "" at every entry point.
//   - HandleRegistry<DstFileEngine> opaque handle ↔ pointer mapping.
//   - FD ownership unconditional on entry to nativeOpen(); engine closes the
//     FD on any OpenFd failure before return.
//   - Kotlin MUST NOT call closeDetachedFd() after entering nativeOpen.
//
// Symbol visibility: libvox_dst is built with -fvisibility=hidden. That flag
// is applied to the *primitive cores* static lib (CMakeLists.txt:100-104), NOT
// to this bridge TU, which compiles directly into the SHARED target
// voxmachina_secundus_transport (CMakeLists.txt:534-577) with default
// visibility. The JNIEXPORT entries below are therefore exported by the
// dynamic linker without further annotation.
//
// UTF-8 discipline: every NewStringUTF emits an ASCII-safe forge-internal
// literal — `g_dst_last_error` points only to const-char-* compiled-in
// strings, never to decoder-derived bytes.
//
// Parallel heretical-package entry symbols (JNI symbol fork) are defined below. Each delegates to
//   the same static _impl helper and the same DstRegistry() instance.
//   Zero decoder-logic duplication. Pattern mirrors dsd_decimator_jni.cpp.
//
// Clean-room: no vendored source.

#include "dst_native_bridge.h"
#include "dst_file_engine.h"

#include <jni.h>
#include <new>       // std::bad_alloc
#include <string>
#include <unistd.h>  // ::close()

#include "../../../handle_registry.h"

namespace {

// ── Thread-local error state ─────────────────────────────────────────────
// Reset to "" at the top of every JNI entry to prevent stale-error reuse
// across Dispatchers.IO thread pool reuse.
thread_local std::string g_dst_last_error;

void SetLastError(const char* msg) noexcept {
    g_dst_last_error = msg ? msg : "";
}

voxmachina::HandleRegistry<voxmachina::dsd::dst::DstFileEngine>&
DstRegistry() noexcept {
    static voxmachina::HandleRegistry<voxmachina::dsd::dst::DstFileEngine> instance;
    return instance;
}

} // namespace

// ============================================================
// Shared implementation helpers — called by BOTH symbol sets.
// Static linkage keeps them translation-unit local; not exported.
// ============================================================

static jlong nativeOpen_impl(
        JNIEnv* /*env*/,
        jint    detached_fd,
        jlong   data_offset) {
    SetLastError("");

    // FD ownership is taken unconditionally. OpenFd closes the FD on any
    // failure before returning a non-kOk code. The std::bad_alloc guard
    // mirrors the WavpackDsdNativeBridge FD-leak guard.
    voxmachina::dsd::dst::DstFileEngine* engine = nullptr;
    try {
        engine = new voxmachina::dsd::dst::DstFileEngine();
    } catch (const std::bad_alloc&) {
        ::close(static_cast<int>(detached_fd));
        SetLastError("dst_open: out of memory allocating engine");
        return 0L;
    }
    const voxmachina::dsd::dst::DstEngineError r =
        engine->OpenFd(static_cast<int>(detached_fd),
                       static_cast<int64_t>(data_offset));
    if (r != voxmachina::dsd::dst::DstEngineError::kOk) {
        SetLastError(engine->LastError());
        delete engine;  // FD already closed by OpenFd failure path
        return 0L;
    }

    try {
        return static_cast<jlong>(DstRegistry().Register(engine));
    } catch (const std::bad_alloc&) {
        delete engine;  // destructor closes FD
        SetLastError("dst_open: out of memory registering engine handle");
        return 0L;
    }
}

static jint nativeReadEmissionCycle_impl(
        JNIEnv* env,
        jlong   handle,
        jbyteArray out_buf) {
    SetLastError("");

    if (out_buf == nullptr) {
        SetLastError("dst_read: out_buf is null");
        return -static_cast<jint>(voxmachina::dsd::dst::DstEngineError::kFdInvalid);
    }

    auto guard = DstRegistry().Acquire(static_cast<int64_t>(handle));
    auto* engine = guard.get();
    if (engine == nullptr) {
        SetLastError("dst_read: invalid or closed handle");
        return -static_cast<jint>(voxmachina::dsd::dst::DstEngineError::kFdInvalid);
    }

    const jsize buf_len = env->GetArrayLength(out_buf);
    const int   channels = engine->Channels();
    const jsize required =
        static_cast<jsize>(voxmachina::dsd::dst::kDstEmitBlockBytes) *
        static_cast<jsize>(channels);
    if (buf_len < required) {
        SetLastError("dst_read: output buffer too small for one emission cycle");
        return -static_cast<jint>(voxmachina::dsd::dst::DstEngineError::kFdInvalid);
    }

    // `GetByteArrayElements` may copy the JVM
    // byte[] into a native buffer (vs `GetPrimitiveArrayCritical` which pins).
    // We accept the copy here for parity with `WavpackDsdNativeBridge`
    // — both bridges have the same allocation profile so
    // performance characteristics stay symmetric across the codec line. A
    // future cross-cutting refactor could migrate both bridges to
    // `ByteBuffer.allocateDirect` for zero-copy DSD emission; deferred until
    // measurement shows it matters.
    jbyte* raw = env->GetByteArrayElements(out_buf, nullptr);
    if (raw == nullptr) {
        SetLastError("dst_read: GetByteArrayElements failed");
        return -static_cast<jint>(voxmachina::dsd::dst::DstEngineError::kFdInvalid);
    }

    const int32_t result =
        engine->ReadEmissionCycle(reinterpret_cast<uint8_t*>(raw));

    env->ReleaseByteArrayElements(out_buf, raw, result <= 0 ? JNI_ABORT : 0);

    if (result < 0) SetLastError(engine->LastError());

    return static_cast<jint>(result);
}

static jlong nativeSeekTo_impl(
        JNIEnv* /*env*/,
        jlong   handle,
        jlong   dsd_byte_offset_per_channel) {
    SetLastError("");

    auto guard = DstRegistry().Acquire(static_cast<int64_t>(handle));
    auto* engine = guard.get();
    if (engine == nullptr) {
        SetLastError("dst_seek: invalid or closed handle");
        return -static_cast<jlong>(voxmachina::dsd::dst::DstEngineError::kFdInvalid);
    }

    const int64_t result =
        engine->SeekTo(static_cast<int64_t>(dsd_byte_offset_per_channel));

    if (result < 0) SetLastError(engine->LastError());
    return static_cast<jlong>(result);
}

static void nativeClose_impl(
        JNIEnv* /*env*/,
        jlong   handle) {
    SetLastError("");
    DstRegistry().Destroy(static_cast<int64_t>(handle));
}

static void nativeCancel_impl(
        JNIEnv* /*env*/,
        jlong   handle) {
    SetLastError("");
    auto guard = DstRegistry().Acquire(static_cast<int64_t>(handle));
    auto* engine = guard.get();
    if (engine != nullptr) engine->Cancel();
}

static jint nativeChannels_impl(
        JNIEnv* /*env*/,
        jlong   handle) {
    SetLastError("");
    auto guard = DstRegistry().Acquire(static_cast<int64_t>(handle));
    auto* engine = guard.get();
    if (engine == nullptr) {
        SetLastError("dst_channels: invalid or closed handle");
        return 0;
    }
    return static_cast<jint>(engine->Channels());
}

static jlong nativeDsdBitRateHz_impl(
        JNIEnv* /*env*/,
        jlong   handle) {
    SetLastError("");
    auto guard = DstRegistry().Acquire(static_cast<int64_t>(handle));
    auto* engine = guard.get();
    if (engine == nullptr) {
        SetLastError("dst_rate: invalid or closed handle");
        return 0L;
    }
    return static_cast<jlong>(engine->DsdBitRateHz());
}

static jstring nativeGetLastError_impl(
        JNIEnv* env,
        jlong   /*handle*/) {
    // Read-only diagnostic; do NOT reset g_dst_last_error here. Forge-internal
    // ASCII-safe literals only — UTF-8 discipline preserved by construction.
    if (g_dst_last_error.empty()) {
        return env->NewStringUTF("");
    }
    return env->NewStringUTF(g_dst_last_error.c_str());
}

// ============================================================
// Engine-package symbols — com.voxmachinaaudio.player.audio.dsd
// Thin wrappers only.
// ============================================================

extern "C" {

JNIEXPORT jlong JNICALL
Java_com_voxmachinaaudio_player_audio_dsd_DstNativeBridge_nativeOpen(
        JNIEnv* env,
        jobject /*self*/,
        jint    detached_fd,
        jlong   data_offset) {
    return nativeOpen_impl(env, detached_fd, data_offset);
}

JNIEXPORT jint JNICALL
Java_com_voxmachinaaudio_player_audio_dsd_DstNativeBridge_nativeReadEmissionCycle(
        JNIEnv* env,
        jobject /*self*/,
        jlong   handle,
        jbyteArray out_buf) {
    return nativeReadEmissionCycle_impl(env, handle, out_buf);
}

JNIEXPORT jlong JNICALL
Java_com_voxmachinaaudio_player_audio_dsd_DstNativeBridge_nativeSeekTo(
        JNIEnv* env,
        jobject /*self*/,
        jlong   handle,
        jlong   dsd_byte_offset_per_channel) {
    return nativeSeekTo_impl(env, handle, dsd_byte_offset_per_channel);
}

JNIEXPORT void JNICALL
Java_com_voxmachinaaudio_player_audio_dsd_DstNativeBridge_nativeClose(
        JNIEnv* env,
        jobject /*self*/,
        jlong   handle) {
    nativeClose_impl(env, handle);
}

JNIEXPORT void JNICALL
Java_com_voxmachinaaudio_player_audio_dsd_DstNativeBridge_nativeCancel(
        JNIEnv* env,
        jobject /*self*/,
        jlong   handle) {
    nativeCancel_impl(env, handle);
}

JNIEXPORT jint JNICALL
Java_com_voxmachinaaudio_player_audio_dsd_DstNativeBridge_nativeChannels(
        JNIEnv* env,
        jobject /*self*/,
        jlong   handle) {
    return nativeChannels_impl(env, handle);
}

JNIEXPORT jlong JNICALL
Java_com_voxmachinaaudio_player_audio_dsd_DstNativeBridge_nativeDsdBitRateHz(
        JNIEnv* env,
        jobject /*self*/,
        jlong   handle) {
    return nativeDsdBitRateHz_impl(env, handle);
}

JNIEXPORT jstring JNICALL
Java_com_voxmachinaaudio_player_audio_dsd_DstNativeBridge_nativeGetLastError(
        JNIEnv* env,
        jobject /*self*/,
        jlong   handle) {
    return nativeGetLastError_impl(env, handle);
}

}  // extern "C" — engine-package block

// ============================================================
// Heretical-package symbols — com.voxmachinaaudio.player.heretical.dsd
// Delegates to the same _impl
// helpers above and the same DstRegistry() — no decoder logic duplicated.
// These symbols are exported by the linked .so (default visibility
//         on this bridge TU; CMakeLists.txt:534-577).
// Shared DstRegistry() + shared _impl — single decoder-core path.
// ============================================================

extern "C" {

JNIEXPORT jlong JNICALL
Java_com_voxmachinaaudio_player_heretical_dsd_DstNativeBridge_nativeOpen(
        JNIEnv* env,
        jobject /*self*/,
        jint    detached_fd,
        jlong   data_offset) {
    return nativeOpen_impl(env, detached_fd, data_offset);
}

JNIEXPORT jint JNICALL
Java_com_voxmachinaaudio_player_heretical_dsd_DstNativeBridge_nativeReadEmissionCycle(
        JNIEnv* env,
        jobject /*self*/,
        jlong   handle,
        jbyteArray out_buf) {
    return nativeReadEmissionCycle_impl(env, handle, out_buf);
}

JNIEXPORT jlong JNICALL
Java_com_voxmachinaaudio_player_heretical_dsd_DstNativeBridge_nativeSeekTo(
        JNIEnv* env,
        jobject /*self*/,
        jlong   handle,
        jlong   dsd_byte_offset_per_channel) {
    return nativeSeekTo_impl(env, handle, dsd_byte_offset_per_channel);
}

JNIEXPORT void JNICALL
Java_com_voxmachinaaudio_player_heretical_dsd_DstNativeBridge_nativeClose(
        JNIEnv* env,
        jobject /*self*/,
        jlong   handle) {
    nativeClose_impl(env, handle);
}

JNIEXPORT void JNICALL
Java_com_voxmachinaaudio_player_heretical_dsd_DstNativeBridge_nativeCancel(
        JNIEnv* env,
        jobject /*self*/,
        jlong   handle) {
    nativeCancel_impl(env, handle);
}

JNIEXPORT jint JNICALL
Java_com_voxmachinaaudio_player_heretical_dsd_DstNativeBridge_nativeChannels(
        JNIEnv* env,
        jobject /*self*/,
        jlong   handle) {
    return nativeChannels_impl(env, handle);
}

JNIEXPORT jlong JNICALL
Java_com_voxmachinaaudio_player_heretical_dsd_DstNativeBridge_nativeDsdBitRateHz(
        JNIEnv* env,
        jobject /*self*/,
        jlong   handle) {
    return nativeDsdBitRateHz_impl(env, handle);
}

JNIEXPORT jstring JNICALL
Java_com_voxmachinaaudio_player_heretical_dsd_DstNativeBridge_nativeGetLastError(
        JNIEnv* env,
        jobject /*self*/,
        jlong   handle) {
    return nativeGetLastError_impl(env, handle);
}

}  // extern "C" — heretical-package block
