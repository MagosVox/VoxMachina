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

package com.voxmachinaaudio.player.data.enrichment.submission

import android.content.Context
import androidx.work.BackoffPolicy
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
import com.voxmachinaaudio.player.data.loudness.scan.AndroidScanGovernorInputs
import com.voxmachinaaudio.player.data.loudness.scan.EngineSessionLivenessWitness
import com.voxmachinaaudio.player.data.loudness.scan.LoudnessDecodeBroker
import com.voxmachinaaudio.player.data.loudness.scan.ScanGovernor
import com.voxmachinaaudio.player.data.loudness.scan.ScanWorkClass
import com.voxmachinaaudio.player.persistence.EnrichmentPreferenceStore
import java.util.concurrent.TimeUnit

/**
 * `ContributionPass`'s WorkManager shell.
 *
 * **`doWork` is a one-line delegator to [ContributionPass.run]** — the exact
 * "thin Android shell, fat testable core" split
 * [com.voxmachinaaudio.player.data.enrichment.EnrichmentFetchWorker]
 * already establishes for this codebase's OTHER enrichment worker. Every
 * real decision — the per-chunk
 * consent re-check, the drain/quarantine/poll bounds — lives in
 * [ContributionPass], which this class merely assembles dependencies for and
 * invokes.
 *
 * **`ScanWorkClass.ENRICHMENT_FETCH` admission REUSED, no new `ScanWorkClass`
 * entry.** A
 * contribution drain is the SAME network-risk profile
 * [com.voxmachinaaudio.player.data.loudness.scan.ScanWorkClass.ENRICHMENT_FETCH]'s
 * own KDoc names for the sibling fetch worker: a lightweight, per-host-
 * rate-limited HTTP drip against the SAME `api.acoustid.org` host (in fact
 * the SAME [com.voxmachinaaudio.player.data.enrichment.network.EnrichmentHostRateLimiter.Host.ACOUSTID]
 * mutex/suspension state [AcoustIdSubmissionClient] already shares with
 * [com.voxmachinaaudio.player.data.enrichment.network.AcoustIdApiClient.lookup])
 * — never a whole-file decode (contrast BACKFILL/ENRICHMENT_FINGERPRINT).
 * `ENRICHMENT_FETCH`'s own battery carve-out
 * ([ScanGovernor.decide]'s own KDoc)
 * applies here too: this worker admits regardless of Battery Saver / low
 * battery, gated only by THERMAL_CEILING and ASSAY_IN_FLIGHT — the correct
 * posture for a rare, listener-initiated, rate-limited HTTP drip, not a heavy
 * speculative scan a battery-conscious listener would want throttled.
 * A THIRD `ScanWorkClass` sibling with an identical decision
 * table would be pure duplication for zero behavioral difference from the
 * existing entry.
 */
