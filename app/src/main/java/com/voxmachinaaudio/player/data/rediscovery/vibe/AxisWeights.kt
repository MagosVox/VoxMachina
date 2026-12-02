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
 * Per-vibe axis weight declarations for [VibeScoring.matchAgainstSong] and
 * [VibeScoring.matchAgainstChunk].
 *
 * Weights do NOT need to sum to 1.0 — the scoring algorithm normalises within the set
 * of PRESENT dimensions at match time (rescaledWeights[d] = axisWeights[d] / totalWeight
 * for d in P). Absent dimensions contribute to the confidence multiplier penalty.
 *
 * Default values (0.5 / 0.3 / 0.2) represent the baseline weighting.
 * Individual vibes may override any axis. A weight of 0.0 excludes the axis from scoring
 * entirely (the dimension is neither present in W nor counted in the confidence denominator).
 *
 * @param genre Weight for the genre dimension.
 * @param bpm Weight for the BPM dimension.
 * @param key Weight for the initial-key dimension.
 */
public data class AxisWeights(
    val genre: Double = 0.5,
    val bpm: Double = 0.3,
    val key: Double = 0.2,
) {
    init {
        require(genre >= 0.0) { "genre weight must be >= 0.0" }
        require(bpm >= 0.0) { "bpm weight must be >= 0.0" }
        require(key >= 0.0) { "key weight must be >= 0.0" }
        require(genre + bpm + key > 0.0) { "at least one axis weight must be > 0.0" }
    }

    /**
     * The weighted dimensions W (dims with nonzero weight).
     *
     * A dimension with weight 0.0 is excluded from W; it neither contributes to
     * the base score nor to the confidence denominator.
     */
    public val weightedDimensions: Set<VibeDimension>
        get() = buildSet {
            if (genre > 0.0) add(VibeDimension.GENRE)
            if (bpm > 0.0) add(VibeDimension.BPM)
            if (key > 0.0) add(VibeDimension.KEY)
        }

    /** Sum of weights for a given set of dimensions — used by the confidence multiplier. */
    public fun totalWeightFor(dims: Set<VibeDimension>): Double =
        dims.sumOf { weightFor(it) }

    public fun weightFor(dim: VibeDimension): Double = when (dim) {
        VibeDimension.GENRE -> genre
        VibeDimension.BPM -> bpm
        VibeDimension.KEY -> key
    }
}

/**
 * Scoring dimension identifiers for the three vibe axes.
 *
 * Used as keys when building the P (present-dims) and W (weighted-dims) sets
 * in [VibeScoring].
 */
public enum class VibeDimension { GENRE, BPM, KEY }
