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

// Queue worker analogous to engine's QueueEventBridge, built lean.
// Consumes HereticalQueueSource (injection, not engine.queue.QueueManager directly).
// Zero engine.* or audio.* imports.
package com.voxmachinaaudio.player.heretical

import android.util.Log
import com.voxmachinaaudio.player.common.FidelityPolicy
import com.voxmachinaaudio.player.heretical.route.HereticalRouteSelection
import com.voxmachinaaudio.player.heretical.session.HereticalJoin
import com.voxmachinaaudio.player.heretical.session.HereticalSessionFactory
import com.voxmachinaaudio.player.heretical.session.HereticalSessionFactory.CreateResult
// WaywardCredit must be derived from policy BEFORE create().
import com.voxmachinaaudio.player.heretical.WaywardCredit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.first

/**
 * Queue worker for the heretical pipeline.
 *
 * Drives track-to-track progression: when the active session completes, advances
 * [HereticalQueueSource] and starts the next session via [HereticalSessionFactory].
 *
 * ## Injection
 *
 * [queueSource] is the injected [HereticalQueueSource] — the contamination sever for
 * `engine.queue.QueueManager`. The service feeds this from `QueueManager` at the
 * injection site. [sessionFactory] is the injected [HereticalSessionFactory].
 *
 * ## Session dispatch
 *
 * [startTrack] is called to begin playback of [HereticalQueueSource.currentTrackUri].
 * It delegates session construction to [HereticalSessionFactory.create], then hands the
 * resulting [HereticalStreamingSession] to [HereticalLifecycleManager.launchSession].
 *
 * On session completion ([HereticalPipelineEvent.SessionCompleted]), the worker consults
 * [HereticalQueueSource.hasNext]; if false ([RepeatMode.OFF] at end-of-queue) it stops;
 * if true it calls [HereticalQueueSource.advance] and starts the next track.
 *
 * ## Probe at native rate
 *
 * [targetFrames] for the session is always the unknown ceiling ([UNKNOWN_DURATION_FRAMES]),
 * a lean, probe-free approach: the session terminates naturally when the source
 * exhausts, and no length bounds content.
 */
