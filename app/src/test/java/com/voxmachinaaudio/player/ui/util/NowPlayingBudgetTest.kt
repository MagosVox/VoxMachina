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

import android.util.Log
import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.Parameterized

/**
 * JVM parametrized tests for [resolveNowPlayingBudget] across the `bucket × inset` matrix
 * per Phase II Gate 7 §IX.g. (§IX.g named a third axis, fontScale; this file never carried
 * it — every line height below is the fontScale-1.0 height — and since the 2026-09-29 pin
 * (registry.L8, Geometric Canon Amendment V) 1.0 is the only scale the Engine has.)
 *
 * **TA1 (what is tested):** pure-function inset-aware budget arithmetic
 * returns a [ResolvedBudget] honoring all invariants — `artworkFraction ∈ [ARTWORK_FLOOR,
 * ARTWORK_CEILING]`, scaled controls ≥ floor, `deficitWarning = false` on every supported
 * Android phone form factor in portrait.
 *
 * **TA2 (what user-observable behavior is protected):** the fidelity badge in NowPlayingScreen
 * renders fully visible above the seekbar zone with non-negative clearance below the pager
 * bottom border on every supported (bucket, inset) tuple. Layout never clips.
 *
 * **TA3 (what semantics are preserved):** fixed `[ARTWORK_FLOOR=0.55, ARTWORK_CEILING=1.0]`
 * envelope and control-scale floors are invariants of the function across the matrix.
 *
 * Compact-Short-72 is the canary — the Geometricus preflight showed it reaching
 * `s = SCALE_FLOOR` with the least remaining slack. Any cell deficit there indicates the
 * cascade design needs revisiting.
 */
@RunWith(Parameterized::class)
class NowPlayingBudgetTest(
    private val widthDp: Int,
    private val heightDp: Int,
    private val insetDp: Int,
    private val description: String,
) {

    @Test
    fun `cell yields no deficit and honors invariants`() {
        val dims = VoxDimensions.from(widthDp = widthDp, heightDp = heightDp)
        val canvasHeightDp = (heightDp - insetDp).toFloat()
        val contentWidthDp = (widthDp - 2 * dims.horizontalPadding.value)

        // The measured text: the Material3 default line heights at fontScale 1.0 (the app pins the font scale to 1.0), standing in for what the screen
        // measures: title 32, artist 24, readout format line 16, badge line 16, times row 16.
        val resolved = resolveNowPlayingBudget(
            canvasHeightDp = canvasHeightDp,
            contentWidthDp = contentWidthDp,
            dims = dims,
            text = E1_TEXT,
        )

        // Hard invariant: no Tier 3 on any cell of the bucket × inset matrix.
        // If a cell deficits, the cascade design needs amendment; do NOT weaken.
        assertFalse(
            "Tier 3 fired on $description (canvas=${canvasHeightDp}dp) " +
                "— invariant violation, cascade needs amendment",
            resolved.deficitWarning,
        )
        assertTrue(
            "artworkFraction ${resolved.artworkFraction} below ARTWORK_FLOOR on $description",
            resolved.artworkFraction >= ARTWORK_FLOOR,
        )
        assertTrue(
            "artworkFraction ${resolved.artworkFraction} above ARTWORK_CEILING on $description",
            resolved.artworkFraction <= ARTWORK_CEILING,
        )
        assertTrue(
            "playButtonSize ${resolved.playButtonSize} below floor on $description",
            resolved.playButtonSize.value >= dims.playButtonSize.value * SCALE_FLOOR - 0.01f,
        )
        assertTrue(
            "scrubberHeight ${resolved.scrubberHeight} below floor on $description",
            resolved.scrubberHeight.value >= dims.scrubberHeight.value * SCALE_FLOOR - 0.01f,
        )
        // Skip controls MUST be unscaled (§IX.b invariant 3).
        assertTrue(
            "skipButtonSize must equal voxDims.skipButtonSize on $description",
            resolved.skipButtonSize == dims.skipButtonSize,
        )
        assertTrue(
            "skipIconSize must equal voxDims.skipIconSize on $description",
            resolved.skipIconSize == dims.skipIconSize,
        )
    }

    @Test
    fun `cell respects ceiling on tall slack devices`() {
        // Sanity: tall-canvas devices (S24 Ultra) hit the ceiling and don't scale controls.
        if (widthDp >= 412 && heightDp >= 891 && insetDp <= 48) {
            val dims = VoxDimensions.from(widthDp = widthDp, heightDp = heightDp)
            val canvasHeightDp = (heightDp - insetDp).toFloat()
            val contentWidthDp = (widthDp - 2 * dims.horizontalPadding.value)
            val resolved = resolveNowPlayingBudget(
                canvasHeightDp = canvasHeightDp,
                contentWidthDp = contentWidthDp,
                dims = dims,
                text = E1_TEXT,
            )
            assertTrue(
                "Tall-slack device should hit ceiling, got ${resolved.artworkFraction}",
                resolved.artworkFraction >= ARTWORK_CEILING - 0.001f,
            )
            assertTrue(
                "Tall-slack device should keep playButtonSize unscaled",
                resolved.playButtonSize == dims.playButtonSize,
            )
        }
    }

    companion object {
        @JvmStatic
        @Parameterized.Parameters(name = "{3}")
        fun cells(): List<Array<Any>> {
            val buckets = listOf(
                Triple(355, 640, "Compact 355x640 short"),
                Triple(355, 740, "Compact 355x740"),
                Triple(390, 720, "Regular 390x720 short"),
                Triple(390, 844, "Regular 390x844"),
                Triple(412, 780, "Large 412x780 tight"),
                Triple(412, 891, "Large 412x891"),
                Triple(412, 915, "S24 Ultra 412x915"),
            )
            // Insets in dp:
            //   0  — Compose Preview baseline (no insets)
            //   48 — gesture nav (status 24 + bottom inset 24)
            //   72 — 3-button nav worst case (status 24 + nav 48)
            val insets = listOf(0, 48, 72)

            return buckets.flatMap { (w, h, label) ->
                insets.map { inset ->
                    arrayOf<Any>(w, h, inset, "$label inset=$inset")
                }
            }
        }
    }
}

// ── Gate E1 (The Enthroned Procession) — axis-aware floor ─────────────────────
//
// Typography fixture mirrors [NowPlayingBudgetTest] verbatim (Material3 defaults,
// fontScale 1.0 per the 2026-05-02 Regent ruling — see that class's KDoc).

private const val E1_TITLE_LINE_HEIGHT_DP = 32f
private const val E1_ARTIST_LINE_HEIGHT_DP = 24f
private const val E1_TIMES_ROW_HEIGHT_DP = 16f
private const val E1_READOUT_LINE_HEIGHT_DP = 16f
private const val E1_BADGE_HEIGHT_DP = 16f

/**
 * The measured text of the fixture: what the screen would hand the budget at Material3's nominal line
 * heights. Hand figures: readout = max(44, 8 + 16 + 4 + 16) = 44; block = title 32 + gap 4 + artist 24
 * + readout 44 = 104; with the 8dp art gap the pager holds 112dp besides the cover.
 */
private const val E1_BLOCK_DP = 32f + 4f + 24f + 44f
private const val E1_TIMES_ROW_DP_WITH_GAP = 4f + E1_TIMES_ROW_HEIGHT_DP

private val E1_TEXT = NowPlayingTextHeights(
    titleDp = E1_TITLE_LINE_HEIGHT_DP,
    artistDp = E1_ARTIST_LINE_HEIGHT_DP,
    readoutLineDp = E1_READOUT_LINE_HEIGHT_DP,
    badgeDp = E1_BADGE_HEIGHT_DP,
    timesRowDp = E1_TIMES_ROW_HEIGHT_DP,
)

/**
 * Field-for-field equality of two budgets with a 1e-4 tolerance on the cover fraction only (the oracle and
 * production sum the same terms in a different order); every other field, the tier's controls and the
 * deficit flag included, is exact.
 */
private fun assertBudgetMatches(message: String, expected: ResolvedBudget, actual: ResolvedBudget) {
    assertEquals(message + " [cover fraction]", expected.artworkFraction, actual.artworkFraction, 0.0001f)
    assertEquals(message, expected.copy(artworkFraction = actual.artworkFraction), actual)
}

// The pre-Gate-E1 reference oracle (`legacyResolveNowPlayingBudget` /
// `legacySolveArtworkFraction`) was RETIRED at Rite of the Raised Throne, Gate 1
// (Reductor P1, oracle retirement-at-seal rule, campaign §8.6): its only consumer,
// [NowPlayingBudgetPortraitEquivalenceGridTest], now diffs against the newer frozen
// [preRaisedThroneResolveNowPlayingBudget]. Lawful because that oracle was frozen
// (Gate 0, `101d5f566`) while this grid passed against the legacy one, so on every
// cell of the grid the two oracles are equal — the grid's assertion is unchanged.

/**
 * Direct unit tests of the [isLandscapeShaped] predicate at the four named
 * boundary geometries from the Gate E1 formulation review — the numeric answer
 * to the Geometricus near-square sub-question (§7 Gate E1).
 */
class NowPlayingBudgetIsLandscapeShapedTest {

    @Test
    fun `near-square corner ~700x680 classifies portrait-shaped`() {
        assertFalse(isLandscapeShaped(canvasHeightDp = 680f, contentWidthDp = 700f))
    }

    @Test
    fun `embedded-band grid corner 720x600 (aspect 1_2) classifies portrait-shaped`() {
        assertFalse(isLandscapeShaped(canvasHeightDp = 600f, contentWidthDp = 720f))
    }

    @Test
    fun `standalone Tab S9 1280x800 (aspect ~1_53) classifies landscape-shaped`() {
        assertTrue(isLandscapeShaped(canvasHeightDp = 800f, contentWidthDp = 1224f))
    }

    @Test
    fun `standalone squat 1280x650 (aspect ~1_88) classifies landscape-shaped`() {
        assertTrue(isLandscapeShaped(canvasHeightDp = 650f, contentWidthDp = 1224f))
    }
}

/**
 * INV-E1a-EXT — the portrait/embedded-pane equivalence grid.
 *
 * **TA1:** [resolveNowPlayingBudget] returns a byte-identical [ResolvedBudget] to
 * the frozen [preRaisedThroneResolveNowPlayingBudget] oracle for every cell of the
 * embedded-pane geometry band: widths 320..720 step 50, heights 600..800 step 50,
 * plus the near-square corner (700×680) named explicitly by the Geometricus P2
 * finding. "Widths"/"heights" here are the function's own `contentWidthDp`/
 * `canvasHeightDp` parameters directly (the axis the aspect predicate and the
 * tier-cascade arithmetic actually consume) — this is the pure-function property
 * the campaign doc asks this grid to prove, independent of any device-padding
 * approximation.
 *
 * **TA2:** an embedded Library pane, at any geometry in this band, renders its
 * artwork identically before and after Gate E1 — zero visual regression.
 *
 * **TA3:** the amendment's `effectiveFloor` branch never diverges from
 * unconditional `ARTWORK_FLOOR` for any canvas this predicate classifies
 * portrait-shaped.
 */
@RunWith(Parameterized::class)
class NowPlayingBudgetPortraitEquivalenceGridTest(
    private val contentWidthDp: Float,
    private val canvasHeightDp: Float,
    private val description: String,
) {

    @Test
    fun `cell classifies portrait-shaped and matches frozen oracle byte-identically`() {
        assertFalse(
            "$description must classify portrait-shaped (INV-E1a-EXT band)",
            isLandscapeShaped(canvasHeightDp = canvasHeightDp, contentWidthDp = contentWidthDp),
        )

        val dims = VoxDimensions.from(widthDp = contentWidthDp.toInt(), heightDp = canvasHeightDp.toInt())

        val amended = resolveNowPlayingBudget(
            canvasHeightDp = canvasHeightDp,
            contentWidthDp = contentWidthDp,
            dims = dims,
            text = E1_TEXT,
        )
        val oracle = preRaisedThroneResolveNowPlayingBudget(
            canvasHeightDp = canvasHeightDp,
            contentWidthDp = contentWidthDp,
            dims = dims,
            text = E1_TEXT,
        )

        assertBudgetMatches(
            "$description — the cascade diverged from the frozen tier oracle on a " +
                "portrait-shaped canvas (INV-E1a-EXT violation)",
            oracle,
            amended,
        )
    }

    companion object {
        @JvmStatic
        @Parameterized.Parameters(name = "{2}")
        fun cells(): List<Array<Any>> {
            val widths = listOf(320f, 370f, 420f, 470f, 520f, 570f, 620f, 670f, 720f)
            val heights = listOf(600f, 650f, 700f, 750f, 800f)
            val grid = widths.flatMap { w ->
                heights.map { h -> arrayOf<Any>(w, h, "embedded band ${w.toInt()}x${h.toInt()}") }
            }
            // Explicit near-square corner named by the Geometricus P2 finding — not
            // necessarily on the step-50 lattice above.
            val nearSquare = arrayOf<Any>(700f, 680f, "near-square corner 700x680 (explicit)")
            return grid + listOf(nearSquare)
        }
    }
}

/**
 * INV-E1b — the standalone wide-landscape canvases named in E11: Tab S9 1280×800
 * and the squat 1280×650. Both must resolve WITHOUT deficit, with the floor
 * suppressed (artwork below the old width-anchored 0.55 by design — this is the
 * fix, not a regression) and the full chrome stack (art + title/artist/diag +
 * scrubber/times-row + transport + header/lux + outer padding + safety margin)
 * fitting within the canvas.
 *
 * **Logis P1 fixup (2026-07-13):** `VoxDimensions.from` now passes
 * `orientation = VoxOrientation.Landscape` explicitly, matching production
 * (`MainActivity.kt:483` threads the real device orientation into every
 * `VoxDimensions.from` call; `TwoPaneHost.kt:355-359` does likewise per-pane).
 * Omitting it silently tripped the PORTRAIT-ONLY `shortScreen` spacer collapse
 * (`VoxDimensions.kt:381`, `heightDp < 700 && orientation == Portrait`) on the
 * squat 650dp fixture — a configuration production never runs on a landscape
 * canvas. With the correct orientation, `shortScreen` is always `false` for a
 * landscape-shaped canvas regardless of height, so both canvases here use
 * identical un-collapsed spacers (`spacerXs = 10dp`; the art gaps are `artGap`, 8dp) —
 * confirmed by `assertFitsCanvas` reading the actual resolved `dims` fields
 * rather than hardcoded numbers.
 *
 * **Rite of the Raised Throne, Gate 1 (retrued):** both canvases below are
 * `tabletLandscape` (XXLarge width, `embedded = false`) — Lever A now engages
 * and recovers strictly MORE art than the pre-rite figures this test's KDoc
 * used to cite (0.29985 / 0.17729): the fixed `LANDSCAPE_CONTROL_SCALE = 0.60`
 * solve (with the Lever C 8dp margin) clears `effectiveFloor` on both, so the values below are the LEVER-A
 * solve, not the old Tier-1-full-size solve. `assertFitsCanvas` now reads the
 * RESOLVED (Lever-B-trimmed) spacers, not `dims`' verbatim ones — the fit
 * arithmetic must match whichever spacers the live solve actually used.
 */
class NowPlayingBudgetLandscapeInvE1bTest {

