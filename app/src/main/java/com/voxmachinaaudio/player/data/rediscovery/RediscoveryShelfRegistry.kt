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

package com.voxmachinaaudio.player.data.rediscovery

import com.voxmachinaaudio.player.data.rediscovery.copy.RediscoveryAuguryCopy

/**
 * Registry of all active [RediscoveryShelfRule] definitions.
 *
 * The 8 card rules are constructed with concrete [TypedParams]
 * derived from the [Rollups] context, so [all] takes the rollup snapshot and active chunk.
 *
 * The static [allSlugs] function remains the target of [AuguryShelfSlugsTest] — it returns
 * the slug set without requiring a rollup context.
 *
 * Forward-compat invariant (AuguryShelfSlugsTest): every registered slug MUST reside
 * in [AuguryShelfSlugs.ACTIVE_SLUGS] and MUST NOT appear in [AuguryShelfSlugs.RESERVED_CUT_SLUGS].
 *
 * VIBE PARAM NOTE: chunk_vibe and the_antiphon use [NoParams] for the VibeMatchScore
 * component in the static rule template. The materialization caller must
 * substitute the actual [com.voxmachinaaudio.player.data.rediscovery.signals.VibeParams]
 * determined from the chunk-level vibe match before invoking the scoring engine.
 * This is by design: the vibe is computed per-chunk per-materialization-run and cannot
 * be embedded in a static registry entry.
 */
public object RediscoveryShelfRegistry {

    /**
     * All 8 registered shelf rules, constructed with [TypedParams] from [rollups], [chunk],
     * and [dayKey].
     *
     * Returned in priority order (lower priority value claims first).
     *
     * [chunk] is the active chunk for CHUNK_TRANSITION cards; null for DAILY runs.
     * [dayKey] is the ISO-8601 date string (e.g. "2026-05-31") used by the_genre_codex to
     * rotate the target genre deterministically.
     *
     * Note: [AuguryShelfSlugsTest] calls the no-arg [all] overload below to test slug compliance;
     * it uses an empty [Rollups] context which produces rules with safe default params.
     *
     * the_fated is excluded from the result when rollups.fateRollup.topFateCountInLibrary < 2
     *.
     *
     * by_the_same_hand is excluded when rollups.topComposer30d is null or blank
     *.
     */
    public fun all(rollups: Rollups, chunk: Chunk? = null, dayKey: String = ""): List<RediscoveryShelfRule> {
        return listOfNotNull(
            chunkVibe(),
            theAntiphon(),
            theFated(rollups).takeIf { (rollups.fateRollup?.topFateCountInLibrary ?: 0) >= 2 },
            fromSameShelf(rollups),
            byTheSameHand(rollups).takeIf { !rollups.topComposer30d.isNullOrBlank() },
            lapsedBeloveds(rollups),
            theForgesWager(rollups),
            theGenreCodex(rollups, dayKey),
        )
    }

    /**
     * No-arg overload using empty [Rollups] context — used by slug-compliance tests.
     *
     * Returns all rules with default/empty params. Slug invariants (ACTIVE_SLUGS membership,
     * RESERVED_CUT_SLUGS exclusion) hold regardless of rollup context.
     * Note: the_fated and by_the_same_hand are excluded here because the empty Rollups has
     * no fateRollup and no topComposer30d. AuguryShelfSlugsTest must account for this.
     */
    public fun all(): List<RediscoveryShelfRule> = all(Rollups())

    /**
     * All registered slugs as a set — used by [AuguryShelfSlugsTest] without needing a rollup context.
     */
    public fun allSlugs(): Set<String> = AuguryShelfSlugs.ACTIVE_SLUGS

    /**
     * Per-slug refresh cadence, declared statically so the materializer reader can derive
     * the (slug, chunk-or-empty) pair list without consulting a [Rollups] context.
     *
     * The registry is the single source of truth for the slug+chunk pairs the reader queries,
     * so a card added to the registry is never silently dropped from the reader query.
     * [com.voxmachinaaudio.player.data.rediscovery.RediscoveryShelfRegistryTest]
     * asserts that every [AuguryShelfSlugs.ACTIVE_SLUGS] slug has an entry whose
     * value matches the rule function's own `refresh = ...` declaration.
     *
     * Why a static map rather than `all(Rollups()).map { it.slug to it.refresh }`:
     * the `all` overload filters `the_fated` (requires `topFateCountInLibrary >= 2`)
     * and `by_the_same_hand` (requires non-blank `topComposer30d`) based on rollup
     * state. Both are DAILY by declaration regardless of cohort presence, so this
     * map enumerates them unconditionally; the test verifies the declared values
     * match the rule functions at the source.
     */
    public val slugRefreshMap: Map<String, Refresh> = mapOf(
        AuguryShelfSlugs.CHUNK_VIBE to Refresh.CHUNK_TRANSITION,
        AuguryShelfSlugs.THE_ANTIPHON to Refresh.CHUNK_TRANSITION,
        AuguryShelfSlugs.THE_FATED to Refresh.DAILY,
        AuguryShelfSlugs.FROM_SAME_SHELF to Refresh.DAILY,
        AuguryShelfSlugs.BY_THE_SAME_HAND to Refresh.DAILY,
        AuguryShelfSlugs.LAPSED_BELOVEDS to Refresh.DAILY,
        AuguryShelfSlugs.THE_FORGES_WAGER to Refresh.DAILY,
        AuguryShelfSlugs.THE_GENRE_CODEX to Refresh.DAILY,
    )

