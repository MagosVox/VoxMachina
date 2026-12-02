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

package com.voxmachinaaudio.player.data.loudness

import androidx.room.Room
import com.voxmachinaaudio.player.data.db.AppDatabase
import com.voxmachinaaudio.player.data.db.SongEntity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * Rite of the Released Measure G2, I14 (L8): no failure row outlives its song. The ONE Robolectric Room test for the
 * G2 SQL (the shared `BACKFILL_CANDIDATE_FROM_JOINS` join, `deleteOrphans`, `deleteForSongs`) and the reconciler's
 * guarded call. Real in-memory Room.
 *
 * TA1: failure rows are seeded for live and for never-existing songs; each query is run and its result read back.
 * TA2: the unreadable count never includes a track that is gone, and a set-aside row dies with its song (or its file
 *      change) without touching a live song's ledger.
 * TA3: I14; campaign section 6c G2 item 3 (one shared FROM clause; the reconciler's orphan pass, after the
 *      non-empty-library guard).
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class LoudnessFailureOrphanRobolectricTest {

    private lateinit var db: AppDatabase

    @Before
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        db = Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(), AppDatabase::class.java)
            .fallbackToDestructiveMigration().allowMainThreadQueries().build()
    }

    @After
    fun tearDown() {
        if (::db.isInitialized) db.close()
        Dispatchers.resetMain()
    }

    private fun song(id: Long) = SongEntity(
        id = id, title = "Title $id", artist = "Artist", album = "Album", albumId = 1L, durationMs = 1_000L,
        uri = "content://song/$id", albumArtUri = null, embeddedArtPath = null, artResolved = false,
        canonicalLocation = "loc/$id", dateAdded = 0L, bitDepth = 16, sampleRate = 44_100,
    )

    private fun failure(id: Long, parked: Boolean = true) =
        LoudnessScanFailureEntity(songId = id, failCount = if (parked) 3 else 1, lastFailedAtMs = 0L, parked = parked)

    // TA1: parked rows for live songs 1 and 2 and for songs 8 and 9 that do not exist; asserts countParked is 2 (live
    //      only), and that the work-list query and the count agree on the same set.
    @Test
    fun `countParked counts live songs only`() = runBlocking {
        db.songDao().upsert(listOf(song(1L), song(2L)))
        val dao = db.loudnessScanFailureDao()
        listOf(1L, 2L, 8L, 9L).forEach { dao.upsert(failure(it)) }

        assertEquals(2, dao.countParked())
        assertEquals("the parked live songs are out of the work list", emptyList<Long>(), db.songDao().backfillCandidates().map { it.id })
    }

    // TA1: deleteOrphans over live and orphan rows; asserts the orphans are deleted and counted, the live rows stay.
    @Test
    fun `deleteOrphans removes only rows whose song is gone`() = runBlocking {
        db.songDao().upsert(listOf(song(1L)))
        val dao = db.loudnessScanFailureDao()
        listOf(1L, 8L, 9L).forEach { dao.upsert(failure(it, parked = it != 1L)) }

        assertEquals(2, dao.deleteOrphans())
        assertNotNull(dao.findBySongId(1L))
        assertNull(dao.findBySongId(8L))
        assertNull(dao.findBySongId(9L))
        assertEquals("idempotent", 0, dao.deleteOrphans())
    }

    @Test
    fun `deleteForSongs removes exactly the named rows`() = runBlocking {
        db.songDao().upsert(listOf(song(1L), song(2L), song(3L)))
        val dao = db.loudnessScanFailureDao()
        listOf(1L, 2L, 3L).forEach { dao.upsert(failure(it)) }

        dao.deleteForSongs(listOf(1L, 3L))

        assertNull(dao.findBySongId(1L))
        assertNotNull(dao.findBySongId(2L))
        assertNull(dao.findBySongId(3L))
        dao.deleteForSongs(emptyList()) // a guarded no-op, never an SQL error
    }

    // TA1: the reconciler over a non-empty library whose failure ledger holds an orphan; asserts the orphan is deleted.
    //      Then over an EMPTY library (a transient empty snapshot) with orphan rows; asserts nothing is deleted
    //      (the guard returns first). A reconciler built without a failure DAO leaves the ledger alone.
    // TA2: a transient empty snapshot never wipes the ledger; a normal pass cleans it.
    // TA3: I14; "after the non-empty-library guard".
    @Test
    fun `the reconciler deletes orphan failure rows only after the non-empty-library guard`() = runBlocking {
        val dao = db.loudnessScanFailureDao()
        val gen = MutableStateFlow(0L)
        fun reconciler(withDao: Boolean) = LoudnessAnchorReconciler(
            scanGeneration = gen, songDao = db.songDao(), loudnessDao = db.loudnessMeasurementDao(),
            failureDao = if (withDao) dao else null,
        )

        // Empty library: guard returns first, the orphan row survives.
        dao.upsert(failure(8L))
        reconciler(withDao = true).runReconcile()
        assertNotNull("an empty snapshot never wipes the ledger", dao.findBySongId(8L))

        // Non-empty library, but a reconciler without the DAO: ledger untouched.
        db.songDao().upsert(listOf(song(1L)))
        dao.upsert(failure(1L, parked = false))
        reconciler(withDao = false).runReconcile()
        assertNotNull(dao.findBySongId(8L))

        // Non-empty library with the DAO: the orphan goes, the live row stays.
        reconciler(withDao = true).runReconcile()
        assertNull(dao.findBySongId(8L))
        assertNotNull(dao.findBySongId(1L))
    }
}
