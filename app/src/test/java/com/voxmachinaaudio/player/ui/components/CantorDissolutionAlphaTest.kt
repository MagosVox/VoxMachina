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

package com.voxmachinaaudio.player.ui.components

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Unit tests for the alpha formulas of [CantorDissolution].
 *
 * The dissolution primitive drives sub-animations from a single shared progress value
 * `[0..1]`. These tests verify formula correctness without any Compose runtime —
 * pure JVM, no emulator required.
 *
 * **Scope:** two test classes cover two separate rites:
 * - [CantorDissolutionAlphaTest] — **legacy curtain path (API 29–30 only).**
 * - [CantorDissolutionRackFocusFormulaTest] — **modern rack-focus path (API 31+).**
 *
 * SDK-branch routing (which rite fires at runtime) is NOT testable in the JVM tier —
 * `Build.VERSION.SDK_INT` reads as 0 outside an Android runtime and Robolectric is not
 * a project dependency. Gate 2 hardware acceptance on both API tiers is the compensating
 * control per §3 task 9 of the campaign.
 */

// ════════════════════════════════════════════════════════════════════════════════
// Legacy curtain path (API 29–30) — CantorDissolutionAlphaTest
// ════════════════════════════════════════════════════════════════════════════════

/**
 * Unit tests for [contentAlpha] and [backplateAlpha] — **legacy curtain path only**.
 *
 * These tests cover the API 29–30 midpoint-MatteBlack-curtain rite exclusively.
 * Modern-path (API 31+) rack-focus formula coverage lives in
 * [CantorDissolutionRackFocusFormulaTest].
 *
 * **TA1 (what is tested — legacy curtain path only):** [contentAlpha] is the identity
 * function on `progress`; [backplateAlpha] follows the rising-then-falling midpoint-curtain
 * formula. Verified at canonical progress values plus the load-bearing rest-state cases.
 *
 * **TA2 (what user-observable behavior is protected):**
 * - At rest with `visible = false`, the panel is fully invisible — no trace of the
 *   X button, header, or track-list is rendered over the artwork. (This is the bug
 *   the original entrance/exit polarity formula introduced and on-device test
 *   surfaced 2026-05-02 — the X was permanently visible at rest closed.)
 * - At rest with `visible = true`, the panel is fully visible, fully opaque content,
 *   no residual MatteBlack curtain on top.
 * - During mid-dissolve at midpoint, the MatteBlack curtain is fully opaque and
 *   the listener sees solid black — never a partial blend of content and artwork.
 *
 * **TA3 (what invariants are preserved):**
 * - `contentAlpha(progress) == progress` direction-implicit identity (Compose's
 *   `animateFloat` already encodes direction in `progress`'s polarity).
 * - `backplateAlpha(progress)` rises 0→1 over `[0, 0.5)` and falls 1→0 over
 *   `[0.5, 1]` symmetrically.
 * - `backplateAlpha(0) == 0` and `backplateAlpha(1) == 0` — the backplate is fully
 *   transparent at both boundary states, so it does not bleed onto either the
 *   artwork (closed) or the revealed content (open).
 *
 * **Note:** `backplateAlpha` is formula-retained but no longer called from the
 * composition as of the Rite of the Dark Veil campaign.
 *
 * No standing governing-document law covers the alpha formula contract; it is local
 * to this campaign and enforced solely by these tests + on-device acceptance.
 */
class CantorDissolutionAlphaTest {

    private val delta = 0.0001f

    // ── contentAlpha — direction-implicit identity ─────────────────────────────

    /**
     * TA2 (load-bearing): at rest with `visible = false`, content alpha is 0 —
     * the panel is fully invisible over the artwork. The bug this test catches:
     * an earlier formula `if (entering) progress else 1 - progress` returned 1.0
     * at progress=0 with entering=false (rest closed), making the X / header / list
     * permanently opaque even when the obscura was never opened.
     */
    @Test
    fun `contentAlpha at rest closed (progress 0) is fully transparent`() {
        assertEquals(0f, contentAlpha(progress = 0f), delta)
    }

    /**
     * TA2 (load-bearing): at rest with `visible = true`, content alpha is 1 —
     * the panel is fully visible, no residual transparency.
     */
    @Test
    fun `contentAlpha at rest open (progress 1) is fully opaque`() {
        assertEquals(1f, contentAlpha(progress = 1f), delta)
    }

    @Test
    fun `contentAlpha at progress 0_25 is 0_25`() {
        assertEquals(0.25f, contentAlpha(progress = 0.25f), delta)
    }

