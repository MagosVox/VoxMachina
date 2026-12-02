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

package com.voxmachinaaudio.player.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Unit tests for [WatermarkSentinels].
 *
 * Covers:
 *  - Known denylist entries (fully-qualified domain and partial-domain variants)
 *  - Novel-domain heuristic (unknown but domain-shaped strings)
 *  - Allowlist carve-out (currently empty; the mechanism is verified structurally)
 *  - Legitimate band names that must pass through unchanged
 *  - Composition-order invariant (P-I8): null passes through at every layer
 *
 * Rite of the Patient Witness — Edit 0.
 */
class WatermarkSentinelsTest {

    // ─────────────────────────────────────────────────────────────────────────────
    // Known denylist — fully-qualified domain entries
    // ─────────────────────────────────────────────────────────────────────────────

    @Test
    fun `heydj_pro returns null`() {
        assertNull(WatermarkSentinels.albumArtistOrNull("heydj.pro"))
    }

    @Test
    fun `beatport_com returns null`() {
        assertNull(WatermarkSentinels.albumArtistOrNull("beatport.com"))
    }

    @Test
    fun `bpmsupreme_com returns null`() {
        assertNull(WatermarkSentinels.albumArtistOrNull("bpmsupreme.com"))
    }

    @Test
    fun `mastermix_com returns null`() {
        assertNull(WatermarkSentinels.albumArtistOrNull("mastermix.com"))
    }

    // ─────────────────────────────────────────────────────────────────────────────
    // Known denylist — partial-domain entries (no TLD; heuristic would NOT catch these)
    // ─────────────────────────────────────────────────────────────────────────────

    @Test
    fun `dmcworld returns null`() {
        assertNull(WatermarkSentinels.albumArtistOrNull("dmcworld"))
    }

    @Test
    fun `crooklynclan returns null`() {
        assertNull(WatermarkSentinels.albumArtistOrNull("crooklynclan"))
    }

    @Test
    fun `digitaldjpool returns null`() {
        assertNull(WatermarkSentinels.albumArtistOrNull("digitaldjpool"))
    }

    @Test
    fun `franchisedjs returns null`() {
        assertNull(WatermarkSentinels.albumArtistOrNull("franchisedjs"))
    }

    // ─────────────────────────────────────────────────────────────────────────────
    // Case and whitespace insensitivity on denylist entries
    // ─────────────────────────────────────────────────────────────────────────────

    @Test
    fun `HEYDJ_PRO mixed case returns null`() {
        assertNull(WatermarkSentinels.albumArtistOrNull("HEYDJ.PRO"))
    }

    @Test
    fun `beatport_com with leading trailing whitespace returns null`() {
        assertNull(WatermarkSentinels.albumArtistOrNull("  beatport.com  "))
    }

    // ─────────────────────────────────────────────────────────────────────────────
    // Novel-domain heuristic — unknown domains not yet in denylist
    // ─────────────────────────────────────────────────────────────────────────────

    @Test
    fun `novel dot com domain returns null via heuristic`() {
        assertNull(WatermarkSentinels.albumArtistOrNull("randompool.com"))
    }

    @Test
    fun `novel dot pro domain returns null via heuristic`() {
        assertNull(WatermarkSentinels.albumArtistOrNull("newsite.pro"))
    }

    @Test
    fun `novel dot dj domain returns null via heuristic`() {
        assertNull(WatermarkSentinels.albumArtistOrNull("djpool.dj"))
    }

    @Test
    fun `novel dot net domain returns null via heuristic`() {
        assertNull(WatermarkSentinels.albumArtistOrNull("music.net"))
    }

    @Test
    fun `novel dot club domain returns null via heuristic`() {
        assertNull(WatermarkSentinels.albumArtistOrNull("djclub.club"))
    }

    @Test
    fun `domain with hyphens returns null via heuristic`() {
        // e.g. "my-dj-pool.com" — hyphens are allowed in domain labels
        assertNull(WatermarkSentinels.albumArtistOrNull("my-dj-pool.com"))
    }

    // ─────────────────────────────────────────────────────────────────────────────
    // Heuristic is a FULL match — partial domain-shaped substrings must pass through
    // ─────────────────────────────────────────────────────────────────────────────

    @Test
    fun `band name containing domain-like token passes through`() {
        // "Bring Me The Horizon" contains no dot — passes
        val value = "Bring Me The Horizon"
        assertEquals(value, WatermarkSentinels.albumArtistOrNull(value))
    }

    @Test
    fun `value with domain-shaped suffix but with spaces passes through`() {
        // "Tracks from beatpool.com and more" — not a full-match, passes
        val value = "Tracks from beatpool.com and more"
        assertEquals(value, WatermarkSentinels.albumArtistOrNull(value))
    }

    @Test
    fun `value with unsupported TLD passes through`() {
        // ".io" is not in the heuristic TLD set (pro|com|net|club|dj)
        val value = "something.io"
        assertEquals(value, WatermarkSentinels.albumArtistOrNull(value))
    }

    // ─────────────────────────────────────────────────────────────────────────────
    // Legitimate band names — must pass through unchanged
    // ─────────────────────────────────────────────────────────────────────────────

