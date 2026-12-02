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

import android.util.Log
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.width
import androidx.compose.material3.VerticalDivider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.voxmachinaaudio.player.ui.theme.DimWhite
import com.voxmachinaaudio.player.ui.util.LocalVoxDimensions
import com.voxmachinaaudio.player.ui.util.VoxDimensions
import com.voxmachinaaudio.player.ui.util.VoxOrientation

/**
 * The generic two-pane host. Built on the measure-then-derive idiom
 * (`NowPlayingBudget.kt`: own [BoxWithConstraints] → pure derive function → provider);
 * `material3-adaptive` is NOT a dependency.
 *
 * Window-width branch only: wide → `[left | divider | right]` at a per-screen
 * named split fraction ([TwoPaneSpec]); narrow → single pane, left content
 * only. Selection state / back-suppression live at destinations,
 * NOT in this host.
 */


/** Width, in dp, reserved for the [VerticalDivider] between panes. */
internal const val TWO_PANE_DIVIDER_WIDTH_DP = 1f

/**
 * Per-screen two-pane configuration.
 *
 * @param splitFraction fraction of the window width allotted to the LEFT
 *   pane before the divider (e.g. 0.56f = left pane gets 56% of the window).
 * @param minLeftPaneDp minimum LEFT pane width below which the host collapses
 *   to [TwoPaneDecision.SinglePane]. Proposed floor: 360dp, tunable once real screen content is measured on-device.
 * @param minRightPaneDp minimum RIGHT pane width below which the host
 *   collapses. Proposed floor: 320dp, tunable.
 * @param maxPaneWidthEnvelopeDp the ceiling: a pane resolving wider than
 *   this is NOT covered by "phone-calibrated values scale correctly for
 *   free" and needs re-tuning. The
 *   host does not clamp to this value — it only logs (`checkPaneEnvelope`).
 *   Default 720dp.
 */
data class TwoPaneSpec(
    val splitFraction: Float,
    val minLeftPaneDp: Dp,
    val minRightPaneDp: Dp,
    val maxPaneWidthEnvelopeDp: Dp = 720.dp,
) {
    init {
        require(splitFraction > 0f && splitFraction < 1f) {
            "splitFraction ($splitFraction) must be in (0, 1) — a spec at or " +
                "beyond either bound would starve one pane entirely."
        }
        require(minLeftPaneDp.value > 0f && minRightPaneDp.value > 0f) {
            "Pane minimums must be positive (minLeftPaneDp=$minLeftPaneDp, " +
                "minRightPaneDp=$minRightPaneDp)."
        }
    }
}

/**
 * Per-screen split specs, homed in one place.
 *
 * Minimum pane widths are a single proposed floor (360dp left / 320dp right)
 * across all four screens — tunable on-device once real screen content (Playlists
 * detail, Library browse, DSP control desk, Settings sections) is measured inside
 * a pane; nothing here is a settled aesthetic value.
 *
 * Split-fraction provenance differs per spec — NOT all four are settled values:
 *  - [Library] (~0.56) — ~56/44 split, settled.
 *  - [Playlists] (0.50) — settled.
 *  - [Dsp] (0.50) — settled: 0.50 matches the Playlists split and brings the 1280dp
 *    right pane down to 640dp, inside the 720dp envelope.
 *  - [Settings] (0.50) — PLACEHOLDER, pending on-device tuning, same "tunable, not
 *    settled" footing as the pane-minimum floors above; do not cite this
 *    fraction as settled until that tuning pass.
 */
object TwoPaneSpecs {
    val Library = TwoPaneSpec(splitFraction = 0.56f, minLeftPaneDp = 360.dp, minRightPaneDp = 320.dp)
    val Playlists = TwoPaneSpec(splitFraction = 0.50f, minLeftPaneDp = 360.dp, minRightPaneDp = 320.dp)
    val Dsp = TwoPaneSpec(splitFraction = 0.50f, minLeftPaneDp = 360.dp, minRightPaneDp = 320.dp)
    val Settings = TwoPaneSpec(splitFraction = 0.50f, minLeftPaneDp = 360.dp, minRightPaneDp = 320.dp)

    /**
     * The enrichment review queue↔detail master/detail
     * (LEFT = `EnrichmentReviewQueueScreen`, RIGHT = `EnrichmentVerdictDetailScreen`
     * for the selected song, or the select-a-song placeholder). Mirrors the
     * Playlists selection-lift shape.
     * **PLACEHOLDER split/floors** — same "tunable, not settled" footing as
     * [Settings]: 0.50 + the shared 360/320 floors, pending on-device tuning;
     * do not cite this fraction as settled.
     */
    val EnrichmentReview = TwoPaneSpec(splitFraction = 0.50f, minLeftPaneDp = 360.dp, minRightPaneDp = 320.dp)

