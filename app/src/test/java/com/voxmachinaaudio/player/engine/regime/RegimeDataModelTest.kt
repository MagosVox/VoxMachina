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

import com.voxmachinaaudio.player.audio.PayloadFormat
import com.voxmachinaaudio.player.audio.StreamSpec
import com.voxmachinaaudio.player.audio.SyncType
import com.voxmachinaaudio.player.common.FidelityPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Phase 0 tests: data model structural integrity.
 */
class RegimeDataModelTest {

    /**
     * TA1 (what tested): enumerates [FidelityPolicy.values] and asserts exactly 6 entries, each
     *   of the six named members present, in the order WIDE, SOURCE_MATCHING, BIT_PERFECT,
     *   MODULATED_DSD, HERETICAL, PENITENT (the fourth USB-engine value sits BEFORE the wayward pair).
     *
     * TA2 (user-observable): a policy added without a deliberate reader decision would silently
     *   take some default arm in the picker, the diagnostics and the engine; a listener who
     *   never selects the creed must see no change at all, and one who persisted a policy name
     *   must find the same policy after an update (the NAME is the persisted key).
     *
     * TA3 (semantics): preserves `charter.I.2` (policy settled before runtime - the set of
     *   policies is closed and enumerated) and campaign invariant I9 / ruling F-F / F-L
     *   (Rite of the Shaped Bit: order and frozen name).
     */
    @Test
    fun `FidelityPolicy has exactly 6 values after the Rite of the Shaped Bit`() {
        // Wayward Rite V.1 added HERETICAL; Rite of the Penitent Gate 2 added PENITENT; Rite of the
        // Shaped Bit G0 added MODULATED_DSD AFTER BIT_PERFECT and BEFORE the wayward pair (F-F).
        val values = FidelityPolicy.values()
        assertEquals(6, values.size)
        assertEquals(
            listOf(
                FidelityPolicy.WIDE,
                FidelityPolicy.SOURCE_MATCHING,
                FidelityPolicy.BIT_PERFECT,
                FidelityPolicy.MODULATED_DSD,
                FidelityPolicy.HERETICAL,
                FidelityPolicy.PENITENT,
            ),
            values.toList(),
        )
        assertTrue(values.contains(FidelityPolicy.MODULATED_DSD))
    }

