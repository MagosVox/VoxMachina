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

package com.voxmachinaaudio.player.audio.luminous

/**
 * The reader's own monotonic content clock.
 *
 * The route publishes a heard-position estimate (a [Presentation]: a stamp and the monotonic instant at which it
 * held -- the true presentation timestamp where the device returns one, the playback head / frames-read clock
 * otherwise). The estimate arrives a few times per second and jitters. This clock turns it into a smooth,
 * monotonic content position, in the producer's stamp units, that the stage can read once per frame:
 *
 *  - it advances in real time while the route is playing, and holds while it is not;
 *  - it is SLEWED toward the route's estimate (rate 0 .. 1.5x of real time), never snapped, so jitter does not
 *    shake the picture;
 *  - it NEVER STEPS BACK except at an epoch (a seek, a swap, a recreate): content that was heard stays heard.
 *    A clock that has run ahead of the estimate holds (rate 0) until the estimate catches up;
 *  - an error larger than [STEP_FORWARD_NS] ahead of the clock is closed by a forward step (stepping forward
 *    never contradicts what was drawn).
 *
 * Pure: no Android, no wall clock of its own. Every call carries `nowNs` (System.nanoTime), so the JVM test can
 * drive it against a modelled head and consume cursor under virtual time.
 */
internal class LuminousContentClock(
    private val maxExtrapolationNs: Long = MAX_EXTRAPOLATION_NS,
) {
    /** One route heard-position sample, as the ring publishes it. */
    data class Presentation(
        val epoch: Int,
        /** TIMESTAMP, HEAD or WIRE: the clock treats every kind as the route's position estimate; only the producer's latch (and, for WIRE, the DAC latency no descriptor declares) tells them apart. */
        val kind: Int,
        val playing: Boolean,
        val stampsPerSecond: Long,
        val heardStamp: Long,
        val atNs: Long,
    )

    private var epoch: Int = Int.MIN_VALUE
    private var stamp: Double = Double.NaN
    private var lastNowNs: Long = 0L

    /** The content clock in stamp units, or NaN until the first valid presentation of the epoch. */
    val contentStamp: Double get() = stamp

    /** True once the clock has a position in the current epoch. */
    val isRunning: Boolean get() = !stamp.isNaN()

    /** Forget everything (a new reader, or a ring that lost its owner). */
    fun reset() {
        epoch = Int.MIN_VALUE
        stamp = Double.NaN
        lastNowNs = 0L
    }

    /**
     * Advance to [nowNs]. [ringEpoch] is the ring's current epoch; [presentation] is the route's latest
     * heard-position sample or null when none is valid. A presentation whose epoch differs from [ringEpoch] is
     * ignored (it belongs to a session or track that no longer exists).
     *
     * @return the content stamp, or NaN while unplaced.
     */
    fun advance(nowNs: Long, ringEpoch: Int, presentation: Presentation?): Double {
        if (ringEpoch != epoch) {            // an epoch: the one place the clock may step back (to nothing)
            epoch = ringEpoch
            stamp = Double.NaN
            lastNowNs = nowNs
        }
        val dtNs = (nowNs - lastNowNs).coerceAtLeast(0L)
        lastNowNs = nowNs

        val p = presentation
        if (p == null || p.epoch != ringEpoch || p.stampsPerSecond <= 0L) return stamp
        val sps = p.stampsPerSecond.toDouble()

        val rawAgeNs = nowNs - p.atNs
        val capped = p.playing && rawAgeNs > maxExtrapolationNs
        val target = if (p.playing) {
            p.heardStamp + rawAgeNs.coerceAtMost(maxExtrapolationNs) * sps / NS_PER_S
        } else {
            p.heardStamp.toDouble()
        }

        if (stamp.isNaN()) {                  // first placement of the epoch
            stamp = target
            return stamp
        }

        val dtStamps = dtNs * sps / NS_PER_S
        var next: Double
        if (!p.playing) {
            // Paused: close any remaining distance to the final heard position at no more than real time, and
            // otherwise hold. Never run past the estimate, never step back.
            next = if (target > stamp) minOf(target, stamp + dtStamps) else stamp
        } else {
            // Free-run one step, THEN measure the error against that advanced position. Measuring before the
            // advance would carry a spurious +dt and make the clock lead the route by one frame period at
            // equilibrium; this way the steady-state error is zero at any frame rate.
            val free = stamp + dtStamps
            val errStamps = target - free
            val errNs = errStamps / sps * NS_PER_S
            next = if (errNs > STEP_FORWARD_NS - dtNs) {
                target                                         // far behind: step forward
            } else {
                // First-order slew: close (dt / TAU) of the error per step, bounded so the effective rate stays
                // within [0, MAX_RATE] of real time (never backward).
                val gain = (dtNs / TAU_NS).coerceAtMost(1.0)
                val corr = (errStamps * gain).coerceIn(-dtStamps, (MAX_RATE - 1.0) * dtStamps)
                free + corr
            }
            // A route that stopped reporting does not run on: hold at the extrapolation cap.
            if (capped && next > target) next = target
        }
        if (next > stamp) stamp = next        // monotonic within an epoch
        return stamp
    }

    companion object {
        private const val NS_PER_S = 1_000_000_000.0
        /** A presentation sample is never extrapolated further than this (a stalled route must not run on). */
        const val MAX_EXTRAPOLATION_NS = 1_000_000_000L
        /** Slew time constant: the rate correction is (error / TAU), bounded to [0, MAX_RATE]. */
        const val TAU_NS = 250_000_000.0
        const val MAX_RATE = 1.5
        /** Behind the estimate by more than this: step forward instead of slewing. */
        const val STEP_FORWARD_NS = 400_000_000.0
    }
}
