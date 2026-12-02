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

package com.voxmachinaaudio.player.audio.transform

import com.voxmachinaaudio.player.audio.PcmFloatSource
import com.voxmachinaaudio.player.audio.source.SourceFormat
import com.voxmachinaaudio.player.engine.policy.AdmissionReason
import com.voxmachinaaudio.player.engine.policy.SourceAdmissionPolicy
import com.voxmachinaaudio.player.engine.policy.SourceAdmissionResult
import com.voxmachinaaudio.player.engine.policy.TransformationRequirement
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class MultichannelDownmixTest {

    // ---- Fake multichannel source ----

    /**
     * Deterministic fake [PcmFloatSource] that emits predetermined
     * interleaved frames. No mocking framework.
     */
    private class FakeMultichannelSource(
        override val sampleRateHz: Int,
        override val channelCount: Int,
        override val sourceBitDepth: Int,
        private val frames: List<FloatArray>,
    ) : PcmFloatSource {

        private var position = 0
        var closed = false
            private set

        override val isExhausted: Boolean get() = position >= frames.size

        override fun readInterleaved(target: FloatArray, requestedFrames: Int): Int {
            if (position >= frames.size) return 0
            val available = minOf(requestedFrames, frames.size - position)
            var outIdx = 0
            for (f in position until position + available) {
                for (s in frames[f]) {
                    target[outIdx++] = s
                }
            }
            position += available
            return available
        }

        override fun close() {
            closed = true
        }
    }

    // ---- Constructor validation tests ----

    @Test
    fun `constructor rejects mismatched channel count`() {
        val source = FakeMultichannelSource(48000, 3, 32, emptyList())
        try {
            MultichannelToStereoPcmSource(source, ChannelLayout.FIVE_POINT_ONE)
            fail("Should reject channel count mismatch")
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message!!.contains("does not match"))
        }
    }

    @Test
    fun `constructor rejects unsupported layout STEREO`() {
        val source = FakeMultichannelSource(48000, 2, 32, emptyList())
        try {
            MultichannelToStereoPcmSource(source, ChannelLayout.STEREO)
            fail("Should reject STEREO as downmix layout")
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message!!.contains("not supported for downmix"))
        }
    }

    @Test
    fun `constructor rejects unsupported layout MONO`() {
        val source = FakeMultichannelSource(48000, 1, 32, emptyList())
        try {
            MultichannelToStereoPcmSource(source, ChannelLayout.MONO)
            fail("Should reject MONO as downmix layout")
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message!!.contains("not supported for downmix"))
        }
    }

    // ---- 3.0 coefficient law tests ----

    @Test
    fun `three point zero downmix law basic`() {
        // One frame: L=0.3, R=0.2, C=0.4 — values chosen to avoid clipping
        val frame = floatArrayOf(0.3f, 0.2f, 0.4f)
        val source = FakeMultichannelSource(48000, 3, 32, listOf(frame))
        val transform = MultichannelToStereoPcmSource(source, ChannelLayout.THREE_POINT_ZERO)

        assertEquals(2, transform.channelCount)
        assertEquals(48000, transform.sampleRateHz)

        val output = FloatArray(2)
        val read = transform.readInterleaved(output, 1)
        assertEquals(1, read)

        // L_out = L + CENTER_ATTEN * C = 0.3 + 0.7071068 * 0.4
        val expectedL = 0.3f + DownmixCoefficients.CENTER_ATTEN * 0.4f
        // R_out = R + CENTER_ATTEN * C = 0.2 + 0.7071068 * 0.4
        val expectedR = 0.2f + DownmixCoefficients.CENTER_ATTEN * 0.4f

        assertEquals(expectedL, output[0], 1e-6f)
        assertEquals(expectedR, output[1], 1e-6f)
    }

    @Test
    fun `three point zero silence produces silence`() {
        val frame = floatArrayOf(0.0f, 0.0f, 0.0f)
        val source = FakeMultichannelSource(48000, 3, 32, listOf(frame))
        val transform = MultichannelToStereoPcmSource(source, ChannelLayout.THREE_POINT_ZERO)

        val output = FloatArray(2)
        val read = transform.readInterleaved(output, 1)
        assertEquals(1, read)
        assertEquals(0.0f, output[0], 0.0f)
        assertEquals(0.0f, output[1], 0.0f)
    }

    @Test
    fun `three point zero center only produces equal L R`() {
        // L=0, R=0, C=1.0
        val frame = floatArrayOf(0.0f, 0.0f, 1.0f)
        val source = FakeMultichannelSource(48000, 3, 32, listOf(frame))
        val transform = MultichannelToStereoPcmSource(source, ChannelLayout.THREE_POINT_ZERO)

        val output = FloatArray(2)
        transform.readInterleaved(output, 1)

        assertEquals(DownmixCoefficients.CENTER_ATTEN, output[0], 1e-6f)
        assertEquals(DownmixCoefficients.CENTER_ATTEN, output[1], 1e-6f)
    }

    // ---- 5.1 coefficient law tests ----

    @Test
    fun `five point one downmix law basic`() {
        // L=0.5, R=0.3, C=0.4, LFE=0.9, LS=0.2, RS=0.1
        val frame = floatArrayOf(0.5f, 0.3f, 0.4f, 0.9f, 0.2f, 0.1f)
        val source = FakeMultichannelSource(48000, 6, 32, listOf(frame))
        val transform = MultichannelToStereoPcmSource(source, ChannelLayout.FIVE_POINT_ONE)

        val output = FloatArray(2)
        val read = transform.readInterleaved(output, 1)
        assertEquals(1, read)

        // L_out = L + CENTER_ATTEN * C + SURROUND_ATTEN * LS
        val expectedL = 0.5f + DownmixCoefficients.CENTER_ATTEN * 0.4f +
                DownmixCoefficients.SURROUND_ATTEN * 0.2f
        // R_out = R + CENTER_ATTEN * C + SURROUND_ATTEN * RS
        val expectedR = 0.3f + DownmixCoefficients.CENTER_ATTEN * 0.4f +
                DownmixCoefficients.SURROUND_ATTEN * 0.1f

        assertEquals(expectedL, output[0], 1e-6f)
        assertEquals(expectedR, output[1], 1e-6f)
    }

    @Test
    fun `five point one LFE is dropped`() {
        // Only LFE has a value, all others zero
        val frame = floatArrayOf(0.0f, 0.0f, 0.0f, 1.0f, 0.0f, 0.0f)
        val source = FakeMultichannelSource(48000, 6, 32, listOf(frame))
        val transform = MultichannelToStereoPcmSource(source, ChannelLayout.FIVE_POINT_ONE)

        val output = FloatArray(2)
        transform.readInterleaved(output, 1)

        // LFE explicitly dropped — output should be silence
        assertEquals(0.0f, output[0], 0.0f)
        assertEquals(0.0f, output[1], 0.0f)
    }

    @Test
    fun `five point one surround only goes to correct channel`() {
        // LS=1.0, RS=0.0 — only left surround active
        val frame = floatArrayOf(0.0f, 0.0f, 0.0f, 0.0f, 1.0f, 0.0f)
        val source = FakeMultichannelSource(48000, 6, 32, listOf(frame))
        val transform = MultichannelToStereoPcmSource(source, ChannelLayout.FIVE_POINT_ONE)

        val output = FloatArray(2)
        transform.readInterleaved(output, 1)

        // LS contributes to L_out only
        assertEquals(DownmixCoefficients.SURROUND_ATTEN, output[0], 1e-6f)
        assertEquals(0.0f, output[1], 0.0f)
    }

    // ---- Output shape and properties ----

    @Test
    fun `stereo output shape matches frame count`() {
        val frames = List(10) { floatArrayOf(0.1f, 0.2f, 0.3f) }
        val source = FakeMultichannelSource(48000, 3, 32, frames)
        val transform = MultichannelToStereoPcmSource(source, ChannelLayout.THREE_POINT_ZERO)

        val output = FloatArray(20) // 10 stereo frames
        val read = transform.readInterleaved(output, 10)
        assertEquals(10, read)
    }

    @Test
    fun `sample rate preserved`() {
        val source = FakeMultichannelSource(96000, 3, 32, emptyList())
        val transform = MultichannelToStereoPcmSource(source, ChannelLayout.THREE_POINT_ZERO)
        assertEquals(96000, transform.sampleRateHz)
    }

    @Test
    fun `source bit depth preserved`() {
        val source = FakeMultichannelSource(48000, 3, 16, emptyList())
        val transform = MultichannelToStereoPcmSource(source, ChannelLayout.THREE_POINT_ZERO)
        assertEquals(16, transform.sourceBitDepth)
    }

    // ---- EOS propagation ----

    @Test
    fun `eos propagation exact`() {
        val source = FakeMultichannelSource(48000, 6, 32, emptyList())
        val transform = MultichannelToStereoPcmSource(source, ChannelLayout.FIVE_POINT_ONE)

        val output = FloatArray(2)
        val read = transform.readInterleaved(output, 1)
        assertEquals(0, read)
    }

    @Test
    fun `eos after partial read`() {
        val frames = List(3) { floatArrayOf(0.0f, 0.0f, 0.0f) }
        val source = FakeMultichannelSource(48000, 3, 32, frames)
        val transform = MultichannelToStereoPcmSource(source, ChannelLayout.THREE_POINT_ZERO)

        val output = FloatArray(10)
        assertEquals(3, transform.readInterleaved(output, 5))
        assertEquals(0, transform.readInterleaved(output, 5))
    }

    // ---- Close delegation ----

    @Test
    fun `close delegates to upstream exactly once`() {
        val source = FakeMultichannelSource(48000, 6, 32, emptyList())
        val transform = MultichannelToStereoPcmSource(source, ChannelLayout.FIVE_POINT_ONE)

        transform.close()
        assertTrue(source.closed)
    }

    // ---- Clipping detection ----

    @Test
    fun `clipping detected and output clamped`() {
        // L=1.0, R=1.0, C=1.0 → L_out = 1.0 + 0.707 * 1.0 = 1.707 → clamped to 1.0
        val frame = floatArrayOf(1.0f, 1.0f, 1.0f)
        val source = FakeMultichannelSource(48000, 3, 32, listOf(frame))
        val transform = MultichannelToStereoPcmSource(source, ChannelLayout.THREE_POINT_ZERO)

        val output = FloatArray(2)
        transform.readInterleaved(output, 1)

        assertEquals(1.0f, output[0], 0.0f)
        assertEquals(1.0f, output[1], 0.0f)

        val diag = transform.diagnostics()
        assertTrue("Clipped samples should be > 0", diag.clippedSamples > 0)
    }

    @Test
    fun `negative clipping detected`() {
        // L=-1.0, R=-1.0, C=-1.0 → L_out = -1.0 + 0.707 * -1.0 = -1.707 → clamped to -1.0
        val frame = floatArrayOf(-1.0f, -1.0f, -1.0f)
        val source = FakeMultichannelSource(48000, 3, 32, listOf(frame))
        val transform = MultichannelToStereoPcmSource(source, ChannelLayout.THREE_POINT_ZERO)

        val output = FloatArray(2)
        transform.readInterleaved(output, 1)

        assertEquals(-1.0f, output[0], 0.0f)
        assertEquals(-1.0f, output[1], 0.0f)

        assertTrue(transform.diagnostics().clippedSamples > 0)
    }

    // ---- clampToUnity = false (the modulated session family: nothing clamps before the unit) ----

    /**
     * TA1 (what tested): With `clampToUnity = false` a 5.1 frame whose five mixed channels are 0.9 leaves
     *   the stage at exactly `0.9 + CENTER_ATTEN x 0.9 + SURROUND_ATTEN x 0.9` (about 2.1728, evaluated in
     *   the stage's own float order) on both channels, its negative twin at the negated value, a 3.0 frame
     *   of 1.0s at `1.0 + CENTER_ATTEN` (about 1.7071), and `diagnostics().clippedSamples` stays 0 in all
     *   three cases (this stage clamps nothing); the same frames through the DEFAULT construction and
     *   through an explicit `clampToUnity = true` come out at exactly +-1.0 and count the clamps.
     * TA2 (user-observable): A surround recording whose downmix sum exceeds full scale reaches the DSD
     *   modulator whole, where the clamp is counted in the diagnostics, instead of being clamped
     *   silently one stage earlier; every other consumer keeps the clamp.
     * TA3 (semantics): Seat E P0 F2 (a clamp before the unit makes the unit's clip count understate);
     *   the default stays true (the existing pins above and `TransformationFactory.applyTransformations`).
     */
    @Test
    fun `clampToUnity false leaves the downmix sum unclamped and the default still clamps`() {
        val c = DownmixCoefficients.CENTER_ATTEN
        val s = DownmixCoefficients.SURROUND_ATTEN
        val loud = floatArrayOf(0.9f, 0.9f, 0.9f, 0.0f, 0.9f, 0.9f)
        val quiet = FloatArray(6) { -loud[it] }
        val three = floatArrayOf(1.0f, 1.0f, 1.0f)
        fun run(layout: ChannelLayout, frame: FloatArray, clamp: Boolean?): Pair<FloatArray, Long> {
            val source = FakeMultichannelSource(48000, frame.size, 32, listOf(frame))
            val transform = if (clamp == null) MultichannelToStereoPcmSource(source, layout)
            else MultichannelToStereoPcmSource(source, layout, clampToUnity = clamp)
            val out = FloatArray(2)
            transform.readInterleaved(out, 1)
            return out to transform.diagnostics().clippedSamples
        }
        val expectedLoud = 0.9f + c * 0.9f + s * 0.9f
        val (up, upClips) = run(ChannelLayout.FIVE_POINT_ONE, loud, false)
        assertEquals(expectedLoud, up[0], 0.0f)
        assertEquals(expectedLoud, up[1], 0.0f)
        assertTrue(up[0] > 2.0f)
        assertEquals(0L, upClips)
        val (down, downClips) = run(ChannelLayout.FIVE_POINT_ONE, quiet, false)
        assertEquals(-expectedLoud, down[0], 0.0f)
        assertEquals(0L, downClips)
        val (three3, threeClips) = run(ChannelLayout.THREE_POINT_ZERO, three, false)
        assertEquals(1.0f + c * 1.0f, three3[0], 0.0f)
        assertEquals(0L, threeClips)

        for (clamp in listOf(null, true)) {
            val (clamped, clips) = run(ChannelLayout.FIVE_POINT_ONE, loud, clamp)
            assertEquals("clamp=$clamp", 1.0f, clamped[0], 0.0f)
            assertEquals("clamp=$clamp", 1.0f, clamped[1], 0.0f)
            assertEquals("clamp=$clamp", 2L, clips)
        }
    }

    // ---- Diagnostics ----

    @Test
    fun `diagnostics reports correct layout`() {
        val frames = List(5) { floatArrayOf(0.1f, 0.2f, 0.3f, 0.0f, 0.0f, 0.0f) }
        val source = FakeMultichannelSource(48000, 6, 32, frames)
        val transform = MultichannelToStereoPcmSource(source, ChannelLayout.FIVE_POINT_ONE)

        val output = FloatArray(10)
        transform.readInterleaved(output, 5)

        val diag = transform.diagnostics()
        assertEquals(TransformationRequirement.DOWNMIX_TO_STEREO, diag.transformationType)
        assertEquals(6, diag.upstreamChannelCount)
        assertEquals(2, diag.outputChannelCount)
        assertEquals(ChannelLayout.FIVE_POINT_ONE, diag.resolvedLayout)
        assertEquals(5L, diag.framesRead)
        assertEquals(5L, diag.framesEmitted)
    }

    // ---- ChannelLayout inference ----

    @Test
    fun `channel layout inference for known counts`() {
        assertEquals(ChannelLayout.MONO, ChannelLayout.inferFromChannelCount(1))
        assertEquals(ChannelLayout.STEREO, ChannelLayout.inferFromChannelCount(2))
        assertEquals(ChannelLayout.THREE_POINT_ZERO, ChannelLayout.inferFromChannelCount(3))
        assertEquals(ChannelLayout.FIVE_POINT_ONE, ChannelLayout.inferFromChannelCount(6))
    }

    @Test
    fun `channel layout inference returns null for unknown counts`() {
        assertNull(ChannelLayout.inferFromChannelCount(0))
        assertNull(ChannelLayout.inferFromChannelCount(4))
        assertNull(ChannelLayout.inferFromChannelCount(5))
        assertNull(ChannelLayout.inferFromChannelCount(7))
        assertNull(ChannelLayout.inferFromChannelCount(8))
    }

    // ---- DownmixSupport ----

    @Test
    fun `downmix supported for three point zero and five point one`() {
        assertTrue(DownmixSupport.isDownmixSupported(ChannelLayout.THREE_POINT_ZERO))
        assertTrue(DownmixSupport.isDownmixSupported(ChannelLayout.FIVE_POINT_ONE))
    }

    @Test
    fun `downmix not supported for mono and stereo`() {
        assertTrue(!DownmixSupport.isDownmixSupported(ChannelLayout.MONO))
        assertTrue(!DownmixSupport.isDownmixSupported(ChannelLayout.STEREO))
    }

    // ---- TransformationFactory integration ----

    @Test
    fun `factory applies downmix for supported multichannel`() {
        val source = FakeMultichannelSource(48000, 6, 32,
            listOf(floatArrayOf(0.5f, 0.3f, 0.4f, 0.0f, 0.2f, 0.1f)))
        val result = SourceAdmissionResult.RequiresTransformation(
            requirements = listOf(TransformationRequirement.DOWNMIX_TO_STEREO),
            reasons = listOf(AdmissionReason.MULTICHANNEL_SOURCE),
        )

        val transformed = TransformationFactory.applyIfNeeded(source, result)
        assertEquals(2, transformed.channelCount)
        assertEquals(48000, transformed.sampleRateHz)
    }

    @Test
    fun `factory rejects unknown channel count for downmix`() {
        // 5 channels — no known layout
        val source = FakeMultichannelSource(48000, 5, 32, emptyList())
        val result = SourceAdmissionResult.RequiresTransformation(
            requirements = listOf(TransformationRequirement.DOWNMIX_TO_STEREO),
            reasons = listOf(AdmissionReason.MULTICHANNEL_SOURCE),
        )

        try {
            TransformationFactory.applyIfNeeded(source, result)
            fail("Should reject unknown channel count")
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message!!.contains("No declared channel layout"))
        }
    }

    // ---- Policy integration ----

    @Test
    fun `policy requires downmix for 6ch source`() {
        val format = SourceFormat(48000, 6, 32)
        val result = SourceAdmissionPolicy.evaluate(format, 48000, 2)
        assertTrue(result is SourceAdmissionResult.RequiresTransformation)
        val req = result as SourceAdmissionResult.RequiresTransformation
        assertTrue(TransformationRequirement.DOWNMIX_TO_STEREO in req.requirements)
    }

    @Test
    fun `policy requires downmix for 3ch source`() {
        val format = SourceFormat(48000, 3, 32)
        val result = SourceAdmissionPolicy.evaluate(format, 48000, 2)
        assertTrue(result is SourceAdmissionResult.RequiresTransformation)
        val req = result as SourceAdmissionResult.RequiresTransformation
        assertTrue(TransformationRequirement.DOWNMIX_TO_STEREO in req.requirements)
    }

    @Test
    fun `policy rejects unsupported channel count`() {
        val format = SourceFormat(48000, 5, 32)
        val result = SourceAdmissionPolicy.evaluate(format, 48000, 2)
        assertTrue(result is SourceAdmissionResult.Rejected)
        val rej = result as SourceAdmissionResult.Rejected
        assertTrue(AdmissionReason.UNSUPPORTED_CHANNEL_LAYOUT in rej.reasons)
    }

    @Test
    fun `policy rejects 4ch source`() {
        val format = SourceFormat(48000, 4, 32)
        val result = SourceAdmissionPolicy.evaluate(format, 48000, 2)
        assertTrue(result is SourceAdmissionResult.Rejected)
    }

    @Test
    fun `policy rejects 8ch source`() {
        val format = SourceFormat(48000, 8, 32)
        val result = SourceAdmissionPolicy.evaluate(format, 48000, 2)
        assertTrue(result is SourceAdmissionResult.Rejected)
    }

    // ---- Non-regression ----

    @Test
    fun `stereo still admitted directly`() {
        val format = SourceFormat(48000, 2, 32)
        val result = SourceAdmissionPolicy.evaluate(format, 48000, 2)
        assertTrue(result is SourceAdmissionResult.Admitted)
    }

    @Test
    fun `mono still requires duplication`() {
        val format = SourceFormat(48000, 1, 32)
        val result = SourceAdmissionPolicy.evaluate(format, 48000, 2)
        assertTrue(result is SourceAdmissionResult.RequiresTransformation)
        val req = result as SourceAdmissionResult.RequiresTransformation
        assertTrue(TransformationRequirement.DUPLICATE_MONO_TO_STEREO in req.requirements)
    }

    // ---- Multiple frames ----

    @Test
    fun `multiple frames processed correctly for 5 point 1`() {
        val frames = listOf(
            floatArrayOf(1.0f, 0.0f, 0.0f, 0.0f, 0.0f, 0.0f), // L only
            floatArrayOf(0.0f, 1.0f, 0.0f, 0.0f, 0.0f, 0.0f), // R only
            floatArrayOf(0.0f, 0.0f, 1.0f, 0.0f, 0.0f, 0.0f), // C only
        )
        val source = FakeMultichannelSource(48000, 6, 32, frames)
        val transform = MultichannelToStereoPcmSource(source, ChannelLayout.FIVE_POINT_ONE)

        val output = FloatArray(6) // 3 stereo frames
        val read = transform.readInterleaved(output, 3)
        assertEquals(3, read)

        // Frame 0: L=1.0 → L_out=1.0, R_out=0.0
        assertEquals(1.0f, output[0], 1e-6f)
        assertEquals(0.0f, output[1], 1e-6f)

        // Frame 1: R=1.0 → L_out=0.0, R_out=1.0
        assertEquals(0.0f, output[2], 1e-6f)
        assertEquals(1.0f, output[3], 1e-6f)

        // Frame 2: C=1.0 → L_out=0.707, R_out=0.707
        assertEquals(DownmixCoefficients.CENTER_ATTEN, output[4], 1e-6f)
        assertEquals(DownmixCoefficients.CENTER_ATTEN, output[5], 1e-6f)
    }
}
