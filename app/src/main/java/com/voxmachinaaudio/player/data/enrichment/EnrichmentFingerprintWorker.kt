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
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.voxmachinaaudio.player.VoxLog
import com.voxmachinaaudio.player.data.loudness.measurementRowFor
import com.voxmachinaaudio.player.data.db.AppDatabase
import com.voxmachinaaudio.player.data.db.SongEntity
import com.voxmachinaaudio.player.data.loudness.LoudnessMeasurementDao
import com.voxmachinaaudio.player.data.loudness.LoudnessMeasurementDecoder
import com.voxmachinaaudio.player.data.loudness.LoudnessMeasurementEntity
import com.voxmachinaaudio.player.data.loudness.LoudnessProvenance
import com.voxmachinaaudio.player.data.loudness.scan.AndroidScanGovernorInputs
import com.voxmachinaaudio.player.data.loudness.scan.EngineSessionLivenessWitness
import com.voxmachinaaudio.player.data.loudness.scan.LoudnessDecodeBroker
import com.voxmachinaaudio.player.data.loudness.scan.ScanGovernor
import com.voxmachinaaudio.player.data.loudness.scan.ScanWorkClass
import com.voxmachinaaudio.player.persistence.EnrichmentPreferenceStore
import com.voxmachinaaudio.player.persistence.LoudnessAcquisitionPreferenceStore
import kotlinx.coroutines.CancellationException
import java.util.concurrent.TimeUnit

/**
 * `ScanWorkClass.ENRICHMENT_FINGERPRINT`'s WorkManager shell. It is an
 * independent work class, a sibling of `BACKFILL`/`QUEUE_SCAN`: independently
 * consent-gated and independently `ScanGovernor`-classed. It must not be
 * hard-coupled to the loudness pass, because riding *inside* the loudness scan
 * would tie enrichment coverage to whether the listener enabled Loudness
 * Normalization. Its own work list ([FingerprintCandidateDao.fingerprintCandidates])
 * is keyed on `pending_enrichment` coverage, never on loudness coverage.
 *
 * **Why a ride-along alone is not enough.** The fingerprint tap is also wired
 * as a ride-along inside
 * [com.voxmachinaaudio.player.data.loudness.scan.QueueDomainScanner]
 * (QUEUE_SCAN) and
 * [com.voxmachinaaudio.player.data.loudness.scan.BackfillWorker]
 * (BACKFILL), both of which are cache-first on `loudness_measurements`
 * ([com.voxmachinaaudio.player.data.loudness.scan.BackfillPass]'s own
 * `measureOneBackfillTrack`: `val existing = loudnessDao.findBySongId(songId)`;
 * `if (existing != null && !existing.carriesSamplePeak()) return false` —
 * the backfill's own stale lane re-measures pre-cutoff sample-peak rows, which
 * this worker never does). An already-loudness-measured library would
 * therefore produce ZERO fingerprints from those paths alone.
 *
 * **Reuses the SAME decode primitive, no second decode stack.** Every candidate
 * is decoded through [EnrichmentFingerprintTapWiring.measureWithOptionalFingerprintTap]
 * — the SAME helper [QueueDomainScanner]/[BackfillPass] ride. This worker
 * does not open a parallel Chromaprint pipeline; it is simply a THIRD call
 * site for the identical tap-wrapped [LoudnessMeasurementDecoder.measure]
 * call, on its own independent work list.
 *
 * **Thin Android shell, fat testable core.** [doWork] assembles
 * dependencies and delegates to [EnrichmentFingerprintPass.run], which needs
 * nothing from [CoroutineWorker] itself (the same split as
 * [BackfillWorker]/[EnrichmentFetchWorker]).
 *
 * **Governed like [ScanWorkClass.BACKFILL], not [ScanWorkClass.QUEUE_SCAN].**
 * A fingerprint decode is a WHOLE-FILE CPU pass (typically a few SECONDS per
 * song). It takes BACKFILL's tiered-worker-ceiling governance shape rather than
 * QUEUE_SCAN's light imminent-listening ride-along, because whole-file decode
 * is serially CPU-heavy and latency-insensitive. See
 * [ScanWorkClass.ENRICHMENT_FINGERPRINT] and [ScanGovernor.decide]'s
 * class-specific-gate bullet. Unlike BACKFILL, fingerprint carries no charging
 * requirement (Samsung "Protect Battery" reports NOT_CHARGING while plugged in,
 * wrongly starving the work); it remains gated on thermal / battery-saver /
 * low-battery / assay-in-flight.
 *
 * **The local-compute toggle gates this class, not egress consent.**
 * [EnrichmentPreferenceStore.readEnrichmentEnabledOnce]
 * is the local-compute toggle this worker consults — network egress consent
 * ([EnrichmentPreferenceStore.readEgressConsentEnabledOnce],
 * [EnrichmentFetchWorker]'s own gate) is an entirely separate axis this class
 * never reads. A listener with fingerprint-compute ON and egress consent OFF
 * still gets local fingerprints computed and queued (dormant at
 * [com.voxmachinaaudio.player.data.enrichment.EnrichmentStage.FINGERPRINT]'s
 * successor stage until egress consent independently admits the network
 * fetch worker) — the two toggles compose exactly as
 * [EnrichmentPreferenceStore]'s own class KDoc already documents.
 */
