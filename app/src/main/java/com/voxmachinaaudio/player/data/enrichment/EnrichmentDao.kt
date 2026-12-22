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
import com.voxmachinaaudio.player.data.db.SONGS_PAGE_SIZE
import com.voxmachinaaudio.player.data.db.drainKeyset
import com.voxmachinaaudio.player.data.db.readPayloadInPieces
import com.voxmachinaaudio.player.data.db.tickerDrain
import kotlinx.coroutines.flow.Flow

/**
 * DAO over `enrichment_records`.
 *
 * Minimal CRUD + the re-anchor primitive the two-phase rebind (anchor-CURRENT,
 * then REBIND-TO-OBSERVED) calls.
 *
 * **The tag backup never travels in a row.** `backupTagBlob` can be larger than one CursorWindow, so
 * every row read returns [EnrichmentRecordRow], which leaves it out, and [readBackupTagBlob] reads it
 * in pieces. Writes name their columns, so no write copies the stored row back and none replaces a
 * row that holds a backup.
 */
@Dao
interface EnrichmentDao {

    /** Point lookup by the live `songId`: the row without its backup, or null. */
    @Query(
        "SELECT songId, fingerprint, bitDepth, sampleRate, mimeType, fileSize, canonicalLocation, " +
        "fileName, backupCapturedAtMs, appliedFieldsJson, appliedProvenanceJson, appliedAtMs, " +
        "lastRevertedAtMs, batchId, orphanedSinceMs, (backupTagBlob IS NOT NULL) AS hasBackup " +
        "FROM enrichment_records WHERE songId = :songId"
    )
    suspend fun findBySongId(songId: Long): EnrichmentRecordRow?

    /** Inserts [row] unless one with its `songId` exists, which is left untouched.
     *  @return the new rowid, or -1 when a row exists. */
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertIfAbsent(row: EnrichmentEntity): Long

    /**
     * The backup commit, made before a tag write dispatches. [candidate] carries the anchor stamp of
     * the file about to be written and the tag block just captured from it. With no row, [candidate]
     * is inserted. An existing row takes the anchor columns; it takes the backup and its time only if
     * it has none (a sidecar-art anchoring row), because a stored backup is immutable. Its applied,
     * batch and revert columns are not written.
     */
    @Transaction
    suspend fun commitBackup(candidate: EnrichmentEntity) {
        if (insertIfAbsent(candidate) != -1L) return
        updateAnchor(
            songId = candidate.songId,
            fingerprint = candidate.fingerprint,
            bitDepth = candidate.bitDepth,
            sampleRate = candidate.sampleRate,
            mimeType = candidate.mimeType,
            fileSize = candidate.fileSize,
            canonicalLocation = candidate.canonicalLocation,
            fileName = candidate.fileName,
        )
        setBackupIfAbsent(candidate.songId, candidate.backupTagBlob, candidate.backupCapturedAtMs)
    }

    /** [commitBackup]'s anchor stamp on an existing row. */
    @Query(
        "UPDATE enrichment_records SET fingerprint = :fingerprint, bitDepth = :bitDepth, " +
            "sampleRate = :sampleRate, mimeType = :mimeType, fileSize = :fileSize, " +
            "canonicalLocation = :canonicalLocation, fileName = :fileName WHERE songId = :songId"
    )
    suspend fun updateAnchor(
        songId: Long,
        fingerprint: String,
        bitDepth: Int?,
        sampleRate: Int?,
        mimeType: String?,
        fileSize: Long?,
        canonicalLocation: String?,
        fileName: String?,
    )

    /** [commitBackup]'s backup for an existing row. Matches no row that already holds one. */
    @Query(
        "UPDATE enrichment_records SET backupTagBlob = :backupTagBlob, " +
            "backupCapturedAtMs = :backupCapturedAtMs WHERE songId = :songId AND backupTagBlob IS NULL"
    )
    suspend fun setBackupIfAbsent(songId: Long, backupTagBlob: ByteArray?, backupCapturedAtMs: Long?)

