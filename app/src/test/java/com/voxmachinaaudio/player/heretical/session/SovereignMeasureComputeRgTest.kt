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

package com.voxmachinaaudio.player.heretical.session

import com.voxmachinaaudio.player.audio.ReplayGainMode
import com.voxmachinaaudio.player.audio.ReplayGainScalar
import com.voxmachinaaudio.player.audio.diagnostics.ReplayGainTagParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.pow

/**
 * Sovereign Measure — unit tests for the [computeRg] boundary logic.
 *
 * Tests the exact lambda body used in PlaybackService (reproduced here as [makeComputeRg])
 * to verify that heretical RG is now sourced from the track's own decoded tag primitives
 * rather than from covenant-seeded engine state.
 *
 * All cases are pure-function — no Android or engine dependencies.
 */
class SovereignMeasureComputeRgTest {

    // ── Test helper: mirrors the PlaybackService computeRg lambda body exactly ─────────
    // `enabled` and `mode` are injected as parameters to simulate the @Volatile engine reads
    // that the real lambda performs at call time.
    private fun makeComputeRg(
        enabled: Boolean,
        mode: ReplayGainMode,
    ): (Float, Float, Float, Float, Boolean) -> RgComputed = {
            trackGainDb, trackPeak, albumGainDb, albumPeak, isOpus ->
        val tags = ReplayGainTagParser.fromNativeFloats(trackGainDb, albumGainDb, trackPeak, albumPeak)
        val linear = ReplayGainScalar.compute(enabled, mode, tags, isOpus)
        val active = enabled && linear != 1.0f
        val modeLabel: String? = if (active) when (mode) {
            ReplayGainMode.TRACK -> "Track"
            ReplayGainMode.ALBUM -> "Album"
        } else null
        RgComputed(linear = linear, active = active, modeLabel = modeLabel)
    }

    // ── A1: cold heretical start — NaN floats produce unity / inactive ──────────────────

    @Test
    fun `all NaN floats returns unity inactive no label`() {
        val computeRg = makeComputeRg(enabled = true, mode = ReplayGainMode.TRACK)
        val result = computeRg(Float.NaN, Float.NaN, Float.NaN, Float.NaN, false)
        assertEquals("NaN floats must give unity scalar", 1.0f, result.linear, 0.0001f)
        assertFalse("NaN floats must be inactive", result.active)
        assertNull("NaN floats must give null label", result.modeLabel)
    }

    // ── A2: -6 dB track tag + 0.9 peak → scalar ≈ 0.501f, active=true, label="Track" ──
    // Expected: 10^((-6 + -5) / 20) = 10^(-0.55) ≈ 0.2818; but wait — peak-required boost
    // doctrine only gates BOOST (linear > 1.0f). Attenuation is unrestricted.
    // -6 dB adjusted = -6 + (-5) = -11 dB → 10^(-11/20) ≈ 0.2818.

    @Test
    fun `minus6dB track tag enabled track mode gives attenuated scalar`() {
        val computeRg = makeComputeRg(enabled = true, mode = ReplayGainMode.TRACK)
        val result = computeRg(
            /* trackGainDb */ -6.0f,
            /* trackPeak   */ 0.9f,
            /* albumGainDb */ Float.NaN,
            /* albumPeak   */ Float.NaN,
            /* isOpus      */ false,
        )
        // -6 + CLASSIC_RG_TO_R128_OFFSET_DB(-5) = -11 dB → 10^(-11/20) ≈ 0.2818
        val expected = 10f.pow(-11f / 20f)
        assertEquals("Scalar mismatch for -6dB track tag", expected, result.linear, 0.001f)
        assertTrue("Active must be true when RG attenuates", result.active)
        assertEquals("Mode label must be Track", "Track", result.modeLabel)
    }

    // ── A3: RG disabled — always unity / inactive ────────────────────────────────────────

    @Test
    fun `disabled with tagged track returns unity inactive`() {
        val computeRg = makeComputeRg(enabled = false, mode = ReplayGainMode.TRACK)
        val result = computeRg(-6.0f, 0.9f, Float.NaN, Float.NaN, false)
        assertEquals("Disabled must return unity", 1.0f, result.linear, 0.0001f)
        assertFalse("Disabled must be inactive", result.active)
        assertNull("Disabled must give null label", result.modeLabel)
    }

    // ── A4: Opus source — FFmpeg already applied output_gain; must be unity/inactive ─────

