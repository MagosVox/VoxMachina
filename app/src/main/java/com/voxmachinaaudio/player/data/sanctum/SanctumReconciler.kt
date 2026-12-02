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

package com.voxmachinaaudio.player.data.sanctum

import com.voxmachinaaudio.player.data.db.LogicalSongDao
import com.voxmachinaaudio.player.data.db.sanctum.SanctumLossLedgerDao
import com.voxmachinaaudio.player.data.db.sanctum.SanctumLossLedgerEntity
import com.voxmachinaaudio.player.data.db.sanctum.SanctumReconcilerMemoDao
import com.voxmachinaaudio.player.data.db.sanctum.SanctumReconcilerMemoEntity
import com.voxmachinaaudio.player.data.db.sanctum.SanctumSongWitnessDao
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.launch

/**
 * Scan-driven loss-detection substrate. Observes the scan generation
 * counter from [com.voxmachinaaudio.player.data.LibrarySyncManager]
 * (passed as a [StateFlow]&lt;Long&gt;, with `.drop(1)` to suppress the
 * spurious startup emission) and maintains [SanctumReconcilerMemoDao] state:
 *
 *  - Fingerprint witnessed (in `sanctum_song_witness`) but absent from the
 *    current `logical_song` set AND not already graduated: INSERT or
 *    INCREMENT memo row.
 *  - Fingerprint reappears in the current library: DELETE memo row.
 *
 * **Graduation.** When a memo row
 * satisfies **`consecutiveMissingScans >= `[LOSS_GRADUATION_MIN_SCANS]** AND
 * **`(now - firstMissingTs) >= `[LOSS_GRADUATION_MIN_ELAPSED_MS]**, the loss
 * GRADUATES — a row is written to the append-only `sanctum_loss_ledger`
 * (title/artist joined from the witness row; "held since" resolved via
 * [firstHeldTsResolver]) and the memo row is cleared. The insert + memo-clear
 * run inside a single [graduationTransaction] so a crash between them cannot
 * re-graduate one continuous absence as two ledger rows. A graduated
 * fingerprint is excluded from the missing-watch set thereafter (the ledger is
 * monotonic; one continuous absence yields exactly one row, never re-watched).
 *
 * **Thread contract.** Runs on [Dispatchers.IO] via an internal
 * [CoroutineScope] backed by a [SupervisorJob]. NOT on
 * `SanctumWriter.sanctumWriterScope` — different cadence (scan-completion
 * vs track-completion) and different thread-pin contract.
 *
 * **Subscription discipline.** Uses `scanGeneration.drop(1)` so the
 * initial [StateFlow] replay-value does NOT trigger a spurious reconcile
 * before any real scan has completed.
 *
 * **Idempotency.** A scan re-run produces the same memo state for the
 * same library snapshot; no double-counting across invocations.
 *
 * **Wiring.** Constructed once at app-init in
 * [com.voxmachinaaudio.player.ui.viewmodel.PlaybackViewModel.bindEngine]
 * alongside the existing [com.voxmachinaaudio.player.data.sanctum.SanctumWriter]
 * and [com.voxmachinaaudio.player.data.LibrarySyncManager] wiring.
 * [start] is called immediately after construction.
 */
