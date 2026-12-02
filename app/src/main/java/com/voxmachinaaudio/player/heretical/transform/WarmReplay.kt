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

// MIRROR: copied from audio/source/WarmReplay.kt per charter.H1. Diff on change.
package com.voxmachinaaudio.player.heretical.transform

import kotlin.math.ceil

/**
 * The warm-replay arithmetic and the input-history ring of the filter-mode toggle.
 * Pure: no native, no Android. Twin: `audio/source/WarmReplay.kt` (copied under complete segregation).
 *
 * A toggle replaces the running resampler by another built on the same pair. Both are delay-compensated: output
 * frame n of either is the signal centred on source time n*Q/P (P/Q = outputRate/inputRate in lowest terms), so a
 * successor fed the same input from a source frame f0 that is a multiple of Q (its phase is zero there, as the
 * outgoing one's was at that frame) produces from output index f0*P/Q on the frames the outgoing one would have
 * continued with, provided its history is warm. It is warm once f0 <= O*Q/P - W (W = the successor's group delay plus
 * block latency, in source frames). The successor replays input [f0, F) and its first K = O - f0*P/Q outputs are
 * discarded; its output O is the next frame owed. For a pair of S, K is at most W*P/Q + P (a few thousand frames).
 */
internal object WarmReplay {

    /** The warm replay at a filter-mode toggle. False: every toggle is the declared cold splice. */
    const val ENABLED: Boolean = true

    /**
     * The crossfade across a phase-class change (linear <-> minimum phase). The two classes' time axes differ by about
     * 160 source samples, so exact replay cannot hold; the swap window mixes both kernels with complementary ramps.
     * False: such a toggle replays like any other and its time-axis step is the declared splice.
     */
    const val CROSSFADE_ACROSS_CLASSES: Boolean = true

    /** The window floor and ceiling, in milliseconds of OUTPUT time (see common/StageCrossfade.kt CrossfadeWindow, the one shared helper). */
    const val FADE_MIN_MS: Int = com.voxmachinaaudio.player.common.CrossfadeWindow.MIN_MS
    const val FADE_MAX_MS: Int = com.voxmachinaaudio.player.common.CrossfadeWindow.MAX_MS

    /**
     * The warm replay's catch-up, in OUTPUT frames. A successor primed at f0 owes K discarded outputs before its first owed frame
     * (K grows with the ratio: about 3,200 at 44.1 to 48, about 422,000 at 8 to 768). Up to this many are discarded in the one read
     * that installs it (about 5 ms on the SD855), exactly as without a budget. A larger K is BUDGETED across reads: the outgoing
     * kernel keeps playing from the ring while the successor discards at most [CATCHUP_SLICE_READS] times the read's own limit per
     * read, until its produced index equals the index the listener has reached.
     */
    const val CATCHUP_ONE_SHOT_FRAMES: Int = 16384

    /** The budgeted catch-up's slice, in multiples of the read's limit: the successor gains (this - 1) limits on the outgoing kernel per read. */
    const val CATCHUP_SLICE_READS: Int = 2

    /** Input pumped from the inner source per pull while two kernels run. */
    const val PUMP_CHUNK_FRAMES: Int = 1024

    /**
     * The ring is sized PER PAIR with no cap below the largest pair of S, because a cold splice cuts content (L3 (b) is
     * unqualified; the cold splice is for pairs outside S only). The worst pair of S is 705.6 kHz to 8 kHz: its largest
     * window is 449,920 source frames, so its ring is 2 * 449,920 + Q (882) + 2048 = 902,770 frames, which at stereo is
     * 7.22 MB of floats (28.9 MB at 8 channels). The caps below only bite beyond S.
     */
    const val RING_CAP_FRAMES: Int = 1_048_576

    /** Cap on frames x channels for the ring: 16 Mi floats = 64 MiB, so wide layouts beyond S shrink the frame count. */
    const val RING_CAP_SAMPLES: Int = 1 shl 24

    /** Slack for chunk granularity and the block the outgoing kernel is part-way through. */
    const val RING_SLACK_FRAMES: Int = 2048

    /**
     * A mode's tail in source frames: the group delay plus the block latency of its cascade, rounded up. It is both
     * the look-ahead a kernel holds (what a retired one still owes) and the history a successor needs to be warm.
     */
    fun warmFrames(
        groupDelaySourceFrames: Double,
        blockLatencySourceFrames: Double,
        spanSourceFrames: Double = 0.0,
        minimumPhase: Boolean = false,
    ): Int {
        val tail = groupDelaySourceFrames + blockLatencySourceFrames
        // Minimum phase: the group delay is reported as 0 there and D + B understates the response length; the
        // description's span (describe v3 [14]) is the window. Linear phase keeps D + B (delay-compensated: D is the history).
        return ceil(if (minimumPhase) maxOf(tail, spanSourceFrames) else tail).toInt().coerceAtLeast(0)
    }

    /** Ring length for a pair: the largest outgoing tail + the largest incoming window + one phase period + slack. */
    fun ringFrames(maxWarmFrames: Int, q: Int, channels: Int): Int {
        val want = 2L * maxWarmFrames + q + RING_SLACK_FRAMES
        val cap = minOf(RING_CAP_FRAMES.toLong(), RING_CAP_SAMPLES.toLong() / channels.coerceAtLeast(1))
        return want.coerceAtMost(cap).toInt()
    }

    /** Greatest common divisor. */
    fun gcd(a: Int, b: Int): Int {
        var x = a
        var y = b
        while (y != 0) { val t = x % y; x = y; y = t }
        return x
    }

    /** The replay a toggle performs: feed the successor input from [startFrame], discard [discardOutputs] outputs. */
    internal data class Plan(val startFrame: Long, val discardOutputs: Long)

    /**
     * The plan, or null when no lawful start exists in the ring (the toggle is then a declared cold splice).
     *
     * @param outputIndex O: output frames the outgoing kernel has produced on its axis (delivered + unserved overflow).
     * @param warmFrames W of the successor, source frames.
     * @param ringStart first source frame still held by the ring; [ringEnd] one past the last (= frames consumed).
     */
    fun plan(outputIndex: Long, p: Int, q: Int, warmFrames: Int, ringStart: Long, ringEnd: Long): Plan? {
        if (p <= 0 || q <= 0 || outputIndex < 0 || ringEnd <= 0L) return null
        val num = outputIndex * q - warmFrames.toLong() * p
        val m = Math.floorDiv(num, p.toLong() * q)
        // Before the stream's start the successor's cold start IS the true start (the outgoing one began there too).
        val start = (m * q).coerceAtLeast(0L)
        if (start < ringStart || start > ringEnd) return null
        return Plan(start, outputIndex - (start / q) * p)
    }
}

/**
 * The input-history ring now lives in the shared crossfade helper (`common/StageCrossfade.kt`):
 * the EQ and room-convolver stage crossfades use the same ring. This alias keeps the name for this package's callers and tests.
 */
internal typealias InputRing = com.voxmachinaaudio.player.common.InputRing
