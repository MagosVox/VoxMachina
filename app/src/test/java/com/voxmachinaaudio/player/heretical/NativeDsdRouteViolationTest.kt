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

// Errant finding (Undecimated Voice): runtime route-departure stop predicate tests.
// JVM-only — no Android framework, no AudioDeviceInfo (pure boolean gate).
package com.voxmachinaaudio.player.heretical

import com.voxmachinaaudio.player.bt.BtProfile
import com.voxmachinaaudio.player.heretical.diagnostics.HereticalRoute
import com.voxmachinaaudio.player.heretical.session.NativeDsdEligibility
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Rite of the Undecimated Voice — Errant finding: runtime route-departure stop gate.
 *
 * Tests [NativeDsdEligibility.shouldStopDsdOnRouteChange] in isolation. JVM-only —
 * the predicate receives `deviceNonNull: Boolean` rather than a real [android.media.AudioDeviceInfo]
 * so the callback thread is never imported into the JVM test harness.
 *
 * ## Invariants under test
 *
 * - **STOP** when device is non-null AND route is NOT [HereticalRoute.Wired]
 *   (Speaker, Bluetooth, UsbShared all trigger a stop).
 * - **NO-STOP** when device is null (transient async window after `start()`).
 * - **NO-STOP** when device is non-null AND route IS [HereticalRoute.Wired]
 *   (the eligible case — DSD continues).
 */
class NativeDsdRouteViolationTest {

    // ── STOP cases — non-null device + non-Wired route ──────────────────────────────

    @Test
    fun stop_speakerRoute_deviceNonNull() {
        assertTrue(
            "Speaker route with non-null device must trigger stop",
            NativeDsdEligibility.shouldStopDsdOnRouteChange(
                deviceNonNull = true,
                mappedRoute = HereticalRoute.Speaker,
            ),
        )
    }

    @Test
    fun stop_bluetoothRoute_a2dp_deviceNonNull() {
        assertTrue(
            "Bluetooth A2DP route with non-null device must trigger stop",
            NativeDsdEligibility.shouldStopDsdOnRouteChange(
                deviceNonNull = true,
                mappedRoute = HereticalRoute.Bluetooth(codec = "SBC", profile = BtProfile.A2DP),
            ),
        )
    }

    @Test
    fun stop_bluetoothRoute_leHeadset_deviceNonNull() {
        assertTrue(
            "Bluetooth LE_HEADSET route with non-null device must trigger stop",
            NativeDsdEligibility.shouldStopDsdOnRouteChange(
                deviceNonNull = true,
                mappedRoute = HereticalRoute.Bluetooth(codec = null, profile = BtProfile.LE_HEADSET),
            ),
        )
    }

    @Test
    fun stop_usbSharedRoute_deviceNonNull() {
        assertTrue(
            "UsbShared route with non-null device must trigger stop",
            NativeDsdEligibility.shouldStopDsdOnRouteChange(
                deviceNonNull = true,
                mappedRoute = HereticalRoute.UsbShared,
            ),
        )
    }

    // ── NO-STOP cases — null device (transient async window) ────────────────────────

    @Test
    fun noStop_speakerRoute_deviceNull() {
        assertFalse(
            "Speaker route with null device must NOT trigger stop (transient async window)",
            NativeDsdEligibility.shouldStopDsdOnRouteChange(
                deviceNonNull = false,
                mappedRoute = HereticalRoute.Speaker,
            ),
        )
    }

    @Test
    fun noStop_bluetoothRoute_deviceNull() {
        assertFalse(
            "Bluetooth route with null device must NOT trigger stop (transient async window)",
            NativeDsdEligibility.shouldStopDsdOnRouteChange(
                deviceNonNull = false,
                mappedRoute = HereticalRoute.Bluetooth(codec = null, profile = BtProfile.LE_HEADSET),
            ),
        )
    }

    @Test
    fun noStop_usbSharedRoute_deviceNull() {
        assertFalse(
            "UsbShared route with null device must NOT trigger stop (transient async window)",
            NativeDsdEligibility.shouldStopDsdOnRouteChange(
                deviceNonNull = false,
                mappedRoute = HereticalRoute.UsbShared,
            ),
        )
    }

    // ── NO-STOP cases — Wired route (the eligible continuation case) ─────────────────

    @Test
    fun noStop_wiredRoute_deviceNonNull() {
        assertFalse(
            "Wired route with non-null device must NOT trigger stop — DSD continues",
            NativeDsdEligibility.shouldStopDsdOnRouteChange(
                deviceNonNull = true,
                mappedRoute = HereticalRoute.Wired,
            ),
        )
    }

    @Test
    fun noStop_wiredRoute_deviceNull() {
        assertFalse(
            "Wired route with null device must NOT trigger stop",
            NativeDsdEligibility.shouldStopDsdOnRouteChange(
                deviceNonNull = false,
                mappedRoute = HereticalRoute.Wired,
            ),
        )
    }
}
