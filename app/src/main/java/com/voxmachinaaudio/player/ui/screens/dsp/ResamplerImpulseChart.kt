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
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.voxmachinaaudio.player.ui.theme.DimWhite
import com.voxmachinaaudio.player.ui.theme.WarmWhiteAccent
import java.util.Locale
import kotlin.math.abs

/**
 * Impulse response stem plot of ONE stage of the built resampler.
 *
 * [coefficients] are that stage's as-built taps in time order, spaced at [sampleRateHz]; [label] declares which
 * stage is drawn (the cascade's sharp FFT stage). The composite impulse of a multirate cascade would convolve stages
 * running at different rates and is not drawn, so the caption states the stage, its tap count, its rate and its span
 * in milliseconds: the stems are never to be read as the whole cascade.
 *
 * Stems animate from zero baseline to their final positions on mode change.
 * Pixel-deduplication keeps draw calls proportional to canvas width.
 *
 * Visual signature by filter mode:
 * - Mathematical / Brickwall: symmetric bell / sinc shape centred in the canvas.
 * - Minimum Phase / Apodizing: energy piled on the left (none ahead of the onset above one part in 10^12 of the peak, as measured).
 */
@Composable
fun ResamplerImpulseChart(
    coefficients: FloatArray?,
    modifier: Modifier = Modifier,
    sampleRateHz: Int = 0,
    label: String? = null,
) {
    val prepared = remember(coefficients) {
        if (coefficients == null || coefficients.size < 2) return@remember null
        val maxAbs = coefficients.maxOf { abs(it) }.coerceAtLeast(Float.MIN_VALUE)
        PreparedImpulse(coefficients, maxAbs)
    }
    val caption = remember(coefficients, sampleRateHz, label) {
        when {
            coefficients == null || label == null -> null
            sampleRateHz > 0 -> {
                val spanMs = coefficients.size * 1000.0 / sampleRateHz
                "$label · ${coefficients.size} taps at ${formatChartHz(sampleRateHz.toDouble())} · span " +
                    String.format(Locale.US, "%.1f ms", spanMs)
            }
            else -> "$label · ${coefficients.size} taps"
        }
    }
    // Animate stems from 0 to 1 on coefficient change.
    // Guard: only animate when coefficients are non-null (skip null→null on initial compose).
    val hasData = prepared != null
    val progress = remember { Animatable(if (hasData) 1f else 0f) }
    LaunchedEffect(hasData, coefficients) {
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
      Column(modifier = Modifier.fillMaxSize()) {
        // The caption is a Compose Text above the canvas: it wraps and scales (sp), never clipping at Compact.
        if (caption != null) {
            Text(
                text = caption,
                style = MaterialTheme.typography.labelSmall,
                color = DimWhite.copy(alpha = 0.4f),
                fontSize = 9.sp,
                modifier = Modifier.fillMaxWidth().padding(horizontal = 6.dp, vertical = 2.dp),
            )
        }
        Canvas(modifier = Modifier.fillMaxWidth().weight(1f)) {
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
            val lastIndex = taps - 1
            val halfHeight = canvasHeight / 2f * 0.9f
            val stemWidth = 0.5.dp.toPx()
            val stemColor = WarmWhiteAccent.copy(alpha = 0.35f)
            val animProgress = progress.value

            // Pixel-dedup: keep largest-magnitude stem per pixel column
            var bucketStartX = -2f
            var bestN = 0
            var bestAbsVal = 0f

            for (n in 0..lastIndex) {
                val x = n.toFloat() / lastIndex * canvasWidth
                if (x - bucketStartX >= 1f) {
                    if (bucketStartX >= 0f) {
                        drawAnimatedStem(bestN, lastIndex, canvasWidth, centerY,
                            halfHeight, h, maxAbs, stemColor, stemWidth, animProgress)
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
                drawAnimatedStem(bestN, lastIndex, canvasWidth, centerY,
                    halfHeight, h, maxAbs, stemColor, stemWidth, animProgress)
            }
        }
      }
    }
}

// ---------------------------------------------------------------------------
// Internals
// ---------------------------------------------------------------------------

private class PreparedImpulse(
    val h: FloatArray,
    val maxAbs: Float,
)

private fun androidx.compose.ui.graphics.drawscope.DrawScope.drawAnimatedStem(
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
