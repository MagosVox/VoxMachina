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

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderState
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import com.voxmachinaaudio.player.ui.theme.WarmWhiteAccent

private val StepMarkWidth = 1.dp
private val StepMarkHeight = 5.dp
private val StepMarkColor = Color(0xFF555555)

/**
 * The Engine's continuous or stepped slider, over Material3's [Slider] so that dragging,
 * stepping and accessibility are Material's. The look is the hairline track with a fill from the
 * start and a chamfered warm tick for the thumb ([drawHairlineTrack], [drawHairlineTick]); a
 * stepped slider also draws a short mark at every step position. Disabled, the track lightens
 * and the fill and tick dim, never vanish.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun VoxFader(
    value: Float,
    onValueChange: (Float) -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    valueRange: ClosedFloatingPointRange<Float> = 0f..1f,
    steps: Int = 0,
    onValueChangeFinished: (() -> Unit)? = null,
) {
    Slider(
        value = value,
        onValueChange = onValueChange,
        modifier = modifier,
        enabled = enabled,
        onValueChangeFinished = onValueChangeFinished,
        valueRange = valueRange,
        steps = steps,
        thumb = {
            Box(
                Modifier
                    .size(HairlineTickWidth, HairlineTickHeight)
                    .drawBehind {
                        drawHairlineTick(
                            fraction = 0.5f,
                            color = WarmWhiteAccent,
                            tickHeight = HairlineTickHeight,
                            dimmed = !enabled,
                        )
                    },
            )
        },
        track = { state -> FaderTrack(state, enabled) },
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun FaderTrack(state: SliderState, enabled: Boolean) {
    val span = state.valueRange.endInclusive - state.valueRange.start
    val fraction = if (span > 0f) ((state.value - state.valueRange.start) / span).coerceIn(0f, 1f) else 0f
    val steps = state.steps
    Canvas(Modifier.fillMaxWidth().height(HairlineTickHeight)) {
        drawHairlineTrack(
            fraction = fraction,
            origin = 0f,
            color = WarmWhiteAccent,
            dimmed = !enabled,
        )
        if (steps > 0) {
            val markW = StepMarkWidth.toPx()
            val markH = StepMarkHeight.toPx()
            val markColor = if (enabled) StepMarkColor else StepMarkColor.copy(alpha = 0.5f)
            for (i in 0..steps + 1) {
                val x = size.width * i / (steps + 1)
                drawRect(
                    color = markColor,
                    topLeft = Offset(x - markW / 2f, (size.height - markH) / 2f),
                    size = Size(markW, markH),
                )
            }
        }
    }
}
