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

package com.voxmachinaaudio.player.ui.screens.eq

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.voxmachinaaudio.player.engine.dsp.BiquadBand
import com.voxmachinaaudio.player.engine.dsp.BiquadCoefficients
import com.voxmachinaaudio.player.engine.dsp.EqMode
import com.voxmachinaaudio.player.ui.theme.DimWhite
import com.voxmachinaaudio.player.ui.theme.LocalTextContrastColors
import com.voxmachinaaudio.player.ui.theme.WarmWhiteAccent
import com.voxmachinaaudio.player.ui.util.LocalVoxDimensions
import java.util.Locale
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin

@Composable
internal fun FrequencyResponseCurve(
    bands: List<BiquadBand>,
    sampleRateHz: Int,
    modifier: Modifier = Modifier,
    mode: EqMode = EqMode.PARAMETRIC,
    // When
    // non-null, forces the render axis to this exact value instead of the
    // dynamic curve-content-derived bound below, so the paint canvas's INPUT
    // mapping ([canvasYToGainDb]'s fixed [com.voxmachinaaudio.player.ui.screens.studio.STUDIO_PAINT_AXIS_MAX_DB])
    // and this composable's RENDER mapping agree pixel-for-pixel. Default `null`
    // keeps the inline [EqScreen] editor's dynamic-axis behavior. The
    // Studio call site passes `fixedAxisMaxDb = STUDIO_PAINT_AXIS_MAX_DB`
    // (12f). An out-of-envelope band (an imported profile with |gain| > 12)
    // still renders its curve/marker clamped to this ceiling — the existing
    // `coerceIn(-maxDb, maxDb)` below does that automatically once `maxDb`
    // itself is pinned to the fixed value.
    fixedAxisMaxDb: Float? = null,
    // When true, overlays
    // reference-decade x-axis labels (100 Hz / 1 kHz / 10 kHz) along the
    // bottom edge, plus a small per-enabled-band Hz label near each band's
    // dot. Default `false` keeps the inline [EqScreen] editor label-free;
    // opt-in like the [fixedAxisMaxDb] param above. The Studio call site
    // (`TuningStudioShell.kt`) passes `true`.
    showFrequencyLabels: Boolean = false,
) {
    val voxDims = LocalVoxDimensions.current

    // Compute dynamic y-bounds at composition time so the canvas and corner label share the same
    // value — SKIPPED entirely when [fixedAxisMaxDb] is supplied (Studio paint canvas hot path):
    // computeYBounds is an O(200 points × N bands) biquad pass whose result (curveMin/
    // curveMax) is discarded unread when the axis is pinned, so calling it there would be pure waste
    // paid on every paint frame. The inline [EqScreen] editor (fixedAxisMaxDb == null) still
    // computes and uses the dynamic bound.
    val maxDb = fixedAxisMaxDb ?: run {
        val (curveMin, curveMax) = computeYBounds(bands, sampleRateHz, mode)
        max(12f, max(abs(curveMin), abs(curveMax)) + 2f)
    }

    // Dynamic grid markers: step rounded to nearest multiple of 3, at least 3.
    val rawStep = ceil(maxDb / 4f).toInt()
    val gridStep = if (rawStep <= 0) 3 else {
        val rem = rawStep % 3
        if (rem == 0) rawStep else rawStep + (3 - rem)
    }
    val gridMarkers: List<Float> = buildList {
        var v = gridStep.toFloat()
        while (v <= maxDb) {
            add(v)
            add(-v)
            v += gridStep
        }
    }.sortedBy { it }

    // A plain Box, not BoxWithConstraints + an overlay Text per band: that would add a
    // SubcomposeLayout pass plus N
    // Text composables (one per enabled band, every paint frame) on top of
    // the Canvas redraw — real per-frame layout cost the paint stroke can't
    // afford. The Hz-label overlay draws INSIDE the existing Canvas draw
    // pass instead (see the `showFrequencyLabels` block below), so no extra
    // composable/subcomposition is emitted regardless of band count.
    val density = LocalDensity.current
    val axisLabelSizePx = remember(density) { with(density) { 9.sp.toPx() } }
    // Remembered, reused android.graphics.Paint instances (avoid a
    // fresh allocation every paint frame); mutated per-draw only for the
    // cheap scalar fields (color/textSize), never reallocated.
    val decadeLabelPaint = remember {
        android.graphics.Paint().apply {
            isAntiAlias = true
            textAlign = android.graphics.Paint.Align.CENTER
        }
    }
    val bandLabelPaint = remember {
        android.graphics.Paint().apply {
            isAntiAlias = true
            textAlign = android.graphics.Paint.Align.CENTER
        }
    }
    val axisLabelColor = DimWhite.copy(alpha = 0.4f)
    val bandLabelColor = WarmWhiteAccent.copy(alpha = 0.4f)

    Box(
        modifier = modifier
            .background(Color(0xFF0A0A0A), RoundedCornerShape(12.dp))
            .padding(1.dp),
    ) {
        Canvas(modifier = Modifier.fillMaxSize()) {
            val w = size.width
            val h = size.height
            val minFreq = 20f
            val maxFreq = 20000f
            val logMin = log10(minFreq)
            val logMax = log10(maxFreq)

            // Subtle grid — dynamic spacing
            val gridColor = DimWhite.copy(alpha = 0.05f)
            val fineGridColor = DimWhite.copy(alpha = 0.025f)
            // Horizontal: dynamic grid markers
            for (db in gridMarkers) {
                val y = h / 2f - (db / maxDb) * (h / 2f)
                val color = if (db.toInt() % 6 == 0) gridColor else fineGridColor
                drawLine(color, Offset(0f, y), Offset(w, y), strokeWidth = 0.5f)
            }
            // Vertical: octave markers (31.25, 62.5, 125, 250, 500, 1k, 2k, 4k, 8k, 16k)
            for (freq in listOf(31.25f, 62.5f, 125f, 250f, 500f, 1000f, 2000f, 4000f, 8000f, 16000f)) {
                val x = (log10(freq) - logMin) / (logMax - logMin) * w
                drawLine(fineGridColor, Offset(x, 0f), Offset(x, h), strokeWidth = 0.5f)
            }

            // Zero line — golden, very subtle
            val zeroY = h / 2f
            drawLine(WarmWhiteAccent.copy(alpha = 0.10f), Offset(0f, zeroY), Offset(w, zeroY), strokeWidth = 1f)

            // Compute combined frequency response
            val points = 200
            val path = Path()
            val fillPath = Path()
            fillPath.moveTo(0f, zeroY)

            // PARAMETRIC's per-band [BiquadCoefficients] do NOT depend on frequency, so they
            // are computed ONCE per band here — hoisted out of the 200-point loop below —
            // rather than once per band PER POINT (O(points × bands) coefficient recomputes,
            // the per-frame cost driver once a full curve is painted). Only enabled,
            // signal-altering bands ([BiquadBand.altersSignal]) are precomputed, the same filter as in computeYBounds; the draw loop iterates this pre-filtered list.
            val activeParametricCoeffs: List<Pair<BiquadBand, BiquadCoefficients>> = if (mode == EqMode.PARAMETRIC) {
                bands.filter { it.altersSignal() }
                    .map { it to BiquadCoefficients.compute(it, sampleRateHz) }
            } else {
                emptyList()
            }

            // GRAPHIC analog of the PARAMETRIC coefficient-hoist above.
            // [computeGraphicFirTargetDb] otherwise runs
            // `bands.filter { it.enabled }.sortedBy { it.frequency }` on EVERY
            // one of the 200 sample points below (~200 redundant list
            // allocations + sorts per frame). Hoisted here, once per frame,
            // and fed to [computeGraphicFirTargetDbSorted] inside the loop.
            val sortedEnabledGraphicBands: List<BiquadBand> = if (mode == EqMode.GRAPHIC) {
                bands.filter { it.enabled }.sortedBy { it.frequency }
            } else {
                emptyList()
            }

            for (i in 0..points) {
                val frac = i.toFloat() / points
                val logFreq = logMin + frac * (logMax - logMin)
                val freq = 10f.pow(logFreq)
                val x = frac * w

                // Per-frequency magnitude: branch on mode.
                // Graphic → FIR target (linear-in-dB on log-Hz interpolation across enabled bands).
                // Parametric → biquad-cascade sum (original path; coefficients precomputed above).
                val totalDb: Float = when (mode) {
                    EqMode.GRAPHIC -> {
                        val v = computeGraphicFirTargetDbSorted(sortedEnabledGraphicBands, freq)
                        if (!v.isFinite()) 0f else v.coerceIn(-maxDb, maxDb)
                    }
                    EqMode.PARAMETRIC -> {
                        var sum = 0f
                        for ((_, coeffs) in activeParametricCoeffs) {
                            val bandDb = magnitudeDbAtFreq(coeffs, freq, sampleRateHz)
                            if (!bandDb.isFinite()) continue
                            sum += bandDb
                        }
                        // coerceIn: a no-op under the DYNAMIC default axis (maxDb >= curveMax + 2f by
                        // construction), but LOAD-BEARING under fixedAxisMaxDb (the Studio paint canvas),
                        // where it produces the intentional ±12 dB visual clamp so the drawn dot agrees
                        // with the finger position — see the fixedAxisMaxDb param KDoc.
                        sum.coerceIn(-maxDb, maxDb)
                    }
                }

                val y = h / 2f - (totalDb / maxDb) * (h / 2f)

                if (i == 0) {
                    path.moveTo(x, y)
                    fillPath.lineTo(x, y)
                } else {
                    path.lineTo(x, y)
                    fillPath.lineTo(x, y)
                }
            }

            // Close fill path
            fillPath.lineTo(w, zeroY)
            fillPath.close()

            // Draw fill — gradient from curve color to transparent
            drawPath(fillPath, WarmWhiteAccent.copy(alpha = 0.06f))
            // Draw glow layer (thicker, lower alpha — creates soft edge)
            drawPath(path, WarmWhiteAccent.copy(alpha = 0.08f), style = Stroke(width = 6.dp.toPx()))
            // Draw primary curve
            drawPath(path, WarmWhiteAccent.copy(alpha = 0.9f), style = Stroke(width = 1.5.dp.toPx()))

            // Band frequency markers — small dots on the zero line
            for (band in bands) {
                if (!band.enabled) continue
                val bx = (log10(band.frequency) - logMin) / (logMax - logMin) * w
                drawCircle(
                    WarmWhiteAccent.copy(alpha = 0.25f),
                    radius = 2.dp.toPx(),
                    center = Offset(bx, zeroY),
                )
            }

            // The Hz-label overlay draws IN
            // this same Canvas draw pass (nativeCanvas.drawText) rather than
            // as separate composables in a BoxWithConstraints (see this
            // composable's header comment). Uses the SAME log-Hz px mapping
            // (`logMin`/`logMax`/`w`/`h`) the curve/grid/band-dots above
            // already compute — no separate Dp-based mapping needed since
            // this is drawn in the same px draw scope, not a subcomposition.
            if (showFrequencyLabels) {
                decadeLabelPaint.textSize = axisLabelSizePx
                decadeLabelPaint.color = axisLabelColor.toArgb()
                bandLabelPaint.textSize = axisLabelSizePx
                bandLabelPaint.color = bandLabelColor.toArgb()
                val nativeCanvas = drawContext.canvas.nativeCanvas

                // (a) Reference-decade x-axis labels, bottom-anchored.
                for ((freq, label) in STUDIO_CURVE_DECADE_REFERENCE_LABELS) {
                    val x = (log10(freq) - logMin) / (logMax - logMin) * w
                    nativeCanvas.drawText(label, x, h - 6.dp.toPx(), decadeLabelPaint)
                }

                // (b) Per-enabled-band Hz labels, anchored just above the
                // band's dot on the zero line (`zeroY = h / 2f` above) so
                // they never sit on top of the curve itself.
                for (band in bands) {
                    if (!band.enabled) continue
                    val bx = (log10(band.frequency) - logMin) / (logMax - logMin) * w
                    nativeCanvas.drawText(
                        formatBandFrequencyLabel(band.frequency),
                        bx,
                        zeroY - 12.dp.toPx(),
                        bandLabelPaint,
                    )
                }
            }
        }

        // Corner scale label — top-right, dim and small. Stays a Text
        // overlay (cheap: one composable, only re-lays-out when `maxDb`
        // changes, not per band/paint-frame) rather than moving into the
        // draw pass.
        Text(
            text = "±${maxDb.toInt()} dB",
            style = MaterialTheme.typography.bodySmall.copy(fontFeatureSettings = "tnum"),
            color = LocalTextContrastColors.current.tertiary,
            modifier = Modifier
                .align(Alignment.TopEnd)
                .padding(horizontal = voxDims.spacerSm, vertical = voxDims.spacerSm),
        )
    }
}

