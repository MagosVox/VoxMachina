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
import android.graphics.Bitmap
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableFloatState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import com.voxmachinaaudio.player.ui.theme.MatteBlack
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * Procedural ambient styles — seven pure Canvas/DrawScope composables.
 * No Coil image layers. No AGSL RuntimeShader. All animated via palette-extracted
 * colors that crossfade on track change.
 *
 * Composables: ChromaticDrift, Bokeh, ForgeHearth (glows and rising embers), Topographic
 * (marching-squares contour lines of a drifting noise field), Aurora (vertex-coloured light curtains),
 * NoiseWash (a small bitmap of the noise field, drawn filtered), Minimal.
 *
 * Chromatic Drift, Bokeh, Topographic, Aurora and Noise Wash draw from the palette lifted to
 * [ORB_LIGHTNESS_FLOOR], so a dark cover still shows its hue; Minimal lifts its one colour the same way.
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
// doesn't suppress it. Breathing radial glow + drifting heat band, with embers rising from the glow
// (and from the floor glow when the controls collapse).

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
    val emberBrightBrush = remember(emberBright) { unitOrbBrush(emberBright) }
    val emberBaseBrush = remember(emberBase) { unitOrbBrush(emberBase) }

    // Rising embers: a bounded spark field stepped on the frame clock. Positions are fractions of the canvas
    // (x of the width, y of the height; speeds per second), so emission needs no canvas size.
    val embers = remember { SparkField(EMBER_MAX_COUNT) }
    val emberRng = remember { java.util.Random(EMBER_SEED) }
    val emberTime = remember { mutableFloatStateOf(0f) }
    val floorShare = rememberUpdatedState(bottomExtension.coerceIn(0f, 1f))
    LaunchedEffect(Unit) {
        var last = 0L
        var upperDue = 0f
        var floorDue = 0f
        while (true) {
            withInfiniteAnimationFrameNanos { nanos ->
                val dt = if (last == 0L) 0f else min(MAX_FRAME_DT, (nanos - last) / 1_000_000_000f)
                last = nanos
                upperDue += dt * EMBER_UPPER_RATE
                floorDue += dt * EMBER_FLOOR_RATE * floorShare.value
                while (upperDue >= 1f) { upperDue -= 1f; emitEmber(embers, emberRng, fromFloor = false) }
                while (floorDue >= 1f) { floorDue -= 1f; emitEmber(embers, emberRng, fromFloor = true) }
                embers.step(dt, EMBER_GRAVITY, 1f)
                emberTime.floatValue += dt
            }
        }
    }

    // Radial glows + ember plumes can paint past layout
    // bounds; fence the top so they cannot reach the status-bar strip.
    Canvas(modifier = Modifier.fillMaxSize().ambientTopFence()) {
        if (size.width <= 0f || size.height <= 0f) return@Canvas
        val w = size.width; val h = size.height
        val emberClock = emberTime.floatValue // read: redraw each time the embers step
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

        // Embers: young ones burn bright and cool to the deeper colour as their life falls (two brushes, alpha split by
        // life); each flickers on its own phase.
        val minSide = min(w, h)
        for (i in 0 until embers.size) {
            val e = embers[i]
            val life = e.life.coerceIn(0f, 1f)
            val wobble = sin(life * 9f + e.size * 1000f) * minSide * 0.004f
            val flicker = 0.75f + 0.25f * sin(e.size * 7000f + emberClock * 9f)
            val a = life * (0.5f + 0.5f * life) * flicker
            val cx = w * e.x + wobble; val cy = h * e.y; val r = minSide * e.size
            drawOrb(emberBaseBrush, cx, cy, r, a * (1f - life))
            drawOrb(emberBrightBrush, cx, cy, r, a * life)
        }
    }
}

private const val EMBER_MAX_COUNT = 48
private const val EMBER_SEED = 11L
private const val EMBER_UPPER_RATE = 9f
private const val EMBER_FLOOR_RATE = 4f
private const val EMBER_GRAVITY = -0.01f

/**
 * Adds one ember to [field], in canvas fractions: from the glow region (centre third, 0.35 to 0.55 of the height) or,
 * with [fromFloor], from the floor glow. It rises with a slight sideways drift and lives two to four seconds; its size
 * is a fraction of the canvas's shorter side.
 */
