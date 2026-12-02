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

/**
 * Side-effect-free retry decision for [BackfillWorker].
 *
 * **What it closes.** A pass halted by the thermal ceiling or by a track
 * examination in progress ([ScanGovernor.HaltReason.THERMAL_CEILING],
 * [ScanGovernor.HaltReason.ASSAY_IN_FLIGHT]) before it did any work, while work
 * remains, would return success and leave nothing to run it again until the
 * 12 h anchor ([BackfillReChainDecision.shouldReChainAfterPass] needs progress or a bound end). Those
 * two halts clear by themselves and no WorkManager constraint re-admits them,
 * so [BackfillWorker.doWork] returns `Result.retry()` for them: WorkManager
 * runs the same request again under its own constraints and its own default
 * backoff. No new request, work name or timer is made. The power halts
 * (not charging, Battery Saver, low battery) never retry: their own constraints
 * or listener re-admit them.
 *
 * **Retry and re-chain are exclusive by construction.** This decision requires
 * that every worker ended on a halt and the pass made no progress;
 * [BackfillReChainDecision.shouldReChainAfterPass] requires progress or a bound end,
 * and a bound end needs a worker that did not halt, so a pass with a bound worker
 * never retries.
 *
 * **No cap of our own.** The only pacing is WorkManager's default schedule: 30 s,
 * doubling with each start OF THAT REQUEST (so a much-restarted request waits longer),
 * each wait limited by the library to 5 h (no request here sets `setBackoffCriteria`,
 * which cannot be combined with a device-idle request). A retry run costs one work-list read and one governor check. We set
 * no count because WorkManager's attempt count is shared with the system's own
 * restarts of a long pass, so a cap on it would often be spent before any heat
 * stop. A retrying request ends when any of these happens:
 * - the halt clears and a run measures (the pass then does work, and re-chains or finishes);
 * - no work remains;
 * - a later run ends on a power halt (not charging, Battery Saver, low battery), which never retries;
 * - measurement is disabled, or [BackfillWorkerInitializer.cancelBackfill] cancels the work;
 * - a re-kick on return to the app replaces the request.
 */
internal object BackfillRetryDecision {

    /**
     * The fold of the workers' ends into one answer: true only when there is at
     * least one worker and every worker ended on a governor halt ([BackfillWorkerEnd.Halted])
     * whose reason was the thermal ceiling or an assay in flight. A worker that ended
     * some other way (work list exhausted, its time bound, the store-dead exit) and
     * any power halt are not retryable; either makes the whole pass non-retryable.
     */
    fun isRetryableHalt(workerEnds: List<BackfillWorkerEnd>): Boolean =
        workerEnds.isNotEmpty() && workerEnds.all {
            it is BackfillWorkerEnd.Halted &&
                (it.reason == ScanGovernor.HaltReason.THERMAL_CEILING || it.reason == ScanGovernor.HaltReason.ASSAY_IN_FLIGHT)
        }

    /**
     * Retry iff the pass ended on a retryable halt, work remains (a fully
     * measured library on a warm device must not retry over nothing), and the
     * pass made no progress.
     */
    fun shouldRetry(retryableHalt: Boolean, workRemaining: Boolean, madeProgress: Boolean): Boolean =
        retryableHalt && workRemaining && !madeProgress
}
