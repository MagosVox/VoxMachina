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
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import com.voxmachinaaudio.player.ui.theme.DimWhite
import com.voxmachinaaudio.player.ui.theme.WarmWhiteAccent
import com.voxmachinaaudio.player.ui.util.LocalVoxDimensions

/**
 * LIBRARY section body.
 *
 * [onRescanRowTap] signals the tap; the hoisted dialog-visibility state itself
 * (and the confirmation [androidx.compose.material3.AlertDialog] it drives)
 * stays in [SettingsScreen] per the params/lambdas-down discipline.
 * [rescanRowVisible] mirrors the `if (onRescanLibrary != null)` row-presence
 * gate exactly.
 */
@Composable
internal fun SettingsLibrarySection(
    onRefreshLibrary: (() -> Unit)?,
    isRefreshEnabled: Boolean,
    rescanRowVisible: Boolean,
    onRescanRowTap: () -> Unit,
    isRescanEnabled: Boolean,
    onLibraryManagementTap: () -> Unit,
) {
    val voxDims = LocalVoxDimensions.current

    SectionHeader("LIBRARY")

    // LIBRARY-section row pattern:
    // Wrap title + subtext in a Column that owns the click/semantics/MICS, mirroring
    // PolicyOption (`fun PolicyOption` below). MICS on the title
    // Text directly would inflate the title's vertical box to 48dp and push the subtext
    // ~10-15dp away, breaking the title-and-explanatory-text-touch convention used by
    // The Sacred Paths and Transition Policy. With MICS on the wrapping Column instead,
    // the natural height of bodyLarge + bodySmall (~42dp) is floored to 48dp by MICS
    // (3dp top + 3dp bottom symmetric padding) and the inner texts touch naturally.

    if (onRefreshLibrary != null) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .then(
                    if (isRefreshEnabled) {
                        Modifier.clickable(onClick = onRefreshLibrary)
                    } else {
                        Modifier.semantics {
                            disabled()
                            role = Role.Button
                            contentDescription = "Refresh Library, currently unavailable"
                        }
                    }
                )
                .minimumInteractiveComponentSize(),
        ) {
            Text(
                "Refresh Library",
                style = MaterialTheme.typography.bodyLarge,
                color = if (isRefreshEnabled) WarmWhiteAccent else DimWhite.copy(alpha = 0.4f),
            )
            Text(
                "Survey the archives. Inscribe the newly-arrived.",
                style = MaterialTheme.typography.bodySmall,
                color = if (isRefreshEnabled) DimWhite else DimWhite.copy(alpha = 0.35f),
            )
        }
        Spacer(modifier = Modifier.height(voxDims.spacerXs))
    }

    if (rescanRowVisible) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .then(
                    if (isRescanEnabled) {
                        Modifier.clickable { onRescanRowTap() }
                    } else {
                        Modifier.semantics {
                            disabled()
                            role = Role.Button
                            contentDescription = "Rescan Library, currently unavailable"
                        }
                    }
                )
                .minimumInteractiveComponentSize(),
        ) {
            Text(
                "Rescan Library",
                style = MaterialTheme.typography.bodyLarge,
                color = if (isRescanEnabled) WarmWhiteAccent else DimWhite.copy(alpha = 0.4f),
            )
            Text(
                "Reconsecrate the archives from the bare stone. Re-extract all sacred imagery.",
                style = MaterialTheme.typography.bodySmall,
                color = if (isRescanEnabled) DimWhite else DimWhite.copy(alpha = 0.35f),
            )
        }
        Spacer(modifier = Modifier.height(voxDims.spacerXs))
    }

    // Library Management › leaf-tap: a single terminal LIBRARY row.
    // Column-wraps-MICS shape. Closes with the section rule below.
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onLibraryManagementTap)
            .minimumInteractiveComponentSize(),
    ) {
        Text(
            "Library Management",
            style = MaterialTheme.typography.bodyLarge,
            color = WarmWhiteAccent,
        )
        Text(
            "Govern the admitted, the canonical, the ordered.",
            style = MaterialTheme.typography.bodySmall,
            color = DimWhite,
        )
    }

    Spacer(modifier = Modifier.height(voxDims.spacerMd))
    HorizontalDivider(color = DimWhite.copy(alpha = 0.2f))
    Spacer(modifier = Modifier.height(voxDims.spacerMd))
}
