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

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.RadialGradientShader
import androidx.compose.ui.graphics.ShaderBrush
import com.voxmachinaaudio.player.ui.theme.Auramite

/**
 * Auramite-tinted radial halo for the Memoriae Sacrae cornerstone relic art frame.
 *
 * Draws a radial gradient via [Modifier.drawBehind] — Auramite-tinted at the centre
 * fading to fully transparent at the composable's own bounding-box edge (outer draw
 * radius == the measured half-width). The caller sizes the Box to
 * `auramiteHaloDimensions.haloSize × 1.6f` and centres the `haloSize` art frame inside
 * it, so the glow forms a soft transparent margin around the framed relic and never
 * spills past the Box. This composable derives its draw radius purely from the measured
 * width it is given and does NOT read [LocalVoxDimensions] itself.
 *
 * **Surface-register constraint:** the halo is confined to the [modifier]'s bounds
 * (the caller's local area). It MUST NOT bleed across the chamber — callers MUST NOT
 * use [Modifier.fillMaxSize] as the modifier here; instead size the Box to the halo
 * region only. The draw is bounded by the composable's own clip rect.
 *
 * **Slow breath animation:** an [infiniteRepeatable] transition animates a base alpha
 * in the range 0.15f..0.35f over a 7000ms reverse cycle (a slow, organic pulse). A
 * one-time intro envelope (`intro`, 0→1 over 1200ms) multiplies that base so the halo
 * **warms in from fully transparent** on first composition and rises into its living
 * breath — it is not faded in as a discrete element. After the intro settles the
 * effective alpha is the bare 0.15..0.35 breath.
 */
@Composable
public fun AuramiteHalo(modifier: Modifier = Modifier) {
    val breathAlpha by rememberInfiniteTransition(label = "auramite_halo_breath")
        .animateFloat(
            initialValue = 0.15f,
            targetValue  = 0.35f,
            animationSpec = infiniteRepeatable(
                animation  = tween(durationMillis = 7_000),
                repeatMode = RepeatMode.Reverse,
            ),
            label = "auramite_halo_alpha",
        )

    // One-time warm-in envelope: rises 0→1 once so the halo emerges from fully
    // transparent and settles into its breath (the relic is "illuminated, not lit").
    val intro = remember { Animatable(0f) }
    LaunchedEffect(Unit) {
        intro.animateTo(targetValue = 1f, animationSpec = tween(durationMillis = 1_200))
    }

    Box(
        modifier = modifier.drawBehind {
            // Read the animated alphas inside the draw scope so each frame invalidates
            // only the draw phase (not recomposition). Effective alpha = breath × intro.
            val haloAlpha = breathAlpha * intro.value
            val cx = size.width / 2f
            val cy = size.height / 2f
            // Fills the Box: outer radius == the Box half-width (the caller sized the
            // Box to haloSize × 1.6f, so the glow already spreads beyond the art frame).
            val outerRadius = size.width / 2f

            val brush = ShaderBrush(
                RadialGradientShader(
                    center  = Offset(cx, cy),
                    radius  = outerRadius,
                    colors  = listOf(
                        Auramite.copy(alpha = haloAlpha),
                        Auramite.copy(alpha = 0f),
                    ),
                    colorStops = listOf(0f, 1f),
                )
            )
            drawCircle(
                brush  = brush,
                radius = outerRadius,
                center = Offset(cx, cy),
            )
        }
    )
}
