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

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

/**
 * Rite of the Luminous Immersion G1 -- the JVM placement test (campaign section 6, G1): the reader's content clock against a
 * MODELLED route (timestamp, head and frames-read cursors) under VIRTUAL time (every call carries its own `nowNs`; nothing
 * sleeps, nothing reads a wall clock).
 *
 * The model is written here from the physics of an output route, never from the clock's code:
 *  - the true heard position at time t is `heard(t) = H0 + (t - t0) * sps` while playing (frames);
 *  - a TIMESTAMP publication reports `(heard(t), t)` exactly (AudioTrack.getTimestamp / AAudioStream_getTimestamp);
 *  - a HEAD publication reports the playback head, which counts frames the device has CONSUMED and so runs ahead of what is
 *    audible by the output latency L: `(heard(t) + L * sps, t)`;
 *  - the sink publishes at most every 20 ms; the stage reads the clock every 1/60 s.
 *
 * Expected values are therefore `heard(now)` (timestamp route) or `heard(now) + L*sps` (head fallback), derived arithmetically.
 * Time constants of the slew (tau, rate bounds) are NOT used as expectations: the tests assert the spec's behaviours (monotonic,
 * slewed not snapped, back-step only at an epoch, head before the first timestamp) with generous convergence bounds.
 */
class LuminousContentClockPlacementTest {

    private val sps = 48_000L
    private val frameNs = 16_666_667L          // 60 Hz stage
    private val pubNs = 20_000_000L            // the sink's publish cadence
    private val t0 = 1_000_000_000L            // an arbitrary monotonic origin (virtual)

    /** The modelled route. */
    private inner class Route(val latencyMs: Long, val h0: Long = 100_000L) {
        fun heard(tNs: Long): Double = h0 + (tNs - t0) * sps / 1e9
        fun head(tNs: Long, epoch: Int, playing: Boolean = true) = LuminousContentClock.Presentation(
            epoch = epoch, kind = LuminousRingFormat.PRESENTATION_HEAD, playing = playing, stampsPerSecond = sps,
            heardStamp = (heard(tNs) + latencyMs * sps / 1000.0).toLong(), atNs = tNs,
        )
        fun timestamp(tNs: Long, epoch: Int, playing: Boolean = true) = LuminousContentClock.Presentation(
            epoch = epoch, kind = LuminousRingFormat.PRESENTATION_TIMESTAMP, playing = playing, stampsPerSecond = sps,
            heardStamp = heard(tNs).toLong(), atNs = tNs,
        )
    }

    /** Runs the clock at 60 Hz from [fromNs] to [toNs], feeding the latest publication from [pub] (null before the first). */
    private fun run(
        clock: LuminousContentClock,
        fromNs: Long,
        toNs: Long,
        epoch: Int = 1,
        pub: (Long) -> LuminousContentClock.Presentation?,
        onStep: (nowNs: Long, stamp: Double) -> Unit = { _, _ -> },
    ) {
        var now = fromNs
        var lastPubAt = fromNs - 2 * pubNs
        var latest: LuminousContentClock.Presentation? = null
        while (now <= toNs) {
            if (now - lastPubAt >= pubNs) {
                pub(now)?.let { latest = it }
                lastPubAt = now
            }
            val s = clock.advance(now, epoch, latest)
            onStep(now, s)
            now += frameNs
        }
    }

    /**
     * TA1 (what tested): drives the clock with no presentation, and with a presentation whose epoch is not the ring's, and
     *   asserts the clock stays unplaced (NaN, isRunning false).
     * TA2 (user-observable): before the route has said where it is, or when its report belongs to a finished track, the stage
     *   draws nothing from the future or the past; it waits.
     * TA3 (semantics): section 5.1 Placement; Epoch ("content discarded and never heard is never shown").
     */
    @Test
    fun the_clock_is_unplaced_until_the_route_reports_in_the_current_epoch() {
        val clock = LuminousContentClock()
        val route = Route(latencyMs = 40)
        run(clock, t0, t0 + 500_000_000L, epoch = 1, pub = { null })
        assertTrue(clock.contentStamp.isNaN())
        assertFalse(clock.isRunning)
        run(clock, t0 + 600_000_000L, t0 + 1_000_000_000L, epoch = 2, pub = { route.timestamp(it, epoch = 1) })
        assertTrue("a report from epoch 1 must not place an epoch-2 clock", clock.contentStamp.isNaN())
    }

