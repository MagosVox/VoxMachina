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
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/**
 * Inset-honest layout budget for [com.voxmachinaaudio.player.ui.screens.NowPlayingScreen].
 *
 * Prevents fidelity-badge clipping on Compact-Short and Regular-Short buckets under
 * real-device `WindowInsets.systemBars` budgets (gesture nav ~48dp, 3-button nav
 * ~72dp) by computing the artwork fraction at runtime from post-inset canvas height
 * rather than from a bucket table.
 *
 * **Axis-aware floor.**
 * [ARTWORK_FLOOR] (0.55) is a WIDTH fraction; it is doctrinal for portrait canvases
 * (where width is the constraining axis a listener judges the artwork against) but
 * a category error on a landscape-shaped canvas, where the true constraint is
 * canvas HEIGHT. Pinning the floor there manufactures oversized artwork by
 * construction (0.55 × ~1224dp ≈ 673dp of art against an ~800dp-tall canvas). The fix classifies the canvas by its
 * own measured **aspect** — [isLandscapeShaped], keyed strictly on this function's
 * own `canvasHeightDp`/`contentWidthDp` parameters, NEVER on `VoxDimensions.orientation`
 * or `LocalConfiguration` (the embedded Library pane renders on
 * a landscape DEVICE but a portrait-shaped CANVAS and must take the unchanged
 * portrait math) — and suppresses the floor pin there: the artwork renders at the
 * maximum the height-derived Tier-1 solve honestly permits, ceiling-clamped, never
 * padded up to a width-anchored minimum it doesn't need. Portrait-shaped canvases
 * (the aspect predicate's `false` branch) execute the plain width-floor arithmetic
 * — same constants, same comparisons — byte-identical by construction.
 *
 * **Inset consumption:**
 * - `MainActivity.onCreate` calls `enableEdgeToEdge()`.
 * - MainActivity's shell wraps content in a `Scaffold` whose `bottomBar` is
 *   `VoxBottomBar` and whose `containerColor` is MatteBlack.
 * - The Scaffold content lambda applies `innerPadding`'s top and sides with
 *   bottom 0 (`PaddingValues.Absolute`); inside it a hand-rolled `AnimatedContent` keyed on the `ShellOverlay`
 *   transition dispatches the shell surfaces (there is NO NavHost on this
 *   render path — the tabs' NavHosts live elsewhere). Each child applies its own
 *   bottom: `innerPadding`'s, or 0 for the Now Playing child while LUMINOUS
 *   reaches.
 * - The standalone `NowPlayingScreen(viewModel = playbackVm)` call site is the
 *   `ShellOverlay.NowPlaying` branch of that `when` dispatch (see
 *   `ui/navigation/Screen.kt`'s `ShellOverlay` enum). It passes no modifier —
 *   its root `Box(modifier.fillMaxSize())` fills the child's region: the
 *   post-`innerPadding` region, or one reaching the screen's bottom while
 *   LUMINOUS reaches (the screen then subtracts `bottomReach` from its solve).
 *
 * Material3 `Scaffold.innerPadding` includes `WindowInsets.statusBars` as top
 * padding and bottom-bar height (which itself absorbs `WindowInsets.navigationBars`)
 * as bottom padding. By the time `NowPlayingScreen` composes, its root region is
 * post-inset. **DO NOT add `windowInsetsPadding(WindowInsets.systemBars)` inside
 * `NowPlayingScreen`** — would double-consume the inset and over-shrink the
 * canvas a SECOND time on top of the Scaffold's own consumption — measured at
 * 137–161dp on a tablet (registry.L7's 48–72dp OS-only advisory model omits
 * `MainActivity`'s own `VoxBottomBar`), defeating the budget. The wire-up
 * reads `BoxWithConstraints.maxHeight` directly; that value IS the post-inset
 * canvas.
 *
 * Pure-functional. No Compose imports beyond [Dp]. JVM-testable.
 *
 * @see com.voxmachinaaudio.player.ui.util.NowPlayingBudgetTest
 * @see com.voxmachinaaudio.player.ui.screens.NowPlayingLayoutBudgetPreviews
 */

