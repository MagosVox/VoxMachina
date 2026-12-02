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

package com.voxmachinaaudio.player.engine.policy

import com.voxmachinaaudio.player.audio.PcmFloatSource
import com.voxmachinaaudio.player.audio.decode.FfmpegPcmSource
import com.voxmachinaaudio.player.audio.diagnostics.ReplayGainTags
import com.voxmachinaaudio.player.audio.diagnostics.SourceMetadata
import com.voxmachinaaudio.player.audio.diagnostics.SourceMetadataFactory
import com.voxmachinaaudio.player.audio.dsd.DsdCapabilityScanner
import com.voxmachinaaudio.player.audio.source.BufferedSourcePipeline
import com.voxmachinaaudio.player.audio.source.SourceFormat
import com.voxmachinaaudio.player.audio.transform.TransformationFactory
import com.voxmachinaaudio.player.common.CodecClass
import com.voxmachinaaudio.player.common.FidelityPolicy
import com.voxmachinaaudio.player.engine.regime.RegimeClassifier
import com.voxmachinaaudio.player.engine.regime.RegimeSelection
import com.voxmachinaaudio.player.engine.regime.TestProfiles
import com.voxmachinaaudio.player.engine.workflow.OneFilePlaybackOrchestrator
import com.voxmachinaaudio.player.engine.workflow.OneFilePlaybackRequest
import com.voxmachinaaudio.player.engine.workflow.PlaybackSourceResolver
import com.voxmachinaaudio.player.engine.workflow.ProbeOutcome
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Chosen Measure Campaign I, G1 fold 4 (T17): Wide's mono wire made REACHABLE. Folds 2-3 built the conform and the
 * classifier's mono selection, but admission at the probe doors still refused a 2ch source against a target of one
 * channel, so no stereo track ever reached the conform on a mono-only DAC. T17 pins the admission rule itself (the gate
 * `foldToMonoAdmitted`) and then the PATH: a real classify of a mono-only DAC, the real
 * [OneFilePlaybackOrchestrator.probe] door, and the real conform. Plain JVM. Attestation standard:
 * `Doctrine/test_attestation_charter.md`.
 *
 * Declared fakes (TA3): the resolver is a stand-in that returns a configured [SourceFormat] (no decoder, no Android);
 * the resampler memory predicates are left default for sources at the target rate (no resample plan is asked). The
 * `QueueEventBridge` and `PlaybackEngine` doors sit behind live engine state and are NOT driven here; each is a
 * one-line pass of the same gate (`wideStereoConformApplies(policy)`) to the orchestrator door driven below.
 */
class WideMonoAdmissionTest {

    private fun evaluate(channels: Int, target: Int, fold: Boolean) = SourceAdmissionPolicy.evaluate(
        sourceFormat = SourceFormat(48_000, channels, 24), targetSampleRateHz = 48_000, targetChannelCount = target,
        foldToMonoAdmitted = fold,
    )

    /**
     * TA1 (what tested): [SourceAdmissionPolicy.evaluate] at a target of 1 channel with `foldToMonoAdmitted = true`: a
     *   1ch source is Admitted with MONO_MATCH; a 2ch source is RequiresTransformation with exactly [FOLD_TO_MONO]; a 3ch
     *   (3.0) and a 6ch (5.1) source with exactly [DOWNMIX_TO_STEREO, FOLD_TO_MONO] in that order; a 4ch and an 8ch
     *   source are Rejected with exactly UNSUPPORTED_CHANNEL_LAYOUT (so the Wide refusal typing still sees them). Every
     *   admitted case lists no sample-rate or encoding rejection (rate equals target).
     * TA2 (user-observable): on a DAC that can only carry mono, a Wide listener's stereo, 3.0 and 5.1 tracks are
     *   accepted and played as one mono mix instead of being skipped with a channel-mismatch card; quad and 7.1 tracks
     *   are still skipped by name.
     * TA3 (semantics): Chosen Measure G-4 "Mix to mono instead" and CI-2 (one pair for every source); fold 4 item 1
     *   (admission learns the mono wire, Wide only).
     */
    @Test
    fun `T17 with the fold admitted a target of one channel takes 1ch 2ch 3_0 and 5_1 and still refuses 4ch and 8ch`() {
        val mono = evaluate(1, 1, fold = true)
        assertTrue(mono.toString(), mono is SourceAdmissionResult.Admitted)
        assertTrue((mono as SourceAdmissionResult.Admitted).reasons.contains(AdmissionReason.MONO_MATCH))

        val stereo = evaluate(2, 1, fold = true)
        assertTrue(stereo.toString(), stereo is SourceAdmissionResult.RequiresTransformation)
        assertEquals(listOf(TransformationRequirement.FOLD_TO_MONO), (stereo as SourceAdmissionResult.RequiresTransformation).requirements)

        for (ch in listOf(3, 6)) {
            val r = evaluate(ch, 1, fold = true)
            assertTrue("$ch ch: $r", r is SourceAdmissionResult.RequiresTransformation)
            assertEquals(
                "$ch ch",
                listOf(TransformationRequirement.DOWNMIX_TO_STEREO, TransformationRequirement.FOLD_TO_MONO),
                (r as SourceAdmissionResult.RequiresTransformation).requirements,
            )
        }
        for (ch in listOf(4, 8)) {
            val r = evaluate(ch, 1, fold = true)
            assertTrue("$ch ch: $r", r is SourceAdmissionResult.Rejected)
            assertEquals("$ch ch", listOf(AdmissionReason.UNSUPPORTED_CHANNEL_LAYOUT), (r as SourceAdmissionResult.Rejected).reasons)
        }
    }

