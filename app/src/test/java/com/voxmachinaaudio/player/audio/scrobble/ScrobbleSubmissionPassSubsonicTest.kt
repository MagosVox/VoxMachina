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

import androidx.room.Room
import com.voxmachinaaudio.player.audio.scrobble.db.PendingScrobbleEntity
import com.voxmachinaaudio.player.audio.scrobble.db.ScrobbleDao
import com.voxmachinaaudio.player.audio.scrobble.db.ScrobbleDatabase
import com.voxmachinaaudio.player.data.db.AppDatabase
import com.voxmachinaaudio.player.data.db.ServerEnrollmentEntity
import com.voxmachinaaudio.player.data.db.ServerLane
import com.voxmachinaaudio.player.data.identity.NetworkTrackWitnessSweep
import com.voxmachinaaudio.player.network.credential.CredentialProviderRegistry
import com.voxmachinaaudio.player.network.credential.NetworkCredential
import com.voxmachinaaudio.player.network.enrollment.ServerEnrollmentFacade
import com.voxmachinaaudio.player.network.subsonic.SubsonicAuthScheme
import com.voxmachinaaudio.player.network.subsonic.SubsonicCredentialProvider
import com.voxmachinaaudio.player.network.util.EgressPolicy
import com.voxmachinaaudio.player.persistence.PlaybackStateStore
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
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

