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

import com.voxmachinaaudio.player.network.util.EgressPolicy
import kotlinx.coroutines.runBlocking
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.net.InetAddress
import java.net.ServerSocket

/**
 * [TlsFirstContactInspector] — Native Tongues G2 Gate C wave 2c, deliverable
 * 1/5 (`memory/proposed/campaign_rite_of_the_second_tongue.md` §2.5, §4 Gate
 * C). Real socket I/O against a genuine self-signed [MockWebServer] over
 * loopback — same discipline as [TlsTrustLadderMockWebServerTest] (a fixture-
 * only proof cannot rule out the "does the real JSSE dispatch path actually
 * reach this code" risk).
 */
class TlsFirstContactInspectorTest {

    private lateinit var server: MockWebServer
    private lateinit var heldCertificate: HeldCertificate

    @Before
    fun setUp() {
        EgressPolicy.resetForTest()
        heldCertificate = HeldCertificate.Builder().addSubjectAlternativeName("127.0.0.1").build()
        val serverCertificates = HandshakeCertificates.Builder()
            .heldCertificate(heldCertificate)
            .build()
        server = MockWebServer()
        server.useHttps(serverCertificates.sslSocketFactory())
        server.start()
    }

    @After
    fun tearDown() {
        // Singleton resets run FIRST and unconditionally: MockWebServer.close()
        // is declared to throw IOException, and if it threw before these ran the
        // rawSocketConnector override installed by a test would leak into the
        // next test against the process-wide `TlsFirstContactInspector` singleton.
        EgressPolicy.resetForTest()
        // Central seam reset -- restores the production connector even when a
        // test overrode it and an assertion failed mid-body (this is a
        // process-wide `object` singleton; a leaked override would poison
        // later tests).
        TlsFirstContactInspector.resetRawSocketConnectorForTest()
        server.close()
    }

    @Test
    fun `self-signed leaf -- SelfSigned with a fingerprint matching the served certificate's SPKI`() = runBlocking {
        server.enqueue(MockResponse(body = "unreached")) // never dequeued -- no HTTP request rides the inspector's sockets.

        val result = TlsFirstContactInspector.inspect("127.0.0.1", server.port)

        val expected = TlsFingerprint.spkiSha256(heldCertificate.certificate)
        assertTrue("expected SelfSigned, got $result", result is TlsFirstContactInspector.Result.SelfSigned)
        assertEquals(expected, (result as TlsFirstContactInspector.Result.SelfSigned).spkiSha256)
        // Deliverable 1: no HTTP request ever issued -- the enqueued response
        // is still sitting in the queue (a dequeue would throw if the queue
        // were exhausted by an unexpected second request; the absence of any
        // RecordedRequest is the load-bearing assertion here).
        assertEquals(0, server.requestCount)
    }

    @Test
    fun `unreachable port -- OpsFailure, never misclassified SelfSigned`() = runBlocking {
        // Bind and immediately release an ephemeral port -- nothing listens
        // there, guaranteeing a connection-refused failure distinct from a
        // trust failure.
        val deadPort = ServerSocket(0).use { it.localPort }

        val result = TlsFirstContactInspector.inspect("127.0.0.1", deadPort)

        assertEquals(TlsFirstContactInspector.Result.OpsFailure, result)
    }

    @Test
    fun `bounded overall timeout is a positive, finite ceiling`() {
        assertTrue(TlsFirstContactInspector.overallTimeoutMsForTest() in 1..60_000)
    }

    // ---- Walked Seam G1 re-audit: the admission gate, driven DIRECTLY -------
    //
    // Every socket-dialing test above reaches the inspector over 127.0.0.1,
    // admitted at EgressPolicy's a1 loopback shortcut BEFORE the new a2/window/
    // port-elision gate is ever consulted -- so a regression INSIDE the gate (a
    // reintroduced literal ":443", a scheme typo, or the gate removed) would
    // pass every green socket test above. These drive
    // [TlsFirstContactInspector.resolveAdmittedAddressOrThrow] against a
    // NON-loopback literal (203.0.113.10, TEST-NET-3 -- returned as-is by
    // getByName, never LAN-routable) so a1 cannot mask the a2 path, with no
    // socket dial. EgressPolicy is reset in setUp/tearDown (process-wide
    // singleton).

