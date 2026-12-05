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

import androidx.compose.animation.core.EaseInOut
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.withTransform
import com.voxmachinaaudio.player.ui.theme.MatteBlack
import kotlin.random.Random

/**
 * Vesper Smoke: a 3840x2160 HEVC clip of white smoke on black, tinted by the current
 * album's palette.
 *
 * Layers, bottom to top:
 * 1. An opaque MatteBlack base, so the multiply draws below have an opaque destination
 *    until the video's first frame arrives.
 * 2. The video layer, [GlassVigilAmbient]'s (silent looped `MediaPlayer` on a
 *    `TextureView`), called with the smoke asset, its own log tag and its own sideways
 *    pan. The layer brings its top darkening gradient with it.
 * 3. The tint: one full-size multiply draw of a vertical gradient, the accent colour down
 *    to 25% of the height, blending to the dominant colour by 75%, and the dominant colour
 *    below. Both colours are first lifted to [VESPER_SMOKE_LIGHTNESS_FLOOR] so a dark cover
 *    still tints the smoke rather than blacking it out. The palette already crossfades on
 *    track change, so the tint needs no animation of its own.
 * 4. The light: one full-size multiply draw of an elliptical radial gradient, white near
 *    the cover's position and darkening to the edges and corners. Its strength breathes
 *    slowly between full and [VESPER_SMOKE_BREATH_LOW_STRENGTH].
 *
 * Both multiply layers are plain draws, with no offscreen layer.
 *
 * The pan is a weighted sum of two sines on the periods and weights of
 * [lissajousOffsetAt] (X only), started at a random time within
 * [VESPER_SMOKE_PAN_START_SPAN_SEC] each time the style is entered, so it does not repeat
 * and does not always begin in the same place.
 *
 * The same composable draws Noospherica, a film of thin lines and nodes: the
 * NOOSPHERICA dispatch arm passes [NOOSPHERICA_ASSET_PATH] and [NOOSPHERICA_LOG_TAG] in
 * place of the smoke's defaults, and the tint, light, breath and pan are the same.
 * It draws Aetheric Motes, a film of drifting dust, the same way: the AETHERIC_MOTES
 * dispatch arm passes [AETHERIC_MOTES_ASSET_PATH] and [AETHERIC_MOTES_LOG_TAG].
 * It draws Lightfall, a film of light streaks, the same way: the LIGHTFALL dispatch arm
 * passes [LIGHTFALL_ASSET_PATH] and [LIGHTFALL_LOG_TAG].
 */

/** Asset path inside `app/src/main/assets/`: the smoke clip, HEVC, no audio track. */
internal const val VESPER_SMOKE_ASSET_PATH: String = "ambient/vesper_smoke/vesper_smoke_compound.mp4"

/** Logcat tag for the smoke clip's player (route-pin diagnostics). */
internal const val VESPER_SMOKE_LOG_TAG: String = "VesperSmokePlaybackHolder"

/** Asset path inside `app/src/main/assets/`: the Noospherica clip, HEVC, no audio track. */
internal const val NOOSPHERICA_ASSET_PATH: String = "ambient/noospherica/noospherica_compound.mp4"

/** Logcat tag for the Noospherica clip's player (route-pin diagnostics). */
internal const val NOOSPHERICA_LOG_TAG: String = "NoosphericaPlaybackHolder"

/** Asset path inside `app/src/main/assets/`: the Aetheric Motes clip, HEVC, no audio track. */
internal const val AETHERIC_MOTES_ASSET_PATH: String = "ambient/aetheric_motes/aetheric_motes_compound.mp4"

/** Logcat tag for the Aetheric Motes clip's player (route-pin diagnostics). */
internal const val AETHERIC_MOTES_LOG_TAG: String = "AethericMotesPlaybackHolder"

/** Asset path inside `app/src/main/assets/`: the Lightfall clip, HEVC, no audio track. */
internal const val LIGHTFALL_ASSET_PATH: String = "ambient/lightfall/lightfall_compound.mp4"

