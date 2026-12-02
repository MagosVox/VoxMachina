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

package com.voxmachinaaudio.player.data.enrichment.discogs

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * [DiscogsTrackPositionParser] — Rite of the Concordant Ledger, Gate 2
 * (Regent Ruling "A. TRACK-LEVEL matcher + fields"), the NOVEL position-
 * string grammar this ruling built fresh. `memory/proposed/
 * campaign_rite_of_the_concordant_ledger.md` §6 G2.
 */
class DiscogsTrackPositionParserTest {

    // =========================================================================
    // Disc-track convention ("2-3" -> disc2/track3).
    // =========================================================================

    @Test
    fun `disc-track dash form parses disc and track`() {
        val parsed = DiscogsTrackPositionParser.parse("2-3")
        assertEquals(DiscogsTrackPosition(discNumber = 2, trackNumber = 3), parsed)
    }

    @Test
    fun `disc-track dash form with double-digit values parses correctly`() {
        val parsed = DiscogsTrackPositionParser.parse("10-12")
        assertEquals(DiscogsTrackPosition(discNumber = 10, trackNumber = 12), parsed)
    }

    // =========================================================================
    // Vinyl side-letter convention ("A1"/"B2"/"C3").
    // =========================================================================

    @Test
    fun `vinyl side A1 parses to disc 1 track 1`() {
        assertEquals(DiscogsTrackPosition(discNumber = 1, trackNumber = 1), DiscogsTrackPositionParser.parse("A1"))
    }

    @Test
    fun `vinyl side B2 parses to disc 2 track 2`() {
        assertEquals(DiscogsTrackPosition(discNumber = 2, trackNumber = 2), DiscogsTrackPositionParser.parse("B2"))
    }

    @Test
    fun `vinyl side C3 parses to disc 3 track 3`() {
        assertEquals(DiscogsTrackPosition(discNumber = 3, trackNumber = 3), DiscogsTrackPositionParser.parse("C3"))
    }

    @Test
    fun `vinyl side letter is case-insensitive`() {
        assertEquals(DiscogsTrackPosition(discNumber = 1, trackNumber = 4), DiscogsTrackPositionParser.parse("a4"))
    }

    // =========================================================================
    // Plain track number ("3" -> track3/disc1).
    // =========================================================================

    @Test
    fun `plain track number defaults to disc 1`() {
        assertEquals(DiscogsTrackPosition(discNumber = 1, trackNumber = 3), DiscogsTrackPositionParser.parse("3"))
    }

    @Test
    fun `plain track number with leading zero still parses`() {
        assertEquals(DiscogsTrackPosition(discNumber = 1, trackNumber = 7), DiscogsTrackPositionParser.parse("07"))
    }

    // =========================================================================
    // Conservative refusal — unparseable / subtrack / range / non-numeric.
    // =========================================================================

    @Test
    fun `subtrack decimal position is refused`() {
        assertNull(DiscogsTrackPositionParser.parse("3.1"))
    }

    @Test
    fun `multi-letter side marker is refused, never guessed as a disc-only marker`() {
        assertNull(DiscogsTrackPositionParser.parse("CD1"))
    }

    @Test
    fun `comma-separated range is refused`() {
        assertNull(DiscogsTrackPositionParser.parse("1,2"))
    }

    @Test
    fun `non-numeric free text is refused`() {
        assertNull(DiscogsTrackPositionParser.parse("Video"))
    }

    @Test
    fun `blank or null input is refused`() {
        assertNull(DiscogsTrackPositionParser.parse(null))
        assertNull(DiscogsTrackPositionParser.parse(""))
        assertNull(DiscogsTrackPositionParser.parse("   "))
    }

    @Test
    fun `zero track or disc number is refused, never a fabricated zero position`() {
        assertNull(DiscogsTrackPositionParser.parse("0-1"))
        assertNull(DiscogsTrackPositionParser.parse("1-0"))
        assertNull(DiscogsTrackPositionParser.parse("0"))
        assertNull(DiscogsTrackPositionParser.parse("A0"))
    }
}
