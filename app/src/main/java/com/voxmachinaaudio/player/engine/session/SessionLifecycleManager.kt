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

package com.voxmachinaaudio.player.engine.session

import android.util.Log
import com.voxmachinaaudio.player.VoxLog
import com.voxmachinaaudio.player.audio.ScannerResult
import com.voxmachinaaudio.player.audio.StreamSpec
import com.voxmachinaaudio.player.audio.diagnostics.EngineDiagnosticsPublisher
import com.voxmachinaaudio.player.audio.diagnostics.PacingDiagnostics
import com.voxmachinaaudio.player.audio.diagnostics.RenderTruth
import com.voxmachinaaudio.player.audio.diagnostics.ResamplerConfiguration
import com.voxmachinaaudio.player.audio.source.BufferedByteSourcePipeline
import com.voxmachinaaudio.player.audio.source.BufferedSourcePipeline
import com.voxmachinaaudio.player.audio.source.SwappableByteSource
import com.voxmachinaaudio.player.audio.source.SwappablePcmSource
import com.voxmachinaaudio.player.engine.EngineError
import com.voxmachinaaudio.player.engine.RecoveryBookmark
import com.voxmachinaaudio.player.engine.regime.evaluateClockProof
import com.voxmachinaaudio.player.engine.SessionCompletionEvent
import com.voxmachinaaudio.player.engine.coordinator.CoordinatorEvent
import com.voxmachinaaudio.player.engine.queue.QueueEvent
import com.voxmachinaaudio.player.engine.queue.TrackQueue
import com.voxmachinaaudio.player.engine.regime.TransportRegime
import com.voxmachinaaudio.player.engine.regime.deriveRateSwitchOutcome
import com.voxmachinaaudio.player.engine.regime.label
import com.voxmachinaaudio.player.engine.workflow.OneFilePlaybackOrchestrator
import com.voxmachinaaudio.player.engine.workflow.OneFilePlaybackResult
import com.voxmachinaaudio.player.common.DecodeEndWitness
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.concurrent.TimeUnit

/**
 * Owns session lifecycle for [com.voxmachinaaudio.player.engine.PlaybackEngine].
 *
 * Contains the session start/stop/
 * invalidate/cleanup flow ([executeStartSession], [executeStopSession],
 * [executeInvalidateSession], [cleanupSessionState]) and all session-scoped
 * mutable state: pipeline references, session flags, the [trialJob] + [snapshotJob]
 * coroutines, and the single-owner cleanup CAS gate.
 *
 * **Thread model:**
 * - [executeStartSession]: runs on the session-creation coroutine's IO thread,
 *   synchronously inside the installer's section-4 `SessionCreated` cascade
 *   (`SessionCreationDispatcher.installBuild` → `onEvent` → `StartSession`), and
 *   from tests directly; launches [trialJob] on Dispatchers.IO which owns the
 *   pacing loop.
 * - [executeStopSession], [executeInvalidateSession]: reached from Main, from queue
 *   coroutines, and — through `QueueEventBridge.drainPostCallbackCommands` →
 *   `executeQueueStopSession` → `StopRequested` — from the pacing thread itself.
 * - [cleanupSessionState]: called from trialJob's `finally` (IO); from the start
 *   path's own catch when a claimed START_PATH adoption
 *   aborts before the pacing loop exists; from [executeInvalidateSession]'s
 *   no-owner branch; or from [executeStopSession]'s no-owner branch. Admission for a
 *   START_PATH adoption is [cleanupOwnerClaimed] — shared by the loop's `finally`
 *   and the start path's own catch, whichever of the two actually runs for that
 *   adoption. Admission for a never-claimed (`startOwner == null`) adoption is the
 *   [startOwner] claim itself, taken by whichever of [executeStopSession] /
 *   [executeInvalidateSession] reaches it first.
 *
 * **Single-owner cleanup:** exactly one caller runs [cleanupSessionState]
 * per adopted session. A START_PATH adoption is cleaned under [cleanupOwnerClaimed] —
 * by the pacing loop's `finally` if it ran, or by [executeStartSession]'s own catch
 * if the start aborted first; [executeStopSession] and [executeInvalidateSession]
 * never admit a START_PATH adoption (their claim on [startOwner] fails). An
 * unclaimed (`startOwner == null`) adoption is cleaned by whichever of
 * [executeStopSession] / [executeInvalidateSession] wins the [startOwner] claim
 * (null → NO_OWNER_CLEANUP); a start arriving after that claim is refused without
 * writing a field. The claim is reset only at adoption ([publishAdoptedSession]).
 */
