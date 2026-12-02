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

import com.voxmachinaaudio.player.ui.viewmodel.LaurelColor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Lineage-one-shot tests for §4.29 Steward of the Faded Scrolls (Wider Measure G2.5).
 *
 * Covers:
 *  - At-floor / above-floor predicate: ratio at 4000 (40% lossless) + size ≥ 500 → earned.
 *  - Ceiling boundary: losslessRatio = 4001 → not earned (one step into dead-band).
 *  - Size-floor failure: 499 songs → not earned regardless of ratio.
 *  - Dead-band: ratio = 5000 (50% lossless) + 500 songs → neither Steward nor Lossless.
 *  - Mutual-exclusion: at losslessRatio = 9500 + 500 songs → Lossless Catalog earned,
 *    Steward NOT earned. At losslessRatio = 4000 + 500 songs → Steward earned, Lossless NOT.
 *  - Floor-exempt: totalAudibleMs = 0 + qualifying catalog → Steward earned (one-shot-hoist).
 *  - Stat-line format: losslessRatio = 2500 → "75% of your catalog is lossy".
 *  - Color assertion: earned color == [LaurelColor.Blue].
 *
 * Follows [SanctumLaurelReducersTest] test-fixture conventions.
 */
class StewardOfTheFadedScrollsTest {

    private fun snapshot(
        totalAudibleMs: Long = LAURELS_FLOOR_MS,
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
        twilightAudibleMs = 0L,
        bpAudibleMs = 0L,
        wholeTrackCount = 0L,
        sessionStartCount = 0L,
        peakDayAudibleMs = 0L,
        peakSingleSongPlays = 0L,
    )

    private fun stewardRankPath() = LaurelCatalog.stewardOfTheFadedScrolls.rankPath

    // ── at-floor: ratio exactly at ceiling AND size exactly at floor → earned ──

    @Test
    fun `Steward earned when losslessRatio equals ceiling (4000) and size equals floor (500)`() {
        val earned = evaluateLineageOneShots(
            snapshot(
                latestLosslessRatioX10000 = SanctumThresholds.STEWARD_LOSSLESS_CEILING_BP,
                lifetimeMaxLibrarySize = SanctumThresholds.STEWARD_CATALOG_SIZE_FLOOR,
            )
        )
        val steward = earned.find { it.rankPath == stewardRankPath() }
        assertTrue("Steward must be earned at exact ceiling+floor boundary", steward != null)
    }

    // ── just inside dead-band: losslessRatio = 4001 → not earned ──

    @Test
    fun `Steward NOT earned when losslessRatio is 4001 (one step into dead-band)`() {
        val earned = evaluateLineageOneShots(
            snapshot(
                latestLosslessRatioX10000 = SanctumThresholds.STEWARD_LOSSLESS_CEILING_BP + 1,
                lifetimeMaxLibrarySize = SanctumThresholds.STEWARD_CATALOG_SIZE_FLOOR,
            )
        )
        assertFalse(
            "Steward must NOT be earned at losslessRatio = 4001",
            earned.any { it.rankPath == stewardRankPath() },
        )
    }

    // ── size floor failure: 499 songs → not earned ──

    @Test
    fun `Steward NOT earned when size is 499 (below floor)`() {
        val earned = evaluateLineageOneShots(
            snapshot(
                latestLosslessRatioX10000 = 0,
                lifetimeMaxLibrarySize = SanctumThresholds.STEWARD_CATALOG_SIZE_FLOOR - 1L,
            )
        )
        assertFalse(
            "Steward must NOT be earned below the 500-song size floor",
            earned.any { it.rankPath == stewardRankPath() },
        )
    }

    // ── 100% lossy (losslessRatio = 0) + size floor → earned ──

    @Test
    fun `Steward earned when losslessRatio is 0 (100 percent lossy) and size at floor`() {
        val earned = evaluateLineageOneShots(
            snapshot(
                latestLosslessRatioX10000 = 0,
                lifetimeMaxLibrarySize = SanctumThresholds.STEWARD_CATALOG_SIZE_FLOOR,
            )
        )
        assertTrue(
            "Steward must be earned for fully-lossy catalog at size floor",
            earned.any { it.rankPath == stewardRankPath() },
        )
    }

    // ── dead-band: ratio = 5000 → neither Steward nor Lossless ──

    @Test
    fun `neither Steward nor Lossless earned when losslessRatio is 5000 (dead-band)`() {
        val earned = evaluateLineageOneShots(
            snapshot(
                latestLosslessRatioX10000 = 5_000,
                lifetimeMaxLibrarySize = SanctumThresholds.STEWARD_CATALOG_SIZE_FLOOR,
            )
        )
        assertFalse(
            "Steward must NOT be earned in dead-band (ratio = 5000)",
            earned.any { it.rankPath == stewardRankPath() },
        )
        assertFalse(
            "Lossless Catalog must NOT be earned in dead-band (ratio = 5000)",
            earned.any { it.rankPath == LaurelCatalog.losslessCatalog.rankPath },
        )
    }

    // ── mutual-exclusion: losslessCatalog threshold → Lossless earned, Steward NOT ──

    @Test
    fun `mutual exclusion — at losslessRatio 9500 Lossless Catalog earned and Steward NOT`() {
        val earned = evaluateLineageOneShots(
            snapshot(
                latestLosslessRatioX10000 = SanctumThresholds.LOSSLESS_CATALOG_RATIO_THRESHOLD,
                lifetimeMaxLibrarySize = SanctumThresholds.LOSSLESS_CATALOG_SIZE_FLOOR,
            )
        )
        assertTrue(
            "Lossless Catalog must be earned at ratio = 9500",
            earned.any { it.rankPath == LaurelCatalog.losslessCatalog.rankPath },
        )
        assertFalse(
            "Steward must NOT be earned at ratio = 9500",
            earned.any { it.rankPath == stewardRankPath() },
        )
    }

