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

package com.voxmachinaaudio.player.data.rediscovery

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Pure function tests for [rediscoveryFatigueDecay] (§4.3).
 *
 * Decay table:
 *  - not shown in shelf in last 3 days → 1.0
 *  - shown exactly once in last 3 days → 0.6
 *  - shown in BOTH of last 2 days (3-day suppression) → 0.0
 */
class FatigueDecayTest {

    private val today = "2026-05-31"

    @Test
    fun `not shown in last 3 days returns 1_0`() {
        // No appearances at all.
        assertEquals(1.0, rediscoveryFatigueDecay(emptyList(), today), 0.001)
    }

    @Test
    fun `appeared only 4 days ago returns 1_0`() {
        // Outside the 3-day window — not considered recent.
        val appearances = listOf("2026-05-27") // today - 4
        assertEquals(1.0, rediscoveryFatigueDecay(appearances, today), 0.001)
    }

    @Test
    fun `appeared exactly once 3 days ago returns 0_6`() {
        val appearances = listOf("2026-05-28") // today - 3
        assertEquals(0.6, rediscoveryFatigueDecay(appearances, today), 0.001)
    }

    @Test
    fun `appeared exactly once 2 days ago returns 0_6`() {
        val appearances = listOf("2026-05-29") // today - 2
        assertEquals(0.6, rediscoveryFatigueDecay(appearances, today), 0.001)
    }

    @Test
    fun `appeared exactly once yesterday returns 0_6`() {
        val appearances = listOf("2026-05-30") // today - 1 (yesterday)
        assertEquals(0.6, rediscoveryFatigueDecay(appearances, today), 0.001)
    }

    @Test
    fun `appeared in both of last 2 days returns 0_0`() {
        // yesterday AND two days ago → 3-day suppression (§4.3).
        val appearances = listOf("2026-05-30", "2026-05-29")
        assertEquals(0.0, rediscoveryFatigueDecay(appearances, today), 0.001)
    }

    @Test
    fun `appeared yesterday and 3 days ago is once-in-window returns 0_6`() {
        // The suppression rule is specifically BOTH of last 2 days.
        // yesterday(+1) + 3 days ago = only 1 of the last 2 days → 0.6.
        val appearances = listOf("2026-05-30", "2026-05-28")
        assertEquals(0.6, rediscoveryFatigueDecay(appearances, today), 0.001)
    }

    @Test
    fun `appeared all 3 days in window returns 0_0`() {
        // Includes both yesterday and two days ago → suppressed.
        val appearances = listOf("2026-05-30", "2026-05-29", "2026-05-28")
        assertEquals(0.0, rediscoveryFatigueDecay(appearances, today), 0.001)
    }

    @Test
    fun `duplicate dayKeys treated correctly — once in window returns 0_6`() {
        // Multiple entries for same dayKey: still counts as "shown once" in that day.
        val appearances = listOf("2026-05-30", "2026-05-30")
        // Yesterday appears twice but the function uses `recentAppearanceDayKeys.count { it in window }` = 2,
        // but suppression checks yesterday IN list (true) AND twoDaysAgo IN list (false) → 0.6.
        assertEquals(0.6, rediscoveryFatigueDecay(appearances, today), 0.001)
    }
}
