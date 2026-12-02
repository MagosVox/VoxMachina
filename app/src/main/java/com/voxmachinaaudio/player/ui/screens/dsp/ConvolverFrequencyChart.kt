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
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.unit.dp
import com.voxmachinaaudio.player.ui.theme.DimWhite
import com.voxmachinaaudio.player.ui.theme.WarmWhiteAccent
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.sin

/**
 * Frequency response chart for a loaded convolver impulse response.
 *
 * Renders the magnitude response (|H(f)|) of the IR on a log-frequency / dB
 * canvas. Animates from flat (0 dB) to the final response on IR change —
 * mirrors [ResamplerFrequencyChart] for visual consistency.
 *
 * The DFT is computed once per IR via [remember] and cached for the lifetime
 * of the composition. For typical 4096-tap IRs at 500 frequency points,
 * this is ~4M operations — about 10–20 ms on a modern phone, one-time.
 *
 * For stereo IRs the LEFT channel is used for the magnitude plot. For most
 * AutoEQ headphone IRs the L and R channels are identical or near-identical
 * so the visual difference is invisible; for true-stereo IRs the chart still
 * communicates the dominant shape. A future enhancement could plot both
 * channels as overlapping traces.
 */
@Composable
fun ConvolverFrequencyChart(
    samples: FloatArray?,
    channels: Int,
    sampleRateHz: Int,
    modifier: Modifier = Modifier,
) {
    // Compute the magnitude spectrum off the UI thread (Council P3 fix). For
    // typical 4096-tap IRs at 500 frequency points the DFT is ~4M ops, ~10–
    // 20 ms on a modern phone — borderline acceptable on the main thread but
    // capable of hitching on slower devices, especially for larger IRs (16k
    // taps = ~16M ops = ~60 ms+). produceState dispatches the compute to
    // Dispatchers.Default and renders an empty grid until the result lands.
    val dBPoints: FloatArray? by produceState<FloatArray?>(
        initialValue = null,
        samples, channels, sampleRateHz,
    ) {
        value = if (samples == null || sampleRateHz <= 0) {
            null
        } else {
            withContext(Dispatchers.Default) {
                computeIrFrequencyResponseDb(samples, channels, sampleRateHz)
            }
        }
    }

    val hasData = dBPoints != null
    val progress = remember { Animatable(if (hasData) 1f else 0f) }
    LaunchedEffect(hasData, dBPoints) {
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
            val w = size.width
            val h = size.height

            // IR responses commonly sit in the [-40 dB, +10 dB] band. Using a tighter range than the resampler chart
            // (-120..0) so the IR shape fills the canvas.
            val minDb = -40f
            val maxDb = 10f
            val dbRange = maxDb - minDb // 50

            val minFreq = 20f
            val maxFreq = sampleRateHz / 2f
            val logMin = log10(minFreq)
            val logMax = log10(maxFreq)

            // ---- Grid ----

            val gridColor = DimWhite.copy(alpha = 0.05f)

            // Horizontal: dB lines at -30, -20, -10, 0
            for (db in listOf(-30f, -20f, -10f, 0f)) {
                if (db < minDb || db > maxDb) continue
                val y = (maxDb - db) / dbRange * h
                drawLine(gridColor, Offset(0f, y), Offset(w, y), strokeWidth = 0.5f)
            }

            // Vertical: decade marks (100, 1k, 10k)
            for (freq in listOf(100f, 1000f, 10000f)) {
                if (freq > maxFreq) continue
                val x = (log10(freq) - logMin) / (logMax - logMin) * w
                drawLine(gridColor, Offset(x, 0f), Offset(x, h), strokeWidth = 0.5f)
            }

            // Zero line (0 dB)
            val zeroY = (maxDb - 0f) / dbRange * h
            drawLine(
                WarmWhiteAccent.copy(alpha = 0.10f),
                Offset(0f, zeroY),
                Offset(w, zeroY),
                strokeWidth = 1f,
            )

            // ---- Curve ----

            val dbValues = dBPoints ?: return@Canvas
            val points = dbValues.size
            val animProgress = progress.value

            val path = Path()
            val fillPath = Path()

            // Fill starts at the 0 dB baseline (where unity gain sits visually)
            fillPath.moveTo(0f, zeroY)

            for (i in 0 until points) {
                val frac = i.toFloat() / (points - 1)
                val x = frac * w

                // Animate from 0 dB (flat) to the final dB at progress=1
                val db = dbValues[i] * animProgress
                val y = ((maxDb - db) / dbRange * h).coerceIn(0f, h)

                if (i == 0) {
                    path.moveTo(x, y)
                    fillPath.lineTo(x, y)
                } else {
                    path.lineTo(x, y)
                    fillPath.lineTo(x, y)
                }
            }

            // Close fill path back to the zero baseline
            fillPath.lineTo(w, zeroY)
            fillPath.close()

            // Fill + primary stroke (same warm white treatment as resampler chart)
            drawPath(fillPath, WarmWhiteAccent.copy(alpha = 0.06f))
            drawPath(path, WarmWhiteAccent.copy(alpha = 0.9f), style = Stroke(width = 1.5.dp.toPx()))
        }
    }
}

// ---- Offline DFT computation ----

private const val RESPONSE_POINTS = 500
private const val DB_FLOOR = -60f

/**
 * Compute the magnitude response of [samples] at [RESPONSE_POINTS] log-spaced
 * frequencies from 20 Hz to [sampleRateHz] / 2.
 *
 * For stereo IRs the LEFT channel is extracted (every other sample starting
 * at index 0). For mono IRs the samples array is used directly.
 */
private fun computeIrFrequencyResponseDb(
    samples: FloatArray,
    channels: Int,
    sampleRateHz: Int,
): FloatArray {
    require(channels in 1..2) { "channels must be 1 or 2: $channels" }

    // Extract the left (or only) channel for the magnitude plot.
    val h: FloatArray = if (channels == 1) {
        samples
    } else {
        val taps = samples.size / 2
        FloatArray(taps) { i -> samples[i * 2] }
    }
    val firLength = h.size

    val minFreq = 20.0
    val maxFreq = sampleRateHz / 2.0
    val logMin = log10(minFreq)
    val logMax = log10(maxFreq)

    val result = FloatArray(RESPONSE_POINTS)

    for (i in 0 until RESPONSE_POINTS) {
        val frac = i.toDouble() / (RESPONSE_POINTS - 1)
        val logFreq = logMin + frac * (logMax - logMin)
        val freq = 10.0.pow(logFreq)

        val omega = 2.0 * PI * freq / sampleRateHz

        var hReal = 0.0
        var hImag = 0.0
        for (n in 0 until firLength) {
            val nw = n * omega
            hReal += h[n] * cos(nw)
            hImag -= h[n] * sin(nw)
        }

        val magSq = hReal * hReal + hImag * hImag
        val db = if (magSq > 1e-30) (10.0 * log10(magSq)).toFloat() else DB_FLOOR
        result[i] = db.coerceIn(DB_FLOOR, 20f)
    }

    return result
}
