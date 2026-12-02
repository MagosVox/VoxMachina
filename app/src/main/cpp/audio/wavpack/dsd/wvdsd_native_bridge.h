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

// Declares the JNI entry points for WavpackDsdNativeBridge.kt. All functions
// follow the flac_decoder_jni.cpp lifecycle pattern:
//   - thread_local g_wvdsd_last_error reset to "" at every entry point
//   - HandleRegistry<WavpackFileEngine> for opaque handle ↔ pointer mapping
//   - FD ownership unconditional on entry to nativeOpen()
//
// This header is included only by wvdsd_native_bridge.cpp; it is provided
// for documentation purposes and potential future cross-translation-unit use.

#pragma once

#include <jni.h>

extern "C" {

// Open a WavPack-DSD file given a pre-detached FD and the byte offset at
// which the first WavPack block begins (typically 0). Takes FD ownership
// unconditionally — on failure the FD is closed by native before returning 0.
// Returns an opaque handle (> 0) on success, 0 on failure.
JNIEXPORT jlong JNICALL
Java_com_voxmachinaaudio_player_audio_wavpack_WavpackDsdNativeBridge_nativeOpen(
    JNIEnv*, jobject, jint detached_fd, jlong data_offset);

// Fill `out_buf` with the next emission cycle. `out_buf` must be at least
// channels × 4096 bytes. Returns bytes-per-channel emitted (positive), or a
// negative EngineError code.
JNIEXPORT jint JNICALL
Java_com_voxmachinaaudio_player_audio_wavpack_WavpackDsdNativeBridge_nativeReadEmissionCycle(
    JNIEnv*, jobject, jlong handle, jbyteArray out_buf);

// Seek to the given per-channel DSD byte offset. Returns the actual landed
// offset, or a negative EngineError code.
JNIEXPORT jlong JNICALL
Java_com_voxmachinaaudio_player_audio_wavpack_WavpackDsdNativeBridge_nativeSeekTo(
    JNIEnv*, jobject, jlong handle, jlong dsd_byte_offset_per_channel);

// Release all resources for this handle. Idempotent — safe to call on an
// already-closed or invalid handle.
JNIEXPORT void JNICALL
Java_com_voxmachinaaudio_player_audio_wavpack_WavpackDsdNativeBridge_nativeClose(
    JNIEnv*, jobject, jlong handle);

// Return channel count for an open handle (0 on invalid).
JNIEXPORT jint JNICALL
Java_com_voxmachinaaudio_player_audio_wavpack_WavpackDsdNativeBridge_nativeChannels(
    JNIEnv*, jobject, jlong handle);

// Return DSD bit rate in Hz for an open handle (0 on invalid).
JNIEXPORT jlong JNICALL
Java_com_voxmachinaaudio_player_audio_wavpack_WavpackDsdNativeBridge_nativeDsdBitRateHz(
    JNIEnv*, jobject, jlong handle);

// Return the last error string for the calling thread, or an empty string if
// the last operation succeeded. Reset to "" at every JNI entry point.
// `handle` is accepted to match Kotlin's `external fun nativeGetLastError(handle: Long): String?`
// JNI descriptor (J)Ljava/lang/String; — the value is ignored; thread_local is per-thread.
// (A zero-arg C++ signature would throw UnsatisfiedLinkError on every call.)
JNIEXPORT jstring JNICALL
Java_com_voxmachinaaudio_player_audio_wavpack_WavpackDsdNativeBridge_nativeGetLastError(
    JNIEnv*, jobject, jlong handle);

// Return the machine-readable
// EngineError code (wv_file_engine.h) for the calling thread's last engine
// event — companion to nativeGetLastError above, which returns only the
// human-readable string. 0 (EngineError::kOk) means "no engine code
// recorded for the last event" (e.g. a JNI-side std::bad_alloc, which has
// no EngineError to name), NOT "the last call succeeded" — callers already
// have nativeOpen's return value / nativeReadEmissionCycle's/nativeSeekTo's
// sign for that. Same read-only-diagnostic contract as nativeGetLastError:
// not reset by this call, reset to kOk at the top of every JNI entry point.
// `handle` is accepted only to match nativeGetLastError's JNI descriptor
// (J)I; the value is ignored — thread_local is per-thread. Kept in lock-
// step with nativeGetLastError at every call site (wvdsd_native_bridge.cpp's
// SetLastError helper sets both together).
//
// Exact signature: `external fun nativeGetLastErrorCode(handle: Long): Int`
// → JNI descriptor (J)I.
JNIEXPORT jint JNICALL
Java_com_voxmachinaaudio_player_audio_wavpack_WavpackDsdNativeBridge_nativeGetLastErrorCode(
    JNIEnv*, jobject, jlong handle);

} // extern "C"