/** Resolved layout budget for a single NowPlayingScreen composition. */
data class ResolvedBudget(
    /**
     * Computed artwork width fraction. On a portrait-shaped canvas, in
     * `[ARTWORK_FLOOR, ARTWORK_CEILING]` (unamended). On a landscape-shaped canvas
     * ([isLandscapeShaped]), the width-anchored floor is suppressed —
     * the value is the height-honest solve (Tier 1, or the Tier-2 control-scaled
     * recovery when Tier 1's solve alone was insufficient), ceiling-clamped, which
     * may be well below [ARTWORK_FLOOR] by design. If that honest solve falls below
     * the 48dp Material touch-target minimum expressed as a width fraction
     * (`touchFloorFraction`, [TOUCH_FLOOR_DP]),
     * it is instead raised to that minimum with [deficitWarning] `= true` — bounded
     * overflow accepted so artwork-anchored interaction surfaces (Cantor Obscura /
     * Pipeline Peek / the Pressing Sheet) stay tappable; never `0f`.
     *
     * **Embedded Library pane, Tier 3 only:** the
     * pane is portrait-shaped by aspect, but where its canvas cannot hold the 0.55
     * floor even at the control floor, the value is the largest art that FITS with
     * controls at [SCALE_FLOOR], raised to the same 48dp-equivalent minimum — never the
     * overflowing width pin. Whenever the pane fits (Tier 1 / Tier 2) this field
     * is unchanged; off `embedded` the solve is unchanged.
     */
    val artworkFraction: Float,
    /** Possibly Tier-2-scaled play button size (≥ voxDims.playButtonSize × SCALE_FLOOR). */
    val playButtonSize: Dp,
    /** Possibly Tier-2-scaled inner ring (sits inside playButton — must scale with it). */
    val innerRingSize: Dp,
    /** Possibly Tier-2-scaled cog ornament (sits between innerRing and playButton — must scale). */
    val cogOrnamentSize: Dp,
    /** Possibly Tier-2-scaled progress ring (matches innerRing diameter — must scale). */
    val progressRingSize: Dp,
    /** Possibly Tier-2-scaled play icon glyph (sits inside innerRing — must scale). */
    val playIconSize: Dp,
    /** Possibly Tier-2-scaled scrubber height (≥ voxDims.scrubberHeight × SCALE_FLOOR). */
    val scrubberHeight: Dp,
    /** Unchanged from voxDims (skip controls do NOT scale). */
    val skipButtonSize: Dp,
    /** Unchanged from voxDims (skip controls do NOT scale). */
    val skipIconSize: Dp,
    /** True iff Tier 3 fired — by construction badge does not clip; cell is logged via Log.w. */
    val deficitWarning: Boolean,
    /**
     * Resolved `spacerSm` for the six NowPlaying-local spacer sites (Lever B). On `tabletLandscape` (see
     * [resolveNowPlayingBudget]'s `!embedded` composite predicate), trimmed to
     * [LANDSCAPE_SPACER_SM_DP]; otherwise `dims.spacerSm` VERBATIM — byte-identical
     * to the untrimmed spacer behavior.
     */
    val spacerSm: Dp,
    /**
     * Resolved `spacerXs` for the six NowPlaying-local spacer sites (Lever B).
     * On `tabletLandscape`, trimmed to [LANDSCAPE_SPACER_XS_DP]; otherwise
     * `dims.spacerXs` VERBATIM.
     */
    val spacerXs: Dp,
    /**
     * The composite `tabletLandscape` predicate this budget was solved under
     * ([isTabletLandscape]: `!embedded && landscapeShaped && screenClass ∈
     * {XLarge, XXLarge}`), surfaced because the UI reads it (Lever D — the queue-open clamp floor is selected on
     * it at the screen). Surfaced as a field rather than re-derived at the call
     * site so Levers A/B/C and D can never disagree on the cohort (Lever B's
     * idiom: a value the UI reads lives on the budget). `false` on every
     * non-tabletLandscape input.
     */
    val tabletLandscape: Boolean,
)

/**
 * Tier 2 minimum control multiplier. Compact playButton at floor: 96 × 0.60 = 57.6dp,
 * still above Material 48dp tap-target floor.
 */
internal const val SCALE_FLOOR = 0.60f


/**
 * Aesthetic floor — DOCTRINAL per the Geometric Canon.
 *
 * A WIDTH fraction. Applies to portrait-shaped canvases only; [isLandscapeShaped] canvases
 * suppress this floor — see [resolveNowPlayingBudget] KDoc.
 */
internal const val ARTWORK_FLOOR = 0.55f

/** Aesthetic ceiling — DOCTRINAL per the Geometric Canon. */
internal const val ARTWORK_CEILING = 0.86f

/**
 * Aspect-ratio threshold (contentWidthDp / canvasHeightDp) beyond which a canvas
 * is classified LANDSCAPE-SHAPED for the purpose of [ARTWORK_FLOOR] suppression.
 *
 * **Formulation:** chosen
 * to sit with margin clear of every witnessed geometry on both sides —
 *  - Portrait/embedded-pane side (must stay classified portrait, floor unchanged):
 *    the near-square corner (~700×680) is aspect ≈1.03; the widest
 *    embedded-band grid corner (720w × 600h) is aspect =1.2 exactly.
 *  - Genuine wide-landscape side (must classify landscape): the standalone
 *    NowPlaying tab canvases — 1280×800 (contentWidth ~1224dp,
 *    aspect ≈1.53) and the squat 1280×650 (aspect ≈1.88).
 *
 * 1.3 sits ~0.1 above the highest witnessed portrait/embedded aspect (1.2) and
 * ~0.23 below the lowest witnessed genuine-landscape aspect (1.53) — margin on
 * both flanks, verified exhaustively by the equivalence grid (every
 * swept embedded-band cell classifies portrait; both standalone canvases
 * classify landscape).
 */
internal const val LANDSCAPE_ASPECT_THRESHOLD = 1.3f