/** Logcat tag for the Lightfall clip's player (route-pin diagnostics). */
internal const val LIGHTFALL_LOG_TAG: String = "LightfallPlaybackHolder"

/** Minimum HSL lightness of either tint colour. */
internal const val VESPER_SMOKE_LIGHTNESS_FLOOR: Float = 0.62f

/** Height fraction at which the tint is solid accent above and starts blending to dominant. */
internal const val VESPER_SMOKE_TINT_UPPER_STOP: Float = 0.25f

/** Height fraction at which the tint has finished blending and is solid dominant below. */
internal const val VESPER_SMOKE_TINT_LOWER_STOP: Float = 0.75f

/** Light centre, as a fraction of the width. */
internal const val VESPER_SMOKE_LIGHT_CENTRE_X: Float = 0.50f

/** Light centre, as a fraction of the height. */
internal const val VESPER_SMOKE_LIGHT_CENTRE_Y: Float = 0.38f

/** Light ellipse horizontal radius, as a fraction of the width. */
internal const val VESPER_SMOKE_LIGHT_RADIUS_X: Float = 0.95f

/** Light ellipse vertical radius, as a fraction of the height. */
internal const val VESPER_SMOKE_LIGHT_RADIUS_Y: Float = 0.62f

/** Light gradient stop positions along the radius (0 = centre, 1 = ellipse edge). */
internal const val VESPER_SMOKE_LIGHT_STOP_0: Float = 0.00f
internal const val VESPER_SMOKE_LIGHT_STOP_1: Float = 0.30f
internal const val VESPER_SMOKE_LIGHT_STOP_2: Float = 0.68f
internal const val VESPER_SMOKE_LIGHT_STOP_3: Float = 1.00f

/** Light gradient stop colours at full strength; the last colour continues past the ellipse. */
internal val VESPER_SMOKE_LIGHT_COLOR_0: Color = Color(0xFFFFFFFF)
internal val VESPER_SMOKE_LIGHT_COLOR_1: Color = Color(0xFFE8E8E8)
internal val VESPER_SMOKE_LIGHT_COLOR_2: Color = Color(0xFFA8A8A8)
internal val VESPER_SMOKE_LIGHT_COLOR_3: Color = Color(0xFF6C6C6C)

/** Light strength at the dim end of the breath; the bright end is 1.0. */
internal const val VESPER_SMOKE_BREATH_LOW_STRENGTH: Float = 0.78f

/** Milliseconds for the light to ease from one end of the breath to the other. */
internal const val VESPER_SMOKE_BREATH_HALF_PERIOD_MS: Int = 28_000

/** The pan starts at a random time in `[0, span)` seconds: twelve primary pan periods. */
internal const val VESPER_SMOKE_PAN_START_SPAN_SEC: Double = 3_600.0

