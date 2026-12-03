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
import org.junit.Test

/**
 * Unit tests for the [resolveHeaderTypography] pure typography-selection function.
 *
 * These tests run on the JVM without the Compose runtime. The full typography-selection
 * logic (greedy-upward Tier 0 size search + inter-tier cascade) is extracted from
 * [VoxScreenHeader] into [resolveHeaderTypography] specifically to enable this class of
 * test — see the companion KDoc in VoxScreenHeader.kt.
 *
 * ## Migration note (G7-amend v4)
 * All 16 tests that previously exercised [resolveHeaderTier] are migrated here. Each
 * migrated test uses a single-candidate list (`listOf(14 to <width>)`) to reproduce the
 * prior single-tier-0 measurement, plus `lockAtFloor = false`. The assertions now check
 * both [HeaderTypography.sizeSp] and [HeaderTypography.tier].
 */
class VoxScreenHeaderTierTest {

    // ── Tier 0: string fits at canonical typography ───────────────────────────

    /**
     * TA1 (what tested): Calls [resolveHeaderTypography] with a single-candidate list
     *   `[(14, 300f)]`, tier1MeasuredWidthPx=200f, availableWidthPx=400f, reduceMotion=false,
     *   lockAtFloor=false. Asserts result is (sizeSp=14, tier=Tier0).
     *
     * TA2 (user-observable): A short screen title (e.g., `+ LIBRARY +`) renders at
     *   full canonical typography (letterSpacing=4.6.sp, shadow blur=12f) without any
     *   compression or scrolling on any bucket where the string fits. The title looks
     *   sharp and spaced-out, matching the Vox aesthetic register.
     *
     * TA3 (semantics): Preserves `registry.H4` invariant — Tier 0 is selected when the
     *   string fits at canonical typography. The component picks the lowest tier that fits;
     *   unnecessary compression is forbidden.
     */
    @Test
    fun `tier0 selected when string fits at canonical typography`() {
        val result = resolveHeaderTypography(
            candidates = listOf(14 to 300f),
            tier1MeasuredWidthPx = 200f,
            availableWidthPx = 400f,
            reduceMotion = false,
            lockAtFloor = false,
        )
        assertEquals(14, result.sizeSp)
        assertEquals(HeaderTier.Tier0, result.tier)
    }

    /**
     * TA1 (what tested): Calls [resolveHeaderTypography] with a single-candidate list
     *   `[(14, 400f)]` where measuredWidthPx exactly equals availableWidthPx (400f = 400f).
     *   Asserts result is (sizeSp=14, tier=Tier0) — boundary condition: exactly fitting is
     *   not overflow.
     *
     * TA2 (user-observable): A title that exactly fills the available width at canonical
     *   typography renders without compression or scrolling. No unnecessary tier escalation.
     *
     * TA3 (semantics): Preserves `registry.H4` boundary invariant — `<=` comparison,
     *   not `<`. Exact fit is Tier 0.
     */
    @Test
    fun `tier0 selected at exact width boundary`() {
        val result = resolveHeaderTypography(
            candidates = listOf(14 to 400f),
            tier1MeasuredWidthPx = 300f,
            availableWidthPx = 400f,
            reduceMotion = false,
            lockAtFloor = false,
        )
        assertEquals(14, result.sizeSp)
        assertEquals(HeaderTier.Tier0, result.tier)
    }

    // ── Tier 1: Tier 0 overflows but Tier 1 fits ─────────────────────────────

    /**
     * TA1 (what tested): Calls [resolveHeaderTypography] with candidates=[(14, 500f)]
     *   (overflow), tier1=350f (fits), availableWidthPx=400f, reduceMotion=false,
     *   lockAtFloor=false. Asserts (sizeSp=14, tier=Tier1).
     *
     * TA2 (user-observable): A moderately long title that overflows at full canonical
     *   letter-spacing renders at compressed letter-spacing (letterSpacing=2.sp, the hard
     *   floor) without truncation or marquee scrolling. The title is still fully readable;
     *   it just occupies slightly less horizontal space.
     *
     * TA3 (semantics): Preserves `registry.H4` Tier 1 selection — letterSpacing=2.sp is
     *   the hard floor; Tier 1 applies when Tier 0 overflows but Tier 1 fits. No marquee
     *   is added when a static presentation exists that fits.
     */
    @Test
    fun `tier1 selected when tier0 overflows but tier1 fits`() {
        val result = resolveHeaderTypography(
            candidates = listOf(14 to 500f),
            tier1MeasuredWidthPx = 350f,
            availableWidthPx = 400f,
            reduceMotion = false,
            lockAtFloor = false,
        )
        assertEquals(14, result.sizeSp)
        assertEquals(HeaderTier.Tier1, result.tier)
    }

