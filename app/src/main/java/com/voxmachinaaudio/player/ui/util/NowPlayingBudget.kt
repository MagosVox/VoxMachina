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
 * — same constants, same comparisons.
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
     * Computed artwork width fraction: the ONE carrier of the cover's size (the cover sites, the
     * queue scale and both pages read it). It is [coverFraction] of the room the measured title
     * block leaves under the pager (no safety margin), clamped between the branch's floor and
     * [ARTWORK_CEILING]; the tier and control-scale decisions still keep [SAFETY_MARGIN_DP]. On a
     * portrait-shaped canvas, in
     * `[ARTWORK_FLOOR, ARTWORK_CEILING]`. On a landscape-shaped canvas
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
    /**
     * True iff Tier 3 fired; the cell is logged via Log.w. There the cover is the larger of the room left at [SCALE_FLOOR]
     * and the branch's floor, so where the floor wins the title block can clip: the flag names a genuinely
     * deficient canvas, it does not promise the block fits.
     */
    val deficitWarning: Boolean,
    /**
     * The gap above and below the artwork: header→art (off tablet-landscape, where the
     * header strip is [LANDSCAPE_TOP_BREATH_DP]) and, as a minimum, art→title on every page. A budget
     * field, not a `VoxDimensions` spacer token: [ART_GAP_DP] in every bucket and posture.
     */
    val artGap: Dp,
    /**
     * Resolved `spacerXs` for the three NowPlaying-local spacer sites that read it (Lever B).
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

/**
 * Aesthetic ceiling — DOCTRINAL per the Geometric Canon. 1.0: the artwork may fill the full
 * content width, so a canvas with the height to spare puts the cover's sides on the content
 * margins.
 */
internal const val ARTWORK_CEILING = 1.0f

/**
 * The gap above and below the artwork, dp, in every bucket and posture (carried on the
 * budget as [ResolvedBudget.artGap]). Header→art is reserved in [headerStripDp] (off
 * tablet-landscape); art→title is the MINIMUM gap, reserved in the pager-internal term: where the
 * content width stops the cover first, the room left opens between the cover and the title.
 */
internal const val ART_GAP_DP = 8f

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
 * Budget-arithmetic slack on the tier and control-scale decisions ONLY (it no longer sizes the cover).
 *
 * The text the budget reads is the real rendered height of each line (see [NowPlayingTextHeights],
 * measured by the screen with the styles the lines draw with, Material3's `Trim.None` padding
 * included), so the slack no longer absorbs text overhang. It keeps the cascade's decisions
 * (which control scale, whether Tier 2 or 3 fires) on the conservative side, as calibrated from
 * screenshot regression on Compact-Short; the cover itself is sized by [coverFraction] from the
 * room the measured block leaves, without it.
 */
internal const val SAFETY_MARGIN_DP = 20f

/**
 * The top inset of the Now Playing column above the header row, off tablet landscape (on it the
 * column's top is [LANDSCAPE_TOP_BREATH_DP]). Also the distance of the header buttons from the
 * top and from their screen side. The screen's column top padding reads this constant.
 */
internal const val HEADER_TOP_INSET_DP = 8f

/**
 * The bottom padding of the Now Playing column. The landscape transport drop
 * (`LANDSCAPE_TRANSPORT_DROP`) spends the same figure. The screen's column bottom padding reads
 * this constant.
 */
internal const val OUTER_BOTTOM_PAD_DP = 16f

/** The gap between the title and the artist line (`TrackTitleArtistPanel`). */
internal const val TITLE_ARTIST_GAP_DP = 4f

/** The spacer above the fidelity readout's first line (`TrackDiagnosticsPanel`). */
internal const val READOUT_TOP_SPACER_DP = 8f

/** The spacer between the readout's format line and its badge line (`TrackDiagnosticsPanel`). */
internal const val READOUT_LINE_GAP_DP = 4f

/**
 * The readout's minimum height: its real populated height at font scale 1.0 (8 + 16 + 4 + 16).
 * `TrackDiagnosticsPanel` reads it as its `heightIn(min)`, the edge page reserves it, and the
 * budget models the readout as the larger of this and its measured lines.
 */
internal const val READOUT_MIN_DP = 44f

/** The gap between the seek box and the times row (`ElegantSlider`). */
internal const val TIMES_ROW_GAP_DP = 4f

/** Lux underline sibling Box height (registry.H5). */
internal const val LUX_UNDERLINE_DP = 1f

/** Inline header row height (registry.H1 narrow exception: the 28dp header buttons). */
internal const val INLINE_HEADER_DP = 28f

