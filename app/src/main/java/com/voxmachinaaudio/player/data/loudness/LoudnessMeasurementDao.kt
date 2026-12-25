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

package com.voxmachinaaudio.player.data.loudness

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import androidx.room.TypeConverters
import com.voxmachinaaudio.player.audio.assay.TempoGrid
import com.voxmachinaaudio.player.data.FilesystemScanPolicy
import com.voxmachinaaudio.player.data.db.SONGS_PAGE_SIZE
import com.voxmachinaaudio.player.data.db.drainKeyset

/**
 * DAO over `loudness_measurements`.
 *
 * All reads/writes here operate on the raw stored `songId` — the anchor-match
 * remap ([LoudnessAnchor]) and its ambiguity handling live in the pure
 * resolver, not in SQL. This DAO supplies the candidate rows the resolver
 * needs (by fingerprint, the indexed leading column) and the transactional
 * primitives the resolver's caller uses once a match (or non-match) is
 * decided.
 */
@Dao
interface LoudnessMeasurementDao {

    /**
     * Point lookup by the live `songId` — the hot path for playback-time gain
     * lookup (cache-first walk) and for the scanner's
     * cache-first skip-if-measured check. A hit here means no anchor
     * resolution is needed at all: the `songId` is still live.
     */
    @Query("SELECT * FROM loudness_measurements WHERE songId = :songId")
    suspend fun findBySongId(songId: Long): LoudnessMeasurementEntity?

    /**
     * The same row as [findBySongId], observed: Room re-emits whenever `loudness_measurements` is written (an invalidation, no polling), so the BassPrint readout
     * can re-derive its row facts the moment a re-measure lands under a playing track. Null while no row exists.
     * Known limits: it observes `loudness_measurements` only, so a change of the PARKED flag alone (the scan-failure table) does not re-emit; and the heretical lane's behaviour is unchanged by it.
     */
    @Query("SELECT * FROM loudness_measurements WHERE songId = :songId")
    fun observeBySongId(songId: Long): kotlinx.coroutines.flow.Flow<LoudnessMeasurementEntity?>

    /**
     * The beat grids of [songIds] that have a row and a song, with the columns that say whether the row still
     * describes the song. One `IN` list: the caller keeps it below the bind-parameter limit.
     */
    @Query(
        "SELECT m.songId AS songId, m.tempoGrid AS tempoGrid, m.fingerprint AS fingerprint, m.bitDepth AS bitDepth, " +
            "m.sampleRate AS sampleRate, m.mimeType AS mimeType, s.durationMs AS durationMs, " +
            "s.bitDepth AS songBitDepth, s.sampleRate AS songSampleRate, s.mimeType AS songMimeType " +
            "FROM loudness_measurements m JOIN songs s ON s.id = m.songId WHERE m.songId IN (:songIds)"
    )
    suspend fun tempoRows(songIds: List<Long>): List<TempoRow>

    /**
     * Upsert (INSERT OR REPLACE, keyed on `songId` PK). Whole-row replace only
     * — callers never partially update a row (a measurement commits
     * complete or not at all; there is no partial-column write path).
     */
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(row: LoudnessMeasurementEntity)

    /**
     * [upsert] that keeps what [row] does not carry from the row it replaces, when both measured the same audio: the
     * low-band scan scalars ([LoudnessMeasurementEntity.withLowBandScalarsPreservedFrom]; the assay harvest and the
     * restore of an archive without them cannot measure them, while a scan always does) and the tempo grid
     * ([LoudnessMeasurementEntity.withTempoPreservedFrom]; written only by a scan while tempo is wanted). Read and
     * write share one transaction, so a scan landing between them cannot be lost.
     */
    @Transaction
    suspend fun upsertPreserving(row: LoudnessMeasurementEntity) {
        val replaced = findBySongId(row.songId)
        upsert(row.withLowBandScalarsPreservedFrom(replaced).withTempoPreservedFrom(replaced))
    }

