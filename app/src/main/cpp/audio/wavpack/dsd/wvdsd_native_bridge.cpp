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
// JNI surface for WavpackDsdNativeBridge.kt. Lifecycle pattern mirrors
// flac_decoder_jni.cpp:
//   - thread_local error string, reset to "" at every entry point.
//   - HandleRegistry<WavpackFileEngine> opaque handle ↔ pointer mapping.
//   - FD ownership: native side takes the FD unconditionally on nativeOpen();
//     closes it on any failure path before returning 0.
//   - Kotlin MUST NOT call closeDetachedFd() after entering nativeOpen().
//
// UTF-8 discipline: the literal strings emitted via
// NewStringUTF are ASCII-safe by construction. Any future path supplying
// decoder-derived strings must validate UTF-8 first.
//
// Parallel heretical-package entry symbols (JNI symbol fork) are defined below. Each delegates to
//   the same static _impl helper and the same WvDsdRegistry() instance.
//   Zero decoder-logic duplication. Pattern mirrors dsd_decimator_jni.cpp.
//
// A companion thread_local error CODE
// (g_wvdsd_last_error_code, int32_t, an EngineError value) rides alongside
// the error string above — set together via SetLastError, read out via
// nativeGetLastErrorCode (both symbol sets) — so Kotlin can distinguish
// failure causes (e.g. a channel-layout refusal) without string-matching.
//
// Clean-room: no vendored source.

#include "wvdsd_native_bridge.h"
#include "wv_file_engine.h"

#include <jni.h>
#include <android/log.h>

#include <new>       // std::bad_alloc — FD-leak guard
#include <string>
#include <unistd.h>  // ::close() — FD-leak guard

// Shared header-only HandleRegistry (one static instance per template
// instantiation, so this .so gets its own registry independent of FLAC/.so).
#include "../../../handle_registry.h"

namespace {

// ── Thread-local error state ──────────────────────────────────────────────
// Reset to "" / kOk at the top of every JNI entry to prevent stale-error
// reuse across Dispatchers.IO thread pool reuse.
thread_local std::string g_wvdsd_last_error;

// Companion CODE to g_wvdsd_last_error,
// so Kotlin can distinguish failure causes (e.g. a channel-layout
// refusal vs. any other open failure) instead of collapsing every negative
// result to a generic exception. Kept in lock-step with g_wvdsd_last_error —
// every call site that sets one sets the other via SetLastError below.
// kOk (0) means "no engine-level code available for the last event" (JNI-
// side conditions with no EngineError to name, e.g. std::bad_alloc) — NOT
// "the last call succeeded"; callers already have the string/return-value
// for that. Read out via nativeGetLastErrorCode (both symbol sets).
thread_local int32_t g_wvdsd_last_error_code =
    static_cast<int32_t>(voxmachina::wavpack::dsd::EngineError::kOk);

void SetLastError(
        const char* msg,
        voxmachina::wavpack::dsd::EngineError code =
            voxmachina::wavpack::dsd::EngineError::kOk) noexcept {
    g_wvdsd_last_error = msg ? msg : "";
    g_wvdsd_last_error_code = static_cast<int32_t>(code);
}

// ── Handle registry ───────────────────────────────────────────────────────

voxmachina::HandleRegistry<voxmachina::wavpack::dsd::WavpackFileEngine>&
WvDsdRegistry() noexcept {
    static voxmachina::HandleRegistry<voxmachina::wavpack::dsd::WavpackFileEngine> instance;
    return instance;
}

} // namespace

// ============================================================
// Shared implementation helpers — called by BOTH symbol sets.
// Static linkage keeps them translation-unit local; not exported.
// ============================================================

// There is no nativeIsAvailable: it would return
// JNI_TRUE unconditionally, adding no information beyond System.loadLibrary
// success. The Kotlin side relies on ensureLoaded() exception state.

