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

import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.core.withInfiniteAnimationFrameNanos
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.graphics.graphicsLayer
import com.voxmachinaaudio.player.ui.theme.MatteBlack
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Procedural ambient styles — seven pure Canvas/DrawScope composables.
 * No Coil image layers. No AGSL RuntimeShader. All animated via palette-extracted
 * colors that crossfade on track change.
 *
 * Composables: ChromaticDrift, Bokeh, ForgeHearth, Topographic, Aurora,
 * NoiseWash, Minimal.
 */


/** Orb opacity gain for Chromatic Drift and Bokeh — lifts the field off the black. */
private const val ORB_ALPHA_GAIN = 1.75f

/**
 * Minimum HSL lightness for an orb tint. A dark cover yields a near-black palette,
 * which no opacity can make visible; raising lightness to this floor keeps hue and
 * saturation, so the orbs still carry the cover's colour.
 */
private const val ORB_LIGHTNESS_FLOOR = 0.50f

/** Scales an orb's authored opacity by [ORB_ALPHA_GAIN], clamped to opaque. */
private fun orbAlpha(authored: Float): Float = (authored * ORB_ALPHA_GAIN).coerceAtMost(1f)

/**
 * Raises [c]'s HSL lightness to at least [floor] (default [ORB_LIGHTNESS_FLOOR]), preserving hue and saturation.
 * Colours already at or above the floor pass through unchanged. Pure arithmetic
 * (no `ColorUtils`), so it behaves identically under JVM tests.
 */
internal fun liftToLightnessFloor(c: Color, floor: Float = ORB_LIGHTNESS_FLOOR): Color {
    val r = c.red; val g = c.green; val b = c.blue
    val max = maxOf(r, g, b); val min = minOf(r, g, b)
    val l = (max + min) / 2f
    if (l >= floor) return c
    val d = max - min
    if (d == 0f) return Color.hsl(0f, 0f, floor, c.alpha)
    val s = d / (1f - abs(2f * l - 1f))
    val hue = when (max) {
        r -> 60f * (((g - b) / d) % 6f)
        g -> 60f * ((b - r) / d + 2f)
        else -> 60f * ((r - g) / d + 4f)
    }.let { if (it < 0f) it + 360f else it }
    return Color.hsl(hue, s.coerceIn(0f, 1f), floor, c.alpha)
}

/** The palette with every role lifted to [ORB_LIGHTNESS_FLOOR]. */
private fun AmbientPalette.liftedForOrbs(): AmbientPalette = copy(
    dominant = liftToLightnessFloor(dominant),
    muted = liftToLightnessFloor(muted),
    accent = liftToLightnessFloor(accent),
)

/**
 * A UNIT orb brush, one per palette role, built once per palette: [color] opaque at the centre to clear at radius 1.
 * [drawOrb] places it by a translate and a scale, so a frame moves only the centre and the alpha (the authored opacity,
 * [orbAlpha]) and builds no brush. The gradient is the old one: the same colour to clear over the same radius, its alpha
 * scaled by the draw's, which multiplies the premultiplied result exactly as the stop's own alpha did.
 */
private fun unitOrbBrush(color: Color): Brush =
    Brush.radialGradient(listOf(color.copy(alpha = 1f), Color.Transparent), center = Offset.Zero, radius = 1f)

private fun DrawScope.drawOrb(brush: Brush, cx: Float, cy: Float, r: Float, alpha: Float) {
    if (alpha <= 0f) return
    withTransform({
        translate(cx, cy)
        scale(r, r, pivot = Offset.Zero)
    }) {
        drawCircle(brush = brush, radius = 1f, center = Offset.Zero, alpha = alpha.coerceAtMost(1f))
    }
}


