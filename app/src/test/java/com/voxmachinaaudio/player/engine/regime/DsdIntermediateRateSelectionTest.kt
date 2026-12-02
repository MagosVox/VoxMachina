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

package com.voxmachinaaudio.player.engine.regime

import com.voxmachinaaudio.player.audio.dsd.DsdRate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Sovereign Reach Phase A — `selectDsdIntermediateRateHz` byte-alignment
 * and per-DSD-rate determinism.
 *
 * The intermediate-rate selector is a pure function of the source DSD rate:
 * it picks the highest candidate from the 44.1 kHz family
 * `[705_600, 352_800, 176_400, 88_200, 44_100]` whose decimation ratio
 * satisfies the byte-step constraint `ratio >= 8 AND ratio % 8 == 0`.
 *
 * The function does NOT consult DAC descriptor profiles. The intermediate
 * rate is consumed by Iron Furnace at the session layer, not by the DAC
 * directly — so the selection is independent of what the downstream
 * hardware advertises.
 *
 * This test suite locks the per-DSD-rate output so the Phase C pipeline
 * wiring and Phase D diagnostic surface can treat it as settled truth.
 */
class DsdIntermediateRateSelectionTest {

    // ---- Per-DSD-rate deterministic output ----

    @Test
    fun `DSD64 maps to 352_800 Hz (ratio 8)`() {
        // DSD64 / 705_600 = 4 (fails byte-step, ratio < 8)
        // DSD64 / 352_800 = 8 (valid byte-step) — the cap
        assertEquals(352_800, RegimeClassifier.selectDsdIntermediateRateHz(DsdRate.DSD64))
    }

    @Test
    fun `DSD128 maps to 705_600 Hz (ratio 8)`() {
        // DSD128 / 705_600 = 8 (valid byte-step) — the highest candidate passes
        assertEquals(705_600, RegimeClassifier.selectDsdIntermediateRateHz(DsdRate.DSD128))
    }

    @Test
    fun `DSD256 maps to 705_600 Hz (ratio 16)`() {
        // DSD256 / 705_600 = 16 (valid byte-step, ratio % 8 == 0)
        assertEquals(705_600, RegimeClassifier.selectDsdIntermediateRateHz(DsdRate.DSD256))
    }

    @Test
    fun `DSD512 maps to 705_600 Hz (ratio 32)`() {
        assertEquals(705_600, RegimeClassifier.selectDsdIntermediateRateHz(DsdRate.DSD512))
    }

    @Test
    fun `DSD1024 maps to 705_600 Hz (ratio 64)`() {
        assertEquals(705_600, RegimeClassifier.selectDsdIntermediateRateHz(DsdRate.DSD1024))
    }

    @Test
    fun `DSD2048 maps to 705_600 Hz (ratio 128)`() {
        assertEquals(705_600, RegimeClassifier.selectDsdIntermediateRateHz(DsdRate.DSD2048))
    }

    // ---- Byte-step invariant verification ----

    @Test
    fun `every DSD rate produces a byte-aligned decimation ratio`() {
        // Structural invariant: the returned intermediate rate must yield a
        // decimation ratio divisible by 8 and at least 8. This is the
        // constraint the byte-stepped decimator requires to produce output.
        for (dsdRate in DsdRate.entries) {
            val intermediate = RegimeClassifier.selectDsdIntermediateRateHz(dsdRate)
            val ratio = (dsdRate.bitRateHz / intermediate).toInt()
            assertTrue(
                "${dsdRate.displayName}: ratio=$ratio must be >= 8",
                ratio >= 8,
            )
            assertEquals(
                "${dsdRate.displayName}: ratio=$ratio must be divisible by 8",
                0, ratio % 8,
            )
            // Verify the division is exact — byte-step requires bitRateHz % intermediate == 0.
            assertEquals(
                "${dsdRate.displayName}: bitRateHz=${dsdRate.bitRateHz} must be exactly divisible by intermediate=$intermediate",
                0L, dsdRate.bitRateHz % intermediate.toLong(),
            )
        }
    }

    // ---- 44.1 kHz family constraint ----

    @Test
    fun `every intermediate rate lies in the 44_1 kHz family`() {
        // The decimator physically cannot produce 48 kHz family output from
        // DSD — every byte-aligned ratio from a DSD source lands in the
        // 44.1 kHz family. The selector must respect this.
        val family441 = setOf(44_100, 88_200, 176_400, 352_800, 705_600)
        for (dsdRate in DsdRate.entries) {
            val intermediate = RegimeClassifier.selectDsdIntermediateRateHz(dsdRate)
            assertTrue(
                "${dsdRate.displayName}: intermediate=$intermediate is not a 44.1 kHz family rate",
                intermediate in family441,
            )
        }
    }

    // ---- Highest-first invariant ----

    @Test
    fun `selector picks the highest valid candidate, not the lowest`() {
        // For DSD128 and above the selector must return 705_600 (the highest
        // candidate), not a lower rate like 88_200 that would also satisfy
        // the byte-step constraint. Higher intermediate rates give Iron
        // Furnace more headroom in the SR two-stage path.
        assertEquals(705_600, RegimeClassifier.selectDsdIntermediateRateHz(DsdRate.DSD128))
        assertEquals(705_600, RegimeClassifier.selectDsdIntermediateRateHz(DsdRate.DSD256))
        assertEquals(705_600, RegimeClassifier.selectDsdIntermediateRateHz(DsdRate.DSD512))
    }

    // ---- DAC-independence ----

    @Test
    fun `selector is independent of any DAC profile — same input, same output`() {
        // The intermediate-rate selection is a pure function of the source DSD
        // rate. This test exists as documentation: the function has no profile
        // parameter and cannot be affected by descriptor state. Verified by
        // signature at the call site.
        val firstCall = RegimeClassifier.selectDsdIntermediateRateHz(DsdRate.DSD128)
        val secondCall = RegimeClassifier.selectDsdIntermediateRateHz(DsdRate.DSD128)
        assertEquals(firstCall, secondCall)
    }
}
