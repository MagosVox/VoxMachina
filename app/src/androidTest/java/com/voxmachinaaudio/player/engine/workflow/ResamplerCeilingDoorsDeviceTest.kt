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

package com.voxmachinaaudio.player.engine.workflow

import androidx.test.ext.junit.runners.AndroidJUnit4
import com.voxmachinaaudio.player.audio.NativeResamplerBridge
import com.voxmachinaaudio.player.audio.PcmFloatSource
import com.voxmachinaaudio.player.audio.decode.FlacNativeBridge
import com.voxmachinaaudio.player.audio.source.SourceFormat
import com.voxmachinaaudio.player.audio.transform.ResamplerFilterMode
import com.voxmachinaaudio.player.audio.transform.TransformationFactory
import com.voxmachinaaudio.player.engine.ErrorCode
import com.voxmachinaaudio.player.engine.policy.AdmissionReason
import com.voxmachinaaudio.player.engine.policy.SourceAdmissionPolicy
import com.voxmachinaaudio.player.engine.policy.SourceAdmissionResult
import com.voxmachinaaudio.player.engine.session.SessionCreationDispatcher
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Rite of the Even Interval, on a device with the REAL native `describe`: the orchestrator door (`OneFilePlaybackOrchestrator.probe`) and the
 * construction arm ([TransformationFactory]) evaluate the memory ceiling FIT-FIRST (Even Interval G2): the PREFERRED mode is asked, and a pair that
 * fits only MATHEMATICAL is ADMITTED under it (the wrapper then confesses the fall-back); a track is refused only when NO mode fits. The JVM twin
 * (`ResamplerCeilingDoorsTest`) drives the same behaviour with the predicate injected; this class is the witness that the real answer agrees.
 *
 * Fixture (Magos Juris counterexample 3): 2,000,003 Hz -> 96,000 Hz at STEREO: MATHEMATICAL working set 24.8 MB (builds), BRICKWALL
 * 37.7 MB (over the 32 MB ceiling).
 *
 * Every test carries TA1 (the mechanical assertion), TA2 (what a listener loses), TA3 (the invariant it binds).
 */
@RunWith(AndroidJUnit4::class)
class ResamplerCeilingDoorsDeviceTest {

    private companion object {
        const val SRC = 2_000_003
        const val OUT = 96_000
    }

    @Before
    fun requireNative() {
        assumeTrue("native transport library unavailable on this ABI", FlacNativeBridge.isAvailable())
    }

    private class Resolver(private val format: SourceFormat) : PlaybackSourceResolver {
        override fun probeFormat(uriString: String, displayName: String): SourceFormat = format
        override fun probeMimeType(uriString: String, requestMimeType: String?): String? = "audio/flac"
        override fun createBufferedFlacPipeline(uriString: String, displayName: String, producerPriority: Int?) =
            throw UnsupportedOperationException()
        override fun createBufferedFfmpegPipeline(uriString: String, displayName: String, producerPriority: Int?) =
            throw UnsupportedOperationException()
        override fun buildFlacSourceMetadata(
            sampleRateHz: Int, channelCount: Int, bitDepth: Int, durationMs: Long?,
            replayGain: com.voxmachinaaudio.player.audio.diagnostics.ReplayGainTags?,
        ): com.voxmachinaaudio.player.audio.diagnostics.SourceMetadata = throw UnsupportedOperationException()
        override fun buildFfmpegSourceMetadata(
            ffmpegSource: com.voxmachinaaudio.player.audio.decode.FfmpegPcmSource, durationMs: Long?,
        ): com.voxmachinaaudio.player.audio.diagnostics.SourceMetadata = throw UnsupportedOperationException()
    }

    private fun probe(filterMode: ResamplerFilterMode?): ProbeOutcome {
        val orch = OneFilePlaybackOrchestrator(Resolver(SourceFormat(SRC, 2, 24)))
        orch.selectSource(OneFilePlaybackRequest(uriString = "content://test/big.flac", displayName = "big.flac"))
        return if (filterMode == null) orch.probe(OUT, 2) else orch.probe(OUT, 2, filterMode = filterMode)
    }

    // TA1: FIT-FIRST on the real describe (flipped from "refused typed under BRICKWALL"): the orchestrator's probe of the out-of-S pair under a BRICKWALL preference is Ready (the pair fits MATHEMATICAL: 24.8 MB; BRICKWALL needs 37.7 MB over the
    //      32 MB ceiling), exactly as under MATHEMATICAL and under the default: a stored BRICKWALL does not make the track unplayable; the track is built under MATHEMATICAL and the divergence is published (the wrapper's onModeFallback).
    // TA2: a BRICKWALL listener plays a rare 2 MHz track under the filter that fits, and is told, instead of being refused.
    // TA3: F-RS-G; fit-first admission (campaign section 2.3); P1-3 (the probe is evaluated under the preferred mode, falling back).
    @Test
    fun theOrchestratorProbe_admitsTheOutOfSPairUnderBrickwallByFallingBackToMathematical() {
        assertEquals("fit-first: BRICKWALL falls back to MATHEMATICAL and is admitted", ProbeOutcome.Ready, probe(ResamplerFilterMode.BRICKWALL))
        assertEquals("positive control: MATHEMATICAL admits the pair", ProbeOutcome.Ready, probe(ResamplerFilterMode.MATHEMATICAL))
        assertEquals("the default (MATHEMATICAL) mode", ProbeOutcome.Ready, probe(null))
    }

