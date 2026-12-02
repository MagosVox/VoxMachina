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

import com.voxmachinaaudio.player.data.db.sanctum.FidelityRow
import com.voxmachinaaudio.player.data.db.sanctum.SessionRow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Pure-function tests for the reducers in [SanctumLaurelReducers]. Mirrors the
 * spirit of the prior Chronicler-era pure-function suite while retargeting at
 * the rev6.4.1 event-log spine reducers.
 *
 * Coverage spans:
 *  - [normalizeArtistId] — string normalization for refrain grouping keys.
 *  - [computeCurrentBpStreak] — BP-pure suffix count over recent SessionRows.
 *  - [computeBestBpStreak] — longest contiguous BP-pure run over all SessionRows.
 *  - [computeLongestVigil] — longest fidelity-run with sub-5-min gaps.
 *  - [computeDayStreak] — current/best calendar streak with yesterday-anchor.
 *
 * Per [[feedback-no-async-integration-tests-for-diagnostic-ui]] — pure-function
 * suite; no Room, no coroutines, no Android.
 */
class SanctumPureFunctionTest {

    // ── normalizeArtistId ──

    @Test
    fun `normalizeArtistId returns empty for null`() {
        assertEquals("", normalizeArtistId(null))
    }

    @Test
    fun `normalizeArtistId returns empty for blank string`() {
        assertEquals("", normalizeArtistId("   "))
    }

    @Test
    fun `normalizeArtistId lowercases and trims`() {
        assertEquals("pink floyd", normalizeArtistId("  Pink Floyd  "))
    }

    /**
     * Witnesses the `Locale.getDefault()` ASCII-region behavior admitted by the
     * KDoc on [normalizeArtistId] (Rite of the Cased Cohort 2026-05-26). On any
     * ASCII-only input the locale choice is invisible — `"Madonna"` collapses to
     * `"madonna"` under both `Locale.ROOT` and `Locale.getDefault()` on en-US,
     * de-DE, etc. This fixture is the test witness for the KDoc-truth correction;
     * if the lowercase locale ever shifts the result changes for non-ASCII inputs
     * (e.g. Turkish dotless-i), and this test guards the ASCII baseline.
     */
    @Test
    fun `normalizeArtistId folds ASCII single-token input deterministically`() {
        assertEquals("madonna", normalizeArtistId("Madonna"))
    }

    @Test
    fun `normalizeArtistId collapses inner whitespace runs to one space`() {
        assertEquals("miles davis", normalizeArtistId("Miles   Davis"))
    }

    @Test
    fun `normalizeArtistId preserves already-normalized input`() {
        assertEquals("the dark side of the moon", normalizeArtistId("the dark side of the moon"))
    }

    @Test
    fun `normalizeArtistId folds tabs and mixed whitespace`() {
        assertEquals("acme inc", normalizeArtistId("\tACME\tINC\t"))
    }

    // ── computeCurrentBpStreak (rows are startTs DESC; tail-walk semantics) ──

    @Test
    fun `computeCurrentBpStreak empty list returns 0`() {
        assertEquals(0, computeCurrentBpStreak(emptyList()))
    }

    @Test
    fun `computeCurrentBpStreak all-BP rows counts size`() {
        val rows = List(4) { SessionRow(startTs = 100L - it, endTs = 200L - it, intValue = BP_PURE_BIT) }
        assertEquals(4, computeCurrentBpStreak(rows))
    }

    @Test
    fun `computeCurrentBpStreak stops at first non-BP from the tail`() {
        // DESC order: newest first. The "current" streak counts contiguous BP
        // sessions from the newest end; a non-BP row breaks the count.
        val rows = listOf(
            SessionRow(startTs = 500L, endTs = 600L, intValue = BP_PURE_BIT),
            SessionRow(startTs = 400L, endTs = 500L, intValue = BP_PURE_BIT),
            SessionRow(startTs = 300L, endTs = 400L, intValue = 0L), // non-BP
            SessionRow(startTs = 200L, endTs = 300L, intValue = BP_PURE_BIT),
        )
        assertEquals(2, computeCurrentBpStreak(rows))
    }

    @Test
    fun `computeCurrentBpStreak treats null intValue as non-BP`() {
        val rows = listOf(
            SessionRow(startTs = 500L, endTs = 600L, intValue = BP_PURE_BIT),
            SessionRow(startTs = 400L, endTs = 500L, intValue = null),
        )
        assertEquals(1, computeCurrentBpStreak(rows))
    }

