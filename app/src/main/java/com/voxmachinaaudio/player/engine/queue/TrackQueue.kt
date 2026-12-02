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
 * Immutable description of the queue's current traversal state.
 *
 * Owned by [QueueManager]. The coordinator queries it — does not
 * compute or store permutation state. Sub-charter Law Q8.
 *
 * Advisory: keep compact. This is carried in [QueueSnapshot][com.voxmachinaaudio.player.audio.diagnostics.QueueSnapshot]
 * which is emitted frequently. Sub-charter diagnostic advisory.
 */
data class TrackQueue(
    val tracks: List<OneFilePlaybackRequest>,
    val currentIndex: Int,
    val repeatMode: RepeatMode,
    val shuffleMode: ShuffleMode,
    /** Fisher-Yates permutation of indices. Null when [ShuffleMode.OFF]. */
    val shuffleOrder: List<Int>?,
)

/**
 * One entry in the display-ordered track list for the queue browser UI.
 * Carries [rawIndex] for engine jumpTo/removeTrack calls.
 * Resolved by [QueueManager] — UI never computes ordering. Charter Law.
 */
data class QueueDisplayEntry(
    val displayIndex: Int,
    val rawIndex: Int,
    /** Stable identity across removals and shuffles. Monotonic per queue lifetime. */
    val entryId: Long,
    val request: OneFilePlaybackRequest,
)