internal class HereticalQueueWorker(
    private val scope: CoroutineScope,
    private val queueSource: HereticalQueueSource,
    private val sessionFactory: HereticalSessionFactory,
    private val lifecycleManager: HereticalLifecycleManager,
    private val btRoutePreferencesFlow: kotlinx.coroutines.flow.Flow<HereticalRouteSelection>,
    /**
     * Returns the current fidelity policy for this session. Called at session-start time to
     * pass [FidelityPolicy.PENITENT] vs [FidelityPolicy.HERETICAL] into [HereticalSessionFactory.create].
     *
     * Injected as a lambda so the worker stays pure of any direct service dependency.
     * Default: [FidelityPolicy.HERETICAL] (safe for test contexts).
     */
    private val getPolicy: () -> FidelityPolicy = { FidelityPolicy.HERETICAL },
    /** The queue's next entry, for running one song into the next; null when nothing follows. */
    private val readNextTrack: () -> com.voxmachinaaudio.player.heretical.session.HereticalNextTrack? = { null },
) {

    private companion object {
        private const val TAG = "HereticalQueueWorker"
        /** The content target of every session: the unknown ceiling (a track ends when its source ends). */
        private const val UNKNOWN_DURATION_FRAMES = Long.MAX_VALUE / 2
    }

    @Volatile
    private var suppressNextAutoAdvanceForRouteDisconnect: Boolean = false

    private val buildLock = Any()

    /** The one build in flight (or the last one). Guarded by [buildLock]. */
    private var build: Job? = null

    /**
     * The ONE owner of the session build, as USB's `engine/session/SessionCreationDispatcher.kt` (the creation launch, ~1731-1745) cancels the prior creation and joins it before the next begins (one build in flight, the prior one ended before
     * the next begins). Every path that builds a session (play, seek and rebuild restarts, natural advance, previous) comes through here: the prior build is
     * cancelled at once, and the new one starts only after the prior has ended, so two creates never overlap and a superseded one never writes the stamp or
     * launches a session after its successor began. The build runs on [scope], never as a child of a session job, so ending a build never cancels the session
     * job that is calling [advanceOrStop].
     *
     * Cancellation is cooperative: a create in progress ends at its next suspension point (the factory owns nothing at any cancellable one). A build that is
     * cancelled by the time its create returns releases what the create built, in place, and never launches a session, writes a row or emits an event (as USB's
     * creation, superseded after it was built, releases its payload and never reaches the session lifecycle manager). The hand-off to the lifecycle manager is
     * non-cancellable, so a cancel never strands an open session; a cancel landing after the hand-off began is the successor's to handle, through its own
     * `launchSession` → `stopActiveSession`.
     */
    private fun launchBuild(block: suspend () -> Unit): Job = synchronized(buildLock) {
        val prior = build
        prior?.cancel()
        scope.launch(Dispatchers.IO, start = CoroutineStart.ATOMIC) {
            // Wait for the whole chain behind us even if we are cancelled meanwhile (stop() joins only the latest build).
            withContext(NonCancellable) { prior?.join() }
            ensureActive()
            block()
        }.also { build = it }
    }

    /** Launch the build of the current track on [scope] (see [launchBuild]); [HereticalPipeline.play] and a natural advance both start here. */
    internal fun launchStartTrack(
        routeSelection: HereticalRouteSelection,
        outputSampleRateHz: Int,
        seekFramePosition: Long = 0L,
        onEvent: (HereticalPipelineEvent) -> Unit,
    ) {
        // Taken here, before the build, so a build cancelled early cannot leave it for a later song.
        val skipJoin = lifecycleManager.takeSkipJoin()
        launchBuild { startTrack(routeSelection, outputSampleRateHz, seekFramePosition, onEvent, skipJoin) }
    }

    /** Cancel the build in flight and wait until it has ended (and so everything it handed over is owned by the lifecycle manager). */
    private suspend fun endBuild() {
        val prior = synchronized(buildLock) { build?.also { it.cancel() } }
        prior?.join()
    }

    /**
     * Start playback of the currently loaded track from [queueSource].
     *
     * Reads [HereticalQueueSource.currentTrackUri], takes the unknown ceiling as the content target,
     * constructs a session via [HereticalSessionFactory.create], and launches it.
     *
     * Dispatches [HereticalPipelineEvent.SessionRejected] through [onEvent] if route resolution
     * or source construction fails.
     *
     * Suspend so [HereticalLifecycleManager.launchSession] (which is now suspend and
     * awaits prior-session teardown) can be called without blocking a non-suspend callsite.
     * Private: it runs only as the body of the build [launchBuild] owns (reached through [launchStartTrack]), so no caller can bypass the one owner.
     *
     * @param routeSelection The current route selection (from BtRoutePreferences).
     *   A [HereticalRouteSelection] (not a nullable Pair) so the concrete
     *   route selection propagates through play()→startTrack()→create() with no Unset ambiguity.
     * @param outputSampleRateHz The output codec sample rate (from the resolved route format).
     *   Used to convert durationMs → frames. If unknown, pass 48000 as a safe default.
     * @param seekFramePosition Frame offset from track start at which playback begins.
     *   0 = beginning (default). Non-zero on seek-via-restart; passed through to
     *   [HereticalSessionFactory.create] so the source is seeked before the first read.
     * @param onEvent Callback for pipeline events emitted during this session's lifetime.
     */
    private suspend fun startTrack(
        routeSelection: HereticalRouteSelection,
        outputSampleRateHz: Int,
        seekFramePosition: Long = 0L,
        onEvent: (HereticalPipelineEvent) -> Unit,
        skipJoin: Boolean = false,
    ) {
        val uri = queueSource.currentTrackUri
        if (uri == null) {
            // A build cancelled by now is silent, as a superseded rejection is: SessionEmpty resets the successor's controller to Idle.
            if (!currentCoroutineContext().isActive) return
            // An empty queue is NOT a rejection — session
            // creation is never attempted. Emit the benign SessionEmpty so no H02
            // error banner surfaces on the player screen (empty-state flip).
            Log.i(TAG, "startTrack: no current track in queue — empty queue, nothing to play")
            onEvent(HereticalPipelineEvent.SessionEmpty)
            return
        }

        // Read before the create, so a join knows which entry its first song is.
        val entryId = queueSource.currentEntryId

        // The content target is always the unknown ceiling: a track ends only when
        // its source ends; no length, stored or declared, bounds what is played.
        val targetFrames = UNKNOWN_DURATION_FRAMES

        Log.d(TAG, "startTrack: uri=$uri targetFrames=$targetFrames")

        // Derive WaywardCredit from the policy BEFORE create() so the same
        // credit value is threaded into launchSession / launchAAudioSession. The credit is
        // total-and-exclusive: PENITENT sessions emit only penitent_* rows; HERETICAL only heretical_*.
        val policy = getPolicy()
        val credit = if (policy == FidelityPolicy.PENITENT) WaywardCredit.PENITENT else WaywardCredit.HERETICAL
        val result = sessionFactory.create(
            targetFrames      = targetFrames,
            routeSelection    = routeSelection,
            seekFramePosition = seekFramePosition,
            policy            = policy, // Use the already-captured policy (credit derived from same)
        )

        // The create's result is owned by NOTHING yet. The hand-off is non-cancellable (a cancel can never strand an open session), and whether this build was
        // superseded is decided ONCE, here, immediately before it (the build's own Job: inside NonCancellable the current Job is always active). A superseded
        // build releases the result in place and never reaches the lifecycle manager; a cancel after this read is the successor's `launchSession` →
        // `stopActiveSession` to handle, as for any live session.
        val buildJob = currentCoroutineContext()[Job]!!
        withContext(NonCancellable) {
        if (!buildJob.isActive) {
            releaseSuperseded(result)
            return@withContext
        }
        when (result) {
            is CreateResult.Rejected -> {
                Log.w(TAG, "startTrack: session rejected — ${result.reason.displayMessage}")
                onEvent(HereticalPipelineEvent.SessionRejected(result.reason.displayMessage))
            }
            // AAudio EXCLUSIVE session constructed and launched via lifecycle manager.
            is CreateResult.SuccessAAudio -> {
                Log.i(TAG, "startTrack: AAudio EXCLUSIVE session launching — " +
                    "sampleRateHz=${result.session.sampleRateHz} framesPerBurst=${result.session.framesPerBurst}")
                lifecycleManager.launchAAudioSession(result.session, credit) { event ->
                    if (event is HereticalPipelineEvent.SessionCompleted) {
                        Log.d(TAG, "startTrack (AAudio): session completed — advancing queue")
                        advanceOrStop(
                            routeSelection = routeSelection,
                            outputSampleRateHz = outputSampleRateHz,
                            onEvent = onEvent,
                        )
                    }
                    onEvent(event)
                }
            }
            // Native DSD session via AudioTrack ENCODING_DSD.
            is CreateResult.SuccessDsd -> {
                Log.i(TAG, "startTrack: native DSD session launching — " +
                    "sampleRateHz=${result.session.sampleRateHz} bitClockHz=${result.session.bitClockHz}")
                lifecycleManager.launchDsdSession(result.session, credit) { event ->
                    if (event is HereticalPipelineEvent.SessionCompleted) {
                        Log.d(TAG, "startTrack (DSD): session completed — advancing queue")
                        advanceOrStop(
                            routeSelection = routeSelection,
                            outputSampleRateHz = outputSampleRateHz,
                            onEvent = onEvent,
                        )
                    }
                    onEvent(event)
                }
            }
            is CreateResult.Success -> {
                val session = result.session
                session.join = session.joinSeat?.takeUnless { skipJoin }?.let { seat ->
                    HereticalJoin(
                        seat = seat,
                        first = session.heard.record,
                        entryId = entryId,
                        queue = queueSource,
                        readNextTrack = readNextTrack,
                        mayJoin = { !suppressNextAutoAdvanceForRouteDisconnect && getPolicy() == FidelityPolicy.HERETICAL },
                        scope = scope,
                        sampleRateHz = session.sampleRateHz,
                    )
                }
                lifecycleManager.launchSession(session, credit) { event ->
                    // On natural completion, advance the queue and start the next track.
                    // startTrack is now suspend; launch it on scope so the non-suspend
                    // onComplete lambda can trigger the next session without blocking.
                    // launchSession itself awaits stopActiveSession before opening the new session,
                    // guaranteeing single-session invariant across natural track advances.
                    if (event is HereticalPipelineEvent.SessionCompleted) {
                        Log.d(TAG, "startTrack: session completed — advancing queue")
                        advanceOrStop(
                            routeSelection = routeSelection,
                            outputSampleRateHz = outputSampleRateHz,
                            onEvent = onEvent,
                        )
                    }
                    onEvent(event)
                }
            }
        }
        }
    }

    /**
     * The one release path for a build superseded after its create returned: free what the create opened, in place, on this build's IO
     * thread. Nothing reaches the lifecycle manager, so no row, no snapshot, no controller change and no sink is ever opened for a track never heard. A
     * rejection owns nothing and emits nothing (it must not reset the successor's controller).
     *
     * The AudioTrack and DSD sessions are stopped and then `start()`ed inline: a session stopped before it starts runs only its `finally` release (sink,
     * source, wake lock). The AAudio session is `close()`d, which exists for exactly "start never called".
     */
    private fun releaseSuperseded(result: CreateResult) {
        Log.d(TAG, "startTrack: superseded before the hand-off — releasing the built session in place")
        when (result) {
            is CreateResult.Rejected -> Unit
            is CreateResult.SuccessAAudio -> result.session.close()
            is CreateResult.SuccessDsd -> result.session.run { stop(); start() }
            is CreateResult.Success -> result.session.run { stop(); start() }
        }
    }

    /**
     * Shared completion handler for both AAudio and AudioTrack paths.
     *
     * Consults [HereticalQueueSource.hasNext] **before** advancing. If there is no next
     * track (RepeatMode.OFF at end-of-queue), the session stops and no new session is
     * started. If there is a next track (mid-queue, RepeatMode.ONE, or RepeatMode.ALL
     * wrap), advances and launches the next session on [Dispatchers.IO].
     *
     * Extracting this single helper eliminates the copy-paste duplication between the
     * AAudio and AudioTrack completion paths — the previous duplication allowed them to
     * drift. All stop/advance behavior
     * now lives here.
     *
     * RepeatMode.OFF at end → hasNext() false → stop (no restart).
     * RepeatMode.ONE       → hasNext() true  → advance() (no-op for ONE) → replay current.
     * RepeatMode.ALL       → hasNext() true  → advance() wraps → new track started.
 *          Single-track ALL: advance() wraps to the same track → it replays.
     * hasNext() is always consulted BEFORE advance().
     */
    private fun advanceOrStop(
        routeSelection: HereticalRouteSelection,
        outputSampleRateHz: Int,
        onEvent: (HereticalPipelineEvent) -> Unit,
    ) {
        if (suppressNextAutoAdvanceForRouteDisconnect) {
            suppressNextAutoAdvanceForRouteDisconnect = false
            Log.i(TAG, "advanceOrStop: route-disconnect pause barrier consumed; auto-advance suppressed")
            return
        }
        if (!queueSource.hasNext()) {
            Log.d(TAG, "advanceOrStop: no next track (OFF at end-of-queue) — stopping")
            return
        }
        queueSource.advance()
        launchStartTrack(
            routeSelection = routeSelection,
            outputSampleRateHz = outputSampleRateHz,
            onEvent = onEvent,
        )
    }

    /**
     * Skip to the previous track.
     *
     * Stops the active session, retreats [queueSource] via [HereticalQueueSource.previous],
     * then starts the new current track. No-op when [HereticalQueueSource.previous] leaves
     * [currentTrackUri] unchanged (i.e. already at the first track).
     *
     * [routeSelection] is now threaded through so the route preference is
     * preserved on skip-previous. Previously hardcoded to null, which dropped any active BT
     * route and silently fell back to the speaker floor.
     *
     * Was `Pair?`; now [HereticalRouteSelection].
     *
     * @param routeSelection The caller's cached route selection. Passed to [startTrack]
     *   so the new session opens on the same route as the session that was stopped.
     * @param onEvent Callback for pipeline events emitted during the new session's lifetime.
     */
    /**
     * Skip to the previous track.
     *
     * Suspend so [lifecycleManager.stop] (which now awaits AudioTrack release via join)
     * can be awaited before the next session opens. Callers must launch on [scope].
     */
    public suspend fun previous(
        routeSelection: HereticalRouteSelection = HereticalRouteSelection.BuiltInSpeaker,
        onEvent: (HereticalPipelineEvent) -> Unit,
    ) {
        val uriBeforeRetreat = queueSource.currentTrackUri
        stop() // ends the in-flight build, then the session
        queueSource.previous()
        val uriAfterRetreat = queueSource.currentTrackUri
        if (uriAfterRetreat == null) {
            Log.w(TAG, "previous: queue has no previous track — stop only")
            return
        }
        if (uriAfterRetreat == uriBeforeRetreat) {
            // Queue source did not retreat (already at first track); restart current track.
            Log.d(TAG, "previous: already at first track — restarting current")
        }
        // The caller runs on the service's Main scope, and the factory's `create` (a bounded row read, a decode open, a DSD probe) must run on
        // Dispatchers.IO on every path, as play()'s launch gives it: so the build hops there, and this call returns when the session is launched, as before.
        launchBuild {
            startTrack(
                routeSelection = routeSelection,
                outputSampleRateHz = HereticalSessionFactory.CODEC_FALLBACK_SAMPLE_RATE_HZ,
                onEvent = onEvent,
            )
        }.join()
    }

    /**
     * Stop the active session. Delegates to [HereticalLifecycleManager].
     *
     * Suspend so callers can await full AudioTrack release before opening a new session.
     *
     * Guaranteed: one build at a time, and a stop ends the build in flight before it tears the session down. NOT guaranteed (pre-existing, not cured here): a
     * natural completion's [advanceOrStop] runs outside the skip mutex, so one landing between [endBuild] and [HereticalLifecycleManager.stop] can start a
     * build after this stop.
     */
    public suspend fun stop() {
        endBuild() // the build in flight ends BEFORE the session is torn down (one build at a time; the pre-existing narrow window is in the KDoc above)
        lifecycleManager.stop()
    }

    /** Pause the active session. */
    public fun pause() {
        lifecycleManager.pause()
    }

    public fun suppressRouteDisconnectAutoAdvance() {
        suppressNextAutoAdvanceForRouteDisconnect = true
    }

    public fun clearRouteDisconnectAutoAdvanceSuppression() {
        suppressNextAutoAdvanceForRouteDisconnect = false
    }

    /** Resume a paused session. */
    public fun resume() {
        lifecycleManager.resume()
    }
}
