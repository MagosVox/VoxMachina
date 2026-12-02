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

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * [TrustChangedRegistry] — Native Tongues G2 Gate C wave 2c, deliverable 3.
 */
class TrustChangedRegistryTest {

    @Before
    fun setUp() {
        TrustChangedRegistry.resetForTest()
    }

    @After
    fun tearDown() {
        TrustChangedRegistry.resetForTest()
    }

    @Test
    fun `fresh registry -- nothing flagged`() {
        assertTrue(TrustChangedRegistry.flagged.value.isEmpty())
    }

    @Test
    fun `markTrustChanged is idempotent and additive`() {
        TrustChangedRegistry.markTrustChanged("srv-1")
        TrustChangedRegistry.markTrustChanged("srv-1")
        TrustChangedRegistry.markTrustChanged("srv-2")

        assertEquals(setOf("srv-1", "srv-2"), TrustChangedRegistry.flagged.value)
    }

    @Test
    fun `clear removes only the named serverId`() {
        TrustChangedRegistry.markTrustChanged("srv-1")
        TrustChangedRegistry.markTrustChanged("srv-2")

        TrustChangedRegistry.clear("srv-1")

        assertEquals(setOf("srv-2"), TrustChangedRegistry.flagged.value)
    }

    @Test
    fun `clear on an unflagged serverId is a no-op`() {
        TrustChangedRegistry.markTrustChanged("srv-1")

        TrustChangedRegistry.clear("srv-does-not-exist")

        assertEquals(setOf("srv-1"), TrustChangedRegistry.flagged.value)
    }
}
