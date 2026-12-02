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
import javax.net.ssl.SSLContext
import javax.net.ssl.X509TrustManager

/**
 * End-to-end proof for [TofuHostnameVerifier] — Native Tongues G2, Gate A
 * ("The Divided Trust"), cure wave (Noosphericus P1). `memory/proposed/
 * campaign_rite_of_the_second_tongue.md` §2.5 R-G2-3.
 *
 * The server's certificate deliberately carries a SAN that does NOT match
 * the requested hostname (`wrong-host.example.com` vs `tofu.example.com`) —
 * the dominant homelab self-signed shape this cure exists for. Wired
 * exactly as [com.voxmachinaaudio.player.network.VoxNetworkModule.httpClient]
 * wires it: [TlsTrustLadder] as the `sslSocketFactory`'s trust manager, and
 * [TofuHostnameVerifier] as the `hostnameVerifier`.
 *
 * **[untrustingDelegate] trusts a DECOY certificate, never an EMPTY trust
 * store.** A `X509TrustManager` built from ZERO trust anchors
 * (`HandshakeCertificates.Builder().build().trustManager`) is not a
 * reliable "always refuse cleanly" fixture — on at least one observed
 * TLS-version negotiation path, the JDK's `PKIXValidator` throws an
 * UNCHECKED `RuntimeException` ("the trustAnchors parameter must be
 * non-empty") from inside `checkServerTrusted` instead of the checked
 * `CertificateException` [TlsTrustLadder] catches, escaping as a raw
 * `SSLException` rather than exercising the ladder's own refusal logic at
 * all. Trusting an unrelated decoy certificate keeps the trust-anchor set
 * non-empty while still failing ordinary PKIX chain-building for every cert
 * this suite actually serves — a clean, checked refusal every time.
 */
class TofuHostnameVerifierTest {

    private lateinit var server: MockWebServer
    private lateinit var sanMismatchedCert: HeldCertificate

    private val loopbackDns = object : Dns {
        override fun lookup(hostname: String): List<InetAddress> = listOf(InetAddress.getByName("127.0.0.1"))
    }

    @Before
    fun setUp() {
        TlsTrustLadderRegistry.resetForTest()
        // SAN names a DIFFERENT host than the one every test below requests.
        sanMismatchedCert = HeldCertificate.Builder().addSubjectAlternativeName("wrong-host.example.com").build()
        val serverCertificates = HandshakeCertificates.Builder()
            .heldCertificate(sanMismatchedCert)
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

    private fun requestUrl(): String = "https://tofu.example.com:${server.port}/"

    /** See class KDoc "[untrustingDelegate] trusts a DECOY certificate". */
    private fun untrustingDelegate(): X509TrustManager {
        val decoy = HeldCertificate.Builder().addSubjectAlternativeName("decoy.invalid").build()
        return HandshakeCertificates.Builder().addTrustedCertificate(decoy.certificate).build().trustManager
    }

    private fun clientFor(delegateTrustManager: X509TrustManager): OkHttpClient {
        val ladder = TlsTrustLadder(delegateTrustManager)
        val sslContext = SSLContext.getInstance("TLS")
        sslContext.init(null, arrayOf(ladder), null)
        return OkHttpClient.Builder()
            .dns(loopbackDns)
            .sslSocketFactory(sslContext.socketFactory, ladder)
            .hostnameVerifier(TofuHostnameVerifier())
            .build()
    }

    @Test
    fun `default-trust path still refused -- a CA-trusted but SAN-mismatched, non-enrolled host is refused (no TOFU bypass of hostname checking)`() {
        server.enqueue(MockResponse(body = "ok"))
        // Delegate TRUSTS this exact certificate (simulating "the chain
        // itself validates", rung 1) -- but the SAN still doesn't name the
        // requested host, and this host is NOT enrolled at all.
        val trustingDelegate = HandshakeCertificates.Builder()
            .addTrustedCertificate(sanMismatchedCert.certificate)
            .build()
            .trustManager
        val client = clientFor(trustingDelegate)

        // Rung 1 accepts the CHAIN, but TofuHostnameVerifier's delegate
        // check fails (SAN mismatch) and the registry has no entry for this
        // host at all -- refused, exactly as the default verifier alone
        // would refuse it.
        assertThrows(IOException::class.java) {
            client.newCall(Request.Builder().url(requestUrl()).build()).execute()
        }
    }

    @Test
    fun `pinned path accepted despite SAN mismatch -- an enrolled, TOFU-pinned endpoint is accepted even though the SAN doesn't name it`() {
        server.enqueue(MockResponse(body = "ok"))
        val leafSpki = TlsFingerprint.spkiSha256(sanMismatchedCert.certificate)
        TlsTrustLadderRegistry.registerEnrollment("https://tofu.example.com:${server.port}", "srv-1")
        TlsTrustLadderRegistry.recordPinForTest("tofu.example.com", server.port, leafSpki)
        // Delegate trusts only an unrelated decoy -- the chain itself is
        // untrusted (genuine self-signed), so rung 1 fails and TOFU (rung 2)
        // does the work.
        val client = clientFor(untrustingDelegate())

        client.newCall(Request.Builder().url(requestUrl()).build()).execute().use { response ->
            assertTrue("expected a successful response despite the SAN mismatch", response.isSuccessful)
            assertEquals("ok", response.body!!.string())
        }
    }

    @Test
    fun `unpinned self-signed with SAN mismatch refused -- an untrusted, non-enrolled, SAN-mismatched host is refused`() {
        server.enqueue(MockResponse(body = "ok"))
        // Neither trusted by the delegate NOR enrolled -- out of scope on
        // both axes (trust-manager rung and hostname-verifier fallback
        // alike).
        val client = clientFor(untrustingDelegate())

        assertThrows(IOException::class.java) {
            client.newCall(Request.Builder().url(requestUrl()).build()).execute()
        }
    }
}