/**
 * True iff the canvas is LANDSCAPE-SHAPED for artwork-floor purposes — the true
 * constraining axis is height, not width, so the width-anchored [ARTWORK_FLOOR]
 * no longer applies.
 *
 * Keys strictly on this function's own [canvasHeightDp]/[contentWidthDp]
 * parameters — the canvas this composition actually measured — never on
 * `VoxDimensions.orientation` or `LocalConfiguration` device orientation. This is what lets the embedded Library pane, which
 * lives on a landscape DEVICE but composes into a portrait-shaped CANVAS, take
 * the unchanged portrait math by construction rather than by a second,
 * fallible orientation check.
 *
 * See [LANDSCAPE_ASPECT_THRESHOLD] for the boundary's numeric justification.
 */
internal fun isLandscapeShaped(canvasHeightDp: Float, contentWidthDp: Float): Boolean =
    contentWidthDp > canvasHeightDp * LANDSCAPE_ASPECT_THRESHOLD

/**
 * Material minimum touch-target dimension, dp. Same constant [SCALE_FLOOR]'s KDoc
 * cites as the tap-target floor Tier-2-scaled controls still clear.
 *
 * **Interaction-surface floor:** the landscape-shaped branch can honestly solve an
 * arbitrarily small, or on a genuinely impossible canvas zero, artwork fraction.
 * But three shipping interaction surfaces anchor directly to the artwork card —
 * Cantor Obscura (tap), Pipeline Peek (long-press), the Pressing Sheet (vertical
 * drag) — and a near-zero card collapses their hit region with it. This is not
 * a phone-only-portrait-locked-so-unreachable concern: Android does not honor
 * `setRequestedOrientation` in split-screen multi-window, and the standalone
 * NowPlaying route carries no width gate, so a landscape-shaped, tiny-height
 * split-screen canvas is a real reachable cohort. Rule: raise (never lower) a
 * deficit-class landscape solve to this touch minimum, expressed as a fraction
 * of `contentWidthDp` — bounded overflow of at most `48dp − honestSolveDp` is
 * accepted in exchange for keeping the interaction surfaces tappable, and the
 * cell is honestly flagged `deficitWarning = true` (this is still a
 * genuinely-deficient canvas; the floor doesn't launder that fact, it just
 * refuses to let it also break interaction). This floor only
 * ever RAISES a deficit-class solve, never shrinks an honest one — see
 * [resolveNowPlayingBudget].
 */
internal const val TOUCH_FLOOR_DP = 48f

/**
 * Budget-arithmetic slack absorbing Compose Text paragraph-padding overhead.
 *
 * Material3 default `lineHeightStyle` uses `Trim.None`: each text line renders at
 * `lineHeight + extra ascender/descender padding` (~25% over nominal). With four
 * sp-text elements in the pager (title, artist, diag-line, badge-line), the
 * cumulative drift between nominal `lineHeight.toDp()` and actual rendered height
 * is ~20dp. This margin keeps the budget arithmetic on the conservative side of
 * reality — better to over-shrink artwork by a hair than to clip the badge.
 *
 * Calibrated from screenshot regression: at SAFETY_MARGIN=4 the badge
 * clipped on Compact-Short; at 20 it clears with visible margin.
 */
internal const val SAFETY_MARGIN_DP = 20f

/**
 * Outer vertical padding shadow constant.
 *
 * Models `NowPlayingScreen.kt:1714` `padding(vertical = 16.dp)` outer edge padding —
 * MUST match that sentinel (16 top + 16 bottom = 32). Any future amendment to that
 * sentinel must also update this constant.
 */
internal const val OUTER_VPAD_DP = 32f

/** Lux underline sibling Box height (registry.H5). */
internal const val LUX_UNDERLINE_DP = 1f

/** Inline header row height (registry.H1 narrow exception, NowPlayingScreen.kt:1731). */
internal const val INLINE_HEADER_DP = 28f

/**
 * Fallback default for the diag panel height. Used when the call site has not yet
 * measured `TrackDiagnosticsPanel`'s intrinsic height. Value derives from arrangement: spacer 8 + diag-line 14
 * + spacer 4 + badge 22 + safety 2 = 50dp at the design size (font scale is pinned to 1.0)
 * — production reads the measured value via `Modifier.onGloballyPositioned`.
 */
internal const val DIAG_PANEL_HEIGHT_DEFAULT_DP = 50f

// ONE canonical source for the system-inset and tablet-Scaffold-chrome figures
// the `test`/`screenshotTest` files share. `internal const val` here, beside
// [DIAG_PANEL_HEIGHT_DEFAULT_DP], is consumed unqualified by
// `NowPlayingBudgetTest.kt` and imported by `NowPlayingLayoutBudgetPreviews.kt` —
// AGP compiles both `test` and `screenshotTest` source sets as friends of
// `main`, so no Gradle sharing / `testFixtures` is needed.

/** registry.L7 OS-only advisory figure: gesture-nav inset (status 24 + bottom inset 24). */
internal const val SYSTEM_INSET_GESTURE_DP = 48

