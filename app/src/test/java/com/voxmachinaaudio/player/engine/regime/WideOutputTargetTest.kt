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
import com.voxmachinaaudio.player.audio.device.DsdTransportOverride
import com.voxmachinaaudio.player.audio.dsd.DsdCapabilityScanner
import com.voxmachinaaudio.player.audio.dsd.DsdRate
import com.voxmachinaaudio.player.audio.source.SourceEncoding
import com.voxmachinaaudio.player.audio.source.SourceFormat
import com.voxmachinaaudio.player.common.CodecClass
import com.voxmachinaaudio.player.common.FidelityPolicy
import com.voxmachinaaudio.player.common.WideOutputTarget
import org.junit.Assert.*
import org.junit.Test

class WideOutputTargetTest {
    private val pcm = SourceFormat(48_000, 2, 24)
    private val dsd = SourceFormat(2_822_400, 2, 1, encoding = SourceEncoding.DSD, dsdRateMultiplier = 64)
    private val profiles = TestProfiles.weaklingDac().filter { it.formatType != DescriptorProfile.FORMAT_TYPE_RAW_DATA }
    private fun pcmSelection(
        target: WideOutputTarget = WideOutputTarget.AUTO,
        policy: FidelityPolicy = FidelityPolicy.WIDE,
        originalPolicy: FidelityPolicy = policy,
        source: SourceFormat = pcm,
        candidates: List<DescriptorProfile> = profiles,
        refused: Set<Int> = emptySet(),
    ) = RegimeClassifier.classify(
        profiles = candidates, requestedSampleRateHz = 48_000, requestedChannelCount = source.channelCount,
        policy = policy, userPolicy = originalPolicy, sourceFormat = source, codecClass = CodecClass.LOSSLESS,
        wideOutputTarget = target, refusedRatesHz = refused,
    )
    private fun selected(value: RegimeSelection): RegimeSelection.Selected {
        assertTrue(value.selectionLog.joinToString("\n"), value is RegimeSelection.Selected)
        return value as RegimeSelection.Selected
    }
    private fun dsdSelection(
        target: WideOutputTarget,
        override: DsdTransportOverride = DsdTransportOverride.DEFAULT,
        source: SourceFormat = dsd,
        caps: DsdCapabilityScanner.DacDsdProfile = DsdCapabilityScanner.DacDsdProfile(),
        candidates: List<DescriptorProfile> = profiles,
    ) = RegimeClassifier.classify(
        // Chosen Measure G1: under Wide the DSD classify carries the scan baseline (48k here) in scanBaselineRateHz.
        profiles = candidates, requestedSampleRateHz = 48_000, scanBaselineRateHz = 48_000, requestedChannelCount = 2,
        policy = FidelityPolicy.WIDE, sourceFormat = source, codecClass = CodecClass.UNCOMPRESSED,
        wideOutputTarget = target, dacDsdProfile = caps, dsdOverride = override,
    )

    /**
     * TA1: Classifies real PCM with a 96k/16 target, then a depth-only target; checks the wire pair.
     * TA2: Wide sends the chosen output format; an axis left Auto keeps the baseline.
     * TA3: Wide Measure I1/I3 (per-axis Wide > Auto, depth filtering before ranking). Modified by Chosen Measure
     *   Campaign I G1: the Annex-pin precedence rows are deleted with the pins (I-4, CI-5); the invariant "Wide
     *   chooses the pair" is unchanged.
     */
    @Test fun pcm_target_reaches_the_selected_wire_pair() {
        val target = WideOutputTarget(96_000, 16)
        selected(pcmSelection(target)).let { assertEquals(96_000, it.streamSpec.sampleRateHz); assertEquals(16, it.streamSpec.bitResolution) }
        selected(pcmSelection(WideOutputTarget(depthBits = 16))).let {
            assertEquals(48_000, it.streamSpec.sampleRateHz); assertEquals(16, it.streamSpec.bitResolution)
        }
    }

