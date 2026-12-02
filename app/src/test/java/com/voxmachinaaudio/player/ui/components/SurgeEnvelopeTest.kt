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
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp

/**
 * Rite of the Luminous Immersion, G4a (K3) -- the surge envelope under VIRTUAL time: every step is handed a dt, no
 * clock is read, so the whole 0.3 s attack, the 5.6x redline and the 4 s release run in microseconds.
 *
 * Hand figures (the Regent's "bump it up 40%", "revving up to 5k or 6k", "space it out to 3 to 5 s"):
 *  - one kick from rest aims at +3.2 above cruise with tau 0.09 s; after the 0.3 s attack the value is
 *    3.2 * (1 - e^(-0.3/0.09)) = 3.2 * 0.96433 = 3.086, so the rings run at 1 + 3.086 = 4.09x cruise ("about 4.2x");
 *  - the redline is +4.6, i.e. 5.6x; the release is `from * 0.5 * (1 + cos(pi * t / 4))`, so half way (2 s) it is half;
 *  - the brake is `e^(-dt/0.22)`: 0.22 s after the pause it has shed 63%.
 *
 * Attestations (`Doctrine/test_attestation_charter.md`): TA1 per test below; TA2 the listener's: a track change winds the
 * picture up fast, a long-held run reaches a redline and no further, a skip back spins the rings backward, the pause
 * brakes at once; TA3 K3 and L7. NOT covered: the wiring of the markers to the stage (`LuminousStageLookTest`).
 */
class SurgeEnvelopeTest {

    private val dt = 1f / 60f

    private fun SurgeEnvelope.run(seconds: Float, live: Boolean = true, held: Boolean = false, each: (Float) -> Unit = {}): Float {
        repeat(Math.round(seconds / dt)) {
            step(dt, live, held)
            each(value)
        }
        return value
    }

    /**
     * TA1: from rest one forward kick rises monotonically and, after the 0.3 s attack, stands at 3.086 (hand figure,
     *   +/-0.03), i.e. 1 + value = 4.09x cruise (inside 4.0..4.2); it never overshoots the single-kick peak 3.2.
     */
    @Test
    fun theAttackRisesToAboutFourPointTwoTimesCruiseInThreeTenthsOfASecond() {
        val e = SurgeEnvelope()
        assertEquals(0f, e.value, 0f)
        e.kick(1, true)
        var prev = 0f
        var max = 0f
        e.run(0.3f) { v ->
            assertTrue("monotone rise", v >= prev)
            prev = v
            max = maxOf(max, v)
        }
        val expected = SurgeEnvelope.PEAK * (1f - exp(-0.3f / 0.09f))
        assertEquals(3.086f, expected, 0.001f)
        assertEquals(expected, e.value, 0.03f)
        assertTrue("about 4.2x cruise: ${1f + e.value}", 1f + e.value in 4.0f..4.2f)
        e.run(0.5f) { v -> max = maxOf(max, v) }
        assertTrue("a single kick never exceeds its peak", max <= SurgeEnvelope.PEAK + 1e-4f)
    }

    /**
     * TA1: kicks in quick succession (one every 0.1 s, a hundred of them) stack above one kick's peak but never past the
     *   redline +4.6 (5.6x): the maximum is within 4.5..4.6 and 1 + max within 5.5..5.6; backward the same, mirrored.
     */
    @Test
    fun repeatedKicksStackToTheRedlineAndNoFurther() {
        for (dir in intArrayOf(1, -1)) {
            val e = SurgeEnvelope()
            var peak = 0f
            repeat(100) {
                e.kick(dir, true)
                e.run(0.1f) { v -> peak = maxOf(peak, abs(v)) }
            }
            assertTrue("stacked past one kick's peak: $peak", peak > SurgeEnvelope.PEAK + 1f)
            assertTrue("redline: $peak", peak in 4.5f..SurgeEnvelope.CAP + 1e-4f)
            assertTrue("5.6x: ${1f + peak}", 1f + peak in 5.5f..5.6001f)
            assertEquals(4.6f, SurgeEnvelope.CAP, 0f)
            assertEquals(3.2f, SurgeEnvelope.PEAK, 0f)
        }
    }

    /**
     * TA1: after the attack, the value follows a 4 s COSINE release (not an exponential): at +1 s it is 85.4%, at +2 s
     *   50%, at +3 s 14.6% of where it stood (+/-0.08 for the one-step phase), it falls monotonically, and at +4.2 s it
     *   is 0 (the dead band snaps it).
     */
    @Test
    fun theReleaseIsAFourSecondCosineFromWhereItStood() {
        val e = SurgeEnvelope()
        e.kick(1, true)
        val from = e.run(0.3f)
        var prev = from
        val at = FloatArray(5)
        for (s in 1..4) {
            e.run(1f) { v ->
                assertTrue("monotone release", v <= prev + 1e-4f)
                prev = v
            }
            at[s] = e.value
        }
        for (s in 1..3) {
            val want = from * 0.5f * (1f + cos(PI.toFloat() * s / 4f))
            assertEquals("release at +$s s", want, at[s], 0.08f)
        }
        assertTrue("a cosine, not an exponential: +1 s still holds ${at[1] / from}", at[1] / from > 0.8f)
        e.run(0.2f)
        assertEquals(0f, e.value, 0f)
    }