    /** Records what a tag write landed, with its batch ([batchId] null overwrites). */
    @Query(
        "UPDATE enrichment_records SET appliedFieldsJson = :appliedFieldsJson, " +
            "appliedProvenanceJson = :appliedProvenanceJson, appliedAtMs = :appliedAtMs, " +
            "batchId = :batchId WHERE songId = :songId"
    )
    suspend fun updateApplied(
        songId: Long,
        appliedFieldsJson: String?,
        appliedProvenanceJson: String?,
        appliedAtMs: Long,
        batchId: String?,
    )

    /** Records an applied change that is not part of a tag write; `batchId` is left as it is. */
    @Query(
        "UPDATE enrichment_records SET appliedFieldsJson = :appliedFieldsJson, " +
            "appliedProvenanceJson = :appliedProvenanceJson, appliedAtMs = :appliedAtMs " +
            "WHERE songId = :songId"
    )
    suspend fun updateAppliedKeepingBatch(
        songId: Long,
        appliedFieldsJson: String?,
        appliedProvenanceJson: String?,
        appliedAtMs: Long,
    )

    /** Records what is still applied after a revert, and when it happened, in one statement;
     *  `appliedAtMs` and `batchId` are left as they are. */
    @Query(
        "UPDATE enrichment_records SET appliedFieldsJson = :appliedFieldsJson, " +
            "appliedProvenanceJson = :appliedProvenanceJson, lastRevertedAtMs = :lastRevertedAtMs " +
            "WHERE songId = :songId"
    )
    suspend fun updateAppliedOnRevert(
        songId: Long,
        appliedFieldsJson: String?,
        appliedProvenanceJson: String?,
        lastRevertedAtMs: Long,
    )

    /** The tag backup of [songId], read in pieces from one snapshot; null for no row or no backup. */
    @Transaction
    suspend fun readBackupTagBlob(songId: Long): ByteArray? = readPayloadInPieces(
        length = { backupTagBlobLength(songId) },
        piece = { start, count -> backupTagBlobPiece(songId, start, count) },
    )

    /** Byte length of the stored backup; null for no row or no backup. Use [readBackupTagBlob]. */
    @Query("SELECT length(backupTagBlob) FROM enrichment_records WHERE songId = :songId")
    suspend fun backupTagBlobLength(songId: Long): Long?

    /** [count] bytes of the stored backup from the 1-based position [start]. Use [readBackupTagBlob]. */
    @Query("SELECT substr(backupTagBlob, :start, :count) FROM enrichment_records WHERE songId = :songId LIMIT 1")
    suspend fun backupTagBlobPiece(songId: Long, start: Long, count: Int): ByteArray?

    /**
         * Re-key a stored row from [oldSongId] to [newSongId] in place — the
         * bare re-anchor primitive for the two-leg rebind:
         *  1. **anchor-CURRENT** — called with `oldSongId == newSongId` is
         *     never needed for this leg; the row is simply inserted/updated
         *     already keyed at the pre-write `songId` via [commitBackup].
         *  2. **rebind-to-OBSERVED** — called post-swap/post-re-read with
         *     `oldSongId` = the pre-write id, `newSongId` = the actual observed
         *     post-re-read id main holds directly (never a fingerprint-match
         *     guess — see [EnrichmentEntity] class KDoc contrasting
         *     [com.voxmachinaaudio.player.data.loudness.LoudnessAnchor]'s
         *     defeated cascade).
         *
         * A bare `UPDATE`, not an upsert/REPLACE — if [newSongId] already names
         * an existing row this throws `SQLiteConstraintException` rather than
         * silently overwriting it (same posture as
         * [com.voxmachinaaudio.player.data.loudness.LoudnessMeasurementDao.reKeyWithFileSizeRefresh]'s
         * own KDoc). This method does not guard the collision — the caller owns
         * that check (see [reanchorGuarded]), mirroring
         * [com.voxmachinaaudio.player.data.loudness.LoudnessMeasurementDao.remapOne]'s
         * destination-existence guard.
         */
    @Query("UPDATE enrichment_records SET songId = :newSongId WHERE songId = :oldSongId")
    suspend fun reanchorSongId(oldSongId: Long, newSongId: Long)

