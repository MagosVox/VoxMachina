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

package com.voxmachinaaudio.player.ui.screens

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

/**
 * Locked-copy pin for [ServersSectionCopy] — Cure Wave W-C1b-2 (Linguistica).
 * VERBATIM strings pinned per the triple-consistency discipline set by
 * `TlsTrustCopyTest`: the constant, its render sites, and this lock change
 * together deliberately, never by drift.
 */
class ServersSectionCopyTest {

    @Test
    fun `PLAIN_HTTP_NOTE is pinned verbatim`() {
        assertEquals(
            "This address uses plain HTTP, so the connection is not encrypted. That is " +
                "a sound arrangement on a home network you trust; avoid it across the " +
                "open internet.",
            ServersSectionCopy.PLAIN_HTTP_NOTE,
        )
    }

    @Test
    fun `QUICK_CONNECT_UNAVAILABLE is pinned verbatim`() {
        assertEquals(
            "Quick Connect isn't available on this server right now. " +
                "Sign in with a username and password instead.",
            ServersSectionCopy.QUICK_CONNECT_UNAVAILABLE,
        )
    }

    @Test
    fun `QUICK_CONNECT_ORIGINATED_NOTE is pinned verbatim`() {
        assertEquals(
            "This server was set up with Quick Connect.",
            ServersSectionCopy.QUICK_CONNECT_ORIGINATED_NOTE,
        )
    }

    @Test
    fun `PLEX_ACCOUNT_TEACHING_NOTE is pinned verbatim`() {
        assertEquals(
            "Plex requires a plex.tv account. This device links to it directly, or " +
                "with a token if you already have one — Plex Media Server availability " +
                "here is subject to Plex Inc.'s own service. Signing in through plex.tv " +
                "renews periodically, so continued use of Plex can require occasional " +
                "internet reachability even for LAN streaming.",
            ServersSectionCopy.PLEX_ACCOUNT_TEACHING_NOTE,
        )
    }

    /**
     * TA1 (what tested): Asserts [ServersSectionCopy.DISCOVERY_COULD_NOT_SEARCH]
     *   equals the exact literal "The search could not reach your network from
     *   this device. Enter the server's address directly." — a byte-for-byte
     *   pin, not a substring or prefix check.
     *
     * TA2 (user-observable): When a listener's own device could not reach the
     *   network to run a Jellyfin/Plex discovery search (no WiFi, permission
     *   denied), the enroll dialog's discovery area shows this exact sentence —
     *   distinct wording from "nothing answered", so the listener understands
     *   the fault is on THEIR device, not that their server is offline, and
     *   knows manual entry is the path forward.
     *
     * TA3 (semantics): Preserves the Rite of the Cleared Dockets, G1, call 3/4
     *   [com.voxmachinaaudio.player.network.discovery.DiscoveryPrefillOutcome.CouldNotSearch]
     *   contract — this string is the ONLY user-facing rendering of that
     *   outcome, per the `ui_canonical_registry.md §V` fact-first, no-casual-
     *   register voice discipline; a drift here silently changes what every
     *   listener sees on a local-fault discovery search.
     */
    @Test
    fun `DISCOVERY_COULD_NOT_SEARCH is pinned verbatim`() {
        assertEquals(
            "The search could not reach your network from this device. Enter the " +
                "server's address directly.",
            ServersSectionCopy.DISCOVERY_COULD_NOT_SEARCH,
        )
    }

    /**
     * TA1 (what tested): Asserts [ServersSectionCopy.SUBSONIC_NO_DISCOVERY]
     *   equals the exact literal "Subsonic servers do not announce
     *   themselves on the network. Enter the server's address directly." —
     *   a byte-for-byte pin.
     *
     * TA2 (user-observable): A listener adding a Subsonic server sees this
     *   exact sentence in the discovery area's own vertical slot, stating
     *   plainly why no discovery area renders for that lane (Subsonic has no
     *   LAN-broadcast counterpart to Jellyfin's search or Plex's GDM).
     *
     * TA3 (semantics): Rite of the Cleared Dockets II, Gate B, call 8
     *   (D-CD-9) — this string is the ONLY user-facing rendering of the
     *   Subsonic lane's no-discovery fact; a drift here silently changes
     *   what every listener sees adding a Subsonic server.
     */
    @Test
    fun `SUBSONIC_NO_DISCOVERY is pinned verbatim`() {
        assertEquals(
            "Subsonic servers do not announce themselves on the network. Enter " +
                "the server's address directly.",
            ServersSectionCopy.SUBSONIC_NO_DISCOVERY,
        )
    }

    @Test
    fun `PLEX_CREDENTIAL_REJECTED_LINE is pinned verbatim`() {
        assertEquals(
            "The server declined this sign-in. It may not accept this sign-in method — " +
                "sign in again, or paste a fresh token if you signed in with one.",
            ServersSectionCopy.PLEX_CREDENTIAL_REJECTED_LINE,
        )
    }

    // -- Register sweeps (Linguistica idiom) -------------------------------

    private val allCopy = listOf(
        ServersSectionCopy.PLAIN_HTTP_NOTE,
        ServersSectionCopy.QUICK_CONNECT_UNAVAILABLE,
        ServersSectionCopy.QUICK_CONNECT_ORIGINATED_NOTE,
        ServersSectionCopy.PLEX_ACCOUNT_TEACHING_NOTE,
        ServersSectionCopy.PLEX_CREDENTIAL_REJECTED_LINE,
        ServersSectionCopy.DISCOVERY_COULD_NOT_SEARCH,
        ServersSectionCopy.SUBSONIC_NO_DISCOVERY,
    )

    @Test
    fun `never alarm vocabulary — plain HTTP and QC degrade are teaching moments, not warnings`() {
        val forbidden = listOf("attack", "compromised", "unsafe", "hacked", "breach", "danger", "insecure")
        allCopy.forEach { copy ->
            forbidden.forEach { word ->
                assertFalse("must never say '$word': [$copy]", copy.contains(word, ignoreCase = true))
            }
        }
    }

    @Test
    fun `never the forbidden word honest and never blame directed at the listener`() {
        allCopy.forEach { copy ->
            assertFalse("must never say 'honest': [$copy]", copy.contains("honest", ignoreCase = true))
            assertFalse("must never say 'your fault': [$copy]", copy.contains("your fault", ignoreCase = true))
        }
    }
}
