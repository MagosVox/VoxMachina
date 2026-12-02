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
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Unit tests for [VibeMatcher] (§7.2 matching flow).
 *
 * Covers:
 *  - ICONIC-first ordering by priority
 *  - the_antiphon iconic-only secondary rule
 *  - the_antiphon floor at 0.5 (§13 call 14 — floor 0.5 + dropped gap)
 *  - BASE_GENRE fallback fires only when no ICONIC ≥ 0.55
 *  - Empty catalog edge case
 */
class VibeMatcherTest {

    private val eveningChunk = Chunk.EVENING

    /**
     * Signature that strongly matches genre "Jazz" at 80% dominance.
     * bpmCentroid 90, keyCounts with lots of minor keys.
     */
    private val jazzSignature = VibeChunkSignature(
        chunk = eveningChunk,
        topGenres = listOf(GenreCount("Jazz", 80), GenreCount("Blues", 10)),
        bpmCentroid = 90.0,
        keyCounts = mapOf("8A" to 40, "9A" to 20, "10A" to 15),
        totalTrackCount = 100,
    )

    /** Signature that weakly matches Jazz (30%) and Rock (50%). */
    private val rockHeavySignature = VibeChunkSignature(
        chunk = eveningChunk,
        topGenres = listOf(GenreCount("Rock", 50), GenreCount("Jazz", 30)),
        bpmCentroid = 130.0,
        keyCounts = mapOf("8B" to 30, "9B" to 20, "10B" to 15),
        totalTrackCount = 100,
    )

    /** Signature with no genre/bpm/key data — all null. */
    private val emptySignature = VibeChunkSignature(
        chunk = eveningChunk,
        topGenres = null,
        bpmCentroid = null,
        keyCounts = null,
        totalTrackCount = 0,
    )

    // Detector stubs that return fixed scores for testing the matcher flow
    private fun fixedDetector(score: Double) = VibeDetector { score }

    // Synthetic ICONIC vibes with fixed detector scores
    private fun iconicVibe(
        slug: String,
        priority: Int,
        detectorScore: Double,
        genreTokens: Set<String> = setOf("Jazz"),
    ) = Vibe(
        slug = slug,
        kind = VibeKind.ICONIC,
        chunks = setOf(eveningChunk),
        detect = fixedDetector(detectorScore),
        axisWeights = AxisWeights(genre = 0.5, bpm = 0.3, key = 0.2),
        minDimensionFloor = 1,
        bpmRange = 80..100,
        keyCluster = KeyCluster.DarkMinor,
        genreTokens = genreTokens,
        priority = priority,
    )

    private fun baseGenreVibe(slug: String, detectorScore: Double) = Vibe(
        slug = slug,
        kind = VibeKind.BASE_GENRE,
        chunks = setOf(eveningChunk),
        detect = fixedDetector(detectorScore),
        axisWeights = AxisWeights(genre = 1.0, bpm = 0.0, key = 0.0),
        minDimensionFloor = 1,
        bpmRange = null,
        keyCluster = null,
        genreTokens = setOf("Rock"),
        priority = 100,
        baseGenreFamily = BaseGenreFamily.BASE_INDIE_ROCK,
    )

    /**
     * ICONIC-first ordering by priority — given a chunk signature that matches two
     * iconic vibes, the top score claims chunk_vibe, second (if ≥ 0.55) claims the_antiphon.
     *
     * Two ICONIC vibes: smoky_jazz (priority=10, high score) and lonesome_hour (priority=20).
     * Both are evaluated; top score → primary, second → secondary if ≥ 0.55.
     */
    @Test
    fun `ICONIC top score claims chunk_vibe slot`() {
        val vibeA = iconicVibe("smoky_jazz", priority = 10, detectorScore = 0.9)
        val vibeB = iconicVibe("lonesome_hour", priority = 20, detectorScore = 0.7,
            genreTokens = setOf("Jazz"))
        val catalog = listOf(vibeA, vibeB)
        val matcher = VibeMatcher(catalog)
        val result = matcher.match(eveningChunk, jazzSignature)

        assertNotNull(result.primaryVibe)
        // Both are ICONIC with Jazz tokens; both will score above 0.55 against jazzSignature.
        // The one with the higher VibeMatchScore takes primary.
        assertEquals("smoky_jazz", result.primaryVibe!!.slug)
    }

