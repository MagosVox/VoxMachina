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

package com.voxmachinaaudio.player.data.enrichment

import androidx.room.Room
import com.voxmachinaaudio.player.data.db.AppDatabase
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * [EnrichmentDao.reanchorGuarded] — Rite of the Attested Identity, Gate 5
 * Phase C (§6A step 8, INV-9 leg 2). `memory/proposed/
 * campaign_rite_of_the_attested_identity.md` §6A, §7 INV-9, §11 G5 Phase C.
 *
 * Same in-memory Room + Robolectric pattern as
 * [com.voxmachinaaudio.player.data.loudness.LoudnessMeasurementDaoTest]'s
 * own [com.voxmachinaaudio.player.data.loudness.LoudnessMeasurementDao.remapOne]
 * coverage — this suite mirrors that one's collision-guard shape exactly.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class EnrichmentDaoReanchorGuardedTest {

    private lateinit var db: AppDatabase

    @Before
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        db = Room.inMemoryDatabaseBuilder(
            RuntimeEnvironment.getApplication(),
            AppDatabase::class.java,
        )
            .fallbackToDestructiveMigration()
            .allowMainThreadQueries()
            .build()
    }

    @After
    fun tearDown() {
        if (::db.isInitialized) db.close()
        Dispatchers.resetMain()
    }

    private fun row(songId: Long, backup: String = "blob-$songId") = EnrichmentEntity(
        songId = songId,
        fingerprint = "a song|an artist|180000",
        bitDepth = 16,
        sampleRate = 44100,
        mimeType = "audio/flac",
        fileSize = 40_000_000L,
        backupTagBlob = backup.toByteArray(),
        backupCapturedAtMs = 1_000L,
    )

    @Test
    fun `reanchor to a free destination applies and re-keys the row`() = runBlocking {
        val dao = db.enrichmentDao()
        db.seedEnrichment(row(songId = 1L))

        val applied = dao.reanchorGuarded(oldSongId = 1L, newSongId = 2L)

        assertTrue(applied)
        assertNull(dao.findBySongId(1L))
        assertNotNull(dao.findBySongId(2L))
        assertEquals(2L, dao.findBySongId(2L)!!.songId)
    }

    @Test
    fun `reanchor onto an already-occupied destination is skipped, never throws`() = runBlocking {
        val dao = db.enrichmentDao()
        db.seedEnrichment(row(songId = 1L, backup = "stale"))
        db.seedEnrichment(row(songId = 2L, backup = "fresh")) // a concurrent writer's own row

        val applied = dao.reanchorGuarded(oldSongId = 1L, newSongId = 2L)

        assertFalse(applied)
        // Neither row was disturbed: the stale row stays at its own id, the
        // fresh destination row is untouched — never overwritten, never an
        // SQLiteConstraintException surfaced to the caller.
        assertNotNull(dao.findBySongId(1L))
        assertEquals("fresh", String(dao.readBackupTagBlob(2L)!!))
    }

    @Test
    fun `oldSongId equal to newSongId is never treated as a collision`() = runBlocking {
        val dao = db.enrichmentDao()
        db.seedEnrichment(row(songId = 5L))

        val applied = dao.reanchorGuarded(oldSongId = 5L, newSongId = 5L)

        assertTrue(applied)
        assertNotNull(dao.findBySongId(5L))
    }

    @Test
    fun `reanchor of a nonexistent row is a safe no-op`() = runBlocking {
        val dao = db.enrichmentDao()
        val applied = dao.reanchorGuarded(oldSongId = 99L, newSongId = 100L)
        assertTrue(applied) // no destination collision; the UPDATE simply matches zero rows
        assertNull(dao.findBySongId(99L))
        assertNull(dao.findBySongId(100L))
    }
}