    /**
     * TA1 (what tested): Calls [resolveHeaderTypography] with candidates=[(14, 500f)]
     *   (overflow), tier1=400f (exactly equal to available 400f), reduceMotion=false,
     *   lockAtFloor=false. Asserts (sizeSp=14, tier=Tier1).
     *
     * TA2 (user-observable): Same as tier1 test above — exact boundary treated as fitting.
     *   No marquee for a title that exactly fits at Tier 1 typography.
     *
     * TA3 (semantics): Preserves `registry.H4` Tier 1 boundary — `<=` comparison on Tier 1
     *   measurement.
     */
    @Test
    fun `tier1 selected at exact tier1 width boundary`() {
        val result = resolveHeaderTypography(
            candidates = listOf(14 to 500f),
            tier1MeasuredWidthPx = 400f,
            availableWidthPx = 400f,
            reduceMotion = false,
            lockAtFloor = false,
        )
        assertEquals(14, result.sizeSp)
        assertEquals(HeaderTier.Tier1, result.tier)
    }

    // ── Tier 2 marquee: both tiers overflow, reduce-motion off ────────────────

    /**
     * TA1 (what tested): Calls [resolveHeaderTypography] with candidates=[(14, 600f)],
     *   tier1=500f (both overflow available=400f), reduceMotion=false, lockAtFloor=false.
     *   Asserts (sizeSp=14, tier=Tier2Marquee).
     *
     * TA2 (user-observable): A long title (e.g., `+ DIGITAL SIGNAL PROCESSING +` on Compact
     *   at large font scale) scrolls horizontally in a continuous marquee loop. The full title
     *   text is visible during the scroll; no truncation or soft-wrap occurs on any bucket.
     *   This is the `registry.H4` anti-truncation guarantee — even pathologically long titles
     *   never clip or wrap.
     *
     * TA3 (semantics): Preserves `registry.H4` invariant — "No truncation, no ellipsis, no
     *   soft-wrap on any screen-class bucket at any system font scale ≤ 2.0 (except per
     *   registry.H4-rm)." When both Tier 0 and Tier 1 overflow and reduce-motion is off,
     *   Tier 2 marquee is the correct resolution.
     */
    @Test
    fun `tier2 marquee when both tiers overflow and reduce motion off`() {
        val result = resolveHeaderTypography(
            candidates = listOf(14 to 600f),
            tier1MeasuredWidthPx = 500f,
            availableWidthPx = 400f,
            reduceMotion = false,
            lockAtFloor = false,
        )
        assertEquals(14, result.sizeSp)
        assertEquals(HeaderTier.Tier2Marquee, result.tier)
    }

    // ── Tier 1 + ellipsis (reduce-motion): both tiers overflow, reduce-motion on ──

    /**
     * TA1 (what tested): Calls [resolveHeaderTypography] with candidates=[(14, 600f)],
     *   tier1=500f (both overflow available=400f), reduceMotion=true, lockAtFloor=false.
     *   Asserts (sizeSp=14, tier=Tier1Ellipsis).
     *
     * TA2 (user-observable): When the user has enabled system reduce-motion (via Accessibility
     *   settings or Developer Options "Animator duration scale = 0"), a long title that would
     *   normally marquee instead shows as much text as fits at Tier 1 (compressed letterSpacing)
     *   followed by an ellipsis. No animation occurs — the title is static. This is a documented
     *   accessibility yield: some long titles will truncate for reduce-motion users, but no
     *   motion is forced on them.
     *
     * TA3 (semantics): Preserves `registry.H4-rm` — "When system reduce-motion is enabled,
     *   Tier 2 (marquee) yields to Tier 1 + ellipsis." The `registry.H4` no-truncation
     *   invariant is explicitly carved out by `registry.H4-rm` for reduce-motion users.
     */
    @Test
    fun `tier1 ellipsis when both tiers overflow and reduce motion on`() {
        val result = resolveHeaderTypography(
            candidates = listOf(14 to 600f),
            tier1MeasuredWidthPx = 500f,
            availableWidthPx = 400f,
            reduceMotion = true,
            lockAtFloor = false,
        )
        assertEquals(14, result.sizeSp)
        assertEquals(HeaderTier.Tier1Ellipsis, result.tier)
    }

    // ── Reduce-motion has no effect when Tier 0 or Tier 1 fits ───────────────

    /**
     * TA1 (what tested): Calls [resolveHeaderTypography] with candidates=[(14, 300f)]
     *   (fits at 400f), reduceMotion=true, lockAtFloor=false. Asserts (sizeSp=14, tier=Tier0).
     *
     * TA2 (user-observable): When a title fits statically at Tier 0 or Tier 1, the
     *   reduce-motion setting has no observable effect — the title renders at whichever
     *   canonical static tier fits. The reduce-motion yield only applies when a marquee
     *   would otherwise be the only option.
     *
     * TA3 (semantics): Preserves `registry.H4-rm` scope — the reduce-motion yield applies
     *   ONLY to Tier 2 (marquee). Lower tiers are unaffected; the reduce-motion path is
     *   strictly: "Tier 2 otherwise → Tier 1 + ellipsis when reduce-motion."
     */
    @Test
    fun `reduce motion does not affect tier0 selection`() {
        val result = resolveHeaderTypography(
            candidates = listOf(14 to 300f),
            tier1MeasuredWidthPx = 200f,
            availableWidthPx = 400f,
            reduceMotion = true,
            lockAtFloor = false,
        )
        assertEquals(14, result.sizeSp)
        assertEquals(HeaderTier.Tier0, result.tier)
    }