    /**
         * Guarded re-anchor (rebind-to-OBSERVED leg).
         * [reanchorSongId] alone is a bare `UPDATE` that THROWS on a
         * `songId` PK collision (see its own KDoc); this wraps it in a
         * `@Transaction` with a SAME-transaction destination-existence
         * re-check, mirroring
         * [com.voxmachinaaudio.player.data.loudness.LoudnessMeasurementDao.remapOne]'s
         * exact guard posture (destination-existence check + conditional write,
         * atomic with respect to each other — never a stale read from before
         * the transaction opened). [TagWriteBackOrchestrator] is the intended
         * caller; it never calls bare [reanchorSongId] directly for this leg,
         * closing the TOCTOU window a caller-side (non-transactional) check
         * would otherwise leave open.
         *
         * `oldSongId == newSongId` is never a collision (mirrors [LoudnessMeasurementDao.remapOne]'s
         * identical carve-out) — [findBySongId] would trivially find the row's
         * own current self at the destination in that case.
         *
         * **Two production callers.** [TagWriteBackOrchestrator] and
         * [EnrichmentAnchorReconciler]; the latter calls this on its own
         * scan-completion-triggered pass, to remap a row whose live song was
         * re-keyed by some OTHER path (a library rebuild, not this row's own
         * write). The two callers can race — a `writeBack` re-key and a
         * reconcile pass both observing the same stale `oldSongId` around the
         * same scan-completion event. Self-healing: this
         * method's own destination-existence guard means at most ONE of the two
         * concurrent calls actually applies (the other sees a non-null
         * `findBySongId(newSongId)` and returns `false`, per this KDoc's own
         * `@return` contract below) — no double-write, no thrown collision. If
         * the LOSING call was the "correct" one from a caller's momentary point
         * of view, the row simply stays at its pre-call id; the
         * post-write fingerprint stamp lets a LATER reconcile pass re-match and
         * re-anchor it then — no data loss, just a deferred re-anchor. This is an
         * accepted seam, not a defect.
         *
         * @param refreshFileSize Non-null only for a tier-2 (metadata-only
         *   retag) accepted match — the live song's current `fileSize` to write
         *   in place of the stale stored anchor value, mirroring
         *   [com.voxmachinaaudio.player.data.loudness.LoudnessMeasurementDao.remapOne]'s
         *   own `refreshFileSize` parameter so a tier-2-matched row can return
         *   to STRICT-tier matching on a later pass instead of being stuck at
         *   tier-2 forever. Null (the default) for the common STRICT-tier case
         *   and for [TagWriteBackOrchestrator]'s own call, which never resolves
         *   through the tiered anchor cascade at all — leaves `fileSize`
         *   untouched.
         * @return `true` if the reanchor applied; `false` if skipped because
         *   [newSongId] already names a DIFFERENT existing row — a concurrent
         *   writer's fresh row outranks the remapped stale one, same precedence
         *   law as [LoudnessMeasurementDao.remapOne]. Never throws.
         */
    @Transaction
    suspend fun reanchorGuarded(oldSongId: Long, newSongId: Long, refreshFileSize: Long? = null): Boolean {
        if (oldSongId != newSongId) {
            val destinationExisting = findBySongId(newSongId)
            if (destinationExisting != null) return false
        }
        if (refreshFileSize != null) {
            reanchorSongIdWithFileSizeRefresh(oldSongId, newSongId, refreshFileSize)
        } else {
            reanchorSongId(oldSongId, newSongId)
        }
        return true
    }

    /** [reanchorSongId] sibling that ALSO refreshes the row's stored
     *  [EnrichmentEntity.fileSize] to [newFileSize] in the same statement —
     *  the tier-2 (METADATA_RETAG) match path's primitive, called only from
     *  [reanchorGuarded] (never call directly — same collision-guard
     *  reasoning as [reanchorSongId]'s own KDoc). Mirrors
     *  [com.voxmachinaaudio.player.data.loudness.LoudnessMeasurementDao.reKeyWithFileSizeRefresh]. */
    @Query("UPDATE enrichment_records SET songId = :newSongId, fileSize = :newFileSize WHERE songId = :oldSongId")
    suspend fun reanchorSongIdWithFileSizeRefresh(oldSongId: Long, newSongId: Long, newFileSize: Long?)

