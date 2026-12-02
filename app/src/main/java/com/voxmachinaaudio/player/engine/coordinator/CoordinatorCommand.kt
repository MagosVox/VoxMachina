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
 * Commands emitted by [PlaybackCoordinator] for the adapter layer to execute.
 *
 * Commands are intentions — the adapter layer executes them using real
 * Android APIs. The coordinator does not know how commands are fulfilled.
 */
sealed interface CoordinatorCommand {

    /** Request USB permission from the system. */
    data object RequestPermission : CoordinatorCommand

    /** Open the USB device connection and scan descriptors. */
    data object OpenConnectionAndScan : CoordinatorCommand

    /**
     * Create a streaming session via SessionFactory.
     *
     * [epoch] is the launch epoch minted by [PlaybackCoordinator.handleStartRequested].
     * The dispatcher creates one `Launch` record
     * per epoch and asks [PlaybackCoordinator.isLaunchAborted] at entry whether a
     * StopSession already interrupted this very launch — closing the gap between
     * the FSM's STARTING transition and the launch's own guard existing.
     */
    data class CreateSession(val epoch: Long) : CoordinatorCommand

    /** Start the already-created session. */
    data object StartSession : CoordinatorCommand

    /** Stop the active session gracefully. */
    data object StopSession : CoordinatorCommand

    /** Invalidate the session immediately (surprise removal or error). */
    data object InvalidateSession : CoordinatorCommand

    /** Close the USB device connection. */
    data object CloseConnection : CoordinatorCommand
}
