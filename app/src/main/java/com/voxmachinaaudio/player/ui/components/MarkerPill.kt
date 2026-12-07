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

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.voxmachinaaudio.player.ui.util.LocalVoxDimensions

/**
 * Canonical marker pill for Vox Machina — `registry.M2`.
 *
 * Renders a compact, filled-background label chip at `labelSmall` typography in the
 * caller-supplied color. Used to mark the status of an item within a list row — e.g.,
 * `[CANONICAL]` (gold) or `[SPLIT]` (amber) in Manage Duplicates.
 *
 * This is the **single** canonical marker form per `registry.M2`. Reinventions
 * (a `Box` with `RoundedCornerShape(percent = 50)` or any other hand-rolled pill shape
 * standing in for this component) are defects.
 *
 * Canonical location: `ui/components/MarkerPill.kt`.
 *
 * ---
 *
 * ## Visual identity
 * - Background: `color.copy(alpha = color.alpha * 0.18f)` — translucent tinted fill;
 *   a caller colour's own alpha multiplies into the fill rather than being replaced.
 * - Shape: `RoundedCornerShape(voxDims.spacerXs)` — scaled corner radius (6/8/10dp
 *   Compact/Regular/Large) proportional to screen class.
 * - Horizontal inset: `voxDims.spacerXs`; vertical inset: `2.dp` (sub-bucket sentinel —
 *   visual micro-padding, not governed by bucket sizing).
 * - Text: `labelSmall` + `FontWeight.SemiBold` at full `color` (no alpha reduction).
 *
 * ## Semantic distinction from `StatusBadge` (`registry.M3`)
 * `MarkerPill` marks **membership / policy state** within a list row (e.g., canonical
 * copy designation, split-pool membership). `StatusBadge` marks **operational / DSP
 * pipeline state** (e.g., "DSP ACTIVE", "RESAMPLING"). The two differ in shape
 * (MarkerPill: filled tinted background; StatusBadge: transparent fill with outlined
 * border), and in usage context (list rows vs. pipeline status displays).
 *
 * @param label     Text displayed in the pill. Caller controls casing; no transform applied.
 * @param color     Semantic color token for the pill. Governs background tint and text color.
 * @param modifier  Applied to the outermost [Box].
 */
@Composable
fun MarkerPill(
    label: String,
    color: Color,
    modifier: Modifier = Modifier,
) {
    val voxDims = LocalVoxDimensions.current
    Box(
        modifier = modifier
            .background(color.copy(alpha = color.alpha * 0.18f), RoundedCornerShape(voxDims.spacerXs))
            .padding(horizontal = voxDims.spacerXs, vertical = 2.dp),
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            color = color,
            fontWeight = FontWeight.SemiBold,
        )
    }
}
