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

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Rite of the Cogitating Sigil — invariant I11.
 *
 * `shouldShowScanning(hasMediaPermission, isScanning)` gates the cog so permission
 * dominates: when media permission is denied, the user sees the recovery CTA, not the
 * cog. JVM-pure unit coverage of the four (Boolean × Boolean) corners.
 */
class LibraryScreenScanningGateTest {

    @Test
    fun `no permission and scanning returns false`() {
        assertFalse(shouldShowScanning(hasMediaPermission = false, isScanning = true))
    }

    @Test
    fun `permission and scanning returns true`() {
        assertTrue(shouldShowScanning(hasMediaPermission = true, isScanning = true))
    }

    @Test
    fun `permission and not scanning returns false`() {
        assertFalse(shouldShowScanning(hasMediaPermission = true, isScanning = false))
    }

    @Test
    fun `no permission and not scanning returns false`() {
        assertFalse(shouldShowScanning(hasMediaPermission = false, isScanning = false))
    }
}
