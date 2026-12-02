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

package com.voxmachinaaudio.player.ui.augury.components

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import com.voxmachinaaudio.player.data.rediscovery.copy.RediscoveryAuguryCopy
import com.voxmachinaaudio.player.ui.theme.LocalTextContrastColors
import com.voxmachinaaudio.player.ui.theme.MatteBlack
import com.voxmachinaaudio.player.ui.theme.VoxMachinaSecundusTheme
import com.voxmachinaaudio.player.ui.util.LocalVoxDimensions

/**
 * Pre-threshold footer rendered below BitPerfectCard when whole_track count < 100.
 *
 * Single ceremonial line. No card chrome, no progress bar, no gamification. Gray-toned.
 * Text: [RediscoveryAuguryCopy.Ceremonial.SUB_THRESHOLD_FOOTER].
 *
 * The footer telegraphs that something unlocks with time, without revealing the mechanism
 * or suggesting the user should take action. Honest absence.
 */
@Composable
public fun SubThresholdFooter(modifier: Modifier = Modifier) {
    val voxDims = LocalVoxDimensions.current

    Box(
        modifier = modifier
            .fillMaxWidth()
            .padding(vertical = voxDims.spacerSm),
        contentAlignment = Alignment.Center,
    ) {
        // fontSize is not overridden — MaterialTheme.typography.bodySmall governs.
        Text(
            text = RediscoveryAuguryCopy.Ceremonial.SUB_THRESHOLD_FOOTER,
            style = MaterialTheme.typography.bodySmall.copy(
                color = LocalTextContrastColors.current.tertiary,
                textAlign = TextAlign.Center,
            ),
            textAlign = TextAlign.Center,
            maxLines = 2,
        )
    }
}

@Preview(name = "SubThresholdFooter — Regular", widthDp = 390)
@Composable
private fun SubThresholdFooterPreview() {
    VoxMachinaSecundusTheme {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .background(MatteBlack)
                .padding(16.dp),
        ) {
            SubThresholdFooter()
        }
    }
}