@Composable
internal fun ChromaticDriftAmbient(palette: AmbientPalette, bottomExtension: Float = 0f) {
    val infinite = rememberInfiniteTransition(label = "drift")

    val t1 by infinite.animateFloat(0f, 1f, infiniteRepeatable(tween(15_000, easing = FastOutSlowInEasing), RepeatMode.Reverse), label = "d1")
    val t2 by infinite.animateFloat(0f, 1f, infiniteRepeatable(tween(21_000, easing = FastOutSlowInEasing), RepeatMode.Reverse), label = "d2")
    val t3 by infinite.animateFloat(0f, 1f, infiniteRepeatable(tween(27_000, easing = FastOutSlowInEasing), RepeatMode.Reverse), label = "d3")
    val t4 by infinite.animateFloat(0f, 1f, infiniteRepeatable(tween(19_000, easing = FastOutSlowInEasing), RepeatMode.Reverse), label = "d4")

    // The palette's lifted roles and their unit brushes are built once per palette, not per frame.
    val p = remember(palette) { palette.liftedForOrbs() }
    val dominantBrush = remember(p) { unitOrbBrush(p.dominant) }
    val mutedBrush = remember(p) { unitOrbBrush(p.muted) }
    val accentBrush = remember(p) { unitOrbBrush(p.accent) }

    // Orbs with negative offsets + large radii can paint past layout bounds; fence the top
    // so they cannot reach the status-bar strip. The orb draw sits in its own plain graphics layer
    // INSIDE the fence (the fence clips the layer as it composites it), so the per-frame orb draw re-records this layer only.
    Canvas(modifier = Modifier.fillMaxSize().ambientTopFence().graphicsLayer()) {
        if (size.width <= 0f || size.height <= 0f) return@Canvas
        val w = size.width; val h = size.height
        val r = w * 0.55f

        drawRect(MatteBlack)

        // Orb centers biased to edges/corners — visible around the artwork card.
        // Art card occupies roughly center 86% width, upper-mid vertical zone.
        // Bottom-center orb drifts further down with bottomExtension; two floor
        // orbs fade in to populate the newly exposed zone.
        // Top-left corner
        drawOrb(dominantBrush, w * (-0.05f + 0.20f * t1), h * (-0.02f + 0.15f * t2), r, orbAlpha(0.40f))
        // Top-right corner
        drawOrb(mutedBrush, w * (0.85f + 0.15f * t3), h * (0.0f + 0.18f * t1), r, orbAlpha(0.30f))
        // Left edge, mid
        drawOrb(accentBrush, w * (-0.10f + 0.15f * t2), h * (0.30f + 0.15f * t4), r, orbAlpha(0.35f))
        // Right edge, mid
        drawOrb(dominantBrush, w * (0.90f + 0.15f * t4), h * (0.25f + 0.15f * t3), r, orbAlpha(0.30f))
        // Bottom-center — slides further down as controls collapse
        drawOrb(
            accentBrush, w * (0.35f + 0.30f * t1), h * (0.50f + 0.10f * t2 + 0.30f * bottomExtension), r,
            orbAlpha(0.25f + 0.10f * bottomExtension),
        )
        // Floor-left extension — fades in when collapsed
        drawOrb(mutedBrush, w * (-0.05f + 0.20f * t3), h * (0.80f + 0.12f * t1), r, orbAlpha(0.22f * bottomExtension))
        // Floor-right extension
        drawOrb(dominantBrush, w * (0.80f + 0.20f * t2), h * (0.85f + 0.10f * t4), r, orbAlpha(0.18f * bottomExtension))
    }
}


private data class BokehOrb(
    val baseX: Float, val baseY: Float,
    val radius: Float,
    val alpha: Float,
    val freqX: Int, val freqY: Int,
    val phaseOffsetX: Float, val phaseOffsetY: Float,
    val colorIndex: Int,
)