private fun emitEmber(field: SparkField, rng: java.util.Random, fromFloor: Boolean) {
    val x = if (fromFloor) 0.2f + 0.6f * rng.nextFloat() else 0.34f + 0.32f * rng.nextFloat()
    val y = if (fromFloor) 0.90f + 0.10f * rng.nextFloat() else 0.35f + 0.20f * rng.nextFloat()
    field.emit(
        x = x, y = y,
        vx = (rng.nextFloat() - 0.5f) * 0.03f,
        vy = -(0.05f + 0.05f * rng.nextFloat()),
        life = 1f,
        maxLife = 2f + 2f * rng.nextFloat(),
        size = 0.005f + 0.006f * rng.nextFloat(),
    )
}

// ==== TOPOGRAPHIC ====
// True iso-contours of a slowly changing landscape, extracted by marching squares from a noise field sampled
// once per frame. Contours stay at full strength down to 0.45 of the height, where the scrim is transparent, then
// ease to the bottomExtension strength by 0.70. Every fourth level is an index contour, drawn twice (a wide dim glow
// and a narrow bright core); the others are single hairlines.

private const val TOPO_COLS = 64
private const val TOPO_MAX_ROWS = 140
private const val TOPO_LEVEL_COUNT = 12
private const val TOPO_LEVEL_LOW = 0.22f
private const val TOPO_LEVEL_STEP = 0.045f
private const val TOPO_INDEX_EVERY = 4
private const val TOPO_REFERENCE_WIDTH = 1440f
private const val TOPO_FADE_FROM = 0.45f
private const val TOPO_FADE_TO = 0.70f

/** The contour strokes (glow 6 px, index core 2.5 px, hairline 1.2 px at a 1440 px width), scaled with the canvas width and rebuilt only when it changes. */
private class TopoStrokes {
    private var scale = -1f
    var glow = Stroke(width = 6f, cap = StrokeCap.Round)
        private set
    var index = Stroke(width = 2.5f, cap = StrokeCap.Round)
        private set
    var hair = Stroke(width = 1.2f, cap = StrokeCap.Round)
        private set

    fun update(w: Float) {
        val k = w / TOPO_REFERENCE_WIDTH
        if (k == scale) return
        scale = k
        glow = Stroke(width = 6f * k, cap = StrokeCap.Round)
        index = Stroke(width = 2.5f * k, cap = StrokeCap.Round)
        hair = Stroke(width = 1.2f * k, cap = StrokeCap.Round)
    }
}

/**
 * The contour brushes: full strength down to [TOPO_FADE_FROM] of the height, easing to the bottom-extension strength
 * by [TOPO_FADE_TO]. Rebuilt only when the height, the palette or the strength (quantised to 1/32) changes.
 */
private class TopoBrushes {
    private var height = -1f
    private var strength = -1
    private var palette: AmbientPalette? = null
    var index: Brush = Brush.verticalGradient(listOf(Color.Transparent, Color.Transparent))
        private set
    var hair: Brush = index
        private set

    fun update(h: Float, p: AmbientPalette, bottomExtension: Float) {
        val q = (bottomExtension.coerceIn(0f, 1f) * 32f).roundToInt()
        if (h == height && q == strength && p == palette) return
        height = h; strength = q; palette = p
        index = fadeBrush(p.accent, q / 32f, h)
        hair = fadeBrush(p.dominant, q / 32f, h)
    }

    private fun fadeBrush(c: Color, floor: Float, h: Float): Brush = Brush.verticalGradient(
        TOPO_FADE_FROM to c,
        TOPO_FADE_TO to c.copy(alpha = floor),
        1f to c.copy(alpha = floor),
        startY = 0f,
        endY = h,
    )
}

/**
 * A running clock in seconds times [speed], advanced on the frame clock. Reading `floatValue` in a draw block
 * redraws that block every frame.
 */
@Composable
private fun rememberFrameTime(speed: Float): MutableFloatState {
    val time = remember { mutableFloatStateOf(0f) }
    LaunchedEffect(Unit) {
        var last = 0L
        while (true) {
            withInfiniteAnimationFrameNanos { nanos ->
                if (last != 0L) {
                    time.floatValue += min(MAX_FRAME_DT, (nanos - last) / 1_000_000_000f) * speed
                }
                last = nanos
            }
        }
    }
    return time
}

/**
 * Marching squares over [field], a row-major grid of [cols] x [rows] samples: calls [emit] once per line segment of
 * the iso-contour at [level], as (x0, y0, x1, y1) in grid units (x in [0, cols - 1], y in [0, rows - 1]). A corner is
 * inside when its sample is at or above [level]; segment ends sit on cell edges, linearly interpolated between the two
 * samples. In the two saddle cells (opposite corners inside) the cell-centre average decides whether the inside corners
 * join or stay apart. A grid smaller than 2 x 2 emits nothing.
 */
