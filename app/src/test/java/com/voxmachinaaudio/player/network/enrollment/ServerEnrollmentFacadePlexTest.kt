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

import com.voxmachinaaudio.player.audio.report.PlaySessionReporterRegistry
import com.voxmachinaaudio.player.audio.scrobble.ScrobbleDispatchRegistry
import com.voxmachinaaudio.player.audio.scrobble.db.PendingScrobbleEntity
import com.voxmachinaaudio.player.audio.scrobble.db.ScrobbleDatabase
import com.voxmachinaaudio.player.data.db.AppDatabase
import com.voxmachinaaudio.player.data.db.ServerLane
import com.voxmachinaaudio.player.network.credential.CredentialProviderRegistry
import com.voxmachinaaudio.player.network.credential.NetworkCredential
import com.voxmachinaaudio.player.network.credential.PlexDeviceKeyStore
import com.voxmachinaaudio.player.network.library.ServerReattachmentSignal
import com.voxmachinaaudio.player.network.plex.PlexApiClient
import com.voxmachinaaudio.player.network.plex.PlexClientIdentity
import com.voxmachinaaudio.player.network.plex.PlexCredentialProvider
import com.voxmachinaaudio.player.network.plex.PlexEd25519
import com.voxmachinaaudio.player.network.trust.TlsTrustLadderRegistry
import com.voxmachinaaudio.player.network.util.EgressPolicy
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.ResponseBody.Companion.toResponseBody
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

