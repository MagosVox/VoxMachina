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

import androidx.compose.foundation.shape.CutCornerShape
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawOutline
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

private val TrackColor = Color(0xFF2E2E2E)
private val TrackColorDimmed = Color(0xFF3A3A3A)
private val MarkColor = Color(0xFF555555)

private val TrackThickness = 1.dp
private val CentreMarkWidth = 0.6.dp
private val CentreMarkHeight = 7.dp
private val TickWidth = 3.5.dp
private val TickCut = 1.dp
private const val FillAlpha = 0.55f
private const val FillAlphaDimmed = 0.25f
private const val TickAlphaDimmed = 0.4f

/** Width of the tick thumb drawn by [drawHairlineTick]. */
internal val HairlineTickWidth: Dp = TickWidth

/** Height of the tick thumb on every hairline slider except the preamp. */
internal val HairlineTickHeight: Dp = 15.dp

/** Height of the tick thumb on the preamp slider. */
internal val HairlinePreampTickHeight: Dp = 20.dp

/**
 * Draws the machined slider: a 1 dp hairline track across the full width, an optional centre
 * mark, a 1 dp fill in [color] from [origin] to [fraction], and a chamfered tick centred on the
 * value. Both [fraction] and [origin] are 0..1 positions along the drawing width; [origin] 0.5
 * fills from the centre (bipolar), 0 fills from the start.
 *
 * With [dimmed] true the track lightens, the fill drops to 0.25 and the tick to 0.4 alpha: a
 * locked control stays legible in place, never hidden. Gestures are the caller's. The centre mark
 * is drawn whenever [origin] lies strictly between the ends.
 */
fun DrawScope.drawHairlineSlider(
    fraction: Float,
    origin: Float,
    color: Color,
    tickHeight: Dp,
    dimmed: Boolean = false,
) {
    drawHairlineTrack(fraction, origin, color, dimmed)
    drawHairlineTick(fraction, color, tickHeight, dimmed)
}

/** Track, optional centre mark and fill of [drawHairlineSlider], without the tick. */
internal fun DrawScope.drawHairlineTrack(
    fraction: Float,
    origin: Float,
    color: Color,
    dimmed: Boolean = false,
) {
    val thickness = TrackThickness.toPx()
    val midY = size.height / 2f
    drawRect(
        color = if (dimmed) TrackColorDimmed else TrackColor,
        topLeft = Offset(0f, midY - thickness / 2f),
        size = Size(size.width, thickness),
    )
    if (origin > 0f && origin < 1f) {
        val markW = CentreMarkWidth.toPx()
        val markH = CentreMarkHeight.toPx()
        drawRect(
            color = MarkColor,
            topLeft = Offset(size.width * 0.5f - markW / 2f, midY - markH / 2f),
            size = Size(markW, markH),
        )
    }
    val from = size.width * origin.coerceIn(0f, 1f)
    val to = size.width * fraction.coerceIn(0f, 1f)
    val left = minOf(from, to)
    val right = maxOf(from, to)
    if (right > left) {
        drawRect(
            color = color.copy(alpha = color.alpha * if (dimmed) FillAlphaDimmed else FillAlpha),
            topLeft = Offset(left, midY - thickness / 2f),
            size = Size(right - left, thickness),
        )
    }
}

/**
 * The chamfered tick thumb of [drawHairlineSlider], centred on [fraction] of the drawing width
 * and on its vertical middle. [dimmed] draws it at 0.4 alpha.
 */
internal fun DrawScope.drawHairlineTick(
    fraction: Float,
    color: Color,
    tickHeight: Dp,
    dimmed: Boolean = false,
) {
    val tickW = TickWidth.toPx()
    val tickH = tickHeight.toPx()
    val x = size.width * fraction.coerceIn(0f, 1f)
    val outline = CutCornerShape(TickCut).createOutline(Size(tickW, tickH), layoutDirection, this)
    translate(left = x - tickW / 2f, top = size.height / 2f - tickH / 2f) {
        drawOutline(outline, color = color.copy(alpha = color.alpha * if (dimmed) TickAlphaDimmed else 1f))
    }
}
