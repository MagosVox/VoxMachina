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

package com.voxmachinaaudio.player.ui.util

import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Unit tests for [VoxDimensions.from].
 *
 * Covers:
 *  - Width-bucket boundary classification (359/360/409/410dp)
 *  - Height-collapse rule (< 700dp collapses spacers to Compact values)
 *  - Short Regular device (wide enough for Regular, short enough to collapse spacers)
 *  - Short Large device (same collapse across all classes)
 *  - Default instance is Regular class
 */
class VoxDimensionsTest {

    // ── Width-bucket boundaries ───────────────────────────────────────────────

    @Test
    fun `359dp width is Compact`() {
        val dims = VoxDimensions.from(widthDp = 359, heightDp = 844)
        assertEquals(VoxScreenClass.Compact, dims.screenClass)
    }

    @Test
    fun `360dp width is Regular, not Compact`() {
        val dims = VoxDimensions.from(widthDp = 360, heightDp = 844)
        assertEquals(VoxScreenClass.Regular, dims.screenClass)
    }

    @Test
    fun `409dp width is Regular`() {
        val dims = VoxDimensions.from(widthDp = 409, heightDp = 844)
        assertEquals(VoxScreenClass.Regular, dims.screenClass)
    }

    @Test
    fun `410dp width is Large`() {
        val dims = VoxDimensions.from(widthDp = 410, heightDp = 844)
        assertEquals(VoxScreenClass.Large, dims.screenClass)
    }

    // ── Width-bucket values spot-check ────────────────────────────────────────

    @Test
    fun `Compact play button is 96dp`() {
        val dims = VoxDimensions.from(widthDp = 355, heightDp = 800)
        assertEquals(96.dp, dims.playButtonSize)
    }

    @Test
    fun `Regular play button is 110dp`() {
        val dims = VoxDimensions.from(widthDp = 390, heightDp = 844)
        assertEquals(110.dp, dims.playButtonSize)
    }

    @Test
    fun `Large play button is 120dp`() {
        val dims = VoxDimensions.from(widthDp = 412, heightDp = 917)
        assertEquals(120.dp, dims.playButtonSize)
    }

    @Test
    fun `Large skip button is 48dp`() {
        val dims = VoxDimensions.from(widthDp = 412, heightDp = 917)
        assertEquals(48.dp, dims.skipButtonSize)
    }

    @Test
    fun `Compact and Regular skip button both 40dp`() {
        val compact = VoxDimensions.from(widthDp = 355, heightDp = 800)
        val regular = VoxDimensions.from(widthDp = 390, heightDp = 844)
        assertEquals(40.dp, compact.skipButtonSize)
        assertEquals(40.dp, regular.skipButtonSize)
    }

    // ── Height-collapse rule ──────────────────────────────────────────────────

    @Test
    fun `Large at 699dp height collapses spacers to Compact values`() {
        val dims = VoxDimensions.from(widthDp = 412, heightDp = 699)
        assertEquals(6.dp, dims.spacerXs)
        assertEquals(8.dp, dims.spacerSm)
        assertEquals(16.dp, dims.spacerMd)
        assertEquals(20.dp, dims.spacerLg)
    }

    @Test
    fun `Large at 700dp height does NOT collapse spacers`() {
        val dims = VoxDimensions.from(widthDp = 412, heightDp = 700)
        assertEquals(10.dp, dims.spacerXs)
        assertEquals(16.dp, dims.spacerSm)
        assertEquals(24.dp, dims.spacerMd)
        assertEquals(36.dp, dims.spacerLg)
    }

    @Test
    fun `Regular at short height 650dp collapses spacers`() {
        val dims = VoxDimensions.from(widthDp = 380, heightDp = 650)
        assertEquals(VoxScreenClass.Regular, dims.screenClass)  // width class unchanged
        assertEquals(6.dp, dims.spacerXs)                        // spacers collapsed
        assertEquals(8.dp, dims.spacerSm)
        assertEquals(16.dp, dims.spacerMd)
        assertEquals(20.dp, dims.spacerLg)
    }