class ContributionWorker(
    appContext: Context,
    params: WorkerParameters,
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        val db = AppDatabase.getInstance(applicationContext)

        // Same governor-consult-before-work posture as
        // EnrichmentFetchWorker.doWork's own per-run check — a Halt reports
        // zero admission for THIS tick (nothing attempted), a lawful
        // WorkManager outcome, never a failure needing exponential backoff.
        val governorShell = AndroidScanGovernorInputs(applicationContext)
        val governorInputs = governorShell.snapshot(
            sessionActive = EngineSessionLivenessWitness.current,
            assayInFlight = LoudnessDecodeBroker.shared.assayInFlight,
        )
        if (ScanGovernor.decide(ScanWorkClass.ENRICHMENT_FETCH, governorInputs) is ScanGovernor.Verdict.Halt) {
            return Result.success()
        }

        val passResult = ContributionPass.run(
            pendingEnrichmentDao = db.pendingEnrichmentDao(),
            // Process-wide singleton would need its OWN AcoustIdSubmissionClient
            // shared instance — unlike AcoustIdApiClient.shared, this class
            // constructs a fresh client per invocation today (this worker's
            // own cadence — user-initiated + a quiet 24h dead-process
            // backstop — never approaches the "reconstructed every ~60s"
            // cost AcoustIdApiClient.shared's own KDoc names as ITS
            // motivating concern; a future high-frequency caller of this
            // worker should reconsider this call site, not assume it is
            // already hoisted).
            client = AcoustIdSubmissionClient(),
            loadUserKey = { AcoustIdKeystore.load(applicationContext) },
            submissionConsentEnabled = {
                EnrichmentPreferenceStore.readSubmissionConsentEnabledOnce(applicationContext)
            },
        )

        // RETRY resumes promptly via WorkManager's own retry
        // scheduling (a shared-host suspension is typically seconds-to-
        // minutes, not the 24h backstop's own cadence); every other outcome
        // (COMPLETED / CONSENT_STOPPED / FEATURE_FATAL) is a LAWFUL "nothing
        // more to do THIS tick" ending, not a failure — the periodic anchor
        // or the next Contribute tap re-derives.
        return when (passResult.outcome) {
            ContributionPass.Outcome.RETRY -> Result.retry()
            else -> Result.success()
        }
    }

    companion object {
        const val WORK_NAME = "acoustid_contribution"

        /** Unique WorkManager work name for the periodic dead-process
         *  backstop — deliberately SEPARATE from [WORK_NAME], mirrors
         *  [com.voxmachinaaudio.player.data.enrichment.EnrichmentFetchWorker.PERIODIC_WORK_NAME]'s
         *  own "periodic anchor and a one-time tap/enqueue kick are different
         *  WorkManager request families" split. */
        const val PERIODIC_WORK_NAME = "acoustid_contribution_periodic"

        /** Quiet dead-process backstop cadence — mirrors
         *  [com.voxmachinaaudio.player.data.enrichment.EnrichmentFetchWorker]'s
         *  own 24h posture: the 24h periodic
         *  backstop is ONLY a dead-process safety net, scoped to the attested
         *  set — it never fires in normal
         *  use and never sweeps new tracks. The live driver is
         *  [enqueueOnce]'s ON-TAP dispatch, not this anchor. */
        private const val PERIODIC_PERIOD_HOURS = 24L

        /** Flex window — same OS-batching rationale as every other periodic
         *  schedule in this codebase. */
        private const val PERIODIC_FLEX_HOURS = 1L

        /** [NetworkType.CONNECTED] — no work admitted while offline, mirrors
         *  [com.voxmachinaaudio.player.data.enrichment.EnrichmentFetchWorker.constraints]'s
         *  own posture. */
        fun constraints(): Constraints = Constraints.Builder()
            .setRequiredNetworkType(NetworkType.CONNECTED)
            .build()

        /**
         * [BackoffPolicy.LINEAR] retry
         * floor for [Result.retry()] outcomes, coordinated with the shared
         * [com.voxmachinaaudio.player.data.enrichment.network.EnrichmentHostRateLimiter.Host.ACOUSTID]
         * suspension window (~65-125s `Retry-After`, that enum's own class
         * KDoc). WorkManager's OWN default backoff (unset criteria) is
         * [BackoffPolicy.EXPONENTIAL] starting at 30s and ratcheting toward a
         * 5-HOUR cap — several consecutive 429s would leave a retry parked
         * far past the real, much shorter suspension the rate limiter is
         * already tracking. [BackoffPolicy.LINEAR] grows by a constant
         * [WORK_RETRY_BACKOFF_FLOOR_MS] per attempt instead of doubling, so a
         * retry stays roughly proportional to (rather than exponentially
         * overshooting) the suspension window it exists to wait out.
         *
         * [WORK_RETRY_BACKOFF_FLOOR_MS] is `10_000L` — WorkManager clamps
         * `setBackoffCriteria`'s delay to its own hard-coded 10-second
         * minimum (`WorkRequest.MIN_BACKOFF_MILLIS`) regardless of a smaller
         * value passed in, so this IS the smallest floor WorkManager will
         * actually honor; the [com.voxmachinaaudio.player.data.enrichment.network.EnrichmentHostRateLimiter.Host.ACOUSTID]
         * 334ms per-request mutex spacing is not itself a usable floor here
         * (a WorkManager retry delay an order of magnitude below its own
         * enforced minimum would simply be silently clamped up to 10s
         * anyway).
         */
        private const val WORK_RETRY_BACKOFF_FLOOR_MS = 10_000L

        /** [OneTimeWorkRequestBuilder] shared by every one-time enqueue —
         *  [constraints] plus the [WORK_RETRY_BACKOFF_FLOOR_MS]/[BackoffPolicy.LINEAR]
         *  retry floor above. `internal`, not `private`, so
         *  [ContributionWorkerBackoffTest][com.voxmachinaaudio.player.data.enrichment.submission.ContributionWorkerBackoffTest]
         *  can assert the built request's own `workSpec` carries this backoff
         *  criteria, not just that the KDoc claims it does. */
        internal fun contributionRequest() = OneTimeWorkRequestBuilder<ContributionWorker>()
            .setConstraints(constraints())
            .setBackoffCriteria(BackoffPolicy.LINEAR, WORK_RETRY_BACKOFF_FLOOR_MS, TimeUnit.MILLISECONDS)
            .build()

        /**
         * Enqueue one [ContributionWorker] pass — the Contribute tap's OWN
         * dispatch (Contribute ENQUEUES only; all egress is the
         * worker's). [ExistingWorkPolicy.KEEP] on the single stable
         * [WORK_NAME] — a second tap while a drain is already in flight does
         * not stack a second worker.
         *
         * **The already-running (or already-queued) pass does not self-loop
         * to pick up the second tap's own batch WITHIN the same run** (see
         * [com.voxmachinaaudio.player.data.enrichment.submission.ContributionPass]'s
         * own class KDoc). Instead: [ContributionPass.run] is a single
         * bounded pass whose OWN end-of-pass remaining-work re-check finds
         * the second tap's freshly-attested batch (if it landed before that
         * pass's Phase A read, or even after — a row attested moments too
         * late for THIS pass's read still shows up in the re-check as
         * "remaining work") and returns [ContributionPass.Outcome.RETRY],
         * which [doWork] maps to `Result.retry()` — WorkManager re-dispatches
         * the SAME [WORK_NAME] on its own bounded backoff, no second
         * `enqueueOnce` call needed. [ExistingWorkPolicy.KEEP] here still
         * matters for the case where a second tap's `enqueueOnce` call itself
         * races a pass already mid-run: it never stacks a duplicate worker,
         * mirrors
         * [com.voxmachinaaudio.player.data.enrichment.EnrichmentFetchWorker.enqueue]'s
         * own "ensure a chain is alive, never restart it" posture.
         */
        fun enqueueOnce(context: Context) {
            WorkManager.getInstance(context)
                .enqueueUniqueWork(WORK_NAME, ExistingWorkPolicy.KEEP, contributionRequest())
        }

        /**
         * Register the periodic dead-process backstop
         * ([ExistingPeriodicWorkPolicy.UPDATE], safe to call repeatedly
         * including from a startup ensure-scheduled check). Mirrors
         * [com.voxmachinaaudio.player.data.enrichment.EnrichmentFetchWorker.schedulePeriodic]'s
         * own shape.
         *
         * The production call site is
         * `MainActivity`'s `onSubmissionConsentChanged` branch — mirrors
         * `onEgressConsentChanged`'s own `EnrichmentFetchWorker.schedulePeriodic`
         * wiring, scheduled when the listener flips submission consent ON,
         * cancelled via [cancelAll] when flipped OFF. It is the dead-process +
         * stranded-batch safety net — the drain itself
         * runs on the tap; this only resumes it if the app was force-killed
         * mid-drain and never reopened.
         */
        fun schedulePeriodic(context: Context) {
            val appContext = context.applicationContext
            val request = PeriodicWorkRequestBuilder<ContributionWorker>(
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

        /** Unregister the periodic backstop — mirrors
         *  [com.voxmachinaaudio.player.data.enrichment.EnrichmentFetchWorker.cancelPeriodic]'s
         *  own `cancelUniqueWork` call against a periodic-registered unique
         *  name. Reached via [cancelAll]. */
        fun cancelPeriodic(context: Context) {
            WorkManager.getInstance(context.applicationContext).cancelUniqueWork(PERIODIC_WORK_NAME)
        }

        /** Cancel every unique work name this class enqueues under — the
         *  one-time [WORK_NAME] and the periodic [PERIODIC_WORK_NAME].
         *  `MainActivity`'s `onSubmissionConsentChanged` branch calls
         *  this on consent-OFF, mirroring
         *  [com.voxmachinaaudio.player.data.enrichment.EnrichmentFetchWorker.cancelAll]'s
         *  own shape. */
        fun cancelAll(context: Context) {
            val appContext = context.applicationContext
            val workManager = WorkManager.getInstance(appContext)
            workManager.cancelUniqueWork(WORK_NAME)
            workManager.cancelUniqueWork(PERIODIC_WORK_NAME)
        }

        /**
         * **Cold-start / foreground re-arm gate.**
         *
         * Unlike [com.voxmachinaaudio.player.data.enrichment.EnrichmentFetchWorker]
         * and [com.voxmachinaaudio.player.data.enrichment.EnrichmentFingerprintWorker]
         * (both re-armed by a `MainActivity` startup `LaunchedEffect(Unit)`
         * block, `MainActivity.kt:749-760` / `:794-805`), [schedulePeriodic]
         * fires ONLY from the `onSubmissionConsentChanged` toggle
         * callback — after an OS force-stop mid-drain, an attested-but-unsent
         * batch (`attestedAtMs` set, `submittedAtMs` null) would never resume
         * until the listener manually re-tapped the toggle or re-entered the
         * Contribute screen. This function is the third startup block's own
         * body, factored out of `MainActivity`'s Compose `LaunchedEffect` so
         * the consent-gate → re-arm sequence is directly unit-testable with
         * injected fakes (no `androidx.work:work-testing` dependency exists
         * in this codebase — see [ContributionWorkerBackoffTest]'s own class
         * KDoc / [com.voxmachinaaudio.player.data.enrichment.EnrichmentFetchWorkerPeriodicTest]'s
         * own "no-throw" ceiling for the alternative this sidesteps).
         *
         * NO enqueue-on-startup of a fresh batch — only re-arm the periodic
         * drain of already-attested rows (Contribute ENQUEUES; the worker
         * drains). [schedulePeriodic] itself
         * uses `UPDATE`, so a re-arm on an already-scheduled worker updates
         * that registration in place — safe to call on every cold start.
         *
         * @param submissionConsentEnabled one-shot read of the
         *   submission-consent flag (production:
         *   [com.voxmachinaaudio.player.persistence.EnrichmentPreferenceStore.readSubmissionConsentEnabledOnce]),
         *   threaded as a suspend lambda — same functional-DI idiom
         *   [com.voxmachinaaudio.player.data.enrichment.EnrichmentFingerprintTapWiring]'s
         *   own KDoc documents for [com.voxmachinaaudio.player.data.loudness.scan.ScanGovernor]'s
         *   suppliers.
         * @param schedulePeriodic the re-arm action (production: `{
         *   schedulePeriodic(context) }`, this same companion function) —
         *   threaded as a lambda purely for test injection; production call
         *   sites always pass the real one.
         */
        suspend fun rearmPeriodicIfConsented(
            submissionConsentEnabled: suspend () -> Boolean,
            schedulePeriodic: () -> Unit,
        ) {
            if (submissionConsentEnabled()) {
                schedulePeriodic()
            }
        }
    }
}
