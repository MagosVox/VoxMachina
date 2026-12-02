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

import com.voxmachinaaudio.player.data.scan.ReChainDecision

/**
 * Side-effect-free re-chain decision core for [BackfillWorker].
 *
 * **The defect this closes.** One 12h [androidx.work.PeriodicWorkRequest]
 * with no re-enqueue chain gets one execution slice per window — an order of
 * magnitude off the "≤3 idle-charging nights" / 30k-track
 * convergence target, even though the decode arithmetic itself carries ~2x
 * margin (the bottleneck is purely the ENVELOPE, never the per-track cost).
 * The pass ends its own slice at [PASS_BOUND_MS], well inside the ten minutes
 * Android allows a regular job. The pass chains itself: while unprocessed
 * work remains and the admission window is still open, [BackfillWorker.doWork]
 * enqueues a [androidx.work.OneTimeWorkRequest] continuation (mirrors
 * [com.voxmachinaaudio.player.data.rediscovery.schedule.workmanager.RediscoveryChunkBoundaryWorker]'s
 * own self-chain pattern — same problem class:
 * "a worker whose single execution slice cannot finish the job chains
 * itself forward"), keeping the ORIGINAL periodic request as the nightly
 * anchor (never removed, never replaced by the chain).
 *
 * **Extracted as a side-effect-free core** (house convention — mirrors
 * [com.voxmachinaaudio.player.data.rediscovery.schedule.workmanager.RediscoveryChunkBoundaryWorker.nextBoundaryDelayMs]'s
 * own "boundary-derivation invariant is the load-bearing test surface"
 * extraction) so the decision is independently unit-testable without a live
 * `WorkManager`/Robolectric-backed `WorkDatabase` (the same constraint
 * [BackfillWorkerInitializer.buildBackfillConstraints] was extracted to
 * avoid — see that function's own KDoc for the exact Robolectric
 * cross-thread SQLite defect this sidesteps).
 *
 * **Backfill owns its own rule.** The pass's time bound ([PASS_BOUND_MS]), the
 * gap before its successor ([reChainDelaySeconds]) and the rule that decides
 * whether a successor is enqueued ([shouldReChainAfterPass]) live here. Backfill is the one consumer of the slot kernel
 * in [com.voxmachinaaudio.player.data.scan.ContinuationSlots].
 */
internal object BackfillReChainDecision {

    /**
     * The re-chain gap after a governor halt — long enough that a rapid
     * governor flap (a transient thermal blip, a momentary assay claim) does not
     * produce a hot re-enqueue loop, short enough that the continuation actually
     * reclaims meaningful additional wall-time within the SAME night rather
     * than drifting toward the next scheduled periodic anchor. An order of
     * magnitude below [BackfillWorkerInitializer]'s own 12h period — this is
     * a WITHIN-WINDOW re-arm, not a substitute for the periodic anchor. A pass
     * that made progress and ended on its time bound with no worker halted
     * re-chains with no gap ([reChainDelaySeconds]).
     */
    const val RECHAIN_DELAY_SECONDS: Long = ReChainDecision.RECHAIN_DELAY_SECONDS

    /**
     * How long a pass may run, from the start of its job, before its workers stop
     * claiming new tracks. Android
     * tallies a regular job whose run time reaches ten minutes however it ends,
     * and the third tally in 24 hours cuts every job's maximum to ten minutes;
     * five minutes leaves the other five for tracks already in decode. The
     * figure is a design choice inside that sourced limit, not a measurement.
     */
    const val PASS_BOUND_MS: Long = 5 * 60 * 1000L

    /**
     * The gap before the continuation, by how the pass ended. Zero only when the pass ended on its bound
     * ([endedOnBound]), made progress ([madeProgress]) and no worker ended on a
     * governor halt ([anyHalted]): that successor follows at least five minutes of
     * elapsed time and at least one unit of work, so it cannot hot-loop. Every other
     * re-chain waits [RECHAIN_DELAY_SECONDS]: a halt anywhere in the pass keeps a
     * rapid governor flap from becoming a hot re-enqueue loop, and a bound end
     * without progress waits it too. A pass that only deferred tracks in retry
     * backoff ends on list exhaustion and keeps the gap; if the clock crosses the
     * bound mid-list it ends on the bound instead, and still cannot spin, because a
     * bound end needs the whole bound to have elapsed.
     */
    fun reChainDelaySeconds(endedOnBound: Boolean, madeProgress: Boolean, anyHalted: Boolean): Long =
        if (endedOnBound && madeProgress && !anyHalted) 0L else RECHAIN_DELAY_SECONDS

    /**
     * True when the pass ended on its time bound: work remains and at least
     * one worker ended on the bound. A worker that ended on a governor halt does not
     * make this false (the halt is reported separately by [BackfillWorker.doWork] to the gap decision); a
     * pass whose list was drained is not a bound end, whatever the clock reads.
     */
    fun endedOnBound(workerEnds: List<BackfillWorkerEnd>, workRemaining: Boolean): Boolean =
        workRemaining && workerEnds.any { it is BackfillWorkerEnd.Bound }

