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
import kotlin.math.max

/**
 * Pure match/confidence engine.
 *
 * **Discogs' `/database/search` returns NO numeric relevance score** (unlike
 * AcoustID's own `score`, [com.voxmachinaaudio.player.data.enrichment.network.AcoustIdLookupResult.Matched.score]).
 * A text match is inherently more ambiguous than a fingerprint (Charter §I.1):
 * the review UI MUST surface a match-quality signal before the listener
 * ratifies, never present a bare candidate as if identity were certain. This
 * object derives that signal LOCALLY from two components Discogs' response
 * DOES carry:
 *
 * 1. **Ordinal position** ([DiscogsSearchCandidate.rank]) — Discogs' own
 *    search relevance ordering, decaying gently per position (never zero —
 *    a low-ranked candidate is still a candidate, not worthless).
 * 2. **Exact-vs-fuzzy string similarity** — a normalized token-Jaccard
 *    comparison between the query artist/album and the candidate's own
 *    composite title, with an EXACT-match short-circuit that reports
 *    [ScoredDiscogsCandidate.isExactMatch] independent of the blended
 *    [ScoredDiscogsCandidate.relevance] number — a reviewer can see "this
 *    looked exact" even where the blended score alone might read ambiguously.
 *
 * **Deliberately NOT a ranker that reorders candidates** — mirrors
 * [com.voxmachinaaudio.player.data.enrichment.network.ReleaseCandidate]'s
 * own no-ranking posture (that class's own class KDoc): this
 * engine ANNOTATES Discogs' own response order with a relevance number, it
 * does not sort or filter candidates by it. [scoreCandidates] returns scores
 * in the SAME order [candidates] was supplied, one-to-one.
 */
object DiscogsMatchEngine {

    /** Weight given to the ordinal-position component of the blended
     *  [ScoredDiscogsCandidate.relevance]. The remainder ([FUZZY_WEIGHT])
     *  goes to the string-similarity component — deliberately weighted
     *  toward the text match itself (the stronger of the two available
     *  signals) rather than Discogs' own opaque ordering. */
    private const val ORDINAL_WEIGHT = 0.4

    /** [ORDINAL_WEIGHT]'s complement — the two weights sum to 1.0 so the
     *  blended [ScoredDiscogsCandidate.relevance] stays within `[0.0, 1.0]`
     *  whenever both components already are. */
    private const val FUZZY_WEIGHT = 0.6

    /** Per-rank decay applied to the ordinal component — rank 0 scores
     *  `1.0`, rank 1 scores `0.85`, ... floored at [ORDINAL_FLOOR] so a
     *  deep-ranked candidate is never treated as zero-signal. */
    private const val ORDINAL_DECAY_PER_RANK = 0.15

    /** Floor on the ordinal component — a candidate is still a genuine
     *  Discogs search hit no matter how far down the list, never fully
     *  discounted. */
    private const val ORDINAL_FLOOR = 0.1

    /** Soft boost applied when [tagYear] and a candidate's own search-result
         *  [DiscogsSearchCandidate.year] agree EXACTLY. Never
         *  applied to an already-exact-title candidate (already at the `1.0`
         *  ceiling; a boost there would be a no-op anyway, coerced away). */
    private const val YEAR_EXACT_BOOST = 0.1

    /** Soft boost for a NEAR (not exact) year match, within
     *  [YEAR_PROXIMITY_WINDOW_YEARS] — a reissue/repress a year or two off
     *  the tagged year is still meaningfully more likely to be the right
     *  release than a candidate with no year signal at all, without being
     *  as strong a signal as an exact year match. */
    private const val YEAR_PROXIMITY_BOOST = 0.05

    /** `+/-` window (inclusive) for [YEAR_PROXIMITY_BOOST] — wide enough to
     *  catch a common reissue/repress drift, narrow enough that a
     *  wrong-decade candidate earns nothing. */
    private const val YEAR_PROXIMITY_WINDOW_YEARS = 2

    /** RESOLVE-stage soft boost for a confirmed format match — see
     *  [applyResolveBoost]. */
    private const val FORMAT_MATCH_BOOST = 0.05

    /** RESOLVE-stage soft boost for a confidently-matched track title (per
     *  [com.voxmachinaaudio.player.data.enrichment.discogs.DiscogsTrackMatcher.match]) —
     *  see [applyResolveBoost]. Weighted above [FORMAT_MATCH_BOOST]: a
     *  confirmed track-title match is a stronger per-song identity signal
     *  than a format string agreeing. */
    private const val TRACK_TITLE_MATCH_BOOST = 0.1

