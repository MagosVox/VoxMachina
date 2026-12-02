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

import com.voxmachinaaudio.player.data.dedup.fingerprintOf
import com.voxmachinaaudio.player.data.db.SongDao
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.launch

/**
 * Post-rescan self-heal reconciliation pass for the loudness store.
 *
 * **The defect this closes.** [LoudnessAnchor.resolve]'s only other production
 * caller is [com.voxmachinaaudio.player.data.loudness.backup.LoudnessArchiveIo.commitRestore]
 * (a manual, listener-invoked restore). `bulkRemap`/`anchorCandidatesByFingerprint`/
 * `deleteByIds` on [LoudnessMeasurementDao] need a production caller:
 * a MediaStore re-key (rescan, filesystem move, re-index) orphans every
 * stored measurement for the churned songIds, permanently discarding the
 * device's own decode investment and inflating the coverage numerator
 * with rows that no longer correspond to any live song (a false
 * `isFullyCovered`).
 *
 * **Mirrors [com.voxmachinaaudio.player.data.sanctum.SanctumReconciler]'s
 * exact shape (same problem class: "run a
 * reconcile pass once per completed library scan, generation-safe by
 * construction").** Observes [com.voxmachinaaudio.player.data.LibrarySyncManager.scanGeneration]
 * (a [StateFlow]&lt;Long&gt;, the library-scan generation — NOT
 * [com.voxmachinaaudio.player.engine.queue.PlaybackQueueCoordinator.currentGeneration],
 * a completely different generation counter) with
 * `.drop(1)` to suppress the spurious initial replay-value, exactly as
 * [com.voxmachinaaudio.player.data.sanctum.SanctumReconciler] already
 * does. `scanGeneration` only increments AFTER `sync()`'s
 * `rescanMutex.withLock` body commits every mutation and releases the lock
 * — the SAME completion seam [com.voxmachinaaudio.player.data.sanctum.SanctumReconciler]
 * already relies on — so this reconciler is single-flight by construction:
 * `scanGeneration` cannot advance again while a sync is still in flight
 * (the mutex serializes `sync()` calls), and a `StateFlow` collector only
 * ever processes the LATEST value on wakeup (no queued backlog of stale
 * generations to re-process out of order).
 *
 * **Self-heal maintenance, NOT acquisition.**
 * This reconciler runs regardless of the LOUDNESS acquisition consent
 * toggle — it performs no decode, only a bounded DB read/write pass over
 * already-stored measurements against the already-synced `songs` table. It
 * therefore does not fall under the "nothing runs unbidden: acquisition
 * is opt-in" gate — that rule governs NEW measurement work (a decode,
 * a battery cost), not maintenance of measurements the device already paid
 * to acquire. A listener who has never enabled LOUDNESS at all still
 * benefits: the store self-heals across a re-key even if the listener is
 * currently applying REPLAYGAIN/NONE, because "self-heals across rebuild / re-index / move / restore"
 * is a property of the STORE, not of the application toggle.
 *
 * **Algorithm, mirroring [com.voxmachinaaudio.player.data.loudness.backup.LoudnessArchiveIo.commitRestore]'s
 * own two-phase resolve-then-commit shape:**
 * 1. Read every live song ([SongDao.loudnessAnchorScanRows]) — the live
 *    songId set AND the fingerprint-input fields for orphan candidates.
 * 2. Read every stored measurement whose `songId` is NOT in the live songId
 *    set (an orphan candidate — its songId no longer names a live song, the
 *    exact re-key symptom).
 * 3. Group BOTH sides by fingerprint — orphan candidates AND live songs.
 *    **Reverse-ambiguity guard (see [LoudnessAnchorReconcilerTest]'s test
 *    (c)): if MORE THAN ONE live song shares a fingerprint with an orphan
 *    pool, the group is dropped outright, never resolved.**
 *    [LoudnessAnchor.resolve] only detects "one live song, multiple stored
 *    candidates" ambiguity (it is called once per live song); it has no way
 *    to see "multiple live songs, one stored candidate" from a single call.
 *    Resolving each live song independently against the same orphan pool
 *    would let whichever live song the loop visits first silently claim it
 *    — a real wrong-assignment risk. This reconciler closes that gap itself
 *    at the fingerprint-GROUP level, mirroring the Sanctum Refrain's own
 *    `matchCount != 1` gate the resolver's class KDoc already cites as
 *    precedent.
 * 4. For each fingerprint group with EXACTLY ONE live song, run
 *    [LoudnessAnchor.resolve] — the SAME side-effect-free resolver,
 *    same tier/per-call ambiguity/drop-on-ambiguity contract, same
 *    no-wrong-gain guarantee.
 * 5. [LoudnessAnchor.MatchResult.Matched] → stage a [RemapEntry]
 *    (`oldSongId` = the orphan's stored songId, `newSongId` = the live
 *    song's current songId).
 * 6. [LoudnessAnchor.MatchResult.Dropped] → leave the orphan candidate
 *    alone for this pass (it becomes eligible for [deleteByIds] below).
 * 7. [LoudnessMeasurementDao.bulkRemap] the matched entries — each entry
 *    applies inside its OWN per-row transaction with a write-time
 *    destination-existence guard (see item below and [LoudnessMeasurementDao.remapOne]'s
 *    own KDoc), never one all-or-nothing batch transaction.
 * 8. [LoudnessMeasurementDao.deleteByIds] against the already-materialized
 *    orphan `songId` list from step 2 (post-remap; invert-then-`IN`,
 *    bounded/chunked, never an unbounded `NOT IN (:liveSongIds)` form) — cleans up rows that matched
 *    nothing at any tier (including any entry [bulkRemap] SKIPPED for a
 *    destination collision — see below). A row that WAS successfully
 *    remapped no longer carries its original (orphan-list) `songId`, so
 *    deleting by that stale id is a harmless no-op for it; a row that was
 *    never remapped (dropped, ambiguous, or collision-skipped) still carries
 *    that id and is correctly removed. The DAO's own `emptyList()` guard is
 *    respected by this reconciler's own early-return when
 *    [SongDao.loudnessAnchorScanRows] returns empty (a library not yet
 *    populated must never wipe the entire store).
 *
 * **This reconciler is a FIFTH writer against `loudness_measurements`
 * — alongside the scanner,
 * BACKFILL, the assay harvester, and [com.voxmachinaaudio.player.data.loudness.backup.LoudnessArchiveIo.commitRestore]'s
 * restore path.** Every one of the other four writers already carries a
 * write-time guard against a concurrent sibling writer (per-file single-flight
 * arbitration, or `commitRestore`'s own per-row
 * `db.withTransaction { read -> conditional write }` precedence check) — this
 * reconciler's [bulkRemap] call carries the SAME discipline: each remap
 * applies inside [LoudnessMeasurementDao.remapOne]'s own per-row transaction,
 * which re-checks whether a row already exists at the destination `newSongId`
 * BEFORE writing (a concurrent `BackfillWorker`/`QueueDomainScanner` pass may
 * have freshly measured that exact live song between this reconciler's read
 * and its write) — see that method's own KDoc for the defect an unguarded
 * single-transaction `bulkRemap` would carry (one destination
 * collision rolls back the ENTIRE batch, discarding every other
 * successfully-resolved remap alongside it). A skipped collision's orphan
 * simply falls through to [deleteByIds] below — the fresh device
 * measurement at the destination outranks the stale remapped row, the same
 * precedence law [com.voxmachinaaudio.player.data.loudness.backup.LoudnessArchiveIo.commitRestore]
 * already enforces for its own restore writer.
 *
 * **Idempotent.** A reconcile pass over an unchanged library (no orphans)
 * resolves zero candidates and deletes zero rows — a no-op, safe to re-run
 * on every scan completion indefinitely.
 */