    /**
     * Returns the slug+chunk-name pair list for the materializer reader, derived from
     * [slugRefreshMap] for the [currentChunk]. CHUNK_TRANSITION rules carry the chunk
     * name; DAILY rules carry the [com.voxmachinaaudio.player.data.rediscovery.schedule.CHUNK_SENTINEL_DAILY]
     * empty-string sentinel.
     */
    public fun slugChunkPairsForChunk(currentChunk: Chunk): List<Pair<String, String>> {
        val chunkName = currentChunk.name
        return slugRefreshMap.map { (slug, refresh) ->
            slug to if (refresh == Refresh.CHUNK_TRANSITION) chunkName else ""
        }
    }

    /**
     * chunk_vibe shelf rule.
     *
     * TwoTier: representative (heard, top 30) + discovery (unheard, top 70).
     * VibeMatchScore component uses [NoParams] here — see registry KDoc for vibe substitution
     * requirement at the materialization call site.
     *
     * Tiered minHitsFloor: representative >= 5, discovery >= 15 (load-bearing).
     * Asymmetric guards per tier: representative maxPerArtist=3/maxPerAlbum=2,
     * discovery maxPerArtist=2/maxPerAlbum=1.
     */
    private fun chunkVibe(): RediscoveryShelfRule = RediscoveryShelfRule(
        slug = AuguryShelfSlugs.CHUNK_VIBE,
        title = CHUNK_VIBE_TITLE_SENTINEL,
        priority = 10,
        outputKind = OutputKind.TRACKS,
        candidatePredicate = Predicate.AlwaysTrue,
        ordering = OrderingPolicy.TwoTier(
            representative = Partition(
                filter = PartitionFilter.WholeTrackPositive,
                components = listOf(
                    RediscoveryComponent(
                        signal = RediscoverySignalId.VIBE_MATCH_SCORE,
                        params = NoParams,
                        weight = 0.7,
                        floor = 0.4,
                    ),
                    RediscoveryComponent(
                        signal = RediscoverySignalId.RECENCY_WEIGHTED_REPLAY,
                        params = NoParams,
                        weight = 0.3,
                    ),
                ),
                guards = ShelfGuards(maxPerArtist = 3, maxPerAlbum = 2),
                minHitsFloor = 5,
                capShare = 30,
            ),
            discovery = Partition(
                filter = PartitionFilter.WholeTrackZero,
                components = listOf(
                    RediscoveryComponent(
                        signal = RediscoverySignalId.VIBE_MATCH_SCORE,
                        params = NoParams,
                        weight = 1.0,
                        floor = 0.55,
                    ),
                ),
                guards = ShelfGuards(maxPerArtist = 2, maxPerAlbum = 1),
                minHitsFloor = 15,
                capShare = 70,
            ),
        ),
        guards = ShelfGuards(),
        cap = 100,
        minHitsFloor = 20,
        refresh = Refresh.CHUNK_TRANSITION,
    )

