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

package com.voxmachinaaudio.player.network.util

import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.net.InetAddress
import java.net.URL

/**
 * NT-I1 admission-matrix pin for [EgressPolicy] — Native Tongues G0, Clave AB
 * (deliverable a). `memory/proposed/crusade_of_the_native_tongues.md` §G0
 * deliverable (a); `memory/proposed/campaign_rite_of_the_opened_gate.md` §3
 * Clave AB.
 *
 * **Plain-JVM (Native Tongues G0 foundation cure, Architect P1-1).** With
 * [EgressPolicy.install]'s port narrowed to a plain `(String) -> Boolean`
 * oracle, this matrix no longer needs a real [com.voxmachinaaudio.player.data.db.ServerEnrollmentDao] —
 * a `Set<String>`-backed lambda proves the exact same admission decisions.
 * The real DAO binding shape ([EgressPolicy] wired over an in-memory Room
 * database) is pinned separately by
 * [com.voxmachinaaudio.player.network.security.SsrfGuardInterceptorEgressAdmissionTest],
 * the one integration-shaped test across the three admission-matrix classes
 * that still exercises the end-to-end binding.
 *
 * **Address conventions** (mirrors [com.voxmachinaaudio.player.network.security.SsrfGuardInterceptorTest]):
 * `127.0.0.1` = private-space (loopback); `203.0.113.x` (RFC 5737 TEST-NET-3)
 * = a stable non-private sentinel, resolved as an IP literal (no DNS).
 */
class EgressPolicyTest {

    private val loopback: InetAddress = InetAddress.getByName("127.0.0.1")
    private val publicAddress: InetAddress = InetAddress.getByName("203.0.113.10")
    private val enrolledAuthorities = mutableSetOf<String>()

    @Before
    fun setUp() {
        enrolledAuthorities.clear()
        EgressPolicy.resetForTest()
    }

    @After
    fun tearDown() {
        EgressPolicy.resetForTest()
    }

    private fun installOracle() {
        EgressPolicy.install { authority -> authority in enrolledAuthorities }
    }

    private fun enroll(hostAuthority: String) {
        enrolledAuthorities += hostAuthority
    }

    // =========================================================================
    // a1 — private-space admission, unconditional
    // =========================================================================

    @Test
    fun `private-space address is admitted with no dao installed`() {
        assertTrue(EgressPolicy.isAdmitted("http://127.0.0.1:8080/track.flac", loopback))
    }

    @Test
    fun `private-space address is admitted even when enrollment store is empty`() {
        installOracle()
        assertTrue(EgressPolicy.isAdmitted("http://127.0.0.1:8080/track.flac", loopback))
    }

    // =========================================================================
    // a2 — enrolled admission
    // =========================================================================

    @Test
    fun `enrolled HTTPS host with public connected address is admitted via a2`() {
        installOracle()
        enroll(hostAuthority = "https://music.example.com:4040")

        assertTrue(
            "an enrolled HTTPS authority must be admitted regardless of the connected address class",
            EgressPolicy.isAdmitted("https://music.example.com:4040/rest/stream", publicAddress),
        )
    }

    @Test
    fun `unenrolled public host is refused`() {
        installOracle()
        enroll(hostAuthority = "https://music.example.com:4040")

        assertFalse(
            EgressPolicy.isAdmitted("https://not-enrolled.example.com:4040/rest/stream", publicAddress),
        )
    }

    @Test
    fun `enrolled host with a mismatched port is refused -- authority match is exact`() {
        installOracle()
        enroll(hostAuthority = "https://music.example.com:4040")

        assertFalse(
            EgressPolicy.isAdmitted("https://music.example.com:9999/rest/stream", publicAddress),
        )
    }

    @Test
    fun `plain-HTTP enrolled-remote is refused when the connected address is not private-space`() {
        installOracle()
        enroll(hostAuthority = "http://music.example.com:4533")

        assertFalse(
            "plain HTTP enrolled admission requires a private-space connected address " +
                "(enrolled-remote implies HTTPS)",
            EgressPolicy.isAdmitted("http://music.example.com:4533/rest/stream", publicAddress),
        )
    }

