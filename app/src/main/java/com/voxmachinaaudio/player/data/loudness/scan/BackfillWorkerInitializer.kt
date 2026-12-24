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
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.workDataOf
import com.voxmachinaaudio.player.data.scan.ContinuationSlots
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Whether a Backfill pass is running, as read for the re-kick. [UNKNOWN] is a read
 * that failed or timed out; it is never treated as [NOT_RUNNING].
 */
internal enum class BackfillRunState { RUNNING, NOT_RUNNING, UNKNOWN }

/**
 * Registers [BackfillWorker] as a [WorkManager] periodic job under
 * charging + idle constraints.
 *
 * **Shape mirrors [com.voxmachinaaudio.player.data.rediscovery.schedule.workmanager.RediscoverySchedulerInitializer.scheduleDaily]**
 * — `PeriodicWorkRequestBuilder`,
 * [ExistingPeriodicWorkPolicy.UPDATE] (re-registration updates in place). The two
 * differ in constraints: Rediscovery's daily precompute has none
 * (device-local, no dependency); BACKFILL requires
 * [Constraints.Builder.setRequiresCharging] + [Constraints.Builder.setRequiresDeviceIdle].
 *
 * **No custom backoff criteria.**
 * Rediscovery's own scheduler applies exponential backoff on a retried run;
 * this class does NOT, because [androidx.work.WorkRequest.Builder.build]
 * THROWS `IllegalArgumentException("Cannot set backoff criteria on an idle
 * mode job")` when [Constraints.Builder.setRequiresDeviceIdle] and
 * `setBackoffCriteria` are combined on the same request — the two are
 * structurally incompatible in the WorkManager API.
 * A retry is still permitted: [BackfillWorker]
 * returns `Result.retry()` for a heat or examination halt before any work;
 * it runs under WorkManager's own default backoff (exponential from 30 s, each
 * wait limited by the library to 5 h), which no request here may override.
 *
 * **[Constraints.setRequiresDeviceIdle] requires API 23+ (Marshmallow).**
 * This codebase's `minSdk` is confirmed ≥23 elsewhere in the tree (no
 * `@RequiresApi`/version-gate needed here) — WorkManager's own
 * `Constraints.Builder.setRequiresDeviceIdle` has carried that floor since
 * the constraints API's introduction, and no lower-API fallback path exists
 * in this codebase for device-idle detection.
 *
 * **The WorkManager-level constraints are a coarser-grained restatement of
 * half the [ScanGovernor] admission gate (charging + a device-idle proxy for
 * "not actively being used"), NOT a replacement for it.** WorkManager will
 * not even START the worker unless charging + idle hold at ENQUEUE-derived
 * evaluation time; [BackfillWorker.doWork] STILL re-checks the full
 * [ScanGovernor.decide] ladder (thermal ceiling, battery-saver, low-battery
 * floor, assay-in-flight) at every slice boundary once running, because
 * WorkManager's constraint system has no thermal/battery-percentage/
 * assay-awareness of its own — those finer-grained, more volatile signals
 * are exactly why a bespoke governor exists rather than relying
 * on `Constraints` alone. This class's constraints are a coarse admission
 * pre-filter (cheap for the OS to evaluate before even launching the
 * worker); [ScanGovernor] is the fine-grained, continuously-re-evaluated
 * gate once running.
 *
 * **[scheduleBackfill] is called from
 * [LoudnessAcquisitionController.start], gated on the listener's
 * acquisition-enable consent.**
 *
 * **Full-speed constraint relaxation.** Registering `setRequiresCharging(true)`
 * + `setRequiresDeviceIdle(true)` exactly ONCE, permanently would make
 * the full-speed toggle structurally INERT for BACKFILL in
 * its primary screen-on, on-battery use case: WorkManager itself would
 * refuse to even START the worker while off-charger/non-idle, regardless of
 * what [ScanGovernor.decide]'s own `fullSpeed` parameter would have
 * admitted. [scheduleBackfill] accepts a [fullSpeed] parameter that
 * DROPS both WorkManager-level constraints entirely when true — leaving
 * ONLY [ScanGovernor]'s own gates (thermal ceiling, worker cap)
 * as the safety floor: "full-speed drops
 * the politeness gates... but NEVER the audio-protection worker cap nor the
 * thermal safety ceiling." [LoudnessAcquisitionController] observes the
 * persisted full-speed preference and RE-CALLS [scheduleBackfill] with
 * [ExistingPeriodicWorkPolicy.REPLACE] on every toggle flip (see that
 * class's own `fullSpeedEnabled` collector) — a `KEEP`-policy call would
 * leave the OLD constraint set in place, since WorkManager does not diff
 * constraints on a duplicate unique-work registration under `KEEP`.
 */
