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

package com.voxmachinaaudio.player.data.enrichment.discogs

/**
 * Shared normalize + token-Jaccard-similarity primitives. [DiscogsMatchEngine]
 * uses them for release-title matching and [DiscogsTrackMatcher] for
 * track-title matching, so both share the IDENTICAL title-similarity
 * mechanism.
 */
internal object DiscogsTextSimilarity {

    /** Lowercase, trim, collapse whitespace, drop punctuation — the same
     *  normalization shape applied to BOTH sides of a comparison so an exact
     *  match is recognized regardless of casing/punctuation noise
     *  ("Artist - Album" vs "artist- album" both normalize identically). */
    fun normalize(value: String): String =
        value.lowercase()
            .replace(Regex("[^a-z0-9\\s]"), " ")
            .split(Regex("\\s+"))
            .filter { it.isNotBlank() }
            .joinToString(" ")

    /** Token-set Jaccard similarity — `|intersection| / |union|` over the
     *  whitespace-split word sets of two already-[normalize]d strings.
     *  `0.0` when either side is empty (an honest "no signal", never a
     *  divide-by-zero). Chosen over a full edit-distance (Levenshtein) for
     *  this heuristic: word-order-insensitive, cheap, and easy to reason
     *  about/test. */
    fun tokenJaccardSimilarity(a: String, b: String): Double {
        val tokensA = a.split(" ").filter(String::isNotBlank).toSet()
        val tokensB = b.split(" ").filter(String::isNotBlank).toSet()
        if (tokensA.isEmpty() || tokensB.isEmpty()) return 0.0
        val intersection = tokensA.intersect(tokensB).size
        val union = tokensA.union(tokensB).size
        return if (union == 0) 0.0 else intersection.toDouble() / union.toDouble()
    }
}