    private fun assertFitsCanvas(
        description: String,
        canvasHeightDp: Float,
        contentWidthDp: Float,
        dims: VoxDimensions,
        resolved: ResolvedBudget,
    ) {
        val artHeightDp = resolved.artworkFraction * contentWidthDp
        // Rite of the Raised Throne, Lever G: both cells are tabletLandscape, so the live
        // solve reserved only the 8dp breathing band (LANDSCAPE_TOP_BREATH_DP), no header
        // strip — the fit arithmetic must read the same resolved strip the solve used, via
        // the production function, not a re-derived sum. This therefore trusts headerStripDp;
        // the INDEPENDENT pin of its two arms (8 / 61 / 57 as literals) is
        // NowPlayingBudgetLeverGHeaderStripTest — not a duplicate of this, keep both.
        val chromeAbovePager = headerStripDp(
            tabletLandscape = resolved.tabletLandscape,
            headerHeightDp = INLINE_HEADER_DP,
            artGapDp = resolved.artGap.value,
        )
        val chromeBelowPager =
            resolved.spacerXs.value + resolved.scrubberHeight.value + TIMES_ROW_GAP_DP + E1_TIMES_ROW_HEIGHT_DP +
                resolved.spacerXs.value + resolved.playButtonSize.value + resolved.spacerXs.value +
                OUTER_BOTTOM_PAD_DP
        val pagerNonArtworkNoArt = resolved.artGap.value + E1_BLOCK_DP
        // The cover takes the room the measured block leaves, with no safety margin: the column sums to the canvas.
        val totalDp = chromeAbovePager + chromeBelowPager + pagerNonArtworkNoArt + artHeightDp

        assertTrue(
            "$description: total content height ${totalDp}dp exceeds canvas ${canvasHeightDp}dp " +
                "(art=${artHeightDp}dp, chromeAbove=${chromeAbovePager}dp, chromeBelow=${chromeBelowPager}dp)",
            totalDp <= canvasHeightDp + 0.5f,
        )
        assertEquals("$description: the cover fills the room exactly (no margin)", canvasHeightDp, totalDp, 0.5f)
    }

    @Test
    fun `1280x800 resolves without deficit, floor suppressed, chrome fits`() {
        val canvasHeightDp = 800f
        val contentWidthDp = 1224f // 1280 − 2×28 (XXLarge horizontalPadding)
        val dims = VoxDimensions.from(widthDp = 1280, heightDp = 800, orientation = VoxOrientation.Landscape)
        assertTrue(isLandscapeShaped(canvasHeightDp, contentWidthDp))
        val touchFloorFraction = TOUCH_FLOOR_DP / contentWidthDp

        val resolved = resolveNowPlayingBudget(
            canvasHeightDp = canvasHeightDp,
            contentWidthDp = contentWidthDp,
            dims = dims,
            text = E1_TEXT,
        )

        assertFalse("1280x800 must not deficit", resolved.deficitWarning)
        // Hand figure (measured text, no margin): tabletLandscape, so Lever A wins at controlScale 0.60
        // with the trimmed spacerXs 6: play 72, scrubber 24. chromeAbove = 8 (the breathing band);
        // chromeBelow = 6 + 24 + 4 + 16 + 6 + 72 + 6 + 16 = 150; the block = 32 + 4 + 24 + 44 = 104 and the
        // art gap 8 -> 112; room = 800 - 8 - 150 - 112 = 530 -> 530/1224 = 0.43301.
        // (History: 0.42157 with the 20dp-class margin and the nominal 54dp diag formula.)
        assertEquals(530f / 1224f, resolved.artworkFraction, 0.0001f)
        assertTrue(
            "artworkFraction ${resolved.artworkFraction} should be honest-height-derived, below the suppressed floor",
            resolved.artworkFraction < ARTWORK_FLOOR,
        )
        assertTrue(
            "1280x800's honest solve should clear the touch floor without needing the raise",
            resolved.artworkFraction >= touchFloorFraction,
        )
        assertFitsCanvas("1280x800", canvasHeightDp, contentWidthDp, dims, resolved)
    }

    @Test
    fun `1280x650 squat resolves without deficit, floor suppressed, chrome fits`() {
        val canvasHeightDp = 650f
        val contentWidthDp = 1224f
        val dims = VoxDimensions.from(widthDp = 1280, heightDp = 650, orientation = VoxOrientation.Landscape)
        assertTrue(isLandscapeShaped(canvasHeightDp, contentWidthDp))
        val touchFloorFraction = TOUCH_FLOOR_DP / contentWidthDp

        val resolved = resolveNowPlayingBudget(
            canvasHeightDp = canvasHeightDp,
            contentWidthDp = contentWidthDp,
            dims = dims,
            text = E1_TEXT,
        )

        assertFalse("1280x650 must not deficit", resolved.deficitWarning)
        // Hand figure: same chrome as the 800dp case (8 above, 150 below, 112 of block and gap):
        // room = 650 - 8 - 150 - 112 = 380 -> 380/1224 = 0.31046.
        assertEquals(380f / 1224f, resolved.artworkFraction, 0.0001f)
        assertTrue(
            "artworkFraction ${resolved.artworkFraction} should be honest-height-derived, below the suppressed floor",
            resolved.artworkFraction < ARTWORK_FLOOR,
        )
        assertTrue(
            "1280x650's honest solve should clear the touch floor without needing the raise",
            resolved.artworkFraction >= touchFloorFraction,
        )
        assertFitsCanvas("1280x650", canvasHeightDp, contentWidthDp, dims, resolved)
    }
}

/**
 * INV-E1c — deficit remains reachable for a genuinely impossible canvas, AND
 * (Juris P1 fixup) the raised artwork fraction on deficit is the interaction
 * touch-floor, never `0f` — a zero-size card would collapse Cantor Obscura /
 * Pipeline Peek / Charta Obscura to an untappable region.
 */
class NowPlayingBudgetInvE1cDeficitCounterexampleTest {

    @Test
    fun `genuinely impossible landscape canvas fires deficitWarning and raises to the touch floor, not zero`() {
        val canvasHeightDp = 150f
        val contentWidthDp = 1224f
        val dims = VoxDimensions.from(widthDp = 1280, heightDp = 150, orientation = VoxOrientation.Landscape)
        assertTrue(isLandscapeShaped(canvasHeightDp, contentWidthDp))
        val touchFloorFraction = TOUCH_FLOOR_DP / contentWidthDp

        val resolved = resolveNowPlayingBudget(
            canvasHeightDp = canvasHeightDp,
            contentWidthDp = contentWidthDp,
            dims = dims,
            text = E1_TEXT,
        )

        assertTrue("150dp landscape canvas must fire deficitWarning", resolved.deficitWarning)
        assertEquals(
            "Landscape Tier 3 must raise to the touch-floor fraction, not 0f and not the old width-anchored pin",
            touchFloorFraction,
            resolved.artworkFraction,
            0.0001f,
        )
        assertTrue("touch floor fraction must be strictly positive", resolved.artworkFraction > 0f)
    }
}

/**
 * INV — Juris P1 split-screen counterexample: Android does not honor
 * `setRequestedOrientation` in split-screen multi-window, and the standalone
 * NowPlaying route carries no width gate — a landscape-shaped, tiny-height
 * split-screen canvas is a reachable cohort, not a synthetic-only edge case.
 * This canvas is impossible for honest art (chrome alone exceeds it, same class
 * as the 150dp counterexample) but must still surface exactly the 48dp-equivalent
 * touch-floor fraction, not a collapsed sliver.
 */
class NowPlayingBudgetTouchFloorSplitScreenTest {

    @Test
    fun `split-screen-class 600x300 canvas returns exactly the touch-floor fraction`() {
        val canvasHeightDp = 300f
        val contentWidthDp = 600f
        val dims = VoxDimensions.from(widthDp = 600, heightDp = 300, orientation = VoxOrientation.Landscape)
        assertTrue(isLandscapeShaped(canvasHeightDp, contentWidthDp))
        val touchFloorFraction = TOUCH_FLOOR_DP / contentWidthDp // 48/600 = 0.08 exactly

        val resolved = resolveNowPlayingBudget(
            canvasHeightDp = canvasHeightDp,
            contentWidthDp = contentWidthDp,
            dims = dims,
            text = E1_TEXT,
        )

        assertTrue("split-screen-class canvas must fire deficitWarning", resolved.deficitWarning)
        assertEquals(0.08f, touchFloorFraction, 0.0001f)
        assertEquals(
            "split-screen deficit must raise to the touch floor exactly",
            touchFloorFraction,
            resolved.artworkFraction,
            0.0001f,
        )
    }
}

// ── Rite of the Raised Throne — Gate 0 (The Measured Field) ────────────────────
//
// campaign memory/proposed/campaign_rite_of_the_raised_throne.md §4/§5. Test
// infrastructure only this gate — no production source touched. The oracle
// below freezes TODAY's resolveNowPlayingBudget (post-Gate-E1, pre-Lever-A/B)
// so INV-RT-1 (R4 portrait byte-identity) has a literal baseline once Gate 1
// lands the tabletLandscape-only Lever A/B branches.

/**
 * Frozen tier oracle (INV-RT-1 and its descendants) — an independent hand-transcription of the cascade's
 * DECISIONS and of the cover rule, written without calling any production helper, RE-BASELINED for the measured layout.
 * The changes made by design: the column's top inset is [HEADER_TOP_INSET_DP] (8dp,
 * was 16), the bottom pad is [OUTER_BOTTOM_PAD_DP] (16dp), the text is MEASURED ([NowPlayingTextHeights]) in
 * place of nominal line heights, the times row carries its 4dp gap, and the cover is no longer the margin-
 * bearing solve but `clamp(room, floor, content width)` where room is the pager height less the measured
 * block and the art gap, WITHOUT the 20dp safety margin. What stays frozen is every decision: which tier
 * fires and which control scale wins are still judged on `room - SAFETY_MARGIN_DP`, against the same floors,
 * and Levers A/B are NOT modeled (so the oracle is only ever compared on non-tabletLandscape cells).
 * It was frozen on 2026-12-20 against the hand figures in [NowPlayingBudgetFilledFrameTest].
 *
 * The retired pre-rite oracle's byte-identity claim (the old margin-bearing cover) is deliberately gone: the
 * margin-less cover is a change by design, so the equivalence grids now pin "same decisions, same controls,
 * cover = the clamp" instead.
 */
private fun frozenRoomDp(
    canvasHeightDp: Float,
    dims: VoxDimensions,
    text: NowPlayingTextHeights,
    headerHeightDp: Float,
    controlScale: Float,
): Float {
    val artGap = ART_GAP_DP
    val xs = dims.spacerXs.value
    val playButton = dims.playButtonSize.value * controlScale
    val scrubber = dims.scrubberHeight.value * controlScale
    val readout = maxOf(44f, 8f + text.readoutLineDp + 4f + text.badgeDp)
    val block = text.titleDp + 4f + text.artistDp + readout
    val above = 8f + headerHeightDp + LUX_UNDERLINE_DP + artGap
    val below = xs + scrubber + 4f + text.timesRowDp + xs + playButton + xs + 16f
    return canvasHeightDp - above - below - (artGap + block)
}

private fun frozenSolve(
    canvasHeightDp: Float,
    contentWidthDp: Float,
    dims: VoxDimensions,
    text: NowPlayingTextHeights,
    headerHeightDp: Float,
    controlScale: Float,
): Float {
    val maxArt = frozenRoomDp(canvasHeightDp, dims, text, headerHeightDp, controlScale) - SAFETY_MARGIN_DP
    return if (maxArt <= 0f) -1f else maxArt / contentWidthDp
}

private fun frozenCover(
    canvasHeightDp: Float,
    contentWidthDp: Float,
    dims: VoxDimensions,
    text: NowPlayingTextHeights,
    headerHeightDp: Float,
    controlScale: Float,
    floorFraction: Float,
): Float {
    val room = frozenRoomDp(canvasHeightDp, dims, text, headerHeightDp, controlScale)
    return maxOf(room / contentWidthDp, floorFraction).coerceAtMost(ARTWORK_CEILING)
}

private fun preRaisedThroneResolveNowPlayingBudget(
    canvasHeightDp: Float,
    contentWidthDp: Float,
    dims: VoxDimensions,
    text: NowPlayingTextHeights,
    headerHeightDp: Float = INLINE_HEADER_DP,
    embedded: Boolean = false,
): ResolvedBudget {
    val landscapeShaped = isLandscapeShaped(canvasHeightDp = canvasHeightDp, contentWidthDp = contentWidthDp)
    val touchFloorFraction = if (contentWidthDp > 0f) TOUCH_FLOOR_DP / contentWidthDp else ARTWORK_FLOOR
    val effectiveFloor = if (landscapeShaped) touchFloorFraction else ARTWORK_FLOOR

    fun budget(scale: Float, cover: Float, deficit: Boolean) = ResolvedBudget(
        artworkFraction = cover,
        playButtonSize = (dims.playButtonSize.value * scale).dp,
        innerRingSize = (dims.innerRingSize.value * scale).dp,
        cogOrnamentSize = (dims.cogOrnamentSize.value * scale).dp,
        progressRingSize = (dims.progressRingSize.value * scale).dp,
        playIconSize = (dims.playIconSize.value * scale).dp,
        scrubberHeight = (dims.scrubberHeight.value * scale).dp,
        skipButtonSize = dims.skipButtonSize,
        skipIconSize = dims.skipIconSize,
        deficitWarning = deficit,
        artGap = ART_GAP_DP.dp,
        spacerXs = dims.spacerXs,
        tabletLandscape = false, // no lever is modeled: only compared on non-tabletLandscape cells
    )

    if (frozenSolve(canvasHeightDp, contentWidthDp, dims, text, headerHeightDp, 1.0f) >= effectiveFloor) {
        return budget(1.0f, frozenCover(canvasHeightDp, contentWidthDp, dims, text, headerHeightDp, 1.0f, effectiveFloor), false)
    }

    var s = 1.0f
    while (s > SCALE_FLOOR) {
        s -= 0.05f
        val controlScale = s.coerceAtLeast(SCALE_FLOOR)
        if (frozenSolve(canvasHeightDp, contentWidthDp, dims, text, headerHeightDp, controlScale) >= effectiveFloor) {
            return budget(
                controlScale,
                frozenCover(canvasHeightDp, contentWidthDp, dims, text, headerHeightDp, controlScale, effectiveFloor),
                false,
            )
        }
        if (controlScale == SCALE_FLOOR) break
    }

    Log.w(
        "NowPlayingBudget",
        "Tier 3 deficit (frozen oracle): canvas=${canvasHeightDp}dp width=${contentWidthDp}dp " +
            "screenClass=${dims.screenClass} landscapeShaped=$landscapeShaped",
    )
    val tier3Floor = if (embedded) touchFloorFraction else effectiveFloor
    return budget(
        SCALE_FLOOR,
        frozenCover(canvasHeightDp, contentWidthDp, dims, text, headerHeightDp, SCALE_FLOOR, tier3Floor),
        true,
    )
}

