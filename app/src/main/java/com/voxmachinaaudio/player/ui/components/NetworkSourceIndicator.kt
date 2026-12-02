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

import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Cloud
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import com.voxmachinaaudio.player.ui.util.LocalVoxDimensions

/**
 * Compact network-source indicator — a lone cloud glyph at `colorScheme.primary`.
 *
 * Marks a row's content as sourced from a network (UPnP/DLNA) server rather
 * than local storage. Read-only, non-interactive; the 48dp touch floor is
 * owned by the host row.
 *
 * Single canonical implementation, used by `StreamingLibraryContent.kt`
 * (server rows) and `ContentDirectoryBrowseScreen.kt` (track rows). Sizing via `LocalVoxDimensions`
 * ([glyphXs][com.voxmachinaaudio.player.ui.util.VoxDimensions.glyphXs])
 * per registry.S1/S2.
 *
 * No "NET" caption is rendered beside the glyph: the cloud alone already signals a network source, and a
 * caption would read as redundant clutter.
 */
@Composable
fun NetworkSourceIndicator(modifier: Modifier = Modifier) {
    val voxDims = LocalVoxDimensions.current
    Icon(
        imageVector = Icons.Default.Cloud,
        contentDescription = null,
        tint = MaterialTheme.colorScheme.primary,
        modifier = modifier.size(voxDims.glyphXs),
    )
}
