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

import com.voxmachinaaudio.player.resolveEffectiveAlbumId
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Unit tests for [resolveEffectiveAlbumId] — the AlbumDetailRoute Seam C re-anchor resolver
 * (Rite of the Sundered Pressing — Gate 4). Pure list/lookup logic; no Compose runtime.
 *
 * Covers the I6 no-blank-screen guarantee: when a mid-flight re-split retires the route's
 * album id, the resolver follows the last-known songs (song-id is stable across a re-split)
 * to their successor album, so the screen re-anchors instead of `?: return`-ing to blank.
 */
class AlbumDetailReanchorTest {

    /** Steady state: the route id still exists → returned unchanged. */
    @Test
    fun `steady state returns route id`() {
        val result = resolveEffectiveAlbumId(
            routeAlbumId = 42L,
            albumIds = setOf(42L, 7L, 100L),
            lastKnownSongIds = listOf(1L, 2L, 3L),
            songAlbumIdById = { 42L },
        )
        assertEquals(42L, result)
    }

    /**
     * Mid-flight re-split: album 42 (30 tracks) splits; the route id 42 is retired. The
     * first remembered song (id 1) now carries successor album 99. Re-anchor to 99.
     */
    @Test
    fun `resplit re-anchors to successor album by song identity`() {
        val songToAlbum = mapOf(1L to 99L, 2L to 99L, 3L to 55L) // 42 split into 99 + 55
        val result = resolveEffectiveAlbumId(
            routeAlbumId = 42L,                 // retired
            albumIds = setOf(99L, 55L, 7L),     // 42 gone; successors present
            lastKnownSongIds = listOf(1L, 2L, 3L),
            songAlbumIdById = { songToAlbum[it] },
        )
        assertEquals(99L, result)
    }

    /**
     * Re-split landed but the successor album has not yet appeared in the live `albums`
     * projection (one-frame skew) → fall back to the route id (caller renders whatever it
     * resolves to this frame; re-anchors on the next emission). No crash, no wrong album.
     */
    @Test
    fun `successor not yet in albums falls back to route id`() {
        val result = resolveEffectiveAlbumId(
            routeAlbumId = 42L,
            albumIds = setOf(7L, 100L),          // neither 42 nor its successor present yet
            lastKnownSongIds = listOf(1L),
            songAlbumIdById = { 99L },            // song says 99, but 99 not in albums yet
        )
        assertEquals(42L, result)
    }

    /** No remembered songs (never resolved a track set) → fall back to route id. */
    @Test
    fun `empty last-known songs falls back to route id`() {
        val result = resolveEffectiveAlbumId(
            routeAlbumId = 42L,
            albumIds = setOf(7L, 100L),
            lastKnownSongIds = emptyList(),
            songAlbumIdById = { 99L },
        )
        assertEquals(42L, result)
    }

    /** Anchor song not found in the live feed (deleted) → fall back to route id. */
    @Test
    fun `anchor song missing from feed falls back to route id`() {
        val result = resolveEffectiveAlbumId(
            routeAlbumId = 42L,
            albumIds = setOf(7L, 100L),
            lastKnownSongIds = listOf(1L),
            songAlbumIdById = { null },          // song gone from feed
        )
        assertEquals(42L, result)
    }
}
