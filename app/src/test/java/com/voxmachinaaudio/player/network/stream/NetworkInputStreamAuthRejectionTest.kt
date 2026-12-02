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

package com.voxmachinaaudio.player.network.stream

import com.voxmachinaaudio.player.network.credential.CredentialProvider
import com.voxmachinaaudio.player.network.credential.CredentialProviderRegistry
import com.voxmachinaaudio.player.network.credential.RefreshOutcome
import com.voxmachinaaudio.player.network.security.SsrfGuardInterceptor
import com.voxmachinaaudio.player.network.util.EgressPolicy
import okhttp3.ConnectionPool
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import javax.net.SocketFactory

/**
 * NT-I3 pins — one refresh, one retry, typed abort — for
 * [NetworkInputStream]'s [CredentialProvider] wiring (Native Tongues G0,
 * Clave AB, deliverable b). `memory/proposed/crusade_of_the_native_tongues.md`
 * §G0 deliverable (b); `memory/proposed/campaign_rite_of_the_opened_gate.md`
 * §3 Clave AB.
 *
 * No Robolectric needed — [CredentialProvider] is a plain fake and
 * [NetworkInputStream.open]'s admission check passes MockWebServer's
 * loopback address unconditionally (a1), independent of [EgressPolicy][com.voxmachinaaudio.player.network.util.EgressPolicy]
 * install state.
 *
 * **Construction adapted for R-G1-4 (Native Tongues G1 Gate A):**
 * [NetworkInputStream.open] no longer takes a direct [CredentialProvider]
 * injection — it resolves one via [CredentialProviderRegistry] by serverId.
 * Each test registers its fake provider under a per-test [serverId] in
 * [setUp] and unregisters it in [tearDown]; assertion intent is unchanged
 * from the G0 shape this test file pins.
 */
class NetworkInputStreamAuthRejectionTest {

