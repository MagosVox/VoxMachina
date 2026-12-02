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

package com.voxmachinaaudio.player.ui.components

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

/**
 * Rite of the Luminous Immersion, G4a CURE PASS (R10, K2) -- the Emblem's seek gestures (`LuminousGestures`) on the
 * stage's own frame clock, virtual time, no Compose: the tap-seek whip, the restart whip, the scrub.
 *
 * TA2: a tap-seek flicks each ring half a turn in its own sense with an ease-out; a drag jerks the rings and throws
 * sparks at the cog's cadence; direction 0 does nothing. TA3: R10 ("a seek moves the Emblem's rings with the player cog's
 * own gestures"), K2. NOT covered: the screen's event wiring (device leg).
 */
class LuminousGesturesTest {

    private val dtWhip = 0.016f

    private class Bench(seed: Int = 9) {
        val kin = LuminousLight().kin
        val thrower = EmblemSparkThrower(Random(seed))
        val g = EmblemGeometry().also { it.layout(1000f, 1600f, 3f, 30f) }
        val gestures = LuminousGestures(Random(seed))
        var tapCount = 0
        var tapDir = 0f

        fun step(dt: Float, restart: Boolean = false, scrubbing: Boolean = false, scrubDir: Float = 0f) =
            gestures.step(dt, tapCount, tapDir, restart, scrubbing, scrubDir, kin, thrower, g)

        fun tap(dir: Float) { tapCount++; tapDir = dir }
    }

    /**
     * TA1: a tap-seek turns EACH ring 180 degrees in ITS OWN sense over 192 ms (12 steps of 16 ms): forward, ring 0 and
     *   the full-scale ring +180, the counter-turning band -180; backward the mirror. The turn is a quadratic ease-out:
     *   after the first 16 ms it has covered 1 - (1 - 1/12)^2 = 16% (28.75 degrees), after 96 ms 75% (135 degrees).
     *   After it settles nothing more is added.
     */
    @Test
    fun aTapSeekTurnsEachRingHalfARevolutionInItsOwnSense() {
        assertEquals(0.192f, LuminousGestures.WHIP_S, 0f)
        for (dir in floatArrayOf(1f, -1f)) {
            val b = Bench()
            b.step(dtWhip)               // first tick only records the counter
            b.tap(dir)
            b.step(dtWhip)
            assertEquals("16 ms ease-out", dir * 28.75f, b.kin.angle, 0.05f)
            repeat(5) { b.step(dtWhip) }
            assertEquals("96 ms", dir * 135f, b.kin.angle, 0.1f)
            repeat(10) { b.step(dtWhip) }
            assertEquals(dir * 180f, b.kin.angle, 0.05f)
            assertEquals("the band turns against it", -dir * 180f, b.kin.extraAngles[0], 0.05f)
            assertEquals(dir * 180f, b.kin.extraAngles[1], 0.05f)
            val settled = b.kin.angle
            repeat(20) { b.step(dtWhip) }
            assertEquals(settled, b.kin.angle, 0f)
        }
    }

    /** TA1: the whip throws 3 to 5 sparks at its start (not more later), reproducible under a seed; direction 0 and a tick with the same counter throw nothing. */
    @Test
    fun theWhipThrowsThreeToFiveSparks() {
        val b = Bench()
        b.step(dtWhip)
        assertEquals(0, b.kin.sparks.size)
        b.tap(1f)
        b.step(dtWhip)
        val n = b.kin.sparks.size
        assertTrue("3..5 sparks: $n", n in 3..5)
        repeat(20) { b.step(dtWhip) }
        assertEquals(n, b.kin.sparks.size)
        val again = Bench()
        again.step(dtWhip); again.tap(1f); again.step(dtWhip)
        assertEquals(n, again.kin.sparks.size)
        for (i in 0 until n) assertEquals(b.kin.sparks[i].x, again.kin.sparks[i].x, 0f)

        val zero = Bench()
        zero.step(dtWhip); zero.tap(0f); zero.step(dtWhip)
        assertEquals(0, zero.kin.sparks.size)
        assertEquals(0f, zero.kin.angle, 0f)
    }

