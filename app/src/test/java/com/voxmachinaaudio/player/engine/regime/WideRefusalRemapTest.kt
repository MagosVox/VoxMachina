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

import com.voxmachinaaudio.player.audio.DescriptorProfile
import com.voxmachinaaudio.player.audio.source.SourceFormat
import com.voxmachinaaudio.player.common.CodecClass
import com.voxmachinaaudio.player.common.FidelityPolicy
import com.voxmachinaaudio.player.common.WideOutputTarget
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Chosen Measure Campaign I, G2 (U2): under the RUNTIME Wide classify (`scanBaselineRateHz != null`) a hardware-shaped
 * admission rejection at the Wide pair or wire (NO_SAMPLE_RATE_MATCH, NO_CHANNEL_MATCH) is the Wide output choice's
 * refusal (WIDE_OUTPUT_TARGET_CONFLICT, E37, whose copy names no device), because Wide's one pair is the Engine's
 * choice, not a probe of the DAC. Source Matching, Bit Perfect and the scan probe (no baseline, CI-4) keep their
 * hardware reasons. Drives the real `RegimeClassifier.classify`. Attestation standard:
 * `Doctrine/test_attestation_charter.md`.
 */
class WideRefusalRemapTest {

    private val rate = 48_000
    private val pcm = SourceFormat(rate, 2, 24)

    /** Stereo 24-bit alternate carrying only 44.1 kHz: the Wide Auto pair (48 kHz baseline) is not on this DAC. */
    private val stereoWithoutRate: DescriptorProfile =
        TestProfiles.alt2S24().copy(channelCount = 2, sampleRates = setOf(44_100))

    /** A 6-channel alternate carrying 48 kHz and no stereo or mono alternate anywhere: the rate passes, the wire fails. */
    private val sixChannelOnly: DescriptorProfile =
        TestProfiles.alt2S24().copy(channelCount = 6, sampleRates = setOf(rate))

    private fun classify(
        profiles: List<DescriptorProfile>,
        policy: FidelityPolicy,
        baseline: Int?,
    ): RegimeSelection = RegimeClassifier.classify(
        profiles = profiles, requestedSampleRateHz = rate, requestedChannelCount = 2, policy = policy,
        sourceFormat = pcm, codecClass = CodecClass.UNCOMPRESSED, wideOutputTarget = WideOutputTarget.AUTO,
        scanBaselineRateHz = baseline,
    )

    private fun reasonOf(selection: RegimeSelection): TrackRejectionReason {
        assertTrue("$selection", selection is RegimeSelection.Rejected)
        return (selection as RegimeSelection.Rejected).reason
    }

    /**
     * TA1 (what tested): Classifies a 48 kHz stereo PCM track under WIDE with the scan baseline supplied (the runtime
     *   shape) on (a) a DAC whose only alternate lacks 48 kHz (the rate stage rejects) and (b) a DAC whose only 48 kHz
     *   alternate is six-channel (the channel stage rejects); requires both Rejected as WIDE_OUTPUT_TARGET_CONFLICT.
     * TA2 (user-observable): A Wide listener whose chosen/automatic output cannot carry a track is told it is the Wide
     *   output choice that does not fit (E37, no device named), never that "the DAC does not support" the rate or the
     *   channels, which would blame hardware for the Engine's own choice.
     * TA3 (semantics): Chosen Measure I-4/CI-4 and Antecessor item 6 (the `witnessGateCaused` remap precedent,
     *   `RegimeClassifier`); never-blame-hardware; Wide's one pair is chosen by the Engine.
     */
    @Test
    fun `runtime wide turns a rate or channel admission rejection into the wide output conflict`() {
        assertEquals(
            TrackRejectionReason.WIDE_OUTPUT_TARGET_CONFLICT,
            reasonOf(classify(listOf(stereoWithoutRate), FidelityPolicy.WIDE, baseline = rate)),
        )
        assertEquals(
            TrackRejectionReason.WIDE_OUTPUT_TARGET_CONFLICT,
            reasonOf(classify(listOf(sixChannelOnly), FidelityPolicy.WIDE, baseline = rate)),
        )
    }

    /**
     * TA1 (what tested): Runs the same two DACs and the same track under SOURCE_MATCHING and BIT_PERFECT with the same
     *   baseline, and under WIDE with NO baseline (the scan probe shape); requires the hardware reasons
     *   NO_SAMPLE_RATE_MATCH and NO_CHANNEL_MATCH unchanged on every one.
     * TA2 (user-observable): Source Matching and Bit Perfect listeners, and the connect-time scan, are still told when
     *   the DAC itself cannot carry a track's rate or channels; only Wide's own choice is reworded.
     * TA3 (semantics): Chosen Measure CI-4 (the probe is unchanged) and CI-8 (other postures unchanged); the remap is
     *   Wide-runtime-local.
     */
    @Test
    fun `source matching bit perfect and the scan probe keep their hardware reasons`() {
        for (policy in listOf(FidelityPolicy.SOURCE_MATCHING, FidelityPolicy.BIT_PERFECT)) {
            assertEquals(
                "$policy rate", TrackRejectionReason.NO_SAMPLE_RATE_MATCH,
                reasonOf(classify(listOf(stereoWithoutRate), policy, baseline = rate)),
            )
            assertEquals(
                "$policy channels", TrackRejectionReason.NO_CHANNEL_MATCH,
                reasonOf(classify(listOf(sixChannelOnly), policy, baseline = rate)),
            )
        }
        assertEquals(
            "probe rate", TrackRejectionReason.NO_SAMPLE_RATE_MATCH,
            reasonOf(classify(listOf(stereoWithoutRate), FidelityPolicy.WIDE, baseline = null)),
        )
        assertEquals(
            "probe channels", TrackRejectionReason.NO_CHANNEL_MATCH,
            reasonOf(classify(listOf(sixChannelOnly), FidelityPolicy.WIDE, baseline = null)),
        )
    }
}