@Composable
fun VesperSmokeAmbient(
    palette: AmbientPalette,
    modifier: Modifier = Modifier,
    assetPath: String = VESPER_SMOKE_ASSET_PATH,
    logTag: String = VESPER_SMOKE_LOG_TAG,
) {
    // The brush is remembered on the two palette colours, so it is rebuilt only while the
    // palette crossfades, not on the video layer's per-frame recomposition (inside that layer).
    val tintBrush = remember(palette.accent, palette.dominant) {
        val accent = liftToLightnessFloor(palette.accent, VESPER_SMOKE_LIGHTNESS_FLOOR)
        val dominant = liftToLightnessFloor(palette.dominant, VESPER_SMOKE_LIGHTNESS_FLOOR)
        Brush.verticalGradient(
            colorStops = arrayOf(
                0.00f to accent,
                VESPER_SMOKE_TINT_UPPER_STOP to accent,
                VESPER_SMOKE_TINT_LOWER_STOP to dominant,
                1.00f to dominant,
            ),
        )
    }

    // The pan: Singularity's two-sine X offset (Y amplitude zero) read at the elapsed time plus
    // a start time drawn once per entry into the style. Remembered so the lambda is stable.
    // With weights summing to 1 and |sin| <= 1, |tx| <= ax * (0.70 + 0.30) = ax at every t,
    // so the amplitude's 0.85 safety factor still keeps the clip edge out of frame.
    val panOffsetAt = remember {
        val startSec = Random.nextDouble(0.0, VESPER_SMOKE_PAN_START_SPAN_SEC)
        val offsetAt: (Double, Int) -> Pair<Double, Double> = { tSec, ax ->
            lissajousOffsetAt(tSec + startSec, SingularityAmplitudes(ax = ax, ay = 0))
        }
        offsetAt
    }

    // The breath is read only inside the draw lambda below, so it redraws and never recomposes.
    val breath by rememberInfiniteTransition(label = "vesperBreath").animateFloat(
        initialValue = 1f,
        targetValue = VESPER_SMOKE_BREATH_LOW_STRENGTH,
        animationSpec = infiniteRepeatable(
            tween(VESPER_SMOKE_BREATH_HALF_PERIOD_MS, easing = EaseInOut),
            RepeatMode.Reverse,
        ),
        label = "vesperBreathStrength",
    )

    // The opaque MatteBlack base gives the multiply an opaque destination before the video's
    // first frame (the TextureView is transparent until then), so the tint shows black, not a wash.
    Box(modifier = modifier.fillMaxSize().background(MatteBlack)) {
        GlassVigilAmbient(
            assetPath = assetPath,
            logTag = logTag,
            driftOffsetAt = panOffsetAt,
        )
        Box(
            modifier = Modifier
                .fillMaxSize()
                .drawBehind { drawRect(brush = tintBrush, blendMode = BlendMode.Multiply) },
        )
        // The light: a circular radial gradient of the ellipse's horizontal radius, squashed
        // vertically by a canvas scale about its centre. The rect is the canvas rect mapped
        // back through that scale, so it still covers the whole canvas. The gradient is built
        // once per size; each frame draws it with alpha = breath. Over the opaque destination,
        // multiply with source alpha s gives dst * (1 - s + s * c) per channel, which is the
        // stop colour c moved toward white by 1 - s.
        Box(
            modifier = Modifier
                .fillMaxSize()
                .drawWithCache {
                    val width = size.width
                    val height = size.height
                    if (width <= 0f || height <= 0f) return@drawWithCache onDrawBehind { }
                    val centre = Offset(width * VESPER_SMOKE_LIGHT_CENTRE_X, height * VESPER_SMOKE_LIGHT_CENTRE_Y)
                    val radiusX = width * VESPER_SMOKE_LIGHT_RADIUS_X
                    val scaleY = height * VESPER_SMOKE_LIGHT_RADIUS_Y / radiusX
                    val lightBrush = Brush.radialGradient(
                        colorStops = arrayOf(
                            VESPER_SMOKE_LIGHT_STOP_0 to VESPER_SMOKE_LIGHT_COLOR_0,
                            VESPER_SMOKE_LIGHT_STOP_1 to VESPER_SMOKE_LIGHT_COLOR_1,
                            VESPER_SMOKE_LIGHT_STOP_2 to VESPER_SMOKE_LIGHT_COLOR_2,
                            VESPER_SMOKE_LIGHT_STOP_3 to VESPER_SMOKE_LIGHT_COLOR_3,
                        ),
                        center = centre,
                        radius = radiusX,
                    )
                    val rectTopLeft = Offset(0f, centre.y - centre.y / scaleY)
                    val rectSize = Size(width, height / scaleY)
                    onDrawBehind {
                        withTransform({ scale(1f, scaleY, centre) }) {
                            drawRect(
                                brush = lightBrush,
                                topLeft = rectTopLeft,
                                size = rectSize,
                                alpha = breath,
                                blendMode = BlendMode.Multiply,
                            )
                        }
                    }
                },
        )
    }
}