static jlong nativeOpen_impl(
        JNIEnv* /*env*/,
        jint    detached_fd,
        jlong   data_offset) {
    SetLastError("");

    // FD ownership is taken unconditionally here. OpenFd() will close the FD
    // on any failure path before returning non-kOk.
    //
    // Guard against std::bad_alloc between FD detachment and OpenFd().
    // If operator new throws before OpenFd takes the FD into fd_, the detached
    // FD would leak. Catch here and close explicitly.
    voxmachina::wavpack::dsd::WavpackFileEngine* engine = nullptr;
    try {
        engine = new voxmachina::wavpack::dsd::WavpackFileEngine();
    } catch (const std::bad_alloc&) {
        ::close(static_cast<int>(detached_fd));
        SetLastError("wvdsd_open: out of memory allocating engine");
        return 0L;
    }
    const voxmachina::wavpack::dsd::EngineError err =
        engine->OpenFd(static_cast<int>(detached_fd),
                       static_cast<int64_t>(data_offset));

    if (err != voxmachina::wavpack::dsd::EngineError::kOk) {
        // Propagate the actual EngineError code alongside the
        // string — this is the site the channel-layout refusal
        // (EngineError::kUnsupportedChannels) reaches,
        // and Kotlin's nativeOpen() has no way to distinguish it
        // from any other open failure (a bare 0 return + generic string).
        SetLastError(engine->LastError(), err);
        delete engine;
        // FD already closed by OpenFd() failure path.
        return 0L;
    }

    // WvDsdRegistry::Register can throw std::bad_alloc when allocating
    // the registry entry. At this point engine owns the FD (OpenFd succeeded). Wrap
    // the registration to ensure the FD is closed via ~WavpackFileEngine()->Close()
    // if registry allocation fails.
    try {
        return static_cast<jlong>(WvDsdRegistry().Register(engine));
    } catch (const std::bad_alloc&) {
        delete engine;  // destructor calls Close() which closes the owned FD
        SetLastError("wvdsd_open: out of memory registering engine handle");
        return 0L;
    }
}

static jint nativeReadEmissionCycle_impl(
        JNIEnv* env,
        jlong   handle,
        jbyteArray out_buf) {
    SetLastError("");

    if (out_buf == nullptr) {
        SetLastError("wvdsd_read: out_buf is null",
                      voxmachina::wavpack::dsd::EngineError::kFdInvalid);
        return static_cast<jint>(-static_cast<int32_t>(
            voxmachina::wavpack::dsd::EngineError::kFdInvalid));
    }

    auto guard = WvDsdRegistry().Acquire(static_cast<int64_t>(handle));
    auto* engine = guard.get();
    if (engine == nullptr) {
        SetLastError("wvdsd_read: invalid or closed handle",
                      voxmachina::wavpack::dsd::EngineError::kFdInvalid);
        return static_cast<jint>(-static_cast<int32_t>(
            voxmachina::wavpack::dsd::EngineError::kFdInvalid));
    }

    const jsize buf_len = env->GetArrayLength(out_buf);
    const int channels  = engine->Channels();
    const jsize required = static_cast<jsize>(
        voxmachina::wavpack::dsd::kEmitBlockBytes * channels);

    if (buf_len < required) {
        SetLastError("wvdsd_read: output buffer too small for one emission cycle",
                      voxmachina::wavpack::dsd::EngineError::kDecodeFailed);
        return static_cast<jint>(-static_cast<int32_t>(
            voxmachina::wavpack::dsd::EngineError::kDecodeFailed));
    }

    // Pin the JVM byte array directly (no-copy if the JVM supports it).
    jbyte* raw = env->GetByteArrayElements(out_buf, nullptr);
    if (raw == nullptr) {
        SetLastError("wvdsd_read: GetByteArrayElements failed",
                      voxmachina::wavpack::dsd::EngineError::kFdInvalid);
        return static_cast<jint>(-static_cast<int32_t>(
            voxmachina::wavpack::dsd::EngineError::kFdInvalid));
    }

    const int32_t result = engine->ReadEmissionCycle(
        reinterpret_cast<uint8_t*>(raw));

    env->ReleaseByteArrayElements(out_buf, raw,
        result <= 0 ? JNI_ABORT : 0);  // discard on error, commit on success

    if (result < 0) {
        // `result` is exactly `-static_cast<int32_t>(err)` per
        // ReadEmissionCycle's own contract (wv_file_engine.h) — recover the
        // EngineError directly rather than re-deriving it from the string.
        SetLastError(engine->LastError(),
                      static_cast<voxmachina::wavpack::dsd::EngineError>(-result));
    }

    return static_cast<jint>(result);
}

static jlong nativeSeekTo_impl(
        JNIEnv* /*env*/,
        jlong handle,
        jlong dsd_byte_offset_per_channel) {
    SetLastError("");

    auto guard = WvDsdRegistry().Acquire(static_cast<int64_t>(handle));
    auto* engine = guard.get();
    if (engine == nullptr) {
        SetLastError("wvdsd_seek: invalid or closed handle",
                      voxmachina::wavpack::dsd::EngineError::kFdInvalid);
        return static_cast<jlong>(-static_cast<int64_t>(
            voxmachina::wavpack::dsd::EngineError::kFdInvalid));
    }

    const int64_t result = engine->SeekTo(
        static_cast<int64_t>(dsd_byte_offset_per_channel));

    if (result < 0) {
        // Same recovery as nativeReadEmissionCycle_impl above — `result` is
        // exactly `-static_cast<int64_t>(err)` per SeekTo's own contract.
        SetLastError(engine->LastError(),
                      static_cast<voxmachina::wavpack::dsd::EngineError>(-result));
    }

    return static_cast<jlong>(result);
}

