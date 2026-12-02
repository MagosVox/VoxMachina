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
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.room.withTransaction
import com.voxmachinaaudio.player.data.db.AppDatabase
import com.voxmachinaaudio.player.data.enrichment.network.DiscogsApiClient
import com.voxmachinaaudio.player.data.loudness.scan.AndroidScanGovernorInputs
import com.voxmachinaaudio.player.data.loudness.scan.EngineSessionLivenessWitness
import com.voxmachinaaudio.player.data.loudness.scan.LoudnessDecodeBroker
import com.voxmachinaaudio.player.data.loudness.scan.ScanGovernor
import com.voxmachinaaudio.player.data.loudness.scan.ScanWorkClass
import com.voxmachinaaudio.player.data.enrichment.scan.EnrichmentPassSingleFlight
import com.voxmachinaaudio.player.persistence.EnrichmentPreferenceStore
import java.util.concurrent.TimeUnit

/**
 * `ScanWorkClass.ENRICHMENT_FETCH`'s Discogs-pipeline WorkManager shell.
 *
 * **Mirrors [com.voxmachinaaudio.player.data.enrichment.EnrichmentFetchWorker]
 * verbatim** — `doWork` is a one-line delegator to [DiscogsFetchPass.run]; consults the SAME
 * [ScanGovernor] / [ScanWorkClass.ENRICHMENT_FETCH] admission gate (Discogs is
 * subordinate to ScanGovernor identically to every other scan work-class (bounded_egress_paths.md Path III) — a NEW
 * `ScanWorkClass` was deliberately NOT added; thermal/battery/assay-in-flight state is
 * process-wide device posture, not per-source, so sharing the enum entry is the correct
 * reuse, and it does not touch the per-host rate discipline, which is
 * enforced separately and independently by
 * [com.voxmachinaaudio.player.data.enrichment.network.EnrichmentHostRateLimiter.Host.DISCOGS]).
 *
 * **Consent is read here too, mirroring the AcoustID worker's own
 * belt-and-suspenders shape** — [DiscogsFetchPass.run] itself re-checks
 * consent as its OWN first statement (that object's class KDoc); this
 * worker's own read is the identical "backstop for a stray tick racing a
 * since-revoked consent" posture
 * [com.voxmachinaaudio.player.data.enrichment.EnrichmentFetchWorker]'s
 * own class KDoc documents for its sibling flag.
 *
 * **Role: the dead-process backstop, NOT the primary driver.** The live
 * [com.voxmachinaaudio.player.data.enrichment.discogs.scan.DiscogsScanner]
 * poll loop drives Discogs enrichment while the app process is alive
 * (structurally immune to the `ExistingWorkPolicy.KEEP` wedge), ensured-running
 * on every app-foreground transition — including cold launch — via
 * [com.voxmachinaaudio.player.data.enrichment.EnrichmentForegroundResumeKick].
 * This worker's [schedulePeriodic] registration exists ONLY to wake work
 * while the process is DEAD (the one capability the in-process loop cannot
 * cover); the loop and this periodic anchor never double-drive the same pass
 * — both route through the SAME
 * [com.voxmachinaaudio.player.data.enrichment.scan.EnrichmentPassSingleFlight.runDiscogsFetchExclusive]
 * slot. [cancelAll] fires on the consent flip to `false`. Admission holds at
 * two independent layers — [ScanGovernor] device-state (below) and
 * [DiscogsFetchPass.run]'s own consent gate.
 */
