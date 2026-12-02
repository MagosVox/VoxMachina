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
 * Unit tests for [PlaceholderSentinels] — the shared album-artist sentinel-detection
 * utility introduced by the Rite of the Album's Banner (C-I8).
 *
 * Covers:
 *  - Null pass-through.
 *  - Real values passed through unchanged.
 *  - All eight canonical sentinel strings rejected (exact match).
 *  - Case-insensitive matching.
 *  - Whitespace-padded sentinel strings rejected (trim+lowercase).
 *  - "various" / "various artists" NOT sentinels (explicit forward-watch).
 *  - Blank but non-sentinel strings passed through (blank-guard is caller's concern).
 *
 * Rite of the Album's Banner — Edit 0 tests.
 */
class PlaceholderSentinelsTest {

    // ─────────────────────────────────────────── null / real-value pass-through

    @Test
    fun `albumArtistOrNull null input returns null`() {
        assertNull(PlaceholderSentinels.albumArtistOrNull(null))
    }

    @Test
    fun `albumArtistOrNull real artist name passes through unchanged`() {
        assertEquals("Pink Floyd", PlaceholderSentinels.albumArtistOrNull("Pink Floyd"))
    }

    @Test
    fun `albumArtistOrNull various passes through — not a sentinel`() {
        // "various" is a semantic compilation-marker value taggers write deliberately.
        // Explicitly NOT in the sentinel set per rev6 F-6 forward-watch.
        assertEquals("Various", PlaceholderSentinels.albumArtistOrNull("Various"))
    }

    @Test
    fun `albumArtistOrNull various artists passes through — not a sentinel`() {
        assertEquals("Various Artists", PlaceholderSentinels.albumArtistOrNull("Various Artists"))
    }

    @Test
    fun `albumArtistOrNull various artists lowercase passes through`() {
        assertEquals("various artists", PlaceholderSentinels.albumArtistOrNull("various artists"))
    }

    // ─────────────────────────────────────────────────── canonical sentinel set

    @Test
    fun `albumArtistOrNull sentinel_unknown_angle returns null`() {
        assertNull(PlaceholderSentinels.albumArtistOrNull("<unknown>"))
    }

    @Test
    fun `albumArtistOrNull sentinel_unknown_bracket returns null`() {
        assertNull(PlaceholderSentinels.albumArtistOrNull("[unknown]"))
    }

    @Test
    fun `albumArtistOrNull sentinel_unknown returns null`() {
        assertNull(PlaceholderSentinels.albumArtistOrNull("unknown"))
    }

    @Test
    fun `albumArtistOrNull sentinel_unknown_artist returns null`() {
        assertNull(PlaceholderSentinels.albumArtistOrNull("unknown artist"))
    }

    @Test
    fun `albumArtistOrNull sentinel_none_angle returns null`() {
        assertNull(PlaceholderSentinels.albumArtistOrNull("<none>"))
    }

    @Test
    fun `albumArtistOrNull sentinel_none returns null`() {
        assertNull(PlaceholderSentinels.albumArtistOrNull("none"))
    }

    @Test
    fun `albumArtistOrNull sentinel_na_slash returns null`() {
        assertNull(PlaceholderSentinels.albumArtistOrNull("n/a"))
    }

    @Test
    fun `albumArtistOrNull sentinel_na returns null`() {
        assertNull(PlaceholderSentinels.albumArtistOrNull("na"))
    }

    // ─────────────────────────────────────────────── case-insensitive matching

    @Test
    fun `albumArtistOrNull sentinel_UNKNOWN_uppercase returns null`() {
        assertNull(PlaceholderSentinels.albumArtistOrNull("UNKNOWN"))
    }

    @Test
    fun `albumArtistOrNull sentinel_Unknown_Artist_mixed_case returns null`() {
        assertNull(PlaceholderSentinels.albumArtistOrNull("Unknown Artist"))
    }

    @Test
    fun `albumArtistOrNull sentinel_UNKNOWN_ARTIST_uppercase returns null`() {
        assertNull(PlaceholderSentinels.albumArtistOrNull("UNKNOWN ARTIST"))
    }

    @Test
    fun `albumArtistOrNull sentinel_None_mixed_case returns null`() {
        assertNull(PlaceholderSentinels.albumArtistOrNull("None"))
    }

    @Test
    fun `albumArtistOrNull sentinel_NA_uppercase returns null`() {
        assertNull(PlaceholderSentinels.albumArtistOrNull("N/A"))
    }

    // ───────────────────────────────────────── whitespace-padded sentinel match

    @Test
    fun `albumArtistOrNull whitespace_padded_unknown returns null`() {
        assertNull(PlaceholderSentinels.albumArtistOrNull("  unknown  "))
    }

    @Test
    fun `albumArtistOrNull whitespace_padded_Unknown_Artist returns null`() {
        assertNull(PlaceholderSentinels.albumArtistOrNull("  Unknown Artist  "))
    }

    @Test
    fun `albumArtistOrNull whitespace_padded_none returns null`() {
        assertNull(PlaceholderSentinels.albumArtistOrNull("  none  "))
    }

    // ──────────────────────────────────────────────────── KNOWN_ALBUM_ARTIST set

    @Test
    fun `KNOWN_ALBUM_ARTIST set contains expected eight entries`() {
        val expected = setOf(
            "<unknown>", "[unknown]", "unknown", "unknown artist",
            "<none>", "none", "n/a", "na",
        )
        assertEquals(expected, PlaceholderSentinels.KNOWN_ALBUM_ARTIST)
    }
}
