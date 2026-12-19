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

package com.voxmachinaaudio.player.ui.screens

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.rememberTextMeasurer
import com.voxmachinaaudio.player.ui.util.NowPlayingTextHeights
import com.voxmachinaaudio.player.ui.util.VoxDimensions

/**
 * The text heights the screenshot mirrors hand to `resolveNowPlayingBudget`, measured in composition by the screen's own
 * [measureNowPlayingText] (the same styles, the same single-line sample, the same content width), so a mirror and the
 * screen see the same budget. Call it inside the app theme, so `MaterialTheme.typography` is the screen's.
 */
@Composable
internal fun rememberMirrorTextHeights(dims: VoxDimensions, contentWidthDp: Float): NowPlayingTextHeights {
    val measurer = rememberTextMeasurer()
    val density = LocalDensity.current
    val typography = MaterialTheme.typography
    return remember(measurer, density, typography, dims.trackTitleDeltaSp, dims.artistNameDeltaSp, contentWidthDp) {
        measureNowPlayingText(measurer, density, typography, dims, contentWidthDp)
    }
}