    /**
     * TA1 (what tested): the route publishes only HEAD presentations (no timestamp has ever arrived). Over 3 s asserts the
     *   clock equals the head's extrapolated position `heard(now) + L*sps` within 2 frames at every 60 Hz step.
     * TA2 (user-observable): on a device that returns no timestamp, the waveform is still placed by the playback head, in time
     *   with the head's own notion of position, rather than frozen or invented.
     * TA3 (semantics): campaign R7 / section 5.2 "the per-route clocks are the fallback until the first timestamp arrives, and
     *   where a device returns none". The head leads the audible position by L = 40 ms: the fallback is the head, not the truth.
     */
    @Test
    fun before_any_timestamp_the_clock_follows_the_head() {
        val clock = LuminousContentClock()
        val route = Route(latencyMs = 40)
        var worst = 0.0
        var steps = 0
        run(clock, t0, t0 + 3_000_000_000L, pub = { route.head(it, 1) }) { now, s ->
            val want = route.heard(now) + 40 * sps / 1000.0
            worst = maxOf(worst, abs(s - want)); steps++
        }
        assertTrue("clock must be placed", clock.isRunning)
        assertTrue("worst error $worst frames over $steps steps", worst <= 2.0)
    }

    /**
     * TA1 (what tested): 10 s of a route whose publications are jittery (heard position wrong by up to +/-8 ms per
     *   publication, seeded), read at 60 Hz. Asserts the content clock never decreases between any two consecutive reads.
     * TA2 (user-observable): the waveform scrolls steadily forward; a late or early report never makes it stutter backwards.
     * TA3 (semantics): campaign section 5.1 "the reader keeps its own monotonic content clock ... never stepping back except at
     *   an epoch" (L10 Placement).
     */
    @Test
    fun the_clock_is_monotonic_under_jittery_estimates() {
        val clock = LuminousContentClock()
        val route = Route(latencyMs = 0)
        val rng = java.util.Random(20261111)
        var prev = Double.NEGATIVE_INFINITY
        var steps = 0
        run(clock, t0, t0 + 10_000_000_000L, pub = { t ->
            val jitterFrames = ((rng.nextDouble() * 2 - 1) * 0.008 * sps).toLong()
            route.timestamp(t, 1).copy(heardStamp = route.timestamp(t, 1).heardStamp + jitterFrames)
        }) { _, s ->
            if (!s.isNaN()) {
                assertTrue("stepped back: $prev -> $s", s >= prev)
                prev = s; steps++
            }
        }
        assertTrue(steps > 500)
    }

    /**
     * TA1 (what tested): after 2 s of agreement the route's estimate jumps 100 ms AHEAD of the clock (a latency correction).
     *   Asserts that on the first read after the jump the clock has advanced by no more than 1.5x real time (it did not snap
     *   to the new estimate), that it never moves backwards, and that within 3 s it has converged to within 5 ms of the new
     *   estimate.
     * TA2 (user-observable): a correction in the route's reported position glides the waveform into place instead of jerking it.
     * TA3 (semantics): section 5.1 Placement "slewed toward the route's heard estimate". The 1.5x and 3 s/5 ms bounds are
     *   behavioural allowances, not the implementation's constants.
     */
    @Test
    fun an_estimate_ahead_of_the_clock_is_slewed_toward_not_snapped_to() {
        val clock = LuminousContentClock()
        val route = Route(latencyMs = 0)
        val jumpAt = t0 + 2_000_000_000L
        val aheadFrames = (0.100 * sps).toLong()
        fun pub(t: Long): LuminousContentClock.Presentation {
            val p = route.timestamp(t, 1)
            return if (t >= jumpAt) p.copy(heardStamp = p.heardStamp + aheadFrames) else p
        }
        var prevStamp = Double.NaN
        var prevNow = 0L
        var firstAfterJumpChecked = false
        var last = Double.NaN
        run(clock, t0, t0 + 6_000_000_000L, pub = ::pub) { now, s ->
            if (!prevStamp.isNaN()) {
                assertTrue("stepped back", s >= prevStamp)
                if (now > jumpAt + pubNs && !firstAfterJumpChecked) {
                    val dt = (now - prevNow) * sps / 1e9
                    assertTrue("snapped: advanced ${s - prevStamp} frames in a $dt-frame step", s - prevStamp <= 1.5 * dt + 1)
                    firstAfterJumpChecked = true
                }
            }
            prevStamp = s; prevNow = now; last = s
        }
        assertTrue(firstAfterJumpChecked)
        val target = route.heard(t0 + 6_000_000_000L) + aheadFrames
        // the last step may sit one frame period before the run end; compare against that step's own target
        val lastNow = prevNow
        val want = route.heard(lastNow) + aheadFrames
        assertTrue("not converged: off by ${(last - want) / sps * 1000} ms (target at end $target)", abs(last - want) <= 0.005 * sps)
    }

