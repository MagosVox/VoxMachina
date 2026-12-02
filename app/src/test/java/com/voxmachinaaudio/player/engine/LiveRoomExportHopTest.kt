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

import com.voxmachinaaudio.player.engine.dsp.DspChainManagerShell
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
import com.voxmachinaaudio.player.audio.diagnostics.RenderFidelity
import com.voxmachinaaudio.player.audio.diagnostics.RenderTruth
import com.voxmachinaaudio.player.audio.diagnostics.StructuralTruth
import com.voxmachinaaudio.player.audio.source.PipelineDomain
import com.voxmachinaaudio.player.audio.transform.ResamplerFilterMode
import com.voxmachinaaudio.player.common.FidelityPolicy
import com.voxmachinaaudio.player.engine.dsp.ConvolverIr
import com.voxmachinaaudio.player.engine.dsp.ConvolverNativeOps
import com.voxmachinaaudio.player.engine.dsp.ConvolverProcessor
import com.voxmachinaaudio.player.engine.dsp.DspChainManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import sun.misc.Unsafe
import java.lang.reflect.Field

/**
 * Rite of the Stated Room G3, cure round T1 (Logis P0-1, Scrutator P1-2): THE LIVE-EXPORT HOP. The real [ClassificationTruthManager.recomputeLiveFidelity]
 * runs over a real [DspChainManager] shell holding a real [ConvolverProcessor] (fake native seam) and publishes through a real [EngineDiagnosticsPublisher]
 * seeded with a PCM render, so the room keys of the EXPORT (`render.convolver*`) are asserted after the manager's own hop, not after a hand-made
 * `updateRenderFidelity` call.
 *
 * Declared fake (as WideSwapConformProductionPathTest does): the DspChainManager constructor loads the native transport library, which a JVM test cannot;
 * a bare Unsafe shell has no EQ, crossfeed, auditory or tempered stage, and a convolver only where this test installs one.
 *
 * Hand figures (block 1,024, fft_size = max(2 x 1,024, 1,024) = 2,048, seg_len = 2,048 - 1,024 = 1,024, partitions = taps / 1,024 exactly):
 *   room A: 2,048 taps -> 2 partitions; +3.0 dB; fraction 0.125 x the processor's 48,000 Hz = 6,000 Hz.
 *   room B: 131,072 taps -> 128 partitions (131,072 / 1,024); +9.0 dB; fraction 0.25 x 48,000 = 12,000 Hz.
 * The IRs carry SENTINEL figures (peakGainDb 123, peakGainHz 777) the processor must not read; both are fitted to 48,000 Hz, the processor's rate.
 */
class LiveRoomExportHopTest {

    /** Native seam whose figures follow the TAPS of the kernel a handle was created with (so a NEW processor over room A reads A's figures again). */
    private class TapsOps : ConvolverNativeOps {
        private var counter = 0L
        private val tapsOf = HashMap<Long, Int>()
        override fun create(sampleRateHz: Int, channelCount: Int, blockSize: Int, irData: FloatArray, irTaps: Int, irChannels: Int): Long {
            val h = ++counter
            tapsOf[h] = irTaps
            return h
        }
        override fun destroy(handle: Long) {}
        override fun process(handle: Long, buffer: FloatArray, frames: Int) {}
        override fun reset(handle: Long) {}
        override fun partitionCount(handle: Long) = tapsOf.getValue(handle) / 1024
        override fun peakIrGainDb(handle: Long) = if (tapsOf.getValue(handle) == 2_048) 3f else 9f
        override fun peakIrFrequencyFraction(handle: Long) = if (tapsOf.getValue(handle) == 2_048) 0.125f else 0.25f
        override fun warmFromHistory(handle: Long, interleaved: FloatArray, frames: Int, maxUnits: Int) = 0
    }

    private val unsafe: Unsafe by lazy {
        val f: Field = Unsafe::class.java.getDeclaredField("theUnsafe")
        f.isAccessible = true
        f.get(null) as Unsafe
    }

    private fun ir(name: String, taps: Int) = ConvolverIr(
        samples = FloatArray(taps) { 0.1f }, taps = taps, channels = 1, originalRateHz = 48_000, finalRateHz = 48_000,
        peakGainDb = 123f, displayName = name, sourceUri = null, rawSamples = FloatArray(taps) { 0.1f }, spectrumDb = null, peakGainHz = 777f,
    )

    private fun setField(m: DspChainManager, name: String, value: Any?) {
        DspChainManager::class.java.getDeclaredField(name).also { it.isAccessible = true }.set(m, value)
    }

    private fun seedSnapshot() = ClassificationInputSnapshot(
        structural = StructuralTruth(
            outputSampleRateHz = 48_000, outputBitDepth = 24, outputChannelCount = 2, payloadFormat = PayloadFormat.S24_3LE,
            pipelineDomain = PipelineDomain.FLOAT32, sourceSampleRateHz = 48_000, channelTransforms = emptyList(),
            resamplerMode = null, resampleRatio = null, fidelityPolicy = FidelityPolicy.WIDE, dsdTransportOverride = DsdTransportOverride.DEFAULT,
            dvcEnabled = false,
            dspChain = listOf(DspStage.SOURCE_DECODE, DspStage.HEADROOM_APPLIER, DspStage.PCM_PACKER_S32_LE),
        ),
        dynamic = DynamicTruthSnapshot(
            eq = EqDynamicState(masterEnabled = false), convolver = ConvolverDynamicState(masterEnabled = false),
            dvc = DvcDynamicState(gainDb = 0f), channelBalance = ChannelBalanceDynamicState(leftDb = 0f, rightDb = 0f),
            ironFurnace = IronFurnaceDynamicState(filterMode = ResamplerFilterMode.MATHEMATICAL),
        ),
        version = 1L,
    )

