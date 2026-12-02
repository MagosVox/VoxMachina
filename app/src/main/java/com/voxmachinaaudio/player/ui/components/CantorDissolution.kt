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

import android.os.Build
import android.provider.Settings
import androidx.compose.animation.core.EaseInOutCubic
import androidx.compose.animation.core.Transition
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.animation.core.updateTransition
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import androidx.compose.ui.util.lerp
import com.voxmachinaaudio.player.ui.theme.MatteBlack



/**
 * Content alpha for the legacy-curtain dissolution primitive (API 29–30 path).
 *
 * The shared transition's `progress` already reflects direction via
 * Compose's `animateFloat`:
 * - `targetState = true` (forward open): progress animates 0 → 1
 * - `targetState = false` (reverse close): progress animates 1 → 0
 * - At rest closed: progress = 0
 * - At rest open: progress = 1
 *
 * Therefore `alpha = progress` is correct in all states and directions —
 * no polarity flag is required (an `if (entering) progress else 1 - progress` form
 * inverts the rest-state alpha and yields a permanently-opaque panel at rest closed).
 *
 * **Legacy curtain path only.** Modern rack-focus path (API 31+) uses separate
 * formulas in [rackFocusBottomAlpha], [rackFocusTopAlpha], [rackFocusMiddleAlpha].
 *
 * @param progress A value in `[0..1]` representing the shared dissolve progress.
 */
internal fun contentAlpha(progress: Float): Float = progress

/**
 * MatteBlack backplate alpha for the legacy-curtain dissolution primitive (API 29–30 path).
 *
 * The backplate is the opaque curtain that prevents any blended state between the
 * old content and the underlying canvas from being visible at mid-dissolve.
 *
 * - First half of progress `[0..0.5)`: rises linearly from 0 → 1.0.
 * - Second half of progress `[0.5..1]`: falls linearly from 1.0 → 0.
 *
 * The formula is direction-agnostic: the same curve applies on both entrance and
 * exit passes (the shared transition drives `progress` 0 → 1 in both directions;
 * the caller controls which label is "visible").
 *
 * **Legacy curtain path only.** See [rackFocusMiddleAlpha] for the modern-path
 * late-rise middle-layer formula.
 *
 * @param progress A value in `[0..1]` representing the shared dissolve progress.
 */
internal fun backplateAlpha(progress: Float): Float =
    if (progress < 0.5f) progress * 2f else (1f - progress) * 2f


/**
 * Rest-open ceiling for the bottom artwork-snapshot layer.
 *
 * The artwork persists at full blur but at this alpha at rest open, providing
 * a moody-blurred album backdrop instead of an all-black panel chrome.
 * Tunable.
 */
internal const val restOpenBottomAlpha = 0.5f

/**
 * Rest-open ceiling for the MatteBlack scrim layer.
 *
 * Persistent semi-transparent scrim that softens the blurred artwork enough
 * to give SoftWhite text a legibility floor on worst-case white-cover albums.
 * 0.7 brings composite background luminance to ~0.30 → ~2.58:1 raw contrast
 * (SoftWhite luminance ~0.854 against composite 0.30). The 12px-blur MatteBlack
 * shadow on track-row text provides *perceived* legibility via a high-contrast
 * halo at glyph edges (the music-app pattern — Spotify, Apple Music) rather
 * than formal WCAG-AA mathematical compliance. The raw 2.58:1 ratio is below
 * the 4.5:1 AA threshold for normal text; this is acceptable for catalog
 * browsing but is NOT accessibility-strict. Hardware feel-check at
 * acceptance is the practical legibility test. Tunable.
 */
internal const val restOpenScrimAlpha = 0.7f

/**
 * Shared corner radius for the artwork-panel clip cluster — the four sites that must stay in
 * lockstep to prevent unblurred art bleeding past the rounded panel corners:
 * TrackArtworkCard, CantorObscuraPanel's outer clip, and both
 * CantorDissolution rack-focus paths (modern + legacy). A fixed aesthetic ornament, NOT a
 * VoxDimensions structural dimension — intentionally bucket-invariant across screen classes.
 */
internal const val ARTWORK_PANEL_CORNER_RADIUS_DP = 12

