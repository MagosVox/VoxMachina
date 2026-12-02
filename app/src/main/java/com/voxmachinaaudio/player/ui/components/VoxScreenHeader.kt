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

// Settings import removed: reduce-motion detection now delegates to rememberReduceMotion() in ui.util
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.basicMarquee
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shadow
// LocalContext import removed: reduce-motion detection now delegates to rememberReduceMotion()
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.voxmachinaaudio.player.ui.theme.BadgeBitPerfect
import com.voxmachinaaudio.player.ui.theme.DimWhite
import com.voxmachinaaudio.player.ui.theme.MatteBlack
import com.voxmachinaaudio.player.ui.theme.SoftWhite
import com.voxmachinaaudio.player.ui.theme.WarmWhiteAccent
import com.voxmachinaaudio.player.ui.theme.WarningAmber
import com.voxmachinaaudio.player.ui.util.LocalVoxDimensions

/**
 * Result of inter-tier selection per `registry.H4`.
 *
 * Produced by [resolveHeaderTypography] — a pure function that encodes the full
 * typography-selection logic (greedy-upward intra-Tier-0 size search + inter-tier
 * cascade) so it can be unit-tested without the Compose runtime.
 *
 * - [Tier0]: canonical letterSpacing=4.6.sp, blur=12f — at the font size selected
 *   by greedy-upward search within `[headerFontSizeFloorSp, headerFontSizeCeilingSp]`.
 * - [Tier1]: long-name typography (`letterSpacing=2.sp`, `blur=8f`) at floor size —
 *   all Tier 0 candidates overflowed.
 * - [Tier2Marquee]: marquee at canonical typography — all candidates exhausted AND
 *   Tier 1 overflows, reduce-motion is off.
 * - [Tier1Ellipsis]: Tier 1 + ellipsis — all candidates exhausted AND Tier 1 overflows
 *   AND reduce-motion is on (registry.H4-rm: Tier 2 yields to static truncation).
 */
internal enum class HeaderTier {
    Tier0,
    Tier1,
    Tier2Marquee,
    Tier1Ellipsis,
}

/**
 * Result of [resolveHeaderTypography]: the chosen font size and the inter-tier selection.
 *
 * @param sizeSp The font size in sp chosen by greedy-upward search (always
 *   `>= headerFontSizeFloorSp` and `<= headerFontSizeCeilingSp`).
 * @param tier   The inter-tier selected by the cascade after the size search.
 */
internal data class HeaderTypography(val sizeSp: Int, val tier: HeaderTier)

/**
 * Pure typography-selection function for `registry.H4` greedy-upward tiered fallback.
 *
 * Extracts the full decision from [VoxScreenHeader] so it can be unit-tested on the JVM
 * without the Compose runtime. The caller supplies a strictly-descending list of
 * (sizeSp, measuredWidthPx) candidates; this function returns a [HeaderTypography] whose
 * [HeaderTypography.sizeSp] and [HeaderTypography.tier] drive the rendered style.
 *
 * ## Algorithm
 * 1. If [lockAtFloor] is `true`, short-circuit immediately: return the floor candidate
 *    at [HeaderTier.Tier0] — greedy search and reduce-motion are not consulted.
 * 2. Scan [candidates] top-to-bottom (largest sizeSp first). The first candidate whose
 *    `measuredWidthPx <= availableWidthPx` wins at [HeaderTier.Tier0] with its sizeSp.
 * 3. If no candidate fits (all overflow), fall through to the inter-tier cascade:
 *    - [tier1MeasuredWidthPx] `<= availableWidthPx` → [HeaderTier.Tier1] at floor size.
 *    - Otherwise + [reduceMotion] → [HeaderTier.Tier1Ellipsis] at floor size.
 *    - Otherwise → [HeaderTier.Tier2Marquee] at floor size.
 *
 * ## Preconditions (enforced via [require])
 * - [candidates] must be non-empty (must contain at least the floor entry).
 * - [candidates] must be sorted **strictly descending** by `sizeSp` — the greedy-upward
 *   search is defined only on a descending list; an ascending or unsorted list is a
 *   caller contract violation.
 *
 * ## lockAtFloor priority
 * [lockAtFloor] short-circuits before [reduceMotion] is consulted. Even if the system
 * reports reduce-motion, `lockAtFloor=true` returns [HeaderTier.Tier0] at floor size.
 * Doctrinal rule: **new in-list section-divider callsites MUST pass `lockAtFloor=true`.**
 * This parameter contract is the preventive gate.
 *
 * @param candidates           Descending list of (sizeSp, measuredWidthPx) pairs.
 *                             The last entry is the floor size. Must be non-empty and
 *                             strictly descending by sizeSp.
 * @param tier1MeasuredWidthPx Measured pixel width of the glyph string at Tier 1 typography
 *                             (floor size + `letterSpacing=2.sp`).
 * @param availableWidthPx     Available container width in pixels (after affordance clearance).
 * @param reduceMotion         `true` if the system reduce-motion preference is active
 *                             (`Settings.Global.TRANSITION_ANIMATION_SCALE == 0f`).
 * @param lockAtFloor          When `true`, skip greedy search and return floor size at Tier0.
 *                             Required for in-list section dividers to preserve visual rhythm.
 */
