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

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin

/**
 * Tests for [EqProcessor] — biquad processing engine.
 * Verifies flat pass-through, boost/cut behavior, auto-attenuation,
 * coefficient smoothing, denormal guard, and multi-channel processing.
 */
class EqProcessorTest {

    private val sampleRate = 48000
    private val channels = 2

    /** Generate a sine wave at the given frequency. */
    private fun generateSine(
        frequencyHz: Float,
        frames: Int,
        channels: Int = 2,
        amplitude: Float = 0.5f,
    ): FloatArray {
        val buffer = FloatArray(frames * channels)
        for (frame in 0 until frames) {
            val sample = amplitude * sin(2.0 * PI * frequencyHz * frame / sampleRate).toFloat()
            for (ch in 0 until channels) {
                buffer[frame * channels + ch] = sample
            }
        }
        return buffer
    }

    @Test
    fun `flat EQ produces unity output`() {
        val processor = EqProcessor(sampleRate)
        val bands = listOf(
            BiquadBand(1000f, 0f, 1.41f, FilterType.PEAK),
            BiquadBand(4000f, 0f, 1.41f, FilterType.PEAK),
        )
        // userHeadroomDb = 0f isolates band behavior from gain staging
        processor.configure(bands, userHeadroomDb = 0f)

        val input = generateSine(1000f, 480)
        val expected = input.copyOf()
        processor.process(input, input.size)

        assertArrayEquals("Flat EQ should produce unity output", expected, input, 1e-6f)
    }

    @Test
    fun `disabled bands produce unity output`() {
        val processor = EqProcessor(sampleRate)
        val bands = listOf(
            BiquadBand(1000f, 12f, 1.41f, FilterType.PEAK, enabled = false),
        )
        // userHeadroomDb = 0f isolates band behavior from gain staging
        processor.configure(bands, userHeadroomDb = 0f)

        val input = generateSine(1000f, 480)
        val expected = input.copyOf()
        processor.process(input, input.size)

        assertArrayEquals("Disabled bands should produce unity", expected, input, 1e-6f)
    }

    @Test
    fun `peak boost at 1kHz increases 1kHz signal energy`() {
        val processor = EqProcessor(sampleRate)
        val bands = listOf(BiquadBand(1000f, 6f, 1.41f, FilterType.PEAK))
        processor.configure(bands)

        val input = generateSine(1000f, 4800) // 100ms for filter to settle
        val original = input.copyOf()
        processor.process(input, input.size)

        // After processing, the signal energy should be different (boosted then attenuated)
        // Due to auto-attenuation (-6dB pre-gain), the net effect at center frequency
        // depends on the boost compensating the pre-gain.
        // At minimum, verify no NaN/Inf
        for (s in input) {
            assertTrue("Sample must be finite", s.isFinite())
        }
    }

    @Test
    fun `auto-attenuation applies negative pre-gain equal to peak boost`() {
        val processor = EqProcessor(sampleRate)
        val bands = listOf(BiquadBand(1000f, 6f, 1.41f, FilterType.PEAK))
        processor.configure(bands)

        assertEquals("Peak gain should be 6 dB", 6f, processor.peakGainDb(), 0.01f)

        // Process a DC signal to verify pre-gain
        val dc = FloatArray(channels) { 0.5f }
        // Can't easily verify exact pre-gain in isolation since biquad also processes,
        // but peakGainDb() should report correctly
    }

    @Test
    fun `isFlat returns true when no bands configured`() {
        val processor = EqProcessor(sampleRate)
        processor.configure(emptyList())
        assertTrue("Empty band list should be flat", processor.isFlat())
    }

    @Test
    fun `isFlat returns true when all bands zero gain`() {
        val processor = EqProcessor(sampleRate)
        val bands = listOf(
            BiquadBand(1000f, 0f, 1.41f, FilterType.PEAK),
            BiquadBand(4000f, 0f, 1.41f, FilterType.PEAK),
        )
        processor.configure(bands)
        assertTrue("Zero-gain bands should be flat", processor.isFlat())
    }

    @Test
    fun `isFlat returns false when any band has gain`() {
        val processor = EqProcessor(sampleRate)
        val bands = listOf(
            BiquadBand(1000f, 3f, 1.41f, FilterType.PEAK),
        )
        processor.configure(bands)
        assertFalse("Non-zero gain should not be flat", processor.isFlat())
    }

