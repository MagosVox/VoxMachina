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

import com.voxmachinaaudio.player.engine.regime.TransportRegime
import com.voxmachinaaudio.player.engine.session.SessionPayload
import com.voxmachinaaudio.player.engine.workflow.OneFilePlaybackRequest

/**
 * Lifecycle state of the pre-warm pipeline for the next track.
 *
 * Every instance carries the generation at which it was created.
 * A [Ready] context whose generation does not match the authoritative
 * generation is stale and must be released without becoming current.
 *
 * Sub-charter Laws P1, P2.
 */
sealed class PrewarmContext {

    /** No pre-warm active. */
    object Idle : PrewarmContext()

    /**
     * Pipeline under construction.
     * Cancellable at any commit boundary via generation check.
     */
    class Building(
        val request: OneFilePlaybackRequest,
        val generation: Long,
        /** The queue entry the prewarm was begun for; null when unknown. A context whose
         *  target is not [QueueManager.trueNextEntryId] is dropped by the coordinator. */
        val targetEntryId: Long? = null,
    ) : PrewarmContext()

    /**
     * Ring buffer filled. [TransitionFeasibility] computed.
     * Awaiting transition. Stale if generation does not match.
     */
    class Ready(
        val request: OneFilePlaybackRequest,
        val payload: SessionPayload,
        /** The transport regime the next track requires. Law TR1.
         *  Null = unknown or rejected under current policy — forces REGIME_BREAK. */
        val regime: TransportRegime?,
        val feasibility: TransitionFeasibility,
        val generation: Long,
        /** Prewarm orchestrator build-time truth — carried from buildPipelineForPrewarm. */
        val sourceMetadata: com.voxmachinaaudio.player.audio.diagnostics.SourceMetadata? = null,
        val targetFrames: Long = 0,
        val fileDurationMs: Long? = null,
        val resolvedMimeType: String? = null,
        /** DV truth snapshot from prewarm build time. */
        val digitalVolumeEnabled: Boolean = false,
        /** See
         *  [PrewarmController.PipelineBuildResult.decoderPath]. */
        val decoderPath: com.voxmachinaaudio.player.audio.diagnostics.DecoderPath? = null,
        val wideOutputTargetSnapshot: com.voxmachinaaudio.player.common.WideOutputTarget? = null,
        /** See [Building.targetEntryId]. */
        val targetEntryId: Long? = null,
    ) : PrewarmContext()

    /**
     * Pre-warm failed.
     *
     * Does not guarantee a transition. Before initiating any
     * transition the coordinator must confirm:
     *   - a valid next track exists
     *   - playback intent has not been superseded
     * Sub-charter Law P1.
     */
    class Failed(
        val request: OneFilePlaybackRequest,
        val reason: String,
        val generation: Long,
        /** See [Building.targetEntryId]. */
        val targetEntryId: Long? = null,
    ) : PrewarmContext()
}
