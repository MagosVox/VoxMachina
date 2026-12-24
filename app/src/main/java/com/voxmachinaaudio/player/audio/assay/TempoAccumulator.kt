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

import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * The beat over one stretch of a track, judged on that stretch alone, in seconds. A stretch without a steady beat has a
 * period of 0.
 *
 * @property periodSec the beat period there.
 * @property beatSec a beat: the first one from the decoded start, or for [TempoGrid.tail] the last one, back from the
 *   decoded end. Every other beat of the stretch is a whole number of periods from it.
 */
data class BeatGrid(val periodSec: Double, val beatSec: Double) {
    companion object {
        /** No steady beat: all zeros. */
        val NONE = BeatGrid(0.0, 0.0)
    }
}

/**
 * What is kept of one track's tempo.
 *
 * @property head the beat of the stretch from the first sound.
 * @property tail the beat of the stretch to the last sound.
 * @property firstBlockEndSec where the first block ends, from the decoded start.
 * @property blockStepSec the distance from one block's end to the next.
 * @property blocks the beat of a stretch ending at [firstBlockEndSec], and then every [blockStepSec] after it, up to
 *   the last sound.
 */
data class TempoGrid(
    val head: BeatGrid,
    val tail: BeatGrid,
    val firstBlockEndSec: Double,
    val blockStepSec: Double,
    val blocks: List<BeatGrid>,
) {
    /** The grid of the latest block ending at or before [timeSec] seconds; [BeatGrid.NONE] when no block ends by it. */
    fun blockEndingBy(timeSec: Double): BeatGrid {
        if (blocks.isEmpty() || !(timeSec >= firstBlockEndSec)) return BeatGrid.NONE
        return blocks[min(((timeSec - firstBlockEndSec) / blockStepSec).toInt(), blocks.lastIndex)]
    }

    /**
     * Little-endian 4-byte floats: the head's period and beat, the tail's, the first block's end and the block step,
     * then each block's period and beat.
     */
    fun encode(): ByteArray {
        val out = ByteBuffer.allocate(HEADER_BYTES + blocks.size * BLOCK_BYTES).order(ByteOrder.LITTLE_ENDIAN)
        out.put(head).put(tail).putFloat(firstBlockEndSec.toFloat()).putFloat(blockStepSec.toFloat())
        for (block in blocks) out.put(block)
        return out.array()
    }

    private fun ByteBuffer.put(grid: BeatGrid): ByteBuffer =
        putFloat(grid.periodSec.toFloat()).putFloat(grid.beatSec.toFloat())

    companion object {
        /** No beat anywhere. */
        val NONE = TempoGrid(BeatGrid.NONE, BeatGrid.NONE, 0.0, 0.0, emptyList())

        private const val HEADER_BYTES = 6 * Float.SIZE_BYTES
        private const val BLOCK_BYTES = 2 * Float.SIZE_BYTES

        /** The inverse of [encode], to 4-byte float precision; [NONE] for an array that is not one. */
        fun decode(bytes: ByteArray): TempoGrid {
            if (bytes.size < HEADER_BYTES || (bytes.size - HEADER_BYTES) % BLOCK_BYTES != 0) return NONE
            val floats = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer()
            val values = DoubleArray(floats.remaining()) { floats.get(it).toDouble() }
            if (values.any { !(it >= 0.0 && it.isFinite()) }) return NONE
            val count = (bytes.size - HEADER_BYTES) / BLOCK_BYTES
            val step = values[5]
            if (count > 0 && step <= 0.0) return NONE
            val blocks = List(count) { BeatGrid(values[6 + 2 * it], values[7 + 2 * it]) }
            return TempoGrid(BeatGrid(values[0], values[1]), BeatGrid(values[2], values[3]), values[4], step, blocks)
        }
    }
}

