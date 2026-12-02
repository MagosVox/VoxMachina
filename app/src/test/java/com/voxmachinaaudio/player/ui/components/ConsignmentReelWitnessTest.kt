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

package com.voxmachinaaudio.player.ui.components

import com.voxmachinaaudio.player.audio.PayloadFormat
import com.voxmachinaaudio.player.audio.SyncType
import com.voxmachinaaudio.player.audio.device.DsdTransportOverride
import com.voxmachinaaudio.player.audio.diagnostics.DecoderPath
import com.voxmachinaaudio.player.audio.diagnostics.DeviceDiagnostics
import com.voxmachinaaudio.player.audio.diagnostics.DspStage
import com.voxmachinaaudio.player.audio.diagnostics.PlaybackDiagnostics
import com.voxmachinaaudio.player.audio.diagnostics.RenderFidelity
import com.voxmachinaaudio.player.audio.diagnostics.RenderTruth
import com.voxmachinaaudio.player.audio.diagnostics.SourceMetadata
import com.voxmachinaaudio.player.audio.diagnostics.StructuralTruth
import com.voxmachinaaudio.player.audio.source.PipelineDomain
import com.voxmachinaaudio.player.common.CodecClass
import com.voxmachinaaudio.player.common.FidelityPolicy
import com.voxmachinaaudio.player.engine.regime.AdmissionCase
import com.voxmachinaaudio.player.engine.regime.RegimeSelectionSnapshot
import com.voxmachinaaudio.player.ui.diagnostics.sessionPolicyOf
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Rite of the Concordant Postures, G2, I4: the reel is decided by the WITNESS (the playing session's policy,
 * `sessionPolicyOf`), never by the configured selection. The Annex composes `deriveConsignmentReel(diag, sessionPolicyOf(...))`;
 * these rows run that exact composition over real diagnostics values and flip the CONFIGURED policy with the render unchanged.
 * `ConsignmentReelDitherParityTest` and `ConsignmentReelDecimatedTest` are kept untouched. That the Annex screen really passes the
 * witness (and not the configured policy) into the derivation is a composable seam, pinned by source in
 * `SessionPolicyWitnessSourcePinTest`. Attestation standard: `Doctrine/test_attestation_charter.md`.
 */
class ConsignmentReelWitnessTest {

    private val pcmFlac = SourceMetadata(
        codec = "FLAC", codecClass = CodecClass.LOSSLESS, sampleRateHz = 44_100, bitDepth = 24, channelCount = 2,
        durationMs = 180_000L, decoderPath = DecoderPath.SOFTWARE_FLAC, bitrateKbps = null,
    )

    private fun render(domain: PipelineDomain) = RenderTruth.PcmRender(
        outputSampleRateHz = 44_100, outputBitDepth = 24, outputChannelCount = 2, payloadFormat = PayloadFormat.S24_3LE,
        resamplerMode = null, resampleRatio = null, channelTransforms = emptyList(), headroomDb = null,
        fidelity = RenderFidelity.LOSSLESS_PROCESSING, pipelineDomain = domain,
    )

    private fun structural(policy: FidelityPolicy, domain: PipelineDomain) = StructuralTruth(
        outputSampleRateHz = 44_100, outputBitDepth = 24, outputChannelCount = 2, payloadFormat = PayloadFormat.S24_3LE,
        pipelineDomain = domain, sourceSampleRateHz = 44_100, channelTransforms = emptyList(), resamplerMode = null,
        resampleRatio = null, fidelityPolicy = policy, dsdTransportOverride = DsdTransportOverride.DEFAULT,
        dvcEnabled = false, dspChain = listOf(DspStage.SOURCE_DECODE),
    )

    private fun device(stamp: FidelityPolicy) = DeviceDiagnostics(
        vendorId = 1, productId = 2, deviceName = "Test DAC", audioSpecVersion = 0x0200, altSettingCount = 1,
        chosenAltSetting = 1, endpointAddress = 1, feedbackEndpointAddress = 0, syncType = SyncType.ASYNCHRONOUS,
        clockRangeQuerySucceeded = true, setCurSucceeded = true, discoveredSampleRates = setOf(44_100), scanLog = emptyList(),
        regimeSelection = RegimeSelectionSnapshot(
            policy = stamp, selected = true, chosenAlternateSetting = 1, chosenBitResolution = 24, chosenSubslotSize = 3,
            chosenPayloadFormat = "S24_3LE", descriptorBitDepth = 24, principle = "TEST", rejectionReason = null,
            totalCandidates = 1, admittedCandidates = 1, excludedCandidates = 0, selectionLog = emptyList(),
            realizedCase = AdmissionCase.NATIVE,
        ),
    )

    private fun diag(domain: PipelineDomain, stamp: FidelityPolicy, configured: FidelityPolicy?) = PlaybackDiagnostics(
        source = pcmFlac, render = render(domain), device = device(stamp), configuredFidelityPolicy = configured,
    )