internal inline fun contourSegments(
    field: FloatArray,
    cols: Int,
    rows: Int,
    level: Float,
    emit: (Float, Float, Float, Float) -> Unit,
) {
    if (cols < 2 || rows < 2 || field.size < cols * rows) return
    for (r in 0 until rows - 1) {
        for (c in 0 until cols - 1) {
            val tl = field[r * cols + c]
            val tr = field[r * cols + c + 1]
            val br = field[(r + 1) * cols + c + 1]
            val bl = field[(r + 1) * cols + c]
            val code = (if (tl >= level) 1 else 0) or (if (tr >= level) 2 else 0) or
                (if (br >= level) 4 else 0) or (if (bl >= level) 8 else 0)
            if (code == 0 || code == 15) continue
            // Edge crossings: top, right, bottom, left.
            val topT = if (tr != tl) ((level - tl) / (tr - tl)).coerceIn(0f, 1f) else 0.5f
            val rightT = if (br != tr) ((level - tr) / (br - tr)).coerceIn(0f, 1f) else 0.5f
            val bottomT = if (br != bl) ((level - bl) / (br - bl)).coerceIn(0f, 1f) else 0.5f
            val leftT = if (bl != tl) ((level - tl) / (bl - tl)).coerceIn(0f, 1f) else 0.5f
            val x0 = c.toFloat(); val y0 = r.toFloat()
            val topX = x0 + topT; val topY = y0
            val rightX = x0 + 1f; val rightY = y0 + rightT
            val bottomX = x0 + bottomT; val bottomY = y0 + 1f
            val leftX = x0; val leftY = y0 + leftT
            when (code) {
                1, 14 -> emit(leftX, leftY, topX, topY)
                2, 13 -> emit(topX, topY, rightX, rightY)
                3, 12 -> emit(leftX, leftY, rightX, rightY)
                4, 11 -> emit(rightX, rightY, bottomX, bottomY)
                6, 9 -> emit(topX, topY, bottomX, bottomY)
                7, 8 -> emit(leftX, leftY, bottomX, bottomY)
                5, 10 -> {
                    val centreInside = (tl + tr + br + bl) * 0.25f >= level
                    // Code 5 has top-left and bottom-right inside; code 10 has top-right and bottom-left inside.
                    // Inside corners joined: the segments cut off the two outside corners; otherwise they cut off the inside ones.
                    val cutTopRight = (code == 5) == centreInside
                    if (cutTopRight) {
                        emit(topX, topY, rightX, rightY)
                        emit(leftX, leftY, bottomX, bottomY)
                    } else {
                        emit(leftX, leftY, topX, topY)
                        emit(rightX, rightY, bottomX, bottomY)
                    }
                }
            }
        }
    }
}

@Composable
internal fun TopographicAmbient(palette: AmbientPalette, bottomExtension: Float = 0f) {
    val time = rememberFrameTime(1f)
    val p = remember(palette) { palette.liftedForOrbs() }

    // The sampled field, the brushes and the two paths are allocated once; a frame rewrites the field and resets the
    // paths. The geometry stays inside the box.
    val field = remember { FloatArray(TOPO_COLS * TOPO_MAX_ROWS) }
    val brushes = remember { TopoBrushes() }
    val strokes = remember { TopoStrokes() }
    val indexPath = remember { Path() }
    val hairPath = remember { Path() }

    Canvas(modifier = Modifier.fillMaxSize()) {
        if (size.width <= 0f || size.height <= 0f) return@Canvas
        val w = size.width; val h = size.height
        drawRect(MatteBlack)

        val rows = (TOPO_COLS * h / w).roundToInt().coerceIn(2, TOPO_MAX_ROWS)
        val t = time.floatValue
        brushes.update(h, p, bottomExtension)
        strokes.update(w)
        // Two noise layers drifting at different speeds, so the landscape changes shape as well as moving. The grid is
        // dense, so contours read as curves; the field is laid out in a fixed 27-unit width whatever the density.
        // Coordinates stay non-negative (time only grows), as valueNoise requires.
        val step = 27f / (TOPO_COLS - 1)
        for (gy in 0 until rows) {
            for (gx in 0 until TOPO_COLS) {
                val fx = gx * step; val fy = gy * step
                val a = valueNoise(fx * 0.14f + t * 0.08f, fy * 0.14f + t * 0.05f)
                val b = valueNoise(fx * 0.23f + t * 0.11f + 7.3f, fy * 0.23f + t * 0.03f + 3.1f)
                field[gy * TOPO_COLS + gx] = 0.65f * a + 0.35f * b
            }
        }

        val sx = w / (TOPO_COLS - 1)
        val sy = h / (rows - 1)
        indexPath.reset()
        hairPath.reset()
        // Every fourth level is an index contour (accent, with a glow); the others are fine hairlines.
        for (i in 0 until TOPO_LEVEL_COUNT) {
            val level = TOPO_LEVEL_LOW + i * TOPO_LEVEL_STEP
            val target = if (i % TOPO_INDEX_EVERY == 0) indexPath else hairPath
            contourSegments(field, TOPO_COLS, rows, level) { x0, y0, x1, y1 ->
                target.moveTo(x0 * sx, y0 * sy)
                target.lineTo(x1 * sx, y1 * sy)
            }
        }
        drawPath(hairPath, brushes.hair, alpha = 0.22f, style = strokes.hair)
        drawPath(indexPath, brushes.index, alpha = 0.15f, style = strokes.glow)
        drawPath(indexPath, brushes.index, alpha = 0.45f, style = strokes.index)
    }
}