/**
 * Finds the beat at each end of a track, and through it, from its decoded audio, fed in slices of any size (the
 * result does not depend on the slicing).
 *
 * The channels are folded to mono and box-decimated to about 11 kHz, so the cost per second of audio hardly depends
 * on the source rate. An onset envelope (spectral flux) is taken at a hop near 10 ms. [finish] takes each stretch on
 * its own: the coarse period by autocorrelation over 60 to 180 BPM, sharpened on longer lags; the beat phase in
 * overlapping eight-beat windows laid from the stretch's outer edge, and in the four beats at that edge; one period
 * and phase fitted to them by least squares. A quiet lead-in or lead-out is outside the ends. No half or double time
 * folding: a period is never scaled into a preferred range.
 *
 * Memory is one float per hop, added a block at a time about every forty seconds of audio, and stops at
 * [MAX_SECONDS]; a longer track has no grid. Samples that are not finite count as no onset.
 */
internal class TempoAccumulator(private val sampleRateHz: Int, private val channelCount: Int) {
    private val factor = max(1, sampleRateHz / TARGET_RATE_HZ)
    private val hop = max(1, (sampleRateHz.toDouble() / factor * HOP_SECONDS).roundToInt())
    private val hopSec = hop.toDouble() * factor / sampleRateHz
    private val fft = KotlinRealFft(FFT_SIZE)
    private val window = DoubleArray(FFT_SIZE) { 0.5 - 0.5 * cos(2.0 * PI * it / FFT_SIZE) }
    private val ring = DoubleArray(FFT_SIZE)
    private val re = DoubleArray(FFT_SIZE)
    private val im = DoubleArray(FFT_SIZE)
    private var previous = DoubleArray(FFT_SIZE / 2 + 1)
    private var current = DoubleArray(FFT_SIZE / 2 + 1)
    private var ringPosition = 0
    private var sinceFrame = 0
    private var boxSum = 0.0
    private var boxCount = 0
    private var inputFrames = 0L
    private val chunks = ArrayList<FloatArray>()
    private var envelopeSize = 0
    private val maxEnvelopeSize = (MAX_SECONDS / hopSec).toInt()
    private var overflowed = false

    init {
        require(sampleRateHz > 0 && channelCount > 0)
    }

    /** Folds [frameCount] frames of [interleaved] in. The array is only read. */
    fun accumulate(interleaved: FloatArray, frameCount: Int) {
        inputFrames += frameCount
        if (overflowed) return
        var index = 0
        repeat(frameCount) {
            var sum = 0.0
            for (c in 0 until channelCount) sum += interleaved[index++]
            boxSum += sum
            if (++boxCount == factor) {
                ring[ringPosition] = if (boxSum.isFinite()) boxSum / (factor * channelCount) else 0.0
                ringPosition = (ringPosition + 1) and (FFT_SIZE - 1)
                boxSum = 0.0
                boxCount = 0
                if (++sinceFrame == hop) {
                    sinceFrame = 0
                    takeFrame()
                }
            }
        }
    }

    /** One onset value: the summed rise of the log magnitude spectrum since the previous frame. */
    private fun takeFrame() {
        if (envelopeSize >= maxEnvelopeSize) {
            overflowed = true
            return
        }
        for (i in 0 until FFT_SIZE) {
            re[i] = ring[(ringPosition + i) and (FFT_SIZE - 1)] * window[i]
            im[i] = 0.0
        }
        fft.forwardReal(re, im)
        var flux = 0.0
        for (k in 1..FFT_SIZE / 2) {
            val amplitude = sqrt(re[k] * re[k] + im[k] * im[k]) * 4.0 / FFT_SIZE
            val level = ln(1.0 + COMPRESSION * amplitude)
            current[k] = level
            if (level > previous[k]) flux += level - previous[k]
        }
        val swap = previous
        previous = current
        current = swap
        if (envelopeSize % CHUNK == 0) chunks.add(FloatArray(CHUNK))
        chunks[envelopeSize / CHUNK][envelopeSize % CHUNK] = if (flux.isFinite()) flux.toFloat() else 0f
        envelopeSize++
    }