/** registry.L7 OS-only advisory figure: 3-button-nav inset (status 24 + nav 48). */
internal const val SYSTEM_INSET_DP_3BUTTON = 72

/**
 * TRUE tablet Scaffold chrome, gesture-nav mode — device-measured
 * (`VoxTablet` 1280×800 @ 160dpi, `uiautomator dump`): status 24 + horizon 1 + `VoxBottomBar`'s `NavigationBar` 80 +
 * gesture inset 32 = 137. Supersedes [SYSTEM_INSET_GESTURE_DP] for any surface
 * that composes inside `MainActivity`'s `Scaffold(bottomBar = VoxBottomBar)` —
 * i.e. every production NowPlaying route (standalone and embedded).
 */
internal const val TABLET_CHROME_GESTURE_DP = 137

/**
 * TRUE tablet Scaffold chrome, 3-button-nav mode — device-measured (same
 * provenance as [TABLET_CHROME_GESTURE_DP]): status 24 + horizon 1 +
 * `NavigationBar` 80 + nav inset 56 = 161.
 */
internal const val TABLET_CHROME_3BUTTON_DP = 161

/**
 * Tablet-landscape fixed control-scale (Lever A), chosen on-device at 0.60 —
 * play 120→72dp, scrubber box 40→24dp. It equals
 * [SCALE_FLOOR], so Lever A never shrinks controls below what the Tier-2 cascade
 * already permits on any bucket. NOT a chase — a single fixed scale tried once
 * ahead of the unamended Tier-1 early return; a deficit canvas
 * falls through to the existing Tier-2/3 cascade.
 *
 * The scrubber is a full-width continuous control: Geometric Canon footnote ²
 * exempts it from the 48dp point-target floor, and a 24dp box is the same
 * Tier-2 floor every bucket already reaches.
 */
internal const val LANDSCAPE_CONTROL_SCALE = 0.60f

/**
 * Tablet-landscape budget slack (Lever C). Replaces [SAFETY_MARGIN_DP] (20) in the artwork
 * solve ONLY on the tablet-landscape predicate. That 20dp was calibrated on
 * Compact-Short phones (Material3 `Trim.None` text-padding drift across four pager
 * text lines); on the tablet-landscape canvas the drift is near zero — measured on
 * VoxTablet 1280×800 at margin 20, the pager held 26dp of unused slack below the
 * badge. At 8dp, 14dp of measured slack remains. Off the predicate the solve uses
 * [SAFETY_MARGIN_DP] verbatim — the guard is the `tabletLandscape` ternary
 * at `solveArtworkFraction`'s sole call site (the `solve()` closure); that function's
 * `safetyMarginDp` default is a fail-safe for a future caller, never reached today.
 */
internal const val LANDSCAPE_SAFETY_MARGIN_DP = 8f

/** Tablet-landscape trimmed `spacerSm` (Lever B; unamended value 16dp). */
internal const val LANDSCAPE_SPACER_SM_DP = 12f

/** Tablet-landscape trimmed `spacerXs` (Lever B; unamended value 10dp). */
internal const val LANDSCAPE_SPACER_XS_DP = 6f

/**
 * Lever G. The only height the Now Playing Column reserves above the pager
 * on `tabletLandscape` — a breathing band between the status bar and the artwork's top edge. The
 * header row, lux and header→pager spacer stay unreserved; this is the Column's top padding on
 * that posture (16dp verbatim off it). 8dp, the same number as [LANDSCAPE_SAFETY_MARGIN_DP], declared on its
 * own so the two knobs may diverge without either silently dragging the other.
 */
internal const val LANDSCAPE_TOP_BREATH_DP = 8f

/**
 * True iff a canvas is TABLET-LANDSCAPE for Lever A/B purposes
 * (a composite predicate with a structural `!embedded` lock): [isLandscapeShaped] on this composition's own measured
 * aspect, AND `dims.screenClass` is a tablet-width bucket (`XLarge`/`XXLarge`),
 * AND the composition is NOT the embedded Library pane. All three are
 * required — see [resolveNowPlayingBudget] KDoc for why `!embedded` is a
 * STRUCTURAL lock rather than a geometric one (the embedded pane can
 * satisfy the first two conditions on a sufficiently wide-short pane).
 */
internal fun isTabletLandscape(
    canvasHeightDp: Float,
    contentWidthDp: Float,
    dims: VoxDimensions,
    embedded: Boolean,
): Boolean =
    !embedded &&
        (dims.screenClass == VoxScreenClass.XLarge || dims.screenClass == VoxScreenClass.XXLarge) &&
        isLandscapeShaped(canvasHeightDp = canvasHeightDp, contentWidthDp = contentWidthDp)

