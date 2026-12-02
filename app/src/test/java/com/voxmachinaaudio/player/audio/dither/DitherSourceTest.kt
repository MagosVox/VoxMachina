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

package com.voxmachinaaudio.player.audio.dither

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

/**
 * Tests for [DitherSource] implementations.
 * Bounded invariants only — no statistical shape assertions (no flakiness).
 * Honest Quantization §PK1.
 */
class DitherSourceTest {

    @Test
    fun `RandomDitherSource values always in range`() {
        val source = RandomDitherSource()
        repeat(10_000) {
            val v = source.nextTpdf()
            assertTrue("TPDF value $v out of [-1, 1] range", v >= -1.0f && v <= 1.0f)
        }
    }

    @Test
    fun `RandomDitherSource mean approximately zero`() {
        val source = RandomDitherSource()
        var sum = 0.0
        val n = 10_000
        repeat(n) { sum += source.nextTpdf() }
        val mean = sum / n
        assertTrue("TPDF mean $mean should be near zero", abs(mean) < 0.05)
    }

    @Test
    fun `FixedDitherSource returns constant value`() {
        val source = FixedDitherSource(0.5f)
        repeat(100) {
            assertEquals(0.5f, source.nextTpdf(), 0f)
        }
    }

    @Test
    fun `FixedDitherSource default is zero`() {
        val source = FixedDitherSource()
        assertEquals(0f, source.nextTpdf(), 0f)
    }
}