    /**
     * All stored candidates sharing [fingerprint] — the anchor cascade's
     * input set. Narrowed to the indexed leading column only; the resolver
     * ([LoudnessAnchor.resolve]) performs the remaining column comparisons
     * (including the tier-2 fileSize exclusion) in Kotlin, matching the
     * batched-join-then-pure-resolve shape
     * (`SanctumEventDao.allSongFingerprintGroups` / `resolveSongRefrainGroups`)
     * rather than encoding the tier cascade as SQL.
     */
    @Query(
        "SELECT songId, fingerprint, bitDepth, sampleRate, mimeType, fileSize " +
            "FROM loudness_measurements WHERE fingerprint = :fingerprint"
    )
    suspend fun anchorCandidatesByFingerprint(fingerprint: String): List<AnchorCandidateRow>

    /**
     * Re-key a stored row from [oldSongId] to [newSongId] in place, refreshing
     * the anchor's [LoudnessMeasurementEntity.fileSize] to [newFileSize] and
     * setting [LoudnessMeasurementEntity.reverifyPending] — the tier-2
     * (metadata-only retag) acceptance path. A no-op update if [oldSongId] no
     * longer exists (defensive; the caller is expected to have just read it).
     *
     * **This is a bare `UPDATE`, not an upsert/REPLACE.** It does NOT carry
     * `songId` PK REPLACE-on-conflict semantics — if [newSongId] already names
     * an existing row, SQLite's PRIMARY KEY uniqueness constraint makes this
     * `UPDATE` **throw** (a genuine PK collision on the `songId` write), it
     * does not silently overwrite the colliding row. Room propagates that as
     * an `SQLiteConstraintException` to the caller.
     *
     * **Never call directly — [remapOne] is the guarded caller.**
     * [remapOne] re-checks [findBySongId]
     * against [newSongId] BEFORE calling this method, inside the SAME
     * transaction, so the collision this method's own `UPDATE` would otherwise
     * throw on is never actually reached in production — a destination
     * collision is detected and SKIPPED one layer up, never thrown here. See
     * [bulkRemap]'s own KDoc for why an unguarded collision would roll back an
     * entire multi-entry batch.
     */
    @Query(
        "UPDATE loudness_measurements SET songId = :newSongId, fileSize = :newFileSize, " +
            "reverifyPending = 1 WHERE songId = :oldSongId"
    )
    suspend fun reKeyWithFileSizeRefresh(oldSongId: Long, newSongId: Long, newFileSize: Long?)

    /**
     * Bulk remap: applies every [RemapEntry], each as its OWN per-row
     * transaction with a write-time destination-existence re-check. The
     * reconciler is a writer against `loudness_measurements` alongside the
     * scanner/backfill/assay/restore writers, and MUST carry the same
     * commit-time-guard discipline they do — never a raw PK write
     * a concurrent writer's fresh row could collide with.
     *
     * **Why per-row transactions.** `reKeyWithFileSizeRefresh`/
     * `reKeySongIdOnly`'s raw `UPDATE ... SET songId = :newSongId` throws an
     * `SQLiteConstraintException` on a PK collision (see [reKeyWithFileSizeRefresh]'s KDoc) if [RemapEntry.newSongId]
     * ALREADY names an existing row — the exact scenario a concurrent
     * `BackfillWorker`/`QueueDomainScanner` pass freshly measuring that same
     * live song between this caller's read and its write produces. Wrapping
     * the ENTIRE entries list in ONE `@Transaction` with no destination guard
     * would let that one collision roll back the
     * ENTIRE batch — every OTHER successfully-resolved remap in the same
     * pass would be silently discarded alongside it.
     *
     * **Shape — mirrors [com.voxmachinaaudio.player.data.loudness.backup.LoudnessArchiveIo.commitRestore]'s
     * own per-row `db.withTransaction { read -> conditional write }` shape
     * (same precedence law: a fresh device measurement outranks a remapped
     * old row)**: each [RemapEntry] applies inside its OWN transaction via
     * [remapOne], which re-checks [findBySongId] against [RemapEntry.newSongId]
     * AT WRITE TIME (never a stale read from before this transaction opened —
     * SQLite's own transaction isolation makes a concurrent writer's commit
     * either fully visible to this re-check or not yet started). If a row
     * already exists at the destination, the remap is SKIPPED for that ONE
     * entry only — every other entry in the batch is unaffected — and the
     * skipped orphan (still at its stale `oldSongId`) falls through to
     * [deleteByIds] (the fresh row at `newSongId` already carries the
     * live, more-current measurement; the stale orphan is genuinely
     * superseded, never a wrong assignment).
     *
     * Intended caller: [com.voxmachinaaudio.player.data.loudness.LoudnessAnchorReconciler],
     * after it has run [LoudnessAnchor.resolve] per orphaned candidate group
     * and assembled the accepted (non-dropped) matches. Ambiguous/dropped
     * resolutions are never passed here — they are simply left as orphans
     * (see [deleteByIds]) for later re-measurement.
     *
     * @return The count of entries that ACTUALLY remapped (excludes
     *   destination-collision skips) — callers may use this for diagnostics;
     *   [LoudnessAnchorReconciler] does not currently consume it beyond
     *   proving the no-throw/no-partial-batch-loss property.
     */
    suspend fun bulkRemap(entries: List<RemapEntry>): Int {
        var appliedCount = 0
        for (entry in entries) {
            if (remapOne(entry)) appliedCount++
        }
        return appliedCount
    }

