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

package com.voxmachinaaudio.player.data.enrichment

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import com.voxmachinaaudio.player.data.db.CANDIDATE_SONG_PAGE_SIZE
import com.voxmachinaaudio.player.data.db.drainKeyset

/**
 * DAO over `enrichment_candidate`.
 *
 * See [EnrichmentCandidateEntity] class KDoc for the grain-split rationale,
 * the `(songId, rank)` composite-PK idempotency argument, and the
 * cascade-delete relationship to [PendingEnrichmentEntity].
 */
@Dao
interface EnrichmentCandidateDao {

    /**
     * Insert (or REPLACE, keyed on the composite `(songId, rank)` PK) every
     * row in [rows] — [EnrichmentFetchPass.processReleaseStage]'s own
     * writer. `REPLACE` (not `ABORT`) is load-bearing for
     * the idempotent-on-resume argument [EnrichmentCandidateEntity]'s own
     * class KDoc makes — a retried RELEASE-stage pass re-resolving the SAME
     * recording overwrites the SAME `(songId, rank)` row rather than
     * failing or duplicating.
     */
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertAll(rows: List<EnrichmentCandidateEntity>)

    /** Every candidate row for [songId], ordered by [EnrichmentCandidateEntity.rank]
     *  (MusicBrainz's own response order, class KDoc — never re-sorted by any
     *  computed relevance). The RELEASE stage writes the full multi-candidate set
     *  ([EnrichmentFetchPass.processReleaseStage],
     *  [EnrichmentFetchPass.writeCandidateRows] — up to [EnrichmentFetchPass.MAX_CANDIDATES]
     *  rows per song).
     *  [com.voxmachinaaudio.player.data.enrichment.review.selectedCandidate]'s
     *  own shared rank-selection rule ([com.voxmachinaaudio.player.data.enrichment.review.buildFieldComparisons]/
     *  [com.voxmachinaaudio.player.data.enrichment.review.buildCandidate]
     *  read-side; [com.voxmachinaaudio.player.ui.viewmodel.EnrichmentReviewViewModel.performAccept]
     *  write-side) still defaults to rank 0 absent a pick, but EVERY
     *  accept/batch path EXCLUDES a `candidateCount > 1` row lacking one.
     *  Empty when the song's RELEASE stage has not yet resolved (an honest
     *  "no candidates yet" — never fabricated). */
    @Query("SELECT * FROM enrichment_candidate WHERE songId = :songId ORDER BY rank ASC")
    suspend fun findBySongId(songId: Long): List<EnrichmentCandidateEntity>

    /**
     * Update [artLocator] on the single `(songId, rank)` candidate row —
     * [EnrichmentFetchPass.processArtStage]'s own writer. A separate
     * statement from [insertAll] (the ART stage is a later pipeline hop than
     * RELEASE, class KDoc "two-stage RELEASE-then-ART shape") — no-op if no
     * row exists at that `(songId, rank)` (mirrors every `PendingEnrichmentDao`
     * `record*` method's own "No-op if songId has no row" contract).
     */
    @Query("UPDATE enrichment_candidate SET artLocator = :artLocator WHERE songId = :songId AND rank = :rank")
    suspend fun updateArtLocator(songId: Long, rank: Int, artLocator: String?)

    /**
     * The non-null [artLocator] of every candidate row whose `pending_enrichment`
     * row is still unreviewed (`reviewedAtMs IS NULL`): the local art files the
     * review queue can still show or accept from. The art cache sweep keeps
     * exactly these and deletes the rest. Read as [unreviewedArtLocatorsPage] pages
     * ([drainKeyset]); the sweep runs before the pass writes any candidate row.
     */
    suspend fun unreviewedArtLocators(): List<String> =
        drainKeyset(CANDIDATE_SONG_PAGE_SIZE, { it.songId }, ::unreviewedArtLocatorsPage).map { it.artLocator }

