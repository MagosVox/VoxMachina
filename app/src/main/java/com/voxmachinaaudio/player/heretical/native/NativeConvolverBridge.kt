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

// MIRROR: copied from audio/NativeConvolverBridge.kt per charter.H1.
// Diff on DSP/transport changes.
// HERETICAL DELTA: UsbIsoJniBridge.ensureLoaded() replaced with direct System.loadLibrary.
// NOTE: external fun decls compile; JNI symbols for heretical package are provided by the native library.
package com.voxmachinaaudio.player.heretical.native

/**
 * Sacred Imprint — JNI bridge for the partitioned overlap-save convolution engine.
 * Heretical-package copy. JNI symbols for this package path are provided by the native library.
 *
 * Library load is via direct System.loadLibrary — same .so as the USB transport,
 * EQ processor, and resampler. JNI symbols for the heretical package path are
 * provided by the native library.
 */
internal object NativeConvolverBridge {

    fun ensureLoaded() {
        // No-op: library is loaded in the companion object init block below.
        // ensureLoaded() mirrors the original API surface for callers in ConvolverProcessor.
    }

    @JvmStatic
    external fun nativeCreate(
        sampleRateHz: Int,
        channelCount: Int,
        blockSize: Int,
        irData: FloatArray,
        irTaps: Int,
        irChannels: Int,
    ): Long

    @JvmStatic
    external fun nativeDestroy(handle: Long)

    @JvmStatic
    external fun nativeProcess(handle: Long, buffer: FloatArray, frames: Int)

    @JvmStatic
    external fun nativeReset(handle: Long)

    @JvmStatic external fun nativeGetPartitionCount(handle: Long): Int
    @JvmStatic external fun nativeGetIrTaps(handle: Long): Int
    @JvmStatic external fun nativeGetPeakIrGainDb(handle: Long): Float

    // HERETICAL DELTA: Direct load — no UsbIsoJniBridge trampoline.
    private val _loaded: Unit = run {
        System.loadLibrary("voxmachina_secundus_transport")
    }
}
