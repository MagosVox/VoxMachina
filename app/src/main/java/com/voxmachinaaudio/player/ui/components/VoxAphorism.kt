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

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.sp
import com.voxmachinaaudio.player.ui.theme.LocalTextContrastColors

/**
 * Canonical aphorism component for Vox Machina — `registry.A1`–`registry.A5`.
 *
 * Renders ambient flavor text in a populated UI moment: the low-key mechanical
 * prose that signals the Engine is ready but quiescent (e.g., `the Engine awaits
 * your input` in NowPlaying's idle state, or the rotating doctrinal thoughts in
 * Advanced Diagnostics). This component is **not** an empty-state indicator —
 * see `registry.A4` for the usage distinction between flavor-in-populated-moment
 * and missing-content empty-state (governed by `§E`, Library-only per `registry.E1`).
 *
 * ---
 *
 * ## Glyph form — `registry.A2`
 * Text renders as `+ +  $text  + +` — doubled `+` flanking with two-space inner
 * gap on each side. Casing is pass-through: the caller determines upper/lower/mixed;
 * this component does not transform.
 *
 * ## Typography — `registry.A3`
 * - `MaterialTheme.typography.bodyMedium` (auto-shrunk to fit, see below)
 * - `color = LocalTextContrastColors.current.tertiary` (`DimWhite.copy(alpha = 0.5f)` at
 *   Standard/level 0, byte-identical)
 * - `textAlign = TextAlign.Center`
 * - No letterSpacing override, no shadow.
 *
 * ## Single-line fit — `registry.A3`
 * Aphorisms render on **one line only**. If the rendered glyph string would overflow
 * the available width at `bodyMedium`, the font size auto-shrinks in 0.5sp steps down
 * to a floor of `bodyMedium * 0.55` (sized to keep the longest DOCTRINAL_APHORISMS
 * entries on one line at Compact 355dp − horizontal padding, with headroom). At the
 * floor, if overflow somehow persists, the text clips (no ellipsis); wrap-into-
 * broken-"+"-fragment is forbidden in all cases. The shrink is invisible at typical
 * pool entry lengths; only the longest aphorisms on Compact widths incur it.
 *
 * ## Single canonical form — `registry.A1`
 * There is one aphorism form. No foreground/background variants, no size variants,
 * no accent variants. Reinvention (any `Text` rendering `+ + $text + +` outside this
 * component) is a violation per `registry.A1`.
 *
 * @param text     Aphorism prose. Displayed as `+ +  $text  + +`. Pass-through casing.
 * @param modifier Applied to the [Text] composable.
 */
@Composable
fun VoxAphorism(
    text: String,
    modifier: Modifier = Modifier,
) {
    val baseStyle = MaterialTheme.typography.bodyMedium
    val baseSize = baseStyle.fontSize
    val minSize = baseSize * 0.55f
    var fontSize by remember(text) { mutableStateOf(baseSize) }
    Text(
        text = "+ +  $text  + +",
        style = baseStyle,
        fontSize = fontSize,
        color = LocalTextContrastColors.current.tertiary,
        textAlign = TextAlign.Center,
        maxLines = 1,
        softWrap = false,
        modifier = modifier,
        onTextLayout = { result ->
            if (result.hasVisualOverflow && fontSize > minSize) {
                val next = fontSize.shrinkHalfSp()
                fontSize = if (next < minSize) minSize else next
            }
        },
    )
}

private fun TextUnit.shrinkHalfSp(): TextUnit =
    if (isSp) (value - 0.5f).sp else this