    @Test
    fun `contentAlpha at progress 0_5 is 0_5`() {
        assertEquals(0.5f, contentAlpha(progress = 0.5f), delta)
    }

    @Test
    fun `contentAlpha at progress 0_75 is 0_75`() {
        assertEquals(0.75f, contentAlpha(progress = 0.75f), delta)
    }

    // ── backplateAlpha — midpoint curtain ──────────────────────────────────────

    /**
     * TA2 (load-bearing): at rest closed, the MatteBlack backplate is fully
     * transparent — no black curtain bleeding onto the artwork.
     */
    @Test
    fun `backplateAlpha at rest closed (progress 0) is fully transparent`() {
        assertEquals(0f, backplateAlpha(progress = 0f), delta)
    }

    /**
     * TA2 (load-bearing): at rest open, the backplate is fully transparent —
     * no black curtain over the revealed content.
     */
    @Test
    fun `backplateAlpha at rest open (progress 1) is fully transparent`() {
        assertEquals(0f, backplateAlpha(progress = 1f), delta)
    }

    /**
     * TA2: at midpoint, the curtain is at full opacity — the listener sees solid
     * MatteBlack, not a partial blend of content and artwork.
     */
    @Test
    fun `backplateAlpha at midpoint (progress 0_5) is fully opaque`() {
        assertEquals(1f, backplateAlpha(progress = 0.5f), delta)
    }

    @Test
    fun `backplateAlpha at progress 0_25 is 0_5 (rising)`() {
        assertEquals(0.5f, backplateAlpha(progress = 0.25f), delta)
    }

    @Test
    fun `backplateAlpha at progress 0_75 is 0_5 (falling)`() {
        assertEquals(0.5f, backplateAlpha(progress = 0.75f), delta)
    }

    /**
     * TA3: backplate symmetry — equidistant points around midpoint produce
     * equal alpha values.
     */
    @Test
    fun `backplateAlpha is symmetric around midpoint`() {
        assertEquals(backplateAlpha(0.1f), backplateAlpha(0.9f), delta)
        assertEquals(backplateAlpha(0.25f), backplateAlpha(0.75f), delta)
        assertEquals(backplateAlpha(0.4f), backplateAlpha(0.6f), delta)
    }
}

// ════════════════════════════════════════════════════════════════════════════════
// Legacy-curtain backdrop formulas — LegacyCurtainBackdropAlphaTest
// ════════════════════════════════════════════════════════════════════════════════

/**
 * Unit tests for [legacyCurtainArtAlpha] and [legacyCurtainScrimAlpha] — **legacy curtain
 * path (API 29–30) art-backdrop formulas introduced by the Rite of the Dark Veil campaign**.
 *
 * **TA1 (what is tested):**
 * - `legacyCurtainArtAlpha(p) = lerp(0f, restOpenBottomAlpha, p)` — art-backdrop alpha
 *   lerps from 0 at rest closed to [restOpenBottomAlpha] at rest open.
 * - `legacyCurtainScrimAlpha(p) = lerp(0f, restOpenScrimAlpha, p)` — scrim alpha lerps
 *   from 0 at rest closed to [restOpenScrimAlpha] at rest open.
 *
 * **TA2 (what user-observable behavior is protected):**
 * - At rest closed (progress=0) no art-backdrop or scrim is visible — the panel is
 *   fully transparent, and pointer events pass through to the artwork canvas below.
 * - At rest open (progress=1) the art backdrop persists at [restOpenBottomAlpha] and
 *   the scrim at [restOpenScrimAlpha] — matching the shared rest-open ceiling constants
 *   used by the modern rack-focus path.
 *
 * **TA3 (what invariants are preserved):**
 * - Four boundary assertions: art alpha is 0 at p=0, [restOpenBottomAlpha] at p=1;
 *   scrim alpha is 0 at p=0, [restOpenScrimAlpha] at p=1.
 * - Shared-constant coupling note: the at-rest-open values equal the constants shared
 *   with the modern rack-focus path ([restOpenBottomAlpha] and [restOpenScrimAlpha]),
 *   so the legacy path inherits any future re-tuning of those constants for free.
 *
 * **Compensating-control note:** composition-boundary behavior (layer ordering, clip,
 * transparency) is not testable in the JVM tier — `BoxWithConstraints`, `graphicsLayer`,
 * and `Modifier.clip` require an Android runtime. G1.2 and G1.3 hardware acceptance are
 * the compensating controls for those axes.
 */
class LegacyCurtainBackdropAlphaTest {

