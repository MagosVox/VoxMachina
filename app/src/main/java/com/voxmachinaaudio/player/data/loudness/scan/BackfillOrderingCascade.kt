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

package com.voxmachinaaudio.player.data.loudness.scan

import com.voxmachinaaudio.player.data.db.BackfillCandidateRow

/**
 * Side-effect-free listening-likelihood ordering cascade for the BACKFILL
 * work list.
 *
 * **The cascade:**
 * there is no "untagged-first" tier — no
 * RG-tag field exists on `SongEntity`; tags are discoverable only at decode
 * time, so the tier is underivable without a schema column + extractor
 * parsing, not worth building for a 72-hour convergence window. The
 * cascade is:
 *
 * 1. **[Tier.PLAYED_NEIGHBORHOOD]** — any play promotes its album/artist/
 *    folder siblings same-day (the cold-start intent signal —
 *    works from the FIRST play, no ledger warm-up).
 * 2. **[Tier.SANCTUM_HOT_SET]** — Sanctum-derived recency/popularity order
 *    where listening history exists (immediately effective for the
 *    upgrading cohort carrying prior listening history; a fresh install
 *    with no history simply contributes nothing to this tier, plainly and
 *    without fabricating a substitute signal).
 * 3. **[Tier.CHEAPEST_FIRST]** — residual ordering by estimated decode cost,
 *    ascending (16/44 ≈ 3s vs 24/192 ≈ 12-15s — 3-4x more tracks
 *    covered per night-one hour under uniform tap probability). EXCLUDES
 *    DSD candidates (see [Tier.DSD_LAST]).
 * 4. **[Tier.DSD_LAST]** (DSD is placed last: heaviest decode).** Every candidate for which
 *    [com.voxmachinaaudio.player.data.db.BackfillCandidateRow.isDsd] is
 *    true — BOTH the MIME-keyed and compressionType-keyed (WavPack-DSD)
 *    cohorts — sorted LAST, after every non-DSD candidate has been placed by
 *    the first three tiers. A DSD candidate that would otherwise have been
 *    promoted by [Tier.PLAYED_NEIGHBORHOOD] or [Tier.SANCTUM_HOT_SET] is
 *    still DEMOTED to this tier — DSD's heaviest-decode cost outranks the
 *    listening-likelihood promotion signals (the ordering priority is
 *    itself a cost/likelihood tradeoff, and DSD's cost is high enough that
 *    DSD goes "last" unconditionally, not merely
 *    "deprioritized within its likelihood band"). Within this tier, ordering
 *    mirrors [Tier.CHEAPEST_FIRST]'s own shape ([estimatedCostMs] ascending,
 *    songId-ascending tiebreak) — DSD tracks are not additionally sorted by
 *    format inside their own tier, since only
 *    relative PLACEMENT ("last") is specified, not a second internal cost model.
 *
 * **Tier-merge semantics.**
 *  - A candidate appears in **at most one** tier of the final ordered list —
 *    first-tier-wins-membership, with ONE exception:
 *    [Tier.DSD_LAST] wins over EVERY other tier for a DSD candidate,
 *    regardless of what promotion signal it would otherwise have matched
 *    (see [Tier.DSD_LAST]'s own KDoc for the rationale). For non-DSD
 *    candidates the original rule holds unchanged: a songId promoted by
 *    [Tier.PLAYED_NEIGHBORHOOD] is never ALSO re-emitted lower down by
 *    [Tier.SANCTUM_HOT_SET] or [Tier.CHEAPEST_FIRST], even if it independently
 *    qualifies for those tiers too — worker time is the scarce resource
 *    (design target: 30,000-track libraries, ≤3-night
 *    convergence), so a track already promoted to the front should count
 *    once, not be revisited.
 *  - **DSD candidates are removed from tier-1/tier-2 eligibility entirely**
 *    — the played-neighborhood and Sanctum-hot-set promotion passes
 *    below skip any candidate for which
 *    [com.voxmachinaaudio.player.data.db.BackfillCandidateRow.isDsd] is
 *    true, so a DSD track's album/artist sibling or listening-history
 *    membership is never even evaluated for promotion; it always lands in
 *    [Tier.DSD_LAST].
 *  - **Within** [Tier.PLAYED_NEIGHBORHOOD], candidates are ordered by
 *    insertion order of the neighbor-lookup calls the caller supplies (album
 *    siblings, then artist siblings, then folder siblings, per
 *    [PlayedNeighborhoodInputs]'s field order) — de-duplicated by songId
 *    (a track that is both an album sibling AND an artist sibling of the same
 *    play appears once, at its first occurrence).
 *  - **Within** [Tier.SANCTUM_HOT_SET], candidates are ordered by the
 *    caller-supplied [SanctumHotSetInputs.orderedSongIds] order verbatim (the
 *    caller is expected to have already sorted by
 *    whatever Sanctum recency/popularity signal it chose; this cascade does
 *    not re-rank within the tier, only filters to BACKFILL candidates and
 *    applies the cross-tier dedup).
 *  - **Within** [Tier.CHEAPEST_FIRST] and [Tier.DSD_LAST], candidates are
 *    ordered by [estimatedCostMs] ascending, ties broken by `songId`
 *    ascending for determinism (a stable, reproducible order matters for
 *    tests and for a future progress-witness surface that might report
 *    "processing order," even though no such surface exists yet).
 *  - **Every BACKFILL candidate appears exactly once in the final list** —
 *    non-DSD candidates that match no promotion signal (no recent play
 *    adjacency, no Sanctum history) fall through to [Tier.CHEAPEST_FIRST];
 *    every DSD candidate, promoted-eligible or not, falls through to
 *    [Tier.DSD_LAST]. [Tier.CHEAPEST_FIRST] is defined over the full
 *    NON-DSD candidate set minus whatever the first two tiers already
 *    claimed — it is not merely "the cheap subset," it is "everything
 *    non-DSD left."
 */