    private lateinit var server: MockWebServer
    private lateinit var client: OkHttpClient
    private lateinit var serverId: String

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        client = OkHttpClient.Builder()
            .connectTimeout(2, TimeUnit.SECONDS)
            .readTimeout(2, TimeUnit.SECONDS)
            .writeTimeout(2, TimeUnit.SECONDS)
            .build()
        // Unique per test so parallel/sequential test methods never collide
        // on the process-wide registry.
        serverId = "auth-rejection-test-${System.nanoTime()}"
    }

    @After
    fun tearDown() {
        server.shutdown()
        CredentialProviderRegistry.unregister(serverId)
    }

    /** NT-I2 canary — a value that must NEVER appear in an exception message. */
    private val secretHeaderValue = "SECRET_TOKEN_VALUE_12345"

    // =========================================================================
    // Rite of the Walked Seam, Gate 3, cure-wave-3 (P0) — real-chain SSRF
    // refusal infrastructure. MUST-TEST per the campaign brief: a REAL,
    // fully-wired OkHttpClient (addNetworkInterceptor(SsrfGuardInterceptor())
    // + the default BridgeInterceptor, via a genuine Call.execute()), not a
    // hand-rolled Interceptor.Chain stub and not an application interceptor
    // mirroring the interceptor's OWN former shape (the prior version of this
    // test file did the latter — mirroring SsrfGuardInterceptor's retired
    // tag-and-fabricate shape verbatim, which could never have caught THIS
    // P0: BridgeInterceptor stripping that tag, since the mirror never went
    // through a real BridgeInterceptor at all).
    //
    // Technique: [ToggleDns] answers the loopback address for the first N
    // lookups (the calls that must reach the REAL MockWebServer) and a
    // TEST-NET-3 non-LAN literal thereafter (the call that must be refused).
    // [LoopbackRedirectingSocketFactory] then silently redirects the ACTUAL
    // TCP connect to loopback regardless of which address OkHttp's route
    // selector resolved — so SsrfGuardInterceptor's network-interceptor check
    // (`chain.connection()?.route()?.socketAddress?.address`) sees the FAKE
    // non-LAN address and refuses, while the underlying socket genuinely
    // completes a TCP handshake with the real MockWebServer, exactly like a
    // production DNS-rebind/redirect-to-non-LAN hop. Connection pooling is
    // disabled (`ConnectionPool(0, ...)`) so each `client.newCall(...)`
    // forces a fresh route-selection/Dns.lookup — required for [ToggleDns]'s
    // per-call answer to matter (a pooled connection would skip Dns entirely
    // and reuse whichever address the FIRST call resolved).
    //
    // IMPORTANT: the request URL's host must be a HOSTNAME, never an IP
    // literal. OkHttp 5.3.0's `RouteSelector.resetNextInetSocketAddress`
    // short-circuits `Dns.lookup()` entirely when
    // `socketHost.canParseAsIpAddress()` is true, resolving straight to
    // `InetAddress.getByName(socketHost)` instead — so a literal
    // `http://127.0.0.1:.../` URL would never invoke [ToggleDns] at all,
    // silently defeating this whole technique (the guard would then see the
    // REAL loopback address, always-admit it per EgressPolicy's a1, and the
    // request would proceed to the real server — hanging on read-timeout for
    // any call that expected a refusal with nothing enqueued).
    //
    // ALSO IMPORTANT: [NetworkInputStream.open]'s own defense-in-depth
    // pre-flight `EgressPolicy.isAdmitted(url)` call (the URL-only overload,
    // BEFORE any OkHttp `Call` is even constructed) resolves the hostname via
    // a genuine, uncustomizable `InetAddress.getByName` — it does NOT go
    // through the [OkHttpClient]'s configured `Dns` at all, so [ToggleDns]
    // cannot influence it. An unresolvable fake hostname is refused HERE,
    // before the real network-interceptor stack this test targets ever runs
    // — a different refusal message/path than the one under test. `localhost`
    // is used instead: it genuinely, always resolves via real system DNS to
    // the loopback address, so the pre-flight check ADMITS it (a1) exactly
    // as it would in production for a same-host request — while the
    // OkHttpClient's own `Dns` (customized per test as [ToggleDns]) is what
    // actually drives route selection for the real `Call`, letting a later
    // leg's connected address be faked to non-LAN independently of the
    // pre-flight check's own resolution.
    // =========================================================================

    /**
     * @param realTargetAddress the ACTUAL address the real [MockWebServer]
     *   instance is bound to (`InetAddress.getByName(server.hostName)`), not
     *   an assumed [InetAddress.getLoopbackAddress] literal — MockWebServer's
     *   no-arg `start()` does not guarantee an IPv4-vs-IPv6 loopback binding
     *   on every host, and a mismatch there would connect the redirected
     *   socket to a DIFFERENT loopback address than the one actually
     *   listening, manifesting as a read timeout rather than a clean refusal.
     */
    private class LoopbackRedirectingSocketFactory(private val realTargetAddress: InetAddress) : SocketFactory() {
        override fun createSocket(): Socket = object : Socket() {
            override fun connect(endpoint: java.net.SocketAddress, timeout: Int) {
                val port = (endpoint as InetSocketAddress).port
                super.connect(InetSocketAddress(realTargetAddress, port), timeout)
            }
        }
        override fun createSocket(host: String?, port: Int): Socket =
            throw UnsupportedOperationException("test factory: no-arg createSocket only")
        override fun createSocket(host: String?, port: Int, localHost: InetAddress?, localPort: Int): Socket =
            throw UnsupportedOperationException("test factory: no-arg createSocket only")
        override fun createSocket(host: InetAddress?, port: Int): Socket =
            throw UnsupportedOperationException("test factory: no-arg createSocket only")
        override fun createSocket(address: InetAddress?, port: Int, localAddress: InetAddress?, localPort: Int): Socket =
            throw UnsupportedOperationException("test factory: no-arg createSocket only")
    }

    /**
     * Answers the real loopback address for the first [loopbackCallCount]
     * [Dns.lookup] calls (one per `client.newCall(...)`, connection pooling
     * disabled), then [fakeNonLanAddress] for every call after — the shape
     * needed to make an EARLIER leg of a multi-request flow (open, or seek's
     * initial Range request) genuinely reach the real MockWebServer while a
     * LATER leg (an auth-retry) is refused by [SsrfGuardInterceptor].
     */
    private class ToggleDns(
        private val fakeNonLanAddress: InetAddress,
        private val loopbackCallCount: Int = 1,
    ) : Dns {
        private val calls = AtomicInteger(0)
        override fun lookup(hostname: String): List<InetAddress> =
            if (calls.getAndIncrement() < loopbackCallCount) {
                listOf(InetAddress.getLoopbackAddress())
            } else {
                listOf(fakeNonLanAddress)
            }
    }

    /** Builds a REAL, fully-wired [OkHttpClient] whose network interceptor is the
     *  production [SsrfGuardInterceptor] — see this section's own class KDoc. */
    private fun realGuardedClient(dns: Dns): OkHttpClient =
        OkHttpClient.Builder()
            .connectTimeout(2, TimeUnit.SECONDS)
            .readTimeout(2, TimeUnit.SECONDS)
            .writeTimeout(2, TimeUnit.SECONDS)
            .connectionPool(ConnectionPool(0, 1, TimeUnit.NANOSECONDS))
            .dns(dns)
            .socketFactory(LoopbackRedirectingSocketFactory(InetAddress.getByName(server.hostName)))
            .addNetworkInterceptor(SsrfGuardInterceptor())
            .build()

    private class RecordingCredentialProvider(
        private val headerValue: String,
        private val refreshOutcome: RefreshOutcome = RefreshOutcome.NotRefreshable,
    ) : CredentialProvider {
        var currentHeadersCallCount = 0
            private set
        var onAuthRejectedCallCount = 0
            private set

        override fun currentHeaders(): Map<String, String> {
            currentHeadersCallCount++
            return mapOf("Authorization" to "Bearer $headerValue")
        }

        override fun onAuthRejected(): RefreshOutcome {
            onAuthRejectedCallCount++
            return refreshOutcome
        }
    }

    @Test
    fun `DEBUG egress policy admission for localhost URL`() {
        val url = "http://localhost:${server.port}/track.flac"
        println("DEBUG isAdmitted($url) = ${EgressPolicy.isAdmitted(url)}")
        println("DEBUG InetAddress.getByName(localhost) = ${InetAddress.getByName("localhost")}")
    }

    // =========================================================================
    // open() — 401 with provider
    // =========================================================================

    @Test
    fun `open -- 401 then 401 again yields typed AuthRejected with StreamAuthRejectedException, exactly one refresh`() {
        // CURE-WAVE-1 Cure 1 (WS-I4): RED before this cure — this scenario
        // yielded StreamOpenOutcome.NetworkError(cause = StreamAuthRejectedException),
        // indistinguishable at the outcome-TYPE level from a genuine transport
        // failure. GREEN after: a dedicated StreamOpenOutcome.AuthRejected variant.
        server.enqueue(MockResponse().setResponseCode(401))
        server.enqueue(MockResponse().setResponseCode(401))
        val provider = RecordingCredentialProvider(secretHeaderValue)
        CredentialProviderRegistry.register(serverId, provider)

        val outcome = NetworkInputStream.open(
            url = server.url("/track.flac").toString(),
            client = client,
            serverId = serverId,
        )

        assertTrue("expected AuthRejected, got $outcome", outcome is StreamOpenOutcome.AuthRejected)
        val authRejected = outcome as StreamOpenOutcome.AuthRejected
        assertEquals("CURE-WAVE-1 Cure 2: httpCode threaded from the retry response", 401, authRejected.httpCode)
        assertTrue(
            "cause must be StreamAuthRejectedException, got ${authRejected.cause}",
            authRejected.cause is NetworkInputStream.StreamAuthRejectedException,
        )
        assertEquals("exactly one refresh attempt", 1, provider.onAuthRejectedCallCount)
        assertEquals("initial request + exactly one retry", 2, server.requestCount)
        // NT-I2: the secret header value must never leak into the exception message.
        assertFalse(authRejected.cause.message.orEmpty().contains(secretHeaderValue))
    }

    @Test
    fun `open -- 403 then 403 again yields typed AuthRejected with httpCode 403 -- CURE 2 differentiation`() {
        server.enqueue(MockResponse().setResponseCode(403))
        server.enqueue(MockResponse().setResponseCode(403))
        val provider = RecordingCredentialProvider(secretHeaderValue)
        CredentialProviderRegistry.register(serverId, provider)

        val outcome = NetworkInputStream.open(
            url = server.url("/track.flac").toString(),
            client = client,
            serverId = serverId,
        )

        assertTrue("expected AuthRejected, got $outcome", outcome is StreamOpenOutcome.AuthRejected)
        assertEquals(403, (outcome as StreamOpenOutcome.AuthRejected).httpCode)
        assertEquals(401, NetworkInputStream.StreamAuthRejectedException().httpCode)
    }

    @Test
    fun `open -- 401 then success on retry yields Success, headers re-read on the retry`() {
        server.enqueue(MockResponse().setResponseCode(401))
        server.enqueue(
            MockResponse().setResponseCode(200)
                .setHeader("Content-Type", "audio/flac")
                .setBody("FAKE-AUDIO"),
        )
        val provider = RecordingCredentialProvider(secretHeaderValue, RefreshOutcome.Refreshed)
        CredentialProviderRegistry.register(serverId, provider)

        val outcome = NetworkInputStream.open(
            url = server.url("/track.flac").toString(),
            client = client,
            serverId = serverId,
        )

        assertTrue("expected Success, got $outcome", outcome is StreamOpenOutcome.Success)
        (outcome as StreamOpenOutcome.Success).stream.close()
        assertEquals(1, provider.onAuthRejectedCallCount)
        assertEquals("currentHeaders read at least once per attempt", 2, provider.currentHeadersCallCount)

        val initial = server.takeRequest()
        val retry = server.takeRequest()
        assertEquals("Bearer $secretHeaderValue", initial.getHeader("Authorization"))
        assertEquals("Bearer $secretHeaderValue", retry.getHeader("Authorization"))
    }

    @Test
    fun `open -- null serverId preserves today's AuthRequired outcome on 401 -- NT-I5`() {
        server.enqueue(MockResponse().setResponseCode(401).setHeader("WWW-Authenticate", "Basic realm=\"x\""))

        val outcome = NetworkInputStream.open(
            url = server.url("/track.flac").toString(),
            client = client,
            serverId = null,
        )

        assertTrue("expected AuthRequired (unchanged pre-G0 behaviour), got $outcome", outcome is StreamOpenOutcome.AuthRequired)
        assertEquals("no retry when there is no provider", 1, server.requestCount)
    }

    @Test
    fun `open -- serverId with no registered provider preserves AuthRequired outcome on 401 -- registry-miss parity with null`() {
        server.enqueue(MockResponse().setResponseCode(401).setHeader("WWW-Authenticate", "Basic realm=\"x\""))

        val outcome = NetworkInputStream.open(
            url = server.url("/track.flac").toString(),
            client = client,
            // serverId is set (unique per test) but nothing was registered for it.
            serverId = serverId,
        )

        assertTrue("expected AuthRequired -- registry miss is NOT distinguished from null", outcome is StreamOpenOutcome.AuthRequired)
        assertEquals("no retry on a registry miss", 1, server.requestCount)
    }

    // =========================================================================
    // open() — REAL egress refusal through the network-interceptor stack —
    // Rite of the Walked Seam, Gate 3, cure-wave-3 (P0 MUST-TEST). RED before
    // this cure: SsrfGuardInterceptor fabricated a synthetic Response instead
    // of throwing, and OkHttp's BridgeInterceptor (an application interceptor
    // sitting ABOVE every network interceptor) unconditionally rebuilds every
    // response with `.request(networkRequest)` before NetworkInputStream ever
    // sees it — stripping the tag this refusal carried. A real dial to a
    // guard-refused host was therefore reported as a genuine 403, consuming
    // the provider's one refresh+retry and, on the retry ALSO refused,
    // misclassified as a StreamAuthRejectedException auth-rejection FACT — for
    // a request that never reached the network at all. This test drives the
    // REAL production SsrfGuardInterceptor through a REAL, fully-wired
    // OkHttpClient (`addNetworkInterceptor` + the default `BridgeInterceptor`,
    // via `Call.execute()`) — see this file's own "real-chain SSRF refusal
    // infrastructure" section for how a genuine TCP round trip is driven
    // through a refused connected address without a real non-LAN network.
    // =========================================================================

    @Test
    fun `open -- a REAL egress refusal through the network-interceptor stack falls through to Failed, never AuthRejected`() {
        val provider = RecordingCredentialProvider(secretHeaderValue)
        CredentialProviderRegistry.register(serverId, provider)
        val guardedClient = realGuardedClient(ToggleDns(InetAddress.getByName("203.0.113.60"), loopbackCallCount = 0))

        val outcome = NetworkInputStream.open(
            url = "http://localhost:${server.port}/track.flac",
            client = guardedClient,
            serverId = serverId,
        )

        assertTrue(
            "a real network-interceptor SSRF refusal must fall through to plain Failed, " +
                "never AuthRejected/NetworkError, got $outcome",
            outcome is StreamOpenOutcome.Failed,
        )
        assertEquals(0, (outcome as StreamOpenOutcome.Failed).httpCode)
        assertEquals(SsrfGuardInterceptor.REFUSAL_MESSAGE, outcome.reason)
        assertEquals(
            "the guard must refuse before any refresh call",
            0,
            provider.onAuthRejectedCallCount,
        )
        assertEquals(
            "the guard must refuse before chain.proceed() ever reaches the real server",
            0,
            server.requestCount,
        )
    }

    // =========================================================================
    // open() — REAL egress refusal on the RETRY leg — Rite of the Walked
    // Seam, Gate 3, cure-wave-3. Mirrors the test above's real-chain
    // discipline for the RETRY leg specifically: the initial request genuinely
    // reaches the real MockWebServer (a genuine 401), and only the retry's
    // connected address is refused.
    // =========================================================================

    @Test
    fun `open -- a genuine 401 triggers refresh+retry, and a REAL egress refusal on the RETRY falls through to Failed, not AuthRejected`() {
        server.enqueue(MockResponse().setResponseCode(401))
        val provider = RecordingCredentialProvider(secretHeaderValue)
        CredentialProviderRegistry.register(serverId, provider)
        val guardedClient = realGuardedClient(ToggleDns(InetAddress.getByName("203.0.113.61"), loopbackCallCount = 1))

        val outcome = NetworkInputStream.open(
            url = "http://localhost:${server.port}/track.flac",
            client = guardedClient,
            serverId = serverId,
        )

        assertTrue(
            "a REAL egress refusal on the retry leg must fall through to plain Failed, " +
                "never AuthRejected -- it never reached the network at all, got $outcome",
            outcome is StreamOpenOutcome.Failed,
        )
        assertEquals(0, (outcome as StreamOpenOutcome.Failed).httpCode)
        assertEquals("exactly one refresh attempt, from the genuine initial 401", 1, provider.onAuthRejectedCallCount)
        assertEquals("the real server only ever saw the initial request", 1, server.requestCount)
    }

    // =========================================================================
    // seek() — 401 with provider (issueRangeRequestAndSwap's auth-retry block)
    // =========================================================================

    @Test
    fun `seek -- 401 on the Range request retries once then throws StreamAuthRejectedException on repeated rejection`() {
        server.enqueue(MockResponse().setResponseCode(200).setHeader("Content-Type", "audio/flac").setBody("0123456789"))
        server.enqueue(MockResponse().setResponseCode(401))
        server.enqueue(MockResponse().setResponseCode(401))
        val provider = RecordingCredentialProvider(secretHeaderValue)
        CredentialProviderRegistry.register(serverId, provider)

        val outcome = NetworkInputStream.open(
            url = server.url("/track.flac").toString(),
            client = client,
            serverId = serverId,
        )
        assertTrue(outcome is StreamOpenOutcome.Success)
        val stream = (outcome as StreamOpenOutcome.Success).stream
        try {
            val ex = try {
                stream.seek(5L)
                null
            } catch (e: IOException) {
                e
            }
            assertTrue(
                "seek must abort with StreamAuthRejectedException after one refresh+retry, got $ex",
                ex is NetworkInputStream.StreamAuthRejectedException,
            )
            assertFalse((ex as NetworkInputStream.StreamAuthRejectedException).message.orEmpty().contains(secretHeaderValue))
        } finally {
            stream.close()
        }
        // 1 open + 1 seek attempt + 1 seek auth-retry = 3 total requests.
        assertEquals(3, server.requestCount)
        assertEquals(1, provider.onAuthRejectedCallCount)
    }

    @Test
    fun `seek -- a genuine 401 on the Range request retries once, and a REAL egress refusal on that retry does NOT throw StreamAuthRejectedException`() {
        server.enqueue(MockResponse().setResponseCode(200).setHeader("Content-Type", "audio/flac").setBody("0123456789"))
        server.enqueue(MockResponse().setResponseCode(401))
        val provider = RecordingCredentialProvider(secretHeaderValue)
        CredentialProviderRegistry.register(serverId, provider)
        // loopbackCallCount = 2: call 0 (initial open) and call 1 (the genuine
        // 401 on the Range request) reach the real MockWebServer untouched;
        // call 2 (the Range request's own auth-retry) is a REAL egress
        // refusal (see this file's own "real-chain SSRF refusal
        // infrastructure" section).
        val guardedClient = realGuardedClient(ToggleDns(InetAddress.getByName("203.0.113.62"), loopbackCallCount = 2))

        val outcome = NetworkInputStream.open(
            url = "http://localhost:${server.port}/track.flac",
            client = guardedClient,
            serverId = serverId,
        )
        assertTrue(outcome is StreamOpenOutcome.Success)
        val stream = (outcome as StreamOpenOutcome.Success).stream
        try {
            // A REAL egress refusal on the retry falls through to the generic
            // non-206/200 handling below issueRangeRequestAndSwap's auth-retry
            // block, NOT StreamAuthRejectedException — that exception is
            // reserved for a GENUINE repeated rejection, never a refusal that
            // never reached the network.
            val ex = try {
                stream.seek(5L)
                null
            } catch (e: IOException) {
                e
            }
            assertTrue(
                "a REAL egress refusal on the retry leg must never surface as StreamAuthRejectedException, got $ex",
                ex !is NetworkInputStream.StreamAuthRejectedException,
            )
        } finally {
            stream.close()
        }
        assertEquals("exactly one refresh attempt, from the genuine 401", 1, provider.onAuthRejectedCallCount)
    }

    // =========================================================================
    // Mid-stream reconnect — NT-I3: auth-rejection is terminal, does NOT
    // consume the 4x reconnect budget.
    // =========================================================================

    @Test
    fun `mid-stream reconnect -- auth-rejection aborts immediately, does not burn the 4x reconnect budget`() {
        val body = "0123456789ABCDEF" // 16 bytes; truncation delivers 8
        server.dispatcher = object : Dispatcher() {
            val calls = AtomicInteger(0)
            override fun dispatch(request: RecordedRequest): MockResponse {
                return when (calls.getAndIncrement()) {
                    0 -> MockResponse()
                        .setResponseCode(200)
                        .setBody(body)
                        .setSocketPolicy(SocketPolicy.DISCONNECT_DURING_RESPONSE_BODY)
                    // Reconnect attempt 1: rejected.
                    1 -> MockResponse().setResponseCode(401)
                    // Reconnect attempt 1's single retry: rejected again -- terminal.
                    2 -> MockResponse().setResponseCode(401)
                    // Would only be reached if the reconnect loop wrongly continued
                    // to a second attempt (budget violation) -- healthy response so a
                    // wrongly-passing test would surface as byte mismatch, not a hang.
                    else -> MockResponse().setResponseCode(206).setBody(body.substring(8))
                }
            }
        }
        val provider = RecordingCredentialProvider(secretHeaderValue)
        CredentialProviderRegistry.register(serverId, provider)
        val outcome = NetworkInputStream.open(
            url = server.url("/stream.flac").toString(),
            client = client,
            midStreamReconnectBackoffMs = 20L,
            serverId = serverId,
        )
        assertTrue(outcome is StreamOpenOutcome.Success)
        val stream = (outcome as StreamOpenOutcome.Success).stream

        val buf = ByteArray(16)
        val ex = try {
            var total = 0
            while (total < 16) {
                val n = stream.read(buf, total, 16 - total)
                if (n < 0) break
                total += n
            }
            null
        } catch (e: IOException) {
            e
        } finally {
            stream.close()
        }

        assertTrue(
            "mid-stream auth-rejection must surface as StreamAuthRejectedException, got $ex",
            ex is NetworkInputStream.StreamAuthRejectedException,
        )
        assertEquals(
            "auth-rejection is terminal -- exactly ONE reconnect attempt (its own single " +
                "retry included), not the full MID_STREAM_RECONNECT_ATTEMPTS budget",
            3, // initial GET + reconnect attempt + its one auth-retry
            server.requestCount,
        )
        assertEquals("exactly one refresh call, not one per reconnect attempt", 1, provider.onAuthRejectedCallCount)
    }
}
