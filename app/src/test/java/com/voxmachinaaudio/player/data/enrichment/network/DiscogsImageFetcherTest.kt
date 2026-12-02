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

package com.voxmachinaaudio.player.data.enrichment.network

import kotlinx.coroutines.test.runTest
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.Dns
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.net.InetAddress

/**
 * [DiscogsImageFetcher] — Final Concordant Ledger build wave, final-delta
 * Veritas remediation (P2 coverage fold). Locks the egress-security
 * branches this class's own P0 (consent, layered separately at the
 * Compose call chain — [DiscogsRemoteThumbnail][com.voxmachinaaudio.player.ui.components.DiscogsRemoteThumbnail])
 * and P1 (suspension contract) remediations carried, at THIS class's own
 * network boundary. Mirrors [CoverArtArchiveClientTest]'s own conventions
 * exactly — all HTTP against a fake [MockWebServer], never the real Discogs
 * CDN.
 *
 * **REAL TLS, not a scheme-string shortcut.** [DiscogsImageFetcher.isAllowedImageUrl]
 * requires `https` on EVERY hop (initial request and the one allowlisted
 * redirect) — a plain-`http` [MockWebServer] cannot exercise that gate at
 * all, so this suite spins up a genuine [HandshakeCertificates] TLS pair
 * (test-only `okhttp-tls` dependency, `app/build.gradle.kts`) and serves the
 * mock server over real HTTPS. A loopback [Dns] override (same technique
 * [CoverArtArchiveClientTest] already uses for its own allowlisted-host
 * tests) lets a request that names `i.discogs.com` actually connect to this
 * local server.
 */
class DiscogsImageFetcherTest {

    private lateinit var server: MockWebServer
    private lateinit var clientCertificates: HandshakeCertificates

    // Resolves EVERY hostname to loopback (i.discogs.com, evil.example.com,
    // localhost alike) — the production isAllowedImageUrl/isAllowedImageHost
    // checks run against the LITERAL hostname string; only DNS resolution is
    // faked, mirroring CoverArtArchiveClientTest's own loopbackDns exactly.
    private val loopbackDns = object : Dns {
        override fun lookup(hostname: String): List<InetAddress> = listOf(InetAddress.getByName("127.0.0.1"))
    }

    @Before
    fun setUp() {
        // A single self-signed certificate valid for both hostnames this
        // suite's own tests name — i.discogs.com (the real allowlisted CDN
        // host) and evil.example.com (the non-allowlisted negative case,
        // which never reaches a TLS handshake at all since the HOST check
        // fails first, but the cert covers it for symmetry/robustness).
        val heldCertificate = HeldCertificate.Builder()
            .addSubjectAlternativeName("i.discogs.com")
            .addSubjectAlternativeName("evil.example.com")
            .build()
        val serverCertificates = HandshakeCertificates.Builder()
            .heldCertificate(heldCertificate)
            .build()
        clientCertificates = HandshakeCertificates.Builder()
            .addTrustedCertificate(heldCertificate.certificate)
            .build()

        server = MockWebServer()
        server.useHttps(serverCertificates.sslSocketFactory())
        server.start()
        EnrichmentHostRateLimiter.resetForTest()
    }

    @After
    fun tearDown() {
        server.close()
    }

    private fun clientUnderTest(): DiscogsImageFetcher = DiscogsImageFetcher(
        client = OkHttpClient.Builder()
            .followRedirects(false)
            .followSslRedirects(false)
            .dns(loopbackDns)
            .sslSocketFactory(clientCertificates.sslSocketFactory(), clientCertificates.trustManager)
            .build(),
    )

    private fun discogsUrl(path: String = "/thumb.jpg"): String = "https://i.discogs.com:${server.port}$path"

    // -- Allowlist / scheme predicate (pure, no I/O) -----------------------

    @Test
    fun `isAllowedImageHost accepts i-discogs-com`() {
        assertTrue(DiscogsImageFetcher.isAllowedImageHost("i.discogs.com"))
    }

