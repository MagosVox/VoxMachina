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

/**
 * Parser for AutoEQ / ParametricEQ parametric text format.
 *
 * Expected format (Oratory1990 / AutoEQ output):
 * ```
 * Preamp: -3.5 dB
 * Filter 1: ON PK Fc 43 Hz Gain 3.5 dB Q 1.42
 * Filter 2: ON LS Fc 93 Hz Gain 2.5 dB Q 0.70
 * Filter 3: OFF PK Fc 200 Hz Gain -1.0 dB Q 2.00
 * ```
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
 *
 * **REW compatibility:** The `\s+` whitespace tolerance in [FILTER_REGEX] makes this parser
 * accept REW (Room EQ Wizard) "Save filter settings as text" exports without modification,
 * including the multi-line `Filter Settings file` / `Room EQ V5.20…` / `Equaliser:` header.
 * REW `None` placeholder rows fail the row pattern and are then silenced by name (type token
 * `None`), not by chance.
 *
 * **Rows without Gain or Q :** the `Gain X dB` and `Q X` clauses are
 * optional in the row capture, following Equalizer APO's reference reading of REW's text format
 * (`Configuration reference`, section "Filter"; `BiQuadFilterFactory.cpp`). A clause counts as
 * absent only when nothing but blanks or a `#` comment follows the last token read; any other
 * leftover text means the row is not read, and it is warned. A row carrying both clauses may
 * have other trailing text, but not a remainder beginning with `,`, `.` or a digit (a decimal
 * comma or split number such as `Q 1,5`): that row is not read either. A value written is used
 * as written; a default is never put in its place.
 * - `HP`/`HPQ`/`LP`/`LPQ`: missing Gain reads as 0; missing Q reads as 1/√2.
 * - `LS`/`LSC`/`HS`/`HSC`: Gain is required; missing Q reads as the shelf of slope
 *   [REW_SHELF_SLOPE], converted exactly to the Engine's Q.
 * - `PK`: Gain and Q are both required.
 *
 * A row that begins `Filter N: ON` yet is not read gets exactly one warning: the "Not read" line,
 * or, where the row's shape read, the specific one (unsupported type, invalid frequency, no Gain,
 * no Q, bad Q). `None` rows and OFF rows stay silent. When no band is read but a warning was
 * produced, [parse] returns an empty band list with those warnings; it returns null only when
 * nothing was read and nothing was warned. See `RewCompatibilityTest`.
 */
object AutoEqParser {

    data class ParseResult(
        val bands: List<BiquadBand>,
        val preampDb: Float,
        val warnings: List<String>,
    )

    private val PREAMP_REGEX = Regex(
        """Preamp:\s*(-?\d+(?:\.\d+)?)\s*dB""", RegexOption.IGNORE_CASE
    )

    // Groups: 1 ON/OFF, 2 type token, 3 Fc, 4 Gain (optional clause), 5 Q (optional clause).
    // The tail test for an absent clause is made in parse() on the text after the match.
    private val FILTER_REGEX = Regex(
        """Filter\s+\d+:\s*(ON|OFF)\s+(\w+)\s+Fc\s+(\d+(?:\.\d+)?)\s*Hz(?:\s+Gain\s+(-?\d+(?:\.\d+)?)\s*dB)?(?:\s+Q\s+(\d+(?:\.\d+)?))?""",
        RegexOption.IGNORE_CASE,
    )

    /** An enabled numbered filter row: group 1 is its type token, if any. */
    private val ON_ROW_REGEX = Regex(
        """^Filter\s+\d+:\s*ON\b(?:\s+(\w+))?""", RegexOption.IGNORE_CASE
    )

    /**
     * REW's default shelf slope, as Equalizer APO's `BiQuadFilterFactory.cpp` applies it to a
     * `LS`/`HS` row with no Q ("found out by experimentation with RoomEQWizard").
     */
    private const val REW_SHELF_SLOPE = 0.9

