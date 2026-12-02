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

import com.voxmachinaaudio.player.audio.diagnostics.QueueSnapshot
import com.voxmachinaaudio.player.engine.session.SessionPayload
import com.voxmachinaaudio.player.engine.workflow.OneFilePlaybackRequest

sealed interface QueueCommand {
    /** Start session for this track with this payload (prewarmed) or null (cold-start). */
    data class StartTrack(
        val request: OneFilePlaybackRequest,
        val payload: SessionPayload?,
        val generation: Long,
        /** Prewarm build-time truth. Non-null when payload was prewarmed.
         *  Null when cold-starting (no prewarm — engine builds its own pipeline). */
        val prewarmSourceMetadata: com.voxmachinaaudio.player.audio.diagnostics.SourceMetadata? = null,
        /** The decoder
         *  that ACTUALLY produced the prewarmed integer-bypass bytes, threaded
         *  alongside [prewarmSourceMetadata] rather than re-derived from it. See
         *  [com.voxmachinaaudio.player.engine.queue.PrewarmController.PipelineBuildResult.decoderPath]. */
        val prewarmIntegerDecoderPath: com.voxmachinaaudio.player.audio.diagnostics.DecoderPath? = null,
        val prewarmTargetFrames: Long = 0,
        val prewarmFileDurationMs: Long? = null,
        val prewarmResolvedMimeType: String? = null,
        /** DV truth snapshot. Non-null from prewarmed paths; null for cold starts
         *  (engine fills from digitalVolumeEnabledLive at StartTrack entry). */
        val digitalVolumeEnabled: Boolean? = null,
        /** §SC16: When non-null, engine seeks to this track-relative frame after session start. */
        val seekFrame: Long? = null,
        /**
         * §SC16: When non-null, engine converts this ms value to frames at adopt-time using
         * the NEW session's sample rate, then seeks to (trackOffsetFrames + convertedFrame).
         * Mutually exclusive with [seekFrame] — exactly one may be non-null at a time.
         * Pre-conversion at the dispatch site using the OLD session's rate is forbidden.
         */
        val seekPositionMs: Long? = null,
        val wideOutputTargetSnapshot: com.voxmachinaaudio.player.common.WideOutputTarget? = null,
    ) : QueueCommand {
        init {
            require(seekFrame == null || seekPositionMs == null) {
                "StartTrack: seekFrame and seekPositionMs are mutually exclusive"
            }
        }
    }

    /**
     * Prepare a deferred drain-swap in the running session. No transport cycle.
     *
     * Only lawful when [TransitionFeasibility] == [TransitionFeasibility.SAME_RENDER_REGIME].
     * The engine stages the new source as pending via the domain-appropriate swappable.
     * The current source drains to exhaustion before auto-commit (§TR6).
     *
     * Queue advance and [TrackTransitionEvent] are deferred to commit time —
     * the engine calls [PlaybackQueueCoordinator.commitDrainSwap] on commit.
     *
     * Payload types:
     * - [SessionPayload.FloatPayload]: staged via [SwappablePcmSource.prepareSwap]
     * - [SessionPayload.IntegerPayload]: staged via [SwappableByteSource.prepareSwap]
     * - [SessionPayload.DopPayload] / [SessionPayload.NativePayload]: staged via
     *   [SwappableDsdByteSource.prepareSwap]
     */
    data class SwapSource(
        val fromTrack: OneFilePlaybackRequest?,
        val request: OneFilePlaybackRequest,
        val payload: SessionPayload,
        val generation: Long,
        /** Prewarm build-time truth for the incoming track. */
        val targetFrames: Long = 0,
        val fileDurationMs: Long? = null,
        val sourceMetadata: com.voxmachinaaudio.player.audio.diagnostics.SourceMetadata? = null,
        /** The decoder that ACTUALLY produced the prewarmed
         *  integer-bypass bytes, threaded alongside [sourceMetadata] rather than
         *  re-derived from it (the same shape [StartTrack.prewarmIntegerDecoderPath]
         *  carries for the cold-build/T14 arms). `null` for float payloads,
         *  local-file integer payloads (whose [sourceMetadata]`.decoderPath` is
         *  already correct), and DSD payloads — see
         *  [com.voxmachinaaudio.player.engine.queue.PrewarmController.PipelineBuildResult.decoderPath]. */
        val decoderPath: com.voxmachinaaudio.player.audio.diagnostics.DecoderPath? = null,
        val wideOutputTargetSnapshot: com.voxmachinaaudio.player.common.WideOutputTarget? = null,
        /** The stable queue entry id of [fromTrack] at dispatch, so the commit window's
         *  pointer return resolves a duplicate request instance to its own entry. Null when unknown. */
        val fromEntryId: Long? = null,
        /** The stable queue entry id of [request] (the staged next track). The bridge's
         *  staging re-verify compares it with [QueueManager.trueNextEntryId] under queueLock. Null when unknown (not checked). */
        val toEntryId: Long? = null,
    ) : QueueCommand

