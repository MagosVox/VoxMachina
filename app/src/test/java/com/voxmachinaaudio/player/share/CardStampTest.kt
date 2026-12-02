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

package com.voxmachinaaudio.player.share

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class CardStampTest {

    // ── Roman numeral conversion ──

    @Test
    fun romanCanonicalSamples() {
        // Boundary + classical pattern samples covering all subtractive forms.
        assertEquals("I", CardStamp.toRoman(1))
        assertEquals("IV", CardStamp.toRoman(4))
        assertEquals("IX", CardStamp.toRoman(9))
        assertEquals("XIV", CardStamp.toRoman(14))
        assertEquals("XXI", CardStamp.toRoman(21))
        assertEquals("XL", CardStamp.toRoman(40))
        assertEquals("XLIX", CardStamp.toRoman(49))
        assertEquals("XC", CardStamp.toRoman(90))
        assertEquals("CD", CardStamp.toRoman(400))
        assertEquals("CM", CardStamp.toRoman(900))
        assertEquals("MMXXIV", CardStamp.toRoman(2024))
        assertEquals("MMXXVI", CardStamp.toRoman(2026))
        assertEquals("MMM", CardStamp.toRoman(3000))
    }

    @Test
    fun romanRejectsZero() {
        assertThrows(IllegalArgumentException::class.java) { CardStamp.toRoman(0) }
    }

    @Test
    fun romanRejectsNegative() {
        assertThrows(IllegalArgumentException::class.java) { CardStamp.toRoman(-5) }
    }

    @Test
    fun romanRejectsAboveRange() {
        assertThrows(IllegalArgumentException::class.java) { CardStamp.toRoman(4000) }
    }

    // ── STRUCK stamp formatting ──

    @Test
    fun struckLine_May21_2026() {
        // 1779321600 = 2026-05-21 00:00:00 UTC
        val line = CardStamp.struckLine(issuedEpochSeconds = 1779321600L)
        assertEquals("STRUCK  ·  XXI  ·  MAII  ·  MMXXVI", line)
    }

    @Test
    fun struckLine_Jan1_2024() {
        // 1704067200 = 2024-01-01 00:00:00 UTC
        val line = CardStamp.struckLine(issuedEpochSeconds = 1704067200L)
        assertEquals("STRUCK  ·  I  ·  IANUARII  ·  MMXXIV", line)
    }

    @Test
    fun struckLine_Dec31_handlesLastDayOfYear() {
        // 1735603200 = 2024-12-31 00:00:00 UTC
        val line = CardStamp.struckLine(issuedEpochSeconds = 1735603200L)
        assertEquals("STRUCK  ·  XXXI  ·  DECEMBRIS  ·  MMXXIV", line)
    }
}

// Rite of the Kindred Seal G1.6: `PrincipalTitleTest` is retired with `PrincipalTitle`'s hand-kept word-tier list (campaign
// 6.G1.4: "`PrincipalTitle`'s hand list is retired"). The principal title is now computed in the projection from the earned
// laurels' ladder ranks (K8), and its four cases, the Ten Taps / Acolyte consequence and the ladder discriminator are pinned in
// `ui/viewmodel/SanctumShareProjectionTest`; the retirement itself is pinned in `SanctumShareCardStructuralInvariantTest.
// thePrincipalTitleWordTierListIsRetired`.
