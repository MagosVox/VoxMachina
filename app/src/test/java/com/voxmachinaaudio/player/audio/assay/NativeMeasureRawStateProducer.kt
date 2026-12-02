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
 * Rite of the Native Measure: a Kotlin producer of exactly the raw linear state the native meter hands the Kotlin meter
 * (lock §2.2): per retired gating block, in retire order, its frames seen, its per-channel K-weighted sums of squares
 * and its channel-summed series sums, as accumulated; at end of stream the still-open blocks oldest first; and the
 * linear peaks. It runs the meter's own pieces (the K-weighting sections [LoudnessAccumulator.kWeightingDesign] reads,
 * a [LowBandScanSeries] of its own, [TruePeakInterpolator]) in [LoudnessAccumulator.accumulate]'s order, so feeding
 * its state through [LoudnessAccumulator.scoreRetired] and [LoudnessAccumulator.finishFromRaw] must give the
 * all-Kotlin meter's figures bit for bit. It is the JVM proof of the raw-state seam, and the body of the fake native
 * meter the switch and lifetime tests use.
 */
internal class NativeMeasureRawStateProducer(private val meter: LoudnessAccumulator, sampleRateHz: Int) {
    private val ch = meter.channelCount
    private val block = meter.blockFrames
    private val hop = meter.hopFrames
    private val capacity = meter.ringCapacity
    private val series = meter.seriesCount
    private val design = meter.kWeightingDesign
    private val highShelf = Array(ch) { AssayBiquad(design[0]) }
    private val highPass = Array(ch) { AssayBiquad(design[1]) }
    private val lowBand = if (meter.lowBand != null) LowBandScanSeries(ch, sampleRateHz) else null
    private val truePeak = Array(ch) { TruePeakInterpolator() }

    private val slotK = DoubleArray(capacity * ch)
    private val slotSeries = DoubleArray(capacity * series)
    private val slotFrames = IntArray(capacity)
    private var head = 0
    private var open = 0
    private var untilOpen = 0
    var anySample = false
        private set
    var truePeakLinear = 0.0
        private set

    /** The blocks the last [accumulate] retired, laid out as [LoudnessAccumulator.scoreRetired] reads them. */
    var retiredCount = 0
        private set
    val retiredFrames = IntArray(MAX_RETIRED)
    val retiredK = DoubleArray(MAX_RETIRED * ch)
    val retiredSeries = DoubleArray(MAX_RETIRED * series)

    fun accumulate(x: FloatArray, frames: Int) {
        retiredCount = 0
        if (frames <= 0) return
        anySample = true
        for (f in 0 until frames) {
            if (untilOpen == 0) {
                val slot = (head + open) % capacity
                for (c in 0 until ch) slotK[slot * ch + c] = 0.0
                for (s in 0 until series) slotSeries[slot * series + s] = 0.0
                slotFrames[slot] = 0
                open++
                untilOpen = hop
            }
            untilOpen--
            for (c in 0 until ch) {
                val raw = x[f * ch + c].toDouble()
                val k = highPass[c].process(highShelf[c].process(raw))
                var slot = head
                for (i in 0 until open) {
                    slotK[slot * ch + c] += k * k
                    slot = if (slot == capacity - 1) 0 else slot + 1
                }
                val peak = truePeak[c].push(raw)
                if (peak > truePeakLinear) truePeakLinear = peak
                lowBand?.process(c, raw, k)
            }
            if (lowBand != null) {
                lowBand.finishFrame()
                val energy = lowBand.frameEnergy
                var slot = head
                for (i in 0 until open) {
                    for (s in energy.indices) slotSeries[slot * series + s] += energy[s]
                    slot = if (slot == capacity - 1) 0 else slot + 1
                }
                lowBand.clearFrame()
            }
            var slot = head
            for (i in 0 until open) {
                slotFrames[slot]++
                slot = if (slot == capacity - 1) 0 else slot + 1
            }
            if (open > 0 && slotFrames[head] >= block) {
                emit(head, retiredCount++, retiredFrames, retiredK, retiredSeries)
                head = if (head == capacity - 1) 0 else head + 1
                open--
            }
        }
    }

    /** Copy the block in [slot] to position [at] of the given arrays. */
    private fun emit(slot: Int, at: Int, frames: IntArray, k: DoubleArray, s: DoubleArray) {
        frames[at] = slotFrames[slot]
        System.arraycopy(slotK, slot * ch, k, at * ch, ch)
        System.arraycopy(slotSeries, slot * series, s, at * series, series)
    }

    /** The still-open blocks, oldest first: their count, frames seen, K sums and series sums. */
    fun openBlocks(): OpenBlocks {
        val frames = IntArray(capacity)
        val k = DoubleArray(capacity * ch)
        val s = DoubleArray(capacity * series)
        var slot = head
        for (i in 0 until open) {
            emit(slot, i, frames, k, s)
            slot = if (slot == capacity - 1) 0 else slot + 1
        }
        return OpenBlocks(open, frames, k, s)
    }

    /** The low band's linear peaks in [LowBandScanSeries.ownPeaks]' layout, null when the low band is off. */
    fun lowBandPeaks(): DoubleArray? = lowBand?.ownPeaks()

    class OpenBlocks(val count: Int, val frames: IntArray, val k: DoubleArray, val series: DoubleArray)

    /** Feed one slice and hand its retired blocks to [meter]. */
    fun accumulateInto(x: FloatArray, frames: Int) {
        accumulate(x, frames)
        meter.scoreRetired(retiredCount, retiredFrames, retiredK, retiredSeries)
    }

    /** End of stream: the open blocks and peaks into [meter]'s finish. */
    fun finishInto(): LoudnessAccumulator.Result {
        val o = openBlocks()
        return meter.finishFromRaw(anySample, o.count, o.frames, o.k, o.series, truePeakLinear, lowBandPeaks())
    }

    companion object {
        /** More than any one slice in these tests retires (one block per hop; the odd slicing's largest is 9973 frames). */
        const val MAX_RETIRED = 4096
    }
}
