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
import org.junit.Assert.assertEquals
import org.junit.Test

class ClockProofEvaluatorTest {

    @Test
    fun `same rate — no switch to prove — UNPROVEN`() {
        val (state, evidence) = evaluateClockProof(
            requestedRateHz = 48000, scanRateHz = 48000,
            readbackRateHz = null, feedbackDeviationPpm = 0,
            feedbackTrusted = false, prior = RateSwitchPrior.UNKNOWN,
        )
        assertEquals(RateSwitchState.UNPROVEN, state)
        assertEquals(ClockProofEvidence.NONE, evidence)
    }

    @Test
    fun `readback match — DIGITALLY_CONFIRMED`() {
        val (state, evidence) = evaluateClockProof(
            requestedRateHz = 96000, scanRateHz = 48000,
            readbackRateHz = 96000, feedbackDeviationPpm = 0,
            feedbackTrusted = false, prior = RateSwitchPrior.UNKNOWN,
        )
        assertEquals(RateSwitchState.DIGITALLY_CONFIRMED, state)
        assertEquals(ClockProofEvidence.READBACK_MATCH, evidence)
    }

    @Test
    fun `readback mismatch — PROVEN_LOCKED`() {
        val (state, evidence) = evaluateClockProof(
            requestedRateHz = 96000, scanRateHz = 48000,
            readbackRateHz = 48000, feedbackDeviationPpm = 0,
            feedbackTrusted = false, prior = RateSwitchPrior.UNKNOWN,
        )
        assertEquals(RateSwitchState.PROVEN_LOCKED, state)
        assertEquals(ClockProofEvidence.READBACK_MISMATCH, evidence)
    }

    @Test
    fun `feedback match within 2 percent — DIGITALLY_CONFIRMED`() {
        val (state, evidence) = evaluateClockProof(
            requestedRateHz = 96000, scanRateHz = 48000,
            readbackRateHz = null, feedbackDeviationPpm = 500,  // 0.05% — well within 2%
            feedbackTrusted = true, prior = RateSwitchPrior.UNKNOWN,
        )
        assertEquals(RateSwitchState.DIGITALLY_CONFIRMED, state)
        assertEquals(ClockProofEvidence.FEEDBACK_MATCH, evidence)
    }

    @Test
    fun `feedback deviation exceeds 2 percent — PROVEN_LOCKED`() {
        val (state, evidence) = evaluateClockProof(
            requestedRateHz = 96000, scanRateHz = 48000,
            readbackRateHz = null, feedbackDeviationPpm = 500_000,  // 50% — far outside threshold
            feedbackTrusted = true, prior = RateSwitchPrior.UNKNOWN,
        )
        assertEquals(RateSwitchState.PROVEN_LOCKED, state)
        assertEquals(ClockProofEvidence.FEEDBACK_MISMATCH, evidence)
    }

    @Test
    fun `no evidence — feedback untrusted, no readback — UNPROVEN`() {
        val (state, evidence) = evaluateClockProof(
            requestedRateHz = 96000, scanRateHz = 48000,
            readbackRateHz = null, feedbackDeviationPpm = 0,
            feedbackTrusted = false, prior = RateSwitchPrior.UNKNOWN,
        )
        assertEquals(RateSwitchState.UNPROVEN, state)
        assertEquals(ClockProofEvidence.NONE, evidence)
    }

    @Test
    fun `readback takes priority over feedback`() {
        // Readback says match, feedback says mismatch — readback wins
        val (state, evidence) = evaluateClockProof(
            requestedRateHz = 96000, scanRateHz = 48000,
            readbackRateHz = 96000, feedbackDeviationPpm = 500_000,
            feedbackTrusted = true, prior = RateSwitchPrior.UNKNOWN,
        )
        assertEquals(RateSwitchState.DIGITALLY_CONFIRMED, state)
        assertEquals(ClockProofEvidence.READBACK_MATCH, evidence)
    }

    @Test
    fun `feedback at exact threshold boundary — DIGITALLY_CONFIRMED`() {
        val (state, evidence) = evaluateClockProof(
            requestedRateHz = 96000, scanRateHz = 48000,
            readbackRateHz = null, feedbackDeviationPpm = 20_000,  // exactly 2%
            feedbackTrusted = true, prior = RateSwitchPrior.UNKNOWN,
        )
        assertEquals(RateSwitchState.DIGITALLY_CONFIRMED, state)
        assertEquals(ClockProofEvidence.FEEDBACK_MATCH, evidence)
    }

    @Test
    fun `feedback one ppm above threshold — PROVEN_LOCKED`() {
        val (state, evidence) = evaluateClockProof(
            requestedRateHz = 96000, scanRateHz = 48000,
            readbackRateHz = null, feedbackDeviationPpm = 20_001,  // one ppm over 2%
            feedbackTrusted = true, prior = RateSwitchPrior.UNKNOWN,
        )
        assertEquals(RateSwitchState.PROVEN_LOCKED, state)
        assertEquals(ClockProofEvidence.FEEDBACK_MISMATCH, evidence)
    }

    // ---- P0-1: negative deviation (abs() coverage) ----

    @Test
    fun `negative feedback deviation within threshold — DIGITALLY_CONFIRMED`() {
        val (state, evidence) = evaluateClockProof(
            requestedRateHz = 96000, scanRateHz = 48000,
            readbackRateHz = null, feedbackDeviationPpm = -20_000,
            feedbackTrusted = true, prior = RateSwitchPrior.UNKNOWN,
        )
        assertEquals(RateSwitchState.DIGITALLY_CONFIRMED, state)
        assertEquals(ClockProofEvidence.FEEDBACK_MATCH, evidence)
    }

    @Test
    fun `negative feedback deviation one ppm over threshold — PROVEN_LOCKED`() {
        val (state, evidence) = evaluateClockProof(
            requestedRateHz = 96000, scanRateHz = 48000,
            readbackRateHz = null, feedbackDeviationPpm = -20_001,
            feedbackTrusted = true, prior = RateSwitchPrior.UNKNOWN,
        )
        assertEquals(RateSwitchState.PROVEN_LOCKED, state)
        assertEquals(ClockProofEvidence.FEEDBACK_MISMATCH, evidence)
    }

    // ---- P1-1: readbackRateHz = 0 (device returns zero from GET_CUR) ----

    @Test
    fun `readbackRateHz zero — treated as mismatch, PROVEN_LOCKED`() {
        val (state, evidence) = evaluateClockProof(
            requestedRateHz = 96000, scanRateHz = 48000,
            readbackRateHz = 0, feedbackDeviationPpm = 0,
            feedbackTrusted = false, prior = RateSwitchPrior.UNKNOWN,
        )
        assertEquals(RateSwitchState.PROVEN_LOCKED, state)
        assertEquals(ClockProofEvidence.READBACK_MISMATCH, evidence)
    }

    // ---- P1-5: same-rate + non-null readback — branch 1 priority ----

    @Test
    fun `same rate with non-null readback — UNPROVEN takes priority`() {
        val (state, evidence) = evaluateClockProof(
            requestedRateHz = 48000, scanRateHz = 48000,
            readbackRateHz = 48000, feedbackDeviationPpm = 0,
            feedbackTrusted = true, prior = RateSwitchPrior.UNKNOWN,
        )
        assertEquals(RateSwitchState.UNPROVEN, state)
        assertEquals(ClockProofEvidence.NONE, evidence)
    }
}
