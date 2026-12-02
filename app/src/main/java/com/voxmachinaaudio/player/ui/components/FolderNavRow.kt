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

import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.NavigateBefore
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.voxmachinaaudio.player.ui.theme.DimWhite
import com.voxmachinaaudio.player.ui.theme.WarmWhiteAccent
import com.voxmachinaaudio.player.ui.util.LocalVoxDimensions

/**
 * The navigation row of a drill-down folder browser: `[up chevron] [breadcrumb ...]` over a hairline divider.
 * Shared by the fingerprint-scope screen (`FingerprintScopeScreen`) and the folder picker, so they are one row, not
 * two clones. The Library's own browser row is a near-twin this row does not replace.
 *
 * Away from the root the up chevron stands (the default [IconButton] sizing already meets the 48dp touch floor);
 * at the root a horizontal-padding spacer holds its place. [upContentDescription] is each caller's own text:
 * the row carries none of its own.
 */
@Composable
fun FolderNavRow(
    atRoot: Boolean,
    onUp: () -> Unit,
    segments: List<String>,
    onRootTap: () -> Unit,
    onSegmentTap: (index: Int) -> Unit,
    upContentDescription: String,
) {
    val voxDims = LocalVoxDimensions.current
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (!atRoot) {
            IconButton(onClick = onUp) {
                Icon(
                    imageVector = Icons.AutoMirrored.Filled.NavigateBefore,
                    contentDescription = upContentDescription,
                    tint = WarmWhiteAccent,
                    modifier = Modifier.size(20.dp),
                )
            }
        } else {
            Spacer(modifier = Modifier.width(voxDims.horizontalPadding))
        }
        FolderBreadcrumb(
            pathSegments = segments,
            onRootTap = onRootTap,
            onSegmentTap = onSegmentTap,
            modifier = Modifier.weight(1f),
        )
        Spacer(modifier = Modifier.width(voxDims.horizontalPadding))
    }
    HorizontalDivider(color = DimWhite.copy(alpha = 0.2f))
}
