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

package com.voxmachinaaudio.player.engine

import com.voxmachinaaudio.player.audio.PayloadFormat
import com.voxmachinaaudio.player.audio.device.DsdTransportOverride
import com.voxmachinaaudio.player.audio.diagnostics.ChannelBalanceDynamicState
import com.voxmachinaaudio.player.audio.diagnostics.ClassificationInputSnapshot
import com.voxmachinaaudio.player.audio.diagnostics.ConvolverDynamicState
import com.voxmachinaaudio.player.audio.diagnostics.DspStage
import com.voxmachinaaudio.player.audio.diagnostics.DvcDynamicState
import com.voxmachinaaudio.player.audio.diagnostics.DynamicTruthSnapshot
import com.voxmachinaaudio.player.audio.diagnostics.EngineDiagnosticsPublisher
import com.voxmachinaaudio.player.audio.diagnostics.EqDynamicState
import com.voxmachinaaudio.player.audio.diagnostics.IronFurnaceDynamicState
import com.voxmachinaaudio.player.audio.diagnostics.StructuralTruth
import com.voxmachinaaudio.player.audio.source.PipelineDomain
import com.voxmachinaaudio.player.audio.transform.ResamplerFilterMode
import com.voxmachinaaudio.player.common.FidelityPolicy
import com.voxmachinaaudio.player.engine.dsp.CrossfeedPreset
import com.voxmachinaaudio.player.engine.dsp.CrossfeedProcessor
import com.voxmachinaaudio.player.engine.dsp.CrossfeedVoicing
import com.voxmachinaaudio.player.engine.dsp.DspChainManager
import com.voxmachinaaudio.player.engine.dsp.DspChainManagerShell
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The live-truth comparison of the crossfeed choice, over a bare DspChainManager shell (the constructor loads the
 * native transport library, which a JVM test cannot) and the real ClassificationTruthManager.
 */
class CrossfeedVoicingLiveTruthTest {

    private val cachedChain = listOf(DspStage.SOURCE_DECODE, DspStage.CROSSFEED, DspStage.HEADROOM_APPLIER, DspStage.PCM_PACKER_S32_LE)

    private fun snapshot(preset: CrossfeedPreset, voicing: CrossfeedVoicing) = ClassificationInputSnapshot(
        structural = StructuralTruth(
            outputSampleRateHz = 48_000, outputBitDepth = 24, outputChannelCount = 2, payloadFormat = PayloadFormat.S24_3LE,
            pipelineDomain = PipelineDomain.FLOAT32, sourceSampleRateHz = 48_000, channelTransforms = emptyList(),
            resamplerMode = null, resampleRatio = null, fidelityPolicy = FidelityPolicy.WIDE, dsdTransportOverride = DsdTransportOverride.DEFAULT,
            dvcEnabled = false, dspChain = cachedChain, crossfeedPreset = preset, crossfeedVoicing = voicing,
        ),
        dynamic = DynamicTruthSnapshot(
            eq = EqDynamicState(masterEnabled = false), convolver = ConvolverDynamicState(masterEnabled = false),
            dvc = DvcDynamicState(gainDb = 0f), channelBalance = ChannelBalanceDynamicState(leftDb = 0f, rightDb = 0f),
            ironFurnace = IronFurnaceDynamicState(filterMode = ResamplerFilterMode.MATHEMATICAL),
        ),
        version = 1L,
    )

    private fun DspChainManager.recompute(preset: CrossfeedPreset?, voicing: CrossfeedVoicing?) =
        recomputeLiveFidelity(cachedChain, preset, voicing, null, PipelineDomain.FLOAT32, FidelityPolicy.WIDE)!!

    private fun shellWith(proc: CrossfeedProcessor): DspChainManager =
        DspChainManagerShell.allocate().also { it.activeCrossfeedProcessor = proc }

