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

import com.voxmachinaaudio.player.audio.DescriptorProfile
import com.voxmachinaaudio.player.audio.PayloadFormat
import com.voxmachinaaudio.player.audio.StreamSpec
import com.voxmachinaaudio.player.audio.SyncType
import com.voxmachinaaudio.player.audio.device.DeviceQuirkRegistry
import com.voxmachinaaudio.player.audio.dsd.DsdBitOrder
import com.voxmachinaaudio.player.audio.dsd.DsdCapabilityScanner
import com.voxmachinaaudio.player.audio.dsd.DsdInterleaveMode
import com.voxmachinaaudio.player.audio.dsd.DsdRate
import com.voxmachinaaudio.player.audio.dsd.DsdStreamInfo
import com.voxmachinaaudio.player.audio.source.SourceEncoding
import com.voxmachinaaudio.player.audio.source.SourceFormat
import com.voxmachinaaudio.player.common.CodecClass
import com.voxmachinaaudio.player.common.FidelityPolicy
import com.voxmachinaaudio.player.common.WideOutputTarget
import com.voxmachinaaudio.player.engine.regime.DsdPcmFallbackRate
import com.voxmachinaaudio.player.engine.regime.RegimeClassifier
import com.voxmachinaaudio.player.engine.regime.RegimeSelection
import com.voxmachinaaudio.player.engine.regime.TestProfiles
import com.voxmachinaaudio.player.engine.regime.TrackRejectionReason
import com.voxmachinaaudio.player.engine.regime.dsdPcmFallbackRate
import com.voxmachinaaudio.player.engine.regime.resolveWideOutputPair
import com.voxmachinaaudio.player.engine.regime.selectPcmFallbackRateHz
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Rite of the Concordant Postures, G1 (D6): the ONE rule for the PCM rate a DSD source falls back to, [dsdPcmFallbackRate], and the
 * agreement of its two askers, the classifier's PcmFallback arms and the dispatcher's DSP-forced fallback
 * ([buildDsdPcmFallbackRegimeCore]), on the rate and on the TYPED refusal. Pure value-in, verdict-out, plus the real classifier. Plain JVM.
 */
class DsdPcmFallbackRateTest {

    private val quirk = DeviceQuirkRegistry.DEFAULT
    private val pcmDac: List<DescriptorProfile> = listOf(TestProfiles.alt1S16(), TestProfiles.alt2S24(), TestProfiles.alt3S32())
    private val noDsd = DsdCapabilityScanner.DacDsdProfile()
    private val dsd64Info = DsdStreamInfo(
        sampleRateHz = 2_822_400L, channelCount = 2, sampleCountPerChannel = 2_822_400L * 300, dsdRate = DsdRate.DSD64,
        durationMs = 300_000, blockSizePerChannel = 4096, dataOffset = 92, dataSize = 2_822_400L * 300 / 8 * 2,
        interleaveMode = DsdInterleaveMode.BLOCK_PER_CHANNEL, bitOrder = DsdBitOrder.LSB_FIRST,
    )
    private val dsdSource = SourceFormat(2_822_400, 2, 1, encoding = SourceEncoding.DSD, dsdRateMultiplier = 64)
    private val someSpec = StreamSpec(
        sampleRateHz = 176_400, channelCount = 2, subslotSize = 3, bitResolution = 24, payloadFormat = PayloadFormat.DOP_24,
        endpointAddress = 0x01, feedbackEndpointAddress = 0, syncType = SyncType.ASYNCHRONOUS, maxPacketSize = 512,
    )

    private fun rate(
        policy: FidelityPolicy,
        profiles: List<DescriptorProfile> = pcmDac,
        target: WideOutputTarget = WideOutputTarget.AUTO,
        refused: Set<Int> = emptySet(),
        baseline: Int? = 48_000,
    ) = dsdPcmFallbackRate(policy, DsdRate.DSD64, profiles, target, refused, baseline)

