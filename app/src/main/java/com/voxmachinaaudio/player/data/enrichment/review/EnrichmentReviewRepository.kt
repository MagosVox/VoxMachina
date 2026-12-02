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

package com.voxmachinaaudio.player.data.enrichment.review

import com.voxmachinaaudio.player.data.db.SongDao
import com.voxmachinaaudio.player.data.enrichment.EnrichmentStage
import com.voxmachinaaudio.player.data.enrichment.PendingEnrichmentDao
import com.voxmachinaaudio.player.data.enrichment.PendingEnrichmentEntity
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine

/**
 * Read-side glue for the Review Queue.
 *
 * No persisted pending-VERDICT table exists — [PendingEnrichmentEntity][com.voxmachinaaudio.player.data.enrichment.PendingEnrichmentEntity]
 * is the persisted pending-PIPELINE-PROGRESS table, and the verdict
 * itself is deliberately NEVER persisted ([com.voxmachinaaudio.player.data.enrichment.EnrichmentVerdictClassifier]
 * class KDoc: live-recomputed, never persisted). This class is the clean
 * read interface for that case: it combines [PendingEnrichmentDao.observeAll]
 * with [SongDao.allSongsForRediscovery] (an existing live full-song
 * [Flow]) and classifies every terminal-stage join on the fly via
 * [com.voxmachinaaudio.player.data.enrichment.review.buildCandidate].
 *
 * **Wiring.** In a shipped build `pending_enrichment` has no
 * producer (see [PendingEnrichmentDao.observeAll] KDoc) — [observeQueueRows]
 * is a real, live, correctly-reactive query that emits an empty list until
 * a producer activates. The Review Queue screen renders that as its empty
 * state, never a fabricated placeholder.
 *
 * **Grain split — a three-way combine.** [enrichmentCandidateDao] joins in
 * as a THIRD live [Flow] alongside [pendingEnrichmentDao]/[songDao] — the
 * release-scoped fields [buildCandidate] needs live on `enrichment_candidate`,
 * not on the pending row (see [com.voxmachinaaudio.player.data.enrichment.EnrichmentCandidateEntity]'s
 * own class KDoc).
 */