/**
 * The real rendered height, in dp, of each line in the title block and of the times row, each a
 * single line laid out against the content width with the exact style the line draws with. The
 * screen measures them in composition (`rememberTextMeasurer`); the budget never guesses them.
 *
 * @property titleDp the title line.
 * @property artistDp the artist line (its room is reserved even when a track has no artist).
 * @property readoutLineDp one format line of the fidelity readout.
 * @property badgeDp the readout's badge line (the larger of the plain and the monospace badge).
 * @property timesRowDp the times row's text line under the seek box; the [TIMES_ROW_GAP_DP] above it is added where the
 *   room is computed, not in this figure.
 */
data class NowPlayingTextHeights(
    val titleDp: Float,
    val artistDp: Float,
    val readoutLineDp: Float,
    val badgeDp: Float,
    val timesRowDp: Float,
) {
    /** The readout's height: its measured lines, never under [READOUT_MIN_DP]. */
    val readoutDp: Float
        get() = maxOf(READOUT_MIN_DP, READOUT_TOP_SPACER_DP + readoutLineDp + READOUT_LINE_GAP_DP + badgeDp)

    /** The title block under the artwork's gap: title, gap, artist slot and readout. */
    val blockDp: Float
        get() = titleDp + TITLE_ARTIST_GAP_DP + artistDp + readoutDp
}

/**
 * The cover fraction of the content width: the room the measured block leaves, never under
 * [floorFraction] and never over [ARTWORK_CEILING]. Pure; the one rule every tier's return uses.
 *
 * @param roomDp the pager height less the measured block and the art gap (no safety margin).
 * @param floorFraction the branch's own floor as a width fraction (the width floor, or the touch floor).
 */
internal fun coverFraction(roomDp: Float, floorFraction: Float, contentWidthDp: Float): Float {
    if (contentWidthDp <= 0f) return floorFraction.coerceAtMost(ARTWORK_CEILING)
    return maxOf(roomDp / contentWidthDp, floorFraction).coerceAtMost(ARTWORK_CEILING)
}

// ONE canonical source for the system-inset and tablet-Scaffold-chrome figures
// the `test`/`screenshotTest` files share. `internal const val` here, beside
// [SYSTEM_INSET_GESTURE_DP], is consumed unqualified by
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
 * Tablet-landscape budget slack (Lever C). Replaces [SAFETY_MARGIN_DP] (20) in the tier and
 * control-scale decisions ONLY on the tablet-landscape predicate (the cover itself takes the
 * measured room without either margin). Off the predicate the decisions use
 * [SAFETY_MARGIN_DP] verbatim — the guard is the `tabletLandscape` ternary
 * in the `solve()` closure of [resolveNowPlayingBudget], its sole use.
 */
internal const val LANDSCAPE_SAFETY_MARGIN_DP = 8f

/** Tablet-landscape trimmed `spacerXs` (Lever B; unamended value 10dp). */
internal const val LANDSCAPE_SPACER_XS_DP = 6f

