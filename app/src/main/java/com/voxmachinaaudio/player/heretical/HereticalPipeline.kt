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

// Zero engine.* or audio.* imports.
package com.voxmachinaaudio.player.heretical

import android.content.Context
import android.util.Log
import com.voxmachinaaudio.player.bt.BtConnectPermissionGate
import com.voxmachinaaudio.player.data.sanctum.SanctumWriter
import com.voxmachinaaudio.player.data.sanctum.asHereticalEmitter
import com.voxmachinaaudio.player.bt.BtRoutePreferences
import com.voxmachinaaudio.player.bt.BtRouteRepository
import com.voxmachinaaudio.player.heretical.route.HereticalRouteSelection
import com.voxmachinaaudio.player.common.MediaSyncState
import com.voxmachinaaudio.player.common.PipelineDiagnostics
import com.voxmachinaaudio.player.common.PlaybackController
import com.voxmachinaaudio.player.common.TransportState
import com.voxmachinaaudio.player.heretical.diagnostics.HereticalCodecShift
import com.voxmachinaaudio.player.heretical.diagnostics.HereticalDiagnostics
import com.voxmachinaaudio.player.heretical.diagnostics.HereticalDiagnosticsSnapshot
import com.voxmachinaaudio.player.heretical.diagnostics.HereticalMediaSyncProjection
import com.voxmachinaaudio.player.heretical.diagnostics.HereticalPosture
import com.voxmachinaaudio.player.heretical.diagnostics.HereticalRoute
import com.voxmachinaaudio.player.heretical.dsp.AuditoryCompConfiguration
import com.voxmachinaaudio.player.heretical.dsp.ConvolverConfiguration
import com.voxmachinaaudio.player.heretical.dsp.ConvolverIr
import com.voxmachinaaudio.player.heretical.dsp.CrossfeedConfiguration
import com.voxmachinaaudio.player.heretical.dsp.EqConfiguration
import com.voxmachinaaudio.player.common.FidelityPolicy
import com.voxmachinaaudio.player.heretical.session.GainState
import com.voxmachinaaudio.player.heretical.session.HereticalMeasuredLoudness
import com.voxmachinaaudio.player.heretical.session.HereticalSessionFactory
import com.voxmachinaaudio.player.heretical.session.HereticalTemperedSnapshot
import com.voxmachinaaudio.player.heretical.session.RequestIdentity
import com.voxmachinaaudio.player.heretical.session.RgComputed
import com.voxmachinaaudio.player.heretical.transform.ResamplerFilterMode
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.stateIn

/**
 * Top-level heretical pipeline — the structurally segregated peer to `PlaybackEngine`.
 *
 * ## Role
 *
 * `HereticalPipeline` is the `internal` module boundary the
 * [com.voxmachinaaudio.player.service.PlaybackService]
 * calls for heretical-mode playback. All transport verbs, seek, skip,
 * diagnostics, and flip FSM integration are live, including [duck]/[unduck].
 *
 * ## Structure
 *
 * ```
 * HereticalPipeline
 *   └── HereticalController         (FSM state)
 *   └── HereticalMediaSyncProjection (common.MediaSyncState)
 *   └── HereticalSessionFactory     (session construction)
 *   └── HereticalLifecycleManager   (session coroutine + MediaSync poll)
 *   └── HereticalQueueWorker        (queue progression + session dispatch)
 *   └── BtRouteRepository           (live BT device enumeration)
 *   └── BtRoutePreferences          (persisted route preference)
 * ```
 *
 * ## Segregation
 *
 * Zero `engine.*` and zero `audio.*` imports. The pipeline imports only `common/`,
 * `heretical/`, `bt/`, and external Android/Kotlin APIs.
 *
 * ## Construction is cheap
 *
 * `HereticalPipeline` construction is cheap. [acquireOutput] (which
 * opens the AudioTrack) is gated on the service confirming USB release. Until then the
 * pipeline is constructed but [acquireOutput] has not been called.
 *
 * ## Diagnostics flow
 *
 * [diagnosticsFlow] emits [com.voxmachinaaudio.player.common.PipelineDiagnostics] as
 * [HereticalDiagnostics]. The service merges this with the USB pipeline's diagnostics flow
 * and exposes a single `Flow<PipelineDiagnostics>` to the ViewModel.
 */
