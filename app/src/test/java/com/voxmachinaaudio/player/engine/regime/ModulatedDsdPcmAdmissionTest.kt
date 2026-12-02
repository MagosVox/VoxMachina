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
import com.voxmachinaaudio.player.audio.PayloadFormat
import com.voxmachinaaudio.player.audio.SyncType
import com.voxmachinaaudio.player.audio.dsd.DsdCapabilityScanner
import com.voxmachinaaudio.player.audio.dsd.DsdModulatorSupport
import com.voxmachinaaudio.player.audio.dsd.DsdRate
import com.voxmachinaaudio.player.audio.source.SourceFormat
import com.voxmachinaaudio.player.common.CodecClass
import com.voxmachinaaudio.player.common.FidelityPolicy
import com.voxmachinaaudio.player.engine.queue.PrewarmController
import com.voxmachinaaudio.player.engine.queue.TransitionFeasibility
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Rite of the Shaped Bit, Gate 2-A - the creed's REAL admission of a PCM source
 * ([RegimeClassifier]'s modulated arm, which replaced the G0 stub that refused every PCM source),
 * and the regime identity that makes a DSD-file <-> modulated boundary a cold start.
 *
 * Expected verdicts are hand-figured from the admission order the classifier documents
 * (channels -> DAC native alternate at the target -> unit's rate verdict), never read back from the
 * classifier. Attestation standard: `Doctrine/test_attestation_charter.md`.
 */
class ModulatedDsdPcmAdmissionTest {

    private fun nativeAlt(alt: Int) = DescriptorProfile(
        interfaceNumber = 1, alternateSetting = alt, endpointAddress = 0x02,
        feedbackEndpointAddress = 0x82, syncType = SyncType.ASYNCHRONOUS,
        channelCount = 2, subslotSize = 4, bitResolution = 32, maxPacketSize = 1024,
        sampleRates = setOf(88_200, 176_400, 352_800, 705_600), endpointInterval = 1,
        vendorId = 0x1234, productId = 0x5678,
        formatType = DescriptorProfile.FORMAT_TYPE_RAW_DATA,
    )

    private val nativeDsd64 = nativeAlt(3)
    private val nativeDsd128 = nativeAlt(4)
    private val nativeDsd256 = nativeAlt(5)

    private val dacWithNative = DsdCapabilityScanner.DacDsdProfile(
        nativeDsdRates = setOf(DsdRate.DSD64, DsdRate.DSD128, DsdRate.DSD256),
        nativeProfiles = mapOf(DsdRate.DSD64 to nativeDsd64, DsdRate.DSD128 to nativeDsd128, DsdRate.DSD256 to nativeDsd256),
    )
    private val dacWithoutNative = DsdCapabilityScanner.DacDsdProfile()
    private val profiles = TestProfiles.weaklingDac() + listOf(nativeDsd64, nativeDsd128, nativeDsd256)

    private fun classify(
        sourceHz: Int,
        channels: Int = 2,
        target: DsdRate? = DsdRate.DSD128,
        dac: DsdCapabilityScanner.DacDsdProfile? = dacWithNative,
        policy: FidelityPolicy = FidelityPolicy.MODULATED_DSD,
    ): RegimeSelection = RegimeClassifier.classify(
        profiles = profiles,
        requestedSampleRateHz = sourceHz,
        requestedChannelCount = channels,
        policy = policy,
        sourceFormat = SourceFormat(sampleRateHz = sourceHz, channelCount = channels, sourceBitDepth = 24),
        codecClass = CodecClass.LOSSLESS,
        dacDsdProfile = dac,
        modulatedTargetRate = target,
    )

    private fun reasonOf(r: RegimeSelection): TrackRejectionReason = (r as RegimeSelection.Rejected).reason

    /**
     * TA1 (what tested): A 44.1 kHz stereo source under MODULATED_DSD at DSD128 on a DAC with native
     *   alternates is Selected with the DAC's DSD128 alternate (alt 4), the packed rate 5 644 800 / 8 / 4
     *   = 176 400 Hz, 2 channels, 4-byte subslot, DSD_RAW payload, `sourceKind` MODULATED_PCM, the
     *   creed as policy and the DSD_ROUTED principle; a 48 kHz source is Selected identically.
     * TA2 (user-observable): A PCM track under the creed rides the DAC's native DSD alternate at the
     *   rate the listener chose, instead of being refused or played as PCM.
     * TA3 (semantics): campaign invariants I1 (no PCM alternate under the creed) and the regime
     *   construction shared with the DSD-file arm (`buildNativeDsdRegime`).
     */
    @Test
    fun `a PCM source under the creed selects the native alternate at the target`() {
        for (hz in listOf(44_100, 48_000)) {
            val selected = classify(hz) as RegimeSelection.Selected
            val regime = selected.regime
            assertEquals(4, regime.alternateSetting)
            assertEquals(176_400, regime.sampleRateHz)
            assertEquals(2, regime.channelCount)
            assertEquals(4, regime.subslotSize)
            assertEquals(PayloadFormat.DSD_RAW, regime.payloadFormat)
            assertEquals(TransportSourceKind.MODULATED_PCM, regime.sourceKind)
            assertEquals(FidelityPolicy.MODULATED_DSD, selected.policy)
            assertEquals(RegimeSelectionPrinciple.DSD_ROUTED, selected.principle)
            assertEquals(4, selected.streamSpec.alternateSetting)
            assertEquals(PayloadFormat.DSD_RAW, selected.streamSpec.payloadFormat)
        }
    }

    /**
     * TA1 (what tested): Sweeps source rate {44 100, 48 000, 96 000, 32 000, 768 000} x target
     *   {DSD64, DSD128, DSD256} x DAC {native alternates at all three, none} and asserts the hand-figured
     *   verdict for each cell: no native alternate -> MODULATED_DSD_NO_NATIVE_ALT (checked before the
     *   unit); 32 kHz -> SOURCE_RATE_FAMILY; 768 kHz -> OVERSAMPLING_FLOOR at DSD64 and DSD128 (8 x 768 000
     *   = 6 144 000 exceeds DSD64 2 822 400 and DSD128 5 644 800; DSD256 11 289 600 is above 6 144 000, so
     *   768 kHz at DSD256 is Selected); everything else Selected. Source rates other than these five, and the
     *   channel count (fixed at 2 here), are not swept.
     * TA2 (user-observable): Each refused track names the true cause: a DAC with no native DSD, a rate
     *   family the unit does not convert, or a rate too high for the chosen DSD rate.
     * TA3 (semantics): The classifier's documented admission order and the unit's rule via
     *   [DsdModulatorSupport]; `charter.B2`, `charter.VI.1` (typed, never a silent degradation).
     */
    @Test
    fun `the admission matrix names each cause`() {
        val sources = listOf(44_100, 48_000, 96_000, 32_000, 768_000)
        val targets = listOf(DsdRate.DSD64, DsdRate.DSD128, DsdRate.DSD256)
        for (hz in sources) for (target in targets) {
            val none = classify(hz, target = target, dac = dacWithoutNative)
            assertEquals("$hz/$target no-native", TrackRejectionReason.MODULATED_DSD_NO_NATIVE_ALT, reasonOf(none))

            val withNative = classify(hz, target = target)
            val expectedReason: TrackRejectionReason? = when {
                hz == 32_000 -> TrackRejectionReason.MODULATED_DSD_SOURCE_RATE_FAMILY
                hz == 768_000 && target != DsdRate.DSD256 -> TrackRejectionReason.MODULATED_DSD_OVERSAMPLING_FLOOR
                else -> null
            }
            if (expectedReason == null) {
                assertTrue("$hz/$target must select", withNative is RegimeSelection.Selected)
            } else {
                assertEquals("$hz/$target", expectedReason, reasonOf(withNative))
            }
        }
        // 96 kHz into DSD64 is x29.4 after the 147/80 front end: admitted (hand: 96000*147/80 = 176400, x16 = 2822400).
        assertTrue(classify(96_000, target = DsdRate.DSD64) is RegimeSelection.Selected)
        assertEquals(TrackRejectionReason.MODULATED_DSD_NO_NATIVE_ALT, reasonOf(classify(44_100, target = DsdRate.DSD512)))
    }

    /**
     * TA1 (what tested): A mono source and a 5.1 source (6 channels) and a 3.0 source are admitted
     *   with a 2-channel wire regime (fanned out / downmixed before the unit); a 4-channel source (no
     *   layout, no downmix) and a 0-channel source are Rejected(MODULATED_DSD_UNDELIVERABLE); a
     *   missing source format is Rejected(MODULATED_DSD_UNDELIVERABLE); a missing target rate (the
     *   listener's stored rate lies below the DAC's lowest, so the derivation yields none - Gate 3, F-V)
     *   is Rejected(MODULATED_DSD_NO_NATIVE_ALT), the DAC reason, never UNDELIVERABLE.
     * TA2 (user-observable): Mono and surround recordings play under the creed as stereo DSD; a
     *   source the Engine cannot reduce to stereo is skipped by name, never garbled.
     * TA3 (semantics): The classifier's channel rule and `DownmixSupport` (3.0 and 5.1 only);
     *   `charter.VI.1`.
     */
    @Test
    fun `channels are conformed to a stereo wire or refused typed`() {
        for (channels in listOf(1, 3, 6)) {
            val selected = classify(44_100, channels = channels) as RegimeSelection.Selected
            assertEquals("$channels channels", 2, selected.regime.channelCount)
        }
        assertEquals(TrackRejectionReason.MODULATED_DSD_UNDELIVERABLE, reasonOf(classify(44_100, channels = 4)))
        assertEquals(TrackRejectionReason.MODULATED_DSD_UNDELIVERABLE, reasonOf(classify(44_100, channels = 0)))
        assertEquals(TrackRejectionReason.MODULATED_DSD_NO_NATIVE_ALT, reasonOf(classify(44_100, target = null)))
        val noFormat = RegimeClassifier.classify(
            profiles = profiles, requestedSampleRateHz = 44_100, requestedChannelCount = 2,
            policy = FidelityPolicy.MODULATED_DSD, sourceFormat = null, codecClass = CodecClass.LOSSLESS,
            dacDsdProfile = dacWithNative, modulatedTargetRate = DsdRate.DSD128,
        )
        assertEquals(TrackRejectionReason.MODULATED_DSD_UNDELIVERABLE, reasonOf(noFormat))
    }

    /**
     * TA1 (what tested): The same 44.1 kHz stereo PCM source under WIDE, SOURCE_MATCHING and
     *   BIT_PERFECT with a `modulatedTargetRate` supplied is Selected with `sourceKind` FILE_BYTES and
     *   never the DSD_RAW payload: the target rate is read only under the creed.
     * TA2 (user-observable): Choosing the creed changes how PCM is carried; the other three policies
     *   carry the same track exactly as before.
     * TA3 (semantics): campaign invariant I9 (the sacred three unmoved).
     */
    @Test
    fun `the target rate is inert under every other policy`() {
        for (p in listOf(FidelityPolicy.WIDE, FidelityPolicy.SOURCE_MATCHING, FidelityPolicy.BIT_PERFECT)) {
            val r = classify(44_100, policy = p)
            assertTrue("$p must select", r is RegimeSelection.Selected)
            val regime = (r as RegimeSelection.Selected).regime
            assertEquals("$p", TransportSourceKind.FILE_BYTES, regime.sourceKind)
            assertNotEquals("$p", PayloadFormat.DSD_RAW, regime.payloadFormat)
        }
    }

    /**
     * TA1 (what tested): Two [TransportRegime]s equal in every field except `sourceKind` are `!=`;
     *   [PrewarmController.computeFeasibility] on (DSD-file regime, modulated regime) and the reverse
     *   is REGIME_BREAK; on two modulated regimes at one rate (two different tracks) it is
     *   SAME_RENDER_REGIME; on two DSD-file regimes it is SAME_RENDER_REGIME (unchanged).
     * TA2 (user-observable): Moving from a DSD file to a modulated PCM track (or back) restarts the
     *   transport instead of splicing two differently-made streams under one session's truth; two
     *   modulated tracks in a row play gaplessly.
     * TA3 (semantics): The TransportRegime identity law (data-class equality is the feasibility
     *   test) and `charter.I` (a session's truth is true for its whole life).
     */
    @Test
    fun `sourceKind makes a file-to-modulated boundary a regime break`() {
        val modulated = (classify(44_100) as RegimeSelection.Selected).regime
        val modulatedOther = (classify(48_000) as RegimeSelection.Selected).regime
        val fileDsd = modulated.copy(sourceKind = TransportSourceKind.FILE_BYTES)
        assertNotEquals(fileDsd, modulated)
        assertEquals(TransitionFeasibility.REGIME_BREAK, PrewarmController.computeFeasibility(fileDsd, modulated))
        assertEquals(TransitionFeasibility.REGIME_BREAK, PrewarmController.computeFeasibility(modulated, fileDsd))
        assertEquals(TransitionFeasibility.SAME_RENDER_REGIME, PrewarmController.computeFeasibility(modulated, modulatedOther))
        assertEquals(TransitionFeasibility.SAME_RENDER_REGIME, PrewarmController.computeFeasibility(fileDsd, fileDsd.copy()))
    }
}
