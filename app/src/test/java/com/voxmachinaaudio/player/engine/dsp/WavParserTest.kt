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

package com.voxmachinaaudio.player.engine.dsp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

/**
 * Sacred Imprint Phase B/C Step 2 — WAV parser correctness.
 *
 * Pure JVM unit tests. No Android dependency. WAV bytes are synthesized in
 * memory by [WavBuilder] so the tests are fully self-contained — no checked-in
 * binary fixtures, no hex dumps.
 *
 * Coverage:
 *
 * - Happy paths for every supported format variant: PCM 16/24/32 int and
 *   IEEE_FLOAT 32, mono and stereo, including EXTENSIBLE wrappers around
 *   PCM and IEEE_FLOAT.
 * - Sample value round-trip — fixture inputs include the floor (-32768),
 *   ceiling (+32767), zero, and a midpoint to verify the integer-to-float
 *   scale factor.
 * - Chunk skipping — JUNK chunk before fmt is silently skipped.
 * - Rejection paths for every entry of the [WavParseError] enum.
 */
class WavParserTest {

    @Test
    fun `pcm16 mono decodes to expected float values`() {
        // Sample range coverage: zero, +half, -half, +max, -max
        val raw = shortArrayOf(0, 16384, -16384, 32767, -32768)
        val bytes = WavBuilder.pcm16(sampleRate = 48000, channels = 1, samples = raw)
        val result = WavParser.parse(bytes, maxSamplesPerChannel = 1024)

        val data = (result as WavParseResult.Success).data
        assertEquals(48000, data.sampleRate)
        assertEquals(1, data.channels)
        assertEquals(5, data.samplesPerChannel)
        assertEquals(5, data.samples.size)
        assertNear(0.0f, data.samples[0])
        assertNear(0.5f, data.samples[1])
        assertNear(-0.5f, data.samples[2])
        assertNear(0.99997f, data.samples[3])
        assertNear(-1.0f, data.samples[4])
    }

    @Test
    fun `pcm16 stereo preserves interleaved layout`() {
        val raw = shortArrayOf(
            100, -100,    // frame 0: L=100, R=-100
            200, -200,    // frame 1: L=200, R=-200
            300, -300,    // frame 2: L=300, R=-300
        )
        val bytes = WavBuilder.pcm16(48000, 2, raw)
        val data = (WavParser.parse(bytes, 1024) as WavParseResult.Success).data
        assertEquals(2, data.channels)
        assertEquals(3, data.samplesPerChannel)
        assertEquals(6, data.samples.size)
        assertNear(100f / 32768f, data.samples[0])
        assertNear(-100f / 32768f, data.samples[1])
        assertNear(300f / 32768f, data.samples[4])
        assertNear(-300f / 32768f, data.samples[5])
    }

    @Test
    fun `pcm24 stereo decodes with correct sign extension and scale`() {
        // 24-bit signed range: [-8388608, 8388607]
        val raw = intArrayOf(
            0, 4194304,             // frame 0: L=0, R=+half
            -4194304, 8388607,      // frame 1: L=-half, R=+max
            -8388608, 0,            // frame 2: L=-max, R=0
        )
        val bytes = WavBuilder.pcm24(96000, 2, raw)
        val data = (WavParser.parse(bytes, 1024) as WavParseResult.Success).data
        assertEquals(96000, data.sampleRate)
        assertEquals(2, data.channels)
        assertEquals(3, data.samplesPerChannel)
        val scale = 1f / 8388608f
        assertNear(0f, data.samples[0])
        assertNear(0.5f, data.samples[1])
        assertNear(-0.5f, data.samples[2])
        assertNear(8388607f * scale, data.samples[3])
        assertNear(-1.0f, data.samples[4])  // -8388608 / 8388608 = -1.0 exactly
        assertNear(0f, data.samples[5])
    }

    @Test
    fun `pcm32 stereo decodes with correct scale`() {
        val raw = intArrayOf(
            0, Int.MAX_VALUE,
            Int.MIN_VALUE, 1073741824,  // ~+0.5
        )
        val bytes = WavBuilder.pcm32(48000, 2, raw)
        val data = (WavParser.parse(bytes, 1024) as WavParseResult.Success).data
        val scale = 1f / 2147483648f
        assertNear(0f, data.samples[0])
        assertNear(Int.MAX_VALUE * scale, data.samples[1])
        assertNear(-1f, data.samples[2])  // INT_MIN / 2^31 = -1.0 exactly
        assertNear(0.5f, data.samples[3])
    }

    @Test
    fun `ieee float32 stereo round-trips exactly`() {
        val raw = floatArrayOf(
            0f, 1.0f,
            -1.0f, 0.123456f,
            0.999999f, -0.5f,
        )
        val bytes = WavBuilder.float32(48000, 2, raw)
        val data = (WavParser.parse(bytes, 1024) as WavParseResult.Success).data
        // Float round-trip — exact equality should hold (no quantization)
        for (i in raw.indices) {
            assertEquals("sample $i", raw[i], data.samples[i], 0f)
        }
    }

    @Test
    fun `extensible PCM16 decodes via subformat GUID resolution`() {
        val raw = shortArrayOf(0, 16384, -16384)
        val bytes = WavBuilder.extensiblePcm16(44100, 1, raw)
        val data = (WavParser.parse(bytes, 1024) as WavParseResult.Success).data
        assertEquals(44100, data.sampleRate)
        assertEquals(1, data.channels)
        assertEquals(3, data.samplesPerChannel)
        assertNear(0f, data.samples[0])
        assertNear(0.5f, data.samples[1])
        assertNear(-0.5f, data.samples[2])
    }