public object BackfillWorkerInitializer {

    /** Unique WorkManager work name — stable identifier for the periodic job,
     *  mirrors [com.voxmachinaaudio.player.data.rediscovery.schedule.workmanager.RediscoverySchedulerInitializer.WORK_NAME]'s
     *  naming convention. */
    public const val WORK_NAME: String = "loudness_backfill_scan"

    /**
     * Rotating continuation-name PAIR. Deliberately TWO unique names, not a
     * single `CONTINUATION_WORK_NAME` (see [BackfillReChainDecision]'s
     * own KDoc for the re-chain decision this pairs with).
     *
     * **The defect a single continuation name would have.** [BackfillWorker.doWork] running under
     * `CONTINUATION_WORK_NAME` (hop 2+, i.e. a continuation of a
     * continuation) re-enqueued its OWN next hop under that SAME unique
     * name with [ExistingWorkPolicy.REPLACE]. WorkManager's own REPLACE
     * semantics cancel the CURRENTLY EXECUTING WorkSpec under that name
     * before admitting the new one —
     * [androidx.work.impl.WorkerWrapper.interrupt] fires on the very
     * request whose `doWork` coroutine is still running the enqueue call,
     * throwing `WorkerStoppedException` out from under it. Hop 1 (running
     * under [WORK_NAME], the periodic anchor, which never REPLACEs itself)
     * was always safe; every hop after the first killed itself.
     *
     * **The cure: a continuation NEVER `REPLACE`s the slot it is currently
     * running under.** [BackfillWorker.doWork] reads which slot (if any) it
     * is running under from its own `inputData` (WorkManager exposes no
     * other way for a worker to learn its own unique name) and targets the
     * OTHER slot for its next hop — [nextContinuationSlot]. A worker with
     * no slot in `inputData` (the periodic anchor at [WORK_NAME], or a bare
     * [kickBackfillNow]/[scheduleContinuation] call with `currentSlot =
     * null`) always targets [SLOT_A]; a worker running under [SLOT_A]
     * targets [SLOT_B]; a worker running under [SLOT_B] targets [SLOT_A].
     * The slot the WORKER is running under is therefore NEVER the slot its
     * own enqueue call REPLACEs — `REPLACE` still collapses any STALE
     * pending request in the OTHER slot (the original "collapse duplicate
     * pending continuations" intent, unchanged), it simply never targets
     * itself.
     */
    public const val CONTINUATION_WORK_NAME_A: String = "loudness_backfill_scan_continuation_a"

    /** The second rotating-slot name — [CONTINUATION_WORK_NAME_A]'s own KDoc
     *  documents the full rotating-slot invariant this pairs with. */
    public const val CONTINUATION_WORK_NAME_B: String = "loudness_backfill_scan_continuation_b"

    /** `inputData` key carrying which continuation slot a fired
     *  [BackfillWorker] request is running under — `null`/absent means "not
     *  a continuation" (the periodic anchor, or a bare kick with no incoming
     *  slot). [CONTINUATION_WORK_NAME_A]'s own KDoc, "The cure" section.
     *
     *  **Delegates to the shared kernel**
     *  ([ContinuationSlots.KEY_CONTINUATION_SLOT]). The
     *  underlying string value is the kernel's neutral
     *  `"continuation_slot"` — safe: this key only ever round-trips within a
     *  single short-lived one-time [androidx.work.WorkRequest]'s own
     *  `inputData`, never persisted/compared across app versions. */
    internal const val KEY_CONTINUATION_SLOT: String = ContinuationSlots.KEY_CONTINUATION_SLOT

    /** Slot-A marker value for [KEY_CONTINUATION_SLOT] — delegates to
     *  [ContinuationSlots.SLOT_A]. */
    internal const val SLOT_A: String = ContinuationSlots.SLOT_A

    /** Slot-B marker value for [KEY_CONTINUATION_SLOT] — delegates to
     *  [ContinuationSlots.SLOT_B]. */
    internal const val SLOT_B: String = ContinuationSlots.SLOT_B