/**
 * Sibling of [FrequencyResponseCurve] that draws ONLY the Hz-label overlay
 * (the reference-decade axis labels + per-band frequency labels) in its own
 * `Canvas`, isolated from the curve geometry.
 *
 * Drawn in its own `Canvas`, separate from the curve geometry: the labels
 * depend ONLY on frequency/enabled/count — never `gainDb` — so a gain-driven
 * curve re-record must not re-rasterize them. This lets the
 * Studio paint canvas ([com.voxmachinaaudio.player.ui.screens.studio.TuningStudioShell]'s
 * `StudioPaintCanvas`) give this its own `graphicsLayer()` and feed it a
 * referentially-stable [labelSpecs] across a gain-only paint stroke — Compose
 * then skips this composable's recomposition entirely for the duration of
 * the stroke (see the call site's own KDoc for the stability contract).
 *
 * Matches the `showFrequencyLabels` block of [FrequencyResponseCurve]:
 * decade-reference labels ("100"/"1k"/"10k"), per-band `nativeCanvas.drawText`
 * loop, log-Hz x-mapping, `DimWhite`/`WarmWhiteAccent`-alpha paints.
 *
 * @param labelSpecs (frequencyHz, formattedLabel) pairs for every ENABLED
 *   band — deliberately excludes `gainDb` so a caller can key a `remember` on
 *   just the enabled-frequency signature and get a stable reference across a
 *   gain-only paint stroke (this composable never reads gain at all, so it
 *   structurally cannot destabilize on one).
 */
