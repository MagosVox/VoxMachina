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

package com.voxmachinaaudio.player.data.loudness.scan

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Progress-gated cancellation matrix — Rite of the Unbidden Level, Gate 2.
 * `memory/proposed/campaign_rite_of_the_unbidden_level.md` §6.3, INV-16,
 * §16 ("progress-gated cancellation matrix (playhead-move vs domain-exit x
 * above/below threshold)").
 */
class ProgressGateTest {

    @Test
    fun `still in domain never abandons, regardless of progress`() {
        assertFalse(ProgressGate.shouldAbandon(stillInDomain = true, progressFraction = 0.0f))
        assertFalse(ProgressGate.shouldAbandon(stillInDomain = true, progressFraction = 0.99f))
        assertFalse(ProgressGate.shouldAbandon(stillInDomain = true, progressFraction = null))
    }

    @Test
    fun `domain-exit below threshold abandons`() {
        assertTrue(
            ProgressGate.shouldAbandon(
                stillInDomain = false,
                progressFraction = QueueDomainScanner.PROGRESS_ABANDON_THRESHOLD - 0.01f,
            ),
        )
    }

    @Test
    fun `domain-exit at exactly the threshold does NOT abandon — threshold is inclusive of running-to-completion`() {
        assertFalse(
            ProgressGate.shouldAbandon(
                stillInDomain = false,
                progressFraction = QueueDomainScanner.PROGRESS_ABANDON_THRESHOLD,
            ),
        )
    }

    @Test
    fun `domain-exit above threshold does not abandon — runs to completion`() {
        assertFalse(
            ProgressGate.shouldAbandon(
                stillInDomain = false,
                progressFraction = QueueDomainScanner.PROGRESS_ABANDON_THRESHOLD + 0.1f,
            ),
        )
    }

    @Test
    fun `domain-exit with no progress denominator (null) abandons — missing signal never protects a decode`() {
        assertTrue(ProgressGate.shouldAbandon(stillInDomain = false, progressFraction = null))
    }

    @Test
    fun `domain-exit at zero progress abandons`() {
        assertTrue(ProgressGate.shouldAbandon(stillInDomain = false, progressFraction = 0.0f))
    }

    @Test
    fun `domain-exit at near-complete progress does not abandon`() {
        assertFalse(ProgressGate.shouldAbandon(stillInDomain = false, progressFraction = 0.99f))
    }

    // =========================================================================
    // Full matrix — stillInDomain x {below, at, above threshold, null} — every
    // cell enumerated explicitly per campaign §16's naming.
    // =========================================================================

    @Test
    fun `full matrix`() {
        val cases = listOf(
            Triple(true, 0.0f, false),
            Triple(true, 0.4f, false),
            Triple(true, 0.5f, false),
            Triple(true, 0.9f, false),
            Triple(false, 0.0f, true),
            Triple(false, 0.4f, true),
            Triple(false, 0.5f, false),
            Triple(false, 0.9f, false),
        )
        for ((stillInDomain, fraction, expectAbandon) in cases) {
            assertEqualsAbandon(expectAbandon, stillInDomain, fraction)
        }
        // Null-fraction cells, both domain states.
        assertEqualsAbandon(expected = false, stillInDomain = true, fraction = null)
        assertEqualsAbandon(expected = true, stillInDomain = false, fraction = null)
    }

    private fun assertEqualsAbandon(expected: Boolean, stillInDomain: Boolean, fraction: Float?) {
        val actual = ProgressGate.shouldAbandon(stillInDomain, fraction)
        org.junit.Assert.assertEquals(
            "stillInDomain=$stillInDomain fraction=$fraction",
            expected,
            actual,
        )
    }
}
