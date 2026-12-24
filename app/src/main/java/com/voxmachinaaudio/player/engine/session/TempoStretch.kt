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

package com.voxmachinaaudio.player.engine.session

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToLong
import kotlin.math.sqrt

/** Random access to the frames a [TempoStretch] reads. */
internal fun interface TempoSource {
    /** Write the [frames] interleaved frames starting at source frame [fromFrame] into [into], from index 0. */
    fun read(fromFrame: Int, frames: Int, into: FloatArray)
}

/**
 * A pitch-preserving time stretch at a constant ratio (waveform-similarity overlap-add).
 *
 * `sourceFrames` (h) source frames become `spanFrames` (span) output frames. The output is a run of verbatim
 * copies of the source, each at a whole-frame offset (source frame = output frame + offset), joined by short
 * crossfades whose two weights sum to 1: no sample exceeds the larger of the two it is made from. One join
 * serves every channel.
 *
 * - Output frame 0 is source frame 0 at offset 0, and output frame span - 1 is source frame h - 1.
 * - The offset at any frame stays near n * (h - span) / span, computed from n, so error does not accumulate.
 * - Each beat is inside a copy whose offset maps it to beat * span / h, or to within [BEAT_GIVE_MS] of that
 *   where the source there matches the copy before it better (a held tone); every beat is measured from its
 *   own place, and material with nothing periodic in it keeps the exact one. Joins stay
 *   clear of it (within a few milliseconds of either end, where the offset is nearly the end's own, that copy
 *   is shorter or absent). Between two such points the joins are placed evenly, at least three where there is
 *   room, and each one's offset is searched for the best waveform match, within a tolerance of the straight
 *   line between them. The last join before a fixed point has no choice of offset, so the joins before it are
 *   chosen to share that mismatch.
 * - The result does not depend on how [render] calls divide the output.
 * - h == span copies the source unchanged.
 * - Pitch is that of the source within each copy. Across beats it cannot be exact: the beats' places limit the
 *   waveform, so a tone held from one to the next gains or loses up to half a cycle there less the give, spread
 *   over the joins.
 *
 * Everything is allocated by the constructor; [begin] and [render] allocate nothing. One thread.
 */
internal class TempoStretch(private val channels: Int, rateHz: Int) {
    private companion object {
        /** The most output between two joins. */
        const val SEGMENT_MS = 60L

        /** A short stretch still takes this many joins, so a mismatch is shared, if each gets [MIN_SPACING_MS]. */
        const val MIN_JOINS = 3L

        /** The closest the joins of a short stretch are packed. */
        const val MIN_SPACING_MS = 8L

        /** The length of a join: longer than one period of a 50 Hz tone. */
        const val OVERLAP_MS = 20L

        /** How far a free join's offset may sit from the straight line: half a period of a 42 Hz tone. */
        const val TOLERANCE_MS = 12L

        /** How far a beat may land from its exact place to keep a held tone in step. */
        const val BEAT_GIVE_MS = 5L

        /** A beat moves only where the source before it matches the copy running up to it at least this well. */
        const val BEAT_MATCH = 0.5

        /** No join this close after a beat: the length of a drum hit's body. */
        const val BEAT_HOLD_MS = 60L

        /** A shorter beat period is not a tempo; the beats are then ignored. */
        const val MIN_PERIOD_MS = 100L

        /** The fine search's fold rate is at most this. */
        const val FINE_RATE_HZ = 48_000

        /** The first search pass's fold rate is about this. */
        const val COARSE_RATE_HZ = 4_000

        /** The preference for a beat's exact place, per whole give moved away from it. */
        const val BEAT_BIAS = 0.1
    }

    private val segment = max(2L, SEGMENT_MS * rateHz / 1000L)
    private val overlap = max(1L, OVERLAP_MS * rateHz / 1000L)
    private val minSpacing = max(1L, MIN_SPACING_MS * rateHz / 1000L)
    private val hold = BEAT_HOLD_MS * rateHz / 1000L
    private val give = BEAT_GIVE_MS * rateHz / 1000L
    private val minPeriod = max(8L, MIN_PERIOD_MS * rateHz / 1000L).toDouble()

