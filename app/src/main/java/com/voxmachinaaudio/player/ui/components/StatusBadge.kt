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
import androidx.compose.foundation.shape.CutCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawOutline
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

private val BadgeShape = CutCornerShape(3.dp)

/** Fraction of the badge colour's own alpha that the outline stroke keeps. */
private const val OutlineAlphaScale = 0.7f

/**
 * Canonical read-only status badge for Vox Machina — `registry.M3`.
 *
 * Renders a thin outlined badge with chamfered (cut) corners conveying operational or
 * pipeline status (e.g., "DSP ACTIVE", "EQ OFF", "BIT PERFECT", "RESAMPLING"). The fill is
 * transparent; the outline is `color` at 0.7 of its own alpha, at 1dp stroke weight.
 * Text is rendered at `labelSmall` + `0.8.sp` letterSpacing in the full `color`.
 *
 * This is the **single** canonical operational-status badge form per `registry.M3`.
 * Reinventions of the outlined chamfered-badge pattern are defects.
 *
 * Canonical location: `ui/components/StatusBadge.kt`.
 *
 * ---
 *
 * ## Visual identity — dark cockpit aesthetic
 * - Fill: `Color.Transparent`
 * - Shape: `CutCornerShape(3.dp)` — four 3.dp chamfers, fixed and not bucket-driven
 *   (a sub-bucket visual sentinel, the same across Compact / Regular / Large).
 * - Outline: the same shape's outline drawn with `drawOutline`, `color` at 0.7 of its own
 *   alpha (`color.alpha * 0.7f`), at a 1dp [Stroke], so the stroke follows the chamfers
 *   exactly. An on badge (`WarmWhiteAccent`, alpha 1.0) strokes at 0.7; an off badge
 *   (`DimWhite` at alpha 0.4) strokes at 0.28; a half-bright badge (`WarmWhiteAccent` at
 *   alpha 0.5, e.g. "BIT PERFECT") strokes at 0.35.
 * - Inset: `padding(horizontal = 8.dp, vertical = 2.dp)` — sub-bucket micro-padding
 *   sentinels. Horizontal 8.dp matches the badge's internal text margin.
 * - Text: `labelSmall` + `letterSpacing = 0.8.sp` in full `color`.
 *
 * ## Semantic distinction from `MarkerPill` (`registry.M2`)
 * `StatusBadge` marks **operational / DSP pipeline state** (e.g., "DSP ACTIVE",
 * "RESAMPLING", "IDLE"). `MarkerPill` marks **membership / policy state** within a
 * list row (e.g., "CANONICAL", "SPLIT"). The two differ in shape (StatusBadge:
 * transparent fill + outline; MarkerPill: filled tinted background) and usage context
 * (pipeline status displays vs. list-row membership markers).
 *
 * ## Call sites
 * - `EqDialogs.kt` — "DSP ACTIVE" / "EQ OFF" / "BIT PERFECT" read-only status row.
 * - `ResamplerSubSection.kt` — "RESAMPLING", source→target rate, mode, "RATE MATCHED", "IDLE".
 * - `ConvolverSubSection.kt` — "CONVOLVING", "DISABLED", tap-count, format badges.
 *
 * @param label     Status text. Caller controls casing; no transform applied.
 * @param color     Semantic color token. Governs outline alpha and text color.
 * @param modifier  Applied to the outermost [Box].
 */
@Composable
fun StatusBadge(
    label: String,
    color: Color,
    modifier: Modifier = Modifier,
) {
    Box(
        modifier = modifier
            .background(Color.Transparent, BadgeShape)
            .drawBehind {
                drawOutline(
                    outline = BadgeShape.createOutline(size, layoutDirection, this),
                    color = color.copy(alpha = color.alpha * OutlineAlphaScale),
                    style = Stroke(width = 1.dp.toPx()),
                )
            }
            .padding(horizontal = 8.dp, vertical = 2.dp),
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall.copy(letterSpacing = 0.8.sp),
            color = color,
        )
    }
}