    /** Second-order Butterworth Q, 1/sqrt(2): the default for a cut row written without Q. */
    private const val CUT_DEFAULT_Q = 0.70710677f

    private val TYPE_MAP = mapOf(
        "PK" to FilterType.PEAK,
        "LSC" to FilterType.LOW_SHELF,
        "LS" to FilterType.LOW_SHELF,
        "HSC" to FilterType.HIGH_SHELF,
        "HS" to FilterType.HIGH_SHELF,
        "HP" to FilterType.HIGH_PASS,
        "HPQ" to FilterType.HIGH_PASS,
        "LP" to FilterType.LOW_PASS,
        "LPQ" to FilterType.LOW_PASS,
    )

    /** The token [serialize] writes for each type; [TYPE_MAP] reads every one of them back. */
    private val TYPE_TOKEN = mapOf(
        FilterType.PEAK to "PK",
        FilterType.LOW_SHELF to "LSC",
        FilterType.HIGH_SHELF to "HSC",
        FilterType.HIGH_PASS to "HP",
        FilterType.LOW_PASS to "LP",
    )

    /** Q of the shelf with slope [REW_SHELF_SLOPE] at [gainDb] (RBJ cookbook relation). */
    private fun defaultShelfQ(gainDb: Float): Float {
        val a = Math.pow(10.0, gainDb / 40.0)
        return (1.0 / Math.sqrt((a + 1.0 / a) * (1.0 / REW_SHELF_SLOPE - 1.0) + 2.0)).toFloat()
    }

    private const val UNREAD_LINE_CAP = 80

    /**
     * The warning for an enabled `Filter N: ON ...` row that was not read, or null for a `None`
     * placeholder row (silent) or a line that is no such row. The line is cut to
     * [UNREAD_LINE_CAP] characters, with an ellipsis when longer.
     */
    private fun unreadRowWarning(trimmed: String): String? {
        val m = ON_ROW_REGEX.find(trimmed) ?: return null
        if (m.groupValues[1].equals("None", ignoreCase = true)) return null
        val shown = if (trimmed.length > UNREAD_LINE_CAP) trimmed.take(UNREAD_LINE_CAP) + "…" else trimmed
        return "Not read: $shown (skipped)"
    }