    // The search's units: a fine point is [fine] frames, a coarse point is [coarse] fine points.
    private val fine = max(1, (rateHz + FINE_RATE_HZ - 1) / FINE_RATE_HZ)
    private val coarse = max(1, rateHz / fine / COARSE_RATE_HZ)
    private val tolerance = max(1, (TOLERANCE_MS * rateHz / 1000L / fine / coarse).toInt()) * coarse // fine points
    private val maxPoints = max(1, (overlap / fine).toInt())
    private val maxWindow = maxPoints + 2 * tolerance

    // One block of source frames: a search window, or one side of a join.
    private val blockFrames = max(maxWindow * fine, overlap.toInt())
    private val blockA = FloatArray(blockFrames * channels)
    private val blockB = FloatArray(blockFrames * channels)

    // Folds: the outgoing side of this join and of the closing join, and the candidates for each.
    private val refA = FloatArray(maxPoints)
    private val winA = FloatArray(maxWindow)
    private val refB = FloatArray(maxPoints)
    private val winB = FloatArray(maxWindow)
    private val refAc = FloatArray(maxPoints / coarse + 1)
    private val winAc = FloatArray(maxWindow / coarse + 1)
    private val refBc = FloatArray(maxPoints / coarse + 1)
    private val winBc = FloatArray(maxWindow / coarse + 1)

    private var source: TempoSource? = null
    private var h = 0L
    private var span = 0L
    private var beat = 0.0
    private var period = 0.0 // 0: no beats

    private var at = 0L // the next output frame
    private var offset = 0L // of the copy running now

    // The stretch of output between two fixed points (the start, the beats, the end).
    private var beatIndex = 0.0
    private var fromOffset = 0L
    private var toPos = 0L
    private var toOffset = 0L
    private var toEnd = false
    private var freeFrom = 0L // joins lie in [freeFrom, freeFrom + freeLength)
    private var freeLength = 0L
    private var joins = 0L
    private var join = 0L

    // The next join.
    private var joinAt = Long.MAX_VALUE
    private var joinLength = 0L
    private var joinOffset = 0L
    private var joinMatched = false

    /**
     * Start a stretch of [sourceFrames] frames of [source] into [spanFrames] output frames.
     *
     * @param beatFrame the source frame of any one beat, in [source]'s own frame count; it may lie outside it.
     * @param beatPeriodFrames source frames between beats; 0 (or anything under 100 ms) for no beats.
     */
    fun begin(source: TempoSource, sourceFrames: Int, spanFrames: Int, beatFrame: Double, beatPeriodFrames: Double) {
        this.source = source
        h = max(0, sourceFrames).toLong()
        span = if (h == 0L) 0L else max(0, spanFrames).toLong()
        val usable = beatFrame.isFinite() && beatPeriodFrames.isFinite() && beatPeriodFrames >= minPeriod
        beat = if (usable) beatFrame.mod(beatPeriodFrames) else 0.0 // the first beat at or after frame 0
        period = if (usable) beatPeriodFrames else 0.0
        at = 0L
        offset = 0L
        joinAt = Long.MAX_VALUE
        if (h == span || span == 0L) return
        beatIndex = 0.0
        toPos = 0L
        toOffset = 0L
        toEnd = false
        nextPoint()
        nextJoin()
    }

    /** Output frames not yet rendered. */
    val remainingFrames: Int get() = (span - at).toInt()

    /**
     * Render the next [frames] output frames (fewer at the end) into [into] from index 0.
     *
     * @return the frames written.
     */
    fun render(into: FloatArray, frames: Int): Int {
        val count = min(frames.toLong(), span - at).toInt()
        var done = 0
        while (done < count) {
            if (at >= joinAt) {
                if (!joinMatched) {
                    if (join < joins - 1L) joinOffset = match()
                    joinMatched = true
                }
                if (at >= joinAt + joinLength) {
                    offset = joinOffset
                    join++
                    nextJoin()
                    continue
                }
            }
            val joining = at >= joinAt
            val edge = if (joining) joinAt + joinLength else joinAt
            val n = min(min((count - done).toLong(), edge - at), blockFrames.toLong()).toInt()
            load(at + offset, n, blockA)
            if (joining) {
                load(at + joinOffset, n, blockB)
                blend(into, done, n, (at - joinAt).toInt())
            } else {
                System.arraycopy(blockA, 0, into, done * channels, n * channels)
            }
            at += n
            done += n
        }
        return count
    }