/**
 * Synthetic chrome-height profiles fed to both the live function and the
 * frozen oracle in [NowPlayingBudgetRaisedThroneInvRt1Test] — NOT a claim
 * about real OS fontScale (Vox pins that calibration at 1.0; see
 * [NowPlayingBudgetTest]'s own KDoc). [WIDE] exists only to prove INV-RT-1
 * holds regardless of the tier cascade's chrome-height inputs, standing in
 * for any future typography/config change that alters title/artist/times
 * line heights.
 */
enum class LineHeightProfile(
    val titleLineHeightDp: Float,
    val artistLineHeightDp: Float,
    val timesRowHeightDp: Float,
) {
    NORMAL(32f, 24f, 16f),
    WIDE(40f, 30f, 20f);

    /** The profile as measured text: the readout's two lines and the times row take the third figure. */
    val text: NowPlayingTextHeights
        get() = NowPlayingTextHeights(
            titleDp = titleLineHeightDp,
            artistDp = artistLineHeightDp,
            readoutLineDp = timesRowHeightDp,
            badgeDp = timesRowHeightDp,
            timesRowDp = timesRowHeightDp,
        )
}

private const val RT_INSET_ZERO_DP = 0
// Rite of the Raised Throne, Gate 1 obligation 4 (C5, SOLVED): these RT_* names now
// ALIAS the canonical `internal const val`s in `NowPlayingBudget.kt` (same package,
// `ui.util` — no import needed; AGP compiles `test` as a friend of `main`) instead of
// re-literal-ing the values, per Reductor P1's "one shared chrome/inset model" finding
// (§8.3). The RT_ prefix is kept to avoid a file-wide rename sweep across this file's
// hundreds of existing RT_* references — but the values are ALWAYS read from the
// canonical source now, never hand-copied.
private const val RT_INSET_GESTURE_DP = SYSTEM_INSET_GESTURE_DP
private const val RT_SYSTEM_INSET_DP_3BUTTON = SYSTEM_INSET_DP_3BUTTON

// ── Gate 0 Fixup 2 (Scrutator P1, pass 2) — TRUE tablet chrome, device-measured ──
//
// The RT_INSET_* / RT_SYSTEM_INSET_DP_3BUTTON figures above model OS-only
// status+nav insets (registry.L7's advisory numbers). Production's standalone
// Now Playing route does NOT sit directly on the raw window — it lives inside
// `MainActivity`'s `Scaffold(bottomBar = { VoxBottomBar(...) })`, and
// `VoxBottomBar` (1dp horizon line + Material3 `NavigationBar`, 80dp, which
// itself absorbs the system nav inset) is ALWAYS space-reserving — collapse
// only changes its alpha, never its layout height. The OS-only figures above
// therefore UNDER-MODEL the true consumed chrome on a tablet by ~89-90dp.
//
// Measured 2026-09-28 on the VoxTablet emulator (1280×800 @ 160dpi, so
// px == dp) via `uiautomator dump`: the Scaffold content region resolves to
// `[0,24]–[1280,687]` in gesture-nav mode (canvas height 663) and
// `[0,24]–[1280,663]` in 3-button-nav mode (canvas height 639). Composition
// breakdown:
//   gesture:   status 24 + horizon 1 + NavigationBar 80 + gesture inset 32 = 137
//   3-button:  status 24 + horizon 1 + NavigationBar 80 + nav inset      56 = 161
// (both confirmed against the measured canvas heights: 800-137=663, 800-161=639.)
// Canonical source: NowPlayingBudget.kt's TABLET_CHROME_GESTURE_DP/TABLET_CHROME_3BUTTON_DP.
private const val RT_TABLET_CHROME_GESTURE_DP = TABLET_CHROME_GESTURE_DP
private const val RT_TABLET_CHROME_3BUTTON_DP = TABLET_CHROME_3BUTTON_DP

/**
 * INV-RT-1 (campaign §4, R4 hard portrait/non-tablet-landscape no-touch
 * constraint) — the Raised Throne equivalence grid.
 *
 * **TA1:** for every cell where `tabletLandscape` (§4's C3 predicate,
 * `isLandscapeShaped(canvasHeightDp, contentWidthDp) && dims.screenClass in
 * {XLarge, XXLarge}`) is FALSE at the cell's tested inset,
 * [resolveNowPlayingBudget] must equal [preRaisedThroneResolveNowPlayingBudget]
 * field-for-field; the predicate itself is asserted `false` first (`assertFalse`
 * fails loudly if a cell's classification silently drifts to `true` at any
 * swept inset — see the inset discipline below). At Gate 0 the equality holds
 * trivially (Levers A/B do not exist yet); Gate 1 must not regress it — a
 * mismatch here means Lever A or B leaked outside the tabletLandscape branch.
 *
 * **TA2:** on every phone (portrait or split-screen-squat), every tablet
 * portrait canvas, the embedded Library pane, and every landscape window
 * narrower than 600dp, Now Playing renders byte-identically before and after
 * this rite lands — R4's "no-touch" promise, verified at FIVE candidate
 * system-inset depths (0, gesture-nav ~48dp, 3-button-nav ~72dp — registry.L7
 * OS-only advisory figures — plus the device-measured TRUE tablet-chrome
 * depths 137/gesture and 161/3-button, `RT_TABLET_CHROME_GESTURE_DP` /
 * `RT_TABLET_CHROME_3BUTTON_DP`, Gate 0 Fixup 2 — see that constant's
 * provenance KDoc), not just the nominal `heightDp` a naive Preview reading
 * would use.
 *
 * **TA3:** preserves R4 (campaign §1, hard constraint) — every
 * `tabletLandscape == false` canvas is unamended by this rite, at every
 * inset depth (OS-only or TRUE-chrome) a real device can present, not merely
 * at inset = 0.
 *
 * **Inset discipline (Logis+Juris P1 fixup, Gate 0 pass 1; widened Gate 0
 * Fixup 2):** `canvasHeightDp` here is `heightDp - insetDp`, never raw
 * `heightDp` — mirroring `resolveNowPlayingBudget`'s own post-inset contract
 * (registry.L7) and this file's `RT_SYSTEM_INSET_DP_3BUTTON` golden-matrix
 * convention. The general cohort below sweeps `insetDp ∈ {0, 48, 72, 137,
 * 161}` per cell; a handful of threshold-straddle cells (labeled `@insetN` in
 * their description) are inset-specific by construction — their height was
 * chosen relative to that one inset to land just inside or just outside
 * [LANDSCAPE_ASPECT_THRESHOLD] = 1.3 at exactly that post-inset canvas, so
 * sweeping them across other insets would test a different, unintended ratio.
 * A deeper inset shrinks the post-inset canvas for a FIXED nominal height,
 * which only ever pushes a cell's aspect ratio MORE landscape (never less) —
 * so widening the sweep to 137/161 cannot silently hide a regression the
 * narrower sweep would have caught, but it DOES require two cohort members
 * with thin margins at the OS-only insets to carry restricted `insets`
 * overrides rather than the full default sweep — see "Embedded band corner
 * 720x600" and "Near-square foldable-like 850x750" below, both flagged
 * in-line where they diverge.
 *
 * Cohorts swept (campaign §5 Gate 0 bullet list; each classification claim
 * below holds AT EVERY SWEPT INSET unless a specific inset is named):
 *  - phone portrait, Compact/Regular/Large incl. short screens (mirrors
 *    [NowPlayingBudgetTest]'s own bucket list) — portrait at every inset
 *  - tablet portrait (XLarge/XXLarge width, portrait-shaped aspect) — portrait
 *    at every inset
 *  - embedded-pane band (480-720dp wide x 600-900dp tall, incl. the
 *    near-square and 1.2-aspect corners already named by
 *    [NowPlayingBudgetIsLandscapeShapedTest]) — portrait-shaped-by-width-lock
 *    at every inset for most of the band (Large/XLarge-below-840 bucket);
 *    EXCEPTION — "Embedded band corner 720x600 (aspect 1.2)" is XLarge width
 *    (>=600dp), NOT width-locked, and at the TRUE tablet-chrome depths
 *    (137/161) it classifies tabletLandscape TRUE by GEOMETRY ALONE — both
 *    halves of C3 hold (`contentWidthDp=664 > canvasHeightDp x 1.3` at both
 *    depths). **Fixup 2's rationale for excluding it here was FALSE** (Logis
 *    P0, Fixup 2 Veritas): the pane composes inside the SAME
 *    `Scaffold(bottomBar = VoxBottomBar)` / `innerPadding` as the standalone
 *    route (`MainActivity.kt:1387/1403/6253/6613`; `TwoPaneHost.kt` measures
 *    inside it), so "not a full-Scaffold standalone route" does not hold.
 *    Restricted here to `insets = {0, 48, 72}` for the TRUE reason instead:
 *    this grid asserts `assertFalse`, and at 137/161 the cell is genuinely
 *    tabletLandscape by geometry — a real F5-gap (§4 Correction, INV-RT-7).
 *    The gap is NOT hidden: Gate 0 pinned it TRUE at 137/161 (the retired
 *    pre-Gate-1 baseline, "F5 GAP" label); since Gate 1 those rows live in
 *    [NowPlayingBudgetInvRt7EmbeddedByteIdentityTest], driven with
 *    `embedded = true`, where the structural `!embedded` lock closes it —
 *    not geometry.
 *  - phone split-screen squat (landscape-shaped by aspect, but width < 600dp
 *    -> Large bucket -> excluded from tabletLandscape by C3's width lock) —
 *    excluded at every inset regardless of aspect
 *  - a sub-600dp landscape freeform cell (~580x400, F4-RULED excluded) —
 *    excluded at every inset
 *  - a near-square foldable-like replacement cell (850x750, XXLarge width)
 *    that stays portrait-shaped through inset 137 — restricted to `insets =
 *    {0, 48, 72, 137}`; at inset 161 (TRUE 3-button-nav chrome) it crosses
 *    into tabletLandscape — see its own inline comment for the arithmetic and
 *    [NowPlayingBudgetGate1LeverARecoveryTest]'s
 *    "NAV-MODE-FLIP" row for the TRUE-at-161 side (Gate 0 Fixup 2,
 *    Geometricus P2: the SAME nominal canvas classifies portrait under
 *    gesture-nav chrome and tabletLandscape under 3-button-nav chrome — a
 *    real listener's nav-mode setting alone flips this cell). (The ORIGINAL
 *    841x673 foldable-like cell classified portrait at inset 0/48 but crosses
 *    INTO tabletLandscape at the 72dp worst case — Logis+Juris P1 finding,
 *    Gate 0 pass 1 — and has been moved to
 *    the tabletLandscape-TRUE cohort, where it belongs — Gate 0 Fixup 2; since
 *    Gate 1 it is driven at 72/137/161 in
 *    [NowPlayingBudgetGate1LeverARecoveryTest].)
 *  - XLarge- and XXLarge-width threshold-straddle cells, expected-FALSE side
 *    (ratio just under 1.3), one per swept inset — see inline arithmetic.
 *    Their expected-TRUE mirrors (ratio just over 1.3, same width/inset) live
 *    in [NowPlayingBudgetGate1LeverARecoveryTest].
 *
 * Each cell runs under both [LineHeightProfile] values.
 */
