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

package com.voxmachinaaudio.player.audio.assay

import com.voxmachinaaudio.player.audio.tempered.TemperedConstants

/**
 * The loudness scan's native meter: the
 * per-frame accumulation of [LoudnessAccumulator] with the low band on, run natively (`loudness_scan_meter.cpp`), and scored by
 * the Kotlin meter's own code.
 *
 * The native side is handed, at create, the very coefficients the Kotlin meter [design] built (its K-weighting, every
 * [LowBandScanSeries] filter, the synthesisers' sections, the [com.voxmachinaaudio.player.audio.tempered.PunchFollower]'s
 * values, the true-peak table), and returns raw linear state only: per retired gating block its frames seen, per-channel K sums and
 * series sums, as accumulated; at end of stream the open blocks and the linear peaks. [design] consumes that state through
 * [LoudnessAccumulator.scoreRetired] and [LoudnessAccumulator.finishFromRaw], the same scoring and finish its own [accumulate]
 * feeds, so every figure is the Kotlin meter's, held to a permanent bit-for-bit equality test (I1, I4).
 *
 * Built only by [createOrNull], only above 6000 Hz and only when the library loaded; otherwise the scan runs [design] itself.
 * One owner, one thread: the scan's accumulation loop creates it, feeds it, finishes it and [close]s it on every exit.
 * Nothing allocates per slice: every array the native side writes is sized here, at create.
 */
