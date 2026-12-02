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
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Tests for biquad coefficient computation (Audio EQ Cookbook).
 * Verifies all 5 filter types produce valid, non-zero coefficients.
 */
class BiquadCoefficientsTest {

    private val sampleRate = 48000

    @Test
    fun `PEAK filter - coefficients are non-trivial for positive gain`() {
        val band = BiquadBand(1000f, 6f, 1.41f, FilterType.PEAK)
        val c = BiquadCoefficients.compute(band, sampleRate)
        assertTrue("b0 should differ from 1", c.b0 != 1f)
        assertTrue("a1 should be non-zero", c.a1 != 0f)
    }

    @Test
    fun `PEAK filter - zero gain produces unity`() {
        val band = BiquadBand(1000f, 0f, 1.41f, FilterType.PEAK)
        val c = BiquadCoefficients.compute(band, sampleRate)
        assertEquals(BiquadCoefficients.UNITY, c)
    }

    @Test
    fun `PEAK filter - negative gain produces cut`() {
        val band = BiquadBand(1000f, -6f, 1.41f, FilterType.PEAK)
        val c = BiquadCoefficients.compute(band, sampleRate)
        assertTrue("b0 should be less than 1 for cut", c.b0 < 1f)
    }

    @Test
    fun `LOW_SHELF filter - produces valid coefficients`() {
        val band = BiquadBand(200f, 6f, 0.71f, FilterType.LOW_SHELF)
        val c = BiquadCoefficients.compute(band, sampleRate)
        assertTrue("b0 should differ from 1", c.b0 != 1f)
        assertTrue("a1 should be non-zero", c.a1 != 0f)
    }

    @Test
    fun `HIGH_SHELF filter - produces valid coefficients`() {
        val band = BiquadBand(8000f, 6f, 0.71f, FilterType.HIGH_SHELF)
        val c = BiquadCoefficients.compute(band, sampleRate)
        assertTrue("b0 should differ from 1", c.b0 != 1f)
    }

    @Test
    fun `HIGH_PASS filter - produces valid coefficients`() {
        val band = BiquadBand(80f, 0f, 0.71f, FilterType.HIGH_PASS)
        val c = BiquadCoefficients.compute(band, sampleRate)
        assertTrue("b0 should be positive", c.b0 > 0f)
        assertTrue("b1 should be negative for HP", c.b1 < 0f)
    }

    @Test
    fun `LOW_PASS filter - produces valid coefficients`() {
        val band = BiquadBand(16000f, 0f, 0.71f, FilterType.LOW_PASS)
        val c = BiquadCoefficients.compute(band, sampleRate)
        assertTrue("b0 should be positive", c.b0 > 0f)
        assertTrue("b1 should be positive for LP", c.b1 > 0f)
    }

    @Test
    fun `disabled band produces unity`() {
        val band = BiquadBand(1000f, 6f, 1.41f, FilterType.PEAK, enabled = false)
        val c = BiquadCoefficients.compute(band, sampleRate)
        assertEquals(BiquadCoefficients.UNITY, c)
    }

    @Test
    fun `frequency clamped to Nyquist`() {
        val band = BiquadBand(30000f, 6f, 1.0f, FilterType.PEAK)
        val c = BiquadCoefficients.compute(band, sampleRate)
        // Should not produce NaN or Inf
        assertTrue("b0 must be finite", c.b0.isFinite())
        assertTrue("a1 must be finite", c.a1.isFinite())
    }

    @Test
    fun `very low frequency is valid`() {
        val band = BiquadBand(20f, 6f, 1.0f, FilterType.PEAK)
        val c = BiquadCoefficients.compute(band, sampleRate)
        assertTrue("b0 must be finite", c.b0.isFinite())
    }

    @Test
    fun `extreme Q values produce finite coefficients`() {
        val lowQ = BiquadBand(1000f, 6f, 0.1f, FilterType.PEAK)
        val highQ = BiquadBand(1000f, 6f, 10f, FilterType.PEAK)
        val cLow = BiquadCoefficients.compute(lowQ, sampleRate)
        val cHigh = BiquadCoefficients.compute(highQ, sampleRate)
        assertTrue("Low Q b0 must be finite", cLow.b0.isFinite())
        assertTrue("High Q b0 must be finite", cHigh.b0.isFinite())
    }
}