internal class HereticalPipeline(
    private val appContext: Context,
    private val scope: CoroutineScope,
    private val queueSource: HereticalQueueSource,
    private val readRequestIdentity: () -> RequestIdentity, // the request's songId, URI, MIME and DSD witness from ONE observation of the current track (threaded to the factory)
    private val getDisplayName: () -> String?,
    private val getEqConfiguration: () -> EqConfiguration?,
    private val getConvolverConfiguration: () -> ConvolverConfiguration?,
    private val getLoadedConvolverIr: () -> ConvolverIr?,
    private val getCrossfeedConfiguration: () -> CrossfeedConfiguration?,
    private val getAuditoryCompConfiguration: () -> AuditoryCompConfiguration?,
    private val getResamplerFilterMode: () -> ResamplerFilterMode,
    // ── RG boundary computation — RG ONLY ─────
    // Digital-volume and channel-balance lambdas are not part of this path.
    // ONE boundary computation lambda computes RG; no lambda reads engine state. The computation lives at the
    // service boundary (PlaybackService, outside the seal); heretical/ only emits primitives.
    /**
     * Computes the RG scalar from the heretical track's own decoded tags.
     *
     * Receives the four float primitives (NaN = absent) from [AudioSourceResult] and an
     * [isOpus] flag; returns [RgComputed] holding the linear scalar, active flag, and mode label.
     * The body in PlaybackService calls ReplayGainTagParser + ReplayGainScalar + live store state;
     * only plain primitives cross the heretical seal.
     *
     * Default: unity/inactive/null — safe for test contexts that omit the full service computation.
     */
    private val computeRg: (
        trackGainDb: Float, trackPeak: Float,
        albumGainDb: Float, albumPeak: Float,
        isOpus: Boolean,
        creditDb: Float,
        measured: HereticalMeasuredLoudness?,
    ) -> RgComputed = { _, _, _, _, _, _, _ -> RgComputed(linear = 1.0f, active = false, modeLabel = null) }, // credit + the snapshot's measured loudness
    /**
     * Optional [SanctumWriter] for heretical-axis
     * Sanctum emissions. When non-null, each session's lifecycle is observed and the
     * three parallel-axis rows (`heretical_session_start`, `heretical_listening`,
     * `heretical_completion`) are emitted. Null when the Sanctum is not yet initialized
     * or in test contexts.
     *
     * Converted to [HereticalSanctumEmitter] at the LifecycleManager
     * seam; the pipeline still receives the concrete [SanctumWriter] and adapts it via
     * [com.voxmachinaaudio.player.data.sanctum.asHereticalEmitter].
     */
    private val sanctumWriter: SanctumWriter? = null,
    /**
     * Returns the current fidelity policy at session-start time.
     *
     * Injected as a lambda (mirroring the other accessor lambdas) so `HereticalPipeline` stays
     * pure of any direct service dependency. The service supplies `{ selectedPolicy.value }`.
     *
     * Default: `{ FidelityPolicy.HERETICAL }` — safe for test contexts.
     */
    private val getPolicy: () -> FidelityPolicy = { FidelityPolicy.HERETICAL },
    /** The queue's next entry, for running one song into the next; null when nothing follows. */
    private val readNextTrack: () -> com.voxmachinaaudio.player.heretical.session.HereticalNextTrack? = { null },
    /**
     * The stage's two injected lambdas, threaded to [HereticalSessionFactory] (see its KDoc). Defaults leave the lane
     * exactly as it was: notch 0, no reader (no stage, no read).
     */
    private val getTemperedNotch: () -> Int = { 0 },
    private val readTemperedSnapshot: (suspend (songId: Long, notch: Int, policy: FidelityPolicy) -> HereticalTemperedSnapshot?)? = null,
    /** The skip length set now, in seconds; 0 keeps nothing ready. */
    private val getSkipSeconds: () -> Int = { 0 },
    /** The transition length set now, in seconds, and a track's beat grid: both threaded to the factory for the crossfade. */
    private val getTransitionSeconds: () -> Int = { 0 },
    private val readTempoGrid: (suspend (songId: Long) -> com.voxmachinaaudio.player.common.TempoGrid?)? = null,
    /**
     * Abandons a startup restore of the saved room that is still pending, threaded to the factory
     * ([HereticalSessionFactory.create] calls it at its top, so no create waits). Wired in the service (this lane must not import
     * `engine.*`). Required: a pipeline is always given one.
     */
    private val abandonRoomRestore: () -> Unit,
) : PlaybackController {

    internal companion object {
        private const val TAG = "HereticalPipeline"

        /**
         * Pure bookmark logic for the double-noisy-event deduplication in [pauseForRouteDisconnectToSpeaker].
         *
         * Semantics:
         * - `pending == null`: no prior disconnect frame exists — use `incoming` unconditionally.
         * - `incoming > 0L`: a non-zero frame was captured — it carries real position data; use it.
         * - Otherwise: preserve `pending` (duplicate noisy event returned a zero/empty frame).
         *
         * Companion (not instance) so JVM unit tests can call it without constructing a
         * [HereticalPipeline] (which requires Android context and DataStore).
         *
         * @param pending the last captured disconnect frame, or null if none yet captured.
         * @param incoming the frame returned by [HereticalLifecycleManager.closeActiveSessionAndMarkPaused].
         * @return the frame to write to [pendingRouteDisconnectSeekFrame].
         */
        internal fun resolveDisconnectFrame(pending: Long?, incoming: Long): Long =
            if (pending == null || incoming > 0L) incoming else pending
    }

    public val btRouteRepository: BtRouteRepository = BtRouteRepository(appContext, scope)
    public val btRoutePreferences: BtRoutePreferences = BtRoutePreferences.from(appContext)

    /**
     * Cached last-known route selection from [btRoutePreferences].
     *
     * Updated by a non-blocking coroutine collector on [scope], and written
     * directly by two other paths so the cache does not lag the saved preference: the route-
     * disconnect handler ([armRouteDisconnectToSpeakerPauseBarrier], [pauseForRouteDisconnectToSpeaker]),
     * which sets it to [HereticalRouteSelection.BuiltInSpeaker], and [setCachedSelectedRoute],
     * which the service's arrival watcher calls to set the arrived
     * Bluetooth route.
     * Defaults to [HereticalRouteSelection.BuiltInSpeaker] (cold-start — no preference read yet).
     * [play] reads this synchronously without blocking.
     *
     * A [HereticalRouteSelection], not a `Pair<String,BtProfile>?`.
     *
     * @Volatile: written by the DataStore collector coroutine, the disconnect handler and the
     * arrival watcher's [setCachedSelectedRoute]; read by the caller of [play].
     */
    @Volatile private var cachedSelectedRoute: HereticalRouteSelection = HereticalRouteSelection.BuiltInSpeaker
    @Volatile private var pendingRouteDisconnectSeekFrame: Long? = null

    /**
     * Synchronous barrier raised as the FIRST statement of [armRouteDisconnectToSpeakerPauseBarrier]
     * and cleared only in the `finally` of [pauseForRouteDisconnectToSpeaker], after the stale
     * session is closed.
     *
     * Guards the Looper gap between the synchronous arm call and the coroutine-dispatched
     * [pauseForRouteDisconnectToSpeaker]: in that window the controller state is Paused but
     * [hasActiveSession] is still true. A queued AVRCP / widget `requestPlay` could take the
     * `Paused + hasActiveSession → resume()` branch and audibly resume the stale BT session
     * before the closing coroutine runs. The barrier causes [requestPlay]'s heretical resume
     * path to log-and-return, swallowing the race. The user can press Play again once the
     * barrier settles (sub-tick). Exception-safe: the `finally` in [pauseForRouteDisconnectToSpeaker]
     * guarantees the barrier is cleared on every exit path including exceptions.
     *
     * @see isRouteDisconnectBarrierPending
     * @see armRouteDisconnectToSpeakerPauseBarrier
     * @see pauseForRouteDisconnectToSpeaker
     */
    @Volatile private var routeDisconnectBarrierPending = false

    /**
     * Exposes the disconnect→stale-resume race barrier state for [PlaybackService.requestPlay].
     *
     * True from the first statement of [armRouteDisconnectToSpeakerPauseBarrier] until the
     * `finally` of [pauseForRouteDisconnectToSpeaker] clears it. Any heretical resume attempt
     * while this is true is a spurious AVRCP/widget artifact; [requestPlay] should swallow it.
     * So is the `requestPlay` of the arrival watcher: an arrival
     * landing inside the barrier window is swallowed like any other play; the listener presses
     * Play again once the barrier settles.
     */
    public val isRouteDisconnectBarrierPending: Boolean get() = routeDisconnectBarrierPending

    /**
     * Debounce job for the passthrough→float rebuild path.
     *
     * A rapid RG on/off toggle fires multiple [refreshGain] calls through the plain `.collect`
     * in the service's two RG collectors. [sessionMutex] serializes the rebuilds but does NOT
     * collapse a queued storm. This field enables cancel-and-relaunch debounce: each rebuild
     * branch cancels the prior pending job and launches a new one with a ~250 ms settle window,
     * so only the FINAL toggle state triggers the actual rebuild.
     *
     * @Volatile: written and cancelled from the service coroutine scope, readable from any thread.
     * Initialized to null (no pending rebuild). Cleared to null inside the launch body after
     * the rebuild completes or is skipped due to early-return.
     */
    @Volatile private var rgRebuildDebounceJob: Job? = null

    private val controller = HereticalController()

    private val mediaSyncProjection = HereticalMediaSyncProjection(queueSource)

    private val sessionFactory: HereticalSessionFactory = HereticalSessionFactory(
        appContext = appContext,
        btRouteRepository = btRouteRepository,
        btRoutePreferences = btRoutePreferences,
        getDisplayName = getDisplayName,
        readRequestIdentity = readRequestIdentity,
        getEqConfiguration = getEqConfiguration,
        getConvolverConfiguration = getConvolverConfiguration,
        getLoadedConvolverIr = getLoadedConvolverIr,
        getCrossfeedConfiguration = getCrossfeedConfiguration,
        getAuditoryCompConfiguration = getAuditoryCompConfiguration,
        getResamplerFilterMode = getResamplerFilterMode,
        // Thread computeRg boundary lambda to factory.
        computeRg = computeRg,
        dispatchEvent = { event -> handlePipelineEvent(event) },
        // Live route witnessing — re-emit diagnostics with the updated outputRoute
        // whenever the AudioTrack's routed device changes (initial + mid-session).
        // Arity extended to carry device name so
        // handleRouteChanged can propagate deviceProductName in the same re-emit.
        onRouteChanged = { route, deviceName -> handleRouteChanged(route, deviceName) },
        // Pacing-thread callback after a filter-mode hot-swap completes.
        // Re-emits diagnostics with the new ResamplerFilterMode so the Pipeline Card
        // RESAMPLE "Filter" row reflects the change immediately.
        onFilterModeApplied = { mode, _ ->
            val current = _diagnostics.value
            if (current != null) {
                _diagnostics.value = HereticalDiagnostics(current.snapshot.copy(resamplerFilterMode = mode))
            }
        },
        // A filter-mode offer accepted at the offer time but refused at the drain: the same place the offer-time
        // refusal is logged (commitResamplerFilterMode), with the typed reason and both rates. Mode kept.
        onFilterModeRefused = { mode, reason, sourceRateHz, targetRateHz ->
            Log.w(
                TAG,
                "filter-mode drain: mode=$mode REFUSED (${reason.name}, $sourceRateHz Hz to $targetRateHz Hz); " +
                    "current mode and resampler kept",
            )
            // A late refusal is published too, so the kept line explains the badge / picker disagreement.
            recordResamplerRefusal(mode, reason, sourceRateHz, targetRateHz)
        },
        // Device-key resolver lambda — delegates to SanctumWriter's public
        // accessor, which queries the covenant witness table via the private DAO. The lambda
        // keeps heretical/ hermetically sealed (no data.db.sanctum import inside the pipeline).
        // Null when sanctumWriter is absent (test contexts, pre-Sanctum configurations).
        resolveDeviceKey = sanctumWriter?.let { sw -> sw::selectCanonicalDeviceKeyByName },
        // Runtime wired-only contract enforcement on the
        // native-DSD session. When the live route departs WiredHeadset to a DEFINITE non-eligible
        // route (BT/Speaker, device non-null), the routing callback fires this lambda.
        // Dispatches on scope so the routing callback thread is not blocked and no lock is
        // acquired from the callback (mirrors the BECOMING_NOISY → pause wiring in PlaybackService,
        // but stop rather than pause — a non-wired route cannot carry ENCODING_DSD).
        onDsdRouteViolation = { scope.launch { stop() } },
        getTemperedNotch = getTemperedNotch,
        readTemperedSnapshot = readTemperedSnapshot,
        abandonRoomRestore = abandonRoomRestore,
        getTransitionSeconds = getTransitionSeconds,
        getSkipSeconds = getSkipSeconds,
        readTempoGrid = readTempoGrid,
    )

    private val lifecycleManager: HereticalLifecycleManager = HereticalLifecycleManager(
        scope = scope,
        controller = controller,
        mediaSyncProjection = mediaSyncProjection,
        // Seek-via-restart — stop current session and start a new one at the seek frame.
        // Internal to heretical/; no engine.* or audio.* types involved.
        onSeekRestart = { framePosition -> play(seekFramePosition = framePosition) },
        // Synchronous diagnostics snapshot re-emit on every session install.
        // Fires inside sessionMutex before the pacing loop starts, giving the Pipeline Card
        // an immediate update that does not wait for the async routing callback (~50-200 ms).
        // The route-callback path (handleRouteChanged) is retained for live route changes.
        onSessionInstalled = { snapshot -> _diagnostics.value = HereticalDiagnostics(snapshot) },
        // Sanctum parallel-axis emission.
        // Adapt SanctumWriter to HereticalSanctumEmitter interface.
        sanctumWriter = sanctumWriter?.asHereticalEmitter(),
        queueSource = queueSource,
        // Live posture propagation — mirrors handleRouteChanged but for posture.
        // Drives PENITENT badge updates (GRANTED / DENIED / RECONNECTING) live.
        onPostureChanged = { posture -> handlePostureChanged(posture) },
        // Hermetic wired-device presence check. Reads BtRouteRepository.wiredConnected
        // at reconnect time so HereticalReconnectWorker can short-circuit when the wired
        // device is gone — without importing bt.* inside the worker (charter.H1 preserved).
        wiredConnectedFn = { btRouteRepository.wiredConnected.value },
        // The next song of a running session is heard: its diagnostics, on the route and filter that are live now.
        onSongHeard = { snapshot -> handleSongHeard(snapshot) },
        onCrossfadeAudible = { onCrossfadeAudible?.invoke() },
    )

    private val queueWorker = HereticalQueueWorker(
        scope = scope,
        queueSource = queueSource,
        sessionFactory = sessionFactory,
        lifecycleManager = lifecycleManager,
        btRoutePreferencesFlow = btRoutePreferences.selectedRouteSelection(),
        getPolicy = getPolicy,
        readNextTrack = readNextTrack,
    )

    /**
     * Serializes the COMPOUND skip operations [next] and [previous] so a rapid double-tap
     * cannot interleave their `stop()` → `advance()` → `play()` (or queue-retreat) sequences.
     *
     * The lifecycle [HereticalLifecycleManager.sessionMutex]
     * already guarantees the single-AudioTrack invariant (it serializes each individual
     * `stop`/`launchSession`), so pile-up is impossible. But `queueSource.advance()` runs
     * BETWEEN that stop and that launch, unprotected — two concurrent [next] calls could
     * advance the cursor twice while only the last launch wins, landing on the wrong track.
     * This mutex makes each skip's read-advance-launch atomic with respect to another skip.
     *
     * ## No deadlock with [HereticalLifecycleManager.sessionMutex]
     *
     * [skipMutex] is acquired ONLY by [next]/[previous]. The `stop()`/`play()`/`launchSession`
     * calls inside them acquire the DISTINCT lifecycle `sessionMutex`; neither re-enters
     * [skipMutex]. Auto-advance (natural track completion) reaches `launchSession` directly
     * and never calls [next]/[previous], so it never contends for [skipMutex]. A flip's
     * `releaseOutput()`→`stop()` likewise touches only `sessionMutex`.
     */
    private val skipMutex = Mutex()

    init {
        // Keep cachedSelectedRoute current so play() can pass the user's
        // preferred route selection to HereticalQueueWorker.startTrack without blocking on DataStore.
        // Now collects HereticalRouteSelection so BuiltInSpeaker
        // propagates through the play() → startTrack() → create() chain.
        btRoutePreferences.selectedRouteSelection()
            .onEach { selection -> cachedSelectedRoute = selection }
            .launchIn(scope)
    }

    /**
     * Set [cachedSelectedRoute] now, so a [play] a moment after
     * the service saved the arrived route reads it without waiting on the DataStore collector.
     */
    internal fun setCachedSelectedRoute(selection: HereticalRouteSelection) {
        cachedSelectedRoute = selection
    }


    /**
     * Observable heretical-specific FSM state.
     *
     * Retains the [HereticalControllerState] type so existing service call sites that compare
     * against concrete enum values (e.g. `state == HereticalControllerState.Paused`) continue
     * to compile. Host code that needs the pipeline-agnostic [TransportState] should read
     * [controllerState] (the [PlaybackController] interface property) instead.
     *
     * Named distinctly from `controllerState` to avoid a type conflict with the interface
     * property [controllerState] : [StateFlow]<[TransportState]>.
     */
    public val hereticalState: StateFlow<HereticalControllerState> = controller.state

    /**
     * Pipeline-agnostic transport state — implements [PlaybackController.controllerState].
     *
     * Maps [HereticalControllerState] → [TransportState]:
     * - [HereticalControllerState.Idle]      → [TransportState.Idle]
     * - [HereticalControllerState.Preparing] → [TransportState.Preparing]
     * - [HereticalControllerState.Playing]   → [TransportState.Playing]
     * - [HereticalControllerState.Paused]    → [TransportState.Paused]
     * - [HereticalControllerState.Stopped]   → [TransportState.Stopped]
     */
    override val controllerState: StateFlow<TransportState> =
        controller.state
            .map { state ->
                when (state) {
                    HereticalControllerState.Idle      -> TransportState.Idle
                    HereticalControllerState.Preparing -> TransportState.Preparing
                    HereticalControllerState.Playing   -> TransportState.Playing
                    HereticalControllerState.Paused    -> TransportState.Paused
                    HereticalControllerState.Stopped   -> TransportState.Stopped
                }
            }
            .stateIn(scope, SharingStarted.Eagerly, TransportState.Idle)

    /**
     * Observable [MediaSyncState] for MediaSession / notification sync.
     * Implements [PlaybackController.mediaSyncState].
     * The service merges this with the USB pipeline's projection.
     */
    override val mediaSyncState: StateFlow<MediaSyncState> = mediaSyncProjection.state

    /**
     * Diagnostics flow — emits [HereticalDiagnostics] (implements [PipelineDiagnostics]).
     * The service merges with PlaybackDiagnostics.
     */
    private val _diagnostics = MutableStateFlow<HereticalDiagnostics?>(null)
    override val diagnosticsFlow: Flow<PipelineDiagnostics> =
        _diagnostics.map { it ?: HereticalDiagnostics(emptyDiagnosticsSnapshot()) }

    /**
     * Current witnessed output route, or null if no diagnostics emitted yet.
     * Synchronous read for the notification label.
     */
    public val currentOutputRoute: HereticalRoute?
        get() = (_diagnostics.value as? HereticalDiagnostics)?.snapshot?.outputRoute


    /**
     * Start playback of the currently loaded track.
     *
     * Reads route preference from [btRoutePreferences] and begins session construction.
     * No-op if a session is already active ([HereticalControllerState.Playing] or [Preparing]).
     *
     * ## FSM safety
     *
     * [controller.startPreparing] is called before [HereticalQueueWorker.startTrack] to
     * reflect the preparing state. On [HereticalPipelineEvent.SessionRejected] or any
     * [HereticalPipelineEvent.SessionError] the controller is immediately reset to [Idle]
     * so subsequent [play] calls are accepted (not silently ignored due to stuck [Preparing]).
     *
     * @param seekFramePosition Frame offset from track start at which playback begins.
     *   0 = beginning (default). Non-zero on seek-via-restart: [lifecycleManager.seekTo]
     *   calls [play] with the requested frame so [HereticalSessionFactory.create] opens the
     *   source and immediately seeks before the first read. Internal to heretical/.
     */
    public fun play(
        outputSampleRateHz: Int = HereticalSessionFactory.CODEC_FALLBACK_SAMPLE_RATE_HZ,
        seekFramePosition: Long = 0L,
    ) {
        val currentState = controller.state.value
        if (currentState == HereticalControllerState.Playing ||
            currentState == HereticalControllerState.Preparing
        ) {
            Log.d(TAG, "play: already in $currentState — ignoring")
            return
        }
        controller.startPreparing()

        // Route selection read from the in-memory cache updated by the DataStore collector
        // in the init block (non-blocking, no runBlocking).
        // HereticalRouteSelection — BuiltInSpeaker propagates.
        val routeSelection: HereticalRouteSelection = cachedSelectedRoute
        val effectiveSeekFrame = pendingRouteDisconnectSeekFrame?.also { frame ->
            pendingRouteDisconnectSeekFrame = null
            Log.d(TAG, "play: consuming route-disconnect pause frame=$frame")
        } ?: seekFramePosition

        // The build is suspend (create, then launchSession which awaits prior-session teardown), so it launches on scope.IO and the service's
        // non-suspend callers (requestSkipNext, requestJumpToQueueIndex, acquireOutput) are unblocked. NO runBlocking.
        // Through the worker's ONE build owner, which ends the prior build first (never two creates in flight).
        queueWorker.launchStartTrack(
                routeSelection = routeSelection,
                outputSampleRateHz = outputSampleRateHz,
                seekFramePosition = effectiveSeekFrame,
                // Wrap the event handler so that SessionRejected / SessionError
                // reset the controller to Idle, making the next play() call accepted.
                onEvent = { event ->
                    when (event) {
                        // SessionEmpty shares the reset path with
                        // SessionRejected. play() called startPreparing() before startTrack, so
                        // BOTH the rejected and empty outcomes must resetToIdle() or the controller
                        // strands in Preparing. NOTE: this when has an `else -> Unit` arm, so the
                        // compiler will NOT force SessionEmpty here — omitting it silently strands
                        // the controller.
                        is HereticalPipelineEvent.SessionRejected,
                        is HereticalPipelineEvent.SessionEmpty -> {
                            Log.w(TAG, "play: no session started (rejected/empty) — resetting controller to Idle (FIX B)")
                            controller.resetToIdle()
                            // This path bypasses launchSession, which is the only
                            // consumer of pauseNextSession. Clear it so an armed mini-flip pause
                            // that then rejected cannot strand the flag and start the NEXT (valid)
                            // play paused.
                            lifecycleManager.setPauseNextSession(false)
                        }
                        is HereticalPipelineEvent.SessionError -> {
                            Log.e(TAG, "play: session error — resetting controller to Idle (FIX B)")
                            controller.resetToIdle()
                            lifecycleManager.setPauseNextSession(false) // see SessionRejected
                        }
                        else -> Unit
                    }
                    handlePipelineEvent(event)
                },
        )
    }

    /**
     * Stop the active session and await full AudioTrack release. Idempotent.
     *
     * Implements [PlaybackController.stop].
     *
     * Suspend so callers (service skip/flip paths) can await teardown before
     * opening a new session. Service callers must use [serviceScope.launch { stop() }]
     * or a suspend context — never [runBlocking] on the main thread.
     */
    override suspend fun stop() {
        Log.d(TAG, "stop()")
        queueWorker.stop()
    }

    /** Pause the active session. No-op when no session is active. Implements [PlaybackController.pause]. */
    override fun pause() {
        Log.d(TAG, "pause()")
        queueWorker.pause()
    }

    /** Resume a paused session. Implements [PlaybackController.resume]. */
    override fun resume() {
        Log.d(TAG, "resume()")
        queueWorker.resume()
    }

    public val hasActiveSession: Boolean
        get() = lifecycleManager.hasActiveSession()

    public fun armRouteDisconnectToSpeakerPauseBarrier() {
        routeDisconnectBarrierPending = true // FIRST: raise barrier before any state change
        cachedSelectedRoute = HereticalRouteSelection.BuiltInSpeaker
        queueWorker.suppressRouteDisconnectAutoAdvance()
        queueWorker.pause()
    }

    public suspend fun pauseForRouteDisconnectToSpeaker() {
        armRouteDisconnectToSpeakerPauseBarrier()
        try {
            val incoming = lifecycleManager.closeActiveSessionAndMarkPaused()
            val resolved = resolveDisconnectFrame(pending = pendingRouteDisconnectSeekFrame, incoming = incoming)
            if (resolved == pendingRouteDisconnectSeekFrame && pendingRouteDisconnectSeekFrame != null) {
                Log.d(TAG, "pauseForRouteDisconnectToSpeaker: preserving existing disconnect frame " +
                    "${pendingRouteDisconnectSeekFrame}; duplicate noisy event returned frame=$incoming")
            }
            pendingRouteDisconnectSeekFrame = resolved
        } finally {
            queueWorker.clearRouteDisconnectAutoAdvanceSuppression()
            routeDisconnectBarrierPending = false // LAST: lower barrier only after session is closed
        }
        try {
            btRoutePreferences.saveBuiltInSpeaker()
        } catch (t: Throwable) {
            Log.e(TAG, "pauseForRouteDisconnectToSpeaker: failed to persist speaker selection", t)
        }
        cachedSelectedRoute = HereticalRouteSelection.BuiltInSpeaker
        Log.i(TAG, "pauseForRouteDisconnectToSpeaker: speaker selected and active stream closed")
    }

    /**
     * Update output gain. No-op when no session is active.
     * Implements [PlaybackController.setNativeGain].
     */
    override fun setNativeGain(left: Float, right: Float) {
        lifecycleManager.setNativeGain(left, right)
    }

    /**
     * Live RG path: pushes the updated [GainState] to the active session's gain stage
     * ([HereticalLifecycleManager.refreshGain]) AND re-emits [_diagnostics] with the RG
     * fields recomputed via [HereticalSessionFactory.computeRgFromCache] — which invokes the
     * injected computeRg lambda over the @Volatile cached primitives for the current track.
     *
     * ## Re-emit rationale
     *
     * [HereticalDiagnosticsSnapshot] stamps RG fields once at session construction. A mid-session
     * RG toggle swaps [gainStateRef] live but leaves the frozen snapshot unchanged, so
     * [HereticalDiagnosticsSnapshot.replayGainLinear] goes stale until the next session rebuild.
     * The re-emit here corrects the snapshot in place by calling [sessionFactory.computeRgFromCache] —
     * NOT from the frozen snapshot's own RG fields (which [updateGain] never updates; a naive
     * `.copy()` would re-publish a stale lie).
     *
     * [currentDiagSnapshotOrNull] prefers the AAudio session, so one re-emit covers both
     * AudioTrack and AAudio transports.
     *
     * If [currentDiagSnapshotOrNull] returns null (no active session), the re-emit is an
     * explicit NO-OP — re-emitting against a dead session's frozen snapshot would mix a
     * fresh gain with stale route/device fields. The next session stamps fresh RG at
     * construction anyway.
     *
     * ## Session rebuild — two directions
     *
     * Gain is live via [AtomicReference] for sessions already on the float arm. However,
     * two exceptional paths require a full session rebuild rather than a live push:
     *
     * **Passthrough→float upgrade (RG enabled mid-session):**
     * A PENITENT integer-passthrough session (Arm 0: `gainStage=null`, `readFloat=false`)
     * cannot apply a gain stage because the gain pipeline was not wired at construction.
     * Pushing a [GainState] into such a session is a silent no-op, and emitting
     * `replayGainActive=true` on the card while raw integers pass to the DAC is a §C2
     * truth-witness lie.
     * Fix: when the posture is a native passthrough with `transformation == null` —
     * `PenitentGranted` (EXCLUSIVE tier) OR `PenitentNative` (SHARED tier) — AND
     * `freshRg.active == true`, launch a session rebuild instead. The rebuild re-runs SELECTING + COMMIT with `rgActive=true`,
     * disconfirms passthrough, and lands on the float arm where gainStage IS wired. The truthful
     * prior snapshot holds until the rebuilt session stamps its own truth.
     *
     * **Float→passthrough restore (RG disabled mid-session, untouched restoration):**
     * When the active session is on the float arm SOLELY because RG blocked passthrough at
     * COMMIT (`liveSnap.passthroughBlockedByGainOnly == true`) AND RG is now inactive
     * (`freshRg.active == false`), the session should return to the integer-passthrough arm so
     * the passthrough badge is reinstated (no resample/repack/DSP — conform disclosed separately). This is a
     * fidelity RESTORATION, not a lie-fix — the float session is already truthful; the rebuild
     * restores the untouched state on that axis.
     * Fix: when `passthroughBlockedByGainOnly == true && !freshRg.active`, launch a rebuild.
     * The rebuild re-runs SELECTING + COMMIT with `rgActive=false`, confirms passthrough, and
     * lands on Arm 0. If the source is NOT passthrough-eligible for structural reasons
     * (`passthroughBlockedByGainOnly == false`), the rebuild is suppressed — RG-off on a
     * float arm that needs resampling/DSP/mono would simply re-land on float (audible gap, no gain).
     *
     * Both directions share ONE debounced rebuild infrastructure ([rgRebuildDebounceJob],
     * cancel-and-relaunch, ~250 ms settle window) and ONE in-debounce re-check evaluating
     * the UNIFIED decision against the freshly re-read snapshot + RG state. A rapid on→off
     * toggle within 250 ms collapses to the last state; a
     * rapid off→on→off also collapses correctly. No stacked rebuilds can queue.
     *
     * On rebuild failure (no active session or null [onSeekRestart]), the suppression is
     * transient and self-healing — the next session stamps truth at construction.
     *
     * Called by [com.voxmachinaaudio.player.service.PlaybackService.requestHereticalGainRefresh]
     * when [outputOwner == Heretical] and a gain-control setter fires.
     *
     * ## Rapid RG on→off within the 250 ms debounce window
     *
     * The ON direction triggers the upgrade (debounce launched). If RG is turned back OFF within
     * 250 ms, that OFF-direction [refreshGain] call evaluates the unified decision: the upgrade
     * is false (rgActive=false), the restore is evaluated against the CURRENT snapshot which is
     * still the original passthrough session (no rebuild happened yet). The restore is false too
     * (`passthroughBlockedByGainOnly` is false on the passthrough session — it is only true
     * when the session IS on float). So the debounce job is cancelled and the OFF direction
     * falls through to the live-gain push on the passthrough session. Correct: no rebuild, no gap.
     */
    public fun refreshGain() {
        // Recompute RG from the @Volatile cache (current track's decoded
        // tags) by invoking computeRg via sessionFactory.computeRgFromCache(). This gives the
        // correct scalar for the live toggle/mode state without reading engine-seeded state.
        val freshRg = sessionFactory.computeRgFromCache()

        // Passthrough predicate — check if the ACTIVE session is in
        // native passthrough. PenitentGranted(null) (EXCLUSIVE tier) OR PenitentNative(null)
        // (SHARED tier) are the canonical markers for Arm 0 (gainStage=null, readFloat=false,
        // bits unmodified). Both must rebuild to the float arm when RG turns on mid-session.
        val liveSnap = lifecycleManager.currentDiagSnapshotOrNull()

        // Delegate to extracted pure function (testable
        // without constructing HereticalPipeline; exhaustively covered by
        // FaithfulGainRebuildDecisionTest). Evaluated on EVERY refreshGain() entry regardless
        // of which collector fired (RG-enable OR RG-mode).
        //
        // Unified rebuild decision. Two directions share ONE debounce job
        // and ONE rebuild invocation:
        //   Passthrough→float upgrade (RG on, lie-fix):
        //     shouldRebuildForRg(liveSnap?.posture, freshRg.active)
        //   Float→passthrough restore (RG off, untouched restoration):
        //     shouldRestorePassthroughOnGainOff(liveSnap?.passthroughBlockedByGainOnly, freshRg.active)
        //
        // A rapid on→off toggle within the 250 ms window: the upgrade fires on the ON direction,
        // OFF direction cancels and re-launches the job, re-check after settle evaluates the restore
        // (blockedByGainOnly=true on the float session, rgActive=false) → restore-rebuild fires.
        // A rapid off→on→off collapses identically: debounce cancels, last state wins.
        val shouldRebuild =
            shouldRebuildForRg(posture = liveSnap?.posture, rgActive = freshRg.active) ||
            shouldRestorePassthroughOnGainOff(
                blockedByGainOnly = liveSnap?.passthroughBlockedByGainOnly == true,
                rgActive = freshRg.active,
            )
        if (shouldRebuild) {
            // DO NOT push gain — no-op on Arm 0, or irrelevant before the rebuild.
            // DO NOT re-emit diagnostics — the upgrade would lie; the restore would be premature before the
            // restored session stamps its own passthrough snapshot.
            // Instead: cancel any prior pending rebuild and launch a debounced rebuild.
            val direction = if (freshRg.active) "passthrough→float" else "float→passthrough"
            Log.d(TAG, "refreshGain: rebuild required — $direction; launching debounced rebuild " +
                "(rgLinear=${freshRg.linear} rgActive=${freshRg.active} " +
                "blockedByGainOnly=${liveSnap?.passthroughBlockedByGainOnly})")
            // Cancellation is cooperative: cancel() only takes effect at the next suspension
            // point, which is delay(250L) below. The current correctness of the cancel-then-
            // relaunch pattern depends on NO state mutation existing before that delay — any
            // code added between launch and delay(250L) would run on a job that has already
            // been cancelled by a subsequent refreshGain(), so keep mutations after the settle.
            rgRebuildDebounceJob?.cancel()
            rgRebuildDebounceJob = scope.launch {
                delay(250L) // settle window — collapse rapid toggles

                // In-debounce re-check: re-evaluate the UNIFIED
                // decision after the settle window. A track-skip, session change, or rapid
                // re-toggle within the 250 ms window may change the state such that neither
                // direction applies any more. Re-read BOTH the snapshot and RG state to
                // determine whether EITHER direction still warrants a rebuild.
                val postDebounceSnap = lifecycleManager.currentDiagSnapshotOrNull()
                val postDebounceRg   = sessionFactory.computeRgFromCache()
                val stillShouldRebuild =
                    shouldRebuildForRg(posture = postDebounceSnap?.posture, rgActive = postDebounceRg.active) ||
                    shouldRestorePassthroughOnGainOff(
                        blockedByGainOnly = postDebounceSnap?.passthroughBlockedByGainOnly == true,
                        rgActive = postDebounceRg.active,
                    )
                if (!stillShouldRebuild) {
                    // Neither direction applies after settling. The current session's own snapshot
                    // already reflects truth: either a new session stamped its own diagnostics, or
                    // the RG state and arm are both already consistent. No rebuild, no emit needed.
                    Log.d(TAG, "refreshGain/debounce: re-check skipped rebuild — neither direction " +
                        "applies after settle (postPosture=${postDebounceSnap?.posture} " +
                        "postBlockedByGainOnly=${postDebounceSnap?.passthroughBlockedByGainOnly} " +
                        "postRgActive=${postDebounceRg.active})")
                    rgRebuildDebounceJob = null
                    return@launch
                }

                val postDirection = if (postDebounceRg.active) "passthrough→float" else "float→passthrough"
                Log.d(TAG, "refreshGain/debounce: re-check confirmed — firing rebuild for $postDirection")
                val installed = lifecycleManager.rebuildForConfigChange()
                if (!installed) {
                    // Rebuild-failure posture: the suppression
                    // must not be permanent. installed=false means rebuildForConfigChange() took
                    // an early-return: either no active session (activeSession==null &&
                    // activeAAudioSession==null), where currentDiagSnapshotOrNull() is null and
                    // there is nothing to copy; or null onSeekRestart (a pre-wired state that
                    // "should not occur in production" per HereticalLifecycleManager's KDoc),
                    // where a session may still exist and keep publishing its own truthful
                    // snapshot — the realized state. In NEITHER case is a false emit produced:
                    // the correct action is to log the divergence; the next session stamps truth.
                    Log.w(TAG, "refreshGain/debounce: rebuild FAILED to install (no active session " +
                        "or null restartFn) — suppression ends; next session stamps truth at " +
                        "construction. Setting-vs-realized divergence is transient and self-healing.")
                }
                rgRebuildDebounceJob = null
            }
            return // suppress the non-rebuild branch entirely on this path
        }

        // Non-rebuild branch: float-arm session, or unity/inactive RG. Keep today's exact
        // behavior — live gain push + diagnostics re-emit. No regression on the common path.
        val state = GainState(
            rgLinear = freshRg.linear, // Only RG remains on the heretical path
        )
        lifecycleManager.refreshGain(state)
        Log.d(TAG, "refreshGain: pushed GainState rg=${state.rgLinear}")

        // Re-emit _diagnostics with RG fields from freshRg (track tags +
        // live enabled/mode state). Explicit no-op when no active session — see KDoc above.
        //
        // Carry the LIVE route from _diagnostics forward (kept current by handleRouteChanged) so
        // this re-emit shows the correct route LABEL, not the session's stale born route. The
        // native⇒wired witness invariant is NOT maintained here — it is derived at READ time
        // (HereticalDiagnosticsSnapshot.witnessesNativeDsd), so applyRouteToSnapshot is now just a
        // route/device setter. A surface can never over-claim regardless of this writer.
        if (lifecycleManager.isWritingUnheardSong) {
            // The pushed gain is the next song's, which is not yet heard: its record takes it, the readout waits.
            lifecycleManager.regainWritingSong(freshRg)
        } else if (liveSnap != null) {
            val rg = withLiveFields(liveSnap).copy(
                replayGainLinear = freshRg.linear,
                replayGainActive = freshRg.active,
                replayGainMode   = freshRg.modeLabel,
                normalizationSource = freshRg.source,
                // The returned level re-read from the SAME call that re-formed the gain (a late measurement moves the want; the credit does not).
                temperedReturnedDb = if (liveSnap.temperedActive) freshRg.returnedDb else 0f,
            )
            val liveRoute = _diagnostics.value?.snapshot?.outputRoute ?: HereticalRoute.Speaker
            val liveDeviceName = _diagnostics.value?.snapshot?.deviceProductName ?: ""
            val updated = applyRouteToSnapshot(rg, liveRoute, liveDeviceName)
            _diagnostics.value = HereticalDiagnostics(updated)
            Log.d(TAG, "refreshGain: re-emitted diagnostics — rgLinear=${updated.replayGainLinear} rgActive=${updated.replayGainActive} route=${updated.outputRoute}")
        } else {
            Log.d(TAG, "refreshGain: no active session — diagnostics re-emit skipped (explicit no-op)")
        }
    }

    /**
     * The clip counts of the session last built (G-CLIP; one ledger per build). Count-only: no level change. Null
     * before any session. The heretical lane has no engine diagnostics publisher, so the pipeline serves the snapshot
     * on demand and the ViewModel projects it.
     */
    public fun clipCounts(): com.voxmachinaaudio.player.common.SessionClipCounts? = sessionFactory.clipLedger.snapshot()

    /** The filter mode that RUNS in the active session's resampler, or null when none (see the lifecycle manager). */
    public fun runningResamplerFilterMode(): ResamplerFilterMode? = lifecycleManager.runningResamplerFilterMode()

    private val _resamplerRefusal =
        kotlinx.coroutines.flow.MutableStateFlow<com.voxmachinaaudio.player.common.ResamplerRefusalRecord?>(null)

    /** The last refusal of a resampler mode for a conversion on this lane (a record; the divergence is derived against it). */
    public val resamplerRefusal: kotlinx.coroutines.flow.StateFlow<com.voxmachinaaudio.player.common.ResamplerRefusalRecord?> =
        _resamplerRefusal

    private fun recordResamplerRefusal(
        mode: ResamplerFilterMode,
        reason: com.voxmachinaaudio.player.heretical.transform.ResamplerRefusalReason,
        sourceRateHz: Int,
        targetRateHz: Int,
    ) {
        _resamplerRefusal.value = com.voxmachinaaudio.player.common.ResamplerRefusalRecord(
            mode.name,
            if (reason == com.voxmachinaaudio.player.heretical.transform.ResamplerRefusalReason.MEMORY_CEILING)
                com.voxmachinaaudio.player.common.ResamplerRefusalKind.MEMORY_CEILING
            else com.voxmachinaaudio.player.common.ResamplerRefusalKind.BUILD_FAILED,
            sourceRateHz, targetRateHz,
        )
    }

    /** True while an accepted filter-mode offer has not yet drained (the running mode is still the old one). */
    public fun resamplerOfferPending(): Boolean = lifecycleManager.resamplerOfferPending()

    /**
     * Hot-swap the active resampler's filter mode without a session rebuild.
     *
     * Delegates to [HereticalLifecycleManager.offerResamplerFilterMode], which writes the
     * offer to [com.voxmachinaaudio.player.heretical.transform.HotSwappableResamplerSource.offerFilterMode]
     * — an [java.util.concurrent.atomic.AtomicReference] drained by the pacing thread at the
     * top of the next [readInterleaved] call. This mirrors the engine's
     * `PlaybackEngine.commitResamplerFilterMode` → `SessionCreationDispatcher.sessionResampler`
     * hot-swap path.
     *
     * No session rebuild is triggered. No-op when no session is active or the active session
     * is in bypass mode (source rate == output rate, no resampler allocated).
     *
     * Called by [com.voxmachinaaudio.player.service.PlaybackService.commitHereticalResamplerFilterMode].
     */
    public fun commitResamplerFilterMode(
        mode: ResamplerFilterMode,
    ): com.voxmachinaaudio.player.heretical.transform.ResamplerRefusalReason? {
        val refusal = lifecycleManager.offerResamplerFilterMode(mode)
        if (refusal != null) {
            val snap = _diagnostics.value?.snapshot
            recordResamplerRefusal(mode, refusal, snap?.sourceSampleRateHz ?: 0, snap?.sampleRateHz ?: 0)
            Log.w(TAG, "commitResamplerFilterMode: mode=$mode REFUSED (${refusal.message}); current mode kept")
        } else {
            Log.d(TAG, "commitResamplerFilterMode: offered mode=$mode to active resampler")
        }
        return refusal
    }

    /**
     * Arm the pause-on-install flag for the next session launched by [play].
     *
     * The service's mini-flip path (`PlaybackService.performHereticalMiniFlip`, reached from the
     * route picker and from the arrival watcher) calls this AFTER
     * [stop] and BEFORE [play] when the pre-stop controller state was
     * [HereticalControllerState.Paused]. The lifecycle manager will
     * start the new session paused (via [HereticalLifecycleManager.pauseNextSession]),
     * preserving the listener's paused state across a route change.
     *
     * Has no effect when [paused] is false (normal playing path).
     */
    public fun armPauseAfterNextPlay(paused: Boolean) {
        lifecycleManager.setPauseNextSession(paused)
        if (paused) Log.d(TAG, "armPauseAfterNextPlay: next session will start paused (FIX C)")
    }

    /**
     * Audio-focus duck — documented no-op on the heretical pipeline.
     *
     * The heretical [android.media.AudioTrack] carries [android.media.AudioAttributes.USAGE_MEDIA];
     * Android's audio focus framework auto-ducks `USAGE_MEDIA` tracks when transient focus is
     * lost (e.g. incoming call, navigation prompt). No manual gain reduction is needed or safe
     * (it would compound with Android's own ducking and produce silent output). The service
     * still calls this so duck gain-state ([GainController.isDucked]) in `handleFocusAction`
     * remains symmetric across both pipelines.
     *
     * Implements [PlaybackController.duck].
     */
    override fun duck() {
        Log.d(TAG, "duck(): no-op on heretical pipeline — Android auto-ducks USAGE_MEDIA AudioTrack")
    }

    /**
     * Audio-focus unduck — documented no-op on the heretical pipeline.
     *
     * Symmetric with [duck]: Android's auto-duck is self-restoring on focus regain.
     * No manual restoration needed. Implements [PlaybackController.unduck].
     */
    override fun unduck() {
        Log.d(TAG, "unduck(): no-op on heretical pipeline — Android auto-duck is self-restoring")
    }

    /**
     * The output sample rate of the currently active heretical session, or null when no session
     * is active.
     *
     * Implements [PlaybackController.currentSessionSampleRateHz].
     *
     * The service's [requestSeekTo] and the VM's [seekToMs] call this to convert
     * milliseconds → frames at the REAL probed rate from [HereticalStreamingSession.sampleRateHz],
     * rather than the static [HereticalSessionFactory.CODEC_FALLBACK_SAMPLE_RATE_HZ] constant.
     * Falls back to the constant only when no session is active (seek is a no-op in that case).
     */
    override val currentSessionSampleRateHz: Int?
        get() = lifecycleManager.currentSessionSampleRateHz()

    /**
     * Current absolute playback head position in frames from the active session.
     *
     * Returns 0L when no session is active. Delegates to
     * [HereticalLifecycleManager.currentPlaybackHeadFrames]. Used by
     * [com.voxmachinaaudio.player.service.PlaybackService.performHereticalMiniFlip] to
     * capture position BEFORE calling [stop] so the restart can resume at the same frame.
     */
    public fun currentPlaybackHeadFrames(): Long = lifecycleManager.currentPlaybackHeadFrames()

    /**
     * Seek to a frame position in the active session.
     *
     * Delegates to [HereticalLifecycleManager.seekTo]. Seek-via-restart is live at
     * [HereticalLifecycleManager.seekTo] — [HereticalStreamingSession.seekTo]
     * is a vestigial stub bypassed by the restart path. The call is accepted here
     * unconditionally so the ViewModel transport path is correct and the engine never sees
     * a seek while HERETICAL is active.
     *
     * @param framePosition Target frame offset from track start, at the output sample rate.
     */
    /**
     * Seek to [framePosition] via stop-and-restart.
     *
     * Suspend propagation from [HereticalLifecycleManager.seekTo] so the old
     * AudioTrack is fully released before the new session opens. Service callers run
     * this inside [serviceScope.launch].
     */
    /**
     * Seek to [framePosition] via stop-and-restart. Implements [PlaybackController.seekTo].
     *
     * Suspend propagation from [HereticalLifecycleManager.seekTo] so the old
     * AudioTrack is fully released before the new session opens. Service callers run
     * this inside [serviceScope.launch].
     */
    override suspend fun seekTo(framePosition: Long) {
        Log.d(TAG, "seekTo: seek-via-restart at frame=$framePosition (V.3.5 live path)")
        lifecycleManager.seekTo(framePosition)
    }

    /**
     * Skip to the next track in the shared [HereticalQueueSource].
     *
     * Implements [PlaybackController.next]. Stops the active session, advances the shared
     * QueueManager, then starts the new current track. Mirrors the skip-next path in
     * [com.voxmachinaaudio.player.service.PlaybackService.requestSkipNext] (heretical arm)
     * so that fork can collapse to `activePipeline.value.next()`.
     */
    override suspend fun next() {
        // Serialize the whole stop→advance→play sequence so a concurrent skip cannot
        // double-advance the cursor between this stop() and this play(). See [skipMutex] KDoc.
        skipMutex.withLock {
            Log.d(TAG, "next()")
            skipOr(queueSource::advance) {
                stop()
                queueSource.advance()
                // Call the parameterized play() explicitly to disambiguate from override suspend fun play().
                play(
                    outputSampleRateHz = HereticalSessionFactory.CODEC_FALLBACK_SAMPLE_RATE_HZ,
                    seekFramePosition = 0L,
                )
            }
        }
    }

    /**
     * Make the listener's queue change [move] and go to what the queue then names: blended in where the playing song can
     * be cut over to it, else by the change, a stop and a start.
     */
    public suspend fun skip(move: () -> Unit) {
        skipMutex.withLock {
            skipOr(move) {
                move()
                stop()
                if (queueSource.currentTrackUri != null) play()
            }
        }
    }

    /** Under [skipMutex]. [asBefore] runs when no blend is taken, with the queue not yet moved. */
    private suspend fun skipOr(move: () -> Unit, asBefore: suspend () -> Unit) {
        when (lifecycleManager.skip(move)) {
            HereticalLifecycleManager.SkipTaken.NOT_TAKEN -> asBefore()
            HereticalLifecycleManager.SkipTaken.BLENDING -> Unit
            HereticalLifecycleManager.SkipTaken.NO_TARGET -> {
                val paused = controller.state.value == HereticalControllerState.Paused
                stop()
                if (queueSource.currentTrackUri != null) {
                    if (paused) armPauseAfterNextPlay(true)
                    play()
                }
            }
        }
    }

    /** True while a skip is being blended in: the queue names a song not yet heard. */
    public val isSkipPending: Boolean get() = lifecycleManager.isSkipPending

    /** Told when a skip stops being pending. */
    public var onSkipSettled: (() -> Unit)?
        get() = lifecycleManager.onSkipSettled
        set(value) { lifecycleManager.onSkipSettled = value }

    /**
     * Skip to the previous track in the shared [HereticalQueueSource].
     *
     * Implements [PlaybackController.previous]. Stops the active session, retreats the queue,
     * then starts the new current track. Passes [cachedSelectedRoute] so the BT route
     * preference is preserved on skip-previous.
     *
     * Suspend propagation so the old AudioTrack is released before the new session opens.
     */
    override suspend fun previous() {
        // Same skip serialization as next() — a previous() interleaving with a
        // next()/previous() would race the queue cursor. See [skipMutex] KDoc.
        skipMutex.withLock {
            Log.d(TAG, "previous()")
            skipOr(queueSource::previous) {
                queueWorker.previous(
                    routeSelection = cachedSelectedRoute,
                    onEvent = { event -> handlePipelineEvent(event) },
                )
            }
        }
    }

    /**
     * Rebuild the session at the current playback position to apply a DSP processor config
     * change (EQ / crossfeed / auditory-comp / convolver / loaded IR).
     *
     * ## When to call
     *
     * Call this when any of the built-once DSP processor configs changes mid-track:
     * EQ bands/enabled, crossfeed enabled/preset/custom voicing, auditory-comp enabled/level, or
     * convolver enabled/IR.
     *
     * **Other rebuild callers:** policy changes inside the heretical owner use this same
     * current-frame rebuild so HERETICAL↔PENITENT takes effect without a route tap or track
     * transition. RG state changes CAN also trigger a rebuild on
     * the passthrough→float upgrade path, but that rebuild is launched internally by
     * [refreshGain] via [scope].launch — NOT through this method's DSP-change caller
     * ([requestHereticalRebuildForDspChange]). Ordinary gain changes on a float-arm session
     * remain live via [HereticalGainStage] and do NOT reach this method.
     *
     * ## Serialization
     *
     * Delegates to [HereticalLifecycleManager.rebuildForConfigChange], which acquires
     * [HereticalLifecycleManager.sessionMutex] for the atomized stop → restart.
     *
     * ## No deadlock with [skipMutex]
     *
     * This method is NOT wrapped in [skipMutex]. [skipMutex] serializes only the
     * COMPOUND skip operations [next] and [previous] (stop → queue-advance → play).
     * A rebuild is a single-pipeline stop+restart with no queue cursor mutation — it
     * acquires only the lifecycle [sessionMutex] (via the lifecycle manager), which is
     * the correct and only serialization point. Wrapping in [skipMutex] would create a
     * potential livelock if a skip races a rebuild: skip holds [skipMutex] while waiting
     * for [sessionMutex]; rebuild holds [sessionMutex] while waiting for [skipMutex].
     * Correct shape: rebuild → [sessionMutex] only.
     */
    public suspend fun rebuildForConfigChange() {
        Log.d(TAG, "rebuildForConfigChange: rebuilding current heretical session at current position")
        // Boolean return intentionally discarded.
        // Public callers have no failure-posture requirement — if there is no active session
        // the rebuild is a correct silent no-op. The RG upgrade path calls
        // lifecycleManager.rebuildForConfigChange() DIRECTLY (inside scope.launch) and
        // consumes the Boolean for its failure-posture logic.
        lifecycleManager.rebuildForConfigChange()
    }

    /**
     * Notify the heretical pipeline of a mid-session BT codec-config change.
     *
     * Called by the service's `BluetoothA2dp.ACTION_CODEC_CONFIG_CHANGED` receiver when
     * `outputOwner == Heretical`:
     * > "BT codec shift updates the card + badge **live**."
     *
     * Implementation (static-target rule: no teardown):
     * 1. Forwards the shift to [HereticalLifecycleManager.notifyCodecShift], which appends
     *    it to the active AudioTrack session's codec-shift history via
     *    [HereticalStreamingSession.appendCodecShift] and returns `true` iff the shift was
     *    recorded. Returns `false` for AAudio / native DSD / no-session paths (no history tracked).
     * 2. Re-reads the enriched snapshot via [HereticalLifecycleManager.currentDiagSnapshotOrNull]
     *    and emits an updated [HereticalDiagnostics] on [_diagnostics] — but ONLY when step 1
     *    returned `true` (i.e. an AudioTrack/BT session actually recorded the shift). Skipping the
     *    re-emit for DSD/AAudio/no-session prevents a false fidelity claim: a native-DSD session
     *    with a non-wired route already present in [_diagnostics] would otherwise be re-published
     *    with [isNativeDsd]=true on a BT route — "NATIVE DSD · BLUETOOTH" (a BT codec-shift
     *    over-claim on the native-DSD path).
     *
     * The UI observes [diagnosticsFlow]; the Pipeline Card / badge update on the next
     * composition after this emission.
     */
    public fun notifyCodecShift(shift: HereticalCodecShift) {
        val shiftRecorded = lifecycleManager.notifyCodecShift(shift)
        if (!shiftRecorded) {
            // No shift was recorded (AAudio / native DSD / no session) — do NOT touch _diagnostics.
            // Emitting here would reconstruct the current snapshot and carry its route forward,
            // which for an isNativeDsd=true session that has routed to BT would produce the false
            // "NATIVE DSD · BLUETOOTH" badge. The lifecycle manager already logged the no-op.
            return
        }
        // AudioTrack / BT path: a shift was recorded — re-emit so the Pipeline Card / badge refresh.
        // Carry forward the CURRENT route from _diagnostics.value so a codec-shift that
        // arrives after a live route change does not clobber the route back to the
        // session-construction-time default (route/codec-shift race).
        // Note: isNativeDsd is structurally false on the AudioTrack path (the DSD arm returns
        // early with false above), so route carry-forward here cannot produce a false native claim.
        val enrichedSnapshot = lifecycleManager.currentDiagSnapshotOrNull()?.let(::withLiveFields)
        if (enrichedSnapshot != null) {
            val currentRoute = (_diagnostics.value as? HereticalDiagnostics)?.snapshot?.outputRoute
            val finalSnapshot = if (currentRoute != null && currentRoute != enrichedSnapshot.outputRoute) {
                enrichedSnapshot.copy(outputRoute = currentRoute)
            } else {
                enrichedSnapshot
            }
            _diagnostics.value = HereticalDiagnostics(finalSnapshot)
            Log.d(TAG, "notifyCodecShift: diagnostics updated — " +
                "from=${shift.fromCodec?.displayName} to=${shift.toCodec?.displayName} " +
                "history size=${finalSnapshot.codecShiftHistory.size} " +
                "outputRoute=${finalSnapshot.outputRoute}")
        } else {
            Log.d(TAG, "notifyCodecShift: no active session — diagnostics not updated " +
                "(shift=from:${shift.fromCodec?.displayName} to:${shift.toCodec?.displayName})")
        }
    }

    /**
     * Service-level event callback, set by [com.voxmachinaaudio.player.service.PlaybackService]
     * after construction.
     *
     * The service wires this to adapt [HereticalPipelineEvent] into
     * real service actions (MediaSession updates, notification refresh, queue advancement for
     * non-natural progressions, audio focus management). The pipeline's internal handlers
     * ([HereticalQueueWorker]) already advance the queue on natural track completion;
     * the service callback handles the cross-cutting concerns that touch Android system APIs.
     *
     * Must be set before [acquireOutput] is called. Nullable so the pipeline can be constructed before the service wires it.
     */
    public var onPipelineEvent: ((HereticalPipelineEvent) -> Unit)? = null

    /** Told, on the pacing thread, when a crossfade starts or stops being heard. Set by the service. */
    var onCrossfadeAudible: (() -> Unit)? = null

    /** True while the play head lies within a crossfade and the session is playing. */
    val isCrossfadeAudible: Boolean get() = lifecycleManager.isCrossfadeAudible

    /** True while the output is being written a song other than the one heard. */
    val isHandOverOpen: Boolean get() = lifecycleManager.isHandOverOpen

    /**
     * Acquire audio output — called by the service after USB release is confirmed
     * (only reachable when owner == None).
     *
     * Begins the AudioTrack write loop by calling [play], which drives
     * [HereticalQueueWorker.startTrack] → [HereticalSessionFactory.create] →
     * [HereticalStreamingSession.start] → [HereticalAudioTrackSink.open] + [AudioTrack.play].
     * The write loop runs on the IO dispatcher inside [HereticalLifecycleManager.launchSession].
     *
     * Only the current track is started here; track-to-track advancement is handled by
     * [HereticalQueueWorker] on [HereticalPipelineEvent.SessionCompleted].
     */
    /**
     * Start playback via the [PlaybackController] interface.
     *
     * Bridges the interface's `suspend fun play()` to the internal `fun play()`
     * (which launches a coroutine internally and does not itself need to suspend). The
     * [PlaybackController] contract says "start or resume playback of the current queue
     * position"; [requestPlay] in the service handles state-dependent dispatch (resume vs.
     * play) BEFORE calling this, so here we always call the parameterless `play()` for a
     * new session. The host's `requestPlay` path handles the Paused → resume branch via
     * `activePipeline.value.resume()`.
     */
    override suspend fun play() {
        play(
            outputSampleRateHz = HereticalSessionFactory.CODEC_FALLBACK_SAMPLE_RATE_HZ,
            seekFramePosition = 0L,
        )
    }

    /**
     * Acquire audio output. Implements [PlaybackController.acquireOutput].
     *
     * Called by the service after USB release is confirmed
     * (only reachable when owner == None).
     *
     * Begins the AudioTrack write loop by calling [play], which drives
     * [HereticalQueueWorker.startTrack] → [HereticalSessionFactory.create] →
     * [HereticalStreamingSession.start] → [HereticalAudioTrackSink.open] + [AudioTrack.play].
     * The write loop runs on the IO dispatcher inside [HereticalLifecycleManager.launchSession].
     *
     * Only the current track is started here; track-to-track advancement is handled by
     * [HereticalQueueWorker] on [HereticalPipelineEvent.SessionCompleted].
     */
    override suspend fun acquireOutput() {
        Log.d(TAG, "acquireOutput: starting heretical playback")
        // Call the parameterized play() explicitly to disambiguate from override suspend fun play().
        play(
            outputSampleRateHz = HereticalSessionFactory.CODEC_FALLBACK_SAMPLE_RATE_HZ,
            seekFramePosition = 0L,
        )
    }

    /**
     * Release audio output — called by the service when flipping back to USB.
     *
     * Suspend so the service's [flipHereticalToUsb] (which wraps this in
     * [withContext(NonCancellable)]) awaits full AudioTrack release before [acquireUsb] is
     * called. This closes the window where the heretical AudioTrack was still writing while
     * USB acquisition started.
     */
    /**
     * Release audio output. Implements [PlaybackController.releaseOutput].
     *
     * Suspend so the service's [flipHereticalToUsb] (which wraps this in
     * [withContext(NonCancellable)]) awaits full AudioTrack release before [acquireUsb] is
     * called. This closes the window where the heretical AudioTrack was still writing while
     * USB acquisition started.
     */
    override suspend fun releaseOutput() {
        Log.d(TAG, "releaseOutput: stopping heretical session")
        stop()
    }

    /**
     * Release all resources. Call when the pipeline is being torn down (service onDestroy).
     *
     * Launches the suspend [stop] on [scope] under [NonCancellable] so the AudioTrack is
     * released even when [scope] is subsequently cancelled. Non-suspend so [onDestroy] can
     * call it directly without `runBlocking` on the main thread (ANR risk).
     */
    public fun release() {
        // Launch teardown under NonCancellable so scope.cancel() in onDestroy does not
        // interrupt the AudioTrack release mid-join. btRouteRepository.release() is non-suspend
        // and runs after the coroutine completes — best-effort from onDestroy.
        scope.launch {
            kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
                stop()
            }
        }
        btRouteRepository.release()
        Log.d(TAG, "release: teardown launched")
    }


    private fun handlePipelineEvent(event: HereticalPipelineEvent) {
        Log.d(TAG, "handlePipelineEvent: $event")
        // Diagnostics update on error/rejection (controller state already transitions in
        // HereticalLifecycleManager on session termination).
        when (event) {
            is HereticalPipelineEvent.SessionError -> {
                Log.e(TAG, "handlePipelineEvent: session error — ${event.message}")
            }
            is HereticalPipelineEvent.SessionRejected -> {
                Log.w(TAG, "handlePipelineEvent: session rejected — ${event.reason}")
            }
            is HereticalPipelineEvent.SessionEmpty -> {
                // Benign empty-queue state, not a rejection.
                Log.d(TAG, "handlePipelineEvent: empty queue — no session started (benign)")
            }
            is HereticalPipelineEvent.SessionCompleted -> {
                Log.d(TAG, "handlePipelineEvent: session completed framesWritten=${event.positionFrames}")
            }
            is HereticalPipelineEvent.SessionCancelled -> {
                Log.d(TAG, "handlePipelineEvent: session cancelled at frame=${event.positionFrames}")
            }
        }
        // Forward to the service-level callback for Android system API actions.
        try {
            onPipelineEvent?.invoke(event)
        } catch (t: Throwable) {
            Log.e(TAG, "handlePipelineEvent: onPipelineEvent callback threw — suppressed", t)
        }
    }

    /**
     * The one place the live fields survive a rebuild from the session's BORN snapshot: the Filter row
     * (a live swap), the returned level and the gain fields (a refresh) are read from the current
     * [_diagnostics] value, so a route change, a codec shift, a posture change or a gain refresh never
     * reverts what the card already shows. No current value (no session installed yet) leaves [born] as is.
     */
    private fun withLiveFields(born: HereticalDiagnosticsSnapshot): HereticalDiagnosticsSnapshot {
        val live = _diagnostics.value?.snapshot ?: return born
        return born.copy(
            resamplerFilterMode = live.resamplerFilterMode,
            temperedReturnedDb = live.temperedReturnedDb,
            replayGainLinear = live.replayGainLinear,
            replayGainActive = live.replayGainActive,
            replayGainMode = live.replayGainMode,
            normalizationSource = live.normalizationSource,
            sessionStartTs = live.sessionStartTs, // The birth stamp rides every re-emit unchanged
        )
    }

    /** The next song of a running session is heard: publish it, keeping the posture, filter and route that are live. */
    private fun handleSongHeard(snapshot: HereticalDiagnosticsSnapshot) {
        val live = _diagnostics.value?.snapshot
        val heard = snapshot.copy(
            posture = live?.posture ?: snapshot.posture,
            // The live name is the mode being heard; the running one can still be ahead of the output.
            resamplerFilterMode = snapshot.resamplerFilterMode?.let {
                live?.resamplerFilterMode ?: lifecycleManager.runningResamplerFilterMode() ?: it
            },
        )
        _diagnostics.value = HereticalDiagnostics(
            if (live == null) heard
            else applyRouteToSnapshot(heard, live.outputRoute, live.deviceProductName),
        )
    }

    /**
     * Live route witnessing — called from [HereticalSessionFactory]'s [onRouteChanged]
     * callback when the AudioTrack's routed device is first known or changes mid-session.
     *
     * Re-emits [HereticalDiagnostics] with the current session's snapshot updated to carry
     * the new [HereticalRoute] in [HereticalDiagnosticsSnapshot.outputRoute] AND the device's
     * product name in [HereticalDiagnosticsSnapshot.deviceProductName].
     *
     * [deviceName] is the raw [android.media.AudioDeviceInfo.productName] toString(), or null
     * when the device is null. Null is coerced to blank so the card's
     * `ifBlank { "System default" }` guard stays load-bearing.
     *
     * Thread-safe: [_diagnostics] is a [kotlinx.coroutines.flow.MutableStateFlow] — writes
     * are atomic regardless of calling thread.
     */
    private fun handleRouteChanged(route: HereticalRoute, deviceName: String?) {
        val name = deviceName.orEmpty() // null → blank → card's ifBlank fires → "System default"
        val currentSnap = lifecycleManager.currentDiagSnapshotOrNull()?.let(::withLiveFields)
        if (currentSnap != null) {
            val updated = applyRouteToSnapshot(currentSnap, route, name)
            _diagnostics.value = HereticalDiagnostics(updated)
            Log.d(TAG, "handleRouteChanged: diagnostics updated — route=$route deviceName=$name isNativeDsd=${updated.isNativeDsd}")
        } else {
            // No active session (e.g. callback fired after session stop) — update the
            // last emitted diagnostics if available, otherwise no-op.
            val existing = _diagnostics.value
            if (existing != null) {
                _diagnostics.value = HereticalDiagnostics(
                    applyRouteToSnapshot(existing.snapshot, route, name)
                )
                Log.d(TAG, "handleRouteChanged: updated last emitted snapshot with route=$route deviceName=$name (no active session)")
            }
        }
    }

    /**
     * Live posture propagation — called by [HereticalLifecycleManager] via the
     * [onPostureChanged] callback when the active session's [HereticalPosture] changes.
     *
     * Mirrors [handleRouteChanged] — updates the diagnostics snapshot in [_diagnostics] with
     * the new posture so the Pipeline Card and badges reflect PENITENT state changes
     * (GRANTED / DENIED / RECONNECTING) live, without waiting for the snapshot-poll tick.
     *
     * Thread-safe: [_diagnostics] is a [kotlinx.coroutines.flow.MutableStateFlow] — writes
     * are atomic regardless of calling thread.
     */
    private fun handlePostureChanged(posture: HereticalPosture) {
        val currentSnap = lifecycleManager.currentDiagSnapshotOrNull()
        if (currentSnap != null) {
            // Carry the LIVE route from _diagnostics forward (kept current by handleRouteChanged)
            // so the re-emit shows the correct route LABEL, not the session's stale born route.
            // Native honesty is derived at READ time (witnessesNativeDsd); this is a route setter.
            val withPosture = withLiveFields(currentSnap).copy(posture = posture)
            val liveRoute = _diagnostics.value?.snapshot?.outputRoute ?: HereticalRoute.Speaker
            val liveDeviceName = _diagnostics.value?.snapshot?.deviceProductName ?: ""
            val updated = applyRouteToSnapshot(withPosture, liveRoute, liveDeviceName)
            _diagnostics.value = HereticalDiagnostics(updated)
            Log.d(TAG, "handlePostureChanged: diagnostics updated — posture=$posture route=${updated.outputRoute}")
        } else {
            val existing = _diagnostics.value
            if (existing != null) {
                // No active session — re-emit the existing (already route-correct) snapshot with
                // the new posture. Applying the snapshot's own route is a no-op; native honesty
                // is derived at read time (witnessesNativeDsd) regardless.
                val withPosture = existing.snapshot.copy(posture = posture)
                _diagnostics.value = HereticalDiagnostics(
                    applyRouteToSnapshot(withPosture, existing.snapshot.outputRoute, existing.snapshot.deviceProductName)
                )
                Log.d(TAG, "handlePostureChanged: updated last emitted snapshot with posture=$posture (no active session)")
            }
        }
    }

    private fun emptyDiagnosticsSnapshot(): HereticalDiagnosticsSnapshot =
        HereticalDiagnosticsSnapshot(
            codec = null,
            sampleRateHz = HereticalSessionFactory.CODEC_FALLBACK_SAMPLE_RATE_HZ,
            bitsPerSample = HereticalSessionFactory.CODEC_FALLBACK_BITS_PER_SAMPLE,
            isCodecWitnessed = false,
            deviceProductName = "",
            profile = null,
            outputRoute = HereticalRoute.Speaker,
        )
}