/**
 * Resolve the inset-honest layout budget for one NowPlayingScreen composition.
 *
 * @param canvasHeightDp `BoxWithConstraints.maxHeight` in dp — post-inset canvas height.
 * @param contentWidthDp screen width minus 2× `voxDims.horizontalPadding`, in dp.
 * @param dims active [VoxDimensions] for the bucket (provides unscaled play/scrubber/skip sizes).
 * @param titleLineHeightDp from `MaterialTheme.typography.headlineSmall.lineHeight.toDp()` at composition.
 * @param artistLineHeightDp from `MaterialTheme.typography.bodyMedium.lineHeight.toDp()` at composition.
 * @param timesRowHeightDp from `MaterialTheme.typography.labelSmall.lineHeight.toDp()` at composition.
 * @param diagPanelHeightDp measured height of `TrackDiagnosticsPanel`; defaults to [DIAG_PANEL_HEIGHT_DEFAULT_DP].
 * @param headerHeightDp inline header height (default 28dp per [INLINE_HEADER_DP]).
 * @param embedded true iff this composition is the embedded Library two-pane
 *   player (`NowPlayingScreen(embedded = true)`). Structural exclusion from
 *   tablet-landscape treatment (see
 *   [isTabletLandscape]): the embedded pane can satisfy the geometric halves
 *   of the tablet-landscape predicate on a sufficiently wide-short pane, so
 *   the exclusion cannot be geometry-only. Default `false` leaves the arithmetic unchanged.
 *
 * **Lever A/B.** When
 * [isTabletLandscape] is true, a branch runs BEFORE the Tier-1 early
 * return below: Lever A solves at a single fixed [LANDSCAPE_CONTROL_SCALE]
 * (co-scaling the play cluster + scrubber) and, if that solve clears
 * `effectiveFloor`, returns it directly — recovering artwork height that
 * the landscape-shaped floor would otherwise leave on the table (Tier 2 never runs on tablet-landscape because
 * the touch-floor-derived `effectiveFloor` was always already cleared at full
 * control size). If Lever A's fixed-scale solve does NOT clear the floor (a
 * deficit canvas), control falls through to the EXISTING Tier-2/Tier-3
 * cascade below, unchanged — one added branch in the one function, not a
 * second cascade. Lever B (NowPlaying-local landscape
 * spacers, `LANDSCAPE_SPACER_SM_DP`/`LANDSCAPE_SPACER_XS_DP`) applies to
 * EVERY tier's solve on a tablet-landscape canvas, independent of which tier
 * wins — [ResolvedBudget.spacerSm]/[ResolvedBudget.spacerXs] carry the
 * resolved values for the six NowPlaying-local `Spacer()` sites
 * (`NowPlayingScreen.kt`) to consume. When [isTabletLandscape] is false, both
 * levers are inert: the resolved spacers equal `dims.spacerSm`/`dims.spacerXs`
 * VERBATIM and every comparison below is byte-identical to the untrimmed behavior
 * (a hard no-touch constraint on portrait/non-tablet-landscape).
 *
 * Tier cascade, **portrait-shaped canvas** ([isLandscapeShaped] false —
 * the plain width-floor arithmetic):
 *  - Tier 1: solve [artworkFraction] in [[ARTWORK_FLOOR], [ARTWORK_CEILING]] with full-size controls.
 *  - Tier 2: scale [playButtonSize] and [scrubberHeight] together by `s ∈ [SCALE_FLOOR, 1.0]`.
 *  - Tier 3: minimum config, `artworkFraction` pinned to [ARTWORK_FLOOR], `deficitWarning = true` + `Log.w`.
 *
 * Tier cascade, **landscape-shaped canvas** ([isLandscapeShaped] true): the width-anchored
 * floor is suppressed and replaced by the much smaller interaction-preserving
 * `touchFloorFraction = `[TOUCH_FLOOR_DP]` / contentWidthDp`, so:
 *  - Tier 1: a height-derived solve at/above `touchFloorFraction` is accepted directly,
 *    ceiling-clamped (the artwork renders at the maximum the canvas honestly permits —
 *    not a tuning knob — with `deficitWarning = false`).
 *  - Tier 2: control co-scaling still runs, but only to recover a canvas where Tier 1's
 *    solve was below `touchFloorFraction` (including negative, i.e. chrome alone exceeds
 *    the canvas) — never to chase the old width-anchored minimum, which doesn't apply
 *    here. A Tier-2 solve that recovers to at/above `touchFloorFraction` is likewise
 *    accepted honestly with `deficitWarning = false`.
 *  - Tier 3: reachable only when even [SCALE_FLOOR] control-scaling can't recover a
 *    solve at/above `touchFloorFraction` — `artworkFraction` is raised (never lowered) to exactly `touchFloorFraction` + `deficitWarning = true` + `Log.w`.
 *    Bounded overflow (at most `TOUCH_FLOOR_DP` minus the honest solve) is accepted so
 *    the artwork-anchored interaction surfaces (Cantor Obscura / Pipeline Peek / Charta
 *    Obscura) never collapse to an untappable sliver, including on the split-screen
 *    multi-window cohort (Android ignores `setRequestedOrientation` there) — see
 *    [TOUCH_FLOOR_DP] KDoc. `deficitWarning = true` honestly names the cell as
 *    genuinely deficient regardless.
 */
