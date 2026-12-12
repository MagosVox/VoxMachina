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

import com.voxmachinaaudio.player.engine.dsp.BiquadBand
import com.voxmachinaaudio.player.engine.dsp.EqMode
import com.voxmachinaaudio.player.engine.dsp.FilterType
import com.voxmachinaaudio.player.persistence.EqPresetStore
import com.voxmachinaaudio.player.ui.util.formatDb
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sqrt

internal enum class EqFileFormat { PARAMETRIC, GRAPHIC, UNKNOWN }

/**
 * Parsed import result held in state while awaiting user confirmation or immediate apply.
 *
 * [targetBandCount] always equals [bands].size so the EqScreen regeneration guard
 * (`bands.size != bandCount`) never fires on apply. Enforced structurally via init block.
 */
internal data class PendingImport(
    val bands: List<BiquadBand>,
    val preampDb: Float,
    val warnings: List<String>,
    val targetMode: EqMode,
    val targetBandCount: Int,
) {
    init {
        require(targetBandCount == bands.size) {
            "targetBandCount $targetBandCount != bands.size ${bands.size}"
        }
    }
}

/**
 * Detect EQ file format — filename-first, content-sniff fallback.
 *
 * Filename conventions: "ParametricEQ" in name → PARAMETRIC, "GraphicEQ" → GRAPHIC.
 * Content sniff: iterates lines top-to-bottom, skipping blank/comment lines.
 * **First-match-wins** — the first non-blank non-comment line that matches a known
 * pattern determines the format; subsequent lines are not examined. A line starting
 * with "GraphicEQ:" → GRAPHIC; a line matching "Filter N:" → PARAMETRIC.
 */
internal fun detectEqFormat(filename: String?, content: String): EqFileFormat {
    val lname = filename?.lowercase()
    if (lname != null) {
        when {
            lname.contains("parametriceq") -> return EqFileFormat.PARAMETRIC
            lname.contains("graphiceq") -> return EqFileFormat.GRAPHIC
        }
    }
    // First-match-wins: first recognised non-blank non-comment line determines format.
    for (line in content.lines()) {
        val t = line.trim()
        if (t.isBlank() || t.startsWith("#")) continue
        if (t.startsWith("GraphicEQ:", ignoreCase = true)) return EqFileFormat.GRAPHIC
        if (t.matches(Regex("""Filter\s+\d+:.*""", RegexOption.IGNORE_CASE))) return EqFileFormat.PARAMETRIC
    }
    return EqFileFormat.UNKNOWN
}

internal fun generateBands(count: Int, mode: EqMode): List<BiquadBand> {
    if (mode == EqMode.GRAPHIC) {
        val isoFreqs: FloatArray? = when (count) {
            7 -> floatArrayOf(63f, 125f, 250f, 500f, 1000f, 4000f, 8000f)
            31 -> floatArrayOf(
                20f, 25f, 31.5f, 40f, 50f, 63f, 80f, 100f, 125f, 160f, 200f, 250f,
                315f, 400f, 500f, 630f, 800f, 1000f, 1250f, 1600f, 2000f, 2500f, 3150f,
                4000f, 5000f, 6300f, 8000f, 10000f, 12500f, 16000f, 20000f,
            )
            else -> null
        }
        if (isoFreqs != null) {
            val q = when (count) { 7 -> 1.41f; else -> 4.32f }
            return isoFreqs.map { freq ->
                BiquadBand(frequency = freq, gainDb = 0f, q = q, type = FilterType.PEAK, enabled = true)
            }
        }
    }

    val minFreq = 20f
    val maxFreq = 20000f
    val logMin = log10(minFreq)
    val logMax = log10(maxFreq)

    return List(count) { i ->
        val frac = i.toFloat() / (count - 1).coerceAtLeast(1)
        val freq = 10f.pow(logMin + frac * (logMax - logMin))
        // Q for graphic: constant-bandwidth based on spacing
        val bandwidth = (logMax - logMin) / count
        val q = if (mode == EqMode.GRAPHIC) {
            val bw = 10f.pow(bandwidth)
            (sqrt(bw) / (bw - 1)).coerceIn(0.1f, 20f)
        } else {
            1.41f // Default Butterworth Q for parametric
        }
        BiquadBand(
            frequency = freq,
            gainDb = 0f,
            q = q,
            type = FilterType.PEAK,
            enabled = true,
        )
    }
}

/**
 * Targeted single-band Parametric removal.
 * Unlike [generateBands]-driven band-COUNT changes (which regenerate every
 * band to flat behind an isDirty "Replace?" confirm), this is pure list
 * surgery: [bands] minus [index], every other band's edits untouched, no
 * confirmation. Backs the desk-foot "Remove Band" affordance for PARAMETRIC
 * mode (landscape matches portrait, which has no per-card delete icon).
 * Out-of-range [index] is a no-op (defensive; callers are expected to pass
 * a valid index/keep the 1-band floor themselves).
 */