    /**
     * the_antiphon shelf rule.
     *
     * Mirrors chunk_vibe with looser tiered floors (representative >= 3, discovery >= 12).
     * Secondary iconic vibe: must score >= 0.5; no gap requirement.
     * VibeMatchScore component uses [NoParams] — see registry KDoc for substitution requirement.
     */
    private fun theAntiphon(): RediscoveryShelfRule = RediscoveryShelfRule(
        slug = AuguryShelfSlugs.THE_ANTIPHON,
        title = RediscoveryAuguryCopy.Ceremonial.THE_ANTIPHON_TITLE,
        priority = 20,
        outputKind = OutputKind.TRACKS,
        candidatePredicate = Predicate.AlwaysTrue,
        ordering = OrderingPolicy.TwoTier(
            representative = Partition(
                filter = PartitionFilter.WholeTrackPositive,
                components = listOf(
                    RediscoveryComponent(
                        signal = RediscoverySignalId.VIBE_MATCH_SCORE,
                        params = NoParams,
                        weight = 0.7,
                        floor = 0.4,
                    ),
                    RediscoveryComponent(
                        signal = RediscoverySignalId.RECENCY_WEIGHTED_REPLAY,
                        params = NoParams,
                        weight = 0.3,
                    ),
                ),
                guards = ShelfGuards(maxPerArtist = 3, maxPerAlbum = 2),
                minHitsFloor = 3,
                capShare = 30,
            ),
            discovery = Partition(
                filter = PartitionFilter.WholeTrackZero,
                components = listOf(
                    RediscoveryComponent(
                        signal = RediscoverySignalId.VIBE_MATCH_SCORE,
                        params = NoParams,
                        weight = 1.0,
                        floor = 0.55,
                    ),
                ),
                guards = ShelfGuards(maxPerArtist = 2, maxPerAlbum = 1),
                minHitsFloor = 12,
                capShare = 70,
            ),
        ),
        guards = ShelfGuards(),
        cap = 100,
        minHitsFloor = 20,
        refresh = Refresh.CHUNK_TRANSITION,
    )

    /**
     * the_fated shelf rule.
     *
     * Single-tier Scored. FateCount weight=1.0. Guards: maxPerArtist=2, maxPerAlbum=2.
     * minHitsFloor=20. Card-level gate: rollups.fateRollup.topFateCountInLibrary >= 2.
     * When the gate fails (nil rollup or topFateCount < 2), the rule is excluded from [all].
     *
     * FateRollupParams: topFateCountInLibrary from rollups.fateRollup.
     */
    private fun theFated(rollups: Rollups): RediscoveryShelfRule {
        val topFateCount = rollups.fateRollup?.topFateCountInLibrary ?: 0
        return RediscoveryShelfRule(
            slug = AuguryShelfSlugs.THE_FATED,
            title = AuguryShelfSlugs.THE_FATED,
            priority = 25,
            outputKind = OutputKind.TRACKS,
            candidatePredicate = Predicate.AlwaysTrue,
            ordering = OrderingPolicy.Scored(
                components = listOf(
                    RediscoveryComponent(
                        signal = RediscoverySignalId.FATE_COUNT,
                        params = FateRollupParams(topFateCountInLibrary = topFateCount),
                        weight = 1.0,
                    ),
                ),
            ),
            guards = ShelfGuards(maxPerArtist = 2, maxPerAlbum = 2),
            cap = 100,
            minHitsFloor = 20,
            refresh = Refresh.DAILY,
        )
    }

    /**
     * from_same_shelf shelf rule.
     *
     * Structural ordering — no scoring components. Bypasses the score engine and sorts by
     * `(anchor_album_density DESC, trackNumber ASC)`. Per-album cap 10.
     *
     * Predicate: AlbumIdIn(top-10 anchor album ids) AND wholeTrackCount = 0.
     * Anchor album floor guard: albums with < 3 anchor tracks
     * are already excluded from anchorAlbumDensity by RollupProvider.buildAnchorAlbumDensity.
     */
    private fun fromSameShelf(rollups: Rollups): RediscoveryShelfRule {
        val anchorAlbumIds = rollups.anchorAlbumDensity?.anchorAlbumDensities?.keys ?: emptySet()
        return RediscoveryShelfRule(
            slug = AuguryShelfSlugs.FROM_SAME_SHELF,
            title = AuguryShelfSlugs.FROM_SAME_SHELF,
            priority = 35,
            outputKind = OutputKind.TRACKS,
            candidatePredicate = Predicate.And(
                AlbumIdInSet(anchorAlbumIds),
                wholeTrackZero(),
            ),
            ordering = OrderingPolicy.Structural(
                orderBy = listOf(
                    StructuralOrderKey.AnchorAlbumDensityDesc,
                    StructuralOrderKey.TrackNumberAsc,
                ),
            ),
            guards = ShelfGuards(maxPerArtist = 3, maxPerAlbum = 10),
            cap = 100,
            minHitsFloor = 20,
            refresh = Refresh.DAILY,
        )
    }

