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

package com.voxmachinaaudio.player.widget

import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.JUnit4

/**
 * Gate C (Rite of the Witnessed Reskin) — bucket-selection proof tests.
 *
 * Exercises [WidgetSizeBucket.select] (pure function, no Android framework calls) and
 * [WidgetSizeBucket.selectFromOptions] (reads from a Bundle — uses plain Bundle ctor).
 *
 * ### Invariants verified
 *
 * INV-C1/C2: selection returns the correct bucket for the declared SizeF key boundaries.
 * The floor values are:
 *   - h < [WidgetSizeBucket.SLAB_HEIGHT_FLOOR_DP] → STRIP
 *   - [WidgetSizeBucket.SLAB_HEIGHT_FLOOR_DP] ≤ h < [WidgetSizeBucket.TALL_HEIGHT_FLOOR_DP] → SLAB
 *   - h ≥ [WidgetSizeBucket.TALL_HEIGHT_FLOOR_DP] → TALL
 *
 * ### Content-floor math verification (documented here, tested indirectly)
 *
 * STRIP: SizeF(100f, 56f). Samsung 1-cell = 56dp. Transport fills full height — 5 buttons
 *        each get 56dp ÷ 1 = 56dp height (≥48dp floor). STRIP selected for h < 130dp.
 *        Note: fine-grid (Samsung 56dp/cell) 2-cell allocation = 112dp < 130dp → STRIP is
 *        correct for those placements (slab content floor ~138dp cannot render at 112dp).
 * SLAB:  SizeF(100f, 130f). 64dp transport + 9dp lux + 16dp padding = 89dp fixed.
 *        Top zone ≥ 130 - 89 = 41dp. SLAB selected for 130dp ≤ h < 220dp.
 * TALL:  SizeF(100f, 220f). Top zone ≥ 220 - 89 = 131dp breathing room. TALL for h ≥ 220dp.
 *
 * Key/floor consistency: SLAB_HEIGHT_FLOOR_DP == SLAB_SIZE.height (130dp);
 * TALL_HEIGHT_FLOOR_DP == TALL_SIZE.height (220dp). Both are verified implicitly by the
 * boundary tests below.
 */
@RunWith(JUnit4::class)
class WidgetSizeBucketTest {

    // ---- select(widthDp, heightDp) pure function ----

    @Test
    fun `select returns STRIP when height is below slab floor`() {
        assertEquals(
            "h=56 (1-cell Samsung) must select STRIP",
            WidgetSizeBucket.Bucket.STRIP,
            WidgetSizeBucket.select(widthDp = 270f, heightDp = 56f),
        )
    }

    @Test
    fun `select returns STRIP when height is just below slab floor`() {
        assertEquals(
            "h=129 must select STRIP (slab floor is 130)",
            WidgetSizeBucket.Bucket.STRIP,
            WidgetSizeBucket.select(widthDp = 270f, heightDp = 129f),
        )
    }

    @Test
    fun `select returns STRIP for fine-grid 2-cell Samsung allocation`() {
        // Samsung ~56dp/cell × 2 = 112dp — below the 130dp slab floor; correctly falls to STRIP.
        assertEquals(
            "h=112 (Samsung 2-cell) must select STRIP (slab content floor ~138dp would clip)",
            WidgetSizeBucket.Bucket.STRIP,
            WidgetSizeBucket.select(widthDp = 270f, heightDp = 112f),
        )
    }

    @Test
    fun `select returns SLAB at slab floor boundary`() {
        assertEquals(
            "h=130 must select SLAB (floor inclusive; SizeF key height == floor)",
            WidgetSizeBucket.Bucket.SLAB,
            WidgetSizeBucket.select(widthDp = 270f, heightDp = WidgetSizeBucket.SLAB_HEIGHT_FLOOR_DP),
        )
    }

    @Test
    fun `select returns SLAB for standard 4x2 height`() {
        assertEquals(
            "h=150 (mid-range 4x2 allocation) must select SLAB",
            WidgetSizeBucket.Bucket.SLAB,
            WidgetSizeBucket.select(widthDp = 270f, heightDp = 150f),
        )
    }

    @Test
    fun `select returns SLAB just below tall floor`() {
        assertEquals(
            "h=219 must select SLAB (tall floor is 220)",
            WidgetSizeBucket.Bucket.SLAB,
            WidgetSizeBucket.select(widthDp = 270f, heightDp = 219f),
        )
    }

    @Test
    fun `select returns TALL at tall floor boundary`() {
        assertEquals(
            "h=220 must select TALL (floor inclusive; SizeF key height == floor)",
            WidgetSizeBucket.Bucket.TALL,
            WidgetSizeBucket.select(widthDp = 270f, heightDp = WidgetSizeBucket.TALL_HEIGHT_FLOOR_DP),
        )
    }