    /**
         * Score every candidate in [candidates] against the query tags
         * [queryArtist]/[queryAlbum] (existing song tags — text keys
         * only), one [ScoredDiscogsCandidate] per input candidate, same order.
         *
         * [tagCatalogNumber]/[tagYear] are ADDITIONAL, OPTIONAL local
         * priority-scoring inputs, never search filters (the candidate SET is
         * already decided at the mandatory
         * [com.voxmachinaaudio.player.data.enrichment.network.DiscogsApiClient.search]
         * call one layer up — this function only ever reorders/tiers the
         * candidates it's handed). `null`/absent on either
         * side is a genuine no-signal (never a fabricated non-match penalty):
         *
         * - **[tagCatalogNumber] == a candidate's own [DiscogsSearchCandidate.catalogNumber]
         *   (case/whitespace-insensitive)** — a HARD boost straight to `1.0`
         *   relevance AND `isExactMatch = true` (catalog numbers are Discogs'
         *   own precision key — a catno match is as
         *   strong a signal as this engine's own title-normalization exact
         *   match).
         * - **[tagYear] vs. the candidate's own year** — a SOFT boost only
         *   ([YEAR_EXACT_BOOST]/[YEAR_PROXIMITY_BOOST]), additive on top of the
         *   existing ordinal+fuzzy blend, coerced back into `[0.0, 1.0]`; never
         *   applied when the title match is already exact (nothing left to
         *   boost) and never capable of PROMOTING a candidate to
         *   [isExactMatch] on its own.
         *
         * **Year-proximity is scored ONLY at
         * this SEARCH stage, deliberately never re-scored at
         * [DiscogsFetchStage.RESOLVE].** Discogs' `/database/search` response
         * already carries each candidate's own `year` ([DiscogsSearchCandidate.year]),
         * so every candidate this function scores already has the input it
         * needs. [applyResolveBoost] (the RESOLVE-stage sibling) only ever
         * re-scores the SINGLE already-selected top candidate — a year boost
         * applied there could never affect which candidate got selected in the
         * first place (selection already happened, at SEARCH), so adding one
         * would be a no-op-in-effect, not a missing feature.
         */
    fun scoreCandidates(
        queryArtist: String,
        queryAlbum: String,
        candidates: List<DiscogsSearchCandidate>,
        tagCatalogNumber: String? = null,
        tagYear: String? = null,
    ): List<ScoredDiscogsCandidate> {
        val queryNormalized = DiscogsTextSimilarity.normalize("$queryArtist $queryAlbum")
        val tagCatalogNumberNormalized = normalizeCatalogNumber(tagCatalogNumber)
        val tagYearInt = tagYear?.trim()?.toIntOrNull()
        return candidates.map { candidate ->
            val candidateNormalized = DiscogsTextSimilarity.normalize(candidate.title.orEmpty())
            val exactTitle = queryNormalized.isNotEmpty() && queryNormalized == candidateNormalized
            val similarity = if (exactTitle) 1.0 else DiscogsTextSimilarity.tokenJaccardSimilarity(queryNormalized, candidateNormalized)
            val ordinalComponent = max(ORDINAL_FLOOR, 1.0 - candidate.rank * ORDINAL_DECAY_PER_RANK)
            var relevance = if (exactTitle) {
                1.0
            } else {
                (ordinalComponent * ORDINAL_WEIGHT + similarity * FUZZY_WEIGHT).coerceIn(0.0, 1.0)
            }
            if (!exactTitle && tagYearInt != null) {
                val candidateYearInt = candidate.year?.trim()?.toIntOrNull()
                if (candidateYearInt != null) {
                    val yearDelta = kotlin.math.abs(tagYearInt - candidateYearInt)
                    val yearBoost = when {
                        yearDelta == 0 -> YEAR_EXACT_BOOST
                        yearDelta <= YEAR_PROXIMITY_WINDOW_YEARS -> YEAR_PROXIMITY_BOOST
                        else -> 0.0
                    }
                    relevance = (relevance + yearBoost).coerceIn(0.0, 1.0)
                }
            }
            val catnoMatch = tagCatalogNumberNormalized != null &&
                tagCatalogNumberNormalized == normalizeCatalogNumber(candidate.catalogNumber)
            val isExact = exactTitle || catnoMatch
            if (catnoMatch) relevance = 1.0
            ScoredDiscogsCandidate(candidate = candidate, relevance = relevance, isExactMatch = isExact)
        }
    }

    /** Case/whitespace-insensitive catalog-number comparison key — `null`
     *  for a blank/absent value (a genuine no-signal, never compared as an
     *  empty-string "match"). */
    private fun normalizeCatalogNumber(value: String?): String? =
        value?.trim()?.uppercase()?.replace(Regex("\\s+"), "")?.takeIf { it.isNotEmpty() }