fun resolveNowPlayingBudget(
    canvasHeightDp: Float,
    contentWidthDp: Float,
    dims: VoxDimensions,
    titleLineHeightDp: Float,
    artistLineHeightDp: Float,
    timesRowHeightDp: Float,
    diagPanelHeightDp: Float = DIAG_PANEL_HEIGHT_DEFAULT_DP,
    headerHeightDp: Float = INLINE_HEADER_DP,
    embedded: Boolean = false,
): ResolvedBudget {
    // Axis-aware floor. `effectiveFloor` is the only axis-dependent value: portrait-shaped
    // canvases resolve it to the unamended ARTWORK_FLOOR, so every comparison below runs on
    // the width-anchored arithmetic. Landscape-shaped canvases resolve it to `touchFloorFraction`
    // — the 48dp Material touch-target minimum expressed as a fraction of contentWidthDp
    // — replacing the width-anchored 0.55 pin with the much smaller interaction-preserving
    // minimum (see TOUCH_FLOOR_DP KDoc).
    val landscapeShaped = isLandscapeShaped(canvasHeightDp = canvasHeightDp, contentWidthDp = contentWidthDp)
    val touchFloorFraction = if (contentWidthDp > 0f) TOUCH_FLOOR_DP / contentWidthDp else ARTWORK_FLOOR
    val effectiveFloor = if (landscapeShaped) touchFloorFraction else ARTWORK_FLOOR

    // Lever B. `tabletLandscape` composite predicate (structural `!embedded` lock, see
    // isTabletLandscape KDoc). Resolved spacers are trimmed ONLY on tabletLandscape;
    // otherwise they are `dims.spacerSm`/`dims.spacerXs` VERBATIM, so every comparison
    // below that reads them is unchanged off tabletLandscape.
    val tabletLandscape = isTabletLandscape(
        canvasHeightDp = canvasHeightDp,
        contentWidthDp = contentWidthDp,
        dims = dims,
        embedded = embedded,
    )
    val resolvedSpacerSmDp = if (tabletLandscape) LANDSCAPE_SPACER_SM_DP else dims.spacerSm.value
    val resolvedSpacerXsDp = if (tabletLandscape) LANDSCAPE_SPACER_XS_DP else dims.spacerXs.value
    // Lever G: on tabletLandscape the
    // header strip — outer top padding + inline header row + lux underline + the header→pager
    // spacer — is not reserved; only LANDSCAPE_TOP_BREATH_DP stands between the status bar and
    // the art. The screen floats the chevron and the overflow button over the pager Box, and
    // the rest of the strip goes to the artwork. Off the predicate the strip is the full
    // sum VERBATIM.
    val resolvedHeaderStripDp = headerStripDp(
        tabletLandscape = tabletLandscape,
        headerHeightDp = headerHeightDp,
        spacerSmDp = resolvedSpacerSmDp,
    )

    fun solve(controlScale: Float): Float = solveArtworkFraction(
        canvasHeightDp = canvasHeightDp,
        contentWidthDp = contentWidthDp,
        spacerSmDp = resolvedSpacerSmDp,
        spacerXsDp = resolvedSpacerXsDp,
        playButtonSizeDp = dims.playButtonSize.value,
        scrubberHeightDp = dims.scrubberHeight.value,
        titleLineHeightDp = titleLineHeightDp,
        artistLineHeightDp = artistLineHeightDp,
        timesRowHeightDp = timesRowHeightDp,
        diagPanelHeightDp = diagPanelHeightDp,
        headerStripDp = resolvedHeaderStripDp,
        controlScale = controlScale,
        safetyMarginDp = if (tabletLandscape) LANDSCAPE_SAFETY_MARGIN_DP else SAFETY_MARGIN_DP,
    )

    fun resolvedAt(controlScale: Float, fraction: Float, deficit: Boolean): ResolvedBudget = ResolvedBudget(
        artworkFraction = fraction.coerceAtMost(ARTWORK_CEILING),
        playButtonSize = (dims.playButtonSize.value * controlScale).dp,
        innerRingSize = (dims.innerRingSize.value * controlScale).dp,
        cogOrnamentSize = (dims.cogOrnamentSize.value * controlScale).dp,
        progressRingSize = (dims.progressRingSize.value * controlScale).dp,
        playIconSize = (dims.playIconSize.value * controlScale).dp,
        scrubberHeight = (dims.scrubberHeight.value * controlScale).dp,
        skipButtonSize = dims.skipButtonSize,
        skipIconSize = dims.skipIconSize,
        deficitWarning = deficit,
        spacerSm = resolvedSpacerSmDp.dp,
        spacerXs = resolvedSpacerXsDp.dp,
        tabletLandscape = tabletLandscape,
    )

    // Lever A — tabletLandscape-only branch, BEFORE the Tier-1 early return
    // (the touch-floor-derived effectiveFloor on tabletLandscape is so
    // small that Tier 1 at full control size always clears it, so the Tier-2 loop
    // below never ran, so the art had nothing to reach for). Tries a single fixed
    // LANDSCAPE_CONTROL_SCALE; if it clears effectiveFloor, wins outright. If not (a
    // deficit canvas), falls through unchanged to the existing Tier-1/2/3 cascade —
    // one added branch, not a second cascade.
    if (tabletLandscape) {
        val leverAFraction = solve(LANDSCAPE_CONTROL_SCALE)
        if (leverAFraction >= effectiveFloor) {
            return resolvedAt(LANDSCAPE_CONTROL_SCALE, leverAFraction, deficit = false)
        }
    }

    // Tier 1 — full-size controls. Off tabletLandscape this is the ONLY solve tried
    // before the early return. On tabletLandscape,
    // Lever A already tried and failed to clear the floor above — this is a deficit
    // canvas and Tier 1 at full size will also fail (larger controls, less room).
    val tier1Fraction = solve(1.0f)

    if (tier1Fraction >= effectiveFloor) {
        return ResolvedBudget(
            artworkFraction = tier1Fraction.coerceAtMost(ARTWORK_CEILING),
            playButtonSize = dims.playButtonSize,
            innerRingSize = dims.innerRingSize,
            cogOrnamentSize = dims.cogOrnamentSize,
            progressRingSize = dims.progressRingSize,
            playIconSize = dims.playIconSize,
            scrubberHeight = dims.scrubberHeight,
            skipButtonSize = dims.skipButtonSize,
            skipIconSize = dims.skipIconSize,
            deficitWarning = false,
            spacerSm = resolvedSpacerSmDp.dp,
            spacerXs = resolvedSpacerXsDp.dp,
            tabletLandscape = tabletLandscape,
        )
    }

    // Tier 2 — proportional co-scaling of playButton + scrubber (and play-button-cluster
    // internals). Steps `s` from 1.0 down in 0.05 increments; first `s` yielding
    // artworkFraction ≥ ARTWORK_FLOOR wins.
    var s = 1.0f
    while (s > SCALE_FLOOR) {
        s -= 0.05f
        val controlScale = s.coerceAtLeast(SCALE_FLOOR)
        val tier2Fraction = solve(controlScale)
        if (tier2Fraction >= effectiveFloor) {
            return resolvedAt(controlScale, tier2Fraction, deficit = false)
        }
        if (controlScale == SCALE_FLOOR) break
    }

    // Tier 3 — minimum config + observable deficit.
    Log.w(
        "NowPlayingBudget",
        "Tier 3 deficit: canvas=${canvasHeightDp}dp width=${contentWidthDp}dp " +
            "screenClass=${dims.screenClass} title=${titleLineHeightDp}dp " +
            "artist=${artistLineHeightDp}dp diag=${diagPanelHeightDp}dp header=${headerHeightDp}dp " +
            "landscapeShaped=$landscapeShaped tabletLandscape=$tabletLandscape",
    )
    return ResolvedBudget(
        // Portrait-shaped: the unamended width-anchored pin.
        // Landscape-shaped: raised to touchFloorFraction (48dp-equivalent) — bounded
        // overflow accepted so artwork-anchored interaction surfaces stay tappable on a
        // genuinely deficient canvas; NOT the overflowing 0.55-width pin, and NOT 0f
        // either.
        // .coerceAtMost(ARTWORK_CEILING) mirrors Tier 1/Tier 2's clamp for a uniform
        // envelope across all three tiers — floor could only
        // exceed ceiling at contentWidthDp < 48/0.86 ≈ 55.8dp, unreachable on any
        // documented window class (would require a sub-100×40dp screen).
        //
        // The EMBEDDED Library pane is portrait-shaped by aspect, so on a squat window
        // (VoxTablet 1024×600: canvas 463dp × 394dp, Large) the 0.55-width pin would demand
        // 217dp of art on a canvas with 94dp to give — the column would overflow, the art's
        // top sliding under the pane and the artist/format lines under the scrubber. On
        // `embedded` ONLY, Tier 3 derives to fit: the largest art the canvas holds with
        // every control at SCALE_FLOOR (the figure Tier 2's last step computed and
        // rejected), raised to touchFloorFraction where even that is under 48dp (the
        // landscape rule, sibling predicate). Off `embedded` — standalone portrait AND
        // standalone landscape — this expression is the plain effectiveFloor VERBATIM;
        // Tier 1 and Tier 2 are untouched, so `effectiveFloor` still decides whether the
        // cascade reaches this point at all (an embedded cell that fits is unchanged).
        // This is the one structural exception to the 0.55-width portrait pin
        // (Geometric Canon Amendment VI).
        artworkFraction = (if (embedded) solve(SCALE_FLOOR).coerceAtLeast(touchFloorFraction) else effectiveFloor)
            .coerceAtMost(ARTWORK_CEILING),
        playButtonSize = (dims.playButtonSize.value * SCALE_FLOOR).dp,
        innerRingSize = (dims.innerRingSize.value * SCALE_FLOOR).dp,
        cogOrnamentSize = (dims.cogOrnamentSize.value * SCALE_FLOOR).dp,
        progressRingSize = (dims.progressRingSize.value * SCALE_FLOOR).dp,
        playIconSize = (dims.playIconSize.value * SCALE_FLOOR).dp,
        scrubberHeight = (dims.scrubberHeight.value * SCALE_FLOOR).dp,
        skipButtonSize = dims.skipButtonSize,
        skipIconSize = dims.skipIconSize,
        deficitWarning = true,
        spacerSm = resolvedSpacerSmDp.dp,
        spacerXs = resolvedSpacerXsDp.dp,
        tabletLandscape = tabletLandscape,
    )
}

