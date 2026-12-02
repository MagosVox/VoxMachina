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

// Heretical's own session state contracts; engine.session.* types are forbidden here.
// Zero engine.* or audio.* imports.
package com.voxmachinaaudio.player.heretical.session

/**
 * Lifecycle state of a heretical streaming session.
 *
 * Heretical's own version of the USB pipeline's `engine.session.SessionState`.
 * Complete segregation prohibits importing engine.session.*; this is a lean copy
 * scoped to the states the heretical pacing loop actually uses.
 *
 * Note: [HereticalSessionSnapshot] uses a parallel
 * [com.voxmachinaaudio.player.heretical.session.HereticalSessionState] defined
 * there. This file adds the STREAMING-session-specific
 * states needed by [HereticalStreamingSession].
 */
internal enum class SessionState {
    IDLE,
    STREAMING,
    PAUSED,
    COMPLETED,
    CANCELLED,
    ERROR,
}

/** Whether this state is terminal (no further state transitions possible). */
internal val SessionState.isTerminal: Boolean
    get() = this == SessionState.COMPLETED || this == SessionState.CANCELLED || this == SessionState.ERROR

/**
 * Terminal outcome of a heretical streaming session.
 *
 * Heretical's own version of `engine.session.SessionOutcome`. Fewer values than the USB
 * pipeline (no USB-specific outcomes like PAUSE_DRAIN_FAILURE).
 */
internal enum class SessionOutcome {
    COMPLETED,
    CANCELLED,
    ERROR,
}