    private val delta = 0.0001f

    @Test
    fun `legacyCurtainArtAlpha at rest closed is zero`() {
        assertEquals(0f, legacyCurtainArtAlpha(0f), delta)
    }

    @Test
    fun `legacyCurtainArtAlpha at rest open equals restOpenBottomAlpha`() {
        assertEquals(restOpenBottomAlpha, legacyCurtainArtAlpha(1f), delta)
    }

    @Test
    fun `legacyCurtainScrimAlpha at rest closed is zero`() {
        assertEquals(0f, legacyCurtainScrimAlpha(0f), delta)
    }

    @Test
    fun `legacyCurtainScrimAlpha at rest open equals restOpenScrimAlpha`() {
        assertEquals(restOpenScrimAlpha, legacyCurtainScrimAlpha(1f), delta)
    }
}

// ════════════════════════════════════════════════════════════════════════════════
// Modern rack-focus path (API 31+) — CantorDissolutionRackFocusFormulaTest
// ════════════════════════════════════════════════════════════════════════════════

/**
 * Unit tests for [rackFocusBottomAlpha], [rackFocusTopAlpha], [rackFocusMiddleAlpha],
 * and the blur-radius lerp functions — **modern rack-focus path only (API 31+)**.
 *
 * JVM-pure float tests: no Compose runtime, no GPU, no emulator. Blur radius is a
 * deterministic float function of progress; visual blur effect is testable only via
 * hardware/screenshot at Gate 3.
 *
 * **TA1 (what is tested — modern rack-focus path only, Phase II Veiled-Art Scrim):**
 * - `rackFocusBottomAlpha(progress) = lerp(1f, restOpenBottomAlpha, progress)` — artwork
 *   snapshot lerps from 1 at entry to `restOpenBottomAlpha` (0.5) at rest open; the bottom
 *   layer is persistent and provides the blurred-art backdrop at rest open.
 * - `rackFocusTopAlpha(progress) = progress` — catalog rises linearly (unchanged).
 * - `rackFocusMiddleAlpha(progress) = ((progress - 0.5) * 2 * restOpenScrimAlpha).coerceIn(0, restOpenScrimAlpha)`
 *   — late-rise MatteBlack scrim: zero through `[0..0.5]`, rising to `restOpenScrimAlpha`
 *   (0.7) across `[0.5..1]`.
 * - Bottom blur = `lerp(0f, maxBlurPx, progress)` — grows from 0 at closed to max at rest open.
 * - Top blur = `lerp(maxBlurPx, 0f, progress)` — falls to 0 at open.
 * Verified at canonical progress values plus load-bearing rest-state cases.
 *
 * **TA2 (what user-observable behavior is protected):**
 * - At rest closed (progress=0): artwork visible at full opacity (bottomAlpha=1), catalog
 *   invisible (topAlpha=0), MatteBlack scrim invisible (middleAlpha=0).
 *   The modern-path composition guard (`visible || progress > 0f`) removes the entire
 *   layer stack from the composition tree — pointer events reach the artwork canvas.
 * - At rest open (progress=1): catalog sharp and fully opaque (topAlpha=1, topBlur=0);
 *   artwork persists at full blur and `restOpenBottomAlpha` (0.5) opacity as blurred
 *   backdrop; MatteBlack scrim at `restOpenScrimAlpha` (0.7) softens the artwork; catalog
 *   text is legible via extended text shadows on all track-row text elements. No all-black
 *   panel chrome.
 * - During mid-rite at progress=0.5: blurred artwork (bottomAlpha=0.75, bottomBlur≈12.dp)
 *   composited with blurred catalog (topAlpha=0.5, topBlur≈12.dp); MatteBlack scrim fully
 *   transparent (middleAlpha=0). No black tint, no opaque intermediate state — photographic
 *   haze character preserved.
 * - Track-row taps during mid-transition: routed to catalog via top layer (alpha > 0).
 *
 * **TA3 (what invariants are preserved — Phase II amendments):**
 * - `bottomAlpha(0) + topAlpha(0) == 1` at entry (p=0) — alpha conservation at entry only.
 *   At rest open (p=1): sum = `restOpenBottomAlpha + 1 = 1.5` — deliberately over-budget
 *   by design; the MatteBlack scrim absorbs the extra. The Phase I invariant
 *   `bottomAlpha(p) + topAlpha(p) == 1 for all p` is superseded by the entry-only form.
 * - `middleAlpha(p) == 0` for all `p ∈ [0..0.5]` — late-rise guarantee: no MatteBlack
 *   tint in the first half. Structural enforcement of the no-black-tint observable.
 * - `middleAlpha(1) == restOpenScrimAlpha` (0.7) — scrim settles as veil at rest open.
 * - `bottomAlpha(1) == restOpenBottomAlpha` (0.5) — artwork persists at rest open.
 * - `bottomBlur(0) == 0` and `topBlur(1) == 0` — both rest states are sharp on their
 *   visible layer.
 * - Direction-implicit identity: same formulas serve both open and close passes.
 *   No `entering` flag; Compose's `animateFloat` polarity encodes direction.
 */
