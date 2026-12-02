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
import com.voxmachinaaudio.player.audio.scrobble.ScrobbleOrchestrator
import com.voxmachinaaudio.player.audio.scrobble.db.PendingScrobbleEntity
import com.voxmachinaaudio.player.audio.scrobble.db.ScrobbleDao
import com.voxmachinaaudio.player.audio.scrobble.db.ScrobbleDatabase
import com.voxmachinaaudio.player.data.db.AppDatabase
import com.voxmachinaaudio.player.network.credential.CredentialProviderRegistry
import com.voxmachinaaudio.player.network.credential.NetworkCredential
import com.voxmachinaaudio.player.network.jellyfin.JellyfinDeviceIdentity
import com.voxmachinaaudio.player.network.subsonic.SubsonicAuthScheme
import com.voxmachinaaudio.player.network.trust.TlsFingerprint
import com.voxmachinaaudio.player.network.trust.TlsTrustLadder
import com.voxmachinaaudio.player.network.trust.TlsTrustLadderRegistry
import com.voxmachinaaudio.player.network.trust.TofuHostnameVerifier
import com.voxmachinaaudio.player.network.trust.TrustChangedRegistry
import com.voxmachinaaudio.player.network.util.EgressPolicy
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.runBlocking
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.net.InetAddress
import java.util.concurrent.ConcurrentHashMap

