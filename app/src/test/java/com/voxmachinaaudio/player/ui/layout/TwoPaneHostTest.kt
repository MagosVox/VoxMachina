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

package com.voxmachinaaudio.player.ui.layout

import androidx.compose.ui.unit.dp
import com.voxmachinaaudio.player.ui.util.VoxDimensions
import com.voxmachinaaudio.player.ui.util.VoxOrientation
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Unit tests for [decideTwoPane] and the [TwoPaneSpec] table (Twin Naves Gate 2, F3/F4).
 *
 * Covers the falsifying constructions §10 mandates for this gate, PLUS the
 * Warmaster clamp-to-floors ruling (Gate 2 fixup, P1):
 *  - Both-fit → [TwoPaneDecision.TwoPane] at the fraction, unclamped.
 *  - Fraction-deficient-but-floors-fit → [TwoPaneDecision.TwoPane] with the
 *    deficient pane clamped to its floor (NOT a collapse — the fraction
 *    yields to the floors).
 *  - Floor-forced collapse: only when the window cannot hold both floors
 *    plus the divider does the host fall back to [TwoPaneDecision.SinglePane].
 *    With the current 360dp/320dp floors, that boundary is a uniform 681dp
 *    across every named spec — the floors, not the fraction, decide it.
 *  - Steady-state guard: a full-width XLarge/XXLarge window with a sane spec
 *    must ALWAYS resolve [TwoPaneDecision.TwoPane] (INV-2c: "the collapse path
 *    never fires as steady-state on a full-width XLarge/XXLarge window").
 *  - Boundary at exactly the minimum widths / at the 681dp floor-sum boundary.
 *  - INV-2b: a pane of width W provides identical [VoxDimensions] to a device
 *    of width W (this test file verifies the decision layer; the shared
 *    producer function itself is [VoxDimensions.from], already covered by
 *    `VoxDimensionsTest`).
 *  - INV-2e: every named spec resolves TwoPane at both 840dp and 1280dp.
 *  - Spec table sanity for [TwoPaneSpecs].
 */
class TwoPaneHostTest {

    // ── A "sane spec" for the steady-state guard — deliberately generic,
    // NOT one of the four named per-screen specs. ─────────────────────────
    private val saneSpec = TwoPaneSpec(splitFraction = 0.5f, minLeftPaneDp = 360.dp, minRightPaneDp = 320.dp)

    // ── Floor-forced collapse (only when floors+divider cannot fit) ────────

    @Test
    fun `collapses to SinglePane when the window cannot fit both floors plus the divider`() {
        // width 680 < 360+320+1=681 floor-sum boundary — cannot fit both
        // floors regardless of fraction.
        val spec = TwoPaneSpec(splitFraction = 0.5f, minLeftPaneDp = 360.dp, minRightPaneDp = 320.dp)
        val decision = decideTwoPane(windowWidthDp = 680, spec = spec)
        assertEquals(TwoPaneDecision.SinglePane, decision)
    }

    @Test
    fun `floor-forced SinglePane band — 600dp collapses for every named spec (ratified exception)`() {
        // 600dp is below the uniform 681dp floor-sum boundary for all four
        // named specs (they all share the 360dp/320dp floors) — this is the
        // one width band where the collapse is unavoidable necessity, not a
        // fraction artifact.
        listOf(TwoPaneSpecs.Library, TwoPaneSpecs.Playlists, TwoPaneSpecs.Dsp, TwoPaneSpecs.Settings, TwoPaneSpecs.EnrichmentReview).forEach { spec ->
            val decision = decideTwoPane(windowWidthDp = 600, spec = spec)
            assertEquals("spec=$spec", TwoPaneDecision.SinglePane, decision)
        }
    }

    // ── Both-fit → TwoPane, unclamped ───────────────────────────────────────

    @Test
    fun `resolves TwoPane when both panes clear their minimums`() {
        val decision = decideTwoPane(windowWidthDp = 1280, spec = TwoPaneSpecs.Library)
        assertEquals(TwoPaneDecision.TwoPane(0.56f), decision)
    }

    // ── Clamp-to-floors (Warmaster ruling, Gate 2 fixup P1) ─────────────────

    @Test
    fun `Dsp spec resolves TwoPane unclamped at the 840dp XXLarge floor (post Gate-5 INV-5d retune)`() {
        // Post-retune (Regent-ratified 2026-07-12, Twin Naves Gate 5 INV-5d):
        // Dsp's splitFraction is now 0.50, not the Gate-2 0.42 placeholder.
        // fraction-derived left = 840 * 0.50 - 0.5 = 419.5dp >= 360dp minLeft,
        // and fraction-derived right = 419.5dp >= 320dp minRight — both panes
        // clear their floors at 0.50, so this no longer clamps at 840dp. This
        // REPLACES the pre-retune "Dsp clamps left at 840dp" expectation; the
        // clamp-to-floors PATH itself is still covered by the custom-spec
        // test above ("a right-deficient fraction also clamps...").
        val decision = decideTwoPane(windowWidthDp = 840, spec = TwoPaneSpecs.Dsp)
        assertEquals(TwoPaneDecision.TwoPane(0.50f), decision)
    }

    @Test
    fun `a right-deficient fraction also clamps (not collapses) when floors fit`() {
        // width 700, fraction 0.9 -> fraction-derived right = 700*0.1-0.5 =
        // 69.5dp < 320dp minRight, but 700 >= 681 floor-sum boundary.
        val spec = TwoPaneSpec(splitFraction = 0.9f, minLeftPaneDp = 360.dp, minRightPaneDp = 320.dp)
        val decision = decideTwoPane(windowWidthDp = 700, spec = spec)
        assertEquals(TwoPaneDecision.TwoPane(0.9f, ClampedPane.Right), decision)
    }

    @Test
    fun `Dsp spec resolves TwoPane at the 1280dp flagship canvas, unclamped`() {
        val decision = decideTwoPane(windowWidthDp = 1280, spec = TwoPaneSpecs.Dsp)
        assertEquals(TwoPaneDecision.TwoPane(0.50f), decision)
    }

    // ── Steady-state guard (INV-2c) ─────────────────────────────────────────

    @Test
    fun `steady-state guard — full-width XXLarge window (1280dp) with a sane spec always resolves TwoPane`() {
        val decision = decideTwoPane(windowWidthDp = 1280, spec = saneSpec)
        assertTrue(decision is TwoPaneDecision.TwoPane)
    }

    @Test
    fun `steady-state guard — full-width XXLarge floor window (840dp) with a sane spec always resolves TwoPane`() {
        val decision = decideTwoPane(windowWidthDp = 840, spec = saneSpec)
        assertTrue(decision is TwoPaneDecision.TwoPane)
    }

    // ── INV-2e — every named spec resolves TwoPane at 840dp AND 1280dp ──────

    @Test
    fun `INV-2e — every named TwoPaneSpec resolves TwoPane at 840dp and 1280dp`() {
        // Gate 7 fixup (Juris P1): CodexToc enrolled alongside the four Gate 2 specs.
        // At 840dp: fraction-derived left = 840*0.30-0.5 = 251.5dp < 260dp minLeftPaneDp
        // — clamped-left TwoPane (floors still fit: 840 >= 260+360+1=621). At 1280dp:
        // fraction-derived left = 1280*0.30-0.5 = 383.5dp >= 260dp AND fraction-derived
        // right = 1280*0.70-0.5 = 895.5dp >= 360dp — unclamped TwoPane. Both resolve
        // TwoPaneDecision.TwoPane, matching every other named spec's INV-2e coverage.
        listOf(TwoPaneSpecs.Library, TwoPaneSpecs.Playlists, TwoPaneSpecs.Dsp, TwoPaneSpecs.Settings, TwoPaneSpecs.CodexToc, TwoPaneSpecs.EnrichmentReview).forEach { spec ->
            val at840 = decideTwoPane(windowWidthDp = 840, spec = spec)
            assertTrue("spec=$spec width=840 got $at840", at840 is TwoPaneDecision.TwoPane)

            val at1280 = decideTwoPane(windowWidthDp = 1280, spec = spec)
            assertTrue("spec=$spec width=1280 got $at1280", at1280 is TwoPaneDecision.TwoPane)
        }
    }

    @Test
    fun `CodexToc collapses to SinglePane at 610dp — the Item-1 narrow-landscape fallback trigger threshold`() {
        // CodexToc's floor-sum is minLeftPaneDp (260dp) + minRightPaneDp (360dp) +
        // divider (1dp) = 621dp — below that, neither floor fits alongside the other,
        // so decideTwoPane collapses to SinglePane. 610dp is comfortably below that
        // boundary. This is the exact condition CodexScreen/HeretikaScreen's Gate 7
        // fixup (Juris P1) pre-decide gate checks for: when this fires in landscape,
        // both screens render their portrait composition (full entry stream) instead
        // of entering TwoPaneHost, so the codex is never stranded behind the TOC pane.
        val decision = decideTwoPane(windowWidthDp = 610, spec = TwoPaneSpecs.CodexToc)
        assertEquals(TwoPaneDecision.SinglePane, decision)
    }

    // ── Boundary — the uniform 681dp floor-sum boundary ─────────────────────

    @Test
    fun `boundary — 681dp (exactly minLeft+minRight+divider) resolves TwoPane`() {
        val spec = TwoPaneSpec(splitFraction = 0.5f, minLeftPaneDp = 360.dp, minRightPaneDp = 320.dp)
        val decision = decideTwoPane(windowWidthDp = 681, spec = spec)
        assertTrue("expected TwoPane at the 681dp floor-sum boundary, got $decision", decision is TwoPaneDecision.TwoPane)
    }

    @Test
    fun `boundary — 680dp (one dp below the floor-sum) resolves SinglePane`() {
        val spec = TwoPaneSpec(splitFraction = 0.5f, minLeftPaneDp = 360.dp, minRightPaneDp = 320.dp)
        val decision = decideTwoPane(windowWidthDp = 680, spec = spec)
        assertEquals(TwoPaneDecision.SinglePane, decision)
    }

    @Test
    fun `boundary — left pane exactly at its minimum resolves TwoPane unclamped`() {
        // width=721, fraction=0.5f are both exactly representable in Float,
        // so leftDp = 721 * 0.5 - 0.5 = 360.0 EXACTLY — no reverse-solved
        // fraction / rounding-epsilon risk. rightDp is symmetric (360.0),
        // comfortably clear of minRightPaneDp — no clamp fires.
        val spec = TwoPaneSpec(splitFraction = 0.5f, minLeftPaneDp = 360.dp, minRightPaneDp = 320.dp)
        val decision = decideTwoPane(windowWidthDp = 721, spec = spec)
        assertEquals(TwoPaneDecision.TwoPane(0.5f), decision)
    }

    // ── INV-2b — pane/device VoxDimensions equivalence ──────────────────────
    //
    // The host derives pane dimensions via VoxDimensions.from(paneWidthDp,
    // paneHeightDp, orientation) — the SAME producer function a device-root
    // call site uses. There is no separate "pane derivation" code path to
    // diverge from the device path; this test documents and locks that
    // invariant at the producer-function level (Errant finding 2: this
    // verifies the PROVIDER only — INV-2d/LocalConfigurationFrameGateTest
    // covers consumers separately).

    @Test
    fun `INV-2b — a pane of width W provides identical VoxDimensions to a device of width W`() {
        val paneWidthDp = 560
        val paneHeightDp = 800
        val paneDims = VoxDimensions.from(paneWidthDp, paneHeightDp, VoxOrientation.Landscape)
        val deviceDims = VoxDimensions.from(widthDp = paneWidthDp, heightDp = paneHeightDp, orientation = VoxOrientation.Landscape)
        assertEquals(deviceDims, paneDims)
    }

    // ── Spec table sanity ────────────────────────────────────────────────────

    @Test
    fun `every named TwoPaneSpec has a fraction strictly between 0 and 1`() {
        listOf(TwoPaneSpecs.Library, TwoPaneSpecs.Playlists, TwoPaneSpecs.Dsp, TwoPaneSpecs.Settings, TwoPaneSpecs.EnrichmentReview).forEach { spec ->
            assertTrue("splitFraction ${spec.splitFraction} out of (0,1)", spec.splitFraction > 0f && spec.splitFraction < 1f)
        }
    }

    @Test
    fun `every named TwoPaneSpec has positive pane minimums`() {
        listOf(TwoPaneSpecs.Library, TwoPaneSpecs.Playlists, TwoPaneSpecs.Dsp, TwoPaneSpecs.Settings, TwoPaneSpecs.EnrichmentReview).forEach { spec ->
            assertTrue(spec.minLeftPaneDp.value > 0f)
            assertTrue(spec.minRightPaneDp.value > 0f)
            assertTrue(spec.maxPaneWidthEnvelopeDp.value > 0f)
        }
    }

    // ── Determinism (double-decision seam) ──────────────────────────────────
    //
    // decideTwoPane is a pure function of (windowWidthDp, spec) — trivially
    // deterministic — but the Gate 3 rotation/resize LaunchedEffect re-derives
    // it on every isTwoPane-keyed recomposition (the "double-decision seam"),
    // so same-input-same-output is worth locking explicitly rather than only
    // implicitly via the assertEquals(expected, decideTwoPane(...)) calls above.

    @Test
    fun `decideTwoPane is deterministic — same inputs called twice yield equal results`() {
        val first = decideTwoPane(windowWidthDp = 840, spec = TwoPaneSpecs.Playlists)
        val second = decideTwoPane(windowWidthDp = 840, spec = TwoPaneSpecs.Playlists)
        assertEquals(first, second)
    }

    @Test
    fun `named split fractions match campaign R6-§7a`() {
        assertEquals(0.56f, TwoPaneSpecs.Library.splitFraction)
        assertEquals(0.50f, TwoPaneSpecs.Playlists.splitFraction)
        assertEquals(0.50f, TwoPaneSpecs.Dsp.splitFraction)
        assertEquals(0.50f, TwoPaneSpecs.Settings.splitFraction)
        assertEquals(0.50f, TwoPaneSpecs.EnrichmentReview.splitFraction)
    }

    // ── Rite of the Paired Nave — EnrichmentReview spec ─────────────────────

    @Test
    fun `EnrichmentReview resolves TwoPane on flagship + XXLarge-floor canvases, collapses below the floor-sum`() {
        // Shares the 360/320 floors, so it tracks the other 0.50 specs exactly:
        // TwoPane at 1280dp and 840dp, floor-forced SinglePane at 600dp.
        assertEquals(TwoPaneDecision.TwoPane(0.50f), decideTwoPane(windowWidthDp = 1280, spec = TwoPaneSpecs.EnrichmentReview))
        assertTrue(decideTwoPane(windowWidthDp = 840, spec = TwoPaneSpecs.EnrichmentReview) is TwoPaneDecision.TwoPane)
        assertEquals(TwoPaneDecision.SinglePane, decideTwoPane(windowWidthDp = 600, spec = TwoPaneSpecs.EnrichmentReview))
    }

    @Test
    fun `TwoPaneSpec rejects a splitFraction at or beyond the (0,1) bounds`() {
        try {
            TwoPaneSpec(splitFraction = 0f, minLeftPaneDp = 360.dp, minRightPaneDp = 320.dp)
            org.junit.Assert.fail("expected IllegalArgumentException for splitFraction=0f")
        } catch (expected: IllegalArgumentException) {
            // expected
        }
        try {
            TwoPaneSpec(splitFraction = 1f, minLeftPaneDp = 360.dp, minRightPaneDp = 320.dp)
            org.junit.Assert.fail("expected IllegalArgumentException for splitFraction=1f")
        } catch (expected: IllegalArgumentException) {
            // expected
        }
    }
}
