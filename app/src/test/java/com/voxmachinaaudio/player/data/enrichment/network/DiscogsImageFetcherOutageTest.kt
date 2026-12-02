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
import mockwebserver3.SocketEffect
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import java.net.InetAddress

/**
 * [DiscogsImageFetcher] outage containment — Rite of the Steadfast Courtesy,
 * Gate A / SC-INV-3. `memory/proposed/campaign_rite_of_the_steadfast_courtesy.md`
 * §"Gate A — Discogs raw-IOException containment", A3.
 *
 * Mirrors [DiscogsImageFetcherTest]'s own TLS/loopback-DNS harness verbatim
 * (Antecessor reuse — the SAME allowlisted-host + real-TLS setup, not a new
 * fixture) — injects a raw `java.io.IOException` at the OkHttp transport
 * layer via [SocketEffect.CloseSocket] on [MockResponse.Builder.onRequestStart]
 * (the server closes the TCP socket the instant it accepts the connection,
 * before ever reading the request — the no-response outage case: DNS
 * failure / connect-read timeout / connection reset all manifest to the
 * client the same way, as an uncaught `IOException` out of
 * `executeCancellable()`), and asserts [DiscogsImageFetcher.fetchImageBytes]
 * fails closed to `null` rather than throwing into the caller's composition
 * coroutine (the `DiscogsRemoteThumbnail`/`DiscogsEditionPicker` crash this
 * gate closes).
 */
class DiscogsImageFetcherOutageTest {

    private lateinit var server: MockWebServer
    private lateinit var clientCertificates: HandshakeCertificates

    private val loopbackDns = object : Dns {
        override fun lookup(hostname: String): List<InetAddress> = listOf(InetAddress.getByName("127.0.0.1"))
    }

    @Before
    fun setUp() {
        val heldCertificate = HeldCertificate.Builder()
            .addSubjectAlternativeName("i.discogs.com")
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

    @Test
    fun `SC-INV-3 -- a raw IOException from the underlying OkHttp call is fail-closed to null, never an uncaught throw`() = runTest {
        server.enqueue(
            MockResponse.Builder()
                .onRequestStart(SocketEffect.CloseSocket())
                .build(),
        )

        val result = clientUnderTest().fetchImageBytes(discogsUrl())

        assertNull(
            "an IOException from the fetch must fail closed to null, per fetchImageBytes' own ByteArray? contract",
            result,
        )
    }

    @Test
    fun `SC-INV-3 -- an IOException on the redirect hop's own request is also fail-closed to null`() = runTest {
        server.enqueue(
            MockResponse(code = 307)
                .newBuilder().addHeader("Location", discogsUrl("/real.jpg")).build(),
        )
        // The redirect target's own connection resets before answering --
        // routes through followOneRedirect's own issueRequest call, INSIDE
        // the SAME outer fetchImageBytes-level try/catch (not an
        // issueRequest-only one) proving the wrap transitively covers the
        // redirect hop, per A3's own fix note.
        server.enqueue(
            MockResponse.Builder()
                .onRequestStart(SocketEffect.CloseSocket())
                .build(),
        )

        val result = clientUnderTest().fetchImageBytes(discogsUrl())

        assertNull(result)
        assertEquals("both hops were attempted before the reset closed things out", 2, server.requestCount)
    }
}
