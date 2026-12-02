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

import com.voxmachinaaudio.player.audio.report.PlaySessionReporter
import com.voxmachinaaudio.player.audio.report.PlaySessionReporterRegistry
import com.voxmachinaaudio.player.audio.scrobble.ScrobbleDispatchRegistry
import com.voxmachinaaudio.player.audio.scrobble.db.PendingScrobbleEntity
import com.voxmachinaaudio.player.audio.scrobble.db.ScrobbleDatabase
import com.voxmachinaaudio.player.data.db.AbandonedServerIdentityEntity
import com.voxmachinaaudio.player.data.db.AppDatabase
import com.voxmachinaaudio.player.data.db.ServerEnrollmentEntity
import com.voxmachinaaudio.player.data.db.ServerLane
import com.voxmachinaaudio.player.network.credential.CredentialProviderRegistry
import com.voxmachinaaudio.player.network.credential.NetworkCredential
import com.voxmachinaaudio.player.network.jellyfin.JellyfinCredentialProvider
import com.voxmachinaaudio.player.network.jellyfin.JellyfinDeviceIdentity
import com.voxmachinaaudio.player.network.library.ServerReattachmentSignal
import com.voxmachinaaudio.player.network.subsonic.SubsonicCredentialProvider
import com.voxmachinaaudio.player.network.trust.TlsTrustLadderRegistry
import com.voxmachinaaudio.player.network.util.EgressPolicy
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.runBlocking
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
import java.net.URL
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Round-trip proof for [ServerEnrollmentFacade]'s Jellyfin lane (R-G2-6) —
 * Native Tongues G2 Gate C ("The Second Door")
 * (`memory/proposed/campaign_rite_of_the_second_tongue.md` §4). Sibling of
 * [ServerEnrollmentFacadeTest] — same Robolectric + MockWebServer + real
 * [AppDatabase] discipline; a SEPARATE class rather than an addition to that
 * file because the Jellyfin lane's fixtures (device identity, two negotiation
 * shapes, a reporter-hosting [CoroutineScope]) are structurally distinct from
 * the Subsonic ladder fixtures that file already carries.
 *
 * **Process-wide singletons reset in BOTH `@Before` AND `@After`** —
 * [CredentialProviderRegistry], [TlsTrustLadderRegistry],
 * [PlaySessionReporterRegistry], [AppDatabase], [EgressPolicy], and
 * [ServerEnrollmentFacade]'s own guard flags — per the house lesson (a raw
 * JVM static survives Robolectric's per-class shadow reset; only a whole-
 * suite run catches a leak one test class left for the next).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class ServerEnrollmentFacadeJellyfinTest {

    private lateinit var server: MockWebServer
    private lateinit var baseUrl: String
    private lateinit var context: android.content.Context
    private lateinit var credentialStore: FakeCredentialStore
    private lateinit var plexKeyStore: FakePlexKeyStore
    private lateinit var reporterScope: CoroutineScope

    private val httpClient = OkHttpClient()
    private val identity = JellyfinDeviceIdentity(deviceModel = "Pixel 8", deviceId = "device-1", versionName = "2.1.0")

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
        baseUrl = server.url("/").toString()
        context = RuntimeEnvironment.getApplication()
        credentialStore = FakeCredentialStore()
        plexKeyStore = FakePlexKeyStore()
        reporterScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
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
    }

    // -------------------------------------------------------------------------
    // Fixtures
    // -------------------------------------------------------------------------

    private val fingerprintOk = MockResponse().setBody("""{"ServerName":"Vault","Version":"10.9.7","Id":"srv-1"}""")

    private fun passwordAuthOk(userName: String? = "archmagos-display") = MockResponse().setBody(
        """{"AccessToken":"tok-pw","User":{"Id":"user-guid-1"${if (userName != null) ""","Name":"$userName"""" else ""}}}""",
    )

    private fun quickConnectAuthOk(userName: String? = "qc-display") = MockResponse().setBody(
        """{"AccessToken":"tok-qc","User":{"Id":"user-guid-2"${if (userName != null) ""","Name":"$userName"""" else ""}}}""",
    )

    private fun enqueuePasswordSuccess(userName: String? = "archmagos-display") {
        server.enqueue(fingerprintOk)
        server.enqueue(passwordAuthOk(userName))
    }

    private fun enqueueQuickConnectSuccess(userName: String? = "qc-display") {
        server.enqueue(fingerprintOk)
        server.enqueue(quickConnectAuthOk(userName))
    }

    private fun enqueueRejected() {
        server.enqueue(fingerprintOk)
        server.enqueue(MockResponse().setResponseCode(401).setBody(""))
    }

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

    /** Reflection into [PlaySessionReporterRegistry]'s private `reporters`
     *  field — it exposes no public listing accessor by design (mirrors
     *  [ServerEnrollmentFacadeTest.registeredServiceIds]'s own reflection-pin
     *  idiom for [com.voxmachinaaudio.player.audio.scrobble.ScrobbleOrchestrator]'s
     *  equally-private `liveTargets`). */
    @Suppress("UNCHECKED_CAST")
    private fun registeredReporterServerIds(): List<String> {
        val field = PlaySessionReporterRegistry::class.java.getDeclaredField("reporters")
        field.isAccessible = true
        val list = field.get(PlaySessionReporterRegistry) as CopyOnWriteArrayList<PlaySessionReporter>
        return list.map { it.serverId }
    }

    /** Reflection into the facade's private `canonicalAuthorityOrNull` —
     *  the :443/:80 canonicalization guard (§4 docket) has no public surface
     *  of its own; pinning it directly is more precise than exercising it
     *  only incidentally through a live enroll() call (MockWebServer never
     *  binds to the literal port 443 in a unit test). */
    private fun canonicalAuthorityOrNull(baseUrl: String): String? {
        val method = ServerEnrollmentFacade::class.java.getDeclaredMethod("canonicalAuthorityOrNull", String::class.java)
        method.isAccessible = true
        return method.invoke(ServerEnrollmentFacade, baseUrl) as String?
    }

    private suspend fun enrollPasswordSuccessfully(userName: String? = "archmagos-display"): String {
        enqueuePasswordSuccess(userName)
        val outcome = ServerEnrollmentFacade.enroll(
            context = context,
            baseUrl = baseUrl,
            friendlyName = "Vault",
            credentials = ServerEnrollmentFacade.JellyfinEnrollCredentials.Password("archmagos", "secret"),
            reporterScope = reporterScope,
            deviceIdentity = identity,
            httpClient = httpClient,
            credentialStore = credentialStore,
        )
        return (outcome as ServerEnrollmentFacade.EnrollOutcome.Success).serverId
    }

    // =========================================================================
    // :443/:80 canonicalization guard (§4 docket)
    // =========================================================================

    @Test
    fun `canonical authority strips an explicit https default port`() {
        val withPort = canonicalAuthorityOrNull("https://music.example.com:443/ignored-path")
        val withoutPort = canonicalAuthorityOrNull("https://music.example.com")
        assertEquals("https://music.example.com", withPort)
        assertEquals(withoutPort, withPort)
    }

    @Test
    fun `canonical authority strips an explicit http default port`() {
        assertEquals("http://music.example.com", canonicalAuthorityOrNull("http://music.example.com:80"))
    }

    @Test
    fun `canonical authority preserves a non-default explicit port`() {
        assertEquals("https://music.example.com:8443", canonicalAuthorityOrNull("https://music.example.com:8443"))
        assertEquals("http://music.example.com:4533", canonicalAuthorityOrNull("http://music.example.com:4533"))
    }

    // =========================================================================
    // enrollJellyfin — Password shape
    // =========================================================================

    @Test
    fun `enrollJellyfin password shape wires keystore, credential registry, and reporter registry`() = runBlocking {
        enqueuePasswordSuccess()
        val outcome = ServerEnrollmentFacade.enroll(
            context = context,
            baseUrl = baseUrl,
            friendlyName = "Vault",
            credentials = ServerEnrollmentFacade.JellyfinEnrollCredentials.Password("archmagos", "secret"),
            reporterScope = reporterScope,
            deviceIdentity = identity,
            httpClient = httpClient,
            credentialStore = credentialStore,
        )
        assertTrue(outcome is ServerEnrollmentFacade.EnrollOutcome.Success)
        val serverId = (outcome as ServerEnrollmentFacade.EnrollOutcome.Success).serverId

        assertEquals(NetworkCredential.UsernamePassword("archmagos", "secret"), credentialStore.load(context, serverId))
        assertTrue(CredentialProviderRegistry.lookup(serverId) is JellyfinCredentialProvider)
        assertTrue(registeredReporterServerIds().contains(serverId))

        val row = AppDatabase.getInstance(context).serverEnrollmentDao().byServerId(serverId)
        assertNotNull(row)
        assertEquals(ServerLane.JELLYFIN, row!!.lane)
        assertFalse(row.needsCredentials)
        assertFalse(row.credentialRejected)
    }

    @Test
    fun `enrollJellyfin CredentialRejected persists nothing`() = runBlocking {
        enqueueRejected()
        val outcome = ServerEnrollmentFacade.enroll(
            context = context,
            baseUrl = baseUrl,
            friendlyName = "Vault",
            credentials = ServerEnrollmentFacade.JellyfinEnrollCredentials.Password("archmagos", "wrong"),
            reporterScope = reporterScope,
            deviceIdentity = identity,
            httpClient = httpClient,
            credentialStore = credentialStore,
        )
        assertEquals(ServerEnrollmentFacade.EnrollOutcome.CredentialRejected, outcome)
        assertTrue(AppDatabase.getInstance(context).serverEnrollmentDao().all().isEmpty())
        assertTrue(credentialStore.storedServerIds(context).isEmpty())
        assertTrue(registeredReporterServerIds().isEmpty())
    }

    @Test
    fun `enrollJellyfin on an invalid base URL never touches the network`() = runBlocking {
        val outcome = ServerEnrollmentFacade.enroll(
            context = context,
            baseUrl = "not a url",
            friendlyName = "x",
            credentials = ServerEnrollmentFacade.JellyfinEnrollCredentials.Password("u", "p"),
            reporterScope = reporterScope,
            deviceIdentity = identity,
            httpClient = httpClient,
            credentialStore = credentialStore,
        )
        assertEquals(ServerEnrollmentFacade.EnrollOutcome.InvalidBaseUrl, outcome)
        assertEquals(0, server.requestCount)
    }

    // =========================================================================
    // enrollJellyfin — Quick Connect shape (token-only, two-shape storage)
    // =========================================================================

    @Test
    fun `enrollJellyfin QuickConnect shape stores token+username, never a password`() = runBlocking {
        enqueueQuickConnectSuccess(userName = "qc-display")
        val outcome = ServerEnrollmentFacade.enroll(
            context = context,
            baseUrl = baseUrl,
            friendlyName = "Vault",
            credentials = ServerEnrollmentFacade.JellyfinEnrollCredentials.QuickConnectSecret("qc-secret"),
            reporterScope = reporterScope,
            deviceIdentity = identity,
            httpClient = httpClient,
            credentialStore = credentialStore,
        )
        assertTrue(outcome is ServerEnrollmentFacade.EnrollOutcome.Success)
        val serverId = (outcome as ServerEnrollmentFacade.EnrollOutcome.Success).serverId

        val stored = credentialStore.load(context, serverId)
        assertTrue(stored is NetworkCredential.TokenWithUsername)
        stored as NetworkCredential.TokenWithUsername
        assertEquals("tok-qc", stored.token)
        assertEquals("qc-display", stored.username)
        assertFalse("no password shape must ever be produced for Quick Connect", stored.toString().contains("password", ignoreCase = true))

        assertTrue(CredentialProviderRegistry.lookup(serverId) is JellyfinCredentialProvider)
    }

    @Test
    fun `enrollJellyfin QuickConnect shape falls back to the opaque userId when the server omits User Name`() = runBlocking {
        enqueueQuickConnectSuccess(userName = null)
        val outcome = ServerEnrollmentFacade.enroll(
            context = context,
            baseUrl = baseUrl,
            friendlyName = "Vault",
            credentials = ServerEnrollmentFacade.JellyfinEnrollCredentials.QuickConnectSecret("qc-secret"),
            reporterScope = reporterScope,
            deviceIdentity = identity,
            httpClient = httpClient,
            credentialStore = credentialStore,
        )
        val serverId = (outcome as ServerEnrollmentFacade.EnrollOutcome.Success).serverId
        val stored = credentialStore.load(context, serverId) as NetworkCredential.TokenWithUsername
        assertEquals("user-guid-2", stored.username)
    }

    // =========================================================================
    // §2.3(f) confirm-before-credentials (W-C1a P0-2)
    // =========================================================================

    @Test
    fun `enrollJellyfin against a refusing address never issues the credential POST (confirm-before-credentials)`() = runBlocking {
        // The ONLY enqueued response: the unauthenticated /System/Info/Public
        // confirm fails (500). No auth response is enqueued at all — if the
        // facade still POSTed the credential, MockWebServer would record a
        // second request (and the pre-cure shape did exactly that).
        server.enqueue(MockResponse().setResponseCode(500).setBody(""))

        val outcome = ServerEnrollmentFacade.enroll(
            context = context,
            baseUrl = baseUrl,
            friendlyName = "Vault",
            credentials = ServerEnrollmentFacade.JellyfinEnrollCredentials.Password("archmagos", "secret"),
            reporterScope = reporterScope,
            deviceIdentity = identity,
            httpClient = httpClient,
            serverIdFactory = { "p02-server" },
            credentialStore = credentialStore,
            // Bypasses maybeTlsFirstContact's independent TLS probe (which
            // would otherwise open a raw TLS handshake against this plaintext
            // MockWebServer) — the accept-then-still-fails retry contract.
            confirmedSpkiSha256 = "AA:BB:CC",
        )

        assertEquals(
            "confirm failure must surface as the typed ops-failure outcome, never a credential-shaped one",
            ServerEnrollmentFacade.EnrollOutcome.Exhausted,
            outcome,
        )
        assertEquals(
            "exactly ONE request — the unauthenticated confirm; the credential POST must never leave the device",
            1,
            server.requestCount,
        )
        val soleRequest = server.takeRequest()
        assertEquals("GET", soleRequest.method)
        assertTrue(
            "the sole request must be the unauthenticated /System/Info/Public confirm, got ${soleRequest.path}",
            soleRequest.path!!.contains("/System/Info/Public"),
        )
        assertTrue(AppDatabase.getInstance(context).serverEnrollmentDao().all().isEmpty())
        assertTrue(credentialStore.storedServerIds(context).isEmpty())
    }

    @Test
    fun `enrollJellyfin QuickConnect shape against a refusing address never issues the credential POST either`() = runBlocking {
        // Sibling of the Password-branch pin above (W-C1a-2 Juris re-verify):
        // the confirm gate sits ABOVE the credentials dispatch, so the Quick
        // Connect token exchange must be withheld identically.
        server.enqueue(MockResponse().setResponseCode(500).setBody(""))

        val outcome = ServerEnrollmentFacade.enroll(
            context = context,
            baseUrl = baseUrl,
            friendlyName = "Vault",
            credentials = ServerEnrollmentFacade.JellyfinEnrollCredentials.QuickConnectSecret("qc-secret"),
            reporterScope = reporterScope,
            deviceIdentity = identity,
            httpClient = httpClient,
            serverIdFactory = { "p02-qc-server" },
            credentialStore = credentialStore,
            confirmedSpkiSha256 = "AA:BB:CC",
        )

        assertEquals(ServerEnrollmentFacade.EnrollOutcome.Exhausted, outcome)
        assertEquals(
            "exactly ONE request — the unauthenticated confirm; AuthenticateWithQuickConnect must never leave the device",
            1,
            server.requestCount,
        )
        val soleRequest = server.takeRequest()
        assertEquals("GET", soleRequest.method)
        assertTrue(
            "the sole request must be the unauthenticated /System/Info/Public confirm, got ${soleRequest.path}",
            soleRequest.path!!.contains("/System/Info/Public"),
        )
        assertTrue(AppDatabase.getInstance(context).serverEnrollmentDao().all().isEmpty())
        assertTrue(credentialStore.storedServerIds(context).isEmpty())
        assertTrue(registeredReporterServerIds().isEmpty())
    }

    // =========================================================================
    // TOFU pre-write rollback — no orphan pins (W-C1a P1-4)
    // =========================================================================

    @Test
    fun `a losing double-first-contact attempt still deletes its own pin row on rollback`() = runBlocking {
        val hostAuthority = baseUrl.removeSuffix("/")
        // A concurrent winner already owns the (host, port) mirror slot —
        // "ownership is never reassigned by a pin write", so the loser's
        // pre-write can never claim it.
        TlsTrustLadderRegistry.registerEnrollment(hostAuthority, "winner-server")

        // Confirm fails -> Unreachable -> rollback path runs for the loser.
        server.enqueue(MockResponse().setResponseCode(500).setBody(""))
        val outcome = ServerEnrollmentFacade.enroll(
            context = context,
            baseUrl = baseUrl,
            friendlyName = "Loser",
            credentials = ServerEnrollmentFacade.JellyfinEnrollCredentials.Password("u", "p"),
            reporterScope = reporterScope,
            deviceIdentity = identity,
            httpClient = httpClient,
            serverIdFactory = { "loser-server" },
            credentialStore = credentialStore,
            confirmedSpkiSha256 = "AA:BB:CC",
        )
        assertEquals(ServerEnrollmentFacade.EnrollOutcome.Exhausted, outcome)

        assertNull(
            "the loser's own pin row must be deleted even though it never owned the mirror slot " +
                "(pre-cure: the ownership-gated delete orphaned it forever)",
            AppDatabase.getInstance(context).tlsPinDao().byServerId("loser-server"),
        )
        val endpoint = URL(hostAuthority)
        val port = if (endpoint.port == -1) 443 else endpoint.port
        assertEquals(
            "the winner's mirror-slot registration must be untouched by the loser's rollback",
            "winner-server",
            TlsTrustLadderRegistry.lookup(endpoint.host, port)?.serverId,
        )
    }

    // =========================================================================
    // editCredentialsJellyfin
    // =========================================================================

    @Test
    fun `editCredentialsJellyfin on a non-enrolled serverId returns NotEnrolled and touches nothing`() = runBlocking {
        val outcome = ServerEnrollmentFacade.editCredentials(
            context = context,
            serverId = "ghost",
            credentials = ServerEnrollmentFacade.JellyfinEnrollCredentials.Password("u", "p"),
            reporterScope = reporterScope,
            deviceIdentity = identity,
            httpClient = httpClient,
            credentialStore = credentialStore,
        )
        assertEquals(ServerEnrollmentFacade.EnrollOutcome.NotEnrolled, outcome)
        assertEquals(0, server.requestCount)
    }

    @Test
    fun `editCredentialsJellyfin replaces the reporter rather than double-registering it`() = runBlocking {
        val serverId = enrollPasswordSuccessfully()
        assertEquals(1, registeredReporterServerIds().count { it == serverId })

        enqueuePasswordSuccess()
        val outcome = ServerEnrollmentFacade.editCredentials(
            context = context,
            serverId = serverId,
            credentials = ServerEnrollmentFacade.JellyfinEnrollCredentials.Password("archmagos", "new-secret"),
            reporterScope = reporterScope,
            deviceIdentity = identity,
            httpClient = httpClient,
            credentialStore = credentialStore,
        )

        assertTrue(outcome is ServerEnrollmentFacade.EnrollOutcome.Success)
        assertEquals(
            "editCredentialsJellyfin must unregister-then-register — never double-register",
            1,
            registeredReporterServerIds().count { it == serverId },
        )
        assertEquals(NetworkCredential.UsernamePassword("archmagos", "new-secret"), credentialStore.load(context, serverId))
    }

    @Test
    fun `editCredentialsJellyfin refuses a Subsonic-lane serverId`() = runBlocking {
        val serverId = "subsonic-row"
        AppDatabase.getInstance(context).serverEnrollmentDao().enroll(
            ServerEnrollmentEntity(serverId, ServerLane.SUBSONIC, baseUrl.removeSuffix("/"), "Subsonic Server", 1_000L),
        )
        val outcome = ServerEnrollmentFacade.editCredentials(
            context = context,
            serverId = serverId,
            credentials = ServerEnrollmentFacade.JellyfinEnrollCredentials.Password("u", "p"),
            reporterScope = reporterScope,
            deviceIdentity = identity,
            httpClient = httpClient,
            credentialStore = credentialStore,
        )
        assertEquals(ServerEnrollmentFacade.EnrollOutcome.NotEnrolled, outcome)
    }

    // =========================================================================
    // unenroll — Jellyfin lane, single lane-dispatched entry point
    // =========================================================================

    @Test
    fun `unenroll unwinds a Jellyfin row's credential registry, reporter registry, TOFU mirror, and the row itself`() = runBlocking {
        val serverId = enrollPasswordSuccessfully()
        val hostAuthority = baseUrl.removeSuffix("/")
        val port = URL(hostAuthority).let { if (it.port == -1) 443 else it.port }
        assertNotNull(
            "registerEnrollment runs at every Jellyfin-lane persistAndWire call — dormant (no pin) but present",
            TlsTrustLadderRegistry.lookup(URL(hostAuthority).host, port),
        )

        ServerEnrollmentFacade.unenroll(context, serverId, credentialStore = credentialStore, plexKeyStore = plexKeyStore)

        assertNull(CredentialProviderRegistry.lookup(serverId))
        assertFalse(registeredReporterServerIds().contains(serverId))
        assertNull(AppDatabase.getInstance(context).serverEnrollmentDao().byServerId(serverId))
        assertNull(
            "pool-eviction residual (§4 docket) — the MIRROR must flip immediately even though a pooled " +
                "connection opened under a superseded pin is not forcibly closed (documented residual, not tested here)",
            TlsTrustLadderRegistry.lookup(URL(hostAuthority).host, port),
        )
    }

    @Test
    fun `unenroll on an unknown serverId is a safe no-op for both lanes' unwind paths`() = runBlocking {
        ServerEnrollmentFacade.unenroll(context, "never-enrolled", credentialStore = credentialStore, plexKeyStore = plexKeyStore)
        // No exception, no crash — the original Subsonic-path "safe to call on
        // an unknown serverId" contract is preserved by the lane dispatch.
    }

    @Test
    fun `unenroll still unwinds a Subsonic row correctly after lane-dispatch was introduced (regression)`() = runBlocking {
        val serverId = "subsonic-regression"
        val hostAuthority = baseUrl.removeSuffix("/")
        AppDatabase.getInstance(context).serverEnrollmentDao().enroll(
            ServerEnrollmentEntity(serverId, ServerLane.SUBSONIC, hostAuthority, "Subsonic Server", 1_000L),
        )
        CredentialProviderRegistry.register(serverId, SubsonicCredentialProvider("u", "p", com.voxmachinaaudio.player.network.subsonic.SubsonicAuthScheme.TokenSalt, hostAuthority))

        ServerEnrollmentFacade.unenroll(context, serverId, credentialStore = credentialStore, plexKeyStore = plexKeyStore)

        assertNull(CredentialProviderRegistry.lookup(serverId))
        assertNull(AppDatabase.getInstance(context).serverEnrollmentDao().byServerId(serverId))
    }

    // =========================================================================
    // ensureWired — two-lane cold-start rehydration (R-G2-6)
    // =========================================================================

    @Test
    fun `ensureWired rehydrates a Jellyfin Password-shape row with a blank initial token`() = runBlocking {
        val serverId = "cold-start-jf-1"
        val hostAuthority = baseUrl.removeSuffix("/")
        AppDatabase.getInstance(context).serverEnrollmentDao().enroll(
            ServerEnrollmentEntity(serverId, ServerLane.JELLYFIN, hostAuthority, "Cold Jellyfin", 1_000L),
        )
        credentialStore.store(context, serverId, NetworkCredential.UsernamePassword("archmagos", "secret"))

        ServerEnrollmentFacade.ensureWired(context, reporterScope = reporterScope, httpClient = httpClient, credentialStore = credentialStore, plexKeyStore = plexKeyStore)

        assertTrue(CredentialProviderRegistry.lookup(serverId) is JellyfinCredentialProvider)
        assertTrue(registeredReporterServerIds().contains(serverId))
    }

    @Test
    fun `ensureWired rehydrates a Jellyfin TokenOnly-shape row from the persisted token`() = runBlocking {
        val serverId = "cold-start-jf-2"
        val hostAuthority = baseUrl.removeSuffix("/")
        AppDatabase.getInstance(context).serverEnrollmentDao().enroll(
            ServerEnrollmentEntity(serverId, ServerLane.JELLYFIN, hostAuthority, "Cold Jellyfin QC", 1_000L),
        )
        credentialStore.store(context, serverId, NetworkCredential.TokenWithUsername("persisted-tok", "qc-display"))

        ServerEnrollmentFacade.ensureWired(context, reporterScope = reporterScope, httpClient = httpClient, credentialStore = credentialStore, plexKeyStore = plexKeyStore)

        assertTrue(CredentialProviderRegistry.lookup(serverId) is JellyfinCredentialProvider)
        assertTrue(registeredReporterServerIds().contains(serverId))
    }

    @Test
    fun `ensureWired rehydrates BOTH lanes in one pass and flags a Jellyfin row missing its credential`() = runBlocking {
        val subsonicId = "cold-start-both-subsonic"
        val jellyfinId = "cold-start-both-jellyfin"
        val jellyfinNoCredId = "cold-start-both-jellyfin-missing"
        val hostAuthority = baseUrl.removeSuffix("/")
        val db = AppDatabase.getInstance(context)
        db.serverEnrollmentDao().enroll(ServerEnrollmentEntity(subsonicId, ServerLane.SUBSONIC, hostAuthority, "S", 1_000L))
        db.serverEnrollmentDao().enroll(ServerEnrollmentEntity(jellyfinId, ServerLane.JELLYFIN, hostAuthority, "J", 1_000L))
        db.serverEnrollmentDao().enroll(ServerEnrollmentEntity(jellyfinNoCredId, ServerLane.JELLYFIN, hostAuthority, "J2", 1_000L))
        credentialStore.store(context, subsonicId, NetworkCredential.UsernamePassword("u", "p"))
        credentialStore.store(context, jellyfinId, NetworkCredential.UsernamePassword("u", "p"))
        // jellyfinNoCredId deliberately has no stored credential.

        ServerEnrollmentFacade.ensureWired(context, reporterScope = reporterScope, httpClient = httpClient, credentialStore = credentialStore, plexKeyStore = plexKeyStore)

        assertTrue(CredentialProviderRegistry.lookup(subsonicId) is SubsonicCredentialProvider)
        assertTrue(CredentialProviderRegistry.lookup(jellyfinId) is JellyfinCredentialProvider)
        assertNull(CredentialProviderRegistry.lookup(jellyfinNoCredId))
        assertTrue(db.serverEnrollmentDao().byServerId(jellyfinNoCredId)!!.needsCredentials)
        assertFalse("NT-I4 — never unenrolled", db.serverEnrollmentDao().all().none { it.serverId == jellyfinNoCredId })
    }

    @Test
    fun `ensureWired with no reporterScope wires the Jellyfin credential registry but defers the reporter`() = runBlocking {
        val serverId = "cold-start-jf-deferred"
        val hostAuthority = baseUrl.removeSuffix("/")
        AppDatabase.getInstance(context).serverEnrollmentDao().enroll(
            ServerEnrollmentEntity(serverId, ServerLane.JELLYFIN, hostAuthority, "Deferred", 1_000L),
        )
        credentialStore.store(context, serverId, NetworkCredential.UsernamePassword("archmagos", "secret"))

        ServerEnrollmentFacade.ensureWired(context, httpClient = httpClient, credentialStore = credentialStore, plexKeyStore = plexKeyStore)

        assertTrue(CredentialProviderRegistry.lookup(serverId) is JellyfinCredentialProvider)
        assertFalse("no reporterScope supplied -- the reporter must not be wired yet", registeredReporterServerIds().contains(serverId))

        ServerEnrollmentFacade.ensureWired(context, reporterScope = reporterScope, httpClient = httpClient, credentialStore = credentialStore, plexKeyStore = plexKeyStore)

        assertTrue(
            "the second call (now with a reporterScope) completes the deferred Jellyfin site-3 wiring",
            registeredReporterServerIds().contains(serverId),
        )
    }

    @Test
    fun `ensureWired never double-wires a reporter across repeated calls with the same reporterScope`() = runBlocking {
        val serverId = "cold-start-jf-idempotent"
        val hostAuthority = baseUrl.removeSuffix("/")
        AppDatabase.getInstance(context).serverEnrollmentDao().enroll(
            ServerEnrollmentEntity(serverId, ServerLane.JELLYFIN, hostAuthority, "Idempotent", 1_000L),
        )
        credentialStore.store(context, serverId, NetworkCredential.UsernamePassword("archmagos", "secret"))

        ServerEnrollmentFacade.ensureWired(context, reporterScope = reporterScope, httpClient = httpClient, credentialStore = credentialStore, plexKeyStore = plexKeyStore)
        ServerEnrollmentFacade.ensureWired(context, reporterScope = reporterScope, httpClient = httpClient, credentialStore = credentialStore, plexKeyStore = plexKeyStore)

        assertEquals(1, registeredReporterServerIds().count { it == serverId })
    }

    // =========================================================================
    // handlePositiveCredentialRejection — Jellyfin-lane dispatch (Gate C wave 2,
    // R-NT-3(c) parity). Prior to this wave this shared entry point (reached
    // by BOTH lanes via NetworkApplicationModule's onPositiveCredentialRejection
    // callback and, this wave, JellyfinPlaySessionReporter's own wire) ran the
    // Subsonic-only body unconditionally for ANY serverId — a Jellyfin row
    // would have built a SubsonicApiClient and negotiated the wrong protocol
    // against a Jellyfin host entirely.
    // =========================================================================

    @Test
    fun `a Jellyfin TokenOnly credential already positively rejected flips credentialRejected on one call`() = runBlocking {
        enqueueQuickConnectSuccess()
        val outcome = ServerEnrollmentFacade.enroll(
            context = context,
            baseUrl = baseUrl,
            friendlyName = "Vault",
            credentials = ServerEnrollmentFacade.JellyfinEnrollCredentials.QuickConnectSecret("qc-secret"),
            reporterScope = reporterScope,
            deviceIdentity = identity,
            httpClient = httpClient,
            credentialStore = credentialStore,
        )
        val serverId = (outcome as ServerEnrollmentFacade.EnrollOutcome.Success).serverId
        val provider = CredentialProviderRegistry.lookup(serverId) as com.voxmachinaaudio.player.network.jellyfin.JellyfinCredentialProvider
        // TokenOnly's own onAuthRejected() latches positivelyRejected=true on the
        // FIRST call, zero network I/O — mirrors what JellyfinLibrarySource/
        // JellyfinPlaySessionReporter's own live 401 branches already observed
        // before either ever calls this facade entry point.
        provider.onAuthRejected()

        val result = ServerEnrollmentFacade.handlePositiveCredentialRejection(context, serverId, httpClient, credentialStore = credentialStore)

        assertEquals(com.voxmachinaaudio.player.network.subsonic.SubsonicAuthNegotiator.Result.CredentialRejected, result)
        assertTrue(AppDatabase.getInstance(context).serverEnrollmentDao().byServerId(serverId)!!.credentialRejected)
        assertEquals(
            "the Jellyfin branch must never build a SubsonicApiClient / negotiate against the host",
            2L, // fingerprint probe + AuthenticateWithQuickConnect from enrollJellyfin itself, nothing more
            server.requestCount.toLong(),
        )
    }

    @Test
    fun `a Jellyfin credential NOT yet positively rejected leaves credentialRejected untouched (Exhausted)`() = runBlocking {
        val serverId = enrollPasswordSuccessfully()
        // No onAuthRejected() call at all — the provider's own state machine has
        // not latched anything yet.

        val result = ServerEnrollmentFacade.handlePositiveCredentialRejection(context, serverId, httpClient, credentialStore = credentialStore)

        assertEquals(com.voxmachinaaudio.player.network.subsonic.SubsonicAuthNegotiator.Result.Exhausted, result)
        assertFalse(AppDatabase.getInstance(context).serverEnrollmentDao().byServerId(serverId)!!.credentialRejected)
    }

    @Test
    fun `a Jellyfin serverId with no live registry entry is Exhausted, not a crash`() = runBlocking {
        val serverId = "jellyfin-row-no-registry-entry"
        AppDatabase.getInstance(context).serverEnrollmentDao().enroll(
            ServerEnrollmentEntity(serverId, ServerLane.JELLYFIN, baseUrl.removeSuffix("/"), "Ghost Provider", 1_000L),
        )
        // Deliberately no CredentialProviderRegistry.register call.

        val result = ServerEnrollmentFacade.handlePositiveCredentialRejection(context, serverId, httpClient, credentialStore = credentialStore)

        assertEquals(com.voxmachinaaudio.player.network.subsonic.SubsonicAuthNegotiator.Result.Exhausted, result)
        assertFalse(AppDatabase.getInstance(context).serverEnrollmentDao().byServerId(serverId)!!.credentialRejected)
    }

    // =========================================================================
    // NT-I2 — JellyfinEnrollCredentials toString redaction (W-A1c, mirrors
    // JellyfinCredentialProviderTest's own JellyfinCredentialShape.Password
    // redaction assertion).
    // =========================================================================

    @Test
    fun `JellyfinEnrollCredentials Password toString never surfaces the password`() {
        val credentials = ServerEnrollmentFacade.JellyfinEnrollCredentials.Password("archmagos", "s3cr3tpw")

        val rendered = credentials.toString()

        assertTrue(rendered.contains("archmagos"))
        assertTrue(rendered.contains("<redacted>"))
        assertFalse(rendered.contains("s3cr3tpw"))
    }

    @Test
    fun `JellyfinEnrollCredentials QuickConnectSecret toString never surfaces the secret`() {
        val credentials = ServerEnrollmentFacade.JellyfinEnrollCredentials.QuickConnectSecret("otc-123")

        val rendered = credentials.toString()

        assertTrue(rendered.contains("<redacted>"))
        assertFalse(rendered.contains("otc-123"))
    }

    // =========================================================================
    // D4 corroborated reattachment — Jellyfin-lane parity (Rite of the Abiding
    // Name, G3 Gate C Leg 4). [ServerEnrollmentFacadeTest]'s own "D4
    // corroborated reattachment" block carries the Subsonic-lane full
    // matrix (mismatch/null-fingerprint/ambiguity/unenroll-writes-dead-letter);
    // this one test proves the SAME `attemptReattachment` call fires
    // correctly from the Jellyfin `enroll()` overload too — the fixture's
    // `fingerprintOk`/`Id":"srv-1"` response is identical across repeated
    // enrolls of the same MockWebServer, so a genuine re-enroll of the same
    // host deterministically corroborates.
    // =========================================================================

    @Test
    fun `D4 -- Jellyfin lane -- unenroll then re-enroll the same host reattaches witness rows`() = runBlocking {
        val serverId1 = enrollPasswordSuccessfully()
        val hostAuthority = baseUrl.removeSuffix("/")
        val db = AppDatabase.getInstance(context)
        db.networkTrackWitnessDao().upsertWitness(
            serverId = serverId1,
            lane = ServerLane.JELLYFIN,
            nativeId = "item-1",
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
        val fingerprint1 = db.serverEnrollmentDao().byServerId(serverId1)!!.serverFingerprint
        assertNotNull("Jellyfin's /System/Info/Public Id is the D4 fingerprint source", fingerprint1)

        ServerEnrollmentFacade.unenroll(context, serverId1, credentialStore = credentialStore, plexKeyStore = plexKeyStore)
        assertEquals(1, db.abandonedServerIdentityDao().byHostAuthority(hostAuthority).size)

        val serverId2 = enrollPasswordSuccessfully()
        assertTrue(serverId2 != serverId1)

        assertEquals(
            "the Jellyfin-lane witness row must be re-keyed onto the reattached serverId",
            "Binary Psalm",
            db.networkTrackWitnessDao().byServerAndNativeId(serverId2, "item-1")?.title,
        )
        assertTrue(
            "the dead-letter row must be cleared on a successful reattach",
            db.abandonedServerIdentityDao().byHostAuthority(hostAuthority).isEmpty(),
        )
    }

    /**
     * attestation.TA1 (what tested): a `plex:`-prefixed pending scrobble row
     * carrying the SAME serverId string a Jellyfin identity reattaches under
     * survives a genuine Jellyfin D4 reattach unmodified -- proves
     * [ScrobbleDao.reKeyService] is never invoked from the JELLYFIN branch of
     * [ServerEnrollmentFacade.attemptReattachment] (Cleared Dockets G4, I13's
     * "Jellyfin reattach paths byte-unchanged" half).
     * attestation.TA2 (user-observable): re-adding a Jellyfin server the
     * listener previously removed never disturbs a DIFFERENT (Plex-lane)
     * server's offline scrobble queue, even where the two servers happen to
     * share a serverId string (a coincidental collision, not a real cross-
     * lane relationship).
     * attestation.TA3 (semantics): preserves `memory/proposed/campaign_rite_of_the_cleared_dockets.md`
     * §4 I13 -- "Subsonic and Jellyfin reattach paths are byte-unchanged" --
     * the Plex-lane gate (`if (lane == ServerLane.PLEX)`) is the ONLY guard;
     * this test proves it holds even under a serverId string collision.
     */
    @Test
    fun `I13 -- Jellyfin lane -- reKeyService is never invoked -- a colliding plex-prefixed scrobble row is untouched`() = runBlocking {
        val serverId1 = enrollPasswordSuccessfully()
        val hostAuthority = baseUrl.removeSuffix("/")
        val db = AppDatabase.getInstance(context)
        val scrobbleDb = ScrobbleDatabase.getInstance(context)
        val decoyServiceId = ScrobbleDispatchRegistry.PLEX_PREFIX + serverId1
        scrobbleDb.scrobbleDao().insert(
            PendingScrobbleEntity(
                serviceId = decoyServiceId,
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

        ServerEnrollmentFacade.unenroll(context, serverId1, credentialStore = credentialStore, plexKeyStore = plexKeyStore)
        assertEquals(1, db.abandonedServerIdentityDao().byHostAuthority(hostAuthority).size)
        val serverId2 = enrollPasswordSuccessfully()
        assertTrue(serverId2 != serverId1)

        val rows = scrobbleDb.scrobbleDao().getByServiceId(decoyServiceId)
        assertEquals(
            "a Jellyfin reattach must never re-key a plex:-prefixed row, even one sharing the abandoned serverId string",
            1,
            rows.size,
        )
        assertEquals(decoyServiceId, rows.single().serviceId)
        assertTrue(
            "no row was minted under the NEW serverId's plex: prefix either",
            scrobbleDb.scrobbleDao().getByServiceId(ScrobbleDispatchRegistry.PLEX_PREFIX + serverId2).isEmpty(),
        )
    }

    @Test
    fun `D4 -- Jellyfin lane -- unenroll writes the dead-letter row with the JELLYFIN lane tag`() = runBlocking {
        val serverId = enrollPasswordSuccessfully()
        val hostAuthority = baseUrl.removeSuffix("/")
        val db = AppDatabase.getInstance(context)

        ServerEnrollmentFacade.unenroll(context, serverId, credentialStore = credentialStore, plexKeyStore = plexKeyStore)

        val deadLetter = db.abandonedServerIdentityDao().byHostAuthority(hostAuthority).single()
        assertEquals(ServerLane.JELLYFIN, deadLetter.lane)
        assertEquals(serverId, deadLetter.serverId)
    }

    @Test
    fun `W-C5 -- a SUBSONIC dead-letter row never reattaches to a JELLYFIN enroll at the same hostAuthority`() = runBlocking {
        val hostAuthority = baseUrl.removeSuffix("/")
        val db = AppDatabase.getInstance(context)
        db.networkTrackWitnessDao().upsertWitness(
            serverId = "abandoned-subsonic-server",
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
                serverId = "abandoned-subsonic-server",
                hostAuthority = hostAuthority,
                // Deliberately the SAME literal value a Jellyfin enroll's own
                // fingerprint ("Id":"srv-1" from fingerprintOk) will negotiate
                // -- proves the guard is the LANE check, not an incidental
                // fingerprint-namespace mismatch that would mask this case.
                serverFingerprint = "srv-1",
                lane = ServerLane.SUBSONIC,
                unenrolledAtMs = 1_000L,
            ),
        )

        val jellyfinServerId = enrollPasswordSuccessfully()

        assertNull(
            "a SUBSONIC dead-letter row must never reattach to a JELLYFIN enroll, even with a colliding fingerprint",
            db.networkTrackWitnessDao().byServerAndNativeId(jellyfinServerId, "song-1"),
        )
        assertEquals(
            "the SUBSONIC dead-letter row must survive untouched -- fresh identity, not a lane-crossed reattach",
            1,
            db.abandonedServerIdentityDao().byHostAuthority(hostAuthority).size,
        )
    }

    @Test
    fun `W-C9 -- a mixed-lane dead-letter pair -- the Jellyfin re-enroll reattaches its OWN row, Subsonic row untouched`() = runBlocking {
        // The ORDINARY dual-mouth-unenrolled shape (R-NT-1): a box that was
        // enrolled as BOTH Subsonic and Jellyfin, then had BOTH unenrolled --
        // leaving one dead-letter row per lane at the SAME hostAuthority.
        // Pre-W-C9, the unfiltered candidates.size != 1 check saw BOTH rows
        // and dropped EITHER lane's own re-enroll as "ambiguous" -- a silent
        // false-negative this test pins against regressing.
        val hostAuthority = baseUrl.removeSuffix("/")
        val db = AppDatabase.getInstance(context)
        db.networkTrackWitnessDao().upsertWitness(
            serverId = "abandoned-jellyfin-server",
            lane = ServerLane.JELLYFIN,
            nativeId = "item-1",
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
                serverId = "abandoned-jellyfin-server",
                hostAuthority = hostAuthority,
                // The REAL, deterministic fingerprint this fixture's own
                // enrollPasswordSuccessfully() will negotiate -- corroborates.
                serverFingerprint = "srv-1",
                lane = ServerLane.JELLYFIN,
                unenrolledAtMs = 1_000L,
            ),
        )
        db.abandonedServerIdentityDao().insert(
            AbandonedServerIdentityEntity(
                serverId = "abandoned-subsonic-server",
                hostAuthority = hostAuthority,
                serverFingerprint = "srv-1", // same literal, DIFFERENT lane
                lane = ServerLane.SUBSONIC,
                unenrolledAtMs = 1_000L,
            ),
        )

        val jellyfinServerId = enrollPasswordSuccessfully()

        assertEquals(
            "the Jellyfin dead-letter row's own witness row must be re-keyed onto the reattached serverId " +
                "-- the unrelated Subsonic dead-letter row at the same hostAuthority must never suppress this",
            "Binary Psalm",
            db.networkTrackWitnessDao().byServerAndNativeId(jellyfinServerId, "item-1")?.title,
        )
        assertTrue(
            "the Jellyfin dead-letter row must be cleared on a successful reattach",
            db.abandonedServerIdentityDao().byHostAuthority(hostAuthority).none { it.lane == ServerLane.JELLYFIN },
        )
        assertEquals(
            "the SUBSONIC dead-letter row (a DIFFERENT lane) must survive untouched",
            1,
            db.abandonedServerIdentityDao().byHostAuthority(hostAuthority).count { it.lane == ServerLane.SUBSONIC },
        )
    }

    // =========================================================================
    // P1-8 (NT-I12) -- Rite of the Walked Seam, Gate 6: identity survives a
    // server's address move. Jellyfin's machineIdentifier ("Id" in
    // fingerprintOk) is server-minted and address-independent -- sourcing the
    // reattachment candidate by (lane, fingerprint) instead of by the
    // enrolling call's OWN hostAuthority is what lets a DHCP-moved server's
    // OLD dead-letter row (still keyed to its old address) corroborate
    // against a fresh enroll at its NEW address. Pre-P1-8 this failed: the
    // candidate read was byHostAuthority(NEW address), which never sees a
    // row filed under the OLD one.
    // =========================================================================

    @Test
    fun `P1-8 -- Jellyfin lane -- a server that moved address still reattaches on its machineIdentifier`() = runBlocking {
        val db = AppDatabase.getInstance(context)
        val oldHostAuthority = "https://old-vault.example.com"
        db.networkTrackWitnessDao().upsertWitness(
            serverId = "abandoned-at-old-address",
            lane = ServerLane.JELLYFIN,
            nativeId = "item-1",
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
                serverId = "abandoned-at-old-address",
                // The row this DHCP-moved server's own unenroll wrote --
                // filed under the OLD address, never the address this test's
                // fresh enroll() targets (baseUrl, a DIFFERENT MockWebServer
                // port).
                hostAuthority = oldHostAuthority,
                // The SAME machineIdentifier fingerprintOk always negotiates
                // ("Id":"srv-1") -- the server itself did not change, only
                // its address did.
                serverFingerprint = "srv-1",
                lane = ServerLane.JELLYFIN,
                unenrolledAtMs = 1_000L,
            ),
        )

        val newServerId = enrollPasswordSuccessfully()

        assertEquals(
            "a moved server's witness history must re-key onto the reattached serverId, sourced by " +
                "machineIdentifier alone -- the dead-letter row's OLD hostAuthority never gated this",
            "Binary Psalm",
            db.networkTrackWitnessDao().byServerAndNativeId(newServerId, "item-1")?.title,
        )
        assertTrue(
            "the OLD-address dead-letter row must be cleared on a successful reattach",
            db.abandonedServerIdentityDao().byHostAuthority(oldHostAuthority).isEmpty(),
        )
    }

    @Test
    fun `D4 -- Jellyfin lane -- self-clash defensive delete never resurrects a stale same-id dead-letter row`() = runBlocking {
        // Structurally-impossible-but-idempotent case named in
        // attemptReattachment's own KDoc -- a dead-letter row can never
        // legitimately carry a FRESH enrollment's own serverId (serverId is a
        // random UUID minted by THIS call), but the defensive delete must not
        // misfire against an unrelated, still-abandoned row for a DIFFERENT host.
        val hostAuthority = baseUrl.removeSuffix("/")
        val db = AppDatabase.getInstance(context)
        db.abandonedServerIdentityDao().insert(
            AbandonedServerIdentityEntity("unrelated-host-row", "https://elsewhere.example.com", "fp-x", ServerLane.JELLYFIN, 1_000L),
        )

        enrollPasswordSuccessfully()

        assertEquals(
            "an unrelated host's dead-letter row must never be touched by another host's enroll",
            1,
            db.abandonedServerIdentityDao().byHostAuthority("https://elsewhere.example.com").size,
        )
    }

    @Test
    fun `P1-8 -- Jellyfin lane -- two dead-letter rows sharing (lane, machineIdentifier) at DIFFERENT addresses is an unresolvable ambiguity`() = runBlocking {
        // Cure-wave-2 (Finding 3, cw2) -- the pre-P1-8 sibling of this test
        // shared a `hostAuthority`; under the (lane, fingerprint) sourcing
        // this rite installed, a genuine collision can span DIFFERENT
        // addresses instead -- two dead-letter rows for the SAME lane, the
        // SAME server identity (machineIdentifier), each still filed under
        // whatever address it was unenrolled at. Neither address matters to
        // byFingerprintAndLane's own read; only (lane, fingerprint) does.
        // AN-2 shape still holds at the server grain: which of the two is
        // this fresh enrollment reviving? Drop, not guess -- both survive.
        val db = AppDatabase.getInstance(context)
        val oldHostAuthorityA = "https://old-vault-a.example.com"
        val oldHostAuthorityB = "https://old-vault-b.example.com"
        db.abandonedServerIdentityDao().insert(
            AbandonedServerIdentityEntity(
                serverId = "abandoned-a",
                hostAuthority = oldHostAuthorityA,
                // The SAME machineIdentifier fingerprintOk always negotiates
                // ("Id":"srv-1") -- this test's own fresh enroll() below
                // collides on IDENTITY against BOTH rows despite neither
                // address matching baseUrl.
                serverFingerprint = "srv-1",
                lane = ServerLane.JELLYFIN,
                unenrolledAtMs = 1_000L,
            ),
        )
        db.abandonedServerIdentityDao().insert(
            AbandonedServerIdentityEntity(
                serverId = "abandoned-b",
                hostAuthority = oldHostAuthorityB,
                serverFingerprint = "srv-1",
                lane = ServerLane.JELLYFIN,
                unenrolledAtMs = 1_000L,
            ),
        )

        val freshServerId = enrollPasswordSuccessfully()

        assertNull(
            "an ambiguous (>1 candidate) identity must never reattach -- fresh identity is minted instead",
            db.abandonedServerIdentityDao().byFingerprintAndLane("srv-1", ServerLane.JELLYFIN)
                .firstOrNull { it.serverId == freshServerId },
        )
        assertEquals(
            "both dead-letter rows survive untouched -- AN-2 drops the ambiguity rather than guessing",
            2,
            db.abandonedServerIdentityDao().byFingerprintAndLane("srv-1", ServerLane.JELLYFIN).size,
        )
        assertEquals(
            "row A is untouched at its own OLD address",
            1,
            db.abandonedServerIdentityDao().byHostAuthority(oldHostAuthorityA).size,
        )
        assertEquals(
            "row B is untouched at its own OLD address",
            1,
            db.abandonedServerIdentityDao().byHostAuthority(oldHostAuthorityB).size,
        )
    }

    // =========================================================================
    // D4 mismatch + null-legacy branches -- re-homed here by the Rite of the
    // Unclaimed Name. These were first proven on the Subsonic fixture; that
    // lane no longer offers a fingerprint (it mints no identity), so the
    // branches are exercised on the lane that still runs the mechanism.
    // =========================================================================

    @Test
    fun `D4 -- Jellyfin lane -- a corroboration mismatch mints a fresh identity and leaves witness rows untouched`() = runBlocking {
        val serverId1 = enrollPasswordSuccessfully()
        val hostAuthority = baseUrl.removeSuffix("/")
        val db = AppDatabase.getInstance(context)
        db.networkTrackWitnessDao().upsertWitness(
            serverId = serverId1,
            lane = ServerLane.JELLYFIN,
            nativeId = "item-1",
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
        val deadLetterRow = db.abandonedServerIdentityDao().byHostAuthority(hostAuthority).single()
        // Corrupt the dead-letter row's machineIdentifier -- a genuinely
        // different server (or a re-imaged box) now answering at this
        // hostAuthority, whose fresh /System/Info/Public Id cannot corroborate.
        db.abandonedServerIdentityDao().insert(deadLetterRow.copy(serverFingerprint = "a-different-server-entirely"))

        val serverId2 = enrollPasswordSuccessfully()

        assertNull(
            "a machineIdentifier mismatch must never reattach",
            db.networkTrackWitnessDao().byServerAndNativeId(serverId2, "item-1"),
        )
        assertEquals(
            "the OLD witness row must survive untouched (AN-3)",
            "Binary Psalm",
            db.networkTrackWitnessDao().byServerAndNativeId(serverId1, "item-1")?.title,
        )
        assertEquals(
            "a mismatch leaves the dead-letter row in place, not misattributed",
            1,
            db.abandonedServerIdentityDao().byHostAuthority(hostAuthority).size,
        )
    }

    @Test
    fun `D4 -- Jellyfin lane -- a null-fingerprint legacy dead-letter row never reattaches`() = runBlocking {
        val hostAuthority = baseUrl.removeSuffix("/")
        val db = AppDatabase.getInstance(context)
        db.abandonedServerIdentityDao().insert(
            AbandonedServerIdentityEntity(
                serverId = "legacy-abandoned-1",
                hostAuthority = hostAuthority,
                serverFingerprint = null,
                lane = ServerLane.JELLYFIN,
                unenrolledAtMs = 1_000L,
            ),
        )

        val serverId = enrollPasswordSuccessfully()

        assertEquals(
            "a null-fingerprint dead-letter row corroborates nothing -- it must survive untouched",
            1,
            db.abandonedServerIdentityDao().byHostAuthority(hostAuthority).size,
        )
        assertNotNull(
            "a fresh identity is minted regardless",
            db.serverEnrollmentDao().byServerId(serverId),
        )
    }
}
