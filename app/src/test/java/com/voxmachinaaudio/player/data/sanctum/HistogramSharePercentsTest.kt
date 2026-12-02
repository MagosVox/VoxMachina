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

import com.voxmachinaaudio.player.data.db.sanctum.BucketDurationRow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import kotlin.math.abs
import org.junit.Test

/**
 * Path-level proof for [computeHistogramSharePercents] — the pure per-axis
 * sharePercent arithmetic extracted from `SanctumViewModel.computeWitnessedAudibleState`
 * in Tributary Sanctum rev6.7.5 (closes the standing Logis P1 on the
 * rev6.7.4 codec-axis bugfix).
 *
 * Same-axis denominator is the load-bearing doctrine; these cases prove
 * sum-to-100 by construction across the cardinality / floating-point /
 * zero-filter axes and guard the Juris bonus catch (single-codec listener
 * cannot trip the `require(sharePercent in 0.0..100.0)` invariant in
 * `SanctumShareSnapshot.HistogramRow.init`).
 */
class HistogramSharePercentsTest {

    private fun row(bucket: String, totalMs: Long) = BucketDurationRow(bucket, totalMs)

    private fun labelOf(r: BucketDurationRow): String = r.bucket
    private fun hoursOf(r: BucketDurationRow): Double = r.totalMs / 3_600_000.0

    @Test
    fun `empty input returns empty output`() {
        val result = computeHistogramSharePercents(emptyList(), ::labelOf, ::hoursOf)
        assertTrue("expected empty output, got $result", result.isEmpty())
    }

    @Test
    fun `single row returns one row at 100 percent`() {
        val result = computeHistogramSharePercents(
            listOf(row("FLAC", 1_000L)),
            ::labelOf,
            ::hoursOf,
        )
        assertEquals(1, result.size)
        assertEquals("FLAC", result[0].label)
        assertEquals(100.0, result[0].sharePercent, 0.0)
    }

    @Test
    fun `two equal rows split 50_50`() {
        val result = computeHistogramSharePercents(
            listOf(row("FLAC", 500L), row("MP3", 500L)),
            ::labelOf,
            ::hoursOf,
        )
        assertEquals(2, result.size)
        assertEquals(50.0, result[0].sharePercent, 0.0)
        assertEquals(50.0, result[1].sharePercent, 0.0)
        assertEquals(100.0, result.sumOf { it.sharePercent }, 0.0)
    }

    @Test
    fun `three uneven rows sum to 100 with exact integer ratios`() {
        val result = computeHistogramSharePercents(
            listOf(row("FLAC", 700L), row("MP3", 200L), row("WAV", 100L)),
            ::labelOf,
            ::hoursOf,
        )
        assertEquals(70.0, result[0].sharePercent, 0.0)
        assertEquals(20.0, result[1].sharePercent, 0.0)
        assertEquals(10.0, result[2].sharePercent, 0.0)
        assertEquals(100.0, result.sumOf { it.sharePercent }, 0.0)
    }

    @Test
    fun `zero-duration tail row is filtered and does not inflate denominator`() {
        val result = computeHistogramSharePercents(
            listOf(row("FLAC", 1_000L), row("WAV", 0L)),
            ::labelOf,
            ::hoursOf,
        )
        assertEquals("zero row must be filtered before sum", 1, result.size)
        assertEquals("FLAC", result[0].label)
        // Denominator = 1000, NOT 1000+0 (which would happen to match here
        // but the contract is filter-before-sum so a future negative or
        // sentinel row can't poison the math).
        assertEquals(100.0, result[0].sharePercent, 0.0)
    }

    @Test
    fun `floating point precision sums within 1e-9 of 100 for 333_333_334 split`() {
        val result = computeHistogramSharePercents(
            listOf(row("a", 333L), row("b", 333L), row("c", 334L)),
            ::labelOf,
            ::hoursOf,
        )
        val sum = result.sumOf { it.sharePercent }
        assertTrue("sum=$sum drifted further than 1e-9 from 100.0", abs(sum - 100.0) < 1e-9)
    }

    @Test
    fun `single-codec listener yields exactly 100 percent guarding HistogramRow init require`() {
        // rev6.7.4 Juris bonus catch: pre-fix path could over-sum a single
        // codec past 100% when paired with cross-axis denominator. New helper
        // is same-axis-sum by construction, so single-row output must be
        // exactly 100.0 — satisfies SanctumShareSnapshot.HistogramRow.init's
        // require(sharePercent in 0.0..100.0) for any non-zero totalMs.
        listOf(1L, 999L, 1_234_567L, Long.MAX_VALUE / 1_000L).forEach { ms ->
            val result = computeHistogramSharePercents(
                listOf(row("FLAC", ms)),
                ::labelOf,
                ::hoursOf,
            )
            assertEquals(
                "single-codec listener with totalMs=$ms must yield exactly 100.0",
                100.0,
                result[0].sharePercent,
                0.0,
            )
            assertTrue(
                "single-codec sharePercent=${result[0].sharePercent} must satisfy 0..100 invariant",
                result[0].sharePercent in 0.0..100.0,
            )
        }
    }

    @Test
    fun `labelOf identity is preserved verbatim`() {
        // Defends against any future regression that normalizes labels
        // inside the helper (would violate [[feedback-consume-what-is-published]]).
        val sentinel = "::SENTINEL::"
        val result = computeHistogramSharePercents(
            rows = listOf(row("FLAC", 500L), row("DSD", 500L)),
            labelOf = { "$sentinel${it.bucket}" },
            hoursOf = ::hoursOf,
        )
        assertEquals("${sentinel}FLAC", result[0].label)
        assertEquals("${sentinel}DSD", result[1].label)
    }
}
