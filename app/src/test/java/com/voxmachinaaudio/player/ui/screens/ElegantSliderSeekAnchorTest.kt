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

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Unit tests for [shouldReleaseAnchor] — the `ElegantSlider` seek-anchor release predicate
 * (Rite of the Held Position, G1).
 *
 * Pins the release-condition truth table from the campaign's §Tests: the USB
 * generation-coherence gate's `progress < 0.005f` escape must be honored only when
 * `hasCoherenceGateZero` is true (the USB path), and suppressed on the Heretical/Penitent
 * road (`hasCoherenceGateZero = false`) where the same near-zero reading is the seek-via-
 * restart teardown's transient, spurious zero — not convergence.
 *
 * No Compose runtime needed: the predicate is extracted pure so production
 * (`ElegantSlider`'s release clause) and this test share one definition and can never
 * silently drift apart.
 */
class ElegantSliderSeekAnchorTest {

    /** I2 — USB coherence-gate escape preserved: a sustained near-zero releases the anchor. */
    @Test
    fun `USB coherence-gate zero releases anchor`() {
        val result = shouldReleaseAnchor(
            progress = 0.001f,
            anchor = 0.5f,
            hasCoherenceGateZero = true,
        )
        assertEquals(true, result)
    }

    /**
     * I1 — the defect case: on Heretical/Penitent, the seek-restart's transient teardown
     * zero must NOT release the anchor early (that is precisely the flash this rite closes).
     */
    @Test
    fun `heretical transient-zero is suppressed and holds the anchor`() {
        val result = shouldReleaseAnchor(
            progress = 0.001f,
            anchor = 0.5f,
            hasCoherenceGateZero = false,
        )
        assertEquals(false, result)
    }

    /** I3 — primary convergence tolerance releases on either path once progress ≈ anchor. */
    @Test
    fun `convergence to anchor releases on USB path`() {
        val result = shouldReleaseAnchor(
            progress = 0.5f,
            anchor = 0.5f,
            hasCoherenceGateZero = true,
        )
        assertEquals(true, result)
    }

    @Test
    fun `convergence to anchor releases on heretical path`() {
        val result = shouldReleaseAnchor(
            progress = 0.5f,
            anchor = 0.5f,
            hasCoherenceGateZero = false,
        )
        assertEquals(true, result)
    }

    /** Edge 1 — seek-to-start on heretical: both progress and anchor converge near 0. */
    @Test
    fun `seek-to-start converges on heretical path`() {
        val result = shouldReleaseAnchor(
            progress = 0.001f,
            anchor = 0.001f,
            hasCoherenceGateZero = false,
        )
        assertEquals(true, result)
    }
}