    @Test
    fun `isAllowedImageHost rejects an unrelated host`() {
        assertFalse(DiscogsImageFetcher.isAllowedImageHost("evil.example.com"))
    }

    @Test
    fun `isAllowedImageUrl rejects a non-https scheme even on the allowlisted host`() {
        assertFalse(DiscogsImageFetcher.isAllowedImageUrl("http://i.discogs.com/thumb.jpg".toHttpUrl()))
    }

    @Test
    fun `isAllowedImageUrl accepts https plus the allowlisted host`() {
        assertTrue(DiscogsImageFetcher.isAllowedImageUrl("https://i.discogs.com/thumb.jpg".toHttpUrl()))
    }

    // -- P0 twin -- consent is gated at the Compose call chain, NOT here;
    // this class has no consent parameter of its own by design (DiscogsRemoteThumbnail's
    // own KDoc) — no test needed at this layer for that axis.

    // -- [P1, Noosphericus] suspension contract -----------------------------

    @Test
    fun `fetchImageBytes returns null and issues NO request while Host DISCOGS is suspended`() = runTest {
        EnrichmentHostRateLimiter.recordSuspension(EnrichmentHostRateLimiter.Host.DISCOGS, retryAfterMs = 60_000L)

        val result = clientUnderTest().fetchImageBytes(discogsUrl())

        assertNull(result)
        assertEquals(
            "a suspended host must never even attempt the HTTP request",
            0,
            server.requestCount,
        )
    }

    @Test
    fun `a 429 response records suspension and returns null, never retried in-loop`() = runTest {
        server.enqueue(MockResponse(code = 429).newBuilder().addHeader("Retry-After", "5").build())

        val result = clientUnderTest().fetchImageBytes(discogsUrl())

        assertNull(result)
        assertTrue(
            "a 429 must record the suspension so the NEXT caller (isSuspended) skips",
            EnrichmentHostRateLimiter.isSuspended(EnrichmentHostRateLimiter.Host.DISCOGS),
        )
        assertEquals("no in-loop retry -- exactly ONE request for the 429 itself", 1, server.requestCount)
    }

    @Test
    fun `a 503 response also records suspension and returns null`() = runTest {
        server.enqueue(MockResponse(code = 503))

        val result = clientUnderTest().fetchImageBytes(discogsUrl())

        assertNull(result)
        assertTrue(EnrichmentHostRateLimiter.isSuspended(EnrichmentHostRateLimiter.Host.DISCOGS))
        assertEquals(1, server.requestCount)
    }

    // -- Host allowlist ------------------------------------------------------

    @Test
    fun `a non-allowlisted host is refused -- null, no request issued`() = runTest {
        val result = clientUnderTest().fetchImageBytes("https://evil.example.com:${server.port}/thumb.jpg")

        assertNull(result)
        assertEquals(
            "a non-allowlisted host must never be dialed at all",
            0,
            server.requestCount,
        )
    }

    // -- TLS scheme --------------------------------------------------------

    @Test
    fun `a non-https scheme fails closed BEFORE any request`() = runTest {
        val result = clientUnderTest().fetchImageBytes("http://i.discogs.com:${server.port}/thumb.jpg")

        assertNull(result)
        assertEquals(
            "a scheme downgrade must never reach the network at all",
            0,
            server.requestCount,
        )
    }

    // -- Anubis Content-Type fail-closed -------------------------------------

    @Test
    fun `a 200 response with a non-image Content-Type fails closed to null`() = runTest {
        server.enqueue(
            MockResponse(code = 200, body = "<html>are you a robot?</html>")
                .newBuilder().addHeader("Content-Type", "text/html").build(),
        )

        val result = clientUnderTest().fetchImageBytes(discogsUrl())

        assertNull(result)
    }