    // TA1: the construction arm (real describe): admission under a BRICKWALL preference is RequiresTransformation whose plan names MATHEMATICAL (the mode it will be built under); the same under MATHEMATICAL. REFUSED ONLY WHEN NO MODE FITS:
    //      at 16 channels the pair's MATHEMATICAL working set itself passes the ceiling (42.0 MB; BRICKWALL 70.7 MB; the minimum-phase modes are over at any count), so evaluate is Rejected with the typed refusal (RESAMPLER_MEMORY_CEILING, both rates named) and the factory throws that very object (E23 "Track skipped ...").
    // TA2: only a conversion nothing can hold is skipped, with the sentence.
    // TA3: SourceAdmissionPolicy fit-first; TransformationFactory construction arm; ResamplerDescription.exceedsCeiling.
    @Test
    fun theConstructionArm_admitsUnderMathematical_andRefusesTypedOnlyWhenNoModeFits() {
        val format = SourceFormat(SRC, 2, 24)
        val brick = SourceAdmissionPolicy.evaluate(format, OUT, 2, ResamplerFilterMode.BRICKWALL)
        assertTrue(brick.toString(), brick is SourceAdmissionResult.RequiresTransformation)
        assertEquals(ResamplerFilterMode.MATHEMATICAL, (brick as SourceAdmissionResult.RequiresTransformation).resamplePlan!!.filterMode)
        val ok = SourceAdmissionPolicy.evaluate(format, OUT, 2, ResamplerFilterMode.MATHEMATICAL)
        assertTrue(ok.toString(), ok is SourceAdmissionResult.RequiresTransformation)

        val wide = SourceAdmissionPolicy.evaluate(SourceFormat(SRC, 16, 24), OUT, 16, ResamplerFilterMode.BRICKWALL)
        assertTrue("nothing fits the 16-channel pair: $wide", wide is SourceAdmissionResult.Rejected)
        val upstream = object : PcmFloatSource {
            override val sampleRateHz = SRC
            override val channelCount = 16
            override val sourceBitDepth = 24
            override val isExhausted = false
            override fun readInterleaved(target: FloatArray, requestedFrames: Int) = 0
            override fun close() = Unit
        }
        val refusal = (wide as SourceAdmissionResult.Rejected).resamplerRefusal
        assertNotNull(refusal)
        assertEquals(AdmissionReason.RESAMPLER_MEMORY_CEILING, refusal!!.reason)
        assertTrue(refusal.message, refusal.message!!.contains("2000003 Hz") && refusal.message!!.contains("96000 Hz"))
        val thrown = runCatching { TransformationFactory.applyIfNeeded(upstream, wide) }.exceptionOrNull()
        assertSame(refusal, thrown)
        val error = SessionCreationDispatcher.humanizeSessionError(thrown as Exception)
        assertEquals(ErrorCode.SKIP_UNSUPPORTED, error.code)
        assertTrue(error.summary, error.summary.startsWith("Track skipped"))
    }

    // TA1: ResamplerDescription.exceedsCeiling() is the one rule (status 2, or a working set over the ceiling; the working set is already AT the channel count, nothing is added per channel): on the real native, 8 channels in mode BRICKWALL (3)
    //      at 8,000 -> 705,600 Hz is ADMITTED, and the 2,000,003 -> 96,000 pair at 16 channels exceeds the ceiling under mode 0 (42.0 MB against 33.55 MB; at 8 channels it is 32.9 MB and fits) (the test above relies on it).
    // TA2: a surround track at a high rate is not refused by an arithmetic that added a per-channel cost the native had already counted.
    // TA3: ResamplerDescription.exceedsCeiling (both bridges' predicates).
    @Test
    fun exceedsCeiling_countsTheChannelsOnce() {
        val admitted = NativeResamplerBridge.describe(8_000, 705_600, ResamplerFilterMode.BRICKWALL.nativeValue, 8)
        assertNotNull(admitted)
        assertTrue("8 ch, mode 3, 8 -> 705.6 kHz must be admitted: status ${admitted!!.status}, ws ${admitted.workingSetBytes}, ceiling ${admitted.ceilingBytes}", !admitted.exceedsCeiling())
        val wideBig = NativeResamplerBridge.describe(SRC, OUT, ResamplerFilterMode.MATHEMATICAL.nativeValue, 16)
        assertNotNull(wideBig)
        assertTrue("the 2,000,003 -> 96,000 pair at 16 channels exceeds the ceiling under mode 0 (42.0 MB against 33.55 MB; at 8 channels it is 32.9 MB and fits)", wideBig!!.exceedsCeiling())
    }
}