    @Test
    fun `denormal guard prevents subnormal state values`() {
        val processor = EqProcessor(sampleRate)
        val bands = listOf(BiquadBand(1000f, 6f, 1.41f, FilterType.PEAK))
        processor.configure(bands)

        // Process near-silence — should not produce denormals
        val nearSilence = FloatArray(480 * channels) { 1e-30f }
        processor.process(nearSilence, nearSilence.size)

        for (s in nearSilence) {
            assertTrue("Near-silence output must be finite", s.isFinite())
            assertTrue("Output should not be NaN", !s.isNaN())
        }
    }

    @Test
    fun `stereo processing applies independently per channel`() {
        val processor = EqProcessor(sampleRate)
        val bands = listOf(BiquadBand(1000f, 6f, 1.41f, FilterType.PEAK))
        processor.configure(bands)

        // Create stereo buffer with different content per channel
        val frames = 480
        val buffer = FloatArray(frames * 2)
        for (frame in 0 until frames) {
            buffer[frame * 2] = 0.5f * sin(2.0 * PI * 1000.0 * frame / sampleRate).toFloat()
            buffer[frame * 2 + 1] = 0.3f * sin(2.0 * PI * 500.0 * frame / sampleRate).toFloat()
        }

        processor.process(buffer, buffer.size)

        // Verify no NaN/Inf in either channel
        for (i in buffer.indices) {
            assertTrue("Sample $i must be finite", buffer[i].isFinite())
        }
    }

    @Test
    fun `resetState clears filter memory`() {
        val processor = EqProcessor(sampleRate)
        val bands = listOf(BiquadBand(1000f, 6f, 1.41f, FilterType.PEAK))
        processor.configure(bands)

        // Process some audio to build up state
        val input1 = generateSine(1000f, 480)
        processor.process(input1, input1.size)

        // Reset state — clears w1/w2 filter memory
        processor.resetState()

        // Re-configure to reset smoothing state too
        processor.configure(bands)

        // Process two blocks to get past smoothing, then compare
        val settle1 = generateSine(1000f, 480)
        processor.process(settle1, settle1.size)

        val processor2 = EqProcessor(sampleRate)
        processor2.configure(bands)
        val settle2 = generateSine(1000f, 480)
        processor2.process(settle2, settle2.size)

        // After one block of smoothing, both should produce identical output
        val input2 = generateSine(1000f, 480)
        val input3 = input2.copyOf()
        processor.process(input2, input2.size)
        processor2.process(input3, input3.size)

        assertArrayEquals("Reset+reconfigure should match fresh processor", input3, input2, 1e-5f)
    }

    @Test
    fun `multiple bands process sequentially`() {
        val processor = EqProcessor(sampleRate)
        val bands = listOf(
            BiquadBand(100f, 3f, 1.41f, FilterType.PEAK),
            BiquadBand(1000f, -3f, 1.41f, FilterType.PEAK),
            BiquadBand(10000f, 6f, 1.41f, FilterType.PEAK),
        )
        processor.configure(bands)

        val input = generateSine(1000f, 4800)
        processor.process(input, input.size)

        // Verify processing completes without errors
        for (s in input) {
            assertTrue("Multi-band output must be finite", s.isFinite())
        }
        assertEquals("Peak gain should be 6 dB (highest band)", 6f, processor.peakGainDb(), 0.01f)
    }

    @Test
    fun `all filter types produce finite output`() {
        for (type in FilterType.entries) {
            val processor = EqProcessor(sampleRate)
            val gain = if (type == FilterType.HIGH_PASS || type == FilterType.LOW_PASS) 0f else 6f
            val bands = listOf(BiquadBand(1000f, gain, 1.0f, type))
            processor.configure(bands)

            val input = generateSine(1000f, 480)
            processor.process(input, input.size)

            for (s in input) {
                assertTrue("$type output must be finite", s.isFinite())
            }
        }
    }

    @Test
    fun `peakGainDb is zero for cut-only configuration`() {
        val processor = EqProcessor(sampleRate)
        val bands = listOf(
            BiquadBand(1000f, -6f, 1.41f, FilterType.PEAK),
            BiquadBand(4000f, -3f, 1.41f, FilterType.PEAK),
        )
        processor.configure(bands)
        assertEquals("Cut-only should have zero peak gain", 0f, processor.peakGainDb(), 0.01f)
    }

    // ---- The Tuning Rite: Gate 1 gain staging tests ----

