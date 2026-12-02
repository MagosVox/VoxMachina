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

import androidx.compose.foundation.border
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.unit.dp
import com.voxmachinaaudio.player.ui.theme.Auramite
import com.voxmachinaaudio.player.ui.theme.AuramiteDim

/**
 * Battle-worn auramite border for dialog surfaces.
 * Non-uniform golden sweep — brighter at certain angles, fading to near-invisible at others.
 * Consumes the canonical Auramite / AuramiteDim theme constants.
 */

fun Modifier.auramiteBorder(): Modifier = this.border(
    width = 1.dp,
    brush = Brush.sweepGradient(
        0.00f to Auramite.copy(alpha = 0.85f),
        0.12f to AuramiteDim.copy(alpha = 0.35f),
        0.30f to Auramite.copy(alpha = 0.15f),
        0.45f to AuramiteDim.copy(alpha = 0.30f),
        0.55f to Auramite.copy(alpha = 0.10f),
        0.70f to AuramiteDim.copy(alpha = 0.25f),
        0.85f to Auramite.copy(alpha = 0.50f),
        1.00f to Auramite.copy(alpha = 0.85f),
    ),
    shape = RoundedCornerShape(28.dp),
)

/** Variant for the pipeline peek card (14dp corner — between full dialog and dropdown).
 *  Delegates to the alpha-widened overload below at `alpha = 1f` — byte-identical
 *  rendering for every pre-existing zero-arg call site ([RenderPipelineCard]'s two
 *  uses), same widening idiom as [auramiteBorderArtwork]. */
fun Modifier.auramiteBorderCard(): Modifier = this.auramiteBorderCard(alpha = 1f)

/**
 * Primitive-widening overload (same `alpha` parallel as [auramiteBorderArtwork]). Multiplies every
 * sweep-gradient color stop's alpha by [alpha] (coerced `[0, 1]`), so a host
 * surface can dim the ring under a lock/disable condition without stacking a
 * whole-composable [androidx.compose.ui.draw.alpha] on top of it (which would
 * compound with any text-color dimming already applied and read as ABSENT
 * rather than LOCKED). At `alpha = 1f` (the default) every stop's alpha is
 * multiplied by exactly `1f`, so the zero-arg [auramiteBorderCard] delegate
 * above renders byte-identically to the pre-overload shape.
 */
fun Modifier.auramiteBorderCard(alpha: Float): Modifier {
    val a = alpha.coerceIn(0f, 1f)
    return this.border(
        width = 1.dp,
        brush = Brush.sweepGradient(
            0.00f to Auramite.copy(alpha = 0.85f * a),
            0.12f to AuramiteDim.copy(alpha = 0.35f * a),
            0.30f to Auramite.copy(alpha = 0.15f * a),
            0.45f to AuramiteDim.copy(alpha = 0.30f * a),
            0.55f to Auramite.copy(alpha = 0.10f * a),
            0.70f to AuramiteDim.copy(alpha = 0.25f * a),
            0.85f to Auramite.copy(alpha = 0.50f * a),
            1.00f to Auramite.copy(alpha = 0.85f * a),
        ),
        shape = RoundedCornerShape(14.dp),
    )
}

/** Variant for the Cantor Obscura panel — 12dp corner matches TrackArtworkCard's
 *  RoundedCornerShape(12.dp) (the artwork card composable is defined at
 *  NowPlayingScreen.kt and applies the 12.dp shape inside its outer Box). Same
 *  sweep-gradient as the full dialog border ("follow the outline of the album art").
 *
 *  Delegates to the alpha-widened overload below at `alpha = 1f` — byte-identical
 *  rendering for every pre-existing zero-arg call site.
 *   */
fun Modifier.auramiteBorderArtwork(): Modifier = this.auramiteBorderArtwork(alpha = 1f)

/**
 * Primitive-widening overload (same `alpha` parallel as
 * [com.voxmachinaaudio.player.ui.components.verticalScrollbar]). Multiplies EVERY
 * [alpha] (coerced `[0, 1]`), so a host surface can fade the artwork border in/out
 * **in sync with its own reveal/exit animation** instead of a hard pop-in / static
 * sit. At `alpha = 1f` (the default) every stop's alpha is multiplied by exactly
 * `1f` — a proven no-op — so the zero-arg [auramiteBorderArtwork] delegate above,
 * and therefore all of its pre-existing call sites (`CantorObscuraPanel`,
 * `AlbumDetailScreen`, `MemoriaeSacraeSurface`), render byte-identically to the
 * pre-overload shape.
 *
 * The Pressing Sheet passes `alpha = progress` (the reveal-progress value already
 * driving its clip-wipe and `verticalScrollbar` fade) so the border fades coincident
 * with the reveal/exit — no pop at completion, no static border sitting over the
 * un-revealed region.
 */
fun Modifier.auramiteBorderArtwork(alpha: Float): Modifier {
    val a = alpha.coerceIn(0f, 1f)
    return this.border(
        width = 1.dp,
        brush = Brush.sweepGradient(
            0.00f to Auramite.copy(alpha = 0.85f * a),
            0.12f to AuramiteDim.copy(alpha = 0.35f * a),
            0.30f to Auramite.copy(alpha = 0.15f * a),
            0.45f to AuramiteDim.copy(alpha = 0.30f * a),
            0.55f to Auramite.copy(alpha = 0.10f * a),
            0.70f to AuramiteDim.copy(alpha = 0.25f * a),
            0.85f to Auramite.copy(alpha = 0.50f * a),
            1.00f to Auramite.copy(alpha = 0.85f * a),
        ),
        shape = RoundedCornerShape(12.dp),
    )
}

/** Variant for dropdown menus (smaller corner radius). */
fun Modifier.auramiteBorderSmall(): Modifier = this.border(
    width = 0.5.dp,
    brush = Brush.sweepGradient(
        0.00f to Auramite.copy(alpha = 0.70f),
        0.12f to AuramiteDim.copy(alpha = 0.25f),
        0.30f to Auramite.copy(alpha = 0.10f),
        0.45f to AuramiteDim.copy(alpha = 0.20f),
        0.55f to Auramite.copy(alpha = 0.08f),
        0.70f to AuramiteDim.copy(alpha = 0.20f),
        0.85f to Auramite.copy(alpha = 0.40f),
        1.00f to Auramite.copy(alpha = 0.70f),
    ),
    shape = RoundedCornerShape(4.dp),
)