@Composable
internal fun FrequencyLabelsOverlay(
    labelSpecs: List<Pair<Float, String>>,
    modifier: Modifier = Modifier,
) {
    val density = LocalDensity.current
    val axisLabelSizePx = remember(density) { with(density) { 9.sp.toPx() } }
    val decadeLabelPaint = remember {
        android.graphics.Paint().apply {
            isAntiAlias = true
            textAlign = android.graphics.Paint.Align.CENTER
        }
    }
    val bandLabelPaint = remember {
        android.graphics.Paint().apply {
            isAntiAlias = true
            textAlign = android.graphics.Paint.Align.CENTER
        }
    }
    val axisLabelColor = DimWhite.copy(alpha = 0.4f)
    val bandLabelColor = WarmWhiteAccent.copy(alpha = 0.4f)

    Canvas(modifier = modifier) {
        val w = size.width
        val h = size.height
        val minFreq = 20f
        val maxFreq = 20000f
        val logMin = log10(minFreq)
        val logMax = log10(maxFreq)
        val zeroY = h / 2f

        decadeLabelPaint.textSize = axisLabelSizePx
        decadeLabelPaint.color = axisLabelColor.toArgb()
        bandLabelPaint.textSize = axisLabelSizePx
        bandLabelPaint.color = bandLabelColor.toArgb()
        val nativeCanvas = drawContext.canvas.nativeCanvas

        // (a) Reference-decade x-axis labels, bottom-anchored.
        for ((freq, label) in STUDIO_CURVE_DECADE_REFERENCE_LABELS) {
            val x = (log10(freq) - logMin) / (logMax - logMin) * w
            nativeCanvas.drawText(label, x, h - 6.dp.toPx(), decadeLabelPaint)
        }

        // (b) Per-enabled-band Hz labels, anchored just above the band's dot
        // on the zero line so they never sit on top of the curve itself.
        for ((freq, label) in labelSpecs) {
            val bx = (log10(freq) - logMin) / (logMax - logMin) * w
            nativeCanvas.drawText(label, bx, zeroY - 12.dp.toPx(), bandLabelPaint)
        }
    }
}

