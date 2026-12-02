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

package com.voxmachinaaudio.player.audio.diagnostics

/**
 * Immutable snapshot of ReplayGain tags probed from the source container.
 *
 * Fields are nullable — a null field means the tag was absent or unparseable.
 * All four fields null is impossible to construct externally; [ReplayGainTagParser.fromNativeFloats]
 * returns null when all four native floats are NaN, so no all-null instance escapes the bridge.
 *
 * Gain values are in dB relative to the classic ReplayGain reference (-18 LUFS).
 * Peak values are linear (0.0–1.0 nominal, may exceed 1.0 on poorly tagged files).
 *
 * Used by the scalar computation.
 */
data class ReplayGainTags(
    /** Track gain in dB. Null if tag absent or malformed. */
    val trackGainDb: Float?,
    /** Album gain in dB. Null if tag absent or malformed. */
    val albumGainDb: Float?,
    /** Track peak (linear). Null if tag absent or malformed. */
    val trackPeakLinear: Float?,
    /** Album peak (linear). Null if tag absent or malformed. */
    val albumPeakLinear: Float?,
)

/**
 * Parser for raw RG tag strings and NaN-sentinel-to-null conversion at the JNI bridge boundary.
 *
 * Internal — callers use [ReplayGainTags] directly. Parser lives here to keep it
 * testable without instantiating a bridge.
 */
internal object ReplayGainTagParser {

    /**
     * Parse a gain dB string such as `"-4.20 dB"`, `"−4.20 dB"` (U+2212), `"+1.5 dB"`, `"4.2"`.
     *
     * Steps:
     * 1. Return null on null input.
     * 2. Normalise U+2212 MATHEMATICAL MINUS to U+002D HYPHEN-MINUS.
     * 3. Strip trailing " dB" (case-insensitive).
     * 4. Trim whitespace.
     * 5. Parse with [toFloatOrNull]. Return null on failure.
     */
    fun parseGainDb(raw: String?): Float? {
        raw ?: return null
        val normalised = raw
            .replace('\u2212', '-')                           // U+2212 → U+002D
            .replace(Regex("""\s*dB\s*$""", RegexOption.IGNORE_CASE), "")
            .trim()
        return normalised.toFloatOrNull()
    }

    /**
     * Parse a peak linear value such as `"0.987654"` or `"0.987654 dB"` (defensive — non-conforming taggers).
     *
     * Steps:
     * 1. Return null on null input.
     * 2. Defensively strip trailing " dB" (case-insensitive, some taggers emit this).
     * 3. Trim whitespace.
     * 4. Parse with [toFloatOrNull]. Return null on failure.
     *
     * Note: U+2212 normalisation is NOT applied — peak values are never negative and
     * real-world taggers do not emit U+2212 for peak fields.
     */
    fun parsePeakLinear(raw: String?): Float? {
        raw ?: return null
        val stripped = raw
            .replace(Regex("""\s*dB\s*$""", RegexOption.IGNORE_CASE), "")
            .trim()
        return stripped.toFloatOrNull()
    }

    /**
     * Convert four NaN-sentinel floats from the JNI bridge into a [ReplayGainTags] or null.
     *
     * NaN sentinel contract: both bridges pass [Float.NaN] when a tag is absent or
     * unparseable. 0.0f is a valid gain value (silence = reference) and must never
     * be used as a null sentinel.
     *
     * Returns null if **all four** values are NaN — no tags present at all.
     * Returns a [ReplayGainTags] with individual nulls for each NaN field otherwise.
     */
    fun fromNativeFloats(
        trackGain: Float,
        albumGain: Float,
        trackPeak: Float,
        albumPeak: Float,
    ): ReplayGainTags? {
        val tg = if (trackGain.isNaN()) null else trackGain
        val ag = if (albumGain.isNaN()) null else albumGain
        val tp = if (trackPeak.isNaN()) null else trackPeak
        val ap = if (albumPeak.isNaN()) null else albumPeak

        // All NaN → no tags present → null
        if (tg == null && ag == null && tp == null && ap == null) return null

        return ReplayGainTags(
            trackGainDb = tg,
            albumGainDb = ag,
            trackPeakLinear = tp,
            albumPeakLinear = ap,
        )
    }
}