    /**
     * TA1 (what tested): Over a bare DspChainManager shell holding a running crossfeed processor, calls
     *   recomputeLiveFidelity with the cached preset and voicing. Under CUSTOM, a running 1450 Hz / 8.5 dB against a
     *   cached 700 Hz / 6.0 dB reports crossfeedVoicingChanged true, crossfeedPresetChanged false and the new voicing;
     *   an equal cached voicing reports both false. Under HIGH, a running processor built beside a different carried
     *   custom voicing reports both false against HIGH's own numbers; and CUSTOM at HIGH's numbers against a cached
     *   HIGH reports the preset changed and the voicing unchanged.
     *
     * TA2 (user-observable): After a slider move and Apply Now the card and the stale-state marker follow the
     *   numbers now running, even though the preset row did not change; and a named preset is not disturbed by
     *   whatever the listener last dialled into Custom.
     *
     * TA3 (semantics): Preserves that the preset and voicing a session runs are the ones the live-truth
     *   comparison compares (the processor's own preset and resolved voicing), with no spurious change report.
     */
    @Test
    fun `the manager reports a changed voicing under CUSTOM and ignores the carried custom under a named preset`() {
        val customNow = shellWith(CrossfeedProcessor(48_000, CrossfeedPreset.CUSTOM, CrossfeedVoicing.of(1450, 85)))
        val moved = customNow.recompute(CrossfeedPreset.CUSTOM, CrossfeedVoicing.of(700, 60))
        assertTrue("voicing alone changed", moved.crossfeedVoicingChanged)
        assertFalse("preset held at CUSTOM", moved.crossfeedPresetChanged)
        assertEquals(CrossfeedVoicing.of(1450, 85), moved.newCrossfeedVoicing)
        assertEquals(CrossfeedPreset.CUSTOM, moved.newCrossfeedPreset)

        val same = customNow.recompute(CrossfeedPreset.CUSTOM, CrossfeedVoicing.of(1450, 85))
        assertFalse(same.crossfeedVoicingChanged)
        assertFalse(same.crossfeedPresetChanged)

        val high = shellWith(CrossfeedProcessor(48_000, CrossfeedPreset.HIGH, CrossfeedVoicing.of(300, 150)))
        val quiet = high.recompute(CrossfeedPreset.HIGH, CrossfeedVoicing.of(700, 45))
        assertFalse("carried custom must not read as a change", quiet.crossfeedVoicingChanged)
        assertFalse(quiet.crossfeedPresetChanged)
        assertEquals(CrossfeedVoicing.of(700, 45), quiet.newCrossfeedVoicing)

        val customAtHigh = shellWith(CrossfeedProcessor(48_000, CrossfeedPreset.CUSTOM, CrossfeedVoicing.of(700, 45)))
        val chosen = customAtHigh.recompute(CrossfeedPreset.HIGH, CrossfeedVoicing.of(700, 45))
        assertTrue("choosing Custom is a change of preset", chosen.crossfeedPresetChanged)
        assertFalse("at the same numbers the voicing did not change", chosen.crossfeedVoicingChanged)
    }

    /**
     * TA1 (what tested): Seeds the real ClassificationTruthManager with a structural truth of CUSTOM at 700 Hz / 6.0 dB
     *   over a shell whose running processor is CUSTOM at 700 Hz / 6.0 dB; recomputes and asserts the structural
     *   crossfeedVoicing and version are unchanged; replaces the running processor with CUSTOM at 1450 Hz / 8.5 dB,
     *   recomputes and asserts the structural truth now holds preset CUSTOM and voicing 1450 Hz / 8.5 dB and
     *   the version advanced; then switches the running processor to MEDIUM and asserts the structural truth
     *   holds MEDIUM with Natural's numbers (700 Hz / 6.0 dB).
     *
     * TA2 (user-observable): After Apply Now rebuilds the filter at new Custom numbers, the card's Crossfeed row
     *   names those numbers, and after choosing a named preset it names the preset.
     *
     * TA3 (semantics): Preserves that StructuralTruth.crossfeedVoicing (the card label's source) is written by
     *   the live-truth hop from the processor's resolved voicing, and not rewritten when nothing changed.
     */
    @Test
    fun `the live hop writes the new voicing into the structural truth only when it changed`() {
        val ctm = ClassificationTruthManager(EngineDiagnosticsPublisher(), DspChainManagerShell.allocate().also {
            it.activeCrossfeedProcessor = CrossfeedProcessor(48_000, CrossfeedPreset.CUSTOM, CrossfeedVoicing.of(700, 60))
        }.also { shell = it })
        ctm.setActiveClassificationInput(snapshot(CrossfeedPreset.CUSTOM, CrossfeedVoicing.of(700, 60)))

        ctm.recomputeLiveFidelity()
        assertEquals(CrossfeedVoicing.of(700, 60), ctm.activeClassificationInput!!.structural.crossfeedVoicing)
        assertEquals("nothing changed, nothing republished", 1L, ctm.activeClassificationInput!!.version)

        shell.activeCrossfeedProcessor = CrossfeedProcessor(48_000, CrossfeedPreset.CUSTOM, CrossfeedVoicing.of(1450, 85))
        ctm.recomputeLiveFidelity()
        val moved = ctm.activeClassificationInput!!
        assertEquals(CrossfeedPreset.CUSTOM, moved.structural.crossfeedPreset)
        assertEquals(CrossfeedVoicing.of(1450, 85), moved.structural.crossfeedVoicing)
        assertTrue("republished", moved.version > 1L)

        shell.activeCrossfeedProcessor = CrossfeedProcessor(48_000, CrossfeedPreset.MEDIUM, CrossfeedVoicing.of(1450, 85))
        ctm.recomputeLiveFidelity()
        assertNotNull(ctm.activeClassificationInput)
        assertEquals(CrossfeedPreset.MEDIUM, ctm.activeClassificationInput!!.structural.crossfeedPreset)
        assertEquals(CrossfeedVoicing.of(700, 60), ctm.activeClassificationInput!!.structural.crossfeedVoicing)
    }

    private lateinit var shell: DspChainManager
}
