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
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure-function tests for the lineage-one-shot evaluator in
 * [SanctumLaurelReducers].
 *
 * Streak / vigil / day-streak / normalizeArtistId reducers are covered in
 * [SanctumPureFunctionTest]; this file owns the §4 lineage one-shots
 * (Ten Taps, First Watch, Lossless Catalog, DSD-Rich Catalog).
 *
 * The pre-rite `projectListenerLaurelsBelowFloor` projection was retired by
 * the Rite of the Floored Witness (2026-05-30); its EmptyBelowFloor /
 * Ready-with-one-shots / sort behaviors are now an inline branch in
 * [com.voxmachinaaudio.player.ui.viewmodel.SanctumViewModel.computeListenerLaurelsState],
 * and the regression-guard for the enrichment invariant (every below-floor
 * one-shot returns with `conferredAt != null` via the now-seed) lives in
 * [com.voxmachinaaudio.player.ui.viewmodel.ListenerLaurelsBelowFloorEnrichmentTest].
 */
class SanctumLaurelReducersTest {

    private fun snapshot(
        totalAudibleMs: Long = 0L,
        lifetimeMaxLibrarySize: Long = 0L,
        latestLosslessRatioX10000: Int = 0,
        latestDsdRatioX10000: Int = 0,
        oneShotTenTapsAtTs: Long? = null,
        oneShotFirstWatchAtTs: Long? = null,
    ): LaurelInputSnapshot = LaurelInputSnapshot(
        lifetimeMaxLibrarySize = lifetimeMaxLibrarySize,
        latestLosslessRatioX10000 = latestLosslessRatioX10000,
        latestDsdRatioX10000 = latestDsdRatioX10000,
        oneShotTenTapsAtTs = oneShotTenTapsAtTs,
        oneShotFirstWatchAtTs = oneShotFirstWatchAtTs,
        totalAudibleMs = totalAudibleMs,
        // Wider Measure G1 additions — not under test here; zero-filled for compilation
        twilightAudibleMs = 0L,
        bpAudibleMs = 0L,
        wholeTrackCount = 0L,
        sessionStartCount = 0L,
        peakDayAudibleMs = 0L,
        peakSingleSongPlays = 0L,
    )

    // ── evaluateLineageOneShots ──

    @Test
    fun `evaluateLineageOneShots empty snapshot returns empty list`() {
        assertTrue(evaluateLineageOneShots(snapshot()).isEmpty())
    }

    @Test
    fun `evaluateLineageOneShots Ten Taps grants when stamp present`() {
        val earned = evaluateLineageOneShots(snapshot(oneShotTenTapsAtTs = 1L))
        assertEquals(1, earned.size)
        assertEquals(LaurelCatalog.tenTaps.rankPath, earned.single().rankPath)
    }

    @Test
    fun `evaluateLineageOneShots First Watch grants when stamp present`() {
        val earned = evaluateLineageOneShots(snapshot(oneShotFirstWatchAtTs = 1L))
        assertEquals(1, earned.size)
        assertEquals(LaurelCatalog.firstWatch.rankPath, earned.single().rankPath)
    }

    @Test
    fun `evaluateLineageOneShots Lossless Catalog requires BOTH ratio and size`() {
        // Only ratio meets threshold; size below floor — does NOT grant.
        val ratioOnly = evaluateLineageOneShots(
            snapshot(
                latestLosslessRatioX10000 = SanctumThresholds.LOSSLESS_CATALOG_RATIO_THRESHOLD,
                lifetimeMaxLibrarySize = SanctumThresholds.LOSSLESS_CATALOG_SIZE_FLOOR - 1L,
            )
        )
        assertTrue("Ratio alone must not grant Lossless Catalog", ratioOnly.isEmpty())

        // Only size meets floor; ratio below threshold — does NOT grant.
        val sizeOnly = evaluateLineageOneShots(
            snapshot(
                latestLosslessRatioX10000 = SanctumThresholds.LOSSLESS_CATALOG_RATIO_THRESHOLD - 1,
                lifetimeMaxLibrarySize = SanctumThresholds.LOSSLESS_CATALOG_SIZE_FLOOR,
            )
        )
        assertTrue("Size alone must not grant Lossless Catalog", sizeOnly.isEmpty())

        // Both meet → grants.
        val both = evaluateLineageOneShots(
            snapshot(
                latestLosslessRatioX10000 = SanctumThresholds.LOSSLESS_CATALOG_RATIO_THRESHOLD,
                lifetimeMaxLibrarySize = SanctumThresholds.LOSSLESS_CATALOG_SIZE_FLOOR,
            )
        )
        assertEquals(1, both.size)
        assertEquals(LaurelCatalog.losslessCatalog.rankPath, both.single().rankPath)
    }