@Composable
internal fun BokehAmbient(palette: AmbientPalette, bottomExtension: Float = 0f) {
    val orbs = remember {
        val rng = java.util.Random(42)
        (0 until 18).map {
            // Bias positions toward edges: push x away from center (0.5),
            // keep y in the upper portion (visible above scrim).
            val rawX = rng.nextFloat()
            val edgeX = if (rawX < 0.5f) rawX * 0.35f else 0.65f + rawX * 0.35f
            BokehOrb(
                baseX = edgeX, baseY = rng.nextFloat() * 0.55f,
                radius = 0.10f + rng.nextFloat() * 0.14f,
                alpha = 0.12f + rng.nextFloat() * 0.15f,
                freqX = 1 + rng.nextInt(3),  // integer: wraps at 2pi
                freqY = 1 + rng.nextInt(3),
                phaseOffsetX = rng.nextFloat() * (2 * PI).toFloat(),
                phaseOffsetY = rng.nextFloat() * (2 * PI).toFloat(),
                colorIndex = rng.nextInt(3),
            )
        }
    }
    // Extension orbs seeded separately — populate the bottom zone when collapsed.
    val extensionOrbs = remember {
        val rng = java.util.Random(43)
        (0 until 7).map {
            BokehOrb(
                baseX = rng.nextFloat(),
                baseY = 0.62f + rng.nextFloat() * 0.28f,
                radius = 0.12f + rng.nextFloat() * 0.16f,
                alpha = 0.10f + rng.nextFloat() * 0.12f,
                freqX = 1 + rng.nextInt(2),
                freqY = 1 + rng.nextInt(2),
                phaseOffsetX = rng.nextFloat() * (2 * PI).toFloat(),
                phaseOffsetY = rng.nextFloat() * (2 * PI).toFloat(),
                colorIndex = rng.nextInt(3),
            )
        }
    }

    val infinite = rememberInfiniteTransition(label = "bokeh")
    val phase by infinite.animateFloat(
        0f, (2 * PI).toFloat(),
        infiniteRepeatable(tween(30_000, easing = LinearEasing), RepeatMode.Restart),
        label = "bokehPhase",
    )

    // The palette's lifted roles and their unit brushes are built once per palette, not per frame; the orb lists are
    // remembered above, so a frame moves only the centres and the alphas. Its own plain graphics layer: the per-frame draw
    // re-records this layer only.
    val p = remember(palette) { palette.liftedForOrbs() }
    val brushes = remember(p) { listOf(unitOrbBrush(p.dominant), unitOrbBrush(p.muted), unitOrbBrush(p.accent)) }

    Canvas(modifier = Modifier.fillMaxSize().graphicsLayer()) {
        if (size.width <= 0f || size.height <= 0f) return@Canvas
        drawRect(MatteBlack)
        val w = size.width; val h = size.height

        for (orb in orbs) {
            val dx = sin(phase * orb.freqX + orb.phaseOffsetX) * 0.06f
            val dy = cos(phase * orb.freqY + orb.phaseOffsetY) * 0.06f
            drawOrb(brushes[orb.colorIndex], w * (orb.baseX + dx), h * (orb.baseY + dy), w * orb.radius, orbAlpha(orb.alpha))
        }

        // Extension orbs — fade in proportional to bottomExtension
        if (bottomExtension > 0.01f) {
            for (orb in extensionOrbs) {
                val dx = sin(phase * orb.freqX + orb.phaseOffsetX) * 0.06f
                val dy = cos(phase * orb.freqY + orb.phaseOffsetY) * 0.06f
                drawOrb(
                    brushes[orb.colorIndex], w * (orb.baseX + dx), h * (orb.baseY + dy), w * orb.radius,
                    orbAlpha(orb.alpha * bottomExtension),
                )
            }
        }
    }
}

// ==== FORGE HEARTH ====
// Warm firelight from above — concentrated in top half where the gradient scrim
// doesn't suppress it. Breathing radial glow + drifting heat band.

