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
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * Round-trip proof for [TlsPinDao] — Native Tongues G2, Gate A ("The
 * Divided Trust"), R-G2-3. `memory/proposed/
 * campaign_rite_of_the_second_tongue.md` §2.5 R-G2-3.
 *
 * Same in-memory Room + Robolectric pattern as [ServerEndpointDossierDaoTest].
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class TlsPinDaoTest {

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
    fun `byServerId returns null before any pin is recorded`() = runBlocking {
        val dao = db.tlsPinDao()
        assertNull(dao.byServerId("srv-1"))
    }

    @Test
    fun `first recordOrConfirmPin creates a row with firstSeenAtMs equal to lastConfirmedAtMs`() = runBlocking {
        val dao = db.tlsPinDao()

        dao.recordOrConfirmPin("srv-1", "AA:BB:CC", 1_000L)

        val result = dao.byServerId("srv-1")
        assertEquals("srv-1", result!!.serverId)
        assertEquals("AA:BB:CC", result.spkiSha256)
        assertEquals(1_000L, result.firstSeenAtMs)
        assertEquals(1_000L, result.lastConfirmedAtMs)
    }

    @Test
    fun `a second recordOrConfirmPin for the SAME serverId with the SAME fingerprint bumps lastConfirmedAtMs only`() = runBlocking {
        val dao = db.tlsPinDao()
        dao.recordOrConfirmPin("srv-1", "AA:BB:CC", 1_000L)

        dao.recordOrConfirmPin("srv-1", "AA:BB:CC", 5_000L)

        val result = dao.byServerId("srv-1")
        assertEquals(1_000L, result!!.firstSeenAtMs)
        assertEquals(5_000L, result.lastConfirmedAtMs)
        assertEquals("AA:BB:CC", result.spkiSha256)
    }

    @Test
    fun `a re-confirm with a ROTATED fingerprint overwrites spkiSha256 but preserves firstSeenAtMs`() = runBlocking {
        val dao = db.tlsPinDao()
        dao.recordOrConfirmPin("srv-1", "AA:BB:CC", 1_000L)

        // Settings/enroll re-confirm path (rung 4's cure) — user explicitly
        // accepts a new certificate (Docker cert-regen, genuine rotation).
        dao.recordOrConfirmPin("srv-1", "DD:EE:FF", 9_000L)

        val result = dao.byServerId("srv-1")
        assertEquals("DD:EE:FF", result!!.spkiSha256)
        assertEquals(1_000L, result.firstSeenAtMs)
        assertEquals(9_000L, result.lastConfirmedAtMs)
    }

    @Test
    fun `distinct serverIds are independent rows`() = runBlocking {
        val dao = db.tlsPinDao()
        dao.recordOrConfirmPin("srv-1", "AA:BB:CC", 1_000L)
        dao.recordOrConfirmPin("srv-2", "11:22:33", 2_000L)

        assertEquals("AA:BB:CC", dao.byServerId("srv-1")!!.spkiSha256)
        assertEquals("11:22:33", dao.byServerId("srv-2")!!.spkiSha256)
    }

    @Test
    fun `deleteForServer purges only that serverId's pin`() = runBlocking {
        val dao = db.tlsPinDao()
        dao.recordOrConfirmPin("srv-1", "AA:BB:CC", 1_000L)
        dao.recordOrConfirmPin("srv-2", "11:22:33", 2_000L)

        dao.deleteForServer("srv-1")

        assertNull(dao.byServerId("srv-1"))
        assertEquals("11:22:33", dao.byServerId("srv-2")!!.spkiSha256)
    }

    // =========================================================================
    // deleteOrphans -- Rite of the Walked Seam, Gate 5, Cure 4 (P2-9)
    // =========================================================================

    @Test
    fun `deleteOrphans purges a pin whose serverId is not in the enrolled set`() = runBlocking {
        val dao = db.tlsPinDao()
        // Simulates a pin written by preWriteConfirmedPinIfNeeded whose
        // enrollment never committed -- there is no ServerEnrollmentDao row
        // for "orphan-srv" at all, so deleteForServer's own caller
        // (unenroll) can never reach this row.
        dao.recordOrConfirmPin("orphan-srv", "AA:BB:CC", 1_000L)

        dao.deleteOrphans(emptyList())

        assertNull(dao.byServerId("orphan-srv"))
    }

    @Test
    fun `deleteOrphans leaves an enrolled serverId's pin untouched`() = runBlocking {
        val dao = db.tlsPinDao()
        dao.recordOrConfirmPin("enrolled-srv", "AA:BB:CC", 1_000L)
        dao.recordOrConfirmPin("orphan-srv", "11:22:33", 2_000L)

        dao.deleteOrphans(listOf("enrolled-srv"))

        assertEquals("AA:BB:CC", dao.byServerId("enrolled-srv")!!.spkiSha256)
        assertNull(dao.byServerId("orphan-srv"))
    }

    @Test
    fun `deleteOrphans with a non-empty enrolledIds list against an empty pin table is a no-op`() = runBlocking {
        val dao = db.tlsPinDao()

        dao.deleteOrphans(listOf("srv-1"))

        assertNull(dao.byServerId("srv-1"))
    }

    @Test
    fun `deleteOrphans with an EMPTY enrolledIds list against a non-empty pin table purges every row`() = runBlocking {
        // Documents the "NOT IN ()" edge named in TlsPinDao.deleteOrphans's
        // own KDoc (cure-wave-2 Cure D): SQLite evaluates `serverId NOT IN
        // ()` TRUE for every row, so an empty enrolledIds list is not a
        // no-op -- it purges ALL tls_pin rows. Correct: zero enrolled
        // servers means every pin is, by definition, an orphan.
        val dao = db.tlsPinDao()
        dao.recordOrConfirmPin("srv-1", "AA:BB:CC", 1_000L)
        dao.recordOrConfirmPin("srv-2", "11:22:33", 2_000L)

        dao.deleteOrphans(emptyList())

        assertNull(dao.byServerId("srv-1"))
        assertNull(dao.byServerId("srv-2"))
    }
}
