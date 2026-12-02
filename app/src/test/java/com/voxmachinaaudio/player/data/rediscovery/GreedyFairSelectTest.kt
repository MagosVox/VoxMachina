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

package com.voxmachinaaudio.player.data.rediscovery

import com.voxmachinaaudio.player.data.db.SongEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure function tests for [rediscoveryGreedyFairSelect] (§4.2, invariants 5 and 9).
 *
 * Tests:
 * - maxPerArtist cap honored
 * - maxPerAlbum cap honored
 * - tiebreak stability: score DESC, song.id ASC (invariant 9)
 * - cap honored (total output never exceeds cap)
 */
class GreedyFairSelectTest {

    private fun song(
        id: Long,
        artist: String = "artist",
        albumId: Long = 1L,
    ) = SongEntity(
        id = id,
        title = "Track $id",
        artist = artist,
        album = "Album",
        albumId = albumId,
        durationMs = 240_000L,
        uri = "content://media/$id",
        albumArtUri = null,
        embeddedArtPath = null,
        artResolved = true,
        canonicalLocation = "/music",
        dateAdded = 0L,
        bitDepth = null,
        sampleRate = null,
    )

    private fun entry(song: SongEntity, score: Double) = ScoredEntry(song, score)

    @Test
    fun `maxPerArtist cap is honored`() {
        val guards = ShelfGuards(maxPerArtist = 2, maxPerAlbum = 999)
        // 4 songs from same artist, sorted descending.
        val ordered = listOf(
            entry(song(1, artist = "A"), 1.0),
            entry(song(2, artist = "A"), 0.9),
            entry(song(3, artist = "A"), 0.8),
            entry(song(4, artist = "A"), 0.7),
        )
        val selected = rediscoveryGreedyFairSelect(ordered, guards, cap = 100)
        assertEquals(2, selected.size)
        assertEquals(1L, selected[0].song.id)
        assertEquals(2L, selected[1].song.id)
    }

    @Test
    fun `maxPerAlbum cap is honored`() {
        val guards = ShelfGuards(maxPerArtist = 999, maxPerAlbum = 1)
        val ordered = listOf(
            entry(song(1, albumId = 10L), 1.0),
            entry(song(2, albumId = 10L), 0.9),
            entry(song(3, albumId = 20L), 0.8),
        )
        val selected = rediscoveryGreedyFairSelect(ordered, guards, cap = 100)
        assertEquals(2, selected.size)
        val ids = selected.map { it.song.id }
        assertTrue(1L in ids)
        assertTrue(3L in ids)
    }

    @Test
    fun `total cap is honored`() {
        val guards = ShelfGuards(maxPerArtist = 999, maxPerAlbum = 999)
        val ordered = (1..20L).map { id -> entry(song(id, artist = "A$id"), 1.0 - id * 0.01) }
        val selected = rediscoveryGreedyFairSelect(ordered, guards, cap = 5)
        assertEquals(5, selected.size)
    }

    @Test
    fun `input order is preserved among selected entries`() {
        // The function does NOT re-sort; caller is responsible for pre-sorting.
        // This test verifies output order matches input order among selected entries.
        val guards = ShelfGuards(maxPerArtist = 999, maxPerAlbum = 999)
        val ordered = listOf(
            entry(song(10), 1.0),
            entry(song(5), 0.9),
            entry(song(3), 0.8),
        )
        val selected = rediscoveryGreedyFairSelect(ordered, guards, cap = 3)
        assertEquals(listOf(10L, 5L, 3L), selected.map { it.song.id })
    }

    @Test
    fun `songs from different artists bypass maxPerArtist`() {
        val guards = ShelfGuards(maxPerArtist = 1, maxPerAlbum = 999)
        val ordered = listOf(
            entry(song(1, artist = "A"), 1.0),
            entry(song(2, artist = "B"), 0.9),
            entry(song(3, artist = "C"), 0.8),
            entry(song(4, artist = "A"), 0.7), // would hit artist cap
        )
        val selected = rediscoveryGreedyFairSelect(ordered, guards, cap = 100)
        assertEquals(3, selected.size)
        val ids = selected.map { it.song.id }
        assertTrue(1L in ids)
        assertTrue(2L in ids)
        assertTrue(3L in ids)
    }

    @Test
    fun `empty input returns empty list`() {
        val selected = rediscoveryGreedyFairSelect(emptyList(), ShelfGuards(), cap = 100)
        assertTrue(selected.isEmpty())
    }

    @Test
    fun `tiebreak stability song id asc is responsibility of caller — output preserves input order`() {
        // Two entries with the same score — the caller sorts by (score DESC, id ASC) before
        // calling this function. This test verifies the function preserves input order.
        val guards = ShelfGuards(maxPerArtist = 999, maxPerAlbum = 999)
        val ordered = listOf(
            entry(song(2), 0.5), // lower id would sort first under invariant 9
            entry(song(5), 0.5),
        )
        // Input has id=2 first: function preserves that.
        val selected = rediscoveryGreedyFairSelect(ordered, guards, cap = 100)
        assertEquals(listOf(2L, 5L), selected.map { it.song.id })
    }
}
