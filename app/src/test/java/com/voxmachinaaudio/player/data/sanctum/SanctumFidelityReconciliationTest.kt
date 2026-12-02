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
import org.junit.Test

/**
 * Reconciliation test for the Fidelity sub-table union-denominated reducer.
 *
 * **Law XXV (named reconciliation test):** asserts that when the fidelity rows list
 * is summed, it reconciles with [sumAllAudibleDurationMsUnion] converted to hours —
 * for a fixture carrying covenant + heretical + Penitent intervals.
 *
 * The invariant is: Σ fidelity rows (hours) == unionTotal (ms) / MS_PER_HOUR_DOUBLE,
 * exact (Fidelity has no residual — the three road summands ARE the union).
 *
 * Pure-function suite — no Room, no coroutines, no Android dependency.
 * Rite of the Reconciled Audible — Gate A.
 */
class SanctumFidelityReconciliationTest {

    // ── fixture helpers ──

    private fun row(bucket: String, totalMs: Long) = BucketDurationRow(bucket, totalMs)

    private fun label(raw: String): String = when (raw) {
        "BIT_PERFECT" -> "Bit Perfect"
        "LOSSLESS_PROCESSING" -> "Lossless Processing"
        "DSP_ACTIVE" -> "DSP Active"
        "heretical_listening" -> "Heretical"
        "penitent_listening" -> "Penitent"
        else -> raw
    }

    // ── reconciliation invariant ──

    /**
     * Core invariant: Σ fidelity rows (hours) == unionTotalMs / MS_PER_HOUR_DOUBLE.
     * Fixture: 3 covenant rows + heretical + Penitent.
     *
     * Uses exact double equality after rounding to 9 decimal places to absorb
     * floating-point noise in the per-row division without hiding real discrepancies.
     */
    @Test
    fun `fidelity rows sum to union total — covenant plus heretical plus Penitent fixture`() {
        // Fixture — all durations in ms; the union is their exact sum.
        val covenantBpMs = 3_600_000L          // 1.0 h BIT_PERFECT
        val covenantLpMs = 7_200_000L          // 2.0 h LOSSLESS_PROCESSING
        val covenantDspMs = 1_800_000L         // 0.5 h DSP_ACTIVE
        val hereticalMs = 36_000_000L          // 10.0 h heretical
        val penitentMs = 5_400_000L            // 1.5 h Penitent
        val unionTotalMs = covenantBpMs + covenantLpMs + covenantDspMs + hereticalMs + penitentMs

        val covenantRows = listOf(
            row("BIT_PERFECT", covenantBpMs),
            row("LOSSLESS_PROCESSING", covenantLpMs),
            row("DSP_ACTIVE", covenantDspMs),
        )

        val result = computeFidelityRowsWithUnionDenom(
            covenantRows = covenantRows,
            hereticalMs = hereticalMs,
            penitentMs = penitentMs,
            unionTotalMs = unionTotalMs,
            labelOf = { label(it.bucket) },
            hereticalLabel = label("heretical_listening"),
            penitentLabel = label("penitent_listening"),
        )

        // All five rows present.
        assertEquals("expected 5 fidelity rows", 5, result.size)

        // Σ hours == unionTotalMs / MS_PER_HOUR_DOUBLE (exact after rounding to 9dp).
        val sumHours = result.sumOf { it.hours }
        val expectedHours = unionTotalMs / SanctumTime.MS_PER_HOUR_DOUBLE
        assertEquals(
            "Σ fidelity hours must equal union total hours (Law XXV reconciliation invariant)",
            expectedHours.toBigDecimal().setScale(9, java.math.RoundingMode.HALF_UP),
            sumHours.toBigDecimal().setScale(9, java.math.RoundingMode.HALF_UP),
        )
    }

