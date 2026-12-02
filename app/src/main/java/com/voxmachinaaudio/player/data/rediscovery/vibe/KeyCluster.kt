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

package com.voxmachinaaudio.player.data.rediscovery.vibe

/**
 * Camelot-adjacent key cluster groupings for the key dimension of [VibeScoring].
 *
 * The Camelot Wheel organises musical keys so that harmonically compatible keys are
 * numerically adjacent. This sealed class groups those keys into coarser clusters that
 * vibes can target without specifying every individual Camelot position.
 *
 * Scoring semantics (dimensionMatch[key]):
 *  - 1.0 if song.initialKey falls inside vibe.keyCluster
 *  - 0.5 if song.initialKey falls inside a NEIGHBOURING cluster
 *  - 0.0 otherwise
 *
 * Neighbouring clusters are defined as those sharing at least one Camelot position
 * with an adjacent-number cluster (±1 on the Camelot wheel, same mode side).
 *
 * Raw key strings from tags (e.g. "Am", "F#", "3A", "9B") are normalised via
 * [KeyCluster.ofTagString] before cluster membership is tested.
 *
 * @property camelotPositions Set of Camelot positions (e.g. "1A", "2B") included in
 *   this cluster. Both the A (minor) and B (major) positions for each number may appear.
 */
public sealed class KeyCluster(public val camelotPositions: Set<String>) {


    /** Keys: Am, Em, Bm, F#m (Camelot 8A, 9A, 10A, 11A) — dark, introspective, minor. */
    public object DarkMinor : KeyCluster(setOf("8A", "9A", "10A", "11A"))

    /** Keys: Dm, Gm, Cm, Fm (Camelot 7A, 6A, 5A, 4A) — melancholic, brooding. */
    public object MelancholicMinor : KeyCluster(setOf("4A", "5A", "6A", "7A"))

    /** Keys: Bbm, Ebm, Abm (Camelot 3A, 2A, 1A) — deep, dense, modal. */
    public object DenseMinor : KeyCluster(setOf("1A", "2A", "3A"))


    /** Keys: C, G, D, A (Camelot 8B, 9B, 10B, 11B) — bright, open, energetic major. */
    public object BrightMajor : KeyCluster(setOf("8B", "9B", "10B", "11B"))

    /** Keys: E, B, F#, Db (Camelot 12B, 1B, 2B, 3B) — euphoric, expansive major. */
    public object ExpansiveMajor : KeyCluster(setOf("12B", "1B", "2B", "3B"))

    /** Keys: Ab, Eb, Bb, F (Camelot 4B, 5B, 6B, 7B) — warm, round, full major. */
    public object WarmMajor : KeyCluster(setOf("4B", "5B", "6B", "7B"))


    /**
     * Modal cluster — keys common to jazz/modal contexts spanning minor and relative major
     * (Camelot 10A/10B through 12A/12B): Bm/D, F#m/A, C#m/E.
     */
    public object ModalJazz : KeyCluster(setOf("10A", "10B", "11A", "11B", "12A", "12B"))

    /**
     * Open/folk cluster — major and relative minor keys associated with acoustic/folk tonality
     * (Camelot 8A/8B, 9A/9B, 10A/10B): Am/C, Em/G, Bm/D.
     */
    public object OpenFolk : KeyCluster(setOf("8A", "8B", "9A", "9B", "10A", "10B"))

    companion object {

        /**
         * Map from normalised tag string to Camelot position.
         *
         * Handles the common representations found in music tag fields:
         *  - Standard notation: "Am", "C#m", "F#", "Bb"
         *  - Open Key / Camelot direct: "1A", "8B", "12A"
         *  - Flat/sharp variants: "Db" = "C#", "Eb" = "D#", etc.
         *
         * Returns null if the string cannot be mapped (data absent or unrecognised format).
         */
        @Suppress("CyclomaticComplexMethod")
        public fun toCamelotPosition(tagString: String): String? {
            val s = tagString.trim()
            // Direct Camelot position passthrough (e.g. "8A", "3B", "12A")
            val directPattern = Regex("^(1[012]|[1-9])([AB])" + "$", RegexOption.IGNORE_CASE)
            if (directPattern.matches(s)) return s.uppercase()

            // Map standard key notation to Camelot positions
            return when (s.lowercase()) {
                "abm", "g#m" -> "1A"
                "ebm", "d#m" -> "2A"
                "bbm", "a#m" -> "3A"
                "fm" -> "4A"
                "cm" -> "5A"
                "gm" -> "6A"
                "dm" -> "7A"
                "am" -> "8A"
                "em" -> "9A"
                "bm" -> "10A"
                "f#m", "gbm" -> "11A"
                "c#m", "dbm" -> "12A"
                "ab", "g#" -> "1B"
                "eb", "d#" -> "2B"
                "bb", "a#" -> "3B"
                "f" -> "4B"
                "c" -> "5B"
                "g" -> "6B"
                "d" -> "7B"
                "a" -> "8B"
                "e" -> "9B"
                "b" -> "10B"
                "f#", "gb" -> "11B"
                "c#", "db" -> "12B"
                else -> null
            }
        }

        /**
         * Returns the KeyClusters that are neighbours of the given cluster on the Camelot wheel.
         *
         * Neighbours are clusters that share Camelot positions adjacent (±1 wheel step,
         * same mode, or the relative-mode counterpart at the same number).
         * Used by [VibeScoring] to award 0.5 score for near-cluster key matches.
         */
        public fun neighboursOf(cluster: KeyCluster): Set<KeyCluster> = when (cluster) {
            DarkMinor -> setOf(MelancholicMinor, BrightMajor, ModalJazz, OpenFolk)
            MelancholicMinor -> setOf(DarkMinor, DenseMinor, WarmMajor)
            DenseMinor -> setOf(MelancholicMinor, WarmMajor)
            BrightMajor -> setOf(ExpansiveMajor, WarmMajor, DarkMinor, OpenFolk)
            ExpansiveMajor -> setOf(BrightMajor, WarmMajor, ModalJazz)
            WarmMajor -> setOf(BrightMajor, ExpansiveMajor, MelancholicMinor, DenseMinor)
            ModalJazz -> setOf(DarkMinor, BrightMajor, ExpansiveMajor, OpenFolk)
            OpenFolk -> setOf(DarkMinor, BrightMajor, ModalJazz)
        }

        /** All known cluster instances, used for exhaustive membership testing. */
        public val all: List<KeyCluster> = listOf(
            DarkMinor, MelancholicMinor, DenseMinor,
            BrightMajor, ExpansiveMajor, WarmMajor,
            ModalJazz, OpenFolk,
        )
    }
}
