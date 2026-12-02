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
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.net.InetAddress

/**
 * (a3) Plex cloud-rendezvous admission matrix for [EgressPolicy] — Native
 * Tongues G4 Gate A ("The Warded Gate"), `memory/proposed/
 * campaign_rite_of_the_guarded_tongue.md` §3/§4, GT-1/GT-7.
 *
 * Companion to [EgressPolicyTest] (a1/a2) — this class covers ONLY the third
 * sub-mechanism, [EgressPolicy.isPlexRendezvousHost] and its wiring into
 * [EgressPolicy.isAdmitted]. Plain-JVM, mirrors [EgressPolicyTest]'s own
 * lambda-oracle idiom (no Robolectric/Room needed — [EgressPolicy.installPlexLaneOracle]'s
 * port is a narrow `() -> Boolean` function).
 */
class EgressPolicyPlexRendezvousTest {

    private val publicAddress: InetAddress = InetAddress.getByName("203.0.113.10")

    @Before
    fun setUp() {
        EgressPolicy.resetForTest()
    }

    @After
    fun tearDown() {
        EgressPolicy.resetForTest()
    }

    // =========================================================================
    // isPlexRendezvousHost — the suffix-family matcher, in isolation
    // =========================================================================

    @Test
    fun `plex-tv is admitted -- exact match`() {
        assertTrue(EgressPolicy.isPlexRendezvousHost("plex.tv"))
    }

    @Test
    fun `plex-tv match is case-insensitive`() {
        assertTrue(EgressPolicy.isPlexRendezvousHost("Plex.TV"))
        assertTrue(EgressPolicy.isPlexRendezvousHost("PLEX.TV"))
    }

    @Test
    fun `a subdomain of plex-tv is refused -- exact match only, no wildcard for this host`() {
        assertFalse(EgressPolicy.isPlexRendezvousHost("www.plex.tv"))
        assertFalse(EgressPolicy.isPlexRendezvousHost("app.plex.tv"))
    }

    @Test
    fun `a plex-direct subdomain is admitted -- dot-anchored suffix`() {
        assertTrue(EgressPolicy.isPlexRendezvousHost("nas1234.plex.direct"))
        assertTrue(EgressPolicy.isPlexRendezvousHost("a.b.c.plex.direct"))
    }

    @Test
    fun `plex-direct match is case-insensitive`() {
        assertTrue(EgressPolicy.isPlexRendezvousHost("NAS1234.PLEX.DIRECT"))
    }

    @Test
    fun `evilplex-direct is refused -- no leading dot before plex-direct`() {
        assertFalse(
            "a lookalike host with no dot anchor before the suffix must never match",
            EgressPolicy.isPlexRendezvousHost("evilplex.direct"),
        )
    }

    @Test
    fun `plex-direct-evil-com is refused -- suffix is anchored at the end of the host`() {
        assertFalse(
            "plex.direct appearing as a PREFIX, not a suffix, must never match",
            EgressPolicy.isPlexRendezvousHost("plex.direct.evil.com"),
        )
    }

    @Test
    fun `an unrelated host is refused`() {
        assertFalse(EgressPolicy.isPlexRendezvousHost("music.example.com"))
        assertFalse(EgressPolicy.isPlexRendezvousHost("plex.tv.evil.com"))
    }

    // =========================================================================
    // clients.plex.tv -- GT-D4 (Regent-ruled 2026-08-31 option (a)) widening.
    // Exact host match ONLY, never a general *.plex.tv wildcard (charter's
    // bounded-family discipline).
    // =========================================================================

    @Test
    fun `clients-plex-tv is admitted -- exact match`() {
        assertTrue(EgressPolicy.isPlexRendezvousHost("clients.plex.tv"))
    }

    @Test
    fun `clients-plex-tv match is case-insensitive`() {
        assertTrue(EgressPolicy.isPlexRendezvousHost("Clients.Plex.TV"))
        assertTrue(EgressPolicy.isPlexRendezvousHost("CLIENTS.PLEX.TV"))
    }

    @Test
    fun `clients-plex-tv-evil-com is refused -- the literal appearing as a PREFIX is not a full-host match`() {
        assertFalse(
            "clients.plex.tv followed by more host label components must never match the exact literal",
            EgressPolicy.isPlexRendezvousHost("clients.plex.tv.evil.com"),
        )
    }

