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

package com.voxmachinaaudio.player.ui.screens.settings

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import com.voxmachinaaudio.player.ui.theme.DimWhite
import com.voxmachinaaudio.player.ui.theme.WarmWhiteAccent
import com.voxmachinaaudio.player.ui.util.LocalVoxDimensions

/**
 * DISPLAY section body.
 *
 * Includes the "Text Contrast" two-hop nav row
 * below the keep-screen-on toggle,
 * mirroring the [com.voxmachinaaudio.player.ui.screens.LibraryManagementScreen]
 * row's structural shape (`clickable` + `minimumInteractiveComponentSize`).
 * **Unlike that sibling convention:** BOTH title AND subtitle render
 * in the accent tier (`WarmWhiteAccent`), NOT the sibling's dim subtitle, so
 * this control's own label never
 * reads as a `DimWhite` tier that would shift with the very setting it opens.
 * Null hides the row — the same "null hides" convention the two-hop callers
 * already use for optional spokes.
 */
@Composable
internal fun SettingsDisplaySection(
    keepScreenOn: Boolean,
    onKeepScreenOnChanged: ((Boolean) -> Unit)?,
    onTextContrastTap: (() -> Unit)? = null,
    playerVisualizer: Boolean = false,
    onPlayerVisualizerChanged: ((Boolean) -> Unit)? = null,
) {
    val voxDims = LocalVoxDimensions.current

    SectionHeader("DISPLAY")

    ToggleSetting(
        title = "Keep screen on during playback",
        checked = keepScreenOn,
        onCheckedChange = onKeepScreenOnChanged ?: {},
        enabled = onKeepScreenOnChanged != null,
    )

    // Text Contrast › — leaf tap-out to the dedicated subpage. Null hides.
    if (onTextContrastTap != null) {
        Spacer(modifier = Modifier.height(voxDims.spacerXs))
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clickable(onClick = onTextContrastTap)
                .minimumInteractiveComponentSize(),
        ) {
            Text(
                "Text Contrast",
                style = MaterialTheme.typography.bodyLarge,
                color = WarmWhiteAccent,
            )
            Text(
                "Lift the Engine's fainter text toward greater legibility.",
                style = MaterialTheme.typography.bodySmall,
                color = WarmWhiteAccent,
            )
        }
    }

    // Last in the section, on by default (the store's fallback).
    ToggleSetting(
        title = "Player Visualizer",
        checked = playerVisualizer,
        onCheckedChange = onPlayerVisualizerChanged ?: {},
        enabled = onPlayerVisualizerChanged != null,
    )

    Spacer(modifier = Modifier.height(voxDims.spacerMd))
    HorizontalDivider(color = DimWhite.copy(alpha = 0.2f))
    Spacer(modifier = Modifier.height(voxDims.spacerMd))
}
