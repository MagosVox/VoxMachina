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

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.shape.CutCornerShape
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import com.voxmachinaaudio.player.ui.theme.DimWhite
import com.voxmachinaaudio.player.ui.theme.WarmWhiteAccent

private val ChipShape = CutCornerShape(4.dp)
private val ChipRestingOutline = Color(0xFF3A3A3A)
private const val DisabledContentAlpha = 0.38f

/**
 * Canonical chip: a chamfered (cut-corner) frame over Material3's [FilterChip].
 *
 * Geometry: [CutCornerShape] with 4 dp cuts and a 1 dp outline in every state.
 * - Selected: outline `WarmWhiteAccent` at 0.8, container `WarmWhiteAccent` at 0.06.
 * - Unselected: outline `#3A3A3A`, transparent container.
 * - Disabled and selected: outline `WarmWhiteAccent` at 0.35, container at 0.04, so it stays
 *   distinct from a disabled unselected chip (outline `#3A3A3A` at 0.8, transparent).
 *
 * Default label and icon colours: `WarmWhiteAccent` when selected, `DimWhite` at 0.6 when not.
 * Disabled: `WarmWhiteAccent` at 0.38 when selected, `DimWhite` at 0.38 when not. Disabled
 * unselected outline: `#3A3A3A` at 0.8. A `Text(color = ...)` placed inside [label] overrides
 * the default label colour, and `Icon(tint = ...)` the icon colour.
 *
 * Touch target: the wrapper adds no size floor of its own; [FilterChip]'s own minimum
 * interactive size applies, and [modifier] is passed straight through.
 */
@Composable
fun VoxChip(
    selected: Boolean,
    onClick: () -> Unit,
    label: @Composable () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    leadingIcon: (@Composable () -> Unit)? = null,
    trailingIcon: (@Composable () -> Unit)? = null,
) {
    val selectedContent = WarmWhiteAccent
    val restingContent = DimWhite.copy(alpha = 0.6f)
    val disabledContent = (if (selected) WarmWhiteAccent else DimWhite).copy(alpha = DisabledContentAlpha)

    FilterChip(
        selected = selected,
        onClick = onClick,
        label = label,
        modifier = modifier,
        enabled = enabled,
        leadingIcon = leadingIcon,
        trailingIcon = trailingIcon,
        shape = ChipShape,
        colors = FilterChipDefaults.filterChipColors(
            containerColor = Color.Transparent,
            labelColor = restingContent,
            iconColor = restingContent,
            disabledContainerColor = Color.Transparent,
            disabledLabelColor = disabledContent,
            disabledLeadingIconColor = disabledContent,
            disabledTrailingIconColor = disabledContent,
            selectedContainerColor = WarmWhiteAccent.copy(alpha = 0.06f),
            disabledSelectedContainerColor = WarmWhiteAccent.copy(alpha = 0.04f),
            selectedLabelColor = selectedContent,
            selectedLeadingIconColor = selectedContent,
            selectedTrailingIconColor = selectedContent,
        ),
        border = BorderStroke(
            width = 1.dp,
            color = when {
                selected && enabled -> WarmWhiteAccent.copy(alpha = 0.8f)
                selected -> WarmWhiteAccent.copy(alpha = 0.35f)
                enabled -> ChipRestingOutline
                else -> ChipRestingOutline.copy(alpha = 0.8f)
            },
        ),
    )
}