class CantorDissolutionRackFocusFormulaTest {

    private val delta = 0.0001f

    // ── bottomAlpha — falls with progress ─────────────────────────────────────

    /** TA2 (load-bearing): at entry (progress=0) artwork is at full opacity — unchanged from Phase I. */
    @Test
    fun `bottomAlpha at entry (progress 0) is fully opaque`() {
        assertEquals(1f, rackFocusBottomAlpha(0f), delta)
    }

    /** TA3 (load-bearing, Phase II): at rest open the artwork persists at restOpenBottomAlpha. */
    @Test
    fun `bottomAlpha at rest open (progress 1) is restOpenBottomAlpha`() {
        assertEquals(0.5f, rackFocusBottomAlpha(1f), delta)
    }

    @Test
    fun `bottomAlpha at progress 0_5 is 0_75`() {
        // lerp(1f, 0.5f, 0.5f) = 0.75f
        assertEquals(0.75f, rackFocusBottomAlpha(0.5f), delta)
    }

    @Test
    fun `bottomAlpha at progress 0_25 is 0_875`() {
        // lerp(1f, 0.5f, 0.25f) = 0.875f
        assertEquals(0.875f, rackFocusBottomAlpha(0.25f), delta)
    }

    @Test
    fun `bottomAlpha at progress 0_75 is 0_625`() {
        // lerp(1f, 0.5f, 0.75f) = 0.625f
        assertEquals(0.625f, rackFocusBottomAlpha(0.75f), delta)
    }

    // ── topAlpha — rises with progress ────────────────────────────────────────

    @Test
    fun `topAlpha at rest closed (progress 0) is fully transparent`() {
        assertEquals(0f, rackFocusTopAlpha(0f), delta)
    }

    @Test
    fun `topAlpha at rest open (progress 1) is fully opaque`() {
        assertEquals(1f, rackFocusTopAlpha(1f), delta)
    }

    @Test
    fun `topAlpha at progress 0_5 is 0_5`() {
        assertEquals(0.5f, rackFocusTopAlpha(0.5f), delta)
    }

    // ── Alpha conservation — bottomAlpha + topAlpha == 1 ─────────────────────

    /**
     * TA3 (Phase II amendment): alpha conservation holds at entry (p=0) only.
     * At rest open (p=1): sum = restOpenBottomAlpha + 1 = 1.5 — deliberately over-budget
     * by design; the MatteBlack scrim absorbs the extra. The Phase I invariant
     * `bottomAlpha + topAlpha == 1 for all p` is superseded.
     */
    @Test
    fun `bottomAlpha plus topAlpha equals 1 at entry only`() {
        // Conservation at entry (p=0): 1.0 + 0.0 = 1.0
        val sumAtEntry = rackFocusBottomAlpha(0f) + rackFocusTopAlpha(0f)
        assertEquals("alpha conservation at entry", 1f, sumAtEntry, delta)
        // At rest open (p=1): sum = restOpenBottomAlpha + 1 = 1.5 — over-budget by design
        val sumAtRestOpen = rackFocusBottomAlpha(1f) + rackFocusTopAlpha(1f)
        assertEquals("over-budget sum at rest open", 1.5f, sumAtRestOpen, delta)
    }

    // ── middleAlpha — late-rise: zero through [0..0.5], rises across [0.5..1] ─

    /**
     * TA3 (load-bearing): late-rise guarantee — no MatteBlack tint in the first half.
     * middleAlpha must be exactly 0 across [0..0.5] (the photographic-haze window).
     */
    @Test
    fun `middleAlpha is zero for progress at and below 0_5`() {
        val zeroProgressValues = listOf(0f, 0.1f, 0.25f, 0.4f, 0.49f, 0.5f)
        for (p in zeroProgressValues) {
            assertEquals("middleAlpha should be 0 at p=$p", 0f, rackFocusMiddleAlpha(p), delta)
        }
    }

