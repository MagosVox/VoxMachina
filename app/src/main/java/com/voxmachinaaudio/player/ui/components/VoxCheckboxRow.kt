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
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.voxmachinaaudio.player.ui.theme.DimWhite
import com.voxmachinaaudio.player.ui.theme.WarmWhiteAccent
import com.voxmachinaaudio.player.ui.util.LocalVoxDimensions

/**
 * Standard tickbox row form for the Discerning Sieve filter dialog — `registry.K1`.
 *
 * Layout: `Row(VoxCheckbox + label[weight=1f] + count[fixed width, centered])`.
 * - Outer row insets from dialog edges by `voxDims.horizontalPadding` so neither label
 *   nor count touches the dialog border (matches the inset of section headers and
 *   inter-row dividers).
 * - Label takes all remaining horizontal space via `Modifier.weight(1f)`.
 * - Count sits in a fixed-width column ([COUNT_COLUMN_WIDTH]) at the row's right edge —
 *   the column's right edge is invariant across rows (right-justified column), and the
 *   count text is centered within the column. Result: digits look balanced, never kiss
 *   the border, and the right edge of the column reads as a clean vertical line down
 *   the dialog.
 * - Whole row is tappable via [Modifier.toggleable] with [Role.Checkbox].
 *
 * @param label           Displayed label text (e.g., "FLAC", "Last 7 Days").
 * @param count           Optional count string (e.g., "12,847"). Null hides the count slot.
 * @param checked         Current checked state.
 * @param onCheckedChange Called when the user toggles the row.
 * @param enabled         When false, renders disabled appearance (label + checkbox dimmed).
 * @param modifier        Applied to the outer [Row].
 */
@Composable
fun VoxCheckboxRow(
    label: String,
    count: String? = null,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    enabled: Boolean = true,
    modifier: Modifier = Modifier,
) {
    val voxDims = LocalVoxDimensions.current
    Row(
        modifier = modifier
            .fillMaxWidth()
            // Whole row tappable — Role.Checkbox so TalkBack announces correctly.
            // heightIn(min=48.dp) satisfies the 48dp accessibility floor (Geometric Canon §II.5)
            // while allowing tighter visual density and natural growth when content is taller.
            .toggleable(
                value = checked,
                onValueChange = { if (enabled) onCheckedChange(it) },
                role = Role.Checkbox,
                enabled = enabled,
            )
            .heightIn(min = 48.dp)
            .padding(horizontal = voxDims.horizontalPadding),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        VoxCheckbox(
            checked = checked,
            onCheckedChange = null, // Row-level toggleable owns the interaction
            enabled = enabled,
        )

        Text(
            text = label,
            style = MaterialTheme.typography.labelMedium,
            color = if (enabled) WarmWhiteAccent else DimWhite.copy(alpha = 0.3f),
            modifier = Modifier.weight(1f),
        )

        if (count != null) {
            // Fixed-width count column (right-justified by structure: label's weight(1f)
            // pushes this column flush against the row's right padding). Text centered
            // within the column so digits look balanced and don't drift left or right
            // as digit count varies row-to-row.
            Text(
                text = count,
                style = MaterialTheme.typography.labelSmall,
                color = if (enabled) DimWhite else DimWhite.copy(alpha = 0.3f),
                textAlign = TextAlign.Center,
                modifier = Modifier.width(COUNT_COLUMN_WIDTH),
            )
        }
    }
}

/**
 * Fixed width of the count column. Wide enough to hold `"999,999"` at `labelSmall`
 * (Outfit SemiBold 11sp, fontScale 1.0) with light interior breathing room — text is
 * centered within. Sub-bucket sentinel per `registry.S1`: perceptually constant across
 * VoxScreenClass buckets — the maximum count string is screen-class-independent.
 *
 * **Calibration trace:**
 * On Compact (320dp min-width × `horizontalPadding = 20dp` × `checkboxGlyphSize = 20dp`):
 * row interior = `320 - 2×20 - 20 - 64 = 196dp` label zone. Longest label "Up to 128 kbps"
 * at `labelMedium` (12sp) ≈ 35dp rendered width. ≈161dp margin to truncation — no risk.
 * On Regular (390dp × 24dp × 24dp): label zone = 254dp. On Large (430dp × 28dp × 28dp):
 * label zone = 282dp. Margin only widens at higher buckets.
 */
private val COUNT_COLUMN_WIDTH = 64.dp
