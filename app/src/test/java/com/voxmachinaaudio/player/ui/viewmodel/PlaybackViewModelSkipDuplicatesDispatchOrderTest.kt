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
import com.voxmachinaaudio.player.data.db.SongLogicalMembershipEntity
import com.voxmachinaaudio.player.data.dedup.DedupePromptDetector
import com.voxmachinaaudio.player.data.dedup.SkipDuplicatesPicker
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Rite of the Ordained Sequence — S5 unit tests for
 * [PlaybackViewModel.inDispatchOrder], the fix for the Skip-Duplicates persistence
 * scramble: `payload.uniqueIds + skipDupesCanonicals(...)` appended kept canonicals
 * *after* the uniques instead of restoring the caller's dispatch order.
 *
 * `inDispatchOrder` is `internal` + `@VisibleForTesting` (no feasible public-path seam:
 * [PlaybackViewModel.addSongsToPlaylistWithDedupePrompt] requires a `Context`-backed
 * [com.voxmachinaaudio.player.data.PlaylistRepository] with no test-injection point) —
 * tested directly against the real function, and against the real
 * [DedupePromptDetector] / [SkipDuplicatesPicker] production chain so the scenario
 * mirrors what the two call sites actually compute.
 */
class PlaybackViewModelSkipDuplicatesDispatchOrderTest {

    private fun song(id: Long, fileSize: Long) = Song(
        id = id,
        title = "T$id",
        artist = "A",
        album = "Alb",
        albumId = 1L,
        durationMs = 200_000L,
        uri = "content://stub/$id",
        albumArtUri = null,
        folderPath = "/m",
        dateAdded = 0L,
        bitDepth = 16,
        sampleRate = null,
        embeddedArtPath = null,
        mimeType = "audio/flac",
        isDsd = false,
        trackNumber = id.toInt(),
        discNumber = 1,
        albumArtist = null,
        mbid = null,
        fileName = "$id.flac",
        dateModified = 0L,
        fileSize = fileSize,
    )

    // ---- Direct helper behaviour --------------------------------------------------

    @Test
    fun `inDispatchOrder reorders the keep set into first-appearance order`() {
        val vm = PlaybackViewModel()
        val songIds = listOf(1L, 2L, 3L, 4L, 5L, 6L, 7L, 8L, 9L, 10L)
        // Simulates the old concatenation shape: uniques (in order, minus the duplicate
        // group's members) followed by the chosen canonical (id 9) appended at the end.
        val oldConcatenationShape = listOf(1L, 2L, 3L, 4L, 6L, 7L, 8L, 10L, 9L)

        val reordered = vm.inDispatchOrder(oldConcatenationShape, songIds)

        assertEquals(
            "kept id 9 must land at its dispatch position (index 8), not after 10",
            listOf(1L, 2L, 3L, 4L, 6L, 7L, 8L, 9L, 10L),
            reordered,
        )
        assertEquals(
            "membership (multiset) is unchanged — only order differs",
            oldConcatenationShape.toSet(),
            reordered.toSet(),
        )
        assertEquals(
            "size is unchanged — no drop, no duplication",
            oldConcatenationShape.size,
            reordered.size,
        )
    }

    @Test
    fun `inDispatchOrder preserves multiplicity on a repeated-id keep list`() {
        val vm = PlaybackViewModel()
        val songIds = listOf(5L, 1L, 5L, 2L)  // id 5 appears twice in the dispatch batch
        val keep = listOf(2L, 5L, 5L, 1L)     // keep set carries the same multiplicity

        val reordered = vm.inDispatchOrder(keep, songIds)

        // first-appearance of 5 is index 0, of 1 is index 1, of 2 is index 3 — both
        // copies of 5 sort together at the front (stable sort preserves their relative
        // order from `keep`), matching multiplicity exactly.
        assertEquals(listOf(5L, 5L, 1L, 2L), reordered)
    }

    // ---- The one decision-to-ids rule (close wave of the Rite of the Rooted Scroll) -----------------