@RunWith(Parameterized::class)
class NowPlayingBudgetRaisedThroneInvRt1Test(
    private val widthDp: Int,
    private val heightDp: Int,
    private val insetDp: Int,
    private val profile: LineHeightProfile,
    private val description: String,
) {
    @Test
    fun `non-tablet-landscape cell matches the frozen pre-rite oracle field-for-field`() {
        val dims = VoxDimensions.from(widthDp = widthDp, heightDp = heightDp)
        val canvasHeightDp = (heightDp - insetDp).toFloat()
        val contentWidthDp = widthDp.toFloat() - 2f * dims.horizontalPadding.value
        val tabletLandscape = isTabletLandscape(
            canvasHeightDp = canvasHeightDp, contentWidthDp = contentWidthDp, dims = dims, embedded = false,
        )
        assertFalse(
            "$description inset=${insetDp}dp must NOT classify tabletLandscape for this grid (see class KDoc cohorts)",
            tabletLandscape,
        )

        val live = resolveNowPlayingBudget(
            canvasHeightDp = canvasHeightDp,
            contentWidthDp = contentWidthDp,
            dims = dims,
            text = profile.text,
        )
        val oracle = preRaisedThroneResolveNowPlayingBudget(
            canvasHeightDp = canvasHeightDp,
            contentWidthDp = contentWidthDp,
            dims = dims,
            text = profile.text,
        )
        assertBudgetMatches(
            "$description inset=${insetDp}dp [${profile.name}] — INV-RT-1 violation (live diverged from the frozen tier oracle)",
            oracle,
            live,
        )
    }

    companion object {
        // Gate 0 Fixup 2: widened to include the device-measured TRUE tablet
        // chrome depths (RT_TABLET_CHROME_GESTURE_DP=137, RT_TABLET_CHROME_3BUTTON_DP=161)
        // alongside the OS-only advisory figures — see that constant's provenance
        // KDoc above. Two cells in this cohort do not tolerate the deeper sweep
        // without reclassifying (a smaller post-inset canvas makes a fixed-width
        // cell MORE landscape-shaped, never less) and carry their own restricted
        // `insets` override with an inline note: "Embedded band corner 720x600"
        // and "Near-square foldable-like 850x750" below.
        private val SWEPT_INSETS = listOf(
            RT_INSET_ZERO_DP,
            RT_INSET_GESTURE_DP,
            RT_SYSTEM_INSET_DP_3BUTTON,
            RT_TABLET_CHROME_GESTURE_DP,
            RT_TABLET_CHROME_3BUTTON_DP,
        )

        private data class Cell(val w: Int, val h: Int, val label: String, val insets: List<Int> = SWEPT_INSETS)

        @JvmStatic
        @Parameterized.Parameters(name = "{4} inset={2} [{3}]")
        fun cells(): List<Array<Any>> {
            val cells = listOf(
                // Phone portrait — Compact/Regular/Large incl. short screens.
                Cell(355, 640, "Compact 355x640 short"),
                Cell(355, 740, "Compact 355x740"),
                Cell(390, 720, "Regular 390x720 short"),
                Cell(390, 844, "Regular 390x844"),
                Cell(412, 780, "Large 412x780 tight"),
                Cell(412, 891, "Large 412x891"),
                Cell(412, 915, "S24 Ultra 412x915"),
                // Tablet portrait.
                Cell(600, 960, "Small Tablet Portrait 600x960"),
                Cell(800, 1280, "Tab S6 Portrait 800x1280"),
                Cell(840, 1280, "Pixel Tablet Portrait 840x1280"),
                Cell(1024, 1366, "12.9in-class Portrait 1024x1366"),
                // Embedded-pane band.
                Cell(480, 600, "Embedded band 480x600"),
                Cell(563, 740, "Embedded band 563x740"),
                Cell(720, 900, "Embedded band 720x900"),
                // Gate 0 Fixup 2 discrepancy (not named by the Fabricator brief —
                // found while widening SWEPT_INSETS): at inset137/161 the smaller
                // post-inset canvas pushes this corner's aspect PAST the 1.3
                // threshold — contentWidthDp = 720-56 = 664; inset137:
                // canvasHeightDp=463, threshold=463x1.3=601.9 -> 664>601.9 LANDSCAPE;
                // inset161: canvasHeightDp=439, threshold=439x1.3=570.7 -> 664>570.7
                // LANDSCAPE. This cell is GEOMETRICALLY tabletLandscape at 137/161 —
                // Fixup 2's "not a full-Scaffold route" rationale for excluding it
                // was FALSE (Logis P0, Fixup 2 Veritas — Fixup 3): the embedded pane
                // composes inside the SAME Scaffold/innerPadding as the standalone
                // route. Restricted here to `insets = {0, 48, 72}` because this grid
                // asserts assertFalse and 137/161 are genuinely TRUE for this cell —
                // NOT because the true-chrome depths don't apply to a pane. The gap
                // is not hidden: its 137/161 rows ("F5 GAP") live in
                // NowPlayingBudgetInvRt7EmbeddedByteIdentityTest, driven with
                // embedded = true, where the structural `!embedded` lock
                // (INV-RT-7) closes it at Gate 1, not geometry.
                Cell(
                    720, 600, "Embedded band corner 720x600 (aspect 1.2)",
                    insets = listOf(RT_INSET_ZERO_DP, RT_INSET_GESTURE_DP, RT_SYSTEM_INSET_DP_3BUTTON),
                ),
                Cell(700, 680, "Near-square corner 700x680"),
                // Phone split-screen squat (landscape-shaped, width < 600 -> Large, EXCLUDED).
                Cell(480, 300, "Phone split-screen squat 480x300"),
                Cell(550, 280, "Phone split-screen squat 550x280"),
                Cell(599, 290, "Phone split-screen squat 599x290 (Large ceiling)"),
                // Sub-600dp landscape freeform (F4-RULED excluded).
                Cell(580, 400, "Sub-600dp freeform 580x400 (F4-excluded)"),
                // Near-square foldable-like REPLACEMENT (Logis+Juris P1 fixup, Gate 0
                // pass 1): the original 841x673 cell classified portrait only at
                // inset 0/48 and crossed into tabletLandscape at inset 72 — moved to
                // the tabletLandscape-TRUE cohort (since Gate 1:
                // NowPlayingBudgetGate1LeverARecoveryTest). This cell is chosen with
                // enough margin to stay portrait-shaped at ALL THREE swept insets.
                // contentWidthDp = 850 - 2x28 = 794 (XXLarge horizontalPadding).
                //   inset 0:   canvasHeightDp=750, threshold=750x1.3=975.0 -> 794<975.0  portrait (margin 181.0dp)
                //   inset 48:  canvasHeightDp=702, threshold=702x1.3=912.6 -> 794<912.6  portrait (margin 118.6dp)
                //   inset 72:  canvasHeightDp=678, threshold=678x1.3=881.4 -> 794<881.4  portrait (margin  87.4dp)
                //   inset 137: canvasHeightDp=613, threshold=613x1.3=796.9 -> 794<796.9  portrait (margin   2.9dp)
                // Gate 0 Fixup 2 — THE NAV-MODE-FLIP CELL (Geometricus P2): at the
                // TRUE 3-button-nav chrome depth this cell crosses the boundary —
                //   inset 161: canvasHeightDp=589, threshold=589x1.3=765.7 -> 794>765.7 LANDSCAPE (margin 28.3dp over)
                // i.e. the SAME nominal 850x750 canvas classifies portrait under
                // gesture-nav chrome but tabletLandscape under 3-button-nav chrome —
                // a real listener's nav-mode setting alone flips this cell's
                // presentation. Pinned on BOTH sides: FALSE here through inset 137
                // (insets restricted below to exclude 161, where it is no longer
                // false), and TRUE at inset 161 in
                // NowPlayingBudgetGate1LeverARecoveryTest's
                // own "NAV-MODE-FLIP" row.
                Cell(
                    850, 750, "Near-square foldable-like 850x750 (XXLarge, portrait-shaped through inset137, nav-mode-flip at 161)",
                    insets = listOf(RT_INSET_ZERO_DP, RT_INSET_GESTURE_DP, RT_SYSTEM_INSET_DP_3BUTTON, RT_TABLET_CHROME_GESTURE_DP),
                ),
                // Threshold-straddle, expected-FALSE side (ratio just UNDER 1.3),
                // one inset each — mirrors, at the SAME width/inset, the
                // expected-TRUE cells in NowPlayingBudgetGate1LeverARecoveryTest.
                // XLarge width 700, contentWidthDp = 700-56 = 644.
                //   inset 0:  canvasHeightDp=496, threshold=496x1.3=644.8  -> 644<644.8  portrait (ratio 1.2984)
                Cell(700, 496, "XLarge straddle-false 700x496 (ratio 1.2984)", insets = listOf(RT_INSET_ZERO_DP)),
                //   inset 48: canvasHeightDp=497, threshold=497x1.3=646.1  -> 644<646.1  portrait (ratio 1.2958)
                Cell(700, 545, "XLarge straddle-false 700x545 (ratio 1.2958)", insets = listOf(RT_INSET_GESTURE_DP)),
                //   inset 72: canvasHeightDp=497, threshold=497x1.3=646.1  -> 644<646.1  portrait (ratio 1.2958)
                Cell(700, 569, "XLarge straddle-false 700x569 (ratio 1.2958)", insets = listOf(RT_SYSTEM_INSET_DP_3BUTTON)),
                // XXLarge width 900, contentWidthDp = 900-56 = 844.
                //   inset 0:  canvasHeightDp=651, threshold=651x1.3=846.3  -> 844<846.3  portrait (ratio 1.2965)
                Cell(900, 651, "XXLarge straddle-false 900x651 (ratio 1.2965)", insets = listOf(RT_INSET_ZERO_DP)),
                //   inset 48: canvasHeightDp=651, threshold=651x1.3=846.3  -> 844<846.3  portrait (ratio 1.2965)
                Cell(900, 699, "XXLarge straddle-false 900x699 (ratio 1.2965)", insets = listOf(RT_INSET_GESTURE_DP)),
                //   inset 72: canvasHeightDp=651, threshold=651x1.3=846.3  -> 844<846.3  portrait (ratio 1.2965)
                Cell(900, 723, "XXLarge straddle-false 900x723 (ratio 1.2965)", insets = listOf(RT_SYSTEM_INSET_DP_3BUTTON)),
                // Gate 0 Fixup 2 — same straddle-false cells, held at the SAME
                // canvasHeightDp (hence identical ratio) but at the TRUE
                // tablet-chrome depths (137/161) via heightDp = canvasHeightDp +
                // insetDp, mirroring the OS-only rows above and bracketing the
                // same expected-TRUE mirrors at 137/161 in
                // NowPlayingBudgetGate1LeverARecoveryTest.
                //   inset 137: canvasHeightDp=496, threshold=496x1.3=644.8 -> 644<644.8 portrait (ratio 1.2984)
                Cell(700, 633, "XLarge straddle-false 700x633 (ratio 1.2984)", insets = listOf(RT_TABLET_CHROME_GESTURE_DP)),
                //   inset 161: canvasHeightDp=496, threshold=496x1.3=644.8 -> 644<644.8 portrait (ratio 1.2984)
                Cell(700, 657, "XLarge straddle-false 700x657 (ratio 1.2984)", insets = listOf(RT_TABLET_CHROME_3BUTTON_DP)),
                //   inset 137: canvasHeightDp=651, threshold=651x1.3=846.3 -> 844<846.3 portrait (ratio 1.2965)
                Cell(900, 788, "XXLarge straddle-false 900x788 (ratio 1.2965)", insets = listOf(RT_TABLET_CHROME_GESTURE_DP)),
                //   inset 161: canvasHeightDp=651, threshold=651x1.3=846.3 -> 844<846.3 portrait (ratio 1.2965)
                Cell(900, 812, "XXLarge straddle-false 900x812 (ratio 1.2965)", insets = listOf(RT_TABLET_CHROME_3BUTTON_DP)),
            )
            return cells.flatMap { c ->
                c.insets.flatMap { inset ->
                    LineHeightProfile.values().map { p -> arrayOf<Any>(c.w, c.h, inset, p, c.label) }
                }
            }
        }
    }
}

/**
 * **RETIRED at Rite of the Raised Throne, Gate 1** (Reductor P2, campaign §5 Gate 1
 * bullet "Retire `NowPlayingBudgetRaisedThronePreGate1TabletLandscapeBaselineTest`").
 *
 * The class this KDoc replaced pinned, byte-for-byte, that every tabletLandscape
 * cell matched the frozen pre-rite oracle — the named Gate-0 "before" witness for
 * the art-starvation wound (campaign §0). It said, in its own words, "THIS TEST IS
 * EXPECTED TO FAIL AT GATE 1 the instant Lever A's new tabletLandscape-only branch
 * lands... Do NOT weaken or delete this test to make Gate 1 pass; RETIRE it
 * explicitly in the Gate 1 commit with a citation back to this KDoc." This citation
 * is that retirement. It is superseded by two Gate 1 classes below:
 *  - [NowPlayingBudgetGate1LeverARecoveryTest] — the SAME standalone
 *    (`embedded = false`) golden-matrix / foldable-like / straddle cells, now
 *    asserting the POST-Gate-1 expectation: Lever A/B recovers strictly MORE
 *    artwork height than the frozen oracle, never less (INV-RT-2 no forced
 *    overflow / Lever-A monotonicity, campaign §9 Logis P1), with `deficitWarning`
 *    still false.
 *  - [NowPlayingBudgetInvRt7EmbeddedByteIdentityTest] — the three "F5 GAP" rows
 *    this retired class pinned TRUE-side (the embedded-pane geometric hole Fixup 2
 *    wrongly suppressed) move here, driven with `embedded = true`, proving INV-RT-7:
 *    the structural `!embedded` lock (F5) closes the hole Gate 0 disclosed, not
 *    geometry — these cells now match the pre-rite oracle BYTE-IDENTICALLY again,
 *    for the opposite reason (embedded exclusion, not portrait-shaped aspect).
 */

/**
 * Rite of the Raised Throne, Gate 1 (campaign §5) — Lever A/B POST-implementation
 * recovery grid. Successor to the retired pre-Gate-1 baseline (KDoc above); SAME
 * standalone (`embedded = false`) cells (golden matrix + foldable-like +
 * Pixel-Fold-class + nav-mode-flip TRUE side + threshold-straddle-TRUE), MINUS the
 * three "F5 GAP" embedded-pane-shaped rows, which move to
 * [NowPlayingBudgetInvRt7EmbeddedByteIdentityTest] (embedded exclusion, not this
 * grid's standalone-recovery question).
 *
 * **TA1:** for every cell (which the test re-confirms classifies `tabletLandscape ==
 * true` via [isTabletLandscape] with `embedded = false`), the LIVE
 * [resolveNowPlayingBudget] (Lever A/B active) yields `artworkFraction` strictly
 * GREATER than the frozen [preRaisedThroneResolveNowPlayingBudget] oracle (Lever-A
 * monotonicity, campaign §9 Logis P1: shrinking controls only ever subtracts
 * chrome, so recovered art can only grow versus the pre-rite solve — never shrink,
 * never overflow the ceiling clamp) — and `deficitWarning` remains `false` (INV-RT-2:
 * no forced overflow).
 *
 * **TA2:** this is the fix becoming visible — the art-starvation wound named at
 * campaign §0 (landscape tablet art rendering at ~19-27% of screen width) narrows
 * on every witnessed tablet-landscape geometry; the goldens in
 * `NowPlayingLayoutBudgetPreviews.kt` render the same recovery pixel-for-pixel.
 *
 * **TA3:** preserves the doctrinal envelope — `artworkFraction` stays within
 * `[touchFloorFraction, ARTWORK_CEILING]` and every co-scaled control stays at or
 * above [SCALE_FLOOR] (INV-RT-3 touch floor).
 */