    @Test
    fun `plain-HTTP enrolled host IS admitted when the connected address is private-space`() {
        installOracle()
        enroll(hostAuthority = "http://music.example.com:4533")

        assertTrue(
            EgressPolicy.isAdmitted("http://music.example.com:4533/rest/stream", loopback),
        )
    }

    // =========================================================================
    // NT-I5 — empty/uninitialized store degrades to pure a1
    // =========================================================================

    @Test
    fun `zero servers enrolled -- public host refused, byte-identical to pre-G0 LAN-only posture`() {
        installOracle()
        assertFalse(EgressPolicy.isAdmitted("https://anything.example.com/track.flac", publicAddress))
    }

    @Test
    fun `uninitialized EgressPolicy (never installed) refuses a2 without throwing`() {
        assertFalse(EgressPolicy.isAdmitted("https://anything.example.com/track.flac", publicAddress))
    }

    // =========================================================================
    // Malformed input — fail-closed
    // =========================================================================

    @Test
    fun `malformed URL is refused fail-closed`() {
        installOracle()
        assertFalse(EgressPolicy.isAdmitted("not a url", publicAddress))
    }

    @Test
    fun `non-HTTP scheme is refused by the a2 sub-mechanism`() {
        installOracle()
        enroll(hostAuthority = "ftp://music.example.com:21")
        assertFalse(EgressPolicy.isAdmitted("ftp://music.example.com:21/track.flac", publicAddress))
    }

    // =========================================================================
    // authorityOf — exact shape match against ServerEnrollmentEntity.hostAuthority
    // =========================================================================

    @Test
    fun `authorityOf renders scheme plus host plus explicit port, no path or query`() {
        val authority = EgressPolicy.authorityOf(URL("https://music.example.com:4040/rest/stream?id=1"))
        assertEquals("https://music.example.com:4040", authority)
    }

    @Test
    fun `authorityOf omits the port segment when the URL specifies none`() {
        val authority = EgressPolicy.authorityOf(URL("https://music.example.com/rest/stream"))
        assertEquals("https://music.example.com", authority)
    }

    @Test
    fun `authorityOf lower-cases scheme and host but leaves the numeric port untouched`() {
        val authority = EgressPolicy.authorityOf(URL("HTTPS://Music.Example.COM:4040/rest/stream"))
        assertEquals("https://music.example.com:4040", authority)
    }

    @Test
    fun `authorityOf never elides an explicit port even when it matches the scheme default`() {
        val authority = EgressPolicy.authorityOf(URL("https://music.example.com:443/rest/stream"))
        assertEquals(
            "the chosen port rule is explicit-if-present, never elided",
            "https://music.example.com:443",
            authority,
        )
    }

    // =========================================================================
    // Scrutator P1 cure — case-parity: a mixed-case URL admits against a
    // canonically-stored (lower-cased) enrolled row.
    // =========================================================================

    @Test
    fun `mixed-case URL admits against a lower-case-canonical enrolled authority`() {
        installOracle()
        // Simulates a future enroll flow storing the canonical (lower-case)
        // form per EgressPolicy.authorityOf's contract.
        enroll(hostAuthority = EgressPolicy.authorityOf(URL("https://Nas.Local:4040/")))

        assertTrue(
            "a same-host request whose URL happens to differ only in case must still admit",
            EgressPolicy.isAdmitted("https://NAS.local:4040/rest/stream", publicAddress),
        )
        assertTrue(
            EgressPolicy.isAdmitted("https://nas.local:4040/rest/stream", publicAddress),
        )
    }

    // =========================================================================
    // Single-arg overload — DNS-resolving convenience path
    // =========================================================================

    @Test
    fun `single-arg isAdmitted resolves the host and applies the same a1-or-a2 decision`() {
        assertTrue(EgressPolicy.isAdmitted("http://127.0.0.1:8080/track.flac"))
    }

    @Test
    fun `single-arg isAdmitted refuses a malformed URL fail-closed`() {
        assertFalse(EgressPolicy.isAdmitted("not a url"))
    }

    // =========================================================================
    // withProvisionalEnrollmentAdmission — Cure 1 lawful enrollment-window
    // exception (Native Tongues G1 Gate C cure wave).
    // =========================================================================

