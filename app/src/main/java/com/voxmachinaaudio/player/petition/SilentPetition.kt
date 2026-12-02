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

package com.voxmachinaaudio.player.petition

import android.app.Activity
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.annotation.VisibleForTesting
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.voxmachinaaudio.player.data.db.sanctum.SanctumEventDao
import com.voxmachinaaudio.player.persistence.SilentPetitionStore
import com.google.android.gms.tasks.Task
import com.google.android.play.core.review.ReviewManager
import com.google.android.play.core.review.ReviewManagerFactory
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.io.IOException
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * The pure threshold. One hour of the Sanctum's
 * audible playback, counted from this version's baseline.
 * The shape is [com.voxmachinaaudio.player.data.rediscovery.threshold.AuguryThresholdGate]'s:
 * a pure predicate, no side effects, the literal kept in one place.
 */
object SilentPetitionGate {
    /** One hour of cumulative audible playback, in milliseconds. */
    const val THRESHOLD_MS: Long = 3_600_000L

    /** True once [audibleMs] has grown by at least one hour beyond [baselineMs] (inclusive). */
    fun hasCrossed(audibleMs: Long, baselineMs: Long): Boolean = audibleMs - baselineMs >= THRESHOLD_MS
}

/**
 * The Engine never utters the ask; Google Play does, once,
 * in its own card.
 *
 * Installed by ONE line in `MainActivity.onCreate`. Per RESUMED entry of that Activity
 * ([install]), [runOnce] performs, in this order and no other:
 *
 *  1. read the store once — petitioned → end (a petitioned install subscribes to nothing
 *     and reads no Sanctum sum, for the life of the install);
 *  2. record the baseline if absent (awaited; a failure ends the evaluation, armed);
 *  3. per Sanctum change tick, read the audible sum; below baseline + one hour → keep waiting;
 *  4. claim the process-static [LATCH] (one atomic claim at the launch decision);
 *  5. request the review flow — failure or cancellation releases the latch, stays armed;
 *  6. if the Activity is no longer RESUMED release the latch (armed); else call
 *     `launchReviewFlow` — not awaited, nothing read back, no reference held past the call;
 *  7. persist the petitioned flag, awaited, in a non-cancellable block, AFTER the call.
 *
 * **Ordering is launch → commit **, so the review prompt
 * is never swallowed by process death or killing: a death or cancellation
 * between the call and the commit leaves the flag unset and the petition re-asks next process.
 * A swallowed petition is the failure that must not happen; a vanishingly rare second card
 * is the accepted one. Never-swallow outranks never-twice.
 *
 * **Activity reference — documented exception** to `ThresholdVerdict`'s application-context
 * convention: the Activity reaches exactly ONE Play call, `launchReviewFlow`, as its required
 * argument, and is held nowhere past it. The [ReviewManager] itself is built from the
 * application context ([install]'s coroutine is bound to the Activity's own lifecycleScope and
 * ends with the Activity).
 *
 * Google's rules that bind this file: no question or prompt before or while presenting the
 * card; no overlay; no call-to-action may trigger the API; the API reports nothing back.
 *
 * @param store the install-scoped facts (petitioned, baseline).
 * @param audibleMsReader the Sanctum's lifetime audible total (`sumAllAudibleDurationMsUnion`).
 * @param ticker the Sanctum change ticker (`observeChangeTicker`); every value is a trigger,
 *  its content is ignored.
 * @param reviewManagerFactory builds the Play [ReviewManager] for the Activity.
 */
