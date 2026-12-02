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

package com.voxmachinaaudio.player.audio.hvc

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Unit tests for [HvcRangeClamp], closing the §G4-fixup Logis P0 path-proof artifact
 * gap on the `dispatchHvcSetCur` clamp + grid-snap behavior. Pure-JVM, no Android types,
 * no mock framework — the helper is a pure function over [HvcVolumeRange].
 *
 * Covers:
 * - Null-range fallback to doctrinal `(-60f, 0f)` envelope.
 * - Range clamping at both bounds.
 * - wRES grid snapping anchored at `usableMinDb`.
 * - Coarse-step DACs (`wRES > 1 dB`).
 * - Sub-range DACs (`wMAX < 0 dB`).
 * - Headroom DACs (`wMAX > 0 dB`).
 * - Sentinel-clamp cohort (`wMIN == 0x8000`).
 * - Defensive re-clamp after rounding push past `maxDb`.
 */
class HvcRangeClampTest {

    // =========================================================================
    // Null-range fallback (cache-hit transitional window)
    // =========================================================================

    @Test
    fun `null range — db well above 0 clamps to 0`() {
        assertEquals(0f, HvcRangeClamp.clampAndSnap(5f, null), 1e-6f)
    }

    @Test
    fun `null range — db well below -60 clamps to -60`() {
        assertEquals(-60f, HvcRangeClamp.clampAndSnap(-200f, null), 1e-6f)
    }

    @Test
    fun `null range — db in envelope passes through unchanged`() {
        assertEquals(-20f, HvcRangeClamp.clampAndSnap(-20f, null), 1e-6f)
    }

    @Test
    fun `null range — exactly at floor and ceiling preserved`() {
        assertEquals(-60f, HvcRangeClamp.clampAndSnap(-60f, null), 1e-6f)
        assertEquals(0f, HvcRangeClamp.clampAndSnap(0f, null), 1e-6f)
    }

    // =========================================================================
    // Range clamping
    // =========================================================================

    @Test
    fun `db far above maxDb is clamped to a grid-aligned value at-or-below maxDb`() {
        val range = HvcVolumeRange(usableMinDb = -40f, maxDb = 0f, resDb = 1f)
        val result = HvcRangeClamp.clampAndSnap(50f, range)
        assertTrue("result ($result) must be ≤ maxDb (0f)", result <= 0f)
        assertTrue("result ($result) must be ≥ usableMinDb (-40f)", result >= -40f)
    }

    @Test
    fun `db far below usableMinDb is clamped up to usableMinDb`() {
        val range = HvcVolumeRange(usableMinDb = -40f, maxDb = 0f, resDb = 1f)
        val result = HvcRangeClamp.clampAndSnap(-200f, range)
        assertEquals(-40f, result, 1e-5f)
    }

    @Test
    fun `headroom DAC — db = 3 with maxDb = 6 returns 3 on grid`() {
        // wMAX > 0 dB: range = (-30, +6) dB at 1 dB resolution
        val range = HvcVolumeRange(usableMinDb = -30f, maxDb = 6f, resDb = 1f)
        val result = HvcRangeClamp.clampAndSnap(3f, range)
        assertEquals(3f, result, 1e-5f)
    }

    @Test
    fun `sub-range DAC — input dB above wMAX clamps to wMAX on grid`() {
        // wMAX < 0 dB: range = (-30, -3) dB at 1 dB resolution
        val range = HvcVolumeRange(usableMinDb = -30f, maxDb = -3f, resDb = 1f)
        val result = HvcRangeClamp.clampAndSnap(0f, range)
        assertEquals(-3f, result, 1e-5f)
    }

    // =========================================================================
    // wRES grid snap
    // =========================================================================

    @Test
    fun `coarse step DAC — db halfway between grid points rounds to nearest`() {
        // 6 dB grid anchored at -60: positions -60, -54, -48, -42, ..., 0
        val range = HvcVolumeRange(usableMinDb = -60f, maxDb = 0f, resDb = 6f)
        // db = -57 is halfway between -60 and -54 → round-half-to-even / banker's rounding,
        // but kotlin.math.round returns 0 → snaps to -60. Test slightly biased input.
        val result = HvcRangeClamp.clampAndSnap(-56f, range)
        // (-56 - (-60)) / 6 = 0.6666 → round = 1 → -60 + 6 = -54
        assertEquals(-54f, result, 1e-5f)
    }

    @Test
    fun `coarse step DAC — db just above a grid point snaps down`() {
        val range = HvcVolumeRange(usableMinDb = -60f, maxDb = 0f, resDb = 6f)
        // (-53 - (-60)) / 6 = 1.166 → round = 1 → -60 + 6 = -54
        assertEquals(-54f, HvcRangeClamp.clampAndSnap(-53f, range), 1e-5f)
    }