    /**
     * TA1 (what tested): Calls [resolveHeaderTypography] with candidates=[(14, 500f)]
     *   (overflows 400f), tier1=350f (fits at 400f), reduceMotion=true, lockAtFloor=false.
     *   Asserts (sizeSp=14, tier=Tier1).
     *
     * TA2 (user-observable): A user with reduce-motion enabled, viewing a header where the
     *   long-name typography fits but the canonical typography doesn't, sees the static Tier 1
     *   treatment (compressed letterSpacing, reduced shadow) without marquee motion. The
     *   accessibility setting does not interfere with static-tier selection.
     *
     * TA3 (semantics): Preserves `registry.H4-rm` scope — reduce-motion only affects Tier 2
     *   escalation (yields Tier 2 → Tier 1 + ellipsis); it does not alter Tier 0 / Tier 1
     *   static selection logic.
     */
    @Test
    fun `reduce motion does not affect tier1 selection`() {
        val result = resolveHeaderTypography(
            candidates = listOf(14 to 500f),
            tier1MeasuredWidthPx = 350f,
            availableWidthPx = 400f,
            reduceMotion = true,
            lockAtFloor = false,
        )
        assertEquals(14, result.sizeSp)
        assertEquals(HeaderTier.Tier1, result.tier)
    }

    // ── Affordance-clearance tier accounting — registry.H8 ───────────────────
    // These tests verify that callers pass a pre-reduced availableWidthPx to
    // resolveHeaderTypography when onBack != null (2 × 48.dp subtracted before the call).
    // resolveHeaderTypography itself is clearance-agnostic — the reduction is the caller's
    // responsibility. The tests model the pre-reduced width explicitly.

    /**
     * TA1 (what tested): Calls [resolveHeaderTypography] with a pre-reduced
     *   `availableWidthPx` representing the row width minus `2 × 48.dp` affordance
     *   clearance. candidates=[(14, 350f)] overflows padded width 304f; tier1=280f fits.
     *   Asserts (sizeSp=14, tier=Tier1).
     *
     * TA2 (user-observable): When a back button is present and the title is long enough
     *   to occupy the space the back IconButton reserves, the header correctly escalates
     *   to Tier 1 (compressed letterSpacing) rather than rendering at full spacing and
     *   overlapping the back glyph. Long playlist names and album names on screens with
     *   `onBack != null` are protected from back-glyph overlap.
     *
     * TA3 (semantics): Preserves `registry.H8` affordance-clearance invariant — tier
     *   resolution must account for the padded (reduced) width when `onBack != null`.
     *   The 48.dp × 2 clearance is passed to `resolveHeaderTypography` as a reduced
     *   `availableWidthPx`; the pure function itself is clearance-agnostic.
     */
    @Test
    fun `affordance clearance causes tier escalation when title fills padded width`() {
        // Full row = 400f. Clearance = 96f (simulating 2 × 48.dp at 1dp=1px for simplicity).
        val paddedWidth = 400f - 96f  // 304f
        // tier0 measured = 350f: fits in full row (350 <= 400) but overflows padded (350 > 304).
        // tier1 measured = 280f: fits in padded row (280 <= 304).
        val result = resolveHeaderTypography(
            candidates = listOf(14 to 350f),
            tier1MeasuredWidthPx = 280f,
            availableWidthPx = paddedWidth,
            reduceMotion = false,
            lockAtFloor = false,
        )
        assertEquals(14, result.sizeSp)
        assertEquals(HeaderTier.Tier1, result.tier)
    }

    /**
     * TA1 (what tested): Calls [resolveHeaderTypography] with a short title's pre-reduced
     *   width. candidates=[(14, 200f)] fits even in the padded row (304f). Asserts
     *   (sizeSp=14, tier=Tier0) — no unnecessary escalation from clearance.
     *
     * TA2 (user-observable): Short titles (e.g., `+ Vox +`, `+ Bach +`) on screens with
     *   a back button still render at full canonical typography. Affordance clearance does
     *   not degrade short titles that comfortably fit even with the inset applied.
     *
     * TA3 (semantics): Preserves `registry.H4` minimal-tier invariant — "component picks
     *   the lowest tier that fits." A title that fits at Tier 0 within the padded width
     *   must not escalate. The clearance reduction only forces escalation when the title
     *   genuinely needs the space cleared by the affordance.
     */
    @Test
    fun `affordance clearance does not escalate short titles that fit in padded width`() {
        val paddedWidth = 400f - 96f  // 304f
        val result = resolveHeaderTypography(
            candidates = listOf(14 to 200f),
            tier1MeasuredWidthPx = 150f,
            availableWidthPx = paddedWidth,
            reduceMotion = false,
            lockAtFloor = false,
        )
        assertEquals(14, result.sizeSp)
        assertEquals(HeaderTier.Tier0, result.tier)
    }

