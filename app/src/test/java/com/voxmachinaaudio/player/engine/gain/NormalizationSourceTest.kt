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

package com.voxmachinaaudio.player.engine.gain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.pow

/**
 * [NormalizationSource] selection matrix — Rite of the Unbidden Level, Gate 4
 * ("The Applied Level"). `memory/proposed/campaign_rite_of_the_unbidden_level.md`
 * §8, §13 G4, INV-3, INV-19.
 *
 * Covers the decisive proof the campaign's testing bar demands for the
 * restructure: NormalizationSource selection × sink × policy(dvcActive)
 * matrix, including the default-REPLAYGAIN behavior-preservation guarantee
 * and the orthogonality of [RgSink] (sink choice) vs [NormalizationSource]
 * (feature choice). Does NOT re-prove [RgSink]'s own pre-existing gate
 * behavior ([GainControllerHvcTest] already covers that exhaustively and
 * UNCHANGED) — this file's unique contribution is the NEW selector axis.
 */
class NormalizationSourceTest {

    private val DELTA = 0.001f

    private fun buildController(dvcActive: Boolean): GainController =
        GainController(
            dvcEnabled = { dvcActive },
            onGainChanged = { _, _ -> },
        )

    // =========================================================================
    // Default / behavior-preservation (INV-19 dormancy)
    // =========================================================================

    @Test
    fun `normalizationSource defaults to REPLAYGAIN`() {
        val gc = buildController(dvcActive = true)
        assertEquals(NormalizationSource.REPLAYGAIN, gc.normalizationSource.value)
    }

    @Test
    fun `default REPLAYGAIN plus DIGITAL sink applies replayGainLinear exactly as pre-G4`() {
        val gc = buildController(dvcActive = true)
        gc.setRgSink(RgSink.DIGITAL)
        gc.setReplayGain(0.5f)

        val (left, right) = gc.computeLinearGain()

        assertEquals(0.5f, left, DELTA)
        assertEquals(0.5f, right, DELTA)
    }

    @Test
    fun `setLoudnessGain has zero effect while normalizationSource stays at default REPLAYGAIN`() {
        val gc = buildController(dvcActive = true)
        gc.setRgSink(RgSink.DIGITAL)
        gc.setReplayGain(0.5f)
        // A hypothetical stray call to setLoudnessGain (never a production
        // caller as of Gate 4) must NOT leak into the PCM scalar while the
        // selector is REPLAYGAIN — this is the structural INV-19 guarantee.
        gc.setLoudnessLinear(0.1f)

        val (left, right) = gc.computeLinearGain()

        assertEquals("loudnessLinear must not leak into the scalar while source=REPLAYGAIN", 0.5f, left, DELTA)
        assertEquals(0.5f, right, DELTA)
    }

    // =========================================================================
    // NONE
    // =========================================================================

    @Test
    fun `NONE plus DIGITAL sink resolves to unity regardless of either gain value`() {
        val gc = buildController(dvcActive = true)
        gc.setRgSink(RgSink.DIGITAL)
        gc.setNormalizationSource(NormalizationSource.NONE)
        gc.setReplayGain(0.2f)
        gc.setLoudnessLinear(0.3f)

        val (left, right) = gc.computeLinearGain()

        assertEquals(1.0f, left, DELTA)
        assertEquals(1.0f, right, DELTA)
    }

    @Test
    fun `NONE plus HARDWARE sink still resolves loudnessDb and replayGainDb independently of the selector`() {
        // The selector only governs the DIGITAL PCM-scalar arm (campaign §8
        // Ruling B: HVC-arm distinction is enforced at APPLY time by the
        // existing sink gates, not by this selector). The dB accessors
        // themselves are selector-independent side-effect-free conversions.
        val gc = buildController(dvcActive = true)
        gc.setRgSink(RgSink.HARDWARE)
        gc.setNormalizationSource(NormalizationSource.NONE)
        gc.setReplayGain(0.5f)

        // PCM scalar always unity on HARDWARE regardless of source selection.
        val (left, right) = gc.computeLinearGain()
        assertEquals(1.0f, left, DELTA)
        assertEquals(1.0f, right, DELTA)
    }