/**
 * The Subsonic arm of [ScrobbleSubmissionPass.run] — Native Tongues G1 Gate B,
 * Rite of the First Tongue §4 deliverables 3+4
 * (`memory/proposed/campaign_rite_of_the_first_tongue.md`).
 *
 * **This IS the doWork-level NT-I13 path (DECLARED GATE B CARRY).** Unlike
 * [ScrobbleWorkerPostureTest]'s hand-simulation, every test here drives the
 * REAL [ScrobbleSubmissionPass.run] — [ScrobbleSubmissionWorker.doWork]'s
 * entire body, sans the `applicationContext`-only assembly line ([ScrobbleSubmissionWorker]'s
 * own class KDoc, "thin Android shell, fat testable core", Antecessor-cited
 * [com.voxmachinaaudio.player.data.enrichment.submission.ContributionWorker]
 * reuse) — against a REAL Room [ScrobbleDao] (in-memory, same pattern
 * [ScrobbleDaoDeadLetterTest] uses to bypass [ScrobbleDatabase]'s
 * process-wide singleton), a REAL [PlaybackStateStore] (Robolectric context),
 * and a REAL [com.voxmachinaaudio.player.network.subsonic.SubsonicApiClient]
 * round-tripping against [MockWebServer]. [ScrobbleDispatchRegistry.resolve]'s
 * production dispatch decision and [CredentialProviderRegistry]'s
 * registry-miss handling are exercised exactly as production would hit them
 * — the only thing NOT real is WorkManager's own [androidx.work.WorkerParameters]
 * plumbing, which carries no decision logic this suite needs to prove (see
 * [ScrobbleSubmissionPass]'s own class KDoc for why no `androidx.work:work-testing`
 * dependency is needed to reach this coverage).
 *
 * **Gate B cure P1 (Reductor registry-merge).** The former "credential
 * registered but hostAuthority missing" / "hostAuthority registered but
 * credential missing" drift cases are retired along with the sibling
 * `SubsonicScrobbleHostAuthorityRegistry` — [SubsonicCredentialProvider.hostAuthority]
 * now carries the host authority alongside the credential itself, so there is
 * only one registry, and only one "missing" case: no [SubsonicCredentialProvider]
 * registered at all.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class ScrobbleSubmissionPassSubsonicTest {

    private lateinit var db: ScrobbleDatabase
    private lateinit var dao: ScrobbleDao
    private lateinit var stateStore: PlaybackStateStore
    private lateinit var server: MockWebServer
    private lateinit var credential: SubsonicCredentialProvider
    private lateinit var context: android.content.Context
    private lateinit var credentialStore: FakeCredentialStore

    private val serverId = "server-abc"

    @Before
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())

        // Defensive front-door reset for the REAL AppDatabase singleton this
        // suite touches via ServerEnrollmentDao (separate from `db`, the
        // in-memory ScrobbleDatabase built below) — same cross-class whole-
        // suite ordering hazard AppDatabase.resetForTest's own KDoc names;
        // mirrors LoudnessAcquisitionControllerTest's @Before idiom.
        AppDatabase.resetForTest()
        CredentialProviderRegistry.resetForTest()
        EgressPolicy.resetForTest()
        // W-C2 -- NetworkTrackWitnessSweep.inFlight is now companion-scoped
        // (process-wide); submitSubsonic constructs a FRESH sweep INSTANCE
        // per call (this class's own KDoc), so only the guard itself, not
        // any instance state, could leak across tests.
        NetworkTrackWitnessSweep.resetForTest()

        context = RuntimeEnvironment.getApplication()

        db = Room.inMemoryDatabaseBuilder(
            RuntimeEnvironment.getApplication(),
            ScrobbleDatabase::class.java,
        )
            .fallbackToDestructiveMigration()
            .allowMainThreadQueries()
            .build()
        dao = db.scrobbleDao()

        stateStore = PlaybackStateStore(RuntimeEnvironment.getApplication())

        server = MockWebServer()
        server.start()

        credential = SubsonicCredentialProvider(
            "archmagos", "secret", SubsonicAuthScheme.TokenSalt,
            server.url("/").toString().removeSuffix("/"),
        )

        credentialStore = FakeCredentialStore()
        ServerEnrollmentFacade.resetForTest()
    }

    @After
    fun tearDown() {
        if (::db.isInitialized) db.close()
        if (::server.isInitialized) server.shutdown()
        CredentialProviderRegistry.resetForTest()
        ServerEnrollmentFacade.resetForTest()
        EgressPolicy.resetForTest()
        AppDatabase.resetForTest()
        NetworkTrackWitnessSweep.resetForTest()
        Dispatchers.resetMain()
    }

    private fun row(nativeSongId: String?, serviceId: String = "$SUBSONIC_PREFIX$serverId") =
        PendingScrobbleEntity(
            serviceId = serviceId,
            artist = "Artist",
            trackTitle = "Track",
            album = null,
            albumArtist = null,
            durationMs = 200_000L,
            trackNumber = null,
            mbid = null,
            timestampMs = 1_700_000_000_000L,
            nativeSongId = nativeSongId,
        )

    /**
     * In-memory substitute for [ServerEnrollmentFacade.CredentialStorePort] —
     * same idiom as [com.voxmachinaaudio.player.network.enrollment.ServerEnrollmentFacadeTest]'s
     * own `FakeCredentialStore` (that class's own KDoc explains why the real
     * `AndroidKeyStore`-backed [com.voxmachinaaudio.player.network.credential.NetworkCredentialKeystore]
     * throws `NoSuchAlgorithmException` under plain-JVM Robolectric).
     * [ScrobbleSubmissionPass.run]'s own `ensureWired` call at entry (Cure 2)
     * reaches this store's `storedServerIds` unconditionally, so this suite
     * needs the seam even though it never directly calls a facade method.
     */
    private class FakeCredentialStore : ServerEnrollmentFacade.CredentialStorePort {
        private val map = ConcurrentHashMap<String, NetworkCredential>()
        override fun store(context: android.content.Context, serverId: String, credential: NetworkCredential) {
            map[serverId] = credential
        }
        override fun load(context: android.content.Context, serverId: String): NetworkCredential? = map[serverId]
        override fun delete(context: android.content.Context, serverId: String) {
            map.remove(serverId)
        }
        override fun storedServerIds(context: android.content.Context): Set<String> = map.keys.toSet()
    }

    /**
     * [FakeCredentialStore]'s own Plex-lane twin — Gate C cure wave
     * suite-leak fix. [ScrobbleSubmissionPass.run]'s own `ensureWired` call
     * reaches [ServerEnrollmentFacade.PlexKeyStorePort.storedServerIds]
     * unconditionally too (W-C5's orphan sweep), so this suite needs this
     * seam for the exact same reason it already needed [FakeCredentialStore] —
     * without it, the FIRST Robolectric test in a JVM worker to reach this
     * call hits the REAL `AndroidKeyStore`-backed
     * [com.voxmachinaaudio.player.network.credential.PlexDeviceKeyStore]
     * and throws `NoSuchAlgorithmException`.
     */
    private class FakePlexKeyStore : ServerEnrollmentFacade.PlexKeyStorePort {
        private val map = ConcurrentHashMap<String, com.voxmachinaaudio.player.network.credential.PlexDeviceKeyRecord>()
        override fun store(context: android.content.Context, serverId: String, record: com.voxmachinaaudio.player.network.credential.PlexDeviceKeyRecord) {
            map[serverId] = record
        }
        override fun load(context: android.content.Context, serverId: String): com.voxmachinaaudio.player.network.credential.PlexDeviceKeyRecord? = map[serverId]
        override fun delete(context: android.content.Context, serverId: String) {
            map.remove(serverId)
        }
        override fun storedServerIds(context: android.content.Context): Set<String> = map.keys.toSet()
    }

    private val plexKeyStore = FakePlexKeyStore()

    private suspend fun runPass() = ScrobbleSubmissionPass.run(
        context = context,
        dao = dao,
        stateStore = stateStore,
        loadLastFmSessionKey = { null },
        loadListenBrainzToken = { null },
        credentialStore = credentialStore,
        plexKeyStore = plexKeyStore,
    )

    // -------------------------------------------------------------------
    // Unresolvable server — dead-letter, never infinite retry
    // -------------------------------------------------------------------

    @Test
    fun `no credential registered — row dead-lettered, Outcome Success`() = runBlocking {
        dao.insert(row(nativeSongId = "catalog-42"))

        val outcome = runPass()

        assertEquals(ScrobbleSubmissionPass.Outcome.Success, outcome)
        assertTrue("Live queue must be empty (dead-lettered, not resubmitted)", dao.getAll().isEmpty())
        assertEquals(1, dao.getDeadLettered().size)
    }

    // -------------------------------------------------------------------
    // Null nativeSongId — cannot ever submit, dead-lettered regardless of route
    // -------------------------------------------------------------------

    @Test
    fun `null nativeSongId with a fully resolvable route — dead-lettered without a network call`() = runBlocking {
        CredentialProviderRegistry.register(serverId, credential)
        dao.insert(row(nativeSongId = null))

        val outcome = runPass()

        assertEquals(ScrobbleSubmissionPass.Outcome.Success, outcome)
        assertTrue(dao.getAll().isEmpty())
        assertEquals(1, dao.getDeadLettered().size)
        assertEquals(0, server.requestCount)
    }

    // -------------------------------------------------------------------
    // Fully resolvable route — real submit
    // -------------------------------------------------------------------

    @Test
    fun `resolvable route with nativeSongId — submits and deletes the row`() = runBlocking {
        CredentialProviderRegistry.register(serverId, credential)
        server.enqueue(MockResponse().setBody("""{"subsonic-response":{"status":"ok","version":"1.16.1"}}"""))
        dao.insert(row(nativeSongId = "catalog-42"))

        val outcome = runPass()

        assertEquals(ScrobbleSubmissionPass.Outcome.Success, outcome)
        assertTrue("Row must be deleted on successful submission, not dead-lettered", dao.getAll().isEmpty())
        assertTrue(dao.getDeadLettered().isEmpty())

        val recorded = server.takeRequest()
        assertTrue(recorded.path?.contains("id=catalog-42") == true)
        assertTrue(recorded.path?.contains("submission=true") == true)
    }

    @Test
    fun `mixed batch — null-id row dead-lettered, valid-id row submitted independently`() = runBlocking {
        CredentialProviderRegistry.register(serverId, credential)
        server.enqueue(MockResponse().setBody("""{"subsonic-response":{"status":"ok","version":"1.16.1"}}"""))
        dao.insert(row(nativeSongId = null))
        dao.insert(row(nativeSongId = "catalog-99"))

        val outcome = runPass()

        assertEquals(ScrobbleSubmissionPass.Outcome.Success, outcome)
        assertTrue("The submitted row must be gone", dao.getAll().isEmpty())
        assertEquals("The null-id row must be dead-lettered, not deleted", 1, dao.getDeadLettered().size)
    }

    // -------------------------------------------------------------------
    // Positive credential rejection — halt retries, mirror Last.fm/ListenBrainz
    // -------------------------------------------------------------------

    @Test
    fun `server rejects credentials (code 40) — Outcome AuthFailure, row survives for re-auth`() = runBlocking {
        CredentialProviderRegistry.register(serverId, credential)
        server.enqueue(
            MockResponse().setBody(
                """{"subsonic-response":{"status":"failed","version":"1.16.1","error":{"code":40,"message":"Wrong username or password."}}}""",
            ),
        )
        dao.insert(row(nativeSongId = "catalog-42"))

        val outcome = runPass()

        assertEquals(ScrobbleSubmissionPass.Outcome.AuthFailure, outcome)
        assertEquals("Row must survive an auth rejection for a future re-auth drain", 1, dao.getAll().size)
        assertTrue(dao.getDeadLettered().isEmpty())
    }

    @Test
    fun `server returns a transient error (not code 40) — Outcome Retry, row survives`() = runBlocking {
        CredentialProviderRegistry.register(serverId, credential)
        server.enqueue(
            MockResponse().setBody(
                """{"subsonic-response":{"status":"failed","version":"1.16.1","error":{"code":70,"message":"Data not found."}}}""",
            ),
        )
        dao.insert(row(nativeSongId = "catalog-42"))

        val outcome = runPass()

        assertEquals(ScrobbleSubmissionPass.Outcome.Retry, outcome)
        assertEquals(1, dao.getAll().size)
        assertTrue(dao.getDeadLettered().isEmpty())
    }

    // -------------------------------------------------------------------
    // Cure 2 — DAO is the authority for "still enrolled?", not registry-absence
    // -------------------------------------------------------------------

    @Test
    fun `registry miss with NO enrollment row — dead-lettered (genuinely unenrolled)`() = runBlocking {
        // No ServerEnrollmentEntity row, no CredentialProviderRegistry entry.
        dao.insert(row(nativeSongId = "catalog-42"))

        val outcome = runPass()

        assertEquals(ScrobbleSubmissionPass.Outcome.Success, outcome)
        assertTrue(dao.getAll().isEmpty())
        assertEquals(1, dao.getDeadLettered().size)
    }

    @Test
    fun `registry miss with an ENROLLED row — skipped, NOT dead-lettered, row survives for retry`() = runBlocking {
        AppDatabase.getInstance(context).serverEnrollmentDao().enroll(
            ServerEnrollmentEntity(
                serverId = serverId,
                lane = ServerLane.SUBSONIC,
                hostAuthority = server.url("/").toString().removeSuffix("/"),
                friendlyName = "Enrolled But Unresolvable",
                createdAt = 1_000L,
            ),
        )
        // Deliberately no CredentialProviderRegistry.register call — simulates a
        // keystore-lost/needs-credentials state on an otherwise-enrolled row.
        dao.insert(row(nativeSongId = "catalog-42"))

        val outcome = runPass()

        assertEquals(
            "an enrolled-but-unresolvable row is neither an error nor a dead-letter",
            ScrobbleSubmissionPass.Outcome.Success,
            outcome,
        )
        assertEquals(
            "the row must survive for a future re-auth drain",
            1,
            dao.getAll().size,
        )
        assertTrue(
            "an enrolled server's row must NEVER be dead-lettered on a mere registry miss",
            dao.getDeadLettered().isEmpty(),
        )
        assertEquals(0, server.requestCount)
    }

    // -------------------------------------------------------------------
    // Cure 3 — R-NT-3 trigger routing (positive rejection only, never ops failure)
    // -------------------------------------------------------------------

    @Test
    fun `code 40 rejection flips credentialRejected via the R-NT-3 trigger wire`() = runBlocking {
        AppDatabase.getInstance(context).serverEnrollmentDao().enroll(
            ServerEnrollmentEntity(
                serverId = serverId,
                lane = ServerLane.SUBSONIC,
                hostAuthority = server.url("/").toString().removeSuffix("/"),
                friendlyName = "R-NT-3 Server",
                createdAt = 1_000L,
            ),
        )
        CredentialProviderRegistry.register(serverId, credential)
        // handlePositiveCredentialRejection's own credentialStore.load(...) needs
        // a stored credential to proceed past its null-credential early return.
        credentialStore.store(context, serverId, NetworkCredential.UsernamePassword("archmagos", "secret"))
        // First response: the code-40 submitSubsonic itself observes.
        server.enqueue(
            MockResponse().setBody(
                """{"subsonic-response":{"status":"failed","version":"1.16.1","error":{"code":40,"message":"m"}}}""",
            ),
        )
        // handlePositiveCredentialRejection's own one-renegotiation-attempt
        // ladder — the fingerprint MUST be ATTESTED here (openSubsonicExtensions
        // field present) or SubsonicAuthNegotiator correctly refuses to treat a
        // non-attested code-40 as a credential verdict (R-G1-8) and returns
        // Exhausted instead — this is doctrine, not a test-fixture nicety.
        server.enqueue(
            MockResponse().setBody(
                """{"subsonic-response":{"status":"ok","version":"1.16.1","openSubsonicExtensions":[]}}""",
            ),
        )
        server.enqueue(
            MockResponse().setBody(
                """{"subsonic-response":{"status":"failed","version":"1.16.1","error":{"code":40,"message":"m"}}}""",
            ),
        )
        dao.insert(row(nativeSongId = "catalog-42"))

        val outcome = runPass()

        assertEquals(ScrobbleSubmissionPass.Outcome.AuthFailure, outcome)
        assertTrue(
            "the R-NT-3 trigger wire must have flipped credentialRejected after the " +
                "one renegotiation attempt also rejected",
            AppDatabase.getInstance(context).serverEnrollmentDao().byServerId(serverId)!!.credentialRejected,
        )
    }

    @Test
    fun `an ops failure (transient, non-40) never routes to the R-NT-3 trigger`() = runBlocking {
        AppDatabase.getInstance(context).serverEnrollmentDao().enroll(
            ServerEnrollmentEntity(
                serverId = serverId,
                lane = ServerLane.SUBSONIC,
                hostAuthority = server.url("/").toString().removeSuffix("/"),
                friendlyName = "Ops Failure Server",
                createdAt = 1_000L,
            ),
        )
        CredentialProviderRegistry.register(serverId, credential)
        server.enqueue(
            MockResponse().setBody(
                """{"subsonic-response":{"status":"failed","version":"1.16.1","error":{"code":70,"message":"Data not found."}}}""",
            ),
        )
        dao.insert(row(nativeSongId = "catalog-42"))

        val outcome = runPass()

        assertEquals(ScrobbleSubmissionPass.Outcome.Retry, outcome)
        assertFalse(
            "a transient/non-40 error must never flip credentialRejected -- " +
                "the R-NT-3 trigger is never called",
            AppDatabase.getInstance(context).serverEnrollmentDao().byServerId(serverId)!!.credentialRejected,
        )
        // Only ONE request was made -- no second (renegotiation-ladder) round trip fired.
        assertEquals(1, server.requestCount)
    }

    // -------------------------------------------------------------------
    // Rite of the Abiding Name, G3 Gate C Leg 2 — identity-healing re-point
    // -------------------------------------------------------------------

    @Test
    fun `Leg 2 -- code 70 with a corroborating witness row heals and resubmits with the new id`() = runBlocking {
        CredentialProviderRegistry.register(serverId, credential)
        // The witness store's OWN evidence for the SAME track under a NEW
        // nativeId -- the server rescanned/re-indexed since this scrobble was
        // queued, and catalog-99 is what it is called now.
        com.voxmachinaaudio.player.data.db.AppDatabase.getInstance(context).networkTrackWitnessDao().upsertWitness(
            serverId = serverId,
            lane = ServerLane.SUBSONIC,
            nativeId = "catalog-99",
            artist = "Artist",
            album = null,
            title = "Track",
            trackNumber = null,
            durationSec = 200,
            mbid = null,
            locatorPath = null,
            locatorBasename = null,
            atMs = 1_000L,
        )
        // First response: the stale id's code-70. Second: the healed
        // id's successful resubmission.
        server.enqueue(
            MockResponse().setBody(
                """{"subsonic-response":{"status":"failed","version":"1.16.1","error":{"code":70,"message":"Data not found."}}}""",
            ),
        )
        server.enqueue(MockResponse().setBody("""{"subsonic-response":{"status":"ok","version":"1.16.1"}}"""))
        dao.insert(row(nativeSongId = "catalog-42"))

        val outcome = runPass()

        assertEquals(ScrobbleSubmissionPass.Outcome.Success, outcome)
        assertTrue("healed row must be deleted, not dead-lettered or retried", dao.getAll().isEmpty())
        assertTrue(dao.getDeadLettered().isEmpty())
        server.takeRequest() // the stale-id attempt
        val healedRequest = server.takeRequest()
        assertTrue("the retry must carry the HEALED id, not the stale one", healedRequest.path?.contains("id=catalog-99") == true)
    }

    @Test
    fun `W-C7 -- healed id ALSO code 70 (double-churn) -- row survives, Outcome Retry, unchanged Retry contract`() = runBlocking {
        CredentialProviderRegistry.register(serverId, credential)
        com.voxmachinaaudio.player.data.db.AppDatabase.getInstance(context).networkTrackWitnessDao().upsertWitness(
            serverId = serverId,
            lane = ServerLane.SUBSONIC,
            nativeId = "catalog-99",
            artist = "Artist",
            album = null,
            title = "Track",
            trackNumber = null,
            durationSec = 200,
            mbid = null,
            locatorPath = null,
            locatorBasename = null,
            atMs = 1_000L,
        )
        // First: the stale id's code-70. Second: the HEALED id's resubmit --
        // ALSO code-70 (double-churn -- the witness candidate was itself
        // stale by the time this retry reached the server).
        server.enqueue(
            MockResponse().setBody(
                """{"subsonic-response":{"status":"failed","version":"1.16.1","error":{"code":70,"message":"Data not found."}}}""",
            ),
        )
        server.enqueue(
            MockResponse().setBody(
                """{"subsonic-response":{"status":"failed","version":"1.16.1","error":{"code":70,"message":"Data not found."}}}""",
            ),
        )
        dao.insert(row(nativeSongId = "catalog-42"))

        val outcome = runPass()

        assertEquals(
            "a double-churned healed id must fall back to the SAME Retry contract as an unhealed Dropped resolution",
            ScrobbleSubmissionPass.Outcome.Retry,
            outcome,
        )
        assertEquals("the row must survive for the next drain pass, never dead-lettered", 1, dao.getAll().size)
        assertTrue(dao.getDeadLettered().isEmpty())
        assertEquals("only the two attempts described above -- no third HTTP call", 2, server.requestCount)

        // The healed id's OWN witness row must now be clocked orphaned --
        // markObservedAbsent fired for catalog-99, the id JUST proven stale.
        val healedRow = com.voxmachinaaudio.player.data.db.AppDatabase.getInstance(context)
            .networkTrackWitnessDao().byServerAndNativeId(serverId, "catalog-99")
        assertTrue(
            "the healed id's own row must be clocked orphaned after its own code-70",
            healedRow != null && healedRow.orphanedSinceMs != null,
        )
    }

    @Test
    fun `Leg 2 -- code 70 with no corroborating witness row falls back to pre-Gate-C Retry behaviour`() = runBlocking {
        CredentialProviderRegistry.register(serverId, credential)
        server.enqueue(
            MockResponse().setBody(
                """{"subsonic-response":{"status":"failed","version":"1.16.1","error":{"code":70,"message":"Data not found."}}}""",
            ),
        )
        dao.insert(row(nativeSongId = "catalog-42"))

        val outcome = runPass()

        assertEquals("no witness evidence to heal from -- byte-identical to pre-Leg-2 Retry", ScrobbleSubmissionPass.Outcome.Retry, outcome)
        assertEquals(1, dao.getAll().size)
        assertTrue(dao.getDeadLettered().isEmpty())
        assertEquals("healAndRetry must not issue a second HTTP call on a Dropped resolution", 1, server.requestCount)
    }

    private companion object {
        private const val SUBSONIC_PREFIX = "subsonic:"
    }
}
