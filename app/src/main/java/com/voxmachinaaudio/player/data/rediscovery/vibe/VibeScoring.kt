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

import com.voxmachinaaudio.player.data.db.SongEntity

/**
 * Implementation of the VibeMatchScore math (load-bearing).
 *
 * Two entry points (both share the same axis-weight + rescaling +
 * confidence-multiplier math):
 *
 *  - [matchAgainstChunk] — used by [VibeMatcher] to claim chunk_vibe/the_antiphon.
 *    Operates on a [VibeChunkSignature] aggregate over all tracks played in the chunk.
 *
 *  - [matchAgainstSong] — used by the VibeMatchScore [RediscoverySignal]
 *    implementation to score individual candidate tracks against a vibe.
 *
 * Algorithm:
 *  1. P = { d in {genre, bpm, key} | song/signature[d] is not null }
 *  2. W = vibe.axisWeights.weightedDimensions  (dims with nonzero weight)
 *  3. If |P ∩ W| < vibe.minDimensionFloor → return 0.0
 *  4. totalWeight = Σ axisWeights[d] for d in P
 *  5. rescaledWeights[d] = axisWeights[d] / totalWeight  for d in P
 *  6. base = Σ rescaledWeights[d] × dimensionMatch[d]  for d in P
 *  7. confidence = (Σ axisWeights[d] for d in P ∩ W) / (Σ axisWeights[d] for d in W)
 *     [penalise sparse-evidence proportionally]
 *  8. return base × confidence
 *
 * Dimension match functions:
 *  - genre: 1.0 if song.genre matches vibe via exact-or-canonical-fallback, else 0.0
 *  - bpm:   1.0 if in range, linear falloff to 0 across 20-BPM window outside range
 *  - key:   1.0 if in cluster, 0.5 if neighbouring cluster, 0.0 else
 */
public object VibeScoring {

    /**
     * Match a vibe against a [VibeChunkSignature] aggregate (used by [VibeMatcher]).
     *
     * The signature's [VibeChunkSignature.bpmCentroid], [VibeChunkSignature.genreFraction],
     * and [VibeChunkSignature.keyFractionForCluster] functions serve as the per-dimension
     * evidence sources. A dimension is considered PRESENT (in P) when its evidence field
     * is non-null in the signature.
     *
     * Returns a value in [0.0, 1.0].
     */
    public fun matchAgainstChunk(signature: VibeChunkSignature, vibe: Vibe): Double {
        val weights = vibe.axisWeights
        val W = weights.weightedDimensions

        // Determine P: dimensions that have evidence in the signature
        val presentDims = buildSet<VibeDimension> {
            if (signature.topGenres != null && weights.genre > 0.0) add(VibeDimension.GENRE)
            if (signature.bpmCentroid != null && weights.bpm > 0.0) add(VibeDimension.BPM)
            if (signature.keyCounts != null && weights.key > 0.0) add(VibeDimension.KEY)
        }

        val pIntersectW = presentDims intersect W
        if (pIntersectW.size < vibe.minDimensionFloor) return 0.0

        val totalWeight = weights.totalWeightFor(presentDims)
        if (totalWeight == 0.0) return 0.0

        var base = 0.0
        for (dim in presentDims) {
            val w = weights.weightFor(dim)
            val rescaled = w / totalWeight
            val match = chunkDimensionMatch(signature, vibe, dim)
            base += rescaled * match
        }

        // Confidence multiplier
        val totalWeightW = weights.totalWeightFor(W)
        val totalWeightPintersectW = weights.totalWeightFor(pIntersectW)
        val confidence = if (totalWeightW == 0.0) 0.0 else totalWeightPintersectW / totalWeightW

        return base * confidence
    }

