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

import com.voxmachinaaudio.player.data.db.SongEntity

/**
 * Debug-observable trace record for one song's scoring run.
 *
 * Populated when the engine runs under a debug observer; null in production paths.
 * Mirrors the shelf_materialization_trace schema.
 */
public data class ScoringTrace(
    val songId: Long,
    val componentScores: Map<RediscoverySignalId, Double>,
    val fatigue: Double,
    val finalScore: Double,
    val dropReason: String?,
)

/**
 * Result of a single shelf scoring pass.
 *
 * [selected] is the post-fairness-select ordered list.
 * [hidden] is true when the selected count falls below the shelf's minHitsFloor.
 * [hiddenReason] describes why the shelf was hidden (null when not hidden).
 * [traces] is non-empty only when the engine is run with trace collection enabled.
 */
public data class ShelfScoringResult(
    val slug: String,
    val selected: List<ScoredEntry>,
    val hidden: Boolean,
    val hiddenReason: String?,
    val traces: List<ScoringTrace> = emptyList(),
)

/**
 * Scoring engine for the Rediscovery Augury surface.
 *
 * Handles all three [OrderingPolicy] variants: [OrderingPolicy.Scored] (single-tier
 * scoring), [OrderingPolicy.TwoTier] (representative + discovery), and
 * [OrderingPolicy.Structural] (bypass-scoring sort by declared keys).
 * All invariants are honoured here:
 *
 *  - Invariant 2: component weights stated per-rule; no global tuning table.
 *  - Invariant 3: floors are hard drops, not demotions.
 *  - Invariant 4: fatigue is a uniform post-score multiplier.
 *  - Invariant 5: fairness caps post-sort, never folded into score.
 *  - Invariant 7: selected count < minHitsFloor → hide.
 *  - Invariant 8: deterministic from inputs — no Date.now(), no Random() inside.
 *  - Invariant 9: mandatory secondary key song.id ASC.
 *  - Invariant 11: TwoTier capShare sum enforced by [RediscoveryShelfRule] init block.
 *
 * [signals]: map from [RediscoverySignalId] to the corresponding [RediscoverySignal]
 * implementation.
 *
 * [fatigueProvider]: function (songId, slug, dayKey) → List<String> of recent dayKeys
 * from shelf_appearances. The engine calls this once per candidate per shelf.
 *
 * [wholeTrackCountOf]: function (songId) → Int returning the number of whole-track plays
 * recorded for the given song. Used by [PartitionFilter] evaluation in TwoTier shelves.
 * Tests supply a synthetic lambda; production supplies `{ songId -> ctx.rollups.wholeTrackCount[songId] ?: 0 }`
 * or equivalent from the pre-computed RediscoveryContext rollups.
 *
 * [collectTraces]: when true, returns [ScoringTrace] entries in the result. For debug
 * builds only; production code passes false.
 */
