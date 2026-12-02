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
import com.voxmachinaaudio.player.engine.policy.TransformationRequirement
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * Unit tests for [MonoToStereoPcmSource] — Temple Phase D.
 *
 * Covers the BP-permissive mono→stereo fan-out transformation law, the
 * constructor guard for non-mono upstream, diagnostics counters, and EOS
 * propagation. Matches the test pattern in [MultichannelDownmixTest] (no
 * mocking framework; deterministic FakeMonoSource emits predetermined frames).
 */
class MonoToStereoPcmSourceTest {

    // ---- Fake mono source ----

    /**
     * Deterministic fake [PcmFloatSource] that emits mono samples one frame
     * at a time. Each element of [frames] is a single float (mono frame).
     */
    private class FakeMonoSource(
        override val sampleRateHz: Int = 48000,
        override val sourceBitDepth: Int = 24,
        private val frames: FloatArray,
    ) : PcmFloatSource {

        override val channelCount: Int = 1

        private var position = 0
        var closed = false
            private set

        override val isExhausted: Boolean get() = position >= frames.size

        override fun readInterleaved(target: FloatArray, requestedFrames: Int): Int {
            if (position >= frames.size) return 0
            val available = minOf(requestedFrames, frames.size - position)
            for (i in 0 until available) {
                target[i] = frames[position + i]
            }
            position += available
            return available
        }

        override fun close() {
            closed = true
        }
    }

    /** Convenience: fake source that always returns zero (simulates EOS). */
    private class ExhaustedMonoSource : PcmFloatSource {
        override val sampleRateHz = 48000
        override val channelCount = 1
        override val sourceBitDepth = 24
        override val isExhausted = true
        var closed = false
            private set
        override fun readInterleaved(target: FloatArray, requestedFrames: Int): Int = 0
        override fun close() { closed = true }
    }

    /**
     * Fake source that claims a non-mono channel count. Used only by the
     * constructor guard test; read calls must not happen.
     */
    private class FakeStereoSource : PcmFloatSource {
        override val sampleRateHz = 48000
        override val channelCount = 2
        override val sourceBitDepth = 24
        override val isExhausted = false
        override fun readInterleaved(target: FloatArray, requestedFrames: Int): Int =
            error("should not be called")
        override fun close() {}
    }

    // ---- Constructor validation ----

    @Test
    fun `constructor rejects non-mono upstream`() {
        try {
            MonoToStereoPcmSource(FakeStereoSource())
            fail("Should reject non-mono upstream")
        } catch (e: IllegalArgumentException) {
            assertTrue(
                "error message should mention channelCount=2",
                e.message!!.contains("channelCount=2")
            )
        }
    }

    @Test
    fun `constructor accepts mono upstream and reports stereo out`() {
        // Use a non-empty upstream so isExhausted still reflects the pre-read
        // state. The empty-frames edge case is exercised by the dedicated
        // EOS-propagation tests below.
        val upstream = FakeMonoSource(
            sampleRateHz = 96000,
            sourceBitDepth = 16,
            frames = floatArrayOf(0.0f),
        )
        val transform = MonoToStereoPcmSource(upstream)
        assertEquals(2, transform.channelCount)
        assertEquals(96000, transform.sampleRateHz)
        assertEquals(16, transform.sourceBitDepth)
        assertFalse(transform.isExhausted)
    }

    // ---- Duplication law ----

    @Test
    fun `single frame is duplicated to L and R`() {
        val upstream = FakeMonoSource(frames = floatArrayOf(0.42f))
        val transform = MonoToStereoPcmSource(upstream)

        val out = FloatArray(2)
        val framesRead = transform.readInterleaved(out, 1)
        assertEquals(1, framesRead)
        assertEquals(0.42f, out[0], 0f)  // L
        assertEquals(0.42f, out[1], 0f)  // R
    }

    @Test
    fun `multiple frames duplicate law holds for each frame`() {
        val monoSamples = floatArrayOf(-1.0f, -0.5f, 0.0f, 0.5f, 1.0f)
        val upstream = FakeMonoSource(frames = monoSamples)
        val transform = MonoToStereoPcmSource(upstream)

        val out = FloatArray(10)  // 5 frames × 2 channels
        val framesRead = transform.readInterleaved(out, 5)
        assertEquals(5, framesRead)
        for (i in 0 until 5) {
            val expected = monoSamples[i]
            assertEquals("L at frame $i", expected, out[i * 2], 0f)
            assertEquals("R at frame $i", expected, out[i * 2 + 1], 0f)
        }
    }

    @Test
    fun `L equals R invariant holds for every emitted frame`() {
        // Temple Phase D acceptance criterion (campaign doc line 487):
        // "L == R verification post-fan-out"
        val monoSamples = floatArrayOf(
            0.1f, -0.2f, 0.3f, -0.4f, 0.5f, -0.6f, 0.7f, -0.8f,
            0.9f, -1.0f, 0.0f, 1.0f, -1.0f, 0.123456f, -0.987654f, 0.5f,
        )
        val upstream = FakeMonoSource(frames = monoSamples)
        val transform = MonoToStereoPcmSource(upstream)

        val out = FloatArray(monoSamples.size * 2)
        val framesRead = transform.readInterleaved(out, monoSamples.size)
        assertEquals(monoSamples.size, framesRead)
        for (i in monoSamples.indices) {
            assertEquals(
                "L == R invariant violated at frame $i: L=${out[2 * i]} R=${out[2 * i + 1]}",
                out[2 * i], out[2 * i + 1], 0f
            )
        }
    }

