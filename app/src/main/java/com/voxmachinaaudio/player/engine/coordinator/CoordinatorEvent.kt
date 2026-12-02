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

import com.voxmachinaaudio.player.audio.DescriptorProfile
import com.voxmachinaaudio.player.audio.StreamSpec
import com.voxmachinaaudio.player.engine.session.StreamingSession
import com.voxmachinaaudio.player.engine.session.SessionOutcome

/**
 * External stimuli into the [PlaybackCoordinator].
 *
 * Events are pure data. The coordinator processes them synchronously —
 * no coroutines inside the core state machine.
 */
sealed interface CoordinatorEvent {

    /** USB device physically attached. */
    data class DeviceAttached(val deviceId: String, val deviceName: String) : CoordinatorEvent

    /** USB device physically detached (surprise removal). */
    data object DeviceDetached : CoordinatorEvent

    /** USB permission granted by the system. */
    data object PermissionGranted : CoordinatorEvent

    /** USB permission denied by the user or system. */
    data object PermissionDenied : CoordinatorEvent

    /** Descriptor scanning completed successfully. */
    data class ScanCompleted(
        val profiles: List<DescriptorProfile>,
        val spec: StreamSpec?,
    ) : CoordinatorEvent

    /** Descriptor scanning failed. */
    data class ScanFailed(val reason: String) : CoordinatorEvent

    /** Session was created by the adapter and is ready to start. */
    data class SessionCreated(val session: StreamingSession) : CoordinatorEvent

    /** Session reached a terminal state. */
    data class SessionTerminated(val outcome: SessionOutcome, val error: String?) : CoordinatorEvent

    /** User requested to start a session. */
    data object StartRequested : CoordinatorEvent

    /** User requested to stop the active session. */
    data object StopRequested : CoordinatorEvent

    // Halt-claim errors are cleared on device attach and on scan success
    // (PlaybackCoordinator.clearErrorsMatching), not by a delivery event.
}
