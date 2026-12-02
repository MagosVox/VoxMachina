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

package com.voxmachinaaudio.player.audio.assay

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Rite of the Reckoned Cogitation — Gate 1.
 *
 * Pure-function coverage for [AssayDecodeDriver.totalFramesFor] (the
 * decoder-witnessed-rate denominator) and [AssayDecodeDriver.progressFraction]
 * (the clamped, monotone fraction published via `onProgress`). Both are plain
 * JVM functions with no Robolectric/Android dependency — extracted from
 * [AssayDecodeDriver.runGated]'s decode loop specifically so this seam is
 * testable in isolation (campaign doc §Tests).
 *
 * **RI6 scope note (Scrutator caveat, campaign doc §Tests).** These tests
 * verify RI3/RI5 (bounds, monotonicity, zero/negative-denominator fallback) in
 * isolation. They are **NOT** sufficient evidence that the generation-gating
 * seam (RI6 — cross-track bleed bounded on a mid-decode track skip) is safe
 * under concurrent generation churn; that requires an instrumented-concurrency
 * or on-device track-skip-mid-decode reproduction and is carried as a
 * gate-close follow-up, not faked here.
 */
class AssayDecodeProgressTest {

    // ---- totalFramesFor — denominator (RI5) ----

    @Test
    fun `totalFramesFor computes duration times rate over 1000`() {
        // 10s @ 44100 Hz = 441000 frames.
        assertEquals(441_000L, AssayDecodeDriver.totalFramesFor(durationMs = 10_000L, sampleRateHz = 44_100))
    }

    @Test
    fun `totalFramesFor returns null when durationMs is zero`() {
        assertNull(AssayDecodeDriver.totalFramesFor(durationMs = 0L, sampleRateHz = 44_100))
    }

    @Test
    fun `totalFramesFor returns null when durationMs is negative`() {
        assertNull(AssayDecodeDriver.totalFramesFor(durationMs = -1L, sampleRateHz = 44_100))
    }

    @Test
    fun `totalFramesFor returns null when sampleRateHz is zero`() {
        assertNull(AssayDecodeDriver.totalFramesFor(durationMs = 10_000L, sampleRateHz = 0))
    }

    @Test
    fun `totalFramesFor returns null when sampleRateHz is negative`() {
        assertNull(AssayDecodeDriver.totalFramesFor(durationMs = 10_000L, sampleRateHz = -1))
    }

    @Test
    fun `totalFramesFor returns null when both durationMs and sampleRateHz are invalid`() {
        assertNull(AssayDecodeDriver.totalFramesFor(durationMs = 0L, sampleRateHz = 0))
    }

    // ---- progressFraction — numerator/denominator combination (RI3) ----

    @Test
    fun `progressFraction is null when totalFrames is null`() {
        assertNull(AssayDecodeDriver.progressFraction(framesReadTotal = 1_000L, totalFrames = null))
    }

    @Test
    fun `progressFraction is null when totalFrames is zero or negative`() {
        assertNull(AssayDecodeDriver.progressFraction(framesReadTotal = 1_000L, totalFrames = 0L))
        assertNull(AssayDecodeDriver.progressFraction(framesReadTotal = 1_000L, totalFrames = -1L))
    }

    @Test
    fun `progressFraction at zero frames read is zero`() {
        assertEquals(0f, AssayDecodeDriver.progressFraction(framesReadTotal = 0L, totalFrames = 441_000L))
    }

    @Test
    fun `progressFraction at half the total frames is one half`() {
        val fraction = AssayDecodeDriver.progressFraction(framesReadTotal = 220_500L, totalFrames = 441_000L)
        assertEquals(0.5f, fraction!!, 0.0001f)
    }

    @Test
    fun `progressFraction clamps to 0dot99 at exactly the full total`() {
        // RI3 — never reaches 1.0 before the caller observes `sealed`; the UI
        // snaps to complete on seal instead, not on the fraction itself.
        val fraction = AssayDecodeDriver.progressFraction(framesReadTotal = 441_000L, totalFrames = 441_000L)
        assertEquals(0.99f, fraction!!, 0.0001f)
    }

    @Test
    fun `progressFraction clamps to 0dot99 when framesReadTotal overshoots totalFrames`() {
        // Fallback case (campaign doc §Fallbacks): an underestimated durationMs
        // makes the real decoder read past the metadata-derived denominator.
        // Must pin at 0.99, never exceed it and never wrap/go negative.
        val fraction = AssayDecodeDriver.progressFraction(framesReadTotal = 900_000L, totalFrames = 441_000L)
        assertEquals(0.99f, fraction!!, 0.0001f)
    }

    @Test
    fun `progressFraction never goes negative for a zero framesReadTotal`() {
        val fraction = AssayDecodeDriver.progressFraction(framesReadTotal = 0L, totalFrames = 441_000L)
        assertTrue(fraction!! >= 0f)
    }

    @Test
    fun `progressFraction is monotone non-decreasing as framesReadTotal advances`() {
        val totalFrames = 441_000L
        val samples = listOf(0L, 50_000L, 100_000L, 220_500L, 300_000L, 441_000L)
        var previous = -1f
        samples.forEach { framesReadTotal ->
            val fraction = AssayDecodeDriver.progressFraction(framesReadTotal, totalFrames)!!
            assertTrue(
                "progressFraction regressed: framesReadTotal=$framesReadTotal produced $fraction after $previous",
                fraction >= previous,
            )
            previous = fraction
        }
    }

    @Test
    fun `progressFraction stays in 0 to 0dot99 across a monotone frame sweep`() {
        val totalFrames = 441_000L
        var framesReadTotal = 0L
        while (framesReadTotal <= totalFrames * 2) {
            val fraction = AssayDecodeDriver.progressFraction(framesReadTotal, totalFrames)!!
            assertTrue("fraction $fraction out of [0, 0.99] bounds", fraction in 0f..0.99f)
            framesReadTotal += 44_100L
        }
    }
}
