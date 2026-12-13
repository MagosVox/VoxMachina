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

package com.voxmachinaaudio.player.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

/**
 * [recencyComparator] is the one place RECENT and OLDEST map to
 * a direction. Equal witnesses keep incoming order in BOTH directions (no tie keys; a stable
 * sort, never a reversed list).
 */
class RecencyComparatorTest {

    private fun song(id: Long, dateModified: Long = 0L, dateAdded: Long = 0L): Song = Song(
        id = id,
        title = "T$id",
        artist = "A",
        album = "Alb",
        albumId = 0L,
        durationMs = 200_000L,
        uri = "content://stub/$id",
        albumArtUri = null,
        folderPath = "/m",
        dateAdded = dateAdded,
        bitDepth = 16,
        sampleRate = null,
        embeddedArtPath = null,
        mimeType = "audio/flac",
        isDsd = false,
        trackNumber = 1,
        discNumber = 1,
        albumArtist = null,
        mbid = null,
        fileName = "$id.flac",
        dateModified = dateModified,
        fileSize = 0L,
    )

    private val now = 2_000_000_000L

    private fun ids(mode: SortMode, input: List<Song>): List<Long> =
        input.sortedWith(recencyComparator(mode, now)).map { it.id }

    @Test
    fun `RECENT is newest first`() {
        val input = listOf(song(1, now - 300), song(2, now - 100), song(3, now - 200))
        assertEquals(listOf(2L, 3L, 1L), ids(SortMode.RECENT, input))
    }

    @Test
    fun `OLDEST is oldest first`() {
        val input = listOf(song(1, now - 300), song(2, now - 100), song(3, now - 200))
        assertEquals(listOf(1L, 3L, 2L), ids(SortMode.OLDEST, input))
    }

    @Test
    fun `distinct dates - OLDEST is the exact reverse of RECENT`() {
        val input = listOf(song(1, now - 50), song(2, now - 500), song(3, now - 5), song(4, now - 5_000))
        assertEquals(ids(SortMode.RECENT, input).reversed(), ids(SortMode.OLDEST, input))
    }

    @Test
    fun `ties keep incoming order in both directions`() {
        val input = listOf(song(5, now - 100), song(3, now - 100), song(9, now - 100), song(1, now - 100))
        assertEquals(listOf(5L, 3L, 9L, 1L), ids(SortMode.RECENT, input))
        assertEquals(listOf(5L, 3L, 9L, 1L), ids(SortMode.OLDEST, input))
    }

    @Test
    fun `ties inside mixed dates keep incoming order, not reversed`() {
        val input = listOf(song(1, now - 100), song(2, now - 900), song(3, now - 100), song(4, now - 900))
        assertEquals(listOf(1L, 3L, 2L, 4L), ids(SortMode.RECENT, input))
        assertEquals(listOf(2L, 4L, 1L, 3L), ids(SortMode.OLDEST, input))
    }

    @Test
    fun `milliseconds and seconds dateModified normalise to the same instant`() {
        val sec = song(1, now - 1_000)
        val ms = song(2, (now - 1_000) * 1000L)
        val older = song(3, now - 2_000)
        assertEquals(listOf(1L, 2L, 3L), ids(SortMode.RECENT, listOf(sec, ms, older)))
        assertEquals(listOf(3L, 1L, 2L), ids(SortMode.OLDEST, listOf(sec, ms, older)))
        // A millisecond row genuinely newer than a seconds row wins under RECENT.
        val newerMs = song(4, (now - 10) * 1000L)
        assertEquals(4L, ids(SortMode.RECENT, listOf(sec, newerMs)).first())
        assertEquals(4L, ids(SortMode.OLDEST, listOf(sec, newerMs)).last())
    }

    @Test
    fun `zero dateModified falls back to dateAdded`() {
        val fallback = song(1, dateModified = 0L, dateAdded = now - 100)
        val peer = song(2, dateModified = now - 1_000)
        assertEquals(listOf(1L, 2L), ids(SortMode.RECENT, listOf(peer, fallback)))
        assertEquals(listOf(2L, 1L), ids(SortMode.OLDEST, listOf(peer, fallback)))
    }

    @Test
    fun `future dates clamp to now and tie, keeping incoming order in both directions`() {
        val futureA = song(10, now + 100_000)
        val futureB = song(11, now + 200_000)
        val futureMs = song(12, (now + 300_000) * 1000L)
        val input = listOf(futureB, futureA, futureMs)
        assertEquals(listOf(11L, 10L, 12L), ids(SortMode.RECENT, input))
        assertEquals(listOf(11L, 10L, 12L), ids(SortMode.OLDEST, input))
        // A clamped future row ties with a row dated exactly now, and out-ranks an older one.
        val atNow = song(13, now)
        val older = song(14, now - 1)
        assertEquals(listOf(10L, 13L, 14L), ids(SortMode.RECENT, listOf(futureA, atNow, older)))
        assertEquals(listOf(14L, 10L, 13L), ids(SortMode.OLDEST, listOf(futureA, atNow, older)))
    }

    @Test
    fun `row with no witness is last under RECENT and first under OLDEST`() {
        val none = song(1, dateModified = 0L, dateAdded = 0L)
        val dated = song(2, now - 100)
        val older = song(3, now - 200)
        assertEquals(listOf(2L, 3L, 1L), ids(SortMode.RECENT, listOf(none, dated, older)))
        assertEquals(listOf(1L, 3L, 2L), ids(SortMode.OLDEST, listOf(none, dated, older)))
    }

    @Test
    fun `non-recency modes are rejected`() {
        SortMode.values().filter { it != SortMode.RECENT && it != SortMode.OLDEST }.forEach { mode ->
            assertThrows(IllegalArgumentException::class.java) { recencyComparator(mode, now) }
        }
    }

    @Test
    fun `OLDEST persists by name and legacy DATE_ADDED is not a SortMode name`() {
        assertEquals(SortMode.OLDEST, SortMode.valueOf(SortMode.OLDEST.name))
        assertEquals(SortMode.OLDEST, SortMode.valueOf("OLDEST"))
        assertEquals(SortMode.RECENT, SortMode.valueOf("RECENT"))
        // PlaybackViewModel.migrateLegacySortName (private) rewrites "DATE_ADDED" to "RECENT"
        // before valueOf; the raw legacy name must stay unknown so only that migration maps it.
        assertThrows(IllegalArgumentException::class.java) { SortMode.valueOf("DATE_ADDED") }
    }
}