internal fun resolveHeaderTypography(
    candidates: List<Pair<Int, Float>>,
    tier1MeasuredWidthPx: Float,
    availableWidthPx: Float,
    reduceMotion: Boolean,
    lockAtFloor: Boolean,
): HeaderTypography {
    require(candidates.isNotEmpty()) {
        "candidates must contain at least the floor entry"
    }
    require(candidates.zipWithNext().all { (a, b) -> a.first > b.first }) {
        "candidates must be sorted strictly descending by sizeSp"
    }
    if (lockAtFloor) return HeaderTypography(candidates.last().first, HeaderTier.Tier0)
    candidates.firstOrNull { it.second <= availableWidthPx }
        ?.let { return HeaderTypography(it.first, HeaderTier.Tier0) }
    val floor = candidates.last().first
    return when {
        tier1MeasuredWidthPx <= availableWidthPx -> HeaderTypography(floor, HeaderTier.Tier1)
        reduceMotion -> HeaderTypography(floor, HeaderTier.Tier1Ellipsis)
        else -> HeaderTypography(floor, HeaderTier.Tier2Marquee)
    }
}

/**
 * Accent variant for [VoxScreenHeader].
 *
 * Governs the title text color and lux-underline gradient color of the header.
 * See `registry.H6` for the full semantic rationale.
 *
 * - [Neutral]  — [WarmWhiteAccent] (`0xFFF2E8D8`) — default; used for all standard
 *   screen and section titles.
 * - [Fidelity] — [BadgeBitPerfect] (`0xFFFFA000`) — used for sections or titles grouping
 *   bit-perfect / fidelity-eligible content (e.g., a playlist declared BP-eligible).
 *   This is a fidelity-state token on a fidelity-context surface: correct per `registry.C1`.
 * - [Warning]  — [WarningAmber] (`0xFFFF6D00`) — used for sections or titles flagging
 *   unavailable, error, or warning state.
 *
 * The two non-Neutral values are visually distinct after the `registry.C2` alias break.
 * Title text itself further disambiguates the accent intent.
 */
enum class HeaderAccent {
    Neutral,
    Fidelity,
    Warning,
}