    @Test
    fun `fidelity rows sharePercent sums to 100 percent — union-denominated`() {
        val covenantBpMs = 3_600_000L
        val covenantLpMs = 7_200_000L
        val hereticalMs = 18_000_000L
        val penitentMs = 7_200_000L
        val unionTotalMs = covenantBpMs + covenantLpMs + hereticalMs + penitentMs

        val result = computeFidelityRowsWithUnionDenom(
            covenantRows = listOf(
                row("BIT_PERFECT", covenantBpMs),
                row("LOSSLESS_PROCESSING", covenantLpMs),
            ),
            hereticalMs = hereticalMs,
            penitentMs = penitentMs,
            unionTotalMs = unionTotalMs,
            labelOf = { label(it.bucket) },
            hereticalLabel = label("heretical_listening"),
            penitentLabel = label("penitent_listening"),
        )

        val sumShare = result.sumOf { it.sharePercent }
        // Allow 0.001% floating-point tolerance; a real discrepancy is orders of magnitude larger.
        assertEquals(
            "Σ sharePercent must be 100.0%",
            100.0, sumShare, 0.001,
        )
    }

    // ── set-apart flag ──

    @Test
    fun `covenant rows carry setApart false and wayward rows carry setApart true`() {
        val unionMs = 10_000_000L
        val result = computeFidelityRowsWithUnionDenom(
            covenantRows = listOf(row("BIT_PERFECT", 3_000_000L)),
            hereticalMs = 5_000_000L,
            penitentMs = 2_000_000L,
            unionTotalMs = unionMs,
            labelOf = { label(it.bucket) },
            hereticalLabel = label("heretical_listening"),
            penitentLabel = label("penitent_listening"),
        )

        val covenantRows = result.filter { !it.setApart }
        val waywardRows = result.filter { it.setApart }

        assertEquals("one covenant row", 1, covenantRows.size)
        assertEquals("two set-apart wayward rows", 2, waywardRows.size)
        assertEquals("Bit Perfect", covenantRows.single().label)
        assertEquals("Heretical", waywardRows[0].label)
        assertEquals("Penitent", waywardRows[1].label)
    }

    // ── edge cases ──

    @Test
    fun `empty union returns empty list`() {
        val result = computeFidelityRowsWithUnionDenom(
            covenantRows = emptyList(),
            hereticalMs = 0L,
            penitentMs = 0L,
            unionTotalMs = 0L,
            labelOf = { label(it.bucket) },
            hereticalLabel = label("heretical_listening"),
            penitentLabel = label("penitent_listening"),
        )
        assertTrue("empty union must produce empty list", result.isEmpty())
    }

    @Test
    fun `zero-duration wayward road produces no set-apart row for that road`() {
        val covenantMs = 3_600_000L
        val result = computeFidelityRowsWithUnionDenom(
            covenantRows = listOf(row("BIT_PERFECT", covenantMs)),
            hereticalMs = 0L,      // no heretical listening
            penitentMs = 0L,       // no Penitent listening
            unionTotalMs = covenantMs,
            labelOf = { label(it.bucket) },
            hereticalLabel = label("heretical_listening"),
            penitentLabel = label("penitent_listening"),
        )
        // Only the one covenant row — no set-apart rows for zero-duration roads.
        assertEquals(1, result.size)
        assertEquals("Bit Perfect", result.single().label)
        assertEquals(false, result.single().setApart)
    }

    @Test
    fun `pure-wayward listener — only heretical and Penitent rows`() {
        val hereticalMs = 10_800_000L   // 3.0 h
        val penitentMs = 3_600_000L    // 1.0 h
        val unionMs = hereticalMs + penitentMs

        val result = computeFidelityRowsWithUnionDenom(
            covenantRows = emptyList(),
            hereticalMs = hereticalMs,
            penitentMs = penitentMs,
            unionTotalMs = unionMs,
            labelOf = { label(it.bucket) },
            hereticalLabel = label("heretical_listening"),
            penitentLabel = label("penitent_listening"),
        )

        assertEquals(2, result.size)
        assertTrue("both rows set-apart", result.all { it.setApart })

        val sumHours = result.sumOf { it.hours }
        val expectedHours = unionMs / SanctumTime.MS_PER_HOUR_DOUBLE
        assertEquals(
            expectedHours.toBigDecimal().setScale(9, java.math.RoundingMode.HALF_UP),
            sumHours.toBigDecimal().setScale(9, java.math.RoundingMode.HALF_UP),
        )
    }
}
