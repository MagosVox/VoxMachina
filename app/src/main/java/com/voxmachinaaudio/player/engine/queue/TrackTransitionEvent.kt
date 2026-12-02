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

import com.voxmachinaaudio.player.engine.workflow.OneFilePlaybackRequest

/**
 * Emitted by [PlaybackQueueCoordinator] at every track boundary
 * on a dedicated SharedFlow — not embedded in [QueueSnapshot][com.voxmachinaaudio.player.audio.diagnostics.QueueSnapshot].
 *
 * Emitted before the QueueSnapshot reflecting the new track
 * becomes observable. Sub-charter Laws D2, D3.
 */
data class TrackTransitionEvent(
    val fromTrack: OneFilePlaybackRequest?,
    val toTrack: OneFilePlaybackRequest,
    val transitionType: TransitionPolicy,
    val feasibility: TransitionFeasibility,
    val commitPath: TransitionCommitPath,
    val generation: Long,
    val timestampMs: Long,
)
