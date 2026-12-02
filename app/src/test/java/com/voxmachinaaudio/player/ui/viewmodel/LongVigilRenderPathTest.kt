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

// Rite of the Reconciled Vigil — Gate A: render-path guard (JVM unit test, no Android/Room).
package com.voxmachinaaudio.player.ui.viewmodel

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Rite of the Reconciled Vigil — Gate A render-path guard.
 *
 * Proves that [LongVigilState.Ready.toDisplayLines] produces exactly
 * [LongVigilState.VIGIL_ROW_COUNT] (== 10) [VigilLine]s, that index 3 carries
 * the wayward whole-track count as a plain number (no " of " fraction), and that
 * a 9-element descriptions list triggers the [require] guard (which would crash the
 * chapter if the four atomic sites were updated inconsistently).
 *
 * Pure Kotlin — no Room, no Android framework, no coroutines.
 */
class LongVigilRenderPathTest {

    private val tenDescriptions = List(LongVigilState.VIGIL_ROW_COUNT) { i -> "desc[$i]" }

    private fun makeReady(waywardWholeTracks: Long = 287L) = LongVigilState.Ready(
        daysKindled = 100L,
        audibleHours = 50.0,
        tracksHeardWhole = 200L,
        tracksStarted = 250L,
        waywardWholeTracks = waywardWholeTracks,
        calendarStreakCurrent = 7L,
        calendarStreakBest = 21L,
        longestSessionMs = 3_600_000L,
        bpCompletions = 180L,
        bpStreakCurrent = 5L,
        bpStreakBest = 15L,
    )

    @Test
    fun toDisplayLines_returns_exactly_VIGIL_ROW_COUNT_lines() {
        val lines = makeReady().toDisplayLines(tenDescriptions)
        assertEquals(
            "toDisplayLines must return exactly VIGIL_ROW_COUNT lines",
            LongVigilState.VIGIL_ROW_COUNT,
            lines.size,
        )
    }

    @Test
    fun VIGIL_ROW_COUNT_equals_10() {
        assertEquals("VIGIL_ROW_COUNT must be 10 after the 9→10 gate-A change", 10, LongVigilState.VIGIL_ROW_COUNT)
    }

    @Test
    fun index3_is_plain_wayward_count_with_no_of_fraction() {
        val waywardCount = 287L
        val lines = makeReady(waywardWholeTracks = waywardCount).toDisplayLines(tenDescriptions)
        val waywardLine = lines[3]
        // Must contain the count
        assertTrue(
            "index 3 number must contain the wayward count",
            waywardLine.number.contains("287"),
        )
        // Must NOT be a fraction — the wayward row is a plain count, no " of "
        assertFalse(
            "index 3 must not contain ' of ' (wayward row has no denominator)",
            waywardLine.number.contains(" of "),
        )
    }

    @Test
    fun index2_is_covenant_fraction_with_of() {
        val lines = makeReady().toDisplayLines(tenDescriptions)
        val covenantLine = lines[2]
        assertTrue(
            "index 2 (covenant) must contain ' of ' fraction",
            covenantLine.number.contains(" of "),
        )
    }

    @Test
    fun toDisplayLines_throws_when_descriptions_list_is_too_short() {
        val nineDescriptions = List(9) { i -> "desc[$i]" }
        try {
            makeReady().toDisplayLines(nineDescriptions)
            throw AssertionError("Expected IllegalArgumentException from require() but no exception was thrown")
        } catch (e: IllegalArgumentException) {
            // Expected — the require() guard in toDisplayLines must fire
        }
    }

    @Test
    fun toDisplayLines_uses_description_at_matching_index() {
        val descriptions = List(LongVigilState.VIGIL_ROW_COUNT) { i -> "LABEL_$i" }
        val lines = makeReady().toDisplayLines(descriptions)
        for (i in 0 until LongVigilState.VIGIL_ROW_COUNT) {
            assertEquals("description at index $i must match", "LABEL_$i", lines[i].description)
        }
    }
}
