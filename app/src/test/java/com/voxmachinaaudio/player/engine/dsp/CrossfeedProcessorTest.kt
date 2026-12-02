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
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.pow
import kotlin.math.sqrt

/**
 * Tests for [CrossfeedProcessor] — Bauer BS2B crossfeed algorithm.
 *
 * Verifies coefficient computation, signal flow (lowpass + highboost + mix),
 * mono passthrough, reset behavior, and preset-specific gain characteristics.
 *
 * Temple of Correction Phase B.
 */
class CrossfeedProcessorTest {

    // ---- Coefficient sanity ----

    @Test
    fun `LOW preset at 44100 Hz produces valid coefficients`() {
        // Construct and process a single frame to verify no crash
        val proc = CrossfeedProcessor(44100, CrossfeedPreset.LOW)
        val buf = floatArrayOf(1.0f, 0.0f)
        proc.process(buf, 2)
        // After one sample of L=1 R=0:
        // L_out = hiL + loR. loR should be ~0 (no R input). hiL should be close to 1.
        assertTrue("Left output should be positive after L=1 impulse", buf[0] > 0.0f)
        // R_out = hiR + loL. loL should bleed some L energy into R.
        assertTrue("Right output should have crossfeed bleed from left", buf[1] > 0.0f)
    }

    @Test
    fun `MEDIUM preset at 44100 Hz produces valid coefficients`() {
        val proc = CrossfeedProcessor(44100, CrossfeedPreset.MEDIUM)
        val buf = floatArrayOf(1.0f, 0.0f)
        proc.process(buf, 2)
        assertTrue("Left output positive", buf[0] > 0.0f)
        assertTrue("Right output has crossfeed", buf[1] > 0.0f)
    }

    @Test
    fun `HIGH preset at 44100 Hz produces valid coefficients`() {
        val proc = CrossfeedProcessor(44100, CrossfeedPreset.HIGH)
        val buf = floatArrayOf(1.0f, 0.0f)
        proc.process(buf, 2)
        assertTrue("Left output positive", buf[0] > 0.0f)
        assertTrue("Right output has crossfeed", buf[1] > 0.0f)
    }

    @Test
    fun `coefficients scale with sample rate`() {
        // Higher sample rate → the lowpass filter has a higher x (slower decay)
        // → less crossfeed per sample at higher rates, but same steady-state
        val proc44 = CrossfeedProcessor(44100, CrossfeedPreset.MEDIUM)
        val proc96 = CrossfeedProcessor(96000, CrossfeedPreset.MEDIUM)

        // Process same impulse (L=1, R=0) for both
        val buf44 = floatArrayOf(1.0f, 0.0f)
        val buf96 = floatArrayOf(1.0f, 0.0f)
        proc44.process(buf44, 2)
        proc96.process(buf96, 2)

        // At higher sample rate, single-sample crossfeed bleed should be LESS
        // (filter has lower cutoff relative to Nyquist → slower response)
        assertTrue(
            "96 kHz should have less per-sample crossfeed than 44.1 kHz",
            buf96[1] < buf44[1],
        )
    }

    // ---- Signal flow ----

    @Test
    fun `silence in silence out`() {
        val proc = CrossfeedProcessor(44100, CrossfeedPreset.MEDIUM)
        val buf = FloatArray(200) // 100 frames of silence
        proc.process(buf, 200)
        for (s in buf) {
            assertEquals("Silent input should produce silent output", 0.0f, s, 1e-10f)
        }
    }

    @Test
    fun `left impulse bleeds into right channel`() {
        val proc = CrossfeedProcessor(44100, CrossfeedPreset.MEDIUM)
        // Single frame: L=1.0, R=0.0
        val buf = floatArrayOf(1.0f, 0.0f)
        proc.process(buf, 2)
        // R output should have nonzero crossfeed from L via the lowpass path
        assertTrue("Right channel should receive crossfeed", buf[1] > 0.001f)
    }

    @Test
    fun `right impulse bleeds into left channel`() {
        val proc = CrossfeedProcessor(44100, CrossfeedPreset.MEDIUM)
        val buf = floatArrayOf(0.0f, 1.0f)
        proc.process(buf, 2)
        assertTrue("Left channel should receive crossfeed", buf[0] > 0.001f)
    }

    @Test
    fun `higher preset attenuates direct channel more at steady state`() {
        // With output normalization, the steady-state crossfeed bleed (R_out)
        // converges to 1.0 for ALL presets. The observable difference is in the
        // direct channel: higher crossfeed → more energy shifted to the opposite
        // channel → direct channel (L_out) is more attenuated. At DC steady
        // state for L=1, R=0: L_out = (1-G)/G — smaller (more negative) for
        // larger G.
        val procLow = CrossfeedProcessor(44100, CrossfeedPreset.LOW)
        val procHigh = CrossfeedProcessor(44100, CrossfeedPreset.HIGH)

        val frames = 10000
        val bufLow = FloatArray(frames * 2)
        val bufHigh = FloatArray(frames * 2)
        for (f in 0 until frames) {
            bufLow[f * 2] = 1.0f; bufLow[f * 2 + 1] = 0.0f
            bufHigh[f * 2] = 1.0f; bufHigh[f * 2 + 1] = 0.0f
        }
        procLow.process(bufLow, frames * 2)
        procHigh.process(bufHigh, frames * 2)

        val lOutLow = bufLow[(frames - 1) * 2]
        val lOutHigh = bufHigh[(frames - 1) * 2]

        // HIGH preset should attenuate the direct channel MORE than LOW
        assertTrue(
            "HIGH preset direct channel ($lOutHigh) should be more attenuated than LOW ($lOutLow)",
            lOutHigh < lOutLow,
        )
    }