/** [FrequencyResponseCurve]'s bottom-edge reference-decade labels — (frequency, display label). */
private val STUDIO_CURVE_DECADE_REFERENCE_LABELS: List<Pair<Float, String>> = listOf(
    100f to "100",
    1000f to "1k",
    10000f to "10k",
)

/**
 * Compact Hz label for a band-frequency marker ([FrequencyResponseCurve]'s
 * `showFrequencyLabels` overlay) — sub-1kHz renders as a plain rounded
 * integer ("250"); 1kHz+ renders in "k" shorthand, one decimal place ONLY
 * when the value isn't a round thousand ("1k", "1.2k", "10k"). Pure,
 * JVM-testable.
 */
internal fun formatBandFrequencyLabel(freqHz: Float): String {
    if (freqHz < 1000f) return freqHz.roundToInt().toString()
    val khz = freqHz / 1000f
    val roundedKhz = khz.roundToInt()
    return if (abs(khz - roundedKhz) < 0.05f) {
        "${roundedKhz}k"
    } else {
        String.format(Locale.US, "%.1fk", khz)
    }
}

/**
 * Graphic-mode target magnitude in dB at the given frequency.
 *
 * Linear interpolation of [bands] gainDb across log10(frequency).
 * Disabled bands are excluded. Outside the table's outermost
 * enabled-band frequencies, the response is flat at the boundary
 * band's gain (NOT at 0 dB). Mirrors the EqualizerAPO interpolation
 * documented at fir_synthesis.h:29-41, which is the contract the
 * native FIR synthesis is built against.
 *
 * Edge cases:
 *   - No enabled bands  → returns 0f (identity FIR target)
 *   - Single enabled band → returns that band's gainDb (flat extension)
 *   - freq exactly at a band center → returns that band's gainDb
 *   - freq below lowest enabled band → lowest band's gainDb
 *   - freq above highest enabled band → highest band's gainDb
 *
 * Pure JVM-testable.
 */
