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
import androidx.work.BackoffPolicy
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import java.util.concurrent.TimeUnit

/**
 * Registers the Rediscovery Augury daily precompute as a [WorkManager] periodic job
 * whose first run falls in the device-local 4-5am window of the morning after the next
 * 5am: the delay runs to that 5am, and the first period then adds 24 hours less its
 * 1-hour flex. A registration made again before that first run recomputes the delay to
 * the next 5am but counts it from the original registration time, so a relaunch can move
 * the first run off 5am; after the first run, each run follows the last by about 24 hours.
 *
 * **Scheduling design:**
 * - Period: 24 hours with a 1-hour flex window. WorkManager will fire the job within
 *   the flex window to allow battery-optimal batching.
 * - Initial delay: computed as the wall-clock delta to the next local 5:00am. If 5am
 *   has already passed today, delays to 5am tomorrow.
 * - Constraints: none required. All computations are device-local; no network dependency.
 * - Backoff: EXPONENTIAL with 30-second initial delay.
 * - Policy: [ExistingPeriodicWorkPolicy.UPDATE] — an existing registration is updated in place.
 *   Call [scheduleDaily] from `MainActivity.onCreate` or `Application.onCreate`; repeated
 *   calls are safe.
 *
 * **DST behavior:** the 5am trigger may fire after 23h or 25h on
 * DST-transition days. This is correct — the intent is "once per local calendar day."
 * WorkManager's periodic scheduling is wall-clock-based and does not guarantee exact
 * calendar-day alignment, but for a daily precompute pass that tolerance is acceptable.
 */
public object RediscoverySchedulerInitializer {

    /**
     * Register the daily precompute periodic job, or update the existing registration in place.
     *
     * Uses [ExistingPeriodicWorkPolicy.UPDATE]. Safe to call from
     * `Activity.onCreate` or `Application.onCreate`.
     *
     * [context]: application or activity context — pinned to applicationContext internally.
     */
    public fun scheduleDaily(context: Context) {
        val appContext = context.applicationContext
        val initialDelayMs = computeInitialDelayMs()

        Log.d(TAG, "Scheduling daily precompute: initialDelayMs=$initialDelayMs " +
            "(${initialDelayMs / 60_000} min from now)")

        val request = PeriodicWorkRequestBuilder<RediscoveryDailyPrecomputeWorker>(
            repeatInterval = PERIOD_HOURS,
            repeatIntervalTimeUnit = TimeUnit.HOURS,
            flexTimeInterval = FLEX_HOURS,
            flexTimeIntervalUnit = TimeUnit.HOURS,
        )
            .setInitialDelay(initialDelayMs, TimeUnit.MILLISECONDS)
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, BACKOFF_INITIAL_SECONDS, TimeUnit.SECONDS)
            .build()

        WorkManager.getInstance(appContext)
            .enqueueUniquePeriodicWork(WORK_NAME, ExistingPeriodicWorkPolicy.UPDATE, request)

        Log.i(TAG, "Daily precompute scheduled (UPDATE policy — an existing registration is updated in place)")
    }

    /**
     * Enqueue a one-time [RediscoveryChunkBoundaryWorker] for the next canonical chunk
     * boundary (5/9/12/18/21 per [com.voxmachinaaudio.player.data.rediscovery.rollups.RollupProvider.hourToChunk]).
     *
     * Idempotent under [ExistingWorkPolicy.REPLACE]: a fresh call REPLACES any queued
     * worker with a freshly-computed delay. This is correct on app restart / process
     * recreation — the prior queued worker's delay may have been computed against a now-
     * stale `now`, so REPLACE re-anchors the chain. Self-chained from inside the worker
     * via [RediscoveryChunkBoundaryWorker.doWork], so steady-state operation does not
     * require external re-enqueuing — but `MainActivity.onCreate` calls this once to
     * guarantee the chain is anchored on cold launch / fresh install.
     *
     * Delay derivation: [RediscoveryChunkBoundaryWorker.Companion.nextBoundaryDelayMs]
     * — single source for the next-boundary calculation; verified by unit test against
     * the canonical [com.voxmachinaaudio.player.data.rediscovery.rollups.RollupProvider.hourToChunk] table.
     *
     * [context]: application or activity context — pinned to applicationContext internally.
     */
    public fun scheduleNextChunkBoundary(context: Context) {
        val appContext = context.applicationContext
        val now = LocalDateTime.now(ZoneId.systemDefault())
        val delayMs = RediscoveryChunkBoundaryWorker.nextBoundaryDelayMs(now)

        Log.d(
            TAG,
            "Scheduling next chunk boundary: now=$now delayMs=$delayMs " +
                "(${delayMs / 60_000} min from now)",
        )

        val request = OneTimeWorkRequestBuilder<RediscoveryChunkBoundaryWorker>()
            .setInitialDelay(delayMs, TimeUnit.MILLISECONDS)
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, BACKOFF_INITIAL_SECONDS, TimeUnit.SECONDS)
            .build()

        WorkManager.getInstance(appContext)
            .enqueueUniqueWork(CHUNK_WORK_NAME, ExistingWorkPolicy.REPLACE, request)

        Log.i(TAG, "Chunk boundary worker enqueued (REPLACE policy — re-anchored on call)")
    }

    /**
     * Compute the initial delay in milliseconds to the next device-local 5:00am.
     *
     * If 5am has already passed today, delays to 5am tomorrow.
     */
    internal fun computeInitialDelayMs(): Long {
        val zone = ZoneId.systemDefault()
        val now = LocalDateTime.now(zone)
        val targetToday = now.toLocalDate().atTime(TARGET_HOUR_LOCAL, 0)
        val target = if (now.isBefore(targetToday)) targetToday else targetToday.plusDays(1)
        val nowEpoch = now.atZone(zone).toInstant().toEpochMilli()
        val targetEpoch = target.atZone(zone).toInstant().toEpochMilli()
        return (targetEpoch - nowEpoch).coerceAtLeast(0L)
    }

    private const val TAG = "RediscoverySchedulerInitializer"

    /** Unique WorkManager work name — stable identifier for the periodic job. */
    const val WORK_NAME = "rediscovery_daily_precompute"

    /**
     * Unique WorkManager work name for the chunk-boundary one-shot. Stable identifier
     * shared across REPLACE-policy re-enqueues so the chain self-anchors cleanly on
     * cold launch + self-chained re-enqueues from inside the worker.
     */
    public const val CHUNK_WORK_NAME: String = "rediscovery_chunk_boundary"

    /** Repeat interval: 24h. */
    private const val PERIOD_HOURS = 24L

    /** Flex window: 1h. WorkManager may fire within the last hour of the 24h period. */
    private const val FLEX_HOURS = 1L

    /** Initial backoff on retry: 30 seconds. */
    private const val BACKOFF_INITIAL_SECONDS = 30L

    /** Target local hour for daily precompute (5am device-local). */
    private const val TARGET_HOUR_LOCAL = 5
}