// ==== AURORA ====
// Light curtains, each a mesh of vertex-coloured triangles added together over black, so overlaps brighten and no edge
// exists anywhere: every column's vertical profile (clear at the top, rising to a peak a little above the lower edge,
// falling back to clear just below it) bends with the wave. The colour drifts along each curtain between two palette
// roles. The wave is a long slow swell plus a smaller, faster ripple travelling the other way.

private val AURORA_BASE_Y = floatArrayOf(0.42f, 0.54f, 0.66f, 0.78f, 0.88f)
private val AURORA_STRENGTH = floatArrayOf(1.0f, 0.85f, 0.75f, 0.65f, 0.55f)

/** The two palette roles each curtain blends between along its width: 0 dominant, 1 muted, 2 accent. */
private val AURORA_ROLE_A = intArrayOf(0, 2, 1, 2, 0)
private val AURORA_ROLE_B = intArrayOf(2, 1, 0, 0, 1)
private const val AURORA_BASE_COUNT = 3
private const val AURORA_COLS = 49
private const val AURORA_ROWS = 11
private const val AURORA_VERTS = AURORA_COLS * AURORA_ROWS
private const val AURORA_INDEX_COUNT = (AURORA_COLS - 1) * (AURORA_ROWS - 1) * 6

/** Curtain height above its lower edge, and the fade-out distance below it, as fractions of h. */
private const val AURORA_HEIGHT = 0.34f
private const val AURORA_BELOW = 0.05f

/** Position of the brightness peak down the profile (0 top, 1 bottom): a little above the lower edge. */
private const val AURORA_PEAK_AT = 0.80f
private const val AURORA_PEAK_ALPHA = 0.50f

/** The profile's opacity per row, 0 at the first and last rows: a rising curve to the peak, a smooth fall after it. */
private fun auroraProfile(): FloatArray = FloatArray(AURORA_ROWS) { r ->
    val u = r.toFloat() / (AURORA_ROWS - 1)
    if (u <= AURORA_PEAK_AT) {
        val t = u / AURORA_PEAK_AT
        t * t * t
    } else {
        val t = (u - AURORA_PEAK_AT) / (1f - AURORA_PEAK_AT)
        1f - t * t * (3f - 2f * t)
    }
}

/** Triangle indices for the [AURORA_ROWS] x [AURORA_COLS] vertex grid, two triangles per cell. */
private fun auroraIndices(): ShortArray {
    val idx = ShortArray(AURORA_INDEX_COUNT)
    var n = 0
    for (r in 0 until AURORA_ROWS - 1) {
        for (c in 0 until AURORA_COLS - 1) {
            val a = r * AURORA_COLS + c
            val b = a + 1
            val d = a + AURORA_COLS
            val e = d + 1
            idx[n++] = a.toShort(); idx[n++] = b.toShort(); idx[n++] = d.toShort()
            idx[n++] = b.toShort(); idx[n++] = e.toShort(); idx[n++] = d.toShort()
        }
    }
    return idx
}

/** The curtain's lower-edge offset from its nominal line at [xNorm]: a long swell plus a counter-travelling ripple. */
private fun auroraWave(xNorm: Float, phase: Float, drift: Float, idx: Int, h: Float): Float =
    sin(phase + xNorm * 1.7f * PI.toFloat() + idx * 2f) * h * 0.035f * (1f + drift * 0.3f) +
        sin(-2f * phase + xNorm * 5.3f * PI.toFloat() + idx * 1.3f) * h * 0.012f

