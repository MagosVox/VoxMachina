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
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.voxmachinaaudio.player.data.db.AppDatabase
import com.voxmachinaaudio.player.data.enrichment.network.AcoustIdApiClient
import com.voxmachinaaudio.player.data.enrichment.network.CoverArtArchiveClient
import com.voxmachinaaudio.player.data.enrichment.network.MusicBrainzApiClient
import com.voxmachinaaudio.player.data.loudness.scan.AndroidScanGovernorInputs
import com.voxmachinaaudio.player.data.loudness.scan.EngineSessionLivenessWitness
import com.voxmachinaaudio.player.data.loudness.scan.LoudnessDecodeBroker
import com.voxmachinaaudio.player.data.loudness.scan.ScanGovernor
import com.voxmachinaaudio.player.data.loudness.scan.ScanWorkClass
import com.voxmachinaaudio.player.persistence.EnrichmentPreferenceStore
import java.util.concurrent.TimeUnit

/**
 * `ScanWorkClass.ENRICHMENT_FETCH`'s WorkManager shell — the network drip.
 *
 * **`doWork` is a one-line delegator to [EnrichmentFetchPass.run]** — the
 * "thin Android shell, fat testable core" split [BackfillWorker] uses.
 * Every real decision — the consent gate, the backoff/ceiling, the
 * per-stage network calls, the album-cluster dedup — lives in
 * [EnrichmentFetchPass], which this class merely assembles dependencies for
 * and invokes. [doWork] ALSO consults [ScanGovernor] for
 * [ScanWorkClass.ENRICHMENT_FETCH] before invoking [EnrichmentFetchPass.run]
 * (mirroring [BackfillWorker.doWork]'s own per-run governor check), so the
 * pass inherits the same thermal/battery-saver/low-battery gating every other
 * [ScanWorkClass] has.
 *
 * [enqueue]'s production caller is `MainActivity`'s `MetadataArtworkRoute`
 * (fires on the consent flip, `onEgressConsentChanged(true)`). Admission is
 * enforced at two independent layers — [ScanGovernor] device-state and
 * [EnrichmentFetchPass.run]'s own consent gate — and a caller cannot bypass
 * either (a listener with consent OFF gets zero admission even though
 * [enqueue] itself fires routinely).
 *
 * **[schedulePeriodic]/[cancelPeriodic] give the pending queue a periodic
 * tick.** A one-time pass drains whatever [PendingEnrichmentDao] rows exist at
 * fire time; songs fingerprinted by a LATER background scan (BACKFILL,
 * tag-write follow-up, a fresh library scan) would sit in the pending queue
 * forever with no periodic tick to pick them back up. [schedulePeriodic]
 * mirrors
 * [com.voxmachinaaudio.player.data.loudness.scan.BackfillWorkerInitializer.scheduleBackfill]'s
 * shape exactly ([PeriodicWorkRequestBuilder] +
 * [ExistingPeriodicWorkPolicy.UPDATE] under a unique work name SEPARATE from
 * [enqueue]'s one-time [WORK_NAME]); [cancelPeriodic] mirrors
 * [com.voxmachinaaudio.player.data.loudness.scan.BackfillWorkerInitializer.cancelBackfill]'s
 * `cancelUniqueWork` call against a periodic-registered unique name (there is
 * no `cancelUniquePeriodicWork` in WorkManager — `cancelUniqueWork` cancels
 * periodic-or-one-time by name). Consent-gated at BOTH the
 * scheduling layer (`MainActivity`'s `onEgressConsentChanged` calls
 * [schedulePeriodic] on enable / [cancelPeriodic] on disable, plus a
 * startup ensure-scheduled call when consent is already ON) and the pass
 * layer ([doWork]'s own `readEgressConsentEnabledOnce` read — the backstop
 * for a stray tick racing a since-revoked consent).
 */