/**
 * Pure rebuild-decision predicate, extracted as a
 * package-level function for JVM-testability without requiring a live [HereticalPipeline]
 * instance.
 *
 * Returns `true` iff the active session is a PENITENT native-passthrough session — EITHER
 * tier — AND ReplayGain is active (`rgActive == true`):
 * - [HereticalPosture.PenitentGranted] with `transformation == null` (EXCLUSIVE-tier Arm 0), OR
 * - [HereticalPosture.PenitentNative] with `transformation == null` (SHARED-tier native
 *   passthrough; rate-honored, no transform — also Arm 0, gainStage unwired at construction).
 *
 * In that case [HereticalPipeline.refreshGain] must NOT push the null no-op gain, and must
 * NOT re-emit diagnostics with `replayGainActive=true`; instead it must launch a debounced
 * session rebuild to land on the float arm where gainStage is wired. (Without the
 * PenitentNative arm, a SHARED-native passthrough would silently drop the gain when RG is
 * enabled mid-session.)
 *
 * All other [HereticalPosture] variants (null, [HereticalPosture.Resigned],
 * [HereticalPosture.Selecting], [HereticalPosture.Reconnecting], [HereticalPosture.Closed],
 * [HereticalPosture.PenitentDenied], or either [HereticalPosture.PenitentGranted] /
 * [HereticalPosture.PenitentNative] with non-null transformation) return `false`, as does
 * any case where `rgActive == false`.
 *
 * Covered by `FaithfulGainRebuildDecisionTest` (PenitentGranted/Resigned/etc. variants ×
 * rgActive true/false × null snapshot).
 * Package-level to allow direct call from test without a live pipeline instance.
 */