    // out = a + w (b - a) with w from 0 to 1 (both ends excluded), held inside the larger of |a| and |b|.
    private fun blend(into: FloatArray, at: Int, frames: Int, first: Int) {
        val step = 1.0f / (joinLength + 1L)
        for (f in 0 until frames) {
            val t = (first + f + 1) * step
            val w = t * t * (3f - 2f * t)
            val base = f * channels
            val out = (at + f) * channels
            for (c in 0 until channels) {
                val a = blockA[base + c]
                val b = blockB[base + c]
                val bound = max(abs(a), abs(b))
                val v = a + w * (b - a)
                into[out + c] = if (v > bound) bound else if (v < -bound) -bound else v
            }
        }
    }

    // Move to the next pair of fixed points and lay out its joins.
    private fun nextPoint() {
        val fromPos = toPos
        val fromStart = fromPos == 0L
        fromOffset = toOffset
        var found = false
        while (period > 0.0 && !found) {
            val x = beat + beatIndex * period
            val y = (x * span / h).roundToLong()
            if (y >= span - 1L) break
            beatIndex += 1.0
            if (y > 1L && y > fromPos) {
                toPos = y
                toOffset = beatOffset(x.roundToLong() - y, y)
                found = true
            }
        }
        if (!found) {
            toPos = span - 1L
            toOffset = h - span
            toEnd = true
        }
        // The guards give way where the two points are close (the first and last stretches).
        val length = toPos - fromPos
        freeFrom = if (fromStart) 1L else fromPos + min(hold, length / 4L)
        val freeTo = if (toEnd) toPos else toPos - min(give, length / 4L) // the attack may sit this far early
        freeLength = max(0L, freeTo - freeFrom)
        joins = max(max(1L, (freeLength + segment - 1L) / segment), min(MIN_JOINS, freeLength / minSpacing))
        join = 0L
    }

    private fun joinStart(i: Long): Long {
        val each = freeLength / joins
        return freeFrom + i * freeLength / joins + (each - min(overlap, each)) / 2L
    }

    private fun nextJoin() {
        if (join >= joins) {
            if (toEnd) {
                joinAt = Long.MAX_VALUE
                return
            }
            nextPoint()
        }
        joinMatched = false
        joinLength = min(overlap, freeLength / joins)
        joinAt = joinStart(join)
        if (join == joins - 1L) {
            joinOffset = toOffset
            // The offset is given, so the join moves or shortens to read inside the source on both sides.
            val low = max(max(freeFrom, at), -toOffset)
            val high = max(low, min(freeFrom + freeLength, h - offset))
            joinLength = min(joinLength, high - low)
            joinAt = joinAt.coerceIn(low, high - joinLength)
        }
    }

    // The offset for the beat at output frame [pos]. The source just before the beat is matched against the copy
    // running up to it. Where anything within the whole tolerance matches well (something periodic is sounding),
    // the beat takes the best offset within the give; otherwise the exact one. Both sides are read ahead of the
    // beat's own attack.
    private fun beatOffset(exact: Long, pos: Long): Long {
        val limit = (min(give, min(pos, span - 1L - pos) / 8L) / fine).toInt()
        if (limit == 0) return exact
        val reach = (tolerance * fine).toLong()
        val at = pos - give - overlap - reach - max(0L, fromOffset - exact)
        fold(at + fromOffset, maxPoints, refA)
        fold(at + exact - reach, maxPoints + 2 * tolerance, winA)
        val anywhere = search(maxPoints, -tolerance, tolerance, 0.0, 0.0)
        if (similarity(refA, winA, anywhere + tolerance, maxPoints) < BEAT_MATCH) return exact
        return exact + search(maxPoints, -limit, limit, 0.0, BEAT_BIAS).toLong() * fine
    }

    // The offset of a free join: the best match to the copy running now, sharing what the closing join will need.
    private fun match(): Long {
        val left = joins - 1L - join // joins after this one
        val line = (fromOffset + (toOffset - fromOffset).toDouble() * (join + 1L) / joins).roundToLong()
        val lowest = -joinAt
        val highest = max(lowest, h - (joinStart(join + 1L) + joinLength))
        val centre = line.coerceIn(lowest, highest)
        val points = max(1, (joinLength / fine).toInt())
        val window = points + 2 * tolerance
        val closeAt = joinStart(joins - 1L)
        val start = centre - (tolerance * fine).toLong()
        fold(joinAt + offset, points, refA)
        fold(joinAt + start, window, winA)
        fold(closeAt + toOffset, points, refB)
        fold(closeAt + start, window, winB)
        val low = -min(tolerance.toLong(), (centre - lowest) / fine).toInt()
        val high = min(tolerance.toLong(), (highest - centre) / fine).toInt()
        return centre + search(points, low, high, 1.0 / (left * left), 0.0).toLong() * fine
    }