class SilentPetition(
    private val store: SilentPetitionStore,
    private val audibleMsReader: suspend () -> Long,
    private val ticker: Flow<Long>,
    private val reviewManagerFactory: (Activity) -> ReviewManager,
) {
    /**
     * Arm the petition for [activity]'s lifetime: an evaluation runs on every entry to
     * RESUMED and is cancelled on every exit from it. Nothing is evaluated, requested or
     * launched below RESUMED.
     */
    fun install(activity: ComponentActivity) {
        activity.lifecycleScope.launch {
            activity.repeatOnLifecycle(Lifecycle.State.RESUMED) { runOnce(activity) }
        }
    }

    /**
     * One evaluation (steps 1–7 of the class KDoc). Any non-cancellation failure that is not
     * given a named direction below ends the evaluation armed and is logged at debug — a
     * silent petition never crashes the Engine (`ThresholdVerdict`'s failure posture).
     *
     * **Exception to "armed":** a failure of the step-7 commit AFTER the launch call — an
     * [IOException] (caught in step 7) or any other type (caught here) — leaves the flag unset
     * and the latch HELD for this process: the petition re-asks next process, never in this one.
     */
    internal suspend fun runOnce(activity: ComponentActivity) {
        try {
            evaluate(activity)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.d(TAG, "petition evaluation ended on a failure; stays armed", e)
        }
    }

    private suspend fun evaluate(activity: ComponentActivity) {
        // 1. Hydrated by construction; a petitioned install subscribes to nothing.
        val state = store.readOnce()
        if (state.petitioned) return

        // 2. Baseline : written once, awaited; a throwing write ends the evaluation.
        //    Two evaluations racing here both read a sum; the store keeps the first write and
        //    the loser proceeds on its own (later, higher) reading — a delay of the card only.
        val baselineMs = state.baselineMs ?: audibleMsReader().also { store.writeBaseline(it) }

        // 3. Wait for the first change tick whose audible sum has crossed baseline + one hour.
        ticker.map { audibleMsReader() }.first { SilentPetitionGate.hasCrossed(it, baselineMs) }

        // 4. One atomic claim at the launch decision.
        if (!LATCH.compareAndSet(false, true)) return

        // 5. Request the flow; failure or cancellation releases the claim and stays armed.
        val reviewManager: ReviewManager
        val reviewInfo = try {
            reviewManager = reviewManagerFactory(activity)
            reviewManager.requestReviewFlow().await()
        } catch (e: Exception) {
            LATCH.set(false)
            if (e is CancellationException) throw e
            Log.d(TAG, "requestReviewFlow failed; stays armed", e)
            return
        }

        // 6. Launch only while RESUMED; the call returns a Task at once, which is not awaited.
        if (!activity.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) {
            LATCH.set(false)
            return
        }
        try {
            reviewManager.launchReviewFlow(activity, reviewInfo)
        } catch (e: Exception) {
            LATCH.set(false)
            Log.d(TAG, "launchReviewFlow threw before presenting; stays armed", e)
            return
        }

        // 7. Commit AFTER the call. An edit failure leaves the flag unset and the latch
        // held: re-ask next process, never in this one.
        try {
            withContext(NonCancellable) { store.markPetitioned() }
        } catch (e: IOException) {
            Log.d(TAG, "markPetitioned failed after launch; will re-ask next process", e)
        }
    }

    companion object {
        private const val TAG = "SilentPetition"

        /** Process-static claim on the launch decision — survives `singleTask` finish/recreate
         *  within one process. Claimed at the launch decision (step 4); released on the three
         *  pre-launch failure paths (request failure/cancellation, Activity below RESUMED,
         *  `launchReviewFlow` throwing); HELD for the rest of the process once a launch call
         *  has been made; reset for tests only, by [resetLatchForTest]. */
        private val LATCH = AtomicBoolean(false)

        /** Test-only: simulate a fresh process (the latch is process-static). */
        @VisibleForTesting
        fun resetLatchForTest() {
            LATCH.set(false)
        }

        /** The production wiring: the Sanctum's own counter and ticker, Play's real manager. */
        fun install(activity: ComponentActivity, dao: SanctumEventDao, store: SilentPetitionStore) {
            SilentPetition(
                store = store,
                audibleMsReader = dao::sumAllAudibleDurationMsUnion,
                ticker = dao.observeChangeTicker(),
                reviewManagerFactory = { ReviewManagerFactory.create(it.applicationContext) },
            ).install(activity)
        }
    }
}

private val DirectExecutor = Executor { it.run() }

/**
 * Minimal Play-[Task] to coroutine bridge (no `kotlinx-coroutines-play-services` in the tree).
 * Cancelling the awaiting coroutine abandons the Task's result; a cancelled or failed Task
 * resumes with an exception (never a [CancellationException], which would be mistaken for the
 * awaiting coroutine's own cancellation). The Task API cannot detach a listener, so an
 * abandoned Task keeps this listener until it completes; the retained frame is bounded by the
 * Task's own life and resumes nothing (a first resume after cancellation is ignored).
 */
private suspend fun <T> Task<T>.await(): T = suspendCancellableCoroutine { cont ->
    addOnCompleteListener(DirectExecutor) { task ->
        val failure = task.exception
        when {
            task.isCanceled -> cont.resumeWithException(IOException("Play task cancelled"))
            failure != null -> cont.resumeWithException(failure)
            else -> cont.resume(task.result)
        }
    }
}