/**
 * Full glass-to-pin round trip — Native Tongues G2 Gate C wave 2c
 * (`memory/proposed/campaign_rite_of_the_second_tongue.md` §2.5 R-G2-3,
 * §4 Gate C, deliverables 2/5). A GENUINE self-signed [MockWebServer] over
 * loopback, an [OkHttpClient] wired with the REAL [TlsTrustLadder] +
 * [TofuHostnameVerifier] shape [com.voxmachinaaudio.player.network.VoxNetworkModule.httpClient]
 * installs (mirrors [com.voxmachinaaudio.player.network.trust.TlsTrustLadderMockWebServerTest]'s
 * own fixture idiom) — proves the ENTIRE path: first enroll attempt hits
 * rung 3 (no pin) and is classified [ServerEnrollmentFacade.EnrollOutcome.TlsFirstContact]
 * via an INDEPENDENT [com.voxmachinaaudio.player.network.trust.TlsFirstContactInspector]
 * probe; re-invoking with `confirmedSpkiSha256` pre-writes the pin BEFORE
 * the retry's own negotiate call, so the SAME `httpClient`'s TlsTrustLadder
 * now accepts via rung 2 and the retry actually succeeds.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class ServerEnrollmentFacadeTlsFirstContactTest {

    private lateinit var server: MockWebServer
    private lateinit var heldCertificate: HeldCertificate
    private lateinit var context: android.content.Context
    private lateinit var credentialStore: FakeCredentialStore
    private lateinit var reporterScope: CoroutineScope
    private lateinit var orchestrator: ScrobbleOrchestrator

    private val loopbackDns = object : Dns {
        override fun lookup(hostname: String): List<InetAddress> = listOf(InetAddress.getByName("127.0.0.1"))
    }

    @Before
    fun setUp() {
        AppDatabase.resetForTest()
        CredentialProviderRegistry.resetForTest()
        TlsTrustLadderRegistry.resetForTest()
        PlaySessionReporterRegistry.resetForTest()
        TrustChangedRegistry.resetForTest()
        EgressPolicy.resetForTest()
        ServerEnrollmentFacade.resetForTest()
        ScrobbleDatabase.resetForTest()

        // "127.0.0.1", not a fake hostname requiring a DNS override -- this
        // test exercises TWO independent connection paths against the SAME
        // server (the guarded OkHttpClient's negotiate calls, AND
        // TlsFirstContactInspector's own raw java.net.Socket, which does NOT
        // ride OkHttp's Dns override at all). A real IP literal resolves
        // identically on both paths with no DNS shenanigans needed.
        heldCertificate = HeldCertificate.Builder().addSubjectAlternativeName("127.0.0.1").build()
        val serverCertificates = HandshakeCertificates.Builder().heldCertificate(heldCertificate).build()
        server = MockWebServer()
        server.useHttps(serverCertificates.sslSocketFactory())
        server.start()

        context = RuntimeEnvironment.getApplication()
        credentialStore = FakeCredentialStore()
        reporterScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        orchestrator = ScrobbleOrchestrator(
            targets = emptyList(),
            scrobbleDao = FakeScrobbleDao(),
            scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined),
        )
    }

    @After
    fun tearDown() {
        server.close()
        AppDatabase.resetForTest()
        CredentialProviderRegistry.resetForTest()
        TlsTrustLadderRegistry.resetForTest()
        PlaySessionReporterRegistry.resetForTest()
        TrustChangedRegistry.resetForTest()
        EgressPolicy.resetForTest()
        ServerEnrollmentFacade.resetForTest()
        ScrobbleDatabase.resetForTest()
    }

    /** Minimal in-memory [ScrobbleDao] — the Subsonic `enroll` overload requires
     *  a [ScrobbleOrchestrator]; none of these tests exercise the scrobble path,
     *  so the DAO only needs to be inert. Mirrors `ServerEnrollmentFacadeTest`'s
     *  own `FakeScrobbleDao`. */
    private class FakeScrobbleDao : ScrobbleDao {
        override suspend fun insert(entry: PendingScrobbleEntity) = Unit
        override suspend fun deleteById(id: Long) = Unit
        override suspend fun getAll(): List<PendingScrobbleEntity> = emptyList()
        override suspend fun getByServiceId(serviceId: String): List<PendingScrobbleEntity> = emptyList()
        override suspend fun markDeadLettered(id: Long, deadLetteredAtMs: Long) = Unit
        override suspend fun getDeadLettered(): List<PendingScrobbleEntity> = emptyList()
        override suspend fun reKeyService(oldServiceId: String, newServiceId: String): Int = 0
    }

    /** The REAL production wiring shape — see
     *  [com.voxmachinaaudio.player.network.VoxNetworkModule.httpClient]'s
     *  own KDoc for the wiring this mirrors. */
    private fun guardedClient(): OkHttpClient {
        val (sslSocketFactory, trustManager) = TlsTrustLadder.buildSslSocketFactory()
        return OkHttpClient.Builder()
            .dns(loopbackDns)
            .sslSocketFactory(sslSocketFactory, trustManager)
            .hostnameVerifier(TofuHostnameVerifier())
            .build()
    }

    private fun baseUrl(): String = "https://127.0.0.1:${server.port}/"

    private class FakeCredentialStore : ServerEnrollmentFacade.CredentialStorePort {
        private val map = ConcurrentHashMap<String, NetworkCredential>()
        override fun store(context: android.content.Context, serverId: String, credential: NetworkCredential) {
            map[serverId] = credential
        }
        override fun load(context: android.content.Context, serverId: String): NetworkCredential? = map[serverId]
        override fun delete(context: android.content.Context, serverId: String) { map.remove(serverId) }
        override fun storedServerIds(context: android.content.Context): Set<String> = map.keys.toSet()
    }

    @Test
    fun `first enroll attempt against a self-signed server -- TlsFirstContact with the real leaf's fingerprint`() = runBlocking {
        val client = guardedClient()

        val outcome = ServerEnrollmentFacade.enroll(
            context = context,
            baseUrl = baseUrl(),
            friendlyName = "Home Jellyfin",
            credentials = ServerEnrollmentFacade.JellyfinEnrollCredentials.Password("archmagos", "s3cr3t"),
            reporterScope = reporterScope,
            deviceIdentity = JellyfinDeviceIdentity("Pixel 8", "device-1", "2.1.0"),
            httpClient = client,
            serverIdFactory = { "srv-tls-1" },
            credentialStore = credentialStore,
        )

        assertTrue("expected TlsFirstContact, got $outcome", outcome is ServerEnrollmentFacade.EnrollOutcome.TlsFirstContact)
        val firstContact = outcome as ServerEnrollmentFacade.EnrollOutcome.TlsFirstContact
        assertEquals(TlsFingerprint.spkiSha256(heldCertificate.certificate), firstContact.spkiSha256)

        // Nothing persisted -- no orphan enrollment/pin from a declined first contact.
        assertEquals(0, TlsTrustLadderRegistry.size())
        assertTrue(AppDatabase.getInstance(context).serverEnrollmentDao().all().isEmpty())
    }

    @Test
    fun `re-invoking with the confirmed fingerprint succeeds -- pin pre-written before the retry's own negotiate`() = runBlocking {
        val client = guardedClient()

        val firstAttempt = ServerEnrollmentFacade.enroll(
            context = context,
            baseUrl = baseUrl(),
            friendlyName = "Home Jellyfin",
            credentials = ServerEnrollmentFacade.JellyfinEnrollCredentials.Password("archmagos", "s3cr3t"),
            reporterScope = reporterScope,
            deviceIdentity = JellyfinDeviceIdentity("Pixel 8", "device-1", "2.1.0"),
            httpClient = client,
            serverIdFactory = { "srv-tls-1" },
            credentialStore = credentialStore,
        )
        val fingerprint = (firstAttempt as ServerEnrollmentFacade.EnrollOutcome.TlsFirstContact).spkiSha256

        // The retry's own negotiate() actually rides the wire this time --
        // enqueue real responses for GET /System/Info/Public + AuthenticateByName.
        server.enqueue(MockResponse(body = """{"ServerName":"Vault","Version":"10.9.7","Id":"srv-1"}"""))
        server.enqueue(MockResponse(body = """{"AccessToken":"tok-pw","User":{"Id":"user-guid-1","Name":"archmagos"}}"""))

        val retried = ServerEnrollmentFacade.enroll(
            context = context,
            baseUrl = baseUrl(),
            friendlyName = "Home Jellyfin",
            credentials = ServerEnrollmentFacade.JellyfinEnrollCredentials.Password("archmagos", "s3cr3t"),
            reporterScope = reporterScope,
            deviceIdentity = JellyfinDeviceIdentity("Pixel 8", "device-1", "2.1.0"),
            httpClient = client,
            serverIdFactory = { "srv-tls-1" },
            credentialStore = credentialStore,
            confirmedSpkiSha256 = fingerprint,
        )

        assertTrue("expected Success, got $retried", retried is ServerEnrollmentFacade.EnrollOutcome.Success)
        assertEquals("srv-tls-1", (retried as ServerEnrollmentFacade.EnrollOutcome.Success).serverId)

        // The pin persisted for real, keyed to the enrolled row.
        val pin = AppDatabase.getInstance(context).tlsPinDao().byServerId("srv-tls-1")
        assertEquals(fingerprint, pin?.spkiSha256)
    }

    @Test
    fun `failure after the pre-write rolls back -- no orphan pin left behind`() = runBlocking {
        val client = guardedClient()

        val firstAttempt = ServerEnrollmentFacade.enroll(
            context = context,
            baseUrl = baseUrl(),
            friendlyName = "Home Jellyfin",
            credentials = ServerEnrollmentFacade.JellyfinEnrollCredentials.Password("archmagos", "s3cr3t"),
            reporterScope = reporterScope,
            deviceIdentity = JellyfinDeviceIdentity("Pixel 8", "device-1", "2.1.0"),
            httpClient = client,
            serverIdFactory = { "srv-tls-1" },
            credentialStore = credentialStore,
        )
        val fingerprint = (firstAttempt as ServerEnrollmentFacade.EnrollOutcome.TlsFirstContact).spkiSha256

        // The retry's negotiate now rides the wire but the SERVER rejects the
        // credential outright (401) -- a genuine CredentialRejected verdict,
        // not a trust problem; the pre-written pin must be rolled back since
        // this attempt never became a live enrollment.
        server.enqueue(MockResponse(body = """{"ServerName":"Vault","Version":"10.9.7","Id":"srv-1"}"""))
        server.enqueue(MockResponse(code = 401))

        val retried = ServerEnrollmentFacade.enroll(
            context = context,
            baseUrl = baseUrl(),
            friendlyName = "Home Jellyfin",
            credentials = ServerEnrollmentFacade.JellyfinEnrollCredentials.Password("archmagos", "wrong-password"),
            reporterScope = reporterScope,
            deviceIdentity = JellyfinDeviceIdentity("Pixel 8", "device-1", "2.1.0"),
            httpClient = client,
            serverIdFactory = { "srv-tls-1" },
            credentialStore = credentialStore,
            confirmedSpkiSha256 = fingerprint,
        )

        assertEquals(ServerEnrollmentFacade.EnrollOutcome.CredentialRejected, retried)
        assertEquals(0, TlsTrustLadderRegistry.size())
        val pin = AppDatabase.getInstance(context).tlsPinDao().byServerId("srv-tls-1")
        assertEquals(null, pin)
    }

    // -- reConfirmPin / confirmReConfirmedPin (deliverable 3) --------------

    @Test
    fun `reConfirmPin on an enrolled self-signed row surfaces the live fingerprint for a NeedsAccept round trip`() = runBlocking {
        val client = guardedClient()
        server.enqueue(MockResponse(body = """{"ServerName":"Vault","Version":"10.9.7","Id":"srv-1"}"""))
        server.enqueue(MockResponse(body = """{"AccessToken":"tok-pw","User":{"Id":"user-guid-1","Name":"archmagos"}}"""))
        val fingerprint = TlsFingerprint.spkiSha256(heldCertificate.certificate)
        val enrolled = ServerEnrollmentFacade.enroll(
            context = context,
            baseUrl = baseUrl(),
            friendlyName = "Home Jellyfin",
            credentials = ServerEnrollmentFacade.JellyfinEnrollCredentials.Password("archmagos", "s3cr3t"),
            reporterScope = reporterScope,
            deviceIdentity = JellyfinDeviceIdentity("Pixel 8", "device-1", "2.1.0"),
            httpClient = client,
            serverIdFactory = { "srv-tls-1" },
            credentialStore = credentialStore,
            confirmedSpkiSha256 = fingerprint,
        )
        assertTrue(enrolled is ServerEnrollmentFacade.EnrollOutcome.Success)

        // Simulate a cert rotation (Docker-regen benign case) and mark
        // TRUST_CHANGED, mirroring what a live rung-4 refusal would do.
        TrustChangedRegistry.markTrustChanged("srv-tls-1")

        val reConfirm = ServerEnrollmentFacade.reConfirmPin(context, "srv-tls-1")
        assertTrue("expected NeedsAccept (same cert still self-signed), got $reConfirm", reConfirm is ServerEnrollmentFacade.ReConfirmOutcome.NeedsAccept)
        val needsAccept = reConfirm as ServerEnrollmentFacade.ReConfirmOutcome.NeedsAccept
        assertEquals(fingerprint, needsAccept.spkiSha256)

        ServerEnrollmentFacade.confirmReConfirmedPin(context, "srv-tls-1", needsAccept.spkiSha256)

        assertTrue("TrustChangedRegistry flag must clear on confirm", "srv-tls-1" !in TrustChangedRegistry.flagged.value)
        val pin = AppDatabase.getInstance(context).tlsPinDao().byServerId("srv-tls-1")
        assertEquals(fingerprint, pin?.spkiSha256)
    }

    @Test
    fun `reConfirmPin on an unenrolled serverId -- NotEnrolled`() = runBlocking {
        val outcome = ServerEnrollmentFacade.reConfirmPin(context, "does-not-exist")
        assertEquals(ServerEnrollmentFacade.ReConfirmOutcome.NotEnrolled, outcome)
    }

    // -- Subsonic lane: fold-in P0 cure facade proof (Scrutator P1) ---------

    @Test
    fun `Subsonic first enroll override ApiKey against a self-signed server reaches TlsFirstContact, not ApiKeyNotOffered`() = runBlocking {
        // Rite of the Legible Choice fold-in P0 cure (2026-09-14), FACADE-level
        // proof for the Subsonic lane (Scrutator P1 — the only prior TLS-first-
        // contact facade coverage was Jellyfin). Before the cure, override=ApiKey
        // minted ApiKeyNotOffered on ANY null fingerprint — including a TLS
        // handshake failure on a self-signed cert at first contact — dead-ending
        // the enrol and DENYING the operator the TOFU accept dialog. Post-cure the
        // unwitnessed fingerprint (getOpenSubsonicExtensions throws PinRequired at
        // the guarded client → runCatching → null → attested=false) falls THROUGH
        // the ladder to Exhausted, which enroll() routes through
        // maybeTlsFirstContact's INDEPENDENT raw-socket probe →
        // EnrollOutcome.TlsFirstContact. Username is blank, mirroring the real
        // ApiKey submit shape (ServersSectionSettings blanks it for ApiKey), so the
        // fall-through TokenSalt ping cannot succeed — its sole role here is to
        // reach Exhausted, not to sign in.
        val client = guardedClient()

        val outcome = ServerEnrollmentFacade.enroll(
            context = context,
            baseUrl = baseUrl(),
            username = "",
            password = "key-abc",
            authSchemeOverride = SubsonicAuthScheme.ApiKey,
            friendlyName = "Home Navidrome",
            orchestrator = orchestrator,
            httpClient = client,
            serverIdFactory = { "srv-sub-tls-1" },
            credentialStore = credentialStore,
        )

        assertTrue(
            "expected TlsFirstContact (not ApiKeyNotOffered/Exhausted), got $outcome",
            outcome is ServerEnrollmentFacade.EnrollOutcome.TlsFirstContact,
        )
        val firstContact = outcome as ServerEnrollmentFacade.EnrollOutcome.TlsFirstContact
        assertEquals(TlsFingerprint.spkiSha256(heldCertificate.certificate), firstContact.spkiSha256)

        // A declined first contact persists nothing — no orphan pin or enrollment.
        assertEquals(0, TlsTrustLadderRegistry.size())
        assertTrue(AppDatabase.getInstance(context).serverEnrollmentDao().all().isEmpty())
    }
}