    /** Resolve a slot marker to its unique WorkManager work name — an
     *  unrecognized/absent marker degrades to [CONTINUATION_WORK_NAME_A]
     *  (the same "no slot in inputData" default [nextContinuationSlot]
     *  itself resolves to), never a throw. Delegates to
     *  [ContinuationSlots.workNameForSlot]. */
    internal fun continuationWorkNameForSlot(slot: String): String =
        ContinuationSlots.workNameForSlot(slot, WORK_NAME_PAIR)

    /**
     * The slot-alternation helper — side-effect-free, directly unit-testable
     * without any `WorkManager`/`CoroutineWorker` machinery
     * ([CONTINUATION_WORK_NAME_A]'s own KDoc, "The cure" section). Given the
     * slot [currentSlot] the CURRENTLY RUNNING worker is executing under
     * (`null` = not a continuation at all — the periodic anchor, or a bare
     * kick), returns the slot the NEXT hop must target — always the OTHER
     * slot from [currentSlot], or [SLOT_A] when [currentSlot] is `null` or
     * unrecognized (the hop-1 case: there is no "other slot" from nothing,
     * so hop 1 always starts the rotation at A). Delegates to
     * [ContinuationSlots.nextContinuationSlot].
     */
    internal fun nextContinuationSlot(currentSlot: String?): String =
        ContinuationSlots.nextContinuationSlot(currentSlot)

    /** This consumer's rotating-slot work-name pair — the value
     *  [continuationWorkNameForSlot] threads into the shared kernel. */
    private val WORK_NAME_PAIR = ContinuationSlots.WorkNamePair(CONTINUATION_WORK_NAME_A, CONTINUATION_WORK_NAME_B)

    /** Repeat interval — BACKFILL has no deadline (convergence
     *  is measured in NIGHTS, not minutes), so a coarser period than
     *  Rediscovery's daily precompute is appropriate; WorkManager itself
     *  additionally re-evaluates the charging+idle constraints on every
     *  period tick regardless of this interval's exact value. */
    private const val PERIOD_HOURS = 12L

    /** Flex window — WorkManager may fire within the last hour of the period,
     *  same rationale as [com.voxmachinaaudio.player.data.rediscovery.schedule.workmanager.RediscoverySchedulerInitializer.scheduleDaily]'s
     *  own flex window (battery-optimal OS batching). */
    private const val FLEX_HOURS = 1L

    /**
     * Register the BACKFILL periodic job under charging + idle constraints
     * (or, under [fullSpeed], relaxed constraints — see class-level "Full-speed constraint relaxation"
     * section); an existing registration is updated in place
     * ([ExistingPeriodicWorkPolicy.UPDATE] by default — safe to call
     * repeatedly with the same [fullSpeed] value).
     *
     * **Called from [LoudnessAcquisitionController], which
     * also RE-CALLS this on every [fullSpeed] toggle flip with
     * [ExistingPeriodicWorkPolicy.REPLACE]** (see that class's
     * `fullSpeedEnabled` collector) so a listener flipping full-speed
     * actually swaps the live constraint set rather than leaving the
     * original charging+idle enqueue permanently in place underneath an
     * inert preference flag.
     *
     * [context]: application or activity context — pinned to
     * applicationContext internally, matching the Rediscovery precedent.
     * [fullSpeed]: when true, drops [Constraints.Builder.setRequiresCharging]
     * and [Constraints.Builder.setRequiresDeviceIdle] entirely — see the
     * class KDoc's "Full-speed constraint relaxation" section for why this
     * is safe (the governor's own gates remain the floor) and
     * [existingWorkPolicy] for why a flip must use
     * [ExistingPeriodicWorkPolicy.REPLACE], never [ExistingPeriodicWorkPolicy.KEEP].
     * [existingWorkPolicy]: [ExistingPeriodicWorkPolicy.UPDATE] for the
     * ordinary "ensure scheduled" call (an existing registration is
     * updated in place, the default);
     * [ExistingPeriodicWorkPolicy.REPLACE] for a live constraint-set change
     * (a KEEP call would leave the PRIOR constraint set in place — WorkManager
     * does not diff constraints on a KEEP-policy duplicate unique-work
     * registration).
     */
    public fun scheduleBackfill(
        context: Context,
        fullSpeed: Boolean = false,
        existingWorkPolicy: ExistingPeriodicWorkPolicy = ExistingPeriodicWorkPolicy.UPDATE,
    ) {
        val appContext = context.applicationContext

        val constraints = buildBackfillConstraints(fullSpeed)

        // WorkManager's WorkRequest.Builder.build() THROWS
        // IllegalArgumentException("Cannot set backoff criteria on an idle
        // mode job") when setRequiresDeviceIdle(true) is combined with
        // setBackoffCriteria — the two are structurally incompatible in the
        // WorkManager API. No backoff criteria is set on this request, so a
        // retry uses WorkManager's default
        // backoff (see class KDoc's "No custom backoff criteria" section for
        // the full explanation).
        val request = PeriodicWorkRequestBuilder<BackfillWorker>(
            repeatInterval = PERIOD_HOURS,
            repeatIntervalTimeUnit = TimeUnit.HOURS,
            flexTimeInterval = FLEX_HOURS,
            flexTimeIntervalUnit = TimeUnit.HOURS,
        )
            .setConstraints(constraints)
            .build()

        WorkManager.getInstance(appContext)
            .enqueueUniquePeriodicWork(WORK_NAME, existingWorkPolicy, request)
    }