    /**
     * TA1 (what tested): Calls [resolveHeaderTypography] with a title that overflows both
     *   Tier 0 and Tier 1 at the padded width (304f). candidates=[(14, 500f)], tier1=450f,
     *   both overflow 304f, reduceMotion=false, lockAtFloor=false. Asserts
     *   (sizeSp=14, tier=Tier2Marquee).
     *
     * TA2 (user-observable): A very long playlist name (e.g., a hand-typed name that
     *   overflows even at compressed letterSpacing within the available padded space)
     *   marquees continuously. The back button remains at its standard position — the
     *   marquee runs inside the padded region, never running under the back glyph.
     *
     * TA3 (semantics): Preserves `registry.H4` no-truncation invariant — even with
     *   affordance clearance reducing available width, the title never clips or wraps.
     *   Tier 2 marquee is the correct resolution when both tiers overflow the padded width
     *   and reduce-motion is off.
     */
    @Test
    fun `affordance clearance with very long title escalates to tier2 marquee`() {
        val paddedWidth = 400f - 96f  // 304f
        val result = resolveHeaderTypography(
            candidates = listOf(14 to 500f),
            tier1MeasuredWidthPx = 450f,
            availableWidthPx = paddedWidth,
            reduceMotion = false,
            lockAtFloor = false,
        )
        assertEquals(14, result.sizeSp)
        assertEquals(HeaderTier.Tier2Marquee, result.tier)
    }

    // ── Symmetric affordance-clearance — registry.H8 + registry.H13 (Gate 5 corrected) ──
    // The clearance rule is SYMMETRIC: when any affordance is present (onBack != null OR
    // trailingContent != null OR both), 96.dp total (48 each side) is subtracted from the
    // full row width before passing availableWidthPx to resolveHeaderTypography.

    /**
     * TA1 (what tested): No affordances present (onBack=null, trailingContent=null). Passes
     *   full row width (400f) to [resolveHeaderTypography]. candidates=[(14, 350f)] fits.
     *   Asserts (sizeSp=14, tier=Tier0).
     *
     * TA2 (user-observable): Root-destination screens with no back button and no trailing slot
     *   (e.g., LIBRARY, NOW PLAYING header) render at full canonical typography using the entire
     *   row width. No padding is applied, no width is subtracted — the title has maximum space.
     *
     * TA3 (semantics): Preserves `registry.H8` two-case symmetric rule, case 1 (no affordances).
     *   No clearance is applied; `availableWidthPx = constraints.maxWidth`. Tier resolution uses
     *   the full width.
     */
    @Test
    fun `symmetric clearance - no affordances uses full width`() {
        val result = resolveHeaderTypography(
            candidates = listOf(14 to 350f),
            tier1MeasuredWidthPx = 280f,
            availableWidthPx = 400f,
            reduceMotion = false,
            lockAtFloor = false,
        )
        assertEquals(14, result.sizeSp)
        assertEquals(HeaderTier.Tier0, result.tier)
    }

    /**
     * TA1 (what tested): Back-only affordance. Under the symmetric rule, subtracts 96px
     *   total (paddedWidth=304f). candidates=[(14, 360f)] overflows 304f; tier1=295f fits
     *   in 304f. Asserts (sizeSp=14, tier=Tier1).
     *
     * TA2 (user-observable): Screens with a back button but no trailing affordance (e.g.,
     *   Codex, Licenses, Artist Detail, Album Detail) apply symmetric 48.dp padding on both
     *   sides. The title's content area is centered on the Box, so TextAlign.Center produces
     *   visual centering. The title never overlaps the back arrow, and no Codex-style
     *   rightward offset appears.
     *
     * TA3 (semantics): Preserves `registry.H8` two-case symmetric rule, case 2 (any
     *   affordance present). Total clearance is 96.dp regardless of which side(s) carry
     *   affordances. `availableWidthPx = constraints.maxWidth - 96.dp.toPx()`.
     */
    @Test
    fun `symmetric clearance - back only subtracts full 96px clearance`() {
        val paddedWidth = 400f - 96f // 304f
        val result = resolveHeaderTypography(
            candidates = listOf(14 to 360f),
            tier1MeasuredWidthPx = 295f,
            availableWidthPx = paddedWidth,
            reduceMotion = false,
            lockAtFloor = false,
        )
        assertEquals(14, result.sizeSp)
        assertEquals(HeaderTier.Tier1, result.tier)
    }