    /**
     * TA1: Classifies a rate/depth pair available only on different alternates; requires a typed conflict instead of another depth.
     * TA2: A requested format the DAC cannot jointly carry is refused rather than quietly replaced.
     * TA3: Wide Measure I3 and charter.VI.1; admission and pre-rank depth filtering form one joint constraint.
     */
    @Test fun incompatible_pair_is_refused_not_substituted() {
        val split = listOf(TestProfiles.alt1S16().copy(sampleRates = setOf(48_000)), TestProfiles.alt2S24().copy(sampleRates = setOf(96_000)))
        val refusal = pcmSelection(WideOutputTarget(96_000, 16), candidates = split)
        assertTrue(refusal is RegimeSelection.Rejected)
        assertEquals(TrackRejectionReason.WIDE_OUTPUT_TARGET_CONFLICT, (refusal as RegimeSelection.Rejected).reason)
        assertFalse(wideOutputTargetIsAdmissible(WideOutputTarget(96_000, 16), split))
        assertTrue(wideOutputTargetIsAdmissible(WideOutputTarget(96_000, 24), split))
    }

    /**
     * TA1: Checks resolver isolation for every non-Wide policy and classification for each engine policy; also simulates BP's temporary Wide classifier.
     * TA2: Saved Wide preferences do not alter playback under another fidelity policy, including its existing volume fallback.
     * TA3: Wide Measure I1: eligibility follows captured listener policy, not a temporary classification policy.
     */
    @Test fun target_is_dormant_under_every_other_policy_and_temporary_wide_classifier() {
        for (policy in FidelityPolicy.entries.filter { it != FidelityPolicy.WIDE }) {
            if (policy == FidelityPolicy.HERETICAL || policy == FidelityPolicy.PENITENT) continue // service forks before the engine
            val baseline = pcmSelection(policy = policy)
            val dormant = pcmSelection(WideOutputTarget(96_000, 16), policy = policy)
            when (baseline) {
                is RegimeSelection.Selected -> assertEquals(baseline.streamSpec, selected(dormant).streamSpec)
                is RegimeSelection.Rejected -> assertEquals(baseline.reason, (dormant as RegimeSelection.Rejected).reason)
            }
        }
        val temporary = selected(pcmSelection(WideOutputTarget(96_000, 16), originalPolicy = FidelityPolicy.BIT_PERFECT))
        assertEquals(48_000, temporary.streamSpec.sampleRateHz)
        assertEquals(32, temporary.streamSpec.bitResolution)
        assertNull(temporary.wideOutputTargetSnapshot)
    }

    /**
     * TA1: Compares implicit/explicit Auto outputs and verifies selected snapshots contain the exact immutable input pair, including Auto.
     * TA2: Auto retains the existing playback format and an in-flight attempt cannot acquire a later edited preference.
     * TA3: Wide Measure I2/I3: one captured pair accompanies selection; null snapshot is distinct from captured Auto.
     */
    @Test fun auto_preserves_wire_and_selection_carries_the_attempt_snapshot() {
        val auto = selected(pcmSelection())
        assertEquals(48_000, auto.streamSpec.sampleRateHz)
        assertEquals(32, auto.streamSpec.bitResolution)
        assertEquals(WideOutputTarget.AUTO, auto.wideOutputTargetSnapshot)
        val target = WideOutputTarget(96_000, 16)
        assertSame(target, selected(pcmSelection(target)).wideOutputTargetSnapshot)
    }

    /**
     * TA1: Classifies DSD64 and DSD256 under Wide with an explicit 96k/16 pair and every DSD override (Auto, ForceDoP,
     *   ForcePcm, ForceDoPCeiling), on a DAC with no DSD capability and on one with native capability;
     *   requires 96,000 Hz / 16 bit in every case.
     * TA2: A Wide listener's DSD always arrives at the pair they chose; no DSD transport setting moves it.
     * TA3: Chosen Measure CI-2/CI-3, I-1 and I-2. Replaces `dsd_structural_fallback_honors_the_full_override_matrix`,
     *   whose premise (an explicit DSD rate or ceiling overriding the Wide rate) is retired by the spec, and
     *   `dsp_coercion_auto_rate_retains_the_exact_existing_generic_fallback` (the retired `resolveWideDsdPcmRate`
     *   itself); re-covered by ChosenMeasureWideClassifierTest.
     */
    @Test fun dsd_under_wide_reaches_the_target_pair_whatever_the_override() {
        val target = WideOutputTarget(96_000, 16)
        val native = TestProfiles.alt4DsdNative()
        val nativeCaps = DsdCapabilityScanner.DacDsdProfile(nativeDsdRates = setOf(DsdRate.DSD64, DsdRate.DSD256),
            nativeProfiles = mapOf(DsdRate.DSD64 to native, DsdRate.DSD256 to native))
        val dsd256 = dsd.copy(sampleRateHz = 11_289_600, dsdRateMultiplier = 256)
        val overrides = listOf(DsdTransportOverride.DEFAULT, DsdTransportOverride.ForceDoP,
            DsdTransportOverride.ForcePcm(48_000), DsdTransportOverride.ForceDoPCeiling(DsdRate.DSD64))
        for (override in overrides) for (src in listOf(dsd, dsd256)) for (caps in listOf(DsdCapabilityScanner.DacDsdProfile(), nativeCaps)) {
            selected(dsdSelection(target, override, src, caps, candidates = profiles + native)).let {
                assertEquals("$override $src", 96_000, it.streamSpec.sampleRateHz)
                assertEquals("$override $src", 16, it.streamSpec.bitResolution)
            }
        }
    }