    /**
     * The Discogs review queue↔detail master/detail pair (LEFT =
     * `DiscogsReviewQueueScreen`, RIGHT = `DiscogsVerdictDetailScreen` for
     * the selected song, or the select-a-song placeholder). Mirrors
     * [EnrichmentReview] verbatim — same PLACEHOLDER split/floors footing
     * (not yet tuned on-device).
     */
    val DiscogsReview = TwoPaneSpec(splitFraction = 0.50f, minLeftPaneDp = 360.dp, minRightPaneDp = 320.dp)

    /**
     * Codex Machina and Codex Heretika's
     * landscape shape: a narrow TOC pane (entry titles only) beside the codex
     * rendered as one continuous book. 0.30 leaves the LEFT pane ~384dp at 1280dp
     * (a title list, not a control desk — narrower than every other spec) and the
     * RIGHT pane ~890dp, comfortably inside which `readingColumnMaxWidth` (640dp)
     * binds. Floors (260dp left / 360dp right) are sized for a title list on the
     * left and a reading column on the right, distinct from the 360/320 floor
     * pair used by every other spec above. Tunable, same footing as the
     * other specs' floors — not yet on-device-measured.
     */
    val CodexToc = TwoPaneSpec(splitFraction = 0.30f, minLeftPaneDp = 260.dp, minRightPaneDp = 360.dp)
}

/** Identifies which pane was clamped to its spec floor in a [TwoPaneDecision.TwoPane]. */
enum class ClampedPane { Left, Right }

/** Result of [decideTwoPane] — pure, no Compose dependency. */
sealed class TwoPaneDecision {
    /** Collapse to a single pane — only the left/primary content renders. */
    data object SinglePane : TwoPaneDecision()

    /**
     * Render both panes.
     *
     * When [clampedPane] is `null`, both panes resolve at the spec's fraction
     * verbatim — [leftWidthFraction] applies directly.
     *
     * When [clampedPane] is non-null, the fraction-derived width for that pane
     * fell below its spec floor, but the window can still fit BOTH floors plus
     * the divider — so the fraction yields: [clampedPane] is pinned to its
     * floor width and the other pane absorbs the remainder. In this case
     * [leftWidthFraction] is informational only (the fraction that was
     * displaced) and is NOT used to size either pane; the host resolves
     * concrete widths from the specs' floor values at render time.
     */
    data class TwoPane(
        val leftWidthFraction: Float,
        val clampedPane: ClampedPane? = null,
    ) : TwoPaneDecision()
}

/**
 * Pure decision function: given the window width and a screen's [TwoPaneSpec],
 * decide whether to render two panes at the fraction, render two panes with
 * the deficient pane clamped to its floor, or collapse to one.
 *
 * Clamp-to-floors: a fraction split is a
 * COSMETIC preference, not a structural constraint; a pane floor is the
 * structural constraint. So:
 *  (a) both fraction-derived panes clear their floors → [TwoPaneDecision.TwoPane]
 *      at the fraction, unchanged.
 *  (b) one fraction-derived pane falls below its floor, but the window is
 *      still wide enough to hold BOTH floors plus the divider
 *      (`windowWidthDp >= minLeftPaneDp + minRightPaneDp + dividerWidth`) →
 *      [TwoPaneDecision.TwoPane] with the deficient pane CLAMPED to its floor;
 *      the other pane absorbs the remainder. The fraction yields to the
 *      floors, so a narrow flagship fraction (e.g. Dsp's 0.42) does not force-collapse a window that could physically hold two panes.
 *  (c) the window cannot fit both floors plus the divider at all →
 *      [TwoPaneDecision.SinglePane]. This is the floor-forced necessity
 *      collapse — with the current 360dp/320dp floors this band is
 *      `windowWidthDp < 681dp`, uniform across every named spec (the floors,
 *      not the fraction, decide the collapse boundary).
 *
 * This is the INV-2c collapse path: a resizable window, a small multi-window
 * split, or a narrow XLarge canvas near the 600dp floor all resolve here — by
 * construction, not by a separate code path.
 *
 * `windowWidthDp` is an `Int` (the call site truncates the measured `Dp` via
 * `.value.toInt()`) — this is INTENTIONAL, not a precision bug.
 * The decision boundaries here are floor comparisons
 * at whole-dp granularity; sub-dp fractional width can only ever nudge a
 * decision at a boundary that is already a hairline case, and truncating
 * (rather than rounding) is the conservative direction — it never reports a
 * pane as fitting a floor by less than a full dp. Actual pane RENDER widths
 * are sized separately in [TwoPaneHost] from the un-truncated `Dp` (`maxWidth`),
 * so no rendering precision is lost — only the branch decision uses the
 * truncated Int.
 */