internal fun removeParametricBandAt(bands: List<BiquadBand>, index: Int): List<BiquadBand> {
    if (index !in bands.indices) return bands
    return bands.filterIndexed { i, _ -> i != index }
}

/**
 * Append one neutral Parametric band,
 * preserving every existing band's edits. Backs the desk-foot "Add Band"
 * affordance for PARAMETRIC mode (incremental, not a regenerate-to-flat).
 *
 * Defaults chosen to match [generateBands]'s own parametric band shape
 * exactly (gain 0 dB / Q 1.41 Butterworth / PEAK / enabled) so the new band
 * is indistinguishable from a freshly-generated one until the user edits
 * it.
 *
 * Frequency — gap-fill placement, not a fixed anchor: a fixed anchor would
 * stack every appended band on the exact same position, so their marker
 * dots and Hz labels would overlap invisibly and the curve would look
 * unchanged. Instead, the
 * new band is placed at the geometric midpoint of the largest LOG-frequency
 * gap among the existing bands' frequencies (each coerced into the 20 Hz–20
 * kHz audible range before comparison), so it always lands in open
 * spectrum — matching Graphic mode's spread-out feel. Empty [bands] is the
 * one exception: it still defaults to 1000 Hz, the conventional "start
 * here" PEQ anchor, since there is no gap to fill.
 *
 * Ceiling-enforced: a no-op once [bands] is already at the engine's band
 * ceiling (31 — `EqProcessor.MAX_BANDS`, native-array-sized). The desk-foot
 * "Add Band" button's own enablement is the primary gate; this is the
 * belt-and-braces floor at the helper itself, so no caller can bypass the
 * ceiling.
 *
 * `EqProcessor.MAX_BANDS` is `private`, so the ceiling is the literal `31` —
 * the same convention as this helper's caller (`EqScreen.kt`'s
 * `(1..31).toList()` for the Parametric `activeCounts` range). Re-anchor to
 * the engine constant directly if it becomes accessible.
 */
internal fun appendNeutralParametricBand(bands: List<BiquadBand>): List<BiquadBand> {
    if (bands.size >= 31) return bands
    val newFrequency = if (bands.isEmpty()) {
        1000f
    } else {
        val minFreq = 20f
        val maxFreq = 20000f
        val logMin = log10(minFreq)
        val logMax = log10(maxFreq)
        val sortedLogFreqs = bands
            .map { log10(it.frequency.coerceIn(minFreq, maxFreq)) }
            .sorted()
        val boundaries = listOf(logMin) + sortedLogFreqs + listOf(logMax)
        var bestGapStart = boundaries[0]
        var bestGapEnd = boundaries[1]
        var bestGapSize = bestGapEnd - bestGapStart
        for (i in 0 until boundaries.size - 1) {
            val a = boundaries[i]
            val b = boundaries[i + 1]
            val gap = b - a
            if (gap > bestGapSize) {
                bestGapSize = gap
                bestGapStart = a
                bestGapEnd = b
            }
        }
        val midLog = (bestGapStart + bestGapEnd) / 2f
        10f.pow(midLog).roundToInt().toFloat().coerceIn(minFreq, maxFreq)
    }
    return bands + BiquadBand(frequency = newFrequency, gainDb = 0f, q = 1.41f, type = FilterType.PEAK, enabled = true)
}

/**
 * Canonical dirty predicate — single contract shared by count-change confirmation
 * and import-overwrite confirmation.
 *
 * Returns true iff:
 *   (a) current bands differ from freshly generated defaults for [count] and [mode], AND
 *   (b) current bands do not match any saved preset for [mode].
 */
internal fun isDirty(
    mode: EqMode,
    bands: List<BiquadBand>,
    count: Int,
    presets: List<EqPresetStore.EqPreset>,
): Boolean {
    if (bands == generateBands(count, mode)) return false
    return presets.none { preset -> preset.mode == mode && preset.bands == bands }
}

internal fun formatFrequency(hz: Float): String = when {
    hz >= 10000 -> "${String.format("%.1f", hz / 1000)}k"
    hz >= 1000 -> "${String.format("%.1f", hz / 1000)}k"
    hz >= 100 -> "${hz.toInt()} Hz"
    else -> "${String.format("%.0f", hz)} Hz"
}

internal fun formatGain(db: Float): String {
    val unsigned = formatDb(db)
    // A value that rounds to zero stays plain 0.0, with neither sign.
    return if (db > 0 && unsigned != "0.0") "+$unsigned" else unsigned
}

/**
 * Format a frequency value for the inline Hz text field.
 * Integer frequencies display without decimal (e.g. "1000"); non-integer show one decimal.
 */
internal fun formatFreqInput(hz: Float): String =
    if (hz == hz.toInt().toFloat()) hz.toInt().toString() else String.format("%.1f", hz)
