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
 * FR-1 unit tests for [continuousRangeLabel].
 *
 * Kept pure (no Compose/Android, no Robolectric/MockK) — the formatter is a
 * plain-JVM function with zero Android deps, satisfying the FR-1 testability
 * precondition stated in the Rite of the Open Range G2.
 *
 * Rite of the Open Range — G2 (Honest Surfacing).
 */
class ContinuousRangeLabelTest {

    @Test
    fun `null range returns empty string`() {
        assertEquals("", continuousRangeLabel(null))
    }

    @Test
    fun `20000 to 96000 range formats correctly`() {
        assertEquals(" · cont 20–96k", continuousRangeLabel(20000..96000))
    }

    @Test
    fun `8000 to 32000 range formats correctly`() {
        assertEquals(" · cont 8–32k", continuousRangeLabel(8000..32000))
    }

    // altRatesLabel — per-alt rates row, incl. the empty-projection fallback guard.

    @Test
    fun `altRatesLabel discrete-only renders kHz list`() {
        assertEquals("44k/48k", altRatesLabel(setOf(44_100, 48_000), null))
    }

    @Test
    fun `altRatesLabel discrete plus continuous appends token`() {
        assertEquals(
            "44k/48k/88k/96k · cont 20–96k",
            altRatesLabel(setOf(44_100, 48_000, 88_200, 96_000), 20000..96000),
        )
    }

    @Test
    fun `altRatesLabel empty rates with continuous range falls back to dash plus token`() {
        // The bug the fixup closed: empty sampleRates must NOT render blank/leading-space.
        assertEquals("— · cont 8–32k", altRatesLabel(emptySet(), 8000..32000))
    }

    @Test
    fun `altRatesLabel empty rates and no range falls back to bare dash`() {
        assertEquals("—", altRatesLabel(emptySet(), null))
    }
}
