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
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.voxmachinaaudio.player.ui.theme.DimWhite
import com.voxmachinaaudio.player.ui.theme.WarmWhiteAccent
import java.util.Locale
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Composite frequency response of the resampler a session was BUILT with.
 *
 * The curve is the product of the built stages' responses, each evaluated at its own filter rate
 * ([computeCompositeResponseDb]) and plotted against PHYSICAL frequency, log-spaced from [CHART_MIN_HZ] to
 * [axisMaxHz] (the larger of the two Nyquist frequencies). 0 dB is the passband: every stage is normalised to its
 * own DC gain, so the zero line is what the passband carries. Dashed verticals mark the source and output Nyquist
 * frequencies ([markersHz]). Animates from flat (0 dB) to the final response on data change: the rejection carves
 * downward.
 *
 * The taps the chart is computed from are carried as float32, so its floor is [CHART_DB_FLOOR]: below it the chart
 * shows the carriage's resolution, not the filter's.
 */
@Composable
fun ResamplerFrequencyChart(
    dBPoints: FloatArray?,
    axisMaxHz: Float,
    modifier: Modifier = Modifier,
    markersHz: List<Float> = emptyList(),
) {
    // Animate from flat (0 dB) to final response on data change.
    // Guard: only animate when data is non-null (skip null→null on initial compose).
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

    val density = LocalDensity.current
    val labelSizePx = remember(density) { with(density) { 9.sp.toPx() } }
    val labelPaint = remember {
        android.graphics.Paint().apply {
            isAntiAlias = true
            textAlign = android.graphics.Paint.Align.CENTER
        }
    }
    val labelColor = DimWhite.copy(alpha = 0.4f)

    Box(
        modifier = modifier
            .background(Color(0xFF0A0A0A), RoundedCornerShape(12.dp))
            .padding(1.dp),
    ) {
        Canvas(modifier = Modifier.fillMaxSize()) {
            val w = size.width
            val h = size.height

            val minDb = CHART_DB_FLOOR
            val maxDb = 0f
            val dbRange = maxDb - minDb

            val minFreq = CHART_MIN_HZ.toFloat()
            val maxFreq = axisMaxHz.coerceAtLeast(minFreq * 2f)
            val logMin = log10(minFreq)
            val logMax = log10(maxFreq)

            // ---- Grid ----

            val gridColor = DimWhite.copy(alpha = 0.05f)

            // Horizontal: dB lines every 20 dB down to the floor.
            var gridDb = -20f
            while (gridDb >= minDb) {
                val y = (maxDb - gridDb) / dbRange * h
                drawLine(gridColor, Offset(0f, y), Offset(w, y), strokeWidth = 0.5f)
                gridDb -= 20f
            }

            // Vertical: decade marks (100, 1k, 10k), labelled along the bottom edge.
            labelPaint.textSize = labelSizePx
            labelPaint.color = labelColor.toArgb()
            val nativeCanvas = drawContext.canvas.nativeCanvas
            for ((freq, label) in listOf(100f to "100", 1000f to "1k", 10000f to "10k")) {
                if (freq > maxFreq) continue
                val x = (log10(freq) - logMin) / (logMax - logMin) * w
                drawLine(gridColor, Offset(x, 0f), Offset(x, h), strokeWidth = 0.5f)
                nativeCanvas.drawText(label, x, h - 6.dp.toPx(), labelPaint)
            }

            // Nyquist markers: the source's and the output's, dashed.
            val markerColor = WarmWhiteAccent.copy(alpha = 0.22f)
            val dash = PathEffect.dashPathEffect(floatArrayOf(6f, 6f))
            for (freq in markersHz) {
                if (freq < minFreq || freq > maxFreq) continue
                val x = (log10(freq) - logMin) / (logMax - logMin) * w
                drawLine(markerColor, Offset(x, 0f), Offset(x, h), strokeWidth = 1f, pathEffect = dash)
            }

            // Zero line (0 dB = the passband)
            val zeroY = 0f // 0 dB maps to top
            drawLine(
                WarmWhiteAccent.copy(alpha = 0.10f),
                Offset(0f, zeroY),
                Offset(w, zeroY),
                strokeWidth = 1f,
            )

            // ---- Curve ----

            val dbValues = dBPoints ?: return@Canvas
            val points = dbValues.size
            if (points < 2) return@Canvas
            val animProgress = progress.value

            val path = Path()
            val fillPath = Path()

            // Fill starts at the bottom of the canvas
            fillPath.moveTo(0f, h)

            for (i in 0 until points) {
                val frac = i.toFloat() / (points - 1)
                val x = frac * w

                // Animate: at progress=0 all points are 0 dB (flat line at top)
                // at progress=1 all points are at their final dB values
                val db = dbValues[i] * animProgress
                // Map dB to y: 0 dB -> top (0), floor -> bottom (h)
                val y = ((maxDb - db) / dbRange * h).coerceIn(0f, h)

                if (i == 0) {
                    path.moveTo(x, y)
                    fillPath.lineTo(x, y)
                } else {
                    path.lineTo(x, y)
                    fillPath.lineTo(x, y)
                }
            }

            // Close fill path down to the bottom of the canvas
            fillPath.lineTo(w, h)
            fillPath.close()

            // Fill + primary stroke
            drawPath(fillPath, WarmWhiteAccent.copy(alpha = 0.06f))
            drawPath(path, WarmWhiteAccent.copy(alpha = 0.9f), style = Stroke(width = 1.5.dp.toPx()))
        }
    }
}