    @Test
    fun `extensible IEEE_FLOAT32 decodes via subformat GUID resolution`() {
        val raw = floatArrayOf(0f, 0.25f, -0.75f, 1.0f)
        val bytes = WavBuilder.extensibleFloat32(48000, 2, raw)
        val data = (WavParser.parse(bytes, 1024) as WavParseResult.Success).data
        assertEquals(2, data.channels)
        assertEquals(2, data.samplesPerChannel)
        for (i in raw.indices) {
            assertEquals(raw[i], data.samples[i], 0f)
        }
    }

    @Test
    fun `parser skips unknown JUNK chunk before fmt`() {
        val raw = shortArrayOf(0, 16384, -16384)
        val bytes = WavBuilder.pcm16WithJunkBeforeFmt(48000, 1, raw)
        val data = (WavParser.parse(bytes, 1024) as WavParseResult.Success).data
        assertEquals(3, data.samplesPerChannel)
        assertNear(0.5f, data.samples[1])
    }

    // ---- Rejection paths ----

    @Test
    fun `truncated file is rejected`() {
        val result = WavParser.parse(WavBuilder.truncatedJustHeader(), 1024)
        assertEquals(WavParseError.TRUNCATED, (result as WavParseResult.Failure).error)
    }

    @Test
    fun `bad RIFF magic is rejected`() {
        val result = WavParser.parse(WavBuilder.badRiffMagic(), 1024)
        assertEquals(WavParseError.BAD_RIFF_MAGIC, (result as WavParseResult.Failure).error)
    }

    @Test
    fun `missing fmt chunk is rejected`() {
        val result = WavParser.parse(WavBuilder.missingFmtChunk(), 1024)
        assertEquals(WavParseError.MISSING_FMT_CHUNK, (result as WavParseResult.Failure).error)
    }

    @Test
    fun `missing data chunk is rejected`() {
        val result = WavParser.parse(WavBuilder.missingDataChunk(), 1024)
        assertEquals(WavParseError.MISSING_DATA_CHUNK, (result as WavParseResult.Failure).error)
    }

    @Test
    fun `5_1 surround channel count is rejected`() {
        val result = WavParser.parse(WavBuilder.pcm16Surround(48000, frameCount = 8), 1024)
        assertEquals(WavParseError.BAD_CHANNEL_COUNT, (result as WavParseResult.Failure).error)
    }

    @Test
    fun `oversize file beyond cap is rejected`() {
        // 256 frames stereo PCM16 — 512 samples total — cap at 100
        val raw = ShortArray(512) { 0 }
        val bytes = WavBuilder.pcm16(48000, 2, raw)
        val result = WavParser.parse(bytes, maxSamplesPerChannel = 100)
        val failure = result as WavParseResult.Failure
        assertEquals(WavParseError.TOO_MANY_FRAMES, failure.error)
        // Stated Room G3 (F-SR4): the frame refusal carries the file's own frames per channel (512 samples / 2 channels = 256) and rate (48,000), by hand from the builder's arguments.
        assertEquals(256L, failure.frames)
        assertEquals(48000, failure.rateHz)
    }

    // TA1: the frame and rate fields are filled ONLY by the frame refusal: a 44,100 Hz mono file of 101 frames against a cap of 100 reports (101, 44,100); every other failure (empty data, missing fmt, bad channel count) reports null, null.
    // TA2: the refusal's sentence is built from the file's length at its own rate; no other error pretends to carry one.
    // TA3: Stated Room G3 production item 6, both lanes' WavParseResult.Failure (defaulted frames / rateHz).
    @Test
    fun `only the frame refusal carries the file's frames and rate`() {
        val over = WavParser.parse(WavBuilder.pcm16(44100, 1, ShortArray(101) { 0 }), maxSamplesPerChannel = 100) as WavParseResult.Failure
        assertEquals(WavParseError.TOO_MANY_FRAMES, over.error)
        assertEquals(101L, over.frames)
        assertEquals(44100, over.rateHz)
        val exactly = WavParser.parse(WavBuilder.pcm16(44100, 1, ShortArray(100) { 0 }), maxSamplesPerChannel = 100)
        assertTrue("exactly the cap parses", exactly is WavParseResult.Success)
        for (bytes in listOf(WavBuilder.emptyDataChunk(), WavBuilder.missingFmtChunk(), WavBuilder.missingDataChunk(), WavBuilder.pcm16Surround(48000, frameCount = 8))) {
            val f = WavParser.parse(bytes, 1024) as WavParseResult.Failure
            assertNull("${f.error} carries no frames", f.frames)
            assertNull("${f.error} carries no rate", f.rateHz)
        }
    }

    @Test
    fun `empty data chunk is rejected`() {
        val result = WavParser.parse(WavBuilder.emptyDataChunk(), 1024)
        assertEquals(WavParseError.EMPTY_IR, (result as WavParseResult.Failure).error)
    }

    @Test
    fun `pcm8 bit depth is rejected as unsupported format`() {
        val result = WavParser.parse(WavBuilder.pcm8Bit(), 1024)
        assertEquals(WavParseError.UNSUPPORTED_FORMAT, (result as WavParseResult.Failure).error)
    }

    @Test
    fun `extensible with unknown subformat GUID is rejected`() {
        val raw = shortArrayOf(0, 1, -1)
        val bytes = WavBuilder.extensibleUnknownSubformat(48000, 1, raw)
        val result = WavParser.parse(bytes, 1024)
        assertEquals(WavParseError.UNSUPPORTED_FORMAT, (result as WavParseResult.Failure).error)
    }

    // ---- helpers ----

    private fun assertNear(expected: Float, actual: Float, tolerance: Float = 1e-5f) {
        assertTrue(
            "expected $expected got $actual (diff ${abs(expected - actual)})",
            abs(expected - actual) <= tolerance,
        )
    }
}