    private fun pcm(p: EngineDiagnosticsPublisher) = p.diagnostics.value.render as RenderTruth.PcmRender

    private fun assertRoom(p: EngineDiagnosticsPublisher, taps: Int, partitions: Int, db: Float, hz: Float, step: String) {
        val r = pcm(p)
        assertTrue("$step: convolverActive", r.convolverActive)
        assertEquals("$step: taps", taps, r.convolverIrTaps)
        assertEquals("$step: partitions", partitions, r.convolverPartitions)
        assertEquals("$step: peak dB", db, r.convolverPeakGainDb)
        assertEquals("$step: peak Hz", hz, r.convolverPeakGainHz)
    }

    private fun assertNoRoom(p: EngineDiagnosticsPublisher, step: String) {
        val r = pcm(p)
        assertFalse("$step: convolverActive", r.convolverActive)
        assertNull("$step: taps", r.convolverIrTaps)
        assertNull("$step: partitions", r.convolverPartitions)
        assertNull("$step: peak dB", r.convolverPeakGainDb)
        assertNull("$step: peak Hz", r.convolverPeakGainHz)
    }

    // TA1: Drives the REAL ClassificationTruthManager.recomputeLiveFidelity (no arguments, as every live hot-swap republish calls it) over a bare DspChainManager shell, a real ConvolverProcessor on a fake native seam, and a real
    //   EngineDiagnosticsPublisher seeded with a PCM render (no room). Steps, each followed by one recompute, asserting render.convolverIrTaps / convolverPartitions / convolverPeakGainDb / convolverPeakGainHz / convolverActive:
    //   0. seeded: not active, all null.   1. room A installed (processor over A): active, 2,048 taps, 2 partitions, +3 dB, 6,000 Hz (0.125 x 48,000).
    //   2. FLIP to room B (prepareFlip + commitFlip, the committed snapshot runs ahead of promotion): 131,072 taps, 128 partitions, +9 dB, 12,000 Hz, active; no field is A's.
    //   3. OFF (activeConvolverProcessor null, B merely loaded in loadedConvolverIr): not active, every room field null.   4. ON again (a NEW processor over A): 2,048 / 2 / +3 dB / 6,000 Hz, active.
    // TA2: the dossier a listener exports after enabling, flipping, disabling and re-enabling the room states the room that is playing at each moment, never a stale or half-updated one.
    // TA3: SR-I9 through the production hop (the export's room keys follow the manager, not a hand call to the setter); cure C5 (the convolver argument is required). MUTATION: ClassificationTruthManager.recomputeLiveFidelity stops passing
    //   newInput.dynamic.convolver (passes null, a stale cached convolver, or the old single-argument call) -> step 1's convolverActive is false / its taps are null -> the step 1 assertions fail (and under C5's null-means-no-room every
    //   later step fails too). Checked by reasoning: with null the publisher writes convolverActive=false and all room keys null, which contradicts step 1's 2,048 / 2 / 3 / 6,000.
    @Test
    fun `the live republish carries the room through enable, flip, off and on to the export`() {
        val publisher = EngineDiagnosticsPublisher()
        publisher.setStaticTier(
            null,
            RenderTruth.PcmRender(
                outputSampleRateHz = 48_000, outputBitDepth = 24, outputChannelCount = 2, payloadFormat = PayloadFormat.S24_3LE,
                resamplerMode = null, resampleRatio = null, channelTransforms = emptyList(), headroomDb = null,
                fidelity = RenderFidelity.LOSSLESS_PROCESSING,
            ),
            null, null, null,
        )
        val shell = DspChainManagerShell.allocate()
        val ctm = ClassificationTruthManager(publisher, shell)
        ctm.setActiveClassificationInput(seedSnapshot())
        assertNoRoom(publisher, "0 seeded")

        val a = ir("A", 2_048)
        val b = ir("B", 131_072)
        val ops = TapsOps()

        val proc = ConvolverProcessor(48_000, 2, 1024, a, ops)
        setField(shell, "activeConvolverProcessor", proc)
        setField(shell, "loadedConvolverIr", a)
        ctm.recomputeLiveFidelity()
        assertRoom(publisher, 2_048, 2, 3f, 6_000f, "1 room A")
        assertEquals("A", pcm(publisher).convolverIrName)

        setField(shell, "loadedConvolverIr", b)
        assertTrue(proc.commitFlip(proc.prepareFlip(b)!!))
        ctm.recomputeLiveFidelity()
        assertRoom(publisher, 131_072, 128, 9f, 12_000f, "2 flip to B")
        assertEquals("B", pcm(publisher).convolverIrName)

        setField(shell, "activeConvolverProcessor", null)
        ctm.recomputeLiveFidelity()
        assertNoRoom(publisher, "3 off (B merely loaded)")
        assertNull(pcm(publisher).convolverIrName)

        val again = ConvolverProcessor(48_000, 2, 1024, a, ops)
        setField(shell, "activeConvolverProcessor", again)
        setField(shell, "loadedConvolverIr", a)
        ctm.recomputeLiveFidelity()
        assertRoom(publisher, 2_048, 2, 3f, 6_000f, "4 on again")
        assertEquals("A", pcm(publisher).convolverIrName)
    }
}
