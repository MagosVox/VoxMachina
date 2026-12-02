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

import android.annotation.SuppressLint
import android.content.Context
import android.util.Log
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import com.voxmachinaaudio.player.data.db.AppDatabase
import com.voxmachinaaudio.player.data.rediscovery.Chunk
import com.voxmachinaaudio.player.data.rediscovery.rollups.RollupProvider
import com.voxmachinaaudio.player.data.rediscovery.schedule.PrecomputeOutcome
import com.voxmachinaaudio.player.data.rediscovery.schedule.RediscoveryChunkMaterialize
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId

/**
 * WorkManager [CoroutineWorker] that executes a single chunk-boundary materialization
 * pass for the Augury chunk shelves (chunk_vibe + the_antiphon).
 *
 * **Why this class exists:** it is the production caller of the [RediscoveryChunkMaterialize]
 * orchestrator. Without it chunk-rooted cards would return `MaterializationResult.Absent`
 * forever, because no scheduler would invoke the chunk path.
 *
 * **Boundary-chain pattern:** the worker reads the current chunk
 * via [RollupProvider.hourToChunk] (single source of truth — DO NOT hardcode boundaries
 * here), materializes it, then enqueues itself
 * for the next boundary via [RediscoverySchedulerInitializer.scheduleNextChunkBoundary].
 * On reboot or app restart, the initializer re-anchors the chain via
 * `ExistingWorkPolicy.REPLACE` so a stale enqueued worker (e.g. scheduled before a
 * device timezone change) is replaced with a freshly-computed delay.
 *
 * **Clock-anchor discipline:** `LocalDate.now(ZoneId.systemDefault())`
 * and `System.currentTimeMillis()` are evaluated EXACTLY ONCE at the top of [doWork],
 * propagated to the orchestrator atomically.
 *
 * **Chunk boundaries (canonical per [RollupProvider.hourToChunk]):**
 *  - DAWN 05:00–08:59
 *  - MORNING 09:00–11:59
 *  - DAY 12:00–17:59
 *  - EVENING 18:00–20:59
 *  - LATE 21:00–04:59 (wraps across midnight; single materialization at 21:00 carries
 *    the late-night register through to the next 5am daily precompute, which
 *    re-materializes for the new dayKey).
 *
 * **Retry policy:** [Result.retry] with WorkManager's default backoff (no chunk-specific
 * backoff is declared; the daily worker's EXPONENTIAL/30s is the precedent
 * but chunk timing is hour-scale so a fast-failure linear backoff would be acceptable).
 * Current behavior: default backoff — sufficient for transient DB errors; long backoff
 * misses a chunk window only on persistent failure, which the cold-launch handler
 * catches up on next foreground entry.
 *
 * **Mirrors [RediscoveryDailyPrecomputeWorker]** intentionally — same lifecycle, same
 * clock-anchor discipline, same `AppDatabase.getInstance` access pattern.
 */
