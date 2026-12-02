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

package com.voxmachinaaudio.player.audio.scrobble

import com.voxmachinaaudio.player.audio.scrobble.db.PendingScrobbleEntity
import com.voxmachinaaudio.player.audio.scrobble.db.ScrobbleDao
import com.voxmachinaaudio.player.data.db.AppDatabase
import com.voxmachinaaudio.player.network.credential.CredentialProviderRegistry
import com.voxmachinaaudio.player.network.credential.NetworkCredential
import com.voxmachinaaudio.player.network.credential.PlexDeviceKeyRecord
import com.voxmachinaaudio.player.network.enrollment.ServerEnrollmentFacade
import com.voxmachinaaudio.player.network.util.EgressPolicy
import com.voxmachinaaudio.player.persistence.PlaybackStateStore
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * The Last.fm "stale entry" arm of [ScrobbleSubmissionPass.run] (`submitLastFm`)
 * — Rite of the Walked Seam, Gate 4, P1-12 (NT-I13).
 *
 * **Pre-cure, a >13-day-old entry was hard-deleted** (`dao.deleteById`),
 * violating [ScrobbleDao]'s own class KDoc pledge — "never a silent DELETE
 * of user data." This suite drives the REAL [ScrobbleSubmissionPass.run]
 * (not a hand-simulation — [ScrobbleWorkerPostureTest]'s own "simulated"
 * idiom is deliberately NOT what this suite does, same discipline
 * [ScrobbleSubmissionPassSubsonicTest]'s own class KDoc states for the
 * Subsonic arm) against a fake in-memory [ScrobbleDao] — no network call is
 * ever reachable in these tests because every batch here consists ONLY of a
 * stale entry, so `submitLastFm`'s `fresh` partition is always empty and
 * [com.voxmachinaaudio.player.audio.scrobble.lastfm.LastFmApiClient.scrobbleBatch]
 * (a real network client with no test seam — see that class's own hardcoded
 * `BASE_URL`) is never invoked.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class ScrobbleSubmissionPassLastFmDeadLetterTest {

    /** Minimal in-memory [ScrobbleDao] fake — mirrors [ScrobbleWorkerPostureTest.RecordingDao]'s
     *  own shape, extended to record `markDeadLettered` calls distinctly from `deleteById`. */
    private class RecordingDao : ScrobbleDao {
        val rows = mutableListOf<PendingScrobbleEntity>()
        val deletedIds = mutableListOf<Long>()
        val deadLetteredIds = mutableListOf<Long>()

        override suspend fun insert(entry: PendingScrobbleEntity) { rows += entry }
        override suspend fun deleteById(id: Long) { deletedIds += id }
        override suspend fun getAll(): List<PendingScrobbleEntity> =
            rows.filter { it.id !in deadLetteredIds }
        override suspend fun getByServiceId(serviceId: String): List<PendingScrobbleEntity> =
            rows.filter { it.serviceId == serviceId }
        override suspend fun markDeadLettered(id: Long, deadLetteredAtMs: Long) { deadLetteredIds += id }
        override suspend fun getDeadLettered(): List<PendingScrobbleEntity> =
            rows.filter { it.id in deadLetteredIds }
        override suspend fun reKeyService(oldServiceId: String, newServiceId: String): Int = 0
    }

    /** Same rationale as [com.voxmachinaaudio.player.audio.scrobble.ScrobbleSubmissionPassSubsonicTest.FakeCredentialStore] —
     *  [ScrobbleSubmissionPass.run]'s own `ensureWired` call at entry reaches
     *  the real `AndroidKeyStore`-backed store unconditionally under plain-JVM
     *  Robolectric otherwise. */
    private class FakeCredentialStore : ServerEnrollmentFacade.CredentialStorePort {
        private val map = ConcurrentHashMap<String, NetworkCredential>()
        override fun store(context: android.content.Context, serverId: String, credential: NetworkCredential) { map[serverId] = credential }
        override fun load(context: android.content.Context, serverId: String): NetworkCredential? = map[serverId]
        override fun delete(context: android.content.Context, serverId: String) { map.remove(serverId) }
        override fun storedServerIds(context: android.content.Context): Set<String> = map.keys.toSet()
    }

    private class FakePlexKeyStore : ServerEnrollmentFacade.PlexKeyStorePort {
        private val map = ConcurrentHashMap<String, PlexDeviceKeyRecord>()
        override fun store(context: android.content.Context, serverId: String, record: PlexDeviceKeyRecord) { map[serverId] = record }
        override fun load(context: android.content.Context, serverId: String): PlexDeviceKeyRecord? = map[serverId]
        override fun delete(context: android.content.Context, serverId: String) { map.remove(serverId) }
        override fun storedServerIds(context: android.content.Context): Set<String> = map.keys.toSet()
    }

    private val credentialStore = FakeCredentialStore()
    private val plexKeyStore = FakePlexKeyStore()

    private lateinit var dao: RecordingDao
    private lateinit var stateStore: PlaybackStateStore
    private lateinit var context: android.content.Context
    private var nextId = 1L

    @Before
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        AppDatabase.resetForTest()
        CredentialProviderRegistry.resetForTest()
        EgressPolicy.resetForTest()
        ServerEnrollmentFacade.resetForTest()

        context = RuntimeEnvironment.getApplication()
        dao = RecordingDao()
        stateStore = PlaybackStateStore(context)
        runBlocking { stateStore.setLastFmEnabled(true) }
    }

    @After
    fun tearDown() {
        CredentialProviderRegistry.resetForTest()
        ServerEnrollmentFacade.resetForTest()
        EgressPolicy.resetForTest()
        AppDatabase.resetForTest()
        Dispatchers.resetMain()
    }

    private fun staleRow(): PendingScrobbleEntity {
        val fourteenDaysAgo = System.currentTimeMillis() - 14L * 24L * 60L * 60L * 1000L
        return PendingScrobbleEntity(
            id = nextId++,
            serviceId = "lastfm",
            artist = "Mechanicum",
            trackTitle = "Binary Psalm",
            album = null,
            albumArtist = null,
            durationMs = 200_000L,
            trackNumber = null,
            mbid = null,
            timestampMs = fourteenDaysAgo,
        )
    }

    private suspend fun runPass() = ScrobbleSubmissionPass.run(
        context = context,
        dao = dao,
        stateStore = stateStore,
        loadLastFmSessionKey = { "session-key-1" },
        loadListenBrainzToken = { null },
        credentialStore = credentialStore,
        plexKeyStore = plexKeyStore,
    )

    @Test
    fun `a stale Last-fm entry is dead-lettered, never hard-deleted`() = runBlocking {
        val stale = staleRow()
        dao.rows += stale

        val outcome = runPass()

        assertEquals(ScrobbleSubmissionPass.Outcome.Success, outcome)
        assertTrue(
            "a stale row must be dead-lettered, never hard-deleted (ScrobbleDao's own no-silent-DELETE pledge)",
            stale.id in dao.deadLetteredIds,
        )
        assertTrue(
            "a dead-lettered row must never ALSO be routed through deleteById",
            stale.id !in dao.deletedIds,
        )
    }

    @Test
    fun `a stale Last-fm entry never reappears in getAll after dead-lettering`() = runBlocking {
        val stale = staleRow()
        dao.rows += stale

        runPass()

        assertTrue("a dead-lettered row must be excluded from getAll", dao.getAll().none { it.id == stale.id })
        assertEquals("the row must still be visible via getDeadLettered", 1, dao.getDeadLettered().size)
    }
}
