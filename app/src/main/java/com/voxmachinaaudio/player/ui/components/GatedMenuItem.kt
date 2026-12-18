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

import androidx.compose.animation.Crossfade
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.MenuDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import com.voxmachinaaudio.player.ui.theme.SoftWhite
import com.voxmachinaaudio.player.ui.theme.WarmWhiteAccent

/** How long a gated menu row holds its reason before the label returns. */
private const val GATED_REASON_HOLD_MS = 1800L

/**
 * A dropdown row that can be gated: a live [DropdownMenuItem] whose text is dimmed to the
 * disabled-content alpha (0.38) while [gatedReason] is non-null. A tap on a gated row never
 * selects and never dismisses the menu: it crossfades the label to [gatedReason] in place
 * (italic, 300 ms) and reverts after 1800 ms. A tap on a live row (`gatedReason == null`) calls
 * [onSelect]; the caller dismisses its own menu from there. The row stays tap-detectable
 * (never `enabled = false`, which would swallow the tap) so the user can learn why it is gated.
 *
 * @param label The row's text.
 * @param gatedReason The reason shown on a tap, or `null` when the row is live.
 * @param selected Whether this row is the current choice (accent colour, semi-bold).
 * @param onSelect Called when a live row is tapped.
 * @param textStyle The text style, or `null` for the menu item's own default.
 * @param unselectedColor The colour of a live, unselected row (a gated row dims it).
 * @param contentPadding The row's padding.
 */
@Composable
fun GatedMenuItem(
    label: String,
    gatedReason: String?,
    selected: Boolean,
    onSelect: () -> Unit,
    textStyle: TextStyle? = null,
    unselectedColor: Color = SoftWhite,
    contentPadding: PaddingValues = MenuDefaults.DropdownMenuItemContentPadding,
) {
    val isGated = gatedReason != null
    // True while the reason is displayed in place of the label.
    var showReason by remember { mutableStateOf(false) }

    // After a brief hold the reason fades back to the label, so the menu does not
    // carry a sticky reason until it is collapsed.
    LaunchedEffect(showReason) {
        if (showReason) {
            kotlinx.coroutines.delay(GATED_REASON_HOLD_MS)
            showReason = false
        }
    }

    val textColor = when {
        isGated -> unselectedColor.copy(alpha = 0.38f) // M3 disabled-content alpha
        selected -> WarmWhiteAccent
        else -> unselectedColor
    }
    DropdownMenuItem(
        text = {
            Crossfade(
                targetState = isGated && showReason,
                animationSpec = tween(300, easing = FastOutSlowInEasing),
                label = "gatedReasonCrossfade",
            ) { showingReason ->
                Text(
                    text = if (showingReason) gatedReason.orEmpty() else label,
                    color = textColor,
                    fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                    style = textStyle ?: LocalTextStyle.current,
                    fontStyle = if (showingReason) FontStyle.Italic else null,
                )
            }
        },
        onClick = {
            if (isGated) {
                // Does NOT dismiss the menu: the user may still browse its other rows.
                showReason = true
            } else {
                onSelect()
            }
        },
        contentPadding = contentPadding,
    )
}
