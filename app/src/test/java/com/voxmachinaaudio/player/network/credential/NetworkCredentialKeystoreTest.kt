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

package com.voxmachinaaudio.player.network.credential

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Unit tests for [NetworkCredentialKeystore] — Rite of the Opened Gate,
 * Native Tongues G0, Clave C (deliverable e). `memory/proposed/
 * crusade_of_the_native_tongues.md` §G0 deliverable (e), NT-I2.
 *
 * **Approach — session-cache logic tested for REAL, not re-implemented.**
 * Unlike [com.voxmachinaaudio.player.audio.scrobble.lastfm.LastFmKeystorePendingTokenTest]
 * / [com.voxmachinaaudio.player.data.enrichment.submission.AcoustIdKeystoreTest]
 * (which cannot exercise their target objects at all — those objects hard-code
 * a `Context`-dependent `EncryptedSharedPreferences.create` call with no
 * seam — and instead duplicate the store/load logic inline against a
 * hand-rolled `SharedPreferences`), [NetworkCredentialKeystore.loadViaCache]
 * IS the production cache-check seam, exercised directly with a
 * call-counting fake `decrypt` lambda in place of the real
 * `EncryptedSharedPreferences` round-trip. This is the load-bearing proof
 * the campaign brief asks for ("no MasterKey rebuild on the stream path" —
 * [NetworkCredentialKeystore]'s own class KDoc) that a re-implemented-logic
 * test could not give: it proves the ACTUAL cache field the production
 * `load()` method reads.
 */
@RunWith(org.junit.runners.JUnit4::class)
class NetworkCredentialKeystoreTest {

    @After
    fun tearDown() {
        NetworkCredentialKeystore.resetCacheForTest()
    }

    // =========================================================================
    // Session cache — "no MasterKey rebuild on the stream path"
    // =========================================================================

    @Test
    fun `loadViaCache calls decrypt exactly once across two reads for the SAME serverId`() {
        var decryptCalls = 0
        val credential = NetworkCredential.Token("secret-token-abc")

        val first = NetworkCredentialKeystore.loadViaCache("srv-1") {
            decryptCalls++
            credential
        }
        val second = NetworkCredentialKeystore.loadViaCache("srv-1") {
            decryptCalls++
            credential
        }

        assertEquals(credential, first)
        assertEquals(credential, second)
        assertEquals(
            "the underlying decrypt must run exactly once per serverId — the second " +
                "read must hit the session cache, never rebuild a MasterKey/re-decrypt",
            1,
            decryptCalls,
        )
    }

    @Test
    fun `loadViaCache caches a NEGATIVE result too — no repeat decrypt for a never-enrolled serverId`() {
        var decryptCalls = 0

        val first = NetworkCredentialKeystore.loadViaCache("ghost") {
            decryptCalls++
            null
        }
        val second = NetworkCredentialKeystore.loadViaCache("ghost") {
            decryptCalls++
            null
        }

        assertNull(first)
        assertNull(second)
        assertEquals(
            "a negative (never-stored) lookup must ALSO be cached — otherwise a stream " +
                "path repeatedly probing an unenrolled serverId would rebuild the " +
                "MasterKey on every attempt",
            1,
            decryptCalls,
        )
    }

    @Test
    fun `distinct serverIds are cached independently`() {
        var decryptCalls = 0
        val credA = NetworkCredential.Token("token-a")
        val credB = NetworkCredential.UsernamePassword("user-b", "pass-b")

        val a1 = NetworkCredentialKeystore.loadViaCache("srv-a") { decryptCalls++; credA }
        val b1 = NetworkCredentialKeystore.loadViaCache("srv-b") { decryptCalls++; credB }
        val a2 = NetworkCredentialKeystore.loadViaCache("srv-a") { decryptCalls++; credA }
        val b2 = NetworkCredentialKeystore.loadViaCache("srv-b") { decryptCalls++; credB }

        assertEquals(credA, a1); assertEquals(credA, a2)
        assertEquals(credB, b1); assertEquals(credB, b2)
        assertEquals(2, decryptCalls)
    }

    @Test
    fun `resetCacheForTest clears every cached entry — the next read decrypts again`() {
        var decryptCalls = 0
        NetworkCredentialKeystore.loadViaCache("srv-1") { decryptCalls++; NetworkCredential.Token("t") }
        assertEquals(1, decryptCalls)

        NetworkCredentialKeystore.resetCacheForTest()

        NetworkCredentialKeystore.loadViaCache("srv-1") { decryptCalls++; NetworkCredential.Token("t") }
        assertEquals(
            "after resetCacheForTest, the cache must be empty — the next read decrypts fresh",
            2,
            decryptCalls,
        )
    }

    // =========================================================================
    // NT-I2 — credentials never appear in logs/diagnostics/error surfaces
    // =========================================================================

    @Test
    fun `UsernamePassword toString redacts the password, never prints it in the clear`() {
        val credential = NetworkCredential.UsernamePassword(username = "alice", password = "hunter2-super-secret")

        val rendered = credential.toString()

        assertFalse(
            "toString() must never contain the raw password",
            rendered.contains("hunter2-super-secret"),
        )
        assertTrue(
            "the username (not a secret) is fine to render, as a usability signal for diagnostics",
            rendered.contains("alice"),
        )
    }

    @Test
    fun `Token toString redacts the token, never prints it in the clear`() {
        val credential = NetworkCredential.Token(token = "sk-live-do-not-leak-this-0001")

        val rendered = credential.toString()

        assertFalse(
            "toString() must never contain the raw token",
            rendered.contains("sk-live-do-not-leak-this-0001"),
        )
    }

    @Test
    fun `a list of credentials toString-ed for a log line leaks no secret material`() {
        val credentials = listOf(
            NetworkCredential.UsernamePassword("bob", "correct-horse-battery-staple"),
            NetworkCredential.Token("plex-token-deadbeef"),
        )

        val rendered = credentials.toString()

        assertFalse(rendered.contains("correct-horse-battery-staple"))
        assertFalse(rendered.contains("plex-token-deadbeef"))
    }
}
