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

import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.IOException
import java.net.InetAddress
import java.security.cert.X509Certificate
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.SSLContext
import javax.net.ssl.X509TrustManager

/**
 * End-to-end proof that [TlsTrustLadder] dispatches through the REAL
 * host-aware [javax.net.ssl.X509ExtendedTrustManager] path when wired the
 * SAME way [com.voxmachinaaudio.player.network.VoxNetworkModule.httpClient]
 * wires it (`SSLContext.init` + `OkHttpClient.Builder.sslSocketFactory`) —
 * against a genuine self-signed [MockWebServer], reached over loopback.
 * Native Tongues G2, Gate A ("The Divided Trust"), R-G2-3. `memory/proposed/
 * campaign_rite_of_the_second_tongue.md` §2.5 R-G2-3, Deliverable 3.
 *
 * The pure decision-logic proof (fixture chain, no real socket) lives in
 * [TlsTrustLadderTest]; this suite exists specifically because that class's
 * own KDoc names the risk a fixture-only suite cannot rule out: that
 * `X509ExtendedTrustManager`'s socket/engine overrides are never actually
 * reached by a real [SSLContext] the way the class KDoc claims. A genuine
 * TLS handshake against a real self-signed [okhttp3.tls.HeldCertificate],
 * on plain JVM (no Robolectric/Android runtime), is the proof.
 *
 * **Registration always names the REAL bound port (cure wave).** Every
 * [TlsTrustLadderRegistry.registerEnrollment]/[TlsTrustLadderRegistry.recordPinForTest]
 * call below uses `server.port` (MockWebServer binds an ephemeral port, not
 * 443) — an earlier Gate A shape of these tests registered a portless
 * authority, which happened to still pass under the OLD bare-host-only
 * registry key but would silently mismatch under the cured `(host, port)`
 * key (the registry would resolve the portless string to the https default
 * 443, never matching the server's actual ephemeral port). This is itself a
 * live illustration of why port-in-key was the right fix — a stale test
 * would have gone quietly wrong instead of failing loudly.
 */
class TlsTrustLadderMockWebServerTest {

    private lateinit var server: MockWebServer
    private lateinit var heldCertificate: HeldCertificate

    // Resolves the test's chosen hostname to loopback so the request URL can
    // name a real-looking authority while actually connecting to the local
    // MockWebServer -- same technique DiscogsImageFetcherTest already uses.
    private val loopbackDns = object : Dns {
        override fun lookup(hostname: String): List<InetAddress> = listOf(InetAddress.getByName("127.0.0.1"))
    }

    @Before
    fun setUp() {
        TlsTrustLadderRegistry.resetForTest()
        heldCertificate = HeldCertificate.Builder().addSubjectAlternativeName("tofu.example.com").build()
        val serverCertificates = HandshakeCertificates.Builder()
            .heldCertificate(heldCertificate)
            .build()
        server = MockWebServer()
        server.useHttps(serverCertificates.sslSocketFactory())
        server.start()
    }

    @After
    fun tearDown() {
        server.close()
        TlsTrustLadderRegistry.resetForTest()
    }

    /** Trusts only an unrelated DECOY certificate -- simulates "system/
     *  public-CA trust fails for this self-signed certificate" without
     *  touching the real platform CA store from a unit test. **Never an
     *  EMPTY trust store** (cure wave, Logis-accepted follow-up): a
     *  `X509TrustManager` built from ZERO trust anchors
     *  (`HandshakeCertificates.Builder().build().trustManager`) is not a
     *  reliable "always refuse cleanly" fixture -- on at least one observed
     *  TLS-version negotiation path, the JDK's `PKIXValidator` throws an
     *  UNCHECKED `RuntimeException` ("the trustAnchors parameter must be
     *  non-empty") from inside `checkServerTrusted` instead of the checked
     *  `CertificateException` [TlsTrustLadder] catches, escaping as a raw
     *  `SSLException` rather than exercising the ladder's own refusal logic
     *  at all (first observed and cured in
     *  [TofuHostnameVerifierTest.untrustingDelegate] -- same fix, applied
     *  here for the same latent fragility). A non-empty anchor set trusting
     *  a decoy keeps every JDK/TLS-version path on the clean, checked
     *  refusal branch. */
    private fun systemTrustOnlyDelegate(): X509TrustManager {
        val decoy = HeldCertificate.Builder().addSubjectAlternativeName("decoy.invalid").build()
        return HandshakeCertificates.Builder().addTrustedCertificate(decoy.certificate).build().trustManager
    }

    private fun clientFor(delegate: X509TrustManager): OkHttpClient {
        val ladder = TlsTrustLadder(delegate)
        val sslContext = SSLContext.getInstance("TLS")
        sslContext.init(null, arrayOf(ladder), null)
        // The SAME sslSocketFactory(SSLSocketFactory, X509TrustManager)
        // wiring shape VoxNetworkModule.httpClient uses.
        return OkHttpClient.Builder()
            .dns(loopbackDns)
            .sslSocketFactory(sslContext.socketFactory, ladder)
            .build()
    }