/**
 * Round-trip proof for [ServerEnrollmentFacade]'s Plex lane — Native Tongues
 * G4 Gate C ("The Honest Door"). Sibling of [ServerEnrollmentFacadeJellyfinTest] —
 * same Robolectric + MockWebServer + real [AppDatabase] discipline. The Plex
 * `enroll`/`editCredentials` overloads receive an ALREADY-COMPLETED PIN-flow
 * result (this facade never runs the poll loop itself — see
 * [ServerEnrollmentFacade.PlexEnrollCredentials]'s own KDoc), so these tests
 * exercise the confirm-probe + persist + wire sequence, not the poll itself
 * (covered separately by `PlexPinFlowTest`).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class ServerEnrollmentFacadePlexTest {

    private lateinit var server: MockWebServer
    private lateinit var baseUrl: String
    private lateinit var context: android.content.Context
    private lateinit var credentialStore: FakeCredentialStore
    private lateinit var plexKeyStore: FakePlexKeyStore
    private lateinit var reporterScope: CoroutineScope

    private val httpClient = OkHttpClient()
    private val identity = PlexClientIdentity(clientIdentifier = "device-1", deviceName = "Pixel 8", platformVersion = "14", versionName = "2.1.0")

    @Before
    fun setUp() {
        AppDatabase.resetForTest()
        CredentialProviderRegistry.resetForTest()
        TlsTrustLadderRegistry.resetForTest()
        PlaySessionReporterRegistry.resetForTest()
        EgressPolicy.resetForTest()
        ServerEnrollmentFacade.resetForTest()
        ServerReattachmentSignal.resetForTest()
        ScrobbleDatabase.resetForTest()

        server = MockWebServer()
        server.start()
        baseUrl = server.url("/").toString().removeSuffix("/")
        context = RuntimeEnvironment.getApplication()
        credentialStore = FakeCredentialStore()
        plexKeyStore = FakePlexKeyStore()
        reporterScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        PlexDeviceKeyStore.resetCacheForTest()
    }

    @After
    fun tearDown() {
        server.shutdown()
        AppDatabase.resetForTest()
        CredentialProviderRegistry.resetForTest()
        TlsTrustLadderRegistry.resetForTest()
        PlaySessionReporterRegistry.resetForTest()
        EgressPolicy.resetForTest()
        ServerEnrollmentFacade.resetForTest()
        ServerReattachmentSignal.resetForTest()
        ScrobbleDatabase.resetForTest()
        PlexDeviceKeyStore.resetCacheForTest()
    }

    private val identityOk = MockResponse().setBody("""{"MediaContainer":{"machineIdentifier":"plex-srv-1","version":"1.32.0"}}""")

    /** Gate C cure wave W-C2 -- the authenticated confirm-before-persist
     *  `getSections` call [ServerEnrollmentFacade.enroll]/[ServerEnrollmentFacade.editCredentials]
     *  now issue on the SAME rung the ladder confirmed, immediately after
     *  [identityOk]. Every test below that calls enroll/editCredentials
     *  enqueues this SECOND, since MockWebServer serves enqueued responses
     *  in request order. */
    private val sectionsOk = MockResponse().setBody("""{"MediaContainer":{"Directory":[]}}""")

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
     * [ServerEnrollmentFacade.PlexKeyStorePort]'s test double — the real
     * [PlexDeviceKeyStore] is `AndroidKeyStore`-backed and throws
     * `NoSuchAlgorithmException` under Robolectric (the exact limitation
     * [ServerEnrollmentFacade.CredentialStorePort]'s own KDoc documents for
     * its sibling [com.voxmachinaaudio.player.network.credential.NetworkCredentialKeystore]);
     * this in-memory fake is this facade's own Plex-lane twin of
     * [FakeCredentialStore], mirroring its exact shape.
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

    // -------------------------------------------------------------------------
    // enroll -- TokenPaste vessel (no keypair; the leaner path first)
    // -------------------------------------------------------------------------

    @Test
    fun `enroll -- TokenPaste success persists an ENROLLED row and wires the credential registry`() = runBlocking {
        server.enqueue(identityOk)
        server.enqueue(sectionsOk)
        val outcome = ServerEnrollmentFacade.enroll(
            context = context,
            hostAuthority = baseUrl,
            friendlyName = "My Plex",
            credentials = ServerEnrollmentFacade.PlexEnrollCredentials.TokenPaste("eyJlegacyorjwt"),
            httpClient = httpClient,
            credentialStore = credentialStore,
            plexKeyStore = plexKeyStore,
            deviceIdentity = identity,
        )
        assertTrue(outcome is ServerEnrollmentFacade.EnrollOutcome.Success)
        val serverId = (outcome as ServerEnrollmentFacade.EnrollOutcome.Success).serverId

        val row = AppDatabase.getInstance(context).serverEnrollmentDao().byServerId(serverId)
        assertNotNull(row)
        assertEquals(ServerLane.PLEX, row!!.lane)
        assertEquals("plex-srv-1", row.serverFingerprint)
        assertFalse(row.needsCredentials)
        assertFalse(row.credentialRejected)

        assertEquals(NetworkCredential.Token("eyJlegacyorjwt"), credentialStore.load(context, serverId))
        assertTrue(CredentialProviderRegistry.lookup(serverId) is PlexCredentialProvider)
        assertNull("TokenPaste never mints a keypair", plexKeyStore.load(context, serverId))
    }

    @Test
    fun `enroll -- TokenPaste registers a PlaySessionReporter when reporterScope is supplied (wire-owner ruling)`() = runBlocking {
        server.enqueue(identityOk)
        server.enqueue(sectionsOk)
        val outcome = ServerEnrollmentFacade.enroll(
            context = context,
            hostAuthority = baseUrl,
            friendlyName = "My Plex",
            credentials = ServerEnrollmentFacade.PlexEnrollCredentials.TokenPaste("eyJtoken"),
            reporterScope = reporterScope,
            httpClient = httpClient,
            credentialStore = credentialStore,
            deviceIdentity = identity,
        )
        (outcome as ServerEnrollmentFacade.EnrollOutcome.Success)
        assertTrue(PlaySessionReporterRegistry.hasReporters())
    }

    @Test
    fun `enroll -- unreachable identity probe returns Exhausted, persists nothing`() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(500))
        val outcome = ServerEnrollmentFacade.enroll(
            context = context,
            hostAuthority = baseUrl,
            friendlyName = "My Plex",
            credentials = ServerEnrollmentFacade.PlexEnrollCredentials.TokenPaste("eyJtoken"),
            httpClient = httpClient,
            credentialStore = credentialStore,
            deviceIdentity = identity,
        )
        assertEquals(ServerEnrollmentFacade.EnrollOutcome.Exhausted, outcome)
        assertTrue(AppDatabase.getInstance(context).serverEnrollmentDao().all().isEmpty())
    }

    @Test
    fun `enroll -- PinCompleted persists the keypair via PlexDeviceKeyStore`() = runBlocking {
        server.enqueue(identityOk)
        server.enqueue(sectionsOk)
        val keyPair = PlexEd25519.generate()
        val outcome = ServerEnrollmentFacade.enroll(
            context = context,
            hostAuthority = baseUrl,
            friendlyName = "My Plex",
            credentials = ServerEnrollmentFacade.PlexEnrollCredentials.PinCompleted("eyJfreshjwt", keyPair),
            httpClient = httpClient,
            credentialStore = credentialStore,
            plexKeyStore = plexKeyStore,
            deviceIdentity = identity,
        )
        val serverId = (outcome as ServerEnrollmentFacade.EnrollOutcome.Success).serverId
        val storedKeyPair = plexKeyStore.load(context, serverId)
        assertNotNull(storedKeyPair)
        assertEquals(keyPair.kid, storedKeyPair!!.kid)
    }

    // -------------------------------------------------------------------------
    // editCredentials
    // -------------------------------------------------------------------------

    @Test
    fun `editCredentials -- swaps the stored token and re-registers the credential provider`() = runBlocking {
        server.enqueue(identityOk)
        server.enqueue(sectionsOk)
        val enrolled = ServerEnrollmentFacade.enroll(
            context = context, hostAuthority = baseUrl, friendlyName = "My Plex",
            credentials = ServerEnrollmentFacade.PlexEnrollCredentials.TokenPaste("eyJold"),
            httpClient = httpClient, credentialStore = credentialStore, plexKeyStore = plexKeyStore, deviceIdentity = identity,
        )
        val serverId = (enrolled as ServerEnrollmentFacade.EnrollOutcome.Success).serverId

        server.enqueue(identityOk)
        server.enqueue(sectionsOk)
        val outcome = ServerEnrollmentFacade.editCredentials(
            context = context, serverId = serverId,
            credentials = ServerEnrollmentFacade.PlexEnrollCredentials.TokenPaste("eyJnewtoken"),
            httpClient = httpClient, credentialStore = credentialStore, plexKeyStore = plexKeyStore, deviceIdentity = identity,
        )
        assertEquals(ServerEnrollmentFacade.EnrollOutcome.Success(serverId), outcome)
        assertEquals(NetworkCredential.Token("eyJnewtoken"), credentialStore.load(context, serverId))
    }

    @Test
    fun `editCredentials -- a successful re-save drops the recorded Folders verdict, a refused one leaves it`() = runBlocking {
        server.enqueue(identityOk)
        server.enqueue(sectionsOk)
        val enrolled = ServerEnrollmentFacade.enroll(
            context = context, hostAuthority = baseUrl, friendlyName = "My Plex",
            credentials = ServerEnrollmentFacade.PlexEnrollCredentials.TokenPaste("eyJold"),
            httpClient = httpClient, credentialStore = credentialStore, plexKeyStore = plexKeyStore, deviceIdentity = identity,
        )
        val serverId = (enrolled as ServerEnrollmentFacade.EnrollOutcome.Success).serverId
        val dossier = AppDatabase.getInstance(context).serverEndpointDossierDao()
        dossier.recordWitness(
            serverId = serverId, lane = com.voxmachinaaudio.player.data.db.ServerLane.PLEX,
            endpointClass = com.voxmachinaaudio.player.network.plex.PlexLibrarySource.ENDPOINT_CLASS_FOLDERS,
            serverVersionOrBuild = null, rangeSupported = false,
            attestationSource = com.voxmachinaaudio.player.data.db.AttestationSource.LIVE_PROBE, attestedAtMs = 1L,
        )

        server.enqueue(identityOk)
        server.enqueue(MockResponse().setResponseCode(401))
        val refused = ServerEnrollmentFacade.editCredentials(
            context = context, serverId = serverId,
            credentials = ServerEnrollmentFacade.PlexEnrollCredentials.TokenPaste("eyJwrong"),
            httpClient = httpClient, credentialStore = credentialStore, plexKeyStore = plexKeyStore, deviceIdentity = identity,
        )
        assertTrue("expected a refusal, got $refused", refused !is ServerEnrollmentFacade.EnrollOutcome.Success)
        assertEquals(
            "a refused re-save leaves the verdict",
            false,
            dossier.byKey(serverId, com.voxmachinaaudio.player.network.plex.PlexLibrarySource.ENDPOINT_CLASS_FOLDERS)!!.rangeSupported,
        )

        server.enqueue(identityOk)
        server.enqueue(sectionsOk)
        val ok = ServerEnrollmentFacade.editCredentials(
            context = context, serverId = serverId,
            credentials = ServerEnrollmentFacade.PlexEnrollCredentials.TokenPaste("eyJnewtoken"),
            httpClient = httpClient, credentialStore = credentialStore, plexKeyStore = plexKeyStore, deviceIdentity = identity,
        )
        assertEquals(ServerEnrollmentFacade.EnrollOutcome.Success(serverId), ok)
        assertNull(
            "a successful re-save drops it, so the next visit checks again",
            dossier.byKey(serverId, com.voxmachinaaudio.player.network.plex.PlexLibrarySource.ENDPOINT_CLASS_FOLDERS),
        )
    }

    @Test
    fun `editCredentials -- unenrolled serverId returns NotEnrolled`() = runBlocking {
        val outcome = ServerEnrollmentFacade.editCredentials(
            context = context, serverId = "ghost-id",
            credentials = ServerEnrollmentFacade.PlexEnrollCredentials.TokenPaste("eyJtoken"),
            httpClient = httpClient, credentialStore = credentialStore, plexKeyStore = plexKeyStore, deviceIdentity = identity,
        )
        assertEquals(ServerEnrollmentFacade.EnrollOutcome.NotEnrolled, outcome)
    }

    // -------------------------------------------------------------------------
    // unenroll -- dead-letter write + keystore/keypair cleanup
    // -------------------------------------------------------------------------

    @Test
    fun `unenroll -- clears CredentialProviderRegistry, deletes the keypair, writes a lane-PLEX dead-letter row`() = runBlocking {
        server.enqueue(identityOk)
        server.enqueue(sectionsOk)
        val enrolled = ServerEnrollmentFacade.enroll(
            context = context, hostAuthority = baseUrl, friendlyName = "My Plex",
            credentials = ServerEnrollmentFacade.PlexEnrollCredentials.PinCompleted("eyJtoken", PlexEd25519.generate()),
            httpClient = httpClient, credentialStore = credentialStore, plexKeyStore = plexKeyStore, deviceIdentity = identity,
        )
        val serverId = (enrolled as ServerEnrollmentFacade.EnrollOutcome.Success).serverId
        assertNotNull(plexKeyStore.load(context, serverId))
        val hostAuthority = AppDatabase.getInstance(context).serverEnrollmentDao().byServerId(serverId)!!.hostAuthority

        ServerEnrollmentFacade.unenroll(context, serverId, credentialStore = credentialStore, plexKeyStore = plexKeyStore)

        assertNull(CredentialProviderRegistry.lookup(serverId))
        assertNull(plexKeyStore.load(context, serverId))
        assertNull(credentialStore.load(context, serverId))
        assertNull(AppDatabase.getInstance(context).serverEnrollmentDao().byServerId(serverId))
        val deadLetterRows = AppDatabase.getInstance(context).abandonedServerIdentityDao().byHostAuthority(hostAuthority)
        assertEquals(1, deadLetterRows.size)
        assertEquals(serverId, deadLetterRows.single().serverId)
        assertEquals(ServerLane.PLEX, deadLetterRows.single().lane)
    }

    // =========================================================================
    // D4 corroborated reattachment -- Plex-lane parity (Rite of the Abiding
    // Name, G3 Gate C Leg 4; Walked Seam G6 P1-8) -- mirrors
    // [ServerEnrollmentFacadeJellyfinTest]'s own "D4 corroborated
    // reattachment" block; the fixture's fixed `identityOk` `machineIdentifier`
    // ("plex-srv-1") is identical across repeated enrolls of the same
    // MockWebServer, so a genuine re-enroll of the same host deterministically
    // corroborates. Cleared Dockets G4 adds the I13 scrobble-re-key proof.
    // =========================================================================

    /**
     * attestation.TA1 (what tested): unenroll then re-enroll the same Plex
     * host re-keys the abandoned identity's witness rows onto the fresh
     * `serverId` and clears its dead-letter row -- the Plex-lane twin of
     * [ServerEnrollmentFacadeJellyfinTest]'s own D4 test, built here for the
     * first time (no prior Plex-lane reattachment test existed).
     * attestation.TA2 (user-observable): re-adding a Plex server the listener
     * previously removed (same host, e.g. after a router reboot changed
     * nothing durable) silently recovers that server's play-history witness
     * rows rather than starting the library over as though it were new.
     * attestation.TA3 (semantics): preserves `memory/proposed/campaign_rite_of_the_abiding_name.md`
     * §6 D4 and `memory/proposed/campaign_rite_of_the_cleared_dockets.md` §4
     * I13's own "atomically with the witness" framing for the witness leg.
     */
    @Test
    fun `D4 -- Plex lane -- unenroll then re-enroll the same host reattaches witness rows`() = runBlocking {
        server.enqueue(identityOk)
        server.enqueue(sectionsOk)
        val enrolled1 = ServerEnrollmentFacade.enroll(
            context = context, hostAuthority = baseUrl, friendlyName = "My Plex",
            credentials = ServerEnrollmentFacade.PlexEnrollCredentials.TokenPaste("eyJold"),
            httpClient = httpClient, credentialStore = credentialStore, plexKeyStore = plexKeyStore, deviceIdentity = identity,
        )
        val serverId1 = (enrolled1 as ServerEnrollmentFacade.EnrollOutcome.Success).serverId
        val db = AppDatabase.getInstance(context)
        db.networkTrackWitnessDao().upsertWitness(
            serverId = serverId1,
            lane = ServerLane.PLEX,
            nativeId = "rk-1",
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
        val hostAuthority = db.serverEnrollmentDao().byServerId(serverId1)!!.hostAuthority

        ServerEnrollmentFacade.unenroll(context, serverId1, credentialStore = credentialStore, plexKeyStore = plexKeyStore)
        assertEquals(1, db.abandonedServerIdentityDao().byHostAuthority(hostAuthority).size)

        server.enqueue(identityOk)
        server.enqueue(sectionsOk)
        val enrolled2 = ServerEnrollmentFacade.enroll(
            context = context, hostAuthority = baseUrl, friendlyName = "My Plex",
            credentials = ServerEnrollmentFacade.PlexEnrollCredentials.TokenPaste("eyJnew"),
            httpClient = httpClient, credentialStore = credentialStore, plexKeyStore = plexKeyStore, deviceIdentity = identity,
        )
        val serverId2 = (enrolled2 as ServerEnrollmentFacade.EnrollOutcome.Success).serverId
        assertTrue(serverId2 != serverId1)

        assertEquals(
            "the Plex-lane witness row must be re-keyed onto the reattached serverId",
            "Binary Psalm",
            db.networkTrackWitnessDao().byServerAndNativeId(serverId2, "rk-1")?.title,
        )
        assertTrue(
            "the dead-letter row must be cleared on a successful reattach",
            db.abandonedServerIdentityDao().byHostAuthority(hostAuthority).isEmpty(),
        )
    }

    /**
     * attestation.TA1 (what tested): a pending `plex:<oldServerId>` scrobble
     * row is re-keyed to `plex:<newServerId>` in the SAME reattach call that
     * re-keys the witness rows -- [ServerEnrollmentFacade.attemptReattachment]'s
     * new Plex-lane [ScrobbleDao.reKeyService] caller (Cleared Dockets G4,
     * D-UN-4).
     * attestation.TA2 (user-observable): a listener who unenrolled and
     * immediately re-added the SAME Plex server never has queued scrobbles
     * left pointing at a dead identity -- the re-key preserves correct
     * `plex:<old>` -> `plex:<new>` keying against mis-delivery to a stale
     * server, so the rows route to the reattached server IF/WHEN Plex
     * scrobble submission is activated. It does NOT itself cause delivery to
     * Last.fm/ListenBrainz today -- [PlexScrobbleTarget] is dormant and
     * [ScrobbleDispatchRegistry.resolve] returns `RecognizedNoHandler` for
     * every `plex:` key unconditionally.
     * attestation.TA3 (semantics): preserves
     * `memory/proposed/campaign_rite_of_the_cleared_dockets.md` §4 I13 -- "a
     * Plex reattach under a new serverId re-keys pending plex:<old> rows" --
     * and §2 S8b's ruling that this re-forges the struck P1-10 shape,
     * lane-swapped to Plex.
     */
    @Test
    fun `I13 -- Plex lane -- unenroll then re-enroll the same host re-keys pending Plex scrobble rows alongside the witness re-key`() = runBlocking {
        server.enqueue(identityOk)
        server.enqueue(sectionsOk)
        val enrolled1 = ServerEnrollmentFacade.enroll(
            context = context, hostAuthority = baseUrl, friendlyName = "My Plex",
            credentials = ServerEnrollmentFacade.PlexEnrollCredentials.TokenPaste("eyJold"),
            httpClient = httpClient, credentialStore = credentialStore, plexKeyStore = plexKeyStore, deviceIdentity = identity,
        )
        val serverId1 = (enrolled1 as ServerEnrollmentFacade.EnrollOutcome.Success).serverId
        val db = AppDatabase.getInstance(context)
        db.networkTrackWitnessDao().upsertWitness(
            serverId = serverId1,
            lane = ServerLane.PLEX,
            nativeId = "rk-1",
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
        val scrobbleDb = ScrobbleDatabase.getInstance(context)
        val oldServiceId = ScrobbleDispatchRegistry.PLEX_PREFIX + serverId1
        scrobbleDb.scrobbleDao().insert(
            PendingScrobbleEntity(
                serviceId = oldServiceId,
                artist = "Mechanicum",
                trackTitle = "Binary Psalm",
                album = "Litanies",
                albumArtist = null,
                durationMs = 300_000L,
                trackNumber = 1,
                mbid = null,
                timestampMs = 1_000L,
            ),
        )
        val hostAuthority = db.serverEnrollmentDao().byServerId(serverId1)!!.hostAuthority

        ServerEnrollmentFacade.unenroll(context, serverId1, credentialStore = credentialStore, plexKeyStore = plexKeyStore)

        server.enqueue(identityOk)
        server.enqueue(sectionsOk)
        val enrolled2 = ServerEnrollmentFacade.enroll(
            context = context, hostAuthority = baseUrl, friendlyName = "My Plex",
            credentials = ServerEnrollmentFacade.PlexEnrollCredentials.TokenPaste("eyJnew"),
            httpClient = httpClient, credentialStore = credentialStore, plexKeyStore = plexKeyStore, deviceIdentity = identity,
        )
        val serverId2 = (enrolled2 as ServerEnrollmentFacade.EnrollOutcome.Success).serverId
        assertTrue(serverId2 != serverId1)

        val newServiceId = ScrobbleDispatchRegistry.PLEX_PREFIX + serverId2
        assertTrue(
            "no row remains under the abandoned plex:<old> serviceId",
            scrobbleDb.scrobbleDao().getByServiceId(oldServiceId).isEmpty(),
        )
        val rekeyed = scrobbleDb.scrobbleDao().getByServiceId(newServiceId)
        assertEquals(1, rekeyed.size)
        assertEquals("Binary Psalm", rekeyed.single().trackTitle)
        assertEquals(
            "the witness re-key fired in the same reattach call as the scrobble re-key",
            "Binary Psalm",
            db.networkTrackWitnessDao().byServerAndNativeId(serverId2, "rk-1")?.title,
        )
    }

    /**
     * attestation.TA1 (what tested): [ScrobbleDatabase]'s underlying table is
     * dropped out from under [ServerEnrollmentFacade.attemptReattachment]
     * before the SECOND enroll runs -- the Plex-lane scrobble re-key's
     * `reKeyService` UPDATE throws (`android.database.sqlite.SQLiteException`,
     * no such table) -- yet
     * the witness re-key still commits, [ServerEnrollmentFacade.enroll]
     * still returns `Success`, and the exception never propagates out of
     * `enroll()`. Proves the `runCatching` isolation this function's own
     * KDoc "Cross-database isolation" paragraph names.
     * attestation.TA2 (user-observable): a listener re-adding a Plex server
     * they previously removed still gets a normal, successful re-enroll and
     * their play-history witness rows still recover, even on the rare device
     * where the offline scrobble-queue database is transiently unusable
     * (disk-full, mid-migration, locked by another process) --  a scrobble-
     * DB fault never blocks re-adding a server.
     * attestation.TA3 (semantics): preserves `memory/proposed/campaign_rite_of_the_cleared_dockets.md`
     * §3 call 12's "Re-pin the `runCatching` isolation discipline (Errant F
     * of the Unclaimed Name)" and I13's own atomicity framing for the
     * WITNESS leg specifically (the scrobble leg is deliberately isolated,
     * never joined).
     */
    @Test
    fun `I13 -- Plex lane -- a scrobble-DB fault during re-key never breaks the witness reattachment`() = runBlocking {
        server.enqueue(identityOk)
        server.enqueue(sectionsOk)
        val enrolled1 = ServerEnrollmentFacade.enroll(
            context = context, hostAuthority = baseUrl, friendlyName = "My Plex",
            credentials = ServerEnrollmentFacade.PlexEnrollCredentials.TokenPaste("eyJold"),
            httpClient = httpClient, credentialStore = credentialStore, plexKeyStore = plexKeyStore, deviceIdentity = identity,
        )
        val serverId1 = (enrolled1 as ServerEnrollmentFacade.EnrollOutcome.Success).serverId
        val db = AppDatabase.getInstance(context)
        db.networkTrackWitnessDao().upsertWitness(
            serverId = serverId1,
            lane = ServerLane.PLEX,
            nativeId = "rk-1",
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

        ServerEnrollmentFacade.unenroll(context, serverId1, credentialStore = credentialStore, plexKeyStore = plexKeyStore)

        // Force the NEXT `reKeyService` UPDATE against the SAME cached
        // singleton [ScrobbleDatabase.getInstance] will hand back to throw --
        // drops the underlying table out from under it (via the raw
        // `SupportSQLiteDatabase`, never Room's own `close()`, which fires an
        // unrelated internal coroutine-scope teardown under Robolectric's
        // dispatcher shape). The next `UPDATE pending_scrobbles ...` throws
        // `android.database.sqlite.SQLiteException: no such table`.
        ScrobbleDatabase.getInstance(context).openHelper.writableDatabase.execSQL("DROP TABLE pending_scrobbles")

        server.enqueue(identityOk)
        server.enqueue(sectionsOk)
        val enrolled2 = ServerEnrollmentFacade.enroll(
            context = context, hostAuthority = baseUrl, friendlyName = "My Plex",
            credentials = ServerEnrollmentFacade.PlexEnrollCredentials.TokenPaste("eyJnew"),
            httpClient = httpClient, credentialStore = credentialStore, plexKeyStore = plexKeyStore, deviceIdentity = identity,
        )

        assertTrue(
            "enroll must still succeed despite the scrobble-DB fault",
            enrolled2 is ServerEnrollmentFacade.EnrollOutcome.Success,
        )
        val serverId2 = (enrolled2 as ServerEnrollmentFacade.EnrollOutcome.Success).serverId
        assertEquals(
            "the witness re-key must still commit despite the isolated scrobble-DB fault",
            "Binary Psalm",
            db.networkTrackWitnessDao().byServerAndNativeId(serverId2, "rk-1")?.title,
        )
    }

    // -------------------------------------------------------------------------
    // ensureWired / runStartupOrphanSweep -- cold-start rehydration
    // -------------------------------------------------------------------------

    @Test
    fun `ensureWired rehydrates a Plex row's CredentialProviderRegistry entry from a stored Token credential`() = runBlocking {
        server.enqueue(identityOk)
        server.enqueue(sectionsOk)
        val enrolled = ServerEnrollmentFacade.enroll(
            context = context, hostAuthority = baseUrl, friendlyName = "My Plex",
            credentials = ServerEnrollmentFacade.PlexEnrollCredentials.TokenPaste("eyJtoken"),
            httpClient = httpClient, credentialStore = credentialStore, plexKeyStore = plexKeyStore, deviceIdentity = identity,
        )
        val serverId = (enrolled as ServerEnrollmentFacade.EnrollOutcome.Success).serverId

        // Simulate a fresh process: the registry is wiped, only DB + keystore
        // survive (exactly the cold-start shape ensureWired exists for).
        CredentialProviderRegistry.resetForTest()
        ServerEnrollmentFacade.resetForTest()
        assertNull(CredentialProviderRegistry.lookup(serverId))

        ServerEnrollmentFacade.ensureWired(context, httpClient = httpClient, credentialStore = credentialStore, plexKeyStore = plexKeyStore)

        assertTrue(CredentialProviderRegistry.lookup(serverId) is PlexCredentialProvider)
    }

    @Test
    fun `ensureWired flags needsCredentials for a Plex row whose keystore credential is missing, never unenrolls`() = runBlocking {
        server.enqueue(identityOk)
        server.enqueue(sectionsOk)
        val enrolled = ServerEnrollmentFacade.enroll(
            context = context, hostAuthority = baseUrl, friendlyName = "My Plex",
            credentials = ServerEnrollmentFacade.PlexEnrollCredentials.TokenPaste("eyJtoken"),
            httpClient = httpClient, credentialStore = credentialStore, plexKeyStore = plexKeyStore, deviceIdentity = identity,
        )
        val serverId = (enrolled as ServerEnrollmentFacade.EnrollOutcome.Success).serverId
        credentialStore.delete(context, serverId) // simulate a lost keystore entry

        CredentialProviderRegistry.resetForTest()
        ServerEnrollmentFacade.resetForTest()

        ServerEnrollmentFacade.ensureWired(context, httpClient = httpClient, credentialStore = credentialStore, plexKeyStore = plexKeyStore)

        assertNull(CredentialProviderRegistry.lookup(serverId))
        val row = AppDatabase.getInstance(context).serverEnrollmentDao().byServerId(serverId)
        assertNotNull(row)
        assertTrue("NT-I4 -- a missing credential flags, never unenrolls", row!!.needsCredentials)
    }

    // -------------------------------------------------------------------------
    // handlePositiveCredentialRejection -- Plex branch (R-NT-3(c) parity)
    // -------------------------------------------------------------------------

    @Test
    fun `handlePositiveCredentialRejection -- Plex branch reads an already-latched provider verdict and persists it`() = runBlocking {
        server.enqueue(identityOk)
        server.enqueue(sectionsOk)
        val enrolled = ServerEnrollmentFacade.enroll(
            context = context, hostAuthority = baseUrl, friendlyName = "My Plex",
            // Deliberately NOT "eyJ..."-prefixed -- PlexTokenShape.of classifies
            // this Opaque, whose onAuthRejected() is immediately positive with
            // zero network/keystore I/O (a Jwt-shaped token's own renewal ladder
            // would need a real keyPairProvider binding this test never wires).
            credentials = ServerEnrollmentFacade.PlexEnrollCredentials.TokenPaste("legacyOpaqueToken123"),
            httpClient = httpClient, credentialStore = credentialStore, plexKeyStore = plexKeyStore, deviceIdentity = identity,
        )
        val serverId = (enrolled as ServerEnrollmentFacade.EnrollOutcome.Success).serverId

        // Force the wired provider into a positively-rejected state -- the
        // Opaque shape's own onAuthRejected() is immediately positive, zero
        // network calls.
        val provider = CredentialProviderRegistry.lookup(serverId) as PlexCredentialProvider
        provider.onAuthRejected()
        assertTrue(provider.hasPositivelyRejected())

        val result = ServerEnrollmentFacade.handlePositiveCredentialRejection(context, serverId, httpClient)
        assertEquals(com.voxmachinaaudio.player.network.subsonic.SubsonicAuthNegotiator.Result.CredentialRejected, result)
        val row = AppDatabase.getInstance(context).serverEnrollmentDao().byServerId(serverId)
        assertTrue(row!!.credentialRejected)
    }

    @Test
    fun `handlePositiveCredentialRejection -- Plex branch is Exhausted when the provider has NOT latched`() = runBlocking {
        server.enqueue(identityOk)
        server.enqueue(sectionsOk)
        val enrolled = ServerEnrollmentFacade.enroll(
            context = context, hostAuthority = baseUrl, friendlyName = "My Plex",
            credentials = ServerEnrollmentFacade.PlexEnrollCredentials.TokenPaste("eyJtoken"),
            httpClient = httpClient, credentialStore = credentialStore, plexKeyStore = plexKeyStore, deviceIdentity = identity,
        )
        val serverId = (enrolled as ServerEnrollmentFacade.EnrollOutcome.Success).serverId

        val result = ServerEnrollmentFacade.handlePositiveCredentialRejection(context, serverId, httpClient)
        assertEquals(com.voxmachinaaudio.player.network.subsonic.SubsonicAuthNegotiator.Result.Exhausted, result)
        val row = AppDatabase.getInstance(context).serverEnrollmentDao().byServerId(serverId)
        assertFalse(row!!.credentialRejected)
    }

    // -------------------------------------------------------------------------
    // GT-7 dormancy -- withPlexProvisionalAdmission opens/closes cleanly
    // -------------------------------------------------------------------------

    @Test
    fun `withPlexProvisionalAdmission admits both plex-tv-family authorities for the block's duration only`() = runBlocking {
        val plexTvUrl = "https://plex.tv/api/v2/resources"
        val clientsPlexTvUrl = "https://clients.plex.tv/api/v2/pins"
        val publicAddress = java.net.InetAddress.getByName("203.0.113.10")

        assertFalse(EgressPolicy.isAdmitted(plexTvUrl, publicAddress))
        assertFalse(EgressPolicy.isAdmitted(clientsPlexTvUrl, publicAddress))

        ServerEnrollmentFacade.withPlexProvisionalAdmission {
            assertTrue(EgressPolicy.isAdmitted(plexTvUrl, publicAddress))
            assertTrue(EgressPolicy.isAdmitted(clientsPlexTvUrl, publicAddress))
        }

        assertFalse(EgressPolicy.isAdmitted(plexTvUrl, publicAddress))
        assertFalse(EgressPolicy.isAdmitted(clientsPlexTvUrl, publicAddress))
    }

    // -------------------------------------------------------------------------
    // W-C1 -- plex.direct fallback ladder (Gate C cure wave, P0)
    // -------------------------------------------------------------------------

    // An address ending .plex.direct that resolves to nothing real -- the
    // DNS-lookup failure IS the connectivity-failure signal
    // (PlexApiException.OpsFailure httpCode == 0) the ladder engages on;
    // no real plex.direct DNS/rebind-modal is reachable from a unit test, so
    // this is the faithful unit-level stand-in for that connectivity shape.
    private val unreachablePlexDirect = "https://unreachable-test-host-4f91.plex.direct"

    @Test
    fun `enroll -- rebind-blocked plex-direct falls back to a private-space raw-IP candidate and succeeds`() = runBlocking {
        server.enqueue(identityOk)
        server.enqueue(sectionsOk)
        // The ladder's raw-IP fallback rung requires an actual RAW-IP-LITERAL
        // host string (PlexHostnameClassifier's own shape check) -- MockWebServer's
        // own baseUrl may report "localhost" rather than a literal, so this
        // candidate is built explicitly from the loopback literal + the
        // server's bound port, never from [baseUrl] itself.
        val rawIpAuthority = "http://127.0.0.1:${server.port}"
        val outcome = ServerEnrollmentFacade.enroll(
            context = context,
            hostAuthority = unreachablePlexDirect,
            friendlyName = "My Plex",
            credentials = ServerEnrollmentFacade.PlexEnrollCredentials.TokenPaste("eyJtoken"),
            httpClient = httpClient,
            credentialStore = credentialStore,
            plexKeyStore = plexKeyStore,
            deviceIdentity = identity,
            fallbackAddresses = listOf(rawIpAuthority),
        )
        assertTrue("expected Success, got $outcome", outcome is ServerEnrollmentFacade.EnrollOutcome.Success)
        val serverId = (outcome as ServerEnrollmentFacade.EnrollOutcome.Success).serverId

        val row = AppDatabase.getInstance(context).serverEnrollmentDao().byServerId(serverId)
        assertNotNull(row)
        // The RAW-IP rung that actually confirmed is what gets persisted,
        // never the originally-submitted plex.direct address -- W-C1's own
        // "cold-start rehydration must not repeat the same block" rationale.
        assertEquals(rawIpAuthority, row!!.hostAuthority)

        val ladderWitness = AppDatabase.getInstance(context).serverEndpointDossierDao()
            .byKey(serverId, PlexApiClient.ENDPOINT_CLASS_ADDRESS_LADDER)
        assertNotNull("expected a ladder-outcome dossier row", ladderWitness)
        assertEquals(PlexApiClient.PLEX_LADDER_RUNG_RAW_IP_HTTP, ladderWitness!!.negotiatedScheme)
    }

    @Test
    fun `enroll -- both ladder rungs fail returns the typed PlexRebindLadderExhausted refusal, persists nothing`() = runBlocking {
        val outcome = ServerEnrollmentFacade.enroll(
            context = context,
            hostAuthority = unreachablePlexDirect,
            friendlyName = "My Plex",
            credentials = ServerEnrollmentFacade.PlexEnrollCredentials.TokenPaste("eyJtoken"),
            httpClient = httpClient,
            credentialStore = credentialStore,
            plexKeyStore = plexKeyStore,
            deviceIdentity = identity,
            fallbackAddresses = emptyList(),
        )
        assertEquals(ServerEnrollmentFacade.EnrollOutcome.PlexRebindLadderExhausted, outcome)
        assertTrue(AppDatabase.getInstance(context).serverEnrollmentDao().all().isEmpty())
    }

    @Test
    fun `enroll -- a non-plex-direct unreachable address never engages the ladder, returns ordinary Exhausted`() = runBlocking {
        val outcome = ServerEnrollmentFacade.enroll(
            context = context,
            // An ordinary (non-plex.direct, non-raw-IP-literal) hostname that
            // does not resolve -- ORDINARY_HOSTNAME classification, so the
            // ladder's second rung is never even considered regardless of
            // fallbackAddresses.
            hostAuthority = "https://this-host-does-not-exist.invalid",
            friendlyName = "My Plex",
            credentials = ServerEnrollmentFacade.PlexEnrollCredentials.TokenPaste("eyJtoken"),
            httpClient = httpClient,
            credentialStore = credentialStore,
            plexKeyStore = plexKeyStore,
            deviceIdentity = identity,
            fallbackAddresses = listOf(baseUrl),
        )
        assertEquals(
            "a non-plex.direct submission must fall through to ordinary Exhausted, never the ladder-specific outcome",
            ServerEnrollmentFacade.EnrollOutcome.Exhausted,
            outcome,
        )
        assertTrue(AppDatabase.getInstance(context).serverEnrollmentDao().all().isEmpty())
    }

    @Test
    fun `enroll -- a public-IP fallback candidate is refused, never dialed, ladder exhausts`() = runBlocking {
        val outcome = ServerEnrollmentFacade.enroll(
            context = context,
            hostAuthority = unreachablePlexDirect,
            friendlyName = "My Plex",
            credentials = ServerEnrollmentFacade.PlexEnrollCredentials.TokenPaste("eyJtoken"),
            httpClient = httpClient,
            credentialStore = credentialStore,
            plexKeyStore = plexKeyStore,
            deviceIdentity = identity,
            // TEST-NET-3 (RFC 5737) -- a documentation-only public-space
            // literal, never routable and never private-space; the ladder's
            // own isLanRoutableAddress filter must refuse it before ever
            // attempting a connection (no MockWebServer response is enqueued
            // for it -- a real dial here would starve the request queue and
            // fail the test with an explicit "no more responses" error,
            // which itself would prove the refusal did NOT happen).
            fallbackAddresses = listOf("http://203.0.113.10:32400"),
        )
        assertEquals(ServerEnrollmentFacade.EnrollOutcome.PlexRebindLadderExhausted, outcome)
    }

    // -------------------------------------------------------------------------
    // P1-4 (NT-I1) -- Rite of the Walked Seam, Gate 3. First enroll (zero
    // prior Plex enrollments, hasAnyPlexEnrollment stays null/closed per
    // resetForTest) of a genuine *.plex.direct candidate must be admitted
    // through its OWN per-candidate EgressPolicy.withProvisionalEnrollmentAdmission
    // window -- withPlexProvisionalAdmission covers only the plex.tv-FAMILY
    // authorities a PIN flow touches, never the candidate PMS itself.
    //
    // A real MockWebServer round-trip cannot exercise this: the connected
    // peer would be loopback, which a1 (isLanRoutableAddress) admits
    // unconditionally BEFORE a3 is ever consulted -- exactly the case a
    // genuine *.plex.direct rendezvous address is NOT (it resolves to the
    // caller's real public IP in production). This test instead installs an
    // application interceptor on the [OkHttpClient] passed to [enroll] that
    // (a) fabricates the identity/sections responses without ever touching a
    // real socket (no DNS, no connect), and (b) from INSIDE that interceptor
    // -- i.e. at the exact moment the dial is in flight -- asks
    // [EgressPolicy.isAdmitted] against a TEST-NET-3 (RFC 5737) non-LAN
    // literal address standing in for that real public IP. RED before the
    // cure: both `admittedDuringIdentityDial`/`admittedDuringSectionsDial`
    // would read `false` (no window was ever open around either dial), and
    // in production that translates to the ladder's own `getIdentity`/
    // `getSections` calls throwing (or, once SsrfGuardInterceptor is in the
    // real client chain, receiving a synthetic 403) -- "could not be
    // reached" for a candidate this cure proves was never actually dialed.
    // -------------------------------------------------------------------------

    @Test
    fun `enroll -- first-enroll plex-direct candidate dial is admitted through its own per-candidate provisional window`() = runBlocking {
        val candidateAuthority = "https://first-enroll-9f21.plex.direct"
        val nonLanConnectedAddress = java.net.InetAddress.getByName("203.0.113.30")
        val admittedDuringIdentityDial = java.util.concurrent.atomic.AtomicBoolean(false)
        val admittedDuringSectionsDial = java.util.concurrent.atomic.AtomicBoolean(false)
        var sawIdentityCall = false

        val probeClient = OkHttpClient.Builder()
            .addInterceptor { chain ->
                val request = chain.request()
                val admitted = EgressPolicy.isAdmitted(request.url.toString(), nonLanConnectedAddress)
                val body = if (!sawIdentityCall) {
                    sawIdentityCall = true
                    admittedDuringIdentityDial.set(admitted)
                    """{"MediaContainer":{"machineIdentifier":"plex-srv-1","version":"1.32.0"}}"""
                } else {
                    admittedDuringSectionsDial.set(admitted)
                    """{"MediaContainer":{"Directory":[]}}"""
                }
                okhttp3.Response.Builder()
                    .request(request)
                    .protocol(okhttp3.Protocol.HTTP_1_1)
                    .code(200)
                    .message("ok")
                    .body(body.toResponseBody("application/json".toMediaType()))
                    .build()
            }
            .build()

        val outcome = ServerEnrollmentFacade.enroll(
            context = context,
            hostAuthority = candidateAuthority,
            friendlyName = "My Plex",
            credentials = ServerEnrollmentFacade.PlexEnrollCredentials.TokenPaste("eyJtoken"),
            httpClient = probeClient,
            credentialStore = credentialStore,
            plexKeyStore = plexKeyStore,
            deviceIdentity = identity,
        )

        assertTrue("expected Success, got $outcome", outcome is ServerEnrollmentFacade.EnrollOutcome.Success)
        assertTrue(
            "P1-4: the unauthenticated /identity dial against the *.plex.direct " +
                "candidate must be admitted through its own per-candidate provisional " +
                "window even though the connected address is non-LAN and no Plex " +
                "enrollment yet exists",
            admittedDuringIdentityDial.get(),
        )
        assertTrue(
            "P1-4: the authenticated getSections confirm dial must ALSO be admitted -- " +
                "the ladder's own window already closed (try/finally decrement) by the " +
                "time this second call fires, so it needs its own re-opened window",
            admittedDuringSectionsDial.get(),
        )
        assertFalse(
            "the window is scoped to the call, never a standing bypass -- outside any " +
                "dial, with no lane oracle installed, the same authority/address pair " +
                "is refused",
            EgressPolicy.isAdmitted("$candidateAuthority/identity", nonLanConnectedAddress),
        )
    }

    // -------------------------------------------------------------------------
    // W-C12 -- the RAW_IP_HTTP rung's own canonicalization discipline (Gate C
    // cure wave, P2 Noosphericus). Reflection into the facade's private
    // `canonicalAuthorityOrNull` -- mirrors [ServerEnrollmentFacadeJellyfinTest]'s
    // own identical reflection-pin idiom for the SAME private method, rather
    // than inventing a second way to reach it.
    // -------------------------------------------------------------------------

    private fun canonicalAuthorityOrNull(baseUrl: String): String? {
        val method = ServerEnrollmentFacade::class.java.getDeclaredMethod("canonicalAuthorityOrNull", String::class.java)
        method.isAccessible = true
        return method.invoke(ServerEnrollmentFacade, baseUrl) as String?
    }

    @Test
    fun `canonicalAuthorityOrNull strips a default port and lowercases scheme for a raw-IP-shaped authority`() {
        assertEquals("http://198.51.100.5", canonicalAuthorityOrNull("http://198.51.100.5:80"))
        assertEquals("http://198.51.100.5", canonicalAuthorityOrNull("HTTP://198.51.100.5"))
        // A non-default explicit port is untouched (same discipline every
        // other rung already observes).
        assertEquals("http://198.51.100.5:32400", canonicalAuthorityOrNull("http://198.51.100.5:32400"))
    }

    // -------------------------------------------------------------------------
    // W-C11 -- confirmPlexEnrollment's authenticated confirm, three-way branch
    // (Gate C cure wave, P0 Noosphericus NOT-CURED). Prior shape checked only
    // `AuthRejected` and fell through to Confirmed on ANY other failure --
    // these prove nothing persists unless the authenticated confirm
    // genuinely succeeds 2xx.
    // -------------------------------------------------------------------------

    @Test
    fun `enroll -- getSections 500 on the authenticated confirm persists nothing, typed refusal`() = runBlocking {
        server.enqueue(identityOk)
        server.enqueue(MockResponse().setResponseCode(500))
        val outcome = ServerEnrollmentFacade.enroll(
            context = context, hostAuthority = baseUrl, friendlyName = "My Plex",
            credentials = ServerEnrollmentFacade.PlexEnrollCredentials.TokenPaste("eyJtoken"),
            httpClient = httpClient, credentialStore = credentialStore, plexKeyStore = plexKeyStore, deviceIdentity = identity,
        )
        assertEquals(ServerEnrollmentFacade.EnrollOutcome.Exhausted, outcome)
        assertTrue(AppDatabase.getInstance(context).serverEnrollmentDao().all().isEmpty())
    }

    @Test
    fun `enroll -- getSections 429 on the authenticated confirm persists nothing, typed refusal`() = runBlocking {
        server.enqueue(identityOk)
        server.enqueue(MockResponse().setResponseCode(429))
        val outcome = ServerEnrollmentFacade.enroll(
            context = context, hostAuthority = baseUrl, friendlyName = "My Plex",
            credentials = ServerEnrollmentFacade.PlexEnrollCredentials.TokenPaste("eyJtoken"),
            httpClient = httpClient, credentialStore = credentialStore, plexKeyStore = plexKeyStore, deviceIdentity = identity,
        )
        assertEquals(ServerEnrollmentFacade.EnrollOutcome.Exhausted, outcome)
        assertTrue(AppDatabase.getInstance(context).serverEnrollmentDao().all().isEmpty())
    }

    @Test
    fun `enroll -- getSections transport failure (connection dropped mid-response) on the authenticated confirm persists nothing`() = runBlocking {
        server.enqueue(identityOk)
        // A body-truncated / connection-reset response -- MockWebServer's own
        // idiom for a transport-level IOException on the SECOND request
        // (the getSections leg), never the identity leg above.
        server.enqueue(
            MockResponse().setSocketPolicy(okhttp3.mockwebserver.SocketPolicy.DISCONNECT_AT_START),
        )
        val outcome = ServerEnrollmentFacade.enroll(
            context = context, hostAuthority = baseUrl, friendlyName = "My Plex",
            credentials = ServerEnrollmentFacade.PlexEnrollCredentials.TokenPaste("eyJtoken"),
            httpClient = httpClient, credentialStore = credentialStore, plexKeyStore = plexKeyStore, deviceIdentity = identity,
        )
        assertEquals(ServerEnrollmentFacade.EnrollOutcome.Exhausted, outcome)
        assertTrue(AppDatabase.getInstance(context).serverEnrollmentDao().all().isEmpty())
    }

    @Test
    fun `enroll -- getSections 200 on the authenticated confirm persists Success (existing happy path, re-proven under the new branch)`() = runBlocking {
        server.enqueue(identityOk)
        server.enqueue(sectionsOk)
        val outcome = ServerEnrollmentFacade.enroll(
            context = context, hostAuthority = baseUrl, friendlyName = "My Plex",
            credentials = ServerEnrollmentFacade.PlexEnrollCredentials.TokenPaste("eyJtoken"),
            httpClient = httpClient, credentialStore = credentialStore, plexKeyStore = plexKeyStore, deviceIdentity = identity,
        )
        assertTrue(outcome is ServerEnrollmentFacade.EnrollOutcome.Success)
    }

    // -------------------------------------------------------------------------
    // W-C5 -- PlexDeviceKeyStore orphan sweep (Gate C cure wave, P1 Scrutator)
    // -------------------------------------------------------------------------

    @Test
    fun `ensureWired -- a stranded PlexDeviceKeyStore keypair with no enrollment row is swept, an enrolled one is untouched`() = runBlocking {
        server.enqueue(identityOk)
        server.enqueue(sectionsOk)
        val enrolled = ServerEnrollmentFacade.enroll(
            context = context, hostAuthority = baseUrl, friendlyName = "My Plex",
            credentials = ServerEnrollmentFacade.PlexEnrollCredentials.PinCompleted("eyJtoken", PlexEd25519.generate()),
            httpClient = httpClient, credentialStore = credentialStore, plexKeyStore = plexKeyStore, deviceIdentity = identity,
        )
        val enrolledServerId = (enrolled as ServerEnrollmentFacade.EnrollOutcome.Success).serverId
        assertNotNull(plexKeyStore.load(context, enrolledServerId))

        // A second keypair, stored directly against the port (never through
        // enroll) -- no enrollment row will ever exist for it, the exact
        // "stranded keypair" shape the sweep exists to catch.
        val strandedServerId = "stranded-plex-server-id"
        val strandedKeyPair = PlexEd25519.generate()
        plexKeyStore.store(
            context,
            strandedServerId,
            com.voxmachinaaudio.player.network.credential.PlexDeviceKeyRecord(
                privateKeySeedBase64 = PlexEd25519.base64Url(strandedKeyPair.privateKeySeed),
                publicKeyBase64 = PlexEd25519.base64Url(strandedKeyPair.publicKeyBytes),
                kid = strandedKeyPair.kid,
            ),
        )
        assertNotNull(plexKeyStore.load(context, strandedServerId))

        CredentialProviderRegistry.resetForTest()
        ServerEnrollmentFacade.resetForTest()
        ServerEnrollmentFacade.ensureWired(context, httpClient = httpClient, credentialStore = credentialStore, plexKeyStore = plexKeyStore)

        assertNull("stranded keypair must be swept", plexKeyStore.load(context, strandedServerId))
        assertNotNull("enrolled keypair must survive the sweep untouched", plexKeyStore.load(context, enrolledServerId))
    }
}
