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

package com.voxmachinaaudio.player.ui.screens.eq

import com.voxmachinaaudio.player.ui.util.formatDb
import com.voxmachinaaudio.player.ui.util.formatSignedDb
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Before
import org.junit.Test
import java.util.Locale

/**
 * [formatGain] and [formatSignedDb] print dB figures with a true minus sign (U+2212) and a point decimal.
 *
 * TA1: formatGain keeps a bare "0.0" for zero and for anything that rounds to zero, a plus sign on boosts, and a true
 *   minus on cuts; formatSignedDb always carries a sign, so zero prints "+0.0". Both are pinned under a comma-decimal
 *   default locale (Germany), which must never print "4,0". TA2: the oracle strings are written here, not derived
 *   from the code under test. NOT covered: the units suffix and the call sites' layout.
 */
class EqFigureFormatTest {

    private val minus = "\u2212"
    private lateinit var saved: Locale

    @Before
    fun commaLocale() {
        saved = Locale.getDefault()
        Locale.setDefault(Locale.GERMANY)
    }

    @After
    fun restoreLocale() {
        Locale.setDefault(saved)
    }

    @Test
    fun `formatGain prints a cut with a true minus`() {
        assertEquals("${minus}4.0", formatGain(-4.0f))
        assertEquals("${minus}12.0", formatGain(-12.0f))
        assertFalse(formatGain(-4.0f).contains("-"))
    }

    @Test
    fun `formatGain keeps a bare zero for zero and for values that round to zero`() {
        assertEquals("0.0", formatGain(0.0f))
        assertEquals("0.0", formatGain(-0.0f))
        assertEquals("0.0", formatGain(-0.04f))
        assertEquals("0.0", formatGain(0.04f))
    }

    @Test
    fun `formatGain prefixes a boost with a plus and prints a point decimal under a comma locale`() {
        assertEquals("+3.0", formatGain(3.0f))
        assertEquals("+6.5", formatGain(6.5f))
    }

    @Test
    fun `formatSignedDb keeps the plus on zero`() {
        assertEquals("+0.0", formatSignedDb(0.0f))
    }

    @Test
    fun `formatSignedDb prints cuts with a true minus and boosts with a plus`() {
        assertEquals("${minus}12.0", formatSignedDb(-12.0f))
        assertEquals("${minus}4.6", formatSignedDb(-4.6f))
        assertEquals("+6.5", formatSignedDb(6.5f))
        assertEquals("+12.0", formatSignedDb(12.0f))
    }

    @Test
    fun `formatSignedDb never prints a hyphen minus or a comma decimal`() {
        val samples = listOf(-12.0f, -0.04f, -0.0f, 0.0f, 0.04f, 6.5f)
        for (db in samples) {
            val s = formatSignedDb(db)
            assertFalse("hyphen minus in $s", s.contains('-'))
            assertFalse("comma in $s", s.contains(','))
        }
    }

    @Test
    fun `formatSignedDb of a value that rounds to zero prints a plus zero for either sign`() {
        assertEquals("+0.0", formatSignedDb(-0.04f))
        assertEquals("+0.0", formatSignedDb(-0.0f))
        assertEquals("+0.0", formatSignedDb(-0.04))
    }

    @Test
    fun `formatDb carries no plus and a true minus on negatives`() {
        assertEquals("${minus}12.0", formatDb(-12.0f))
        assertEquals("${minus}4.6", formatDb(-4.6))
        assertEquals("6.5", formatDb(6.5f))
        assertEquals("0.0", formatDb(0.0f))
        assertEquals("0.0", formatDb(-0.04f))
        assertEquals("0.0", formatDb(-0.0))
    }

    @Test
    fun `formatDb honours the decimal count and a point decimal under a comma locale`() {
        assertEquals("${minus}12", formatDb(-12.0f, 0))
        assertEquals("3", formatDb(3.4f, 0))
        assertEquals("${minus}4.60", formatDb(-4.6, 2))
        assertEquals("0", formatDb(-0.2f, 0))
        assertFalse(formatDb(-12.5f, 2).contains(','))
    }
}
