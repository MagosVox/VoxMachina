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

package com.voxmachinaaudio.player.ui.viewmodel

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
import com.voxmachinaaudio.player.engine.ClassificationTruthManager
import com.voxmachinaaudio.player.engine.PlaybackEngine
import com.voxmachinaaudio.player.engine.dsp.CrossfeedPreset
import com.voxmachinaaudio.player.engine.dsp.CrossfeedVoicing
import com.voxmachinaaudio.player.engine.dsp.DspChainManagerShell
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import sun.misc.Unsafe

/**
 * The view model's projection of the crossfeed card label from the structural truth, run through the real
 * (private) [PlaybackViewModel.observeEngineDiagnostics] collector: a real view model, a bare engine whose
 * only live parts are the real ClassificationTruthManager and a diagnostics publisher (the
 * PlaybackViewModelHeldRoomSeedTest idiom, Dispatchers.Main a test dispatcher).
 */
@OptIn(ExperimentalCoroutinesApi::class)
class PlaybackViewModelCrossfeedCardLabelTest {

    private val scheduler = TestCoroutineScheduler()
    private val dispatcher = StandardTestDispatcher(scheduler)

    @Before fun setUp() { Dispatchers.setMain(dispatcher) }
    @After fun tearDown() { Dispatchers.resetMain() }

    private val unsafe: Unsafe by lazy { Unsafe::class.java.getDeclaredField("theUnsafe").also { it.isAccessible = true }.get(null) as Unsafe }

    private val chain = listOf(DspStage.SOURCE_DECODE, DspStage.CROSSFEED, DspStage.PCM_PACKER_S32_LE)

    private fun snapshot(preset: CrossfeedPreset?, voicing: CrossfeedVoicing?, dspChain: List<DspStage> = chain) = ClassificationInputSnapshot(
        structural = StructuralTruth(
            outputSampleRateHz = 48_000, outputBitDepth = 24, outputChannelCount = 2, payloadFormat = PayloadFormat.S24_3LE,
            pipelineDomain = PipelineDomain.FLOAT32, sourceSampleRateHz = 48_000, channelTransforms = emptyList(),
            resamplerMode = null, resampleRatio = null, fidelityPolicy = FidelityPolicy.WIDE, dsdTransportOverride = DsdTransportOverride.DEFAULT,
            dvcEnabled = false, dspChain = dspChain, crossfeedPreset = preset, crossfeedVoicing = voicing,
        ),
        dynamic = DynamicTruthSnapshot(
            eq = EqDynamicState(masterEnabled = false), convolver = ConvolverDynamicState(masterEnabled = false),
            dvc = DvcDynamicState(gainDb = 0f), channelBalance = ChannelBalanceDynamicState(leftDb = 0f, rightDb = 0f),
            ironFurnace = IronFurnaceDynamicState(filterMode = ResamplerFilterMode.MATHEMATICAL),
        ),
        version = 1L,
    )

    /** A view model observing a bare engine; returns it with the manager the test publishes snapshots through. */
    private fun observing(): Pair<PlaybackViewModel, ClassificationTruthManager> {
        val publisher = EngineDiagnosticsPublisher()
        val ctm = ClassificationTruthManager(publisher, DspChainManagerShell.allocate())
        val eng = unsafe.allocateInstance(PlaybackEngine::class.java) as PlaybackEngine
        PlaybackEngine::class.java.getDeclaredField("classificationTruthManager").also { it.isAccessible = true }.set(eng, ctm)
        PlaybackEngine::class.java.getDeclaredField("playbackDiagnostics").also { it.isAccessible = true }.set(eng, publisher.diagnostics)
        val vm = PlaybackViewModel()
        PlaybackViewModel::class.java.getDeclaredMethod("observeEngineDiagnostics", PlaybackEngine::class.java)
            .also { it.isAccessible = true }.invoke(vm, eng)
        return vm to ctm
    }

    /**
     * TA1 (what tested): Runs the real observeEngineDiagnostics collector of a real PlaybackViewModel over a
     *   bare engine and publishes structural truths through the real ClassificationTruthManager: LOW, MEDIUM and
     *   HIGH (each with their own voicing) and asserts pipelineCardRowsState.crossfeedPresetLabel reads "Subtle",
     *   "Natural", "Strong"; CUSTOM at 1250 Hz / 7.5 dB and at Natural's own 700 Hz / 6.0 dB reads
     *   "Custom, 1250 Hz, 7.5 dB" and "Custom, 700 Hz, 6.0 dB"; a truth with a preset but no voicing, and one with
     *   neither, reads null; and that crossfeedActive follows CROSSFEED's presence in the chain, not the label.
     *
     * TA2 (user-observable): The pipeline card's Crossfeed row on a USB session names the preset chosen, or Custom
     *   with the two numbers running.
     *
     * TA3 (semantics): Preserves the projection of the card label from StructuralTruth.crossfeedPreset and
     *   crossfeedVoicing through the engine lane's crossfeedLabel, null unless both are present.
     */
    @Test
    fun `the card label is projected from the structural truth`() = runTest(dispatcher) {
        val (vm, ctm) = observing()
        advanceUntilIdle()
        val cases = listOf(
            Triple(CrossfeedPreset.LOW, CrossfeedPreset.LOW.voicing!!, "Subtle"),
            Triple(CrossfeedPreset.MEDIUM, CrossfeedPreset.MEDIUM.voicing!!, "Natural"),
            Triple(CrossfeedPreset.HIGH, CrossfeedPreset.HIGH.voicing!!, "Strong"),
            Triple(CrossfeedPreset.CUSTOM, CrossfeedVoicing.of(1250, 75), "Custom, 1250 Hz, 7.5 dB"),
            Triple(CrossfeedPreset.CUSTOM, CrossfeedVoicing.of(700, 60), "Custom, 700 Hz, 6.0 dB"),
        )
        for ((preset, voicing, expected) in cases) {
            ctm.setActiveClassificationInput(snapshot(preset, voicing))
            advanceUntilIdle()
            assertEquals("$preset $voicing", expected, vm.pipelineCardRowsState.value.crossfeedPresetLabel)
            assertEquals(true, vm.pipelineCardRowsState.value.crossfeedActive)
        }
        ctm.setActiveClassificationInput(snapshot(CrossfeedPreset.MEDIUM, null))
        advanceUntilIdle()
        assertNull("a preset with no voicing", vm.pipelineCardRowsState.value.crossfeedPresetLabel)
        ctm.setActiveClassificationInput(snapshot(null, null, dspChain = listOf(DspStage.SOURCE_DECODE)))
        advanceUntilIdle()
        assertNull("neither", vm.pipelineCardRowsState.value.crossfeedPresetLabel)
        assertEquals(false, vm.pipelineCardRowsState.value.crossfeedActive)
    }
}