    /** Explicit delete by `songId` — revert-to-"never enriched" scope
         *  (removing the row entirely, distinct from
         *  [EnrichmentEntity.lastRevertedAtMs] which records a partial-field
         *  restore that keeps the row). */
    @Query("DELETE FROM enrichment_records WHERE songId = :songId")
    suspend fun deleteBySongId(songId: Long)

    /** Total row count — feeds an Applied-history / Library
         *  Management surface count. */
    @Query("SELECT COUNT(*) FROM enrichment_records")
    suspend fun count(): Int


    /**
         * Every row sharing [batchId] — the STRONG-FORM batch-undo group key
         * (see class KDoc [EnrichmentEntity.batchId]). The sole lookup
         * [com.voxmachinaaudio.player.data.enrichment.revert.RevertOrchestrator.revertBatch]
         * needs to enumerate a scope's target rows before reverting each via the
         * single-row path.
         */
    suspend fun findByBatchId(batchId: String): List<EnrichmentRecordRow> =
        drainKeyset(SONGS_PAGE_SIZE, { it.songId }) { afterId, limit ->
            findByBatchIdPage(batchId, afterId, limit)
        }

    /** One bounded page of [findByBatchId]: the rows of the batch after [afterId], in `songId` order. */
    @Query(
        "SELECT songId, fingerprint, bitDepth, sampleRate, mimeType, fileSize, canonicalLocation, " +
        "fileName, backupCapturedAtMs, appliedFieldsJson, appliedProvenanceJson, appliedAtMs, " +
        "lastRevertedAtMs, batchId, orphanedSinceMs, (backupTagBlob IS NOT NULL) AS hasBackup " +
        "FROM enrichment_records WHERE batchId = :batchId AND songId > :afterId ORDER BY songId LIMIT :limit"
    )
    suspend fun findByBatchIdPage(batchId: String, afterId: Long, limit: Int): List<EnrichmentRecordRow>

    /**
         * Batched point lookup by `songId` — the primitive
         * [com.voxmachinaaudio.player.data.enrichment.revert.RevertOrchestrator.revertAlbum]
         * uses after resolving an album's member `songId`s via
         * [com.voxmachinaaudio.player.data.db.SongDao.songIdsByAlbum] (no new
         * album-key derivation here; see that DAO method's
         * own precedent). One [findBySongId] point lookup per id, in `songId` order, so there is no
         * `IN (...)` bind list to bound.
         */
    suspend fun findBySongIds(songIds: List<Long>): List<EnrichmentRecordRow> =
        songIds.distinct().sorted().mapNotNull { findBySongId(it) }

    /**
         * Applied-history stream — every row with a non-null [EnrichmentEntity.appliedFieldsJson]
         * (something is CURRENTLY applied), newest-`appliedAtMs`-first. `Flow`,
         * mirroring [com.voxmachinaaudio.player.data.db.SongDao.allSongs]'s
         * own live-query idiom — Room re-emits on every `enrichment_records`
         * write. Data-layer only; feeds the Applied-history UI.
         *
         * **Discriminator.** The discriminator is [EnrichmentEntity.appliedFieldsJson],
         * NOT [EnrichmentEntity.appliedAtMs] — [appliedAtMs] means "a write
         * landed at this time" and is re-stamped on EVERY successful
         * [com.voxmachinaaudio.player.data.enrichment.writeback.TagWriteBackOrchestrator.writeBack]
         * call INCLUDING a revert (`writeBack` cannot distinguish "forward
         * apply" from "restore" — both are ordinary writes to it). Only
         * [appliedFieldsJson] is actually cleared to null by
         * [com.voxmachinaaudio.player.data.enrichment.revert.RevertOrchestrator]'s
         * revert-marking choice (see that class's KDoc) — using [appliedAtMs] as
         * the "currently applied" test would leave a just-reverted row still
         * matching every query here, making it silently RE-ELIGIBLE for
         * `revertAll`/the manifest (a second write would run under an approval
         * given for "revert," never "re-apply"). Every site that tests this
         * predicate uses [appliedFieldsJson].
         */
    fun appliedHistory(): Flow<List<EnrichmentRecordRow>> =
        tickerDrain(enrichmentChangeTicker()) {
            drainKeyset(SONGS_PAGE_SIZE, { it.songId }, ::appliedPage)
                .sortedWith(compareByDescending<EnrichmentRecordRow> { it.appliedAtMs })
        }

