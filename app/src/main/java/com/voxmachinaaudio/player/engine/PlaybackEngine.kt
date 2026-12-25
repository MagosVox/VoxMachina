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

package com.voxmachinaaudio.player.engine

import android.content.BroadcastReceiver
import android.content.Context
import android.content.IntentFilter
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbManager
import android.util.Log
import com.voxmachinaaudio.player.audio.DescriptorProfile
import com.voxmachinaaudio.player.audio.ReplayGainMode
import com.voxmachinaaudio.player.audio.ReplayGainScalar
import com.voxmachinaaudio.player.audio.transform.wideStereoConformApplies
import com.voxmachinaaudio.player.audio.ScannerResult
import com.voxmachinaaudio.player.audio.StreamSpec
import com.voxmachinaaudio.player.audio.device.dsdOverrideEditActs
import com.voxmachinaaudio.player.audio.diagnostics.ReplayGainTags
import com.voxmachinaaudio.player.audio.dsd.DsdRate
import com.voxmachinaaudio.player.audio.tempered.TemperedConstants
import com.voxmachinaaudio.player.common.FidelityPolicy
import com.voxmachinaaudio.player.common.MediaSyncState
import com.voxmachinaaudio.player.common.refusesSoftwareVolume
import com.voxmachinaaudio.player.engine.regime.RateSwitchMode
import com.voxmachinaaudio.player.engine.regime.RegimeClassifier
import com.voxmachinaaudio.player.engine.regime.RegimeSelection
import com.voxmachinaaudio.player.audio.diagnostics.DeviceDiagnostics
import com.voxmachinaaudio.player.audio.diagnostics.EngineDiagnosticsPublisher
import com.voxmachinaaudio.player.audio.diagnostics.PlaybackDiagnostics
import com.voxmachinaaudio.player.engine.coordinator.CoordinatorCommand
import com.voxmachinaaudio.player.engine.coordinator.CoordinatorEvent
import com.voxmachinaaudio.player.engine.coordinator.CoordinatorSnapshot
import com.voxmachinaaudio.player.engine.coordinator.PlaybackCoordinator
import com.voxmachinaaudio.player.engine.queue.QueueEvent
import com.voxmachinaaudio.player.engine.queue.QueueEventBridge
import com.voxmachinaaudio.player.engine.queue.TrackTransitionEvent
import com.voxmachinaaudio.player.engine.session.PassageConfig
import com.voxmachinaaudio.player.engine.session.StreamingSession
import com.voxmachinaaudio.player.engine.workflow.AndroidPlaybackSourceResolver
import com.voxmachinaaudio.player.engine.workflow.OneFilePlaybackOrchestrator
import com.voxmachinaaudio.player.engine.workflow.OneFilePlaybackRequest
import com.voxmachinaaudio.player.engine.workflow.OneFilePlaybackSnapshot
import com.voxmachinaaudio.player.engine.workflow.PipelineOutcome
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import com.voxmachinaaudio.player.audio.scrobble.ScrobbleEventListener
import com.voxmachinaaudio.player.audio.scrobble.ScrobbleMetadata
import com.voxmachinaaudio.player.engine.gain.GainController
import com.voxmachinaaudio.player.engine.usb.UsbConnectionManager
import com.voxmachinaaudio.player.engine.session.SessionCreationDispatcher
import com.voxmachinaaudio.player.engine.session.SessionLifecycleManager

/** Core playback engine — owns coordinator, session, queue, and USB state.
 *  Single source of playback truth. Law F1, Charter §I.6. */