/**
 * Bottom-layer (artwork snapshot) alpha for the modern rack-focus rite (API 31+).
 *
 * Lerps from 1 at entry (progress=0) to
 * [restOpenBottomAlpha] at rest open (progress=1). The bottom layer is therefore
 * **persistent at rest open** — the artwork remains visible as a heavily-blurred
 * backdrop rather than being omitted entirely. This is the veiled-art-scrim design:
 * blurred artwork + MatteBlack scrim at [restOpenScrimAlpha] + sharp catalog on top.
 *
 * At rest closed (progress=0): artwork visible at full opacity.
 * At rest open (progress=1): artwork persists at [restOpenBottomAlpha] opacity (full blur).
 *
 * **Note:** `rackFocusBottomAlpha(p) + rackFocusTopAlpha(p) == 1` at entry (p=0)
 * only. At rest open (p=1) the sum is `1 + restOpenBottomAlpha` — deliberately over-budget;
 * the MatteBlack scrim absorbs the extra.
 *
 * @param progress Already-eased progress in `[0..1]` from the shared `Transition.animateFloat`.
 */
internal fun rackFocusBottomAlpha(progress: Float): Float = lerp(1f, restOpenBottomAlpha, progress)

/**
 * Top-layer (catalog content) alpha for the modern rack-focus rite (API 31+).
 *
 * Rises linearly from 0 → 1 as progress rises from 0 → 1.
 * At rest closed (progress=0): catalog fully transparent.
 * At rest open (progress=1): catalog fully opaque.
 *
 * **Note:** `rackFocusBottomAlpha(p) + rackFocusTopAlpha(p) == 1`
 * holds at entry (p=0) only. At rest open (p=1) the sum is `1 + restOpenBottomAlpha = 1.5`
 * — deliberately over-budget by design; the MatteBlack scrim absorbs the extra luminance.
 *
 * @param progress Already-eased progress in `[0..1]` from the shared `Transition.animateFloat`.
 */
internal fun rackFocusTopAlpha(progress: Float): Float = progress

/**
 * Middle-layer (MatteBlack scrim) alpha for the modern rack-focus rite (API 31+).
 *
 * **Late-rise curve with [restOpenScrimAlpha] ceiling.**
 *
 * Formula: `((progress - 0.5f) * 2f * restOpenScrimAlpha).coerceIn(0f, restOpenScrimAlpha)`
 *
 * - **Late-rise zero-guarantee preserved:** returns 0 through the entire first half
 *   `[0..0.5]`. At progress=0.5 the MatteBlack scrim is fully transparent — the
 *   listener sees pure photographic haze with no black tint.
 * - **Ceiling:** the scrim rises only to [restOpenScrimAlpha] (not 1) at rest open.
 *   At rest open the scrim is semi-transparent, softening the blurred artwork backdrop
 *   enough to give SoftWhite text a legibility floor.
 *
 * **Invariants:**
 * - `rackFocusMiddleAlpha(p) == 0` for all `p ∈ [0..0.5]` — late-rise guarantee.
 * - `rackFocusMiddleAlpha(1) == restOpenScrimAlpha` — scrim settles as veil, not chrome.
 *
 * @param progress Already-eased progress in `[0..1]` from the shared `Transition.animateFloat`.
 */
internal fun rackFocusMiddleAlpha(progress: Float): Float =
    ((progress - 0.5f) * 2f * restOpenScrimAlpha).coerceIn(0f, restOpenScrimAlpha)


/**
 * Album-art backdrop alpha for the legacy-curtain dissolution rite (API 29–30 path).
 *
 * Lerps from 0 at rest closed (progress=0) to [restOpenBottomAlpha] at rest open (progress=1).
 * At rest closed the art backdrop is invisible; at rest open it persists at the shared
 * rest-open ceiling constant, providing an unblurred album-art backdrop in the same spirit
 * as the modern rack-focus veiled-art design.
 *
 * @param progress A value in `[0..1]` representing the shared dissolve progress.
 */
internal fun legacyCurtainArtAlpha(progress: Float): Float =
    lerp(0f, restOpenBottomAlpha, progress)

/**
 * MatteBlack scrim alpha for the legacy-curtain dissolution rite (API 29–30 path).
 *
 * Lerps from 0 at rest closed (progress=0) to [restOpenScrimAlpha] at rest open (progress=1).
 * Feeds [resolveVignetteAlphaFromScrim] for vignette coupling — the legacy path
 * shares the same scrim-to-vignette mapping as the modern rack-focus path.
 *
 * @param progress A value in `[0..1]` representing the shared dissolve progress.
 */