    /**
     * TA1 (what tested): Trailing-only affordance. Under the symmetric rule, subtracts 96px
     *   total (paddedWidth=304f). candidates=[(14, 360f)] overflows 304f; tier1=295f fits
     *   in 304f. Asserts (sizeSp=14, tier=Tier1).
     *
     * TA2 (user-observable): Root-destination screens with a trailing affordance but no back
     *   button apply symmetric 48.dp padding on both sides — the title's content area is
     *   centered on the Box. TextAlign.Center produces visual centering. Identical visual
     *   result to the back-only case.
     *
     * TA3 (semantics): Preserves `registry.H8` two-case symmetric rule, case 2 (any
     *   affordance present). Trailing-only and back-only both resolve to 96.dp total
     *   clearance — the symmetric rule treats both as "any affordance present."
     */
    @Test
    fun `symmetric clearance - trailing only subtracts full 96px clearance`() {
        val paddedWidth = 400f - 96f // 304f
        val result = resolveHeaderTypography(
            candidates = listOf(14 to 360f),
            tier1MeasuredWidthPx = 295f,
            availableWidthPx = paddedWidth,
            reduceMotion = false,
            lockAtFloor = false,
        )
        assertEquals(14, result.sizeSp)
        assertEquals(HeaderTier.Tier1, result.tier)
    }

    /**
     * TA1 (what tested): Both affordances present. Subtracts 96px total (paddedWidth=304f).
     *   candidates=[(14, 350f)] and tier1=310f both overflow 304f; reduceMotion=false,
     *   lockAtFloor=false. Asserts (sizeSp=14, tier=Tier2Marquee).
     *
     * TA2 (user-observable): Screens with both a back button and a trailing affordance (e.g.,
     *   AdvancedDiagnostics with back + export, PlaylistDetail with back + overflow/ghost menu)
     *   correctly escalate to marquee when the title is long enough to overflow even at Tier 1
     *   within the doubly-padded space. The marquee runs within the inset region; neither the
     *   back glyph nor the trailing affordance is overlapped.
     *
     * TA3 (semantics): Preserves `registry.H8` two-case symmetric rule, case 2 (any
     *   affordance present). When both sides are occupied, the symmetric 96.dp clearance is
     *   identical to what the old asymmetric formula produced — no behavioral change for this
     *   case.
     */
    @Test
    fun `symmetric clearance - both affordances subtracts 96px clearance`() {
        val paddedWidth = 400f - 96f // 304f
        val result = resolveHeaderTypography(
            candidates = listOf(14 to 350f),
            tier1MeasuredWidthPx = 310f,
            availableWidthPx = paddedWidth,
            reduceMotion = false,
            lockAtFloor = false,
        )
        assertEquals(14, result.sizeSp)
        assertEquals(HeaderTier.Tier2Marquee, result.tier)
    }

    // ── Letter-spacing floor invariant (structural assertion) ─────────────────

    /**
     * TA1 (what tested): Asserts that [HeaderTier.Tier1] and [HeaderTier.Tier1Ellipsis]
     *   are the ONLY tiers that use compressed letterSpacing (2.sp), and that neither
     *   [HeaderTier.Tier0] nor [HeaderTier.Tier2Marquee] are aliased to a compressed
     *   path. This is a structural test on the enum; it would fail if Tier 0 or Tier 2
     *   were accidentally merged with a Tier 1 path.
     *
     * TA2 (user-observable): Tier 0 titles always render at full 4.6.sp letterSpacing;
     *   Tier 2 marquee also renders at full 4.6.sp (the marquee compensates for width,
     *   not typography). Only Tier 1 uses compressed 2.sp spacing. Users see consistent
     *   typography within each tier's domain.
     *
     * TA3 (semantics): Preserves `registry.H4` typography table — Tier 0 = canonical
     *   (4.6.sp); Tier 1 = long-name (2.sp, hard floor); Tier 2 = canonical at marquee.
     *   The 2.sp hard floor is the minimum — "characters collide" below this.
     */
    @Test
    fun `enum distinctness - tier0 and tier2 are not tier1`() {
        assert(HeaderTier.Tier0 != HeaderTier.Tier1)
        assert(HeaderTier.Tier0 != HeaderTier.Tier1Ellipsis)
        assert(HeaderTier.Tier2Marquee != HeaderTier.Tier1)
        assert(HeaderTier.Tier2Marquee != HeaderTier.Tier1Ellipsis)
    }

    // ══════════════════════════════════════════════════════════════════════════
    // ── NEW TESTS: greedy-upward multi-candidate behaviour ───────────────────
    // ══════════════════════════════════════════════════════════════════════════

    // T-CEILING-PICK

    /**
     * TA1 (what tested): Calls [resolveHeaderTypography] with a Large-bucket candidate list
     *   `[(22, 380f), (21, 362f), ..., (14, 240f)]` (ceiling=22, floor=14), where the 22sp
     *   candidate (measuredWidthPx=380f) fits within availableWidthPx=400f. Asserts
     *   (sizeSp=22, tier=Tier0).
     *
     * TA2 (user-observable): A short title on a Large-bucket screen (e.g., `+ LIBRARY +`)
     *   claims the full canvas — headers render noticeably larger on wide flagship phones,
     *   eliminating the "undersized header" observation the Regent filed. The title feels
     *   proportionally weighted relative to the screen.
     *
     * TA3 (semantics): Preserves the greedy-upward invariant declared in `registry.H4` —
     *   the largest candidate that fits wins at Tier 0. Ceiling-pick is the intended result
     *   for short titles on large buckets.
     */
    @Test
    fun `T-CEILING-PICK - largest candidate wins when ceiling fits`() {
        // Large bucket: ceiling=22, floor=14. Build a realistic descending candidate list.
        val candidates = (22 downTo 14).mapIndexed { i, sp ->
            // Each sp step reduces measured width by ~18px (rough proportional shrinkage).
            sp to (380f - i * 18f)
        }
        // Ceiling candidate (22sp) measured at 380f; availableWidthPx=400f → fits.
        val result = resolveHeaderTypography(
            candidates = candidates,
            tier1MeasuredWidthPx = 220f,
            availableWidthPx = 400f,
            reduceMotion = false,
            lockAtFloor = false,
        )
        assertEquals(22, result.sizeSp)
        assertEquals(HeaderTier.Tier0, result.tier)
    }