/**
 * Solve for the maximum artworkFraction that fits within the canvas given
 * a control-scale factor [controlScale] applied to playButton + scrubber.
 *
 * [spacerSmDp]/[spacerXsDp] are passed explicitly (Lever B) rather than read from `dims` internally, so tablet-landscape
 * compositions can supply the NowPlaying-local trimmed values while every
 * other caller passes `dims.spacerSm.value`/`dims.spacerXs.value` verbatim
 * (byte-identical to the untrimmed arithmetic).
 *
 * Pre-clamp result; caller clamps to [ARTWORK_CEILING]. Negative values mean
 * the canvas is too small even for floor-tier rendering.
 */
/**
 * Lever G: the reserved height above the pager. On
 * `tabletLandscape` only [LANDSCAPE_TOP_BREATH_DP] — the screen renders no header row, no lux
 * and no header→pager spacer, pads the Column's top by exactly that band, and floats the
 * collapse chevron and the overflow button in the pager Box's top corners at zero reserved
 * height. Off the predicate the strip is the full sum VERBATIM — `OUTER_VPAD_DP / 2 +
 * headerHeightDp + LUX_UNDERLINE_DP + spacerSmDp` — so every non-tablet-landscape solve is
 * byte-identical. `internal` so the budget test pins both arms by name.
 */