    /**
     * TA1 (what tested): enumerates [TrackRejectionReason.values], asserts exactly 20 entries (Chosen Measure G1: GAUGE_DEPTH_PIN_CONFLICT retired; WIDE_NO_PCM_OUTPUT and WIDE_NO_STEREO_MIXDOWN added; the Wide Measure's WIDE_OUTPUT_TARGET_CONFLICT included) and
     *   that each named reason (including the Rite of the Shaped Bit's MODULATED_DSD_UNDELIVERABLE
     *   and its three Gate 2-A siblings NO_NATIVE_ALT / SOURCE_RATE_FAMILY / OVERSAMPLING_FLOOR)
     *   exists.
     *
     * TA2 (user-observable): every refused track names its cause to the listener; a reason added
     *   without a humanizer arm would surface as an unclassified skip, so the set is pinned.
     *
     * TA3 (semantics): preserves `charter.B2` (reasons named - enum, never string) and `charter.VI.1`
     *   (no silent fallback: a creed-refused source carries a typed reason).
     */
    @Test
    fun `all TrackRejectionReason values constructable`() {
        val values = TrackRejectionReason.values()
        // (Annex Gate C's GAUGE_DEPTH_PIN_CONFLICT (14) was retired by the Chosen Measure; see below.)
        // Rite of the Shaped Bit G0 added MODULATED_DSD_UNDELIVERABLE (15); Gate 2-A added the three
        // PCM-admission reasons (18): the real admission names each cause (never one lumped reason).
        // Rite of the Wide Measure added WIDE_OUTPUT_TARGET_CONFLICT (19): a chosen Wide pair no admitted alternate carries.
        // Chosen Measure G1 fold (G-1) added WIDE_NO_STEREO_MIXDOWN (a source whose layout has no stereo mixdown under Wide): 20.
        assertEquals(20, values.size)
        assertNotNull(TrackRejectionReason.WIDE_NO_STEREO_MIXDOWN)
        assertNotNull(TrackRejectionReason.WIDE_OUTPUT_TARGET_CONFLICT)
        assertNotNull(TrackRejectionReason.MODULATED_DSD_UNDELIVERABLE)
        assertNotNull(TrackRejectionReason.MODULATED_DSD_NO_NATIVE_ALT)
        assertNotNull(TrackRejectionReason.MODULATED_DSD_SOURCE_RATE_FAMILY)
        assertNotNull(TrackRejectionReason.MODULATED_DSD_OVERSAMPLING_FLOOR)
        // Verify each named value exists
        assertNotNull(TrackRejectionReason.NO_PROFILES_AVAILABLE)
        assertNotNull(TrackRejectionReason.ALL_EXCLUDED_BY_BLACKLIST)
        assertNotNull(TrackRejectionReason.NO_SAMPLE_RATE_MATCH)
        assertNotNull(TrackRejectionReason.NO_CHANNEL_MATCH)
        assertNotNull(TrackRejectionReason.NO_KNOWN_PACKER)
        assertNotNull(TrackRejectionReason.PACKET_GEOMETRY_EXCEEDED)
        assertNotNull(TrackRejectionReason.INSUFFICIENT_BUFFER_HEADROOM)
        assertNotNull(TrackRejectionReason.NO_EXACT_REGIME)
        assertNotNull(TrackRejectionReason.LOSSY_NOT_BIT_PERFECT)
        assertNotNull(TrackRejectionReason.NO_NATIVE_DSD)
        assertNotNull(TrackRejectionReason.NO_DOP_CARRIER)
        // Rite of Clemency Phase B: DSD forced to PCM but no advertised
        // 44.1kHz-family rate satisfies the byte-aligned decimation constraint.
        assertNotNull(TrackRejectionReason.DSD_NO_FALLBACK_RATE)
        // Crusade of the DST-Compressed Source G4 I8 — multichannel DSD under BP.
        assertNotNull(TrackRejectionReason.MULTICHANNEL_DSD_NOT_BIT_PERFECT)
        // Chosen Measure Campaign I G1 (F-I-6): GAUGE_DEPTH_PIN_CONFLICT is retired with the Vernier Gauge (I-4)
        // and WIDE_NO_PCM_OUTPUT is added (a DSD track under Wide on a DAC with no PCM output).
        assertNotNull(TrackRejectionReason.WIDE_NO_PCM_OUTPUT)
    }

    @Test
    fun `all RegimeSelectionPrinciple values constructable`() {
        val values = RegimeSelectionPrinciple.values()
        assertEquals(6, values.size)
        assertNotNull(RegimeSelectionPrinciple.HIGHEST_SIGNAL_QUALITY)
        assertNotNull(RegimeSelectionPrinciple.BANDWIDTH_EFFICIENCY)
        assertNotNull(RegimeSelectionPrinciple.DETERMINISTIC_TIEBREAK)
        assertNotNull(RegimeSelectionPrinciple.ONLY_CANDIDATE)
        assertNotNull(RegimeSelectionPrinciple.EXACT_SOURCE_MATCH)
        assertNotNull(RegimeSelectionPrinciple.DSD_ROUTED)
    }

    @Test
    fun `TransportRegime structural equality - identical fields are equal`() {
        val a = TransportRegime(
            alternateSetting = 3,
            sampleRateHz = 48000,
            channelCount = 2,
            bitResolution = 32,
            subslotSize = 4,
            payloadFormat = PayloadFormat.S32_LE,
            descriptorBitDepth = 32,
            realizedCase = AdmissionCase.NATIVE,
        )
        val b = TransportRegime(
            alternateSetting = 3,
            sampleRateHz = 48000,
            channelCount = 2,
            bitResolution = 32,
            subslotSize = 4,
            payloadFormat = PayloadFormat.S32_LE,
            descriptorBitDepth = 32,
            realizedCase = AdmissionCase.NATIVE,
        )
        assertEquals(a, b)
        assertEquals(a.hashCode(), b.hashCode())
    }

