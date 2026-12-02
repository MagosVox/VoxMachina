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
import com.voxmachinaaudio.player.audio.dsd.DsdCapabilityScanner
import com.voxmachinaaudio.player.audio.source.SourceEncoding
import com.voxmachinaaudio.player.audio.source.SourceFormat
import com.voxmachinaaudio.player.audio.dsd.DsdRate
import com.voxmachinaaudio.player.common.CodecClass
import com.voxmachinaaudio.player.common.FidelityPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Chosen Measure Campaign I, G2 (U4, engine half): the one statement of "this DAC offers no PCM output"
 * ([dacOffersNoPcmOutput]), read by the classifier's DSD-to-PCM refusal AND by the Wide policy row. Drives the
 * predicate and the real `RegimeClassifier.classify` so the two cannot disagree. Attestation standard:
 * `Doctrine/test_attestation_charter.md`.
 */
class WidePcmLessPredicateTest {

    private val raw: DescriptorProfile =
        TestProfiles.alt2S24().copy(alternateSetting = 5, formatType = DescriptorProfile.FORMAT_TYPE_RAW_DATA)
    private val pcm: DescriptorProfile = TestProfiles.alt2S24()

    /**
     * TA1 (what tested): `dacOffersNoPcmOutput` for an all-RAW non-empty list (true), a RAW plus PCM list (false), a
     *   PCM-only list (false) and an EMPTY list (false: the DAC is unread, not PCM-less).
     * TA2 (user-observable): The Wide policy row is greyed only for a DAC witnessed to offer no PCM at all; a DAC whose
     *   profiles have not been read yet never loses the row on a guess.
     * TA3 (semantics): Chosen Measure I-7 (unread profiles never disable the row; "withhold only on absolute
     *   certainty") and F-I-6 (a).
     */
    @Test
    fun `only a non-empty all RAW profile list is PCM less`() {
        assertTrue(dacOffersNoPcmOutput(listOf(raw)))
        assertTrue(dacOffersNoPcmOutput(listOf(raw, raw.copy(alternateSetting = 6))))
        assertFalse(dacOffersNoPcmOutput(listOf(raw, pcm)))
        assertFalse(dacOffersNoPcmOutput(listOf(pcm)))
        assertFalse("unread is not PCM-less", dacOffersNoPcmOutput(emptyList()))
    }

    /**
     * TA1 (what tested): Classifies a DSD64 source under runtime WIDE (scan baseline supplied) on an all-RAW DAC and on a
     *   RAW plus PCM DAC; requires the first Rejected WIDE_NO_PCM_OUTPUT exactly when `dacOffersNoPcmOutput` says so, and
     *   the second not rejected with that reason.
     * TA2 (user-observable): A Wide listener on a DSD-only DAC is told by name that Wide has no PCM output to play DSD
     *   on (E38); a listener on a DAC with a PCM alternate is never given that refusal.
     * TA3 (semantics): F-I-6 (a) and the single-predicate rule: the row and the classifier read one statement.
     */
    @Test
    fun `the classifier refuses DSD as no pcm output exactly when the predicate holds`() {
        val dsd = SourceFormat(
            sampleRateHz = DsdRate.DSD64.bitRateHz.toInt(), channelCount = 2, sourceBitDepth = 1,
            encoding = SourceEncoding.DSD, dsdRateMultiplier = DsdRate.DSD64.multiplier,
        )
        val noDsd = DsdCapabilityScanner.DacDsdProfile(
            nativeDsdRates = emptySet(), nativeProfiles = emptyMap(), dopCapableRates = emptySet(), dopProfiles = emptyMap(),
        )
        for (profiles in listOf(listOf(raw), listOf(raw, pcm))) {
            val result = RegimeClassifier.classify(
                profiles = profiles, requestedSampleRateHz = 48_000, scanBaselineRateHz = 48_000, requestedChannelCount = 2,
                policy = FidelityPolicy.WIDE, sourceFormat = dsd, codecClass = CodecClass.LOSSLESS, dacDsdProfile = noDsd,
            )
            val refusedNoPcm = result is RegimeSelection.Rejected &&
                result.reason == TrackRejectionReason.WIDE_NO_PCM_OUTPUT
            assertEquals("$profiles: ${result.selectionLog}", dacOffersNoPcmOutput(profiles), refusedNoPcm)
        }
    }

    /**
     * TA1 (what tested): Classifies a DSD64 source under Wide with NO scan baseline (`scanBaselineRateHz = null`) on an
     *   EMPTY profile list, an all-RAW list and a list with a PCM alternate; requires NO_PROFILES_AVAILABLE,
     *   WIDE_NO_PCM_OUTPUT and WIDE_OUTPUT_TARGET_CONFLICT respectively.
     * TA2 (user-observable): A Wide listener is told "this DAC offers no PCM output" only when the DAC is witnessed to
     *   offer none; an unread DAC is not accused, and a DAC with PCM is told the Wide output choice cannot be named.
     * TA3 (semantics): Chosen Measure G-2 and I-7 (never "no PCM output" on an unread or PCM-bearing list); F-I-6 (a).
     */
    @Test
    fun `without a baseline the dsd refusal names no pcm output only on a witnessed pcm less dac`() {
        val dsd = SourceFormat(
            sampleRateHz = DsdRate.DSD64.bitRateHz.toInt(), channelCount = 2, sourceBitDepth = 1,
            encoding = SourceEncoding.DSD, dsdRateMultiplier = DsdRate.DSD64.multiplier,
        )
        val noDsd = DsdCapabilityScanner.DacDsdProfile(
            nativeDsdRates = emptySet(), nativeProfiles = emptyMap(), dopCapableRates = emptySet(), dopProfiles = emptyMap(),
        )
        fun reason(profiles: List<DescriptorProfile>): TrackRejectionReason {
            val r = RegimeClassifier.classify(
                profiles = profiles, requestedSampleRateHz = 48_000, requestedChannelCount = 2, policy = FidelityPolicy.WIDE,
                sourceFormat = dsd, codecClass = CodecClass.LOSSLESS, dacDsdProfile = noDsd, scanBaselineRateHz = null,
            )
            assertTrue("${r.selectionLog}", r is RegimeSelection.Rejected)
            return (r as RegimeSelection.Rejected).reason
        }
        assertEquals(TrackRejectionReason.NO_PROFILES_AVAILABLE, reason(emptyList()))
        assertEquals(TrackRejectionReason.WIDE_NO_PCM_OUTPUT, reason(listOf(raw)))
        assertEquals(TrackRejectionReason.WIDE_OUTPUT_TARGET_CONFLICT, reason(listOf(pcm)))
    }
}
