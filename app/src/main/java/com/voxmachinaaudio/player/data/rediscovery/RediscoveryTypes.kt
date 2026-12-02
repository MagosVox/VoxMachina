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

import com.voxmachinaaudio.player.data.rediscovery.vibe.Vibe

/**
 * Refresh cadence for a shelf.
 *
 * DAILY shelves materialize at the 5am daily precompute.
 * CHUNK_TRANSITION shelves materialize on first foreground inside each chunk
 * boundary (lazy).
 */
public enum class Refresh { DAILY, CHUNK_TRANSITION }

/**
 * Output kind for a shelf.
 * TRACKS is the sole lawful value in this feature.
 */
public enum class OutputKind { TRACKS }

/**
 * Five time-of-day chunks. Device-local hours.
 *
 * DAWN 5–9, MORNING 9–12, DAY 12–18, EVENING 18–21, LATE 21–05.
 */
public enum class Chunk { DAWN, MORNING, DAY, EVENING, LATE }

/**
 * Fairness caps applied post-sort, never folded into score.
 *
 * Applied by [RediscoveryGreedyFairSelect] after finalScore ordering.
 */
public data class ShelfGuards(
    val maxPerArtist: Int = 3,
    val maxPerAlbum: Int = 2,
)

/**
 * A scored component inside a shelf rule.
 *
 * [floor] is a hard drop (not demotion). Any song whose
 * component score falls below this value is removed from the candidate pool entirely.
 */
public data class RediscoveryComponent(
    val signal: RediscoverySignalId,
    val params: TypedParams,
    val weight: Double,
    val floor: Double = 0.0,
)

/**
 * Marker interface for per-signal typed parameter records.
 *
 * Replaces Map<String, Any> to preserve type-safety at the engine boundary.
 * Each signal declares its own TypedParams subtype.
 */
public sealed interface TypedParams

/** No-op params for signals that require no configuration. */
public object NoParams : TypedParams

/**
 * A partition inside a [OrderingPolicy.TwoTier] shelf.
 *
 * Each partition has its own filter, scoring components, fairness guards, minimum
 * hits floor, and cap-share. The two cap-shares MUST sum to the shelf's [RediscoveryShelfRule.cap].
 * Enforced by unit test.
 */
public data class Partition(
    val filter: PartitionFilter,
    val components: List<RediscoveryComponent>,
    val guards: ShelfGuards,
    val minHitsFloor: Int,
    val capShare: Int,
)

/**
 * Partition filter discriminator for TwoTier shelves.
 *
 * WHOLE_TRACK_POSITIVE selects songs with wholeTrackCount > 0 (representative tier).
 * WHOLE_TRACK_ZERO selects songs with wholeTrackCount = 0 (discovery tier).
 * WHOLE_TRACK_POSITIVE_GENRE_MATCH and WHOLE_TRACK_ZERO_GENRE_MATCH are the
 * the_genre_codex variants that additionally gate on genre matching the rotated target.
 */
public sealed interface PartitionFilter {
    /** representative: wholeTrackCount > 0 */
    public object WholeTrackPositive : PartitionFilter
    /** discovery: wholeTrackCount = 0 */
    public object WholeTrackZero : PartitionFilter
    /** the_genre_codex representative: wholeTrackCount > 0 AND genre matches rotatedTargetGenre */
    public data class WholeTrackPositiveGenreMatch(val rotatedTargetGenre: String) : PartitionFilter
    /** the_genre_codex discovery: wholeTrackCount = 0 AND genre matches rotatedTargetGenre */
    public data class WholeTrackZeroGenreMatch(val rotatedTargetGenre: String) : PartitionFilter
}

/**
 * Sort key for [OrderingPolicy.Structural] ordering.
 *
 * Keys are applied in declaration order — the first key is the primary sort, the second
 * is the tiebreaker, and so on. `from_same_shelf` is the canonical user of this type.
 */
public sealed interface StructuralOrderKey {
    /** Sort by anchor-album density descending. Albums with no density entry sort last (density 0). */
    public object AnchorAlbumDensityDesc : StructuralOrderKey

    /** Sort by track number ascending. Songs with null trackNumber sort last (treated as Int.MAX_VALUE). */
    public object TrackNumberAsc : StructuralOrderKey
}

/**
 * Ordering policy for a shelf — Scored (single-tier), TwoTier, or Structural.
 *
 * SUM is the only composition.
 *
 * TwoTier note:
 * `the_forges_wager` is single-tier (Scored, all-discovery `wholeTrackCount = 0`),
 * NOT TwoTier. TwoTier cards are: `chunk_vibe`, `the_antiphon`, `the_genre_codex`.
 */