    /**
     * When two ICONIC vibes both score ≥ 0.55, the second claims the_antiphon.
     */
    @Test
    fun `second ICONIC above 0 55 claims the_antiphon slot`() {
        val vibeA = iconicVibe("smoky_jazz", priority = 10, detectorScore = 0.9)
        val vibeB = iconicVibe("another_jazz", priority = 20, detectorScore = 0.7,
            genreTokens = setOf("Jazz"))
        val catalog = listOf(vibeA, vibeB)
        val matcher = VibeMatcher(catalog)
        val result = matcher.match(eveningChunk, jazzSignature)

        assertNotNull(result.secondaryVibe)
        // Verify secondary is ICONIC (base-genre would never appear here)
        assertEquals(VibeKind.ICONIC, result.secondaryVibe!!.kind)
    }

    /**
     * the_antiphon iconic-only rule (§6.2 load-bearing): if top ICONIC at 0.7 and only
     * BASE_GENRE candidates below it, the_antiphon hides (returns null secondary).
     *
     * Use a signature that matches an ICONIC Jazz vibe (primary) but where the only
     * other candidate would be a BASE_GENRE vibe. BASE_GENRE is ineligible for secondary.
     */
    @Test
    fun `antiphon hides when only BASE_GENRE below primary ICONIC`() {
        val iconicJazz = iconicVibe("smoky_jazz", priority = 10, detectorScore = 0.9)
        val baseRock = baseGenreVibe("base_indie", detectorScore = 0.8)
        val catalog = listOf(iconicJazz, baseRock)
        val matcher = VibeMatcher(catalog)
        val result = matcher.match(eveningChunk, jazzSignature)

        assertNotNull(result.primaryVibe)
        assertNull("the_antiphon must be null when only BASE_GENRE is below primary ICONIC",
            result.secondaryVibe)
    }

    /**
     * the_antiphon floor at 0.5: second iconic that genuinely scores below 0.5 → the_antiphon hides.
     *
     * P1-S1 note: the secondary check re-scans the FULL scored ICONIC pass at ANTIPHON_SECONDARY_FLOOR.
     * To guarantee the secondary hides, the second vibe must score below 0.5 across ALL axes.
     * The original version of this test used `rockVibe` with bpmRange=80..100 and keyCluster=DarkMinor
     * which actually scored 0.5 (BPM+key matched even though genre=0). Under the corrected implementation
     * 0.5 >= 0.5 claims the secondary, so the original scenario was incompatible with the fix.
     *
     * This test now uses a rock vibe with bpmRange=160..200 (gap=70 from centroid 90 → bpmMatch=0.0)
     * and keyCluster=DenseMinor (jazzSignature has no DenseMinor keys → keyMatch=0.0).
     * Genre fraction for "Rock" in jazzSignature = 0. All dims score 0.0 → final score = 0.0 < 0.5.
     * (Juris G2 P1-S1: scenario corrected to genuinely produce below-floor score.)
     */
    @Test
    fun `antiphon hides when second iconic scores below 0 5 floor`() {
        val jazzVibe = iconicVibe("smoky_jazz", priority = 10, detectorScore = 0.9,
            genreTokens = setOf("Jazz"))
        // Rock vibe: BPM 160–200 (centroid 90 is 70 below range, > 20 falloff window → 0.0)
        // DenseMinor keys: {"1A","2A","3A"} — jazzSignature has none of these → 0.0
        // Rock genre fraction in jazzSignature = 0 → genre dim = 0.0
        // All axes 0.0 → final score = 0.0 < 0.5 floor → secondary hides.
        val rockVibe = Vibe(
            slug = "highway_rock",
            kind = VibeKind.ICONIC,
            chunks = setOf(eveningChunk),
            detect = fixedDetector(0.7),
            axisWeights = AxisWeights(genre = 0.5, bpm = 0.3, key = 0.2),
            minDimensionFloor = 1,
            bpmRange = 160..200,
            keyCluster = KeyCluster.DenseMinor,
            genreTokens = setOf("Rock"),
            priority = 20,
        )
        val catalog = listOf(jazzVibe, rockVibe)
        val matcher = VibeMatcher(catalog)
        val result = matcher.match(eveningChunk, jazzSignature)

        assertNotNull(result.primaryVibe)
        // highway_rock scores 0.0 against jazz-heavy signature (all three axes fail) → below 0.5 floor
        assertNull("the_antiphon must hide when second iconic score < 0.5",
            result.secondaryVibe)
    }