    /**
     * Per-row remap with a write-time destination-existence guard — see
     * [bulkRemap]'s own KDoc for the rationale.
     * `@Transaction`-scoped to THIS ONE entry only: the destination
     * re-check and the conditional write are atomic with respect to each
     * other, never a stale snapshot.
     *
     * Strict-tier matches ([RemapEntry.refreshFileSize] null) leave `fileSize`
     * untouched; tier-2 matches carry the live `fileSize` to refresh and are
     * flagged `reverifyPending`.
     *
     * **`oldSongId == newSongId` is never a collision (a metadata-only
     * retag whose songId did not change at all — e.g. a tag-block rewrite
     * with no MediaStore re-key).** [findBySongId] would trivially find the
     * row's OWN current self at the destination in that case; the guard below
     * only fires when [RemapEntry.newSongId] names a DIFFERENT row than the
     * one being remapped — never the row's own pre-image.
     *
     * @return `true` if the remap actually applied; `false` if it was skipped
     *   because a DIFFERENT row already exists at [RemapEntry.newSongId] (a
     *   concurrent writer's fresh measurement — precedence law: the fresh row
     *   wins, the stale orphan falls through to [deleteByIds]).
     */
    @Transaction
    suspend fun remapOne(entry: RemapEntry): Boolean {
        if (entry.oldSongId != entry.newSongId) {
            val destinationExisting = findBySongId(entry.newSongId)
            if (destinationExisting != null) {
                // A concurrent writer (BackfillWorker/QueueDomainScanner/assay)
                // already measured this live song fresh — that row outranks the
                // remapped old one (same precedence law as LoudnessArchiveIo.commitRestore:
                // a live/fresh measurement is never overwritten by a re-key).
                // Skip — never throw, never roll back sibling entries in the batch.
                return false
            }
        }
        if (entry.refreshFileSize != null) {
            reKeyWithFileSizeRefresh(entry.oldSongId, entry.newSongId, entry.refreshFileSize)
        } else {
            reKeySongIdOnly(entry.oldSongId, entry.newSongId)
        }
        return true
    }

    /** Re-key without touching `fileSize`/`reverifyPending` — the strict-tier
     *  (5/5 match) remap path, called only from [remapOne] (never call
     *  directly — same destination-collision-guard reasoning as
     *  [reKeyWithFileSizeRefresh]'s own KDoc). */
    @Query("UPDATE loudness_measurements SET songId = :newSongId WHERE songId = :oldSongId")
    suspend fun reKeySongIdOnly(oldSongId: Long, newSongId: Long)