    @Test
    fun `a not-yet-enrolled host is refused before the provisional window opens`() {
        // No oracle installed at all -- the ordinary "never enrolled" case.
        assertFalse(EgressPolicy.isAdmitted("https://not-yet-enrolled.example.com/rest/ping.view", publicAddress))
    }

    @Test
    fun `a not-yet-enrolled host IS admitted inside its own provisional window`() = runBlocking {
        val authority = EgressPolicy.authorityOf(URL("https://not-yet-enrolled.example.com/"))
        EgressPolicy.withProvisionalEnrollmentAdmission(authority) {
            assertTrue(
                "the exact host under negotiation must be admitted for the duration of the ladder call",
                EgressPolicy.isAdmitted("https://not-yet-enrolled.example.com/rest/ping.view", publicAddress),
            )
        }
    }

    @Test
    fun `the provisional window closes after the block returns — even on success`() = runBlocking {
        val authority = EgressPolicy.authorityOf(URL("https://not-yet-enrolled.example.com/"))
        EgressPolicy.withProvisionalEnrollmentAdmission(authority) { }
        assertFalse(
            "the window must not outlive its own block",
            EgressPolicy.isAdmitted("https://not-yet-enrolled.example.com/rest/ping.view", publicAddress),
        )
    }

    @Test
    fun `the provisional window closes even when the block throws`() = runBlocking {
        val authority = EgressPolicy.authorityOf(URL("https://not-yet-enrolled.example.com/"))
        try {
            EgressPolicy.withProvisionalEnrollmentAdmission(authority) {
                throw IllegalStateException("simulated ladder failure")
            }
        } catch (_: IllegalStateException) {
            // expected
        }
        assertFalse(
            "try/finally must remove the window even on an exception",
            EgressPolicy.isAdmitted("https://not-yet-enrolled.example.com/rest/ping.view", publicAddress),
        )
    }

    @Test
    fun `the provisional window admits ONLY its own authority — a different host stays refused`() = runBlocking {
        val authority = EgressPolicy.authorityOf(URL("https://server-a.example.com/"))
        EgressPolicy.withProvisionalEnrollmentAdmission(authority) {
            assertFalse(
                "the window is per-authority, never a standing bypass for every host",
                EgressPolicy.isAdmitted("https://server-b.example.com/rest/ping.view", publicAddress),
            )
        }
    }

    @Test
    fun `plain-HTTP still requires a private-space connected address inside the provisional window`() = runBlocking {
        val authority = EgressPolicy.authorityOf(URL("http://not-yet-enrolled.example.com/"))
        EgressPolicy.withProvisionalEnrollmentAdmission(authority) {
            assertFalse(
                "the provisional window widens WHICH authorities may reach a2, " +
                    "never HOW a2's own admission rules apply to them",
                EgressPolicy.isAdmitted("http://not-yet-enrolled.example.com/rest/ping.view", publicAddress),
            )
            assertTrue(
                EgressPolicy.isAdmitted("http://not-yet-enrolled.example.com/rest/ping.view", loopback),
            )
        }
    }

    @Test
    fun `two concurrent provisional windows for DIFFERENT hosts do not clobber each other`() = runBlocking {
        val authorityA = EgressPolicy.authorityOf(URL("https://server-a.example.com/"))
        val authorityB = EgressPolicy.authorityOf(URL("https://server-b.example.com/"))
        EgressPolicy.withProvisionalEnrollmentAdmission(authorityA) {
            EgressPolicy.withProvisionalEnrollmentAdmission(authorityB) {
                assertTrue(EgressPolicy.isAdmitted("https://server-a.example.com/rest/ping.view", publicAddress))
                assertTrue(EgressPolicy.isAdmitted("https://server-b.example.com/rest/ping.view", publicAddress))
            }
            // B's window closed; A's is still open (nested, not sibling scoping).
            assertTrue(EgressPolicy.isAdmitted("https://server-a.example.com/rest/ping.view", publicAddress))
            assertFalse(EgressPolicy.isAdmitted("https://server-b.example.com/rest/ping.view", publicAddress))
        }
    }