/**
 * Lever G. The only height the Now Playing Column reserves above the pager
 * on `tabletLandscape` — a breathing band between the status bar and the artwork's top edge. The
 * header row, lux and header→pager spacer stay unreserved; this is the Column's top padding on
 * that posture ([HEADER_TOP_INSET_DP] off it). 8dp, the same number as [LANDSCAPE_SAFETY_MARGIN_DP], declared on its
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
 * @param text the real rendered height of each line in the title block (title, artist, the readout's
 *   format and badge lines) and of the times row, measured by the screen in composition with the
 *   styles the lines draw with ([NowPlayingTextHeights]). The block is arithmetic from these and the
 *   code's real spacers; the cover takes the room the block leaves ([coverFraction]).
 * @param headerHeightDp inline header height (default 28dp per [INLINE_HEADER_DP]); the embedded pane draws no header
 *   row and passes 0.
 * @param sleepTimerActive true while the sleep-timer countdown row shows under the transport. The row reduces ONLY the
 *   cover's room: the tier cascade and the control scale are judged without it, so the controls are identical with and
 *   without a timer. While it shows the cover is the room less the row ([sleepTimerRowDp]), clamped to the width
 *   ceiling and to zero, and it may go below the branch's floor rather than let the block clip. The cover therefore
 *   gives up the row's height where the room limits it; where the width ceiling caps it, the slack under the ceiling
 *   absorbs the row first and the cover shrinks only by what the slack cannot absorb.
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
 * second cascade. Lever B (the NowPlaying-local landscape
 * spacer, `LANDSCAPE_SPACER_XS_DP`) applies to
 * EVERY tier's solve on a tablet-landscape canvas, independent of which tier
 * wins — [ResolvedBudget.spacerXs] carries the resolved value for the
 * NowPlaying-local `Spacer()` sites (`NowPlayingScreen.kt`) to consume. When
 * [isTabletLandscape] is false the lever is inert: the resolved spacer equals
 * `dims.spacerXs` VERBATIM. The art gap ([ResolvedBudget.artGap], [ART_GAP_DP]) is
 * not a lever: it is the same 8dp in every bucket and posture.
 *
 * Tier cascade, **portrait-shaped canvas** ([isLandscapeShaped] false —
 * the plain width-floor arithmetic):
 *  - Tier 1: solve [artworkFraction] in [[ARTWORK_FLOOR], [ARTWORK_CEILING]] with full-size controls.
 *  - Tier 2: scale [playButtonSize] and [scrubberHeight] together by `s ∈ [SCALE_FLOOR, 1.0]`.
 *  - Tier 3: minimum config, `artworkFraction` the larger of the room left at [SCALE_FLOOR] and [ARTWORK_FLOOR] (the
 *    floor wins where the room is smaller, and the block can clip there), `deficitWarning = true` + `Log.w`.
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
 *    solve at/above `touchFloorFraction` — `artworkFraction` is the larger of the room left at [SCALE_FLOOR] and
 *    `touchFloorFraction` (raised, never lowered, to the floor where the room is smaller) + `deficitWarning = true` + `Log.w`.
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
    text: NowPlayingTextHeights,
    headerHeightDp: Float = INLINE_HEADER_DP,
    sleepTimerActive: Boolean = false,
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
    // isTabletLandscape KDoc). The resolved `spacerXs` is trimmed ONLY on tabletLandscape;
    // otherwise it is `dims.spacerXs` VERBATIM, so every comparison below that reads it
    // is unchanged off tabletLandscape.
    val tabletLandscape = isTabletLandscape(
        canvasHeightDp = canvasHeightDp,
        contentWidthDp = contentWidthDp,
        dims = dims,
        embedded = embedded,
    )
    val resolvedSpacerXsDp = if (tabletLandscape) LANDSCAPE_SPACER_XS_DP else dims.spacerXs.value
    // Lever G: on tabletLandscape the
    // header strip — outer top padding + inline header row + lux underline + the header→pager
    // spacer — is not reserved; only LANDSCAPE_TOP_BREATH_DP stands between the status bar and
    // the art. The screen floats the chevron and the overflow button over the pager Box, and
    // the rest of the strip goes to the artwork. Off the predicate the strip is the full
    // sum, closed by [ART_GAP_DP].
    val resolvedHeaderStripDp = headerStripDp(
        tabletLandscape = tabletLandscape,
        headerHeightDp = headerHeightDp,
        artGapDp = ART_GAP_DP,
    )

    // The room the measured block leaves the cover at a control scale, WITHOUT the safety margin
    // (negative when the canvas cannot hold the block). The cover is `coverFraction` of this. The sleep-timer row is
    // not in it: the tier and control-scale decisions never see the row.
    fun room(controlScale: Float): Float = pagerRoomDp(
        canvasHeightDp = canvasHeightDp,
        artGapDp = ART_GAP_DP,
        spacerXsDp = resolvedSpacerXsDp,
        playButtonSizeDp = dims.playButtonSize.value,
        scrubberHeightDp = dims.scrubberHeight.value,
        text = text,
        headerStripDp = resolvedHeaderStripDp,
        controlScale = controlScale,
    )

    // The tier and control-scale decisions: the room less the safety margin, as a width fraction
    // (-1 when nothing is left), exactly as the cascade has always judged it.
    fun solve(controlScale: Float): Float {
        val margin = if (tabletLandscape) LANDSCAPE_SAFETY_MARGIN_DP else SAFETY_MARGIN_DP
        val maxArtworkHeight = room(controlScale) - margin
        return if (maxArtworkHeight <= 0f) -1f else maxArtworkHeight / contentWidthDp
    }

    // The cover at a control scale: the room clamped between the branch's own floor and the ceiling. While the
    // sleep-timer row shows, the cover alone gives up the row: the room less the row, clamped to the ceiling and to
    // zero, with no floor, so it may go below the floor rather than let the block clip.
    fun cover(controlScale: Float, floorFraction: Float): Float =
        if (sleepTimerActive) {
            coverFraction(
                room(controlScale) - sleepTimerRowDp(text.readoutLineDp, dims.spacerXs.value),
                0f,
                contentWidthDp,
            )
        } else {
            coverFraction(room(controlScale), floorFraction, contentWidthDp)
        }

    fun resolvedAt(controlScale: Float, deficit: Boolean): ResolvedBudget = ResolvedBudget(
        artworkFraction = cover(controlScale, effectiveFloor),
        playButtonSize = (dims.playButtonSize.value * controlScale).dp,
        innerRingSize = (dims.innerRingSize.value * controlScale).dp,
        cogOrnamentSize = (dims.cogOrnamentSize.value * controlScale).dp,
        progressRingSize = (dims.progressRingSize.value * controlScale).dp,
        playIconSize = (dims.playIconSize.value * controlScale).dp,
        scrubberHeight = (dims.scrubberHeight.value * controlScale).dp,
        skipButtonSize = dims.skipButtonSize,
        skipIconSize = dims.skipIconSize,
        deficitWarning = deficit,
        artGap = ART_GAP_DP.dp,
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
            return resolvedAt(LANDSCAPE_CONTROL_SCALE, deficit = false)
        }
    }

    // Tier 1 — full-size controls. Off tabletLandscape this is the ONLY solve tried
    // before the early return. On tabletLandscape,
    // Lever A already tried and failed to clear the floor above — this is a deficit
    // canvas and Tier 1 at full size will also fail (larger controls, less room).
    val tier1Fraction = solve(1.0f)

    if (tier1Fraction >= effectiveFloor) {
        return ResolvedBudget(
            artworkFraction = cover(1.0f, effectiveFloor),
            playButtonSize = dims.playButtonSize,
            innerRingSize = dims.innerRingSize,
            cogOrnamentSize = dims.cogOrnamentSize,
            progressRingSize = dims.progressRingSize,
            playIconSize = dims.playIconSize,
            scrubberHeight = dims.scrubberHeight,
            skipButtonSize = dims.skipButtonSize,
            skipIconSize = dims.skipIconSize,
            deficitWarning = false,
            artGap = ART_GAP_DP.dp,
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
            return resolvedAt(controlScale, deficit = false)
        }
        if (controlScale == SCALE_FLOOR) break
    }

    // Tier 3 — minimum config + observable deficit.
    Log.w(
        "NowPlayingBudget",
        "Tier 3 deficit: canvas=${canvasHeightDp}dp width=${contentWidthDp}dp " +
            "screenClass=${dims.screenClass} title=${text.titleDp}dp " +
            "artist=${text.artistDp}dp readout=${text.readoutDp}dp header=${headerHeightDp}dp " +
            "landscapeShaped=$landscapeShaped tabletLandscape=$tabletLandscape",
    )
    return ResolvedBudget(
        // The cover is the room at SCALE_FLOOR clamped between this branch's floor and the ceiling
        // (the same rule as Tier 1 and Tier 2). Portrait-shaped: the unamended width-anchored
        // floor. Landscape-shaped: touchFloorFraction (48dp-equivalent) — bounded overflow
        // accepted so artwork-anchored interaction surfaces stay tappable on a genuinely
        // deficient canvas; NOT the overflowing 0.55-width pin, and NOT 0f either. The ceiling
        // clamp: a floor could only exceed it at contentWidthDp < 48dp, unreachable on any
        // documented window class (would require a sub-100×40dp screen).
        //
        // The EMBEDDED Library pane is portrait-shaped by aspect, so on a squat window
        // (VoxTablet 1024×600: canvas 463dp × 394dp, Large) the 0.55-width pin would demand
        // 217dp of art on a canvas with 94dp to give — the column would overflow, the art's
        // top sliding under the pane and the artist/format lines under the scrubber. On
        // `embedded` ONLY, Tier 3 derives to fit: the floor is touchFloorFraction, so the cover
        // is the largest art the canvas holds with every control at SCALE_FLOOR (the room Tier
        // 2's last step computed and rejected), raised to touchFloorFraction where even that is
        // under 48dp (the landscape rule, sibling predicate). Off `embedded` — standalone
        // portrait AND standalone landscape — the floor is the plain effectiveFloor; Tier 1
        // and Tier 2 are untouched, so `effectiveFloor` still decides whether the cascade
        // reaches this point at all (an embedded cell that fits is unchanged). This is the
        // one structural exception to the 0.55-width portrait pin (Geometric Canon
        // Amendment VI).
        artworkFraction = cover(SCALE_FLOOR, if (embedded) touchFloorFraction else effectiveFloor),
        playButtonSize = (dims.playButtonSize.value * SCALE_FLOOR).dp,
        innerRingSize = (dims.innerRingSize.value * SCALE_FLOOR).dp,
        cogOrnamentSize = (dims.cogOrnamentSize.value * SCALE_FLOOR).dp,
        progressRingSize = (dims.progressRingSize.value * SCALE_FLOOR).dp,
        playIconSize = (dims.playIconSize.value * SCALE_FLOOR).dp,
        scrubberHeight = (dims.scrubberHeight.value * SCALE_FLOOR).dp,
        skipButtonSize = dims.skipButtonSize,
        skipIconSize = dims.skipIconSize,
        deficitWarning = true,
        artGap = ART_GAP_DP.dp,
        spacerXs = resolvedSpacerXsDp.dp,
        tabletLandscape = tabletLandscape,
    )
}

/**
 * Lever G: the reserved height above the pager. On
 * `tabletLandscape` only [LANDSCAPE_TOP_BREATH_DP] — the screen renders no header row, no lux
 * and no header→pager spacer, pads the Column's top by exactly that band, and floats the
 * collapse chevron and the overflow button in the pager Box's top corners at zero reserved
 * height. Off the predicate the strip is the full sum VERBATIM — `HEADER_TOP_INSET_DP +
 * headerHeightDp + LUX_UNDERLINE_DP + artGapDp`. `internal` so the budget test pins both arms by name.
 */