public class RediscoveryChunkBoundaryWorker(
    appContext: Context,
    params: WorkerParameters,
) : CoroutineWorker(appContext, params) {

    // Suppression rationale: `result !is Result.Retry` at the self-chain gate (see KDoc
    // ~L138-153) trips Lint's RestrictedApi rule because androidx.work annotates the
    // `Result.Retry` inner class itself as @RestrictTo(LIBRARY_GROUP) — intent is to
    // funnel consumers through the `Result.retry()` factory rather than referencing the
    // class identity. The type-check here IS the intended use: a CoroutineWorker MUST
    // be able to inspect its own return value before re-dispatching, and a class-identity
    // check is the right tool (factory comparison fails — each `Result.retry()` call
    // returns a new instance, so equality comparison is structurally wrong).
    @SuppressLint("RestrictedApi")
    override suspend fun doWork(): Result {
        // Clock-anchor: evaluate ONCE, propagate atomically.
        val today = LocalDate.now(ZoneId.systemDefault())
        val nowMs = System.currentTimeMillis()
        val nowLocal = LocalDateTime.now(ZoneId.systemDefault())
        val currentChunk = RollupProvider.hourToChunk(nowLocal.hour)

        Log.d(
            TAG,
            "Worker starting: today=$today nowMs=$nowMs chunk=$currentChunk " +
                "runAttempt=$runAttemptCount",
        )

        val db = AppDatabase.getInstance(applicationContext)
        val orchestrator = RediscoveryChunkMaterialize(
            sanctumDao = db.sanctumEventDao(),
            songDao = db.songDao(),
            rediscoveryDao = db.rediscoveryDao(),
            rediscoveryDebugDao = db.rediscoveryDebugDao(),
        )

        val result = when (val outcome = orchestrator.materializeChunk(currentChunk, today, nowMs)) {
            is PrecomputeOutcome.Success -> {
                Log.i(
                    TAG,
                    "Chunk materialize success: chunk=$currentChunk dayKey=${outcome.dayKey} " +
                        "materialized=${outcome.materializedCount} hidden=${outcome.hiddenCount} " +
                        "duration=${outcome.durationMs}ms",
                )
                Result.success()
            }
            is PrecomputeOutcome.Retry -> {
                Log.w(TAG, "Chunk materialize retry: ${outcome.cause.message}")
                Result.retry()
            }
            is PrecomputeOutcome.Failure -> {
                Log.e(TAG, "Chunk materialize failure (no retry): ${outcome.cause.message}")
                Result.failure()
            }
        }

        // Self-chain: enqueue next boundary when this run completed cleanly. The chain
        // must continue so future boundaries fire — but only when we are NOT competing
        // with another authoritative scheduling decision WorkManager is already holding
        // for `CHUNK_WORK_NAME` (catch-up dispatch, REPLACE re-anchor, or our own
        // pending retry).
        //
        // Three skip conditions, all the same shape — "another scheduling decision
        // exists; our future-delay REPLACE would overwrite it":
        //
        //  1. **`isStopped == true`**: WorkManager signalled stop, typically because
        //     a REPLACE arrived under the same unique name (e.g., catch-up's immediate
        //     dispatch). With [RediscoveryChunkMaterialize.materializeChunk] now
        //     rethrowing CancellationException, this is normally unreachable under
        //     WorkManager-initiated cancellation; kept as belt-and-braces against
        //     future non-cancellation stop signals.
        //  2. **`result is Result.Retry`**: orchestrator returned a transient failure
        //     and we are asking WorkManager to retry with the WorkRequest's declared
        //     EXPONENTIAL/30s backoff. The retry is already enqueued under the same
        //     unique name; our REPLACE here would cancel it and silently convert every
        //     transient failure into "skip this attempt; wait for next natural boundary."
        //     The retry/backoff policy must remain authoritative.
        //  3. **`result is Result.Failure`** is NOT a skip condition — terminal failure
        //     frees the unique-name slot, and without a self-chain the chunk chain dies
        //     until the next foreground catch-up. We self-chain on Failure so the next
        //     boundary still fires.
        val shouldSelfChain = !isStopped && result !is Result.Retry
        if (shouldSelfChain) {
            RediscoverySchedulerInitializer.scheduleNextChunkBoundary(applicationContext)
        } else {
            val reason = if (isStopped) "isStopped=true" else "result=Retry (WorkManager retry pending)"
            Log.d(TAG, "Skipping self-chain ($reason) — authoritative request retains queue ownership")
        }

        return result
    }

    public companion object {
        private const val TAG = "RediscoveryChunkBoundaryWorker"

        /**
         * Compute the milliseconds delay from [nowLocal] to the next chunk boundary
         * declared by [RollupProvider.hourToChunk]. Boundary hours derived from the
         * canonical table: 5, 9, 12, 18, 21. If [nowLocal] is already past 21:00 the
         * next boundary is tomorrow's 05:00.
         *
         * Public for unit-test access (the boundary-derivation invariant is the
         * load-bearing test surface).
         */
        public fun nextBoundaryDelayMs(nowLocal: LocalDateTime): Long {
            val zone = ZoneId.systemDefault()
            val currentHour = nowLocal.hour
            // Canonical boundary hours (single-source-of-truth via the Chunk enum and
            // RollupProvider.hourToChunk — these literals must match hourToChunk).
            val boundaries = listOf(
                BOUNDARY_DAWN_HOUR,
                BOUNDARY_MORNING_HOUR,
                BOUNDARY_DAY_HOUR,
                BOUNDARY_EVENING_HOUR,
                BOUNDARY_LATE_HOUR,
            )
            // Find first boundary strictly after the current time (hour only — minute is
            // irrelevant because we want the NEXT boundary, not the current one).
            // The predicate must not include `(boundaryHour == currentHour && currentMinute == 0)`, which
            // matches the CURRENT boundary at its exact fire-time and returns 0ms delay, causing
            // a hot self-chain loop. A boundary-fire event means the worker just
            // materialized; the next fire must be the NEXT boundary (strictly >).
            val nextToday = boundaries
                .firstOrNull { boundaryHour -> boundaryHour > currentHour }
            val targetLocal = if (nextToday != null) {
                nowLocal.toLocalDate().atTime(LocalTime.of(nextToday, 0))
            } else {
                // Past 21:00; next boundary is tomorrow's DAWN at 05:00. LATE chunk's
                // row at 21:00 carries through until the next daily precompute at 05:00
                // re-materializes for the new dayKey.
                nowLocal.toLocalDate().plusDays(1).atTime(LocalTime.of(BOUNDARY_DAWN_HOUR, 0))
            }
            val nowEpoch = nowLocal.atZone(zone).toInstant().toEpochMilli()
            val targetEpoch = targetLocal.atZone(zone).toInstant().toEpochMilli()
            return (targetEpoch - nowEpoch).coerceAtLeast(0L)
        }

        // Boundary hours mirror RollupProvider.hourToChunk literally. If hourToChunk
        // ever changes its declared boundaries, these must change in lockstep. Full single-source-of-truth
        // unification (moving the boundaries onto the Chunk enum itself) is out of scope.
        internal const val BOUNDARY_DAWN_HOUR: Int = 5
        internal const val BOUNDARY_MORNING_HOUR: Int = 9
        internal const val BOUNDARY_DAY_HOUR: Int = 12
        internal const val BOUNDARY_EVENING_HOUR: Int = 18
        internal const val BOUNDARY_LATE_HOUR: Int = 21
    }
}