class PlaybackEngine(
    private val appContext: Context,
    private val scope: CoroutineScope,
) {

    companion object {
        private const val TAG = "PlaybackEngine"
        internal const val MAX_CONSECUTIVE_REJECTIONS = 3
    }
    private val coordinator = PlaybackCoordinator(onErrorsChanged = ::publishSnapshot)

    private val _coordinatorSnapshot = MutableStateFlow(coordinator.snapshot())
    val coordinatorSnapshot: StateFlow<CoordinatorSnapshot> = _coordinatorSnapshot.asStateFlow()
    private val outputPathController = com.voxmachinaaudio.player.engine.output.OutputPathController()
    private val gainController = GainController(
        dvcEnabled = { structuralDvcEnabled },
        onGainChanged = { left, right ->
            (activeSession as? com.voxmachinaaudio.player.engine.session.PacedStreamingSession)
                ?.setNativeGain(left, right)
        },
        // The ONLY constructor site that opts into the split channel — the lever pair above
        // excludes normalization, which travels here (LIVE / STAGE_AT_BOUNDARY / UPDATE_PENDING,
        // decided by the controller) to the native transport. The heretical lane builds its own
        // gain stage per track (HereticalSessionFactory) and never consumes this controller's pair.
        onNormalizationChanged = { pair, write ->
            (activeSession as? com.voxmachinaaudio.player.engine.session.PacedStreamingSession)
                ?.setNativeNormalization(pair, write)
        },
        // The controller's pending window is derived from the bridge's OWN transition ledger —
        // one count, every reset site of it (cancelSpeculation, clearPendingTransitions,
        // resetSessionScopedFields) closes the window with it. A lambda: queueEventBridge is
        // initialised later in this class and is only ever read after construction completes.
        pendingBoundaries = { queueEventBridge.pendingTransitionCount.get() },
        // The skip fade's gain route, derived from the live session (false off Wide).
        skipFadeActive = {
            (activeSession as? com.voxmachinaaudio.player.engine.session.PacedStreamingSession)?.skipFadeActive == true
        },
        // A crossfade's normalization edge is still ahead of the wire (the session's published pair).
        edgePending = {
            (activeSession as? com.voxmachinaaudio.player.engine.session.PacedStreamingSession)?.passageEdges?.published?.pending == true
        },
        // The HARDWARE hold, the pending front entry's outgoing snapshot (null when none is held; a toggle leaves the hold in place).
        // Only a RUNNING session answers: a dead session's published pair may still read pending (an exception exit or a natural end
        // disposes nothing), and a new session's cold-start dispatch can run before the adoption replaces it.
        heldHardwareState = {
            (activeSession as? com.voxmachinaaudio.player.engine.session.PacedStreamingSession)
                ?.takeIf { it.state.value.let { s -> s == com.voxmachinaaudio.player.engine.session.SessionState.STREAMING || s == com.voxmachinaaudio.player.engine.session.SessionState.PAUSED } }
                ?.passageEdges?.heldSnapshot()
        },
        // The DAC half of the hold needs a DAC that takes the write (the dispatch's own condition).
        hvcUsable = { hvcPresent },
        // The audio-focus duck's linear scale, beside the lever pair, to the native bound.
        onDuckScaleChanged = { scale ->
            (activeSession as? com.voxmachinaaudio.player.engine.session.PacedStreamingSession)?.setNativeDuckScale(scale)
        },
    )
    // @Volatile — written on Main/IO (executeQueueStartTrack
    // via setOrchestrator), read on IO (SLM trialJob success preamble via
    // getOrchestrator). Torn read without @Volatile causes SIGSEGV on rapid
    // track skip in release builds.
    @Volatile private var orchestrator: OneFilePlaybackOrchestrator? = null

    private val _workflowSnapshot = MutableStateFlow<OneFilePlaybackSnapshot?>(null)
    val workflowSnapshot: StateFlow<OneFilePlaybackSnapshot?> = _workflowSnapshot.asStateFlow()
    private val diagnosticsPublisher = EngineDiagnosticsPublisher()
    val playbackDiagnostics: StateFlow<PlaybackDiagnostics> = diagnosticsPublisher.diagnostics
    val trackTransitions: SharedFlow<TrackTransitionEvent> = diagnosticsPublisher.trackTransitions
    internal val dspChainManager = com.voxmachinaaudio.player.engine.dsp.DspChainManager(
        scope = CoroutineScope(scope.coroutineContext + SupervisorJob(
            scope.coroutineContext[Job]) + Dispatchers.IO),
        onDspStateChanged = ::handleDspStateChanged,
        onStructuralConfigStale = ::forceStructuralConfigStale,
        currentSession = {
            activeSession as? com.voxmachinaaudio.player.engine.session.PacedStreamingSession
        },
        currentFidelityPolicy = { currentFidelityPolicy() },
        currentChannelCount = {
            (activeSessionSpec ?: currentSpec)?.channelCount ?: 2
        },
        diagnosticsPublisher = diagnosticsPublisher,
    )
    internal val sessionCreationDispatcher: SessionCreationDispatcher by lazy {
        SessionCreationDispatcher(
            appContext = appContext,
            scope = CoroutineScope(scope.coroutineContext + SupervisorJob(
                scope.coroutineContext[Job]) + Dispatchers.IO),
            usbConnectionManager = usbConnectionManager,
            dspChainManager = dspChainManager,
            gainController = gainController,
            fidelityPolicyLive = { activeFidelityPolicy },
            // Carries the EFFECTIVE value (GainController.digitalVolumeEffective): the stored flag
            // masked by the posture of the policy being assembled. The parameter keeps its historical name.
            digitalVolumeEnabledLive = { digitalVolumeEffectiveForAssembly },
            replayGainEnabledLive = { replayGainEnabledLive },
            dsdTransportOverrideLive = { dsdTransportOverrideLive },
            resamplerFilterModeLive = { resamplerFilterModeLive },
            wideOutputTargetLive = { currentWideOutputTarget() },
            whetstoneRawTruncationLive = { whetstoneRawTruncationLive },
            activeDsdStreamInfo = { activeDsdStreamInfo },
            activeTrackUriString = { activeTrackUriString },
            activeTrackServerId = { activeTrackServerId },
            activeTrackMimeType = { activeTrackMimeType },
            activeTrackServerDeclaredTranscode = { activeTrackServerDeclaredTranscode },
            queueSessionGeneration = { queueEventBridge.queueSessionGeneration.get() },
            pendingDsdByteSource = { pendingDsdByteSource },
            consumePendingDsdByteSource = {
                val v = pendingDsdByteSource
                pendingDsdByteSource = null
                v
            },
            pendingDvSnapshot = { pendingDvSnapshot },
            consumePendingDvSnapshot = {
                val v = pendingDvSnapshot
                pendingDvSnapshot = null
                v
            },
            queueMode = { queueEventBridge.queueMode },
            prewarmSourceMetadata = { queueEventBridge.prewarmSourceMetadata },
            prewarmIntegerDecoderPath = { queueEventBridge.prewarmIntegerDecoderPath },
            prewarmTargetFrames = { queueEventBridge.prewarmTargetFrames },
            prewarmFileDurationMs = { queueEventBridge.prewarmFileDurationMs },
            orchestrator = { orchestrator },
            currentScannerResult = { usbConnectionManager.currentScannerResult },
            provisionalRejectedRates = { usbConnectionManager.provisionalRejectedRates },
            currentScanLog = { usbConnectionManager.currentScanLog },
            activeClassificationInput = { activeClassificationInput },
            classificationInputLock = classificationInputLock,
            trialJob = { sessionLifecycleManager.trialJob },
            // The SLM's start-ownership claim, read
            // once by the installer's section 5 to choose its arm.
            sessionStartOwner = { sessionLifecycleManager.sessionStartOwner() },
            postSetCurDelayOverrideMs = { postSetCurDelayOverrideMs },
            reservoirSizeMb = { reservoirSizeMb },
            postSetInterfaceDelayOverrideMs = { postSetInterfaceDelayOverrideMs },
            setInterfaceRetryCountOverride = { setInterfaceRetryCountOverride },
            forceIfaceResetOverride = { forceIfaceResetOverride },
            getActiveSessionSpec = { activeSessionSpec },
            setActiveSessionSpec = { activeSessionSpec = it },
            getLastKnownOutputRateHz = { lastKnownOutputRateHz },
            setLastKnownOutputRateHz = { lastKnownOutputRateHz = it },
            claimPrewarmPayload = { queueEventBridge.claimPrewarmPayload() },
            getActiveSessionPipeline = { sessionLifecycleManager.activeSessionPipeline },
            setActiveSessionPipeline = { sessionLifecycleManager.activeSessionPipeline = it },
            getActiveDsdPcmPipeline = { sessionLifecycleManager.activeDsdPcmPipeline },
            setActiveDsdPipeline = { sessionLifecycleManager.activeDsdPipeline = it },
            setActiveSwappableSource = { sessionLifecycleManager.activeSwappableSource = it },
            setActiveSwappableByteSource = { sessionLifecycleManager.activeSwappableByteSource = it },
            setActiveSwappableDsdByteSource = { sessionLifecycleManager.activeSwappableDsdByteSource = it },
            setActiveByteSessionPipeline = { sessionLifecycleManager.activeByteSessionPipeline = it },
            setPendingDsdPcmPipeline = { sessionLifecycleManager.pendingDsdPcmPipeline = it },
            setQueueIntegerBypassActive = { queueEventBridge.queueCoordinator.integerBypassActive = it },
            setActiveRenderMetadata = { sessionLifecycleManager.activeRenderMetadata = it },
            setActiveClassificationInput = ::setActiveClassificationInput,
            setActiveTransportRegime = { sessionLifecycleManager.activeTransportRegime = it },
            setActiveResamplerConfig = { sessionLifecycleManager.activeResamplerConfig = it },
            setActiveSession = ::publishOrClearActiveSession,
            setTrackOffsetFrames = { trackOffsetFrames = it },
            setCurrentTrackDurationFrames = { currentTrackDurationFrames = it },
            clearPendingTransitions = {
                queueEventBridge.clearTransitionsForSessionAdoption()
            },
            // Delegate to the SAME single-owner ladder QueueEventBridge's own ladder sites feed —
            // one owner, no parallel accumulator either class can desync.
            recordRejection = { reason -> queueEventBridge.rejectionLadder.recordRejection(reason) },
            recordClassifyRejection = { reason ->
                queueEventBridge.rejectionLadder.recordRejection(null, reason, creedIsLive())
            },
            resetRejectionLadder = { queueEventBridge.rejectionLadder.reset() },
            onBoundaryReached = ::handleBoundaryEvent,
            diagnosticsPublisher = diagnosticsPublisher,
            buildDeviceDiagnostics = ::buildDeviceDiagnostics,
            dispatchCoordinatorEvent = ::dispatchEvent,
            isLaunchAborted = { coordinator.isLaunchAborted(it) },
            dispatchQueueEvent = ::dispatchQueueEvent,
            addCoordinatorError = { coordinator.addError(it) },
            addCoordinatorEngineError = { coordinator.addError(it) },
            currentRegimeSelection = { usbConnectionManager.currentRegimeSelection },
            setCurrentRegimeSelection = { usbConnectionManager.currentRegimeSelection = it },
            clearStructuralConfigStale = ::clearStructuralConfigStale,
            forceStructuralConfigStale = ::forceStructuralConfigStale,
            getSessionOverrideSpec = { sessionOverrideSpec },
            setSessionOverrideSpec = { sessionOverrideSpec = it },
            computeLinearGain = ::computeLinearGain,
            trackOffsetFrames = { trackOffsetFrames },
            setSessionDsdTransportOverride = { sessionDsdTransportOverride = it },
            // The EFFECTIVE rate for a source of the given rate (stored, capped by the Engine-held
            // step-down cap, lifted to the lowest admissible rate for that source): the dispatcher's
            // classify call sites, its session capture and its latch-clear predicate all read the one
            // derivation.
            modulatedTargetDsdRateEffective = { sourceRateHz -> modulatedTargetDsdRateEffective(sourceRateHz) },
            setSessionModulatedTargetDsdRate = { rate, sourceRateHz ->
                sessionModulatedTargetDsdRate = rate
                sessionModulatedSourceRateHz = sourceRateHz
            },
            modulatedAdmissionStepDown = ::stepDownModulatorAtAdmission,
        getScrobbleListener = { scrobbleListener },
        // isOpus=false: primary guard is tags==null (C++ NaN gate for Opus sets all four fields
        // to NaN → fromNativeFloats returns null → seedReplayGain sees null tags → returns 1.0f).
        // The isOpus belt-and-suspenders is permanently inert in production for both FLAC and
        // FFmpeg paths; SourceMetadata does not carry a codec-class discriminant at this seam.
        onSessionMetaReady = { meta -> seedReplayGain(meta?.replayGain, isOpus = false) },
        // Additive alongside onSessionMetaReady (see SessionCreationDispatcher's
        // onSessionSongIdReady KDoc for the "why a separate lambda" rationale).
        onSessionSongIdReady = ::prefetchAndSeedLoudnessGain,
        onTemperedColdStart = { songId, fixedDsdRegime, sessionRateHz, assemblyPolicy -> temperedPublisher.coldStart(songId, fixedDsdRegime, sessionRateHz, assemblyPolicy) },
        temperedAtReset = {
            // A throw in the credit return must never abort the reset (resetTemperedStage, resetResamplerForSeek): logged, not propagated.
            temperedPublisher.atReset().also {
                runCatching { returnTemperedCreditAtReset(it) }.onFailure { Log.w(TAG, "temperedAtReset: the credit return threw - the reset continues", it) }
            }
        },
        // Contained like temperedAtReset: a throw here must never abort the withdrawal that called it.
        onTemperedStageUnavailable = {
            runCatching { returnTemperedCreditAtReset(temperedPublisher.stageUnavailable()) }
                .onFailure { Log.w(TAG, "onTemperedStageUnavailable: the credit return threw - the withdrawal continues", it) }
        },
        temperedLaunchNeedsRead = { songId, policy -> temperedPublisher.launchNeedsRead(songId, policy) },
        temperedResolvableHeld = { songId, policy, notch -> temperedPublisher.resolvableHeld(songId, policy, notch = notch) == true },
        temperedSliderLive = { temperedSlider },
        setSessionTemperedRegimeNotch = { sessionTemperedRegimeNotch = it },
        temperedReadForLaunch = { songId, then -> temperedPublisher.readForLaunch(songId, then) },
        // Runs on the pacing thread once the sink is open and the transport settled.
        onSessionTransportSettled = { queueEventBridge.publishPassageConfig("start") },
        // The one HARDWARE resync a queued crossfade owes at its edge (and at a seek's disposal). Under DIGITAL nothing fires.
        onPassageEdgeHardwareStep = {
            if (gainController.normalizationOnDac()) onHardwareRgBoundary?.invoke()
        },
        // Wired here so SessionCreationDispatcher.onT14ResamplerCommitted can trigger
        // the full recompute without depending on ClassificationTruthManager directly.
        recomputeLiveFidelity = { recomputeLiveFidelity() },
        // Reads the QueueEventBridge's bridge-stored libraryResolution sidecar. The bridge
        // overwrites this field at every StartTrack post-generation-validation, so the value
        // tracks the active track's intent including null. setStaticTier stores verbatim.
        activeLibraryResolution = { queueEventBridge.activeStartTrackLibraryResolution },
        // The song id of the same StartTrack request, stamped by the bridge at the same site on the same terms; the
        // dispatcher's launchSongId() reads it when no orchestrator exists (a cold native/DoP DSD start).
        activeStartTrackSongId = { queueEventBridge.activeStartTrackSongId },
        // The mode the session resampler APPLIED is the mode that runs: the Pipeline Card's feed names it.
        onResamplerRefusal = { _resamplerRefusal.value = it },
        onRunningFilterModeChanged = { mode ->
            mutateDynamicTruth { it.copy(ironFurnace = it.ironFurnace.copy(filterMode = mode)) }
        },
        // Threshold enforcement lives entirely inside RejectionLadder, constructed once at
        // QueueEventBridge with MAX_CONSECUTIVE_REJECTIONS, and shared here via
        // [recordRejection]/[resetRejectionLadder].
        )
    }
    internal val sessionLifecycleManager = SessionLifecycleManager(
        scope = CoroutineScope(scope.coroutineContext + SupervisorJob(
            scope.coroutineContext[Job]) + Dispatchers.IO),
        diagnosticsPublisher = diagnosticsPublisher,
        onSessionActiveChangedCallback = { onSessionActiveChanged },
        onSessionEndedCallback = { onSessionEnded },
        getScrobbleListener = { scrobbleListener },
        getActiveScrobbleMetadata = { activeScrobbleMetadata },
        getScrobbleEndedViaTransition = { scrobbleEndedViaTransition },
        setScrobbleEndedViaTransition = { scrobbleEndedViaTransition = it },
        emitSessionCompleted = { _sessionCompleted.tryEmit(it) },
        dispatchCoordinatorEvent = ::dispatchEvent,
        updateCoordinatorSessionSnapshot = { coordinator.updateSessionSnapshot(it) },
        publishCoordinatorSnapshot = {
            _coordinatorSnapshot.value = coordinator.snapshot()
        },
        addCoordinatorError = { coordinator.addError(it) },
        dispatchQueueEvent = ::dispatchQueueEvent,
        getQueueMode = { queueEventBridge.queueMode },
        getQueueSessionGeneration = { queueEventBridge.queueSessionGeneration.get() },
        getCurrentGeneration = { queueEventBridge.queueCoordinator.currentGeneration.get() },
        getQueueSnapshot = { queueEventBridge.queueManager.snapshot() },
        getAudibleQueueIndex = { queueEventBridge.audibleQueueIndex() },
        getFileMode = { fileMode },
        setFileMode = { fileMode = it },
        getOrchestrator = { orchestrator },
        publishWorkflowSnapshot = ::publishWorkflowSnapshot,
        getRecoveryBookmark = { recoveryBookmark },
        setRecoveryBookmark = { recoveryBookmark = it },
        getPendingRecoverySeekMs = { pendingRecoverySeekMs },
        setPendingRecoverySeekMs = { pendingRecoverySeekMs = it },
        getPendingStartSeekFrame = { pendingStartSeekFrame },
        setPendingStartSeekFrame = { pendingStartSeekFrame = it },
        getPendingStartSeekPositionMs = { pendingStartSeekPositionMs },
        setPendingStartSeekPositionMs = { pendingStartSeekPositionMs = it },
        getPendingStartPaused = { pendingStartPaused },
        setPendingStartPaused = { pendingStartPaused = it },
        seekTo = ::seekTo,
        getCurrentSampleRateHz = { currentSampleRateHz },
        getLastKnownOutputRateHz = { lastKnownOutputRateHz },
        getCurrentSpec = { usbConnectionManager.currentSpec },
        getCurrentScannerResult = { usbConnectionManager.currentScannerResult },
        getProvisionalSetCurAttempted = { usbConnectionManager.currentProvisionalSetCurAttempted },
        getProvisionalSetCurAccepted = { usbConnectionManager.currentProvisionalSetCurAccepted },
        getProvisionalRequestedRateHz = { usbConnectionManager.currentProvisionalRequestedRateHz },
        getPendingTransitionCount = { queueEventBridge.pendingTransitionCount.get() },
        cancelSessionCreationJob = { sessionCreationDispatcher.cancelSessionCreationJob() },
        // The pacing loop's terminal passes the launch's one-terminal gate. Read at executeStartSession, inside the
        // installer's SessionCreated cascade, when the current launch is this one.
        currentLaunchTerminalGate = { sessionCreationDispatcher.currentLaunchTerminalGate() },
        humanizeSessionError = { SessionCreationDispatcher.humanizeSessionError(it) },
        // Expose the RG scalar for pacing diagnostics.
        // The DISPLAYED scalar — the gain rows and the card follow the audible boundary (§TR6(b)), not the
        // §TR6(a) commit; outside a pending window displayed == live.
        getReplayGainLinear = { gainController.displayedReplayGainLinear },
        // Expose the active DIGITAL-sink normalization source
        // paired with its linear scalar, or null when nothing is contributing on
        // DIGITAL (HARDWARE sink, DVC inactive, or source NONE).
        // Reuses gainController.activeDigitalNormalization, the single derivation
        // point mirroring computeLinearGain's own DIGITAL gate.
        getActiveDigitalNormalization = { gainController.activeDigitalNormalization },
        // Plain value-snapshot reads (snapshot-not-Flow) — NOT gainController.rgSink (the StateFlow object).
        // The DISPLAYED dB (audible boundary), as for RG above.
        // The DISPLAYED level as APPLIED by the displayed sink (the HARDWARE arm reads the live
        // setpoint and DAC range), with the limit that held it and the credit returned - one derivation.
        getLoudnessApplied = { gainController.displayedLoudnessApplied(hvcVolumeRange.takeIf { hvcPresent }) },
        // The DISPLAYED sink and
        // source — captured beside the displayed linears at §TR6(a) and published at
        // §TR6(b) — so a sink or source flip inside a pending window cannot relabel the
        // rows while the outgoing factor still plays; outside a window displayed == live.
        // The HVC SET_CUR path reads the same DISPLAYED (heard) state for its level
        // (heardNormalizationGainDbForHvc); only its sink gate
        // stays live.
        getRgSink = { gainController.displayedRgSink },
        // The RAW (ungated)
        // NormalizationSource selection — NOT gainController.activeDigitalNormalization
        // (that accessor is DIGITAL-sink-gated and returns null on HARDWARE; see SLM's
        // source-gated dB projection).
        // Plain value-snapshot read, mirroring getRgSink's own shape — the displayed
        // selection, per the note above.
        getNormalizationSource = { gainController.displayedNormalizationSource },
        // The displayed tempered resolution with its stamped notch, and the
        // playing source's DSD-ness, beside the normalization reads above. Both are called from the snapshot collector,
        // never from `init`, so the later declaration of [temperedPublisher] is read only after construction.
        getTemperedDisplay = { temperedPublisher.display },
        getActiveSourceIsDsd = { activeSourceIsDsd },
        stopStagedDsdPipeline = { queueEventBridge.stopPendingStagedDsdPipeline() },
        // The snapshot seat hands a NEW non-healthy modulator-cost
        // verdict to the Engine, and a due overload confession to the folded error inbox.
        onModulatorCostVerdict = ::handleModulatorCostVerdict,
        onModulatorOverload = { coordinator.addError(com.voxmachinaaudio.player.engine.regime.modulatorOverloadError()) },
        // E41, the non-finite arm only: a non-finite sample reached the unit and was replaced with zero. The clip
        // arm is counted in the diagnostics and raises no listener error.
        onModulatorNonFinite = { coordinator.addError(com.voxmachinaaudio.player.engine.regime.modulatorNonFiniteError()) },
        // A track whose FFmpeg source ended at a change of shape completes and raises
        // the decode-failure notice once.
        onDecodeEndedAtShapeChange = { coordinator.addError(decodeEndedAtShapeChangeNotice(System.nanoTime())) },
        cleanupCrossComponentFields = { sessionSpec ->
            // QEB writes routed through resetSessionScopedFields()
            // which serializes pendingTransitions.clear() under queueLock.
            // Also releases activePrewarmedPayload.
            queueEventBridge.resetSessionScopedFields()
            activeDsdStreamInfo = null
            activeTrackUriString = null
            // activeTrackServerId mirrors
            // activeTrackUriString's own wiring (see that field's KDoc) and must be
            // reset alongside it — a session cleanup that nulls the URI but leaves
            // the prior track's server identity live is a stale-identity seam (the
            // NEXT session, local or a different server, could read a foreign
            // serverId via CredentialProviderRegistry before its own commit site
            // rewrites it).
            activeTrackServerId = null
            // Reset alongside
            // activeTrackServerId — same stale-identity seam (a session cleanup that nulls the URI/
            // serverId but leaves the prior track's MIME/transcode-declared
            // flag live would falsely arm or falsely clear FidelityWitness
            // for the NEXT track at the DSD→PCM cold-start door).
            activeTrackMimeType = null
            activeTrackServerDeclaredTranscode = false
            setActiveClassificationInput(null)
            activeDspProcessingRateHz = sessionSpec?.sampleRateHz ?: 48000
        },
    )
    internal lateinit var queueEventBridge: QueueEventBridge
        private set

    init { queueEventBridge = QueueEventBridge(
        appContext = appContext,
        scope = CoroutineScope(scope.coroutineContext + SupervisorJob(
            scope.coroutineContext[Job]) + Dispatchers.IO),
        diagnosticsPublisher = diagnosticsPublisher,
        dispatchCoordinatorEvent = ::dispatchEvent,
        addCoordinatorError = { coordinator.addError(it) },
        addCoordinatorEngineError = { coordinator.addError(it) },
        clearCoordinatorErrors = { coordinator.clearErrors() },
        getOrchestrator = { orchestrator },
        setOrchestrator = { orchestrator = it },
        getFileMode = { fileMode },
        setFileMode = { fileMode = it },
        getSessionDescription = { sessionDescription },
        setSessionDescription = { sessionDescription = it },
        getActiveSession = { activeSession },
        setActiveSession = ::publishOrClearActiveSession,
        getActiveSessionSpec = { sessionLifecycleManager.activeSessionSpec },
        setActiveSessionSpec = { sessionLifecycleManager.activeSessionSpec = it },
        getActiveSessionPipeline = { sessionLifecycleManager.activeSessionPipeline },
        // The bridge's installs go through the SLM installers
        // (stop the old same-domain pointer, write the new one, retire the other domain).
        setActiveSessionPipeline = { sessionLifecycleManager.installFloatPipeline(it) },
        getActiveByteSessionPipeline = { sessionLifecycleManager.activeByteSessionPipeline },
        setActiveByteSessionPipeline = { sessionLifecycleManager.activeByteSessionPipeline = it },
        rebindIntegerSeek = { session, pipeline -> sessionCreationDispatcher.rebindIntegerSeek(session, pipeline) },
        getActiveDsdPipeline = { sessionLifecycleManager.activeDsdPipeline },
        setActiveDsdPipeline = { sessionLifecycleManager.activeDsdPipeline = it },
        getActiveDsdPcmPipeline = { sessionLifecycleManager.activeDsdPcmPipeline },
        setActiveDsdPcmPipeline = { sessionLifecycleManager.installDsdPcmPipeline(it) },
        getPendingDsdPcmPipeline = { sessionLifecycleManager.pendingDsdPcmPipeline },
        setPendingDsdPcmPipeline = { sessionLifecycleManager.pendingDsdPcmPipeline = it },
        getActiveSwappableSource = { sessionLifecycleManager.activeSwappableSource },
        setActiveSwappableSource = { sessionLifecycleManager.activeSwappableSource = it },
        getActiveSwappableByteSource = { sessionLifecycleManager.activeSwappableByteSource },
        setActiveSwappableByteSource = { sessionLifecycleManager.activeSwappableByteSource = it },
        getActiveSwappableDsdByteSource = { sessionLifecycleManager.activeSwappableDsdByteSource },
        setActiveSwappableDsdByteSource = { sessionLifecycleManager.activeSwappableDsdByteSource = it },
        getActiveTransportRegime = { sessionLifecycleManager.activeTransportRegime },
        // "Restart A cold" at the EXACT current audible position (no backtrack), unlike requestRegimeRebuild.
        requestRestartCurrentCold = { reason -> restartCurrentColdAtCurrentPosition(reason) },
        noticeDecodeEndOf = sessionLifecycleManager::noticeDecodeEndOf,
        getTrialJob = { sessionLifecycleManager.trialJob },
        getTrackOffsetFrames = { trackOffsetFrames },
        setTrackOffsetFrames = { trackOffsetFrames = it },
        getCurrentTrackDurationFrames = { currentTrackDurationFrames },
        setCurrentTrackDurationFrames = { currentTrackDurationFrames = it },
        getCurrentSpec = { usbConnectionManager.currentSpec },
        getCurrentProfiles = { usbConnectionManager.currentProfiles },
        getCurrentScannerResult = { usbConnectionManager.currentScannerResult },
        getCurrentDsdProfile = { usbConnectionManager.currentDsdProfile },
        getProvisionalRejectedRates = { usbConnectionManager.provisionalRejectedRates },
        getCurrentRegimeSelection = { usbConnectionManager.currentRegimeSelection },
        setCurrentRegimeSelection = { usbConnectionManager.currentRegimeSelection = it },
        getActiveFidelityPolicy = { activeFidelityPolicy },
        // EFFECTIVE value (GainController.digitalVolumeEffective), historical lambda name.
        getDigitalVolumeEnabledLive = { digitalVolumeEffectiveForAssembly },
        getDsdTransportOverrideLive = { dsdTransportOverrideLive },
        // The EFFECTIVE rate for the source being classified (see the dispatcher's lambda above).
        getModulatedTargetDsdRateEffective = { sourceRateHz -> modulatedTargetDsdRateEffective(sourceRateHz) },
        getWideOutputTargetLive = { currentWideOutputTarget() },
        getWhetstoneRawTruncationLive = { whetstoneRawTruncationLive },
        getSessionOverrideSpec = { sessionOverrideSpec },
        setSessionOverrideSpec = { sessionOverrideSpec = it },
        getActiveDsdStreamInfo = { activeDsdStreamInfo },
        setActiveDsdStreamInfo = { activeDsdStreamInfo = it },
        getActiveTrackUriString = { activeTrackUriString },
        setActiveTrackUriString = { activeTrackUriString = it },
        getActiveTrackServerId = { activeTrackServerId },
        setActiveTrackServerId = { activeTrackServerId = it },
        getActiveTrackMimeType = { activeTrackMimeType },
        setActiveTrackMimeType = { activeTrackMimeType = it },
        getActiveTrackServerDeclaredTranscode = { activeTrackServerDeclaredTranscode },
        setActiveTrackServerDeclaredTranscode = { activeTrackServerDeclaredTranscode = it },
        getPendingDsdByteSource = { pendingDsdByteSource },
        getPendingDvSnapshot = { pendingDvSnapshot },
        setPendingDvSnapshot = { pendingDvSnapshot = it },
        getRecoveryBookmark = { recoveryBookmark },
        setRecoveryBookmark = { recoveryBookmark = it },
        getPendingRecoverySeekMs = { pendingRecoverySeekMs },
        setPendingRecoverySeekMs = { pendingRecoverySeekMs = it },
        getPendingStartSeekFrame = { pendingStartSeekFrame },
        setPendingStartSeekFrame = { pendingStartSeekFrame = it },
        getPendingStartSeekPositionMs = { pendingStartSeekPositionMs },
        setPendingStartSeekPositionMs = { pendingStartSeekPositionMs = it },
        getActiveDspProcessingRateHz = { activeDspProcessingRateHz },
        setActiveDspProcessingRateHz = { activeDspProcessingRateHz = it },
        getActiveClassificationInput = { activeClassificationInput },
        setActiveClassificationInput = ::setActiveClassificationInput,
        publishWorkflowSnapshot = ::publishWorkflowSnapshot,
        maxConsecutiveRejections = MAX_CONSECUTIVE_REJECTIONS,
        getScrobbleListener = { scrobbleListener },
        getActiveScrobbleMetadata = { activeScrobbleMetadata },
        setActiveScrobbleMetadata = { activeScrobbleMetadata = it },
        setScrobbleEndedViaTransition = { scrobbleEndedViaTransition = it },
        // Read at T14 commit time (under commitGuardLock) to populate T14Request.resamplerRef.
        // sessionCreationDispatcher is lazy; this lambda defers its evaluation to call time
        // (T14 commit), so the forward reference is safe even though the lazy is not yet
        // initialized when the QueueEventBridge init block runs.
        getSessionResampler = { sessionCreationDispatcher.sessionResampler },
        getResamplerFilterMode = { preferredResamplerFilterMode() },
        // The commit-time capture (commitCallback's `capturedHardwareRgDb`).
        // Nothing reads its value (the DAC reads the heard state); it is kept
        // only as PassageWiringPinTest's anchor.
        getReplayGainDbForHvc = { normalizationGainDbForHvc },
        // The slider lengths (whole seconds, clamped by setPassageSliders)
        getTransitionSecondsLive = { transitionSecondsLive },
        getSkipSecondsLive = { skipSecondsLive },
        resolveTempoGridLive = { songId -> tempoGridResolver?.invoke(songId) },
        resolveTempoEndsLive = { songIds -> tempoEndsResolver?.invoke(songIds).orEmpty() },
        usbOwnsOutputLive = { usbOwnsOutput?.invoke() == true },
        getLaneShuffle = { laneShuffle },
        // The track level the Passage's heard law compares (read around the bracket)
        getPassageLevelLinear = { passageLevelLinear() },
        // The DAC's own volume. Each answers null / unity unless the sink is HARDWARE and the DAC has a usable volume control.
        getLeadingHardwareSnapshot = {
            if (gainController.normalizationOnDac()) gainController.leadingSnapshot() else null
        },
        getPassageHeardHardwareSnapshot = {
            if (gainController.normalizationOnDac()) gainController.heardSnapshot() else null
        },
        getPassageHeardLevel = { outgoing -> gainController.passageHeardLevelLinear(hvcVolumeRange, outgoing) },
        getPassageNormalizationOnWire = { gainController.normalizationOnWire() },
        // The skip's level callback reads A's cut pair through the one level function, under the controller's lock
        getPassageLevelOfPair = { factor, ceiling -> gainController.passageLevelLinearOfPair(factor, ceiling) },
        underPassageNormLock = { body -> gainController.underNormLock(body) },
    ) }

    /**
     * The publication of the playing track's tempered resolution (see
     * [com.voxmachinaaudio.player.engine.tempered.TemperedPublisher]). Its row read is injected by
     * PlaybackService through [temperedRowResolver].
     */
    internal val temperedPublisher = com.voxmachinaaudio.player.engine.tempered.TemperedPublisher(
        scope = scope,
        currentTrackId = { synchronized(queueEventBridge.queueLock) { queueEventBridge.queueManager.currentTrack()?.id } },
        slider = { temperedSlider },
        policy = { currentFidelityPolicy() },
    )

    /** The injected tempered row read (PlaybackService assigns it in onCreate and nulls it in onDestroy). */
    internal var temperedRowResolver: (suspend (songId: Long) -> com.voxmachinaaudio.player.engine.tempered.TemperedRowRead?)?
        get() = temperedPublisher.rowResolver
        set(value) { temperedPublisher.rowResolver = value }

    init {
        // §TR6(a) step 5: wire drain-swap RG re-seed callback. Called from the pacing thread inside
        // QueueEventBridge.commitCallback (the §TR6(a) onSwapCommitted body).
        // Not called from applyBoundaryTransition — that is display-only.
        // seedReplayGain is thread-safe (@Volatile fields, @Volatile-safe native push).
        //
        // LOUDNESS re-seed wired at the SAME §TR6(a) commit point, additively, APPLIED SYNCHRONOUSLY (see
        // applyDrainSwapLoudnessCorrection's own KDoc): an async fire-and-forget shape would race the
        // very next line in commitCallback, getReplayGainDbForHvc(), on every swap.
        queueEventBridge.onDrainSwapSourceAdvanced = { meta, songId, tempered ->
            // isOpus=false: same rationale as onSessionMetaReady above — primary guard is
            // tags==null (C++ NaN gate ensures Opus meta.replayGain==null before reaching here).
            // suppressHardwareBoundary=true — HARDWARE-RG fires at §TR6(b) audible
            // boundary (applyBoundaryTransition → onHardwareRgBoundary; the T14 cut and the generation-stale
            // discard dispatch through the same hook), NOT here at §TR6(a).
            seedReplayGain(meta?.replayGain, isOpus = false, suppressHardwareBoundary = true)
            // At most one normalization source fires. applyDrainSwapLoudnessCorrection
            // is itself gated on normalizationSource == LOUDNESS (mirrors
            // prefetchAndSeedLoudnessGain's own build-time guard) — under REPLAYGAIN/NONE this
            // call is a no-op past its first check, so calling it unconditionally here is exactly
            // as safe as seedReplayGain's own unconditional call above (seedReplayGain / the
            // gain controller's own selector consumption is what actually enforces XOR, same as
            // every other call site in this file). SYNCHRONOUS — must complete before
            // commitCallback's own getReplayGainDbForHvc() capture on the very next line.
            applyDrainSwapLoudnessCorrection(songId, tempered)
        }
        // Swap-PREPARE-time prefetch trigger
        // (split prefetch from apply). Fired from
        // QueueEventBridge.executeQueueSwapSource / .executeQueueImmediateCutSwap, well
        // before the eventual commit — see prefetchLoudnessSelectionForDrainSwap's own
        // KDoc for the full rationale.
        queueEventBridge.onDrainSwapSourcePrepared = { songId, swapLive ->
            prefetchLoudnessSelectionForDrainSwap(songId, swapLive)
        }
        // Wire the HARDWARE-RG track-change callback (§TR6(b) boundary, T14 cut, generation-stale discard).
        // Forwards QueueEventBridge.onHardwareRgBoundary (no argument: the dispatch reads
        // the heard level itself) to engine.onHardwareRgBoundary, which PlaybackService assigns. Written once at init (Main) — safe
        // because applyBoundaryTransition only runs during active queue playback, well after init completes. The session's Passage edge
        // compare reaches the same engine hook through `onPassageEdgeHardwareStep`.
        queueEventBridge.onHardwareRgBoundary = { onHardwareRgBoundary?.invoke() }
        // The DIGITAL normalization factor's
        // boundary hooks — see QueueEventBridge's own field KDoc for the commitCallback
        // sequence (one bracket: arm → seed STAGES natively → close → marker on the same
        // cursor) and for the T14 / cancelSpeculation clears. All three are thin delegates
        // to the one owner of every normalization write, the GainController. The wiring
        // body lives in installNormalizationBoundaryHooks so the wiring-presence test can
        // run the REAL assignments on an Unsafe-allocated engine (the constructor itself
        // cannot run in a JVM test — it loads the native transport library).
        installNormalizationBoundaryHooks()
        installTemperedBoundaryHooks()
        // The assembly policy governs a session until that session ends; an idle resolve then reads the live policy as before. The
        // epoch the active edge records is the cold start the session was assembled by, so a late inactive edge of an OLDER session never clears the policy of one
        // assembled since (its cold start moved the epoch on). Started here, not in the installer, which the wiring test runs on an Unsafe-allocated engine.
        scope.launch {
            var epoch = -1L
            sessionActive.collect { active ->
                if (active) epoch = temperedPublisher.assemblyEpoch() else if (epoch >= 0L) temperedPublisher.endAssembly(epoch)
            }
        }
        // The per-track source-shape stages (Wide channel conform, DSD decimation) follow a gapless /
        // immediate-cut swap into the structural chain, so the fidelity tier is the playing track's.
        queueEventBridge.onSwapSourceShapePublished = { channelTransforms, dsdDecimated, dsdIntermediateRateHz ->
            recomputeLiveFidelity(channelTransforms, dsdDecimated, dsdIntermediateRateHz)
        }
        // T14(b) engine-thread post-commit callback.
        // Called by QueueEventBridge after T14Result.Success resolves and the post-ack
        // generation re-check passes. Delegates to SessionCreationDispatcher.onT14ResamplerCommitted
        // which calls recomputeLiveFidelity() and pushes updated ResamplerConfiguration to
        // EngineDiagnosticsPublisher. activeDspProcessingRateHz is session-invariant spec rate;
        // no write occurs in this callback.
        queueEventBridge.onT14ResamplerCommitted = { newInputRateHz ->
            sessionCreationDispatcher.onT14ResamplerCommitted(newInputRateHz)
        }
        // §TR6(d): wire drain-swap resampler post-commit callback.
        // Fired from QueueEventBridge.onSwapCommitted's float-domain path (including DSD→PCM fallback)
        // after drainPostCallbackCommands() completes. Delegates to
        // SessionCreationDispatcher.onDrainSwapResamplerCommitted which carries the
        // two-duty contract: recomputeLiveFidelity() and
        // updateDiagnosticsResamplerConfig(). Post-resampler processors are not touched —
        // they are at spec rate, invariant within the session.
        queueEventBridge.onDrainSwapResamplerCommitted =
            { rate -> sessionCreationDispatcher.onDrainSwapResamplerCommitted(rate) }
    }

    private var activeSession: StreamingSession?
        get() = sessionLifecycleManager.activeSession
        set(value) { sessionLifecycleManager.activeSession = value }

    /**
     * The one route by which a session is adopted.
     * A non-null write is an adoption and passes through
     * [SessionLifecycleManager.publishAdoptedSession], which resets the SLM's
     * start-ownership claim BEFORE publishing the session (the installer's section-3
     * write, under `installLock`); a null write only clears the field and never
     * touches the claim. Both `setActiveSession` lambdas (dispatcher and queue bridge)
     * are bound here so no non-null write can bypass the reset.
     */
    private fun publishOrClearActiveSession(session: StreamingSession?) {
        if (session == null) activeSession = null
        else sessionLifecycleManager.publishAdoptedSession(session)
    }
    val scannerLog: StateFlow<List<String>> get() = usbConnectionManager.scannerLog
    val profileTable: StateFlow<String> get() = usbConnectionManager.profileTable
    val chosenSpecText: StateFlow<String> get() = usbConnectionManager.chosenSpecText

    val sessionActive: StateFlow<Boolean> get() = sessionLifecycleManager.sessionActive
    val sessionPaused: StateFlow<Boolean> get() = sessionLifecycleManager.sessionPaused

    /** True when a pre-warm pipeline is building or ready. Used to disable
     *  fidelity policy changes during the prewarm window. §T11 / Law T4. */
    val isPrewarmActive: StateFlow<Boolean> get() = queueEventBridge.isPrewarmActive

    /**
     * True for the full duration of session creation — from the top of the
     * [executeCreateSession] IO try-body until its `finally` block (HC1-monotonic clear).
     *
     * Drives [PlaybackViewModel.dspMutationEnabled]: when true, all DSP toggle and apply
     * controls are greyed out (adoption gate). Distinct from [isPrewarmActive]:
     * [prewarmController.consume()] sets [isPrewarmActive] to false BEFORE
     * [executeCreateSession] runs, leaving the [setActiveSession]→[adoptSessionProcessors]
     * window fully unguarded by the prewarm signal. This dedicated signal spans that window.
     *
     * Adoption-gated invariant — `arch.DSP.1` / `diag.T1(b)`.
     * Delegated to [DspChainManager] (which already owns [adoptSessionProcessors]).
     */
    val sessionAdopting: StateFlow<Boolean> get() = dspChainManager.sessionAdopting

    /**
     * The IR of the room that plays (else the loaded IR at its last fit), derived by [DspChainManager] and read-only here: the
     * DSP screen's box, chart and badges follow it. Not "an IR is wanted" (use [loadedConvolverIr] for that).
     */
    val roomIrFlow: StateFlow<com.voxmachinaaudio.player.engine.dsp.ConvolverIr?> get() = dspChainManager.roomIrFlow

    /** Connected USB DAC name — updates on attach/detach, independent of session lifecycle. */
    val connectedDeviceName: StateFlow<String?> get() = usbConnectionManager.connectedDeviceName

    /**
     * Emits `true` when USB profile scan completes (profiles become non-empty), `false` on
     * detach. Delegated from [UsbConnectionManager.profilesPresent]. Used by
     * [com.voxmachinaaudio.player.service.PlaybackService] to gate the held-vow dispatcher.
     * Ordering guarantee: the flow value changes AFTER [UsbConnectionManager.currentProfiles]
     * is assigned — consumers observing `true` will find `hasDacConnected == true`.
     */
    val profilesPresent: StateFlow<Boolean> get() = usbConnectionManager.profilesPresent


    /**
     * Reflects whether [PlaybackService] is currently holding a play vow on behalf of the user —
     * i.e., a play press was received while the USB profile scan was incomplete, and the engine
     * has not yet been able to honour it. Pure pass-through: the engine does not reason about
     * this field. Written by [PlaybackService.setVow] via [setVowHeld]. UI observes via
     * [com.voxmachinaaudio.player.ui.viewmodel.PlaybackViewModel.vowHeld].
     *
     * No behavioral semantics — observability only. Excluded from [PlaybackDiagnostics]
     * (transient service-layer state; near-zero diagnostic value in static export).
     */
    private val _vowHeld = MutableStateFlow<Boolean>(false)
    val vowHeld: StateFlow<Boolean> = _vowHeld.asStateFlow()

    /**
     * Write accessor for [vowHeld]. Called by [PlaybackService.setVow] — the sole mutator
     * of the held-vow lifecycle. Mirrors the [setDigitalVolumeDb]/[setChannelBalanceDb]
     * setter family: named, narrow, keeps the write surface documented.
     */
    fun setVowHeld(held: Boolean) {
        _vowHeld.value = held
    }

    private val mediaSyncProjection = MediaSyncProjection(
        scope, playbackDiagnostics, sessionActive, sessionPaused,
        currentSampleRateHz = { currentSampleRateHz },
        lastKnownOutputRateHz = { lastKnownOutputRateHz },
    )
    val mediaSyncState: StateFlow<MediaSyncState> get() = mediaSyncProjection.state
    private val _sessionCompleted = MutableSharedFlow<SessionCompletionEvent>(replay = 1, extraBufferCapacity = 4)
    val sessionCompleted: SharedFlow<SessionCompletionEvent> = _sessionCompleted.asSharedFlow()
    /** Called when session becomes active/inactive. Service sets this for foreground lifecycle. */
    @Volatile var onSessionActiveChanged: ((Boolean) -> Unit)? = null

    /** Called on session death. Service uses this to keep audio focus alive. */
    @Volatile var onSessionEnded: ((userInitiated: Boolean) -> Unit)? = null

    /**
     * Track-boundary RG resync trigger.
     *
     * Invoked by [seedReplayGain] when [gainController.rgSink.value] == HARDWARE. The
     * service-side listener routes this to [dispatchHvcResyncCoalesced] so the FU
     * baked-in offset converges to the new track's RG dB value within one coalesced
     * dispatch quantum. When sink != HARDWARE the engine does NOT invoke this lambda —
     * RG application stays on the PCM scalar path: the DIGITAL-gated PAIR (factor and ceiling,
     * [GainController.effectiveNormalizationPair], the same gate [GainController.computeLinearGain]
     * documents) travels through the controller's split normalization channel to the
     * native transport, live or staged at the audible boundary,
     * while [GainController.computeLinearGain] itself carries the lever pair.
     *
     * `@Volatile` because [seedReplayGain] runs from Main / IO / Pacing threads (see
     * its KDoc); the lambda field must be safely visible to all of them. Lifecycle:
     * assigned in `PlaybackService.onCreate`, nulled in
     * `PlaybackService.onDestroy` alongside the existing engine-lambda nulling block.
     */
    @Volatile var onRgTrackBoundary: (() -> Unit)? = null

    /**
     * Loudness-late-seed HVC resync trigger.
     *
     * Fired from THREE sites, each only when the correction actually changes
     * the applied loudness dB: (1) [prefetchLoudnessSelectionForDrainSwap]'s
     * async DAO tail — a cache-miss at commit time synchronously resolved to
     * tag-bootstrap/SafeDuck, then the DAO read discovers a genuine stored
     * measurement; (2) and (3) BOTH branches of
     * [reseedLoudnessGainForCurrentTrack] (the mode-toggle path), whose seed lands after
     * the collector's own synchronous pre-seed resync read. Fires only
     * WHILE [gainController]'s
     * [com.voxmachinaaudio.player.engine.gain.GainController.rgSink] is
     * HARDWARE. Distinct from [onRgTrackBoundary] (which fires on every
     * ordinary synchronous seed) so the HVC dispatch log can distinguish an
     * ordinary track-boundary resync from a late self-heal correction —
     * the service-side listener routes this to
     * `dispatchHvcResyncCoalesced("loudness-late-seed")`.
     *
     * `@Volatile`: the backstop runs on [scope]'s `Dispatchers.IO`. Lifecycle:
     * assigned in `PlaybackService.onCreate`, nulled in `PlaybackService.onDestroy`.
     */
    @Volatile var onLoudnessLateSeedCorrection: (() -> Unit)? = null

    /**
     * HARDWARE-normalization track-change callback.
     *
     * Fired at EVERY track change (the §TR6(b) audible boundary, the T14 cut, the generation-stale
     * discard; the withdrawn arm excepted, see [QueueEventBridge.onHardwareRgBoundary]), after that
     * change's publication of the heard state, and at each queued Passage
     * crossfade's edge and at a seek's disposal of a pending edge (a pacing-thread compare, bound through
     * `onPassageEdgeHardwareStep`, firing only while the DAC carries the normalization). It carries no level: the
     * dispatch reads the HEARD level itself ([heardNormalizationGainDbForHvc]) inside the dispatch
     * mutex (rule stated at [QueueEventBridge.onHardwareRgBoundary]).
     *
     * DIGITAL-RG continues to fire at §TR6(a) via [onRgTrackBoundary] / [seedReplayGain]
     * (PCM scalar path does not have a reservoir depth concern).
     *
     * Called from the PACING THREAD (applyBoundaryTransition, the generation-stale discard, the edge compare) and
     * the T14 post-ack engine thread. Must be non-blocking; the service-side implementation routes
     * to [serviceScope.launch { ... }].
     *
     * `@Volatile`: the lambda field must be safely visible from those threads. Lifecycle:
     * assigned in `PlaybackService.onCreate`, nulled in `PlaybackService.onDestroy`.
     */
    @Volatile var onHardwareRgBoundary: (() -> Unit)? = null

    /**
     * Loudness-selection resolver injection. The engine layer does not read Room: [PlaybackService]
     * (which owns the process-wide `AppDatabase` singleton) assigns this in `onCreate` to a closure that
     * performs the `loudnessMeasurementDao().findBySongId(songId)` read plus the
     * `GainSourceCascade.select` call, and nulls it in `onDestroy`, like [onHardwareRgBoundary] above.
     *
     * **Both call sites route through this single lambda** (session-build prefetch —
     * [prefetchAndSeedLoudnessGain] — and drain-swap prefetch — [prefetchLoudnessSelectionForDrainSwap]);
     * the drain-swap "backstop" reuses the already-resolved
     * [com.voxmachinaaudio.player.data.loudness.GainSourceCascade.Selection] from the prefetch and
     * does not re-read the DAO. The payload type is `GainSourceCascade`/`GainSourceCascade.Selection`
     * (already shared, `internal`, same module); only the direct Room read sits behind the injection.
     *
     * **Return-value contract — null on ANY resolution failure.** A DAO throw leaves the gain state
     * exactly as it was (see [seedLoudnessGain]: "indistinguishable, gain-wise, from 'no live caller ran
     * yet'"), a DELIBERATELY different outcome from "unmeasured" (a `findBySongId` returning null still
     * runs the cascade and SEEDS its result). So the resolver returns the cascade's `Selection` on a
     * successful (possibly-null-row) read and `null` on a genuinely thrown/caught exception. Both
     * prefetch call sites treat a `null` result (resolver absent OR a caught resolver-side exception)
     * identically: skip seeding.
     *
     * Null (the default, before [PlaybackService.onCreate] assigns it) means "no resolver wired yet" —
     * both call sites treat that as "not LOUDNESS-selected yet," a no-op early return; no seed
     * happens (SafeDuck/tag-bootstrap from whatever cold-cascade default the session already carries).
     * `@Volatile`: read from `scope`'s `Dispatchers.IO` coroutines launched
     * by both prefetch methods (Main assigns/nulls it).
     */
    // internal (not public): its return type is itself `internal`
    // (GainSourceCascade.Selection) — Kotlin forbids a public property exposing an
    // internal type argument, same reason seedLoudnessGain (below) is internal.
    // PlaybackService lives in the same module and assigns this exactly as-is.
    @Volatile internal var loudnessSelectionResolver: (suspend (songId: Long, tags: ReplayGainTags?) -> com.voxmachinaaudio.player.data.loudness.GainSourceCascade.Selection?)? = null

    /**
     * A library song's tempo grid for a beat-matched crossfade, or null when it has no row, the row no longer describes
     * its audio, or the read failed. Assigned by [PlaybackService], which owns the database, like
     * [loudnessSelectionResolver]. Called off the pacing thread.
     */
    @Volatile internal var tempoGridResolver: (suspend (songId: Long) -> com.voxmachinaaudio.player.common.TempoGrid?)? = null

    /**
     * The beat periods of library songs, for arranging a shuffle by tempo; a song with no usable grid is absent.
     * Assigned by [PlaybackService], as [tempoGridResolver].
     */
    @Volatile internal var tempoEndsResolver:
        (suspend (songIds: List<Long>) -> Map<Long, com.voxmachinaaudio.player.engine.queue.BeatOrder.Ends>)? = null

    /** True while the USB pipeline owns the output, which only [PlaybackService] knows. Unassigned reads false. */
    @Volatile internal var usbOwnsOutput: (() -> Boolean)? = null

    // Scrobble event listener + active track metadata.
    @Volatile var scrobbleListener: ScrobbleEventListener? = null
    @Volatile var activeScrobbleMetadata: ScrobbleMetadata? = null
    // True when applyBoundaryTransition already fired onTrackSessionEnded for the
    // current track. Prevents cleanupSessionState from double-firing. Reset at
    // executeStartSession. Written by QEB (native worker), read by SLM (IO/Main).
    @Volatile internal var scrobbleEndedViaTransition: Boolean = false

    /** User play request callback. Service re-requests audio focus before resuming. */
    @Volatile var onPlayRequested: (() -> Unit)? = null

    /** User pause request callback. Service updates notification/MediaSession state. */
    @Volatile var onPauseRequested: (() -> Unit)? = null
    @Volatile
    private var recoveryBookmark: RecoveryBookmark? = null

    /** True if a recovery bookmark exists — a session died and may be recoverable. */
    val hasRecoveryBookmark: Boolean get() = recoveryBookmark != null
    /** Deferred seek applied once session becomes active after recovery. Cleared on use. */
    @Volatile
    private var pendingRecoverySeekMs: Long? = null

    /** §SC16: Deferred seek-after-start for RestartCurrentAtFrame. Cleared on use. */
    @Volatile
    private var pendingStartSeekFrame: Long? = null

    /**
     * §SC16: Deferred ms-seek for RestartCurrentAtPositionMs. Cleared on use.
     * Conversion to frames happens at adopt-time using the NEW session's sample rate in
     * [SessionLifecycleManager]. Pre-conversion at the dispatch site is forbidden.
     */
    @Volatile
    private var pendingStartSeekPositionMs: Long? = null

    /**
     * §SC16 preserve-pause: when set, the new session pauses immediately
     * after [session.start] so the rebuild does not act as a play button. Snapshot in
     * [setDigitalVolumeEnabled] when the pre-toggle session was paused. Cleared at
     * adopt-time consume. (DVC toggle is volume
     * config, not transport — must not auto-resume a paused session.)
     */
    @Volatile
    private var pendingStartPaused: Boolean = false
    // @Volatile — cancelled from shutdown() (any thread).
    @Volatile private var filePrepJob: Job? = null

    internal val classificationTruthManager: ClassificationTruthManager =
        ClassificationTruthManager(diagnosticsPublisher, dspChainManager)
    private val activeClassificationInput: com.voxmachinaaudio.player.audio.diagnostics.ClassificationInputSnapshot?
        get() = classificationTruthManager.activeClassificationInput
    val classificationInputFlow: kotlinx.coroutines.flow.StateFlow<com.voxmachinaaudio.player.audio.diagnostics.ClassificationInputSnapshot?>
        get() = classificationTruthManager.classificationInputFlow
    private val classificationInputLock: Any get() = classificationTruthManager.lock
    private fun setActiveClassificationInput(
        next: com.voxmachinaaudio.player.audio.diagnostics.ClassificationInputSnapshot?,
    ) = classificationTruthManager.setActiveClassificationInput(next)
    private fun mutateDynamicTruth(
        transform: (com.voxmachinaaudio.player.audio.diagnostics.DynamicTruthSnapshot)
            -> com.voxmachinaaudio.player.audio.diagnostics.DynamicTruthSnapshot,
    ) = classificationTruthManager.mutateDynamicTruth(transform)
    @Volatile private var fileMode: Boolean = false
    var trackOffsetFrames: Long
        get() = sessionLifecycleManager.trackOffsetFrames
        internal set(value) { sessionLifecycleManager.trackOffsetFrames = value }
    var currentTrackDurationFrames: Long
        get() = sessionLifecycleManager.currentTrackDurationFrames
        internal set(value) { sessionLifecycleManager.currentTrackDurationFrames = value }

    private fun cancelSpeculation() = queueEventBridge.cancelSpeculation()
    private fun handleBoundaryEvent(epoch: Int) = queueEventBridge.handleBoundaryEvent(epoch)

    private val usbManager: UsbManager =
        appContext.getSystemService(Context.USB_SERVICE) as UsbManager
    private val usbConnectionManager = UsbConnectionManager(
        appContext = appContext,
        usbManager = usbManager,
        scope = CoroutineScope(scope.coroutineContext + SupervisorJob(
            scope.coroutineContext[Job]) + Dispatchers.IO),
        onEvent = { event -> dispatchEvent(event) },
        onDeviceCapabilitiesChanged = { diag ->
            if (diag != null) diagnosticsPublisher.setDeviceCapabilities(diag)
            else diagnosticsPublisher.clearDeviceCapabilities()
        },
        currentTrialJob = { trialJob },
    )
    private val currentSpec: StreamSpec? get() = usbConnectionManager.currentSpec
    private var activeSessionSpec: StreamSpec?
        get() = sessionLifecycleManager.activeSessionSpec
        set(value) { sessionLifecycleManager.activeSessionSpec = value }
    private var activeDspProcessingRateHz: Int
        get() = dspChainManager.activeDspProcessingRateHz
        set(value) { dspChainManager.activeDspProcessingRateHz = value }
    private var trialJob: Job?
        get() = sessionLifecycleManager.trialJob
        set(value) { sessionLifecycleManager.trialJob = value }

    @Volatile private var sessionOverrideSpec: StreamSpec? = null
    @Volatile private var activeTrackUriString: String? = null
    /**
     * The network server identity for [activeTrackUriString]'s track, mirroring
     * that field's own wiring exactly. `null` for local tracks and DLNA
     * (DLNA identity is a device UUID — CredentialProviderRegistry misses
     * it and streams proceed unauthenticated).
     *
     * **Reset site:** nulled alongside
     * [activeTrackUriString] in `cleanupCrossComponentFields`'s lambda body
     * (this file's constructor block, `sessionLifecycleManager` wiring) — the
     * two fields must never diverge post-cleanup. Genuinely untestable in
     * isolation: the lambda captures `this` at [PlaybackEngine] construction,
     * which requires an Android `Context` no JVM unit test can supply, and no
     * bare-`Unsafe.allocateInstance` reflection trick can reach a lambda that
     * only exists after full construction runs.
     */
    @Volatile private var activeTrackServerId: String? = null
    /**
     * Sibling mirrors of
     * [activeTrackServerId], sourced from the same
     * [com.voxmachinaaudio.player.engine.workflow.OneFilePlaybackRequest.mimeType] /
     * [com.voxmachinaaudio.player.engine.workflow.OneFilePlaybackRequest.serverDeclaredTranscode]
     * fields at the identical three write sites (QueueEventBridge:2394-adjacent,
     * :3442-adjacent, :4593-adjacent) and the identical reset site
     * (`cleanupCrossComponentFields` below). `null` / `false` for local/DLNA
     * tracks — same absence-shape as [activeTrackServerId] itself.
     *
     * Consumed at [com.voxmachinaaudio.player.engine.session.SessionCreationDispatcher]'s
     * DSD→PCM cold-start fallback arm (the one door on the network-DSD path
     * where no [com.voxmachinaaudio.player.engine.workflow.OneFilePlaybackRequest]/
     * orchestrator is in scope) so that
     * [com.voxmachinaaudio.player.network.util.FidelityWitness] Leg 1
     * (declared-transcode) and Leg 2 (header-MIME) are armed at that door too.
     */
    @Volatile private var activeTrackMimeType: String? = null
    @Volatile private var activeTrackServerDeclaredTranscode: Boolean = false
    @Volatile private var activeDsdStreamInfo: com.voxmachinaaudio.player.audio.dsd.DsdStreamInfo? = null
    /** Prewarmed DSD byte source — consumed once by the DoP/Native session block. */
    @Volatile private var pendingDsdByteSource: com.voxmachinaaudio.player.audio.dsd.DsdByteSource? = null
    /** DV truth snapshot captured at StartTrack entry. Consumed by executeCreateSession. */
    @Volatile private var pendingDvSnapshot: Boolean? = null


    // replayGainEnabledLive: @Volatile — written Main (setReplayGainEnabled via service collector);
    //   read Main (markStructuralConfigStaleIfDiverged). One of the structural-stale axes
    //   (alongside DSD override). Live field; divergence from session-captured value triggers
    //   structuralConfigStale via direct write at setReplayGainEnabled.
    @Volatile var replayGainEnabledLive: Boolean = false
        private set

    // replayGainModeLive: @Volatile — written Main (setReplayGainMode via service collector);
    //   read Main (setReplayGainMode recomputation) and IO/native-worker (seedReplayGain).
    @Volatile var replayGainModeLive: ReplayGainMode = ReplayGainMode.TRACK
        private set

    // cachedReplayGainTags / cachedIsOpus: @Volatile — written IO/native-worker (seedReplayGain
    //   at session dispatch and drain-swap); read Main (setReplayGainMode recomputation).
    @Volatile private var cachedReplayGainTags: ReplayGainTags? = null
    @Volatile private var cachedIsOpus: Boolean = false

    /**
     * SongId-keyed, instance-token-guarded, capped pending cache for the drain-swap
     * LOUDNESS re-seed seam. Extracted to
     * [com.voxmachinaaudio.player.engine.gain.DrainSwapLoudnessPendingCache] — see
     * that class's own KDoc for the full counterexample the token-guard closes, the
     * three-way backstop decision (token, current track, swap fence), and why the decision logic lives there rather than
     * inline here (a directly-instantiable, side-effect-free-decision core with a REAL,
     * non-reflection-forced test — [com.voxmachinaaudio.player.engine.PlaybackEngine]
     * itself cannot be constructed in a plain-JVM/Robolectric test, confirmed empirically
     * via a native-library `UnsatisfiedLinkError`).
     */
    private val drainSwapLoudnessCache = com.voxmachinaaudio.player.engine.gain.DrainSwapLoudnessPendingCache()

    /**
     * The tempered slider's notch, an `Int` 0 … [TemperedConstants.NOTCHES] (never a quantised Double). At 0 the stage is identity; notch n solves every track to the target
     * `FULL_TARGET_DB − (10 − n)·NOTCH_STEP_DB`. The ViewModel's setter is called by the BassPrint surface with
     * `enabled AND gateOpen ? notch : 0`, and `PlaybackService.onCreate` seeds it from the stored setting and the persisted
     * normalization source (the gate is open only while Loudness Normalization is the source; so 0 here
     * does not mean the toggle is off). The Penitent term is applied by the heretical lane's per-create read, not in this field.
     */
    @Volatile var temperedSlider: Int = 0
        private set

    fun setTemperedSlider(notch: Int) {
        val before = temperedSlider
        temperedSlider = notch.coerceIn(0, TemperedConstants.NOTCHES)
        // Crossing 0 while a DSD file plays re-stages whatever successor is staged, since a DSD successor's
        // regime is the slider's to decide; a PCM successor so staged is re-staged too, before its join. While a
        // PCM file plays nothing is withdrawn (a PCM successor resolves at its join). The withdrawal takes the queue
        // lock and may join a staged DSD pipeline, so it runs on the command context, never the caller's thread.
        if ((before > 0) != (temperedSlider > 0) && activeSourceIsDsd) {
            runOnCommandContext { queueEventBridge.withdrawStagedSuccessorForTemperedCrossing() }
        }
    }

    /**
     * Whether the playing session's source is a DSD file (native, DoP or decimated). A
     * slider release on such a session applies through DSD_REGIME_REBUILD, which re-decides the demotion.
     */
    internal val activeSourceIsDsd: Boolean get() = activeDsdStreamInfo != null

    /**
     * Supersession token for [prefetchAndSeedLoudnessGain]'s async seed — the
     * session-build sibling of [drainSwapLoudnessCache]'s minted instance token
     * (same "captured at launch, re-checked at land" shape, without the cache:
     * this path applies immediately, so a bare monotonic counter suffices).
     *
     * Bumped once per [prefetchAndSeedLoudnessGain] call — INCLUDING the
     * `songId == 0L` bail, whose synchronous cascade seed (tag-bootstrap/
     * SafeDuck from the stream's own tags) is precisely what a stale in-flight
     * resolve must never overwrite. The async
     * block captures the post-bump value at launch and bails at land time if
     * ANY later call has bumped it since (see that method's own
     * "Stale-landing re-check" KDoc section for the exact interleave this
     * closes).
     *
     * Plain `@Volatile Long`, not `AtomicLong`: writers are the
     * [SessionCreationDispatcher] `onSessionSongIdReady` call sites, which are
     * serialized per session adoption — no concurrent increment exists to
     * lose. `@Volatile` supplies the write→IO-hop visibility the land-time
     * re-check needs. (A primitive also survives `Unsafe.allocateInstance` in
     * the JVM composition suites, where reference-field initializers never run.)
     */
    @Volatile private var loudnessPrefetchGeneration: Long = 0L

    /** Last known output sample rate in Hz. Persisted to DataStore, restored on cold launch. */
    var lastKnownOutputRateHz: Int
        get() = usbConnectionManager.lastKnownOutputRateHz
        internal set(value) { usbConnectionManager.lastKnownOutputRateHz = value }

    /** Restore from DataStore on cold launch. Called by PlaybackService after async load. */
    fun restoreLastKnownOutputRate(rateHz: Int) {
        usbConnectionManager.lastKnownOutputRateHz = rateHz
    }

    /** User override for postSetCurDelayMs. Null = use quirk profile value. */
    var postSetCurDelayOverrideMs: Long?
        get() = usbConnectionManager.postSetCurDelayOverrideMs
        set(value) { usbConnectionManager.postSetCurDelayOverrideMs = value }

    /** User override for post-SET_INTERFACE dwell. */
    var postSetInterfaceDelayOverrideMs: Int?
        get() = usbConnectionManager.postSetInterfaceDelayOverrideMs
        set(value) { usbConnectionManager.postSetInterfaceDelayOverrideMs = value }

    /** User override for SET_INTERFACE retry count. */
    var setInterfaceRetryCountOverride: Int?
        get() = usbConnectionManager.setInterfaceRetryCountOverride
        set(value) { usbConnectionManager.setInterfaceRetryCountOverride = value }

    /** User override for pre-open alt-0 bounce. */
    var forceIfaceResetOverride: Boolean?
        get() = usbConnectionManager.forceIfaceResetOverride
        set(value) { usbConnectionManager.forceIfaceResetOverride = value }

    /** User override for reservoir capacity in MB. Null = use budget default.
     *  Range: 0-50 MB. Sized by native ReservoirCapacityFor, once, at open. */
    @Volatile var reservoirSizeMb: Int? = null

    // @Volatile — written via the `setSessionDescription` lambda
    // from QEB's `executeQueueStartTrack` (IO / coordinator dispatch) and from
    // `commitCallback` on the pacing thread (§TR6(a) step 7, drain-swap path).
    // Read from Main (executeStartSession passes to SLM).
    @Volatile var sessionDescription: String? = null
    /** BroadcastReceiver for USB permission grant/deny. Lifecycle managed by the service. */
    val permissionReceiver: BroadcastReceiver get() = usbConnectionManager.permissionReceiver

    fun permissionIntentFilter(): IntentFilter = usbConnectionManager.permissionIntentFilter()
    init {
        val resolver = AndroidPlaybackSourceResolver(appContext)
        orchestrator = OneFilePlaybackOrchestrator(resolver)
        _workflowSnapshot.value = orchestrator?.snapshot()
        // The creed's step-down cap is CONNECTION-scoped - it clears wherever the USB
        // connection's own scoped state resets (beside provisionalRejectedRates).
        usbConnectionManager.onConnectionScopedReset = ::clearModulatedRateCap
    }
    fun refreshDevice() = usbConnectionManager.refreshDevice()

    fun onDeviceAttached(device: UsbDevice, fromBroadcast: Boolean = false) =
        usbConnectionManager.onDeviceAttached(device, fromBroadcast)

    fun onDeviceDetached() = usbConnectionManager.onDeviceDetached()

    /**
     * Invalidates the USB device identity so a software flip back to the direct USB path
     * walks the full fresh-attach path (adaptive permission → open → scan → exclusive claim).
     * Delegates to [UsbConnectionManager.invalidateUsbIdentity].
     */
    fun invalidateUsbIdentity() = usbConnectionManager.invalidateUsbIdentity()

    fun stopPlayback() {
        if (queueEventBridge.queueMode) {
            stopQueuePlayback()
        } else {
            dispatchEvent(CoordinatorEvent.StopRequested)
        }
    }

    /** Dismiss a specific error/notification message. */
    fun addError(message: String) { coordinator.addError(message) }
    fun addError(error: EngineError) { coordinator.addError(error) }
    fun dismissError(id: Long) { coordinator.dismissError(id) }
    /**
     * Pause the active session. Transport continues receiving silence (T13).
     * Position freezes (F10). Clock recalibrated on resume.
     */
    fun pause() {
        activeSession?.pause()
        sessionLifecycleManager.setSessionPaused(true)
    }

    /**
     * Resume from pause. Pacing clock recalibrated to eliminate
     * accumulated pause duration from drift calculations.
     */
    fun resume() {
        activeSession?.resume()
        sessionLifecycleManager.setSessionPaused(false)
    }

    /**
     * User-initiated play request. Routes through the service's focus lifecycle
     * to re-request audio focus before resuming or recovering.
     * Falls back to direct [resume] if no service callback is set.
     */
    fun requestPlay() {
        onPlayRequested?.invoke() ?: resume()
    }

    /**
     * User-initiated pause request. Routes through the service to update
     * notification/MediaSession state. Falls back to direct [pause] if
     * no service callback is set.
     */
    fun requestPause() {
        onPauseRequested?.invoke() ?: pause()
    }

    /** True if the given source spec can be delivered bit-perfectly on the connected device. */
    fun isBitPerfectCapable(
        sampleRateHz: Int,
        channelCount: Int,
        sourceBitDepth: Int,
        codecClass: com.voxmachinaaudio.player.common.CodecClass = com.voxmachinaaudio.player.common.CodecClass.LOSSLESS,
        encoding: com.voxmachinaaudio.player.audio.source.SourceEncoding = com.voxmachinaaudio.player.audio.source.SourceEncoding.PCM,
        dsdRateMultiplier: Int? = null,
    ): Boolean {
        val profiles = usbConnectionManager.currentProfiles
        if (profiles.isEmpty()) return false
        val quirkProfile = usbConnectionManager.currentScannerResult?.quirkProfile
            ?: com.voxmachinaaudio.player.audio.device.DeviceQuirkRegistry.DEFAULT

        // Bypasses the PCM rate-switch gate below entirely. That gate consults
        // currentSpec?.sampleRateHz, computeRateSwitchMode, and BASELINE_LOCKED
        // — all PCM-shaped predicates that are doctrinally wrong for a DSD bit
        // rate and would reject every DSD track. This branch MUST execute
        // BEFORE the PCM gate; do not reorder.
        if (encoding == com.voxmachinaaudio.player.audio.source.SourceEncoding.DSD) {
            val sourceFormat = com.voxmachinaaudio.player.audio.source.SourceFormat(
                sampleRateHz = sampleRateHz,
                channelCount = channelCount,
                sourceBitDepth = sourceBitDepth,
                encoding = com.voxmachinaaudio.player.audio.source.SourceEncoding.DSD,
                dsdRateMultiplier = dsdRateMultiplier,
                description = "bit-perfect-scan-dsd",
            )
            val result = RegimeClassifier.classify(
                profiles = profiles,
                requestedSampleRateHz = sampleRateHz,
                requestedChannelCount = channelCount,
                policy = FidelityPolicy.BIT_PERFECT,
                quirkProfile = quirkProfile,
                sourceFormat = sourceFormat,
                codecClass = codecClass,
                dacDsdProfile = usbConnectionManager.currentDsdProfile,
                // dsdOverride: omit — DEFAULT (Auto) per DsdTransportOverride.kt:91.
                // BP collapses to Auto in RegimeClassifier.classifyDsd (`effectiveOverride`); AUTO is DEFAULT.
            )
            return result is RegimeSelection.Selected
        }

        // Rate switch mode determines whether the engine may attempt native rate.
        val scanRate = currentSpec?.sampleRateHz ?: return false
        val mode = SessionCreationDispatcher.computeRateSwitchMode(quirkProfile, usbConnectionManager.currentScannerResult, sampleRateHz, scanRate, usbConnectionManager.provisionalRejectedRates)
        // `!= BASELINE_LOCKED` is intentionally enum-agnostic — both
        // UAC1_PROVISIONAL and UAC2_PROVISIONAL resolve to the source rate. A future
        // when(mode) rewrite MUST keep UAC1_PROVISIONAL on the source-rate arm.
        val effectiveRate = if (mode != RateSwitchMode.BASELINE_LOCKED) sampleRateHz else scanRate

        // If baseline-locked and source rate doesn't match, immediately false.
        if (mode == RateSwitchMode.BASELINE_LOCKED && sampleRateHz != scanRate) return false

        val sourceFormat = com.voxmachinaaudio.player.audio.source.SourceFormat(
            sampleRateHz = sampleRateHz,
            channelCount = channelCount,
            sourceBitDepth = sourceBitDepth,
            description = "bit-perfect-scan",
        )
        val result = RegimeClassifier.classify(
            profiles = profiles,
            requestedSampleRateHz = effectiveRate,
            requestedChannelCount = channelCount,
            policy = FidelityPolicy.BIT_PERFECT,
            quirkProfile = quirkProfile,
            sourceFormat = sourceFormat,
            codecClass = codecClass,
        )
        return result is RegimeSelection.Selected
    }

    /** True when a USB DAC is connected and scanned. */
    val hasDacConnected: Boolean get() = usbConnectionManager.currentProfiles.isNotEmpty()

    /**
     * The sample rates this DAC refused a provisional clock switch to on the CURRENT connection
     * (cleared per connection). Wide never opens a refused chosen rate (it resolves Auto); the
     * Wide picker reads this to say so. Read on projection, as the Wide pair is.
     */
    val refusedProvisionalRatesHz: Set<Int> get() = usbConnectionManager.provisionalRejectedRates

    /**
     * The currently-attached USB device, or null if no device is known.
     * Non-null does NOT imply scan complete — use [hasDacConnected] for that.
     * Used by [com.voxmachinaaudio.player.service.PlaybackService.requestPlay]
     * to distinguish "no device" from "device known, scan in progress" for the
     * held-vow deferral predicate.
     */
    val currentDevice: android.hardware.usb.UsbDevice? get() = usbConnectionManager.currentDevice

    /** Seek to track-relative frame position. Translates to session-continuous domain via [trackOffsetFrames]. */
    fun seekTo(trackRelativeFrames: Long) {
        // §SC16: If pending transitions exist, cancel speculation and rebuild.
        if (queueEventBridge.pendingTransitionCount.get() > 0) {
            cancelSpeculation()
            dispatchQueueEvent(QueueEvent.RestartCurrentAtFrame(trackRelativeFrames))
            return
        }
        // Between the producer's crossing of a same-format gapless join and the consumer's commit, the next track's bytes already run through the live track's
        // one decimator and a seek cannot take them back. The cancel is REFUSED once the ticket has crossed (it is
        // decided under the ticket's monitor, so the seek is never forwarded to a pipeline that has crossed); the
        // current track restarts cold at the REQUESTED position. An uncrossed ticket is cancelled by this call, and so is a
        // plain deferred swap (in the same hold); the cancels below then find nothing staged.
        // The veto goes up FIRST: from here until the producer has applied this seek no ticket can
        // cross, so a ticket staged between this cancel and the seek reaching the producer cannot cross into a seek. A
        // ticket that crossed already keeps the restart-cold route below.
        val vetoStamp = queueEventBridge.vetoLiveDsdJoinForSeek()
        // The decision "a commit is in flight, or the cancel was refused" is ONE step under the commit exclusion
        // (the ordinary deferred swaps of every swappable included: between a commit's decision and the bridge's
        // pendingTransitionCount bookkeeping the early route above cannot see it).
        if (queueEventBridge.seekRequiresColdRestart()) {
            val rateHz = sessionLifecycleManager.activeSessionSpec?.sampleRateHz
            if (rateHz != null && rateHz > 0) {
                // Cancel unconditionally: restartCurrentColdAt cancels only when the count is above 0, and in
                // the commit window it is still 0 - the late commit callback would pass the epoch fence and advance to B.
                // With a count of 0 this rewinds nothing, bumps cancellationEpoch and fences that callback. The count it
                // re-reads is 0, so it does not cancel again.
                cancelSpeculation()
                restartCurrentColdAt(trackRelativeFrames * 1000L / rateHz, "Seek inside the join window")
                return
            }
            // No session rate to turn the frame into ms - restart at the FRAME, as §SC16 does.
            // Never a seek in place (A's frame would be applied to the next track's bytes). Pause is
            // preserved as restartCurrentColdAt does: the flag is snapshotted before the dispatch, and the session
            // lifecycle consumes it when the new session starts.
            Log.w(TAG, "Seek inside the commit window with no session rate - restarting at the frame")
            pendingStartPaused = sessionLifecycleManager.sessionPaused.value
            cancelSpeculation()
            sessionLifecycleManager.cancelAllPendingSwaps()
            dispatchQueueEvent(QueueEvent.RestartCurrentAtFrame(trackRelativeFrames))
            return
        }
        // §TR6: cancel pending drain-swap on seek. The prewarm latch re-arms only when the seek
        // lands outside the prewarm tail (PlaybackQueueCoordinator stay-latch reset); a seek that
        // lands inside the tail does not re-trigger it.
        sessionLifecycleManager.activeSwappableSource?.cancelPendingSwap()
        sessionLifecycleManager.activeSwappableByteSource?.cancelPendingSwap()
        sessionLifecycleManager.activeSwappableDsdByteSource?.cancelPendingSwap()
        // Stop any staged DSD pipeline whose swap is being cancelled by this seek.
        // Known: stopPendingStagedDsdPipeline() blocks Main for ≤500ms on the narrow
        // DSD-staged-swap path (same pre-existing pattern as SLM.executeStopSession /
        // executeInvalidateSession).
        queueEventBridge.stopPendingStagedDsdPipeline()
        activeSession?.seekTo(trackOffsetFrames + trackRelativeFrames, vetoStamp)
    }

    private val digitalVolumeDb: Float get() = gainController.digitalVolumeDb
    private val channelBalanceLeftDb: Float get() = gainController.channelBalanceLeftDb
    private val channelBalanceRightDb: Float get() = gainController.channelBalanceRightDb

    /**
     * The policy of the CURRENT session (a policy change takes effect at the next track): the
     * Iron Seal's captured structural policy; for a DSD session (no snapshot) the published regime's
     * policy; the live policy when no session exists (and, for a snapshot-less session, while the
     * published regime is not `Selected` - the per-track classify publishes after
     * `cleanupSessionState` has nulled the session, so this is the cold-start window; a scan-time
     * publish over a live DSD session is not closed here).
     */
    private val sessionFidelityPolicy: FidelityPolicy
        get() = activeClassificationInput?.structural?.fidelityPolicy
            ?: (if (activeSession != null) {
                (usbConnectionManager.currentRegimeSelection as? com.voxmachinaaudio.player.engine.regime.RegimeSelection.Selected)?.policy
            } else null)
            ?: activeFidelityPolicy

    /**
     * EFFECTIVE digital-volume state OF THE CURRENT SESSION: the stored toggle (updated by the
     * service from DataStore via [setDigitalVolumeEnabled]) masked by the SESSION's policy posture.
     * Under a software-volume-refusing session (`MODULATED_DSD`) this is `false` while the stored
     * preference is left untouched; a live policy change does not move it until the next track's
     * session is built. Delegates to the one derivation,
     * [GainController.digitalVolumeEffective]; every engine/service reader of "is software volume
     * engaged right now" (the rocker sink, the panel scale, the structural-stale detector)
     * consumes this.
     */
    val digitalVolumeEffective: Boolean get() = gainController.digitalVolumeEffective(sessionFidelityPolicy)

    /**
     * EFFECTIVE digital-volume state for the regime BEING ASSEMBLED: the capture lambdas of the
     * dispatcher and the queue bridge classify under the live policy at that instant, so the
     * policy being assembled is the live one. A creed session is therefore built with the volume
     * off, and a WIDE session built after leaving the creed with the volume as stored.
     */
    private val digitalVolumeEffectiveForAssembly: Boolean
        get() = gainController.digitalVolumeEffective(activeFidelityPolicy)

    // Exposed so PlaybackService can seed the heretical GainState at session construction
    // without importing engine.gain.GainController (Hard Seal — heretical/ must not import
    // engine.*, and PlaybackService mediates the boundary). All fields are @Volatile on
    // GainController — safe to read from the session-build IO thread.

    // The heretical gain stage is RG-only; DVC and balance are OS-level controls.

    /**
     * DVC toggle setter.
     *
     * On any genuine toggle (same-value writes rejected by the GainController no-op-guard):
     * 1. If no active session exists: update live gain state only; no rebuild dispatch.
     * 2. If the live state does not diverge from the session's captured DVC state: early return
     *    (toggle ON→ON or OFF→OFF relative to session truth; no rebuild needed).
     * 3. Otherwise: immediately dispatches [QueueEvent.RestartCurrentAtPositionMs] to rebuild at
     *    near-current position (with 500ms safety backtrack) with the new DVC state.
     *
     * The 500ms backtrack is a pessimistic bias toward harmless backward replay on the ordinary
     * mid-track path. Prewarm cancellation is routed through the coordinator's CancelPrewarm
     * command — do NOT call prewarmController.cancel() directly.
     */
    fun setDigitalVolumeEnabled(enabled: Boolean) {
        // No-op guard: same-value writes are rejected by GainController.setDigitalVolumeEnabled.
        if (!gainController.setDigitalVolumeEnabled(enabled)) return

        // Divergence check: no rebuild if live state already matches session truth.
        // Compares the EFFECTIVE value. A session whose policy refuses the software volume
        // (MODULATED_DSD) applies no gain whatever the stored flag says, so a stored-flag write
        // changes no gain in its stream and requests no rebuild - with or without an Iron Seal
        // snapshot (a native-DSD session carries none, so `sessionDvc` is null there and the
        // session's policy is the only truth to compare against).
        val sessionDvc = activeClassificationInput?.structural?.dvcEnabled
        val sessionRefusesSoftwareVolume = sessionFidelityPolicy.refusesSoftwareVolume()
        if (sessionRefusesSoftwareVolume || (sessionDvc != null && digitalVolumeEffective == sessionDvc)) {
            Log.i(TAG, "DVC toggle → $enabled (effective=$digitalVolumeEffective, sessionRefusesSoftwareVolume=$sessionRefusesSoftwareVolume): matches session truth, no rebuild")
            return
        }

        // Active-session guard: no rebuild dispatch when idle.
        val paced = activeSession as? com.voxmachinaaudio.player.engine.session.PacedStreamingSession
        if (paced == null) {
            Log.i(TAG, "DVC toggle → $enabled: no active session, live state updated only")
            return
        }

        requestRegimeRebuild(reason = "DVC toggle → $enabled")
    }

    /**
     * Cold-start rebuild of the active session at near-current audible position,
     * preserving pause state and cancelling pending drain-swaps. The rebuild
     * routes through `QueueEvent.RestartCurrentAtPositionMs` →
     * `PlaybackQueueCoordinator.handleRestartCurrentAtPositionMs` → `StopSession`
     * + `StartTrack(payload=null)`, forcing full session re-acquisition through
     * `SessionCreationDispatcher`. The dispatcher's
     * `maybeOverrideDsdSpecForDsp` re-reads `eqConfiguration?.enabled` live and
     * performs the EQ-aware DSD→PCM coercion when warranted.
     *
     * Callers, by KIND (no count is kept here: it rots as structural settings are added; every
     * caller threads its own `reason`):
     *  - the engine's own structural-config command: `setDigitalVolumeEnabled`, after its
     *    same-value / divergence / idle guards (`reason = "DVC toggle → $enabled"`);
     *  - the DSP apply paths of `PlaybackViewModel` (EQ, Convolver, Crossfeed, Auditory
     *    compensation), each on its `(isDsdTransport && !isBitPerfect)` branch
     *    (`reason = "<stage> apply on DSD transport"`);
     *  - the tempered stage's apply (`PlaybackViewModel.applyTemperedNow`, its DSD_REGIME_REBUILD
     *    route; `reason = "Tempered stage apply on a DSD source"`): it marks the stage clean before
     *    calling here and dirty again when this returns false;
     *  - the Artificer's Annex Strike fast-path in `MainActivity` (`reason = "Annex Strike → ..."`);
     *  - the modulator verdict handler `handleModulatorCostVerdict`: a
     *    certain cost starvation's step-down (`reason = "Modulator step-down to
     *    <rate>"`). It reaches here on the engine's command context (the hop in
     *    `runOnCommandContext`), the same context the engine-side command runs on, and only after
     *    its queue-generation guard.
     *
     * Returns whether the restart was dispatched: false only when no session spec is active (nothing is
     * dispatched), true otherwise. Only the tempered apply reads the result; every other caller ignores it.
     *
     * Visibility `internal`: `PlaybackViewModel` lives in a different
     * package; the helper is not part of the public engine surface.
     *
     * Honors: audible position via `pacing.trackDeployedFrames`,
     * not sink-write `framesEmitted`; pause preservation via
     * `pendingStartPaused`; drain-swap cancellation pre-dispatch;
     * idle short-circuit at the rate fetch; first-snapshot 0L fallback.
     */
    internal fun requestRegimeRebuild(reason: String): Boolean {
        // Snapshot AUDIBLE track-relative position with 500ms pessimistic backtrack.
        //
        // CRITICAL — read `pacing.trackDeployedFrames` from PacingDiagnostics, NOT
        // `paced.framesEmitted - trackOffsetFrames` directly. `framesEmitted` is the
        // sink-WRITE position (frames fed into the native reservoir); the audible
        // position lags by the reservoir/pipeline depth (~30-60s). The blessed track-relative AUDIBLE position is already computed
        // by SLM as `trackDeployedFrames = trackPositionFrames - pipelineDepthFrames`
        // (see PacingDiagnostics.kt:116). Reading raw `framesEmitted` here would seek
        // ~30-60s past where the user is hearing.
        //
        // First-snapshot window fallback: if
        // `pacing` is null (session is in the assembly window between session-create
        // and first pacing snapshot publication), fall back to 0ms rather than skip
        // the rebuild. The caller has already mutated live state (DVC site: gainController
        // at setDigitalVolumeEnabled; EQ-DSD site: eqConfiguration via updateEqConfiguration
        // before button-press); skipping the rebuild here would leave live state silently
        // diverged from session structural truth. Restart-from-0:00 is the honest
        // fallback — user is ~0-500ms into a track at most, barely audible.
        val rateHz = sessionLifecycleManager.activeSessionSpec?.sampleRateHz ?: return false
        val pacing = diagnosticsPublisher.diagnostics.value.pacing
        val rawMs = if (pacing != null) {
            pacing.trackDeployedFrames * 1000L / rateHz
        } else {
            0L  // first-snapshot window — restart at track start
        }
        val positionMs = (rawMs - 500L).coerceAtLeast(0L)
        return restartCurrentColdAt(positionMs, reason)
    }

    /**
     * The cold restart of the CURRENT track at its audible position now (for an edit inside the join
     * window): the audible track-relative position from the pacing diagnostics (0 in
     * the first-snapshot window), without the 500 ms backtrack [requestRegimeRebuild] applies. No session rate, no
     * restart. Wired to [QueueEventBridge.requestRestartCurrentCold].
     */
    internal fun restartCurrentColdAtCurrentPosition(reason: String) {
        val rateHz = sessionLifecycleManager.activeSessionSpec?.sampleRateHz
        if (rateHz == null) {
            Log.w(TAG, "$reason: no active session spec - the cold restart is not dispatched")
            return
        }
        val pacing = diagnosticsPublisher.diagnostics.value.pacing
        val positionMs = if (pacing != null) pacing.trackDeployedFrames * 1000L / rateHz else 0L
        restartCurrentColdAt(positionMs, reason)
    }

    /**
     * The cold restart of the CURRENT track at [positionMs] (the tail of [requestRegimeRebuild], shared with the seek
     * answer and [restartCurrentColdAtCurrentPosition]): preserves
     * pause, cancels speculation and pending swaps, and dispatches [QueueEvent.RestartCurrentAtPositionMs]. Returns true:
     * the restart is always dispatched (the result is [requestRegimeRebuild]'s tail).
     */
    internal fun restartCurrentColdAt(positionMs: Long, reason: String): Boolean {
        // Preserve pause state across rebuild.
        // DVC toggle is volume config, not transport — must not act as a play button on
        // a paused session. Snapshot wasPaused; SLM consumes the flag at session.start()
        // boundary and pauses the new session before the pacing loop's first iteration.
        val wasPaused = sessionLifecycleManager.sessionPaused.value
        pendingStartPaused = wasPaused

        Log.i(TAG, "$reason: dispatching RestartCurrentAtPositionMs($positionMs ms)")

        // Inside a commit window the pointer already names the committed track while
        // the outgoing one sounds (and the position above is the outgoing track's). Resolve against the audible track
        // first, exactly as seekTo does, so the rebuild restarts the track that sounds.
        if (queueEventBridge.pendingTransitionCount.get() > 0) cancelSpeculation()

        // Cancel pending drain-swaps before rebuild dispatch (matches seekTo precedent).
        sessionLifecycleManager.cancelAllPendingSwaps()

        // Dispatch immediate rebuild. CancelPrewarm is emitted first by the coordinator handler
        // (handleRestartCurrentAtPositionMs) — do NOT call prewarmController.cancel() here.
        dispatchQueueEvent(QueueEvent.RestartCurrentAtPositionMs(positionMs))
        return true
    }


    /** Seed RG scalar from newly-dispatched session's source metadata.
     *  Called from three thread contexts:
     *   - Main: setReplayGainEnabled toggle (symmetric live push in both directions).
     *   - IO: session assembly via SessionCreationDispatcher.onSessionMetaReady.
     *   - Pacing thread: drain-swap source advance via QueueEventBridge.commitCallback
     *     (§TR6(a) step 5, not applyBoundaryTransition).
     *  Thread-safe: all fields @Volatile; setReplayGain pushes the factor through the
     *  controller's split channel (`onNormalizationChanged` → PacedStreamingSession
     *  .setNativeNormalization, under the controller's own lock) — never through
     *  updateNativeGain / onGainChanged, which carry the lever pair alone at this site.
     *
     *  [suppressHardwareBoundary] — when `true`, suppresses the [onRgTrackBoundary] invoke
     *  for HARDWARE-RG. Set on the drain-swap path (§TR6(a)) so HARDWARE-RG fires at the
     *  §TR6(b) audible boundary via [onHardwareRgBoundary] / [QueueEventBridge.applyBoundaryTransition]
     *  (the T14 cut and the generation-stale discard dispatch through the same hook) instead. Cold-start paths leave this `false` (fire immediately).
     *
     *  DIGITAL normalization: the scalar written here
     *  reaches the wire only at the audible boundary too. On the drain-swap commit this runs
     *  inside the [GainController]'s staging bracket (`commitCallback` →
     *  `stageNormalizationAround`), so the write is STAGED natively on the boundary marker's
     *  own cursor and promoted byte-exact when the worker assembles that byte; up to the
     *  reservoir's depth (≤30 s) of the outgoing track is still in the reservoir at this
     *  instant and keeps its own factor. On the T14 path there is no bracket (the reservoir
     *  was flushed first) and the write is live: it lands after the cut's ack, so (off the skip-fade route, where the withdrawal's staged
     *  entry re-levels every byte from the cut) for the ack-to-seed interval the incoming track's first
     *  chunks play at the outgoing track's factor, and its give-back credit (carried by the same seed) begins with its factor, not with the
     *  tempered stage, which resets at the cut itself. */
    fun seedReplayGain(tags: ReplayGainTags?, isOpus: Boolean, suppressHardwareBoundary: Boolean = false) {
        cachedReplayGainTags = tags
        cachedIsOpus = isOpus
        val scalar = ReplayGainScalar.compute(replayGainEnabledLive, replayGainModeLive, tags, isOpus)
        gainController.setReplayGain(scalar)
        // On HARDWARE-RG, the FU baked-in offset is
        // stale at every track boundary because the PCM scalar push above does not reach
        // the wire. Invoke the service-installed callback so the HVC SET_CUR dispatcher
        // converges the FU to the new track's RG dB. Sink read directly from the
        // GainController StateFlow — single source of truth, no service-side cache.
        //
        // suppressHardwareBoundary=true on the drain-swap path: HARDWARE-RG fires at the
        // §TR6(b) audible boundary (QueueEventBridge.applyBoundaryTransition, the T14 cut and the
        // generation-stale discard → onHardwareRgBoundary)
        // instead of here (§TR6(a) causal-commit), matching reservoir depth. DIGITAL
        // normalization has the SAME reservoir concern (ApplyGain runs post-reservoir): the
        // setReplayGain above is a STAGED native write on the drain-swap path (inside the
        // controller's bracket, commitCallback → stageNormalizationAround) and lands at the
        // audible byte. Only the HVC SET_CUR
        // dispatch is gated here.
        if (gainController.rgSink.value == com.voxmachinaaudio.player.engine.gain.RgSink.HARDWARE) {
            if (!suppressHardwareBoundary) onRgTrackBoundary?.invoke()
        }
    }

    /**
     * Wire the DIGITAL normalization
     * factor's boundary hooks on [queueEventBridge] to the one owner of every
     * normalization write, [gainController]. Called once from `init` (Main) — the
     * assignments are here, not inline, so the wiring-presence test
     * (`PlaybackEngineTrueBoundaryStagingTest`) can run the REAL assignments on an
     * Unsafe-allocated engine: the hooks are null-safe `?.invoke` on the bridge, so a
     * dropped assignment would leave every test green and the feature inert (all LIVE).
     *
     *  - `stageNormalizationAround` — the §TR6(a) bracket (arm → seed → close under the
     *    controller's lock); returns the incoming track's display state for the
     *    `PendingTransition`; leaves the controller ARMED until the push.
     *  - `onNormalizationBoundaryPushed` — the §TR6(a) push landed (deque + count), or the
     *    commit threw before it: the controller's arm drops, the bridge's count carries
     *    the window from here.
     *  - `onNormalizationBoundaryReached` — §TR6(b), from `applyBoundaryTransition`
     *    (and `null` from the stale-generation discard).
     *  - `onNormalizationBoundaryCleared` — the marker-loss rule, from
     *    `cancelSpeculation` and the T14 site.
     */
    internal fun installNormalizationBoundaryHooks() {
        queueEventBridge.stageNormalizationAround = { seed -> gainController.stageBoundaryAround(seed) }
        queueEventBridge.onNormalizationBoundaryPushed = { gainController.boundaryPushed() }
        queueEventBridge.onNormalizationBoundaryReached = { captured -> gainController.onBoundaryReached(captured) }
        queueEventBridge.onNormalizationBoundaryCleared = { gainController.boundaryCleared() }
    }

    /**
     * The tempered publication's bridge hooks, delegates to
     * [temperedPublisher], installed from `init` and run for real by `TemperedWiringTest`.
     *  - `onTemperedSwapPrepared`: the sibling prefetch of the incoming row, fired beside normalisation's prepare hook
     *    at both prepare sites, in every normalisation mode (normalisation's hook and prefetch stay untouched).
     *  - `onTemperedJoin`: the join's publication, at `placeBoundary`'s entry and at the T14 cut.
     *  - `onTemperedBoundaryReached`: the display, at §TR6(b) from the transition's carry, and at once after a T14 cut.
     */
    internal fun installTemperedBoundaryHooks() {
        queueEventBridge.onTemperedSwapPrepared = { songId, swapLive -> temperedPublisher.prefetchForSwap(songId, swapLive) }
        queueEventBridge.onTemperedJoin = { songId -> temperedPublisher.publishAtJoin(songId) }
        queueEventBridge.onTemperedBoundaryReached = { resolution -> temperedPublisher.onBoundaryReached(resolution) }
        // A DSD successor's resolvability, for its prewarm's regime.
        queueEventBridge.onTemperedResolvableForPrewarm = { songId -> temperedPublisher.resolvableForPrewarm(songId) }
        // The live fidelity readout follows the stage the listener hears (the publisher calls this from the pacing
        // thread at a reset site, so the recompute, which takes the classification lock, runs on the engine scope).
        temperedPublisher.onDisplayedActiveChanged = { active ->
            dspChainManager.temperedStageActive = active
            scope.launch { runCatching { recomputeLiveFidelity() } }
        }
    }


    /**
     * Seed the measured-loudness scalar for the current track — the
     * [com.voxmachinaaudio.player.engine.gain.NormalizationSource.LOUDNESS] sibling
     * of [seedReplayGain]. Same thread-safety contract and same three call contexts
     * apply (IO session-assembly, via [SessionCreationDispatcher]'s
     * `onSessionSongIdReady`) — see [seedReplayGain]'s KDoc for the full enumeration.
     *
     * Invoked from production at
     * [SessionCreationDispatcher]'s `onSessionSongIdReady` call sites. It is
     * deliberately a SEPARATE method from [seedReplayGain] rather than a branch
     * folded into it — [seedReplayGain]'s existing three-thread-context wiring
     * (§TR6(a)/(b) boundary ordering, `suppressHardwareBoundary` semantics) is
     * load-bearing and delicate, so the RG seam is left untouched and the LOUDNESS
     * seam is added alongside it. The consent-gated writer calls this instead of
     * (never in addition to) [seedReplayGain] once
     * [gainController.normalizationSource] == LOUDNESS.
     *
     * @param selection The cold-cascade's own selection
     *   ([com.voxmachinaaudio.player.data.loudness.GainSourceCascade.Selection]) —
     *   this method trusts the caller to have already picked-once-and-held;
     *   it does not re-invoke the cascade itself.
     * @param suppressHardwareBoundary Mirrors [seedReplayGain]'s own parameter — see
     *   that method's KDoc for the §TR6(a)/(b) rationale, which applies identically here.
     * @param songId (required: a caller that has none passes 0L, the non-library sentinel) The track this selection is for: it names the level the controller holds, so a mid-track reset site
     *   re-credits only that track ([GainController.setLoudnessCredit]).
     * @param tempered The resolution the stage was handed for this track read INSIDE the
     *   controller's lock: a placement's own seed passes the resolution its join, cut or reset just returned (a T14 cut's seed lands after its ack, see `QueueEventBridge`); an async seed
     *   passes the publisher's carried pair for [songId], which is empty when that pair belongs to another song. Credit applies
     *   to a [com.voxmachinaaudio.player.data.loudness.GainSourceCascade.Selection.Measured] selection only; a SafeDuck or
     *   tag-bootstrap selection carries credit 0.
     */
    // internal (not public): its Selection parameter type is itself `internal`
    // (GainSourceCascade.Selection) — Kotlin forbids a public function exposing an
    // internal type in its signature. No production/cross-module caller needs public
    // visibility — the consent-gated writer lives in the same module and calls this
    // exactly as-is.
    internal fun seedLoudnessGain(
        selection: com.voxmachinaaudio.player.data.loudness.GainSourceCascade.Selection,
        suppressHardwareBoundary: Boolean = false,
        songId: Long,
        tempered: () -> com.voxmachinaaudio.player.data.loudness.TemperedResolution? = { null },
    ) {
        // ONE evaluation of the stage's resolution serves the pad and the credit as a pair, read inside the controller's lock; two reads of
        // `tempered()` could straddle a publish and pair one resolution's pad with another's credit.
        val resolved = lazy(LazyThreadSafetyMode.NONE) { tempered() }
        gainController.setLoudnessLevel(
            com.voxmachinaaudio.player.engine.gain.LoudnessLevel(
                songId = songId,
                wantDb = selection.wantDb,
                creditDb = 0f,
                ceilingDb = selection.ceilingDb,
                peakValid = selection.peakValid,
                creditable = selection is com.voxmachinaaudio.player.data.loudness.GainSourceCascade.Selection.Measured,
            ),
            margin = { com.voxmachinaaudio.player.engine.tempered.temperedCeilingMarginDb(resolved.value) },
            credit = { com.voxmachinaaudio.player.engine.tempered.temperedCreditDb(resolved.value) },
        )
        if (gainController.rgSink.value == com.voxmachinaaudio.player.engine.gain.RgSink.HARDWARE) {
            if (!suppressHardwareBoundary) onRgTrackBoundary?.invoke()
        }
    }

    /**
     * Mid-track reset sites: a seek, Apply Now's rewind (a seek) or the withdrawal of a stage
     * that failed to build re-resolves the stage, so the credit the playing track earns is re-derived at once from the
     * [resolution] the site just returned and written LIVE before the post-reset bytes ([GainController.setLoudnessCredit]). The
     * controller holds the track's want and ceiling; no DAO is read. A late tempered row (a cold start's read that missed its wait) is
     * credited here too, at the next reset site that promotes it (atReset); the async seeds do not credit it. A no-op unless the loudness
     * source is live and the held level is the published track's
     * and creditable. On HARDWARE the Feature Unit follows through the late-correction trigger, as the other late seeds do.
     */
    private fun returnTemperedCreditAtReset(resolution: com.voxmachinaaudio.player.data.loudness.TemperedResolution) {
        if (gainController.normalizationSource.value !=
            com.voxmachinaaudio.player.engine.gain.NormalizationSource.LOUDNESS
        ) {
            return
        }
        val songId = temperedPublisher.publishedSongId() ?: return
        val previousDb = gainController.loudnessDb
        if (!gainController.setLoudnessCredit(
                songId,
                com.voxmachinaaudio.player.engine.tempered.temperedCreditDb(resolution),
                com.voxmachinaaudio.player.engine.tempered.temperedCeilingMarginDb(resolution),
            )) return
        val changed = kotlin.math.abs(gainController.loudnessDb - previousDb) > 0.0001f
        if (changed && gainController.rgSink.value == com.voxmachinaaudio.player.engine.gain.RgSink.HARDWARE) {
            onLoudnessLateSeedCorrection?.invoke()
        }
    }

    /**
     * Prefetch the adopted track's stored measurement (if any) and run the cold cascade,
     * seeding the result into [gainController] via [seedLoudnessGain].
     *
     * Wired as [SessionCreationDispatcher]'s `onSessionSongIdReady` callback (called from
     * the SCD IO scope at the same 4 call sites as `onSessionMetaReady`, additively). Reads
     * [com.voxmachinaaudio.player.data.loudness.LoudnessMeasurementDao.findBySongId] —
     * the same DAC-independent, file-property lookup the cascade's tier-1
     * "Measured" selection consumes.
     *
     * **Guarded no-op unless [com.voxmachinaaudio.player.engine.gain.GainController.normalizationSource]
     * == LOUDNESS.** The DAO read and cascade computation are cheap and harmless
     * to run unconditionally, but [seedLoudnessGain] is only invoked when the selector is
     * actually LOUDNESS, so this method is a structural no-op for listeners who have not
     * opted into LOUDNESS. `songId == 0L` (the
     * [com.voxmachinaaudio.player.engine.workflow.OneFilePlaybackRequest.id] default for
     * non-library callers) short-circuits without a DAO query.
     *
     * Runs on [scope] (the engine's own [CoroutineScope], IO-dispatched by the caller's own
     * context) — a fire-and-forget launch, mirroring [com.voxmachinaaudio.player.engine.dsp.DspChainManager]'s
     * own IO-scope-launch pattern for session-adjacent async work. A slow or failed DAO read
     * never blocks session adoption; the cold cascade's SafeDuck/tag-bootstrap tiers
     * hold the floor while this prefetch is in flight or if it never completes.
     *
     * **DAO-throw safety.** The DAO read itself is wrapped in its own `try`/`catch` inside
     * [loudnessSelectionResolver]'s production implementation (see its own KDoc), which
     * returns `null` on a genuinely thrown exception. This method's own
     * `resolver(...) ?: return@launch` then falls through WITHOUT calling [seedLoudnessGain]
     * at all on that `null` — no partial seed, no crash, and the gain state is simply left
     * exactly as it was before this prefetch fired. A DAO failure is therefore
     * indistinguishable, gain-wise, from "no live caller ran yet".
     *
     * **Invalidates any outstanding drain-swap prepare for [songId].** A cold-start/session-build
     * re-seed is itself a consume, per
     * [com.voxmachinaaudio.player.engine.gain.DrainSwapLoudnessPendingCache]'s own
     * invalidation law: whatever THIS call seeds is the new truth for [songId], so any
     * [drainSwapLoudnessCache] entry left over from an abandoned drain-swap prepare for
     * the SAME songId must never be allowed to later overwrite it — removed
     * unconditionally, before the DAO read even begins.
     *
     * **Stale-landing re-check.** A SLOW resolve for measured track M could land
     * AFTER a subsequent 0L track's synchronous cascade seed (tag-bootstrap/SafeDuck) at
     * this method's own 0L bail, reinstating M's stale gain — with an unsuppressed HARDWARE
     * boundary dispatch — while the 0L stream audibly played. The async block therefore
     * carries the same land-time re-check discipline its two siblings do
     * ([reseedLoudnessGainForCurrentTrack]'s mid-hop re-check;
     * [prefetchLoudnessSelectionForDrainSwap]'s `shouldApplyBackstop`, a three-way
     * decision of token, current track and swap fence — of which this path mirrors
     * only the token and current-track checks; it has no swap-fence keep analogue,
     * since its songId is already the session's), as two independent checks in the
     * sibling backstop's own "neither alone sufficient" shape:
     *  1. **Generation token** ([loudnessPrefetchGeneration], captured post-bump at
     *     launch): bails if ANY later call to this method has run — including the 0L
     *     bail, which never launches a resolve of its own and is therefore invisible
     *     to a current-track check when the 0L stream is not queue-managed. This is
     *     the check that closes the M→0L interleave.
     *  2. **Current-track re-check** (`queueEventBridge.queueLock`):
     *     bails if the queue's current track is KNOWN and no longer [songId] —
     *     covering advances that never route through this method at all (drain-swap
     *     commits seed via [applyDrainSwapLoudnessCorrection], never bumping the
     *     generation). A `null` current track passes: [songId] here comes from the
     *     adopted session's own start request (the dispatcher's `launchSongId()`: the
     *     orchestrator's request id, or the bridge's StartTrack song id when no
     *     orchestrator exists), not the queue pointer, and a queue-absent one-file flow
     *     must not lose its legitimate seed.
     */
    private fun prefetchAndSeedLoudnessGain(songId: Long) {
        if (gainController.normalizationSource.value !=
            com.voxmachinaaudio.player.engine.gain.NormalizationSource.LOUDNESS
        ) {
            return
        }
        // Stale-landing re-check, part 1 of 2 (see this method's own
        // KDoc section): bump-and-capture the supersession token BEFORE either bail
        // below. The 0L bail MUST bump too — its synchronous cascade seed is exactly
        // what an older in-flight resolve may no longer overwrite.
        val myGeneration = loudnessPrefetchGeneration + 1
        loudnessPrefetchGeneration = myGeneration
        if (songId == 0L) {
            // Session-build half of the drain-swap case in applyDrainSwapLoudnessCorrection:
            // this track IS becoming current (onSessionSongIdReady) but has no
            // library row — the previous local track's measured gain must not
            // carry over, and the stream's OWN tags must level it exactly as
            // the drain-swap branch does. Timing verified: every
            // SessionCreationDispatcher site fires onSessionMetaReady (which
            // refreshes [cachedReplayGainTags] via seedReplayGain from this
            // stream's SourceMetadata.replayGain) immediately BEFORE this
            // callback, so the tags here are this track's own. The cascade's
            // Measured tier can never resolve (no library row — the
            // measurement wall stands); tag-bootstrap/SafeDuck tiers apply,
            // same as the local unmeasured fall-through. Boundary NOT
            // suppressed: this is the session-build seed site, mirroring
            // seedLoudnessGain's own default HARDWARE track-boundary dispatch.
            val selection = com.voxmachinaaudio.player.data.loudness.GainSourceCascade.select(
                measuredLufs = null,
                measuredTruePeakDbtp = null,
                sessionTags = cachedReplayGainTags,
            )
            seedLoudnessGain(selection, songId = 0L)
            return
        }
        // Consume: invalidate any abandoned drain-swap prepare for this songId — see
        // this method's own KDoc "Invalidates any outstanding drain-swap prepare" section.
        drainSwapLoudnessCache.consumeOnCommit(songId)
        val resolver = loudnessSelectionResolver ?: return
        scope.launch(Dispatchers.IO) {
            // The DAO read + cascade call live behind
            // [loudnessSelectionResolver] — see that property's KDoc for the null-contract this
            // call relies on: a `null` return here means the resolver was
            // absent OR its own DAO read genuinely threw (both fold to the
            // same "skip seeding" outcome); a
            // successful read — including a null/unmeasured row — always
            // resolves to a real Selection via the cascade's own
            // tag-bootstrap/SafeDuck tiers, never null.
            val selection = resolver(songId, cachedReplayGainTags) ?: return@launch
            // Stale-landing re-check, part 2 of 2 (see this method's
            // KDoc section for the two-check rationale and the M→0L interleave
            // check (a) closes).
            // (a) Generation: a LATER call to this method (including the 0L bail's
            //     synchronous cascade seed) supersedes this launch — discard silently.
            if (loudnessPrefetchGeneration != myGeneration) return@launch
            // (b) Current track: a queue advance that never routes
            //     through this method (drain-swap commit) has moved on — discard.
            //     null passes: songId is the SESSION's identity, not the queue's, and
            //     a queue-absent one-file flow must still receive its seed.
            val stillCurrent = synchronized(queueEventBridge.queueLock) {
                queueEventBridge.queueManager.currentTrack()?.id
            }
            if (stillCurrent != null && stillCurrent != songId) return@launch
            seedLoudnessGain(selection, songId = songId, tempered = { temperedPublisher.carriedResolution(songId) })
        }
    }

    /**
     * Drain-swap loudness PREFETCH. See
     * [com.voxmachinaaudio.player.engine.gain.DrainSwapLoudnessPendingCache]'s own
     * KDoc for the full counterexample this closes, the three-way backstop decision (token, current track, swap fence), and
     * the cap-eviction adjudication. Wired as [queueEventBridge]'s
     * `onDrainSwapSourcePrepared` callback, fired at swap-PREPARE time — well before the
     * eventual commit — so this async DAO read has maximal lead time to land BEFORE
     * [applyDrainSwapLoudnessCorrection] needs the value synchronously.
     *
     * **Prefetch-only — never applies (except the identity-guarded backstop below).**
     * Mints a fresh, unique token for THIS call (via [drainSwapLoudnessCache]'s own
     * `mintToken`) BEFORE launching the async read; the resolved selection is inserted
     * into [drainSwapLoudnessCache] tagged with that token once the DAO read completes. A
     * rapid stacked drain-swap sequence (A→B→C) calls this once per advance, minting a
     * distinct token each time — no ordering assumption between completions is needed,
     * because the eventual consumer checks token identity, not arrival order.
     *
     * Same DAO-throw-safety shape as [prefetchAndSeedLoudnessGain] — a thrown DAO
     * exception writes no new cache entry for this songId (never a partial/wrong
     * entry; it also drops any older prepare's kept entry, see below);
     * [applyDrainSwapLoudnessCorrection]'s cache-miss path (synchronous
     * tag-bootstrap/SafeDuck) is exactly what a "never prefetched" songId already falls
     * through to, so a failed prefetch is indistinguishable from "prefetch hadn't
     * landed yet" — never a distinguishable wrong-gain failure mode.
     *
     * **Caches ONLY [com.voxmachinaaudio.player.data.loudness.GainSourceCascade.Selection.Measured]
     * results.** [resolver] is called with
     * [cachedReplayGainTags] — the OUTGOING (currently-playing) track's decoded tags, since
     * this fires at swap-PREPARE time, before the incoming track's own tags have been
     * decoded/cached. A [Selection.Measured] result is correct regardless of whose tags were
     * passed (the store's measurement wins the cascade unconditionally, tags are never
     * consulted for that tier), so it is always safe to cache and later apply. A
     * [Selection.TagBootstrap] or [Selection.SafeDuck] result, by contrast, was resolved
     * using the WRONG track's tags (or the tag-absent floor evaluated against the wrong
     * track) — caching either would let a later commit apply an incoming, unmeasured
     * track's gain as if it were derived from ITS OWN tags, and the "picked once, held
     * for the play" discipline makes this WORSE than a one-off wrong read: the wrong value
     * would be held for the entire play. The commit-time cache-miss path in
     * [applyDrainSwapLoudnessCorrection] already resolves tier-2/3 correctly (it runs
     * AFTER `seedReplayGain` has refreshed [cachedReplayGainTags] to the INCOMING track's
     * own tags), so a prefetch that resolved to TagBootstrap/SafeDuck writes nothing (and drops
     * any older kept entry) — behaviorally identical to "prefetch hasn't landed," which is
     * already a fully supported, correctly-handled state.
     *
     * **The swap fence.** A natural gapless advance defers the
     * queue pointer to the commit, so when the resolve lands the prepared [songId] is
     * NOT yet the current track (the outgoing track still is). The backstop decision
     * therefore reads [swapLive] — the prepare's own cancellation fence, supplied by the
     * bridge at the prepare site — at the same decision as the current-track read, and
     * `shouldApplyBackstop` keeps the entry for a live, not-yet-current swap (so the
     * commit's [applyDrainSwapLoudnessCorrection] consumes it) rather than discarding it.
     * A cancelled swap, or a track that is neither current nor the live swap's target,
     * still discards. [swapLive] means "this swap has not been cancelled", not "this swap
     * is still pending": a completed swap's fence stays true.
     *
     * **A null or non-Measured resolve removes an older kept entry.** Besides writing
     * nothing, such a resolve calls `discardSupersededBy`, dropping any entry an EARLIER
     * prepare of the same song kept (a deleted or never-made measurement, or a failed
     * read, must not let the stale measurement win at the commit); a newer prepare's entry
     * is never touched.
     *
     * @param songId The PREPARING (not-yet-committed) track's identity —
     *   [com.voxmachinaaudio.player.engine.workflow.OneFilePlaybackRequest.id] at the
     *   swap-prepare call sites (`command.toTrack.id` / `command.request.id` in
     *   [QueueEventBridge.executeQueueImmediateCutSwap] / `.executeQueueSwapSource`).
     * @param swapLive True while the swap that fired this prepare has not been cancelled
     *   (not "still pending": a completed swap's fence stays true); read once, at the
     *   backstop decision.
     */
    private fun prefetchLoudnessSelectionForDrainSwap(songId: Long, swapLive: () -> Boolean) {
        if (gainController.normalizationSource.value !=
            com.voxmachinaaudio.player.engine.gain.NormalizationSource.LOUDNESS
        ) {
            return
        }
        // Deliberately NO seed of any kind
        // here, alone among the 0L-aware loudness sites: this fires at
        // swap-PREPARE time, while the OUTGOING track is still audibly current.
        // Seeding now would clobber the still-playing track's own gain
        // mid-play. The incoming 0L track's cascade seed (tag-bootstrap/
        // SafeDuck) belongs to the moment it actually becomes current:
        // applyDrainSwapLoudnessCorrection at §TR6(a) commit, where 0L flows
        // through the same path as local (no cache entry can exist for it).
        if (songId == 0L) return
        // Mint the instance token synchronously, at PREPARE time — this is what
        // distinguishes THIS prepare call from any other (past or future) targeting the
        // same songId (see DrainSwapLoudnessPendingCache's own KDoc).
        val myToken = drainSwapLoudnessCache.mintToken()
        val resolver = loudnessSelectionResolver
        if (resolver == null) {
            // No resolver wired yet — same "never seeds" degenerate as
            // prefetchAndSeedLoudnessGain's own early return; no cache entry
            // is written, commit-time apply falls to its own synchronous
            // tag-bootstrap/SafeDuck fallback (this method's own KDoc,
            // "Cache miss" branch).
            return
        }
        scope.launch(Dispatchers.IO) {
            // The DAO read + cascade call live behind
            // [loudnessSelectionResolver] — see that property's KDoc. A `null` return here means the
            // resolver's own DAO read genuinely threw (its implementation
            // already logs the failure): no cache entry is written, the
            // commit-time apply's own cache-miss path (synchronous
            // tag-bootstrap/SafeDuck) covers it. A successful read —
            // including a null/unmeasured row — always resolves to a real
            // Selection via the cascade, never null.
            //
            // [cachedReplayGainTags] here is the OUTGOING
            // track's tags (this call fires at PREPARE time, before the incoming track's
            // own tags are decoded/cached). Only a Measured result is tag-independent and
            // therefore safe to cache/apply for a DIFFERENT track than the one whose tags
            // were passed — see this method's own KDoc "Caches ONLY Measured results"
            // section. A TagBootstrap/SafeDuck result would have been resolved against the
            // wrong track's tags; caching it would let a later commit apply an incoming
            // unmeasured track's gain that was never actually derived from ITS OWN tags,
            // held for the whole play. Write nothing in that case (beyond dropping an older prepare's kept
            // entry) — behaviorally identical to "prefetch hasn't landed yet," already correctly handled by
            // applyDrainSwapLoudnessCorrection's own cache-miss path (which resolves
            // tier-2/3 AFTER cachedReplayGainTags has been refreshed to the incoming
            // track's own tags via that same commit's seedReplayGain call).
            val selection = resolver(songId, cachedReplayGainTags)
            if (selection !is com.voxmachinaaudio.player.data.loudness.GainSourceCascade.Selection.Measured) {
                // Null (failed read) or non-Measured (no measurement now): stale truth must not
                // win — drop any entry an EARLIER prepare kept for this song (never a newer one).
                drainSwapLoudnessCache.discardSupersededBy(songId, myToken)
                return@launch
            }

            drainSwapLoudnessCache.insertWithEviction(
                songId,
                com.voxmachinaaudio.player.engine.gain.DrainSwapLoudnessPendingCache.PendingEntry(myToken, selection),
            )

            // Backstop correction, instance-token-guarded — delegates the accept/discard decision to
            // DrainSwapLoudnessPendingCache.shouldApplyBackstop (see that method's own KDoc
            // for the three-way decision: token identity, live-current-track, and the
            // swap fence that keeps an entry for a live swap whose target is not yet
            // current). The fence is read at the same decision as the current-track read, just after the single queueLock hold.
            val currentTrackSongId = synchronized(queueEventBridge.queueLock) {
                queueEventBridge.queueManager.currentTrack()?.id
            }
            val swapStillPending = swapLive()
            if (!drainSwapLoudnessCache.shouldApplyBackstop(myToken, songId, currentTrackSongId, swapStillPending)) {
                // Not applied now: superseded (committed already, invalidated by a cold-start
                // re-seed, raced by a second concurrent prepare, evicted by the cap, or the
                // track has since moved on and the swap is no longer live — those discard), or
                // KEPT for a live swap whose target is not yet current (the commit consumes it).
                return@launch
            }
            val previousDb = gainController.loudnessDb
            seedLoudnessGain(selection, suppressHardwareBoundary = true, songId = songId, tempered = { temperedPublisher.carriedResolution(songId) })
            // Fire the loudness-late-seed HVC resync ONLY when the correction actually
            // changed the applied value AND HARDWARE is the live sink (mirrors
            // seedLoudnessGain's own onRgTrackBoundary condition, but under a distinct
            // reason string so the HVC dispatch log can tell an ordinary track-boundary
            // resync apart from a late self-heal correction).
            val changed = kotlin.math.abs(gainController.loudnessDb - previousDb) > 0.0001f
            if (changed && gainController.rgSink.value == com.voxmachinaaudio.player.engine.gain.RgSink.HARDWARE) {
                onLoudnessLateSeedCorrection?.invoke()
            }
        }
    }

    /**
     * Immediate mid-track reseed of the digital loudness scalar on flip-to-LOUDNESS.
     *
     * **The gap this closes.** [prefetchAndSeedLoudnessGain] only ever fires at track-load
     * (`onSessionSongIdReady`), so flipping [gainController]'s
     * [com.voxmachinaaudio.player.engine.gain.GainController.normalizationSource] to
     * [com.voxmachinaaudio.player.engine.gain.NormalizationSource.LOUDNESS] mid-track left
     * [gainController.loudnessLinear][com.voxmachinaaudio.player.engine.gain.GainController.loudnessDb]
     * stale (unity, or whatever the prior track's measurement left behind) until the NEXT
     * track boundary re-seeded it. This method is the flip-time trigger — wired beside
     * `requestHereticalGainRefresh()` in `PlaybackService`'s `normalizationSourceFlow`
     * collector — that reseeds immediately instead of waiting for a boundary that may never
     * come this session.
     *
     * **Gated on LOUDNESS.** The `normalizationSource != LOUDNESS` gate below means this
     * method is a structural no-op unless LOUDNESS is the live source — it never fires the
     * seed under REPLAYGAIN/NONE, so it can never race or double-apply against
     * `seedReplayGain`'s own seed (the same gate [prefetchAndSeedLoudnessGain] itself
     * enforces).
     *
     * **Mirrors the drain-swap backstop (see
     * [prefetchLoudnessSelectionForDrainSwap]'s backstop tail; the swap-fence keep branch
     * has no analogue here, a flip-time reseed targets only the current track).** Same
     * `synchronized(queueEventBridge.queueLock)` current-track read, same
     * `drainSwapLoudnessCache.consumeOnCommit` invalidation, same `previousDb`/`changed`
     * change-detected late correction via [onLoudnessLateSeedCorrection], same
     * `suppressHardwareBoundary = true` seed (so the collector's own synchronous
     * `dispatchHvcResyncCoalesced("normalization-source-toggle")` is the only ORDINARY
     * boundary dispatch — this reseed's own correction is a distinct, later, change-detected
     * one under a separate reason string).
     *
     * **Mid-hop re-check.** Completing the mirror of the drain-swap backstop's own
     * `shouldApplyBackstop` guard: after the resolver lands on the IO hop and BEFORE
     * [seedLoudnessGain], the current track is re-read under `queueEventBridge.queueLock`. If
     * it no longer equals the songId captured at flip time, the seed is SKIPPED — a natural
     * track boundary landed inside the IO hop and that boundary's own seed owns the result,
     * never this stale flip-time capture.
     */
    internal fun reseedLoudnessGainForCurrentTrack() {
        if (gainController.normalizationSource.value !=
            com.voxmachinaaudio.player.engine.gain.NormalizationSource.LOUDNESS
        ) {
            return
        }
        val songId = synchronized(queueEventBridge.queueLock) {
            queueEventBridge.queueManager.currentTrack()?.id
        } ?: return
        if (songId == 0L) {
            // Third 0L site (joining prefetchAndSeedLoudnessGain's bail and the
            // drain-swap commit path): the CURRENT track is the 0L non-library
            // sentinel — whatever loudnessLinear holds is a prior local
            // track's stale seed, and flipping to LOUDNESS must re-level from
            // THIS track's own tags via the cascade, never audibly apply the
            // carry-over and never park a tagless stream at unity while its
            // local siblings duck. The Measured tier can never resolve (no
            // library row — the measurement wall stands); tag-bootstrap/
            // SafeDuck tiers apply, same as the local unmeasured
            // fall-through. suppressHardwareBoundary=true: the seed itself
            // must not mint an ordinary track-boundary dispatch — but note
            // the ORDERING: the
            // normalizationSourceFlow collector's own synchronous
            // dispatchHvcResyncCoalesced("normalization-source-toggle") has
            // ALREADY fired before this method runs, reading the PRE-seed
            // (stale) loudnessDb. A suppressed seed alone would therefore
            // leave the hardware FU holding the prior track's dB indefinitely.
            // The change-detected late correction below is what converges it —
            // the exact idiom the non-0L branch's async tail already carries:
            // onLoudnessLateSeedCorrection mints a LATER-generation
            // dispatchHvcResyncCoalesced("loudness-late-seed") that wins the
            // collector's coalescing gate (see PlaybackService's ORDERING
            // CONTRACT comment at the collector). KEEP IN LOCKSTEP with the
            // non-0L tail below: same 0.0001f change-epsilon, same
            // rgSink == HARDWARE gate.
            val selection = com.voxmachinaaudio.player.data.loudness.GainSourceCascade.select(
                measuredLufs = null,
                measuredTruePeakDbtp = null,
                sessionTags = cachedReplayGainTags,
            )
            val previousDb = gainController.loudnessDb
            seedLoudnessGain(selection, suppressHardwareBoundary = true, songId = 0L)
            val changed = kotlin.math.abs(gainController.loudnessDb - previousDb) > 0.0001f
            if (changed && gainController.rgSink.value == com.voxmachinaaudio.player.engine.gain.RgSink.HARDWARE) {
                onLoudnessLateSeedCorrection?.invoke()
            }
            return
        }
        val resolver = loudnessSelectionResolver ?: return
        drainSwapLoudnessCache.consumeOnCommit(songId)
        scope.launch(Dispatchers.IO) {
            val selection = resolver(songId, cachedReplayGainTags) ?: return@launch
            val stillCurrent = synchronized(queueEventBridge.queueLock) {
                queueEventBridge.queueManager.currentTrack()?.id
            }
            if (stillCurrent != songId) return@launch
            // MIRROR of the drain-swap backstop tail in prefetchLoudnessSelectionForDrainSwap
            // (the seed-suppressed + change-detected + HARDWARE-gated onLoudnessLateSeedCorrection
            // block). Deliberately NOT factored into a shared helper — the two paths stay
            // separate to keep the shipped drain-swap code untouched. KEEP IN LOCKSTEP: the
            // 0.0001f change-epsilon and the rgSink == HARDWARE gate must match that sibling; a
            // change to one MUST be made to the other, or the FU-correction contract silently
            // diverges between the flip path and the drain-swap path.
            val previousDb = gainController.loudnessDb
            seedLoudnessGain(selection, suppressHardwareBoundary = true, songId = songId, tempered = { temperedPublisher.carriedResolution(songId) })
            val changed = kotlin.math.abs(gainController.loudnessDb - previousDb) > 0.0001f
            if (changed && gainController.rgSink.value == com.voxmachinaaudio.player.engine.gain.RgSink.HARDWARE) {
                onLoudnessLateSeedCorrection?.invoke()
            }
        }
    }

    /**
     * Drain-swap loudness APPLY. Wired as [queueEventBridge]'s `onDrainSwapSourceAdvanced`
     * callback, additively alongside `seedReplayGain`, at the SAME §TR6(a) commit point.
     *
     * **Synchronous application from a songId-keyed, instance-token-guarded pending cache,
     * populated ahead of time.** An async fire-and-forget DAO read at commit time would be
     * unsound: (i) `currentGeneration` never advances on a natural TRANSPORT_CYCLE drain-swap, so a
     * generation guard protects nothing for consecutive natural advances and A's slow async seed
     * could land after C's; (ii) [QueueEventBridge.commitCallback] reads `getReplayGainDbForHvc()`
     * SYNCHRONOUSLY immediately after the seed launches — under LOUDNESS+HARDWARE
     * the HVC boundary would freeze track A's dB for track B on EVERY swap, never self-healing.
     *
     * [prefetchLoudnessSelectionForDrainSwap]
     * (wired to `onDrainSwapSourcePrepared`, fired at swap-PREPARE time) resolves the
     * advancing track's [com.voxmachinaaudio.player.data.loudness.GainSourceCascade.Selection]
     * into [drainSwapLoudnessCache] WITHOUT applying, tagged with a unique
     * [com.voxmachinaaudio.player.engine.gain.DrainSwapLoudnessPendingCache.PendingEntry.token]
     * minted at that prepare call. THIS method — called SYNCHRONOUSLY on the pacing
     * thread from inside `commitCallback`, strictly BEFORE that callback's own
     * `getReplayGainDbForHvc()` capture — unconditionally REMOVES whatever entry (if any)
     * is present for [songId] via [drainSwapLoudnessCache]'s own `consumeOnCommit` (a
     * commit is itself a consume, per that class's own invalidation law, regardless of
     * whether the removed entry's token is even the one this specific commit "belongs
     * to" — any pending entry for this songId is, by definition, now superseded the
     * instant this songId commits):
     *  - **Cache hit** (the common case — prepare-time lead is normally ample; the
     *    prefetch's backstop KEEPS the entry for a live swap whose target is not yet
     *    current, so a natural advance's entry is still present here): applies
     *    the removed entry's selection immediately via [seedLoudnessGain].
     *  - **Cache miss** (prefetch has not yet landed, or was never triggered): resolves
     *    SYNCHRONOUSLY — no DAO read, no blocking — via
     *    [com.voxmachinaaudio.player.data.loudness.GainSourceCascade.select] with
     *    `measuredLufs = null`, using [cachedReplayGainTags] (already in hand from this
     *    same commit's `seedReplayGain` call moments earlier) for the tag-bootstrap tier,
     *    falling through to SafeDuck if no tag exists either (floor: correct
     *    value class for THIS track, never a stale prior track's value). The async
     *    prefetch, if it later lands, self-corrects via
     *    [prefetchLoudnessSelectionForDrainSwap]'s own token-guarded backstop: a read
     *    that lands after this commit inserts its entry, finds the pointer at [songId],
     *    and applies it live as the self-heal; a read whose entry this method already
     *    removed (or that a later prepare/consume replaced) finds its token no longer
     *    live and discards itself rather than re-applying.
     *
     * Identity-keyed by songId for lookup, instance-token-guarded for the backstop's own
     * staleness check: songId equality alone is exact and requires no monotonic
     * counter to have advanced at all, but it cannot distinguish an abandoned prepare from a
     * legitimate later re-visit of the same songId, which is exactly what the token adds
     * (see [com.voxmachinaaudio.player.engine.gain.DrainSwapLoudnessPendingCache]'s
     * own KDoc for the counterexample and the second required check the token alone
     * does not cover).
     * [com.voxmachinaaudio.player.engine.queue.PlaybackQueueCoordinator.currentGeneration]
     * is NEVER read or written anywhere in this drain-swap loudness path (load-bearing for
     * MediaSync elsewhere).
     *
     * @param songId The advancing (now-committing) track's identity —
     *   [com.voxmachinaaudio.player.engine.workflow.OneFilePlaybackRequest.id]
     *   (`command.toTrack.id` / `pendingRequest.id` at the two [QueueEventBridge] commit
     *   sites — [SourceMetadata][com.voxmachinaaudio.player.audio.diagnostics.SourceMetadata]
     *   itself carries no songId, which is why this is a second parameter on the widened
     *   callback rather than derived from the existing one).
     * @param tempered The resolution the placement's join (or the T14 cut) just returned for [songId],
     *   or null when the publication failed: the credit is then 0.
     */
    private fun applyDrainSwapLoudnessCorrection(
        songId: Long,
        tempered: com.voxmachinaaudio.player.data.loudness.TemperedResolution?,
    ) {
        if (gainController.normalizationSource.value !=
            com.voxmachinaaudio.player.engine.gain.NormalizationSource.LOUDNESS
        ) {
            return
        }
        // 0L (network) tracks flow through the same path as local: no cache
        // entry can exist for them (the only insertion site bails on 0L, so
        // consumeOnCommit(0L) is a harmless no-op), the cascade's Measured
        // tier can never resolve (no library row), tags level and tagless
        // takes SafeDuck — identical to a local unmeasured track.
        //
        // Consume: unconditionally remove whatever entry is pending for this songId,
        // regardless of its token — a commit for this songId supersedes ANY outstanding
        // prepare for it (DrainSwapLoudnessPendingCache's own invalidation law).
        val cachedEntry = drainSwapLoudnessCache.consumeOnCommit(songId)
        val selection = cachedEntry?.selection ?: com.voxmachinaaudio.player.data.loudness.GainSourceCascade.select(
            measuredLufs = null,
            measuredTruePeakDbtp = null,
            sessionTags = cachedReplayGainTags,
        )
        // suppressHardwareBoundary=true — mirrors seedReplayGain's own §TR6(a)/(b)
        // ordering: HARDWARE-RG/LOUDNESS fires at the §TR6(b) audible boundary (or the T14 cut /
        // generation-stale discard) via onHardwareRgBoundary, not here at §TR6(a) causal-commit.
        seedLoudnessGain(selection, suppressHardwareBoundary = true, songId = songId, tempered = { tempered })
    }

    /** Live mode change — no session rebuild. Mirrors setDigitalVolumeDb: immediate scalar
     *  recomputation from cached tags and native push. */
    fun setReplayGainMode(mode: ReplayGainMode) {
        replayGainModeLive = mode
        val scalar = ReplayGainScalar.compute(replayGainEnabledLive, mode, cachedReplayGainTags, cachedIsOpus)
        gainController.setReplayGain(scalar)
    }

    /** Enable/disable ReplayGain toggle — applies the resulting scalar live in both directions.
     *
     * Unlike DVC's [setDigitalVolumeEnabled] (which is session-gated via the dvcEnabled() lambda
     * in computeLinearGain), RG has no session-structural gate in computeLinearGain — replayGainLinear
     * is always multiplied when dvcActive. Both directions therefore push a scalar live via
     * [seedReplayGain]:
     *
     *  - Disabling → scalar = 1.0f (returns unity; RG effectively off immediately).
     *  - Enabling  → scalar = ReplayGainScalar.compute(enabled=true, mode, cachedTags, cachedIsOpus)
     *                (applies the correct tag-derived scalar to the current track immediately).
     *
     * Symmetric with [setReplayGainMode]. The structural divergence check still marks
     * structuralConfigStale if the toggle diverges from session truth (for classifier/fidelity
     * reconciliation at next rebuild); the audible effect does NOT wait for the rebuild. */
    fun setReplayGainEnabled(enabled: Boolean) {
        if (replayGainEnabledLive == enabled) return
        replayGainEnabledLive = enabled
        // Both directions push live — seedReplayGain reads replayGainEnabledLive and computes the
        // correct scalar for the new state (1.0f on disable, tag-derived value on enable).
        seedReplayGain(cachedReplayGainTags, cachedIsOpus)
        // Structural divergence check: if the live RG-enabled flag diverges from the
        // session-captured value, mark structural-config-stale via direct write.
        val sessionRg = activeClassificationInput?.structural?.replayGainEnabled ?: false
        if (enabled != sessionRg) {
            queueEventBridge.queueCoordinator.structuralConfigStale = true
            Log.i(TAG, "RG enable toggle → $enabled: session=$sessionRg (stale)")
        }
    }

    /** DSD transport override for the connected DAC. Default Auto preserves prior behavior. */
    @Volatile var dsdTransportOverrideLive: com.voxmachinaaudio.player.audio.device.DsdTransportOverride =
        com.voxmachinaaudio.player.audio.device.DsdTransportOverride.DEFAULT

    /** Session-captured override. Set at session assembly by SessionCreationDispatcher. NOT the live override.
     *  Used by [setDsdTransportOverride] to compute the `structuralConfigStale` axis. */
    @Volatile var sessionDsdTransportOverride: com.voxmachinaaudio.player.audio.device.DsdTransportOverride =
        com.voxmachinaaudio.player.audio.device.DsdTransportOverride.DEFAULT
        internal set

    /** The BassPrint notch a DSD payload's regime was decided at, captured at session assembly beside
     *  [sessionDsdTransportOverride] (0 included); null for a PCM payload. No reset site writes it. */
    @Volatile var sessionTemperedRegimeNotch: Int? = null
        private set

    /** DSD transport override setter. Live setter → [markStructuralConfigStaleIfDiverged] →
     *  next-track deferral via structural-config-stale (DETECTOR pattern).
     *
     *  Under a policy that does not honour the override (WIDE, BIT_PERFECT, MODULATED_DSD) it cannot act, so an
     *  edit there cancels no pending swap and cycles no transport; only SOURCE_MATCHING acts on an edit
     *  ([dsdOverrideEditActs] compares effective values under every policy). The stored value is always recorded. */
    fun setDsdTransportOverride(override: com.voxmachinaaudio.player.audio.device.DsdTransportOverride) {
        if (override == dsdTransportOverrideLive) return
        val previous = dsdTransportOverrideLive
        dsdTransportOverrideLive = override
        Log.i(TAG, "DSD override → $override (session=$sessionDsdTransportOverride)")
        if (dsdOverrideEditActs(activeFidelityPolicy, previous, override)) {
            sessionLifecycleManager.cancelAllPendingSwaps()
        }
        markStructuralConfigStaleIfDiverged()
        // A transport-override change - recompute and republish the Passage config.
        queueEventBridge.publishPassageConfig("transport")
    }


    /** The natural crossfade length L, whole seconds, 0-[PassageConfig.MAX_TRANSITION_SECONDS]. Default 0 (Seamless). */
    @Volatile internal var transitionSecondsLive: Int = 0
        private set

    /** The skip crossfade length S, whole seconds, 0-[PassageConfig.MAX_SKIP_SECONDS]. Default 0 (Seamless). */
    @Volatile internal var skipSecondsLive: Int = 0
        private set

    /** The Android path's side of a shuffle arranged by tempo. Assigned by [PlaybackService]. */
    @Volatile internal var laneShuffle: com.voxmachinaaudio.player.engine.queue.LaneShuffle? = null

    /**
     * Set the two Passage slider lengths, in whole seconds, each clamped to its range (0-12 and 0-3), and
     * republish the Passage config. Seeded at process start from
     * [com.voxmachinaaudio.player.persistence.TransitionPreferenceStore]'s one-shot readers by
     * `PlaybackService.onCreate`; written by the settings surface in the same gesture as the store.
     * A change never touches a running Passage: a host already holding keeps its length (T11, Law T4).
     * Inert off Wide: the republish reads the session's policy first and stores NONE.
     */
    fun setPassageSliders(transitionSeconds: Int, skipSeconds: Int) {
        // Both stores and the republish under the publish monitor (re-entrant): no publisher reads between
        // the two stores, and the last writer is the latest reader.
        queueEventBridge.underPassagePublishLock {
            transitionSecondsLive = transitionSeconds.coerceIn(0, PassageConfig.MAX_TRANSITION_SECONDS)
            skipSecondsLive = skipSeconds.coerceIn(0, PassageConfig.MAX_SKIP_SECONDS)
            queueEventBridge.publishPassageConfig("slider")
        }
    }


    /**
     * The listener's STORED target DSD rate for the `MODULATED_DSD` creed; null = UNSET (the listener has
     * never chosen one: the derivation resolves it to the connected DAC's lowest rate and the
     * first explicit selection sets the store). The Engine NEVER lowers it: a step-down is the Engine-held
     * [modulatedTargetDsdRateCap] beside it, a lesser DAC is a derived clamp, and every reader of "the rate
     * that applies" asks [modulatedTargetDsdRateEffective]. Read under any other policy it is inert - the
     * divergence clause fires only while the creed is current (a rate write under BIT_PERFECT, SOURCE_MATCHING or WIDE can
     * never force a transport cycle).
     */
    @Volatile var modulatedTargetDsdRateLive: DsdRate? = null
        private set

    /** Session-captured EFFECTIVE target rate (null = none applied: no DAC rate could carry the stored
     *  choice). Written at session assembly by SessionCreationDispatcher (mirrors
     *  [sessionDsdTransportOverride]). NOT the live rate. */
    @Volatile var sessionModulatedTargetDsdRate: DsdRate? = null
        internal set

    /**
     * The source rate (Hz) the session's target rate was derived for, or null when none was known. The
     * divergence detector derives the effective rate for THIS source so it compares like with like (the
     * effective rate depends on the source: see [modulatedTargetDsdRateEffective]).
     */
    @Volatile var sessionModulatedSourceRateHz: Int? = null
        internal set

    /**
     * The Engine-held step-down CAP on the creed's target rate: set
     * when the modulator is CERTAINLY the cause of a starving transport. In memory only, never persisted
     * (a process restart clears it); CONNECTION-scoped (the USB connection reset clears it beside the
     * provisional rate rejections, a different DAC starts clean); cleared by [clearModulatedRateCap], the
     * one door the picker dropdown's SELECTION event calls, and by a stored-rate change
     * ([setModulatedTargetDsdRate]). The stored rate ([modulatedTargetDsdRateLive]) stays byte-identical:
     * the Engine never lowers a persisted user value. Published on the diagnostics
     * (`modulatedRateCap`); read through [modulatedTargetDsdRateEffective], the one derivation.
     */
    @Volatile var modulatedTargetDsdRateCap: DsdRate? = null
        private set

    /**
     * The EFFECTIVE target rate for a source of [sourceRateHz] (null = unknown): the lower, by bit rate,
     * of the stored choice and the cap - lifted to the lowest admissible rate when that one cannot carry
     * THIS source (a cap relieves a stall; it never turns one into a skip). See
     * [com.voxmachinaaudio.player.engine.regime.effectiveModulatedRate]. EVERY reader of "the rate
     * that applies" reads this - the classifier call sites (through the dispatcher's and the bridge's
     * lambdas), the session capture, the latch-clear predicate and [markStructuralConfigStaleIfDiverged]
     * - so they cannot disagree; the picker's dropdown shows the same derivation (source-less) and
     * confesses the cap and the DAC clamp. Null when the connected DAC can carry no rate at or below the
     * stored choice (or none is attached): the classifier then refuses the track typed (E36).
     */
    fun modulatedTargetDsdRateEffective(sourceRateHz: Int?): DsdRate? =
        com.voxmachinaaudio.player.engine.regime.effectiveModulatedRate(
            modulatedTargetDsdRateLive,
            modulatedTargetDsdRateCap,
            usbConnectionManager.currentDsdProfile,
            sourceRateHz,
        )

    /** Publishes the stored rate and the cap (the diagnostics' `modulatedStoredRate` / `modulatedRateCap`). */
    private fun publishModulatedRates() {
        diagnosticsPublisher.updateModulatedRates(modulatedTargetDsdRateLive, modulatedTargetDsdRateCap)
    }

    /**
     * Target-rate setter. Live setter -> [markStructuralConfigStaleIfDiverged] -> next-boundary
     * TRANSPORT_CYCLE (DETECTOR pattern), exactly as [setDsdTransportOverride].
     *
     * A DIFFERENT stored rate is an explicit re-selection and CLEARS the step-down cap (intent supersedes
     * the Engine's hold). An identical value carries no intent: the service's collector maps every
     * DataStore emission to this call, so an unrelated preference write re-delivers the stored rate and
     * must not lift a cap the Engine placed for a reason. (Re-selecting the SAME rate is intent too, but it
     * is not visible here: that is [clearModulatedRateCap]'s door, wired from the picker's SELECTION event by
     * `PlaybackService.selectModulatedTargetDsdRate`.) [rate] null = the store is unset.
     *
     * Staged next-track swaps are cancelled ONLY when the EFFECTIVE rate (the DAC leg and the cap included)
     * actually changes: a stored write that resolves to the rate already in force (the first explicit
     * selection of an unset store equal to the DAC's lowest, or a rate the DAC clamps to the same value)
     * changes nothing the staged session was built for, and cancelling it would cost a visible seam
     * (SEAMLESSNESS BEFORE EFFICIENCY). The stored write itself always lands.
     */
    fun setModulatedTargetDsdRate(rate: DsdRate?) {
        if (rate == modulatedTargetDsdRateLive) {
            publishModulatedRates() // idempotent: the first call publishes the initial figures
            return
        }
        val effectiveBefore = modulatedTargetDsdRateEffective(null)
        modulatedTargetDsdRateLive = rate
        modulatedTargetDsdRateCap = null
        publishModulatedRates()
        Log.i(TAG, "Modulated target DSD rate → ${rate?.displayName ?: "unset"} (session=${sessionModulatedTargetDsdRate?.displayName ?: "none"})")
        // Identity, not posture: the target rate is the creed's own axis, decided BY NAME.
        if (creedIsLive()) {
            if (modulatedTargetDsdRateEffective(null) != effectiveBefore) sessionLifecycleManager.cancelAllPendingSwaps()
            markStructuralConfigStaleIfDiverged()
        }
    }

    /**
     * The one door that lifts the step-down cap: called when the USB connection state resets (beside
     * the `provisionalRejectedRates` reset - a cap learned on one connection must not outlive it) and from the
     * dropdown's SELECTION event (re-selecting a rate is intent to try it again, even the
     * same one: `PlaybackService.selectModulatedTargetDsdRate`). A no-op when no cap is set. Under the creed it lifts the divergence the same way a
     * rate change does (the next boundary cycles the transport back up).
     */
    fun clearModulatedRateCap() {
        if (modulatedTargetDsdRateCap == null) return
        modulatedTargetDsdRateCap = null
        publishModulatedRates()
        Log.i(TAG, "Modulated rate cap cleared (stored=${modulatedTargetDsdRateLive?.displayName ?: "unset"})")
        if (creedIsLive()) {
            sessionLifecycleManager.cancelAllPendingSwaps()
            markStructuralConfigStaleIfDiverged()
        }
    }

    /**
     * The step-down decisions: a certain cost starvation lowers the rate one eligible step
     * from the starving SESSION's rate (cap + error bubble) and restarts the track at the audible
     * position through the mid-track restart ([requestRegimeRebuild]); an uncertain one,
     * a certain one at the floor and a certain one after the creed was left are each ONE typed E40
     * confession and change nothing. The step-down is keyed on the LIVE policy ([creedIsLive]); the
     * confessions are keyed on the SESSION being the modulated family. See
     * [com.voxmachinaaudio.player.engine.regime.ModulatorStepDown].
     */
    private val modulatorStepDown = newModulatorStepDown()

    /**
     * Binds the step-down decisions to this Engine's own state (the one place the lambdas are wired).
     * `internal` so the Unsafe-allocated engine of the unit tests, whose initializers do not run, can
     * install the REAL wiring over the collaborators it sets by reflection.
     */
    internal fun newModulatorStepDown() = com.voxmachinaaudio.player.engine.regime.ModulatorStepDown(
        creedActive = ::creedIsLive,
        sessionIsModulated = { (activeSession as? com.voxmachinaaudio.player.engine.session.PacedStreamingSession)?.isModulatedDsd == true },
        sessionRate = { sessionModulatedTargetDsdRate },
        effectiveRate = { sourceRateHz -> modulatedTargetDsdRateEffective(sourceRateHz) },
        dacProfile = { usbConnectionManager.currentDsdProfile },
        sourceRateHz = { diagnosticsPublisher.diagnostics.value.source?.sampleRateHz },
        applyCap = { cap ->
            modulatedTargetDsdRateCap = cap
            publishModulatedRates()
            // The effective rate now differs from the session's capture: latch the divergence so a
            // restart that fails to land still cycles the transport at the next boundary (HC1).
            markStructuralConfigStaleIfDiverged()
        },
        confess = { coordinator.addError(it) },
    )

    /**
     * Test seam for the command-context hop ([runOnCommandContext]): when set, it receives the block
     * instead of the engine scope. Production never sets it (null = the engine scope, which is Main).
     */
    @Volatile internal var commandContext: ((() -> Unit) -> Unit)? = null

    /**
     * Test seam for the queue dispatch ([dispatchQueueEvent]): when set, it receives every event the
     * engine would hand the queue bridge. Production never sets it.
     */
    @Volatile internal var queueEventTap: ((QueueEvent) -> Unit)? = null

    /**
     * Runs [block] on the engine's command context: the Main-bound scope that the listener's transport
     * commands ([setDigitalVolumeEnabled], the EQ apply) already run [requestRegimeRebuild] on, so the
     * restart is serialized with them and never runs on the snapshot collector's IO thread or inside a
     * launch's catch. A fault in [block] is the caller's to contain (a bare throw here would reach the
     * scope's uncaught-exception handler).
     */
    private fun runOnCommandContext(block: () -> Unit) {
        val hop = commandContext
        if (hop != null) hop(block) else scope.launch { block() }
    }

    /**
     * The snapshot seat's hand-off: act on a NEW non-healthy modulator-cost verdict judged under queue
     * [generation]. The act happens on the command context and is refused there when the queue
     * generation or the session generation has moved since the judgement (a seek-restart, a skip or a
     * stop landed in between: the session judged is no longer the current one). A fault in the act is
     * logged and contained; it never reaches the snapshot collector.
     */
    internal fun handleModulatorCostVerdict(
        verdict: com.voxmachinaaudio.player.engine.regime.ModulatorCostVerdict,
        generation: Long,
    ) {
        runOnCommandContext {
            try {
                val bridge = queueEventBridge
                if (bridge.queueCoordinator.currentGeneration.get() != generation ||
                    bridge.queueSessionGeneration.get() != generation
                ) {
                    Log.i(TAG, "Modulator verdict $verdict dropped: generation moved since it was judged ($generation)")
                    return@runOnCommandContext
                }
                modulatorStepDown.onVerdict(verdict) { reason -> requestRegimeRebuild(reason) }
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                com.voxmachinaaudio.player.VoxLog.e(TAG, "Modulator verdict handler failed", e)
            }
        }
    }

    /**
     * The pre-admission step-down: called by the dispatcher when a modulated launch's first
     * fill proves its rate unsustainable ([error]: the launched rate and the launching source's rate).
     * Steps down FROM the launched rate (the session's, never the effective): sets the cap to the next
     * lower rate only when that rate is below the effective rate, or when no effective rate is known
     * (otherwise the restart resumes at the effective rate and the cap stays as it is), raises the
     * bubble, then returns the RESTART for the dispatcher to run after it has published its own terminal.
     * Null ONLY at the floor (the dispatcher then halts typed, E17: "no lower rate" is true there).
     *
     * When the live policy LEFT the creed during the first fill ([ModulatorStepDown.Step.CreedLeft]) the
     * floor was not reached and must not be confessed: no cap is set, nothing is said, and the SAME restart
     * is returned - the track is rebuilt cold under the live policy at the position the launch was started
     * for (no audio had been emitted), and the queue does not halt. The reused path is the step-down's own
     * restart ([QueueEvent.RestartCurrentAtFrame] / [QueueEvent.RestartCurrentAtPositionMs]); no event is new.
     *
     * The restart preserves BOTH position carriers the launch was started with - a frame carrier
     * ([QueueEvent.RestartCurrentAtFrame], a seek restart) wins over the millisecond carrier
     * ([QueueEvent.RestartCurrentAtPositionMs]) exactly as the queue's own StartTrack stages them - and
     * `pendingStartPaused` is left as the launch set it (the adopt never consumed it). It runs on the
     * command context (never inside the launch's catch) and is refused when the queue generation moved
     * after the decision; the cap stays applied either way (a refused restart means the listener
     * already moved on, and the next start classifies at the lowered rate).
     */
    internal fun stepDownModulatorAtAdmission(
        error: com.voxmachinaaudio.player.engine.session.ModulatorUnsustainableAtAdmission,
    ): (() -> Unit)? {
        val generation = queueEventBridge.queueCoordinator.currentGeneration.get()
        when (modulatorStepDown.step(error.rate, error.sourceRateHz)) {
            is com.voxmachinaaudio.player.engine.regime.ModulatorStepDown.Step.Lowered -> Unit
            com.voxmachinaaudio.player.engine.regime.ModulatorStepDown.Step.AtFloor -> return null
            com.voxmachinaaudio.player.engine.regime.ModulatorStepDown.Step.CreedLeft ->
                Log.i(TAG, "Modulator admission: the creed was left during the first fill of ${error.rate.displayName}; " +
                    "not the floor - rebuilding the track cold under the live policy")
        }
        val seekFrame = pendingStartSeekFrame
        val seekPositionMs = pendingStartSeekPositionMs
        return {
            runOnCommandContext {
                try {
                    if (queueEventBridge.queueCoordinator.currentGeneration.get() != generation) {
                        Log.i(TAG, "Modulator admission restart dropped: generation moved since the decision ($generation)")
                        return@runOnCommandContext
                    }
                    // The restart resolves against the audible track, as seekTo does.
                    if (queueEventBridge.pendingTransitionCount.get() > 0) cancelSpeculation()
                    sessionLifecycleManager.cancelAllPendingSwaps()
                    val event = if (seekFrame != null) {
                        Log.i(TAG, "Modulator step-down at admission: dispatching RestartCurrentAtFrame($seekFrame)")
                        QueueEvent.RestartCurrentAtFrame(seekFrame)
                    } else {
                        val positionMs = seekPositionMs ?: 0L
                        Log.i(TAG, "Modulator step-down at admission: dispatching RestartCurrentAtPositionMs($positionMs ms)")
                        QueueEvent.RestartCurrentAtPositionMs(positionMs)
                    }
                    dispatchQueueEvent(event)
                } catch (e: Exception) {
                    if (e is kotlinx.coroutines.CancellationException) throw e
                    com.voxmachinaaudio.player.VoxLog.e(TAG, "Modulator admission restart failed", e)
                }
            }
        }
    }

    /**
     * The single live source of the Wide output pair: the service's per-DAC cache, read through
     * this provider (null before the service installs it, i.e. Auto). Every capture reads it; the
     * engine holds no second copy.
     */
    @Volatile private var wideOutputTargetProvider: (() -> com.voxmachinaaudio.player.common.WideOutputTarget)? = null

    fun setWideOutputTargetProvider(provider: () -> com.voxmachinaaudio.player.common.WideOutputTarget) {
        wideOutputTargetProvider = provider
    }

    private fun currentWideOutputTarget() =
        wideOutputTargetProvider?.invoke() ?: com.voxmachinaaudio.player.common.WideOutputTarget.AUTO

    /**
     * The Wide selection door's engine leg: runs [publish] and returns true unless a pre-warm is
     * building or ready, or a session is being adopted. The prewarm check reads the controller's
     * value directly, not the [isPrewarmActive] mirror. Same lock as the policy picker; no other
     * window is locked, an edit in any other window is deferred by the latch ([setWideOutputTarget]) to
     * the next boundary, which adopts the live pair (a session rebuilt before it, a reattach or a recovery, adopts it too).
     */
    fun tryCommitWideOutputTarget(publish: () -> Unit): Boolean =
        if (queueEventBridge.isPrewarmActiveNow() || sessionAdopting.value) false else {
            publish()
            true
        }

    /**
     * The Wide pair changed in the service's cache (which [currentWideOutputTarget] reads): force the
     * structural latch so the next boundary cold-starts at it. A latch force, no cancellation of a pending
     * swap, and only under WIDE; under every other policy the pair is dormant and no session state is touched.
     *
     * **Order (caller):** durable save, then the cache, THEN this. The reverse lets a capture in
     * between read the old pair with the latch already forced, clear the latch, and lose the edit.
     * The caller detects change (the cache is already updated here, so a compare against it would
     * always be equal).
     */
    fun setWideOutputTarget(target: com.voxmachinaaudio.player.common.WideOutputTarget) {
        if (activeFidelityPolicy != FidelityPolicy.WIDE) return
        Log.i(TAG, "Wide output target → $target")
        forceStructuralConfigStale()
    }


    /**
     * Live Whetstone mode (The Burr) for the connected DAC.
     *
     * `false` (default) = **Honed** — TPDF dither (the engine default for all non-BP float sessions).
     * `true` = **The Burr** — round without dither; TPDF dither is disabled at session build.
     *
     * Meaningful wherever the packer actually dithers — i.e. any non-BP session whose output is
     * sub-32-bit (not only narrowing). At 32-bit output the
     * mode is moot (packS32_LE never dithers, §PK1), and it NEVER affects a BIT_PERFECT session
     * (the BP guard in shouldDitherProgramAudio returns false before this field is read). The
     * [forceStructuralConfigStale] call on write ensures the next session rebuild picks up the mode.
     *
     * Written by [setWhetstoneRawTruncation]. Read by injection lambda in
     * [com.voxmachinaaudio.player.engine.session.SessionCreationDispatcher]
     * (passed to [com.voxmachinaaudio.player.engine.session.SessionFactory.createSession]).
     *
     * **arch.DSP.5:** this field holds only the boolean mode — a fresh [RandomDitherSource][com.voxmachinaaudio.player.audio.dither.RandomDitherSource]
     * is constructed per session-build in [SessionFactory]. It is NEVER cached here.
     *
     * @Volatile: read from IO threads (session creation), written from Main.
     */
    @Volatile var whetstoneRawTruncationLive: Boolean = false
        private set

    /**
     * Set the Whetstone mode (The Burr) for the connected DAC.
     *
     * Mirrors [setWideOutputTarget]'s synchronous live-push pattern.
     *
     * `true` = The Burr (round without dither — disables TPDF dither at next session build).
     * `false` = Honed (TPDF — restores the engine default).
     *
     * Calls [forceStructuralConfigStale] so un-applied mode changes latch at the next
     * track boundary. The mode is only applied at session-build; mid-session changes
     * defer to the next boundary exactly like other structural config.
     *
     * **Callers (Main thread):** PlaybackService (persistent store watch path) and
     * MainActivity (Strike fast-path — calls this directly before [requestRegimeRebuild]).
     *
     * @param enabled `true` to enable The Burr; `false` to restore Honed.
     */
    fun setWhetstoneRawTruncation(enabled: Boolean) {
        if (enabled == whetstoneRawTruncationLive) return
        whetstoneRawTruncationLive = enabled
        Log.i(TAG, "Whetstone (The Burr, no dither) → $enabled")
        forceStructuralConfigStale()
    }

    /** Resampler filter mode. Set via [setResamplerFilterMode] only. */
    @Volatile var resamplerFilterModeLive: com.voxmachinaaudio.player.audio.transform.ResamplerFilterMode =
        com.voxmachinaaudio.player.audio.transform.ResamplerFilterMode.MATHEMATICAL
        private set

    /**
     * The resampler filter mode that RUNS: the session resampler's applied mode, else (no session resampler) the stored
     * preference. [resamplerFilterModeLive] is the listener's preference and can differ from it after a refused offer
     * (the refusal is pair-dependent; the preference stays). The queue doors' probes, the diagnostics configuration and
     * the Pipeline Card derive from this.
     */
    internal fun runningResamplerFilterMode(): com.voxmachinaaudio.player.audio.transform.ResamplerFilterMode =
        sessionCreationDispatcher.sessionResampler?.filterMode ?: resamplerFilterModeLive

    /**
     * The mode the queue doors probe under: the session resampler's PREFERENCE (the listener's last ask), else the
     * stored one. Admission is fit-first under it (a pair the preference cannot be built for is admitted under
     * MATHEMATICAL), so a preference never makes a track unplayable.
     */
    internal fun preferredResamplerFilterMode(): com.voxmachinaaudio.player.audio.transform.ResamplerFilterMode =
        sessionCreationDispatcher.sessionResampler?.preferredFilterMode ?: resamplerFilterModeLive

    private val _resamplerRefusal =
        kotlinx.coroutines.flow.MutableStateFlow<com.voxmachinaaudio.player.common.ResamplerRefusalRecord?>(null)

    /** The last refusal or fallback of a resampler mode for a conversion (a record: the divergence is derived against it). */
    internal val resamplerRefusal: kotlinx.coroutines.flow.StateFlow<com.voxmachinaaudio.player.common.ResamplerRefusalRecord?> =
        _resamplerRefusal

    private fun recordResamplerRefusal(
        mode: com.voxmachinaaudio.player.audio.transform.ResamplerFilterMode,
        reason: com.voxmachinaaudio.player.engine.policy.AdmissionReason,
    ) {
        val hot = sessionCreationDispatcher.sessionResampler ?: return
        _resamplerRefusal.value = com.voxmachinaaudio.player.common.ResamplerRefusalRecord(
            mode.name,
            if (reason == com.voxmachinaaudio.player.engine.policy.AdmissionReason.RESAMPLER_MEMORY_CEILING)
                com.voxmachinaaudio.player.common.ResamplerRefusalKind.MEMORY_CEILING
            else com.voxmachinaaudio.player.common.ResamplerRefusalKind.BUILD_FAILED,
            hot.inputRateHz, currentSampleRateHz ?: 0,
        )
    }

    /**
     * Would an offer of [mode] be refused for the running conversion? The ceiling is deterministic per (pair, mode),
     * so Apply Now asks BEFORE it rewinds: a refusal is recorded and returned with nothing moved.
     */
    internal fun probeResamplerOffer(
        mode: com.voxmachinaaudio.player.audio.transform.ResamplerFilterMode,
    ): com.voxmachinaaudio.player.engine.policy.AdmissionReason? =
        sessionCreationDispatcher.sessionResampler?.probeFilterMode(mode)?.also { recordResamplerRefusal(mode, it) }

    /**
     * Set the resampler filter mode PREFERENCE. The Pipeline Card's mode feed is the mode that RUNS, so it is not moved
     * here while a session resampler holds another mode: it moves when the resampler applies the offer
     * (`onRunningFilterModeChanged`). With no session resampler the preference is what will run.
     */
    fun setResamplerFilterMode(mode: com.voxmachinaaudio.player.audio.transform.ResamplerFilterMode) {
        resamplerFilterModeLive = mode
        val running = sessionCreationDispatcher.sessionResampler?.filterMode ?: mode
        mutateDynamicTruth { it.copy(ironFurnace = it.ironFurnace.copy(filterMode = running)) }
    }

    /**
     * Commit the current [resamplerFilterModeLive] to the active session resampler.
     * Called by the ViewModel on [ApplyResult.Success] for the RESAMPLER Apply Now stage.
     * Writes to the pacing-thread-drained [AtomicReference] via
     * [HotSwappableResamplerSource.offerFilterMode]; no-op when no session is active.
     *
     * @return null when the offer was queued or there is no session; the typed refusal
     *   ([com.voxmachinaaudio.player.engine.policy.AdmissionReason.RESAMPLER_MEMORY_CEILING]) when the rebuild
     *   under the live mode would pass the resampler's memory ceiling for the running conversion; the session's
     *   current mode is then kept, and the caller re-aligns what it shows to [runningResamplerFilterMode].
     */
    internal fun commitResamplerFilterMode(): com.voxmachinaaudio.player.engine.policy.AdmissionReason? =
        sessionCreationDispatcher.sessionResampler?.offerFilterMode(resamplerFilterModeLive)
            ?.also { recordResamplerRefusal(resamplerFilterModeLive, it) }

    /**
     * The tail of the NEW resampler kernel in milliseconds at the running conversion, for the Apply Now rewind: group
     * delay + block latency from the kernel's description at the source rate (the look-ahead a cold kernel needs
     * before its first owed frame is exact), rounded up. Null when no resampler runs or the description is unavailable.
     */
    /** True while an accepted filter-mode offer has not yet drained (the running mode is still the old one). */
    internal fun resamplerOfferPending(): Boolean = sessionCreationDispatcher.sessionResampler?.isFilterModeOfferPending == true

    internal fun resamplerApplyTailMs(mode: com.voxmachinaaudio.player.audio.transform.ResamplerFilterMode): Long? {
        val hot = sessionCreationDispatcher.sessionResampler ?: return null
        val src = hot.inputRateHz
        val out = currentSampleRateHz ?: return null
        if (src <= 0 || src == out) return null
        val cfg = com.voxmachinaaudio.player.audio.diagnostics.ResamplerConfiguration.of(
            com.voxmachinaaudio.player.audio.transform.ResamplePlan(src, out, filterMode = mode),
            channels = currentSpec?.channelCount ?: 2,
        )
        if (!cfg.described) return null
        // The same window the warm replay uses: D + B in linear phase; in minimum phase the group delay is 0 and the
        // description's span is the tail.
        val warmSourceFrames = com.voxmachinaaudio.player.audio.source.WarmReplay.warmFrames(
            cfg.groupDelaySourceFrames, cfg.blockLatencySourceFrames, cfg.spanSourceFrames,
            minimumPhase = mode.nativeValue == 1 || mode.nativeValue == 2,
        )
        return kotlin.math.ceil(warmSourceFrames * 1000.0 / src).toLong()
    }

    val structuralDvcEnabled: Boolean get() = classificationTruthManager.structuralDvcEnabled

    // These properties expose the minimum read-only surface PlaybackService needs to implement
    // the rocker priority rule and the HVC re-sync hooks (reattach, session resume). They are additive: NO session lifecycle, orchestrator wiring,
    // decode path, transport, DSP, or existing @Volatile listener fields are modified.
    //
    // hvcPresent: derived from the ScannerResult.hvcCapability field. Returns true
    // when the attached DAC was classified as HVC-capable (one of the three CAPABLE variants).
    // Returns false when absent, degenerate, or when no scan result is available yet.
    //
    // hvcVolumeDb: delegated to GainController._hvcVolumeDb. The GainController owns the
    // in-memory setpoint; PlaybackService updates it via adjustHvcVolumeDb at rocker time
    // and via the re-sync hooks on attach/resume.
    //
    // rgSink / hvcGainController accessors: delegated to GainController for PlaybackService
    // to read rgSink (for HARDWARE-RG SET_CUR dispatch) and to call setRgSink (cross-toggle
    // from Settings ViewModel).

    /**
     * True when the currently attached DAC was classified as HVC-capable.
     *
     * Derived from [usbConnectionManager.currentScannerResult.hvcCapability] at call time.
     * Returns false when null (no scan result yet), HVC_ABSENT, or HVC_DEGENERATE.
     *
     * Read LIVE at [PlaybackService.onAdjustVolume] invocation.
     */
    val hvcPresent: Boolean
        get() = usbConnectionManager.currentScannerResult
            ?.hvcCapability
            ?.isUsable
            ?: false

    /**
     * The current HVC volume setpoint in dB, held in [GainController].
     *
     * Delegated read — see [com.voxmachinaaudio.player.engine.gain.GainController.hvcVolumeDb].
     * PlaybackService reads this to determine what level to re-push on reattach / session-resume.
     */
    val hvcVolumeDbValue: Float
        get() = gainController.hvcVolumeDb.value

    /**
     * `max(gL, gR)` of the live USER lever pair (DVC x balance, no duck; 1 with DVC off) as a flow — the divisor of the native
     * normalization ceiling, for the readout's mirror of the native min.
     */
    val digitalLeverMaxFlow: kotlinx.coroutines.flow.StateFlow<Float>
        get() = gainController.digitalLeverMaxFlow

    /**
     * The current HVC volume setpoint as a [StateFlow] — for Settings ViewModel observation.
     *
     * Delegated from [GainController.hvcVolumeDb].
     */
    val hvcVolumeDbFlow: kotlinx.coroutines.flow.StateFlow<Float>
        get() = gainController.hvcVolumeDb

    /**
     * The current HVC left-channel balance offset as a [StateFlow].
     *
     * Delegated from [GainController.hvcBalanceLeftDb]. Used by the Settings ViewModel
     * to observe and drive the per-channel balance slider. Default 0 dB.
     */
    val hvcBalanceLeftDbFlow: kotlinx.coroutines.flow.StateFlow<Float>
        get() = gainController.hvcBalanceLeftDb

    /**
     * The current HVC right-channel balance offset as a [StateFlow].
     *
     * Delegated from [GainController.hvcBalanceRightDb]. See [hvcBalanceLeftDbFlow] for
     * full contract. Default 0 dB.
     */
    val hvcBalanceRightDbFlow: kotlinx.coroutines.flow.StateFlow<Float>
        get() = gainController.hvcBalanceRightDb

    /**
     * The current [com.voxmachinaaudio.player.engine.gain.RgSink] as a [StateFlow].
     *
     * Delegated from [GainController.rgSink]. Used by PlaybackService to decide whether
     * to apply [replayGainDb] offset on HVC SET_CUR issuance.
     */
    val rgSinkFlow: kotlinx.coroutines.flow.StateFlow<com.voxmachinaaudio.player.engine.gain.RgSink>
        get() = gainController.rgSink

    /**
     * Update the RgSink selection (cross-toggle write — Settings ViewModel).
     *
     * Write authority: Settings ViewModel cross-toggle — OR restored at session start
     * ([PlaybackService.onCreate]; the persisted-sink boot
     * seam, sibling to [setNormalizationSource]'s own).
     * Delegated to [GainController.setRgSink].
     */
    fun setRgSink(sink: com.voxmachinaaudio.player.engine.gain.RgSink) {
        gainController.setRgSink(sink)
    }

    /**
     * Update the [com.voxmachinaaudio.player.engine.gain.NormalizationSource]
     * selection (cross-toggle write — Settings ViewModel).
     *
     * Write authority: Settings ViewModel cross-toggle ONLY, mirrors [setRgSink].
     * Delegated to [GainController.setNormalizationSource].
     *
     * Exists so the Library
     * Management consent flow has a wiring target without requiring a further
     * [PlaybackEngine] change.
     */
    fun setNormalizationSource(source: com.voxmachinaaudio.player.engine.gain.NormalizationSource) {
        gainController.setNormalizationSource(source)
    }

    /**
     * Seed the HVC volume setpoint from [PlaybackStateStore] on service construction.
     *
     * Called once by [PlaybackService] during `onCreate`, before any session is built.
     * Delegated to [GainController.seedHvcVolumeDb].
     *
     * @param db Persisted dB value (e.g. from [PlaybackStateStore.hvcVolumeDb]).
     */
    fun seedHvcVolumeDb(db: Float) {
        gainController.seedHvcVolumeDb(db)
    }

    /**
     * Update the HVC volume setpoint in dB, clamped and snapped to the LIVE DAC range,
     * and return the wire-clamped value.
     *
     * Single-sited facade for the rocker + slider persist-wire convergence.
     * The engine owns the DAC-range knowledge;
     * callers feed raw input and use the returned value verbatim for both wire dispatch
     * and persistence — engine state, wire payload, and persisted setpoint converge.
     *
     * Internally consults [hvcVolumeRange] (live from [usbConnectionManager]'s scan
     * result) and delegates to
     * [com.voxmachinaaudio.player.audio.hvc.HvcRangeClamp.clampAndSnap] for the
     * actual clamp + `wRES` snap. The clamped value is written back through
     * [GainController.setHvcVolumeDb] so the in-memory `_hvcVolumeDb` StateFlow
     * (read by `dispatchHvcSetCur` and the rocker via [hvcVolumeDbValue]) reflects
     * exactly what the wire will receive.
     *
     * When [hvcVolumeRange] is null (witness-incomplete attach with no remembered range
     * — defensive-only; the
     * range is non-null in steady state), the fallback `(-60f, 0f)` envelope clamp from
     * [com.voxmachinaaudio.player.audio.hvc.HvcRangeClamp] applies. A single
     * `Log.i` line marks the fallback so the residual cohort remains diagnostically
     * visible.
     *
     * @param db Raw setpoint in dB (rocker / slider input; may sit outside the DAC range).
     * @return The wire-clamped dB value actually stored. Equal to the wire payload that
     *         the dispatch path will encode to Q7.8 for SET_CUR.
     */
    fun setHvcVolumeDbConverged(db: Float): Float {
        val range = hvcVolumeRange
        val clamped = com.voxmachinaaudio.player.audio.hvc.HvcRangeClamp.clampAndSnap(db, range)
        if (range == null) {
            android.util.Log.i(
                "PlaybackEngine",
                "setHvcVolumeDbConverged: hvcVolumeRange null at call time, used " +
                    "fallback (-60,0) envelope clamp; persisted value may diverge on next " +
                    "range refresh"
            )
        }
        gainController.setHvcVolumeDb(clamped)
        return gainController.hvcVolumeDb.value
    }

    /**
     * Update the HVC left-channel balance offset in dB.
     *
     * Called by [SettingsViewModel.setHvcBalanceLeftDb] — the sole write path.
     * Delegates to [GainController.setHvcBalanceLeftDb]
     * (internal). The Settings ViewModel is responsible for also notifying [PlaybackService]
     * to dispatch the per-channel SET_CUR.
     *
     * @param db New left-channel balance offset in dB. Will be coerced to [-24..0].
     * @return The clamped value actually stored (for SET_CUR dispatch).
     */
    fun setHvcBalanceLeftDb(db: Float): Float {
        gainController.setHvcBalanceLeftDb(db)
        return gainController.hvcBalanceLeftDb.value
    }

    /**
     * Update the HVC right-channel balance offset in dB.
     *
     * See [setHvcBalanceLeftDb] for full contract.
     *
     * @param db New right-channel balance offset in dB. Will be coerced to [-24..0].
     * @return The clamped value actually stored (for SET_CUR dispatch).
     */
    fun setHvcBalanceRightDb(db: Float): Float {
        gainController.setHvcBalanceRightDb(db)
        return gainController.hvcBalanceRightDb.value
    }

    /**
     * The current [com.voxmachinaaudio.player.engine.gain.NormalizationSource]
     * as a [StateFlow].
     *
     * Delegated from [GainController.normalizationSource]. Orthogonal to [rgSinkFlow]
     * (see [com.voxmachinaaudio.player.engine.gain.NormalizationSource] KDoc for
     * the full orthogonality argument). Defaults to REPLAYGAIN; the
     * consent-gated writer changes it from the persisted store.
     */
    val normalizationSourceFlow: kotlinx.coroutines.flow.StateFlow<com.voxmachinaaudio.player.engine.gain.NormalizationSource>
        get() = gainController.normalizationSource

    /**
     * The LEADING HARDWARE-normalization level in dB: the level of the most recently seeded track,
     * which inside a pending window is the committed track, not yet heard.
     *
     * Derived from the live source's sink-neutral level through the HARDWARE arm of
     * [com.voxmachinaaudio.player.engine.gain.appliedNormalization]: the source's want (ReplayGain's dB, or the measured want plus the credit),
     * bounded by the Feature Unit's own limit, `min(range.maxDb, max(0 dB, volume))`, at the live
     * setpoint and DAC range; `0f` when the source is NONE.
     *
     * Reader: the bridge's §TR6(a) commit-time capture (`getReplayGainDbForHvc`). The passage level
     * read ([passageLevelLinear]) reads the same live state through the controller's one level function, not
     * this getter. It is NEVER sent to
     * the DAC: every HVC SET_CUR dispatch reads
     * [heardNormalizationGainDbForHvc] instead.
     */
    val normalizationGainDbForHvc: Float
        get() = gainController
            .liveAppliedNormalization(com.voxmachinaaudio.player.engine.gain.RgSink.HARDWARE, hvcVolumeRange)
            .appliedDb

    /**
     * The HARDWARE-normalization offset in dB of the track being
     * HEARD, at the dispatch's own setpoint [volumeDb] and DAC [range]: a thin pass-through to
     * [com.voxmachinaaudio.player.engine.gain.GainController.heardHardwareNormalizationDb].
     * PlaybackService's HVC SET_CUR dispatch reads it inside its mutex under the HARDWARE sink, for
     * every dispatch reason; the dispatch bounds and snaps the total itself. Its relation to the live
     * level (equal to [normalizationGainDbForHvc] outside a pending window when [volumeDb] is the live
     * setpoint and [range] the engine's range, within the declared limits) is stated at the controller's accessor.
     */
    internal fun heardNormalizationGainDbForHvc(
        volumeDb: Float,
        range: com.voxmachinaaudio.player.audio.hvc.HvcVolumeRange?,
    ): Float = gainController.heardHardwareNormalizationDb(volumeDb, range)

    /**
     * The level the live normalization gives the track now sounding, as one linear
     * scalar, for the Passage's heard law ([com.voxmachinaaudio.player.common.PassageLaw]). The bridge reads it before the boundary's seed
     * (A's level) and after (B's). Read-only: it writes no HVC, DVC or native factor.
     * - DIGITAL: the level the native stage applies, `min(factor, ceiling / max(gL, gR))` against the live USER lever pair (no duck) ([GainController.passageLevelLinear], through the one level function [com.voxmachinaaudio.player.engine.gain.normalizationLevelLinear]);
     * - HARDWARE: the LEADING level (the most recently seeded track's HARDWARE correction), through the quantized arm: the step the Feature
     *   Unit lands at the live setpoint and this DAC's range, as the dispatch forms its total, as a linear ratio; never sent to the DAC (the
     *   dispatch reads the heard level, [heardNormalizationGainDbForHvc]);
     * - DISABLED: 1.
     */
    private fun passageLevelLinear(): Float = gainController.passageLevelLinear(hvcVolumeRange)

    /**
     * The currently open USB device connection, if any.
     *
     * Read-only forwarding from [usbConnectionManager.currentConnection].
     * PlaybackService uses this to construct [com.voxmachinaaudio.player.audio.hvc.HvcVolumeWriter.from]
     * for HVC SET_CUR dispatch. Null when no device is connected or after detach.
     */
    val currentUsbConnection: android.hardware.usb.UsbDeviceConnection?
        get() = usbConnectionManager.currentConnection

    /**
     * Coroutine-suspending access surface onto
     * [UsbConnectionManager]'s AC-control thread. [PlaybackService] wraps the entire
     * `dispatchHvcSetCurLocked` body in `withContext(acDispatcher) { ... }` so the
     * L/R SET_CUR pair + STALL bookkeeping runs as one indivisible task on the same
     * thread every session-config AC claim funnels through.
     *
     * Delegates to [UsbConnectionManager.acDispatcher] — see its KDoc for the full
     * `tc.Th5` threading contract.
     */
    val acDispatcher: kotlinx.coroutines.CoroutineDispatcher
        get() = usbConnectionManager.acDispatcher

    /**
     * The HVC capability from the most recent scan result, or null if no result is available.
     *
     * Convenience accessor for [PlaybackService] HVC dispatch helpers.
     * Returns null when no scan has completed (no device attached).
     */
    fun currentScannerResultHvcCapability(): com.voxmachinaaudio.player.audio.hvc.HvcCapability? =
        usbConnectionManager.currentScannerResult?.hvcCapability

    /**
     * The HVC FU entity ID from the most recent scan, if classified as capable.
     *
     * Delegates to [usbConnectionManager.currentScannerResult.hvcFuId].
     * Null when the FU id was not recorded (pending DescriptorScanner amendment).
     */
    val hvcFuId: Int?
        get() = usbConnectionManager.currentScannerResult?.hvcFuId

    /**
     * The HVC Audio Control interface number from the most recent scan.
     *
     * Delegates to [usbConnectionManager.currentScannerResult.hvcAcInterfaceNumber].
     * Null when the interface number was not recorded (pending DescriptorScanner amendment).
     */
    val hvcAcInterfaceNumber: Int?
        get() = usbConnectionManager.currentScannerResult?.hvcAcInterfaceNumber

    /**
     * Validated HVC Feature Unit Volume Control dB range from the most recent scan.
     * Read by [com.voxmachinaaudio.player.service.PlaybackService.dispatchHvcSetCur]
     * to clamp the listener-side target dB into the DAC's actual `[wMIN, wMAX]` and snap
     * to the `wRES` step grid before encoding to Q7.8.
     *
     * **Witness-first:** the Engine
     * classifies HVC on EVERY attach; this is live on a completed witness or remembered
     * (via `HvcQuirksStore.loadRange`) on the witness-incomplete fallback arm. Non-null in
     * steady state for a usable-witnessed DAC. Null when:
     * - No scan has completed.
     * - The scan completed but HVC was not classified usable.
     * - The witness-incomplete fallback arm ran and no range was ever persisted for this
     *   identity (defensive-only corner — a DAC that has NEVER completed an HVC
     *   interrogation). The dispatch path falls back to the doctrinal `(-60f, 0f)` clamp
     *   in this corner only, not in the fielded steady state.
     */
    val hvcVolumeRange: com.voxmachinaaudio.player.audio.hvc.HvcVolumeRange?
        get() = usbConnectionManager.currentScannerResult?.hvcVolumeRange

    /**
     * DAC-reported HVC volume range as a [StateFlow] — for Settings UI observation.
     *
     * Delegated from [UsbConnectionManager.hvcVolumeRange]. Emits null when no DAC
     * is attached or when the scan completed without a usable HVC Feature Unit. Emits
     * non-null on scan completion (matching [hvcVolumeRange] computed val). The flow
     * mirrors [profilesPresent] in delegation shape.
     */
    val hvcVolumeRangeFlow: kotlinx.coroutines.flow.StateFlow<com.voxmachinaaudio.player.audio.hvc.HvcVolumeRange?>
        get() = usbConnectionManager.hvcVolumeRange

    /**
     * Raw bcdDevice value from the most recent scan, propagated through
     * [com.voxmachinaaudio.player.audio.ScannerResult.bcdDevice]. Used by
     * [com.voxmachinaaudio.player.service.PlaybackService] to key per-DAC
     * volume persistence under the same `(VID, PID, bcdDevice)` identity that
     * [com.voxmachinaaudio.player.audio.hvc.HvcQuirksStore] uses for capability.
     *
     * Returns 0 when no scan has completed or the descriptor was too short to
     * parse (theoretical only — Android does not enumerate devices with fewer
     * than 14 descriptor bytes).
     */
    val bcdDevice: Int
        get() = usbConnectionManager.currentScannerResult?.bcdDevice ?: 0

    // HVC SET_CUR log lines arrive at runtime (during playback), AFTER the scan-time
    // ScannerResult.logLines window has closed. A separate bounded ring buffer collects
    // them so they reach DiagnosticsTextExporter at export time.
    //
    // Ring size: 128 lines — large enough to carry a session's worth of SET_CUR events
    // (rocker presses + re-sync hooks + first-attach), small enough to stay cheap.
    // Oldest lines are dropped when the buffer fills (DROP_OLDEST semantics via replay).
    //
    // Write path: PlaybackService.dispatchHvcSetCur → logFn lambda → appendHvcSetCurLog.
    // Read path: DiagnosticsTextExporter reads hvcSetCurLogFlow.value (snapshot) at
    // export time, forwarded by the buildDiagnosticsText wrapper in MainActivity.

    private val _hvcSetCurLog = MutableStateFlow<List<String>>(emptyList())

    /**
     * Runtime log of all HVC SET_CUR issuances this session.
     *
     * Populated by [appendHvcSetCurLog] (called from PlaybackService.dispatchHvcSetCur logFn).
     * Bounded to 128 lines; oldest are dropped when capacity is exceeded.
     *
     * Consumer: [DiagnosticsTextExporter] reads the snapshot via
     * `hvcSetCurLogFlow.value` at export time. The snapshot is forwarded by the
     * `buildDiagnosticsText` wrapper in MainActivity, which passes it as
     * `hvcSetCurLog` to [DiagnosticsTextExporter.build]. Per charter.§V.5: Coordinator-tier diagnostic completeness.
     */
    val hvcSetCurLogFlow: StateFlow<List<String>>
        get() = _hvcSetCurLog.asStateFlow()

    /**
     * Append a HVC SET_CUR log line into [hvcSetCurLogFlow].
     *
     * Called by [PlaybackService] inside the `logFn` lambda passed to
     * [com.voxmachinaaudio.player.audio.hvc.HvcVolumeWriter.from].
     * Thread-safe: MutableStateFlow update is atomic.
     *
     * @param line Formatted diagnostic line from HvcVolumeWriter (charter.E4 dual-emission).
     */
    fun appendHvcSetCurLog(line: String) {
        val current = _hvcSetCurLog.value
        _hvcSetCurLog.value = if (current.size >= 128) {
            current.drop(1) + line
        } else {
            current + line
        }
    }

    /** Reduce volume for audio focus ducking. Component-based — compounds with user volume. */
    fun duck() {
        gainController.duck()
    }

    /** Restore volume after ducking. */
    fun unduck() {
        gainController.unduck()
    }

    /**
     * True when a duck is currently applied to the native gain.
     *
     * Used by [PlaybackService.onSessionActiveChanged] to re-duck a recovered
     * session that was ducked at session-failure time. Independent of [resumeOnFocusGain].
     */
    val isDucked: Boolean get() = gainController.isDucked

    /** Set digital volume from VolumeProvider. Publishes to dynamic truth immediately. */
    fun setDigitalVolumeDb(db: Float) {
        gainController.setDigitalVolumeDb(db)
        mutateDynamicTruth { it.copy(dvc = it.dvc.copy(gainDb = gainController.digitalVolumeDb)) }
    }

    /** Channel Balance: per-channel attenuation in dB, coerced to [-24, 0]. Sub-feature of DVC. */
    fun setChannelBalanceDb(leftDb: Float, rightDb: Float) {
        val newLeft = leftDb.coerceIn(-24f, 0f)
        val newRight = rightDb.coerceIn(-24f, 0f)
        if (newLeft == channelBalanceLeftDb && newRight == channelBalanceRightDb) return  // no-op guard

        gainController.setChannelBalanceDb(leftDb, rightDb)
        mutateDynamicTruth {
            it.copy(channelBalance = it.channelBalance.copy(leftDb = newLeft, rightDb = newRight))
        }
    }

    /** Compute per-channel linear gain from dB components.
     *  Delegated to [GainController]. */
    private fun computeLinearGain(): Pair<Float, Float> = gainController.computeLinearGain()

    /** OR-up DETECTOR: sets structuralConfigStale if any active axis diverges.
     *  Active producers: DSD override ([setDsdTransportOverride]), the creed's target DSD rate
     *  ([setModulatedTargetDsdRate]), RG ([setReplayGainEnabled]
     *  uses a direct write, but the `rgStale` clause here backs it up on re-check).
     *  The `dvStale` clause is vestigial: DVC takes
     *  the immediate-rebuild path via [QueueEvent.RestartCurrentAtPositionMs] and does not
     *  route through this DETECTOR.
     *  Fidelity policy uses [forceStructuralConfigStale] (FORCER) — it is NOT a producer
     *  of this DETECTOR.
     *  NEVER writes false (HC1 monotonic latch).
     *  Doctrine anchor: charter.B6 */
    private fun markStructuralConfigStaleIfDiverged() {
        // EFFECTIVE (not stored) vs structural: under a software-volume-refusing policy the effective
        // value is false and matches a session built under that policy — comparing the stored flag
        // would latch HC1 spuriously on every detector call.
        val dvStale = (digitalVolumeEffective != structuralDvcEnabled)
        // Compared as EFFECTIVE values under every policy: where the override is inert (WIDE, BIT_PERFECT,
        // MODULATED_DSD) an edit never sets the latch.
        val overrideStale = dsdOverrideEditActs(activeFidelityPolicy, sessionDsdTransportOverride, dsdTransportOverrideLive)
        // The target rate is structural only while the creed is current, and
        // it is the EFFECTIVE rate (stored, capped) that must match the session's capture. The creed is
        // decided BY NAME (identity, not posture) and read FIRST: off the creed no rate is derived.
        val modulatedRateStale = creedIsLive() &&
            (modulatedTargetDsdRateEffective(sessionModulatedSourceRateHz) != sessionModulatedTargetDsdRate)
        val rgStale = (replayGainEnabledLive != (activeClassificationInput?.structural?.replayGainEnabled ?: false))
        if (dvStale || overrideStale || modulatedRateStale || rgStale) {
            queueEventBridge.queueCoordinator.structuralConfigStale = true
        }
        // NEVER writes false — HC1 latch. Only clearStructuralConfigStale()
        // at session cold-start may clear.
    }

    /** True while the creed (`MODULATED_DSD`) is the live policy, decided BY NAME. The one read the
     *  divergence detector and the step-down decisions share. */
    private fun creedIsLive(): Boolean = activeFidelityPolicy == FidelityPolicy.MODULATED_DSD

    /** Unconditionally force TRANSPORT_CYCLE on next boundary (HC1 fail-safe). */
    private fun forceStructuralConfigStale() {
        queueEventBridge.queueCoordinator.structuralConfigStale = true
    }

    /** Clear structuralConfigStale latch. SOLE clearing path (HC1 monotonic doctrine). */
    private fun clearStructuralConfigStale() {
        queueEventBridge.queueCoordinator.structuralConfigStale = false
    }
    /** Active fidelity policy. Takes effect on next session (Law T4). */
    @Volatile private var activeFidelityPolicy = FidelityPolicy.SOURCE_MATCHING
    private val _fidelityPolicy = MutableStateFlow(FidelityPolicy.SOURCE_MATCHING)
    val fidelityPolicy: StateFlow<FidelityPolicy> = _fidelityPolicy.asStateFlow()

    /**
     * Change fidelity policy. Takes effect on next session/scan.
     *
     * @throws IllegalArgumentException if [policy] is not one of the four USB-engine values
     *   (WIDE, SOURCE_MATCHING, BIT_PERFECT, MODULATED_DSD) — the engine only ever drives the
     *   standard USB route; wayward-family policies (HERETICAL, PENITENT) fork at the service
     *   before the engine is invoked. This is the permanent
     *   backstop.
     * @return `null` when [policy] was admitted and applied; a typed [FidelityPolicyRefusal] when
     *   the engine REFUSED it (nothing was mutated). `MODULATED_DSD` is refused while no native DSD
     *   alternate setting is witnessed - the authority is here, engine-side, not UI-only.
     *   Callers must not treat a refusal as applied (`PlaybackService.applyFidelityPolicy` returns
     *   it typed and `PlaybackService.acquireUsb` logs it; both re-align the selected policy).
     */
    fun setFidelityPolicy(policy: FidelityPolicy): FidelityPolicyRefusal? {
        // The positive allowlist stays INLINE (FidelityPolicyEnumExhaustivenessTest source-scans this form).
        require(policy in setOf(FidelityPolicy.WIDE, FidelityPolicy.SOURCE_MATCHING, FidelityPolicy.BIT_PERFECT, FidelityPolicy.MODULATED_DSD)) {
            "engine only accepts the four USB-engine policies; wayward-family policies fork at the service before the engine is invoked"
        }
        fidelityPolicyRefusal(policy)?.let { return it }
        // Per charter.§I.2: if the policy diverges from the current live value,
        // mark structural config stale so the next track boundary forces TRANSPORT_CYCLE under
        // the new policy. Divergence-gated FORCER call: the `if (policy != previous)` guards the
        // call, but the write itself is unconditional via forceStructuralConfigStale() — distinct
        // from the divergence-conditional patterns used by setDsdTransportOverride (routes through
        // markStructuralConfigStaleIfDiverged) and setReplayGainEnabled (direct write). Fidelity
        // policy change is a known-divergent input, so the FORCER form is the correct
        // write.
        val previous = activeFidelityPolicy
        activeFidelityPolicy = policy
        _fidelityPolicy.value = policy
        diagnosticsPublisher.updateConfiguredPolicy(policy)
        if (policy != previous) {
            // Policy change is itself a structural divergence — force unconditionally.
            // markStructuralConfigStaleIfDiverged() does not check fidelityPolicy, so the
            // divergence-conditional form would silently no-op here. forceStructuralConfigStale()
            // is the correct API for known-changed structural inputs.
            forceStructuralConfigStale()
            // A policy change - recompute and republish the Passage config. The session
            // keeps its OWN classified policy (a policy change takes effect at the next track), so this
            // is a recompute, not a flip; off Wide it reads that policy and stores NONE.
            queueEventBridge.publishPassageConfig("policy")
        }
        return null
    }

    /**
     * Typed admission verdict for [policy] against the witnessed DAC: `null` = admitted.
     * Pure of side effects; the service consults it BEFORE it persists or publishes the value so
     * a refused policy is never written ahead nor mirrored to the UI as current.
     */
    fun fidelityPolicyRefusal(policy: FidelityPolicy): FidelityPolicyRefusal? =
        fidelityPolicyRefusalFor(policy, usbConnectionManager.currentDsdProfile)
    /**
     * Publish the Bound Malediction Daemon state through the canonical
     * [PlaybackDiagnostics] surface.
     *
     * Called from PlaybackService whenever the daemon's `stateFlow` emits, after the
     * caller has mapped the service-layer `BoundMaledictionDaemon.State` to the
     * engine-layer [com.voxmachinaaudio.player.audio.diagnostics.DaemonState].
     * Per `diag.P3`: engine publishes, consumers observe; no parallel state machines.
     * Per `charter.§I.6`: the engine never imports service-layer types — the mapping lives
     * in PlaybackService (the service edge) before this call.
     * PlaybackEngine delegates to [diagnosticsPublisher] so the daemon state surfaces
     * through the unified [playbackDiagnostics] StateFlow without requiring consumers
     * to subscribe to a separate daemon-specific observable.
     */
    fun updateDaemonState(state: com.voxmachinaaudio.player.audio.diagnostics.DaemonState) {
        diagnosticsPublisher.updateDaemonState(state)
    }

    /**
     * Update the count of SAF roots skipped from the walk (drive disconnected).
     * diag.X1.
     *
     * Called at the service edge after each MountWitnessCoordinator.probeRoots() call.
     * Charter §I.6: the service maps the runtime count to the engine diagnostic surface;
     * the engine layer has no dependency on the coordinator or SAF.
     */
    fun updateRootsSkippedUnreachable(count: Int) {
        diagnosticsPublisher.updateRootsSkippedUnreachable(count)
    }

    /** Live EQ configuration. Delegated to [dspChainManager]. */
    var eqConfiguration: com.voxmachinaaudio.player.engine.dsp.EqConfiguration?
        get() = dspChainManager.eqConfiguration
        set(value) { dspChainManager.eqConfiguration = value }

    /**
     * The room's WANTED configuration: half of the engine's one intent, read-only here. It is written
     * only by [setRoomEnabled], [loadRoom], [clearRoom] and the cold seed (all [dspChainManager]'s, under its hot-swap lock).
     */
    val convolverConfiguration: com.voxmachinaaudio.player.engine.dsp.ConvolverConfiguration?
        get() = dspChainManager.convolverConfiguration

    /**
     * The room's WANTED IR at its last fit: the other half of the engine's one intent (read-only here; the load, clear, startup
     * restore and re-fit are [dspChainManager]'s).
     */
    val loadedConvolverIr: com.voxmachinaaudio.player.engine.dsp.ConvolverIr?
        get() = dspChainManager.loadedConvolverIr

    /**
     * The engine's wanted [com.voxmachinaaudio.player.engine.dsp.ConvolverConfiguration] as a flow (null until the seed or a
     * first act): the one source the ViewModel mirrors and the store follows write-behind. Configuration only, never the IR.
     */
    val roomIntentFlow: StateFlow<com.voxmachinaaudio.player.engine.dsp.ConvolverConfiguration?>
        get() = dspChainManager.roomIntentFlow

    /** Live crossfeed configuration. Delegated to [dspChainManager]. */
    var crossfeedConfiguration: com.voxmachinaaudio.player.engine.dsp.CrossfeedConfiguration?
        get() = dspChainManager.crossfeedConfiguration
        set(value) { dspChainManager.crossfeedConfiguration = value }

    /** Live auditory compensation configuration. Delegated to [dspChainManager]. */
    var auditoryCompConfiguration: com.voxmachinaaudio.player.engine.dsp.AuditoryCompConfiguration?
        get() = dspChainManager.auditoryCompConfiguration
        set(value) { dspChainManager.auditoryCompConfiguration = value }
    /** Update EQ configuration with mid-session hot-swap. Delegated to [dspChainManager].
     *  @param immediate Flush trailing-edge debounce. */
    fun updateEqConfiguration(
        config: com.voxmachinaaudio.player.engine.dsp.EqConfiguration,
        immediate: Boolean = false,
    ) = dspChainManager.updateEqConfiguration(config, immediate)

    /** The room's master switch, a delta act on the engine's intent (one engine call, one reconcile). Delegated to [dspChainManager]. */
    fun setRoomEnabled(enabled: Boolean) = dspChainManager.setRoomEnabled(enabled)

    /** Load a freshly decoded IR as the wanted room, a delta act: the IR, its URI and its name together. Delegated to [dspChainManager]. */
    fun loadRoom(ir: com.voxmachinaaudio.player.engine.dsp.ConvolverIr, displayName: String, uri: String) =
        dspChainManager.loadRoom(ir, displayName, uri)

    /** Drop the wanted room, a delta act: the IR, its URI and its name together. Delegated to [dspChainManager]. */
    fun clearRoom() = dspChainManager.clearRoom()

    /**
     * The four saved DSP settings, handed over ONCE by the service's onCreate, before any session and
     * after the fidelity-policy seed. A null is a store that could not be read: that setting stays at the engine default.
     * Delegated to [dspChainManager].
     */
    fun seedDspSettings(
        eq: com.voxmachinaaudio.player.engine.dsp.EqConfiguration?,
        crossfeed: com.voxmachinaaudio.player.engine.dsp.CrossfeedConfiguration?,
        auditoryComp: com.voxmachinaaudio.player.engine.dsp.AuditoryCompConfiguration?,
        room: com.voxmachinaaudio.player.engine.dsp.ConvolverConfiguration?,
    ) = dspChainManager.seedDspSettings(eq, crossfeed, auditoryComp, room)

    /** Republishes the EQ idle diagnostics from the held configuration (a diagnostics publish only; no audio effect). Called by the ViewModel once when it binds. Delegated to [dspChainManager]. */
    fun republishEqDiagnostics() = dspChainManager.republishEqDiagnostics()

    /** The stored room configuration this engine was seeded with (null until a seed from a successful read landed): the write-behind's gate. Delegated to [dspChainManager]. */
    val roomSeedFromStore: com.voxmachinaaudio.player.engine.dsp.ConvolverConfiguration?
        get() = dspChainManager.roomSeedFromStore

    /** The startup restore's failure, for the ViewModel's card mirror. Delegated to [dspChainManager]. */
    val roomRestoreFailure: StateFlow<com.voxmachinaaudio.player.engine.dsp.ConvolverIrLoader.LoadResult.Failure?>
        get() = dspChainManager.roomRestoreFailure

    /** A pick's start: clears the startup restore's failure record only, never its pending flag. Delegated to [dspChainManager]. */
    fun clearRoomRestoreFailure() = dspChainManager.clearRoomRestoreFailure()

    /** Arms the startup restore of the saved room, answering whether one is owed (see [DspChainManager.armRoomRestore]). */
    fun armRoomRestore(): Boolean = dspChainManager.armRoomRestore()

    /**
     * A session of either lane is starting: a startup restore still pending is out of time and is dropped on the spot, the
     * "not opened in time" record stated (see [DspChainManager.abandonRoomRestore]). A no-op when none is pending. Delegated to [dspChainManager].
     */
    fun abandonRoomRestore() = dspChainManager.abandonRoomRestore()

    /** Update crossfeed configuration with mid-session hot-swap. Delegated to [dspChainManager]. */
    fun updateCrossfeedConfiguration(config: com.voxmachinaaudio.player.engine.dsp.CrossfeedConfiguration) =
        dspChainManager.updateCrossfeedConfiguration(config)

    /** Update auditory compensation configuration with mid-session hot-swap.
     *  Delegated to [dspChainManager]. */
    fun updateAuditoryCompConfiguration(config: com.voxmachinaaudio.player.engine.dsp.AuditoryCompConfiguration) =
        dspChainManager.updateAuditoryCompConfiguration(config)

    /** Reads live isResamplerActive from the AtomicReference inside
     *  HotSwappableResamplerSource so DspChainManager adds/removes RESAMPLER_IRON_FURNACE
     *  correctly on every recompute (both EQ/Conv hot-swaps and T14 commits).
     *  Null-safe: bare Unsafe-allocated instances (test support) have uninitialized lazy
     *  delegates; guard returns false (no resampler active = bypass). */
    private fun recomputeLiveFidelity(
        channelTransforms: List<com.voxmachinaaudio.player.engine.policy.TransformationRequirement>? = null,
        dsdDecimated: Boolean? = null,
        dsdIntermediateRateHz: Int? = null,
    ) {
        val resamplerActive = runCatching {
            sessionCreationDispatcher.sessionResampler?.isResamplerActive ?: false
        }.getOrDefault(false)
        classificationTruthManager.recomputeLiveFidelity(
            resamplerActive = resamplerActive,
            channelTransforms = channelTransforms,
            dsdDecimated = dsdDecimated,
            dsdIntermediateRateHz = dsdIntermediateRateHz,
        )
    }
    private fun handleDspStateChanged() = recomputeLiveFidelity()
    /** Current fidelity policy from active regime or configured default. */
    fun currentFidelityPolicy(): FidelityPolicy {
        return when (val selection = usbConnectionManager.currentRegimeSelection) {
            is RegimeSelection.Selected -> selection.policy
            else -> activeFidelityPolicy
        }
    }

    /** Current sample rate: active session spec first, scan baseline fallback. */
    val currentSampleRateHz: Int? get() = activeSessionSpec?.sampleRateHz ?: currentSpec?.sampleRateHz
    /** Dead: no caller in app/src. Retire rather than wire a new entrance to it. */
    fun onFileSelected(uriString: String, displayName: String) {
        // File-mode surface-only. Tap-on-file is the "play this now" action in Vox's UX model.
        // File-mode has no queue FSM to unwind and no rejection-counter
        // peer — surface ONLY via addError; no SessionTerminated dispatch.
        val orch = orchestrator ?: run {
            addError("Cannot prepare file — engine not ready. Retry playback.")
            return
        }
        val spec = currentSpec

        orch.selectSource(OneFilePlaybackRequest(uriString = uriString, displayName = displayName))
        publishWorkflowSnapshot()

        if (spec != null) {
            // Cancel prior probe if user picks a new file quickly.
            filePrepJob?.cancel()
            filePrepJob = scope.launch(Dispatchers.IO) {
                orch.probe(spec.sampleRateHz, spec.channelCount, filterMode = preferredResamplerFilterMode())
                queueEventBridge.lastResolvedMimeType = orch.snapshot().probedMimeType
                publishWorkflowSnapshot()
            }
        }
    }

    /** Dead: no caller in app/src. Retire rather than wire a new entrance to it. */
    fun startFilePlayback() {
        // File-mode surface-only. Explicit pipeline-build + playback-start entry. Same null-orchestrator
        // failure shape and same user expectation as the file-tap entry above. Surface ONLY — no
        // counter, no SessionTerminated.
        val orch = orchestrator ?: run {
            addError("Cannot start playback — engine not ready. Retry playback.")
            return
        }

        // Cancel prior probe/pipeline, track new one.
        filePrepJob?.cancel()
        filePrepJob = scope.launch(Dispatchers.IO) {
            val pipelineResult = orch.buildPipeline()
            publishWorkflowSnapshot()

            when (pipelineResult) {
                is PipelineOutcome.Ready -> {
                    fileMode = true
                    sessionDescription = "File: ${orch.snapshot().request?.displayName ?: "Unknown"}"
                    dispatchEvent(CoordinatorEvent.StartRequested)
                }
                is PipelineOutcome.Failed -> {
                    Log.e(TAG, "Pipeline construction failed: ${pipelineResult.error}")
                    publishWorkflowSnapshot()
                }
            }
        }
    }

    fun clearFileSelection() {
        orchestrator?.reset()
        fileMode = false
        publishWorkflowSnapshot()
    }
    fun startQueuePlayback(
        tracks: List<OneFilePlaybackRequest>,
        startIndex: Int = 0,
        shuffled: Boolean = false,
        keepOrder: Boolean = false,
    ) {
        // Cancel any in-flight file probe/pipeline — queue mode supersedes.
        filePrepJob?.cancel()
        filePrepJob = null
        queueEventBridge.startQueuePlayback(tracks, startIndex, shuffled, keepOrder)
    }

    fun skipNext() = queueEventBridge.skipNext()

    fun skipPrevious(elapsedMs: Long = 0L) = queueEventBridge.skipPrevious(elapsedMs)

    fun setRepeatMode(mode: com.voxmachinaaudio.player.engine.queue.RepeatMode) =
        queueEventBridge.setRepeatMode(mode)

    fun setShuffleMode(mode: com.voxmachinaaudio.player.engine.queue.ShuffleMode) =
        queueEventBridge.setShuffleMode(mode)

    /** Append tracks to end of current queue. */
    fun appendToQueue(tracks: List<OneFilePlaybackRequest>) = queueEventBridge.appendToQueue(tracks)

    /** Insert tracks after currently playing track. */
    fun playNext(tracks: List<OneFilePlaybackRequest>) = queueEventBridge.playNext(tracks)

    /** Jump to a specific track by raw queue index. Queue browser UI. */
    fun jumpToQueueIndex(rawIndex: Int) = queueEventBridge.jumpToQueueIndex(rawIndex)

    /** Remove a track by raw queue index. Queue browser UI. */
    fun removeFromQueue(rawIndex: Int) = queueEventBridge.removeFromQueue(rawIndex)

    /** Remove a track by stable entry id (identity-targeted). Queue rail swipe-delete. */
    fun removeFromQueueByEntryId(entryId: Long) = queueEventBridge.removeFromQueueByEntryId(entryId)

    /**
     * Move a track by display indices. Queue rail reorder.
     * No generation change.
     */
    fun moveQueueEntry(fromDisplay: Int, toDisplay: Int) =
        queueEventBridge.moveQueueEntry(fromDisplay, toDisplay)

    fun stopQueuePlayback() = queueEventBridge.stopQueuePlayback()
    /** Attempt recovery from session death. Returns true if recovery initiated. */
    fun tryRecovery(): Boolean {
        val bookmark = recoveryBookmark ?: run {
            Log.i(TAG, "tryRecovery: no bookmark — skipped")
            return false
        }
        if (usbConnectionManager.currentDevice == null) {
            Log.i(TAG, "tryRecovery: no USB device — keeping bookmark for later")
            return false
        }
        if (!hasDacConnected) {
            Log.i(TAG, "tryRecovery: device present but scan incomplete — keeping bookmark")
            return false
        }
        if (sessionActive.value) {
            Log.i(TAG, "tryRecovery: session already active — skipped")
            recoveryBookmark = null
            return false
        }

        Log.i(TAG, "tryRecovery: recovering at idx=${bookmark.queueIndex}, pos=${bookmark.positionMs}ms")

        // Restore queue position and restart playback
        val queueSnap = queueEventBridge.queueManager.snapshot()
        if (queueSnap.tracks.isEmpty()) {
            Log.w(TAG, "tryRecovery: queue is empty — clearing bookmark")
            recoveryBookmark = null
            return false
        }

        // Clear halt-claims from the failed session — SELECTIVE, not the old
        // bulk clearErrors(): a recovery restart falsifies at most the
        // present-tense halt claims; per-file skip evidence and historical
        // reports persist, same principle
        // as the attach/scan-success cures in PlaybackCoordinator.
        coordinator.clearErrorsMatching { it.isHaltClaim }

        val tracks = queueSnap.tracks
        val trackName = tracks.getOrNull(bookmark.queueIndex)?.displayName ?: "?"

        // Clear bookmark before starting (prevent re-entry)
        recoveryBookmark = null

        // Restart queue playback at bookmarked track index
        // (startQueuePlayback clears any stale pendingRecoverySeekMs)
        startQueuePlayback(tracks, startIndex = bookmark.queueIndex, keepOrder = true)

        // Stage deferred seek AFTER startQueuePlayback (which clears stale seeks).
        // executeStartSession() runs asynchronously later and consumes this.
        if (bookmark.positionMs > 0) {
            pendingRecoverySeekMs = bookmark.positionMs
            Log.i(TAG, "tryRecovery: staged deferred seek to ${bookmark.positionMs}ms")
        }

        Log.i(TAG, "tryRecovery: recovery initiated for '$trackName'")
        return true
    }

    /** Auto-play on DAC connect. Returns true if auto-play initiated. */
    fun tryAutoPlay(): Boolean {
        if (sessionActive.value) return false
        if (recoveryBookmark != null) return false  // Recovery takes priority

        val queueSnap = queueEventBridge.queueManager.snapshot()
        if (queueSnap.tracks.isEmpty()) {
            Log.i(TAG, "tryAutoPlay: no queue — skipped")
            return false
        }
        if (usbConnectionManager.currentDevice == null) {
            Log.i(TAG, "tryAutoPlay: no USB device — skipped")
            return false
        }

        Log.i(TAG, "tryAutoPlay: starting from queue idx=${queueSnap.currentIndex}")

        // Re-initialize queue playback from existing tracks at last-known position
        startQueuePlayback(queueSnap.tracks, startIndex = queueSnap.currentIndex, keepOrder = true)
        return true
    }
    private fun dispatchQueueEvent(event: QueueEvent) {
        val tap = queueEventTap
        if (tap != null) tap(event) else queueEventBridge.dispatchQueueEvent(event)
    }

    private fun cleanupQueue() = queueEventBridge.cleanupQueue()
    private fun dispatchEvent(event: CoordinatorEvent) {
        val commands = coordinator.onEvent(event)
        publishSnapshot()
        for (command in commands) {
            executeCommand(command)
        }
    }

    private fun publishSnapshot() {
        val snap = coordinator.snapshot()
        _coordinatorSnapshot.value = snap
        publishWorkflowSnapshot()

        diagnosticsPublisher.updateCoordinator(snap)
        // Use the enriched workflow snapshot (includes prewarm truth) — same as UI
        diagnosticsPublisher.updateWorkflow(_workflowSnapshot.value)

        // OutputPath derivation — evaluate on every coordinator state change
        val outputPath = outputPathController.evaluate(snap)
        diagnosticsPublisher.updateOutputPath(outputPath)
    }

    private fun publishWorkflowSnapshot() {
        val baseSnap = orchestrator?.snapshot()
        // Enrich with prewarm build-time truth when the fresh orch hasn't built
        _workflowSnapshot.value = if (baseSnap != null && queueEventBridge.prewarmSourceMetadata != null) {
            baseSnap.copy(
                sourceMetadata = baseSnap.sourceMetadata ?: queueEventBridge.prewarmSourceMetadata,
                targetFrames = baseSnap.targetFrames ?: queueEventBridge.prewarmTargetFrames.takeIf { it > 0 },
                fileDurationMs = baseSnap.fileDurationMs ?: queueEventBridge.prewarmFileDurationMs,
            )
        } else baseSnap
    }
    private fun executeCommand(command: CoordinatorCommand) {
        when (command) {
            is CoordinatorCommand.RequestPermission -> executeRequestPermission()
            is CoordinatorCommand.OpenConnectionAndScan -> executeOpenConnectionAndScan()
            is CoordinatorCommand.CreateSession -> executeCreateSession(command.epoch)
            is CoordinatorCommand.StartSession -> executeStartSession()
            is CoordinatorCommand.StopSession -> executeStopSession()
            is CoordinatorCommand.InvalidateSession -> executeInvalidateSession()
            is CoordinatorCommand.CloseConnection -> executeCloseConnection()
        }
    }
    private fun executeRequestPermission() = usbConnectionManager.executeRequestPermission()

    private fun executeOpenConnectionAndScan() = usbConnectionManager.executeOpenConnectionAndScan()
    private fun executeCreateSession(
        epoch: Long,
        rateSwitchOverride: com.voxmachinaaudio.player.engine.regime.RateSwitchMode? = null,
    ) = sessionCreationDispatcher.executeCreateSession(epoch, rateSwitchOverride)

    private fun executeStartSession() =
        sessionLifecycleManager.executeStartSession(sessionDescription)

    private fun executeStopSession() =
        sessionLifecycleManager.executeStopSession()

    private fun executeInvalidateSession() =
        sessionLifecycleManager.executeInvalidateSession()

    private fun executeCloseConnection() = usbConnectionManager.executeCloseConnection()

    /**
     * Stop the current session and release the USB claim, returning a [kotlinx.coroutines.Job]
     * the caller can [kotlinx.coroutines.Job.join] to confirm the Kotlin fd-close is complete.
     *
     * Called exclusively by [com.voxmachinaaudio.player.service.PlaybackService] during the
     * `Usb → Heretical` flip. The flip FSM runs this under
     * `NonCancellable`.
     *
     * Sequence performed here:
     * 0. Flip-scoped recovery bookmark captured:
     *    queue index + position are snapshotted BEFORE [stopPlayback] nulls the bookmark, then
     *    re-written AFTER the stop so the flip bookmark is the last write and survives.
     * 1. [stopPlayback] — dispatches `StopRequested` through the coordinator FSM, which
     *    cancels [trialJob] and triggers native ISO URB halt + alt-0 reset + native dup-close.
     *    In queue mode, [stopQueuePlayback] also calls `setRecoveryBookmark(null)`
     *    ("User-initiated — no recovery"). The flip bookmark re-write in step 0 occurs after
     *    this null, restoring the correct bookmark for the flip-back reattach's [tryRecovery].
     * 2. [usbConnectionManager.executeCloseConnectionAwaitable] — cancels any in-flight
     *    scan, clears [UsbConnectionManager.currentConnection], and returns a Job that
     *    completes only after the Kotlin [android.hardware.usb.UsbDeviceConnection.close]
     *    call finishes (deferred if a trial job was still active).
     *
     * The engine never sees wayward-family policies (`HERETICAL` or `PENITENT`) — this method
     * is only called when switching away from the USB pipeline, which is guarded by
     * [PlaybackService.applyFidelityPolicy].
     */
    fun prepareUsbHandoff(): kotlinx.coroutines.Job {
        // Flip-scoped recovery bookmark.
        //
        // The stop path (stopQueuePlayback → setRecoveryBookmark(null), "User-initiated — no
        // recovery") destroys any existing bookmark. To allow the flip-back reattach's
        // tryRecovery to resume the correct track at the correct position, we:
        //   (a) snapshot queue index + playback position BEFORE stopPlayback() runs,
        //   (b) call stopPlayback() — letting it null the bookmark as usual (no semantic change
        //       to the user-Stop path; a real Stop still nulls the bookmark),
        //   (c) re-write the captured data as the flip bookmark AFTER the stop's null, so
        //       it is the last write and is not wiped.
        //
        // Flip-scoped only: guard is queueMode && sessionActive — idle, file-mode, and
        // non-queue callers produce a null flipBookmark and skip the re-write entirely,
        // leaving recoveryBookmark null as before. A real user Stop never reaches this
        // code path.
        val flipBookmark: RecoveryBookmark? = if (queueEventBridge.queueMode && sessionActive.value) {
            // The audible track's index (the Passage's fromTrack in its commit-to-ear window).
            val audibleIndex = queueEventBridge.audibleQueueIndex()
            val pacing = diagnosticsPublisher.diagnostics.value.pacing
            val sampleRate = currentSampleRateHz ?: lastKnownOutputRateHz
            val posMs = if (pacing != null) pacing.trackDeployedFrames * 1000L / sampleRate else 0L
            RecoveryBookmark(
                queueIndex = audibleIndex,
                positionMs = posMs,
                timestampMs = System.currentTimeMillis(),
                cause = "Heretical flip-out (USB→heretical software flip)",
            )
        } else null

        stopPlayback()

        // Re-write flip bookmark AFTER the stop's null — this is the last write, so it
        // survives into the flip-back reattach. Null guard: if nothing was playing (not queue
        // mode or session already idle), flipBookmark is null and we do not interfere.
        if (flipBookmark != null) {
            recoveryBookmark = flipBookmark
            Log.i(TAG, "prepareUsbHandoff: flip bookmark written " +
                "idx=${flipBookmark.queueIndex}, pos=${flipBookmark.positionMs}ms")
        }

        // Wayward handoff: the engine is releasing the
        // USB path to a wayward route (HERETICAL / PENITENT). Drop the device diagnostics
        // snapshot proactively HERE — the flip immediately unregisters the USB detach receiver
        // (PlaybackService.acquireHeretical → unregisterUsbReceivers), so a later physical
        // unplug would never reach clearDeviceCapabilities(). Without this, any UI gating on
        // diag.device (e.g. the Artificer's Annex) reads a ghost DAC for the whole wayward
        // session. Re-populated on flip-back via acquireUsb → refreshDevice. Idempotent.
        diagnosticsPublisher.clearDeviceCapabilities()
        return usbConnectionManager.executeCloseConnectionAwaitable()
    }

    /** Provides access to device/connection/spec for pipeline audit. */
    fun auditContext(): AuditContext? {
        val device = usbConnectionManager.currentDevice ?: return null
        val connection = usbConnectionManager.currentConnection ?: return null
        val spec = currentSpec ?: return null
        val profiles = usbConnectionManager.currentProfiles
        if (profiles.isEmpty()) return null
        return AuditContext(device, connection, spec, profiles, usbConnectionManager.currentScannerResult)
    }

    data class AuditContext(
        val device: UsbDevice,
        val connection: UsbDeviceConnection,
        val spec: StreamSpec,
        val profiles: List<DescriptorProfile>,
        val scannerResult: ScannerResult?,
    )
    fun shutdown() {
        cleanupQueue()
        orchestrator?.cleanup()
        executeInvalidateSession()
        executeCloseConnection()
        // Explicit scope cancellation in declared order.
        usbConnectionManager.shutdown()       // 1st
        queueEventBridge.shutdown()           // 2nd
        dspChainManager.shutdown()            // 3rd
        sessionCreationDispatcher.cancelSessionCreationJob()  // 4th
        sessionLifecycleManager.shutdown()    // 5th
        filePrepJob?.cancel()
    }

    private fun buildDeviceDiagnostics(
        profile: DescriptorProfile,
        scanLog: List<String>,
        regimeSelection: RegimeSelection? = null,
    ): DeviceDiagnostics = usbConnectionManager.buildDeviceDiagnostics(profile, scanLog, regimeSelection)

}