open class SanctumReconciler(
    /**
     * The [com.voxmachinaaudio.player.data.LibrarySyncManager.scanGeneration]
     * flow extracted at the call site. Monotonically-increasing; increments on
     * every successful scan completion AFTER the songs table has been updated.
     */
    private val scanGeneration: StateFlow<Long>,
    private val songWitnessDao: SanctumSongWitnessDao,
    private val reconcilerMemoDao: SanctumReconcilerMemoDao,
    private val logicalSongDao: LogicalSongDao,
    /**
     * Append-only loss ledger — the graduation sink. Read for the already-graduated exclusion set; written on graduation.
     */
    private val lossLedgerDao: SanctumLossLedgerDao,
    /**
     * Runs the two-write graduation (ledger insert + memo clear) atomically.
     * Production passes `{ block -> db.withTransaction { block() } }` (the
     * `commitRestore` precedent); no default is provided, so an atomic runner is
     * required at every construction — a process death between the insert and the
     * clear must not re-graduate one absence as two rows. Tests that do not exercise graduation may pass a pass-through
     * `{ it() }`.
     */
    private val graduationTransaction: suspend (suspend () -> Unit) -> Unit,
    /**
     * Resolves the "held since" timestamp for a graduating fingerprint — the
     * earliest stamped whole-track event for it. Production passes
     * `{ fp -> sanctumEventDao.firstHeldTsForFingerprint(fp) }`. Defaults to
     * `{ null }` (Open Hand: no first-held date — the ledger row's "Held since"
     * sub-clause drops).
     */
    private val firstHeldTsResolver: suspend (fingerprint: String) -> Long? = { null },
    private val clock: () -> Long = { System.currentTimeMillis() },
    /**
     * Coroutine scope used by [start]. Defaults to a process-lifetime
     * [SupervisorJob] + [Dispatchers.IO] scope. Tests may inject an
     * alternative scope (e.g. one backed by a [kotlinx.coroutines.test.TestCoroutineScheduler])
     * to control scheduling deterministically.
     */
    private val reconcilerScope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
) {

    /**
     * Begins observing [scanGeneration]. Call once after construction.
     *
     * The `.drop(1)` suppresses the [StateFlow]'s initial replay-value so
     * the reconciler's first real pass fires only after the first actual
     * scan-completion event post-subscription.
     */
    fun start() {
        reconcilerScope.launch {
            scanGeneration
                .drop(1)
                .collect { runReconcile() }
        }
    }

    /**
     * Core reconcile pass. Executed once per real scan-completion event.
     *
     * Algorithm:
     * 1. Compute `witnessedFingerprints` — every fingerprint in
     *    `sanctum_song_witness` (all we have ever seen play to completion).
     * 2. Compute `currentFingerprints` — fingerprints with at least one live
     *    `SongEntity` in `logical_song` (via the INNER JOIN in
     *    [LogicalSongDao.selectAllFingerprints]).
     * 3. `missingFingerprints` = witnessed − current − alreadyGraduated.
     * 4. For each missing fingerprint: INSERT on first absence,
     *    UPDATE (increment counter) on subsequent; then evaluate the
     *    graduation predicate on the resulting memo state ([maybeGraduate]).
     * 5. For each current fingerprint that has a memo row: DELETE
     *    (loss watch canceled — fingerprint reappeared).
     * 6. Orphaned-memo sweep: DELETE any memo row whose fingerprint is in
     *    neither the witnessed nor the current set. A memo can outlive its
     *    witness row when `SanctumArchiveIo.commitRestore` wholesale-replaces the
     *    witness table on an older-`.vox-annal` restore; such a memo can never
     *    graduate (no witness row to name the loss) and would otherwise leak as a
     *    permanent inert counter row. This is the self-healing complement to the
     *    Open-Hand guard in [maybeGraduate].
     *
     * Already-graduated fingerprints are subtracted from the missing set
     * (step 3): the loss ledger is monotonic, so a fingerprint that has already
     * graduated is never re-watched — no memo re-accrues, no repeated 30-day
     * re-graduation churn. A re-added-then-lost-again song is a re-presence the
     * chamber does not un-record.
     */
    internal open suspend fun runReconcile() {
        val now = clock()

        val witnessedFingerprints = songWitnessDao.selectAllFingerprints().toSet()
        val currentFingerprints = logicalSongDao.selectAllFingerprints().toSet()
        val graduatedFingerprints = lossLedgerDao.selectAllFingerprints().toSet()

        val missingFingerprints =
            witnessedFingerprints - currentFingerprints - graduatedFingerprints

        for (fp in missingFingerprints) {
            val existing = reconcilerMemoDao.getByFingerprint(fp)
            val memo = if (existing == null) {
                SanctumReconcilerMemoEntity(
                    fingerprint = fp,
                    firstMissingTs = now,
                    consecutiveMissingScans = 1L,
                    lastScanTs = now,
                ).also { reconcilerMemoDao.insert(it) }
            } else {
                existing.copy(
                    consecutiveMissingScans = existing.consecutiveMissingScans + 1L,
                    lastScanTs = now,
                ).also { reconcilerMemoDao.update(it) }
            }
            maybeGraduate(memo, now)
        }

        // Cancel loss-watch for fingerprints that have reappeared.
        for (fp in currentFingerprints) {
            val existing = reconcilerMemoDao.getByFingerprint(fp)
            if (existing != null) {
                reconcilerMemoDao.deleteByFingerprint(fp)
            }
        }

        // Orphaned-memo sweep (step 6): a witness row can be wholesale-replaced by
        // an older-`.vox-annal` restore (`SanctumArchiveIo.commitRestore`), leaving a
        // memo whose fingerprint is neither witnessed nor current. Such a memo can
        // never graduate (no witness row to name the loss); delete it rather than
        // leak an inert counter row. Not folded into the loops above: a memo
        // fingerprint may be in neither set, so it is reachable from neither.
        val orphanedMemoFingerprints =
            reconcilerMemoDao.selectAllFingerprints().toSet() -
                witnessedFingerprints -
                currentFingerprints
        for (fp in orphanedMemoFingerprints) {
            reconcilerMemoDao.deleteByFingerprint(fp)
        }
    }

    /**
     * Evaluate the graduation predicate against [memo]'s current state and, if
     * satisfied, write the loss to `sanctum_loss_ledger` and clear the memo —
     * atomically.
     *
     * Predicate: `consecutiveMissingScans >= `[LOSS_GRADUATION_MIN_SCANS] **and**
     * `(now - firstMissingTs) >= `[LOSS_GRADUATION_MIN_ELAPSED_MS]. Both arms are
     * required — three consecutive missing scans confirm the absence is not a
     * single spurious empty scan, and thirty days absorbs the common transient
     * cases (a weekend permission toggle, a detached SD card).
     *
     * Title/artist are read from the witness row (the sole durable source once the
     * `songs` row is gone). The witness row is normally present — the fingerprint
     * came from `witnessedFingerprints`, computed in the same pass — but it is NOT
     * guaranteed: `SanctumArchiveIo.commitRestore` wholesale-replaces the witness
     * table (`deleteAll` + `insertAll`) when an older `.vox-annal` is restored, so a
     * memo can outlive its witness row across a restore. If the witness row is
     * absent the loss is NOT graduated (Open Hand: the chamber will not fabricate a
     * title). Such an orphaned memo can never satisfy graduation again; the
     * orphaned-memo sweep in [runReconcile] deletes it rather than leave an inert
     * counter row leaking forever.
     *
     * The ledger insert and the memo clear run inside a single
     * [graduationTransaction]: a crash between them would otherwise leave the memo
     * to re-graduate the same continuous absence as a duplicate ledger row on the
     * next scan (the load-bearing atomicity guarantee).
     */
    private suspend fun maybeGraduate(memo: SanctumReconcilerMemoEntity, now: Long) {
        if (memo.consecutiveMissingScans < LOSS_GRADUATION_MIN_SCANS) return
        if (now - memo.firstMissingTs < LOSS_GRADUATION_MIN_ELAPSED_MS) return

        val witness = songWitnessDao.getByFingerprint(memo.fingerprint) ?: return

        val ledgerRow = SanctumLossLedgerEntity(
            fingerprint = memo.fingerprint,
            title = witness.title,
            artist = witness.artist,
            firstHeldTs = firstHeldTsResolver(memo.fingerprint),
            detectedTs = now,
        )

        graduationTransaction {
            lossLedgerDao.insert(ledgerRow)
            reconcilerMemoDao.deleteByFingerprint(memo.fingerprint)
        }
    }

    companion object {
        /**
         * Graduation confirmation-window: minimum consecutive missing scans
         * (N = 3) before a witnessed-then-absent fingerprint may graduate to the
         * loss ledger.
         */
        const val LOSS_GRADUATION_MIN_SCANS: Long = 3L

        /**
         * Graduation confirmation-window: minimum elapsed time (M = 30 days) since
         * first observed absence before a fingerprint may graduate. Together with
         * [LOSS_GRADUATION_MIN_SCANS] this absorbs common transient absences (a
         * weekend permission toggle, a detached SD card) rather than recording them
         * as losses. An infrequent scanner's graduation may therefore exceed 30
         * wall-clock days — intended.
         */
        const val LOSS_GRADUATION_MIN_ELAPSED_MS: Long = 30L * 24L * 60L * 60L * 1000L
    }
}
