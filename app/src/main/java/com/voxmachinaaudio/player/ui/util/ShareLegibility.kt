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

package com.voxmachinaaudio.player.ui.util

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import kotlin.math.roundToInt

/**
 * The share image's legibility step: text only, never a hairline,
 * a border or the ground. It applies to the share card's own text and, in share mode only, to the Pipeline
 * Card's and the format panel's; the on-screen cards never call it.
 */
private const val SHARE_TEXT_BRIGHTEN = 0.35f

/**
 * A text colour raised by the share image's step. A translucent colour: `alpha' = a + (1 - a) * 0.35`. An opaque
 * neutral grey (r == g == b, below 255): each channel moves 35% of the way to white, `c' = c + (255 - c) * 0.35`,
 * rounded. Any other opaque colour is unchanged.
 */
internal fun Color.shareLifted(): Color {
    if (alpha < 1f) return copy(alpha = alpha + (1f - alpha) * SHARE_TEXT_BRIGHTEN)
    val r = (red * 255f).roundToInt()
    val g = (green * 255f).roundToInt()
    val b = (blue * 255f).roundToInt()
    if (r != g || g != b || r >= 255) return this
    val lifted = (r + (255 - r) * SHARE_TEXT_BRIGHTEN).roundToInt()
    return Color(lifted, lifted, lifted)
}

/**
 * A text weight raised one step: Light to Normal, Normal to Medium, Medium to SemiBold. SemiBold stays: Outfit
 * declares no Bold face, so a Bold request would resolve to ExtraBold and break the proportions. Bold and ExtraBold
 * are unchanged.
 */
internal fun FontWeight.shareLifted(): FontWeight = when (this) {
    FontWeight.Light -> FontWeight.Normal
    FontWeight.Normal -> FontWeight.Medium
    FontWeight.Medium -> FontWeight.SemiBold
    else -> this
}