@Composable
internal fun AuroraAmbient(palette: AmbientPalette, bottomExtension: Float = 0f) {
    val infinite = rememberInfiniteTransition(label = "aurora")
    val phase by infinite.animateFloat(
        0f, (2 * PI).toFloat(),
        infiniteRepeatable(tween(28_571, easing = LinearEasing), RepeatMode.Restart),
        label = "auroraPhase",
    )
    val drift by infinite.animateFloat(
        0f, 1f,
        infiniteRepeatable(tween(15_714, easing = FastOutSlowInEasing), RepeatMode.Reverse),
        label = "auroraDrift",
    )

    // Allocated once and rewritten in place each frame: the mesh, its colours, the fixed triangle indices, the
    // profile and the additive paint.
    val verts = remember { FloatArray(AURORA_VERTS * 2) }
    val colors = remember { IntArray(AURORA_VERTS) }
    val columnRgb = remember { IntArray(AURORA_COLS) }
    val indices = remember { auroraIndices() }
    val profile = remember { auroraProfile() }
    val meshPaint = remember {
        android.graphics.Paint().apply { blendMode = android.graphics.BlendMode.PLUS }
    }
    val p = remember(palette) { palette.liftedForOrbs() }
    val roles = remember(p) { listOf(p.dominant, p.muted, p.accent) }

    Canvas(modifier = Modifier.fillMaxSize()) {
        if (size.width <= 0f || size.height <= 0f) return@Canvas
        val w = size.width; val h = size.height
        drawRect(MatteBlack)

        // Three curtains always; two extension curtains fade in when collapsed.
        val bE = bottomExtension.coerceIn(0f, 1f)
        val bandCount = if (bE > 0.01f) AURORA_BASE_Y.size else AURORA_BASE_COUNT
        val top = h * AURORA_HEIGHT
        val below = h * AURORA_BELOW

        drawIntoCanvas { canvas ->
            for (idx in 0 until bandCount) {
                val strength = if (idx < AURORA_BASE_COUNT) AURORA_STRENGTH[idx] else AURORA_STRENGTH[idx] * bE
                val peak = AURORA_PEAK_ALPHA * strength
                val nominalLower = h * AURORA_BASE_Y[idx]
                val colorA = roles[AURORA_ROLE_A[idx]]
                val colorB = roles[AURORA_ROLE_B[idx]]
                for (c in 0 until AURORA_COLS) {
                    // xNorm in [0, 1]; eliminates the x/w divide that produces NaN at w=0.
                    val xNorm = c.toFloat() / (AURORA_COLS - 1)
                    // The colour mix drifts along the width and with the phase.
                    val mix = 0.5f + 0.5f * sin(phase + xNorm * 2.2f * PI.toFloat() + idx * 1.7f)
                    columnRgb[c] = blendColor(colorA, colorB, mix).toArgb() and 0x00FFFFFF
                    val lower = nominalLower + auroraWave(xNorm, phase, drift, idx, h)
                    for (r in 0 until AURORA_ROWS) {
                        val u = r.toFloat() / (AURORA_ROWS - 1)
                        val v = r * AURORA_COLS + c
                        verts[v * 2] = w * xNorm
                        verts[v * 2 + 1] = (lower - top + u * (top + below)).coerceIn(0f, h)
                        colors[v] = ((profile[r] * peak * 255f).toInt().coerceIn(0, 255) shl 24) or columnRgb[c]
                    }
                }
                canvas.nativeCanvas.drawVertices(
                    android.graphics.Canvas.VertexMode.TRIANGLES, AURORA_VERTS * 2, verts, 0, null, 0,
                    colors, 0, indices, 0, AURORA_INDEX_COUNT, meshPaint,
                )
            }
        }
    }
}

// ==== NOISE WASH ====
// The noise field as a small bitmap, rewritten each frame and drawn scaled with bilinear filtering, so the colour
// changes smoothly with no visible cells. Low noise is clear (black shows through), the middle is the dominant colour
// and the high end the accent.

private const val WASH_COLS = 36
private const val WASH_BOX_ROWS = 50
private const val WASH_EXTENSION_ROWS = 20
private const val WASH_ROWS = WASH_BOX_ROWS + WASH_EXTENSION_ROWS
private const val WASH_MAX_ALPHA = 0.42f

