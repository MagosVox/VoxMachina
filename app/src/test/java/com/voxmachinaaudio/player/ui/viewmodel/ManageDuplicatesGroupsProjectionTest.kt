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
import com.voxmachinaaudio.player.data.db.SongSplitOverrideEntity
import com.voxmachinaaudio.player.data.db.UserDedupOverrideEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * TA1: [projectLogicalGroups] pure-function projection — fingerprint grouping,
 *      canonical resolution, override validation, split-member handling, ordering.
 *
 * TA2: The Manage Duplicates screen shows the correct canonical marker on the
 *      correct row at all times: after a "Prefer" tap (explicit canonical), after
 *      a "Split" tap (split member excluded from canonical pool), after an
 *      "Unsplit" tap (member re-enters the pool). A user who pins a canonical
 *      never sees that pin silently move to a different row because a split was
 *      applied to the pinned member. A user who splits all members still sees the
 *      group surface (the [Rejoin] affordance remains available). Singleton
 *      fingerprint groups are never surfaced (no phantom "duplicates").
 *
 * TA3: Load-bearing safety invariant (Rite of Collation Gate 3): an override
 *      pointing at a split member MUST be ignored; falling back to the comparator
 *      over non-split members prevents a split-marked file from being shown as
 *      canonical — a user who taps Split and Prefer in an ambiguous order sees
 *      consistent behaviour. Tests document the full canonical-resolution decision
 *      tree so a future refactor cannot regress any branch silently.
 */
class ManageDuplicatesGroupsProjectionTest {

    // Fingerprint formula matching Fingerprinter.kt / PlaybackViewModel.fingerprintFromSong
    // (Rite of the Loosened Collation, Gates 1+2, 2026-05-11):
    // "{title}|{artist}|{durationBucket30ms}"
    private fun fp(
        title: String = "Title",
        artist: String = "Artist",
        durationMs: Long = 200_000L,
    ): String {
        val bucket = (durationMs / 30L) * 30L
        return "${title.trim().lowercase()}|${artist.trim().lowercase()}|$bucket"
    }

    private fun song(
        id: Long,
        bitDepth: Int? = 16,
        dateModified: Long = id,
        fileSize: Long? = id * 1000L,
        mimeType: String = "audio/flac",
    ) = Song(
        id = id,
        title = "Title",
        artist = "Artist",
        album = "Album",
        albumId = 0L,
        durationMs = 200_000L,
        uri = "content://s/$id",
        albumArtUri = null,
        folderPath = "/m",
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
        dateModified = dateModified,
        fileSize = fileSize,
    )

    private val idAscComparator: Comparator<Song> = compareBy { it.id }

    private fun fingerprint(s: Song): String = fp(
        title = s.title,
        artist = s.artist,
        durationMs = s.durationMs,
    )

    // ---- Case 1: two copies, no overrides, no splits ----------------------------

    @Test
    fun `two physical copies no overrides no splits yields one group canonical by comparator`() {
        // TA1: single group produced; canonicalSongId is smallest id (comparator picks id 1
        //      first when all else is equal); isCanonicalExplicit is false.
        // TA2: Listener sees [CANONICAL] tag on the lower-id copy with no user action taken.
        // TA3: Comparator-over-all-members path when no override and no splits exist.
        val s1 = song(1L)
        val s2 = song(2L)
        val result = projectLogicalGroups(
            songs = listOf(s1, s2),
            overrides = emptyList(),
            splits = emptyList(),
            comparator = idAscComparator,
            fingerprintFn = ::fingerprint,
        )
        assertEquals(1, result.size)
        val row = result[0]
        assertEquals(1L, row.canonicalSongId)
        assertFalse(row.isCanonicalExplicit)
        assertTrue(row.splitMemberIds.isEmpty())
        assertEquals(listOf(s1, s2), row.members)
    }

    // ---- Case 2: two copies + override pointing at one of them -------------------

    @Test
    fun `override pointing at non-split member wins and sets isCanonicalExplicit true`() {
        // TA1: override for the group fingerprint names song 2; result has canonicalSongId=2
        //      and isCanonicalExplicit=true.
        // TA2: Listener taps "Prefer" on copy 2 → [CANONICAL] tag appears immediately on
        //      copy 2, not copy 1, without running a new Scan.
        // TA3: Explicit-override branch (rung (a) of the canonical-copy ladder).
        val s1 = song(1L)
        val s2 = song(2L)
        val groupFp = fingerprint(s1)
        val result = projectLogicalGroups(
            songs = listOf(s1, s2),
            overrides = listOf(UserDedupOverrideEntity(fingerprint = groupFp, canonicalSongId = 2L)),
            splits = emptyList(),
            comparator = idAscComparator,
            fingerprintFn = ::fingerprint,
        )
        assertEquals(1, result.size)
        assertEquals(2L, result[0].canonicalSongId)
        assertTrue(result[0].isCanonicalExplicit)
    }

    // ---- Case 3: three copies, one split-marked ----------------------------------