internal fun legacyCurtainScrimAlpha(progress: Float): Float =
    lerp(0f, restOpenScrimAlpha, progress)


/**
 * Dissolution animation primitive for the Cantor Obscura panel.
 *
 * **Two-rite design** — the rite chosen depends on the device's API level:
 *
 * - **API 31+ (modern path): Rack-focus cross-blur** — three stacked layers driven by a
 *   single shared progress `[0..1]`. The artwork snapshot defocuses into haze while the
 *   catalog crystallizes from haze; no opaque-black intermediate state at midpoint.
 *   Photographic vocabulary matched to the album-cover medium. Blur primitive is
 *   `blurredAlphaLayer` from `AmbientStyleBlur.kt` per **§ui.U2**; naive
 *   `Modifier.blur().graphicsLayer { alpha }` is
 *   explicitly prohibited (stacked RenderNodes provoke the vkBeginCommandBuffer crash).
 *
 *   At rest open the artwork persists at full blur and
 *   `restOpenBottomAlpha` (0.5) opacity; a MatteBlack scrim at `restOpenScrimAlpha` (0.7)
 *   softens it; the catalog sits sharp on top with shadowed text. No all-black panel chrome.
 *
 *   Layer model:
 *   1. **Bottom** — artwork snapshot (`albumArtPainter`), `ContentScale.Crop`. Blur
 *      `0.dp → maxBlurDp`, alpha lerps `1 → restOpenBottomAlpha` (persistent at rest open
 *      as part of the veiled-art-scrim design). Omitted only when `albumArtPainter == null`
 *      (artworkless track). The `bottomAlpha > 0f` guard at the call site is structurally
 *      retained for defensive hygiene but is permanently satisfied — the
 *      lerp floors at `restOpenBottomAlpha` so `bottomAlpha` never reaches 0.
 *   2. **Middle** — MatteBlack scrim. Plain `graphicsLayer { alpha }` (no blur).
 *      **Late-rise** `((p - 0.5) * 2 * restOpenScrimAlpha).coerceIn(0, restOpenScrimAlpha)` —
 *      zero through midpoint (photographic-haze window preserved), rising to
 *      `restOpenScrimAlpha` in the second half. Does NOT carry its own auramite border
 *      or clip shape — the [CantorObscuraPanel] inside `content()` provides those.
 *   3. **Top** — catalog content (`content()`). Blur `maxBlurDp → 0.dp`, alpha `0 → 1`
 *      (rises with progress).
 *
 *   **Easing — single source of truth:** `EaseInOutCubic` lives exclusively in the
 *   `Transition.animateFloat` `transitionSpec`. All sub-formulas read already-eased
 *   `progress` with no additional easing transform.
 *
 *   **Container-relative blur radius:** `maxBlurDp` is computed
 *   at render time inside `BoxWithConstraints` as
 *   `(min(panelWidth, panelHeight).value * 0.065f).coerceIn(8f, 48f).dp`. Anchored to
 *   the S24 Ultra Large bucket ground truth (24.dp on ~370dp panel = ~6.5%).
 *   Reproduces the same perceptual feel
 *   across all bucket sizes — Compact-Short (~237dp → ~15dp), Regular (~335dp → ~22dp),
 *   Large (~370dp → ~24dp matches reference), and future tablet/foldable surfaces
 *   (e.g., 600dp → ~39dp) — without per-bucket hand-tuning. The `[8.dp, 48.dp]`
 *   coercion bounds are sub-bucket sentinels preventing degeneracy at extreme sizes.
 *
 * - **API 29–30 (legacy path): Art-backdrop-scrim-catalog stack**
 *   Three layers from a single progress `[0..1]`:
 *   1. **Bottom** — album-art snapshot, unblurred, `ContentScale.Crop`, alpha =
 *      `legacyCurtainArtAlpha(progress)`. Omitted when `albumArtPainter == null`.
 *   2. **Middle** — MatteBlack scrim, alpha = `legacyCurtainScrimAlpha(progress)`.
 *      Feeds [resolveVignetteAlphaFromScrim] for vignette coupling.
 *   3. **Top** — catalog content (`content()`), alpha = `contentAlpha(progress)`.
 *   The panel uses `transparentBackground = true`; the scrim serves as panel chrome.
 *   `backplateAlpha` is formula-retained but not called from the composition.
 *
 * **Outer composition guard** — the modern path emits NO composition at rest closed
 * (`progress = 0`, `visible = false`). Pointer events pass through to the real artwork
 * canvas below. `graphicsLayer { alpha = 0 }` alone is insufficient — Compose still
 * hit-tests alpha-zero layers. This mirrors the legacy-path guard.
 *
 * **Reduce-motion wiring** — reads `Settings.Global.TRANSITION_ANIMATION_SCALE` explicitly
 * (matching the project pattern in `VoxScreenHeader.kt:381`); collapses to `snap()` when
 * reduce-motion is active. No fade, no blur — both rites materialize/dismiss instantly.
 *
 * Token discipline: panel background color is [MatteBlack] per `registry.C1`
 * (background/surface category). No `Color.Black` literal is used.
 *
 * @param visible When `true` the content materializes (entrance). When `false` the
 *   content dissolves away (exit).
 * @param modifier Applied to the outermost [Box].
 * @param durationMs Duration of a single dissolve pass in milliseconds. Default 500ms
 *   Tunable.
 * @param albumArtPainter Painter for the artwork snapshot used by both dissolution rites.
 *   Constructed via `rememberAsyncImagePainter(uri)` in `NowPlayingScreen`
 *   with no crossfade (Coil 3 default). Must be `null` when `artworkUri` is null — the
 *   URI-level null guard at construction (not painter-level) ensures this. When `null`
 *   the bottom art layer is omitted on both paths; the rite degrades gracefully to a
 *   scrim + catalog fade. Consumed by both the modern rack-focus path (API 31+) and
 *   the legacy curtain path (API 29–30).
 * @param onProgress Fires every successful recomposition during transition; receives
 *   current eased progress in [0,1]. Default no-op preserves callers that do not observe
 *   the antiphon.
 * @param content The composable slot whose visibility is controlled by the dissolve.
 */