    /**
     * TA1: Gives the classifier witnessed Native and DoP capabilities plus an admissible 96k/16 target; requires the
     *   PCM pair and the captured snapshot, not the Native or DoP wire.
     * TA2: Saving a Wide PCM choice sends a directly playable DSD file through decimation: that is what Wide is.
     * TA3: Chosen Measure CI-1/I-1. Replaces `native_and_successful_dop_do_not_consume_the_pcm_target` (Wide
     *   Measure I1/I3: Native/DoP did not consume the PCM target), which the spec retires for Wide.
     */
    @Test fun native_and_dop_capable_dac_still_gets_the_wide_pair() {
        val target = WideOutputTarget(96_000, 16)
        val native = TestProfiles.alt4DsdNative()
        val nativeCaps = DsdCapabilityScanner.DacDsdProfile(nativeDsdRates = setOf(DsdRate.DSD64), nativeProfiles = mapOf(DsdRate.DSD64 to native))
        val nativeResult = selected(dsdSelection(target, caps = nativeCaps, candidates = profiles + native))
        assertEquals(96_000, nativeResult.streamSpec.sampleRateHz)
        assertEquals(16, nativeResult.streamSpec.bitResolution)
        assertEquals(target, nativeResult.wideOutputTargetSnapshot)
        val dop = TestProfiles.alt2S24().copy(sampleRates = setOf(176_400))
        val dopCaps = DsdCapabilityScanner.DacDsdProfile(dopCapableRates = setOf(DsdRate.DSD64), dopProfiles = mapOf(DsdRate.DSD64 to dop))
        val dopResult = selected(dsdSelection(target, DsdTransportOverride.ForceDoP, caps = dopCaps, candidates = profiles + dop))
        assertEquals(96_000, dopResult.streamSpec.sampleRateHz)
        assertEquals(target, dopResult.wideOutputTargetSnapshot)
    }

    /**
     * TA1: Presents mono24 and stereo16 alternates for a mono source selecting16; requires the valid stereo transport instead of a false depth conflict.
     * TA2: A mono track remains playable at the selected depth when the DAC needs the existing stereo fan-out.
     * TA3: Wide Measure I3: selected depth participates in admission-viable mono preference before candidate ranking.
     */
    @Test fun mono_preference_cannot_strand_a_jointly_admitted_wide_depth() {
        val candidates = listOf(TestProfiles.alt2S24().copy(channelCount = 1), TestProfiles.alt1S16())
        val result = selected(pcmSelection(WideOutputTarget(depthBits = 16), source = pcm.copy(channelCount = 1), candidates = candidates))
        assertEquals(2, result.streamSpec.channelCount)
        assertEquals(16, result.streamSpec.bitResolution)
    }

    /**
     * TA1: Checks Auto reset on no profiles, invalid values, and a continuous-only PCM descriptor against joint admission.
     * TA2: A stale or impossible saved target is not silently normalized; Auto remains available to clear it.
     * TA3: Wide Measure I3 and the UI/service capability door's coherent-pair contract.
     */
    @Test fun capability_validation_uses_admission_and_preserves_invalid_target_values() {
        assertTrue(wideOutputTargetIsAdmissible(WideOutputTarget.AUTO, emptyList()))
        assertFalse(wideOutputTargetIsAdmissible(WideOutputTarget(-1, 7), profiles))
        val continuous = listOf(TestProfiles.alt1S16().copy(sampleRates = emptySet(), continuousRange = 44_100..96_000))
        assertTrue(wideOutputTargetIsAdmissible(WideOutputTarget(88_200, 16), continuous))
        assertTrue(wideOutputTargetIsAdmissible(WideOutputTarget(depthBits = 16), continuous))
        assertEquals(WideOutputTarget(-1, 7), WideOutputTarget(-1, 7))
    }

