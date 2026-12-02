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

package com.voxmachinaaudio.player.network.plex

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

/**
 * [PlexIdentityHeaders] — Native Tongues G4 Gate A, deliverable 3.
 */
class PlexIdentityHeadersTest {

    private val identity = PlexClientIdentity(
        clientIdentifier = "install-uuid-1234",
        deviceName = "Pixel 8",
        platformVersion = "14",
        versionName = "2.1.0",
    )

    @Test
    fun `build produces the full X-Plex- header set with the fixed literals`() {
        val headers = PlexIdentityHeaders.build(identity)

        assertEquals(PlexIdentityHeaders.PRODUCT_LITERAL, headers["X-Plex-Product"])
        assertEquals("2.1.0", headers["X-Plex-Version"])
        assertEquals("install-uuid-1234", headers["X-Plex-Client-Identifier"])
        assertEquals(PlexIdentityHeaders.PLATFORM_LITERAL, headers["X-Plex-Platform"])
        assertEquals("14", headers["X-Plex-Platform-Version"])
        assertEquals(PlexIdentityHeaders.PLATFORM_LITERAL, headers["X-Plex-Device"])
        assertEquals("Pixel 8", headers["X-Plex-Device-Name"])
    }

    @Test
    fun `build returns exactly seven headers -- no stray or missing field`() {
        val headers = PlexIdentityHeaders.build(identity)
        assertEquals(7, headers.size)
    }

    @Test
    fun `build never emits an X-Plex-Token entry`() {
        val headers = PlexIdentityHeaders.build(identity)
        assertFalse(headers.keys.any { it.equals("X-Plex-Token", ignoreCase = true) })
    }

    @Test
    fun `two identities with different clientIdentifier produce different header values -- no fixed stub`() {
        val other = identity.copy(clientIdentifier = "install-uuid-9999")
        val headers = PlexIdentityHeaders.build(identity)
        val otherHeaders = PlexIdentityHeaders.build(other)
        assertFalse(headers["X-Plex-Client-Identifier"] == otherHeaders["X-Plex-Client-Identifier"])
    }
}