    /**
     * Enqueue the self-rechaining continuation (see [BackfillReChainDecision]'s
     * own KDoc and [BackfillWorker.doWork]'s own
     * `shouldReChainAfterPass` call site for the guard this enqueue sits behind).
     *
     * **Constrained (closes the wake-storm's second root cause).** The
     * reasoning that an unconstrained continuation is asking to resume
     * WITHIN the same admission window the just-completed
     * pass already verified was open does not hold once
     * [BackfillReChainDecision.shouldReChainAfterPass]'s `madeProgress` gate can still
     * pass with the device having gone OFF-charger mid-window (progress was
     * made, THEN the charger was unplugged) — an unconstrained continuation
     * would fire regardless, wake the device every
     * [BackfillReChainDecision.RECHAIN_DELAY_SECONDS], and immediately
     * governor-halt with zero progress, forever. So this request
     * carries the SAME [buildBackfillConstraints] constraint set the just-run
     * pass itself ran under ([fullSpeed]-aware — the relaxed set when
     * full-speed was active at schedule time, the strict charging+idle set
     * otherwise) — WorkManager itself will not even START the continuation
     * until the device's condition genuinely permits it, exactly the
     * politeness guarantee the periodic anchor already provides.
     *
     * The delay is the caller's choice ([BackfillReChainDecision.reChainDelaySeconds]):
     * none after a pass that made progress and ended on its time bound with no
     * worker halted, and
     * [BackfillReChainDecision.RECHAIN_DELAY_SECONDS] otherwise, which avoids a hot re-enqueue loop on a rapid governor flap. A
     * zero-gap successor cannot hot-loop: it follows the whole bound having elapsed
     * and at least one unit of work. WorkManager's own constraints still decide when
     * the continuation actually starts.
     *
     * [ExistingWorkPolicy.REPLACE]: a continuation enqueued while a PRIOR
     * continuation pending in the SAME target slot is still pending replaces
     * it rather than stacking duplicate unique-name requests — this is what
     * "collapse duplicate pending continuations" now means precisely: the
     * target is always the OTHER slot from [currentSlot]
     * ([CONTINUATION_WORK_NAME_A]'s own KDoc, "The cure" section), so a
     * REPLACE here can only ever cancel a STALE pending request in that other
     * slot, never the request this call is itself running under.
     *
     * @param fullSpeed The SAME one-shot full-speed preference the just-run
     *   pass consumed at its own pass-start (see [BackfillWorker.doWork]'s
     *   call site) — threaded into [buildBackfillConstraints] so the
     *   continuation's constraint set matches what admitted this pass in the
     *   first place.
     * @param delaySeconds The initial delay of the continuation, from
     *   [BackfillReChainDecision.reChainDelaySeconds]. Required: the caller states
     *   how its pass ended.
     * @param currentSlot The slot marker [BackfillWorker.doWork] read from
     *   its OWN `inputData` ([KEY_CONTINUATION_SLOT]) at the top of this
     *   pass — `null` when this pass was NOT itself a continuation (running
     *   under [WORK_NAME], the periodic anchor). Required (non-defaulted):
     *   every real production caller must make an explicit choice here
     *   rather than silently defaulting into always-slot-A, which would
     *   quietly resurrect the self-REPLACE defect for every hop past the
     *   first. [nextContinuationSlot] resolves this to the actual target.
     */
    internal fun scheduleContinuation(context: Context, fullSpeed: Boolean = false, currentSlot: String?, delaySeconds: Long) {
        val appContext = context.applicationContext
        val constraints = buildBackfillConstraints(fullSpeed)
        val targetSlot = nextContinuationSlot(currentSlot)
        val request = OneTimeWorkRequestBuilder<BackfillWorker>()
            .setInitialDelay(delaySeconds, TimeUnit.SECONDS)
            .setConstraints(constraints)
            .setInputData(workDataOf(KEY_CONTINUATION_SLOT to targetSlot))
            .build()
        WorkManager.getInstance(appContext)
            .enqueueUniqueWork(continuationWorkNameForSlot(targetSlot), ExistingWorkPolicy.REPLACE, request)
    }

