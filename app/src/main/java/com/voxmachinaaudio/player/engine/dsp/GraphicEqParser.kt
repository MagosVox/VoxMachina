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

package com.voxmachinaaudio.player.engine.dsp

import java.util.Locale

// Locale.ROOT-guarded to guarantee '.' decimal separator regardless of device
// locale. Precision: "%.3f" for dB (max rounding error 5e-4, fits a 1e-3
// tolerance with margin), "%.1f" for Hz (max rounding error 5e-2).
private fun fmtDb(v: Float): String = String.format(Locale.ROOT, "%.3f", v)
private fun fmtFreq(v: Float): String = String.format(Locale.ROOT, "%.1f", v)

/**
 * Parser for the GraphicEQ semicolon-delimited format used by AutoEQ graphic profiles.
 *
 * Expected format:
 * ```
 * GraphicEQ: 20 -1.5; 25 -1.0; 31.5 0.5; 40 0.0; ...
 * ```
 *
 * Each frequency-gain pair is separated by semicolons. Frequencies are floats (Hz),
 * gains are floats (dB). Parsed frequencies are validated against the 31 ISO 1/3-octave
 * centre frequencies (IEC 61260); non-ISO frequencies emit a warning but are retained.
 * Q is fixed at 4.32f (IEC 61260 1/3-octave constant-Q).
 *
 * Pure Kotlin, no Android dependencies, JVM-testable.
 *
 * **Unwarrantied posture:** This parser passes imported values through as-written. Out-of-envelope
 * values ARE preserved. Touching a slider re-clamps the band to Vox's manual-edit envelope
 * (±12 dB / 20–20 000 Hz / Q 0.1–10) — that snap is the user's edit, not a parser action.
 *
 * **DSP-layer floor disclosure:** The DSP coefficient layer applies non-configurable numerical
 * floors at coefficient-computation time: frequency to `[1 Hz, Fs/2 − 1]`, Q to `≥ 0.01`.
 * These are crash-protection rails, not policy.
 */
object GraphicEqParser {

    data class ParseResult(
        val bands: List<BiquadBand>,
        val warnings: List<String>,
    )

    /** ISO 1/3-octave centre frequencies per IEC 61260 (31-band). */
    private val ISO_CENTERS = floatArrayOf(
        20f, 25f, 31.5f, 40f, 50f, 63f, 80f, 100f, 125f, 160f, 200f, 250f, 315f, 400f, 500f,
        630f, 800f, 1000f, 1250f, 1600f, 2000f, 2500f, 3150f, 4000f, 5000f, 6300f, 8000f,
        10000f, 12500f, 16000f, 20000f,
    )

    /** IEC 61260 constant-Q value for 1/3-octave graphic bands. */
    private const val GRAPHIC_EQ_Q = 4.32f

    private const val ISO_TOLERANCE = 0.01f  // 1 %

    private val GRAPHIC_EQ_PREFIX = Regex("""^graphiceq:\s*""", RegexOption.IGNORE_CASE)

    private fun isIsoCenter(freq: Float): Boolean {
        return ISO_CENTERS.any { center ->
            val ratio = freq / center
            ratio >= (1f - ISO_TOLERANCE) && ratio <= (1f + ISO_TOLERANCE)
        }
    }

    /**
     * Parse a GraphicEQ profile text.
     *
     * @param text Full file contents or single-line GraphicEQ string.
     * @return Parsed result with bands and any warnings.
     *         Returns null if no `GraphicEQ:` line is found or zero valid pairs are parsed.
     */
    fun parse(text: String): ParseResult? {
        val graphicLine = text.lines()
            .map { it.trim() }
            .firstOrNull { GRAPHIC_EQ_PREFIX.containsMatchIn(it) }
            ?: return null

        // Strip the "GraphicEQ:" prefix to get the raw pairs section
        val pairsSection = GRAPHIC_EQ_PREFIX.find(graphicLine)
            ?.let { graphicLine.substring(it.range.last + 1) }
            ?: return null

        val bands = mutableListOf<BiquadBand>()
        val warnings = mutableListOf<String>()

        for (token in pairsSection.split(";")) {
            val trimmed = token.trim()
            if (trimmed.isEmpty()) continue

            val parts = trimmed.split(Regex("""\s+"""))
            if (parts.size < 2) continue

            val freq = parts[0].toFloatOrNull() ?: continue
            if (freq <= 0f || !freq.isFinite() || freq >= 100_000f) {
                warnings.add("Skipped band: invalid frequency ${freq}Hz")
                continue
            }
            val gain = parts[1].toFloatOrNull() ?: continue
            if (!gain.isFinite()) {
                warnings.add("Skipped band: non-finite gain at ${freq}Hz")
                continue
            }

            if (!isIsoCenter(freq)) {
                warnings.add("Non-ISO frequency: ${freq}Hz")
            }

            bands.add(
                BiquadBand(
                    frequency = freq,
                    gainDb = gain,
                    q = GRAPHIC_EQ_Q,
                    type = FilterType.PEAK,
                    enabled = true,
                )
            )
        }

        if (bands.isEmpty()) return null

        return ParseResult(bands = bands, warnings = warnings)
    }

    /**
     * Serialize a band list to a GraphicEQ.txt body.
     *
     * **Preamp folding.** GraphicEQ has no preamp field by convention; the
     * per-band gains carry the user's preamp value folded in (each emitted gain
     * = `band.gainDb + preampDb`). Round-trip through Vox is lossless in
     * audible curve, lossy in slider state — on reimport, bands carry the
     * folded gains and `preampDb` resets to 0. This matches the AutoEQ
     * ecosystem norm (per Codex entry *On the Folded Preamp*).
     *
     * If the caller wants lossless slider-state round-trip, use the parametric
     * format instead via [AutoEqParser.serialize].
     */
    fun serialize(bands: List<BiquadBand>, preampDb: Float): String = buildString {
        append("GraphicEQ: ")
        bands.forEachIndexed { i, b ->
            if (i > 0) append("; ")
            append(fmtFreq(b.frequency)).append(' ').append(fmtDb(b.gainDb + preampDb))
        }
        append('\n')
    }
}
