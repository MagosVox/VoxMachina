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

// MIRROR: copied from audio/NativeResamplerBridge.kt per charter.H1.
// Diff on DSP/transport changes.
// HERETICAL DELTA: UsbIsoJniBridge.ensureLoaded() replaced with direct System.loadLibrary.
// NOTE: the JNI symbols for this package path exist in the native library (resampler_jni.cpp).
package com.voxmachinaaudio.player.heretical.native

/**
 * JNI bridge for the native resampler cascade (Iron Furnace).
 * Heretical-package copy; the JNI symbols for this package path exist in the native library.
 *
 * Same .so as voxmachina_secundus_transport, loaded directly by this object's own `_loaded` block.
 */
internal object NativeResamplerBridge {

    /** Ensure the native library is loaded. */
    fun ensureLoaded() {
        // No-op: library is loaded in the companion object init block below.
    }

    @JvmStatic
    external fun nativeCreate(sourceRate: Int, targetRate: Int, channelCount: Int, mode: Int): Long

    @JvmStatic
    external fun nativeProcess(
        handle: Long,
        input: FloatArray, inputFrames: Int,
        output: FloatArray, maxOutputFrames: Int,
    ): Int

    @JvmStatic
    external fun nativeFlush(
        handle: Long,
        output: FloatArray, maxOutputFrames: Int,
    ): Int

    @JvmStatic
    external fun nativeReset(handle: Long)

    @JvmStatic
    external fun nativeDestroy(handle: Long)

    /** Frames of input the handle has had to drop, cumulative (see the engine lane's declaration); 0 on a null handle. */
    @JvmStatic
    external fun nativeDroppedFrames(handle: Long): Long

    /** Handle-less: one stage's as-built taps in time order as floats (see the engine lane's declaration); 0 for an out-of-range stage. */
    @JvmStatic
    external fun nativeDesignTaps(sourceRate: Int, targetRate: Int, mode: Int, stageIndex: Int, outArray: FloatArray): Int

    /**
     * Handle-less description of a conversion under [mode] at [channels] channels (the flat double array of
     * `resampler_jni.cpp`); read it through [describe]. Creates no handle and allocates no filter tables.
     */
    @JvmStatic
    external fun nativeDescribe(sourceRate: Int, targetRate: Int, mode: Int, channels: Int): DoubleArray?

    /**
     * True when the build of this conversion at [channels] channels would pass the resampler's memory ceiling: the
     * one kernel-admission predicate of this lane (mirror of the engine lane's `nativeResamplerCeilingExceeded`,
     * the policy's probe). A host without the native library answers "not exceeded".
     */
    fun ceilingExceeded(sourceRate: Int, targetRate: Int, channels: Int, mode: Int): Boolean =
        try {
            describe(sourceRate, targetRate, mode, channels)?.exceedsCeiling() ?: false
        } catch (_: LinkageError) {
            false
        }

    /** Typed description of a conversion, handle-less. Null when the native layer answers in an unknown layout. */
    fun describe(sourceRate: Int, targetRate: Int, mode: Int, channels: Int = 1): ResamplerDescription? {
        val flat = nativeDescribe(sourceRate, targetRate, mode, channels) ?: return null
        return parseDescription(flat) ?: run {
            android.util.Log.w(
                "HereticalResamplerBridge",
                "describe: unknown layout (version ${flat.getOrNull(0)?.toInt()}, ${flat.size} values; expected version " +
                    "$DESCRIBE_LAYOUT_VERSION): the conversion is admitted without a description",
            )
            null
        }
    }

    /**
     * False when the description answers a status other than ok or the memory ceiling (a typed build refusal: status 1 invalid
     * arguments, 4 / 6 build failures). A null description or a host without the native library is buildable here (the create
     * backstop remains), as in the engine lane's door.
     */
    fun buildable(sourceRate: Int, targetRate: Int, channels: Int, mode: Int): Boolean =
        try {
            describe(sourceRate, targetRate, mode, channels)?.let { it.status == 0 || it.status == STATUS_MEMORY_CEILING } ?: true
        } catch (_: LinkageError) {
            true
        }

    /** Parse the flat description layout (version 3) written by `nativeDescribe`. Null on an unknown layout (v1 and v2 included). */
    fun parseDescription(flat: DoubleArray): ResamplerDescription? {
        if (flat.size < DESCRIBE_HEADER_LEN || flat[0].toInt() != DESCRIBE_LAYOUT_VERSION) return null
        val stride = flat[3].toInt()
        val count = flat[2].toInt()
        if (stride != DESCRIBE_STAGE_STRIDE || count < 0 || flat.size < DESCRIBE_HEADER_LEN + count * stride) return null
        return ResamplerDescription(
            status = flat[1].toInt(),
            groupDelaySourceFrames = flat[4],
            blockLatencySourceFrames = flat[5],
            workingSetBytes = flat[7].toLong(),
            perChannelBytes = flat[8].toLong(),
            ceilingBytes = flat[9].toLong(),
            peakBuildBytes = flat[12].toLong(),
            spanSourceFrames = flat[14],
            passbandRippleDb = flat[15], minus3dBHz = flat[16], phaseDeviationDeg = flat[17],
        )
    }

    const val DESCRIBE_LAYOUT_VERSION = 3
    const val DESCRIBE_HEADER_LEN = 18
    const val DESCRIBE_STAGE_STRIDE = 13

    /** [ResamplerDescription.status]: the built working set would exceed the memory ceiling (the sole refusal). */
    const val STATUS_MEMORY_CEILING = 2

    // HERETICAL DELTA: Direct load — no UsbIsoJniBridge trampoline.
    private val _loaded: Unit = run {
        System.loadLibrary("voxmachina_secundus_transport")
    }
}

/**
 * The admission-relevant part of the handle-less description of a conversion (mirror of the engine lane's
 * `ResamplerDescription`, reduced to the figures the ceiling read needs; the layout is parsed identically).
 * [workingSetBytes] is AT the described channel count; [perChannelBytes] is the increment one further channel adds (not to be added on top again).
 */
internal data class ResamplerDescription(
    val status: Int,
    /** Group delay and block latency of the cascade in SOURCE frames: a mode's tail, the warm-replay window. */
    val groupDelaySourceFrames: Double = 0.0,
    val blockLatencySourceFrames: Double = 0.0,
    val workingSetBytes: Long,
    val perChannelBytes: Long,
    val ceilingBytes: Long,
    /** The most memory create holds at any instant, and the cascade's FIR span in source frames (the warm-replay window). */
    val peakBuildBytes: Long = 0L,
    val spanSourceFrames: Double = 0.0,
    /** Measured passband ripple (dB), -3 dB point (Hz) and phase deviation (degrees); NaN where unmeasured. */
    val passbandRippleDb: Double = Double.NaN,
    val minus3dBHz: Double = Double.NaN,
    val phaseDeviationDeg: Double = Double.NaN,
) {
    /**
     * True when the conversion, DESCRIBED at the channel count it will run at, would pass the ceiling: the native refusal
     * (status 2, which already folds in the minimum-phase peak-build rule) or its working set, which is already AT that
     * channel count (a per-channel add on top would double-count it).
     */
    fun exceedsCeiling(): Boolean =
        status == NativeResamplerBridge.STATUS_MEMORY_CEILING || (ceilingBytes > 0 && workingSetBytes > ceilingBytes)
}