    /**
     * TA1 (what tested): after 2 s of agreement the route's estimate jumps 100 ms BEHIND the clock. Asserts the clock never
     *   decreases at any step, and that within 4 s it has converged to within 5 ms of the (earlier) estimate.
     * TA2 (user-observable): when the route reports a position earlier than what was drawn, the waveform pauses or slows until
     *   the sound catches up; it never rewinds.
     * TA3 (semantics): section 5.1 "never stepping back except at an epoch" and L10 (content that was heard stays heard).
     */
    @Test
    fun an_estimate_behind_the_clock_holds_the_clock_and_never_rewinds() {
        val clock = LuminousContentClock()
        val route = Route(latencyMs = 0)
        val jumpAt = t0 + 2_000_000_000L
        val behind = (0.100 * sps).toLong()
        var prev = Double.NaN
        var last = Double.NaN
        var lastNow = 0L
        run(clock, t0, t0 + 7_000_000_000L, pub = { t ->
            val p = route.timestamp(t, 1)
            if (t >= jumpAt) p.copy(heardStamp = p.heardStamp - behind) else p
        }) { now, s ->
            if (!prev.isNaN()) assertTrue("rewound: $prev -> $s", s >= prev)
            prev = s; last = s; lastNow = now
        }
        val want = route.heard(lastNow) - behind
        assertTrue("not converged: off by ${(last - want) / sps * 1000} ms", abs(last - want) <= 0.005 * sps)
    }

    /**
     * TA1 (what tested): the head fallback gives way to the true timestamp. For 2 s only HEAD publications arrive (route
     *   output latency 40 ms, so the head runs 40 ms ahead of what is heard), then TIMESTAMP publications. Asserts the clock
     *   never decreases across the switch, and that within 4 s of the switch it sits within 3 ms of the TRUE heard position
     *   `heard(now)` (about 40 ms behind where the head had put it): the latency is accounted for.
     * TA2 (user-observable): on a Bluetooth or high-latency route the waveform ends up in time with the SOUND (not with the
     *   frames handed to the device), without ever visibly jumping backwards on the way.
     * TA3 (semantics): campaign R7 "the placement clock is the true presentation timestamp ... which accounts for the
     *   device's output latency, Bluetooth included"; section 5.1 monotonic.
     */
    @Test
    fun the_true_timestamp_supersedes_the_head_and_accounts_for_output_latency() {
        val clock = LuminousContentClock()
        val route = Route(latencyMs = 40)
        val switchAt = t0 + 2_000_000_000L
        var prev = Double.NaN
        var last = Double.NaN
        var lastNow = 0L
        run(clock, t0, t0 + 7_000_000_000L, pub = { t ->
            if (t < switchAt) route.head(t, 1) else route.timestamp(t, 1)
        }) { now, s ->
            if (!prev.isNaN()) assertTrue("stepped back at the switch: $prev -> $s", s >= prev)
            prev = s; last = s; lastNow = now
        }
        assertTrue("not on the true position: off by ${(last - route.heard(lastNow)) / sps * 1000} ms", abs(last - route.heard(lastNow)) <= 0.003 * sps)
    }

