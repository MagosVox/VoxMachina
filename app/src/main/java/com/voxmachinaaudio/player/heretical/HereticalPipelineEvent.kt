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

// Replaces engine.coordinator.CoordinatorEvent and engine.queue.QueueEvent.
// The service will translate HereticalPipelineEvent into its own event buses.
// Zero engine.* or audio.* imports.
package com.voxmachinaaudio.player.heretical

/**
 * Pipeline lifecycle events emitted by the heretical pipeline.
 *
 * Replaces direct imports of [engine.coordinator.CoordinatorEvent] and
 * [engine.queue.QueueEvent] (complete segregation). The pipeline dispatches these events through injected lambdas
 * typed with this sealed hierarchy — the service adapts them to its own event buses.
 *
 * ## Scope
 * Only events the heretical pipeline needs to communicate outward are modelled here.
 * Engine-internal USB/UAC events are absent by construction — the heretical pipeline
 * is AudioTrack-only.
 */
public sealed class HereticalPipelineEvent {

    /**
     * The current session ended normally (source exhausted / track complete).
     * [positionFrames] is the final rendered frame count at completion.
     * [endedAtShapeChange] is true when the session's FFmpeg decoder ended where a decoded frame
     * changed shape: the track still completes and the queue advances; the service raises the
     * decode-failure notice.
     */
    public data class SessionCompleted(
        val positionFrames: Long,
        val endedAtShapeChange: Boolean = false,
    ) : HereticalPipelineEvent()

    /**
     * The current session was cancelled by an explicit stop/skip request.
     * [positionFrames] is the frame count at the point of cancellation.
     */
    public data class SessionCancelled(
        val positionFrames: Long,
    ) : HereticalPipelineEvent()

    /**
     * The current session terminated due to an unrecoverable error.
     * [message] is a human-readable description for diagnostics.
     */
    public data class SessionError(
        val message: String,
    ) : HereticalPipelineEvent()

    /**
     * Session creation was rejected before audio output was acquired.
     * [reason] is a human-readable rejection message (Charter §VI Anti-Pattern 1 —
     * no silent fallback).
     */
    public data class SessionRejected(
        val reason: String,
    ) : HereticalPipelineEvent()

    /**
     * No session was started because the heretical queue is empty (no track loaded).
     *
     * Distinct from [SessionRejected]: creation was never attempted — this is a
     * benign empty state, NOT a rejection. Consumers MUST treat it as a no-op and
     * MUST NOT surface it as a user-facing error. Modelled
     * as an object — the empty state carries no payload.
     */
    public object SessionEmpty : HereticalPipelineEvent()
}
