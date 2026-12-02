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

package com.voxmachinaaudio.player.common

/**
 * Pipeline-agnostic transport FSM state.
 *
 * Used by [PlaybackController] to expose a common active/paused/idle
 * predicate to the host without leaking pipeline-internal state types
 * (e.g. [com.voxmachinaaudio.player.heretical.HereticalControllerState]
 * or [com.voxmachinaaudio.player.engine.coordinator.CoordinatorState]).
 *
 * Mapping contract (each adapter is responsible for faithful translation):
 * - [Idle]      — no session; no output claim held.
 * - [Preparing] — session construction under way; output claim may be opening.
 * - [Playing]   — session active and producing audio.
 * - [Paused]    — session active but AudioTrack/USB stream paused.
 * - [Stopped]   — session ended; output claim released; ready for next [PlaybackController.play].
 */
public enum class TransportState {
    /** No session in progress. */
    Idle,
    /** Session construction started; first audio has not yet been written. */
    Preparing,
    /** Audio is being produced and delivered to the output hardware. */
    Playing,
    /** Session active but output is paused; position is preserved. */
    Paused,
    /** Session has ended (completed, cancelled, or error). Equivalent to [Idle] for command acceptance. */
    Stopped,
}
