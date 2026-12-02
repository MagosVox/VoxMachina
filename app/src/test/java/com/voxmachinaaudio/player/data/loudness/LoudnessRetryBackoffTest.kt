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

package com.voxmachinaaudio.player.data.loudness

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Side-effect-free backoff-eligibility + park-decision tests for
 * [LoudnessRetryBackoff] — Rite of the Unbidden Level, Gate 3. `memory/
 * proposed/campaign_rite_of_the_unbidden_level.md` §6.6, INV-17, §16
 * retry-parking lifecycle coverage: fail -> backoff -> park at K -> excluded
 * -> counted.
 *
 * No Room, no clock reads — [LoudnessRetryBackoff] is a side-effect-free
 * Kotlin object.
 */
class LoudnessRetryBackoffTest {

    // =========================================================================
    // isRetryEligible
    // =========================================================================

    @Test
    fun `zero prior failures is always eligible`() {
        assertTrue(LoudnessRetryBackoff.isRetryEligible(priorFailCount = 0, lastFailedAtMs = 0L, nowMs = 0L))
    }

    @Test
    fun `one prior failure is ineligible before the backoff window elapses`() {
        val eligible = LoudnessRetryBackoff.isRetryEligible(
            priorFailCount = 1,
            lastFailedAtMs = 1_000L,
            nowMs = 1_000L + LoudnessRetryBackoff.BASE_BACKOFF_MS - 1L,
        )
        assertFalse(eligible)
    }

    @Test
    fun `one prior failure is eligible once the backoff window elapses`() {
        val eligible = LoudnessRetryBackoff.isRetryEligible(
            priorFailCount = 1,
            lastFailedAtMs = 1_000L,
            nowMs = 1_000L + LoudnessRetryBackoff.BASE_BACKOFF_MS,
        )
        assertTrue(eligible)
    }

    @Test
    fun `backoff grows exponentially with fail count`() {
        val oneFailure = LoudnessRetryBackoff.backoffDurationMs(1)
        val twoFailures = LoudnessRetryBackoff.backoffDurationMs(2)
        val threeFailures = LoudnessRetryBackoff.backoffDurationMs(3)

        assertEquals(LoudnessRetryBackoff.BASE_BACKOFF_MS, oneFailure)
        assertEquals(LoudnessRetryBackoff.BASE_BACKOFF_MS * 2, twoFailures)
        assertEquals(LoudnessRetryBackoff.BASE_BACKOFF_MS * 4, threeFailures)
    }

    @Test
    fun `backoff is clamped to the ceiling`() {
        val huge = LoudnessRetryBackoff.backoffDurationMs(1000)
        assertEquals(LoudnessRetryBackoff.MAX_BACKOFF_MS, huge)
    }

    @Test
    fun `backoff never goes below the base for a non-positive failCount`() {
        assertEquals(LoudnessRetryBackoff.BASE_BACKOFF_MS, LoudnessRetryBackoff.backoffDurationMs(0))
        assertEquals(LoudnessRetryBackoff.BASE_BACKOFF_MS, LoudnessRetryBackoff.backoffDurationMs(-5))
    }

    // =========================================================================
    // shouldPark
    // =========================================================================

    @Test
    fun `shouldPark is false below the threshold`() {
        assertFalse(LoudnessRetryBackoff.shouldPark(LoudnessScanFailureEntity.FAILURE_PARK_THRESHOLD - 1))
    }

    @Test
    fun `shouldPark is true at the threshold`() {
        assertTrue(LoudnessRetryBackoff.shouldPark(LoudnessScanFailureEntity.FAILURE_PARK_THRESHOLD))
    }

    @Test
    fun `shouldPark is true beyond the threshold`() {
        assertTrue(LoudnessRetryBackoff.shouldPark(LoudnessScanFailureEntity.FAILURE_PARK_THRESHOLD + 5))
    }

    // TA1: a stamp ahead of the clock, at every fail count 1..3, including one an hour and one a year ahead; asserts
    //      eligible. A stamp exactly at now is still inside its window (positive control: the future rule is strict).
    // TA2: a clock set backwards never holds a track out for the backoff plus the whole rollback.
    // TA3: Rite of the Released Measure G2, I18 (decided in this one place).
    @Test
    fun `a future-dated failure stamp is eligible at every fail count`() {
        val now = 1_000_000_000L
        for (count in 1..3) {
            assertTrue(LoudnessRetryBackoff.isRetryEligible(count, now + 1L, now))
            assertTrue(LoudnessRetryBackoff.isRetryEligible(count, now + 3_600_000L, now))
            assertTrue(LoudnessRetryBackoff.isRetryEligible(count, now + 365L * 24 * 3_600_000L, now))
            assertFalse("a stamp at now is a real backoff window", LoudnessRetryBackoff.isRetryEligible(count, now, now))
        }
    }
}
