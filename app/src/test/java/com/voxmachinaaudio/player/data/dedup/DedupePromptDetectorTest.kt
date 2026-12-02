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

import com.voxmachinaaudio.player.data.db.SongLogicalMembershipEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * **TA1** — `DedupePromptDetector.detect(...)` returns null when there is
 * no overlap, and a non-null Payload (with the correct `overlapKinds`)
 * when EITHER an existing-entry overlap OR an intra-batch overlap is
 * present, including when the target playlist is empty.
 *
 * **TA2** — A user is never silently prevented from adding a duplicate
 * (always prompted, default Cancel) AND never silently committed against
 * their will. Critically, a user **creating a brand-new playlist** with
 * a multi-song selection where the selection itself contains duplicates
 * of the same logical song sees the prompt — the new playlist cannot
 * be born with duplicates without explicit consent (Forge World P1 v5
 * 2026-04-30 — `createPlaylistAndAddSongs` was wrong to skip the prompt
 * on empty target).
 *
 * **TA3** — Explicit-consent invariant on the playlist persistence layer
 * (library.L1 (a)); intra-batch + existing-entry dual-source overlap
 * detection.
 *
 * Rite of Collation — Gate 3 (scope item 7). Tests #2 and #3 of the
 * v8 doc Gate 3 test list collapsed into one class because both
 * exercise the same pure-helper detection function.
 */
class DedupePromptDetectorTest {

    private fun mem(songId: Long, groupId: Long) =
        SongLogicalMembershipEntity(songId = songId, logicalSongId = groupId)

    @Test
    fun `no overlap — returns null silent persist`() {
        val payload = DedupePromptDetector.detect(
            playlistName = "P",
            songIds = listOf(1L, 2L, 3L),
            existingResolvedIds = emptySet(),
            memberships = listOf(mem(1, 100), mem(2, 200), mem(3, 300)),
        )
        assertNull(payload)
    }

    @Test
    fun `existing-entry overlap — fires prompt`() {
        // Playlist already contains songId 1 (group 100); candidate songId 2 is in same group.
        val payload = DedupePromptDetector.detect(
            playlistName = "Foo",
            songIds = listOf(2L, 3L),
            existingResolvedIds = setOf(1L),
            memberships = listOf(mem(1, 100), mem(2, 100), mem(3, 200)),
        )
        assertNotNull(payload)
        assertTrue(DedupePromptDetector.OverlapKind.ExistingEntry in payload!!.overlapKinds)
        assertEquals(listOf(2L), payload.duplicateIds)
        assertEquals(listOf(3L), payload.uniqueIds)
    }

    /**
     * **Gate 3 v8 test #3** — `createPlaylistAndAddSongs` flows through
     * `addSongsToPlaylistWithDedupePrompt`; intra-batch overlap fires the
     * prompt **even when target is brand-new and empty**.
     */
    @Test
    fun `intra-batch overlap on brand-new playlist — fires prompt regardless of target emptiness`() {
        val payload = DedupePromptDetector.detect(
            playlistName = "BrandNew",
            songIds = listOf(1L, 2L, 3L),                     // 1 and 2 share group 100
            existingResolvedIds = emptySet(),                 // brand-new playlist
            memberships = listOf(mem(1, 100), mem(2, 100), mem(3, 200)),
        )
        assertNotNull(payload)
        assertTrue(DedupePromptDetector.OverlapKind.IntraBatch in payload!!.overlapKinds)
        // 1 and 2 are duplicates of each other.
        assertEquals(setOf(1L, 2L), payload.duplicateIds.toSet())
        assertEquals(listOf(3L), payload.uniqueIds)
    }

    @Test
    fun `both overlap kinds fire when applicable`() {
        // Existing entry 9 in group 200; candidate 2 also in group 200 → ExistingEntry.
        // Candidates 1 and 4 also share group 100 with each other → IntraBatch.
        val payload = DedupePromptDetector.detect(
            playlistName = "Both",
            songIds = listOf(1L, 4L, 2L, 5L),
            existingResolvedIds = setOf(9L),
            memberships = listOf(mem(1, 100), mem(4, 100), mem(2, 200), mem(9, 200), mem(5, 300)),
        )
        assertNotNull(payload)
        assertEquals(
            setOf(
                DedupePromptDetector.OverlapKind.IntraBatch,
                DedupePromptDetector.OverlapKind.ExistingEntry,
            ),
            payload!!.overlapKinds,
        )
        assertEquals(setOf(1L, 4L, 2L), payload.duplicateIds.toSet())
        assertEquals(listOf(5L), payload.uniqueIds)
    }

    /**
     * Cancel decision is the system default — codified in the
     * `DedupePromptDecision` enum and the `DedupePromptDialog` dismiss
     * handler. The detector never decides; it only surfaces overlap.
     * This test asserts the no-overlap fast path so Cancel is never
     * reached without a prompt firing first.
     */
    @Test
    fun `Cancel default path — non-overlap case bypasses the prompt entirely`() {
        // Empty memberships — even a duplicate songId in the batch can't trigger overlap
        // because no group exists. The caller falls through to direct addSongs.
        val payload = DedupePromptDetector.detect(
            playlistName = "P",
            songIds = listOf(42L, 42L),
            existingResolvedIds = emptySet(),
            memberships = emptyList(),
        )
        assertNull(payload)
    }
}