    @Test
    fun `Compact at short height 650dp spacers are already Compact values`() {
        val dims = VoxDimensions.from(widthDp = 355, heightDp = 650)
        // Compact spacers are the Compact-class baseline regardless of short-screen rule
        assertEquals(6.dp, dims.spacerXs)
        assertEquals(8.dp, dims.spacerSm)
        assertEquals(16.dp, dims.spacerMd)
        assertEquals(20.dp, dims.spacerLg)
    }

    // Phase II Gate 7 — `artworkFraction` exited the bucket table.
    // Coverage moved to `NowPlayingBudgetTest.kt` (parametrized across
    // bucket × inset × fontScale matrix).

    // ── Twin Naves Gate 1 fixup P2 — shortScreen boundary at tablet width ────

    @Test
    fun `XLarge at 699dp height collapses spacers to short-screen values (Portrait, tablet width)`() {
        val dims = VoxDimensions.from(widthDp = 700, heightDp = 699, orientation = VoxOrientation.Portrait)
        assertEquals(VoxScreenClass.XLarge, dims.screenClass)
        assertEquals(6.dp, dims.spacerXs)
        assertEquals(8.dp, dims.spacerSm)
        assertEquals(16.dp, dims.spacerMd)
        assertEquals(20.dp, dims.spacerLg)
    }

    @Test
    fun `XLarge at 700dp height does NOT collapse spacers (Portrait, tablet width)`() {
        val dims = VoxDimensions.from(widthDp = 700, heightDp = 700, orientation = VoxOrientation.Portrait)
        assertEquals(VoxScreenClass.XLarge, dims.screenClass)
        assertEquals(10.dp, dims.spacerXs)
        assertEquals(16.dp, dims.spacerSm)
        assertEquals(24.dp, dims.spacerMd)
        assertEquals(36.dp, dims.spacerLg)
    }

    // ── Height-collapse does not affect non-spacer fields ────────────────────

    @Test
    fun `Short Large screen still has Large play button and icon sizes`() {
        val dims = VoxDimensions.from(widthDp = 412, heightDp = 699)
        assertEquals(VoxScreenClass.Large, dims.screenClass)
        assertEquals(120.dp, dims.playButtonSize)
        assertEquals(48.dp, dims.skipButtonSize)
        assertEquals(40.dp, dims.scrubberHeight)
    }

    // ── Typography deltas ─────────────────────────────────────────────────────

    @Test
    fun `Compact and Regular have zero typography deltas`() {
        val compact = VoxDimensions.from(widthDp = 355, heightDp = 800)
        val regular = VoxDimensions.from(widthDp = 390, heightDp = 844)
        assertEquals(0, compact.trackTitleDeltaSp)
        assertEquals(0, regular.trackTitleDeltaSp)
        assertEquals(0, compact.artistNameDeltaSp)
        assertEquals(0, regular.artistNameDeltaSp)
    }

    @Test
    fun `Large has positive typography deltas`() {
        val dims = VoxDimensions.from(widthDp = 412, heightDp = 917)
        assertEquals(2, dims.trackTitleDeltaSp)
        assertEquals(1, dims.artistNameDeltaSp)
        assertEquals(1, dims.labelLargeDeltaSp)
    }

    // ── Default ───────────────────────────────────────────────────────────────

    @Test
    fun `Default instance is Regular class`() {
        assertEquals(VoxScreenClass.Regular, VoxDimensions.Default.screenClass)
    }

    @Test
    fun `Default play button matches Regular baseline`() {
        assertEquals(110.dp, VoxDimensions.Default.playButtonSize)
    }

    // ── Header font-size ceiling and floor — registry.H4 + geometric canon §IV ─

    /**
     * TA1 (what tested): Calls [VoxDimensions.from] with Compact dimensions (320×640dp).
     *   Asserts headerFontSizeCeilingSp==16 and headerFontSizeFloorSp==14.
     *
     * TA2 (user-observable): On a Compact screen, header typography can grow up to 16sp
     *   before falling back to the 14sp floor. Short titles on budget/small phones render
     *   slightly larger than the pre-amend fixed 14sp, improving readability on narrow
     *   screens without forcing overflow.
     *
     * TA3 (semantics): Preserves the `registry.H3` Tier 0 fontSize range —
     *   `headerFontSizeCeilingSp` Compact=16. The floor (14) is the constant declared in
     *   `VoxDimensions.headerFontSizeFloorSp` default. The `init` require() guard ensures
     *   ceiling >= floor; bucket misconfiguration crashes at composition.
     */
    @Test
    fun `Compact headerFontSizeCeilingSp is 16 and floor is 14`() {
        val dims = VoxDimensions.from(widthDp = 320, heightDp = 640)
        assertEquals(VoxScreenClass.Compact, dims.screenClass)
        assertEquals(16, dims.headerFontSizeCeilingSp)
        assertEquals(14, dims.headerFontSizeFloorSp)
    }