    @Test
    fun `evilclients-plex-tv is refused -- no leading-dot boundary before the literal`() {
        assertFalse(
            "a lookalike host with no dot anchor before clients.plex.tv must never match",
            EgressPolicy.isPlexRendezvousHost("evilclients.plex.tv"),
        )
    }

    @Test
    fun `foo-clients-plex-tv is refused -- exact match only, no wildcard subdomain admission`() {
        assertFalse(
            "a genuine SUBDOMAIN of clients.plex.tv must still be refused -- this is an exact " +
                "literal, never a general *.plex.tv (or *.clients.plex.tv) wildcard",
            EgressPolicy.isPlexRendezvousHost("foo.clients.plex.tv"),
        )
    }

    @Test
    fun `clients-plex-tv over HTTPS is admitted when the lane oracle reports a Plex enrollment exists`() {
        EgressPolicy.installPlexLaneOracle { true }
        assertTrue(EgressPolicy.isAdmitted("https://clients.plex.tv/api/v2/auth/nonce", publicAddress))
    }

    @Test
    fun `clients-plex-tv over HTTPS is refused when no Plex lane oracle is installed`() {
        assertFalse(EgressPolicy.isAdmitted("https://clients.plex.tv/api/v2/auth/nonce", publicAddress))
    }

    @Test
    fun `plain-HTTP to clients-plex-tv is refused even when the lane oracle reports an enrollment`() {
        EgressPolicy.installPlexLaneOracle { true }
        assertFalse(
            "a3 admits clients.plex.tv over HTTPS only, same as plex.tv/plex.direct",
            EgressPolicy.isAdmitted("http://clients.plex.tv/api/v2/auth/nonce", publicAddress),
        )
    }

    @Test
    fun `clients-plex-tv lookalikes are refused even when the lane oracle reports an enrollment`() {
        EgressPolicy.installPlexLaneOracle { true }
        assertFalse(EgressPolicy.isAdmitted("https://clients.plex.tv.evil.com/api/v2/auth/nonce", publicAddress))
        assertFalse(EgressPolicy.isAdmitted("https://evilclients.plex.tv/api/v2/auth/nonce", publicAddress))
        assertFalse(EgressPolicy.isAdmitted("https://foo.clients.plex.tv/api/v2/auth/nonce", publicAddress))
    }

    // =========================================================================
    // isAdmitted -- a3 wiring: HTTPS-only, condition (i) lane-existence
    // =========================================================================

    @Test
    fun `plex-tv over HTTPS is refused when no Plex lane oracle is installed`() {
        assertFalse(EgressPolicy.isAdmitted("https://plex.tv/api/v2/resources", publicAddress))
    }

    @Test
    fun `plex-tv over HTTPS is refused when the lane oracle reports zero Plex enrollments`() {
        EgressPolicy.installPlexLaneOracle { false }
        assertFalse(EgressPolicy.isAdmitted("https://plex.tv/api/v2/resources", publicAddress))
    }

    @Test
    fun `plex-tv over HTTPS is admitted when the lane oracle reports a Plex enrollment exists`() {
        EgressPolicy.installPlexLaneOracle { true }
        assertTrue(EgressPolicy.isAdmitted("https://plex.tv/api/v2/resources", publicAddress))
    }

    @Test
    fun `a plex-direct host over HTTPS is admitted when the lane oracle reports a Plex enrollment exists`() {
        EgressPolicy.installPlexLaneOracle { true }
        assertTrue(EgressPolicy.isAdmitted("https://nas1234.plex.direct/library/parts/1/file", publicAddress))
    }

    @Test
    fun `plain-HTTP to plex-tv is refused even when the lane oracle reports an enrollment -- a3 is HTTPS-only`() {
        EgressPolicy.installPlexLaneOracle { true }
        assertFalse(
            "a3 admits plex.tv/plex.direct over HTTPS only -- plain HTTP is never admitted through this family",
            EgressPolicy.isAdmitted("http://plex.tv/api/v2/resources", publicAddress),
        )
    }

    @Test
    fun `a lookalike host is refused even when the lane oracle reports an enrollment`() {
        EgressPolicy.installPlexLaneOracle { true }
        assertFalse(
            "the lane-existence oracle widens WHO may reach a3, never WHICH hosts a3 admits",
            EgressPolicy.isAdmitted("https://evilplex.direct/library/parts/1/file", publicAddress),
        )
    }

    @Test
    fun `an unrelated public host stays refused even when the lane oracle reports an enrollment`() {
        EgressPolicy.installPlexLaneOracle { true }
        assertFalse(EgressPolicy.isAdmitted("https://not-plex.example.com/track.flac", publicAddress))
    }

