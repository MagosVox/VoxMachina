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
import org.json.JSONArray
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * The REAL [PlaylistRepository.importPlaylist] — the DataStore `edit` write that
 * `PlaylistTransfer.import` (through `PlaybackViewModel.importPlaylists`) depends on (Rite of the Borne
 * Scroll, G1 fixup: the final name reaches the seam). The pure [PlaylistRepository.appendImported] is
 * covered in [PlaylistRepositoryBorneScrollTest]; this suite proves the value `importPlaylist`
 * RETURNS is the playlist the write persisted. A real `PlaylistRepository(context)` over a Robolectric
 * `Context`, same idiom as the codebase's other DataStore-backed store suites
 * ([com.voxmachinaaudio.player.data.enrichment.writeback.PendingSwapStoreTest]): the
 * `preferencesDataStore` delegate is a process-wide, file-name-keyed cache that outlives one test
 * method, so the "playlists" store is emptied before and after every test and no state is shared.
 *
 * The plain `android.app.Application` is used (precedent:
 * `TranscodingRefusalEnforcementTest`), not the app's own: the app's `Application` starts the
 * upgrade reconcile in `VoxMachinaApplication`, which runs `playlistDataStore.edit { it.clear() }` on a
 * background coroutine and, racing a test, empties the very store under test.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = android.app.Application::class)
class PlaylistRepositoryImportPlaylistTest {

    private val context get() = RuntimeEnvironment.getApplication()
    private val key = stringPreferencesKey("manual_playlists")

    @Before
    fun setUp() = runBlocking { context.playlistDataStore.edit { it.clear() }; Unit }

    @After
    fun tearDown() = runBlocking { context.playlistDataStore.edit { it.clear() }; Unit }

    /** The playlists store's raw JSON text, exactly as persisted. */
    private suspend fun rawJson(): String = context.playlistDataStore.data.first()[key] ?: "[]"

    /**
     * TA1: Calls the real `importPlaylist` on an empty store with one Resolved and one Ghost entry, then
     *   reads `repository.playlists` back from the DataStore and compares the returned playlist's id,
     *   name and entries with the one persisted.
     * TA2: After an import the Engine can open exactly the playlist it just made — the id it holds is
     *   the id on disk, not a different one invented beside the write.
     * TA3: Preserves I6 (the created id is the one the write returns) and §3 D9 (nothing is looked up
     *   by name), at the real DataStore seam rather than the pure helper.
     */
    @Test
    fun `the returned playlist is the one the write persisted`() = runBlocking {
        val repository = PlaylistRepository(context)
        val entries = listOf(PlaylistEntry.Resolved(7), PlaylistEntry.Ghost("/old/x.flac", "X", null))

        val created = repository.importPlaylist("Road Trip", entries)

        val persisted = repository.playlists.first()
        assertEquals(1, persisted.size)
        assertEquals(persisted.single().id, created.id)
        assertEquals("Road Trip", created.name)
        assertEquals(persisted.single(), created)
        assertEquals(entries, created.entries)
    }

    /**
     * TA1: Imports "Mix" into a store already holding a "Mix" (itself written by `importPlaylist`),
     *   then once more; compares each returned id and name with the persisted playlists read back, and
     *   the existing playlist's serialized JSON object, as persisted, before and after.
     * TA2: Importing a playlist whose name is taken makes a new "Mix (2)" and hands back THAT one — the
     *   listener is taken to the playlist just imported, never to the older "Mix" — and the older
     *   playlist is exactly as it was.
     * TA3: Preserves I6 (import creates, never modifies an existing playlist) and §3 D9 (the old by-name
     *   lookup returned the existing playlist after a clash) with `importPlaylist`'s name
     *   de-duplication (§4 Kept: " (2)", " (3)").
     */
    @Test
    fun `a name clash returns the new de-duplicated playlist and leaves the existing one untouched`() = runBlocking {
        val repository = PlaylistRepository(context)
        val first = repository.importPlaylist("Mix", listOf(PlaylistEntry.Resolved(1), PlaylistEntry.Ghost("/g.flac", "G", "A")))
        val firstJsonBefore = JSONArray(rawJson()).getJSONObject(0).toString()

        val second = repository.importPlaylist("Mix", listOf(PlaylistEntry.Resolved(2)))

        assertEquals("Mix (2)", second.name)
        assertNotEquals(first.id, second.id)
        val afterSecond = repository.playlists.first()
        assertEquals(listOf("Mix", "Mix (2)"), afterSecond.map { it.name })
        assertEquals(afterSecond.last().id, second.id)
        assertEquals(afterSecond.last().name, second.name)
        assertEquals(afterSecond.last(), second)
        assertEquals(first, afterSecond.first())
        assertEquals(firstJsonBefore, JSONArray(rawJson()).getJSONObject(0).toString())

        val third = repository.importPlaylist("Mix", emptyList())
        assertEquals("Mix (3)", third.name)
        val afterThird = repository.playlists.first()
        assertEquals(listOf("Mix", "Mix (2)", "Mix (3)"), afterThird.map { it.name })
        assertEquals(afterThird.last().id, third.id)
        assertEquals(firstJsonBefore, JSONArray(rawJson()).getJSONObject(0).toString())
    }

    /**
     * TA1: Imports through the real `importPlaylist` a Ghost with an empty artist and an empty title,
     *   and a Ghost with whitespace-only artist and title, then reads the playlist back from the
     *   DataStore and compares the display fields the store hands out.
     * TA2: A missing track whose artist was empty comes back with no artist (as if none was ever
     *   known), while one whose artist is a run of spaces keeps those spaces — the listener never sees a
     *   different title or artist than the store can truthfully hold.
     * TA3: Preserves the storage equivalence the Borne Scroll campaign declares for display fields
     *   (the shipped reader maps an exactly-empty Ghost title/artist to null — `parsePlaylistsJsonStatic`
     *   — so a stored Ghost never holds ""; whitespace is data, I5) at the real DataStore seam.
     */
    @Test
    fun `an empty Ghost display field reads back as null, a whitespace one is kept`() = runBlocking {
        val repository = PlaylistRepository(context)

        repository.importPlaylist(
            "Blanks",
            listOf(
                PlaylistEntry.Ghost("/g.flac", "", ""),
                PlaylistEntry.Ghost("/h.flac", "   ", "   "),
            ),
        )

        val back = repository.playlists.first().single().entries
        assertEquals(PlaylistEntry.Ghost("/g.flac", null, null), back[0])
        assertEquals(PlaylistEntry.Ghost("/h.flac", "   ", "   "), back[1])
    }
}
