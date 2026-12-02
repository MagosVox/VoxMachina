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

import okhttp3.tls.HeldCertificate
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Before
import org.junit.Test
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import javax.net.ssl.X509TrustManager

/**
 * [TlsTrustLadder] — Native Tongues G2, Gate A ("The Divided Trust"),
 * R-G2-3. `memory/proposed/campaign_rite_of_the_second_tongue.md` §2.5
 * R-G2-3, §3 NT-I5/G2-A, §4 Gate A.
 *
 * Exercises [TlsTrustLadder.checkServerTrustedForHost] directly — the
 * host/port-as-plain-primitives seam factored out of the three JSSE
 * override shapes specifically so this suite does not need a real
 * [java.net.Socket]/[javax.net.ssl.SSLEngine] (that class's own KDoc).
 * End-to-end dispatch through a real [javax.net.ssl.SSLContext]/
 * [okhttp3.OkHttpClient] against a loopback [mockwebserver3.MockWebServer]
 * is covered separately by [TlsTrustLadderMockWebServerTest] — this suite
 * is the fast, fixture-driven proof of the ladder's own four-rung decision
 * logic.
 *
 * **Cure wave (P0-class Veritas finding).** The "distinct ports" group is a
 * regression pin for the cured `(host, port)`-keying semantics — an earlier
 * Gate A shape keyed the registry (and therefore this ladder's lookups) by
 * bare hostname alone. See [TlsTrustLadderRegistry]'s own KDoc for the full
 * account.
 */
class TlsTrustLadderTest {

    @Before
    fun setUp() {
        TlsTrustLadderRegistry.resetForTest()
    }

    @After
    fun tearDown() {
        TlsTrustLadderRegistry.resetForTest()
    }