    /**
     * TA1 (what tested): Calls [VoxDimensions.from] with Regular dimensions (390×844dp).
     *   Asserts headerFontSizeCeilingSp==20 and headerFontSizeFloorSp==14.
     *
     * TA2 (user-observable): On a Regular screen, header typography can grow up to 20sp.
     *   Short standard titles (e.g., `+ LIBRARY +`) at 20sp are visually prominent on
     *   390dp baseline phones (Pixel 7, S24-class) — proportionally heavier without
     *   becoming oversized.
     *
     * TA3 (semantics): Preserves the `registry.H3` Tier 0 fontSize range —
     *   `headerFontSizeCeilingSp` Regular=20. Same floor invariant as Compact.
     */
    @Test
    fun `Regular headerFontSizeCeilingSp is 20 and floor is 14`() {
        val dims = VoxDimensions.from(widthDp = 390, heightDp = 844)
        assertEquals(VoxScreenClass.Regular, dims.screenClass)
        assertEquals(20, dims.headerFontSizeCeilingSp)
        assertEquals(14, dims.headerFontSizeFloorSp)
    }

    /**
     * TA1 (what tested): Calls [VoxDimensions.from] with Large dimensions (430×932dp).
     *   Asserts headerFontSizeCeilingSp==22 and headerFontSizeFloorSp==14.
     *
     * TA2 (user-observable): On a Large screen, header typography can grow up to 22sp.
     *   Short titles on flagship 430dp phones (S24 Ultra-class) claim the full canvas with
     *   a noticeably larger, more proportional header — closing the "headers feel undersized
     *   on Large" observation that motivated this amendment.
     *
     * TA3 (semantics): Preserves the `registry.H3` Tier 0 fontSize range —
     *   `headerFontSizeCeilingSp` Large=22. The XLarge/XXLarge values are Greater Frame
     *   Gate 1 deliverables and are not declared in this bucket.
     */
    @Test
    fun `Large headerFontSizeCeilingSp is 22 and floor is 14`() {
        val dims = VoxDimensions.from(widthDp = 430, heightDp = 932)
        assertEquals(VoxScreenClass.Large, dims.screenClass)
        assertEquals(22, dims.headerFontSizeCeilingSp)
        assertEquals(14, dims.headerFontSizeFloorSp)
    }

    /**
     * TA1 (what tested): Calls [VoxDimensions.from] with Compact dimensions (320×640dp).
     *   Asserts albumDetailHeroFraction==0.62f.
     *
     * TA2 (user-observable): On a Compact screen, the album-detail hero artwork occupies
     *   62% of the canvas width — tighter containment so the metadata block beneath the
     *   art still reads with room to breathe.
     *
     * TA3 (semantics): Preserves Mission of the Album Frame closure 3 / `registry.S1`
     *   bucket-aware hero fraction — Compact=0.62f. A bucket misconfiguration would
     *   produce visibly wrong art proportions across screen classes.
     */
    @Test
    fun `Compact albumDetailHeroFraction is 0_62`() {
        val dims = VoxDimensions.from(widthDp = 320, heightDp = 640)
        assertEquals(VoxScreenClass.Compact, dims.screenClass)
        assertEquals(0.62f, dims.albumDetailHeroFraction)
    }

    /**
     * TA1 (what tested): Calls [VoxDimensions.from] with Regular dimensions (390×844dp).
     *   Asserts albumDetailHeroFraction==0.58f.
     *
     * TA2 (user-observable): On a Regular screen, the album-detail hero artwork occupies
     *   58% of the canvas width.
     *
     * TA3 (semantics): Preserves Mission of the Album Frame closure 3 / `registry.S1`
     *   bucket-aware hero fraction — Regular=0.58f.
     */
    @Test
    fun `Regular albumDetailHeroFraction is 0_58`() {
        val dims = VoxDimensions.from(widthDp = 390, heightDp = 844)
        assertEquals(VoxScreenClass.Regular, dims.screenClass)
        assertEquals(0.58f, dims.albumDetailHeroFraction)
    }