    /**
     * TA1 (what tested): the same [SourceAdmissionPolicy.evaluate] calls with the gate at its default (false, as every
     *   non-Wide policy passes it) and explicitly false: a 2ch source against a target of 1 is Rejected, and the result
     *   (class and reasons) is identical between the default call and the explicit-false call; a 6ch source against 1 is
     *   still the pre-existing DOWNMIX_TO_STEREO only (no FOLD_TO_MONO is ever named); and with the gate TRUE a target of
     *   2 is unchanged (2ch admitted STEREO_MATCH, 6ch DOWNMIX only, 1ch fanned out DUPLICATE_MONO_TO_STEREO), so the
     *   gate acts on the mono wire alone.
     * TA2 (user-observable): Source Matching and Bit Perfect listeners never have a stereo track silently mixed down to
     *   mono; a Wide listener on a stereo-capable DAC hears the same stereo and downmix behaviour as before.
     * TA3 (semantics): Chosen Measure CI-8 (other postures unchanged) and the bit-perfect charter (no transformation the
     *   policy did not choose); fold 4 item 1 "every other policy: byte-identical admission".
     */
    @Test
    fun `T17 without the gate admission is exactly as it was and the gate never touches a target of two`() {
        val dflt = SourceAdmissionPolicy.evaluate(SourceFormat(48_000, 2, 24), 48_000, 1)
        assertTrue(dflt.toString(), dflt is SourceAdmissionResult.Rejected)
        val off = evaluate(2, 1, fold = false)
        assertEquals(dflt, off)

        val six = evaluate(6, 1, fold = false)
        assertTrue(six.toString(), six is SourceAdmissionResult.RequiresTransformation)
        assertEquals(listOf(TransformationRequirement.DOWNMIX_TO_STEREO), (six as SourceAdmissionResult.RequiresTransformation).requirements)

        assertTrue(evaluate(2, 2, fold = true).toString(), evaluate(2, 2, fold = true) is SourceAdmissionResult.Admitted)
        val six2 = evaluate(6, 2, fold = true) as SourceAdmissionResult.RequiresTransformation
        assertEquals(listOf(TransformationRequirement.DOWNMIX_TO_STEREO), six2.requirements)
        val one2 = evaluate(1, 2, fold = true) as SourceAdmissionResult.RequiresTransformation
        assertEquals(listOf(TransformationRequirement.DUPLICATE_MONO_TO_STEREO), one2.requirements)
    }

    // ---- The probe-door path ----

    private val monoOnlyDac = listOf(
        TestProfiles.alt2S24().copy(alternateSetting = 7, channelCount = 1, sampleRates = setOf(44_100, 48_000)),
    )
    private val noDsd = DsdCapabilityScanner.DacDsdProfile(
        nativeDsdRates = emptySet(), nativeProfiles = emptyMap(), dopCapableRates = emptySet(), dopProfiles = emptyMap(),
    )

    /** The runtime classify the doors reach (scan baseline supplied, the source in hand), on the mono-only DAC. */
    private fun classify(source: SourceFormat, policy: FidelityPolicy) = RegimeClassifier.classify(
        profiles = monoOnlyDac, requestedSampleRateHz = 48_000, scanBaselineRateHz = 48_000,
        requestedChannelCount = source.channelCount, policy = policy, sourceFormat = source,
        codecClass = CodecClass.LOSSLESS, dacDsdProfile = noDsd,
    )

