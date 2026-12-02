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

package com.voxmachinaaudio.player.ui.viewmodel

import android.content.ContentResolver
import android.content.Context
import android.content.ContextWrapper
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.lifecycle.viewModelScope
import com.voxmachinaaudio.player.data.LibrarySyncManager
import com.voxmachinaaudio.player.data.MediaAnnalist
import com.voxmachinaaudio.player.data.Song
import com.voxmachinaaudio.player.data.db.AppDatabase
import com.voxmachinaaudio.player.data.db.LibraryRootEntity
import com.voxmachinaaudio.player.data.db.SongEntity
import com.voxmachinaaudio.player.data.db.toSong
import com.voxmachinaaudio.player.data.preferences.LibrarySyncRuntimeStore
import com.voxmachinaaudio.player.data.preferences.LibraryUpgradeStateStore
import com.voxmachinaaudio.player.data.sanctum.SanctumWriter
import com.voxmachinaaudio.player.data.scan.CanonicalLocationSynthesizer
import com.voxmachinaaudio.player.data.scan.FirstCriticalPhase
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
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
import java.io.File
import java.util.Collections
import java.util.concurrent.TimeUnit

/**
 * The whole chain of D-RESCAN-GHOST-FLASH, joined end to end: a REAL [LibrarySyncManager] running its real
 * `fullRescan()` over a real Room database; the real `availableSongs()` flow, mapped as production maps it
 * (`RootKeyedRow.toSong()`, the no-unreachable-root fast path); the real [PlaybackViewModel.startLibraryCollector]
 * fed that flow and the real manager's window flag and epoch. Nothing but the MediaStore query seams is faked.
 *
 * The rescan's table passes through four states: the three seeded songs, the wipe (empty), the first burst
 * (one song: sync()'s own MediaStore upsert), and the refill (all three). A DAO wrapper holds `sync()` after the
 * first burst until the view model has published that part-refilled list, then lands the other two songs, so the
 * partial list is genuinely observed. The SAF burst is not producible without a document tree, so the second
 * burst is landed by the wrapper at the same point in `sync()`; the chain under test is the same.
 *
 * Two unconfined observers record, by the end of the collector's step, the library list when ready turns true and
 * the ready flag when the list changes. Main is unconfined, so the collector runs on Room's own threads; the
 * `Dispatchers.Unconfined` observers resume only after the collector's whole step, so they see post-step state, not
 * the order of writes within a step. That drop-before-write order within a step is held by
 * `PlaybackViewModelLibrarySongsReadyTest` (StandardTestDispatcher) and the grep order-pin in
 * `RestoredGhostFlashWiringGrepTest`.
 *
 * -- Test Attestation (Doctrine/test_attestation_charter.md) --
 * TA1 (mechanical): see the test's asserted behavior.
 * TA2 (user-observable): a playlist page open while Settings' full rescan runs never reads the half-refilled
 *   library as the listener's library, and does read the finished one once the rescan is over.
 * TA3 (invariant): the Regent's never-hide-the-truth axiom (project memory `feedback_never_hide_the_truth.md`;
 *   Borne Scroll rite doc section 10.11), joined across the layers: the regex pins and the per-layer tests each hold
 *   one link, and this holds the chain.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = android.app.Application::class)
class RescanReadyEndToEndTest {

    private lateinit var db: AppDatabase
    private lateinit var tempDir: File
    private val musicPrefix = "/storage/emulated/0/Music"

    @Suppress("DEPRECATION")
    @Before
    fun setUp() = runBlocking {
        // a class earlier in this fork may have left the singleton open
        SanctumWriter.resetForTest()
        AppDatabase.resetForTest()
        Dispatchers.setMain(UnconfinedTestDispatcher())
        db = AppDatabase.getInstance(RuntimeEnvironment.getApplication())
        withContext(Dispatchers.IO) { db.clearAllTables() }
        tempDir = createTempDir("rescan_e2e")
        db.libraryRootDao().add(
            LibraryRootEntity(
                treeUri = "content://com.android.externalstorage.documents/tree/primary%3AMusic",
                displayName = "Music",
                authority = CanonicalLocationSynthesizer.EXTERNAL_STORAGE_AUTHORITY,
                grantedAt = 0L,
            ),
        )
        if (!FirstCriticalPhase.complete.isCompleted) FirstCriticalPhase.complete.complete(Unit)
    }

    @After
    fun tearDown() = runBlocking {
        Dispatchers.resetMain()
        withContext(Dispatchers.IO) { db.clearAllTables() }
        tempDir.deleteRecursively()
        SanctumWriter.resetForTest()
        AppDatabase.resetForTest()
    }

    private fun makeContext(): Context = object : ContextWrapper(RuntimeEnvironment.getApplication()) {
        override fun getCacheDir(): File = tempDir
        override fun getContentResolver(): ContentResolver = object : ContentResolver(null) {}
        override fun getExternalFilesDirs(type: String?): Array<File?> = emptyArray()
    }

    private fun seed(id: Long) = SongEntity(
        id = id,
        title = "Title_$id",
        artist = "Artist",
        album = "Album",
        albumId = 0L,
        durationMs = 180_000L,
        uri = "content://media/external/audio/media/$id",
        albumArtUri = null,
        embeddedArtPath = null,
        artResolved = false,
        canonicalLocation = musicPrefix,
        fileName = "track$id.flac",
        dateAdded = 0L,
        dateModified = 1000L + id,
        bitDepth = 16,
        sampleRate = 44_100,
        mimeType = "audio/flac",
        sourceType = SongEntity.SOURCE_MEDIASTORE,
    )

    /**
     * The real DAO, except that once sync()'s FIRST upsert (the MediaStore burst, one song) has landed it waits until
     * the view model has published that part-refilled list, and then lands the rest of the library (standing in for
     * the SAF burst), exactly as the filesystem leg lands its rows after the MediaStore leg.
     */
    private inner class HookedDao(
        private val real: com.voxmachinaaudio.player.data.db.SongDao,
        private val all: List<SongEntity>,
        private val vm: PlaybackViewModel,
    ) : com.voxmachinaaudio.player.data.db.SongDao by real {
        private var burst = 0

        override suspend fun upsert(songs: List<SongEntity>) {
            real.upsert(songs)
            if (burst++ == 0) {
                awaitUntil("the part-refilled list to be published") { vm.allSongsUnfiltered.value.map(Song::id) == listOf(all[0].id) }
                real.upsert(all.drop(1))
            }
        }
    }

    private fun awaitUntil(what: String, state: () -> String = { "" }, condition: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20)
        while (!condition()) {
            if (System.nanoTime() > deadline) throw AssertionError("timed out waiting for $what; ${state()}")
            Thread.sleep(10)
        }
    }

    /**
     * TA1: Seeds three songs; starts the real collector over the real Room flow with the real manager's window and
     *   epoch; runs the real `fullRescan()`, whose MediaStore burst lands one song (the wipe having emptied the table
     *   first) and, once the view model has published that part-refilled list, a second burst lands the other two;
     *   waits for the chain to settle. Asserts: the one-song list was published with ready false by the end of the
     *   collector's step that wrote it; ready was never true while the window flag was up, nor over a list of fewer
     *   than three songs; exactly one window was opened; and after the rescan ready is true over the final three songs
     *   with the window closed. The order within a step (ready dropped before the list is written) is not observed
     *   here; it is held by `PlaybackViewModelLibrarySongsReadyTest` (StandardTestDispatcher) and the grep order-pin.
     * TA2: See the class note: no false "unavailable" from a half-refilled library, and the page is released with the
     *   finished library.
     * TA3: See the class note.
     */
    @Test
    fun `ready is never true over a list read inside the rebuild window and is true over the final list after it`() {
        val songs = listOf(1L, 2L, 3L).map { seed(it) }
        runBlocking { db.songDao().upsert(songs) }

        lateinit var manager: LibrarySyncManager
        val vm = PlaybackViewModel()
        manager = object : LibrarySyncManager(
            ctx = makeContext(),
            songDao = HookedDao(db.songDao(), songs, vm),
            mediaAnnalist = object : MediaAnnalist() {
                override suspend fun buildFromMediaStoreSeed(mediaStoreSongEntity: SongEntity): SongEntity = mediaStoreSongEntity
            },
            upgradeStateStore = LibraryUpgradeStateStore(
                PreferenceDataStoreFactory.create(produceFile = { File(tempDir, "up_${System.nanoTime()}.preferences_pb") }),
            ),
            librarySyncRuntimeStore = LibrarySyncRuntimeStore(
                PreferenceDataStoreFactory.create(produceFile = { File(tempDir, "rt_${System.nanoTime()}.preferences_pb") }),
            ).also { runBlocking { it.setLastSeenMediaStoreVersionMap(mapOf("external" to "stable")) } },
            sdkInt = 33,
        ) {
            // MediaStore reports ONE song: sync()'s own first burst inserts it (the second burst is HookedDao's).
            override fun queryMediaStoreIdModified(): Map<Long, Long> = mapOf(songs[0].id to songs[0].dateModified)
            override suspend fun queryMediaStoreSongs(ids: Set<Long>): List<SongEntity> = songs.filter { it.id in ids && it.id == songs[0].id }
            override suspend fun acquireMediaStoreVersionMap(): VersionAcquisition =
                VersionAcquisition(mapOf("external" to "stable"), false)
        }

        // Observers: they see the state by the end of the collector's step, not the order within it.
        val readyEvents = Collections.synchronizedList(mutableListOf<Triple<List<Long>, Boolean, Long>>())
        val listEvents = Collections.synchronizedList(mutableListOf<Pair<List<Long>, Boolean>>())
        val scope = CoroutineScope(Dispatchers.Unconfined)
        val observers: List<Job> = listOf(
            scope.launch {
                vm.librarySongsReady.collect {
                    if (it) readyEvents += Triple(vm.allSongsUnfiltered.value.map(Song::id).sorted(), manager.tableRebuilding.value, manager.tableRebuildEpoch)
                }
            },
            scope.launch {
                vm.allSongsUnfiltered.collect { listEvents += vm.allSongsUnfiltered.value.map(Song::id).sorted() to vm.librarySongsReady.value }
            },
        )

        vm.startLibraryCollector(
            source = {
                db.songDao().availableSongs().map { rows ->
                    val all = rows.map { it.toSong() }
                    all to all
                }
            },
            rebuilding = manager.tableRebuilding,
            epoch = { manager.tableRebuildEpoch },
        )

        awaitUntil("the pre-rescan read") { vm.librarySongsReady.value && vm.allSongsUnfiltered.value.size == 3 }
        val epochBefore = manager.tableRebuildEpoch
        readyEvents.clear()
        listEvents.clear()

        runBlocking { manager.fullRescan() }

        awaitUntil("ready over the final list", { "ready=${vm.librarySongsReady.value} list=${vm.allSongsUnfiltered.value.map(Song::id)} rebuilding=${manager.tableRebuilding.value} lists=$listEvents ready=$readyEvents" }) { vm.librarySongsReady.value && vm.allSongsUnfiltered.value.size == 3 && !manager.tableRebuilding.value }
        // Let any in-flight emission land before judging.
        Thread.sleep(300)

        assertEquals("one window was opened by the rescan", epochBefore + 1, manager.tableRebuildEpoch)
        assertFalse(manager.tableRebuilding.value)
        assertTrue("ready is true after the rescan", vm.librarySongsReady.value)
        assertEquals(listOf(1L, 2L, 3L), vm.allSongsUnfiltered.value.map(Song::id).sorted())

        val partial = synchronized(listEvents) { listEvents.filter { it.first.size < 3 } }
        assertTrue("the half-refilled list was published (and so the chain really saw it): $listEvents", partial.any { it.first == listOf(1L) })
        assertTrue("ready was already false when each part-refilled list was written: $partial", partial.none { it.second })
        val readyEv = synchronized(readyEvents) { readyEvents.toList() }
        assertTrue("ready was never true while the window flag was up: $readyEv", readyEv.none { it.second })
        assertTrue("ready was never true over a list of fewer than three songs: $readyEv", readyEv.none { it.first.size < 3 })
        assertTrue("ready came true again after the window, over the final list: $readyEv", readyEv.any { it.first == listOf(1L, 2L, 3L) })

        observers.forEach { it.cancel() }
        vm.viewModelScope.cancel()
    }
}
