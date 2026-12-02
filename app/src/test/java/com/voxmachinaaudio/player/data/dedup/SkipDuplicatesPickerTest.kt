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

import com.voxmachinaaudio.player.data.Song
import com.voxmachinaaudio.player.data.db.SongLogicalMembershipEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Unit tests for [SkipDuplicatesPicker].
 *
 * **TA1** — Pure-function correctness of the "Skip Duplicates" branch:
 *  - existing-entry duplicate groups are dropped entirely (NOT kept-as-canonical)
 *  - intra-batch-only duplicate groups keep exactly one canonical
 *  - songs without membership are preserved defensively
 *  - empty input is identity
 *
 * **TA2** — A Listener who taps **Skip Duplicates** never sees a duplicate
 * shipped beside an existing playlist entry. Earlier implementation kept
 * one canonical per group regardless of origin, so existing-entry duplicate
 * groups still landed a candidate beside the existing entry — defeating
 * the purpose of the prompt. After the fix, the prompt's promise holds:
 * skipping really does skip.
 *
 * **TA3** — Group-level origin classification structurally enforced:
 * groups represented in the target playlist via `existingResolvedIds`
 * are excluded before any canonical selection, so the canonical-copy
 * comparator can never pick a candidate that would duplicate an existing
 * entry.
 *
 * Rite of Collation — Gate 3 fold-pass (Regent P1 2026-04-30 regression).
 */
class SkipDuplicatesPickerTest {

    private fun song(
        id: Long,
        bitDepth: Int? = 16,
        dateAdded: Long = 100L,
        fileSize: Long? = 1_000_000L,
    ): Song = Song(
        id = id,
        title = "T",
        artist = "A",
        album = "Alb",
        albumId = 0L,
        durationMs = 200_000L,
        uri = "content://stub/$id",
        albumArtUri = null,
        folderPath = "/m",
        dateAdded = dateAdded,
        bitDepth = bitDepth,
        sampleRate = null,
        embeddedArtPath = null,
        mimeType = "audio/flac",
        isDsd = false,
        trackNumber = 1,
        discNumber = 1,
        albumArtist = null,
        mbid = null,
        fileName = "$id.flac",
        fileSize = fileSize,
    )

    /** Highest bitDepth wins; ties broken by lowest id. */
    private val byBitDepthDesc: Comparator<Song> =
        compareByDescending<Song> { it.bitDepth ?: Int.MIN_VALUE }.thenBy { it.id }

    @Test
    fun `existing-entry duplicate group is dropped entirely`() {
        // Existing playlist contains song 99, which is in group 10.
        // Candidate songs 1 and 2 are also in group 10 (existing-entry overlap).
        val memberships = listOf(
            SongLogicalMembershipEntity(songId = 99L, logicalSongId = 10L),
            SongLogicalMembershipEntity(songId = 1L, logicalSongId = 10L),
            SongLogicalMembershipEntity(songId = 2L, logicalSongId = 10L),
        )
        val keep = SkipDuplicatesPicker.pickCanonicalsToKeep(
            duplicateIds = listOf(1L, 2L),
            existingResolvedIds = setOf(99L),
            memberships = memberships,
            songsById = mapOf(1L to song(1, bitDepth = 16), 2L to song(2, bitDepth = 24), 99L to song(99)),
            comparator = byBitDepthDesc,
        )
        assertTrue(
            "Existing-entry group must be skipped entirely; earlier impl kept one canonical and shipped a duplicate beside song 99.",
            keep.isEmpty(),
        )
    }

    @Test
    fun `intra-batch-only duplicate group keeps one canonical`() {
        // No existing entries. Candidates 1 and 2 share group 10 (intra-batch).
        val memberships = listOf(
            SongLogicalMembershipEntity(songId = 1L, logicalSongId = 10L),
            SongLogicalMembershipEntity(songId = 2L, logicalSongId = 10L),
        )
        val keep = SkipDuplicatesPicker.pickCanonicalsToKeep(
            duplicateIds = listOf(1L, 2L),
            existingResolvedIds = emptySet(),
            memberships = memberships,
            songsById = mapOf(1L to song(1, bitDepth = 16), 2L to song(2, bitDepth = 24)),
            comparator = byBitDepthDesc,
        )
        // Comparator picks song 2 (higher bitDepth) as canonical.
        assertEquals(listOf(2L), keep)
    }

    @Test
    fun `mixed origins — existing group dropped, intra-batch group keeps one`() {
        // Group 10: existing entry 99 + candidates 1, 2 → existing-entry → drop both.
        // Group 20: candidates 3, 4 only (intra-batch) → keep one canonical.
        val memberships = listOf(
            SongLogicalMembershipEntity(songId = 99L, logicalSongId = 10L),
            SongLogicalMembershipEntity(songId = 1L, logicalSongId = 10L),
            SongLogicalMembershipEntity(songId = 2L, logicalSongId = 10L),
            SongLogicalMembershipEntity(songId = 3L, logicalSongId = 20L),
            SongLogicalMembershipEntity(songId = 4L, logicalSongId = 20L),
        )
        val keep = SkipDuplicatesPicker.pickCanonicalsToKeep(
            duplicateIds = listOf(1L, 2L, 3L, 4L),
            existingResolvedIds = setOf(99L),
            memberships = memberships,
            songsById = mapOf(
                1L to song(1, bitDepth = 16),
                2L to song(2, bitDepth = 24),
                3L to song(3, bitDepth = 16),
                4L to song(4, bitDepth = 24),
                99L to song(99),
            ),
            comparator = byBitDepthDesc,
        )
        // Only group 20's canonical (song 4) survives.
        assertEquals(listOf(4L), keep)
    }

    @Test
    fun `songs without membership are preserved defensively`() {
        // Song 7 has no membership row. Even classified as duplicate
        // (defensive) it should be preserved — we never silently lose
        // songs the picker can't reason about.
        val memberships = emptyList<SongLogicalMembershipEntity>()
        val keep = SkipDuplicatesPicker.pickCanonicalsToKeep(
            duplicateIds = listOf(7L),
            existingResolvedIds = emptySet(),
            memberships = memberships,
            songsById = mapOf(7L to song(7)),
            comparator = byBitDepthDesc,
        )
        assertEquals(listOf(7L), keep)
    }

    @Test
    fun `empty input is identity`() {
        val keep = SkipDuplicatesPicker.pickCanonicalsToKeep(
            duplicateIds = emptyList(),
            existingResolvedIds = setOf(99L),
            memberships = emptyList(),
            songsById = emptyMap(),
            comparator = byBitDepthDesc,
        )
        assertTrue(keep.isEmpty())
    }
}
