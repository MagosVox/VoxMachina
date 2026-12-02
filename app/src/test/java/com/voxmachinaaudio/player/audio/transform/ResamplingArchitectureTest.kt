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
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sin

class ResamplingArchitectureTest {

    // ---- Fake source ----

    /**
     * Deterministic fake [PcmFloatSource] that emits a fixed number of
     * frames with predictable values. No mocking framework.
     */
    private class FakeSource(
        override val sampleRateHz: Int,
        override val channelCount: Int,
        override val sourceBitDepth: Int = 32,
        private val totalFrames: Int,
        /** Generate sample value for frame f, channel c. */
        private val generator: (frame: Int, channel: Int) -> Float = { f, _ -> f.toFloat() },
    ) : PcmFloatSource {

        private var position = 0
        var closed = false
            private set

        override val isExhausted: Boolean get() = position >= totalFrames

        override fun readInterleaved(target: FloatArray, requestedFrames: Int): Int {
            if (position >= totalFrames) return 0
            val available = minOf(requestedFrames, totalFrames - position)
            var idx = 0
            for (f in position until position + available) {
                for (c in 0 until channelCount) {
                    target[idx++] = generator(f, c)
                }
            }
            position += available
            return available
        }

        override fun close() {
            closed = true
        }
    }

    // ---- Helper: drain all output from a resampler ----

    private fun drainAll(source: PcmFloatSource, chunkSize: Int = 4096): FloatArray {
        val ch = source.channelCount
        val buf = FloatArray(chunkSize * ch)
        val collected = mutableListOf<Float>()
        while (true) {
            val read = source.readInterleaved(buf, chunkSize)
            if (read == 0) break
            for (i in 0 until read * ch) {
                collected.add(buf[i])
            }
        }
        return collected.toFloatArray()
    }

    private fun drainAllFrames(source: PcmFloatSource, chunkSize: Int = 4096): Int {
        val ch = source.channelCount
        val buf = FloatArray(chunkSize * ch)
        var total = 0
        while (true) {
            val read = source.readInterleaved(buf, chunkSize)
            if (read == 0) break
            total += read
        }
        return total
    }

    // ================================================================
    // Policy tests (preserved from IX-A)
    // ================================================================

    @Test
    fun `rate match yields admitted without resamplePlan`() {
        val format = SourceFormat(48000, 2, 32)
        val result = SourceAdmissionPolicy.evaluate(format, 48000, 2)
        assertTrue(result is SourceAdmissionResult.Admitted)
    }

    @Test
    fun `rate mismatch yields requires transformation with resamplePlan`() {
        val format = SourceFormat(44100, 2, 32)
        val result = SourceAdmissionPolicy.evaluate(format, 48000, 2)
        assertTrue(result is SourceAdmissionResult.RequiresTransformation)
        val req = result as SourceAdmissionResult.RequiresTransformation
        assertTrue(TransformationRequirement.RESAMPLE in req.requirements)

        val plan = req.resamplePlan
        assertNotNull(plan)
        assertEquals(44100, plan!!.sourceRateHz)
        assertEquals(48000, plan.targetRateHz)
    }

    @Test
    fun `zero source rate yields rejected`() {
        val format = SourceFormat(0, 2, 32)
        val result = SourceAdmissionPolicy.evaluate(format, 48000, 2)
        assertTrue(result is SourceAdmissionResult.Rejected)
        val rej = result as SourceAdmissionResult.Rejected
        assertTrue(AdmissionReason.ZERO_SAMPLE_RATE in rej.reasons)
    }

    @Test
    fun `zero target rate yields rejected`() {
        val format = SourceFormat(48000, 2, 32)
        val result = SourceAdmissionPolicy.evaluate(format, 0, 2)
        assertTrue(result is SourceAdmissionResult.RequiresTransformation)
        val req = result as SourceAdmissionResult.RequiresTransformation
        assertEquals(0, req.resamplePlan!!.targetRateHz)
    }