internal object BackfillOrderingCascade {

    /** Which cascade tier promoted a candidate — carried for tests/diagnostics
     *  only; the worker does not branch on this beyond emitting the ordered
     *  songId list. */
    enum class Tier { PLAYED_NEIGHBORHOOD, SANCTUM_HOT_SET, CHEAPEST_FIRST, DSD_LAST }

    /** One entry in the final ordered work list. */
    data class OrderedEntry(val songId: Long, val tier: Tier)

    /**
     * Tier-1 input: the neighbor songId sets for one or more recently-played
     * anchor tracks, already resolved by the caller via
     * [com.voxmachinaaudio.player.data.db.SongDao.songIdsByAlbum] /
     * [com.voxmachinaaudio.player.data.db.SongDao.songIdsByNormalizedArtist]
     * (caller pre-folds the artist string per that query's own contract —
     * house identity-folding parity) /
     * [com.voxmachinaaudio.player.data.db.SongDao.songIdsByCanonicalLocation].
     * This cascade does not itself call the DAO (side-effect-free core,
     * house idiom) — the caller supplies the already-fetched id sets.
     *
     * @param albumSiblingSongIds Album-sibling ids, in the order the caller
     *   fetched them (typically one [com.voxmachinaaudio.player.data.db.SongDao.songIdsByAlbum]
     *   call per distinct recently-played album).
     * @param artistSiblingSongIds Artist-sibling ids, same shape (from
     *   [com.voxmachinaaudio.player.data.db.SongDao.songIdsByNormalizedArtist]).
     * @param folderSiblingSongIds Folder(`canonicalLocation`)-sibling ids,
     *   same shape.
     */
    data class PlayedNeighborhoodInputs(
        val albumSiblingSongIds: List<Long> = emptyList(),
        val artistSiblingSongIds: List<Long> = emptyList(),
        val folderSiblingSongIds: List<Long> = emptyList(),
    )

    /**
     * Tier-2 input: Sanctum-derived hot-set ordering, already computed and
     * sorted by the caller (e.g. from
     * [com.voxmachinaaudio.player.data.db.sanctum.SanctumEventDao.topSongs]
     * and/or [com.voxmachinaaudio.player.data.db.sanctum.SanctumEventDao.wholeTrackCountsSinceUnion]).
     * Empty for a fresh install
     * with no listening history — this cascade does not fabricate a
     * fallback order here; an empty input simply contributes nothing to
     * this tier, and every candidate falls through to [Tier.CHEAPEST_FIRST].
     */
    data class SanctumHotSetInputs(
        val orderedSongIds: List<Long> = emptyList(),
    )