    /**
     * One bounded page of [appliedHistory]: the currently-applied rows after [afterId] in `songId`
     * order. [appliedHistory] sorts the assembled list `appliedAtMs` newest-first, a null last, as the
     * former `ORDER BY appliedAtMs DESC` did.
     */
    @Query(
        "SELECT songId, fingerprint, bitDepth, sampleRate, mimeType, fileSize, canonicalLocation, " +
        "fileName, backupCapturedAtMs, appliedFieldsJson, appliedProvenanceJson, appliedAtMs, " +
        "lastRevertedAtMs, batchId, orphanedSinceMs, (backupTagBlob IS NOT NULL) AS hasBackup " +
        "FROM enrichment_records WHERE appliedFieldsJson IS NOT NULL AND songId > :afterId " +
            "ORDER BY songId LIMIT :limit"
    )
    suspend fun appliedPage(afterId: Long, limit: Int): List<EnrichmentRecordRow>

    /**
     * Change ticker for [appliedHistory]: one emission per committed change to `enrichment_records`
     * (Room's invalidation tracker, no equality dedupe, UPDATE-only writes included), a cue to
     * re-read, not a value. Never add `distinctUntilChanged`.
     */
    @Query("SELECT COUNT(*) FROM enrichment_records")
    fun enrichmentChangeTicker(): Flow<Long>

    /** Suspend one-shot sibling of [appliedHistory] — every currently-applied
         *  row (see [appliedHistory] KDoc for why [EnrichmentEntity.appliedFieldsJson],
         *  not [EnrichmentEntity.appliedAtMs], is the discriminator), in `songId` order,
         *  read as [appliedPage] pages ([drainKeyset]).
         *  [com.voxmachinaaudio.player.data.enrichment.revert.RevertOrchestrator.revertAll]'s
         *  target-enumeration query; a `Flow` collect for a single-shot batch
         *  action would be the wrong shape (no live-recompute needed mid-batch). */
    suspend fun allApplied(): List<EnrichmentRecordRow> =
        drainKeyset(SONGS_PAGE_SIZE, { it.songId }, ::appliedPage)

    /**
         * Revert-marking stamp — sets ONLY [EnrichmentEntity.lastRevertedAtMs];
         * does not touch any other column. [com.voxmachinaaudio.player.data.enrichment.revert.RevertOrchestrator]
         * calls this AFTER [com.voxmachinaaudio.player.data.enrichment.writeback.TagWriteBackOrchestrator.writeBack]
         * (the restore-motion) itself already reported [com.voxmachinaaudio.player.data.enrichment.writeback.WriteBackOutcome.Success] —
         * `writeBack`'s own `rebind()` step has, by that point, already cleared
         * `appliedFieldsJson`/`appliedProvenanceJson` to null and re-stamped
         * `appliedAtMs` to the restore's OWN landing time (the revert-marking
         * choice); this bare `UPDATE` adds the ONE
         * fact `writeBack` cannot know about itself — that this particular write
         * WAS a revert, not a forward apply.
         */
    @Query("UPDATE enrichment_records SET lastRevertedAtMs = :atMs WHERE songId = :songId")
    suspend fun stampReverted(songId: Long, atMs: Long)

    // Discriminator is `appliedFieldsJson IS NOT NULL`, NOT `appliedAtMs` —
    // see [appliedHistory] KDoc for the full rationale.