    /**
     * the_antiphon floor at 0.5: second ICONIC at 0.55 → the_antiphon claimed.
     * Gap from primary is irrelevant (§13 call 14 — dropped gap).
     *
     * Both vibes target Jazz (so both will score well against jazzSignature).
     * Primary gets the higher-scoring vibe; secondary claims the_antiphon if ≥ 0.5.
     */
    @Test
    fun `antiphon claimed when second iconic above 0 5 floor regardless of gap`() {
        val vibeA = iconicVibe("smoky_jazz", priority = 10, detectorScore = 0.9,
            genreTokens = setOf("Jazz"))
        val vibeB = iconicVibe("coffee_jazz", priority = 20, detectorScore = 0.6,
            genreTokens = setOf("Jazz"))
        val catalog = listOf(vibeA, vibeB)
        val matcher = VibeMatcher(catalog)
        val result = matcher.match(eveningChunk, jazzSignature)

        assertNotNull(result.primaryVibe)
        assertNotNull("the_antiphon must be claimed when second iconic scores ≥ 0.5",
            result.secondaryVibe)
    }

    /**
     * BASE_GENRE fallback fires only when no ICONIC ≥ 0.55.
     *
     * Catalog with one ICONIC (Jazz, scores below 0.55 against Rock-heavy signature)
     * and one BASE_GENRE (Rock, would score above 0.5). The ICONIC fails the 0.55 floor;
     * fallback to BASE_GENRE which becomes primary.
     */
    @Test
    fun `BASE_GENRE fallback fires when no ICONIC reaches 0 55`() {
        // Jazz ICONIC vibe; rockHeavySignature has mostly Rock → Jazz vibe scores poorly
        val jazzVibe = iconicVibe("smoky_jazz", priority = 10, detectorScore = 0.4,
            genreTokens = setOf("Jazz"))
        val rockBase = Vibe(
            slug = "base_indie_rock",
            kind = VibeKind.BASE_GENRE,
            chunks = setOf(eveningChunk),
            detect = fixedDetector(0.8),
            axisWeights = AxisWeights(genre = 1.0, bpm = 0.0, key = 0.0),
            minDimensionFloor = 1,
            bpmRange = null,
            keyCluster = null,
            genreTokens = setOf("Rock"),
            priority = 100,
            baseGenreFamily = BaseGenreFamily.BASE_INDIE_ROCK,
        )
        val catalog = listOf(jazzVibe, rockBase)
        val matcher = VibeMatcher(catalog)
        val result = matcher.match(eveningChunk, rockHeavySignature)

        // ICONIC Jazz scores poorly on Rock-heavy signature; BASE_GENRE Rock takes primary
        assertNotNull(result.primaryVibe)
        assertEquals(VibeKind.BASE_GENRE, result.primaryVibe!!.kind)
        assertNull("BASE_GENRE fallback must never claim the_antiphon slot", result.secondaryVibe)
    }

    /**
     * Empty catalog → VibeMatchResult with null/null.
     */
    @Test
    fun `empty catalog returns null primary and secondary`() {
        val matcher = VibeMatcher(emptyList())
        val result = matcher.match(eveningChunk, jazzSignature)
        assertNull(result.primaryVibe)
        assertNull(result.secondaryVibe)
        assertEquals(0.0, result.primaryScore, 0.001)
        assertEquals(0.0, result.secondaryScore, 0.001)
    }

    /**
     * Vibe not applicable to the chunk → does not participate in matching.
     */
    @Test
    fun `vibe for different chunk does not participate`() {
        // Vibe only applies to MORNING, not EVENING
        val morningOnlyVibe = iconicVibe("morning_vibe", priority = 10, detectorScore = 0.9)
            .copy(chunks = setOf(Chunk.MORNING))
        val matcher = VibeMatcher(listOf(morningOnlyVibe))
        val result = matcher.match(eveningChunk, jazzSignature)
        assertNull(result.primaryVibe)
    }