    /** The Annex's composition, verbatim: the witness, then the derivation. */
    private fun reel(d: PlaybackDiagnostics, snapshot: StructuralTruth?) = deriveConsignmentReel(d, sessionPolicyOf(d, snapshot))

    /** The retired wiring, as the Annex had it: the configured policy first, the published session policy after. A NEGATIVE CONTROL only. */
    private fun legacyReel(d: PlaybackDiagnostics) = deriveConsignmentReel(d, d.configuredFidelityPolicy ?: d.device?.regimeSelection?.policy)

    /**
     * TA1 (what tested): the Annex composition `deriveConsignmentReel(diag, sessionPolicyOf(diag, snapshot))` over a BIT_PERFECT
     *   session (integer-passthrough render) and a SOURCE_MATCHING session (float render), with the diagnostics' CONFIGURED
     *   policy field set to every policy and null (this proves the witness composition ignores that field; it does not by itself
     *   prove the screen's wiring, which is the source pin's), plus a NEGATIVE CONTROL: the retired wiring
     *   (`configured ?: published`) does move the reel under the same flips, so these assertions can fail; plus the seam (probe stamp WIDE, snapshot
     *   BIT_PERFECT) and the no-render case.
     * TA2 (user-observable): changing the fidelity policy with the Annex open mid-track does not redraw the reel: a Bit Perfect
     *   track keeps its Bypass reel (bits pass as witnessed) and a Transform track keeps its transform line until the next
     *   track is built; and a first-track-after-attach Bit Perfect build is not drawn as the probe's Wide.
     * TA3 (semantics): Concordant Postures I4 (the reel's kind is decided by the playing session's policy, `render != null` lock
     *   base, never the configured selection); the G2 named seam; session lock base (`architecture.md` ~:801); P-4 (C1 keys the
     *   reel on the playing session's policy, not `pipelineDomain`).
     */
    @Test
    fun `flipping the configured policy mid-track with the render unchanged never changes the reel`() {
        val bpSnap = structural(FidelityPolicy.BIT_PERFECT, PipelineDomain.INTEGER_PASSTHROUGH)
        val smSnap = structural(FidelityPolicy.SOURCE_MATCHING, PipelineDomain.FLOAT32)
        val configuredValues = listOf(null) + FidelityPolicy.values().toList()

        val bpReels = configuredValues.map { reel(diag(PipelineDomain.INTEGER_PASSTHROUGH, FidelityPolicy.BIT_PERFECT, it), bpSnap) }
        val smReels = configuredValues.map { reel(diag(PipelineDomain.FLOAT32, FidelityPolicy.SOURCE_MATCHING, it), smSnap) }

        assertEquals("BP session: Bypass reel under every configured policy", setOf(ReelKind.Bypass), bpReels.map { it?.kind }.toSet())
        assertEquals("BP session: the reel is identical, not merely the same kind", 1, bpReels.toSet().size)
        assertEquals("SM session: Transform reel under every configured policy", setOf(ReelKind.Transform), smReels.map { it?.kind }.toSet())
        assertEquals("SM session: the reel is identical", 1, smReels.toSet().size)
        assertNotEquals("the two sessions are told apart", bpReels.first(), smReels.first())

        // Negative control: the retired wiring (configured policy first) DOES move the reel under the same flips, so the
        // assertions above can fail. Flipping a BP session's configured policy to WIDE turns its Bypass reel into a Transform.
        val bpUnderWideConfigured = diag(PipelineDomain.INTEGER_PASSTHROUGH, FidelityPolicy.BIT_PERFECT, FidelityPolicy.WIDE)
        assertEquals(ReelKind.Transform, legacyReel(bpUnderWideConfigured)?.kind)
        assertEquals(ReelKind.Bypass, reel(bpUnderWideConfigured, bpSnap)?.kind)
        val smUnderBpConfigured = diag(PipelineDomain.FLOAT32, FidelityPolicy.SOURCE_MATCHING, FidelityPolicy.BIT_PERFECT)
        assertEquals(ReelKind.Bypass, legacyReel(smUnderBpConfigured)?.kind)
        assertEquals(ReelKind.Transform, reel(smUnderBpConfigured, smSnap)?.kind)

        // The seam: the probe's WIDE stamp, a BP build. The reel is the Bypass, not the Wide transform.
        val probe = diag(PipelineDomain.INTEGER_PASSTHROUGH, FidelityPolicy.WIDE, FidelityPolicy.WIDE)
        assertEquals(ReelKind.Bypass, reel(probe, bpSnap)?.kind)

        // No render: the witness is null and the reel is the bare cog, whatever is configured.
        val none = PlaybackDiagnostics(source = pcmFlac, device = device(FidelityPolicy.BIT_PERFECT), configuredFidelityPolicy = FidelityPolicy.BIT_PERFECT)
        assertNull(reel(none, bpSnap))
    }
}
