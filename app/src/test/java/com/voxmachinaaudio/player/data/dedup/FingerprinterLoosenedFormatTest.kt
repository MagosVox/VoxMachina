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

package com.voxmachinaaudio.player.data.dedup

import com.voxmachinaaudio.player.data.db.SongEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Unit tests for the loosened fingerprint formula (Rite of the Loosened
 * Collation, Gates 1+2, 2026-05-10 / 2026-05-11).
 *
 * TA1: Calls `computeFingerprint(SongEntity)` and `fingerprintOf(...)` with
 *      fixtures whose `title`/`artist`/`durationMs` match but whose
 *      `mimeType`, `bitDepth`, and `album` deliberately diverge; asserts
 *      the strings are equal byte-for-byte. Asserts the three-axis output
 *      regex `^[^|]*\|[^|]*\|\d+$`. Asserts 30ms-bucket-down duration
 *      rounding (Gate 2 retighten from 100ms — wide enough for MP3/AAC
 *      frame-quantization jitter, tight enough to discriminate masters).
 *      Asserts whitespace+case normalization on the two text axes. Asserts
 *      that the `SongEntity` overload is a thin delegation to
 *      `fingerprintOf`. Asserts that durations differing by >30ms do NOT
 *      collide (master/remaster discrimination).
 * TA2: A listener who copy-pastes a track into a second folder — even when
 *      MediaStore tags `album` from the parent folder name on FLAC — sees
 *      ONE logical group on the Manage Duplicates screen. The Regent's
 *      field case 2026-05-11 ("Escape feat. Hayla (Extended Mix)" appearing
 *      in both "House" and "After Midnight" genre folders) collides. A
 *      remaster with mastering-induced duration drift of >10ms does NOT
 *      collide with the original — distinct masters remain visible.
 * TA3: Preserves Rite of the Loosened Collation §Gate Invariants I1 — the
 *      fingerprint is purely tag/duration-derived AND only on the most
 *      stable axes. Per `attestation.charter` and the campaign doc.
 */
class FingerprinterLoosenedFormatTest {

    private fun song(
        id: Long = 1L,
        title: String = "Title",
        artist: String = "Artist",
        album: String = "Album",
        durationMs: Long = 200_000L,
        mimeType: String? = "audio/flac",
        bitDepth: Int? = 16,
    ): SongEntity = SongEntity(
        id = id,
        title = title,
        artist = artist,
        album = album,
        albumId = 0L,
        durationMs = durationMs,
        uri = "content://stub/$id",
        albumArtUri = null,
        embeddedArtPath = null,
        artResolved = false,
        // Granted Tree Gate 2: SongEntity replaced folderPath with canonicalLocation.
        canonicalLocation = "/storage/x",
        dateAdded = 0L,
        bitDepth = bitDepth,
        sampleRate = 44_100,
        dateModified = 0L,
        mimeType = mimeType,
    )

    @Test
    fun `divergent mimeType and bitDepth no longer split the fingerprint`() {
        val a = computeFingerprint(song(mimeType = "audio/flac", bitDepth = 24))
        val b = computeFingerprint(song(mimeType = "audio/x-flac", bitDepth = 16))
        assertEquals(a, b)
    }

    @Test
    fun `divergent album no longer splits the fingerprint`() {
        // Field-confirmed 2026-05-11: a single FLAC copy-pasted into two
        // genre folders surfaces with album="House" and album="After Midnight"
        // on the same OEM-MediaStore (parent-folder-as-album behaviour).
        val a = computeFingerprint(song(album = "House"))
        val b = computeFingerprint(song(album = "After Midnight"))
        assertEquals(a, b)
    }

    @Test
    fun `divergent mimeType + bitDepth + album all collide under the loosened formula`() {
        val a = computeFingerprint(song(mimeType = "audio/mpeg", bitDepth = null, album = "Single"))
        val b = computeFingerprint(song(mimeType = "audio/flac", bitDepth = 24, album = "Studio Album"))
        assertEquals(a, b)
    }

    @Test
    fun `output matches the three-axis format string`() {
        val fp = computeFingerprint(song())
        val regex = Regex("""^[^|]*\|[^|]*\|\d+$""")
        assertTrue(
            "Fingerprint '$fp' must match three-axis format ${regex.pattern}",
            regex.matches(fp),
        )
    }

    @Test
    fun `30ms duration bucketing rounds down`() {
        // 200_010 / 30 = 6_667 (truncated), * 30 = 200_010. Same for 200_029.
        // (200_010..200_039) all bucket to 200_010.
        val a = computeFingerprint(song(durationMs = 200_010L))
        val b = computeFingerprint(song(durationMs = 200_029L))
        assertEquals(a, b)
        // 200_040 is the next bucket (200_040 / 30 = 6_668, * 30 = 200_040).
        val c = computeFingerprint(song(durationMs = 200_040L))
        assertNotEquals(a, c)
    }

    @Test
    fun `MP3 frame quantization (~26ms) is absorbed by the 30ms bucket`() {
        // FLAC reports 199_980 ms exact (sits on a 30ms bucket boundary); MP3
        // transcode of the same source reports 200_006 ms (one ~26ms frame of
        // priming). Both bucket to 199_980 ms (199_980/30 = 6_666; 200_006/30
        // = 6_666). Cross-format transcodes of the same source collide when
        // they land within the same 30ms bucket. (Prior fixture used 200_000 +
        // 200_026 which straddled a bucket boundary — arithmetic bug, not a
        // prod regression.)
        val flac = computeFingerprint(song(durationMs = 199_980L))
        val mp3 = computeFingerprint(song(durationMs = 200_006L))
        assertEquals(flac, mp3)
    }

    @Test
    fun `master and remaster differing by more than 30ms do not collide`() {
        // Mastering-induced edit drift: a remaster of a 200s track lands at
        // 200.060s. 60ms drift > 30ms bucket. Distinct fingerprints.
        val original = computeFingerprint(song(durationMs = 200_000L))
        val remaster = computeFingerprint(song(durationMs = 200_060L))
        assertNotEquals(original, remaster)
    }

    @Test
    fun `case and whitespace normalization survive the loosening`() {
        val a = computeFingerprint(song(title = "Track One", artist = "Band"))
        val b = computeFingerprint(song(title = "  TRACK ONE  ", artist = "band"))
        assertEquals(a, b)
    }

    @Test
    fun `helper matches entity delegation byte-for-byte`() {
        val s = song()
        val viaEntity = computeFingerprint(s)
        val viaHelper = fingerprintOf(
            title = s.title,
            artist = s.artist,
            durationMs = s.durationMs,
        )
        assertEquals(viaHelper, viaEntity)
    }

    @Test
    fun `differing title still splits the fingerprint`() {
        val a = computeFingerprint(song(title = "Track One"))
        val b = computeFingerprint(song(title = "Track Two"))
        assertNotEquals(a, b)
    }

    @Test
    fun `differing artist still splits the fingerprint`() {
        val a = computeFingerprint(song(artist = "Band A"))
        val b = computeFingerprint(song(artist = "Band B"))
        assertNotEquals(a, b)
    }
}