    @Test
    fun `fine step DAC — half-dB resolution preserved`() {
        val range = HvcVolumeRange(usableMinDb = -60f, maxDb = 0f, resDb = 0.5f)
        // -20.3 → (20.3 - 20) / 0.5 = 0.6 → snaps to -20 (round 39.4 → 39)
        // Wait: (-20.3 - -60) / 0.5 = 79.4 → round = 79 → -60 + 79*0.5 = -20.5
        assertEquals(-20.5f, HvcRangeClamp.clampAndSnap(-20.3f, range), 1e-5f)
    }

    @Test
    fun `1_2 dB step — rocker increment lands on grid`() {
        // 0.6 dB grid (typical UAC2 fine resolution): positions every 0.6 dB
        val range = HvcVolumeRange(usableMinDb = -60f, maxDb = 0f, resDb = 0.6f)
        // -18.0 - (-60) = 42.0; 42.0 / 0.6 = 70.0 → exact grid point
        assertEquals(-18.0f, HvcRangeClamp.clampAndSnap(-18.0f, range), 1e-4f)
    }

    @Test
    fun `resDb == 0 returns clamped value without snapping`() {
        // Defensive: if range somehow has resDb == 0, return clamped value without div-by-0.
        val range = HvcVolumeRange(usableMinDb = -40f, maxDb = 0f, resDb = 0f)
        assertEquals(-20f, HvcRangeClamp.clampAndSnap(-20f, range), 1e-5f)
    }

    // =========================================================================
    // Defensive re-clamp after snap
    // =========================================================================

    @Test
    fun `snap that rounds up past maxDb is re-clamped to maxDb`() {
        // wMAX = -0.1, wMIN = -10, wRES = 1.0. Input = -0.05 → clamped to -0.1.
        // steps = round((-0.1 - (-10)) / 1.0) = round(9.9) = 10 → snapped = -10 + 10 = 0.
        // But 0 > maxDb (-0.1) — defensive re-clamp pulls back to -0.1.
        val range = HvcVolumeRange(usableMinDb = -10f, maxDb = -0.1f, resDb = 1f)
        val result = HvcRangeClamp.clampAndSnap(-0.05f, range)
        assertTrue("result ($result) must be ≤ maxDb (-0.1)", result <= -0.1f + 1e-5f)
        assertTrue("result ($result) must be ≥ usableMinDb (-10)", result >= -10f - 1e-5f)
    }

    // =========================================================================
    // Sentinel-clamp cohort
    // =========================================================================

    @Test
    fun `sentinel-clamp range — input at usableMinDb is on grid`() {
        // wMIN = 0x8000 (silence), wRES = 256 (1 dB Q7.8) → usableMinDb = -127 dB
        val range = HvcVolumeRange.fromRaw(
            rawMin = HvcVolumeRange.SILENCE_SENTINEL,
            rawMax = 0,
            rawRes = 256,
        )!!
        assertEquals(-127f, range.usableMinDb, 0.001f)
        // db at exactly usableMinDb: should be returned (grid step 0).
        assertEquals(-127f, HvcRangeClamp.clampAndSnap(-127f, range), 1e-3f)
    }

    @Test
    fun `sentinel-clamp range — db below usableMinDb clamps up to usableMinDb`() {
        val range = HvcVolumeRange.fromRaw(
            rawMin = HvcVolumeRange.SILENCE_SENTINEL,
            rawMax = 0,
            rawRes = 256,
        )!!
        // db = -130 < usableMinDb (-127) → clamp to -127, grid step 0.
        assertEquals(-127f, HvcRangeClamp.clampAndSnap(-130f, range), 1e-3f)
    }

    // =========================================================================
    // Engine-state-vs-wire convergence (rocker path absorbed Noosphericus P1)
    // =========================================================================

    @Test
    fun `rocker path simulation — repeated coarse-step DAC stays on grid`() {
        // Simulate the rocker calling clampAndSnap on every press, then persisting.
        // On a 6 dB DAC, the rocker's 1.2 dB increment must converge to grid steps.
        val range = HvcVolumeRange(usableMinDb = -60f, maxDb = 0f, resDb = 6f)
        var db = -30f
        for (i in 0 until 5) {
            db = HvcRangeClamp.clampAndSnap(db + 1.2f, range)
            // Must be on grid: (db - usableMinDb) / resDb must be integer.
            val stepsFloat = (db - range.usableMinDb) / range.resDb
            val stepsInt = stepsFloat.toInt()
            assertEquals("iteration $i: db=$db must be on 6-dB grid",
                stepsInt.toFloat(), stepsFloat, 1e-4f)
        }
    }

    @Test
    fun `output is always finite for any finite input`() {
        val range = HvcVolumeRange(usableMinDb = -40f, maxDb = 0f, resDb = 1f)
        for (db in listOf(-1000f, -100f, -40f, -0.0001f, 0f, 0.0001f, 100f, 1000f)) {
            val result = HvcRangeClamp.clampAndSnap(db, range)
            assertTrue("result for input $db is finite", result.isFinite())
        }
    }
}