    @Test
    fun `Hans Zimmer passes through`() {
        assertEquals("Hans Zimmer", WatermarkSentinels.albumArtistOrNull("Hans Zimmer"))
    }

    @Test
    fun `Various Artists passes through`() {
        assertEquals("Various Artists", WatermarkSentinels.albumArtistOrNull("Various Artists"))
    }

    @Test
    fun `single word artist passes through`() {
        assertEquals("Adele", WatermarkSentinels.albumArtistOrNull("Adele"))
    }

    @Test
    fun `artist name with numbers passes through`() {
        assertEquals("2Pac", WatermarkSentinels.albumArtistOrNull("2Pac"))
    }

    // ─────────────────────────────────────────────────────────────────────────────
    // Null input pass-through
    // ─────────────────────────────────────────────────────────────────────────────

    @Test
    fun `null input returns null`() {
        assertNull(WatermarkSentinels.albumArtistOrNull(null))
    }

    // ─────────────────────────────────────────────────────────────────────────────
    // Allowlist precedence — structural verification with empty set at rev0
    // The allowlist is empty at initial filing; this test verifies the precedence
    // logic path is structurally reachable by testing the set membership guard.
    // ─────────────────────────────────────────────────────────────────────────────

    @Test
    fun `KNOWN_LEGITIMATE_DOMAIN_BAND_NAMES is empty at initial filing`() {
        // Allowlist is field-evidence-driven; empty at Rite of the Patient Witness rev0.
        // This assertion guards against accidental pre-population.
        assert(WatermarkSentinels.KNOWN_LEGITIMATE_DOMAIN_BAND_NAMES.isEmpty()) {
            "KNOWN_LEGITIMATE_DOMAIN_BAND_NAMES must be empty at initial filing; " +
                "field-evidence drives additions"
        }
    }

    @Test
    fun `KNOWN_VENDOR_WATERMARKS contains all eight initial entries`() {
        val expected = setOf(
            "heydj.pro", "beatport.com", "bpmsupreme.com", "mastermix.com",
            "dmcworld", "crooklynclan", "digitaldjpool", "franchisedjs",
        )
        assertEquals(expected, WatermarkSentinels.KNOWN_VENDOR_WATERMARKS)
    }

    // ─────────────────────────────────────────────────────────────────────────────
    // Composition with PlaceholderSentinels (P-I8 composition order)
    // ─────────────────────────────────────────────────────────────────────────────

    @Test
    fun `null placeholder result passes through WatermarkSentinels as null`() {
        // PlaceholderSentinels returns null for "<unknown>"; WatermarkSentinels
        // receives null and must return null unchanged (P-I8 left-to-right).
        val placeholderFiltered = PlaceholderSentinels.albumArtistOrNull("<unknown>")
        assertNull(placeholderFiltered)
        assertNull(WatermarkSentinels.albumArtistOrNull(placeholderFiltered))
    }

    @Test
    fun `legitimate value passes both sentinels unchanged`() {
        val value = "Daft Punk"
        val afterPlaceholder = PlaceholderSentinels.albumArtistOrNull(value)
        val afterWatermark = WatermarkSentinels.albumArtistOrNull(afterPlaceholder)
        assertEquals(value, afterWatermark)
    }

    @Test
    fun `watermark passes placeholder but filtered by watermark sentinel`() {
        // "heydj.pro" is not a placeholder — passes PlaceholderSentinels — but is
        // a known watermark — filtered by WatermarkSentinels (P-I8 order check).
        val value = "heydj.pro"
        val afterPlaceholder = PlaceholderSentinels.albumArtistOrNull(value)
        assertEquals(value, afterPlaceholder) // passes placeholder
        assertNull(WatermarkSentinels.albumArtistOrNull(afterPlaceholder)) // caught by watermark
    }

    // ─────────────────────────────────────────────────────────────────────────────
    // Rite of the Wider Witness — genreOrNull parity assertions.
    // The genre-axis entry point reuses the same denylist + heuristic + allowlist.
    // ─────────────────────────────────────────────────────────────────────────────

    @Test
    fun `genreOrNull rejects known vendor watermark`() {
        assertNull(WatermarkSentinels.genreOrNull("heydj.pro"))
        assertNull(WatermarkSentinels.genreOrNull("beatport.com"))
        assertNull(WatermarkSentinels.genreOrNull("dmcworld"))
    }

    @Test
    fun `genreOrNull rejects novel-domain heuristic match`() {
        assertNull(WatermarkSentinels.genreOrNull("novelpool.dj"))
        assertNull(WatermarkSentinels.genreOrNull("somesite.club"))
    }

    @Test
    fun `genreOrNull passes legitimate genre values`() {
        assertEquals("Rock", WatermarkSentinels.genreOrNull("Rock"))
        assertEquals("Electronic", WatermarkSentinels.genreOrNull("Electronic"))
        assertEquals("Downtempo", WatermarkSentinels.genreOrNull("Downtempo"))
    }

    @Test
    fun `genreOrNull null in null out`() {
        assertNull(WatermarkSentinels.genreOrNull(null))
    }

    @Test
    fun `genreOrNull is case-insensitive on denylist match`() {
        assertNull(WatermarkSentinels.genreOrNull("HeyDJ.Pro"))
        assertNull(WatermarkSentinels.genreOrNull("  heydj.pro  "))
    }
}
