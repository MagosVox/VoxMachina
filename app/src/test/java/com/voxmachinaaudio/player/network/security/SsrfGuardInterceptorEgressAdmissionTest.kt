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

package com.voxmachinaaudio.player.network.security

import androidx.room.Room
import com.voxmachinaaudio.player.data.db.AppDatabase
import com.voxmachinaaudio.player.data.db.ServerEnrollmentEntity
import com.voxmachinaaudio.player.data.db.ServerLane
import com.voxmachinaaudio.player.network.VoxNetworkModule
import com.voxmachinaaudio.player.network.util.EgressPolicy
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import okhttp3.Address
import okhttp3.Authenticator
import okhttp3.Call
import okhttp3.Connection
import okhttp3.ConnectionSpec
import okhttp3.Dns
import okhttp3.Handshake
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.Route
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ProxySelector
import java.net.Socket
import java.util.concurrent.TimeUnit
import javax.net.SocketFactory

/**
 * Per-site pin: [SsrfGuardInterceptor] admits an enrolled host over its
 * connected (public-space) address — Native Tongues G0, Clave AB (deliverable
 * a), NT-I1. Companion to [SsrfGuardInterceptorTest], which is left
 * UNMODIFIED per NT-I5 (that class never installs [EgressPolicy], so its own
 * matrix stays pure a1 and byte-identical to pre-G0).
 *
 * **Integration-shaped, deliberately Robolectric+Room (Native Tongues G0
 * foundation cure, Architect P1-1).** With [EgressPolicy.install]'s port
 * narrowed to a plain `(String) -> Boolean` oracle, every OTHER admission-
 * matrix class ([com.voxmachinaaudio.player.network.util.EgressPolicyTest],
 * [com.voxmachinaaudio.player.network.stream.NetworkInputStreamEgressAdmissionTest])
 * dropped Robolectric+Room for plain lambda oracles. THIS class keeps the
 * real in-memory Room binding on purpose — it is the one pin across the
 * three admission-matrix classes proving the actual end-to-end shape (an
 * oracle bound over a live [com.voxmachinaaudio.player.data.db.ServerEnrollmentDao]
 * query, the same shape [com.voxmachinaaudio.player.network.lifecycle.NetworkApplicationModule]
 * wires in production) still admits and refuses correctly, not just the
 * narrowed-port contract in isolation.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class SsrfGuardInterceptorEgressAdmissionTest {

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
        EgressPolicy.resetForTest()
        EgressPolicy.install { authority -> db.serverEnrollmentDao().isEnrolledHostAuthorityBlocking(authority) }
        runBlocking {
            db.serverEnrollmentDao().enroll(
                ServerEnrollmentEntity(
                    serverId = "srv-1",
                    lane = ServerLane.SUBSONIC,
                    hostAuthority = "https://music.example.com:4040",
                    friendlyName = "Test Server",
                    createdAt = 1_000L,
                ),
            )
        }
    }

    @After
    fun tearDown() {
        EgressPolicy.resetForTest()
        if (::db.isInitialized) db.close()
        Dispatchers.resetMain()
    }

    // ---------------------------------------------------------------------------
    // Chain/connection stubs — mirrors SsrfGuardInterceptorTest's own helpers
    // ---------------------------------------------------------------------------

    private fun chainFor(request: Request): Interceptor.Chain = object : Interceptor.Chain {
        override fun request(): Request = request
        override fun proceed(request: Request): Response {
            return Response.Builder()
                .request(request)
                .protocol(Protocol.HTTP_1_1)
                .code(200)
                .message("ok")
                .build()
        }
        override fun connection(): Connection? = null
        override fun call(): Call = throw UnsupportedOperationException("not used in stub")
        override fun connectTimeoutMillis(): Int = 2000
        override fun withConnectTimeout(timeout: Int, unit: TimeUnit): Interceptor.Chain = this
        override fun readTimeoutMillis(): Int = 2000
        override fun withReadTimeout(timeout: Int, unit: TimeUnit): Interceptor.Chain = this
        override fun writeTimeoutMillis(): Int = 2000
        override fun withWriteTimeout(timeout: Int, unit: TimeUnit): Interceptor.Chain = this
    }

    private fun connectionTo(peerIp: String): Connection {
        val address = Address(
            "server.local",
            80,
            Dns.SYSTEM,
            SocketFactory.getDefault(),
            null,
            null,
            null,
            Authenticator.NONE,
            null,
            listOf(Protocol.HTTP_1_1),
            listOf(ConnectionSpec.CLEARTEXT),
            ProxySelector.getDefault(),
        )
        val route = Route(address, Proxy.NO_PROXY, InetSocketAddress(InetAddress.getByName(peerIp), 80))
        return object : Connection {
            override fun route(): Route = route
            override fun socket(): Socket = Socket()
            override fun handshake(): Handshake? = null
            override fun protocol(): Protocol = Protocol.HTTP_1_1
        }
    }

    private fun chainFor(request: Request, connection: Connection): Interceptor.Chain =
        object : Interceptor.Chain by chainFor(request) {
            var proceedCalled = false
            override fun connection(): Connection = connection
            override fun proceed(request: Request): Response {
                proceedCalled = true
                return Response.Builder()
                    .request(request)
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("ok")
                    .build()
            }
        }

    // ---------------------------------------------------------------------------
    // Pins
    // ---------------------------------------------------------------------------

    @Test
    fun `enrolled host over its public-space connected address is admitted (a2)`() {
        val request = Request.Builder().url("https://music.example.com:4040/rest/stream").build()
        val interceptor = SsrfGuardInterceptor()

        var proceedCalled = false
        val chain = object : Interceptor.Chain by chainFor(request, connectionTo("203.0.113.20")) {
            override fun proceed(request: Request): Response {
                proceedCalled = true
                return Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("ok").build()
            }
        }
        val response = interceptor.intercept(chain)

        assertTrue("an enrolled host must be admitted (a2) even over a public connected address", proceedCalled)
        assertEquals(200, response.code)
    }

    @Test
    fun `unenrolled public host is still refused (a2 does not widen admission beyond its own table)`() {
        val request = Request.Builder().url("https://not-enrolled.example.com:4040/rest/stream").build()
        val interceptor = SsrfGuardInterceptor()

        val thrown = try {
            interceptor.intercept(chainFor(request, connectionTo("203.0.113.21")))
            null
        } catch (e: SsrfGuardInterceptor.SyntheticSsrfRefusalException) {
            e
        }

        assertNotNull("expected a thrown SyntheticSsrfRefusalException", thrown)
        assertEquals(SsrfGuardInterceptor.REFUSAL_MESSAGE, thrown!!.message)
    }

    @Test
    fun `enrolled authority match is exact -- a mismatched port on the same host is refused`() {
        val request = Request.Builder().url("https://music.example.com:9999/rest/stream").build()
        val interceptor = SsrfGuardInterceptor()

        val thrown = try {
            interceptor.intercept(chainFor(request, connectionTo("203.0.113.22")))
            null
        } catch (e: SsrfGuardInterceptor.SyntheticSsrfRefusalException) {
            e
        }

        assertNotNull("expected a thrown SyntheticSsrfRefusalException", thrown)
    }

    // ---------------------------------------------------------------------------
    // Noosphericus P1 pin: enrolled-HTTPS admission does not re-check the
    // connected address's IP class at all. Admitted here ONLY because TLS
    // hostname verification has already run by the time a network interceptor
    // fires — G2 TOFU work must reckon with this pin (see EgressPolicy's own
    // comment at the enrolled-HTTPS branch).
    // ---------------------------------------------------------------------------

    @Test
    fun `enrolled HTTPS host is admitted even over a link-local connected address -- admitted here ONLY because TLS hostname verification has already run`() {
        val request = Request.Builder().url("https://music.example.com:4040/rest/stream").build()
        val interceptor = SsrfGuardInterceptor()

        val response = interceptor.intercept(chainFor(request, connectionTo("169.254.169.254")))

        assertEquals(
            "pinning current behaviour: this layer never re-checks the connected " +
                "address's IP class for an enrolled HTTPS host",
            200,
            response.code,
        )
    }

    @Test
    fun `enrolled HTTPS host is admitted even over a multicast connected address -- admitted here ONLY because TLS hostname verification has already run`() {
        val request = Request.Builder().url("https://music.example.com:4040/rest/stream").build()
        val interceptor = SsrfGuardInterceptor()

        val response = interceptor.intercept(chainFor(request, connectionTo("239.255.255.250")))

        assertEquals(
            "pinning current behaviour: this layer never re-checks the connected " +
                "address's IP class for an enrolled HTTPS host",
            200,
            response.code,
        )
    }

    // ---------------------------------------------------------------------------
    // Wiring pin: the enrolled-HTTPS admission proven above is safe ONLY
    // because SsrfGuardInterceptor fires POST-TLS -- i.e. it is registered via
    // addNetworkInterceptor, not addInterceptor. OkHttp's RetryAndFollowUp
    // (application-level) interceptor chain runs before TLS/connection
    // establishment; the network-interceptor chain runs after, once a route
    // and connection exist. Were this guard moved to VoxNetworkModule's
    // application interceptors, it would fire before the connected address is
    // known and before TLS hostname verification has run -- silently
    // reopening the DNS-rebind SSRF window WL-25 was built to close. This pin
    // makes that one-word regression (addInterceptor <-> addNetworkInterceptor)
    // fail loudly instead of merely rotting the KDoc claim at line 90 of
    // VoxNetworkModule.kt.
    //
    // Derived-client sharing: descriptionClient, streamingClient, and
    // downloadClient are all built via httpClient.newBuilder() (see
    // VoxNetworkModule.kt lines 186, 214, 269) -- OkHttp's newBuilder() carries
    // forward the parent's interceptors and networkInterceptors lists
    // verbatim, so a single pin on httpClient's own OkHttpClient instance
    // covers all three derived clients without needing separate pins.
    // ---------------------------------------------------------------------------

    @Test
    fun `SsrfGuardInterceptor is registered as a network interceptor, not an application interceptor`() {
        val client = VoxNetworkModule.httpClient

        assertTrue(
            "SsrfGuardInterceptor must fire post-TLS (addNetworkInterceptor) -- moving it to " +
                "addInterceptor would silently reopen DNS-rebind SSRF for the enrolled-HTTPS " +
                "admission path pinned above",
            client.networkInterceptors.any { it is SsrfGuardInterceptor },
        )
        assertTrue(
            "SsrfGuardInterceptor must NOT be registered as an application interceptor -- " +
                "that chain runs before the connected address/TLS handshake exist",
            client.interceptors.none { it is SsrfGuardInterceptor },
        )
    }
}
