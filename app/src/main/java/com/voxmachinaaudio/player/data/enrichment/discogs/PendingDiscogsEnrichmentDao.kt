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

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import com.voxmachinaaudio.player.data.enrichment.WRITABLE_FORMAT_FENCE_SQL
import com.voxmachinaaudio.player.data.db.SONGS_PAGE_SIZE
import com.voxmachinaaudio.player.data.db.drainKeyset
import com.voxmachinaaudio.player.data.db.tickerDrain
import kotlinx.coroutines.flow.Flow

/**
 * DAO over `pending_discogs_enrichment`.
 *
 * **Mirrors [com.voxmachinaaudio.player.data.enrichment.PendingEnrichmentDao]'s
 * own minimal-CRUD shape** — trimmed to the
 * two-stage [DiscogsFetchStage] pipeline [DiscogsFetchPass] actually walks.
 */
@Dao
interface PendingDiscogsEnrichmentDao {

    /** Point lookup by `songId`. */
    @Query("SELECT * FROM pending_discogs_enrichment WHERE songId = :songId")
    suspend fun findBySongId(songId: Long): PendingDiscogsEnrichmentEntity?

    /** Insert-or-replace, keyed on `songId` PK. */
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(row: PendingDiscogsEnrichmentEntity)

    /**
     * Every row currently at [stage] — [DiscogsFetchPass]'s own per-stage
     * work-list query.
     *
     * **Fair-ordered — mirrors
     * [com.voxmachinaaudio.player.data.enrichment.PendingEnrichmentDao.findByStage]'s
     * own KDoc for the full rationale:** `ORDER BY COALESCE(lastAttemptAtMs, createdAtMs) ASC`,
     * not a bare nulls-first `lastAttemptAtMs ASC`, so a continuous stream
     * of fresh admissions can never starve a genuinely retry-due row.
     *
     * **Read in bounded pages, ordered after the drain.** [findByStagePage] pages the
     * `WHERE stage = :stage` subset by `songId` ([drainKeyset]), so no statement's cursor
     * refills; the assembled list is then sorted (stable, so equal keys stay in `songId`
     * order) by the fair key above. Same rows, same order as the former single
     * `ORDER BY COALESCE(lastAttemptAtMs, createdAtMs)` statement.
     *
     * **Unindexed by design** — same tripwire-deferred posture
     * as the AcoustID sibling; no intra-dev schema bump.
     */
    suspend fun findByStage(stage: DiscogsFetchStage): List<PendingDiscogsEnrichmentEntity> =
        drainKeyset(SONGS_PAGE_SIZE, { it.songId }) { afterId, limit -> findByStagePage(stage, afterId, limit) }
            .sortedBy { it.lastAttemptAtMs ?: it.createdAtMs }

    /** One bounded page of [findByStage]: the rows at [stage] after [afterId], in `songId` order
     *  (9 columns, one short text: about 0.3 KB a row, 200 rows is 0.06 MB). */
    @Query("SELECT * FROM pending_discogs_enrichment WHERE stage = :stage AND songId > :afterId ORDER BY songId LIMIT :limit")
    suspend fun findByStagePage(stage: DiscogsFetchStage, afterId: Long, limit: Int): List<PendingDiscogsEnrichmentEntity>

    /** Count of rows currently at [stage] — a future chip-count/progress
     *  surface's lighter-weight query, mirrors
     *  [com.voxmachinaaudio.player.data.enrichment.PendingEnrichmentDao.countByStage]. */
    @Query("SELECT COUNT(*) FROM pending_discogs_enrichment WHERE stage = :stage")
    suspend fun countByStage(stage: DiscogsFetchStage): Int