static void nativeClose_impl(
        JNIEnv* /*env*/,
        jlong handle) {
    SetLastError("");
    // Destroy is idempotent — safe on invalid/already-closed handles.
    WvDsdRegistry().Destroy(static_cast<int64_t>(handle));
}

static jint nativeChannels_impl(
        JNIEnv* /*env*/,
        jlong handle) {
    SetLastError("");

    auto guard = WvDsdRegistry().Acquire(static_cast<int64_t>(handle));
    auto* engine = guard.get();
    if (engine == nullptr) {
        SetLastError("wvdsd_channels: invalid or closed handle",
                      voxmachina::wavpack::dsd::EngineError::kFdInvalid);
        return 0;
    }
    return static_cast<jint>(engine->Channels());
}

static jlong nativeDsdBitRateHz_impl(
        JNIEnv* /*env*/,
        jlong handle) {
    SetLastError("");

    auto guard = WvDsdRegistry().Acquire(static_cast<int64_t>(handle));
    auto* engine = guard.get();
    if (engine == nullptr) {
        SetLastError("wvdsd_rate: invalid or closed handle",
                      voxmachina::wavpack::dsd::EngineError::kFdInvalid);
        return 0L;
    }
    return static_cast<jlong>(engine->DsdBitRateHz());
}

static jstring nativeGetLastError_impl(
        JNIEnv* env,
        jlong   /*handle*/) {
    // Note: do NOT reset g_wvdsd_last_error here — this call is a read-only
    // diagnostic. The next operation entry point will reset it.
    // handle param accepted to match Kotlin JNI descriptor (J)Ljava/lang/String;
    // — the value is ignored; thread_local is per-thread.
    if (g_wvdsd_last_error.empty()) {
        return env->NewStringUTF("");
    }
    // All strings are ASCII-safe forge-internal literals.
    return env->NewStringUTF(g_wvdsd_last_error.c_str());
}

// Companion accessor to
// nativeGetLastError_impl above, returning the machine-readable EngineError
// CODE instead of the human-readable string, so Kotlin can distinguish (for
// example) a channel-layout refusal from any other open failure without
// string-matching engine internals. Same read-only-diagnostic contract as
// nativeGetLastError_impl: does NOT reset g_wvdsd_last_error_code (the next
// operation entry point does that); `handle` accepted only to match the
// paired string accessor's JNI descriptor, value ignored, thread_local is
// per-thread. 0 (EngineError::kOk) means "no engine code available for the
// last event" — see g_wvdsd_last_error_code's doc comment above — check the
// string/return-value first to know whether the last call actually failed.
static jint nativeGetLastErrorCode_impl(
        JNIEnv* /*env*/,
        jlong   /*handle*/) {
    return static_cast<jint>(g_wvdsd_last_error_code);
}

// ============================================================
// Engine-package symbols — com.voxmachinaaudio.player.audio.wavpack
// Thin wrappers only.
// ============================================================