internal fun computeGraphicFirTargetDb(bands: List<BiquadBand>, freq: Float): Float {
    val enabled = bands.filter { it.enabled }.sortedBy { it.frequency }
    return computeGraphicFirTargetDbSorted(enabled, freq)
}

/**
 * Performance-hoisted sibling of [computeGraphicFirTargetDb] — identical
 * interpolation contract, but assumes [sortedEnabled] is ALREADY filtered to
 * enabled bands and sorted ascending by [BiquadBand.frequency] (no internal
 * filter/sort). [FrequencyResponseCurve]'s draw loop calls this once PER
 * SAMPLE POINT (~200/frame) against a single frame-hoisted `sortedEnabled`
 * list, rather than re-filtering/re-sorting the full `bands` list on every
 * point — the GRAPHIC analog of the PARAMETRIC coefficient hoist
 * ([activeParametricCoeffs]) already applied to the draw loop. The original
 * [computeGraphicFirTargetDb] is left untouched as a thin delegate (filters +
 * sorts once, then calls this) so its own direct unit tests and any other
 * caller that cannot guarantee pre-sorted input are unaffected.
 *
 * Named distinctly (not a true overload) — both take `(List<BiquadBand>,
 * Float)` at the Kotlin source level, which Kotlin's own overload resolution
 * treats as an unconditional ambiguity regardless of parameter name (and
 * would additionally clash at the JVM bytecode level after erasure), so a
 * same-named overload is not viable here.
 */
internal fun computeGraphicFirTargetDbSorted(sortedEnabled: List<BiquadBand>, freq: Float): Float {
    val enabled = sortedEnabled
    if (enabled.isEmpty()) return 0f

    val first = enabled.first()
    val last = enabled.last()

    if (freq <= first.frequency) return first.gainDb
    if (freq >= last.frequency) return last.gainDb

    // Find the bracketing pair.
    var low = first
    var high = last
    for (i in 0 until enabled.size - 1) {
        val a = enabled[i]
        val b = enabled[i + 1]
        if (a.frequency <= freq && freq <= b.frequency) {
            low = a
            high = b
            break
        }
    }

    // Defensive: degenerate sort (two bands at identical frequency).
    if (low.frequency == high.frequency) return low.gainDb

    val logFreq = log10(freq)
    val logLow = log10(low.frequency)
    val logHigh = log10(high.frequency)
    val t = (logFreq - logLow) / (logHigh - logLow)
    return low.gainDb + t * (high.gainDb - low.gainDb)
}

/**
 * Compute the minimum and maximum of the summed frequency-response curve across 200 sample points.
 *
 * Pure function — no Compose dependencies. NaN/Inf-safe: per-band non-finite contributions
 * are skipped before accumulation; the returned pair is always finite.
 *
 * In Graphic mode, uses [computeGraphicFirTargetDb] — the FIR target curve (linear-in-dB on
 * log-Hz interpolation). In Parametric mode, uses the biquad-cascade sum via
 * [estimateBandResponseDb], which is the original behavior.
 *
 * Used by [FrequencyResponseCurve] to derive a dynamic maxDb that expands when imported
 * profiles contain out-of-envelope values.
 */