/**
 * Canonical screen-title and section-header component for Vox Machina.
 *
 * This is the **single** header form per `registry.H1`. Every screen title and every
 * in-screen section header must use this component.
 * Reinventing `+ $text +` rendering outside this component is a violation.
 *
 * ---
 *
 * ## Glyph form — `registry.H2`
 * Renders `+ $title +` with literal `+` flanking and single-space gaps. Pass-through casing:
 * caller decides upper/lower/mixed; the component does not transform.
 *
 * ## Typography — `registry.H3`
 * - `labelLarge` + `FontWeight.SemiBold` + `letterSpacing = 4.6.sp`
 * - `Shadow(MatteBlack, Offset.Zero, blurRadius = 12f)` (Compose `Shadow.blurRadius` is `Float` pixels)
 * - Color from [accent] (Neutral=`WarmWhiteAccent`, Fidelity=`BadgeBitPerfect`, Warning=`WarningAmber`)
 * - `textAlign = TextAlign.Center`
 *
 * ## Tiered fallback — `registry.H4` (greedy-upward + inter-tier cascade)
 * Typography selection operates in two phases:
 *
 * **Phase 1 — Intra-Tier-0 greedy-upward size search:**
 * Candidates are built from `voxDims.headerFontSizeCeilingSp` down to
 * `voxDims.headerFontSizeFloorSp` (e.g., Large bucket: 22→21→…→14sp). Each candidate
 * is measured at canonical letterSpacing 4.6.sp. The largest size whose measured width
 * fits within `availableWidthPx` wins at [HeaderTier.Tier0]. Short titles claim the full
 * canvas on Large; long titles land at the floor before inter-tier escalation begins.
 *
 * **Phase 2 — Inter-tier cascade (only when all Tier 0 candidates overflow):**
 *
 * | Tier | Treatment |
 * |------|-----------|
 * | 0    | Canonical: `letterSpacing=4.6.sp`, `blurRadius=12f`, sizeSp from greedy search |
 * | 1    | Long-name: `letterSpacing=2.sp`, `blurRadius=8f`, floor size. Hard floor: `2.sp` |
 * | 2    | `Modifier.basicMarquee(iterations=Int.MAX_VALUE)` at canonical typography |
 * | 3    | Caller-side restructure — not auto-applied; requires doctrinal amendment (registry.L4) |
 *
 * **`lockAtFloor` parameter:** when `true`, skips both the greedy search and the inter-tier
 * cascade and returns floor size at Tier 0. Required for in-list section dividers to preserve
 * uniform visual rhythm across all rows in a list. `lockAtFloor` short-circuits before
 * `reduceMotion` is consulted — even reduce-motion users see floor-size Tier 0 when locked.
 * Doctrinal rule: **new in-list section-divider callsites MUST pass `lockAtFloor=true`.**
 * This parameter contract is the preventive gate.
 *
 * **System fontScale interaction:** `.sp` scales post-measurement. `TextMeasurer` measures at
 * the actual rendered scale (system fontScale applied). Accessibility users with large font
 * scales will see earlier inter-tier cascade — this is the desired behavior (larger text
 * claims more width; the component responds by compressing or marquee-ing as appropriate).
 *
 * **Implementation:** `BoxWithConstraints` captures the available pixel width; a descending
 * list of (sizeSp, measuredWidthPx) candidates is built via `textMeasurer.measure()` per
 * candidate. The decision is deterministic — no continuous interpolation between sizes.
 *
 * ## Reduce-motion fallback — `registry.H4-rm`
 * When system reduce-motion is enabled, Tier 2 (marquee) yields to Tier 1 + ellipsis.
 *
 * **API note:** Compose's `LocalAccessibilityManager` does not expose `isReduceMotionEnabled`.
 * The canonical Android signal is `Settings.Global.TRANSITION_ANIMATION_SCALE == 0f`
 * (set by System > Accessibility > Remove animations, or Developer Options > Animator
 * duration scale = 0). This component reads that value via `remember(context)` so it
 * re-evaluates correctly on context change but does not recompose on real-time scale change
 * (scale changes require an app restart to take effect per Android platform behavior).
 *
 * ## Lux underline — `registry.H5`
 * A `fillMaxWidth(0.3f)` × `1.dp` centered horizontal gradient below the title row.
 * Gradient: `accentColor.copy(alpha=0f)` → `accentColor.copy(alpha=0.5f)` → `accentColor.copy(alpha=0f)`.
 * Preceded by the `2.dp` sub-bucket sentinel spacer (not bucket-driven).
 *
 * ## Back affordance — `registry.H8`
 * When [onBack] is non-null, `IconButton(onClick = onBack)` with `ArrowBack` is rendered at
 * `Alignment.CenterStart` of the header row, inline with the centered title. The IconButton
 * carries **no explicit `.size(...)` modifier** — Material's default 48dp touch target is
 * the floor per `registry.B2` and Geometric Canon II.5.
 *
 * When [onBack] is null, the IconButton is omitted entirely (root destination pattern).
 *
 * **Caller responsibility per `registry.B4`:** `BackHandler` for the system-back gesture
 * is the caller's responsibility — nested back-stack layers require precedence ordering
 * the header cannot know. Both the visible glyph and the system gesture invoke the same
 * [onBack] lambda the caller provides.
 *
 * ### Affordance clearance — `registry.H8` + `registry.H13` (symmetric rule)
 * Clearance is **symmetric** whenever any affordance is present:
 *
 * | Any affordance present? | Title padding | `availableWidthPx` reduction |
 * |---|---|---|
 * | No  (`onBack == null && trailingContent == null`) | none — title fills full row | 0 |
 * | Yes (`onBack != null` OR `trailingContent != null` OR both) | `padding(horizontal = 48.dp)` | −96.dp total |
 *
 * The 48.dp on each side reserves space for the back glyph (`CenterStart`) and/or the
 * trailing slot (`CenterEnd`), regardless of which side actually carries an affordance.
 * The 48.dp on the unoccupied side is "phantom clearance" — it ensures the title's
 * content area is symmetric relative to the `BoxWithConstraints` center so that
 * `TextAlign.Center` produces **visual** centering on the box, not just content-area
 * centering (which would appear offset when only one side carries padding).
 *
 * **Rationale:** an asymmetric clearance would break centering. On screens with only one
 * affordance (e.g., Codex with `onBack` but no trailing), `padding(start = 48.dp)` would shift
 * the title's content area rightward, and `TextAlign.Center` would center within that shifted
 * content area, producing a visible offset to the right. The symmetric rule avoids this:
 * the content area is always centered on the box, so `TextAlign.Center` always produces
 * box-center alignment.
 *
 * Tier resolution subtracts the full 96.dp from `constraints.maxWidth` whenever any
 * affordance is present — slightly more conservative than the asymmetric rule for
 * single-affordance cases, but correct for visual centering.
 *
 * ## Trailing affordance slot — `registry.H13`
 * [trailingContent] is an optional `@Composable` slot rendered at `Alignment.CenterEnd` of
 * the title row. When non-null, the title text receives `padding(horizontal = 48.dp)` per
 * the symmetric clearance rule above. Combined with [onBack] != null, the padding is the
 * same (symmetric `horizontal = 48.dp`). Typical use: an `IconButton` or `DropdownMenu`
 * trigger at the row's trailing edge. Caller-side Box overlay patterns (as in AdvDiag, PlaylistDetail) belong in this slot.
 *
 * ## Floating posture — `registry.H7`
 * When [floating] is `true`, the component is intended to float over content (canonical
 * case: Codex screen — sticky at the screen top). The component itself is layout-pure:
 * it does not install `Modifier.zIndex` or positional modifiers. The caller wraps it in a
 * `Box(Alignment.TopCenter)` with `zIndex` set explicitly.
 *
 * Per `registry.H7`, **only the Codex screen sets `floating = true`** without doctrinal
 * amendment. Other screens must not set `floating = true` unilaterally.
 *
 * ## Row tint — `registry.H11`
 * When [rowTint] is `true`, the header container has background `DimWhite.copy(alpha=0.05f)`.
 * Default off. Used by in-list section dividers grouping content (e.g., `PlaylistSectionHeader`).
 *
 * ## Image contrast / scrim — `registry.H12`
 * `VoxScreenHeader` is image-agnostic. Callers that render the header over an image surface
 * (NowPlaying with album-art bleed) install the structural scrim themselves.
 * The component never installs a scrim.
 *
 * ## Vertical spacing — `registry.H9`
 * - Top inset: caller's responsibility (typically `WindowInsets.statusBars` or a
 *   `Scaffold` padding parameter).
 * - Below the lux underline before content begins: `voxDims.spacerLg` — **caller's
 *   responsibility**. Emit a `Spacer` after this component if needed.
 * - Inside the header between the title row and the lux underline: `2.dp` sentinel —
 *   internal to this component.
 * - Title-row top padding: `voxDims.spacerSm` (8/12/16 C/R/L).
 *
 * ## Hero-framing exception — `registry.H1`
 * Screens whose hero element (album art, ambient visual) demands the vertical canvas
 * the header would otherwise claim are permitted to render an **inline header form**
 * rather than this canonical component. The narrow exception is binding to screens
 * that meet ALL three criteria documented in `registry.H1`. Canonical example:
 * `NowPlayingScreen`. Other callsites must use this component.
 *
 * @param title          Title text placed between `+` glyphs. Displayed as `+ $title +`.
 *                       Caller controls casing; the component does not transform.
 * @param modifier       Applied to the outermost container.
 * @param floating       `true` → caller intends to position the header as a floating overlay.
 *                       `false` (default) → header flows with parent layout. Either way the
 *                       component emits no positional modifier; the semantics are caller-side.
 * @param onBack         When non-null, renders an in-line back `IconButton` at `CenterStart`.
 *                       When null, the back glyph is omitted entirely.
 * @param accent         Color accent for title text and lux gradient. Default [HeaderAccent.Neutral].
 * @param rowTint        When `true`, paints a `DimWhite.copy(alpha=0.05f)` row background.
 * @param lockAtFloor    When `true`, skip greedy-upward size search and lock font size at
 *                       `voxDims.headerFontSizeFloorSp` (14sp) at Tier 0. Required for
 *                       in-list section dividers to ensure uniform visual rhythm across all
 *                       rows. Short-circuits before `reduceMotion` is consulted.
 *                       Default `false` (greedy-upward search active for screen titles).
 * @param trailingContent Optional slot rendered at `Alignment.CenterEnd` of the title row.
 *                       When non-null — OR when [onBack] is non-null — the title text receives
 *                       `Modifier.padding(horizontal = 48.dp)` per the symmetric clearance rule
 *                       (`registry.H8`). The 48.dp on the unoccupied side is phantom clearance
 *                       ensuring `TextAlign.Center` produces visual box-centering rather than
 *                       content-area centering. See `registry.H13`.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun VoxScreenHeader(
    title: String,
    modifier: Modifier = Modifier,
    floating: Boolean = false,
    onBack: (() -> Unit)? = null,
    accent: HeaderAccent = HeaderAccent.Neutral,
    rowTint: Boolean = false,
    lockAtFloor: Boolean = false,
    trailingContent: (@Composable () -> Unit)? = null,
) {
    // `floating` is carried in the API for caller-side semantics (registry.H7 KDoc).
    // The component itself is layout-pure — no zIndex or positional modifiers installed.
    // Kotlin does not warn on unused function parameters; this comment is the KDoc anchor.

    val voxDims = LocalVoxDimensions.current

    val accentColor: Color = when (accent) {
        HeaderAccent.Neutral -> WarmWhiteAccent
        HeaderAccent.Fidelity -> BadgeBitPerfect
        HeaderAccent.Warning -> WarningAmber
    }

    // ── Reduce-motion detection — registry.H4-rm ──────────────────────────────
    // Any-zero across all three Settings.Global animation-scale keys
    // (WINDOW_ANIMATION_SCALE / TRANSITION_ANIMATION_SCALE / ANIMATOR_DURATION_SCALE):
    // the OS "Remove animations" accessibility toggle collapses all three.
    val reduceMotion = com.voxmachinaaudio.player.ui.util.rememberReduceMotion()

    val textMeasurer = rememberTextMeasurer()
    val glyphText = "+ $title +"

    val shadowTier0 = Shadow(color = MatteBlack, offset = Offset.Zero, blurRadius = 12f)
    val shadowTier1 = Shadow(color = MatteBlack, offset = Offset.Zero, blurRadius = 8f)

    Column(
        modifier = modifier
            .fillMaxWidth()
            .then(
                if (rowTint) Modifier.background(DimWhite.copy(alpha = 0.05f)) else Modifier
            ),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        BoxWithConstraints(
            modifier = Modifier
                .fillMaxWidth()
                // Top breathing room buckets via voxDims.spacerSm
                // (8/12/16dp Compact/Regular/Large) for proportional scaling. Bottom
                // 4.dp is a sub-bucket sentinel — fine-grained text-baseline-to-lux
                // gap that pairs with the registry.H5 2.dp lux spacer below; bucket
                // scaling here would create asymmetric breathing in the lux structure.
                .padding(top = voxDims.spacerSm, bottom = 4.dp),
            contentAlignment = Alignment.Center,
        ) {
            // ── Affordance clearance — registry.H8 + registry.H13 (symmetric rule) ──
            // Clearance is symmetric: when ANY affordance is present (onBack != null OR
            // trailingContent != null), subtract 96.dp total (48.dp each side) from
            // availableWidthPx before tier resolution. When no affordances are present,
            // no clearance is subtracted.
            //
            // The symmetric rule is required for TextAlign.Center to produce visual
            // centering on the BoxWithConstraints. An asymmetric padding shifts the title's
            // content area off-center; TextAlign.Center then centers within the shifted
            // area, not the box — producing a visible title offset.
            //
            // The 48.dp on the unoccupied side is "phantom clearance" — no IconButton
            // is placed there, but the symmetric padding ensures visual box-centering.
            val density = LocalDensity.current
            val anyAffordance = onBack != null || trailingContent != null
            val affordanceClearancePx: Float = if (anyAffordance) {
                with(density) { 48.dp.toPx() } * 2f
            } else {
                0f
            }
            val availableWidthPx = constraints.maxWidth.toFloat() - affordanceClearancePx

            // ── Tier resolution — registry.H4 (greedy-upward + inter-tier cascade) ──
            // Build the canonical base style WITHOUT a fixed fontSize — fontSize is
            // parameterized per candidate in the greedy-upward search below. The base style
            // encodes letterSpacing=4.6.sp (Tier 0 canonical) + SemiBold + shadow + align.
            val baseStyle: TextStyle = MaterialTheme.typography.labelLarge.copy(
                fontWeight = FontWeight.SemiBold,
                letterSpacing = 4.6.sp,
                shadow = shadowTier0,
                textAlign = TextAlign.Center,
                color = accentColor,
            )

            // Candidate list: each (sizeSp, measuredWidthPx) pair, strictly descending by
            // sizeSp from ceiling down to floor. Each candidate is measured at baseStyle
            // typography with its specific fontSize. The greedy search picks the largest
            // candidate that fits within availableWidthPx.
            val candidates: List<Pair<Int, Float>> =
                (voxDims.headerFontSizeCeilingSp downTo voxDims.headerFontSizeFloorSp).map { sp ->
                    val style = baseStyle.copy(fontSize = sp.sp)
                    sp to textMeasurer.measure(text = glyphText, style = style).size.width.toFloat()
                }

            // Pre-measure Tier 1 separately at floor size + 2.sp letterSpacing (hard floor —
            // registry.H4). Used by resolveHeaderTypography if all Tier 0 candidates overflow.
            val tier1MeasuredPx = textMeasurer.measure(
                text = glyphText,
                style = baseStyle.copy(
                    fontSize = voxDims.headerFontSizeFloorSp.sp,
                    letterSpacing = 2.sp,
                    shadow = shadowTier1,
                ),
            ).size.width.toFloat()

            // Delegate to pure-function resolveHeaderTypography — independently unit-testable
            // without the Compose runtime. Returns (sizeSp, tier) for rendering below.
            val typography = resolveHeaderTypography(
                candidates = candidates,
                tier1MeasuredWidthPx = tier1MeasuredPx,
                availableWidthPx = availableWidthPx,
                reduceMotion = reduceMotion,
                lockAtFloor = lockAtFloor,
            )

            val resolvedStyle: TextStyle = when (typography.tier) {
                HeaderTier.Tier0 -> baseStyle.copy(fontSize = typography.sizeSp.sp)
                HeaderTier.Tier1 -> baseStyle.copy(
                    fontSize = typography.sizeSp.sp,
                    letterSpacing = 2.sp,
                    shadow = shadowTier1,
                )
                HeaderTier.Tier2Marquee -> baseStyle.copy(fontSize = typography.sizeSp.sp)
                HeaderTier.Tier1Ellipsis -> baseStyle.copy(
                    fontSize = typography.sizeSp.sp,
                    letterSpacing = 2.sp,
                    shadow = shadowTier1,
                )
            }
            val applyMarquee: Boolean = typography.tier == HeaderTier.Tier2Marquee

            // ── Title text ─────────────────────────────────────────────────────
            // Symmetric padding: when any affordance is present, apply 48.dp on BOTH
            // sides so the title's content area is centered on the Box. The phantom
            // clearance on the unoccupied side is required for TextAlign.Center to
            // produce visual box-centering. See KDoc / registry.H8 symmetric rule.
            val paddingMod: Modifier = if (anyAffordance) {
                Modifier.padding(horizontal = 48.dp)
            } else {
                Modifier
            }
            val titleModifier: Modifier = if (applyMarquee) {
                Modifier
                    .fillMaxWidth()
                    .then(paddingMod)
                    .basicMarquee(iterations = Int.MAX_VALUE)
            } else {
                paddingMod
            }

            Text(
                text = glyphText,
                style = resolvedStyle,
                maxLines = 1,
                // For reduce-motion Tier 1 fallback and any case where we're at Tier 1
                // but still overflowing (edge case: content wider than max width even at
                // Tier 1, which means the title is pathologically long and will ellipsize
                // for reduce-motion users per registry.H4-rm).
                overflow = if (!applyMarquee) TextOverflow.Ellipsis else TextOverflow.Clip,
                modifier = titleModifier,
            )

            // ── Back affordance — registry.H8 ──────────────────────────────────
            // Rendered at CenterStart of the header row, inline with the centered title.
            // NO .size(...) on the IconButton — Material default 48dp touch target is the
            // floor per registry.B2 and Geometric Canon II.5.
            if (onBack != null) {
                IconButton(
                    onClick = onBack,
                    modifier = Modifier.align(Alignment.CenterStart),
                ) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                        contentDescription = "Back",
                        tint = SoftWhite,
                    )
                }
            }

            // ── Trailing affordance slot — registry.H13 ────────────────────────
            // Rendered at CenterEnd of the header row. Canonical use: IconButton or
            // DropdownMenu trigger. Title end-padding ensures no overlap regardless of
            // title length or tier. Slot is layout-pure — caller owns the content.
            if (trailingContent != null) {
                Box(modifier = Modifier.align(Alignment.CenterEnd)) {
                    trailingContent()
                }
            }
        }

        // ── Lux underline — registry.H5 ───────────────────────────────────────
        // registry.H5-Sanctum: the Sanctum surface is explicitly exempt from
        // the "lux underline is screen-header only" canon. Each of the five
        // Sanctum chapter heads reproduces this lux pattern inline.
        // 2.dp sentinel spacer above (sub-bucket, not driven by voxDims).
        Spacer(modifier = Modifier.height(2.dp))
        Box(
            modifier = Modifier
                .fillMaxWidth(0.3f)
                .height(1.dp)
                .background(
                    Brush.horizontalGradient(
                        listOf(
                            accentColor.copy(alpha = 0f),
                            accentColor.copy(alpha = 0.5f),
                            accentColor.copy(alpha = 0f),
                        )
                    )
                ),
        )
    }
}
