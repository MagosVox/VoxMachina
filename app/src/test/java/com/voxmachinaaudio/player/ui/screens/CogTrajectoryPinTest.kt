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

package com.voxmachinaaudio.player.ui.screens

import com.voxmachinaaudio.player.audio.diagnostics.TransitionActivityState
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/**
 * Rite of the Luminous Immersion, G4a -- the characterization pin of the Now Playing player cog, written against HEAD
 * `af9ca3fd4` BEFORE the kinematics hoist. The Regent: "Player cog needs to remain the same."
 *
 * What it pins. The cog's turning loop in `TransportControls` (NowPlayingScreen.kt) run for real under virtual time (see
 * [CogRig]): every scenario feeds the loop's inputs (playing, transition state, scrub, tap-seek, collapsed) and records
 * (angle, velocity, heat) once per 16 ms virtual frame. The goldens in [CogTrajectoryGolden] were RECORDED FROM HEAD's
 * code (record mode: environment variable COG_RECORD_FILE names the file the golden source is written to), never derived
 * by hand.
 *
 * Tolerance. The angle and velocity arithmetic is plain Float add / multiply / remainder with no transcendental function,
 * so it is deterministic on the JVM; the goldens are compared at 1e-4 absolute (degrees; velocity is 0..1), which only
 * absorbs the decimal round trip, never a changed constant (the smallest constant change that matters, one tick's
 * 0.016 s step, moves the angle by 1e-2 or more).
 *
 * Randomness. The cog's SPARKS draw on `Math.random()` and `kotlin.random.Random.Default` (unseeded, no injection
 * point), and the scrub's jerk too. So: sparks are pinned by deterministic structure (count range at the emit tick, none
 * when collapsed or at rest, all gone by the longest life, the 16 ms physics clock) and the scrub's angle by its bounds
 * (per-tick step within [-dir*2.5, -dir*5.5] magnitude, one step every 32 ms); everything else (play, brake, resume,
 * surge, whip, heat) is exact. If the hoist threads a seeded Random through, the sparks can then be pinned exactly; until
 * then the call order is not observable and is not pinned.
 *
 * Event latency (part of the pin). An input written between frames reaches the loop at the next frame (recomposition),
 * its effect starts there, and the play branch integrates from the frame AFTER that (the first frame only stamps the
 * clock), so a rest-to-play takes three ticks to move. The goldens carry that.
 *
 * NOT pinned (outside the loop): the wind-back ring, the glow canvases, the icons, the real-time spark rate limit of the
 * scrub (`System.currentTimeMillis`, wall clock, so only the first burst is pinned).
 *
 * Attestations (`Doctrine/test_attestation_charter.md`): TA1 per test below; TA2 the cog turns, brakes and flicks as it
 * does today; TA3 L12 / F3.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class CogTrajectoryPinTest {

    private val recordFile: String? = System.getenv("COG_RECORD_FILE")

    private fun <T> withRig(initial: CogInputs, body: CogRig.() -> T): T {
        var out: T? = null
        runTest {
            val rig = CogRig(this, initial)
            try {
                rig.start()
                out = rig.body()
            } finally {
                rig.stop()
            }
        }
        @Suppress("UNCHECKED_CAST")
        return out as T
    }

    /** Compare (tMs, angle, velocity, heat) with the golden, or record it. */
    private fun pin(name: String, samples: List<CogSample>, every: Int = 1, angle: Boolean = true) {
        val got = samples.filterIndexed { i, _ -> i % every == 0 }
        val encoded = got.joinToString(";") { "${it.tMs},${it.angle},${it.velocity},${it.heat}" }
        if (recordFile != null) {
            File(recordFile).appendText("    \"$name\" to \"$encoded\",\n")
            File(recordFile).appendText("// SPARKS $name = ${samples.map { it.sparks }}\n")
            return
        }
        val want = CogTrajectoryGolden.traces[name] ?: error("no golden for $name")
        val rows = want.split(";").map { r -> r.split(",") }
        assertEquals("$name: sample count", rows.size, got.size)
        rows.forEachIndexed { i, r ->
            val g = got[i]
            assertEquals("$name[$i] tMs", r[0].toLong(), g.tMs)
            if (angle) assertEquals("$name[$i] t=${g.tMs} angle", r[1].toFloat(), g.angle, TOL)
            assertEquals("$name[$i] t=${g.tMs} velocity", r[2].toFloat(), g.velocity, TOL)
            assertEquals("$name[$i] t=${g.tMs} heat", r[3].toFloat(), g.heat, TOL)
        }
    }

    private fun playing(p: Boolean, transition: TransitionActivityState = TransitionActivityState.INACTIVE) =
        CogInputs(playing = p, transition = transition)

    /**
     * TA1: from rest (velocity 0), playing starts: nothing moves for two ticks (event latency), then velocity ramps by
     *   rate 1/0.3 per second per 16 ms frame and the angle follows the squared (eased) velocity.
     * TA2: the cog winds up over 300 ms rather than jumping to full speed. TA3: the 300 ms ramp, 15 deg/s, v^2 easing.
     */
    @Test
    fun playFromRest_windsUpOverThreeHundredMs() = withRig(playing(false)) {
        val idle = ticks(4)
        assertTrue("at rest nothing turns", idle.all { it.angle == 0f && it.velocity == 0f && it.sparks == 0 })
        inputs = playing(true)
        val trace = idle + ticks(40)
        pin("playFromRest", trace)
        assertEquals("a wind-up emits no sparks", 0, trace.maxOf { it.sparks })
        assertEquals("full speed reached within the ramp", 1f, trace.last().velocity, TOL)
    }

    /**
     * TA1: a cog that starts playing (initial velocity 1, no ramp) turns at 15 deg/s: 1008 ms of steady play.
     * TA2: steady turning, one revolution per 24 s. TA3: the base 24 s/rotation.
     */
    @Test
    fun steadyPlay_turnsFifteenDegreesPerSecond() = withRig(playing(true)) {
        val trace = ticks(63)
        pin("steadyPlay", trace)
        assertTrue(trace.all { it.velocity == 1f && it.sparks == 0 })
    }

    /**
     * TA1: 25 s of steady play, sampled every 6th frame: the angle wraps at 360 (stays in [0, 360)) -- the wrap pin.
     * TA2: no jump at the wrap. TA3: `% 360f`.
     */
    @Test
    fun steadyPlay_wrapsAtThreeSixty() = withRig(playing(true)) {
        val trace = ticks(1563)
        assertTrue(trace.all { it.angle >= 0f && it.angle < 360f })
        assertTrue("it wrapped", trace.zipWithNext().any { (a, b) -> b.angle < a.angle })
        pin("steadyWrap", trace, every = 6)
    }

    /**
     * TA1: pausing a spinning cog (a) bursts 3..7 sparks at the edge, (b) brakes at the same 1/0.3 s rate on a fixed
     *   16 ms clock, the angle advancing with the LINEAR velocity (not squared) while braking, (c) the sparks are all
     *   gone by the longest life (0.8 s) and still there at the shortest (0.4 s).
     * TA2: the friction sparks and the coast to a stop. TA3: the pause branch.
     */
    @Test
    fun pauseBrake_sparksAndCoastToStop() = withRig(playing(true)) {
        val before = ticks(20)
        inputs = playing(false)
        val brake = ticks(80)
        pin("pauseBrake", before + brake)
        assertEquals("no sparks before the edge", 0, before.maxOf { it.sparks })
        val burst = brake.take(2).maxOf { it.sparks }
        assertTrue("burst of 3..7 at the edge, saw $burst", burst in 3..7)
        assertTrue("sparks live through the shortest life", brake.subList(1, 20).all { it.sparks > 0 })
        assertEquals("sparks gone by the longest life", 0, brake.last().sparks)
        assertEquals(0f, brake.last().velocity, 0f)
    }

    /**
     * TA1: with the cog collapsed, the same pause emits NO sparks while the angle and velocity trajectory is identical.
     * TA2: no phantom sparks from a hidden cog. TA3: the `!isCollapsed` gate.
     */
    @Test
    fun pauseBrake_collapsedEmitsNoSparks_sameTrajectory() = withRig(CogInputs(playing = true, collapsed = true)) {
        val before = ticks(20)
        inputs = CogInputs(playing = false, collapsed = true)
        val brake = ticks(80)
        pin("pauseBrake", before + brake)   // the SAME golden as the uncollapsed pause
        assertEquals(0, (before + brake).maxOf { it.sparks })
    }

    /**
     * TA1: pausing a cog that never got moving (velocity not above 0.01) emits no sparks and stays at rest.
     * TA2: no sparks from a cog that is not turning. TA3: the `velocity > 0.01` gate.
     */
    @Test
    fun pauseBeforeItMoved_emitsNoSparks() = withRig(playing(false)) {
        inputs = playing(true); val a = ticks(1)
        inputs = playing(false); val b = ticks(40)
        assertTrue((a + b).all { it.sparks == 0 && it.velocity == 0f && it.angle == 0f })
    }

    /**
     * TA1: pause mid-spin, brake 8 ticks, resume: the new play branch picks up from the CURRENT velocity (no jump), the
     *   ramp back to 1 and the angle continue from where the brake left them.
     * TA2: a quick pause/resume never snaps the cog. TA3: the "rapid toggle" comment in the loop.
     */
    @Test
    fun resumeMidBrake_continuesFromCurrentVelocity() = withRig(playing(true)) {
        val a = ticks(10)
        inputs = playing(false); val b = ticks(8)
        assertTrue("mid-brake", b.last().velocity in 0.1f..0.9f)
        inputs = playing(true); val c = ticks(40)
        pin("resumeMidBrake", a + b + c)
        assertTrue("sparks of the brake edge were emitted", b.take(2).maxOf { it.sparks } in 3..7)
        assertEquals(1f, c.last().velocity, TOL)
    }

    /**
     * TA1: the transition surge: PREWARMING eases the speed multiplier 1.0 to 1.5 over 800 ms (tween, EaseInOut) and
     *   back on INACTIVE; TRANSPORT_CYCLE_PENDING eases to 1.25; SWAP_ARMED holds 1.5.
     * TA2: the cog quickens during a transition and settles after. TA3: The Steady Flame speed table.
     */
    @Test
    fun transitionSurge_easesTheSpeedMultiplier() = withRig(playing(true)) {
        inputs = playing(true, TransitionActivityState.PREWARMING)
        val up = ticks(70)
        inputs = playing(true, TransitionActivityState.SWAP_ARMED)
        val armed = ticks(20)
        inputs = playing(true, TransitionActivityState.INACTIVE)
        val down = ticks(70)
        inputs = playing(true, TransitionActivityState.TRANSPORT_CYCLE_PENDING)
        val cycle = ticks(70)
        pin("transitionSurge", up + armed + down + cycle)
        assertTrue((up + armed + down + cycle).all { it.velocity == 1f })
    }

    /**
     * TA1: pausing DURING a surge: the brake scales with the multiplier in force (1.5) and the multiplier keeps easing.
     * TA2: no discontinuity braking from a surge. TA3: `currentSpeedMultiplier` read by both branches.
     */
    @Test
    fun pauseDuringSurge_brakesAtTheSurgeMultiplier() = withRig(playing(true, TransitionActivityState.PREWARMING)) {
        val up = ticks(60)
        inputs = playing(false, TransitionActivityState.PREWARMING)
        val brake = ticks(40)
        inputs = playing(false, TransitionActivityState.INACTIVE)
        val after = ticks(10)
        pin("pauseDuringSurge", up + brake + after)
    }

    /**
     * TA1: the tap-seek whip from rest: 180 degrees over 12 steps of 16 ms, quadratic ease-out, in the tap's direction
     *   (forward positive, backward negative: the angle is a Kotlin remainder, so it goes negative, not wrapped to +);
     *   3..5 whip sparks (plus the physics effect's own 3..7 on the trigger change), none when collapsed (the whip still
     *   turns); trigger 0 or direction 0 do nothing; a re-trigger mid-whip cancels the rest of the first whip.
     * TA2: a seek tap flicks the cog and sparks. TA3: the whip's ease-out and `isCollapsed` gate.
     */
    @Test
    fun tapSeekWhip_forwardBackwardCollapsedAndRetrigger() {
        val fwd = withRig(playing(false)) {
            ticks(2).also { inputs = CogInputs(playing = false, tapSeekDirection = 1f, tapSeekTrigger = 1) } + ticks(24)
        }
        pin("whipForward", fwd)
        assertEquals(180f, fwd.last().angle, TOL)
        val firstWhip = fwd.first { it.sparks > 0 }
        assertTrue("whip burst of 3..5 first, saw ${firstWhip.sparks}", firstWhip.sparks in 3..5)
        assertTrue(
            "then the physics effect's own 3..7 on the trigger change (total 6..12), saw ${fwd.maxOf { it.sparks }}",
            fwd.maxOf { it.sparks } in 6..12,
        )

        val back = withRig(playing(false)) {
            ticks(2).also { inputs = CogInputs(playing = false, tapSeekDirection = -1f, tapSeekTrigger = 1) } + ticks(24)
        }
        pin("whipBackward", back)
        assertEquals(-180f, back.last().angle, TOL)

        val collapsed = withRig(CogInputs(playing = false, collapsed = true)) {
            ticks(2).also {
                inputs = CogInputs(playing = false, collapsed = true, tapSeekDirection = 1f, tapSeekTrigger = 1)
            } + ticks(24)
        }
        pin("whipCollapsed", collapsed)
        assertEquals("a collapsed whip makes no sparks", 0, collapsed.maxOf { it.sparks })

        val inert = withRig(playing(false)) {
            inputs = CogInputs(playing = false, tapSeekDirection = 1f, tapSeekTrigger = 0); val a = ticks(10)
            inputs = CogInputs(playing = false, tapSeekDirection = 0f, tapSeekTrigger = 1); val b = ticks(10)
            a + b
        }
        assertTrue("trigger 0 and direction 0 do nothing", inert.all { it.angle == 0f && it.sparks == 0 })

        val twice = withRig(playing(false)) {
            ticks(2).also { inputs = CogInputs(playing = false, tapSeekDirection = 1f, tapSeekTrigger = 1) } +
                ticks(6).also { inputs = CogInputs(playing = false, tapSeekDirection = 1f, tapSeekTrigger = 2) } +
                ticks(24)
        }
        pin("whipRetrigger", twice)
    }

    /**
     * TA1: a whip while the cog is spinning ADDS to the turning (both clocks write the one angle).
     * TA2: a seek tap flicks a turning cog without stopping it. TA3: the whip comment "adds rotation on top".
     */
    @Test
    fun tapSeekWhip_whilePlayingAddsToTheTurning() = withRig(playing(true)) {
        val a = ticks(5)
        inputs = CogInputs(playing = true, tapSeekDirection = 1f, tapSeekTrigger = 1)
        val b = ticks(30)
        pin("whipWhilePlaying", a + b)
        val first = b.first { it.sparks > 0 }
        assertTrue("whip burst of 3..5 first, saw ${first.sparks}", first.sparks in 3..5)
        assertTrue("total 6..12 after the physics effect's own burst", b.maxOf { it.sparks } in 6..12)
    }

    /**
     * TA1: a scrub rotates the cog in one 32 ms jerk per two frames, sign by direction, each step of magnitude
     *   within 4 +/- 1.5 degrees (RANDOM noise: bounded, not exact), the first burst of sparks at the first jerk, no
     *   rotation at direction 0, and it stops when the scrub ends.
     * TA2: scrubbing the seekbar judders the cog in the drag's direction. TA3: the scrub loop.
     */
    @Test
    fun scrub_jerksInTheDragDirection() {
        fun steps(trace: List<CogSample>) = trace.zipWithNext().map { (a, b) -> b.angle - a.angle }.filter { it != 0f }

        val fwd = withRig(playing(false)) {
            inputs = CogInputs(playing = false, scrubbing = true, scrubDirection = 1f)
            ticks(41)
        }
        val s = steps(fwd)
        assertEquals("one jerk per 32 ms over the effect's life", 20, s.size)
        assertTrue("forward jerks in [2.5, 5.5], saw $s", s.all { it in 2.5f..5.5f })
        val firstBurst = fwd.first { it.sparks > 0 }
        assertTrue("the first jerk's burst is 2..4, saw ${firstBurst.sparks}", firstBurst.sparks in 2..4)
        assertTrue("the trigger change adds the physics effect's 3..7 (total 5..11)", fwd.maxOf { it.sparks } in 5..11)

        val back = withRig(playing(false)) {
            inputs = CogInputs(playing = false, scrubbing = true, scrubDirection = -1f)
            ticks(41)
        }
        assertTrue("backward jerks in [-5.5, -2.5]", steps(back).all { it in -5.5f..-2.5f })
        assertTrue("the angle goes negative (remainder, not wrapped)", back.last().angle < 0f)

        val still = withRig(playing(false)) {
            inputs = CogInputs(playing = false, scrubbing = true, scrubDirection = 0f)
            ticks(41)
        }
        assertTrue("direction 0 does not turn or spark", still.all { it.angle == 0f && it.sparks == 0 })

        val ended = withRig(playing(false)) {
            inputs = CogInputs(playing = false, scrubbing = true, scrubDirection = 1f)
            ticks(10)
            inputs = CogInputs(playing = false, scrubbing = false, scrubDirection = 1f)
            ticks(2)
            val at = sample().angle
            val rest = ticks(30)
            rest.all { it.angle == at }
        }
        assertTrue("the scrub stops turning the cog when it ends", ended)

        val collapsed = withRig(CogInputs(playing = false, collapsed = true)) {
            inputs = CogInputs(playing = false, collapsed = true, scrubbing = true, scrubDirection = 1f)
            ticks(41)
        }
        assertEquals("a collapsed scrub still turns the cog but makes no sparks", 0, collapsed.maxOf { it.sparks })
        assertTrue(collapsed.last().angle > 40f)
    }

    /**
     * TA1: heat: each scrub direction FLIP adds 0.22 (capped at 1), the heat decays 0.125 per second on the fixed
     *   16 ms clock (full to cold in 8 s); the first direction of a scrub is not a flip.
     * TA2: back-and-forth scrubbing warms the cog's glow (the heat easter egg). TA3: the heat loop.
     */
    @Test
    fun heat_accumulatesOnFlips_andDecays() = withRig(playing(false)) {
        val out = ArrayList<CogSample>()
        var dir = 1f
        inputs = CogInputs(playing = false, scrubbing = true, scrubDirection = dir)
        out += ticks(3)
        repeat(6) {
            dir = -dir
            inputs = CogInputs(playing = false, scrubbing = true, scrubDirection = dir)
            out += ticks(3)
        }
        inputs = CogInputs(playing = false, scrubbing = false, scrubDirection = dir)
        out += ticks(200)
        pin("heat", out, angle = false)   // the scrub jerk is random: heat and time only
        assertEquals("capped at 1 after six flips", 1f, out.maxOf { it.heat }, 0.01f)
    }

    private companion object {
        const val TOL = 1e-4f
    }
}
