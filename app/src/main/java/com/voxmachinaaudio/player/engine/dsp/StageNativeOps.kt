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

package com.voxmachinaaudio.player.engine.dsp

import com.voxmachinaaudio.player.audio.NativeConvolverBridge
import com.voxmachinaaudio.player.audio.NativeEqBridge

/**
 * The native operations [EqProcessor] performs, behind one small seam,
 * so a JVM test can inject fakes and drive the REAL edge state machine (WARMING / CATCHUP / WINDOW / complete, retire, seek,
 * the tail hold, the refusal fallbacks). The production implementation ([NativeEqOps]) delegates one-to-one to
 * [NativeEqBridge]; it adds no behaviour. Mirrors how `CrossfadeForm` abstracts the forms.
 */
internal interface EqNativeOps {
    fun create(maxBands: Int, channelCount: Int, sampleRateHz: Int): Long
    fun destroy(handle: Long)
    fun configure(
        handle: Long, frequencies: FloatArray, gainsDb: FloatArray, qValues: FloatArray, filterTypes: IntArray,
        enabled: BooleanArray, bandCount: Int, preampDb: Float, headroomDb: Float, mode: Int,
    )
    fun process(handle: Long, buffer: FloatArray, sampleCount: Int)
    fun resetState(handle: Long)
    fun isFlat(handle: Long): Boolean
    fun peakGainDb(handle: Long): Float
    fun tailFrames(handle: Long): Int

    /** The graphic FIR's tap count at the state's rate (0 for handle 0). */
    fun firTaps(handle: Long): Int
    fun prepareGraphicPlan(
        rate: Int, channels: Int, freqs: FloatArray, gains: FloatArray, qs: FloatArray, types: IntArray,
        enabled: BooleanArray, count: Int, preampDb: Float, headroomDb: Float,
    ): Long
    fun planPeakGainDb(plan: Long): Float
    fun freePlan(plan: Long)

    /** 0 = committed (`outOld[0]` = the previous plan, possibly 0); nonzero = refused, the caller still owns [plan]. Never sign-tested. */
    fun commitGraphicPlan(handle: Long, plan: Long, outOld: LongArray): Int

    /** Units remaining (0 = done); -1 = the array could not be pinned or the arguments were bad (start cold, declared). */
    fun warmFromHistory(handle: Long, interleaved: FloatArray, frames: Int, maxUnits: Int): Int
}

/** Production [EqNativeOps]: a one-to-one delegation to [NativeEqBridge]. */
internal object NativeEqOps : EqNativeOps {
    override fun create(maxBands: Int, channelCount: Int, sampleRateHz: Int) = NativeEqBridge.nativeCreate(maxBands, channelCount, sampleRateHz)
    override fun destroy(handle: Long) = NativeEqBridge.nativeDestroy(handle)
    override fun configure(
        handle: Long, frequencies: FloatArray, gainsDb: FloatArray, qValues: FloatArray, filterTypes: IntArray,
        enabled: BooleanArray, bandCount: Int, preampDb: Float, headroomDb: Float, mode: Int,
    ) = NativeEqBridge.nativeConfigure(handle, frequencies, gainsDb, qValues, filterTypes, enabled, bandCount, preampDb, headroomDb, mode)
    override fun process(handle: Long, buffer: FloatArray, sampleCount: Int) = NativeEqBridge.nativeProcess(handle, buffer, sampleCount)
    override fun resetState(handle: Long) = NativeEqBridge.nativeResetState(handle)
    override fun isFlat(handle: Long) = NativeEqBridge.nativeIsFlat(handle)
    override fun peakGainDb(handle: Long) = NativeEqBridge.nativePeakGainDb(handle)
    override fun tailFrames(handle: Long) = NativeEqBridge.nativeTailFrames(handle)
    override fun firTaps(handle: Long) = NativeEqBridge.nativeFirTaps(handle)
    override fun prepareGraphicPlan(
        rate: Int, channels: Int, freqs: FloatArray, gains: FloatArray, qs: FloatArray, types: IntArray,
        enabled: BooleanArray, count: Int, preampDb: Float, headroomDb: Float,
    ) = NativeEqBridge.nativePrepareGraphicPlan(rate, channels, freqs, gains, qs, types, enabled, count, preampDb, headroomDb)
    override fun planPeakGainDb(plan: Long) = NativeEqBridge.nativePlanPeakGainDb(plan)
    override fun freePlan(plan: Long) = NativeEqBridge.nativeFreePlan(plan)
    override fun commitGraphicPlan(handle: Long, plan: Long, outOld: LongArray) = NativeEqBridge.nativeCommitGraphicPlan(handle, plan, outOld)
    override fun warmFromHistory(handle: Long, interleaved: FloatArray, frames: Int, maxUnits: Int) =
        NativeEqBridge.nativeWarmFromHistory(handle, interleaved, frames, maxUnits)
}

/** The native operations [ConvolverProcessor] performs, behind the same seam. The room's flip warms its incoming state from input history ([warmFromHistory]). */
internal interface ConvolverNativeOps {
    fun create(sampleRateHz: Int, channelCount: Int, blockSize: Int, irData: FloatArray, irTaps: Int, irChannels: Int): Long
    fun destroy(handle: Long)
    fun process(handle: Long, buffer: FloatArray, frames: Int)
    fun reset(handle: Long)
    fun partitionCount(handle: Long): Int
    fun peakIrGainDb(handle: Long): Float

    /** The frequency of [peakIrGainDb]'s peak as a fraction of the sample rate; NaN where it has none. Defaulted so a fake need not state it. */
    fun peakIrFrequencyFraction(handle: Long): Float = Float.NaN

    /** Units remaining (0 = done); -1 = the array could not be pinned or the arguments were bad (start cold, declared). */
    fun warmFromHistory(handle: Long, interleaved: FloatArray, frames: Int, maxUnits: Int): Int

    /** Production loads the native library here; a fake does nothing. */
    fun ensureLoaded() {}
}

/** Production [ConvolverNativeOps]: a one-to-one delegation to [NativeConvolverBridge]. */
internal object NativeConvolverOps : ConvolverNativeOps {
    override fun create(sampleRateHz: Int, channelCount: Int, blockSize: Int, irData: FloatArray, irTaps: Int, irChannels: Int) =
        NativeConvolverBridge.nativeCreate(sampleRateHz, channelCount, blockSize, irData, irTaps, irChannels)
    override fun destroy(handle: Long) = NativeConvolverBridge.nativeDestroy(handle)
    override fun process(handle: Long, buffer: FloatArray, frames: Int) = NativeConvolverBridge.nativeProcess(handle, buffer, frames)
    override fun reset(handle: Long) = NativeConvolverBridge.nativeReset(handle)
    override fun partitionCount(handle: Long) = NativeConvolverBridge.nativeGetPartitionCount(handle)
    override fun peakIrGainDb(handle: Long) = NativeConvolverBridge.nativeGetPeakIrGainDb(handle)
    override fun peakIrFrequencyFraction(handle: Long) = NativeConvolverBridge.nativeGetPeakIrFrequencyFraction(handle)
    override fun warmFromHistory(handle: Long, interleaved: FloatArray, frames: Int, maxUnits: Int) =
        NativeConvolverBridge.nativeWarmFromHistory(handle, interleaved, frames, maxUnits)
    override fun ensureLoaded() = NativeConvolverBridge.ensureLoaded()
}
