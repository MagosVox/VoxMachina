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

package com.voxmachinaaudio.player.audio.scrobble

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Unit pins for [ScrobbleMetadata.fromDidl] — SNC Resurrection II Gate 5 build
 * item 3 (scrobble unwall for network tracks, Regent ruling 2026-08-24).
 *
 * Invariants under test:
 * - DIDL-complete input → populated metadata (artist/title/album/duration)
 * - Null or blank artist/title → null (honestly non-scrobbleable; no placeholder)
 * - Duration-absent (null or non-positive) → durationMs = 0L, which
 *   [ScrobbleThresholdTracker] handles with the fixed 4-minute arm
 * - albumArtist / trackNumber / mbid always null — DIDL-Lite as parsed carries
 *   none of them, and no decoded-tag surface exists at request time
 */
class ScrobbleMetadataFromDidlTest {

    // ---- DIDL-complete ----

    @Test
    fun `fromDidl with complete DIDL fields maps all carried fields`() {
        val meta = ScrobbleMetadata.fromDidl(
            title = "Aria in D Minor",
            artist = "Johann Sebastian Bach",
            album = "Goldberg Variations",
            durationMs = 240_000L,
        )

        assertNotNull(meta)
        assertEquals("Johann Sebastian Bach", meta!!.artist)
        assertEquals("Aria in D Minor", meta.trackTitle)
        assertEquals("Goldberg Variations", meta.album)
        assertEquals(240_000L, meta.durationMs)
    }

    @Test
    fun `fromDidl trims whitespace from artist and title`() {
        val meta = ScrobbleMetadata.fromDidl(
            title = "  Title  ",
            artist = " Artist ",
            album = null,
            durationMs = 1_000L,
        )

        assertNotNull(meta)
        assertEquals("Artist", meta!!.artist)
        assertEquals("Title", meta.trackTitle)
    }

    // ---- mandatory-field admission (DIDL-sparse) ----

    @Test
    fun `fromDidl returns null when DIDL artist is absent`() {
        assertNull(ScrobbleMetadata.fromDidl(title = "T", artist = null, album = null, durationMs = 1L))
    }

    @Test
    fun `fromDidl returns null when DIDL artist is blank`() {
        assertNull(ScrobbleMetadata.fromDidl(title = "T", artist = "   ", album = null, durationMs = 1L))
    }

    @Test
    fun `fromDidl returns null when title is null`() {
        assertNull(ScrobbleMetadata.fromDidl(title = null, artist = "A", album = null, durationMs = 1L))
    }

    @Test
    fun `fromDidl returns null when title is blank`() {
        assertNull(ScrobbleMetadata.fromDidl(title = "  ", artist = "A", album = null, durationMs = 1L))
    }

    // ---- optional fields ----

    @Test
    fun `fromDidl with absent album produces null album`() {
        val meta = ScrobbleMetadata.fromDidl(title = "T", artist = "A", album = null, durationMs = 1L)
        assertNotNull(meta)
        assertNull(meta!!.album)
    }

    @Test
    fun `fromDidl with blank album produces null album`() {
        val meta = ScrobbleMetadata.fromDidl(title = "T", artist = "A", album = "  ", durationMs = 1L)
        assertNotNull(meta)
        assertNull(meta!!.album)
    }

    @Test
    fun `fromDidl never carries albumArtist trackNumber or mbid`() {
        val meta = ScrobbleMetadata.fromDidl(
            title = "T",
            artist = "A",
            album = "Al",
            durationMs = 100_000L,
        )

        assertNotNull(meta)
        assertNull("DIDL carries no albumArtist", meta!!.albumArtist)
        assertNull("DIDL carries no trackNumber", meta.trackNumber)
        assertNull("mbid stays null — no decoded-tag surface at request time", meta.mbid)
    }

    // ---- duration-absent handling ----

    @Test
    fun `fromDidl with null duration produces 0 and tracker falls to the 4-minute arm`() {
        val meta = ScrobbleMetadata.fromDidl(title = "T", artist = "A", album = null, durationMs = null)

        assertNotNull(meta)
        assertEquals(0L, meta!!.durationMs)
        // The honest downstream contract: durationMs <= 0 → only the fixed
        // 4-minute arm applies (Last.fm standard for unknown duration).
        val tracker = ScrobbleThresholdTracker(durationMs = meta.durationMs, onThresholdReached = {})
        assertEquals(240_000L, tracker.thresholdMs)
    }

    @Test
    fun `fromDidl with non-positive duration produces 0`() {
        val meta = ScrobbleMetadata.fromDidl(title = "T", artist = "A", album = null, durationMs = -5L)
        assertNotNull(meta)
        assertEquals(0L, meta!!.durationMs)
    }

    @Test
    fun `fromDidl with present duration arms the half-duration threshold`() {
        val meta = ScrobbleMetadata.fromDidl(title = "T", artist = "A", album = null, durationMs = 120_000L)

        assertNotNull(meta)
        val tracker = ScrobbleThresholdTracker(durationMs = meta!!.durationMs, onThresholdReached = {})
        assertEquals(60_000L, tracker.thresholdMs)
    }
}