    /**
     * by_the_same_hand shelf rule.
     *
     * ComposerMatch weight=0.7 floor=1.0 (no-op consistency carrier) +
     * UnderplayedBoost weight=0.3.
     * Guards: maxPerArtist=999 (composer ≈ artist often; loose), maxPerAlbum=2.
     * Predicate: top composer match AND wholeTrackCount = 0.
     */
    private fun byTheSameHand(rollups: Rollups): RediscoveryShelfRule {
        val topComposer = rollups.topComposer30d ?: ""
        return RediscoveryShelfRule(
            slug = AuguryShelfSlugs.BY_THE_SAME_HAND,
            title = AuguryShelfSlugs.BY_THE_SAME_HAND,
            priority = 45,
            outputKind = OutputKind.TRACKS,
            candidatePredicate = Predicate.And(
                ComposerMatchesPredicate(topComposer),
                wholeTrackZero(),
            ),
            ordering = OrderingPolicy.Scored(
                components = listOf(
                    RediscoveryComponent(
                        signal = RediscoverySignalId.COMPOSER_MATCH,
                        params = ComposerParams(topComposer),
                        weight = 0.7,
                        floor = 1.0,
                    ),
                    RediscoveryComponent(
                        signal = RediscoverySignalId.UNDERPLAYED_BOOST,
                        params = NoParams,
                        weight = 0.3,
                    ),
                ),
            ),
            guards = ShelfGuards(maxPerArtist = 999, maxPerAlbum = 2),
            cap = 100,
            minHitsFloor = 20,
            refresh = Refresh.DAILY,
        )
    }

    /**
     * lapsed_beloveds shelf rule.
     *
     * LapseDueness weight=0.7 (floor=0.0) + PastPeakDensity weight=0.3 floor=0.3.
     * Predicate: wholeTrackCount >= 3 AND daysSinceLastWholeTrack >= 30
     * AND maxDensityPast30dWindow >= 3.
     * Guards: maxPerArtist=2, maxPerAlbum=2.
     */
    private fun lapsedBeloveds(rollups: Rollups): RediscoveryShelfRule {
        val lapseThreshold = rollups.lapseAnchorThreshold ?: 1
        return RediscoveryShelfRule(
            slug = AuguryShelfSlugs.LAPSED_BELOVEDS,
            title = AuguryShelfSlugs.LAPSED_BELOVEDS,
            priority = 50,
            outputKind = OutputKind.TRACKS,
            candidatePredicate = Predicate.And(
                Predicate.And(
                    wholeTrackAtLeast(3),
                    DaysSinceLastWholeTrackGte(30),
                ),
                MaxDensityPast30dGte(3),
            ),
            ordering = OrderingPolicy.Scored(
                components = listOf(
                    RediscoveryComponent(
                        signal = RediscoverySignalId.LAPSE_DUENESS,
                        params = NoParams,
                        weight = 0.7,
                    ),
                    RediscoveryComponent(
                        signal = RediscoverySignalId.PAST_PEAK_DENSITY,
                        params = LapseAnchorParams(lapseAnchorThreshold = lapseThreshold),
                        weight = 0.3,
                        floor = 0.3,
                    ),
                ),
            ),
            guards = ShelfGuards(maxPerArtist = 2, maxPerAlbum = 2),
            cap = 100,
            minHitsFloor = 20,
            refresh = Refresh.DAILY,
        )
    }

    /**
     * the_forges_wager shelf rule.
     *
     * Single-tier Scored (NOT TwoTier).
     * All-discovery pool: wholeTrackCount = 0.
     *
     * AdjacencyOverlap weight=0.6 floor=0.3 + UnderplayedBoost weight=0.3 + RecencyFreshness weight=0.1.
     *
     * Predicate: wholeTrackCount = 0 AND WagerCrossGenreGuard.
     * The cross-genre guard (composer + genre = fail; composer + tempo/key = pass) is applied
     * at the in-memory predicate evaluation layer, not inside AdjacencyOverlapSignal.
     * AdjacencyOverlapSignal returns raw fractional overlap; the guard is a structural
     * filter declared here.
     */
    private fun theForgesWager(rollups: Rollups): RediscoveryShelfRule {
        val risingSignatures = rollups.risingFavorites ?: emptyList()
        return RediscoveryShelfRule(
            slug = AuguryShelfSlugs.THE_FORGES_WAGER,
            title = AuguryShelfSlugs.THE_FORGES_WAGER,
            priority = 55,
            outputKind = OutputKind.TRACKS,
            candidatePredicate = Predicate.And(
                wholeTrackZero(),
                WagerCrossGenreGuard(risingSignatures),
            ),
            ordering = OrderingPolicy.Scored(
                components = listOf(
                    RediscoveryComponent(
                        signal = RediscoverySignalId.ADJACENCY_OVERLAP,
                        params = RisingFavoritesParams(risingSignatures),
                        weight = 0.6,
                        floor = 0.3,
                    ),
                    RediscoveryComponent(
                        signal = RediscoverySignalId.UNDERPLAYED_BOOST,
                        params = NoParams,
                        weight = 0.3,
                    ),
                    RediscoveryComponent(
                        signal = RediscoverySignalId.RECENCY_FRESHNESS,
                        params = NoParams,
                        weight = 0.1,
                    ),
                ),
            ),
            guards = ShelfGuards(),
            cap = 100,
            minHitsFloor = 20,
            refresh = Refresh.DAILY,
        )
    }

