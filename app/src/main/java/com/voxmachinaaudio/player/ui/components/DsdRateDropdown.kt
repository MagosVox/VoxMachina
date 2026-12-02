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

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowDropDown
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.voxmachinaaudio.player.audio.dsd.DsdRate
import com.voxmachinaaudio.player.ui.theme.DimWhite
import com.voxmachinaaudio.player.ui.theme.SoftWhite
import com.voxmachinaaudio.player.ui.theme.WarmWhiteAccent
import com.voxmachinaaudio.player.ui.util.LocalVoxDimensions

/** What the control shows while no rate applies (no items, or nothing selected). */
private const val NONE_SHOWN = "—"

/**
 * The one DSD-rate dropdown: the Artificer's Annex's
 * `AnnexDsdRateDropdown`, generalised so the Annex's DoP ceiling and the Settings creed's target rate
 * are the same composable and cannot drift. The Annex call is behaviourally unchanged (same row,
 * same padding, same menu, same item rendering).
 *
 * Only [items] are listed: an entry the caller does not offer is HIDDEN, never greyed (the Annex
 * precedent). [selected] is the value shown (null = nothing applies, shown as an em dash); with no
 * [items] the control shows the em dash and cannot open. The caller decides what [items] and
 * [selected] are - this composable holds no policy.
 */
@Composable
internal fun DsdRateDropdown(
    items: List<DsdRate>,
    selected: DsdRate?,
    enabled: Boolean,
    onItemSelected: (DsdRate) -> Unit,
) {
    val voxDims = LocalVoxDimensions.current
    var expanded by remember { mutableStateOf(false) }
    Box {
        Row(
            modifier = Modifier
                .clickable(enabled = enabled) { expanded = true }
                .minimumInteractiveComponentSize()
                .padding(horizontal = voxDims.spacerSm, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = if (items.isEmpty() || selected == null) NONE_SHOWN else selected.displayName,
                style = MaterialTheme.typography.bodySmall,
                color = if (enabled) WarmWhiteAccent else DimWhite.copy(alpha = 0.4f),
            )
            Icon(
                Icons.Filled.ArrowDropDown,
                contentDescription = null,
                tint = if (enabled) WarmWhiteAccent else DimWhite.copy(alpha = 0.4f),
            )
        }
        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            items.forEach { rate ->
                DropdownMenuItem(
                    text = { Text(rate.displayName, color = SoftWhite) },
                    onClick = {
                        expanded = false
                        onItemSelected(rate)
                    },
                )
            }
        }
    }
}
