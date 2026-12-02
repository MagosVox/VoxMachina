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

package com.voxmachinaaudio.player.engine.output

import com.voxmachinaaudio.player.engine.coordinator.ConnectionState
import com.voxmachinaaudio.player.engine.coordinator.CoordinatorSessionState
import com.voxmachinaaudio.player.engine.coordinator.CoordinatorSnapshot
import com.voxmachinaaudio.player.engine.coordinator.HardwareState
import com.voxmachinaaudio.player.engine.coordinator.ProfileState
import org.junit.Assert.assertEquals
import org.junit.Test

class OutputPathControllerTest {

    private fun snapshot(
        hardware: HardwareState = HardwareState.NO_DEVICE,
        connection: ConnectionState = ConnectionState.ABSENT,
        profile: ProfileState = ProfileState.NOT_SCANNED,
        session: CoordinatorSessionState = CoordinatorSessionState.ABSENT,
    ) = CoordinatorSnapshot(
        hardwareState = hardware,
        connectionState = connection,
        profileState = profile,
        sessionState = session,
    )

    // ---- Basic state derivation ----

    @Test
    fun `no device -- IDLE`() {
        val ctrl = OutputPathController()
        val result = ctrl.evaluate(snapshot(hardware = HardwareState.NO_DEVICE))
        assertEquals(OutputPathState.IDLE, result)
    }

    @Test
    fun `permission denied -- IDLE`() {
        val ctrl = OutputPathController()
        val result = ctrl.evaluate(snapshot(
            hardware = HardwareState.DEVICE_ATTACHED_PERMISSION_DENIED,
        ))
        assertEquals(OutputPathState.IDLE, result)
    }

    @Test
    fun `no permission -- PERMISSION_PENDING`() {
        val ctrl = OutputPathController()
        val result = ctrl.evaluate(snapshot(
            hardware = HardwareState.DEVICE_ATTACHED_NO_PERMISSION,
        ))
        assertEquals(OutputPathState.PERMISSION_PENDING, result)
    }

    @Test
    fun `permitted and session active -- USB_DAC`() {
        val ctrl = OutputPathController()
        val result = ctrl.evaluate(snapshot(
            hardware = HardwareState.DEVICE_ATTACHED_PERMITTED,
            connection = ConnectionState.OPEN,
            session = CoordinatorSessionState.RUNNING,
        ))
        assertEquals(OutputPathState.USB_DAC, result)
    }

    @Test
    fun `permitted connection open no session -- TRANSITIONING`() {
        val ctrl = OutputPathController()
        val result = ctrl.evaluate(snapshot(
            hardware = HardwareState.DEVICE_ATTACHED_PERMITTED,
            connection = ConnectionState.OPEN,
            session = CoordinatorSessionState.ABSENT,
        ))
        assertEquals(OutputPathState.TRANSITIONING, result)
    }

    // ---- TRANSITIONING timeout (F12) ----

    @Test
    fun `TRANSITIONING resolves to IDLE on timeout`() {
        val ctrl = OutputPathController(transitionTimeoutMs = 2000L)
        val snap = snapshot(
            hardware = HardwareState.DEVICE_ATTACHED_PERMITTED,
            connection = ConnectionState.OPEN,
            session = CoordinatorSessionState.ABSENT,
        )
        // First evaluation enters TRANSITIONING at t=0
        ctrl.evaluate(snap, nowMs = 0)
        // At t=1999, still TRANSITIONING
        assertEquals(OutputPathState.TRANSITIONING, ctrl.evaluate(snap, nowMs = 1999))
        // At t=2001, timeout expired → IDLE
        assertEquals(OutputPathState.IDLE, ctrl.evaluate(snap, nowMs = 2001))
    }

    // ---- Disconnect during TRANSITIONING ----

    @Test
    fun `disconnect during TRANSITIONING -- immediate IDLE`() {
        val ctrl = OutputPathController()
        val transitioning = snapshot(
            hardware = HardwareState.DEVICE_ATTACHED_PERMITTED,
            connection = ConnectionState.OPEN,
            session = CoordinatorSessionState.ABSENT,
        )
        ctrl.evaluate(transitioning, nowMs = 0)
        assertEquals(OutputPathState.TRANSITIONING, ctrl.state)

        // Device disconnects
        val disconnected = snapshot(hardware = HardwareState.NO_DEVICE)
        ctrl.evaluate(disconnected, nowMs = 500)
        assertEquals(OutputPathState.IDLE, ctrl.state)
    }

    // ---- Default state ----

    @Test
    fun `default state is IDLE`() {
        val ctrl = OutputPathController()
        assertEquals(OutputPathState.IDLE, ctrl.state)
    }

    // ---- TRANSITIONING to USB_DAC on session start ----

    @Test
    fun `TRANSITIONING resolves to USB_DAC when session starts`() {
        val ctrl = OutputPathController()
        val transitioning = snapshot(
            hardware = HardwareState.DEVICE_ATTACHED_PERMITTED,
            connection = ConnectionState.OPEN,
            session = CoordinatorSessionState.ABSENT,
        )
        ctrl.evaluate(transitioning, nowMs = 0)
        assertEquals(OutputPathState.TRANSITIONING, ctrl.state)

        // Session becomes active
        val active = snapshot(
            hardware = HardwareState.DEVICE_ATTACHED_PERMITTED,
            connection = ConnectionState.OPEN,
            session = CoordinatorSessionState.RUNNING,
        )
        ctrl.evaluate(active, nowMs = 500)
        assertEquals(OutputPathState.USB_DAC, ctrl.state)
    }
}