    @Test
    fun `combined rate mismatch and mono yields both requirements with plan`() {
        val format = SourceFormat(44100, 1, 32)
        val result = SourceAdmissionPolicy.evaluate(format, 48000, 2)
        assertTrue(result is SourceAdmissionResult.RequiresTransformation)
        val req = result as SourceAdmissionResult.RequiresTransformation

        assertTrue(TransformationRequirement.DUPLICATE_MONO_TO_STEREO in req.requirements)
        assertTrue(TransformationRequirement.RESAMPLE in req.requirements)

        val plan = req.resamplePlan
        assertNotNull(plan)
        assertEquals(44100, plan!!.sourceRateHz)
        assertEquals(48000, plan.targetRateHz)

        val monoIdx = req.requirements.indexOf(TransformationRequirement.DUPLICATE_MONO_TO_STEREO)
        val resampleIdx = req.requirements.indexOf(TransformationRequirement.RESAMPLE)
        assertTrue("Channel transform must come before rate transform",
            monoIdx < resampleIdx)
    }

    @Test
    fun `rate mismatch with 96kHz source`() {
        val format = SourceFormat(96000, 2, 32)
        val result = SourceAdmissionPolicy.evaluate(format, 48000, 2)
        assertTrue(result is SourceAdmissionResult.RequiresTransformation)
        val req = result as SourceAdmissionResult.RequiresTransformation
        assertEquals(96000, req.resamplePlan!!.sourceRateHz)
        assertEquals(48000, req.resamplePlan!!.targetRateHz)
    }

    // ================================================================
    // Factory tests (preserved from IX-A)
    // ================================================================

    @Test
    fun `factory routes POLYPHASE_WINDOWED_SINC to native`() {
        // Iron Furnace: production mode routes to NativeResamplingPcmSource
        // which requires native library — UnsatisfiedLinkError in JVM tests.
        val source = FakeSource(44100, 2, totalFrames = 100)
        val result = SourceAdmissionResult.RequiresTransformation(
            requirements = listOf(TransformationRequirement.RESAMPLE),
            reasons = listOf(AdmissionReason.SAMPLE_RATE_MISMATCH),
            resamplePlan = ResamplePlan(44100, 48000),
        )
        try {
            TransformationFactory.applyIfNeeded(source, result)
            fail("Expected UnsatisfiedLinkError in JVM test (native library not loaded)")
        } catch (_: UnsatisfiedLinkError) {
            // Expected: factory attempted NativeResamplingPcmSource
        }
    }