internal fun headerStripDp(tabletLandscape: Boolean, headerHeightDp: Float, artGapDp: Float): Float =
    if (tabletLandscape) LANDSCAPE_TOP_BREATH_DP
    else HEADER_TOP_INSET_DP + headerHeightDp + LUX_UNDERLINE_DP + artGapDp

/**
 * The height of the sleep-timer countdown row under the transport, in dp: its one `labelSmall` line ([labelLineDp],
 * the measured readout line) between two vertical paddings of the bucket's `spacerXs` ([spacerXsDp], the dims value:
 * the row does not take the tablet-landscape trim), never under the [TOUCH_FLOOR_DP] touch floor its
 * `minimumInteractiveComponentSize` enforces.
 */
internal fun sleepTimerRowDp(labelLineDp: Float, spacerXsDp: Float): Float =
    maxOf(TOUCH_FLOOR_DP, labelLineDp + 2f * spacerXsDp)

/**
 * The height left for the cover, in dp, at a control scale [controlScale] applied to playButton + scrubber,
 * with NO safety margin: the pager's height less the measured title block and the art gap. Negative when the
 * canvas cannot hold the block. The caller turns it into a cover fraction ([coverFraction]) and judges the tier
 * decisions on it less [SAFETY_MARGIN_DP].
 *
 * [artGapDp] is the gap above and below the artwork ([ART_GAP_DP]); [spacerXsDp] is passed
 * explicitly (Lever B) rather than read from `dims` internally, so tablet-landscape
 * compositions can supply the NowPlaying-local trimmed value while every
 * other caller passes `dims.spacerXs.value` verbatim.
 * The sleep-timer row is not counted here: it reduces only the cover (see [resolveNowPlayingBudget]).
 */