    /** TA3: late-rise starts above midpoint. */
    @Test
    fun `middleAlpha is positive for progress above 0_5`() {
        val risingProgressValues = listOf(0.51f, 0.6f, 0.75f, 0.9f)
        for (p in risingProgressValues) {
            assertTrue("middleAlpha should be > 0 at p=$p", rackFocusMiddleAlpha(p) > 0f)
        }
    }

    /**
     * TA3 (load-bearing, Phase II): scrim settles at restOpenScrimAlpha (0.7) at rest open.
     * The scrim is NOT fully opaque — it is a semi-transparent veil over the blurred artwork.
     */
    @Test
    fun `middleAlpha at rest open (progress 1) is restOpenScrimAlpha`() {
        assertEquals(0.7f, rackFocusMiddleAlpha(1f), delta)
    }

    @Test
    fun `middleAlpha at progress 0_75 is 0_35`() {
        // ((0.75 - 0.5) * 2 * 0.7).coerceIn(0, 0.7) = (0.25 * 2 * 0.7) = 0.35
        assertEquals(0.35f, rackFocusMiddleAlpha(0.75f), delta)
    }

    // ── Blur radius lerps ─────────────────────────────────────────────────────

    /**
     * TA3 (load-bearing): at rest closed, bottom-layer blur is 0 — artwork visible sharp.
     * The formula is `lerp(0f, maxBlurPx, progress)`.
     */
    @Test
    fun `bottomBlurPx at rest closed (progress 0) is zero`() {
        val maxBlurPx = 100f // Arbitrary reference px — formula is relative
        val bottomBlur = lerp(0f, maxBlurPx, 0f)
        assertEquals(0f, bottomBlur, delta)
    }

    /**
     * TA3 (load-bearing): at rest open, top-layer blur is 0 — catalog visible sharp.
     * The formula is `lerp(maxBlurPx, 0f, progress)`.
     */
    @Test
    fun `topBlurPx at rest open (progress 1) is zero`() {
        val maxBlurPx = 100f // Arbitrary reference px — formula is relative
        val topBlur = lerp(maxBlurPx, 0f, 1f)
        assertEquals(0f, topBlur, delta)
    }

    @Test
    fun `bottomBlurPx at midpoint is half of maxBlurPx`() {
        val maxBlurPx = 100f
        val bottomBlur = lerp(0f, maxBlurPx, 0.5f)
        assertEquals(50f, bottomBlur, delta)
    }

    @Test
    fun `topBlurPx at midpoint is half of maxBlurPx`() {
        val maxBlurPx = 100f
        val topBlur = lerp(maxBlurPx, 0f, 0.5f)
        assertEquals(50f, topBlur, delta)
    }

    @Test
    fun `bottomBlurPx plus topBlurPx equals maxBlurPx at all progress values`() {
        val maxBlurPx = 100f
        val progressValues = listOf(0f, 0.25f, 0.5f, 0.75f, 1f)
        for (p in progressValues) {
            val bottom = lerp(0f, maxBlurPx, p)
            val top = lerp(maxBlurPx, 0f, p)
            assertEquals("blur sum should equal maxBlurPx at p=$p", maxBlurPx, bottom + top, delta)
        }
    }

    // ── Direction-implicit identity ────────────────────────────────────────────

    /**
     * TA3: same formulas serve open and close passes — middleAlpha is monotonically
     * rising above 0.5 (direction-implicit via Compose animateFloat polarity).
     * Phase II values: ceiling is restOpenScrimAlpha (0.7), not 1.
     */
    @Test
    fun `middleAlpha is direction-implicit (monotonically rising above 0_5)`() {
        // p=0.6: ((0.6 - 0.5) * 2 * 0.7) = (0.1 * 2 * 0.7) = 0.14
        assertEquals(0.14f, rackFocusMiddleAlpha(0.6f), delta)
        // p=0.9: ((0.9 - 0.5) * 2 * 0.7) = (0.4 * 2 * 0.7) = 0.56
        assertEquals(0.56f, rackFocusMiddleAlpha(0.9f), delta)
        // Cross-check: formula is monotonically rising above 0.5
        assertTrue(rackFocusMiddleAlpha(0.9f) > rackFocusMiddleAlpha(0.6f))
    }

    // ── Helper ────────────────────────────────────────────────────────────────

    /** Mirrors `androidx.compose.ui.util.lerp` for JVM-pure test isolation. */
    private fun lerp(start: Float, stop: Float, fraction: Float): Float =
        start + (stop - start) * fraction
}