    /** Stop the active session. */
    data object StopSession : QueueCommand

    /** Begin pre-warm for next track. */
    data class BeginPrewarm(
        val request: OneFilePlaybackRequest,
        val generation: Long,
        /** The entry id of [request] when the prewarm was begun
         *  ([QueueManager.trueNextEntryId]); it rides the prewarm contexts so a late result can be checked against the
         *  true next track. Null when unknown. */
        val targetEntryId: Long? = null,
    ) : QueueCommand

    /** Cancel active pre-warm. */
    data object CancelPrewarm : QueueCommand

    /**
     * The coordinator derived, from the live pacing tick, that no
     * same-format continuation will be staged in time for the live decimator pipeline: its producer HOLDs at the end of
     * its track awaiting a verdict (a queue session), no join ticket is staged, and the reservoir has drained to
     * [PrewarmController.HOLD_END_FLOOR_MS]. The bridge declares the verdict: the hold ends in a flush and end of stream,
     * and A's owed tail is emitted while the reservoir still sounds. Idempotent: re-derived every tick until the hold ends.
     * This is the TIMELY end; the session's Phase 2 empty-reservoir backstop (PacedStreamingSession) is its cut-off
     * insurance for when no tick reaches the coordinator. It yields to a staged ticket (staged primed, so a verdict in
     * flight) or a crossed one.
     */
    data object EndHold : QueueCommand

    /** Publish QueueSnapshot to diagnostic surface. */
    data class PublishSnapshot(val snapshot: QueueSnapshot) : QueueCommand

    /** Emit TrackTransitionEvent on SharedFlow. */
    data class EmitTransitionEvent(val event: TrackTransitionEvent) : QueueCommand

    /**
     * queue.T14 — Transport-continuous immediate cut for same-regime manual skips.
     *
     * Issued by [PlaybackQueueCoordinator.handleSkipNext] /
     * [PlaybackQueueCoordinator.handleSkipPrevious] when an active session exists and
     * the generation guard passes. The coordinator advances the queue POINTER at tap time
     * (so ordering is correct regardless of outcome); what is deferred to cut time is the
     * SNAPSHOT publication. [PlaybackQueueCoordinator.commitImmediateCut] calls
     * [com.voxmachinaaudio.player.engine.queue.QueueManager.advanceTo] which is
     * idempotent — the pointer is already at [toTrack].
     *
     * Bridge responsibilities:
     * - Install silence source immediately (old track stops now).
     * - Launch inline build coroutine on Dispatchers.IO carrying generation [generation].
     * - On build success: composite commit guard under `commitGuardLock` →
     *   [PacedStreamingSession.enqueueImmediateCut] (non-suspend) → ack await OUTSIDE
     *   the lock with 500ms timeout → three-way branch on [T14Result]:
     *   `Success` runs post-cut obligations (pending post-ack generation re-check);
     *   `Wedged` falls through to cold-start with NO obligations;
     *   `Superseded` is a silent no-op (a later T14 replaced this one).
     * - On build failure / regime break / stale config: fall through to cold-start
     *   ([StopSession] + [StartTrack]).
     * - Stale generation: discard silently — do NOT issue cold-start.
     *
     * [fromTrack] is the track playing at tap time, captured for transition event reporting.
     * [toTrack] is the target track (already peeked from the queue by the coordinator —
     * the queue pointer has advanced at coordinator level but is NOT committed to snapshot yet).
     * [generation] is the post-increment generation (same value used by StartTrack
     * cold-start path).
     */
    data class ImmediateCutSwap(
        val fromTrack: OneFilePlaybackRequest?,
        val toTrack: OneFilePlaybackRequest,
        val generation: Long,
    ) : QueueCommand
}