    // ── numpadReadoutInnerHPad bucket values (P1.6 — structural horizontal padding) ──

    /**
     * TA1 (what tested): [VoxDimensions.from] called for all three screen-class buckets;
     *   asserts [VoxDimensions.numpadReadoutInnerHPad] matches the declared bucket table.
     *
     * TA2 (user-observable): Horizontal padding inside the readout strip scales with
     *   screen class — Compact (8.dp) keeps narrow readout legible; Large (16.dp) gives
     *   comfortable breathing room on wide canvases. P1.6 closure: the constant
     *   NUMPAD_READOUT_INNER_H_PAD = Dp(8f) was structurally incorrect on Regular/Large
     *   (underpadded), replaced by bucket-aware VoxDimensions field.
     *
     * TA3 (semantics): §G2.6 — no hardcoded dp/sp in VoxNumpad.kt; all dimensions from
     *   LocalVoxDimensions. Bucket: Compact 8.dp / Regular 12.dp / Large 16.dp.
     */
    @Test
    fun `numpadReadoutInnerHPad is correct at all three buckets`() {
        val compact = VoxDimensions.from(widthDp = 355, heightDp = 800)
        val regular = VoxDimensions.from(widthDp = 390, heightDp = 844)
        val large   = VoxDimensions.from(widthDp = 412, heightDp = 917)
        assertEquals(8.dp,  compact.numpadReadoutInnerHPad)
        assertEquals(12.dp, regular.numpadReadoutInnerHPad)
        assertEquals(16.dp, large.numpadReadoutInnerHPad)
    }

    /**
     * TA1 (what tested): Calls [VoxDimensions.from] with Large dimensions (430×932dp).
     *   Asserts albumDetailHeroFraction==0.54f.
     *
     * TA2 (user-observable): On a Large screen, the album-detail hero artwork occupies
     *   54% of the canvas width — art breathes relatively less of the wider canvas so
     *   it does not visually dominate the metadata block beneath.
     *
     * TA3 (semantics): Preserves Mission of the Album Frame closure 3 / `registry.S1`
     *   bucket-aware hero fraction — Large=0.54f. The downward scaling Compact→Large
     *   is the doctrinal intent (closure 3 reasoning).
     */
    @Test
    fun `Large albumDetailHeroFraction is 0_54`() {
        val dims = VoxDimensions.from(widthDp = 430, heightDp = 932)
        assertEquals(VoxScreenClass.Large, dims.screenClass)
        assertEquals(0.54f, dims.albumDetailHeroFraction)
    }

    // ═══════════════════════════════════════════════════════════════════════
    // Twin Naves Gate 1 (F2) — VoxOrientation + XLarge/XXLarge axes
    // ═══════════════════════════════════════════════════════════════════════

    // ── INV-1a — phone-bucket byte-identity over a (width × height) grid ─────
    //
    // Hardcoded expectation table, captured from the pre-Gate-1 Compact/Regular/
    // Large rows (this file's own tables above + VoxDimensions.kt as it stood
    // before this campaign). Independent of VoxDimensions.from's own
    // classification/value logic, so a drift in either the bucket boundary OR
    // a bucket's value — not just disagreement with itself — fails this test.
    // All calls pass VoxOrientation.Portrait explicitly (phones are portrait-
    // locked; this is the axis Twin Naves must not disturb for them).

    private fun expectedPhoneScreenClass(widthDp: Int): VoxScreenClass = when {
        widthDp < 360 -> VoxScreenClass.Compact
        widthDp < 410 -> VoxScreenClass.Regular
        else          -> VoxScreenClass.Large
    }

    private fun expectedPhonePlayButtonSize(screenClass: VoxScreenClass): androidx.compose.ui.unit.Dp =
        when (screenClass) {
            VoxScreenClass.Compact -> 96.dp
            VoxScreenClass.Regular -> 110.dp
            VoxScreenClass.Large -> 120.dp
            else -> error("phone grid (width < 600dp) never produces $screenClass")
        }