@Composable
fun CantorDissolution(
    visible: Boolean,
    modifier: Modifier = Modifier,
    durationMs: Int = 500,
    albumArtPainter: Painter? = null,
    onProgress: (Float) -> Unit = {},
    content: @Composable () -> Unit,
) {
    // ── Reduce-motion read — registry.H4-rm ───────────────────────────────────
    // Compose runs its own coroutine clock; Settings.Global.TRANSITION_ANIMATION_SCALE
    // governs only the View-system Animator class. Must be read explicitly.
    val context = LocalContext.current
    val reduceMotion = remember(context) {
        Settings.Global.getFloat(
            context.contentResolver,
            Settings.Global.TRANSITION_ANIMATION_SCALE,
            1f,
        ) == 0f
    }

    // ── Shared progress transition ─────────────────────────────────────────────
    // A single Transition<Boolean> drives progress from 0 → 1. Both rites derive
    // their sub-animations from this shared float.
    val transition: Transition<Boolean> = updateTransition(
        targetState = visible,
        label = "CantorDissolution",
    )

    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        CantorDissolutionRackFocus(
            transition = transition,
            reduceMotion = reduceMotion,
            durationMs = durationMs,
            albumArtPainter = albumArtPainter,
            onProgress = onProgress,
            modifier = modifier,
            content = content,
        )
    } else {
        CantorDissolutionLegacyCurtain(
            transition = transition,
            reduceMotion = reduceMotion,
            durationMs = durationMs,
            albumArtPainter = albumArtPainter,
            onProgress = onProgress,
            modifier = modifier,
            content = content,
        )
    }
}


