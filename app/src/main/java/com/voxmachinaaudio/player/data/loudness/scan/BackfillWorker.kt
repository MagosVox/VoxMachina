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

package com.voxmachinaaudio.player.data.loudness.scan

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import com.voxmachinaaudio.player.VoxLog
import com.voxmachinaaudio.player.data.db.AppDatabase
import com.voxmachinaaudio.player.data.db.BackfillCandidateRow
import com.voxmachinaaudio.player.data.db.SongDao
import com.voxmachinaaudio.player.data.db.SongEntity
import com.voxmachinaaudio.player.data.enrichment.EnrichmentPassTiming
import com.voxmachinaaudio.player.data.loudness.LoudnessMeasurementDao
import com.voxmachinaaudio.player.data.loudness.MeasureEndReason
import com.voxmachinaaudio.player.data.loudness.LoudnessMeasurementDecoder
import com.voxmachinaaudio.player.data.loudness.LoudnessMeasurementEntity
import com.voxmachinaaudio.player.data.loudness.LoudnessProvenance
import com.voxmachinaaudio.player.data.loudness.LoudnessScanFailureDao
import com.voxmachinaaudio.player.data.loudness.TempoDecodeTap
import com.voxmachinaaudio.player.data.loudness.measurementRowFor
import com.voxmachinaaudio.player.data.saf.NullStorageVolumeProvider
import com.voxmachinaaudio.player.data.saf.StorageVolumeProvider
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * BACKFILL [CoroutineWorker].
 *
 * **Shape mirrors [com.voxmachinaaudio.player.data.rediscovery.schedule.workmanager.RediscoveryDailyPrecomputeWorker]**
 * — a `CoroutineWorker` that pulls
 * its dependencies from [AppDatabase.getInstance] inside [doWork], same
 * service-locator-DI shape, no Hilt/Dagger graph in this codebase for this
 * layer.
 *
 * **[doWork] reads its inputs and delegates the whole pass to [BackfillPass.run]
 * it then decides retry, re-chain or success from what the pass reports.**
 * Building every dependency INSIDE `doWork` itself AND putting the
 * pass logic on THIS class as instance methods would leave no seam
 * a composition test could drive without a real [androidx.work.WorkManager]
 * `(Context, WorkerParameters)` construction, which this codebase has no
 * Mockito/MockK/`work-testing` dependency to synthesize (house precedent:
 * [com.voxmachinaaudio.player.data.rediscovery.schedule.workmanager.RediscoveryDailyPrecomputeWorkerTest]'s
 * own documented "WorkManager's CoroutineWorker base class and Android
 * context are not available in unit-test scope" constraint). [BackfillPass]
 * is a plain top-level `object` — its `run` entry point needs NOTHING from
 * [CoroutineWorker] at all, so `BackfillWorkerCompositionTest` calls it
 * directly with a real in-memory Room database, a real
 * [LoudnessDecodeBroker], and a fake [LoudnessMeasurementDecoder] factory
 * (the SAME "override measure+cancel together" seam
 * [QueueDomainScannerCompositionTest] uses), with ZERO
 * [CoroutineWorker] machinery in the picture — the same approach as
 * [QueueDomainScannerCompositionTest], exercising the REAL
 * assembled chain through a constructor-injected entry point, at
 * the granularity BACKFILL's own dependency graph allows.
 *
 * **Governed admission.** Every slice re-checks
 * [ScanGovernor.decide] for [ScanWorkClass.BACKFILL] before claiming another
 * track — losing admission (thermal ceiling, battery drop, charger unplug,
 * an assay starting) ABANDONS the current slice boundary (never mid-decode
 * — a claimed-but-not-yet-started track is simply left unclaimed for the
 * next pass) and the worker returns [androidx.work.ListenableWorker.Result.success],
 * so a governor-driven early exit is not a failure. One case returns
 * [androidx.work.ListenableWorker.Result.retry] instead: every worker halted on the thermal ceiling or an assay in flight,
 * no work was done and work remains ([BackfillRetryDecision]); WorkManager then
 * runs the same request again at its own default backoff. Every other halt
 * returns success, and the NEXT run re-derives its work list from scratch
 * (no cursor to resume from, none needed).
 *
 * **The pass bounds itself.** Android
 * tallies a regular job whose run time reaches ten minutes however it ends, so a
 * pass stops claiming new tracks five minutes after [doWork] is entered
 * ([BackfillReChainDecision.PASS_BOUND_MS]), lets the tracks in decode finish and
 * returns. The bound never cancels a decode. If work remains and a worker ended on the bound, [doWork] re-chains: with
 * no gap when the pass made progress and no worker halted on the governor, after 60 s
 * otherwise. A pass in which no worker ended on the bound re-chains only with
 * progress, after 60 s.
 *
 * **A cancelled pass stops decoding.** The pass's workers run on [kotlinx.coroutines.Dispatchers.IO].
 * When the worker's coroutine is cancelled (a system stop, a replace, a cancel by name) each
 * track in decode is told to stop through [LoudnessMeasurementDecoder.cancel], by the bridge at the
 * shared measure seam ([com.voxmachinaaudio.player.data.enrichment.EnrichmentFingerprintTapWiring.measureWithOptionalFingerprintTap],
 * `cancelDecoderOnCancellation`), and returns at its next slice. Nothing is committed and nothing is
 * charged for such a track; its claim and attempt marker are released. A read stuck in native code is
 * not interrupted. Only coroutine cancellation does this: the time bound, a governor halt and list
 * exhaustion never cancel a decode.
 *
 * **A High-Speed pass holds the processor while it measures.** At each track claim, after the governor
 * and bound checks, a pass that read High-Speed on takes or renews a partial wake lock
 * ([MeasurementCpuHold]) when the battery is at or above [ScanGovernor.LOW_BATTERY_FLOOR_PERCENT], and
 * releases it when below, charging or not ([MeasurementCpuHoldPolicy.mayHold]). [BackfillPass.run]
 * releases it on every exit. A Normal pass, a disabled pass and a pass that halts at its first governor
 * check take none.
 *
 * **Background-cpuset placement.** BACKFILL
 * decode producers run at [android.os.Process.THREAD_PRIORITY_BACKGROUND]
 * (+10, the little-core/background cpuset), passed as
 * [LoudnessMeasurementDecoder.measure]'s `producerPriority` at every call
 * site in [BackfillPass]. **Contrast with QUEUE_SCAN's +5**
 * ([QueueDomainScanner.SCAN_THREAD_NICE], foreground cpuset): QUEUE_SCAN
 * carries a soft deadline ("N+1 before the playhead" — a
 * scanner worker racing to measure the NEXT track before the listener
 * reaches it benefits from foreground-cpuset scheduling latitude).
 * BACKFILL has **no deadline whatsoever** — its convergence
 * target is "≤3 idle-charging NIGHTS," a multi-hour budget by
 * design, so there is no reason to ever contend for a performance core.
 * Background cpuset gives 2-4x perf/W on the little cluster and **structurally cannot contend with audio** — the background
 * cpuset is a distinct cgroup from the audio thread's foreground/RT
 * scheduling class, a stronger isolation guarantee than nice-value ordering
 * alone provides (contrast [QueueDomainScanner]'s own +5, which relies on
 * CFS weight ordering within the SAME foreground cpuset the audio producer
 * also occupies — see that class's `SCAN_THREAD_NICE` KDoc). This is why
 * BACKFILL is placed on background cpuset rather than merely "an even higher
 * nice value than QUEUE_SCAN" — the two work classes are isolated by
 * DIFFERENT mechanisms (cpuset vs. nice-within-cpuset), each the right tool
 * for its own deadline shape.
 *
 * **Scheduling path.** [BackfillWorkerInitializer]
 * is the sole scheduling entry point (this class is never constructed
 * directly — WorkManager instantiates it from the `WorkRequest`
 * [BackfillWorkerInitializer.scheduleBackfill] enqueues), and that entry
 * point is reached from production: [LoudnessAcquisitionController.start]
 * calls [BackfillWorkerInitializer.scheduleBackfill] (and
 * [LoudnessAcquisitionController.stop] calls
 * [BackfillWorkerInitializer.cancelBackfill]), and that controller's own
 * `start`/`stop` are invoked from [com.voxmachinaaudio.player.ui.viewmodel.PlaybackViewModel.bindService]'s
 * consent-gated `acquisitionEnabled` collector — a live listener
 * toggle, not a dormant construction.
 */
class BackfillWorker(
    appContext: Context,
    params: WorkerParameters,
) : CoroutineWorker(appContext, params) {

    /**
     * Control flow: run the pass, then either retry
     * ([BackfillRetryDecision.shouldRetry]: a heat or examination halt before any
     * work, with work remaining), or re-chain
     * ([BackfillReChainDecision.shouldReChainAfterPass]: work remains and progress was
     * made or the pass ended on its time bound), or return success. Retry needs
     * every worker halted and re-chain needs progress or a bound end, which needs
     * a worker that did not halt, so the two are exclusive. The re-chain's gap depends on how the pass
     * ended ([BackfillReChainDecision.reChainDelaySeconds]): none after the pass's
     * own time bound with progress and no halted worker, 60 s otherwise. The job's clock starts on entry, so the
     * preamble and the work-list assembly are inside the bound.
     */
    override suspend fun doWork(): Result {
        val jobStartMs = android.os.SystemClock.elapsedRealtime()
        // The slot this request runs under (null: the periodic anchor or a bare kick), read once.
        val currentSlot = inputData.getString(BackfillWorkerInitializer.KEY_CONTINUATION_SLOT)
        android.util.Log.i("BackfillWorker", "Backfill pass starting (run attempt $runAttemptCount, slot ${currentSlot ?: "none"})")
        val db = AppDatabase.getInstance(applicationContext)
        val governorShell = AndroidScanGovernorInputs(applicationContext)

        // Full-speed — a fresh one-shot preference read at pass-start
        // (mirrors workerCount's own "no deadline, so a decision made once
        // at pass-start costs nothing" rationale, BackfillPass.run KDoc). A
        // toggle flip mid-pass is picked up on the NEXT scheduled pass, not
        // this one — an acceptable latency given BACKFILL's own multi-hour
        // convergence budget. Uses the direct one-shot reader
        // (see that function's KDoc for why the StateFlow-wrapped instance
        // property is the wrong tool here — no live collecting scope exists
        // in this one-shot `doWork` context).
        val fullSpeed = com.voxmachinaaudio.player.persistence.LoudnessAcquisitionPreferenceStore
            .readFullSpeedEnabledOnce(applicationContext)

        // Authoritative disable — a fresh one-shot read of the LIVE enable
        // state at pass-start, mirroring fullSpeed's own read immediately
        // above. This makes disable authoritative regardless of WorkManager
        // cancel timing: a continuation that starts after the listener
        // disabled (racing cancelBackfill's rotating-slot continuation cancel)
        // now bails at BackfillPass.run's own top rather than running a full
        // post-disable pass.
        val acquisitionEnabled = com.voxmachinaaudio.player.persistence.LoudnessAcquisitionPreferenceStore
            .readAcquisitionEnabledOnce(applicationContext)

        // Real ordering inputs, resolved ONCE per pass, not per-candidate: the
        // ordering window only matters ~72h, so the cascade is simple
        // (BackfillOrderingCascade class KDoc).
        val playedNeighborhood = BackfillOrderingInputAssembler.assemblePlayedNeighborhood(
            songDao = db.songDao(),
            sanctumEventDao = db.sanctumEventDao(),
        )
        val sanctumHotSet = BackfillOrderingInputAssembler.assembleSanctumHotSet(
            sanctumEventDao = db.sanctumEventDao(),
        )

        // Whether this pass measures tempo and walks the tempo lane: one read at pass-start, as fullSpeed.
        val tempoWanted = com.voxmachinaaudio.player.data.loudness.isTempoMeasurementWanted(applicationContext)

        var workRemaining = false
        var madeProgress = false
        var workerEnds: List<BackfillWorkerEnd> = emptyList()
        var passWorked = 0
        val result = BackfillPass.run(
            songDao = db.songDao(),
            loudnessDao = db.loudnessMeasurementDao(),
            failureDao = db.loudnessScanFailureDao(),
            broker = LoudnessDecodeBroker.shared,
            decoderFactory = { LoudnessMeasurementDecoder(applicationContext) },
            playedNeighborhood = playedNeighborhood,
            sanctumHotSet = sanctumHotSet,
            fullSpeed = fullSpeed,
            acquisitionEnabled = acquisitionEnabled,
            // sessionActive is a REAL producer read
            // (EngineSessionLivenessWitness — see that class's KDoc for the
            // single-derivation-point argument). isInteractive feeds the governor's
            // worker widening (ScanGovernor.ScanGovernorInputs.isInteractive).
            governorInputs = {
                governorShell.snapshot(
                    sessionActive = EngineSessionLivenessWitness.current,
                    assayInFlight = LoudnessDecodeBroker.shared.assayInFlight,
                )
            },
            // WorkManager envelope re-shape (see BackfillReChainDecision's own KDoc
            // for the defect this handles: a 12h period with no re-enqueue chain gets ~10min
            // of execution per window, an order of magnitude off the convergence
            // target). madeProgress
            // is the wake-storm guard's own input (BackfillReChainDecision's
            // KDoc: distinguishes "some progress, window closed mid-pass"
            // from "zero progress, halted at the very first check").
            // The re-chain decision's progress is the pass's WORK (a committed measure, a charged failure or
            // stall, or a candidate deferred only by its retry backoff), reported by onPassProgress. The processed
            // count stays the coverage figure; a pass that only charged or deferred still keeps the chain alive, so
            // a bad track parks within minutes instead of waiting out the 12 h window.
            onPassProgress = { worked -> passWorked = worked },
            onPassEnds = { ends -> workerEnds = ends },
            onPassComplete = { remaining, processed ->
                workRemaining = remaining
                madeProgress = BackfillReChainDecision.madeProgress(processed, passWorked)
            },
            // The real wiring site: the fingerprint tap rides this
            // pass's own decoder.measure(...) call whenever the local fingerprint-decode
            // toggle admits it. Dormant in the field while
            // enrichmentEnabled's default is off.
            pendingEnrichmentDao = db.pendingEnrichmentDao(),
            enrichmentEnabledProvider = {
                com.voxmachinaaudio.player.persistence.EnrichmentPreferenceStore
                    .readEnrichmentEnabledOnce(applicationContext)
            },
            // BACKFILL is Path B's other call site; wiring the live DAO here
            // closes it at the shared tap-level admission gate.
            excludedFingerprintFolderDao = db.excludedFingerprintFolderDao(),
            // An absent volume never charges; an attempt is marked before it
            // decodes, so a file that ends the process is counted at the next start.
            volumeProvider = com.voxmachinaaudio.player.data.saf.AndroidStorageVolumeProvider(applicationContext),
            attemptMarkers = SharedPrefsScanAttemptMarkers.of(applicationContext),
            jobStartMs = jobStartMs,
            cpuHold = AndroidMeasurementCpuHold(applicationContext),
            tempoWanted = tempoWanted,
        )

        // Both decisions read how the workers ended, fixed here once the pass has returned.
        val retryableHalt = BackfillRetryDecision.isRetryableHalt(workerEnds)
        val endedOnBound = BackfillReChainDecision.endedOnBound(workerEnds, workRemaining)
        val anyHalted = workerEnds.any { it is BackfillWorkerEnd.Halted }

        // A pass whose workers all ended on a heat or
        // examination halt, with no work done and work remaining, is run again by
        // WorkManager itself (same request, its default backoff). The attempt count
        // is logged for the device look and read by no decision.
        // Re-chain below needs progress or a bound end (a worker that did not halt); this
        // needs every worker halted and no progress, so the two never both fire.
        if (BackfillRetryDecision.shouldRetry(retryableHalt, workRemaining, madeProgress)) {
            android.util.Log.i("BackfillWorker", "Heat or examination halt before any work; retrying (run attempt $runAttemptCount)")
            return Result.retry()
        }

        // Self-rechain: enqueue a continuation for THIS SAME scheduled window
        // while work remains and either progress was actually made this pass (the
        // wake-storm guard) or the pass ended on its time bound (the rule is
        // BackfillReChainDecision.shouldReChainAfterPass), and no
        // authoritative WorkManager decision (a REPLACE/cancel) is already pending for this unique work
        // name — mirrors RediscoveryChunkBoundaryWorker's own isStopped
        // self-chain guard exactly (that class's KDoc: "another scheduling
        // decision exists; our... REPLACE would overwrite it"). The ORIGINAL
        // periodic request ([BackfillWorkerInitializer.WORK_NAME]) is never
        // touched here — this enqueues a SEPARATE one-time unique work name,
        // ROTATING between [BackfillWorkerInitializer.CONTINUATION_WORK_NAME_A]/
        // [BackfillWorkerInitializer.CONTINUATION_WORK_NAME_B] so a
        // continuation NEVER REPLACEs the slot it is itself running under (the below
        // slot read + [BackfillWorkerInitializer.scheduleContinuation]'s own
        // `currentSlot` KDoc), so the periodic anchor keeps firing at its own
        // 12h cadence regardless of how many continuations a given night's
        // window produces. The continuation carries the SAME politeness
        // constraint set (charging + idle, or the relaxed full-speed set)
        // this pass itself ran under — fullSpeed is the SAME one-shot
        // pass-start read `run` above already consumed (BackfillPass.run's
        // own KDoc: "a decision made once at pass-start... costs nothing").
        if (BackfillReChainDecision.shouldReChainAfterPass(workRemaining, madeProgress, endedOnBound, isStopped)) {
            // This worker's OWN inputData is the only way to learn which rotating
            // slot (if any) it is currently running under
            // (BackfillWorkerInitializer.CONTINUATION_WORK_NAME_A's own KDoc,
            // "The cure" section); a hop with no slot recorded (running under
            // WORK_NAME, the periodic anchor) reads null here, which
            // scheduleContinuation resolves to always target SLOT_A.
            val gapSeconds = BackfillReChainDecision.reChainDelaySeconds(endedOnBound, madeProgress, anyHalted)
            android.util.Log.i(
                "BackfillWorker",
                "Backfill successor enqueued, gap ${gapSeconds}s (endedOnBound=$endedOnBound, madeProgress=$madeProgress, anyHalted=$anyHalted)",
            )
            BackfillWorkerInitializer.scheduleContinuation(
                applicationContext,
                fullSpeed = fullSpeed,
                currentSlot = currentSlot,
                delaySeconds = gapSeconds,
            )
        }

        return result
    }
}

/**
 * How one [BackfillPass] worker ended: on a
 * governor halt (with its reason), on the pass's time bound, because the work list
 * was exhausted, or because the store is dead.
 */
internal sealed interface BackfillWorkerEnd {
    data class Halted(val reason: ScanGovernor.HaltReason) : BackfillWorkerEnd
    data object Bound : BackfillWorkerEnd
    data object Exhausted : BackfillWorkerEnd
    data object StoreDead : BackfillWorkerEnd
}

/**
 * The REAL, testable BACKFILL pass — a plain top-level `object` so [run] needs NOTHING from
 * [androidx.work.CoroutineWorker]; every dependency is a call parameter. See
 * [BackfillWorker] class KDoc for the full rationale.
 *
 * **Cache-first → claim → measure → commit-time revalidation → upsert(SCANNED)
 * — reused, not re-derived ([QueueDomainScanner.measureOne]
 * shape).** [measureOneBackfillTrack] mirrors that method's exact sequence:
 * [LoudnessMeasurementDao.findBySongId] cache-first skip,
 * [LoudnessDecodeBroker.tryClaimForScan] single-flight claim (via
 * [LoudnessDecodeBroker.shared], THE SAME broker instance a queue-scanner
 * assembly must also inject — see that companion property's KDoc for why
 * this is load-bearing, not a convenience), a commit-time re-read +
 * anchor-field comparison before the upsert, and provenance stamped
 * [LoudnessProvenance.SCANNED] — the store does not distinguish which
 * speculative work class measured a track.
 *
 * **Retry-parking on failure — shared with
 * [QueueDomainScanner.measureOne].** Both arms charge a failed or stalled
 * measure through [LoudnessFailureLedger.recordFailure] and honour the same
 * backoff through [LoudnessFailureLedger.isRetryEligible]. The remaining
 * difference: the queue arm rethrows a thrown CancellationException from its own scope, while
 * BACKFILL's coroutine cancellation reaches the seam's bridge instead. Both arms charge nothing for a
 * decode that ended CANCELLED, and BACKFILL charges every other null result, except one that ended REJECTED
 * (the bounded-call pool was full and nothing was tried: no verdict on the track) or one whose track's volume is absent
 * ([LoudnessVolumeGuard]: unplugged storage says nothing about the file, so it charges nothing in either arm).
 * Governor-abandonment and
 * single-flight-claim-loss are contention/politeness outcomes, not evidence
 * the FILE is unreadable, and charge nothing in either arm — see
 * [measureOneBackfillTrack] for exactly which outcomes increment the retry
 * ledger.
 *
 * **DSD candidates are INCLUDED.** Both DSD
 * cohorts (MIME-keyed and WavPack-DSD compressionType-keyed) are not
 * excluded here: [run] does not filter DSD candidates out of the
 * ordering cascade's input — [BackfillOrderingCascade] orders them into its
 * own [BackfillOrderingCascade.Tier.DSD_LAST] tier instead. Once ordered, a
 * DSD candidate is measured under the
 * same rules as every other track.
 *
 * **Multi-worker.** [run]
 * launches [workerCount] parallel claim-and-measure coroutines sharing one
 * [BackfillWorkListCursor] over the ordered work list — mirrors
 * [QueueDomainScanner.WorkListCursor]'s work-stealing shape (a shared atomic
 * index, no double-serve) at BACKFILL's coarser grain: no re-anchor/
 * generation concept exists here (the ordered list is computed once per
 * pass, not continuously re-derived from a live queue), so the cursor is a
 * plain shared index, simpler than the scanner's generation-guarded variant.
 */
internal object BackfillPass {
    private const val TAG = "BackfillPass"

    /** Consecutive per-track store throws (no successful track between) after which a worker concludes the store is dead and ends. */
    private const val MAX_CONSECUTIVE_STORE_THROWS = 5

    /**
     * Derives the work list, applies the ordering cascade (DSD candidates —
     * both cohorts — ordered into [BackfillOrderingCascade.Tier.DSD_LAST],
     * never filtered out), re-checks governor admission at each
     * slice boundary across [workerCount] parallel workers sharing one
     * cursor, and returns
     * [androidx.work.ListenableWorker.Result.success] whether it completed
     * the full list, abandoned early on a governor halt, or ended on its time
     * bound ([boundMs] after [jobStartMs]).
     * The pass itself never asks for a retry: it reports how its workers ended
     * through [onPassEnds], and [BackfillWorker.doWork] decides
     * ([BackfillRetryDecision], [BackfillReChainDecision]).
     *
     * @param playedNeighborhood Tier-1 ordering input — defaults to
     *   [BackfillOrderingCascade.PlayedNeighborhoodInputs]'s own empty
     *   default, the SAME lawful degenerate case the cascade's own KDoc
     *   documents ("every candidate falls through to CHEAPEST_FIRST"), so
     *   test callers that do not care about ordering may omit it
     *   source-compatibly. Production ([BackfillWorker.doWork]) always
     *   supplies [BackfillOrderingInputAssembler.assemblePlayedNeighborhood]'s
     *   real result.
     * @param sanctumHotSet Tier-2 ordering input, same live-wiring and
     *   same empty-default degenerate-case shape as [playedNeighborhood].
     * @param workerCount Worker-ceiling supplier — defaults to
     *   [ScanGovernor.backfillWorkerCountFromState] against one fresh
     *   [governorInputs] read and this call's own [fullSpeed], resolved once
     *   at pass-start (BACKFILL has no deadline, so a worker-count decision
     *   made once at pass-start, rather than re-evaluated per-slice, costs
     *   nothing — the SLICE-level governor recheck inside the worker loop is
     *   what actually reacts to a mid-pass thermal/charging change, per the
     *   ABANDON contract; the thermally-adaptive PER-SLICE ramp remains
     *   PARKED — not built here).
     *   [ScanGovernor.backfillWorkerCountFromState] routes through
     *   [ScanGovernor.decide] rather than the bare
     *   [ScanGovernor.backfillWorkerCeiling] table, so this default honors
     *   BOTH ceiling-modulating arms [ScanGovernor.decide] can select: the
     *   go-wide widen (safe-state BACKFILL) and
     *   the existing session-demotion shed — mirrors the shipping
     *   QUEUE_SCAN idiom at [LoudnessAcquisitionController]'s own
     *   `workerCount` supplier. Falls back to `1` if [ScanGovernor.decide]
     *   returns [ScanGovernor.Verdict.Halt] at pass-start — a doomed pass
     *   then spins exactly one worker that abandons at its first slice
     *   check, same as any other halt-at-start case.
     * @param fullSpeed Full-speed toggle — threaded
     *   into every [ScanGovernor.decide] call this pass makes; it governs DSD
     *   and PCM candidates alike. Default `false` — source-compatible with
     *   every existing test caller.
     * @param nowMs The monotonic clock the time bound is measured on. Defaults to elapsed real time, the clock
     *   Android's job limits use; a test supplies its own.
     * @param jobStartMs The clock reading at the start of the job, taken by
     *   [BackfillWorker.doWork] on entry so the preamble and the work-list assembly
     *   are inside the bound. Defaults to the reading at the call.
     * @param boundMs How long after [jobStartMs] workers stop claiming new tracks
     *   ([BackfillReChainDecision.PASS_BOUND_MS]). A track in decode is never
     *   cancelled by the bound.
     * @param cpuHold The processor hold of a High-Speed pass (class KDoc of [BackfillWorker]); the default
     *   holds nothing. Released in a `finally` on every exit of the worker stretch.
     */
    suspend fun run(
        songDao: SongDao,
        loudnessDao: LoudnessMeasurementDao,
        failureDao: LoudnessScanFailureDao,
        broker: LoudnessDecodeBroker,
        decoderFactory: () -> LoudnessMeasurementDecoder,
        governorInputs: () -> ScanGovernor.ScanGovernorInputs,
        playedNeighborhood: BackfillOrderingCascade.PlayedNeighborhoodInputs = BackfillOrderingCascade.PlayedNeighborhoodInputs(),
        sanctumHotSet: BackfillOrderingCascade.SanctumHotSetInputs = BackfillOrderingCascade.SanctumHotSetInputs(),
        fullSpeed: Boolean = false,
        /**
         * Authoritative disable. Without this parameter, [run] would not re-read the
         * listener's live enable state at all — disable would rely ENTIRELY on
         * WorkManager cancelling the scheduled/continuation work. A narrow
         * race could leak a full post-disable pass: a continuation that
         * self-rechained right as the listener disabled (after
         * [BackfillWorkerInitializer.cancelBackfill] cancelled both
         * [BackfillWorkerInitializer.CONTINUATION_WORK_NAME_A] and
         * [BackfillWorkerInitializer.CONTINUATION_WORK_NAME_B] but before the
         * running pass observed [androidx.work.CoroutineWorker.isStopped])
         * would survive cancellation and run a WHOLE pass measuring more
         * tracks. Default `true` — source-compatible with every pre-existing
         * caller/test (this codebase's own suite included), matching every
         * other pass-start-resolved flag's default posture in this
         * signature. Production ([BackfillWorker.doWork]) always supplies a
         * fresh [com.voxmachinaaudio.player.persistence.LoudnessAcquisitionPreferenceStore.readAcquisitionEnabledOnce]
         * read, mirroring [fullSpeed]'s own one-shot pass-start read.
         */
        acquisitionEnabled: Boolean = true,
        workerCount: Int = ScanGovernor.backfillWorkerCountFromState(governorInputs(), fullSpeed),
        /**
         * Reports
         * whether unprocessed work remains AND how many tracks this pass
         * actually measured, once this pass's worker loops all return, so
         * [BackfillWorker.doWork] can decide whether to enqueue a
         * self-rechaining continuation within the SAME scheduled window
         * rather than forfeiting the remainder of a 12h period to a single
         * execution slice (the pass ends its own slice at its time bound).
         *
         * **The wake-storm guard's input is the pass's work count
         * ([onPassProgress]), not `processedCount`
         * ([BackfillReChainDecision.shouldReChainAfterPass]'s `madeProgress` parameter
         * — see that function's KDoc for the full defect this closes).** A
         * pass that halts at its VERY FIRST governor check (device off-charger
         * the entire window) reports `workRemaining=true` and no work;
         * re-chaining on `workRemaining` alone would produce an unconstrained
         * continuation every [BackfillReChainDecision.RECHAIN_DELAY_SECONDS]
         * forever, off-charger — the work count lets the caller distinguish
         * that from a pass that did SOME work before the window closed
         * (where re-chaining IS correct). `processedCount` (tracks newly
         * measured) is the coverage figure and is unchanged; the doWork
         * caller treats `processedCount > 0 || work > 0` as progress.
         *
         * Additive, default no-op — every pre-existing call site (all of this
         * suite's own tests) is source-compatible unchanged. Never invoked
         * mid-pass; exactly once, after every worker loop has returned.
         */
        onPassComplete: (workRemaining: Boolean, processedCount: Int) -> Unit = { _, _ -> },
        /**
         * The pass's WORK count, reported once
         * just before [onPassComplete]: committed measures, plus passes that
         * charged a failure or stall (the retry ledger), plus candidates deferred
         * ONLY because their retry backoff had not elapsed. A track is deferred
         * only until its backoff elapses (at most 120 s before the third strike),
         * then it is measured or charged and finally parked, so the extra
         * re-chains per bad track are bounded. Governor halts, claim loss and
         * parked rows (excluded by the work-list query) are never counted.
         * Default no-op, source-compatible.
         */
        onPassProgress: (workCount: Int) -> Unit = {},
        /**
         * How every worker ended, handed over once on every
         * return path, after [onPassProgress] and before [onPassComplete]. From it
         * [BackfillWorker.doWork] derives whether the pass ended on a halt that clears by
         * itself ([BackfillRetryDecision.isRetryableHalt]) and whether it ended on its
         * time bound ([BackfillReChainDecision.endedOnBound]: work remains and a
         * worker ended on the bound, a halted worker beside it notwithstanding). The disabled
         * early return hands over an empty list. Default no-op, source-compatible.
         */
        onPassEnds: (workerEnds: List<BackfillWorkerEnd>) -> Unit = {},
        /**
         * See [QueueDomainScanner]'s identical constructor parameter KDoc for
         * the full rationale (this is the SAME dormant-by-default,
         * wired-for-real-in-production shape, threaded here as a call
         * parameter rather than a constructor field because [BackfillPass]
         * is a plain stateless `object`, class KDoc). `null` (default) —
         * every pre-existing test call site is source-compatible, and
         * [measureOneBackfillTrack] never constructs a fingerprint tap.
         * [BackfillWorker.doWork] supplies the real
         * [com.voxmachinaaudio.player.data.db.AppDatabase.pendingEnrichmentDao].
         */
        pendingEnrichmentDao: com.voxmachinaaudio.player.data.enrichment.PendingEnrichmentDao? = null,
        /** Local fingerprint-decode toggle read — see [QueueDomainScanner]'s identical
         *  parameter KDoc. Defaults to `{ false }`. */
        enrichmentEnabledProvider: suspend () -> Boolean = { false },
        /**
         * See [QueueDomainScanner]'s identical constructor parameter KDoc for the
         * full rationale (this is Path B's OTHER call site: the SQL
         * folder-exclusion filter never reaches BACKFILL either). `null`
         * (default) — source-compatible with every pre-existing test call
         * site. [BackfillWorker.doWork] supplies the real
         * [com.voxmachinaaudio.player.data.db.AppDatabase.excludedFingerprintFolderDao].
         */
        excludedFingerprintFolderDao: com.voxmachinaaudio.player.data.db.ExcludedFingerprintFolderDao? = null,
        /**
         * The volume witness. A track whose volume is absent is skipped for
         * this pass, uncharged and counted as no work, and no charge site charges it ([LoudnessVolumeGuard]). The
         * default [NullStorageVolumeProvider] resolves nothing, so a caller that supplies none charges as before
         * (fail-open).
         */
        volumeProvider: StorageVolumeProvider = NullStorageVolumeProvider,
        /**
         * The persisted in-flight set written before each decode and cleared
         * in `finally` ([ScanAttemptMarkers]). The default marks nothing.
         */
        attemptMarkers: ScanAttemptMarkers = NoOpScanAttemptMarkers,
        nowMs: () -> Long = android.os.SystemClock::elapsedRealtime,
        jobStartMs: Long = nowMs(),
        boundMs: Long = BackfillReChainDecision.PASS_BOUND_MS,
        cpuHold: MeasurementCpuHold = NoOpMeasurementCpuHold,
        /**
         * Tempo is wanted ([com.voxmachinaaudio.player.data.loudness.isTempoMeasurementWanted]): every decode also
         * estimates it, and rows whose tempo was never tried join the stale lanes
         * (SongDao.tempoUnmeasuredCandidates). False leaves the pass as if tempo did not exist.
         */
        tempoWanted: Boolean = false,
    ): androidx.work.ListenableWorker.Result {
        if (!acquisitionEnabled) {
            // Authoritative disable. A continuation/kick that starts AFTER the listener
            // disabled — e.g. one that raced cancelBackfill's rotating-slot
            // continuation cancel — must not run a full post-disable
            // pass. The worker honors the LIVE enable state, not just
            // WorkManager's cancellation timing. Report no work remaining so
            // doWork never self-rechains or retries.
            onPassEnds(emptyList())
            onPassComplete(false, 0)
            return androidx.work.ListenableWorker.Result.success()
        }

        val processedCount = AtomicInteger(0)
        val workCount = AtomicInteger(0)

        // DSD candidates are not filtered out here —
        // SongDao.backfillCandidates() includes both
        // DSD cohorts (its own SQL predicate does not exclude MIME-DSD; see
        // that query's KDoc), and BackfillOrderingCascade.order places every
        // DSD candidate into Tier.DSD_LAST rather than this pass excluding
        // them from the cascade's input entirely.
        val candidates = songDao.backfillCandidates()

        // The stale-measurement lane: rows
        // measured before the true-peak cure carry a sample peak and are
        // re-measured in place (SongDao.staleTruePeakCandidates KDoc). They
        // ride the same ordering cascade and the same worker loop, after
        // every unmeasured candidate — an unmeasured track has no
        // normalization at all, a stale one has a wrong clamp ceiling.
        // The same lane, DSD-scoped. A DSD row measured before the
        // decimator cascade is re-measured too. A DSD song measured before both cutoffs is in both lists;
        // it is kept once.
        // The same lane for rows without the low-band scan scalars, each
        // re-measured once (SongDao.lowBandUnmeasuredCandidates KDoc).
        // And, while tempo is wanted, the lane for rows whose tempo was never tried.
        val staleCandidates = (
            songDao.staleTruePeakCandidates(LoudnessMeasurementEntity.TRUE_PEAK_CUTOFF_MS) +
                songDao.lowBandUnmeasuredCandidates() +
                (if (tempoWanted) songDao.tempoUnmeasuredCandidates() else emptyList()) +
                songDao.staleDsdDecimatorCandidates(
                    LoudnessMeasurementEntity.DSD_DECIMATOR_CUTOFF_MS,
                    SongEntity.DSD_MIME_TYPES,
                    SongEntity.DSD_COMPRESSION_TYPES,
                )
            ).distinctBy { it.id }

        // playedNeighborhood/sanctumHotSet are REAL live-wired inputs
        // (BackfillOrderingInputAssembler) at
        // the production call site (BackfillWorker.doWork) — the empty
        // defaults above remain the cascade's own documented lawful
        // degenerate case for callers (chiefly tests) that supply neither.
        val ordered = BackfillOrderingCascade.order(
            candidates = candidates,
            playedNeighborhood = playedNeighborhood,
            sanctumHotSet = sanctumHotSet,
        ) + BackfillOrderingCascade.order(
            candidates = staleCandidates,
            playedNeighborhood = playedNeighborhood,
            sanctumHotSet = sanctumHotSet,
        )
        val candidatesById = (candidates + staleCandidates).associateBy { it.id }

        val cursor = BackfillWorkListCursor(ordered.map { it.songId })

        // Multi-worker — workerCount parallel
        // coroutines drain the SAME shared cursor (work-stealing by
        // construction, mirrors QueueDomainScanner.WorkListCursor's shape).
        // A single-worker ceiling (the overwhelming common case on
        // low-core/low-RAM devices) degenerates to exactly a single-threaded
        // loop.
        // Each worker records how it ended, for onPassEnds.
        val workerEnds = java.util.Collections.synchronizedList(mutableListOf<BackfillWorkerEnd>())
        try {
            coroutineScope {
                repeat(workerCount.coerceAtLeast(1)) {
                    launch(Dispatchers.IO) {
                        workerEnds += workerLoop(
                            cursor = cursor,
                            candidatesById = candidatesById,
                            songDao = songDao,
                            loudnessDao = loudnessDao,
                            failureDao = failureDao,
                            broker = broker,
                            decoderFactory = decoderFactory,
                            governorInputs = governorInputs,
                            fullSpeed = fullSpeed,
                            processedCount = processedCount,
                            workCount = workCount,
                            pendingEnrichmentDao = pendingEnrichmentDao,
                            enrichmentEnabledProvider = enrichmentEnabledProvider,
                            excludedFingerprintFolderDao = excludedFingerprintFolderDao,
                            volumeProvider = volumeProvider,
                            attemptMarkers = attemptMarkers,
                            nowMs = nowMs,
                            jobStartMs = jobStartMs,
                            boundMs = boundMs,
                            cpuHold = cpuHold,
                            tempoWanted = tempoWanted,
                        )
                    }
                }
            }
        } finally {
            cpuHold.release()
        }

        val ends = workerEnds.toList()
        val workRemaining = processedCount.get() < ordered.size
        if (BackfillReChainDecision.endedOnBound(ends, workRemaining)) {
            android.util.Log.i(
                TAG,
                "BACKFILL pass ended on its time bound after ${nowMs() - jobStartMs} ms, " +
                    "processed=${processedCount.get()} of ${ordered.size} candidates",
            )
        } else {
            android.util.Log.i(TAG, "BACKFILL pass complete, processed=${processedCount.get()} of ${ordered.size} candidates")
        }

        // Report whether the pass exhausted the full ordered list or abandoned early
        // (governor halt, the time bound / work-list exhaustion race),
        // AND how many tracks were actually measured (the logged, coverage
        // figure). The wake-storm guard's input is the separate work count
        // (measures, charges, backoff deferrals), which is not logged, handed
        // to the caller through onPassProgress for the re-chain decision.
        onPassProgress(workCount.get())
        onPassEnds(ends)
        onPassComplete(workRemaining, processedCount.get())

        return androidx.work.ListenableWorker.Result.success()
    }

    /**
     * One worker's loop: repeatedly claim the next songId from [cursor] and
     * measure it, re-checking [ScanGovernor.decide] before every claim
     * (slice-boundary ABANDON — class KDoc). Shared across all workers of one
     * [run] call via [cursor]'s atomic index — no two workers ever claim the
     * same position (no double-serve). Returns how the worker ended
     * ([BackfillWorkerEnd]): a governor halt with its [ScanGovernor.HaltReason],
     * the pass's time bound, the work list exhausted, or the store-dead exit.
     *
     * **The time bound.** At each
     * slice boundary the governor is checked FIRST, then the bound: a worker halted
     * by the governor reports the halt whatever the clock reads. Once [boundMs] has
     * passed since [jobStartMs] the worker claims nothing more and returns; a track
     * already in decode is finished (class KDoc of [BackfillWorker]: only coroutine cancellation stops a decode).
     *
     * **DSD has no special case (DSD is measured under the same rules as every other track).**
     * A DSD candidate is measured under the same general [ScanGovernor.decide]
     * verdict as a PCM one; it is only ordered last within each list
     * ([BackfillOrderingCascade.Tier.DSD_LAST]). A [ScanGovernor.Verdict.Halt]
     * verdict abandons the loop, and its reason is the worker's return value.
     */
    private suspend fun workerLoop(
        cursor: BackfillWorkListCursor,
        candidatesById: Map<Long, BackfillCandidateRow>,
        songDao: SongDao,
        loudnessDao: LoudnessMeasurementDao,
        failureDao: LoudnessScanFailureDao,
        broker: LoudnessDecodeBroker,
        decoderFactory: () -> LoudnessMeasurementDecoder,
        governorInputs: () -> ScanGovernor.ScanGovernorInputs,
        fullSpeed: Boolean,
        processedCount: AtomicInteger,
        workCount: AtomicInteger,
        pendingEnrichmentDao: com.voxmachinaaudio.player.data.enrichment.PendingEnrichmentDao?,
        enrichmentEnabledProvider: suspend () -> Boolean,
        excludedFingerprintFolderDao: com.voxmachinaaudio.player.data.db.ExcludedFingerprintFolderDao?,
        volumeProvider: StorageVolumeProvider,
        attemptMarkers: ScanAttemptMarkers,
        nowMs: () -> Long,
        jobStartMs: Long,
        boundMs: Long,
        cpuHold: MeasurementCpuHold,
        tempoWanted: Boolean,
    ): BackfillWorkerEnd {
        var consecutiveThrows = 0
        while (true) {
            val inputs = governorInputs()
            val verdict = ScanGovernor.decide(ScanWorkClass.BACKFILL, inputs, fullSpeed = fullSpeed)
            if (verdict is ScanGovernor.Verdict.Halt) {
                // Uniform ABANDON — this worker stops
                // claiming NEW tracks at this slice boundary; nothing is
                // mid-decode here (each worker holds at most one claim at a
                // time via measureOneBackfillTrack's own try/finally), so
                // "abandon" degenerates to "stop the loop." The halt reason is
                // returned so the pass can tell a heat or examination halt (retried)
                // from a power halt (not); the next run re-derives from scratch.
                android.util.Log.i(TAG, "Governor halted BACKFILL (${verdict.reason}); worker abandoning at slice boundary")
                return BackfillWorkerEnd.Halted(verdict.reason)
            }

            // The pass's own time bound, after the governor (method KDoc): no new claim
            // once boundMs has passed since the job started. The two `continue` sites
            // below (an unknown id, a store error) loop back through this check and the
            // governor's.
            if (EnrichmentPassTiming.budgetExceeded(jobStartMs, nowMs(), boundMs)) return BackfillWorkerEnd.Bound

            val songId = cursor.next() ?: return BackfillWorkerEnd.Exhausted // work list exhausted
            val candidate = candidatesById[songId] ?: continue

            // A High-Speed pass holds the processor at or above the battery floor and lets go below it.
            if (fullSpeed) {
                if (MeasurementCpuHoldPolicy.mayHold(inputs.batteryLevelPercent)) {
                    cpuHold.acquire(MeasurementCpuHoldPolicy.TIMEOUT_MS)
                } else {
                    cpuHold.release()
                }
            }

            // Per-track isolation, as the queue arm. A decode-path throw is already charged inside
            // (volume-guarded); a throw that reaches here is a DAO throw: it ends THIS TRACK only, logged, uncharged, and
            // the worker moves on. Only MAX_CONSECUTIVE_STORE_THROWS in a row with no track handled between (the store
            // itself is dead) ends the worker; any track that does not throw resets the count.
            val measured = try {
                measureOneBackfillTrack(
                    candidate, songDao, loudnessDao, failureDao, broker, decoderFactory,
                    pendingEnrichmentDao, enrichmentEnabledProvider, excludedFingerprintFolderDao, workCount,
                    volumeProvider, attemptMarkers, tempoWanted,
                ).also { consecutiveThrows = 0 }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                VoxLog.e(TAG, "BACKFILL track failed for songId=$songId (store error); skipping it uncharged: ${e.message}", e)
                if (++consecutiveThrows >= MAX_CONSECUTIVE_STORE_THROWS) {
                    VoxLog.e(TAG, "BACKFILL $consecutiveThrows consecutive store errors; ending this worker", e)
                    return BackfillWorkerEnd.StoreDead
                }
                continue
            }
            if (measured) {
                processedCount.incrementAndGet()
                workCount.incrementAndGet()
            }
        }
    }

    /**
     * Cache-first → claim → measure (background-cpuset priority) →
     * commit-time revalidation → upsert(SCANNED), with retry-parking on a
     * genuine decode/IO failure (class KDoc). Mirrors
     * [QueueDomainScanner.measureOne]'s shape; see that method's KDoc for the
     * parts shared verbatim (cache-first read, single-flight claim, anchor
     * revalidation).
     *
     * **Stale-measurement re-measure (including the low-band lane).** A candidate that already has a row is normally the cache-first skip;
     * when that row [LoudnessMeasurementEntity.carriesSamplePeak], or lacks the low-band scan scalars
     * ([LoudnessMeasurementEntity.lacksLowBandScalars]; Backfill is the one measuring worker that passes
     * `remeasureLowBand = true`), or, while tempo is wanted, never had its tempo tried
     * ([LoudnessMeasurementEntity.lacksTempo]), or, for a DSD song, [LoudnessMeasurementEntity.predatesDsdDecimator]
     * (see [LoudnessMeasurementEntity.needsRemeasure]) it is
     * instead re-measured here and OVERWRITTEN IN PLACE by the same upsert
     * (never deleted first — the old normalization stays in force until the
     * new figure lands). A failed re-measure keeps the old row and enters
     * the same retry/park ledger as a first measure: the
     * low-band lane covers the whole library, so an unreadable file must not
     * be decoded again on every pass. Once parked it leaves every work list
     * and keeps its figure; [LoudnessScanFailureDao.countParked] does not
     * count it as unreadable, since it is measured.
     *
     * @return true if a measurement was newly committed this call.
     */
    private suspend fun measureOneBackfillTrack(
        candidate: BackfillCandidateRow,
        songDao: SongDao,
        loudnessDao: LoudnessMeasurementDao,
        failureDao: LoudnessScanFailureDao,
        broker: LoudnessDecodeBroker,
        decoderFactory: () -> LoudnessMeasurementDecoder,
        pendingEnrichmentDao: com.voxmachinaaudio.player.data.enrichment.PendingEnrichmentDao? = null,
        enrichmentEnabledProvider: suspend () -> Boolean = { false },
        excludedFingerprintFolderDao: com.voxmachinaaudio.player.data.db.ExcludedFingerprintFolderDao? = null,
        workCount: AtomicInteger = AtomicInteger(0),
        volumeProvider: StorageVolumeProvider = NullStorageVolumeProvider,
        attemptMarkers: ScanAttemptMarkers = NoOpScanAttemptMarkers,
        tempoWanted: Boolean = false,
    ): Boolean {
        val songId = candidate.id
        // Cache-first - unless the row is a stale measurement (method KDoc: a sample peak, a row without the
        // low-band scan scalars, or a DSD figure from before the decimator cascade), which this call re-measures
        // and overwrites in place. DSD-ness comes from the candidate (the song's own MIME / compression type),
        // never from the row.
        val existing = loudnessDao.findBySongId(songId)
        if (existing != null && !existing.needsRemeasure(remeasureLowBand = true, remeasureTempo = tempoWanted) { candidate.isDsd }) return false

        // An absent volume: the open would fail for the storage's reason, not the file's. The track is
        // skipped for this pass: uncharged, no work, and the pass continues. A provider that throws or resolves nothing
        // is not "absent" (fail-open), so such a row is charged as before.
        if (LoudnessVolumeGuard.isVolumeAbsent(candidate.canonicalLocation, volumeProvider)) return false

        // Retry-backoff eligibility — a recently-failed,
        // not-yet-parked track is skipped THIS pass if its backoff window has
        // not elapsed. A parked track never reaches this point at all — the
        // work-list query itself excludes parked=1 rows.
        val existingFailure = failureDao.findBySongId(songId)
        val nowMs = System.currentTimeMillis()
        if (!LoudnessFailureLedger.isRetryEligible(existingFailure, nowMs)) {
            // Deferred only by its backoff: pass work, so the chain stays alive until the backoff elapses. A
            // future-dated stamp (the clock went backwards) is never ineligible: LoudnessRetryBackoff.isRetryEligible
            // decides that in one place, so a row that reaches here is inside a real backoff window, at most
            // 120 s before the third strike, and counting it keeps the chain alive for exactly that long.
            workCount.incrementAndGet()
            return false
        }

        if (!broker.tryClaimForScan(songId)) return false
        try {
            val song = songDao.findSongById(songId) ?: return false
            val decoder = decoderFactory()
            val tempoTap = if (tempoWanted) TempoDecodeTap(songId, song.mimeType) else null
            val result = try {
                // The attempt is marked before the decode and unmarked in finally: a file whose decode ends
                // the process is still marked at the next start.
                attemptMarkers.guarding(songId) {
                    com.voxmachinaaudio.player.data.enrichment.EnrichmentFingerprintTapWiring
                        .measureWithOptionalFingerprintTap(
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
                            cancelDecoderOnCancellation = true,
                            tempoTap = tempoTap,
                        )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                VoxLog.e(TAG, "BACKFILL decode threw for songId=$songId: ${e.message}", e)
                null
            }

            if (result == null) {
                // A decode the bounded-call pool refused (every pool thread occupied, nothing was tried) is no
                // verdict on the track: uncharged, no pass work, skipped for this pass. A thrown decode never reaches
                // here with REJECTED (the reason is set only by a null return), so the catch above is unaffected.
                // A decode that ended CANCELLED is no verdict either: the bridge normally leaves before this point, so
                // this is a second guard, as the queue arm's charge rule.
                if (decoder.endReason == MeasureEndReason.REJECTED || decoder.endReason == MeasureEndReason.CANCELLED) return false
                // Every charge site is gated by the volume: a decode that fails, stalls or throws while
                // its volume is absent says nothing about the file. Uncharged, and no pass work.
                if (LoudnessVolumeGuard.isVolumeAbsent(song.canonicalLocation, volumeProvider)) return false
                // A failed measure or RE-measure enters the retry/park ledger;
                // a re-measure keeps its old row (method KDoc).
                LoudnessFailureLedger.recordFailure(failureDao, songId, existingFailure?.failCount ?: 0)
                workCount.incrementAndGet() // a charged failure or stall (including a thrown decode) is pass work
                return false
            }

            val liveSong = songDao.findSongById(songId) ?: return false
            if (!anchorStillMatches(song, liveSong)) return false

            // The one row-builder: the stamp is floored at the newest cutoff, so a clock behind the cutoffs
            // cannot make a row that was just measured read as stale.
            loudnessDao.upsertPreserving(
                measurementRowFor(
                    song = liveSong,
                    integratedLufs = result.integratedLufs,
                    truePeakDbtp = result.truePeakDbtp,
                    provenance = LoudnessProvenance.SCANNED,
                    lowBand = result.lowBand,
                    tempo = tempoTap?.estimate(liveSong.durationMs),
                ),
            )
            // Successful measurement clears any prior failure streak
            // (partial-recovery semantics — see LoudnessScanFailureDao.clearOnSuccess KDoc).
            failureDao.clearOnSuccess(songId)
            return true
        } finally {
            broker.releaseScanClaim(songId)
        }
    }

    /** Commit-time anchor revalidation — same field-comparison
     *  shape as [QueueDomainScanner.anchorStillMatches] (duplicated rather
     *  than shared: that method is `private` on a different class with no
     *  shared base, and the comparison is a one-line field tuple — extracting
     *  a shared helper for two five-line private functions is not worth the
     *  indirection). */
    private fun anchorStillMatches(
        decodeStart: SongEntity,
        atCommit: SongEntity,
    ): Boolean =
        decodeStart.title == atCommit.title &&
            decodeStart.artist == atCommit.artist &&
            decodeStart.durationMs == atCommit.durationMs &&
            decodeStart.bitDepth == atCommit.bitDepth &&
            decodeStart.sampleRate == atCommit.sampleRate &&
            decodeStart.mimeType == atCommit.mimeType &&
            decodeStart.fileSize == atCommit.fileSize
}

/**
 * Shared work-stealing cursor over one BACKFILL pass's ordered work list —
 * a plain shared atomic index, simpler than
 * [QueueDomainScanner.WorkListCursor]'s generation-guarded variant because
 * BACKFILL's ordered list is computed once per pass, never re-anchored
 * mid-pass ([BackfillPass] KDoc). No two workers ever receive the same
 * index (no double-serve) — [next] is the sole mutator, monotonically
 * advancing.
 */
internal class BackfillWorkListCursor(private val orderedSongIds: List<Long>) {
    private val index = AtomicLong(0L)

    /** Claim and return the next songId, or null if the list is exhausted. */
    fun next(): Long? {
        val i = index.getAndIncrement()
        return orderedSongIds.getOrNull(i.toInt())
    }
}