@Composable
internal fun ForgeHearthAmbient(palette: AmbientPalette, bottomExtension: Float = 0f) {
    val infinite = rememberInfiniteTransition(label = "forge")
    val breath by infinite.animateFloat(
        0f, 1f,
        infiniteRepeatable(tween(6_000, easing = FastOutSlowInEasing), RepeatMode.Reverse),
        label = "forgeBreath",
    )
    val wave by infinite.animateFloat(
        0f, 1f,
        infiniteRepeatable(tween(10_000, easing = FastOutSlowInEasing), RepeatMode.Reverse),
        label = "forgeWave",
    )

    val emberBase = remember(palette.dominant) {
        blendColor(Color(0xFFB22200), palette.dominant, 0.35f)
    }
    val emberBright = remember(palette.accent) {
        blendColor(Color(0xFFFF6600), palette.accent, 0.3f)
    }

    // Radial glows + ember plumes can paint past layout
    // bounds; fence the top so they cannot reach the status-bar strip.
    Canvas(modifier = Modifier.fillMaxSize().ambientTopFence()) {
        if (size.width <= 0f || size.height <= 0f) return@Canvas
        val w = size.width; val h = size.height
        drawRect(MatteBlack)

        // Primary radial glow — top-center, where the scrim is transparent.
        // Large radius so it illuminates the artwork card area.
        val glowAlpha = 0.35f + 0.15f * breath
        val glowCenter = Offset(w * 0.5f, h * 0.15f)
        val glowRadius = h * 0.55f
        drawCircle(
            brush = Brush.radialGradient(
                listOf(emberBright.copy(alpha = glowAlpha), Color.Transparent),
                center = glowCenter,
                radius = glowRadius,
            ),
            radius = glowRadius,
            center = glowCenter,
        )

        // Secondary side glow — offset, slower breath, creates asymmetry
        val sideAlpha = 0.20f + 0.10f * (1f - breath)
        val sideCenter = Offset(w * (0.25f + 0.1f * wave), h * 0.25f)
        drawCircle(
            brush = Brush.radialGradient(
                listOf(emberBase.copy(alpha = sideAlpha), Color.Transparent),
                center = sideCenter,
                radius = h * 0.4f,
            ),
            radius = h * 0.4f,
            center = sideCenter,
        )

        // Heat band — drifts across upper-mid area; extends toward bottom when collapsed
        val bandY = h * (0.25f + 0.15f * sin(wave * PI.toFloat() * 2) + 0.45f * bottomExtension)
        val bandAlpha = 0.18f + 0.10f * breath
        drawRect(
            brush = Brush.verticalGradient(
                listOf(Color.Transparent, emberBright.copy(alpha = bandAlpha), Color.Transparent),
                startY = bandY - h * 0.10f,
                endY = bandY + h * 0.10f,
            ),
            size = Size(w, h),
        )

        // Bottom ember glow — rises from the floor when collapsed
        if (bottomExtension > 0.01f) {
            val bottomGlowCenter = Offset(w * 0.5f, h * (1.0f - 0.08f * breath))
            val bottomGlowRadius = h * 0.55f
            drawCircle(
                brush = Brush.radialGradient(
                    listOf(emberBase.copy(alpha = 0.28f * bottomExtension), Color.Transparent),
                    center = bottomGlowCenter,
                    radius = bottomGlowRadius,
                ),
                radius = bottomGlowRadius,
                center = bottomGlowCenter,
            )
        }
    }
}

// ==== TOPOGRAPHIC ====
// Contour lines concentrated in the top 55% where the scrim is transparent.
// Thick strokes with glow (double-draw: wide dim + narrow bright).