    private fun expectedPhoneHorizontalPadding(screenClass: VoxScreenClass): androidx.compose.ui.unit.Dp =
        when (screenClass) {
            VoxScreenClass.Compact -> 20.dp
            VoxScreenClass.Regular -> 24.dp
            VoxScreenClass.Large -> 28.dp
            else -> error("phone grid (width < 600dp) never produces $screenClass")
        }

    private fun expectedPhoneSpacerXs(screenClass: VoxScreenClass, shortScreen: Boolean): androidx.compose.ui.unit.Dp =
        when (screenClass) {
            VoxScreenClass.Compact -> 6.dp
            VoxScreenClass.Regular -> if (shortScreen) 6.dp else 8.dp
            VoxScreenClass.Large -> if (shortScreen) 6.dp else 10.dp
            else -> error("phone grid (width < 600dp) never produces $screenClass")
        }

    private fun expectedPhoneSpacerLg(screenClass: VoxScreenClass, shortScreen: Boolean): androidx.compose.ui.unit.Dp =
        when (screenClass) {
            VoxScreenClass.Compact -> 20.dp
            VoxScreenClass.Regular -> if (shortScreen) 20.dp else 28.dp
            VoxScreenClass.Large -> if (shortScreen) 20.dp else 36.dp
            else -> error("phone grid (width < 600dp) never produces $screenClass")
        }

    private fun expectedPhoneHeaderFontSizeCeilingSp(screenClass: VoxScreenClass): Int = when (screenClass) {
        VoxScreenClass.Compact -> 16
        VoxScreenClass.Regular -> 20
        VoxScreenClass.Large -> 22
        else -> error("phone grid (width < 600dp) never produces $screenClass")
    }

    @Test
    fun `phone geometry grid is byte-identical to pre-Gate-1 bucket values`() {
        for (width in 320..599 step 10) {
            for (height in 500..1000 step 50) {
                val shortScreen = height < 700
                val dims = VoxDimensions.from(
                    widthDp = width,
                    heightDp = height,
                    orientation = VoxOrientation.Portrait,
                )
                val expectedClass = expectedPhoneScreenClass(width)
                assertEquals(
                    "screenClass drift at ${width}x$height",
                    expectedClass, dims.screenClass,
                )
                assertEquals(
                    "playButtonSize drift at ${width}x$height",
                    expectedPhonePlayButtonSize(expectedClass), dims.playButtonSize,
                )
                assertEquals(
                    "horizontalPadding drift at ${width}x$height",
                    expectedPhoneHorizontalPadding(expectedClass), dims.horizontalPadding,
                )
                assertEquals(
                    "spacerXs drift at ${width}x$height",
                    expectedPhoneSpacerXs(expectedClass, shortScreen), dims.spacerXs,
                )
                assertEquals(
                    "spacerLg drift at ${width}x$height",
                    expectedPhoneSpacerLg(expectedClass, shortScreen), dims.spacerLg,
                )
                assertEquals(
                    "headerFontSizeCeilingSp drift at ${width}x$height",
                    expectedPhoneHeaderFontSizeCeilingSp(expectedClass), dims.headerFontSizeCeilingSp,
                )
                // Twin Naves Gate 3 (orientation-reachability deliverable): the
                // stored `orientation` field must be Portrait for every phone
                // geometry in this grid — every call above passes
                // VoxOrientation.Portrait explicitly, so this simply confirms
                // the field round-trips rather than silently defaulting or
                // dropping the passed value.
                assertEquals(
                    "orientation field drift at ${width}x$height",
                    VoxOrientation.Portrait, dims.orientation,
                )
            }
        }
    }

    // ═══════════════════════════════════════════════════════════════════════
    // Twin Naves Gate 3 — `orientation` stored field (Warmaster ruling)
    // ═══════════════════════════════════════════════════════════════════════

    /**
     * TA1: [VoxDimensions.from] called with no `orientation` argument.
     * TA2 (user-observable): every pre-Gate-3 call site (previews, tests,
     *   Compact-class-callers that never had an orientation concept) still
     *   reads Portrait off the new field — nothing that reads
     *   `LocalVoxDimensions.current.orientation` observes a surprise value
     *   from an untouched call site.
     * TA3 (semantics): the field default and the `from()` parameter default
     *   agree (both [VoxOrientation.Portrait]) — INV-1a HARD.
     */
    @Test
    fun `orientation field defaults to Portrait when omitted`() {
        val dims = VoxDimensions.from(widthDp = 390, heightDp = 844)
        assertEquals(VoxOrientation.Portrait, dims.orientation)
    }