    /**
     * TA1 (what tested): [dsdPcmFallbackRate] as a table. WIDE returns the Wide pair ([resolveWideOutputPair]'s rate and depth) for an
     *   Auto target, a named rate and depth, and a named rate the DAC has refused (cleared to Auto), and does so even when the DAC advertises
     *   no rate (the advertised-rate gate does not apply under Wide). SOURCE_MATCHING, BIT_PERFECT and MODULATED_DSD return the rate
     *   [selectPcmFallbackRateHz] names, with no Wide depth, and the same rate whatever the baseline.
     * TA2 (user-observable): a Wide listener's DSD file is decimated to the one output format they chose (or the DAC's baseline); a Source
     *   Matching or Bit Perfect listener's DSD file that needs PCM is decimated to the highest rate their DAC advertises; neither is
     *   played at a rate the other's rule would have picked.
     * TA3 (semantics): Concordant Postures G1 D6 (one `dsdPcmFallbackRate`; the Wide pair stays on `resolveWideOutputPair`); Chosen Measure
     *   I-1 / I-3 (DSD conformed to the Wide pair like any source); Rite of Clemency Phase B (the advertised-rate fallback outside Wide).
     */
    @Test
    fun `the fallback rate is the wide pair under wide and the advertised rate elsewhere`() {
        for ((target, refused) in listOf(
            WideOutputTarget.AUTO to emptySet<Int>(),
            WideOutputTarget(96_000, 24) to emptySet(),
            WideOutputTarget(96_000, 24) to setOf(96_000),
        )) {
            val pair = resolveWideOutputPair(target, 48_000, refused)
            assertEquals("WIDE $target refused=$refused", DsdPcmFallbackRate.Rate(pair.rateHz, pair.depthBits), rate(FidelityPolicy.WIDE, target = target, refused = refused))
        }
        assertEquals(DsdPcmFallbackRate.Rate(48_000, null), rate(FidelityPolicy.WIDE))
        assertEquals("no advertised rate does not gate Wide", DsdPcmFallbackRate.Rate(48_000, null), rate(FidelityPolicy.WIDE, profiles = emptyList()))

        val advertised = selectPcmFallbackRateHz(DsdRate.DSD64, pcmDac)!!
        for (p in listOf(FidelityPolicy.SOURCE_MATCHING, FidelityPolicy.BIT_PERFECT, FidelityPolicy.MODULATED_DSD)) {
            assertEquals("$p", DsdPcmFallbackRate.Rate(advertised, null), rate(p))
            assertEquals("$p: the baseline plays no part", DsdPcmFallbackRate.Rate(advertised, null), rate(p, baseline = null))
        }
    }

    /**
     * TA1 (what tested): every TYPED refusal of [dsdPcmFallbackRate]: WIDE with no scan baseline on an unread DAC (empty list) is
     *   NO_PROFILES_AVAILABLE; on a DAC whose every alternate is RAW is WIDE_NO_PCM_OUTPUT; on a PCM-bearing DAC is
     *   WIDE_OUTPUT_TARGET_CONFLICT; the non-Wide policies on a DAC that advertises no rate are DSD_NO_FALLBACK_RATE. Each is a `Refused`,
     *   never a bare null.
     * TA2 (user-observable): the typed reason that decides the skip is the true cause (the DAC has no PCM output, the Wide choice has no pair, the device is unread, no rate is advertised), never one generic "nothing to play"; that the listener is then TOLD that reason is proven end to end in `DsdRefusalEndToEndTest`.
     * TA3 (semantics): Concordant Postures G1 D6 (the dispatcher's bare `null` becomes the classifier's typed refusal: `wideNoBaselineDsdReason`,
     *   `WIDE_NO_PCM_OUTPUT`, `DSD_NO_FALLBACK_RATE`); Chosen Measure G-2 / I-7 (never "no PCM output" on an unread or PCM-bearing list);
     *   `charter.B2` (typed refusals).
     */
    @Test
    fun `every refusal is typed`() {
        val raw = listOf(TestProfiles.alt4DsdNative())
        assertEquals(DsdPcmFallbackRate.Refused(TrackRejectionReason.NO_PROFILES_AVAILABLE), rate(FidelityPolicy.WIDE, profiles = emptyList(), baseline = null))
        assertEquals(DsdPcmFallbackRate.Refused(TrackRejectionReason.WIDE_NO_PCM_OUTPUT), rate(FidelityPolicy.WIDE, profiles = raw, baseline = null))
        assertEquals(DsdPcmFallbackRate.Refused(TrackRejectionReason.WIDE_OUTPUT_TARGET_CONFLICT), rate(FidelityPolicy.WIDE, baseline = null))
        for (p in listOf(FidelityPolicy.SOURCE_MATCHING, FidelityPolicy.BIT_PERFECT, FidelityPolicy.MODULATED_DSD)) {
            assertEquals("$p", DsdPcmFallbackRate.Refused(TrackRejectionReason.DSD_NO_FALLBACK_RATE), rate(p, profiles = emptyList()))
        }
    }

    private fun core(policy: FidelityPolicy, profiles: List<DescriptorProfile>, baseline: Int?, target: WideOutputTarget = WideOutputTarget.AUTO, refused: Set<Int> = emptySet()) =
        buildDsdPcmFallbackRegimeCore(
            spec = someSpec, userPolicy = policy, dsdInfo = dsd64Info, profiles = profiles, quirkProfile = quirk,
            wideOutputTarget = target, refusedRatesHz = refused, scanBaselineRateHz = baseline,
        )