    /**
     * TA1: a backward kick (a skip back) drives the value negative, so `1 + value` (the rings' multiplier) is negative
     *   and the rings spin BACKWARD; after the attack it stands at -3.086 and the release comes back to exactly 0.
     */
    @Test
    fun aBackwardKickGoesNegativeAndTheRingsSpinBackward() {
        val e = SurgeEnvelope()
        e.kick(-1, true)
        e.run(0.3f)
        assertEquals(-3.086f, e.value, 0.03f)
        assertTrue("the multiplier is negative: ${1f + e.value}", 1f + e.value < 0f)
        e.run(4.3f)
        assertEquals(0f, e.value, 0f)
    }

    /**
     * TA1: the pause brake: the value sheds as `e^(-t/0.22)` (13 steps of 1/60 s = 0.2167 s: 37.4% left, +/-1%) and
     *   reaches exactly 0 within two seconds.
     */
    @Test
    fun thePauseBrakes() {
        val e = SurgeEnvelope()
        e.kick(1, true)
        val v0 = e.run(0.3f)
        e.run(13 * dt, live = false)
        assertEquals(v0 * exp(-13 * dt / 0.22f), e.value, v0 * 0.01f)
        e.run(2f, live = false)
        assertEquals(0f, e.value, 0f)
    }

    /**
     * TA1 (cure D1): a kick made while the engine is NOT live is HELD, not erased by the brakes: it lands on the first
     *   live tick within PENDING_SECONDS (1 s): after 0.9 s of gap and 0.3 s of play the value is the 3.09 attack; the
     *   brakes meanwhile leave the value at 0. After 1.2 s of gap the kick DIES (a paused skip that stays paused never
     *   surges on a later resume: a second of play afterwards leaves 0). A held (session-start) step does not age it.
     */
    @Test
    fun aKickOnANotLiveTickIsHeldForASecondAndThenDies() {
        assertEquals(1f, SurgeEnvelope.PENDING_SECONDS, 0f)
        val lands = SurgeEnvelope()
        lands.kick(1, false)
        lands.run(0.9f, live = false)
        assertEquals(0f, lands.value, 0f)
        lands.run(0.3f, live = true)
        assertEquals(3.086f, lands.value, 0.15f)
        assertTrue("it landed: ${lands.value}", lands.value > 2.5f)

        val back = SurgeEnvelope()
        back.kick(-1, false)
        back.run(0.5f, live = false)
        back.run(0.4f, live = true)
        assertTrue("a held backward kick lands backward: ${back.value}", back.value < -2.5f)

        val dies = SurgeEnvelope()
        dies.kick(1, false)
        dies.run(1.2f, live = false)
        dies.run(1f, live = true)
        assertEquals("a paused skip that stays paused never surges on resume", 0f, dies.value, 0f)

        val held = SurgeEnvelope()
        held.kick(1, false)
        held.run(5f, live = false, held = true)
        held.run(0.5f, live = false)
        held.run(0.4f, live = true)
        assertTrue("a held step does not age the pending kick: ${held.value}", held.value > 2.5f)
    }

    /**
     * TA1: `held` (a session start in flight) makes the envelope WAIT: a cold-start kick made while held leaves the
     *   value at 0 however long the hold, and survives it (after the hold, 0.3 s of play reaches the 3.086 attack);
     *   a held step never moves a running surge either (value and release position unchanged over 5 s of hold).
     */
    @Test
    fun heldWaitsAndTheColdStartKickSurvivesIt() {
        val e = SurgeEnvelope()
        e.kick(1, true)
        e.run(2f, live = true, held = true)
        assertEquals(0f, e.value, 0f)
        e.run(0.3f)
        assertEquals(3.086f, e.value, 0.03f)

        val running = SurgeEnvelope()
        running.kick(1, true)
        running.run(0.8f)
        val before = running.value
        running.run(5f, live = true, held = true)
        assertEquals("a held step changes nothing", before, running.value, 0f)
        running.run(0.5f)
        assertTrue("the release resumes from where it was", running.value < before)
    }

    /** TA1: `reset()` returns the envelope to rest (the stage was torn down and rebuilt); a kick after it behaves as new. */
    @Test
    fun resetReturnsToRest() {
        val e = SurgeEnvelope()
        e.kick(1, true)
        e.run(0.5f)
        assertTrue(e.value > 1f)
        e.reset()
        assertEquals(0f, e.value, 0f)
        e.run(1f)
        assertEquals(0f, e.value, 0f)
    }
}