    @Test
    fun `mutual exclusion — at losslessRatio 4000 Steward earned and Lossless Catalog NOT`() {
        val earned = evaluateLineageOneShots(
            snapshot(
                latestLosslessRatioX10000 = SanctumThresholds.STEWARD_LOSSLESS_CEILING_BP,
                lifetimeMaxLibrarySize = SanctumThresholds.STEWARD_CATALOG_SIZE_FLOOR,
            )
        )
        assertTrue(
            "Steward must be earned at ratio = 4000",
            earned.any { it.rankPath == stewardRankPath() },
        )
        assertFalse(
            "Lossless Catalog must NOT be earned at ratio = 4000",
            earned.any { it.rankPath == LaurelCatalog.losslessCatalog.rankPath },
        )
    }

    // ── floor-exempt: totalAudibleMs = 0 + qualifying catalog → earned ──

    @Test
    fun `Steward earned when totalAudibleMs is 0 (floor-exempt one-shot-hoist behavior)`() {
        val earned = evaluateLineageOneShots(
            snapshot(
                totalAudibleMs = 0L,
                latestLosslessRatioX10000 = 0,
                lifetimeMaxLibrarySize = SanctumThresholds.STEWARD_CATALOG_SIZE_FLOOR,
            )
        )
        assertTrue(
            "Steward must be earned regardless of totalAudibleMs (one-shot-hoist; floor-exempt)",
            earned.any { it.rankPath == stewardRankPath() },
        )
    }

    // ── stat-line format: losslessRatio = 2500 → "75% of your catalog is lossy" ──

    @Test
    fun `Steward stat-line — losslessRatio 2500 yields 75 percent lossy`() {
        val earned = evaluateLineageOneShots(
            snapshot(
                latestLosslessRatioX10000 = 2_500,
                lifetimeMaxLibrarySize = SanctumThresholds.STEWARD_CATALOG_SIZE_FLOOR,
            )
        )
        val steward = earned.find { it.rankPath == stewardRankPath() }
        assertEquals(
            "75% of your catalog is lossy",
            steward!!.statLine,
        )
    }

    // ── color assertion: Blue (tier-coded per Regent ruling 2026-05-27) ──

    /**
     * Pins Steward's color through the evaluator path: a qualifying lossy-dominant
     * snapshot must produce an EarnedLaurel with color = LaurelColor.Blue.
     *
     * **Tier-doctrine anchor (Regent ruling 2026-05-27 — "lossy library = beginner tier"):**
     * Blue is the Acolyte-tier color across the catalog (see
     * [com.voxmachinaaudio.player.ui.viewmodel.toLaurelColor]:
     * `else -> LaurelColor.Blue` for `classSortKey >= 4`). Steward's Blue is
     * tier-coded — NOT a Regent-rationalized exception to a "lineage one-shots
     * are always Auramite" convention. A future wholesale rewrite of LaurelCatalog
     * that pattern-matches `color = LaurelColor.Auramite` onto Steward would
     * silently flatten the tier statement of the catalog-composition triptych;
     * this test pins the runtime-path asymmetry.
     */
    @Test
    fun `Steward color is LaurelColor Blue`() {
        val earned = evaluateLineageOneShots(
            snapshot(
                latestLosslessRatioX10000 = 0,
                lifetimeMaxLibrarySize = SanctumThresholds.STEWARD_CATALOG_SIZE_FLOOR,
            )
        )
        val steward = earned.find { it.rankPath == stewardRankPath() }
        assertEquals(
            "Steward of the Faded Scrolls must have LaurelColor.Blue (Acolyte tier) per Regent ruling 2026-05-27",
            LaurelColor.Blue,
            steward!!.color,
        )
    }

    /**
     * Catalog-composition triptych structural pin (Errant F2 fold-in, Regent ruling
     * 2026-05-27). Asserts the static catalog definitions for the three catalog-
     * composition lineage one-shots match the tier-doctrine framing — Steward at
     * Acolyte-tier Blue, the two summit Keepers at Summit-tier Auramite. This is
     * a structural-asymmetry guard against wholesale-rewrite pattern-match risk
     * per [[feedback-wholesale-rewrite-marker-discipline]]: a refactor that
     * collapses all five lineage one-shots onto LaurelColor.Auramite would silently
     * erase the tier statement that the Regent's "lossy library = beginner tier"
     * ruling rests on.
     *
     * Triptych:
     *   - Steward of the Faded Scrolls    → LaurelColor.Blue     (Acolyte tier)
     *   - Keeper of the Lossless Catalog  → LaurelColor.Auramite (Summit)
     *   - Keeper of the DSD-Rich Catalog  → LaurelColor.Auramite (Summit)
     *
     * If this test ever FAILS, do NOT silently rebalance the colors — surface the
     * change as an explicit Regent re-ratification of the tier doctrine.
     */
    @Test
    fun `catalog-composition triptych pins tier-coded colors`() {
        assertEquals(
            "Steward must use LaurelColor.Blue (Acolyte tier) per Regent ruling 2026-05-27 — lossy library = beginner tier",
            LaurelColor.Blue,
            LaurelCatalog.stewardOfTheFadedScrolls.color,
        )
        assertEquals(
            "Keeper of the Lossless Catalog must use LaurelColor.Auramite (Summit tier)",
            LaurelColor.Auramite,
            LaurelCatalog.losslessCatalog.color,
        )
        assertEquals(
            "Keeper of the DSD-Rich Catalog must use LaurelColor.Auramite (Summit tier)",
            LaurelColor.Auramite,
            LaurelCatalog.dsdRichCatalog.color,
        )
    }
}
