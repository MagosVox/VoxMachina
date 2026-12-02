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

import android.content.Context
import androidx.room.withTransaction
import com.voxmachinaaudio.player.data.db.AppDatabase

/**
 * The Discogs leg's own "Restart Identification" pipeline reset. Mirrors
 * [com.voxmachinaaudio.player.data.enrichment.EnrichmentIdentificationRestart]'s
 * own shape verbatim (both legs parallel) — see that
 * object's class KDoc for the full "why one transaction, why the reschedule
 * fires after commit, why `enrichment_records` is untouched, why DELETE not
 * UPDATE-reset" argument, which applies identically here.
 *
 * One difference from the AcoustID sibling, inherited from this leg's own
 * DAO shape: [PendingDiscogsEnrichmentDao.deleteAllForRestart] carries no
 * `attestedAtMs` guard — this table has no submission/attestation pool of
 * its own to protect (that method's own KDoc) — so the DELETE is
 * unconditional over the whole table.
 */
object DiscogsIdentificationRestart {

    /**
         * The pure-DB half — real [AppDatabase] (or a Robolectric in-memory one
         * in a test), and an injectable [rescheduleWorker] callback so a unit
         * test can assert the reschedule fired without standing up WorkManager.
         * No injectable clock parameter: the DELETE this method issues writes no
         * timestamp at all (same as
         * [com.voxmachinaaudio.player.data.enrichment.EnrichmentIdentificationRestart.restart]).
         */
    suspend fun restart(
        db: AppDatabase,
        rescheduleWorker: () -> Unit,
    ) {
        db.withTransaction {
            db.discogsCandidateDao().deleteAll()
            db.pendingDiscogsEnrichmentDao().deleteAllForRestart()
        }
        rescheduleWorker()
    }

    /**
         * Production entry point — resolves the real [AppDatabase] singleton and
         * wires the SAME reschedule shape `DiscogsSettingsRoute`'s own
         * `onDiscogsEgressConsentChanged(true)` branch uses:
         * `DiscogsFetchWorker.schedulePeriodic` (the
         * dead-process backstop) + [com.voxmachinaaudio.player.data.enrichment.discogs.scan.DiscogsAcquisitionController.startAndNudge]
         * (ensure the live poll loop is running AND wake it now, so the
         * freshly-reset table is re-driven promptly, not on the next ≤5 s tick).
         *
         * **A bare `DiscogsFetchWorker.enqueue(KEEP)` is not used here.**
         * It is wedge-vulnerable — a `KEEP` enqueue no-ops
         * against a wedged/Doze-evicted WorkSpec, so a restart that reset the table
         * would strand the rows until the 24 h backstop. The live loop supersedes
         * it: `start()`'s first iteration re-derives the reset table immediately,
         * structurally immune to the wedge.
         */
    suspend fun restart(context: Context) {
        val appContext = context.applicationContext
        val db = AppDatabase.getInstance(appContext)
        restart(db) {
            DiscogsFetchWorker.schedulePeriodic(appContext)
            com.voxmachinaaudio.player.data.enrichment.discogs.scan.DiscogsAcquisitionController.startAndNudge(appContext)
        }
    }
}
