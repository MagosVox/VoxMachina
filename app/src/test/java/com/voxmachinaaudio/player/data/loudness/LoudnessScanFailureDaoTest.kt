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
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * Retry-parking lifecycle round-trip — Rite of the Unbidden Level, Gate 3.
 * `memory/proposed/campaign_rite_of_the_unbidden_level.md` §6.6, INV-17,
 * §16: "retry-parking (after K failures the file is parked and disclosed...
 * excluded from the work list AND the progress denominator)."
 *
 * Covers the full lifecycle: fail -> backoff -> park at K -> excluded from
 * [com.voxmachinaaudio.player.data.db.SongDao.backfillCandidates] ->
 * counted by [LoudnessScanFailureDao.countParked]; and the partial-recovery
 * path ([LoudnessScanFailureDao.clearOnSuccess] resets the ledger).
 *
 * Same in-memory Room + Robolectric pattern as [LoudnessMeasurementDaoTest].
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class LoudnessScanFailureDaoTest {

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
        // Pairs @Before's Dispatchers.setMain() — an unpaired setMain leaks the
        // UnconfinedTestDispatcher as the global Main delegate into whichever
        // test class runs next (see QueueDomainScannerTest for the full writeup).
        Dispatchers.resetMain()
    }

    private fun songEntity(id: Long) = SongEntity(
        id = id,
        title = "Title $id",
        artist = "Artist",
        album = "Album",
        albumId = 1L,
        durationMs = 1000L,
        uri = "content://song/$id",
        albumArtUri = null,
        embeddedArtPath = null,
        artResolved = false,
        canonicalLocation = "loc/$id",
        dateAdded = 0L,
        bitDepth = 16,
        sampleRate = 44_100,
    )

    @Test
    fun `first failure creates a row at failCount 1, not parked`() = runBlocking {
        val dao = db.loudnessScanFailureDao()
        dao.upsert(LoudnessScanFailureEntity(songId = 1L, failCount = 1, lastFailedAtMs = 100L, parked = false))

        val row = dao.findBySongId(1L)
        assertEquals(1, row?.failCount)
        assertEquals(false, row?.parked)
    }

    @Test
    fun `repeated failures increment count and eventually park at the threshold`() = runBlocking {
        val dao = db.loudnessScanFailureDao()
        db.songDao().upsert(listOf(songEntity(1L)))

        var count = 0
        repeat(LoudnessScanFailureEntity.FAILURE_PARK_THRESHOLD) {
            count++
            dao.upsert(
                LoudnessScanFailureEntity(
                    songId = 1L,
                    failCount = count,
                    lastFailedAtMs = 100L * count,
                    parked = LoudnessRetryBackoff.shouldPark(count),
                ),
            )
        }

        val row = dao.findBySongId(1L)
        assertEquals(LoudnessScanFailureEntity.FAILURE_PARK_THRESHOLD, row?.failCount)
        assertTrue("Row must be parked after reaching the threshold", row?.parked == true)
    }

    @Test
    fun `a parked song is excluded from the BACKFILL work list`() = runBlocking {
        db.songDao().upsert(listOf(songEntity(1L)))
        db.loudnessScanFailureDao().upsert(
            LoudnessScanFailureEntity(
                songId = 1L,
                failCount = LoudnessScanFailureEntity.FAILURE_PARK_THRESHOLD,
                lastFailedAtMs = 0L,
                parked = true,
            ),
        )

        val candidates = db.songDao().backfillCandidates()
        assertTrue("A parked song must not appear in the work list", candidates.none { it.id == 1L })
    }

    @Test
    fun `countParked reflects only parked rows`() = runBlocking {
        val dao = db.loudnessScanFailureDao()
        // G2 (I14): countParked joins live songs, so each failure row needs its song.
        db.songDao().upsert(listOf(songEntity(1L), songEntity(2L), songEntity(3L)))
        dao.upsert(LoudnessScanFailureEntity(songId = 1L, failCount = 1, lastFailedAtMs = 0L, parked = false))
        dao.upsert(LoudnessScanFailureEntity(songId = 2L, failCount = 3, lastFailedAtMs = 0L, parked = true))
        dao.upsert(LoudnessScanFailureEntity(songId = 3L, failCount = 3, lastFailedAtMs = 0L, parked = true))

        assertEquals(2, dao.countParked())
    }

    /**
     * TA1: two parked rows, one of whose songs holds a measurement; countParked is 1.
     * TA2: a track parked after failed re-measures keeps its figure and is counted measured, never also
     *   unreadable, so the coverage bar never overstates (Rite of the Tempered Foundation, 2026-11-11).
     * TA3: exact count.
     */
    @Test
    fun `countParked leaves out a parked track that holds a measurement`() = runBlocking {
        val dao = db.loudnessScanFailureDao()
        db.songDao().upsert(listOf(songEntity(1L), songEntity(2L))) // G2 (I14): live songs only
        dao.upsert(LoudnessScanFailureEntity(songId = 1L, failCount = 3, lastFailedAtMs = 0L, parked = true))
        dao.upsert(LoudnessScanFailureEntity(songId = 2L, failCount = 3, lastFailedAtMs = 0L, parked = true))
        db.loudnessMeasurementDao().upsert(
            LoudnessMeasurementEntity(
                songId = 2L, fingerprint = "t|a|1", bitDepth = 16, sampleRate = 44_100, mimeType = "audio/flac",
                fileSize = 1L, integratedLufs = -14.0, truePeakDbtp = -1.0, measuredAtMs = 1L,
                provenance = LoudnessProvenance.SCANNED,
            ),
        )

        assertEquals(1, dao.countParked())
    }

    @Test
    fun `clearOnSuccess resets the ledger entirely (partial-recovery semantics)`() = runBlocking {
        val dao = db.loudnessScanFailureDao()
        dao.upsert(LoudnessScanFailureEntity(songId = 1L, failCount = 2, lastFailedAtMs = 0L, parked = false))

        dao.clearOnSuccess(1L)

        assertNull("A successful measurement must clear the failure row entirely", dao.findBySongId(1L))
    }

    @Test
    fun `clearOnSuccess on a song with no ledger row is a no-op`() = runBlocking {
        val dao = db.loudnessScanFailureDao()
        dao.clearOnSuccess(999L) // must not throw
        assertNull(dao.findBySongId(999L))
    }
}