    /**
     * One bounded page of [unreviewedArtLocators]: every art-bearing candidate row of the next [limit]
     * unreviewed songs after [afterId], in `songId` order. A page ends on a song boundary, and every
     * song the page names has at least one row, so a page of fewer than [limit] songs is the last.
     * At most 6 rows a song, one short text each: 100 songs is well under 0.1 MB.
     */
    @Query(
        "SELECT songId, artLocator FROM enrichment_candidate WHERE artLocator IS NOT NULL " +
            "AND songId IN (SELECT DISTINCT c.songId FROM enrichment_candidate AS c " +
            "WHERE c.artLocator IS NOT NULL AND c.songId > :afterId " +
            "AND c.songId IN (SELECT songId FROM pending_enrichment WHERE reviewedAtMs IS NULL) " +
            "ORDER BY c.songId LIMIT :limit) " +
            "ORDER BY songId",
    )
    suspend fun unreviewedArtLocatorsPage(afterId: Long, limit: Int): List<UnreviewedArtLocatorRow>

    /** Delete every candidate row for [songId] — the explicit-call mirror of
     *  [EnrichmentCandidateEntity]'s own FK `onDelete = CASCADE` (that
     *  cascade already covers [PendingEnrichmentDao.deleteBySongId]; this
     *  method exists for a caller that needs to clear ONLY the candidate set
     *  without touching the owning pending_enrichment row). Called from
     *  [replaceAllForSong] (below) rather than
     *  directly from [EnrichmentFetchPass.writeCandidateRows] — a
     *  re-resolve that returns FEWER releases than a prior write cannot leave
     *  orphaned higher-rank rows behind ([insertAll]'s own KDoc — `REPLACE`
     *  only overwrites the ranks it rewrites, it does not shrink the row
     *  set). Still exported as its own statement (not folded away) for any
     *  caller that genuinely wants to clear the candidate set without a
     *  follow-up insert. */
    @Query("DELETE FROM enrichment_candidate WHERE songId = :songId")
    suspend fun deleteBySongId(songId: Long)

    /**
     * **The whole-table wipe half of a per-leg pipeline reset.**
     * Unlike [deleteBySongId]
     * (one song), this is a bulk no-`WHERE` `DELETE` over EVERY row —
     * [EnrichmentIdentificationRestart]'s own first write, always paired in
     * the SAME `db.withTransaction` block with
     * [PendingEnrichmentDao.deleteAllForRestart]'s bulk re-admit
     * (that method's own KDoc). Deliberately does NOT touch
     * `pending_enrichment` (this DAO owns only `enrichment_candidate`) or
     * `enrichment_records` (a DIFFERENT table entirely, no FK relationship to
     * this one — a listener's applied-tag/revert history survives a restart
     * untouched by construction, never by a guard this method would need to
     * enforce).
     */
    @Query("DELETE FROM enrichment_candidate")
    suspend fun deleteAll()

    /**
     * Atomically clears
     * [songId]'s existing candidate set and writes [rows] in its place,
     * within ONE Room `@Transaction`.
     *
     * **Replaces a bare [deleteBySongId] + [insertAll] call pair in
     * [EnrichmentFetchPass.writeCandidateRows],** which was not
     * cross-statement-atomic: a crash between the delete and the insert would
     * leave ZERO candidate rows for [songId]. Wrapping BOTH statements in one
     * `@Transaction` closes that crash-window (a mid-transaction process
     * death rolls back to the PRE-write candidate set, never a torn
     * zero-row state) **and** the cross-unique-work-name concurrent-writer
     * race a sibling RELEASE-stage pass for the SAME `songId` (dispatched
     * from a different unique-work family) could otherwise observe — a
     * concurrent [findBySongId] read landing between this caller's delete
     * and insert can no longer see a transiently-empty candidate set.
     *
     * A default (non-abstract) DAO method — Room supports `@Transaction` on
     * a Kotlin interface default method that composes two of its own
     * abstract DAO calls, the same idiom this codebase's other multi-
     * statement DAO transactions already use.
     */
    @Transaction
    suspend fun replaceAllForSong(songId: Long, rows: List<EnrichmentCandidateEntity>) {
        deleteBySongId(songId)
        insertAll(rows)
    }
}

/** [EnrichmentCandidateDao.unreviewedArtLocatorsPage] row: the art locator and the song whose page boundary is the keyset. */
data class UnreviewedArtLocatorRow(
    val songId: Long,
    val artLocator: String,
)
