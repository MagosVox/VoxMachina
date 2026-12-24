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

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.round

/** How many outgoing frames a beat-matched crossfade holds, and the plan one held tail runs under. */
class PassageStretchPlanTest {

    private val rate = 48_000

    private fun held(beats: PassageBeats, delay: Int = 0, today: Long = 8L * rate, max: Long = 100L * rate, min: Long = 960) =
        PassageStretchPlan.heldFrames(beats, rate, delay, today, max, min)

    /**
     * TA1: `PassageAdmission.admitsStretch` at both tempo limits and just beyond them, at the rate ceiling and just
     *   above it, and with a
     *   period of zero, below zero and not a number on either side.
     * TA2: two tracks are beat matched only when the change of speed stays within a tenth, at rates the engine
     *   sustains.
     * TA3: local contract: the incoming tempo over the outgoing one in 0.90..1.10, both ends included.
     */
    @Test
    fun `a plan is admitted within a tenth of the outgoing tempo and up to the rate ceiling`() {
        // Tempo B over A = period A over period B.
        for (aPeriod in listOf(0.55, 0.45, 0.5)) assertTrue("$aPeriod", PassageAdmission.admitsStretch(aPeriod, 0.5, rate))
        for (aPeriod in listOf(0.5505, 0.4495)) assertFalse("$aPeriod", PassageAdmission.admitsStretch(aPeriod, 0.5, rate))
        assertEquals(768_000, PassageAdmission.MAX_OUTPUT_RATE_HZ)
        assertTrue(PassageAdmission.admitsStretch(0.5, 0.5, 768_000))
        for (hz in listOf(768_001, 0)) assertFalse("$hz", PassageAdmission.admitsStretch(0.5, 0.5, hz))
        for (bad in listOf(0.0, -0.5, Double.NaN)) {
            assertFalse("$bad", PassageAdmission.admitsStretch(bad, 0.5, rate))
            assertFalse("$bad", PassageAdmission.admitsStretch(0.5, bad, rate))
        }
    }

    /**
     * TA1: over a grid of tempo ratios, beat places and chain delays, the held length returned; asserts the outgoing
     *   beats, at their stretched places in the mix, fall on the incoming ones within one frame plus rounding, that
     *   the length is the largest that fits, and that the mix is at most today's fade and at least half of it.
     * TA2: the two tracks' beats sound together through the whole crossfade, and the crossfade is never longer than
     *   the one set, nor under half of it.
     * TA3: local contract: h = e + b/s + D(1/s - 1) plus whole outgoing periods; span = round(h s).
     */
    @Test
    fun `the beats coincide within a frame and the longest hold that fits is taken`() {
        val today = 8L * rate
        val pA = 0.4615
        for (s in listOf(0.90909091, 0.95, 1.0, 1.05, 1.1111111)) for (e in listOf(0.0, 0.2, 7.3)) {
            for (b in listOf(0.0, 0.31)) for (delay in listOf(0, 8_192)) {
                val label = "s=$s e=$e b=$b delay=$delay"
                val beats = beatsOf(pA, e, pA * s, b)
                val h = held(beats, delay, today = today)
                assertTrue("$label: a plan", h > 0L)
                val span = PassageStretchPlan.spanFor(h, PassageStretchPlan.stretchOf(beats))
                assertTrue("$label: span $span", span <= today && 2L * span >= today)
                assertTrue("$label: largest", h + pA * rate + 1 > floor(today / s))
                val plan = LatchedStretchPlan().apply { latch(h, beats, rate, delay) }
                var x = plan.beatFrame.mod(plan.beatPeriodFrames)
                while (x <= h) {
                    val mixFrame = x * span / h
                    val beatsIn = (mixFrame - delay - b * rate) / (pA * s * rate)
                    val off = abs(beatsIn - round(beatsIn)) * pA * s * rate
                    assertTrue("$label: $off frames off", off <= 1.6)
                    x += plan.beatPeriodFrames
                }
            }
        }
    }

    /**
     * TA1: a pair outside the tempo limit, a hold capped under one beat or under the floor, a fade today too short,
     *   a cap leaving a mix under half of today's fade, a beat place that is not a number.
     * TA2: where no good match exists the listener gets the ordinary crossfade.
     * TA3: local contract: no plan is 0.
     */
    @Test
    fun `no plan is returned for each refusal`() {
        val beats = beatsOf(0.5, 0.25, 0.5, 0.0)
        assertTrue("control", held(beats) > 0L)
        assertEquals("tempo", 0L, held(beatsOf(0.5, 0.25, 0.4, 0.0)))
        assertEquals("no beat in reach", 0L, held(beats, max = rate / 10L))
        assertEquals("under the floor", 0L, held(beats, min = 9L * rate))
        assertEquals("no fade today", 0L, held(beats, today = 0))
        assertEquals("under half of today's fade", 0L, held(beats, today = 8L * rate, max = 3L * rate))
        assertEquals("not a number", 0L, held(beatsOf(0.5, Double.NaN, 0.5, 0.0)))
        assertEquals("above the rate ceiling", 0L, PassageStretchPlan.heldFrames(beats, 768_001, 0, 6_000_000, 20_000_000, 960))
    }

    /**
     * TA1: a latch, then `holds` against the same hold, one frame short, another chain delay and a busy chain; then
     *   `clear`.
     * TA2: a match worked out for one hold is never applied to another.
     * TA3: local contract: the latched figures, and no plan holds anything.
     */
    @Test
    fun `the latched plan holds only the hold it was made for`() {
        val beats = beatsOf(0.5, 0.25, 0.525, 0.0)
        val h = held(beats, delay = 100)
        val plan = LatchedStretchPlan().apply { latch(h, beats, rate, 100) }
        assertTrue(plan.active)
        assertEquals(h.toInt(), plan.heldFrames)
        assertEquals(PassageStretchPlan.spanFor(h, 1.05).toInt(), plan.spanFrames)
        assertEquals(h + 100 - 0.25 * rate, plan.beatFrame, 1e-6)
        assertEquals(0.5 * rate, plan.beatPeriodFrames, 1e-6)
        assertTrue(plan.holds(h.toInt(), 100, chainBusy = false))
        assertFalse(plan.holds(h.toInt() - 1, 100, chainBusy = false))
        assertFalse(plan.holds(h.toInt(), 101, chainBusy = false))
        assertFalse(plan.holds(h.toInt(), 100, chainBusy = true))
        plan.clear()
        assertFalse(plan.active)
        assertEquals(0, plan.spanFrames)
        assertEquals(1.0, plan.stretch, 0.0)
        assertTrue(plan.holds(123, 4, chainBusy = true))
    }
}