    private fun trustManagerVerdict(trusts: Boolean, thrown: CertificateException? = null): X509TrustManager =
        object : X509TrustManager {
            override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) = Unit
            override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {
                if (!trusts) throw thrown ?: CertificateException("system trust rejected")
            }
            override fun getAcceptedIssuers(): Array<X509Certificate> = arrayOf()
        }

    private fun selfSignedChain(host: String = "music.example.com"): Array<X509Certificate> {
        val held = HeldCertificate.Builder().addSubjectAlternativeName(host).build()
        return arrayOf(held.certificate)
    }

    // -- Rung 1: system trust succeeds --------------------------------------

    @Test
    fun `rung 1 -- system trust succeeds -- accepts silently with no registry entry at all`() {
        val ladder = TlsTrustLadder(trustManagerVerdict(trusts = true))

        ladder.checkServerTrustedForHost(selfSignedChain(), "RSA", "music.example.com", 443)
        // No exception -- accepted. Nothing was registered, proving rung 1
        // needs no scope lookup at all (NT-I5: zero enrollments never
        // reached the TOFU branch to begin with).
    }

    @Test
    fun `rung 1 -- system trust succeeds -- accepts even when a MISMATCHED pin is registered (rung 1 is unconditional)`() {
        val chain = selfSignedChain()
        TlsTrustLadderRegistry.registerEnrollment("https://music.example.com:443", "srv-1")
        // Seed a pin that does NOT match this chain's leaf -- rung 1 must
        // still win outright; pin logic is never consulted once the system
        // trust chain itself validates.
        TlsTrustLadderRegistry.recordPinForTest("music.example.com", 443, "00:00:00:DOES:NOT:MATCH")
        val ladder = TlsTrustLadder(trustManagerVerdict(trusts = true))

        ladder.checkServerTrustedForHost(chain, "RSA", "music.example.com", 443)
        // No exception -- rung 1 short-circuits before any pin comparison.
    }

    // -- Out of scope: NT-I5 byte-identity ----------------------------------

    @Test
    fun `non-enrolled self-signed host -- refused with the SAME exception system trust threw (no TOFU offered)`() {
        val original = CertificateException("unable to find valid certification path")
        val ladder = TlsTrustLadder(trustManagerVerdict(trusts = false, thrown = original))

        val thrown = assertThrows(CertificateException::class.java) {
            ladder.checkServerTrustedForHost(selfSignedChain(), "RSA", "music.example.com", 443)
        }

        // Same instance, not merely the same type -- proves no typed
        // refusal substitutes for it; the ladder is a pure pass-through for
        // an out-of-scope host (NT-I5).
        assertSame(original, thrown)
    }

    @Test
    fun `null host -- refused with the SAME exception system trust threw (no way to consult scope)`() {
        val original = CertificateException("unable to find valid certification path")
        val ladder = TlsTrustLadder(trustManagerVerdict(trusts = false, thrown = original))

        val thrown = assertThrows(CertificateException::class.java) {
            ladder.checkServerTrustedForHost(selfSignedChain(), "RSA", host = null, port = 443)
        }

        assertSame(original, thrown)
    }

    @Test
    fun `null port -- refused with the SAME exception system trust threw (no way to consult scope)`() {
        val original = CertificateException("unable to find valid certification path")
        val ladder = TlsTrustLadder(trustManagerVerdict(trusts = false, thrown = original))

        val thrown = assertThrows(CertificateException::class.java) {
            ladder.checkServerTrustedForHost(selfSignedChain(), "RSA", host = "music.example.com", port = null)
        }

        assertSame(original, thrown)
    }

    @Test
    fun `empty chain -- refused with the SAME exception system trust threw`() {
        val original = CertificateException("unable to find valid certification path")
        val ladder = TlsTrustLadder(trustManagerVerdict(trusts = false, thrown = original))

        val thrown = assertThrows(CertificateException::class.java) {
            ladder.checkServerTrustedForHost(arrayOf(), "RSA", "music.example.com", 443)
        }

        assertSame(original, thrown)
    }

    // -- Enrolled host: rungs 2-4 --------------------------------------------

    @Test
    fun `rung 2 -- enrolled host, pin matches the leaf SPKI -- accepts`() {
        val chain = selfSignedChain()
        val leafSpki = TlsFingerprint.spkiSha256(chain[0])
        TlsTrustLadderRegistry.registerEnrollment("https://music.example.com:443", "srv-1")
        TlsTrustLadderRegistry.recordPinForTest("music.example.com", 443, leafSpki)
        val ladder = TlsTrustLadder(trustManagerVerdict(trusts = false))

        ladder.checkServerTrustedForHost(chain, "RSA", "music.example.com", 443)
        // No exception -- accepted via the recorded pin.
    }

    @Test
    fun `rung 3 -- enrolled host, no pin recorded yet -- typed PinRequiredException`() {
        val chain = selfSignedChain()
        TlsTrustLadderRegistry.registerEnrollment("https://music.example.com:443", "srv-1")
        val ladder = TlsTrustLadder(trustManagerVerdict(trusts = false))

        val thrown = assertThrows(TlsTrustLadder.PinRequiredException::class.java) {
            ladder.checkServerTrustedForHost(chain, "RSA", "music.example.com", 443)
        }

        assertEquals("srv-1", thrown.serverId)
    }

    @Test
    fun `rung 4 -- enrolled host, pin MISMATCHES the leaf SPKI -- typed PinMismatchException, never a prompt`() {
        val chain = selfSignedChain()
        TlsTrustLadderRegistry.registerEnrollment("https://music.example.com:443", "srv-1")
        TlsTrustLadderRegistry.recordPinForTest("music.example.com", 443, "00:00:00:DOES:NOT:MATCH")
        val ladder = TlsTrustLadder(trustManagerVerdict(trusts = false))

        val thrown = assertThrows(TlsTrustLadder.PinMismatchException::class.java) {
            ladder.checkServerTrustedForHost(chain, "RSA", "music.example.com", 443)
        }

        assertEquals("srv-1", thrown.serverId)
    }

    // -- Distinct ports on the SAME host (cure regression pin) --------------

    @Test
    fun `two enrolled endpoints on the SAME host but DIFFERENT ports are judged independently -- each against ITS OWN pin`() {
        // The field-representative homelab shape the P0 finding was proven
        // against: one NAS, Subsonic on :4533, Jellyfin on :8096, distinct
        // self-signed certs.
        val subsonicChain = selfSignedChain(host = "nas.local")
        val jellyfinChain = selfSignedChain(host = "nas.local") // independently-generated -- different key/SPKI
        val subsonicSpki = TlsFingerprint.spkiSha256(subsonicChain[0])
        val jellyfinSpki = TlsFingerprint.spkiSha256(jellyfinChain[0])

        TlsTrustLadderRegistry.registerEnrollment("https://nas.local:4533", "srv-subsonic")
        TlsTrustLadderRegistry.recordPinForTest("nas.local", 4533, subsonicSpki)
        TlsTrustLadderRegistry.registerEnrollment("https://nas.local:8096", "srv-jellyfin")
        TlsTrustLadderRegistry.recordPinForTest("nas.local", 8096, jellyfinSpki)

        val ladder = TlsTrustLadder(trustManagerVerdict(trusts = false))

        // Each endpoint's own handshake is judged against ITS OWN pin --
        // neither accept throws (the bug this pin catches: the second
        // handshake used to be judged against the FIRST endpoint's pin and
        // throw a wrong-serverId PinMismatchException).
        ladder.checkServerTrustedForHost(subsonicChain, "RSA", "nas.local", 4533)
        ladder.checkServerTrustedForHost(jellyfinChain, "RSA", "nas.local", 8096)
    }

    @Test
    fun `a pin recorded for one port does NOT satisfy a handshake on a DIFFERENT port -- typed refusal carries the CORRECT serverId`() {
        val subsonicChain = selfSignedChain(host = "nas.local")
        val jellyfinChain = selfSignedChain(host = "nas.local")
        val subsonicSpki = TlsFingerprint.spkiSha256(subsonicChain[0])

        TlsTrustLadderRegistry.registerEnrollment("https://nas.local:4533", "srv-subsonic")
        TlsTrustLadderRegistry.recordPinForTest("nas.local", 4533, subsonicSpki)
        // Jellyfin's OWN endpoint is enrolled but has never TOFU-confirmed a
        // pin of its own.
        TlsTrustLadderRegistry.registerEnrollment("https://nas.local:8096", "srv-jellyfin")

        val ladder = TlsTrustLadder(trustManagerVerdict(trusts = false))

        val thrown = assertThrows(TlsTrustLadder.PinRequiredException::class.java) {
            ladder.checkServerTrustedForHost(jellyfinChain, "RSA", "nas.local", 8096)
        }

        // The CORRECT serverId -- srv-jellyfin, never srv-subsonic (the
        // wrong-serverId shape the cured P0 finding proved).
        assertEquals("srv-jellyfin", thrown.serverId)
    }

    // -- R-G2-3 declared widening witness ------------------------------------

    @Test
    fun `declared widening -- a self-signed host that would fail TLS outright today succeeds once enrolled with a matching pin`() {
        // R-G2-3: "a self-signed Subsonic enrollment, which today fails TLS
        // handshake and cannot enroll, gains the same first-contact TOFU
        // path -- a declared, crusade-text-faithful widening". Mechanically
        // identical to the rung-2 test above; kept as its own named case so
        // this exact boundary reads as an explicit witness, not an
        // incidental duplicate.
        val chain = selfSignedChain(host = "subsonic-box.local")
        val leafSpki = TlsFingerprint.spkiSha256(chain[0])
        TlsTrustLadderRegistry.registerEnrollment("https://subsonic-box.local:4533", "srv-subsonic-1")
        TlsTrustLadderRegistry.recordPinForTest("subsonic-box.local", 4533, leafSpki)
        val ladder = TlsTrustLadder(trustManagerVerdict(trusts = false))

        ladder.checkServerTrustedForHost(chain, "RSA", "subsonic-box.local", 4533)
        // No exception -- the previously-unenrollable self-signed host now
        // completes the handshake, exactly the declared widening.
    }
}
