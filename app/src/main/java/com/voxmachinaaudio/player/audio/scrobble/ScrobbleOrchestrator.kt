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

import android.util.Log
import com.voxmachinaaudio.player.VoxLog
import com.voxmachinaaudio.player.audio.scrobble.db.PendingScrobbleEntity
import com.voxmachinaaudio.player.audio.scrobble.db.ScrobbleDao
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import java.time.Instant
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Coordinates scrobble attestation across the track lifecycle.
 *
 * Receives engine events via [ScrobbleEventListener] and manages a
 * [ScrobbleThresholdTracker] per session. When the threshold is reached the
 * orchestrator dispatches off-thread to: insert a [PendingScrobbleEntity] per
 * target into Room, send a Now Playing update to each [ScrobbleTarget], and
 * optionally enqueue background submission work via [enqueueWork].
 *
 * Hot-path invariants:
 * - [onFramesDelivered] and [onSeek] delegate to the tracker via a @Volatile
 *   reference read — zero allocation, zero I/O.
 * - The tracker reference is written on session start/end (also on the audio
 *   thread); @Volatile is sufficient because writes are single-producer and
 *   hot-path reads only need to observe the latest value.
 *
 * [enqueueWork] defaults to a no-op lambda so the orchestrator can be tested
 * without Android's WorkManager or Context.
 *
 * **Per-server target registration.**
 * [targets] seeds the initial live-target list at construction (Last.fm +
 * ListenBrainz, `PlaybackService` onCreate) — [registerTarget]/[unregisterTarget]
 * mutate it afterward as native-lane servers enroll/unenroll. Backed by
 * [CopyOnWriteArrayList] rather than a plain immutable [List]: copy-on-write
 * gives [dispatchThresholdReached]'s `filter` call snapshot-at-iteration-start
 * semantics for free — a register/unregister racing an in-flight dispatch
 * never mutates the collection that dispatch is iterating — at a cost this
 * class's read pattern (one full-list filter per scrobble-threshold event,
 * not a hot audio-thread path) never notices.
 */
class ScrobbleOrchestrator(
    targets: List<ScrobbleTarget>,
    private val scrobbleDao: ScrobbleDao,
    private val scope: CoroutineScope,
    private val enqueueWork: () -> Unit = {},
    /**
     * Dispatcher used for threshold-callback coroutines. Defaults to [Dispatchers.IO].
     * Injectable for testing: pass [kotlinx.coroutines.test.UnconfinedTestDispatcher]
     * or the test scope's dispatcher to keep coroutines under virtual-time control.
     */
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) : ScrobbleEventListener {

    private val liveTargets = CopyOnWriteArrayList(targets)

    @Volatile
    private var tracker: ScrobbleThresholdTracker? = null

    /**
     * Registers [target] for real-time dispatch. A
     * caller re-registering the same [ScrobbleTarget.serviceId] (a credential
     * edit re-enrollment) must [unregisterTarget] the stale instance FIRST —
     * unlike [com.voxmachinaaudio.player.network.credential.CredentialProviderRegistry.register]'s
     * map-keyed "second call replaces" idiom, this is a plain list append and
     * would otherwise duplicate rather than replace.
     */
    fun registerTarget(target: ScrobbleTarget) {
        liveTargets.add(target)
    }

    /** Removes every registered target whose [ScrobbleTarget.serviceId] equals
     *  [serviceId] — a no-op if none match. */
    fun unregisterTarget(serviceId: String) {
        liveTargets.removeAll { it.serviceId == serviceId }
    }

    override fun onTrackSessionStarted(meta: ScrobbleMetadata?, startedAt: Instant) {
        // Null meta = file-picker source, or a network track whose DIDL lacked
        // artist/title — no scrobble.
        if (meta == null) {
            tracker = null
            return
        }
        // Redundant guard: fromSong() already rejects blank fields, but defend
        // against any caller constructing ScrobbleMetadata directly.
        if (meta.artist.isBlank() || meta.trackTitle.isBlank()) {
            tracker = null
            return
        }
        tracker = ScrobbleThresholdTracker(
            durationMs = meta.durationMs,
            onThresholdReached = { dispatchThresholdReached(meta, startedAt) },
        )
    }

    override fun onTrackSessionEnded() {
        tracker = null
    }

    /**
     * Inline hot-path accumulation. Zero-allocation — reads @Volatile reference
     * and delegates; the tracker itself is zero-allocation on the fast path.
     */
    override fun onFramesDelivered(elapsedMs: Long) {
        tracker?.accumulateMs(elapsedMs)
    }

    /**
     * Inline hot-path seek reset. Zero-allocation.
     */
    override fun onSeek() {
        tracker?.onSeek()
    }

    /**
     * Fired exactly once per session from [ScrobbleThresholdTracker] when the
     * scrobble threshold is crossed. This callback is invoked synchronously on
     * the audio thread; all I/O is dispatched to [scope] on [Dispatchers.IO].
     *
     * Disabled targets are filtered before both the DAO insert and the
     * nowPlaying call. This is the PRIMARY enable-flag gate — disabled targets
     * receive neither a DAO row nor a Now Playing request. Charter §I.2: policy
     * precedes runtime.
     *
     * [ScrobbleTarget.isInterested] joins [ScrobbleTarget.isEnabled] in the SAME
     * pre-filter — a target uninterested in [meta] (the Subsonic target on a
     * null [ScrobbleMetadata.nativeSongId]) is excluded identically, never
     * reaching the DAO insert or nowPlaying call.
     */
    private fun dispatchThresholdReached(meta: ScrobbleMetadata, startedAt: Instant) {
        scope.launch(ioDispatcher) {
            val timestampMs = System.currentTimeMillis()

            // Pre-filter: only act on currently-enabled, currently-interested
            // targets. This is the primary gate — disabled/uninterested targets
            // accumulate no rows (charter §I.2).
            val enabledTargets = liveTargets.filter { it.isEnabled() && it.isInterested(meta) }

            // Persist to offline queue — one row per enabled target so each service
            // can be retried independently by ScrobbleSubmissionWorker.
            for (target in enabledTargets) {
                try {
                    scrobbleDao.insert(
                        PendingScrobbleEntity.fromMetadata(
                            meta = meta,
                            serviceId = target.serviceId,
                            timestampMs = timestampMs,
                        )
                    )
                } catch (e: Exception) {
                    VoxLog.e(TAG, "Failed to insert pending scrobble for ${target.serviceId}", e)
                }
            }

            // Now Playing — best-effort; failure does not abort the loop.
            for (target in enabledTargets) {
                try {
                    target.nowPlaying(meta)
                } catch (e: Exception) {
                    VoxLog.e(TAG, "nowPlaying failed for ${target.serviceId}", e)
                }
            }

            // Signal background worker to drain the offline queue.
            try {
                enqueueWork()
            } catch (e: Exception) {
                VoxLog.e(TAG, "enqueueWork failed", e)
            }
        }
    }

    private companion object {
        private const val TAG = "ScrobbleOrchestrator"
    }
}