internal class SessionLifecycleManager(
    private val scope: CoroutineScope,
    private val diagnosticsPublisher: EngineDiagnosticsPublisher,
    private val onSessionActiveChangedCallback: () -> ((Boolean) -> Unit)?,
    private val onSessionEndedCallback: () -> ((Boolean) -> Unit)?,
    private val getScrobbleListener: () -> com.voxmachinaaudio.player.audio.scrobble.ScrobbleEventListener?,
    private val getActiveScrobbleMetadata: () -> com.voxmachinaaudio.player.audio.scrobble.ScrobbleMetadata?,
    private val getScrobbleEndedViaTransition: () -> Boolean,
    private val setScrobbleEndedViaTransition: (Boolean) -> Unit,
    private val emitSessionCompleted: (SessionCompletionEvent) -> Unit,
    private val dispatchCoordinatorEvent: (CoordinatorEvent) -> Unit,
    private val updateCoordinatorSessionSnapshot: (com.voxmachinaaudio.player.engine.session.SessionSnapshot?) -> Unit,
    private val publishCoordinatorSnapshot: () -> Unit,
    private val addCoordinatorError: (EngineError) -> Unit,
    private val dispatchQueueEvent: (QueueEvent) -> Unit,
    private val getQueueMode: () -> Boolean,
    private val getQueueSessionGeneration: () -> Long,
    private val getCurrentGeneration: () -> Long,
    private val getQueueSnapshot: () -> TrackQueue,
    // The raw queue index of the AUDIBLE track,
    // for the recovery bookmark readers. In the commit-to-ear window of every drain-swap commit the queue pointer already
    // names B while A sounds; the bridge's resolver names A. Everywhere else it is the snapshot's currentIndex, which is
    // also the default.
    private val getAudibleQueueIndex: () -> Int = { getQueueSnapshot().currentIndex },
    private val getFileMode: () -> Boolean,
    private val setFileMode: (Boolean) -> Unit,
    private val getOrchestrator: () -> OneFilePlaybackOrchestrator?,
    private val publishWorkflowSnapshot: () -> Unit,
    private val getRecoveryBookmark: () -> RecoveryBookmark?,
    private val setRecoveryBookmark: (RecoveryBookmark?) -> Unit,
    private val getPendingRecoverySeekMs: () -> Long?,
    private val setPendingRecoverySeekMs: (Long?) -> Unit,
    private val getPendingStartSeekFrame: () -> Long?,
    private val setPendingStartSeekFrame: (Long?) -> Unit,
    // §SC16 Living Volume: ms-domain seek staged for adopt-time conversion using new session rate.
    private val getPendingStartSeekPositionMs: () -> Long?,
    private val setPendingStartSeekPositionMs: (Long?) -> Unit,
    // §SC16 Living Volume preserve-pause: when true, pause new session BEFORE session.start()
    // so the pacing loop's first iteration enters the pause sub-loop with no audio leak.
    // DVC toggle is volume config, not transport — it must not act as a play button.
    private val getPendingStartPaused: () -> Boolean,
    private val setPendingStartPaused: (Boolean) -> Unit,
    private val seekTo: (Long) -> Unit,
    private val getCurrentSampleRateHz: () -> Int?,
    private val getLastKnownOutputRateHz: () -> Int,
    private val getCurrentSpec: () -> StreamSpec?,
    private val getCurrentScannerResult: () -> ScannerResult?,
    private val getProvisionalSetCurAttempted: () -> Boolean,
    private val getProvisionalSetCurAccepted: () -> Boolean,
    private val getProvisionalRequestedRateHz: () -> Int,
    private val getPendingTransitionCount: () -> Int,
    private val getReplayGainLinear: () -> Float,
    // ---- Source-aware DIGITAL normalization scalar for the
    // pipeline card. Reuses GainController.activeDigitalNormalization (mirrors
    // computeLinearGain's own DIGITAL gate: rgSink==DIGITAL && dvcActive, source !=
    // NONE) so this site's notion of "active" can never drift from what the native
    // gain multiply actually applies. Null = no stage (HARDWARE sink excluded,
    // DIGITAL-only). Additive sibling of [getReplayGainLinear] — that
    // lambda's own semantics/wiring are untouched (RG's own field must
    // stay byte-identical).
    private val getActiveDigitalNormalization: () -> Pair<com.voxmachinaaudio.player.engine.gain.NormalizationSource, Float>?,
    // ---- The DISPLAYED loudness level as applied (dB,
    // the credit returned, and the limit that held it - one read, so the three cannot disagree) + live sink,
    // for the extended PacingDiagnostics rows (Advanced Diagnostics + exporter parity).
    // Plain value-snapshot reads (snapshot, not Flow) — mirrors
    // getReplayGainLinear's own lambda shape, not a StateFlow handle.
    private val getLoudnessApplied: () -> com.voxmachinaaudio.player.engine.gain.AppliedNormalization,
    private val getRgSink: () -> com.voxmachinaaudio.player.engine.gain.RgSink,
    // ---- The RAW live
    // NormalizationSource, used to source-gate replayGainDb/loudnessDb below.
    // NOT getActiveDigitalNormalization's source component — that one is DIGITAL-gated
    // (null on HARDWARE); this lambda reads GainController.normalizationSource.value
    // directly, so a HARDWARE-sink selection still gates correctly. Plain
    // value-snapshot read (snapshot, not Flow), mirrors getRgSink's own shape.
    private val getNormalizationSource: () -> com.voxmachinaaudio.player.engine.gain.NormalizationSource,
    // ---- The displayed tempered resolution and its stamped notch, and whether
    // the playing source is DSD, for the pacing diagnostics. Plain value-snapshot reads, as the gain lambdas above.
    // Defaulted so a construction site with no tempered publisher (the tests) carries none.
    private val getTemperedDisplay: () -> com.voxmachinaaudio.player.data.loudness.TemperedDisplay? = { null },
    private val getActiveSourceIsDsd: () -> Boolean = { false },
    private val cancelSessionCreationJob: () -> Unit,
    /**
     * The current launch's one-terminal gate
     * (`SessionCreationDispatcher.currentLaunchTerminalGate`). Read once at
     * [executeStartSession] — which runs inside the installer's `SessionCreated`
     * cascade, when the current launch is by construction the one that built this
     * session — and invoked by the pacing loop's `finally` so the post-start
     * coordinator terminal passes the launch's CAS gate. Null (the default, for
     * tests constructing the SLM without a dispatcher) falls back to a direct
     * `SessionTerminated` dispatch.
     */
    private val currentLaunchTerminalGate: () -> ((SessionOutcome, String?) -> Unit)? = { null },
    private val humanizeSessionError: (Exception) -> EngineError,
    /**
     * Stops and claims the pending staged DSD drain-swap pipeline built inline by
     * [com.voxmachinaaudio.player.engine.queue.QueueEventBridge] at swap-commit time.
     * Called at every session cancel/teardown site adjacent to the existing
     * [activeDsdPipeline] stop call. Delegates to
     * [com.voxmachinaaudio.player.engine.queue.QueueEventBridge.stopPendingStagedDsdPipeline].
     * Idempotent — safe to call at any cancel or teardown site.
     */
    private val stopStagedDsdPipeline: () -> Unit,
    private val cleanupCrossComponentFields: (sessionSpec: StreamSpec?) -> Unit,
    /**
     * Receives a NEW non-healthy modulator-cost verdict from the snapshot seat (an edge, never a
     * level) together with the queue generation it was judged under: the Engine decides what a certain
     * cost starvation means (step-down and restart) and what an uncertain one means (a typed
     * confession), and refuses to act when that generation has moved. REQUIRED, no default: a bare `{}`
     * would silently drop starvation, which is forbidden (every construction site names
     * its handler; `ModulatorCostPinsTest` pins the engine's binding).
     */
    private val onModulatorCostVerdict: (com.voxmachinaaudio.player.engine.regime.ModulatorCostVerdict, generation: Long) -> Unit,
    /** Receives the overload confession (at most once per window; the Engine raises the folded error). REQUIRED. */
    private val onModulatorOverload: () -> Unit,
    /** Receives the NON-FINITE confession (E41, non-finite arm): at least one non-finite sample was replaced with zero since the last confession. REQUIRED. */
    private val onModulatorNonFinite: () -> Unit,
    /**
     * Raises the decode-failure notice for a track whose FFmpeg source ended where a decoded frame
     * changed shape; the track itself completes as at its natural end. Called by [noticeDecodeEndOf]. REQUIRED.
     */
    private val onDecodeEndedAtShapeChange: () -> Unit,
    /** Monotonic clock for the cost window; injectable for tests. */
    private val nanoClock: () -> Long = System::nanoTime,
) {

    companion object {
        private const val TAG = "SessionLifecycleMgr"

        /** The watch's export reading is republished at most this often (1.0 s) unless its kind or gate changes. */
        private const val WATCH_PUBLISH_INTERVAL_NANOS = 1_000_000_000L
    }


    @Volatile var activeSession: StreamingSession? = null
    @Volatile var activeSessionSpec: StreamSpec? = null
    @Volatile var activeRenderMetadata: RenderTruth? = null
    @Volatile var activeTransportRegime: TransportRegime? = null
    @Volatile var activeResamplerConfig: ResamplerConfiguration? = null

    // @Volatile — read from IO via currentTrialJob lambda in
    // UsbConnectionManager, written from IO (trialJob finally) and Main.
    @Volatile var trialJob: Job? = null

    /**
     * The launch terminal gate captured at [executeStartSession] for the session the
     * pacing loop is about to run. Consumed exactly once
     * by that loop's `finally`.
     */
    @Volatile private var launchTerminalGate: ((SessionOutcome, String?) -> Unit)? = null
    // Held as a field (not a trialJob-lambda local) so executeInvalidateSession
    // + cleanupSessionState can cancel/join it.
    @Volatile private var snapshotJob: Job? = null


    @Volatile private var sessionInvalidated = false
    private val completionHandled = java.util.concurrent.atomic.AtomicBoolean(false)
    @Volatile private var sessionTeardownInProgress = false
    private val cleanupOwnerClaimed = java.util.concurrent.atomic.AtomicBoolean(false)


    /**
     * Who owns the adopted session's START. The one
     * fact that decides both the SLM's "no owner" branch and the installer's
     * section-5 arm, replacing the proxies (`trialJob`, the open guard) that were
     * stale across the whole start window.
     */
    enum class StartOwner {
        /**
         * [executeStartSession] claimed the adoption: the pacing loop's `finally` is
         * the single owner of the session's cleanup and of its coordinator terminal
         * (through the launch gate).
         */
        START_PATH,

        /**
         * A stop or an invalidate cleaned a session that never started; a start
         * arriving for this adoption afterwards is refused.
         */
        NO_OWNER_CLEANUP,
    }

    /**
     * The start-ownership claim for the CURRENT adoption: null = adopted and unowned
     * (no start has run, no cleanup has claimed); [StartOwner.START_PATH] = the start
     * ran and the pacing loop's `finally` owns cleanup and terminal;
     * [StartOwner.NO_OWNER_CLEANUP] = a stop/invalidate cleaned a never-started
     * session. Reset to null at exactly one site — [publishAdoptedSession], the
     * installer's section-3 adoption write under its lock — and nowhere else (not at
     * a null write, not at cleanup, not at start, not at stop).
     */
    private val startOwner = java.util.concurrent.atomic.AtomicReference<StartOwner?>(null)

    /**
     * Adopt [session]: reset the start-ownership claim, THEN
     * publish the session. The only non-null writer of [activeSession] — the
     * installer's section 3 reaches it through PlaybackEngine's `setActiveSession`
     * route, under `installLock`. A null write does not pass through here and does
     * not touch the claim.
     */
    fun publishAdoptedSession(session: StreamingSession) {
        startOwner.set(null)
        activeSession = session
    }

    /**
     * The current adoption's start owner, read by the installer's section 5 to
     * choose its arm. Never claimed from the dispatcher.
     */
    fun sessionStartOwner(): StartOwner? = startOwner.get()


    /** Single-fire CAS for terminal SessionCompletionEvent emission. Re-armed at executeStartSession. */
    private val terminalEmitFired = java.util.concurrent.atomic.AtomicBoolean(false)

    /**
     * Session identity fields hoisted so [dispatchTerminalEventOnce] has access at its three
     * call sites (the pacing loop's finally, `executeInvalidateSession`'s no-owner branch
     * under the `startOwner` claim, and `executeStartSession`'s own catch); populated at the
     * reset block BEFORE the pacing loop is launched so neither the invalidate's nor the
     * catch's emission is attributed to the prior session.
     *
     * Field-write ORDER: [sessionStartMs] must be written LAST so the cold-boot gate in
     * [dispatchTerminalEventOnce] honestly suppresses partially-set sessions if any earlier
     * assignment throws.
     */
    @Volatile private var sessionTrialType: String = ""
    @Volatile private var sessionTimestamp: String = ""
    @Volatile private var sessionStartMs: Long = 0L


    @Volatile var activeSessionPipeline: BufferedSourcePipeline.Pipeline? = null
    @Volatile var activeByteSessionPipeline: BufferedByteSourcePipeline.Pipeline? = null
    @Volatile var activeDsdPipeline: com.voxmachinaaudio.player.audio.dsd.BufferedDsdByteSourcePipeline.Pipeline? = null
    @Volatile var activeDsdPcmPipeline: com.voxmachinaaudio.player.audio.dsd.BufferedDsdPcmPipeline.Pipeline? = null
    @Volatile var pendingDsdPcmPipeline: com.voxmachinaaudio.player.audio.dsd.BufferedDsdPcmPipeline.Pipeline? = null

    /**
     * Serializes the three installers below: they are called from the engine thread (T14), the
     * pacing thread (drain-swap commit) and the SLM start path, and span two pointers non-atomically. Held only around
     * pointer writes and flag-setting `requestStop()`; readers stay lock-free on the @Volatile fields.
     */
    private val pipelineInstallLock = Any()

    /**
     * Installs [p] as the track's float-domain pipeline.
     *
     * Identity-safe: re-installing the instance already installed does nothing. For a non-null
     * [p]: the previous float pipeline is stopped only if it is a different instance, the new
     * pointer is written FIRST, then the DsdPcm pointer is stopped and nulled — so the settled
     * state has exactly the installed track's pointer of the float/DsdPcm pair non-null, and a
     * transient with both set (never both null) is possible. A null [p] clears the float pointer
     * and never retires anything.
     */
    fun installFloatPipeline(p: BufferedSourcePipeline.Pipeline?) = synchronized(pipelineInstallLock) {
        val old = activeSessionPipeline
        if (p == null) {
            activeSessionPipeline = null
            return@synchronized
        }
        // Re-installing the installed instance skips the other-domain retire; no production flow
        // reaches it with the other pointer set (pendingDsdPcmPipeline is cleared at every install
        // and teardown).
        if (old === p) return@synchronized
        old?.requestStop()
        activeSessionPipeline = p
        val otherDomain = activeDsdPcmPipeline
        otherDomain?.requestStop()
        activeDsdPcmPipeline = null
    }

    /**
     * Installs [p] as the track's DSD-decimated float-domain pipeline. Mirror of
     * [installFloatPipeline]: identity-safe; non-null [p] stops the old DsdPcm pipeline only if
     * a different instance, writes the new pointer first, then stops and nulls the float
     * pointer; null clears the DsdPcm pointer and never retires anything.
     */
    fun installDsdPcmPipeline(
        p: com.voxmachinaaudio.player.audio.dsd.BufferedDsdPcmPipeline.Pipeline?,
    ) = synchronized(pipelineInstallLock) {
        val old = activeDsdPcmPipeline
        if (p == null) {
            activeDsdPcmPipeline = null
            return@synchronized
        }
        // Re-installing the installed instance skips the other-domain retire; no production flow
        // reaches it with the other pointer set (pendingDsdPcmPipeline is cleared at every install
        // and teardown).
        if (old === p) return@synchronized
        old?.requestStop()
        activeDsdPcmPipeline = p
        val otherDomain = activeSessionPipeline
        otherDomain?.requestStop()
        activeSessionPipeline = null
    }

    /**
     * Retire-only form for the session-start path with no DsdPcm pipeline pending: stops and
     * clears the DsdPcm pointer. Never touches the float pointer.
     */
    fun retireDsdPcmPipeline() = synchronized(pipelineInstallLock) {
        activeDsdPcmPipeline?.requestStop()
        activeDsdPcmPipeline = null
    }

    /**
     * Raises the decode-failure notice once when [pipelineUpstream], the decoder source of a track
     * that has just ended, ended at a change of shape ([DecodeEndWitness]). Called for the outgoing
     * track at a drain-swap commit, before its pipeline is replaced, and for the installed pipelines
     * when a session completes. The source keeps the reason after close, so the order against
     * close does not matter.
     */
    fun noticeDecodeEndOf(pipelineUpstream: Any?) {
        if ((pipelineUpstream as? DecodeEndWitness)?.endedAtShapeChange == true) onDecodeEndedAtShapeChange()
    }


    @Volatile var activeSwappableSource: SwappablePcmSource? = null
    @Volatile var activeSwappableByteSource: SwappableByteSource? = null
    @Volatile var activeSwappableDsdByteSource: com.voxmachinaaudio.player.audio.dsd.SwappableDsdByteSource? = null


    @Volatile var trackOffsetFrames: Long = 0L
    @Volatile var currentTrackDurationFrames: Long = 0L


    private val _sessionActive = MutableStateFlow(false)
    val sessionActive: StateFlow<Boolean> = _sessionActive.asStateFlow()

    private val _sessionPaused = MutableStateFlow(false)
    val sessionPaused: StateFlow<Boolean> = _sessionPaused.asStateFlow()

    /** Write access for shell pause/resume methods. */
    fun setSessionPaused(paused: Boolean) { _sessionPaused.value = paused }


    /**
     * Start the adopted session: arm the session flags, fire the active callback,
     * pre-warm the producer, apply any deferred recovery seek, and launch [trialJob]
     * (the pacing loop). Runs synchronously inside the installer's section-4
     * `SessionCreated` cascade, on the creation coroutine's thread.
     *
     * Order of the start boundary: **owner claim → CAS/flag
     * resets → gate capture.** The claim comes FIRST so that a refused or lost claim
     * returns having written NO field: the stop thread that won the claim is running
     * (or about to run) [cleanupSessionState] over these very fields, and a start
     * that wrote even one of them would race that cleanup or leave a
     * never-started adoption half-armed. The gate is captured after the resets
     * because it belongs to the launch this start serves and must be bound once.
     */
    fun executeStartSession(sessionDescription: String?) {
        val session = activeSession ?: return
        when (startOwner.get()) {
            StartOwner.NO_OWNER_CLEANUP -> {
                Log.i(TAG, "Start refused: the session was stopped before its start (Single Lifecycle N1)")
                return
            }
            StartOwner.START_PATH -> {
                // A second start on one adoption is
                // unreachable — SessionCreated is accepted only in STARTING and
                // every adoption is a fresh publishAdoptedSession; refused, never
                // re-armed. Falling through here would relaunch trialJob over a live
                // pacing loop.
                Log.w(TAG, "Start refused: the adoption was already started (Single Lifecycle N1)")
                return
            }
            null -> if (!startOwner.compareAndSet(null, StartOwner.START_PATH)) {
                // A lost CAS means NO_OWNER_CLEANUP won concurrently — return without touching any field.
                return
            }
        }
        // ONE try encloses every
        // throw site from here through the trialJob launch — the active-callback (charter.§I.1), the scrobble listener, the file-mode producer pre-warm
        // (.start() x2), getOrchestrator()?.onPlaying(), and the deferred recovery
        // seekTo. A throw from ANY of them means no pacing loop was launched to own
        // this adoption's cleanup: the start path cleans its own aborted start, under
        // the claim it already holds, and KEEPS that claim — the next
        // publishAdoptedSession resets it; a stop/invalidate arriving before that
        // finds START_PATH and its own claim fails, correctly, because this catch
        // already cleaned the domain. (Trailing note: `trialJob = scope.launch(...)`
        // is the LAST statement in this try — it cannot itself throw a caller-visible
        // exception, so this catch never races the loop's own finally over
        // cleanupOwnerClaimed.)
        try {
            val trialType = sessionDescription ?: "Unknown"
            sessionInvalidated = false
            completionHandled.set(false)
            sessionTeardownInProgress = false
            cleanupOwnerClaimed.set(false)
            // Bind this session's terminal to its launch's gate.
            launchTerminalGate = currentLaunchTerminalGate()

            // Re-arm single-fire CAS and populate session-identity fields
            // BEFORE scope.launch{} so the executeInvalidateSession no-owner branch path is
            // attributed to THIS session, not the prior one.
            // Field-write ORDER: sessionStartMs MUST be last — cold-boot gate honesty.
            terminalEmitFired.set(false)
            sessionTrialType = trialType
            sessionTimestamp = DateTimeFormatter.ISO_INSTANT.format(
                Instant.now().atOffset(ZoneOffset.UTC)
            )
            sessionStartMs = System.currentTimeMillis()

            // §I.1: session is active but not yet streaming.
            _sessionPaused.value = true

            // charter.§I.1: callback must succeed before state claims active — a throw here
            // is caught by this method's own catch below,
            // which cleans the adoption this start already claimed.
            onSessionActiveChangedCallback()?.invoke(true)

            // Fire scrobble session-start + reset transition flag.
            setScrobbleEndedViaTransition(false)
            getScrobbleListener()?.onTrackSessionStarted(getActiveScrobbleMetadata(), Instant.now())
            _sessionActive.value = true

            // In file mode, start the producer pipeline
            if (getFileMode()) {
                val bytePipeline = activeByteSessionPipeline
                if (bytePipeline != null) {
                    // Integer bypass path
                    if (!bytePipeline.producerThread.isAlive) {
                        bytePipeline.producerThread.start()
                    }
                    val ready = bytePipeline.readyLatch.await(2, TimeUnit.SECONDS)
                    if (!ready) {
                        Log.w(TAG, "Integer producer pre-warm timed out — proceeding anyway")
                    }
                } else if (activeSessionPipeline != null) {
                    // A float prewarm pipeline was claimed by the launch
                    // and published by the installer (SessionCreationDispatcher.installBuild
                    // section 3, `setActiveSessionPipeline`); its producer is already running.
                    // A DSD→PCM prewarm publishes nothing here and its orchestrator holds no
                    // prepared pipeline (the probe refuses DSD), so the branch below is inert
                    // for it.
                } else {
                    val producerPipeline = getOrchestrator()?.preparedProducerPipeline()
                    if (producerPipeline != null) {
                        activeSessionPipeline = producerPipeline
                        producerPipeline.producerThread.start()
                        val ready = producerPipeline.readyLatch.await(2, TimeUnit.SECONDS)
                        if (!ready) {
                            Log.w(TAG, "Producer pre-warm timed out — proceeding anyway")
                        }
                    }
                }
                // Unconditional DSD→PCM pipeline activation (or cleanup).
                val dsdPcm = pendingDsdPcmPipeline
                if (dsdPcm != null) {
                    installDsdPcmPipeline(dsdPcm)
                    pendingDsdPcmPipeline = null
                } else {
                    retireDsdPcmPipeline()
                }
                // Set float pipeline buffer on session for seek EOS clear.
                val pacedSession = session as? PacedStreamingSession
                // The pacing loop reads the LIVE decimator pipeline join host (the installed
                // pipeline changes at each legacy commit, so a getter, not the host).
                pacedSession?.heldSourceJoin = { activeDsdPcmPipeline?.join }
                if (pacedSession?.activeFloatPipelineBuffer == null) {
                    pacedSession?.activeFloatPipelineBuffer =
                        activeDsdPcmPipeline?.buffer ?: activeSessionPipeline?.buffer
                }

                getOrchestrator()?.onPlaying()
                publishWorkflowSnapshot()
            }

            // Apply deferred recovery seek if staged by tryRecovery()
            val seekMs = getPendingRecoverySeekMs()
            if (seekMs != null) {
                setPendingRecoverySeekMs(null)
                val sampleRate = getCurrentSampleRateHz()
                if (sampleRate != null && seekMs > 0) {
                    val framePosition = seekMs * sampleRate / 1000
                    Log.i(TAG, "Applying deferred recovery seek: ${seekMs}ms → frame $framePosition")
                    seekTo(framePosition)
                }
            }

            val priorJob = trialJob
            trialJob = scope.launch(Dispatchers.IO) {
                // Wait for prior session's native transport cleanup before starting.
                if (priorJob != null && priorJob.isActive) {
                    Log.i(TAG, "Waiting for prior session native teardown before start")
                    try { priorJob.join() } catch (_: Exception) { }
                }
                // try/catch/finally lives in a regular
                // method, not in invokeSuspend(). R8's dexer drops an exception
                // handler boundary inside continuation state machines — moving the
                // exception structure to a regular JVM method dodges the bug.
                runSessionPacingLoop(this, session, trialType)
            }
        } catch (e: Exception) {
            VoxLog.e(TAG, "session start aborted — the start path cleans its own adoption", e)
            _sessionActive.value = false
            _sessionPaused.value = false
            // The launch's
            // coordinator terminal still comes from runLaunch's outer catch via
            // failLaunch — but that terminal alone would leave this adoption's
            // SessionCompletionEvent unwritten forever (no later invalidate
            // can admit a START_PATH-owned adoption: the claim already stands here).
            // Emit the terminal event OUTSIDE the cleanupOwnerClaimed gate,
            // mirroring the pacing loop's own finally ordering, THEN clean the domain
            // under the gate this start path itself re-armed above.
            dispatchTerminalEventOnce(SessionOutcome.ERROR)
            if (cleanupOwnerClaimed.compareAndSet(false, true)) {
                cleanupSessionState(userInitiated = false)
            }
            // The startOwner claim is NOT released: this catch already cleaned the
            // adoption it owns. A later stop/invalidate claim on the SAME adoption
            // correctly fails (owner is still START_PATH, not null); the next
            // publishAdoptedSession resets the owner for the NEXT adoption.
            throw e
        }
    }

    fun executeStopSession() {
        // Cancel pending drain-swap before stopping session.
        activeSwappableSource?.cancelPendingSwap()
        activeSwappableByteSource?.cancelPendingSwap()
        activeSwappableDsdByteSource?.cancelPendingSwap()
        if (getFileMode()) {
            getOrchestrator()?.onStopping()
            getOrchestrator()?.preparedProducerPipeline()?.requestStop()
            activeSessionPipeline?.requestStop()
            activeByteSessionPipeline?.requestStop()
            stopStagedDsdPipeline()
            activeDsdPipeline?.requestStop()
            activeDsdPcmPipeline?.requestStop()
            pendingDsdPcmPipeline?.requestStop()
            pendingDsdPcmPipeline = null
            publishWorkflowSnapshot()
        }
        // Cancel the in-flight launch under the
        // dispatcher's installLock BEFORE stopping the session — unconditional (for a
        // RUNNING session the creation job is complete and the guard cancel is what the
        // single-flight latch already did to every predecessor). After this returns no
        // installer section can begin and none is in progress: a build that published
        // before the cancel took the lock is reached by `activeSession?.stop()` below,
        // its `SessionCreated` dropped by the FSM, its terminal reported by the
        // launch's own section-5 consult. The SLM dispatches NO coordinator
        // terminal here — the launch does.
        cancelSessionCreationJob()
        activeSession?.stop()
        // No-owner cleanup, keyed by the start-ownership claim. Keying by `trialJob`
        // null-or-completed plus the cleanupOwnerClaimed CAS is wrong on both sides of the start.
        // A stop landing inside executeStartSession's window (before `trialJob` is assigned)
        // would read the PREVIOUS session's completed job as "no owner" and run this cleanup
        // concurrently with the start still writing the same fields. A build
        // published then stopped BEFORE its start would find cleanupOwnerClaimed stale-true
        // from the previous session's finally and clean nothing, leaving the
        // never-started domain and its static tier published until the next launch.
        // The claim decides by the one fact that matters: a STARTED session is cleaned
        // by its loop's finally; a never-started one is cleaned here, exactly once.
        if (startOwner.compareAndSet(null, StartOwner.NO_OWNER_CLEANUP)) {
            cleanupSessionState(userInitiated = true)
        }
    }

    fun executeInvalidateSession() {
        // Capture recovery bookmark before teardown (device detach is non-user-initiated)
        if (getQueueMode() && _sessionActive.value) {
            val audibleIndex = getAudibleQueueIndex()
            val pacing = diagnosticsPublisher.diagnostics.value.pacing
            val sampleRate = getCurrentSampleRateHz() ?: getLastKnownOutputRateHz()
            val posMs = if (pacing != null) pacing.trackDeployedFrames * 1000L / sampleRate else 0L
            setRecoveryBookmark(RecoveryBookmark(
                queueIndex = audibleIndex,
                positionMs = posMs,
                timestampMs = System.currentTimeMillis(),
                cause = "Session invalidated (device detach)",
            ))
            Log.i(TAG, "Recovery bookmark captured (invalidate): idx=$audibleIndex, pos=${posMs}ms")
        }

        // Cancel pending drain-swap BEFORE stopping session.
        activeSwappableSource?.cancelPendingSwap()
        activeSwappableByteSource?.cancelPendingSwap()
        activeSwappableDsdByteSource?.cancelPendingSwap()

        // Request graceful stop BEFORE cancellation.
        activeSession?.stop()

        sessionTeardownInProgress = true
        sessionInvalidated = true
        completionHandled.set(true)
        cancelSessionCreationJob()
        trialJob?.cancel()
        snapshotJob?.cancel()
        if (getFileMode()) {
            getOrchestrator()?.preparedProducerPipeline()?.requestStop()
            activeSessionPipeline?.requestStop()
            stopStagedDsdPipeline()
            activeDsdPipeline?.requestStop()
            activeDsdPcmPipeline?.requestStop()
            pendingDsdPcmPipeline?.requestStop()
            getOrchestrator()?.onTerminated(
                OneFilePlaybackResult.Failed("Session invalidated"),
            )
            setFileMode(false)
            publishWorkflowSnapshot()
        }

        // A build published by the installer but never started exists (its SessionCreated dropped by
        // the FSM, or its start refused). The start-ownership claim is the ONLY
        // admission key for a never-started adoption — mirrors executeStopSession's
        // own no-owner branch exactly. A trialJob-null-or-completed outer
        // gate plus cleanupOwnerClaimed fallback would race a LIVE start: a detach
        // landing inside executeStartSession's window (owner already START_PATH;
        // trialJob still holding the PRIOR session's stale-completed job;
        // cleanupOwnerClaimed reset to false at the start's own reset block) would let the
        // fallback CAS succeed on THIS thread concurrently with the live start's field
        // writes — premature dispatchTerminalEventOnce(CANCELLED), teardown racing the
        // start, and the loop's own finally later losing its CAS (trialJob never
        // nulled, the queue-side terminal dropped).
        if (startOwner.compareAndSet(null, StartOwner.NO_OWNER_CLEANUP)) {
            // Emit under the claim, before cleanup. NOT
            // unconditionally a no-op for a never-started adoption — three paths meet
            // here: (1) the cold-boot gate (sessionStartMs <= 0L) suppresses a truly
            // fresh process; (2) terminalEmitFired left stale-true by the PRIOR
            // session's own finally makes this call a no-op via the CAS; (3) if that
            // prior finally's emit THREW, dispatchTerminalEventOnce's own defensive
            // CAS-leak reset left terminalEmitFired false while sessionStartMs stayed
            // stale-nonzero — a fresh never-started adoption invalidated here then
            // emits for real, carrying the prior session's identity fields
            // (narrowed by this claim; defence-in-depth, see this
            // method's own KDoc).
            dispatchTerminalEventOnce(SessionOutcome.CANCELLED)
            cleanupSessionState(userInitiated = false)
        }
    }

    /**
     * Cancel pending drain-swaps on all swappable source variants.
     * Called from shell methods (seekTo, setDigitalVolumeEnabled, setDsdTransportOverride)
     * that need to void staged swaps.
     */
    fun cancelAllPendingSwaps() {
        activeSwappableSource?.cancelPendingSwap()
        activeSwappableByteSource?.cancelPendingSwap()
        activeSwappableDsdByteSource?.cancelPendingSwap()
        stopStagedDsdPipeline()
    }


    /**
     * Single-owner session cleanup. Runs at most once per adopted session; the
     * callers and their admission keys:
     *   (a) the pacing loop's `finally` (primary — a STARTED session; admitted by the
     *       [cleanupOwnerClaimed] CAS);
     *   (a2) [executeStartSession]'s own catch when the
     *       claimed START_PATH adoption aborts before the pacing loop exists —
     *       shares (a)'s [cleanupOwnerClaimed] CAS, so exactly one of (a)/(a2) admits
     *       any one adoption, never both;
     *   (b) [executeInvalidateSession]'s no-owner branch (admitted ONLY by the
     *       [startOwner] claim, null → NO_OWNER_CLEANUP; a trialJob-null-or-completed
     *       CAS fallback would race a live start);
     *   (c) [executeStopSession]'s no-owner branch (admitted ONLY by the [startOwner]
     *       claim, null → NO_OWNER_CLEANUP; a
     *       START_PATH adoption is left to (a)/(a2)).
     */
    private fun cleanupSessionState(userInitiated: Boolean = false) {
        // Phase 1: Signal snapshotJob to bail out.
        val sj = snapshotJob
        snapshotJob = null
        sj?.cancel()

        // Phase 2: Pipeline teardown (blocking Thread.join, bounded 500ms each)
        activeSession = null
        activeSessionPipeline?.stopAndJoin()
        activeSessionPipeline = null
        activeByteSessionPipeline?.stopAndJoin()
        activeByteSessionPipeline = null
        stopStagedDsdPipeline()
        activeDsdPipeline?.stopAndJoin()
        activeDsdPipeline = null
        activeDsdPcmPipeline?.stopAndJoin()
        activeDsdPcmPipeline = null
        pendingDsdPcmPipeline?.stopAndJoin()
        pendingDsdPcmPipeline = null

        // Phase 3a: SLM-owned field nulling
        activeSwappableSource?.cancelPendingSwap()
        activeSwappableSource = null
        activeSwappableByteSource?.cancelPendingSwap()
        activeSwappableByteSource = null
        activeSwappableDsdByteSource?.cancelPendingSwap()
        activeSwappableDsdByteSource = null
        trackOffsetFrames = 0L
        currentTrackDurationFrames = 0L
        activeRenderMetadata = null
        activeTransportRegime = null
        activeResamplerConfig = null

        // Phase 3b: Cross-component field cleanup.
        // Pass activeSessionSpec so the callback can read sampleRateHz before we null it.
        cleanupCrossComponentFields(activeSessionSpec)
        activeSessionSpec = null  // Clear AFTER cross-component read

        // Phase 4: State publication + callbacks
        diagnosticsPublisher.resetSession()
        updateCoordinatorSessionSnapshot(null)
        // Fire scrobble session-end before state transition.
        // Guard: skip if applyBoundaryTransition already fired onTrackSessionEnded for this track.
        if (!getScrobbleEndedViaTransition()) {
            try { getScrobbleListener()?.onTrackSessionEnded() } catch (e: Exception) {
                VoxLog.e(TAG, "scrobbleListener.onTrackSessionEnded failed (cleanup)", e)
            }
        }
        _sessionActive.value = false
        _sessionPaused.value = false
        try { onSessionActiveChangedCallback()?.invoke(false) } catch (e: Exception) {
            VoxLog.e(TAG, "onSessionActiveChanged callback failed (cleanup)", e)
        }
        try { onSessionEndedCallback()?.invoke(userInitiated) } catch (e: Exception) {
            VoxLog.e(TAG, "onSessionEnded callback failed (cleanup)", e)
        }
    }


    /**
     * Single source of truth for SessionCompletionEvent emission.
     *
     * Called from exactly three sites:
     *   1. runSessionPacingLoop finally block — fires for success/error/cancellation
     *      after the pacing loop has actually run.
     *   2. executeInvalidateSession's no-owner branch —
     *      fires under the startOwner claim, for a never-started adoption, where the
     *      finally never runs.
     *   3. executeStartSession's own catch — fires when
     *      the claimed START_PATH adoption aborts before the pacing loop exists, so
     *      no finally will ever run for it either.
     *   executeStopSession's own no-owner branch (keyed by the [startOwner] claim)
     *   deliberately does NOT call this: a
     *   user-initiated stop that wins the claim (null → NO_OWNER_CLEANUP) has stopped
     *   a session that never started, so there is no pacing loop to attest, and that
     *   session's coordinator terminal is the launch's — installer section 5's drop
     *   arm (c) publishes CANCELLED through SessionCreationDispatcher.publishTerminal
     *   — never the SLM's.
     *
     * CAS-gated so an invalidation arriving AFTER the finally has already fired
     * cannot double-emit. The SanctumWriter's session-completed collect seam
     * (its `sessionCompleted.collect { … }` handler in `bindEngineFlows`)
     * provides a second idempotency layer (one row per terminal SCE), but the
     * SLM-side guard prevents wasted work.
     *
     * Cold-boot gate: returns early if sessionStartMs <= 0L (no executeStartSession
     * has populated session-identity fields yet). Prevents emitting an empty SCE
     * with trialType="" / timestamp="" / durationMs=0L on fresh-process invalidations
     * (e.g. cold-boot USB detach that races a never-started session).
     *
     * Reset is performed in executeStartSession alongside sessionInvalidated /
     * completionHandled / cleanupOwnerClaimed reset block (the structural SLM
     * session-start boundary). Note: the SESSION-CREATION pipeline upstream of
     * executeStartSession (SessionCreationDispatcher, ClassificationTruthManager)
     * can emit diagnostics earlier; in that pre-executeStartSession window the CAS
     * may still hold the prior session's value and this helper will suppress the
     * emit. That suppression is CORRECT and architecturally bounded — the
     * badgeBecameNull arm (fired via cleanupSessionState → resetSession())
     * independently signals the SanctumWriter via the sessionPaused-cleave path
     * (closing any open audible-output / fidelity / render_route intervals).
     * Defence-in-depth.
     *
     * On emit throw: terminalEmitFired is reset to false to prevent the CAS token
     * from leaking across sessions if emit fails. In-session retry is not actually
     * driven by any caller; this is a defensive
     * measure against CAS-leak, not an active retry-permitted policy. Any future
     * caller adding an in-session retry must verify session-identity-field freshness
     * (sessionTrialType, sessionTimestamp, sessionStartMs) before re-attempting the
     * emit — those fields are set at session start and may have advanced if another
     * session raced to completion.
     */
    private fun dispatchTerminalEventOnce(outcome: SessionOutcome) {
        // Cold-boot / never-started gate.
        if (sessionStartMs <= 0L) return
        if (!terminalEmitFired.compareAndSet(false, true)) return
        try {
            val elapsed = System.currentTimeMillis() - sessionStartMs
            emitSessionCompleted(SessionCompletionEvent(
                trialType = sessionTrialType,
                timestamp = sessionTimestamp,
                durationMs = elapsed,
                outcome = outcome,
                error = activeSession?.lastError(),
                playbackDiagnostics = diagnosticsPublisher.diagnostics.value,
            ))
        } catch (t: Throwable) {
            Log.e(TAG, "Honest Vigil terminal emit failed", t)
            // Defensive CAS reset — emit failure should not leak the single-fire token
            // across sessions. NOTE: in-session retry
            // is not actually exercised by any current caller; the next session's
            // executeStartSession will re-arm the CAS regardless.
            terminalEmitFired.set(false)
            // Original throw is NOT re-raised — preserves the CancellationException
            // stack trace on the cancellation arm.
        }
    }


    /**
     * Runs the session pacing loop with full exception handling.
     *
     * Extracted from the trialJob coroutine body so that the try/catch/finally
     * structure lives in a regular JVM method — not inside the continuation
     * class's `invokeSuspend()`. R8's dexer drops an exception handler boundary
     * inside continuation state machines (confirmed via dexdump: D8 emits 6
     * handlers, R8 emits 5, leaving post-session.start() code unprotected by
     * the catch-all). Moving the exception structure here dodges the R8 bug.
     *
     * **Must not be inlined by R8.** A `-keepclassmembers` rule in
     * `proguard-rules.pro` prevents R8 from inlining this method back into
     * the continuation, which would recreate the broken pattern.
     *
     * @param coroutineScope the trialJob's [CoroutineScope], used solely as
     *   the receiver for [launchSnapshotCollection] (child Job parenting).
     */
    private fun runSessionPacingLoop(
        coroutineScope: CoroutineScope,
        session: StreamingSession,
        trialType: String,
    ) {
        var terminalLocals: SessionTerminalLocals? = null
        try {
            // Wire the trackOffsetFrames provider so the
            // session captures the SLM-owned value at each snapshot emission, giving
            // downstream consumers a coherent (framesEmitted, trackOffsetFrames) pair.
            (session as? PacedStreamingSession)?.trackOffsetFramesProvider = {
                trackOffsetFrames
            }
            // The skip fade and the A-alone prefix write the offset on the pacing thread.
            (session as? PacedStreamingSession)?.trackOffsetFramesSetter = { trackOffsetFrames = it }
            snapshotJob = coroutineScope.launchSnapshotCollection(session)

            // NOTE: session-identity fields (sessionTrialType, sessionTimestamp, sessionStartMs)
            // and the terminalEmitFired CAS reset are set in the
            // executeStartSession reset block, not here.

            // §SC16 seek-after-start dispatch: see [dispatchSeekAfterStartAndPreservePause]
            // for documented invariants. The instance method is a thin shim that
            // wires SLM state and lambdas; helper is independently unit-testable.
            dispatchSeekAfterStartAndPreservePause(
                isDsdSourceSeekable = activeSwappableDsdByteSource?.isSeekable,
                getPendingStartSeekFrame = getPendingStartSeekFrame,
                setPendingStartSeekFrame = setPendingStartSeekFrame,
                getPendingStartSeekPositionMs = getPendingStartSeekPositionMs,
                setPendingStartSeekPositionMs = setPendingStartSeekPositionMs,
                getPendingStartPaused = getPendingStartPaused,
                setPendingStartPaused = setPendingStartPaused,
                getCurrentSampleRateHz = getCurrentSampleRateHz,
                trackOffsetFrames = trackOffsetFrames,
                seekTo = { absoluteFrame -> session.seekTo(absoluteFrame) },
                pause = {
                    session.pause()
                    _sessionPaused.value = true
                },
            )

            session.start()

            // Set teardown flag on ALL terminal paths.
            sessionTeardownInProgress = true
            snapshotJob?.cancel()

            terminalLocals = handleSessionSuccess(session)
        } catch (e: CancellationException) {
            Log.d(TAG, "Session coroutine cancelled — cleanup delegated to finally block")
            throw e
        } catch (e: Exception) {
            sessionTeardownInProgress = true
            snapshotJob?.cancel()

            terminalLocals = handleSessionError(e)
        } finally {
            // Retain the session's UAC1
            // SET_CUR witness past teardown. Read from the session's OWN terminal snapshot
            // (the StateFlow holds its last value — on a refusal, the error-path snapshot
            // PSS's own catch emits before it terminates the session as ERROR), never from the periodic collector, which drops
            // snapshots once teardown begins (its guard is
            // `if (sessionTeardownInProgress) return@collect`). Appended before
            // cleanup; `resetSession()` preserves the history field. Guarded: a diagnostic
            // append must never skip the terminal dispatch and cleanup below it; it stays
            // BEFORE dispatchTerminalEventOnce, whose event snapshots diagnostics.value.
            try {
                session.snapshots.value?.session?.setCurWitness?.let { witness ->
                    diagnosticsPublisher.recordSetCurWitness(witness)
                }
            } catch (e: Exception) {
                Log.w(TAG, "SetCurWitness history append failed: ${e.message}")
            }

            // Synthesize terminal outcome and emit OUTSIDE the
            // cleanupOwnerClaimed gate — terminalEmitFired CAS provides single-fire;
            // coupling to cleanup ownership would suppress the COMPLETED outcome under
            // concurrent invalidation.
            //
            // When terminalLocals is null (no success/error path captured a result),
            // synthesize from session invalidation state. NOTE: scope cancellation
            // (process death) can arrive here with sessionInvalidated == false — yielding
            // ERROR rather than CANCELLED. Acceptable: scope cancellation is process-death
            // in production, an unreachable path under normal app lifecycle. The same
            // synthesis yields ERROR (not CANCELLED) for a user-initiated stop that
            // reaches here with terminalLocals == null, because only
            // executeInvalidateSession sets sessionInvalidated.
            val terminalOutcome = terminalLocals?.outcome
                ?: if (sessionInvalidated) SessionOutcome.CANCELLED
                else SessionOutcome.ERROR
            dispatchTerminalEventOnce(terminalOutcome)

            if (cleanupOwnerClaimed.compareAndSet(false, true)) {
                cleanupSessionState(userInitiated = terminalLocals?.userInitiated ?: false)
                if (terminalLocals != null) {
                    trialJob = null
                    // The post-start terminal passes the
                    // launch's one-terminal gate when one was bound at start; the direct
                    // dispatch remains for an SLM constructed without a dispatcher.
                    val gate = launchTerminalGate
                    launchTerminalGate = null
                    if (gate != null) {
                        gate(terminalLocals.outcome, terminalLocals.lastError)
                    } else {
                        dispatchCoordinatorEvent(CoordinatorEvent.SessionTerminated(
                            terminalLocals.outcome, terminalLocals.lastError
                        ))
                    }
                    if (getQueueMode()) {
                        val currentGen = getCurrentGeneration()
                        if (getQueueSessionGeneration() == currentGen) {
                            dispatchQueueEvent(QueueEvent.SessionTerminated(
                                outcome = terminalLocals.outcome,
                                framesEmitted = terminalLocals.framesEmitted,
                            ))
                        }
                    }
                }
            }
        }
    }


    /**
     * Bundles outcome data from the trialJob try/catch for consumption in the
     * finally block's terminal event dispatch.
     */
    private data class SessionTerminalLocals(
        val outcome: SessionOutcome,
        val framesEmitted: Long,
        val lastError: String?,
        val userInitiated: Boolean,
    )

    private var lastPublishedWatchLabel: String? = null
    private var lastPublishedWatchGated: Boolean? = null
    private var lastPublishedWatchTotals: com.voxmachinaaudio.player.engine.regime.ModulatorLoopEventTotals? = null
    private var lastPublishedWatchNanos: Long = Long.MIN_VALUE / 2

    /**
     * The engine seat of the modulator-cost verdict, modulated
     * sessions only. Re-resolves the LIVE reader from the active DSD pipeline on every snapshot - the
     * drain-swap replaces it per track, so it is never cached - and feeds the per-session [watch] one
     * sample: wall time, the session clock the startup and seek gates read, the transport's two silence
     * counters (the starvation witness is the `starvationSilenceFrames` DELTA - the very witness the
     * DistressCanary reads, so the two cannot disagree about whether the transport starved), and the
     * reader's process / decoder-time / zero-read / overload counters. A NEW non-healthy verdict is
     * handed to the Engine with the queue generation it was judged under - and dropped here when that
     * generation has already moved - and the due loop-event confessions (overloads, non-finite
     * samples) are handed over beside it. The clamped-step total is published to the diagnostics and
     * confessed to no one.
     *
     * THE GENERATION GATE RUNS BEFORE THE WATCH OBSERVES. [com.voxmachinaaudio.player.engine.regime.ModulatorCostWatch.observe]
     * consumes a confession cursor the moment it reports a delta, so a gate evaluated after it would drop
     * the confession it had just consumed - a silent loss. Gated first, a snapshot judged under a moved
     * generation is skipped whole: no window sample, no cursor movement, no publication; the session it
     * belonged to is the one that is gone.
     */
    internal fun observeModulatorCost(
        watch: com.voxmachinaaudio.player.engine.regime.ModulatorCostWatch,
        snap: SessionSnapshot,
    ) {
        val reader = activeDsdPipeline?.upstream as? com.voxmachinaaudio.player.audio.dsd.ModulatingDsdByteReader
            ?: return
        // The generation the verdict is judged under, read and checked BEFORE the watch observes (see
        // above): the sibling of the PacingUpdate guard below. A moved generation means the session
        // judged is no longer the current one (a seek-restart, a skip, a stop landed between the snapshot
        // and now); the Engine re-checks the same generation at the act.
        val judgedGeneration = getCurrentGeneration()
        if (getQueueSessionGeneration() != judgedGeneration) return
        val counters = reader.diagnostics()
        val wallNanos = nanoClock()
        val observation = watch.observe(
            com.voxmachinaaudio.player.engine.regime.ModulatorWatchInput(
                readerKey = reader,
                wallNanos = wallNanos,
                elapsedMs = snap.session.elapsedMs,
                firstFrameArrivalMs = snap.session.firstFrameArrivalMs,
                seekSilenceFrames = snap.transport.seekSilenceFrames,
                starvationSilenceFrames = snap.transport.starvationSilenceFrames,
                processNanos = counters.processNanos,
                decoderNanos = counters.decoderNanos,
                decoderZeroReads = counters.decoderZeroReads,
                overloads = counters.overloads,
                clips = counters.clips,
                nonFinite = counters.nonFinite,
            ),
        )
        // Publish the reading for the export: at once on a change of kind, gate or loop-event total,
        // otherwise at most once per WATCH_PUBLISH_INTERVAL_NANOS (the periodic tier already emits at
        // 10 Hz; a second 10 Hz emission for a figure only the export reads would be churn with no reader).
        val watchLabel = observation.verdict.label()
        val nowNanos = wallNanos
        if (watchLabel != lastPublishedWatchLabel ||
            observation.gated != lastPublishedWatchGated ||
            observation.totals != lastPublishedWatchTotals ||
            nowNanos - lastPublishedWatchNanos >= WATCH_PUBLISH_INTERVAL_NANOS
        ) {
            lastPublishedWatchLabel = watchLabel
            lastPublishedWatchGated = observation.gated
            lastPublishedWatchTotals = observation.totals
            lastPublishedWatchNanos = nowNanos
            diagnosticsPublisher.updateModulatorWatch(
                verdict = watchLabel,
                gated = observation.gated,
                samples = observation.figures.samples,
                spanNanos = observation.figures.spanNanos,
                busyFraction = observation.figures.busyFraction,
                decoderShare = observation.figures.decoderShare,
                overloads = observation.totals.overloads,
                clips = observation.totals.clips,
                nonFinite = observation.totals.nonFinite,
            )
        }
        // DELIVERY CANNOT BE LOST. The watch consumed the two confession cursors when it reported their
        // deltas (above), so a delivery that does not happen is a confession gone for good. The two
        // loop-event confessions (overload, non-finite) are therefore delivered FIRST, each under its own guard, and the verdict
        // (whose step-down handler restarts the track and is the one callback that can fail or move the
        // generation) LAST. A throw from any step does not stop the others: the first failure is rethrown
        // after all have run, so a failing handler stays as loud as it was.
        var failure: Throwable? = null
        fun deliver(step: () -> Unit) {
            try {
                step()
            } catch (t: Throwable) {
                if (failure == null) failure = t else failure!!.addSuppressed(t)
            }
        }
        if (observation.overloadDelta > 0L) deliver { onModulatorOverload() }
        // The clip count raises no listener error: it rides the totals publish above.
        if (observation.nonFiniteDelta > 0L) deliver { onModulatorNonFinite() }
        if (observation.edge) deliver { onModulatorCostVerdict(observation.verdict, judgedGeneration) }
        failure?.let { throw it }
    }

    /**
     * Launch the snapshotJob child coroutine that collects session diagnostics
     * and publishes pacing updates.
     *
     * Called from within the trialJob coroutine scope — the inner [launch]
     * inherits the caller's scope, maintaining the parent-child Job
     * relationship for cancellation propagation.
     */
    private fun CoroutineScope.launchSnapshotCollection(
        session: StreamingSession,
    ): Job = launch {
        var firstOutputConfirmed = false
        // One cost window per session, owned by this collector (never shared, never cached
        // across sessions); the reader it watches is re-resolved on every snapshot.
        val modulatorCostWatch = com.voxmachinaaudio.player.engine.regime.ModulatorCostWatch()
        val modulated = (session as? PacedStreamingSession)?.isModulatedDsd == true
        session.snapshots.collect { snap ->
            if (snap != null) {
                if (sessionTeardownInProgress) return@collect
                if (!firstOutputConfirmed) {
                    firstOutputConfirmed = true
                    if (session.state.value == SessionState.STREAMING) {
                        _sessionPaused.value = false
                    }
                }
                updateCoordinatorSessionSnapshot(snap)
                publishCoordinatorSnapshot()

                val clockProof = evaluateClockProof(
                    requestedRateHz = activeSessionSpec?.sampleRateHz ?: 0,
                    scanRateHz = getCurrentSpec()?.sampleRateHz ?: 0,
                    readbackRateHz = snap.session.clockReadbackRateHz,
                    feedbackDeviationPpm = snap.transport.feedbackRateDeviationPpm,
                    // A trusted rate read from the capture stream is withheld from the clock verdict: it
                    // would rest on the capture clock being the playback clock, which only a device witness shows.
                    feedbackTrusted = snap.transport.feedbackTrusted && !snap.transport.feedbackSourceCapture,
                    prior = getCurrentScannerResult()?.quirkProfile?.rateSwitchPrior
                        ?: com.voxmachinaaudio.player.audio.device.RateSwitchPrior.UNKNOWN,
                )
                // Snapshot-captured coherent triple.
                // The session captures trackOffsetFrames AND the commit-pending
                // flag at each snapshot emission. Publication logic uses the
                // snapshot-captured values exclusively:
                //   - If snap.immediateCutCommitPendingAtSnapshot is true → coerce to 0.
                //     The snapshot was emitted while a T14 cut was in flight; the
                //     (framesEmitted, trackOffsetFrames) pair cannot be trusted.
                //   - Otherwise, use the captured pair. This is self-consistent
                //     regardless of when SLM processes the snapshot (even after the pacing thread's
                //     handshake cleared the live flag).
                // The snapshot field captures the full three-way disjunction (`resetPending`
                // OR `_t14Request` queued OR `_inFlightRequest` mid-cut).
                // Source-aware DIGITAL normalization projection,
                // captured once here (single lambda invocation, single-consistent read)
                // and applied to both new PacingDiagnostics fields below. Reuses
                // GainController.activeDigitalNormalization — already gated DIGITAL-only
                // (rgSink==DIGITAL && dvcActive, source != NONE); null means no stage
                // (HARDWARE excluded, DIGITAL-only). A unity scalar
                // (no audible gain even though a source is nominally selected) also
                // yields no stage, matching the RG branch's own `!= 1.0f` floor above.
                val activeNorm = getActiveDigitalNormalization()
                val normActive = activeNorm != null && activeNorm.second != 1.0f && activeNorm.second > 0f
                // Captured once here (single lambda invocation) — the RAW live normalizationSource,
                // gating replayGainDb/loudnessDb below on EITHER sink. The rows' `active` predicate
                // must not read the DIGITAL-only activeNorm.first (null on HARDWARE — the rows'
                // entire reason for existing). The screen/exporter derive `active` from the dB
                // fields' own non-null-ness (see AdvancedDiagnosticsScreen row wiring), so this
                // single source-gate is the sole point of truth for both.
                val liveSource = getNormalizationSource()
                val liveReplayGainLinear = getReplayGainLinear()
                val liveLoudness = getLoudnessApplied()
                val liveLoudnessDb = liveLoudness.appliedDb
                diagnosticsPublisher.updatePeriodicTier(
                    transport = snap.transport,
                    pacing = PacingDiagnostics(
                        framesEmitted = snap.session.framesEmitted,
                        targetFrames = snap.session.targetFrames,
                        trackGeneration = snap.session.trackGenerationAtSnapshot,
                        trackPositionFrames = if (snap.session.immediateCutCommitPendingAtSnapshot) 0L
                            else (snap.session.framesEmitted - snap.session.trackOffsetFrames).coerceAtLeast(0),
                        trackDurationFrames = currentTrackDurationFrames,
                        elapsedMs = snap.session.elapsedMs,
                        framesPerChunk = snap.session.framesPerChunk,
                        driftNs = snap.session.driftNs,
                        peakDriftNs = snap.session.peakDriftNs,
                        peakPositiveDriftNs = snap.session.peakPositiveDriftNs,
                        positiveDriftOver250usCount = snap.session.positiveDriftOver250usCount,
                        positiveDriftOver500usCount = snap.session.positiveDriftOver500usCount,
                        positiveDriftOver1msCount = snap.session.positiveDriftOver1msCount,
                        positiveDriftOver2msCount = snap.session.positiveDriftOver2msCount,
                        lateChunkCount = snap.session.lateChunkCount,
                        emptyReadCount = snap.session.emptyReadCount,
                        firstFrameArrivalMs = snap.session.firstFrameArrivalMs,
                        preRollFrames = snap.session.preRollFrames,
                        sessionThreadPriority = snap.session.sessionThreadPriority,
                        sessionWorkerNicePriority = snap.session.sessionWorkerNicePriority,
                        workerTidHandshakeWaitMs = snap.session.workerTidHandshakeWaitMs,
                        wakeLockHeld = snap.session.wakeLockHeld,
                        setCurSucceeded = snap.session.setCurSucceeded,
                        setCurResultCode = snap.session.setCurResultCode,
                        selectorControlsIssued = snap.session.selectorControlsIssued,
                        selectorControlsFailed = snap.session.selectorControlsFailed,
                        uac1RateSwitchAcceptedHz = snap.session.uac1RateSwitchAcceptedHz,
                        setCurWitness = snap.session.setCurWitness,
                        clockReadbackRateHz = snap.session.clockReadbackRateHz,
                        clockReadbackMatch = snap.session.clockReadbackMatch,
                        clockValidPollResult = snap.session.clockValidPollResult,
                        clockValidPollElapsedMs = snap.session.clockValidPollElapsedMs,
                        clockProofState = clockProof.first,
                        clockProofEvidence = clockProof.second,
                        rateSwitchOutcome = deriveRateSwitchOutcome(
                            rateSwitchPrior = getCurrentScannerResult()?.quirkProfile?.rateSwitchPrior
                                ?: com.voxmachinaaudio.player.audio.device.RateSwitchPrior.UNKNOWN,
                            sessionRateDiffersFromScan = (activeSessionSpec?.sampleRateHz ?: 0) != (getCurrentSpec()?.sampleRateHz ?: 0),
                            provisionalAttempted = getProvisionalSetCurAttempted(),
                            provisionalAccepted = getProvisionalSetCurAccepted(),
                            uac1AcceptedRateHz = snap.session.uac1RateSwitchAcceptedHz,
                        ),
                        provisionalSetCurAttempted = getProvisionalSetCurAttempted(),
                        provisionalSetCurAccepted = getProvisionalSetCurAccepted(),
                        provisionalRequestedRateHz = getProvisionalRequestedRateHz(),
                        pipelineDepthFrames = snap.session.pipelineDepthFrames,
                        isReservoirStrategy = snap.session.isReservoirStrategy,
                        integrity = snap.session.integrity,
                        // Source-gated on the RAW liveSource, on EITHER sink —
                        // NOT the DIGITAL-gated activeNorm used by normalizationDb/
                        // normalizationSource below (those two stay DIGITAL-only, serving
                        // the pipeline card).
                        replayGainDb = if (liveSource == com.voxmachinaaudio.player.engine.gain.NormalizationSource.REPLAYGAIN &&
                            liveReplayGainLinear != 1.0f && liveReplayGainLinear > 0f)
                            20f * kotlin.math.log10(liveReplayGainLinear)
                        else null,
                        normalizationDb = if (normActive) 20f * kotlin.math.log10(activeNorm!!.second) else null,
                        normalizationSource = if (normActive) activeNorm!!.first else null,
                        // A limited level reports even at 0.00 dB, so the row is active and its disclosure can show.
                        loudnessDb = if (liveSource == com.voxmachinaaudio.player.engine.gain.NormalizationSource.LOUDNESS &&
                            (liveLoudnessDb != 0f || liveLoudness.limit != com.voxmachinaaudio.player.engine.gain.NormalizationLimit.NONE))
                            liveLoudnessDb
                        else null,
                        // What held the applied level below the want, and the share of the
                        // BassPrint credit that reached the listener - the same read as loudnessDb above; gated on the source alone.
                        loudnessLimit = if (liveSource == com.voxmachinaaudio.player.engine.gain.NormalizationSource.LOUDNESS)
                            liveLoudness.limit
                        else null,
                        loudnessReturnedDb = if (liveSource == com.voxmachinaaudio.player.engine.gain.NormalizationSource.LOUDNESS)
                            liveLoudness.returnedDb
                        else null,
                        rgSink = getRgSink(),
                        temperedDisplay = getTemperedDisplay(),
                        temperedSourceIsDsd = getActiveSourceIsDsd(),
                    ),
                )

                // The modulator-cost seat runs AFTER the periodic tier is published, so the
                // position the Engine restarts at is this snapshot's, not one snapshot stale. A fault in
                // the seat or in the Engine's handler is isolated and logged: it must not cancel the
                // collector (and with it the trialJob's snapshot publication) - except cancellation itself.
                if (modulated) {
                    try {
                        observeModulatorCost(modulatorCostWatch, snap)
                    } catch (e: Exception) {
                        if (e is CancellationException) throw e
                        VoxLog.e(TAG, "Modulator-cost seat failed; the collector continues", e)
                    }
                }

                // Capture spec into a local before the guard.
                val pacingSpec = activeSessionSpec ?: getCurrentSpec()
                if (getQueueMode() && pacingSpec != null && getQueueSessionGeneration() == getCurrentGeneration()) {
                    dispatchQueueEvent(QueueEvent.PacingUpdate(
                        framesEmitted = snap.session.framesEmitted,
                        targetFrames = snap.session.targetFrames,
                        outputSampleRateHz = pacingSpec.sampleRateHz,
                        pipelineDepthFrames = snap.session.pipelineDepthFrames,
                        isReservoirStrategy = snap.session.isReservoirStrategy,
                        emissionComplete = (activeSession as? PacedStreamingSession)?.emissionComplete == true,
                        pendingTransitionCount = getPendingTransitionCount(),
                        // End BEFORE start (PacedStreamingSession ordering contract): a live end then sees its start.
                        passageMixEndFrames = (activeSession as? PacedStreamingSession)?.passageMixEndFrames ?: -1L,
                        passageMixStartFrames = (activeSession as? PacedStreamingSession)?.passageMixStartFrames ?: -1L,
                        // Derived live from the pipeline's join host, never latched.
                        holdAwaitingVerdict = activeDsdPcmPipeline?.join?.isAwaitingVerdict == true,
                    ))
                }
            }
        }
    }

    /**
     * Handle successful session completion: file-mode orchestrator callback,
     * recovery bookmark capture.
     *
     * Returns [SessionTerminalLocals] for the finally block's terminal event
     * dispatch, or null if the session was invalidated or completion was already
     * handled (null falls through to the finally block; dispatch is suppressed
     * by the `terminalLocals != null` guard).
     *
     * Null return suppresses side-effect dispatch (workflow result, recovery
     * bookmark, file-mode unwind) only. The terminal [SessionCompletionEvent]
     * is emitted by [dispatchTerminalEventOnce], called from
     * [runSessionPacingLoop]'s finally, [executeInvalidateSession]'s no-owner
     * branch, and [executeStartSession]'s catch.
     *
     * NOT suspend — produces no continuation class.
     */
    private fun handleSessionSuccess(
        session: StreamingSession,
    ): SessionTerminalLocals? {
        if (sessionInvalidated) {
            Log.d(TAG, "Session completed after invalidation — cleanup suppressed")
            return null
        }
        if (!completionHandled.compareAndSet(false, true)) {
            Log.d(TAG, "Session completion already handled — suppressing duplicate")
            return null
        }

        val outcome = session.terminalOutcome() ?: SessionOutcome.COMPLETED
        val finalDiagnostics = diagnosticsPublisher.diagnostics.value
        if (outcome == SessionOutcome.COMPLETED) {
            noticeDecodeEndOf(activeSessionPipeline?.upstream)
            noticeDecodeEndOf(activeByteSessionPipeline?.upstream)
            noticeDecodeEndOf(activeDsdPipeline?.upstream)
        }
        val framesEmitted = finalDiagnostics.pacing?.framesEmitted ?: 0L

        // The terminal SessionCompletionEvent is emitted by dispatchTerminalEventOnce (called from
        // the pacing loop's finally, the invalidate's no-owner branch, and the start path's catch), not here.

        if (getFileMode()) {
            val workflowResult = when (outcome) {
                SessionOutcome.COMPLETED -> OneFilePlaybackResult.Completed(framesEmitted)
                SessionOutcome.CANCELLED -> OneFilePlaybackResult.Stopped(framesEmitted)
                SessionOutcome.ERROR -> OneFilePlaybackResult.Failed(
                    session.lastError() ?: "Unknown error",
                )
                SessionOutcome.PAUSE_DRAIN_FAILURE -> OneFilePlaybackResult.Failed(
                    session.lastError() ?: "Transport drain timeout",
                )
                // SKIPPED is dispatched via QueueEvent.SessionTerminated
                // from QueueEventBridge open-time failure sites; it does NOT flow into this
                // session-terminal path under normal operation (the session never adopted).
                // Mapped here for `when`-exhaustiveness; treat as Completed-equivalent should it ever arrive.
                SessionOutcome.SKIPPED -> OneFilePlaybackResult.Completed(framesEmitted)
            }
            getOrchestrator()?.onTerminated(workflowResult)
            if (!getQueueMode()) setFileMode(false)
        }

        val userInitiated = when (outcome) {
            SessionOutcome.ERROR -> false
            SessionOutcome.PAUSE_DRAIN_FAILURE -> true
            SessionOutcome.COMPLETED -> true
            SessionOutcome.CANCELLED -> true
            // SKIPPED is queue-auto-advance (engine
            // failure path); treat as user-initiated-equivalent (no recovery bookmark
            // needed, queue progresses on its own).
            SessionOutcome.SKIPPED -> true
        }

        if (!userInitiated && getQueueMode()) {
            val audibleIndex = getAudibleQueueIndex()
            val pacing = finalDiagnostics.pacing
            val sampleRate = getCurrentSampleRateHz() ?: getLastKnownOutputRateHz()
            val posMs = if (pacing != null) pacing.trackDeployedFrames * 1000L / sampleRate else 0L
            setRecoveryBookmark(RecoveryBookmark(
                queueIndex = audibleIndex,
                positionMs = posMs,
                timestampMs = System.currentTimeMillis(),
                cause = session.lastError() ?: "Unknown",
            ))
            Log.i(TAG, "Recovery bookmark captured: idx=$audibleIndex, pos=${posMs}ms")
        }

        return SessionTerminalLocals(
            outcome = outcome,
            framesEmitted = framesEmitted,
            lastError = session.lastError(),
            userInitiated = userInitiated,
        )
    }

    /**
     * Handle session error: recovery bookmark, file-mode orchestrator failure,
     * coordinator error reporting.
     *
     * Returns [SessionTerminalLocals] for the finally block, or null if the
     * session was invalidated (null falls through to the finally block;
     * dispatch is suppressed by the `terminalLocals != null` guard).
     *
     * NOT suspend — produces no continuation class.
     */
    private fun handleSessionError(e: Exception): SessionTerminalLocals? {
        if (sessionInvalidated) {
            Log.d(TAG, "Session error after invalidation (suppressed): ${e.message}")
            return null
        }

        if (getQueueMode()) {
            val audibleIndex = getAudibleQueueIndex()
            val pacing = diagnosticsPublisher.diagnostics.value.pacing
            val sampleRate = getCurrentSampleRateHz() ?: getLastKnownOutputRateHz()
            val posMs = if (pacing != null) pacing.trackDeployedFrames * 1000L / sampleRate else 0L
            setRecoveryBookmark(RecoveryBookmark(
                queueIndex = audibleIndex,
                positionMs = posMs,
                timestampMs = System.currentTimeMillis(),
                cause = e.message ?: "Unknown",
            ))
            Log.i(TAG, "Recovery bookmark captured (crash): idx=$audibleIndex, pos=${posMs}ms")
        }

        if (getFileMode()) {
            getOrchestrator()?.onTerminated(
                OneFilePlaybackResult.Failed(e.message ?: "Unknown error"),
            )
            if (!getQueueMode()) setFileMode(false)
        }
        addCoordinatorError(humanizeSessionError(e))

        return SessionTerminalLocals(
            outcome = SessionOutcome.ERROR,
            framesEmitted = 0L,
            lastError = null,
            userInitiated = false,
        )
    }


    fun shutdown() {
        // Cancel the SupervisorJob that parents this scope.
        scope.coroutineContext[Job]?.cancel()
    }
}