/** Smoothstep of [x] between [lo] and [hi]. */
internal fun smoothstep(lo: Float, hi: Float, x: Float): Float {
    val t = ((x - lo) / (hi - lo)).coerceIn(0f, 1f)
    return t * t * (3f - 2f * t)
}

/** The wash pixel (ARGB) for contrast-mapped noise [s]: dominant through the lower half blending to accent at the top, alpha 0.42 x [s] x [gain]. */
internal fun washPixel(s: Float, palette: AmbientPalette, gain: Float): Int =
    blendColor(palette.dominant, palette.accent, ((s - 0.5f) * 2f).coerceIn(0f, 1f))
        .copy(alpha = WASH_MAX_ALPHA * s * gain)
        .toArgb()

@Composable
internal fun NoiseWashAmbient(palette: AmbientPalette, bottomExtension: Float = 0f) {
    val time = rememberFrameTime(0.25f)
    val p = remember(palette) { palette.liftedForOrbs() }

    // Allocated once: the bitmap, its image wrapper and the pixel array a frame rewrites.
    val bitmap = remember { Bitmap.createBitmap(WASH_COLS, WASH_ROWS, Bitmap.Config.ARGB_8888) }
    val image = remember(bitmap) { bitmap.asImageBitmap() }
    val pixels = remember { IntArray(WASH_COLS * WASH_ROWS) }

    // ambientTopFence permits overdraw down to size.height * 2f — required because the
    // Canvas's size.height is the layout-allocated height (above the controls-collapsed
    // reveal zone). To paint INTO that zone, content must overflow past size.height.
    // Mirrors the ChromaticDrift / ForgeHearth fenced pattern.
    Canvas(modifier = Modifier.fillMaxSize().ambientTopFence()) {
        if (size.width <= 0f || size.height <= 0f) return@Canvas
        val w = size.width; val h = size.height
        drawRect(MatteBlack)

        val cellH = h / WASH_BOX_ROWS
        val t = time.floatValue
        val bE = bottomExtension.coerceIn(0f, 1f)

        // Field coordinates span a 10 x 14 domain (10 x 10 over the box, 4 more rows below it) at a low frequency, with a second
        // octave at 0.35 weight; the extension rows below the box fade in with bE. Offsets keep them non-negative.
        val dx = 10f / WASH_COLS
        val dy = 10f / WASH_BOX_ROWS
        for (gy in 0 until WASH_ROWS) {
            val rowGain = if (gy < WASH_BOX_ROWS) 1f else if (bE > 0.01f) bE else 0f
            val fy = (gy + 0.5f) * dy
            for (gx in 0 until WASH_COLS) {
                val fx = (gx + 0.5f) * dx
                val a = valueNoise(fx * 0.6f + t, fy * 0.6f + t * 0.7f)
                val b = valueNoise(fx * 1.3f + 17.3f + t * 1.4f, fy * 1.3f + 5.1f + t)
                val s = smoothstep(0.30f, 0.75f, (a + 0.35f * b) / 1.35f)
                pixels[gy * WASH_COLS + gx] = washPixel(s, p, rowGain)
            }
        }
        bitmap.setPixels(pixels, 0, WASH_COLS, 0, 0, WASH_COLS, WASH_ROWS)

        // Bottom-extension band — extends the evaluation domain: extra field rows below the box, painted at
        // y >= size.height into the overflow zone permitted by ambientTopFence, over a MatteBlack substrate.
        if (bE > 0.01f) {
            drawRect(
                color = MatteBlack,
                topLeft = Offset(0f, h),
                size = Size(w, cellH * WASH_EXTENSION_ROWS),
            )
        }
        drawImage(
            image = image,
            srcOffset = IntOffset.Zero,
            srcSize = IntSize(WASH_COLS, WASH_ROWS),
            dstOffset = IntOffset.Zero,
            dstSize = IntSize(ceil(w).toInt(), ceil(cellH * WASH_ROWS).toInt()),
            filterQuality = FilterQuality.Low,
        )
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

    val dominant = remember(palette.dominant) { liftToLightnessFloor(palette.dominant) }

    Canvas(modifier = Modifier.fillMaxSize()) {
        if (size.width <= 0f || size.height <= 0f) return@Canvas
        drawRect(MatteBlack)
        val center = Offset(size.width * 0.5f, size.height * 0.45f)
        val radius = size.height * 0.7f
        drawCircle(
            brush = Brush.radialGradient(
                listOf(dominant.copy(alpha = breath), Color.Transparent),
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