private fun pagerRoomDp(
    canvasHeightDp: Float,
    artGapDp: Float,
    spacerXsDp: Float,
    playButtonSizeDp: Float,
    scrubberHeightDp: Float,
    text: NowPlayingTextHeights,
    headerStripDp: Float,
    controlScale: Float,
): Float {
    val playButton = playButtonSizeDp * controlScale
    val scrubber = scrubberHeightDp * controlScale

    // Chrome OUTSIDE the pager weight(1f) box (top-down): the header strip, resolved by
    // [headerStripDp] — the top inset ([HEADER_TOP_INSET_DP]) + header + lux + art gap (header→pager) off
    // tabletLandscape, the 8dp breathing band [LANDSCAPE_TOP_BREATH_DP] alone on it (Lever G).
    // Chrome BELOW the pager (top-down):
    //   spacer (pager→scrubber) + scrubber + gap + times-row + spacer (scrubber→transport)
    //     + transport (playButton) + spacer (transport→bottom)
    //     + outer bottom padding
    val chromeAbovePager = headerStripDp
    val chromeBelowPager =
        spacerXsDp + scrubber + TIMES_ROW_GAP_DP + text.timesRowDp + spacerXsDp + playButton +
            spacerXsDp + OUTER_BOTTOM_PAD_DP
    val pagerBudget = canvasHeightDp - chromeAbovePager - chromeBelowPager

    // Pager-internal non-artwork content (top-down), measured:
    //   artwork + artGap (artwork→title) + title + gap + artist slot + readout
    // The artist slot is always reserved, so a track with no artist changes nothing.
    val pagerNonArtwork = artGapDp + text.blockDp
    return pagerBudget - pagerNonArtwork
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