    /**
     * TA1 (what tested): Classifies a real 48 kHz PCM source under Wide with a 96k/16 target while 96,000 is in the
     *   connection's refused-rate set (the set a failed UAC2 provisional SET_CUR fills); then with a rate the DAC
     *   did not refuse. (Chosen Measure G1: the Bellows-pin row and the `resolveWidePcmRate` rows are deleted with the
     *   pin and the helper; the invariant is re-covered at every source by ChosenMeasureWideClassifierTest CI-9.)
     * TA2 (user-observable): After the DAC refuses the chosen output rate on this connection, every later track plays
     *   at the DAC's baseline rate and the chosen bit depth, not at the refused rate (which would mean the player
     *   opening a rate the DAC just rejected); a rate the DAC accepted is still honoured.
     * TA3 (semantics): Second Coda I4 (a refused Wide rate is never opened; the depth axis is untouched); CI-9.
     */
    @Test fun a_refused_wide_rate_resolves_auto_for_every_later_track_and_keeps_the_depth() {
        val target = WideOutputTarget(96_000, 16)
        selected(pcmSelection(target, refused = setOf(96_000))).let {
            assertEquals("the refused rate is never selected", 48_000, it.streamSpec.sampleRateHz)
            assertEquals("the chosen depth survives", 16, it.streamSpec.bitResolution)
        }
        selected(pcmSelection(target, refused = setOf(44_100))).let {
            assertEquals("an unrelated refusal does not move the choice", 96_000, it.streamSpec.sampleRateHz)
            assertEquals(16, it.streamSpec.bitResolution)
        }
    }

    /**
     * TA1 (what tested): Classifies real 48 kHz PCM under every non-Wide policy with a 96k/16 target and 96,000 in the
     *   refused set; compares each result with the same classification without the set.
     * TA2 (user-observable): Refusing a rate under Wide never changes how Bit Perfect or Source Matching play on that
     *   DAC.
     * TA3 (semantics): Second Coda I4 ("no other policy's selection changes") and Wide Measure I1 (Wide dormant outside
     *   Wide).
     */
    @Test fun the_refused_rate_set_changes_no_other_policys_selection() {
        val target = WideOutputTarget(96_000, 16)
        for (policy in listOf(FidelityPolicy.BIT_PERFECT, FidelityPolicy.SOURCE_MATCHING)) {
            val without = pcmSelection(target, policy = policy)
            val with = pcmSelection(target, policy = policy, refused = setOf(96_000, 48_000))
            when (without) {
                is RegimeSelection.Selected -> assertEquals(without.streamSpec, selected(with).streamSpec)
                is RegimeSelection.Rejected -> assertEquals(without.reason, (with as RegimeSelection.Rejected).reason)
            }
        }
    }

    /**
     * TA1 (what tested): Classifies a DSD64 file under Wide on a PCM-only DAC (the structural decimation fallback) with a
     *   96k/16 target and 96,000 in the connection's refused set.
     * TA2 (user-observable): A DSD file decimated to PCM does not open the very rate the DAC refused earlier on this
     *   connection.
     * TA3 (semantics): Second Coda I4 ("excluded from Wide selection for the connection ... Wide therefore resolves Auto
     *   on the current track and every later track") applied to the DSD-to-PCM fallback, which carries the pair itself.
     */
    @Test fun dsd_decimation_fallback_does_not_open_a_rate_the_connection_refused() {
        val refusedRun = RegimeClassifier.classify(
            profiles = profiles, requestedSampleRateHz = 48_000, scanBaselineRateHz = 48_000, requestedChannelCount = 2,
            policy = FidelityPolicy.WIDE, sourceFormat = dsd, codecClass = CodecClass.UNCOMPRESSED,
            wideOutputTarget = WideOutputTarget(96_000, 16), dacDsdProfile = DsdCapabilityScanner.DacDsdProfile(),
            dsdOverride = DsdTransportOverride.DEFAULT, refusedRatesHz = setOf(96_000),
        )
        assertTrue("a refused rate is never opened", selected(refusedRun).streamSpec.sampleRateHz != 96_000)
        assertEquals("the chosen depth survives", 16, selected(refusedRun).streamSpec.bitResolution)
    }
}