    // ── computeBestBpStreak (rows are startTs ASC) ──

    @Test
    fun `computeBestBpStreak empty list returns 0`() {
        assertEquals(0, computeBestBpStreak(emptyList()))
    }

    @Test
    fun `computeBestBpStreak single BP row returns 1`() {
        val rows = listOf(SessionRow(startTs = 100L, endTs = 200L, intValue = BP_PURE_BIT))
        assertEquals(1, computeBestBpStreak(rows))
    }

    @Test
    fun `computeBestBpStreak finds longest contiguous run across gaps`() {
        val rows = listOf(
            SessionRow(100L, 200L, BP_PURE_BIT),
            SessionRow(200L, 300L, BP_PURE_BIT),
            SessionRow(300L, 400L, 0L),                 // breaks run (length 2 so far)
            SessionRow(400L, 500L, BP_PURE_BIT),
            SessionRow(500L, 600L, BP_PURE_BIT),
            SessionRow(600L, 700L, BP_PURE_BIT),         // run of 3
            SessionRow(700L, 800L, 0L),
        )
        assertEquals(3, computeBestBpStreak(rows))
    }

    // ── computeLongestVigil (5-min gap threshold) ──

    @Test
    fun `computeLongestVigil empty list returns 0L`() {
        assertEquals(0L, computeLongestVigil(emptyList()))
    }

    @Test
    fun `computeLongestVigil single row returns its duration`() {
        val rows = listOf(FidelityRow(startTs = 0L, endTs = 90_000L, value = "BIT_PERFECT"))
        assertEquals(90_000L, computeLongestVigil(rows))
    }

    @Test
    fun `computeLongestVigil treats 5-min gap as vigil break`() {
        val gap = VIGIL_GAP_THRESHOLD_MS  // 5 * 60_000 = 300_000ms
        val rows = listOf(
            FidelityRow(startTs = 0L, endTs = 60_000L, value = "BIT_PERFECT"),                  // 1 min
            FidelityRow(startTs = 60_000L + gap, endTs = 60_000L + gap + 90_000L, value = "BIT_PERFECT"), // 1.5 min
        )
        // gap of exactly 5 min breaks the vigil — longest is max(60_000, 90_000) = 90_000.
        assertEquals(90_000L, computeLongestVigil(rows))
    }

    @Test
    fun `computeLongestVigil treats just-under-5-min gap as continuing`() {
        val gap = VIGIL_GAP_THRESHOLD_MS - 1L
        val rows = listOf(
            FidelityRow(startTs = 0L, endTs = 60_000L, value = "BIT_PERFECT"),
            FidelityRow(startTs = 60_000L + gap, endTs = 60_000L + gap + 90_000L, value = "BIT_PERFECT"),
        )
        // gap < 5 min → vigil continues; sum = 60_000 + 90_000 = 150_000ms.
        assertEquals(150_000L, computeLongestVigil(rows))
    }

    @Test
    fun `computeLongestVigil picks longest of multiple vigils`() {
        val gap = VIGIL_GAP_THRESHOLD_MS + 1L
        val rows = listOf(
            FidelityRow(0L, 30_000L, "BIT_PERFECT"),
            FidelityRow(30_000L + gap, 30_000L + gap + 120_000L, "BIT_PERFECT"),  // 2 min vigil — longest
            FidelityRow(30_000L + gap + 120_000L + gap, 30_000L + gap + 120_000L + gap + 60_000L, "BIT_PERFECT"),
        )
        assertEquals(120_000L, computeLongestVigil(rows))
    }

    @Test
    fun `computeLongestVigil handles unsorted input via defensive sort`() {
        val rows = listOf(
            FidelityRow(200_000L, 260_000L, "BIT_PERFECT"),
            FidelityRow(0L, 60_000L, "BIT_PERFECT"),
        ).reversed()
        // Gap = 200_000 - 60_000 = 140_000 < 5 min → continues; sum = 120_000.
        assertEquals(120_000L, computeLongestVigil(rows))
    }

    // ── computeDayStreak (yesterday-anchor permitted) ──

