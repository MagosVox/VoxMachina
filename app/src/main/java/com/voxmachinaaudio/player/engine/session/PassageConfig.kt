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

import com.voxmachinaaudio.player.common.PassageBeats

/**
 * The immutable value the bridge publishes to the live session for the Passage.
 *
 * It is a value read whole, not a handshake: one `@Volatile` reference on the session
 * ([PacedStreamingSession.passageConfig]), replaced as a unit, never mutated. No cut primitive rides
 * on it (`queue_charter.md` section T15(a) is not engaged; the `_drainSwapPending` precedent), and no
 * lock or read-modify-write atomic sits in the hot path (`arch.DSP.1(b)`).
 *
 * Built only by [PassageEligibility], for the USB session, which reads the session's policy FIRST: off Wide the result is
 * [NONE] before any queue peek, lock or duration read (the Android path's Heretical crossfade takes no config). The pacing thread reads it once per chunk
 * (the hold's engagement); the arm's validation reads none of it.
 *
 * @property transitionSeconds the natural crossfade length L, whole seconds (0 = Seamless).
 * @property skipSeconds the skip crossfade length S, whole seconds (0 = Seamless).
 * @property nextEntryId the QueueManager stable entry id of the next track (the one the natural fade
 *   mixes into), or null when none is known.
 * @property nextDurationFrames the next track's declared duration in OUTPUT frames, or null when unknown
 *   (an unknown duration is a seamless cut).
 * @property outgoingDurationFrames the outgoing (audible) track's declared duration in OUTPUT frames,
 *   or null when unknown.
 * @property outputRateHz the session's output rate, the frame domain of both durations.
 * @property naturalEligible the natural fade may engage: L > 0, a next track, both durations known,
 *   and the pair admitted.
 * @property skipEligible the skip fade may engage: S > 0 and the pair admitted, independent of L.
 * @property prewarmThresholdMs the prewarm threshold for the next track (2 s local, 8 s network;
 *   `PrewarmController.prewarmThresholdMsFor`), read by the hold at engagement to keep the prewarm's margin
 *   intact. Defaults to the larger (network) bound, so an unset value only ever shortens the fade.
 * @property beats the beats of the outgoing and next tracks, in source seconds, when both rows carry one; null leaves
 *   the natural fade unstretched.
 */
internal data class PassageConfig(
    val transitionSeconds: Int,
    val skipSeconds: Int,
    val nextEntryId: Long?,
    val nextDurationFrames: Long?,
    val outgoingDurationFrames: Long?,
    val outputRateHz: Int,
    val naturalEligible: Boolean,
    val skipEligible: Boolean,
    val prewarmThresholdMs: Long = DEFAULT_PREWARM_THRESHOLD_MS,
    val beats: PassageBeats? = null,
) {
    companion object {
        /** The natural crossfade's ceiling, whole seconds. The one definition; the slider store and the engine's setter clamp to it. */
        const val MAX_TRANSITION_SECONDS = 12

        /** The skip crossfade's ceiling, whole seconds. The one definition; the slider store and the engine's setter clamp to it. */
        const val MAX_SKIP_SECONDS = 3

        /** The prewarm threshold assumed when none is published: the network bound, today's larger one. */
        const val DEFAULT_PREWARM_THRESHOLD_MS =
            com.voxmachinaaudio.player.engine.queue.PrewarmController.PREWARM_THRESHOLD_NETWORK_MS

        /** The ineligible config: neither fade may engage. The value of a non-Wide session, a throw, and a fresh session. */
        val NONE = PassageConfig(
            transitionSeconds = 0,
            skipSeconds = 0,
            nextEntryId = null,
            nextDurationFrames = null,
            outgoingDurationFrames = null,
            outputRateHz = 0,
            naturalEligible = false,
            skipEligible = false,
        )
    }
}
