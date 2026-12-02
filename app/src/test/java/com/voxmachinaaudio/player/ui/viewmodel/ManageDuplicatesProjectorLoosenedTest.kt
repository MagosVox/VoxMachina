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

package com.voxmachinaaudio.player.ui.viewmodel

import com.voxmachinaaudio.player.data.Song
import com.voxmachinaaudio.player.data.dedup.fingerprintOf
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Behavioural pin for the Rite of the Loosened Collation: the copy-paste
 * duplicate scenario at the projector boundary.
 *
 * TA1: Calls `projectLogicalGroups(...)` with two `Song` fixtures sharing
 *      identical title/artist/album/durationMs but divergent `mimeType` +
 *      `bitDepth` (the field-confirmed copy-paste async-ingest projection).
 *      The local `fingerprint(s)` helper delegates to `fingerprintOf` —
 *      same code path the production projector takes via
 *      `PlaybackViewModel.fingerprintFromSong`. Asserts the result contains
 *      exactly one row, that row's `members` list has size 2, and that both
 *      song ids are present. Pre-rite expectation would be zero rows
 *      (`size > 1` filter rejects the two singletons).
 * TA2: A listener who copy-pasted a track into a second folder sees the
 *      pair as ONE entry on the Manage Duplicates screen and can resolve
 *      it (delete one copy, choose canonical, etc.). Pre-rite the pair was
 *      invisible — both rows in the library list, neither in Manage
 *      Duplicates. This is the user-facing symptom the Regent reported
 *      2026-05-10 ("4 detected, 8 actually present").
 * TA3: Preserves Rite of the Loosened Collation §Gate Invariants I1 at the
 *      projector layer. The grouping decision must use only tag/duration
 *      axes; the projector receives its `fingerprintFn` from production
 *      code that delegates to `Fingerprinter.fingerprintOf`. Per
 *      `attestation.charter` and the campaign doc at
 *      `memory/proposed/campaign_rite_of_the_loosened_collation.md` §G1.4.
 */
class ManageDuplicatesProjectorLoosenedTest {

    private val idAscComparator: Comparator<Song> = compareBy { it.id }

    private fun song(
        id: Long,
        mimeType: String,
        bitDepth: Int?,
    ): Song = Song(
        id = id,
        title = "Track One",
        artist = "Some Band",
        album = "Some Album",
        albumId = 7L,
        durationMs = 200_000L,
        uri = "content://media/external/audio/media/$id",
        albumArtUri = null,
        folderPath = "/storage/emulated/0/Music",
        dateAdded = id,
        bitDepth = bitDepth,
        sampleRate = null,
        embeddedArtPath = null,
        mimeType = mimeType,
        isDsd = false,
        trackNumber = 1,
        discNumber = 1,
        albumArtist = null,
        mbid = null,
        fileName = "$id.flac",
        dateModified = id,
        fileSize = 1_000_000L,
    )

    private fun fingerprint(s: Song): String = fingerprintOf(
        title = s.title,
        artist = s.artist,
        durationMs = s.durationMs,
    )

    @Test
    fun `copy-paste pair with divergent mime+bitDepth surfaces as one group of two`() {
        // Field-confirmed scenario: same logical content, async-divergent
        // extraction-derived fields.
        val a = song(id = 1L, mimeType = "audio/flac", bitDepth = 24)
        val b = song(id = 2L, mimeType = "audio/x-flac", bitDepth = null)

        val result = projectLogicalGroups(
            songs = listOf(a, b),
            overrides = emptyList(),
            splits = emptyList(),
            comparator = idAscComparator,
            fingerprintFn = ::fingerprint,
        )

        // Pre-rite expectation would be zero rows (two singletons filtered).
        // Post-rite: one group of 2.
        assertEquals("Loosened formula must surface the copy-paste pair", 1, result.size)
        val row = result[0]
        assertEquals(2, row.members.size)
        assertTrue(row.members.any { it.id == 1L })
        assertTrue(row.members.any { it.id == 2L })
    }
}