    @Test
    fun `orientation field stores Portrait when passed explicitly`() {
        val dims = VoxDimensions.from(widthDp = 700, heightDp = 900, orientation = VoxOrientation.Portrait)
        assertEquals(VoxOrientation.Portrait, dims.orientation)
    }

    @Test
    fun `orientation field stores Landscape when passed explicitly`() {
        val dims = VoxDimensions.from(widthDp = 1280, heightDp = 800, orientation = VoxOrientation.Landscape)
        assertEquals(VoxOrientation.Landscape, dims.orientation)
    }

    @Test
    fun `orientation field is stored per bucket — XLarge and XXLarge included`() {
        val xlarge = VoxDimensions.from(widthDp = 700, heightDp = 900, orientation = VoxOrientation.Landscape)
        val xxlarge = VoxDimensions.from(widthDp = 900, heightDp = 900, orientation = VoxOrientation.Landscape)
        assertEquals(VoxScreenClass.XLarge, xlarge.screenClass)
        assertEquals(VoxScreenClass.XXLarge, xxlarge.screenClass)
        assertEquals(VoxOrientation.Landscape, xlarge.orientation)
        assertEquals(VoxOrientation.Landscape, xxlarge.orientation)
    }

    @Test
    fun `Default instance orientation field is Portrait`() {
        assertEquals(VoxOrientation.Portrait, VoxDimensions.Default.orientation)
    }

    // ── XLarge / XXLarge width classification ─────────────────────────────────

    @Test
    fun `599dp width is still Large, not XLarge`() {
        val dims = VoxDimensions.from(widthDp = 599, heightDp = 900, orientation = VoxOrientation.Landscape)
        assertEquals(VoxScreenClass.Large, dims.screenClass)
    }

    @Test
    fun `600dp width classifies XLarge`() {
        val dims = VoxDimensions.from(widthDp = 600, heightDp = 900, orientation = VoxOrientation.Landscape)
        assertEquals(VoxScreenClass.XLarge, dims.screenClass)
    }

    @Test
    fun `839dp width is still XLarge, not XXLarge`() {
        val dims = VoxDimensions.from(widthDp = 839, heightDp = 900, orientation = VoxOrientation.Landscape)
        assertEquals(VoxScreenClass.XLarge, dims.screenClass)
    }

    @Test
    fun `840dp width classifies XXLarge`() {
        val dims = VoxDimensions.from(widthDp = 840, heightDp = 900, orientation = VoxOrientation.Landscape)
        assertEquals(VoxScreenClass.XXLarge, dims.screenClass)
    }

    // ── XLarge / XXLarge identity — exact copies of Large (F2) ────────────────

    @Test
    fun `XLarge dimensions are an identity copy of Large`() {
        val large = VoxDimensions.from(widthDp = 500, heightDp = 900, orientation = VoxOrientation.Portrait)
        val xlarge = VoxDimensions.from(widthDp = 700, heightDp = 900, orientation = VoxOrientation.Portrait)
        assertEquals(large.copy(screenClass = xlarge.screenClass), xlarge)
    }

    @Test
    fun `XXLarge dimensions are an identity copy of Large`() {
        val large = VoxDimensions.from(widthDp = 500, heightDp = 900, orientation = VoxOrientation.Portrait)
        val xxlarge = VoxDimensions.from(widthDp = 900, heightDp = 900, orientation = VoxOrientation.Portrait)
        assertEquals(large.copy(screenClass = xxlarge.screenClass), xxlarge)
    }

    // ── F4d / D2 — shortScreen collapse is portrait-gated ─────────────────────

    @Test
    fun `landscape never collapses spacers even below the 700dp height threshold`() {
        val dims = VoxDimensions.from(widthDp = 700, heightDp = 500, orientation = VoxOrientation.Landscape)
        assertEquals(VoxScreenClass.XLarge, dims.screenClass)
        // Uncollapsed XLarge (== Large) values — the 1280x800-class flagship
        // canvas must NOT read the short-phone spacer table (Twin Naves F4d).
        assertEquals(10.dp, dims.spacerXs)
        assertEquals(36.dp, dims.spacerLg)
    }

