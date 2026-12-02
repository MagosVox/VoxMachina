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

package com.voxmachinaaudio.player.audio.scrobble

import com.voxmachinaaudio.player.network.credential.CredentialProvider
import com.voxmachinaaudio.player.network.credential.CredentialProviderRegistry
import com.voxmachinaaudio.player.network.credential.RefreshOutcome
import com.voxmachinaaudio.player.network.subsonic.SubsonicAuthScheme
import com.voxmachinaaudio.player.network.subsonic.SubsonicCredentialProvider
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Tests for [ScrobbleDispatchRegistry] — Rite of the First Tongue Gate A,
 * R-G1-6 (`memory/proposed/campaign_rite_of_the_first_tongue.md` §2).
 *
 * NT-I13 discharge scope (preflight Logis "same gate" reading): these tests
 * cover the DISPATCH mechanism only. The `subsonic:` rows exercised here are
 * SYNTHETIC — Gate A ships no Subsonic producer of `subsonic:<serverId>`
 * rows (that lands at Gate B alongside the Subsonic `ScrobbleTarget`). Full
 * end-to-end NT-I13 discharge for the native lane closes at Gate B; this
 * suite proves the resolver arm's classification is correct and total, and
 * that both dead-letter arms are the SAME shape.
 *
 * **Gate B cure P1 (Reductor registry-merge).** The former two-registry
 * "full route" test ([CredentialProviderRegistry] AND the sibling
 * `SubsonicScrobbleHostAuthorityRegistry`) is retired: [SubsonicCredentialProvider.hostAuthority]
 * now carries the host authority alongside the credential itself, so
 * [ScrobbleDispatchRegistry.resolve]'s Subsonic arm is a single-registry
 * type-check.
 */
class ScrobbleDispatchRegistryTest {

    private class FakeCredentialProvider : CredentialProvider {
        override fun currentHeaders(): Map<String, String> = emptyMap()
        override fun onAuthRejected(): RefreshOutcome = RefreshOutcome.NotRefreshable
    }

    @After
    fun tearDown() {
        CredentialProviderRegistry.resetForTest()
    }

    @Test
    fun `lastfm resolves Handled`() {
        val resolution = ScrobbleDispatchRegistry.resolve("lastfm")
        assertEquals(ScrobbleDispatchRegistry.Resolution.Handled("lastfm"), resolution)
    }

    @Test
    fun `listenbrainz resolves Handled`() {
        val resolution = ScrobbleDispatchRegistry.resolve("listenbrainz")
        assertEquals(ScrobbleDispatchRegistry.Resolution.Handled("listenbrainz"), resolution)
    }

    @Test
    fun `wholly unknown serviceId resolves Unrecognized`() {
        val resolution = ScrobbleDispatchRegistry.resolve("spotify")
        assertTrue(resolution is ScrobbleDispatchRegistry.Resolution.Unrecognized)
        assertEquals("spotify", (resolution as ScrobbleDispatchRegistry.Resolution.Unrecognized).serviceId)
    }

    @Test
    fun `blank serviceId resolves Unrecognized`() {
        val resolution = ScrobbleDispatchRegistry.resolve("")
        assertTrue(resolution is ScrobbleDispatchRegistry.Resolution.Unrecognized)
    }

    /**
     * NT-I13 synthetic-row case: a recognized `subsonic:` prefix whose
     * serverId misses [CredentialProviderRegistry] — the production state
     * today (no enroll facade exists yet, Gate C). Resolves
     * RecognizedNoHandler, credentialFound = false.
     */
    @Test
    fun `subsonic prefix with no registered credential resolves RecognizedNoHandler credentialFound false`() {
        val resolution = ScrobbleDispatchRegistry.resolve("subsonic:server-abc")
        assertTrue(resolution is ScrobbleDispatchRegistry.Resolution.RecognizedNoHandler)
        val r = resolution as ScrobbleDispatchRegistry.Resolution.RecognizedNoHandler
        assertEquals("subsonic:server-abc", r.serviceId)
        assertEquals("server-abc", r.serverId)
        assertFalse(r.credentialFound)
    }

    /**
     * NT-I13 case: a recognized `subsonic:` prefix whose serverId hits
     * [CredentialProviderRegistry] with a NON-[SubsonicCredentialProvider]
     * (a generic stub, as a wholly-different lane's provider would be) —
     * the outcome is STILL RecognizedNoHandler: [ScrobbleDispatchRegistry.resolve]'s
     * "full route" test requires the credential to actually BE a
     * [SubsonicCredentialProvider], not merely present. This is the
     * preflight Logis cure's descendant: no ad-hoc branch shape daylighting
     * between "credential missing" and "route not actually usable".
     */
    @Test
    fun `subsonic prefix with a non-Subsonic credential registered still resolves RecognizedNoHandler`() {
        CredentialProviderRegistry.register("server-xyz", FakeCredentialProvider())

        val resolution = ScrobbleDispatchRegistry.resolve("subsonic:server-xyz")

        assertTrue(resolution is ScrobbleDispatchRegistry.Resolution.RecognizedNoHandler)
        val r = resolution as ScrobbleDispatchRegistry.Resolution.RecognizedNoHandler
        assertEquals("server-xyz", r.serverId)
        assertTrue(r.credentialFound)
    }

    /**
     * Gate B: a [SubsonicCredentialProvider] registered (its own
     * [SubsonicCredentialProvider.hostAuthority] field is the whole route —
     * no second registry to also populate) resolves
     * [ScrobbleDispatchRegistry.Resolution.Handled], the live-handler case
     * [ScrobbleSubmissionPass.submitSubsonic] then dispatches to.
     */
    @Test
    fun `subsonic prefix with a SubsonicCredentialProvider registered resolves Handled`() {
        CredentialProviderRegistry.register(
            "server-xyz",
            SubsonicCredentialProvider("archmagos", "secret", SubsonicAuthScheme.TokenSalt, "https://nas.local:4040"),
        )

        val resolution = ScrobbleDispatchRegistry.resolve("subsonic:server-xyz")

        assertEquals(ScrobbleDispatchRegistry.Resolution.Handled("subsonic:server-xyz"), resolution)
    }

    /**
     * A [SubsonicCredentialProvider] registered for a DIFFERENT serverId must
     * not leak into this row's resolution — the per-serverId keying is
     * exact, not a "some server is enrolled" global flag.
     */
    @Test
    fun `subsonic prefix with a credential registered for a different serverId still resolves RecognizedNoHandler`() {
        CredentialProviderRegistry.register(
            "server-other",
            SubsonicCredentialProvider("archmagos", "secret", SubsonicAuthScheme.TokenSalt, "https://nas.local:4040"),
        )

        val resolution = ScrobbleDispatchRegistry.resolve("subsonic:server-xyz")

        assertTrue(resolution is ScrobbleDispatchRegistry.Resolution.RecognizedNoHandler)
    }

    @Test
    fun `subsonic prefix with empty serverId still recognized`() {
        val resolution = ScrobbleDispatchRegistry.resolve("subsonic:")
        assertTrue(resolution is ScrobbleDispatchRegistry.Resolution.RecognizedNoHandler)
        assertEquals("", (resolution as ScrobbleDispatchRegistry.Resolution.RecognizedNoHandler).serverId)
    }

    @Test
    fun `exactHandlers contains exactly the two live targets`() {
        assertEquals(setOf("lastfm", "listenbrainz"), ScrobbleDispatchRegistry.exactHandlers)
    }
}