@RunWith(Parameterized::class)
class NowPlayingBudgetGate1LeverARecoveryTest(
    private val widthDp: Int,
    private val heightDp: Int,
    private val insetDp: Int,
    private val description: String,
) {
    @Test
    fun `tabletLandscape cell recovers strictly more artwork than the frozen pre-rite oracle`() {
        val dims = VoxDimensions.from(widthDp = widthDp, heightDp = heightDp, orientation = VoxOrientation.Landscape)
        val canvasHeightDp = (heightDp - insetDp).toFloat()
        val contentWidthDp = widthDp.toFloat() - 2f * dims.horizontalPadding.value
        val tabletLandscape = isTabletLandscape(
            canvasHeightDp = canvasHeightDp, contentWidthDp = contentWidthDp, dims = dims, embedded = false,
        )
        assertTrue("$description inset=${insetDp}dp must classify tabletLandscape", tabletLandscape)

        val live = resolveNowPlayingBudget(
            canvasHeightDp = canvasHeightDp,
            contentWidthDp = contentWidthDp,
            dims = dims,
            text = E1_TEXT,
        )
        val oracle = preRaisedThroneResolveNowPlayingBudget(
            canvasHeightDp = canvasHeightDp,
            contentWidthDp = contentWidthDp,
            dims = dims,
            text = E1_TEXT,
        )

        // Lever-A monotonicity (campaign §9, Logis P1): shrinking controls only ever
        // subtracts chrome, so the recovered fraction can only be >= the pre-rite
        // solve — NEVER a regression. On a cell so tight that even the pre-rite
        // cascade already deficited (chrome alone exceeds the budget at every
        // control scale down to SCALE_FLOOR), Lever A alone could not manufacture
        // height: both oracle and live raised to the SAME `touchFloorFraction`
        // (INV-E1c). Lever G (2026-09-29) changed that on tabletLandscape — the
        // yielded header strip (57dp less the 8dp breathing band) IS new height, so a pre-rite deficit cell may
        // now recover outright (700×500 split-screen does, at both chrome depths).
        // Either outcome is lawful on such a cell: still a deficit, raised to
        // exactly the touch floor; or a true recovery at or above it, no
        // longer flagged. Genuine strict improvement is asserted only where the
        // pre-rite oracle did NOT already deficit.
        assertTrue(
            "$description inset=${insetDp}dp — Gate 1 must never regress below the pre-rite oracle " +
                "(live=${live.artworkFraction}, oracle=${oracle.artworkFraction})",
            live.artworkFraction >= oracle.artworkFraction - 0.0001f,
        )
        if (oracle.deficitWarning) {
            val touchFloorFraction = TOUCH_FLOOR_DP / contentWidthDp
            if (live.deficitWarning) {
                assertEquals(
                    "$description inset=${insetDp}dp — a cell still in deficit must raise to exactly " +
                        "touchFloorFraction, not something else",
                    touchFloorFraction, live.artworkFraction, 0.0001f,
                )
            } else {
                assertTrue(
                    "$description inset=${insetDp}dp — a pre-rite deficit cell that Lever G recovered must " +
                        "clear the touch floor unaided (live=${live.artworkFraction}, floor=$touchFloorFraction)",
                    live.artworkFraction >= touchFloorFraction,
                )
            }
        } else {
            assertFalse("$description inset=${insetDp}dp must not deficit post-Gate-1", live.deficitWarning)
            assertTrue(
                "$description inset=${insetDp}dp — Gate 1 must recover MORE art than the pre-rite oracle " +
                    "(live=${live.artworkFraction}, oracle=${oracle.artworkFraction})",
                live.artworkFraction > oracle.artworkFraction + 0.0001f,
            )
        }
        assertTrue(
            "$description inset=${insetDp}dp — artworkFraction must stay within the doctrinal ceiling",
            live.artworkFraction <= ARTWORK_CEILING + 0.0001f,
        )
        assertTrue(
            "$description inset=${insetDp}dp — playButtonSize must not shrink below SCALE_FLOOR",
            live.playButtonSize.value >= dims.playButtonSize.value * SCALE_FLOOR - 0.01f,
        )
        assertTrue(
            "$description inset=${insetDp}dp — playButtonSize must actually shrink (Lever A/Tier-2 engaged)",
            live.playButtonSize.value < dims.playButtonSize.value,
        )
    }

    companion object {
        @JvmStatic
        @Parameterized.Parameters(name = "{3} inset={2}")
        fun cells(): List<Array<Any>> {
            val goldenMatrixInsets = listOf(RT_SYSTEM_INSET_DP_3BUTTON, RT_TABLET_CHROME_GESTURE_DP, RT_TABLET_CHROME_3BUTTON_DP)
            val goldenMatrix = listOf(
                Triple(1024, 640, "Landscape golden 1024x640"),
                Triple(1280, 800, "Landscape golden 1280x800 (existing)"),
                Triple(1400, 875, "Landscape golden 1400x875"),
                Triple(1480, 925, "Landscape golden 1480x925"),
                Triple(1200, 860, "Landscape golden 1200x860 (~1.4:1)"),
                Triple(1200, 900, "Landscape golden 1200x900 (4:3)"),
                Triple(700, 500, "Tablet split-screen landscape half 700x500 (>=600dp wide, IN SCOPE per F4)"),
                Triple(1280, 720, "Landscape golden 1280x720 (16:9)"),
                Triple(1366, 768, "Landscape golden 1366x768 (Chromebook/DeX-class 16:9)"),
                Triple(1600, 800, "Landscape golden 1600x800 (2:1 ultrawide)"),
            )
            val goldenRows = goldenMatrix.flatMap { (w, h, label) ->
                goldenMatrixInsets.map { inset -> arrayOf<Any>(w, h, inset, "$label") }
            }

            val fixedRows = listOf(
                arrayOf<Any>(841, 673, RT_SYSTEM_INSET_DP_3BUTTON, "Foldable-like 841x673 (XXLarge, tabletLandscape @inset72/137/161)"),
                arrayOf<Any>(841, 673, RT_TABLET_CHROME_GESTURE_DP, "Foldable-like 841x673 (XXLarge, tabletLandscape @inset72/137/161)"),
                arrayOf<Any>(841, 673, RT_TABLET_CHROME_3BUTTON_DP, "Foldable-like 841x673 (XXLarge, tabletLandscape @inset72/137/161)"),
                arrayOf<Any>(841, 701, RT_TABLET_CHROME_GESTURE_DP, "Pixel-Fold-class 841x701 (XXLarge, portrait @72, tabletLandscape @137/161)"),
                arrayOf<Any>(841, 701, RT_TABLET_CHROME_3BUTTON_DP, "Pixel-Fold-class 841x701 (XXLarge, portrait @72, tabletLandscape @137/161)"),
                arrayOf<Any>(850, 750, RT_TABLET_CHROME_3BUTTON_DP, "Near-square foldable-like 850x750 (XXLarge, NAV-MODE-FLIP: portrait@137, tabletLandscape@161)"),
                arrayOf<Any>(700, 494, RT_INSET_ZERO_DP, "XLarge straddle-true 700x494 (ratio 1.3036)"),
                arrayOf<Any>(700, 542, RT_INSET_GESTURE_DP, "XLarge straddle-true 700x542 (ratio 1.3036)"),
                arrayOf<Any>(700, 566, RT_SYSTEM_INSET_DP_3BUTTON, "XLarge straddle-true 700x566 (ratio 1.3036)"),
                arrayOf<Any>(700, 631, RT_TABLET_CHROME_GESTURE_DP, "XLarge straddle-true 700x631 (ratio 1.3036)"),
                arrayOf<Any>(700, 655, RT_TABLET_CHROME_3BUTTON_DP, "XLarge straddle-true 700x655 (ratio 1.3036)"),
                arrayOf<Any>(900, 648, RT_INSET_ZERO_DP, "XXLarge straddle-true 900x648 (ratio 1.3025)"),
                arrayOf<Any>(900, 696, RT_INSET_GESTURE_DP, "XXLarge straddle-true 900x696 (ratio 1.3025)"),
                arrayOf<Any>(900, 720, RT_SYSTEM_INSET_DP_3BUTTON, "XXLarge straddle-true 900x720 (ratio 1.3025)"),
                arrayOf<Any>(900, 785, RT_TABLET_CHROME_GESTURE_DP, "XXLarge straddle-true 900x785 (ratio 1.3025)"),
                arrayOf<Any>(900, 809, RT_TABLET_CHROME_3BUTTON_DP, "XXLarge straddle-true 900x809 (ratio 1.3025)"),
            )
            return goldenRows + fixedRows
        }
    }
}

/**
 * INV-RT-7 (campaign §4 Correction, F5) — embedded-pane byte-identity grid.
 *
 * Stitches together (Gate 1 obligation 2, §8.4):
 *  - the [NowPlayingBudgetRaisedThroneInvRt1Test] embedded-band cohort (Embedded
 *    band 480x600/563x740/720x900, the 720x600 corner, and the near-square 700x680
 *    corner) — this time driven with `embedded = true` at every swept inset
 *    `{0, 48, 72, 137, 161}`;
 *  - the three "F5 GAP" cells the retired pre-Gate-1 baseline pinned TRUE-side
 *    (embedded band corner 720x600 @137/161; the wide-short pane canvas 634x430,
 *    modeled at heightDp=591 per that cell's own bookkeeping-device convention) —
 *    the genuine geometric hole Fixup 2 wrongly suppressed and Fixup 3 disclosed.
 *
 * **TA1:** for every cell, `isTabletLandscape(..., embedded = true)` is `false` —
 * the structural `!embedded` lock (F5) holds regardless of geometry, INCLUDING the
 * F5 GAP cells that satisfy BOTH geometric halves of C3 — and
 * [resolveNowPlayingBudget] (`embedded = true`) equals
 * [preRaisedThroneResolveNowPlayingBudget] field-for-field (the pre-Lever oracle
 * has no `embedded` concept at all, so this equality is only possible because
 * `embedded = true` makes Lever A/B inert on the live side too).
 *
 * **TA2 (as written for the Raised Throne):** the embedded Library pane renders
 * byte-identically before and after that rite at every geometry a real two-pane
 * window can present it, including the wide-short corners a naive geometry-only
 * predicate would have pulled into scope — R4's no-touch promise extends to the
 * pane by construction, not by luck.
 *
 * **TA2 — NARROWED BY NAME for the whole pane:** byte-identity holds at every geometry that does
 * NOT reach Tier 3 (INV-WP-3). At a Tier 3 deficit cell the pane is identical to the
 * frozen oracle in every field EXCEPT `artworkFraction`, which is the whole-pane
 * fit (largest art that fits at `SCALE_FLOOR`, raised to the touch floor) instead of
 * the oracle's overflowing 0.55 pin. The assertion body implements exactly that
 * (`expected = if (!oracle.deficitWarning) oracle else oracle.copy(...)`). The
 * Raised Throne's own claim — Lever A/B/C/D/G never reach the pane — is unchanged.
 *
 * **TA3:** preserves F5 (campaign §7, Regent-ruled "Agreed") — the embedded
 * pane's exclusion from tablet-landscape treatment is STRUCTURAL, not geometric.
 */
@RunWith(Parameterized::class)
class NowPlayingBudgetInvRt7EmbeddedByteIdentityTest(
    private val widthDp: Int,
    private val heightDp: Int,
    private val insetDp: Int,
    private val description: String,
) {
    @Test
    fun `embedded pane stays byte-identical to the pre-rite oracle at every geometry outside Tier 3, and identical but artworkFraction at a Tier 3 cell`() {
        val dims = VoxDimensions.from(widthDp = widthDp, heightDp = heightDp)
        val canvasHeightDp = (heightDp - insetDp).toFloat()
        val contentWidthDp = widthDp.toFloat() - 2f * dims.horizontalPadding.value

        assertFalse(
            "$description inset=${insetDp}dp must NOT classify tabletLandscape when embedded=true (F5 structural lock)",
            isTabletLandscape(canvasHeightDp = canvasHeightDp, contentWidthDp = contentWidthDp, dims = dims, embedded = true),
        )

        val live = resolveNowPlayingBudget(
            canvasHeightDp = canvasHeightDp,
            contentWidthDp = contentWidthDp,
            dims = dims,
            text = E1_TEXT,
            embedded = true,
        )
        val oracle = preRaisedThroneResolveNowPlayingBudget(
            canvasHeightDp = canvasHeightDp,
            contentWidthDp = contentWidthDp,
            dims = dims,
            text = E1_TEXT,
            embedded = true,
        )
        // INV-RT-7: the embedded pane takes the same decisions and controls as the frozen tier oracle, and
        // the cover is the clamp (the Tier 3 floor on `embedded` is the touch floor).
        // At a Tier 3 cell the cover is ALSO recomputed here from the oracle's own resolved chrome
        // ([wholePaneFractionFor]), so the figure is pinned twice, independently of the production solver.
        assertBudgetMatches(
            "$description inset=${insetDp}dp — INV-RT-7 violation (embedded pane diverged from the frozen tier oracle)",
            oracle,
            live,
        )
        if (oracle.deficitWarning) {
            assertEquals(
                "$description inset=${insetDp}dp — the Tier 3 pane cover is the whole-pane figure",
                wholePaneFractionFor(canvasHeightDp = canvasHeightDp, contentWidthDp = contentWidthDp, resolved = oracle),
                live.artworkFraction,
                0.0001f,
            )
        }
    }

    companion object {
        @JvmStatic
        @Parameterized.Parameters(name = "{3} inset={2}")
        fun cells(): List<Array<Any>> {
            val swept = listOf(RT_INSET_ZERO_DP, RT_INSET_GESTURE_DP, RT_SYSTEM_INSET_DP_3BUTTON, RT_TABLET_CHROME_GESTURE_DP, RT_TABLET_CHROME_3BUTTON_DP)
            data class Cell(val w: Int, val h: Int, val label: String, val insets: List<Int> = swept)
            val cells = listOf(
                Cell(480, 600, "Embedded band 480x600 [embedded]"),
                Cell(563, 740, "Embedded band 563x740 [embedded]"),
                Cell(720, 900, "Embedded band 720x900 [embedded]"),
                Cell(700, 680, "Near-square corner 700x680 [embedded]"),
                Cell(720, 600, "F5 GAP — Embedded band corner 720x600 [embedded]"),
                Cell(634, 591, "F5 GAP — wide-short pane canvas 634x430 (heightDp=591 bookkeeping) [embedded]"),
            )
            return cells.flatMap { c -> c.insets.map { inset -> arrayOf<Any>(c.w, c.h, inset, c.label) } }
        }
    }
}

/**
 * Regime B — Tier-2 control co-scaling HONESTLY recovers a landscape solve at/above
 * `touchFloorFraction`, without ever hitting the floor-raise path. Distinguishes the
 * "control-scaling worked" branch from the "genuinely deficient, floor-raised" branch
 * (INV-E1c / [NowPlayingBudgetInvE1cDeficitCounterexampleTest],
 * [NowPlayingBudgetTouchFloorSplitScreenTest]) — both can present a small
 * artworkFraction, but only one is a Tier-3 deficit.
 *
 * Logis P2 hand-verified geometry: canvasHeightDp=463, contentWidthDp=1224, XXLarge
 * dims, orientation=Landscape (shortScreen always false on a landscape canvas):
 *  - Tier 1 (controlScale=1.0): chromeAbove=61, chromeBelow=222, pagerBudget=180,
 *    pagerNonArtwork=130, maxArtworkHeight=30 -> 30/1224 ≈ 0.02451 — BELOW
 *    touchFloorFraction (48/1224 ≈ 0.03922). Tier 1 fails.
 *  - Tier 2 steps s=0.95 (fraction ≈0.03105, fails), s=0.90 (fraction ≈0.03758,
 *    fails), s=0.85: playButton=102, scrubber=34, chromeBelow=198, pagerBudget=204,
 *    maxArtworkHeight=54 -> 54/1224 ≈ 0.04412 — at/above the touch floor. Tier 2
 *    succeeds honestly at controlScale=0.85.
 *
 * Current (art gaps 8dp, header strip 53, pagerNonArtwork 122): Tier 1 gives 46/1224 ≈ 0.03758
 * (still below the floor); the first Tier-2 step, s=0.95 (playButton 114), gives 54/1224 ≈ 0.04412
 * and wins. The 0.85 walk above is history.
 *
 * **Rite of the Raised Throne, Gate 1 (retrued):** this exact standalone geometry
 * (1280×463, XXLarge, `embedded = false`) is now `tabletLandscape` — Lever A
 * intercepts BEFORE Tier 1/2 even run and wins outright at `controlScale = 0.60`
 * with Lever-B-trimmed spacers (spacerSm=12, spacerXs=6) and the Lever C margin
 * (8): chromeAbove = 16+28+1+12 = 57, chromeBelow = 6+24+16+6+72+6+16 = 146,
 * pagerBudget = 463-57-146 = 260, pagerNonArtwork = 12+32+4+24+54 = 126,
 * maxArtworkHeight = 260-126-8 = 126 -> 126/1224 ≈ 0.10294 — MORE than the pre-rite Tier-2 figure
 * (0.04412), never less (Lever-A monotonicity). To keep witnessing the ORIGINAL
 * "Tier-2 honestly recovers, not via the deficit raise" scenario this class
 * exists to distinguish (Regime B vs. the Tier-3 floor-raise, INV-E1c /
 * [NowPlayingBudgetInvE1cDeficitCounterexampleTest] /
 * [NowPlayingBudgetTouchFloorSplitScreenTest]), the SAME geometry is now driven
 * with `embedded = true`: F5's structural lock excludes it from `tabletLandscape`
 * regardless of its geometry, so Lever A/B are inert and the untouched Tier-1/2
 * cascade (dims-verbatim spacers) runs exactly as this KDoc originally described.
 */
class NowPlayingBudgetRegimeBTierTwoRecoveryTest {

