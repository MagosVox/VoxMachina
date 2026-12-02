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
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.emptyPreferences
import com.voxmachinaaudio.player.persistence.SilentPetitionStore
import com.google.android.gms.tasks.Task
import com.google.android.gms.tasks.TaskCompletionSource
import com.google.android.gms.tasks.Tasks
import com.google.android.play.core.review.ReviewInfo
import com.google.android.play.core.review.ReviewManager
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.onStart
import java.io.IOException

/**
 * Shared test doubles for the Silent Petition suites (Rite of the Silent Petition, G1).
 * Not tests: no TA block applies (`attestation.charter`: TA binds tests, not fixtures).
 */

/** The persisted key the store writes on [SilentPetitionStore.markPetitioned] (mirrors the store's key name). */
internal val PETITIONED_KEY = booleanPreferencesKey("petitioned")

/**
 * A deterministic in-memory [DataStore]: no threads, no files, synchronous suspends, with
 * injectable read/write failures and an ordered [events] log shared with the review fake so a
 * test can assert the global order of request / launch / commit.
 */
internal class InMemoryPreferencesDataStore(
    private val events: MutableList<String> = mutableListOf(),
) : DataStore<Preferences> {
    private val state = MutableStateFlow(emptyPreferences())

    /** How many times a reader has collected [data] (one per `readOnce`). */
    var readCount = 0
        private set
    var readFailure: IOException? = null
    var writeFailure: IOException? = null

    /** When set, every `updateData` suspends until it completes (to cancel a job mid-commit). */
    var writeGate: CompletableDeferred<Unit>? = null

    val current: Preferences get() = state.value
    val isPetitioned: Boolean get() = state.value[PETITIONED_KEY] == true

    override val data: Flow<Preferences> = flow {
        readCount++
        readFailure?.let { throw it }
        emit(state.value)
    }

    override suspend fun updateData(transform: suspend (t: Preferences) -> Preferences): Preferences {
        writeGate?.await()
        writeFailure?.let { throw it }
        val before = state.value
        val after = transform(before)
        state.value = after
        if (before[PETITIONED_KEY] != true && after[PETITIONED_KEY] == true) events += EVENT_COMMIT
        return after
    }

    fun storeView(): SilentPetitionStore = SilentPetitionStore(this)
}

/**
 * A HAND-WRITTEN [ReviewManager] whose request Tasks the test controls. The library's own
 * `FakeReviewManager` completes immediately, which makes any ordering assertion vacuous.
 * [petitionedAtLaunch] captures the persisted flag at the instant `launchReviewFlow` is called.
 */
internal class ControllableReviewManager(
    private val events: MutableList<String>,
    private val validInfo: ReviewInfo,
    private val petitionedProbe: () -> Boolean,
) : ReviewManager {
    val pendingRequests: MutableList<TaskCompletionSource<ReviewInfo>> =
        java.util.concurrent.CopyOnWriteArrayList()

    @Volatile
    var launchCount = 0
        private set

    /** When true, the next request returns an already-cancelled Play Task. */
    @Volatile
    var cancelNextRequest = false
    var petitionedAtLaunch: Boolean? = null
        private set
    var launchedWith: Activity? = null
        private set

    /** When set, `launchReviewFlow` throws it (after logging the call). */
    var launchFailure: RuntimeException? = null

    val requestCount: Int get() = pendingRequests.size

    override fun requestReviewFlow(): Task<ReviewInfo> {
        events += EVENT_REQUEST
        val source = TaskCompletionSource<ReviewInfo>()
        pendingRequests += source
        if (cancelNextRequest) {
            cancelNextRequest = false
            return Tasks.forCanceled()
        }
        return source.task
    }

    override fun launchReviewFlow(activity: Activity, reviewInfo: ReviewInfo): Task<Void> {
        events += EVENT_LAUNCH
        launchCount++
        petitionedAtLaunch = petitionedProbe()
        launchedWith = activity
        launchFailure?.let { throw it }
        return Tasks.forResult(null)
    }

    fun succeedRequest(index: Int = pendingRequests.lastIndex) {
        pendingRequests[index].setResult(validInfo)
    }

    fun failRequest(index: Int = pendingRequests.lastIndex) {
        pendingRequests[index].setException(IOException("no Play"))
    }
}

/** The Sanctum seams as a test sees them: a settable sum, a counted reader, a Room-like ticker. */
internal class SanctumDouble {
    @Volatile var sumMs: Long = 0L
    var readerCalls = 0
        private set
    var tickerSubscriptions = 0
        private set

    private val ticks = MutableSharedFlow<Long>(replay = 1, extraBufferCapacity = 16).also { it.tryEmit(0L) }
    private var tickCounter = 0L

    val reader: suspend () -> Long = {
        readerCalls++
        sumMs
    }

    /** Like Room's `observeChangeTicker`: the current value on subscription, then one per insert. */
    val ticker: Flow<Long> = ticks.onStart { tickerSubscriptions++ }

    /** Simulate a `sanctum_events` insert. */
    fun insertAndTick(newSumMs: Long) {
        sumMs = newSumMs
        ticks.tryEmit(++tickCounter)
    }
}

internal const val EVENT_REQUEST = "request"
internal const val EVENT_LAUNCH = "launch"
internal const val EVENT_COMMIT = "commit"
internal const val ONE_HOUR_MS = 3_600_000L
internal const val FIFTY_HOURS_MS = 50 * ONE_HOUR_MS
