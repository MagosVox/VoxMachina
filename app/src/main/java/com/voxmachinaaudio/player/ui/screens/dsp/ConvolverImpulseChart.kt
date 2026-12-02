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

package com.voxmachinaaudio.player.ui.screens.dsp

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import com.voxmachinaaudio.player.ui.theme.WarmWhiteAccent
import kotlin.math.abs

/**
 * Impulse response stem plot for a loaded convolver IR.
 *
 * Mirrors [ResamplerImpulseChart] visually: warm-white stems on a dark inset
 * background, with pixel-deduplication keeping draw calls proportional to
 * canvas width. For long IRs the stems are decimated by peak-pick (max abs
 * value per pixel column) to preserve transient peaks visually without
 * drawing thousands of overlapping stems.
 *
 * Visual signature by IR type:
 * - Headphone correction IRs (AutoEQ-style): tightly clustered spike-like
 *   shape near the start, with the rest near zero.
 * - Reverb / room IRs: decaying exponential noise across the full length.
 * - Synthetic delta IRs: a single vertical stem at the position of the impulse.
 *
 * For stereo IRs the LEFT channel is plotted (every other sample starting at
 * index 0). Most AutoEQ headphone IRs are L/R-symmetric so this is fine.
 */
@Composable
fun ConvolverImpulseChart(
    samples: FloatArray?,
    channels: Int,
    modifier: Modifier = Modifier,
) {
    val prepared = remember(samples, channels) {
        if (samples == null) return@remember null

        // Extract per-channel buffer (LEFT or only channel)
        val h: FloatArray = if (channels == 1) {
            samples
        } else {
            val taps = samples.size / 2
            FloatArray(taps) { i -> samples[i * 2] }
        }

        val maxAbs = h.maxOf { abs(it) }.coerceAtLeast(Float.MIN_VALUE)
        PreparedConvolverImpulse(h, maxAbs)
    }

    // Animate stems from 0 to 1 on IR change — same 700ms FastOutSlowIn as
    // the resampler chart for visual consistency.
    val hasData = prepared != null
    val progress = remember { Animatable(if (hasData) 1f else 0f) }
    LaunchedEffect(hasData, samples) {
        if (hasData) {
            progress.snapTo(0f)
            progress.animateTo(
                targetValue = 1f,
                animationSpec = tween(
                    durationMillis = 700,
                    easing = FastOutSlowInEasing,
                ),
            )
        }
    }

    Box(
        modifier = modifier
            .background(Color(0xFF0A0A0A), RoundedCornerShape(12.dp))
            .padding(1.dp),
    ) {
        Canvas(modifier = Modifier.fillMaxSize()) {
            val canvasWidth = size.width
            val canvasHeight = size.height
            val centerY = canvasHeight / 2f

            // Zero baseline
            drawLine(
                color = WarmWhiteAccent.copy(alpha = 0.10f),
                start = Offset(0f, centerY),
                end = Offset(canvasWidth, centerY),
                strokeWidth = 1f,
            )

            if (prepared == null) return@Canvas

            val h = prepared.h
            val maxAbs = prepared.maxAbs
            val taps = h.size
            if (taps == 0) return@Canvas
            val lastIndex = (taps - 1).coerceAtLeast(1)
            val halfHeight = canvasHeight / 2f * 0.9f
            val stemWidth = 0.5.dp.toPx()
            val stemColor = WarmWhiteAccent.copy(alpha = 0.45f)
            val animProgress = progress.value

            // Pixel-dedup: keep largest-magnitude stem per pixel column.
            // Same algorithm as the resampler impulse chart.
            var bucketStartX = -2f
            var bestN = 0
            var bestAbsVal = 0f

            for (n in 0..lastIndex) {
                val x = n.toFloat() / lastIndex * canvasWidth
                if (x - bucketStartX >= 1f) {
                    if (bucketStartX >= 0f) {
                        drawConvolverStem(
                            bestN, lastIndex, canvasWidth, centerY,
                            halfHeight, h, maxAbs, stemColor, stemWidth, animProgress,
                        )
                    }
                    bucketStartX = x
                    bestN = n
                    bestAbsVal = abs(h[n])
                } else {
                    val absVal = abs(h[n])
                    if (absVal > bestAbsVal) {
                        bestN = n
                        bestAbsVal = absVal
                    }
                }
            }
            // Flush final bucket
            if (bucketStartX >= 0f) {
                drawConvolverStem(
                    bestN, lastIndex, canvasWidth, centerY,
                    halfHeight, h, maxAbs, stemColor, stemWidth, animProgress,
                )
            }
        }
    }
}

private class PreparedConvolverImpulse(
    val h: FloatArray,
    val maxAbs: Float,
)

private fun androidx.compose.ui.graphics.drawscope.DrawScope.drawConvolverStem(
    n: Int,
    lastIndex: Int,
    canvasWidth: Float,
    centerY: Float,
    halfHeight: Float,
    h: FloatArray,
    maxAbs: Float,
    stemColor: Color,
    stemWidth: Float,
    progress: Float,
) {
    val x = n.toFloat() / lastIndex * canvasWidth
    val normalized = h[n] / maxAbs
    val y = centerY - normalized * halfHeight * progress

    drawLine(
        color = stemColor,
        start = Offset(x, centerY),
        end = Offset(x, y),
        strokeWidth = stemWidth,
    )
}
