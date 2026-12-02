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
 * Engine-side vibe descriptor — slug + detection + axis parameters.
 *
 * Editorial content (title strings, subtitle pools, closing line) is DELIBERATELY absent
 * from this class. All user-facing strings live in
 * [com.voxmachinaaudio.player.data.rediscovery.copy.RediscoveryAuguryCopy.VibeCatalog]
 * keyed by [slug]. This keeps editorial copy separate and prevents any
 * [EngineInlineStringTest] failures from this file.
 *
 * The vibe SLUG is engine identity; the rendered title is editorial copy. For BASE_GENRE
 * vibes the slug maps to a [BaseGenreFamily] whose chunk-modifier titles are resolved via
 * [BaseGenreChunkTitle.resolveSlug] at the copy-accessor layer.
 *
 * @param slug Stable engine identity, e.g. late_night_lofi. Must be unique in the catalog.
 *   ICONIC slugs are stable and not duplicated in [com.voxmachinaaudio.player.data.rediscovery.AuguryShelfSlugs.RESERVED_CUT_SLUGS].
 * @param kind ICONIC or BASE_GENRE per [VibeKind].
 * @param chunks Which time-of-day chunks this vibe can claim. Empty set = available in all chunks.
 * @param detect VibeDetector function — returns detection confidence [0,1] for a chunk signature.
 * @param axisWeights Weights for the (genre, bpm, key) scoring dimensions.
 * @param minDimensionFloor Minimum number of weighted dimensions that must be PRESENT (non-null)
 *   in the song/signature before a non-zero score is returned.
 *   Default 1 — require at least one dimension to be evidenced.
 * @param bpmRange BPM range for the bpm dimension. Null = bpm axis not weighted (weight
 *   redistributed among present dimensions). Must be non-null if [axisWeights.bpm] > 0.0.
 * @param keyCluster Key cluster for the key dimension. Null = key axis not weighted. Must be
 *   non-null if [axisWeights.key] > 0.0.
 * @param genreTokens Genre strings that match this vibe's genre dimension. Used by the
 *   genre dimension match in [VibeScoring] via [CanonicalGenreFallback]. May be empty
 *   if genre axis weight is 0.0.
 * @param priority Matching priority — lower number = more specific vibe, evaluated first
 *   in the ICONIC matching pass. Ties broken by slug lexicographic order.
 * @param baseGenreFamily For BASE_GENRE vibes: the genre-family this vibe represents.
 *   Used by [BaseGenreChunkTitle] to resolve the chunk-modifier title slug. Null for ICONIC vibes.
 */
public data class Vibe(
    val slug: String,
    val kind: VibeKind,
    val chunks: Set<Chunk>,
    val detect: VibeDetector,
    val axisWeights: AxisWeights = AxisWeights(),
    val minDimensionFloor: Int = 1,
    val bpmRange: IntRange? = null,
    val keyCluster: KeyCluster? = null,
    val genreTokens: Set<String> = emptySet(),
    val priority: Int,
    val baseGenreFamily: BaseGenreFamily? = null,
) {
    init {
        require(slug.isNotBlank()) { "vibe slug must not be blank (priority=$priority)" }
        require(priority >= 0) { "vibe priority must be >= 0 (slug=$slug)" }
        require(minDimensionFloor >= 1) { "minDimensionFloor must be >= 1 (slug=$slug)" }
        if (axisWeights.bpm > 0.0) {
            require(bpmRange != null) {
                "bpmRange must be non-null when axisWeights.bpm > 0.0 (slug=$slug)"
            }
        }
        if (axisWeights.key > 0.0) {
            require(keyCluster != null) {
                "keyCluster must be non-null when axisWeights.key > 0.0 (slug=$slug)"
            }
        }
        if (kind == VibeKind.BASE_GENRE) {
            require(baseGenreFamily != null) {
                "BASE_GENRE vibe must declare a baseGenreFamily (slug=$slug)"
            }
        }
    }

    /**
     * Returns true if this vibe is applicable in the given [chunk].
     *
     * An empty [chunks] set means the vibe is applicable in any chunk (cross-chunk).
     */
    public fun appliesToChunk(chunk: Chunk): Boolean =
        chunks.isEmpty() || chunk in chunks
}