internal class NativeLoudnessScanMeter private constructor(
    private val native: LoudnessScanMeterNative,
    private val design: LoudnessAccumulator,
    private var handle: Long,
    room: Room,
) : AutoCloseable {
    private val retiredFramesSeen = room.retiredFramesSeen
    private val retiredKSums = room.retiredKSums
    private val retiredSeriesSums = room.retiredSeriesSums
    private val openFramesSeen = room.openFramesSeen
    private val openKSums = room.openKSums
    private val openSeriesSums = room.openSeriesSums
    private val peaks = room.peaks
    private var anySample = false

    /**
     * Every Kotlin-owned array the native side writes, allocated before the native create (I5: nothing can throw between the
     * create and this instance owning the handle).
     */
    private class Room(maxRetiredPerSlice: Int, channelCount: Int, ringCapacity: Int) {
        val retiredFramesSeen = IntArray(maxRetiredPerSlice)
        val retiredKSums = DoubleArray(maxRetiredPerSlice * channelCount)
        val retiredSeriesSums = DoubleArray(maxRetiredPerSlice * LowBandScanSeries.SERIES)
        val openFramesSeen = IntArray(ringCapacity)
        val openKSums = DoubleArray(ringCapacity * channelCount)
        val openSeriesSums = DoubleArray(ringCapacity * LowBandScanSeries.SERIES)
        val peaks = DoubleArray(PEAKS)
    }

    /** Fold one interleaved slice in ([LoudnessAccumulator.accumulate]'s contract); [interleaved] is only read. */
    fun accumulate(interleaved: FloatArray, frameCount: Int) {
        if (frameCount <= 0) return
        anySample = true
        val retired = native.process(liveHandle(), interleaved, frameCount, retiredFramesSeen, retiredKSums, retiredSeriesSums)
        design.scoreRetired(retired, retiredFramesSeen, retiredKSums, retiredSeriesSums)
    }

    /** [LoudnessAccumulator.finish] over the native state; the result is wholly Kotlin-owned, so [close] may follow at once. */
    fun finish(): LoudnessAccumulator.Result {
        val open = native.finish(liveHandle(), openFramesSeen, openKSums, openSeriesSums, peaks)
        return design.finishFromRaw(
            anySample = anySample,
            openCount = open,
            openFramesSeen = openFramesSeen,
            openKSums = openKSums,
            openSeriesSums = openSeriesSums,
            truePeakLinear = peaks[0],
            lowBandPeaks = peaks.copyOfRange(1, PEAKS),
        )
    }

    /** Destroy the native meter; idempotent. */
    override fun close() {
        val h = handle
        if (h != 0L) {
            handle = 0L
            native.destroy(h)
        }
    }

    private fun liveHandle(): Long {
        check(handle != 0L) { "the native loudness scan meter is closed" }
        return handle
    }

    companion object {
        /** The linear peaks the native side returns: the true peak, then [LowBandScanSeries.ownPeaks]' layout. */
        private val PEAKS = 1 + LowBandScanSeries.PEAKS

        /**
         * A native meter over [design]'s coefficients for slices of at most [maxSliceFrames] frames, or null when the scan must
         * run [design] itself: the library did not load ([LoudnessScanMeterNative.isLoaded]) or the rate is at or below 6000 Hz
         * ([LowBandScanSeries.upperBandMeasurable] false: no upper band). [design] must measure the low band and be fresh (nothing accumulated) and is never fed by [LoudnessAccumulator.accumulate]
         * afterwards. A create the native side refuses throws (a broken contract, never a fallback).
         */
        fun createOrNull(
            native: LoudnessScanMeterNative,
            design: LoudnessAccumulator,
            sampleRateHz: Int,
            maxSliceFrames: Int,
        ): NativeLoudnessScanMeter? {
            if (!LowBandScanSeries.upperBandMeasurable(sampleRateHz)) return null
            val lowBand = checkNotNull(design.lowBand) { "the loudness scan measures the low band" }
            if (!native.isLoaded()) return null
            val follower = lowBand.followerDesign
            val upperPass = checkNotNull(lowBand.upperPassDesign) { "above 6000 Hz the upper band exists" }
            val upperOfLoudness = checkNotNull(lowBand.upperOfLoudnessDesign) { "above 6000 Hz the upper band exists" }
            check(follower.decimation > 1) { "above 6000 Hz the punch follower decimates" }
            val corners = TemperedConstants.ADMISSIBLE_CORNERS_HZ.size
            val synthesisers = List(corners) { lowBand.synthesiserDesign(it) }
            // The filters in the native Filter order (loudness_scan_meter.h).
            val filters = ArrayList<List<AssayBiquadCoefficients>>(FILTERS)
            filters.add(design.kWeightingDesign)
            filters.add(lowBand.levelLowPassDesign)
            filters.addAll(lowBand.bandDesigns)
            filters.add(lowBand.onePoleDesign)
            filters.add(lowBand.shelfOfLevelDesign)
            filters.add(lowBand.shelfOfLoudnessDesign)
            filters.add(upperPass)
            filters.add(upperOfLoudness)
            for (unit in synthesisers) filters.add(unit.sourceSections)
            for (unit in synthesisers) filters.add(unit.branchISections)
            for (unit in synthesisers) filters.add(unit.branchQSections)
            for (unit in synthesisers) filters.add(unit.postSections)
            for (series in 0 until lowBand.synthesisSeriesCount) filters.add(lowBand.synthesisBandDesign(series))
            filters.add(lowBand.shapingLoudnessDesign)
            filters.add(follower.bandDesign)
            filters.add(follower.antiAliasDesign)
            check(filters.size == FILTERS) { "the native meter runs $FILTERS filters, the design gave ${filters.size}" }
            val sectionCounts = IntArray(FILTERS) { filters[it].size }
            val sections = DoubleArray(5 * sectionCounts.sum())
            var at = 0
            for (filter in filters) {
                for (c in filter) {
                    sections[at++] = c.b0; sections[at++] = c.b1; sections[at++] = c.b2; sections[at++] = c.a1; sections[at++] = c.a2
                }
            }
            val phases = LoudnessAccumulator.TRUE_PEAK_PHASES
            val truePeakPhases = DoubleArray(phases.size * phases[0].size)
            for (p in phases.indices) phases[p].copyInto(truePeakPhases, p * phases[p].size)
            val punch = doubleArrayOf(
                follower.inverseDecimationFactor,
                follower.attackFastCoefficient,
                follower.releaseFastCoefficient,
                follower.attackSlowCoefficient,
                follower.releaseSlowCoefficient,
                follower.smootherCoefficient,
                follower.gateLinearLevel,
                TemperedConstants.PUNCH_FAST_FLOOR,
                TemperedConstants.PUNCH_SLOW_FLOOR,
                follower.dMaxDbLimit,
            )
            // A block retires at most once per hop, so one slice retires at most maxSliceFrames / hopFrames + 1.
            val maxRetiredPerSlice = maxSliceFrames / design.hopFrames + 1
            val room = Room(maxRetiredPerSlice, design.channelCount, design.ringCapacity)
            val handle = native.create(
                channelCount = design.channelCount,
                maxSliceFrames = maxSliceFrames,
                blockFrames = design.blockFrames,
                hopFrames = design.hopFrames,
                ringCapacity = design.ringCapacity,
                maxRetiredPerSlice = maxRetiredPerSlice,
                decimation = follower.decimation,
                sectionCounts = sectionCounts,
                sections = sections,
                truePeakPhases = truePeakPhases,
                synthesisBandsBelow = lowBand.synthesisBandsBelow,
                punch = punch,
                seriesCount = LowBandScanSeries.SERIES,
                peakCount = PEAKS,
            )
            check(handle != 0L) { "the native loudness scan meter refused its design" }
            return NativeLoudnessScanMeter(native, design, handle, room)
        }

        private const val FILTERS = 45
    }
}

