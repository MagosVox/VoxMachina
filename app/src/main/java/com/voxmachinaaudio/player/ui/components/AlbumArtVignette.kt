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

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.unit.dp
import com.voxmachinaaudio.player.ui.theme.MatteBlack

// ── Sub-bucket aesthetic sentinel ─────────────────────────────────────────────
// Peak corner alpha for the radial vignette. Restrained (base 0.15f); one tick higher because Now-Playing's
// hero art is the focal element and benefits from a touch more grounding.
// Bucket-invariant by intent: artwork content, not screen class, drives perception.
private const val vignetteCornerAlpha = 0.18f

/**
 * Constructs the radial vignette [Brush] used by [AlbumArtVignette] and by the
 * Antiphon bottom-layer vignette tint inside `CantorDissolution`.
 *
 * Extracted from the composable body so both call sites can share a single
 * construction path and wrap it in `remember { albumArtVignetteBrush() }` —
 * closing the latent per-frame Brush allocation hazard.
 *
 * Brush is bounds-relative: `Brush.radialGradient` without explicit `radius`/`center`
 * paints to whatever `matchParentSize` or `fillMaxSize` delivers — reusable across
 * composables with different bounds without modification.
 *
 * @return a [Brush.radialGradient] transparent through ~65 % radius, fading to
 *   [MatteBlack] at [vignetteCornerAlpha] at the corners.
 */
internal fun albumArtVignetteBrush(): Brush = Brush.radialGradient(
    colorStops = arrayOf(
        0.00f to Color.Transparent,
        0.65f to Color.Transparent,
        1.00f to MatteBlack.copy(alpha = vignetteCornerAlpha),
    ),
)

/**
 * True radial vignette for the Now-Playing artwork hero.
 *
 * Renders a single [Brush.radialGradient] with restraint-side falloff:
 * transparent through ~65% radius, [MatteBlack] at [vignetteCornerAlpha] at the corners.
 *
 * **Family relationship:** sibling restraint to the `0.15α` vignette on `AlbumDetailScreen`'s hero.
 * One tick higher (`0.18α`) here because Now-Playing's artwork is the focal element and
 * benefits from a touch more grounding. Inner-transparent radius is `0.65f`.
 *
 * **Source-order contract (mandatory):** must be mounted as a sibling of [TrackArtworkCard]
 * within the same parent Box that hosts [CantorDissolution], with source-order:
 * `TrackArtworkCard` → `AlbumArtVignette` → `CantorDissolution`. The vignette paints over the
 * artwork; the dissolution paints over the vignette. Reversing this ordering produces visible
 * regressions (vignette-over-panel during obscura entry).
 *
 * **§ui.U2 acknowledgment:** [graphicsLayer] triggers RenderNode materialization (one extra
 * `vkBeginCommandBuffer` and a `VkImage` framebuffer). The single block here carries `alpha`,
 * `scaleX`, `scaleY`, and `transformOrigin` — all transient-animation-only: alpha during the
 * ~150 ms fade window, scale identity (1f) except during queue-browse entry/exit. Co-located in
 * ONE block per §ui.U2(b) collapse discipline: one RenderNode, not two.
 */
@Composable
internal fun AlbumArtVignette(
    modifier: Modifier = Modifier,
    targetAlpha: Float = 1f,
    queueTransitionScale: Float = 1f,
    scaleTransformOrigin: TransformOrigin = TransformOrigin.Center,
) {
    val brush = remember { albumArtVignetteBrush() }

    Box(
        // §ui.U2 transient-animation-only: this single graphicsLayer carries alpha + the
        // queue-swipe scale (scaleX/scaleY/transformOrigin). Alpha animates during the ~150 ms
        // fade; scale is identity (1f) except during queue-browse entry/exit. One block, four
        // properties — §ui.U2(b) collapse discipline.
        modifier = modifier
            .graphicsLayer {
                alpha = targetAlpha
                scaleX = queueTransitionScale
                scaleY = queueTransitionScale
                transformOrigin = scaleTransformOrigin
            },
    ) {
        Box(
            // Rounded clip so the radial vignette's darkest region — which falls at the SQUARE
            // corners of the bounding box (colorStop 1.0f = MatteBlack) — is cut to the art tile's
            // rounded corners. Without it the darkened square corners overhang the rounded artwork
            // and read as square nubs over LIGHT album art. Matches
            // ARTWORK_PANEL_CORNER_RADIUS_DP used by TrackArtworkCard / CantorDissolution.
            modifier = Modifier
                .matchParentSize()
                .clip(RoundedCornerShape(ARTWORK_PANEL_CORNER_RADIUS_DP.dp))
                .background(brush),
        )
    }
}