    @Test
    fun `opus source returns unity inactive regardless of gain tags`() {
        val computeRg = makeComputeRg(enabled = true, mode = ReplayGainMode.TRACK)
        val result = computeRg(-6.0f, 0.9f, Float.NaN, Float.NaN, /* isOpus */ true)
        assertEquals("Opus must return unity", 1.0f, result.linear, 0.0001f)
        assertFalse("Opus must be inactive", result.active)
        assertNull("Opus must give null label", result.modeLabel)
    }

    // ── A5: album mode falls back to track tag when album tag absent ─────────────────────

    @Test
    fun `album mode falls back to track tag when album gain absent`() {
        val computeRg = makeComputeRg(enabled = true, mode = ReplayGainMode.ALBUM)
        val result = computeRg(
            /* trackGainDb */ -6.0f,
            /* trackPeak   */ 0.9f,
            /* albumGainDb */ Float.NaN,  // absent → fall back to track
            /* albumPeak   */ Float.NaN,
            /* isOpus      */ false,
        )
        val expected = 10f.pow(-11f / 20f)
        assertEquals("Album-mode track fallback scalar mismatch", expected, result.linear, 0.001f)
        assertTrue("Active must be true on album-mode track fallback", result.active)
        // label must be "Album" because mode=ALBUM even on fallback (the mode, not the chosen tag)
        assertEquals("Mode label must be Album on album-mode track fallback", "Album", result.modeLabel)
    }

    // ── A6: album mode uses album tag when present ───────────────────────────────────────

    @Test
    fun `album mode uses album tag when present`() {
        val computeRg = makeComputeRg(enabled = true, mode = ReplayGainMode.ALBUM)
        // Album -4 dB, track -6 dB — album mode must use -4.
        val result = computeRg(
            /* trackGainDb */ -6.0f,
            /* trackPeak   */ 0.9f,
            /* albumGainDb */ -4.0f,
            /* albumPeak   */ 0.85f,
            /* isOpus      */ false,
        )
        // -4 + (-5) = -9 dB → 10^(-9/20) ≈ 0.3548
        val expected = 10f.pow(-9f / 20f)
        assertEquals("Album tag must dominate in ALBUM mode", expected, result.linear, 0.001f)
        assertEquals("Mode label must be Album", "Album", result.modeLabel)
    }

    // ── A7: peak-required boost doctrine — boost refused without valid peak ──────────────
    // A positive gain (+3 dB after R128 shift → 10^(-2/20) ≈ 0.794; that is still < 1 so
    // attenuation. Use +8 dB so adjusted = +8 + (-5) = +3 dB → linear ≈ 1.41 (boost).
    // Without peak tag, boost must be refused → 1.0f.

    @Test
    fun `boost refused when peak tag absent`() {
        val computeRg = makeComputeRg(enabled = true, mode = ReplayGainMode.TRACK)
        val result = computeRg(
            /* trackGainDb */ 8.0f,   // adjusted = 8 - 5 = 3 dB → linear ≈ 1.41 (boost)
            /* trackPeak   */ Float.NaN, // absent → boost must be refused
            /* albumGainDb */ Float.NaN,
            /* albumPeak   */ Float.NaN,
            /* isOpus      */ false,
        )
        assertEquals("Boost without peak must be refused (unity)", 1.0f, result.linear, 0.0001f)
        // unity → active = false (enabled && linear != 1.0f is false)
        assertFalse("Refused boost must produce inactive", result.active)
    }

    // ── A8: RgComputed primitive contract — no audio.* types in the result ───────────────
    // This is a structural test: RgComputed only holds Float, Boolean, String? — the
    // compiler guarantees it, but this test documents the intent explicitly.

    @Test
    fun `RgComputed fields are plain primitives only`() {
        val r = RgComputed(linear = 0.5f, active = true, modeLabel = "Track")
        assertEquals(0.5f, r.linear, 0.0001f)
        assertTrue(r.active)
        assertEquals("Track", r.modeLabel)
    }

    // ── A9: unity scalar produces inactive even when RG is enabled ───────────────────────
    // If the scalar happens to be exactly 1.0f for any reason, active must be false and
    // modeLabel must be null (unity = no gain work done).

    @Test
    fun `unity scalar from disabled RG gives inactive and null label`() {
        val computeRg = makeComputeRg(enabled = true, mode = ReplayGainMode.TRACK)
        // All NaN → tags=null → ReplayGainScalar returns 1.0f
        val result = computeRg(Float.NaN, Float.NaN, Float.NaN, Float.NaN, false)
        assertEquals(1.0f, result.linear, 0.0001f)
        assertFalse(result.active)
        assertNull(result.modeLabel)
    }
}
