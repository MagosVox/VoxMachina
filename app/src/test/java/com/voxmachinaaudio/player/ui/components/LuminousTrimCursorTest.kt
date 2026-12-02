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
import org.junit.Test
import kotlin.random.Random

/**
 * Rite of the Luminous Immersion, G5 cure -- the held cursor of `LuminousPointHistory.trimToWindow`, RUN against a
 * reference that rescans from the oldest point every time.
 *
 * TA1: across 300 randomised sequences of 400 operations each (append, trim, clear, at a small capacity so the ring
 * wraps and drops at capacity constantly), the history returns the same heard count and holds the same points, in the
 * same order, as the reference after EVERY operation. The trim's clock is drawn from: advancing, standing still, moving
 * BACK (a seek or a re-anchored clock), NaN, and far ahead; the window from 0 to 6 points. End stamps are mostly
 * increasing but sometimes out of order, so the "longest leading run heard" semantics is exercised, not assumed monotone.
 * TA2: the cursor is only a speed-up: the stage's trimmed window is exactly what a full scan would have kept.
 * TA3: the G5 cure (the cursor); K8 (the window). NOT covered: the cost saved (a device matter).
 */
class LuminousTrimCursorTest {

    /** The full-scan semantics, on a plain list of end stamps. */
    private class Reference {
        val ends = ArrayList<Long>()

        fun append(stamp: Long, capacity: Int) {
            if (ends.size == capacity) ends.removeAt(0)
            ends.add(stamp)
        }

        fun trim(stamp: Double, window: Int): Int {
            var heard = 0
            while (heard < ends.size && ends[heard] <= stamp) heard++
            val drop = heard - window
            if (drop > 0) {
                repeat(drop) { ends.removeAt(0) }
                heard -= drop
            }
            return heard
        }
    }

    @Test
    fun theCursorGivesTheFullRescansAnswer_acrossRandomisedSequences() {
        for (seed in 0 until 300) {
            val rng = Random(seed)
            val capacity = 3 + rng.nextInt(10)
            val h = LuminousPointHistory(capacity)
            val ref = Reference()
            var stamp = 0L
            var clock = 0.0
            for (op in 0 until 400) {
                when (rng.nextInt(10)) {
                    0, 1, 2, 3 -> {
                        // Mostly increasing; now and then a stamp that steps back.
                        stamp += if (rng.nextInt(12) == 0) -rng.nextLong(1, 20) else rng.nextLong(1, 20)
                        h.append(stamp, 0f, 0f)
                        ref.append(stamp, capacity)
                    }
                    4, 5, 6, 7, 8 -> {
                        clock = when (rng.nextInt(7)) {
                            0 -> clock                         // standing still
                            1 -> clock - rng.nextInt(1, 200)   // moving back
                            2 -> Double.NaN                    // an unplaced clock
                            3 -> stamp.toDouble() + 1_000.0    // far ahead
                            else -> (if (clock.isNaN()) stamp.toDouble() else clock) + rng.nextInt(0, 40)
                        }
                        val window = rng.nextInt(0, 7)
                        assertEquals("seed $seed op $op: heard", ref.trim(clock, window), h.trimToWindow(clock, window))
                    }
                    else -> {
                        h.clear()
                        ref.ends.clear()
                    }
                }
                assertEquals("seed $seed op $op: size", ref.ends.size, h.size)
                for (k in 0 until h.size) assertEquals("seed $seed op $op: point $k", ref.ends[k], h.endAt(k))
            }
        }
    }

    /** TA1: the named edge cases, one by one: append at capacity under a held cursor, then a back-moved clock, then NaN. */
    @Test
    fun theNamedEdges() {
        val h = LuminousPointHistory(4)
        val ref = Reference()
        fun add(s: Long) { h.append(s, 0f, 0f); ref.append(s, 4) }
        fun trim(c: Double, w: Int) = assertEquals("trim($c, $w)", ref.trim(c, w), h.trimToWindow(c, w))
        for (s in 10L..40L step 10) add(s)
        trim(25.0, 4)    // heard 2, the cursor is 2
        add(50)          // at capacity: the front drops, the cursor must follow
        trim(25.0, 4)
        trim(55.0, 2)    // all heard, then the window drops the oldest
        trim(30.0, 4)    // the clock moved back
        trim(Double.NaN, 4)
        trim(60.0, 4)
        h.clear(); ref.ends.clear()
        add(5)
        trim(5.0, 0)
        assertEquals(0, h.size)
    }
}