internal fun shouldRebuildForRg(posture: HereticalPosture?, rgActive: Boolean): Boolean {
    if (!rgActive) return false
    // Both PENITENT passthrough tiers are canonical Arm-0 markers when transformation==null:
    //   PenitentGranted(null) — EXCLUSIVE-tier integer passthrough
    //   PenitentNative(null)  — SHARED-tier native passthrough (rate-honored, no transform)
    // Neither wires a gainStage at construction, so RG-on must rebuild to the float arm.
    return when (posture) {
        is HereticalPosture.PenitentGranted -> posture.transformation == null
        is HereticalPosture.PenitentNative -> posture.transformation == null
        else -> false
    }
}

/**
 * Pure restore-decision predicate, extracted as a package-level
 * function for JVM-testability without requiring a live [HereticalPipeline] instance.
 *
 * Returns `true` iff the active session is on the float arm SOLELY because RG/gain blocked
 * passthrough at COMMIT time (`blockedByGainOnly == true`) AND RG is now inactive
 * (`rgActive == false`). In that case [HereticalPipeline.refreshGain] should launch a
 * debounced restore-rebuild so the session returns to the integer-passthrough arm and the
 * passthrough badge is reinstated (no resample/repack/DSP — conform disclosed separately).
 *
 * This is a fidelity RESTORATION, not a lie-fix — a float-arm session with RG inactive is
 * already truthful; the rebuild restores the untouched state on that axis when the listener turns RG off.
 *
 * Returns `false` in all other cases:
 * - `blockedByGainOnly == false`: the float arm is required for structural reasons independent
 *   of RG (resampling, DSP, mono, codec ineligible, depth/format mismatch). Disabling RG does
 *   NOT restore passthrough; a rebuild would simply re-land on the float arm (audible gap for
 *   no fidelity gain).
 * - `rgActive == true`: RG is still active; no restore applicable.
 *
 * Package-level to allow direct call from test without a live pipeline instance.
 * Exhaustively covered by `FaithfulGainRebuildDecisionTest` restore cases.
 */