    @Test
    fun `evaluateLineageOneShots DSD-Rich Catalog requires BOTH ratio and derived count`() {
        // DSD count = lifetimeMaxLibrarySize * ratio / 10000. Need count >= floor (100).
        // Ratio @ 30% with size 100 → count = 30 → below floor.
        val ratioOnly = evaluateLineageOneShots(
            snapshot(
                latestDsdRatioX10000 = SanctumThresholds.DSD_RICH_CATALOG_RATIO_THRESHOLD,
                lifetimeMaxLibrarySize = 100L,
            )
        )
        assertTrue("Insufficient DSD count must not grant", ratioOnly.isEmpty())

        // Ratio at threshold, library size that pushes count to floor exactly.
        // Account for integer truncation in (size * ratio) / 10_000 — use the
        // ceiling division so the derived count clears the floor.
        val ratio = SanctumThresholds.DSD_RICH_CATALOG_RATIO_THRESHOLD.toLong()
        val numerator = SanctumThresholds.DSD_RICH_CATALOG_SONG_FLOOR * 10_000L
        val sizeFloor = (numerator + ratio - 1L) / ratio
        val both = evaluateLineageOneShots(
            snapshot(
                latestDsdRatioX10000 = SanctumThresholds.DSD_RICH_CATALOG_RATIO_THRESHOLD,
                lifetimeMaxLibrarySize = sizeFloor,
            )
        )
        assertEquals(1, both.size)
        assertEquals(LaurelCatalog.dsdRichCatalog.rankPath, both.single().rankPath)

        // Ratio below threshold → DSD-Rich Catalog does NOT grant even with huge library.
        // Lossless ratio is placed in the dead-band (5000 bp) so Steward is also suppressed
        // — this test asserts the DSD grant specifically, not the full list shape.
        val ratioBelow = evaluateLineageOneShots(
            snapshot(
                latestDsdRatioX10000 = SanctumThresholds.DSD_RICH_CATALOG_RATIO_THRESHOLD - 1,
                latestLosslessRatioX10000 = 5_000, // dead-band: neither Steward nor Lossless
                lifetimeMaxLibrarySize = 1_000_000L,
            )
        )
        assertTrue(
            "Sub-threshold DSD ratio must not grant DSD-Rich Catalog",
            ratioBelow.none { it.rankPath == LaurelCatalog.dsdRichCatalog.rankPath },
        )
    }

    @Test
    fun `evaluateLineageOneShots all four together grants all four`() {
        val earned = evaluateLineageOneShots(
            snapshot(
                oneShotTenTapsAtTs = 1L,
                oneShotFirstWatchAtTs = 2L,
                latestLosslessRatioX10000 = SanctumThresholds.LOSSLESS_CATALOG_RATIO_THRESHOLD,
                lifetimeMaxLibrarySize = 10_000L, // covers both lossless size floor + dsd count floor
                latestDsdRatioX10000 = SanctumThresholds.DSD_RICH_CATALOG_RATIO_THRESHOLD,
            )
        )
        assertEquals(4, earned.size)
    }

    // ── projectListenerLaurelsBelowFloor section retired by Rite of the
    // Floored Witness (2026-05-30). Behavioral invariants live in
    // ListenerLaurelsBelowFloorEnrichmentTest.
}