    @Test
    fun `Tier-2 co-scaling recovers above the touch floor honestly, not via the deficit raise (embedded, Lever AB inert)`() {
        val canvasHeightDp = 450f
        val contentWidthDp = 1224f
        val dims = VoxDimensions.from(widthDp = 1280, heightDp = 450, orientation = VoxOrientation.Landscape)
        assertTrue(isLandscapeShaped(canvasHeightDp, contentWidthDp))
        assertFalse(
            "embedded=true must structurally exclude this cell from tabletLandscape (F5) despite satisfying C3's geometric halves",
            isTabletLandscape(canvasHeightDp = canvasHeightDp, contentWidthDp = contentWidthDp, dims = dims, embedded = true),
        )
        val touchFloorFraction = TOUCH_FLOOR_DP / contentWidthDp

        val resolved = resolveNowPlayingBudget(
            canvasHeightDp = canvasHeightDp,
            contentWidthDp = contentWidthDp,
            dims = dims,
            text = E1_TEXT,
            embedded = true,
        )

        assertFalse(
            "Tier-2 honest recovery must not be flagged as a deficit",
            resolved.deficitWarning,
        )
        assertEquals(75f / 1224f, resolved.artworkFraction, 0.0001f)
        assertTrue(
            "recovered fraction ${resolved.artworkFraction} must strictly clear the touch floor $touchFloorFraction",
            resolved.artworkFraction > touchFloorFraction,
        )
        assertTrue(
            "recovered fraction must not equal the pinned floor (would indicate the deficit path fired instead)",
            resolved.artworkFraction != touchFloorFraction,
        )
        assertTrue(
            "controls must be Tier-2-scaled: playButtonSize ${resolved.playButtonSize} should be below unscaled ${dims.playButtonSize}",
            resolved.playButtonSize.value < dims.playButtonSize.value,
        )
        // Hand figures (canvas 450, measured text, strip 45, embedded so the 20dp margin judges the tiers):
        // Tier 1: below = 10+40+4+16+10+120+10+16 = 226, room = 450-45-226-112 = 67, 67-20 = 47 < 48: fails.
        // Tier 2 first step, controlScale = 0.95: play 114, scrubber 38, below = 10+38+4+16+10+114+10+16 = 218,
        // room = 450-45-218-112 = 75, 75-20 = 55 >= 48: wins, and the cover is the room itself, 75/1224
        // (the margin only judged the tier). (The 463 canvas now passes Tier 1: room 80.)
        assertEquals(114f, resolved.playButtonSize.value, 0.01f)
        assertEquals(
            "embedded=true must resolve spacerXs to dims-verbatim, not the Lever-B trim",
            dims.spacerXs,
            resolved.spacerXs,
        )
    }

    @Test
    fun `same geometry standalone (embedded=false) now recovers via Lever A, strictly more than the pre-rite Tier-2 figure`() {
        val canvasHeightDp = 450f
        val contentWidthDp = 1224f
        val dims = VoxDimensions.from(widthDp = 1280, heightDp = 450, orientation = VoxOrientation.Landscape)
        assertTrue(
            isTabletLandscape(canvasHeightDp = canvasHeightDp, contentWidthDp = contentWidthDp, dims = dims, embedded = false),
        )

        val resolved = resolveNowPlayingBudget(
            canvasHeightDp = canvasHeightDp,
            contentWidthDp = contentWidthDp,
            dims = dims,
            text = E1_TEXT,
        )

        assertFalse("Lever A must not deficit this cell", resolved.deficitWarning)
        // Hand figure: tabletLandscape, chromeAbove 8 (the breathing band), Lever A at 0.60:
        // chromeBelow = 6+24+4+16+6+72+6+16 = 150, art gap + block = 112: room = 450 - 8 - 150 - 112 = 180
        // -> 180/1224 (the 8dp Lever C margin only judges the tier: 172 >= 48).
        assertEquals(180f / 1224f, resolved.artworkFraction, 0.0001f)
        assertTrue(
            "Lever A must recover MORE art than the embedded Tier-2 figure (75/1224)",
            resolved.artworkFraction > 75f / 1224f,
        )
        // Lever A controlScale = 0.60 -> playButtonSize = 120 * 0.60 = 72dp.
        assertEquals(72f, resolved.playButtonSize.value, 0.01f)
    }
}

/**
 * Lever G: the chevron and overflow menu stay in the pane's top corners, over a breathing band up top. Pins [headerStripDp]'s
 * two arms by name and the exact hand-off: on a tabletLandscape cell the live solve recovers
 * precisely the strip's 53dp less the 8dp breathing band over a solve that still reserves the
 * strip; off the predicate the strip is the pre-rite sum verbatim (INV-RT-1).
 */
class NowPlayingBudgetLeverGHeaderStripTest {

    @Test
    fun `header strip is the breathing band on tabletLandscape and the pre-rite sum off it`() {
        assertEquals(8f, LANDSCAPE_TOP_BREATH_DP, 0f)
        assertEquals(LANDSCAPE_TOP_BREATH_DP, headerStripDp(tabletLandscape = true, headerHeightDp = INLINE_HEADER_DP, artGapDp = ART_GAP_DP), 0f)
        // The gap term is a parameter: a 16dp gap gives 8 + 28 + 1 + 16 = 53 (the top inset is HEADER_TOP_INSET_DP,
        // 8dp now; it was 16, which gave 61 and 53 for the two gaps); the live ART_GAP_DP (8) gives
        // 8 + 28 + 1 + 8 = 45.
        assertEquals(8f, HEADER_TOP_INSET_DP, 0f)
        assertEquals(53f, headerStripDp(tabletLandscape = false, headerHeightDp = INLINE_HEADER_DP, artGapDp = 16f), 0f)
        assertEquals(8f, ART_GAP_DP, 0f)
        assertEquals(45f, headerStripDp(tabletLandscape = false, headerHeightDp = INLINE_HEADER_DP, artGapDp = ART_GAP_DP), 0f)
    }

    @Test
    fun `1024x600 tabletLandscape recovers exactly the 45dp strip less the breathing band into the artwork`() {
        // The cell the Regent viewed (VoxTablet, 160dpi, 3-button chrome 161): canvas 439dp.
        val dims = VoxDimensions.from(widthDp = 1024, heightDp = 600, orientation = VoxOrientation.Landscape)
        val canvasHeightDp = 600f - TABLET_CHROME_3BUTTON_DP
        val contentWidthDp = 1024f - 2f * dims.horizontalPadding.value
        assertTrue(isTabletLandscape(canvasHeightDp = canvasHeightDp, contentWidthDp = contentWidthDp, dims = dims, embedded = false))

        val live = resolveNowPlayingBudget(
            canvasHeightDp = canvasHeightDp,
            contentWidthDp = contentWidthDp,
            dims = dims,
            text = E1_TEXT,
        )
        assertFalse("1024x600 must not deficit", live.deficitWarning)
        assertTrue("Lever G cell resolves tabletLandscape", live.tabletLandscape)

        // The same solve with the strip still reserved: re-run the production arithmetic by
        // handing the solver a canvas shorter by the strip's pre-Lever-G cost on a
        // tabletLandscape cell (8 + 28 + 1 + ART_GAP_DP 8 = 45) LESS the breathing
        // band the control solve reserves anyway (it is still tabletLandscape) — so the control
        // reserves 8 + 37 = 45, the full strip, and the difference is the hand-off.
        val strip = HEADER_TOP_INSET_DP + INLINE_HEADER_DP + LUX_UNDERLINE_DP + ART_GAP_DP
        assertEquals(45f, strip, 0f)
        val withStrip = resolveNowPlayingBudget(
            canvasHeightDp = canvasHeightDp - (strip - LANDSCAPE_TOP_BREATH_DP),
            contentWidthDp = contentWidthDp,
            dims = dims,
            text = E1_TEXT,
        )
        assertFalse(withStrip.deficitWarning)
        assertEquals(
            "Lever G hands the artwork exactly the strip's height less the breathing band, nothing more, nothing less",
            (strip - LANDSCAPE_TOP_BREATH_DP) / contentWidthDp,
            live.artworkFraction - withStrip.artworkFraction,
            0.0001f,
        )
        // Controls untouched by Lever G: both solves land on Lever A's 0.60.
        assertEquals(withStrip.playButtonSize.value, live.playButtonSize.value, 0f)
    }
}


// ── The whole pane ────────────────────────

/**
 * The whole-pane derivation, recomputed from a RESOLVED budget's own chrome so the
 * expected value is independent of the production solver: the largest artwork
 * fraction that fits `canvasHeightDp` with the resolved (SCALE_FLOOR) controls and the
 * portrait-class chrome (header strip via [headerStripDp], `SAFETY_MARGIN_DP`), raised
 * to the 48dp touch floor. Mirrors `solveArtworkFraction` field-for-field on a
 * non-tabletLandscape cell; `-1 → touch floor` where even the chrome does not fit.
 */
private fun wholePaneFractionFor(
    canvasHeightDp: Float,
    contentWidthDp: Float,
    resolved: ResolvedBudget,
): Float {
    val chromeAbovePager = headerStripDp(
        tabletLandscape = false,
        headerHeightDp = INLINE_HEADER_DP,
        artGapDp = resolved.artGap.value,
    )
    val chromeBelowPager =
        resolved.spacerXs.value + resolved.scrubberHeight.value + E1_TIMES_ROW_DP_WITH_GAP +
            resolved.spacerXs.value + resolved.playButtonSize.value + resolved.spacerXs.value +
            OUTER_BOTTOM_PAD_DP
    val pagerNonArtwork = resolved.artGap.value + E1_BLOCK_DP
    val room = canvasHeightDp - chromeAbovePager - chromeBelowPager - pagerNonArtwork
    return (room / contentWidthDp).coerceAtLeast(TOUCH_FLOOR_DP / contentWidthDp).coerceAtMost(ARTWORK_CEILING)
}

/**
 * Geometric Canon Amendment VI, "The rule" (the cure), INV-WP-2 (the mirror pin) and INV-E1a-verbatim off `embedded`.
 *
 * The two witnessed cells are the VoxTablet Library pane at `wm size 1024x600` and
 * `1024x640` under gesture chrome (137dp): the budget's own Tier 3 log read
 * `canvas=463.0dp width=394.0dp screenClass=Large` and `canvas=503.0dp width=394.0dp`.
 * Both are portrait-shaped by aspect (394 < 463 × 1.3) and Large, so the pre-rite
 * cascade pinned the art at 0.55 × 394 ≈ 217dp on a canvas with 94dp / 134dp to give.
 *
 * Dims are derived exactly as `TwoPaneHost.PaneScopedDimensions` derives them: the
 * PANE's width (Library split 0.44 of 1024 → 450dp), the host's height, and the
 * WINDOW's orientation (Landscape) — so `shortScreen` is false and the spacers are the
 * Large bucket's 16 / 10, not the short-screen 8 / 6.
 *
 * Canvas = window height − chrome (600 − 137, 640 − 137) because nothing sits between
 * the two-pane host's right-pane Box and `NowPlayingScreen`'s own `BoxWithConstraints`
 * (`TwoPaneHost.kt` ~:354-361 → `MainActivity.kt` ~:6282 → `NowPlayingScreen.kt`
 * ~:1604); that coupling is implicit in production (Scrutator, whole-pane gate close,
 * P2) — if a host-level inset is ever inserted there, these canvas literals go stale.
 */
class NowPlayingBudgetWholePaneTest {

    private val paneWidthDp = 450   // 394 content + 2 × 28 Large horizontalPadding (1024 × 0.44 − 0.5)

    private fun paneDims(canvasHeightDp: Float) =
        VoxDimensions.from(widthDp = paneWidthDp, heightDp = canvasHeightDp.toInt(), orientation = VoxOrientation.Landscape)

    private fun resolveEmbedded(canvasHeightDp: Float, dims: VoxDimensions, contentWidthDp: Float) =
        resolveNowPlayingBudget(
            canvasHeightDp = canvasHeightDp,
            contentWidthDp = contentWidthDp,
            dims = dims,
            text = E1_TEXT,
            embedded = true,
        )

    private fun assertWholePaneCell(label: String, canvasHeightDp: Float) {
        val dims = paneDims(canvasHeightDp)
        val contentWidthDp = paneWidthDp.toFloat() - 2f * dims.horizontalPadding.value
        assertEquals("$label: the witnessed content width", 394f, contentWidthDp, 0f)
        assertEquals("$label: the witnessed bucket", VoxScreenClass.Large, dims.screenClass)
        assertFalse("$label is portrait-shaped by aspect", isLandscapeShaped(canvasHeightDp = canvasHeightDp, contentWidthDp = contentWidthDp))

        val live = resolveEmbedded(canvasHeightDp, dims, contentWidthDp)
        val oracle = preRaisedThroneResolveNowPlayingBudget(
            canvasHeightDp = canvasHeightDp,
            contentWidthDp = contentWidthDp,
            dims = dims,
            text = E1_TEXT,
        )
        // The cell IS a Tier 3 deficit, before and after — the rite does not pretend otherwise.
        assertTrue("$label: pre-rite oracle deficits", oracle.deficitWarning)
        assertTrue("$label: live still reports the deficit", live.deficitWarning)
        assertEquals("$label: the oracle pinned the overflowing 0.55 floor", ARTWORK_FLOOR, oracle.artworkFraction, 0f)

        // Amendment VI, "The rule": the art now FITS — art + chrome ≤ canvas (no margin: the block is measured) — and is exactly the
        // hand-recomputed whole-pane figure, strictly under the old pin and above 48dp.
        val expected = wholePaneFractionFor(canvasHeightDp, contentWidthDp, oracle)
        assertEquals("$label: whole-pane artworkFraction", expected, live.artworkFraction, 0.0001f)
        assertTrue("$label: strictly less art than the overflowing pin", live.artworkFraction < ARTWORK_FLOOR)
        assertTrue("$label: at or above the 48dp touch floor", live.artworkFraction * contentWidthDp >= TOUCH_FLOOR_DP - 0.001f)
        val artHeightDp = live.artworkFraction * contentWidthDp
        val chromeAbove = headerStripDp(tabletLandscape = false, headerHeightDp = INLINE_HEADER_DP, artGapDp = live.artGap.value)
        val chromeBelow = live.spacerXs.value + live.scrubberHeight.value + E1_TIMES_ROW_DP_WITH_GAP +
            live.spacerXs.value + live.playButtonSize.value + live.spacerXs.value + OUTER_BOTTOM_PAD_DP
        val nonArt = live.artGap.value + E1_BLOCK_DP
        assertTrue(
            "$label: whole column ${chromeAbove + chromeBelow + nonArt + artHeightDp}dp must fit canvas ${canvasHeightDp}dp",
            chromeAbove + chromeBelow + nonArt + artHeightDp <= canvasHeightDp + 0.5f,
        )
        // The pre-rite column did NOT fit — this is the clip the Regent saw.
        assertTrue(
            "$label: the oracle's column overflowed the canvas",
            chromeAbove + chromeBelow + nonArt + oracle.artworkFraction * contentWidthDp > canvasHeightDp,
        )
        // Every other field is the Tier 3 output verbatim (controls at SCALE_FLOOR etc.).
        assertEquals("$label: only artworkFraction moved", oracle.copy(artworkFraction = live.artworkFraction), live)
    }

    @Test
    fun `1024x600 Library pane (canvas 463, width 394, Large) resolves to a whole artwork`() =
        assertWholePaneCell("1024x600 pane", 463f)

    @Test
    fun `1024x640 Library pane (canvas 503, width 394, Large) resolves to a whole artwork`() =
        assertWholePaneCell("1024x640 pane", 503f)