fun decideTwoPane(windowWidthDp: Int, spec: TwoPaneSpec): TwoPaneDecision {
    val dividerHalfDp = TWO_PANE_DIVIDER_WIDTH_DP / 2f
    val fractionLeftDp = windowWidthDp * spec.splitFraction - dividerHalfDp
    val fractionRightDp = windowWidthDp * (1f - spec.splitFraction) - dividerHalfDp
    val minLeft = spec.minLeftPaneDp.value
    val minRight = spec.minRightPaneDp.value

    if (fractionLeftDp >= minLeft && fractionRightDp >= minRight) {
        return TwoPaneDecision.TwoPane(spec.splitFraction)
    }

    val canFitBothFloors = windowWidthDp >= minLeft + minRight + TWO_PANE_DIVIDER_WIDTH_DP
    if (!canFitBothFloors) {
        return TwoPaneDecision.SinglePane
    }

    return if (fractionLeftDp < minLeft) {
        TwoPaneDecision.TwoPane(spec.splitFraction, ClampedPane.Left)
    } else {
        TwoPaneDecision.TwoPane(spec.splitFraction, ClampedPane.Right)
    }
}


private const val TAG = "TwoPaneHost"

/**
 * The generic two-pane host.
 *
 * Measures its own width/height via [BoxWithConstraints] (measure-then-derive,
 * `NowPlayingBudget.kt` idiom), runs [decideTwoPane], then renders:
 *  - narrow: [left] only, no Row/divider wrapper — INV-2a zero-delta.
 *  - wide: `Row [ left | VerticalDivider | right ]` at the spec's fraction.
 *
 * Each pane re-provides [LocalVoxDimensions] scoped to its own measured width ×
 * the host's height (extends the `LocalNowPlayingBudget` idiom;
 * the silent [VoxDimensions.Default] stays untouched, this provider is
 * NEVER erroring). [orientation] is the WINDOW's [VoxOrientation] — passed by
 * the caller (root-derived, e.g. `MainActivity`'s `voxOrientationFor` result),
 * NOT re-derived here; the host has no `LocalConfiguration` read of its own
 * (that would be an anti-pattern).
 *
 * @param spec the calling screen's [TwoPaneSpec] (see [TwoPaneSpecs]).
 * @param orientation the window's [VoxOrientation], forwarded to
 *   [VoxDimensions.from] for each pane's derivation. Defaults to
 *   `LocalVoxDimensions.current.orientation`: [VoxDimensions] stores its own
 *   [VoxOrientation], so the window's orientation is reachable anywhere
 *   [LocalVoxDimensions] is, without re-deriving from `LocalConfiguration`
 *   here (an anti-pattern).
 *   The explicit parameter is kept (not removed) for tests/previews that
 *   provide a [VoxDimensions] via a plain default or fixture, where the
 *   ambient orientation may not match the value under test.
 * @param left primary/current-screen content. Composed in BOTH branches.
 * @param right context-pane content (player / visualizer / detail-of-
 *   selection). Composed ONLY when [decideTwoPane] resolves
 *   [TwoPaneDecision.TwoPane] — never measured or composed in the narrow path.
 *
 * Note: in the floor-forced [TwoPaneDecision.SinglePane]
 * collapse, only [left] renders — by design (INV-2a). Specs whose RIGHT pane
 * carries unique, non-duplicated content accept a residual edge from this:
 * Settings is the first such spec, since its right pane holds nav rows
 * (Library management, Scrobbling, About, Advanced Diagnostics/Artificer's
 * Annex) reachable nowhere else in landscape. On a freeform/desktop-mode
 * window that is wide-short yet still narrower than the collapse threshold
 * (<681dp), that content is silently unreachable until the window is resized
 * — there is no fallback affordance surfaced in [left]. This residual is the
 * same class as INV-2c; it
 * is accepted, not fixed, pending a field report that makes it worth the
 * added surface.
 *
 * Codex Machina and Codex Heretika ([TwoPaneSpecs.CodexToc]) would have been a
 * second instance of this same residual — and a WORSE one, because their
 * SinglePane collapse would have stranded the [right] pane's primary content
 * (the codex itself, rendered as a book) behind [left]'s TOC-only content,
 * rather than merely losing reach to secondary nav rows as Settings does.
 * Resolved by a screen-level pre-decide: the caller
 * runs [decideTwoPane] itself (via its own `BoxWithConstraints`) before
 * choosing whether to call this host at all, and renders its portrait
 * composition directly when the verdict is [TwoPaneDecision.SinglePane] — see
 * `CodexScreen.kt` / `HeretikaScreen.kt`. This is the recommended shape for
 * any future spec whose RIGHT pane carries primary content: do not rely on
 * this host's SinglePane collapse (which always renders [left] only) —
 * pre-decide at the call site instead.
 */