    private fun orchestratorFor(format: SourceFormat): OneFilePlaybackOrchestrator {
        val orch = OneFilePlaybackOrchestrator(FormatResolver(format))
        orch.selectSource(OneFilePlaybackRequest(uriString = "content://test/track.flac", displayName = "track.flac"))
        return orch
    }

    private class Upstream(override val channelCount: Int) : PcmFloatSource {
        override val sampleRateHz = 48_000
        override val sourceBitDepth = 24
        override val isExhausted = false
        var closed = false
        override fun readInterleaved(target: FloatArray, requestedFrames: Int): Int {
            for (i in 0 until requestedFrames * channelCount) target[i] = 0.25f
            return requestedFrames
        }
        override fun close() { closed = true }
    }

    /**
     * TA1 (what tested): the probe-door path, driven for real: a mono-only DAC (one 1ch alternate) and a STEREO 48 kHz
     *   source. (a) [RegimeClassifier.classify] under WIDE (runtime, scan baseline) selects a 1-channel stream spec. (b)
     *   [OneFilePlaybackOrchestrator.probe] is called as the doors call it, with that spec's rate and channel count and
     *   `foldToMonoAdmitted = wideStereoConformApplies(WIDE)`: the outcome is [ProbeOutcome.Ready], the snapshot's
     *   admission is RequiresTransformation [FOLD_TO_MONO], not a rejection. (c) the real conform
     *   [TransformationFactory.conformSwapSource] (as the build calls it) over a 2ch upstream yields a 1-channel source
     *   whose read returns the fold (0.25 for equal L/R). The same probe with the gate false (what a non-Wide door
     *   passes) is [ProbeOutcome.Rejected] carrying UNSUPPORTED_CHANNEL_LAYOUT or the pre-existing reason: it must NOT be
     *   Ready. A 6ch source reaches Ready with [DOWNMIX_TO_STEREO, FOLD_TO_MONO]; a 4ch source is Rejected
     *   UNSUPPORTED_CHANNEL_LAYOUT at the same door.
     * TA2 (user-observable): a Wide listener whose DAC carries only mono presses play on a stereo album and hears it as a
     *   mono mix, rather than every track being skipped as a channel mismatch; a quad track is skipped by name.
     * TA3 (semantics): Chosen Measure G-4 and G-5 (mono wire for a DAC with no stereo alternate); fold 4 item 1 (the mono
     *   wire REACHABLE through the real admission, the proof folds 2-3 lacked: the conform was only ever called
     *   directly); the gate is `wideStereoConformApplies`, so no other policy reaches it.
     */
    @Test
    fun `T17 a stereo track on a mono-only DAC reaches the conform through the real probe door under Wide`() {
        val stereoFormat = SourceFormat(48_000, 2, 24)
        val selection = classify(stereoFormat, FidelityPolicy.WIDE)
        assertTrue(selection.selectionLog.joinToString("\n"), selection is RegimeSelection.Selected)
        val spec = (selection as RegimeSelection.Selected).streamSpec
        assertEquals(1, spec.channelCount)

        val gate = com.voxmachinaaudio.player.audio.transform.wideStereoConformApplies(FidelityPolicy.WIDE)
        assertTrue(gate)
        val orch = orchestratorFor(stereoFormat)
        val outcome = orch.probe(spec.sampleRateHz, spec.channelCount, foldToMonoAdmitted = gate)
        assertTrue("expected Ready, got $outcome", outcome is ProbeOutcome.Ready)
        val admission = orch.snapshot().admissionResult
        assertTrue(admission.toString(), admission is SourceAdmissionResult.RequiresTransformation)
        assertEquals(listOf(TransformationRequirement.FOLD_TO_MONO), (admission as SourceAdmissionResult.RequiresTransformation).requirements)

        val upstream = Upstream(2)
        val conformed = TransformationFactory.conformSwapSource(upstream, FidelityPolicy.WIDE, spec.channelCount)
        assertEquals(1, conformed.channelCount)
        val out = FloatArray(4)
        assertEquals(4, conformed.readInterleaved(out, 4))
        assertEquals(0.25f, out[0], 1e-6f)

        // The gate off (every non-Wide door): the same probe is not Ready.
        val offOrch = orchestratorFor(stereoFormat)
        val off = offOrch.probe(spec.sampleRateHz, spec.channelCount, foldToMonoAdmitted = false)
        assertFalse("a non-Wide door must not admit the fold: $off", off is ProbeOutcome.Ready)

        // 5.1 reaches Ready with the downmix then the fold; quad is refused by name at the same door.
        val sixFormat = SourceFormat(48_000, 6, 24)
        val sixSpec = (classify(sixFormat, FidelityPolicy.WIDE) as RegimeSelection.Selected).streamSpec
        assertEquals(1, sixSpec.channelCount)
        val sixOrch = orchestratorFor(sixFormat)
        assertTrue(sixOrch.probe(sixSpec.sampleRateHz, sixSpec.channelCount, foldToMonoAdmitted = gate) is ProbeOutcome.Ready)
        assertEquals(
            listOf(TransformationRequirement.DOWNMIX_TO_STEREO, TransformationRequirement.FOLD_TO_MONO),
            (sixOrch.snapshot().admissionResult as SourceAdmissionResult.RequiresTransformation).requirements,
        )
        val quadOrch = orchestratorFor(SourceFormat(48_000, 4, 24))
        val quad = quadOrch.probe(48_000, 1, foldToMonoAdmitted = gate)
        assertTrue(quad.toString(), quad is ProbeOutcome.Rejected)
        assertEquals(listOf(AdmissionReason.UNSUPPORTED_CHANNEL_LAYOUT), (quad as ProbeOutcome.Rejected).reasons)
    }