    @Test
    fun `1024x600 pane hand figure — exactly 144dp of art at the control floor`() {
        // Large, Landscape (not shortScreen): artGap 8 / spacerXs 10, play 120 → 72 at 0.60,
        // scrubber 40 → 24. chromeAbove = 8+28+1+8 = 45; chromeBelow = 10+24+4+16+10+72+10+16 = 162;
        // gap + block = 8 + 104 = 112; 463 − 45 − 162 − 112 = 144 → 144/394 ≈ 0.3655 (no margin: the
        // block is measured). (The pre-rite pin was 0.55 → 217dp: 73dp of overflow.) Pinned as literals so the
        // derivation helper above is not the only oracle. At 1024×640 (503) the same chain gives 184dp.
        val live = resolveEmbedded(463f, paneDims(463f), 394f)
        assertEquals(ART_GAP_DP, live.artGap.value, 0f)
        assertEquals(10f, live.spacerXs.value, 0f)
        assertEquals(72f, live.playButtonSize.value, 0.001f)
        assertEquals(24f, live.scrubberHeight.value, 0.001f)
        assertEquals(144f / 394f, live.artworkFraction, 0.0001f)
        assertEquals(184f / 394f, resolveEmbedded(503f, paneDims(503f), 394f).artworkFraction, 0.0001f)
    }

    @Test
    fun `the same geometries standalone match the frozen tier oracle and keep the 0_55 pin`() {
        for (canvas in listOf(463f, 503f)) {
            val dims = paneDims(canvas)
            val contentWidthDp = paneWidthDp.toFloat() - 2f * dims.horizontalPadding.value
            val live = resolveNowPlayingBudget(
                canvasHeightDp = canvas,
                contentWidthDp = contentWidthDp,
                dims = dims,
                text = E1_TEXT,
                embedded = false,
            )
            val oracle = preRaisedThroneResolveNowPlayingBudget(
                canvasHeightDp = canvas,
                contentWidthDp = contentWidthDp,
                dims = dims,
                text = E1_TEXT,
            )
            assertTrue("standalone $canvas still deficits (Lever A inert: portrait-shaped)", oracle.deficitWarning)
            assertEquals("standalone $canvas: the room is under the 0.55 pin, which stands (INV-E1a)", ARTWORK_FLOOR, live.artworkFraction, 0f)
            assertBudgetMatches("standalone $canvas: the frozen tier oracle (INV-E1a)", oracle, live)
        }
    }

    @Test
    fun `INV-E1a verbatim — a squat phone portrait deficit cell standalone keeps the width pin`() {
        // Regular phone (400dp) in a 300dp-tall split window: portrait-shaped (400 < 390? no —
        // 400 > 300 × 1.3 = 390, so this is LANDSCAPE-shaped and takes E1's touch floor).
        // Use a taller split instead: 400 × 340 → 400 < 442, portrait-shaped, deficit.
        val dims = VoxDimensions.from(widthDp = 400, heightDp = 340)
        val contentWidthDp = 400f - 2f * dims.horizontalPadding.value
        assertFalse(isLandscapeShaped(canvasHeightDp = 340f, contentWidthDp = contentWidthDp))
        val live = resolveNowPlayingBudget(
            canvasHeightDp = 340f, contentWidthDp = contentWidthDp, dims = dims,
            text = E1_TEXT,
        )
        assertTrue("phone squat portrait deficits", live.deficitWarning)
        assertEquals("phone squat portrait keeps the 0.55 pin (INV-E1a, untouched by the whole-pane)", ARTWORK_FLOOR, live.artworkFraction, 0f)
    }

    @Test
    fun `INV-WP-3 — an embedded pane that fits today is byte-identical (Tier 1, 1280x800)`() {
        // VoxTablet 1280×800 Library pane under gesture chrome: canvas 663; Library split 0.44 of
        // 1280 → 563dp pane, 507 content (the 560×740 preview cell's own geometry, near enough).
        val dims = VoxDimensions.from(widthDp = 563, heightDp = 663, orientation = VoxOrientation.Landscape)
        val contentWidthDp = 563f - 2f * dims.horizontalPadding.value
        val live = resolveEmbedded(663f, dims, contentWidthDp)
        val oracle = preRaisedThroneResolveNowPlayingBudget(
            canvasHeightDp = 663f, contentWidthDp = contentWidthDp, dims = dims,
            text = E1_TEXT,
        )
        assertFalse("1280x800 pane fits without deficit", oracle.deficitWarning)
        assertBudgetMatches("fitting embedded pane matches the frozen tier oracle", oracle, live)
    }

    @Test
    fun `1280x800 pane under 3-BUTTON chrome (canvas 639, width 507, Large) no longer reaches Tier 3 once the art gaps are 8dp`() {
        // Errant P1-A (Fixup 2): the house 1280×800 slate with 3-button navigation
        // (TABLET_CHROME_3BUTTON_DP = 161 → canvas 639) and the Library open is IN the cohort.
        // Hand figures: header strip 45, gap + block 112. Tier 1 (below 226): room 256, less the
        // 20dp margin 236 < the 0.55 pin's 278.85: fails. Tier 2 wins at the first scale whose room less the
        // margin clears 278.85: below(s) = 66 + 160 s, room = 416 - 160 s >= 298.85 -> s <= 0.732, so s = 0.70
        // (below 178, room 304, cover 304/507 = 0.5996): the pane recovers honestly with no deficit.
        val dims = VoxDimensions.from(widthDp = 563, heightDp = 639, orientation = VoxOrientation.Landscape)
        val contentWidthDp = 563f - 2f * dims.horizontalPadding.value
        assertEquals(507f, contentWidthDp, 0f)
        assertEquals(VoxScreenClass.Large, dims.screenClass)
        assertFalse(isLandscapeShaped(canvasHeightDp = 639f, contentWidthDp = contentWidthDp))
        val live = resolveEmbedded(639f, dims, contentWidthDp)
        val oracle = preRaisedThroneResolveNowPlayingBudget(
            canvasHeightDp = 639f, contentWidthDp = contentWidthDp, dims = dims,
            text = E1_TEXT,
        )
        assertFalse("the re-baselined oracle fits the pane without a deficit", oracle.deficitWarning)
        assertFalse("no deficit reported", live.deficitWarning)
        assertTrue("the recovered art clears the 0.55 pin", live.artworkFraction >= ARTWORK_FLOOR)
        assertBudgetMatches("fitting embedded pane matches the frozen tier oracle", oracle, live)
        assertEquals("Tier 2 at controlScale 0.70: play 120 x 0.70", 84f, live.playButtonSize.value, 0.01f)
        assertEquals("the cover is the room, 304dp", 304f / 507f, live.artworkFraction, 0.0001f)
    }
}

// ── The cover fills its room (2026-12-19) ─────────────────────────────────────
// The cover fills its room: ARTWORK_CEILING is the full content width and the two gaps that
// flank the art are the budget's own ART_GAP_DP (8dp), carried on ResolvedBudget as `artGap`.

/**
 * **TA1:** [ART_GAP_DP] is 8dp, [ARTWORK_CEILING] is 1.0, and `artGap` is the same 8dp on every tier and
 * every cohort (Tier 1, Tier 2, Tier 3, Lever A, embedded); the Lever B `spacerXs` trim stands.
 * **TA2:** the art is the largest square the canvas holds between the two 8dp gaps, to the full content
 * width: on phones the cover reaches the content margins, and the whole column still sums to the canvas.
 * **TA3:** the 20dp safety margin and the 48dp-equivalent floor are untouched.
 */
class NowPlayingBudgetCoverFillTest {

    private fun resolve(
        widthDp: Int,
        heightDp: Int,
        insetDp: Int,
        orientation: VoxOrientation = VoxOrientation.Portrait,
        embedded: Boolean = false,
    ): Triple<VoxDimensions, Float, ResolvedBudget> {
        val dims = VoxDimensions.from(widthDp = widthDp, heightDp = heightDp, orientation = orientation)
        val canvas = (heightDp - insetDp).toFloat()
        val contentWidth = widthDp.toFloat() - 2f * dims.horizontalPadding.value
        val resolved = resolveNowPlayingBudget(
            canvasHeightDp = canvas,
            contentWidthDp = contentWidth,
            dims = dims,
            text = E1_TEXT,
            embedded = embedded,
        )
        return Triple(dims, contentWidth, resolved)
    }

    @Test
    fun `artGap is 8dp on every tier and cohort`() {
        val cells = listOf(
            "Tier 1 phone 412x915" to resolve(412, 915, 128),
            "Tier 2 phone 360x640" to resolve(360, 640, 128),
            "Tier 3 phone 340x560" to resolve(340, 560, 128),
            "Lever A tablet landscape 1280x800" to resolve(1280, 800, 0, VoxOrientation.Landscape),
            "embedded Tier 3 1024x600 pane" to resolve(563, 463, 0, VoxOrientation.Landscape, embedded = true),
        )
        for ((label, cell) in cells) {
            assertEquals("$label artGap", ART_GAP_DP, cell.third.artGap.value, 0f)
        }
        assertTrue("the Tier 3 cell really is Tier 3", cells[2].second.third.deficitWarning)
        assertTrue("the Lever A cell really is tabletLandscape", cells[3].second.third.tabletLandscape)
    }

    @Test
    fun `the Lever B spacerXs trim stands and only on tabletLandscape`() {
        val (_, _, land) = resolve(1280, 800, 0, VoxOrientation.Landscape)
        assertTrue(land.tabletLandscape)
        assertEquals(LANDSCAPE_SPACER_XS_DP, land.spacerXs.value, 0f)
        val (phoneDims, _, phone) = resolve(412, 915, 128)
        assertEquals(phoneDims.spacerXs, phone.spacerXs)
    }

    @Test
    fun `phone covers fill the room the measured block leaves, to the full content width`() {
        // Assumed 128dp of system and bottom-bar insets on phones. Hand figures (strip 45, gap + block 112):
        // 412x915: canvas 787, content 356, below 226 -> room 404 -> full width (ceiling-bound).
        // 411x891 and 393x852 are width-bound too; 360x780 is height-bound (room 285 of 312).
        val full = resolve(412, 915, 128)
        assertEquals("412x915 reaches the content margins", 1.0f, full.third.artworkFraction, 0f)
        assertEquals(356f, full.third.artworkFraction * full.second, 0.01f)

        for ((w, h) in listOf(360 to 780, 393 to 852, 411 to 891, 412 to 915)) {
            val (_, cw, r) = resolve(w, h, 128)
            assertFalse("${w}x$h no deficit", r.deficitWarning)
            val art = r.artworkFraction * cw
            val chromeAbove = headerStripDp(tabletLandscape = false, headerHeightDp = INLINE_HEADER_DP, artGapDp = r.artGap.value)
            val chromeBelow = r.spacerXs.value + r.scrubberHeight.value + E1_TIMES_ROW_DP_WITH_GAP +
                r.spacerXs.value + r.playButtonSize.value + r.spacerXs.value + OUTER_BOTTOM_PAD_DP
            val nonArt = r.artGap.value + E1_BLOCK_DP
            val column = chromeAbove + art + nonArt + chromeBelow
            val canvas = (h - 128).toFloat()
            assertTrue("${w}x$h column ${column}dp must fit canvas ${canvas}dp", column <= canvas + 0.01f)
            if (r.artworkFraction < ARTWORK_CEILING) {
                assertEquals("${w}x$h height-bound: the column fills the canvas exactly, no margin", canvas, column, 0.01f)
            }
        }
    }

    @Test
    fun `hand figures at the assumed 128dp of insets`() {
        // These pin the budget arithmetic by hand; the screen's measured layout is witnessed on the device (the Compose rule harness cannot compose it).
        // Regular (hp 24, xs 8, play 110, scrubber 40): below = 24 + 40 + 20 + 110 + 16 = 210.
        //   360x780: cw 312, canvas 652, room 652-45-210-112 = 285 (height-bound).
        //   393x852: cw 345, canvas 724, room 357 > 345: the width stops it (gap opens to 8 + 12).
        // Large (hp 28, xs 10, play 120, scrubber 40): below = 226.
        //   411x891: cw 355, canvas 763, room 380 > 355: width-bound. 412x915: cw 356, room 404: width-bound.
        // Compact (hp 20, xs 6, play 96, scrubber 36, below = 18+36+20+96+16 = 186):
        //   340x720: cw 300, canvas 592, room 249 (height-bound).
        val expect = listOf(
            Triple(360, 780, 285f),
            Triple(393, 852, 345f),
            Triple(411, 891, 355f),
            Triple(412, 915, 356f),
            Triple(340, 720, 249f),
        )
        for ((w, h, dp) in expect) {
            val (_, cw, r) = resolve(w, h, 128)
            assertEquals("${w}x$h cover dp", dp, r.artworkFraction * cw, 0.5f)
        }
    }
}

// ── The measured text and the bottom-anchored column ─────────────────────────────────────
// The 8dp top, the constants split, the measured text and the cover clamp.

/**
 * **TA1:** the constants split (the top inset and the bottom pad, 8 and 16, replacing the 32dp shadow), the
 * measured-text model ([NowPlayingTextHeights]), and the cover clamp [coverFraction] as a pure function with
 * hand figures: height-limited, width-limited, below the floor, the landscape-shaped 48dp floor.
 * **TA2:** the cover takes the room the measured block leaves (no margin); the tiers and the control scale are
 * still decided with [SAFETY_MARGIN_DP]; the cover is never centred (it is the pager's top; the slack opens
 * between the cover and the title).
 * **TA3:** I1, I2 (a minimum, not a fixed gap), I9, I10, I11 at the budget level.
 */
class NowPlayingBudgetFilledFrameTest {

    @Test
    fun `the 32dp shadow is split into an 8dp top inset and a 16dp bottom pad`() {
        assertEquals(8f, HEADER_TOP_INSET_DP, 0f)
        assertEquals(16f, OUTER_BOTTOM_PAD_DP, 0f)
        assertEquals("the pair still models the column's two paddings", 24f, HEADER_TOP_INSET_DP + OUTER_BOTTOM_PAD_DP, 0f)
        assertEquals(HEADER_TOP_INSET_DP, LANDSCAPE_TOP_BREATH_DP, 0f)
    }

    @Test
    fun `measured text arithmetic - the readout is never under 44dp and the block sums the lines`() {
        // Nominal: 8 + 16 + 4 + 16 = 44 = the floor; block = 32 + 4 + 24 + 44 = 104.
        assertEquals(44f, E1_TEXT.readoutDp, 0f)
        assertEquals(104f, E1_TEXT.blockDp, 0f)
        // Short measured lines: the 44dp minimum holds (8 + 12 + 4 + 14 = 38 -> 44).
        assertEquals(44f, NowPlayingTextHeights(30f, 20f, 12f, 14f, 12f).readoutDp, 0f)
        // Tall measured lines (the Trim.None padding): 8 + 20 + 4 + 22 = 54 wins over the minimum.
        val tall = NowPlayingTextHeights(titleDp = 40f, artistDp = 30f, readoutLineDp = 20f, badgeDp = 22f, timesRowDp = 18f)
        assertEquals(54f, tall.readoutDp, 0f)
        assertEquals(40f + 4f + 30f + 54f, tall.blockDp, 0f)
    }

    @Test
    fun `cover clamp, height-limited - the room itself, hand figure`() {
        // room 280 on a 360dp-wide content, floor 0.55 (198dp): 280/360 = 0.77778.
        assertEquals(280f / 360f, coverFraction(roomDp = 280f, floorFraction = ARTWORK_FLOOR, contentWidthDp = 360f), 0.00001f)
    }

    @Test
    fun `cover clamp, width-limited - the full content width, never over`() {
        assertEquals(1.0f, coverFraction(roomDp = 404f, floorFraction = ARTWORK_FLOOR, contentWidthDp = 356f), 0f)
        // Exactly at the width: room = width -> 1.0.
        assertEquals(1.0f, coverFraction(roomDp = 356f, floorFraction = ARTWORK_FLOOR, contentWidthDp = 356f), 0f)
    }