/**
 * The native meter's four entry points (`loudness_scan_meter_jni.cpp`), behind an interface so a JVM test can stand a fake in for
 * the library. Every entry throws on a missing handle or a broken contract (never a sentinel). [LoudnessScanMeterJni] is the real one.
 */
internal interface LoudnessScanMeterNative {
    /** Whether the library is loaded (loading it on the first call). */
    fun isLoaded(): Boolean

    fun create(
        channelCount: Int,
        maxSliceFrames: Int,
        blockFrames: Int,
        hopFrames: Int,
        ringCapacity: Int,
        maxRetiredPerSlice: Int,
        decimation: Int,
        sectionCounts: IntArray,
        sections: DoubleArray,
        truePeakPhases: DoubleArray,
        synthesisBandsBelow: IntArray,
        punch: DoubleArray,
        seriesCount: Int,
        peakCount: Int,
    ): Long

    fun process(
        handle: Long,
        interleaved: FloatArray,
        frameCount: Int,
        retiredFramesSeen: IntArray,
        retiredKSums: DoubleArray,
        retiredSeriesSums: DoubleArray,
    ): Int

    fun finish(handle: Long, openFramesSeen: IntArray, openKSums: DoubleArray, openSeriesSums: DoubleArray, peaks: DoubleArray): Int

    fun destroy(handle: Long)
}

/** The real native meter, in `voxmachina_secundus_transport`; its load guard is [com.voxmachinaaudio.player.audio.decode.FlacNativeBridge]'s. */
internal object LoudnessScanMeterJni : LoudnessScanMeterNative {
    private const val LIB_NAME = "voxmachina_secundus_transport"

    @Volatile
    private var loadAttempted = false

    @Volatile
    private var loaded = false

    private fun ensureLoaded(): Boolean {
        if (loadAttempted) return loaded
        synchronized(this) {
            if (loadAttempted) return loaded
            loaded = runCatching {
                System.loadLibrary(LIB_NAME)
                true
            }.getOrElse { false }
            loadAttempted = true
            return loaded
        }
    }

    override fun isLoaded(): Boolean = ensureLoaded()

    override fun create(
        channelCount: Int,
        maxSliceFrames: Int,
        blockFrames: Int,
        hopFrames: Int,
        ringCapacity: Int,
        maxRetiredPerSlice: Int,
        decimation: Int,
        sectionCounts: IntArray,
        sections: DoubleArray,
        truePeakPhases: DoubleArray,
        synthesisBandsBelow: IntArray,
        punch: DoubleArray,
        seriesCount: Int,
        peakCount: Int,
    ): Long = nativeCreate(
        channelCount, maxSliceFrames, blockFrames, hopFrames, ringCapacity, maxRetiredPerSlice, decimation,
        sectionCounts, sections, truePeakPhases, synthesisBandsBelow, punch, seriesCount, peakCount,
    )

    override fun process(
        handle: Long,
        interleaved: FloatArray,
        frameCount: Int,
        retiredFramesSeen: IntArray,
        retiredKSums: DoubleArray,
        retiredSeriesSums: DoubleArray,
    ): Int = nativeProcess(handle, interleaved, frameCount, retiredFramesSeen, retiredKSums, retiredSeriesSums)

    override fun finish(handle: Long, openFramesSeen: IntArray, openKSums: DoubleArray, openSeriesSums: DoubleArray, peaks: DoubleArray): Int =
        nativeFinish(handle, openFramesSeen, openKSums, openSeriesSums, peaks)

    override fun destroy(handle: Long) = nativeDestroy(handle)

    private external fun nativeCreate(
        channelCount: Int,
        maxSliceFrames: Int,
        blockFrames: Int,
        hopFrames: Int,
        ringCapacity: Int,
        maxRetiredPerSlice: Int,
        decimation: Int,
        sectionCounts: IntArray,
        sections: DoubleArray,
        truePeakPhases: DoubleArray,
        synthesisBandsBelow: IntArray,
        punch: DoubleArray,
        seriesCount: Int,
        peakCount: Int,
    ): Long

    private external fun nativeProcess(
        handle: Long,
        interleaved: FloatArray,
        frameCount: Int,
        retiredFramesSeen: IntArray,
        retiredKSums: DoubleArray,
        retiredSeriesSums: DoubleArray,
    ): Int

    private external fun nativeFinish(
        handle: Long,
        openFramesSeen: IntArray,
        openKSums: DoubleArray,
        openSeriesSums: DoubleArray,
        peaks: DoubleArray,
    ): Int

    private external fun nativeDestroy(handle: Long)
}
