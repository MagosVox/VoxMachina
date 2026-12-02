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

package com.voxmachinaaudio.player.ui.screens

import com.voxmachinaaudio.player.data.Song
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Rite of the Distinct Refrain — Gate 1 (view-layer per-occurrence identity).
 *
 * Proves the P0 crash class is closed: a manual playlist that lawfully contains the same
 * song twice ("play this track twice in a row" — consented via
 * DedupePromptDecision.AddAllAnyway) renders with UNIQUE Compose keys (Track.rowKey), never
 * the colliding song.id that threw `IllegalArgumentException: Key "<id>" was already used`.
 *
 * Also proves the Veritas-surfaced properties: sorted-mode key STABILITY across removal (so
 * removing one row does not misanimate the others), and the onMove drag-resolution
 * (correct-occurrence move + stale-key→dropped-move safety) via the extracted pure
 * `resolveReorderTargets`. JVM-pure, mirroring `trackIndexFromListItemIndex`'s test pattern.
 *
 * NOTE (per Regent ruling 2026-08-04): the literal Compose-runtime reproduction (mount the
 * screen, assert LazyColumn throws no exception) is carried as on-device verification — the
 * key-distinctness these tests prove is the property that check enforces.
 */
class PlaylistDetailScreenDistinctRefrainTest {

    private val collator = java.text.Collator.getInstance(java.util.Locale.US)

    private fun song(id: Long) = Song(
        id = id,
        title = "Song $id",
        artist = "Artist",
        album = "Album",
        albumId = 0L,
        durationMs = 1000L,
        uri = "content://song/$id",
        albumArtUri = null,
        folderPath = "/music",
        dateAdded = 0L,
    )

    private fun trackKeys(items: List<PlaylistItem>): List<Any> =
        items.filterIsInstance<PlaylistItem.Track>().map { it.rowKey }

    // ---- MANUAL projection: stable entryId carried through, distinct per occurrence ----

    @Test
    fun `manualOrderedTracks preserves a distinct rowKey for each duplicate occurrence`() {
        val order = listOf(
            ManualRow(entryId = 10L, songId = 17745L),
            ManualRow(entryId = 11L, songId = 100L),
            ManualRow(entryId = 12L, songId = 17745L),
        )
        val songs = listOf(song(17745L), song(100L))

        val rows = manualOrderedTracks(order, songs)

        assertEquals(3, rows.size)
        assertEquals(listOf<Any>(10L, 11L, 12L), rows.map { it.rowKey })
        assertEquals(17745L, rows[0].song.id)
        assertEquals(17745L, rows[2].song.id)
        assertNotEquals(rows[0].rowKey, rows[2].rowKey)
    }

    @Test
    fun `manualOrderedTracks drops a deleted song WITH its id, survivors keep theirs`() {
        val order = listOf(
            ManualRow(entryId = 10L, songId = 17745L),
            ManualRow(entryId = 11L, songId = 999L),
            ManualRow(entryId = 12L, songId = 100L),
        )
        val songs = listOf(song(17745L), song(100L))

        val rows = manualOrderedTracks(order, songs)

        assertEquals(2, rows.size)
        assertEquals(listOf<Any>(10L, 12L), rows.map { it.rowKey })
        assertEquals(listOf(17745L, 100L), rows.map { it.song.id })
    }

    // ---- Sorted-mode keys: identity-stable, only duplicates disambiguated ----

    @Test
    fun `sortedRowKeys keys a unique song on its bare song id`() {
        val rows = sortedRowKeys(listOf(song(1L), song(2L), song(3L)))
        assertEquals(listOf<Any>(1L, 2L, 3L), rows.map { it.rowKey })
    }

    @Test
    fun `sortedRowKeys disambiguates a duplicated song per occurrence`() {
        val rows = sortedRowKeys(listOf(song(17745L), song(17745L)))
        assertEquals(listOf<Any>("17745#0", "17745#1"), rows.map { it.rowKey })
    }

    @Test
    fun `sortedRowKeys is stable across removal of an unrelated song`() {
        // The animation-regression fix: removing song 2 must NOT rekey songs 1 and 3.
        val before = sortedRowKeys(listOf(song(1L), song(2L), song(3L)))
        val after = sortedRowKeys(listOf(song(1L), song(3L)))
        assertEquals(before[0].rowKey, after[0].rowKey) // song 1 keeps key 1L
        assertEquals(before[2].rowKey, after[1].rowKey) // song 3 keeps key 3L
    }

    // ---- Key uniqueness (the P0): a duplicated song yields distinct LazyColumn keys ----

    @Test
    fun `buildPlaylistItems yields unique Track keys for a duplicated song in MANUAL mode`() {
        val order = listOf(
            ManualRow(entryId = 10L, songId = 17745L),
            ManualRow(entryId = 11L, songId = 17745L),
        )
        val rows = manualOrderedTracks(order, listOf(song(17745L)))

        val keys = trackKeys(buildPlaylistItems(rows, PlaylistSortMode.MANUAL, collator, emptyList()))
        assertEquals(2, keys.size)
        assertEquals(keys.size, keys.toSet().size) // distinct — the property whose absence crashed
    }