@Composable
internal fun TopographicAmbient(palette: AmbientPalette, bottomExtension: Float = 0f) {
    val infinite = rememberInfiniteTransition(label = "topo")
    val phase by infinite.animateFloat(
        0f, (2 * PI).toFloat(),
        infiniteRepeatable(tween(20_000, easing = LinearEasing), RepeatMode.Restart),
        label = "topoPhase",
    )
    val drift by infinite.animateFloat(
        0f, 1f,
        infiniteRepeatable(tween(30_000, easing = FastOutSlowInEasing), RepeatMode.Reverse),
        label = "topoDrift",
    )

    // Topographic floor terminates at the bottom of AmbientBackground's bounds.
    // Compose Canvas's default clip handles the ±0.08h waveform overshoot at the layer's
    // framebuffer extent — no graphicsLayer escape, no out-of-bounds geometry.
    val basePath = remember { Path() }
    val extPath = remember { Path() }

    Canvas(modifier = Modifier.fillMaxSize()) {
        if (size.width <= 0f || size.height <= 0f) return@Canvas
        val w = size.width; val h = size.height
        drawRect(MatteBlack)

        val lineCount = 10
        val glowStroke = Stroke(width = 6f)
        val coreStroke = Stroke(width = 2f)

        // Base lines — always at fixed positions (0.05 to 0.55). Never move.
        for (i in 0 until lineCount) {
            val fraction = 0.05f + (i.toFloat() / (lineCount - 1)) * 0.50f
            val baseY = h * fraction
            val lineColor = if (i % 3 == 0) palette.accent else palette.dominant
            basePath.reset()
            val points = 48
            for (p in 0..points) {
                // xNorm in [0, 1]; eliminates the x/w divide that produces NaN at w=0.
                val xNorm = p.toFloat() / points
                val sineOffset = sin(phase + xNorm * 4f * PI.toFloat() + i * 0.7f) *
                    h * 0.04f * (1f + drift * 0.5f)
                val cosOffset = cos(phase + xNorm * 2f * PI.toFloat() + i * 1.3f + PI.toFloat()) *
                    h * 0.02f
                val y = baseY + sineOffset + cosOffset
                if (p == 0) basePath.moveTo(w * xNorm, y) else basePath.lineTo(w * xNorm, y)
            }
            drawPath(basePath, lineColor.copy(alpha = 0.15f), style = glowStroke)
            drawPath(basePath, lineColor.copy(alpha = 0.40f), style = coreStroke)
        }

        // Extension lines — 8 additional lines spanning [0.58, 1.0] of size.height.
        // Phase offsets staggered by (i + lineCount) so they don't echo the base lines.
        // Lines fade in via bottomExtension; floor stays within AmbientBackground's bounds.
        if (bottomExtension > 0.01f) {
            val extCount = 8
            for (i in 0 until extCount) {
                val fraction = 0.58f + (i.toFloat() / (extCount - 1)) * 0.42f
                val baseY = h * fraction
                val lineColor = if (i % 3 == 0) palette.accent else palette.dominant
                extPath.reset()
                val points = 48
                for (p in 0..points) {
                    // xNorm in [0, 1]; eliminates the x/w divide that produces NaN at w=0.
                    val xNorm = p.toFloat() / points
                    val sineOffset = sin(phase + xNorm * 4f * PI.toFloat() + (i + lineCount) * 0.7f) *
                        h * 0.04f * (1f + drift * 0.5f)
                    val cosOffset = cos(phase + xNorm * 2f * PI.toFloat() + (i + lineCount) * 1.3f + PI.toFloat()) *
                        h * 0.02f
                    val y = baseY + sineOffset + cosOffset
                    if (p == 0) extPath.moveTo(w * xNorm, y) else extPath.lineTo(w * xNorm, y)
                }
                drawPath(extPath, lineColor.copy(alpha = 0.15f * bottomExtension), style = glowStroke)
                drawPath(extPath, lineColor.copy(alpha = 0.40f * bottomExtension), style = coreStroke)
            }
        }
    }
}