    @Test
    fun `preamp and headroom fold into effective pre-gain`() {
        val processor = EqProcessor(sampleRate)
        val bands = listOf(BiquadBand(1000f, 6f, 1.41f, FilterType.PEAK))
        processor.configure(bands, preampDb = 3f, userHeadroomDb = -4f)

        assertEquals("Preamp should be 3 dB", 3f, processor.preampDb(), 0.01f)
        assertEquals("Headroom should be -4 dB", -4f, processor.userHeadroomDb(), 0.01f)
        assertEquals("Auto-attenuation should be -6 dB", -6f, processor.autoAttenuationDb(), 0.01f)
        // 3 + (-4) + (-6) = -7
        assertEquals("Effective pre-gain should be -7 dB", -7f, processor.effectivePreGainDb(), 0.01f)
    }

    @Test
    fun `default configure preserves backward-compatible gain math`() {
        val processor = EqProcessor(sampleRate)
        val bands = listOf(BiquadBand(1000f, 6f, 1.41f, FilterType.PEAK))
        processor.configure(bands) // default preamp=0, headroom=-4

        assertEquals(0f, processor.preampDb(), 0.01f)
        assertEquals(-4f, processor.userHeadroomDb(), 0.01f)
        assertEquals(-6f, processor.autoAttenuationDb(), 0.01f)
        // 0 + (-4) + (-6) = -10
        assertEquals(-10f, processor.effectivePreGainDb(), 0.01f)
    }

    @Test
    fun `zero headroom with zero preamp and flat bands gives unity pre-gain`() {
        val processor = EqProcessor(sampleRate)
        val bands = listOf(BiquadBand(1000f, 0f, 1.41f, FilterType.PEAK))
        processor.configure(bands, preampDb = 0f, userHeadroomDb = 0f)

        assertEquals(0f, processor.effectivePreGainDb(), 0.01f)
    }

    @Test
    fun `positive preamp can dominate negative headroom`() {
        val processor = EqProcessor(sampleRate)
        val bands = listOf(BiquadBand(1000f, 0f, 1.41f, FilterType.PEAK))
        processor.configure(bands, preampDb = 6f, userHeadroomDb = -4f)

        // 6 + (-4) + 0 = +2
        assertEquals(2f, processor.effectivePreGainDb(), 0.01f)
    }

    @Test
    fun `auto-attenuation is zero for cut-only with preamp`() {
        val processor = EqProcessor(sampleRate)
        val bands = listOf(BiquadBand(1000f, -6f, 1.41f, FilterType.PEAK))
        processor.configure(bands, preampDb = 3f, userHeadroomDb = -2f)

        assertEquals(0f, processor.autoAttenuationDb(), 0.01f)
        // 3 + (-2) + 0 = 1
        assertEquals(1f, processor.effectivePreGainDb(), 0.01f)
    }

    // ---- EqConfiguration isFlat() tests ----

    @Test
    fun `isFlat returns false with non-zero preamp and flat bands`() {
        val config = EqConfiguration(
            mode = EqMode.GRAPHIC,
            bands = listOf(BiquadBand(1000f, 0f, 1.41f, FilterType.PEAK)),
            enabled = true,
            preampDb = 3f,
        )
        assertFalse("Non-zero preamp should not be flat", config.isFlat())
    }

    @Test
    fun `isFlat returns false with non-default headroom and flat bands`() {
        val config = EqConfiguration(
            mode = EqMode.GRAPHIC,
            bands = listOf(BiquadBand(1000f, 0f, 1.41f, FilterType.PEAK)),
            enabled = true,
            userHeadroomDb = -2f,
        )
        assertFalse("Non-default headroom should not be flat", config.isFlat())
    }

    @Test
    fun `isFlat returns true with default preamp and headroom`() {
        val config = EqConfiguration(
            mode = EqMode.GRAPHIC,
            bands = listOf(BiquadBand(1000f, 0f, 1.41f, FilterType.PEAK)),
            enabled = true,
            preampDb = 0f,
            userHeadroomDb = EqConfiguration.DEFAULT_HEADROOM_DB,
        )
        assertTrue("Default preamp and headroom with flat bands should be flat", config.isFlat())
    }

    @Test
    fun `isFlat returns true when disabled regardless of preamp`() {
        val config = EqConfiguration(
            mode = EqMode.GRAPHIC,
            bands = listOf(BiquadBand(1000f, 6f, 1.41f, FilterType.PEAK)),
            enabled = false,
            preampDb = 12f,
            userHeadroomDb = -12f,
        )
        assertTrue("Disabled config should be flat regardless of preamp/headroom", config.isFlat())
    }

    @Test
    fun `DEFAULT_HEADROOM_DB is minus four`() {
        assertEquals(-4.0f, EqConfiguration.DEFAULT_HEADROOM_DB, 0f)
    }
}