    /**
         * **RESOLVE-stage soft boost.**
         * Folds format + confirmed track-title agreement onto an already
         * SEARCH-scored candidate's [baseRelevance]/[baseIsExactMatch], additive
         * ONLY (never removes/downgrades a candidate, never flips
         * [baseIsExactMatch] false->true or vice versa on its own; only [scoreCandidates]'s
         * own catno hard boost ever sets [DiscogsResolveBoost.isExactMatch]).
         * Called once, at [DiscogsFetchStage.RESOLVE], after the SAME
         * `/releases/{id}` fetch that resolved catalog/genre/style has also run
         * [com.voxmachinaaudio.player.data.enrichment.discogs.DiscogsTrackMatcher.match]
         * against its own `tracklist[]` — no extra network call.
         *
         * - **[songMedia] vs. [candidateMedia]** — a soft [FORMAT_MATCH_BOOST]
         *   when the tagged media string is found (case/diacritic-insensitive
         *   substring, via [DiscogsTextSimilarity.normalize]) inside the
         *   candidate's own resolved format string (e.g. tag `"CD"` inside
         *   Discogs' own `"CD (Album)"`). `null`/blank on either side is a
         *   genuine no-signal, never a mismatch penalty.
         * - **[trackTitleConfidentlyMatched]** — a soft [TRACK_TITLE_MATCH_BOOST]
         *   when [com.voxmachinaaudio.player.data.enrichment.discogs.DiscogsTrackMatcher.match]
         *   already returned non-null for this song against this candidate's
         *   own tracklist (the caller's own fidelity-guardrail verdict; this
         *   function never re-derives it).
         */
    fun applyResolveBoost(
        baseRelevance: Double,
        baseIsExactMatch: Boolean,
        songMedia: String?,
        candidateMedia: String?,
        trackTitleConfidentlyMatched: Boolean,
    ): DiscogsResolveBoost {
        var relevance = baseRelevance
        val songMediaNormalized = songMedia?.let(DiscogsTextSimilarity::normalize)?.takeIf { it.isNotEmpty() }
        val candidateMediaNormalized = candidateMedia?.let(DiscogsTextSimilarity::normalize)?.takeIf { it.isNotEmpty() }
        if (songMediaNormalized != null && candidateMediaNormalized != null && candidateMediaNormalized.contains(songMediaNormalized)) {
            relevance = (relevance + FORMAT_MATCH_BOOST).coerceIn(0.0, 1.0)
        }
        if (trackTitleConfidentlyMatched) {
            relevance = (relevance + TRACK_TITLE_MATCH_BOOST).coerceIn(0.0, 1.0)
        }
        return DiscogsResolveBoost(relevance = relevance, isExactMatch = baseIsExactMatch)
    }

    /**
         * Normalizes [extraArtists] into role-bucketed credited-name lists
         * (curated roles only; release-vs-track scoping). Each [DiscogsExtraArtistEntry]
         * whose [DiscogsExtraArtistEntry.role] is not on [CREDIT_ROLE_ALLOW_LIST]
         * is dropped outright. Scoping (`extraartists[].tracks`):
         *
         *  - **Blank `tracks`** — a release-wide credit, always in scope.
         *  - **Non-blank `tracks`, [matchedTrackPosition] `null`** — this song has
         *    no CONFIDENT tracklist match ([DiscogsTrackMatcher.match] refused
         *    it) to test scope against; the credit is EXCLUDED, never guessed at
         *    (mirrors [DiscogsTrackMatcher]'s own "wrong is worse than missing"
         *    posture).
         *  - **Non-blank `tracks`, [matchedTrackPosition] present** — included
         *    only when [creditTracksFieldIncludesPosition] confirms the matched
         *    track's OWN position string is named within `tracks` — never a
         *    fuzzy/partial match.
         *
         * A name appearing more than once for the same bucket (rare, but Discogs
         * data is not deduplicated) is folded to one entry, first-occurrence
         * order preserved — callers join the returned lists with `"; "`
         * (the multi-value on-disk convention) to produce the
         * final tag value.
         */
    fun normalizeCredits(
        extraArtists: List<DiscogsExtraArtistEntry>,
        matchedTrackPosition: String?,
    ): Map<DiscogsCreditRole, List<String>> {
        if (extraArtists.isEmpty()) return emptyMap()
        val matchedPositionTrimmed = matchedTrackPosition?.trim()?.takeIf { it.isNotEmpty() }
        val byRole = linkedMapOf<DiscogsCreditRole, MutableList<String>>()
        for (entry in extraArtists) {
            val role = CREDIT_ROLE_ALLOW_LIST[entry.role.trim().lowercase()] ?: continue
            val tracksField = entry.tracks.trim()
            val inScope = when {
                tracksField.isEmpty() -> true
                matchedPositionTrimmed == null -> false
                else -> creditTracksFieldIncludesPosition(tracksField, matchedPositionTrimmed)
            }
            if (!inScope) continue
            val name = entry.name.trim()
            if (name.isEmpty()) continue
            val list = byRole.getOrPut(role) { mutableListOf() }
            if (name !in list) list += name
        }
        return byRole
    }