/**
 * Pure-helper extraction of the non-seekable-source guard + §SC16 seek-after-start + Living
 * Volume preserve-pause dispatch sequence. The instance method reads SLM state via
 * lambdas/values and delegates here.
 *
 * **Invariant 1 — non-seekable guard:**
 * suppress §SC16 seek dispatch for non-seekable network DSD sources.
 * HTTP-backed DsdByteSource cannot honour Range mid-stream on servers that
 * don't support partial requests; the seek would silently no-op or fail the
 * source. Both pending seek-frame AND seek-positionMs are cleared so the
 * §SC16 blocks below observe null. Preserve-pause is still honoured (pause
 * is transport, not seek).
 *
 * **Invariant 2 — §SC16 frame-domain seek:** if pending frame is non-null
 * and > 0 (and not suppressed by the guard), [seekTo] is invoked with
 * `trackOffsetFrames + seekFrame`. Consume-and-clear: the field is read
 * once, then cleared.
 *
 * **Invariant 3 — §SC16 Living Volume positionMs-domain seek:** conversion
 * positionMs → frames uses the NEW session's [getCurrentSampleRateHz] (pre-conversion at the
 * OLD session's rate is forbidden).
 * Consume-and-clear.
 *
 * **Invariant 4 — Living Volume preserve-pause ordering:** [pause] is
 * invoked BEFORE the caller's `session.start()`. The pacing loop's first
 * iteration must enter the pause sub-loop with no audio leak.
 * Consume-and-clear.
 *
 * The caller invokes `session.start()` AFTER this helper returns. The
 * preserve-pause ordering is therefore: this helper's [pause] call →
 * caller's start. The guard + §SC16 ordering is preserved: the guard fires before
 * either §SC16 block reads its pending field.
 */
