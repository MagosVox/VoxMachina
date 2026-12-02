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
import org.junit.Test

/**
 * Unit tests for [PlexDeviceKeyStore] — GT-D4 (Regent-ruled 2026-08-31,
 * option (a)), item 5's "key-persistence round trip". Mirrors
 * [NetworkCredentialKeystoreTest]'s own approach EXACTLY (same rationale that
 * class's own KDoc documents): [PlexDeviceKeyStore.loadViaCache] IS the
 * production cache-check seam, exercised directly with a call-counting fake
 * `decrypt` lambda in place of the real `EncryptedSharedPreferences`
 * round-trip — no Robolectric dependency added, consistent with this
 * codebase's established precedent for this exact class of object
 * ([NetworkCredentialKeystoreTest]'s own KDoc explains why a real-Context
 * round-trip is untestable in a plain JVM unit test for this store shape).
 */
class PlexDeviceKeyStoreTest {

    @After
    fun tearDown() {
        PlexDeviceKeyStore.resetCacheForTest()
    }

    // =========================================================================
    // Session cache -- the round-trip proof
    // =========================================================================

    @Test
    fun `loadViaCache round-trips a stored record and calls decrypt exactly once across two reads`() {
        var decryptCalls = 0
        val record = PlexDeviceKeyRecord(
            privateKeySeedBase64 = "cHJpdmF0ZS1zZWVkLWJ5dGVz",
            publicKeyBase64 = "cHVibGljLWtleS1ieXRlcw",
            kid = "kid-abc123",
        )

        val first = PlexDeviceKeyStore.loadViaCache("srv-1") { decryptCalls++; record }
        val second = PlexDeviceKeyStore.loadViaCache("srv-1") { decryptCalls++; record }

        assertEquals(record, first)
        assertEquals(record, second)
        assertEquals(record.privateKeySeedBase64, second?.privateKeySeedBase64)
        assertEquals(record.publicKeyBase64, second?.publicKeyBase64)
        assertEquals(record.kid, second?.kid)
        assertEquals(
            "the underlying decrypt must run exactly once per serverId -- the second " +
                "read must hit the session cache, never rebuild a MasterKey/re-decrypt",
            1,
            decryptCalls,
        )
    }

    @Test
    fun `loadViaCache caches a NEGATIVE result too -- no repeat decrypt for a never-enrolled serverId`() {
        var decryptCalls = 0

        val first = PlexDeviceKeyStore.loadViaCache("ghost") { decryptCalls++; null }
        val second = PlexDeviceKeyStore.loadViaCache("ghost") { decryptCalls++; null }

        assertNull(first)
        assertNull(second)
        assertEquals(1, decryptCalls)
    }

    @Test
    fun `distinct serverIds are cached independently`() {
        var decryptCalls = 0
        val recordA = PlexDeviceKeyRecord("priv-a", "pub-a", "kid-a")
        val recordB = PlexDeviceKeyRecord("priv-b", "pub-b", "kid-b")

        val a1 = PlexDeviceKeyStore.loadViaCache("srv-a") { decryptCalls++; recordA }
        val b1 = PlexDeviceKeyStore.loadViaCache("srv-b") { decryptCalls++; recordB }
        val a2 = PlexDeviceKeyStore.loadViaCache("srv-a") { decryptCalls++; recordA }
        val b2 = PlexDeviceKeyStore.loadViaCache("srv-b") { decryptCalls++; recordB }

        assertEquals(recordA, a1); assertEquals(recordA, a2)
        assertEquals(recordB, b1); assertEquals(recordB, b2)
        assertEquals(2, decryptCalls)
    }

    @Test
    fun `resetCacheForTest clears every cached entry -- the next read decrypts again`() {
        var decryptCalls = 0
        val record = PlexDeviceKeyRecord("priv", "pub", "kid")
        PlexDeviceKeyStore.loadViaCache("srv-1") { decryptCalls++; record }
        assertEquals(1, decryptCalls)

        PlexDeviceKeyStore.resetCacheForTest()

        PlexDeviceKeyStore.loadViaCache("srv-1") { decryptCalls++; record }
        assertEquals(2, decryptCalls)
    }

    // =========================================================================
    // NT-I2 -- the private key never appears in a log-shaped rendering
    // =========================================================================

    @Test
    fun `PlexDeviceKeyRecord toString redacts the private key seed, never prints it in the clear`() {
        val record = PlexDeviceKeyRecord(
            privateKeySeedBase64 = "do-not-leak-this-private-seed",
            publicKeyBase64 = "public-key-is-fine-to-print",
            kid = "kid-xyz",
        )

        val rendered = record.toString()

        assertFalse(
            "toString() must never contain the raw private key seed",
            rendered.contains("do-not-leak-this-private-seed"),
        )
    }
}