open class LoudnessAnchorReconciler(
    /**
     * The [com.voxmachinaaudio.player.data.LibrarySyncManager.scanGeneration]
     * flow extracted at the call site — the identical StateFlow
     * [com.voxmachinaaudio.player.data.sanctum.SanctumReconciler] already
     * subscribes to for the same completion signal.
     */
    private val scanGeneration: StateFlow<Long>,
    private val songDao: SongDao,
    private val loudnessDao: LoudnessMeasurementDao,
    /**
     * The retry/park ledger, whose rows die with their songs. Null (default)
     * skips that cleanup; production supplies the
     * real DAO.
     */
    private val failureDao: LoudnessScanFailureDao? = null,
    /**
     * Coroutine scope used by [start]. Defaults to a process-lifetime
     * [SupervisorJob] + [Dispatchers.IO] scope, mirroring
     * [com.voxmachinaaudio.player.data.sanctum.SanctumReconciler]'s own
     * default exactly. Tests may inject an alternative scope.
     */
    private val reconcilerScope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
) {

    /**
     * Begins observing [scanGeneration]. Call once after construction.
     *
     * The `.drop(1)` suppresses the [StateFlow]'s initial replay-value so
     * the reconciler's first real pass fires only after the first actual
     * scan-completion event post-subscription — identical discipline to
     * [com.voxmachinaaudio.player.data.sanctum.SanctumReconciler.start].
     */
    fun start() {
        reconcilerScope.launch {
            scanGeneration
                .drop(1)
                .collect { runReconcile() }
        }
    }

    /**
     * Core reconcile pass — executed once per real scan-completion event.
     * `open` (mirrors [com.voxmachinaaudio.player.data.sanctum.SanctumReconciler]'s
     * own `open suspend fun runReconcile`) so a test can subclass and
     * override for a subscription-discipline-only check without exercising
     * the full DB-backed algorithm (see that class's own test (e) for the
     * pattern this mirrors).
     */
    internal open suspend fun runReconcile() {
        val liveSongs = songDao.loudnessAnchorScanRows()
        if (liveSongs.isEmpty()) {
            // A library not yet populated (or a transient empty snapshot)
            // means there is no live set to reconcile orphan candidates
            // against at all — skipping the entire pass here is the correct,
            // cheaper early-return: there is nothing to reconcile against.
            return
        }
        val liveSongIds = liveSongs.map { it.songId }

        // A failure row dies with its song. Not part of the measurement remap
        // below (retry state is disposable bookkeeping, LoudnessScanFailureEntity KDoc): one set-based delete, after
        // the same non-empty-library guard, so a transient empty snapshot never wipes the ledger.
        failureDao?.deleteOrphans()

        // Orphan candidates: stored measurements whose songId no longer
        // names a live song (allRowsForExport is the existing whole-store
        // read the export already uses — no new whole-table query shape).
        val storedRows = loudnessDao.allRowsForExport()
        val liveSongIdSet = liveSongIds.toHashSet()
        val orphanRows = storedRows.filter { it.songId !in liveSongIdSet }
        if (orphanRows.isEmpty()) {
            // Nothing orphaned this pass — deleteByIds(emptyList()) is a
            // guarded no-op; kept for
            // symmetry with the non-empty branch below rather than
            // special-casing the zero-orphan branch away entirely.
            loudnessDao.deleteByIds(orphanRows.map { it.songId })
            return
        }

        // Group orphan candidates by fingerprint — the resolver's own
        // candidate-narrowing contract (LoudnessAnchor.resolve's KDoc:
        // "candidates sharing [live]'s fingerprint").
        val orphansByFingerprint = orphanRows.groupBy { it.fingerprint }

        // Group LIVE songs by fingerprint too — this is the reverse-direction
        // ambiguity [LoudnessAnchor.resolve] does not itself model (it only
        // detects "one live song, multiple stored candidates"; it has no way
        // to see "multiple live songs, one stored candidate" since it is
        // called once per live song). If more than one live song shares a
        // fingerprint with an orphan pool, resolving each live song
        // independently against the SAME orphan candidates would let
        // whichever live song happens to iterate first silently claim it —
        // a real wrong-assignment risk this reconciler must close itself,
        // mirroring the Sanctum Refrain's own `matchCount != 1` gate (class
        // KDoc) at the GROUP level, not just the resolver's own per-call
        // level.
        val liveSongsByFingerprint = liveSongs.groupBy { song ->
            fingerprintOf(title = song.title, artist = song.artist, durationMs = song.durationMs)
        }

        val remapEntries = mutableListOf<RemapEntry>()
        for ((fingerprint, orphanCandidates) in orphansByFingerprint) {
            val liveSongsForFingerprint = liveSongsByFingerprint[fingerprint] ?: continue
            if (liveSongsForFingerprint.size > 1) {
                // Multiple live songs share this fingerprint — which one the
                // orphan(s) belong to cannot be decided without a wrong-guess
                // risk. Drop the whole group (never remap here); it becomes
                // eligible for deleteByIds below ("never a wrong
                // assignment, only redundant re-work").
                continue
            }
            val liveSong = liveSongsForFingerprint[0]
            val liveStamp = LoudnessAnchor.Stamp(
                fingerprint = fingerprint,
                bitDepth = liveSong.bitDepth,
                sampleRate = liveSong.sampleRate,
                mimeType = liveSong.mimeType,
                fileSize = liveSong.fileSize,
            )
            val resolverCandidates = orphanCandidates.map { row ->
                LoudnessAnchor.Candidate(
                    songId = row.songId,
                    stamp = LoudnessAnchor.Stamp(
                        fingerprint = row.fingerprint,
                        bitDepth = row.bitDepth,
                        sampleRate = row.sampleRate,
                        mimeType = row.mimeType,
                        fileSize = row.fileSize,
                    ),
                )
            }
            when (val verdict = LoudnessAnchor.resolve(liveStamp, resolverCandidates)) {
                is LoudnessAnchor.MatchResult.Dropped -> {
                    // Ambiguous (multiple stored candidates) or zero
                    // candidates for this live song — leave the orphan(s)
                    // alone this pass; they become eligible for
                    // deleteByIds below if they match NO live song at all
                    // (a genuinely-dropped orphan is never remapped on a
                    // guess — the "never a wrong assignment" law).
                }
                is LoudnessAnchor.MatchResult.Matched -> {
                    val matchedRow = orphanCandidates.first { it.songId == verdict.songId }
                    val refreshFileSize = if (verdict.tier == LoudnessAnchor.MatchTier.METADATA_RETAG) {
                        liveSong.fileSize
                    } else {
                        null
                    }
                    remapEntries += RemapEntry(
                        oldSongId = matchedRow.songId,
                        newSongId = liveSong.songId,
                        refreshFileSize = refreshFileSize,
                    )
                }
            }
        }

        if (remapEntries.isNotEmpty()) {
            loudnessDao.bulkRemap(remapEntries)
        }

        // Orphan cleanup — the already-materialized orphan songId list from
        // step 2 (`orphanRows`), NOT the live set (invert-then-IN, bounded/chunked; a NOT-IN
        // form binds the entire live-song-id list and overflows SQLite's bind cap past
        // ~999-32766 live songs). Runs AFTER bulkRemap so a just-remapped
        // row's stale (pre-remap) songId — which no longer names that row —
        // is a harmless no-op delete; only rows still genuinely orphaned
        // (dropped, ambiguous, or collision-skipped) are actually removed.
        // deleteByIds' own emptyList() guard covers the (unreachable here)
        // liveSongs-empty case; this function already early-returns above
        // when [SongDao.loudnessAnchorScanRows] returns empty.
        loudnessDao.deleteByIds(orphanRows.map { it.songId })
    }
}
