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
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test

/**
 * Round-trip pins for [CredentialProviderRegistry] — Native Tongues G1 Gate
 * A, R-G1-4. Mirrors the behavioral coverage shape of
 * [com.voxmachinaaudio.player.network.stream.StreamHandleRegistryTest]
 * (register/lookup/unregister, size accounting) adapted for a
 * caller-supplied-key registry rather than a minted-handle registry.
 */
class CredentialProviderRegistryTest {

    private val registeredIds = mutableListOf<String>()

    @After
    fun tearDown() {
        registeredIds.forEach { CredentialProviderRegistry.unregister(it) }
    }

    private fun trackedId(suffix: String): String {
        val id = "registry-test-$suffix-${System.nanoTime()}"
        registeredIds += id
        return id
    }

    private class FakeCredentialProvider : CredentialProvider {
        override fun currentHeaders(): Map<String, String> = emptyMap()
        override fun onAuthRejected(): RefreshOutcome = RefreshOutcome.NotRefreshable
    }

    @Test
    fun `register then lookup returns the same provider instance`() {
        val id = trackedId("round-trip")
        val provider = FakeCredentialProvider()

        CredentialProviderRegistry.register(id, provider)

        assertSame(provider, CredentialProviderRegistry.lookup(id))
    }

    @Test
    fun `lookup for an unregistered serverId returns null`() {
        val id = trackedId("never-registered")

        assertNull(CredentialProviderRegistry.lookup(id))
    }

    @Test
    fun `lookup for a null serverId returns null without touching the map`() {
        assertNull(CredentialProviderRegistry.lookup(null))
    }

    @Test
    fun `unregister removes the entry, subsequent lookup returns null`() {
        val id = trackedId("unregister")
        CredentialProviderRegistry.register(id, FakeCredentialProvider())

        CredentialProviderRegistry.unregister(id)

        assertNull(CredentialProviderRegistry.lookup(id))
    }

    @Test
    fun `unregister of a null or absent serverId is a no-op, does not throw`() {
        CredentialProviderRegistry.unregister(null)
        CredentialProviderRegistry.unregister(trackedId("never-registered-either"))
        // No exception -- the assertion is that execution reaches here.
    }

    @Test
    fun `re-registering the same serverId replaces the prior provider -- credential-edit re-registration`() {
        val id = trackedId("replace")
        val first = FakeCredentialProvider()
        val second = FakeCredentialProvider()
        CredentialProviderRegistry.register(id, first)

        CredentialProviderRegistry.register(id, second)

        assertSame(second, CredentialProviderRegistry.lookup(id))
    }

    @Test
    fun `size reflects registrations and unregistrations`() {
        val id = trackedId("size")
        val before = CredentialProviderRegistry.size()

        CredentialProviderRegistry.register(id, FakeCredentialProvider())
        assertEquals(before + 1, CredentialProviderRegistry.size())

        CredentialProviderRegistry.unregister(id)
        assertEquals(before, CredentialProviderRegistry.size())
    }
}