@Composable
fun TwoPaneHost(
    spec: TwoPaneSpec,
    orientation: VoxOrientation = LocalVoxDimensions.current.orientation,
    modifier: Modifier = Modifier,
    left: @Composable () -> Unit,
    right: @Composable () -> Unit,
) {
    BoxWithConstraints(modifier = modifier.fillMaxSize()) {
        val windowWidthDp = maxWidth.value.toInt()
        val windowHeightDp = maxHeight.value.toInt()

        when (val decision = decideTwoPane(windowWidthDp, spec)) {
            TwoPaneDecision.SinglePane -> {
                // INV-2a: no extra Row/Box wrapper beyond this BoxWithConstraints
                // (unavoidable for measurement) — left renders exactly as it
                // would standalone.
                PaneScopedDimensions(
                    paneWidthDp = windowWidthDp,
                    paneHeightDp = windowHeightDp,
                    orientation = orientation,
                ) {
                    left()
                }
            }

            is TwoPaneDecision.TwoPane -> {
                // When neither pane is clamped, size both from the measured `maxWidth` (Dp, not the
                // truncated Int used for the decision) so rendering stays pixel-precise.
                // When one pane IS clamped, it is pinned to its spec floor verbatim and the other
                // absorbs whatever `maxWidth` leaves — see decideTwoPane's KDoc.
                val dividerWidthDp = TWO_PANE_DIVIDER_WIDTH_DP.dp
                val leftWidthDp: Dp
                val rightWidthDp: Dp
                when (decision.clampedPane) {
                    null -> {
                        leftWidthDp = maxWidth * decision.leftWidthFraction - (TWO_PANE_DIVIDER_WIDTH_DP / 2f).dp
                        rightWidthDp = maxWidth * (1f - decision.leftWidthFraction) - (TWO_PANE_DIVIDER_WIDTH_DP / 2f).dp
                    }
                    ClampedPane.Left -> {
                        leftWidthDp = spec.minLeftPaneDp
                        rightWidthDp = maxWidth - spec.minLeftPaneDp - dividerWidthDp
                    }
                    ClampedPane.Right -> {
                        rightWidthDp = spec.minRightPaneDp
                        leftWidthDp = maxWidth - spec.minRightPaneDp - dividerWidthDp
                    }
                }
                checkPaneEnvelope("left", leftWidthDp, spec)
                checkPaneEnvelope("right", rightWidthDp, spec)

                Row(modifier = Modifier.fillMaxSize()) {
                    Box(modifier = Modifier.width(leftWidthDp).fillMaxHeight()) {
                        PaneScopedDimensions(
                            paneWidthDp = leftWidthDp.value.toInt(),
                            paneHeightDp = windowHeightDp,
                            orientation = orientation,
                        ) {
                            left()
                        }
                    }
                    VerticalDivider(color = DimWhite.copy(alpha = 0.15f))
                    Box(modifier = Modifier.width(rightWidthDp).fillMaxHeight()) {
                        PaneScopedDimensions(
                            paneWidthDp = rightWidthDp.value.toInt(),
                            paneHeightDp = windowHeightDp,
                            orientation = orientation,
                        ) {
                            right()
                        }
                    }
                }
            }
        }
    }
}

/**
 * Pane-scoped [LocalVoxDimensions] re-provision.
 *
 * Derives [VoxDimensions] from the PANE's own measured width × the host's
 * height (three-width doctrine: device sw600dp+ grants rotation; WINDOW width
 * drives [decideTwoPane]'s pane branch; PANE width drives this component
 * scaling). The silent [VoxDimensions.Default] on [LocalVoxDimensions]
 * is untouched — this provider supplies a concrete value for the subtree, it
 * does not flip the CompositionLocal to an erroring default.
 */
@Composable
private fun PaneScopedDimensions(
    paneWidthDp: Int,
    paneHeightDp: Int,
    orientation: VoxOrientation,
    content: @Composable () -> Unit,
) {
    val paneDims = VoxDimensions.from(
        widthDp = paneWidthDp,
        heightDp = paneHeightDp,
        orientation = orientation,
    )
    CompositionLocalProvider(LocalVoxDimensions provides paneDims) {
        content()
    }
}

/**
 * Ceiling check: a pane resolving wider than
 * [TwoPaneSpec.maxPaneWidthEnvelopeDp] is outside the "phone-calibrated
 * values scale for free" envelope and needs re-tuning. Logs, does
 * not clamp or crash — the host's job is to surface the fact, not adjudicate.
 */
private fun checkPaneEnvelope(label: String, resolvedWidthDp: Dp, spec: TwoPaneSpec) {
    if (resolvedWidthDp.value > spec.maxPaneWidthEnvelopeDp.value) {
        Log.w(
            TAG,
            "$label pane resolved to ${resolvedWidthDp.value}dp, exceeding the " +
                "${spec.maxPaneWidthEnvelopeDp} envelope — the pane widths need re-tuning " +
                "at this width.",
        )
    }
}