    /**
     * TA1: Calls `idsFor` on a view model with no music repository (so the canonical picker fails safe and keeps
     *   every duplicate) for each decision over a batch whose unique ids and duplicate ids interleave; asserts
     *   AddAllAnyway returns the batch verbatim, SkipDuplicates returns the unique ids plus the duplicates back in
     *   the batch's own order (not appended after the uniques), and Cancel returns null.
     * TA2: Adding songs to a playlist, creating a playlist with songs and keeping a folder playlist's copy all send the
     *   same ids for the same answer to the duplicate prompt: "Add all" adds everything, "Skip duplicates" adds the
     *   chosen tracks in the order the listener gave them (never the last track first), and "Cancel" adds nothing.
     * TA3: Preserves `library.L1` (a) (nothing is added without the listener's consent) and Rite of the Ordained
     *   Sequence S5 (the dispatch order survives Skip Duplicates). Catches the mutation that concatenates
     *   `uniqueIds + canonicals` without `inDispatchOrder`, that sends the batch for Cancel, or that returns an empty
     *   list for AddAllAnyway.
     */
    @Test
    fun `idsFor sends the batch, the dispatch-ordered keep set, or nothing`() {
        val vm = PlaybackViewModel()
        val ids = listOf(1L, 2L, 3L, 4L, 5L)
        val payload = PlaybackViewModel.DedupePromptPayload(
            playlistName = "",
            duplicateIds = listOf(4L, 2L),
            uniqueIds = listOf(1L, 3L, 5L),
            overlapKinds = setOf(PlaybackViewModel.DedupOverlapKind.IntraBatch),
        )
        assertEquals(ids, vm.idsFor(PlaybackViewModel.DedupePromptDecision.AddAllAnyway, payload, ids, emptySet()))
        assertEquals(
            "the uniques and the kept duplicates return in the batch's own order",
            ids,
            vm.idsFor(PlaybackViewModel.DedupePromptDecision.SkipDuplicates, payload, ids, emptySet()),
        )
        assertEquals(null, vm.idsFor(PlaybackViewModel.DedupePromptDecision.Cancel, payload, ids, emptySet()))
    }

    // ---- Real production chain: DedupePromptDetector + SkipDuplicatesPicker -------

    /**
     * An album dispatched in disc/track order (ids 1..10). Tracks 5 and 9 are an
     * intra-batch duplicate pair (same logical group) — mirrors a listener adding an
     * album where two rips of one track landed in the batch. Skip Duplicates keeps the
     * higher-fileSize copy (id 9). The OLD concatenation shape
     * (`uniqueIds + skipDupesCanonicals(...)`) would append id 9 after id 10, at the very
     * end of the list — the exact scramble this gate fixes.
     */
    @Test
    fun `album dispatch with an intra-batch duplicate persists in dispatch order after Skip Duplicates`() {
        val vm = PlaybackViewModel()
        val songIds = (1L..10L).toList()
        val memberships = listOf(
            SongLogicalMembershipEntity(songId = 5L, logicalSongId = 100L),
            SongLogicalMembershipEntity(songId = 9L, logicalSongId = 100L),
        )
        val songsById = mapOf(
            5L to song(id = 5L, fileSize = 1_000L),
            9L to song(id = 9L, fileSize = 9_000L),  // higher fileSize → canonical
        )
        // Prefer the larger file as canonical, mirroring a HighestFileSize-shaped policy.
        val comparator = compareByDescending<Song> { it.fileSize ?: 0L }

        val payload = DedupePromptDetector.detect(
            playlistName = "Album",
            songIds = songIds,
            existingResolvedIds = emptySet(),
            memberships = memberships,
        )!!

        val canonicals = SkipDuplicatesPicker.pickCanonicalsToKeep(
            duplicateIds = payload.duplicateIds,
            existingResolvedIds = emptySet(),
            memberships = memberships,
            songsById = songsById,
            comparator = comparator,
        )
        assertEquals("only id 9 survives Skip Duplicates from the 5/9 group", listOf(9L), canonicals)

        val oldConcatenation = payload.uniqueIds + canonicals
        assertEquals(
            "old shape: canonical scrambled to the very end, after id 10",
            listOf(1L, 2L, 3L, 4L, 6L, 7L, 8L, 10L, 9L),
            oldConcatenation,
        )

        val keptInDispatchOrder = vm.inDispatchOrder(oldConcatenation, songIds)
        assertEquals(
            "new shape: id 9 restored to its dispatch position, before id 10",
            listOf(1L, 2L, 3L, 4L, 6L, 7L, 8L, 9L, 10L),
            keptInDispatchOrder,
        )
        assertEquals(
            "membership unchanged versus the old concatenation — only order differs",
            oldConcatenation.toSet(),
            keptInDispatchOrder.toSet(),
        )
    }
}
