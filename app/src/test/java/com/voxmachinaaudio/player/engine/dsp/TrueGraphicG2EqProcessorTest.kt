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
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin

/**
 * Rite of the True Graphic — G2 EQ-stage integration tests.
 *
 * JVM-only contract surface (per Decision R5: graphic-mode FIR rendering in JVM tests
 * routes through the G3.B reference artifact, NOT through EqProcessor's fallback).
 * These tests cover the API-level mode-switch contracts that hold regardless of
 * whether the native engine or the Kotlin biquad fallback is active in this JVM.
 *
 * What is verified at this layer:
 *   - Mode-flip via [EqProcessor.configure] does not crash.
 *   - Flat-predicate ([EqProcessor.isFlat]) is mode-blind: it inspects the configured
 *     band table (TG.3 — pre-synthesis predicate matching [EqConfiguration.isFlat]).
 *   - resetState() across both modes does not throw and leaves the processor in a
 *     usable state (R6 mode-switch state hygiene at the API contract level).
 *   - configure(...) accepts both [EqMode.GRAPHIC] and [EqMode.PARAMETRIC] without
 *     throwing — the engine-level mode dispatch is part of the public contract.
 *
 * Test attestation per [Doctrine/test_attestation_charter.md]:
 *   TA1 (what it tests): the public API surface of EqProcessor's mode-aware
 *     configure/isFlat/resetState lifecycle.
 *   TA2 (user-observable behavior protected): EQ stage transitions between graphic
 *     and parametric modes during playback do not crash, do not corrupt audio, and
 *     report flat-state truthfully so the chain-membership gate works in either mode.
 *   TA3 (semantics preserved): TG.3 (band-table flat predicate is mode-blind);
 *     R6 (resetState clears both sub-engines uniformly); processor remains usable
 *     after a mode switch (no instance-level state corruption).
 *
 * NOT verified here (out of G2 scope; G3 deliverables):
 *   - FIR synthesis numerical correctness — covered by G3.B against the pure-math
 *     reference artifact.
 *   - Hardware glitch-free mode-switch — covered by G3.C on TC44Grip.
 */
class TrueGraphicG2EqProcessorTest {

    private val sampleRate = 48000

    private fun generateSine(frequencyHz: Float, frames: Int, channels: Int = 2): FloatArray {
        val buffer = FloatArray(frames * channels)
        for (frame in 0 until frames) {
            val s = 0.5f * sin(2.0 * PI * frequencyHz * frame / sampleRate).toFloat()
            for (ch in 0 until channels) buffer[frame * channels + ch] = s
        }
        return buffer
    }

    @Test
    fun `configure accepts EqMode_PARAMETRIC without crashing`() {
        // TA1: parametric mode is the legacy path; mode parameter must not perturb it.
        val processor = EqProcessor(sampleRate)
        val bands = listOf(
            BiquadBand(1000f, 3f, 1.41f, FilterType.PEAK),
            BiquadBand(4000f, -2f, 1.41f, FilterType.PEAK),
        )
        processor.configure(bands, userHeadroomDb = 0f, mode = EqMode.PARAMETRIC)
        val buf = generateSine(1000f, 256)
        processor.process(buf, buf.size)
        // Buffer should be finite (no NaN/Inf from a corrupt configure).
        for (s in buf) assertTrue("PARAMETRIC produced non-finite sample", s.isFinite())
        processor.destroy()
    }

    @Test
    fun `configure accepts EqMode_GRAPHIC without crashing`() {
        // TA1: graphic mode is the new G2 path; engine-level mode dispatch must not crash
        // even on the JVM-fallback path (which routes graphic through the legacy biquad
        // fallback per Decision R5 — there is no Kotlin FIR fallback). What this asserts
        // is the API-level mode plumbing: configure(GRAPHIC) returns, process() runs.
        val processor = EqProcessor(sampleRate)
        val bands = listOf(
            BiquadBand(1000f, 0f, 1.41f, FilterType.PEAK),
            BiquadBand(4000f, 0f, 1.41f, FilterType.PEAK),
        )
        processor.configure(bands, userHeadroomDb = 0f, mode = EqMode.GRAPHIC)
        val buf = generateSine(1000f, 256)
        processor.process(buf, buf.size)
        for (s in buf) assertTrue("GRAPHIC produced non-finite sample", s.isFinite())
        processor.destroy()
    }

    @Test
    fun `mode switch GRAPHIC to PARAMETRIC then back does not crash`() {
        // TA2: G3.C hardware test will verify audible discontinuity; here we verify
        // the API contract that successive mode flips (user toggling mode mid-session)
        // do not throw and the processor remains usable.
        // R6: resetState across both engines is the inactive-engine hygiene contract.
        val processor = EqProcessor(sampleRate)
        val bands = listOf(
            BiquadBand(1000f, 3f, 1.41f, FilterType.PEAK),
        )

        processor.configure(bands, userHeadroomDb = 0f, mode = EqMode.GRAPHIC)
        var buf = generateSine(1000f, 256)
        processor.process(buf, buf.size)

        processor.configure(bands, userHeadroomDb = 0f, mode = EqMode.PARAMETRIC)
        buf = generateSine(1000f, 256)
        processor.process(buf, buf.size)

        processor.configure(bands, userHeadroomDb = 0f, mode = EqMode.GRAPHIC)
        buf = generateSine(1000f, 256)
        processor.process(buf, buf.size)

        for (s in buf) assertTrue("Mode-flip cycle produced non-finite sample", s.isFinite())
        processor.destroy()
    }

