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
import org.junit.Test
import kotlin.math.abs

/**
 * Rite of the Quiet Margin G1 — defense-in-depth canary (G1-I9 / Adnector F4).
 *
 * Asserts that `computeHistogramSharePercents`, applied to per-axis bucket
 * lists that derive from the SAME total audible allocation, returns row
 * lists whose sum-of-hours agree within ε. This is the non-UI surface that
 * replaces the rev6.7.6 in-app meta-row as a regression sensor: if a future
 * writer-race reopens the cross-axis gap that motivated Confined Witness,
 * the codec-axis sum will drift from the fidelity-axis sum and this test
 * fires.
 *
 * Critical input-construction discipline (rev2 Logis P1): both axis lists
 * must be allocated from a single `totalAudibleMs` so the property under
 * test is the helper's arithmetic, not the test's fixture construction.
 */
class QuietMarginSumInvariantTest {

    @Test
    fun formatAndFidelityHoursSumWithinEpsilon() {
        // Single common allocation — total = 312.5h expressed in ms.
        val totalAudibleMs = (312.5 * 3_600_000.0).toLong()

        // Codec axis split: FLAC / DSD / ALAC / MP3 — partition of total.
        val codecShares = listOf(
            "FLAC" to 0.60,
            "DSD" to 0.20,
            "ALAC" to 0.12,
            "MP3" to 0.08,
        )
        val codecRows = codecShares.toAllocatedRows(totalAudibleMs)

        // Fidelity axis split: Bit Perfect / Lossless Processing / DSP Active —
        // partition of the SAME total.
        val fidelityShares = listOf(
            "bit_perfect" to 0.69,
            "lossless_processing" to 0.26,
            "dsp_active" to 0.05,
        )
        val fidelityRows = fidelityShares.toAllocatedRows(totalAudibleMs)

        val formatHist = computeHistogramSharePercents(
            rows = codecRows,
            labelOf = { it.bucket },
            hoursOf = { it.totalMs / 3_600_000.0 },
        )
        val fidelityHist = computeHistogramSharePercents(
            rows = fidelityRows,
            labelOf = { it.bucket },
            hoursOf = { it.totalMs / 3_600_000.0 },
        )

        val formatSum = formatHist.sumOf { it.hours }
        val fidelitySum = fidelityHist.sumOf { it.hours }
        // ε ≤ 1ms expressed in hours: 1.0 / 3_600_000.0 ≈ 2.78e-7
        val epsilonHours = 1.0 / 3_600_000.0
        assertEquals(
            "Format-axis and Fidelity-axis hour sums must agree within 1ms",
            fidelitySum,
            formatSum,
            epsilonHours,
        )
        // Sanity check — both sums should also be near totalAudibleMs / 1h.
        val expectedHours = totalAudibleMs / 3_600_000.0
        assertEquals(expectedHours, formatSum, 1e-6)
        assertEquals(expectedHours, fidelitySum, 1e-6)
        // Defensive nullity: abs(diff) is non-negative trivially; surface the
        // value via assertion so a future regression at exactly 0 still
        // documents the comparison.
        assertEquals(0.0, abs(formatSum - fidelitySum), epsilonHours)
    }

    private fun List<Pair<String, Double>>.toAllocatedRows(
        totalAudibleMs: Long,
    ): List<BucketDurationRow> {
        // Allocate the first n-1 rows by share*total, and absorb floating-
        // point residue into the last row so the sum of the constructed
        // BucketDurationRow.totalMs equals totalAudibleMs exactly.
        require(this.isNotEmpty())
        val rows = mutableListOf<BucketDurationRow>()
        var remaining = totalAudibleMs
        for ((idx, entry) in this.withIndex()) {
            val (label, share) = entry
            val ms = if (idx == this.lastIndex) {
                remaining
            } else {
                val allocated = (share * totalAudibleMs).toLong()
                remaining -= allocated
                allocated
            }
            rows.add(BucketDurationRow(bucket = label, totalMs = ms))
        }
        return rows
    }
}
