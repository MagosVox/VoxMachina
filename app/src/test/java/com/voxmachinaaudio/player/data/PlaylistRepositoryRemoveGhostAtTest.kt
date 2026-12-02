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

import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import com.voxmachinaaudio.player.data.PlaylistRepository.PlaylistEntry
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * The REAL instance [PlaylistRepository.removeGhostAt] — the DataStore `edit` over the pure companion
 * (Rite of the Borne Scroll, §5.5.7 / S5; `memory/completed/campaign_rite_of_the_borne_scroll.md`). The
 * pure companion is covered in [PlaylistRepositoryBorneScrollTest]; this suite proves the persisted
 * result, over a real `PlaylistRepository(context)` on a Robolectric `Context`, with the plain
 * `android.app.Application` pinned exactly as [PlaylistRepositoryImportPlaylistTest] explains (the app's
 * own `Application` starts the `VoxMachinaApplication` reconcile, which clears `playlistDataStore` under a running
 * test). The "playlists" store is emptied before and after every test.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = android.app.Application::class)
class PlaylistRepositoryRemoveGhostAtTest {

    private val context get() = RuntimeEnvironment.getApplication()
    private val key = stringPreferencesKey("manual_playlists")

    @Before
    fun setUp() = runBlocking { context.playlistDataStore.edit { it.clear() }; Unit }

    @After
    fun tearDown() = runBlocking { context.playlistDataStore.edit { it.clear() }; Unit }

    private suspend fun rawJson(): String = context.playlistDataStore.data.first()[key] ?: "[]"

    private fun ghost(path: String, title: String? = null, artist: String? = null) = PlaylistEntry.Ghost(path, title, artist)

    /**
     * TA1: Imports a playlist `[G(""), R(1), G(""), G("", "T")]` — two EQUAL empty-path Ghosts — then calls
     *   `removeGhostAt(id, 2, G(""))` on the real repository and reads the persisted entries back.
     * TA2: Swiping the SECOND of two identical "unknown track" rows removes that row and not the first: after an
     *   import produced several Ghosts with an empty path, the listener's swipe deletes the row they swiped.
     * TA3: Preserves §5.5.7 ("removal is compare-and-remove at that index") and S5 — a removal by
     *   path, which can only take the first match, would have deleted index 0 here.
     */
    @Test
    fun `only the Ghost at the indexed position is removed among several empty-path Ghosts`() = runBlocking {
        val repository = PlaylistRepository(context)
        val entries = listOf(ghost(""), PlaylistEntry.Resolved(1), ghost(""), ghost("", "T"))
        val id = repository.importPlaylist("Mix", entries).id

        val removed = repository.removeGhostAt(id, 2, ghost(""))

        assertTrue(removed)
        assertEquals(
            listOf(ghost(""), PlaylistEntry.Resolved(1), ghost("", "T")),
            repository.playlists.first().single().entries,
        )
    }

    /**
     * TA1: Calls `removeGhostAt` with an out-of-range index, with an index at a Resolved entry, with a non-equal
     *   `expected` at a Ghost's index (different path, different title, different artist), and for an unknown
     *   playlist id; compares the return value and the raw persisted JSON before and after.
     * TA2: A swipe that arrives late — the playlist changed under it — removes nothing: the listener never loses a
     *   different row than the one they swiped, and nothing is rewritten.
     * TA3: Preserves §5.5.7 (a stale index or a different entry now there refuses, never a wrong-entry delete) and
     *   the `removeResolvedAtomic` write-skip precedent (no spurious Flow re-emission on a refusal).
     */
    @Test
    fun `a stale index, a non-equal expected or an unknown playlist refuses and writes nothing`() = runBlocking {
        val repository = PlaylistRepository(context)
        val id = repository.importPlaylist("Mix", listOf(ghost("/a.flac", "A", "X"), PlaylistEntry.Resolved(1))).id
        val before = rawJson()

        assertFalse("out of range", repository.removeGhostAt(id, 5, ghost("/a.flac", "A", "X")))
        assertFalse("negative", repository.removeGhostAt(id, -1, ghost("/a.flac", "A", "X")))
        assertFalse("a Resolved entry is there", repository.removeGhostAt(id, 1, ghost("/a.flac", "A", "X")))
        assertFalse("different path", repository.removeGhostAt(id, 0, ghost("/b.flac", "A", "X")))
        assertFalse("different title", repository.removeGhostAt(id, 0, ghost("/a.flac", "B", "X")))
        assertFalse("different artist", repository.removeGhostAt(id, 0, ghost("/a.flac", "A", "Y")))
        assertFalse("unknown playlist", repository.removeGhostAt("no-such-id", 0, ghost("/a.flac", "A", "X")))

        assertEquals(before, rawJson())
    }

    /**
     * TA1: Imports ONE playlist holding a Ghost with a null title and a non-null artist, reads it back from the
     *   store as stored, and calls `removeGhostAt` on that same playlist twice, in this order: FIRST with a Ghost
     *   rebuilt the way a display projection would show it (the title replaced by the path text) — refused, and the
     *   playlist still holds one entry — and THEN with the stored Ghost, which removes it.
     * TA2: A swiped row with no title can still be removed: the delete matches the stored row, while a row rebuilt
     *   from what the screen displays — a made-up title — correctly never matches, so the swipe is refused rather
     *   than silently doing nothing for every untitled track.
     * TA3: Preserves S5 (amended): `expected` is the STORED Ghost with its raw nullable fields, never rebuilt from
     *   `GhostDisplayInfo`.
     */
    @Test
    fun `a null-title stored Ghost matches when passed as stored and not when rebuilt for display`() = runBlocking {
        val repository = PlaylistRepository(context)
        val id = repository.importPlaylist("Mix", listOf(ghost("/a.flac", null, "Artist"))).id
        val stored = repository.playlists.first().single().entries.single() as PlaylistEntry.Ghost
        assertEquals(null, stored.displayTitle)

        assertFalse(repository.removeGhostAt(id, 0, stored.copy(displayTitle = "/a.flac")))
        assertEquals(1, repository.playlists.first().single().entries.size)

        assertTrue(repository.removeGhostAt(id, 0, stored))
        assertEquals(emptyList<PlaylistEntry>(), repository.playlists.first().single().entries)
    }

    /**
     * TA1: Imports two playlists each holding an identical Ghost, removes the Ghost from one by id and index, and
     *   compares both persisted playlists.
     * TA2: Removing a Ghost from one playlist never disturbs another playlist that happens to hold the same entry.
     * TA3: Preserves §5.5.7 (the removal is addressed by playlist id and index) and I6-style isolation of untouched
     *   playlists.
     */
    @Test
    fun `only the named playlist is touched`() = runBlocking {
        val repository = PlaylistRepository(context)
        val a = repository.importPlaylist("A", listOf(ghost("/x.flac", "X", null))).id
        val b = repository.importPlaylist("B", listOf(ghost("/x.flac", "X", null))).id

        assertTrue(repository.removeGhostAt(a, 0, ghost("/x.flac", "X", null)))

        val persisted = repository.playlists.first().associateBy { it.id }
        assertEquals(emptyList<PlaylistEntry>(), persisted.getValue(a).entries)
        assertEquals(listOf<PlaylistEntry>(ghost("/x.flac", "X", null)), persisted.getValue(b).entries)
    }
}
