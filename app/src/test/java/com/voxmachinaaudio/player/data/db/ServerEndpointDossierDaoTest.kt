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

package com.voxmachinaaudio.player.data.db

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
 * Round-trip proof for [ServerEndpointDossierDao] — Rite of the Opened Gate,
 * Native Tongues G0, Clave C (deliverable f). `memory/proposed/
 * crusade_of_the_native_tongues.md` §G0.
 *
 * Same in-memory Room + Robolectric pattern as
 * [com.voxmachinaaudio.player.data.loudness.LoudnessMeasurementDaoTest].
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class ServerEndpointDossierDaoTest {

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

    @Test
    fun `byKey returns null before any witness`() = runBlocking {
        val dao = db.serverEndpointDossierDao()
        assertNull(dao.byKey("srv-1", "stream"))
    }

    @Test
    fun `first recordWitness creates a row with witnessCount 1`() = runBlocking {
        val dao = db.serverEndpointDossierDao()

        dao.recordWitness(
            serverId = "srv-1",
            lane = ServerLane.SUBSONIC,
            endpointClass = "stream",
            serverVersionOrBuild = "1.16.1",
            rangeSupported = true,
            attestationSource = AttestationSource.LIVE_PROBE,
            attestedAtMs = 1_000L,
        )

        val result = dao.byKey("srv-1", "stream")
        assertEquals("srv-1", result!!.serverId)
        assertEquals(ServerLane.SUBSONIC, result.lane)
        assertEquals("stream", result.endpointClass)
        assertEquals("1.16.1", result.serverVersionOrBuild)
        assertEquals(true, result.rangeSupported)
        assertEquals(AttestationSource.LIVE_PROBE, result.attestationSource)
        assertEquals(1_000L, result.lastAttestedAtMs)
        assertEquals(1, result.witnessCount)
    }

    @Test
    fun `a second recordWitness for the SAME key increments witnessCount and overwrites the verdict`() = runBlocking {
        val dao = db.serverEndpointDossierDao()
        dao.recordWitness(
            serverId = "srv-1",
            lane = ServerLane.SUBSONIC,
            endpointClass = "stream",
            serverVersionOrBuild = "1.16.0",
            rangeSupported = false,
            attestationSource = AttestationSource.INFERRED_200_FALLBACK,
            attestedAtMs = 1_000L,
        )

        dao.recordWitness(
            serverId = "srv-1",
            lane = ServerLane.SUBSONIC,
            endpointClass = "stream",
            serverVersionOrBuild = "1.16.1",
            rangeSupported = true,
            attestationSource = AttestationSource.LIVE_PROBE,
            attestedAtMs = 2_000L,
        )

        val result = dao.byKey("srv-1", "stream")
        assertEquals(2, result!!.witnessCount)
        assertEquals("1.16.1", result.serverVersionOrBuild)
        assertEquals(true, result.rangeSupported)
        assertEquals(AttestationSource.LIVE_PROBE, result.attestationSource)
        assertEquals(2_000L, result.lastAttestedAtMs)
    }

    @Test
    fun `distinct endpointClass values for the SAME serverId are independent rows`() = runBlocking {
        val dao = db.serverEndpointDossierDao()
        dao.recordWitness("srv-1", ServerLane.SUBSONIC, "stream", null, true, AttestationSource.LIVE_PROBE, 1_000L)
        dao.recordWitness("srv-1", ServerLane.SUBSONIC, "download", null, false, AttestationSource.LIVE_PROBE, 1_500L)

        val stream = dao.byKey("srv-1", "stream")
        val download = dao.byKey("srv-1", "download")

        assertEquals(true, stream!!.rangeSupported)
        assertEquals(false, download!!.rangeSupported)
        assertEquals(1, stream.witnessCount)
        assertEquals(1, download.witnessCount)
    }

    @Test
    fun `rangeSupported null persists as an honest unknown, distinct from false`() = runBlocking {
        val dao = db.serverEndpointDossierDao()
        dao.recordWitness("srv-1", ServerLane.JELLYFIN, "audio-stream", "10.8.0", null, AttestationSource.INFERRED_200_FALLBACK, 1_000L)

        val result = dao.byKey("srv-1", "audio-stream")
        assertNull(result!!.rangeSupported)
    }

    @Test
    fun `allForServer returns every witnessed endpoint class, none for other servers`() = runBlocking {
        val dao = db.serverEndpointDossierDao()
        dao.recordWitness("srv-1", ServerLane.SUBSONIC, "stream", null, true, AttestationSource.LIVE_PROBE, 1_000L)
        dao.recordWitness("srv-1", ServerLane.SUBSONIC, "download", null, true, AttestationSource.LIVE_PROBE, 1_000L)
        dao.recordWitness("srv-2", ServerLane.PLEX, "stream", null, true, AttestationSource.LIVE_PROBE, 1_000L)

        val forSrv1 = dao.allForServer("srv-1")

        assertEquals(2, forSrv1.size)
        assertEquals(setOf("stream", "download"), forSrv1.map { it.endpointClass }.toSet())
    }

    @Test
    fun `deleteForServer purges every row for that serverId, none other`() = runBlocking {
        val dao = db.serverEndpointDossierDao()
        dao.recordWitness("srv-1", ServerLane.SUBSONIC, "stream", null, true, AttestationSource.LIVE_PROBE, 1_000L)
        dao.recordWitness("srv-2", ServerLane.PLEX, "stream", null, true, AttestationSource.LIVE_PROBE, 1_000L)

        dao.deleteForServer("srv-1")

        assertTrue(dao.allForServer("srv-1").isEmpty())
        assertEquals(1, dao.allForServer("srv-2").size)
    }
}
