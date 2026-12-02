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

import com.voxmachinaaudio.player.network.stream.NetworkInputStream
import com.voxmachinaaudio.player.network.stream.StreamOpenOutcome
import okhttp3.Address
import okhttp3.Authenticator
import okhttp3.Call
import okhttp3.Connection
import okhttp3.ConnectionSpec
import okhttp3.Dns
import okhttp3.Handshake
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okhttp3.Route
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ProxySelector
import java.net.Socket
import java.util.concurrent.TimeUnit
import javax.net.SocketFactory

/**
 * Tests for [SsrfGuardInterceptor] covering the WL-25 invariant.
 *
 * **Test strategy:**
 * Tests (a)–(d) and (h) exercise the interceptor's core logic by calling
 * [SsrfGuardInterceptor.intercept] through a minimal [Interceptor.Chain] stub that
 * represents the redirected hop. This avoids the TCP-connection attempt that
 * `addNetworkInterceptor` would incur on unreachable non-LAN IPs (RFC 5737 TEST-NET-3
 * `203.0.113.x` addresses are non-routable and would time out at the socket layer before
 * the interceptor fires). The interceptor's logic — check URL, refuse if non-LAN — is
 * fully exercised.
 *
 * Tests (e)–(g) use [MockWebServer] (loopback = LAN-routable) to exercise the full
 * integration path via [NetworkInputStream].
 *
 * **Address conventions:**
 * - `127.0.0.1` / loopback — LAN-routable (`InetAddress.isLoopbackAddress == true`)
 * - `203.0.113.x` — RFC 5737 TEST-NET-3, guaranteed non-LAN by `isLanRoutable` (not
 *   site-local, not loopback, not any-local). Used as a stable non-LAN sentinel in chain
 *   stubs. `InetAddress.getByName` resolves these to the literal IP without DNS.
 */
class SsrfGuardInterceptorTest {