internal fun headerStripDp(tabletLandscape: Boolean, headerHeightDp: Float, spacerSmDp: Float): Float =
    if (tabletLandscape) LANDSCAPE_TOP_BREATH_DP
    else OUTER_VPAD_DP / 2f + headerHeightDp + LUX_UNDERLINE_DP + spacerSmDp

private fun solveArtworkFraction(
    canvasHeightDp: Float,
    contentWidthDp: Float,
    spacerSmDp: Float,
    spacerXsDp: Float,
    playButtonSizeDp: Float,
    scrubberHeightDp: Float,
    titleLineHeightDp: Float,
    artistLineHeightDp: Float,
    timesRowHeightDp: Float,
    diagPanelHeightDp: Float,
    headerStripDp: Float,
    controlScale: Float,
    safetyMarginDp: Float = SAFETY_MARGIN_DP,
): Float {
    val spacerSm = spacerSmDp
    val spacerXs = spacerXsDp
    val playButton = playButtonSizeDp * controlScale
    val scrubber = scrubberHeightDp * controlScale
    val titleArtistGap = 4f

    // Chrome OUTSIDE the pager weight(1f) box (top-down): the header strip, resolved by
    // [headerStripDp] — outer top padding (16) + header + lux + spacer (header→pager) off
    // tabletLandscape, the 8dp breathing band [LANDSCAPE_TOP_BREATH_DP] alone on it (Lever G).
    // Chrome BELOW the pager (top-down):
    //   spacer (pager→scrubber) + scrubber + times-row + spacer (scrubber→transport)
    //     + transport (playButton) + spacer (transport→bottom) + outer bottom padding (16)
    val chromeAbovePager = headerStripDp
    val chromeBelowPager =
        spacerXs + scrubber + timesRowHeightDp + spacerXs + playButton +
            spacerXs + OUTER_VPAD_DP / 2f
    val pagerBudget = canvasHeightDp - chromeAbovePager - chromeBelowPager

    // Pager-internal non-artwork content (top-down):
    //   artwork + spacerSm (artwork→title) + title + 4dp gap + artist + diagPanel
    val pagerNonArtwork =
        spacerSm + titleLineHeightDp + titleArtistGap + artistLineHeightDp + diagPanelHeightDp

    val maxArtworkHeight = pagerBudget - pagerNonArtwork - safetyMarginDp
    if (maxArtworkHeight <= 0f) return -1f
    return maxArtworkHeight / contentWidthDp
}

/**
 * CompositionLocal carrying the resolved NowPlayingScreen layout budget for the
 * current composition. Provided by `NowPlayingScreen`'s `BoxWithConstraints`
 * wrapper after `resolveNowPlayingBudget(...)` runs; consumed by private helpers
 * (`TransportControls`, `ElegantSlider`) for play-button-cluster + scrubber sizing.
 *
 * Erroring default catches accidental consumption outside `NowPlayingScreen` —
 * if this fires it means a helper was reused on a screen that didn't provide
 * the budget; the caller must wrap in `CompositionLocalProvider(LocalNowPlayingBudget provides ...)`.
 */
val LocalNowPlayingBudget = compositionLocalOf<ResolvedBudget> {
    error("LocalNowPlayingBudget not provided. NowPlayingScreen wraps content in CompositionLocalProvider after resolveNowPlayingBudget(); helpers consuming this value must be invoked within that scope.")
}
