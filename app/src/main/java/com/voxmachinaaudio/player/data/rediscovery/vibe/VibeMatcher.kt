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
 * Result of running [VibeMatcher.match] against a [VibeChunkSignature].
 *
 * @param primaryVibe The vibe claiming the chunk_vibe slot (top ICONIC ≥ 0.55,
 *   or BASE_GENRE fallback ≥ 0.5). Null if no vibe reached its floor.
 * @param primaryScore VibeMatchScore for [primaryVibe]. 0.0 if primaryVibe is null.
 * @param secondaryVibe The vibe claiming the_antiphon slot (iconic-only secondary
 *   rule). MUST be ICONIC — BASE_GENRE vibes are never eligible for the secondary slot.
 *   Null if no second ICONIC vibe reached 0.5 floor.
 * @param secondaryScore VibeMatchScore for [secondaryVibe]. 0.0 if secondaryVibe is null.
 */
public data class VibeMatchResult(
    val primaryVibe: Vibe? = null,
    val primaryScore: Double = 0.0,
    val secondaryVibe: Vibe? = null,
    val secondaryScore: Double = 0.0,
)

/**
 * Implements the two-layer hybrid matching flow.
 *
 * Algorithm:
 *  1. Filter catalog to vibes applicable to [chunk].
 *  2. Run all ICONIC vibe detectors against the chunk signature, ordered by
 *     [Vibe.priority] ASC (lower = more specific first).
 *  3. ICONIC pass produces TWO threshold-floored lists from the same full scored run:
 *     - `primaryCandidates` — ICONIC vibes scoring ≥ 0.55 ([ICONIC_CANDIDATE_FLOOR]), sorted
 *       descending by score. Top entry claims chunk_vibe slot.
 *     - `secondaryCandidates` — ICONIC vibes scoring ≥ 0.5 ([ANTIPHON_SECONDARY_FLOOR]), sorted
 *       descending by score. Excludes primary slug. Top entry claims the_antiphon slot.
 *  4. the_antiphon secondary qualification:
 *     - Secondary MUST be ICONIC.
 *     - Secondary must score VibeMatchScore ≥ 0.5 (re-scanned at the secondary floor against
 *       the FULL scored ICONIC pass — vibes scoring 0.50–0.54 that were excluded from
 *       primaryCandidates ARE eligible for the_antiphon slot).
 *     - There is no gap requirement.
 *       Both vibes clearing the floor is real bimodality regardless of primary dominance.
 *  5. If no ICONIC vibe reaches 0.55, fall through to BASE_GENRE:
 *     - Run BASE_GENRE detectors, pick top score above 0.5.
 *  6. If neither layer yields above floor → both slots null (honest absence).
 *
 * Note on title overlap: some ICONIC vibe slugs (smoky_jazz, coffee_jazz) share
 * rendered editorial titles with BASE_GENRE chunk-modifier slugs. Under this matching flow,
 * ICONIC is always tried first. The BASE_GENRE fallback renders the same title only when the corresponding
 * ICONIC vibe does not reach the 0.55 floor for the current chunk. This is lawful and
 * intentional.
 *
 * @param catalog All vibes in the engine catalog. In production this is
 *   [com.voxmachinaaudio.player.data.rediscovery.copy.RediscoveryAuguryCopy.VibeCatalog]
 *   content. The catalog may be empty.
 */
public class VibeMatcher(private val catalog: List<Vibe>) {