    @Test
    fun `resolveAdmittedAddressOrThrow -- outside any window and not enrolled, refuses before dial`() {
        // No provisional window, no oracle installed: a2 has nothing to admit
        // against and a1 refuses TEST-NET-3 -- the gate must THROW rather than
        // return an address to dial.
        assertThrows(TlsFirstContactInspector.EgressAdmissionRefusedException::class.java) {
            TlsFirstContactInspector.resolveAdmittedAddressOrThrow(TEST_NET_3_HOST, 443)
        }
    }

    @Test
    fun `resolveAdmittedAddressOrThrow -- inside a provisional enrollment window, admits (maybeTlsFirstContact shape)`() = runBlocking {
        // The maybeTlsFirstContact (windowed, not-yet-enrolled) re-probe shape:
        // a fresh per-authority window is open around the inspect() call. The
        // window key is the PORTLESS authority, so the gate's :443 elision must
        // land on the same string.
        EgressPolicy.withProvisionalEnrollmentAdmission("https://$TEST_NET_3_HOST") {
            val resolved = TlsFirstContactInspector.resolveAdmittedAddressOrThrow(TEST_NET_3_HOST, 443)
            assertEquals(InetAddress.getByName(TEST_NET_3_HOST), resolved)
        }
    }

    @Test
    fun `resolveAdmittedAddressOrThrow -- enrolled with no window, admits (reConfirmPin shape)`() {
        // The reConfirmPin (enrolled, no window) re-probe shape: the a2 oracle
        // answers true for the enrolled authority directly, with no window open.
        EgressPolicy.install { authority -> authority == "https://$TEST_NET_3_HOST" }
        val resolved = TlsFirstContactInspector.resolveAdmittedAddressOrThrow(TEST_NET_3_HOST, 443)
        assertEquals(InetAddress.getByName(TEST_NET_3_HOST), resolved)
    }

    @Test
    fun `a literal colon-443 admission URL would MISS the portless window -- the inspector MUST use the elided form`() = runBlocking {
        // Regression guard: prove the inspector's use of the ELIDED admission
        // form is load-bearing. With the portless window open, port 443 is
        // admitted (the gate returns) -- BUT the literal ":443" spelling of the
        // same endpoint canonicalizes to a DIFFERENT authority than the portless
        // window key and is NOT admitted. So a future reintroduction of a
        // literal ":443" URL inside the gate would flip this endpoint from
        // admitted to refused: the elided form is not cosmetic.
        EgressPolicy.withProvisionalEnrollmentAdmission("https://$TEST_NET_3_HOST") {
            val resolved = TlsFirstContactInspector.resolveAdmittedAddressOrThrow(TEST_NET_3_HOST, 443)
            assertEquals(InetAddress.getByName(TEST_NET_3_HOST), resolved)
            assertFalse(
                "a literal https://host:443 must NOT match the portless provisional-window key -- " +
                    "documenting that the inspector must elide the default port",
                EgressPolicy.isAdmitted("https://$TEST_NET_3_HOST:443", resolved),
            )
        }
    }

    // ---- Walked Seam G1 cure wave 3, ITEM 1: the gate witnessed at the REAL
    //      entrypoint (inspect -> attemptHandshake), not only via the extracted
    //      helper in isolation -------------------------------------------------
    //
    // The helper-driven tests above prove resolveAdmittedAddressOrThrow refuses,
    // but NONE of them drive attemptHandshake, so deleting the gate CALL from
    // attemptHandshake (re-opening the raw-socket SSRF mouth) would leave the
    // whole suite green: the self-signed/unreachable tests ride 127.0.0.1
    // (admitted at a1 BEFORE the gate) and the helper tests bypass attemptHandshake
    // entirely. This test drives the real inspect() path against a non-loopback,
    // unenrolled host and installs a recording socket connector: with the gate in
    // place the connector is NEVER reached (admission throws first, mapped to
    // OpsFailure); were the gate stripped from attemptHandshake, the connector
    // WOULD be reached and dialCount would assert RED. Structural, not
    // timing-based -- no dependency on a black-hole connect burning CONNECT_TIMEOUT_MS.