/**
 * Resolves the vignette's target alpha from the two suppression inputs.
 *
 * Pure function — no Compose runtime required, directly testable in the JVM tier.
 * Suppression is a logical OR: either condition independently hides the vignette.
 *
 * - [showingObscura]: the Cantor Obscura panel is open (or mid-transition in).
 * - [modeSwapPending]: when true, the vignette is hidden whatever [showingObscura] holds.
 *   No production caller passes it: the ALBUM↔ARTIST toggle commits content directly
 *   (NowPlayingScreen.kt `onModeSwap`) and never writes [showingObscura] false.
 *   Only AlbumArtVignetteAlphaTest exercises this term.
 *
 * @return `1f` when neither condition is active (rest closed — vignette fully visible),
 *   `0f` when either or both conditions are active (vignette fully hidden).
 */
internal fun resolveVignetteTargetAlpha(
    showingObscura: Boolean,
    modeSwapPending: Boolean,
): Float = if (showingObscura || modeSwapPending) 0f else 1f

/**
 * Antiphon mapping — vignette alpha as a continuous function of the dissolution's scrim alpha.
 *
 * Vignette and scrim share one dimming budget. As scrim rises 0 → restOpenScrimAlpha (0.7),
 * vignette falls 1 → 0 by the complementary amount.
 *
 * The 0.7f divisor is doctrinally coupled to `restOpenScrimAlpha` in CantorDissolution.kt;
 * `AntiphonMappingTest.doctrinalCouplingGuard` enforces numerical agreement.
 *
 * Maps the rack-focus scrim's actual alpha (output of [rackFocusMiddleAlpha]) to the
 * complementary vignette alpha. At rest closed (scrim=0): vignette=1. At rest open
 * (scrim=restOpenScrimAlpha=0.7f): vignette=0. Continuous monotonic crossover during transition.
 *
 * @param scrimAlpha the rack-focus middle scrim's current alpha, in [0, restOpenScrimAlpha].
 * @return vignette alpha in [0, 1], inverse-proportional to scrim alpha.
 */
internal fun resolveVignetteAlphaFromScrim(scrimAlpha: Float): Float =
    (1f - (scrimAlpha / 0.7f)).coerceIn(0f, 1f)

/**
 * SDK-branch selector for the vignette mapping mode.
 *
 * This function unconditionally returns
 * [VignetteMappingMode.Antiphon]. Both the modern rack-focus path (API 31+) and the
 * legacy-curtain path (API 29–30) supply a dissolution-layer scrim — API 31+ via
 * `rackFocusMiddleAlpha`, API 29–30 via `legacyCurtainScrimAlpha` — so
 * [resolveVignetteAlphaFromScrim] is the correct mapping for both tiers and no SDK
 * branch is required.
 *
 * The [sdkInt] parameter is retained for call-site symmetry and to allow future
 * non-scrim paths to reinstate SDK branching without a signature change.
 * [VignetteMappingMode.Suppression] is retained as a valid return value for any such
 * future path; it is not currently selected by this function.
 *
 * Extracted as a pure function so [AntiphonMappingTest.T5] can exercise the selector
 * against explicit SDK values without an Android runtime.
 */
internal enum class VignetteMappingMode { Antiphon, Suppression }

internal fun selectVignetteMapping(sdkInt: Int): VignetteMappingMode =
    VignetteMappingMode.Antiphon
