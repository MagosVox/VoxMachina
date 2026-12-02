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

import com.voxmachinaaudio.player.data.enrichment.review.ReviewProjectionDao
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine

/**
 * Read-side glue for the Discogs review queue.
 *
 * **Mirrors [com.voxmachinaaudio.player.data.enrichment.review.EnrichmentReviewRepository]
 * verbatim** — a three-way [combine] of the
 * pending-pipeline table, the live song table, and the release-scoped
 * candidate table, classified on the fly, no persisted verdict. **No
 * "already accepted" bookkeeping of its own** — exactly like the AcoustID
 * sibling, a song whose fields have already been filled simply stops
 * offering them as fillable the next time [discogsBuildCandidate] re-derives
 * against the (now non-blank) live tags; the row itself stays visible with
 * an empty [DiscogsReviewCandidate.fillableFields] set (the review UI's own
 * "nothing left to fill" empty state), never a separate accepted-flag
 * column.
 *
 * **A terminal row with NO candidates surfaces too, never dropped.** A
 * DONE/FAILED [pending] row whose [DiscogsCandidateDao] set is empty must not
 * return `null` here, since [kotlin.collections.mapNotNull] would silently
 * drop the song from the queue entirely, unlike the AcoustID sibling's own
 * `.orEmpty()` no-match posture. [discogsBuildCandidate] is
 * null-safe against an empty candidate list (`primary = null`, class KDoc)
 * — this repository always emits [DiscogsReviewRow.Ready] for a terminal
 * row, genuine no-match included, and [discogsConfidenceTier]'s `NO_MATCH`
 * bucket is what the review UI keys its "No Match" chip on.
 * Mirrors this sibling's own "no dismissal bookkeeping" posture exactly — a
 * no-match row stays visible until a re-fetch produces a match or a
 * Restart Identification re-admits it, never a `reviewedAtMs`-style
 * per-row dismissal.
 */
class DiscogsReviewRepository(
    private val pendingDiscogsEnrichmentDao: PendingDiscogsEnrichmentDao,
    /**
         * Bounded read projection for the song and candidate legs. See
         * [ReviewProjectionDao]'s own class KDoc for the full
         * bounded-projection rationale and the Interface Segregation reasoning
         * (mirrors
         * [com.voxmachinaaudio.player.data.enrichment.FingerprintCandidateDao]'s
         * own precedent).
         */
    private val reviewProjectionDao: ReviewProjectionDao,
) {
    /**
         * **Bounded review projection.** This row
         * carries no persisted reviewed/dismissal flag of its own (class KDoc
         * above), so every pending row this table ever admits stays in the
         * queue until a re-fetch produces a match; the pending table can only
         * grow toward library scale. The song/candidate legs therefore do not
         * source from `SongDao.allSongsForRediscovery` (the WHOLE songs table, up
         * to a 50k-row library) or `DiscogsCandidateDao.observeAll` (the WHOLE
         * candidate table) -- both would be re-materialized in full on EVERY
         * recombination, even though only the songs/candidates this table's own
         * pending rows name are ever consulted below. Both read
         * [reviewProjectionDao]'s own INNER-JOIN-bounded queries
         * ([ReviewProjectionDao.songsPendingDiscogsReview],
         * [ReviewProjectionDao.discogsCandidatesPendingReview]) instead -- the
         * database does the scoping, so a large library with a much smaller
         * pending cohort never pays for the songs/candidates that aren't in
         * this table at all.
         *
         * **What this does NOT bound.** The
         * `pending_discogs_enrichment` table's OWN row set is still read via
         * [PendingDiscogsEnrichmentDao.observeAll] (unbounded) -- that table
         * itself can grow to library scale, and the ViewModel's own
         * `queueRows`/`sortedQueueRows`, the tier-chip counts, and the
         * FastScrollSidebar A-Z index in
         * [com.voxmachinaaudio.player.ui.screens.enrichment.DiscogsReviewQueueScreen]
         * all currently treat that emitted list as the complete, authoritative
         * queue -- a genuine UI-viewport page/offset window on THIS table would
         * silently break those (wrong tier totals, an incomplete A-Z index, a
         * fillAll/acceptTier-style bulk sweep that only reaches the current
         * page). True windowed pagination of the pending table would need those
         * consumers reworked together.
         */
    fun observeQueueRows(): Flow<List<DiscogsReviewRow>> =
        combine(
            pendingDiscogsEnrichmentDao.observeAll(),
            reviewProjectionDao.songsPendingDiscogsReview(),
            reviewProjectionDao.discogsCandidatesPendingReview(),
        ) { pendings, songs, candidates ->
            val songsById = songs.associateBy { it.id }
            val candidatesBySong = candidates.groupBy { it.songId }
            pendings.mapNotNull { pending ->
                val song = songsById[pending.songId] ?: return@mapNotNull null
                when (pending.stage) {
                    DiscogsFetchStage.DONE, DiscogsFetchStage.FAILED -> {
                        // Full-parity build — the FULL ranked candidate set,
                        // not just the top-scored one (discogsBuildCandidate's
                        // own widened signature; selectedRank = null here, the
                        // picker itself is UI-owned state, mirroring
                        // EnrichmentReviewRepository's own "always rank-0/
                        // top-scored primary at the repository layer" posture).
                        //
                        // An EMPTY candidate list is not dropped (`null` -> mapNotNull
                        // silently excluding the song). discogsBuildCandidate is
                        // null-safe against emptyList() (primary = null, its
                        // own KDoc), so this always builds a Ready row —
                        // genuine no-match included — for a terminal
                        // (DONE/FAILED) song.
                        val candidates = candidatesBySong[pending.songId] ?: emptyList()
                        DiscogsReviewRow.Ready(discogsBuildCandidate(song, candidates))
                    }
                    DiscogsFetchStage.SEARCH, DiscogsFetchStage.RESOLVE ->
                        DiscogsReviewRow.Resolving(pending.songId, song.title, song.artist, pending.stage, song.album, song.albumArtist)
                }
            }
        }
}
