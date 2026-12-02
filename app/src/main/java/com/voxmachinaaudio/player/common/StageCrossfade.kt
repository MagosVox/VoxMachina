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

package com.voxmachinaaudio.player.common

import kotlin.math.ceil

/**
 * The ONE crossfade helper: the window clamp, the
 * complementary linear ramp, the input-history ring and a pacing-thread crossfader over two "forms" of one stage.
 *
 * Lifted from `HotSwappableResamplerSource` (fadeFrames, the ramp in readFading) and `WarmReplay` (InputRing, the
 * FADE_MIN_MS / FADE_MAX_MS constants), so that the resampler's filter-class crossfade (arch.DSP.1(a)(v)) and the
 * EQ / room convolver stage-internal crossfades run on the same arithmetic. It lives in `common/` because that is the
 * only Vox surface the heretical lane may import (HereticalSegregationTest): the heretical resampler twin retargets
 * here too. Pure: no native, no Android.
 */
internal object CrossfadeWindow {
    /** The window floor in milliseconds of OUTPUT time: a ramp shorter than a few ms is a click. */
    const val MIN_MS: Int = 10

    /** The window ceiling in milliseconds of OUTPUT time: both forms run for the window. */
    const val MAX_MS: Int = 150

    /** [frames] (already at [outputRateHz]) clamped to [MIN_MS]..[MAX_MS] of output time. */
    fun clampFrames(frames: Long, outputRateHz: Int): Int {
        val lo = outputRateHz.toLong() * MIN_MS / 1000
        val hi = outputRateHz.toLong() * MAX_MS / 1000
        return frames.coerceIn(lo, hi).toInt()
    }

    /** A tail of [sourceFrames] source frames expressed at the output rate, then clamped (the resampler's window). */
    fun framesForSourceTail(sourceFrames: Int, outputRateHz: Int, sourceRateHz: Int): Int =
        clampFrames(ceil(sourceFrames.toDouble() * outputRateHz / sourceRateHz).toLong(), outputRateHz)

    /**
     * The stage window under the CONTENT-FLOOR law: L = clamp(4 * max(outgoing tail, incoming tail)) at
     * [rateHz]. With a linear ramp over L frames and a delay step of D = max tail, the lowest content weight across
     * the window is 1 - D / L >= 0.75. Counted AFTER the incoming prime has drained (see [StageCrossfader.begin]).
     * The resampler keeps its own rule ([framesForSourceTail]).
     */
    fun framesForContentFloor(outgoingTail: Int, incomingTail: Int, rateHz: Int): Int =
        clampFrames(4L * maxOf(outgoingTail, incomingTail, 0), rateHz)
}

/** The complementary linear ramp: output = (1 - a) * old + a * new, a = (pos + i + 0.5) / length, capped at 1. */
internal object CrossfadeRamp {
    /**
     * Mix [frames] interleaved frames. [oldAt], [newAt] and [dstAt] are sample (float) indices; [pos] is the window
     * position of the first frame and [length] the window length, both in frames. [dst] may alias a source.
     */
    fun mix(
        old: FloatArray, oldAt: Int, new: FloatArray, newAt: Int, dst: FloatArray, dstAt: Int,
        frames: Int, channels: Int, pos: Int, length: Int,
    ) {
        for (i in 0 until frames) {
            val a = ((pos + i + 0.5f) / length).coerceAtMost(1f)
            val o = oldAt + i * channels
            val n = newAt + i * channels
            val d = dstAt + i * channels
            for (c in 0 until channels) dst[d + c] = (1f - a) * old[o + c] + a * new[n + c]
        }
    }
}

/**
 * Circular history of the last [capacityFrames] input frames a stage consumed, on an absolute axis ([end] is the
 * count of frames appended since the last [clear]). One arraycopy per append (two when it wraps).
 */
internal class InputRing(val capacityFrames: Int, private val channels: Int) {
    private val buf = FloatArray(capacityFrames * channels)

    /** One past the last absolute frame held. */
    var end: Long = 0L
        private set

    /** The first absolute frame still held. */
    val start: Long get() = (end - capacityFrames).coerceAtLeast(0L)

    fun clear() { end = 0L }

    /** Append [frames] interleaved frames of [src] (from index 0). */
    fun append(src: FloatArray, frames: Int) {
        if (frames <= 0 || capacityFrames <= 0) return
        var from = 0
        var n = frames
        if (n >= capacityFrames) {  // only the last capacity frames can be held
            from = n - capacityFrames
            end += from
            n = capacityFrames
        }
        val pos = (end % capacityFrames).toInt()
        val first = minOf(n, capacityFrames - pos)
        System.arraycopy(src, from * channels, buf, pos * channels, first * channels)
        if (first < n) System.arraycopy(src, (from + first) * channels, buf, 0, (n - first) * channels)
        end += n
    }

    /** Copy up to [maxFrames] frames starting at absolute frame [at] into [dst] (index 0); returns frames copied. */
    fun copyTo(at: Long, dst: FloatArray, maxFrames: Int): Int {
        if (at < start || at >= end) return 0
        val n = minOf(maxFrames.toLong(), end - at).toInt()
        val pos = (at % capacityFrames).toInt()
        val first = minOf(n, capacityFrames - pos)
        System.arraycopy(buf, pos * channels, dst, 0, first * channels)
        if (first < n) System.arraycopy(buf, 0, dst, first * channels, (n - first) * channels)
        return n
    }
}

