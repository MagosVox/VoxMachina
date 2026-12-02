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

package com.voxmachinaaudio.player.data.rediscovery.schedule.workmanager

import android.content.Context
import android.util.Log
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import com.voxmachinaaudio.player.data.db.AppDatabase
import com.voxmachinaaudio.player.data.rediscovery.schedule.PrecomputeOutcome
import com.voxmachinaaudio.player.data.rediscovery.schedule.RediscoveryDailyPrecompute
import java.time.LocalDate
import java.time.ZoneId

/**
 * Persistence contract for recording a completed precompute pass.
 *
 * Declared as a minimal interface so [RediscoveryDailyPrecomputeWorker] can be tested
 * without a real DataStore context. Production wiring uses [RediscoveryPreferenceStore]
 * via the [RediscoveryDailyPrecomputeWorker.Companion.persisterFor] factory.
 *
 * Without this write, [RediscoveryColdLaunchHandler] would re-trigger precompute on every cold launch.
 */
public fun interface PrecomputePersister {
    /** Record [dayKey] as the last successfully completed precompute pass. */
    public suspend fun recordCompletedDayKey(dayKey: String)
}

/**
 * WorkManager [CoroutineWorker] that executes the Rediscovery Augury daily precompute
 * pass.
 *
 * Scheduled by [RediscoverySchedulerInitializer] at device-local 5am via
 * [androidx.work.PeriodicWorkRequest]. Also enqueued as a one-time request by
 * [RediscoveryColdLaunchHandler] when a dayKey advance is detected without a completed
 * precompute.
 *
 * **Clock-anchor discipline:**
 * `LocalDate.now(ZoneId.systemDefault())` and `System.currentTimeMillis()` are evaluated
 * EXACTLY ONCE at the start of [doWork], before any DB access or orchestrator call.
 * Both values are propagated atomically to [RediscoveryDailyPrecompute.precompute]. No
 * clock reads occur inside the orchestrator body — determinism is
 * satisfied across the worker → orchestrator seam.
 *
 * **DST / timezone honesty:**
 * - `dayKey` is a [LocalDate] (calendar date only, no clock time). DST transitions are
 *   irrelevant by construction — the date advances at midnight regardless of DST.
 * - `nowMs` is UTC epoch-millis. Signal computations that derive "days since last play"
 *   use [LocalDate.between] (calendar arithmetic), not `(nowMs − lastMs) / 86400000`, so
 *   DST day-length asymmetry (23h or 25h) does not corrupt day-count calculations.
 * - **Timezone shift:** if the user changes their device timezone, `dayKey` may shift
 *   (forward or back). On the new day, precompute runs fresh against the new dayKey.
 *   The stale-materialization reader ([RediscoveryMaterializationReader]) reads the
 *   prior day's rows as stale, which is correct — the prior timezone's materialization
 *   is honest-yesterday under the new timezone's calendar.
 * - **DST spring-forward / fall-back:** the 5am periodic trigger may fire after 23h or
 *   25h of wall time on DST-transition days. This is correct behavior — the trigger still
 *   fires once per local calendar day, which is the invariant. The scheduler computes
 *   initial delay to the next local 5am; subsequent periods are managed by WorkManager's
 *   flex-window internally.
 *
 * **Retry policy:** [Result.retry] with EXPONENTIAL backoff (30s initial, declared at
 * [RediscoverySchedulerInitializer.scheduleDaily]).
 *
 * **lastPrecomputeDayKey write:**
 * On [PrecomputeOutcome.Success], the worker writes [PrecomputeOutcome.Success.dayKey] to
 * [RediscoveryPreferenceStore] via the injected [PrecomputePersister]. Without this write,
 * [RediscoveryColdLaunchHandler] reads a permanently-null `lastPrecomputeDayKey` and
 * re-enqueues precompute on every cold launch. The [PrecomputePersister] interface exists
 * so tests can verify the write without a real DataStore context.
 */
public class RediscoveryDailyPrecomputeWorker(
    appContext: Context,
    params: WorkerParameters,
    private val persister: PrecomputePersister,
) : CoroutineWorker(appContext, params) {

    /**
     * WorkManager's default [androidx.work.WorkerFactory] locates workers via the
     * `(Context, WorkerParameters)` 2-arg constructor. This overload delegates to the
     * primary 3-arg constructor with the production [PrecomputePersister] factory.
     * Tests supply the 3-arg constructor directly with a fake persister.
     */
    public constructor(appContext: Context, params: WorkerParameters) :
        this(appContext, params, persisterFor(appContext))

    override suspend fun doWork(): Result {
        // Clock-anchor: evaluate ONCE, propagate atomically.
        val today = LocalDate.now(ZoneId.systemDefault())
        val nowMs = System.currentTimeMillis()

        Log.d(TAG, "Worker starting: today=$today nowMs=$nowMs runAttempt=$runAttemptCount")

        val db = AppDatabase.getInstance(applicationContext)
        val orchestrator = RediscoveryDailyPrecompute(
            sanctumDao = db.sanctumEventDao(),
            songDao = db.songDao(),
            rediscoveryDao = db.rediscoveryDao(),
            rediscoveryDebugDao = db.rediscoveryDebugDao(),
        )

        return when (val outcome = orchestrator.precompute(today, nowMs)) {
            is PrecomputeOutcome.Success -> {
                // Close the cold-launch
                // re-trigger loop. Write dayKey BEFORE returning Result.success() so that
                // any cold launch following this worker sees the completed key immediately.
                persister.recordCompletedDayKey(outcome.dayKey)
                Log.i(TAG, "Precompute success: dayKey=${outcome.dayKey} " +
                    "materialized=${outcome.materializedCount} hidden=${outcome.hiddenCount} " +
                    "duration=${outcome.durationMs}ms")
                Result.success()
            }
            is PrecomputeOutcome.Retry -> {
                Log.w(TAG, "Precompute retry requested: ${outcome.cause.message}")
                Result.retry()
            }
            is PrecomputeOutcome.Failure -> {
                Log.e(TAG, "Precompute failure (no retry): ${outcome.cause.message}")
                Result.failure()
            }
        }
    }

    public companion object {
        private const val TAG = "RediscoveryDailyPrecomputeWorker"

        /**
         * Production [PrecomputePersister] factory — wraps [RediscoveryPreferenceStore.from].
         * Used as the default parameter so the worker can be constructed by WorkManager's
         * default factory without any DI framework.
         */
        public fun persisterFor(context: Context): PrecomputePersister =
            PrecomputePersister { dayKey ->
                RediscoveryPreferenceStore.from(context).setLastPrecomputeDayKey(dayKey)
            }
    }
}
