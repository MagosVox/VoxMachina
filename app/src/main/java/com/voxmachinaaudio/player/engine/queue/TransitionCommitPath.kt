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

package com.voxmachinaaudio.player.engine.queue

/**
 * Diagnostic classification of how a track transition was committed.
 *
 * Enriches [TrackTransitionEvent] and [QueueSnapshot][com.voxmachinaaudio.player.audio.diagnostics.QueueSnapshot]
 * with the concrete execution strategy — complementing [TransitionFeasibility] (what was possible)
 * with what actually happened.
 *
 * Law TR10 — diagnostic surface carries commit path for every transition.
 */
enum class TransitionCommitPath {
    /**
     * SAME_RENDER_REGIME + pre-warmed pipeline. Source swapped atomically
     * within the running session. No transport cycle. Law TR4 Case 2.
     */
    SOURCE_SWAP,

    /**
     * REGIME_BREAK. Full transport teardown and rebuild required.
     * Session terminates naturally, new session starts with new regime.
     * Law TR4 Case 4.
     */
    TRANSPORT_CYCLE,

    /**
     * No pre-warm available. Cold start — pipeline built from scratch.
     * Covers: skip (user-initiated), failed pre-warm fallback, no pre-warm
     * at session completion, RepeatMode.ONE restart.
     */
    COLD_START,
}
