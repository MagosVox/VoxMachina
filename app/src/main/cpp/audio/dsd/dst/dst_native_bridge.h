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

// Declares the JNI entry points for DstNativeBridge.kt. All functions
// follow the wvdsd_native_bridge.cpp / flac_decoder_jni.cpp lifecycle pattern:
//   - thread_local g_dst_last_error reset to "" at every entry point
//   - HandleRegistry<DstFileEngine> for opaque handle ↔ pointer mapping.
//   - FD ownership: unconditional on entry to nativeOpen(); native closes
//     the FD on any failure path before returning 0.
//
// Symbol visibility: -fvisibility=hidden applies to the libvox_dst primitive-
// cores static lib (CMakeLists.txt:100-104), NOT to this bridge TU, which
// compiles into the SHARED voxmachina_secundus_transport target with default
// visibility. JNIEXPORT is present for ABI hygiene but does not override any
// hidden flag here. Nothing from the primitive cores escapes.

#pragma once

#include <jni.h>

extern "C" {

// Open a DST-compressed DSDIFF file given a pre-detached FD and the byte
// offset at which the DSDIFF container begins (typically 0). Takes FD
// ownership unconditionally — on failure the FD is closed by native before
// returning 0. Returns an opaque handle (> 0) on success, 0 on failure.
JNIEXPORT jlong JNICALL
Java_com_voxmachinaaudio_player_audio_dsd_DstNativeBridge_nativeOpen(
    JNIEnv*, jobject, jint detached_fd, jlong data_offset);

// Fill `out_buf` with the next emission cycle. `out_buf` must be at least
// channels × 4096 bytes. Returns bytes-per-channel emitted (positive), 0 at
// EOF, or a negative DstEngineError code.
JNIEXPORT jint JNICALL
Java_com_voxmachinaaudio_player_audio_dsd_DstNativeBridge_nativeReadEmissionCycle(
    JNIEnv*, jobject, jlong handle, jbyteArray out_buf);

// Seek to the given per-channel DSD byte offset. Returns the actual landed
// offset, or a negative DstEngineError code.
JNIEXPORT jlong JNICALL
Java_com_voxmachinaaudio_player_audio_dsd_DstNativeBridge_nativeSeekTo(
    JNIEnv*, jobject, jlong handle, jlong dsd_byte_offset_per_channel);

// Release all resources for this handle. Idempotent.
JNIEXPORT void JNICALL
Java_com_voxmachinaaudio_player_audio_dsd_DstNativeBridge_nativeClose(
    JNIEnv*, jobject, jlong handle);

// Cooperative cancellation. Sets an atomic flag observed at frame
// boundary in the decode hot loop. Idempotent.
JNIEXPORT void JNICALL
Java_com_voxmachinaaudio_player_audio_dsd_DstNativeBridge_nativeCancel(
    JNIEnv*, jobject, jlong handle);

// Channel count for an open handle (0 on invalid).
JNIEXPORT jint JNICALL
Java_com_voxmachinaaudio_player_audio_dsd_DstNativeBridge_nativeChannels(
    JNIEnv*, jobject, jlong handle);

// DSD bit rate in Hz for an open handle (0 on invalid).
JNIEXPORT jlong JNICALL
Java_com_voxmachinaaudio_player_audio_dsd_DstNativeBridge_nativeDsdBitRateHz(
    JNIEnv*, jobject, jlong handle);

// Last error string for the calling thread, or empty string when no error
// occurred. The `handle` parameter is accepted to match the Kotlin descriptor
// (J)Ljava/lang/String; — the value is ignored (thread_local is per-thread).
JNIEXPORT jstring JNICALL
Java_com_voxmachinaaudio_player_audio_dsd_DstNativeBridge_nativeGetLastError(
    JNIEnv*, jobject, jlong handle);

} // extern "C"
