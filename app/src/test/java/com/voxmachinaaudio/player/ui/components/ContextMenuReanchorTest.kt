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

package com.voxmachinaaudio.player.ui.components

import com.voxmachinaaudio.player.data.Song
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Unit tests for [resolveContextMenuAlbumSongs] — the Seam D re-resolve helper (Rite of the
 * Sundered Pressing — Gate 4). Pure filter + empty-guard; the single derivation point shared
 * by the Library Albums-tab and ArtistDetail album-row context menus.
 *
 * The load-bearing contract (ordering clause): an EMPTY resolution returns `null`, so a
 * same-frame tap during a re-split skew window NO-OPS instead of dispatching an empty list
 * (a silent queue-wipe). A non-empty resolution returns the live song list.
 */
class ContextMenuReanchorTest {

    private fun song(id: Long, albumId: Long): Song =
        Song(
            id = id,
            title = "t$id",
            artist = "a",
            album = "alb",
            albumId = albumId,
            durationMs = 1000L,
            uri = "content://$id",
            albumArtUri = null,
            folderPath = "/music",
            dateAdded = 0L,
        )

    /** Live album with matching tracks → returns exactly those tracks. */
    @Test
    fun `resolves live album songs`() {
        val all = listOf(song(1, 42L), song(2, 42L), song(3, 7L))
        val result = resolveContextMenuAlbumSongs(all, 42L)
        assertEquals(listOf(1L, 2L), result?.map { it.id })
    }

    /**
     * Skew window: the row still holds a pre-split id (42) but `allSongs` has already
     * re-keyed those tracks to a successor (99). Filter against the stale id is EMPTY →
     * null, so the caller no-ops rather than dispatching `onPlay(emptyList())`.
     */
    @Test
    fun `empty resolution returns null so caller no-ops`() {
        val all = listOf(song(1, 99L), song(2, 99L)) // re-split: now under 99, not 42
        val result = resolveContextMenuAlbumSongs(all, 42L)
        assertNull(result)
    }

    /** Empty song feed → null. */
    @Test
    fun `empty feed returns null`() {
        assertNull(resolveContextMenuAlbumSongs(emptyList(), 42L))
    }
}
