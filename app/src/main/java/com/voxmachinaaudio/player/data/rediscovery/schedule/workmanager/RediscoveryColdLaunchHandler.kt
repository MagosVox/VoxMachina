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
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import com.voxmachinaaudio.player.data.db.AppDatabase
import com.voxmachinaaudio.player.data.rediscovery.AuguryShelfSlugs
import com.voxmachinaaudio.player.data.rediscovery.Chunk
import com.voxmachinaaudio.player.data.rediscovery.rollups.RollupProvider
import kotlinx.coroutines.flow.first
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import java.util.concurrent.TimeUnit

/**
 * Cold-launch guard for the Rediscovery Augury daily precompute.
 *
 * **Called from `MainActivity.onCreate` / `onResume`.**
 *
 * Detects when the device-local dayKey has advanced without a completed precompute
 * (WorkManager missed 5am due to Doze mode, device offline, or battery restrictions)
 * and fires an immediate [OneTimeWorkRequest].
 *
 * **Stale-yesterday-while-recomputing:** when [checkAndPrecomputeIfMissed] returns
 * true, the daily precompute has been triggered but has not completed. The UI read path
 * ([RediscoveryMaterializationReader]) will return yesterday's materialization as
 * [MaterializationResult.Stale] (the sealed-subtype identity signals staleness; there is
 * no `staleFlag` field) until the
 * new precompute completes and replaces the row atomically. No partial render across
 * stale/fresh boundary.
 *
 * **First launch:** when `lastPrecomputeDayKey` is null (precompute has never run),
 * returns true and triggers precompute — this handles first-install and device-restore.
 *
 * **Idempotency:** [ExistingWorkPolicy.KEEP] is used so concurrent foreground re-entries
 * (e.g. rapid onResume/onPause cycles) do not stack workers.
 *
 * **Chunk catch-up:** [checkAndCatchUpMissedChunk] checks
 * whether the current chunk has a fresh `shelf_materializations` row for the chunk_vibe
 * slug; if absent or stale (older than the chunk-start instant), enqueues a
 * [RediscoveryChunkBoundaryWorker] one-shot to catch up. Truth source is the row's
 * own `materializedAtMs` — no parallel preference key.
 *
 * **Prune one-shot:** [maybeRunPruneOnce] executes
 * `RediscoveryDao.pruneDuplicateAppearances()` once per device install, gated by the
 * [RediscoveryPreferenceStore.witnessedWirePruneCompleted] flag. Cleans duplicate rows left by
 * earlier builds that would otherwise sour the fatigue ledger.
 */
public object RediscoveryColdLaunchHandler {

    /**
     * Check whether a daily precompute is needed and, if so, trigger it.
     *
     * [context]: activity or application context — pinned to applicationContext internally.
     * [today]: device-local [LocalDate] established at call site (determinism principle —
     *   caller supplies the clock anchor, not this handler).
     *
     * Returns true if precompute was triggered (dayKey advanced or first launch);
     * false if today's precompute is already recorded as complete.
     */
    public suspend fun checkAndPrecomputeIfMissed(
        context: Context,
        today: LocalDate,
    ): Boolean {
        val appContext = context.applicationContext
        val prefStore = RediscoveryPreferenceStore.from(appContext)
        val lastDayKey = prefStore.lastPrecomputeDayKey.first()
        val todayKey = today.toString()

        if (lastDayKey == todayKey) {
            Log.d(TAG, "Cold-launch check: today=$todayKey already precomputed — skipping")
            return false
        }

        Log.i(TAG, "Cold-launch check: today=$todayKey lastPrecompute=${lastDayKey ?: "never"} " +
            "— triggering immediate precompute")

        val request = OneTimeWorkRequestBuilder<RediscoveryDailyPrecomputeWorker>()
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, BACKOFF_INITIAL_SECONDS, TimeUnit.SECONDS)
            .build()

        WorkManager.getInstance(appContext)
            .enqueueUniqueWork(WORK_NAME_CATCH_UP, ExistingWorkPolicy.KEEP, request)

