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

import com.voxmachinaaudio.player.data.enrichment.network.DiscogsSearchCandidate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [DiscogsMatchEngine] — Rite of the Concordant Ledger, Gate 1 ("Read
 * pipeline, INERT"). `memory/proposed/
 * campaign_rite_of_the_concordant_ledger.md` §6 G1, §7 CL-INV-9.
 */
class DiscogsMatchEngineTest {

    private fun candidate(
        title: String?,
        rank: Int,
        discogsReleaseId: Long = rank + 1L,
        catalogNumber: String? = null,
        year: String? = null,
    ) = DiscogsSearchCandidate(
        discogsReleaseId = discogsReleaseId,
        title = title,
        year = year,
        genres = emptyList(),
        styles = emptyList(),
        labels = emptyList(),
        catalogNumber = catalogNumber,
        country = null,
        resourceUrl = "",
        rank = rank,
    )

    @Test
    fun `an exact normalized match scores relevance 1_0 and isExactMatch true`() {
        val scored = DiscogsMatchEngine.scoreCandidates(
            queryArtist = "Boards of Canada",
            queryAlbum = "Music Has the Right to Children",
            candidates = listOf(candidate("Boards Of Canada - Music Has The Right To Children", rank = 0)),
        )

        assertEquals(1, scored.size)
        assertEquals(1.0, scored[0].relevance, 0.0001)
        assertTrue(scored[0].isExactMatch)
    }

    @Test
    fun `a completely unrelated title scores low relevance and isExactMatch false`() {
        val scored = DiscogsMatchEngine.scoreCandidates(
            queryArtist = "Boards of Canada",
            queryAlbum = "Music Has the Right to Children",
            candidates = listOf(candidate("Some Other Artist - Totally Different Release", rank = 0)),
        )

        assertEquals(1, scored.size)
        assertFalse(scored[0].isExactMatch)
        assertTrue(
            "an unrelated title should score well below an exact match, was ${scored[0].relevance}",
            scored[0].relevance < 0.5,
        )
    }

    @Test
    fun `relevance is never negative and never exceeds 1_0`() {
        val scored = DiscogsMatchEngine.scoreCandidates(
            queryArtist = "Artist",
            queryAlbum = "Album",
            candidates = listOf(
                candidate("Artist - Album", rank = 0),
                candidate("Completely Unrelated Title Here", rank = 1),
                candidate(null, rank = 2),
                candidate("", rank = 3),
            ),
        )

        scored.forEach {
            assertTrue("relevance ${it.relevance} out of [0,1] bounds", it.relevance in 0.0..1.0)
        }
    }

    @Test
    fun `a null or blank candidate title never crashes and scores as a non-match`() {
        val scored = DiscogsMatchEngine.scoreCandidates(
            queryArtist = "Artist",
            queryAlbum = "Album",
            candidates = listOf(candidate(null, rank = 0), candidate("   ", rank = 1)),
        )

        assertEquals(2, scored.size)
        scored.forEach { assertFalse(it.isExactMatch) }
    }

    @Test
    fun `scoreCandidates preserves input order and count, never reorders or drops candidates`() {
        val candidates = listOf(
            candidate("Artist - Album", rank = 0, discogsReleaseId = 100L),
            candidate("Artist - Album (Deluxe)", rank = 1, discogsReleaseId = 200L),
            candidate("Unrelated", rank = 2, discogsReleaseId = 300L),
        )

        val scored = DiscogsMatchEngine.scoreCandidates("Artist", "Album", candidates)

        assertEquals(3, scored.size)
        assertEquals(100L, scored[0].candidate.discogsReleaseId)
        assertEquals(200L, scored[1].candidate.discogsReleaseId)
        assertEquals(300L, scored[2].candidate.discogsReleaseId)
    }

    @Test
    fun `a later-ranked exact-normalized match still scores 1_0 — exactness is not discounted by ordinal position`() {
        // CL-INV-9's own "exact-vs-fuzzy flag" is independent of Discogs'
        // own ordering — a normalization-exact hit at rank 4 is still an
        // exact match, even though a NON-exact candidate at rank 0 would
        // read a higher ordinal component.
        val scored = DiscogsMatchEngine.scoreCandidates(
            queryArtist = "Artist",
            queryAlbum = "Album",
            candidates = listOf(candidate("Artist - Album", rank = 4)),
        )

        assertEquals(1.0, scored[0].relevance, 0.0001)
        assertTrue(scored[0].isExactMatch)
    }

    @Test
    fun `an empty query never divides by zero and never crashes`() {
        val scored = DiscogsMatchEngine.scoreCandidates(
            queryArtist = "",
            queryAlbum = "",
            candidates = listOf(candidate("Some Title", rank = 0)),
        )

        assertEquals(1, scored.size)
        assertFalse(scored[0].isExactMatch)
        assertTrue(scored[0].relevance in 0.0..1.0)
    }

    // =========================================================================
    // Rite of the Faithful Concordance, Gate 1 ("Faithful Search") — catno
    // hard boost, year-proximity soft boost, RESOLVE-stage soft boosts.
    // FC-2 — every one of these is a scoring/priority input ONLY, never a
    // filter: a candidate failing every soft signal still survives.
    // =========================================================================

    @Test
    fun `a matching catalog number is a HARD boost -- relevance 1_0 and isExactMatch true, even against an unrelated title`() {
        val scored = DiscogsMatchEngine.scoreCandidates(
            queryArtist = "Boards of Canada",
            queryAlbum = "Geogaddi",
            candidates = listOf(candidate("Totally Unrelated Title", rank = 3, catalogNumber = "WARPCD177")),
            tagCatalogNumber = "WARPCD177",
        )

        assertEquals(1.0, scored[0].relevance, 0.0001)
        assertTrue(scored[0].isExactMatch)
    }

    @Test
    fun `catalog number comparison is case and whitespace insensitive`() {
        val scored = DiscogsMatchEngine.scoreCandidates(
            queryArtist = "Artist",
            queryAlbum = "Album",
            candidates = listOf(candidate("Unrelated", rank = 0, catalogNumber = "warp cd 177")),
            tagCatalogNumber = "WARPCD177",
        )

        assertTrue(scored[0].isExactMatch)
    }

    @Test
    fun `a non-matching catalog number never boosts and never demotes -- soft signals only ever add`() {
        val scored = DiscogsMatchEngine.scoreCandidates(
            queryArtist = "Boards of Canada",
            queryAlbum = "Geogaddi",
            candidates = listOf(candidate("Boards Of Canada - Geogaddi", rank = 0, catalogNumber = "SOME-OTHER-CATNO")),
            tagCatalogNumber = "WARPCD177",
        )

        // The title is already an exact normalized match on its own merits
        // -- a non-matching catno must not disturb that.
        assertEquals(1.0, scored[0].relevance, 0.0001)
        assertTrue(scored[0].isExactMatch)
    }

    @Test
    fun `a null tagCatalogNumber never crashes and never fabricates a match`() {
        val scored = DiscogsMatchEngine.scoreCandidates(
            queryArtist = "Artist",
            queryAlbum = "Album",
            candidates = listOf(candidate("Unrelated", rank = 0, catalogNumber = "ANY-CATNO")),
            tagCatalogNumber = null,
        )

        assertFalse(scored[0].isExactMatch)
    }

    @Test
    fun `an exact year match is a soft boost, never enough alone to reach isExactMatch`() {
        val unboosted = DiscogsMatchEngine.scoreCandidates(
            queryArtist = "Artist",
            queryAlbum = "Album",
            candidates = listOf(candidate("Unrelated Title", rank = 0, year = "2002")),
        )
        val boosted = DiscogsMatchEngine.scoreCandidates(
            queryArtist = "Artist",
            queryAlbum = "Album",
            candidates = listOf(candidate("Unrelated Title", rank = 0, year = "2002")),
            tagYear = "2002",
        )

        assertTrue(
            "an exact year match must raise relevance above the unboosted baseline",
            boosted[0].relevance > unboosted[0].relevance,
        )
        assertFalse("a year match alone must never flip isExactMatch", boosted[0].isExactMatch)
    }

    @Test
    fun `a near year match -- within the proximity window -- is a smaller soft boost than an exact year match`() {
        val exact = DiscogsMatchEngine.scoreCandidates(
            queryArtist = "Artist",
            queryAlbum = "Album",
            candidates = listOf(candidate("Unrelated Title", rank = 0, year = "2002")),
            tagYear = "2002",
        )
        val near = DiscogsMatchEngine.scoreCandidates(
            queryArtist = "Artist",
            queryAlbum = "Album",
            candidates = listOf(candidate("Unrelated Title", rank = 0, year = "2003")),
            tagYear = "2002",
        )
        val unboosted = DiscogsMatchEngine.scoreCandidates(
            queryArtist = "Artist",
            queryAlbum = "Album",
            candidates = listOf(candidate("Unrelated Title", rank = 0, year = "2003")),
        )

        assertTrue(near[0].relevance > unboosted[0].relevance)
        assertTrue(exact[0].relevance > near[0].relevance)
    }

    @Test
    fun `a year far outside the proximity window earns no boost at all`() {
        val unboosted = DiscogsMatchEngine.scoreCandidates(
            queryArtist = "Artist",
            queryAlbum = "Album",
            candidates = listOf(candidate("Unrelated Title", rank = 0, year = "1990")),
        )
        val farYear = DiscogsMatchEngine.scoreCandidates(
            queryArtist = "Artist",
            queryAlbum = "Album",
            candidates = listOf(candidate("Unrelated Title", rank = 0, year = "1990")),
            tagYear = "2020",
        )

        assertEquals(unboosted[0].relevance, farYear[0].relevance, 0.0001)
    }

    @Test
    fun `a candidate failing every soft signal still survives -- FC-2, never filtered to zero results`() {
        val scored = DiscogsMatchEngine.scoreCandidates(
            queryArtist = "Boards of Canada",
            queryAlbum = "Geogaddi",
            candidates = listOf(candidate("Completely Unrelated Release", rank = 4, catalogNumber = "NO-MATCH", year = "1975")),
            tagCatalogNumber = "WARPCD177",
            tagYear = "2002",
        )

        assertEquals(1, scored.size)
        assertFalse(scored[0].isExactMatch)
    }

    // =========================================================================
    // applyResolveBoost — RESOLVE-stage soft boosts (format + confirmed
    // track-title), additive on top of an already SEARCH-scored candidate.
    // =========================================================================

    @Test
    fun `a confirmed track-title match soft-boosts relevance without touching isExactMatch`() {
        val boosted = DiscogsMatchEngine.applyResolveBoost(
            baseRelevance = 0.5,
            baseIsExactMatch = false,
            songMedia = null,
            candidateMedia = null,
            trackTitleConfidentlyMatched = true,
        )

        assertTrue(boosted.relevance > 0.5)
        assertFalse(boosted.isExactMatch)
    }

    @Test
    fun `a matching format substring soft-boosts relevance`() {
        val boosted = DiscogsMatchEngine.applyResolveBoost(
            baseRelevance = 0.5,
            baseIsExactMatch = false,
            songMedia = "CD",
            candidateMedia = "CD (Album)",
            trackTitleConfidentlyMatched = false,
        )

        assertTrue(boosted.relevance > 0.5)
    }

    @Test
    fun `a non-matching format never lowers relevance`() {
        val boosted = DiscogsMatchEngine.applyResolveBoost(
            baseRelevance = 0.5,
            baseIsExactMatch = false,
            songMedia = "Vinyl",
            candidateMedia = "CD (Album)",
            trackTitleConfidentlyMatched = false,
        )

        assertEquals(0.5, boosted.relevance, 0.0001)
    }

    @Test
    fun `applyResolveBoost never exceeds 1_0 and preserves an already-exact baseIsExactMatch`() {
        val boosted = DiscogsMatchEngine.applyResolveBoost(
            baseRelevance = 1.0,
            baseIsExactMatch = true,
            songMedia = "CD",
            candidateMedia = "CD (Album)",
            trackTitleConfidentlyMatched = true,
        )

        assertEquals(1.0, boosted.relevance, 0.0001)
        assertTrue(boosted.isExactMatch)
    }

    @Test
    fun `applyResolveBoost with no signals at all leaves the base score untouched`() {
        val boosted = DiscogsMatchEngine.applyResolveBoost(
            baseRelevance = 0.42,
            baseIsExactMatch = false,
            songMedia = null,
            candidateMedia = null,
            trackTitleConfidentlyMatched = false,
        )

        assertEquals(0.42, boosted.relevance, 0.0001)
        assertFalse(boosted.isExactMatch)
    }

    // =========================================================================
    // normalizeCredits — Rite of the Full Concordance, Gate 3, FC-INV-4
    // (curated role allow-list) + campaign §2.6 (release/track scoping).
    // =========================================================================

    private fun extraArtist(name: String, role: String, tracks: String = "") =
        DiscogsExtraArtistEntry(name = name, role = role, tracks = tracks)

    @Test
    fun `a role NOT on the curated allow-list is silently dropped -- FC-INV-4, never a blind dump`() {
        val credits = DiscogsMatchEngine.normalizeCredits(
            listOf(extraArtist("Some Designer", "Design"), extraArtist("Some Photographer", "Photography By")),
            matchedTrackPosition = null,
        )
        assertTrue(credits.isEmpty())
    }

    @Test
    fun `each curated role maps to its own bucket`() {
        val credits = DiscogsMatchEngine.normalizeCredits(
            listOf(
                extraArtist("A Composer", "Written-By"),
                extraArtist("A Producer", "Producer"),
                extraArtist("An Engineer", "Engineer"),
                extraArtist("A Mixer", "Mixed By"),
            ),
            matchedTrackPosition = null,
        )
        assertEquals(listOf("A Composer"), credits[DiscogsCreditRole.COMPOSER])
        assertEquals(listOf("A Producer"), credits[DiscogsCreditRole.PRODUCER])
        assertEquals(listOf("An Engineer"), credits[DiscogsCreditRole.ENGINEER])
        assertEquals(listOf("A Mixer"), credits[DiscogsCreditRole.MIXER])
    }

    @Test
    fun `role matching is case-insensitive and trims whitespace`() {
        val credits = DiscogsMatchEngine.normalizeCredits(
            listOf(extraArtist("A Producer", "  PRODUCER  ")),
            matchedTrackPosition = null,
        )
        assertEquals(listOf("A Producer"), credits[DiscogsCreditRole.PRODUCER])
    }

    @Test
    fun `Mastered By is deliberately NOT mapped to ENGINEER -- distinct post-production role, never conflated`() {
        val credits = DiscogsMatchEngine.normalizeCredits(
            listOf(extraArtist("A Masterer", "Mastered By")),
            matchedTrackPosition = null,
        )
        assertTrue(credits.isEmpty())
    }

    @Test
    fun `a release-wide credit -- blank tracks -- is always in scope, with or without a confident track match`() {
        val entries = listOf(extraArtist("A Producer", "Producer", tracks = ""))
        assertEquals(listOf("A Producer"), DiscogsMatchEngine.normalizeCredits(entries, matchedTrackPosition = null)[DiscogsCreditRole.PRODUCER])
        assertEquals(listOf("A Producer"), DiscogsMatchEngine.normalizeCredits(entries, matchedTrackPosition = "3")[DiscogsCreditRole.PRODUCER])
    }

    @Test
    fun `a track-scoped credit is excluded when there is no confident track match to test scope against -- never guessed`() {
        val credits = DiscogsMatchEngine.normalizeCredits(
            listOf(extraArtist("A Mixer", "Mixed By", tracks = "3")),
            matchedTrackPosition = null,
        )
        assertTrue(credits.isEmpty())
    }

    @Test
    fun `a track-scoped credit is included when the matched track's own position is named in tracks`() {
        val credits = DiscogsMatchEngine.normalizeCredits(
            listOf(extraArtist("A Mixer", "Mixed By", tracks = "3")),
            matchedTrackPosition = "3",
        )
        assertEquals(listOf("A Mixer"), credits[DiscogsCreditRole.MIXER])
    }

    @Test
    fun `a track-scoped credit is excluded when the matched track's position is NOT named in tracks`() {
        val credits = DiscogsMatchEngine.normalizeCredits(
            listOf(extraArtist("A Mixer", "Mixed By", tracks = "5, 6")),
            matchedTrackPosition = "3",
        )
        assertTrue(credits.isEmpty())
    }

    @Test
    fun `a track-scoped credit matches via comma-separated token membership, verbatim string form`() {
        val credits = DiscogsMatchEngine.normalizeCredits(
            listOf(extraArtist("A Mixer", "Mixed By", tracks = "1, 3, 5")),
            matchedTrackPosition = "3",
        )
        assertEquals(listOf("A Mixer"), credits[DiscogsCreditRole.MIXER])
    }

    @Test
    fun `a track-scoped credit matches via parsed disc-track equivalence, not just string equality`() {
        // "A3" (vinyl side A, track 3) and "1-3" (disc 1, track 3) both parse
        // to the SAME DiscogsTrackPosition(discNumber=1, trackNumber=3) --
        // the credit should be considered in-scope even though the two
        // strings are not byte-identical.
        val credits = DiscogsMatchEngine.normalizeCredits(
            listOf(extraArtist("A Mixer", "Mixed By", tracks = "A3")),
            matchedTrackPosition = "1-3",
        )
        assertEquals(listOf("A Mixer"), credits[DiscogsCreditRole.MIXER])
    }

    @Test
    fun `duplicate names within one bucket are folded to one entry, first-occurrence order preserved`() {
        val credits = DiscogsMatchEngine.normalizeCredits(
            listOf(
                extraArtist("Same Name", "Producer"),
                extraArtist("Other Name", "Co-producer"),
                extraArtist("Same Name", "Executive Producer"),
            ),
            matchedTrackPosition = null,
        )
        assertEquals(listOf("Same Name", "Other Name"), credits[DiscogsCreditRole.PRODUCER])
    }

    @Test
    fun `an empty extraArtists list returns an empty map, never crashes`() {
        assertTrue(DiscogsMatchEngine.normalizeCredits(emptyList(), matchedTrackPosition = "3").isEmpty())
    }
}