@Composable
internal fun AuroraAmbient(palette: AmbientPalette, bottomExtension: Float = 0f) {
    val infinite = rememberInfiniteTransition(label = "aurora")
    val phase by infinite.animateFloat(
        0f, (2 * PI).toFloat(),
        infiniteRepeatable(tween(16_000, easing = LinearEasing), RepeatMode.Restart),
        label = "auroraPhase",
    )
    val drift by infinite.animateFloat(
        0f, 1f,
        infiniteRepeatable(tween(22_000, easing = FastOutSlowInEasing), RepeatMode.Reverse),
        label = "auroraDrift",
    )

    val auroraPath = remember { Path() }

    Canvas(modifier = Modifier.fillMaxSize()) {
        if (size.width <= 0f || size.height <= 0f) return@Canvas
        val w = size.width; val h = size.height
        drawRect(MatteBlack)

        // Base bands always present; two extension bands fade in when collapsed.
        val bands = buildList {
            add(0.20f to palette.dominant.copy(alpha = 0.30f))
            add(0.35f to palette.accent.copy(alpha = 0.25f))
            add(0.50f to palette.muted.copy(alpha = 0.20f))
            add(0.65f to palette.accent.copy(alpha = 0.15f))
            if (bottomExtension > 0.01f) {
                add(0.77f to palette.dominant.copy(alpha = 0.13f * bottomExtension))
                add(0.89f to palette.muted.copy(alpha = 0.10f * bottomExtension))
            }
        }

        bands.forEachIndexed { idx, (baseY, color) ->
            val bandH = h * 0.18f
            auroraPath.reset()
            val points = 40
            for (p in 0..points) {
                // xNorm in [0, 1]; eliminates the x/w divide that produces NaN at w=0.
                val xNorm = p.toFloat() / points
                val yOffset = sin(phase + xNorm * 3f * PI.toFloat() + idx * 2f) *
                    h * 0.05f * (1f + drift * 0.3f)
                val y = h * baseY + yOffset - bandH / 2
                if (p == 0) auroraPath.moveTo(w * xNorm, y) else auroraPath.lineTo(w * xNorm, y)
            }
            for (p in points downTo 0) {
                // xNorm in [0, 1]; eliminates the x/w divide that produces NaN at w=0.
                val xNorm = p.toFloat() / points
                val yOffset = sin(phase + xNorm * 2.5f * PI.toFloat() + idx * 2.5f + PI.toFloat()) *
                    h * 0.04f * (1f + drift * 0.4f)
                val y = h * baseY + yOffset + bandH / 2
                auroraPath.lineTo(w * xNorm, y)
            }
            auroraPath.close()
            drawPath(auroraPath, color)
        }
    }
}


@Composable
internal fun NoiseWashAmbient(palette: AmbientPalette, bottomExtension: Float = 0f) {
    val gridSize = 10
    val time = remember { mutableFloatStateOf(0f) }

    LaunchedEffect(Unit) {
        var last = 0L
        try {
            while (true) {
                withInfiniteAnimationFrameNanos { nanos ->
                    if (last != 0L) {
                        time.floatValue += (nanos - last) / 1_000_000_000f * 0.25f
                    }
                    last = nanos
                }
            }
        } finally {
            // Coroutine cancelled (composition leaving, window destroyed, etc.).
            // No mutable shared state to reset; time.floatValue is composition-local.
        }
    }

    // ambientTopFence permits overdraw down to size.height * 2f — required because the
    // Canvas's size.height is the layout-allocated height (above the controls-collapsed
    // reveal zone). To paint INTO that zone, content must overflow past size.height.
    // Mirrors the ChromaticDrift / ForgeHearth / Bokeh procedural pattern.
    Canvas(modifier = Modifier.fillMaxSize().ambientTopFence()) {
        if (size.width <= 0f || size.height <= 0f) return@Canvas
        val w = size.width; val h = size.height
        drawRect(MatteBlack)

        val cellW = w / gridSize
        val cellH = h / gridSize
        val t = time.floatValue
        val bE = bottomExtension.coerceIn(0f, 1f)

        for (gx in 0 until gridSize) {
            for (gy in 0 until gridSize) {
                val noise = valueNoise(gx.toFloat() + t, gy.toFloat() + t * 0.7f)
                val color = when {
                    noise < 0.33f -> palette.dominant
                    noise < 0.66f -> palette.muted
                    else -> palette.accent
                }
                drawRect(
                    color = color.copy(alpha = 0.15f + noise * 0.18f),
                    topLeft = Offset(gx * cellW, gy * cellH),
                    size = Size(cellW + 1f, cellH + 1f),
                )
            }
        }

        // Bottom-extension band — field doctrine "extends evaluation domain": four
        // additional grid rows below the canonical 10×10, painted at y >= size.height
        // into the overflow zone permitted by ambientTopFence. Cells fade in with bE
        // so the floor zone reveals as a seamless continuation of the noise field
        // when controls collapse — no MatteBlack pass-through. The MatteBlack base
        // is extended first so the band has the same substrate as the canonical grid.
        if (bE > 0.01f) {
            val extensionRows = 4
            drawRect(
                color = MatteBlack,
                topLeft = Offset(0f, h),
                size = Size(w, cellH * extensionRows.toFloat()),
            )
            for (gx in 0 until gridSize) {
                for (k in 0 until extensionRows) {
                    val gy = gridSize + k
                    val noise = valueNoise(gx.toFloat() + t, gy.toFloat() + t * 0.7f)
                    val color = when {
                        noise < 0.33f -> palette.dominant
                        noise < 0.66f -> palette.muted
                        else -> palette.accent
                    }
                    drawRect(
                        color = color.copy(alpha = (0.15f + noise * 0.18f) * bE),
                        topLeft = Offset(gx * cellW, gy * cellH),
                        size = Size(cellW + 1f, cellH + 1f),
                    )
                }
            }
        }
    }
}