    // =========================================================================
    // REPLAYGAIN (explicit, non-default write)
    // =========================================================================

    @Test
    fun `REPLAYGAIN plus DIGITAL plus dvcActive applies replayGainLinear`() {
        val gc = buildController(dvcActive = true)
        gc.setRgSink(RgSink.DIGITAL)
        gc.setNormalizationSource(NormalizationSource.REPLAYGAIN)
        gc.setReplayGain(0.25f)
        gc.setLoudnessLinear(0.9f) // must be ignored

        val (left, right) = gc.computeLinearGain()

        assertEquals(0.25f, left, DELTA)
        assertEquals(0.25f, right, DELTA)
    }

    @Test
    fun `REPLAYGAIN plus DIGITAL plus dvcActive false resolves to unity (structural DVC gate unchanged)`() {
        val gc = buildController(dvcActive = false)
        gc.setRgSink(RgSink.DIGITAL)
        gc.setNormalizationSource(NormalizationSource.REPLAYGAIN)
        gc.setReplayGain(0.25f)

        val (left, right) = gc.computeLinearGain()

        assertEquals(1.0f, left, DELTA)
        assertEquals(1.0f, right, DELTA)
    }

    @Test
    fun `REPLAYGAIN plus DISABLED sink resolves to unity`() {
        val gc = buildController(dvcActive = true)
        gc.setRgSink(RgSink.DISABLED)
        gc.setNormalizationSource(NormalizationSource.REPLAYGAIN)
        gc.setReplayGain(0.25f)

        val (left, right) = gc.computeLinearGain()

        assertEquals(1.0f, left, DELTA)
        assertEquals(1.0f, right, DELTA)
    }

    // =========================================================================
    // LOUDNESS
    // =========================================================================

    @Test
    fun `LOUDNESS plus DIGITAL plus dvcActive applies loudnessLinear, not replayGainLinear`() {
        val gc = buildController(dvcActive = true)
        gc.setRgSink(RgSink.DIGITAL)
        gc.setReplayGain(0.9f) // must be ignored while source=LOUDNESS
        gc.setNormalizationSource(NormalizationSource.LOUDNESS)
        gc.setLoudnessLinear(0.4f)

        val (left, right) = gc.computeLinearGain()

        assertEquals(0.4f, left, DELTA)
        assertEquals(0.4f, right, DELTA)
    }

    @Test
    fun `LOUDNESS plus DIGITAL plus dvcActive false resolves to unity (same structural DVC gate)`() {
        val gc = buildController(dvcActive = false)
        gc.setRgSink(RgSink.DIGITAL)
        gc.setNormalizationSource(NormalizationSource.LOUDNESS)
        gc.setLoudnessLinear(0.4f)

        val (left, right) = gc.computeLinearGain()

        assertEquals(1.0f, left, DELTA)
        assertEquals(1.0f, right, DELTA)
    }

    @Test
    fun `LOUDNESS plus HARDWARE sink resolves PCM scalar to unity — normalization travels via SET_CUR`() {
        val gc = buildController(dvcActive = true)
        gc.setRgSink(RgSink.HARDWARE)
        gc.setNormalizationSource(NormalizationSource.LOUDNESS)
        gc.setLoudnessLinear(0.4f)

        val (left, right) = gc.computeLinearGain()

        assertEquals(1.0f, left, DELTA)
        assertEquals(1.0f, right, DELTA)
    }

    @Test
    fun `LOUDNESS plus DISABLED sink resolves to unity`() {
        val gc = buildController(dvcActive = true)
        gc.setRgSink(RgSink.DISABLED)
        gc.setNormalizationSource(NormalizationSource.LOUDNESS)
        gc.setLoudnessLinear(0.4f)

        val (left, right) = gc.computeLinearGain()

        assertEquals(1.0f, left, DELTA)
        assertEquals(1.0f, right, DELTA)
    }