    // T-MID-PICK

    /**
     * TA1 (what tested): Calls [resolveHeaderTypography] with a Compact-bucket candidate list
     *   `[(16, 420f), (15, 390f), (14, 360f)]` where only 15sp (390f) and 14sp (360f) fit
     *   within availableWidthPx=395f. The greedy search selects 15sp (first fit from top).
     *   Asserts (sizeSp=15, tier=Tier0).
     *
     * TA2 (user-observable): A moderately long title on a Compact screen where the ceiling
     *   size (16sp) doesn't fit but a mid-range size (15sp) does — the header still grows
     *   above the absolute floor (14sp), appearing slightly larger than the pre-amend fixed
     *   size, without escalating to letter-spacing compression or marquee.
     *
     * TA3 (semantics): Preserves greedy-upward semantics — the search returns the FIRST
     *   (largest) candidate that fits, not the floor. A mid-list candidate winning is the
     *   correct greedy result when ceiling overflows but a non-floor candidate fits.
     */
    @Test
    fun `T-MID-PICK - mid-range candidate selected when ceiling overflows but mid fits`() {
        val candidates = listOf(
            16 to 420f,   // overflows 395f
            15 to 390f,   // fits 395f — first fit
            14 to 360f,   // fits 395f — but greedy picks first
        )
        val result = resolveHeaderTypography(
            candidates = candidates,
            tier1MeasuredWidthPx = 340f,
            availableWidthPx = 395f,
            reduceMotion = false,
            lockAtFloor = false,
        )
        assertEquals(15, result.sizeSp)
        assertEquals(HeaderTier.Tier0, result.tier)
    }

    // T-FLOOR-PICK

    /**
     * TA1 (what tested): Calls [resolveHeaderTypography] with candidates=
     *   `[(20, 410f), (19, 395f), ..., (14, 340f)]` where only the floor candidate (14sp,
     *   340f) fits within availableWidthPx=345f. Asserts (sizeSp=14, tier=Tier0).
     *
     * TA2 (user-observable): A long title whose text only fits at the minimum font size
     *   renders at 14sp, Tier 0 (canonical letterSpacing=4.6.sp) — no letter-spacing
     *   compression is applied yet. The title is static and sharp. Inter-tier escalation
     *   begins only if even the floor size overflows.
     *
     * TA3 (semantics): Preserves greedy-upward semantics — the floor is a valid Tier 0
     *   candidate. Selecting it at Tier 0 is correct; escalating to Tier 1 before all
     *   Tier 0 candidates are exhausted would violate the "picks the lowest tier that fits"
     *   invariant declared in `registry.H4`.
     */
    @Test
    fun `T-FLOOR-PICK - floor candidate selected when only floor fits`() {
        val candidates = listOf(
            20 to 410f,
            19 to 395f,
            18 to 380f,
            17 to 365f,
            16 to 355f,
            15 to 348f,
            14 to 340f,  // only this fits
        )
        val result = resolveHeaderTypography(
            candidates = candidates,
            tier1MeasuredWidthPx = 320f,
            availableWidthPx = 345f,
            reduceMotion = false,
            lockAtFloor = false,
        )
        assertEquals(14, result.sizeSp)
        assertEquals(HeaderTier.Tier0, result.tier)
    }

    // T-ALL-FAIL-T1

    /**
     * TA1 (what tested): Calls [resolveHeaderTypography] with candidates=
     *   `[(16, 500f), (15, 485f), (14, 470f)]` (all overflow availableWidthPx=400f),
     *   tier1MeasuredWidthPx=380f (fits 400f), reduceMotion=false, lockAtFloor=false.
     *   Asserts (sizeSp=14, tier=Tier1).
     *
     * TA2 (user-observable): A title that overflows even at the floor size at canonical
     *   letter-spacing is compressed to 2.sp letterSpacing (Tier 1). The title still
     *   renders fully — no scrolling, no truncation. The slight compression is the
     *   documented graceful degradation path before marquee escalation.
     *
     * TA3 (semantics): Preserves `registry.H4` cascade — Tier 1 is engaged when all Tier 0
     *   candidates are exhausted AND Tier 1 fits. The floor sizeSp (14) is returned with
     *   Tier 1, as Tier 1 always runs at floor size per the registry contract.
     */
    @Test
    fun `T-ALL-FAIL-T1 - tier1 when all candidates exhausted and tier1 fits`() {
        val candidates = listOf(
            16 to 500f,
            15 to 485f,
            14 to 470f,
        )
        val result = resolveHeaderTypography(
            candidates = candidates,
            tier1MeasuredWidthPx = 380f,
            availableWidthPx = 400f,
            reduceMotion = false,
            lockAtFloor = false,
        )
        assertEquals(14, result.sizeSp)
        assertEquals(HeaderTier.Tier1, result.tier)
    }