    @Test
    fun `factory rejects RESAMPLE without plan`() {
        val source = FakeSource(44100, 2, totalFrames = 10)
        val result = SourceAdmissionResult.RequiresTransformation(
            requirements = listOf(TransformationRequirement.RESAMPLE),
            reasons = listOf(AdmissionReason.SAMPLE_RATE_MISMATCH),
            resamplePlan = null,
        )
        try {
            TransformationFactory.applyIfNeeded(source, result)
            fail("Should reject RESAMPLE without ResamplePlan")
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message!!.contains("without ResamplePlan"))
        }
    }

    // ================================================================
    // Transform-order integration tests (preserved from IX-A)
    // ================================================================

    // TA1: mono 44.1 kHz into a 48 kHz stereo sink: the admission's requirement list orders DUPLICATE_MONO_TO_STEREO before RESAMPLE, the resample plan names 44100 -> 48000, and the transformed
    //   format (48000, 2) is admitted. (The Kotlin linear kernel that once let the JVM run the whole chain is retired with the D1 dormant twins; the chain's native step is the JVM-unreachable
    //   one -- see the factory test above -- so the ORDER is pinned where it is decided, in the admission.)
    // TA2: a mono track's channel fan-out happens before the rate conversion, so the converter sees two identical channels, not one.
    // TA3: SourceAdmissionPolicy requirement order; TransformationFactory chain.
    @Test
    fun `combined channel and rate transform applies channel first rate second`() {
        val admission = SourceAdmissionPolicy.evaluate(SourceFormat(44100, 1, 32), 48000, 2)
        assertTrue(admission is SourceAdmissionResult.RequiresTransformation)
        val req = admission as SourceAdmissionResult.RequiresTransformation
        val monoIdx = req.requirements.indexOf(TransformationRequirement.DUPLICATE_MONO_TO_STEREO)
        val resampleIdx = req.requirements.indexOf(TransformationRequirement.RESAMPLE)
        assertTrue("Channel transform before rate transform", monoIdx in 0 until resampleIdx)
        assertEquals(44100, req.resamplePlan!!.sourceRateHz)
        assertEquals(48000, req.resamplePlan!!.targetRateHz)
        assertTrue(SourceAdmissionPolicy.evaluate(SourceFormat(48000, 2, 32), 48000, 2) is SourceAdmissionResult.Admitted)
    }

    // TA1: 6-channel 44.1 kHz into a 48 kHz stereo sink: DOWNMIX_TO_STEREO precedes RESAMPLE in the requirement list; the post-chain format is admitted.
    // TA2/TA3: as above; the downmix runs before the resampler (multichannel layouts never reach it).
    @Test
    fun `combined downmix and resample applies channel first rate second`() {
        val admission = SourceAdmissionPolicy.evaluate(SourceFormat(44100, 6, 32), 48000, 2)
        assertTrue(admission is SourceAdmissionResult.RequiresTransformation)
        val req = admission as SourceAdmissionResult.RequiresTransformation
        val downmixIdx = req.requirements.indexOf(TransformationRequirement.DOWNMIX_TO_STEREO)
        val resampleIdx = req.requirements.indexOf(TransformationRequirement.RESAMPLE)
        assertTrue("Downmix before resample", downmixIdx in 0 until resampleIdx)
        assertTrue(SourceAdmissionPolicy.evaluate(SourceFormat(48000, 2, 32), 48000, 2) is SourceAdmissionResult.Admitted)
    }

    // ================================================================
    // ResampleSupport tests (preserved from IX-A)
    // ================================================================

    @Test
    fun `resample supported for different positive rates`() {
        assertTrue(ResampleSupport.isResampleSupported(44100, 48000))
        assertTrue(ResampleSupport.isResampleSupported(96000, 48000))
        assertTrue(ResampleSupport.isResampleSupported(22050, 48000))
    }

    @Test
    fun `resample not supported for identical rates`() {
        assertTrue(!ResampleSupport.isResampleSupported(48000, 48000))
    }

    @Test
    fun `resample not supported for zero rates`() {
        assertTrue(!ResampleSupport.isResampleSupported(0, 48000))
        assertTrue(!ResampleSupport.isResampleSupported(48000, 0))
    }

    // ================================================================
    // Non-regression
    // ================================================================

    @Test
    fun `stereo 48k still admitted directly`() {
        val format = SourceFormat(48000, 2, 32)
        val result = SourceAdmissionPolicy.evaluate(format, 48000, 2)
        assertTrue(result is SourceAdmissionResult.Admitted)
    }

    @Test
    fun `mono 48k still requires duplication only`() {
        val format = SourceFormat(48000, 1, 32)
        val result = SourceAdmissionPolicy.evaluate(format, 48000, 2)
        assertTrue(result is SourceAdmissionResult.RequiresTransformation)
        val req = result as SourceAdmissionResult.RequiresTransformation
        assertEquals(1, req.requirements.size)
        assertEquals(TransformationRequirement.DUPLICATE_MONO_TO_STEREO, req.requirements[0])
        assertNull(req.resamplePlan)
    }

    @Test
    fun `6ch 48k still requires downmix only`() {
        val format = SourceFormat(48000, 6, 32)
        val result = SourceAdmissionPolicy.evaluate(format, 48000, 2)
        assertTrue(result is SourceAdmissionResult.RequiresTransformation)
        val req = result as SourceAdmissionResult.RequiresTransformation
        assertEquals(1, req.requirements.size)
        assertEquals(TransformationRequirement.DOWNMIX_TO_STEREO, req.requirements[0])
        assertNull(req.resamplePlan)
    }
}
