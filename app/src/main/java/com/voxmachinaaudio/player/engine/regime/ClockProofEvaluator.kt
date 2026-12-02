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

package com.voxmachinaaudio.player.engine.regime

import com.voxmachinaaudio.player.audio.device.RateSwitchPrior
import kotlin.math.abs

/**
 * Proof state derived from session evidence.
 *
 * Diagnostic only — output does NOT feed into admission
 * decisions or [provisionalRejectedRates].
 */
enum class RateSwitchState {
    /** No evidence gathered or no switch to prove (same-rate session). */
    UNPROVEN,
    /** Digital evidence confirms the device adopted the requested rate. */
    DIGITALLY_CONFIRMED,
    /** Digital evidence indicates the device did NOT switch rates. */
    PROVEN_LOCKED,
}

/**
 * The specific evidence that produced the [RateSwitchState].
 */
enum class ClockProofEvidence {
    /** No evidence available. */
    NONE,
    /** GET_CUR readback matched the requested rate. */
    READBACK_MATCH,
    /** Feedback rate converged within 2% (20000 ppm) of the requested rate. */
    FEEDBACK_MATCH,
    /** GET_CUR readback returned a different rate than requested. */
    READBACK_MISMATCH,
    /** Feedback rate diverged >2% from the requested rate. */
    FEEDBACK_MISMATCH,
}

/** 2% threshold in ppm for feedback match/mismatch classification. */
private const val FEEDBACK_THRESHOLD_PPM = 20_000

/**
 * Pure function: evaluate clock proof from session evidence.
 *
 * @param requestedRateHz the rate SET_CUR was issued for
 * @param scanRateHz the scan-time baseline rate
 * @param readbackRateHz GET_CUR result, or null if unsupported/skipped
 * @param feedbackDeviationPpm feedback deviation in ppm; only evaluated when [feedbackTrusted] is true
 * @param feedbackTrusted whether the feedback EMA has converged
 * @param prior registry prior for the device (unused in evaluation, passed for future use)
 */
fun evaluateClockProof(
    requestedRateHz: Int,
    scanRateHz: Int,
    readbackRateHz: Int?,
    feedbackDeviationPpm: Int,
    feedbackTrusted: Boolean,
    @Suppress("UNUSED_PARAMETER") prior: RateSwitchPrior,
): Pair<RateSwitchState, ClockProofEvidence> = when {
    // No switch to prove — session is at the scan baseline rate.
    requestedRateHz == scanRateHz ->
        RateSwitchState.UNPROVEN to ClockProofEvidence.NONE

    // Readback is the strongest evidence (immediate, pre-stream).
    readbackRateHz != null && readbackRateHz == requestedRateHz ->
        RateSwitchState.DIGITALLY_CONFIRMED to ClockProofEvidence.READBACK_MATCH
    readbackRateHz != null && readbackRateHz != requestedRateHz ->
        RateSwitchState.PROVEN_LOCKED to ClockProofEvidence.READBACK_MISMATCH

    // Feedback is secondary (requires streaming + convergence).
    feedbackTrusted && abs(feedbackDeviationPpm) <= FEEDBACK_THRESHOLD_PPM ->
        RateSwitchState.DIGITALLY_CONFIRMED to ClockProofEvidence.FEEDBACK_MATCH
    feedbackTrusted && abs(feedbackDeviationPpm) > FEEDBACK_THRESHOLD_PPM ->
        RateSwitchState.PROVEN_LOCKED to ClockProofEvidence.FEEDBACK_MISMATCH

    // No evidence.
    else -> RateSwitchState.UNPROVEN to ClockProofEvidence.NONE
}