    /**
     * The grid of everything fed in. A stretch is kept only when one period and phase fit it closely enough
     * ([STEADINESS_FLOOR]). An end whose first or last sound lies more than [MAX_EDGE_GAP_SECONDS] inside the decoded
     * audio has no beat.
     */
    fun finish(): TempoGrid {
        val size = envelopeSize
        if (overflowed || size * hopSec < MIN_SECONDS) return TempoGrid.NONE
        val onsets = onsetPeaks(size)

        // The first and last sound: the outermost onsets at least a small part of a typical eight beats' strongest.
        var first = 0
        var last = size - 1
        val span = (BEATS_PER_WINDOW * period(onsets, 0, size)).toInt()
        if (span in 1..size) {
            val strongest = ArrayList<Float>()
            var start = 0
            while (start + span <= size) {
                var best = 0f
                for (i in start until start + span) best = max(best, onsets[i])
                strongest.add(best)
                start += span
            }
            val typical = strongest.sorted()[strongest.size / 2]
            while (first < size - 1 && onsets[first] < SOUND_FRACTION * typical) first++
            while (last > 0 && onsets[last] < SOUND_FRACTION * typical) last--
        }

        val length = (STRETCH_SECONDS / hopSec).toInt()
        var head = BeatGrid.NONE
        var tail = BeatGrid.NONE
        val headTo = min(size, first + length)
        if (headTo - first >= length / 2) {
            val period = period(onsets, first, headTo)
            val from = max(0.0, first - period / 2)
            if (period > 0.0 && first * hopSec <= MAX_EDGE_GAP_SECONDS) {
                head = fit(onsets, period, from, min(size.toDouble(), from + length), false, false)
            }
        }
        val tailFrom = max(0, last - length)
        if (last - tailFrom >= length / 2) {
            val period = period(onsets, tailFrom, last)
            val to = min(size.toDouble(), last + period / 2)
            val gapAfter = inputFrames.toDouble() / sampleRateHz - last * hopSec
            if (period > 0.0 && gapAfter <= MAX_EDGE_GAP_SECONDS) {
                tail = fit(onsets, period, max(0.0, to - length), to, true, true)
            }
        }
        val blocks = ArrayList<BeatGrid>()
        var end = first + length
        while (end <= last) {
            val period = period(onsets, end - length, end)
            blocks.add(
                if (period > 0.0) {
                    fit(onsets, period, (end - length).toDouble(), end.toDouble(), true, false)
                } else {
                    BeatGrid.NONE
                },
            )
            end += length / 2
        }
        return TempoGrid(head, tail, (first + length) * hopSec, (length / 2) * hopSec, blocks)
    }

    /** The envelope above its local mean, lightly smoothed. */
    private fun onsetPeaks(size: Int): FloatArray {
        val raw = FloatArray(size) { chunks[it / CHUNK][it % CHUNK] }
        val half = (LOCAL_MEAN_SECONDS / hopSec / 2).roundToInt()
        val above = FloatArray(size)
        var sum = 0.0
        var low = 0
        var high = 0
        for (i in 0 until size) {
            while (high < min(size, i + half + 1)) sum += raw[high++]
            while (low < i - half) sum -= raw[low++]
            above[i] = max(0.0, raw[i] - sum / (high - low)).toFloat()
        }
        fun at(j: Int) = if (j in 0 until size) above[j] else 0f
        return FloatArray(size) { i -> at(i) + 0.5f * (at(i - 1) + at(i + 1)) + 0.25f * (at(i - 2) + at(i + 2)) }
    }