    @Test
    fun `three copies one split-marked — group has 3 members, canonical from non-split, split in splitMemberIds`() {
        // TA1: group surfaces with 3 members; song 3 is in splitMemberIds; canonical
        //      is chosen from {1,2} by comparator (id 1 wins); isCanonicalExplicit false.
        // TA2: Listener taps Split on copy 3 → that row gains the [SPLIT] badge;
        //      [CANONICAL] moves to id 1 (lowest non-split); Rejoin affordance present.
        // TA3: Non-split pool narrows the comparator input; split-members remain visible
        //      in the group for the Rejoin affordance.
        val s1 = song(1L)
        val s2 = song(2L)
        val s3 = song(3L)
        val result = projectLogicalGroups(
            songs = listOf(s1, s2, s3),
            overrides = emptyList(),
            splits = listOf(SongSplitOverrideEntity(songId = 3L)),
            comparator = idAscComparator,
            fingerprintFn = ::fingerprint,
        )
        assertEquals(1, result.size)
        val row = result[0]
        assertEquals(3, row.members.size)
        assertEquals(1L, row.canonicalSongId)
        assertFalse(row.isCanonicalExplicit)
        assertEquals(setOf(3L), row.splitMemberIds)
    }

    @Test
    fun `three copies one split-marked with override on non-split — override respected, isCanonicalExplicit true`() {
        // TA1: override names song 2 (non-split); canonical=2, isCanonicalExplicit=true,
        //      song 3 still in splitMemberIds.
        // TA2: Listener taps Prefer on copy 2, then splits copy 3 → [CANONICAL] stays
        //      on copy 2; [SPLIT] badge on copy 3. Correct rendering of both actions.
        // TA3: Both explicit-override and split-exclusion paths engage simultaneously.
        val s1 = song(1L)
        val s2 = song(2L)
        val s3 = song(3L)
        val groupFp = fingerprint(s1)
        val result = projectLogicalGroups(
            songs = listOf(s1, s2, s3),
            overrides = listOf(UserDedupOverrideEntity(fingerprint = groupFp, canonicalSongId = 2L)),
            splits = listOf(SongSplitOverrideEntity(songId = 3L)),
            comparator = idAscComparator,
            fingerprintFn = ::fingerprint,
        )
        assertEquals(1, result.size)
        val row = result[0]
        assertEquals(2L, row.canonicalSongId)
        assertTrue(row.isCanonicalExplicit)
        assertEquals(setOf(3L), row.splitMemberIds)
    }

    // ---- Case 4: LOAD-BEARING SAFETY INVARIANT — override targets a split member -

    @Test
    fun `override pointing at now-split member is IGNORED — fallback to comparator over non-split`() {
        // TA1: override names song 1; but song 1 is split. Override is invalidated;
        //      canonical falls back to song 2 (lowest non-split id); isCanonicalExplicit=false.
        // TA2: Listener tapped Prefer on copy 1, then tapped Split on copy 1. The
        //      [CANONICAL] tag must NOT appear on the split-marked row. It moves to
        //      copy 2. The UI never shows a split row carrying [CANONICAL].
        // TA3: Core safety invariant of projectLogicalGroups: a split member MUST NOT
        //      become canonical even if an override row names it. Without this check a
        //      UI inconsistency is inevitable — the Library resolves the split member
        //      out of its group while the Manage Duplicates screen shows it as canonical.
        val s1 = song(1L)
        val s2 = song(2L)
        val groupFp = fingerprint(s1)
        val result = projectLogicalGroups(
            songs = listOf(s1, s2),
            overrides = listOf(UserDedupOverrideEntity(fingerprint = groupFp, canonicalSongId = 1L)),
            splits = listOf(SongSplitOverrideEntity(songId = 1L)),
            comparator = idAscComparator,
            fingerprintFn = ::fingerprint,
        )
        assertEquals(1, result.size)
        val row = result[0]
        assertEquals(2L, row.canonicalSongId)
        assertFalse("isCanonicalExplicit must be false when override target is split", row.isCanonicalExplicit)
        assertEquals(setOf(1L), row.splitMemberIds)
    }

    // ---- Case 5: all members split -----------------------------------------------

    @Test
    fun `all members split — group still surfaces, canonical fallback over all, isCanonicalExplicit false`() {
        // TA1: both members split; group size=2 (still visible); canonical picked by
        //      comparator over all members (fallback path); isCanonicalExplicit=false.
        // TA2: Listener who split all copies still sees the group — the [Rejoin]
        //      affordance is always present. The [CANONICAL] marker is not shown when
        //      `isSplit` (render-layer gate); the projection value is the fallback, not
        //      the displayed result.
        // TA3: "all-split" degenerate path: nonSplit is empty so fallback fires over
        //      all members. Marker suppression is render-layer concern; projection
        //      correctness is the contract tested here.
        val s1 = song(1L)
        val s2 = song(2L)
        val result = projectLogicalGroups(
            songs = listOf(s1, s2),
            overrides = emptyList(),
            splits = listOf(
                SongSplitOverrideEntity(songId = 1L),
                SongSplitOverrideEntity(songId = 2L),
            ),
            comparator = idAscComparator,
            fingerprintFn = ::fingerprint,
        )
        assertEquals(1, result.size)
        val row = result[0]
        assertEquals(2, row.members.size)
        assertEquals(setOf(1L, 2L), row.splitMemberIds)
        assertFalse(row.isCanonicalExplicit)
        // Canonical must be one of the two members (fallback over all).
        assertTrue(row.canonicalSongId == 1L || row.canonicalSongId == 2L)
    }

