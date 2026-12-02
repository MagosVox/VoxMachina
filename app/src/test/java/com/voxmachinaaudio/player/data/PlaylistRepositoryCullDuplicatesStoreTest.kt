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
import com.voxmachinaaudio.player.data.PlaylistRepository.CullResult
import com.voxmachinaaudio.player.data.PlaylistRepository.PlaylistEntry
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File

/**
 * The REAL [PlaylistRepository.cullDuplicates] write (Rite of the Culled Echo, Gate 1, B2): the
 * DataStore `edit` that `PlaybackViewModel.applyCleanupDuplicates` depends on. The pure transform it wraps
 * is covered in [PlaylistRepositoryCullDuplicatesTest]. A real `PlaylistRepository(context)` over a
 * Robolectric `Context`, the same rig and the same plain-`Application` reasoning as
 * [PlaylistRepositoryImportPlaylistTest]: the `playlistDataStore` delegate is a process-wide cache, so the
 * store is emptied before and after every test.
 *
 * The store failure in the last test is provoked at the file-system layer, with no production seam: once the
 * store exists, DataStore writes through `<store file>.tmp`; a directory standing at that path makes every
 * write throw an `IOException` out of `edit`.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = android.app.Application::class)
class PlaylistRepositoryCullDuplicatesStoreTest {

    private val context get() = RuntimeEnvironment.getApplication()
    private val key = stringPreferencesKey("manual_playlists")
    /**
     * The `playlistDataStore` delegate is process-wide and keeps the file of the FIRST context that touched it,
     * so the store file is read off the live DataStore (its `produceFile` lambda / `file` field), not derived
     * from this test's own `filesDir`.
     */
    private val storeTmp: File get() = File(findStoreFile(context.playlistDataStore, 0).absolutePath + ".tmp")

    /** Walks the DataStore wrapper chain (androidx.datastore.* objects only) for the `.preferences_pb` File. */
    private fun findStoreFile(store: Any, depth: Int): File {
        if (depth > 4) throw AssertionError("could not locate the live DataStore file")
        var cls: Class<*>? = store.javaClass
        while (cls != null && cls.name.startsWith("androidx.datastore")) {
            for (field in cls.declaredFields) {
                field.isAccessible = true
                val v = field.get(store) ?: continue
                val file = when (v) {
                    is File -> v
                    is kotlin.Function0<*> -> v.invoke() as? File
                    else -> null
                }
                if (file != null && file.name.endsWith(".preferences_pb")) return file
                if (v.javaClass.name.startsWith("androidx.datastore") && v !== store) {
                    runCatching { return findStoreFile(v, depth + 1) }
                }
            }
            cls = cls.superclass
        }
        throw AssertionError("could not locate the live DataStore file on " + store.javaClass)
    }

    @Before
    fun setUp() = runBlocking { context.playlistDataStore.edit { it.clear() }; Unit }

    @After
    fun tearDown() = runBlocking {
        if (storeTmp.isDirectory) storeTmp.delete()
        context.playlistDataStore.edit { it.clear() }
        Unit
    }

    private suspend fun rawJson(): String = context.playlistDataStore.data.first()[key] ?: "[]"

    /**
     * TA1 (what tested): Imports a playlist `[A,B,A,N,G]` (a Ghost last) through the real repository, calls the
     *   real `cullDuplicates(id, drop = {N}, collapse = {A})`, and reads the playlist back from the DataStore:
     *   the result is `Applied` and the persisted entries equal `[A,B,G]`. A second call with the same arguments
     *   over the now-clean list returns `Unchanged` and leaves the persisted JSON text byte-identical; a call
     *   naming an unknown playlist id also returns `Unchanged`.
     * TA2 (user-observable): tapping Apply in Clean Up Duplicates leaves the playlist, when reopened, with each
     *   repeated track once (the first copy) and the lesser cross-file copy gone; tapping it on a clean list
     *   changes nothing.
     * TA3 (semantics): campaign doc B2 (one `edit{}` over the pure transform, write skipped on no change, result
     *   mapping Applied/Unchanged) and library.L1 (the persisted removal is exactly the previewed one).
     */
    @Test
    fun `cullDuplicates persists the transform and reports Applied, then Unchanged when clean`() = runBlocking {
        val repository = PlaylistRepository(context)
        val ghost = PlaylistEntry.Ghost("/old/x.flac", "X", "Y")
        val made = repository.importPlaylist(
            "Mix",
            listOf(
                PlaylistEntry.Resolved(1), PlaylistEntry.Resolved(2), PlaylistEntry.Resolved(1),
                PlaylistEntry.Resolved(9), ghost,
            ),
        )

        val first = repository.cullDuplicates(made.id, setOf(9L), setOf(1L))

        assertEquals(CullResult.Applied, first)
        assertEquals(
            listOf(PlaylistEntry.Resolved(1), PlaylistEntry.Resolved(2), ghost),
            repository.playlists.first().single().entries,
        )

        val jsonBefore = rawJson()
        assertEquals(CullResult.Unchanged, repository.cullDuplicates(made.id, setOf(9L), setOf(1L)))
        assertEquals(jsonBefore, rawJson())
        assertEquals(CullResult.Unchanged, repository.cullDuplicates("no-such-playlist", setOf(9L), setOf(1L)))
        assertEquals(jsonBefore, rawJson())
    }

    /**
     * TA1 (what tested): With a playlist holding a repeat persisted, makes the store unwritable by standing a
     *   directory at DataStore's temp-file path, then calls the real `cullDuplicates` (which must write);
     *   asserts the call RETURNS `Failed` instead of throwing, then removes the obstruction and asserts the
     *   persisted playlist is exactly as before (nothing written) and that the store still serves reads.
     * TA2 (user-observable): if saving the cleanup fails, the app does not crash and the playlist is left as it
     *   was; the listener simply finds nothing changed on reopening.
     * TA3 (semantics): campaign doc B2 / Ruling F4 (any failure is answered `Failed`, no exception escapes
     *   `viewModelScope`; nothing shown) and the `reorderPlaylists` failure shape it follows (Arrayed Shelf).
     */
    @Test
    fun `a store failure answers Failed, escapes nothing and leaves the playlist unchanged`() = runBlocking {
        val repository = PlaylistRepository(context)
        val made = repository.importPlaylist(
            "Mix",
            listOf(PlaylistEntry.Resolved(1), PlaylistEntry.Resolved(1)),
        )
        val jsonBefore = rawJson()
        assertTrue("obstruction failed: " + storeTmp + " parent=" + storeTmp.parentFile?.list()?.toList() + " exists=" + storeTmp.exists(), storeTmp.mkdirs())

        val result = repository.cullDuplicates(made.id, emptySet(), setOf(1L))

        assertEquals(CullResult.Failed, result)
        storeTmp.delete()
        assertEquals(jsonBefore, rawJson())
        assertEquals(
            listOf(PlaylistEntry.Resolved(1), PlaylistEntry.Resolved(1)),
            repository.playlists.first().single().entries,
        )
    }
}