    /**
     * Advance (or park) [songId] to [newStage] at [updatedAtMs], resetting
     * [PendingDiscogsEnrichmentEntity.attemptCount] to 0 for the new stage's
     * own budget — mirrors
     * [com.voxmachinaaudio.player.data.enrichment.PendingEnrichmentDao.advanceStage].
     * No-op if [songId] has no row.
     */
    @Query(
        "UPDATE pending_discogs_enrichment SET stage = :newStage, attemptCount = 0, " +
            "updatedAtMs = :updatedAtMs WHERE songId = :songId"
    )
    suspend fun advanceStage(songId: Long, newStage: DiscogsFetchStage, updatedAtMs: Long)

    /** Record one failed attempt at the CURRENT stage for [songId] —
     *  increments [PendingDiscogsEnrichmentEntity.attemptCount], refreshes
     *  [PendingDiscogsEnrichmentEntity.lastAttemptAtMs]. Does NOT itself
     *  transition [PendingDiscogsEnrichmentEntity.stage] — mirrors
     *  [com.voxmachinaaudio.player.data.enrichment.PendingEnrichmentDao.recordAttemptFailure]'s
     *  own "no threshold logic here" split. No-op if [songId] has no row. */
    @Query(
        "UPDATE pending_discogs_enrichment SET attemptCount = attemptCount + 1, " +
            "lastAttemptAtMs = :attemptAtMs WHERE songId = :songId"
    )
    suspend fun recordAttemptFailure(songId: Long, attemptAtMs: Long)

    /**
     * Atomic terminal-failure transition — a SINGLE `UPDATE` statement,
     * crash-safe with no `@Transaction` needed (SQLite's own per-statement
     * atomicity), mirroring
     * [com.voxmachinaaudio.player.data.enrichment.PendingEnrichmentDao.recordTerminalFailureAndAdvance].
     * Used for the bounded ceiling (attempt/age exhausted) and a
     * deterministic genuine no-match. No-op if [songId] has no row.
     */
    @Query(
        "UPDATE pending_discogs_enrichment SET attemptCount = 0, lastAttemptAtMs = :attemptAtMs, " +
            "failureReason = :failureReason, stage = :newStage, updatedAtMs = :updatedAtMs " +
            "WHERE songId = :songId"
    )
    suspend fun recordTerminalFailureAndAdvance(
        songId: Long,
        attemptAtMs: Long,
        failureReason: String?,
        newStage: DiscogsFetchStage,
        updatedAtMs: Long,
    )

    /**
     * **Re-admission — the stale-terminal-row sweep's own write side.**
     * Resets [songId]'s row back to [DiscogsFetchStage.SEARCH],
     * clearing [PendingDiscogsEnrichmentEntity.attemptCount]/
     * [PendingDiscogsEnrichmentEntity.failureReason] (a fresh start — mirrors
     * [advanceStage]'s own contract) AND stamping
     * [PendingDiscogsEnrichmentEntity.admittedAtGeneration] to the song's
     * CURRENT [com.voxmachinaaudio.player.data.db.SongEntity.enrichmentWriteBackGeneration]
     * (the caller, [DiscogsFetchPass], reads that live value and passes it
     * here — this DAO does not itself join `songs`, keeping the write a
     * single-table statement). Only ever called against a row currently at
     * [DiscogsFetchStage.DONE] or [DiscogsFetchStage.FAILED]
     * ([findStaleTerminalRows]'s own predicate); no-op if [songId] has no
     * row.
     *
     * **Independent of `readmitCount` bookkeeping — deliberately.** This
     * method fires on TAG staleness (a song's own keying tags changed since
     * the row last resolved, [findStaleTerminalRows]'s own
     * generation-mismatch predicate) and does NOT touch
     * [PendingDiscogsEnrichmentEntity.readmitCount] — a tag edit is not a
     * re-admission chargeable against any lifetime cap; this is the ONLY
     * automatic re-admission mechanism this table carries.
     *
     * **Resets `createdAtMs`.** A freshly tag-staled row is, by every
     * meaningful measure, a NEW SEARCH-stage attempt cycle — a per-cycle
     * age-gate reset.
     */
    @Query(
        "UPDATE pending_discogs_enrichment SET stage = 'SEARCH', attemptCount = 0, " +
            "failureReason = NULL, admittedAtGeneration = :currentGeneration, " +
            "createdAtMs = :updatedAtMs, updatedAtMs = :updatedAtMs WHERE songId = :songId"
    )
    suspend fun recordReAdmission(songId: Long, currentGeneration: Long, updatedAtMs: Long)

