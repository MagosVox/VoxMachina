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

package com.voxmachinaaudio.player.engine.session

import com.voxmachinaaudio.player.common.FidelityPolicy
import com.voxmachinaaudio.player.common.PassageAdmission
import com.voxmachinaaudio.player.common.PassageSourceKind

/**
 * What the eligibility test needs of the live session. Gathered lazily,
 * only on a Wide session with L > 0 or S > 0.
 *
 * Writer-side pair: the outgoing duration and source are the track being WRITTEN to the ring (the queue's
 * current entry; §TR6(a) advances the pointer at commit), not the audible one.
 *
 * @property sourceKind the outgoing track's source kind.
 * @property sourceRateHz the outgoing track's source rate (the DSD bit rate for DSD); non-positive is unknown.
 * @property outgoingDurationFrames the outgoing track's declared duration in output frames, or null.
 */
internal class PassageSessionFacts(
    val floatPayloadDomain: Boolean,
    val reservoirTransport: Boolean,
    val outputRateHz: Int,
    val sourceKind: PassageSourceKind,
    val sourceRateHz: Int,
    val outgoingDurationFrames: Long?,
)

/**
 * What the natural fade needs of the next track. Gathered lazily, only when L > 0 and the session
 * facts pass.
 *
 * @property entryId the QueueManager stable entry id of the next track, or null when there is none.
 * @property durationFrames its declared duration in output frames, or null when unknown.
 * @property sourceKind its source kind when the queue entry declares one, else null (probed at prewarm).
 * @property sourceRateHz its declared source rate when known, else null.
 * @property prewarmThresholdMs today's prewarm threshold for this next track (2 s local, 8 s network).
 */
internal class PassageNextFacts(
    val entryId: Long?,
    val durationFrames: Long?,
    val sourceKind: PassageSourceKind?,
    val sourceRateHz: Int?,
    val prewarmThresholdMs: Long = PassageConfig.DEFAULT_PREWARM_THRESHOLD_MS,
)

/**
 * The Passage's eligibility test: a pure function from the
 * session's facts to the [PassageConfig] the bridge publishes.
 *
 * **Policy first.** The session's own classified policy ([PacedStreamingSession.policyClassifiedUnder]) is the first and only thing read when it is not Wide: the result is
 * [PassageConfig.NONE] before the session facts, the slider reads, any queue peek, lock or duration
 * read. The facts arrive as suppliers precisely so that order is structural, not a convention.
 *
 * Eligible means all of:
 * - Wide as the session's own classified policy (null is ineligible);
 * - the float payload domain;
 * - the RESERVOIR transport, read live;
 * - the pair admitted by [PassageAdmission];
 * - for the natural fade: L > 0, a next track, and both durations known;
 * - for the skip fade: S > 0, independent of L.
 *
 * When neither fade is eligible the result is [PassageConfig.NONE], one canonical idle value.
 */
internal object PassageEligibility {
    /**
     * @param policyClassifiedUnder the live session's own classified policy; read before anything else.
     * @param transitionSeconds the natural length L; read only when the policy is Wide, before [session].
     * @param skipSeconds the skip length S; read only when the policy is Wide, before [session].
     * @param session the session facts (diagnostics, sink, durations); invoked only when the policy is Wide
     *   and L or S is above 0, so a default Wide listener (L = S = 0) pays the policy test and the two slider reads only.
     * @param next the next-track facts; invoked only when the natural fade is otherwise possible (L > 0,
     *   the session facts passing, the outgoing duration known). May return null for "no next track".
     */
    inline fun evaluate(
        policyClassifiedUnder: FidelityPolicy?,
        transitionSeconds: () -> Int,
        skipSeconds: () -> Int,
        session: () -> PassageSessionFacts,
        next: () -> PassageNextFacts?,
    ): PassageConfig {
        if (policyClassifiedUnder != FidelityPolicy.WIDE) return PassageConfig.NONE
        val l = transitionSeconds()
        val skip = skipSeconds()
        if (l <= 0 && skip <= 0) return PassageConfig.NONE
        val s = session()
        if (!s.floatPayloadDomain || !s.reservoirTransport) return PassageConfig.NONE
        if (!PassageAdmission.admits(s.sourceKind, s.sourceRateHz, s.outputRateHz)) return PassageConfig.NONE

        val skipEligible = skip > 0
        var naturalEligible = false
        var n: PassageNextFacts? = null
        val outgoing = s.outgoingDurationFrames
        if (l > 0 && outgoing != null && outgoing > 0L) {
            n = next()
            val nextDuration = n?.durationFrames
            naturalEligible = n != null &&
                n.entryId != null &&
                nextDuration != null && nextDuration > 0L &&
                nextAdmitted(n, s.outputRateHz)
        }
        if (!naturalEligible && !skipEligible) return PassageConfig.NONE
        return PassageConfig(
            transitionSeconds = l,
            skipSeconds = skip,
            nextEntryId = if (naturalEligible) n?.entryId else null,
            nextDurationFrames = if (naturalEligible) n?.durationFrames else null,
            outgoingDurationFrames = outgoing,
            outputRateHz = s.outputRateHz,
            naturalEligible = naturalEligible,
            skipEligible = skipEligible,
            prewarmThresholdMs = n?.prewarmThresholdMs ?: PassageConfig.DEFAULT_PREWARM_THRESHOLD_MS,
        )
    }

    /**
     * The next track's own source is checked against the table when its queue entry declares one. An unknown
     * next source (a local entry declares none; it is probed at prewarm, after the config is published) is
     * ADMITTED at publish and re-checked against B's probed source at the arm. The output-rate bound, which
     * B is conformed to, has already been checked.
     */
    fun nextAdmitted(n: PassageNextFacts, outputRateHz: Int): Boolean {
        val kind = n.sourceKind ?: return true
        val rate = n.sourceRateHz ?: return true
        return PassageAdmission.admits(kind, rate, outputRateHz)
    }
}