class EnrichmentFingerprintWorker(
    appContext: Context,
    params: WorkerParameters,
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        // Backstop mirroring EnrichmentFetchWorker.doWork's own egress-consent
        // backstop for a stray tick racing a since-revoked toggle. The
        // scheduling layer (schedulePeriodic/cancelPeriodic, MainActivity's
        // onEnrichmentEnabledChanged) is the PRIMARY guarantee; this is the
        // safety net for a tick that lands just after a disable.
        if (!EnrichmentPreferenceStore.readEnrichmentEnabledOnce(applicationContext)) {
            return Result.success()
        }

        val db = AppDatabase.getInstance(applicationContext)
        val governorShell = AndroidScanGovernorInputs(applicationContext)
        val governorInputs: () -> ScanGovernor.ScanGovernorInputs = {
            governorShell.snapshot(
                sessionActive = EngineSessionLivenessWitness.current,
                assayInFlight = LoudnessDecodeBroker.shared.assayInFlight,
            )
        }

        // Pass-entry governor check — mirrors EnrichmentFetchWorker.doWork's
        // own single pass-entry check (NOT BackfillWorker's per-slice
        // multi-worker re-check machinery; EnrichmentFingerprintPass.run
        // still re-checks per-candidate below, single-threaded — see that
        // object's KDoc "deliberate simplification" note).
        //
        // **success(), NEVER retry().** A Halt here defers the whole tick as
        // a LAWFUL WorkManager outcome, not a failure — see
        // EnrichmentFetchWorker's own doWork KDoc for the full "retry() parks
        // up to ~5h" rationale this mirrors.
        if (ScanGovernor.decide(ScanWorkClass.ENRICHMENT_FINGERPRINT, governorInputs()) is ScanGovernor.Verdict.Halt) {
            return Result.success()
        }

        // Process-wide single-flight guard
        // (com.voxmachinaaudio.player.data.enrichment.scan.EnrichmentPassSingleFlight,
        // that object's own class KDoc), mirroring EnrichmentFetchWorker: the
        // persistent EnrichmentScanner poll loop is a SECOND live driver of this
        // exact pass. A `null` (the loop already holds
        // the slot) reports zero progress THIS tick — no continuation is
        // scheduled; the loop, or this worker's own next periodic/manual-kick
        // tick, resumes once the slot frees.
        val passResult = com.voxmachinaaudio.player.data.enrichment.scan.EnrichmentPassSingleFlight.runFingerprintExclusive {
            EnrichmentFingerprintPass.run(
                fingerprintCandidateDao = db.fingerprintCandidateDao(),
                pendingEnrichmentDao = db.pendingEnrichmentDao(),
                excludedFingerprintFolderDao = db.excludedFingerprintFolderDao(),
                loudnessDao = db.loudnessMeasurementDao(),
                broker = LoudnessDecodeBroker.shared,
                decoderFactory = { LoudnessMeasurementDecoder(applicationContext) },
                governorInputs = governorInputs,
                enrichmentEnabledProvider = {
                    EnrichmentPreferenceStore.readEnrichmentEnabledOnce(applicationContext)
                },
                // The loudness-bonus write (processOneCandidate's own KDoc,
                // "Loudness handling") must be consent-gated, not merely idempotent:
                // a listener with enrichment ON and Loudness Normalization OFF must not
                // get loudness measurements written. Mirrors [enrichmentEnabledProvider]'s
                // own DI shape — same one-shot-read-per-candidate idiom,
                // LoudnessAcquisitionPreferenceStore.readAcquisitionEnabledOnce
                // being the SAME store LoudnessAcquisitionController.start/
                // PlaybackViewModel already read for the acquisition-enable
                // preference.
                loudnessAcquisitionEnabledProvider = {
                    LoudnessAcquisitionPreferenceStore.readAcquisitionEnabledOnce(applicationContext)
                },
            )
        } ?: EnrichmentFingerprintPass.PassResult(processedCount = 0, workRemaining = false)

        // Producer→consumer kick — this pass
        // just produced fresh pending_enrichment rows at MBID stage
        // (processedCount > 0), but EnrichmentFetchWorker otherwise only
        // wakes on its 24h periodic anchor / consent-flip / the persistent
        // EnrichmentScanner poll loop; a freshly-fingerprinted row
        // would otherwise sit unpicked until one of those next fires. Consent
        // read FRESH at kick time (mirrors EnrichmentFetchWorker.doWork's own
        // readEgressConsentEnabledOnce idiom just above its
        // EnrichmentFetchPass.run call) — never a stale captured flag. Gated
        // on egress consent anyway even though an ungated kick would be harmless
        // (EnrichmentFetchWorker.doWork's own consent backstop returns early
        // with zero admission) — avoids a needless wakeup when egress consent
        // is off. EnrichmentFetchWorker.enqueue is a KEEP external trigger on
        // the stable WORK_NAME — a fetch
        // already running/queued simply absorbs the kick.
        if (shouldKickFetch(
                processedCount = passResult.processedCount,
                egressConsentEnabled = EnrichmentPreferenceStore.readEgressConsentEnabledOnce(applicationContext),
            )
        ) {
            EnrichmentFetchWorker.enqueue(applicationContext)
        }

        return Result.success()
    }

    companion object {
        /** Unique WorkManager work name for the prompt one-time kick — this
         *  worker does not self-rechain (the persistent EnrichmentScanner
         *  poll loop is the live process-alive driver); this name is used
         *  ONLY for the enable-time prompt kick ([kickNow]). */
        const val WORK_NAME = "enrichment_fingerprint_kick"

        /**
         * Pure producer→consumer kick decision — no `Context`/`WorkManager`, so
         * [doWork]'s kick call is directly
         * unit-testable with plain values. Fires when this tick processed at
         * least one candidate
         * ([processedCount] > 0) AND egress consent is presently on.
         * [processedCount] means "a candidate's decode completed this tick" —
         * which is USUALLY a fresh `pending_enrichment` MBID row, but NOT
         * strictly: a decode that succeeds while the fingerprint itself fails
         * (row → FAILED), or a mid-batch toggle flip that suppresses the row
         * write, also counts. Such an edge produces one HARMLESS extra kick —
         * [EnrichmentFetchWorker] wakes, finds nothing new via `findByStage`,
         * and returns immediately with no work. A consent-off
         * listener still sees zero network-adjacent wakeups; and even were one
         * to slip through, [EnrichmentFetchWorker.enqueue]/[EnrichmentFetchWorker.doWork]'s
         * own consent backstop independently no-ops it (defense in depth, not
         * the only gate).
         */
        internal fun shouldKickFetch(processedCount: Int, egressConsentEnabled: Boolean): Boolean =
            processedCount > 0 && egressConsentEnabled

        /** Unique WorkManager work name for the periodic schedule — SEPARATE
         *  from [WORK_NAME], mirroring
         *  [EnrichmentFetchWorker.PERIODIC_WORK_NAME]'s own split from
         *  [EnrichmentFetchWorker.WORK_NAME] (periodic anchor vs. one-time
         *  request are different WorkManager request families). */
        const val PERIODIC_WORK_NAME = "enrichment_fingerprint_periodic"

        /**
         * Repeat interval — the 12h
         * ([com.voxmachinaaudio.player.data.loudness.scan.BackfillWorkerInitializer.PERIOD_HOURS]-mirroring)
         * cadence. The persistent
         * [com.voxmachinaaudio.player.data.enrichment.scan.EnrichmentScanner]
         * poll loop (mirroring
         * [com.voxmachinaaudio.player.data.loudness.scan.QueueDomainScanner]'s
         * own `while (true)` shape) is the LIVE driver, re-checking
         * admission every [com.voxmachinaaudio.player.data.enrichment.scan.EnrichmentScanner.GOVERNOR_POLL_MS]
         * (5s) while the app process is alive — including the "listener still
         * watching, chain quietly died mid-session" case ([EnrichmentForegroundResumeKick]'s
         * own KDoc names this gap: `ON_START` never re-fires absent a background/
         * foreground transition). This periodic WorkManager anchor is
         * what BACKFILL's own periodic anchor already is: a QUIET
         * dead-process backstop, not the primary recovery mechanism.
         */
        private const val PERIODIC_PERIOD_HOURS = 12L

        /** Flex window for [PERIODIC_PERIOD_HOURS]. Same OS-batching rationale
         *  as every other periodic schedule in this codebase. */
        private const val PERIODIC_FLEX_HOURS = 1L

        /**
         * No constraints — this is local decode work, no network dependency
         * (unlike [EnrichmentFetchWorker.constraints]'s `NetworkType.CONNECTED`).
         * A charging constraint is deliberately NOT registered at the
         * WorkManager level — and fingerprint
         * carries NO charging requirement at the [ScanGovernor] level either
         * (Samsung "Protect Battery" reports NOT_CHARGING while plugged in,
         * wrongly starving the work). [ScanGovernor.decide]'s
         * [ScanWorkClass.ENRICHMENT_FINGERPRINT] arm still enforces the
         * thermal / battery-saver / low-battery / assay-in-flight gates
         * continuously at every tick, so a WorkManager-level pre-filter would
         * only add a coarser, redundant device-health check (contrast
         * [com.voxmachinaaudio.player.data.loudness.scan.BackfillWorkerInitializer]'s
         * own class KDoc, which explains why THAT class layers a constraint
         * set: BACKFILL's is a cheap OS-level pre-filter ahead of a
         * multi-worker fan-out; this worker has no such fan-out to protect
         * ahead of).
         */
        fun constraints(): Constraints = Constraints.NONE

        /**
         * Register the periodic ENRICHMENT_FINGERPRINT schedule — mirrors
         * [EnrichmentFetchWorker.schedulePeriodic]'s shape exactly
         * ([PeriodicWorkRequestBuilder] + [ExistingPeriodicWorkPolicy.UPDATE],
         * safe to call repeatedly). **Consent-gated at the CALL SITE, not here** —
         * `MainActivity`'s `onEnrichmentEnabledChanged(true)` and the startup
         * ensure-scheduled check are the intended callers; [doWork]'s own
         * local-compute toggle read is the backstop for a tick racing a since-revoked
         * toggle.
         */
        fun schedulePeriodic(context: Context) {
            val appContext = context.applicationContext
            val request = PeriodicWorkRequestBuilder<EnrichmentFingerprintWorker>(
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

        /** Unregister the periodic schedule — mirrors
         *  [EnrichmentFetchWorker.cancelPeriodic]. Called from
         *  `MainActivity`'s `onEnrichmentEnabledChanged(false)`. */
        fun cancelPeriodic(context: Context) {
            val appContext = context.applicationContext
            WorkManager.getInstance(appContext).cancelUniqueWork(PERIODIC_WORK_NAME)
        }

        /**
         * Fire a prompt one-shot pass NOW — mirrors
         * [com.voxmachinaaudio.player.data.loudness.scan.BackfillWorkerInitializer.kickBackfillNow]'s
         * rationale: [schedulePeriodic] registers a 12h-period request, so a
         * listener who just turned the local-compute toggle on would otherwise see zero
         * fingerprint progress for up to 12h.
         *
         * **[ExistingWorkPolicy.KEEP], not `REPLACE`.**
         * EVERY external trigger "ensures a chain is
         * alive," never "restarts it" — `REPLACE` here would cancel an
         * ALREADY-EXECUTING [WORK_NAME] request mid-decode were `kickNow`
         * ever called a second time while the first is still running. `KEEP`
         * under [WORK_NAME] means a second kick while the first is still in
         * flight is simply absorbed — the first is already draining the same
         * work list.
         */
        fun kickNow(context: Context) {
            val appContext = context.applicationContext
            val request = OneTimeWorkRequestBuilder<EnrichmentFingerprintWorker>()
                .setConstraints(constraints())
                .build()
            WorkManager.getInstance(appContext)
                .enqueueUniqueWork(WORK_NAME, ExistingWorkPolicy.KEEP, request)
        }

        /**
         * Legacy rotating-slot name — RETAINED SOLELY so [cancelAll] can
         * reap a self-rechain continuation left pending by a pre-poll-loop
         * build. Mirrors
         * [EnrichmentFetchWorker.CONTINUATION_WORK_NAME_A]'s own KDoc for the
         * full rationale. Nothing enqueues this name anymore.
         */
        const val CONTINUATION_WORK_NAME_A = "enrichment_fingerprint_continuation_a"

        /** Legacy rotating-slot name — [CONTINUATION_WORK_NAME_A]'s own KDoc. */
        const val CONTINUATION_WORK_NAME_B = "enrichment_fingerprint_continuation_b"

        /**
         * Cancel EVERY unique work name this class ever enqueues under — the
         * periodic anchor, the one-time [WORK_NAME] kick, and BOTH legacy
         * rotating continuation slots ([CONTINUATION_WORK_NAME_A]/
         * [CONTINUATION_WORK_NAME_B] — retained solely so a pre-poll-loop
         * build's leftover continuation gets reaped). Mirrors
         * [EnrichmentFetchWorker.cancelAll]/[com.voxmachinaaudio.player.data.loudness.scan.BackfillWorkerInitializer.cancelBackfill]'s
         * own "cancel all together" discipline.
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

/**
 * The REAL, testable ENRICHMENT_FINGERPRINT pass — a plain top-level `object`
 * (mirrors [com.voxmachinaaudio.player.data.loudness.scan.BackfillPass]'s
 * own "needs NOTHING from `CoroutineWorker`" shape) so [run] is directly unit
 * testable with hand-fakes, no `androidx.work` machinery in the picture.
 *
 * **Deliberate simplification vs. [BackfillPass].**
 * No multi-worker fan-out — a single serial loop over one bounded batch, even
 * though [ScanGovernor.decide] resolves a real
 * [ScanGovernor.Verdict.Admitted.workerCeiling] for this class (reusing
 * BACKFILL's own tiered table, [ScanGovernor.workerCeiling] KDoc). This
 * mirrors [EnrichmentFetchWorker]'s own precedent of NOT consuming
 * [ScanGovernor.Verdict.Admitted.workerCeiling] at all (that class's `doWork`
 * only branches on Halt-vs-Admitted). A [BackfillWorkListCursor]-style
 * shared-cursor fan-out could be added here if field data
 * shows a serial loop under-converges; the governor's ceiling arm already
 * exists and needs no schema change to support that.
 *
 * **Per-candidate governor re-check, not merely pass-entry.**
 * [run] re-derives [governorInputs]
 * and re-checks [ScanGovernor.decide] before EVERY candidate in the batch —
 * a mid-batch Halt (charger unplugged, thermal ceiling crossed, an assay
 * starting) abandons the REMAINDER of the batch at that slice boundary,
 * exactly the uniform-ABANDON contract [ScanGovernor]'s own class KDoc
 * specifies. Nothing is left mid-decode: a candidate is either fully
 * processed or never claimed.
 *
 * **Wall-clock time-box on the batch loop.**
 * Every candidate is a WHOLE-FILE decode — typically a few seconds/song, but a
 * long hi-res track can run much longer, and WorkManager's own execution slice
 * is only ~10 minutes. Enough long tracks in one batch could otherwise blow the
 * slice and get this worker KILLED mid-batch — which is why the batch is bounded
 * by wall-clock, not by the [BATCH_LIMIT] count. [run] stamps a start time via the injected [nowMs] clock and
 * checks [BATCH_WALL_CLOCK_BUDGET_MS] before STARTING each new candidate
 * (never mid-decode — an in-progress decode always runs to completion) —
 * comfortably under the 10-minute slice so [run] always gets a chance to
 * return before the OS would otherwise kill this worker mid-batch.
 * `doWork` ALWAYS returns [Result.success], never `Result.retry()`
 * — this time-box's payoff is
 * therefore giving [run] a clean early return with `haltedEarly=true`
 * (feeding [PassResult.workRemaining] below) rather than getting killed
 * mid-batch with no result recorded at all. This is a second, independent
 * abandon trigger alongside the governor Halt above;
 * both set the same `haltedEarly` signal so [PassResult.workRemaining]
 * reports true either way.
 */
internal object EnrichmentFingerprintPass {
    private const val TAG = "EnrichmentFingerprintPass"

    /**
     * Wall-clock budget for one batch's worth of decoding — ~8 minutes,
     * comfortably under WorkManager's own ~10-minute
     * execution slice ([BATCH_LIMIT]'s own KDoc). Checked before starting
     * each new candidate, never mid-decode. Clock discipline: taken via the
     * injected [nowMs] lambda (default [System.currentTimeMillis]), not read
     * ambiently — mirrors
     * [com.voxmachinaaudio.player.data.enrichment.writeback.TagWriteBackOrchestrator]'s
     * own injected `clock: () -> Long = System::currentTimeMillis` and
     * [com.voxmachinaaudio.player.data.loudness.scan.ReanchorDebouncer]'s
     * own "deterministically unit-testable with a fake clock" rationale, so
     * this time-box is unit-testable.
     */
    const val BATCH_WALL_CLOCK_BUDGET_MS: Long = EnrichmentPassTiming.BATCH_WALL_CLOCK_BUDGET_MS

    /**
     * Query-load memory guard, NOT a throughput throttle — bounds how many
     * [SongEntity] rows [FingerprintCandidateDao.fingerprintCandidates]
     * loads into memory in one call. Real Chromaprint decode is a whole-file pass
     * (it rides the SAME shared loudness decoder [BackfillPass]/
     * [QueueDomainScanner] use) and typically costs a
     * few SECONDS per song. A small count would finish the batch loop in seconds
     * while WorkManager's own execution slice is ~10
     * minutes, then idle until the next tick, throttling real
     * throughput to a few songs/minute. The operative bound
     * is therefore [BATCH_WALL_CLOCK_BUDGET_MS] (~8 minutes, checked before
     * starting each candidate below) — decode-time-agnostic, so it needs no
     * per-device / debug-vs-release retuning. 64 is sized purely as a memory
     * ceiling on the query's in-memory row list, comfortably reachable within
     * the wall-clock budget at normal decode speeds without over-fetching.
     */
    const val BATCH_LIMIT: Int = 64

    /** One pass's outcome — [processedCount] tracks was newly fingerprinted
     *  (or loudness-bonus-completed) this tick; [workRemaining] is a coarse
     *  heuristic ("did this tick's query return a FULL batch, or did the
     *  governor abandon before exhausting it") — never a precise re-count,
     *  mirroring [com.voxmachinaaudio.player.data.enrichment.EnrichmentFetchPass]'s
     *  own "snapshots its work-list up front... NOT a full drain" posture.
     *
     *  **[candidateCount].** The RAW
     *  size of THIS call's [FingerprintCandidateDao.fingerprintCandidates]
     *  result — the fresh, unfiltered admission-scan row count, taken BEFORE
     *  any per-candidate claim/decode outcome. Unlike [workRemaining] (a
     *  batch-fullness heuristic, this class's own KDoc above), `candidateCount
     *  == 0` is a genuine DB-row-existence fact: the query itself returned
     *  nothing, full stop — there is no separate "eligible but not yet
     *  attempted" concept on this pass the way [EnrichmentFetchPass]'s stage
     *  rows carry backoff state (a contested/claim-lost candidate still
     *  COUNTS here, since it was present in the query result; it is simply
     *  reoffered by the very next call to the same query). This is exactly
     *  the signal [com.voxmachinaaudio.player.data.enrichment.scan.EnrichmentScanner]'s
     *  own `admissionWatermarkArmed` needs to disarm safely — see that
     *  field's own KDoc. Defaults to `0` so the one production
     *  call site that constructs [PassResult] directly without a real query
     *  ([EnrichmentFingerprintWorker.doWork]'s own `EnrichmentPassSingleFlight`
     *  contention fallback, immediately below) reads as "nothing observed,"
     *  never "confirmed empty." */
    data class PassResult(val processedCount: Int, val workRemaining: Boolean, val candidateCount: Int = 0)

    suspend fun run(
        fingerprintCandidateDao: FingerprintCandidateDao,
        pendingEnrichmentDao: PendingEnrichmentDao,
        loudnessDao: LoudnessMeasurementDao,
        broker: LoudnessDecodeBroker,
        decoderFactory: () -> LoudnessMeasurementDecoder,
        governorInputs: () -> ScanGovernor.ScanGovernorInputs,
        /**
         * Threaded into [EnrichmentFingerprintTapWiring.measureWithOptionalFingerprintTap]
         * as the tap-level admission backstop. [fingerprintCandidateDao]'s own
         * SQL `NOT EXISTS` clause already excludes these folders from THIS
         * batch's candidate set (an efficiency pre-filter) —
         * this is the SAME correctness check the QueueDomainScanner/
         * BackfillWorker path relies on exclusively, wired here too so there is
         * ONE authoritative enforcement point instead of two independently-
         * maintained ones that could silently diverge.
         */
        excludedFingerprintFolderDao: com.voxmachinaaudio.player.data.db.ExcludedFingerprintFolderDao? = null,
        enrichmentEnabledProvider: suspend () -> Boolean,
        /**
         * [processOneCandidate]'s own
         * loudness-bonus write must never fire while the listener's Loudness
         * Normalization acquisition toggle
         * ([com.voxmachinaaudio.player.persistence.LoudnessAcquisitionPreferenceStore.acquisitionEnabled])
         * is OFF. A required (non-defaulted) parameter, mirroring
         * [enrichmentEnabledProvider]'s own "no default that hides the seam"
         * shape — every real production caller
         * ([EnrichmentFingerprintWorker.doWork]) supplies
         * [com.voxmachinaaudio.player.persistence.LoudnessAcquisitionPreferenceStore.readAcquisitionEnabledOnce];
         * no test double is exempt from exercising the same consent seam the
         * production write path depends on. `false` here skips ONLY the
         * loudness-bonus write ([processOneCandidate]'s own KDoc) — the
         * fingerprint/enrichment work this pass exists for is completely
         * unaffected.
         */
        loudnessAcquisitionEnabledProvider: suspend () -> Boolean,
        batchLimit: Int = BATCH_LIMIT,
        nowMs: () -> Long = System::currentTimeMillis,
    ): PassResult {
        val candidates = fingerprintCandidateDao.fingerprintCandidates(limit = batchLimit)

        val batchStartMs = nowMs()
        var processedCount = 0
        var haltedEarly = false
        for (song in candidates) {
            val nowForBudget = nowMs()
            if (EnrichmentPassTiming.budgetExceeded(batchStartMs, nowForBudget)) {
                // Wall-clock time-box (see the class KDoc) — gates only the START of the
                // next candidate, never an in-progress
                // decode. Same uniform-ABANDON posture as the governor Halt
                // below: the remaining candidates are left untouched for the
                // next tick.
                android.util.Log.i(
                    TAG,
                    "ENRICHMENT_FINGERPRINT batch wall-clock budget exceeded (${nowForBudget - batchStartMs}ms >= " +
                        "${BATCH_WALL_CLOCK_BUDGET_MS}ms); abandoning at slice boundary",
                )
                haltedEarly = true
                break
            }

            val verdict = ScanGovernor.decide(ScanWorkClass.ENRICHMENT_FINGERPRINT, governorInputs())
            if (verdict is ScanGovernor.Verdict.Halt) {
                // Uniform ABANDON (ScanGovernor class KDoc) — the REMAINING
                // candidates in this batch (nothing claimed yet) are simply
                // left for the next tick; there is no cursor to
                // resume from, so the next tick's own fresh
                // fingerprintCandidates() query re-derives an equivalent
                // (monotonically shrinking, as rows get queued) work list.
                android.util.Log.i(
                    TAG,
                    "Governor halted ENRICHMENT_FINGERPRINT (${verdict.reason}); abandoning at slice boundary",
                )
                haltedEarly = true
                break
            }

            if (processOneCandidate(
                    song, loudnessDao, broker, decoderFactory, pendingEnrichmentDao,
                    enrichmentEnabledProvider, loudnessAcquisitionEnabledProvider,
                    excludedFingerprintFolderDao,
                )
            ) {
                processedCount++
            }
        }

        android.util.Log.i(
            TAG,
            "ENRICHMENT_FINGERPRINT pass complete, processed=$processedCount of ${candidates.size} candidates " +
                "(haltedEarly=$haltedEarly)",
        )

        // Heuristic work-remaining signal (class KDoc): a batch that returned
        // fewer than the LIMIT is provably exhausted (fingerprintCandidates()
        // has nothing more to offer right now); a full batch, or an
        // early-halted one, may still have work behind it.
        val workRemaining = haltedEarly || candidates.size >= batchLimit
        return PassResult(processedCount, workRemaining, candidateCount = candidates.size)
    }

    /**
     * Claim → decode-with-tap (reuses [EnrichmentFingerprintTapWiring], the
     * SAME primitive [QueueDomainScanner]/[BackfillPass] ride — no second
     * decode stack) → loudness-bonus-iff-absent. Fault-isolated: a genuine
     * decode failure is caught, logged, and this candidate is simply skipped
     * (the tap wiring itself already records FINGERPRINT->FAILED for the
     * admitted case before re-throwing — see
     * [EnrichmentFingerprintTapWiring]'s own "Fault isolation" KDoc section) —
     * never crashes the worker, never stops the batch.
     *
     * **Loudness handling — store iff absent AND consented, NEVER overwrite,
     * NEVER without consent.**
     * [LoudnessMeasurementDecoder.measure] always returns a
     * whole-file [LoudnessMeasurementDecoder.Result] as a side effect of the
     * SAME decode the fingerprint tap rides — a free bonus for a song that
     * has never been loudness-measured. For an already-measured song, the
     * fingerprint side effect is kept (via the tap wiring's own recorder) and
     * the loudness [LoudnessMeasurementDecoder.Result] is simply discarded —
     * this function never calls [LoudnessMeasurementDao.upsert] when
     * [LoudnessMeasurementDao.findBySongId] already returns non-null. **The
     * idempotence check ALONE is not consent** — it says nothing about
     * whether the listener ever opted into loudness acquisition at all. This
     * function additionally requires [loudnessAcquisitionEnabledProvider] to
     * return `true` before writing the bonus; with it `false`, this candidate
     * is STILL fully fingerprinted (the enrichment path never reads this
     * provider) but the free loudness measurement the decode incidentally
     * produced is discarded unwritten, exactly as if the decode had never
     * produced a [LoudnessMeasurementDecoder.Result] at all.
     *
     * **Single-flight claim.**
     * Respects the LoudnessDecodeBroker claim exactly as BackfillWorker does, so this never races the
     * loudness scan on the same song. Mirrors
     * [com.voxmachinaaudio.player.data.loudness.scan.BackfillPass]'s own
     * `measureOneBackfillTrack` claim/release shape exactly — a claim loss
     * (QUEUE_SCAN or BACKFILL is already decoding this exact song) is
     * contention, not failure: this candidate is silently skipped and picked
     * up again on a LATER tick once the fingerprint row still shows absent.
     * This claim guards ONLY concurrent DECODE access to the same file (the
     * broker's own single-flight contract) — it says nothing about the
     * `pending_enrichment` row's STAGE, which is the separate freshness
     * re-check immediately below.
     *
     * **Fresh pre-decode re-check of the selection axis (stale-batch
     * stage-regression race).** [EnrichmentFingerprintPass.run]
     * selects its whole batch via [FingerprintCandidateDao.fingerprintCandidates]
     * (songs with NO `pending_enrichment` row) up front, then processes it
     * serially across the per-song decode window (a few seconds each). Another actor (the
     * loudness-scan ride-along, or an [EnrichmentFetchWorker] pass) can
     * create AND ADVANCE a candidate's row (e.g. to
     * [EnrichmentStage.RELEASE]) during that window. If this pass then still
     * decodes that now-stale candidate, [PendingEnrichmentDao.recordFingerprintAndAdvance]'s
     * unconditional `UPDATE ... WHERE songId=:songId` would silently RESET
     * the row back to [EnrichmentStage.MBID] with `attemptCount=0`, and a
     * later fetch pass would re-spend a rate-limited AcoustID lookup on an
     * already-progressed song. Immediately after acquiring the broker claim
     * — BEFORE decoding — [pendingEnrichmentDao] is re-read fresh via
     * [PendingEnrichmentDao.findBySongId]: any row at all means this song is
     * by definition no longer a fingerprint candidate (mirrors
     * [com.voxmachinaaudio.player.data.loudness.scan.BackfillPass]'s own
     * cache-first pattern on ITS axis, `BackfillWorker.kt`'s
     * `if (loudnessDao.findBySongId(songId) != null) return false`), so the
     * candidate is skipped — no decode, no write — and the broker claim is
     * released via the same `finally` every other exit path uses (see
     * below). A song with NO row is untouched by this check and proceeds to
     * decode.
     *
     * **No anchor revalidation (deliberate simplification, unlike
     * [BackfillPass]'s own commit-time re-read).** [BackfillPass]'s
     * `anchorStillMatches` check guards against the song's tag fields
     * changing between decode-start and commit — a real but narrow race. This
     * pass omits it — a stale loudness-bonus write in that narrow window
     * is a plausible-but-wrong measurement for a file edited mid-decode, the
     * same residual risk category [BackfillPass]'s own guard exists to close,
     * just not closed here.
     *
     * @return true if a fingerprint tap was admitted AND the underlying
     *   decode completed (whether or not the loudness bonus was actually
     *   stored — the fingerprint side effect is this pass's own success
     *   signal, matching [processedCount]'s own "fingerprinted-or-completed"
     *   framing).
     */
    private suspend fun processOneCandidate(
        song: SongEntity,
        loudnessDao: LoudnessMeasurementDao,
        broker: LoudnessDecodeBroker,
        decoderFactory: () -> LoudnessMeasurementDecoder,
        pendingEnrichmentDao: PendingEnrichmentDao,
        enrichmentEnabledProvider: suspend () -> Boolean,
        loudnessAcquisitionEnabledProvider: suspend () -> Boolean,
        excludedFingerprintFolderDao: com.voxmachinaaudio.player.data.db.ExcludedFingerprintFolderDao? = null,
    ): Boolean {
        val songId = song.id
        if (!broker.tryClaimForScan(songId)) {
            // Contention, not failure — QUEUE_SCAN/BACKFILL/another
            // fingerprint tick already holds this song's single-flight claim.
            // Left unclaimed for a later tick, mirroring BackfillPass's own
            // `!broker.tryClaimForScan(songId) -> return false` posture.
            return false
        }
        try {
            if (pendingEnrichmentDao.findBySongId(songId) != null) {
                // Stale-batch stage-regression race (see the KDoc
                // above) — another actor created/advanced this song's row
                // while it sat in this batch. Skip: no decode, no write, the
                // row's stage is left exactly as that other actor left it.
                return false
            }

            val decoder = decoderFactory()
            val result = try {
                EnrichmentFingerprintTapWiring.measureWithOptionalFingerprintTap(
                    decoder = decoder,
                    songId = songId,
                    uriString = song.uri,
                    displayName = song.title,
                    requestMimeType = song.mimeType,
                    producerPriority = android.os.Process.THREAD_PRIORITY_BACKGROUND,
                    requestCompressionType = song.compressionType,
                    durationMs = song.durationMs,
                    pendingEnrichmentDao = pendingEnrichmentDao,
                    enrichmentEnabledProvider = enrichmentEnabledProvider,
                    canonicalLocation = song.canonicalLocation,
                    excludedFingerprintFolderDao = excludedFingerprintFolderDao,
                )
            } catch (e: CancellationException) {
                // Structured-concurrency rule: always rethrow cancellation.
                // A normal
                // system-stop mid-decode must propagate as cancellation, not
                // be misread as a genuine decode failure and logged at `E`
                // ("decode threw ... Job was cancelled"). Never crashes the
                // worker either way — WorkManager itself observes the
                // cancellation and simply stops re-driving `doWork`.
                throw e
            } catch (e: Exception) {
                // Genuine decode failure — the tap wiring already recorded
                // FINGERPRINT->FAILED for the admitted case before
                // re-throwing (EnrichmentFingerprintTapWiring KDoc, "Fault
                // isolation" second bullet). Log and skip; never crash the
                // worker, never stop the batch.
                VoxLog.e(TAG, "ENRICHMENT_FINGERPRINT decode threw for songId=$songId: ${e.message}", e)
                null
            }

            if (result == null) return false

            // Loudness bonus — store ONLY if this song has no measurement yet
            // (never overwrite; a stale sample-peak row is
            // left standing for the backfill's stale lane — this worker never
            // re-measures it) AND the listener has
            // consented to loudness acquisition (idempotence is NOT consent — see this method's own
            // KDoc, "Loudness handling" section). A defensive DB-write
            // failure here must not turn an otherwise-successful fingerprint
            // into a false failure for the caller.
            try {
                if (loudnessAcquisitionEnabledProvider() && loudnessDao.findBySongId(songId) == null) {
                    // The one row-builder: the stamp is floored at the newest cutoff.
                    loudnessDao.upsert(
                        measurementRowFor(
                            song = song,
                            integratedLufs = result.integratedLufs,
                            truePeakDbtp = result.truePeakDbtp,
                            provenance = LoudnessProvenance.SCANNED,
                            lowBand = result.lowBand,
                        ),
                    )
                }
            } catch (e: CancellationException) {
                // Structured-concurrency rule: always rethrow cancellation
                // (mirrors the decode
                // catch above): stops a normal system-stop from being logged
                // as a misleading "Loudness-bonus upsert failed ... Job was
                // cancelled" `E` line.
                throw e
            } catch (e: Exception) {
                VoxLog.e(
                    TAG,
                    "Loudness-bonus upsert failed for songId=$songId (fingerprint outcome unaffected — " +
                        "already recorded by the tap wiring above): ${e.message}",
                    e,
                )
            }

            return true
        } finally {
            broker.releaseScanClaim(songId)
        }
    }
}
