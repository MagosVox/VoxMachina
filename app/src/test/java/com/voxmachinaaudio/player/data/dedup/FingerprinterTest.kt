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
import org.junit.Test

/**
 * Unit tests for [computeFingerprint].
 *
 * TA1: pure-function determinism, lowercase-trim normalization on
 *      title/artist, 30ms duration bucketing; cross-format and cross-album
 *      collisions are asserted as positive contracts. Master/remaster
 *      discrimination via duration-drift > 30ms is asserted negative.
 * TA2: after restart and re-run, the user's logical groups are identical to
 *      the previous run — two encodings of the same tag content collide; two
 *      encodings of distinct content do not. The Listener does not see a song
 *      shuffle between groups merely because the app process restarted, the
 *      device locale changed, or a tag carries inconsequential whitespace.
 *      A copy in a different genre folder surfaces in the same group even
 *      when MediaStore tags the album from the folder name. A remaster with
 *      mastering-induced duration drift remains distinct from the original.
 * TA3: pure function of the most stable tag/duration axes (Rite of Collation
 *      Gate 1 + Rite of the Loosened Collation Gates 1+2, 2026-05-10/11):
 *      tag-based fingerprint only. Extraction-derived axes (`mimeType`,
 *      `bitDepth`) and the most fragile tag axis (`album`, OEM-MediaStore-
 *      volatile on FLAC) are doctrinally excluded per `attestation.charter`
 *      and the Loosened Collation campaign §Gate Invariants I1. Format is
 *      reproducibility-load-bearing; changing it is a schema-bump-class
 *      change.
 */
class FingerprinterTest {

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
    fun `same input yields same fingerprint across calls`() {
        val s = song()
        val a = computeFingerprint(s)
        val b = computeFingerprint(s.copy())
        assertEquals(a, b)
    }

    @Test
    fun `case and surrounding whitespace are normalized`() {
        val a = computeFingerprint(song(title = "Track One", artist = "Band"))
        val b = computeFingerprint(song(title = "  TRACK ONE  ", artist = "band"))
        assertEquals(a, b)
    }

    @Test
    fun `30ms duration rounding collides nearby durations within the bucket`() {
        // 12_330 / 30 = 411, * 30 = 12_330. 12_359 same bucket.
        val a = computeFingerprint(song(durationMs = 12_330L))
        val b = computeFingerprint(song(durationMs = 12_359L))
        assertEquals(a, b)
    }

    @Test
    fun `30ms duration rounding does not collide across bucket boundaries`() {
        // 12_359 buckets to 12_330; 12_360 buckets to 12_360. Distinct.
        val a = computeFingerprint(song(durationMs = 12_359L))
        val b = computeFingerprint(song(durationMs = 12_360L))
        assertNotEquals(a, b)
    }

    @Test
    fun `differing artist breaks the fingerprint`() {
        val a = computeFingerprint(song(artist = "Band A"))
        val b = computeFingerprint(song(artist = "Band B"))
        assertNotEquals(a, b)
    }

    @Test
    fun `cross-format collisions are by-design under the loosened formula`() {
        // mimeType and bitDepth are no longer fingerprint axes. FLAC and MP3
        // transcodes of the same recording (same tags + duration) collide.
        val a = computeFingerprint(song(mimeType = "audio/flac", bitDepth = 16))
        val b = computeFingerprint(song(mimeType = "audio/mpeg", bitDepth = null))
        assertEquals(a, b)
    }

    @Test
    fun `cross-album collisions are by-design under the loosened formula`() {
        // Album is no longer a fingerprint axis. Same recording on a single
        // and on a studio compilation collide. The OEM-MediaStore parent-
        // folder-as-album case (the field-confirmed split mode 2026-05-11)
        // also collides cleanly.
        val a = computeFingerprint(song(album = "Single"))
        val b = computeFingerprint(song(album = "Studio Compilation"))
        assertEquals(a, b)
    }
}