    @Test
    fun `two concurrent provisional windows for the SAME authority nest -- inner exit does not close outer`() = runBlocking {
        // Cure Clave W-3 (Noosphericus P2): a refcount, not a plain set --
        // two callers racing enroll/editCredentials against the SAME host
        // (e.g. a stray double-tap) must not have the first finisher close
        // the window on the still-in-flight sibling.
        val authority = EgressPolicy.authorityOf(URL("https://shared-host.example.com/"))
        EgressPolicy.withProvisionalEnrollmentAdmission(authority) {
            assertTrue(EgressPolicy.isAdmitted("https://shared-host.example.com/rest/ping.view", publicAddress))
            EgressPolicy.withProvisionalEnrollmentAdmission(authority) {
                assertTrue(
                    "nested window against the same authority must still admit",
                    EgressPolicy.isAdmitted("https://shared-host.example.com/rest/ping.view", publicAddress),
                )
            }
            // Inner window exited -- outer window must still be open.
            assertTrue(
                "the outer caller's window must survive the inner caller's exit",
                EgressPolicy.isAdmitted("https://shared-host.example.com/rest/ping.view", publicAddress),
            )
        }
        // Both closed now.
        assertFalse(EgressPolicy.isAdmitted("https://shared-host.example.com/rest/ping.view", publicAddress))
    }

    // =========================================================================
    // Walked Seam G1 P1-1 / CURE 1 — the a2 provisional-window admission path
    // [com.voxmachinaaudio.player.network.trust.TlsFirstContactInspector]
    // rides, witnessed at the admission-decision layer.
    //
    // Every prior test that reaches TlsFirstContactInspector uses 127.0.0.1,
    // admitted at the a1 loopback shortcut BEFORE the a2 window / port-elision
    // logic runs — so a regression to a literal ":443" admissionUrl would pass
    // every green test. These tests drive a NON-loopback, non-LAN address so a1
    // fails and the a2 window is the ONLY thing that can admit, pinning that the
    // port-elided admissionUrl the inspector builds (via
    // [EgressPolicy.schemeDefaultPortElided]) matches the canonical
    // provisional-window key, AND that a literal ":443" spelling would MISS that
    // key (the regression a loopback-only test cannot see).
    // =========================================================================

    @Test
    fun `a2 window admits the inspector's default-443 admissionUrl -- a literal 443 spelling misses (CURE 1)`() = runBlocking {
        installOracle() // no host enrolled -- the provisional window is the ONLY admission path
        val host = "self-signed-nas.example.com"
        // Exactly the admissionUrl TlsFirstContactInspector.attemptHandshake builds
        // for a :443 endpoint: default port elided.
        val admissionUrl = EgressPolicy.schemeDefaultPortElided("https", host, 443)
        assertEquals("the default :443 port must be elided", "https://$host", admissionUrl)
        // The window is keyed on the canonical authority (portless for :443) --
        // exactly as ServerEnrollmentFacade.maybeTlsFirstContact opens it around
        // the inspect() call.
        val windowKey = EgressPolicy.authorityOf(URL(admissionUrl))

        assertFalse(
            "no provisional window and no enrollment: the non-LAN first-contact address is refused",
            EgressPolicy.isAdmitted(admissionUrl, publicAddress),
        )

        EgressPolicy.withProvisionalEnrollmentAdmission(windowKey) {
            assertTrue(
                "the port-elided admissionUrl must match the canonical window key and be admitted",
                EgressPolicy.isAdmitted(admissionUrl, publicAddress),
            )
            // Regression guard: a naive literal ":443" admissionUrl canonicalizes
            // to "https://host:443" (authorityOf NEVER elides an explicit port),
            // which does NOT match the portless window key -- it would be REFUSED,
            // silently breaking the legitimate remote self-signed TOFU re-probe.
            // schemeDefaultPortElided is precisely what prevents this.
            assertFalse(
                "a literal :443 admissionUrl misses the portless window key -- the regression CURE 1 pins",
                EgressPolicy.isAdmitted("https://$host:443/probe", publicAddress),
            )
        }

        assertFalse(
            "window closed: refused again",
            EgressPolicy.isAdmitted(admissionUrl, publicAddress),
        )
    }