private fun valueNoise(x: Float, y: Float): Float {
    val ix = x.toInt(); val iy = y.toInt()
    val fx = x - ix; val fy = y - iy
    val sx = fx * fx * (3 - 2 * fx)
    val sy = fy * fy * (3 - 2 * fy)
    val n00 = hash2d(ix, iy)
    val n10 = hash2d(ix + 1, iy)
    val n01 = hash2d(ix, iy + 1)
    val n11 = hash2d(ix + 1, iy + 1)
    val a = n00 + sx * (n10 - n00)
    val b = n01 + sx * (n11 - n01)
    return a + sy * (b - a)
}

private fun hash2d(x: Int, y: Int): Float {
    var h = x * 374761393 + y * 668265263
    h = (h xor (h ushr 13)) * 1274126177
    return (h and 0x7fffffff).toFloat() / 0x7fffffff.toFloat()
}


@Composable
internal fun MinimalAmbient(palette: AmbientPalette) {
    val infinite = rememberInfiniteTransition(label = "minimal")
    val breath by infinite.animateFloat(
        0.12f, 0.20f,
        infiniteRepeatable(tween(8_000, easing = FastOutSlowInEasing), RepeatMode.Reverse),
        label = "minBreath",
    )

    Canvas(modifier = Modifier.fillMaxSize()) {
        if (size.width <= 0f || size.height <= 0f) return@Canvas
        drawRect(MatteBlack)
        val center = Offset(size.width * 0.5f, size.height * 0.45f)
        val radius = size.height * 0.7f
        drawCircle(
            brush = Brush.radialGradient(
                listOf(palette.dominant.copy(alpha = breath), Color.Transparent),
                center = center,
                radius = radius,
            ),
            radius = radius,
            center = center,
        )
    }
}


private fun blendColor(base: Color, target: Color, fraction: Float): Color {
    return Color(
        red = base.red + (target.red - base.red) * fraction,
        green = base.green + (target.green - base.green) * fraction,
        blue = base.blue + (target.blue - base.blue) * fraction,
        alpha = 1f,
    )
}

/**
 * Computes the trig argument for a topographic or aurora contour line at normalized
 * position [xNorm] (in [0, 1]) with the given [phase], frequency multiplier [freqPi]
 * (as a multiple of PI), and [phaseOffset].
 *
 * Exposed as an internal top-level function for unit-testability of the V1 NaN fix.
 * The algebraic identity `xNorm = p / points` eliminates the `x / w` divide that
 * produced NaN when `w == 0` (Adreno Vulkan SIGSEGV crash class).
 */
internal fun topoTrigArg(xNorm: Float, phase: Float, freqPi: Float, phaseOffset: Float): Float =
    phase + xNorm * freqPi * PI.toFloat() + phaseOffset
