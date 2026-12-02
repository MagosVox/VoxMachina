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

import android.content.Context
import androidx.room.withTransaction
import com.voxmachinaaudio.player.data.db.AppDatabase
import com.voxmachinaaudio.player.data.enrichment.scan.EnrichmentAcquisitionController

/**
 * The AcoustID leg's own "Restart Identification" pipeline reset.
 *
 * A listener-initiated, confirm-gated (`RestartIdentificationDialog`) action
 * that wipes this leg's in-flight candidate/pipeline state and re-runs
 * identification from scratch for every song still eligible — **NOT** a
 * revert: [EnrichmentEntity]/`enrichment_records` (applied tags + revert
 * history) is a wholly separate table this reset never touches (`restart`'s
 * own transaction block below is disjoint from it by construction — no FK,
 * no shared write).
 *
 * **Two writes, one transaction, then a reschedule outside it** — mirrors
 * the shape [com.voxmachinaaudio.player.data.enrichment.discogs.DiscogsIdentificationRestart]
 * uses for the Discogs leg (both legs run in parallel):
 *  1. [EnrichmentCandidateDao.deleteAll] — every stale `enrichment_candidate`
 *     row, whole table.
 *  2. [PendingEnrichmentDao.deleteAllForRestart] — every `pending_enrichment`
 *     row (except an already-attested, mid-contribution row — that method's
 *     own `attestedAtMs IS NULL` guard) DELETED outright, not reset in place:
 *     an UPDATE-reset row would be invisible to
 *     [FingerprintCandidateDao.fingerprintCandidates]'s own
 *     `pe.songId IS NULL` admission predicate forever, so the AcoustID leg
 *     of a restart would never re-run identification (see
 *     [PendingEnrichmentDao.deleteAllForRestart]'s own KDoc). Deleting the
 *     row lets the NORMAL admission path (the same query a never-before-seen
 *     song is picked up by) re-admit it. `readmitCount = 0` holds
 *     trivially — admission inserts a fresh row at `readmitCount = 0` by
 *     construction, there is no existing row's field left to reset.
 * Both share ONE `db.withTransaction` block — a crash between them can never
 * strand a stale candidate row behind after its owning `pending_enrichment`
 * row has already been deleted (or vice versa).
 *
 * The [rescheduleWorker] callback fires AFTER the transaction commits, never
 * inside it — WorkManager enqueue is not a Room write and has no business
 * inside the same atomic unit; a crash between commit and reschedule simply
 * leaves the periodic schedule to pick the freshly-reset rows up on its own
 * next tick (the SAME "worst case: a bounded delay, never a stuck row"
 * posture every other consent-flip call site in `MainActivity` already
 * accepts for its own enqueue/schedulePeriodic pair).
 */
object EnrichmentIdentificationRestart {

    /**
     * The pure-DB half — real [AppDatabase] (or a Robolectric in-memory one
     * in a test), and an injectable [rescheduleWorker] callback so a unit
     * test can assert the reschedule fired without standing up WorkManager.
     *
     * **No injectable clock parameter:** the DELETE this method issues
     * ([PendingEnrichmentDao.deleteAllForRestart]) writes no timestamp at
     * all, so no `nowMs` is taken.
     */
    suspend fun restart(
        db: AppDatabase,
        rescheduleWorker: () -> Unit,
    ) {
        db.withTransaction {
            db.enrichmentCandidateDao().deleteAll()
            db.pendingEnrichmentDao().deleteAllForRestart()
        }
        rescheduleWorker()
    }

    /**
     * Production entry point — resolves the real [AppDatabase] singleton and
     * wires the SAME reschedule calls [MainActivity]'s own
     * `onEnrichmentEnabledChanged(true)`/`onEgressConsentChanged(true)`
     * branches already use (`EnrichmentFingerprintWorker.schedulePeriodic` +
     * `.kickNow` + `EnrichmentAcquisitionController.start` — idempotent,
     * safe to call even if the loop is already running).
     */
    suspend fun restart(context: Context) {
        val appContext = context.applicationContext
        val db = AppDatabase.getInstance(appContext)
        restart(db) {
            EnrichmentFingerprintWorker.schedulePeriodic(appContext)
            EnrichmentFingerprintWorker.kickNow(appContext)
            // Ensure the loop is running
            // AND wake it now so the freshly-reset pipeline is re-driven
            // promptly rather than on the next ≤5 s tick.
            EnrichmentAcquisitionController.startAndNudge(appContext)
        }
    }
}