    /**
     * The pass's progress for [shouldReChainAfterPass]: it committed at least one measure
     * ([processedCount], the coverage figure) or did other work ([workCount]: a
     * charged failure or stall, or a candidate deferred only by its backoff).
     * [BackfillWorker.doWork] calls this, so a test exercises the production
     * expression.
     */
    fun madeProgress(processedCount: Int, workCount: Int): Boolean = processedCount > 0 || workCount > 0

    /**
     * Decide whether [BackfillWorker.doWork] should enqueue a self-rechaining
     * continuation for the CURRENT scheduled window: work remains, WorkManager has
     * not stopped the pass, and the pass either made progress or ended on its time
     * bound.
     *
     * **Progress-gate — the wake-storm this closes.**
     * A two-input decision (`workRemaining && !isStopped`) would conflate
     * two structurally different "abandoned early" causes: (a) a pass that measured
     * SOME tracks before the window closed (charger unplugged mid-pass, thermal
     * ceiling engaged after progress) — re-chaining is exactly right here, more
     * wall-time in THIS window reclaims real convergence; (b) a pass that halted at
     * its VERY FIRST governor check with zero tracks measured (device off-charger
     * the entire window, or thermally capped from the start) — re-chaining here
     * produces an UNCONSTRAINED [androidx.work.OneTimeWorkRequest] every
     * [RECHAIN_DELAY_SECONDS], forever, off-charger, burning battery on a wake +
     * immediate-governor-halt cycle with no possibility of ever making progress
     * until the device's charging state changes — the periodic anchor's own
     * constraints (which WOULD naturally re-admit when conditions change) are
     * bypassed by an unconstrained continuation that keeps firing regardless.
     * [madeProgress] (a committed measure, a charged failure or stall, or a
     * candidate deferred only by its retry backoff, at [BackfillPass.run]'s own
     * pass-end; `processedCount` stays the coverage figure) distinguishes these: only case (a) re-chains; case (b) never
     * re-chains. Where case (b) is a halt that clears by itself (the thermal
     * ceiling, or a track examination in progress) with work remaining, the worker
     * returns `Result.retry()` instead, paced by WorkManager's own schedule with no
     * cap of ours ([BackfillRetryDecision]); for every other halt (not charging,
     * Battery Saver, low battery) case (b) returns to the periodic anchor, whose
     * own constraints correctly wait for the device to actually become
     * charging/idle again before running at all.
     *
     * **Bound-end exception.** A pass that ended on its bound with work remaining
     * always leaves a successor, progress or not: a pass WorkManager starts
     * in-process can sleep through its whole bound before it claims a track, and
     * the chain would otherwise die there. It cannot storm: a bound end needs the
     * whole bound to have elapsed since that pass started, and its successor waits
     * [RECHAIN_DELAY_SECONDS] ([reChainDelaySeconds]); a pass with a halted worker beside
     * a bound one waits it whatever its progress. Every other pass keeps the guard as
     * above.
     *
     * @param workRemaining True when [BackfillPass.run]'s own `onPassComplete`
     *   callback reported fewer rows measured than the pass's list held: the
     *   pass stopped early (a governor halt, the time bound), or it drained the
     *   list with rows left unmeasured (a lost claim, an absent volume, a
     *   refused or failed decode, a retry backoff).
     * @param madeProgress True when the pass did work: it committed a measure,
     *   charged a failure or stall, or deferred a candidate only because its
     *   retry backoff had not elapsed (see [madeProgress]) — the wake-storm
     *   guard (see above). `false` means the pass did none of these, e.g. the
     *   governor halted before any track was claimed at all;
     *   re-chaining in that case can never make progress until the device's own
     *   condition changes, which the periodic anchor's constraints already wait
     *   for correctly (or, for a heat or examination halt, a retry).
     * @param endedOnBound [endedOnBound] for this pass: work remains and a worker
     *   ended on its time bound (a halted worker beside it does not matter).
     * @param isStopped WorkManager's own stop signal (mirrors
     *   [com.voxmachinaaudio.player.data.rediscovery.schedule.workmanager.RediscoveryChunkBoundaryWorker]'s
     *   own `isStopped` self-chain guard) — a REPLACE/cancel already arrived
     *   for this unique work name; re-enqueuing here would race an
     *   authoritative scheduling decision WorkManager is already holding.
     * @return `true` if a [androidx.work.OneTimeWorkRequest] continuation
     *   should be enqueued now; `false` if this pass's caller should not
     *   re-chain: it returns success (the periodic anchor re-derives from
     *   scratch at its own next scheduled tick — no cursor to resume,
     *   nothing lost by waiting), or, for a no-progress heat or examination halt
     *   it returns `Result.retry()` ([BackfillRetryDecision]).
     */
    fun shouldReChainAfterPass(workRemaining: Boolean, madeProgress: Boolean, endedOnBound: Boolean, isStopped: Boolean): Boolean =
        workRemaining && !isStopped && (madeProgress || endedOnBound)
}