    @Test
    fun `select returns TALL for large allocation`() {
        assertEquals(
            "h=350 must select TALL",
            WidgetSizeBucket.Bucket.TALL,
            WidgetSizeBucket.select(widthDp = 270f, heightDp = 350f),
        )
    }

    @Test
    fun `select is width-agnostic within typical range`() {
        // Width does not affect bucket selection — height is the only discriminant.
        val bucketNarrow = WidgetSizeBucket.select(widthDp = 100f, heightDp = 56f)
        val bucketWide = WidgetSizeBucket.select(widthDp = 500f, heightDp = 56f)
        assertEquals("width must not affect bucket selection", bucketNarrow, bucketWide)
    }

    @Test
    fun `S24 Nova portrait allocation selects SLAB`() {
        // Device-confirmed: Nova Launcher on Samsung S24 (API 34) reports portrait allocation
        // 266.86dp wide × 136dp tall. Width 266.86 < old 270dp key → STRIP (wrong). With the
        // 100dp floor, height 136dp: 130 ≤ 136 < 220 → SLAB (correct — metadata visible).
        assertEquals(
            "S24 portrait 266.86×136dp must select SLAB",
            WidgetSizeBucket.Bucket.SLAB,
            WidgetSizeBucket.select(widthDp = 266.86f, heightDp = 136f),
        )
    }

    @Test
    fun `S24 Nova landscape allocation selects STRIP`() {
        // Device-confirmed: Nova Launcher on Samsung S24 (API 34) reports landscape allocation
        // 343.71dp wide × 84dp tall. Height 84dp < 130dp → STRIP (transport-only; correct for
        // genuinely short landscape slot).
        assertEquals(
            "S24 landscape 343.71×84dp must select STRIP",
            WidgetSizeBucket.Bucket.STRIP,
            WidgetSizeBucket.select(widthDp = 343.71f, heightDp = 84f),
        )
    }

    // ---- selectFromOptions(Bundle) — null path (Bundle not exercised in JVM tests) ----

    @Test
    fun `selectFromOptions returns SLAB for null bundle`() {
        assertEquals(
            "null options bundle must return SLAB (safe default, INV-C3)",
            WidgetSizeBucket.Bucket.SLAB,
            WidgetSizeBucket.selectFromOptions(null),
        )
    }

    // ---- selectFromMinHeightDp — the pure extraction exercised in JVM tests ----
    // Note: selectFromOptions(Bundle) delegates to selectFromMinHeightDp; the Bundle.getInt
    // stub in JVM tests returns 0 and cannot be seeded, so we test the pure extraction function
    // directly. The Bundle delegation is tested on-device (carried).

    @Test
    fun `selectFromMinHeightDp returns STRIP for 1-cell Samsung height`() {
        assertEquals(
            "minHeight=56dp must select STRIP",
            WidgetSizeBucket.Bucket.STRIP,
            WidgetSizeBucket.selectFromMinHeightDp(56),
        )
    }

    @Test
    fun `selectFromMinHeightDp returns SLAB for 2-cell default height`() {
        assertEquals(
            "minHeight=130dp must select SLAB",
            WidgetSizeBucket.Bucket.SLAB,
            WidgetSizeBucket.selectFromMinHeightDp(130),
        )
    }

    @Test
    fun `selectFromMinHeightDp returns TALL at TALL floor boundary`() {
        assertEquals(
            "minHeight=220dp (TALL floor) must select TALL",
            WidgetSizeBucket.Bucket.TALL,
            WidgetSizeBucket.selectFromMinHeightDp(220),
        )
    }

    @Test
    fun `selectFromMinHeightDp returns TALL for large height`() {
        assertEquals(
            "minHeight=350dp must select TALL",
            WidgetSizeBucket.Bucket.TALL,
            WidgetSizeBucket.selectFromMinHeightDp(350),
        )
    }

    @Test
    fun `selectFromMinHeightDp returns SLAB for default 130dp`() {
        assertEquals(
            "minHeight=130dp (SLAB floor) must return SLAB",
            WidgetSizeBucket.Bucket.SLAB,
            WidgetSizeBucket.selectFromMinHeightDp(130),
        )
    }

    @Test
    fun `selectFromMinHeightDp returns STRIP for fine-grid Samsung 2-cell`() {
        assertEquals(
            "minHeight=112dp (Samsung 56dp × 2) must return STRIP (below 130dp slab floor)",
            WidgetSizeBucket.Bucket.STRIP,
            WidgetSizeBucket.selectFromMinHeightDp(112),
        )
    }
}
