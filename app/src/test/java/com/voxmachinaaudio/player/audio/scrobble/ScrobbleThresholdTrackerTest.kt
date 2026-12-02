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

package com.voxmachinaaudio.player.audio.scrobble

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Unit tests for [ScrobbleThresholdTracker].
 *
 * Covers threshold computation (50% arm, 4-minute arm, zero/negative duration),
 * accumulation semantics, single-fire latch invariant, and seek reset behaviour.
 *
 * Zero Android/coroutine dependencies — pure JVM.
 *
 * Rite of Attestation — Gate A.2.
 */
class ScrobbleThresholdTrackerTest {

    // -------------------------------------------------------------------------
    // Threshold computation
    // -------------------------------------------------------------------------

    @Test
    fun `threshold is 50% of duration when 50% is less than 4 minutes`() {
        val tracker = ScrobbleThresholdTracker(durationMs = 120_000L) {}
        assertEquals(60_000L, tracker.thresholdMs)
    }

    @Test
    fun `threshold is 4 minutes when 50% exceeds 4 minutes`() {
        val tracker = ScrobbleThresholdTracker(durationMs = 600_000L) {}
        assertEquals(240_000L, tracker.thresholdMs)
    }

    @Test
    fun `threshold is 4 minutes when durationMs is zero`() {
        val tracker = ScrobbleThresholdTracker(durationMs = 0L) {}
        assertEquals(240_000L, tracker.thresholdMs)
    }

    @Test
    fun `threshold is 4 minutes when durationMs is negative`() {
        val tracker = ScrobbleThresholdTracker(durationMs = -1L) {}
        assertEquals(240_000L, tracker.thresholdMs)
    }

    @Test
    fun `threshold math 50% boundary exactly at 240_000 when durationMs is 480_000`() {
        // min(480_000 * 0.5, 240_000) = min(240_000, 240_000) = 240_000
        val tracker = ScrobbleThresholdTracker(durationMs = 480_000L) {}
        assertEquals(240_000L, tracker.thresholdMs)
    }

    // -------------------------------------------------------------------------
    // Accumulation — basic firing
    // -------------------------------------------------------------------------

    @Test
    fun `callback not fired before threshold`() {
        var callbackCount = 0
        val tracker = ScrobbleThresholdTracker(durationMs = 120_000L) { callbackCount++ }
        // threshold = 60_000; accumulate just below
        tracker.accumulateMs(59_999L)
        assertEquals(0, callbackCount)
    }

    @Test
    fun `callback fired exactly at threshold`() {
        var callbackCount = 0
        val tracker = ScrobbleThresholdTracker(durationMs = 120_000L) { callbackCount++ }
        // threshold = 60_000
        tracker.accumulateMs(60_000L)
        assertEquals(1, callbackCount)
    }

    @Test
    fun `callback fired when accumulation crosses threshold in one large step`() {
        var callbackCount = 0
        val tracker = ScrobbleThresholdTracker(durationMs = 120_000L) { callbackCount++ }
        // threshold = 60_000; deliver 200_000 in a single call
        tracker.accumulateMs(200_000L)
        assertEquals(1, callbackCount)
    }

    // -------------------------------------------------------------------------
    // Single-fire latch invariant
    // -------------------------------------------------------------------------

    @Test
    fun `callback fires exactly once even with continued accumulation after threshold`() {
        var callbackCount = 0
        val tracker = ScrobbleThresholdTracker(durationMs = 120_000L) { callbackCount++ }
        // threshold = 60_000
        tracker.accumulateMs(60_000L) // fires here
        tracker.accumulateMs(10_000L)
        tracker.accumulateMs(10_000L)
        tracker.accumulateMs(500_000L)
        assertEquals(1, callbackCount)
    }

    // -------------------------------------------------------------------------
    // Seek behaviour
    // -------------------------------------------------------------------------

    @Test
    fun `onSeek resets accumulator so threshold must be reached again`() {
        var callbackCount = 0
        val tracker = ScrobbleThresholdTracker(durationMs = 120_000L) { callbackCount++ }
        // threshold = 60_000; accumulate 90% then seek
        tracker.accumulateMs(54_000L)
        tracker.onSeek()
        // accumulate another 90% — still below threshold from reset origin
        tracker.accumulateMs(54_000L)
        assertEquals(0, callbackCount)
        // now push past threshold
        tracker.accumulateMs(10_000L)
        assertEquals(1, callbackCount)
    }

    @Test
    fun `onSeek does not reset latch — already-fired tracker stays fired after seek`() {
        var callbackCount = 0
        val tracker = ScrobbleThresholdTracker(durationMs = 120_000L) { callbackCount++ }
        // threshold = 60_000; fire it
        tracker.accumulateMs(60_000L)
        assertEquals(1, callbackCount)
        // seek and accumulate again — latch must not re-fire
        tracker.onSeek()
        tracker.accumulateMs(120_000L)
        assertEquals(1, callbackCount)
    }

    // -------------------------------------------------------------------------
    // Edge cases
    // -------------------------------------------------------------------------

    @Test
    fun `durationMs of 1 produces threshold 0 and fires immediately on first accumulateMs call`() {
        // min((1 * 0.5).toLong(), 240_000) = min(0, 240_000) = 0
        // Any accumulated value >= 0 fires; even the first call with elapsedMs > 0 qualifies.
        var callbackCount = 0
        val tracker = ScrobbleThresholdTracker(durationMs = 1L) { callbackCount++ }
        assertEquals(0L, tracker.thresholdMs)
        tracker.accumulateMs(1L)
        assertEquals(1, callbackCount)
    }

    @Test
    fun `multiple small increments across threshold boundary fire exactly once`() {
        var callbackCount = 0
        val tracker = ScrobbleThresholdTracker(durationMs = 120_000L) { callbackCount++ }
        // threshold = 60_000; drip in 1_000 ms chunks
        repeat(65) { tracker.accumulateMs(1_000L) }
        assertEquals(1, callbackCount)
    }

    @Test
    fun `zero elapsedMs accumulation never fires below threshold`() {
        var callbackCount = 0
        val tracker = ScrobbleThresholdTracker(durationMs = 120_000L) { callbackCount++ }
        // threshold = 60_000; accumulate zero repeatedly
        repeat(1_000) { tracker.accumulateMs(0L) }
        assertEquals(0, callbackCount)
    }
}
