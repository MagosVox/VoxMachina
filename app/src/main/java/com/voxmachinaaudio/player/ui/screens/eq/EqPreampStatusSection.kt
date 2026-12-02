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

package com.voxmachinaaudio.player.ui.screens.eq

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.voxmachinaaudio.player.ui.util.LocalVoxDimensions

/**
 * Preamp slider + status badge strip.
 *
 * [PreampSliderRow] followed by [EqStatusStrip], the two composables placed
 * directly beneath the frequency response curve.
 */
@Composable
internal fun EqPreampStatusSection(
    preampDb: Float,
    onPreampChanged: (Float) -> Unit,
    onPreampCommit: () -> Unit,
    preampEnabled: Boolean,
    enabled: Boolean,
    userHeadroomDb: Float,
    isBitPerfect: Boolean,
) {
    val voxDims = LocalVoxDimensions.current

    PreampSliderRow(
        preampDb = preampDb,
        onPreampChanged = onPreampChanged,
        onCommit = onPreampCommit,
        modifier = Modifier.fillMaxWidth().padding(horizontal = voxDims.horizontalPadding),
        // I-ADOPTION-GATED: both BP and adoption are plain interactivity gates on this
        // custom slider; AND them together (no custom-alpha BP path to protect here).
        enabled = preampEnabled,
    )

    EqStatusStrip(
        enabled = enabled,
        preampDb = preampDb,
        userHeadroomDb = userHeadroomDb,
        isBitPerfect = isBitPerfect,
        modifier = Modifier.fillMaxWidth().padding(horizontal = voxDims.horizontalPadding, vertical = 4.dp),
    )
}
