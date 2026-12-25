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

// Lifecycle manager analogous to engine's SessionLifecycleManager, built lean.
// Zero engine.* or audio.* imports.
package com.voxmachinaaudio.player.heretical

import android.util.Log
import com.voxmachinaaudio.player.heretical.diagnostics.HereticalCodecShift
import com.voxmachinaaudio.player.heretical.diagnostics.HereticalDiagnosticsSnapshot
import com.voxmachinaaudio.player.heretical.diagnostics.HereticalMediaSyncProjection
import com.voxmachinaaudio.player.heretical.session.GainState
import com.voxmachinaaudio.player.heretical.session.HereticalSessionSnapshot
import com.voxmachinaaudio.player.heretical.session.HereticalSessionState
import com.voxmachinaaudio.player.heretical.diagnostics.HereticalPosture
import com.voxmachinaaudio.player.heretical.session.HereticalAAudioStreamingSession
import com.voxmachinaaudio.player.heretical.session.HereticalStreamingSession
import com.voxmachinaaudio.player.heretical.session.HereticalDsdStreamingSession
import com.voxmachinaaudio.player.heretical.transform.ResamplerFilterMode
import com.voxmachinaaudio.player.heretical.session.HereticalReconnectWorker
import com.voxmachinaaudio.player.heretical.WaywardCredit
import com.voxmachinaaudio.player.heretical.PenitentGrantState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Lifecycle manager for the heretical pipeline.
 *
 * Owns the coroutine that drives [HereticalStreamingSession.start] on the IO dispatcher,
 * forwards session snapshots to [HereticalMediaSyncProjection], and coordinates stop/pause/resume
 * requests with the active session.
 *
 * ## Design
 *
 * One [Job] per active session; the job is cancelled on explicit [stop]. The session's pacing
 * loop is blocking (mirrors `PacedStreamingSession`) and runs on `Dispatchers.IO`. A snapshot
 * poll loop (250ms interval, matching the USB pipeline's media-sync poll cadence) drives
 * [HereticalMediaSyncProjection] updates while the session is active.
 *
 * ## Session ownership
 *
 * [HereticalLifecycleManager] holds the reference to the active [HereticalStreamingSession].
 * [HereticalQueueWorker] calls [launchSession] after constructing a session via
 * [com.voxmachinaaudio.player.heretical.session.HereticalSessionFactory].
 *
 * ## Wiring state
 *
 * Fully wired: [HereticalPipeline] connects [HereticalLifecycleManager] to the
 * pipeline; [PlaybackService] wires the service callbacks. Both connections are
 * live in production code on this branch.
 */
internal class HereticalLifecycleManager(
    private val scope: CoroutineScope,
    private val controller: HereticalController,
    private val mediaSyncProjection: HereticalMediaSyncProjection,
    /**
     * Seek-via-restart callback. Invoked by [seekTo] with the target frame position when
     * a seek is requested. The implementation (provided by [HereticalPipeline]) stops the
     * current session and starts a new one at [framePosition]. Internal to heretical/ — no
     * engine.* or audio.* types cross the boundary.
     */
    private val onSeekRestart: ((framePosition: Long) -> Unit)? = null,
    /**
     * Optional callback invoked synchronously inside the
     * [sessionMutex] immediately after [activeSession] is assigned in [launchSession].
     *
     * Receives the new session's initial [HereticalDiagnosticsSnapshot] so the pipeline
     * can emit it on [_diagnostics] before the async [AudioTrack.OnRoutingChangedListener]
     * fires (~50-200 ms later). Guarantees that a rebuild ([rebuildForConfigChange]) or
     * a new session reflects the updated DSP chain on the card immediately.
     *
     * Provided by [HereticalPipeline] at construction. Null when not needed.
     */
    private val onSessionInstalled: ((HereticalDiagnosticsSnapshot) -> Unit)? = null,
    /**
     * Optional [HereticalSanctumEmitter] for wayward-axis
     * Sanctum emissions. When non-null, session-open and session-end rows are emitted via the
     * credit-routing helpers [emitWaywardSessionStart] and [emitWaywardTelemetry].
     *
     * **Credit routing:**
     * - [WaywardCredit.HERETICAL] → only `heretical_*` rows
     *   ([HereticalSanctumEmitter.recordHereticalSessionStart], [recordHereticalListening], [recordHereticalCompletion]).
     * - [WaywardCredit.PENITENT] → only `penitent_*` rows
     *   ([HereticalSanctumEmitter.recordPenitentSessionStart], [recordPenitentListening], [recordPenitentCompletion]).
     *   The `value` column on the Penitent listening/completion rows carries the grant-state token
     *   derived from [HereticalStreamingSession.terminalPosture] / [HereticalAAudioStreamingSession.terminalPosture]
     *   via [PenitentGrantState.fromPosture].
     *
     * The credit is total-and-exclusive: no cross-family pollution is possible.
     *
     * Production code provides this via [com.voxmachinaaudio.player.data.sanctum.SanctumWriter.asHereticalEmitter].
     * Null during legacy construction paths; tests inject a [FakeHereticalSanctumEmitter]-shaped stub.
     *
     * Typed HereticalSanctumEmitter? (not SanctumWriter?) to
     * eliminate the Android-context dependency from [HereticalLifecycleManager]'s test harness.
     */
    private val sanctumWriter: HereticalSanctumEmitter? = null,
    /**
     * Optional queue source for [songId] capture at
     * natural-EOS. The songId is read from [HereticalQueueSource.currentTrackSongId] at the
     * moment natural-EOS is confirmed — before [HereticalQueueSource.advance] is called —
     * so the attribution applies to the just-completed track.
     */
    private val queueSource: HereticalQueueSource? = null,
    /**
     * Optional callback invoked when the active session's [HereticalPosture] changes.
     *
     * Observed from a dedicated posture-observer coroutine launched alongside [snapshotPollJob]
     * in [launchSession]. Feeds live posture updates to [HereticalPipeline.handlePostureChanged]
     * so the Pipeline Card and badges reflect PENITENT posture changes (GRANTED / DENIED /
     * RECONNECTING) without waiting for the next snapshot-poll tick.
     *
     * Only the FIRST emission is skipped (the initial seed from construction) — the lifecycle
     * manager calls [onSessionInstalled] with the construction-time snapshot; subsequent posture
     * changes arrive here.
     *
     * Null (default) → posture changes are not forwarded.
     */
    private val onPostureChanged: ((HereticalPosture) -> Unit)? = null,
    /** Told when the listener begins to hear the next song of a running session, with that song's diagnostics. */
    private val onSongHeard: ((HereticalDiagnosticsSnapshot) -> Unit)? = null,
    /** Told when a session's crossfade starts or stops being heard. */
    private val onCrossfadeAudible: (() -> Unit)? = null,
    /**
     * Wired short-circuit: lambda returning true when the wired output device is
     * still physically connected. Injected from the pipeline layer (wired to
     * [com.voxmachinaaudio.player.bt.BtRouteRepository.wiredConnected].value) so this
     * class never imports [bt.*] directly (charter.H1).
     *
     * Forwarded to [HereticalReconnectWorker.runReconnect] on every reconnect attempt.
     * Only consulted when the route is [HereticalRouteSelection.WiredHeadset]; ignored
     * on other routes.
     *
     * Defaults to `{ true }` for test harnesses that do not wire a real repository.
     */
    private val wiredConnectedFn: () -> Boolean = { true },
) {

    internal companion object {
        private const val TAG = "HereticalLifecycleMgr"
        private const val SNAPSHOT_POLL_MS = 250L
        /**
         * Bounded timeout for [reconnectLaunchJob].join() inside
         * [stopActiveSession]. Mirrors the [PlaybackService.flipUsbToHeretical] precedent:
         * `withTimeoutOrNull(5_000L) { fdCloseJob.join() }`.
         *
         * 5 000 ms exceeds the ~2.9 s worst-case 3-attempt reconnect window
         * (3 × 900 ms open worst-case + 2 × 100 ms backoff). After timeout teardown proceeds;
         * the orphaned native open self-closes on its own IO thread — validated leak/UAF-safe
         * because HereticalAAudioSink.close() is idempotent and the JNI layer resets its handle
         * on error.
         */
        internal const val RECONNECT_JOIN_TIMEOUT_MS = 5_000L

        /**
         * Bounded timeout for the PACING-LOOP joins
         * (`aaudioJob` and the AudioTrack `job`) inside [stopActiveSession].
         *
         * Both pacing joins are bounded — the field wedge was an UNBOUNDED
         * `aaudioJob.join()` that never completed (the AAudio producer parked forever in
         * `waitForConsumer()` after a disconnect). That cause is removed,
         * but the bound is defense-in-depth: no future strand on either producer thread may
         * ever hang every command under `sessionMutex` again.
         *
         * 3 000 ms comfortably exceeds a healthy stop (AAudio exits within ~one ring-drain;
         * AudioTrack within ~one chunk write) AND one worst-case AudioTrack recovery attempt
         * (~one `AudioTrack.build()`+`play()` ≈ sub-second). The AudioTrack recovery loop
         * checks `stopRequested` at the top of every attempt/backoff, so on stop it exits after at
         * most one in-flight (uninterruptible) JNI op. Only one of {`job`, `aaudioJob`} is ever
         * non-null (the two session variants are mutually exclusive), so the teardown adds at most
         * one such bound, never both.
         */
        internal const val PACING_JOIN_TIMEOUT_MS = 3_000L

        /**
         * Bound for the AAudio
         * force-close RE-JOIN inside [stopActiveSession]. After the [PACING_JOIN_TIMEOUT_MS] bound
         * times out and the live sink is force-closed, the producer — woken by close()'s own
         * wakeProducer() — normally exits within milliseconds; 1 s is generous for its finally
         * teardown (decoder/FD release). The bound exists for the pathological case where the JNI
         * close() throws BEFORE reaching its wakeProducer() (the same std::system_error class the
         * JNI firewall guards): without it, this re-join would hang forever
         * under NonCancellable and re-wedge every command on sessionMutex — reproducing the very
         * defect the pacing-join bound exists to prevent, on its own defense-in-depth tail. With it, a stranded
         * producer becomes a bounded orphan (parked native thread, holding no Kotlin lock) and
         * commands recover.
         */
        internal const val FORCE_CLOSE_REJOIN_TIMEOUT_MS = 1_000L

        /**
         * Bounded join of an optional [Job].
         *
         * Joins [job] under [withTimeoutOrNull] with [timeoutMs]. Returns `true` when the join
         * completed before the deadline, `false` when the timeout expired (the job is still running).
         * No-ops (returns `true`) when [job] is null.
         *
         * Extracted into the companion so the bounded-join invariant has an executing JVM test
         * independent of the full lifecycle-manager wiring. [stopActiveSession] calls this
         * function via the companion — single-source, byte-identical behavior.
         *
         * Must be called inside a `withContext(NonCancellable)` block (as [stopActiveSession]
         * does) so scope cancellation cannot abort the join mid-wait.
         */
        internal suspend fun boundedJoin(job: Job?, timeoutMs: Long): Boolean {
            if (job == null) return true
            val completed = withTimeoutOrNull(timeoutMs) { job.join() }
            return completed != null
        }

        /**
         * Cross-session identity guard: decides whether a reconnect-produced fresh sink
         * should be installed into the live session.
         *
         * Returns `true` only when [currentSession] is non-null AND is reference-identical (`===`)
         * to [ownerSession] — the session captured at reconnect-launch time. Any other state means
         * the original session is gone (stopped or replaced after a Fix-A timeout) and the fresh
         * sink must not be swapped in.
         *
         * The generic parameter [T] is constrained to [Any] so the decision is pure reference
         * identity — no session-specific behaviour is invoked. This allows JVM-only tests to pass
         * plain `Any` stubs without constructing [HereticalAAudioStreamingSession] (which carries
         * Android framework dependencies). Production callers always supply real session references.
         *
         * Placed in the companion so the invariant has an executing JVM test independent of the
         * full lifecycle-manager wiring. Production [onNewSinkReady] delegates to this — single-
         * source, byte-identical behavior.
         *
         * @param currentSession  the live `activeAAudioSession` at swap time (nullable).
         * @param ownerSession    the session captured before `reconnectLaunchJob` was launched.
         * @return `true` → install the fresh sink; `false` → close it in the finally guard.
         */
        internal fun <T : Any> shouldInstallReconnectedSink(
            currentSession: T?,
            ownerSession: T,
        ): Boolean = currentSession != null && currentSession === ownerSession
    }

    /**
     * Serializes all lifecycle-state-mutating operations: [launchSession], [stop], and
     * [seekTo]. Prevents concurrent transport ops (rapid skip/seek/flip firing multiple
     * `serviceScope.launch` blocks) from interleaving across the `stopActiveSession` +
     * `scope.launch` boundary and opening two AudioTracks simultaneously.
     *
     * ## Critical-section boundaries
     *
     * Each `withLock` span covers exactly:
     * - `launchSession`: `stopActiveSession()` (joins old job) → `activeSession = session` →
     *   `sessionJob = scope.launch { ... }` (returns immediately — enqueues the job).
     *   The launched job's LIFETIME runs OUTSIDE the lock; only the launch call itself is inside.
     * - `stop`: `stopActiveSession()` (joins active job, nulls refs) → controller/mediasync reset.
     * - `seekTo`: `stopActiveSession()` (joins active job) → `restartFn(framePosition)`.
     *
     * ## Deadlock analysis — auto-advance recursion
     *
     * When a session completes naturally, the job body (running OUTSIDE the lock, since it was
     * launched after the lock was released) calls `onComplete(event)` → `advanceOrStop` → `launchStartTrack` (the worker's one build owner)
     * → `launchSession(nextSession)` → tries to acquire the mutex. Because the completing job
     * runs outside the lock, the mutex is uncontested at that point. No self-deadlock is possible.
     *
     * `stopActiveSession()` joins the OLD job — not the job being launched. The lock is
     * never held while awaiting a job that is itself trying to acquire the lock.
     *
     * ## Non-suspend callers: pause/resume/setNativeGain/notifyCodecShift
     *
     * These methods only read/write the `@Volatile activeSession` reference and delegate
     * to session-level operations (pause/resume/gain). They do NOT open or close AudioTracks.
     * Making them block on the mutex would require making them `suspend`, which would ripple
     * the API. They are left as-is: a concurrent pause/resume during a `launchSession` is
     * benign because (a) the session being paused/resumed is the session that `launchSession`
     * is about to stop, and (b) `stopActiveSession` nulls `activeSession` before the new
     * session is assigned, so stale-ref reads by pause/resume resolve against null (no-op).
     */
    private val sessionMutex = Mutex()

    @Volatile private var activeSession: HereticalStreamingSession? = null
    private var sessionJob: Job? = null
    /** Active AAudio EXCLUSIVE session, null when the AudioTrack path is active. */
    @Volatile private var activeAAudioSession: HereticalAAudioStreamingSession? = null
    private var aaudioSessionJob: Job? = null
    /**
     * Active native-DSD session, null when
     * the PCM/AAudio paths are active. Mirrors [activeAAudioSession].
     */
    @Volatile private var activeDsdSession: HereticalDsdStreamingSession? = null
    private var dsdSessionJob: Job? = null
    /**
     * Epoch-ms captured at the start of the most-recent
     * [launchSession] call (under [sessionMutex]). Used as `startTs` for both the
     * [HereticalSanctumEmitter.recordHereticalListening] interval row and the
     * [HereticalSanctumEmitter.recordHereticalSessionStart] point row.
     *
     * `0L` when no session has ever launched. Reset to the current clock value at the top of
     * each [launchSession] critical section (before the old session is stopped), so it always
     * reflects the open-time of the current (or last) session.
     */
    private var currentSessionStartTs: Long = 0L
    /**
     * Job for the 250ms snapshot-poll loop that drives [HereticalMediaSyncProjection].
     * Tracked so it can be cancelled+joined in [stopActiveSession] alongside [sessionJob],
     * preventing writes to [mediaSyncProjection] past session teardown.
     */
    private var snapshotPollJob: Job? = null
    /** Posture observer coroutine — cancelled + joined alongside [snapshotPollJob]. */
    private var postureObserverJob: Job? = null
    /**
     * Reconnect-launch coroutine — collects from [HereticalAAudioStreamingSession.reconnectSignal]
     * and invokes [HereticalReconnectWorker.runReconnect] on a disconnect signal.
     * Cancelled + joined alongside [postureObserverJob] in [stopActiveSession] so no
     * reconnect attempt outlives the session teardown window.
     */
    private var reconnectLaunchJob: Job? = null

    /**
     * One-shot flag consumed inside [launchSession] to start the new session paused.
     *
     * Set by [rebuildForConfigChange] when the session being rebuilt was in a paused state,
     * so that after the rebuild the listener experiences "still paused at the same position"
     * rather than "restarted playing". Also set by the service's mini-flip path via
     * [setPauseNextSession]. Consumed (reset to false) immediately inside the
     * [sessionMutex] critical section in [launchSession], guaranteeing it applies to exactly
     * one session. Defaults to false (playing is the normal case).
     *
     * Thread-safety: written under [sessionMutex] by [rebuildForConfigChange]; written
     * @Volatile-only — NO mutex — by [setPauseNextSession] (the service mini-flip path). Read
     * and cleared under [sessionMutex] in [launchSession]. The @Volatile annotation carries the
     * happens-before chain for the lock-free write: volatile write → `scope.launch` enqueue →
     * mutex acquire in [launchSession]. Also cleared on the SessionRejected / SessionError paths
     * in [HereticalPipeline.play] (which bypass [launchSession]), so a rejected launch cannot
     * strand the flag and start the next play paused.
     */
    @Volatile private var pauseNextSession: Boolean = false

    /**
     * Launch [session] on the IO dispatcher. The pacing loop runs until the session
     * terminates naturally (source exhausted), is cancelled (stop request), or errors.
     *
     * Any previously active session is awaited-to-full-release before the new one launches,
     * guaranteeing at most one AudioTrack is open at any time.
     *
     * ## Mutex contract (rapid-skip serialization)
     *
     * The [sessionMutex] is acquired for the atomic critical section:
     * `stopActiveSession()` → `activeSession = session` → `sessionJob = scope.launch { ... }`.
     * The mutex is released AFTER `scope.launch` returns (i.e., after the job is enqueued)
     * but BEFORE the launched job begins executing. The job body runs entirely outside the
     * lock — a natural completion calling back into `launchSession` (auto-advance) will
     * find the mutex uncontested.
     *
     * @param session The session to launch.
     * @param onComplete Callback invoked after the session terminates. Called from the
     *   IO coroutine — implementations must be thread-safe.
     */
    internal suspend fun launchSession(
        session: HereticalStreamingSession,
        credit: WaywardCredit, // Routes to heretical_* or penitent_* axis family
        onComplete: (HereticalPipelineEvent) -> Unit,
    ) {
        // CRITICAL SECTION: stopActiveSession + launch must be atomic so no concurrent
        // launchSession/stop/seekTo can interleave between the join and the new session open.
        sessionMutex.withLock {
            // Await full teardown of any running session before launching the new one.
            // This guarantees the old AudioTrack is fully released (via HereticalAudioTrackSink.close()
            // in the session's finally block — stop() alone only quiesces and does NOT release)
            // before we open a new one.
            stopActiveSession()

            // Record session-open timestamp before
            // setting activeSession so the sessionStartTs is always ≤ actual playback start.
            val sessionStartTs = System.currentTimeMillis()
            currentSessionStartTs = sessionStartTs
            // Route session-start to heretical_* or penitent_* axis via credit.
            emitWaywardSessionStart(credit, session, sessionStartTs)

            activeSession = session
            session.onSongHeard = { previous -> handOverListening(credit, session, previous) }
            session.onCrossfadeAudible = { onCrossfadeAudible?.invoke() }
            // If the previous session was paused (rebuild/flip with pause preservation),
            // set pauseRequested on the new session and the controller before the pacing thread
            // starts. The pacing thread checks pauseRequested at the top of each read-write
            // iteration and will park immediately on the first chunk, restoring the paused UX.
            if (pauseNextSession) {
                session.pause() // sets session.pauseRequested = true before start() runs
                pauseNextSession = false // consumed — reset for the next launch
                controller.setPaused()
            } else {
                controller.startPlaying()
            }
            // Synchronous diagnostics snapshot emission — fires inside the mutex
            // before the pacing loop starts and before the async routing callback (~50-200 ms).
            // Ensures the Pipeline Card reflects the rebuilt DSP chain immediately on session-launch.
            onSessionInstalled?.invoke(session.currentDiagSnapshot().copy(sessionStartTs = sessionStartTs))

            // scope.launch returns immediately (non-blocking) — the job is enqueued on
            // Dispatchers.IO and runs AFTER the mutex is released. This is intentional:
            // we do NOT hold the lock for the job's lifetime, only for the launch call.
            sessionJob = scope.launch(Dispatchers.IO) {
            Log.d(TAG, "launchSession: starting pacing loop sampleRateHz=${session.sampleRateHz}")
            try {
                // Start the pacing loop (blocking call — returns when session terminates).
                session.start()

                // A join that could not be completed restarts the heard song; it is not counted as finished.
                val restartAt = session.restartAtFrames
                if (restartAt != null) {
                    emitWaywardTelemetry(credit, session, currentSessionStartTs, System.currentTimeMillis(), false, null)
                    scope.launch { restartSession(session, restartAt) }
                    return@launch
                }

                // The output was lost with a skip pending: what is shown follows the queue again.
                if (session.skipDropped) onSkipSettled?.invoke()

                val outcome = session.terminalOutcome()
                val event = when {
                    session.state.value == com.voxmachinaaudio.player.heretical.session.SessionState.COMPLETED ->
                        HereticalPipelineEvent.SessionCompleted(0L, endedAtShapeChange = session.endedAtShapeChange)
                    session.state.value == com.voxmachinaaudio.player.heretical.session.SessionState.ERROR ->
                        HereticalPipelineEvent.SessionError(session.lastError() ?: "unknown error")
                    else ->
                        HereticalPipelineEvent.SessionCancelled(0L)
                }

                // Emit heretical Sanctum rows on
                // session-end. All three helpers are non-blocking (sanctumReaderScope.launch).
                //
                // recordHereticalCompletion is called ONLY on natural-EOS
                // (SessionState.COMPLETED). Skip / error / cancel / policy-switch do NOT
                // reach the COMPLETED branch and therefore produce no completion row.
                //
                // In a session of several songs the queue already names the last one heard.
                // songId is read from queueSource BEFORE controller.setStopped()
                // and BEFORE onComplete() (which may call advance()). This captures the
                // songId of the track that just completed, not the next track.
                val nowMs = System.currentTimeMillis()
                val sessionStartTs = currentSessionStartTs
                // Route listening/completion telemetry via credit.
                // Interval row + optional completion row; exception-terminated sessions produce no row.
                emitWaywardTelemetry(
                    credit       = credit,
                    session      = session,
                    startTs      = sessionStartTs,
                    nowMs        = nowMs,
                    isCompletion = event is HereticalPipelineEvent.SessionCompleted,
                    songId       = if (event is HereticalPipelineEvent.SessionCompleted) queueSource?.currentTrackSongId else null,
                )

                controller.setStopped()
                mediaSyncProjection.reset()
                activeSession = null

                try {
                    onComplete(event)
                } catch (t: Throwable) {
                    Log.e(TAG, "launchSession: onComplete callback threw", t)
                }

            } catch (e: Exception) {
                Log.e(TAG, "launchSession: unexpected exception from session.start()", e)
                controller.forceStopped()
                mediaSyncProjection.reset()
                activeSession = null
                try {
                    onComplete(HereticalPipelineEvent.SessionError("${e.javaClass.simpleName}: ${e.message}"))
                } catch (t: Throwable) {
                    Log.e(TAG, "launchSession: onComplete threw on error path", t)
                }
            }
        } // end scope.launch — job enqueued; mutex still held
            // Launch snapshotPollJob and postureObserverJob INSIDE the
            // sessionMutex so a concurrent stop() cannot race past the cancel+join guard
            // in stopActiveSession() and miss the cancellation of these jobs. Both jobs
            // are assigned to their fields under the lock; stopActiveSession() reads and
            // nulls them under the same lock (sessionMutex.withLock), ensuring the
            // cancel+join in NonCancellable context covers both.
            snapshotPollJob = scope.launch(Dispatchers.IO) {
                val sampleRateHz = session.sampleRateHz
                while (!session.isTerminal) {
                    val snapshot = buildSnapshot(session)
                    // The heard song's duration: a session may run into the next one.
                    mediaSyncProjection.update(snapshot, sampleRateHz, session.probedDurationMs) { session.isSkipPending }
                    kotlinx.coroutines.delay(SNAPSHOT_POLL_MS)
                }
            }

            if (onPostureChanged != null) {
                postureObserverJob = scope.launch(Dispatchers.IO) {
                    session.postureFlow.drop(1).collect { posture ->
                        onPostureChanged.invoke(posture)
                    }
                }
            }
        } // end sessionMutex.withLock — released after jobs are enqueued.
    }

    /**
     * Launch an AAudio EXCLUSIVE session on the IO dispatcher.
     *
     * Parallel to [launchSession] — drives [HereticalAAudioStreamingSession.start] (blocking pacing
     * loop) and wires posture/snapshot observation using the same coroutine scaffolding.
     *
     * The session's AAudio stream is already open+started by the factory COMMIT phase; the pacing
     * loop begins writing immediately. Any previously active AudioTrack session is stopped first
     * (single-session invariant: at most one sink active at any time).
     *
     * @param session The [HereticalAAudioStreamingSession] to launch.
     * @param onComplete Callback invoked after the session terminates. Called from the IO coroutine.
     */
    internal suspend fun launchAAudioSession(
        session: HereticalAAudioStreamingSession,
        credit: WaywardCredit, // Routes to heretical_* or penitent_* axis family
        onComplete: (HereticalPipelineEvent) -> Unit,
    ) {
        sessionMutex.withLock {
            stopActiveSession() // Stops any active AudioTrack OR AAudio session.

            val sessionStartTs = System.currentTimeMillis()
            currentSessionStartTs = sessionStartTs
            // Route session-start to heretical_* or penitent_* axis via credit.
            emitWaywardSessionStart(credit, session, sessionStartTs)

            activeAAudioSession = session
            if (pauseNextSession) {
                session.pause()
                pauseNextSession = false
                controller.setPaused()
            } else {
                controller.startPlaying()
            }
            // Synchronous snapshot emission — mirrors onSessionInstalled for the AAudio path.
            onSessionInstalled?.invoke(session.currentDiagSnapshot().copy(sessionStartTs = sessionStartTs))

            aaudioSessionJob = scope.launch(Dispatchers.IO) {
                Log.d(TAG, "launchAAudioSession: starting AAudio pacing loop sampleRateHz=${session.sampleRateHz}")
                try {
                    session.start()

                    val event = when {
                        session.state.value == com.voxmachinaaudio.player.heretical.session.SessionState.COMPLETED ->
                            HereticalPipelineEvent.SessionCompleted(0L, endedAtShapeChange = session.endedAtShapeChange)
                        session.state.value == com.voxmachinaaudio.player.heretical.session.SessionState.ERROR ->
                            HereticalPipelineEvent.SessionError(session.lastError() ?: "AAudio session error")
                        else ->
                            HereticalPipelineEvent.SessionCancelled(0L)
                    }

                    val nowMs = System.currentTimeMillis()
                    val startTs = currentSessionStartTs
                    emitWaywardTelemetry(
                        credit       = credit,
                        session      = session,
                        startTs      = startTs,
                        nowMs        = nowMs,
                        isCompletion = event is HereticalPipelineEvent.SessionCompleted,
                        songId       = if (event is HereticalPipelineEvent.SessionCompleted) queueSource?.currentTrackSongId else null,
                    )

                    controller.setStopped()
                    mediaSyncProjection.reset()
                    activeAAudioSession = null

                    try { onComplete(event) } catch (t: Throwable) {
                        Log.e(TAG, "launchAAudioSession: onComplete threw", t)
                    }

                } catch (e: Exception) {
                    Log.e(TAG, "launchAAudioSession: unexpected exception from session.start()", e)
                    controller.forceStopped()
                    mediaSyncProjection.reset()
                    activeAAudioSession = null
                    try {
                        onComplete(HereticalPipelineEvent.SessionError("${e.javaClass.simpleName}: ${e.message}"))
                    } catch (t: Throwable) {
                        Log.e(TAG, "launchAAudioSession: onComplete threw on error path", t)
                    }
                }
            }

            // Launch snapshotPollJob and postureObserverJob INSIDE the
            // sessionMutex (same rationale as launchSession — prevents a concurrent stop()
            // from racing past the cancel+join guard in stopActiveSession).
            snapshotPollJob = scope.launch(Dispatchers.IO) {
                val sampleRateHz = session.sampleRateHz
                val durationMs = session.probedDurationMs
                while (!session.isTerminal) {
                    // Report the real playback head position from the pacing loop's
                    // @Volatile _framesWritten counter + seekBaseFrames rather than the
                    // placeholder 0L. This drives the seek bar and MediaSession position during
                    // an active PENITENT AAudio session.
                    // During a reconnect window the pacing loop parks (reconnecting=true) and
                    // _framesWritten is frozen — position naturally holds until the new sink is
                    // installed, which is the correct behaviour.
                    val hsnap = HereticalSessionSnapshot(
                        positionFrames = session.playbackHeadPositionFrames,
                        totalFrames = 0L,
                        state = when (session.state.value) {
                            com.voxmachinaaudio.player.heretical.session.SessionState.STREAMING -> HereticalSessionState.PLAYING
                            com.voxmachinaaudio.player.heretical.session.SessionState.COMPLETED,
                            com.voxmachinaaudio.player.heretical.session.SessionState.CANCELLED -> HereticalSessionState.COMPLETED
                            com.voxmachinaaudio.player.heretical.session.SessionState.ERROR -> HereticalSessionState.ERROR
                            else -> HereticalSessionState.IDLE
                        },
                    )
                    mediaSyncProjection.update(hsnap, sampleRateHz, durationMs)
                    kotlinx.coroutines.delay(SNAPSHOT_POLL_MS)
                }
            }

            // Start posture forwarding from the initial sink into the session's
            // stable postureFlow. The lifecycle manager subscribes to session.postureFlow
            // (which is now session.stablePostureFlow — backed by _stablePostureFlow).
            // After a swapSink(), startPostureForwarding re-collects from the new sink's flow
            // so the single postureObserverJob collect below always receives fresh posture.
            session.startPostureForwarding(scope, session.currentSink)

            if (onPostureChanged != null) {
                postureObserverJob = scope.launch(Dispatchers.IO) {
                    // Badge race: do not use drop(1) to skip the
                    // Selecting seed value, as it creates a race: if the posture-forwarding
                    // coroutine writes a REAL posture (e.g. post-reconnect PenitentGranted)
                    // into _stablePostureFlow BEFORE postureObserverJob subscribes, drop(1)
                    // silently consumes the REAL posture instead of the Selecting seed —
                    // the badge then never receives the post-reconnect GRANTED update.
                    //
                    // Fix: remove drop(1) and collect from value 0 (the current StateFlow value
                    // at subscription time). The Selecting transient is valid to deliver:
                    // handlePostureChanged is idempotent and retains the prior badge on Selecting
                    // (the locked badge vocabulary). Receiving Selecting briefly before PenitentGranted is honest and
                    // safe; missing PenitentGranted is not.
                    //
                    // After swapSink(), startPostureForwarding re-collects from the new sink
                    // into _stablePostureFlow. The stable flow retains the last-emitted value
                    // as a StateFlow, so the observer receives the current value on subscription
                    // regardless of coroutine scheduling order — the race is closed.
                    session.postureFlow.collect { posture ->
                        onPostureChanged.invoke(posture)
                    }
                }
            }

            // Dedicated reconnect-launch observer.
            // Collects from session.reconnectSignal (capacity-1 Channel) and invokes
            // HereticalReconnectWorker.runReconnect on the disconnect signal.
            //
            // The channel is closed by session.start()'s finally block (or session.close()),
            // which causes this coroutine to exit cleanly when the session terminates.
            //
            // onNewSinkReady performs the sessionStateMutex.withLock + swapSink INLINE
            // in this reconnectLaunchJob coroutine (which already runs on Dispatchers.IO).
            // The old implementation spawned a nested scope.launch() that was NOT a child of
            // reconnectLaunchJob — it was untracked, not cancelled by stopActiveSession(), and
            // could install a fresh sink into a dead session, leaking the native handle.
            //
            // By doing the withLock+swapSink inline (the runReconnect suspend call returns
            // synchronously after calling onNewSinkReady), the swap is fully inside the
            // reconnectLaunchJob cancellation scope. If stopActiveSession() cancels
            // reconnectLaunchJob between runReconnect returning and withLock acquiring the mutex,
            // freshSink is protected by the try/finally leak guard below: the
            // `finally { if (!installed) freshSink.close() }` fires before the CancellationException
            // propagates. The swapSink stopRequested guard is NOT the protection here — it only
            // applies once swapSink is entered (i.e. AFTER withLock executes), not during the
            // pre-withLock cancellation window.
            //
            // onReconnectFailed: stops the session cleanly so the pacing loop exits via the
            // stopRequested while-guard. PenitentDenied(RECONNECT_EXHAUSTED, MID_SESSION) was
            // already emitted by the worker onto the original `sink` (passed into runReconnect)
            // before onReconnectFailed is called — NOT onto any freshSink (no fresh sink was
            // ever successfully opened on the all-attempts-exhausted path). See the
            // correction comment at onReconnectFailed below for the authoritative statement.
            // The badge updates via the postureObserverJob. reconnecting=true at this point
            // but stopRequested dominates — the pacing loop exits on the next park-and-wake.
            // Orphaned-open cross-session guard: capture the session
            // reference at closure-creation time (inside the sessionMutex, before the job
            // launches). The `onNewSinkReady` lambda checks the LIVE `activeAAudioSession`
            // against this captured identity. If they differ (because Fix A's timeout expired,
            // a new session was installed, and a stale reconnect open finally succeeded), the
            // fresh sink must NOT be swapped into the new session — doing so would corrupt a
            // healthy session with a sink from a dead one. The mismatch path leaves
            // `installed=false`, so the existing `finally { if (!installed) freshSink.close() }`
            // guard closes the orphaned fresh sink safely.
            val reconnectOwnerSession: HereticalAAudioStreamingSession = session
            reconnectLaunchJob = scope.launch(Dispatchers.IO) {
                for (signal in session.reconnectSignal) {
                    Log.i(TAG, "reconnectLaunchJob: reconnect signal received — launching worker")
                    HereticalReconnectWorker.runReconnect(
                        sink                  = session.currentSink,
                        route                 = session.reconnectRoute,
                        requestedSampleRateHz = session.sampleRateHz,
                        requestedFormat       = session.reconnectRequestedFormat,
                        originDepthBits       = session.reconnectOriginDepthBits,
                        deviceId              = session.reconnectDeviceId,
                        sourceFormat          = session.reconnectSourceFormat,
                        dspActive             = session.reconnectDspActive,
                        wiredConnectedFn      = wiredConnectedFn, // injected lambda, hermetic
                        onNewSinkReady        = { freshSink ->
                            // Inline swap under sessionStateMutex — no nested
                            // untracked launch. onNewSinkReady is a suspend lambda; withLock is
                            // a suspend function. This entire block runs inside reconnectLaunchJob's
                            // coroutine scope on Dispatchers.IO.
                            //
                            // Cancellation-window leak guard: swapSink's stopRequested guard does NOT
                            // ensure freshSink.close() is called — that guard only fires INSIDE
                            // withLock after swapSink is entered. If reconnectLaunchJob is cancelled by CancellationException
                            // AFTER runReconnect returns freshSink but BEFORE the withLock body
                            // executes (i.e. while awaiting the mutex), freshSink leaks: the
                            // swapSink guard never runs because withLock itself is the CAS point.
                            //
                            // Fix: wrap the entire swap in a try/finally. The `installed` flag is
                            // set true only when swapSink successfully takes ownership of freshSink
                            // (swapSink either installs it or closes it via its own stopRequested
                            // guard). If any exception (including CancellationException) escapes
                            // before swapSink is called, the finally block closes freshSink.
                            var installed = false
                            try {
                                val currentSession = activeAAudioSession
                                // Identity guard: verify the live activeAAudioSession is
                                // still the SAME session this reconnect was launched for. After a
                                // Fix-A timeout, a new session may have been installed — installing
                                // a stale fresh sink into it must be refused. The mismatch path
                                // falls through with installed=false; the finally closes freshSink.
                                // Decision is delegated to shouldInstallReconnectedSink (extracted,
                                // tested independently in WiredDisconnectWedgeFixTest).
                                if (shouldInstallReconnectedSink(currentSession, reconnectOwnerSession)) {
                                    // shouldInstallReconnectedSink guarantees currentSession non-null
                                    // and === reconnectOwnerSession; requireNotNull conveys this to
                                    // the compiler without a nullable smart-cast the compiler cannot
                                    // derive through the extracted helper's Boolean return.
                                    val liveSession = requireNotNull(currentSession)
                                    liveSession.sessionStateMutex.withLock {
                                        liveSession.swapSink(freshSink, scope)
                                        // swapSink either installs freshSink into the live session
                                        // or closes it (stopRequested guard) — either way the sink
                                        // is no longer our responsibility.
                                        installed = true
                                        Log.i(TAG, "reconnectLaunchJob: fresh sink installed via swapSink (inline, no nested launch)")
                                    }
                                } else if (currentSession === null) {
                                    Log.w(TAG, "reconnectLaunchJob: onNewSinkReady — activeAAudioSession is null " +
                                        "(session stopped during recovery); closing fresh sink in finally")
                                    // installed=false → finally will close freshSink
                                } else {
                                    // currentSession !== reconnectOwnerSession: a new session was installed
                                    // after Fix-A timeout. Do NOT corrupt the new session with this stale sink.
                                    Log.w(TAG, "reconnectLaunchJob: onNewSinkReady — session identity mismatch " +
                                        "(reconnect belongs to a session that is no longer active); " +
                                        "closing orphaned fresh sink in finally")
                                    // installed=false → finally will close freshSink
                                }
                            } finally {
                                if (!installed) {
                                    try { freshSink.close() } catch (_: Throwable) {}
                                }
                            }
                        },
                        onReconnectFailed     = {
                            Log.w(TAG, "reconnectLaunchJob: onReconnectFailed — stopping session")
                            // On the all-attempts-exhausted
                            // path NO fresh sink was ever successfully opened or started — every
                            // open()/start() attempt failed. The worker emits
                            // PenitentDenied(RECONNECT_EXHAUSTED, MID_SESSION) onto the ORIGINAL
                            // sink (the same `sink` parameter passed into runReconnect) via
                            // HereticalReconnectWorker.kt's final sink.emitPosture() call, NOT
                            // onto any fresh sink's postureFlow. (The BT/UsbShared short-circuit
                            // also emits onto the original sink for the same reason.)
                            // Stop the session: sets stopRequested=true, which causes the pacing loop
                            // to exit on the next iteration (reconnecting=true but stopRequested
                            // dominates the while-guard). The aaudioSessionJob then completes and
                            // the lifecycle manager propagates SessionCancelled/SessionError upstream.
                            activeAAudioSession?.stop()
                        },
                    )
                }
                Log.d(TAG, "reconnectLaunchJob: reconnectSignal channel closed — exiting")
            }
        }
    }

    /**
     * Launch a native DSD session on the IO dispatcher.
     *
     * Mirrors [launchAAudioSession] exactly (additive). The DSD session
     * is the simplest of the three variants: no reconnect machinery, no float arm. Any previously
     * active session (AudioTrack, AAudio, or DSD) is stopped first (single-session invariant).
     *
     * **Gain, codec-shift, and resampler-filter calls are no-ops for DSD**:
     * `setNativeGain`, `updateGain`, `appendCodecShift` no-op directly on the DSD session.
     * `offerResamplerFilterMode` is a structural no-op for DSD — the DSD path has no resampler,
     * so [activeDsdSession] is never forwarded in [offerResamplerFilterMode] (the session field
     * is simply absent from that fan-out). There is no guard `if (activeDsdSession != null) return`
     * — the no-op is by structural absence, not by a short-circuit check.
     *
     * @param session The [HereticalDsdStreamingSession] to launch.
     * @param onComplete Callback invoked after the session terminates. Called from IO coroutine.
     */
    internal suspend fun launchDsdSession(
        session: HereticalDsdStreamingSession,
        credit: WaywardCredit, // Routes to heretical_* or penitent_* axis family
        onComplete: (HereticalPipelineEvent) -> Unit,
    ) {
        sessionMutex.withLock {
            stopActiveSession()

            val sessionStartTs = System.currentTimeMillis()
            currentSessionStartTs = sessionStartTs
            // DSD sessions always credit as HERETICAL (native DSD is the heretical road).
            emitWaywardSessionStart(credit, session, sessionStartTs)

            activeDsdSession = session
            if (pauseNextSession) {
                session.pause()
                pauseNextSession = false
                controller.setPaused()
            } else {
                controller.startPlaying()
            }
            onSessionInstalled?.invoke(session.currentDiagSnapshot().copy(sessionStartTs = sessionStartTs))

            dsdSessionJob = scope.launch(Dispatchers.IO) {
                Log.d(TAG, "launchDsdSession: starting DSD pacing loop sampleRateHz=${session.sampleRateHz}")
                try {
                    session.start()

                    val event = when {
                        session.state.value == com.voxmachinaaudio.player.heretical.session.SessionState.COMPLETED ->
                            HereticalPipelineEvent.SessionCompleted(0L)
                        session.state.value == com.voxmachinaaudio.player.heretical.session.SessionState.ERROR ->
                            HereticalPipelineEvent.SessionError(session.lastError() ?: "DSD session error")
                        else ->
                            HereticalPipelineEvent.SessionCancelled(0L)
                    }

                    val nowMs = System.currentTimeMillis()
                    val startTs = currentSessionStartTs
                    emitWaywardTelemetry(
                        credit       = credit,
                        session      = session,
                        startTs      = startTs,
                        nowMs        = nowMs,
                        isCompletion = event is HereticalPipelineEvent.SessionCompleted,
                        songId       = if (event is HereticalPipelineEvent.SessionCompleted) queueSource?.currentTrackSongId else null,
                    )

                    // setStopped() here may be the second call if a route-violation recovery in
                    // recoverDeadAudioTrack caused the session to throw (ERROR teardown), AND an
                    // external stop() call from stopActiveSession() also fired concurrently. The
                    // second setStopped() is intentionally idempotent — HereticalController ignores
                    // repeated transitions to the same terminal state.
                    controller.setStopped()
                    mediaSyncProjection.reset()
                    activeDsdSession = null

                    try { onComplete(event) } catch (t: Throwable) {
                        Log.e(TAG, "launchDsdSession: onComplete threw", t)
                    }

                } catch (e: Exception) {
                    Log.e(TAG, "launchDsdSession: unexpected exception from session.start()", e)
                    controller.forceStopped()
                    mediaSyncProjection.reset()
                    activeDsdSession = null
                    try {
                        onComplete(HereticalPipelineEvent.SessionError("${e.javaClass.simpleName}: ${e.message}"))
                    } catch (t: Throwable) {
                        Log.e(TAG, "launchDsdSession: onComplete threw on error path", t)
                    }
                }
            }

            snapshotPollJob = scope.launch(Dispatchers.IO) {
                val sampleRateHz = session.sampleRateHz
                val durationMs = session.probedDurationMs
                while (!session.isTerminal) {
                    val hsnap = com.voxmachinaaudio.player.heretical.session.HereticalSessionSnapshot(
                        positionFrames = session.playbackHeadPositionFrames(),
                        totalFrames = 0L,
                        state = when (session.state.value) {
                            com.voxmachinaaudio.player.heretical.session.SessionState.STREAMING -> HereticalSessionState.PLAYING
                            com.voxmachinaaudio.player.heretical.session.SessionState.COMPLETED,
                            com.voxmachinaaudio.player.heretical.session.SessionState.CANCELLED -> HereticalSessionState.COMPLETED
                            com.voxmachinaaudio.player.heretical.session.SessionState.ERROR -> HereticalSessionState.ERROR
                            else -> HereticalSessionState.IDLE
                        },
                    )
                    mediaSyncProjection.update(hsnap, sampleRateHz, durationMs)
                    kotlinx.coroutines.delay(SNAPSHOT_POLL_MS)
                }
            }

            if (onPostureChanged != null) {
                postureObserverJob = scope.launch(Dispatchers.IO) {
                    // Mirrors launchAAudioSession: do not use drop(1) to skip
                    // the initial Resigned seed, as it creates a badge race — if the routing
                    // listener writes a REAL posture into postureFlow BEFORE this coroutine
                    // subscribes, drop(1) silently consumes the real posture and the badge never
                    // updates. Collect from value 0 (the current StateFlow value at subscription
                    // time) — the initial Resigned(Unknown) transient is valid to deliver;
                    // handlePostureChanged is idempotent on repeated Resigned values.
                    session.postureFlow.collect { posture ->
                        onPostureChanged.invoke(posture)
                    }
                }
            }
        }
    }

    /**
     * Stop the active session and await full AudioTrack release (the session's `finally` calls
     * [HereticalAudioTrackSink.close], which releases — `stop()` alone does not). Idempotent.
     *
     * Suspend so callers can await completion before opening a new session.
     *
     * Serialized by [sessionMutex] so a concurrent [launchSession] (e.g. an
     * auto-advance triggered just before the stop arrives) cannot race past the join
     * and open a new AudioTrack while this stop is tearing down the previous one.
     */
    suspend fun stop() {
        sessionMutex.withLock {
            stopActiveSession()
            controller.setStopped()
            mediaSyncProjection.reset()
        }
    }

    /**
     * Restart [session]'s heard song at [framePosition], only while it is still the active session and the queue still
     * names that song: otherwise a listener's act is under way and does its own restart. With a skip pending the queue
     * names the chosen song, and that one is started.
     */
    private suspend fun restartSession(session: HereticalStreamingSession, framePosition: Long) {
        sessionMutex.withLock {
            val restartFn = onSeekRestart ?: return
            if (activeSession !== session) return
            val skipping = session.isSkipPending
            if (!skipping && queueSource?.currentEntryId != session.join?.heardEntryId) return
            // A pause made since the loop ended is carried to the restarted session.
            if (controller.state.value == HereticalControllerState.Paused) pauseNextSession = true
            skipNextJoin = !skipping && session.join?.nextSongFailed == true
            stopActiveSession()
            controller.setStopped()
            restartFn(framePosition)
        }
    }

    @Volatile private var skipNextJoin = false

    /** Told when a skip stops being pending: what is shown may follow the queue again. */
    @Volatile var onSkipSettled: (() -> Unit)? = null

    val isSkipPending: Boolean get() = activeSession?.isSkipPending == true

    /** What a press led to: nothing taken and nothing moved, a blend under way, or a queue that names nothing. */
    enum class SkipTaken { NOT_TAKEN, BLENDING, NO_TARGET }

    /**
     * Blend into the song the queue names after [move], where the playing session can. Held under [sessionMutex], so no
     * seek, rebuild or stop falls between the admission and the hand-over.
     */
    suspend fun skip(move: () -> Unit): SkipTaken = sessionMutex.withLock {
        val session = activeSession
        val join = session?.join
        val paused = controller.state.value == HereticalControllerState.Paused
        if (join == null || !join.admitsSkip(paused, session.crossfadeAudible) || !join.arrive()) {
            SkipTaken.NOT_TAKEN
        } else {
            move()
            if (join.handOver()) SkipTaken.BLENDING else SkipTaken.NO_TARGET
        }
    }

    /** True once, for the session that restarts a song whose next one failed. */
    fun takeSkipJoin(): Boolean = skipNextJoin.also { skipNextJoin = false }

    /** True while the play head lies within the playing session's crossfade. */
    val isCrossfadeAudible: Boolean get() = activeSession?.crossfadeAudible == true

    /** True while the playing session is writing a song other than the one heard. */
    val isHandOverOpen: Boolean get() = activeSession?.join?.handOverOpen == true

    /** True while the gain stage writes a next song the listener has not yet heard. */
    val isWritingUnheardSong: Boolean
        get() = activeSession?.join?.boundary != null

    /** Push the gain of the song being written while another is still heard; its record carries it to the readout. */
    fun regainWritingSong(rg: com.voxmachinaaudio.player.heretical.session.RgComputed) {
        activeSession?.join?.regain(rg)
    }

    suspend fun closeActiveSessionAndMarkPaused(): Long {
        return sessionMutex.withLock {
            val frame = currentPlaybackHeadFrames()
            stopActiveSession()
            controller.setPaused()
            frame
        }
    }

    fun hasActiveSession(): Boolean =
        activeSession != null || activeAAudioSession != null || activeDsdSession != null

    /** Pause the active session. No-op when no session is active. */
    fun pause() {
        activeSession?.pause()
        activeAAudioSession?.pause()
        activeDsdSession?.pause()
        if (activeSession != null || activeAAudioSession != null || activeDsdSession != null) controller.setPaused()
    }

    /** Resume a paused session. No-op when no session is active or session is not paused. */
    fun resume() {
        activeSession?.resume()
        activeAAudioSession?.resume()
        activeDsdSession?.resume()
        if (activeSession != null || activeAAudioSession != null || activeDsdSession != null) controller.startPlaying()
    }

    /** Update the native output gain on the active session. */
    fun setNativeGain(left: Float, right: Float) {
        activeSession?.setNativeGain(left, right)
        // AAudio path uses updateGain(GainState) — setNativeGain is the legacy scalar path;
        // the AAudio path always uses the gain stage, so no-op here (refreshGain handles it).
        // DSD path — setNativeGain is a no-op;
        // float gain cannot be applied to a 1-bit bitstream. activeDsdSession?.setNativeGain no-ops internally.
        activeDsdSession?.setNativeGain(left, right) // no-op on DSD session
    }

    /**
     * Push a fresh [GainState] to the active session's gain stage.
     *
     * Non-suspend: [HereticalStreamingSession.updateGain] swaps the gain stage's level, under the join's level lock when a
     * join is attached; while a mix is sounding the change waits for its end.
     * No [sessionMutex] needed — this does NOT open or close AudioTracks. A concurrent
     * [launchSession] that nulls [activeSession] between the read and the call is benign:
     * [activeSession] is [@Volatile]; the null-safe `?.` call makes the update a no-op on the
     * old (already-stopped) session, and the new session will be seeded from the gain lambdas
     * at construction time (which already hold the current values).
     *
     * Called by [HereticalPipeline.refreshGain] in response to a gain-control change from the
     * service. Does NOT trigger a session rebuild — gain is always live via [AtomicReference].
     */
    fun refreshGain(state: GainState) {
        activeSession?.updateGain(state)
        activeAAudioSession?.updateGain(state)
        // DSD path — gain is a no-op; HereticalDsdStreamingSession
        // has no gain stage. activeDsdSession not forwarded here.
    }

    /**
     * The filter mode that RUNS in the active session's resampler (the AudioTrack session's, else the AAudio
     * session's), or null when no session holds one. Not the listener's stored preference: after a refused offer the
     * two differ.
     */
    fun runningResamplerFilterMode(): ResamplerFilterMode? =
        activeSession?.activeResampler?.filterMode ?: activeAAudioSession?.resampler?.filterMode

    /** True while an accepted filter-mode offer has not yet drained on the pacing thread (the running mode is still the old one). */
    fun resamplerOfferPending(): Boolean =
        activeSession?.activeResampler?.isFilterModeOfferPending == true ||
            activeAAudioSession?.resampler?.isFilterModeOfferPending == true

    /**
     * Offer a new resampler filter mode to the active session's Iron Furnace.
     *
     * Writes to [com.voxmachinaaudio.player.heretical.transform.HotSwappableResamplerSource.offerFilterMode]
     * via the session's [HereticalStreamingSession.activeResampler] reference. The offer is
     * consumed on the pacing thread at the top of the next [readInterleaved] call — this is
     * the same mechanism the engine uses for mid-session filter-mode changes.
     *
     * Thread-safe: [offerFilterMode] writes an [java.util.concurrent.atomic.AtomicReference].
     * No [sessionMutex] needed — this does NOT open or close AudioTracks. A concurrent
     * [launchSession] that nulls [activeSession] between the read and the call is benign:
     * the @Volatile null-safe `?.` call makes the offer a no-op on the stopped session,
     * and the new session will be constructed with the updated mode already reflected in
     * [HereticalSessionFactory.getResamplerFilterMode].
     *
     * Also forwards to the AAudio session's resampler — both the AudioTrack
     * and AAudio sessions expose a [HotSwappableResamplerSource] via [resampler] for filter-mode
     * hot-swap. No-op when no session is active or when the active session has no resampler.
     *
     * @return null when the offer was queued (or there is nothing to offer to); the typed refusal when the rebuild
     *   under [mode] would pass the resampler's memory ceiling for the running conversion. A refused offer changes
     *   nothing: the session's current mode keeps playing.
     */
    fun offerResamplerFilterMode(
        mode: ResamplerFilterMode,
    ): com.voxmachinaaudio.player.heretical.transform.ResamplerRefusalReason? {
        val fromTrack = activeSession?.activeResampler?.offerFilterMode(mode)
        val fromAAudio = activeAAudioSession?.resampler?.offerFilterMode(mode)
        return fromTrack ?: fromAAudio
    }

    /**
     * Arm the pause-on-install flag for the next [launchSession] call.
     *
     * Called by the service's mini-flip path after capturing the pre-stop pause state, so
     * the rebuilt session starts paused when the previous session was paused. Must be called
     * BEFORE the matching [HereticalPipeline.play] invocation that will trigger [launchSession].
     *
     * The flag is consumed (reset to false) inside [launchSession]'s mutex section —
     * exactly one session is affected.
     */
    fun setPauseNextSession(paused: Boolean) {
        pauseNextSession = paused
    }

    /**
     * Seek to [framePosition] via stop-and-restart. Suspend so the old AudioTrack is fully
     * released (via [stopActiveSession]) before [onSeekRestart] opens a new session.
     *
     * Implements seek-via-restart. AudioTrack in MODE_STREAM does not support
     * mid-buffer repositioning, so a seek requires stopping the current session and
     * starting a new one with a [seekFramePosition] offset applied to the source
     * ([MediaExtractorPcmSource.seekTo]) before the first read. The restart is driven by
     * [onSeekRestart] — provided by [HereticalPipeline], internal to heretical/.
     *
     * No-op when no session is active or [onSeekRestart] is null.
     *
     * The suspend+join in [stopActiveSession] guarantees single-session invariant on
     * the seek-via-restart path.
     *
     * Serialized by [sessionMutex]. The early-exit checks for null session and null
     * restartFn are performed INSIDE the lock so the session ref cannot be nulled by a
     * concurrent [stop] between the check and the [stopActiveSession] call.
     */
    suspend fun seekTo(framePosition: Long) {
        sessionMutex.withLock {
            // seekTo must handle BOTH the AudioTrack and AAudio session.
            // Previously guarded only on activeSession; an AAudio PENITENT session would
            // silently drop the seek request.
            // DSD sessions also support seek-via-restart.
            if (activeSession == null && activeAAudioSession == null && activeDsdSession == null) {
                Log.d(TAG, "seekTo: no active session — no-op")
                return
            }
            val restartFn = onSeekRestart
            if (restartFn == null) {
                Log.d(TAG, "seekTo: no onSeekRestart callback — no-op (V.2 fallback)")
                return
            }
            Log.d(TAG, "seekTo: seek-via-restart at frame=$framePosition")
            // With a skip pending the position asked for is the heard song's: the chosen one starts from its beginning.
            val skipping = isSkipPending
            if (skipping && controller.state.value == HereticalControllerState.Paused) pauseNextSession = true
            // Await full teardown before invoking the restart callback, which will open a new session.
            stopActiveSession()
            controller.setStopped()
            restartFn(if (skipping) 0L else framePosition)
        }
    }

    /**
     * Rebuild the active session at the current playback position due to a configuration or
     * policy change.
     *
     * ## Mechanism
     *
     * Session-scoped decisions are assembled once at create time in
     * [com.voxmachinaaudio.player.heretical.session.HereticalSessionFactory]. A mid-track
     * DSP toggle or fidelity-policy change therefore needs a rebuild to affect the active stream.
     * This method restarts the session at the current head position, causing
     * [HereticalSessionFactory.create] to re-read the live config/policy lambdas.
     *
     * ## Single-lock guarantee
     *
     * The entire [stopActiveSession] (which joins the pacing thread) → [onSeekRestart]
     * (which rebuilds the session using the current configuration/policy) runs INSIDE ONE
     * [sessionMutex] span, mirroring the [seekTo] template exactly. Splitting the stop and
     * rebuild into two separate lock acquisitions would allow the pacing thread to still be
     * running when processor [destroy()] executes — a native use-after-free.
     *
     * ## No-op conditions
     *
     * Returns immediately (no session started, no lock acquired beyond the guard) when:
     * - No session is currently active.
     * - [onSeekRestart] is null (pre-wired state, should not occur in production).
     *
     * ## Gain exclusion
     *
     * Gain parameters (ReplayGain only — DVC and channel balance were removed from the heretical
     * path) are applied live via [HereticalGainStage]'s [AtomicReference] and do NOT
     * require a rebuild for ordinary gain changes. **Exception:** when
     * a PENITENT integer-passthrough session is active and ReplayGain becomes active
     * (`freshRg.active == true`), [HereticalPipeline.refreshGain] launches a rebuild via the
     * pipeline's service scope to upgrade the session to the float arm — the only arm where a
     * gain stage is wired. This is NOT the DSP-processor path.
     *
     * @return `true` when a rebuild was installed (stop → restart at current position);
     *   `false` when the early-return no-op conditions prevented a rebuild.
     */
    // Return Boolean so the caller can detect failure and emit truthful state.
    suspend fun rebuildForConfigChange(): Boolean {
        sessionMutex.withLock {
            // rebuildForConfigChange must handle BOTH the AudioTrack and
            // AAudio session paths. Previously guarded only on activeSession — an AAudio
            // PENITENT session would silently no-op on DSP toggle.
            // DSD path is DSP-ineligible (the dspActive gate in the
            // factory pre-empts DSD when DSP is active), so a DSD session cannot reach this
            // path in production. Included in the null guard for correctness and symmetry.
            if (activeSession == null && activeAAudioSession == null && activeDsdSession == null) {
                Log.d(TAG, "rebuildForConfigChange: no active session — no-op")
                return false
            }
            val restartFn = onSeekRestart
            if (restartFn == null) {
                Log.d(TAG, "rebuildForConfigChange: no onSeekRestart callback — no-op")
                return false
            }
            // Capture the current absolute position (includes seek-base offset) BEFORE
            // stopActiveSession() nulls the session reference. This is the restart frame.
            // currentPlaybackHeadFrames() returns a real position
            // for the AAudio path (seekBaseFrames + _framesWritten, both output-domain).
            val currentFrame = currentPlaybackHeadFrames()
            // Capture pause state before stop so the rebuilt session can be restored
            // to paused. Config/policy rebuilds while paused should NOT auto-start playback
            // after the rebuild. Only captures true when actually Paused —
            // Playing and other states restart in the normal playing posture.
            val wasPaused = controller.state.value == HereticalControllerState.Paused
            Log.d(TAG, "rebuildForConfigChange: rebuild at frame=$currentFrame wasPaused=$wasPaused")
            if (wasPaused) pauseNextSession = true // consumed by launchSession
            // CRITICAL: stopActiveSession() joins the pacing thread.
            // restartFn() rebuilds the session at the captured frame using the current configuration/policy.
            // Both MUST be inside this single lock span — never split across two acquisitions.
            stopActiveSession()
            controller.setStopped()
            restartFn(currentFrame)
            return true
        }
    }

    /**
     * Forward a mid-session BT codec-config change to the active session.
     *
     * Called from the service's `BluetoothA2dp.ACTION_CODEC_CONFIG_CHANGED` receiver when
     * [outputOwner == Heretical]. The shift is appended to the session's codec-shift history
     * (static-target rule: no teardown, observability-only).
     *
     * Returns `true` iff the shift was actually recorded on the active AudioTrack session — the
     * only path where [appendCodecShift] is called and diagnostics carry a meaningful update.
     * Returns `false` for every early-return no-op branch (AAudio active, native DSD active, no
     * session). The caller ([HereticalPipeline.notifyCodecShift]) MUST skip the diagnostics
     * re-emit when this returns `false`; otherwise a native-DSD session with a non-wired route
     * already in [_diagnostics] would be re-published with [isNativeDsd]=true on the BT route
     * (a false fidelity claim).
     */
    fun notifyCodecShift(shift: HereticalCodecShift): Boolean {
        val session = activeSession
        if (session == null) {
            if (activeAAudioSession != null) {
                // An AAudio (PENITENT) session is active — codec-shift history is not tracked
                // on the AAudio path (no appendCodecShift on HereticalAAudioStreamingSession).
                Log.d(TAG, "notifyCodecShift: AAudio session active — codec-shift history not " +
                    "tracked on AAudio path; no re-emit " +
                    "(from=${shift.fromCodec?.displayName} to=${shift.toCodec?.displayName})")
            } else if (activeDsdSession != null) {
                // DSD session active — codec-shift history is not
                // tracked on the DSD path (no appendCodecShift on HereticalDsdStreamingSession).
                Log.d(TAG, "notifyCodecShift: DSD session active — codec-shift history not " +
                    "tracked on native DSD path; no re-emit " +
                    "(from=${shift.fromCodec?.displayName} to=${shift.toCodec?.displayName})")
            } else {
                Log.d(TAG, "notifyCodecShift: no active session — shift ignored; no re-emit " +
                    "(from=${shift.fromCodec?.displayName} to=${shift.toCodec?.displayName})")
            }
            return false
        }
        session.appendCodecShift(shift)
        return true
    }

    /**
     * Return a [HereticalDiagnosticsSnapshot] enriched with the current codec-shift history
     * from the active session, or null when no session is active.
     *
     * Used by [HereticalPipeline.notifyCodecShift] to re-emit updated diagnostics after
     * recording a shift.
     */
    fun currentDiagSnapshotOrNull() =
        // Return AAudio session snapshot when active, AudioTrack otherwise.
        // DSD snapshot checked before AudioTrack arm.
        activeAAudioSession?.currentDiagSnapshot()
            ?: activeDsdSession?.currentDiagSnapshot()
            ?: activeSession?.currentDiagSnapshot()

    /**
     * The output sample rate of the currently active session, or null when no session is active.
     *
     * Used by [HereticalPipeline.currentSessionSampleRateHz] so the service's
     * [requestSeekTo] and the VM's [seekToMs] convert ms → frames at the REAL probed rate
     * rather than the 48 kHz codec-fallback constant.
     *
     * Reads from the AAudio session when active, so the realized 48k rate
     * (or diverged rate, e.g. 44.1k on a HAL that reports differently) is used for
     * ms → frames conversion. Without this, seekToMs computed frames at the wrong rate
     * when a PENITENT session was active, causing the mini-flip to restart at an incorrect
     * position. The null-safe priority chain returns the AAudio rate first, falling through
     * to AudioTrack, then null.
     */
    fun currentSessionSampleRateHz(): Int? =
        // AAudio session first, then DSD (byte-rate = bitClock/8), then AudioTrack.
        activeAAudioSession?.sampleRateHz
            ?: activeDsdSession?.sampleRateHz // Byte-rate for ms→frames
            ?: activeSession?.sampleRateHz


    /**
     * Current absolute playback head position in frames from the active session.
     *
     * Returns 0L when no session is active (safe for the stop-then-restart callers that
     * capture position BEFORE [stopActiveSession] nulls [activeSession]).
     *
     * Mirrors the `activeSession!!.playbackHeadPositionFrames()` call in
     * [rebuildForConfigChange] so service-side callers (mini-flip) can capture position
     * without needing to call [rebuildForConfigChange] on the config-change path.
     *
     * ## AAudio (PENITENT) position
     *
     * [HereticalAAudioStreamingSession.playbackHeadPositionFrames]
     * is now a live property backed by [HereticalAAudioStreamingSession._framesWritten]
     * (a [@Volatile] output-frame counter incremented by the pacing loop) plus
     * [HereticalAAudioStreamingSession.seekBaseFrames] (output-domain, matching the
     * AudioTrack path's contract). A mini-flip during a PENITENT session therefore
     * captures the real output-domain position and restarts at ~frame N, not frame 0.
     */
    fun currentPlaybackHeadFrames(): Long =
        // With a skip pending, a restart takes the queue's song from its beginning.
        if (isSkipPending) 0L else activeAAudioSession?.playbackHeadPositionFrames
            ?: activeDsdSession?.playbackHeadPositionFrames()
            ?: activeSession?.playbackHeadPositionFrames()
            ?: 0L

    /**
     * Signal the active session to stop, null the refs, then join the session job until the IO
     * coroutine's finally block has run [HereticalAudioTrackSink.close] (which performs
     * `AudioTrack.release()` — `stop()` alone does not).
     *
     * The join guarantees the old AudioTrack is fully released before this
     * function returns. Running under [NonCancellable] so a concurrent scope cancellation
     * cannot abort the teardown mid-join and leave a zombie AudioTrack.
     *
     * One-chunk latency (~85 ms at 4096 frames / 48 kHz) before [stopRequested] is checked
     * in the pacing loop — acceptable for skip/seek UX. Join ensures release completes.
     */
    private suspend fun stopActiveSession() {
        // Stop whichever session variant is active (AudioTrack, AAudio, or DSD).
        val session = activeSession
        val aaudioSession = activeAAudioSession
        val dsdSession = activeDsdSession
        session?.stop()       // sets stopRequested = true (non-blocking)
        aaudioSession?.stop()
        dsdSession?.stop()    // Same signal for DSD path
        if (session == null && aaudioSession == null && dsdSession == null) return
        val job = sessionJob
        val aaudioJob = aaudioSessionJob
        val dsdJob = dsdSessionJob
        val pollJob = snapshotPollJob
        val postureJob = postureObserverJob
        val reconnectJob = reconnectLaunchJob
        sessionJob = null
        aaudioSessionJob = null
        dsdSessionJob = null
        snapshotPollJob = null
        postureObserverJob = null
        reconnectLaunchJob = null
        activeSession = null
        activeAAudioSession = null
        activeDsdSession = null
        if (session?.isSkipPending == true) onSkipSettled?.invoke()
        // Await the IO coroutine's finally block under NonCancellable so scope cancellation
        // cannot interrupt the teardown. The pacing-loop join (AudioTrack `job` / AAudio
        // `aaudioJob`) is what prevents concurrent AudioTrack instances and serialises sink
        // ownership; BOTH pacing joins are BOUNDED (see
        // PACING_JOIN_TIMEOUT_MS) so no producer-thread strand can ever again hang every command
        // under sessionMutex — the field wedge was an unbounded aaudioJob.join().
        // Also cancel+join snapshotPollJob so no mediaSyncProjection.update()
        // fires past teardown. Poll loop checks session.isTerminal — session.stop() sets
        // stopRequested which causes isTerminal to become true, so the poll loop exits naturally;
        // the cancel+join here is the hard guarantee that covers the gap between stop() and
        // the isTerminal transition (up to one 250ms tick).
        // Cancel+join postureObserverJob so no onPostureChanged fires past teardown.
        // Cancel+join reconnectLaunchJob so no in-flight reconnect attempt fires past teardown.
        // reconnectLaunchJob exits naturally when the channel is closed (session.start() finally)
        // or on cancellation here — both paths are safe.
        // reconnectJob?.join() is BOUNDED at RECONNECT_JOIN_TIMEOUT_MS
        // because the reconnect coroutine may be stuck in an uninterruptible JNI nativeOpen against
        // an absent wired device. After the timeout teardown proceeds; the orphaned native open
        // self-closes on its own IO thread (leak/UAF-safe — nativeOpen returns an error and closes
        // its fd before returning, regardless of whether the Kotlin side has joined).
        if (job != null || aaudioJob != null || dsdJob != null || pollJob != null || postureJob != null || reconnectJob != null) {
            withContext(NonCancellable) {
                pollJob?.cancel()       // Cancel poll loop first (non-blocking)
                postureJob?.cancel()    // Cancel posture observer (non-blocking)
                reconnectJob?.cancel()  // Cancel reconnect-launch coroutine (non-blocking)

                // Bound the AudioTrack pacing-loop join. The AudioTrack path has an
                // inline DEAD_OBJECT recovery loop, which removes the old "AudioTrack always
                // exits ~85ms" guarantee. The recovery loop checks stopRequested at the top of every
                // attempt and backoff, so it exits promptly on stop — but a blocking JNI
                // AudioTrack.build/play/write cannot be interrupted from here, so the join is bounded:
                // on timeout teardown proceeds and the orphaned recreate self-closes on its own IO
                // thread (its finally releases the track). leak/UAF-safe (close() idempotent).
                if (!boundedJoin(job, PACING_JOIN_TIMEOUT_MS)) {
                    Log.w(TAG, "stopActiveSession: AudioTrack pacing job join timed out " +
                        "(${PACING_JOIN_TIMEOUT_MS}ms) — proceeding; orphaned recovery self-closes")
                }

                // Bound the AAudio pacing-loop join — THE job that wedged
                // in the field. That cause is removed (the producer now wakes and
                // returns Reconnecting/Closed on disconnect), so this bound is defense-in-depth.
                // On timeout, force-close the LIVE sink: close() is idempotent (closing_.exchange,
                // double-close safe) and calls wakeProducer(), so a stranded producer unblocks
                // (returns Closed) and the re-join completes. stopRequested is already set, so the
                // pacing loop exits even if a reconnect was mid-flight (the top-of-loop guard breaks
                // the survival park). The sink ref is read from the captured `aaudioSession` local
                // (activeAAudioSession was nulled above); no further swap can install a new sink
                // because session.stop() set stopRequested and swapSink refuses on stopRequested.
                if (!boundedJoin(aaudioJob, PACING_JOIN_TIMEOUT_MS)) {
                    val liveSink = aaudioSession?.currentSink
                    Log.w(TAG, "stopActiveSession: AAudio pacing job join timed out " +
                        "(${PACING_JOIN_TIMEOUT_MS}ms) — force-closing live sink to wake the " +
                        "stranded producer (defense-in-depth)")
                    try { liveSink?.close() } catch (t: Throwable) {
                        Log.w(TAG, "stopActiveSession: force-close of live sink threw", t)
                    }
                    // BOUNDED re-join: close() woke the producer, so this
                    // normally completes in ms. The bound covers the pathological case where close()
                    // threw before its own wakeProducer() — proceed rather than hang forever under
                    // NonCancellable (which would re-wedge every command on sessionMutex). A still-
                    // parked producer is then a bounded orphan holding no Kotlin lock.
                    if (!boundedJoin(aaudioJob, FORCE_CLOSE_REJOIN_TIMEOUT_MS)) {
                        Log.w(TAG, "stopActiveSession: AAudio re-join after force-close timed out " +
                            "(${FORCE_CLOSE_REJOIN_TIMEOUT_MS}ms) — proceeding; producer orphaned " +
                            "(parked native thread, no Kotlin lock held)")
                    }
                }

                // Bound the DSD pacing-loop join. The DSD path uses
                // blocking AudioTrack.write() (MODE_STREAM) — stop() sets stopRequested so the
                // pacing loop exits at the top of the next iteration (~one chunk latency, ≤10 ms).
                // The bound covers the pathological case of a stalled AudioTrack.write() JNI call.
                // No force-close re-join needed: the DSD sink has no wakeProducer mechanism
                // (AudioTrack.write() is synchronously bounded by its own internal timeout).
                if (!boundedJoin(dsdJob, PACING_JOIN_TIMEOUT_MS)) {
                    Log.w(TAG, "stopActiveSession: DSD pacing job join timed out " +
                        "(${PACING_JOIN_TIMEOUT_MS}ms) — proceeding; orphaned write self-returns")
                }

                pollJob?.join()
                postureJob?.join()
                // Bounded join — reconnect coroutine may be stuck in uninterruptible
                // JNI nativeOpen against an absent device. 5 s exceeds worst-case reconnect
                // window (~2.9 s); after timeout teardown proceeds, orphaned open self-closes.
                boundedJoin(reconnectJob, RECONNECT_JOIN_TIMEOUT_MS)
            }
        }
    }


    /**
     * Emit a session-start row routed by [credit] (total-and-exclusive).
     *
     * HERETICAL credit → [HereticalSanctumEmitter.recordHereticalSessionStart] with `ts` and
     * `session.resolvedDeviceKey` (null for non-USB routes or un-witnessed DACs).
     *
     * PENITENT credit → [HereticalSanctumEmitter.recordPenitentSessionStart] with the same args.
     *
     * Non-blocking: delegates to [sanctumWriter] which uses sanctumReaderScope.launch internally.
     * No-op when [sanctumWriter] is null.
     *
     * @param credit [WaywardCredit.HERETICAL] or [WaywardCredit.PENITENT] (total-and-exclusive).
     * @param session Either [HereticalStreamingSession] or [HereticalAAudioStreamingSession];
     *   resolvedDeviceKey is accessed via the session's own property (same field on both types).
     * @param ts Session-open epoch-ms.
     */
    private fun emitWaywardSessionStart(
        credit: WaywardCredit,
        session: HereticalStreamingSession,
        ts: Long,
    ) {
        val emitter = sanctumWriter ?: return
        val deviceKey = session.resolvedDeviceKey
        when (credit) {
            WaywardCredit.HERETICAL -> emitter.recordHereticalSessionStart(ts, deviceKey)
            WaywardCredit.PENITENT  -> emitter.recordPenitentSessionStart(ts, deviceKey)
        }
    }

    /**
     * Overload of [emitWaywardSessionStart] for [HereticalAAudioStreamingSession] (PENITENT path).
     *
     * Dispatches to [HereticalSanctumEmitter.recordPenitentSessionStart] when credit is PENITENT,
     * or [HereticalSanctumEmitter.recordHereticalSessionStart] when HERETICAL (defensive — AAudio
     * sessions should always be PENITENT in practice, but total-and-exclusive applies regardless).
     */
    private fun emitWaywardSessionStart(
        credit: WaywardCredit,
        session: HereticalAAudioStreamingSession,
        ts: Long,
    ) {
        val emitter = sanctumWriter ?: return
        val deviceKey = session.resolvedDeviceKey
        when (credit) {
            WaywardCredit.HERETICAL -> emitter.recordHereticalSessionStart(ts, deviceKey)
            WaywardCredit.PENITENT  -> emitter.recordPenitentSessionStart(ts, deviceKey)
        }
    }

    /**
     * Overload of [emitWaywardSessionStart] for [HereticalDsdStreamingSession] (HERETICAL path).
     *
     * Native DSD sessions always credit as HERETICAL;
     * the pre-emptive fork in [HereticalSessionFactory.create] wires [WaywardCredit.HERETICAL]
     * for all DSD sessions. The [credit] parameter is forwarded exactly per the credit contract
     * (total-and-exclusive — caller determines credit, not this overload).
     */
    private fun emitWaywardSessionStart(
        credit: WaywardCredit,
        session: HereticalDsdStreamingSession,
        ts: Long,
    ) {
        val emitter = sanctumWriter ?: return
        val deviceKey = session.resolvedDeviceKey
        when (credit) {
            WaywardCredit.HERETICAL -> emitter.recordHereticalSessionStart(ts, deviceKey)
            WaywardCredit.PENITENT  -> emitter.recordPenitentSessionStart(ts, deviceKey)
        }
    }

    /**
     * Emit listening-interval and optional completion rows routed by [credit].
     *
     * Called after [HereticalStreamingSession.start] or [HereticalAAudioStreamingSession.start]
     * returns on the normal-end path (NOT on the exception-catch path).
     *
     * HERETICAL credit:
     * - Always emits [HereticalSanctumEmitter.recordHereticalListening] when [startTs] > 0.
     * - Emits [HereticalSanctumEmitter.recordHereticalCompletion] when [isCompletion] is true
     *   (natural-EOS only).
     *
     * PENITENT credit:
     * - Always emits [HereticalSanctumEmitter.recordPenitentListening] when [startTs] > 0.
     *   The `value` column carries [PenitentGrantState.telemetryValue] derived from
     *   [session.terminalPosture] via [PenitentGrantState.fromPosture].
     * - Emits [HereticalSanctumEmitter.recordPenitentCompletion] when [isCompletion] is true
     *   (natural-EOS only; value = grantState.telemetryValue).
     *
     * Non-blocking: delegates to [sanctumWriter]. No-op when [sanctumWriter] is null or
     * [startTs] ≤ 0 (session never recorded a start timestamp).
     *
     * `terminalPosture` is read from the session property (captured INSIDE `start()`
     * BEFORE the teardown `finally` block; NOT from `postureFlow.value` which races to Closed).
     *
     * @param startTs   Session-open epoch-ms (from [currentSessionStartTs]).
     * @param nowMs     Current epoch-ms (session-end).
     * @param isCompletion true when [HereticalPipelineEvent.SessionCompleted] was the terminal event.
     * @param songId    Song ID of the completed track (read before advance()); null if unavailable.
     */
    private fun emitWaywardTelemetry(
        credit: WaywardCredit,
        session: HereticalStreamingSession,
        startTs: Long,
        nowMs: Long,
        isCompletion: Boolean,
        songId: Long?,
    ) {
        val emitter = sanctumWriter ?: return
        val deviceKey = session.resolvedDeviceKey
        // Read the base snapshot's sourceFormatLabel —
        // constructor-captured pre-playback, stable on completion AND error/cancel.
        // Do NOT use currentDiagSnapshot() — that rebuilds codec-shift history (unnecessary cost).
        val sourceFormatLabel = session.heard.record.diagnostics.sourceFormatLabel
        when (credit) {
            WaywardCredit.HERETICAL -> {
                if (startTs > 0L) emitter.recordHereticalListening(startTs, nowMs, deviceKey, sourceFormatLabel)
                if (isCompletion) emitter.recordHereticalCompletion(nowMs, songId, deviceKey)
            }
            WaywardCredit.PENITENT -> {
                val grantState = PenitentGrantState.fromPosture(session.terminalPosture)
                if (startTs > 0L) emitter.recordPenitentListening(startTs, nowMs, deviceKey, grantState, sourceFormatLabel)
                if (isCompletion) emitter.recordPenitentCompletion(nowMs, songId, deviceKey, grantState)
            }
        }
    }

    /**
     * One song of a session has ended for the listener and the next has begun: close the first's listening row and
     * completion, open the next's row, and publish the next's diagnostics. Pacing thread; the writers do not block.
     */
    private fun handOverListening(
        credit: WaywardCredit,
        session: HereticalStreamingSession,
        previous: com.voxmachinaaudio.player.heretical.session.HereticalSongRecord,
    ) {
        val now = System.currentTimeMillis()
        val startTs = currentSessionStartTs
        sanctumWriter?.let { emitter ->
            // Only HERETICAL sessions are joined.
            if (credit == WaywardCredit.HERETICAL) {
                val label = previous.diagnostics.sourceFormatLabel
                if (startTs > 0L) emitter.recordHereticalListening(startTs, now, session.resolvedDeviceKey, label)
                if (!previous.skipped) emitter.recordHereticalCompletion(now, previous.songId, session.resolvedDeviceKey)
                emitter.recordHereticalSessionStart(now, session.resolvedDeviceKey)
            }
        }
        if (previous.skipped) onSkipSettled?.invoke()
        currentSessionStartTs = now
        // Through the session, so what it holds live (the codec history) is carried.
        onSongHeard?.invoke(session.currentDiagSnapshot().copy(sessionStartTs = now))
    }

    /**
     * Overload of [emitWaywardTelemetry] for [HereticalAAudioStreamingSession] (PENITENT path).
     *
     * `terminalPosture` is read from [HereticalAAudioStreamingSession.terminalPosture] (captured
     * inside [HereticalAAudioStreamingSession.start] at outcome-determination, BEFORE the teardown
     * `finally` block calls `sink.close()` — the correct capture site).
     */
    private fun emitWaywardTelemetry(
        credit: WaywardCredit,
        session: HereticalAAudioStreamingSession,
        startTs: Long,
        nowMs: Long,
        isCompletion: Boolean,
        songId: Long?,
    ) {
        val emitter = sanctumWriter ?: return
        val deviceKey = session.resolvedDeviceKey
        // Read the base diagnosticSnapshot directly —
        // constructor-captured at session creation, populated pre-playback, stable on all
        // terminal states (completion / error / cancel). AAudio path: diagnosticSnapshot IS
        // currentDiagSnapshot() per HereticalAAudioStreamingSession.kt:1025 — one field access.
        val sourceFormatLabel = session.diagnosticSnapshot.sourceFormatLabel
        when (credit) {
            WaywardCredit.HERETICAL -> {
                if (startTs > 0L) emitter.recordHereticalListening(startTs, nowMs, deviceKey, sourceFormatLabel)
                if (isCompletion) emitter.recordHereticalCompletion(nowMs, songId, deviceKey)
            }
            WaywardCredit.PENITENT -> {
                val grantState = PenitentGrantState.fromPosture(session.terminalPosture)
                if (startTs > 0L) emitter.recordPenitentListening(startTs, nowMs, deviceKey, grantState, sourceFormatLabel)
                if (isCompletion) emitter.recordPenitentCompletion(nowMs, songId, deviceKey, grantState)
            }
        }
    }

    /**
     * Overload of [emitWaywardTelemetry] for [HereticalDsdStreamingSession] (HERETICAL path).
     *
     * Native DSD sessions credit as HERETICAL.
     * `terminalPosture` is captured inside [HereticalDsdStreamingSession.start] BEFORE the
     * teardown `finally` block (the correct capture site — mirrors the AudioTrack overload).
     * DSD sessions cannot carry a PENITENT credit (the fork returns before `createForPenitent`
     * is called), so the PENITENT branch is defensive-only.
     */
    private fun emitWaywardTelemetry(
        credit: WaywardCredit,
        session: HereticalDsdStreamingSession,
        startTs: Long,
        nowMs: Long,
        isCompletion: Boolean,
        songId: Long?,
    ) {
        val emitter = sanctumWriter ?: return
        val deviceKey = session.resolvedDeviceKey
        val sourceFormatLabel = session.diagnosticSnapshot.sourceFormatLabel
        when (credit) {
            WaywardCredit.HERETICAL -> {
                if (startTs > 0L) emitter.recordHereticalListening(startTs, nowMs, deviceKey, sourceFormatLabel)
                if (isCompletion) emitter.recordHereticalCompletion(nowMs, songId, deviceKey)
            }
            WaywardCredit.PENITENT -> {
                // Defensive: DSD sessions should never carry PENITENT credit.
                // terminalPosture is only meaningful on PENITENT paths; use NATIVE as safe default.
                val grantState = PenitentGrantState.fromPosture(session.terminalPosture)
                if (startTs > 0L) emitter.recordPenitentListening(startTs, nowMs, deviceKey, grantState, sourceFormatLabel)
                if (isCompletion) emitter.recordPenitentCompletion(nowMs, songId, deviceKey, grantState)
            }
        }
    }

    private fun buildSnapshot(session: HereticalStreamingSession): HereticalSessionSnapshot {
        // positionFrames sourced from AudioTrack.getPlaybackHeadPosition() via
        // HereticalStreamingSession.playbackHeadPositionFrames(). The 32-bit unsigned
        // AudioTrack counter is zero-extended to Long inside the sink method.
        // totalFrames is not directly available from AudioTrack — leave as 0L; the session's
        // targetFrames drives the stop predicate, not this field.
        return HereticalSessionSnapshot(
            positionFrames = session.playbackHeadPositionFrames(),
            totalFrames = 0L,
            state = when (session.state.value) {
                com.voxmachinaaudio.player.heretical.session.SessionState.IDLE -> HereticalSessionState.IDLE
                com.voxmachinaaudio.player.heretical.session.SessionState.STREAMING -> HereticalSessionState.PLAYING
                com.voxmachinaaudio.player.heretical.session.SessionState.PAUSED -> HereticalSessionState.IDLE // mapped; PAUSED not in HereticalSessionState
                com.voxmachinaaudio.player.heretical.session.SessionState.COMPLETED -> HereticalSessionState.COMPLETED
                com.voxmachinaaudio.player.heretical.session.SessionState.CANCELLED -> HereticalSessionState.COMPLETED
                com.voxmachinaaudio.player.heretical.session.SessionState.ERROR -> HereticalSessionState.ERROR
            },
        )
    }
}