    /**
     * The beat period, in hops, of [onsets] over [from, to). 0.0 where the span is too short or holds nothing
     * periodic. It can name a multiple or a half of the beat: a loud off-beat hat can be read as the beat, and from
     * 120 BPM up a snare as loud as the kick can be read as every other beat.
     */
    private fun period(onsets: FloatArray, from: Int, to: Int): Double {
        val length = to - from
        val minLag = floor(MIN_PERIOD_SECONDS / hopSec).toInt()
        val maxLag = ceil(MAX_PERIOD_SECONDS / hopSec).toInt()
        if (length < MIN_PERIODS * maxLag) return 0.0
        var mean = 0.0
        for (i in from until to) mean += onsets[i]
        mean /= length
        val centred = FloatArray(length) { (onsets[from + it] - mean).toFloat() }
        if (autocorrelation(centred, 0) <= 1e-9) return 0.0
        val scores = DoubleArray(maxLag + 2)
        for (lag in minLag - 1..maxLag + 1) scores[lag] = autocorrelation(centred, lag)
        val heights = DoubleArray(maxLag + 1)
        var top = 0.0
        for (lag in minLag..maxLag) {
            if (scores[lag] >= scores[lag - 1] && scores[lag] >= scores[lag + 1]) {
                heights[lag] = scores[lag]
                top = max(top, heights[lag])
            }
        }
        if (top <= 0.0) return 0.0
        // The fundamental: the shortest peak that all but ties the highest one (a pulse also peaks at its multiples).
        var coarse = minLag
        while (heights[coarse] < NEAR_TIE * top) coarse++
        // Accented beats (kick, then snare) make two beats repeat more closely than one does. A peak at half the
        // period that carries a fair share of its height is taken as the beat.
        var half = 0
        for (lag in max(minLag, coarse / 2 - 1)..coarse / 2 + 1) if (heights[lag] > heights[half]) half = lag
        if (heights[half] >= HALF_SUPPORT * heights[coarse]) coarse = half
        var period = coarse + vertex(scores[coarse - 1], scores[coarse], scores[coarse + 1])
        // Sharpen the period on ever longer lags: the same error in the lag is shared among more beats.
        var multiple = 2
        while (multiple * period < length / 2) {
            val centre = (multiple * period).roundToInt()
            val near = DoubleArray(REFINE_SPAN * 2 + 1) { autocorrelation(centred, centre - REFINE_SPAN + it) }
            var at = 0
            for (i in near.indices) if (near[i] > near[at]) at = i
            if (at == 0 || at == near.size - 1) break
            period = (centre - REFINE_SPAN + at + vertex(near[at - 1], near[at], near[at + 1])) / multiple
            multiple *= 2
        }
        return period
    }

    private fun autocorrelation(values: FloatArray, lag: Int): Double {
        var sum = 0.0
        for (i in 0 until values.size - lag) sum += values[i] * values[i + lag]
        return sum / values.size
    }

    /** The offset, in steps, of the parabola's peak through three equally spaced values whose middle is highest. */
    private fun vertex(before: Double, peak: Double, after: Double): Double {
        val curve = before - 2 * peak + after
        return if (curve < 0.0) (0.5 * (before - after) / curve).coerceIn(-0.5, 0.5) else 0.0
    }

