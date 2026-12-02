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

package com.voxmachinaaudio.player.audio

/**
 * JNI bridge for the native resampler cascade (Iron Furnace).
 *
 * Mirrors [UsbIsoJniBridge] loading pattern — uses the same shared library
 * (voxmachina_secundus_transport); [ensureLoaded] loads it through that bridge.
 *
 * Handle-based API following [com.voxmachinaaudio.player.audio.dsd.DsdDecimatorBridge] pattern:
 *   nativeCreate → Long (a registry id, opaque to Kotlin)
 *   nativeProcess(handle, ...) → Int (output frames)
 *   nativeDestroy(handle) → Unit
 */
internal object NativeResamplerBridge {

    /** Ensure the native library is loaded. Delegates to UsbIsoJniBridge (same .so). */
    fun ensureLoaded() = UsbIsoJniBridge.ensureLoaded()

    /**
     * Create a resampler instance for the given rate conversion and filter mode.
     * @param mode Native filter mode (0=MATHEMATICAL, 1=MINIMUM_PHASE, 2=APODIZING, 3=BRICKWALL).
     * @return Opaque native handle. Caller must call [nativeDestroy] to free.
     */
    @JvmStatic
    external fun nativeCreate(sourceRate: Int, targetRate: Int, channelCount: Int, mode: Int): Long

    /**
     * Process interleaved input frames and produce interleaved output frames.
     * @return Number of output frames produced.
     */
    @JvmStatic
    external fun nativeProcess(
        handle: Long,
        input: FloatArray, inputFrames: Int,
        output: FloatArray, maxOutputFrames: Int,
    ): Int

    /**
     * Flush remaining computable output after upstream EOS (Law C2 — Finding 1).
     * @return Output frames produced. Returns 0 when fully drained.
     */
    @JvmStatic
    external fun nativeFlush(
        handle: Long,
        output: FloatArray, maxOutputFrames: Int,
    ): Int

    /** Reset state for seek recovery. Clears history and position. */
    @JvmStatic
    external fun nativeReset(handle: Long)

    /** Free all native resources. Null-safe (handle=0 is no-op). */
    @JvmStatic
    external fun nativeDestroy(handle: Long)

    /**
     * Frames of INPUT the handle has had to drop (a block it could not hold), cumulative since create or reset; 0 on a
     * null handle. Any increase is lost content: the caller confesses it.
     */
    @JvmStatic
    external fun nativeDroppedFrames(handle: Long): Long

    /**
     * Handle-less: copy one stage's AS-BUILT taps of the conversion (sourceRate to targetRate under [mode]), in time
     * order, into [outArray] as floats (the description of the whole cascade is [nativeDescribe]'s alone). Returns the
     * tap count; a too-short array is NOT truncated: nothing is written and the NEGATED required length is returned.
     * [stageIndex] outside the conversion's stage list or a failed regeneration returns 0. The taps are designed
     * deterministically (the very bits an engine of this conversion is built from), creating no handle, so this
     * allocates: call it off the audio thread.
     */
    @JvmStatic
    external fun nativeDesignTaps(sourceRate: Int, targetRate: Int, mode: Int, stageIndex: Int, outArray: FloatArray): Int

    /**
     * Handle-less description of a conversion under [mode] at [channels] channels: the flat double array documented in
     * `resampler_jni.cpp` (header of [DESCRIBE_HEADER_LEN] values, then stage records of
     * [DESCRIBE_STAGE_STRIDE]); read it through [describe]. Creates no handle and allocates no filter tables. Null only
     * if the JVM cannot allocate the result.
     */
    @JvmStatic
    external fun nativeDescribe(sourceRate: Int, targetRate: Int, mode: Int, channels: Int): DoubleArray?

    /**
     * Typed description of a conversion, handle-less. Null when the native layer is unavailable or answers in an
     * unknown layout.
     */
    fun describe(sourceRate: Int, targetRate: Int, mode: Int, channels: Int = 1): ResamplerDescription? {
        ensureLoaded()
        val flat = nativeDescribe(sourceRate, targetRate, mode, channels) ?: return null
        return parseDescription(flat) ?: run {
            // An unknown layout is admitted (the create backstop remains) but never silently: the version seen is named.
            android.util.Log.w(
                "NativeResamplerBridge",
                "describe: unknown layout (version ${flat.getOrNull(0)?.toInt()}, ${flat.size} values; expected version " +
                    "$DESCRIBE_LAYOUT_VERSION): the conversion is admitted without a description",
            )
            null
        }
    }

