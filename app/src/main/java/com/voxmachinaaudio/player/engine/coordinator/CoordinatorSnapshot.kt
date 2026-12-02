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

package com.voxmachinaaudio.player.engine.coordinator

import com.voxmachinaaudio.player.engine.EngineError
import com.voxmachinaaudio.player.engine.session.SessionSnapshot

/**
 * Single immutable truth surface for the coordinator's current state.
 *
 * Every question about the current lifecycle is answerable from this snapshot:
 * - Is a device present?
 * - Is permission granted?
 * - Is the connection valid?
 * - Are profiles available?
 * - Is a session active and in what state?
 * - What was the last error?
 * - Did a detach occur?
 * - Is it lawful to start a new session?
 *
 * Diagnostics mapping (section XIII):
 * - Last attach event → [deviceId]/[deviceName] populated, [hardwareState] != NO_DEVICE
 * - Last detach event → [detachOccurred] flag
 * - Last permission change → [hardwareState] (PERMITTED / PERMISSION_DENIED / NO_PERMISSION)
 * - Last connection failure → [errors] when [profileState] == SCAN_FAILED
 * - Last scan failure → [profileState] == SCAN_FAILED + [errors]
 * - Last session terminal → [sessionState] (TERMINAL_*) + [errors]
 */
data class CoordinatorSnapshot(
    val hardwareState: HardwareState,
    val connectionState: ConnectionState,
    val profileState: ProfileState,
    val sessionState: CoordinatorSessionState,
    val deviceId: String? = null,
    val deviceName: String? = null,
    val hasProfiles: Boolean = false,
    val profileCount: Int = 0,
    val specSummary: String? = null,
    val sessionSnapshot: SessionSnapshot? = null,
    val errors: List<EngineError> = emptyList(),
    val detachOccurred: Boolean = false,
    val isStartLawful: Boolean = false,
) {
    companion object {
        /** Empty snapshot for pre-bind state — no device, no session. */
        val EMPTY = CoordinatorSnapshot(
            hardwareState = HardwareState.NO_DEVICE,
            connectionState = ConnectionState.ABSENT,
            profileState = ProfileState.NOT_SCANNED,
            sessionState = CoordinatorSessionState.ABSENT,
        )
    }
}
