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

package com.voxmachinaaudio.player.audio.diagnostics

import com.voxmachinaaudio.player.engine.queue.RepeatMode
import com.voxmachinaaudio.player.engine.queue.ShuffleMode
import com.voxmachinaaudio.player.engine.queue.QueueDisplayEntry
import com.voxmachinaaudio.player.engine.queue.TransitionCommitPath
import com.voxmachinaaudio.player.engine.queue.TransitionFeasibility
import com.voxmachinaaudio.player.engine.queue.TransitionPolicy
import com.voxmachinaaudio.player.engine.workflow.OneFilePlaybackRequest

/**
 * Event-driven diagnostic snapshot of queue state.
 * Added to [PlaybackDiagnostics]. Sub-charter Law D1.
 *
 * Advisory: [currentTrack], [nextTrack], [previousTrack] carry
 * [OneFilePlaybackRequest]. If this type grows heavy, prefer
 * compact identifiers in future. Sub-charter diagnostic advisory.
 */
data class QueueSnapshot(
    val currentIndex: Int,
    val queueSize: Int,
    val currentTrack: OneFilePlaybackRequest?,
    val nextTrack: OneFilePlaybackRequest?,
    val previousTrack: OneFilePlaybackRequest?,
    val repeatMode: RepeatMode,
    val shuffleMode: ShuffleMode,
    val transitionPolicy: TransitionPolicy,
    val prewarmState: String,
    val transitionFeasibility: TransitionFeasibility?,
    val lastCommitPath: TransitionCommitPath?,
    val currentGeneration: Long,
    /**
     * UI-facing transition activity — derived from coordinator internals.
     * Drives the cog glow and rotation speed on NowPlayingScreen.
     * Outlives the prewarm controller's internal state machine.
     * Law D1, D3, E1 (consumer: NowPlayingScreen cog).
     */
    val transitionActivity: TransitionActivityState = TransitionActivityState.INACTIVE,
    /** Display-ordered track list for queue browser UI. Shuffle-resolved by QueueManager.
     *  Each entry carries rawIndex for jumpTo/removeTrack mapping. Charter Law: UI must
     *  not compute ordering. */
    val displayOrder: List<QueueDisplayEntry> = emptyList(),
    /** Current track's position in [displayOrder]. -1 if empty. */
    val currentDisplayIndex: Int = -1,
)

/**
 * UI-facing track transition activity state.
 *
 * Derived from coordinator fields in [PlaybackQueueCoordinator.snapshot()].
 * Not a new state machine — a pure read-only projection of existing truth.
 * The prewarm controller's raw [prewarmState] stays for diagnostics;
 * this enum answers the UI question: "is a transition in progress?"
 *
 * Law D3 (enum, not string).
 */
enum class TransitionActivityState {
    /** No transition in progress. Cog at base speed, no glow. */
    INACTIVE,
    /** Prewarm building a pipeline. Cog accelerating, glow building. */
    PREWARMING,
    /** Same-regime swap staged, waiting for drain. Cog holds elevated speed + glow. */
    SWAP_ARMED,
    /** Regime break pending — waiting for session cycle. Subdued glow. */
    TRANSPORT_CYCLE_PENDING,
}