    @Test
    fun `portrait still collapses spacers below the 700dp height threshold for XLarge`() {
        val dims = VoxDimensions.from(widthDp = 700, heightDp = 650, orientation = VoxOrientation.Portrait)
        assertEquals(VoxScreenClass.XLarge, dims.screenClass)
        assertEquals(6.dp, dims.spacerXs)
        assertEquals(20.dp, dims.spacerLg)
    }

    // ── Fixup (Warmaster ruling, P0 root cause): the orientation param NO LONGER
    // derives from widthDp > heightDp. Every pre-Gate-1 caller semantically meant
    // portrait; omitting the param must ALWAYS yield Portrait — landscape is only
    // reachable when an authoritative caller passes it explicitly. These tests
    // replace the prior "default derives Landscape/Portrait from width vs height"
    // assertions, which encoded the very heuristic the Warmaster ruled out.

    @Test
    fun `omitted orientation is always Portrait even when width exceeds height`() {
        // No explicit orientation passed. Pre-fixup this derived Landscape from
        // widthDp > heightDp; post-fixup it must default to Portrait regardless.
        val dims = VoxDimensions.from(widthDp = 1280, heightDp = 500)
        assertEquals(VoxScreenClass.XXLarge, dims.screenClass)
        // Portrait default means the short-screen (< 700dp) collapse still fires.
        assertEquals(6.dp, dims.spacerXs)
    }

    @Test
    fun `omitted orientation is Portrait when height exceeds width and still collapses`() {
        val dims = VoxDimensions.from(widthDp = 412, heightDp = 650)
        assertEquals(VoxScreenClass.Large, dims.screenClass)
        assertEquals(6.dp, dims.spacerXs)
    }

    @Test
    fun `omitted orientation is Portrait at the width equals height edge`() {
        // width == height is neither "wider" nor "taller" — the old heuristic
        // (widthDp > heightDp) would have fallen through to Portrait here too,
        // but only by the accident of a strict inequality. The new contract
        // asserts Portrait unconditionally, independent of the width/height
        // relationship entirely. heightDp == 700 is not < 700, so the
        // short-screen spacer collapse does NOT fire here — this test isolates
        // the orientation default from the shortScreen predicate.
        val dims = VoxDimensions.from(widthDp = 700, heightDp = 700)
        assertEquals(VoxScreenClass.XLarge, dims.screenClass)
        assertEquals(10.dp, dims.spacerXs)

        // Confirm the default is genuinely Portrait (not merely "not Landscape
        // by luck"): an explicit Portrait call at the same 699dp height collapses
        // identically to the omitted-param call, proving the default resolved
        // to Portrait rather than some other non-collapsing behavior.
        val omitted = VoxDimensions.from(widthDp = 700, heightDp = 699)
        val explicitPortrait = VoxDimensions.from(widthDp = 700, heightDp = 699, orientation = VoxOrientation.Portrait)
        assertEquals(explicitPortrait, omitted)
        assertEquals(6.dp, omitted.spacerXs)
    }

    /**
     * TA1: bar label size and tracking per bucket: Compact 8 sp / 0.09 em, Regular 8 sp / 0.18 em, Large and up
     * 8.9 sp / 0.20 em, checked at the bucket edges.
     * TA2: narrow phones keep the flanked caps label on one line; wider ones get the fuller tracking.
     * TA3: the figures are written here, never read from the code under test.
     */
    @Test
    fun `bar label size and tracking per bucket`() {
        val expected = listOf(
            320 to (8f to 0.09f), 359 to (8f to 0.09f),
            360 to (8f to 0.18f), 409 to (8f to 0.18f),
            410 to (8.9f to 0.20f), 411 to (8.9f to 0.20f), 599 to (8.9f to 0.20f),
            600 to (8.9f to 0.20f), 840 to (8.9f to 0.20f),
        )
        for ((w, want) in expected) {
            val d = VoxDimensions.from(widthDp = w, heightDp = 800)
            assertEquals("size at ${w}dp", want.first, d.barLabelSizeSp, 0f)
            assertEquals("tracking at ${w}dp", want.second, d.barLabelTrackingEm, 0f)
        }
    }
}
