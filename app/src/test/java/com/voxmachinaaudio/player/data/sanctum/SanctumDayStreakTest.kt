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

package com.voxmachinaaudio.player.data.sanctum

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Pure-function tests for [computeDayStreak].
 *
 * No coroutines, no Room harness — deterministic seam per Invariant #5 of
 * Rite of the Witnessed Hand-Off Gate 3 (Unified Day Witness).
 *
 * Cases cover: empty / today-anchor / yesterday-anchor (multi + single) /
 * pre-kindle yesterday-only / gap-break / best>current / anchor-too-old /
 * month / year / leap-day calendar boundaries.
 */
class SanctumDayStreakTest {

    private val TODAY = "2026-05-23"

    // (1) Empty list → (0, 0).
    @Test
    fun empty_returnsZeroZero() {
        assertEquals(0 to 0, computeDayStreak(emptyList(), TODAY))
    }

    // (2) Today-anchor single day → (1, 1).
    @Test
    fun todayOnly_returnsOneOne() {
        assertEquals(1 to 1, computeDayStreak(listOf(TODAY), TODAY))
    }

    // (3) Today + yesterday + day-before → (3, 3).
    @Test
    fun todayPlusTwo_returnsThreeThree() {
        val keys = listOf("2026-05-23", "2026-05-22", "2026-05-21")
        assertEquals(3 to 3, computeDayStreak(keys, TODAY))
    }

    // (4) Yesterday + day-before (no today yet — pre-kindle anchor) → (2, 2).
    @Test
    fun yesterdayPlusDayBefore_preKindle_returnsTwoTwo() {
        val keys = listOf("2026-05-22", "2026-05-21")
        assertEquals(2 to 2, computeDayStreak(keys, TODAY))
    }

    // (4b) Yesterday-anchor single day (no today yet) → (1, 1).
    // Smallest instance of the yesterday-anchor rule; load-bearing for
    // off-by-one detection on walk-initialization.
    @Test
    fun yesterdayOnly_preKindle_returnsOneOne() {
        val keys = listOf("2026-05-22")
        assertEquals(1 to 1, computeDayStreak(keys, TODAY))
    }

    // (5) Gap-break: today, day-3, day-4 → (1, 2).
    @Test
    fun gapBreak_currentIsOne_bestIsTwo() {
        // today=2026-05-23 ; gap on -1 and -2 ; two contiguous further back.
        val keys = listOf("2026-05-23", "2026-05-20", "2026-05-19")
        assertEquals(1 to 2, computeDayStreak(keys, TODAY))
    }

    // (6) Best > current: today + yesterday, plus distant 5-day run → (2, 5).
    @Test
    fun bestGreaterThanCurrent_returnsCurrentAndBest() {
        val keys = listOf(
            "2026-05-23", "2026-05-22",                              // today + yesterday → current 2
            "2026-05-15", "2026-05-14", "2026-05-13", "2026-05-12", "2026-05-11", // 5-day run
            "2026-05-05"                                              // isolated older
        )
        assertEquals(2 to 5, computeDayStreak(keys, TODAY))
    }

    // (7) Anchor too old (today missing AND yesterday missing) → current 0, best preserved.
    @Test
    fun anchorTooOld_currentZero_bestPreserved() {
        // today=2026-05-23 ; anchor=2026-05-20 (3 days ago) → not today, not yesterday.
        val keys = listOf("2026-05-20", "2026-05-19", "2026-05-18")
        assertEquals(0 to 3, computeDayStreak(keys, TODAY))
    }

    // (8) Cross-month boundary (2026-05-31 / 2026-06-01 contiguous).
    @Test
    fun crossMonth_contiguous() {
        val keys = listOf("2026-06-01", "2026-05-31", "2026-05-30")
        assertEquals(3 to 3, computeDayStreak(keys, "2026-06-01"))
    }

    // (9) Cross-year boundary (2026-12-31 / 2027-01-01 contiguous).
    @Test
    fun crossYear_contiguous() {
        val keys = listOf("2027-01-01", "2026-12-31", "2026-12-30")
        assertEquals(3 to 3, computeDayStreak(keys, "2027-01-01"))
    }

    // (10) Leap-day boundary (2028-02-28 / 2028-02-29 / 2028-03-01 contiguous).
    @Test
    fun leapDay_contiguous() {
        val keys = listOf("2028-03-01", "2028-02-29", "2028-02-28")
        assertEquals(3 to 3, computeDayStreak(keys, "2028-03-01"))
    }
}
