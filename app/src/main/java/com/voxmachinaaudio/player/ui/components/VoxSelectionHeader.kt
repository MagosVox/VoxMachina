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

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.voxmachinaaudio.player.ui.theme.DisabledDimWhite
import com.voxmachinaaudio.player.ui.theme.WarmWhiteAccent
import com.voxmachinaaudio.player.ui.util.LocalVoxDimensions

/**
 * The shared selection header: "N selected" with a Select All / Deselect All toggle on the first
 * row, and a caller-supplied action row beneath — lifted from the
 * two private selection headers it mirrors (`LibraryScreen.SelectionHeader`,
 * `PlaylistDetailScreen.PlaylistSelectionHeader`). Those two are NOT migrated onto it here.
 *
 * **No horizontal padding of its own.** The host owns the gutter (a `LazyColumn` that already pads,
 * a pane with its own inset); only the vertical rhythm is the header's.
 *
 * **Text-button chrome, not the Compact icon-only action row of `registry.L2`** — the same text
 * buttons the Library and the playlist detail ship (Library parity). The ground: the row holds the
 * count and ONE toggle, and the [actions] row holds two short labels; two short labels cannot exceed
 * the width on any `VoxScreenClass`, so `registry.L1` is not triggered and `registry.L2`'s Compact
 * icon degradation does not bind. The toggle's `8.dp / 4.dp` `contentPadding` is micro-chrome lifted
 * from the Library header (`LibraryScreen.kt:2174`) — button-internal padding, not a spacing token.
 *
 * The toggle label follows the count: all selected reads "Deselect All", anything less reads
 * "Select All". [selectionEnabled] false disables that toggle (a transfer is Working) and renders it
 * in the shipped disabled dim; the [actions] row carries its own enabled state.
 *
 * @param selectedCount how many are selected.
 * @param totalCount how many can be selected.
 * @param onSelectAll invoked by the toggle when not everything is selected.
 * @param onDeselectAll invoked by the toggle when everything is selected.
 * @param actions the action row's buttons, centred in a row beneath the count.
 */
@Composable
fun VoxSelectionHeader(
    selectedCount: Int,
    totalCount: Int,
    onSelectAll: () -> Unit,
    onDeselectAll: () -> Unit,
    actions: @Composable RowScope.() -> Unit,
    modifier: Modifier = Modifier,
    selectionEnabled: Boolean = true,
) {
    val voxDims = LocalVoxDimensions.current
    val allSelected = selectedCount == totalCount
    Column(modifier = modifier.fillMaxWidth().padding(vertical = voxDims.spacerSm)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = "$selectedCount selected",
                style = MaterialTheme.typography.bodyMedium,
                color = WarmWhiteAccent,
            )
            TextButton(
                onClick = { if (allSelected) onDeselectAll() else onSelectAll() },
                enabled = selectionEnabled,
                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
            ) {
                Text(
                    text = if (allSelected) "Deselect All" else "Select All",
                    color = if (selectionEnabled) WarmWhiteAccent else DisabledDimWhite,
                    style = MaterialTheme.typography.labelSmall,
                )
            }
        }
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(voxDims.spacerXs, Alignment.CenterHorizontally),
            verticalAlignment = Alignment.CenterVertically,
            content = actions,
        )
    }
}