    /** Count of currently-applied rows — the `revertAll` scope's manifest count. */
    @Query("SELECT COUNT(*) FROM enrichment_records WHERE appliedFieldsJson IS NOT NULL")
    suspend fun countApplied(): Int

    /** Count of currently-applied rows sharing [batchId] — the `revertBatch`
     *  scope's manifest count. */
    @Query("SELECT COUNT(*) FROM enrichment_records WHERE batchId = :batchId AND appliedFieldsJson IS NOT NULL")
    suspend fun countAppliedByBatch(batchId: String): Int

    /**
     * Count of currently-applied rows for songs in album [albumId] — the
     * `revertAlbum` scope's manifest count. A direct SQL join against
     * `songs` (same database, Room permits cross-table `@Query`s freely) —
     * more efficient than resolving [com.voxmachinaaudio.player.data.db.SongDao.songIdsByAlbum]
     * then chunked-`IN`-ing through [findBySongIds] just to count, though
     * [com.voxmachinaaudio.player.data.enrichment.revert.RevertOrchestrator.revertAlbum]
     * itself DOES use that Kotlin-side path (it needs the actual rows to
     * revert, not just a count).
     */
    @Query(
        "SELECT COUNT(*) FROM enrichment_records er " +
            "INNER JOIN songs s ON s.id = er.songId " +
            "WHERE s.albumId = :albumId AND er.appliedFieldsJson IS NOT NULL"
    )
    suspend fun countAppliedByAlbum(albumId: Long): Int

    // [EnrichmentAnchorReconciler]'s own primitives. Mirror [reanchorGuarded]'s
    // existing reuse posture; the reconciler is the sole production caller.

    /** Whole-store read for the reconciler's orphan sweep — one row per enriched song, read as
     *  [allRowsPage] pages in `songId` order ([drainKeyset]). Mirrors
     *  [com.voxmachinaaudio.player.data.loudness.LoudnessMeasurementDao.allRowsForExport]. */
    suspend fun allRows(): List<EnrichmentRecordRow> =
        drainKeyset(SONGS_PAGE_SIZE, { it.songId }, ::allRowsPage)

    /** One bounded page of [allRows]: the rows after [afterId]. */
    @Query(
        "SELECT songId, fingerprint, bitDepth, sampleRate, mimeType, fileSize, canonicalLocation, " +
        "fileName, backupCapturedAtMs, appliedFieldsJson, appliedProvenanceJson, appliedAtMs, " +
        "lastRevertedAtMs, batchId, orphanedSinceMs, (backupTagBlob IS NOT NULL) AS hasBackup " +
        "FROM enrichment_records WHERE songId > :afterId ORDER BY songId LIMIT :limit"
    )
    suspend fun allRowsPage(afterId: Long, limit: Int): List<EnrichmentRecordRow>

    /** Stamp the orphan-onset clock — ONLY if not already set (preserve the
         *  original onset across passes, never restart the 5-day window on a
         *  row that is STILL orphaned on a later pass). */
    @Query("UPDATE enrichment_records SET orphanedSinceMs = :atMs WHERE songId = :songId AND orphanedSinceMs IS NULL")
    suspend fun setOrphanedSince(songId: Long, atMs: Long)

    /** Clear the orphan clock — called when a row is re-anchored to a live
     *  song (a fresh 5-day window starts if it is ever re-orphaned later). */
    @Query("UPDATE enrichment_records SET orphanedSinceMs = NULL WHERE songId = :songId")
    suspend fun clearOrphanedSince(songId: Long)