    // ---- Case 6: singleton fingerprint group filtered out ------------------------

    @Test
    fun `singleton fingerprint group is filtered out — not surfaced as a duplicate`() {
        // TA1: a fingerprint bucket with only one physical member produces no row.
        // TA2: A song that has no duplicate is never shown on the Manage Duplicates
        //      screen. The user never sees a "group" with one entry.
        // TA3: size>1 predicate. Without it every song would appear as its own group.
        val s1 = song(1L)
        // Differentiate `sAlone` on `title` — under the loosened formula
        // (Rite of the Loosened Collation Gates 1+2, 2026-05-11), neither
        // `mimeType` nor `album` is a fingerprint axis. Title and artist are
        // the remaining tag axes.
        val sAlone = song(99L).copy(title = "DifferentTitle")
        val result = projectLogicalGroups(
            songs = listOf(s1, s1.copy(id = 2L), sAlone),
            overrides = emptyList(),
            splits = emptyList(),
            comparator = idAscComparator,
            fingerprintFn = ::fingerprint,
        )
        // Only the {s1, copy(2L)} group surfaces; sAlone is singleton.
        assertEquals(1, result.size)
        assertTrue(result[0].members.none { it.id == 99L })
    }

    // ---- Case 7: multiple groups ordered by min member id -----------------------

    @Test
    fun `multiple groups are ordered by members minOf id ascending`() {
        // TA1: two groups; the group whose lowest id is 10 sorts after the group
        //      whose lowest id is 1.
        // TA2: The Manage Duplicates screen's group order is stable and deterministic
        //      across re-launches. The first group in the list is always the one
        //      carrying the oldest library entry (lowest songId).
        // TA3: sortedBy minOf-id invariant declared in the ViewModel KDoc; tests
        //      that the extracted function honours the same contract.
        val groupA1 = song(10L)
        val groupA2 = song(11L)
        // Differentiate group B on `title` — `album` is no longer a
        // fingerprint axis under Loosened Collation Gate 2.
        val groupB1 = song(1L).copy(title = "TitleB")
        val groupB2 = song(2L).copy(title = "TitleB")
        val result = projectLogicalGroups(
            songs = listOf(groupA1, groupA2, groupB1, groupB2),
            overrides = emptyList(),
            splits = emptyList(),
            comparator = idAscComparator,
            fingerprintFn = ::fingerprint,
        )
        assertEquals(2, result.size)
        // Group B (min id=1) must appear before group A (min id=10).
        assertEquals(1L, result[0].members.minOf { it.id })
        assertEquals(10L, result[1].members.minOf { it.id })
    }

    // ---- Case 8: members within a group ordered by songId stably ---------------

    @Test
    fun `members within a group are ordered by songId ascending regardless of canonical`() {
        // TA1: songs inserted in reverse-id order; result members list is id-ascending.
        //      canonical is song 3 (via override) but song 1 is still first in members.
        // TA2: The Manage Duplicates screen row order does not jump around when the
        //      user taps Prefer — only the [CANONICAL] badge moves; the row positions
        //      remain stable.
        // TA3: Stable songId ordering; canonical position is badge-only, not positional.
        val s3 = song(3L)
        val s1 = song(1L)
        val s2 = song(2L)
        val groupFp = fingerprint(s1)
        val result = projectLogicalGroups(
            songs = listOf(s3, s1, s2),
            overrides = listOf(UserDedupOverrideEntity(fingerprint = groupFp, canonicalSongId = 3L)),
            splits = emptyList(),
            comparator = idAscComparator,
            fingerprintFn = ::fingerprint,
        )
        assertEquals(1, result.size)
        val row = result[0]
        assertEquals(listOf(1L, 2L, 3L), row.members.map { it.id })
        assertEquals(3L, row.canonicalSongId)
    }

    // ---- Case 9: empty input ---------------------------------------------------

    @Test
    fun `empty song list produces empty output`() {
        // TA1: projectLogicalGroups with zero songs returns an empty list, no exceptions.
        // TA2: A library with no files shows no groups on the Manage Duplicates screen.
        // TA3: Boundary / empty-input safety; no NPE or index-out-of-bounds.
        val result = projectLogicalGroups(
            songs = emptyList(),
            overrides = emptyList(),
            splits = emptyList(),
            comparator = idAscComparator,
            fingerprintFn = ::fingerprint,
        )
        assertTrue(result.isEmpty())
    }
}