    /**
     * Cross-chunk vibe (empty chunks set) participates in any chunk.
     */
    @Test
    fun `cross-chunk vibe with empty chunks set participates in any chunk`() {
        val crossChunkVibe = iconicVibe("cross_chunk_vibe", priority = 10, detectorScore = 0.9)
            .copy(chunks = emptySet())
        val matcher = VibeMatcher(listOf(crossChunkVibe))
        val result = matcher.match(eveningChunk, jazzSignature)
        assertNotNull(result.primaryVibe)
    }

    /**
     * P1-S1 Juris G2 remedy — secondary floor re-scans the FULL ICONIC pass.
     *
     * Prior implementation floored iconicCandidates at 0.55 BEFORE secondary check, making
     * the effective secondary floor 0.55 not 0.5. This is the load-bearing counterexample
     * Juris constructed: a vibe scoring ~0.52 (between 0.5 and 0.55) must still claim
     * the_antiphon when primary is at 1.0. The secondary vibe was excluded from
     * primaryCandidates (< 0.55) but must appear in secondaryCandidates (≥ 0.5 full-pass
     * re-scan) per §13 call 14.
     *
     * Score engineering:
     *  - Both vibes use genre-only axis weights (genre=1.0, bpm=0.0, key=0.0) to isolate
     *    the genre dimension and produce predictable, calculable scores.
     *  - primaryVibe: Jazz tokens, Jazz fraction=80/100=0.80 → genreDimMatch=min(0.80/0.60,1.0)=1.0
     *    → final score = 1.0 (clearly above 0.55)
     *  - secondaryVibe: Soul tokens, Soul fraction=31/100=0.31 → genreDimMatch=0.31/0.60≈0.517
     *    → final score ≈ 0.517 (above 0.5, below 0.55 — the critical band)
     *
     * §13 call 14 — secondary floor 0.5, gap dropped (Juris G2 P1-S1 remedy).
     */
    @Test
    fun `secondary iconic at 0_52 claims the_antiphon when primary is at 0_80`() {
        // Signature: Jazz=80, Soul=31, bpm/key null (genre-only scoring ensures predictable math)
        val twoGenreSignature = VibeChunkSignature(
            chunk = eveningChunk,
            topGenres = listOf(GenreCount("Jazz", 80), GenreCount("Soul", 31)),
            bpmCentroid = null,
            keyCounts = null,
            totalTrackCount = 100,
        )

        // Primary: Jazz-genre vibe, genre-only weights — Jazz fraction=0.80→score≈1.0 (above 0.55)
        val primaryVibe = Vibe(
            slug = "primary_jazz_vibe",
            kind = VibeKind.ICONIC,
            chunks = setOf(eveningChunk),
            detect = fixedDetector(0.0), // detect lambda not used by VibeMatcher — VibeScoring drives
            axisWeights = AxisWeights(genre = 1.0, bpm = 0.0, key = 0.0),
            minDimensionFloor = 1,
            bpmRange = null,
            keyCluster = null,
            genreTokens = setOf("Jazz"),
            priority = 10,
        )

        // Secondary: Soul-genre vibe, genre-only weights — Soul fraction=0.31→score≈0.517 (0.5–0.55 band)
        // Under the BUGGY implementation: excluded from primaryCandidates (< 0.55); secondary check
        // operates on primaryCandidates.drop(1) which is empty → secondaryVibe=null. WRONG.
        // Under the CORRECT implementation: secondaryCandidates re-scans full iconicScored at floor 0.5
        // → Soul vibe (score≈0.517 ≥ 0.5) is included → claims the_antiphon. CORRECT.
        val secondaryVibe = Vibe(
            slug = "secondary_soul_vibe",
            kind = VibeKind.ICONIC,
            chunks = setOf(eveningChunk),
            detect = fixedDetector(0.0),
            axisWeights = AxisWeights(genre = 1.0, bpm = 0.0, key = 0.0),
            minDimensionFloor = 1,
            bpmRange = null,
            keyCluster = null,
            genreTokens = setOf("Soul"),
            priority = 20,
        )

        val matcher = VibeMatcher(listOf(primaryVibe, secondaryVibe))
        val result = matcher.match(eveningChunk, twoGenreSignature)

        assertNotNull("primary_jazz_vibe must claim chunk_vibe slot (score≈1.0)", result.primaryVibe)
        assertEquals("primary_jazz_vibe", result.primaryVibe!!.slug)
        assertNotNull(
            "secondary_soul_vibe at score≈0.517 must claim the_antiphon — " +
                "full-pass re-scan at floor 0.5 (Juris G2 P1-S1 remedy: " +
                "secondary floor must re-scan full ICONIC pass, not 0.55-floored list)",
            result.secondaryVibe,
        )
        assertEquals("secondary_soul_vibe", result.secondaryVibe!!.slug)
    }

