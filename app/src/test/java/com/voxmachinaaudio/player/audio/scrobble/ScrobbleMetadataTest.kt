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

import com.voxmachinaaudio.player.data.Song
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Unit tests for [ScrobbleMetadata.fromSong] factory.
 *
 * Invariants under test:
 * - Non-blank artist + title → populated ScrobbleMetadata
 * - Blank or whitespace-only artist or title → null (session non-scrobbleable)
 * - Blank/null optional fields → null in output
 * - mbid is always null in this campaign
 * - durationMs passes through unchanged
 *
 * Rite of Attestation — Gate A.1.
 */
class ScrobbleMetadataTest {

    // ---- Helpers ----

    private fun testSong(
        artist: String = "Test Artist",
        title: String = "Test Title",
        album: String = "Test Album",
        albumArtist: String? = "Test Album Artist",
        durationMs: Long = 240_000L,
        trackNumber: Int? = 3,
        mbid: String? = null,
    ) = Song(
        id = 1L,
        title = title,
        artist = artist,
        album = album,
        albumId = 10L,
        durationMs = durationMs,
        uri = "content://media/1",
        albumArtUri = null,
        folderPath = "/music",
        dateAdded = 0L,
        albumArtist = albumArtist,
        mbid = mbid,
        trackNumber = trackNumber,
    )

    // ---- fromSong — happy path ----

    @Test
    fun `fromSong with fully populated song maps all fields correctly`() {
        val song = testSong()
        val meta = ScrobbleMetadata.fromSong(song)

        assertNotNull(meta)
        assertEquals("Test Artist", meta!!.artist)
        assertEquals("Test Title", meta.trackTitle)
        assertEquals("Test Album", meta.album)
        assertEquals("Test Album Artist", meta.albumArtist)
        assertEquals(240_000L, meta.durationMs)
        assertEquals(3, meta.trackNumber)
    }

    @Test
    fun `fromSong trims whitespace from artist and title`() {
        val song = testSong(artist = "  Artist  ", title = " Title ")
        val meta = ScrobbleMetadata.fromSong(song)

        assertNotNull(meta)
        assertEquals("Artist", meta!!.artist)
        assertEquals("Title", meta.trackTitle)
    }

    // ---- fromSong — mandatory field gates ----

    @Test
    fun `fromSong returns null when artist is blank`() {
        val meta = ScrobbleMetadata.fromSong(testSong(artist = ""))
        assertNull(meta)
    }

    @Test
    fun `fromSong returns null when artist is whitespace only`() {
        val meta = ScrobbleMetadata.fromSong(testSong(artist = "   "))
        assertNull(meta)
    }

    @Test
    fun `fromSong returns null when title is blank`() {
        val meta = ScrobbleMetadata.fromSong(testSong(title = ""))
        assertNull(meta)
    }

    @Test
    fun `fromSong returns null when title is whitespace only`() {
        val meta = ScrobbleMetadata.fromSong(testSong(title = "  "))
        assertNull(meta)
    }

    // ---- fromSong — optional field handling ----

    @Test
    fun `fromSong with null albumArtist produces null albumArtist in output`() {
        val meta = ScrobbleMetadata.fromSong(testSong(albumArtist = null))

        assertNotNull(meta)
        assertNull(meta!!.albumArtist)
    }

    @Test
    fun `fromSong with blank albumArtist produces null albumArtist in output`() {
        val meta = ScrobbleMetadata.fromSong(testSong(albumArtist = ""))

        assertNotNull(meta)
        assertNull(meta!!.albumArtist)
    }

    @Test
    fun `fromSong with blank album produces null album in output`() {
        val meta = ScrobbleMetadata.fromSong(testSong(album = ""))

        assertNotNull(meta)
        assertNull(meta!!.album)
    }

    @Test
    fun `fromSong with null trackNumber produces null trackNumber in output`() {
        val meta = ScrobbleMetadata.fromSong(testSong(trackNumber = null))

        assertNotNull(meta)
        assertNull(meta!!.trackNumber)
    }

    @Test
    fun `fromSong mbid is always null regardless of Song mbid field`() {
        // mbid is not populated this campaign — field reserved for future enrichment
        val meta = ScrobbleMetadata.fromSong(testSong())

        assertNotNull(meta)
        assertNull(meta!!.mbid)
    }

    @Test
    fun `fromSong durationMs is passed through unchanged`() {
        val meta = ScrobbleMetadata.fromSong(testSong(durationMs = 187_500L))

        assertNotNull(meta)
        assertEquals(187_500L, meta!!.durationMs)
    }
}