    /** Parse the flat description layout (version 3) written by `nativeDescribe`. Null on an unknown layout (v1 and v2 included). */
    fun parseDescription(flat: DoubleArray): ResamplerDescription? {
        if (flat.size < DESCRIBE_HEADER_LEN || flat[0].toInt() != DESCRIBE_LAYOUT_VERSION) return null
        val stride = flat[3].toInt()
        val count = flat[2].toInt()
        if (stride != DESCRIBE_STAGE_STRIDE || count < 0 || flat.size < DESCRIBE_HEADER_LEN + count * stride) return null
        val stages = List(count) { n ->
            val o = DESCRIBE_HEADER_LEN + n * stride
            ResamplerStageDescription(
                kind = flat[o].toInt(), p = flat[o + 1].toInt(), q = flat[o + 2].toInt(),
                rateIn = flat[o + 3].toInt(), rateOut = flat[o + 4].toInt(), taps = flat[o + 5].toInt(),
                block = flat[o + 6].toInt(), tapsPerPhase = flat[o + 7].toInt(),
                cut = flat[o + 8], beta = flat[o + 9], delayIn = flat[o + 10], tableBytes = flat[o + 11].toLong(),
                engine = flat[o + 12].toInt(),
            )
        }
        return ResamplerDescription(
            status = flat[1].toInt(),
            groupDelaySourceFrames = flat[4], blockLatencySourceFrames = flat[5],
            tableBytes = flat[6].toLong(), workingSetBytes = flat[7].toLong(),
            perChannelBytes = flat[8].toLong(), ceilingBytes = flat[9].toLong(),
            ratioP = flat[10].toInt(), ratioQ = flat[11].toInt(),
            stages = stages,
            peakBuildBytes = flat[12].toLong(), channels = flat[13].toInt(), spanSourceFrames = flat[14],
            passbandRippleDb = flat[15], minus3dBHz = flat[16], phaseDeviationDeg = flat[17],
        )
    }

    const val DESCRIBE_LAYOUT_VERSION = 3
    const val DESCRIBE_HEADER_LEN = 18
    const val DESCRIBE_STAGE_STRIDE = 13

    /** [ResamplerDescription.status]: the built working set would exceed the memory ceiling (the sole refusal). */
    const val STATUS_MEMORY_CEILING = 2

}

/**
 * One stage of a cascade "as built" (kind: 0 halfband up, 1 halfband down, 2 poly, 3 dft lowpass, 4 dft x2, 5 dft xN;
 * engine: 0 symmetric halfband, 1 dense polyphase, 2 overlap-save FFT, 3 pure decimator).
 */
internal data class ResamplerStageDescription(
    val kind: Int, val p: Int, val q: Int, val rateIn: Int, val rateOut: Int,
    val taps: Int, val block: Int, val tapsPerPhase: Int, val cut: Double, val beta: Double,
    val delayIn: Double, val tableBytes: Long,
    val engine: Int = 0,
)

/**
 * The handle-less description of a conversion under a filter mode. [status] 0 is ok; [STATUS_MEMORY_CEILING] is the
 * admission refusal. For the ordinary ceiling (`finish(kMemoryCeiling)`) its stages and figures are the real, as-computed ones;
 * only `beyondAnyCeiling` (an FFT beyond kMaxSize, or an unrepresentable size) empties the [stages] and writes 4.0e18. Other
 * non-zero values are not refusals of memory (1 invalid argument, 4 / 6 build failures).
 * [workingSetBytes] is AT the described channel count [channels]; [perChannelBytes] is the increment one further
 * channel adds (it is not to be added on top again).
 * [ceilingBytes] (slot 9) is the 32 MB working-set ceiling only; minimum-phase modes (1 and 2) are also refused (status 2) when
 * [peakBuildBytes] exceeds the separate 48 MB build-peak ceiling (kBuildPeakCeilingBytes), which no field carries.
 * [peakBuildBytes] is the most memory create holds at any instant; [spanSourceFrames] the cascade's FIR span in source
 * frames (the warm-replay window: in minimum phase [groupDelaySourceFrames] is 0 and this is not).
 */
internal data class ResamplerDescription(
    val status: Int,
    val groupDelaySourceFrames: Double,
    val blockLatencySourceFrames: Double,
    val tableBytes: Long,
    val workingSetBytes: Long,
    val perChannelBytes: Long,
    val ceilingBytes: Long,
    val ratioP: Int,
    val ratioQ: Int,
    val stages: List<ResamplerStageDescription>,
    val peakBuildBytes: Long = 0L,
    val channels: Int = 1,
    val spanSourceFrames: Double = 0.0,
    /** Measured passband ripple (dB), the -3 dB point (Hz) and the phase deviation (degrees); NaN where unmeasured (pairs outside the measured set). */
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