    /**
     * TA1 (what tested): the same chain on a DAC that HAS a stereo alternate (stereo plus mono) under WIDE with a stereo
     *   source: the classify selects 2 channels, the probe at 2 channels with the gate true is Ready with NO requirements
     *   (Admitted STEREO_MATCH), so the gate does not fold a stereo track on a stereo-capable DAC.
     * TA2: a Wide listener on a stereo-capable DAC hears stereo, never a mono mix, whatever the mono alternates the DAC
     *   also lists.
     * TA3: Chosen Measure G-5 "Per DAC" (any stereo alternate means a stereo wire); CI-8.
     */
    @Test
    fun `T17 on a DAC with a stereo alternate the same door admits stereo unchanged`() {
        val dac = monoOnlyDac + TestProfiles.alt2S24().copy(alternateSetting = 2, channelCount = 2, sampleRates = setOf(44_100, 48_000))
        val source = SourceFormat(48_000, 2, 24)
        val selection = RegimeClassifier.classify(
            profiles = dac, requestedSampleRateHz = 48_000, scanBaselineRateHz = 48_000, requestedChannelCount = 2,
            policy = FidelityPolicy.WIDE, sourceFormat = source, codecClass = CodecClass.LOSSLESS, dacDsdProfile = noDsd,
        ) as RegimeSelection.Selected
        assertEquals(2, selection.streamSpec.channelCount)
        val orch = orchestratorFor(source)
        assertTrue(orch.probe(48_000, 2, foldToMonoAdmitted = true) is ProbeOutcome.Ready)
        assertTrue(orch.snapshot().admissionResult is SourceAdmissionResult.Admitted)
    }

    private class FormatResolver(private val format: SourceFormat) : PlaybackSourceResolver {
        override fun probeFormat(uriString: String, displayName: String): SourceFormat = format
        override fun probeMimeType(uriString: String, requestMimeType: String?): String? = requestMimeType ?: "audio/flac"
        override fun createBufferedFlacPipeline(uriString: String, displayName: String, producerPriority: Int?): BufferedSourcePipeline.Pipeline =
            throw UnsupportedOperationException("probe only")
        override fun createBufferedFfmpegPipeline(uriString: String, displayName: String, producerPriority: Int?): BufferedSourcePipeline.Pipeline =
            throw UnsupportedOperationException("probe only")
        override fun buildFlacSourceMetadata(
            sampleRateHz: Int, channelCount: Int, bitDepth: Int, durationMs: Long?, replayGain: ReplayGainTags?,
        ): SourceMetadata = SourceMetadataFactory.forFlac(sampleRateHz, channelCount, bitDepth, durationMs, replayGain)
        override fun buildFfmpegSourceMetadata(ffmpegSource: FfmpegPcmSource, durationMs: Long?): SourceMetadata =
            throw UnsupportedOperationException("probe only")
    }
}