    @Test
    fun `cover clamp, below the floor - the floor, whatever the room`() {
        // floor 0.55 x 360 = 198dp; a 100dp room, a zero room and a negative room all give 0.55.
        for (room in listOf(100f, 0f, -30f)) {
            assertEquals("room $room", ARTWORK_FLOOR, coverFraction(roomDp = room, floorFraction = ARTWORK_FLOOR, contentWidthDp = 360f), 0f)
        }
        // At the floor exactly: unchanged.
        assertEquals(ARTWORK_FLOOR, coverFraction(roomDp = 198f, floorFraction = ARTWORK_FLOOR, contentWidthDp = 360f), 0.00001f)
    }

    @Test
    fun `cover clamp, landscape-shaped - the 48dp touch floor`() {
        val width = 1224f
        val floor = TOUCH_FLOOR_DP / width // 0.039216
        assertEquals(48f / 1224f, floor, 0.00001f)
        assertEquals("room 30 is under 48: the floor", floor, coverFraction(30f, floor, width), 0.00001f)
        assertEquals("room 530: the room, 0.43301", 530f / 1224f, coverFraction(530f, floor, width), 0.00001f)
        assertEquals("room 48: the floor either way", floor, coverFraction(48f, floor, width), 0.00001f)
    }

    @Test
    fun `cover clamp degenerate content width gives the floor under the ceiling`() {
        assertEquals(ARTWORK_FLOOR, coverFraction(roomDp = 200f, floorFraction = ARTWORK_FLOOR, contentWidthDp = 0f), 0f)
    }

    @Test
    fun `a height-limited phone - cover is the room, the column sums to the canvas, and the slack is none`() {
        // 360x780, inset 128: Regular, hp 24, content 312, canvas 652; xs 8, play 110, scrubber 40.
        // strip 8+28+1+8 = 45; below 8+40+4+16+8+110+8+16 = 210; gap + block 112 -> room 285 (< 312).
        val dims = VoxDimensions.from(360, 780)
        val resolved = resolveNowPlayingBudget(652f, 312f, dims, E1_TEXT)
        assertFalse(resolved.deficitWarning)
        assertEquals(285f, resolved.artworkFraction * 312f, 0.01f)
        assertEquals("Tier 1: controls untouched", dims.playButtonSize, resolved.playButtonSize)
        // Height-limited: the cover-to-title gap is exactly the art gap (no slack).
        val pager = 652f - 45f - 210f
        assertEquals(ART_GAP_DP, pager - E1_TEXT.blockDp - resolved.artworkFraction * 312f, 0.01f)
    }

    @Test
    fun `a width-limited phone - 411x891 - the cover stops at the width and the room left opens under it`() {
        // 411x891, inset 128: Large, hp 28, content 355, canvas 763; xs 10, play 120, scrubber 40.
        // strip 45; below 10+40+4+16+10+120+10+16 = 226; room = 763 - 45 - 226 - 112 = 380 > 355 -> 355.
        val dims = VoxDimensions.from(411, 891)
        val resolved = resolveNowPlayingBudget(763f, 355f, dims, E1_TEXT)
        assertFalse(resolved.deficitWarning)
        assertEquals(1.0f, resolved.artworkFraction, 0f)
        // The slack (380 - 355 = 25) opens between cover and title: the gap is 8 + 25 = 33 (I2: a minimum).
        val pager = 763f - 45f - 226f
        assertEquals(ART_GAP_DP + 25f, pager - E1_TEXT.blockDp - 355f, 0.01f)
    }

    @Test
    fun `below the floor - a deficit canvas takes the floor, the cascade shrinks the controls first`() {
        // 340x560, inset 128: Compact, content 300, canvas 432. At SCALE_FLOOR: play 57.6, scrubber 21.6,
        // xs 6: below = 6+21.6+4+16+6+57.6+6+16 = 133.2; room = 432 - 45 - 133.2 - 112 = 141.8 < 165 (0.55 x 300):
        // the room less the 20 margin (121.8) is under the floor at every scale: Tier 3, cover = the floor.
        val dims = VoxDimensions.from(340, 560)
        val resolved = resolveNowPlayingBudget(432f, 300f, dims, E1_TEXT)
        assertTrue(resolved.deficitWarning)
        assertEquals(ARTWORK_FLOOR, resolved.artworkFraction, 0.0001f)
        assertEquals(dims.playButtonSize.value * SCALE_FLOOR, resolved.playButtonSize.value, 0.01f)
    }

    @Test
    fun `the tier decision keeps the 20dp margin while the cover does not take it`() {
        // 360x640 (CompactShort class, inset 128): Regular, content 312, canvas 512, short -> xs 6.
        // Tier 1: below 6+40+4+16+6+110+6+16 = 204, room 512-45-204-112 = 151, less margin 131 < 171.6 (0.55x312): fails.
        // Tier 2 steps down; the first scale whose room less the margin clears 171.6 wins:
        // below(s) = 6+6+6+16+4+16 + 150 s = 54 + 150 s -> room = 512-45-112-54-150 s = 301 - 150 s;
        // 301 - 150 s - 20 >= 171.6 -> s <= 0.7293 -> s = 0.70: room 196, cover = 196/312, NOT 176/312.
        val dims = VoxDimensions.from(360, 640)
        val resolved = resolveNowPlayingBudget(512f, 312f, dims, E1_TEXT)
        assertFalse(resolved.deficitWarning)
        assertEquals("Tier 2 control scale 0.70 (play 110 x 0.70)", 77f, resolved.playButtonSize.value, 0.01f)
        assertEquals("the cover is the whole room, the margin only judged the tier", 196f, resolved.artworkFraction * 312f, 0.05f)
    }

    @Test
    fun `the artist slot is reserved - a bigger measured block shrinks the cover, an empty artist does not change it`() {
        // The slot is part of the measured text, not of the track: the budget has no artist-present input.
        val dims = VoxDimensions.from(360, 780)
        val base = resolveNowPlayingBudget(652f, 312f, dims, E1_TEXT)
        val taller = resolveNowPlayingBudget(652f, 312f, dims, E1_TEXT.copy(artistDp = E1_TEXT.artistDp + 10f))
        assertEquals("10dp more artist line = 10dp less cover", 10f, (base.artworkFraction - taller.artworkFraction) * 312f, 0.01f)
    }

    @Test
    fun `the 8dp top inset is the column's top, off tablet landscape, and the breathing band on it`() {
        assertEquals(45f, headerStripDp(false, INLINE_HEADER_DP, ART_GAP_DP), 0f)
        assertEquals(8f, headerStripDp(true, INLINE_HEADER_DP, ART_GAP_DP), 0f)
        // One more dp of top inset would cost the cover one dp: the strip is in the room arithmetic once.
        val dims = VoxDimensions.from(360, 780)
        val tall = resolveNowPlayingBudget(652f, 312f, dims, E1_TEXT)
        val taller = resolveNowPlayingBudget(651f, 312f, dims, E1_TEXT)
        assertEquals(1f, (tall.artworkFraction - taller.artworkFraction) * 312f, 0.01f)
    }

    // ── The grid (I9, I11, I13): one printout per canvas ──────────────────────────────

    private class GridCell(val w: Int, val h: Int, val inset: Int, val landscape: Boolean = false)

    private val grid = listOf(
        GridCell(340, 720, 128), GridCell(360, 640, 128), GridCell(360, 780, 128), GridCell(393, 852, 128),
        GridCell(411, 891, 128), GridCell(412, 915, 128), GridCell(673, 841, TABLET_CHROME_GESTURE_DP),
        GridCell(800, 1280, TABLET_CHROME_GESTURE_DP),
        GridCell(1280, 800, TABLET_CHROME_GESTURE_DP, landscape = true),
        GridCell(1024, 640, TABLET_CHROME_GESTURE_DP, landscape = true),
    )

    @Test
    fun `grid - cover top, cover to title, badge to seek bar, chevron span - printed and bounded`() {
        val out = StringBuilder()
        out.appendLine("GRID canvas(inset) | cls | cover | lux->cover | cover->title | badge->seek | scrubber h | chev span(live of 48) | tier | cover with timer")
        for (c in grid) {
            val dims = VoxDimensions.from(c.w, c.h, if (c.landscape) VoxOrientation.Landscape else VoxOrientation.Portrait)
            val canvas = (c.h - c.inset).toFloat()
            val cw = c.w - 2f * dims.horizontalPadding.value
            val r = resolveNowPlayingBudget(canvas, cw, dims, E1_TEXT)
            val strip = headerStripDp(r.tabletLandscape, INLINE_HEADER_DP, r.artGap.value)
            val below = r.spacerXs.value + r.scrubberHeight.value + TIMES_ROW_GAP_DP + E1_TEXT.timesRowDp +
                r.spacerXs.value + r.playButtonSize.value + r.spacerXs.value + OUTER_BOTTOM_PAD_DP
            val pager = canvas - strip - below
            val cover = r.artworkFraction * cw
            val luxToCover = if (r.tabletLandscape) LANDSCAPE_TOP_BREATH_DP else r.artGap.value
            val coverToTitle = pager - E1_TEXT.blockDp - cover
            val badgeToSeek = r.spacerXs.value
            val chevSpan = TIMES_ROW_GAP_DP + E1_TEXT.timesRowDp + r.spacerXs.value
            val atFloor = r.deficitWarning
            val timerCover = resolveNowPlayingBudget(canvas, cw, dims, E1_TEXT, sleepTimerActive = true).let { it.artworkFraction * cw }
            assertTrue("${c.w}x${c.h}: the timer row never grows the cover", timerCover <= cover + 0.01f)
            out.appendLine(
                "GRID %dx%d(%d) | %s | %.1f | %.1f | %.1f | %.1f | %.1f | %.1f of 48 | %s | %.1f".format(
                    c.w, c.h, c.inset, dims.screenClass, cover, luxToCover, coverToTitle, badgeToSeek, r.scrubberHeight.value, chevSpan,
                    if (r.deficitWarning) "T3" else if (r.playButtonSize.value < dims.playButtonSize.value) "scaled ${r.playButtonSize.value / dims.playButtonSize.value}" else "full",
                    timerCover,
                ),
            )
            // I9 / I2: the art-to-title gap is a minimum of artGap unless the cover rides its floor in deficit.
            if (!atFloor) {
                assertTrue("${c.w}x${c.h}: cover->title $coverToTitle under the art gap", coverToTitle >= r.artGap.value - 0.01f)
                assertTrue("${c.w}x${c.h}: cover wider than the content", cover <= cw + 0.01f)
            }
            // I11: nothing is cut off - no deficit anywhere on the grid.
            assertFalse("${c.w}x${c.h} must not deficit", r.deficitWarning)
        }
        println(out)
    }
}


/**
 * **TA1:** the sleep-timer countdown row ([sleepTimerRowDp]) is part of the chrome below the pager while it shows, and
 * an embedded pane has no header row of its own.
 * **TA2:** with the timer active the cover is smaller by exactly the row's height on a height-limited canvas, and
 * unchanged on a width-limited canvas that has the slack; an embedded pane's cover gains the 28dp header.
 * **TA3:** hand figures below.
 */
class NowPlayingBudgetSleepTimerEmbeddedTest {

    @Test
    fun `the timer row is one label line between two spacerXs, never under the 48dp touch floor`() {
        assertEquals(48f, sleepTimerRowDp(16f, 8f), 0f)       // 16 + 16 = 32 -> 48
        assertEquals(48f, sleepTimerRowDp(16f, 10f), 0f)      // 36 -> 48
        assertEquals(52f, sleepTimerRowDp(32f, 10f), 0f)      // 32 + 20 = 52
    }

    @Test
    fun `height-limited 360x780 - the timer row takes exactly its height off the cover`() {
        // Regular: xs 8, label line 16 -> row max(48, 32) = 48. Room 285 without the timer (hand figure), 237 with it.
        val dims = VoxDimensions.from(360, 780)
        val row = sleepTimerRowDp(E1_TEXT.readoutLineDp, dims.spacerXs.value)
        assertEquals(48f, row, 0f)
        val without = resolveNowPlayingBudget(652f, 312f, dims, E1_TEXT)
        val with = resolveNowPlayingBudget(652f, 312f, dims, E1_TEXT, sleepTimerActive = true)
        assertEquals(285f, without.artworkFraction * 312f, 0.01f)
        assertEquals(237f, with.artworkFraction * 312f, 0.01f)
        assertEquals(row, (without.artworkFraction - with.artworkFraction) * 312f, 0.01f)
    }

    @Test
    fun `the timer only shrinks the cover - tier and controls are identical with and without it`() {
        // 360x640 under gesture navigation: canvas 592, content 312, Regular short (xs 6). Tier 1 holds either way.
        val dims = VoxDimensions.from(360, 640)
        val without = resolveNowPlayingBudget(592f, 312f, dims, E1_TEXT)
        val with = resolveNowPlayingBudget(592f, 312f, dims, E1_TEXT, sleepTimerActive = true)
        assertEquals(231f, without.artworkFraction * 312f, 0.01f)
        assertEquals("the cover gives up the row, below the floor while the timer runs", 231f - 48f, with.artworkFraction * 312f, 0.01f)
        assertEquals(without.playButtonSize, with.playButtonSize)
        assertEquals(without.scrubberHeight, with.scrubberHeight)
        assertEquals(without.spacerXs, with.spacerXs)
        assertEquals(without.artGap, with.artGap)
        assertEquals(without.deficitWarning, with.deficitWarning)
        assertEquals(without.tabletLandscape, with.tabletLandscape)
        assertFalse("Tier 1 still holds", with.deficitWarning)
        assertEquals("controls untouched", dims.playButtonSize, with.playButtonSize)
    }

    @Test
    fun `width-limited 412x915 - the cover stays the full width when the slack takes the row`() {
        // Large, hp 28, content 356, canvas 787: strip 45, below 226, block gap 112 -> room 404 (48 over the width).
        val dims = VoxDimensions.from(412, 915)
        val without = resolveNowPlayingBudget(787f, 356f, dims, E1_TEXT)
        val with = resolveNowPlayingBudget(787f, 356f, dims, E1_TEXT, sleepTimerActive = true)
        assertEquals(1.0f, without.artworkFraction, 0f)
        assertEquals(1.0f, with.artworkFraction, 0f)
    }

    @Test
    fun `an embedded pane passes no header row - its cover gains the 28dp`() {
        // 360x780 Regular, canvas 600, content 312: strip with the header 45 -> room 233; with none 17 -> room 261.
        val dims = VoxDimensions.from(360, 780)
        val withHeader = resolveNowPlayingBudget(600f, 312f, dims, E1_TEXT, embedded = true)
        val noHeader = resolveNowPlayingBudget(600f, 312f, dims, E1_TEXT, headerHeightDp = 0f, embedded = true)
        assertEquals(233f, withHeader.artworkFraction * 312f, 0.01f)
        assertEquals(261f, noHeader.artworkFraction * 312f, 0.01f)
        assertEquals(INLINE_HEADER_DP, (noHeader.artworkFraction - withHeader.artworkFraction) * 312f, 0.01f)
    }
}
