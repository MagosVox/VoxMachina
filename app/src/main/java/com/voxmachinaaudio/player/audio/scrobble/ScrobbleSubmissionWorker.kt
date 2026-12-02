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

package com.voxmachinaaudio.player.audio.scrobble

import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkRequest
import androidx.work.WorkerParameters
import com.voxmachinaaudio.player.audio.scrobble.db.ScrobbleDatabase
import com.voxmachinaaudio.player.audio.scrobble.lastfm.LastFmKeystore
import com.voxmachinaaudio.player.audio.scrobble.listenbrainz.ListenBrainzKeystore
import com.voxmachinaaudio.player.persistence.PlaybackStateStore
import java.util.concurrent.TimeUnit

/**
 * WorkManager worker that dequeues and submits pending scrobble attestations to
 * their target services (Last.fm, ListenBrainz, and
 * enrolled Subsonic servers under the `subsonic:<serverId>` serviceId prefix).
 *
 * The worker accesses the offline queue (Room) and service API clients directly —
 * it does not call [ScrobbleTarget], which is the real-time orchestrator interface.
 *
 * Enqueued with [ExistingWorkPolicy.KEEP] so concurrent threshold fires do not
 * stack workers. WorkManager's [NetworkType.CONNECTED] constraint re-evaluates
 * on connectivity restore — no separate ConnectivityObserver is needed.
 *
 * Auth failures (Last.fm error 9, ListenBrainz HTTP 401, Subsonic code 40) cause
 * the worker to return [Result.failure], halting retries until the user
 * re-authenticates.
 *
 * **Worker posture:**
 * - Enabled + authenticated → submit, delete on success.
 * - Enabled + unauthenticated (null session key / token) → skip, preserve rows.
 * - Disabled + authenticated → skip, preserve rows (defense-in-depth; orchestrator
 *   primary gate prevents accumulation while disabled; stale-@Volatile-cache edge
 *   case handled here).
 * - Disabled + unauthenticated → skip, preserve rows.
 * The invariant: disabling or signing out NEVER erases history. Only successful
 * submission erases.
 *
 * **`doWork` is a one-line delegator to [ScrobbleSubmissionPass.run].**
 * Every real
 * decision (dispatch resolution, per-service submit/skip/dead-letter) lives in
 * [ScrobbleSubmissionPass], which is directly unit-testable without a
 * [WorkerParameters] or [androidx.work.testing] dependency — see that object's
 * own class KDoc.
 */
class ScrobbleSubmissionWorker(
    appContext: Context,
    params: WorkerParameters,
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        val dao = ScrobbleDatabase.getInstance(applicationContext).scrobbleDao()
        val stateStore = PlaybackStateStore(applicationContext)

        val outcome = ScrobbleSubmissionPass.run(
            context = applicationContext,
            dao = dao,
            stateStore = stateStore,
            loadLastFmSessionKey = { LastFmKeystore.loadSessionKey(applicationContext) },
            loadListenBrainzToken = { ListenBrainzKeystore.loadToken(applicationContext) },
        )

        return when (outcome) {
            ScrobbleSubmissionPass.Outcome.Success -> Result.success()
            ScrobbleSubmissionPass.Outcome.Retry -> Result.retry()
            ScrobbleSubmissionPass.Outcome.AuthFailure -> Result.failure()
        }
    }

    companion object {
        const val WORK_NAME = "scrobble_submit"

        fun constraints(): Constraints = Constraints.Builder()
            .setRequiredNetworkType(NetworkType.CONNECTED)
            .build()

        fun enqueue(context: Context) {
            val request = OneTimeWorkRequestBuilder<ScrobbleSubmissionWorker>()
                .setConstraints(constraints())
                .setBackoffCriteria(
                    BackoffPolicy.EXPONENTIAL,
                    WorkRequest.MIN_BACKOFF_MILLIS,
                    TimeUnit.MILLISECONDS,
                )
                .build()
            WorkManager.getInstance(context)
                .enqueueUniqueWork(WORK_NAME, ExistingWorkPolicy.KEEP, request)
        }
    }
}
