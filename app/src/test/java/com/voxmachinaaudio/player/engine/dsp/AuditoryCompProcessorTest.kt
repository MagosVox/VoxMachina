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
import kotlin.math.PI
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Tests for [AuditoryCompProcessor] — level-aware loudness compensation.
 *
 * Verifies flat passthrough at 80 dB SPL, bass/treble boost at lower
 * reference levels, midrange neutrality, gain scaling, silence behavior,
 * reset, and mono processing.
 *
 * Temple of Correction Phase C.
 */
class AuditoryCompProcessorTest {

    // ---- Flat at 80 dB SPL ----

    @Test
    fun `ref 80 dB produces flat output`() {
        val proc = AuditoryCompProcessor(44100, referenceLevelDb = 80f)
        val frames = 1024
        val buf = FloatArray(frames * 2)
        val original = FloatArray(frames * 2)
        // Generate a 1 kHz sine
        for (f in 0 until frames) {
            val sample = sin(2.0 * PI * 1000.0 * f / 44100.0).toFloat()
            buf[f * 2] = sample
            buf[f * 2 + 1] = sample
            original[f * 2] = sample
            original[f * 2 + 1] = sample
        }
        proc.process(buf, frames * 2)
        assertArrayEquals(
            "At 80 dB SPL, output should equal input (flat)",
            original, buf, 1e-6f,
        )
    }

    // ---- Bass boost at lower reference ----

    @Test
    fun `ref 60 dB boosts bass`() {
        val proc = AuditoryCompProcessor(44100, referenceLevelDb = 60f)
        val frames = 8192
        val buf = FloatArray(frames * 2)
        // Generate a 100 Hz sine (in the low shelf boost region)
        for (f in 0 until frames) {
            val sample = sin(2.0 * PI * 100.0 * f / 44100.0).toFloat()
            buf[f * 2] = sample
            buf[f * 2 + 1] = sample
        }
        val rmsInput = computeRms(buf)

        proc.process(buf, frames * 2)
        val rmsOutput = computeRms(buf)

        assertTrue(
            "100 Hz should be boosted at ref 60 dB (rmsOut=$rmsOutput > rmsIn=$rmsInput)",
            rmsOutput > rmsInput * 1.05,
        )
    }

    // ---- Treble boost at lower reference ----

    @Test
    fun `ref 60 dB boosts treble`() {
        val proc = AuditoryCompProcessor(44100, referenceLevelDb = 60f)
        val frames = 8192
        val buf = FloatArray(frames * 2)
        // Generate a 10 kHz sine (in the high shelf boost region)
        for (f in 0 until frames) {
            val sample = sin(2.0 * PI * 10000.0 * f / 44100.0).toFloat()
            buf[f * 2] = sample
            buf[f * 2 + 1] = sample
        }
        val rmsInput = computeRms(buf)

        proc.process(buf, frames * 2)
        val rmsOutput = computeRms(buf)

        assertTrue(
            "10 kHz should be boosted at ref 60 dB (rmsOut=$rmsOutput > rmsIn=$rmsInput)",
            rmsOutput > rmsInput * 1.02,
        )
    }

    // ---- Midrange neutrality ----

    @Test
    fun `ref 60 dB leaves midrange mostly flat`() {
        val proc = AuditoryCompProcessor(44100, referenceLevelDb = 60f)
        val frames = 8192
        val buf = FloatArray(frames * 2)
        // Generate a 1 kHz sine (midrange, between shelf frequencies)
        for (f in 0 until frames) {
            val sample = sin(2.0 * PI * 1000.0 * f / 44100.0).toFloat()
            buf[f * 2] = sample
            buf[f * 2 + 1] = sample
        }
        val rmsInput = computeRms(buf)

        proc.process(buf, frames * 2)
        val rmsOutput = computeRms(buf)

        val ratio = rmsOutput / rmsInput
        assertTrue(
            "1 kHz midrange should be close to unity (ratio=$ratio)",
            ratio in 0.85..1.15,
        )
    }

    // ---- Lower reference = more boost ----

    @Test
    fun `lower reference produces more boost`() {
        val proc50 = AuditoryCompProcessor(44100, referenceLevelDb = 50f)
        val proc70 = AuditoryCompProcessor(44100, referenceLevelDb = 70f)
        val frames = 8192

        // Generate a 100 Hz sine for both
        val buf50 = FloatArray(frames * 2)
        val buf70 = FloatArray(frames * 2)
        for (f in 0 until frames) {
            val sample = sin(2.0 * PI * 100.0 * f / 44100.0).toFloat()
            buf50[f * 2] = sample; buf50[f * 2 + 1] = sample
            buf70[f * 2] = sample; buf70[f * 2 + 1] = sample
        }

        proc50.process(buf50, frames * 2)
        proc70.process(buf70, frames * 2)

        val rms50 = computeRms(buf50)
        val rms70 = computeRms(buf70)

        assertTrue(
            "ref 50 should boost more than ref 70 (rms50=$rms50 > rms70=$rms70)",
            rms50 > rms70,
        )
    }

    // ---- Silence ----

    @Test
    fun `silence in silence out`() {
        val proc = AuditoryCompProcessor(44100, referenceLevelDb = 60f)
        val buf = FloatArray(200)
        proc.process(buf, 200)
        for (s in buf) {
            assertEquals("Silent input should produce silent output", 0.0f, s, 1e-10f)
        }
    }

    // ---- Reset ----

    @Test
    fun `reset clears state`() {
        val proc = AuditoryCompProcessor(44100, referenceLevelDb = 60f)

        // Process some audio to build up filter state
        val warmup = FloatArray(200)
        for (i in warmup.indices step 2) { warmup[i] = 1.0f }
        proc.process(warmup, 200)

        // Reset
        proc.resetState()

        // Process the same impulse as a fresh processor
        val fresh = AuditoryCompProcessor(44100, referenceLevelDb = 60f)
        val bufReset = floatArrayOf(1.0f, 0.0f)
        val bufFresh = floatArrayOf(1.0f, 0.0f)
        proc.process(bufReset, 2)
        fresh.process(bufFresh, 2)

        assertEquals("Reset processor should match fresh (L)", bufFresh[0], bufReset[0], 1e-6f)
        assertEquals("Reset processor should match fresh (R)", bufFresh[1], bufReset[1], 1e-6f)
    }

    // ---- Mono ----

    @Test
    fun `mono channel count processes normally`() {
        val proc = AuditoryCompProcessor(44100, referenceLevelDb = 60f, channelCount = 1)
        val frames = 4096
        val buf = FloatArray(frames)
        for (f in 0 until frames) {
            buf[f] = sin(2.0 * PI * 100.0 * f / 44100.0).toFloat()
        }
        val rmsInput = computeRms(buf)

        proc.process(buf, frames)
        val rmsOutput = computeRms(buf)

        // Should still boost bass at ref 60 dB, even for mono
        assertTrue(
            "Mono 100 Hz should be boosted at ref 60 dB",
            rmsOutput > rmsInput * 1.05,
        )
    }

    // ---- Helpers ----

    private fun computeRms(buf: FloatArray): Double {
        var sum = 0.0
        for (s in buf) sum += s.toDouble() * s.toDouble()
        return sqrt(sum / buf.size)
    }
}
