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

package com.voxmachinaaudio.player.ui.augury

/**
 * Pure helper for substituting template tokens in subtitle and explanation pool entries.
 *
 * Token set (11):
 *   `{Composer}`, `{Genre}`, `{VibeName}`, `{anchorAlbumCount}` (schema 27),
 *   `{ChunkLabel}`, `{SecondaryVibeName}`, `{TopFateCount}`, `{TopAnchorDensity}`,
 *   `{ComposerPlays30d}`, `{LongestLapseDays}`, `{GenrePlays30d}` (schema 28).
 *
 * **Null-on-unresolved contract:** if a token is present in [text]
 * but the corresponding substitution argument is null, returns null rather than leaving the
 * raw token in the output. Callers filter null entries out of the pool BEFORE selection —
 * a pool entry that would display a literal brace token is silently excluded from the
 * candidate set. If no entries survive filtering, the card hides (honest-absence doctrine).
 *
 * **{anchorAlbumCount} register:**
 * The `{anchorAlbumCount}` token is substituted with the English word for counts 1-20
 * (e.g. 6 → "Six", 10 → "Ten"). Counts above 20 fall back to numeric. This aligns
 * with the literary register of authored anchor variants ("Six albums", "Ten albums")
 * rather than producing a register-clash numeric ("6 albums") via [Int.toString].
 * The anchor density rollup top-10 cap means practical values are 1-10; 1-20 coverage
 * is a safety margin for future changes.
 *
 * **Determinism:** substitution is pure on the snapshot context values.
 * No I/O, no clock reads, no random.
 */
internal object TemplateSubstitution {

    /**
     * Substitute template tokens in [text] with the provided values.
     *
     * Returns the substituted string if all tokens present in [text] have non-null values,
     * or null if any token in [text] maps to a null argument (token cannot be resolved).
     *
     * Token-free strings are returned unchanged (empty pool entries, static strings).
     *
     * `{anchorAlbumCount}` is rendered as an English word for 1-20 (e.g. "Six"), or numeric
     * for values > 20.
     */
    fun substitute(
        text: String,
        composer: String? = null,
        genre: String? = null,
        vibeName: String? = null,
        anchorAlbumCount: Int? = null,
        // Schema-28 tokens.
        chunkLabel: String? = null,
        secondaryVibeName: String? = null,
        topFateCount: Int? = null,
        topAnchorDensity: Int? = null,
        composerPlays30d: Int? = null,
        longestLapseDays: Int? = null,
        genrePlays30d: Int? = null,
    ): String? {
        var result = text
        if ("{Composer}" in result) {
            if (composer == null) return null
            result = result.replace("{Composer}", composer)
        }
        if ("{Genre}" in result) {
            if (genre == null) return null
            result = result.replace("{Genre}", genre)
        }
        if ("{VibeName}" in result) {
            if (vibeName == null) return null
            result = result.replace("{VibeName}", vibeName)
        }
        if ("{anchorAlbumCount}" in result) {
            if (anchorAlbumCount == null) return null
            result = result.replace("{anchorAlbumCount}", englishNumber(anchorAlbumCount))
        }
        if ("{ChunkLabel}" in result) {
            if (chunkLabel == null) return null
            result = result.replace("{ChunkLabel}", chunkLabel)
        }
        if ("{SecondaryVibeName}" in result) {
            if (secondaryVibeName == null) return null
            result = result.replace("{SecondaryVibeName}", secondaryVibeName)
        }
        if ("{TopFateCount}" in result) {
            if (topFateCount == null) return null
            result = result.replace("{TopFateCount}", englishNumber(topFateCount))
        }
        if ("{TopAnchorDensity}" in result) {
            if (topAnchorDensity == null) return null
            result = result.replace("{TopAnchorDensity}", englishNumber(topAnchorDensity))
        }
        if ("{ComposerPlays30d}" in result) {
            if (composerPlays30d == null) return null
            result = result.replace("{ComposerPlays30d}", englishNumber(composerPlays30d))
        }
        if ("{LongestLapseDays}" in result) {
            if (longestLapseDays == null) return null
            // Defensive floor: the lapsed_beloveds predicate already enforces ≥30 days (the predicate
            // floor) upstream; the guard exists so a future predicate relaxation or test fixture cannot
            // emit nonsensical lapse copy ("Silence, measured: 0 days at the top.").
            if (longestLapseDays < LONGEST_LAPSE_DAYS_FLOOR) return null
            // Numeric-only render: lapses ≥30 by predicate floor;
            // "thirty-seven days" reads worse than "37 days" in pool register.
            result = result.replace("{LongestLapseDays}", longestLapseDays.toString())
        }
        if ("{GenrePlays30d}" in result) {
            if (genrePlays30d == null) return null
            // Numeric-only render: genre counts gated at
            // GENRE_ROTATION_MIN_PLAYS = 50; always > 20 so English-word path adds no value.
            result = result.replace("{GenrePlays30d}", genrePlays30d.toString())
        }
        return result
    }

    /**
     * Returns the English word for [n] when 1-20; returns [n].toString() for values above 20.
     *
     * Used for `{anchorAlbumCount}` substitution to match the literary register of authored
     * subtitle pool variants ("Six albums", "Ten albums") rather than producing a register-clash
     * numeric string.
     *
     * Pure; no I/O. Upper boundary 20 is a safety margin — practical anchor density rollup
     * top-10 cap means values are 1-10 in normal operation.
     */
    /**
     * Floor for the `{LongestLapseDays}` token. Mirrors the lapsed_beloveds predicate floor at
     * [com.voxmachinaaudio.player.data.rediscovery.Predicate.DaysSinceLastWholeTrackGte]
     * (= 30). Entries with `longestLapseDays < 30` substitute to null and filter cleanly.
     */
    private const val LONGEST_LAPSE_DAYS_FLOOR: Int = 30

    private fun englishNumber(n: Int): String = when (n) {
        1 -> "One"; 2 -> "Two"; 3 -> "Three"; 4 -> "Four"; 5 -> "Five"
        6 -> "Six"; 7 -> "Seven"; 8 -> "Eight"; 9 -> "Nine"; 10 -> "Ten"
        11 -> "Eleven"; 12 -> "Twelve"; 13 -> "Thirteen"; 14 -> "Fourteen"; 15 -> "Fifteen"
        16 -> "Sixteen"; 17 -> "Seventeen"; 18 -> "Eighteen"; 19 -> "Nineteen"; 20 -> "Twenty"
        else -> n.toString()
    }
}