        return true
    }

    /**
     * Check whether the current chunk's `shelf_materializations`
     * row is fresh; if absent or older than the current chunk-start instant, enqueue a
     * [RediscoveryChunkBoundaryWorker] to catch up. Returns true if a catch-up was
     * triggered.
     *
     * **Truth source:** `shelf_materializations` row for
     * `(chunk_vibe, today, currentChunk.name)`. The_antiphon catch-up rides the same
     * worker dispatch — the chunk worker materializes BOTH chunk_vibe AND the_antiphon
     * in a single pass per [RediscoveryChunkMaterialize.materializeChunk] internal loop.
     *
     * **Catch-up predicate:**
     *  - Row absent → catch up (chunk has never been materialized today).
     *  - Row present but `materializedAtMs < chunkStartInstantMs` → catch up
     *    (yesterday's-chunk row leaked across midnight, or stale-pre-boundary row).
     *  - Row present and fresh → no-op.
     */
    public suspend fun checkAndCatchUpMissedChunk(
        context: Context,
        today: LocalDate,
        nowMs: Long,
    ): Boolean {
        val appContext = context.applicationContext
        val nowLocal = LocalDateTime.now(ZoneId.systemDefault())
        val currentChunk = RollupProvider.hourToChunk(nowLocal.hour)
        val chunkKey = currentChunk.name
        val dayKey = today.toString()

        val db = AppDatabase.getInstance(appContext)
        val row = db.rediscoveryDao().getMaterialization(
            slug = AuguryShelfSlugs.CHUNK_VIBE,
            dayKey = dayKey,
            chunk = chunkKey,
        )

        val effectiveChunkStartMs = effectiveChunkStartMs(currentChunk, nowLocal)
        val needsCatchUp = row == null || row.materializedAtMs < effectiveChunkStartMs

        if (!needsCatchUp) {
            Log.d(
                TAG,
                "Chunk catch-up check: today=$dayKey chunk=$chunkKey row fresh " +
                    "(materializedAtMs=${row?.materializedAtMs} >= effectiveChunkStartMs=$effectiveChunkStartMs) — skipping",
            )
            return false
        }

        Log.i(
            TAG,
            "Chunk catch-up: today=$dayKey chunk=$chunkKey " +
                "row=${if (row == null) "absent" else "stale@${row.materializedAtMs}"} " +
                "effectiveChunkStartMs=$effectiveChunkStartMs — enqueuing boundary worker",
        )

        val request = OneTimeWorkRequestBuilder<RediscoveryChunkBoundaryWorker>()
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, BACKOFF_INITIAL_SECONDS, TimeUnit.SECONDS)
            .build()

        // Consolidated to CHUNK_WORK_NAME with REPLACE, the same unique name as
        // scheduleNextChunkBoundary: catch-up and boundary-chain compete on one key, so a
        // separate name would give the two enqueuers no mutual exclusion. REPLACE ensures
        // the freshly-computed catch-up request wins, and when it self-chains via
        // scheduleNextChunkBoundary the steady-state chain is restored identically.
        WorkManager.getInstance(appContext)
            .enqueueUniqueWork(
                RediscoverySchedulerInitializer.CHUNK_WORK_NAME,
                ExistingWorkPolicy.REPLACE,
                request,
            )

        return true
    }

    /**
     * One-shot — run [com.voxmachinaaudio.player.data.rediscovery.db.RediscoveryDao.pruneDuplicateAppearances]
     * exactly once per device install, gated by
     * [RediscoveryPreferenceStore.witnessedWirePruneCompleted]. Cleans duplicate appearance rows
     * left by earlier builds that would otherwise inflate the fatigue ledger.
     *
     * Logs the deleted row count for visibility. Idempotent: subsequent cold launches
     * skip the no-op DELETE.
     */
    public suspend fun maybeRunPruneOnce(context: Context): Int {
        val appContext = context.applicationContext
        val prefStore = RediscoveryPreferenceStore.from(appContext)
        if (prefStore.witnessedWirePruneCompleted.first()) {
            return 0
        }
        val db = AppDatabase.getInstance(appContext)
        val deletedCount = db.rediscoveryDao().pruneDuplicateAppearances()
        Log.i(
            TAG,
            "Prune one-shot: deleted $deletedCount duplicate " +
                "shelf_appearances rows (gated by witnessedWirePruneCompleted flag)",
        )
        prefStore.setWitnessedWirePruneCompleted()
        return deletedCount
    }

    /**
     * Epoch-millis instant of the current chunk's start, with the LATE-across-midnight
     * adjustment baked in: when `nowLocal.hour` is in `[00:00, 04:59]` (still inside the
     * LATE chunk that began at yesterday's 21:00), the chunk-start is backed to
     * yesterday's 21:00 so the freshness comparison against `materializedAtMs` does
     * not false-positive a catch-up for a row that was lawfully materialized last night.
     */
    private fun effectiveChunkStartMs(currentChunk: Chunk, nowLocal: LocalDateTime): Long {
        val zone = ZoneId.systemDefault()
        val chunkStartLocal = nowLocal.toLocalDate().atTime(currentChunkStartHour(currentChunk), 0)
        val wrapsAcrossMidnight = currentChunk == Chunk.LATE &&
            nowLocal.hour < RediscoveryChunkBoundaryWorker.BOUNDARY_DAWN_HOUR
        val effectiveLocal = if (wrapsAcrossMidnight) chunkStartLocal.minusDays(1) else chunkStartLocal
        return effectiveLocal.atZone(zone).toInstant().toEpochMilli()
    }

    private fun currentChunkStartHour(chunk: Chunk): Int = when (chunk) {
        Chunk.DAWN -> RediscoveryChunkBoundaryWorker.BOUNDARY_DAWN_HOUR
        Chunk.MORNING -> RediscoveryChunkBoundaryWorker.BOUNDARY_MORNING_HOUR
        Chunk.DAY -> RediscoveryChunkBoundaryWorker.BOUNDARY_DAY_HOUR
        Chunk.EVENING -> RediscoveryChunkBoundaryWorker.BOUNDARY_EVENING_HOUR
        Chunk.LATE -> RediscoveryChunkBoundaryWorker.BOUNDARY_LATE_HOUR
    }

    private const val TAG = "RediscoveryColdLaunchHandler"

    /** Work name for the catch-up one-shot — distinct from the periodic job name. */
    private const val WORK_NAME_CATCH_UP = "rediscovery_catch_up_precompute"

    /** Initial backoff on retry: 30 seconds. */
    private const val BACKOFF_INITIAL_SECONDS = 30L
}