@androidx.annotation.RequiresApi(Build.VERSION_CODES.S)
@Composable
private fun CantorDissolutionRackFocus(
    transition: Transition<Boolean>,
    reduceMotion: Boolean,
    durationMs: Int,
    albumArtPainter: Painter?,
    onProgress: (Float) -> Unit,
    modifier: Modifier,
    content: @Composable () -> Unit,
) {
    // Shared dissolve progress: 0.0 when targetState = false, 1.0 when true.
    // EaseInOutCubic lives exclusively in this transitionSpec — formulas read
    // already-eased progress directly, with no additional easing transform.
    val progress by transition.animateFloat(
        transitionSpec = {
            if (reduceMotion) snap() else tween(durationMillis = durationMs, easing = EaseInOutCubic)
        },
        label = "rackFocusProgress",
    ) { isVisible ->
        if (isVisible) 1f else 0f
    }
    SideEffect { onProgress(progress) }

    val bottomAlpha = rackFocusBottomAlpha(progress)
    val topAlpha = rackFocusTopAlpha(progress)
    val middleAlpha = rackFocusMiddleAlpha(progress)

    // Bottom-tint brush — hoisted to composable scope so the
    // `remember { }` slot is unconditionally registered (a `remember` inside a
    // conditional `if` block would re-allocate when the guard toggled —
    // Compose slot-table position must be stable across recompositions).
    // The brush itself is `Brush.radialGradient` with no state — caching is
    // pure allocation hygiene; correctness is unaffected by the slot move.
    val tintBrush = remember { albumArtVignetteBrush() }

    val density = LocalDensity.current

    // ── Outer composition guard ────────────────────────────────────────────────
    // At rest closed (progress=0, transition.targetState=false) the entire Box is not
    // in the composition tree — pointer events pass through to the artwork canvas below.
    // graphicsLayer { alpha = 0 } alone would still hit-test, swallowing taps
    // (same bug class the legacy curtain fixes at CantorDissolutionLegacyCurtain
    // via `if (cAlpha > 0f)` — see this file's legacy-path block).
    if (transition.targetState || progress > 0f) {
        // Outer clip — ARTWORK_PANEL_CORNER_RADIUS_DP matches CantorObscuraPanel's own
        // corner (CantorObscuraPanel.kt:396) and TrackArtworkCard's. Without
        // this, the bottom-layer blurred artwork snapshot bleeds past the rounded
        // corners as a SQUARE — blurredAlphaLayer's internal clip is RectangleShape,
        // so each blurred layer is clipped to its bounding rectangle, not the
        // panel's rounded shape.
        //
        // BoxWithConstraints — gives us maxWidth/maxHeight of the panel for the
        // container-relative blur radius computation below. Subcompose pass cost
        // is negligible at one-Box scope.
        BoxWithConstraints(modifier = modifier.clip(RoundedCornerShape(ARTWORK_PANEL_CORNER_RADIUS_DP.dp))) {
            // ── Container-relative blur radius ────────────────────────────────
            // Anchored to S24 Ultra Large bucket ground truth: 24.dp on ~370dp
            // panel = ~6.5% of panel min-dimension. Computing the radius as a constant
            // fraction of the panel's smallest dimension reproduces that
            // perceptual feel across all bucket sizes — Compact-Short
            // (~237dp → ~15dp blur), Regular (~335dp → ~22dp), Large (~370dp →
            // ~24dp), and future tablets/foldables (e.g. 600dp → ~39dp) —
            // without per-bucket hand-tuning. Single trusted data point
            // extrapolated by formula rather than guessed across buckets.
            //
            // Coerced to [8.dp, 48.dp]: floor prevents the blur from
            // disappearing on extremely small surfaces where a strict ratio
            // would degenerate toward identity; ceiling prevents extreme
            // over-blur on very large tablet panels where a strict ratio
            // could climb past photographic into smear-territory. Both
            // bounds are sub-bucket sentinels per registry.S3-by-analogy
            // (transition-window ornament tier).
            val panelMinDimen = minOf(maxWidth, maxHeight)
            val maxBlurDp = (panelMinDimen.value * 0.065f).coerceIn(8f, 48f).dp
            val maxBlurPx = with(density) { maxBlurDp.toPx() }
            val bottomBlurPx = lerp(0f, maxBlurPx, progress)
            val topBlurPx = lerp(maxBlurPx, 0f, progress)

            // ── Layer 1: Bottom — artwork snapshot ────────────────────────────
            // blurredAlphaLayer collapses blur + alpha into one graphicsLayer block
            // per §ui.U2.
            // Uses AmbientStyleBlur.kt:272 primitive — NOT Modifier.blur().
            if (albumArtPainter != null && bottomAlpha > 0f) {
                Image(
                    painter = albumArtPainter,
                    contentDescription = null,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier
                        .fillMaxSize()
                        .blurredAlphaLayer(blurRadiusPx = bottomBlurPx, alpha = bottomAlpha),
                )
            }

            // ── Layer 1.5: Bottom vignette tint ───────────────────────────────
            // Paint the same vignette over the dissolution's bottom
            // layer so composition removal at progress=0 shows no luminance step.
            // At progress=0 (terminal frame): tintAlpha=1, exactly matching the real-art
            // AlbumArtVignette below. At progress=1 (rest open): tintAlpha=0, no contribution.
            // §ui.U2 transient-animation-only: alpha-only graphicsLayer; cost incurred
            // during dissolve window only. Mirrors middle-scrim layer pattern below.
            // [tintBrush] is hoisted to composable scope (see note above the
            // `BoxWithConstraints`); only the conditional Box composition lives inside
            // this guard.
            val bottomTintAlpha = resolveVignetteAlphaFromScrim(middleAlpha)
            if (albumArtPainter != null && bottomTintAlpha > 0f) {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .graphicsLayer { alpha = bottomTintAlpha }
                        .background(tintBrush),
                )
            }

            // ── Layer 2: Middle — MatteBlack scrim ────────────────────────────
            // Late-rise formula: zero through [0..0.5], rises across [0.5..1].
            // No auramite border or clip shape here — CantorObscuraPanel inside
            // content() provides its own chrome. Adding a border here would double
            // it during the transition window.
            if (middleAlpha > 0f) {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .graphicsLayer { alpha = middleAlpha }
                        .background(MatteBlack),
                )
            }

            // ── Layer 3: Top — catalog content ────────────────────────────────
            // blurredAlphaLayer: blur maxBlurDp → 0.dp, alpha 0 → 1.
            // (maxBlurDp is container-relative; see blur radius computation above.)
            // Always composed when outer guard fires; alpha gates visibility.
            // Uses AmbientStyleBlur.kt:272 primitive — NOT Modifier.blur().
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .blurredAlphaLayer(blurRadiusPx = topBlurPx, alpha = topAlpha),
            ) {
                content()
            }
        }
    }
}


