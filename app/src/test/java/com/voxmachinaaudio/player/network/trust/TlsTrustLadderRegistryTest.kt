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

package com.voxmachinaaudio.player.network.trust

import androidx.room.Room
import com.voxmachinaaudio.player.data.db.AppDatabase
import kotlinx.coroutines.test.runTest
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
 * [TlsTrustLadderRegistry] — Native Tongues G2, Gate A ("The Divided
 * Trust"), R-G2-3. `memory/proposed/campaign_rite_of_the_second_tongue.md`
 * §2.5 R-G2-3.
 *
 * Robolectric only for [recordOrConfirmPin]/[rehydrate] (real [TlsPinDao] via
 * an in-memory Room database, same pattern as [TlsPinDaoTest]); the pure
 * in-memory-mirror tests need no database at all but share the runner for a
 * single test class.
 *
 * **Cure wave (P0-class Veritas finding).** The `(host, port)`-keying tests
 * below (the "distinct ports" and "ownership preserved" groups) are
 * regression pins for the cured semantics — an earlier Gate A shape keyed
 * this registry by bare hostname alone, silently collapsing two DISTINCT
 * enrolled endpoints on the same box at different ports. See
 * [TlsTrustLadderRegistry]'s own KDoc for the full account.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class TlsTrustLadderRegistryTest {

    private lateinit var db: AppDatabase

    @Before
    fun setUp() {
        TlsTrustLadderRegistry.resetForTest()
        db = Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(), AppDatabase::class.java)
            .fallbackToDestructiveMigration()
            .allowMainThreadQueries()
            .build()
    }

    @After
    fun tearDown() {
        TlsTrustLadderRegistry.resetForTest()
        db.close()
    }

    @Test
    fun `lookup misses for a host never registered`() {
        assertNull(TlsTrustLadderRegistry.lookup("music.example.com", 443))
    }

    @Test
    fun `registerEnrollment creates a scope entry with no pin, keyed by the explicit port`() {
        TlsTrustLadderRegistry.registerEnrollment("https://music.example.com:4040", "srv-1")

        val entry = TlsTrustLadderRegistry.lookup("music.example.com", 4040)
        assertEquals("srv-1", entry!!.serverId)
        assertNull(entry.pinSpkiSha256)
    }

    @Test
    fun `registerEnrollment with no explicit port resolves to the https default 443`() {
        TlsTrustLadderRegistry.registerEnrollment("https://music.example.com", "srv-1")

        assertEquals("srv-1", TlsTrustLadderRegistry.lookup("music.example.com", 443)!!.serverId)
        assertNull(TlsTrustLadderRegistry.lookup("music.example.com", 4040))
    }

    @Test
    fun `lookup is case-insensitive on the host`() {
        TlsTrustLadderRegistry.registerEnrollment("https://Music.Example.Com:4040", "srv-1")

        assertEquals("srv-1", TlsTrustLadderRegistry.lookup("MUSIC.EXAMPLE.COM", 4040)!!.serverId)
    }

    @Test
    fun `a second registerEnrollment for a DIFFERENT serverId under the SAME host AND port is a no-op (first-registration-wins)`() {
        TlsTrustLadderRegistry.registerEnrollment("https://music.example.com:4040", "srv-1")
        TlsTrustLadderRegistry.registerEnrollment("https://music.example.com:4040", "srv-2")

        assertEquals("srv-1", TlsTrustLadderRegistry.lookup("music.example.com", 4040)!!.serverId)
        assertEquals(1, TlsTrustLadderRegistry.size())
    }

    @Test
    fun `two serverIds on the SAME host but DIFFERENT ports register as two INDEPENDENT scope entries (cure regression pin)`() {
        // The field-representative homelab shape: one NAS, Subsonic on
        // :4533, Jellyfin on :8096, each with its own self-signed cert.
        TlsTrustLadderRegistry.registerEnrollment("https://nas.local:4533", "srv-subsonic")
        TlsTrustLadderRegistry.registerEnrollment("https://nas.local:8096", "srv-jellyfin")

        val subsonicEntry = TlsTrustLadderRegistry.lookup("nas.local", 4533)
        val jellyfinEntry = TlsTrustLadderRegistry.lookup("nas.local", 8096)
        assertEquals("srv-subsonic", subsonicEntry!!.serverId)
        assertEquals("srv-jellyfin", jellyfinEntry!!.serverId)
        assertEquals(2, TlsTrustLadderRegistry.size())
    }

    @Test
    fun `unregisterEnrollment removes the scope entry entirely`() {
        TlsTrustLadderRegistry.registerEnrollment("https://music.example.com:4040", "srv-1")

        TlsTrustLadderRegistry.unregisterEnrollment("https://music.example.com:4040")

        assertNull(TlsTrustLadderRegistry.lookup("music.example.com", 4040))
    }

    @Test
    fun `recordOrConfirmPin writes the DAO and the mirror together`() = runTest {
        val dao = db.tlsPinDao()

        TlsTrustLadderRegistry.recordOrConfirmPin(dao, "https://music.example.com:4040", "srv-1", "AA:BB:CC", 1_000L)

        val entry = TlsTrustLadderRegistry.lookup("music.example.com", 4040)
        assertEquals("srv-1", entry!!.serverId)
        assertEquals("AA:BB:CC", entry.pinSpkiSha256)
        assertEquals("AA:BB:CC", dao.byServerId("srv-1")!!.spkiSha256)
    }

    @Test
    fun `recordOrConfirmPin rotates the mirror's pin on a re-confirm with a new fingerprint`() = runTest {
        val dao = db.tlsPinDao()
        TlsTrustLadderRegistry.recordOrConfirmPin(dao, "https://music.example.com:4040", "srv-1", "AA:BB:CC", 1_000L)

        TlsTrustLadderRegistry.recordOrConfirmPin(dao, "https://music.example.com:4040", "srv-1", "DD:EE:FF", 9_000L)

        assertEquals("DD:EE:FF", TlsTrustLadderRegistry.lookup("music.example.com", 4040)!!.pinSpkiSha256)
        assertEquals("DD:EE:FF", dao.byServerId("srv-1")!!.spkiSha256)
    }

    @Test
    fun `recordOrConfirmPin for a second serverId on the SAME host+port updates the pin WITHOUT reassigning ownership (cure regression pin)`() = runTest {
        val dao = db.tlsPinDao()
        // srv-1 claims the endpoint first (a genuine dual-mouth server
        // fronted by a reverse proxy on ONE port).
        TlsTrustLadderRegistry.recordOrConfirmPin(dao, "https://gateway.example.com:8443", "srv-1", "AA:BB:CC", 1_000L)

        // A second lane's enrollment (srv-2) re-confirms the SAME physical
        // endpoint with an updated fingerprint.
        TlsTrustLadderRegistry.recordOrConfirmPin(dao, "https://gateway.example.com:8443", "srv-2", "DD:EE:FF", 2_000L)

        val entry = TlsTrustLadderRegistry.lookup("gateway.example.com", 8443)
        // Ownership stays with the FIRST claimant...
        assertEquals("srv-1", entry!!.serverId)
        // ...but the pin value reflects the latest confirmation.
        assertEquals("DD:EE:FF", entry.pinSpkiSha256)
        // Each serverId's OWN durable row is written independently and
        // unaffected by mirror-ownership bookkeeping.
        assertEquals("AA:BB:CC", dao.byServerId("srv-1")!!.spkiSha256)
        assertEquals("DD:EE:FF", dao.byServerId("srv-2")!!.spkiSha256)
    }

    @Test
    fun `rehydrate seeds the mirror from durable pins on cold start`() = runTest {
        val dao = db.tlsPinDao()
        // Simulate a prior session's persisted pin — the mirror starts
        // empty (this test's own tearDown/setUp cycle), as it would after a
        // real process restart.
        dao.recordOrConfirmPin("srv-1", "AA:BB:CC", 1_000L)

        TlsTrustLadderRegistry.rehydrate(dao, listOf("https://music.example.com:4040" to "srv-1"))

        val entry = TlsTrustLadderRegistry.lookup("music.example.com", 4040)
        assertEquals("srv-1", entry!!.serverId)
        assertEquals("AA:BB:CC", entry.pinSpkiSha256)
    }

    @Test
    fun `rehydrate seeds a scope entry with a null pin for an enrolled host that never completed TOFU accept`() = runTest {
        val dao = db.tlsPinDao()

        TlsTrustLadderRegistry.rehydrate(dao, listOf("https://music.example.com:4040" to "srv-1"))

        val entry = TlsTrustLadderRegistry.lookup("music.example.com", 4040)
        assertEquals("srv-1", entry!!.serverId)
        assertNull(entry.pinSpkiSha256)
    }

    @Test
    fun `rehydrate seeds two INDEPENDENT entries for two ports on the same host (cure regression pin)`() = runTest {
        val dao = db.tlsPinDao()
        dao.recordOrConfirmPin("srv-subsonic", "AA:BB:CC", 1_000L)
        dao.recordOrConfirmPin("srv-jellyfin", "11:22:33", 1_000L)

        TlsTrustLadderRegistry.rehydrate(
            dao,
            listOf(
                "https://nas.local:4533" to "srv-subsonic",
                "https://nas.local:8096" to "srv-jellyfin",
            ),
        )

        assertEquals("AA:BB:CC", TlsTrustLadderRegistry.lookup("nas.local", 4533)!!.pinSpkiSha256)
        assertEquals("11:22:33", TlsTrustLadderRegistry.lookup("nas.local", 8096)!!.pinSpkiSha256)
    }
}