    /**
     * Unregister the BACKFILL periodic job — the Library Management
     * kill-switch ("Disabling it after
     * measurement freezes coverage"). Called from [LoudnessAcquisitionController.stop].
     *
     * **Also cancels any pending continuation in EITHER rotating slot.**
     * A pending kick or self-rechain continuation left enqueued past [stop]
     * would otherwise still run a BACKFILL pass after the listener disabled
     * acquisition — [LoudnessAcquisitionController.stop]'s own KDoc contract
     * is that coverage FREEZES on stop, not that one more pass sneaks in
     * under a stale continuation. All three unique work names (the periodic
     * anchor plus both rotating slots) are always cancelled together on this
     * path — the rotation means a pending continuation could legitimately be
     * sitting under EITHER slot at cancel time, so both must be cleared.
     */
    public fun cancelBackfill(context: Context) {
        val appContext = context.applicationContext
        WorkManager.getInstance(appContext).cancelUniqueWork(WORK_NAME)
        WorkManager.getInstance(appContext).cancelUniqueWork(CONTINUATION_WORK_NAME_A)
        WorkManager.getInstance(appContext).cancelUniqueWork(CONTINUATION_WORK_NAME_B)
    }

    /**
     * Fire a prompt one-shot BACKFILL pass NOW.
     *
     * **Why.** [scheduleBackfill] registers a [androidx.work.PeriodicWorkRequest]
     * with a 12h period ([PERIOD_HOURS]). WorkManager does NOT run periodic
     * work at enqueue time — the first tick lands ~11-12h out. A listener
     * who just enabled measurement (or just flipped full-speed on) would
     * therefore see the whole-library BACKFILL sit at 0% coverage for hours,
     * with only the queue scanner (which anchors on whatever is playing,
     * not the library at large) making any progress at all. [kickBackfillNow]
     * enqueues a NO-DELAY [androidx.work.OneTimeWorkRequest] so the first
     * pass begins immediately, WITHOUT touching the periodic anchor at
     * [WORK_NAME] — that anchor remains the long-term convergence guarantee
     * ("≤3 idle-charging nights") regardless of how many
     * kicks a given enable/toggle sequence produces.
     *
     * **Always targets [SLOT_A], deliberately — a kick and a self-rechain
     * continuation are the same shape.** Both are "one prompt one-shot
     * BACKFILL pass, right now, under [buildBackfillConstraints]'s
     * [fullSpeed]-aware constraint set." [kickBackfillNow] is never itself
     * called FROM a running [BackfillWorker] (its production callers
     * are [LoudnessAcquisitionController] and [rekickBackfillIfIdle], external
     * callers, never `BackfillWorker.doWork` itself), so it carries no `currentSlot` to
     * rotate away from — it always starts the rotation fresh at [SLOT_A],
     * mirroring [nextContinuationSlot]'s own `null`-input resolution.
     * Enqueuing under [CONTINUATION_WORK_NAME_A] with [ExistingWorkPolicy.REPLACE]
     * collapses a kick and any already-pending SLOT-A continuation into a
     * single request: WorkManager runs one request per unique name, so the
     * replaced request is cancelled. A cancelled pass that is mid-decode has each
     * decoder told to stop and returns at its next slice, so for that time the
     * replacement may run beside it (see "In-flight REPLACE collision" below). A second concurrent
     * pass would not corrupt anything —
     * [LoudnessDecodeBroker]'s single-flight claim still holds — but it
     * would waste a redundant WorkManager execution slice for no coverage
     * gain. A self-rechain from a worker CURRENTLY running under
     * [SLOT_A] (via [scheduleContinuation]) targets [SLOT_B] instead — this
     * REPLACE can therefore never collide with a self-chain's own hop, only
     * with a fresh kick or a stale slot-A leftover.
     *
     * **Why this is not a wake-storm risk (this section proves the SELF-CHAIN
     * risk closed; it does NOT claim the in-flight collision below is fully
     * closed — see that subsection).** This is a single one-shot request, not
     * a self-re-enqueuing one — it does not schedule anything further itself.
     * It carries the SAME [fullSpeed]-aware constraint set
     * [buildBackfillConstraints] produces for the periodic anchor: at
     * ordinary (non-full-speed) enable, the charging+idle constraints still
     * gate this request, so it fires at the device's next genuine idle+
     * charging window rather than up to 12h later — never immediately on an
     * arbitrary screen-on/on-battery enable. At full-speed, it is
     * unconstrained and fires immediately — but that is the deliberate,
     * listener-chosen screen-on use case the full-speed toggle exists for, not
     * an unbidden background wake. Once this pass runs, the ordinary
     * [BackfillReChainDecision.shouldReChainAfterPass] path governs any further
     * continuations exactly as it already does for a periodic-anchor-
     * triggered pass — the kick itself cannot chain into a storm. This is
     * categorically distinct from a wake storm, which
     * would be a SELF-RE-ENQUEUING unconstrained continuation with no progress
     * gate; this is one bounded, constrained request. It does not re-enqueue
     * itself; the only repeat is WorkManager's own retry of the same request after
     * a heat or examination halt before any work
     * ([BackfillRetryDecision]).
     *
     * **The legitimate enqueuers of [CONTINUATION_WORK_NAME_A]/[CONTINUATION_WORK_NAME_B]
     * (enumerated
     * here in one place so a future fourth caller is a conscious decision,
     * not an accidental REPLACE-collision source).** As of this KDoc, exactly
     * four call sites enqueue under these unique work names:
     * 1. [LoudnessAcquisitionController.start] — an unconditional kick at
     *    [LoudnessAcquisitionController]'s current `fullSpeedEnabled` value,
     *    every time acquisition is (re-)enabled. Always [SLOT_A] (this
     *    method's own KDoc, "Always targets SLOT_A" section).
     * 2. [LoudnessAcquisitionController.start]'s `fullSpeedEnabled` collector
     *    — a second kick, `fullSpeed = true`, fired only on the OFF→ON flip
     *    of the full-speed toggle while acquisition is already running.
     *    Always [SLOT_A], same as (1).
     * 3. [BackfillWorker.doWork]'s self-rechain, via [scheduleContinuation] —
     *    enqueued when [BackfillReChainDecision.shouldReChainAfterPass] admits it
     *    (work remains, no stop-in-flight, and progress was made this pass or the pass
     *    ended on its time bound).
     *    Targets [nextContinuationSlot] of the CURRENT pass's own
     *    `currentSlot` — never the slot the pass itself is running under
     *    (the self-cancelling-continuation cure this
     *    rotating pair exists for).
     * 4. [rekickBackfillIfIdle] — on every return of the app to the foreground,
     *    and on a setting change that may turn tempo measurement on, with
     *    measurement enabled and no pass read as RUNNING: cancels slot B,
     *    then calls [kickBackfillNow] (slot A).
     *
     * **In-flight REPLACE collision — analyzed-safe, not device-proven
     * (distinct from the collision the rotating-slot pair addresses — see
     * [CONTINUATION_WORK_NAME_A]'s own KDoc for that one).** [ExistingWorkPolicy.REPLACE]
     * closes the SELF-chain risk (a worker never targets its own slot), but a
     * kick landing WHILE a slot-A pass from enqueuer (1)/(2) above is already
     * executing is a distinct scenario this KDoc does not claim is fully
     * closed by test. [rekickBackfillIfIdle] narrows that window to the instant
     * between its running-read and its kick, and refuses to kick when the read
     * cannot say; the cold-launch kick at (1) is still unguarded.
     * A replacement starts at once and may run beside the replaced pass until its
     * decoders return at their next slice (a cancelled pass tells each decoder to
     * stop; a read stuck in native code is not interrupted).
     * The per-track claim keeps each track to one decode, and the worker count
     * can be doubled for that time. With five-minute passes and zero-gap successors
     * a successor lands on the OTHER slot, so
     * a kick that lands beside a running chain overlaps it until the next handover (at
     * most the bound plus a track). That handover's REPLACE then cancels whichever
     * pass is running under the target name: its in-flight decodes are told to stop and
     * are not committed, at most one per worker. The analysis: WorkManager's REPLACE cancels the
     * in-flight run and starts the new request; any measurement
     * [BackfillPass.measureOneBackfillTrack] had already committed via
     * `loudnessDao.upsert` before the cancellation lands is a durable Room
     * write, unaffected by the worker's own cancellation (the next
     * pass re-derives its work list from scratch and the cache-first check
     * simply skips what is already committed); a track claimed but
     * mid-decode at cancellation time relies on Kotlin's structured-concurrency
     * `finally` block in [BackfillPass.measureOneBackfillTrack] running on
     * cancellation to call `broker.releaseScanClaim`, releasing the
     * single-flight claim so it is not stuck held forever. This reasoning is
     * sound but has NOT been exercised on-device against a real cancelling
     * [CoroutineWorker] mid-decode — it remains an on-device witness
     * obligation, not something Robolectric (this codebase's own documented
     * WorkManager-under-Robolectric gap — [BackfillWorkerInitializerFullSpeedTest]'s
     * KDoc) can prove.
     *
     * @param fullSpeed The listener's CURRENT full-speed preference at the
     *   moment of the kick — mirrors every other [fullSpeed]-aware call site
     *   in this class (a one-shot read at schedule time costs nothing; a
     *   later toggle flip is picked up by that flip's own re-schedule call,
     *   not retroactively by this kick).
     */
    public fun kickBackfillNow(context: Context, fullSpeed: Boolean = false) {
        val appContext = context.applicationContext
        val constraints = buildBackfillConstraints(fullSpeed)
        val request = OneTimeWorkRequestBuilder<BackfillWorker>()
            .setConstraints(constraints)
            .setInputData(workDataOf(KEY_CONTINUATION_SLOT to SLOT_A))
            .build()
        WorkManager.getInstance(appContext)
            .enqueueUniqueWork(CONTINUATION_WORK_NAME_A, ExistingWorkPolicy.REPLACE, request)
    }