internal fun dispatchSeekAfterStartAndPreservePause(
    isDsdSourceSeekable: Boolean?,
    getPendingStartSeekFrame: () -> Long?,
    setPendingStartSeekFrame: (Long?) -> Unit,
    getPendingStartSeekPositionMs: () -> Long?,
    setPendingStartSeekPositionMs: (Long?) -> Unit,
    getPendingStartPaused: () -> Boolean,
    setPendingStartPaused: (Boolean) -> Unit,
    getCurrentSampleRateHz: () -> Int?,
    trackOffsetFrames: Long,
    seekTo: (Long) -> Unit,
    pause: () -> Unit,
) {
    // Suppress §SC16 seek dispatch for non-seekable network DSD sources.
    // Note: isDsdSourceSeekable == null means no active DSD source — the guard does
    // not apply. Only false (a DSD source that explicitly reports !isSeekable)
    // triggers suppression. This preserves the production predicate
    // `activeSwappableDsdByteSource?.isSeekable == false` semantics exactly.
    if (isDsdSourceSeekable == false) {
        if (getPendingStartSeekFrame() != null || getPendingStartSeekPositionMs() != null) {
            android.util.Log.d(
                "SessionLifecycleMgr",
                "§SC16 / WL-16: seek suppressed — active DSD source is not seekable (network DSD)",
            )
        }
        setPendingStartSeekFrame(null)
        setPendingStartSeekPositionMs(null)
    }

    // §SC16: Seek-after-start for RestartCurrentAtFrame.
    val seekFrame = getPendingStartSeekFrame()
    setPendingStartSeekFrame(null)
    if (seekFrame != null && seekFrame > 0) {
        seekTo(trackOffsetFrames + seekFrame)
    }

    // §SC16 Living Volume: Seek-after-start for RestartCurrentAtPositionMs.
    // Conversion uses the NEW session's sampleRateHz.
    val seekPositionMs = getPendingStartSeekPositionMs()
    setPendingStartSeekPositionMs(null)
    if (seekPositionMs != null && seekPositionMs >= 0) {
        val sampleRate = getCurrentSampleRateHz()
        if (sampleRate != null && sampleRate > 0) {
            val convertedFrame = seekPositionMs * sampleRate / 1000
            android.util.Log.i(
                "SessionLifecycleMgr",
                "Living Volume §SC16 adopt-time seek: ${seekPositionMs}ms " +
                    "@ ${sampleRate}Hz → frame $convertedFrame (offset=$trackOffsetFrames)",
            )
            seekTo(trackOffsetFrames + convertedFrame)
        }
    }

    // §SC16 Living Volume preserve-pause: if the pre-toggle session was paused,
    // pause the new session BEFORE caller's session.start() so the pacing loop
    // enters its first iteration in paused state — no audio leak.
    if (getPendingStartPaused()) {
        setPendingStartPaused(false)
        pause()
        android.util.Log.i(
            "SessionLifecycleMgr",
            "Living Volume §SC16 preserve-pause: new session pre-paused",
        )
    }
}
