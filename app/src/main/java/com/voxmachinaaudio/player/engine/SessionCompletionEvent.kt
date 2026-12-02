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

package com.voxmachinaaudio.player.engine

import com.voxmachinaaudio.player.audio.diagnostics.PlaybackDiagnostics
import com.voxmachinaaudio.player.engine.session.SessionOutcome

/**
 * Emitted by [PlaybackEngine] when a session completes (success, cancel, or error).
 *
 * Consumers (ViewModel) collect this to accumulate trial results.
 * The engine does not own trial result history — that is a UI/harness concern.
 */
data class SessionCompletionEvent(
    val trialType: String,
    val timestamp: String,
    val durationMs: Long,
    val outcome: SessionOutcome,
    val error: String?,
    val playbackDiagnostics: PlaybackDiagnostics,
)
