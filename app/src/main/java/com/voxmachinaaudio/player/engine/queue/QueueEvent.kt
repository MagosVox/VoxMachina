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

import com.voxmachinaaudio.player.engine.session.SessionOutcome
import com.voxmachinaaudio.player.engine.workflow.OneFilePlaybackRequest

sealed interface QueueEvent {
    /**
     * User requests playback of a queue.
     *
     * [continuous]: the bridge's cut-over discriminator held at the tap, so the
     * coordinator replaces the queue and cuts to the new current track by T14 with no `StopSession`. False (the
     * default) is the cold start.
     *
     * [fromOverride]: the track the listener hears at the tap, captured
     * by the bridge before its pointer return ([QueueEventBridge.cancelSpeculation]). It becomes the cut's `fromTrack`,
     * which the listening record (SanctumWriter) uses to close the outgoing track's play, as [JumpTo]'s path does through
     * `handleJumpTo(fromOverride)`. Null: the queue's current track. Read only when [continuous].
     *
     * [keepOrder]: a restart of the queue's own tracks. The pointer moves to [startIndex] and entry ids stand. So
     * does the order, except that under shuffle a start entry further on is first moved to directly before the pointer's entry.
     */
    data class PlayQueue(
        val tracks: List<OneFilePlaybackRequest>,
        val startIndex: Int = 0,
        val continuous: Boolean = false,
        val fromOverride: OneFilePlaybackRequest? = null,
        val keepOrder: Boolean = false,
    ) : QueueEvent

    /** User requests next track. Generation incremented. */
    data object SkipNext : QueueEvent

    /** User requests previous track. Generation incremented. */
    data class SkipPrevious(val elapsedMs: Long = 0L) : QueueEvent

    /** User requests stop. Generation incremented. */
    data object Stop : QueueEvent

    /** User changes repeat mode. */
    data class SetRepeatMode(val mode: RepeatMode) : QueueEvent

    /** User changes shuffle mode. */
    data class SetShuffleMode(val mode: ShuffleMode) : QueueEvent

    /** Pre-warm context updated. */
    data class PrewarmUpdated(val context: PrewarmContext) : QueueEvent

    /** Active session terminated. */
    data class SessionTerminated(
        val outcome: SessionOutcome,
        val framesEmitted: Long,
    ) : QueueEvent

    /** Pacing update — check pre-warm trigger threshold. */
    data class PacingUpdate(
        val framesEmitted: Long,
        val targetFrames: Long,
        val outputSampleRateHz: Int,
        val pipelineDepthFrames: Long = 0,
        val isReservoirStrategy: Boolean = false,
        /** True when emission is complete (source exhausted or target reached). */
        val emissionComplete: Boolean = false,
        /**
         * Number of pending boundary transitions. Serves the stay-latch reset guard (SR) in
         * `pacingPrewarmCommands`; it does not offset the prewarm lookahead (§TR6(a) advances the pointer at the commit, so the next track is `peekTrack(1)`).
         */
        val pendingTransitionCount: Int = 0,
        /** The armed mix's audible span in the [framesEmitted] domain (-1 = none; every non-Passage session). */
        val passageMixStartFrames: Long = -1L,
        val passageMixEndFrames: Long = -1L,
        /**
         * The live decimator pipeline's producer HOLDs at its track's end awaiting the
         * bridge's verdict (a queue session on any USB transport, no join ticket staged, no no-successor verdict declared). Derived by the
         * lifecycle manager from the pipeline's join host on every tick, never latched; false for every other pipeline.
         */
        val holdAwaitingVerdict: Boolean = false,
    ) : QueueEvent

    /** §SC16: Restart current track at a specific position (frames, not ms). */
    data class RestartCurrentAtFrame(val trackRelativeFrame: Long) : QueueEvent

    /**
     * §SC16: Restart current track at a wallclock-ms position (Living Volume — DVC
     * immediate-rebuild). Conversion to frames happens at adopt-time using the new
     * session's rate — never pre-converted at the dispatch site using the old session's
     * rate, which would produce catastrophic mis-seek across DSD-Native↔PCM domain changes.
     */
    data class RestartCurrentAtPositionMs(val positionMs: Long) : QueueEvent

    /** Append tracks to end of queue. */
    data class AppendTracks(val tracks: List<OneFilePlaybackRequest>) : QueueEvent

    /** Insert tracks after currently playing track. */
    data class InsertAfterCurrent(val tracks: List<OneFilePlaybackRequest>) : QueueEvent

    /**
     * Jump to a specific track by raw index. Queue browser UI.
     *
     * [pointerReturned]: the tap's `cancelSpeculation` returned the pointer from a
     * committed track to the sounding one. The session has already swapped to the committed track, so a jump to the
     * returned index must not take the same-index short-circuit; it restarts the sounding track by the ordinary path.
     */
    data class JumpTo(val rawIndex: Int, val pointerReturned: Boolean = false) : QueueEvent

    /**
     * A drain-swap transition whose committed track the listener removed inside its
     * commit window reached its audible boundary; the outgoing track has finished whole. Raised by the bridge only.
     * The handler re-verifies [expectedGeneration] (the generation at the boundary) under `queueLock` and does nothing
     * if a navigation moved it. Otherwise it jumps to [successorEntryId] (the removed track's successor in play order,
     * still queued) through the T14 door, or, with no successor, ends the queue after the outgoing track. [fromTrack]
     * is the outgoing track, the one the listener heard and saw: the jump's transition names it.
     */
    data class WithdrawnCommitBoundary(
        val fromTrack: OneFilePlaybackRequest?,
        val successorEntryId: Long?,
        val expectedGeneration: Long,
    ) : QueueEvent

    /**
     * Remove a track by raw index. Queue browser UI.
     *
     * [continuous]: set by the bridge alone, when the removed entry is the current
     * track, no commit window is open and the cut-over discriminator holds on a queue that keeps at least one track.
     * The coordinator then cuts to the track the removal makes current by T14 instead of stopping the session. Default
     * false: the ordinary removal.
     */
    data class RemoveTrack(val rawIndex: Int, val continuous: Boolean = false) : QueueEvent

    /**
     * Remove a track by STABLE entry id (identity-targeted). Queue rail swipe-delete.
     *
     * The coordinator resolves the id to a fresh raw index at process time and routes
     * through the same removal logic as [RemoveTrack], so a stale display/raw index from a
     * just-reordered tile cannot delete the wrong track.
     *
     * [continuous]: as [RemoveTrack.continuous], carried through to it.
     */
    data class RemoveTrackByEntryId(val entryId: Long, val continuous: Boolean = false) : QueueEvent

    /**
     * Move a track by DISPLAY indices. Queue rail reorder.
     *
     * Coordinate space is intentionally DISPLAY (not raw) — reorder is position-targeted
     * (which slot moves where), distinct from [RemoveTrack]'s raw-index targeting.
     * [QueueManager.moveDisplayEntry] performs all display→raw/permutation translation.
     * No generation change — queue shape mutation only.
     */
    data class MoveTrack(val fromDisplay: Int, val toDisplay: Int) : QueueEvent
}