    // The shift in [low]..[high] fine points (-tolerance <= low <= 0 <= high <= tolerance) whose window in winA best matches refA, winA's first
    // point being shift -tolerance; with a [share], winB must also match refB. A coarse pass, then a fine one.
    private fun search(points: Int, low: Int, high: Int, share: Double, bias: Double): Int {
        var from = low
        var to = high
        val coarsePoints = points / coarse
        if (coarsePoints > 0) {
            val window = (points + 2 * tolerance) / coarse
            shrink(refA, refAc, coarsePoints)
            shrink(winA, winAc, window)
            if (share > 0.0) {
                shrink(refB, refBc, coarsePoints)
                shrink(winB, winBc, window)
            }
            val reachCoarse = tolerance / coarse
            var best = 0
            var bestCost = Double.MAX_VALUE
            for (j in -reachCoarse..reachCoarse) {
                if (j * coarse < low || j * coarse > high) continue
                val cost = cost(refAc, winAc, refBc, winBc, j + reachCoarse, coarsePoints, share) +
                    bias * abs(j * coarse) / high.coerceAtLeast(1)
                if (cost < bestCost) {
                    bestCost = cost
                    best = j
                }
            }
            from = max(low, (best - 1) * coarse)
            to = min(high, (best + 1) * coarse)
        }
        var chosen = 0
        var chosenCost = Double.MAX_VALUE
        for (j in from..to) {
            val cost = cost(refA, winA, refB, winB, j + tolerance, points, share) + bias * abs(j) / high.coerceAtLeast(1)
            if (cost < chosenCost) {
                chosenCost = cost
                chosen = j
            }
        }
        return chosen
    }

    private fun cost(
        refNow: FloatArray, winNow: FloatArray, refClose: FloatArray, winClose: FloatArray,
        shift: Int, points: Int, share: Double,
    ): Double {
        val now = 1.0 - similarity(refNow, winNow, shift, points)
        return if (share > 0.0) max(now, (1.0 - similarity(refClose, winClose, shift, points)) * share) else now
    }

    // Normalised cross-correlation, -1..1; 0 when either side is silent.
    private fun similarity(ref: FloatArray, win: FloatArray, shift: Int, points: Int): Double {
        var dot = 0f
        var er = 0f
        var ew = 0f
        for (i in 0 until points) {
            val r = ref[i]
            val w = win[shift + i]
            dot += r * w
            er += r * r
            ew += w * w
        }
        val energy = er.toDouble() * ew.toDouble()
        return if (energy > 0.0) dot / sqrt(energy) else 0.0
    }

    // The mono fold of [points] fine points from source frame [from]: each is the sum of [fine] frames of all channels.
    private fun fold(from: Long, points: Int, out: FloatArray) {
        val frames = points * fine
        load(from, frames, blockA)
        var k = 0
        for (p in 0 until points) {
            var sum = 0f
            for (s in 0 until fine * channels) sum += blockA[k++]
            out[p] = sum
        }
    }

    private fun shrink(src: FloatArray, out: FloatArray, points: Int) {
        var k = 0
        for (p in 0 until points) {
            var sum = 0f
            for (s in 0 until coarse) sum += src[k++]
            out[p] = sum
        }
    }

    // Source frames [from, from + frames) into [into]; frames outside [0, h) read as silence.
    private fun load(from: Long, frames: Int, into: FloatArray) {
        val before = min(max(0L, -from), frames.toLong()).toInt()
        val inside = max(0L, min(from + frames, h) - (from + before)).toInt()
        if (inside > 0) {
            source!!.read((from + before).toInt(), inside, into)
            if (before > 0) System.arraycopy(into, 0, into, before * channels, inside * channels)
        }
        if (before > 0) into.fill(0f, 0, before * channels)
        if (before + inside < frames) into.fill(0f, (before + inside) * channels, frames * channels)
    }
}