    @Test
    fun `inspect against a non-loopback unenrolled host refuses before any socket dial -- gate witnessed at attemptHandshake`() = runBlocking {
        var dialCount = 0
        TlsFirstContactInspector.rawSocketConnector = { _, _ ->
            dialCount++
            throw java.io.IOException("test connector -- no real dial permitted")
        }
        // 203.0.113.10 is not loopback (a1 refuses it) and no oracle/window is
        // installed (a2 refuses it), so the ONLY thing that can stop a raw dial
        // is the resolveAdmittedAddressOrThrow gate inside attemptHandshake.
        val result = TlsFirstContactInspector.inspect(TEST_NET_3_HOST, 443)

        assertEquals(
            "a refused admission must classify as OpsFailure, never SelfSigned",
            TlsFirstContactInspector.Result.OpsFailure,
            result,
        )
        assertEquals(
            "the admission gate must refuse BEFORE any socket dial -- a reached connector " +
                "(dialCount > 0) means resolveAdmittedAddressOrThrow was bypassed in attemptHandshake",
            0,
            dialCount,
        )
        // rawSocketConnector is restored centrally in tearDown via
        // resetRawSocketConnectorForTest -- no hand-restore in a finally here.
    }

    // ---- Walked Seam G1 cure wave 3, ITEM 3: scoped refusal-only-class re-check
    //      on the raw first-contact socket. For an ENROLLED host, EgressPolicy's
    //      a2-HTTPS branch admits WITHOUT re-checking the connected address's IP
    //      class -- but this raw socket has no downstream SsrfGuardInterceptor, so
    //      resolveAdmittedAddressOrThrow now refuses a refusal-only class (link-
    //      local / multicast / any-local) even when enrollment would admit it.
    //      getByName returns each IP literal as-is (no DNS), so the resolved
    //      address IS that class. --------------------------------------------------

    @Test
    fun `enrolled host resolving to a link-local address is refused by the raw-socket class-check despite enrollment`() {
        // Enrollment admits the authority (a2 oracle answers true), but the
        // resolved address is link-local -- the raw-socket defense-in-depth must
        // still refuse, even though EgressPolicy.isAdmitted returned true.
        EgressPolicy.install { authority -> authority == "https://$LINK_LOCAL_HOST" }
        assertTrue("precondition: enrollment admits this authority", EgressPolicy.isAdmitted("https://$LINK_LOCAL_HOST", InetAddress.getByName(LINK_LOCAL_HOST)))
        assertThrows(TlsFirstContactInspector.EgressAdmissionRefusedException::class.java) {
            TlsFirstContactInspector.resolveAdmittedAddressOrThrow(LINK_LOCAL_HOST, 443)
        }
    }

    @Test
    fun `enrolled host resolving to a multicast address is refused by the raw-socket class-check despite enrollment`() {
        EgressPolicy.install { authority -> authority == "https://$MULTICAST_HOST" }
        assertThrows(TlsFirstContactInspector.EgressAdmissionRefusedException::class.java) {
            TlsFirstContactInspector.resolveAdmittedAddressOrThrow(MULTICAST_HOST, 443)
        }
    }

    @Test
    fun `enrolled host resolving to a normal public address is NOT refused by the class-check`() {
        // Companion positive: a public remote is not a refusal-only class, so the
        // new class-check leaves it to EgressPolicy.isAdmitted's enrollment verdict
        // exactly as before -- admitted, address returned to dial.
        EgressPolicy.install { authority -> authority == "https://$TEST_NET_3_HOST" }
        val resolved = TlsFirstContactInspector.resolveAdmittedAddressOrThrow(TEST_NET_3_HOST, 443)
        assertEquals(InetAddress.getByName(TEST_NET_3_HOST), resolved)
    }

    @Test
    fun `loopback is NOT a refusal-only class -- still permitted by the raw-socket class-check`() {
        // 127.0.0.1 is admitted at a1 and is NOT multicast/link-local/any-local,
        // so the new class-check must leave it permitted (no enrollment needed).
        val resolved = TlsFirstContactInspector.resolveAdmittedAddressOrThrow("127.0.0.1", 443)
        assertEquals(InetAddress.getByName("127.0.0.1"), resolved)
    }

    private companion object {
        /** TEST-NET-3 (RFC 5737) -- getByName returns it as-is with no DNS and
         *  it is never LAN-routable, so a1 cannot mask the a2 admission path. */
        const val TEST_NET_3_HOST = "203.0.113.10"

        /** IPv4 link-local (APIPA) literal -- getByName returns it as-is; it is a
         *  refusal-only class (the cloud instance-metadata range). */
        const val LINK_LOCAL_HOST = "169.254.169.254"

        /** IPv4 multicast literal (the SSDP group address) -- a refusal-only class. */
        const val MULTICAST_HOST = "239.255.255.250"
    }
}