// ---- Composite response of the built stages ----

/** Lowest plotted frequency, Hz. */
internal const val CHART_MIN_HZ = 20.0

/** Log-spaced points of the composite response. */
internal const val CHART_POINTS = 512

/** The chart's floor, dB. The taps are carried as float32; below this the plot would show the carriage, not the filter. */
internal const val CHART_DB_FLOOR = -120f

/**
 * The rate, in Hz, at which a stage's FILTER runs (the rate its as-built taps are spaced at), from the stage's
 * description: a halfband-up and the 2x FFT stage filter at the output rate, a halfband-down and the 1x FFT stage at
 * the input rate, and the polyphase at the oversampled rate `rateIn * p`. Kinds are `resampler_cascade.h` `StageKind`:
 * 0 halfband up, 1 halfband down, 2 poly, 3 dft lowpass, 4 dft x2, 5 dft xN (the post-dft x2^k stage).
 */
internal fun stageFilterRateHz(kind: Int, p: Int, rateIn: Int, rateOut: Int): Double = when (kind) {
    0, 4, 5 -> rateOut.toDouble()
    1, 3 -> rateIn.toDouble()
    else -> rateIn.toDouble() * p
}

/** One stage for the chart: its taps in time order and the rate they are spaced at. */
internal class ChartStage(val taps: FloatArray, val filterRateHz: Double)

/**
 * The composite magnitude response, in dB, of [stages] on [points] log-spaced frequencies from [CHART_MIN_HZ] to
 * [maxFreqHz]: the PRODUCT of the stages' responses, each evaluated at its own filter rate (physical frequency f maps
 * to `2 pi f / filterRate` radians; a stage evaluated past its own Nyquist reads its periodic image, which is the
 * rejection of that image band). Each stage is normalised to its own DC gain, so 0 dB is the passband. Clamped to
 * [CHART_DB_FLOOR]..0.
 *
 * Each point is a direct Goertzel evaluation: O(total taps x points), double precision, no allocation per point. It
 * runs once per (mode, ratio, channels), off the main thread (the ViewModel's chart cache). A direct evaluation, not
 * [com.voxmachinaaudio.player.audio.assay.KotlinRealFft], because the grid is logarithmic from 20 Hz at filter
 * rates up to several MHz: a uniform FFT grid fine enough for 20 Hz would need millions of bins per stage.
 */
internal fun computeCompositeResponseDb(
    stages: List<ChartStage>,
    maxFreqHz: Double,
    points: Int = CHART_POINTS,
): FloatArray {
    require(points >= 2) { "points must be >= 2, was $points" }
    require(maxFreqHz > CHART_MIN_HZ) { "maxFreqHz must exceed $CHART_MIN_HZ, was $maxFreqHz" }
    val logMin = log10(CHART_MIN_HZ)
    val logMax = log10(maxFreqHz)
    val dcGain = DoubleArray(stages.size) { k -> stages[k].taps.sumOf { it.toDouble() } }
    val result = FloatArray(points)
    for (i in 0 until points) {
        val freq = 10.0.pow(logMin + i.toDouble() / (points - 1) * (logMax - logMin))
        var db = 0.0
        for (k in stages.indices) {
            val stage = stages[k]
            val dc = abs(dcGain[k])
            if (dc < 1e-12) continue // a stage with no DC gain has no passband to normalise to; it adds nothing
            val mag = goertzelMagnitude(stage.taps, 2.0 * PI * freq / stage.filterRateHz) / dc
            db += 20.0 * log10(mag.coerceAtLeast(1e-30))
        }
        result[i] = db.toFloat().coerceIn(CHART_DB_FLOOR, 0f)
    }
    return result
}

/** |sum h[n] e^{-j w n}| by the Goertzel recurrence (stable in double over the tap counts the cascade builds). */
private fun goertzelMagnitude(h: FloatArray, omega: Double): Double {
    val c = cos(omega)
    val coeff = 2.0 * c
    var s1 = 0.0
    var s2 = 0.0
    for (n in h.indices) {
        val s0 = h[n] + coeff * s1 - s2
        s2 = s1
        s1 = s0
    }
    // |X|^2 = (s1 - s2 cos w)^2 + (s2 sin w)^2
    val re = s1 - s2 * c
    val im = s2 * sin(omega)
    return sqrt(re * re + im * im)
}

/** "22.05 kHz", "24 kHz", "800 Hz": the axis words, without trailing zeros. */
internal fun formatChartHz(hz: Double): String =
    if (hz >= 1000.0) {
        val k = String.format(Locale.US, "%.3f", hz / 1000.0).trimEnd('0').trimEnd('.')
        "$k kHz"
    } else {
        "${String.format(Locale.US, "%.0f", hz)} Hz"
    }