@Composable
private fun CantorDissolutionLegacyCurtain(
    transition: Transition<Boolean>,
    reduceMotion: Boolean,
    durationMs: Int,
    albumArtPainter: Painter?,
    onProgress: (Float) -> Unit,
    modifier: Modifier,
    content: @Composable () -> Unit,
) {
    // Shared dissolve progress: 0.0 when targetState = false, 1.0 when true.
    // animateFloat drives 0 → 1 on entrance, 1 → 0 on exit.
    val progress by transition.animateFloat(
        transitionSpec = {
            if (reduceMotion) snap() else tween(durationMillis = durationMs)
        },
        label = "dissolveProgress",
    ) { isVisible ->
        if (isVisible) 1f else 0f
    }
    SideEffect { onProgress(progress) }

    // contentAlpha = progress directly: Compose's animateFloat runs progress
    // 0→1 on entrance and 1→0 on exit, so direction is implicit.
    val cAlpha = contentAlpha(progress = progress)
    // backplateAlpha: formula-retained but not called from the composition.
    // The three-layer stack below (art backdrop + scrim + catalog) supersedes the
    // midpoint-curtain design.

    // Three-layer stack.
    // Outer composition guard: pointer events pass through at rest closed (cAlpha == 0).
    // graphicsLayer { alpha = 0 } alone would still hit-test; conditional composition
    // removes all layers from the tree (same guard pattern as the modern path).
    if (cAlpha > 0f) {
        Box(modifier = modifier.clip(RoundedCornerShape(ARTWORK_PANEL_CORNER_RADIUS_DP.dp))) {
            // ── Layer 1: Bottom — album-art backdrop, unblurred ───────────────
            // Lerps from 0 (rest closed) to restOpenBottomAlpha at rest open.
            // Omitted when albumArtPainter is null (artworkless track); scrim
            // and catalog layers still rise regardless.
            val artAlpha = legacyCurtainArtAlpha(progress)
            if (albumArtPainter != null && artAlpha > 0f) {
                Image(
                    painter = albumArtPainter,
                    contentDescription = null,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier
                        .fillMaxSize()
                        .graphicsLayer { alpha = artAlpha },
                )
            }

            // ── Layer 2: Middle — MatteBlack scrim ────────────────────────────
            // Lerps from 0 (rest closed) to restOpenScrimAlpha at rest open.
            // Feeds resolveVignetteAlphaFromScrim for vignette coupling.
            val scrimAlpha = legacyCurtainScrimAlpha(progress)
            if (scrimAlpha > 0f) {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .graphicsLayer { alpha = scrimAlpha }
                        .background(MatteBlack),
                )
            }

            // ── Layer 3: Top — catalog content ────────────────────────────────
            // contentAlpha = progress directly; rises 0 → 1 as the panel opens.
            Box(modifier = Modifier.fillMaxSize().graphicsLayer { alpha = cAlpha }) {
                content()
            }
        }
    }
}