    /**
     * TA1 (what tested): after 5 s of running in epoch 1 the ring's epoch moves to 2 (a seek, a track change, a recreate). A
     *   stale epoch-1 publication then arrives and is ignored (the clock reads NaN); the first epoch-2 publication, whose
     *   position is EARLIER (the new track starts at 0), places the clock exactly there (within 2 frames) even though that is a
     *   step back; thereafter the clock is monotonic again.
     * TA2 (user-observable): on a seek or a skip the trace restarts at the new position and nothing of the old position is
     *   drawn; the only legitimate backwards move on the stage is a seek.
     * TA3 (semantics): section 5.1 "never stepping back except at an epoch"; Epoch ("a reader never draws across an epoch").
     */
    @Test
    fun the_clock_steps_back_only_at_an_epoch_and_ignores_the_old_epochs_reports() {
        val clock = LuminousContentClock()
        val route = Route(latencyMs = 0, h0 = 500_000L)
        run(clock, t0, t0 + 5_000_000_000L, epoch = 1, pub = { route.timestamp(it, 1) })
        val before = clock.contentStamp
        assertTrue(before > 600_000.0)

        val tSeek = t0 + 5_100_000_000L
        val stale = route.timestamp(tSeek, epoch = 1)
        assertTrue("a stale-epoch report must not place the new epoch", clock.advance(tSeek, 2, stale).isNaN())

        val fresh = LuminousContentClock.Presentation(
            epoch = 2, kind = LuminousRingFormat.PRESENTATION_TIMESTAMP, playing = true, stampsPerSecond = sps,
            heardStamp = 0L, atNs = tSeek + pubNs,
        )
        val placed = clock.advance(tSeek + pubNs, 2, fresh)
        assertEquals("placed at the new epoch's own position", 0.0, placed, 2.0)
        assertTrue("the step back is the epoch's", placed < before)

        var prev = placed
        var now = tSeek + pubNs + frameNs
        repeat(120) {
            val p = fresh.copy(heardStamp = ((now - fresh.atNs) * sps / 1e9).toLong() , atNs = now)
            val s = clock.advance(now, 2, p)
            assertTrue("monotonic again after the epoch", s >= prev)
            prev = s; now += frameNs
        }
    }

    /**
     * TA1 (what tested): the route reports `playing = false` at heard position P (a pause) and keeps reporting it for 3 s.
     *   Asserts the clock settles within 2 frames of P and does not advance beyond P + 2 frames over those 3 s.
     * TA2 (user-observable): when the music is paused the waveform stops scrolling at the paused moment.
     * TA3 (semantics): section 5.1 (the route's heard estimate drives content placement; a paused route hears nothing new) and
     *   L7 Turning/Pause (the stage's motion is playback only).
     */
    @Test
    fun a_paused_route_holds_the_clock_at_the_paused_position() {
        val clock = LuminousContentClock()
        val route = Route(latencyMs = 0)
        run(clock, t0, t0 + 2_000_000_000L, pub = { route.timestamp(it, 1) })
        val pausedAt = t0 + 2_000_000_000L
        val pausedHeard = route.heard(pausedAt).toLong()
        var maxStamp = Double.NEGATIVE_INFINITY
        var last = Double.NaN
        run(clock, pausedAt + frameNs, pausedAt + 3_000_000_000L, pub = {
            LuminousContentClock.Presentation(1, LuminousRingFormat.PRESENTATION_TIMESTAMP, false, sps, pausedHeard, it)
        }) { _, s -> maxStamp = maxOf(maxStamp, s); last = s }
        assertEquals(pausedHeard.toDouble(), last, 2.0)
        assertTrue("ran past the paused position: max $maxStamp vs $pausedHeard", maxStamp <= pausedHeard + 2.0)
    }

    /**
     * TA1 (what tested): the route pauses and publishes a position BEHIND where the clock already is (the producer clamps a paused
     *   position to the frames written, so it can sit behind the extrapolated clock). Asserts the clock never decreases and ends
     *   exactly where it stood at the pause (it holds).
     * TA2 (user-observable): pausing never makes the waveform jump backwards.
     * TA3 (semantics): section 5.1 "never stepping back except at an epoch"; the pause record (kind TIMESTAMP, playing = false).
     */
    @Test
    fun a_pause_position_behind_the_clock_holds_it_without_rewinding() {
        val clock = LuminousContentClock()
        val route = Route(latencyMs = 0)
        run(clock, t0, t0 + 2_000_000_000L, pub = { route.timestamp(it, 1) })
        val pausedAt = t0 + 2_000_000_000L + frameNs
        val atPause = clock.contentStamp
        val behind = (atPause - 6_000).toLong()
        var prev = atPause
        var last = atPause
        run(clock, pausedAt, pausedAt + 2_000_000_000L, pub = {
            LuminousContentClock.Presentation(1, LuminousRingFormat.PRESENTATION_TIMESTAMP, false, sps, behind, it)
        }) { _, s ->
            assertTrue("rewound at the pause: $prev -> $s", s >= prev)
            prev = s; last = s
        }
        assertEquals("the clock holds where it stood", atPause, last, 1.0 + 0.0167 * sps)
        assertTrue("and does not run past the pause", last <= atPause + 0.0167 * sps + 1)
    }