    /**
     * Match a vibe against an individual [SongEntity] (used by VibeMatchScore signal).
     *
     * A dimension is considered PRESENT (in P) when the corresponding [SongEntity] field
     * is non-null and the vibe weights that axis (weight > 0.0).
     *
     * Returns a value in [0.0, 1.0].
     */
    public fun matchAgainstSong(song: SongEntity, vibe: Vibe): Double {
        val weights = vibe.axisWeights
        val W = weights.weightedDimensions

        // Determine P: dimensions that have evidence on the song
        val presentDims = buildSet<VibeDimension> {
            if (song.genre != null && weights.genre > 0.0) add(VibeDimension.GENRE)
            if (song.bpm != null && weights.bpm > 0.0) add(VibeDimension.BPM)
            if (song.initialKey != null && weights.key > 0.0) add(VibeDimension.KEY)
        }

        val pIntersectW = presentDims intersect W
        if (pIntersectW.size < vibe.minDimensionFloor) return 0.0

        val totalWeight = weights.totalWeightFor(presentDims)
        if (totalWeight == 0.0) return 0.0

        var base = 0.0
        for (dim in presentDims) {
            val w = weights.weightFor(dim)
            val rescaled = w / totalWeight
            val match = songDimensionMatch(song, vibe, dim)
            base += rescaled * match
        }

        // Confidence multiplier
        val totalWeightW = weights.totalWeightFor(W)
        val totalWeightPintersectW = weights.totalWeightFor(pIntersectW)
        val confidence = if (totalWeightW == 0.0) 0.0 else totalWeightPintersectW / totalWeightW

        return base * confidence
    }


    private fun chunkDimensionMatch(
        signature: VibeChunkSignature,
        vibe: Vibe,
        dim: VibeDimension,
    ): Double = when (dim) {
        VibeDimension.GENRE -> {
            // Genre match: fraction of chunk tracks matching any of the vibe's genre tokens
            // (exact-or-canonical-fallback).
            // We measure the dominant-genre fraction as the aggregate signal.
            val bestFraction = vibe.genreTokens.maxOfOrNull { genre ->
                signature.genreFraction(
                    CanonicalGenreFallback.resolveForMatching(genre)
                )
            } ?: 0.0
            // Clamp to [0,1]; linear threshold: full score above 0.6 dominance
            (bestFraction / GENRE_DOMINANCE_THRESHOLD).coerceIn(0.0, 1.0)
        }
        VibeDimension.BPM -> {
            val range = vibe.bpmRange ?: return@chunkDimensionMatch 0.0
            signature.bpmMatch(range)
        }
        VibeDimension.KEY -> {
            val cluster = vibe.keyCluster ?: return@chunkDimensionMatch 0.0
            val inCluster = signature.keyFractionForCluster(cluster)
            val inNeighbour = signature.keyFractionForNeighbours(cluster)
            // Scale: full score when cluster fraction ≥ KEY_CLUSTER_THRESHOLD
            val clusterScore = (inCluster / KEY_CLUSTER_THRESHOLD).coerceIn(0.0, 1.0)
            val neighbourScore = (inNeighbour / KEY_CLUSTER_THRESHOLD).coerceIn(0.0, 0.5)
            clusterScore.coerceAtLeast(neighbourScore)
        }
    }

    private fun songDimensionMatch(song: SongEntity, vibe: Vibe, dim: VibeDimension): Double =
        when (dim) {
            VibeDimension.GENRE -> {
                val songGenre = song.genre ?: return@songDimensionMatch 0.0
                val resolved = CanonicalGenreFallback.resolve(songGenre)
                if (vibe.genreTokens.any { token ->
                    CanonicalGenreFallback.resolve(token) == resolved
                }) 1.0 else 0.0
            }
            VibeDimension.BPM -> {
                val bpm = song.bpm?.toDouble() ?: return@songDimensionMatch 0.0
                val range = vibe.bpmRange ?: return@songDimensionMatch 0.0
                bpmMatchScore(bpm, range)
            }
            VibeDimension.KEY -> {
                val key = song.initialKey ?: return@songDimensionMatch 0.0
                val cluster = vibe.keyCluster ?: return@songDimensionMatch 0.0
                val camelot = KeyCluster.toCamelotPosition(key)
                when {
                    camelot == null -> 0.0
                    camelot in cluster.camelotPositions -> 1.0
                    KeyCluster.neighboursOf(cluster).any { n -> camelot in n.camelotPositions } -> 0.5
                    else -> 0.0
                }
            }
        }

    /**
     * Genre dominance threshold for chunk-level scoring.
     *
     * When ≥60% of chunk tracks share a genre token, the genre dimension scores 1.0.
     * Linear falloff below this threshold.
     */
    private const val GENRE_DOMINANCE_THRESHOLD: Double = 0.6

    /**
     * Key-cluster fraction threshold for chunk-level scoring.
     *
     * When ≥40% of chunk tracks fall in the target key cluster, the key dimension scores 1.0.
     */
    private const val KEY_CLUSTER_THRESHOLD: Double = 0.4
}
