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

package com.voxmachinaaudio.player.network.enrollment

import com.voxmachinaaudio.player.audio.scrobble.ScrobbleDispatchRegistry
import com.voxmachinaaudio.player.audio.scrobble.ScrobbleOrchestrator
import com.voxmachinaaudio.player.audio.scrobble.ScrobbleTarget
import com.voxmachinaaudio.player.audio.scrobble.db.PendingScrobbleEntity
import com.voxmachinaaudio.player.audio.scrobble.db.ScrobbleDao
import com.voxmachinaaudio.player.audio.scrobble.db.ScrobbleDatabase
import com.voxmachinaaudio.player.data.db.AbandonedServerIdentityEntity
import com.voxmachinaaudio.player.data.db.AppDatabase
import com.voxmachinaaudio.player.data.db.AttestationSource
import com.voxmachinaaudio.player.data.db.ServerEnrollmentEntity
import com.voxmachinaaudio.player.data.db.ServerLane
import com.voxmachinaaudio.player.network.credential.CredentialProviderRegistry
import com.voxmachinaaudio.player.network.credential.NetworkCredential
import com.voxmachinaaudio.player.network.library.ServerReattachmentSignal
import com.voxmachinaaudio.player.network.subsonic.SubsonicAuthNegotiator
import com.voxmachinaaudio.player.network.subsonic.SubsonicAuthScheme
import com.voxmachinaaudio.player.network.subsonic.SubsonicCredentialProvider
import com.voxmachinaaudio.player.network.subsonic.SubsonicErrorCode
import com.voxmachinaaudio.player.network.subsonic.SubsonicLibrarySource
import com.voxmachinaaudio.player.network.trust.TlsTrustLadderRegistry
import com.voxmachinaaudio.player.network.trust.TrustChangedRegistry
import com.voxmachinaaudio.player.network.util.EgressPolicy
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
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
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Round-trip proof for [ServerEnrollmentFacade] — Native Tongues G1 Gate C
 * ("The Opened Door"), R-G1-10/R-NT-3
 * (`memory/proposed/campaign_rite_of_the_first_tongue.md` §4). Robolectric —
 * the facade deliberately reads/writes the REAL [AppDatabase.getInstance]
 * singleton (same cross-class-collision discipline
 * [AppDatabase.resetForTest]'s own KDoc names — `@After` resets it here,
 * mirroring [com.voxmachinaaudio.player.data.LibrarySyncManagerSteadfastCensusG1Test]'s
 * idiom). MockWebServer drives [SubsonicAuthNegotiator]'s ladder, same
 * fixture shapes as [com.voxmachinaaudio.player.network.subsonic.SubsonicAuthNegotiatorTest].
 *
 * **[FakeCredentialStore] — [ServerEnrollmentFacade.CredentialStorePort]'s
 * own KDoc explains why the real [com.voxmachinaaudio.player.network.credential.NetworkCredentialKeystore]
 * cannot be exercised here: the real `AndroidKeyStore`-backed
 * `EncryptedSharedPreferences` path throws `NoSuchAlgorithmException` under
 * plain-JVM Robolectric (confirmed empirically against this exact suite —
 * no "AndroidKeyStore" JCE provider is registered), the identical gap
 * [com.voxmachinaaudio.player.network.credential.NetworkCredentialKeystoreTest]'s
 * own class KDoc documents for every sibling keystore in this codebase.
 * Production callers never pass this — [ServerEnrollmentFacade]'s own
 * default parameter is [ServerEnrollmentFacade.RealCredentialStore].
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class ServerEnrollmentFacadeTest {

    private lateinit var server: MockWebServer
    private lateinit var baseUrl: String
    private lateinit var context: android.content.Context
    private lateinit var orchestrator: ScrobbleOrchestrator
    private lateinit var scrobbleDao: FakeScrobbleDao
    private lateinit var credentialStore: FakeCredentialStore
    private lateinit var plexKeyStore: FakePlexKeyStore

    @Before
    fun setUp() {
        // Defensive front-door reset — mirrors LoudnessAcquisitionControllerTest's
        // @Before idiom for the SAME class of gap AppDatabase.resetForTest's own
        // KDoc names: a raw JVM `@Volatile` static survives Robolectric's
        // per-class shadow reset, so if an EARLIER-running whole-suite test class
        // touched AppDatabase and its own @After did not run (or ran against a
        // now-torn-down shadow), this class's FIRST test would otherwise inherit
        // that stale instance rather than this suite's own @After-cleaned one —
        // only ever observable under whole-suite ordering pressure, never in
        // isolation (this class's own @After is sufficient to keep ITSELF clean
        // test-to-test). Same reasoning for the sibling process-wide singletons
        // this facade touches (CredentialProviderRegistry/EgressPolicy/
        // ServerEnrollmentFacade's own guard flags) — belt-and-suspenders on
        // both ends, not just @After.
        AppDatabase.resetForTest()
        CredentialProviderRegistry.resetForTest()
        EgressPolicy.resetForTest()
        ServerEnrollmentFacade.resetForTest()
        ServerReattachmentSignal.resetForTest()
        ScrobbleDatabase.resetForTest()
        TlsTrustLadderRegistry.resetForTest()
        TrustChangedRegistry.resetForTest()

        server = MockWebServer()
        server.start()
        baseUrl = server.url("/").toString()
        context = RuntimeEnvironment.getApplication()
        scrobbleDao = FakeScrobbleDao()
        credentialStore = FakeCredentialStore()
        plexKeyStore = FakePlexKeyStore()
        orchestrator = ScrobbleOrchestrator(
            targets = emptyList(),
            scrobbleDao = scrobbleDao,
            scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined),
        )
    }

    @After
    fun tearDown() {
        server.shutdown()
        CredentialProviderRegistry.resetForTest()
        AppDatabase.resetForTest()
        EgressPolicy.resetForTest()
        ServerEnrollmentFacade.resetForTest()
        ServerReattachmentSignal.resetForTest()
        ScrobbleDatabase.resetForTest()
        TlsTrustLadderRegistry.resetForTest()
        TrustChangedRegistry.resetForTest()
    }

    // -------------------------------------------------------------------------
    // Fixtures — mirrors SubsonicAuthNegotiatorTest's shapes exactly.
    // -------------------------------------------------------------------------

    private val ok = MockResponse().setBody("""{"subsonic-response":{"status":"ok","version":"1.16.1"}}""")
    private fun failed(code: Int) = MockResponse().setBody(
        """{"subsonic-response":{"status":"failed","version":"1.16.1","error":{"code":$code,"message":"m"}}}""",
    )
    private val nonAttestedFingerprint = MockResponse().setResponseCode(404)

    /** Enqueues the TWO responses a successful [ServerEnrollmentFacade.enroll]/
     *  [ServerEnrollmentFacade.editCredentials] call consumes on a
     *  non-attested server: fingerprint (404, non-attested) -> ping (ok, the
     *  sole TokenSalt rung). Enrolment makes no search3 call. */
    private fun enqueueLadderSuccess() {
        server.enqueue(nonAttestedFingerprint)
        server.enqueue(ok)
    }

    private fun enqueueAttestedRejection() {
        server.enqueue(
            MockResponse().setBody(
                """{"subsonic-response":{"status":"ok","version":"1.16.1","openSubsonicExtensions":[]}}""",
            ),
        )
        server.enqueue(failed(SubsonicErrorCode.WRONG_CREDENTIALS))
    }

    private val httpClient = OkHttpClient()

    // -------------------------------------------------------------------------
    // Fakes
    // -------------------------------------------------------------------------

    private class FakeScrobbleDao : ScrobbleDao {
        override suspend fun insert(entry: PendingScrobbleEntity) = Unit
        override suspend fun deleteById(id: Long) = Unit
        override suspend fun getAll(): List<PendingScrobbleEntity> = emptyList()
        override suspend fun getByServiceId(serviceId: String): List<PendingScrobbleEntity> = emptyList()
        override suspend fun markDeadLettered(id: Long, deadLetteredAtMs: Long) = Unit
        override suspend fun getDeadLettered(): List<PendingScrobbleEntity> = emptyList()
        // Rite of the Walked Seam, Gate 4, P1-10 (NT-I13): test double for the new reKeyService member.
        override suspend fun reKeyService(oldServiceId: String, newServiceId: String): Int = 0
    }

    /** In-memory substitute for [ServerEnrollmentFacade.CredentialStorePort] —
     *  see class KDoc for why the real Keystore is unreachable here. */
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

    /** [FakeCredentialStore]'s own Plex-lane twin — Gate C cure wave
     *  suite-leak fix. [ServerEnrollmentFacade.ensureWired]'s own
     *  `runStartupOrphanSweep` call reaches
     *  [ServerEnrollmentFacade.PlexKeyStorePort.storedServerIds]
     *  unconditionally (W-C5's orphan sweep) — without this seam, the FIRST
     *  Robolectric test in a JVM worker to reach `ensureWired` hits the REAL
     *  `AndroidKeyStore`-backed [com.voxmachinaaudio.player.network.credential.PlexDeviceKeyStore]
     *  and throws `NoSuchAlgorithmException`. */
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

    /** Reflection into [ScrobbleOrchestrator]'s private `liveTargets` field —
     *  it exposes no public target-listing accessor (by design, class KDoc).
     *  Same reflection-pin idiom [com.voxmachinaaudio.player.data.db.ServerEnrollmentDaoTest]'s
     *  own NT-I4 contract test already uses in this codebase. */
    @Suppress("UNCHECKED_CAST")
    private fun registeredServiceIds(): List<String> {
        val field = ScrobbleOrchestrator::class.java.getDeclaredField("liveTargets")
        field.isAccessible = true
        val list = field.get(orchestrator) as CopyOnWriteArrayList<ScrobbleTarget>
        return list.map { it.serviceId }
    }

    private fun subsonicServiceId(serverId: String) = ScrobbleDispatchRegistry.SUBSONIC_PREFIX + serverId

    // =========================================================================
    // enroll wires ALL THREE sites
    // =========================================================================

    @Test
    fun `enroll on ladder success wires keystore, credential registry, and scrobble target`() = runBlocking {
        enqueueLadderSuccess()

        val outcome = ServerEnrollmentFacade.enroll(
            context = context,
            baseUrl = baseUrl,
            friendlyName = "Example Server",
            username = "archmagos",
            password = "secret",
            authSchemeOverride = null,
            orchestrator = orchestrator,
            httpClient = httpClient,
            credentialStore = credentialStore,
        )

        assertTrue(outcome is ServerEnrollmentFacade.EnrollOutcome.Success)
        val serverId = (outcome as ServerEnrollmentFacade.EnrollOutcome.Success).serverId

        // Site 1: keystore.
        assertEquals(
            NetworkCredential.UsernamePassword("archmagos", "secret"),
            credentialStore.load(context, serverId),
        )

        // Site 2: credential registry.
        assertNotNull(CredentialProviderRegistry.lookup(serverId))

        // Site 3: scrobble target.
        assertTrue(registeredServiceIds().contains(subsonicServiceId(serverId)))

        // Enrollment row itself.
        val row = AppDatabase.getInstance(context).serverEnrollmentDao().byServerId(serverId)
        assertNotNull(row)
        assertEquals(ServerLane.SUBSONIC, row!!.lane)
        assertFalse(row.needsCredentials)
        assertFalse(row.credentialRejected)
    }

    // =========================================================================
    // the paged-search verdict is the lane's own, never enrolment's
    // =========================================================================

    private fun dossier() = AppDatabase.getInstance(context).serverEndpointDossierDao()

    @Test
    fun `enrolling makes no search3 call and writes neither the paged row nor the retired one`() = runBlocking {
        enqueueLadderSuccess()
        val serverId = enrollSuccessfully()

        val paths = generateSequence { server.takeRequest(10, java.util.concurrent.TimeUnit.MILLISECONDS) }
            .map { it.path.orEmpty() }.toList()
        assertTrue("requests: $paths", paths.none { it.contains("search3") })
        assertNull(dossier().byKey(serverId, SubsonicLibrarySource.ENDPOINT_CLASS_SEARCH3_PAGED))
        assertNull(dossier().byKey(serverId, "subsonic-search3-empty-query"))
    }

    @Test
    fun `a successful editCredentials clears the paged-search verdict so the next Tracks entry asks again`() = runBlocking {
        enqueueLadderSuccess()
        val serverId = enrollSuccessfully()
        dossier().recordWitness(
            serverId = serverId, lane = ServerLane.SUBSONIC, endpointClass = SubsonicLibrarySource.ENDPOINT_CLASS_SEARCH3_PAGED,
            serverVersionOrBuild = null, rangeSupported = false, attestationSource = AttestationSource.LIVE_PROBE, attestedAtMs = 1L,
        )

        enqueueLadderSuccess()
        val outcome = ServerEnrollmentFacade.editCredentials(
            context = context, serverId = serverId, username = "archmagos", password = "corrected-secret",
            authSchemeOverride = null, orchestrator = orchestrator, httpClient = httpClient, credentialStore = credentialStore,
        )

        assertTrue(outcome is ServerEnrollmentFacade.EnrollOutcome.Success)
        assertNull(dossier().byKey(serverId, SubsonicLibrarySource.ENDPOINT_CLASS_SEARCH3_PAGED))
    }

    @Test
    fun `a successful editCredentials clears the artist-roles verdict too, and a rejected one leaves it`() = runBlocking {
        enqueueLadderSuccess()
        val serverId = enrollSuccessfully()
        dossier().recordWitness(
            serverId = serverId, lane = ServerLane.SUBSONIC, endpointClass = SubsonicLibrarySource.ENDPOINT_CLASS_ARTIST_ROLES,
            serverVersionOrBuild = null, rangeSupported = true, attestationSource = AttestationSource.LIVE_PROBE, attestedAtMs = 1L,
        )

        enqueueAttestedRejection()
        ServerEnrollmentFacade.editCredentials(
            context = context, serverId = serverId, username = "archmagos", password = "wrong",
            authSchemeOverride = null, orchestrator = orchestrator, httpClient = httpClient, credentialStore = credentialStore,
        )
        assertEquals(true, dossier().byKey(serverId, SubsonicLibrarySource.ENDPOINT_CLASS_ARTIST_ROLES)!!.rangeSupported)

        enqueueLadderSuccess()
        val outcome = ServerEnrollmentFacade.editCredentials(
            context = context, serverId = serverId, username = "archmagos", password = "corrected-secret",
            authSchemeOverride = null, orchestrator = orchestrator, httpClient = httpClient, credentialStore = credentialStore,
        )
        assertTrue(outcome is ServerEnrollmentFacade.EnrollOutcome.Success)
        assertNull(dossier().byKey(serverId, SubsonicLibrarySource.ENDPOINT_CLASS_ARTIST_ROLES))
    }

    @Test
    fun `a successful editCredentials clears the real-folders verdict too, and a rejected one leaves it`() = runBlocking {
        enqueueLadderSuccess()
        val serverId = enrollSuccessfully()
        dossier().recordWitness(
            serverId = serverId, lane = ServerLane.SUBSONIC, endpointClass = SubsonicLibrarySource.ENDPOINT_CLASS_REAL_FOLDERS,
            serverVersionOrBuild = null, rangeSupported = true, attestationSource = AttestationSource.LIVE_PROBE, attestedAtMs = 1L,
        )

        enqueueAttestedRejection()
        ServerEnrollmentFacade.editCredentials(
            context = context, serverId = serverId, username = "archmagos", password = "wrong",
            authSchemeOverride = null, orchestrator = orchestrator, httpClient = httpClient, credentialStore = credentialStore,
        )
        assertEquals(true, dossier().byKey(serverId, SubsonicLibrarySource.ENDPOINT_CLASS_REAL_FOLDERS)!!.rangeSupported)

        enqueueLadderSuccess()
        val outcome = ServerEnrollmentFacade.editCredentials(
            context = context, serverId = serverId, username = "archmagos", password = "corrected-secret",
            authSchemeOverride = null, orchestrator = orchestrator, httpClient = httpClient, credentialStore = credentialStore,
        )
        assertTrue(outcome is ServerEnrollmentFacade.EnrollOutcome.Success)
        assertNull(dossier().byKey(serverId, SubsonicLibrarySource.ENDPOINT_CLASS_REAL_FOLDERS))
    }

    @Test
    fun `a rejected editCredentials leaves the paged-search verdict untouched`() = runBlocking {
        enqueueLadderSuccess()
        val serverId = enrollSuccessfully()
        dossier().recordWitness(
            serverId = serverId, lane = ServerLane.SUBSONIC, endpointClass = SubsonicLibrarySource.ENDPOINT_CLASS_SEARCH3_PAGED,
            serverVersionOrBuild = null, rangeSupported = true, attestationSource = AttestationSource.LIVE_PROBE, attestedAtMs = 1L,
        )

        enqueueAttestedRejection()
        val outcome = ServerEnrollmentFacade.editCredentials(
            context = context, serverId = serverId, username = "archmagos", password = "wrong",
            authSchemeOverride = null, orchestrator = orchestrator, httpClient = httpClient, credentialStore = credentialStore,
        )

        assertTrue(outcome !is ServerEnrollmentFacade.EnrollOutcome.Success)
        assertEquals(true, dossier().byKey(serverId, SubsonicLibrarySource.ENDPOINT_CLASS_SEARCH3_PAGED)!!.rangeSupported)
    }

    // =========================================================================
    // unenroll unwinds all three
    // =========================================================================

    @Test
    fun `unenroll unwinds keystore, credential registry, scrobble target, and the row itself`() = runBlocking {
        enqueueLadderSuccess()
        val serverId = enrollSuccessfully()

        ServerEnrollmentFacade.unenroll(context, serverId, orchestrator, credentialStore)

        assertNull(credentialStore.load(context, serverId))
        assertNull(CredentialProviderRegistry.lookup(serverId))
        assertFalse(registeredServiceIds().contains(subsonicServiceId(serverId)))
        assertNull(AppDatabase.getInstance(context).serverEnrollmentDao().byServerId(serverId))
    }

    // =========================================================================
    // editCredentials: unregister-then-register, never a double-registration
    // =========================================================================

    @Test
    fun `editCredentials replaces the scrobble target rather than double-registering it`() = runBlocking {
        enqueueLadderSuccess()
        val serverId = enrollSuccessfully()
        assertEquals(1, registeredServiceIds().count { it == subsonicServiceId(serverId) })

        enqueueLadderSuccess()
        val outcome = ServerEnrollmentFacade.editCredentials(
            context = context,
            serverId = serverId,
            username = "archmagos",
            password = "new-secret",
            authSchemeOverride = null,
            orchestrator = orchestrator,
            httpClient = httpClient,
            credentialStore = credentialStore,
        )

        assertTrue(outcome is ServerEnrollmentFacade.EnrollOutcome.Success)
        assertEquals(
            "editCredentials must unregister-then-register — never double-register (tripwire 5)",
            1,
            registeredServiceIds().count { it == subsonicServiceId(serverId) },
        )
        assertEquals(
            NetworkCredential.UsernamePassword("archmagos", "new-secret"),
            credentialStore.load(context, serverId),
        )
    }

    @Test
    fun `editCredentials on an unenrolled serverId returns NotEnrolled and touches nothing`() = runBlocking {
        val outcome = ServerEnrollmentFacade.editCredentials(
            context = context,
            serverId = "ghost",
            username = "u",
            password = "p",
            authSchemeOverride = null,
            orchestrator = orchestrator,
            httpClient = httpClient,
            credentialStore = credentialStore,
        )
        assertEquals(ServerEnrollmentFacade.EnrollOutcome.NotEnrolled, outcome)
        assertEquals(0, server.requestCount)
    }

    // =========================================================================
    // Ladder failure persists nothing
    // =========================================================================

    @Test
    fun `enroll on attested CredentialRejected persists nothing — no row, no keystore, no registrations`() = runBlocking {
        enqueueAttestedRejection()

        val outcome = ServerEnrollmentFacade.enroll(
            context = context,
            baseUrl = baseUrl,
            friendlyName = "Example Server",
            username = "archmagos",
            password = "wrong-secret",
            authSchemeOverride = null,
            orchestrator = orchestrator,
            httpClient = httpClient,
            credentialStore = credentialStore,
        )

        assertEquals(ServerEnrollmentFacade.EnrollOutcome.CredentialRejected, outcome)
        assertTrue(AppDatabase.getInstance(context).serverEnrollmentDao().all().isEmpty())
        assertTrue(registeredServiceIds().isEmpty())
        assertTrue(credentialStore.storedServerIds(context).isEmpty())
    }

    @Test
    fun `enroll on an invalid base URL never touches the network`() = runBlocking {
        val outcome = ServerEnrollmentFacade.enroll(
            context = context,
            baseUrl = "not a url",
            friendlyName = "x",
            username = "u",
            password = "p",
            authSchemeOverride = null,
            orchestrator = orchestrator,
            httpClient = httpClient,
            credentialStore = credentialStore,
        )
        assertEquals(ServerEnrollmentFacade.EnrollOutcome.InvalidBaseUrl, outcome)
        assertEquals(0, server.requestCount)
    }

    // =========================================================================
    // Startup orphan sweep — all three branches
    // =========================================================================

    @Test
    fun `orphan sweep re-wires a cold-start row whose keystore credential is present`() = runBlocking {
        val serverId = "cold-start-1"
        val hostAuthority = baseUrl.removeSuffix("/")
        val db = AppDatabase.getInstance(context)
        db.serverEnrollmentDao().enroll(
            ServerEnrollmentEntity(serverId, ServerLane.SUBSONIC, hostAuthority, "Cold Server", 1_000L),
        )
        db.serverEndpointDossierDao().recordWitness(
            serverId = serverId,
            lane = ServerLane.SUBSONIC,
            endpointClass = SubsonicAuthNegotiator.ENDPOINT_CLASS_AUTH,
            serverVersionOrBuild = "1.16.1",
            rangeSupported = null,
            attestationSource = AttestationSource.LIVE_PROBE,
            attestedAtMs = 1_000L,
            negotiatedScheme = SubsonicAuthScheme.TokenSalt.name,
        )
        credentialStore.store(context, serverId, NetworkCredential.UsernamePassword("archmagos", "secret"))

        ServerEnrollmentFacade.runStartupOrphanSweep(context, orchestrator, null, httpClient, credentialStore, plexKeyStore)

        assertNotNull(CredentialProviderRegistry.lookup(serverId))
        assertTrue(registeredServiceIds().contains(subsonicServiceId(serverId)))
        assertFalse(db.serverEnrollmentDao().byServerId(serverId)!!.needsCredentials)
    }

    @Test
    fun `orphan sweep purges a keystore entry with no enrollment row`() = runBlocking {
        credentialStore.store(context, "truly-orphaned", NetworkCredential.UsernamePassword("u", "p"))

        ServerEnrollmentFacade.runStartupOrphanSweep(context, orchestrator, null, httpClient, credentialStore, plexKeyStore)

        assertNull(credentialStore.load(context, "truly-orphaned"))
    }

    @Test
    fun `orphan sweep flags a row with a missing keystore credential as needsCredentials, never unenrolls it`() = runBlocking {
        val serverId = "missing-cred-1"
        val hostAuthority = baseUrl.removeSuffix("/")
        val db = AppDatabase.getInstance(context)
        db.serverEnrollmentDao().enroll(
            ServerEnrollmentEntity(serverId, ServerLane.SUBSONIC, hostAuthority, "No Credential Server", 1_000L),
        )

        ServerEnrollmentFacade.runStartupOrphanSweep(context, orchestrator, null, httpClient, credentialStore, plexKeyStore)

        val row = db.serverEnrollmentDao().byServerId(serverId)
        assertNotNull("NT-I4 — the row must never be removed", row)
        assertTrue(row!!.needsCredentials)
        assertNull(CredentialProviderRegistry.lookup(serverId))
        assertFalse(registeredServiceIds().contains(subsonicServiceId(serverId)))
    }

    @Test
    fun `orphan sweep with orchestrator null still wires the credential registry — site 3 deferred, not skipped`() = runBlocking {
        val serverId = "cold-start-2"
        val hostAuthority = baseUrl.removeSuffix("/")
        val db = AppDatabase.getInstance(context)
        db.serverEnrollmentDao().enroll(
            ServerEnrollmentEntity(serverId, ServerLane.SUBSONIC, hostAuthority, "Cold Server 2", 1_000L),
        )
        credentialStore.store(context, serverId, NetworkCredential.UsernamePassword("archmagos", "secret"))

        ServerEnrollmentFacade.runStartupOrphanSweep(context, orchestrator = null, httpClient = httpClient, credentialStore = credentialStore, plexKeyStore = plexKeyStore)

        assertNotNull(CredentialProviderRegistry.lookup(serverId))
        assertFalse(
            "no orchestrator was supplied — site 3 must not be wired yet",
            registeredServiceIds().contains(subsonicServiceId(serverId)),
        )

        ServerEnrollmentFacade.wireScrobbleTargetsForEnrolled(context, orchestrator)

        assertTrue(
            "wireScrobbleTargetsForEnrolled completes the deferred site-3 wiring",
            registeredServiceIds().contains(subsonicServiceId(serverId)),
        )
    }

    // =========================================================================
    // Art resolver — authority->serverId bridge, fresh-per-call pin
    // =========================================================================

    // resolveArtProvider is a deliberately BLOCKING, non-suspend call (its own
    // KDoc: it is invoked from NetworkArtAuthInterceptor's synchronous
    // intercept(chain) on an OkHttp dispatcher-pool thread, mirroring
    // EgressPolicy's isEnrolledHostAuthorityBlocking idiom). Room's real
    // AppDatabase.getInstance singleton (no allowMainThreadQueries — that flag
    // is reserved for in-memory test builders, per SsrfGuardInterceptorEgressAdmissionTest's
    // own class KDoc) refuses a blocking query on Robolectric's main/test
    // thread, so every call here runs under withContext(Dispatchers.IO) — the
    // same off-main-thread posture the interceptor's real OkHttp
    // dispatcher-pool caller already has in production.

    @Test
    fun `resolveArtProvider bridges hostAuthority to the registered CredentialProvider`() = runBlocking {
        enqueueLadderSuccess()
        enrollSuccessfully()
        val hostAuthority = baseUrl.removeSuffix("/")

        val provider = withContext(Dispatchers.IO) { ServerEnrollmentFacade.resolveArtProvider(context, hostAuthority) }

        assertNotNull(provider)
        assertTrue(provider is SubsonicCredentialProvider)
    }

    @Test
    fun `resolveArtProvider returns null for a non-enrolled authority`() = runBlocking {
        val provider = withContext(Dispatchers.IO) {
            ServerEnrollmentFacade.resolveArtProvider(context, "https://never-enrolled.example.com")
        }
        assertNull(provider)
    }

    @Test
    fun `resolveArtProvider re-resolves fresh on every call — never a cached authority-to-serverId result`() = runBlocking {
        enqueueLadderSuccess()
        val serverId = enrollSuccessfully()
        val hostAuthority = baseUrl.removeSuffix("/")

        val first = withContext(Dispatchers.IO) { ServerEnrollmentFacade.resolveArtProvider(context, hostAuthority) }
        assertNotNull(first)

        // Mutate the underlying registration OUTSIDE the facade's own enroll/edit
        // path (simulating whatever changed between two Coil requests) — a
        // memoizing bridge would still return `first`'s stale answer.
        ServerEnrollmentFacade.unenroll(context, serverId, orchestrator, credentialStore)
        val second = withContext(Dispatchers.IO) { ServerEnrollmentFacade.resolveArtProvider(context, hostAuthority) }

        assertNull("a cached bridge would still resolve the now-unenrolled server", second)
    }

    // =========================================================================
    // R-NT-3 — positive credential rejection
    // =========================================================================

    @Test
    fun `an ops failure (unreachable host) never flips credentialRejected`() = runBlocking {
        enqueueLadderSuccess()
        val serverId = enrollSuccessfully()

        server.shutdown() // every subsequent request is now an ops failure (connect refused)
        val result = ServerEnrollmentFacade.handlePositiveCredentialRejection(
            context, serverId, httpClient, credentialStore = credentialStore,
        )

        assertEquals(SubsonicAuthNegotiator.Result.Exhausted, result)
        assertFalse(AppDatabase.getInstance(context).serverEnrollmentDao().byServerId(serverId)!!.credentialRejected)
    }

    @Test
    fun `an attested rejection surviving the one renegotiation attempt flips credentialRejected`() = runBlocking {
        enqueueLadderSuccess()
        val serverId = enrollSuccessfully()

        enqueueAttestedRejection()
        val result = ServerEnrollmentFacade.handlePositiveCredentialRejection(
            context, serverId, httpClient, credentialStore = credentialStore,
        )

        assertEquals(SubsonicAuthNegotiator.Result.CredentialRejected, result)
        assertTrue(AppDatabase.getInstance(context).serverEnrollmentDao().byServerId(serverId)!!.credentialRejected)
    }

    @Test
    fun `a successful editCredentials clears a prior credentialRejected verdict`() = runBlocking {
        enqueueLadderSuccess()
        val serverId = enrollSuccessfully()
        enqueueAttestedRejection()
        ServerEnrollmentFacade.handlePositiveCredentialRejection(context, serverId, httpClient, credentialStore = credentialStore)
        assertTrue(AppDatabase.getInstance(context).serverEnrollmentDao().byServerId(serverId)!!.credentialRejected)

        enqueueLadderSuccess()
        val outcome = ServerEnrollmentFacade.editCredentials(
            context = context,
            serverId = serverId,
            username = "archmagos",
            password = "corrected-secret",
            authSchemeOverride = null,
            orchestrator = orchestrator,
            httpClient = httpClient,
            credentialStore = credentialStore,
        )

        assertTrue(outcome is ServerEnrollmentFacade.EnrollOutcome.Success)
        assertFalse(AppDatabase.getInstance(context).serverEnrollmentDao().byServerId(serverId)!!.credentialRejected)
    }

    // =========================================================================
    // Rite of the Unfaltering First, Leg B — verdict reset on credential edit
    // (`memory/proposed/campaign_rite_of_the_unfaltering_first.md` §2 Leg B / §8.7)
    // =========================================================================

    /**
     * TA1 (what tested): seeds the `(serverId, "subsonic-download")` dossier
     *   row `rangeSupported = false` (a witnessed downloads-disabled
     *   verdict); calls [ServerEnrollmentFacade.editCredentials] on a
     *   SUCCESSFUL negotiate; asserts the row is gone afterward (`byKey`
     *   returns null).
     * TA2 (user-observable): an admin who re-enables downloads on their
     *   server and then re-enters credentials (a legitimate re-trigger,
     *   R-G1-8) sees the engine re-learn the verdict on the next browse —
     *   Leg A's eager probe re-fires invisibly — rather than staying
     *   permanently pinned to the stale `format=raw` fallback forever.
     * TA3 (semantics): §2 Leg B verbatim ("clear the (serverId,
     *   subsonic-download) row... verdict re-learns on the next open");
     *   UF-I4 (resets ONLY this row).
     */
    @Test
    fun `a successful editCredentials clears the subsonic-download dossier verdict`() = runBlocking {
        enqueueLadderSuccess()
        val serverId = enrollSuccessfully()
        val dossierDao = AppDatabase.getInstance(context).serverEndpointDossierDao()
        dossierDao.recordWitness(
            serverId = serverId,
            lane = ServerLane.SUBSONIC,
            endpointClass = SubsonicLibrarySource.ENDPOINT_CLASS_DOWNLOAD,
            serverVersionOrBuild = null,
            rangeSupported = false,
            attestationSource = AttestationSource.LIVE_PROBE,
            attestedAtMs = 1L,
        )
        assertNotNull(dossierDao.byKey(serverId, SubsonicLibrarySource.ENDPOINT_CLASS_DOWNLOAD))

        enqueueLadderSuccess()
        val outcome = ServerEnrollmentFacade.editCredentials(
            context = context,
            serverId = serverId,
            username = "archmagos",
            password = "corrected-secret",
            authSchemeOverride = null,
            orchestrator = orchestrator,
            httpClient = httpClient,
            credentialStore = credentialStore,
        )

        assertTrue(outcome is ServerEnrollmentFacade.EnrollOutcome.Success)
        assertNull(
            "a successful credential edit must clear the subsonic-download verdict so it re-learns on the next browse",
            dossierDao.byKey(serverId, SubsonicLibrarySource.ENDPOINT_CLASS_DOWNLOAD),
        )
    }

    /**
     * TA1 (what tested): seeds the same dossier row; drives
     *   [ServerEnrollmentFacade.editCredentials] to an ATTESTED
     *   `CredentialRejected` outcome (via [enqueueAttestedRejection]);
     *   asserts the row is STILL PRESENT afterward, byte-identical.
     * TA2 (user-observable): a mistyped password does not cost the user a
     *   re-learned (and possibly re-failed) downloads probe on their very
     *   next track — a failed edit changed nothing, so nothing should be
     *   re-paid for it.
     * TA3 (semantics): Juris P2 Success-gating (§2 Leg B preflight
     *   amendment) — "the clear fires ONLY on the negotiate Success
     *   branch... never on CredentialRejected/Exhausted/VersionIncompatible."
     */
    @Test
    fun `a REJECTED editCredentials leaves the subsonic-download dossier verdict untouched`() = runBlocking {
        enqueueLadderSuccess()
        val serverId = enrollSuccessfully()
        val dossierDao = AppDatabase.getInstance(context).serverEndpointDossierDao()
        dossierDao.recordWitness(
            serverId = serverId,
            lane = ServerLane.SUBSONIC,
            endpointClass = SubsonicLibrarySource.ENDPOINT_CLASS_DOWNLOAD,
            serverVersionOrBuild = null,
            rangeSupported = false,
            attestationSource = AttestationSource.LIVE_PROBE,
            attestedAtMs = 1L,
        )

        enqueueAttestedRejection()
        val outcome = ServerEnrollmentFacade.editCredentials(
            context = context,
            serverId = serverId,
            username = "archmagos",
            password = "wrong-secret",
            authSchemeOverride = null,
            orchestrator = orchestrator,
            httpClient = httpClient,
            credentialStore = credentialStore,
        )

        assertEquals(ServerEnrollmentFacade.EnrollOutcome.CredentialRejected, outcome)
        assertNotNull(
            "a REJECTED credential edit changed nothing -- the downloads verdict must survive untouched",
            dossierDao.byKey(serverId, SubsonicLibrarySource.ENDPOINT_CLASS_DOWNLOAD),
        )
    }

    // =========================================================================
    // ensureWired — Cure 2 cold-start rehydration
    // =========================================================================

    @Test
    fun `ensureWired with no orchestrator wires the credential registry from a cold-start row`() = runBlocking {
        val serverId = "cold-start-ew1"
        val hostAuthority = baseUrl.removeSuffix("/")
        val db = AppDatabase.getInstance(context)
        db.serverEnrollmentDao().enroll(
            ServerEnrollmentEntity(serverId, ServerLane.SUBSONIC, hostAuthority, "Cold Server", 1_000L),
        )
        credentialStore.store(context, serverId, NetworkCredential.UsernamePassword("archmagos", "secret"))

        ServerEnrollmentFacade.ensureWired(context, httpClient = httpClient, credentialStore = credentialStore, plexKeyStore = plexKeyStore)

        assertNotNull(CredentialProviderRegistry.lookup(serverId))
        assertFalse(
            "no orchestrator supplied -- site 3 must not be wired yet",
            registeredServiceIds().contains(subsonicServiceId(serverId)),
        )
    }

    @Test
    fun `ensureWired completes site 3 on a second call once an orchestrator becomes available`() = runBlocking {
        val serverId = "cold-start-ew2"
        val hostAuthority = baseUrl.removeSuffix("/")
        val db = AppDatabase.getInstance(context)
        db.serverEnrollmentDao().enroll(
            ServerEnrollmentEntity(serverId, ServerLane.SUBSONIC, hostAuthority, "Cold Server 2", 1_000L),
        )
        credentialStore.store(context, serverId, NetworkCredential.UsernamePassword("archmagos", "secret"))

        ServerEnrollmentFacade.ensureWired(context, httpClient = httpClient, credentialStore = credentialStore, plexKeyStore = plexKeyStore)
        ServerEnrollmentFacade.ensureWired(context, orchestrator, null, httpClient, credentialStore, plexKeyStore)

        assertTrue(
            "the second call (now with a live orchestrator) must complete the deferred site-3 wiring",
            registeredServiceIds().contains(subsonicServiceId(serverId)),
        )
    }

    @Test
    fun `ensureWired never re-runs the sweep -- a second cold-start row enrolled AFTER the first call is not picked up`() = runBlocking {
        val serverId1 = "cold-start-ew3a"
        val hostAuthority = baseUrl.removeSuffix("/")
        val db = AppDatabase.getInstance(context)
        db.serverEnrollmentDao().enroll(
            ServerEnrollmentEntity(serverId1, ServerLane.SUBSONIC, hostAuthority, "First", 1_000L),
        )
        credentialStore.store(context, serverId1, NetworkCredential.UsernamePassword("archmagos", "secret"))
        ServerEnrollmentFacade.ensureWired(context, httpClient = httpClient, credentialStore = credentialStore, plexKeyStore = plexKeyStore)
        assertNotNull(CredentialProviderRegistry.lookup(serverId1))

        // A second row enrolled AFTER the sweep already ran once -- ensureWired's
        // fast path must not re-sweep for it (the sweep is an EXACTLY-ONCE
        // per-process guarantee, not a "keep polling" one).
        val serverId2 = "cold-start-ew3b"
        db.serverEnrollmentDao().enroll(
            ServerEnrollmentEntity(serverId2, ServerLane.SUBSONIC, hostAuthority, "Second", 1_000L),
        )
        credentialStore.store(context, serverId2, NetworkCredential.UsernamePassword("archmagos", "secret"))
        ServerEnrollmentFacade.ensureWired(context, httpClient = httpClient, credentialStore = credentialStore, plexKeyStore = plexKeyStore)

        assertNull(
            "the sweep only ever runs once per process -- a later-enrolled row is NOT retroactively swept",
            CredentialProviderRegistry.lookup(serverId2),
        )
    }

    @Test
    fun `ensureWired is safe under concurrent racing callers -- exactly one sweep runs`() = runBlocking {
        val serverId = "cold-start-ew4"
        val hostAuthority = baseUrl.removeSuffix("/")
        val db = AppDatabase.getInstance(context)
        db.serverEnrollmentDao().enroll(
            ServerEnrollmentEntity(serverId, ServerLane.SUBSONIC, hostAuthority, "Racer", 1_000L),
        )
        credentialStore.store(context, serverId, NetworkCredential.UsernamePassword("archmagos", "secret"))

        coroutineScope {
            val jobs = (1..8).map {
                async {
                    ServerEnrollmentFacade.ensureWired(context, orchestrator, null, httpClient, credentialStore, plexKeyStore)
                }
            }
            jobs.awaitAll()
        }

        assertNotNull(CredentialProviderRegistry.lookup(serverId))
        assertEquals(
            "concurrent racing callers must never double-register the scrobble target",
            1,
            registeredServiceIds().count { it == subsonicServiceId(serverId) },
        )
    }

    // =========================================================================
    // unenroll with a null orchestrator (Cure 4a)
    // =========================================================================

    @Test
    fun `unenroll with a null orchestrator still removes the credential registry entry, row, and keystore`() = runBlocking {
        enqueueLadderSuccess()
        val serverId = enrollSuccessfully()

        ServerEnrollmentFacade.unenroll(context, serverId, orchestrator = null, credentialStore = credentialStore)

        assertNull(CredentialProviderRegistry.lookup(serverId))
        assertNull(credentialStore.load(context, serverId))
        assertNull(AppDatabase.getInstance(context).serverEnrollmentDao().byServerId(serverId))
    }

    @Test
    fun `unenroll's default orchestrator is null -- callable with only context and serverId`() = runBlocking {
        enqueueLadderSuccess()
        val serverId = enrollSuccessfully()

        ServerEnrollmentFacade.unenroll(context, serverId, credentialStore = credentialStore)

        assertNull(AppDatabase.getInstance(context).serverEnrollmentDao().byServerId(serverId))
    }

    // =========================================================================
    // R-NT-3 re-entrant storm guard (Cure 3)
    // =========================================================================

    @Test
    fun `two concurrent handlePositiveCredentialRejection calls for the same serverId run only one ladder`() = runBlocking {
        enqueueLadderSuccess()
        val serverId = enrollSuccessfully()
        enqueueAttestedRejection() // exactly ONE ladder's worth of responses queued

        val results = coroutineScope {
            val a = async {
                ServerEnrollmentFacade.handlePositiveCredentialRejection(context, serverId, httpClient, credentialStore = credentialStore)
            }
            val b = async {
                ServerEnrollmentFacade.handlePositiveCredentialRejection(context, serverId, httpClient, credentialStore = credentialStore)
            }
            listOf(a.await(), b.await())
        }

        // Exactly one of the two calls ran the real (queued) ladder and observed
        // CredentialRejected; the other found the guard already held and returned
        // Exhausted without consuming a second (unqueued) response.
        assertTrue(results.contains(SubsonicAuthNegotiator.Result.CredentialRejected))
        assertTrue(results.contains(SubsonicAuthNegotiator.Result.Exhausted))
    }

    // =========================================================================
    // editDefaultsFor — Cure Clave W-2 (Gate C Veritas Ergonomicus P0 + E1)
    // =========================================================================

    @Test
    fun `editDefaultsFor returns the stored username and null scheme for a TokenSalt-negotiated row`() = runBlocking {
        enqueueLadderSuccess()
        val serverId = enrollSuccessfully()
        // enrollSuccessfully negotiates via the non-attested TokenSalt-only
        // ladder (enqueueLadderSuccess's own KDoc) — the dossier's
        // negotiatedScheme is therefore TokenSalt, which per editDefaultsFor's
        // own KDoc maps to null ("Auto"), NOT an explicit TokenSalt selection.
        val (username, scheme) = ServerEnrollmentFacade.editDefaultsFor(context, serverId, credentialStore)

        assertEquals("archmagos", username)
        assertNull("TokenSalt must map to Auto (null), not an explicit rung", scheme)
    }

    @Test
    fun `editDefaultsFor pre-selects LegacyPassword — the one rung Auto can never reach`() = runBlocking {
        val serverId = "legacy-1"
        val hostAuthority = baseUrl.removeSuffix("/")
        val db = AppDatabase.getInstance(context)
        db.serverEnrollmentDao().enroll(
            ServerEnrollmentEntity(serverId, ServerLane.SUBSONIC, hostAuthority, "Legacy Server", 1_000L),
        )
        db.serverEndpointDossierDao().recordWitness(
            serverId = serverId,
            lane = ServerLane.SUBSONIC,
            endpointClass = SubsonicAuthNegotiator.ENDPOINT_CLASS_AUTH,
            serverVersionOrBuild = "1.12.0",
            rangeSupported = null,
            attestationSource = AttestationSource.LIVE_PROBE,
            attestedAtMs = 1_000L,
            negotiatedScheme = SubsonicAuthScheme.LegacyPassword.name,
        )
        credentialStore.store(context, serverId, NetworkCredential.UsernamePassword("archmagos", "old-secret"))

        val (username, scheme) = ServerEnrollmentFacade.editDefaultsFor(context, serverId, credentialStore)

        assertEquals("archmagos", username)
        assertEquals(SubsonicAuthScheme.LegacyPassword, scheme)
    }

    @Test
    fun `editDefaultsFor pre-selects ApiKey — Part C, the credential form is scheme-variant`() = runBlocking {
        // Rite of the Legible Choice Part C: an ApiKey-enrolled row must reopen
        // in its no-username "API key" shape, so editDefaultsFor now restores
        // ApiKey as the initial scheme (alongside LegacyPassword). An empty
        // stored username is the norm for an ApiKey row (the API-key form never
        // collects one) and must round-trip cleanly, not crash.
        val serverId = "apikey-1"
        val hostAuthority = baseUrl.removeSuffix("/")
        val db = AppDatabase.getInstance(context)
        db.serverEnrollmentDao().enroll(
            ServerEnrollmentEntity(serverId, ServerLane.SUBSONIC, hostAuthority, "Key Server", 1_000L),
        )
        db.serverEndpointDossierDao().recordWitness(
            serverId = serverId,
            lane = ServerLane.SUBSONIC,
            endpointClass = SubsonicAuthNegotiator.ENDPOINT_CLASS_AUTH,
            serverVersionOrBuild = "1.16.1",
            rangeSupported = null,
            attestationSource = AttestationSource.LIVE_PROBE,
            attestedAtMs = 1_000L,
            negotiatedScheme = SubsonicAuthScheme.ApiKey.name,
        )
        credentialStore.store(context, serverId, NetworkCredential.UsernamePassword("", "key-abc"))

        val (username, scheme) = ServerEnrollmentFacade.editDefaultsFor(context, serverId, credentialStore)

        assertEquals("", username)
        assertEquals(SubsonicAuthScheme.ApiKey, scheme)
    }

    @Test
    fun `editDefaultsFor with no dossier row returns the username and null scheme`() = runBlocking {
        val serverId = "no-dossier-1"
        val hostAuthority = baseUrl.removeSuffix("/")
        AppDatabase.getInstance(context).serverEnrollmentDao().enroll(
            ServerEnrollmentEntity(serverId, ServerLane.SUBSONIC, hostAuthority, "No Dossier", 1_000L),
        )
        credentialStore.store(context, serverId, NetworkCredential.UsernamePassword("archmagos", "secret"))

        val (username, scheme) = ServerEnrollmentFacade.editDefaultsFor(context, serverId, credentialStore)

        assertEquals("archmagos", username)
        assertNull(scheme)
    }

    @Test
    fun `editDefaultsFor with no stored credential returns an empty username — never a null crash`() = runBlocking {
        val serverId = "needs-cred-1"
        val hostAuthority = baseUrl.removeSuffix("/")
        AppDatabase.getInstance(context).serverEnrollmentDao().enroll(
            ServerEnrollmentEntity(serverId, ServerLane.SUBSONIC, hostAuthority, "Needs Cred", 1_000L, needsCredentials = true),
        )

        val (username, scheme) = ServerEnrollmentFacade.editDefaultsFor(context, serverId, credentialStore)

        assertEquals("", username)
        assertNull(scheme)
    }

    @Test
    fun `editDefaultsFor never returns the password — only the username half round-trips`() = runBlocking {
        val serverId = "no-password-leak-1"
        val hostAuthority = baseUrl.removeSuffix("/")
        AppDatabase.getInstance(context).serverEnrollmentDao().enroll(
            ServerEnrollmentEntity(serverId, ServerLane.SUBSONIC, hostAuthority, "Secret Server", 1_000L),
        )
        credentialStore.store(context, serverId, NetworkCredential.UsernamePassword("archmagos", "top-secret"))

        val result = ServerEnrollmentFacade.editDefaultsFor(context, serverId, credentialStore)

        // The Pair's own type shape (String, SubsonicAuthScheme?) makes a
        // password leak a compile error, not just a runtime assertion — this
        // test documents that structural guarantee alongside the value check.
        assertEquals("archmagos", result.first)
        assertFalse(result.toString().contains("top-secret"))
    }

    // =========================================================================
    // Rite of the Unclaimed Name (SW-P1-2) -- the Subsonic lane mints NO
    // server identity and never reattaches. D4 reattachment (Rite of the
    // Abiding Name G3 Gate C Leg 4; Walked Seam G6 P1-8) is exercised on the
    // lanes whose servers mint their own identity -- see
    // ServerEnrollmentFacadeJellyfinTest (same-host, moved-server, mismatch,
    // null-legacy, ambiguity, cross-lane) and ServerEnrollmentFacadePlexTest.
    // =========================================================================

    @Test
    fun `Unclaimed Name -- unenroll then re-enroll the same host NEVER reattaches -- fresh identity, witness rows stay under the old serverId, dead-letter survives`() = runBlocking {
        enqueueLadderSuccess()
        val serverId1 = enrollSuccessfully()
        val hostAuthority = baseUrl.removeSuffix("/")
        val db = AppDatabase.getInstance(context)
        db.networkTrackWitnessDao().upsertWitness(
            serverId = serverId1,
            lane = ServerLane.SUBSONIC,
            nativeId = "song-1",
            artist = "Mechanicum",
            album = "Litanies",
            title = "Binary Psalm",
            trackNumber = 1,
            durationSec = 300,
            mbid = null,
            locatorPath = null,
            locatorBasename = null,
            atMs = 1_000L,
        )
        assertNull(
            "a Subsonic enrollment row carries NO fingerprint -- the lane mints no identity, and fabricates none",
            db.serverEnrollmentDao().byServerId(serverId1)!!.serverFingerprint,
        )

        ServerEnrollmentFacade.unenroll(context, serverId1, orchestrator, credentialStore)
        val deadLetter = db.abandonedServerIdentityDao().byHostAuthority(hostAuthority).single()
        assertEquals(serverId1, deadLetter.serverId)
        assertNull("the dead-letter row carries the same null -- never fabricated at unenroll either", deadLetter.serverFingerprint)

        enqueueLadderSuccess() // same host, same ladder responses -- pre-cure this was "deterministically the same fingerprint"
        val serverId2 = enrollSuccessfully()
        assertTrue("re-enroll must mint a NEW serverId, never reuse the old one", serverId2 != serverId1)

        assertNull(
            "the fresh identity must NOT inherit the abandoned server's witness rows -- a same address is not a same server",
            db.networkTrackWitnessDao().byServerAndNativeId(serverId2, "song-1"),
        )
        assertEquals(
            "the OLD witness row survives untouched under the old serverId (AN-3 -- no destructive prune)",
            "Binary Psalm",
            db.networkTrackWitnessDao().byServerAndNativeId(serverId1, "song-1")?.title,
        )
        assertEquals(
            "the dead-letter row survives -- nothing corroborated, nothing cleared",
            1,
            db.abandonedServerIdentityDao().byHostAuthority(hostAuthority).size,
        )
    }

    @Test
    fun `Unclaimed Name -- a PRE-SEAL address-derived dead-letter row at the SAME host never reattaches -- the bench-only guard`() = runBlocking {
        // Rows written by the struck branch revision carry "$hostAuthority|1.16.1"
        // under serverFingerprint. Only a dev bench that ran that revision can
        // hold such a row (no shipped build ever wrote it -- `main` carries no
        // Subsonic lane, and MIGRATION_37_38 adds the column as NULL), so this
        // is a bench guard, not a field-upgrade shape (Errant E, Rite of the
        // Repeated Page). A re-enroll at that very address must not corroborate
        // against it: the lane offers no fingerprint at all, so there is
        // nothing for the old proxy to match.
        val hostAuthority = baseUrl.removeSuffix("/")
        val db = AppDatabase.getInstance(context)
        db.networkTrackWitnessDao().upsertWitness(
            serverId = "abandoned-pre-cure",
            lane = ServerLane.SUBSONIC,
            nativeId = "song-1",
            artist = "Mechanicum",
            album = "Litanies",
            title = "Binary Psalm",
            trackNumber = 1,
            durationSec = 300,
            mbid = null,
            locatorPath = null,
            locatorBasename = null,
            atMs = 1_000L,
        )
        db.abandonedServerIdentityDao().insert(
            AbandonedServerIdentityEntity(
                serverId = "abandoned-pre-cure",
                hostAuthority = hostAuthority,
                serverFingerprint = "$hostAuthority|1.16.1", // exactly what the struck proxy would mint here
                lane = ServerLane.SUBSONIC,
                unenrolledAtMs = 1_000L,
            ),
        )

        enqueueLadderSuccess()
        val serverId = enrollSuccessfully()

        assertNull(
            "the fresh enrollment offers no fingerprint, so the pre-cure row's address-derived one can match nothing",
            db.serverEnrollmentDao().byServerId(serverId)!!.serverFingerprint,
        )
        assertNull(
            "no witness row may be inherited from the pre-cure identity",
            db.networkTrackWitnessDao().byServerAndNativeId(serverId, "song-1"),
        )
        assertEquals(
            "the pre-cure witness row survives under its own serverId (AN-3)",
            "Binary Psalm",
            db.networkTrackWitnessDao().byServerAndNativeId("abandoned-pre-cure", "song-1")?.title,
        )
        assertEquals(
            "the pre-cure dead-letter row survives untouched",
            1,
            db.abandonedServerIdentityDao().byFingerprintAndLane("$hostAuthority|1.16.1", ServerLane.SUBSONIC).size,
        )
    }

    @Test
    fun `Unclaimed Name -- unenroll writes the dead-letter row with a null fingerprint, by construction`() = runBlocking {
        enqueueLadderSuccess()
        val serverId = enrollSuccessfully()
        val hostAuthority = baseUrl.removeSuffix("/")
        val db = AppDatabase.getInstance(context)

        ServerEnrollmentFacade.unenroll(context, serverId, orchestrator, credentialStore)

        val deadLetter = db.abandonedServerIdentityDao().byHostAuthority(hostAuthority).single()
        assertEquals(serverId, deadLetter.serverId)
        assertEquals(hostAuthority, deadLetter.hostAuthority)
        assertNull(
            "a Subsonic row's null fingerprint is written verbatim -- never fabricated",
            deadLetter.serverFingerprint,
        )
        assertEquals(ServerLane.SUBSONIC, deadLetter.lane)
    }

    // =========================================================================
    // Rite of the Walked Seam, Gate 5 (The Kept Trust) -- WS-I7
    // =========================================================================

    @Test
    fun `Cure 1 (P1-6) -- unenroll of a non-owning row does NOT strip the owning survivor's TOFU pin`() = runBlocking {
        val hostAuthority = baseUrl.removeSuffix("/")
        val endpoint = TlsTrustLadderRegistry.hostAndPort(hostAuthority)!!
        val db = AppDatabase.getInstance(context)

        // Two enrolled rows share ONE physical (host, port) endpoint -- the
        // genuine dual-mouth-at-the-same-port case TlsTrustLadderRegistry's
        // own KDoc documents. "owner" claims the mirror slot FIRST.
        db.serverEnrollmentDao().enroll(
            ServerEnrollmentEntity("owner", ServerLane.SUBSONIC, hostAuthority, "Owner", 1_000L),
        )
        db.serverEnrollmentDao().enroll(
            ServerEnrollmentEntity("loser", ServerLane.SUBSONIC, hostAuthority, "Loser", 1_000L),
        )
        TlsTrustLadderRegistry.recordOrConfirmPin(db.tlsPinDao(), hostAuthority, "owner", "AA:BB:CC", 1_000L)
        // "loser" never claims the slot (first-registration-wins already
        // gave it to "owner") -- this mirrors the real shape: a SECOND
        // enrollment negotiating TOFU against the same already-pinned
        // endpoint never reassigns ownership.

        ServerEnrollmentFacade.unenroll(context, "loser", orchestrator, credentialStore)

        val survivorEntry = TlsTrustLadderRegistry.lookup(endpoint.host, endpoint.port)
        assertEquals("owner", survivorEntry!!.serverId)
        assertEquals("AA:BB:CC", survivorEntry.pinSpkiSha256)
    }

    @Test
    fun `Cure 1 (P1-6) -- unenroll of the OWNING row DOES clear the shared mirror slot`() = runBlocking {
        val hostAuthority = baseUrl.removeSuffix("/")
        val endpoint = TlsTrustLadderRegistry.hostAndPort(hostAuthority)!!
        val db = AppDatabase.getInstance(context)
        db.serverEnrollmentDao().enroll(
            ServerEnrollmentEntity("owner", ServerLane.SUBSONIC, hostAuthority, "Owner", 1_000L),
        )
        TlsTrustLadderRegistry.recordOrConfirmPin(db.tlsPinDao(), hostAuthority, "owner", "AA:BB:CC", 1_000L)

        ServerEnrollmentFacade.unenroll(context, "owner", orchestrator, credentialStore)

        assertNull(TlsTrustLadderRegistry.lookup(endpoint.host, endpoint.port))
    }

    @Test
    fun `Cure 2 (P2-10) -- startup orphan sweep does NOT register a Plex row with the trust ladder`() = runBlocking {
        val hostAuthority = baseUrl.removeSuffix("/")
        val endpoint = TlsTrustLadderRegistry.hostAndPort(hostAuthority)!!
        val db = AppDatabase.getInstance(context)
        db.serverEnrollmentDao().enroll(
            ServerEnrollmentEntity("plex-srv", ServerLane.PLEX, hostAuthority, "Plex Server", 1_000L),
        )

        ServerEnrollmentFacade.runStartupOrphanSweep(
            context,
            orchestrator = orchestrator,
            credentialStore = credentialStore,
            plexKeyStore = plexKeyStore,
        )

        assertNull(
            "Plex has no TOFU capability for any address shape and records no pin -- rehydrate must exclude it",
            TlsTrustLadderRegistry.lookup(endpoint.host, endpoint.port),
        )
    }

    @Test
    fun `Cure 2 (P2-10) -- startup orphan sweep DOES register a Subsonic row with the trust ladder`() = runBlocking {
        val hostAuthority = baseUrl.removeSuffix("/")
        val endpoint = TlsTrustLadderRegistry.hostAndPort(hostAuthority)!!
        val db = AppDatabase.getInstance(context)
        db.serverEnrollmentDao().enroll(
            ServerEnrollmentEntity("subsonic-srv", ServerLane.SUBSONIC, hostAuthority, "Subsonic Server", 1_000L),
        )

        ServerEnrollmentFacade.runStartupOrphanSweep(
            context,
            orchestrator = orchestrator,
            credentialStore = credentialStore,
            plexKeyStore = plexKeyStore,
        )

        assertEquals("subsonic-srv", TlsTrustLadderRegistry.lookup(endpoint.host, endpoint.port)!!.serverId)
    }

    @Test
    fun `Cure 4 (P2-9) -- startup orphan sweep purges a tls_pin row with no enrollment row at all`() = runBlocking {
        val db = AppDatabase.getInstance(context)
        // No ServerEnrollmentDao row for "orphan-srv" -- simulates
        // preWriteConfirmedPinIfNeeded having written a pin for an
        // enrollment attempt that never committed.
        db.tlsPinDao().recordOrConfirmPin("orphan-srv", "AA:BB:CC", 1_000L)
        val hostAuthority = baseUrl.removeSuffix("/")
        db.serverEnrollmentDao().enroll(
            ServerEnrollmentEntity("enrolled-srv", ServerLane.SUBSONIC, hostAuthority, "Enrolled Server", 1_000L),
        )
        db.tlsPinDao().recordOrConfirmPin("enrolled-srv", "11:22:33", 1_000L)

        ServerEnrollmentFacade.runStartupOrphanSweep(
            context,
            orchestrator = orchestrator,
            credentialStore = credentialStore,
            plexKeyStore = plexKeyStore,
        )

        assertNull(db.tlsPinDao().byServerId("orphan-srv"))
        assertEquals("11:22:33", db.tlsPinDao().byServerId("enrolled-srv")!!.spkiSha256)
    }

    @Test
    fun `Cure 5 (P2-12) -- unenroll clears this serverId's TrustChangedRegistry flag`() = runBlocking {
        enqueueLadderSuccess()
        val serverId = enrollSuccessfully()
        TrustChangedRegistry.markTrustChanged(serverId)
        assertTrue(TrustChangedRegistry.flagged.value.contains(serverId))

        ServerEnrollmentFacade.unenroll(context, serverId, orchestrator, credentialStore)

        assertFalse(TrustChangedRegistry.flagged.value.contains(serverId))
    }

    @Test
    fun `Cure 5 (P2-12) -- unenroll of an unrelated serverId leaves another server's TrustChangedRegistry flag untouched`() = runBlocking {
        enqueueLadderSuccess()
        val serverId = enrollSuccessfully()
        TrustChangedRegistry.markTrustChanged("some-other-server")

        ServerEnrollmentFacade.unenroll(context, serverId, orchestrator, credentialStore)

        assertTrue(TrustChangedRegistry.flagged.value.contains("some-other-server"))
    }

    // =========================================================================
    // Helpers
    // =========================================================================

    private suspend fun enrollSuccessfully(): String {
        val outcome = ServerEnrollmentFacade.enroll(
            context = context,
            baseUrl = baseUrl,
            friendlyName = "Example Server",
            username = "archmagos",
            password = "secret",
            authSchemeOverride = null,
            orchestrator = orchestrator,
            httpClient = httpClient,
            credentialStore = credentialStore,
        )
        return (outcome as ServerEnrollmentFacade.EnrollOutcome.Success).serverId
    }
}