internal fun computeYBounds(
    bands: List<BiquadBand>,
    sampleRateHz: Int,
    mode: EqMode = EqMode.PARAMETRIC,
): Pair<Float, Float> {
    val points = 200
    val logMin = log10(20f)
    val logMax = log10(20000f)
    var curveMin = 0f
    var curveMax = 0f

    // Same GRAPHIC hoist as FrequencyResponseCurve's draw loop — computed once
    // per call rather than once per one of the 200 sample points below. This
    // path is skipped in the Studio paint canvas (fixedAxisMaxDb != null), but
    // the inline EqScreen editor still calls computeYBounds every frame, so
    // the hoist applies there too.
    val sortedEnabledGraphicBands: List<BiquadBand> = if (mode == EqMode.GRAPHIC) {
        bands.filter { it.enabled }.sortedBy { it.frequency }
    } else {
        emptyList()
    }

    for (i in 0..points) {
        val frac = i.toFloat() / points
        val logFreq = logMin + frac * (logMax - logMin)
        val freq = 10f.pow(logFreq)

        val totalDb: Float = when (mode) {
            EqMode.GRAPHIC -> {
                val v = computeGraphicFirTargetDbSorted(sortedEnabledGraphicBands, freq)
                if (!v.isFinite()) continue else v
            }
            EqMode.PARAMETRIC -> {
                var sum = 0f
                for (band in bands) {
                    if (!band.altersSignal()) continue
                    val bandDb = estimateBandResponseDb(band, freq, sampleRateHz)
                    if (!bandDb.isFinite()) continue
                    sum += bandDb
                }
                if (!sum.isFinite()) continue else sum
            }
        }

        if (totalDb < curveMin) curveMin = totalDb
        if (totalDb > curveMax) curveMax = totalDb
    }

    return Pair(curveMin, curveMax)
}

/**
 * Estimate the magnitude response of a single biquad band at a given frequency.
 * Uses the transfer function H(z) evaluated at z = e^(j*2*pi*f/fs).
 *
 * This is a thin wrapper delegating to [BiquadCoefficients.compute] (once
 * per call) and [magnitudeDbAtFreq] (the pure H(z) evaluation). It is the
 * single-call convenience API; the hot per-frame draw loop in
 * [FrequencyResponseCurve] calls the two halves separately so a band's
 * [BiquadCoefficients] are computed ONCE per frame, not once per one of the
 * 200 sampled points.
 */
internal fun estimateBandResponseDb(band: BiquadBand, freq: Float, sampleRateHz: Int): Float {
    val c = BiquadCoefficients.compute(band, sampleRateHz)
    return magnitudeDbAtFreq(c, freq, sampleRateHz)
}

/**
 * Pure H(z) magnitude-response evaluation at [freq], given already-computed
 * biquad [coefficients] — the coefficient-independent half of
 * [estimateBandResponseDb], split out so a per-frame draw loop can compute a
 * band's [BiquadCoefficients] ONCE and evaluate this per sample point,
 * instead of recomputing coefficients (which do not depend on frequency) at
 * every one of the 200 sampled points. Uses the transfer function H(z)
 * evaluated at z = e^(j*2*pi*f/fs). Identical math to
 * [estimateBandResponseDb]'s prior inline body — same source of truth, just
 * split at the coefficient/evaluation seam.
 */
internal fun magnitudeDbAtFreq(coefficients: BiquadCoefficients, freq: Float, sampleRateHz: Int): Float {
    val c = coefficients
    if (c == BiquadCoefficients.UNITY) return 0f

    val w = 2.0 * PI * freq / sampleRateHz
    val cosW = cos(w)
    val cos2W = cos(2.0 * w)
    val sinW = sin(w)
    val sin2W = sin(2.0 * w)

    // H(z) = (b0 + b1*z^-1 + b2*z^-2) / (1 + a1*z^-1 + a2*z^-2)
    val numReal = c.b0 + c.b1 * cosW + c.b2 * cos2W
    val numImag = -(c.b1 * sinW + c.b2 * sin2W)
    val denReal = 1.0 + c.a1 * cosW + c.a2 * cos2W
    val denImag = -(c.a1 * sinW + c.a2 * sin2W)

    val numMagSq = numReal * numReal + numImag * numImag
    val denMagSq = denReal * denReal + denImag * denImag

    if (denMagSq < 1e-30) return 0f
    val magSq = numMagSq / denMagSq
    if (!magSq.isFinite() || magSq <= 0.0) return 0f

    return (10.0 * log10(magSq)).toFloat()
}