    /**
     * Run the matching flow for [chunk] against [signature].
     *
     * Returns a [VibeMatchResult] with primary and secondary vibe slots filled
     * according to the matching rules. Both slots are null when the catalog is
     * empty or no vibe reaches its confidence floor.
     */
    public fun match(chunk: Chunk, signature: VibeChunkSignature): VibeMatchResult {
        if (catalog.isEmpty()) return VibeMatchResult()

        val applicableVibes = catalog.filter { it.appliesToChunk(chunk) }
        if (applicableVibes.isEmpty()) return VibeMatchResult()

        // Step 1–3: ICONIC pass ordered by priority ASC — scored once, floored twice.
        val iconicScored = applicableVibes
            .filter { it.kind == VibeKind.ICONIC }
            .sortedWith(compareBy({ it.priority }, { it.slug }))
            .map { vibe -> vibe to VibeScoring.matchAgainstChunk(signature, vibe) }

        // primaryCandidates: ICONIC vibes ≥ 0.55 (chunk_vibe floor)
        val primaryCandidates = iconicScored
            .filter { (_, score) -> score >= ICONIC_CANDIDATE_FLOOR }
            .sortedByDescending { (_, score) -> score }

        if (primaryCandidates.isNotEmpty()) {
            val (primaryVibe, primaryScore) = primaryCandidates[0]

            // secondaryCandidates: ICONIC vibes ≥ 0.5 (the_antiphon floor), excluding primary.
            // Re-scanned from the FULL iconicScored list so vibes scoring 0.50–0.54 are eligible.
            // No gap requirement.
            //
            // Tiebreak: on ties at second-place
            // score, lower Vibe.priority wins; on priority tie, lexicographic slug ASC.
            val secondaryEntry = iconicScored
                .filter { (vibe, score) -> vibe.slug != primaryVibe.slug && score >= ANTIPHON_SECONDARY_FLOOR }
                .sortedWith(
                    compareByDescending<Pair<Vibe, Double>> { it.second }
                        .thenBy { it.first.priority }
                        .thenBy { it.first.slug }
                )
                .firstOrNull()

            return VibeMatchResult(
                primaryVibe = primaryVibe,
                primaryScore = primaryScore,
                secondaryVibe = secondaryEntry?.first,
                secondaryScore = secondaryEntry?.second ?: 0.0,
            )
        }

        // Step 4–5: BASE_GENRE fallback — no ICONIC vibe reached the 0.55 floor
        val baseGenreCandidates = applicableVibes
            .filter { it.kind == VibeKind.BASE_GENRE }
            .map { vibe -> vibe to VibeScoring.matchAgainstChunk(signature, vibe) }
            .filter { (_, score) -> score >= BASE_GENRE_FLOOR }
            .sortedByDescending { (_, score) -> score }

        if (baseGenreCandidates.isNotEmpty()) {
            val (primaryVibe, primaryScore) = baseGenreCandidates[0]
            // the_antiphon: iconic-only secondary rule.
            // BASE_GENRE vibes are NEVER eligible for the secondary slot.
            return VibeMatchResult(
                primaryVibe = primaryVibe,
                primaryScore = primaryScore,
                secondaryVibe = null,
                secondaryScore = 0.0,
            )
        }

        // Step 6: neither layer yielded above floor — honest absence
        return VibeMatchResult()
    }

    public companion object {
        /**
         * ICONIC candidate confidence floor.
         * ICONIC vibes below this score are not considered as primary or
         * secondary (though see [ANTIPHON_SECONDARY_FLOOR] for the secondary re-check).
         */
        public const val ICONIC_CANDIDATE_FLOOR: Double = 0.55

        /**
         * Absolute floor for the_antiphon secondary slot.
         *
         * Secondary iconic vibe must score VibeMatchScore ≥ 0.5 to claim the slot.
         * Gap requirement dropped: bimodality is declared when both vibes clear this floor,
         * regardless of the gap between them and the primary vibe score.
         *
         * Note: this is 0.5, which is LOWER than [ICONIC_CANDIDATE_FLOOR]
         * (0.55). A vibe that scored between 0.50 and 0.54 is excluded from [primaryCandidates]
         * but remains eligible for the secondary slot — [secondaryCandidates] is floored here,
         * computed from the SAME full scored ICONIC pass as [primaryCandidates].
         */
        public const val ANTIPHON_SECONDARY_FLOOR: Double = 0.5

        /**
         * BASE_GENRE fallback floor.
         * Used only when no ICONIC vibe reached [ICONIC_CANDIDATE_FLOOR].
         */
        public const val BASE_GENRE_FLOOR: Double = 0.5
    }
}