    @Test
    fun `buildPlaylistItems yields unique Track keys for a duplicated song in a sorted mode`() {
        val rows = sortedRowKeys(listOf(song(17745L), song(17745L)))
        val keys = trackKeys(buildPlaylistItems(rows, PlaylistSortMode.TITLE, collator, emptyList()))
        assertEquals(2, keys.size)
        assertEquals(keys.size, keys.toSet().size)
    }

    @Test
    fun `buildPlaylistItems carries each row's rowKey onto its Track`() {
        val rows = listOf(OrderedTrack(rowKey = 42L, song = song(1L)), OrderedTrack(rowKey = 7L, song = song(2L)))
        assertEquals(listOf<Any>(42L, 7L), trackKeys(buildPlaylistItems(rows, PlaylistSortMode.MANUAL, collator, emptyList())))
    }

    // ---- onMove drag-resolution (extracted from the composable for testability) ----

    @Test
    fun `resolveReorderTargets moves the grabbed occurrence of a duplicated song, not the first`() {
        // order: A(id10), B(id11), A(id12). Drag the SECOND A (key 12) to the top (onto key 10).
        val order = listOf(
            ManualRow(entryId = 10L, songId = 17745L),
            ManualRow(entryId = 11L, songId = 100L),
            ManualRow(entryId = 12L, songId = 17745L),
        )
        val targets = resolveReorderTargets(order, fromKey = 12L, toKey = 10L, listItems = emptyList(), toIndex = 0)
        assertEquals(2 to 0, targets) // resolved index 2 (the 2nd A), not 0 (the 1st)
    }

    @Test
    fun `resolveReorderTargets returns null for a stale fromKey so the move is dropped`() {
        val order = listOf(ManualRow(entryId = 10L, songId = 1L), ManualRow(entryId = 11L, songId = 2L))
        assertNull(resolveReorderTargets(order, fromKey = 999L, toKey = 10L, listItems = emptyList(), toIndex = 0))
    }

    @Test
    fun `resolveReorderTargets falls back to list-index translation when toKey is null`() {
        // Drop onto a non-Track (Header/Ghost) row → toKey is null → resolve via listItems index.
        val order = listOf(ManualRow(entryId = 10L, songId = 1L), ManualRow(entryId = 11L, songId = 2L))
        val listItems = listOf(
            PlaylistItem.Track(song(1L), 10L),
            PlaylistItem.Track(song(2L), 11L),
        )
        // toIndex 1 is the second Track → resolved-track index 1.
        assertEquals(0 to 1, resolveReorderTargets(order, fromKey = 10L, toKey = null, listItems = listItems, toIndex = 1))
    }

    // ---- G2: swipe target resolution ----

    @Test
    fun `resolveSwipeTargetIndex MANUAL resolves the exact swiped occurrence by rowKey`() {
        val order = listOf(ManualRow(10L, 42L), ManualRow(11L, 7L), ManualRow(12L, 42L))
        // Swipe the SECOND 42 (rowKey 12) → resolved index 2, not 0.
        assertEquals(2, resolveSwipeTargetIndex(isManual = true, order = order, rowKey = 12L, songId = 42L, entryOrder = listOf(42L, 7L, 42L)))
    }

    @Test
    fun `resolveSwipeTargetIndex sorted resolves the first entry matching the songId`() {
        assertEquals(0, resolveSwipeTargetIndex(isManual = false, order = emptyList(), rowKey = "42#1", songId = 42L, entryOrder = listOf(42L, 7L, 42L)))
    }

    @Test
    fun `resolveSwipeTargetIndex returns -1 for a stale rowKey so the removal is dropped`() {
        val order = listOf(ManualRow(10L, 42L), ManualRow(11L, 7L))
        assertEquals(-1, resolveSwipeTargetIndex(isManual = true, order = order, rowKey = 999L, songId = 42L, entryOrder = listOf(42L, 7L)))
    }

    // ---- G2: reconciliation preserves entryIds for surviving rows ----

    @Test
    fun `reconcileManualRows preserves entryIds for survivors across an external removal`() {
        val old = listOf(ManualRow(10L, 1L), ManualRow(11L, 2L), ManualRow(12L, 3L))
        var next = 100L
        // Song 2 removed externally → songs 1 and 3 KEEP their entryIds (stable keys → no
        // composable disposal → in-flight swipe coroutine survives; unaffected rows slide).
        val out = reconcileManualRows(old, listOf(1L, 3L)) { next++ }
        assertEquals(listOf(ManualRow(10L, 1L), ManualRow(12L, 3L)), out)
        assertEquals(100L, next) // nothing minted — all reused
    }

    @Test
    fun `reconcileManualRows mints a fresh id only for a genuinely new entry`() {
        val old = listOf(ManualRow(10L, 1L))
        var next = 100L
        val out = reconcileManualRows(old, listOf(1L, 2L)) { next++ }
        assertEquals(listOf(ManualRow(10L, 1L), ManualRow(100L, 2L)), out) // song 1 reused, song 2 minted
    }

    @Test
    fun `reconcileManualRows reuses duplicate entryIds in order`() {
        val old = listOf(ManualRow(10L, 42L), ManualRow(11L, 42L))
        var next = 100L
        val out = reconcileManualRows(old, listOf(42L, 42L)) { next++ }
        assertEquals(listOf(ManualRow(10L, 42L), ManualRow(11L, 42L)), out)
        assertEquals(100L, next)
    }
}