    private fun classify(policy: FidelityPolicy, profiles: List<DescriptorProfile>, baseline: Int?, target: WideOutputTarget = WideOutputTarget.AUTO, refused: Set<Int> = emptySet()) =
        RegimeClassifier.classify(
            profiles = profiles, requestedSampleRateHz = 2_822_400, requestedChannelCount = 2, policy = policy,
            quirkProfile = quirk, sourceFormat = dsdSource, codecClass = CodecClass.UNCOMPRESSED, dacDsdProfile = noDsd,
            wideOutputTarget = target, refusedRatesHz = refused, scanBaselineRateHz = baseline,
        )

    /**
     * TA1 (what tested): the classifier/dispatcher agreement on the refusal reason. For each refusal case of the table above reachable from
     *   both askers (WIDE with no baseline over an unread, a RAW-only and a PCM-bearing DAC; SOURCE_MATCHING over a DAC advertising no
     *   rate) the real classifier on a DSD source with no native or DoP route and `buildDsdPcmFallbackRegimeCore` both answer `Rejected`
     *   with the SAME reason, equal to [dsdPcmFallbackRate]'s. The dispatcher's BIT_PERFECT row (a classifier-internal Source Matching
     *   expediency) refuses with the same reason as Source Matching. The rate rows: for WIDE (Auto, and a named pair) and SOURCE_MATCHING the
     *   classifier's and the dispatcher's selected spec name the same sample rate; BIT_PERFECT's DSP-forced rate is Source Matching's, and the
     *   stamp on every dispatcher selection is the listener's own policy (the Sealed Heresy).
     * TA2 (user-observable): the pure rule the classifier and the DSP-coercion door share names the SAME reason and the SAME PCM rate for the same DSD file, so a track refused (or decimated) when it is classified is refused (or decimated) the same way when a software processor forces the fallback; the skip text the listener sees is proven in `DsdRefusalEndToEndTest`.
     * TA3 (semantics): Concordant Postures G1 D6 (a classifier-dispatcher agreement pin on the refusal reason); Rite of the Sealed Heresy
     *   (`Selected.policy == userPolicy`, `SealedHeresyRegimePolicyTest`); Reductor (a cure for duplication must retire the twins).
     */
    @Test
    fun `the classifier and the dispatcher core refuse and rate alike`() {
        val raw = listOf(TestProfiles.alt4DsdNative())
        data class Case(val policy: FidelityPolicy, val profiles: List<DescriptorProfile>, val baseline: Int?)
        for (c in listOf(
            Case(FidelityPolicy.WIDE, emptyList(), null),
            Case(FidelityPolicy.WIDE, raw, null),
            Case(FidelityPolicy.WIDE, pcmDac, null),
            Case(FidelityPolicy.SOURCE_MATCHING, emptyList(), 48_000),
        )) {
            val expected = (rate(c.policy, c.profiles, baseline = c.baseline) as DsdPcmFallbackRate.Refused).reason
            val viaClassifier = classify(c.policy, c.profiles, c.baseline) as RegimeSelection.Rejected
            val viaDispatcher = core(c.policy, c.profiles, c.baseline) as RegimeSelection.Rejected
            assertEquals("$c: classifier", expected, viaClassifier.reason)
            assertEquals("$c: dispatcher", expected, viaDispatcher.reason)
        }
        assertEquals(
            "BIT_PERFECT refuses as Source Matching does",
            (core(FidelityPolicy.SOURCE_MATCHING, emptyList(), 48_000) as RegimeSelection.Rejected).reason,
            (core(FidelityPolicy.BIT_PERFECT, emptyList(), 48_000) as RegimeSelection.Rejected).reason,
        )

        for ((policy, target) in listOf(
            FidelityPolicy.WIDE to WideOutputTarget.AUTO,
            FidelityPolicy.WIDE to WideOutputTarget(96_000, 24),
            FidelityPolicy.SOURCE_MATCHING to WideOutputTarget.AUTO,
        )) {
            val viaClassifier = classify(policy, pcmDac, 48_000, target) as RegimeSelection.Selected
            val viaDispatcher = core(policy, pcmDac, 48_000, target) as RegimeSelection.Selected
            assertEquals("$policy $target: one rate", viaClassifier.streamSpec.sampleRateHz, viaDispatcher.streamSpec.sampleRateHz)
            assertEquals("$policy $target: the stamp is the listener's policy", policy, viaDispatcher.policy)
        }
        val forced = core(FidelityPolicy.BIT_PERFECT, pcmDac, 48_000) as RegimeSelection.Selected
        assertEquals("BIT_PERFECT's DSP-forced rate is Source Matching's", (core(FidelityPolicy.SOURCE_MATCHING, pcmDac, 48_000) as RegimeSelection.Selected).streamSpec.sampleRateHz, forced.streamSpec.sampleRateHz)
        assertEquals(FidelityPolicy.BIT_PERFECT, forced.policy)
        assertNull("a source with no DSD rate is the only null", buildDsdPcmFallbackRegimeCore(someSpec, FidelityPolicy.WIDE, dsd64Info.copy(dsdRate = null), pcmDac, quirk))
    }
}