    @Test
    fun `a missing Content-Type header fails closed to null`() = runTest {
        server.enqueue(MockResponse(code = 200, body = "bytes-of-unknown-type"))

        val result = clientUnderTest().fetchImageBytes(discogsUrl())

        assertNull(result)
    }

    // -- Single-hop allowlisted redirect -------------------------------------

    @Test
    fun `a single allowlisted https redirect to i-discogs-com is followed once and bytes returned`() = runTest {
        server.enqueue(
            MockResponse(code = 307)
                .newBuilder().addHeader("Location", discogsUrl("/real.jpg")).build(),
        )
        server.enqueue(
            MockResponse(code = 200, body = "fake-thumb-bytes")
                .newBuilder().addHeader("Content-Type", "image/jpeg").build(),
        )

        val result = clientUnderTest().fetchImageBytes(discogsUrl())

        assertEquals("fake-thumb-bytes", result?.decodeToString())
        assertEquals(2, server.requestCount)
    }

    @Test
    fun `a SECOND 3xx redirect fails closed -- single-hop only`() = runTest {
        server.enqueue(
            MockResponse(code = 307)
                .newBuilder().addHeader("Location", discogsUrl("/hop2.jpg")).build(),
        )
        // The first hop's own target responds with ANOTHER redirect -- the
        // fail-closed branch [P2, Noosphericus] made explicit.
        server.enqueue(
            MockResponse(code = 302)
                .newBuilder().addHeader("Location", discogsUrl("/hop3.jpg")).build(),
        )

        val result = clientUnderTest().fetchImageBytes(discogsUrl())

        assertNull(result)
        assertEquals(
            "exactly two requests attempted (the original + the one allowed hop); the second hop's own redirect is never followed",
            2,
            server.requestCount,
        )
    }

    @Test
    fun `a redirect to a NON-allowlisted host is refused -- never followed`() = runTest {
        server.enqueue(
            MockResponse(code = 307)
                .newBuilder().addHeader("Location", "https://evil.example.com:${server.port}/thumb.jpg").build(),
        )

        val result = clientUnderTest().fetchImageBytes(discogsUrl())

        assertNull(result)
        assertEquals(1, server.requestCount)
    }

    @Test
    fun `a redirect with a non-https Location is refused -- never followed`() = runTest {
        server.enqueue(
            MockResponse(code = 307)
                .newBuilder().addHeader("Location", "http://i.discogs.com:${server.port}/thumb.jpg").build(),
        )

        val result = clientUnderTest().fetchImageBytes(discogsUrl())

        assertNull(result)
        assertEquals(1, server.requestCount)
    }

    // -- Size bound ----------------------------------------------------------

    @Test
    fun `a body over MAX_IMAGE_BYTES fails closed to null -- bounded, never OOM`() = runTest {
        // Streaming hard bound (readImageBytes' own KDoc) -- the READ itself
        // is the ceiling, so a body genuinely one byte over the limit is
        // sufficient to trip it, no need to construct a multi-megabyte
        // fixture.
        val oversizeBody = "x".repeat((DiscogsImageFetcher.MAX_IMAGE_BYTES + 1).toInt())
        server.enqueue(
            MockResponse(code = 200, body = oversizeBody)
                .newBuilder().addHeader("Content-Type", "image/jpeg").build(),
        )

        val result = clientUnderTest().fetchImageBytes(discogsUrl())

        assertNull(result)
    }

    @Test
    fun `a body AT the bound is accepted -- the ceiling is inclusive, not off-by-one`() = runTest {
        val exactBody = "x".repeat(DiscogsImageFetcher.MAX_IMAGE_BYTES.toInt())
        server.enqueue(
            MockResponse(code = 200, body = exactBody)
                .newBuilder().addHeader("Content-Type", "image/jpeg").build(),
        )

        val result = clientUnderTest().fetchImageBytes(discogsUrl())

        assertEquals(DiscogsImageFetcher.MAX_IMAGE_BYTES.toInt(), result?.size)
    }
}
