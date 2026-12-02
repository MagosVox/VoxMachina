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

package com.voxmachinaaudio.player.audio.scrobble.db

import androidx.room.Room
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
 * Round-trip proof for [PendingScrobbleEntity.nativeSongId] and the
 * dead-letter surface ([ScrobbleDao.markDeadLettered], [ScrobbleDao.getAll],
 * [ScrobbleDao.getDeadLettered]) — Rite of the First Tongue Gate A, R-G1-6
 * (`memory/proposed/campaign_rite_of_the_first_tongue.md` §2, NT-I13).
 *
 * Same in-memory Room + Robolectric pattern as
 * [com.voxmachinaaudio.player.data.loudness.LoudnessMeasurementDaoTest].
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class ScrobbleDaoDeadLetterTest {

    private lateinit var db: ScrobbleDatabase
    private lateinit var dao: ScrobbleDao

    @Before
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())

        db = Room.inMemoryDatabaseBuilder(
            RuntimeEnvironment.getApplication(),
            ScrobbleDatabase::class.java,
        )
            .fallbackToDestructiveMigration()
            .allowMainThreadQueries()
            .build()
        dao = db.scrobbleDao()
    }

    @After
    fun tearDown() {
        if (::db.isInitialized) db.close()
        Dispatchers.resetMain()
    }

    private fun row(
        serviceId: String = "lastfm",
        nativeSongId: String? = null,
    ) = PendingScrobbleEntity(
        serviceId = serviceId,
        artist = "Artist",
        trackTitle = "Track",
        album = null,
        albumArtist = null,
        durationMs = 200_000L,
        trackNumber = null,
        mbid = null,
        timestampMs = System.currentTimeMillis(),
        nativeSongId = nativeSongId,
    )

    // -------------------------------------------------------------------
    // nativeSongId round-trip
    // -------------------------------------------------------------------

    @Test
    fun `nativeSongId round-trips through insert and getAll`() = runBlocking {
        dao.insert(row(serviceId = "subsonic:server-1", nativeSongId = "catalog-song-42"))

        val all = dao.getAll()

        assertEquals(1, all.size)
        assertEquals("catalog-song-42", all[0].nativeSongId)
    }

    @Test
    fun `nativeSongId defaults to null for Last-fm and ListenBrainz rows`() = runBlocking {
        dao.insert(row(serviceId = "lastfm"))
        dao.insert(row(serviceId = "listenbrainz"))

        val all = dao.getAll()

        assertTrue(all.all { it.nativeSongId == null })
    }

    // -------------------------------------------------------------------
    // Dead-letter surface (NT-I13)
    // -------------------------------------------------------------------

    @Test
    fun `markDeadLettered excludes the row from getAll but does not delete it`() = runBlocking {
        dao.insert(row(serviceId = "spotify"))
        val inserted = dao.getAll().single()

        dao.markDeadLettered(inserted.id, 1_700_000_000_000L)

        assertTrue("Dead-lettered row must not appear in getAll (never resubmitted)", dao.getAll().isEmpty())
        val deadLettered = dao.getDeadLettered()
        assertEquals("Dead-lettered row must remain visible, never deleted", 1, deadLettered.size)
        assertEquals(1_700_000_000_000L, deadLettered[0].deadLetteredAtMs)
        assertEquals(inserted.id, deadLettered[0].id)
    }

    @Test
    fun `deadLetteredAtMs defaults to null for a freshly inserted row`() = runBlocking {
        dao.insert(row())

        val inserted = dao.getAll().single()

        assertNull(inserted.deadLetteredAtMs)
    }

    @Test
    fun `dead-lettered rows never reappear across repeated getAll sweeps`() = runBlocking {
        dao.insert(row(serviceId = "subsonic:server-9"))
        val id = dao.getAll().single().id
        dao.markDeadLettered(id, System.currentTimeMillis())

        // Simulate two more worker sweeps.
        assertTrue(dao.getAll().isEmpty())
        assertTrue(dao.getAll().isEmpty())
    }

    @Test
    fun `getByServiceId remains unfiltered - includes dead-lettered rows for diagnostics`() = runBlocking {
        dao.insert(row(serviceId = "subsonic:server-2"))
        val id = dao.getAll().single().id
        dao.markDeadLettered(id, System.currentTimeMillis())

        val byService = dao.getByServiceId("subsonic:server-2")

        assertEquals(
            "getByServiceId is the diagnostics/visibility surface — deliberately unfiltered",
            1,
            byService.size,
        )
    }

    @Test
    fun `live and dead-lettered rows for the same serviceId coexist correctly`() = runBlocking {
        dao.insert(row(serviceId = "lastfm"))
        dao.insert(row(serviceId = "lastfm"))
        val ids = dao.getAll().map { it.id }
        dao.markDeadLettered(ids[0], System.currentTimeMillis())

        val live = dao.getAll()
        val deadLettered = dao.getDeadLettered()

        assertEquals(1, live.size)
        assertEquals(1, deadLettered.size)
        assertEquals(ids[1], live[0].id)
        assertEquals(ids[0], deadLettered[0].id)
    }
}
