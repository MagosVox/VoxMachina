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

import androidx.compose.animation.core.EaseInOutSine
import androidx.compose.animation.core.InfiniteRepeatableSpec
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State

/**
 * The invitation-register breath of the settings Witness glyph, hoisted so its second user (the Luminous Immersion
 * chevron) shares ONE spec instead of a copy.
 *
 * The values are the glyph's, unchanged: `EaseInOutSine`, 900 ms reversed (a 1.8 s period), alpha 0.55 to 1.0 (the
 * 0.55 floor keeps contrast on MatteBlack), scale 1.0 to 1.25, co-phased on one transition.
 */
internal object WitnessBreath {
    const val HALF_PERIOD_MS = 900
    const val ALPHA_MIN = 0.55f
    const val ALPHA_MAX = 1.0f
    const val SCALE_MIN = 1.0f
    const val SCALE_MAX = 1.25f

    /** The shared animation spec: both floats ride it on the same transition, so they stay co-phased. */
    val spec: InfiniteRepeatableSpec<Float> = infiniteRepeatable(
        animation = tween(durationMillis = HALF_PERIOD_MS, easing = EaseInOutSine),
        repeatMode = RepeatMode.Reverse,
    )
}

/** The two co-phased breath values. Read them inside a draw or graphicsLayer lambda to avoid recomposition. */
internal class WitnessBreathValues(val alpha: State<Float>, val scale: State<Float>)

/** One infinite transition carrying the breath. [label] prefixes the transition's inspector labels. */
@Composable
internal fun rememberWitnessBreath(label: String): WitnessBreathValues {
    val transition = rememberInfiniteTransition(label = "${label}Pulse")
    val alpha = transition.animateFloat(
        initialValue = WitnessBreath.ALPHA_MIN,
        targetValue = WitnessBreath.ALPHA_MAX,
        animationSpec = WitnessBreath.spec,
        label = "${label}Alpha",
    )
    val scale = transition.animateFloat(
        initialValue = WitnessBreath.SCALE_MIN,
        targetValue = WitnessBreath.SCALE_MAX,
        animationSpec = WitnessBreath.spec,
        label = "${label}Scale",
    )
    return WitnessBreathValues(alpha, scale)
}