    // ---- Sequential reads ----

    @Test
    fun `sequential reads consume upstream in order`() {
        val monoSamples = floatArrayOf(1f, 2f, 3f, 4f, 5f, 6f)
        val upstream = FakeMonoSource(frames = monoSamples)
        val transform = MonoToStereoPcmSource(upstream)

        val out1 = FloatArray(6)
        assertEquals(3, transform.readInterleaved(out1, 3))
        assertEquals(1f, out1[0], 0f); assertEquals(1f, out1[1], 0f)
        assertEquals(2f, out1[2], 0f); assertEquals(2f, out1[3], 0f)
        assertEquals(3f, out1[4], 0f); assertEquals(3f, out1[5], 0f)

        val out2 = FloatArray(6)
        assertEquals(3, transform.readInterleaved(out2, 3))
        assertEquals(4f, out2[0], 0f); assertEquals(4f, out2[1], 0f)
        assertEquals(5f, out2[2], 0f); assertEquals(5f, out2[3], 0f)
        assertEquals(6f, out2[4], 0f); assertEquals(6f, out2[5], 0f)
    }

    @Test
    fun `requesting more frames than available returns partial read`() {
        val upstream = FakeMonoSource(frames = floatArrayOf(10f, 20f))
        val transform = MonoToStereoPcmSource(upstream)

        val out = FloatArray(10)  // buffer for 5 frames, only 2 available
        val framesRead = transform.readInterleaved(out, 5)
        assertEquals(2, framesRead)
        assertEquals(10f, out[0], 0f); assertEquals(10f, out[1], 0f)
        assertEquals(20f, out[2], 0f); assertEquals(20f, out[3], 0f)
    }

    // ---- EOS propagation ----

    @Test
    fun `exhausted upstream yields zero frames`() {
        val upstream = ExhaustedMonoSource()
        val transform = MonoToStereoPcmSource(upstream)
        assertTrue(transform.isExhausted)

        val out = FloatArray(8)
        val framesRead = transform.readInterleaved(out, 4)
        assertEquals(0, framesRead)
    }

    @Test
    fun `EOS reached after draining upstream`() {
        val upstream = FakeMonoSource(frames = floatArrayOf(0.5f, 0.25f))
        val transform = MonoToStereoPcmSource(upstream)

        val out = FloatArray(8)
        val framesRead = transform.readInterleaved(out, 4)
        assertEquals(2, framesRead)  // only 2 mono frames available
        assertTrue(transform.isExhausted)
    }

    // ---- Close propagation ----

    @Test
    fun `close propagates to upstream`() {
        val upstream = FakeMonoSource(frames = floatArrayOf(1f))
        val transform = MonoToStereoPcmSource(upstream)
        assertFalse(upstream.closed)
        transform.close()
        assertTrue(upstream.closed)
    }

    // ---- Diagnostics ----

    @Test
    fun `diagnostics report correct type and zero counters before reads`() {
        val upstream = FakeMonoSource(frames = floatArrayOf(1f, 2f, 3f))
        val transform = MonoToStereoPcmSource(upstream)
        val diag = transform.diagnostics()
        assertEquals(TransformationRequirement.DUPLICATE_MONO_TO_STEREO, diag.transformationType)
        assertEquals(48000, diag.upstreamSampleRateHz)
        assertEquals(1, diag.upstreamChannelCount)
        assertEquals(2, diag.outputChannelCount)
        assertEquals(0L, diag.framesRead)
        assertEquals(0L, diag.framesEmitted)
    }

    @Test
    fun `diagnostics counters increment on reads`() {
        val upstream = FakeMonoSource(frames = floatArrayOf(1f, 2f, 3f, 4f, 5f))
        val transform = MonoToStereoPcmSource(upstream)
        val out = FloatArray(10)
        transform.readInterleaved(out, 3)
        val diag1 = transform.diagnostics()
        assertEquals(3L, diag1.framesRead)
        assertEquals(3L, diag1.framesEmitted)

        transform.readInterleaved(out, 2)
        val diag2 = transform.diagnostics()
        assertEquals(5L, diag2.framesRead)
        assertEquals(5L, diag2.framesEmitted)
    }

    @Test
    fun `scratch buffer grows as needed across larger reads`() {
        // First read small, second read large — the internal scratch must
        // grow without corrupting the output.
        val monoSamples = FloatArray(1024) { i -> i.toFloat() / 1024f }
        val upstream = FakeMonoSource(frames = monoSamples)
        val transform = MonoToStereoPcmSource(upstream)

        val small = FloatArray(20)
        assertEquals(10, transform.readInterleaved(small, 10))
        for (i in 0 until 10) {
            assertEquals(i.toFloat() / 1024f, small[2 * i], 0f)
            assertEquals(i.toFloat() / 1024f, small[2 * i + 1], 0f)
        }

        val big = FloatArray(2000)  // 1000 stereo frames
        assertEquals(1000, transform.readInterleaved(big, 1000))
        for (i in 0 until 1000) {
            val expected = (10 + i).toFloat() / 1024f
            assertEquals("frame $i L", expected, big[2 * i], 0f)
            assertEquals("frame $i R", expected, big[2 * i + 1], 0f)
        }
    }
}
