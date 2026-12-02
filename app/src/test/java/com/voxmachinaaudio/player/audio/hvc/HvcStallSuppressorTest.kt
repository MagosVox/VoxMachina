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

package com.voxmachinaaudio.player.audio.hvc

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Unit tests for [HvcStallSuppressor].
 *
 * Covers the per-session STALL suppression logic extracted from PlaybackService
 * (Rite of the Ceded Gain — G2 fixup-3). Pure-JVM, no Android types.
 *
 * Cases:
 * - Three consecutive failures → [HvcStallSuppressor.isSuppressed] becomes true.
 * - Fourth [recordOutcome] call after suppression: still suppressed (no-op on record).
 * - Success resets the consecutive counter: three failures then one success then two
 *   more failures does NOT trigger suppression (counter reset on success).
 * - [reset] clears suppression and counter: suppressed instance becomes un-suppressed
 *   after reset, and three subsequent failures re-trigger suppression as expected.
 * - Default threshold matches [HvcStallSuppressor.DEFAULT_THRESHOLD].
 */
class HvcStallSuppressorTest {

    /**
     * Three consecutive failures reach the default threshold → isSuppressed becomes true.
     */
    @Test
    fun `three consecutive failures — isSuppressed becomes true`() {
        val suppressor = HvcStallSuppressor(threshold = 3)
        assertFalse(suppressor.isSuppressed)

        suppressor.recordOutcome(succeeded = false)
        assertFalse(suppressor.isSuppressed)

        suppressor.recordOutcome(succeeded = false)
        assertFalse(suppressor.isSuppressed)

        suppressor.recordOutcome(succeeded = false)
        assertTrue(suppressor.isSuppressed)
    }

    /**
     * After suppression, a fourth recordOutcome call (failure) does not change the
     * suppressed state — the suppressor is already locked for the session.
     */
    @Test
    fun `fourth failure after suppression — stays suppressed`() {
        val suppressor = HvcStallSuppressor(threshold = 3)
        repeat(3) { suppressor.recordOutcome(succeeded = false) }
        assertTrue(suppressor.isSuppressed)

        // Fourth call — should be a no-op
        suppressor.recordOutcome(succeeded = false)
        assertTrue(suppressor.isSuppressed)
    }

    /**
     * A success resets the consecutive counter. Three failures followed by a success
     * followed by two more failures should NOT trigger suppression (counter restarted).
     */
    @Test
    fun `success resets consecutive counter — two failures after success do not suppress`() {
        val suppressor = HvcStallSuppressor(threshold = 3)
        suppressor.recordOutcome(succeeded = false)
        suppressor.recordOutcome(succeeded = false)
        suppressor.recordOutcome(succeeded = true)   // resets counter
        suppressor.recordOutcome(succeeded = false)
        suppressor.recordOutcome(succeeded = false)

        assertFalse(suppressor.isSuppressed)  // only 2 consecutive failures since last reset
    }

    /**
     * [reset] clears suppression and the counter. After reset, three new failures
     * re-trigger suppression — demonstrating that the mechanism is fully re-armed.
     */
    @Test
    fun `reset clears suppression and counter — three failures after reset re-suppress`() {
        val suppressor = HvcStallSuppressor(threshold = 3)
        repeat(3) { suppressor.recordOutcome(succeeded = false) }
        assertTrue(suppressor.isSuppressed)

        suppressor.reset()
        assertFalse(suppressor.isSuppressed)

        // Re-arm: three failures should suppress again
        suppressor.recordOutcome(succeeded = false)
        suppressor.recordOutcome(succeeded = false)
        assertFalse(suppressor.isSuppressed)
        suppressor.recordOutcome(succeeded = false)
        assertTrue(suppressor.isSuppressed)
    }

    /**
     * DEFAULT_THRESHOLD matches the constant used by PlaybackService companion.
     * Regression guard: if the constant changes, this test draws attention.
     */
    @Test
    fun `DEFAULT_THRESHOLD is 3`() {
        assertTrue(HvcStallSuppressor.DEFAULT_THRESHOLD == 3)
    }
}