    @Test
    fun `mono signal passes through equal L and R after convergence`() {
        // Mono signal (L == R) should remain balanced after crossfeed
        // because the crossfeed is symmetric
        val proc = CrossfeedProcessor(44100, CrossfeedPreset.MEDIUM)
        val frames = 1000
        val buf = FloatArray(frames * 2)
        for (f in 0 until frames) {
            buf[f * 2] = 0.5f
            buf[f * 2 + 1] = 0.5f
        }
        proc.process(buf, frames * 2)

        // After convergence, L and R should be identical
        val lastL = buf[(frames - 1) * 2]
        val lastR = buf[(frames - 1) * 2 + 1]
        assertEquals(
            "Mono signal should remain balanced after crossfeed",
            lastL, lastR, 1e-6f,
        )
    }

    @Test
    fun `stereo signal preserves energy approximately`() {
        // Crossfeed should not dramatically change the overall energy
        val proc = CrossfeedProcessor(44100, CrossfeedPreset.MEDIUM)
        val frames = 4096
        val buf = FloatArray(frames * 2)
        // Generate a simple stereo test signal: sine on L, different sine on R
        for (f in 0 until frames) {
            buf[f * 2] = kotlin.math.sin(2.0 * kotlin.math.PI * 440.0 * f / 44100.0).toFloat()
            buf[f * 2 + 1] = kotlin.math.sin(2.0 * kotlin.math.PI * 880.0 * f / 44100.0).toFloat()
        }

        // Compute RMS before
        val rmsBefore = computeRms(buf)

        proc.process(buf, frames * 2)

        // Compute RMS after
        val rmsAfter = computeRms(buf)

        // Energy should be within ~3 dB (crossfeed redistributes but doesn't
        // dramatically amplify or attenuate)
        val ratio = rmsAfter / rmsBefore
        assertTrue("Energy ratio should be > 0.5 (within ~6 dB)", ratio > 0.5)
        assertTrue("Energy ratio should be < 2.0 (within ~6 dB)", ratio < 2.0)
    }

    // ---- Mono passthrough ----

    @Test
    fun `mono channel count skips processing`() {
        val proc = CrossfeedProcessor(44100, CrossfeedPreset.MEDIUM, channelCount = 1)
        val original = floatArrayOf(0.5f, 0.3f, -0.2f, 0.8f)
        val buf = original.copyOf()
        proc.process(buf, 4)
        assertArrayEquals("Mono should pass through unmodified", original, buf, 0.0f)
    }

    // ---- Reset ----

    @Test
    fun `resetState clears filter memory`() {
        val proc = CrossfeedProcessor(44100, CrossfeedPreset.MEDIUM)

        // Process some audio to build up filter state
        val warmup = FloatArray(200)
        for (i in warmup.indices step 2) { warmup[i] = 1.0f }
        proc.process(warmup, 200)

        // Reset
        proc.resetState()

        // Process the same impulse as a fresh processor
        val fresh = CrossfeedProcessor(44100, CrossfeedPreset.MEDIUM)
        val bufReset = floatArrayOf(1.0f, 0.0f)
        val bufFresh = floatArrayOf(1.0f, 0.0f)
        proc.process(bufReset, 2)
        fresh.process(bufFresh, 2)

        assertEquals("Reset processor should match fresh (L)", bufFresh[0], bufReset[0], 1e-6f)
        assertEquals("Reset processor should match fresh (R)", bufFresh[1], bufReset[1], 1e-6f)
    }

    // ---- Steady-state gain verification ----

    @Test
    fun `steady state DC gain matches expected normalized crossfeed level for MEDIUM preset`() {
        // For a DC signal with L=1, R=0, the lowpass crossfeed path converges
        // to G at steady state. With output normalization (1/G), R_out converges
        // to G * (1/G) = 1.0 — the worst-case output is bounded to unity.
        val proc = CrossfeedProcessor(44100, CrossfeedPreset.MEDIUM)
        val frames = 10000
        val buf = FloatArray(frames * 2)
        for (f in 0 until frames) {
            buf[f * 2] = 1.0f
            buf[f * 2 + 1] = 0.0f
        }
        proc.process(buf, frames * 2)

        // After convergence, R_out should be 1.0 (normalized worst-case)
        val rOut = buf[(frames - 1) * 2 + 1].toDouble()
        assertEquals(
            "Steady-state R output for L=1 DC should be 1.0 after normalization",
            1.0, rOut, 0.01,
        )
    }

    // ---- Edge cases ----

    @Test
    fun `empty buffer is no-op`() {
        val proc = CrossfeedProcessor(44100, CrossfeedPreset.MEDIUM)
        val buf = FloatArray(0)
        proc.process(buf, 0) // should not crash
    }

    @Test
    fun `single sample count of 1 is no-op for stereo`() {
        val proc = CrossfeedProcessor(44100, CrossfeedPreset.MEDIUM)
        val buf = floatArrayOf(1.0f)
        proc.process(buf, 1) // sampleCount < 2 → early return
        assertEquals("Single sample should be untouched", 1.0f, buf[0], 0.0f)
    }

    // ---- Helpers ----

    private fun computeRms(buf: FloatArray): Double {
        var sum = 0.0
        for (s in buf) sum += s.toDouble() * s.toDouble()
        return sqrt(sum / buf.size)
    }
}