    // =========================================================================
    // W-A5 (Gate A cure wave, Noosphericus P2) -- pin matcher edge cases
    // =========================================================================

    @Test
    fun `userinfo trick is refused -- the host component is evil-com, not plex-tv`() {
        EgressPolicy.installPlexLaneOracle { true }
        assertFalse(
            "URL parsing resolves the HOST to what follows '@', never the userinfo before it -- " +
                "a URL claiming plex.tv as userinfo must still be judged on its real host",
            EgressPolicy.isAdmitted("https://plex.tv@evil.com/", publicAddress),
        )
    }

    @Test
    fun `path injection is refused -- plex-tv appearing inside the PATH is not the host`() {
        EgressPolicy.installPlexLaneOracle { true }
        assertFalse(
            EgressPolicy.isAdmitted("https://evil.com/https://plex.tv", publicAddress),
        )
    }

    @Test
    fun `a trailing-dot FQDN is refused -- fails closed, not a wildcard-widening bug`() {
        EgressPolicy.installPlexLaneOracle { true }
        assertFalse(
            "plex.tv. (trailing dot, the canonical-FQDN form) does not exact-match the literal " +
                "'plex.tv' string -- this is an accepted fail-closed limitation, never a security gap",
            EgressPolicy.isAdmitted("https://plex.tv./", publicAddress),
        )
    }

    @Test
    fun `an IPv6 literal host is never mistaken for the plex-tv-plex-direct family`() {
        EgressPolicy.installPlexLaneOracle { true }
        assertFalse(EgressPolicy.isPlexRendezvousHost("::1"))
        assertFalse(EgressPolicy.isAdmitted("https://[::1]/library/parts/1/file", publicAddress))
    }

    @Test
    fun `a port-bearing plex-tv URL is admitted under the lane oracle -- host-only match, any port`() {
        EgressPolicy.installPlexLaneOracle { true }
        assertTrue(
            "isPlexRendezvousHost matches url.host only -- a3's port-independence is documented, " +
                "not accidental",
            EgressPolicy.isAdmitted("https://plex.tv:9999/api/v2/resources", publicAddress),
        )
    }

    // =========================================================================
    // isAdmitted -- a3 wiring: condition (ii) provisional enrollment window
    // =========================================================================

    @Test
    fun `plex-tv is admitted inside its own provisional enrollment window even with no lane oracle installed`() = runBlocking {
        val authority = EgressPolicy.authorityOf(java.net.URL("https://plex.tv/"))
        EgressPolicy.withProvisionalEnrollmentAdmission(authority) {
            assertTrue(
                "the PIN-flow negotiation window must admit plex.tv before any Plex row is ever enrolled",
                EgressPolicy.isAdmitted("https://plex.tv/api/v2/pins", publicAddress),
            )
        }
    }

    @Test
    fun `the provisional window for a different authority does not admit plex-tv`() = runBlocking {
        val authority = EgressPolicy.authorityOf(java.net.URL("https://nas1234.plex.direct/"))
        EgressPolicy.withProvisionalEnrollmentAdmission(authority) {
            assertFalse(
                "the window is per-authority -- opening it for one plex.direct host must not admit plex.tv",
                EgressPolicy.isAdmitted("https://plex.tv/api/v2/pins", publicAddress),
            )
        }
    }

    @Test
    fun `the provisional window closes after the block returns`() = runBlocking {
        val authority = EgressPolicy.authorityOf(java.net.URL("https://plex.tv/"))
        EgressPolicy.withProvisionalEnrollmentAdmission(authority) { }
        assertFalse(EgressPolicy.isAdmitted("https://plex.tv/api/v2/pins", publicAddress))
    }

    // =========================================================================
    // Gate C deliverable 5(b) -- a Plex enroll flow touches TWO distinct
    // plex.tv-family authorities (plex.tv for /resources, clients.plex.tv
    // for the PIN/nonce/token legs). Both windows must be open for the
    // WHOLE flow, nested, not a single flat authority.
    // =========================================================================

