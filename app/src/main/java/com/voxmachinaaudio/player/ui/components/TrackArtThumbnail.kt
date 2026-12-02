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
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.unit.dp
import coil3.compose.AsyncImage
import com.voxmachinaaudio.player.ui.theme.MatteBlack

/**
 * The 40dp track-row art thumbnail — ONE source of truth for the art block
 * shared by the local Tracks-tab row ([SongItem]) and the shared [TrackRow]
 * (which composes it for both the local and network browse arms).
 *
 * Shape:
 * - 40dp box, 4dp corner clip, [MatteBlack] backing behind the image.
 * - [AsyncImage] (NOT SubcomposeAsyncImage — the subcompose variant runs a full
 *   per-row subcomposition, an unneeded cost in a lazy list) with an onError
 *   flag driving the [VinylGroovePlaceholder] fallback, matching the QueueRail
 *   idiom.
 * - `loadFailed` is keyed on [artUri] because lazy lists recycle the slot
 *   across rows; a bare `remember` would bleed one row's load failure onto the
 *   next row bound to the same slot.
 * - Null [artUri] renders the placeholder directly, no box.
 *
 * Row-layout concerns (the 12.dp art→text gap, playing indicators, touch-target
 * floors) stay at the call sites — this composable owns ONLY the thumbnail.
 */
@Composable
fun TrackArtThumbnail(
    artUri: String?,
    modifier: Modifier = Modifier,
) {
    if (artUri != null) {
        var loadFailed by remember(artUri) { mutableStateOf(false) }
        Box(
            modifier = modifier
                .size(40.dp)
                .clip(RoundedCornerShape(4.dp))
                .background(MatteBlack),
            contentAlignment = Alignment.Center,
        ) {
            if (!loadFailed) {
                AsyncImage(
                    model = artUri,
                    contentDescription = null,
                    modifier = Modifier.size(40.dp),
                    onError = { loadFailed = true },
                )
            } else {
                VinylGroovePlaceholder(
                    modifier = Modifier.fillMaxSize(),
                    cornerRadius = 4f,
                    intensity = 0.40f,
                )
            }
        }
    } else {
        VinylGroovePlaceholder(
            modifier = modifier.size(40.dp),
            cornerRadius = 4f,
            intensity = 0.40f,
        )
    }
}