    @Test
    fun `TransportRegime structural equality - different alt setting not equal`() {
        val a = TransportRegime(
            alternateSetting = 2,
            sampleRateHz = 48000,
            channelCount = 2,
            bitResolution = 24,
            subslotSize = 3,
            payloadFormat = PayloadFormat.S24_3LE,
            descriptorBitDepth = 24,
            realizedCase = AdmissionCase.NATIVE,
        )
        val b = a.copy(alternateSetting = 3)
        assertFalse(a == b)
    }

    @Test
    fun `TransportRegimeCandidate wraps profile and payloadFormat`() {
        val profile = TestProfiles.alt3S32()
        val candidate = TransportRegimeCandidate(
            profile = profile,
            payloadFormat = PayloadFormat.S32_LE,
        )
        assertEquals(profile, candidate.profile)
        assertEquals(PayloadFormat.S32_LE, candidate.payloadFormat)
    }

    @Test
    fun `RegimeSelectionSnapshot from Selected - regime fields populated, rejection null`() {
        val regime = TransportRegime(
            alternateSetting = 3,
            sampleRateHz = 48000,
            channelCount = 2,
            bitResolution = 32,
            subslotSize = 4,
            payloadFormat = PayloadFormat.S32_LE,
            descriptorBitDepth = 32,
            realizedCase = AdmissionCase.NATIVE,
        )
        val selected = RegimeSelection.Selected(
            regime = regime,
            streamSpec = TestProfiles.buildStreamSpec(TestProfiles.alt3S32(), PayloadFormat.S32_LE),
            policy = FidelityPolicy.WIDE,
            principle = RegimeSelectionPrinciple.HIGHEST_SIGNAL_QUALITY,
            candidateCount = 4,
            admittedCount = 3,
            excludedCount = 1,
            selectionLog = listOf("test log"),
        )

        val snapshot = RegimeSelectionSnapshot.from(selected)
        assertTrue(snapshot.selected)
        assertEquals(FidelityPolicy.WIDE, snapshot.policy)
        assertEquals(3, snapshot.chosenAlternateSetting)
        assertEquals(32, snapshot.chosenBitResolution)
        assertEquals(4, snapshot.chosenSubslotSize)
        assertEquals("S32_LE", snapshot.chosenPayloadFormat)
        assertEquals(32, snapshot.descriptorBitDepth)
        assertEquals("HIGHEST_SIGNAL_QUALITY", snapshot.principle)
        assertNull(snapshot.rejectionReason)
        assertEquals(4, snapshot.totalCandidates)
        assertEquals(3, snapshot.admittedCandidates)
        assertEquals(1, snapshot.excludedCandidates)
        assertEquals(listOf("test log"), snapshot.selectionLog)
        assertEquals(AdmissionCase.NATIVE, snapshot.realizedCase)
    }

    @Test
    fun `RegimeSelectionSnapshot from Rejected - regime fields null, rejection populated`() {
        val rejected = RegimeSelection.Rejected(
            reason = TrackRejectionReason.NO_SAMPLE_RATE_MATCH,
            policy = FidelityPolicy.WIDE,
            candidateCount = 4,
            selectionLog = listOf("rejected log"),
        )

        val snapshot = RegimeSelectionSnapshot.from(rejected)
        assertFalse(snapshot.selected)
        assertEquals(FidelityPolicy.WIDE, snapshot.policy)
        assertNull(snapshot.chosenAlternateSetting)
        assertNull(snapshot.chosenBitResolution)
        assertNull(snapshot.chosenSubslotSize)
        assertNull(snapshot.chosenPayloadFormat)
        assertNull(snapshot.descriptorBitDepth)
        assertNull(snapshot.principle)
        assertEquals("NO_SAMPLE_RATE_MATCH", snapshot.rejectionReason)
        assertEquals(4, snapshot.totalCandidates)
        assertEquals(0, snapshot.admittedCandidates)
        assertEquals(4, snapshot.excludedCandidates)
        assertEquals(listOf("rejected log"), snapshot.selectionLog)
        assertNull(snapshot.realizedCase) // D2: no regime produced on Rejected path
    }
}