extern "C" {

JNIEXPORT jlong JNICALL
Java_com_voxmachinaaudio_player_audio_wavpack_WavpackDsdNativeBridge_nativeOpen(
        JNIEnv* env,
        jobject /*self*/,
        jint    detached_fd,
        jlong   data_offset) {
    return nativeOpen_impl(env, detached_fd, data_offset);
}

JNIEXPORT jint JNICALL
Java_com_voxmachinaaudio_player_audio_wavpack_WavpackDsdNativeBridge_nativeReadEmissionCycle(
        JNIEnv* env,
        jobject /*self*/,
        jlong   handle,
        jbyteArray out_buf) {
    return nativeReadEmissionCycle_impl(env, handle, out_buf);
}

JNIEXPORT jlong JNICALL
Java_com_voxmachinaaudio_player_audio_wavpack_WavpackDsdNativeBridge_nativeSeekTo(
        JNIEnv* env,
        jobject /*self*/,
        jlong handle,
        jlong dsd_byte_offset_per_channel) {
    return nativeSeekTo_impl(env, handle, dsd_byte_offset_per_channel);
}

JNIEXPORT void JNICALL
Java_com_voxmachinaaudio_player_audio_wavpack_WavpackDsdNativeBridge_nativeClose(
        JNIEnv* env,
        jobject /*self*/,
        jlong handle) {
    nativeClose_impl(env, handle);
}

JNIEXPORT jint JNICALL
Java_com_voxmachinaaudio_player_audio_wavpack_WavpackDsdNativeBridge_nativeChannels(
        JNIEnv* env,
        jobject /*self*/,
        jlong handle) {
    return nativeChannels_impl(env, handle);
}

JNIEXPORT jlong JNICALL
Java_com_voxmachinaaudio_player_audio_wavpack_WavpackDsdNativeBridge_nativeDsdBitRateHz(
        JNIEnv* env,
        jobject /*self*/,
        jlong handle) {
    return nativeDsdBitRateHz_impl(env, handle);
}

JNIEXPORT jstring JNICALL
Java_com_voxmachinaaudio_player_audio_wavpack_WavpackDsdNativeBridge_nativeGetLastError(
        JNIEnv* env,
        jobject /*self*/,
        jlong   handle) {
    return nativeGetLastError_impl(env, handle);
}

// Descriptor (J)I to match `external fun nativeGetLastErrorCode(handle: Long): Int`.
JNIEXPORT jint JNICALL
Java_com_voxmachinaaudio_player_audio_wavpack_WavpackDsdNativeBridge_nativeGetLastErrorCode(
        JNIEnv* env,
        jobject /*self*/,
        jlong   handle) {
    return nativeGetLastErrorCode_impl(env, handle);
}

}  // extern "C" — engine-package block

// ============================================================
// Heretical-package symbols — com.voxmachinaaudio.player.heretical.wavpack
// Delegates to the same _impl
// helpers above and the same WvDsdRegistry() — no decoder logic duplicated.
// These symbols are exported by the linked .so (default visibility
//         on this bridge TU; CMakeLists.txt:534-577).
// Shared WvDsdRegistry() + shared _impl — single decoder-core path.
// ============================================================

extern "C" {

JNIEXPORT jlong JNICALL
Java_com_voxmachinaaudio_player_heretical_wavpack_WavpackDsdNativeBridge_nativeOpen(
        JNIEnv* env,
        jobject /*self*/,
        jint    detached_fd,
        jlong   data_offset) {
    return nativeOpen_impl(env, detached_fd, data_offset);
}

JNIEXPORT jint JNICALL
Java_com_voxmachinaaudio_player_heretical_wavpack_WavpackDsdNativeBridge_nativeReadEmissionCycle(
        JNIEnv* env,
        jobject /*self*/,
        jlong   handle,
        jbyteArray out_buf) {
    return nativeReadEmissionCycle_impl(env, handle, out_buf);
}

JNIEXPORT jlong JNICALL
Java_com_voxmachinaaudio_player_heretical_wavpack_WavpackDsdNativeBridge_nativeSeekTo(
        JNIEnv* env,
        jobject /*self*/,
        jlong handle,
        jlong dsd_byte_offset_per_channel) {
    return nativeSeekTo_impl(env, handle, dsd_byte_offset_per_channel);
}

JNIEXPORT void JNICALL
Java_com_voxmachinaaudio_player_heretical_wavpack_WavpackDsdNativeBridge_nativeClose(
        JNIEnv* env,
        jobject /*self*/,
        jlong handle) {
    nativeClose_impl(env, handle);
}

JNIEXPORT jint JNICALL
Java_com_voxmachinaaudio_player_heretical_wavpack_WavpackDsdNativeBridge_nativeChannels(
        JNIEnv* env,
        jobject /*self*/,
        jlong handle) {
    return nativeChannels_impl(env, handle);
}

JNIEXPORT jlong JNICALL
Java_com_voxmachinaaudio_player_heretical_wavpack_WavpackDsdNativeBridge_nativeDsdBitRateHz(
        JNIEnv* env,
        jobject /*self*/,
        jlong handle) {
    return nativeDsdBitRateHz_impl(env, handle);
}

JNIEXPORT jstring JNICALL
Java_com_voxmachinaaudio_player_heretical_wavpack_WavpackDsdNativeBridge_nativeGetLastError(
        JNIEnv* env,
        jobject /*self*/,
        jlong   handle) {
    return nativeGetLastError_impl(env, handle);
}

// Same symbol/signature shape as the engine-package export
// above, delegating to the same _impl helper and the same thread_local —
// single decoder-core path, no logic duplication.
JNIEXPORT jint JNICALL
Java_com_voxmachinaaudio_player_heretical_wavpack_WavpackDsdNativeBridge_nativeGetLastErrorCode(
        JNIEnv* env,
        jobject /*self*/,
        jlong   handle) {
    return nativeGetLastErrorCode_impl(env, handle);
}

}  // extern "C" — heretical-package block