    /**
     * G3 Veritas Juris P1 + §14 Logis P2-2 remedy — secondary tiebreak: lower priority wins.
     *
     * Two iconic vibes tied at score 0.7. Vibe A has priority=20, vibe B has priority=10.
     * The vibe with lower priority (B, priority=10) must win the secondary slot.
     */
    @Test
    fun `secondary_vibe_tiebreak_lower_priority_wins_on_score_tie`() {
        // Create a signature that gives both vibes equal score.
        val tieSignature = VibeChunkSignature(
            chunk = eveningChunk,
            topGenres = listOf(GenreCount("Jazz", 50), GenreCount("Blues", 50)),
            bpmCentroid = null,
            keyCounts = null,
            totalTrackCount = 100,
        )

        // Primary vibe: high score (1.0) to claim primary slot.
        val primaryVibe = Vibe(
            slug = "primary_vibe",
            kind = VibeKind.ICONIC,
            chunks = setOf(eveningChunk),
            detect = fixedDetector(0.0),
            axisWeights = AxisWeights(genre = 1.0, bpm = 0.0, key = 0.0),
            minDimensionFloor = 1,
            bpmRange = null,
            keyCluster = null,
            genreTokens = setOf("Jazz", "Blues"),
            priority = 5,
        )

        // Secondary vibe A: priority=20, genre-only matching Jazz fraction.
        val vibeA = Vibe(
            slug = "secondary_vibe_a",
            kind = VibeKind.ICONIC,
            chunks = setOf(eveningChunk),
            detect = fixedDetector(0.0),
            axisWeights = AxisWeights(genre = 1.0, bpm = 0.0, key = 0.0),
            minDimensionFloor = 1,
            bpmRange = null,
            keyCluster = null,
            genreTokens = setOf("Jazz"),
            priority = 20,
        )

        // Secondary vibe B: priority=10, same score as A but lower priority (wins tiebreak).
        val vibeB = Vibe(
            slug = "secondary_vibe_b",
            kind = VibeKind.ICONIC,
            chunks = setOf(eveningChunk),
            detect = fixedDetector(0.0),
            axisWeights = AxisWeights(genre = 1.0, bpm = 0.0, key = 0.0),
            minDimensionFloor = 1,
            bpmRange = null,
            keyCluster = null,
            genreTokens = setOf("Jazz"),
            priority = 10,
        )

        val matcher = VibeMatcher(listOf(vibeA, vibeB, primaryVibe))
        val result = matcher.match(eveningChunk, tieSignature)

        assertNotNull("Secondary vibe must be present on tie", result.secondaryVibe)
        assertEquals(
            "Lower priority vibe (B, priority=10) must win on score tie",
            "secondary_vibe_b",
            result.secondaryVibe!!.slug,
        )
    }