    /**
     * Compute the final BACKFILL ordering over [candidates] (the full
     * work-list candidate set, e.g. from
     * [com.voxmachinaaudio.player.data.db.SongDao.backfillCandidates]),
     * applying the four-tier cascade + cross-tier dedup (class KDoc).
     *
     * **DSD candidates never enter tier 1/tier 2.** Both promotion
     * passes below skip any candidate whose
     * [com.voxmachinaaudio.player.data.db.BackfillCandidateRow.isDsd] is
     * true, unconditionally — [Tier.DSD_LAST] is the sole destination for
     * every DSD candidate regardless of an otherwise-qualifying promotion
     * signal (class KDoc: "DSD_LAST wins over every other tier").
     *
     * @param costMultiplier Cheapest-first / DSD-last cost function — maps a
     *   candidate's format discriminators to a per-track cost estimate
     *   (e.g. 16/44 ≈ 3s vs 24/192 ≈ 12-15s). Injected rather
     *   than hardcoded so the tier-3/tier-4 ordering is independently
     *   unit-testable against a deterministic multiplier; production callers
     *   pass [defaultEstimatedCostMs].
     */
    fun order(
        candidates: List<BackfillCandidateRow>,
        playedNeighborhood: PlayedNeighborhoodInputs,
        sanctumHotSet: SanctumHotSetInputs,
        costMultiplier: (BackfillCandidateRow) -> Long = ::defaultEstimatedCostMs,
    ): List<OrderedEntry> {
        val candidatesById = candidates.associateBy { it.id }
        val claimed = LinkedHashSet<Long>()
        val result = mutableListOf<OrderedEntry>()

        // Tier 1 — played-neighborhood promotion. Insertion order: album,
        // then artist, then folder siblings, deduped as we go. DSD candidates
        // are skipped unconditionally — they land in DSD_LAST below
        // regardless of neighborhood membership.
        val neighborhoodOrder = playedNeighborhood.albumSiblingSongIds +
            playedNeighborhood.artistSiblingSongIds +
            playedNeighborhood.folderSiblingSongIds
        for (songId in neighborhoodOrder) {
            if (songId in claimed) continue
            val candidate = candidatesById[songId] ?: continue
            if (candidate.isDsd) continue
            claimed += songId
            result += OrderedEntry(songId, Tier.PLAYED_NEIGHBORHOOD)
        }

        // Tier 2 — Sanctum hot-set, caller-supplied order verbatim, filtered
        // to BACKFILL candidates and deduped against tier 1. DSD candidates
        // skipped unconditionally, same rationale as tier 1.
        for (songId in sanctumHotSet.orderedSongIds) {
            if (songId in claimed) continue
            val candidate = candidatesById[songId] ?: continue
            if (candidate.isDsd) continue
            claimed += songId
            result += OrderedEntry(songId, Tier.SANCTUM_HOT_SET)
        }

        // Tier 3 — residual NON-DSD: everything not yet claimed and not DSD,
        // cheapest-first ascending, songId-ascending tiebreak for determinism.
        val residualNonDsd = candidates
            .filter { it.id !in claimed && !it.isDsd }
            .sortedWith(compareBy({ costMultiplier(it) }, { it.id }))
        for (candidate in residualNonDsd) {
            result += OrderedEntry(candidate.id, Tier.CHEAPEST_FIRST)
        }

        // Tier 4 — DSD_LAST: every DSD candidate, unconditionally
        // last, same cost-ascending/songId tiebreak shape as tier 3.
        val dsdCandidates = candidates
            .filter { it.isDsd }
            .sortedWith(compareBy({ costMultiplier(it) }, { it.id }))
        for (candidate in dsdCandidates) {
            result += OrderedEntry(candidate.id, Tier.DSD_LAST)
        }

        return result
    }

    /**
     * Default cheapest-first cost estimate, in milliseconds of expected
     * decode wall-time — worked example: 16/44 ≈ 3s vs
     * 24/192 ≈ 12-15s. A **relative** ordering signal, not a calibrated
     * prediction: the multiplier scales [BackfillCandidateRow.durationMs] by
     * a format-derived factor so higher sample-rate/bit-depth files (more
     * samples per second of audio, heavier per-sample filtering in the
     * software decoders) sort later.
     *
     * **Null-tolerant.** [BackfillCandidateRow.bitDepth]
     * and [BackfillCandidateRow.sampleRate] are nullable (lossy sources, or
     * pre-witness rows) — a null on either falls back to a 1x multiplier
     * (the cheapest tier), matching [ReplayGainScalar]'s house pattern of
     * "missing signal never blocks the operation, degrades to the neutral
     * case" rather than sorting a null-cost candidate to the back on the
     * assumption it is expensive (an unwitnessed lossy file is very unlikely
     * to be hi-res, so the neutral assumption also happens to be the
     * probably-correct one — a `Formats.md`-style precise table is not worth
     * building for a 72-hour ordering window that only matters in the first
     * place).
     */
    fun defaultEstimatedCostMs(candidate: BackfillCandidateRow): Long {
        val multiplier = formatCostMultiplier(candidate.bitDepth, candidate.sampleRate)
        return (candidate.durationMs * multiplier).toLong()
    }

    /**
     * Format-derived cost multiplier — 1.0x for standard-resolution/unknown
     * (16-bit/44.1kHz-and-below or either discriminator null), scaling up for
     * higher sample rates and bit depths. Coefficients are a coarse,
     * deliberately simple linear model (sample-rate ratio × bit-depth ratio
     * against the 16/44.1 baseline) — not a profiled decode-cost table; this
     * cascade only needs a RELATIVE ordering signal for a 72-hour convergence
     * window (class KDoc), never an absolute time prediction.
     */
    private fun formatCostMultiplier(bitDepth: Int?, sampleRate: Int?): Double {
        if (bitDepth == null || sampleRate == null) return 1.0
        val sampleRateRatio = (sampleRate.toDouble() / BASELINE_SAMPLE_RATE_HZ).coerceAtLeast(1.0)
        val bitDepthRatio = (bitDepth.toDouble() / BASELINE_BIT_DEPTH).coerceAtLeast(1.0)
        return sampleRateRatio * bitDepthRatio
    }

    private const val BASELINE_SAMPLE_RATE_HZ = 44_100.0
    private const val BASELINE_BIT_DEPTH = 16.0
}