class DiscogsFetchWorker(
    appContext: Context,
    params: WorkerParameters,
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        val db = AppDatabase.getInstance(applicationContext)

        val governorShell = AndroidScanGovernorInputs(applicationContext)
        val governorInputs: () -> ScanGovernor.ScanGovernorInputs = {
            governorShell.snapshot(
                sessionActive = EngineSessionLivenessWitness.current,
                assayInFlight = LoudnessDecodeBroker.shared.assayInFlight,
            )
        }
        if (ScanGovernor.decide(ScanWorkClass.ENRICHMENT_FETCH, governorInputs()) is ScanGovernor.Verdict.Halt) {
            return Result.success()
        }

        val discogsEgressConsentEnabled = EnrichmentPreferenceStore.readDiscogsEgressConsentEnabledOnce(applicationContext)

        // Same process-wide single-flight discipline as EnrichmentFetchWorker
        // — DiscogsFetchPass.run() snapshots and walks its entire eligible
        // work list per invocation; the Discogs-own slot prevents two
        // concurrent drivers (a periodic tick racing a future manual kick)
        // from double-spending the SAME Host.DISCOGS rate budget on the same
        // row.
        EnrichmentPassSingleFlight.runDiscogsFetchExclusive {
            DiscogsFetchPass.run(
                pendingDiscogsEnrichmentDao = db.pendingDiscogsEnrichmentDao(),
                candidateDao = db.discogsCandidateDao(),
                songDao = db.songDao(),
                admissionCandidateDao = db.discogsAdmissionCandidateDao(),
                discogsClient = DiscogsApiClient.shared,
                discogsEgressConsentEnabled = discogsEgressConsentEnabled,
                governorInputs = governorInputs,
                // The real transactional runner for DiscogsFetchPass.reAdmitStaleTerminalRows' own
                // per-row delete+recordReAdmission, in place of the pass's own
                // test-default pass-through. This worker is the one call
                // site that HAS the AppDatabase instance.
                transactionRunner = { block -> db.withTransaction { block() } },
            )
        }

        return Result.success()
    }

    companion object {
        const val WORK_NAME = "discogs_fetch"
        const val PERIODIC_WORK_NAME = "discogs_fetch_periodic"

        /** Mirrors
                 *  [com.voxmachinaaudio.player.data.enrichment.EnrichmentFetchWorker]'s
                 *  own restored daily cadence — a dead-process backstop, not a
                 *  primary driver. */
        private const val PERIODIC_PERIOD_HOURS = 24L
        private const val PERIODIC_FLEX_HOURS = 1L

        fun constraints(): Constraints = Constraints.Builder()
            .setRequiredNetworkType(NetworkType.CONNECTED)
            .build()

        /** Registers the periodic dead-process backstop (see class KDoc). The live
                 *  [com.voxmachinaaudio.player.data.enrichment.discogs.scan.DiscogsScanner]
                 *  loop is the primary driver; this periodic anchor and [cancelAll] are the
                 *  worker's only scheduling entry points. */
        fun schedulePeriodic(context: Context) {
            val appContext = context.applicationContext
            val request = PeriodicWorkRequestBuilder<DiscogsFetchWorker>(
                repeatInterval = PERIODIC_PERIOD_HOURS,
                repeatIntervalTimeUnit = TimeUnit.HOURS,
                flexTimeInterval = PERIODIC_FLEX_HOURS,
                flexTimeIntervalUnit = TimeUnit.HOURS,
            )
                .setConstraints(constraints())
                .build()
            WorkManager.getInstance(appContext)
                .enqueueUniquePeriodicWork(PERIODIC_WORK_NAME, ExistingPeriodicWorkPolicy.UPDATE, request)
        }

        /** No production call site — [cancelAll] below is
                 *  the actual wired disable path (calls `cancelUniqueWork` for BOTH
                 *  [WORK_NAME] and [PERIODIC_WORK_NAME] directly, never through this
                 *  function). Retained as a standalone primitive for a caller
                 *  that wants to cancel only the periodic leg. */
        fun cancelPeriodic(context: Context) {
            val appContext = context.applicationContext
            WorkManager.getInstance(appContext).cancelUniqueWork(PERIODIC_WORK_NAME)
        }

        /** Cancel every unique work name this class ever enqueues under —
                 *  the consent-off guarantee's actual
                 *  call site (`DiscogsSettingsRoute`'s `onDiscogsEgressConsentChanged(false)`,
                 *  class KDoc). */
        fun cancelAll(context: Context) {
            val appContext = context.applicationContext
            val workManager = WorkManager.getInstance(appContext)
            workManager.cancelUniqueWork(WORK_NAME)
            workManager.cancelUniqueWork(PERIODIC_WORK_NAME)
        }
    }
}