    @Test
    fun `isFlat reports true for zero-gain band table in PARAMETRIC mode`() {
        // TA3 / TG.3: mode-blind pre-synthesis predicate.
        val processor = EqProcessor(sampleRate)
        val bands = listOf(
            BiquadBand(1000f, 0f, 1.41f, FilterType.PEAK),
            BiquadBand(4000f, 0f, 1.41f, FilterType.PEAK),
        )
        processor.configure(bands, userHeadroomDb = 0f, mode = EqMode.PARAMETRIC)
        assertTrue("PARAMETRIC: zero-gain band table must report flat", processor.isFlat())
        processor.destroy()
    }

    @Test
    fun `isFlat reports true for zero-gain band table in GRAPHIC mode`() {
        // TA3 / TG.3: graphic-mode flat predicate must match parametric-mode. The
        // synthesized FIR for an all-zero band table is mathematically a unity impulse
        // (and the engine takes the identity-impulse short-circuit in this case), but
        // the predicate must report flat regardless of synthesized-tap precision.
        val processor = EqProcessor(sampleRate)
        val bands = listOf(
            BiquadBand(1000f, 0f, 1.41f, FilterType.PEAK),
            BiquadBand(4000f, 0f, 1.41f, FilterType.PEAK),
        )
        processor.configure(bands, userHeadroomDb = 0f, mode = EqMode.GRAPHIC)
        assertTrue("GRAPHIC: zero-gain band table must report flat (TG.3 mode-blind)",
            processor.isFlat())
        processor.destroy()
    }

    @Test
    fun `isFlat reports false for non-zero band gain in either mode`() {
        // TA3 / TG.3: positive cross-check for the predicate.
        val processor = EqProcessor(sampleRate)
        val bands = listOf(
            BiquadBand(1000f, 3f, 1.41f, FilterType.PEAK),
        )
        processor.configure(bands, userHeadroomDb = 0f, mode = EqMode.GRAPHIC)
        assertFalse("GRAPHIC: +3 dB band must NOT report flat", processor.isFlat())
        processor.configure(bands, userHeadroomDb = 0f, mode = EqMode.PARAMETRIC)
        assertFalse("PARAMETRIC: +3 dB band must NOT report flat", processor.isFlat())
        processor.destroy()
    }

    @Test
    fun `resetState after mode switch does not throw`() {
        // TA3 / R6: resetState must clear BOTH sub-engines uniformly. At the JVM API
        // level we verify it does not throw and the processor remains usable for
        // subsequent process() calls; the underlying state-clearing is exercised by
        // G3.C hardware testing.
        val processor = EqProcessor(sampleRate)
        val bands = listOf(
            BiquadBand(1000f, 3f, 1.41f, FilterType.PEAK),
        )
        processor.configure(bands, userHeadroomDb = 0f, mode = EqMode.GRAPHIC)
        processor.resetState()
        processor.configure(bands, userHeadroomDb = 0f, mode = EqMode.PARAMETRIC)
        processor.resetState()

        // Processor is still usable after the back-to-back resetState across modes.
        val buf = generateSine(1000f, 256)
        processor.process(buf, buf.size)
        for (s in buf) assertTrue("resetState left processor non-functional", s.isFinite())
        processor.destroy()
    }

    @Test
    fun `default mode parameter is PARAMETRIC for backwards compatibility`() {
        // TA1: pre-G2 callers omitted the mode parameter and got biquad-cascade behavior.
        // The default-arg must keep that contract so legacy tests / call sites
        // (SerializedHandleConcurrencyInstrumentedTest et al.) compile and behave the
        // same as before.
        val processor = EqProcessor(sampleRate)
        val bands = listOf(
            BiquadBand(1000f, 6f, 1.41f, FilterType.PEAK),
        )
        // No `mode` argument: default = PARAMETRIC.
        processor.configure(bands, userHeadroomDb = 0f)
        val buf = generateSine(1000f, 256)
        processor.process(buf, buf.size)

        // Compare against an explicit PARAMETRIC configure on a freshly-constructed
        // processor — the two paths should agree (same default-mode dispatch).
        val explicit = EqProcessor(sampleRate)
        explicit.configure(bands, userHeadroomDb = 0f, mode = EqMode.PARAMETRIC)
        val expected = generateSine(1000f, 256)
        explicit.process(expected, expected.size)

        // Allow float epsilon — both paths run the same biquad math but accumulate
        // through float-state machinery that is sensitive to ordering. 1e-3 absorbs
        // any minor variation while still catching gross divergence.
        for (i in buf.indices) {
            assertEquals("default-mode and explicit PARAMETRIC must agree at index $i",
                expected[i], buf[i], 1e-3f)
        }
        processor.destroy()
        explicit.destroy()
    }
}