    /**
     * TA1 (what tested): the route pauses and publishes a position 0.5 s AHEAD of the clock. Asserts that at every step the clock
     *   advances by no more than real time (one frame period of stamps, plus one) and, within 2 s, reaches the paused position
     *   within 2 frames.
     * TA2 (user-observable): after a pause the waveform finishes the audio that was already heard at normal speed and stops.
     * TA3 (semantics): section 5.1 (the clock follows the heard position, never faster than the sound plays).
     */
    @Test
    fun a_pause_position_ahead_of_the_clock_is_reached_at_no_more_than_real_time() {
        val clock = LuminousContentClock()
        val route = Route(latencyMs = 0)
        var prevNow = t0
        run(clock, t0, t0 + 2_000_000_000L, pub = { route.timestamp(it, 1) }) { now, _ -> prevNow = now }
        val atPause = clock.contentStamp
        val ahead = (atPause + 0.5 * sps).toLong()
        val pausedAt = t0 + 2_000_000_000L + frameNs
        var prev = atPause
        var last = atPause
        run(clock, pausedAt, pausedAt + 2_000_000_000L, pub = {
            LuminousContentClock.Presentation(1, LuminousRingFormat.PRESENTATION_TIMESTAMP, false, sps, ahead, it)
        }) { now, s ->
            val allowed = (now - prevNow) * sps / 1e9
            assertTrue("ran faster than real time: ${s - prev} stamps in $allowed", s - prev <= allowed + 1.0)
            prev = s; last = s; prevNow = now
        }
        assertEquals(ahead.toDouble(), last, 2.0)
    }

    /**
     * TA1 (what tested): TIMESTAMP publications for 2 s, then (a stale or foreign path) HEAD publications that run 40 ms ahead.
     *   The native producer's latch makes this sequence impossible from a real route, but the reader still sees whatever is
     *   published. Asserts the clock never decreases across the switch and never exceeds the newest report's own extrapolation
     *   (heard + 40 ms) by more than 2 frames: the reader neither rewinds nor runs ahead of what it was told.
     * TA2 (user-observable): even a misbehaving report cannot make the waveform stutter backwards or race ahead.
     * TA3 (semantics): section 5.1 Placement (monotonic; slewed toward the route's estimate, never beyond it).
     */
    @Test
    fun a_head_report_after_timestamps_neither_rewinds_nor_runs_ahead_of_its_own_estimate() {
        val clock = LuminousContentClock()
        val route = Route(latencyMs = 40)
        val switchAt = t0 + 2_000_000_000L
        var prev = Double.NaN
        run(clock, t0, t0 + 5_000_000_000L, pub = { t ->
            if (t < switchAt) route.timestamp(t, 1) else route.head(t, 1)
        }) { now, s ->
            if (!prev.isNaN()) assertTrue("rewound: $prev -> $s", s >= prev)
            if (now >= switchAt) {
                val ceiling = route.heard(now) + 40 * sps / 1000.0
                assertTrue("ran ahead of the newest estimate by ${s - ceiling} stamps", s <= ceiling + 2.0)
            }
            prev = s
        }
    }

    /**
     * TA1 (what tested): the route stops publishing (a stalled output thread) at t = 3 s while the stage keeps reading. Asserts
     *   the clock at t = 8 s is no further than 1.1 s of audio past the last published position.
     * TA2 (user-observable): if the audio route stalls, the waveform does not keep scrolling for ever on an old report.
     * TA3 (semantics): section 5.1 Placement (the clock is slewed toward the route's estimate; with no new estimate it cannot
     *   invent content far beyond the last one). The 1.1 s allowance is a behavioural bound.
     */
    @Test
    fun a_silent_route_does_not_let_the_clock_run_away() {
        val clock = LuminousContentClock()
        val route = Route(latencyMs = 0)
        val stallAt = t0 + 3_000_000_000L
        var latestPub: LuminousContentClock.Presentation? = null
        var lastStamp = Double.NaN
        run(clock, t0, t0 + 8_000_000_000L, pub = { t ->
            if (t < stallAt) route.timestamp(t, 1).also { latestPub = it } else null
        }) { _, s -> lastStamp = s }
        val lastReported = latestPub!!.heardStamp.toDouble()
        assertTrue("clock ran ${(lastStamp - lastReported) / sps} s past the last report", lastStamp <= lastReported + 1.1 * sps)
    }
}