    /**
         * Clear the orphan clock on EVERY currently-live row.
         * [clearOrphanedSince] alone only fires from THIS reconciler's
         * own remap step (a row this pass just resolved from orphan candidate to
         * a live id) — it is never called when a row rejoins the live set by any
         * OTHER path: [com.voxmachinaaudio.player.data.enrichment.writeback.TagWriteBackOrchestrator.rebind]'s
         * own re-key, or a same-`songId` resurrection (a row whose `songId` was
         * never orphan-swept at all because it stayed in the live set the whole
         * time, so [setOrphanedSince]/[clearOrphanedSince] never touched its
         * clock either way).
         *
         * **The defect this closes.** A row transiently orphaned (clocked at
         * `T0`) that later rejoins the live set via one of those OTHER paths
         * carries the stale `T0` clock into its live identity — untouched,
         * because nothing ever cleared it. If that same row is genuinely
         * re-orphaned later, [setOrphanedSince]'s `WHERE orphanedSinceMs IS
         * NULL` guard no-ops against the already-non-null stale value (it exists
         * precisely to preserve an ALREADY-orphaned row's original onset — it
         * cannot distinguish "still orphaned since T0" from "was live, now
         * orphaned again, clock never cleared"), and the very next
         * [evictAgedOrphans] pass deletes the row with ZERO grace against the
         * ancient clock — destroying [EnrichmentEntity.backupTagBlob], the
         * irreplaceable pre-write tag backup this whole grace window exists to
         * protect.
         *
         * **The cure — enforce the invariant directly: "a live row carries no
         * clock."** Rather than chase every current and future re-attach call
         * site to remember to also call [clearOrphanedSince], this is called
         * once per [EnrichmentAnchorReconciler.runReconcile] pass, unconditionally,
         * against the WHOLE live set — clearing a stale clock left by ANY
         * re-attach path (this reconciler's own remap, `rebind`'s re-key, or a
         * same-`songId` resurrection), not just the ones this reconciler itself
         * performed.
         *
         * Correlated subquery (`songId IN (SELECT id FROM songs)`), not a
         * materialized id list — no bind-param limit regardless of live library
         * size, and the `orphanedSinceMs IS NOT NULL` leading predicate means
         * this only ever touches rows that actually carry a clock to clear (the
         * overwhelmingly common case — a healthy library with zero stale clocks
         * — is a fast no-op scan, not a whole-table write).
         */
    @Query(
        "UPDATE enrichment_records SET orphanedSinceMs = NULL " +
            "WHERE orphanedSinceMs IS NOT NULL AND songId IN (SELECT id FROM songs)"
    )
    suspend fun clearOrphanedSinceForLiveRows()

    /**
         * Evict orphans whose onset is older than [cutoffMs] AND that are STILL
         * not live (the correlated subquery guards against a resurrected-but-
         * stale-clock row being evicted out from under itself — and avoids any
         * bind-param limit an `IN (:ids)` form would carry).
         *
         * **Accepted wall-clock risk.** [EnrichmentAnchorReconciler]
         * drives [cutoffMs] off wall-clock `now()`, deliberately (that class's
         * own KDoc: [orphanedSinceMs] is PERSISTED and must survive a reboot,
         * which [android.os.SystemClock.elapsedRealtime] does not). This method
         * has no `sanityFloorMs` bound against a forward-jumped RTC (bad NTP
         * correction, manual clock set years into the future) inflating
         * [cutoffMs] and evicting every orphan regardless of TRUE age: such a
         * floor would only catch an apparent age beyond its own ~400-day
         * plausibility ceiling; a MODERATE forward jump (a mis-set month, a
         * "days" field fat-fingered as "months") would still clear the floor
         * and evict an honest, still-inside-its-grace-window backup, so the floor
         * is ineffective. The plain wall-clock risk is accepted — wall-clock
         * eviction cannot distinguish genuine 5-day age from a forward clock
         * jump of any magnitude; the clock-immune alternative (evicting by
         * rescan-count rather than elapsed wall-clock time) was weighed and
         * declined in favor of this simpler form. A moderate forward jump on an
         * orphaned row remains a real, accepted risk — documented, not hidden.
         */
    @Query(
        "DELETE FROM enrichment_records WHERE orphanedSinceMs IS NOT NULL AND orphanedSinceMs < :cutoffMs " +
            "AND songId NOT IN (SELECT id FROM songs)"
    )
    suspend fun evictAgedOrphans(cutoffMs: Long)
}
