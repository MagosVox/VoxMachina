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

/**
 * Hardware presence and permission truth.
 *
 * Combines device attachment and permission state into a single dimension
 * because they are logically sequential: a device must be attached before
 * permission can be requested, and permission is meaningless without a device.
 */
enum class HardwareState {
    NO_DEVICE,
    DEVICE_ATTACHED_NO_PERMISSION,
    DEVICE_ATTACHED_PERMISSION_DENIED,
    DEVICE_ATTACHED_PERMITTED,
}

/**
 * USB connection validity.
 *
 * ABSENT → OPEN when the adapter opens the device connection.
 * OPEN → INVALID on surprise removal (device yanked while connection held).
 * INVALID → ABSENT on cleanup or reattach.
 */
enum class ConnectionState {
    ABSENT,
    OPEN,
    INVALID,
}

/**
 * Descriptor profile scanning state.
 *
 * Scanning is a distinct phase from session creation: profiles must be
 * scanned and a spec selected before any session can be created.
 */
enum class ProfileState {
    NOT_SCANNED,
    SCANNING,
    SCANNED,
    SCAN_FAILED,
}

/**
 * Session lifecycle as seen by the coordinator.
 *
 * Terminal states are absorbing within a single session lifecycle.
 * A new session can only be created when the coordinator is in ABSENT
 * or a terminal state (and all other preconditions are met).
 */
enum class CoordinatorSessionState {
    ABSENT,
    STARTING,
    RUNNING,
    STOPPING,
    TERMINAL_COMPLETED,
    TERMINAL_CANCELLED,
    TERMINAL_ERROR,
    ;

    val isTerminal: Boolean
        get() = this == TERMINAL_COMPLETED || this == TERMINAL_CANCELLED || this == TERMINAL_ERROR

    val isActive: Boolean
        get() = this == STARTING || this == RUNNING || this == STOPPING
}