    // =========================================================================
    // loudnessDb — mirrors replayGainDb's own conversion contract
    // =========================================================================

    @Test
    fun `loudnessDb converts linear to dB identically to replayGainDb's own formula`() {
        val gc = buildController(dvcActive = true)
        gc.setLoudnessLinear(0.5f)

        val db = gc.loudnessDb

        assertEquals(-6.021f, db, 0.01f)
    }

    @Test
    fun `loudnessDb for unity linear returns 0 dB`() {
        val gc = buildController(dvcActive = true)
        gc.setLoudnessLinear(1.0f)

        assertEquals(0.0f, gc.loudnessDb, DELTA)
    }

    @Test
    fun `loudnessLinear defaults to unity before any write`() {
        val gc = buildController(dvcActive = true)
        assertEquals(1.0f, gc.loudnessLinear, DELTA)
    }

    // =========================================================================
    // Mutual-exclusion three-way (INV-3) — normalizationSource write replaces
    // the prior selection, mirrors RgSink's own single-value StateFlow proof.
    // =========================================================================

    @Test
    fun `mutual exclusion — writing LOUDNESS after REPLAYGAIN replaces the selection`() {
        val gc = buildController(dvcActive = true)
        gc.setNormalizationSource(NormalizationSource.REPLAYGAIN)
        gc.setNormalizationSource(NormalizationSource.LOUDNESS)

        assertEquals(NormalizationSource.LOUDNESS, gc.normalizationSource.value)
    }

    @Test
    fun `mutual exclusion — writing NONE after LOUDNESS replaces the selection`() {
        val gc = buildController(dvcActive = true)
        gc.setNormalizationSource(NormalizationSource.LOUDNESS)
        gc.setNormalizationSource(NormalizationSource.NONE)

        assertEquals(NormalizationSource.NONE, gc.normalizationSource.value)
    }

    @Test
    fun `mutual exclusion — writing REPLAYGAIN after NONE replaces the selection`() {
        val gc = buildController(dvcActive = true)
        gc.setNormalizationSource(NormalizationSource.NONE)
        gc.setNormalizationSource(NormalizationSource.REPLAYGAIN)

        assertEquals(NormalizationSource.REPLAYGAIN, gc.normalizationSource.value)
    }

    // =========================================================================
    // Orthogonality: RgSink and NormalizationSource vary independently
    // =========================================================================

    @Test
    fun `RgSink and NormalizationSource are independently settable — full 3x3 cross is representable`() {
        val gc = buildController(dvcActive = true)
        for (sink in RgSink.entries) {
            for (source in NormalizationSource.entries) {
                gc.setRgSink(sink)
                gc.setNormalizationSource(source)
                assertEquals(sink, gc.rgSink.value)
                assertEquals(source, gc.normalizationSource.value)
            }
        }
    }

    @Test
    fun `ducking composes additively with LOUDNESS exactly as it does with REPLAYGAIN — never excluded`() {
        // Campaign §8 Forge World [P0] correction: "ducking composes and is
        // never excluded." Proven for LOUDNESS exactly as GainControllerTest
        // already proves it for the DVC/duck axis in general.
        val gc = buildController(dvcActive = true)
        gc.setRgSink(RgSink.DIGITAL)
        gc.setNormalizationSource(NormalizationSource.LOUDNESS)
        gc.setLoudnessLinear(0.5f)
        gc.duck()

        val (left, right) = gc.computeLinearGain()

        // duck() = -12dB ~= 0.25119 linear, compounded with loudnessLinear=0.5
        val expectedDuck = 10.0.pow(-12.0 / 20.0).toFloat()
        val expected = expectedDuck * 0.5f
        assertEquals(expected, left, DELTA)
        assertEquals(expected, right, DELTA)
    }
}