    @Test
    fun `a2 window admits a non-default-port first-contact authority (CURE 1)`() = runBlocking {
        installOracle()
        val host = "self-signed-nas.example.com"
        val admissionUrl = EgressPolicy.schemeDefaultPortElided("https", host, 8443)
        assertEquals("a non-default port must be rendered explicitly", "https://$host:8443", admissionUrl)
        val windowKey = EgressPolicy.authorityOf(URL(admissionUrl))

        assertFalse(EgressPolicy.isAdmitted(admissionUrl, publicAddress))
        EgressPolicy.withProvisionalEnrollmentAdmission(windowKey) {
            assertTrue(
                "a non-default-port HTTPS authority under negotiation must be admitted inside its own window",
                EgressPolicy.isAdmitted(admissionUrl, publicAddress),
            )
        }
        assertFalse(EgressPolicy.isAdmitted(admissionUrl, publicAddress))
    }

    @Test
    fun `resetForTest clears any lingering provisional window`() = runBlocking {
        val authority = EgressPolicy.authorityOf(URL("https://leaked-window.example.com/"))
        // Simulate a window that was never cleanly closed (defensive test-hygiene pin).
        EgressPolicy.withProvisionalEnrollmentAdmission(authority) {
            EgressPolicy.resetForTest()
        }
        assertFalse(EgressPolicy.isAdmitted("https://leaked-window.example.com/rest/ping.view", publicAddress))
    }

    // =========================================================================
    // CURE-WAVE-1 Cure 5 (Noosphericus N-4) — withProvisionalEnrollmentAdmission
    // self-normalizes its authority param via authorityOf, rather than trusting
    // caller canonicalization unchecked. RED before this cure: a mixed-case or
    // explicit-default-port authority registered a window keyed on the
    // NON-canonical string, which isEnrolledAdmitted's canonical-keyed read
    // would never match — silently defeating the window it was opened to grant.
    // =========================================================================

    @Test
    fun `withProvisionalEnrollmentAdmission normalizes a mixed-case, non-canonical authority`() = runBlocking {
        installOracle()
        // A caller passes a non-canonical (mixed-case host, upper-case scheme)
        // authority string directly, rather than the already-canonical output
        // of authorityOf -- the self-check must still open a window the
        // canonical-keyed admission read can find.
        val nonCanonicalAuthority = "HTTPS://Not-Canonical.example.com"
        EgressPolicy.withProvisionalEnrollmentAdmission(nonCanonicalAuthority) {
            assertTrue(
                "a non-canonical authority string must still open a window keyed on " +
                    "its CANONICAL form, so the canonical-keyed admission read finds it",
                EgressPolicy.isAdmitted("https://not-canonical.example.com/rest/ping.view", publicAddress),
            )
        }
        assertFalse(EgressPolicy.isAdmitted("https://not-canonical.example.com/rest/ping.view", publicAddress))
    }

    @Test
    fun `withProvisionalEnrollmentAdmission is a no-op round-trip for an already-canonical authority -- three G3 call sites unaffected`() = runBlocking {
        installOracle()
        val canonicalAuthority = EgressPolicy.authorityOf(URL("https://already-canonical.example.com:8443/"))
        assertEquals("https://already-canonical.example.com:8443", canonicalAuthority)
        EgressPolicy.withProvisionalEnrollmentAdmission(canonicalAuthority) {
            assertTrue(
                EgressPolicy.isAdmitted("https://already-canonical.example.com:8443/rest/ping.view", publicAddress),
            )
        }
    }

    @Test
    fun `withProvisionalEnrollmentAdmission falls back to the raw string on an unparseable authority -- defensive, never throws`() = runBlocking {
        // Malformed input (no scheme) must not crash the caller's own ladder --
        // this cure is belt-and-suspenders self-normalization, not a new
        // validation gate that can fail a legitimate caller.
        var ranBlock = false
        EgressPolicy.withProvisionalEnrollmentAdmission("not a valid authority") {
            ranBlock = true
        }
        assertTrue("the block must still run even when normalization cannot parse the input", ranBlock)
    }
}
