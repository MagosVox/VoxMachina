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

package com.voxmachinaaudio.player.service

import com.voxmachinaaudio.player.bt.BtProfile
import com.voxmachinaaudio.player.heretical.diagnostics.HereticalRoute
import com.voxmachinaaudio.player.heretical.diagnostics.hereticalRouteLabel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Path-level proof for the Swept Threshold G-A notification truth-fix.
 *
 * The user-visible behavior is: when the HERETICAL pipeline owns the output, the media
 * notification names the witnessed route and NEVER renders the engine's stale "Idle".
 * [hereticalNotificationLabel] is the pure mapping that produces that label, and
 * [hereticalRouteLabel] is the canonical route label shared with the widget badge — both
 * are exercised here directly (no Android framework required).
 *
 * Pure JUnit — no Robolectric. Origin: campaign §G-A, Veritas Logis [P0] (path-level proof).
 */
class HereticalNotificationLabelTest {

    // ── Canonical route label (shared by notification + widget badge) ────────────────────

    @Test
    fun `speaker route renders SPEAKER`() {
        assertEquals("SPEAKER", hereticalRouteLabel(HereticalRoute.Speaker))
    }

    @Test
    fun `wired route renders WIRED`() {
        assertEquals("WIRED", hereticalRouteLabel(HereticalRoute.Wired))
    }

    @Test
    fun `usb-shared route renders USB (SHARED)`() {
        assertEquals("USB (SHARED)", hereticalRouteLabel(HereticalRoute.UsbShared))
    }

    @Test
    fun `bluetooth with witnessed codec renders the uppercased codec name`() {
        val route = HereticalRoute.Bluetooth(codec = "aptX", profile = BtProfile.A2DP)
        assertEquals("APTX", hereticalRouteLabel(route))
    }

    @Test
    fun `bluetooth without codec falls back to the profile display name`() {
        val route = HereticalRoute.Bluetooth(codec = null, profile = BtProfile.LE_HEADSET)
        assertEquals("LE Headset", hereticalRouteLabel(route))
    }

    // ── Notification label (canonical route label + HERETICAL prefix + null fallback) ────

    @Test
    fun `notification label prefixes the witnessed route with HERETICAL`() {
        assertEquals(
            "HERETICAL · USB (SHARED)",
            hereticalNotificationLabel(HereticalRoute.UsbShared),
        )
        assertEquals(
            "HERETICAL · APTX",
            hereticalNotificationLabel(HereticalRoute.Bluetooth(codec = "aptX", profile = BtProfile.A2DP)),
        )
    }

    @Test
    fun `null route (no diagnostics yet) falls back to HERETICAL Audio, never Idle`() {
        val label = hereticalNotificationLabel(null)
        assertEquals("HERETICAL · Audio", label)
        assertFalse("null-route fallback must not leak an Android API name", label.contains("AudioTrack"))
    }

    @Test
    fun `no heretical notification label ever renders the engine idle string`() {
        val routes: List<HereticalRoute?> = listOf(
            HereticalRoute.Speaker,
            HereticalRoute.Wired,
            HereticalRoute.UsbShared,
            HereticalRoute.Bluetooth(codec = "LDAC", profile = BtProfile.A2DP),
            HereticalRoute.Bluetooth(codec = null, profile = BtProfile.LE_SPEAKER),
            null,
        )
        for (route in routes) {
            val label = hereticalNotificationLabel(route)
            assertTrue("label must mark the heretical path: $label", label.startsWith("HERETICAL · "))
            assertFalse("heretical label must never be 'Idle': $label", label.contains("Idle"))
        }
    }
}