    /**
     * **Re-query staleness — the sweep's own read side.** A terminal
     * (`DONE`/`FAILED`) row whose [PendingDiscogsEnrichmentEntity.admittedAtGeneration]
     * snapshot no longer matches the owning song's LIVE
     * [com.voxmachinaaudio.player.data.db.SongEntity.enrichmentWriteBackGeneration] —
     * an enrichment-apply write landed on this song since this row last
     * resolved. `INNER JOIN songs` — a row whose song no longer
     * exists (re-key/removal) has nothing to compare against and is
     * correctly absent, mirrors
     * [com.voxmachinaaudio.player.data.enrichment.PendingEnrichmentDao.submittableFingerprintCandidates]'s
     * own orphan-exclusion posture.
     *
     * Read as [findStaleTerminalRowsPage] pages in `songId` order ([drainKeyset]), drained before the
     * caller's first re-admission write.
     */
    suspend fun findStaleTerminalRows(): List<PendingDiscogsEnrichmentEntity> =
        drainKeyset(SONGS_PAGE_SIZE, { it.songId }, ::findStaleTerminalRowsPage)

    /** One bounded page of [findStaleTerminalRows]: the stale terminal rows after [afterId], in `songId` order. */
    @Query(
        "SELECT pde.* FROM pending_discogs_enrichment AS pde " +
            "INNER JOIN songs ON songs.id = pde.songId " +
            "WHERE pde.stage IN ('DONE', 'FAILED') " +
            "AND songs.enrichmentWriteBackGeneration != pde.admittedAtGeneration " +
            "AND pde.songId > :afterId ORDER BY pde.songId LIMIT :limit"
    )
    suspend fun findStaleTerminalRowsPage(afterId: Long, limit: Int): List<PendingDiscogsEnrichmentEntity>

    /**
     * **The manual, whole-leg re-admit write.**
     *
     * **DELETE, not UPDATE-reset.**
     * Mirrors
     * [com.voxmachinaaudio.player.data.enrichment.PendingEnrichmentDao.deleteAllForRestart]'s
     * own design — see that method's KDoc for the AcoustID-side defect a
     * reset-in-place row has (a reset-in-place FINGERPRINT row is invisible to
     * `fingerprintCandidates()`'s admission query forever). The Discogs leg is
     * given the same DELETE shape for a genuinely uniform "tabula rasa" restart
     * across both legs (both legs re-enter through the SAME admission path —
     * [DiscogsAdmissionCandidateDao.discogsAdmissionCandidates]'s
     * own `pde.songId IS NULL` predicate — rather than one leg re-entering
     * via admission and the other via a stage-walk of an in-place-reset row)
     * and to avoid stale-field residue.
     *
     * **No `songId =` filter — every row is deleted.** No collision-boundary
     * guard needed — this table carries no `attestedAtMs` column at all
     * (Discogs enrichment has no submission/attestation pool of its own to
     * collide with), so this write is unconditional over the whole table.
     *
     * Admission ([DiscogsFetchPass.admitEligibleSongs]) inserts
     * a brand-new row with `readmitCount = 0` by construction, so the restart
     * resets that count trivially.
     *
     * Always called inside the SAME `db.withTransaction` block as
     * [DiscogsCandidateDao.deleteAll] ([DiscogsIdentificationRestart]'s own
     * KDoc). **Not load-bearing against orphans** — [DiscogsCandidateEntity]
     * DOES declare `onDelete = ForeignKey.CASCADE` against this table (see
     * that class's own class KDoc), so deleting these pending rows alone
     * would already cascade-clean `discogs_candidate` behind them; the
     * explicit whole-table [DiscogsCandidateDao.deleteAll] call is kept as
     * belt-and-suspenders table-scoped clarity, not because orphans would
     * otherwise survive.
     *
     * **Distinct from [recordReAdmission]** — this is a SECOND, independent
     * re-admission mechanism (manual, listener-initiated, whole-table), not
     * a widening of the tag-staleness sweep.
     */
    @Query("DELETE FROM pending_discogs_enrichment")
    suspend fun deleteAllForRestart()