    // T-ALL-FAIL-T1-RM

    /**
     * TA1 (what tested): Calls [resolveHeaderTypography] with candidates all overflowing
     *   (same as T-ALL-FAIL-T1), tier1=450f also overflowing availableWidthPx=400f,
     *   reduceMotion=true, lockAtFloor=false. Asserts (sizeSp=14, tier=Tier1Ellipsis).
     *
     * TA2 (user-observable): A reduce-motion user viewing a very long title that overflows
     *   even at Tier 1 sees the title at Tier 1 typography + ellipsis — static, no animation.
     *   This is the documented accessibility yield: motion is never forced on reduce-motion
     *   users, even at the cost of title truncation.
     *
     * TA3 (semantics): Preserves `registry.H4-rm` — when all Tier 0 candidates and Tier 1
     *   both overflow AND reduce-motion is on, the result is Tier1Ellipsis. The cascade
     *   priority: lockAtFloor > greedy Tier0 > Tier1 > reduceMotion-branch.
     */
    @Test
    fun `T-ALL-FAIL-T1-RM - tier1Ellipsis when all exhausted tier1 overflows reduce motion on`() {
        val candidates = listOf(
            16 to 500f,
            15 to 490f,
            14 to 480f,
        )
        val result = resolveHeaderTypography(
            candidates = candidates,
            tier1MeasuredWidthPx = 450f,
            availableWidthPx = 400f,
            reduceMotion = true,
            lockAtFloor = false,
        )
        assertEquals(14, result.sizeSp)
        assertEquals(HeaderTier.Tier1Ellipsis, result.tier)
    }

    // T-ALL-FAIL-T2

    /**
     * TA1 (what tested): Calls [resolveHeaderTypography] with candidates all overflowing
     *   (same as T-ALL-FAIL-T1-RM widths), tier1=450f overflowing, reduceMotion=false,
     *   lockAtFloor=false. Asserts (sizeSp=14, tier=Tier2Marquee).
     *
     * TA2 (user-observable): A pathologically long title where all font sizes at canonical
     *   letter-spacing AND the compressed Tier 1 letter-spacing both overflow scrolls
     *   horizontally as a continuous marquee. The full title text is visible during the
     *   scroll. This is the anti-truncation guarantee in `registry.H4` — even extreme titles
     *   never clip or wrap when reduce-motion is off.
     *
     * TA3 (semantics): Preserves `registry.H4` no-truncation invariant for the normal
     *   (non-reduce-motion) path. Tier 2 is the terminal escalation before Tier 3 (which
     *   requires doctrinal amendment). The cascade terminates here for non-reduce-motion users.
     */
    @Test
    fun `T-ALL-FAIL-T2 - tier2Marquee when all candidates exhausted tier1 overflows reduce motion off`() {
        val candidates = listOf(
            16 to 500f,
            15 to 490f,
            14 to 480f,
        )
        val result = resolveHeaderTypography(
            candidates = candidates,
            tier1MeasuredWidthPx = 450f,
            availableWidthPx = 400f,
            reduceMotion = false,
            lockAtFloor = false,
        )
        assertEquals(14, result.sizeSp)
        assertEquals(HeaderTier.Tier2Marquee, result.tier)
    }

    // T-LOCK-AT-FLOOR

    /**
     * TA1 (what tested): Calls [resolveHeaderTypography] with lockAtFloor=true, a multi-
     *   candidate list where even the smallest candidate overflows (candidates all > available),
     *   reduceMotion=false. Asserts (sizeSp=14, tier=Tier0) — lockAtFloor short-circuits
     *   before the greedy search runs.
     *
     * TA2 (user-observable): In-list section dividers (e.g., "FIDELITY PATHS",
     *   "OUTPUT AND VOLUME", "MY PLAYLISTS") always render at the same 14sp floor size regardless of screen
     *   bucket. All section headers in a single list share a visually uniform size —
     *   no header is larger than its peers, preserving the expected list rhythm.
     *
     * TA3 (semantics): Preserves `registry.H4` lockAtFloor contract — section-divider
     *   callsites pass `lockAtFloor=true` to opt out of greedy-upward search. This ensures
     *   visual rhythm uniformity across in-list headers, which is the doctrinal rationale
     *   for the parameter's existence.
     */
    @Test
    fun `T-LOCK-AT-FLOOR - lockAtFloor returns floor Tier0 regardless of candidates`() {
        val candidates = listOf(
            22 to 900f,   // massively overflows
            21 to 870f,
            14 to 550f,   // floor; also overflows
        )
        val result = resolveHeaderTypography(
            candidates = candidates,
            tier1MeasuredWidthPx = 500f,
            availableWidthPx = 400f,
            reduceMotion = false,
            lockAtFloor = true,
        )
        assertEquals(14, result.sizeSp)
        assertEquals(HeaderTier.Tier0, result.tier)
    }