    @Test
    fun `nested provisional windows for BOTH plex-tv and clients-plex-tv admit both hosts simultaneously`() = runBlocking {
        val plexTv = EgressPolicy.authorityOf(java.net.URL("https://plex.tv/"))
        val clientsPlexTv = EgressPolicy.authorityOf(java.net.URL("https://clients.plex.tv/"))
        EgressPolicy.withProvisionalEnrollmentAdmission(plexTv) {
            EgressPolicy.withProvisionalEnrollmentAdmission(clientsPlexTv) {
                assertTrue(
                    "the /resources leg's own host must be admitted",
                    EgressPolicy.isAdmitted("https://plex.tv/api/v2/resources", publicAddress),
                )
                assertTrue(
                    "the PIN/nonce/token legs' own host must be admitted SIMULTANEOUSLY",
                    EgressPolicy.isAdmitted("https://clients.plex.tv/api/v2/pins", publicAddress),
                )
            }
        }
    }

    @Test
    fun `opening only the plex-tv window does not admit clients-plex-tv, and vice versa`() = runBlocking {
        val plexTv = EgressPolicy.authorityOf(java.net.URL("https://plex.tv/"))
        EgressPolicy.withProvisionalEnrollmentAdmission(plexTv) {
            assertFalse(
                "a single flat window must not accidentally admit the OTHER plex.tv-family host",
                EgressPolicy.isAdmitted("https://clients.plex.tv/api/v2/pins", publicAddress),
            )
        }
        val clientsPlexTv = EgressPolicy.authorityOf(java.net.URL("https://clients.plex.tv/"))
        EgressPolicy.withProvisionalEnrollmentAdmission(clientsPlexTv) {
            assertFalse(EgressPolicy.isAdmitted("https://plex.tv/api/v2/resources", publicAddress))
        }
    }

    @Test
    fun `both nested windows close after the outer block returns`() = runBlocking {
        val plexTv = EgressPolicy.authorityOf(java.net.URL("https://plex.tv/"))
        val clientsPlexTv = EgressPolicy.authorityOf(java.net.URL("https://clients.plex.tv/"))
        EgressPolicy.withProvisionalEnrollmentAdmission(plexTv) {
            EgressPolicy.withProvisionalEnrollmentAdmission(clientsPlexTv) { }
        }
        assertFalse(EgressPolicy.isAdmitted("https://plex.tv/api/v2/resources", publicAddress))
        assertFalse(EgressPolicy.isAdmitted("https://clients.plex.tv/api/v2/pins", publicAddress))
    }

    @Test
    fun `the inner window closing on throw still leaves the outer window open (try-finally per level)`() = runBlocking {
        val plexTv = EgressPolicy.authorityOf(java.net.URL("https://plex.tv/"))
        val clientsPlexTv = EgressPolicy.authorityOf(java.net.URL("https://clients.plex.tv/"))
        runCatching {
            EgressPolicy.withProvisionalEnrollmentAdmission(plexTv) {
                EgressPolicy.withProvisionalEnrollmentAdmission(clientsPlexTv) {
                    assertTrue(EgressPolicy.isAdmitted("https://plex.tv/api/v2/resources", publicAddress))
                    throw IllegalStateException("simulated poll-leg ops failure")
                }
            }
        }
        assertFalse(EgressPolicy.isAdmitted("https://plex.tv/api/v2/resources", publicAddress))
        assertFalse(EgressPolicy.isAdmitted("https://clients.plex.tv/api/v2/pins", publicAddress))
    }

    // =========================================================================
    // GT-1/GT-7 -- byte-identity at zero Plex enrollments and no active flow
    // =========================================================================

    @Test
    fun `zero Plex enrollments and no active flow -- the whole wall stays byte-identical to pre-G4`() {
        // No installPlexLaneOracle call at all -- the ordinary post-Gate-A,
        // pre-any-Plex-enroll production state (NetworkApplicationModule
        // installs the oracle, but it always answers false until a row
        // exists -- this test proves the UNINSTALLED case too, the stricter
        // bound).
        assertFalse(EgressPolicy.isAdmitted("https://plex.tv/api/v2/resources", publicAddress))
        assertFalse(EgressPolicy.isAdmitted("https://anything.plex.direct/library/parts/1/file", publicAddress))
        assertFalse(EgressPolicy.isAdmitted("http://plex.tv/api/v2/resources", publicAddress))
    }

    @Test
    fun `a2-enrolled Subsonic host is unaffected by a3 -- the two families never interact`() {
        EgressPolicy.install { authority -> authority == "https://music.example.com:4040" }
        EgressPolicy.installPlexLaneOracle { false }
        assertTrue(EgressPolicy.isAdmitted("https://music.example.com:4040/rest/stream", publicAddress))
        assertFalse(EgressPolicy.isAdmitted("https://plex.tv/api/v2/resources", publicAddress))
    }
}
