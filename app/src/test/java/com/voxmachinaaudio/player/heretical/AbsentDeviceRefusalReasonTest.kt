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

// G3 fixup — Logis P1: unit test for the pure companion helper absentDeviceRefusalReason.
// Zero engine.* or audio.* imports — Hard Seal (heretical/* boundary).
package com.voxmachinaaudio.player.heretical

import com.voxmachinaaudio.player.heretical.diagnostics.AAudioRefusalReason
import com.voxmachinaaudio.player.heretical.route.HereticalRouteSelection
import com.voxmachinaaudio.player.heretical.session.HereticalSessionFactory
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Proof for [HereticalSessionFactory.absentDeviceRefusalReason] — the pure companion helper that
 * discriminates the `deviceId <= 0` abort reason in `createForPenitent`.
 *
 * Tests are JVM-unit-testable without constructing the factory (no Android context or
 * [com.voxmachinaaudio.player.audio.bt.BtRouteRepository] needed). Mirrors the discipline
 * established by [HereticalSessionFactory.pickWiredDeviceType] companion tests.
 *
 * Hermeticity: no engine.* or audio.* imports — Hard Seal (Wired Petition G3 fixup).
 */
class AbsentDeviceRefusalReasonTest {

    // ── WiredHeadset: absent device is a device-state fact, not a software fault ────────────────

    @Test
    fun wiredHeadset_yields_deviceNotConnected() {
        assertEquals(
            AAudioRefusalReason.DEVICE_NOT_CONNECTED,
            HereticalSessionFactory.absentDeviceRefusalReason(HereticalRouteSelection.WiredHeadset),
        )
    }

    // ── All other routes: speaker/BuiltInSpeaker floor resolution failure is a genuine internal fault ─────

    @Test
    fun builtInSpeaker_yields_internal() {
        assertEquals(
            AAudioRefusalReason.INTERNAL,
            HereticalSessionFactory.absentDeviceRefusalReason(HereticalRouteSelection.BuiltInSpeaker),
        )
    }

    @Test
    fun bt_yields_internal() {
        // Bt reaches the deviceId <= 0 branch only in a degenerate state; the discrimination is
        // the same: not a wired-device-state fact → INTERNAL.
        assertEquals(
            AAudioRefusalReason.INTERNAL,
            HereticalSessionFactory.absentDeviceRefusalReason(
                HereticalRouteSelection.Bt("Test Headset", com.voxmachinaaudio.player.bt.BtProfile.A2DP),
            ),
        )
    }

    @Test
    fun usbShared_yields_internal() {
        assertEquals(
            AAudioRefusalReason.INTERNAL,
            HereticalSessionFactory.absentDeviceRefusalReason(
                HereticalRouteSelection.UsbShared("Test DAC", deviceId = 42),
            ),
        )
    }
}
