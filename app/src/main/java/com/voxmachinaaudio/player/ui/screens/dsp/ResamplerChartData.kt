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

import com.voxmachinaaudio.player.audio.NativeResamplerBridge
import com.voxmachinaaudio.player.audio.ResamplerDescription
import com.voxmachinaaudio.player.audio.transform.ResamplerFilterMode

/**
 * The cache key of one resampler chart: the mode, the SESSION's conversion
 * (source and target rate) and the session's channel count. The ViewModel computes each key once.
 */
data class ResamplerChartKey(
    val mode: ResamplerFilterMode,
    val sourceRateHz: Int,
    val targetRateHz: Int,
    val channels: Int,
)

/**
 * What the two resampler charts draw for one [ResamplerChartKey], computed from the BUILT stages' as-built taps.
 *
 * @property coefficients the taps of the plotted stage (the cascade's sharp FFT stage), in time order; the impulse chart.
 * @property coefficientsRateHz the rate those taps are spaced at.
 * @property coefficientsLabel which stage [coefficients] are, declared ("FFT lowpass stage").
 * @property frequencyResponseDb the composite response (the product of every stage's response at its own rate) on
 *   [CHART_POINTS] log-spaced physical frequencies from [CHART_MIN_HZ] to [axisMaxHz], 0 dB = the passband.
 * @property axisMaxHz the larger of the source and target Nyquist frequencies.
 */
class ResamplerChartData(
    val coefficients: FloatArray,
    val coefficientsRateHz: Int,
    val coefficientsLabel: String,
    val frequencyResponseDb: FloatArray,
    val axisMaxHz: Float,
)

/** The native reads the chart builder needs; production binds the bridge, a test binds a fake. */
internal interface ResamplerChartNative {
    fun describe(src: Int, tgt: Int, mode: Int, channels: Int): ResamplerDescription?
    /** One stage's as-built taps of the conversion in time order into [out] (no handle is created); the count written, or a non-positive value when unavailable. */
    fun stageTaps(src: Int, tgt: Int, mode: Int, stageIndex: Int, out: FloatArray): Int
}

/** The production binding: the JNI bridge. */
internal object BridgeResamplerChartNative : ResamplerChartNative {
    override fun describe(src: Int, tgt: Int, mode: Int, channels: Int): ResamplerDescription? =
        NativeResamplerBridge.describe(src, tgt, mode, channels)

    // The per-stage as-built-taps design: the count written, or the NEGATED required length when [out] is short.
    override fun stageTaps(src: Int, tgt: Int, mode: Int, stageIndex: Int, out: FloatArray): Int =
        NativeResamplerBridge.nativeDesignTaps(src, tgt, mode, stageIndex, out)
}

/**
 * Build one chart's data from the BUILT stages: describe the conversion, design each stage's as-built taps (handle-less:
 * no engine is created), compute the composite response. Null when any step is unavailable
 * (no native layer, a refused pair, a stage whose taps are not exported) - the chart then draws nothing rather than
 * something untrue. Heavy (the response is O(total taps x [CHART_POINTS])): call it off the main thread, once per key.
 */
internal fun buildResamplerChartData(
    key: ResamplerChartKey,
    native: ResamplerChartNative = BridgeResamplerChartNative,
): ResamplerChartData? {
    if (key.sourceRateHz <= 0 || key.targetRateHz <= 0 || key.sourceRateHz == key.targetRateHz) return null
    val description = native.describe(key.sourceRateHz, key.targetRateHz, key.mode.nativeValue, key.channels) ?: return null
    if (description.status != 0 || description.stages.isEmpty()) return null
    run {
        val stages = ArrayList<ChartStage>(description.stages.size)
        for ((index, stage) in description.stages.withIndex()) {
            val taps = FloatArray(stage.taps)
            if (native.stageTaps(key.sourceRateHz, key.targetRateHz, key.mode.nativeValue, index, taps) != stage.taps) return null
            stages += ChartStage(taps, stageFilterRateHz(stage.kind, stage.p, stage.rateIn, stage.rateOut))
        }
        val axisMaxHz = maxOf(key.sourceRateHz, key.targetRateHz) / 2.0
        val response = computeCompositeResponseDb(stages, axisMaxHz)
        // The impulse chart plots ONE stage, declared: the sharp FFT stage when there is one (it is the stage that
        // sets the passband edge and the pre-/post-ringing), else the longest stage.
        val plotted = description.stages.indexOfFirst { it.kind == 3 || it.kind == 4 || it.kind == 5 }
            .takeIf { it >= 0 }
            ?: description.stages.indices.maxByOrNull { description.stages[it].taps }
            ?: return null
        val plottedStage = description.stages[plotted]
        val label = when (plottedStage.kind) {
            0 -> "Halfband up stage"
            1 -> "Halfband down stage"
            2 -> "Polyphase stage"
            else -> "FFT lowpass stage"
        }
        return ResamplerChartData(
            coefficients = stages[plotted].taps,
            coefficientsRateHz = stages[plotted].filterRateHz.toInt(),
            coefficientsLabel = label,
            frequencyResponseDb = response,
            axisMaxHz = axisMaxHz.toFloat(),
        )
    }
}

/** What the frequency chart plots, plainly: the conversion, the reference, the floor. Null when there is no conversion. */
fun resamplerChartCaption(sourceRateHz: Int?, targetRateHz: Int?): String? {
    if (sourceRateHz == null || targetRateHz == null || sourceRateHz == targetRateHz) return null
    return "Built stages at ${formatChartHz(sourceRateHz.toDouble())} → ${formatChartHz(targetRateHz.toDouble())} " +
        "· 0 dB is the passband · floor \u2212${kotlin.math.abs(CHART_DB_FLOOR.toInt())} dB · dashed: source and output Nyquist"
}
