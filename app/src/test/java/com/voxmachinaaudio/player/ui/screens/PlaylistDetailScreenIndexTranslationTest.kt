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
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Rite of the Authored Hand G3 — unit tests on the pure helper
 * [trackIndexFromListItemIndex] (per Logis rev1→rev2 α P0 closure and
 * G2 post-execution Logis P1 deferral).
 *
 * Translates a LazyColumn item index to a resolved-track-list index
 * (Ghost-skipping), feeding the `sh.calvin.reorderable` onMove callback's
 * dispatch through `PlaylistDetailScreen.onMoveTrack`. JVM-only — the
 * helper is a pure function over `List<PlaylistItem>`, no Compose runtime
 * or Android Context required.
 *
 * Test cases (a)-(g) are the campaign-doc G3-test-addendum coverage; the
 * remaining tests are additional edge-case hardening.
 */
class PlaylistDetailScreenIndexTranslationTest {

    // Only Song.id is read by trackIndexFromListItemIndex (via PlaylistItem.Track),
    // so the other fields are filler. Required (no-default) ctor params per
    // Song's current signature: id, title, artist, album, albumId, durationMs,
    // uri, albumArtUri, folderPath, dateAdded.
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

    // Rite of the Distinct Refrain G1: Track now carries a per-occurrence entryId.
    // These translation tests exercise item TYPE only (trackIndexFromListItemIndex does
    // not read entryId), so entryId defaults to id; a distinct value can be passed to
    // model lawfully-duplicated occurrences.
    private fun t(id: Long, rowKey: Any = id) = PlaylistItem.Track(song(id), rowKey)
    private fun h(text: String) = PlaylistItem.Header(text)
    private fun g(idx: Int) = PlaylistItem.GhostTrack(
        com.voxmachinaaudio.player.ui.screens.GhostDisplayInfo(
            originalPath = "ghost-$idx",
            displayTitle = "Ghost $idx",
            displayArtist = null,
        ),
        idx,
    )

    // ---- Campaign-doc G3-test-addendum coverage (cases a-g) ----

    @Test
    fun `case a — single Track, lazyIndex 0 returns 0`() {
        val items = listOf(t(1))
        assertEquals(0, trackIndexFromListItemIndex(items, 0))
    }

    @Test
    fun `case b — three Tracks, lazyIndex 2 returns 2`() {
        val items = listOf(t(1), t(2), t(3))
        assertEquals(2, trackIndexFromListItemIndex(items, 2))
    }

    @Test
    fun `case c — Header then two Tracks, lazyIndex 1 (T0) returns 0`() {
        val items = listOf(h("hdr"), t(1), t(2))
        assertEquals(0, trackIndexFromListItemIndex(items, 1))
    }

    @Test
    fun `case d — Track, Header, Track, lazyIndex 2 (T1) returns 1`() {
        val items = listOf(t(1), h("hdr"), t(2))
        assertEquals(1, trackIndexFromListItemIndex(items, 2))
    }

    @Test
    fun `case e — campaign-doc worked example T0,T1,H,T2,G at lazyIndex 3 returns 2`() {
        val items = listOf(t(1), t(2), h("hdr"), t(3), g(0))
        assertEquals(2, trackIndexFromListItemIndex(items, 3))
    }

    @Test
    fun `case f — Track, Ghost, Track, lazyIndex 1 (Ghost target) returns null`() {
        val items = listOf(t(1), g(0), t(2))
        assertNull(trackIndexFromListItemIndex(items, 1))
    }

    @Test
    fun `case g — empty list returns null on any index`() {
        val items = emptyList<PlaylistItem>()
        assertNull(trackIndexFromListItemIndex(items, 0))
        assertNull(trackIndexFromListItemIndex(items, 5))
        assertNull(trackIndexFromListItemIndex(items, -1))
    }

    // ---- Additional edge cases ----

    @Test
    fun `Header target returns null`() {
        val items = listOf(t(1), h("hdr"), t(2))
        assertNull(trackIndexFromListItemIndex(items, 1))
    }

    @Test
    fun `negative lazyIndex returns null`() {
        val items = listOf(t(1), t(2))
        assertNull(trackIndexFromListItemIndex(items, -1))
    }

    @Test
    fun `lazyIndex equal to size returns null (one-past-end)`() {
        val items = listOf(t(1), t(2))
        assertNull(trackIndexFromListItemIndex(items, 2))
    }

    @Test
    fun `lazyIndex far out of bounds returns null`() {
        val items = listOf(t(1), t(2))
        assertNull(trackIndexFromListItemIndex(items, 99))
    }

    @Test
    fun `last Track in mixed list — correct resolved-index returned`() {
        // [T0, H, T1, G, T2] — Track at index 4 (T2) should be resolved-index 2
        val items = listOf(t(1), h("hdr"), t(2), g(0), t(3))
        assertEquals(2, trackIndexFromListItemIndex(items, 4))
    }

    @Test
    fun `first Track after multiple Ghosts and Headers`() {
        // [G, G, H, T0] — Track at index 3 should be resolved-index 0
        val items = listOf(g(0), g(1), h("hdr"), t(1))
        assertEquals(0, trackIndexFromListItemIndex(items, 3))
    }

    @Test
    fun `all-ghost list — any lazyIndex returns null (no Track to target)`() {
        val items = listOf(g(0), g(1), g(2))
        assertNull(trackIndexFromListItemIndex(items, 0))
        assertNull(trackIndexFromListItemIndex(items, 1))
        assertNull(trackIndexFromListItemIndex(items, 2))
    }

    @Test
    fun `two consecutive Ghosts mid-list — resolved index correct on Track after`() {
        // [T0, G, G, T1] — Track at index 3 (T1) should be resolved-index 1
        // (code-reviewer S4 — interior-consecutive-ghosts coverage)
        val items = listOf(t(1), g(0), g(1), t(2))
        assertEquals(1, trackIndexFromListItemIndex(items, 3))
    }
}