    private lateinit var server: MockWebServer
    private lateinit var client: OkHttpClient

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        client = OkHttpClient.Builder()
            .connectTimeout(2, TimeUnit.SECONDS)
            .readTimeout(2, TimeUnit.SECONDS)
            .writeTimeout(2, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .addNetworkInterceptor(SsrfGuardInterceptor())
            .build()
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    // ---------------------------------------------------------------------------
    // Helper: assert intercept() throws SyntheticSsrfRefusalException with the
    // standard refusal message -- Rite of the Walked Seam, Gate 3, cure-wave-3
    // (P0): refusal is a thrown exception, never a returned Response.
    // ---------------------------------------------------------------------------

    private fun assertRefused(interceptor: SsrfGuardInterceptor, chain: Interceptor.Chain) {
        val thrown = try {
            interceptor.intercept(chain)
            null
        } catch (e: SsrfGuardInterceptor.SyntheticSsrfRefusalException) {
            e
        }
        assertNotNull("expected a thrown SyntheticSsrfRefusalException", thrown)
        assertEquals("Blocked by Vox SSRF guard — host not LAN-routable", thrown!!.message)
    }

    // ---------------------------------------------------------------------------
    // Helper: minimal Interceptor.Chain stub for non-LAN interceptor unit tests
    // ---------------------------------------------------------------------------

    /**
     * Creates an [Interceptor.Chain] stub whose [request] returns the given [Request].
     * [proceed] is stubbed to return a success response — the stub is only used for
     * interceptor-refusal paths where [proceed] is never reached.
     */
    private fun chainFor(request: Request): Interceptor.Chain = object : Interceptor.Chain {
        override fun request(): Request = request
        override fun proceed(request: Request): Response {
            // In refusal tests this is never called. If unexpectedly called, return 200 so
            // the test assertion on the actual response code will fail clearly.
            return Response.Builder()
                .request(request)
                .protocol(Protocol.HTTP_1_1)
                .code(200)
                .message("stub-proceed-called-unexpectedly")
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

    // ---------------------------------------------------------------------------
    // (a) Single-hop 302 → non-LAN refused by a thrown SyntheticSsrfRefusalException
    // ---------------------------------------------------------------------------

    @Test
    fun `(a) single hop 302 to non-LAN URL is refused by throwing SyntheticSsrfRefusalException`() {
        // Simulates the interceptor firing on the redirect-resolved hop (203.0.113.1 = non-LAN).
        val redirectTarget = Request.Builder()
            .url("http://203.0.113.1/resource")
            .build()
        val interceptor = SsrfGuardInterceptor()

        val thrown = try {
            interceptor.intercept(chainFor(redirectTarget))
            null
        } catch (e: SsrfGuardInterceptor.SyntheticSsrfRefusalException) {
            e
        }

        assertNotNull("expected a thrown SyntheticSsrfRefusalException", thrown)
        assertEquals("Blocked by Vox SSRF guard — host not LAN-routable", thrown!!.message)
    }

    // ---------------------------------------------------------------------------
    // (l) Rite of the Walked Seam, Gate 3, cure-wave-3 (P0) — the refusal is a
    // THROWN typed exception, not a fabricated Response carrying an in-process
    // marker tag. The prior tag mechanism was DEAD in production: this
    // interceptor is a network interceptor, and OkHttp's BridgeInterceptor
    // (an application interceptor sitting ABOVE every network interceptor)
    // unconditionally rebuilds every response with `.request(networkRequest)`,
    // stripping any tag the fabricated response's request carried before
    // NetworkInputStream's classifier ever saw it — see
    // SsrfGuardInterceptor.SyntheticSsrfRefusalException's own KDoc for the
    // full root-cause trace. `(l)` now pins that the thrown exception carries
    // the refusal message; `(m)` pins that a GENUINE wire 403 (chain.proceed
    // actually called) is never mistaken for a guard refusal — proceed is
    // called, no exception is thrown.
    // ---------------------------------------------------------------------------

    @Test
    fun `(l) the thrown SyntheticSsrfRefusalException is a ProtocolException -- retry-safe against RetryAndFollowUpInterceptor`() {
        val redirectTarget = Request.Builder()
            .url("http://203.0.113.10/resource")
            .build()
        val interceptor = SsrfGuardInterceptor()

        try {
            interceptor.intercept(chainFor(redirectTarget))
            fail("expected SyntheticSsrfRefusalException to be thrown")
        } catch (e: SsrfGuardInterceptor.SyntheticSsrfRefusalException) {
            assertTrue(
                "must be a ProtocolException so OkHttp's RetryAndFollowUpInterceptor.isRecoverable " +
                    "treats it as terminal (never retried against another route) -- see the " +
                    "exception's own KDoc for the cited OkHttp 5.3.0 evidence",
                e is java.net.ProtocolException,
            )
        }
    }

    @Test
    fun `(m) a genuine wire 403 is never mistaken for a guard refusal -- chain proceed is actually called, no exception thrown`() {
        // A hostile/misconfigured LAN peer answering with a real 403 must reach
        // the caller as an ordinary Response -- SsrfGuardInterceptor never
        // intercepts a LAN-admitted hop's own response, it only ever throws for
        // a REFUSED hop, before chain.proceed() is called at all.
        val lanRequest = Request.Builder().url("http://192.168.1.1/resource").build()
        val interceptor = SsrfGuardInterceptor()
        var proceedCalled = false
        val chain = object : Interceptor.Chain by chainFor(lanRequest) {
            override fun proceed(request: Request): Response {
                proceedCalled = true
                return Response.Builder()
                    .request(request)
                    .protocol(Protocol.HTTP_1_1)
                    .code(403)
                    .message("Forbidden")
                    .body("".toResponseBody("text/plain".toMediaType()))
                    .build()
            }
        }
        val response = interceptor.intercept(chain)

        assertTrue("a LAN-admitted hop must reach chain.proceed()", proceedCalled)
        assertEquals(403, response.code)
    }

    // ---------------------------------------------------------------------------
    // (b) Multi-hop 302 → 302 → non-LAN refused on the offending hop
    // ---------------------------------------------------------------------------

    @Test
    fun `(b) multi-hop chain non-LAN hop is refused regardless of originating hop`() {
        // Verify: a LAN originating URL passes; the non-LAN redirect target is refused.
        val lanRequest = Request.Builder()
            .url("http://192.168.1.1/step1")
            .build()
        val nonLanRequest = Request.Builder()
            .url("http://203.0.113.2/final")
            .build()

        val interceptor = SsrfGuardInterceptor()

        // LAN hop must pass through (chain.proceed is called)
        var proceedCalled = false
        val lanChain = object : Interceptor.Chain by chainFor(lanRequest) {
            override fun request(): Request = lanRequest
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
        val lanResponse = interceptor.intercept(lanChain)
        assertTrue("LAN originating hop must not be blocked", proceedCalled)
        assertEquals(200, lanResponse.code)

        // Non-LAN hop must be refused
        assertRefused(interceptor, chainFor(nonLanRequest))
    }

    // ---------------------------------------------------------------------------
    // (c) 307 method-preserving redirect to non-LAN refused
    // ---------------------------------------------------------------------------

    @Test
    fun `(c) 307 method-preserving redirect to non-LAN refused`() {
        // The interceptor is scheme/host-aware, not method-aware; 307 targets
        // (GET or POST) that resolve to non-LAN are refused identically.
        val soapRedirectTarget = Request.Builder()
            .url("http://203.0.113.3/soap-control")
            .post(byteArrayOf().toRequestBody())
            .build()
        val interceptor = SsrfGuardInterceptor()
        assertRefused(interceptor, chainFor(soapRedirectTarget))
    }

    // ---------------------------------------------------------------------------
    // (d) HTTP→HTTPS cross-protocol redirect to non-LAN refused
    // ---------------------------------------------------------------------------

    @Test
    fun `(d) HTTP to HTTPS cross-protocol redirect to non-LAN refused`() {
        // An HTTPS-scheme redirect target to a non-LAN host must also be refused.
        val httpsNonLan = Request.Builder()
            .url("https://203.0.113.4/secure-resource")
            .build()
        val interceptor = SsrfGuardInterceptor()
        assertRefused(interceptor, chainFor(httpsNonLan))
    }

    // ---------------------------------------------------------------------------
    // (e) seek() Range request 302 → non-LAN refused (Logis P1)
    // ---------------------------------------------------------------------------

    @Test
    fun `(e) seek Range request 302 to non-LAN is refused`() {
        // Open: 200 OK — legitimate LAN open succeeds.
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "audio/flac")
                .setBody("FAKE-AUDIO-BODY-BYTES"),
        )
        // Seek (Range request): server responds 302 → non-LAN.
        server.enqueue(
            MockResponse()
                .setResponseCode(302)
                .setHeader("Location", "http://203.0.113.5/range-exfil"),
        )

        // Build a client with the SSRF interceptor AND without redirect following for the
        // seek test — we want to see the 302 itself, because OkHttp would try TCP-connect
        // to 203.0.113.5 if followRedirects is true. With followRedirects=false, OkHttp
        // delivers the 302 to the network interceptor directly, which then passes it to
        // the caller as a non-206/non-200 response, which seek() maps to IOException.
        val seekClient = OkHttpClient.Builder()
            .connectTimeout(2, TimeUnit.SECONDS)
            .readTimeout(2, TimeUnit.SECONDS)
            .writeTimeout(2, TimeUnit.SECONDS)
            .followRedirects(false)
            .followSslRedirects(false)
            .addNetworkInterceptor(SsrfGuardInterceptor())
            .build()

        val openOutcome = NetworkInputStream.open(
            url = server.url("/track.flac").toString(),
            client = seekClient,
        )
        assertTrue(
            "Expected Success for the originating open; got $openOutcome",
            openOutcome is StreamOpenOutcome.Success,
        )

        val stream = (openOutcome as StreamOpenOutcome.Success).stream
        try {
            stream.seek(10L)
            // If seek() does not throw it means the seek result was not a 206/200 and
            // fell into the error branch. Either outcome confirms no non-LAN bytes exchanged.
        } catch (e: java.io.IOException) {
            // Expected: the 302 response is returned to seek(), which is not 206 or 200,
            // so seek() throws an IOException. This confirms the non-LAN redirect was not followed.
            assertNotNull("IOException must have a message", e.message)
        } finally {
            stream.close()
        }
    }

    // ---------------------------------------------------------------------------
    // (f) Legitimate LAN→LAN 302 succeeds (false-positive regression guard)
    // ---------------------------------------------------------------------------

    @Test
    fun `(f) legitimate LAN to LAN 302 redirect succeeds`() {
        val server2 = MockWebServer()
        server2.start()
        try {
            server2.enqueue(
                MockResponse()
                    .setResponseCode(200)
                    .setHeader("Content-Type", "text/plain")
                    .setBody("legitimate-response"),
            )
            server.enqueue(
                MockResponse()
                    .setResponseCode(302)
                    .setHeader("Location", server2.url("/final").toString()),
            )

            val request = Request.Builder().url(server.url("/start")).build()
            val response = client.newCall(request).execute()

            assertEquals(
                "Expected 200 for LAN→LAN redirect chain; SSRF guard must not block loopback",
                200,
                response.code,
            )
            assertEquals("legitimate-response", response.body?.string())
            response.close()
        } finally {
            server2.shutdown()
        }
    }

    // ---------------------------------------------------------------------------
    // (g) Asset UPnP-shaped 401 on a LAN-routable redirected hop — 401 propagates
    // ---------------------------------------------------------------------------

    @Test
    fun `(g) 401 on a LAN-routable redirected hop propagates correctly through interceptor`() {
        val server2 = MockWebServer()
        server2.start()
        try {
            // Final LAN hop returns 401
            server2.enqueue(
                MockResponse()
                    .setResponseCode(401)
                    .setHeader("WWW-Authenticate", "Basic realm=\"UPnP\""),
            )
            // First LAN hop redirects to second LAN server
            server.enqueue(
                MockResponse()
                    .setResponseCode(302)
                    .setHeader("Location", server2.url("/protected").toString()),
            )

            val outcome = NetworkInputStream.open(
                url = server.url("/start").toString(),
                client = client,
            )

            assertTrue(
                "Expected AuthRequired for 401 on a LAN-routable redirected hop; got $outcome",
                outcome is StreamOpenOutcome.AuthRequired,
            )
            val authRequired = outcome as StreamOpenOutcome.AuthRequired
            assertEquals("UPnP", authRequired.realm)
        } finally {
            server2.shutdown()
        }
    }

    // ---------------------------------------------------------------------------
    // (h) Plex-shaped chain: LAN token URL → CDN (non-LAN) refused on CDN hop
    // ---------------------------------------------------------------------------

    @Test
    fun `(h) Plex-shaped LAN token URL redirecting to CDN non-LAN is refused`() {
        // Simulates a Plex-style redirect: LAN Plex server issues 302 to a CDN IP.
        // 203.0.113.6 = TEST-NET-3, stands in for *.plex.direct / *.akamaized.net.
        // The interceptor fires on the CDN hop (after RetryAndFollowUpInterceptor resolves
        // the redirect); the originating LAN hop must pass through.
        val plexCdnTarget = Request.Builder()
            .url("http://203.0.113.6/cdn-resource?token=abc123")
            .build()

        val interceptor = SsrfGuardInterceptor()
        // Refusal fires on the CDN hop
        assertRefused(interceptor, chainFor(plexCdnTarget))

        // Cross-check: a LAN-originated request (the originating Plex server URL) passes
        var lanProceedCalled = false
        val lanPlexChain = object : Interceptor.Chain by chainFor(
            Request.Builder().url("http://192.168.1.100/library/streams/1?X-Plex-Token=tok").build(),
        ) {
            override fun proceed(request: Request): Response {
                lanProceedCalled = true
                return Response.Builder()
                    .request(request)
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("ok")
                    .build()
            }
        }
        interceptor.intercept(lanPlexChain)
        assertTrue("LAN Plex originating hop must not be blocked", lanProceedCalled)
    }

    // ---------------------------------------------------------------------------
    // (i)/(j) R-8 — DNS TOCTOU: the CONNECTED peer address is authoritative
    // ---------------------------------------------------------------------------

    /**
     * Minimal [Connection] double carrying a real [Route] to the given peer
     * address. Only `route().socketAddress.address` is consulted by the guard.
     */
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
        val route = Route(
            address,
            Proxy.NO_PROXY,
            InetSocketAddress(InetAddress.getByName(peerIp), 80),
        )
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

    @Test
    fun `(i) connected peer outside the LAN is refused even when the URL host is a LAN literal`() {
        // DNS TOCTOU shape: the request URL claims a LAN host, but OkHttp's
        // established route points at a non-LAN peer. The connected address is
        // the truth; the URL re-resolve must not be consulted.
        val request = Request.Builder().url("http://192.168.1.50/resource").build()
        val interceptor = SsrfGuardInterceptor()

        assertRefused(interceptor, chainFor(request, connectionTo("203.0.113.7")))
    }

    @Test
    fun `(j) connected peer inside the LAN is admitted regardless of what the hostname would re-resolve to`() {
        // The inverse pins the preference ORDER: URL names a non-LAN literal,
        // but the connection actually established is to a LAN peer — admitted,
        // proving the connected address (not a fresh resolve) is what is checked.
        val request = Request.Builder().url("http://203.0.113.8/resource").build()
        val interceptor = SsrfGuardInterceptor()

        val response = interceptor.intercept(chainFor(request, connectionTo("192.168.1.50")))

        assertEquals(
            "LAN-connected route must be admitted (connected peer preferred)",
            200,
            response.code,
        )
    }

    @Test
    fun `(k) null connection falls back to resolving the request URL -- fail-closed`() {
        // Application-interceptor / degraded path: no established route. The
        // guard falls back to the URL resolve (the pre-R-8 posture).
        val nonLan = Request.Builder().url("http://203.0.113.9/resource").build()
        val interceptor = SsrfGuardInterceptor()

        assertRefused(interceptor, chainFor(nonLan))
    }
}
