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

package com.voxmachinaaudio.player.ui.viewmodel

import com.voxmachinaaudio.player.data.sanctum.LadderAxis
import com.voxmachinaaudio.player.data.sanctum.LadderRank
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Direct path-level tests for [evaluateLadderPercent] (Wider Measure G1.4).
 *
 * Closes the rev3 P1 gap: the rev1 P1 fold-in added color-mapping via
 * `rank.classSortKey.toLaurelColor()` with no corresponding direct test.
 * This suite asserts:
 *  - [EarnedLaurel.color] == `rank.classSortKey.toLaurelColor()` for each class tier.
 *  - [EarnedLaurel.statLine] matches `"%.1f%%".format(ratioBp / 100.0)` shape.
 *  - Below-first-threshold input produces no entry (helper early-returns on null rank).
 *
 * **Package placement:** same package as [SanctumViewModel] (`ui.viewmodel`) so
 * the `internal` helper is accessible without reflection or a test companion.
 *
 * Per [[feedback-no-async-integration-tests-for-diagnostic-ui]] — pure-function
 * suite; no Room, no coroutines, no AndroidViewModel harness.
 */
class EvaluateLadderPercentTest {

    /**
     * Minimal synthetic [LadderAxis] with one rank per class tier (Acolyte/Adept/
     * Custos/Magister). Thresholds are chosen to be cleanly hit by the ratioBp
     * values used in each test case.
     *
     * classSortKey values mirror LaurelCatalog constants:
     *   Magister=1 (Gold), Custos=2 (WarmWhite), Adept=3 (WarmWhite), Acolyte=4 (Blue).
     */
    private val syntheticAxis = LadderAxis(
        axisId = "test_ratio_axis",
        axisName = "the Test Ratio",
        statLineTemplate = "%.1f%% of something",
        ranks = listOf(
            LadderRank("Acolyte-Aspirant", threshold = 3_000L, classSortKey = 4, citation = "Acolyte citation"),
            LadderRank("Adept-Aspirant",   threshold = 6_000L, classSortKey = 3, citation = "Adept citation"),
            LadderRank("Custos-Aspirant",  threshold = 8_000L, classSortKey = 2, citation = "Custos citation"),
            LadderRank("Magister-Aspirant", threshold = 9_500L, classSortKey = 1, citation = "Magister citation"),
        ),
    )

    // ── color-mapping across all four class tiers ──

    @Test
    fun `evaluateLadderPercent Acolyte tier yields Blue color`() {
        // ratioBp = 3500 → threshold 3000 met, classSortKey 4 → Blue
        val earned = mutableListOf<EarnedLaurel>()
        evaluateLadderPercent(earned, syntheticAxis, ratioBp = 3_500)
        assertEquals(1, earned.size)
        assertEquals(LaurelColor.Blue, earned.single().color)
    }

    @Test
    fun `evaluateLadderPercent Adept tier yields WarmWhite color`() {
        // ratioBp = 6500 → threshold 6000 met, classSortKey 3 → WarmWhite
        val earned = mutableListOf<EarnedLaurel>()
        evaluateLadderPercent(earned, syntheticAxis, ratioBp = 6_500)
        assertEquals(1, earned.size)
        assertEquals(LaurelColor.WarmWhite, earned.single().color)
    }

    @Test
    fun `evaluateLadderPercent Custos tier yields WarmWhite color`() {
        // ratioBp = 8500 → threshold 8000 met, classSortKey 2 → WarmWhite
        val earned = mutableListOf<EarnedLaurel>()
        evaluateLadderPercent(earned, syntheticAxis, ratioBp = 8_500)
        assertEquals(1, earned.size)
        assertEquals(LaurelColor.WarmWhite, earned.single().color)
    }

    @Test
    fun `evaluateLadderPercent Magister tier yields Gold color`() {
        // ratioBp = 9700 → threshold 9500 met, classSortKey 1 → Gold
        val earned = mutableListOf<EarnedLaurel>()
        evaluateLadderPercent(earned, syntheticAxis, ratioBp = 9_700)
        assertEquals(1, earned.size)
        assertEquals(LaurelColor.Gold, earned.single().color)
    }

    // ── stat-line format shape ──

    @Test
    fun `evaluateLadderPercent stat-line matches percent format for Acolyte input`() {
        // ratioBp = 3500 → 35.0%
        val earned = mutableListOf<EarnedLaurel>()
        evaluateLadderPercent(earned, syntheticAxis, ratioBp = 3_500)
        val expected = "%.1f%% of something".format(3_500 / 100.0)  // "35.0% of something"
        assertEquals(expected, earned.single().statLine)
    }

    @Test
    fun `evaluateLadderPercent stat-line matches percent format for Magister input`() {
        // ratioBp = 9700 → 97.0%
        val earned = mutableListOf<EarnedLaurel>()
        evaluateLadderPercent(earned, syntheticAxis, ratioBp = 9_700)
        val expected = "%.1f%% of something".format(9_700 / 100.0)  // "97.0% of something"
        assertEquals(expected, earned.single().statLine)
    }

    // ── below-threshold produces no entry ──

    @Test
    fun `evaluateLadderPercent below-first-threshold produces no earned entry`() {
        // ratioBp = 2999 → below threshold 3000; evaluate() returns null; nothing appended
        val earned = mutableListOf<EarnedLaurel>()
        evaluateLadderPercent(earned, syntheticAxis, ratioBp = 2_999)
        assertTrue("No entry should be appended when below first threshold", earned.isEmpty())
    }

    // ── structural fields ──

    @Test
    fun `evaluateLadderPercent classSortKey matches rank classSortKey`() {
        val earned = mutableListOf<EarnedLaurel>()
        evaluateLadderPercent(earned, syntheticAxis, ratioBp = 8_500)
        assertEquals(2, earned.single().classSortKey)
    }

    @Test
    fun `evaluateLadderPercent axisSortKey is the axis axisName`() {
        val earned = mutableListOf<EarnedLaurel>()
        evaluateLadderPercent(earned, syntheticAxis, ratioBp = 3_500)
        assertEquals(syntheticAxis.axisName, earned.single().axisSortKey)
    }
}
