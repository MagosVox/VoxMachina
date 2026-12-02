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

/**
 * Rite of the Native Measure: a fake [LoudnessScanMeterNative] for the JVM, where the library never loads. Each handle
 * runs a [NativeMeasureRawStateProducer] at [sampleRateHz], so its raw state is the Kotlin meter's own; it counts every
 * create and destroy with the thread each ran on, refuses any call on a handle not live (as the native registry does),
 * poisons the arrays its finish wrote once the handle is destroyed (so a result read after destroy would move), and
 * can be told to throw an [Exception] or an [Error] from a chosen call.
 */
internal class FakeLoudnessScanMeterNative(
    private val sampleRateHz: Int,
    private val loaded: Boolean = true,
) : LoudnessScanMeterNative {

    /** Thrown by [create] when set. */
    var createFailure: Throwable? = null

    /** Thrown by the [processFailureAt]th [process] call (0-based) when set. */
    var processFailure: Throwable? = null
    var processFailureAt = 0

    /** Run at the start of every [process] call with its 0-based index (a test's cancel or interrupt hook). */
    var onProcess: (Int) -> Unit = {}

    var isLoadedCalls = 0
        private set
    var processCalls = 0
        private set
    var finishCalls = 0
        private set
    val createThreads = mutableListOf<Thread>()
    val destroyThreads = mutableListOf<Thread>()
    val destroyedHandles = mutableListOf<Long>()

    /** The order of finish and destroy calls, as "finish:h" and "destroy:h". */
    val events = mutableListOf<String>()

    private val live = HashMap<Long, NativeMeasureRawStateProducer>()
    private val finishOutputs = HashMap<Long, List<Any>>()
    private var next = 1L

    val createCount get() = createThreads.size
    val destroyCount get() = destroyThreads.size

    override fun isLoaded(): Boolean {
        isLoadedCalls++
        return loaded
    }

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
    ): Long {
        check(loaded) { "create on a library that did not load" }
        require(seriesCount == LowBandScanSeries.SERIES && peakCount == 1 + LowBandScanSeries.PEAKS) {
            "the raw-state layout handed over is not the fake's: series $seriesCount, peaks $peakCount"
        }
        createFailure?.let { throw it }
        val design = LoudnessAccumulator(channelCount, sampleRateHz, measureLowBand = true)
        check(design.blockFrames == blockFrames && design.hopFrames == hopFrames && design.ringCapacity == ringCapacity) {
            "the fake was built for another rate than the design handed over"
        }
        check(sectionCounts.size == 45 && sections.size == 5 * sectionCounts.sum()) { "malformed section lists" }
        check(truePeakPhases.size == 48 && synthesisBandsBelow.size == 4 && punch.size == 10) { "malformed design arrays" }
        check(decimation > 1) { "the native meter is reached only where the follower decimates" }
        createThreads += Thread.currentThread()
        val h = next++
        live[h] = NativeMeasureRawStateProducer(design, sampleRateHz)
        return h
    }

    private fun producer(handle: Long): NativeMeasureRawStateProducer =
        live[handle] ?: throw IllegalStateException("loudness scan meter: no such handle $handle")

    override fun process(
        handle: Long,
        interleaved: FloatArray,
        frameCount: Int,
        retiredFramesSeen: IntArray,
        retiredKSums: DoubleArray,
        retiredSeriesSums: DoubleArray,
    ): Int {
        val p = producer(handle)
        val index = processCalls++
        onProcess(index)
        if (processFailure != null && index == processFailureAt) throw processFailure!!
        p.accumulate(interleaved, frameCount)
        val n = p.retiredCount
        require(n <= retiredFramesSeen.size) { "retire room exceeded" }
        System.arraycopy(p.retiredFrames, 0, retiredFramesSeen, 0, n)
        val ch = retiredKSums.size / retiredFramesSeen.size
        System.arraycopy(p.retiredK, 0, retiredKSums, 0, n * ch)
        System.arraycopy(p.retiredSeries, 0, retiredSeriesSums, 0, n * LowBandScanSeries.SERIES)
        return n
    }

    override fun finish(handle: Long, openFramesSeen: IntArray, openKSums: DoubleArray, openSeriesSums: DoubleArray, peaks: DoubleArray): Int {
        val p = producer(handle)
        finishCalls++
        events += "finish:$handle"
        val o = p.openBlocks()
        System.arraycopy(o.frames, 0, openFramesSeen, 0, o.count)
        System.arraycopy(o.k, 0, openKSums, 0, o.k.size.coerceAtMost(openKSums.size))
        System.arraycopy(o.series, 0, openSeriesSums, 0, o.series.size.coerceAtMost(openSeriesSums.size))
        peaks[0] = p.truePeakLinear
        val low = checkNotNull(p.lowBandPeaks())
        System.arraycopy(low, 0, peaks, 1, low.size)
        finishOutputs[handle] = listOf(openFramesSeen, openKSums, openSeriesSums, peaks)
        return o.count
    }

    override fun destroy(handle: Long) {
        if (live.remove(handle) == null) throw IllegalStateException("loudness scan meter: destroy of a handle not live ($handle)")
        destroyThreads += Thread.currentThread()
        destroyedHandles += handle
        events += "destroy:$handle"
        finishOutputs.remove(handle)?.forEach { a ->
            when (a) {
                is IntArray -> a.fill(-1)
                is DoubleArray -> a.fill(Double.NaN)
            }
        }
    }

    /** Handles created and never destroyed. */
    val liveCount get() = live.size
}
