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

package com.voxmachinaaudio.player.common

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * JVM unit tests for the single year-range-guard derivation point (Rite of the Single
 * Tongue — G1/U3): [asValidYear].
 */
class YearValidationTest {

    @Test
    fun `null input returns null`() {
        assertNull(null.asValidYear())
    }

    @Test
    fun `year within the plausible range passes through unchanged`() {
        assertEquals(1985, 1985.asValidYear())
    }

    @Test
    fun `lower boundary 1000 is admitted`() {
        assertEquals(1000, 1000.asValidYear())
    }

    @Test
    fun `upper boundary 9999 is admitted`() {
        assertEquals(9999, 9999.asValidYear())
    }

    @Test
    fun `999 just below the lower boundary is rejected`() {
        assertNull(999.asValidYear())
    }

    @Test
    fun `10000 just above the upper boundary is rejected`() {
        assertNull(10_000.asValidYear())
    }

    @Test
    fun `zero is rejected`() {
        // The historical fabrication class: unguarded parses treated a leading-zero
        // 4-digit run (e.g. "0000") as year 0.
        assertNull(0.asValidYear())
    }

    @Test
    fun `negative year is rejected`() {
        assertNull((-1).asValidYear())
    }

    @Test
    fun `leading-zero four-digit run parses to a small int and is rejected`() {
        // "0042" -> 42, well outside 1000..9999 — this is the class of bug that was
        // previously unguarded at Mp4IlstDecoder/RiffInfoDecoder/AiffMetadataDecoder.
        assertNull("0042".toIntOrNull().asValidYear())
    }
}