    private fun requestUrl(port: Int = server.port): String = "https://tofu.example.com:$port/"

    /**
     * Counts invocations of [checkServerTrusted] — used by the reused-
     * pooled-connection rung test below to prove OkHttp's connection reuse
     * skips a fresh TLS handshake (and therefore never re-invokes
     * [TlsTrustLadder], which only ever runs from inside a handshake).
     * Delegates every call to [inner] so the counting wrapper never changes
     * the underlying trust verdict.
     */
    private class CountingTrustManager(private val inner: X509TrustManager) : X509TrustManager {
        val checkServerTrustedCount = AtomicInteger(0)

        override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) {
            inner.checkClientTrusted(chain, authType)
        }

        override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {
            checkServerTrustedCount.incrementAndGet()
            inner.checkServerTrusted(chain, authType)
        }

        override fun getAcceptedIssuers(): Array<X509Certificate> = inner.acceptedIssuers
    }

    private fun causeChainContains(thrown: Throwable, type: Class<out Throwable>): Boolean {
        var cause: Throwable? = thrown
        while (cause != null) {
            if (type.isInstance(cause)) return true
            cause = cause.cause
        }
        return false
    }

    @Test
    fun `non-enrolled loopback authority -- handshake fails exactly as system trust would (no TOFU offered)`() {
        server.enqueue(MockResponse(body = "ok"))
        val client = clientFor(systemTrustOnlyDelegate())

        // No registerEnrollment call at all -- this host is out of TOFU
        // scope; the failure must be an ordinary TLS trust failure, not a
        // typed ladder refusal (NT-I5: identical to no custom trust manager
        // being installed at all).
        val thrown = assertThrows(IOException::class.java) {
            client.newCall(Request.Builder().url(requestUrl()).build()).execute()
        }
        assertTrue(
            "must NOT surface either typed ladder refusal for an out-of-scope host",
            !causeChainContains(thrown, TlsTrustLadder.PinRequiredException::class.java) &&
                !causeChainContains(thrown, TlsTrustLadder.PinMismatchException::class.java),
        )
    }

    @Test
    fun `enrolled loopback authority, no pin yet -- rung 3 typed refusal reaches the OkHttp caller`() {
        server.enqueue(MockResponse(body = "ok"))
        TlsTrustLadderRegistry.registerEnrollment("https://tofu.example.com:${server.port}", "srv-loopback-1")
        val client = clientFor(systemTrustOnlyDelegate())

        val thrown = assertThrows(IOException::class.java) {
            client.newCall(Request.Builder().url(requestUrl()).build()).execute()
        }
        assertTrue(
            "expected TlsTrustLadder.PinRequiredException in the cause chain",
            causeChainContains(thrown, TlsTrustLadder.PinRequiredException::class.java),
        )
    }

    @Test
    fun `enrolled loopback authority, matching pin -- rung 2 accepts and the request completes`() {
        server.enqueue(MockResponse(body = "ok"))
        val leafSpki = TlsFingerprint.spkiSha256(heldCertificate.certificate)
        TlsTrustLadderRegistry.registerEnrollment("https://tofu.example.com:${server.port}", "srv-loopback-1")
        TlsTrustLadderRegistry.recordPinForTest("tofu.example.com", server.port, leafSpki)
        val client = clientFor(systemTrustOnlyDelegate())

        client.newCall(Request.Builder().url(requestUrl()).build()).execute().use { response ->
            assertTrue("expected a successful response once TOFU-accepted", response.isSuccessful)
            assertEquals("ok", response.body!!.string())
        }
    }

    @Test
    fun `enrolled loopback authority, mismatched pin -- rung 4 typed refusal, never a silent accept`() {
        server.enqueue(MockResponse(body = "ok"))
        TlsTrustLadderRegistry.registerEnrollment("https://tofu.example.com:${server.port}", "srv-loopback-1")
        TlsTrustLadderRegistry.recordPinForTest("tofu.example.com", server.port, "00:00:00:00:DOES:NOT:MATCH")
        val client = clientFor(systemTrustOnlyDelegate())

        val thrown = assertThrows(IOException::class.java) {
            client.newCall(Request.Builder().url(requestUrl()).build()).execute()
        }
        assertTrue(
            "expected TlsTrustLadder.PinMismatchException in the cause chain",
            causeChainContains(thrown, TlsTrustLadder.PinMismatchException::class.java),
        )
    }

    // -- Two-server, two-port, two-cert end-to-end (cure regression pin,
    // Logis P2 request) --------------------------------------------------

    @Test
    fun `two loopback MockWebServer instances at DIFFERENT ports, DIFFERENT certs -- each judged against its OWN pin, never confused`() {
        // Two independent MockWebServer instances bind two distinct ephemeral
        // ports naturally -- the real-world "NAS running Subsonic + Jellyfin
        // on different ports" shape, reproduced end to end over loopback.
        val secondCert = HeldCertificate.Builder().addSubjectAlternativeName("tofu.example.com").build()
        val secondCertificates = HandshakeCertificates.Builder().heldCertificate(secondCert).build()
        val secondServer = MockWebServer()
        try {
            secondServer.useHttps(secondCertificates.sslSocketFactory())
            secondServer.start()
            secondServer.enqueue(MockResponse(body = "second"))
            server.enqueue(MockResponse(body = "first"))

            val firstSpki = TlsFingerprint.spkiSha256(heldCertificate.certificate)
            val secondSpki = TlsFingerprint.spkiSha256(secondCert.certificate)
            TlsTrustLadderRegistry.registerEnrollment("https://tofu.example.com:${server.port}", "srv-first")
            TlsTrustLadderRegistry.recordPinForTest("tofu.example.com", server.port, firstSpki)
            TlsTrustLadderRegistry.registerEnrollment("https://tofu.example.com:${secondServer.port}", "srv-second")
            TlsTrustLadderRegistry.recordPinForTest("tofu.example.com", secondServer.port, secondSpki)

            val client = clientFor(systemTrustOnlyDelegate())

            client.newCall(Request.Builder().url(requestUrl(server.port)).build()).execute().use { response ->
                assertTrue(response.isSuccessful)
                assertEquals("first", response.body!!.string())
            }
            client.newCall(Request.Builder().url(requestUrl(secondServer.port)).build()).execute().use { response ->
                assertTrue(response.isSuccessful)
                assertEquals("second", response.body!!.string())
            }
        } finally {
            secondServer.close()
        }
    }

    // -- Gate A named carry (Native Tongues G2 Gate C wave 1): reused-pooled-
    // connection rung test -------------------------------------------------

    @Test
    fun `reused pooled connection does not re-invoke the trust manager -- a NEW connection after a pin change re-evaluates`() {
        server.enqueue(MockResponse(body = "first"))
        server.enqueue(MockResponse(body = "second"))
        val leafSpki = TlsFingerprint.spkiSha256(heldCertificate.certificate)
        TlsTrustLadderRegistry.registerEnrollment("https://tofu.example.com:${server.port}", "srv-loopback-1")
        TlsTrustLadderRegistry.recordPinForTest("tofu.example.com", server.port, leafSpki)

        val pooledCounting = CountingTrustManager(systemTrustOnlyDelegate())
        val pooledClient = clientFor(pooledCounting)

        // First request: a fresh connection performs exactly one handshake,
        // invoking the trust manager exactly once.
        pooledClient.newCall(Request.Builder().url(requestUrl()).build()).execute().use { response ->
            assertTrue(response.isSuccessful)
            assertEquals("first", response.body!!.string())
        }
        assertEquals(
            "the first request's handshake must invoke the trust manager exactly once",
            1,
            pooledCounting.checkServerTrustedCount.get(),
        )

        // Second request on the SAME OkHttpClient (same ConnectionPool, same
        // host/port) -- OkHttp reuses the already-established, already-
        // verified TLS connection. No new handshake occurs, so the trust
        // manager is NOT re-invoked. This documents the pooled-connection
        // reality Gate C's own named carry exists to close: a pin change
        // does not retroactively re-judge a connection already accepted
        // under a prior pin -- per-endpoint pool eviction on pin change is
        // therefore load-bearing, not defensive belt-and-suspenders.
        pooledClient.newCall(Request.Builder().url(requestUrl()).build()).execute().use { response ->
            assertTrue(response.isSuccessful)
            assertEquals("second", response.body!!.string())
        }
        assertEquals(
            "a reused pooled connection must NOT re-invoke the trust manager for the second request",
            1,
            pooledCounting.checkServerTrustedCount.get(),
        )

        // Now simulate a pin change (cert rotation) and force a NEW
        // connection via a FRESH OkHttpClient (its own empty ConnectionPool
        // cannot reuse the prior client's socket) -- this gives the ladder a
        // genuine new handshake, and it must re-evaluate against the CURRENT
        // registry state, never a cached verdict from the first client.
        server.enqueue(MockResponse(body = "third"))
        TlsTrustLadderRegistry.recordPinForTest("tofu.example.com", server.port, "00:00:00:00:DOES:NOT:MATCH")
        val freshCounting = CountingTrustManager(systemTrustOnlyDelegate())
        val freshClient = clientFor(freshCounting)
        val thrown = assertThrows(IOException::class.java) {
            freshClient.newCall(Request.Builder().url(requestUrl()).build()).execute()
        }
        assertTrue(
            "a NEW connection after a pin change must re-evaluate the ladder and hit the mismatch rung",
            causeChainContains(thrown, TlsTrustLadder.PinMismatchException::class.java),
        )
        assertEquals(
            "the new connection's own handshake must invoke ITS trust manager exactly once",
            1,
            freshCounting.checkServerTrustedCount.get(),
        )
    }
}