class EnrichmentReviewRepository(
    private val pendingEnrichmentDao: PendingEnrichmentDao,
/**
     * Bounded-projection DAO replacing direct `SongDao`/`EnrichmentCandidateDao`
     * dependencies. See [ReviewProjectionDao]'s own class KDoc for the
     * rationale.
     */
    private val reviewProjectionDao: ReviewProjectionDao,
) {
/**
     * Every [ReviewQueueRow] currently in the pipeline, keyed to the live
     * song table so a song whose library row has since vanished (re-scan,
     * deletion) is silently dropped rather than rendered against stale
     * title/artist text — mirrors the rest of this codebase's "the live
     * song table is truth" posture (e.g.
     * [com.voxmachinaaudio.player.data.enrichment.revert.RevertOrchestrator]'s
     * own `songDao.findSongById(...) ?: return SongMissing` gate).
     *
     * **A reviewed [ReviewQueueRow.Ready] row LEAVES the queue.** A
     * terminal-stage (`DONE`/`FAILED`) pending row whose
     * [PendingEnrichmentEntity.reviewedAtMs] is set is dropped here — the
     * SAME `mapNotNull` shape the vanished-song drop above already
     * establishes, extended with a second guard clause rather than a
     * separate filtering pass. Reversible in principle:
     * [PendingEnrichmentEntity.reviewedAtMs]'s own KDoc documents the
     * mechanism that clears it back to `null` on re-admission, so a row
     * genuinely re-entering the pipeline would surface here again, first as
     * [ReviewQueueRow.Resolving] then, once it re-resolves, as a fresh
     * [ReviewQueueRow.Ready]. **No production writer currently re-admits a
     * row this way.**
     *
     * **[ReviewQueueRow.Resolving] rows are NEVER filtered by this guard** —
     * they carry no verdict to review yet, so [PendingEnrichmentEntity.reviewedAtMs]
     * is meaningless for them (in practice it is always `null` for a
     * mid-pipeline row — only a terminal row is ever stamped in the first
     * place). This also preserves the `ReviewQueueRow` "never
     * absent-and-silent for a song genuinely in the pipeline" invariant
     * (class KDoc) for every row that has NOT yet been explicitly reviewed —
     * including a SILENT (no-match) [ReviewQueueRow.Ready] row, which leaves
     * the queue ONLY once reviewed, exactly like any other Ready row; no
     * separate "hide silent" path exists.
     *
     * **Bounded review projection.** The song/candidate legs read
     * [reviewProjectionDao]'s own INNER-JOIN-bounded queries
     * ([ReviewProjectionDao.songsPendingEnrichmentReview],
     * [ReviewProjectionDao.enrichmentCandidatesPendingReview]) rather than
     * [SongDao.allSongsForRediscovery] (the WHOLE songs table, up to a
     * 50k-row library) and `EnrichmentCandidateDao.observeAll` (the WHOLE
     * candidate table), which would re-materialize in full on EVERY
     * recombination even though only the songs/candidates this table's own
     * pending rows name are ever consulted below. The database does the
     * scoping, so a large library with a much smaller pending cohort never
     * pays for the songs/candidates that aren't in this table at all.
     *
     * **What this does NOT bound.** The `pending_enrichment` table's OWN row
     * set is still read via [PendingEnrichmentDao.observeAll] (unbounded) —
     * a reviewed row DOES eventually drop out here (`reviewedAtMs` guard
     * below), but an unreviewed backlog can still grow to library scale. The
     * ViewModel's own `queueRows`/`sortedQueueRows`, the tier-chip counts,
     * and the FastScrollSidebar A-Z index in
     * [com.voxmachinaaudio.player.ui.screens.enrichment.EnrichmentReviewQueueScreen]
     * all treat that emitted list as the complete, authoritative queue — a
     * UI-viewport page/offset window on THIS table would silently break
     * those (wrong tier totals, an incomplete A-Z index, an
     * acceptTier-style bulk sweep that only reaches the current page).
     */
    fun observeQueueRows(): Flow<List<ReviewQueueRow>> =
        combine(
            pendingEnrichmentDao.observeAll(),
            reviewProjectionDao.songsPendingEnrichmentReview(),
            reviewProjectionDao.enrichmentCandidatesPendingReview(),
        ) { pendings, songs, candidates ->
            val songsById = songs.associateBy { it.id }
            val candidatesBySong = candidates.groupBy { it.songId }
            pendings.mapNotNull { pending ->
                val song = songsById[pending.songId] ?: return@mapNotNull null
                when (pending.stage) {
                    EnrichmentStage.DONE, EnrichmentStage.FAILED -> {
                        if (pending.reviewedAtMs != null) return@mapNotNull null
                        ReviewQueueRow.Ready(
                            buildCandidate(pending, song, candidatesBySong[pending.songId].orEmpty()),
                        )
                    }
                    EnrichmentStage.FINGERPRINT, EnrichmentStage.MBID,
                    EnrichmentStage.RELEASE, EnrichmentStage.ART ->
                        ReviewQueueRow.Resolving(
                            pending.songId,
                            song.title,
                            song.artist,
                            pending.stage,
                            existingAlbumArtUri = song.albumArtUri,
                            album = song.album,
                            albumArtist = song.albumArtist,
                        )
                }
            }
        }

/**
     * The terminal-action write: thin passthrough to
     * [PendingEnrichmentDao.markReviewed] — see that method's own KDoc for
     * the full mechanism and its callers. Exposed here (rather than the
     * ViewModel reaching the DAO directly) to keep every
     * `pending_enrichment` write behind this repository's own read/write
     * boundary, matching [findPending]'s own posture.
     */
    suspend fun markReviewed(songId: Long, reviewedAtMs: Long) = pendingEnrichmentDao.markReviewed(songId, reviewedAtMs)

/**
     * Point lookup of [songId]'s raw [PendingEnrichmentEntity] row —
     * recording-scoped fields only (class KDoc, grain split).
     */
    suspend fun findPending(songId: Long): PendingEnrichmentEntity? = pendingEnrichmentDao.findBySongId(songId)
}
