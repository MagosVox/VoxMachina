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

    /** A custom voicing carried beside every named preset; the preset must ignore it. */
    private val carried = CrossfeedVoicing.of(1700, 125)

    // ---- Coefficient sanity ----

    @Test
    fun `LOW preset at 44100 Hz produces valid coefficients`() {
        // Construct and process a single frame to verify no crash
        val proc = CrossfeedProcessor(44100, CrossfeedPreset.LOW, carried)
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
        val proc = CrossfeedProcessor(44100, CrossfeedPreset.MEDIUM, carried)
        val buf = floatArrayOf(1.0f, 0.0f)
        proc.process(buf, 2)
        assertTrue("Left output positive", buf[0] > 0.0f)
        assertTrue("Right output has crossfeed", buf[1] > 0.0f)
    }

    @Test
    fun `HIGH preset at 44100 Hz produces valid coefficients`() {
        val proc = CrossfeedProcessor(44100, CrossfeedPreset.HIGH, carried)
        val buf = floatArrayOf(1.0f, 0.0f)
        proc.process(buf, 2)
        assertTrue("Left output positive", buf[0] > 0.0f)
        assertTrue("Right output has crossfeed", buf[1] > 0.0f)
    }

    @Test
    fun `coefficients scale with sample rate`() {
        // Higher sample rate → the lowpass filter has a higher x (slower decay)
        // → less crossfeed per sample at higher rates, but same steady-state
        val proc44 = CrossfeedProcessor(44100, CrossfeedPreset.MEDIUM, carried)
        val proc96 = CrossfeedProcessor(96000, CrossfeedPreset.MEDIUM, carried)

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
        val proc = CrossfeedProcessor(44100, CrossfeedPreset.MEDIUM, carried)
        val buf = FloatArray(200) // 100 frames of silence
        proc.process(buf, 200)
        for (s in buf) {
            assertEquals("Silent input should produce silent output", 0.0f, s, 1e-10f)
        }
    }

    @Test
    fun `left impulse bleeds into right channel`() {
        val proc = CrossfeedProcessor(44100, CrossfeedPreset.MEDIUM, carried)
        // Single frame: L=1.0, R=0.0
        val buf = floatArrayOf(1.0f, 0.0f)
        proc.process(buf, 2)
        // R output should have nonzero crossfeed from L via the lowpass path
        assertTrue("Right channel should receive crossfeed", buf[1] > 0.001f)
    }

    @Test
    fun `right impulse bleeds into left channel`() {
        val proc = CrossfeedProcessor(44100, CrossfeedPreset.MEDIUM, carried)
        val buf = floatArrayOf(0.0f, 1.0f)
        proc.process(buf, 2)
        assertTrue("Left channel should receive crossfeed", buf[0] > 0.001f)
    }

    /**
     * TA1 (what tested): Drives a DC left-only signal (L=1, R=0) for 10000 frames through LOW and
     *   HIGH at 44.1 kHz and compares the last frame's outputs; asserts HIGH's left (direct) output
     *   is smaller and HIGH's right (far) output is larger than LOW's.
     *
     * TA2 (user-observable): A bass note panned hard left sounds more centred (the left ear loses
     *   more of it, the right ear gains more) at Strong than at Subtle; Strong is the stronger crossfeed.
     *
     * TA3 (semantics): Preserves the preset order of the libbs2b derivation: a smaller feed figure
     *   (HIGH, 4.5 dB) is a stronger crossfeed than a larger one (LOW, 9.5 dB), so the direct
     *   channel keeps less of its level. The exact levels are held by Bs2bReferenceTest.
     */
    @Test
    fun `higher preset attenuates direct channel more at steady state`() {
        // At DC for L=1, R=0 the direct channel settles at the near-ear level and the opposite
        // channel at the far-ear level; the near-minus-far difference equals the feed figure in dB.
        // Strong (smaller figure) shifts more energy to the far ear, so its near-ear level is lower.
        val procLow = CrossfeedProcessor(44100, CrossfeedPreset.LOW, carried)
        val procHigh = CrossfeedProcessor(44100, CrossfeedPreset.HIGH, carried)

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
        // ...and the far ear gains more of it.
        assertTrue(
            "HIGH preset far channel should carry more than LOW",
            bufHigh[(frames - 1) * 2 + 1] > bufLow[(frames - 1) * 2 + 1],
        )
    }

    @Test
    fun `mono signal passes through equal L and R after convergence`() {
        // Mono signal (L == R) should remain balanced after crossfeed
        // because the crossfeed is symmetric
        val proc = CrossfeedProcessor(44100, CrossfeedPreset.MEDIUM, carried)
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
        val proc = CrossfeedProcessor(44100, CrossfeedPreset.MEDIUM, carried)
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
        val proc = CrossfeedProcessor(44100, CrossfeedPreset.MEDIUM, carried, channelCount = 1)
        val original = floatArrayOf(0.5f, 0.3f, -0.2f, 0.8f)
        val buf = original.copyOf()
        proc.process(buf, 4)
        assertArrayEquals("Mono should pass through unmodified", original, buf, 0.0f)
    }

    // ---- Reset ----

    @Test
    fun `resetState clears filter memory`() {
        val proc = CrossfeedProcessor(44100, CrossfeedPreset.MEDIUM, carried)

        // Process some audio to build up filter state
        val warmup = FloatArray(200)
        for (i in warmup.indices step 2) { warmup[i] = 1.0f }
        proc.process(warmup, 200)

        // Reset
        proc.resetState()

        // Process the same impulse as a fresh processor
        val fresh = CrossfeedProcessor(44100, CrossfeedPreset.MEDIUM, carried)
        val bufReset = floatArrayOf(1.0f, 0.0f)
        val bufFresh = floatArrayOf(1.0f, 0.0f)
        proc.process(bufReset, 2)
        fresh.process(bufFresh, 2)

        assertEquals("Reset processor should match fresh (L)", bufFresh[0], bufReset[0], 1e-6f)
        assertEquals("Reset processor should match fresh (R)", bufFresh[1], bufReset[1], 1e-6f)
    }

    // ---- Steady-state gain verification ----

    /**
     * TA1 (what tested): Drives a DC left-only signal (L=1, R=0) for 10000 frames through MEDIUM
     *   at 44.1 kHz; asserts the last frame's right output equals the independent reference's far-ear
     *   DC level and its left output the near-ear level, that the near-minus-far difference is the
     *   6.0 dB feed figure, and that the far ear is in phase (positive) with the source.
     *
     * TA2 (user-observable): Bass panned hard to one side reaches the other ear a little quieter than
     *   the near ear (6 dB at Natural) and not inverted, as the reference crossfeed specifies; it is
     *   no longer swapped to the far ear at full level.
     *
     * TA3 (semantics): Preserves the libbs2b derivation (feed level = near-minus-far bass level) as
     *   restated in Bs2bReference; the far channel is NOT normalised to unity.
     */
    @Test
    fun `steady state DC levels match the reference near and far ear for MEDIUM preset`() {
        val proc = CrossfeedProcessor(44100, CrossfeedPreset.MEDIUM, carried)
        val frames = 10000
        val buf = FloatArray(frames * 2)
        for (f in 0 until frames) {
            buf[f * 2] = 1.0f
            buf[f * 2 + 1] = 0.0f
        }
        proc.process(buf, frames * 2)

        val nearOut = buf[(frames - 1) * 2].toDouble()
        val farOut = buf[(frames - 1) * 2 + 1].toDouble()
        val ref = Bs2bReference.magnitudes(700.0, 6.0, 44100, 0.0)
        assertEquals("Near-ear DC level", ref.near, nearOut, 1e-4)
        assertEquals("Far-ear DC level", ref.far, farOut, 1e-4)
        assertTrue("Far ear must be in phase with the source, got $farOut", farOut > 0.0)
        assertEquals(
            "Near minus far bass level equals the feed figure",
            6.0, Bs2bReference.db(nearOut / farOut), 0.01,
        )
    }

    // ---- Edge cases ----

    @Test
    fun `empty buffer is no-op`() {
        val proc = CrossfeedProcessor(44100, CrossfeedPreset.MEDIUM, carried)
        val buf = FloatArray(0)
        proc.process(buf, 0) // should not crash
    }

    @Test
    fun `single sample count of 1 is no-op for stereo`() {
        val proc = CrossfeedProcessor(44100, CrossfeedPreset.MEDIUM, carried)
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

    // ---- Custom voicing ----

    /**
     * TA1 (what tested): Builds a CUSTOM processor at 700 Hz / 6.0 dB and a MEDIUM processor beside an
     *   unrelated carried voicing, runs the same noise through both and asserts equal output; then runs a
     *   CUSTOM processor at 300 Hz / 15.0 dB and asserts its output differs from MEDIUM's.
     *
     * TA2 (user-observable): Dialling Custom to a preset's own numbers sounds exactly like that preset, and
     *   moving the numbers changes the sound.
     *
     * TA3 (semantics): Preserves that the processor runs the resolved voicing only: preset identity adds
     *   nothing to the arithmetic beyond selecting the numbers.
     */
    @Test
    fun `custom at a preset's numbers sounds as the preset and other numbers differ`() {
        val rng = java.util.Random(7)
        val noise = FloatArray(2000) { (rng.nextDouble() * 1.6 - 0.8).toFloat() }
        val medium = noise.copyOf()
        CrossfeedProcessor(44100, CrossfeedPreset.MEDIUM, carried).process(medium, medium.size)
        val sameNumbers = noise.copyOf()
        CrossfeedProcessor(44100, CrossfeedPreset.CUSTOM, CrossfeedVoicing.of(700, 60)).process(sameNumbers, sameNumbers.size)
        assertArrayEquals(medium, sameNumbers, 0f)
        val other = noise.copyOf()
        CrossfeedProcessor(44100, CrossfeedPreset.CUSTOM, CrossfeedVoicing.of(300, 150)).process(other, other.size)
        assertTrue("different numbers must change the output", !medium.contentEquals(other))
    }
}