    /**
     * Deletes the given explicit orphan `songId`s — bounded, chunked
     * internally to at most [FilesystemScanPolicy.SQLITE_MAX_BIND_PARAMS]
     * `IN (...)` bind parameters per statement.
     * **This is the bounded contract; it is live-wired**
     * ([LoudnessAnchorReconciler.runReconcile] is the sole production
     * caller, run every scan completion) — a library whose orphan count
     * exceeds the bind cap is an ordinary, expected case this method must
     * handle correctly, not a "perf concern" to defer.
     *
     * **Callers pass the already-materialized orphan `songId` list — NEVER
     * the live set.** A raw `DELETE ... WHERE songId NOT IN (:liveSongIds)`
     * binds the ENTIRE
     * live-song-id list — one bind var per live song — which both (a)
     * overflows SQLite's bind-parameter cap (999 on older builds, 32766 on
     * newer) once the library passes roughly that many songs, throwing at
     * reconciliation, and (b) is fundamentally UNSAFE to chunk: chunking a
     * `NOT IN` list inverts set logic (each chunk's `NOT IN` deletes every
     * row whose id sits in a DIFFERENT chunk, including live rows), wiping
     * the entire table across chunks. `IN (...)` union semantics have no
     * such hazard — each chunk's `DELETE ... WHERE songId IN (:chunk)` only
     * ever removes rows matching THAT chunk's ids, so chunking an explicit
     * orphan-id list is always correct regardless of chunk boundaries.
     *
     * **`emptyList()` guard is load-bearing — DO NOT remove.**
     * Kept as defensive
     * belt-and-suspenders even though an empty `IN ()` is itself vacuously
     * FALSE for every row (unlike `NOT IN ()`, which is
     * vacuously TRUE and would wipe the table) — an empty call should
     * still short-circuit before dispatching a query at all. See
     * [LoudnessMeasurementDaoTest] for the regression guard.
     */
    suspend fun deleteByIds(songIds: List<Long>) {
        if (songIds.isEmpty()) return
        songIds.chunked(FilesystemScanPolicy.SQLITE_MAX_BIND_PARAMS).forEach { chunk ->
            deleteByIdsChunk(chunk)
        }
    }

    /** Raw `IN (:ids)` delete for one bounded chunk — union semantics, safe
     *  to chunk (unlike a `NOT IN` form). Never call directly with
     *  an unbounded list; see [deleteByIds] for the mandatory chunking this
     *  bypasses. */
    @Query("DELETE FROM loudness_measurements WHERE songId IN (:ids)")
    suspend fun deleteByIdsChunk(ids: List<Long>)

    /** Total row count — feeds the progress-bar numerator. */
    @Query("SELECT COUNT(*) FROM loudness_measurements")
    suspend fun count(): Int

    /** Count of rows flagged [LoudnessMeasurementEntity.reverifyPending] —
     *  feeds a future backfill-ordering / diagnostic surface. */
    @Query("SELECT COUNT(*) FROM loudness_measurements WHERE reverifyPending = 1")
    suspend fun countReverifyPending(): Int

    /**
     * Every stored row, in full. Two consumers:
     *  - [com.voxmachinaaudio.player.data.loudness.backup.LoudnessArchiveIo.collect],
     *    which maps each row to a [com.voxmachinaaudio.player.data.loudness.backup.LoudnessArchive.Row]
     *    — carrying every column EXCEPT [LoudnessMeasurementEntity.songId] (the
     *    never-mirror law; see that class's KDoc).
     *  - [com.voxmachinaaudio.player.data.loudness.backup.LoudnessMeasurementExporter.collectRows],
     *    which joins each row against its live `songs` entry (by `songId`,
     *    kept internal to that function — never re-exported) to produce the
     *    path-keyed CSV export.
     *
     * `SELECT *` is safe here unlike the library-scale `songs` table's own
     * retired `SELECT *` idiom — this table is bounded by measured-track
     * count, not raw file count, and both consumers above are whole-store
     * reads by definition (there is no narrower projection that would serve
     * either).
     *
     * Read as [allRowsPage] pages in `songId` order ([drainKeyset]); no consumer depends on a row
     * order (the archive sorts, the CSV export keys by `songId`).
     */
    suspend fun allRowsForExport(): List<LoudnessMeasurementEntity> =
        drainKeyset(SONGS_PAGE_SIZE, { it.songId }, ::allRowsPage)