    @Test
    fun `computeDayStreak empty returns 0 to 0`() {
        assertEquals(0 to 0, computeDayStreak(emptyList(), todayKey = "2026-05-25"))
    }

    @Test
    fun `computeDayStreak today-anchored consecutive run`() {
        val keys = listOf("2026-05-25", "2026-05-24", "2026-05-23")
        assertEquals(3 to 3, computeDayStreak(keys, todayKey = "2026-05-25"))
    }

    @Test
    fun `computeDayStreak yesterday-anchored counts current`() {
        val keys = listOf("2026-05-24", "2026-05-23")
        val (current, _) = computeDayStreak(keys, todayKey = "2026-05-25")
        assertEquals(2, current)
    }

    @Test
    fun `computeDayStreak older-than-yesterday anchor zeros current keeps best`() {
        val keys = listOf("2026-05-22", "2026-05-21", "2026-05-20")
        val (current, best) = computeDayStreak(keys, todayKey = "2026-05-25")
        assertEquals(0, current)
        assertEquals(3, best)
    }

    @Test
    fun `computeDayStreak gap in middle preserves best across the gap`() {
        val keys = listOf(
            "2026-05-25", "2026-05-24",
            "2026-05-20", "2026-05-19", "2026-05-18",
        )
        val (current, best) = computeDayStreak(keys, todayKey = "2026-05-25")
        assertEquals(2, current)
        assertEquals(3, best)
    }

    // ── computeDisciplinedHandRatio (Wider Measure G1.4) ──

    @Test
    fun `computeDisciplinedHandRatio below-floor returns null`() {
        // 49h total — one hour shy of the 50h floor
        val totalMs = 49L * 3_600_000L
        assertNull(computeDisciplinedHandRatio(bpMs = totalMs, totalMs = totalMs))
    }

    @Test
    fun `computeDisciplinedHandRatio at-floor returns basis points`() {
        // Exactly at 50h floor; 25h BP of 50h total = 50% = 5000 bp
        val totalMs = DISCIPLINED_HAND_FLOOR_MS
        val bpMs = totalMs / 2
        assertEquals(5_000, computeDisciplinedHandRatio(bpMs = bpMs, totalMs = totalMs))
    }

    @Test
    fun `computeDisciplinedHandRatio rounding truncates toward zero`() {
        // 1 bp = 1/10000; choose values where the naive int cast truncates
        // 1ms BP / 3ms total = 0.333...  → 3333 bp (not 3334)
        val result = computeDisciplinedHandRatio(
            bpMs = DISCIPLINED_HAND_FLOOR_MS,
            totalMs = DISCIPLINED_HAND_FLOOR_MS * 3,
        )
        assertEquals(3_333, result)
    }

    @Test
    fun `computeDisciplinedHandRatio bpMs greater than totalMs is defensively clamped to 10000`() {
        // Invariant violation — bpMs should never exceed totalMs but clamp protects
        val totalMs = DISCIPLINED_HAND_FLOOR_MS
        val bpMs = totalMs * 2  // impossible in production; defensive path under test
        assertEquals(10_000, computeDisciplinedHandRatio(bpMs = bpMs, totalMs = totalMs))
    }

    // ── computeUnhastenedRatio (Wider Measure G1.4) ──

    @Test
    fun `computeUnhastenedRatio below-floor returns null`() {
        // 99 session starts — one shy of the 100 floor
        assertNull(computeUnhastenedRatio(wholeTracks = 99L, sessionStarts = 99L))
    }

    @Test
    fun `computeUnhastenedRatio at-floor returns basis points`() {
        // Exactly at 100 starts; 60 whole-tracks of 100 starts = 60% = 6000 bp
        assertEquals(6_000, computeUnhastenedRatio(wholeTracks = 60L, sessionStarts = 100L))
    }

    @Test
    fun `computeUnhastenedRatio rounding truncates toward zero`() {
        // 1/3 ≈ 3333 bp
        assertEquals(3_333, computeUnhastenedRatio(wholeTracks = 100L, sessionStarts = 300L))
    }

    @Test
    fun `computeUnhastenedRatio wholeTracks greater than sessionStarts is defensively clamped to 10000`() {
        // Writer-emission-ordering invariant violation; clamp protects display
        assertEquals(
            10_000,
            computeUnhastenedRatio(wholeTracks = 200L, sessionStarts = 100L),
        )
    }
}
