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

package com.voxmachinaaudio.player.audio

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.math.sin

class PcmFloatSourceTest {

    // =====================================================================
    // GeneratedSilenceSource
    // =====================================================================

    @Test
    fun `silence returns requested frame count`() {
        val source = GeneratedSilenceSource(sampleRateHz = 48000, channelCount = 2)
        val buf = FloatArray(20)
        val framesRead = source.readInterleaved(buf, 10)
        assertEquals(10, framesRead)
    }

    @Test
    fun `silence fills target with exact zeroes`() {
        val source = GeneratedSilenceSource(sampleRateHz = 48000, channelCount = 2)
        val buf = FloatArray(8) { 999.0f } // pre-fill with non-zero
        source.readInterleaved(buf, 4)
        assertArrayEquals(FloatArray(8), buf, 0.0f)
    }

    @Test
    fun `silence interleave is well-formed for stereo`() {
        val source = GeneratedSilenceSource(sampleRateHz = 48000, channelCount = 2)
        val buf = FloatArray(6)
        val frames = source.readInterleaved(buf, 3)
        assertEquals(3, frames)
        // All 6 samples (3 frames × 2 channels) must be zero
        for (i in buf.indices) {
            assertEquals("Sample $i should be zero", 0.0f, buf[i], 0.0f)
        }
    }

    @Test
    fun `silence never exhausts`() {
        val source = GeneratedSilenceSource(sampleRateHz = 48000, channelCount = 2)
        val buf = FloatArray(200)
        for (i in 0 until 100) {
            assertEquals(100, source.readInterleaved(buf, 100))
        }
    }

    // =====================================================================
    // GeneratedToneSource
    // =====================================================================

    @Test
    fun `tone produces deterministic output`() {
        val a = GeneratedToneSource(sampleRateHz = 48000, channelCount = 2, frequencyHz = 440.0)
        val b = GeneratedToneSource(sampleRateHz = 48000, channelCount = 2, frequencyHz = 440.0)

        val bufA = FloatArray(20)
        val bufB = FloatArray(20)
        a.readInterleaved(bufA, 10)
        b.readInterleaved(bufB, 10)

        assertArrayEquals(bufA, bufB, 0.0f)
    }

    @Test
    fun `tone values stay within unit range`() {
        val source = GeneratedToneSource(
            sampleRateHz = 48000, channelCount = 2,
            frequencyHz = 440.0, amplitude = 0.99f
        )
        val buf = FloatArray(2000)
        source.readInterleaved(buf, 1000)

        for (i in buf.indices) {
            assertTrue("Sample $i = ${buf[i]} out of range", buf[i] in -1.0f..1.0f)
        }
    }

    @Test
    fun `tone phase continues across reads`() {
        val source = GeneratedToneSource(
            sampleRateHz = 48000, channelCount = 2, frequencyHz = 440.0, amplitude = 0.5f
        )
        // Read 10 frames in one shot
        val oneShotBuf = FloatArray(40)
        val sourceOnce = GeneratedToneSource(
            sampleRateHz = 48000, channelCount = 2, frequencyHz = 440.0, amplitude = 0.5f
        )
        sourceOnce.readInterleaved(oneShotBuf, 20)

        // Read 10 + 10 frames in two shots
        val firstBuf = FloatArray(20)
        val secondBuf = FloatArray(20)
        source.readInterleaved(firstBuf, 10)
        source.readInterleaved(secondBuf, 10)

        // Concatenated two-shot must equal one-shot
        for (i in 0 until 20) {
            assertEquals("Sample $i mismatch", oneShotBuf[i], firstBuf[i], 0.0f)
        }
        for (i in 0 until 20) {
            assertEquals("Sample ${i + 20} mismatch", oneShotBuf[i + 20], secondBuf[i], 0.0f)
        }
    }

    @Test
    fun `tone stereo interleave replicates mono signal`() {
        val source = GeneratedToneSource(
            sampleRateHz = 48000, channelCount = 2, frequencyHz = 440.0
        )
        val buf = FloatArray(20)
        source.readInterleaved(buf, 10)

        // For each frame, L and R must be identical
        for (frame in 0 until 10) {
            val left = buf[frame * 2]
            val right = buf[frame * 2 + 1]
            assertEquals("Frame $frame: L/R mismatch", left, right, 0.0f)
        }
    }

    @Test
    fun `tone contains nonzero samples for audible frequency`() {
        val source = GeneratedToneSource(
            sampleRateHz = 48000, channelCount = 2, frequencyHz = 440.0, amplitude = 0.5f
        )
        val buf = FloatArray(200)
        source.readInterleaved(buf, 100)

        val hasNonZero = buf.any { abs(it) > 0.001f }
        assertTrue("Tone should produce nonzero samples", hasNonZero)
    }