    /**
     * **The confirm dialog's own scope-count read.** Mirrors
     * [com.voxmachinaaudio.player.data.enrichment.PendingEnrichmentDao.countEligibleForRestart]
     * — queried once at pill-tap time, the whole-table count (no guard,
     * same as [deleteAllForRestart] itself).
     */
    @Query("SELECT COUNT(*) FROM pending_discogs_enrichment")
    suspend fun countEligibleForRestart(): Int

    /** Delete the queue row for [songId] — disposable bookkeeping, mirrors
     *  [com.voxmachinaaudio.player.data.enrichment.PendingEnrichmentDao.deleteBySongId].
     *  No current caller. */
    @Query("DELETE FROM pending_discogs_enrichment WHERE songId = :songId")
    suspend fun deleteBySongId(songId: Long)

    /**
     * Withdraw every queue row, at any stage, whose song is present and fails the write fence
     * ([WRITABLE_FORMAT_FENCE_SQL]). The row's `discogs_candidate` children cascade. The Discogs
     * queue admits only files the Engine can write tags to, so this removes rows queued before
     * that rule or for a song whose format has since changed. A row whose song row is absent is
     * kept (a rescan that refills `songs` must not empty the queue).
     *
     * The fence yields NULL for a null `mimeType` (`NULL IN (...)`), and `NOT NULL` is NULL, so
     * the fence is wrapped in `COALESCE(..., 0)`: a null-MIME song fails the fence and is withdrawn.
     */
    @Query(
        "DELETE FROM pending_discogs_enrichment WHERE songId IN (" +
            "SELECT songs.id FROM songs WHERE NOT COALESCE((" + WRITABLE_FORMAT_FENCE_SQL + "), 0))"
    )
    suspend fun deleteWriteFenced()

    /** Total row count — future queue-size diagnostic. */
    @Query("SELECT COUNT(*) FROM pending_discogs_enrichment")
    suspend fun count(): Int

    /** Live query over every `pending_discogs_enrichment` row — the review queue's
     *  candidate-source read ([com.voxmachinaaudio.player.data.enrichment.discogs.DiscogsReviewRepository]),
     *  mirrors [com.voxmachinaaudio.player.data.enrichment.PendingEnrichmentDao.observeAll].
     *  The table is genuinely empty until the egress consent
     *  flag is flipped ON (this DAO's own dormant-until-consent
     *  posture). One `List` per emission: [pendingPage] pages drained in `songId` order and
     *  re-read on every committed change to the table ([pendingChangeTicker]). */
    fun observeAll(): Flow<List<PendingDiscogsEnrichmentEntity>> =
        tickerDrain(pendingChangeTicker()) {
            drainKeyset(SONGS_PAGE_SIZE, { it.songId }, ::pendingPage)
        }

    /** One bounded page of [observeAll]: the rows after [afterId] in `songId` order (9 columns, one
     *  short text: about 0.3 KB a row, 200 rows is 0.06 MB). */
    @Query("SELECT * FROM pending_discogs_enrichment WHERE songId > :afterId ORDER BY songId LIMIT :limit")
    suspend fun pendingPage(afterId: Long, limit: Int): List<PendingDiscogsEnrichmentEntity>

    /** Change ticker for [observeAll]: one emission per committed change to the table, a cue to
     *  re-read, not a value. Never add `distinctUntilChanged`. */
    @Query("SELECT COUNT(*) FROM pending_discogs_enrichment")
    fun pendingChangeTicker(): Flow<Long>
}