public sealed interface OrderingPolicy {
    /**
     * Single-tier scoring — cards like the_fated, lapsed_beloveds, by_the_same_hand,
     * the_forges_wager.
     */
    public data class Scored(val components: List<RediscoveryComponent>) : OrderingPolicy

    /**
     * Two-tier sampling. Cards with both representative and
     * discovery surfaces: `chunk_vibe`, `the_antiphon`, `the_genre_codex`. Each
     * partition has its own predicate filter, components, guards, floor, and cap-share.
     * Materialization runs two independent scored passes and concatenates results
     * (representative tier before discovery in render order).
     *
     * capShare invariant: representative.capShare + discovery.capShare
     * == shelf.cap. Enforced by [RediscoveryShelfRule] init block and
     * OrderingPolicyCapShareTest.
     *
     * Forfeit policy: unused capShare slots are NOT spilled to the
     * other partition. Honest-absence at the partition level.
     */
    public data class TwoTier(
        val representative: Partition,
        val discovery: Partition,
    ) : OrderingPolicy

    /**
     * Structural ordering — bypasses scoring entirely. Candidates passing `candidatePredicate`
     * are sorted by the declared [orderBy] keys in order; `selectionGuards` (per-album-cap,
     * minHitsFloor) apply. `from_same_shelf` is the canonical user.
     *
     * Because Structural carries no vibe components, [withVibeSubstituted] is a no-op for
     * this variant.
     */
    public data class Structural(val orderBy: List<StructuralOrderKey>) : OrderingPolicy
}

/**
 * The full shelf rule for one Rediscovery Augury card.
 *
 * [slug] must reside in [AuguryShelfSlugs.ACTIVE_SLUGS].
 * [cap] is the advertised slot budget; actual selected count may be < cap under the
 * forfeit policy.
 * [guards] and [minHitsFloor] are ignored for [OrderingPolicy.TwoTier] ordering —
 * per-partition values govern.
 *
 * For TwoTier ordering the init block enforces the capShare sum invariant.
 */
public data class RediscoveryShelfRule(
    val slug: String,
    val title: String,
    val priority: Int,
    val outputKind: OutputKind,
    val candidatePredicate: Predicate,
    val ordering: OrderingPolicy,
    val guards: ShelfGuards,
    val cap: Int = 100,
    val minHitsFloor: Int = 20,
    val refresh: Refresh,
) {
    init {
        if (ordering is OrderingPolicy.TwoTier) {
            require(
                ordering.representative.capShare + ordering.discovery.capShare == cap
            ) {
                "TwoTier capShare invariant violated for slug=$slug: " +
                    "${ordering.representative.capShare} + ${ordering.discovery.capShare} != $cap " +
                    "(§4.6 invariant 11, §13 call 31)"
            }
        }
    }
}

/**
 * Returns a copy of this rule with all [VibeMatchScore][RediscoverySignalId.VIBE_MATCH_SCORE]
 * component params replaced by [VibeParams(vibe)][VibeParams].
 *
 * chunk_vibe and the_antiphon rules carry [NoParams] in their static registry template.
 * The materialization caller must call this before passing the rule to the
 * scoring engine. Operates over all three [OrderingPolicy] variants: [OrderingPolicy.Scored],
 * [OrderingPolicy.TwoTier], and [OrderingPolicy.Structural] (no-op — Structural carries no
 * vibe components).
 *
 * The registry KDoc declares the
 * substitution contract; this function is the single implementation point.
 */
public fun RediscoveryShelfRule.withVibeSubstituted(vibe: Vibe): RediscoveryShelfRule {
    fun substituteComponents(components: List<RediscoveryComponent>): List<RediscoveryComponent> =
        components.map { comp ->
            if (comp.signal == RediscoverySignalId.VIBE_MATCH_SCORE) {
                comp.copy(params = VibeParams(vibe))
            } else {
                comp
            }
        }

    val newOrdering = when (val o = ordering) {
        is OrderingPolicy.Scored -> OrderingPolicy.Scored(substituteComponents(o.components))
        is OrderingPolicy.TwoTier -> OrderingPolicy.TwoTier(
            representative = o.representative.copy(
                components = substituteComponents(o.representative.components)
            ),
            discovery = o.discovery.copy(
                components = substituteComponents(o.discovery.components)
            ),
        )
        // Structural carries no vibe components — substitution is a no-op.
        is OrderingPolicy.Structural -> o
    }
    return copy(ordering = newOrdering)
}