    /**
     * G3 Veritas Juris P1 — secondary tiebreak: priority tie, lexicographic slug ASC wins.
     */
    @Test
    fun `secondary_vibe_tiebreak_on_priority_tie_lexicographic_slug_asc_wins`() {
        val tieSignature = VibeChunkSignature(
            chunk = eveningChunk,
            topGenres = listOf(GenreCount("Jazz", 80)),
            bpmCentroid = null,
            keyCounts = null,
            totalTrackCount = 100,
        )

        val primaryVibe = Vibe(
            slug = "aaa_primary",
            kind = VibeKind.ICONIC,
            chunks = setOf(eveningChunk),
            detect = fixedDetector(0.0),
            axisWeights = AxisWeights(genre = 1.0, bpm = 0.0, key = 0.0),
            minDimensionFloor = 1,
            bpmRange = null,
            keyCluster = null,
            genreTokens = setOf("Jazz"),
            priority = 5,
        )

        // Two vibes with same priority=20, same genre — slug ASC determines winner.
        val vibeZebra = Vibe(
            slug = "zzz_secondary",
            kind = VibeKind.ICONIC,
            chunks = setOf(eveningChunk),
            detect = fixedDetector(0.0),
            axisWeights = AxisWeights(genre = 1.0, bpm = 0.0, key = 0.0),
            minDimensionFloor = 1,
            bpmRange = null,
            keyCluster = null,
            genreTokens = setOf("Jazz"),
            priority = 20,
        )

        val vibeAlpha = Vibe(
            slug = "aab_secondary",
            kind = VibeKind.ICONIC,
            chunks = setOf(eveningChunk),
            detect = fixedDetector(0.0),
            axisWeights = AxisWeights(genre = 1.0, bpm = 0.0, key = 0.0),
            minDimensionFloor = 1,
            bpmRange = null,
            keyCluster = null,
            genreTokens = setOf("Jazz"),
            priority = 20,
        )

        val matcher = VibeMatcher(listOf(vibeZebra, vibeAlpha, primaryVibe))
        val result = matcher.match(eveningChunk, tieSignature)

        assertNotNull("Secondary vibe must be present", result.secondaryVibe)
        assertEquals(
            "On priority tie, lexicographic ASC slug must win (aab < zzz)",
            "aab_secondary",
            result.secondaryVibe!!.slug,
        )
    }

    /**
     * P1-S1 Juris G2 remedy — secondary at 0.49 hides the_antiphon.
     *
     * Companion to the 0.52 test above. Uses Soul fraction=29/100=0.29 →
     * genreDimMatch=0.29/0.60≈0.483 → final score ≈ 0.483 (below ANTIPHON_SECONDARY_FLOOR 0.5).
     * Must NOT claim the_antiphon regardless of primary score.
     *
     * §13 call 14 — secondary floor 0.5, gap dropped (Juris G2 P1-S1 remedy).
     */
    @Test
    fun `secondary iconic at 0_49 hides the_antiphon when primary is at 0_80`() {
        // Soul fraction=29/100=0.29 → genreDimMatch=0.29/0.60≈0.483 → score≈0.483 (below 0.5)
        val twoGenreSignature = VibeChunkSignature(
            chunk = eveningChunk,
            topGenres = listOf(GenreCount("Jazz", 80), GenreCount("Soul", 29)),
            bpmCentroid = null,
            keyCounts = null,
            totalTrackCount = 100,
        )

        val primaryVibe = Vibe(
            slug = "primary_jazz_vibe",
            kind = VibeKind.ICONIC,
            chunks = setOf(eveningChunk),
            detect = fixedDetector(0.0),
            axisWeights = AxisWeights(genre = 1.0, bpm = 0.0, key = 0.0),
            minDimensionFloor = 1,
            bpmRange = null,
            keyCluster = null,
            genreTokens = setOf("Jazz"),
            priority = 10,
        )

        val belowFloorVibe = Vibe(
            slug = "below_floor_soul_vibe",
            kind = VibeKind.ICONIC,
            chunks = setOf(eveningChunk),
            detect = fixedDetector(0.0),
            axisWeights = AxisWeights(genre = 1.0, bpm = 0.0, key = 0.0),
            minDimensionFloor = 1,
            bpmRange = null,
            keyCluster = null,
            genreTokens = setOf("Soul"),
            priority = 20,
        )

        val matcher = VibeMatcher(listOf(primaryVibe, belowFloorVibe))
        val result = matcher.match(eveningChunk, twoGenreSignature)

        assertNotNull("primary_jazz_vibe must claim chunk_vibe slot", result.primaryVibe)
        assertNull(
            "below_floor_soul_vibe at score≈0.483 must NOT claim the_antiphon — " +
                "below ANTIPHON_SECONDARY_FLOOR 0.5 (Juris G2 P1-S1 remedy)",
            result.secondaryVibe,
        )
    }
}