    @Test
    fun `tone matches expected sine values`() {
        val freq = 440.0
        val sr = 48000
        val amp = 0.5f
        val source = GeneratedToneSource(
            sampleRateHz = sr, channelCount = 2, frequencyHz = freq, amplitude = amp
        )
        val buf = FloatArray(20)
        source.readInterleaved(buf, 10)

        val radiansPerSample = 2.0 * Math.PI * freq / sr
        for (frame in 0 until 10) {
            val expected = (sin(radiansPerSample * frame) * amp).toFloat()
            assertEquals("Frame $frame L", expected, buf[frame * 2], 1e-6f)
            assertEquals("Frame $frame R", expected, buf[frame * 2 + 1], 1e-6f)
        }
    }

    // =====================================================================
    // isExhausted contract — generated sources
    // =====================================================================

    @Test
    fun `silence isExhausted is false`() {
        val source = GeneratedSilenceSource(sampleRateHz = 48000, channelCount = 2)
        assertEquals(false, source.isExhausted)
    }

    @Test
    fun `tone isExhausted is false`() {
        val source = GeneratedToneSource(sampleRateHz = 48000, channelCount = 2)
        assertEquals(false, source.isExhausted)
    }

    @Test
    fun `silence isExhausted remains false after reads`() {
        val source = GeneratedSilenceSource(sampleRateHz = 48000, channelCount = 2)
        val buf = FloatArray(200)
        repeat(100) { source.readInterleaved(buf, 100) }
        assertEquals(false, source.isExhausted)
    }

    @Test
    fun `tone isExhausted remains false after reads`() {
        val source = GeneratedToneSource(sampleRateHz = 48000, channelCount = 2)
        val buf = FloatArray(200)
        repeat(100) { source.readInterleaved(buf, 100) }
        assertEquals(false, source.isExhausted)
    }

    // =====================================================================
    // sourceBitDepth — generated sources report float32
    // =====================================================================

    @Test
    fun `silence sourceBitDepth is 32`() {
        val source = GeneratedSilenceSource(sampleRateHz = 48000, channelCount = 2)
        assertEquals(32, source.sourceBitDepth)
    }

    @Test
    fun `tone sourceBitDepth is 32`() {
        val source = GeneratedToneSource(sampleRateHz = 48000, channelCount = 2)
        assertEquals(32, source.sourceBitDepth)
    }

    // =====================================================================
    // Integration: PcmFloatSource → PcmPacker → PackedAudioBuffer
    // =====================================================================

    private val spec = StreamSpec(
        sampleRateHz = 48000,
        channelCount = 2,
        subslotSize = 3,
        bitResolution = 24,
        payloadFormat = PayloadFormat.S24_3LE,
        endpointAddress = 0x07,
        feedbackEndpointAddress = 0x81,
        feedbackMaxPacketSize = 4,
        syncType = SyncType.ASYNCHRONOUS,
        maxPacketSize = 776,
    )

    @Test
    fun `integration - silence source packs to all-zero bytes`() {
        val source = GeneratedSilenceSource(sampleRateHz = 48000, channelCount = 2)
        val buf = FloatArray(20) // 10 frames
        val framesRead = source.readInterleaved(buf, 10)

        val packed = PcmPacker.pack(
            buf.copyOf(framesRead * spec.channelCount), spec
        )

        assertEquals(10, packed.frameCount)
        assertEquals(
            10 * FrameMath.bytesPerFrame(spec.channelCount, spec.subslotSize),
            packed.bytes.size
        )
        assertEquals(0L, packed.clippedSamples)
        assertTrue("All bytes should be zero", packed.bytes.all { it == 0.toByte() })
    }

    @Test
    fun `integration - tone source packs to nonzero frame-aligned output`() {
        val source = GeneratedToneSource(
            sampleRateHz = 48000, channelCount = 2, frequencyHz = 440.0, amplitude = 0.5f
        )
        val buf = FloatArray(20) // 10 frames
        val framesRead = source.readInterleaved(buf, 10)

        val packed = PcmPacker.pack(
            buf.copyOf(framesRead * spec.channelCount), spec
        )

        assertEquals(10, packed.frameCount)
        assertEquals(
            10 * FrameMath.bytesPerFrame(spec.channelCount, spec.subslotSize),
            packed.bytes.size
        )
        assertEquals(0L, packed.clippedSamples)
        assertTrue("Tone should produce nonzero bytes", packed.bytes.any { it != 0.toByte() })
    }

    @Test
    fun `integration - frame counts consistent across multiple reads`() {
        val source = GeneratedToneSource(
            sampleRateHz = 48000, channelCount = 2, frequencyHz = 1000.0
        )
        val bytesPerFrame = FrameMath.bytesPerFrame(spec.channelCount, spec.subslotSize)

        val frameSizes = listOf(1, 5, 48, 100, 256)
        for (requestedFrames in frameSizes) {
            val buf = FloatArray(requestedFrames * 2)
            val framesRead = source.readInterleaved(buf, requestedFrames)
            assertEquals(requestedFrames, framesRead)

            val packed = PcmPacker.pack(buf, spec)
            assertEquals(requestedFrames, packed.frameCount)
            assertEquals(requestedFrames * bytesPerFrame, packed.bytes.size)
        }
    }
}