internal fun shouldRestorePassthroughOnGainOff(
    blockedByGainOnly: Boolean,
    rgActive: Boolean,
): Boolean = blockedByGainOnly && !rgActive

/**
 * Pure snapshot transform applied by [HereticalPipeline.handleRouteChanged] on every
 * live route update.
 *
 * Updates [HereticalDiagnosticsSnapshot.outputRoute] and [HereticalDiagnosticsSnapshot.deviceProductName]
 * to the new live values. Nothing more.
 *
 * ## The native⇒wired invariant now lives at READ time (not here)
 *
 * A native-DSD session is only an HONEST claim on a WiredHeadset route. That invariant is
 * enforced in ONE place — the read-time derivation [HereticalDiagnosticsSnapshot.witnessesNativeDsd]
 * (`isNativeDsd && outputRoute is Wired`), which every badge surface reads. So this function does
 * NOT touch [HereticalDiagnosticsSnapshot.isNativeDsd]: that field is the IMMUTABLE
 * construction-time fact "this session was built as native DSD," set once by
 * [com.voxmachinaaudio.player.heretical.session.HereticalSessionFactory] and never mutated.
 * The route may freely change; the badge derives honesty at read time. No writer needs to remember
 * to "clear" anything — which is the whole point of moving the guard off the write path.
 *
 * Package-level to allow direct call from tests without a live pipeline instance.
 */
internal fun applyRouteToSnapshot(
    snap: HereticalDiagnosticsSnapshot,
    route: HereticalRoute,
    deviceProductName: String,
): HereticalDiagnosticsSnapshot = snap.copy(
    outputRoute = route,
    deviceProductName = deviceProductName,
)