    /**
     * Parse AutoEQ parametric text.
     *
     * @param text Full file contents.
     * @return Parsed result with bands, preamp, and any warnings. Returns null only when no band
     *         was read AND nothing was warned; when no band was read but warnings exist, the
     *         result carries an empty band list and those warnings.
     */
    fun parse(text: String): ParseResult? {
        var preampDb = 0f
        val bands = mutableListOf<BiquadBand>()
        val warnings = mutableListOf<String>()

        for (line in text.lines()) {
            val trimmed = line.trim()
            if (trimmed.isEmpty() || trimmed.startsWith("#")) continue

            // Try preamp
            PREAMP_REGEX.find(trimmed)?.let { match ->
                preampDb = match.groupValues[1].toFloat()
                return@let
            }

            // Try filter
            val filterMatch = FILTER_REGEX.find(trimmed)
            if (filterMatch == null) {
                unreadRowWarning(trimmed)?.let { warnings.add(it) }
                continue
            }
            filterMatch.let { match ->
                val enabled = match.groupValues[1].equals("ON", ignoreCase = true)
                if (!enabled) return@let  // Skip OFF rows; do not consume band budget

                val typeStr = match.groupValues[2].uppercase()
                val freq = match.groupValues[3].toFloat()
                val gainText = match.groups[4]?.value
                val qText = match.groups[5]?.value

                val rest = trimmed.substring(match.range.last + 1)
                val tailUnreadable = if (gainText == null || qText == null) {
                    // A clause counts as absent only if nothing but blanks or a comment follows.
                    rest.isNotBlank() && !rest.trim().startsWith("#")
                } else {
                    // Complete row: other trailing text is tolerated, but a number cut short
                    // (decimal comma, split number) is not read.
                    rest.isNotEmpty() && (rest[0] == ',' || rest[0] == '.' || rest[0].isDigit())
                }
                if (tailUnreadable) {
                    unreadRowWarning(trimmed)?.let { warnings.add(it) }
                    return@let
                }

                val type = TYPE_MAP[typeStr]
                if (type == null) {
                    warnings.add("Unsupported filter type: $typeStr (skipped)")
                    return@let
                }

                if (freq <= 0f || !freq.isFinite() || freq >= 100_000f) {
                    warnings.add("Skipped band: invalid frequency ${freq}Hz")
                    return@let
                }

                val isCut = type.ignoresGain

                if (gainText == null && !isCut) {
                    warnings.add("Skipped band: $typeStr at ${freq}Hz has no Gain")
                    return@let
                }
                if (qText == null && type == FilterType.PEAK) {
                    warnings.add("Skipped band: $typeStr at ${freq}Hz has no Q")
                    return@let
                }

                val gain = gainText?.toFloat() ?: 0f
                if (!gain.isFinite()) {
                    warnings.add("Skipped band: non-finite gain at ${freq}Hz")
                    return@let
                }

                val q = qText?.toFloat() ?: if (isCut) CUT_DEFAULT_Q else defaultShelfQ(gain)
                if (q <= 0f || !q.isFinite()) {
                    warnings.add("Skipped band: non-positive or non-finite Q at ${freq}Hz")
                    return@let
                }

                bands.add(
                    BiquadBand(
                        frequency = freq,
                        gainDb = gain,
                        q = q,
                        type = type,
                        enabled = true,
                    )
                )
            }
        }

        if (bands.isEmpty() && warnings.isEmpty()) return null

        if (bands.size > 31) {
            warnings.add("Band count ${bands.size} exceeds maximum 31 — truncated")
        }

        return ParseResult(
            bands = bands.take(31),
            preampDb = preampDb,
            warnings = warnings,
        )
    }

    // All numeric formatting uses Locale.ROOT to guarantee '.' decimal separator,
    // regardless of device locale. A bare String.format on a German-locale device
    // emits "-3,500" which fails PREAMP_REGEX silently. This is load-bearing.
    // Precision is chosen so a 1e-3 tolerance is arithmetically
    // achievable: dB/Q at "%.3f" (max rounding error 5e-4), Hz at "%.1f"
    // (max rounding error 5e-2). EqFormatUtils.* are deliberately NOT reused;
    // they call bare String.format and are tuned for UI display, not round-trip.

    private fun fmtDb(v: Float): String = String.format(Locale.ROOT, "%.3f", v)
    private fun fmtFreq(v: Float): String = String.format(Locale.ROOT, "%.1f", v)
    private fun fmtQ(v: Float): String = String.format(Locale.ROOT, "%.3f", v)

    /**
     * Serialize a band list + preamp to ParametricEQ.txt body.
     *
     * Each band's type is written by [TYPE_TOKEN]: `PK`, `LSC`, `HSC`, `HP`, `LP`. Gain and Q
     * are written for every type, so [parse] returns type, frequency, gain and Q for all five
     * within 1e-3 dB/Q and 5e-2 Hz tolerance.
     * All bands are written `ON`, a disabled band included (pre-existing).
     */
    fun serialize(bands: List<BiquadBand>, preampDb: Float): String = buildString {
        append("Preamp: ").append(fmtDb(preampDb)).append(" dB\n")
        bands.forEachIndexed { i, b ->
            append("Filter ").append(i + 1).append(": ON ").append(TYPE_TOKEN.getValue(b.type))
                .append(" Fc ")
                .append(fmtFreq(b.frequency)).append(" Hz Gain ")
                .append(fmtDb(b.gainDb)).append(" dB Q ")
                .append(fmtQ(b.q)).append('\n')
        }
    }
}
