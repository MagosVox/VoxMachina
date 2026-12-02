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

import com.voxmachinaaudio.player.data.rediscovery.Chunk

/**
 * Aggregate signature for one time-of-day chunk, carrying the per-chunk-aggregated
 * histograms the vibe matcher needs.
 *
 * Scoring consumers ([VibeScoring.matchAgainstChunk], [VibeMatcher]) operate on this
 * aggregate rather than on individual songs, enabling a single O(vibes) pass per chunk
 * rather than per-song evaluation.
 *
 * All fields are nullable — an empty or incomplete chunk yields nulls, which the
 * confidence multiplier in [VibeScoring] handles via minDimensionFloor rejection.
 *
 * @param chunk Which time-of-day chunk this signature represents.
 * @param topGenres Ordered list of (genre string, track count) pairs, highest count first.
 *   Verbatim publisher strings. Null if no genre data available.
 * @param bpmCentroid Weighted centroid of the BPM distribution across tracks in this chunk
 *   (mean BPM weighted by play count). Null if no BPM data available.
 * @param bpmSpread Standard deviation of the BPM distribution. Null if insufficient data.
 * @param keyCounts Map from Camelot position string (e.g. "8A", "9B") to track count for
 *   tracks played in this chunk that have key data. Null if no key data available.
 * @param totalTrackCount Total number of tracks (whole_track events) observed in this chunk
 *   across the measurement window. Used to assess signature confidence.
 */
public data class VibeChunkSignature(
    val chunk: Chunk,
    val topGenres: List<GenreCount>? = null,
    val bpmCentroid: Double? = null,
    val bpmSpread: Double? = null,
    val keyCounts: Map<String, Int>? = null,
    val totalTrackCount: Int = 0,
) {
    /**
     * Returns the top genre string by count, or null if no genre data is present.
     * Publisher-verbatim.
     */
    public val dominantGenre: String?
        get() = topGenres?.maxByOrNull { it.count }?.genre

    /**
     * Returns the count for a specific genre string (verbatim match).
     * Used by the genre dimension match function in [VibeScoring].
     */
    public fun countForGenre(genre: String): Int =
        topGenres?.firstOrNull { it.genre == genre }?.count ?: 0

    /**
     * Returns the fraction of tracks in this chunk whose genre matches the given string
     * (verbatim). Range [0.0, 1.0]. Returns 0.0 if no genre data or zero total tracks.
     */
    public fun genreFraction(genre: String): Double {
        if (totalTrackCount == 0) return 0.0
        return countForGenre(genre).toDouble() / totalTrackCount
    }

    /**
     * Returns the fraction of tracks in this chunk whose Camelot position falls
     * in the given cluster. Used by the key dimension match in [VibeScoring].
     * Range [0.0, 1.0]. Returns 0.0 if no key data or zero total tracks.
     */
    public fun keyFractionForCluster(cluster: KeyCluster): Double {
        val kc = keyCounts ?: return 0.0
        if (totalTrackCount == 0) return 0.0
        val clusterCount = cluster.camelotPositions.sumOf { pos -> kc.getOrDefault(pos, 0) }
        return clusterCount.toDouble() / totalTrackCount
    }

    /**
     * Returns the fraction of tracks whose Camelot position falls in any NEIGHBOURING
     * cluster of the given cluster. Used by [VibeScoring] to award 0.5 neighbour score.
     */
    public fun keyFractionForNeighbours(cluster: KeyCluster): Double {
        val kc = keyCounts ?: return 0.0
        if (totalTrackCount == 0) return 0.0
        val neighbourPositions = KeyCluster.neighboursOf(cluster)
            .flatMap { it.camelotPositions }
            .toSet() - cluster.camelotPositions
        val neighbourCount = neighbourPositions.sumOf { pos -> kc.getOrDefault(pos, 0) }
        return neighbourCount.toDouble() / totalTrackCount
    }

    /**
     * Returns 1.0 if [bpmCentroid] falls within the given range, a linear falloff to 0.0
     * across a 20-BPM window outside the range, matching the bpm dimensionMatch
     * spec. Returns 0.0 if [bpmCentroid] is null.
     */
    public fun bpmMatch(range: IntRange): Double {
        val centroid = bpmCentroid ?: return 0.0
        return bpmMatchScore(centroid, range)
    }
}

/**
 * A (genre, count) pair in the [VibeChunkSignature.topGenres] histogram.
 * Genre string is publisher-verbatim.
 */
public data class GenreCount(val genre: String, val count: Int)

/**
 * BPM match score for a given bpm value against a range.
 *
 * Returns:
 *  - 1.0 if [bpm] is within [range]
 *  - Linear falloff to 0.0 across a 20-BPM window outside the range
 *  - 0.0 if [bpm] is more than 20 BPM outside the range
 *
 * This is a top-level function so both the song-level and chunk-level scoring paths
 * can share the same implementation without duplicating the math.
 */
public fun bpmMatchScore(bpm: Double, range: IntRange): Double {
    val lo = range.first.toDouble()
    val hi = range.last.toDouble()
    return when {
        bpm < lo -> {
            val gap = lo - bpm
            if (gap >= BPM_FALLOFF_WINDOW) 0.0 else 1.0 - gap / BPM_FALLOFF_WINDOW
        }
        bpm > hi -> {
            val gap = bpm - hi
            if (gap >= BPM_FALLOFF_WINDOW) 0.0 else 1.0 - gap / BPM_FALLOFF_WINDOW
        }
        else -> 1.0
    }
}

/** Width of the BPM linear-falloff window outside the declared range. */
public const val BPM_FALLOFF_WINDOW: Double = 20.0
