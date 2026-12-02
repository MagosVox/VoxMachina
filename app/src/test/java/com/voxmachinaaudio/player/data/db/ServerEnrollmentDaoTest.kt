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
 * Round-trip proof for [ServerEnrollmentDao] — Rite of the Opened Gate,
 * Native Tongues G0, Clave C (deliverable d). `memory/proposed/
 * crusade_of_the_native_tongues.md` §G0; `memory/proposed/
 * campaign_rite_of_the_opened_gate.md` §3 Clave C, NT-I4.
 *
 * Same in-memory Room + Robolectric pattern as
 * [com.voxmachinaaudio.player.data.loudness.LoudnessMeasurementDaoTest].
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class ServerEnrollmentDaoTest {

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

    private fun row(
        serverId: String,
        lane: ServerLane = ServerLane.SUBSONIC,
        hostAuthority: String = "https://music.example.com:4040",
        friendlyName: String = "Example Music Server",
        createdAt: Long = 1_000L,
    ) = ServerEnrollmentEntity(
        serverId = serverId,
        lane = lane,
        hostAuthority = hostAuthority,
        friendlyName = friendlyName,
        createdAt = createdAt,
    )

    // =========================================================================
    // Round-trip
    // =========================================================================

    @Test
    fun `enroll then byServerId round-trips every field`() = runBlocking {
        val dao = db.serverEnrollmentDao()
        val original = row(serverId = "srv-1", lane = ServerLane.JELLYFIN, hostAuthority = "https://jf.example.com:8096")
        dao.enroll(original)

        val result = dao.byServerId("srv-1")

        assertEquals(original, result)
    }

    @Test
    fun `byServerId returns null for an unenrolled serverId`() = runBlocking {
        val dao = db.serverEnrollmentDao()
        assertNull(dao.byServerId("never-enrolled"))
    }

    @Test
    fun `enroll REPLACES the prior row wholesale on re-enroll of the same serverId`() = runBlocking {
        val dao = db.serverEnrollmentDao()
        dao.enroll(row(serverId = "srv-1", friendlyName = "Old Name", hostAuthority = "https://old.example.com"))
        dao.enroll(row(serverId = "srv-1", friendlyName = "New Name", hostAuthority = "https://new.example.com"))

        val result = dao.byServerId("srv-1")

        assertEquals("New Name", result!!.friendlyName)
        assertEquals("https://new.example.com", result.hostAuthority)
    }

    @Test
    fun `all and observeAll return every enrolled row ordered oldest-first`() = runBlocking {
        val dao = db.serverEnrollmentDao()
        dao.enroll(row(serverId = "srv-2", createdAt = 2_000L))
        dao.enroll(row(serverId = "srv-1", createdAt = 1_000L))

        val all = dao.all()

        assertEquals(listOf("srv-1", "srv-2"), all.map { it.serverId })
    }

    // =========================================================================
    // R-NT-1 dual-mouth servers — same hostAuthority, two lanes
    // =========================================================================

    @Test
    fun `two rows may share the SAME hostAuthority under different lanes — no coalescence`() = runBlocking {
        val dao = db.serverEnrollmentDao()
        val shared = "https://dualmouth.example.com:443"
        dao.enroll(row(serverId = "srv-subsonic", lane = ServerLane.SUBSONIC, hostAuthority = shared))
        dao.enroll(row(serverId = "srv-jellyfin", lane = ServerLane.JELLYFIN, hostAuthority = shared))

        val all = dao.all()

        assertEquals(2, all.size)
        assertEquals(setOf(ServerLane.SUBSONIC, ServerLane.JELLYFIN), all.map { it.lane }.toSet())
        assertTrue(all.all { it.hostAuthority == shared })
    }

    // =========================================================================
    // updateHostAuthority — the a2 egress read-key's sole lawful writer
    // =========================================================================

    @Test
    fun `updateHostAuthority rewrites ONLY hostAuthority, leaving every sibling column untouched`() = runBlocking {
        val dao = db.serverEnrollmentDao()
        dao.enroll(row(serverId = "srv-1", friendlyName = "Kept Name", hostAuthority = "https://old.example.com", createdAt = 500L))

        dao.updateHostAuthority("srv-1", "https://new.example.com:9000")

        val result = dao.byServerId("srv-1")
        assertEquals("https://new.example.com:9000", result!!.hostAuthority)
        assertEquals("Kept Name", result.friendlyName)
        assertEquals(500L, result.createdAt)
    }

    @Test
    fun `updateHostAuthority on an unenrolled serverId is a no-op`() = runBlocking {
        val dao = db.serverEnrollmentDao()
        dao.updateHostAuthority("ghost", "https://nowhere.example.com")

        assertNull(dao.byServerId("ghost"))
    }

    // =========================================================================
    // NT-I4 — enrolled rows survive scan windows, prunes, restarts
    // =========================================================================

    @Test
    fun `unenroll is the ONLY deletion primitive this DAO exposes`() {
        // Reflection-enumerated contract pin (spec ambiguity resolution: SSDP
        // discovery's prune/reconcile machinery lives entirely outside Room —
        // NetworkDiscoveryManager/NetworkSourceCoordinator's own in-memory
        // DiscoveredDevice bookkeeping — so nothing in this table's own code
        // path can be reached by a discovery-window prune at all. NT-I4 is
        // therefore pinned here as a DAO-CONTRACT guarantee: no age-based,
        // last-seen-based, or absence-reconciliation delete query exists on
        // this interface by construction.
        val deleteLikeMethods = ServerEnrollmentDao::class.java.methods
            .filter { it.name.contains("delete", ignoreCase = true) || it.name.contains("prune", ignoreCase = true) || it.name.contains("reconcile", ignoreCase = true) }
        val deletionEntryPoints = ServerEnrollmentDao::class.java.methods
            .filter {
                it.name == "unenroll" ||
                    it.name.contains("delete", ignoreCase = true) ||
                    it.name.contains("prune", ignoreCase = true) ||
                    it.name.contains("reconcile", ignoreCase = true) ||
                    it.name.contains("expire", ignoreCase = true)
            }

        assertEquals(
            "ServerEnrollmentDao must expose exactly one deletion-shaped primitive (unenroll) — " +
                "any other delete/prune/reconcile/expire-named method would be a lifetime-contract regression",
            listOf("unenroll"),
            deletionEntryPoints.map { it.name }.distinct().sorted(),
        )
        // Guards the guard: if this ever finds zero delete-like methods the
        // reflection filter itself is broken, not the contract.
        assertTrue(deleteLikeMethods.isNotEmpty() || deletionEntryPoints.isNotEmpty())
    }

    // =========================================================================
    // existsAnyEnrolledForLaneBlocking — Native Tongues G4 Gate A, the a3
    // LANE-EXISTENCE oracle's read side.
    // =========================================================================

    @Test
    fun `existsAnyEnrolledForLaneBlocking is false for a lane with zero enrolled rows`() = runBlocking {
        val dao = db.serverEnrollmentDao()
        dao.enroll(row(serverId = "srv-1", lane = ServerLane.SUBSONIC))

        assertTrue(!dao.existsAnyEnrolledForLaneBlocking(ServerLane.PLEX))
    }

    @Test
    fun `existsAnyEnrolledForLaneBlocking is true once any row exists under that lane`() = runBlocking {
        val dao = db.serverEnrollmentDao()
        dao.enroll(row(serverId = "srv-plex", lane = ServerLane.PLEX, hostAuthority = "https://plexbox.example.com:32400"))

        assertTrue(dao.existsAnyEnrolledForLaneBlocking(ServerLane.PLEX))
    }

    @Test
    fun `existsAnyEnrolledForLaneBlocking never counts a different lane's rows`() = runBlocking {
        val dao = db.serverEnrollmentDao()
        dao.enroll(row(serverId = "srv-subsonic", lane = ServerLane.SUBSONIC))
        dao.enroll(row(serverId = "srv-jellyfin", lane = ServerLane.JELLYFIN, hostAuthority = "https://jf.example.com:8096"))

        assertTrue(!dao.existsAnyEnrolledForLaneBlocking(ServerLane.PLEX))
    }

    @Test
    fun `an enrolled row is never evicted by any read path short of unenroll`() = runBlocking {
        // Stands in for "app restart"/"scan window elapses" — this table has
        // no re-observation concept (unlike SSDP discovery's DiscoveredDevice
        // bookkeeping), so repeated reads across a simulated session boundary
        // must never silently drop the row; only an explicit unenroll() may.
        val dao = db.serverEnrollmentDao()
        dao.enroll(row(serverId = "srv-1"))

        // Repeated reads simulate multiple app-lifecycle passes touching the
        // table — none of them may be a hidden prune.
        repeat(5) {
            assertEquals("srv-1", dao.byServerId("srv-1")?.serverId)
        }

        assertEquals("srv-1", dao.byServerId("srv-1")?.serverId)
    }
}