    /**
     * Whether a Backfill pass is RUNNING in WorkManager right now, on any of its three unique
     * names (the periodic anchor and both rotating continuation slots). Read per poll, never latched. False when
     * WorkManager cannot be read (not initialised): the cog never claims work it cannot see. This fail-open read is for
     * the status display only; the re-kick uses the three-valued [readBackfillRunState], which fails closed.
     */
    public suspend fun isBackfillRunning(context: Context): Boolean {
        val manager = try {
            WorkManager.getInstance(context.applicationContext)
        } catch (_: IllegalStateException) {
            return false
        }
        return listOf(WORK_NAME, CONTINUATION_WORK_NAME_A, CONTINUATION_WORK_NAME_B).any { name ->
            try {
                manager.getWorkInfosForUniqueWorkFlow(name).first().any { it.state == WorkInfo.State.RUNNING }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (_: Exception) {
                false
            }
        }
    }

    /**
     * Bound on every WorkManager running-read: the status poll's ([isBackfillRunning] through `readBoundedOrFalse`) and
     * the re-kick's ([readBackfillRunState]). One figure, shared; well inside one coverage poll interval.
     */
    internal const val RUN_STATE_READ_TIMEOUT_MS: Long = 5_000L

    /**
     * The three-valued running-read behind the re-kick. Reads the three unique names
     * through [readNameRunning] under one bound of [timeoutMs]. [BackfillRunState.RUNNING] if any name reads true;
     * [BackfillRunState.UNKNOWN] if any read throws (a [kotlinx.coroutines.CancellationException] propagates) or the
     * bound is exceeded with none true; [BackfillRunState.NOT_RUNNING] only when all three read false. UNKNOWN is never
     * treated as NOT_RUNNING, so a read that cannot say never leads to a kick.
     */
    internal suspend fun readBackfillRunState(
        timeoutMs: Long,
        readNameRunning: suspend (workName: String) -> Boolean,
    ): BackfillRunState = withTimeoutOrNull(timeoutMs) {
        var unreadable = false
        for (name in listOf(WORK_NAME, CONTINUATION_WORK_NAME_A, CONTINUATION_WORK_NAME_B)) {
            val running = try {
                readNameRunning(name)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (_: Exception) {
                unreadable = true
                continue
            }
            if (running) return@withTimeoutOrNull BackfillRunState.RUNNING
        }
        if (unreadable) BackfillRunState.UNKNOWN else BackfillRunState.NOT_RUNNING
    } ?: BackfillRunState.UNKNOWN

    /** Production [readBackfillRunState]: WorkManager under [RUN_STATE_READ_TIMEOUT_MS]; UNKNOWN when WorkManager cannot be obtained. */
    internal suspend fun readBackfillRunState(context: Context): BackfillRunState {
        val manager = try {
            WorkManager.getInstance(context.applicationContext)
        } catch (_: IllegalStateException) {
            return BackfillRunState.UNKNOWN
        }
        return readBackfillRunState(RUN_STATE_READ_TIMEOUT_MS) { name ->
            manager.getWorkInfosForUniqueWorkFlow(name).first().any { it.state == WorkInfo.State.RUNNING }
        }
    }

    private val rekickMutex = Mutex()

    /**
     * The re-kick's decision on the running-read: kick only when no pass is read as running.
     * [BackfillRunState.RUNNING] is never touched, and [BackfillRunState.UNKNOWN] (a read that failed or timed out) is
     * never treated as not running.
     */
    internal fun shouldRekick(runState: BackfillRunState): Boolean = runState == BackfillRunState.NOT_RUNNING

    /**
     * The re-kick on return to the app, serialised so two foreground events cannot
     * interleave. Measurement disabled: nothing, false, and WorkManager is not read. Otherwise reads the running state
     * once ([readBackfillRunState]); [shouldRekick] false (RUNNING or UNKNOWN): nothing, false (each decline is logged
     * with its reason). NOT_RUNNING: cancels slot B, then calls [kickBackfillNow] (slot A, REPLACE), returning true.
     * Stated worst case: a request that starts between the read and the kick is cancelled seconds in and replaced by
     * the kick. If that request is mid-decode its decoders are told to stop and the replacement may run beside it until they
     * return at their next slice (see [kickBackfillNow]); claims are released in
     * `finally`, nothing committed is lost, at most one track's decode is repeated. Normal mode's kicked request still
     * waits for charging and idle. [acquisitionEnabled] is the consent the caller just read, fresh. It is required,
     * with no default: a default of true would let a caller that omits it kick without consent.
     */
    internal suspend fun rekickBackfillIfIdle(context: Context, fullSpeed: Boolean, acquisitionEnabled: Boolean): Boolean =
        rekickMutex.withLock {
            if (!acquisitionEnabled) {
                android.util.Log.i("BackfillWorkerInitializer", "Backfill re-kick declined: disabled")
                return@withLock false
            }
            val state = readBackfillRunState(context)
            if (!shouldRekick(state)) {
                android.util.Log.i("BackfillWorkerInitializer", "Backfill re-kick declined: $state")
                return@withLock false
            }
            WorkManager.getInstance(context.applicationContext).cancelUniqueWork(CONTINUATION_WORK_NAME_B)
            kickBackfillNow(context, fullSpeed)
            return@withLock true
        }

    /**
     * Side-effect-free constraint-set builder — extracted so the
     * constraint logic (full-speed's charging+idle constraints are dropped, per the class KDoc's "Full-speed
     * constraint relaxation" section) is directly unit-testable without a
     * live `WorkManager`/Robolectric-backed `WorkDatabase` (a real `getWorkInfosForUniqueWork(...).get()`
     * query under Robolectric hit a genuine cross-thread SQLite-connection
     * defect in Robolectric's own legacy shadow, `"Illegal connection
     * pointer... Current pointers for thread..."`, unrelated to this
     * production code; [LoudnessAcquisitionControllerTest]'s own KDoc
     * documents the same class of WorkManager-under-Robolectric gap and
     * deliberately avoids asserting on internal work-info state for it).
     * Testing this side-effect-free builder directly proves the identical constraint
     * logic [scheduleBackfill] threads into the real request — network type
     * is `NOT_REQUIRED` unconditionally; charging+idle apply UNLESS
     * [fullSpeed].
     */
    internal fun buildBackfillConstraints(fullSpeed: Boolean): Constraints {
        val constraintsBuilder = Constraints.Builder()
            .setRequiredNetworkType(NetworkType.NOT_REQUIRED)
        // See class KDoc's "Full-speed
        // constraint relaxation" section. The politeness gates (charging,
        // device-idle) are DROPPED under full-speed; they are never replaced
        // with anything stricter — the governor's own thermal ceiling and
        // worker cap remain the sole safety floor,
        // as specified ("full-speed drops the
        // politeness gates... but NEVER the audio-protection worker cap nor
        // the thermal safety ceiling").
        if (!fullSpeed) {
            constraintsBuilder
                .setRequiresCharging(true)
                .setRequiresDeviceIdle(true)
        }
        return constraintsBuilder.build()
    }
}