/** One form of a stage: processes interleaved frames in place from index 0, and reports the delay it imposes. */
internal interface CrossfadeForm {
    /** Process [frames] interleaved frames of [buf] in place (index 0). Pacing thread only. */
    fun processInPlace(buf: FloatArray, frames: Int)

    /** Frames of delay this form holds back (what an end-of-stream flush must still emit). */
    val tailFrames: Int

    /**
     * Prime zeros this form will still emit before its first real output (a cold form: its block of pre-roll; a warmed
     * form whose catch-up already drained it: 0). Read when it is the INCOMING form of a window. Default 0.
     * Any stage form with pre-roll MUST override this: the default of 0 assumes there is no prime, and a form that
     * emits prime zeros without declaring them dips to silence under the ramp.
     */
    val primeFrames: Int get() = 0
}

/**
 * The stage-internal crossfade (arch.DSP.1(a)(v) named live-apply, applied to one stage): an outgoing and an incoming
 * form of the ONE stage both run on the same input for the window and their outputs are mixed with complementary
 * linear ramps. A null form is the DRY input (the stage absent). The outgoing form first plays alone at full weight
 * for the incoming form's [CrossfadeForm.primeFrames] (the PRIME HOLD), then the ramps run over
 * [CrossfadeWindow.framesForContentFloor] = 4 * max(outgoing tail, incoming tail) clamped to
 * [CrossfadeWindow.MIN_MS]..[CrossfadeWindow.MAX_MS], so the window covers |delta D| and no frame's content weight
 * falls below 0.75 (arch.DSP.1(c)(ii)).
 *
 * Allocation: the two scratch buffers are sized at construction, which the owner does OFF the pacing thread; nothing
 * on [process] allocates. Pacing-thread-only after construction (the owner serializes it under its native lock).
 */
internal class StageCrossfader(
    private val channels: Int,
    private val rateHz: Int,
    val sliceFrames: Int = DEFAULT_SLICE_FRAMES,
) {
    private val a = FloatArray(sliceFrames * channels)
    private val b = FloatArray(sliceFrames * channels)
    private var outgoing: CrossfadeForm? = null
    private var incoming: CrossfadeForm? = null

    /** Ramp length in frames (after the prime hold); valid while [isActive]. */
    var length: Int = 0
        private set

    /** Frames at the window's start held at a = 0 (outgoing at full weight) while the incoming prime drains. */
    var holdFrames: Int = 0
        private set

    /** Frames of the window already mixed. */
    var position: Int = 0
        private set

    var isActive: Boolean = false
        private set

    /** A scratch buffer the owner may use between windows (e.g. to replay history); [sliceFrames] long. */
    val scratch: FloatArray get() = a

    /**
     * Start a window from [outgoing] to [incoming] (null = dry). The ramp holds a = 0 for the incoming form's
     * [CrossfadeForm.primeFrames] (its prime zeros drain while the outgoing form carries full weight: no dip to
     * silence), then runs [CrossfadeWindow.framesForContentFloor]. Returns the ramp length in frames.
     */
    fun begin(outgoing: CrossfadeForm?, incoming: CrossfadeForm?): Int {
        this.outgoing = outgoing
        this.incoming = incoming
        holdFrames = maxOf(incoming?.primeFrames ?: 0, 0)
        length = CrossfadeWindow.framesForContentFloor(outgoing?.tailFrames ?: 0, incoming?.tailFrames ?: 0, rateHz)
        position = 0
        isActive = true
        return length
    }

    /** End the window now (a seek installs the successor cold). */
    fun end() {
        isActive = false
        outgoing = null
        incoming = null
    }

    /** max(outgoing tail, incoming tail) while a window runs, else 0. */
    val tailFrames: Int
        get() = if (!isActive) 0 else maxOf(outgoing?.tailFrames ?: 0, incoming?.tailFrames ?: 0)

    /**
     * Run [frames] frames of [buf] (in place). Returns true ONLY when a window was active on entry and COMPLETED during
     * this call (the rest of the call after the window's last frame has then been run through the incoming form
     * alone). Returns false when no window was active on entry (the buffer is untouched) or the window is still running.
     */
    fun process(buf: FloatArray, frames: Int): Boolean {
        if (!isActive) return false
        val total = holdFrames + length
        var done = 0
        while (done < frames && isActive) {
            val n = minOf(frames - done, sliceFrames, total - position)
            System.arraycopy(buf, done * channels, a, 0, n * channels)
            System.arraycopy(buf, done * channels, b, 0, n * channels)
            outgoing?.processInPlace(a, n)
            incoming?.processInPlace(b, n)
            val h = maxOf(0, minOf(n, holdFrames - position))
            if (h > 0) System.arraycopy(a, 0, buf, done * channels, h * channels)
            if (n > h) {
                CrossfadeRamp.mix(
                    a, h * channels, b, h * channels, buf, (done + h) * channels, n - h, channels,
                    position + h - holdFrames, length,
                )
            }
            position += n
            done += n
            if (position >= total) isActive = false
        }
        if (isActive) return false
        val rest = frames - done
        val inc = incoming
        if (rest > 0 && inc != null) {
            var at = done
            while (at < frames) {
                val n = minOf(frames - at, sliceFrames)
                System.arraycopy(buf, at * channels, b, 0, n * channels)
                inc.processInPlace(b, n)
                System.arraycopy(b, 0, buf, at * channels, n * channels)
                at += n
            }
        }
        outgoing = null
        incoming = null
        return true
    }

    companion object {
        /** Frames per scratch slice (one stereo slice is 32 KB). */
        const val DEFAULT_SLICE_FRAMES: Int = 4096
    }
}
