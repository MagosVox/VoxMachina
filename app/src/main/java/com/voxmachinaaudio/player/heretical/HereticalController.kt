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

// Simple state machine for the heretical pipeline; no engine.* or audio.* imports.
package com.voxmachinaaudio.player.heretical

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Heretical pipeline controller state.
 *
 * Simple five-value FSM: the pipeline is either doing nothing, preparing a session,
 * actively playing, paused, or fully stopped. Transitions are enforced by
 * [HereticalController].
 */
public enum class HereticalControllerState {
    /** No session has been requested. Initial state. */
    Idle,
    /** A session is being constructed and the audio source is being opened. */
    Preparing,
    /** Session is running; audio is being written to AudioTrack. */
    Playing,
    /** Session is active but paused; AudioTrack is paused. */
    Paused,
    /** Session has ended (completed, cancelled, or error). Equivalent to [Idle] for the next action. */
    Stopped,
}

/**
 * Heretical pipeline controller — owns the [HereticalControllerState] FSM.
 *
 * This is the authoritative state owner for the heretical pipeline. All lifecycle actors
 * ([HereticalLifecycleManager], [HereticalQueueWorker]) read and write state through here.
 * The [HereticalPipeline] holds the single instance.
 *
 * ## State transitions (simple, linear)
 *
 * ```
 * Idle → Preparing → Playing → Paused → Playing
 *                           → Stopped → Idle (via next play request)
 * ```
 *
 * [forceStopped] is used for error paths that may arrive from any state.
 *
 * ## Unwired island discipline
 *
 * This controller is not wired to `PlaybackService`. The [HereticalPipeline] drives it
 * internally and the service calls `HereticalPipeline` methods directly.
 */
public class HereticalController {

    private val _state = MutableStateFlow<HereticalControllerState>(HereticalControllerState.Idle)

    /** Observable pipeline controller state. */
    public val state: StateFlow<HereticalControllerState> = _state.asStateFlow()

    /** Transition to [HereticalControllerState.Preparing]. Valid from [Idle] or [Stopped]. */
    internal fun startPreparing() {
        _state.value = HereticalControllerState.Preparing
    }

    /** Transition to [HereticalControllerState.Playing]. Valid from [Preparing] or [Paused]. */
    internal fun startPlaying() {
        _state.value = HereticalControllerState.Playing
    }

    /** Transition to [HereticalControllerState.Paused]. Valid from [Playing]. */
    internal fun setPaused() {
        _state.value = HereticalControllerState.Paused
    }

    /** Transition to [HereticalControllerState.Stopped]. Valid from any state. */
    internal fun setStopped() {
        _state.value = HereticalControllerState.Stopped
    }

    /** Force-stop from any state (error path). */
    internal fun forceStopped() {
        _state.value = HereticalControllerState.Stopped
    }

    /** Reset to [Idle] after a [Stopped] state, ready for the next play request. */
    internal fun resetToIdle() {
        _state.value = HereticalControllerState.Idle
    }
}