class EnrichmentFetchWorker(
    appContext: Context,
    params: WorkerParameters,
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        val db = AppDatabase.getInstance(applicationContext)

        // Consult the shared scan governor before doing any
        // network-fetch work, mirroring BackfillWorker's own per-run check.
        //
        // **success(), NEVER retry().** A Halt here reports zero admission
        // for THIS tick (no rows attempted) but is a LAWFUL WorkManager
        // outcome, not a failure needing WorkManager's own exponential
        // backoff — `retry()` would park the drain up to WorkManager's ~5h
        // backoff ceiling. The persistent
        // com.voxmachinaaudio.player.data.enrichment.scan.EnrichmentScanner
        // poll loop (the live process-alive driver) or the periodic anchor's
        // own next tick re-derives once the halting condition changes. Note
        // the ENRICHMENT_FETCH battery carve-out (ScanGovernor.decide's own
        // KDoc, "Precedence" §2/§3) already means
        // this Halt is reachable only via THERMAL_CEILING or
        // ASSAY_IN_FLIGHT for this work class.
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

        val egressConsentEnabled = EnrichmentPreferenceStore.readEgressConsentEnabledOnce(applicationContext)

        // Process-wide single-flight guard
        // (com.voxmachinaaudio.player.data.enrichment.scan.EnrichmentPassSingleFlight,
        // that object's own class KDoc). The persistent
        // com.voxmachinaaudio.player.data.enrichment.scan.EnrichmentScanner
        // poll loop is the LIVE driver of this exact pass; wrapping this
        // call prevents this periodic/external-trigger tick from racing the
        // loop's own concurrent EnrichmentFetchPass.run() over the same rows.
        // A `null` (the loop already holds the slot) is treated as "nothing
        // to report this tick" — the loop, or this worker's own next
        // periodic/external-trigger tick, picks the drain back up once the
        // slot frees.
        val passResult = com.voxmachinaaudio.player.data.enrichment.scan.EnrichmentPassSingleFlight.runFetchExclusive {
            EnrichmentFetchPass.run(
                pendingEnrichmentDao = db.pendingEnrichmentDao(),
                songDao = db.songDao(),
                // process-wide singleton clients (AcoustIdApiClient.shared's
                // own KDoc: real TCP/TLS reuse across the persistent
                // EnrichmentScanner poll loop's own repeated calls).
                acoustIdClient = AcoustIdApiClient.shared,
                musicBrainzClient = MusicBrainzApiClient.shared,
                coverArtClient = CoverArtArchiveClient.shared,
                // Real byte-cache backed by the app's
                // private cacheDir (governed download + local seal; UI reads local).
                artCache = EnrichmentArtCacheImpl(applicationContext.cacheDir),
                egressConsentEnabled = egressConsentEnabled,
                // The release-scoped candidate store EnrichmentFetchPass.run
                // requires.
                candidateDao = db.enrichmentCandidateDao(),
                // The SAME per-tick
                // governorInputs supplier this doWork's own pass-entry check
                // already derived, re-consulted per row inside the pass.
                governorInputs = governorInputs,
            )
        } ?: EnrichmentFetchPass.PassResult(workRemaining = false)

        return Result.success()
    }

    companion object {
        const val WORK_NAME = "enrichment_fetch"

        /**
                 * Unique WorkManager work name for the periodic schedule.
                 * Deliberately SEPARATE from
                 * [WORK_NAME]: the periodic anchor and a one-time consent-flip/tap
                 * kick are different WorkManager request families
                 * ([androidx.work.PeriodicWorkRequest] vs
                 * [androidx.work.OneTimeWorkRequest]) — mirrors
                 * [com.voxmachinaaudio.player.data.loudness.scan.BackfillWorkerInitializer]'s
                 * own [com.voxmachinaaudio.player.data.loudness.scan.BackfillWorkerInitializer.WORK_NAME]/
                 * [com.voxmachinaaudio.player.data.loudness.scan.BackfillWorkerInitializer.CONTINUATION_WORK_NAME_A]
                 * split (that class's own KDoc: "using the same unique name would let
                 * a continuation's `ExistingWorkPolicy` collide with the periodic
                 * request's own `ExistingPeriodicWorkPolicy` lineage").
                 */
        const val PERIODIC_WORK_NAME = "enrichment_fetch_periodic"

        /**
                 * Repeat interval — the daily cadence. The
                 * persistent [com.voxmachinaaudio.player.data.enrichment.scan.EnrichmentScanner]
                 * poll loop (mirroring
                 * [com.voxmachinaaudio.player.data.loudness.scan.QueueDomainScanner]'s
                 * own `while (true)` shape) is the LIVE driver, re-checking
                 * admission every [com.voxmachinaaudio.player.data.enrichment.scan.EnrichmentScanner.GOVERNOR_POLL_MS]
                 * (5s) while the app process is alive. This periodic WorkManager
                 * anchor is what
                 * [com.voxmachinaaudio.player.data.loudness.scan.BackfillWorkerInitializer.PERIOD_HOURS]'s
                 * own periodic anchor is for BACKFILL: a QUIET dead-process
                 * backstop (a Doze-frozen/killed process has no live loop to poll
                 * with), not the primary recovery mechanism — the loop is.
                 */
        private const val PERIODIC_PERIOD_HOURS = 24L

        /** Flex window for [PERIODIC_PERIOD_HOURS]. Same OS-batching rationale as
                 *  every other periodic schedule in this codebase. */
        private const val PERIODIC_FLEX_HOURS = 1L

        /** [NetworkType.CONNECTED] — no work admitted while offline, mirrors
                 *  [com.voxmachinaaudio.player.audio.scrobble.ScrobbleSubmissionWorker.constraints]'s
                 *  own posture. Shared by [enqueue] and
                 *  [schedulePeriodic] — same admission posture for both request
                 *  shapes; deliberately does NOT combine
                 *  [Constraints.Builder.setRequiresDeviceIdle] with backoff criteria,
                 *  the incompatibility
                 *  [com.voxmachinaaudio.player.data.loudness.scan.BackfillWorkerInitializer]'s
                 *  own class KDoc documents ("Cannot set backoff criteria on an idle
                 *  mode job") — this class never sets device-idle at all, so the two
                 *  never collide. */
        fun constraints(): Constraints = Constraints.Builder()
            .setRequiredNetworkType(NetworkType.CONNECTED)
            .build()

        /**
                 * Enqueue one [EnrichmentFetchWorker] pass. Mirrors
                 * [com.voxmachinaaudio.player.audio.scrobble.ScrobbleSubmissionWorker.enqueue]'s
                 * shape exactly ([ExistingWorkPolicy.KEEP] — concurrent triggers do
                 * not stack workers).
                 *
                 * **[ExistingWorkPolicy.KEEP] on the single stable [WORK_NAME].**
                 * An external trigger's job is
                 * "ensure a chain is alive," never "restart it." No backoff criteria
                 * is set here — [doWork] never returns `retry()`; the persistent
                 * com.voxmachinaaudio.player.data.enrichment.scan.EnrichmentScanner
                 * poll loop is the live process-alive driver, and [schedulePeriodic]'s
                 * anchor is the dead-process backstop.
                 */
        fun enqueue(context: Context) {
            val request = OneTimeWorkRequestBuilder<EnrichmentFetchWorker>()
                .setConstraints(constraints())
                .build()
            WorkManager.getInstance(context)
                .enqueueUniqueWork(WORK_NAME, ExistingWorkPolicy.KEEP, request)
        }

        /**
                 * Register the periodic ENRICHMENT_FETCH schedule. Mirrors
                 * [com.voxmachinaaudio.player.data.loudness.scan.BackfillWorkerInitializer.scheduleBackfill]'s
                 * shape: [PeriodicWorkRequestBuilder] + [ExistingPeriodicWorkPolicy.UPDATE]
                 * (safe to call repeatedly, including from a startup
                 * ensure-scheduled check: an existing registration is updated in
                 * place).
                 *
                 * **Consent-gated at the CALL SITE, not here.** This
                 * function itself performs no consent read — `MainActivity`'s
                 * `onEgressConsentChanged(true)` and the startup ensure-scheduled
                 * check are the only intended callers, both already holding a fresh
                 * consent-ON read before calling. [doWork]'s own
                 * `readEgressConsentEnabledOnce` gate is the backstop for a tick that
                 * lands after a since-revoked consent (this schedule's own
                 * [cancelPeriodic] is the primary guarantee — see class KDoc).
                 */
        fun schedulePeriodic(context: Context) {
            val appContext = context.applicationContext
            val request = PeriodicWorkRequestBuilder<EnrichmentFetchWorker>(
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

        /**
                 * Unregister the periodic ENRICHMENT_FETCH schedule — the primary
                 * consent-revoke guarantee (class KDoc). Mirrors
                 * [com.voxmachinaaudio.player.data.loudness.scan.BackfillWorkerInitializer.cancelBackfill]'s
                 * own `cancelUniqueWork` call against a periodic-registered unique name
                 * (WorkManager has no `cancelUniquePeriodicWork` — `cancelUniqueWork`
                 * cancels periodic-or-one-time by name). Called from `MainActivity`'s
                 * `onEgressConsentChanged(false)`, alongside the existing
                 * `cancelUniqueWork(WORK_NAME)` for the one-time request.
                 */
        fun cancelPeriodic(context: Context) {
            val appContext = context.applicationContext
            WorkManager.getInstance(appContext).cancelUniqueWork(PERIODIC_WORK_NAME)
        }

        /**
                 * Legacy rotating-slot name — RETAINED SOLELY so [cancelAll] can
                 * reap a self-rechain continuation left pending by a pre-poll-loop
                 * build. The rotating-slot self-rechain mechanism itself is
                 * RETIRED — the persistent
                 * com.voxmachinaaudio.player.data.enrichment.scan.EnrichmentScanner
                 * poll loop is the live process-alive driver (mirroring
                 * com.voxmachinaaudio.player.data.loudness.scan.QueueDomainScanner),
                 * with [schedulePeriodic]'s anchor as the dead-process backstop.
                 * Nothing enqueues this name anymore; an install upgrading from the
                 * self-rechain build may still have a continuation pending here, and
                 * [cancelAll] must still be able to cancel it.
                 */
        const val CONTINUATION_WORK_NAME_A = "enrichment_fetch_continuation_a"

        /** Legacy rotating-slot name — [CONTINUATION_WORK_NAME_A]'s own KDoc. */
        const val CONTINUATION_WORK_NAME_B = "enrichment_fetch_continuation_b"

        /**
                 * Cancel EVERY unique work name this class ever enqueues under — the
                 * periodic anchor, the one-time [WORK_NAME], and BOTH legacy rotating
                 * continuation slots ([CONTINUATION_WORK_NAME_A]/[CONTINUATION_WORK_NAME_B]
                 * — retained solely so a pre-poll-loop build's leftover continuation
                 * gets reaped). The consent-off guarantee needs THIS, not just
                 * [cancelPeriodic].
                 */
        fun cancelAll(context: Context) {
            val appContext = context.applicationContext
            val workManager = WorkManager.getInstance(appContext)
            workManager.cancelUniqueWork(WORK_NAME)
            workManager.cancelUniqueWork(PERIODIC_WORK_NAME)
            workManager.cancelUniqueWork(CONTINUATION_WORK_NAME_A)
            workManager.cancelUniqueWork(CONTINUATION_WORK_NAME_B)
        }
    }
}
