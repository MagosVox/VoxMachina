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

import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import com.voxmachinaaudio.player.ui.components.VoxScreenHeader
import com.voxmachinaaudio.player.ui.theme.DimWhite
import com.voxmachinaaudio.player.ui.theme.LocalTextContrastColors
import com.voxmachinaaudio.player.ui.theme.SoftWhite
import com.voxmachinaaudio.player.ui.theme.voxSwitchColors
import com.voxmachinaaudio.player.ui.util.LocalVoxDimensions

/**
 * Shared [SectionHeader] and [ToggleSetting] helpers, used across
 * every extracted section file (FIDELITY PATHS / OUTPUT AND VOLUME / LIBRARY / DISPLAY /
 * SCROBBLING / SERVERS / ABOUT all call [SectionHeader]; OUTPUT AND VOLUME and DISPLAY call
 * [ToggleSetting]). `internal` for cross-file visibility within this package only.
 */
@Composable
internal fun SectionHeader(title: String) {
    // Renders the canonical VoxScreenHeader (registry.H1); all seven call sites (FIDELITY PATHS /
    // OUTPUT AND VOLUME / LIBRARY / DISPLAY / SCROBBLING / SERVERS / ABOUT) take it from this helper alone.
    //
    // padding(bottom = voxDims.spacerSm) is the below-lux breathing room. registry.H9 declares
    // below-lux spacing the caller's responsibility; keeping it here in the wrapping Column covers
    // all seven call sites uniformly. voxDims.spacerSm = 8/12/16dp (C/R/L).
    val voxDims = LocalVoxDimensions.current
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(bottom = voxDims.spacerSm),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        VoxScreenHeader(title = title, lockAtFloor = true)
    }
}

@Composable
internal fun ToggleSetting(
    title: String,
    subtitle: Any? = null,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    enabled: Boolean = true,
    titleColor: Color = SoftWhite,   // section-local title color override — defaults to canonical SoftWhite (FIDELITY PATHS/DISPLAY/OUTPUT AND VOLUME/SCROBBLING register). LIBRARY section passes WarmWhiteAccent to match its existing clickable-row convention (Refresh / Rescan / Manage Duplicates / Library Roots all use WarmWhiteAccent at title-tier).
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                style = MaterialTheme.typography.bodyLarge,
                color = if (enabled) titleColor else DimWhite.copy(alpha = 0.4f),
            )
            if (subtitle != null) {
                when (subtitle) {
                    is androidx.compose.ui.text.AnnotatedString -> Text(
                        text = subtitle,
                        style = MaterialTheme.typography.bodySmall,
                        color = LocalTextContrastColors.current.secondary,
                        modifier = Modifier.padding(top = 2.dp, end = 8.dp),
                    )
                    else -> Text(
                        text = subtitle.toString(),
                        style = MaterialTheme.typography.bodySmall,
                        color = LocalTextContrastColors.current.secondary,
                        modifier = Modifier.padding(top = 2.dp, end = 8.dp),
                    )
                }
            }
        }
        Switch(
            checked = checked,
            onCheckedChange = onCheckedChange,
            enabled = enabled,
            colors = voxSwitchColors(),
        )
    }
}
