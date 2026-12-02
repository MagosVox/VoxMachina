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

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.voxmachinaaudio.player.ui.theme.DimWhite
import com.voxmachinaaudio.player.ui.theme.LocalTextContrastColors
import com.voxmachinaaudio.player.ui.util.LocalVoxDimensions

/**
 * Ghost track item -- greyed-out placeholder for tracks not available on this device.
 * Mirrors [SongItem] layout but non-interactive (no click, no long-press).
 * Swipe-to-delete handled by the parent [SwipeToDismissBox].
 */
@Composable
fun GhostSongItem(
    displayTitle: String,
    displayArtist: String?,
    modifier: Modifier = Modifier,
) {
    val voxDims = LocalVoxDimensions.current
    Row(
        modifier = modifier
            .fillMaxWidth()
            .alpha(0.45f)
            // vertical = spacerSm — mirrors SongItem's row-rhythm
            // (this composable interleaves with SongItem in playlist lists;
            // a stale 8.dp here would fracture the shared rhythm mid-list).
            .padding(horizontal = voxDims.horizontalPadding, vertical = voxDims.spacerSm),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        VinylGroovePlaceholder(
            modifier = Modifier.size(40.dp),
            cornerRadius = 4f,
            intensity = 0.40f,
        )
        Spacer(modifier = Modifier.width(12.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = displayTitle,
                style = MaterialTheme.typography.bodyLarge,
                color = DimWhite,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = "Not available on this device",
                style = MaterialTheme.typography.bodySmall,
                color = LocalTextContrastColors.current.tertiary,
                maxLines = 1,
            )
        }
    }
}