    /**
         * Conservative membership test — [tracksField] (Discogs' own free-text
         * `extraartists[].tracks`, comma/semicolon-separated tokens) is scanned
         * for a token that names [position] either verbatim (case-insensitive)
         * or, when BOTH parse via [DiscogsTrackPositionParser], to the identical
         * disc/track pair. Never a partial/fuzzy match — an unparseable or
         * ambiguous token is simply not a match, per the "wrong is worse than
         * missing" posture (mirrors [DiscogsTrackMatcher]'s own
         * refusal discipline).
         */
    private fun creditTracksFieldIncludesPosition(tracksField: String, position: String): Boolean {
        val positionParsed = DiscogsTrackPositionParser.parse(position)
        val tokens = tracksField.split(",", ";").map(String::trim).filter(String::isNotEmpty)
        return tokens.any { token ->
            token.equals(position, ignoreCase = true) ||
                (positionParsed != null && DiscogsTrackPositionParser.parse(token) == positionParsed)
        }
    }
}

/**
 * One [DiscogsSearchCandidate] annotated with [DiscogsMatchEngine]'s own
 * derived match-quality signal. [relevance] is `[0.0, 1.0]`,
 * NEVER a server-supplied score (class KDoc); [isExactMatch] is the
 * "exact-vs-fuzzy flag", independent of the blended
 * [relevance] number.
 */
data class ScoredDiscogsCandidate(
    val candidate: DiscogsSearchCandidate,
    val relevance: Double,
    val isExactMatch: Boolean,
)

/** [DiscogsMatchEngine.applyResolveBoost]'s own return shape — the SAME
 *  `(relevance, isExactMatch)` pair [ScoredDiscogsCandidate] carries, kept a
 *  separate small type rather than reusing [ScoredDiscogsCandidate] itself
 *  (that class also carries the full [DiscogsSearchCandidate], which
 *  [DiscogsMatchEngine.applyResolveBoost]'s own caller — already holding the
 *  persisted [DiscogsCandidateEntity] row — has no need to re-thread). */
data class DiscogsResolveBoost(
    val relevance: Double,
    val isExactMatch: Boolean,
)

/**
 * The four credit buckets written. [COMPOSER] wires into the EXISTING shared
 * `EnrichmentField.COMPOSER` row — this bucket exists here only to carry the
 * Discogs-sourced value up to that row, never a second field/code/native row.
 */
enum class DiscogsCreditRole { COMPOSER, PRODUCER, ENGINEER, MIXER }

/**
 * **The curated `extraartists[].role` free-text allow-list.**
 * EXHAUSTIVE of what is ever written — every other Discogs credit
 * role (Mastered By, Design, Photography, Liner Notes, Lacquer Cut, ...) is
 * silently dropped, deliberately, never a blind dump of every credited name
 * on a release. Lowercase, trimmed keys — [DiscogsMatchEngine.normalizeCredits]
 * normalizes the incoming free text the same way before lookup. **"Mastered
 * By" is deliberately NOT mapped to [DiscogsCreditRole.ENGINEER]** — mastering
 * is a distinct post-production role from tracking/mixing engineering, and
 * conflating them would misattribute a credit; only "Engineer"/"Recorded By"
 * map to ENGINEER.
 */
private val CREDIT_ROLE_ALLOW_LIST: Map<String, DiscogsCreditRole> = mapOf(
    "written-by" to DiscogsCreditRole.COMPOSER,
    "composed by" to DiscogsCreditRole.COMPOSER,
    "music by" to DiscogsCreditRole.COMPOSER,
    "producer" to DiscogsCreditRole.PRODUCER,
    "co-producer" to DiscogsCreditRole.PRODUCER,
    "executive producer" to DiscogsCreditRole.PRODUCER,
    "engineer" to DiscogsCreditRole.ENGINEER,
    "recorded by" to DiscogsCreditRole.ENGINEER,
    "mixed by" to DiscogsCreditRole.MIXER,
)