    /** TA1: a re-trigger mid-whip ABANDONS the remainder of the first: 4 steps forward (a third of the 192 ms: 100 degrees) then a backward whip: the ring ends at (first's covered part) - 180. */
    @Test
    fun aRetriggerAbandonsTheRemainder() {
        val b = Bench()
        b.step(dtWhip)
        b.tap(1f)
        repeat(4) { b.step(dtWhip) }
        val t = 4f * dtWhip / LuminousGestures.WHIP_S
        val covered = 180f * (1f - (1f - t) * (1f - t))
        assertEquals(covered, b.kin.angle, 0.1f)
        b.tap(-1f)
        repeat(20) { b.step(dtWhip) }
        assertEquals(covered - 180f, b.kin.angle, 0.15f)
    }

    /** TA1: a RESTART (a skip back that restarted the track) whips backward: ring 0 -180, the band +180, 3..5 sparks; and it moves no surge (nothing here touches one). */
    @Test
    fun aRestartWhipsBackward() {
        val b = Bench()
        b.step(dtWhip)
        b.step(dtWhip, restart = true)
        repeat(15) { b.step(dtWhip) }
        assertEquals(-180f, b.kin.angle, 0.05f)
        assertEquals(180f, b.kin.extraAngles[0], 0.05f)
        assertTrue(b.kin.sparks.size in 3..5)
    }

    /**
     * TA1: the scrub turns `dir * (4 +/- 1.5)` degrees per 32 ms of drag (ring 0; the band against it), one jerk per 32 ms
     *   tick, in the drag's direction; bursts of 2 to 4 sparks come at the first jerk and then about every 200 ms (at
     *   ticks 1, 8 and 15 of 20, 32 ms apart: 6 to 12 sparks, constant between).
     */
    @Test
    fun theScrubJerksAndBurstsAtTheCogsCadence() {
        assertEquals(0.032f, LuminousGestures.JERK_PERIOD_S, 0f)
        assertEquals(0.2f, LuminousGestures.SPARK_PERIOD_S, 0f)
        for (dir in floatArrayOf(1f, -1f)) {
            val b = Bench()
            var last = 0f
            var at1 = 0
            var at7 = 0
            for (i in 1..20) {
                b.step(0.032f, scrubbing = true, scrubDir = dir)
                val d = (b.kin.angle - last) * dir
                assertTrue("tick $i jerk $d", d in 2.5f..5.5f)
                last = b.kin.angle
                if (i == 1) at1 = b.kin.sparks.size
                if (i == 7) at7 = b.kin.sparks.size
            }
            assertTrue("first burst 2..4: $at1", at1 in 2..4)
            assertEquals("none between the bursts", at1, at7)
            assertTrue("three bursts: ${b.kin.sparks.size}", b.kin.sparks.size in 6..12)
            assertTrue("the band turns against the drag", b.kin.extraAngles[0] * dir < 0f)
        }
    }

    /** TA1: scrub direction 0 turns and sparks nothing (a drag with no movement); not scrubbing leaves the rings alone; a new scrub bursts at once again. */
    @Test
    fun directionZeroTurnsNothing() {
        val b = Bench()
        repeat(30) { b.step(0.032f, scrubbing = true, scrubDir = 0f) }
        assertEquals(0f, b.kin.angle, 0f)
        assertEquals(0f, b.kin.extraAngles[0], 0f)
        assertEquals(0, b.kin.sparks.size)
        repeat(30) { b.step(0.032f, scrubbing = false, scrubDir = 1f) }
        assertEquals(0f, b.kin.angle, 0f)

        b.step(0.032f, scrubbing = true, scrubDir = 1f)
        assertTrue("the next scrub bursts at its first jerk", b.kin.sparks.size in 2..4)
    }
}
