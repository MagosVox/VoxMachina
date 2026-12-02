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

package com.voxmachinaaudio.player.data.db

import com.voxmachinaaudio.player.data.Song
import com.voxmachinaaudio.player.ui.util.formatLabel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * [formatKeyOf]: the Format filter key over a row's MIME and stored codec.
 *
 * A stored ALAC, FLAC or WMA Lossless codec keys the row by that codec whatever its container;
 * every other codec, and a null codec, keys by `normalizeMimeForFacet` (DSD fold kept); a null
 * MIME has no key. Every key the codec table yields resolves through a named `formatLabel` arm.
 *
 * Rite of the True Name.
 */
class FormatKeyOfTest {

    // ── The codec table ──────────────────────────────────────────────────────────────────────

    @Test
    fun `alac keys audio alac in MP4 and Matroska`() {
        assertEquals("audio/alac", formatKeyOf("audio/mp4", "alac"))
        assertEquals("audio/alac", formatKeyOf("audio/x-matroska", "alac"))
    }

    @Test
    fun `flac keys audio flac in MP4, Ogg, Matroska and native FLAC`() {
        assertEquals("audio/flac", formatKeyOf("audio/mp4", "flac"))
        assertEquals("audio/flac", formatKeyOf("audio/ogg", "flac"))
        assertEquals("audio/flac", formatKeyOf("audio/x-matroska", "flac"))
        assertEquals("audio/flac", formatKeyOf("audio/flac", "flac"))
    }

    @Test
    fun `wmalossless keys audio x-ms-wma-lossless`() {
        assertEquals("audio/x-ms-wma-lossless", formatKeyOf("audio/x-ms-wma", "wmalossless"))
    }

    @Test
    fun `codec is matched lowercase and ASCII-trimmed, as the oracle matches it`() {
        assertEquals("audio/alac", formatKeyOf("audio/mp4", " ALAC "))
        assertEquals("audio/flac", formatKeyOf("audio/ogg", "FLAC\n"))
    }

    // ── Every other codec keeps its container's key ──────────────────────────────────────────

    @Test
    fun `non-table codecs key by the MIME`() {
        assertEquals("audio/mp4", formatKeyOf("audio/mp4", "aac"))
        assertEquals("audio/ogg", formatKeyOf("audio/ogg", "vorbis"))
        assertEquals("audio/ogg", formatKeyOf("audio/ogg", "opus"))
        assertEquals("audio/opus", formatKeyOf("audio/opus", "opus"))
        assertEquals("audio/x-ms-wma", formatKeyOf("audio/x-ms-wma", "wmav2"))
        assertEquals("audio/wav", formatKeyOf("audio/wav", "pcm_s16le"))
        assertEquals("audio/mpeg", formatKeyOf("audio/mpeg", "mp3"))
    }

    @Test
    fun `null codec keys by the lowercased MIME`() {
        assertEquals("audio/mp4", formatKeyOf("audio/mp4", null))
        assertEquals("audio/mp4", formatKeyOf("Audio/MP4", null))
    }

    @Test
    fun `null MIME has no key whatever the codec`() {
        assertNull(formatKeyOf(null, null))
        assertNull(formatKeyOf(null, "alac"))
        assertNull(formatKeyOf(null, "flac"))
    }

    @Test
    fun `every DSD MIME folds to audio dsd`() {
        for (mime in SongEntity.DSD_MIME_TYPES) {
            assertEquals(mime, "audio/dsd", formatKeyOf(mime, null))
            assertEquals(mime, "audio/dsd", formatKeyOf(mime, "dsd_lsbf"))
        }
    }

    // ── I5: every table key has a named label ────────────────────────────────────────────────

    @Test
    fun `table keys resolve through named formatLabel arms`() {
        assertEquals("ALAC", formatLabel(formatKeyOf("audio/mp4", "alac")!!))
        assertEquals("FLAC", formatLabel(formatKeyOf("audio/ogg", "flac")!!))
        assertEquals("WMA Lossless", formatLabel(formatKeyOf("audio/x-ms-wma", "wmalossless")!!))
    }

    // ── Song.formatKey is computed, never stored ─────────────────────────────────────────────

    @Test
    fun `copy with a new MIME keys by the new MIME`() {
        val song = Song(
            id = 1L,
            title = "t",
            artist = "a",
            album = "b",
            albumId = 1L,
            durationMs = 1L,
            uri = "content://media/1",
            albumArtUri = null,
            folderPath = "/music",
            dateAdded = 0L,
            mimeType = "audio/mp4",
        )
        assertEquals("audio/mp4", song.formatKey)
        assertEquals("audio/flac", song.copy(mimeType = "audio/flac").formatKey)
        assertEquals("audio/alac", song.copy(codec = "alac").formatKey)
    }
}