    /**
     * the_genre_codex shelf rule.
     *
     * TwoTier: representative (heard + genre match, top 30) + discovery (unheard + genre match, top 70).
     * Genre rotated by (abs(dayKey.hashCode()) mod n) over topGenres30d list.
     *
     * The genre is chosen by [dayKey] rotation, not fixed at topGenres[0].
     *
     * Components: GenreMatchScore weight=0.5 floor=0.5 + UnderplayedBoost weight=0.3 +
     * RecencyFreshness weight=0.2.
     *
     * Tiered floors: representative >= 5, discovery >= 10 (values chosen to be
     * proportionally looser than chunk_vibe for the broadest-predicate card).
     *
     * TopGenres30d gate: if rollups.topGenres30d is null or empty, rule still registered but
     * predicate will match nothing (GenreCanonicalMatches with empty string returns 0 from signal).
     */
    private fun theGenreCodex(rollups: Rollups, dayKey: String): RediscoveryShelfRule {
        val topGenres = rollups.topGenres30d ?: emptyList()
        val n = topGenres.size
        // abs(Int.MIN_VALUE)
        // == Int.MIN_VALUE on the JVM (two's-complement overflow), producing a negative remainder
        // from the following modulo and an ArrayIndexOutOfBoundsException. Math.floorMod always
        // returns a non-negative remainder for positive divisor n, making this safe for all hashCode values.
        val idx = if (n == 0) 0 else Math.floorMod(dayKey.hashCode(), n)
        val rotatedGenre = if (n == 0) "" else topGenres[idx]

        return RediscoveryShelfRule(
            slug = AuguryShelfSlugs.THE_GENRE_CODEX,
            title = AuguryShelfSlugs.THE_GENRE_CODEX,
            priority = 70,
            outputKind = OutputKind.TRACKS,
            candidatePredicate = GenreCanonicalMatches(rotatedGenre),
            ordering = OrderingPolicy.TwoTier(
                representative = Partition(
                    filter = PartitionFilter.WholeTrackPositiveGenreMatch(rotatedGenre),
                    components = listOf(
                        RediscoveryComponent(
                            signal = RediscoverySignalId.GENRE_MATCH_SCORE,
                            params = GenreParams(rotatedTargetGenre = rotatedGenre),
                            weight = 0.5,
                            floor = 0.5,
                        ),
                        RediscoveryComponent(
                            signal = RediscoverySignalId.UNDERPLAYED_BOOST,
                            params = NoParams,
                            weight = 0.3,
                        ),
                        RediscoveryComponent(
                            signal = RediscoverySignalId.RECENCY_FRESHNESS,
                            params = NoParams,
                            weight = 0.2,
                        ),
                    ),
                    guards = ShelfGuards(maxPerArtist = 3, maxPerAlbum = 2),
                    minHitsFloor = 5,
                    capShare = 30,
                ),
                discovery = Partition(
                    filter = PartitionFilter.WholeTrackZeroGenreMatch(rotatedGenre),
                    components = listOf(
                        RediscoveryComponent(
                            signal = RediscoverySignalId.GENRE_MATCH_SCORE,
                            params = GenreParams(rotatedTargetGenre = rotatedGenre),
                            weight = 0.5,
                            floor = 0.5,
                        ),
                        RediscoveryComponent(
                            signal = RediscoverySignalId.UNDERPLAYED_BOOST,
                            params = NoParams,
                            weight = 0.3,
                        ),
                        RediscoveryComponent(
                            signal = RediscoverySignalId.RECENCY_FRESHNESS,
                            params = NoParams,
                            weight = 0.2,
                        ),
                    ),
                    guards = ShelfGuards(maxPerArtist = 2, maxPerAlbum = 1),
                    minHitsFloor = 10,
                    capShare = 70,
                ),
            ),
            guards = ShelfGuards(),
            cap = 100,
            minHitsFloor = 20,
            refresh = Refresh.DAILY,
        )
    }

    /**
     * Sentinel title for chunk_vibe — replaced at render time with the resolved VibeTitle.
     */
    private const val CHUNK_VIBE_TITLE_SENTINEL: String = "{VibeTitle}"
}