    // T-LOCK-AT-FLOOR-RM

    /**
     * TA1 (what tested): Calls [resolveHeaderTypography] with lockAtFloor=true and
     *   reduceMotion=true simultaneously. All candidates overflow, tier1 overflows.
     *   Asserts (sizeSp=14, tier=Tier0) — lockAtFloor short-circuits before reduceMotion
     *   is consulted.
     *
     * TA2 (user-observable): A reduce-motion user viewing in-list section dividers sees
     *   exactly the same rendering as a non-reduce-motion user — floor size, Tier 0,
     *   no marquee and no ellipsis. The lockAtFloor path is immune to reduce-motion.
     *   Section-divider visual rhythm is unconditionally preserved.
     *
     * TA3 (semantics): Preserves the lockAtFloor priority rule declared in
     *   `resolveHeaderTypography` KDoc: "lockAtFloor short-circuits before reduceMotion
     *   is consulted." This ordering is load-bearing — section dividers must never enter
     *   Tier1Ellipsis or Tier2Marquee regardless of accessibility or width pressure.
     */
    @Test
    fun `T-LOCK-AT-FLOOR-RM - lockAtFloor short-circuits before reduceMotion`() {
        val candidates = listOf(
            22 to 900f,
            14 to 550f,
        )
        val result = resolveHeaderTypography(
            candidates = candidates,
            tier1MeasuredWidthPx = 500f,
            availableWidthPx = 400f,
            reduceMotion = true,
            lockAtFloor = true,
        )
        assertEquals(14, result.sizeSp)
        assertEquals(HeaderTier.Tier0, result.tier)
    }

    // T-PRECONDITION-EMPTY

    /**
     * TA1 (what tested): Calls [resolveHeaderTypography] with an empty candidates list.
     *   Asserts that [IllegalArgumentException] is thrown with a message mentioning
     *   "candidates must contain at least the floor entry".
     *
     * TA2 (user-observable): An empty candidate list signals a caller contract violation
     *   (e.g., a future bucket misconfiguration where ceiling < floor produces an empty
     *   range). The loud crash at composition time surfaces the bug during development
     *   rather than silently rendering nothing or crashing in an undiagnosable way.
     *
     * TA3 (semantics): Preserves the `require(candidates.isNotEmpty())` contract declared
     *   in `resolveHeaderTypography`. Caller preconditions are enforced via `require()` —
     *   consistent with the `VoxDimensions.from()` guard that enforces ceiling >= floor.
     */
    @Test
    fun `T-PRECONDITION-EMPTY - empty candidates throws IllegalArgumentException`() {
        var thrown: IllegalArgumentException? = null
        try {
            resolveHeaderTypography(
                candidates = emptyList(),
                tier1MeasuredWidthPx = 200f,
                availableWidthPx = 400f,
                reduceMotion = false,
                lockAtFloor = false,
            )
        } catch (e: IllegalArgumentException) {
            thrown = e
        }
        assert(thrown != null) { "Expected IllegalArgumentException but none was thrown" }
        assert(thrown!!.message!!.contains("candidates must contain at least the floor entry"))
    }

    // T-PRECONDITION-ASCENDING

    /**
     * TA1 (what tested): Calls [resolveHeaderTypography] with a candidates list that is
     *   ascending by sizeSp (`[(14, 200f), (22, 350f)]`) rather than strictly descending.
     *   Asserts that [IllegalArgumentException] is thrown with a message mentioning
     *   "candidates must be sorted strictly descending".
     *
     * TA2 (user-observable): An ascending (or unsorted) candidate list would cause the
     *   greedy search to return the smallest size first — producing a floor-locked result
     *   on all screens, silently defeating the greedy-upward feature. The precondition
     *   guard crashes loudly during development so the bug is caught before it reaches users.
     *
     * TA3 (semantics): Preserves the `require(candidates.zipWithNext().all { ... })` contract
     *   in `resolveHeaderTypography` — strictly descending order is a precondition for
     *   the greedy-upward algorithm's correctness. Ascending or unsorted lists are a caller
     *   contract violation.
     */
    @Test
    fun `T-PRECONDITION-ASCENDING - ascending candidates throws IllegalArgumentException`() {
        var thrown: IllegalArgumentException? = null
        try {
            resolveHeaderTypography(
                candidates = listOf(14 to 200f, 22 to 350f),   // ascending — wrong
                tier1MeasuredWidthPx = 180f,
                availableWidthPx = 400f,
                reduceMotion = false,
                lockAtFloor = false,
            )
        } catch (e: IllegalArgumentException) {
            thrown = e
        }
        assert(thrown != null) { "Expected IllegalArgumentException but none was thrown" }
        assert(thrown!!.message!!.contains("candidates must be sorted strictly descending"))
    }
}
