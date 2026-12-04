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
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import com.voxmachinaaudio.player.ui.theme.MatteBlack

/**
 * Vesper Smoke: a 3840x2160 HEVC clip of white smoke on black, tinted by the current
 * album's palette.
 *
 * Beneath everything sits an opaque MatteBlack base, so the tint multiplies against black
 * until the video's first frame arrives.
 * The video layer is [GlassVigilAmbient]'s (same slow sideways pan, silent looped
 * `MediaPlayer` on a `TextureView`), called with the smoke asset and its own log tag. The
 * layer brings its top darkening gradient with it, beneath the tint.
 * Over it, one full-size multiply draw of a vertical gradient: the accent colour down
 * to 25% of the height, blending to the dominant colour by 75%, and the dominant colour
 * below. Both colours are first lifted to [VESPER_SMOKE_LIGHTNESS_FLOOR] so a dark cover
 * still tints the smoke rather than blacking it out. The palette already crossfades on
 * track change, so the tint needs no animation of its own.
 */

/** Asset path inside `app/src/main/assets/`: the smoke clip, HEVC, no audio track. */
internal const val VESPER_SMOKE_ASSET_PATH: String = "ambient/vesper_smoke/vesper_smoke_compound.mp4"

/** Logcat tag for the smoke clip's player (route-pin diagnostics). */
internal const val VESPER_SMOKE_LOG_TAG: String = "VesperSmokePlaybackHolder"

/** Minimum HSL lightness of either tint colour. */
internal const val VESPER_SMOKE_LIGHTNESS_FLOOR: Float = 0.62f

/** Height fraction at which the tint is solid accent above and starts blending to dominant. */
internal const val VESPER_SMOKE_TINT_UPPER_STOP: Float = 0.25f

/** Height fraction at which the tint has finished blending and is solid dominant below. */
internal const val VESPER_SMOKE_TINT_LOWER_STOP: Float = 0.75f

@Composable
fun VesperSmokeAmbient(
    palette: AmbientPalette,
    modifier: Modifier = Modifier,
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

    // The opaque MatteBlack base gives the multiply an opaque destination before the video's
    // first frame (the TextureView is transparent until then), so the tint shows black, not a wash.
    Box(modifier = modifier.fillMaxSize().background(MatteBlack)) {
        GlassVigilAmbient(
            assetPath = VESPER_SMOKE_ASSET_PATH,
            logTag = VESPER_SMOKE_LOG_TAG,
        )
        Box(
            modifier = Modifier
                .fillMaxSize()
                .drawBehind { drawRect(brush = tintBrush, blendMode = BlendMode.Multiply) },
        )
    }
}