    /**
     * One stretch, [from, to) in hops. Beat phase per eight-beat window, the windows overlapping by half and laid
     * from the outer edge ([outerLast]: that edge is [to]), plus one of [EDGE_BEATS] at that edge, so beats that
     * slow or stray there count as a deviation like any other; then one period and phase over them all.
     * [fromEnd]: the grid's beat is given back from the decoded end.
     */
    private fun fit(
        onsets: FloatArray,
        period: Double,
        from: Double,
        to: Double,
        outerLast: Boolean,
        fromEnd: Boolean,
    ): BeatGrid {
        val size = onsets.size
        val length = BEATS_PER_WINDOW * period
        val step = length / 2
        val regular = floor((to - from - length) / step).toInt() + 1
        if (regular < MIN_WINDOWS) return BeatGrid.NONE
        val count = regular + 1
        val edge = if (outerLast) regular else 0
        val candidates = ceil(period / PHASE_STEP).toInt()
        val scores = DoubleArray(candidates)
        val centres = DoubleArray(count)
        val phases = DoubleArray(count)
        val strengths = DoubleArray(count)
        for (w in 0 until count) {
            val start = when {
                w != edge && outerLast -> to - length - (regular - 1 - w) * step
                w != edge -> from + (w - 1) * step
                outerLast -> to - EDGE_BEATS * period
                else -> from
            }
            val end = start + if (w == edge) EDGE_BEATS * period else length
            for (c in 0 until candidates) {
                var position = c * period / candidates + ceil((start - c * period / candidates) / period) * period
                var sum = 0.0
                while (position < end) {
                    val i = position.toInt()
                    if (i >= 0 && i + 1 < size) sum += onsets[i] + (position - i) * (onsets[i + 1] - onsets[i])
                    position += period
                }
                scores[c] = sum
            }
            var at = 0
            for (c in 1 until candidates) if (scores[c] > scores[at]) at = c
            val offset = vertex(scores[(at + candidates - 1) % candidates], scores[at], scores[(at + 1) % candidates])
            centres[w] = (start + end) / 2
            phases[w] = (at + offset) * period / candidates
            strengths[w] = scores[at]
        }

        // A window with next to no onsets (silence, a held chord) says nothing about the beat.
        val quiet = strengths.sorted()[count / 2] * QUIET_FRACTION
        var used = 0
        var previousPhase = 0.0
        for (w in 0 until count) {
            if (strengths[w] <= 0.0 || strengths[w] < quiet) continue
            var phase = phases[w]
            if (used > 0) phase += Math.round((previousPhase - phase) / period) * period
            previousPhase = phase
            centres[used] = centres[w]
            phases[used] = phase
            used++
        }
        if (used < MIN_WINDOWS || used * 2 < count) return BeatGrid.NONE

        var meanCentre = 0.0
        var meanPhase = 0.0
        for (w in 0 until used) {
            meanCentre += centres[w]
            meanPhase += phases[w]
        }
        meanCentre /= used
        meanPhase /= used
        var covariance = 0.0
        var variance = 0.0
        for (w in 0 until used) {
            covariance += (centres[w] - meanCentre) * (phases[w] - meanPhase)
            variance += (centres[w] - meanCentre) * (centres[w] - meanCentre)
        }
        val slope = if (variance > 0.0) covariance / variance else 0.0
        val intercept = meanPhase - slope * meanCentre
        var largest = 0.0
        for (w in 0 until used) largest = max(largest, abs(phases[w] - intercept - slope * centres[w]))
        // 1 for a perfect fit, falling with the largest deviation of any window from it.
        val confidence = 1.0 - largest * hopSec / MAX_DEVIATION_SECONDS
        if (!(confidence >= STEADINESS_FLOOR)) return BeatGrid.NONE

        // A beat falls at t where t = intercept + slope * t + k * period.
        val periodSec = period / (1.0 - slope) * hopSec
        // A frame's flux peaks on a transient this far from the frame's own sample position.
        val frameOffsetSec = (0.5 * hop - 0.25 * FFT_SIZE) * factor / sampleRateHz
        val beatSec = intercept / (1.0 - slope) * hopSec + frameOffsetSec
        val durationSec = inputFrames.toDouble() / sampleRateHz
        return BeatGrid(periodSec, (if (fromEnd) durationSec - beatSec else beatSec).mod(periodSec))
    }

    private companion object {
        /** The length of audio each grid is judged on. */
        const val STRETCH_SECONDS = 24.0
        const val STEADINESS_FLOOR = 0.5
        const val MAX_EDGE_GAP_SECONDS = 8.0
        const val TARGET_RATE_HZ = 11_025
        const val HOP_SECONDS = 0.01
        const val FFT_SIZE = 256
        const val COMPRESSION = 20.0
        const val CHUNK = 4_096
        const val MIN_SECONDS = 15.0
        const val MAX_SECONDS = 3 * 3600.0
        const val LOCAL_MEAN_SECONDS = 1.0
        const val MIN_PERIOD_SECONDS = 60.0 / 180
        const val MAX_PERIOD_SECONDS = 60.0 / 60
        const val MIN_PERIODS = 4
        const val NEAR_TIE = 0.9
        const val HALF_SUPPORT = 0.6
        const val REFINE_SPAN = 3
        const val BEATS_PER_WINDOW = 8
        const val EDGE_BEATS = 4
        const val MIN_WINDOWS = 3
        const val PHASE_STEP = 0.25
        const val QUIET_FRACTION = 0.1
        const val SOUND_FRACTION = 0.03
        const val MAX_DEVIATION_SECONDS = 0.04
    }
}
