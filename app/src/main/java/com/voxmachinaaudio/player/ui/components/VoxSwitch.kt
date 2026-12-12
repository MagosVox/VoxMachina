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

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.indication
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.wrapContentSize
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CutCornerShape
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.material3.ripple
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import com.voxmachinaaudio.player.ui.theme.WarmWhiteAccent
import com.voxmachinaaudio.player.ui.util.rememberReduceMotion

private val TrackShape = CutCornerShape(3.5.dp)
private val ThumbShape = CutCornerShape(2.5.dp)
private val TrackWidth = 48.dp
private val TrackHeight = 20.dp
private val ThumbWidth = 16.dp
private val ThumbHeight = 12.dp
private val ThumbInset = 4.dp
private val ThumbTravel = 24.dp
private const val SlideMillis = 120

private val OffOutline = Color(0xFF4A4A4A)
private val OffThumb = Color(0xFF8A8A8A)

/**
 * The Engine's switch: a 48 x 20 dp chamfered track with a square-cut 16 x 12 dp thumb.
 * Off is a dim outline with a dim thumb; on is a warm outline, a faint warm fill and a warm
 * thumb. The thumb slides 24 dp with a short tween, or snaps when reduce-motion is active.
 *
 * It draws only from [checked] and holds no toggle state, so a caller that refuses a change
 * simply leaves [checked] as it was.
 *
 * With [onCheckedChange] set the switch is a [Role.Switch] toggleable with a 48 dp minimum
 * touch target (the track stays 20 dp tall, centred in it), and it draws at its own size even
 * inside a smaller parent box. A press shows a ripple on the 48 x 20 dp track alone, clipped to
 * its chamfered shape, never over the touch target. With `null` it is a bare 48 x 20 dp drawing
 * with no semantics, input or press indication: the parent row owns all three.
 *
 * @param dimThumbWhenOff draws the off thumb at 0.4 alpha, for a switch whose off state is
 *   a refusal rather than a choice.
 */
@Composable
fun VoxSwitch(
    checked: Boolean,
    onCheckedChange: ((Boolean) -> Unit)?,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    dimThumbWhenOff: Boolean = false,
) {
    val reduceMotion = rememberReduceMotion()
    val slide by animateFloatAsState(
        targetValue = if (checked) 1f else 0f,
        animationSpec = tween(durationMillis = if (reduceMotion) 0 else SlideMillis),
        label = "voxSwitchSlide",
    )

    val outline: Color
    val fill: Color
    val thumb: Color
    when {
        checked && enabled -> {
            outline = WarmWhiteAccent.copy(alpha = 0.8f)
            fill = WarmWhiteAccent.copy(alpha = 0.14f)
            thumb = WarmWhiteAccent
        }
        checked -> {
            outline = WarmWhiteAccent.copy(alpha = 0.35f)
            fill = WarmWhiteAccent.copy(alpha = 0.06f)
            thumb = WarmWhiteAccent.copy(alpha = 0.38f)
        }
        enabled -> {
            outline = OffOutline
            fill = Color.Transparent
            thumb = OffThumb.copy(alpha = if (dimThumbWhenOff) 0.4f else 1f)
        }
        else -> {
            outline = OffOutline.copy(alpha = 0.5f)
            fill = Color.Transparent
            thumb = OffThumb.copy(alpha = 0.38f)
        }
    }

    val interactionSource = remember { MutableInteractionSource() }
    val placement = if (onCheckedChange != null) {
        modifier
            .minimumInteractiveComponentSize()
            .toggleable(
                value = checked,
                interactionSource = interactionSource,
                indication = null,
                enabled = enabled,
                role = Role.Switch,
                onValueChange = onCheckedChange,
            )
            .wrapContentSize(Alignment.Center)
            .requiredSize(TrackWidth, TrackHeight)
    } else {
        modifier.size(TrackWidth, TrackHeight)
    }

    Box(
        modifier = placement
            .background(fill, TrackShape)
            .border(1.dp, outline, TrackShape)
            .then(
                if (onCheckedChange != null) {
                    Modifier.clip(TrackShape).indication(interactionSource, ripple())
                } else {
                    Modifier
                },
            ),
    ) {
        Box(
            modifier = Modifier
                .align(Alignment.CenterStart)
                .offset { IntOffset((ThumbInset + ThumbTravel * slide).roundToPx(), 0) }
                .size(ThumbWidth, ThumbHeight)
                .background(thumb, ThumbShape),
        )
    }
}
