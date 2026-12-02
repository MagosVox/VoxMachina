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
import com.voxmachinaaudio.player.data.PlaylistRepository.PlaylistEntry
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * The production `PlaylistRepository.removeSong(playlistId, songId)` contract: songId-scoped, NOT
 * index-scoped. Clean Up Duplicates NO LONGER calls `removeSong` (Rite of the Culled Echo: it makes one
 * `cullDuplicates` write, see [PlaylistRepositoryCullDuplicatesTest]); the contract is unchanged and still
 * serves other callers. Origin: Rite of Collation Gate 3 (Magos Juris P2 v8 amendment). The former private
 * mirror of the filter rule is retired (Veritas R5): these tests drive the real repository over a Robolectric
 * `Context`, the same rig as [PlaylistRepositoryImportPlaylistTest].
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = android.app.Application::class)
class PlaylistRepositoryRemoveSongSemanticsTest {

    private val context get() = RuntimeEnvironment.getApplication()

    @Before
    fun setUp() = runBlocking { context.playlistDataStore.edit { it.clear() }; Unit }

    @After
    fun tearDown() = runBlocking { context.playlistDataStore.edit { it.clear() }; Unit }

    /**
     * TA1 (what tested): imports `[42,42,7,42,Ghost]` through the real repository, calls the real
     *   `removeSong(id, 42)`, and reads the playlist back from the DataStore: all three Resolved(42) are
     *   gone; Resolved(7) and the Ghost remain, in order.
     * TA2 (user-observable): removing a song from a playlist through a songId-scoped path takes out every
     *   copy of that song and nothing else; unavailable entries and other tracks stay.
     * TA3 (semantics): Magos Juris P2 v8 amendment to the `removeSong` KDoc (songId-scoped remove-all); the
     *   contract is untouched by the Rite of the Culled Echo.
     */
    @Test
    fun `removeSong removes ALL resolved entries matching songId -- songId-scoped`() = runBlocking {
        val repository = PlaylistRepository(context)
        val ghost = PlaylistEntry.Ghost("orig", "title", "artist")
        val made = repository.importPlaylist(
            "Mix",
            listOf(
                PlaylistEntry.Resolved(42L), PlaylistEntry.Resolved(42L), PlaylistEntry.Resolved(7L),
                PlaylistEntry.Resolved(42L), ghost,
            ),
        )

        repository.removeSong(made.id, 42L)

        assertEquals(listOf(PlaylistEntry.Resolved(7L), ghost), repository.playlists.first().single().entries)
    }

    /**
     * TA1 (what tested): through the real repository over `[42,42,99]`, `removeSong(id, 99)` leaves both
     *   Resolved(42); a `removeSong` naming an unknown playlist id changes nothing.
     * TA2 (user-observable): removing one song by id never takes out a different song, even one the listener
     *   added more than once, and never touches another playlist.
     * TA3 (semantics): the `removeSong` songId-scoped contract (Magos Juris P2 v8); the former claim that
     *   cleanup preserves same-songId repeats this way is retired by the 2026-11-05 amendment (cleanup now
     *   collapses repeats through `cullDuplicates`).
     */
    @Test
    fun `removeSong is scoped to the named songId alone`() = runBlocking {
        val repository = PlaylistRepository(context)
        val made = repository.importPlaylist(
            "Mix",
            listOf(PlaylistEntry.Resolved(42L), PlaylistEntry.Resolved(42L), PlaylistEntry.Resolved(99L)),
        )

        repository.removeSong(made.id, 99L)
        assertEquals(
            listOf(PlaylistEntry.Resolved(42L), PlaylistEntry.Resolved(42L)),
            repository.playlists.first().single().entries,
        )

        repository.removeSong("no-such-playlist", 42L)
        assertEquals(
            listOf(PlaylistEntry.Resolved(42L), PlaylistEntry.Resolved(42L)),
            repository.playlists.first().single().entries,
        )
    }
}