    /**
     * One bounded page of [allRowsForExport]: the rows after [afterId] in `songId` order (39 columns,
     * 624 B of cell headers plus about 0.1 KB of text and a decoded beat grid of typically 0.6 KB (32 KB for a
     * three-hour track), about 1.4 KB a row, 200 rows is 0.28 MB; 6.6 MB if every one of them ran three hours).
     */
    @Query("SELECT * FROM loudness_measurements WHERE songId > :afterId ORDER BY songId LIMIT :limit")
    suspend fun allRowsPage(afterId: Long, limit: Int): List<LoudnessMeasurementEntity>

    /** Every row's anchor columns alone, as [anchorRowsPage] pages: no measurement and no beat grid is loaded. */
    suspend fun allAnchorRows(): List<AnchorCandidateRow> =
        drainKeyset(SONGS_PAGE_SIZE, { it.songId }, ::anchorRowsPage)

    /** One bounded page of [allAnchorRows]: the rows after [afterId] in `songId` order. */
    @Query(
        "SELECT songId, fingerprint, bitDepth, sampleRate, mimeType, fileSize FROM loudness_measurements " +
            "WHERE songId > :afterId ORDER BY songId LIMIT :limit",
    )
    suspend fun anchorRowsPage(afterId: Long, limit: Int): List<AnchorCandidateRow>
}

/**
 * Narrow projection of [LoudnessMeasurementEntity] for the anchor cascade —
 * exactly [LoudnessAnchor.Candidate]'s five-column shape plus the PK, so
 * [LoudnessMeasurementDao.anchorCandidatesByFingerprint] can be mapped
 * directly into [LoudnessAnchor.Candidate] without touching the measured
 * value columns.
 */
data class AnchorCandidateRow(
    val songId: Long,
    val fingerprint: String,
    val bitDepth: Int?,
    val sampleRate: Int?,
    val mimeType: String?,
    val fileSize: Long?,
) {
    /** Maps this row onto the pure resolver's candidate shape. Internal — the
     *  resolver it targets ([LoudnessAnchor]) is itself internal, and this
     *  DAO row type stays a plain public data class for Room's mapping
     *  generator (Room does not require its result-projection types be
     *  public, but keeping the projection itself public and only this
     *  conversion helper internal is the narrower, more conventional cut). */
    internal fun toAnchorCandidate(): LoudnessAnchor.Candidate =
        LoudnessAnchor.Candidate(
            songId = songId,
            stamp = LoudnessAnchor.Stamp(
                fingerprint = fingerprint,
                bitDepth = bitDepth,
                sampleRate = sampleRate,
                mimeType = mimeType,
                fileSize = fileSize,
            ),
        )
}

/** One row of [LoudnessMeasurementDao.tempoRows]: a song's beat grid and both sides of the same-audio comparison. */
@TypeConverters(TempoGridConverter::class)
data class TempoRow(
    val songId: Long,
    val tempoGrid: TempoGrid?,
    val fingerprint: String,
    val bitDepth: Int?,
    val sampleRate: Int?,
    val mimeType: String?,
    val durationMs: Long,
    val songBitDepth: Int?,
    val songSampleRate: Int?,
    val songMimeType: String?,
)

/**
 * One bulk-remap instruction for [LoudnessMeasurementDao.bulkRemap].
 *
 * @param oldSongId The stored row's current (stale) songId.
 * @param newSongId The live song's current songId to remap onto.
 * @param refreshFileSize Non-null only for a tier-2 (metadata-retag) accepted
 *   match — the live `fileSize` to write in place of the stale stored value.
 *   Null for a tier-1 strict match (no refresh needed, all columns already
 *   agree).
 */
data class RemapEntry(
    val oldSongId: Long,
    val newSongId: Long,
    val refreshFileSize: Long?,
)