public class RediscoveryScoringEngine(
    private val signals: Map<RediscoverySignalId, RediscoverySignal>,
    private val fatigueProvider: (songId: Long, slug: String, dayKey: String) -> List<String>,
    private val wholeTrackCountOf: (songId: Long) -> Int = { _ -> 0 },
    private val collectTraces: Boolean = false,
) {

    /**
     * Score [pool] against [rule] and return a [ShelfScoringResult].
     *
     * For [OrderingPolicy.Scored]: runs a single scoring pass over the pool.
     * For [OrderingPolicy.TwoTier]: runs two independent passes, each over the
     * pool filtered by the partition filter; concatenates representative + discovery.
     * Forfeit policy applies: unused capShare slots are not spilled.
     * For [OrderingPolicy.Structural]: bypasses scoring; applies [candidatePredicate],
     * sorts by declared [StructuralOrderKey] list, then applies [selectionGuards]
     * (per-album-cap, minHitsFloor).
     *
     * Fails fast with [IllegalArgumentException] if any component in the rule references
     * a signal ID not present in the [signals] map. This fires at call time, not construction time, because rules are per-call.
     * Structural rules have no components so the validation is a no-op for that variant.
     */
    public fun score(
        rule: RediscoveryShelfRule,
        pool: List<SongEntity>,
        ctx: RediscoveryContext,
    ): ShelfScoringResult {
        // Fail loud on unregistered signal IDs rather than silently skipping components. A
        // mis-registered signal degrades scoring with no observable signal; the caller must
        // register all signals the rule references.
        allComponents(rule.ordering).forEach { comp ->
            require(comp.signal in signals) {
                "Signal ${comp.signal} is not registered in the signals map. " +
                    "All components referenced by rule '${rule.slug}' must be wired. " +
                    "Registered: ${signals.keys}"
            }
        }

        // Apply candidatePredicate as an in-memory pre-filter before scoring. This is the
        // authoritative gate — without it every rule's predicate is a silent no-op on the
        // in-memory path, and tests that pre-filter pools manually would not notice.
        val candidatePool = pool.filter { rule.candidatePredicate.evaluate(it, ctx) }

        return when (val ordering = rule.ordering) {
            is OrderingPolicy.Scored -> scoreSingleTier(rule, candidatePool, ctx, ordering.components,
                rule.guards, rule.cap, rule.minHitsFloor, rule.slug)

            is OrderingPolicy.TwoTier -> scoreTwoTier(rule, candidatePool, ctx, ordering)

            // Bypass scoring for structural ordering.
            is OrderingPolicy.Structural -> scoreStructural(rule, candidatePool, ctx, ordering)
        }
    }

    private fun scoreSingleTier(
        rule: RediscoveryShelfRule,
        pool: List<SongEntity>,
        ctx: RediscoveryContext,
        components: List<RediscoveryComponent>,
        guards: ShelfGuards,
        cap: Int,
        minHitsFloor: Int,
        slug: String,
    ): ShelfScoringResult {
        val traces = mutableListOf<ScoringTrace>()
        val scored = mutableListOf<ScoredEntry>()

        for (song in pool) {
            val (entry, trace) = scoreSong(song, ctx, components, slug)
            if (trace != null) traces += trace
            if (entry != null) scored += entry
        }

        // Sort: finalScore DESC, song.id ASC (invariant 9).
        scored.sortWith(compareByDescending<ScoredEntry> { it.finalScore }.thenBy { it.song.id })

        val selected = rediscoveryGreedyFairSelect(scored, guards, cap)

        val hidden = selected.size < minHitsFloor
        return ShelfScoringResult(
            slug = rule.slug,
            selected = selected,
            hidden = hidden,
            hiddenReason = if (hidden) "selected=${selected.size} < minHitsFloor=$minHitsFloor" else null,
            traces = traces,
        )
    }

    private fun scoreTwoTier(
        rule: RediscoveryShelfRule,
        pool: List<SongEntity>,
        ctx: RediscoveryContext,
        ordering: OrderingPolicy.TwoTier,
    ): ShelfScoringResult {
        val rep = ordering.representative
        val disc = ordering.discovery

        val repPool = pool.filter { matchesPartitionFilter(it, rep.filter) }
        val discPool = pool.filter { matchesPartitionFilter(it, disc.filter) }

        val repResult = scoreSingleTier(rule, repPool, ctx, rep.components,
            rep.guards, rep.capShare, rep.minHitsFloor, rule.slug)
        if (repResult.hidden) {
            return ShelfScoringResult(
                slug = rule.slug,
                selected = emptyList(),
                hidden = true,
                hiddenReason = "representative tier hidden: ${repResult.hiddenReason}",
                traces = repResult.traces,
            )
        }

        val discResult = scoreSingleTier(rule, discPool, ctx, disc.components,
            disc.guards, disc.capShare, disc.minHitsFloor, rule.slug)
        if (discResult.hidden) {
            return ShelfScoringResult(
                slug = rule.slug,
                selected = emptyList(),
                hidden = true,
                hiddenReason = "discovery tier hidden: ${discResult.hiddenReason}",
                traces = repResult.traces + discResult.traces,
            )
        }

        // Concatenate: representative tier listed before discovery in render order.
        val combined = repResult.selected + discResult.selected
        return ShelfScoringResult(
            slug = rule.slug,
            selected = combined,
            hidden = false,
            hiddenReason = null,
            traces = repResult.traces + discResult.traces,
        )
    }

    /**
     * Structural ordering bypass path.
     *
     * Candidates in [pool] (already filtered by `candidatePredicate` at the [score] call
     * site) are sorted by [ordering.orderBy] keys in declaration order, then passed through
     * [rediscoveryGreedyFairSelect] with [rule.guards] and [rule.cap]. No score is computed;
     * [ScoredEntry.finalScore] is set to 0.0 as a sentinel for the non-scored path.
     *
     * Sort key semantics:
     *  - [StructuralOrderKey.AnchorAlbumDensityDesc]: descending by the album's anchor-track
     *    count from [ctx.rollups.anchorAlbumDensity]. Albums absent from the density map
     *    sort last (density 0).
     *  - [StructuralOrderKey.TrackNumberAsc]: ascending by [SongEntity.trackNumber]. Null
     *    track numbers sort last (treated as [Int.MAX_VALUE]).
     *
     * [rule.minHitsFloor] applies: if the surviving selected count is below the floor, the
     * result is hidden with a descriptive reason string.
     */
    private fun scoreStructural(
        rule: RediscoveryShelfRule,
        pool: List<SongEntity>,
        ctx: RediscoveryContext,
        ordering: OrderingPolicy.Structural,
    ): ShelfScoringResult {
        val densities: Map<Long, Int> =
            ctx.rollups.anchorAlbumDensity?.anchorAlbumDensities ?: emptyMap()

        // Build a compound comparator from the declared key list, in declaration order.
        // Mandatory final tiebreak: song.id ASC (invariant 9).
        val sorted = pool.sortedWith { a, b ->
            for (key in ordering.orderBy) {
                val cmp: Int = when (key) {
                    StructuralOrderKey.AnchorAlbumDensityDesc -> {
                        val da = densities.getOrDefault(a.albumId, 0)
                        val db = densities.getOrDefault(b.albumId, 0)
                        db.compareTo(da) // descending
                    }
                    StructuralOrderKey.TrackNumberAsc -> {
                        val ta = a.trackNumber ?: Int.MAX_VALUE
                        val tb = b.trackNumber ?: Int.MAX_VALUE
                        ta.compareTo(tb) // ascending
                    }
                }
                if (cmp != 0) return@sortedWith cmp
            }
            // Mandatory secondary tiebreak: song.id ASC (invariant 9).
            a.id.compareTo(b.id)
        }

        // Wrap as ScoredEntry with sentinel score 0.0 (no scoring in this path).
        val scoredEntries = sorted.map { ScoredEntry(song = it, finalScore = 0.0) }

        val selected = rediscoveryGreedyFairSelect(scoredEntries, rule.guards, rule.cap)

        val hidden = selected.size < rule.minHitsFloor
        return ShelfScoringResult(
            slug = rule.slug,
            selected = selected,
            hidden = hidden,
            hiddenReason = if (hidden) {
                "structural: selected=${selected.size} < minHitsFloor=${rule.minHitsFloor}"
            } else null,
        )
    }

    private fun scoreSong(
        song: SongEntity,
        ctx: RediscoveryContext,
        components: List<RediscoveryComponent>,
        slug: String,
    ): Pair<ScoredEntry?, ScoringTrace?> {
        val componentScores = mutableMapOf<RediscoverySignalId, Double>()
        var dropReason: String? = null

        for (comp in components) {
            // Null-guard is now defense-in-depth only; score() already validated at call entry.
            val signal = signals[comp.signal] ?: continue
            val raw = signal.evaluate(song, ctx, comp.params)
            componentScores[comp.signal] = raw
            // Invariant 3: floor is a hard drop.
            if (raw < comp.floor) {
                dropReason = "signal=${comp.signal} score=$raw < floor=${comp.floor}"
                break
            }
        }

        val fatigue: Double
        val finalScore: Double

        if (dropReason != null) {
            fatigue = 0.0
            finalScore = 0.0
        } else {
            // SUM composition only.
            val base = components.sumOf { comp ->
                comp.weight * (componentScores[comp.signal] ?: 0.0)
            }
            // Invariant 4: fatigue is a uniform post-score multiplier.
            val recentDayKeys = fatigueProvider(song.id, slug, ctx.dayKey)
            fatigue = rediscoveryFatigueDecay(recentDayKeys, ctx.dayKey)
            finalScore = base * fatigue
        }

        val trace = if (collectTraces) {
            ScoringTrace(
                songId = song.id,
                componentScores = componentScores,
                fatigue = fatigue,
                finalScore = finalScore,
                dropReason = dropReason,
            )
        } else null

        // Invariant: keep if finalScore > 0.
        val entry = if (dropReason == null && finalScore > 0.0) ScoredEntry(song, finalScore) else null
        return entry to trace
    }

    /**
     * Filters a song against a [PartitionFilter] using [wholeTrackCountOf].
     *
     * The lambda [wholeTrackCountOf] is injected at construction time (tests supply a
     * synthetic lambda; production wires the real rollup query).
     *
     * [PartitionFilter.WholeTrackPositive]: passes songs where wholeTrackCount > 0
     *   (representative tier — heard tracks).
     * [PartitionFilter.WholeTrackZero]: passes songs where wholeTrackCount == 0
     *   (discovery tier — unheard tracks).
     * [PartitionFilter.WholeTrackPositiveGenreMatch]: representative + genre must equal
     *   [PartitionFilter.WholeTrackPositiveGenreMatch.rotatedTargetGenre].
     * [PartitionFilter.WholeTrackZeroGenreMatch]: discovery + genre must equal
     *   [PartitionFilter.WholeTrackZeroGenreMatch.rotatedTargetGenre].
     */
    private fun matchesPartitionFilter(song: SongEntity, filter: PartitionFilter): Boolean =
        when (filter) {
            PartitionFilter.WholeTrackPositive -> wholeTrackCountOf(song.id) > 0
            PartitionFilter.WholeTrackZero -> wholeTrackCountOf(song.id) == 0
            is PartitionFilter.WholeTrackPositiveGenreMatch ->
                wholeTrackCountOf(song.id) > 0 && song.genre == filter.rotatedTargetGenre
            is PartitionFilter.WholeTrackZeroGenreMatch ->
                wholeTrackCountOf(song.id) == 0 && song.genre == filter.rotatedTargetGenre
        }

    /**
     * Extracts all [RediscoveryComponent] instances from an [OrderingPolicy], regardless
     * of tier shape. Used by [score] for upfront signal-registration validation.
     */
    private fun allComponents(ordering: OrderingPolicy): List<RediscoveryComponent> =
        when (ordering) {
            is OrderingPolicy.Scored -> ordering.components
            is OrderingPolicy.TwoTier ->
                ordering.representative.components + ordering.discovery.components
            // Structural declares no scoring components — nothing to validate at call entry.
            is OrderingPolicy.Structural -> emptyList()
        }
}
