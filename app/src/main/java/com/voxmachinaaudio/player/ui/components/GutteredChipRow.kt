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
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ChevronLeft
import androidx.compose.material.icons.filled.ChevronRight
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.voxmachinaaudio.player.ui.theme.DimWhite
import com.voxmachinaaudio.player.ui.util.LocalVoxDimensions

/**
 * The width of the gutter on each side of a scrolling strip or row, holding a scroll chevron. `LocalVoxDimensions.horizontalPadding`
 * is 20 dp on Compact but deliberately NOT used as the gutter width: it grows on Regular and Large and would shrink the
 * viewport. A named constant instead (about 20 dp).
 *
 * Contract: a row that sits inside the screen's `horizontalPadding` margin ([GutteredChipRow]) subtracts this width from
 * that padding, so the gutters occupy the margin and the chips and the viewport stay where they were. This requires
 * `horizontalPadding` to be at least this width, which holds on every screen class.
 */
internal val STRIP_GUTTER_WIDTH = 20.dp

/**
 * One side gutter of a scrolling strip or row: a fixed-width box that draws a muted decorative chevron only while [visible]. No
 * click, no touch target, no description; the width is kept whether or not the arrow shows.
 */
@Composable
internal fun StripGutter(icon: androidx.compose.ui.graphics.vector.ImageVector, visible: Boolean) {
    Box(modifier = Modifier.width(STRIP_GUTTER_WIDTH), contentAlignment = Alignment.Center) {
        if (visible) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = DimWhite,
                modifier = Modifier.size(16.dp),
            )
        }
    }
}

/**
 * A scrolling chip row between two [StripGutter]s whose chevrons follow the row's scroll state, shown per frame from
 * `canScrollBackward` / `canScrollForward` (nothing latched). The row pads itself by
 * `horizontalPadding - STRIP_GUTTER_WIDTH`, so the first chip's left edge sits at `horizontalPadding` and the viewport is
 * the same as a bare padded `LazyRow`; callers pass only their width modifier. Chips are supplied by [content].
 */
@Composable
internal fun GutteredChipRow(
    modifier: Modifier = Modifier,
    content: LazyListScope.() -> Unit,
) {
    val voxDims = LocalVoxDimensions.current
    val state = rememberLazyListState()
    Row(
        modifier = modifier.padding(horizontal = voxDims.horizontalPadding - STRIP_GUTTER_WIDTH),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        StripGutter(
            icon = Icons.Filled.ChevronLeft,
            visible = state.canScrollBackward,
        )
        LazyRow(
            state = state,
            modifier = Modifier.weight(1f),
            horizontalArrangement = Arrangement.spacedBy(voxDims.spacerXs),
            content = content,
        )
        StripGutter(
            icon = Icons.Filled.ChevronRight,
            visible = state.canScrollForward,
        )
    }
}
