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

package com.voxmachinaaudio.player.engine.queue

import android.content.Context
import android.util.Log
import com.voxmachinaaudio.player.VoxLog
import com.voxmachinaaudio.player.audio.DescriptorProfile
import com.voxmachinaaudio.player.audio.dsd.toStreamInfo
import com.voxmachinaaudio.player.audio.ScannerResult
import com.voxmachinaaudio.player.audio.StreamSpec
import com.voxmachinaaudio.player.audio.decode.FfmpegIntegerPcmSource
import com.voxmachinaaudio.player.audio.decode.FlacIntegerPcmSource
import com.voxmachinaaudio.player.audio.PcmFloatSource
import com.voxmachinaaudio.player.audio.transform.TransformationFactory
import com.voxmachinaaudio.player.audio.transform.wideStereoConformApplies
import com.voxmachinaaudio.player.engine.policy.TransformationRequirement
import com.voxmachinaaudio.player.audio.diagnostics.DecoderPath
import com.voxmachinaaudio.player.audio.diagnostics.EngineDiagnosticsPublisher
import com.voxmachinaaudio.player.audio.diagnostics.SessionStartClearGuard
import com.voxmachinaaudio.player.audio.diagnostics.SourceMetadata
import com.voxmachinaaudio.player.audio.diagnostics.SourceMetadataFactory
import com.voxmachinaaudio.player.audio.source.BufferedByteSourcePipeline
import com.voxmachinaaudio.player.audio.source.BufferedSourcePipeline
import com.voxmachinaaudio.player.audio.source.HotSwappableResamplerSource
import com.voxmachinaaudio.player.audio.source.SeekablePcmByteSource
import com.voxmachinaaudio.player.audio.source.SourceFormat
import com.voxmachinaaudio.player.audio.source.SwappableByteSource
import com.voxmachinaaudio.player.audio.source.SwappablePcmSource
import com.voxmachinaaudio.player.engine.coordinator.CoordinatorEvent
import com.voxmachinaaudio.player.common.FidelityPolicy

import com.voxmachinaaudio.player.engine.regime.RateSwitchMode
import com.voxmachinaaudio.player.engine.regime.RegimeClassifier
import com.voxmachinaaudio.player.engine.regime.RegimeSelection
import com.voxmachinaaudio.player.engine.regime.TransportRegime
import com.voxmachinaaudio.player.engine.regime.TransportSourceKind
import com.voxmachinaaudio.player.engine.regime.ActiveIntegerShape
import com.voxmachinaaudio.player.engine.regime.integerBypassEligible
import com.voxmachinaaudio.player.engine.regime.prewarmAdmits
import com.voxmachinaaudio.player.engine.regime.integerSwapChannelsLawful
import com.voxmachinaaudio.player.engine.regime.monoDupeFanOut
import com.voxmachinaaudio.player.engine.session.PacedStreamingSession
import com.voxmachinaaudio.player.common.PassageBeats
import com.voxmachinaaudio.player.engine.session.PassageConfig
import com.voxmachinaaudio.player.engine.session.SkipMatch
import com.voxmachinaaudio.player.engine.session.PassageEligibility
import com.voxmachinaaudio.player.engine.session.PassageHost
import com.voxmachinaaudio.player.common.PassageLaw
import com.voxmachinaaudio.player.engine.session.PassageNextFacts
import com.voxmachinaaudio.player.engine.session.PassageSessionFacts
import com.voxmachinaaudio.player.common.PassageSourceKind
import com.voxmachinaaudio.player.common.PassageState
import com.voxmachinaaudio.player.engine.session.SessionCreationDispatcher
import com.voxmachinaaudio.player.engine.session.SessionOutcome
import com.voxmachinaaudio.player.engine.session.SessionPayload
import com.voxmachinaaudio.player.engine.workflow.AndroidPlaybackSourceResolver
import com.voxmachinaaudio.player.engine.workflow.OneFilePlaybackOrchestrator
import com.voxmachinaaudio.player.engine.workflow.OneFilePlaybackRequest
import com.voxmachinaaudio.player.engine.workflow.PipelineOutcome
import com.voxmachinaaudio.player.engine.ErrorCode
import com.voxmachinaaudio.player.engine.workflow.NetworkPipelineOpenException
import com.voxmachinaaudio.player.engine.workflow.ProbeFailureReason
import com.voxmachinaaudio.player.engine.workflow.ProbeOutcome
import com.voxmachinaaudio.player.engine.workflow.TERMINAL_AUTH_HALT_RECAP
import com.voxmachinaaudio.player.engine.workflow.collapsedSummaryLine
import com.voxmachinaaudio.player.engine.workflow.displayMessage
import com.voxmachinaaudio.player.engine.workflow.userVisibleCopy
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.dropWhile
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Owns all queue-event dispatch, queue-command execution, prewarm lifecycle,
 * DSD header parsing, boundary transition handling, and public queue API
 * for [com.voxmachinaaudio.player.engine.PlaybackEngine].
 *
 * Contains:
 * - [dispatchQueueEvent] + [executeQueueCommand] (dispatch loop)
 * - [executeQueueStartTrack] (cold-start + prewarm adoption, ~300L)
 * - [executeQueueStopSession] (~5L)
 * - [executeQueueSwapSource] (drain-swap routing, ~240L)
 * - [executeQueueBeginPrewarm] + [executeQueueCancelPrewarm] (~25L)
 * - [buildPipelineForPrewarm] (~100L)
 * - [buildDsdPrewarmPayload] (~100L)
 * - [buildDsdStreamPayload] (~60L)
 * - [classifyDsdRegime] (~25L)
 * - [canPrewarmIntegerBypass] (~15L)
 * - [tryBuildIntegerPipelineForPrewarm] (~55L)
 * - [cleanupQueue] (~25L)
 * - [classifyNextTrackRegime] (~70L)
 * - [tryParseDsdHeader] (~90L) + DSD MIME constants
 * - [handleBoundaryEvent] + [applyBoundaryTransition] + [cancelSpeculation] (~80L)
 * - Public queue API: [startQueuePlayback], [skipNext], [skipPrevious],
 *   [setRepeatMode], [setShuffleMode], [appendToQueue], [playNext],
 *   [jumpToQueueIndex], [removeFromQueue], [removeFromQueueByEntryId],
 *   [moveQueueEntry], [stopQueuePlayback] (~120L)
 *
 * **Thread model:**
 * - Public queue API methods: called on Main.
 * - [executeQueueStartTrack]: launches on Dispatchers.IO.
 * - [executeQueueSwapSource]: called from the coordinator dispatch path, which is Main for the public queue
 *   API and Dispatchers.IO for the PrewarmUpdated collector that raises a staged swap. Its staging runs in one
 *   `queueLock` hold ([stageSwapLocked]).
 * - [applyQueueEvent]: a queue edit may wait up to [COMMIT_WAIT_MS] on its caller (Main for the public API) for a
 *   commit in flight.
 * - [handleBoundaryEvent] / [applyBoundaryTransition]: called on the pacing
 *   thread, which polls the native worker's boundary events (session callback). A commit-window removal's boundary act
 *   is handed from there to [scope] (Dispatchers.IO).
 */
internal class QueueEventBridge(
    private val appContext: Context,
    private val scope: CoroutineScope,
    private val diagnosticsPublisher: EngineDiagnosticsPublisher,
    private val dispatchCoordinatorEvent: (CoordinatorEvent) -> Unit,
    private val addCoordinatorError: (String) -> Unit,
    private val addCoordinatorEngineError: (com.voxmachinaaudio.player.engine.EngineError) -> Unit,
    private val clearCoordinatorErrors: () -> Unit,
    private val getOrchestrator: () -> OneFilePlaybackOrchestrator?,
    private val setOrchestrator: (OneFilePlaybackOrchestrator?) -> Unit,
    private val getFileMode: () -> Boolean,
    private val setFileMode: (Boolean) -> Unit,
    private val getSessionDescription: () -> String?,
    private val setSessionDescription: (String?) -> Unit,
    private val getActiveSession: () -> com.voxmachinaaudio.player.engine.session.StreamingSession?,
    private val setActiveSession: (com.voxmachinaaudio.player.engine.session.StreamingSession?) -> Unit,
    private val getActiveSessionSpec: () -> StreamSpec?,
    private val setActiveSessionSpec: (StreamSpec?) -> Unit,
    private val getActiveSessionPipeline: () -> BufferedSourcePipeline.Pipeline?,
    private val setActiveSessionPipeline: (BufferedSourcePipeline.Pipeline?) -> Unit,
    private val getActiveByteSessionPipeline: () -> com.voxmachinaaudio.player.audio.source.BufferedByteSourcePipeline.Pipeline?,
    private val setActiveByteSessionPipeline: (com.voxmachinaaudio.player.audio.source.BufferedByteSourcePipeline.Pipeline?) -> Unit,
    /** Rebind integer-domain seek callback after T14 immediate-cut and drain-swap commits. Delegates to [SessionCreationDispatcher.rebindIntegerSeek]. */
    private val rebindIntegerSeek: (com.voxmachinaaudio.player.engine.session.PacedStreamingSession, com.voxmachinaaudio.player.audio.source.BufferedByteSourcePipeline.Pipeline) -> Unit,
    private val getActiveDsdPipeline: () -> com.voxmachinaaudio.player.audio.dsd.BufferedDsdByteSourcePipeline.Pipeline?,
    private val setActiveDsdPipeline: (com.voxmachinaaudio.player.audio.dsd.BufferedDsdByteSourcePipeline.Pipeline?) -> Unit,
    private val getActiveDsdPcmPipeline: () -> com.voxmachinaaudio.player.audio.dsd.BufferedDsdPcmPipeline.Pipeline?,
    private val setActiveDsdPcmPipeline: (com.voxmachinaaudio.player.audio.dsd.BufferedDsdPcmPipeline.Pipeline?) -> Unit,
    private val getPendingDsdPcmPipeline: () -> com.voxmachinaaudio.player.audio.dsd.BufferedDsdPcmPipeline.Pipeline?,
    private val setPendingDsdPcmPipeline: (com.voxmachinaaudio.player.audio.dsd.BufferedDsdPcmPipeline.Pipeline?) -> Unit,
    private val getActiveSwappableSource: () -> SwappablePcmSource?,
    private val setActiveSwappableSource: (SwappablePcmSource?) -> Unit,
    private val getActiveSwappableByteSource: () -> SwappableByteSource?,
    private val setActiveSwappableByteSource: (SwappableByteSource?) -> Unit,
    private val getActiveSwappableDsdByteSource: () -> com.voxmachinaaudio.player.audio.dsd.SwappableDsdByteSource?,
    private val setActiveSwappableDsdByteSource: (com.voxmachinaaudio.player.audio.dsd.SwappableDsdByteSource?) -> Unit,
    private val getActiveTransportRegime: () -> TransportRegime?,
    /**
     * Restart the CURRENT track cold at its current position
     * (the engine's `restartCurrentColdAtCurrentPosition`, with NO backtrack, unlike `requestRegimeRebuild`'s 500 ms:
     * it preserves pause, cancels speculation and pending swaps, and dispatches
     * [QueueEvent.RestartCurrentAtPositionMs]). The answer to a queue edit that removes or replaces the next track
     * between the producer's crossing and the consumer's commit.
     */
    private val requestRestartCurrentCold: (reason: String) -> Unit,
    /**
     * Raises the decode-failure notice when the given decoder source (a pipeline's upstream) ended at
     * a change of shape: [com.voxmachinaaudio.player.engine.session.SessionLifecycleManager.noticeDecodeEndOf].
     * Called for the outgoing track at a drain-swap commit, before its pipeline is replaced.
     */
    private val noticeDecodeEndOf: (pipelineUpstream: Any?) -> Unit,
    private val getTrialJob: () -> Job?,
    private val getTrackOffsetFrames: () -> Long,
    private val setTrackOffsetFrames: (Long) -> Unit,
    private val getCurrentTrackDurationFrames: () -> Long,
    private val setCurrentTrackDurationFrames: (Long) -> Unit,
    private val getCurrentSpec: () -> StreamSpec?,
    private val getCurrentProfiles: () -> List<DescriptorProfile>,
    private val getCurrentScannerResult: () -> ScannerResult?,
    private val getCurrentDsdProfile: () -> com.voxmachinaaudio.player.audio.dsd.DsdCapabilityScanner.DacDsdProfile?,
    private val getProvisionalRejectedRates: () -> Set<Int>,
    private val getCurrentRegimeSelection: () -> RegimeSelection?,
    private val setCurrentRegimeSelection: (RegimeSelection?) -> Unit,
    private val getActiveFidelityPolicy: () -> FidelityPolicy,
    private val getDigitalVolumeEnabledLive: () -> Boolean,
    private val getDsdTransportOverrideLive: () -> com.voxmachinaaudio.player.audio.device.DsdTransportOverride,
    // The EFFECTIVE target DSD rate of the MODULATED_DSD creed for a
    // source of the given rate: the stored choice as the DAC can take it (the DAC leg: clamped down to
    // the highest rate the DAC carries, an unset store resolving to the DAC's lowest), capped by the
    // Engine-held step-down cap, lifted to the lowest admissible rate for that source. NULLABLE: null when
    // the DAC can reach no rate at or below the stored choice (or none is attached), and the classifier
    // then refuses the track typed. Read only by the classifier's PCM arm and the modulated
    // prewarm build (the same live-read shape as the override above).
    private val getModulatedTargetDsdRateEffective: (sourceRateHz: Int?) -> com.voxmachinaaudio.player.audio.dsd.DsdRate?,

    private val getWideOutputTargetLive: () -> com.voxmachinaaudio.player.common.WideOutputTarget = { com.voxmachinaaudio.player.common.WideOutputTarget.AUTO },
    private val getWhetstoneRawTruncationLive: () -> Boolean,
    private val getSessionOverrideSpec: () -> StreamSpec?,
    private val setSessionOverrideSpec: (StreamSpec?) -> Unit,
    private val getActiveDsdStreamInfo: () -> com.voxmachinaaudio.player.audio.dsd.DsdStreamInfo?,
    private val setActiveDsdStreamInfo: (com.voxmachinaaudio.player.audio.dsd.DsdStreamInfo?) -> Unit,
    private val getActiveTrackUriString: () -> String?,
    private val setActiveTrackUriString: (String?) -> Unit,
    /**
     * Mirrors [getActiveTrackUriString]/[setActiveTrackUriString]'s
     * wiring exactly, sourced from
     * [com.voxmachinaaudio.player.engine.workflow.OneFilePlaybackRequest.sourceServerId]
     * at the same three write sites. `null` for local/DLNA tracks.
     */
    private val getActiveTrackServerId: () -> String? = { null },
    private val setActiveTrackServerId: (String?) -> Unit = {},
    /**
     * Sibling mirrors of
     * [getActiveTrackServerId]/[setActiveTrackServerId], sourced from
     * [com.voxmachinaaudio.player.engine.workflow.OneFilePlaybackRequest.mimeType]/
     * [com.voxmachinaaudio.player.engine.workflow.OneFilePlaybackRequest.serverDeclaredTranscode]
     * at the identical write sites. `null`/`false` for local/DLNA tracks.
     */
    private val getActiveTrackMimeType: () -> String? = { null },
    private val setActiveTrackMimeType: (String?) -> Unit = {},
    private val getActiveTrackServerDeclaredTranscode: () -> Boolean = { false },
    private val setActiveTrackServerDeclaredTranscode: (Boolean) -> Unit = {},
    private val getPendingDsdByteSource: () -> com.voxmachinaaudio.player.audio.dsd.DsdByteSource?,
    private val getPendingDvSnapshot: () -> Boolean?,
    private val setPendingDvSnapshot: (Boolean?) -> Unit,
    private val getRecoveryBookmark: () -> com.voxmachinaaudio.player.engine.RecoveryBookmark?,
    private val setRecoveryBookmark: (com.voxmachinaaudio.player.engine.RecoveryBookmark?) -> Unit,
    private val getPendingRecoverySeekMs: () -> Long?,
    private val setPendingRecoverySeekMs: (Long?) -> Unit,
    private val getPendingStartSeekFrame: () -> Long?,
    private val setPendingStartSeekFrame: (Long?) -> Unit,
    // The ms-domain seek staged for adopt-time conversion using the new session rate.
    private val getPendingStartSeekPositionMs: () -> Long?,
    private val setPendingStartSeekPositionMs: (Long?) -> Unit,
    private val getActiveDspProcessingRateHz: () -> Int,
    private val setActiveDspProcessingRateHz: (Int) -> Unit,
    private val getActiveClassificationInput: () -> com.voxmachinaaudio.player.audio.diagnostics.ClassificationInputSnapshot?,
    private val setActiveClassificationInput: (com.voxmachinaaudio.player.audio.diagnostics.ClassificationInputSnapshot?) -> Unit,
    private val publishWorkflowSnapshot: () -> Unit,
    private val maxConsecutiveRejections: Int,
    private val getScrobbleListener: () -> com.voxmachinaaudio.player.audio.scrobble.ScrobbleEventListener?,
    private val getActiveScrobbleMetadata: () -> com.voxmachinaaudio.player.audio.scrobble.ScrobbleMetadata?,
    private val setActiveScrobbleMetadata: (com.voxmachinaaudio.player.audio.scrobble.ScrobbleMetadata?) -> Unit,
    private val setScrobbleEndedViaTransition: (Boolean) -> Unit,
    /** Returns the active session's [HotSwappableResamplerSource], or null for byte/DSD sessions.
     *  Read at T14 commit time (engine thread, inside commitGuardLock) to populate
     *  [com.voxmachinaaudio.player.engine.session.T14Request.resamplerRef]. */
    private val getSessionResampler: () -> HotSwappableResamplerSource?,
    /** The listener's PREFERRED resampler filter mode for the session (the session resampler's preference, else the
     *  stored one): the mode every probe door asks the admission ceiling under. Admission is fit-first under it: a pair
     *  the preference cannot be built for is admitted under MATHEMATICAL, and refused (E23) only when neither the preference nor MATHEMATICAL fits the pair. */
    private val getResamplerFilterMode: () -> com.voxmachinaaudio.player.audio.transform.ResamplerFilterMode,
    // Commit-time HARDWARE-normalization dB accessor (the LEADING
    // level: the track just seeded, not yet heard), read inside commitCallback. Wired by PlaybackEngine to
    // { normalizationGainDbForHvc }; why its value is unread is stated at that wiring.
    private val getReplayGainDbForHvc: () -> Float,
    // The two slider lengths, whole seconds, clamped by the engine's setter.
    // Read by [publishPassageConfig], once the session's policy has been found Wide, and by [beatOrderApplies].
    private val getTransitionSecondsLive: () -> Int = { 0 },
    private val getSkipSecondsLive: () -> Int = { 0 },
    // A library song's tempo grid, or null (no row, a stale row, a failed read). Suspends on the database: called off
    // the pacing thread only. Null (the default): no beats are ever fetched.
    private val resolveTempoGridLive: (suspend (Long) -> com.voxmachinaaudio.player.common.TempoGrid?)? = null,
    // The beat periods of library songs, for arranging a shuffle; a song with no usable grid is absent. Suspends on the
    // database. Null (the default): no shuffle is arranged.
    private val resolveTempoEndsLive: (suspend (List<Long>) -> Map<Long, BeatOrder.Ends>)? = null,
    // True while the USB pipeline owns the output. A bare volatile read: it is made under [queueLock].
    private val usbOwnsOutputLive: () -> Boolean = { false },
    private val getLaneShuffle: () -> LaneShuffle? = { null },
    // The live track level (one linear scalar) the Passage's heard law compares.
    // Read by the placement of an armed Passage, once before the normalization bracket (A) and once after (B), and by the skip's level
    // callback ([levelAtSkipMix]) for B.
    private val getPassageLevelLinear: () -> Float = { 1.0f },
    // True when the wire carries the normalization natively (DIGITAL with DVC on), so the factor can be moved.
    private val getPassageNormalizationOnWire: () -> Boolean = { false },
    // The skip's level callback. The level of a pair (A's cut pair) through the one level function, and the
    // controller's lock, under which the callback reads both levels and moves the entry. The pair's level is read only by [levelAtSkipMix];
    // the lock is also taken by the natural placement, around its two level reads.
    private val getPassageLevelOfPair: (factor: Float, ceiling: Float) -> Float = { _, _ -> 1.0f },
    private val underPassageNormLock: (body: () -> Unit) -> Unit = { it() },
    // The DAC's own volume (HARDWARE).
    // The outgoing track's LIVE leading state, as a snapshot, read with A's level at the placement (null unless the sink is HARDWARE).
    private val getLeadingHardwareSnapshot: () -> com.voxmachinaaudio.player.engine.gain.DisplayedNormalization? = { null },
    // What the heard-state resolver answers now, as a snapshot (null unless the sink is HARDWARE): the skip's outgoing capture, read by the skip fade.
    private val getPassageHeardHardwareSnapshot: () -> com.voxmachinaaudio.player.engine.gain.DisplayedNormalization? = { null },
    // A's level at the skip's mix under HARDWARE: the level function over the outgoing state the skip fade resolved for the cut's byte and carried by value.
    private val getPassageHeardLevel: (outgoing: com.voxmachinaaudio.player.engine.gain.DisplayedNormalization) -> Float = { 1.0f },
) {

    companion object {
        private const val TAG = "QueueEventBridge"

        private val WAV_MIME_TYPES = setOf("audio/wav", "audio/x-wav", "audio/wave", "audio/vnd.wave", "audio/x-pn-wav")

        /** The bound on an edit's wait for a commit in flight (see [applyQueueEvent]). */
        private const val COMMIT_WAIT_MS = 1000L

        // Lane-neutral: shown for a DSD file on EITHER lane (local file or network stream) whose container the Engine
        // refused rather than hand to a decoder that would convert it to PCM. Plain, true, no internal nouns. The
        // collapsed error card shows the FIRST sentence; the expanded card shows the whole.
        internal const val DSD_CONTAINER_REFUSED_COPY =
            "The Engine could not accept this DSD file's container, so it was not played. " +
                "The Engine will not hand it to a decoder that would convert it to PCM."
        // Lane-neutral: a recognised DSD file, on either lane, whose rate lies outside the DSD rates the Engine
        // models. Single sentence - collapsed and expanded cards read the same.
        internal const val DSD_RATE_UNMODELLED_COPY =
            "This DSD file uses a rate outside the DSD rates the Engine supports, so it was not played."

        /**
         * The error code a cold-start DSD refusal carries, keyed on the REASON: a container refusal
         * ([ProbeFailureReason.UnsupportedContainerVariant] - whatever its cause: a structural
         * refusal, an unmodelled rate, compressed DSD over a network stream (DST or WavPack-DSD),
         * or a decoder-reported DSD (network or local)) is a condition of the FILE on
         * either lane and takes the fold-exempt track-rejection code
         * [ErrorCode.SKIP_DSD_CONTAINER_REFUSED] (E35). Every other reason - every TRUE network
         * reason (open, auth, transport, transcoding) - keeps
         * [ErrorCode.NETWORK_PROBE_FAILED] (E15). The URI is never consulted: a network stream
         * whose container was refused is not a "network probe failure", and a local file never
         * reaches the network reasons at all.
         */
        internal fun dsdRefusalErrorCode(reason: ProbeFailureReason): String =
            if (reason is ProbeFailureReason.UnsupportedContainerVariant) {
                ErrorCode.SKIP_DSD_CONTAINER_REFUSED
            } else {
                ErrorCode.NETWORK_PROBE_FAILED
            }
    }


    internal val queueManager = QueueManager(emptyList())
    internal val queueCoordinator = PlaybackQueueCoordinator(queueManager)
    // @Volatile — written on Main (startQueuePlayback),
    // read/called from IO (cleanupCrossComponentFields via SLM finally).
    @Volatile internal var prewarmController: PrewarmController? = null
        private set
    // @Volatile — cancelled from shutdown() (any thread).
    @Volatile private var prewarmContextJob: Job? = null
    // @Volatile — written from Main/native worker (executeQueueCommand), read from Main (cleanupQueue).
    @Volatile private var prewarmJob: Job? = null
    // Supersession hooks for blocking NetworkInputStream
    // opens. Job.cancel() never interrupts a blocking Call.execute(); these guards let
    // the supersede/teardown sites cancel the in-flight OkHttp call directly (the
    // artFetchCall retained-Call pattern, propagated). One guard per launch; cancel()
    // latches, so a superseded launch's late registration is cancelled on arrival.
    //   startTrackOpenGuard — cancelled at executeQueueStartTrack supersede + cleanupQueue.
    //   prewarmOpenGuard    — cancelled at BeginPrewarm supersede, CancelPrewarm,
    //                         cleanupQueue, and queue-start prewarm cleanup.
    // These fields exist ONLY for the supersede/teardown sites to cancel. Launch
    // bodies NEVER read them: the guard reaches every open site
    // closure-captured / by parameter, so a superseded body keeps its OWN guard
    // even while a successor has already reassigned the field.
    @Volatile private var startTrackOpenGuard: com.voxmachinaaudio.player.network.stream.NetworkOpenGuard? = null
    @Volatile private var prewarmOpenGuard: com.voxmachinaaudio.player.network.stream.NetworkOpenGuard? = null
    // written on Main (startQueuePlayback) AND IO (cleanupQueue via
    // SLM finally). Read on IO (snapshotJob). @Volatile for cross-thread visibility.
    @Volatile internal var queueMode: Boolean = false
        private set
    // Written on three call paths; read by snapshotJob (IO) and lambda captures in
    // PlaybackEngine. AtomicLong provides visibility without @Volatile field gymnastics.
    //
    // Write semantics:
    //   - applyBoundaryTransition (pacing thread, drain-swap commit): plain .set() —
    //     pacing-thread-owned at this site; no concurrent writer.
    //   - executeQueueStartTrack (IO coroutine, job-cancel serialized): plain .set() —
    //     job-cancel guarantees single active writer.
    //   - commitPipelinePayload T14 Success (IO coroutine, continuation): monotonic-max
    //     updateAndGet { max(existing, capturedGeneration) } — closes TR7: two concurrent
    //     IO continuations for gen N+1 and gen N+2 may race; max-update ensures the field
    //     never regresses to N+1 after N+2 has been written.
    //   - cleanupQueue (IO / Main teardown): plain .set(-1L) — terminal reset; intentionally
    //     violates monotonicity by design. Known-benign: see cleanupQueue comment.
    internal val queueSessionGeneration: AtomicLong = AtomicLong(-1L)
    /**
     * The prewarm slot — one owner at any instant. Precedent: [pendingStagedDsdPipeline]. Every writer SWAPS through
     * `getAndSet` and releases what it swapped out; nothing assigns. The session
     * dispatcher's only access is [claimPrewarmPayload], called at most once per
     * launch — at context creation, or at one of its pre-launch rejection sites
     * (three, and the entry catch's skip; they release what they claim instead
     * of adopting it): from whichever
     * instant claims, the launch owns the payload (adopts it or releases it), and a
     * queue-side writer that swaps afterwards finds the slot empty.
     */
    internal val activePrewarmedPayload: java.util.concurrent.atomic.AtomicReference<SessionPayload?> =
        java.util.concurrent.atomic.AtomicReference(null)

    /**
     * Ownership-transferring claim of the prewarm slot.
     * The sole dispatcher-side slot access. Returns the parked payload, if any,
     * and leaves the slot empty; the caller owns what it receives.
     */
    internal fun claimPrewarmPayload(): SessionPayload? = activePrewarmedPayload.getAndSet(null)
    // @Volatile — written from Main AND native worker (via executeQueueCommand path).
    @Volatile private var queueStartTrackJob: Job? = null
    // queue.TR7 — single-flight ImmediateCutSwap build tracker.
    // Written exclusively on Main (synchronous phase of executeQueueImmediateCutSwap).
    // Cancel-on-supersession: each tap cancels the prior in-flight Phase A coroutine.
    // Cancel-on-cleanup: cleanupQueue() cancels and nulls this field.
    // @Volatile for cross-thread visibility (Main writes, IO reads implicitly via Job state).
    @Volatile private var activeBuildJob: Job? = null
    /** Resolved MIME from orchestrator probe — one decoder truth across all entry paths.
     *  Set after probe() succeeds. Read by drain-swap integer path. Cleared on session teardown. */
    @Volatile internal var lastResolvedMimeType: String? = null

    /**
     * Active StartTrack request's [com.voxmachinaaudio.player.audio.diagnostics.LibraryResolutionDiagnostics]
     * sidecar. Stored after generation validation in [executeQueueStartTrack],
     * before [com.voxmachinaaudio.player.engine.coordinator.CoordinatorEvent.StartRequested]
     * is dispatched. Read by [com.voxmachinaaudio.player.engine.session.SessionCreationDispatcher.adoptSession]
     * via the `activeLibraryResolution` supplier callback so the cold-start /
     * adoption seam publishes the substituted-track sidecar in `setStaticTier`.
     *
     * **Overwrite semantics:** stored
     * verbatim INCLUDING null. Each new StartTrack overwrites the prior
     * value; on a non-substituted cold start the field is null and the
     * adopted snapshot publishes null, never inheriting the prior session's
     * value.
     *
     * @Volatile — written from QueueEventBridge IO coroutine, read from
     * the SessionCreationDispatcher coroutine which runs on a sibling IO
     * scope. Visibility-only; no read-modify-write.
     */
    @Volatile internal var activeStartTrackLibraryResolution: com.voxmachinaaudio.player.audio.diagnostics.LibraryResolutionDiagnostics? = null

    /**
     * Active StartTrack request's song id (`command.request.id`; 0 for a request with no library row). Stored beside
     * [activeStartTrackLibraryResolution], at the same site and on the same terms: after generation validation, each
     * StartTrack overwrites it. Read by `SessionCreationDispatcher.launchSongId()` through the `activeStartTrackSongId`
     * supplier when the launch has no orchestrator (a cold native/DoP DSD start skips it), so the tempered reads and the
     * session builds name the request whose StartTrack passed the generation check, never the queue pointer.
     * @Volatile on the same reasoning as [activeStartTrackLibraryResolution].
     */
    @Volatile internal var activeStartTrackSongId: Long = 0L

    // Callback fired on the pacing thread inside commitCallback (§TR6(a) step 5).
    // Written once at init (Main). Read on pacing thread — @Volatile for visibility.
    //
    // The invocation is SYNCHRONOUS end-to-end: the callback widens its payload with the advanced track's songId (both call
    // sites have the advancing OneFilePlaybackRequest in scope — `command.toTrack.id` / `pendingRequest.id`, the SAME identity
    // [com.voxmachinaaudio.player.engine.session.SessionCreationDispatcher]'s `onSessionSongIdReady` passes at session BUILD
    // time), and [com.voxmachinaaudio.player.engine.PlaybackEngine]'s wiring applies the loudness gain SYNCHRONOUSLY on this
    // call, from a songId-keyed pending cache populated ahead of time by [onDrainSwapSourcePrepared] (fired at swap-PREPARE time,
    // well before this commit callback ever runs). A cache hit applies immediately; a cache miss falls through to a synchronous
    // (side-effect-free, no-DAO-read) tag-bootstrap/SafeDuck resolution using the tags already in hand, so the live state this
    // seed leaves (which the boundary publishes as the heard state, and which [getReplayGainDbForHvc]'s capture reads) always
    // holds a value resolved for THIS commit's track, never a stale one. An async read guarded by `currentGeneration` would not
    // do: `currentGeneration` never advances on a natural TRANSPORT_CYCLE drain-swap (only on a SKIP/generation-bumping event),
    // so a slow seed for A could still land after C's. `SourceMetadata` itself carries no songId (source-truth only), which is
    // why the payload is widened rather than derived from the existing parameter.
    // The third parameter is the resolution this placement's join (placeBoundary's
    // `temperedAtJoin`) or the T14 cut (`temperedAtCut`) just returned for [songId], null when that publication failed (credit
    // 0). The seed reads the credit from it, never from a re-read of the publisher or the row.
    @Volatile var onDrainSwapSourceAdvanced: ((meta: SourceMetadata?, songId: Long, tempered: com.voxmachinaaudio.player.data.loudness.TemperedResolution?) -> Unit)? = null

    // Swap-PREPARE-time prefetch trigger. Fired as early as possible in [executeQueueSwapSource] /
    // [executeQueueImmediateCutSwap] — well before the eventual (later, asynchronous) commit callback — so an async DAO read has
    // maximal lead time to land in the songId-keyed pending cache before [onDrainSwapSourceAdvanced] needs to apply it
    // synchronously. This is a PREFETCH-ONLY signal: the callee must not apply any gain here, only warm its cache —
    // [onDrainSwapSourceAdvanced] is the sole synchronous apply point. Written once at init (Main). Read on whichever thread
    // dispatches the swap-source command (Main for the coordinator path) — @Volatile for visibility.
    //
    // [swapLive] is this prepare's own cancellation fence — true while the swap that fired the prepare has not been cancelled
    // (NOT "still pending": a completed swap's fence stays true). The natural SwapSource site passes the same attemptEpoch check
    // its generationFn reads; the T14 site passes its captured-generation check, inert there because the pointer is already at
    // the target when the resolve lands (apply-now wins), unless the pointer later moves with no generation bump. The consumer
    // reads it at its own decision point and, while it holds, keeps a resolved selection for a target that is not yet the
    // current track (the natural advance defers the queue pointer to the commit, so the target is never current at landing time).
    @Volatile var onDrainSwapSourcePrepared: ((songId: Long, swapLive: () -> Boolean) -> Unit)? = null

    // The HARDWARE-normalization dispatch that ends EVERY track change but the withdrawn arm (a declared limit). Fired at the
    // audible boundary ([applyBoundaryTransition]), after the T14 cut's post-ack seed (after the ack, for a skip-fade request,
    // whose seed ran inside the skip fade), and on the generation-stale discard, each AFTER that change has published the heard state
    // (GainController.displayed). THE RULE: the hook carries no level; every HVC dispatch, this one included, reads the HEARD
    // track's level inside the dispatch mutex (GainController.heardHardwareNormalizationDb), which while a Passage's edge is
    // pending is the outgoing track's held snapshot (GainController.heardSnapshot). A stacked boundary needs no capture: its own
    // published state is what is heard, and live is then the NEXT track's. Delegates to PlaybackEngine.onHardwareRgBoundary,
    // which PlaybackService wires to the coalesced HVC SET_CUR resync. Written once at init (Main). Read on the pacing and
    // engine threads — @Volatile.
    @Volatile var onHardwareRgBoundary: (() -> Unit)? = null
    // A SECOND firing site, the Passage's edge. The session's per-chunk compare pops each queued crossfade once and fires one
    // resync (and a seek's disposal of a non-empty queue fires one more), through PacedStreamingSession.onPassageEdgeHardwareStep, which the
    // engine binds to this same hook under HARDWARE only. The rule above stands: the hook carries no level; while an edge is pending the
    // dispatch resolves the OUTGOING track's held snapshot (GainController.heardSnapshot); after a pop the next pending entry's snapshot answers,
    // otherwise `displayed`, which is live. A T14 skip's fade hands its hold over without a lapse, so its own step is the post-ack resync below.

    // The DIGITAL normalization factor's
    // boundary hooks, wired by PlaybackEngine to its GainController. The STAGING SITE IS
    // THIS FILE's drain-swap commitCallback — the only marker-setting site — never the
    // shared [onDrainSwapSourceAdvanced] callback (which the T14 path also invokes with
    // NO marker: staging there would strand the factor for the incoming track's whole
    // length). Because the cascade resampler holds a block of
    // look-ahead (62-145 ms at 44.1k -> 48k), the commit is split in two on the single
    // pacing thread. AT THE COMMIT (inside the outgoing resampler's own upstream read):
    //   pendingTransitionCount++ ALONE (the ledger says "pending" from here — seekTo,
    //   the prewarm stay-latch reset guard and GainController's pending window read it), and
    //   placeBoundary is registered with the resampler via
    //   HotSwappableResamplerSource.atOutgoingEnd at the EXACT output index where the
    //   incoming track's first frame will be emitted (ceil(framesRead * R / r) of the
    //   outgoing track, by the exact-totals law); the read that would cross that index
    //   is truncated there. AT THE BOUNDARY (the top of the read that emits track B's
    //   first frame, so session.framesEmitted == the written cursor == that index),
    //   placeBoundary runs, all under the controller's lock where noted:
    //   stageNormalizationAround { onDrainSwapSourceAdvanced } — ONE bracket
    //   (GainController.stageBoundaryAround): arm → the seed (its first write is
    //   STAGED natively on g_cumulative_written_bytes) → close in a finally (exactly
    //   one stage per boundary, even when the seed wrote nothing or threw); returns the
    //   incoming track's display state; the controller STAYS ARMED →
    //   pendingTransitions.addLast (newTrackOffsetFrames = framesEmitted, i.e. the
    //   audible boundary) →
    //   session.setBoundaryMarker(epoch) (the SAME cursor — the pacing thread is inside
    //   the read, no reservoir append can interleave) →
    //   onNormalizationBoundaryPushed (the controller's arm drops), in a finally over
    //   the whole span. An epoch mismatch at the boundary voids the placement (nothing
    //   staged, nothing pushed, no marker) and the finally takes the count back down,
    //   so count == deque.size holds again after every placement.
    // The controller's pending window is armed || count > 0 (no second ledger). Between
    // the commit and the boundary the count is > 0 while the native FIFO is still EMPTY:
    // a normalization toggle or backstop write in that window routes UPDATE_PENDING,
    // which natively falls back to a LIVE write (re-levelling the outgoing track's last
    // look-ahead, never the incoming one) and the display stays frozen until
    // onBoundaryReached; the incoming track is still staged correctly at the boundary
    // because the seed reads the toggled state.
    // Written once at init (Main); read on the pacing thread — @Volatile.
    @Volatile var stageNormalizationAround:
        ((seed: () -> Unit) -> com.voxmachinaaudio.player.engine.gain.DisplayedNormalization)? = null
    // §TR6(a), after the push (or a throw before it): GainController.boundaryPushed().
    @Volatile var onNormalizationBoundaryPushed: (() -> Unit)? = null
    // §TR6(b): the boundary's byte has been assembled natively (the factor promoted
    // there); publish the captured display state. Null payload = discarded boundary.
    @Volatile var onNormalizationBoundaryReached:
        ((com.voxmachinaaudio.player.engine.gain.DisplayedNormalization?) -> Unit)? = null
    // Marker-loss rule: the bytes a pending factor waited behind are gone, or
    // about to be (cancelSpeculation on seek/skip/jump/stop; the T14 flush). Natively
    // the newest pending factor is promoted at the reservoir FLUSH or the transport
    // reset that follows — never at the marker clear; this tells the controller.
    @Volatile var onNormalizationBoundaryCleared: (() -> Unit)? = null

    // The tempered publication's hooks, wired by
    // PlaybackEngine to its TemperedPublisher. [onTemperedJoin] runs at the ENTRY of the drain-swap's placeBoundary,
    // before the Passage HOLD/RELEASE branch and the epoch fences, so every route publishes at the join (plain, Passage
    // RELEASE and MIX, DSD continuation); a voided placement's publication is harmless, since every cancel ends at a
    // reset site. Its result rides the PendingTransition and [onTemperedBoundaryReached] shows it at §TR6(b), when B is
    // heard; the T14 cut calls the same pair at once, after the skip fade, on the bridge's coroutine. The join hooks
    // otherwise run on the pacing thread; none does I/O. Written once at init (Main) — @Volatile.
    // [onTemperedSwapPrepared] is the tempered row's PREPARE hook, fired beside [onDrainSwapSourcePrepared] at both
    // prepare sites with the same songId and fence, in every normalisation mode; it only warms the row cache.
    @Volatile var onTemperedSwapPrepared: ((songId: Long, swapLive: () -> Boolean) -> Unit)? = null
    @Volatile var onTemperedJoin: ((songId: Long) -> com.voxmachinaaudio.player.data.loudness.TemperedResolution)? = null
    @Volatile var onTemperedBoundaryReached: ((com.voxmachinaaudio.player.data.loudness.TemperedResolution?) -> Unit)? = null
    // Whether a DSD successor resolves to a running tempered stage, asked by the DSD
    // prewarm on its own build thread (a bounded read when no row is in hand). A resolvable successor's native or DoP
    // payload carries no regime, so its join is a REGIME_BREAK and its cold start demotes it: today's format-change
    // route, with its gap. Null (unwired): never resolvable.
    @Volatile var onTemperedResolvableForPrewarm: ((songId: Long) -> Boolean)? = null

    // T14(b) engine-thread post-commit callback.
    // Fired on the engine/bridge coroutine thread after T14Result.Success and the
    // post-ack generation re-check pass. Receives the new track's native input rate (Hz).
    // Written once at init (Main). Read on engine/bridge thread — @Volatile for visibility.
    @Volatile var onT14ResamplerCommitted: ((newInputRateHz: Int) -> Unit)? = null

    // §TR6(d) — Drain-swap resampler post-commit callback.
    // Fired from the IO-thread coroutine in [onSwapCommitted] (float-domain path,
    // including DSD→PCM fallback) after
    // [drainPostCallbackCommands()] completes. Receives the new track's source input rate (Hz).
    // Written once at PlaybackEngine init (Main). Read on IO thread — @Volatile for visibility.
    @Volatile var onDrainSwapResamplerCommitted: ((newInputRateHz: Int) -> Unit)? = null

    // The audible-boundary (§TR6(b)) and T14 post-ack publish of a float swap's per-track
    // source-shape stages: the Wide channel stages of the incoming track (null off Wide) and whether it is a decimated DSD.
    // The engine routes it to ClassificationTruthManager.recomputeLiveFidelity, the one live-structure republish (the
    // resampler's post-commit hooks above feed the same recompute), so the fidelity tier follows the swap.
    // Written once at PlaybackEngine init (Main). Read on the pacing / bridge thread - @Volatile for visibility.
    @Volatile var onSwapSourceShapePublished:
        ((channelTransforms: List<TransformationRequirement>?, dsdDecimated: Boolean, dsdIntermediateRateHz: Int?) -> Unit)? = null

    // §TR6(a) step 2 — post-lock command trampoline.
    // commitDrainSwap returns QueueCommands that must execute AFTER the swappable's
    // pendingLock is released (§PS3: callback fires outside pendingLock; trampoline
    // upholds the contract for future callers where lock nesting could differ).
    // Written and drained on the pacing thread within the onSwapCommitted wrappers:
    // commitCallback stores the list here; drainPostCallbackCommands() reads+clears it.
    // @Volatile — written on pacing thread, drained by the same thread in the same
    // onSwapCommitted wrapper body immediately after commitCallback returns.
    @Volatile private var pendingPostCallbackCommands: List<QueueCommand>? = null

    /** Prewarm build-time truth — "the soul." Set when prewarmed pipeline is adopted.
     *  Read by executeCreateSession for targetFrames and sourceMetadata.
     *  Null when cold-starting (engine builds its own pipeline). Cleared on session teardown. */
    @Volatile internal var prewarmSourceMetadata: SourceMetadata? = null
    /**
     * The decoder
     * that ACTUALLY produced the prewarmed integer-bypass bytes — set by
     * [tryBuildIntegerPipelineForPrewarm] at the moment it opens the real decoder,
     * carried through [PrewarmController.PipelineBuildResult] → [PrewarmContext.Ready]
     * → [QueueCommand.StartTrack.prewarmIntegerDecoderPath] → here, mirroring
     * [prewarmSourceMetadata]'s own carry shape exactly. `null` whenever no integer
     * prewarm has been built since the last reset (matches [prewarmSourceMetadata]'s
     * null-on-cold-start convention). Read by
     * [com.voxmachinaaudio.player.engine.session.SessionCreationDispatcher.tryBuildIntegerSessionFromPrewarm]
     * via closure — see that function's KDoc for why [prewarmSourceMetadata]'s own
     * `decoderPath` field is NOT sufficient on the HTTP libFLAC-first/ffmpeg-fallback arm.
     */
    @Volatile internal var prewarmIntegerDecoderPath: com.voxmachinaaudio.player.audio.diagnostics.DecoderPath? = null
    @Volatile internal var prewarmTargetFrames: Long = 0
    @Volatile internal var prewarmFileDurationMs: Long? = null
    internal val queueLock = Any()

    /**
     * Single-owner rejection ladder. Every ladder site in this file — and, via the injected closures at
     * [com.voxmachinaaudio.player.engine.PlaybackEngine], every ladder site in
     * [com.voxmachinaaudio.player.engine.session.SessionCreationDispatcher] — routes through this ONE holder, so the
     * trip-time auth verdict is always derived from the actual window of recent causes, never a counter a site can forget to
     * touch. See [RejectionLadder]'s own KDoc.
     */
    internal val rejectionLadder = RejectionLadder(threshold = maxConsecutiveRejections)

    /**
     * Single-owner claim for the inline-built DSD drain-swap pipeline between staging
     * and its resolution ({commit | cancel}).
     *
     * The three DSD SwapSource arms (DSD stream/DoP, Native, Modulated) each build a
     * [BufferedDsdByteSourcePipeline.Pipeline] inline at swap-commit time (distinct from
     * Float/Integer/DSD-PCM which are prewarm-owned). The arm claims this slot INSIDE the staging
     * hold ([stageSwapLocked]'s `prepare`, after the generation, epoch and target checks), so a
     * refused arm never touches it; the pipeline it supersedes is stopped after the hold. The slot
     * is held until exactly one of:
     *   - [onSwapCommitted] fires → pipeline becomes active; getAndSet(null) clears the slot.
     *   - A cancel/teardown/withdrawal site fires → [stopPendingStagedDsdPipeline] claims via
     *     getAndSet(null) and stops the thread.
     *
     * AtomicReference getAndSet semantics guarantee exactly one claimer; the second caller
     * gets null and is a no-op. Idempotent at all sites.
     */
    private val pendingStagedDsdPipeline =
        java.util.concurrent.atomic.AtomicReference<com.voxmachinaaudio.player.audio.dsd.BufferedDsdByteSourcePipeline.Pipeline?>(null)

    /**
     * Claim and stop the pending staged DSD pipeline, if one is present.
     *
     * Safe at all cancel and teardown call sites — the call is void/teardown context at every
     * invocation. Idempotent: AtomicReference.getAndSet(null) returns null on the second call,
     * making the stopAndJoin unreachable.
     */
    internal fun stopPendingStagedDsdPipeline() {
        pendingStagedDsdPipeline.getAndSet(null)?.stopAndJoin()
    }

    /**
     * The drain-phase target extension a staged swap has applied and its commit has not
     * yet consumed, as (generation, frames), or null. A drain-phase swap pre-extends the session's target by the
     * incoming track's span when it is staged ([stageSwapLocked], under queueLock); the commit consumes it
     * (clears this record); a non-drain swap extends at the commit and never records. [applyEditLocked]
     * reverses it with the negative span (as the Passage does) only when the record's generation is still current, so
     * a record left behind by a generation bump is ignored; it claims the record with `getAndSet` inside the
     * exclusion hold, so it is reversed at most once.
     */
    private val stagedDrainExtension = java.util.concurrent.atomic.AtomicReference<Pair<Long, Long>?>(null)

    /**
     * queue.T14 composite commit guard lock.
     *
     * Guards the generation check + [structuralConfigStale] check + regime equality
     * check as a single atomic unit immediately before enqueueing the T14 request
     * on the session via [PacedStreamingSession.enqueueImmediateCut]. Prevents a
     * second-tap generation increment, a mid-T14 RG direct-write (inside
     * [setReplayGainEnabled]), a DSD-override via [markStructuralConfigStaleIfDiverged],
     * or a fidelity-policy change via [forceStructuralConfigStale] from slipping
     * between the checks and the enqueue.
     *
     * The lock is released IMMEDIATELY
     * after the enqueue. The ack [CompletableDeferred] await() MUST happen OUTSIDE
     * the lock — Kotlin forbids suspension across `synchronized { }`, and holding
     * the lock for the full 500ms timeout would be a self-inflicted coordination
     * choke point.
     *
     * Also synchronizes the cold-start fallback path so that a stale coroutine
     * discarding its result (3b) cannot race with the cold-start path of a newer
     * coroutine on the same generation.
     */
    private val commitGuardLock = Any()

    private val _isPrewarmActive = MutableStateFlow(false)
    /**
     * True when a pre-warm pipeline is building or ready. Used to disable
     * fidelity policy changes during the prewarm window (§T11 / Law T4).
     *
     * Value sources: (1) mirror collector of the active [PrewarmController]'s
     * `isPrewarmActive` flow; (2) explicit `false` writes during teardown
     * windows where the controller has been cancelled but not yet replaced
     * ([cleanupQueue], [startQueuePlayback]).
     */
    val isPrewarmActive: StateFlow<Boolean> = _isPrewarmActive.asStateFlow()

    /**
     * The controller's own value, read synchronously: the Wide selection door must not wait for
     * the mirror collector behind [isPrewarmActive] to deliver.
     */
    internal fun isPrewarmActiveNow(): Boolean = prewarmController?.isPrewarmActive?.value == true


    internal data class PendingTransition(
        val generation: Long,
        val newTrackOffsetFrames: Long,
        val newDurationFrames: Long,
        val trackName: String,
        val request: OneFilePlaybackRequest,
        val sourceMetadata: SourceMetadata?,
        val fileDurationMs: Long?,
        val fromTrack: OneFilePlaybackRequest?,
        val epoch: Int,
        // §TR6(b): display commands (EmitTransitionEvent + PublishSnapshot) stored at
        // Phase A commit time and dispatched at Phase B (audible boundary). Ensures §D2/§D3
        // ordering (TransitionEvent before Snapshot) fires at the wire-deployed instant,
        // not at the physical source-swap instant. On the void path (track vanished),
        // commitDrainSwap returns StopSession and no PendingTransition is pushed —
        // so this field is always a non-empty success-path list when the slot is populated.
        val displayCommands: List<QueueCommand>,
        // The DAC reads the heard state, which [displayedNormalization] below carries for a stacked boundary.
        // Drain-swap Phase B: the decoder that ACTUALLY produced the swapped-in
        // integer-bypass bytes, carried from QueueCommand.SwapSource so
        // applyBoundaryTransition can reconcile [sourceMetadata] against it before
        // publishing (the float probe's decoderPath, captured in [sourceMetadata]
        // at Phase A, is stale on the HTTP libFLAC-first/ffmpeg-fallback arm).
        // Null for float/local/non-divergent swaps — reconcileIntegerDecoderLabel
        // is then a strict no-op.
        val decoderPath: DecoderPath? = null,
        // The committed modulated track's own chain
        // description, carried from the staged payload so Phase B republishes the per-track
        // modulator facts beside the source (EngineDiagnosticsPublisher.updateModulatedTrackMetadata).
        // Null for every other payload family.
        val modulatedSpec: com.voxmachinaaudio.player.audio.dsd.ModulatedStreamSpec? = null,
        // The INCOMING track's
        // display-side normalization STATE — source, sink and both linears — captured at
        // §TR6(a) (GainController.stageBoundaryAround's return) and
        // published at §TR6(b) by applyBoundaryTransition → GainController.onBoundaryReached,
        // so the card, the Legible Gain rows and the DAC's HARDWARE level
        // follow the audible boundary, not the commit, in label and gating as well as
        // value. Stacked swaps: B's boundary publishes B's state even after C's commit overwrote
        // the live fields. Null when no bracket hook is wired (tests): the boundary then
        // collapses the displayed state to live.
        val displayedNormalization: com.voxmachinaaudio.player.engine.gain.DisplayedNormalization? = null,
        // The INCOMING track's tempered resolution, published at placeBoundary's
        // entry and shown at §TR6(b) beside [displayedNormalization] (the same stacked-swap rationale). Null when no
        // hook is wired (tests) or the hook threw: the display is then left as it is.
        val displayedTempered: com.voxmachinaaudio.player.data.loudness.TemperedResolution? = null,
        val wideOutputTargetSnapshot: com.voxmachinaaudio.player.common.WideOutputTarget? = null,
        // The Wide stereo-conform stages the INCOMING track's source went through
        // (TransformationFactory.wideConformStages), captured at §TR6(a) from the staged payload and
        // republished with the source at §TR6(b) so the card's channel-conform row describes the playing
        // track. Null when no Wide conform applied (readout untouched); same stacked-swap rationale as above.
        val wideChannelTransforms: List<TransformationRequirement>? = null,
        val wideOrderWitnessed: Boolean = false,
        // Whether the INCOMING float payload is a decimated DSD ([floatSwapDsdDecimated]), captured
        // at §TR6(a) beside [wideChannelTransforms] and published with it at §TR6(b) into the structural chain (the
        // fidelity tier). Null for a non-float payload: the chain is then left as built.
        val swapDsdDecimated: Boolean? = null,
        // The same payload's decimator output rate (the structural dsdIntermediateRateHz candidate; null for PCM), carried on
        // the same hook so the intermediate rate follows the swap as the cold build sets it.
        val swapDsdIntermediateRateHz: Int? = null,
        // True for every drain-swap commit that
        // has a [fromTrack] ([audibleFromAtCommit]), under every policy and payload. Recorded at the commit under
        // queueLock, in the hold that advances the pointer ([audibleFromUnpushed]), carried here when [placeBoundary]'s
        // body pushes the transition, and read by [audibleFromTrackLocked]: the resolver behind [audibleTrack],
        // [cancelSpeculation]'s pointer return and [audibleQueueIndex]. It leaves with the transition.
        val audibleFromCommit: Boolean = false,
        // [fromTrack]'s stable queue entry id at the SwapSource dispatch (null when unknown), so
        // the pointer return resolves a duplicate request instance to its own entry.
        val fromEntryId: Long? = null,
        // The committed track's entry id, read in the commit's hold just after the pointer moved
        // onto it; the audible boundary compares it with [withdrawnCommitEntryId]. Null when unknown.
        val toEntryId: Long? = null,
        // The crossfade's stretch into this track (s and h), null when it was not beat-matched.
        val passageStretch: com.voxmachinaaudio.player.audio.diagnostics.CrossfadeStretch? = null,
    )

    internal val pendingTransitions = java.util.concurrent.ConcurrentLinkedDeque<PendingTransition>()

    /**
     * The audible track of a commit window: the commit's `fromTrack` and its stable
     * queue entry id at dispatch ([entryId] null when unknown; the pointer return then maps [track] as
     * [QueueManager.advanceTo] does).
     */
    internal data class AudibleFrom(val track: OneFilePlaybackRequest, val entryId: Long?)

    /**
     * The commit-time audible-from flag for the micro-window between the commit and the push: the commit's
     * [AudibleFrom] ([audibleFromAtCommit]), set at the commit under [queueLock] in the hold that advances the pointer
     * and raises the pending count, or null. The push moves it into [PendingTransition.audibleFromCommit] and clears it
     * in the same lock hold. Cleared with the ledger at [clearTransitionsForSessionAdoption], [cancelSpeculation],
     * [resetSessionScopedFields] and [rollbackUnpushedBoundary]. Guarded by [queueLock].
     */
    private var audibleFromUnpushed: AudibleFrom? = null

    /**
     * The stale-rail guard: the coordinator's [PlaybackQueueCoordinator.queueLoadEpoch] (a load or a continuous
     * current-track removal) as of the last PUBLISHED queue snapshot. Written at the one publish choke point,
     * [publishedSnapshotLocked], under [queueLock], in the same hold that rebuilds the snapshot. Compared with the live
     * load epoch per event by [staleRailEventName]; never cleared, so no path can leave it pinned. Guarded by
     * [queueLock].
     */
    private var publishedLoadEpoch: Long = 0L

    /**
     * The name of [event] when it addresses the queue by an index or entry id (`JumpTo`, `RemoveTrack`,
     * `RemoveTrackByEntryId`, `MoveTrack`) and the last published snapshot predates the current queue load (a pick's or
     * a continuous current-track removal's cut is pending), else null. The caller then drops the event, so a rail index
     * or entry id from the old queue is never resolved against the new one: an index (`JumpTo`, `MoveTrack` by
     * displayed index, `RemoveTrack` by raw index) names whichever entry sits there after the load. Within a removal's
     * cut the load epoch is bumped on the same queue, whose entries keep their ids, so a stale `RemoveTrackByEntryId`
     * would still resolve; this guard is what drops it. Derived at each call from two epochs; there is no latch and
     * nothing to clear: any publish of the new queue, by whichever path, records the epoch and ends the guard. Reads
     * [publishedLoadEpoch] and the coordinator's epoch, so the caller must hold [queueLock] (it takes none itself;
     * [dropsStaleRailEvent] is the caller that does). Exhaustive, no `else`: a new [QueueEvent] must be classified here.
     */
    private fun staleRailEventName(event: QueueEvent): String? {
        val name = when (event) {
            is QueueEvent.JumpTo -> "JumpTo"
            is QueueEvent.RemoveTrack -> "RemoveTrack"
            is QueueEvent.RemoveTrackByEntryId -> "RemoveTrackByEntryId"
            is QueueEvent.MoveTrack -> "MoveTrack"
            is QueueEvent.PlayQueue, QueueEvent.SkipNext, is QueueEvent.SkipPrevious,
            is QueueEvent.SetRepeatMode, is QueueEvent.SetShuffleMode,
            is QueueEvent.AppendTracks, is QueueEvent.InsertAfterCurrent,
            is QueueEvent.WithdrawnCommitBoundary, QueueEvent.Stop, is QueueEvent.PrewarmUpdated,
            is QueueEvent.SessionTerminated, is QueueEvent.PacingUpdate, is QueueEvent.RestartCurrentAtFrame,
            is QueueEvent.RestartCurrentAtPositionMs -> return null
        }
        return name.takeIf { isRailStaleLocked() }
    }

    /** True while the last published snapshot predates the current queue load. Caller holds [queueLock]. */
    private fun isRailStaleLocked(): Boolean = publishedLoadEpoch < queueCoordinator.queueLoadEpoch

    /**
     * Logs and reports a stale-rail drop for [event]: true when [event] must be dropped. The one log line per
     * dropped event names it and the stale epoch (the published one, below the live load epoch).
     */
    private fun dropsStaleRailEvent(event: QueueEvent): Boolean {
        val (name, published, live) = synchronized(queueLock) {
            Triple(staleRailEventName(event), publishedLoadEpoch, queueCoordinator.queueLoadEpoch)
        }
        if (name == null) return false
        Log.i(TAG, "Stale rail: $name dropped (published queue epoch=$published < load epoch=$live); the pick's or removal's cut has not published the new queue")
        return true
    }

    /**
     * The entry id of a committed track the listener removed inside its commit window
     * ([removeCommittedCurrentLocked]), or null. [handleBoundaryEvent] withdraws the transition whose
     * [PendingTransition.toEntryId] matches it (no display, no scrobble) and raises [QueueEvent.WithdrawnCommitBoundary]
     * toward [withdrawnSuccessorEntryId]. Cleared with the ledger, as [audibleFromUnpushed] is, and by the two
     * rollbacks when they take back the transition it names. Guarded by [queueLock].
     */
    private var withdrawnCommitEntryId: Long? = null

    /**
     * The removed track's successor in play order, read before the removal (null: none, so the
     * queue ends after the sounding track). A later window removal of that successor replaces it with its own
     * successor. Set, read and cleared with [withdrawnCommitEntryId]. Guarded by [queueLock].
     */
    private var withdrawnSuccessorEntryId: Long? = null

    /** Clears the commit-window removal record. Caller holds [queueLock]. */
    private fun clearWithdrawnCommitLocked() {
        withdrawnCommitEntryId = null
        withdrawnSuccessorEntryId = null
    }

    /**
     * The commit window's [AudibleFrom] while the commit-time flag is set (from the commit until A's audible marker),
     * else null. The oldest pending transition decides when one is pushed; the unpushed flag covers the micro-window
     * before it. Caller holds [queueLock].
     */
    private fun audibleFromLocked(): AudibleFrom? {
        val oldest = pendingTransitions.peekFirst() ?: return audibleFromUnpushed
        val from = oldest.fromTrack
        return if (oldest.audibleFromCommit && from != null) AudibleFrom(from, oldest.fromEntryId) else null
    }

    /** The commit window's audible `fromTrack`, else null. The one definition behind [audibleTrack]. Caller holds [queueLock]. */
    private fun audibleFromTrackLocked(): OneFilePlaybackRequest? = audibleFromLocked()?.track

    /**
     * The track the listener hears: the commit's `fromTrack` while the commit-time flag is set (section 6(a) has
     * already advanced the queue pointer to B), else [QueueManager.currentTrack]. Taken under [queueLock].
     */
    internal fun audibleTrack(): OneFilePlaybackRequest? = synchronized(queueLock) {
        audibleFromTrackLocked() ?: queueManager.currentTrack()
    }

    /**
     * The raw queue index of [audibleTrack] for the recovery bookmark readers, mapped by its entry id when known
     * (else by identity, as [QueueManager.advanceTo] maps it). With the flag clear, or when the audible track has left
     * the queue, it is today's `queueManager.snapshot().currentIndex` unchanged.
     */
    internal fun audibleQueueIndex(): Int = synchronized(queueLock) {
        val from = audibleFromLocked()
        val mapped = when {
            from == null -> -1
            from.entryId != null -> queueManager.rawIndexOfEntryId(from.entryId)
            else -> queueManager.indexOfTrack(from.track)
        }
        if (mapped >= 0) mapped else queueManager.snapshot().currentIndex
    }
    internal val pendingTransitionCount = AtomicInteger(0)
    internal val cancellationEpoch = AtomicInteger(0)

    /**
     * Result of building a cold DSD payload for queue StartTrack.
     */
    private data class DsdPayloadResult(
        val payload: SessionPayload.StreamPayload,
        val targetFrames: Long,
        val fileDurationMs: Long?,
        val sourceMetadata: SourceMetadata,
    )

    // DSD MIME type sets — single source of truth in DsdMimeTypes; imported here for
    // local readability. DSD_GENERIC_MIMES includes audio/x-dsd
    // (foobar2000 server) via DsdMimeTypes.DSD_GENERIC_MIMES.
    private val DSD_DSF_MIMES get() = com.voxmachinaaudio.player.audio.dsd.DsdMimeTypes.DSD_DSF_MIMES
    private val DSD_DFF_MIMES get() = com.voxmachinaaudio.player.audio.dsd.DsdMimeTypes.DSD_DFF_MIMES
    private val DSD_GENERIC_MIMES get() = com.voxmachinaaudio.player.audio.dsd.DsdMimeTypes.DSD_GENERIC_MIMES

    /**
     * The cold-start-owned typed DSD failure stamp.
     *
     * **Writers — exactly two sinks, both cold start's, both through [coldStartFailureSink]
     * and so the guarded writer [recordDsdParseFailure].**
     * (i) The DEFAULT sink of [tryParseDsdHeaderSuspending] (`failureSink == null`, the
     *     cold-start sites in [executeQueueStartTrack]): the stamp is CLEARED at the top of
     *     every scheme and a probe failure (failed header fetch, structural container
     *     refusal on either lane) is stamped.
     * (ii) The cold-start call of [buildDsdStreamPayload], which passes the same cold-start
     *     sink: its HTTP-failure arms, its compressed-over-network arm, and its
     *     unmodelled-rate arm stamp the field for the track cold start is starting.
     * There is NO other writer. Prewarm and immediate-cut write nothing shared: the probe
     * stage ([probeDsdHeaderOrRefuse]) and the payload stage ([buildDsdPrewarmPayload], which
     * hands [buildDsdStreamPayload] a CAPTURING sink) refuse by throwing, so a prewarm racing
     * the current track's cold start, or an immediate-cut open that fails after a successor's
     * clear, cannot overwrite what cold start is about to read.
     *
     * **Readers — the two cold doors** in [executeQueueStartTrack]: the parse-failure door
     * (read immediately after the probe returns null) and the build-failure door (read
     * after [buildDsdStreamPayload] returns null). If set, the door mints the typed
     * `EngineError` and routes through the rejection ladder instead of falling through to
     * the orchestrator.
     *
     * The synchronous [tryParseDsdHeader] HTTP-denial branch does NOT write this
     * field — HTTP denial there is a deliberate gate, not a parse error.
     *
     * Written on Dispatchers.IO (executeQueueStartTrack coroutine).
     * Read on Dispatchers.IO — normally the same coroutine, but a SUPERSEDED
     * StartTrack body runs CONCURRENTLY with its successor (start-track jobs
     * cancel without joining), so this field is genuinely cross-coroutine. Writes are therefore guard-gated: see
     * [recordDsdParseFailure] — a cancelled lane never writes, so a superseded
     * body's late failure cannot land between the successor's clear and read
     * and misroute a playable track into the failure ladder.
     * @Volatile for cross-coroutine visibility.
     */
    @Volatile private var lastDsdParseFailure: com.voxmachinaaudio.player.engine.workflow.ProbeFailureReason? = null

    /**
     * Sole write path for [lastDsdParseFailure] on guarded lanes.
     * A latched [openGuard] means THIS body was superseded — its failure is the
     * supersede itself and must not pollute the shared field the successor owns.
     *
     * A `null` [reason] CLEARS the field (the probe clears
     * the stale stamp at the top of every scheme) through the SAME guard - a superseded
     * lane's clear must not erase a stamp its successor already wrote.
     */
    private fun recordDsdParseFailure(
        reason: com.voxmachinaaudio.player.engine.workflow.ProbeFailureReason?,
        openGuard: com.voxmachinaaudio.player.network.stream.NetworkOpenGuard?,
    ) {
        if (openGuard?.isCancelled == true) {
            if (reason != null) {
                Log.i(TAG, "DSD parse failure suppressed (lane superseded): ${reason.displayMessage()}")
            }
            return
        }
        lastDsdParseFailure = reason
    }

    /**
     * The cold-start-owned failure sink: reports a typed
     * refusal into [lastDsdParseFailure] through the guarded writer [recordDsdParseFailure],
     * suppressed when [openGuard] shows the lane was superseded. The ONE shape both cold-start
     * writers share - the header probe's default sink and the cold-start payload builder's sink.
     */
    private fun coldStartFailureSink(
        openGuard: com.voxmachinaaudio.player.network.stream.NetworkOpenGuard?,
    ): (ProbeFailureReason) -> Unit = { reason -> recordDsdParseFailure(reason, openGuard) }


    /**
     * A newly adopted session has no bytes belonging to the previous transition ledger.
     * Invalidate that ledger atomically with rollback/placement, so a late old callback cannot
     * decrement or populate the new session's ledger. The adoption path owns transport
     * replacement and normalization capture; do not clear native markers on its newly installed
     * session or repeat the normalization hook here.
     */
    internal fun clearTransitionsForSessionAdoption() {
        synchronized(queueLock) {
            fenceLedgerLocked()
        }
    }

    /**
     * Clears the transition ledger (the pending transitions and their count, the commit-time audible-from flag, the
     * window-removal record) and bumps [cancellationEpoch], so a commit or boundary callback still in flight from before
     * the fence finds itself stale. Touches neither the queue pointer nor any native marker. Caller holds [queueLock].
     *
     * The caller's duty: it guarantees that a reservoir flush or a transport reset follows, which drops the native
     * boundary markers and promotes the pending normalization factor, and that the controller's cleared hook
     * ([onNormalizationBoundaryCleared]) runs at that continuation. [cancelSpeculation] does both itself.
     */
    private fun fenceLedgerLocked() {
        pendingTransitions.clear()
        pendingTransitionCount.set(0)
        audibleFromUnpushed = null
        clearWithdrawnCommitLocked()
        cancellationEpoch.incrementAndGet()
    }

    /**
     * §SC16: Cancel speculative future. Does not touch the session or the coordinator, with one exception: the
     * commit window's pointer return (every drain-swap commit; queue.L1). Section 6(a) advanced the queue pointer to B at the commit while A's tail still
     * sounds until the audible boundary, so when the commit-time audible-from flag is set (any drain-swap commit with a
     * `fromTrack`, pushed or in the micro-window before the push; see [audibleFromLocked]) the pointer is returned to
     * A under [queueLock], before the ledger clears, and the queue snapshot is republished after the lock. The return
     * resolves A by its queue entry id when known ([QueueManager.advanceToEntryId], failing closed if that entry has
     * left the queue: no fallback to identity), and by `advanceTo(A)` (identity, then value) only when the id is
     * unknown. A later command (seek, skip, previous, jump, the rebuild restart) then resolves against the audible
     * track. With the flag clear the pointer is untouched; if A has left the queue the return fails and today's
     * behaviour stands.
     *
     * Callers: the public queue API (Main: skip, previous, jump, a continuous pick in [startQueuePlayback], and a continuous current-track removal in [removeCurrentOrEdit]), the engine's seek and rebuild restarts (the command context), and the commit-window removal's boundary
     * act ([postWithdrawnCommitBoundary], the bridge's IO scope).
     *
     * Returns true when the pointer was returned: [jumpToQueueIndex] carries it on the jump, so a
     * tap on the sounding track restarts it instead of meeting the same-index short-circuit.
     */
    internal fun cancelSpeculation(): Boolean {
        val republish = synchronized(queueLock) {
            val returned = returnPointerToAudibleLocked()
            pendingTransitions.clear()
            pendingTransitionCount.set(0)
            audibleFromUnpushed = null
            clearWithdrawnCommitLocked()
            cancellationEpoch.incrementAndGet()
            (getActiveSession() as? com.voxmachinaaudio.player.engine.session.PacedStreamingSession)?.clearBoundaryMarkers()
            if (returned) queueCoordinator.snapshot() else null
        }
        if (republish != null) executeQueueCommand(QueueCommand.PublishSnapshot(republish))
        // The controller's window closes here. The NATIVE
        // pending factor is NOT promoted by the marker clear (this runs on the caller's
        // thread, never the pacing thread, ahead of the pacing thread's flush — promoting here would re-level the outgoing
        // tail for the dispatch latency); it is promoted at the flush or transport
        // reset every caller of this method ends in (seek and the rebuild restart with
        // pending transitions → StopSession/StartTrack; skip/jump, the continuous pick
        // and current-track removal and the commit-window removal's boundary jump → T14 flush
        // or cold-start teardown; stop, and that
        // boundary act with no successor → session close) — see nativeClearBoundaryMarkers
        // for the caller table.
        onNormalizationBoundaryCleared?.invoke()
        return republish != null
    }

    /**
     * Returns the queue pointer to the track still sounding when a drain-swap commit has advanced it (the commit-time
     * audible-from flag, see [audibleFromLocked]): by queue entry id when known ([QueueManager.advanceToEntryId], failing
     * closed if that entry has left the queue), otherwise by one backward `advanceTo` (identity, then value). With the
     * flag clear the pointer is untouched. True when the pointer was returned. Does not clear the ledger and does not
     * republish the snapshot; the caller owns both. Caller holds [queueLock].
     */
    private fun returnPointerToAudibleLocked(): Boolean {
        val audible = audibleFromLocked()
        return when {
            audible == null -> false
            audible.entryId != null -> queueManager.advanceToEntryId(audible.entryId)
            else -> queueManager.advanceTo(audible.track)
        }
    }


    // The transition ledger's engine-wide race cures, which hold under every fidelity policy: queueLock around cancelSpeculation,
    // handleBoundaryEvent and placeBoundary (a ghost PendingTransition, a negative count); these two rollback
    // helpers (a count leaked by a throw, or by check-then-act); the commit callback's epoch+count transaction
    // (a count stuck at 1); the attemptEpoch stale fence in generationFn and the commit callback (a skip or
    // cancel before the generation bump commits an extra track); and the cancellationEpoch bumps at session
    // adoption and teardown (a late old-session callback cannot move the new session's ledger).
    // A rollback takes back a transition that will never reach a boundary, so a window-removal record
    // naming it ([withdrawnCommitEntryId], by the committed entry's id) goes with it.
    private fun rollbackUnpushedBoundary(epoch: Int, toEntryId: Long?) {
        synchronized(queueLock) {
            if (cancellationEpoch.get() == epoch) {
                pendingTransitionCount.decrementAndGet()
                audibleFromUnpushed = null
                if (toEntryId != null && toEntryId == withdrawnCommitEntryId) clearWithdrawnCommitLocked()
            }
        }
    }

    private fun rollbackMarkedBoundary(transition: PendingTransition, epoch: Int) {
        synchronized(queueLock) {
            if (pendingTransitions.remove(transition) && cancellationEpoch.get() == epoch) {
                pendingTransitionCount.decrementAndGet()
                if (transition.toEntryId != null && transition.toEntryId == withdrawnCommitEntryId) clearWithdrawnCommitLocked()
            }
        }
    }

    /** §SC11: Handle a single boundary event, polled from the native worker by the pacing thread (PacedStreamingSession). */
    internal fun handleBoundaryEvent(epoch: Int) {
        var withdrawn = false
        var successorEntryId: Long? = null
        val pending = synchronized(queueLock) {
        // §SC25: Epoch guard
        if (epoch < cancellationEpoch.get()) {
            Log.i(TAG, "Boundary event stale (epoch=$epoch < cancel=${cancellationEpoch.get()})")
            return
        }
        val next = pendingTransitions.pollFirst()
        if (next == null) {
            Log.w(TAG, "Boundary event with no pending transition (epoch=$epoch)")
            return
        }
        pendingTransitionCount.decrementAndGet()
        // Is this the committed track the listener removed in its window? Taken with the poll,
        // with the successor the removal recorded.
        withdrawn = next.toEntryId != null && next.toEntryId == withdrawnCommitEntryId
        if (withdrawn) {
            successorEntryId = withdrawnSuccessorEntryId
            clearWithdrawnCommitLocked()
        }
        next
        }
        // §SC24: Generation guard
        if (pending.generation != queueCoordinator.currentGeneration.get()) {
            Log.i(TAG, "Boundary transition discarded (gen stale: ${pending.generation})")
            // The native factor was still promoted at this byte; the
            // controller's pending count must follow it even though the display phase
            // is discarded (null → displayed collapses to live).
            onNormalizationBoundaryReached?.invoke(null)
            // B is audible and no other dispatch follows this discard; the dispatch reads the heard state
            // the line above just published (see the hook's declaration).
            onHardwareRgBoundary?.invoke()
            return
        }
        if (withdrawn) {
            // The outgoing track has finished whole. The removed track's display
            // phase is withdrawn (no snapshot, no transition event, no scrobble: it never becomes the displayed track),
            // the controller follows the promoted native factor as the discard above does, and the session moves on to
            // the removed track's successor, or the queue ends. The removed track's first moments sound until then.
            Log.i(TAG, "Boundary transition withdrawn: '${pending.trackName}' was removed in its commit window")
            onNormalizationBoundaryReached?.invoke(null)
            postWithdrawnCommitBoundary(pending.fromTrack, successorEntryId, pending.generation)
            return
        }
        applyBoundaryTransition(pending)
    }

    /**
     * Carries out a commit-window removal at its audible boundary. The boundary fires
     * on the pacing thread (which polls the native worker's events); this hands the act to [scope], the bridge's own scope
     * (Dispatchers.IO, as PlaybackEngine builds it; the prewarm collector dispatches its events there too), so the pacing thread never runs
     * a queue command. It acts as a skip does: [cancelSpeculation] first, which voids any commit stacked behind the
     * withdrawn one (the pointer return then fails, by entry id or by identity alike, because such a commit's
     * `fromTrack` is the removed track, which the queue no longer holds), then [QueueEvent.WithdrawnCommitBoundary].
     * That event carries [generation] (the generation at the boundary), and its handler re-verifies it under
     * [queueLock], so a navigation landing after the boundary is never followed by a second cut. The pre-check here
     * only spares the [cancelSpeculation] call on a navigation already seen. With a successor, the handler takes the
     * T14 door (or its cold-start fall-through, Modulated's Withheld Cut door included); with none, the queue ends.
     */
    private fun postWithdrawnCommitBoundary(fromTrack: OneFilePlaybackRequest?, successorEntryId: Long?, generation: Long) {
        scope.launch {
            if (!queueMode || queueCoordinator.currentGeneration.get() != generation) {
                Log.i(TAG, "Commit-window removal act dropped: generation moved since the boundary ($generation)")
                return@launch
            }
            cancelSpeculation()
            dispatchQueueEvent(QueueEvent.WithdrawnCommitBoundary(fromTrack, successorEntryId, generation))
        }
    }

    /**
     * The one Wide re-stamp: under Wide, the published selection
     * takes the Wide pair the committed track was built at ([snapshot]; null = the commit carries none, no
     * re-stamp). Shared by the drain-swap boundary ([applyBoundaryTransition]) and the T14 cut commit.
     */
    private fun restampWideOutputTarget(snapshot: com.voxmachinaaudio.player.common.WideOutputTarget?) {
        if (getActiveFidelityPolicy() != FidelityPolicy.WIDE || snapshot == null) return
        val selected = getCurrentRegimeSelection() as? RegimeSelection.Selected ?: return
        setCurrentRegimeSelection(selected.copy(wideOutputTargetSnapshot = snapshot))
    }

    /**
     * §TR6(b) — Audible-boundary display phase. Applies deferred display-side state at
     * the instant the native reservoir wire-deploys the boundary marker (reservoir-depth
     * later than the causal commit at §TR6(a)).
     *
     * **Terminology legend.** In this file, `Phase A` ≡ §TR6(a) causal commit inside
     * [commitCallback]; `Phase B` ≡ §TR6(b) audible-boundary display commit inside
     * this function. The two names are used interchangeably in surrounding comments.
     *
     * All causal state (queue identity, source URI, RG re-seed, prewarm fields,
     * session description) moved to Phase A ([commitCallback]) per §TR6(a).
     * Only display-surface fields that must remain audible-boundary-deferred live here —
     * fields that, if advanced earlier, would expose the track boundary to the user
     * before it is audible:
     *
     *  - Source metadata (bit depth, sample rate, codec) — must fire before the
     *    [displayCommands] loop so [staticDiag.source] is coherent with the
     *    [PublishSnapshot] emitted inside that loop.
     *  - queueSessionGeneration + currentTrackGeneration (both advance together for
     *    [MediaSyncProjection] generation-coherence gate — must stay paired).
     *  - setTrackOffsetFrames + setCurrentTrackDurationFrames (seek-bar base/range).
     *  - Scrobble transition (Last.fm doctrine: at audibly-starting boundary).
     *  - PublishSnapshot + TrackTransitionEvent emission (UI flourishes fire here).
     *
     * §SC24 generation guard fires before entering here (see [handleBoundaryEvent]).
     */
    private fun applyBoundaryTransition(pending: PendingTransition) {
        restampWideOutputTarget(pending.wideOutputTargetSnapshot)
        // Queue advanced successfully in Phase A — apply display-side state.
        setTrackOffsetFrames(pending.newTrackOffsetFrames)
        setCurrentTrackDurationFrames(pending.newDurationFrames)
        queueSessionGeneration.set(pending.generation)
        // Write session's track-generation token so
        // subsequent pacing emissions carry a generation that matches the queue
        // snapshot. `pending.generation` is the authoritative value for this
        // drain-swap commit; NOT coordinator.currentGeneration.get() (which could
        // race with a concurrent skip).
        //
        // Null-session safety: if getActiveSession() returns null
        // (e.g., session died between Phase A commitCallback and Phase B fire), the `?.`
        // skip is safe. queueSessionGeneration = pending.generation (written above) is
        // the canonical source for subsequent cold-start adoption; SessionCreationDispatcher
        // reads queueSessionGeneration() in adoptSession. No coherence hazard.
        // Pacing-thread-owned at this site (single writer); monotonicAdvanceTrackGeneration
        // is equivalent to a plain set here, and is used uniformly across all write sites.
        (getActiveSession() as? PacedStreamingSession)
            ?.monotonicAdvanceTrackGeneration(pending.generation)
        // §TR6(b) drain-swap scrobble seam.
        // End the prior track session, set the transition flag (so cleanupSessionState
        // does not double-fire onTrackSessionEnded), then begin the incoming track.
        getScrobbleListener()?.onTrackSessionEnded()
        setScrobbleEndedViaTransition(true)
        val incomingMeta = pending.request.scrobbleMetadata
        setActiveScrobbleMetadata(incomingMeta)
        getScrobbleListener()?.onTrackSessionStarted(incomingMeta, java.time.Instant.now())
        // §TR6(b): source metadata — display-surface field; fires at the audible boundary.
        // Must precede displayCommands so staticDiag.source is coherent with the
        // PublishSnapshot emitted by that loop. Ordering is load-bearing.
        // Drain-swap arm: pending.sourceMetadata carries the
        // FLOAT PROBE's decoderPath; reconcile against pending.decoderPath (the
        // decoder ACTUALLY built for this swap) at the instant the label becomes
        // user-visible, so the Pipeline Card never renders a decoder that did not
        // produce the DAC bytes. Strict no-op when pending.decoderPath is
        // null or already agrees.
        pending.sourceMetadata?.let {
            val publishedSource = reconcileIntegerDecoderLabel(it, pending.decoderPath)
            // A modulated commit republishes the per-track modulator facts WITH the source in one
            // atomic update: the wire is track-independent, the chain is not.
            val modulatedSpec = pending.modulatedSpec
            if (modulatedSpec != null) {
                diagnosticsPublisher.updateModulatedTrackMetadata(publishedSource, modulatedSpec)
            } else {
                // The Wide conform stages of the incoming track, captured at §TR6(a), ride with its source.
                diagnosticsPublisher.updateSourceMetadata(
                    publishedSource,
                    channelTransforms = pending.wideChannelTransforms,
                    dsdiffChannelOrderWitnessed = pending.wideOrderWitnessed,
                )
            }
        }
        // The incoming float track's channel stages and DSD decimation reach the structural
        // chain, so the fidelity tier follows the audible boundary (the same instant the readout above does).
        pending.swapDsdDecimated?.let {
            onSwapSourceShapePublished?.invoke(pending.wideChannelTransforms, it, pending.swapDsdIntermediateRateHz)
        }
        // `diag.T1` static-tier publish seam.
        // Forwarded verbatim from the incoming OneFilePlaybackRequest, INCLUDING
        // null. Overwrites prior session's value; never OR-ed. A non-substituted
        // track following a substituted track publishes null, never inheriting.
        diagnosticsPublisher.updateLibraryResolution(pending.request.libraryResolution)
        diagnosticsPublisher.updatePassageStretch(pending.passageStretch)
        // The DIGITAL factor itself was promoted
        // natively at this boundary's byte; here the DISPLAYED normalization (the card's
        // figure and the Legible Gain rows) follows it, from the state captured at
        // §TR6(a). Fires BEFORE the display commands so the snapshot they publish
        // already carries the incoming track's displayed gain,
        // and in its own try/catch so neither a throwing hook nor a throwing display
        // command below can leave the controller's window open past this boundary.
        try {
            onNormalizationBoundaryReached?.invoke(pending.displayedNormalization)
        } catch (t: Throwable) {
            Log.w(TAG, "applyBoundaryTransition: onNormalizationBoundaryReached threw — continuing", t)
        }
        // B's tempered resolution is shown now, when B is heard.
        try {
            onTemperedBoundaryReached?.invoke(pending.displayedTempered)
        } catch (t: Throwable) {
            Log.w(TAG, "applyBoundaryTransition: onTemperedBoundaryReached threw — continuing", t)
        }
        // §TR6(b) / §D2 / §D3: Dispatch display commands (EmitTransitionEvent before PublishSnapshot)
        // stored from Phase A's commitDrainSwap return value. Fires at the audible boundary —
        // UI flourishes (art transition, BP badge) and MediaSession snapshot update here.
        try {
            for (cmd in pending.displayCommands) {
                executeQueueCommand(cmd)
            }
        } finally {
            // §TR6(b) HARDWARE-normalization resync. It carries no level: the dispatch
            // reads the heard state onNormalizationBoundaryReached published above (B's own capture when another boundary
            // is stacked behind it), per the rule at the hook's declaration. Fires AFTER the display commands so the UI
            // snapshot already reflects the incoming track; in a `finally` and isolated, as at the T14 cut, so a throwing
            // display command cannot leave the DAC at the outgoing track's level (the throw still propagates).
            runCatching { onHardwareRgBoundary?.invoke() }
                .onFailure { Log.w(TAG, "applyBoundaryTransition: onHardwareRgBoundary threw — continuing", it) }
        }
        // The audible boundary has passed - the new track is current in every sense, so
        // the writer-side pair (queue-current entry, queue-next entry) is recomputed and published. After the whole sequence
        // above, outside queueLock (handleBoundaryEvent released it) and pendingLock (§PS3). Fenced inside.
        publishPassageConfig("boundary")
        Log.i(TAG, "Boundary transition applied: '${pending.trackName}' (offset=${pending.newTrackOffsetFrames})")
    }


    /**
     * Recompute the Passage config and publish it to the live session. The pacing thread reads it once per chunk
     * (engagement); the arm's validation reads none of it (arch.DSP.1(b)).
     *
     * Publish sites (each calls here, after the causal sequence it follows and outside [queueLock] and the
     * swappable's `pendingLock`): the session's transport settling (session start,
     * [PacedStreamingSession.onTransportSettled]); every audible boundary ([applyBoundaryTransition]); the T14
     * ack ([executeQueueImmediateCutSwap]); queue changes ([dispatchQueueEvent]); an arranged shuffle ([landBeatOrder]); and the engine's policy,
     * transport and slider changes ([com.voxmachinaaudio.player.engine.PlaybackEngine]). As none holds
     * either lock, the lock order below is never inverted.
     *
     * **Off Wide the cost is one policy read and the NONE store**: [PassageEligibility.evaluate] is inline and
     * reads the session's own classified policy first, before the sliders, the sink, the diagnostics, the queue
     * peek or any lock. A throw anywhere (including the session lookup) publishes [PassageConfig.NONE] and is
     * logged; only a [VirtualMachineError] (out of memory, stack overflow) or a [CancellationException] escapes.
     *
     * **Serialized under [passagePublishLock]** (the whole body: the session lookup, the evaluation and the
     * store), so two concurrent publishers cannot interleave their read and store and leave the older read
     * as the last writer. Lock order: [passagePublishLock] outermost, then [queueLock] (taken briefly inside
     * [passageNextFacts]); no caller holds [queueLock] on entry. The pacing thread's per-chunk read of
     * `passageConfig` stays a lock-free volatile read; nothing is added to the byte path.
     *
     * @param site a short label for the log line only.
     */
    internal fun publishPassageConfig(site: String) {
        synchronized(passagePublishLock) {
            var session: PacedStreamingSession? = null
            try {
                val live = getActiveSession() as? PacedStreamingSession ?: return
                session = live
                val config = PassageEligibility.evaluate(
                    policyClassifiedUnder = live.policyClassifiedUnder,
                    transitionSeconds = getTransitionSecondsLive,
                    skipSeconds = getSkipSecondsLive,
                    session = { passageSessionFacts(live) },
                    next = { passageNextFacts(live) },
                )
                live.passageConfig = if (config.naturalEligible) config.copy(beats = passageBeats()) else config
            } catch (t: Throwable) {
                // Fatal errors and cancellation are not swallowed (the repo's pattern: BufferedDsdByteSourcePipeline).
                if (t is VirtualMachineError || t is CancellationException) throw t
                Log.w(TAG, "publishPassageConfig($site) threw - publishing NONE: ${t.message}", t)
                session?.passageConfig = PassageConfig.NONE
            }
        }
    }

    /**
     * The dedicated leaf monitor of the Passage publish. Same idiom as
     * `GainController.pushNormalizationLocked` / `normLock` and `ClassificationTruthManager.mutateDynamicTruth`:
     * one private monitor serializes a read-compute-store so the last writer is the latest reader.
     * Lock order: this monitor is OUTERMOST, then [queueLock]; nothing that holds [queueLock] may take it.
     */
    private val passagePublishLock = Any()

    // The one (outgoing, next) pair of library songs whose beats were asked for. Guarded by [passagePublishLock].
    private class PairBeats(val pair: Pair<Long, Long>) {
        var beats: PassageBeats? = null
    }

    private var pairBeats: PairBeats? = null

    /**
     * The written and next tracks' beats, when both are library songs whose rows have been read. A pair not yet asked
     * for is read once, on IO, and the config republished; a row written after that read is not read again for the pair.
     * Called under [passagePublishLock].
     */
    private fun passageBeats(): PassageBeats? {
        val resolve = resolveTempoGridLive ?: return null
        val (outgoing, next) = synchronized(queueLock) { queueManager.currentTrack() to queueManager.nextTrack() }
        if (outgoing == null || next == null || !outgoing.isLibrarySong() || !next.isLibrarySong()) return null
        val pair = outgoing.id to next.id
        pairBeats?.let { if (it.pair == pair) return it.beats }
        val asked = PairBeats(pair).also { pairBeats = it }
        scope.launch(Dispatchers.IO) {
            val a = resolve(pair.first)?.tail
            val b = resolve(pair.second)?.head
            if (a == null || b == null || !(a.periodSec > 0.0 && b.periodSec > 0.0)) return@launch
            val current = synchronized(passagePublishLock) {
                asked.beats = PassageBeats(a, b)
                pairBeats === asked
            }
            if (current) publishPassageConfig("tempo")
        }
        return null
    }

    private fun OneFilePlaybackRequest.isLibrarySong(): Boolean = id != 0L && sourceServerId == null

    /**
     * Run [block] holding [passagePublishLock]. The monitor is re-entrant, so a block may call
     * [publishPassageConfig]. The engine's `setPassageSliders` makes its two slider stores AND its republish
     * inside this, so no publisher can read between the two stores (the torn slider pair).
     */
    internal fun <T> underPassagePublishLock(block: () -> T): T = synchronized(passagePublishLock, block)

    /**
     * The session facts, read live. Called only for a Wide session with L or S above 0.
     *
     * **The writer-side pair.** The Passage's pair is the track being WRITTEN to the ring and the track that
     * will be written next, not the audible one: §TR6(a) advances the queue pointer to B at commit, while A is
     * still audible. So the outgoing duration is the queue's CURRENT entry's declared duration, read the same
     * way as the next entry's ([declaredFramesOf]); never [getCurrentTrackDurationFrames], which follows the
     * audible boundary. The outgoing source is [prewarmSourceMetadata] (set at adoption and at every §TR6(a)
     * swap commit, so it is the written track's), falling back to the diagnostics source when none was set
     * (a cold start with no prewarm, where the audible and written tracks are one).
     */
    private fun passageSessionFacts(session: PacedStreamingSession): PassageSessionFacts {
        val source = prewarmSourceMetadata ?: diagnosticsPublisher.diagnostics.value.source
        val written = synchronized(queueLock) { queueManager.currentTrack() }
        return PassageSessionFacts(
            floatPayloadDomain = session.isFloatPayloadDomain,
            reservoirTransport = session.isReservoirTransportLive,
            outputRateHz = session.outputRateHz,
            sourceKind = passageSourceKindOf(source),
            sourceRateHz = source?.sampleRateHz ?: 0,
            outgoingDurationFrames = written?.let { declaredFramesOf(it, session.outputRateHz) },
        )
    }

    /**
     * The writer-side pair's second half: the queue's next entry, under a brief [queueLock] peek (the shape
     * of `PlaybackService.currentSharedQueueSnapshot`). Called only for a Wide session with the natural fade
     * otherwise possible. Its pair partner is [passageSessionFacts]'s queue-current entry, read under the same
     * pointer, so the two cannot straddle a §TR6(a) advance of their own accord.
     */
    private fun passageNextFacts(session: PacedStreamingSession): PassageNextFacts? =
        synchronized(queueLock) {
            val entryId = queueManager.nextEntryId() ?: return@synchronized null
            val request = queueManager.nextTrack() ?: return@synchronized null
            PassageNextFacts(
                entryId = entryId,
                durationFrames = declaredFramesOf(request, session.outputRateHz),
                // A queue entry declares a source only when the catalog does (network); a local entry's
                // source is probed at prewarm, after this publish.
                sourceKind = request.advertisedSamplingRate?.let { PassageSourceKind.PCM },
                sourceRateHz = request.advertisedSamplingRate,
                prewarmThresholdMs = PrewarmController.prewarmThresholdMsFor(request.uriString),
            )
        }

    /** A queue entry's DECLARED duration (library tag or catalog hint) in output frames, or null when unknown. */
    private fun declaredFramesOf(request: OneFilePlaybackRequest, outputRateHz: Int): Long? =
        (request.scrobbleMetadata?.durationMs ?: request.durationMs)
            ?.takeIf { it > 0L }
            ?.let { it * outputRateHz.toLong() / 1000L }

    private fun passageSourceKindOf(source: SourceMetadata?): PassageSourceKind =
        if (source?.decoderPath == DecoderPath.DSD_DSF_PARSER || source?.decoderPath == DecoderPath.DSD_DFF_PARSER) {
            PassageSourceKind.DSD
        } else {
            PassageSourceKind.PCM
        }

    /** True for the [QueueEvent]s that change which track is next (contents, order, repeat or shuffle). */
    private fun changesQueueOrder(event: QueueEvent): Boolean = when (event) {
        is QueueEvent.PlayQueue, QueueEvent.SkipNext, is QueueEvent.SkipPrevious,
        is QueueEvent.SetRepeatMode, is QueueEvent.SetShuffleMode,
        is QueueEvent.AppendTracks, is QueueEvent.InsertAfterCurrent, is QueueEvent.JumpTo,
        is QueueEvent.RemoveTrack, is QueueEvent.RemoveTrackByEntryId, is QueueEvent.MoveTrack,
        is QueueEvent.WithdrawnCommitBoundary -> true
        QueueEvent.Stop, is QueueEvent.PrewarmUpdated, is QueueEvent.SessionTerminated,
        is QueueEvent.PacingUpdate, is QueueEvent.RestartCurrentAtFrame,
        is QueueEvent.RestartCurrentAtPositionMs -> false
    }

    /**
     * The edits that bump no generation and yet can change the true next track: repeat and shuffle mode, insert-after-current, move, remove (non-current: a current removal bumps the
     * generation and cancels the prewarm itself; the helper's generation check leaves it alone), and append (under
     * shuffle). Navigation events (play, skip, jump, stop) bump the generation and withdraw by that bump, so they are
     * not here. Exhaustive, no `else`: a new [QueueEvent] must be classified here, as in [changesQueueOrder].
     */
    private fun editsTrueNext(event: QueueEvent): Boolean = when (event) {
        is QueueEvent.SetRepeatMode, is QueueEvent.SetShuffleMode,
        is QueueEvent.AppendTracks, is QueueEvent.InsertAfterCurrent,
        is QueueEvent.RemoveTrack, is QueueEvent.RemoveTrackByEntryId, is QueueEvent.MoveTrack -> true
        is QueueEvent.PlayQueue, QueueEvent.SkipNext, is QueueEvent.SkipPrevious, is QueueEvent.JumpTo,
        is QueueEvent.WithdrawnCommitBoundary, QueueEvent.Stop, is QueueEvent.PrewarmUpdated,
        is QueueEvent.SessionTerminated, is QueueEvent.PacingUpdate, is QueueEvent.RestartCurrentAtFrame,
        is QueueEvent.RestartCurrentAtPositionMs -> false
    }

    /**
     * The navigations that act on the queue as it stands. The trigger is a non-empty ledger in the event's dispatch hold:
     * for a navigation that cancelled, a commit landed between its cancel and this hold and moved the pointer; for a queue
     * start, which cancels nothing, the old session's ledger outlived it. [applyQueueEvent] then returns the pointer and
     * clears the ledger before the event applies. Exhaustive, no `else`: a new [QueueEvent] must be classified here. The
     * withdrawn-commit boundary carries its own pointer return and the removals take the edit path, so neither is here.
     *
     * Admission rule: a member's intent is defined from the sounding track, and it bumps the generation on every branch
     * after a late fence. An event with a branch that does not bump must force that branch off, as [QueueEvent.JumpTo]
     * does through `pointerReturned`.
     */
    private fun cancelsLateCommit(event: QueueEvent): Boolean = when (event) {
        is QueueEvent.PlayQueue, QueueEvent.SkipNext, is QueueEvent.SkipPrevious, is QueueEvent.JumpTo,
        QueueEvent.Stop, is QueueEvent.RestartCurrentAtFrame, is QueueEvent.RestartCurrentAtPositionMs -> true
        is QueueEvent.SetRepeatMode, is QueueEvent.SetShuffleMode,
        is QueueEvent.AppendTracks, is QueueEvent.InsertAfterCurrent,
        is QueueEvent.RemoveTrack, is QueueEvent.RemoveTrackByEntryId, is QueueEvent.MoveTrack,
        is QueueEvent.WithdrawnCommitBoundary, is QueueEvent.PrewarmUpdated,
        is QueueEvent.SessionTerminated, is QueueEvent.PacingUpdate -> false
    }

    /** What an edit's withdrawal captured INSIDE the lock holds, to be cleaned up OUTSIDE them (blocking or async work). */
    private class WithdrawCleanup(
        val stagedDsd: com.voxmachinaaudio.player.audio.dsd.BufferedDsdByteSourcePipeline.Pipeline?,
        val prewarmJob: Job?,
        val openGuard: com.voxmachinaaudio.player.network.stream.NetworkOpenGuard?,
        val controllerAttempt: PrewarmContext?,
    )

    /**
     * The result of one locked attempt to apply an edit, and of applying an event ([applyQueueEvent] hands it to
     * [dispatchQueueEvent]). [deferred] means a commit was in flight and nothing was applied.
     */
    private class EditOutcome(
        val commands: List<QueueCommand>,
        val cleanup: WithdrawCleanup?,
        val deferred: Boolean = false,
        /**
         * True when an edit removed or
         * replaced the next track inside the join window (the producer has crossed, the consumer has not yet committed).
         * The bytes of the next track already run through the live track's one decimator and cannot be withdrawn, so
         * [dispatchQueueEvent] restarts the current track cold once the edit's own commands have run. The decision rides
         * the return value on the dispatching thread's stack, so no other thread's dispatch can consume it.
         */
        val restartCold: Boolean = false,
    )

    /** Run [block] inside the active swappable's commit exclusion; with no active swappable, as if no commit is in flight. */
    private fun <T> withSwapExcluded(block: (commitInFlight: Boolean, discardPending: () -> Unit) -> T): T {
        getActiveSwappableSource()?.let { s -> return s.withCommitExcluded { f -> block(f, s::cancelPendingSwap) } }
        getActiveSwappableByteSource()?.let { s -> return s.withCommitExcluded { f -> block(f, s::cancelPendingSwap) } }
        getActiveSwappableDsdByteSource()?.let { s -> return s.withCommitExcluded { f -> block(f, s::cancelPendingSwap) } }
        return block(false) {}
    }

    private fun anyCommitInFlight(): Boolean =
        getActiveSwappableSource()?.isCommitInFlight == true ||
            getActiveSwappableByteSource()?.isCommitInFlight == true ||
            getActiveSwappableDsdByteSource()?.isCommitInFlight == true

    /**
     * Applies [event] under [queueLock]. An edit
     * that can change the true next track runs inside the active swappable's commit exclusion, so it lands either wholly
     * BEFORE the physical swap (cancelling the staged swap in the same hold) or wholly AFTER the commit's queue hold
     * (where it is a window edit). While a commit is in flight (the swap decided, its
     * callback not yet returned) the edit is NOT applied: [queueLock] is released, the wait is bounded by
     * [COMMIT_WAIT_MS] (polling [anyCommitInFlight]), and the edit is retried. The commit callback takes [queueLock]
     * itself, so it can never be waiting on this thread, which holds nothing while it waits. On timeout the edit is
     * applied without the exclusion (no withdrawal), and the overrun is logged. The 1 s bound is a deliberate limit; its known cost: past 1 s the edit applies unexcluded, which can pass over an
     * inserted track or, when the staged track is removed, take the void path and stop.
     *
     * Any other event is applied in one [queueLock] hold. For a navigation ([cancelsLateCommit]: play, skip, previous,
     * jump, stop, the two restarts) whose hold finds the ledger non-empty (for a navigation that cancelled, a commit
     * landed between its cancel and this hold; for a queue start, which cancels nothing, the old session's ledger
     * outlived it), the hold first returns the pointer to the sounding track ([returnPointerToAudibleLocked]) and fences
     * the ledger ([fenceLedgerLocked], one epoch bump), then applies the event. A jump so returned carries
     * `pointerReturned`, so it restarts the sounding track instead of meeting the same-index short-circuit. With an empty
     * ledger the event applies as it was.
     */
    private fun applyQueueEvent(event: QueueEvent): EditOutcome {
        if (!editsTrueNext(event)) {
            return EditOutcome(
                synchronized(queueLock) {
                    val late = cancelsLateCommit(event) && pendingTransitionCount.get() > 0
                    if (late) {
                        returnPointerToAudibleLocked()
                        fenceLedgerLocked()
                        Log.i(TAG, "Navigation hold found a commit ledger; pointer returned, ledger cleared")
                    }
                    val applied = if (late && event is QueueEvent.JumpTo) event.copy(pointerReturned = true) else event
                    removeCommittedCurrentLocked(applied) ?: queueCoordinator.onEvent(applied)
                },
                cleanup = null,
            )
        }
        val deadlineNs = System.nanoTime() + COMMIT_WAIT_MS * 1_000_000L
        var overran = false
        while (true) {
            val outcome = synchronized(queueLock) { applyEditLocked(event, mayDefer = !overran) }
            if (outcome.deferred) {
                while (anyCommitInFlight()) {
                    if (System.nanoTime() >= deadlineNs) {
                        Log.w(TAG, "Queue edit waited ${COMMIT_WAIT_MS}ms for a commit in flight; applying without exclusion")
                        overran = true
                        break
                    }
                    Thread.sleep(2)
                }
                continue
            }
            outcome.cleanup?.let { runWithdrawCleanup(it) }
            return outcome
        }
    }

    /**
     * One locked attempt (caller holds [queueLock]). Inside the swappable's exclusion: the true next track is read before
     * the edit and compared after (the one predicate is [QueueManager.trueNextEntryId]). The withdrawal acts ONLY when
     * the true next changed, no commit is pending or in flight (a pending transition belongs to the commit window),
     * no T14 is in flight (the latch is its suppression), and the edit moved no generation (a navigation or
     * current-track removal already cancelled the prewarm and re-armed the latch itself). It then, in this same hold:
     * cancels the staged swap, reverses the drain-phase extension once (the record is claimed with `getAndSet`) and clears
     * the drain-swap signal, claims the staged DSD pipeline, and clears the prewarm latch and context. It bumps neither
     * the generation nor any epoch (the media-session position is gated on the generation, queue.S1-S2).
     */
    private fun applyEditLocked(event: QueueEvent, mayDefer: Boolean): EditOutcome =
        withSwapExcluded { commitInFlight, discardPending ->
            // The join window (crossed, not yet committed). Inside the swappable's exclusion the ticket cannot
            // cross, so this read is exact. The edit is applied now, never deferred and never withdrawn: if it changes
            // the true next track, the bytes already running cannot be taken back and the current track restarts cold;
            // if it does not, the commit lands as planned. The restart is for an edit that leaves the CURRENT entry as it
            // was: an edit that changes the current entry (removing the current track) has its own route - a new
            // current track, started by the edit's own commands - and restarting THAT track at the old one's position
            // would be wrong.
            if (getActiveSwappableSource()?.isJoinCrossed == true) {
                val currentBefore = queueManager.currentEntryId()
                val trueNextBefore = queueManager.trueNextEntryId()
                val applied = removeCommittedCurrentLocked(event) ?: queueCoordinator.onEvent(event)
                return@withSwapExcluded EditOutcome(
                    applied, null,
                    restartCold = queueManager.currentEntryId() == currentBefore &&
                        queueManager.trueNextEntryId() != trueNextBefore,
                )
            }
            if (commitInFlight && mayDefer) return@withSwapExcluded EditOutcome(emptyList(), null, deferred = true)
            val trueNextBefore = queueManager.trueNextEntryId()
            val generationBefore = queueCoordinator.currentGeneration.get()
            val applied = removeCommittedCurrentLocked(event) ?: queueCoordinator.onEvent(event)
            val withdraws = !commitInFlight &&
                queueManager.trueNextEntryId() != trueNextBefore &&
                pendingTransitionCount.get() == 0 &&
                !queueCoordinator.isImmediateCutPending &&
                queueCoordinator.currentGeneration.get() == generationBefore
            if (!withdraws) return@withSwapExcluded EditOutcome(applied, null)
            val cleanup = withdrawStagedSwapLocked(discardPending)
            queueCoordinator.withdrawPrewarmIntent()
            Log.i(TAG, "Staged swap withdrawn: the true next track changed (no generation or epoch bump)")
            EditOutcome(applied, cleanup)
        }

    /**
     * The one body of a staged-swap withdrawal (shared with the pick and the arranged shuffle). The caller holds `synchronized(queueLock) { withSwapExcluded { ... } }` (the lock OUTSIDE,
     * the swap exclusion inside it) with no commit in flight, and passes that hold's
     * `discardPending`. In this same hold: cancels the staged swap, reverses the drain-phase extension once (claimed
     * with `getAndSet`; only when its generation is still current) and clears the drain-swap signal, then claims the
     * staged DSD pipeline. Returns the references to clean up OUTSIDE the locks ([runWithdrawCleanup], or for the pick
     * the claimed pipeline's `stopAndJoin`). It does not touch the prewarm latch or context: each caller owns that.
     */
    private fun withdrawStagedSwapLocked(discardPending: () -> Unit): WithdrawCleanup {
        discardPending()
        val extension = stagedDrainExtension.getAndSet(null)
        val session = getActiveSession() as? com.voxmachinaaudio.player.engine.session.PacedStreamingSession
        if (session != null) {
            if (extension != null && extension.first == queueCoordinator.currentGeneration.get()) {
                session.extendTargetFrames(-extension.second)
            }
            session.clearDrainSwapPending()
        }
        return WithdrawCleanup(
            stagedDsd = pendingStagedDsdPipeline.getAndSet(null),
            prewarmJob = prewarmJob,
            openGuard = prewarmOpenGuard,
            controllerAttempt = prewarmController?.context?.value,
        )
    }

    /**
     * A continuous pick withdraws the OLD queue's staged swap and its
     * staged DSD pipeline as a pair, in `synchronized(queueLock) { withSwapExcluded { ... } }` ([withdrawStagedSwapLocked]).
     * A bare [stopPendingStagedDsdPipeline] would stop a source the active swappable could still commit. With a commit
     * in flight nothing is touched: the commit's epoch fence (bumped by [cancelSpeculation]) and the T14 cut own it, and
     * the pick never waits. The claimed pipeline is RETURNED, not stopped: its `stopAndJoin` blocks, so the entry stops
     * it after its dispatch, in the entry's `finally` (the prewarm latch is set by then): bounded, and on the caller's
     * thread, so the caller blocks for it after the dispatch; nothing else waits on it.
     * The prewarm latch is the coordinator's ([PlaybackQueueCoordinator] `handlePlayQueue` cancels the prewarm itself),
     * and the entry's teardown cancels the prewarm job, guard and controller.
     */
    private fun withdrawStagedSwapForPick(): com.voxmachinaaudio.player.audio.dsd.BufferedDsdByteSourcePipeline.Pipeline? =
        synchronized(queueLock) {
            withSwapExcluded { commitInFlight, discardPending ->
                if (commitInFlight) null else withdrawStagedSwapLocked(discardPending).stagedDsd
            }
        }

    /**
     * The tempered slider crossed 0 on a DSD session, so a staged
     * successor's regime (native continuation, or the REGIME_BREAK that demotes it) was decided for the other side of 0.
     * The withdrawal of [applyEditLocked], by the same body and the same terms (no commit in flight, the join not crossed,
     * no pending transition, no T14): the staged swap is withdrawn and the prewarm intent cleared, so the next pacing
     * tick re-stages the successor under the slider now held. With any term false nothing is touched and the successor
     * joins as staged: a native successor then publishes identity under the fixed-regime rule, and a demoted one plays
     * through its cold start, which re-decides the demotion. Bumps no generation and no epoch. Returns true on a
     * withdrawal.
     */
    internal fun withdrawStagedSuccessorForTemperedCrossing(): Boolean {
        val cleanup = synchronized(queueLock) {
            withSwapExcluded { commitInFlight, discardPending ->
                val withdraws = !isHandOverOpen(commitInFlight) && !queueCoordinator.isImmediateCutPending
                if (!withdraws) return@withSwapExcluded null
                withdrawStagedSwapLocked(discardPending).also { queueCoordinator.withdrawPrewarmIntent() }
            }
        } ?: return false
        Log.i(TAG, "Staged successor withdrawn: the tempered slider crossed 0 on a DSD session (no generation or epoch bump)")
        runWithdrawCleanup(cleanup)
        return true
    }

    /**
     * One track is handing over to the next: a commit in flight, the join crossed, or a transition pending. The caller
     * holds [queueLock] with the swappable's exclusion inside it and passes that hold's `commitInFlight`.
     */
    private fun isHandOverOpen(commitInFlight: Boolean): Boolean =
        commitInFlight || getActiveSwappableSource()?.isJoinCrossed == true || pendingTransitionCount.get() != 0

    // What one ask was made against. [needsShuffle]: the shuffle button was ON, so the answer is dropped once it is
    // OFF. [generation]: a pending cut is one the order may be arranged under only while this is still current.
    private class BeatAsk(
        val entryIds: List<Long>,
        val songIds: List<Long?>,
        val generation: Long,
        val needsShuffle: Boolean,
    )

    /**
     * True when a shuffle is arranged by tempo: a crossfade length is set, and either USB owns the output under Wide or
     * the Android path owns it under Heretical.
     */
    internal fun beatOrderApplies(): Boolean =
        (getTransitionSecondsLive() > 0 || getSkipSecondsLive() > 0) &&
            (usbOwnsOutputLive() && getActiveFidelityPolicy() == FidelityPolicy.WIDE || isLaneShuffle())

    private fun isLaneShuffle(): Boolean = getLaneShuffle()?.isLive == true

    /** The ask of a press that turned shuffle on, or of a queue start, made on the Android path, whose queue is not dispatched here. */
    internal fun askBeatOrderForLane(shuffled: Boolean = false) {
        if (isLaneShuffle()) askBeatOrder(shuffled)
    }

    /**
     * Ask for the upcoming part of the shuffle to be arranged by tempo. Called after the shuffle's own dispatch has
     * returned: the queue is read here, in one [queueLock] hold, and the beats on IO ([landBeatOrder]). A queue start
     * asks only when its list is [shuffled] or the shuffle button is ON; a press asks only while the button is ON.
     */
    private fun askBeatOrder(shuffled: Boolean = false) {
        val resolve = resolveTempoEndsLive ?: return
        val ask = synchronized(queueLock) {
            val shuffleOn = queueManager.shuffleMode == ShuffleMode.ON
            if (!(shuffled || shuffleOn) || !beatOrderApplies()) return
            val window = queueManager.displayWindow(BeatOrder.MAX_ARRANGED)
            if (window.size < 2) return
            BeatAsk(
                entryIds = window.map { it.entryId },
                songIds = window.map { entry -> entry.request.takeIf { it.isLibrarySong() }?.id },
                generation = queueCoordinator.currentGeneration.get(),
                needsShuffle = shuffleOn,
            )
        }
        val wanted = ask.songIds.filterNotNull().distinct()
        if (wanted.isEmpty()) return
        scope.launch(Dispatchers.IO) {
            val ends = try {
                resolve(wanted)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Beat order: the tempo read failed; the order stands (${e.message})", e)
                return@launch
            }
            val inOrder = ask.songIds.map { id -> id?.let { ends[it] } }
            // Which of the two applies is known only in the landing's hold.
            val fromCurrent = BeatOrder.picks(inOrder[0], inOrder.drop(1))
            val fromNext = BeatOrder.picks(inOrder[1], inOrder.drop(2))
            if (fromCurrent.any { it != 0 } || fromNext.any { it != 0 }) landBeatOrder(ask, fromCurrent, fromNext)
        }
    }

    /**
     * Arrange the queue [ask] was read from, or drop the answer whole. It takes [queueLock] with the swap exclusion
     * inside, never waits, keeps the current entry and every entry id, and moves no generation or epoch. Dropped when
     * [beatOrderApplies] is false, the shuffle button that asked is OFF, the entries differ from those read, or a cut
     * is pending from a later generation than the one read. A cut pending from the generation read is arranged under:
     * the current entry is already its target and the pointer does not move. Nothing is withdrawn then, as for an edit,
     * and while the new queue is not yet published the cut publishes it.
     *
     * [fromCurrent] arranges every upcoming entry. While one track is handing over to the next, [fromNext] applies
     * instead: the next entry keeps its place and the order starts from it, so the true next does not change.
     */
    private fun landBeatOrder(ask: BeatAsk, fromCurrent: IntArray, fromNext: IntArray) {
        var publish = false
        var cleanup: WithdrawCleanup? = null
        // On the Android path nothing is cut, staged, prewarmed or published here: its session reads the queue itself.
        val lane = getLaneShuffle()?.takeIf { it.isLive }
        val applied = synchronized(queueLock) {
            withSwapExcluded { commitInFlight, discardPending ->
                if (!beatOrderApplies()) return@withSwapExcluded false
                if (ask.needsShuffle && queueManager.shuffleMode != ShuffleMode.ON) return@withSwapExcluded false
                val window = queueManager.displayWindow(BeatOrder.MAX_ARRANGED)
                if (window.map { it.entryId } != ask.entryIds) return@withSwapExcluded false
                val cutPending = lane == null && queueCoordinator.isImmediateCutPending
                if (cutPending && queueCoordinator.currentGeneration.get() != ask.generation) return@withSwapExcluded false
                val held = lane?.isHandOverOpen ?: isHandOverOpen(commitInFlight)
                val picks = if (held) fromNext else fromCurrent
                if (picks.all { it == 0 }) return@withSwapExcluded false
                val trueNextBefore = queueManager.trueNextEntryId()
                val first = window.first().displayIndex + if (held) 2 else 1
                for (i in picks.indices) {
                    if (picks[i] != 0) queueManager.moveDisplayEntry(first + i + picks[i], first + i)
                }
                if (lane == null && !cutPending && queueManager.trueNextEntryId() != trueNextBefore) {
                    cleanup = withdrawStagedSwapLocked(discardPending)
                    queueCoordinator.withdrawPrewarmIntent()
                    Log.i(TAG, "Staged swap withdrawn: the arranged shuffle changed the true next track")
                }
                // A pending cut whose queue is not yet on screen publishes the arranged queue itself.
                publish = lane == null && !(cutPending && isRailStaleLocked())
                true
            }
        }
        if (!applied) return
        if (lane != null) {
            lane.onArranged()
            return
        }
        cleanup?.let { runWithdrawCleanup(it) }
        if (publish) executeQueueCommand(QueueCommand.PublishSnapshot(synchronized(queueLock) { queueCoordinator.snapshot() }))
        publishPassageConfig("queue")
    }

    /** Publish the queue as it stands, after the output returns to USB: its edits meanwhile were not published here. */
    internal fun publishQueueAfterReturn() {
        if (synchronized(queueLock) { queueManager.currentTrack() } == null) return
        executeQueueCommand(QueueCommand.PublishSnapshot(synchronized(queueLock) { queueCoordinator.snapshot() }))
    }

    /** The blocking or async half of a withdrawal, against references CAPTURED in the hold; a re-fire's attempt is never touched. */
    private fun runWithdrawCleanup(cleanup: WithdrawCleanup) {
        cleanup.prewarmJob?.cancel()
        cleanup.openGuard?.cancel()
        prewarmController?.cancelIfCurrent(cleanup.controllerAttempt)
        cleanup.stagedDsd?.stopAndJoin()
    }

    /**
     * A Passage transition's pre-built display commands, with the one-shot
     * transition event restated as a crossfade. The coordinator is Passage-blind (its `_transitionPolicy` stays
     * PREWARMED_HARD_CUT), so a transition that really mixes is reported here: only the event dispatched at THIS
     * boundary (§TR6(b), the instant the mix begins to sound) names CROSSFADE. The snapshot the coordinator publishes
     * names it by the coordinator's own read-only projection while the mix sounds (the session's mix span, derived every
     * pacing tick and withdrawn at once when the session ends; the coordinator's `_transitionPolicy` is never altered). Every other transition, and every Passage that forfeited or did not
     * arm, keeps what the coordinator built.
     */
    private fun reportedAsCrossfade(commands: List<QueueCommand>): List<QueueCommand> = commands.map { command ->
        when (command) {
            is QueueCommand.EmitTransitionEvent ->
                command.copy(event = command.event.copy(transitionType = TransitionPolicy.CROSSFADE))
            else -> command
        }
    }

    /**
     * §TR6(a) step 2 — post-lock command trampoline drain.
     *
     * Called by each [onSwapCommitted] wrapper immediately after [commitCallback] returns,
     * on the pacing thread, after the swappable's `pendingLock` has been released (§PS3).
     * Reads and clears [pendingPostCallbackCommands], then executes each command via
     * [executeQueueCommand].
     *
     * On the normal success path, [commitCallback] stores null here (display commands are
     * carried in [PendingTransition.displayCommands] for §TR6(b) Phase B dispatch). The
     * trampoline fires only on the void path (track vanished: [QueueCommand.StopSession] +
     * [QueueCommand.PublishSnapshot]) or when the gen re-verify guard short-circuits.
     *
     * The slot is cleared unconditionally at the top of each [commitCallback] invocation
     * (before any branch), so the normal success path leaves it null and the drain is a
     * no-op. The generation re-verify guard (step 1) and the void path each populate it
     * ([QueueCommand.StopSession] + [QueueCommand.PublishSnapshot]) for the trampoline to drain.
     */
    private fun drainPostCallbackCommands() {
        val commands = pendingPostCallbackCommands ?: return
        pendingPostCallbackCommands = null
        for (cmd in commands) {
            executeQueueCommand(cmd)
        }
    }


    /**
     * @param startMark The mark token of the start attempt a
     *   [QueueEvent.SessionTerminated] belongs to (captured from
     *   [EngineDiagnosticsPublisher.markSessionStarting] at
     *   [executeQueueStartTrack] entry), or null when the terminal originates
     *   outside a start coroutine. A null-mark terminal does NOT clear the
     *   starting phase here — its clear
     *   responsibility lives with the dispatcher, verified per dispatcher:
     *   - This bridge's own 17 SessionTerminated dispatch sites all pass the
     *     captured [executeQueueStartTrack] mark; none dispatches null.
     *   - SessionCreationDispatcher's 13 pre-assembly abort sites (all inside
     *     `executeCreateSession`, including the launched job's Guardrail-2
     *     branch) clear at their own sites via
     *     `dispatchSessionTerminatedWithStartClear` with a flow-entry mark
     *     from [EngineDiagnosticsPublisher.currentSessionStartMark] — a
     *     superseded flow's clear no-ops instead of extinguishing a newer
     *     start's STARTING (the defect an unconditional null-clear
     *     would carry).
     *   - SessionLifecycleManager's sole queue terminal (the session-run
     *     coroutine's `finally`) is post-assembly: its attempt's STARTING was
     *     already resolved by [EngineDiagnosticsPublisher.setStaticTier] at
     *     adoption, and the dispatch is generation-guarded besides — no clear
     *     is owed.
     *   - Stop / reset keep their own explicit unconditional clears at the
     *     publisher API ([executeQueueStopSession] entry, resetSession /
     *     reset). Null remains unconditional AT THE PUBLISHER.
     */
    internal fun dispatchQueueEvent(event: QueueEvent, startMark: Long? = null) {
        // A mark-carrying SessionTerminated (COMPLETED / STOPPED /
        // SKIPPED / ERROR) resolves ITS OWN in-flight start attempt — clear the typed
        // starting state BEFORE coordinator processing, so an auto-advance StartTrack
        // command executed below re-marks it cleanly for the next track. This is the
        // single choke point every terminal exit in executeQueueStartTrack flows
        // through (probe-fail, pipeline-fail, DSD parse/build failure, outer-catch,
        // halt ladder), so no per-site instrumentation is needed.
        // The clear is mark-token-guarded — a CANCELLED start's
        // late terminal dispatch (its coroutine has no suspension point between the
        // supersede-cancel and this dispatch, e.g. the no-spec branch) carries its
        // own stale mark and NO-OPS instead of extinguishing the NEW start's
        // STARTING (see SessionStartClearGuard's KDoc for the exact interleave).
        // A NULL-mark terminal does not clear here at all —
        // external dispatchers own their clears (see the @param KDoc's per-dispatcher
        // ledger; SessionStartClearGuard.terminalClearsAtChokePoint is the pinned
        // pure rule).
        if (event is QueueEvent.SessionTerminated &&
            SessionStartClearGuard.terminalClearsAtChokePoint(startMark)
        ) {
            diagnosticsPublisher.clearSessionStarting(startMark)
        }
        // The one guard site for the four rail-addressed events.
        if (dropsStaleRailEvent(event)) return
        val applied = applyQueueEvent(event)
        for (command in applied.commands) {
            executeQueueCommand(command)
        }
        // After the edit's own commands, restart the current track at its current position.
        if (applied.restartCold) {
            requestRestartCurrentCold("Queue edit inside the join window")
        }
        // A queue change (contents, order, repeat, shuffle) may change the next track.
        // After the event's commands, outside queueLock. PacingUpdate and the like are excluded by type, so
        // the per-tick event costs one type test.
        if (changesQueueOrder(event)) publishPassageConfig("queue")
    }

    /**
     * A removal aimed at the committed current track inside its commit
     * window. The window is the bridge's to see, since it holds the ledger: a commit pending
     * ([pendingTransitionCount] > 0), its audible-from flag set ([audibleFromLocked]), and the removal resolving to the
     * raw current index, which the commit moved ahead onto the committed track while the outgoing one still sounds
     * (a raw current that IS the sounding track is an ordinary removal). An ordinary current-track removal would stop the
     * session there and cut the outgoing tail. Instead:
     *  1. BEFORE the removal, the removed track's successor in play order is read ([QueueManager.nextEntryId]: shuffle
     *     order, Repeat ALL's wrap; none under Repeat ONE or when it wraps to itself), and treated as none when it is
     *     the sounding track, which must never replay;
     *  2. the entry leaves the queue shape now, and the pointer is placed on that successor by entry id, or on the
     *     sounding track when there is none ([PlaybackQueueCoordinator.removeCommittedCurrent]); the session runs on;
     *  3. the committed track's id ([withdrawnCommitEntryId]) and the successor ([withdrawnSuccessorEntryId]) are
     *     recorded, so its audible boundary withdraws it and moves on to the successor, or ends the queue
     *     ([handleBoundaryEvent]).
     * The first such removal in a window names the committed track; a later removal of the successor it left current
     * keeps that name (the successor was never committed) and records the successor's own successor. Every other event,
     * and a removal outside the window, returns null: the coordinator handles it as before. Caller holds [queueLock],
     * the same hold the event is processed in, so no commit can land between the test and the removal.
     */
    private fun removeCommittedCurrentLocked(event: QueueEvent): List<QueueCommand>? {
        val rawIndex = when (event) {
            is QueueEvent.RemoveTrack -> event.rawIndex
            is QueueEvent.RemoveTrackByEntryId -> queueManager.rawIndexOfEntryId(event.entryId)
            else -> return null
        }
        if (pendingTransitionCount.get() <= 0) return null
        val sounding = audibleFromLocked() ?: return null
        if (rawIndex < 0 || rawIndex != queueManager.snapshot().currentIndex) return null
        val soundingIndex = if (sounding.entryId != null) {
            queueManager.rawIndexOfEntryId(sounding.entryId)
        } else {
            queueManager.indexOfTrack(sounding.track)
        }
        if (rawIndex == soundingIndex) return null
        val removedEntryId = queueManager.currentEntryId()
        val successor = queueManager.nextEntryId()
        val successorIsSounding = successor != null &&
            (if (sounding.entryId != null) successor == sounding.entryId else queueManager.nextTrack() === sounding.track)
        val landOn = successor?.takeUnless { successorIsSounding || it == removedEntryId }
        if (withdrawnCommitEntryId == null) withdrawnCommitEntryId = removedEntryId
        withdrawnSuccessorEntryId = landOn
        Log.i(TAG, "Commit-window removal of the committed track (raw=$rawIndex): the outgoing track finishes; " +
            "at the boundary ${if (landOn != null) "the successor follows" else "the queue ends"}")
        return if (landOn != null) {
            queueCoordinator.removeCommittedCurrent(rawIndex, landOn, null)
        } else {
            queueCoordinator.removeCommittedCurrent(rawIndex, sounding.entryId, sounding.track)
        }
    }

    private fun executeQueueCommand(command: QueueCommand) {
        when (command) {
            is QueueCommand.StartTrack -> executeQueueStartTrack(command)
            is QueueCommand.SwapSource -> executeQueueSwapSource(command)
            is QueueCommand.StopSession -> executeQueueStopSession()
            is QueueCommand.BeginPrewarm -> executeQueueBeginPrewarm(command)
            is QueueCommand.CancelPrewarm -> executeQueueCancelPrewarm()
            is QueueCommand.EndHold -> endLiveDsdHoldIfAwaiting()
            is QueueCommand.ImmediateCutSwap -> executeQueueImmediateCutSwap(command)
            // The one choke point every queue
            // snapshot publish reaches. The carried snapshot only says "publish now"; what is published is rebuilt here
            // from the live queue, under queueLock, and named relative to the sounding track ([publishedSnapshotLocked]).
            // The publish itself stays outside the lock.
            is QueueCommand.PublishSnapshot ->
                diagnosticsPublisher.updateQueue(synchronized(queueLock) { publishedSnapshotLocked() })
            is QueueCommand.EmitTransitionEvent -> diagnosticsPublisher.emitTrackTransition(command.event)
        }
    }

    /**
     * The queue snapshot as published. It is a fresh
     * [PlaybackQueueCoordinator.snapshot], derived at each publish and never latched. While a commit window is open
     * ([audibleFromLocked] non-null: the pointer already names the committed track while the outgoing one sounds), its
     * pointer facts (current index, current, next and previous track, current display index) are those of the
     * sounding track ([QueueManager.pointerViewAt], by its entry id alone when it has one, else by
     * [QueueManager.indexOfTrack]); every other field is the live one. If the sounding entry has left the queue, the
     * raw snapshot stands, as in [audibleQueueIndex]; a value-equal track queued in its place is not taken for it. So
     * every edit published in the window names the track that sounds, and the boundary's publish, which runs after its
     * transition left the ledger, names the track that now sounds rather than the snapshot captured at the commit.
     * Caller holds [queueLock].
     *
     * Every publish records the coordinator's load epoch
     * ([publishedLoadEpoch]) in this same hold, which is what ends the stale-rail guard ([staleRailEventName]). A
     * continuous pick publishes nothing at the tap: `handlePlayQueue` returns the cut without a
     * PublishSnapshot, and the pick's controller does not dispatch its leading Idle context, so the
     * screen keeps the old queue until the cut, or a fall-through, publishes the new one here. A continuous
     * current-track removal likewise publishes nothing at the tap, and the cut or fall-through publishes here;
     * unlike the pick's, the removal's controller persists, so when the next track's prewarm is in flight at the tap
     * (Building, Ready-unstaged or Failed) its cancel drives the controller to Idle and the resulting
     * `PrewarmUpdated(Idle)` publishes the new queue early, exactly as on a skip.
     */
    private fun publishedSnapshotLocked(): com.voxmachinaaudio.player.audio.diagnostics.QueueSnapshot {
        val fresh = queueCoordinator.snapshot()
        publishedLoadEpoch = queueCoordinator.queueLoadEpoch
        val from = audibleFromLocked() ?: return fresh
        val view = queueManager.pointerViewAt(from.entryId, from.track) ?: return fresh
        return fresh.copy(
            currentIndex = view.currentIndex,
            currentTrack = view.currentTrack,
            nextTrack = view.nextTrack,
            previousTrack = view.previousTrack,
            currentDisplayIndex = view.currentDisplayIndex,
        )
    }

    /**
     * Humanized skip-card message.
     *
     * Format:
     *   "Track skipped: <Title> - <Artist> - file missing or deleted. Refresh the Census."
     *
     * `<Title>` ← [OneFilePlaybackRequest.displayName] (the canonical user-visible label,
     * typically filename or extracted-tag-via-display-resolution).
     * `<Artist>` ← `request.artist ?: "Unknown Artist"` (literal fallback for null).
     *
     * Rendered verbatim in the standard error card (the card is the
     * sole surface; no toast variant). One card per skipped track.
     */
    private fun humanizedSkipMessage(request: OneFilePlaybackRequest): String = humanizedPipelineSkipMessage(request)

    private fun executeQueueStartTrack(originalCommand: QueueCommand.StartTrack) {
        setPendingStartSeekFrame(originalCommand.seekFrame)
        // §SC16: Stage ms-domain seek for adopt-time conversion using new session rate.
        setPendingStartSeekPositionMs(originalCommand.seekPositionMs)
        queueStartTrackJob?.cancel()
        // The cancel above cannot interrupt a blocking
        // NetworkInputStream open inside the prior StartTrack job (no suspension point
        // spans Call.execute()) — cancel the prior open's Call directly so the
        // superseded job unblocks in milliseconds instead of holding a connection
        // slot (and, on connection-limited servers, delaying THIS track's open).
        startTrackOpenGuard?.cancel()
        val startTrackGuard = com.voxmachinaaudio.player.network.stream.NetworkOpenGuard()
        startTrackOpenGuard = startTrackGuard
        // Cold-start entry: null source + render
        // synchronously on the caller thread before the IO coroutine dispatches, so the
        // Pipeline Card / fidelity badge goes blank immediately on transition intent
        // and does not display the prior track's values during the cold-start window.
        // Co-located with the supersede cancel above — both express "transition starts;
        // prior track's published values are stale."
        diagnosticsPublisher.clearSourceRenderForTransition()
        // Typed session-starting truth,
        // published on the SAME tap-synchronous channel as the null-source clear
        // above. Between this point and TransportState.Playing nothing else is
        // published (PROBING/BUILDING_PIPELINE are FSM-internal), so without this
        // the transport renders PlayArrow (= stopped) for the whole network open.
        // Resolved by: setStaticTier (session assembled), THIS attempt's own
        // QueueEvent.SessionTerminated dispatch (mark-token-guarded — see
        // dispatchQueueEvent; a superseded attempt's late terminal no-ops
        // against a newer mark), and stop-session entry. Both arms publish —
        // the local window is sub-perceptual; the network window is the one that matters.
        val startMark = diagnosticsPublisher.markSessionStarting()
        queueStartTrackJob = scope.launch(Dispatchers.IO) {
            var command = originalCommand
            // Cold-start DSD detection flows through `tryParseDsdHeaderSuspending`, which builds its own cancellation lambda from
            // `currentCoroutineContext` inside the suspend wrapper: the suspend probe owns its checkpoint.
            try {
                val wideTargetForAttempt = originalCommand.wideOutputTargetSnapshot ?: getWideOutputTargetLive()
                command = originalCommand.copy(wideOutputTargetSnapshot = wideTargetForAttempt)
                getTrialJob()?.join()

                val spec = getCurrentSpec()
                if (spec == null) {
                    Log.e(TAG, "Queue StartTrack: no spec available")
                    // Pre-StartRequested entry guard.
                    // Fast-halt carve-out: no spec at queue-start time means
                    // no DAC — terminal for the entire queue. Skip the rejection ladder;
                    // dispatch ERROR immediately so the user sees one halt card instead
                    // of <maxConsecutiveRejections> skip cards followed by a halt. The
                    // ladder doctrine assumes "next track might succeed," which is false
                    // here. Paired Coordinator+Queue ERROR mirrors the halt-arm fold
                    // (cross-cycle STARTING-stuck hazard).
                    rejectionLadder.reset()
                    addCoordinatorError("Playback halted — connect a DAC to resume.")
                    dispatchCoordinatorEvent(CoordinatorEvent.SessionTerminated(
                        SessionOutcome.ERROR,
                        "Playback halted — connect a DAC to resume."
                    ))
                    dispatchQueueEvent(QueueEvent.SessionTerminated(SessionOutcome.ERROR, 0L), startMark)
                    return@launch
                }

                // Capture DV snapshot for cold-start paths (prewarm paths carry their own).
                val coldDvSnapshot = command.digitalVolumeEnabled ?: getDigitalVolumeEnabledLive()

                // DSD detection FIRST — before orchestrator probe.
                // The orchestrator's MediaExtractor-based probe rejects DSD files.
                // DSD must be detected and handled before the orchestrator is invoked.
                //
                // Entry paths:
                // 1. Prewarmed StreamPayload → skip orchestrator entirely
                // 2. Cold start DSD → build StreamPayload via helper, skip orchestrator
                // 3. Cold start DSD but PCM fallback (EQ/volume) → need orchestrator for decimator
                // 4. PCM (non-DSD) → normal orchestrator probe
                // A typed refusal from the cold-start probe never reaches the orchestrator; the
                // orchestrator's own typed refusal (decoder-reported DSD, Site A) reaches the
                // probe-failed door below and is tolerated when the cold header probe recognised
                // the file or a prewarmed payload is carried.
                val isDsdPrewarm = command.payload is SessionPayload.StreamPayload
                val coldDsdStreamInfo = if (!isDsdPrewarm && command.payload == null) {
                    // Cold-start path uses suspend probe (HTTP-aware via
                    // openHttpDsdHeaderStream). ensureActive checkpoint is built
                    // from currentCoroutineContext inside the suspend wrapper.
                    tryParseDsdHeaderSuspending(
                        command.request.uriString,
                        command.request.displayName,
                        command.request.mimeType,
                        serverId = command.request.sourceServerId,
                        openGuard = startTrackGuard,
                    )
                } else null

                // Quiet-supersede: a latched guard means this
                // StartTrack was superseded by the user's own next skip while the header
                // probe was in flight — its typed failure is the supersede itself. Abort
                // quietly before the rejection ladder can mint SKIPPED/ERROR signals for a
                // track the user already left (the successor StartTrack owns all state).
                if (startTrackGuard.isCancelled) {
                    Log.i(TAG, "Queue StartTrack: superseded during cold-start probe — quiet abort")
                    return@launch
                }

                // If tryParseDsdHeaderSuspending returned null due to a typed failure
                // (causes: a container refusal on either lane - structure its own parser
                // rejected, an unmodelled DSD rate, compressed DSD over a network stream
                // (DST-compressed DFF or WavPack-DSD) - a network open failure, auth
                // required; the reason keys the code (dsdRefusalErrorCode), so a refusal never
                // reads as a link fault), lastDsdParseFailure is set. Route through the rejection ladder rather than
                // falling through to the orchestrator (which would silently invoke FFmpeg
                // AVIO on DSD content).
                //
                // Classification:
                //  - NetworkError / NetworkOpenFailed / NetworkAuthRequired → track-local,
                //    SKIPPED with ladder. Next track may succeed (different host, valid
                //    credentials, recovered network).
                //  - UnsupportedContainerVariant (DST DFF) → track-local; SKIPPED with ladder.
                //  - All cases are below-threshold → single SKIPPED dispatch; at-threshold
                //    → paired Coordinator+Queue ERROR with halt message.
                //  - NEVER COMPLETED on failure (would be swallowed by _immediateCutPending).
                val dsdParseFailure = lastDsdParseFailure
                if (!isDsdPrewarm && command.payload == null && coldDsdStreamInfo == null && dsdParseFailure != null) {
                    // Surface the typed reason via the error band (a message like "DST-compressed DFF not supported" instead of generic
                    // "Playback error [E07]"), THEN route through the three-arm ladder (Network/Unsupported failures = track-local SKIPPED).
                    // The typed reason goes through addCoordinatorEngineError, never the untyped addCoordinatorError(displayMessage()), which
                    // erases it. The halt-ladder ([rejectionLadder] + SKIPPED dispatch) runs on top of the typed-reason emission.
                    // The collapsed one-line bubble shows the copy's standalone leading sentence, and `detail` carries the FULL teaching copy
                    // so the expand continues the sentence the listener started reading. displayMessage() still reaches diagnostics via the
                    // log line above.
                    Log.w(TAG, "Queue StartTrack: DSD parse failure (track-local): ${dsdParseFailure.displayMessage()}")
                    // The code is keyed on
                    // the REASON, not the URI - a container refusal takes E35 on either lane;
                    // a true network reason keeps E15. See dsdRefusalErrorCode.
                    val refusalCode = dsdRefusalErrorCode(dsdParseFailure)
                    addCoordinatorEngineError(
                        com.voxmachinaaudio.player.engine.EngineError(
                            id = System.nanoTime(),
                            code = refusalCode,
                            summary = "${dsdParseFailure.collapsedSummaryLine()} [$refusalCode]",
                            detail = dsdParseFailure.userVisibleCopy(),
                            typedReason = dsdParseFailure,
                        )
                    )
                    val dsdParseTrip = rejectionLadder.recordRejection(dsdParseFailure)
                    if (dsdParseTrip != null) {
                        val haltMessage = rejectionLadderHaltMessage(dsdParseTrip.allAuth, dsdParseTrip.freshestReason)
                        addCoordinatorError(haltMessage)
                        // Paired dispatch: Coordinator FIRST, Queue SECOND. Halt arm crosses
                        // StartTrack cycles; pairing prevents STARTING-stuck hazard.
                        dispatchCoordinatorEvent(CoordinatorEvent.SessionTerminated(
                            SessionOutcome.ERROR,
                            haltMessage,
                        ))
                        dispatchQueueEvent(QueueEvent.SessionTerminated(SessionOutcome.ERROR, 0L), startMark)
                    } else {
                        // Below-threshold: single SKIPPED dispatch — bypasses
                        // _immediateCutPending suppression so the queue auto-advances.
                        dispatchQueueEvent(QueueEvent.SessionTerminated(SessionOutcome.SKIPPED, 0L), startMark)
                    }
                    return@launch
                }

                // For cold DSD starts, try to build a StreamPayload.
                // If classification routes to PCM fallback, this returns null and we
                // fall through to the orchestrator (which handles DSD→PCM via sovereign decimator).
                if (!isDsdPrewarm && coldDsdStreamInfo != null) {
                    val coldPayloadResult = buildDsdStreamPayload(
                        command.request.uriString,
                        coldDsdStreamInfo,
                        spec.sampleRateHz,
                        openGuard = startTrackGuard,
                        serverId = command.request.sourceServerId,
                        advertisedMimeType = command.request.mimeType,
                        serverDeclaredTranscode = command.request.serverDeclaredTranscode,
                        // Cold start is the SOLE lane that
                        // owns lastDsdParseFailure, so its builder reports through the
                        // cold-start-owned sink (guarded by this start's own guard).
                        failureSink = coldStartFailureSink(startTrackGuard),
                        wideOutputTargetSnapshot = wideTargetForAttempt,
                    )
                    if (coldPayloadResult != null) {
                        command = command.copy(
                            payload = coldPayloadResult.payload,
                            prewarmTargetFrames = coldPayloadResult.targetFrames,
                            prewarmFileDurationMs = coldPayloadResult.fileDurationMs,
                            prewarmResolvedMimeType = command.request.mimeType,
                            prewarmSourceMetadata = coldPayloadResult.sourceMetadata,
                        )
                        Log.i(TAG, "Queue StartTrack: DSD cold start → ${coldPayloadResult.payload::class.simpleName}")
                    } else {
                        // Distinguish HTTP build failure from
                        // PCM fallback. buildDsdStreamPayload reports failures through its
                        // failureSink; on cold start that sink stamps lastDsdParseFailure (HTTP
                        // network errors: auth, 4xx/5xx, transport failure, positioning failure).
                        // If set here, this is a terminal failure — do NOT fall through to the
                        // orchestrator + FFmpeg AVIO.
                        // If lastDsdParseFailure is still null, this is a legitimate PCM
                        // classification fallback (e.g. non-DSD-capable DAC) — fall through to
                        // the sovereign decimator path.
                        // An UNMODELLED DSD rate is not a silent null:
                        // buildDsdStreamPayload stamps it typed
                        // (DSD_RATE_UNMODELLED_COPY), so it lands in the refusal door below
                        // rather than in this fall-through.
                        // THIRD CASE: a guard-cancelled supersede also
                        // produces a null-payload return — the isCancelled gate below
                        // absorbs it BEFORE this binary framing applies, and
                        // recordDsdParseFailure suppresses the superseded body's write,
                        // so a supersede can no longer masquerade as either arm.
                        //
                        // Classification: all build-failure causes here
                        // (NetworkAuthRequired / NetworkOpenFailed / NetworkError) are
                        // track-local — next track may succeed on a different host, with valid
                        // credentials, or after transient transport recovery. Route through the
                        // SKIPPED ladder. NEVER emit COMPLETED (would collide with
                        // _immediateCutPending suppression and silently stall the queue).
                        // Quiet-supersede: a latched
                        // guard means the build failure IS the user's own skip (guard-cancel
                        // unblocks execute() as an IOException → typed NetworkError — the
                        // typed-return channel the CancellationException tripwire cannot see). Abort quietly
                        // BEFORE the ladder: no error mint, no [rejectionLadder] drift,
                        // and no stale SessionTerminated for the coordinator to auto-advance
                        // on (the phantom double-advance amplifier dies at this source).
                        if (startTrackGuard.isCancelled) {
                            Log.i(TAG, "Queue StartTrack: DSD build superseded by a newer start — quiet abort")
                            return@launch
                        }
                        val buildFailure = lastDsdParseFailure
                        if (buildFailure != null) {
                            // Typed reason via addCoordinatorEngineError (never the untyped addCoordinatorError(displayMessage()), which erases
                            // the typed reason). The halt-ladder runs on top of the typed-reason emission.
                            Log.w(TAG, "Queue StartTrack: DSD byte-source build failure (track-local): ${buildFailure.displayMessage()}")
                            // Keyed on the
                            // REASON (see dsdRefusalErrorCode) - the unmodelled-rate and
                            // compressed-over-network refusals take E35; HTTP open/auth/
                            // transport/transcoding failures keep E15.
                            val refusalCode = dsdRefusalErrorCode(buildFailure)
                            addCoordinatorEngineError(
                                com.voxmachinaaudio.player.engine.EngineError(
                                    id = System.nanoTime(),
                                    code = refusalCode,
                                    // Collapsed leading sentence in summary, full teaching copy in detail — same split as the parse-failure door.
                                    summary = "${buildFailure.collapsedSummaryLine()} [$refusalCode]",
                                    detail = buildFailure.userVisibleCopy(),
                                    typedReason = buildFailure,
                                )
                            )
                            val buildFailureTrip = rejectionLadder.recordRejection(buildFailure)
                            if (buildFailureTrip != null) {
                                val haltMessage = rejectionLadderHaltMessage(buildFailureTrip.allAuth, buildFailureTrip.freshestReason)
                                addCoordinatorError(haltMessage)
                                // Paired dispatch: Coordinator FIRST, Queue SECOND — prevents
                                // STARTING-stuck hazard across StartTrack cycles.
                                dispatchCoordinatorEvent(CoordinatorEvent.SessionTerminated(
                                    SessionOutcome.ERROR,
                                    haltMessage,
                                ))
                                dispatchQueueEvent(QueueEvent.SessionTerminated(SessionOutcome.ERROR, 0L), startMark)
                            } else {
                                // Below-threshold: single SKIPPED dispatch — bypasses
                                // _immediateCutPending suppression so the queue auto-advances.
                                dispatchQueueEvent(QueueEvent.SessionTerminated(SessionOutcome.SKIPPED, 0L), startMark)
                            }
                            return@launch
                        }
                        Log.i(TAG, "Queue StartTrack: DSD cold start → PCM fallback (decimator path)")
                        // coldPayload is null + lastDsdParseFailure is null: PCM fallback.
                        // Fall through to orchestrator. The sovereign decimator in
                        // executeCreateSession handles DSD→PCM. activeDsdStreamInfo
                        // will be set below from coldDsdStreamInfo.
                    }
                }

                // Determine if orchestrator is needed.
                // Skip orchestrator when payload is a DSD StreamPayload (prewarmed or cold-built).
                // All other cases (PCM, DSD→PCM fallback, cold start failure) need the orchestrator.
                val needsOrchestrator = command.payload !is SessionPayload.StreamPayload
                val orch: OneFilePlaybackOrchestrator?

                if (!needsOrchestrator) {
                    orch = null
                    Log.i(TAG, "Queue StartTrack: DSD StreamPayload — skipping orchestrator probe")
                } else {
                    val resolver = AndroidPlaybackSourceResolver(appContext)
                    orch = OneFilePlaybackOrchestrator(resolver)
                    orch.selectSource(command.request)

                    val probeResult = orch.probe(
                        spec.sampleRateHz, spec.channelCount, openGuard = startTrackGuard,
                        filterMode = getResamplerFilterMode(),
                        foldToMonoAdmitted = wideStereoConformApplies(coldConformPolicy()),
                    )
                    // Quiet-supersede: the plain-PCM
                    // path — the commonest network lane. A guard-cancelled open surfaces as
                    // ProbeOutcome.Failed(NetworkError) through the orchestrator with no
                    // isCancelled awareness of its own; gating HERE (the consumer) keeps the
                    // supersede out of the error inbox, the rejection ladder, and the
                    // coordinator's auto-advance. Same idiom as the header-probe gate above.
                    if (startTrackGuard.isCancelled) {
                        Log.i(TAG, "Queue StartTrack: probe superseded by a newer start — quiet abort")
                        // The carried prewarm payload is not yet parked in activePrewarmedPayload
                        // (that swap is below), so no session owns it on this abort: release it
                        // here. PrewarmController's Ready context still holds a reference until
                        // consume() or cancel(); its later release of the same payload only
                        // repeats this one early.
                        command.payload?.release()
                        return@launch
                    }
                    if (probeResult !is ProbeOutcome.Ready) {
                        // DSD files: orchestrator probe fails (no audio track in MediaExtractor),
                        // or the orchestrator's decoder-reported-DSD refusal (Site A) on a
                        // recognised DSD, which the door below tolerates because the cold header
                        // probe recognised the file or a DsdPcmFloatPayload is carried.
                        // This is expected for DSD→PCM fallback — the sovereign decimator
                        // in executeCreateSession opens its own stream. Don't error out if
                        // we know this is a DSD file.
                        //
                        // A prewarmed sovereign-decimator payload (DsdPcmFloatPayload) is a
                        // recognised DSD the Engine itself will decimate; the resolver re-probe's
                        // decoded-DSD refusal is expected on it and must not refuse
                        // the track.
                        // A join-form payload is the same recognised DSD: it is released by the dispatcher (never
                        // adopted at a cold start) and the track decimates cold, so the same tolerance holds.
                        if (coldDsdStreamInfo != null ||
                            command.payload is SessionPayload.DsdPcmFloatPayload ||
                            command.payload is SessionPayload.DsdJoinPayload
                        ) {
                            Log.i(TAG, "Queue StartTrack: orchestrator probe failed for DSD source (cold-detected or prewarmed decimator payload; expected for PCM fallback)")
                            // Continue — executeCreateSession's sovereign decimator path will handle it.
                        } else {
                            // Under Wide a 4ch / 8ch source is rejected by the probe's
                            // admission (stereo-pair target) before the classifier can name it; surface the
                            // classifier's typed refusal instead of a bare "Rejected".
                            val wideTrackReason = (probeResult as? ProbeOutcome.Rejected)?.let {
                                wideChannelRefusalReason(getActiveFidelityPolicy(), it.reasons, it.sourceChannelCount)
                            }
                            when (probeResult) {
                                is ProbeOutcome.Failed -> {
                                    Log.e(TAG, "Queue track probe failed: ${probeResult.displayMessage()}")
                                    // The code is
                                    // keyed on the REASON via dsdRefusalErrorCode - the resolver's
                                    // decoded-DSD refusal (UnsupportedContainerVariant) takes E35;
                                    // every other probe failure keeps E15.
                                    val refusalCode = dsdRefusalErrorCode(probeResult.reason)
                                    // Surface typed reason so the
                                    // ViewModel can produce honest user-visible copy.
                                    addCoordinatorEngineError(
                                        com.voxmachinaaudio.player.engine.EngineError(
                                            id = System.nanoTime(),
                                            code = refusalCode,
                                            // Collapsed leading sentence in summary, full teaching copy in detail — the most
                                            // traveled probe door; matches its siblings and carries the same dsdRefusalErrorCode selector.
                                            summary = "${probeResult.reason.collapsedSummaryLine()} [$refusalCode]",
                                            detail = probeResult.reason.userVisibleCopy(),
                                            typedReason = probeResult.reason,
                                        )
                                    )
                                }
                                is ProbeOutcome.Rejected -> {
                                    val refusal = probeResult.resamplerRefusal
                                    Log.e(TAG, "Queue track probe rejected: ${refusal?.message ?: "Rejected"}")
                                    if (refusal != null) {
                                        // The typed E23 card ("Track skipped — <sentence> [E23]"), the same
                                        // EngineError every other door reaches through humanizeSessionError.
                                        addCoordinatorEngineError(SessionCreationDispatcher.humanizeSessionError(refusal))
                                    } else if (wideTrackReason != null) {
                                        addCoordinatorError(
                                            wideRefusalCopy(wideTrackReason, probeResult.sourceChannelCount, command.request),
                                        )
                                    } else {
                                        addCoordinatorError("Rejected")
                                    }
                                }
                                else -> {
                                    Log.e(TAG, "Queue track probe failed: Unknown")
                                    addCoordinatorError("Unknown")
                                }
                            }
                            //   - The typed-reason EngineError above IS the user-visible surface
                            //     (the card is the sole surface; no toast).
                            //     Typed-reason copy
                            //     wins for honest error reporting.
                            //   - Route the rejection through the single-owner [rejectionLadder]
                            //     to share the existing halt ladder (threshold =
                            //     MAX_CONSECUTIVE_REJECTIONS).
                            //   - Dispatch SKIPPED (NOT ERROR / NOT COMPLETED) so PlaybackQueueCoordinator
                            //     auto-advances while bypassing the _immediateCutPending guard.
                            //
                            // The typed
                            // reason (or null, if none is in hand) is pushed into
                            // [rejectionLadder]'s bounded window; the trip-time "were all
                            // N rejections auth facts" verdict is derived FROM THAT WINDOW
                            // — never a parallel counter a sibling site could forget to
                            // touch.
                            val rejectionReason = (probeResult as? ProbeOutcome.Failed)?.reason
                            val probeTrip = rejectionLadder.recordRejection(rejectionReason, wideTrackReason)
                            if (probeTrip != null) {
                                // Cause-aware halt: only when EVERY rejection in this run
                                // was an auth fact does the halt name it — a mixed run
                                // (e.g. two auth rejections then one format mismatch) keeps
                                // the generic halt copy, since it is no longer describable as
                                // a single auth fact.
                                val haltMessage = rejectionLadderHaltMessage(probeTrip.allAuth, probeTrip.freshestReason)
                                addCoordinatorError(haltMessage)
                                // Halt arm crosses StartTrack cycles; a prior cycle may have
                                // left PlaybackCoordinator.sessionState == STARTING (e.g., a
                                // CancellationException race). Pair the Coordinator terminate
                                // BEFORE the Queue terminate, mirroring outer-catch :2679-2699,
                                // so the FSM cannot strand in STARTING and block subsequent
                                // computeIsStartLawful (PC:422-428). The below-threshold arm
                                // stays unpaired — sessionState == ABSENT pre-StartRequested.
                                dispatchCoordinatorEvent(CoordinatorEvent.SessionTerminated(
                                    SessionOutcome.ERROR,
                                    haltMessage
                                ))
                                dispatchQueueEvent(QueueEvent.SessionTerminated(SessionOutcome.ERROR, 0L), startMark)
                            } else {
                                dispatchQueueEvent(QueueEvent.SessionTerminated(SessionOutcome.SKIPPED, 0L), startMark)
                            }
                            // The carried prewarm payload is parked below only on the accept
                            // path; a refused track must not leak it.
                            command.payload?.release()
                            return@launch
                        }
                    }
                }

                // When prewarmed, use the carried build-time truth
                // instead of the fresh orch's empty truth (which never called buildPipeline).
                val isPrewarmed = command.payload != null
                val effectiveSourceMeta = if (isPrewarmed) command.prewarmSourceMetadata else null
                val effectiveResolvedMime = if (isPrewarmed) command.prewarmResolvedMimeType else null

                // Cache resolved MIME for drain-swap decoder truth unification
                lastResolvedMimeType = effectiveResolvedMime ?: orch?.snapshot()?.probedMimeType

                if (isPrewarmed) {
                    // Swap, never assign — a payload still parked
                    // from a superseded StartTrack is released here, once.
                    activePrewarmedPayload.getAndSet(command.payload)?.release()
                    // Store prewarm build-time truth for executeCreateSession
                    prewarmSourceMetadata = command.prewarmSourceMetadata
                    prewarmIntegerDecoderPath = command.prewarmIntegerDecoderPath
                    prewarmTargetFrames = command.prewarmTargetFrames
                    prewarmFileDurationMs = command.prewarmFileDurationMs
                    // Pipeline ownership transferred — reset controller without releasing.
                    prewarmController?.consume()
                } else if (coldDsdStreamInfo != null) {
                    // DSD cold start → PCM fallback. The orchestrator probe failed (expected).
                    // Skip buildPipeline — the sovereign decimator in executeCreateSession
                    // opens its own stream and builds the DSD→PCM pipeline.
                    prewarmSourceMetadata = null
                    prewarmIntegerDecoderPath = null
                    prewarmTargetFrames = 0
                    prewarmFileDurationMs = null
                    activePrewarmedPayload.getAndSet(null)?.release()
                    Log.i(TAG, "Queue StartTrack: DSD→PCM fallback, skipping orchestrator buildPipeline")
                } else {
                    // PCM cold start — build pipeline via orchestrator.
                    prewarmSourceMetadata = null
                    prewarmIntegerDecoderPath = null
                    prewarmTargetFrames = 0
                    prewarmFileDurationMs = null
                    val pipelineResult = orch!!.buildPipeline()
                    if (pipelineResult !is PipelineOutcome.Ready) {
                        Log.e(TAG, "Queue track pipeline build failed")
                        // Pipeline-build failure site, isomorphic to the orchestrator-probe site above.
                        addCoordinatorError(humanizedSkipMessage(command.request))
                        // No typed ProbeFailureReason is in hand at this site (pipeline
                        // build failure carries no reason object) — null is pushed, which
                        // is safe-direction: a null window slot forces allAuth false.
                        val pipelineTrip = rejectionLadder.recordRejection(null)
                        if (pipelineTrip != null) {
                            val haltMessage = rejectionLadderHaltMessage(pipelineTrip.allAuth, pipelineTrip.freshestReason)
                            addCoordinatorError(haltMessage)
                            // Halt arm crosses StartTrack cycles; a prior cycle may have
                            // left PlaybackCoordinator.sessionState == STARTING (e.g., a
                            // CancellationException race). Pair the Coordinator terminate
                            // BEFORE the Queue terminate, mirroring outer-catch :2679-2699,
                            // so the FSM cannot strand in STARTING and block subsequent
                            // computeIsStartLawful (PC:422-428). The below-threshold arm
                            // stays unpaired — sessionState == ABSENT pre-StartRequested.
                            dispatchCoordinatorEvent(CoordinatorEvent.SessionTerminated(
                                SessionOutcome.ERROR,
                                haltMessage
                            ))
                            dispatchQueueEvent(QueueEvent.SessionTerminated(SessionOutcome.ERROR, 0L), startMark)
                        } else {
                            dispatchQueueEvent(QueueEvent.SessionTerminated(SessionOutcome.SKIPPED, 0L), startMark)
                        }
                        return@launch
                    }
                    activePrewarmedPayload.getAndSet(null)?.release()
                }

                // DSD detection: parse header for re-classify with DSD encoding.
                // For cold DSD starts, we already parsed above. For prewarm paths,
                // the StreamPayload carries streamInfo. For PCM, parse here.
                val dsdStreamInfo = coldDsdStreamInfo
                    ?: (command.payload as? SessionPayload.StreamPayload)?.streamInfo
                    // Suspend-context fallback probe; HTTP-aware.
                    ?: tryParseDsdHeaderSuspending(
                        command.request.uriString,
                        command.request.displayName,
                        command.request.mimeType,
                        serverId = command.request.sourceServerId,
                        openGuard = startTrackGuard,
                    )
                setActiveTrackUriString(command.request.uriString)
                setActiveTrackServerId(command.request.sourceServerId)
                // Mirror alongside
                // sourceServerId, from the same OneFilePlaybackRequest.
                setActiveTrackMimeType(command.request.mimeType)
                setActiveTrackServerDeclaredTranscode(command.request.serverDeclaredTranscode)
                setActiveDsdStreamInfo(dsdStreamInfo)
                if (dsdStreamInfo != null) {
                    Log.i(TAG, "DSD source detected: ${dsdStreamInfo.dsdRate?.displayName ?: "unknown"} " +
                        "${dsdStreamInfo.channelCount}ch, bitOrder=${dsdStreamInfo.bitOrder}, ${command.request.displayName}")
                }

                // Per-track regime re-selection.
                // All policies re-classify per track to keep currentRegimeSelection
                // aligned with the active policy. Without this, switching policies
                // mid-session leaves a stale regime from the prior policy, and the
                // prewarm feasibility check sees a phantom REGIME_BREAK.
                // WIDE re-classify uses scan-time rate (no rate switching) — same
                // result as the baseline, but ensures currentRegimeSelection is fresh.
                val policy = getActiveFidelityPolicy()
                val needsReclassify = true
                if (needsReclassify) {
                    val sourceMeta = effectiveSourceMeta ?: orch?.sourceMetadata()
                    if (sourceMeta != null || dsdStreamInfo != null) {
                        val quirkProfile = getCurrentScannerResult()?.quirkProfile
                            ?: com.voxmachinaaudio.player.audio.device.DeviceQuirkRegistry.DEFAULT

                        // Rate switch mode: PROVEN (registry), UAC1_PROVISIONAL / UAC2_PROVISIONAL (attempt), or BASELINE_LOCKED.
                        // Not applicable for DSD (DSD rate is fixed by the file, not switchable).
                        // currentSpec can be nulled by concurrent teardown.
                        //
                        // Pre-StartRequested site.
                        // dispatchCoordinatorEvent(CoordinatorEvent.StartRequested) fires
                        // downstream at QEB:2659, so this site is pre-StartRequested. Mirror
                        // sibling sites at QEB:689 (probe-fail) + QEB:750 (pipeline-fail):
                        // below-threshold arm dispatches QueueEvent SKIPPED only (sessionState
                        // == ABSENT — no Coordinator FSM to unwind); halt-threshold arm pairs
                        // Coordinator+Queue ERROR (cross-cycle STARTING-stuck hazard).
                        val reclassifySpec = getCurrentSpec()
                        if (reclassifySpec == null) {
                            Log.e(TAG, "Queue StartTrack: currentSpec lost during reclassify")
                            val artist = command.request.artist ?: "Unknown Artist"
                            addCoordinatorError("Track skipped: ${command.request.displayName} - $artist - device spec lost during track switch. Retry playback.")
                            // No typed ProbeFailureReason at this site — null (safe-direction).
                            val specLostTrip = rejectionLadder.recordRejection(null)
                            if (specLostTrip != null) {
                                val haltMessage = rejectionLadderHaltMessage(specLostTrip.allAuth, specLostTrip.freshestReason)
                                addCoordinatorError(haltMessage)
                                dispatchCoordinatorEvent(CoordinatorEvent.SessionTerminated(
                                    SessionOutcome.ERROR,
                                    haltMessage
                                ))
                                dispatchQueueEvent(QueueEvent.SessionTerminated(SessionOutcome.ERROR, 0L), startMark)
                            } else {
                                dispatchQueueEvent(QueueEvent.SessionTerminated(SessionOutcome.SKIPPED, 0L), startMark)
                            }
                            return@launch
                        }
                        val scanRate = reclassifySpec.sampleRateHz
                        val requestedRate: Int
                        val requestedChannelCount: Int
                        val sourceFormat: SourceFormat
                        val codecClass: com.voxmachinaaudio.player.common.CodecClass?

                        val dsdRateForClassify = dsdStreamInfo?.dsdRate
                        if (dsdStreamInfo != null && dsdRateForClassify != null) {
                            // DSD-aware SourceFormat: encoding=DSD triggers classifier DSD preamble.
                            requestedRate = dsdStreamInfo.sampleRateHz.toInt()
                            requestedChannelCount = dsdStreamInfo.channelCount
                            codecClass = null  // Not applicable for DSD
                            sourceFormat = SourceFormat(
                                sampleRateHz = requestedRate,
                                channelCount = requestedChannelCount,
                                sourceBitDepth = 1,
                                encoding = com.voxmachinaaudio.player.audio.source.SourceEncoding.DSD,
                                dsdRateMultiplier = dsdRateForClassify.multiplier,
                            )
                        } else {
                            // PCM path. The outer guard at the top of this block admits
                            // either `sourceMeta != null` OR `dsdStreamInfo != null`. The
                            // inner branch above required BOTH `dsdStreamInfo != null` AND
                            // `dsdRateForClassify != null`. We reach here when:
                            //   (a) sourceMeta != null AND (dsdStreamInfo == null or dsdRate == null), or
                            //   (b) sourceMeta == null AND dsdStreamInfo != null AND dsdRate == null.
                            //
                            // Case (b) would NPE on `sourceMeta!!` (a WavPack-DSD
                            // probe admitting with a null dsdRate). The probe refuses that
                            // admission (throws SubBlockMalformed), so case (b) shouldn't recur,
                            // but we keep this guard as defense-in-depth: any future probe
                            // surfacing a DsdStreamInfo with unrecognized dsdRate falls through
                            // here cleanly rather than crashing the queue worker.
                            val meta = sourceMeta ?: run {
                                // Clean up the partially-built pipeline
                                // and surface a user-visible error
                                // rather than silently aborting. Mirrors the Rejected-branch
                                // discipline at :2567-2623 below.
                                //
                                // The guard
                                // MUST emit a terminal SessionTerminated event and respect
                                // the consecutive-rejection ceiling. Without that the queue
                                // worker would exit with no session, no skip, and no terminal
                                // event — playback would strand on the current command. This
                                // branch is isomorphic to the Rejected path.
                                Log.w(TAG, "Queue StartTrack: dsdStreamInfo present with null dsdRate AND null sourceMeta — aborting cold-start (probe should have refused)")
                                activePrewarmedPayload.getAndSet(null)?.release()
                                orch?.cleanup()
                                addCoordinatorError(
                                    "Track unavailable: DSD probe admitted without a recognized rate " +
                                        "(${command.request.displayName}). " +
                                        "File may be malformed or use an unsupported DSD encoding."
                                )
                                // No typed ProbeFailureReason at this site — null (safe-direction).
                                val dsdRateLostTrip = rejectionLadder.recordRejection(null)
                                if (dsdRateLostTrip != null) {
                                    val haltMessage = rejectionLadderHaltMessage(dsdRateLostTrip.allAuth, dsdRateLostTrip.freshestReason)
                                    addCoordinatorError(haltMessage)
                                    dispatchQueueEvent(QueueEvent.SessionTerminated(SessionOutcome.ERROR, 0L), startMark)
                                } else {
                                    // Rejection-counted below-threshold
                                    // dispatches use SKIPPED (NOT COMPLETED) to avoid the
                                    // _immediateCutPending suppression hazard at
                                    // PlaybackQueueCoordinator.kt:855. Halt-threshold arm above
                                    // remains ERROR (consistent with exhaustion-halt semantics).
                                    dispatchQueueEvent(QueueEvent.SessionTerminated(SessionOutcome.SKIPPED, 0L), startMark)
                                }
                                return@launch
                            }
                            requestedRate = requestedRateFor(
                                policy, meta.sampleRateHz, scanRate,
                            ) {
                                SessionCreationDispatcher.computeRateSwitchMode(quirkProfile, getCurrentScannerResult(), meta.sampleRateHz, scanRate, getProvisionalRejectedRates())
                            }.rateHz
                            // NOTE: requestedRate above reflects the SOURCE sample rate (or the
                            // scan-time baseline under WIDE). Rate-switch reachability for a Wide target
                            // rate is re-evaluated at the SCD classify stage via
                            // effectiveSpec.sampleRateHz — the SET_CUR probe targets the resolved rate,
                            // not the source rate.
                            requestedChannelCount = meta.channelCount
                            codecClass = meta.codecClass
                            sourceFormat = SourceFormat(
                                sampleRateHz = meta.sampleRateHz,
                                channelCount = meta.channelCount,
                                sourceBitDepth = meta.bitDepth ?: 16,
                            )
                        }

                        // DSD native: no toggle needed. DsdCapabilityScanner only populates
                        // nativeDsdRates from bFormatType=RAW_DATA alts (UAC §2.3.1.7.5).
                        // If no RAW_DATA alts exist, nativeDsdRates is empty and native never fires.

                        val reClassification = RegimeClassifier.classify(
                            wideOutputTarget = wideTargetForAttempt,
                            refusedRatesHz = getProvisionalRejectedRates(),
                            // The Wide Auto pair for a DSD source (a PCM source's requested rate IS the baseline).
                            scanBaselineRateHz = scanRate,
                            profiles = getCurrentProfiles(),
                            requestedSampleRateHz = requestedRate,
                            requestedChannelCount = requestedChannelCount,
                            policy = policy,
                            quirkProfile = quirkProfile,
                            sourceFormat = sourceFormat,
                            codecClass = codecClass,
                            dacDsdProfile = getCurrentDsdProfile(),
                            dsdOverride = getDsdTransportOverrideLive(),
                            modulatedTargetRate = getModulatedTargetDsdRateEffective(
                                sourceFormat.takeIf { dsdStreamInfo == null || dsdRateForClassify == null }?.sampleRateHz,
                            ),
                        )
                        when (reClassification) {
                            is RegimeSelection.Selected -> {
                                setCurrentRegimeSelection(reClassification)
                                setSessionOverrideSpec(reClassification.streamSpec)
                                Log.i(TAG, "Per-track re-classify ($policy): ${reClassification.streamSpec.sampleRateHz}Hz " +
                                    "alt=${reClassification.regime.alternateSetting} " +
                                    "regime=${reClassification.regime} " +
                                    "requestedRate=$requestedRate scanRate=$scanRate " +
                                    "provisionalRejected=${getProvisionalRejectedRates()}")
                            }
                            is RegimeSelection.Rejected -> {
                                // Track incompatible under current policy — skip (charter.§I.1).
                                // Clean up the already-built pipeline before returning.
                                Log.w(TAG, "Track rejected under $policy: ${reClassification.reason}")
                                activePrewarmedPayload.getAndSet(null)?.release()
                                orch?.cleanup()

                                // Per-skip error with specific incompatibility details.
                                // For DSD without sourceMeta, build a minimal SourceMetadata for the message.
                                val rejectMeta = sourceMeta ?: dsdStreamInfo?.let { info ->
                                    com.voxmachinaaudio.player.audio.diagnostics.SourceMetadataFactory.forDsd(
                                        dsdRateName = info.dsdRate?.displayName ?: "DSD",
                                        sampleRateHz = info.sampleRateHz.toInt(),
                                        channelCount = info.channelCount,
                                        durationMs = info.durationMs,
                                        envelope = com.voxmachinaaudio.player.audio.dsd.DsdStreamUtils.deriveDsdEnvelope(info),
                                    )
                                } ?: com.voxmachinaaudio.player.audio.diagnostics.SourceMetadata(
                                    codec = "DSD",
                                    codecClass = com.voxmachinaaudio.player.common.CodecClass.LOSSLESS,
                                    bitDepth = 1,
                                    sampleRateHz = 0,
                                    channelCount = 2,
                                    durationMs = null,
                                    bitrateKbps = null,
                                    decoderPath = DecoderPath.DSD_DSF_PARSER,
                                )
                                val skipReason = SessionCreationDispatcher.humanizeRejection(
                                    reClassification.reason, rejectMeta, command.request.displayName, command.request.artist, getCurrentDsdProfile()
                                )
                                // Typed door for the creed's refusals, keyed on the REASON, not the copy; every other reason keeps the untyped string path unchanged.
                                val typedRejection = SessionCreationDispatcher.rejectionEngineError(
                                    reClassification.reason, rejectMeta, command.request.displayName, command.request.artist, getCurrentDsdProfile()
                                )
                                if (typedRejection != null) addCoordinatorEngineError(typedRejection) else addCoordinatorError(skipReason)

                                // reClassification.reason is a TrackRejectionReason, not a
                                // ProbeFailureReason — no typed reason at this site; null
                                // (safe-direction).
                                // The typed classifier reason enters the ladder's window, so a
                                // run of the creed's own refusals halts with the creed's words (derived
                                // inside recordRejection from the same window as the auth verdict).
                                val regimeRejectTrip = rejectionLadder.recordRejection(
                                    null, reClassification.reason, policy == FidelityPolicy.MODULATED_DSD,
                                )
                                if (regimeRejectTrip != null) {
                                    val haltMessage = rejectionLadderHaltMessage(
                                        regimeRejectTrip.allAuth, regimeRejectTrip.freshestReason, regimeRejectTrip.allCreedRefusals,
                                    )
                                    addCoordinatorError(haltMessage)
                                    dispatchQueueEvent(QueueEvent.SessionTerminated(SessionOutcome.ERROR, 0L), startMark)
                                } else {
                                    // Per-track regime-rejection below-threshold dispatch uses SKIPPED (NOT COMPLETED) to avoid _immediateCutPending suppression at PlaybackQueueCoordinator.kt:855.
                                    dispatchQueueEvent(QueueEvent.SessionTerminated(SessionOutcome.SKIPPED, 0L), startMark)
                                }
                                return@launch
                            }
                        }
                    } else {
                        setSessionOverrideSpec(null)  // Source metadata unavailable — fall back to scan-time spec
                        // Likewise drop the previous track's selection, so the assembly-start capture
                        // (SessionCreationDispatcher) cannot consume its Wide snapshot.
                        setCurrentRegimeSelection(null)
                        Log.w(TAG, "Per-track re-classify ($policy): sourceMetadata null — using scan-time spec")
                    }
                }

                val currentGen = queueCoordinator.currentGeneration.get()
                if (command.generation != currentGen) {
                    Log.w(TAG, "Queue StartTrack stale: command gen=${command.generation}, current=$currentGen — discarding")
                    activePrewarmedPayload.getAndSet(null)?.release()
                    orch?.cleanup()
                    return@launch
                }

                getOrchestrator()?.cleanup()
                setOrchestrator(orch)
                setFileMode(true)
                queueSessionGeneration.set(command.generation)
                setSessionDescription("Queue: ${command.request.displayName}")
                // Capture scrobble metadata for this track.
                setActiveScrobbleMetadata(command.request.scrobbleMetadata)

                // Bridge-storage of the active StartTrack request's libraryResolution sidecar BEFORE StartRequested is emitted, so the cold-start / adoption seam in SessionCreationDispatcher.adoptSession can read it via the activeLibraryResolution supplier and pass it into setStaticTier. Overwrite semantics: null overwrites (never preserves), so a non-substituted cold start publishes null and does not inherit a prior session's libraryResolution.
                activeStartTrackLibraryResolution = command.request.libraryResolution
                activeStartTrackSongId = command.request.id

                // Carry DV truth through to executeCreateSession.
                // Prewarmed: prewarm-time snapshot. Cold start: captured at StartTrack entry.
                setPendingDvSnapshot(coldDvSnapshot)

                publishWorkflowSnapshot()
                dispatchCoordinatorEvent(CoordinatorEvent.StartRequested)
            } catch (e: Exception) {
                // CancellationException from queueStartTrackJob?.cancel() at :1888 (supersede protocol) lands here. It is NOT a real failure — the new StartTrack is already launching. Preserve the "no stale DV leak" invariant from the non-CE body below, then re-throw so the coroutine terminates cleanly without firing the false toast / phantom rejection counter / paired terminal that the non-CE body emits. Cancellation cannot land post-StartRequested (all suspension points precede dispatchCoordinatorEvent at :2659), so sessionState is ABSENT through this path — the third pre-StartRequested carve-out site (see comment below).
                if (e is CancellationException) {
                    setPendingDvSnapshot(null)
                    throw e
                }
                VoxLog.e(TAG, "Queue StartTrack failed", e)
                setPendingDvSnapshot(null)  // Prevent stale DV leak on StartTrack failure
                // (CE path re-throws above; the body below runs on non-CE exceptions only.)
                // The failed request may not be reliably extractable in all exception paths (mid-reassignment, NPE-before-bind), so fall back to the generic humanized form. [rejectionLadder] still records the rejection to honor the unified halt ladder.
                //
                // Outer-catch wraps the dispatchCoordinatorEvent(CoordinatorEvent.StartRequested)
                // at the end of the try-block. A throwable post-StartRequested would leave
                // PlaybackCoordinator.sessionState == STARTING with no terminating event,
                // blocking computeIsStartLawful (PlaybackCoordinator.kt:736-742) — sessionState
                // must be ABSENT or terminal. We dispatch a paired CoordinatorEvent.SessionTerminated
                // BEFORE the QueueEvent dispatch, mirroring SessionCreationDispatcher.kt:1325-1340
                // and :1111-1114. The three pre-StartRequested carve-out sites (probe-fail,
                // pipeline-fail, and the supersede CE branch above) do NOT need this
                // pairing — sessionState is still ABSENT at those points.
                addCoordinatorError("Track skipped: file missing or deleted. Refresh the Census.")
                // No typed ProbeFailureReason at this site (generic exception catch) —
                // null (safe-direction).
                val outerCatchTrip = rejectionLadder.recordRejection(null)
                if (outerCatchTrip != null) {
                    val haltMessage = rejectionLadderHaltMessage(outerCatchTrip.allAuth, outerCatchTrip.freshestReason)
                    addCoordinatorError(haltMessage)
                    dispatchCoordinatorEvent(CoordinatorEvent.SessionTerminated(
                        SessionOutcome.ERROR,
                        haltMessage
                    ))
                    dispatchQueueEvent(QueueEvent.SessionTerminated(SessionOutcome.ERROR, 0L), startMark)
                } else {
                    dispatchCoordinatorEvent(CoordinatorEvent.SessionTerminated(
                        SessionOutcome.SKIPPED, null
                    ))
                    dispatchQueueEvent(QueueEvent.SessionTerminated(SessionOutcome.SKIPPED, 0L), startMark)
                }
            }
        }
    }

    private fun executeQueueStopSession() {
        // Stop-session entry: null source + render so the Pipeline Card / fidelity badge does not pin the prior track's values indefinitely across a terminal-but-not-detached state (user explicit stop, queue end, transport halt without DAC detach).
        //
        // Without this clear, the badge surface would freeze on the last track's source/render values until the next cold-start arms — which may be never (user closes app, switches output, etc.).
        //
        // Full source+render clear (not source-only): a session stop is not a same-regime drain-swap; the renderer is shutting down, not invariant.
        diagnosticsPublisher.clearSourceRenderForTransition()
        // An explicit stop resolves any in-flight start attempt
        // (a stop dispatched during the tap→sound window would otherwise leave
        // sessionStartPhase latched STARTING — the terminated event for a
        // never-assembled session may not round-trip through dispatchQueueEvent).
        diagnosticsPublisher.clearSessionStarting()
        dispatchCoordinatorEvent(CoordinatorEvent.StopRequested)
    }

    /**
     * queue.T14 — Execute [QueueCommand.ImmediateCutSwap].
     *
     * Transport-continuous immediate cut for same-regime manual next/prev skips.
     * Per queue.T13 (amended), no synchronous silence source is
     * installed at tap. Instead, the active swappable's T14 in-flight generation
     * flag is armed, which gates [SwappablePcmSource.isExhausted] /
     * [SwappableByteSource.isExhausted] / [SwappableDsdByteSource.isExhausted] to
     * force the pacing loop into `Starved` → reservoir drains → native worker
     * emits `g_silence_pattern` until Phase B commits the real source via T14
     * cut body on the pacing thread.
     *
     * Domain is determined from the active swappable references at tap time. The
     * "active domain" is whichever swappable is non-null in the lifecycle manager.
     * A payload type mismatch vs the active domain (e.g., float track → integer session)
     * is a REGIME_BREAK and falls through to cold-start via the commit guard.
     *
     * Synchronous phase (on the calling Main thread, before returning):
     * 1. Verify active session exists; if not, fall through to cold-start.
     * 1b. STOPGAP: a DSD Modulated session withdraws T14 and takes the cold-start door; steps 2-4 and the
     *    asynchronous phase are skipped for it. Removed when Defect B has a diagnosis and a cure.
     * 2. Determine active domain from swappable references.
     * 3. Pin [PacedStreamingSession._targetFrames] to [Long.MAX_VALUE].
     * 4. `armT14(capturedGeneration)` on the active swappable — ownership-taking
     *    flag that gates `isExhausted` off during the async build window.
     *    Arm-before-cancel ordering in the launch block is load-bearing.
     *
     * Asynchronous phase (on [Dispatchers.IO], carrying generation G):
     * 5. Private inline build — never touches [PrewarmController.context].
     * 6. Composite commit guard ([commitGuardLock]):
     *    - Generation stale (3b): discard silently. Do not cold-start.
     *    - [structuralConfigStale] / regime mismatch / domain mismatch (3c): cold-start.
     *    - All axes pass: [PacedStreamingSession.enqueueImmediateCut] (correct overload);
     *      lock releases immediately after enqueue.
     * 6b. OUTSIDE the lock: `ack.await()` under 500ms timeout. Branch on
     *     [T14Result]: [Success] → post-cut obligations; [Wedged] → cold-start;
     *     [Superseded] → silent no-op (newer T14 already queued).
     * 7. All eight post-cut obligations executed on Success.
     * 8. Any exception → cold-start cleanly.
     * Coroutine finally disarms the T14 in-flight flag for this generation
     * (ownership-checked; superseded-gen disarms are no-ops).
     */
    private fun executeQueueImmediateCutSwap(command: QueueCommand.ImmediateCutSwap) {
        val capturedGeneration = command.generation

        // Swap-PREPARE-time prefetch trigger
        // (onDrainSwapSourceAdvanced's own KDoc: "split prefetch from apply").
        // Fired as early as possible, before any build/cold-start branching
        // below, so the async DAO read has maximal lead time to warm the
        // pending cache before this swap's eventual commit callback applies
        // it synchronously.
        onDrainSwapSourcePrepared?.invoke(command.toTrack.id) {
            queueCoordinator.currentGeneration.get() == capturedGeneration
        }
        onTemperedSwapPrepared?.invoke(command.toTrack.id) { queueCoordinator.currentGeneration.get() == capturedGeneration }

        // Immediate-cut entry: `source` and the crossfade's stretch are cleared, `render` is not (see EngineDiagnosticsPublisher.clearSourceForTransition KDoc).
        //
        // T14 / drain-swap (same-regime) ONLY republishes `source` at the Phase B audible boundary (:1252); it deliberately preserves `render` because the rendering pipeline is invariant across same-regime swaps. Source-only blank is the correct T14 semantic: format / bit-depth / sample-rate (source-tier fields, which CAN differ within a same-regime swap, e.g. FLAC→ALAC) blank cleanly during the cut window; the fidelity badge (render-tier) holds its prior value because it remains true — render IS invariant across the same-regime cut.
        //
        // Cross-regime skips fall through to cold-start at :4062/:4129 below; that path uses the full clearSourceRenderForTransition() (cold-start re-clears both, and setStaticTier later republishes both for the new session).
        diagnosticsPublisher.clearSourceForTransition()

        // Eligibility axis 1: active session.
        val session = getActiveSession() as? com.voxmachinaaudio.player.engine.session.PacedStreamingSession
        val sessionSpec = getActiveSessionSpec()

        if (session == null || sessionSpec == null) {
            Log.i(TAG, "ImmediateCutSwap: no active PacedStreamingSession — falling through to cold-start")
            // Route through
            // issueImmediateCutColdStart so _immediateCutPending is cleared before the
            // cold-start is issued. A direct fallThroughToColdStart would leave the flag
            // pinned true indefinitely and silently suppress the next natural auto-advance.
            issueImmediateCutColdStart(command.fromTrack, command.toTrack, capturedGeneration)
            return
        }

        // STOPGAP.
        // Reason: a manual skip under DSD Modulated can latch the TC44Grip silent, and there is
        // no diagnosis yet (Defect B). Until there is one, a Modulated skip withdraws T14 and
        // takes the cold-start door the two fall-throughs above and below already use.
        // REMOVAL CONDITION: delete this block when Defect B has a diagnosis and a cure.
        // The Modulated T14 arm below is kept intact and dormant on purpose.
        if (session.isModulatedDsd) {
            Log.i(TAG, "ImmediateCutSwap: Withheld Cut stopgap — DSD Modulated skips cold-start")
            issueImmediateCutColdStart(command.fromTrack, command.toTrack, capturedGeneration)
            return
        }

        // Determine active domain from which swappable is live. Per
        // queue.T13 (amended), no synchronous silence source is installed at tap;
        // instead we arm the active swappable's T14 in-flight generation flag which
        // gates isExhausted off during the async Phase A build window. Silence (if any)
        // is emitted by the native worker's reservoir-empty g_silence_pattern fill once
        // the reservoir drains — the pacing loop parks under Starved, no Java-side write.
        val floatSwappable = getActiveSwappableSource()
        val byteSwappable = getActiveSwappableByteSource()
        val dsdSwappable = getActiveSwappableDsdByteSource()

        // Resolve domain to a per-swappable arm/disarm pair. Declared here so the
        // disarm closure captures the same swappable reference the arm call targeted;
        // any later swappable-reference mutation cannot redirect the disarm.
        val armT14: (Long) -> Unit
        val disarmT14: (Long) -> Unit
        when {
            floatSwappable != null -> {
                armT14 = { gen -> floatSwappable.armT14(gen) }
                disarmT14 = { gen -> floatSwappable.disarmT14(gen) }
            }
            byteSwappable != null -> {
                armT14 = { gen -> byteSwappable.armT14(gen) }
                disarmT14 = { gen -> byteSwappable.disarmT14(gen) }
            }
            dsdSwappable != null -> {
                armT14 = { gen -> dsdSwappable.armT14(gen) }
                disarmT14 = { gen -> dsdSwappable.disarmT14(gen) }
            }
            else -> {
                // No swappable available — session has no live transport source (abnormal).
                Log.i(TAG, "ImmediateCutSwap: no active swappable source — falling through to cold-start")
                // Route through
                // issueImmediateCutColdStart so _immediateCutPending is cleared.
                issueImmediateCutColdStart(command.fromTrack, command.toTrack, capturedGeneration)
                return
            }
        }

        // Pin targetFrames to Long.MAX_VALUE — prevents phantom SessionCompleted
        // while the inline build runs. Load-bearing: without it, framesEmitted advancing
        // through the (silent) phase can exhaust the old track's remaining targetFrames.
        session.pinTargetFramesToMax()

        // Arm-before-cancel ordering is load-bearing: armT14(capturedGeneration)
        // must execute BEFORE activeBuildJob?.cancel() so that the cancelled
        // prior-generation coroutine's disarm (via invokeOnCompletion) sees the
        // new ownership and its disarmT14 becomes a no-op via the ownership check.
        armT14(capturedGeneration)

        Log.i(TAG, "ImmediateCutSwap: t14InFlight armed for '${command.toTrack.displayName}' (gen=$capturedGeneration)")

        // Cancel any prior in-flight Phase A build coroutine. Matches queueStartTrackJob
        // idiom in executeQueueStartTrack. Phase B (NonCancellable) is never interrupted —
        // it runs to its terminal branch regardless. The prior Phase B, if active,
        // completes independently; the new Phase A launches concurrently (lawful per TR7).
        activeBuildJob?.cancel(CancellationException("ImmediateCutSwap superseded, gen=$capturedGeneration"))

        activeBuildJob = scope.launch(Dispatchers.IO) {
            runImmediateCutCoroutine(command, capturedGeneration)
        }.also { job ->
            // invokeOnCompletion fires EXACTLY ONCE when the Job reaches any terminal
            // state — normal completion, cancellation (including pre-dispatch scope
            // cancellation where the body never runs), or exception. This is the
            // Kotlin-documented mechanism for "always run cleanup when Job terminates,"
            // and unlike a try/finally wrapper inside the body, it fires even if the
            // coroutine body never begins execution (e.g., scope cancelled between
            // launch and dispatcher-pickup on the IO thread pool).
            //
            // Ownership-checked disarmT14 makes this safely idempotent if a successor
            // T14 generation has armed its own ownership in the meantime — the stale
            // disarm becomes a no-op via the `t14InFlightGeneration == generation`
            // check inside the swappable.
            job.invokeOnCompletion { disarmT14(capturedGeneration) }
        }
    }

    /**
     * queue.TR7 / queue.TR8 — Phase A (cancellable build) + Phase B (non-cancellable commit).
     *
     * Phase A: [buildPipelineForImmediateCut] — cooperative cancellation via [ensureActive]
     * checkpoints. Cancelled by a newer [activeBuildJob] or scope teardown.
     *
     * Phase B: [withContext(NonCancellable)] wrapping [commitPipelinePayload] — runs to
     * a terminal branch regardless of any cancellation signal. Phase B owns payload release
     * via its internal `finally` gate ([ownershipTransferred]).
     *
     * No outer payload tracker here: if Phase A throws, no payload exists. If Phase A
     * returns normally, [commitPipelinePayload] owns release on all terminal paths.
     * The window between Phase A returning and Phase B entering has no suspension point —
     * a pending [CancellationException] does not fire there.
     */
    private suspend fun runImmediateCutCoroutine(
        command: QueueCommand.ImmediateCutSwap,
        capturedGeneration: Long,
    ) {
        val buildResult: PrewarmController.PipelineBuildResult
        try {
            buildResult = buildPipelineForImmediateCut(command)
        } catch (ce: CancellationException) {
            Log.i(TAG, "ImmediateCutSwap: Phase A cancelled (gen=$capturedGeneration)")
            return
        } catch (e: Exception) {
            VoxLog.e(TAG, "ImmediateCutSwap: Phase A build failure, falling through to cold-start (gen=$capturedGeneration)", e)
            issueImmediateCutColdStart(command.fromTrack, command.toTrack, capturedGeneration)
            return
        }

        // Phase B — non-cancellable commit. Scope teardown or newer activeBuildJob
        // cancellation cannot interrupt this block. Duration bounded by:
        //   - withTimeoutOrNull(500) on ack.await() inside commitPipelinePayload
        //   - obligation execution or cold-start fallback dispatch (sub-50ms typical)
        // Worst case: ~500ms + cold-start dispatch overhead. Intentional per queue.TR8.
        withContext(NonCancellable) {
            commitPipelinePayload(buildResult, command, capturedGeneration)
        }
    }

    /**
     * queue.TR7 — suspend-friendly build helper for
     * the ImmediateCutSwap path only.
     *
     * Mirrors [buildPipelineForPrewarm] logic but inserts cooperative [ensureActive]
     * checkpoints between stages so a superseding skip can cancel a stale Phase A build
     * promptly. [buildPipelineForPrewarm] (also `suspend`) serves [PrewarmController].
     *
     * DSD path: [ensureActive] before [probeDsdHeaderOrRefuse]; NO check after
     * [buildDsdPrewarmPayload] returns a live payload (its own cancellation check runs on its
     * refusal path only; a check after a live payload would leak it - see the note at the call).
     * PCM path: [ensureActive] after selectSource, probe, buildPipeline, and BEFORE starting
     * the producer thread (critical: thread must not be started if already superseded).
     * The incoming track is classified BEFORE that start: a track the `MODULATED_DSD` creed
     * modulates returns [buildModulatedPrewarmResult] (a [SessionPayload.ModulatedPayload], no
     * float producer ever started), the same builder the prewarm lane uses.
     * The latch wait uses [awaitReadyLatchCancellable] for cooperative cancellation;
     * if cancelled mid-latch, the started producer thread is torn down before CE propagates.
     */
    private suspend fun buildPipelineForImmediateCut(
        command: QueueCommand.ImmediateCutSwap,
    ): PrewarmController.PipelineBuildResult {
        val wideTargetForAttempt = getWideOutputTargetLive()
        val spec = getCurrentSpec() ?: throw IllegalStateException("No spec for ImmediateCutSwap build")

        // DSD detection first — before orchestrator probe.
        coroutineContext.ensureActive()
        // The probe is suspending and runs in the caller's context, so cancellation
        // reaches it directly; no captured Job is passed.
        // Refusals THROW (runImmediateCutCoroutine's catch then issues the cold-start, whose probe is the single readout) and do not write the cold-start-owned lastDsdParseFailure, which this lane never reads - at the probe stage here, and at the payload stage inside buildDsdPrewarmPayload.
        val dsdInfo = probeDsdHeaderOrRefuse(command.toTrack, null, "ImmediateCutSwap")

        if (dsdInfo != null) {
            // DSD track — either StreamPayload (DoP/Native, no producer thread) OR a
            // DSD→PCM fallback pipeline (BufferedDsdPcmPipeline with producer thread
            // already started inside buildDsdPrewarmPayload).
            //
            // NO post-build ensureActive() here (the cancellation check buildDsdPrewarmPayload
            // runs is on its REFUSAL path only, before any payload exists). A
            // cancellation check AFTER buildDsdPrewarmPayload has returned a live
            // payload would leak on Phase A cancellation — runImmediateCutCoroutine's
            // catch exits without releasing (no outer heldPayload tracker). For the
            // fallback branch this would also leave a started producer thread running.
            // Any pending cancellation will be detected inside commitPipelinePayload's
            // DISCARD_STALE path under withContext(NonCancellable), which releases via
            // the sole-release-site finally (owning producer-thread teardown via
            // payload.release()).
            val callerContext = kotlinx.coroutines.currentCoroutineContext()
            return buildDsdPrewarmPayload(
                command.toTrack, spec, dsdInfo,
                lane = "ImmediateCutSwap",
                ensureActive = { callerContext.ensureActive() },
                wideOutputTargetSnapshot = wideTargetForAttempt,
                joinPermitted = false,
            )
        }

        // PCM path: orchestrator probe + pipeline
        val resolver = AndroidPlaybackSourceResolver(appContext)
        val orch = OneFilePlaybackOrchestrator(resolver)

        orch.selectSource(command.toTrack)
        coroutineContext.ensureActive()

        when (val probe = orch.probe(
            spec.sampleRateHz, spec.channelCount, filterMode = getResamplerFilterMode(),
            foldToMonoAdmitted = wideStereoConformApplies(swapConformPolicy()),
        )) {
            // Preserve typed reason through the throw so
            // SessionCreationDispatcher.humanizeSessionError can surface it via EngineError.
            is ProbeOutcome.Failed -> throw NetworkPipelineOpenException(probe.reason)
            // A resampler refusal is thrown typed (humanizeSessionError keys it to E23).
            is ProbeOutcome.Rejected -> throw rejectedProbeException(probe, command.toTrack)
            is ProbeOutcome.Ready -> { /* continue */ }
        }
        coroutineContext.ensureActive()

        when (val build = orch.buildPipeline()) {
            is PipelineOutcome.Failed -> throw Exception(build.error)
            is PipelineOutcome.Ready -> { /* continue */ }
        }
        coroutineContext.ensureActive()

        val pipeline = orch.preparedProducerPipeline()
            ?: throw Exception("ImmediateCutSwap requires buffered pipeline (FLAC or FFmpeg)")

        // Capture DV snapshot at build time and classify what regime the incoming track needs.
        // Decided BEFORE the float producer starts
        // (mirror of [buildPipelineForPrewarm]): the modulated family takes the prepared pipeline's
        // decoder over directly, so the decoder has ONE owner (the reader) and a float producer is
        // never started over it.
        val dvSnapshot = getDigitalVolumeEnabledLive()
        val sourceMeta = orch.sourceMetadata()
        val nextRegime = if (sourceMeta != null) {
            classifyNextTrackRegime(sourceMeta, dvSnapshot, wideTargetForAttempt)
        } else {
            null
        }

        // Critical checkpoint: ensureActive BEFORE starting the producer thread.
        // If cancelled here, no thread is started — no cleanup required.
        coroutineContext.ensureActive()
        if (sourceMeta != null && nextRegime != null && nextRegime.sourceKind == TransportSourceKind.MODULATED_PCM) {
            // NO cancellation check after this builder returns a live payload (see the DSD note
            // above): a pending cancellation is caught by commitPipelinePayload's DISCARD_STALE
            // path, whose sole-release-site finally releases the payload.
            return buildModulatedPrewarmResult(orch, sourceMeta, nextRegime, dvSnapshot)
        }
        pipeline.producerThread.start()

        // Latch wait — cooperative cancellation via awaitReadyLatchCancellable.
        // On cancellation, the started producer thread is torn down before CE propagates.
        try {
            val ready = awaitReadyLatchCancellable(pipeline.readyLatch, 2L)
            if (!ready) {
                Log.w(TAG, "ImmediateCutSwap: producer latch timed out — aborting build")
                pipeline.stopAndJoin()
                orch.cleanup()
                throw IllegalStateException("ImmediateCutSwap producer failed to start within 2s")
            }
        } catch (ce: CancellationException) {
            pipeline.stopAndJoin()
            orch.cleanup()
            throw ce
        }

        val sessionSpec = getActiveSessionSpec() ?: spec
        val payload: SessionPayload
        // The decoder tryBuildIntegerPipelineForPrewarm ACTUALLY
        // built, captured immediately after the call (synchronous, single-thread) so a
        // later unrelated build cannot overwrite it before this result is assembled.
        var builtIntegerDecoderPath: com.voxmachinaaudio.player.audio.diagnostics.DecoderPath? = null
        if (sourceMeta != null && canPrewarmIntegerBypass(sourceMeta, sessionSpec, dvSnapshot)) {
            val prewarmResolvedMime = orch.snapshot().probedMimeType
            val integerPipeline = tryBuildIntegerPipelineForPrewarm(command.toTrack, sourceMeta, prewarmResolvedMime)
            if (integerPipeline != null) {
                pipeline.stopAndJoin()
                payload = SessionPayload.IntegerPayload(integerPipeline)
                builtIntegerDecoderPath = prewarmIntegerDecoderPath
                Log.i(TAG, "ImmediateCutSwap integer bypass: ${sourceMeta.codec} ${sourceMeta.bitDepth}bit/${sourceMeta.sampleRateHz}Hz")
            } else {
                payload = SessionPayload.FloatPayload(pipeline)
            }
        } else {
            payload = SessionPayload.FloatPayload(pipeline)
        }

        return PrewarmController.PipelineBuildResult(
            payload = payload,
            regime = nextRegime,
            sourceMetadata = sourceMeta,
            targetFrames = orch.targetFrames(),
            fileDurationMs = orch.snapshot().fileDurationMs,
            resolvedMimeType = orch.snapshot().probedMimeType,
            digitalVolumeEnabled = dvSnapshot,
            decoderPath = builtIntegerDecoderPath,
            wideOutputTargetSnapshot = wideTargetForAttempt,
        )
    }

    /**
     * Await a [CountDownLatch] cooperatively from a coroutine.
     *
     * Spawns a daemon thread that blocks on [latch.await]. On coroutine cancellation
     * ([invokeOnCancellation]), the waiter thread is interrupted; it exits via
     * [InterruptedException] and the coroutine resumes with [CancellationException] from
     * the cooperative-cancellation mechanism. [CountDownLatch] has no callback API;
     * this thread + interrupt pattern is the canonical coroutine wrapper for it.
     *
     * @return true if latch counted to zero within [timeoutSec], false on timeout.
     */
    private suspend fun awaitReadyLatchCancellable(
        latch: java.util.concurrent.CountDownLatch,
        timeoutSec: Long,
    ): Boolean = suspendCancellableCoroutine { cont ->
        val waiter = Thread({
            try {
                val ready = latch.await(timeoutSec, TimeUnit.SECONDS)
                if (cont.isActive) cont.resumeWith(Result.success(ready))
            } catch (_: InterruptedException) {
                // Interrupted by invokeOnCancellation below. Coroutine cancellation
                // propagates via normal cooperative-cancellation flow; no action here.
            }
        }, "ImmediateCutLatchWaiter")
        waiter.isDaemon = true
        cont.invokeOnCancellation { waiter.interrupt() }
        waiter.start()
    }

    /**
     * queue.TR8 — Phase B: non-cancellable commit.
     *
     * Takes ownership of [buildResult] on entry. The outer `finally` ([ownershipTransferred])
     * is the **sole payload release site** — per-branch releases are removed.
     *
     * The [committed] DETECTOR flag distinguishes:
     * - `false`: source was never committed to the wire — safe to cold-start.
     * - `true`:  pacing thread has acked T14 Success — source is live. Cold-start here
     *            would fire a second StartTrack on top of the live cut. Post-ack
     *            obligation failures are logged and swallowed instead.
     *
     * queue.TR9: [queueSessionGeneration] is written unconditionally on [T14Result.Success],
     * **before** the post-ack generation re-check that gates user-visible obligations.
     * The tracker reflects hardware reality (which generation is on the wire), not
     * obligation-layer policy.
     */
    private suspend fun commitPipelinePayload(
        buildResult: PrewarmController.PipelineBuildResult,
        command: QueueCommand.ImmediateCutSwap,
        capturedGeneration: Long,
    ) {
        val payload = buildResult.payload
        // true once the pacing thread has taken ownership of the source via T14 ack Success.
        // Gates the outer finally — when true, pacing thread owns release, bridge must not.
        var ownershipTransferred = false
        try {
            // Compute newTargetFrames internally:
            // commitPipelinePayload owns buildResult, so the computation belongs here.
            val newTargetFrames: Long = when (val p = payload) {
                is SessionPayload.FloatPayload -> {
                    val upstream = p.pipeline.upstream
                    // A decoder that states no length yields to the carried stored target.
                    val sourceFrames: Long = com.voxmachinaaudio.player.engine.session.ModulatedPayloadFactory
                        .totalSourceFrames(upstream, buildResult.targetFrames)
                    val outputRateHz = ((getActiveSessionSpec() ?: getCurrentSpec())?.sampleRateHz
                        ?: p.pipeline.format.sampleRateHz).toLong()
                    val sourceRateHz = p.pipeline.format.sampleRateHz.toLong()
                    if (sourceRateHz != outputRateHz && sourceRateHz > 0) {
                        sourceFrames * outputRateHz / sourceRateHz
                    } else {
                        sourceFrames
                    }
                }
                is SessionPayload.DsdPcmFloatPayload -> inOutputDomain(p.targetFrames, p.format.sampleRateHz)
                // Unreachable: the immediate-cut lane builds with joinPermitted = false, and its arm below fails CLOSED to the
                // structural cold start before anything is committed. The prewarm-carried truth stands in for the record.
                is SessionPayload.DsdJoinPayload -> buildResult.targetFrames
                is SessionPayload.IntegerPayload -> buildResult.targetFrames
                is SessionPayload.DopPayload -> p.streamInfo.sampleCountPerChannel / 16
                is SessionPayload.NativePayload -> buildResult.targetFrames
                // Modulated: the prewarm builder already expressed the track in packed transport frames.
                is SessionPayload.ModulatedPayload -> buildResult.targetFrames
            }

            // DETECTOR flag: true once pacing has acked T14 Success.
            // Distinguishes pre-ack failures (cold-start safe) from post-ack obligation
            // failures (source is live on the wire — must NOT cold-start).
            var committed = false
            try {
                // The lock only holds for
                // the staleness/regime/generation checks AND the non-suspend enqueue.
                // The ack await() MUST happen OUTSIDE the lock — Kotlin forbids
                // suspension across `synchronized { }`.
                //
                // No per-branch payload.release() calls: the outer finally is the sole release site; ownershipTransferred gates it.
                val commitOutcome: CommitOutcome
                var t14Ack: CompletableDeferred<com.voxmachinaaudio.player.engine.session.T14Result>? = null
                // The tap's skip-fade length, taken under the guard with the enqueue (0 for any
                // payload that cannot carry it). A request that carries it owns the offset reset (see step 4 below).
                var skipFadeFrames = 0L
                // B's tempered resolution, published under the guard before the enqueue.
                var temperedAtCut: com.voxmachinaaudio.player.data.loudness.TemperedResolution? = null
                synchronized(commitGuardLock) {
                    val currentGen = queueCoordinator.currentGeneration.get()
                    when {
                        capturedGeneration != currentGen -> {
                            // Path 3b: stale generation — discard silently.
                            Log.i(TAG, "ImmediateCutSwap: stale generation ($capturedGeneration != $currentGen) — discarding")
                            commitOutcome = CommitOutcome.DISCARD_STALE
                        }
                        queueCoordinator.structuralConfigStale -> {
                            // Path 3c: structural config stale — cold-start.
                            Log.i(TAG, "ImmediateCutSwap: structuralConfigStale=true — falling through to cold-start")
                            commitOutcome = CommitOutcome.FAIL_COLD_START
                        }
                        buildResult.regime != getActiveTransportRegime() -> {
                            // Path 3c: regime mismatch — cold-start.
                            Log.i(TAG, "ImmediateCutSwap: regime mismatch (built=${buildResult.regime}, active=${getActiveTransportRegime()}) — falling through to cold-start")
                            commitOutcome = CommitOutcome.FAIL_COLD_START
                        }
                        else -> {
                            // All axes pass — enqueue T14 request on the session.
                            val currentSession = getActiveSession() as? com.voxmachinaaudio.player.engine.session.PacedStreamingSession
                            if (currentSession == null) {
                                Log.w(TAG, "ImmediateCutSwap: session vanished before commit — cold-start")
                                commitOutcome = CommitOutcome.FAIL_COLD_START
                            } else {
                                // Enqueue under lock; non-suspend. Returns null on
                                // swappable-type mismatch (structural cold-start).
                                // On null return: enqueueImmediateCutUnderGuard does NOT release internally
                                // (releases removed per sole-release-site principle); the outer finally
                                // releases the payload (ownershipTransferred stays false). On non-null
                                // return, ownership transfers to the pacing thread pending ack Success.
                                // (the stamp is read once, inside the enqueue; its value is read back below)
                                // The cut publishes B's resolution BEFORE the enqueue, so the
                                // cut resets the stage on it after its flush; it is shown once the cut succeeds.
                                temperedAtCut = runCatching { onTemperedJoin?.invoke(command.toTrack.id) }.getOrNull()
                                // The incoming track's seed, run by the pacing thread inside the cut on a skip-fade
                                // request (after its withdraw-or-flush split, before the ack); it catches internally, as seedUnderBracket does.
                                val seedAtCut: () -> Unit = {
                                    try {
                                        onNormalizationBoundaryCleared?.invoke()
                                    } catch (t: Throwable) {
                                        Log.w(TAG, "T14 seedAtCut: onNormalizationBoundaryCleared threw - continuing", t)
                                    }
                                    try {
                                        onDrainSwapSourceAdvanced?.invoke(buildResult.sourceMetadata, command.toTrack.id, temperedAtCut)
                                    } catch (t: Throwable) {
                                        Log.w(TAG, "T14 seedAtCut: onDrainSwapSourceAdvanced threw - continuing", t)
                                    }
                                }
                                t14Ack = enqueueImmediateCutUnderGuard(
                                    currentSession, buildResult, newTargetFrames, command.toTrack.uriString, temperedAtCut,
                                    seedAtCut,
                                    { cutPair, spanFrames, outgoing -> levelAtSkipMix(currentSession, cutPair, spanFrames, outgoing) },
                                )
                                skipFadeFrames = cutSkipFadeFrames
                                commitOutcome = if (t14Ack != null) CommitOutcome.ENQUEUED
                                    else CommitOutcome.FAIL_COLD_START
                            }
                        }
                    }
                }

                // Session-lifetime invariant: the lawful sources of T14Result.Wedged
                // during a cut are (a) `session.stop()`, (b) the pacing-thread
                // flushReservoir returning false, (c) an unknown swappable type, and (d) the T14 shape
                // floor (PacedStreamingSession.performT14Rite step 0, "swap target shape mismatch").
                //
                // Post-ack generation re-verify IS required on the Success branch.
                // Only governs
                // user-visible obligations; queueSessionGeneration write is unconditional
                // (queue.TR9).
                when (commitOutcome) {
                    CommitOutcome.DISCARD_STALE -> {
                        // 3b: silent discard. The owning generation's coroutine handles it.
                        queueCoordinator.clearImmediateCutPending(capturedGeneration)
                        return  // exits commitPipelinePayload; outer finally releases payload
                    }
                    CommitOutcome.FAIL_COLD_START -> {
                        issueImmediateCutColdStart(command.fromTrack, command.toTrack, capturedGeneration)
                        return  // outer finally at :3544 is the sole release site regardless of
                                // which null-return branch fired inside enqueueImmediateCutUnderGuard
                                // (no internal release
                                // occurs on any null-return path).
                    }
                    CommitOutcome.ENQUEUED -> {
                        // Await the pacing thread's ack OUTSIDE the lock. 500ms bound
                        // defends against wedged transport; healthy path is microseconds.
                        val ack = t14Ack
                            ?: error("ENQUEUED outcome without ack deferred — invariant violated")
                        val t14Result = withTimeoutOrNull(500) { ack.await() }
                            ?: com.voxmachinaaudio.player.engine.session.T14Result.Wedged("bridge-side await timeout")

                        when (t14Result) {
                            is com.voxmachinaaudio.player.engine.session.T14Result.Wedged -> {
                                Log.w(TAG, "ImmediateCutSwap: T14 wedged (${t14Result.reason}) — falling through to cold-start")
                                issueImmediateCutColdStart(command.fromTrack, command.toTrack, capturedGeneration)
                                return  // outer finally releases payload
                            }
                            com.voxmachinaaudio.player.engine.session.T14Result.Superseded -> {
                                Log.d(TAG, "ImmediateCutSwap: T14 superseded by later request (gen=$capturedGeneration)")
                                return  // outer finally releases payload
                            }
                            com.voxmachinaaudio.player.engine.session.T14Result.Success -> {
                                // Pacing thread proved the audible cut.
                                // queue.TR9: write queueSessionGeneration unconditionally on Success,
                                // BEFORE the post-ack generation re-check that gates user-visible
                                // obligations. Tracker reflects hardware reality — the pacing thread
                                // is already streaming capturedGeneration's content.
                                //
                                // Obligation #0b — align queueSessionGeneration with the post-cut generation.
                                // Without this, the SLM generation gate at SessionLifecycleManager:1022
                                // (getQueueSessionGeneration() == currentGen) fails for the rest of the
                                // session, silently suppressing QueueEvent.SessionTerminated and PacingUpdate
                                // dispatches. Natural end of the cut target track → no auto-advance → queue
                                // appears dead. Mirrors executeQueueStartTrack (~:2645) and applyBoundaryTransition
                                // (~:1210) which both perform this write on their commit paths.
                                //
                                // TR7 monotonic-max update: two concurrent IO continuations (gen
                                // N+1 and gen N+2) may both reach this site if N+1 completes after N+2.
                                // updateAndGet { max } ensures the field never regresses from N+2 to N+1
                                // regardless of continuation ordering. Style note: this site writes raw
                                // updateAndGet directly on a bare AtomicLong; the adjacent write below uses
                                // monotonicAdvanceTrackGeneration() which encapsulates identical semantics
                                // on a PSS-owned field. Both resolve to the same maxOf invariant — do not
                                // "harmonize" by dropping the maxOf when editing either site.
                                queueSessionGeneration.updateAndGet { existing -> maxOf(existing, capturedGeneration) }

                                // Session track-generation advance is unconditional on Success,
                                // adjacent to the queueSessionGeneration advance above. Both writes are
                                // paired and precede committed = true — they reflect hardware reality (the
                                // pacing thread is streaming capturedGeneration's content) regardless of
                                // whether the post-ack generation re-check treats obligations as current
                                // or stale. eligibleSession hoisted here so the write is structurally
                                // unconditional; no suspend between this site and the write below.
                                //
                                // NOTE — pair-atomicity: these two writes are individually atomic (each is
                                // its own AtomicLong.updateAndGet CAS) but NOT atomic as a pair. A pacing-
                                // thread snapshot landing between this write and the one below observes a
                                // transient (queueSessionGeneration=N+2, currentTrackGeneration=N+1-or-prior)
                                // mismatch. The window is sub-microsecond (two consecutive AtomicLong ops).
                                // MediaSyncProjection's coherence gate and the SLM terminal-event gate absorb
                                // the mismatch via existing coerce-to-zero behavior. Pair-atomic encoding
                                // (GenerationPair wrapped in AtomicReference) is deferred to post-1.0
                                // architecture review.
                                val eligibleSession = getActiveSession() as? com.voxmachinaaudio.player.engine.session.PacedStreamingSession
                                eligibleSession?.monotonicAdvanceTrackGeneration(capturedGeneration)

                                committed = true  // DETECTOR: pacing thread has swapped source on the wire

                                // Ownership transfer is declared IMMEDIATELY
                                // on T14 Success, before any obligation work that could (structurally
                                // — not currently reachable) throw. If such a throw escaped the inner
                                // obligation try/catch, the outer catch would see committed==true (no
                                // cold-start) and the outer finally would attempt payload.release() on
                                // a source the pacing thread already owns — a double-release. Moving
                                // the flag up makes the transfer unconditional on Success.
                                ownershipTransferred = true

                                // T14 supersession: release any bypassed gapless prewarm payload.
                                // T14 cut means the natural successor (prewarmed for the old track's
                                // end) was bypassed — its SessionPayload would otherwise leak.
                                // Best-effort, non-throwing: a release() throw must NOT short-circuit
                                // commitImmediateCut / clearImmediateCutPending / scrobble / RG /
                                // state updates — audio is already cut on the wire.
                                // Claim-then-release: the atomic swap empties the slot BEFORE
                                // release so a throw cannot leave the field pointing at a
                                // partially-released payload.
                                val staleParkedPayload = activePrewarmedPayload.getAndSet(null)
                                if (staleParkedPayload != null) {
                                    runCatching { staleParkedPayload.release() }.onFailure { ex ->
                                        Log.w(TAG, "T14: prewarm release threw, continuing", ex)
                                    }
                                }

                                // Post-ack stale-gen re-check gates user-visible obligations ONLY.
                                // If a later skip bumped currentGeneration between our enqueue and our ack,
                                // the cut is already obsolete from the user's perspective — treat as
                                // Superseded for obligations. queueSessionGeneration is already written.
                                val currentGenNow = queueCoordinator.currentGeneration.get()
                                if (capturedGeneration == currentGenNow) {
                                    // Post-ack obligations run inside their own try/catch.
                                    // Failures are logged and swallowed — source is already live on the
                                    // wire. A cold-start here would dispatch StopSession + StartTrack
                                    // on top of live audio. Do NOT call issueImmediateCutColdStart.
                                    try {
                                        // Engine-thread post-commit.
                                        val t14SourceRateHz: Int? = when (val p = buildResult.payload) {
                                            is SessionPayload.FloatPayload -> p.pipeline.format.sampleRateHz
                                            is SessionPayload.DsdPcmFloatPayload -> p.format.sampleRateHz
                                            // The join form is never built by the cut lane (joinPermitted = false; its enqueue arm fails closed).
                                            is SessionPayload.IntegerPayload, is SessionPayload.DopPayload,
                                            is SessionPayload.NativePayload, is SessionPayload.ModulatedPayload,
                                            is SessionPayload.DsdJoinPayload -> null
                                        }
                                        if (t14SourceRateHz != null) {
                                            onT14ResamplerCommitted?.invoke(t14SourceRateHz)
                                        }

                                        // 1. rearmPrewarm — close the suppression window opened at tap time.
                                        queueCoordinator.rearmPrewarm()
                                        restampWideOutputTarget(buildResult.wideOutputTargetSnapshot)

                                        // 2. Scrobble events.
                                        getScrobbleListener()?.onTrackSessionEnded()
                                        setScrobbleEndedViaTransition(true)
                                        val incomingScrobbleMeta = command.toTrack.scrobbleMetadata
                                        setActiveScrobbleMetadata(incomingScrobbleMeta)
                                        getScrobbleListener()?.onTrackSessionStarted(incomingScrobbleMeta, java.time.Instant.now())

                                        // 3. ReplayGain re-seed (+ LOUDNESS re-seed, additive — see
                                        // onDrainSwapSourceAdvanced's own KDoc).
                                        //
                                        // T14 sequencing: the
                                        // pacing thread's performT14Rite ran FIRST — its step 1
                                        // flushed the reservoir (nativeFlushReservoir, which promoted
                                        // any pending factor to live and emptied the FIFO), then the
                                        // cut source went live and the ack returned; this seed runs
                                        // AFTER that cut, engine-side (a skip-fade request is the
                                        // exception: its seed ran inside the cut, see below). The
                                        // reservoir therefore holds only the incoming track, so the seed's write must be LIVE:
                                        // the controller is deliberately NOT armed here (no marker is
                                        // set on this path), and the cleared hook closes any window a
                                        // superseded drain-swap commit may have left open.
                                        //
                                        // The T14 window: the stage resets at the cut itself
                                        // (temperedAtCut is published before the enqueue), but this seed - the factor AND its credit - lands
                                        // after the ack. Off the skip-fade route the incoming track's first chunks therefore play at the
                                        // outgoing track's factor for the ack-to-seed interval; the credit begins with the factor, not with the stage.
                                        // A skip-fade request (skipFadeFrames > 0) seeded INSIDE the cut, before the ack (its
                                        // seedAtCut), so this copy is withheld for it, exactly as the offset reset below is.
                                        // The bridge's pending count is 0 here (cancelSpeculation zeroed it at
                                        // the tap), and that is load-bearing for the DAC: with no window open, this seed's writes refresh
                                        // the heard state (GainController.displayed), which the hardware dispatch below reads.
                                        if (skipFadeFrames == 0L) {
                                            onNormalizationBoundaryCleared?.invoke()
                                            onDrainSwapSourceAdvanced?.invoke(buildResult.sourceMetadata, command.toTrack.id, temperedAtCut)
                                        }
                                        // The seed suppresses its hardware dispatch and this cut has no §TR6(b), so the resync
                                        // is minted here, after the seed's write (it reads the heard state; see the hook's declaration). For a
                                        // skip-fade request the seed ran in the cut: with a hold installed this resync resolves the outgoing
                                        // snapshot and rewrites the level the DAC is already at, and with none (the flush fallback, span 0,
                                        // a sink without normalization) it is the DAC's step to the incoming track.
                                        runCatching { onHardwareRgBoundary?.invoke() }
                                            .onFailure { Log.w(TAG, "T14 post-ack: onHardwareRgBoundary threw — continuing", it) }
                                        // B's resolution, published before the cut, is heard now.
                                        runCatching { onTemperedBoundaryReached?.invoke(temperedAtCut) }

                                        // 4. Track-offset bookkeeping.
                                        // A skip-fade request's offset is the pacing thread's (its cut resets it, and
                                        // the A-alone prefix moves it): a write of 0 here could land after the prefix's.
                                        if (skipFadeFrames == 0L) setTrackOffsetFrames(0L)
                                        setCurrentTrackDurationFrames(newTargetFrames)

                                        // 5. Active track URI.
                                        setActiveTrackUriString(command.toTrack.uriString)
                                        setActiveTrackServerId(command.toTrack.sourceServerId)
                                        setActiveTrackMimeType(command.toTrack.mimeType)
                                        setActiveTrackServerDeclaredTranscode(command.toTrack.serverDeclaredTranscode)

                                        // 6. Source metadata.
                                        // Gapless boundary: buildResult.sourceMetadata
                                        // carries the FLOAT PROBE's decoderPath; reconcile against
                                        // buildResult.decoderPath (the decoder ACTUALLY built — see the
                                        // capture comment above where builtIntegerDecoderPath is assigned)
                                        // before publishing, so the Pipeline Card never renders a decoder
                                        // that did not produce the DAC bytes. Strict no-op when
                                        // buildResult.decoderPath is null or already agrees.
                                        val reconciledSourceMetadata = buildResult.sourceMetadata?.let {
                                            reconcileIntegerDecoderLabel(it, buildResult.decoderPath)
                                        }
                                        if (reconciledSourceMetadata != null) {
                                            // A modulated cut republishes its per-track modulator
                                            // facts with the source (the cut builds a ModulatedPayload).
                                            val cutModulatedSpec = (buildResult.payload as? SessionPayload.ModulatedPayload)?.spec
                                            if (cutModulatedSpec != null) {
                                                diagnosticsPublisher.updateModulatedTrackMetadata(
                                                    reconciledSourceMetadata, cutModulatedSpec,
                                                )
                                            } else {
                                                // The Wide conform stages of the cut-in track ride with its source.
                                                diagnosticsPublisher.updateSourceMetadata(
                                                    reconciledSourceMetadata,
                                                    channelTransforms = wideConformStagesOf(buildResult.payload),
                                                    dsdiffChannelOrderWitnessed = wideOrderWitnessedOf(buildResult.payload),
                                                )
                                                publishSwapSourceShape(buildResult.payload)
                                            }
                                        }
                                        // `diag.T1`
                                        // static-tier publish at immediate-cut.
                                        // Verbatim INCLUDING null; overwrites,
                                        // never OR-s.
                                        diagnosticsPublisher.updateLibraryResolution(
                                            command.toTrack.libraryResolution,
                                        )
                                        // A matched boundary may have published between the entry's clear and this cut.
                                        if (skipFadeFrames == 0L) diagnosticsPublisher.updatePassageStretch(null)

                                        // 7 + 8: queue advance + transition event + snapshot.
                                        val commitCommands = synchronized(queueLock) {
                                            queueCoordinator.commitImmediateCut(
                                                fromTrack = command.fromTrack,
                                                toTrack = command.toTrack,
                                                generation = capturedGeneration,
                                            )
                                        }
                                        for (cmd in commitCommands) { executeQueueCommand(cmd) }

                                        // Update prewarm source metadata (mirrors applyBoundaryTransition).
                                        // Store the RECONCILED
                                        // value (not the raw float-probe buildResult.sourceMetadata) so a
                                        // future consumer of this field cannot reintroduce the mislabel.
                                        prewarmSourceMetadata = reconciledSourceMetadata ?: buildResult.sourceMetadata
                                        prewarmTargetFrames = newTargetFrames
                                        prewarmFileDurationMs = buildResult.fileDurationMs

                                        // queue.T14: cut committed — clear pending flag.
                                        queueCoordinator.clearImmediateCutPending(capturedGeneration)

                                        // The T14 ack - the cut track is live and the queue has
                                        // advanced (commitImmediateCut above), so the pair is recomputed. After the
                                        // whole causal sequence, outside queueLock. Fenced inside.
                                        publishPassageConfig("t14")

                                        Log.i(TAG, "ImmediateCutSwap: cut complete — '${command.toTrack.displayName}' (gen=$capturedGeneration, frames=$newTargetFrames)")
                                    } catch (e: Exception) {
                                        // Post-T14-ack obligation failure. Source is already live on the
                                        // wire. Log and swallow — do NOT cold-start.
                                        VoxLog.e(TAG, "ImmediateCutSwap: post-ack obligation threw (cut is live — NOT dispatching cold-start); gen=$capturedGeneration", e)
                                        // clearImmediateCutPending is a SUCCESS obligation step that may
                                        // not have run before the throw. Clear defensively here.
                                        queueCoordinator.clearImmediateCutPending(capturedGeneration)
                                    }
                                } else {
                                    // Post-ack stale-gen: user already skipped again.
                                    // queueSessionGeneration is already written (TR9).
                                    // Obligations skipped — the newer generation's coroutine runs theirs.
                                    Log.d(TAG,
                                        "ImmediateCutSwap: T14 ack Success but captured gen $capturedGeneration is stale " +
                                            "(current=$currentGenNow) — obligations skipped, tracker coherent",
                                    )
                                    // Rearm prewarm (not user-visible, but structural) and clear pending.
                                    queueCoordinator.rearmPrewarm()
                                    queueCoordinator.clearImmediateCutPending(capturedGeneration)
                                }
                                // ownershipTransferred was set above, immediately on T14 Success.
                            }
                        }
                    }
                }
            } catch (e: Exception) {
                // PRE-T14-ack failure — source was never committed to the wire.
                if (!committed) {
                    VoxLog.e(TAG, "ImmediateCutSwap: pre-ack failure, falling through to cold-start (gen=$capturedGeneration)", e)
                    issueImmediateCutColdStart(command.fromTrack, command.toTrack, capturedGeneration)
                } else {
                    // Post-ack exception that escaped the inner obligation handler (should not
                    // occur with the inner try/catch, but defensive). Source is live — no cold-start.
                    VoxLog.e(TAG, "ImmediateCutSwap: post-ack exception escaped obligation handler (gen=$capturedGeneration)", e)
                }
            }
        } finally {
            // Sole payload release site. If ownershipTransferred == true,
            // the pacing thread owns the source; bridge must not release. On all other paths
            // (DISCARD_STALE, FAIL_COLD_START, pre-ack exception, Wedged, Superseded), release here.
            //
            // enqueueImmediateCutUnderGuard null-return paths do not call payload.release()
            // internally — they return null and the outer finally here is the authoritative
            // release site. Sole-release-site invariant is clean across all paths.
            //
            // A modulated cut STARTS its producer inside the door
            // ([enqueueImmediateCutUnderGuard]) and installs it as the active DSD pipeline BEFORE the ack. A
            // commit that ends Wedged / Superseded / by exception must therefore stop that producer before the
            // release closes the reader under it (see [releaseUnownedPayload]).
            if (!ownershipTransferred) releaseUnownedPayload(payload, getActiveDsdPipeline())
        }
    }

    /** queue.T14: Outcome of the composite commit guard.
     *  - [ENQUEUED] — all guards passed; T14 request enqueued on the session. The
     *    caller awaits the ack outside the lock and branches on [T14Result].
     *  - [DISCARD_STALE] — captured generation is older than current.
     *  - [FAIL_COLD_START] — one of: structural-config-stale, regime mismatch,
     *    session vanished, swappable type mismatch.
     *  ENQUEUED means the request reached the session queue, not that the cut
     *  happened. The cut is proven audible only on
     *  [T14Result.Success] after [CompletableDeferred.await]. */
    private enum class CommitOutcome { ENQUEUED, DISCARD_STALE, FAIL_COLD_START }

    /**
     * The skip's level callback, run ONCE by the host at the mix's first chunk, before any frame of it is mixed
     * (pacing thread, the written cursor at W), under the controller's lock. The cut holds it only when it installed a hold: its withdrawal staged
     * the unplaced entry (DIGITAL with DVC on at the cut), or, under HARDWARE ([outgoing] non-null, decided once in the cut), the hand-over's queue entry
     * alone. It forms A's level from [cutPair], the pair in force at the cut (under HARDWARE from [outgoing], the state the cut resolved for the cut's byte,
     * and [cutPair] is never read), and B's from the fresh state, both through the one level function, and asks for the entry at W + R (into a quieter track) or W (otherwise). **The move sits in a `finally`**: whatever
     * throws, the entry is placed (by Delta = 0 when the levels were not read), or the sentinel would never promote. The session places the
     * entry and sets its queue edge from the move's return. The returned law follows that return, never the request:
     * R gives the heard law, held; 0 gives the louder law when gA < gB and unity otherwise; -1 gives unity.
     * A toggle that took the wire off DIGITAL before W reads as unity, with the entry still placed. Under HARDWARE no native move is made; the queue edge alone is set.
     */
    private fun levelAtSkipMix(
        session: PacedStreamingSession,
        cutPair: FloatArray,
        spanFrames: Int,
        outgoing: com.voxmachinaaudio.player.engine.gain.DisplayedNormalization?,
    ): PassageLaw {
        var law = PassageLaw.UNITY
        underPassageNormLock {
            var read: PassageLaw? = null
            var requested = 0L
            var placed = -1L
            try {
                // The half was decided once in the cut and rides in [outgoing] (non-null is the DAC half; the snapshot is the one reading); the live sink is not re-read to choose it. Under the DAC half
                // gA is the level of [outgoing], the snapshot the cut resolved for the cut's byte (carried by value, never re-read), the cut pair is never written, and no native entry exists to move.
                val levels = when {
                    outgoing != null -> PassageLaw.of(getPassageHeardLevel(outgoing), getPassageLevelLinear())
                    getPassageNormalizationOnWire() -> PassageLaw.of(getPassageLevelOfPair(cutPair[0], cutPair[1]), getPassageLevelLinear())
                    else -> null
                }
                if (levels != null) {
                    if (levels.gA > levels.gB) requested = spanFrames.toLong()
                    read = levels
                }
            } catch (t: Throwable) {
                Log.w(TAG, "T14 level callback: the level read threw - the entry is placed at W under unity", t)
                requested = 0L
                read = null
            } finally {
                placed = session.placeSkipEntry(requested, nativeMove = outgoing == null)
            }
            val levels = read
            if (levels != null) {
                law = when {
                    requested > 0L && placed == requested -> levels.withWireHeld()
                    placed == 0L && levels.gA < levels.gB -> levels
                    else -> PassageLaw.UNITY
                }
            }
        }
        return law
    }

    /**
     * queue.T14 — Execute the actual source swap enqueue for all three domains.
     *
     * Called from inside the [commitGuardLock] block after all guard axes have passed.
     * Dispatches to the correct [PacedStreamingSession.enqueueImmediateCut] overload
     * based on the built payload type. The active session's swappable reference is
     * re-read here (under the guard) to verify it has not been torn down between
     * tap time and commit time.
     *
     * Pre-cut preamble (producer
     * `requestStop`, active-pipeline rebind) remains on the engine/bridge thread
     * BEFORE the enqueue. The enqueue itself is non-suspend (safe under
     * [commitGuardLock]). The returned ack MUST be awaited OUTSIDE the lock by
     * the caller — `ack.await()` is a suspend point and Kotlin forbids suspension
     * across `synchronized { }`.
     *
     * Domain routing:
     * - [SessionPayload.FloatPayload] / [SessionPayload.DsdPcmFloatPayload] → float overload
     *   ([SwappablePcmSource] + [PcmFloatSource])
     * - [SessionPayload.IntegerPayload] → byte overload
     *   ([SwappableByteSource] + [PcmByteSource])
     * - [SessionPayload.DopPayload] / [SessionPayload.NativePayload] → DSD overload
     *   ([SwappableDsdByteSource] + [DsdByteReader])
     *
     * @return The ack [CompletableDeferred] to await for the pacing thread's
     *   [T14Result]. Returns `null` if the swappable type does not match the built
     *   payload type (structural cold-start) — the payload is NOT released internally
     *   on any null-return path (the sole-release-site invariant lives in
     *   [commitPipelinePayload]'s outer finally). The caller should dispatch
     *   `issueImmediateCutColdStart`.
     *
     *   The modulated arm is the one that STARTS a producer here (and installs it as the active DSD
     *   pipeline) before it returns the ack: when the commit then does not transfer ownership, the
     *   outer finally stops that pipeline before releasing the payload ([releaseUnownedPayload]).
     */
    private fun enqueueImmediateCutUnderGuard(
        currentSession: com.voxmachinaaudio.player.engine.session.PacedStreamingSession,
        buildResult: PrewarmController.PipelineBuildResult,
        newTargetFrames: Long,
        // The incoming track's URI: selects the modulated first-fill budget.
        // NOT the live active-track URI, which still names the track being cut away from.
        incomingUriString: String?,
        // B's published tempered resolution; the float arms carry it to the cut's reset.
        temperedAtCut: com.voxmachinaaudio.player.data.loudness.TemperedResolution? = null,
        // The incoming track's seed and the skip's level callback; the float arms carry them to the cut.
        seedAtCut: (() -> Unit)? = null,
        levelAtMix: ((cutPair: FloatArray, spanFrames: Int, outgoing: com.voxmachinaaudio.player.engine.gain.DisplayedNormalization?) -> PassageLaw)? = null,
    ): CompletableDeferred<com.voxmachinaaudio.player.engine.session.T14Result>? {
        // The tap's decision, read ONCE for this cut (self-validating: target URI and epoch). The caller reads
        // it back from [cutSkipFadeFrames] under the same guard hold for the offset step.
        val skipFade = takeTappedSkipFadeFrames(buildResult.payload, incomingUriString)
        cutSkipFadeFrames = skipFade
        // Cleared ahead of the cut: a matched skip publishes its figures from inside the mix.
        if (skipFade > 0L) diagnosticsPublisher.updatePassageStretch(null)
        when (val p = buildResult.payload) {
            is SessionPayload.FloatPayload -> {
                val sw = getActiveSwappableSource()
                if (sw == null) {
                    // Payload release is the caller's responsibility via outer finally.
                    Log.w(TAG, "ImmediateCutSwap: FloatPayload but no active SwappablePcmSource — cold-start")
                    return null
                }
                // Conform (Wide) and shape-check BEFORE any side effect; a refused
                // target takes the existing structural cold-start (null), the payload released by the caller.
                val cutSource = conformedSwapTarget(sw, p.pipeline.source, "ImmediateCutSwap (float)")
                    ?: return null
                // The install (SessionLifecycleManager.installFloatPipeline) stops the outgoing
                // float pipeline, publishes the new one, and retires a stale DsdPcm pointer.
                setActiveSessionPipeline(p.pipeline)
                return currentSession.enqueueImmediateCut(
                    swappable = sw,
                    newSource = cutSource,
                    newPipeline = p.pipeline.buffer,
                    newTargetFrames = newTargetFrames,
                    // Pass session resampler ref + new source rate so the pacing
                    // thread can reconfigure the ratio atomically with the source swap.
                    resamplerRef = getSessionResampler(),
                    newSourceRateHz = p.pipeline.format.sampleRateHz,
                    skipFadeFrames = skipFade,
                    skipCommitSeq = cutSkipCommits,
                    skipMatch = cutSkipMatch,
                    temperedAtCut = temperedAtCut,
                    seedAtCut = seedAtCut,
                    levelAtMix = levelAtMix,
                    normalizationOnWire = getPassageNormalizationOnWire,
                    heardHardwareSnapshot = getPassageHeardHardwareSnapshot,
                )
            }
            is SessionPayload.DsdPcmFloatPayload -> {
                val sw = getActiveSwappableSource()
                if (sw == null) {
                    // Payload release is the caller's responsibility via outer finally.
                    Log.w(TAG, "ImmediateCutSwap: DsdPcmFloatPayload but no active SwappablePcmSource — cold-start")
                    return null
                }
                // Conform (Wide) and shape-check before any side effect - see the float arm above.
                val cutSource = conformedSwapTarget(sw, p.pipeline.source, "ImmediateCutSwap (DSD to PCM)")
                    ?: return null
                // The install (SessionLifecycleManager.installDsdPcmPipeline) stops the outgoing
                // decimator, publishes the new one, and retires a stale float pointer.
                setActiveDsdPcmPipeline(p.pipeline)
                return currentSession.enqueueImmediateCut(
                    swappable = sw,
                    newSource = cutSource,
                    newPipeline = p.pipeline.buffer,
                    newTargetFrames = newTargetFrames,
                    // DSD→PCM float domain also uses HotSwappableResamplerSource.
                    resamplerRef = getSessionResampler(),
                    newSourceRateHz = p.format.sampleRateHz,
                    skipFadeFrames = skipFade,
                    skipCommitSeq = cutSkipCommits,
                    skipMatch = cutSkipMatch,
                    temperedAtCut = temperedAtCut,
                    seedAtCut = seedAtCut,
                    levelAtMix = levelAtMix,
                    normalizationOnWire = getPassageNormalizationOnWire,
                    heardHardwareSnapshot = getPassageHeardHardwareSnapshot,
                )
            }
            is SessionPayload.DsdJoinPayload -> {
                // A join form is the continuation of a LIVE track's decimator: it has no pipeline to cut to. The cut lane
                // builds with joinPermitted = false, so this is unreachable by construction; fail CLOSED to the structural
                // cold start (the payload is released by the caller's outer finally, closing its reader).
                Log.w(TAG, "ImmediateCutSwap: DsdJoinPayload has no pipeline to cut to — cold-start")
                return null
            }
            is SessionPayload.IntegerPayload -> {
                val sw = getActiveSwappableByteSource()
                if (sw == null) {
                    // Payload release is the caller's responsibility via outer finally.
                    Log.w(TAG, "ImmediateCutSwap: IntegerPayload but no active SwappableByteSource — cold-start")
                    return null
                }
                if (!integerSwapChannelsLawful(sw.channelCount, p.pipeline.source.channelCount)) {
                    // Defence in depth (C3): a raw source of another channel shape must never land in the live swappable.
                    Log.w(TAG, "ImmediateCutSwap: integer payload channel shape ${p.pipeline.source.channelCount}ch is not lawful for the " +
                        "active ${sw.channelCount}ch swappable — cold-start")
                    return null
                }
                getActiveByteSessionPipeline()?.requestStop()
                setActiveByteSessionPipeline(p.pipeline)
                val ack = currentSession.enqueueImmediateCut(
                    swappable = sw,
                    newSource = p.pipeline.source,
                    newTargetFrames = newTargetFrames,
                )
                // T14 + drain-swap seek rebind — rebind seek callback to
                // close over NEW pipeline. Original bind at SessionCreationDispatcher.kt
                // captures bytePipeline by closure; post-T14 that capture points at the
                // stopped producer.
                rebindIntegerSeek(currentSession, p.pipeline)
                return ack
            }
            is SessionPayload.DopPayload -> {
                val sw = getActiveSwappableDsdByteSource()
                if (sw == null) {
                    // Payload release is the caller's responsibility via outer finally.
                    Log.w(TAG, "ImmediateCutSwap: DopPayload but no active SwappableDsdByteSource — cold-start")
                    return null
                }
                if (!currentSession.admitsPayload(p)) {
                    // Fail CLOSED: a modulated session has no DSD
                    // stream info and a MSB-first assembler; a DoP payload cannot join it.
                    Log.w(TAG, "ImmediateCutSwap: DopPayload onto a modulated DSD session — cold-start")
                    return null
                }
                // DopPayload is a StreamPayload — no producer pipeline to stop.
                // The DsdByteSource from buildResult carries the new stream (seekable factory).
                // Tear down any pipeline left by a prior drain-swap-established DSD session
                // and refresh stream info so next tap's silence source derives the right shape.
                getActiveDsdPipeline()?.stopAndJoin()
                setActiveDsdPipeline(null)
                setActiveDsdStreamInfo(p.streamInfo)
                // Bit-order truth: pass the new track's bit-order truth to the session
                // overload so the pacing thread can rebind dopReverseBits + native silence
                // state in the T14 cut body. DopPayload is always native-packer DoP at
                // present; bit-reversal is per-call, resolved via this reverseBits argument.
                return currentSession.enqueueImmediateCut(
                    swappable = sw,
                    newSource = p.dsdByteSource,
                    newTargetFrames = newTargetFrames,
                    reverseBits = p.streamInfo.bitOrder == com.voxmachinaaudio.player.audio.dsd.DsdBitOrder.LSB_FIRST,
                )
            }
            is SessionPayload.NativePayload -> {
                val sw = getActiveSwappableDsdByteSource()
                if (sw == null) {
                    // Payload release is the caller's responsibility via outer finally.
                    Log.w(TAG, "ImmediateCutSwap: NativePayload but no active SwappableDsdByteSource — cold-start")
                    return null
                }
                if (!currentSession.admitsPayload(p)) {
                    // Fail CLOSED: see the DoP arm above.
                    Log.w(TAG, "ImmediateCutSwap: NativePayload onto a modulated DSD session — cold-start")
                    return null
                }
                // MUST precede stopAndJoin(), setActiveDsdPipeline(null), and
                // setActiveDsdStreamInfo(p.streamInfo). The sw == null null-swappable check
                // above is a no-side-effect guard and may sit ahead of this predicate without
                // violating the invariant — the load-bearing discipline is that no teardown or
                // truth-write fires before the bit-order decision, not literal ordinal position zero.
                // DsdNativePayloadAssembler captures reverseBits as an immutable constructor field;
                // it cannot absorb a mid-session bit-order flip. After setActiveDsdStreamInfo the
                // predicate would compare new==new (dead code); after stopAndJoin / setActiveDsdPipeline
                // it would operate on a partially-torn-down session.
                val currentBitOrder = getActiveDsdStreamInfo()?.bitOrder
                val newBitOrder = p.streamInfo.bitOrder
                if (currentBitOrder != null && currentBitOrder != newBitOrder) {
                    // Bit-order flip (DSF↔DFF): DsdNativePayloadAssembler cannot rebind mid-session.
                    // Fall through to cold-start, which rebuilds the session (and therefore the
                    // assembler) under the new bit-order truth.
                    // Payload release is the caller's responsibility via outer finally.
                    Log.w(TAG, "ImmediateCutSwap: DSF↔DFF bit-order flip on DSD Native path — cold-start")
                    return null
                }
                // Only after the gate clears may we execute the existing teardown + stream-info write.
                getActiveDsdPipeline()?.stopAndJoin()
                setActiveDsdPipeline(null)
                setActiveDsdStreamInfo(p.streamInfo)
                // Bit-order truth: reverseBits carried for call-site symmetry. The pacing
                // thread does not consume it on the DSD Native path (bit-order
                // flips are routed to cold-start above, so by the time enqueueImmediateCut is reached here
                // the bit-order is guaranteed equal to the active session's captured value).
                return currentSession.enqueueImmediateCut(
                    swappable = sw,
                    newSource = p.dsdByteSource,
                    newTargetFrames = newTargetFrames,
                    reverseBits = p.streamInfo.bitOrder == com.voxmachinaaudio.player.audio.dsd.DsdBitOrder.LSB_FIRST,
                )
            }
            is SessionPayload.ModulatedPayload -> {
                val sw = getActiveSwappableDsdByteSource()
                if (sw == null || !currentSession.admitsPayload(p)) {
                    // Fail CLOSED: a modulated payload joins only
                    // a modulated session. A file-DSD session holds DSD stream info and a
                    // bit-order-bound assembler this payload has no truth for. Payload release is the
                    // caller's responsibility via outer finally.
                    Log.w(TAG, "ImmediateCutSwap: ModulatedPayload but the active session is not a modulated DSD session — cold-start")
                    return null
                }
                // The modulation loop runs on its own producer thread behind a ring, never on the
                // pacing thread, and is brought to its first fill BEFORE anything is torn down: a
                // stalled fill falls to cold-start with the old source still intact.
                val newPipeline = com.voxmachinaaudio.player.audio.dsd.BufferedDsdByteSourcePipeline.wrap(
                    upstream = p.reader,
                    channelCount = p.reader.channelCount,
                    dsdRateHz = p.reader.dsdRateHz,
                    dsdRate = p.dsdRate,
                )
                val cutFillSeconds = PrewarmController.prewarmReadyLatchSecondsFor(incomingUriString)
                if (!newPipeline.startAndAwaitFill(cutFillSeconds, TimeUnit.SECONDS)) {
                    Log.w(TAG, "ImmediateCutSwap: modulated pipeline did not fill within ${cutFillSeconds}s — cold-start")
                    newPipeline.stopAndJoin()
                    return null
                }
                getActiveDsdPipeline()?.stopAndJoin()
                setActiveDsdPipeline(newPipeline)
                // No setActiveDsdStreamInfo: a modulated session has no DSD file stream info, and
                // none is fabricated. The wire is MSB-first native DSD, so reverseBits is false.
                return currentSession.enqueueImmediateCut(
                    swappable = sw,
                    newSource = newPipeline.source,
                    newTargetFrames = newTargetFrames,
                    reverseBits = false,
                )
            }
        }
    }

    /** The skip copy for a Wide channel-layout refusal at a probe door: the classifier's own humanized line. */
    private fun wideRefusalCopy(
        reason: com.voxmachinaaudio.player.engine.regime.TrackRejectionReason,
        sourceChannelCount: Int?,
        request: OneFilePlaybackRequest,
    ): String = SessionCreationDispatcher.humanizeRejection(
        reason,
        SourceMetadataFactory.forFfmpeg(
            codecName = "Unknown",
            codecClass = com.voxmachinaaudio.player.common.CodecClass.UNKNOWN,
            sampleRateHz = 0,
            channelCount = sourceChannelCount ?: 0,
            bitDepth = null,
            durationMs = null,
            bitrateKbps = null,
            // Placeholder for a refusal line: nothing was decoded, nothing is witnessed.
            sampleEncoding = null,
        ),
        request.displayName,
        request.artist,
    )

    /**
     * The exception a build lane throws for a probe the admission rejected: the typed resampler refusal (E23) when
     * that is the ground, else - under Wide, for a channel layout with no stereo mixdown - the classifier's typed
     * refusal copy, else the bare "Source rejected". The lane's catch hands the track to cold start, whose own
     * probe door is the one listener-facing readout of the same fact.
     */
    private fun rejectedProbeException(probe: ProbeOutcome.Rejected, request: OneFilePlaybackRequest): Exception =
        probe.resamplerRefusal
            ?: wideChannelRefusalReason(getActiveFidelityPolicy(), probe.reasons, probe.sourceChannelCount)?.let {
                Exception(wideRefusalCopy(it, probe.sourceChannelCount, request))
            }
            ?: Exception("Source rejected")

    /**
     * The policy the live session was classified under, the key of the Wide stereo conform for a swap target:
     * the current regime selection's own policy, else the live policy. The conform follows the SESSION's shape
     * (its swappable was built for it), not a setting flipped since.
     */
    private fun swapConformPolicy(): FidelityPolicy =
        (getCurrentRegimeSelection() as? RegimeSelection.Selected)?.policy ?: getActiveFidelityPolicy()

    /**
     * The policy a COLD start's Wide conform is keyed to, the SAME key the dispatcher's cold build
     * reads (`ctx.assemblyPolicy`, the classified-under policy captured once in the preamble): the policy the per-track classify stamped on the published selection when
     * it set an override spec, else the live policy (a scan-probe spec carries none). The probe door's fold admission and the
     * build's conform normally agree. They can differ only across a policy flip: the cold probe runs BEFORE the per-track
     * classify, so it may read the live policy while the build reads the classified one. The outcome is a typed classify
     * rejection, never a throw.
     */
    private fun coldConformPolicy(): FidelityPolicy =
        if (getSessionOverrideSpec() != null) swapConformPolicy() else getActiveFidelityPolicy()

    /**
     * The Wide wire channel count a swap target is conformed to: the live regime
     * selection's classified [StreamSpec][com.voxmachinaaudio.player.audio.StreamSpec.channelCount], the
     * same value the cold build conformed to, else [fallback] (the swappable's own, wire-shaped, channel count).
     * Both callers share that fallback: [conformedSwapTarget] (the audio) and [wideConformStagesOf] (the readout's
     * stages) pass the live swappable's channel count, so the readout never disagrees with what the audio did.
     */
    private fun swapWireChannels(fallback: Int): Int =
        (getCurrentRegimeSelection() as? RegimeSelection.Selected)?.streamSpec?.channelCount ?: fallback

    /**
     * The ONE entry for every float swap target (drain-swap PCM and DSD-to-PCM,
     * T14 immediate cut PCM and DSD-to-PCM): [rawSource] conformed per [swapConformPolicy]
     * ([TransformationFactory.conformSwapSource]) and admitted against [swappable]'s live shape
     * ([SwappablePcmSource.admitsSwapTarget]). Returns null - with a typed log line - when the target cannot be
     * conformed or its channel count still differs: the caller then takes its existing not-swappable path
     * (cold start / natural advance) and never installs a source of the wrong shape.
     */
    private fun conformedSwapTarget(swappable: SwappablePcmSource, rawSource: PcmFloatSource, lane: String): PcmFloatSource? {
        val conformed = try {
            TransformationFactory.conformSwapSource(rawSource, swapConformPolicy(), swapWireChannels(swappable.channelCount))
        } catch (e: IllegalArgumentException) {
            Log.w(TAG, "$lane: SWAP_SHAPE_REFUSED - ${rawSource.channelCount}ch target cannot be conformed (${e.message})")
            return null
        }
        if (!swappable.admitsSwapTarget(conformed)) {
            Log.w(TAG, "$lane: SWAP_SHAPE_REFUSED - target is ${conformed.channelCount}ch, live source is " +
                "${swappable.channelCount}ch; not swappable")
            return null
        }
        return conformed
    }

    /**
     * The Wide stereo-conform stages a float payload's source went through, for the readout republished with its
     * source: [TransformationFactory.wideConformStages] of the payload's own channel count and the session's wire under a conforming
     * policy, null for every other payload or policy (the readout is then left as the session built it).
     */
    private fun wideConformStagesOf(payload: SessionPayload): List<TransformationRequirement>? {
        if (!wideStereoConformApplies(swapConformPolicy())) return null
        val channels = when (payload) {
            is SessionPayload.FloatPayload -> payload.format.channelCount
            is SessionPayload.DsdPcmFloatPayload -> payload.format.channelCount
            // The join form conforms through the live track's chain (same channel count by the join key): its stages are its channels'.
            is SessionPayload.DsdJoinPayload -> payload.format.channelCount
            is SessionPayload.IntegerPayload, is SessionPayload.DopPayload,
            is SessionPayload.NativePayload, is SessionPayload.ModulatedPayload -> return null
        }
        // The SAME fallback conformedSwapTarget conforms with: the live float swappable's own channel count.
        val fallbackWire = getActiveSwappableSource()?.channelCount ?: 2
        return TransformationFactory.wideConformStages(channels, swapWireChannels(fallbackWire))
    }

    /**
     * [frames] counted at a decimator output rate of [sourceRateHz], expressed in the session OUTPUT domain: the spec rate
     * (the active session's, else the current scan's; the source rate when both are null during a concurrent teardown).
     * They differ when the intermediate rate differs from the output rate; otherwise intermediate == output and
     * this is the identity. The one conversion the join form and the decimator payload share.
     */
    private fun inOutputDomain(frames: Long, sourceRateHz: Int): Long {
        val outputRateHz = ((getActiveSessionSpec() ?: getCurrentSpec())?.sampleRateHz ?: sourceRateHz).toLong()
        return if (sourceRateHz > 0 && sourceRateHz.toLong() != outputRateHz) frames * outputRateHz / sourceRateHz else frames
    }

    /** Whether a float swap payload is a decimated DSD (DSD_TO_PCM_DECIMATION in its chain); null for a non-float payload. */
    private fun floatSwapDsdDecimated(payload: SessionPayload): Boolean? = when (payload) {
        is SessionPayload.FloatPayload -> false
        is SessionPayload.DsdPcmFloatPayload -> true
        is SessionPayload.DsdJoinPayload -> true
        is SessionPayload.IntegerPayload, is SessionPayload.DopPayload,
        is SessionPayload.NativePayload, is SessionPayload.ModulatedPayload -> null
    }

    /** The T14 post-ack twin of the §TR6(b) publish: the cut-in float payload's source-shape stages into the structural chain. */
    private fun publishSwapSourceShape(payload: SessionPayload) {
        floatSwapDsdDecimated(payload)?.let {
            onSwapSourceShapePublished?.invoke(wideConformStagesOf(payload), it, floatSwapDsdIntermediateRateHz(payload))
        }
    }

    /** A decimated-DSD float payload's decoder output rate (the intermediate-rate candidate); null for every other payload. */
    private fun floatSwapDsdIntermediateRateHz(payload: SessionPayload): Int? = when (payload) {
        is SessionPayload.DsdPcmFloatPayload -> payload.format.sampleRateHz
        is SessionPayload.DsdJoinPayload -> payload.format.sampleRateHz
        is SessionPayload.FloatPayload, is SessionPayload.IntegerPayload, is SessionPayload.DopPayload,
        is SessionPayload.NativePayload, is SessionPayload.ModulatedPayload -> null
    }

    /** True when the DSD-to-PCM payload's DSDIFF channel order was resolved (witnessed) from the file. */
    private fun wideOrderWitnessedOf(payload: SessionPayload): Boolean = when (payload) {
        is SessionPayload.DsdPcmFloatPayload -> payload.dsdiffChannelOrderWitnessed
        is SessionPayload.DsdJoinPayload -> payload.dsdiffChannelOrderWitnessed
        is SessionPayload.FloatPayload, is SessionPayload.IntegerPayload, is SessionPayload.DopPayload,
        is SessionPayload.NativePayload, is SessionPayload.ModulatedPayload -> false
    }

    /**
     * queue.T14: Fall through to cold-start for the immediate-cut path.
     *
     * Issues [QueueCommand.StopSession] + [QueueCommand.StartTrack]. Brief transport
     * reset; the session teardown + rebuild is audibly indistinguishable from the
     * baseline cold-start path.
     *
     * Per queue.T13 (amended), no Kotlin silence source is
     * installed at tap. The pacing loop reads from the old source directly during
     * the async build window; reservoir drain + native `g_silence_pattern` fill
     * handle any transient starvation. Cold-start teardown via [cleanupSessionState]
     * (which also disarms the `t14InFlightGeneration` flag via normal swappable
     * teardown) cleanly ends the current session before the new [StartTrack] runs.
     *
     * For the stale-generation (3b) path, this method must NOT be called —
     * the stale coroutine's `invokeOnCompletion` will run `disarmT14(capturedGeneration)`
     * (ownership-checked, no-op if a successor has taken ownership), and the
     * current-authority successor (if any) owns the next transport state.
     *
     * Note: generation is passed but not used for StartTrack — the current generation
     * from the coordinator is authoritative at cold-start dispatch time.
     */
    private fun fallThroughToColdStart(
        fromTrack: OneFilePlaybackRequest?,
        toTrack: OneFilePlaybackRequest,
        @Suppress("UNUSED_PARAMETER") generation: Long,
    ) {
        // Queue was already advanced by the coordinator (handleSkipNext called advance(),
        // handleSkipPrevious called retreat(), handleJumpTo called jumpTo(rawIndex)).
        // Use advanceTo for identity-safe final check.
        val currentGen = synchronized(queueLock) {
            queueManager.advanceTo(toTrack)
            queueCoordinator.currentGeneration.get()
        }
        // Suppress handleSessionTerminated's interim PublishSnapshot while
        // this cold-start fall-through orchestrates the transition. The trailing
        // PublishSnapshot below owns the post-transition publication, mirroring
        // commitImmediateCut's `[...StartTrack, PublishSnapshot]` discipline.
        queueCoordinator.setColdStartFallThroughPending(true)
        val commands = mutableListOf<QueueCommand>()
        commands.add(QueueCommand.StopSession)
        commands.add(QueueCommand.EmitTransitionEvent(TrackTransitionEvent(
            fromTrack = fromTrack,
            toTrack = toTrack,
            transitionType = TransitionPolicy.PREWARMED_HARD_CUT,
            feasibility = TransitionFeasibility.UNKNOWN,
            commitPath = TransitionCommitPath.COLD_START,
            generation = currentGen,
            timestampMs = System.currentTimeMillis(),
        )))
        commands.add(QueueCommand.StartTrack(toTrack, null, currentGen))
        // Final snapshot after StartTrack so the diagnostic surface
        // has a coherent post-transition payload (queue advanced, new session queued).
        commands.add(QueueCommand.PublishSnapshot(queueCoordinator.snapshot()))
        var midLoopThrow: Throwable? = null
        try {
            for (cmd in commands) { executeQueueCommand(cmd) }
        } catch (t: Throwable) {
            // StopSession may have fired; interim snapshot would be suppressed by the pending
            // flag. We must publish a synthetic terminal snapshot before clearing the flag,
            // otherwise the diagnostic surface latches into the suppressed stale state.
            midLoopThrow = t
            VoxLog.e(TAG, "fallThroughToColdStart: mid-loop throw — publishing terminal snapshot", t)
            try { executeQueueCommand(QueueCommand.PublishSnapshot(queueCoordinator.snapshot())) } catch (_: Throwable) { /* best-effort */ }
        } finally {
            queueCoordinator.setColdStartFallThroughPending(false)
        }
        midLoopThrow?.let { throw it }
    }

    /**
     * queue.T14: Cold-start fallback for failures in the async build/commit phase.
     * Called from [executeQueueImmediateCutSwap]'s IO coroutine on exception or 3c path.
     * Dispatches on the IO coroutine context (already on Dispatchers.IO).
     *
     * **Stale-generation guard (DSD rapid-skip E11 race).**
     * DSD Phase A completes so quickly that `activeBuildJob.cancel()` from a newer skip
     * often arrives AFTER the older coroutine has crossed into `withContext(NonCancellable)`.
     * Multiple stale Phase B contenders then race. If any stale contender routes into this
     * function (via Phase A exception, Wedged ack, or post-commit-lock FAIL_COLD_START),
     * its cold-start dispatch issues `StopSession + StartTrack` — racing with whatever the
     * current-generation coroutine is doing, and producing E11 "session already running"
     * when `StartRequested` fires against a session still in RUNNING/STARTING/STOPPING.
     *
     * The guard: a stale-generation caller does NOTHING — no rearmPrewarm, no
     * clearImmediateCutPending, no cold-start dispatch. The current-generation coroutine
     * (or its successor) is authoritative and will handle its own state transitions.
     * Stale coroutines are structurally irrelevant; dispatching from them is always wrong.
     */
    private fun issueImmediateCutColdStart(
        fromTrack: OneFilePlaybackRequest?,
        toTrack: OneFilePlaybackRequest,
        generation: Long,
    ) {
        val currentGen = queueCoordinator.currentGeneration.get()
        if (generation < currentGen) {
            Log.d(TAG,
                "issueImmediateCutColdStart: stale cold-start suppressed (gen=$generation, current=$currentGen) — " +
                    "current-generation coroutine is authoritative",
            )
            return
        }
        // Rearm prewarm suppression before cold-start so the new session's
        // natural-advance prewarm can arm correctly.
        queueCoordinator.rearmPrewarm()
        // queue.T14: clear the pending flag so natural termination auto-advance
        // is re-enabled for the cold-start session that is about to be issued.
        queueCoordinator.clearImmediateCutPending(generation)
        fallThroughToColdStart(fromTrack, toTrack, generation)
    }

    /**
     * Gapless-boundary shape of the decoder-label reconciliation. The two gapless transition publish sites (T14
     * ImmediateCutSwap and drain-swap's [applyBoundaryTransition]) publish
     * [PrewarmController.PipelineBuildResult.sourceMetadata] — the FLOAT PROBE's
     * [SourceMetadata], carrying the float probe's `decoderPath` — even when the
     * actual integer-bypass bytes were produced by a DIFFERENT decoder (the HTTP
     * libFLAC-first/ffmpeg-fallback arm can diverge from the float probe's
     * connection). Left uncorrected, the Pipeline Card renders the float
     * probe's decoder label while a different decoder feeds the DAC — charter.§I.1 breach. Mirrors the cold-build path's existing
     * `SessionCreationDispatcher.selectPrewarmIntegerMeta` cure — same
     * invariant, applied at the two sites that publish [SourceMetadata] BEFORE
     * `SessionCreationDispatcher` ever sees it.
     *
     * @param meta The [SourceMetadata] about to be published (float probe truth,
     *   or already-correct for every path that never diverges).
     * @param actualDecoderPath The decoder that ACTUALLY produced the bytes on
     *   THIS boundary, when known — `null` for float payloads, local-file integer
     *   payloads, and DSD payloads (every such caller passes `null` and
     *   this function is then a strict, allocation-free no-op).
     * @return [meta] unchanged when [actualDecoderPath] is `null` or already
     *   equals `meta.decoderPath` (the overwhelming majority of calls);
     *   otherwise a rebuilt [SourceMetadata] whose `decoderPath` AND codec string
     *   reflect [actualDecoderPath], with every numeric/witness field
     *   (rate/channels/bitDepth/duration/replayGain/streamTags/sourceIdentifier)
     *   preserved from [meta].
     */
    private fun reconcileIntegerDecoderLabel(
        meta: SourceMetadata,
        actualDecoderPath: DecoderPath?,
    ): SourceMetadata {
        if (actualDecoderPath == null || meta.decoderPath == actualDecoderPath) return meta
        // A divergent label without a known source bit depth cannot be safely rebuilt (forFlac/forFfmpeg's lossless branches require one) — this should not occur for a FLAC-eligible integer-bypass meta, so a defensive no-op here leaves the meta unchanged (never a NEW fabrication) and is itself observable via the mismatched decoderPath surviving downstream, not a silently-corrected fabrication.
        val bitDepth = meta.bitDepth ?: return meta
        val relabeled = when (actualDecoderPath) {
            DecoderPath.SOFTWARE_FLAC -> SourceMetadataFactory.forFlac(
                sampleRateHz = meta.sampleRateHz,
                channelCount = meta.channelCount,
                bitDepth = bitDepth,
                durationMs = meta.durationMs,
                replayGain = meta.replayGain,
            )
            DecoderPath.SOFTWARE_FFMPEG -> SourceMetadataFactory.forFfmpeg(
                codecName = meta.codec,
                codecClass = meta.codecClass,
                sampleRateHz = meta.sampleRateHz,
                channelCount = meta.channelCount,
                bitDepth = bitDepth,
                durationMs = meta.durationMs,
                bitrateKbps = meta.bitrateKbps,
                replayGain = meta.replayGain,
                sampleEncoding = meta.sampleEncoding,
            )
            // DSD never diverges from this axis — reconciliation is
            // scoped to the HTTP FLAC-vs-ffmpeg integer-bypass divergence only.
            DecoderPath.DSD_DSF_PARSER, DecoderPath.DSD_DFF_PARSER -> return meta
        }
        return relabeled.copy(
            streamTags = meta.streamTags,
            sourceIdentifier = meta.sourceIdentifier,
        )
    }

    /**
     * Execute [QueueCommand.SwapSource] — deferred drain-swap in running session.
     *
     * §TR6: Deferred drain-swap. §PS1–PS7 govern pending-swap accounting.
     * The current source drains to exhaustion before the new source auto-commits.
     * Routes to float-domain (SwappablePcmSource) or integer-domain (SwappableByteSource).
     */
    private fun executeQueueSwapSource(command: QueueCommand.SwapSource) {
        val currentGen = queueCoordinator.currentGeneration.get()
        if (command.generation != currentGen) {
            Log.w(TAG, "Queue SwapSource stale: command gen=${command.generation}, current=$currentGen")
            command.payload.release()
            // Generation-aware consume: only reset the controller if this stale command
            // was the controller's active prewarm. A newer generation may have built a
            // fresh Ready prewarm that must survive.
            if (command.generation == prewarmController?.activeGeneration) {
                prewarmController?.consume()
            }
            return
        }

        val session = getActiveSession() as? com.voxmachinaaudio.player.engine.session.PacedStreamingSession
        if (session == null) {
            Log.e(TAG, "Queue SwapSource: no active PacedStreamingSession — releasing payload")
            command.payload.release()
            // Same generation-aware consume for no-session exit.
            if (command.generation == prewarmController?.activeGeneration) {
                prewarmController?.consume()
            }
            return
        }

        // Swap-PREPARE-time prefetch trigger
        // (onDrainSwapSourceAdvanced's own KDoc: "split prefetch from apply").
        // Fired only once this swap is confirmed live (past the stale-generation
        // and no-session guards above) — a discarded/stale command never
        // warms the cache for a swap that will not commit. Still well ahead of
        // the eventual (later, asynchronous) commit callback.
        val attemptEpoch = cancellationEpoch.get()
        // One stale fence for every swap-build site, in stageLegacyDsdPcm below and in the stage functions that take it as a parameter: a cancelled attempt reads as no generation.
        val generationFn: () -> Long = { if (attemptEpoch == cancellationEpoch.get()) queueCoordinator.currentGeneration.get() else Long.MIN_VALUE }
        onDrainSwapSourcePrepared?.invoke(command.request.id) { attemptEpoch == cancellationEpoch.get() }
        onTemperedSwapPrepared?.invoke(command.request.id) { attemptEpoch == cancellationEpoch.get() }

        // §PS5: Duration truth — derive from payload type
        val trackBDurationFrames: Long = when (val payload = command.payload) {
            is SessionPayload.FloatPayload -> {
                val upstream = payload.pipeline.upstream
                val sourceFrames: Long = when (upstream) {
                    is com.voxmachinaaudio.player.audio.decode.FlacPcmSource -> upstream.totalSamples
                    // A decoder that states no length yields to the prewarm-carried target
                    // (orch.targetFrames(), the stored length in source frames; 0 when there is none).
                    is com.voxmachinaaudio.player.audio.decode.FfmpegPcmSource ->
                        upstream.totalFrames.takeIf { it > 0 } ?: command.targetFrames
                    else -> 0L
                }
                // Convert source-domain → output-domain frames
                // Both specs can be null during concurrent teardown.
                val outputRateHz = ((getActiveSessionSpec() ?: getCurrentSpec())?.sampleRateHz
                    ?: payload.pipeline.format.sampleRateHz).toLong()
                val sourceRateHz = payload.pipeline.format.sampleRateHz.toLong()
                if (sourceRateHz != outputRateHz && sourceRateHz > 0) {
                    sourceFrames * outputRateHz / sourceRateHz
                } else {
                    sourceFrames
                }
            }
            is SessionPayload.IntegerPayload -> {
                // Integer bypass: use prewarm-carried targetFrames (already in output domain)
                command.targetFrames
            }
            is SessionPayload.DopPayload -> {
                // DoP: DSD samples / 16 (each DoP frame = 16 DSD bits)
                payload.streamInfo.sampleCountPerChannel / 16
            }
            is SessionPayload.NativePayload -> {
                // Native: targetFrames already computed at prewarm time
                command.targetFrames
            }
            is SessionPayload.ModulatedPayload -> {
                // Modulated: packed transport frames, computed at prewarm time (multiply-first, from the
                // decoder's total source frames). The FloatPayload arm's `else -> 0L` decoder fallback
                // is NOT reached by this payload: its frames never depend on the decoder's concrete type.
                command.targetFrames
            }
            // The join form and the decimator payload share one expression: targetFrames settled at prewarm time (§PS5), at the decimator output rate, converted to the output domain (the two rates differ when the intermediate rate differs from the output rate; otherwise intermediate == output and this is a no-op). Both specs can be null during concurrent teardown (inOutputDomain falls back to the source rate).
            is SessionPayload.DsdJoinPayload -> inOutputDomain(payload.targetFrames, payload.format.sampleRateHz)
            is SessionPayload.DsdPcmFloatPayload -> inOutputDomain(payload.targetFrames, payload.format.sampleRateHz)
        }

        // Pipeline ownership transfers to the swappable source at prepare time.
        prewarmController?.consume()

        // Capture commit identity fields for Phase A callback.
        val pendingFromTrack = command.fromTrack
        val pendingFromEntryId = command.fromEntryId
        val pendingTrackName = command.request.displayName
        val pendingRequest = command.request
        val pendingGen = command.generation
        val pendingPayload = command.payload

        // Capture source metadata for Phase B deferral (PendingTransition) and RG re-seed.
        val pendingSourceMeta = command.sourceMetadata
        val pendingFileDurationMs = command.fileDurationMs
        // The decoder ACTUALLY built for this
        // swap (null for float/local/DSD). Carried to Phase B via
        // PendingTransition; applyBoundaryTransition reconciles pendingSourceMeta
        // against it before publish.
        val pendingDecoderPath = command.decoderPath
        val pendingWideOutputTarget = command.wideOutputTargetSnapshot

        // §SC4/§SC8: Detect drain phase before building callback.
        //
        // CRITICAL: captured to a val at dispatch time; MUST NOT be re-read live
        // inside the `onStaleGenDiscard` closure of stageLegacyDsdPcm below or of a stage function. The drain-wake signal's
        // meaning depends on whether the pacing thread was in drain-wait at the
        // moment the SwapSource was dispatched, NOT at the moment tryCommitPending
        // eventually fires. By callback time the pacing thread may have advanced
        // through drain-wait, so a live `if (session.emissionComplete)` re-read
        // would silently miss-gate the signal and either fail to wake a pacing
        // thread that is parked OR spuriously set `_drainSwapPending` on a pacing
        // thread that is already in Phase 1 emission (side effects at next Phase 2
        // entry). Same capture convention holds at the unconditional
        // post-prepareSwap drain-wake dispatch in stageSwapLocked (`if (inDrainPhase)`).
        val inDrainPhase = session.emissionComplete

        // Build the commit callback — §TR6(a) single-phase causal commit + §TR6(b) display
        // deferral registration. The callback is built here; its body is in buildDrainSwapCommit, where causal
        // state commits atomically on the pacing thread.
        // Display-surface state (seek bar, scrobble, snapshot/transition-event) is registered
        // as a PendingTransition and applied only when the boundary marker is wire-deployed
        // (native reservoir consumes the marked byte → handleBoundaryEvent → applyBoundaryTransition).
        val commitCallback = buildDrainSwapCommit(session, attemptEpoch, inDrainPhase, pendingFromTrack, pendingFromEntryId, pendingTrackName, pendingRequest, pendingGen, pendingPayload, pendingSourceMeta, pendingFileDurationMs, pendingDecoderPath, pendingWideOutputTarget)

        // Every arm of the routing `when` below stages through this, in its stage function or in stageLegacyDsdPcm, so the target check,
        // `prepareSwap`, the drain-phase extension and its record are ONE queueLock hold (see [stageSwapLocked]). The
        // long waits (fill, ready latch) stay outside it. `false` means nothing was staged and the arm releases its payload.
        val stageLocked: (() -> Unit) -> Boolean = { prepare ->
            stageSwapLocked(command, session, attemptEpoch, inDrainPhase, trackBDurationFrames, prepare)
        }

        // The LEGACY DSD→PCM staging: a decimator pipeline of its own, swapped in when the live ring ends. Two arms
        // reach it: the DsdPcmFloatPayload arm, and the DsdJoinPayload arm's fallback when its stage is refused at stage
        // time (a refused late stage builds the legacy handle; it is never
        // released to a cold start). Nothing follows the routing `when`, so a `return` here ends the swap as it did in the arm.
        fun stageLegacyDsdPcm(payload: SessionPayload.DsdPcmFloatPayload) {
            val swappable = getActiveSwappableSource()
            if (swappable != null) {
                val pendingDsdPcm = payload.pipeline
                // Conformed (Wide) and shape-checked before any side effect - see stageFloatSwap.
                val swapTarget = conformedSwapTarget(swappable, pendingDsdPcm.source, "Queue SwapSource (DSD→PCM)")
                if (swapTarget == null) {
                    Log.w(TAG, "Queue SwapSource (DSD→PCM): shape refused - cold-start at end-of-track " +
                        "(gen=${command.generation}, awaiting natural advance to '${command.request.displayName}')")
                    payload.release()
                    return
                }
                // DSD→PCM remains in the float domain after its sovereign decimator.
                // Build the next ratio while track A still plays so the pacing-thread
                // commit can install it without an inline construction.
                getSessionResampler()?.stageForRate(pendingDsdPcm.source.sampleRateHz)
                if (!stageLocked { swappable.prepareSwap(
                    newSource = swapTarget,
                    newDurationFrames = trackBDurationFrames,
                    expectedGeneration = pendingGen,
                    generationFn = generationFn,
                    onSwapCommitted = { durationFrames ->
                        // The outgoing track has ended: a PCM track's decoder may have ended at a change of shape.
                        noticeDecodeEndOf(getActiveSessionPipeline()?.upstream)
                        // DSD→PCM lifecycle: install the decimator pipeline on commit. The
                        // installer (SessionLifecycleManager.installDsdPcmPipeline) stops the
                        // outgoing decimator, publishes the new one, and stops and nulls a
                        // stale float pointer (PCM→DSD), keeping exactly one pointer installed.
                        setActiveDsdPcmPipeline(pendingDsdPcm)
                        // §SC6: Update buffer reference so Phase 2 seek clears the new track's buffer.
                        (getActiveSession() as? com.voxmachinaaudio.player.engine.session.PacedStreamingSession)
                            ?.let { it.activeFloatPipelineBuffer = pendingDsdPcm.buffer }
                        // No seek rebind needed: onSeekRequested reads the installed pointers
                        // live (SeekRouting) and maps at the rate the reconfigure below rewrites.
                        // The DSD preamble deliberately classifies tracks with a shared
                        // PCM-fallback transport regime. That identity does not imply a
                        // shared decimator-output rate: reconfigure before the queue commit
                        // so the incoming frames use their own ratio from their first sample.
                        val newSourceRateHz = pendingDsdPcm.source.sampleRateHz
                        getSessionResampler()?.reconfigure(newSourceRateHz)
                        commitCallback(durationFrames)
                        // §TR6(a) step 2 trampoline: drain commitDrainSwap commands after
                        // commitCallback returns (pendingLock already released by §PS3).
                        drainPostCallbackCommands()
                        // The observer refreshes the fidelity readout and diagnostics for the
                        // installed DSD→PCM input rate after the causal swap completes. DSP
                        // is rate-invariant and is not rebuilt here.
                        scope.launch(Dispatchers.IO) {
                            onDrainSwapResamplerCommitted?.invoke(newSourceRateHz)
                        }
                    },
                    onStaleGenDiscard = if (inDrainPhase) {
                        { session.signalDrainSwapPending() }
                    } else null,
                ) }) {
                    payload.release()
                    return
                }
                declareLiveDsdNoSuccessor()  // a legacy swap over a live decimator pipeline: its HOLD (if any) ends in a flush
                Log.i(TAG, "Queue SwapSource (DSD→PCM): prepared drain-swap to '$pendingTrackName'")
            } else {
                Log.e(TAG, "Queue SwapSource: DSD→PCM payload but no activeSwappableSource")
                payload.release()
            }
        }

        // Route to the correct swappable domain based on payload type
        when (pendingPayload) {
            is SessionPayload.FloatPayload -> stageFloatSwap(command, session, pendingPayload, trackBDurationFrames, pendingGen, pendingTrackName, generationFn, inDrainPhase, commitCallback, stageLocked)

            is SessionPayload.IntegerPayload -> stageIntegerSwap(command, session, pendingPayload, trackBDurationFrames, pendingGen, pendingTrackName, generationFn, inDrainPhase, commitCallback, stageLocked)

            is SessionPayload.DsdJoinPayload -> stageDsdJoinSwap(command, session, pendingPayload, trackBDurationFrames, pendingGen, pendingTrackName, generationFn, commitCallback, stageLocked, ::stageLegacyDsdPcm)

            is SessionPayload.DsdPcmFloatPayload -> stageLegacyDsdPcm(pendingPayload)

            is SessionPayload.DopPayload -> stageDopSwap(command, session, pendingPayload, trackBDurationFrames, pendingGen, pendingTrackName, generationFn, inDrainPhase, commitCallback, stageLocked)

            is SessionPayload.NativePayload -> stageNativeSwap(command, session, pendingPayload, trackBDurationFrames, pendingGen, pendingTrackName, generationFn, inDrainPhase, commitCallback, stageLocked)

            is SessionPayload.ModulatedPayload -> stageModulatedSwap(command, session, pendingPayload, trackBDurationFrames, pendingGen, pendingTrackName, generationFn, inDrainPhase, commitCallback, stageLocked)
        }

        // §SC4: The stale-gen recheck and the drain-wake run INSIDE [stageSwapLocked], in the same queueLock hold as `prepareSwap`, so a
        // T14 skip that bumped the generation (or a cancel that bumped the epoch) during the arm's async work is seen
        // before anything is staged or extended. (Only SwappablePcmSource.prepareSwap can refuse a target, on channel
        // count; its arms pre-check admission through conformedSwapTarget before reaching the hold.)
    }

    /**
     * Builds the commit step of a drain-swap: the causal commit of the crossing and the placement of its
     * boundary. It is built on the command thread, before any payload family stages. It is not handed to a
     * swappable source: the commit lambda each family stages captures the lambda it returns and calls it, later, on the pacing thread, when the outgoing source has
     * drained. Every parameter is a value fixed at dispatch.
     */
    private fun buildDrainSwapCommit(
        session: com.voxmachinaaudio.player.engine.session.PacedStreamingSession,
        attemptEpoch: Int,
        inDrainPhase: Boolean,
        pendingFromTrack: OneFilePlaybackRequest?,
        pendingFromEntryId: Long?,
        pendingTrackName: String,
        pendingRequest: OneFilePlaybackRequest,
        pendingGen: Long,
        pendingPayload: SessionPayload,
        pendingSourceMeta: SourceMetadata?,
        pendingFileDurationMs: Long?,
        pendingDecoderPath: DecoderPath?,
        pendingWideOutputTarget: com.voxmachinaaudio.player.common.WideOutputTarget?,
    ): (Long) -> Unit {
        val commitCallback: (Long) -> Unit = commitCallback@{ durationFrames ->
            // Clear trampoline slot — any stale value from a prior swap must not survive.
            pendingPostCallbackCommands = null
            // The commit consumes the drain-phase extension record. An edit cannot read it meanwhile:
            // the swappable's commit-in-flight flag, set before this callback, defers every edit until it returns.
            stagedDrainExtension.set(null)

            // §SC8: Exactly one extension per swap.
            if (!inDrainPhase) {
                session.extendTargetFrames(durationFrames)
            }

            // §SC14: no re-arm here. commitDrainSwap clears the prewarm latch inside the hold that advances
            // the pointer, so no tick sees the latch cleared with the pointer on the outgoing track.

            // §TR6(a) step 1 — REACTIVE generation guard (§T15(c) re-verify pattern).
            // Two-guard design: the preventive guard in tryCommitPending() catches the
            // common case (generation bumped before pacing thread reaches tryCommitPending).
            // This reactive guard catches the narrow slow-stale window: §PS3 releases
            // pendingLock BEFORE invoking the callback, so a generation bump between the
            // preventive check passing and this callback firing lands here instead.
            // Both guards coexist by design — see §TR6(a). The swappable's current pointer
            // has already been promoted (irreversible), so we dispatch StopSession via
            // the trampoline rather than trying to undo the physical swap.
            if (pendingGen != queueCoordinator.currentGeneration.get() || attemptEpoch != cancellationEpoch.get()) {
                Log.i(TAG, "§TR6(a) reactive guard: slow-stale gen detected " +
                    "(pendingGen=$pendingGen, current=${queueCoordinator.currentGeneration.get()})" +
                    " — dispatching StopSession")
                pendingPostCallbackCommands = listOf(
                    QueueCommand.StopSession,
                    QueueCommand.PublishSnapshot(queueCoordinator.snapshot()),
                )
                return@commitCallback
            }

            // §TR6(a) step 2 — queue identity advance.
            // commitDrainSwap returns:
            //   - Success path: [EmitTransitionEvent, PublishSnapshot] — these are §TR6(b)
            //     display commands that must fire at the audible boundary, NOT here.
            //     Stored in PendingTransition.displayCommands; dispatched by applyBoundaryTransition.
            //   - Void path: [StopSession, PublishSnapshot] — session must terminate
            //     immediately. StopSession commands go to the post-lock trampoline.
            // Trampoline rationale: pendingLock is already released by §PS3 Capture-Clear-Invoke
            // before this callback fires (SwappablePcmSource / SwappableByteSource
            // tryCommitPending — lock released, then cb?.invoke()). The trampoline upholds
            // the documented contract against future re-entrancy if the callback context
            // ever changes, and cleanly separates command dispatch from the causal-state
            // sequence (§TR6(a) intent: indivisible causal sequence first). See [drainPostCallbackCommands].
            // Under queueLock — mirrors commitImmediateCut.
            // pendingLock is released by §PS3 Capture-Clear-Invoke before this callback
            // fires, so acquiring queueLock here cannot produce a pendingLock→queueLock
            // inversion; the ledger acts this hold adds are atomics and plain fields, taking no
            // further lock. The post-commit writes below (bumpIntegrityGenerationFn,
            // setActiveTrackUriString, prewarmSourceMetadata) are @Volatile and remain OUTSIDE the
            // lock (mirrors T14 precedent). The push + marker of placeBoundary take queueLock of
            // their own (onDrainSwapSourceAdvanced runs there, outside that lock).
            //
            // §SC23: ONE hold advances the pointer, takes the ledger and records the
            // commit-time audible-from flag, so the pointer never moves onto B without the pending count, and, for a
            // commit that names a fromTrack, without the flag (a commit in two holds would leave a micro-window between
            // its holds). The ledger (pendingTransitionCount) is what seekTo, the prewarm stay-latch reset guard and the
            // GainController's pending window read; it says "a transition is pending" from the commit on, though the
            // transition itself is pushed, staged and marked later, at the audible boundary (placeBoundary below). In
            // order, under the lock:
            //   1. the commit count moves (the tap reads it under this lock), on every path, the
            //      stale, void and success paths alike;
            //   2. the attemptEpoch stale fence, AHEAD of the pointer advance:
            //      a cancel that landed since the reactive guard above has
            //      already run its own command (skip, previous, jump, stop, a seek or rebuild restart), which owns the
            //      pointer, the prewarm latch, the commit path and the session. A stale commit therefore does not advance
            //      the pointer, clear the latch or set the commit path, and cannot void (no StopSession over the new
            //      command's session); it takes no ledger and no flag. The steps after the hold still run before the
            //      abort returns, exactly as the former second hold's abort did: the physical swap is irreversible;
            //   3. the generation check, directly after the epoch fence: a command that bumped the generation since
            //      this commit was dispatched (a navigation, a queue start) owns the pointer and the session, and the
            //      commit takes no queue act (no pointer advance, no ledger, no flag, no void, no StopSession). The
            //      steps after the hold run as on the epoch-stale path;
            //   4. commitDrainSwap advances the pointer (or voids: no ledger act);
            //   5. the pending count, the audible-from flag ([audibleFromAtCommit]: every drain-swap commit with a
            //      fromTrack, under every policy and payload; assigned on both outcomes so a later commit supersedes a
            //      stale value), the committed entry's id, and the epoch the placement checks.
            val audibleFrom = audibleFromAtCommit(pendingFromTrack, pendingFromEntryId)
            var heldEpoch: Int? = null
            var committedEntryId: Long? = null
            val commitCommands = synchronized(queueLock) {
                session.drainCommits.incrementAndGet()
                if (attemptEpoch != cancellationEpoch.get()) return@synchronized emptyList<QueueCommand>()
                if (pendingGen != queueCoordinator.currentGeneration.get()) return@synchronized emptyList<QueueCommand>()
                val commands = queueCoordinator.commitDrainSwap(
                    fromTrack = pendingFromTrack,
                    toTrack = pendingRequest,
                    generation = pendingGen,
                )
                if (commands.none { it is QueueCommand.StopSession }) {
                    pendingTransitionCount.incrementAndGet()
                    audibleFromUnpushed = audibleFrom
                    committedEntryId = queueManager.currentEntryId()
                    heldEpoch = cancellationEpoch.get()
                }
                commands
            }
            val voided = commitCommands.any { it is QueueCommand.StopSession }
            if (voided) {
                // Track vanished between SwapSource dispatch and pacing-thread commit.
                // Session must stop; no Phase B transition to register.
                Log.w(TAG, "commitCallback: void path — '${pendingTrackName}' not in queue (gen=$pendingGen)")
                pendingPostCallbackCommands = commitCommands
                return@commitCallback
            }
            // Success path (display commands held for Phase B dispatch), or the stale path (no commands, no ledger):
            // the causal steps below run on both, and the stale path returns after them.

            // §TR6(a) step 3 — Sealed Witness integrity generation bump.
            // §TR6(c): native primitive atomically sets the arm watermark to
            // cumulative_written (the drain position of the next appended byte; bytes
            // already in the reservoir lie below it and are the previous generation,
            // post-watermark writes belong to the new one),
            // resets CRC/counter state, increments the generation with release
            // ordering, and returns the new gen. The Kotlin assembler ledger is
            // reslaved in the same call via PacedStreamingSession.bumpIntegrityGenerationFn
            // — no separate read race. Float / DoP / null sessions: fn returns -1
            // (ineligible), no ledger to reslave (parallels T14 gate omission).
            // Must execute before any Track 2 assembleChunk can run.
            (getActiveSession() as? PacedStreamingSession)?.bumpIntegrityGenerationFn?.invoke()

            // §TR6(a) step 4 — active source identity advance.
            setActiveTrackUriString(pendingRequest.uriString)
            setActiveTrackServerId(pendingRequest.sourceServerId)
            // Mirror alongside
            // sourceServerId.
            setActiveTrackMimeType(pendingRequest.mimeType)
            setActiveTrackServerDeclaredTranscode(pendingRequest.serverDeclaredTranscode)

            // §TR6(a) step 5 — ReplayGain re-seed (+ LOUDNESS re-seed, additive — see
            // onDrainSwapSourceAdvanced's own KDoc) runs in
            // placeBoundary below, inside the normalization staging bracket, at the audible boundary.
            // Wrapped in try/catch(Throwable): RG tag lookup or scalar computation failure
            // must not tear down the commit. Audio continuity is the governing law (charter.§I.1).

            // §TR6(a) steps 6+7 — prewarm fields and session description (causal; at the commit).
            // Store the RECONCILED value (not
            // the raw float-probe pendingSourceMeta) so a future consumer of this
            // field cannot reintroduce the mislabel. PendingTransition below carries
            // the raw pendingSourceMeta + pendingDecoderPath instead — reconciliation
            // for the audible-boundary publish happens at applyBoundaryTransition,
            // the instant the label becomes user-visible (§TR6(b)).
            prewarmSourceMetadata = pendingSourceMeta?.let {
                reconcileIntegerDecoderLabel(it, pendingDecoderPath)
            }
            prewarmTargetFrames = durationFrames
            prewarmFileDurationMs = pendingFileDurationMs
            setSessionDescription("Queue: ${pendingTrackName}")

            // The commit hold's stale fence (step 2 of the hold): a cancel since the reactive guard moved no pointer and
            // took no ledger; the steps above have run, as they did when the fence sat in a second hold. The generation
            // check (step 3) is the second cause of a null heldEpoch, with the same outcome.
            val epoch = heldEpoch ?: return@commitCallback
            val toEntryId = committedEntryId
            // The audible-from flag recorded in the hold stands for a Passage's commit too: [placeBoundary] below
            // validates the arm, and a failed validation releases A's held tail unmixed, which is still audible.

            // The three POSITION-bearing acts — the PendingTransition's
            // newTrackOffsetFrames, the normalization staging, and session.setBoundaryMarker(epoch) — all take the
            // written cursor, and run together HERE, as one unit, at the instant the outgoing track's last output
            // (the rest of the committing read, then the resampler's drained look-ahead) has been written. The
            // cursor then IS the incoming track's first byte: offset, marker and factor land on it byte-exactly.
            // Run at the commit instead, they sat inside the old resampler's upstream read — before the remainder of
            // that read and before the tail existed — and the incoming gain and the boundary event led the audible
            // edge by the tail (62-145 ms and more).
            //
            // The normalization staging is BRACKETED around the shared seed callback
            // (stageNormalizationAround → GainController.stageBoundaryAround: arm → seed → close in a finally,
            // one lock hold) — so the seed's DIGITAL write is staged natively on the reservoir's current write
            // cursor (the cursor session.setBoundaryMarker(epoch) records below) instead of landing live on the
            // outgoing track's reservoir tail; exactly one staged entry per placement even when the seed writes
            // nothing or throws; the incoming track's display state captured for §TR6(b). The T14 path
            // runs the same callback outside the bracket: after a flush its write lands live, and in a skip-fade cut it runs after the withdrawal and routes UPDATE_PENDING (see its own site). The seed is deferred with the
            // staging, so until then the live factor stays the outgoing track's, which is still what plays.
            //
            // A cancellation between the commit and the boundary (cancelSpeculation bumped the epoch and zeroed
            // the ledger) voids the placement: no push, no marker, no seed. Every cancel path (seek with a counted
            // transition, skip, jump, stop) ends in a session restart, a T14 whose own seed follows, or a close.
            //
            // The body below is the placement itself, taking the host to arm (null: the plain placement alone). It is the unit the host defers (RELEASE) or runs (a valid arm).
            // B's tempered resolution, published by [publishTemperedJoin] as the first
            // act of placeBoundary (below), before its HOLD/RELEASE branch, so every route publishes at the join
            // (normalisation's staging alone stays in the deferred body); the body carries it on the transition it pushes.
            // The same act resets the tempered stage from rest on it, so B's first chunk,
            // which this read returns after the action ran, is processed under B's own resolution. It touches
            // only the tempered publication and stage, never the ledger, so the wrapper's validate-first rule holds for
            // everything it guards. Pacing thread only.
            var temperedAtJoin: com.voxmachinaaudio.player.data.loudness.TemperedResolution? = null
            val publishTemperedJoin: () -> Unit = {
                temperedAtJoin = runCatching { onTemperedJoin?.invoke(pendingRequest.id) }
                    .onFailure { Log.w(TAG, "placeBoundary: onTemperedJoin threw — continuing the placement", it) }
                    .getOrNull()
                session.resetTemperedStage(temperedAtJoin, fromRest = true, trackFrame = 0L)
            }
            val placeBody: (PassageHost?) -> Unit = placeBody@{ armHost ->
                if (synchronized(queueLock) { cancellationEpoch.get() != epoch }) {
                    Log.i(TAG, "§TR6(a) boundary placement voided: speculation cancelled (epoch=$epoch)")
                    return@placeBody
                }
                var pushed = false
                try {
                    // A's level, read BEFORE the bracket stages B's (the seed below overwrites the live state).
                    // With A's level, in the same controller lock hold, A's live leading state as a snapshot (null off HARDWARE):
                    // the level the DAC is held at until this crossfade's edge, and the one it moves to when an earlier edge still pending pops.
                    var levelA = 1.0f
                    var outgoingSnapshot: com.voxmachinaaudio.player.engine.gain.DisplayedNormalization? = null
                    if (armHost != null) underPassageNormLock {
                        levelA = getPassageLevelLinear()
                        outgoingSnapshot = getLeadingHardwareSnapshot()
                    }
                    val seedUnderBracket: () -> Unit = {
                        try {
                            onDrainSwapSourceAdvanced?.invoke(pendingSourceMeta, pendingRequest.id, temperedAtJoin)
                        } catch (t: Throwable) {
                            Log.w(TAG, "commitCallback: onDrainSwapSourceAdvanced threw — continuing commit", t)
                        }
                    }
                    val bracket = stageNormalizationAround
                    val capturedDisplayedNormalization = if (bracket != null) {
                        bracket(seedUnderBracket)
                    } else {
                        seedUnderBracket()
                        null
                    }

                    // The commit-time read (see the getReplayGainDbForHvc wiring in PlaybackEngine).
                    val capturedHardwareRgDb = getReplayGainDbForHvc()
                    // Passage: B's level, read AFTER the bracket (the incoming factor exists only after it).
                    val levelB = if (armHost != null) getPassageLevelLinear() else 1.0f

                    // §SC23: Push pending transition BEFORE setting marker (§SC22 ordering).
                    // Phase B (applyBoundaryTransition) applies display-side state only;
                    // displayCommands carries the §TR6(b) EmitTransitionEvent + PublishSnapshot
                    // to be dispatched at the audible boundary (§D2/§D3 ordering preserved).
                    val boundaryTransition = PendingTransition(
                        generation = pendingGen,
                        // A body the seek gate runs (Passage RELEASE racing a seek) records the unchanged current track
                        // offset: the seek's target is that offset plus p, so the position then reads p; every other
                        // run records the written cursor, as before.
                        newTrackOffsetFrames = if (session.deferredRunsAtSeek) getTrackOffsetFrames() else session.framesEmitted,
                        newDurationFrames = durationFrames,
                        trackName = pendingTrackName,
                        request = pendingRequest,
                        sourceMetadata = pendingSourceMeta,
                        fileDurationMs = pendingFileDurationMs,
                        fromTrack = pendingFromTrack,
                        epoch = epoch,
                        displayCommands = if (armHost != null && armHost.heldFrames > 0) reportedAsCrossfade(commitCommands) else commitCommands,
                        decoderPath = pendingDecoderPath,
                        wideOutputTargetSnapshot = pendingWideOutputTarget,
                        modulatedSpec = (pendingPayload as? SessionPayload.ModulatedPayload)?.spec,
                        displayedNormalization = capturedDisplayedNormalization,
                        displayedTempered = temperedAtJoin,
                        wideChannelTransforms = wideConformStagesOf(pendingPayload),
                        wideOrderWitnessed = wideOrderWitnessedOf(pendingPayload),
                        swapDsdDecimated = floatSwapDsdDecimated(pendingPayload),
                        swapDsdIntermediateRateHz = floatSwapDsdIntermediateRateHz(pendingPayload),
                        audibleFromCommit = audibleFrom != null,
                        fromEntryId = pendingFromEntryId,
                        toEntryId = toEntryId,
                        passageStretch = armHost?.plannedStretch,
                    )
                    synchronized(queueLock) {
                    // Cancellation and this placement share one epoch/ledger transaction. Seeding above never holds queueLock.
                    if (cancellationEpoch.get() != epoch) return@placeBody
                    pendingTransitions.addLast(boundaryTransition)
                    // The commit-time flag now lives on the transition.
                    audibleFromUnpushed = null
                    pushed = true

                    // §SC22: Marker set after push, before first Track B byte. The
                    // normalization factor was staged above on this same write cursor (no append has run on
                    // this thread since) — the two thresholds are equal, so the factor lands at the marker's
                    // own byte, and framesEmitted (read above) is that same cursor in frames.
                    try {
                        session.setBoundaryMarker(epoch)
                    } catch (error: Throwable) {
                        rollbackMarkedBoundary(boundaryTransition, epoch)
                        throw error
                    }
                    }
                    // Passage: the placement landed (pushed and marked at the cut). Arm MIX, latching the heard law once, and move the
                    // target by the held frames h: they were never written as A's own, so the session ends h before A's declared
                    // end plus B (CII-8). Only after the push and the marker succeeded; a throw above arms nothing.
                    if (armHost != null) {
                        val span = armHost.armMix(levelA, levelB)
                        if (span > 0) {
                            // The outgoing track's held frames are never written as its own: h, which a stretch makes unequal to the span.
                            session.extendTargetFrames(-armHost.mixSourceFrames.toLong())
                            val cutFrames = session.framesEmitted
                            session.markPassageMix(cutFrames, span)
                            // The crossfade's one normalization change, at its edge. Pacing thread, with the
                            // written cursor still at the cut: no mix byte has been written. Levels that differ mean the sink carries
                            // normalization (DISABLED and a gated-off DIGITAL read 1 on both sides).
                            val law = armHost.law
                            if (law.gA != law.gB) {
                                var edgeFrames = cutFrames
                                if (law.gA > law.gB) {
                                    // Into a quieter track the change belongs at the crossfade's end. Under DIGITAL the staged entry moves
                                    // there, and the law follows the move's return (R: held and gliding; -1: today's law, the change at the cut).
                                    // Under HARDWARE the edge is the crossfade's end too: the DAC is held at U (A's level) until it, so
                                    // the mix holds the wire at U as well (a snapshot is present exactly under HARDWARE).
                                    if (!getPassageNormalizationOnWire()) {
                                        edgeFrames = cutFrames + span
                                        if (outgoingSnapshot != null) armHost.holdWireThroughFade()
                                    } else if (session.moveNewestPendingNormalization(span.toLong()) == span.toLong()) {
                                        armHost.holdWireThroughFade()
                                        edgeFrames = cutFrames + span
                                    }
                                }
                                session.appendPassageEdge(edgeFrames, outgoingSnapshot, moved = edgeFrames > cutFrames)
                            }
                        }
                    }
                    // The audible ledger already owns this source: never open a gap on transfer.
                } finally {
                    // A throw before the push leaves the ledger count raised at the commit with nothing pushed:
                    // take it back (unless a cancel already zeroed it). Either way the controller's arm drops here;
                    // its window is now exactly the bridge's count.
                    if (!pushed) rollbackUnpushedBoundary(epoch, toEntryId)
                    onNormalizationBoundaryPushed?.invoke()
                }
            }
            // The boundary's entry point. With no host in HOLD it IS the plain placement.
            // Its first act is the tempered publication (publishTemperedJoin above), which touches neither
            // the ledger nor normalisation. A HOLD then validates - after the epoch check, before any ledger side effect
            // and before the body's try/finally rollback, so the ledger count raised at the commit stays owed - and then either arms MIX (the body runs
            // as without a host, then arms) or hands the whole body to the host's RELEASE: A's held frames are served unmixed,
            // then the body runs at the top of the next read, when the write cursor is exact. A seek gate runs a waiting
            // body just after its flush (it records the unchanged track offset, see newTrackOffsetFrames); a T14 or a
            // stop drops it. The body's own epoch check voids it after a cancel.
            val placeBoundary: () -> Unit = placeBoundary@{
                publishTemperedJoin()
                val host = session.passageHost
                if (host == null || host.state != PassageState.HOLD) {
                    placeBody(null)
                    return@placeBoundary
                }
                // Lock order: the epoch check and the queue peek share ONE queueLock hold, taken as a leaf. The
                // swappable's pendingLock was released before this callback (§PS3). The controller's normLock is taken
                // later, in placeBody, at the levelA / levelB reads (the level function, `normalizationLevelLinear`) and inside the
                // bracket; queueLock is held at none of them (the push block says the same). In short:
                // queueLock is acquired with no other lock held.
                var committedEntryId: Long? = null
                if (synchronized(queueLock) { committedEntryId = queueManager.currentEntryId(); cancellationEpoch.get() != epoch }) {
                    Log.i(TAG, "§TR6(a) boundary placement voided: speculation cancelled (epoch=$epoch)")
                    return@placeBoundary
                }
                // A stretch plan the hold no longer matches is dropped here: the facts below are then the unmatched crossfade's.
                host.dropStalePlan()
                val held = host.heldFrames
                // "A slider change applies from the next engagement; a held tail keeps its length" (arch.DSP.1(b)): the
                // arm re-checks only the NON-slider facts, live against what engagement latched (the armed entry id and
                // output rate). The published config is never read, so L = 0 mid-HOLD cannot forfeit the fade, while
                // a policy, domain or transport change still does.
                val valid = PassageHost.armValid(
                    policyClassifiedUnder = session.policyClassifiedUnder,
                    floatPayloadDomain = session.isFloatPayloadDomain,
                    reservoirTransportLive = session.isReservoirTransportLive,
                    outputRateHz = session.outputRateHz,
                    committedEntryId = committedEntryId,
                    armedNextEntryId = host.armedNextEntryId,
                    declaredFramesB = durationFrames,
                    heldFrames = held,
                    sourceKindB = passageSourceKindOf(pendingSourceMeta),
                    sourceRateHzB = pendingSourceMeta?.sampleRateHz ?: 0,
                    spanFrames = host.spanForArm,
                )
                if (valid) {
                    placeBody(host)
                } else {
                    Log.i(TAG, "Passage: validation failed at the arm - A's held tail is released unmixed (epoch=$epoch entry=$committedEntryId)")
                    host.release { placeBody(null) }
                }
            }

            // The float-domain drain-swaps (FloatPayload and the DSD→PCM DsdPcmFloatPayload, one session resampler)
            // commit inside HotSwappableResamplerSource.readInterleaved, whose retired resampler may still owe output:
            // the placement waits for the position where that output ends. Every other payload has no such tail and
            // places at the commit, as before.
            // Exhaustive, no `else`: a new payload family must name whether its commit has a retired-resampler tail. The
            // join form commits inside the same HotSwappableResamplerSource.readInterleaved (the continuation
            // commits in the inner read), so its placement waits for the same position.
            val outgoingGate = when (pendingPayload) {
                is SessionPayload.FloatPayload,
                is SessionPayload.DsdPcmFloatPayload,
                is SessionPayload.DsdJoinPayload -> getSessionResampler()
                is SessionPayload.IntegerPayload,
                is SessionPayload.DopPayload,
                is SessionPayload.NativePayload,
                is SessionPayload.ModulatedPayload -> null
            }
            if (outgoingGate != null) outgoingGate.atOutgoingEnd(placeBoundary) else placeBoundary()

            Log.i(TAG, "§TR6(a) causal commit: '${pendingTrackName}' " +
                "(gen=$pendingGen, epoch=$epoch) — display deferred to §TR6(b)")
        }
        return commitCallback
    }

    /**
     * Stages a drain-swap to a float pipeline. The target is conformed and shape-checked, the next
     * resampler kernel is built off the pacing thread, and the swap is staged on the active float
     * swappable through [stageLocked]. A refused shape, a refused stage or a missing swappable releases
     * the payload.
     *
     * A bare `return` in this function ends the swap attempt: nothing executable follows the routing `when` in
     * [executeQueueSwapSource]. `QueueEventBridgeSwapRoutingTest` pins that.
     */
    private fun stageFloatSwap(
        command: QueueCommand.SwapSource,
        session: com.voxmachinaaudio.player.engine.session.PacedStreamingSession,
        pendingPayload: SessionPayload.FloatPayload,
        trackBDurationFrames: Long,
        pendingGen: Long,
        pendingTrackName: String,
        generationFn: () -> Long,
        inDrainPhase: Boolean,
        commitCallback: (Long) -> Unit,
        stageLocked: (() -> Unit) -> Boolean,
    ) {
        val swappable = getActiveSwappableSource()
        if (swappable != null) {
            val pendingPipeline = pendingPayload.pipeline
            // The target is conformed (Wide) and shape-checked before any side
            // effect. A refusal is the DoP arm's rail: release, cold-start at end-of-track on natural advance.
            val swapTarget = conformedSwapTarget(swappable, pendingPipeline.source, "Queue SwapSource (float)")
            if (swapTarget == null) {
                Log.w(TAG, "Queue SwapSource (float): shape refused - cold-start at end-of-track " +
                    "(gen=${command.generation}, awaiting natural advance to '${command.request.displayName}')")
                command.payload.release()
                return
            }
            // Build the next track's kernel NOW, off the pacing thread, while the current track still plays: the
            // commit's reconfigure then installs a finished kernel instead of building one inside the read.
            getSessionResampler()?.stageForRate(pendingPipeline.format.sampleRateHz)
            if (!stageLocked { swappable.prepareSwap(
                newSource = swapTarget,
                newDurationFrames = trackBDurationFrames,
                expectedGeneration = pendingGen,
                generationFn = generationFn,
                onSwapCommitted = { durationFrames ->
                    // The outgoing track has ended: its decoder may have ended at a change of shape.
                    noticeDecodeEndOf(getActiveSessionPipeline()?.upstream)
                    // Float lifecycle: install the pipeline on commit. The installer
                    // (SessionLifecycleManager.installFloatPipeline) stops the outgoing
                    // float pipeline, publishes the new one, and stops and nulls a stale
                    // DsdPcm pointer (DSD→PCM), keeping exactly one pointer installed.
                    setActiveSessionPipeline(pendingPipeline)
                    // §SC6: Update buffer reference so Phase 2 seek clears the new track's buffer.
                    (getActiveSession() as? com.voxmachinaaudio.player.engine.session.PacedStreamingSession)
                        ?.let { it.activeFloatPipelineBuffer = pendingPipeline.buffer }
                    // No seek rebind needed: onSeekRequested reads the installed pointers
                    // live (SeekRouting) and maps at the rate the reconfigure below rewrites.
                    // §TR6(d): reconfigure HWSS for the new source rate before commitCallback.
                    // swapSource() already fired inside prepareSwap's commit path (§PS3), so
                    // inner.sampleRateHz == newSourceRateHz is guaranteed here.
                    val newSourceRateHz = pendingPipeline.format.sampleRateHz
                    getSessionResampler()?.reconfigure(newSourceRateHz)
                    commitCallback(durationFrames)
                    // §TR6(a) step 2 trampoline: drain commitDrainSwap commands after
                    // commitCallback returns (pendingLock already released by §PS3).
                    drainPostCallbackCommands()
                    // The observer refreshes the fidelity readout and diagnostics for the
                    // installed input rate after the causal swap completes. DSP is
                    // rate-invariant and is not rebuilt here. Captured newSourceRateHz is
                    // stable — derived from pendingPipeline, a val captured before
                    // onSwapCommitted was constructed.
                    scope.launch(Dispatchers.IO) {
                        onDrainSwapResamplerCommitted?.invoke(newSourceRateHz)
                    }
                },
                onStaleGenDiscard = if (inDrainPhase) {
                    { session.signalDrainSwapPending() }
                } else null,
            ) }) {
                command.payload.release()
                return
            }
            declareLiveDsdNoSuccessor()  // a float swap over a live decimator pipeline: its HOLD (if any) ends in a flush
            Log.i(TAG, "Queue SwapSource (float): prepared drain-swap to '$pendingTrackName'")
        } else {
            Log.e(TAG, "Queue SwapSource: float payload but no activeSwappableSource")
            pendingPayload.release()
        }
    }

    /**
     * Stages a drain-swap to an integer pipeline on the active byte swappable, through [stageLocked].
     * A payload whose channel shape is not lawful for the live swappable is refused; a refused shape,
     * a refused stage or a missing swappable releases the payload.
     *
     * A bare `return` in this function ends the swap attempt: nothing executable follows the routing `when` in
     * [executeQueueSwapSource]. `QueueEventBridgeSwapRoutingTest` pins that.
     */
    private fun stageIntegerSwap(
        command: QueueCommand.SwapSource,
        session: com.voxmachinaaudio.player.engine.session.PacedStreamingSession,
        pendingPayload: SessionPayload.IntegerPayload,
        trackBDurationFrames: Long,
        pendingGen: Long,
        pendingTrackName: String,
        generationFn: () -> Long,
        inDrainPhase: Boolean,
        commitCallback: (Long) -> Unit,
        stageLocked: (() -> Unit) -> Boolean,
    ) {
        val swappable = getActiveSwappableByteSource()
        if (swappable != null && !integerSwapChannelsLawful(swappable.channelCount, pendingPayload.pipeline.source.channelCount)) {
            // Defence in depth (C3): raw source of another channel shape into the live swappable is corruption;
            // refuse the swap, as when there is no swappable, so the track takes the regime-break path.
            Log.w(TAG, "Queue SwapSource: integer payload channel shape ${pendingPayload.pipeline.source.channelCount}ch is not " +
                "lawful for the active ${swappable.channelCount}ch swappable — swap refused")
            pendingPayload.release()
        } else if (swappable != null) {
            val pendingBytePipeline = pendingPayload.pipeline
            if (!stageLocked { swappable.prepareSwap(
                newSource = pendingBytePipeline.source,
                newDurationFrames = trackBDurationFrames,
                expectedGeneration = pendingGen,
                generationFn = generationFn,
                onSwapCommitted = { durationFrames ->
                    // The outgoing track has ended: its decoder may have ended at a change of shape.
                    noticeDecodeEndOf(getActiveByteSessionPipeline()?.upstream)
                    // Integer lifecycle: update activeByteSessionPipeline on commit
                    getActiveByteSessionPipeline()?.requestStop()
                    setActiveByteSessionPipeline(pendingBytePipeline)
                    // Rebind the seek callback to close over the new pipeline; without this, PacedStreamingSession.onSeekRequested
                    // still points at the previous track's stopped producer.
                    // onSeekRequested is @Volatile; this write is safe on the pacing thread
                    // (§PS3 capture-clear-invoke, post-lock), matching the T14 path convention.
                    (getActiveSession() as? com.voxmachinaaudio.player.engine.session.PacedStreamingSession)
                        ?.let { rebindIntegerSeek(it, pendingBytePipeline) }
                    commitCallback(durationFrames)
                    // §TR6(a) step 2 trampoline: drain commitDrainSwap commands after
                    // commitCallback returns (pendingLock already released by §PS3).
                    drainPostCallbackCommands()
                },
                onStaleGenDiscard = if (inDrainPhase) {
                    { session.signalDrainSwapPending() }
                } else null,
            ) }) {
                command.payload.release()
                return
            }
            Log.i(TAG, "Queue SwapSource (integer): prepared drain-swap to '$pendingTrackName'")
        } else {
            Log.e(TAG, "Queue SwapSource: integer payload but no activeSwappableByteSource")
            pendingPayload.release()
        }
    }

    /**
     * Stages a same-format DSD join: no ring swap. The live decimator producer crosses to the payload
     * reader, and the swappable commits the staged continuation when its read reaches the marker. A join
     * refused at stage time falls back to the legacy handle built over the same reader. That fallback is
     * staged by [stageLegacyDsdPcm], which arrives as a function reference to the local function of that
     * name in [executeQueueSwapSource]. A stale generation or a stale target stages nothing and releases
     * the payload.
     *
     * A bare `return` in this function ends the swap attempt: nothing executable follows the routing `when` in
     * [executeQueueSwapSource]. `QueueEventBridgeSwapRoutingTest` pins that.
     */
    private fun stageDsdJoinSwap(
        command: QueueCommand.SwapSource,
        session: com.voxmachinaaudio.player.engine.session.PacedStreamingSession,
        pendingPayload: SessionPayload.DsdJoinPayload,
        trackBDurationFrames: Long,
        pendingGen: Long,
        pendingTrackName: String,
        generationFn: () -> Long,
        commitCallback: (Long) -> Unit,
        stageLocked: (() -> Unit) -> Boolean,
        stageLegacyDsdPcm: (SessionPayload.DsdPcmFloatPayload) -> Unit,
    ) {
        // A same-format gapless join. NO ring swap: the live track decimator
        // producer crosses to this reader beneath its ONE decimator and places a marker in its own ring; the
        // swappable commits the staged continuation when its read reaches the marker, running the unchanged
        // callback chain inside the read. A stage refused HERE (the host closed or declared no successor, the
        // swappable refused, the live pipeline is not of this format) falls back to the LEGACY handle built over
        // the same reader (stageLegacyDsdPcm) - it is never released to a cold start. (A stale generation or a
        // stale target is not a refusal of the join: nothing is staged and the payload is released.)
        val swappable = getActiveSwappableSource()
        val liveJoin = getActiveDsdPcmPipeline()?.join
        var joinRefused = true
        if (swappable != null && liveJoin != null && liveJoin.key == pendingPayload.joinKey) {
            val joinFormat = pendingPayload.format
            // The guard the producer asks at its crossing is the swappable's own pending generation pair.
            val joinTicket = com.voxmachinaaudio.player.audio.dsd.DsdContinuationTicket(
                reader = pendingPayload.reader,
                key = pendingPayload.joinKey,
            ) { swappable.isStagedGenerationCurrent() }
            // Same rate as the live track: the session resampler keeps its kernel (a no-op stage), the reconfigure at
            // the commit is a same-rate reconfigure.
            getSessionResampler()?.stageForRate(joinFormat.sampleRateHz)
            var refusedByJoin = false
            val staged = try {
                stageLocked {
                    // The swappable's stage, the producer slot's
                    // stage and the refusal's withdrawal are ONE hold of the swappable's commit exclusion, so a
                    // seek's cancel (closeReader = true) or the consumer's dead-continuation resolve cannot close
                    // the reader between them and leave the legacy fallback to build over a closed reader. Lock
                    // order: queueLock, pendingLock, then the host's gate (inside liveJoin.stage) and a ticket's
                    // monitor (inside the withdrawal). The edit path (applyEditLocked) takes the same queueLock,
                    // pendingLock, ticket monitor order but never takes the gate; the gate comes only from this
                    // arm's liveJoin.stage, and nothing takes pendingLock under the gate or a ticket monitor. A prior ticket is cancelled BEFORE the exclusion (stageContinuation would cancel it
                    // anyway): the exclusion then holds no ticket monitor on entry, which the gate-then-monitor
                    // order of the host's veto forbids. A crossed prior ticket refuses the stage as it always did.
                    if (!swappable.cancelContinuation()) throw JoinStageRefused()
                    swappable.withCommitExcluded {
                    // The swappable FIRST, the producer slot second: the ticket the producer can see always has
                    // its request fields, and a refused slot withdraws the ticket WITHOUT closing the reader
                    // (the producer never saw it; the legacy fallback still needs the reader).
                    val accepted = swappable.stageContinuation(
                        newTicket = joinTicket,
                        durationFrames = trackBDurationFrames,
                        expectedGeneration = pendingGen,
                        generationFn = generationFn,
                        onSwapCommitted = { durationFrames ->
                            // The pipeline, its ring and its decimator are the LIVE track's own and stay installed:
                            // no setActiveDsdPcmPipeline, no buffer rebind, no seek rebind (onSeekRequested reads
                            // the installed pointers live and the track-relative frames restart at the marker).
                            val newSourceRateHz = joinFormat.sampleRateHz
                            getSessionResampler()?.reconfigure(newSourceRateHz)
                            commitCallback(durationFrames)
                            // §TR6(a) step 2 trampoline: drain commitDrainSwap commands after
                            // commitCallback returns (pendingLock already released by §PS3).
                            drainPostCallbackCommands()
                            scope.launch(Dispatchers.IO) {
                                onDrainSwapResamplerCommitted?.invoke(newSourceRateHz)
                            }
                        },
                        onDead = {
                            // The ring ended (or the producer died) before the continuation crossed: the track ends
                            // here and the queue cold-starts the next. Undo the drain-phase pre-extension so the
                            // session can complete, as a withdrawal does.
                            Log.w(TAG, "Queue SwapSource (DSD→PCM join): the staged continuation died before it crossed " +
                                "- '$pendingTrackName' cold-starts at end-of-track")
                            synchronized(queueLock) {
                                val extension = stagedDrainExtension.getAndSet(null)
                                if (extension != null && extension.first == queueCoordinator.currentGeneration.get()) {
                                    session.extendTargetFrames(-extension.second)
                                }
                                session.clearDrainSwapPending()
                            }
                        },
                    )
                    if (!accepted) throw JoinStageRefused()
                    if (!liveJoin.stage(joinTicket)) {
                        swappable.cancelContinuation(closeReader = false)
                        throw JoinStageRefused()
                    }
                    }
                }
            } catch (_: JoinStageRefused) {
                refusedByJoin = true
                false
            }
            if (staged) {
                Log.i(TAG, "Queue SwapSource (DSD→PCM join): staged continuation to '$pendingTrackName'")
                return
            }
            // Refused (the JoinStageRefused above) or not staged by the swap-locked checks (stale): only the
            // former builds the legacy handle. The reader is still ours either way (the ticket never took it).
            joinRefused = refusedByJoin
        }
        if (!joinRefused) {
            command.payload.release()
            return
        }
        Log.w(TAG, "Queue SwapSource (DSD→PCM join): the stage was refused (live pipeline " +
            "${if (liveJoin == null) "absent" else "key=${liveJoin.key}"}, payload key=${pendingPayload.joinKey}, " +
            "swappable=${swappable != null}) - building the LEGACY handle over the same reader " +
            "(gen=${command.generation}, '$pendingTrackName')")
        val legacy = try {
            buildLegacyDsdPcmPayload(
                reader = pendingPayload.reader,
                joinKey = pendingPayload.joinKey,
                format = pendingPayload.format,
                targetFrames = pendingPayload.targetFrames,
                dsdiffChannelOrderWitnessed = pendingPayload.dsdiffChannelOrderWitnessed,
                readyLatchSeconds = PrewarmController.prewarmReadyLatchSecondsFor(command.request.uriString),
            )
        } catch (e: Exception) {
            // The pipeline never started, or its producer did not become ready: it was stopped and its reader
            // closed by the builder. Nothing is staged; the track cold-starts at the natural advance.
            Log.w(TAG, "Queue SwapSource (DSD→PCM join): the legacy fallback could not be built - cold-start at end-of-track", e)
            return
        }
        stageLegacyDsdPcm(legacy)
    }

    /**
     * Stages a drain-swap to a DoP stream. A payload the session does not admit and a bit-order flip are
     * refused before any side effect. Otherwise a buffered pipeline is built and filled for the new
     * track, then staged on the active DSD byte swappable through [stageLocked]. Every refusal releases
     * the payload.
     *
     * A bare `return` in this function ends the swap attempt: nothing executable follows the routing `when` in
     * [executeQueueSwapSource]. `QueueEventBridgeSwapRoutingTest` pins that.
     */
    private fun stageDopSwap(
        command: QueueCommand.SwapSource,
        session: com.voxmachinaaudio.player.engine.session.PacedStreamingSession,
        pendingPayload: SessionPayload.DopPayload,
        trackBDurationFrames: Long,
        pendingGen: Long,
        pendingTrackName: String,
        generationFn: () -> Long,
        inDrainPhase: Boolean,
        commitCallback: (Long) -> Unit,
        stageLocked: (() -> Unit) -> Boolean,
    ) {
        if (!session.admitsPayload(pendingPayload)) {
            // Fail CLOSED: a DoP payload cannot join a
            // modulated session; cold-start at end-of-track is the recovery rail.
            Log.w(TAG, "Queue SwapSource (DoP): active session is a modulated DSD session — cold-start at end-of-track " +
                "(gen=${command.generation}, awaiting natural advance to '${command.request.displayName}')")
            command.payload.release()
            return
        }
        // Bit-order gate (mirror of T14 Native :3822-3835).
        // MUST precede teardown / setActiveDsdStreamInfo / pipeline build / prepareSwap.
        // Null-guard is load-bearing: first DSD drain-swap of a session has no active stream
        // info yet; null != newBitOrder is true in Kotlin and would spuriously fire the gate.
        // Placement: this gate runs AFTER prewarmController?.consume() at the pre-routing site of
        // executeQueueSwapSource — controller state is already cleared, so command.payload.release()
        // below is the sole remaining cleanup. Do NOT hoist this gate above prewarm-consume.
        val currentBitOrder = getActiveDsdStreamInfo()?.bitOrder
        val newBitOrder = pendingPayload.streamInfo.bitOrder
        if (currentBitOrder != null && currentBitOrder != newBitOrder) {
            Log.w(TAG, "Queue SwapSource (DSD ${pendingPayload.dsdRate.displayName}): " +
                "DSF↔DFF bit-order flip on DoP path — cold-start at end-of-track " +
                "(gen=${command.generation}, awaiting natural advance to '${command.request.displayName}')")
            command.payload.release()
            return
        }

        val swappable = getActiveSwappableDsdByteSource()
        if (swappable != null) {
            // Build a buffered pipeline for the new track's raw DSD source.
            // The swappable wraps the buffered reader (buffer-before-swappable),
            // so the swap commits only after the new track's buffer is primed and
            // the old track's buffered reader has been fully consumed.
            //
            // Why readyLatch.await here (asymmetric with Float / Integer / DSD-PCM):
            // Stream DSD payloads carry a raw [DsdByteSource] rather than a prewarmed
            // buffered pipeline. The prewarm surface for the other three wrappers emits
            // ready-to-swap payloads whose producer has already been started and primed
            // during prewarm; for Stream we build and prime the buffered pipeline inline
            // at swap-commit time, so we must wait on the pipeline's readyLatch before
            // dispatching prepareSwap — otherwise the swap could commit to an empty
            // ring buffer and starve the pacing loop. This 2-second await is a pragmatic
            // cap; if prewarm is extended to Stream in the future, remove both the
            // inline wrap and this await.
            //
            // Drain-swap close-before-open ordering for HTTP DSD:
            // The new pipeline (newDsdPipeline below) is constructed and its producer
            // started BEFORE the old pipeline is stopped. This means the new
            // HttpDsdByteSource opens its NetworkInputStream while the old one is still
            // active. This is intentional and lawful: TCP unicast connections are
            // independent; two concurrent HTTP streams to the same server is valid.
            // Plex-per-token throttling (one concurrent stream per token) is handled
            // at the Plex-server side via token auth, not at the socket level — and
            // Plex has no DSD support in practice.
            // The old pipeline is stopped in onSwapCommitted → getActiveDsdPipeline()
            // ?.requestStop() (below): the commit runs on the PACING thread (queue_charter PS4:
            // non-blocking duties only), so it sets the stop flag and does NOT join. The old
            // producer is parked at end-of-stream by construction (see the DSD_OLD_PRODUCER_PARKED
            // note at the DoP arm's commit), so its finally{} runs within one park tick (50 ms):
            // upstream.close() → HttpDsdByteSource.close() → NetworkInputStream.close() → OkHttp
            // Call.cancel(), on the PRODUCER thread. No leaked sockets; no leaked threads.
            val newDsdPipeline = com.voxmachinaaudio.player.audio.dsd.BufferedDsdByteSourcePipeline.wrap(
                upstream = pendingPayload.dsdByteSource,
                // Read the byte source's OWN channelCount (native truth for
                // WavpackDecodingDsdByteSource) rather than streamInfo.channelCount
                // (probe truth). The two are equal only by an implicit,
                // compiler-unenforced invariant: chooseDsdByteSource's divergence guard
                // makes them equal for any payload that reaches here, but nothing at this
                // call site named that dependency. Reading the byte source directly
                // removes the implicit invariant instead of merely documenting it.
                channelCount = pendingPayload.dsdByteSource.channelCount,
                dsdRateHz = pendingPayload.streamInfo.sampleRateHz,
                dsdRate = pendingPayload.dsdRate,
            )
            newDsdPipeline.producerThread.start()
            if (!newDsdPipeline.readyLatch.await(2, java.util.concurrent.TimeUnit.SECONDS)) {
                // L2 hardening: dead swap pipeline = swap would commit a dead source.
                Log.w(TAG, "DSD swap pipeline latch timed out — aborting swap")
                newDsdPipeline.stopAndJoin()
                // release() closes the underlying DsdByteSource via StreamPayload.close().
                command.payload.release()
                return
            }

            // Superseding-swap defense: the slot is claimed INSIDE the staging hold, after the
            // stale checks, so a stale arm refused at staging never touches a newer staged
            // pipeline. The claim lets cancel/teardown sites stop this pipeline if the swap is
            // cancelled before commit; a prior pending pipeline it displaces (never committed or
            // cancelled) is stopped AFTER the hold - its source was already replaced by
            // prepareSwap, a cheap close, and long waits stay outside queueLock.
            var supersededDsd: com.voxmachinaaudio.player.audio.dsd.BufferedDsdByteSourcePipeline.Pipeline? = null
            if (!stageLocked {
                supersededDsd = pendingStagedDsdPipeline.getAndSet(newDsdPipeline)
                swappable.prepareSwap(
                newSource = newDsdPipeline.source,
                newDurationFrames = trackBDurationFrames,
                expectedGeneration = pendingGen,
                generationFn = generationFn,
                onSwapCommitted = { durationFrames ->
                    // Pipeline is now active — clear the pending slot so a concurrent
                    // cancel call no-ops (getAndSet returns null). The return value is
                    // discarded: if cancel already claimed it, that is also correct.
                    // PREREQUISITE: correctness of the cancel-wins race relies on HALF A
                    // (BufferedDsdByteSourcePipeline's graceful-stop finally calling
                    // buffer.signalEndOfStream()). That EOS signal allows the pacing loop's
                    // isExhausted check to reach true and terminate cleanly rather than
                    // hanging waiting for data that will never arrive. A future edit that
                    // removes the signalEndOfStream() call from that finally block would
                    // restore the hang on the cancel-wins path. Do not revert HALF A.
                    pendingStagedDsdPipeline.getAndSet(null)
                    // DSD lifecycle: stop old pipeline, adopt new one.
                    //
                    // DSD_OLD_PRODUCER_PARKED. requestStop(), never stopAndJoin(): this callback runs on
                    // the PACING thread (queue_charter PS4 - non-blocking duties only), and a join waits
                    // up to the park interval and then pays the producer's teardown (decoder close, unit
                    // free) on the thread that feeds the DAC. Nothing here needs the join:
                    //  (i) a commit happens only inside SwappableDsdByteSource.tryCommitPending, entered
                    //      when the OLD source read 0 bytes AND is exhausted - the old producer signalled
                    //      end-of-stream and is PARKED in its post-EOS loop (50 ms tick,
                    //      BufferedDsdByteSourcePipeline); tryCommitPending closes the old reader just
                    //      before this callback, and the park loop exits on the stop flag or the closed
                    //      buffer, so its finally{} runs upstream.close() within one tick;
                    //  (ii) a producer that already FAILED is not parked: it has run its finally{}
                    //      (EOS, buffer closed, upstream closed), so requestStop() is a no-op and
                    //      nothing leaks;
                    //  (iii) the swap's own new pipeline is already filled and adopted below.
                    getActiveDsdPipeline()?.requestStop()
                    setActiveDsdPipeline(newDsdPipeline)
                    setActiveDsdStreamInfo(pendingPayload.streamInfo)
                    // No seek rebind needed: Native DSD onSeekRequested closes over
                    // assemblerSeekFn (see createNativeSessionFromContext's onSeekRequested
                    // binding in SessionCreationDispatcher), which routes through the
                    // native assembler — not through a pipeline reference that becomes
                    // stale. DoP path similarly routes through swappableDsd (AtomicReference
                    // live-read, see createDopSessionFromContext's onSeekRequested binding).
                    // Neither path closes over a pipeline local that drain-swap replaces.
                    commitCallback(durationFrames)
                    // §TR6(a) step 2 trampoline: drain commitDrainSwap commands after
                    // commitCallback returns (pendingLock already released by §PS3).
                    drainPostCallbackCommands()
                },
                onStaleGenDiscard = if (inDrainPhase) {
                    { session.signalDrainSwapPending() }
                } else null,
            ) }) {
                releaseUnstagedDsd(newDsdPipeline, command)
                return
            }
            supersededDsd?.stopAndJoin()
            Log.i(TAG, "Queue SwapSource (DSD ${pendingPayload.dsdRate.displayName}): " +
                "prepared drain-swap to '$pendingTrackName'")
        } else {
            Log.e(TAG, "Queue SwapSource: DSD payload but no activeSwappableDsdByteSource")
            pendingPayload.release()
        }
    }

    /**
     * Stages a drain-swap to a native DSD stream. A payload the session does not admit and a bit-order
     * flip are refused before any side effect. Otherwise a buffered pipeline is built and filled for the
     * new track, then staged on the active DSD byte swappable through [stageLocked]. Every refusal
     * releases the payload.
     *
     * A bare `return` in this function ends the swap attempt: nothing executable follows the routing `when` in
     * [executeQueueSwapSource]. `QueueEventBridgeSwapRoutingTest` pins that.
     */
    private fun stageNativeSwap(
        command: QueueCommand.SwapSource,
        session: com.voxmachinaaudio.player.engine.session.PacedStreamingSession,
        pendingPayload: SessionPayload.NativePayload,
        trackBDurationFrames: Long,
        pendingGen: Long,
        pendingTrackName: String,
        generationFn: () -> Long,
        inDrainPhase: Boolean,
        commitCallback: (Long) -> Unit,
        stageLocked: (() -> Unit) -> Boolean,
    ) {
        if (!session.admitsPayload(pendingPayload)) {
            // Fail CLOSED: see stageDopSwap.
            Log.w(TAG, "Queue SwapSource (DSD Native): active session is a modulated DSD session — cold-start at end-of-track " +
                "(gen=${command.generation}, awaiting natural advance to '${command.request.displayName}')")
            command.payload.release()
            return
        }
        // Bit-order gate (mirror of T14 Native :3822-3835).
        // MUST precede teardown / setActiveDsdStreamInfo / pipeline build / prepareSwap.
        // Native: DsdNativePayloadAssembler captures reverseBits as an immutable constructor
        // field; mid-session rebind is structurally unavailable. Cold-start fall-through at
        // end-of-track is the recovery rail — handleSessionTerminated's else branch builds a
        // fresh session under the new bit-order truth.
        val currentBitOrder = getActiveDsdStreamInfo()?.bitOrder
        val newBitOrder = pendingPayload.streamInfo.bitOrder
        if (currentBitOrder != null && currentBitOrder != newBitOrder) {
            Log.w(TAG, "Queue SwapSource (DSD ${pendingPayload.dsdRate.displayName}): " +
                "DSF↔DFF bit-order flip on Native path — cold-start at end-of-track " +
                "(gen=${command.generation}, awaiting natural advance to '${command.request.displayName}')")
            command.payload.release()
            return
        }

        val swappable = getActiveSwappableDsdByteSource()
        if (swappable != null) {
            // Build a buffered pipeline for the new track's raw DSD source.
            // See stageDopSwap for the readyLatch.await rationale —
            // identical surface for Native; both flow through swappableDsdByteSource.
            val newDsdPipeline = com.voxmachinaaudio.player.audio.dsd.BufferedDsdByteSourcePipeline.wrap(
                upstream = pendingPayload.dsdByteSource,
                // See stageDopSwap for the full rationale: read the byte
                // source's OWN channelCount (native truth) rather than
                // streamInfo.channelCount (probe truth), removing the implicit
                // cross-file invariant instead of merely documenting it.
                channelCount = pendingPayload.dsdByteSource.channelCount,
                dsdRateHz = pendingPayload.streamInfo.sampleRateHz,
                dsdRate = pendingPayload.dsdRate,
            )
            newDsdPipeline.producerThread.start()
            if (!newDsdPipeline.readyLatch.await(2, java.util.concurrent.TimeUnit.SECONDS)) {
                // L2 hardening: dead swap pipeline = swap would commit a dead source.
                Log.w(TAG, "DSD swap pipeline latch timed out — aborting swap")
                newDsdPipeline.stopAndJoin()
                command.payload.release()
                return
            }

            // Superseding-swap defense: claim the slot inside the staging hold and stop the
            // superseded pipeline after it (see the DoP arm).
            var supersededDsd: com.voxmachinaaudio.player.audio.dsd.BufferedDsdByteSourcePipeline.Pipeline? = null
            if (!stageLocked {
                supersededDsd = pendingStagedDsdPipeline.getAndSet(newDsdPipeline)
                swappable.prepareSwap(
                newSource = newDsdPipeline.source,
                newDurationFrames = trackBDurationFrames,
                expectedGeneration = pendingGen,
                generationFn = generationFn,
                onSwapCommitted = { durationFrames ->
                    // Pipeline is now active — clear the pending slot so a concurrent
                    // cancel call no-ops (getAndSet returns null).
                    // PREREQUISITE: correctness of the cancel-wins race relies on HALF A
                    // (BufferedDsdByteSourcePipeline's graceful-stop finally calling
                    // buffer.signalEndOfStream()). That EOS signal allows the pacing loop's
                    // isExhausted check to reach true and terminate cleanly rather than
                    // hanging waiting for data that will never arrive. A future edit that
                    // removes the signalEndOfStream() call from that finally block would
                    // restore the hang on the cancel-wins path. Do not revert HALF A.
                    pendingStagedDsdPipeline.getAndSet(null)
                    // requestStop(), not stopAndJoin(): the pacing thread does not join (see the DoP arm).
                    getActiveDsdPipeline()?.requestStop()
                    setActiveDsdPipeline(newDsdPipeline)
                    setActiveDsdStreamInfo(pendingPayload.streamInfo)
                    commitCallback(durationFrames)
                    drainPostCallbackCommands()
                },
                onStaleGenDiscard = if (inDrainPhase) {
                    { session.signalDrainSwapPending() }
                } else null,
            ) }) {
                releaseUnstagedDsd(newDsdPipeline, command)
                return
            }
            supersededDsd?.stopAndJoin()
            Log.i(TAG, "Queue SwapSource (DSD ${pendingPayload.dsdRate.displayName}): " +
                "prepared drain-swap to '$pendingTrackName'")
        } else {
            Log.e(TAG, "Queue SwapSource: DSD payload but no activeSwappableDsdByteSource")
            pendingPayload.release()
        }
    }

    /**
     * Stages a drain-swap to a modulated DSD stream. The swap is refused when the active session is not
     * a modulated one or when the payload density is not the session wire rate. Otherwise a buffered
     * pipeline is built and filled for the new track, then staged on the active DSD byte swappable
     * through [stageLocked]. Every refusal releases the payload.
     *
     * A bare `return` in this function ends the swap attempt: nothing executable follows the routing `when` in
     * [executeQueueSwapSource]. `QueueEventBridgeSwapRoutingTest` pins that.
     */
    private fun stageModulatedSwap(
        command: QueueCommand.SwapSource,
        session: com.voxmachinaaudio.player.engine.session.PacedStreamingSession,
        pendingPayload: SessionPayload.ModulatedPayload,
        trackBDurationFrames: Long,
        pendingGen: Long,
        pendingTrackName: String,
        generationFn: () -> Long,
        inDrainPhase: Boolean,
        commitCallback: (Long) -> Unit,
        stageLocked: (() -> Unit) -> Boolean,
    ) {
        // Mirror of the Native arm WITHOUT its file-DSD truths: no bit-order gate (the wire is
        // always MSB-first) and no setActiveDsdStreamInfo (there is no DSD file; none is
        // fabricated). Fails CLOSED when the active session is not a modulated one.
        val swappable = getActiveSwappableDsdByteSource()
        if (swappable == null || !session.admitsPayload(pendingPayload)) {
            Log.w(TAG, "Queue SwapSource (modulated ${pendingPayload.dsdRate.displayName}): active session is not a modulated DSD session — " +
                "cold-start at end-of-track (gen=${command.generation}, awaiting natural advance to '${command.request.displayName}')")
            command.payload.release()
            return
        }
        // DENSITY = WIRE, asserted at the door itself:
        // The family check above does not see the RATE. A reader baked at one DSD
        // density under a wire of another would put the wrong rate on the DAC, and four upstream
        // guards (the regime equality of the drain-swap feasibility, the structural-stale mark, the
        // restart's prewarm cancel, the cold path's adoption gate) are the only reason it cannot
        // happen today. Fails CLOSED like the family door: cold-start at end-of-track builds at the
        // wire's own rate. The session's wire is read from its transport spec - the same
        // derivation the cold start uses - never from the outgoing reader.
        val sessionWire = getActiveSessionSpec()?.let { com.voxmachinaaudio.player.engine.session.ModulatedPayloadFactory.wireRateOf(it) }
        if (sessionWire == null || !com.voxmachinaaudio.player.engine.session.ModulatedPayloadFactory.adoptable(pendingPayload, sessionWire)) {
            Log.w(TAG, "Queue SwapSource (modulated ${pendingPayload.dsdRate.displayName}): the payload's density is not the session's wire " +
                "(${sessionWire?.displayName ?: "unresolved"}) — cold-start at end-of-track " +
                "(gen=${command.generation}, awaiting natural advance to '${command.request.displayName}')")
            command.payload.release()
            return
        }
        val newDsdPipeline = com.voxmachinaaudio.player.audio.dsd.BufferedDsdByteSourcePipeline.wrap(
            upstream = pendingPayload.reader,
            channelCount = pendingPayload.reader.channelCount,
            dsdRateHz = pendingPayload.reader.dsdRateHz,
            dsdRate = pendingPayload.dsdRate,
        )
        // The per-source first-fill budget (an HTTP source's first
        // fill blocks on the network open; 2 s would abort every network swap).
        val swapFillSeconds = PrewarmController.prewarmReadyLatchSecondsFor(command.request.uriString)
        if (!newDsdPipeline.startAndAwaitFill(swapFillSeconds, TimeUnit.SECONDS)) {
            // L2 hardening (mirror of the Native arm): a dead swap pipeline would commit a dead source.
            Log.w(TAG, "Modulated swap pipeline did not fill within ${swapFillSeconds}s — aborting swap")
            newDsdPipeline.stopAndJoin()
            command.payload.release()
            return
        }

        // Superseding-swap defense and the cancel-wins slot: claimed inside the staging hold,
        // the superseded pipeline stopped after it (see the DoP arm).
        var supersededDsd: com.voxmachinaaudio.player.audio.dsd.BufferedDsdByteSourcePipeline.Pipeline? = null
        if (!stageLocked {
            supersededDsd = pendingStagedDsdPipeline.getAndSet(newDsdPipeline)
            swappable.prepareSwap(
            newSource = newDsdPipeline.source,
            newDurationFrames = trackBDurationFrames,
            expectedGeneration = pendingGen,
            generationFn = generationFn,
            onSwapCommitted = { durationFrames ->
                pendingStagedDsdPipeline.getAndSet(null)
                // requestStop(), not stopAndJoin(): the pacing thread does not join (see the DoP arm).
                // The modulated arm matters most: a join here would also pay the outgoing reader's
                // decoder close and the native unit's free on the thread that feeds the DAC.
                noticeDecodeEndOf(getActiveDsdPipeline()?.upstream)
                getActiveDsdPipeline()?.requestStop()
                setActiveDsdPipeline(newDsdPipeline)
                // Seek needs no rebind: the modulated session's seek closes over the assembler's
                // seek function, which routes through the live swappable (see buildModulated).
                commitCallback(durationFrames)
                drainPostCallbackCommands()
            },
            onStaleGenDiscard = if (inDrainPhase) {
                { session.signalDrainSwapPending() }
            } else null,
        ) }) {
            releaseUnstagedDsd(newDsdPipeline, command)
            return
        }
        supersededDsd?.stopAndJoin()
        Log.i(TAG, "Queue SwapSource (modulated ${pendingPayload.dsdRate.displayName}): " +
            "prepared drain-swap to '$pendingTrackName'")
    }

    /**
     * The one place a drain-swap is staged, in
     * ONE [queueLock] hold:
     *  1. the generation and attempt-epoch checks (the stale barrier);
     *  2. the target check: [QueueCommand.SwapSource.toEntryId] must still be [QueueManager.trueNextEntryId]; an edit
     *     that landed since the prewarm built it withdrew nothing at this stage (no swap was staged yet), so a stale
     *     target is refused here, and the prewarm intent is withdrawn so it re-fires for the true next track;
     *  3. [prepare] (the arm's `prepareSwap`, which takes the swappable's `pendingLock`: order queueLock, then
     *     pendingLock, as in [applyEditLocked]; replacing a slot closes a not-yet-playing source, a cheap close; the DSD arms also claim
     *     [pendingStagedDsdPipeline] here, after the checks above, and stop the superseded pipeline after the hold);
     *  4. the drain-phase extension, its record, and the drain-wake signal.
     * A null `toEntryId` is not checked. Returns false when nothing was staged; the caller releases its payload.
     * The long waits (fill, ready latch) happen before this call, outside the hold.
     */
    private fun stageSwapLocked(
        command: QueueCommand.SwapSource,
        session: com.voxmachinaaudio.player.engine.session.PacedStreamingSession,
        attemptEpoch: Int,
        inDrainPhase: Boolean,
        trackBDurationFrames: Long,
        prepare: () -> Unit,
    ): Boolean = synchronized(queueLock) {
        val currentGenNow = queueCoordinator.currentGeneration.get()
        if (command.generation != currentGenNow || attemptEpoch != cancellationEpoch.get()) {
            Log.w(TAG, "Queue SwapSource: stale-gen at staging " +
                "(command gen=${command.generation}, current=$currentGenNow) — not staged; superseded by T14 or newer SwapSource")
            return@synchronized false
        }
        val toEntryId = command.toEntryId
        if (toEntryId != null && toEntryId != queueManager.trueNextEntryId()) {
            Log.w(TAG, "Queue SwapSource: staged entry $toEntryId is not the true next " +
                "(${queueManager.trueNextEntryId()}) — not staged; the stale prewarm intent is withdrawn so it re-fires " +
                "(a newer tracked attempt, if any, is left alone)")
            queueCoordinator.withdrawStalePrewarm(toEntryId)
            return@synchronized false
        }
        prepare()
        if (inDrainPhase) {
            session.extendTargetFrames(trackBDurationFrames)
            stagedDrainExtension.set(command.generation to trackBDurationFrames)
            session.signalDrainSwapPending()
            Log.i(TAG, "Drain-phase swap wake: pre-extended +$trackBDurationFrames frames")
        }
        true
    }

    /** A DSD arm's refusal at staging: the arm claims its slot only inside [prepare], so a refused pipeline was never claimed and nothing else can hold it; stop it and release the payload. */
    private fun releaseUnstagedDsd(
        pipeline: com.voxmachinaaudio.player.audio.dsd.BufferedDsdByteSourcePipeline.Pipeline,
        command: QueueCommand.SwapSource,
    ) {
        pipeline.stopAndJoin()
        command.payload.release()
    }


    /**
     * Build the LEGACY DSD→PCM payload over the canonicalised byte [reader]: the reader goes beneath its own crossing
     * swappable and ONE hold-permitted decimator, behind a producer pipeline with its own join host (so that it can in
     * turn be the live pipeline a later track joins; the bridge is queue mode, so the host awaits its verdict). Shared by the prewarm's non-join branch and the stage-time
     * fallback of a refused join. A producer that is not ready within [readyLatchSeconds] is stopped (its producer
     * closes the reader) and this throws; the caller treats it as a failed build.
     */
    private fun buildLegacyDsdPcmPayload(
        reader: com.voxmachinaaudio.player.audio.dsd.DsdByteReader,
        joinKey: com.voxmachinaaudio.player.audio.dsd.DsdJoinKey,
        format: SourceFormat,
        targetFrames: Long,
        dsdiffChannelOrderWitnessed: Boolean,
        readyLatchSeconds: Long,
    ): SessionPayload.DsdPcmFloatPayload {
        val crossingByteSource = com.voxmachinaaudio.player.audio.dsd.SwappableDsdByteSource(reader)
        val decimator = com.voxmachinaaudio.player.audio.dsd.DsdToPcmSource(
            crossingByteSource, targetOutputRateHz = format.sampleRateHz, holdPermitted = true,
        )
        val pipeline = com.voxmachinaaudio.player.audio.dsd.BufferedDsdPcmPipeline.wrap(
            upstream = decimator,
            format = format,
            join = com.voxmachinaaudio.player.audio.dsd.DsdJoinHost(
                key = joinKey,
                source = decimator,
                crossing = crossingByteSource,
            ),
        )
        pipeline.producerThread.start()
        if (!pipeline.readyLatch.await(readyLatchSeconds, java.util.concurrent.TimeUnit.SECONDS)) {
            // L2 hardening: dead decimator pipeline = failed prewarm.
            // PrewarmController catches exceptions → COLD_START fallback.
            Log.w(TAG, "DSD→PCM producer latch timed out — aborting the build")
            pipeline.stopAndJoin()
            // B10: producer's finally block closes upstream (decimator + DSD source).
            throw IllegalStateException("DSD→PCM producer failed to start within ${readyLatchSeconds}s")
        }
        return SessionPayload.DsdPcmFloatPayload(
            pipeline, format, targetFrames,
            dsdiffChannelOrderWitnessed = dsdiffChannelOrderWitnessed,
        )
    }

    /**
     * A source swap staged over the live DSD→PCM pipeline (a legacy DSD→PCM payload or a float payload) means no
     * continuation will come: if its producer HOLDs at the end of its track awaiting a verdict (every USB queue session),
     * the hold ends in a flush and end of stream, and the staged swap commits at that end. Idempotent; a no-op for a
     * pipeline that is not holding, or for no pipeline.
     */
    private fun declareLiveDsdNoSuccessor() {
        getActiveDsdPcmPipeline()?.join?.declareNoSuccessor()
    }

    /**
     * A seek is cancelling the live continuation: raise the seek veto on
     * the live join host, so that no ticket - one staged in the gap before the seek reaches the producer included - can
     * cross until the producer has applied that seek. A no-op for no DSD→PCM pipeline.
     */
    fun vetoLiveDsdJoinForSeek(): Long = getActiveDsdPcmPipeline()?.join?.vetoForSeek() ?: 0L

    /**
     * Whether a seek can no
     * longer be forwarded to the live pipeline, decided ATOMICALLY inside the active swappable's commit exclusion (any of
     * the three swappable families). In order, within the one hold: (1) a commit is in flight (the swap or crossing is
     * decided and its callback has not returned: the pipeline already reads the next track) - true, nothing is cancelled;
     * (2) the staged continuation's cancel is REFUSED (it has crossed) - true; (3) otherwise the uncrossed continuation
     * has been cancelled by that call AND the plain deferred swap has been withdrawn by `discardPending` (the swappable's
     * own `cancelPendingSwap`, closing its staged source) in the same hold - false. In the false case no commit can land
     * between this decision and the caller's own later cancels, which then find nothing staged (they remain, idempotent;
     * a staged legacy DSD pipeline is stopped by the caller's [stopPendingStagedDsdPipeline], not here). No bare
     * in-flight read then cancel. Call after [vetoLiveDsdJoinForSeek].
     */
    fun seekRequiresColdRestart(): Boolean = withSwapExcluded { commitInFlight, discardPending ->
        when {
            commitInFlight -> true
            getActiveSwappableSource()?.cancelContinuation() == false -> true
            else -> {
                discardPending()
                false
            }
        }
    }

    /**
     * The coordinator's derived END ([QueueCommand.EndHold]): declared only if the live host STILL awaits its verdict
     * when the command runs. A ticket staged since the tick that derived the END is a verdict in flight (it is staged
     * primed) and the END yields to it; with none, B takes the legacy handle or a cold start, while A's tail is emitted.
     */
    private fun endLiveDsdHoldIfAwaiting() {
        getActiveDsdPcmPipeline()?.join?.declareEndIfAwaiting()
    }

    private fun executeQueueBeginPrewarm(command: QueueCommand.BeginPrewarm) {
        val controller = prewarmController ?: return
        val regime = getActiveTransportRegime() ?: return
        // §TR6(d): cross-rate same-regime drain-swaps are handled at commit time.
        // [HotSwappableResamplerSource.reconfigure] fires inside [onSwapCommitted] (pacing thread).
        // [onDrainSwapResamplerCommitted] carries a two-duty contract:
        // recomputeLiveFidelity() and updateDiagnosticsResamplerConfig() only.
        // Post-resampler processors are not touched (spec rate is invariant within a session).
        // The source rate passed here is inert in computeFeasibility post-§TR6(d) but retained
        // for call-site compatibility.
        val currentSourceRate = diagnosticsPublisher.diagnostics.value.source?.sampleRateHz ?: 0

        prewarmJob?.cancel()
        // Cancel the superseded prewarm's in-flight
        // blocking open directly: prewarm jobs are not joined, so without this each
        // superseded open holds its connection slot for its full network timeout
        // (concurrent-orphan pressure against connection-limited servers).
        prewarmOpenGuard?.cancel()
        val newPrewarmOpenGuard = com.voxmachinaaudio.player.network.stream.NetworkOpenGuard()
        prewarmOpenGuard = newPrewarmOpenGuard
        prewarmJob = scope.launch(Dispatchers.IO) {
            // The OWN launch's guard travels
            // closure-captured → beginPrewarm param → PipelineBuilder.build param.
            // No holder field: a shared-field read inside a launch body would
            // TOCTOU-race a supersede's reassignment and register the old
            // launch's call on the successor's guard.
            // `beginPrewarm` and the builder are
            // `suspend`, so the DSD header probe builds its OWN cancellation checkpoint
            // from this launch's Job (no shared holder field).
            controller.beginPrewarm(
                request = command.request,
                capturedGeneration = command.generation,
                currentRegime = regime,
                currentSourceRateHz = currentSourceRate,
                openGuard = newPrewarmOpenGuard,
                targetEntryId = command.targetEntryId,
            )
        }
    }

    private fun executeQueueCancelPrewarm() {
        prewarmController?.cancel()
        prewarmJob?.cancel()
        // Unblock any in-flight prewarm open immediately.
        prewarmOpenGuard?.cancel()
    }

    /**
     * The prewarm and immediate-cut builders' DSD witness.
     *
     * Runs [tryParseDsdHeaderSuspending] with a CAPTURING sink - so the PROBE STAGE of
     * these lanes writes nothing shared: never the cold-start-owned [lastDsdParseFailure],
     * which a prewarm racing the current track's cold start must not touch. The
     * PAYLOAD stage of these lanes is sealed the same way ([buildDsdPrewarmPayload] hands
     * [buildDsdStreamPayload] a capturing sink). This arm's
     * refusal idiom: a reported probe
     * failure (structural reject, failed header fetch) or a recognised DSD at an UNMODELLED
     * rate is THROWN, not recorded and never allowed to fall through to the PCM/FFmpeg
     * build. The caller's catch (PrewarmController -> Failed -> cold start;
     * runImmediateCutCoroutine -> issueImmediateCutColdStart) hands the track to cold
     * start, which re-probes and owns the one readout.
     *
     * @return the DSD stream info (rate non-null), or null when the source is not DSD.
     */
    private suspend fun probeDsdHeaderOrRefuse(
        request: OneFilePlaybackRequest,
        openGuard: com.voxmachinaaudio.player.network.stream.NetworkOpenGuard?,
        lane: String,
    ): com.voxmachinaaudio.player.audio.dsd.DsdStreamInfo? {
        var refusal: ProbeFailureReason? = null
        val info = tryParseDsdHeaderSuspending(
            request.uriString,
            request.displayName,
            request.mimeType,
            openGuard = openGuard,
            serverId = request.sourceServerId,
            failureSink = { reason -> refusal = reason },
        )
        refusal?.let { reason ->
            // A guard-cancelled header open returns a typed Failure WITHOUT suspending; if
            // this coroutine was cancelled meanwhile, surface CancellationException here
            // rather than an IllegalStateException the caller would publish as a stale
            // Failed over the Idle that cancel() just set.
            kotlinx.coroutines.currentCoroutineContext().ensureActive()
            Log.w(TAG, "$lane: DSD header probe refused - ${reason.userVisibleCopy()}")
            throw IllegalStateException("$lane: DSD header probe refused - ${reason.userVisibleCopy()}")
        }
        if (info != null && info.dsdRate == null) {
            // Same cancellation-first discipline as the refusal arm above.
            kotlinx.coroutines.currentCoroutineContext().ensureActive()
            Log.w(TAG, "$lane: unmodelled DSD rate (${info.sampleRateHz} Hz) - refused, not handed to FFmpeg")
            throw IllegalStateException("$lane: unmodelled DSD rate (${info.sampleRateHz} Hz) - refused")
        }
        return info
    }

    private suspend fun buildPipelineForPrewarm(
        request: OneFilePlaybackRequest,
        // The OWNING prewarm launch's
        // guard, threaded closure → beginPrewarm → PipelineBuilder.build → here.
        // Never read from a lane field (a supersede reassigns fields while a
        // superseded body still runs). Null only in unit-test contexts.
        openGuard: com.voxmachinaaudio.player.network.stream.NetworkOpenGuard?,
    ): PrewarmController.PipelineBuildResult {
        val wideTargetForAttempt = getWideOutputTargetLive()
        val spec = getCurrentSpec() ?: throw IllegalStateException("No spec for pre-warm")

        // Probe next track for DSD headers BEFORE the orchestrator.
        // DSD sources skip the orchestrator entirely (no FFmpeg probe needed).
        // The SUSPENDING, HTTP-aware probe - the same
        // witness the cold-start and immediate-cut doors use - so a network DSD is
        // witnessed by its bytes on the drain-swap AND regime-break arms. The
        // probe builds its own cancellation checkpoint from this launch's Job; NEVER a
        // runBlocking bridge (it reads the suspend caller's own Job). A refusal (structural
        // reject, unmodelled rate, failed header fetch) THROWS - PrewarmController maps it
        // to PrewarmContext.Failed and the coordinator cold-starts the track, whose probe
        // is the single readout.
        val dsdInfo = probeDsdHeaderOrRefuse(request, openGuard, "DSD prewarm")

        if (dsdInfo != null) {
            // DSD track - build StreamPayload (no orchestrator, no producer thread).
            val callerContext = kotlinx.coroutines.currentCoroutineContext()
            return buildDsdPrewarmPayload(
                request, spec, dsdInfo, openGuard,
                lane = "DSD prewarm",
                ensureActive = { callerContext.ensureActive() },
                wideOutputTargetSnapshot = wideTargetForAttempt,
                joinPermitted = true,
            )
        }

        val resolver = AndroidPlaybackSourceResolver(appContext)
        val orch = OneFilePlaybackOrchestrator(resolver)

        orch.selectSource(request)
        when (val probe = orch.probe(
            spec.sampleRateHz, spec.channelCount, openGuard = openGuard, filterMode = getResamplerFilterMode(),
            foldToMonoAdmitted = wideStereoConformApplies(swapConformPolicy()),
        )) {
            // Preserve the typed reason (prewarm path).
            is ProbeOutcome.Failed -> throw NetworkPipelineOpenException(probe.reason)
            // A resampler refusal is thrown typed (humanizeSessionError keys it to E23).
            is ProbeOutcome.Rejected -> throw rejectedProbeException(probe, request)
            is ProbeOutcome.Ready -> { /* continue */ }
        }

        // Resolved MIME is carried on PipelineBuildResult.resolvedMimeType.
        // Do NOT set lastResolvedMimeType here — the prewarm may be superseded
        // by a generation check, and we'd pollute the global cache with stale truth.

        when (val build = orch.buildPipeline()) {
            is PipelineOutcome.Failed -> throw Exception(build.error)
            is PipelineOutcome.Ready -> { /* continue */ }
        }

        val pipeline = orch.preparedProducerPipeline()
            ?: throw Exception("Pre-warm requires buffered pipeline (FLAC or FFmpeg)")

        // Capture DV snapshot at prewarm build time — flows through to session creation.
        val dvSnapshot = getDigitalVolumeEnabledLive()

        // Classify what regime the next track would actually need. Decided BEFORE the float producer
        // starts: the modulated family takes the prepared
        // pipeline's decoder over directly and must never have the float ring's producer started
        // over it.
        val sourceMeta = orch.sourceMetadata()
        val nextRegime = if (sourceMeta != null) {
            classifyNextTrackRegime(sourceMeta, dvSnapshot, wideTargetForAttempt)
        } else {
            null
        }
        if (sourceMeta != null && nextRegime != null && nextRegime.sourceKind == TransportSourceKind.MODULATED_PCM) {
            return buildModulatedPrewarmResult(orch, sourceMeta, nextRegime, dvSnapshot)
        }

        pipeline.producerThread.start()
        // Latch budget selected per arm — HTTP(S) sources
        // get the network budget (first ring-fill read blocks on the 5s connect
        // ceiling + server-paced fill; a 2s latch guaranteed a cold-start fallback
        // on every real-world server). Local keeps the historical 2s.
        val latchSeconds = PrewarmController.prewarmReadyLatchSecondsFor(request.uriString)
        val ready = pipeline.readyLatch.await(latchSeconds, TimeUnit.SECONDS)
        if (!ready) {
            // L2 hardening: dead pipeline = failed prewarm. Clean up and throw —
            // PrewarmController catches exceptions and falls back to COLD_START.
            Log.w(TAG, "Pre-warm producer latch timed out — aborting prewarm")
            pipeline.stopAndJoin()
            // B10: producer's finally block closes upstream (the decoder).
            // No engine-thread source.close() — single ownership.
            orch.cleanup()
            throw IllegalStateException("Pre-warm producer failed to start within ${latchSeconds}s")
        }

        // Integer bypass prewarm: if BIT_PERFECT + exact format match + no digital volume,
        // build an integer pipeline and discard the float pipeline.
        // Use activeSessionSpec (live session rate) for format matching — currentSpec is
        // the scan-time baseline which may differ from the rate-switched session rate.
        val sessionSpec = getActiveSessionSpec() ?: spec
        val payload: SessionPayload
        // The decoder tryBuildIntegerPipelineForPrewarm ACTUALLY
        // built, captured immediately after the call (synchronous, single-thread) so a
        // later unrelated build cannot overwrite it before this result is assembled.
        var builtIntegerDecoderPath: com.voxmachinaaudio.player.audio.diagnostics.DecoderPath? = null
        if (sourceMeta != null && canPrewarmIntegerBypass(sourceMeta, sessionSpec, dvSnapshot)) {
            // Pass the prewarm orchestrator's resolved MIME — NOT lastResolvedMimeType
            // which belongs to the CURRENT track, not the next track.
            val prewarmResolvedMime = orch.snapshot().probedMimeType
            val integerPipeline = tryBuildIntegerPipelineForPrewarm(
                request, sourceMeta, prewarmResolvedMime, openGuard,
            )
            if (integerPipeline != null) {
                // Integer pipeline built — discard the float pipeline.
                // B10: stopAndJoin waits for producer exit; finally block closes decoder.
                pipeline.stopAndJoin()
                payload = SessionPayload.IntegerPayload(integerPipeline)
                builtIntegerDecoderPath = prewarmIntegerDecoderPath
                Log.i(TAG, "Integer bypass prewarm: ${sourceMeta.codec} ${sourceMeta.bitDepth}bit/${sourceMeta.sampleRateHz}Hz")
            } else {
                // Integer source failed — fall back to float prewarm.
                payload = SessionPayload.FloatPayload(pipeline)
            }
        } else {
            payload = SessionPayload.FloatPayload(pipeline)
        }

        return PrewarmController.PipelineBuildResult(
            payload = payload,
            regime = nextRegime,
            sourceMetadata = sourceMeta,
            targetFrames = orch.targetFrames(),
            fileDurationMs = orch.snapshot().fileDurationMs,
            resolvedMimeType = orch.snapshot().probedMimeType,
            digitalVolumeEnabled = dvSnapshot,
            decoderPath = builtIntegerDecoderPath,
            wideOutputTargetSnapshot = wideTargetForAttempt,
        )
    }

    /**
     * The prewarm result for a next track the `MODULATED_DSD` creed modulates: a [SessionPayload.ModulatedPayload] holding a FRESH reader over the prepared
     * pipeline's decoder, with no producer thread started (the byte pipeline that runs the modulation
     * is built by the swap arm or the cold start that adopts the payload). The orchestrator's
     * prepared pipeline is CLAIMED (ownership transfer) so its float producer can never be started
     * over the decoder the reader now owns.
     *
     * `targetFrames` is the track's length in packed transport frames, multiply-first from the
     * decoder's total source frames. The target rate is read once more here and checked against the
     * regime the classification just produced: the creed's live rate changing between the two reads
     * throws, and the coordinator cold-starts the track.
     *
     * ONE builder, TWO callers: the prewarm lane ([buildPipelineForPrewarm]) and the immediate-cut lane
     * ([buildPipelineForImmediateCut]) both classify first and return this BEFORE any float producer
     * thread starts. The modulator factory and the describe function are injectable (the native ones by
     * default) so a JVM test runs this real code over a scripted unit.
     */
    private fun buildModulatedPrewarmResult(
        orch: OneFilePlaybackOrchestrator,
        sourceMeta: SourceMetadata,
        regime: TransportRegime,
        dvSnapshot: Boolean,
        modulatorFactory: com.voxmachinaaudio.player.audio.dsd.DsdModulatorFactory =
            com.voxmachinaaudio.player.audio.dsd.DsdModulatorFactory.Native,
        describe: (sourceRateHz: Int, targetRateHz: Int) -> com.voxmachinaaudio.player.audio.dsd.DsdModulatorBridge.Description =
            com.voxmachinaaudio.player.audio.dsd.DsdModulatorBridge.Companion::describe,
    ): PrewarmController.PipelineBuildResult {
        val pipeline = orch.claimPreparedPipeline()
            ?: throw IllegalStateException("Modulated pre-warm requires a prepared pipeline")
        // The classification that produced [regime] admitted a native alternate at this rate, so the
        // derivation is non-null here unless the DAC or the store moved in between - which is the same
        // "classification and build saw different targets" fall to cold start below.
        val target = getModulatedTargetDsdRateEffective(sourceMeta.sampleRateHz)
            ?: run {
                try { pipeline.upstream.close() } catch (_: Throwable) { /* idempotent */ }
                orch.cleanup()
                throw IllegalStateException("Modulated pre-warm: no target rate applies (the DAC or the stored rate changed during classification)")
            }
        val packedRateHz = regime.sampleRateHz.toLong()
        if (com.voxmachinaaudio.player.audio.dsd.DsdCapabilityScanner.packedRateHz(target, regime.subslotSize).toLong() != packedRateHz) {
            // The classification and this build saw different targets. Release the decoder and fall to cold start.
            try { pipeline.upstream.close() } catch (_: Throwable) { /* idempotent */ }
            orch.cleanup()
            throw IllegalStateException("Modulated pre-warm: the target rate changed during classification")
        }
        val sourceFrames = com.voxmachinaaudio.player.engine.session.ModulatedPayloadFactory
            .totalSourceFrames(pipeline.upstream, orch.targetFrames())
        val payload = try {
            com.voxmachinaaudio.player.engine.session.ModulatedPayloadFactory.build(
                pipeline, target, sourceMeta.sampleRateHz, modulatorFactory, describe,
            )
        } catch (e: Exception) {
            orch.cleanup()
            throw e
        }
        val packedFrames = com.voxmachinaaudio.player.engine.session.ModulatedPayloadFactory
            .packedTargetFrames(payload.spec, sourceFrames, packedRateHz)
        Log.i(TAG, "Modulated pre-warm: ${sourceMeta.codec} ${sourceMeta.sampleRateHz}Hz -> ${target.displayName} " +
            "($packedFrames packed frames at ${packedRateHz}Hz)")
        return PrewarmController.PipelineBuildResult(
            payload = payload,
            regime = regime,
            sourceMetadata = sourceMeta,
            targetFrames = packedFrames,
            fileDurationMs = orch.snapshot().fileDurationMs,
            resolvedMimeType = orch.snapshot().probedMimeType,
            digitalVolumeEnabled = dvSnapshot,
            decoderPath = null,
        )
    }

    /**
     * Build a DSD prewarm payload (DoP, DSD Native, or Sovereign Decimator PCM-fallback).
     *
     * No orchestrator, no FFmpeg probe. The DSF/DFF parser provides all metadata.
     * Classification uses the DSD-aware SourceFormat to route through the DSD preamble.
     *
     * **URI scheme dispatch:**
     * - `file://`, `content://` → [DsdStreamUtils.openDsdByteSource] via ContentResolver.
     * - `http(s)://` → [HttpDsdByteSource.openAndPosition] via [NetworkInputStream.open]
     *   (both DoP/Native via [buildDsdStreamPayload] and PCM-fallback). Does NOT route
     *   through [DsdStreamUtils.openDsdByteSource] on the HTTP path.
     *
     * **PCM-fallback HTTP path:** When the DSD cascade finds no DoP/Native
     * route and the URI is HTTP, the Sovereign Decimator byte source is constructed via
     * [HttpDsdByteSource.openAndPosition].
     * HTTP open failure surfaces a typed [ProbeFailureReason] message and throws
     * [IllegalStateException] — the caller's `catch (e: Exception)` falls through to cold-start.
     *
     * **DoP/Native refusals:** the first attempt through
     * [buildDsdStreamPayload] is given a CAPTURING sink. A null result carrying a captured
     * refusal (unmodelled rate, compressed DSD over a network stream, a refused or failed
     * HTTP open) THROWS [IllegalStateException] after a cancellation check - it never falls to
     * the decimator build below, and it never stamps the cold-start-owned
     * [lastDsdParseFailure] (this helper serves prewarm and immediate-cut, neither of which
     * owns it). A null result with no captured refusal is the no-DoP/Native-route fallback.
     *
     * **Decoder-truth-vs-DIDL doctrine (charter.A1):**
     * [DsdStreamInfo.durationMs] (parser-derived) wins over [OneFilePlaybackRequest.durationMs]
     * (DIDL hint). The container header is the authoritative duration source.
     */
    private fun buildDsdPrewarmPayload(
        request: OneFilePlaybackRequest,
        spec: StreamSpec,
        dsdInfo: com.voxmachinaaudio.player.audio.dsd.DsdStreamInfo,
        // Supersession hook for the blocking HTTP opens.
        // Threaded from buildPipelineForPrewarm's openGuard parameter; null on the
        // immediate-cut lane (no supersede site wired there).
        openGuard: com.voxmachinaaudio.player.network.stream.NetworkOpenGuard? = null,
        // The calling lane's name for the refusal message
        // ("DSD prewarm" / "ImmediateCutSwap"), and the calling coroutine's cancellation
        // check (the same cancellation-first discipline as [probeDsdHeaderOrRefuse]).
        lane: String,
        ensureActive: () -> Unit,
        wideOutputTargetSnapshot: com.voxmachinaaudio.player.common.WideOutputTarget = getWideOutputTargetLive(),
        // True ONLY for the prewarm lane (a natural drain-swap candidate). The
        // immediate-cut lane passes false: a T14 cut never joins, it builds today's legacy payload.
        joinPermitted: Boolean,
    ): PrewarmController.PipelineBuildResult {
        // Capture DV snapshot at prewarm build time — this snapshot flows through
        // to session creation via PipelineBuildResult → PrewarmContext → StartTrack.
        val dvSnapshot = getDigitalVolumeEnabledLive()

        // Try DoP or Native via shared builder. The builder's typed refusals are CAPTURED
        // here, never stamped: this lane does not own the cold-start field.
        var refusal: ProbeFailureReason? = null
        val payloadResult = buildDsdStreamPayload(
            request.uriString, dsdInfo, spec.sampleRateHz, openGuard,
            serverId = request.sourceServerId,
            // Threads this request's own
            // advertised MIME / declared-transcode flag to the funnel's
            // FidelityWitness legs.
            advertisedMimeType = request.mimeType,
            serverDeclaredTranscode = request.serverDeclaredTranscode,
            failureSink = { reason -> refusal = reason },
            wideOutputTargetSnapshot = wideOutputTargetSnapshot,
        )
        // A null result WITH a captured reason is a REFUSAL (unmodelled rate, compressed DSD
        // over a network stream, a refused or failed HTTP open) - it must never take the
        // DSD->PCM fallback below, which would retry the same refused open as a decimator
        // build. Thrown (not recorded), exactly the [probeDsdHeaderOrRefuse] idiom: the
        // caller's catch hands the track to cold start, which owns the one readout. A null
        // result with NO captured reason is the legitimate "no DoP/Native route" fallback.
        refusal?.let { reason ->
            // A guard-cancelled open returns a typed failure WITHOUT suspending; surface
            // cancellation rather than a stale Failed over the Idle that cancel() set.
            ensureActive()
            Log.w(TAG, "$lane: DSD payload refused - ${reason.userVisibleCopy()}")
            throw IllegalStateException("$lane: DSD payload refused - ${reason.userVisibleCopy()}")
        }
        if (payloadResult != null) {
            val classification = classifyDsdRegime(dsdInfo, dsdInfo.dsdRate!!, wideOutputTargetSnapshot)
            // A resolvable successor demotes to PCM at its cold start, so its native
            // or DoP payload carries no regime (a REGIME_BREAK at the join; ImmediateCutSwap's mismatch cold-starts it).
            val temperedDemotes = runCatching { onTemperedResolvableForPrewarm?.invoke(request.id) == true }
                .onFailure { Log.w(TAG, "$lane: onTemperedResolvableForPrewarm threw - not resolvable", it) }
                .getOrDefault(false)
            val nextRegime = if (temperedDemotes) null else (classification as? RegimeSelection.Selected)?.regime
            if (temperedDemotes) Log.i(TAG, "$lane: DSD successor ${request.id} resolves tempered - its join breaks the regime")
            Log.i(TAG, "DSD prewarm: ${dsdInfo.dsdRate!!.displayName} ${payloadResult.payload::class.simpleName}")
            return PrewarmController.PipelineBuildResult(
                payload = payloadResult.payload,
                regime = nextRegime,
                sourceMetadata = payloadResult.sourceMetadata,
                wideOutputTargetSnapshot = wideOutputTargetSnapshot,
                targetFrames = payloadResult.targetFrames,
                fileDurationMs = payloadResult.fileDurationMs,
                resolvedMimeType = request.mimeType,
                digitalVolumeEnabled = dvSnapshot,
            )
        }

        // DSD→PCM fallback (cascade exhaustion — no DoP/Native route).
        // DSP-forced fallback (any active float-domain DSP) is handled separately
        // at session-build via maybeOverrideDsdSpecForDsp; prewarm reaches this path
        // only when the structural DSD cascade itself could not find a Native/DoP route.
        // Build sovereign decimator pipeline at prewarm time — same components as
        // createFloatSessionFromContext's cold path, but packaged as DsdPcmFloatPayload.
        val dsdRate = dsdInfo.dsdRate!!
        // URI-scheme dispatch for the Sovereign Decimator byte source.
        // ContentResolver.openInputStream returns null for http:// URIs, so the
        // network DSD PCM-fallback path opens its own stream:
        //   - http(s)://  → NetworkInputStream + HttpDsdByteSource.
        //   - file://content:// → chooseDsdByteSource, the single source of dispatch
        //     truth for compressionType {DSD, WVDSD, DST}.
        val byteSource: com.voxmachinaaudio.player.audio.dsd.DsdByteReader
        val isHttpUri = request.uriString.startsWith("http://", ignoreCase = true) ||
            request.uriString.startsWith("https://", ignoreCase = true)
        if (isHttpUri) {
            // This PCM-fallback HTTP arm constructs HttpDsdByteSource DIRECTLY,
            // which reads the payload as RAW interleaved DSD bytes. Compressed-DSD
            // variants (DST, classifiable over HTTP,
            // and WVDSD) require the native decoders the local arm
            // dispatches to, which take a detached FD a forward HTTP stream cannot
            // supply. HttpDsdByteSource's compare-and-refuse self-witness checks
            // channelCount/sampleRateHz/dataSize only, so genuine DST would pass it
            // and DsdToPcmSource would decimate DST-compressed frames as raw DSD —
            // silent corruption. Refuse typed, zero HTTP I/O, before any open — the
            // identical guard buildDsdStreamPayload's HTTP arm carries. Thrown (not
            // recorded) per this arm's refusal idiom; the prewarm caller falls back
            // to cold-start, whose SessionCreationDispatcher sibling arm carries
            // the same guard and surfaces the typed refusal to the user.
            // This guard is unreachable defence in depth: buildDsdStreamPayload's
            // identical guard reports first and the capture-and-throw above refuses; pinned by
            // CompressedDsdGuardAndSelfWitnessSourceGrepTest.
            if (dsdInfo.compressionType.trimEnd() != "DSD") {
                val reason = com.voxmachinaaudio.player.engine.workflow.ProbeFailureReason.UnsupportedContainerVariant(
                    "Compressed DSD (${dsdInfo.compressionType.trimEnd()}) over a network stream is not supported — " +
                        "the native decoder requires a local file. A local copy of the file would play.",
                )
                Log.w(TAG, "DSD→PCM prewarm: compressed-DSD variant '${dsdInfo.compressionType.trimEnd()}' has no HTTP decode path — refused typed")
                throw IllegalStateException("DSD→PCM prewarm: ${reason.displayMessage()}")
            }
            // Open via NetworkInputStream + HttpDsdByteSource.
            // Does NOT route through DsdStreamUtils.openDsdByteSource (streamFactory()!!
            // incompatible with typed HTTP failure surfacing).
            // The request is already in scope: sourceServerId threads straight through.
            val networkOpenOutcome = com.voxmachinaaudio.player.network.stream.NetworkInputStream.open(
                url = request.uriString,
                client = com.voxmachinaaudio.player.network.VoxNetworkModule.streamingClient,
                publisher = null,
                serverId = request.sourceServerId,
                openGuard = openGuard,
                // The request is already in scope, for the SAME reason sourceServerId threads through.
                advertisedMimeType = request.mimeType,
                serverDeclaredTranscode = request.serverDeclaredTranscode,
            )
            // See witnessSubsonicDownloadCapability's
            // own KDoc. No-op for non-Subsonic-lane / non-downloads-disabled outcomes.
            com.voxmachinaaudio.player.network.subsonic.witnessSubsonicDownloadCapability(
                appContext, request.sourceServerId, request.uriString, networkOpenOutcome,
            )
            val networkStream = when (networkOpenOutcome) {
                is com.voxmachinaaudio.player.network.stream.StreamOpenOutcome.Success -> networkOpenOutcome.stream
                is com.voxmachinaaudio.player.network.stream.StreamOpenOutcome.AuthRequired -> {
                    val reason = com.voxmachinaaudio.player.engine.workflow.ProbeFailureReason.NetworkAuthRequired(networkOpenOutcome.realm)
                    Log.w(TAG, "DSD→PCM prewarm: auth required (realm=${networkOpenOutcome.realm})")
                    throw IllegalStateException("DSD→PCM prewarm: ${reason.displayMessage()}")
                }
                is com.voxmachinaaudio.player.network.stream.StreamOpenOutcome.Failed -> {
                    val reason = com.voxmachinaaudio.player.engine.workflow.ProbeFailureReason.NetworkOpenFailed(networkOpenOutcome.httpCode, networkOpenOutcome.reason)
                    Log.w(TAG, "DSD→PCM prewarm: HTTP ${networkOpenOutcome.httpCode} — ${networkOpenOutcome.reason}")
                    throw IllegalStateException("DSD→PCM prewarm: ${reason.displayMessage()}")
                }
                is com.voxmachinaaudio.player.network.stream.StreamOpenOutcome.NetworkError -> {
                    val reason = com.voxmachinaaudio.player.engine.workflow.ProbeFailureReason.NetworkError(networkOpenOutcome.cause)
                    Log.w(TAG, "DSD→PCM prewarm: network error — ${networkOpenOutcome.cause.message}")
                    throw IllegalStateException("DSD→PCM prewarm: ${reason.displayMessage()}")
                }
                is com.voxmachinaaudio.player.network.stream.StreamOpenOutcome.AuthRejected -> {
                    // A credential was presented and
                    // refused — dispatches .userVisibleCopy() (the auth-fact
                    // teaching copy), never .displayMessage(), so a listener who
                    // somehow observes this message (PrewarmController normally
                    // falls back to cold-start, which independently surfaces its
                    // own typed failure — see buildDsdStreamPayload below) never
                    // reads generic transport copy for an auth fact.
                    val reason = com.voxmachinaaudio.player.engine.workflow.probeFailureReasonForAuthRejected(networkOpenOutcome)
                    Log.w(TAG, "DSD→PCM prewarm: authentication rejected (HTTP ${networkOpenOutcome.httpCode})")
                    throw IllegalStateException("DSD→PCM prewarm: ${reason.userVisibleCopy()}")
                }
                is com.voxmachinaaudio.player.network.stream.StreamOpenOutcome.TranscodingRefused -> {
                    // FidelityWitness refused a
                    // witnessed server-side transform for this DSD render connection.
                    val reason = com.voxmachinaaudio.player.engine.workflow.ProbeFailureReason.TranscodingRejected(
                        advertised = networkOpenOutcome.advertised,
                        observed = networkOpenOutcome.observed,
                    )
                    Log.w(TAG, "DSD→PCM prewarm: transcoding refused (advertised=${networkOpenOutcome.advertised}, observed=${networkOpenOutcome.observed})")
                    throw IllegalStateException("DSD→PCM prewarm: ${reason.displayMessage()}")
                }
            }
            // Register the render stream's blocking forward
            // self-witness read with the SAME openGuard that covered its open() —
            // a supersede/cancel arriving during this window closes the stream
            // promptly (< 1s) instead of parking until the readTimeout floor. See
            // NetworkOpenGuard KDoc "Post-open closeable extension."
            openGuard?.registerCloseable(networkStream)
            val httpSource = try {
                com.voxmachinaaudio.player.audio.dsd.HttpDsdByteSource.openAndPosition(
                    networkStream = networkStream,
                    streamInfo = dsdInfo,
                )
            } catch (e: com.voxmachinaaudio.player.audio.dsd.DsdSelfWitnessRefusedException) {
                // Read-from-zero self-witness
                // refused this DSD render connection — its own delivered bytes did
                // not conform to the DSD container the track advertised.
                val reason = com.voxmachinaaudio.player.engine.workflow.ProbeFailureReason.TranscodingRejected(
                    advertised = e.advertised,
                    observed = e.observed,
                )
                Log.w(TAG, "DSD→PCM prewarm: self-witness refused (advertised=${e.advertised}, observed=${e.observed})")
                throw IllegalStateException("DSD→PCM prewarm: ${reason.displayMessage()}")
            } finally {
                openGuard?.unregisterCloseable(networkStream)
            }
            if (httpSource == null) {
                val reason = com.voxmachinaaudio.player.engine.workflow.ProbeFailureReason.NetworkError(
                    java.io.IOException("DSD HTTP stream positioning failed (self-witness transport error)"),
                )
                Log.w(TAG, "DSD→PCM prewarm: failed to position HTTP stream (self-witness transport error)")
                throw IllegalStateException("DSD→PCM prewarm: ${reason.displayMessage()}")
            }
            byteSource = httpSource
        } else {
            // Local path — chooseDsdByteSource is the single source of dispatch truth
            // Routes WVDSD/DST through native bridges;
            // raw DSD/DFF through openDsdByteSource.
            byteSource = com.voxmachinaaudio.player.audio.dsd.DsdStreamUtils.chooseDsdByteSource(
                streamInfo = dsdInfo,
                streamFactory = { appContext.contentResolver.openInputStream(android.net.Uri.parse(request.uriString)) },
                context = appContext,
                uri = android.net.Uri.parse(request.uriString),
            ) ?: throw UnsupportedOperationException("DSD→PCM prewarm: cannot open DSD stream")
        }

        // The decimator target rate is the
        // byte-aligned intermediate, independent of the DAC. If that rate
        // happens to match the session's spec rate (ctx.spec.sampleRateHz,
        // chosen by the classifier via selectPcmFallbackRateHz), admission
        // sees no mismatch and skips the rate-bridging transformation.
        // Otherwise admission inserts it via TransformationFactory
        // at session assembly, bridging intermediate → spec rate.
        //
        // The pure-function selectDsdIntermediateRateHz cannot fail — the
        // classifier is the single point of DSD_NO_FALLBACK_RATE rejection
        // (fires only when the DAC advertises no PCM rates at all). If we
        // reach this point the classifier has already accepted the track.
        val prewarmIntermediateRateHz = RegimeClassifier
            .selectDsdIntermediateRateHz(dsdRate)
        // The byte chain beneath the ONE decimator (the cold start builds the same):
        // clamp at the declared sample count -> canonicalise (MSB-first, DSDIFF channel order applied to the planes).
        // The channel-order permutation lives here, in the byte domain, so a join continues across a
        // bit-order or channel-order change. A Refused DSDIFF order throws before any decimator exists: the byte source
        // is closed here and the prewarm caller falls back to cold start, which surfaces it through humanizeSessionError.
        val canonicalByteSource = try {
            com.voxmachinaaudio.player.audio.transform.canonicalDsdReader(
                com.voxmachinaaudio.player.audio.dsd.clampedAtDeclaredSamples(byteSource, dsdInfo.sampleCountPerChannel),
                dsdInfo.bitOrder,
                dsdInfo.declaredChannelOrder,
            )
        } catch (e: com.voxmachinaaudio.player.audio.transform.DsdiffChannelOrderRefusedException) {
            byteSource.close()
            throw e
        }
        val decimationRatio = dsdInfo.sampleRateHz / prewarmIntermediateRateHz
        val pcmTargetFrames = dsdInfo.sampleCountPerChannel / decimationRatio
        val decimatorFormat = SourceFormat(
            sampleRateHz = prewarmIntermediateRateHz,
            channelCount = canonicalByteSource.channelCount,
            sourceBitDepth = 32,
        )
        val dsdiffOrderWitnessed = dsdInfo.declaredChannelOrder is
            com.voxmachinaaudio.player.audio.transform.DsdiffChannelOrderResolution.Resolved

        // DSD→PCM: classify via DSD preamble so the classifier routes through
        // PcmFallback(the selected intermediate rate) — matching the current session's regime identity.
        // classifyNextTrackRegime builds a PCM SourceFormat (no DSD encoding),
        // which skips the DSD preamble and classifies at the raw DSD sample rate
        // (5.6 MHz for DSD128), causing guaranteed rejection → REGIME_BREAK.
        val nextRegime = (classifyDsdRegime(dsdInfo, dsdRate, wideOutputTargetSnapshot)
            as? RegimeSelection.Selected)?.regime

        // JOIN or LEGACY. The join form is emitted ONLY when a same-format natural drain-swap is possible: this is the
        // prewarm lane (joinPermitted), there is a LIVE engine DSD→PCM pipeline whose join host (exposed by the
        // pipeline - NOT activeDsdStreamInfo) has this track's key, still accepts a continuation (it is open and no
        // no-successor verdict was declared) and whose track has played past the join floor (it is not shorter than its
        // own trim plus a chunk), and the regime does not break. Every other case builds today's legacy payload: a T14 cut
        // (joinPermitted false), a regime break, a short outgoing track, a differing format, a hold already ended. (A skip
        // is a T14 cut or a cold start; an HTTP self-witness failure threw above; a stage-time refusal falls back to
        // this legacy build over the join payload's reader.)
        val joinKey = com.voxmachinaaudio.player.audio.dsd.DsdJoinKey(
            canonicalByteSource.dsdRateHz, canonicalByteSource.channelCount,
        )
        val liveJoin = if (joinPermitted) getActiveDsdPcmPipeline()?.join else null
        val joinable = liveJoin != null &&
            liveJoin.key == joinKey &&
            liveJoin.acceptsContinuation &&
            liveJoin.floorReached &&
            nextRegime != null && nextRegime == getActiveTransportRegime()

        val builtPayload: SessionPayload
        if (joinable) {
            // The first-chunk pre-read of the incoming track happens HERE, on the prewarm's own
            // thread, so the ticket is staged primed and A's producer never reads B before the cross. A content-provider
            // read (SAF, cloud, NAS) can block and its cancel is a no-op. There is NO timeout: the guard's close on a
            // supersede or cancel is the only release, and a read that ignores close can park this prewarm thread. A is
            // still whole (the derived END ends its tail) and B cold-starts. A failed or empty pre-read takes the prewarm's existing fallback: the reader is
            // closed and the build throws, and the caller cold-starts the track.
            val preReadCloser = AutoCloseable { canonicalByteSource.close() }
            openGuard?.registerCloseable(preReadCloser)
            val primedReader = try {
                com.voxmachinaaudio.player.audio.dsd.primedDsdReader(canonicalByteSource)
            } finally {
                openGuard?.unregisterCloseable(preReadCloser)
            }
            if (primedReader == null) {
                Log.w(TAG, "$lane: DSD→PCM prewarm: the join's first-chunk pre-read failed - cold-start fallback")
                canonicalByteSource.close()
                throw IllegalStateException("DSD→PCM prewarm: the first chunk of the next track could not be read")
            }
            builtPayload = SessionPayload.DsdJoinPayload(
                reader = primedReader,
                joinKey = joinKey,
                format = decimatorFormat,
                durationMs = dsdInfo.durationMs,
                targetFrames = pcmTargetFrames,
                dsdiffChannelOrderWitnessed = dsdiffOrderWitnessed,
            )
            Log.i(TAG, "$lane: DSD→PCM join-form payload ${dsdRate.displayName} (${dsdInfo.channelCount}ch) - " +
                "continues the live track's decimator")
        } else {
            // Per-arm latch budget - sibling parity with the PCM prewarm latch in
            // buildPipelineForPrewarm (HTTP DSD prewarm blocks on the same network open inside the first decimator fill).
            builtPayload = buildLegacyDsdPcmPayload(
                reader = canonicalByteSource,
                joinKey = joinKey,
                format = decimatorFormat,
                targetFrames = pcmTargetFrames,
                dsdiffChannelOrderWitnessed = dsdiffOrderWitnessed,
                readyLatchSeconds = PrewarmController.prewarmReadyLatchSecondsFor(request.uriString),
            )
        }

        // Source identity is DSD — the decimator is a processing step, not a source change.
        // Must match buildDsdSourceMeta() for cold-start consistency (charter.§I.1).
        // DSP-forced PCM fallback (any active float-domain DSP on DSD) is handled at
        // session-build time via maybeOverrideDsdSpecForDsp — same output, honest path.
        val dsdSourceMeta = com.voxmachinaaudio.player.audio.diagnostics.SourceMetadataFactory.forDsd(
            dsdRateName = dsdRate.displayName,
            sampleRateHz = dsdInfo.sampleRateHz.toInt(),
            channelCount = dsdInfo.channelCount,
            durationMs = dsdInfo.durationMs,
            envelope = com.voxmachinaaudio.player.audio.dsd.DsdStreamUtils.deriveDsdEnvelope(dsdInfo),
        )
        val fileDurationMs = (pcmTargetFrames * 1000L) / prewarmIntermediateRateHz

        Log.i(TAG, "DSD→PCM prewarm: ${dsdRate.displayName} → ${prewarmIntermediateRateHz}Hz PCM ($pcmTargetFrames frames, buffered)")
        return PrewarmController.PipelineBuildResult(
            payload = builtPayload,
            regime = nextRegime,
            sourceMetadata = dsdSourceMeta,
            wideOutputTargetSnapshot = wideOutputTargetSnapshot,
            targetFrames = pcmTargetFrames,
            fileDurationMs = fileDurationMs,
            resolvedMimeType = request.mimeType,
            digitalVolumeEnabled = dvSnapshot,
        )
    }

    /**
     * Build a DSD StreamPayload from a DSD stream info and content URI.
     *
     * Shared core for both prewarm and cold-start DSD payload construction.
     * Opens the DSD stream, classifies the regime, builds the appropriate
     * payload (DoP or Native), and returns null on PCM fallback or failure.
     *
     * **Decoder-truth-vs-DIDL doctrine:**
     * [DsdStreamInfo.durationMs] (parser-derived from the container header) WINS over
     * [OneFilePlaybackRequest.durationMs] (DIDL hint from the server).
     * The container's own header is the authoritative source for duration; DIDL hints
     * may be inaccurate (rounding, unit conversion errors, server quirks).
     *
     * **URI scheme dispatch:**
     * - `file://`, `content://` → [DsdStreamUtils.openDsdByteSource] via ContentResolver
     *   (existing local path, unchanged).
     * - `http(s)://` → [HttpDsdByteSource.openAndPosition] via [NetworkInputStream.open]
     *   (new network path). Does NOT route through [DsdStreamUtils.openDsdByteSource]
     *   because `streamFactory()!!` is incompatible with typed HTTP failure surfacing.
     *
     * @param uriString Content URI or HTTP(S) URL for the DSD file.
     * @param dsdInfo Parsed DSD stream metadata (parser-derived — authoritative).
     * @param fallbackSampleRateHz Rate for native target frame computation fallback.
     * @param failureSink Where a typed refusal is reported (rate outside the modelled table,
     *   compressed DSD over a network stream, every HTTP open/positioning failure). Required:
     *   the caller owns the signal.
     * @return Payload result, or null if PCM fallback or refusal (a refusal has been reported
     *   through [failureSink]; a PCM fallback has not).
     */
    private fun buildDsdStreamPayload(
        uriString: String,
        dsdInfo: com.voxmachinaaudio.player.audio.dsd.DsdStreamInfo,
        fallbackSampleRateHz: Int,
        // Supersession hook for the blocking HTTP open.
        // Null on lanes without a supersede site (e.g. immediate-cut Phase A).
        openGuard: com.voxmachinaaudio.player.network.stream.NetworkOpenGuard? = null,
        // The calling
        // OneFilePlaybackRequest's sourceServerId, threaded to NetworkInputStream.open
        // on the HTTP arm. Null for local/DLNA tracks.
        serverId: String? = null,
        // The calling
        // OneFilePlaybackRequest's advertised MIME / declared-transcode flag, threaded
        // to NetworkInputStream.open's FidelityWitness legs on the HTTP arm. Defaults
        // leave behavior byte-identical for any caller that omits them.
        advertisedMimeType: String? = null,
        serverDeclaredTranscode: Boolean = false,
        // Where this builder reports a typed refusal (the
        // unmodelled-rate, compressed-over-network, and seven HTTP-failure arms). REQUIRED, no
        // default - every caller names its sink, so no lane can stamp a field it does not own.
        // Cold start passes the cold-start-owned sink ([coldStartFailureSink]); prewarm and
        // immediate-cut (through [buildDsdPrewarmPayload]) pass a CAPTURING sink and refuse by
        // throwing, so a refusal on a lane that is not the current track's cold start can never
        // overwrite what cold start is about to read.
        failureSink: (ProbeFailureReason) -> Unit,
        wideOutputTargetSnapshot: com.voxmachinaaudio.player.common.WideOutputTarget = getWideOutputTargetLive(),
    ): DsdPayloadResult? {
        val dsdRate = dsdInfo.dsdRate ?: run {
            // A recognised DSD container at a rate outside the modelled 64x-2048x table is a typed
            // refusal, never a silent null (the cold door would read a null as a legitimate PCM
            // fallback). Precedent posture: BitPerfectScanner "recognized DSD at an unrecognized
            // rate ... must NOT fall through to FFmpeg".
            Log.w(TAG, "DSD payload: unmodelled DSD rate (${dsdInfo.sampleRateHz} Hz) - refused typed")
            failureSink(
                com.voxmachinaaudio.player.engine.workflow.ProbeFailureReason.UnsupportedContainerVariant(
                    DSD_RATE_UNMODELLED_COPY,
                ),
            )
            return null
        }

        val uri = android.net.Uri.parse(uriString)
        val isHttpUri = uriString.startsWith("http://", ignoreCase = true) ||
            uriString.startsWith("https://", ignoreCase = true)

        // URI scheme dispatch:
        //   http(s) → HttpDsdByteSource direct (typed HTTP failure surfacing).
        //   file/content → chooseDsdByteSource (single source of dispatch truth:
        //     WVDSD via WavpackDecodingDsdByteSource,
        //     raw DSD via openDsdByteSource).
        val dsdByteSource: com.voxmachinaaudio.player.audio.dsd.DsdByteReader = if (isHttpUri) {
            // The HTTP arm constructs HttpDsdByteSource DIRECTLY (no chooseDsdByteSource dispatch),
            // which reads the payload as RAW interleaved DSD bytes. Compressed-DSD
            // variants (DST, WVDSD) require the
            // native decoders chooseDsdByteSource routes to on the local arm —
            // decoders that take a detached FD, which a forward HTTP stream cannot
            // supply. Feeding compressed bytes to the raw reader would be silent
            // corruption; refuse typed, zero I/O, before any open.
            if (dsdInfo.compressionType.trimEnd() != "DSD") {
                Log.w(TAG, "DSD HTTP payload: compressed-DSD variant '${dsdInfo.compressionType.trimEnd()}' has no HTTP decode path — refused typed")
                failureSink(
                    com.voxmachinaaudio.player.engine.workflow.ProbeFailureReason.UnsupportedContainerVariant(
                        "Compressed DSD (${dsdInfo.compressionType.trimEnd()}) over a network stream is not supported — " +
                            "the native decoder requires a local file. A local copy of the file would play.",
                    ),
                )
                return null
            }
            // Every HTTP failure here reports a typed ProbeFailureReason through [failureSink] before
            // returning null (the sink is the CALLER'S - this builder writes no shared field itself).
            // On cold start the sink stamps lastDsdParseFailure, which executeQueueStartTrack checks
            // after this call returns null - if set, the failure is routed through the SKIPPED-ladder
            // (track-local; next track may succeed on a different host or with valid credentials)
            // rather than falling through to the orchestrator + FFmpeg AVIO. If nothing was reported
            // after this returns null, it is a PCM-fallback classification (legitimate orchestrator
            // route to the sovereign decimator).
            val networkOpenOutcome = com.voxmachinaaudio.player.network.stream.NetworkInputStream.open(
                url = uriString,
                client = com.voxmachinaaudio.player.network.VoxNetworkModule.streamingClient,
                publisher = null,
                openGuard = openGuard,
                serverId = serverId,
                advertisedMimeType = advertisedMimeType,
                serverDeclaredTranscode = serverDeclaredTranscode,
            )
            // See witnessSubsonicDownloadCapability's
            // own KDoc. No-op for non-Subsonic-lane / non-downloads-disabled outcomes.
            com.voxmachinaaudio.player.network.subsonic.witnessSubsonicDownloadCapability(
                appContext, serverId, uriString, networkOpenOutcome,
            )
            val networkStream = when (networkOpenOutcome) {
                is com.voxmachinaaudio.player.network.stream.StreamOpenOutcome.Success -> networkOpenOutcome.stream
                is com.voxmachinaaudio.player.network.stream.StreamOpenOutcome.AuthRequired -> {
                    // HTTP 401/407 — typed auth failure, never falls through to FFmpeg.
                    Log.w(TAG, "DSD HTTP payload: auth required (realm=${networkOpenOutcome.realm})")
                    failureSink(com.voxmachinaaudio.player.engine.workflow.ProbeFailureReason.NetworkAuthRequired(networkOpenOutcome.realm))
                    return null
                }
                is com.voxmachinaaudio.player.network.stream.StreamOpenOutcome.Failed -> {
                    // HTTP 4xx/5xx — typed HTTP failure.
                    Log.w(TAG, "DSD HTTP payload: HTTP ${networkOpenOutcome.httpCode} — ${networkOpenOutcome.reason}")
                    failureSink(com.voxmachinaaudio.player.engine.workflow.ProbeFailureReason.NetworkOpenFailed(networkOpenOutcome.httpCode, networkOpenOutcome.reason))
                    return null
                }
                is com.voxmachinaaudio.player.network.stream.StreamOpenOutcome.NetworkError -> {
                    // Transport failure (DNS, TLS, connection refused) — typed NetworkError.
                    Log.w(TAG, "DSD HTTP payload: network error — ${networkOpenOutcome.cause.message}")
                    failureSink(com.voxmachinaaudio.player.engine.workflow.ProbeFailureReason.NetworkError(networkOpenOutcome.cause))
                    return null
                }
                is com.voxmachinaaudio.player.network.stream.StreamOpenOutcome.AuthRejected -> {
                    // A credential was presented and
                    // refused after one refresh-and-retry cycle — reported through
                    // the same failureSink ladder as every other typed
                    // HTTP failure on this arm, whose consumer (this class's
                    // "Queue StartTrack: DSD parse failure" door) already
                    // dispatches .userVisibleCopy() for the EngineError detail —
                    // the auth-fact teaching copy reaches the listener, never
                    // "connection lost."
                    Log.w(TAG, "DSD HTTP payload: authentication rejected (HTTP ${networkOpenOutcome.httpCode})")
                    failureSink(
                        com.voxmachinaaudio.player.engine.workflow.probeFailureReasonForAuthRejected(networkOpenOutcome),
                    )
                    return null
                }
                is com.voxmachinaaudio.player.network.stream.StreamOpenOutcome.TranscodingRefused -> {
                    // The shared FidelityWitness
                    // oracle refused a witnessed server-side transform for this DSD
                    // render connection — reported through the same failureSink
                    // (on cold start, the track-local SKIPPED-ladder) as every other typed
                    // HTTP failure on this arm.
                    Log.w(TAG, "DSD HTTP payload: transcoding refused (advertised=${networkOpenOutcome.advertised}, observed=${networkOpenOutcome.observed})")
                    failureSink(
                        com.voxmachinaaudio.player.engine.workflow.ProbeFailureReason.TranscodingRejected(
                            advertised = networkOpenOutcome.advertised,
                            observed = networkOpenOutcome.observed,
                        ),
                    )
                    return null
                }
            }
            // Register the render stream's blocking forward
            // self-witness read with the SAME openGuard that covered its open() —
            // a supersede/cancel arriving during this window closes the stream
            // promptly (< 1s) instead of parking until the readTimeout floor. See
            // NetworkOpenGuard KDoc "Post-open closeable extension."
            openGuard?.registerCloseable(networkStream)
            val source = try {
                com.voxmachinaaudio.player.audio.dsd.HttpDsdByteSource.openAndPosition(
                    networkStream = networkStream,
                    streamInfo = dsdInfo,
                )
            } catch (e: com.voxmachinaaudio.player.audio.dsd.DsdSelfWitnessRefusedException) {
                // Read-from-zero self-witness
                // refused this DSD render connection — its own delivered bytes did
                // not conform to the DSD container the track advertised. Reported
                // through the same failureSink (on cold start, the track-local
                // SKIPPED-ladder) as every other typed HTTP failure on this arm.
                Log.w(TAG, "DSD HTTP payload: self-witness refused (advertised=${e.advertised}, observed=${e.observed})")
                failureSink(
                    com.voxmachinaaudio.player.engine.workflow.ProbeFailureReason.TranscodingRejected(
                        advertised = e.advertised,
                        observed = e.observed,
                    ),
                )
                return null
            } finally {
                openGuard?.unregisterCloseable(networkStream)
            }
            if (source == null) {
                // openAndPosition failure (transport error during the forward
                // self-witness read). Typed as NetworkError so it surfaces an honest
                // message and does not fall through to FFmpeg.
                Log.w(TAG, "DSD HTTP payload: failed to position stream (self-witness transport error)")
                failureSink(
                    com.voxmachinaaudio.player.engine.workflow.ProbeFailureReason.NetworkError(
                        java.io.IOException("DSD HTTP stream positioning failed (self-witness transport error)"),
                    ),
                )
                return null
            }
            source
        } else {
            val localSource = com.voxmachinaaudio.player.audio.dsd.DsdStreamUtils.chooseDsdByteSource(
                streamInfo = dsdInfo,
                streamFactory = { appContext.contentResolver.openInputStream(uri) },
                context = appContext,
                uri = uri,
            )
            if (localSource == null) {
                Log.w(TAG, "DSD payload: stream open/skip failed")
                return null
            }
            localSource
        }

        // Classify to determine DoP vs Native vs PCM fallback (structural only —
        // DSP-forced fallback is handled at session-build via maybeOverrideDsdSpecForDsp).
        val classification = classifyDsdRegime(dsdInfo, dsdRate, wideOutputTargetSnapshot)

        val payloadFormat = (classification as? RegimeSelection.Selected)?.regime?.payloadFormat
        val payload: SessionPayload.StreamPayload? = when (payloadFormat) {
            com.voxmachinaaudio.player.audio.PayloadFormat.DOP_24 ->
                SessionPayload.DopPayload(dsdByteSource, dsdInfo, dsdRate)
            com.voxmachinaaudio.player.audio.PayloadFormat.DSD_RAW ->
                SessionPayload.NativePayload(dsdByteSource, dsdInfo, dsdRate)
            else -> {
                // DSD-only path; new PCM tokens (`S16_IN_S24_3LE`, `S16_IN_4BYTE_SUBSLOT`) are
                // provably unreachable here because `payloadFormat` derives from `classifyDsdRegime`
                // which only produces `DSD_RAW` / `DOP_24` / null; `else` semantics are correct
                // (PCM tokens cannot reach this site).
                dsdByteSource.close()
                null
            }
        }

        if (payload == null) return null

        val targetFrames = when (payloadFormat) {
            com.voxmachinaaudio.player.audio.PayloadFormat.DOP_24 ->
                dsdInfo.sampleCountPerChannel / 16
            com.voxmachinaaudio.player.audio.PayloadFormat.DSD_RAW -> {
                val nativeRate = (classification as? RegimeSelection.Selected)?.regime?.sampleRateHz
                    ?: fallbackSampleRateHz
                val decimation = (dsdInfo.sampleRateHz / nativeRate).toInt()
                dsdInfo.sampleCountPerChannel / decimation
            }
            else ->
                // DSD-only path; new PCM tokens (`S16_IN_S24_3LE`, `S16_IN_4BYTE_SUBSLOT`) are
                // provably unreachable here because `payloadFormat` derives from `classifyDsdRegime`
                // which only produces `DSD_RAW` / `DOP_24` / null; `else` semantics are correct
                // (PCM tokens cannot reach this site).
                0
        }

        val sourceMeta = com.voxmachinaaudio.player.audio.diagnostics.SourceMetadataFactory.forDsd(
            dsdRateName = dsdRate.displayName,
            sampleRateHz = dsdInfo.sampleRateHz.toInt(),
            channelCount = dsdInfo.channelCount,
            durationMs = dsdInfo.durationMs,
            envelope = com.voxmachinaaudio.player.audio.dsd.DsdStreamUtils.deriveDsdEnvelope(dsdInfo),
        )

        return DsdPayloadResult(payload, targetFrames, dsdInfo.durationMs, sourceMeta)
    }

    /**
     * Classify a DSD source with full engine context.
     *
     * Pure structural classification — DSP state is NOT a parameter here.
     * Float-domain fallback (DVC, convolver) is resolved at session-build
     * time via [maybeOverrideDsdSpecForDsp] per charter.§I.2.
     */
    private fun classifyDsdRegime(
        dsdInfo: com.voxmachinaaudio.player.audio.dsd.DsdStreamInfo,
        dsdRate: com.voxmachinaaudio.player.audio.dsd.DsdRate,
        wideOutputTargetSnapshot: com.voxmachinaaudio.player.common.WideOutputTarget = getWideOutputTargetLive(),
        // The scan-time baseline: the Wide Auto pair a DSD source is converted to PCM at. The scan-time
        // spec, never the per-track override spec. Null (no spec) leaves a DSD track under Wide refused WIDE_NO_PCM_OUTPUT.
        scanBaselineRateHz: Int? = getCurrentSpec()?.sampleRateHz,
    ): RegimeSelection {
        val quirkProfile = getCurrentScannerResult()?.quirkProfile
            ?: com.voxmachinaaudio.player.audio.device.DeviceQuirkRegistry.DEFAULT
        val sourceFormat = SourceFormat(
            sampleRateHz = dsdInfo.sampleRateHz.toInt(),
            channelCount = dsdInfo.channelCount,
            sourceBitDepth = 1,
            encoding = com.voxmachinaaudio.player.audio.source.SourceEncoding.DSD,
            dsdRateMultiplier = dsdRate.multiplier,
        )
        return RegimeClassifier.classify(
            wideOutputTarget = wideOutputTargetSnapshot,
            refusedRatesHz = getProvisionalRejectedRates(),
            scanBaselineRateHz = scanBaselineRateHz,
            profiles = getCurrentProfiles(),
            requestedSampleRateHz = dsdInfo.sampleRateHz.toInt(),
            requestedChannelCount = dsdInfo.channelCount,
            policy = getActiveFidelityPolicy(),
            quirkProfile = quirkProfile,
            sourceFormat = sourceFormat,
            codecClass = null,
            dacDsdProfile = getCurrentDsdProfile(),
            dsdOverride = getDsdTransportOverrideLive(),
        )
    }

    /**
     * The shape of the playing session as the integer prewarm admission needs it, derived from facts that exist the moment the session is installed (never from a value the
     * session publishes later in `start()`), and failing CLOSED:
     *  - NOT_INTEGER_OR_NONE is decided POSITIVELY: there is no active integer swappable (the installer clears the
     *    previous domain's swappables, so a float, DSD, modulated or absent session leaves it null).
     *  - MONO_DUPE: the swappable's current raw source is mono and the wire (the active session spec) is stereo.
     *  - STEREO_INTEGER: every other integer session, including one whose wire is not yet known. It denies a mono
     *    next track on a stereo spec, which is the safe side.
     */
    private fun activeIntegerShape(): ActiveIntegerShape {
        val swappable = getActiveSwappableByteSource() ?: return ActiveIntegerShape.NOT_INTEGER_OR_NONE
        val wireChannels = getActiveSessionSpec()?.channelCount
        return if (wireChannels != null && monoDupeFanOut(swappable.channelCount, wireChannels)) {
            ActiveIntegerShape.MONO_DUPE
        } else {
            ActiveIntegerShape.STEREO_INTEGER
        }
    }

    /**
     * May the next track's integer pipeline be prewarmed for [spec]? The rule is the shared core
     * ([integerBypassEligible]) under the ACTIVE policy; the swap concern stays in [prewarmAdmits]
     * (STEREO_INTEGER + mono next is DENIED, MONO_DUPE + stereo next is DENIED,
     * MONO_DUPE or NOT_INTEGER_OR_NONE + mono next is ADMITTED).
     *
     * @param digitalVolumeEnabled Snapshot of DV truth for this handoff.
     *   DV does not block integer bypass (integer bypass + DVC is lawful via the
     *   post-reservoir ApplyGain stage in usb_iso_transport.cpp) — kept in the signature to support
     *   future per-DV-state prewarm policy.
     */
    private fun canPrewarmIntegerBypass(
        sourceMeta: SourceMetadata,
        spec: StreamSpec,
        @Suppress("UNUSED_PARAMETER") digitalVolumeEnabled: Boolean,
    ): Boolean = prewarmAdmits(
        eligible = integerBypassEligible(getActiveFidelityPolicy(), sourceMeta, spec),
        activeShape = activeIntegerShape(),
        sourceChannelCount = sourceMeta.channelCount,
        specChannelCount = spec.channelCount,
    )

    /**
     * Build an integer bypass pipeline for prewarm.
     *
     * Opens a new integer decoder (FLAC or FFmpeg), wraps in [BufferedByteSourcePipeline],
     * starts the producer thread, and waits for the ready latch.
     *
     * @return The byte pipeline, or null if the integer source cannot be built.
     */
    private fun tryBuildIntegerPipelineForPrewarm(
        request: OneFilePlaybackRequest,
        sourceMeta: SourceMetadata,
        prewarmResolvedMime: String? = null,
        // Supersession hook for the blocking HTTP open.
        openGuard: com.voxmachinaaudio.player.network.stream.NetworkOpenGuard? = null,
    ): BufferedByteSourcePipeline.Pipeline? {
        // Reset the decoder-path
        // carry field at entry — a null return from this function must leave no
        // stale decoder-path truth for a later, unrelated prewarm consume to read
        // (mirrors prewarmSourceMetadata's own null-on-cold-start convention).
        prewarmIntegerDecoderPath = null

        // HTTP URI scheme dispatch.
        // FfmpegIntegerPcmSource is FD-only and throws on http(s):// — route HTTP URIs
        // to HttpIntegerStreamSource (AVIO-backed integer path) instead.
        val isHttpUri = request.uriString.startsWith("http://", ignoreCase = true) ||
            request.uriString.startsWith("https://", ignoreCase = true)

        if (isHttpUri) {
            val networkModule = (appContext.applicationContext
                as? com.voxmachinaaudio.player.VoxMachinaApplication)?.networkModule
            if (networkModule == null) {
                Log.w(TAG, "Integer prewarm refused: Application context not configured for network streaming")
                return null
            }

            // The request is already in scope — sourceServerId
            // threads straight through.
            val networkOpenOutcome = com.voxmachinaaudio.player.network.stream.NetworkInputStream.open(
                url = request.uriString,
                client = com.voxmachinaaudio.player.network.VoxNetworkModule.streamingClient,
                publisher = null,
                openGuard = openGuard,
                serverId = request.sourceServerId,
                // The request is
                // already in scope for the SAME reason sourceServerId threads through.
                advertisedMimeType = request.mimeType,
                serverDeclaredTranscode = request.serverDeclaredTranscode,
            )
            // See witnessSubsonicDownloadCapability's
            // own KDoc. No-op for non-Subsonic-lane / non-downloads-disabled outcomes.
            com.voxmachinaaudio.player.network.subsonic.witnessSubsonicDownloadCapability(
                appContext, request.sourceServerId, request.uriString, networkOpenOutcome,
            )
            val networkStream = when (networkOpenOutcome) {
                is com.voxmachinaaudio.player.network.stream.StreamOpenOutcome.Success ->
                    networkOpenOutcome.stream
                is com.voxmachinaaudio.player.network.stream.StreamOpenOutcome.AuthRequired -> {
                    Log.w(TAG, "Integer prewarm: auth required for network integer source")
                    return null
                }
                is com.voxmachinaaudio.player.network.stream.StreamOpenOutcome.Failed -> {
                    Log.w(TAG, "Integer prewarm: HTTP ${networkOpenOutcome.httpCode} — ${networkOpenOutcome.reason}")
                    return null
                }
                is com.voxmachinaaudio.player.network.stream.StreamOpenOutcome.NetworkError -> {
                    Log.w(TAG, "Integer prewarm: network error — ${networkOpenOutcome.cause.message}")
                    return null
                }
                is com.voxmachinaaudio.player.network.stream.StreamOpenOutcome.AuthRejected -> {
                    // Sealed-exhaustiveness arm. This is
                    // a background prewarm attempt — `return null` falls through to
                    // the cold-start path, whose own independent open() surfaces the
                    // typed auth-fact copy; no direct user-facing dispatch belongs
                    // at this attempt site (mirrors every sibling arm above).
                    Log.w(TAG, "Integer prewarm: authentication rejected (HTTP ${networkOpenOutcome.httpCode})")
                    return null
                }
                is com.voxmachinaaudio.player.network.stream.StreamOpenOutcome.TranscodingRefused -> {
                    // FidelityWitness refused a
                    // witnessed server-side transform for this integer render connection.
                    Log.w(TAG, "Integer prewarm: transcoding refused (advertised=${networkOpenOutcome.advertised}, observed=${networkOpenOutcome.observed})")
                    return null
                }
            }

            // libFLAC-first, ffmpeg-fallback
            // integer-bypass open, mirroring SessionCreationDispatcher.tryBuildIntegerSession's
            // identical HTTP branch via the shared helper (anti-triplication).
            val routeResult = com.voxmachinaaudio.player.engine.workflow.NetworkIntegerStreamRouting
                .openHttpIntegerStreamWithFlacFallback(
                    networkStream = networkStream,
                    registry = networkModule.streamHandleRegistry,
                    routingMimeType = request.mimeType ?: networkStream.observedContentType,
                    logTag = TAG,
                    openGuard = openGuard,
                    reopenNetworkStream = {
                        // serverDeclaredTranscode is NOT
                        // threaded on this reopen — provably-unreachable-divergent, mirroring
                        // the float lane's identical reopen
                        // (AndroidPlaybackSourceResolver.openNetworkPipeline's own libFLAC-
                        // fallback reopen, same omission, same reasoning).
                        // FidelityWitness.declaredTranscodeRefusal already ran once, upstream of
                        // this whole HTTP integer-bypass attempt (before the FIRST open, above,
                        // and before tryBuildIntegerPipelineForPrewarm is even entered — see
                        // ServerDeclaredTranscodeThreadingSourceGrepTest's documented single-
                        // consultation shape for the upstream call); a server-declared transcode
                        // is refused there and this reopen is never reached. Re-threading it here
                        // would be a redundant re-consultation of an oracle already consulted for
                        // the identical request, not a coverage gap.
                        // Both lanes land at "the reopen never sees a live declared-
                        // transcode," but by DIFFERENT mechanisms. THIS (integer) lane's is a
                        // genuine refusal-precedes-reopen guarantee — the in-function primary
                        // open above threads serverDeclaredTranscode and `return null`s on
                        // TranscodingRefused before this reopen closure is ever reachable. The
                        // FLOAT lane's is trivial by contrast: AndroidPlaybackSourceResolver.
                        // openNetworkPipeline's primary open never threads the flag from that
                        // call site at all — it is gated further upstream, at
                        // OneFilePlaybackOrchestrator.probe. Do not read the two comments as
                        // proof of one shared mechanism.
                        val reopenOutcome = com.voxmachinaaudio.player.network.stream.NetworkInputStream.open(
                            url = request.uriString,
                            client = com.voxmachinaaudio.player.network.VoxNetworkModule.streamingClient,
                            publisher = null,
                            openGuard = openGuard,
                            serverId = request.sourceServerId,
                            advertisedMimeType = request.mimeType,
                        )
                        com.voxmachinaaudio.player.network.subsonic.witnessSubsonicDownloadCapability(
                            appContext, request.sourceServerId, request.uriString, reopenOutcome,
                        )
                        when (reopenOutcome) {
                            is com.voxmachinaaudio.player.network.stream.StreamOpenOutcome.Success ->
                                reopenOutcome.stream
                            is com.voxmachinaaudio.player.network.stream.StreamOpenOutcome.AuthRequired -> {
                                Log.w(TAG, "Integer prewarm: reopen auth required for network integer fallback")
                                null
                            }
                            is com.voxmachinaaudio.player.network.stream.StreamOpenOutcome.Failed -> {
                                Log.w(TAG, "Integer prewarm: reopen HTTP ${reopenOutcome.httpCode} — ${reopenOutcome.reason}")
                                null
                            }
                            is com.voxmachinaaudio.player.network.stream.StreamOpenOutcome.NetworkError -> {
                                Log.w(TAG, "Integer prewarm: reopen network error — ${reopenOutcome.cause.message}")
                                null
                            }
                            is com.voxmachinaaudio.player.network.stream.StreamOpenOutcome.AuthRejected -> {
                                // Sealed-exhaustiveness arm —
                                // see the primary open's identical arm above.
                                Log.w(TAG, "Integer prewarm: reopen authentication rejected (HTTP ${reopenOutcome.httpCode})")
                                null
                            }
                            is com.voxmachinaaudio.player.network.stream.StreamOpenOutcome.TranscodingRefused -> {
                                Log.w(TAG, "Integer prewarm: reopen transcoding refused (advertised=${reopenOutcome.advertised}, observed=${reopenOutcome.observed})")
                                null
                            }
                        }
                    },
                ) ?: run {
                Log.w(TAG, "Integer prewarm network source open failed (both decoders)")
                return null
            }
            val integerSource: SeekablePcmByteSource = routeResult.source
            // Stamp the ACTUAL decoder built, consumed by
            // SessionCreationDispatcher.tryBuildIntegerSessionFromPrewarm at adoption.
            prewarmIntegerDecoderPath = if (routeResult.usedLibFlac) {
                DecoderPath.SOFTWARE_FLAC
            } else {
                DecoderPath.SOFTWARE_FFMPEG
            }

            // Decode-truth self-witness:
            // This render site bypasses the resolver entirely (the
            // whole point of "integer bypass"), so it never reaches
            // AndroidPlaybackSourceResolver's Steps 6-bis/6-ter. Parametric reuse of
            // the SAME comparators against decode truth already available locally
            // post-open — mirroring the resolver's shape, not reimplementing it.
            // A contradiction refuses via THIS site's existing termination idiom
            // (Log + return null, the same shape the TranscodingRefused branch above
            // already uses) — the caller falls through to a cold
            // build via the float/resolver path, whose own fresh open is
            // independently self-witnessed on ITS OWN connection (self-witnessing
            // holds one layer up, never inherited from this prewarm attempt).
            val advertisedMime = request.mimeType
            if (advertisedMime != null &&
                com.voxmachinaaudio.player.audio.source.network.TranscodingDetector
                    .decodedCodecContradictsAdvertised(advertisedMime, routeResult.codecName)
            ) {
                Log.w(TAG, "Integer prewarm: decode-truth witness refused — advertised=$advertisedMime decoded=${routeResult.codecName}")
                integerSource.close()
                prewarmIntegerDecoderPath = null
                return null
            }
            // The decoded-DSD backstop (charter.XI.1, the byte-honest path or no path), the
            // mirror of the resolver's Step 6-bis-D. If the decoder says DSD, refuse - outside
            // the advertised-MIME gate above, so that a stream with no advertisement is still
            // caught. Defence in depth, UNREACHABLE today: the native eligibility gate admits
            // only integer sample formats (ffmpeg_decoder_wrapper.cpp:1956-1973) and
            // HttpIntegerStreamSource.open throws when the source is not integer-eligible,
            // while the DSD decoders output float - so no decoded-DSD stream reaches this
            // arm. Kept so a future widening of the gate cannot admit one silently.
            // Same termination idiom as the comparator above.
            if (com.voxmachinaaudio.player.audio.dsd.DsdCodecNames.isDsdCodec(routeResult.codecName)) {
                Log.w(TAG, "Integer prewarm: decoded-DSD backstop refused — decoded=${routeResult.codecName}")
                integerSource.close()
                prewarmIntegerDecoderPath = null
                return null
            }
            if (com.voxmachinaaudio.player.audio.source.network.TranscodingDetector
                    .advertisedFormatContradictsDecoded(
                        advertisedBitDepth = request.advertisedBitDepth,
                        advertisedSamplingRate = request.advertisedSamplingRate,
                        decodedBitDepth = integerSource.bitDepth,
                        decodedSampleRateHz = integerSource.sampleRateHz,
                    )
            ) {
                Log.w(TAG, "Integer prewarm: advertised bit-depth/rate witness refused — " +
                    "advertised=${request.advertisedBitDepth}-bit/${request.advertisedSamplingRate}Hz " +
                    "decoded=${integerSource.bitDepth}-bit/${integerSource.sampleRateHz}Hz")
                integerSource.close()
                prewarmIntegerDecoderPath = null
                return null
            }
            // Corroboration-weighted witness:
            // A lone single-dimension contradiction admits but
            // is inscribed, never swallowed.
            com.voxmachinaaudio.player.audio.source.network.TranscodingDetector
                .advertisedFormatLoneMismatch(
                    advertisedBitDepth = request.advertisedBitDepth,
                    advertisedSamplingRate = request.advertisedSamplingRate,
                    decodedBitDepth = integerSource.bitDepth,
                    decodedSampleRateHz = integerSource.sampleRateHz,
                )?.let { lone ->
                    Log.w(TAG, "Integer prewarm: lone numeric attestation contradiction — $lone")
                }

            val byteFormat = SourceFormat(
                sampleRateHz = integerSource.sampleRateHz,
                channelCount = integerSource.channelCount,
                sourceBitDepth = integerSource.bitDepth,
                description = request.displayName,
            )
            val bytePipeline = BufferedByteSourcePipeline.wrap(
                upstream = integerSource,
                format = byteFormat,
                threadName = "integer-prewarm-producer",
            )

            bytePipeline.producerThread.start()
            val ready = bytePipeline.readyLatch.await(2, java.util.concurrent.TimeUnit.SECONDS)
            if (!ready) {
                Log.w(TAG, "Integer prewarm (HTTP) producer latch timed out")
                bytePipeline.stopAndJoin()
                // B10: producer's finally block closes upstream (integer decoder).
                prewarmIntegerDecoderPath = null
                return null
            }

            return bytePipeline
        }

        // Use the prewarm orchestrator's resolved MIME (next track's truth),
        // NOT lastResolvedMimeType (current track's stale truth).
        val resolvedMime = prewarmResolvedMime ?: request.mimeType
        val decoderPath = when {
            resolvedMime == "audio/flac" || resolvedMime == "audio/x-flac" -> DecoderPath.SOFTWARE_FLAC
            resolvedMime != null -> DecoderPath.SOFTWARE_FFMPEG
            request.displayName.endsWith(".flac", ignoreCase = true) -> DecoderPath.SOFTWARE_FLAC
            else -> DecoderPath.SOFTWARE_FFMPEG
        }

        val integerSource: SeekablePcmByteSource
        try {
            integerSource = when (decoderPath) {
                DecoderPath.SOFTWARE_FLAC -> {
                    FlacIntegerPcmSource(appContext, android.net.Uri.parse(request.uriString), request.displayName)
                        .also { it.open() }
                }
                DecoderPath.SOFTWARE_FFMPEG,
                DecoderPath.DSD_DSF_PARSER,
                DecoderPath.DSD_DFF_PARSER -> {
                    FfmpegIntegerPcmSource(appContext, android.net.Uri.parse(request.uriString), request.displayName)
                        .also { it.open() }
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Integer prewarm source open failed: ${e.message}")
            return null
        }
        // Local-file branch: decoderPath IS the decoder actually built (the `when`
        // above dispatches on this same value) — stamped for consistency with the
        // HTTP branch's contract, though existingMeta.decoderPath already agreed
        // with it (both derive from the same resolvedMime).
        prewarmIntegerDecoderPath = decoderPath

        val byteFormat = SourceFormat(
            sampleRateHz = integerSource.sampleRateHz,
            channelCount = integerSource.channelCount,
            sourceBitDepth = integerSource.bitDepth,
            description = request.displayName,
        )
        val bytePipeline = BufferedByteSourcePipeline.wrap(
            upstream = integerSource,
            format = byteFormat,
            threadName = "integer-prewarm-producer",
        )

        bytePipeline.producerThread.start()
        val ready = bytePipeline.readyLatch.await(2, java.util.concurrent.TimeUnit.SECONDS)
        if (!ready) {
            Log.w(TAG, "Integer prewarm producer latch timed out")
            bytePipeline.stopAndJoin()
            // B10: producer's finally block closes upstream (integer decoder).
            prewarmIntegerDecoderPath = null
            return null
        }

        return bytePipeline
    }

    /**
     * Session-scoped QEB field reset, called from [cleanupCrossComponentFields]
     * lambda (IO, SLM finally block).
     *
     * [queueLock] serializes epoch, count and deque compound operations with cancellation,
     * placement/rollback and audible-boundary removal. A concurrent collection alone cannot
     * make an epoch check followed by decrement atomic. Seed, network and display work stays
     * outside that short ledger critical section.
     *
     * Also clears the §TR6(a) post-callback trampoline slot ([pendingPostCallbackCommands])
     * for defensive hygiene on session teardown.
     */
    internal fun resetSessionScopedFields() {
        synchronized(queueLock) {
            queueCoordinator.integerBypassActive = false
            pendingTransitions.clear()
            pendingTransitionCount.set(0)
            audibleFromUnpushed = null
            clearWithdrawnCommitLocked()
            cancellationEpoch.incrementAndGet()
        }
        // As in cancelSpeculation: the ledger is zeroed, so the controller's window closes and the
        // displayed (heard) state collapses to live. No DAC dispatch here.
        onNormalizationBoundaryCleared?.invoke()
        // These @Volatile fields are safe to write outside queueLock — they are
        // not read by any path that holds queueLock.
        lastResolvedMimeType = null
        prewarmSourceMetadata = null
        prewarmIntegerDecoderPath = null
        prewarmTargetFrames = 0
        prewarmFileDurationMs = null
        activePrewarmedPayload.getAndSet(null)?.release()
        prewarmController?.consume()
        // §TR6(a) trampoline slot — defensive clear on session teardown.
        pendingPostCallbackCommands = null
    }

    internal fun cleanupQueue() {
        queueStartTrackJob?.cancel()
        queueStartTrackJob = null
        // Teardown unblocks any in-flight network opens
        // directly (Job.cancel() cannot interrupt a blocking Call.execute()).
        startTrackOpenGuard?.cancel()
        startTrackOpenGuard = null
        // queue.TR7: cancel any in-flight Phase A ImmediateCutSwap build coroutine.
        // Phase B (NonCancellable) is unaffected — it runs to its terminal branch.
        activeBuildJob?.cancel()
        activeBuildJob = null
        prewarmContextJob?.cancel()
        prewarmJob?.cancel()
        prewarmOpenGuard?.cancel()
        prewarmOpenGuard = null
        prewarmController?.cancel()
        prewarmController = null
        // Strand-close belt: mirror collector is dead, write false explicitly.
        _isPrewarmActive.value = false
        // Pipelines FIRST, the prewarmed payload after: a payload released while a producer still runs
        // closes the reader under it, and a closed reader returns 0 bytes without being exhausted, so
        // the producer spins on its 1 ms retry until the stop lands. Stopping first leaves nothing to spin.
        getActiveByteSessionPipeline()?.stopAndJoin()
        setActiveByteSessionPipeline(null)
        stopPendingStagedDsdPipeline()
        getActiveDsdPipeline()?.stopAndJoin()
        setActiveDsdPipeline(null)
        getActiveDsdPcmPipeline()?.stopAndJoin()
        setActiveDsdPcmPipeline(null)
        getPendingDsdPcmPipeline()?.stopAndJoin()
        setPendingDsdPcmPipeline(null)
        activePrewarmedPayload.getAndSet(null)?.release()
        queueCoordinator.integerBypassActive = false
        setPendingDvSnapshot(null)  // Prevent stale DV leaking to next unrelated session
        queueMode = false
        // Terminal reset — intentionally violates monotonicity by design.
        // Known-benign: a concurrent Phase B IO continuation may call updateAndGet after
        // cleanupQueue returns, leaving the field at a non-(-1L) value until scope
        // cancellation. No control path reads queueSessionGeneration after cleanupQueue
        // completes, so the transient non-(-1L) state is not observable.
        queueSessionGeneration.set(-1L)
    }

    /**
     * Classify what transport regime a track would need based on its source metadata.
     *
     * Policy-aware — mirrors the real session path, every policy by a full re-classify from source truth
     * (the same inputs as [executeQueueStartTrack]'s per-track re-classify: policy, the requested rate, source
     * format, codec class). Returns null if the track is rejected under the current policy (forces REGIME_BREAK).
     * - WIDE: the requested rate is the scan-time baseline, from which the classifier resolves the Wide pair; a
     *   PCM source reaches the same pair as any other, so consecutive Wide tracks classify to the same regime.
     * - SOURCE_MATCHING / BIT_PERFECT: the requested rate follows [computeRateSwitchMode].
     */
    private fun classifyNextTrackRegime(
        sourceMeta: SourceMetadata,
        digitalVolumeEnabled: Boolean,
        wideOutputTargetSnapshot: com.voxmachinaaudio.player.common.WideOutputTarget = getWideOutputTargetLive(),
    ): TransportRegime? {
        // Universal Prewarm fix: WIDE must still classify (not return activeTransportRegime blindly) so the
        // coordinator sees the regime the next track will really have, and REGIME_BREAK where it differs (the payload
        // format and depth follow the source). Under WIDE we classify with the scan-time rate (the classifier resolves
        // the Wide pair from it) and still evaluate the source format to get the correct payloadFormat.

        // All policies: per-track re-classify from source truth.
        // WIDE uses scan-time rate (no rate switching); SOURCE_MATCHING/BIT_PERFECT may switch.
        val quirkProfile = getCurrentScannerResult()?.quirkProfile
            ?: com.voxmachinaaudio.player.audio.device.DeviceQuirkRegistry.DEFAULT
        val scanRate = getCurrentSpec()?.sampleRateHz ?: return null

        // The same rule as executeQueueStartTrack's re-classify (regime identity), because it is the same function.
        val requested = requestedRateFor(getActiveFidelityPolicy(), sourceMeta.sampleRateHz, scanRate) {
            SessionCreationDispatcher.computeRateSwitchMode(
                quirkProfile, getCurrentScannerResult(),
                sourceMeta.sampleRateHz, scanRate,
                getProvisionalRejectedRates(),
            )
        }
        val requestedRate = requested.rateHz
        val prewarmRateSwitchMode = requested.rateSwitchMode

        val sourceFormat = SourceFormat(
            sampleRateHz = sourceMeta.sampleRateHz,
            channelCount = sourceMeta.channelCount,
            sourceBitDepth = sourceMeta.bitDepth ?: 16,
        )

        // classifyNextTrackRegime receives SourceMetadata (PCM contract) — DSD takes
        // a separate prewarm path (buildDsdPrewarmPayload) and never calls this fn.
        val classification = RegimeClassifier.classify(
            wideOutputTarget = wideOutputTargetSnapshot,
            refusedRatesHz = getProvisionalRejectedRates(),
            scanBaselineRateHz = scanRate,
            profiles = getCurrentProfiles(),
            requestedSampleRateHz = requestedRate,
            requestedChannelCount = sourceMeta.channelCount,
            policy = getActiveFidelityPolicy(),
            quirkProfile = quirkProfile,
            sourceFormat = sourceFormat,
            codecClass = sourceMeta.codecClass,
            dacDsdProfile = getCurrentDsdProfile(),
            dsdOverride = getDsdTransportOverrideLive(),
            modulatedTargetRate = getModulatedTargetDsdRateEffective(sourceMeta.sampleRateHz),
        )

        val result = when (classification) {
            is RegimeSelection.Selected -> classification.regime
            is RegimeSelection.Rejected -> null
        }
        Log.i(TAG, "classifyNextTrackRegime: policy=${getActiveFidelityPolicy()} " +
            "requestedRate=$requestedRate scanRate=$scanRate sourceRate=${sourceMeta.sampleRateHz} " +
            "rateSwitchMode=$prewarmRateSwitchMode bitDepth=${sourceMeta.bitDepth} " +
            "provisionalRejected=${getProvisionalRejectedRates()} " +
            "regime=$result")
        return result
    }

    /**
     * Synchronous DSD header probe - the LOCAL arm that [tryParseDsdHeaderSuspending]
     * delegates to.
     *
     * **HTTP denial.** HTTP/HTTPS URIs short-circuit to null here; network DSD is
     * witnessed only through [tryParseDsdHeaderSuspending] (the suspend pre-fetch,
     * [openHttpDsdHeaderStream]), which the cold-start, immediate-cut AND prewarm paths
     * all call.
     *
     * No [lastDsdParseFailure] write on the HTTP gate — this is a deliberate denial,
     * not a parse error.
     *
     * **Witness law:** delegates to top-level [parseDsdHeader],
     * which carries the full label-witness + magic-sniff doctrine (including the
     * wvpk arm). DST-compressed DFF detection at the local-file
     * layer is handled by the top-level probe's downstream parsers as today.
     *
     * @param openStream Test seam — see top-level [parseDsdHeader].
     * @param openSize DSDIFF Counted String seam — see top-level [parseDsdHeader].
     * @param ensureActive Cancellation checkpoint — see top-level [parseDsdHeader].
     * @param rethrowStructuralReject Opt-in typed refusal — see top-level [parseDsdHeader] Default `false` is byte-identical.
     */
    internal fun tryParseDsdHeader(
        uriString: String,
        displayName: String,
        mimeType: String? = null,
        openStream: (String) -> java.io.InputStream? = { s -> appContext.contentResolver.openInputStream(android.net.Uri.parse(s)) },
        // -1L on any failure / non-regular FD; consumed by the unknown-size carve-out.
        openSize: (String) -> Long = { s ->
            try {
                appContext.contentResolver.openFileDescriptor(android.net.Uri.parse(s), "r")?.use { it.statSize } ?: -1L
            } catch (_: java.io.FileNotFoundException) { -1L
            } catch (_: SecurityException) { -1L }
        },
        ensureActive: () -> Unit = {},
        rethrowStructuralReject: Boolean = false,
    ): com.voxmachinaaudio.player.audio.dsd.DsdStreamInfo? {
        val scheme = uriString.substringBefore(':').lowercase()
        if (scheme == "http" || scheme == "https") {
            // D6-C: this synchronous arm never reaches the network; HTTP DSD is witnessed only
            // through tryParseDsdHeaderSuspending. No lastDsdParseFailure write - a deliberate
            // gate, not a parse error.
            return null
        }
        return com.voxmachinaaudio.player.audio.dsd.parseDsdHeader(
            uriString = uriString,
            displayName = displayName,
            mimeType = mimeType,
            openStream = openStream,
            openSize = openSize,
            ensureActive = ensureActive,
            rethrowStructuralReject = rethrowStructuralReject,
        )
    }

    /**
     * Suspend DSD header probe. HTTP-aware via [openHttpDsdHeaderStream].
     * Used by the cold-start probes in [executeQueueStartTrack] and, through
     * [probeDsdHeaderOrRefuse], by the prewarm and immediate-cut builders.
     *
     * **Suspend wrapper.** The wvpk arm extends through
     * this path naturally: no filter is applied to the pre-fetched bytes; top-level
     * [parseDsdHeader] routes DSF / DFF / wvpk by magic + label witnesses.
     *
     * **Sole HTTP-DSD entry point.** All network-DSD detection flows here.
     * Non-HTTP schemes delegate to the synchronous [tryParseDsdHeader].
     *
     * **Typed failures.** Failure modes from [openHttpDsdHeaderStream]
     * ([HttpDsdHeaderResult.Failure]) are reported through [failureSink] before the
     * null return — on the cold-start default the sink stamps [lastDsdParseFailure],
     * which [executeQueueStartTrack] reads to distinguish "not DSD" from "DSD but
     * terminal failure."
     *
     * (1) Provenance: the HTTP arm passes
     * `trustPositiveLabels = false` — a server's claimed MIME never suppresses the byte
     * sniff. (2) Shared seam: BOTH arms opt in to the probe's typed structural
     * reject and report it as [ProbeFailureReason.UnsupportedContainerVariant] through
     * the sink. (3) Sink: [failureSink] `null` (default) = cold-start-owned — the
     * stale stamp is cleared at the top of EVERY scheme and failures are stamped via the
     * guarded writer; a non-null sink = the caller owns the signal and this function
     * touches neither the clear nor the stamp (prewarm and immediate-cut pass a
     * capturing sink and refuse by throwing — at the PROBE STAGE those lanes write
     * nothing shared, so a prewarm racing the current track's cold start cannot overwrite
     * the stamp cold start is about to read; the payload stage is the same - see
     * [buildDsdPrewarmPayload] and the [lastDsdParseFailure] writer list).
     */
    internal suspend fun tryParseDsdHeaderSuspending(
        uriString: String,
        displayName: String,
        mimeType: String? = null,
        // Supersession hook for the header probe's blocking HTTP open: this open sits EARLIER in the cold-start
        // chain than the payload/probe opens.
        openGuard: com.voxmachinaaudio.player.network.stream.NetworkOpenGuard? = null,
        // The calling
        // OneFilePlaybackRequest's sourceServerId, threaded to NetworkInputStream.open
        // for the header probe. Null for local/DLNA tracks.
        serverId: String? = null,
        // Where a probe failure is reported.
        // null (default) = cold-start-owned: clear + guarded stamp of [lastDsdParseFailure].
        failureSink: ((ProbeFailureReason) -> Unit)? = null,
    ): com.voxmachinaaudio.player.audio.dsd.DsdStreamInfo? {
        val sink: (ProbeFailureReason) -> Unit = if (failureSink == null) {
            // Clear stale failure signal from a prior track — for EVERY scheme:
            // a stale stamp left by a failed network track must never misroute the next
            // local track through the failure door.
            recordDsdParseFailure(null, openGuard)
            coldStartFailureSink(openGuard)
        } else {
            failureSink
        }
        val scheme = uriString.substringBefore(':').lowercase()
        if (scheme != "http" && scheme != "https") {
            // The wrapper builds its own cancellation checkpoint from the caller's Job
            // (never runBlocking — the Job must be the suspend caller's own).
            val localJob = kotlinx.coroutines.currentCoroutineContext()[kotlinx.coroutines.Job]
            return try {
                tryParseDsdHeader(
                    uriString,
                    displayName,
                    mimeType,
                    ensureActive = { localJob?.ensureActive() },
                    rethrowStructuralReject = true,
                )
            } catch (e: com.voxmachinaaudio.player.audio.dsd.DsdStructuralRejectException) {
                // A local .dsf/.dff the in-house parser structurally refused is
                // a typed refusal, never a silent null that FFmpeg's magic-only probe then
                // decodes. The diagnostic text stays in the log; the listener copy is plain.
                Log.w(TAG, "Local DSD container structurally refused for $displayName: ${e.message}")
                sink(
                    com.voxmachinaaudio.player.engine.workflow.ProbeFailureReason.UnsupportedContainerVariant(
                        DSD_CONTAINER_REFUSED_COPY,
                    ),
                )
                null
            }
        }
        return try {
            when (val result = openHttpDsdHeaderStream(uriString, openGuard, serverId)) {
                is HttpDsdHeaderResult.Failure -> {
                    sink(result.reason)
                    Log.w(TAG, "DSD HTTP header open failed for $displayName: ${result.reason.displayMessage()}")
                    null
                }
                is HttpDsdHeaderResult.Success -> {
                    val bytes = result.bytes
                    // Capture the suspend caller's Job once for the cancellation lambda
                    // (mirrors buildPipelineForImmediateCut at QEB:~2942). The lambda
                    // contract requires throwing on cancellation; Job.ensureActive() does.
                    val parseJob = kotlinx.coroutines.currentCoroutineContext()[kotlinx.coroutines.Job]
                    // D5: hand pre-fetched bytes to the unified top-level probe. No filter on
                    // pre-fetch — wvpk magic routes through [WavpackHeaderProbe.parseFromStream]
                    // inside [parseDsdHeader]. DSF / DFF route through their parsers.
                    com.voxmachinaaudio.player.audio.dsd.parseDsdHeader(
                        uriString = uriString,
                        displayName = displayName,
                        mimeType = mimeType,
                        openStream = { java.io.ByteArrayInputStream(bytes) },
                        ensureActive = { parseJob?.ensureActive() },
                        // The label here is a
                        // server's unauthenticated claim - it must never suppress the
                        // byte sniff. The SOLE override site; every local
                        // caller keeps the default.
                        trustPositiveLabels = false,
                        // Opt in so a structural reject reaches the landing pad
                        // below instead of dying silently inside the probe's own catch.
                        rethrowStructuralReject = true,
                        // The DFF arm classifies via the forward-minimal locateDataChunk walk.
                        // parse()'s data-chunk arm skips the whole audio payload and
                        // EOFs inside this ≤512-byte capture for any real .dff, so the default
                        // route cannot classify DFF over HTTP. Local/DSF/wvpk paths untouched.
                        // (Strategy lambda, the SOLE override of
                        // parseDsdHeader's default full-parse route.)
                        dffClassify = { s ->
                            com.voxmachinaaudio.player.audio.dsd.DffContainerParser
                                .locateDataChunk(s).toStreamInfo()
                        },
                    )
                }
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            // Cancellation must propagate — never silently swallow into typed failure.
            throw e
        } catch (e: com.voxmachinaaudio.player.audio.dsd.DsdStructuralRejectException) {
            // On the network lane, a DSD container the in-house
            // parser structurally refused after recognising its magic is a typed refusal,
            // never a silent null that FFmpeg's magic-only probe then decodes. The
            // diagnostic text stays in the log; the listener copy is plain and lane-neutral
            // (the same constant the local arm stamps).
            Log.w(TAG, "Network DSD container structurally refused for $displayName: ${e.message}")
            sink(
                com.voxmachinaaudio.player.engine.workflow.ProbeFailureReason.UnsupportedContainerVariant(
                    DSD_CONTAINER_REFUSED_COPY,
                ),
            )
            null
        } catch (e: Exception) {
            // Defensive backstop, NOT a parse-layer arm. No parse exception reaches here:
            // parseDsdHeader catches every non-cancellation, non-structural exception
            // itself and returns null (DsdHeaderProbe), and openHttpDsdHeaderStream returns
            // a typed Failure for every open/read outcome (its IO exceptions are caught
            // inside it). This arm is reached only by a non-parse runtime fault escaping the
            // header open or read path, and it fails CLOSED: the refusal is REPORTED through
            // the sink as a typed container refusal (diag.P4) so the terminal ERROR path
            // surfaces a real cause rather than an empty signal. The exception's own text
            // reaches only the log — the listener copy is the reviewed constant, never
            // `e.message`.
            // A short or negative DSDIFF property size is raised typed at the parser,
            // so it is refused above rather than swallowed to a plain null.
            Log.w(TAG, "DSD header parse failed for $displayName (HTTP): ${e.message}")
            sink(
                com.voxmachinaaudio.player.engine.workflow.ProbeFailureReason.UnsupportedContainerVariant(
                    DSD_CONTAINER_REFUSED_COPY,
                ),
            )
            null
        }
    }


    /**
     * Open an HTTP/HTTPS URL, read up to 512 bytes for DSD header parsing, and close
     * the connection immediately.
     *
     * Uses [NetworkInputStream.open] (not a raw OkHttp call) — preserves
     * the SSRF/auth/cancellation/diagnostics parity.
     *
     * **Cancellation registration**: two mechanisms, split by phase. The blocking OPEN
     * (`Call.execute()` inside [NetworkInputStream.open]) runs BEFORE the
     * `suspendCancellableCoroutine` block and is NOT covered by it — it is covered
     * by [openGuard] (supersession cancels the in-flight call directly). The
     * blocking READ loop is wrapped in `suspendCancellableCoroutine`, whose
     * `invokeOnCancellation` registers [NetworkInputStream.close] (= OkHttp
     * `Call.cancel`) so coroutine cancellation unblocks read() within OkHttp's
     * cancellable window (< 10 ms) rather than the 30 s readTimeout floor. The
     * pre-flight [scope.isActive] check is retained as an early abort gate before
     * any network I/O (mirrors NetworkLibrarySource). Runs the
     * blocking I/O on the caller's thread ([Dispatchers.IO] at every call site).
     */
    private suspend fun openHttpDsdHeaderStream(
        uriString: String,
        openGuard: com.voxmachinaaudio.player.network.stream.NetworkOpenGuard? = null,
        // Threaded from
        // tryParseDsdHeaderSuspending's caller. Null for local/DLNA tracks.
        serverId: String? = null,
    ): HttpDsdHeaderResult {
        // Cancellation pre-flight: if the coordinator scope is already cancelled, abort
        // before issuing any network request.
        if (!scope.isActive) {
            return HttpDsdHeaderResult.Failure(
                com.voxmachinaaudio.player.engine.workflow.ProbeFailureReason.NetworkError(
                    java.io.IOException("Coordinator scope cancelled before DSD header fetch"),
                ),
            )
        }

        // Open via NetworkInputStream.open (reuses the SSRF/auth/diagnostic surface).
        val outcome = com.voxmachinaaudio.player.network.stream.NetworkInputStream.open(
            url = uriString,
            client = com.voxmachinaaudio.player.network.VoxNetworkModule.streamingClient,
            publisher = null,
            openGuard = openGuard,
            serverId = serverId,
        )

        // See witnessSubsonicDownloadCapability's
        // own KDoc. No-op for non-Subsonic-lane / non-downloads-disabled
        // outcomes. Note: this probe deliberately omits advertisedMimeType
        // (see this function's own KDoc), so the envelope-shaped-Content-Type
        // adjudication leg cannot fire here — only the explicit-HTTP-403 leg
        // is reachable at this specific door (named residual;
        // see the KDoc in SubsonicDownloadWitnessSink.kt).
        com.voxmachinaaudio.player.network.subsonic.witnessSubsonicDownloadCapability(
            appContext, serverId, uriString, outcome,
        )

        val networkStream = when (outcome) {
            is com.voxmachinaaudio.player.network.stream.StreamOpenOutcome.Success -> outcome.stream
            is com.voxmachinaaudio.player.network.stream.StreamOpenOutcome.AuthRequired ->
                return HttpDsdHeaderResult.Failure(
                    com.voxmachinaaudio.player.engine.workflow.ProbeFailureReason.NetworkAuthRequired(outcome.realm),
                )
            is com.voxmachinaaudio.player.network.stream.StreamOpenOutcome.Failed ->
                return HttpDsdHeaderResult.Failure(
                    com.voxmachinaaudio.player.engine.workflow.ProbeFailureReason.NetworkOpenFailed(outcome.httpCode, outcome.reason),
                )
            is com.voxmachinaaudio.player.network.stream.StreamOpenOutcome.NetworkError ->
                return HttpDsdHeaderResult.Failure(
                    com.voxmachinaaudio.player.engine.workflow.ProbeFailureReason.NetworkError(outcome.cause),
                )
            is com.voxmachinaaudio.player.network.stream.StreamOpenOutcome.AuthRejected ->
                // The 512-byte DSD header probe lane —
                // routed through the same lastDsdParseFailure ladder as every
                // other typed failure this function's caller records, whose
                // consumer already dispatches .userVisibleCopy().
                return HttpDsdHeaderResult.Failure(
                    com.voxmachinaaudio.player.engine.workflow.probeFailureReasonForAuthRejected(outcome),
                )
            is com.voxmachinaaudio.player.network.stream.StreamOpenOutcome.TranscodingRefused ->
                // This
                // call site is the discard-only 512-byte DSD header probe, which
                // never feeds a decoder and carries no witness obligation — this
                // open() call deliberately does NOT thread advertisedMimeType/
                // serverDeclaredTranscode (both stay at their false/null defaults),
                // so FidelityWitness never returns a refusal here. This branch exists
                // only for StreamOpenOutcome's sealed-class exhaustiveness; it is
                // structurally unreachable by construction, not merely by observation.
                return HttpDsdHeaderResult.Failure(
                    com.voxmachinaaudio.player.engine.workflow.ProbeFailureReason.TranscodingRejected(
                        advertised = outcome.advertised,
                        observed = outcome.observed,
                    ),
                )
        }

        // Cancellation registration:
        // suspendCancellableCoroutine wraps the blocking read loop. invokeOnCancellation
        // fires immediately when the coroutine is cancelled (on the cancelling thread,
        // before the coroutine body returns) — this is the correct public API for
        // registering cleanup on blocking I/O. When invoked, it calls
        // NetworkInputStream.close() → OkHttp Call.cancel() → unblocks read() within
        // OkHttp's cancellable window (< 10 ms), vs. the 30 s readTimeout floor.
        // The blocking read loop runs on the caller's thread (Dispatchers.IO at every
        // call site). The finally{} closes on normal completion; invokeOnCancellation
        // closes on cancellation. Double-close is safe (NetworkInputStream.close()
        // is idempotent per NetworkInputStream.kt:920).
        return suspendCancellableCoroutine { cont ->
            cont.invokeOnCancellation { networkStream.close() }
            val result = try {
                val buf = ByteArray(512)
                var totalRead = 0
                while (totalRead < buf.size) {
                    val n = networkStream.read(buf, totalRead, buf.size - totalRead)
                    if (n < 0) break
                    totalRead += n
                }
                HttpDsdHeaderResult.Success(buf.copyOf(totalRead))
            } catch (e: java.io.IOException) {
                // Expected on cancellation: Call.cancel() causes read() to throw IOException.
                // Also handles genuine network errors during read.
                Log.w(TAG, "DSD HTTP header read IOException for $uriString: ${e.message}")
                HttpDsdHeaderResult.Failure(
                    com.voxmachinaaudio.player.engine.workflow.ProbeFailureReason.NetworkError(e),
                )
            } finally {
                // Close on normal completion, exception, or cancellation. The
                // `invokeOnCancellation` callback above also closes the stream on the
                // cancelling thread; double-close is idempotent per
                // NetworkInputStream.close() contract (NetworkInputStream.kt:920).
                networkStream.close()
            }
            // Resume only if still active; cancellation path was already handled above
            // via invokeOnCancellation + IOException propagation.
            if (cont.isActive) cont.resume(result) { /* cancellation during resume is safe; invokeOnCancellation already handled it */ }
        }
    }

    /** Typed result from [openHttpDsdHeaderStream]. */
    private sealed class HttpDsdHeaderResult {
        data class Success(val bytes: ByteArray) : HttpDsdHeaderResult()
        data class Failure(val reason: com.voxmachinaaudio.player.engine.workflow.ProbeFailureReason) : HttpDsdHeaderResult()
    }


    /**
     * Start (or restart) queue playback. Cancels any prior prewarm machinery,
     * writes [_isPrewarmActive] `false` to close the strand window (symmetric
     * with [cleanupQueue]), then constructs a new [PrewarmController] and
     * launches its mirror collector.
     *
     * When [cutsOverOnTap] holds (see it for the terms) the pick is a T14 emitter like a
     * skip. After the stamp clear and before the teardown it captures the sounding track ([audibleTrack]),
     * decides the skip fade for the new list's target ([skipFadeAtTap], before [cancelSpeculation] per §SC16), cancels
     * speculation, stamps ([stampSkipFade]) and withdraws the old queue's staged swap and DSD pipeline
     * ([withdrawStagedSwapForPick]); it dispatches `PlayQueue(continuous = true, fromOverride = sounding)`. Nothing is
     * published at the tap (display parity with a skip): the screen keeps the old queue until the cut lands.
     * The claimed staged pipeline is stopped in a `finally` that opens before the claim, so any throw after the claim
     * still stops it; on the normal path the blocking stop runs after the dispatch (the latch is set by then). Otherwise
     * the entry is exactly the cold start it was: no cancel, no stamp, no withdrawal.
     *
     * After the dispatch, a start whose list is [shuffled], or made while shuffle is ON, asks for the upcoming part to
     * be arranged by tempo ([askBeatOrder]). [keepOrder] restarts the queue's own tracks: entry ids stand, the order
     * stands except for the start entry ([QueueManager.resumeAt]), and nothing is asked.
     */
    fun startQueuePlayback(
        tracks: List<OneFilePlaybackRequest>,
        startIndex: Int = 0,
        shuffled: Boolean = false,
        keepOrder: Boolean = false,
    ) {
        // Cancel any in-flight file probe/pipeline — queue mode supersedes.
        // (filePrepJob cancellation handled by PlaybackEngine shell)

        // A fresh queue never inherits a tap's skip-fade decision (a continuous pick may re-stamp it just below).
        tappedSkip.set(null)

        // The single cut-over decision, read once at the tap.
        val continuous = cutsOverOnTap(tracks.isNotEmpty())
        var soundingAtTap: OneFilePlaybackRequest? = null
        var claimedStagedDsd: com.voxmachinaaudio.player.audio.dsd.BufferedDsdByteSourcePipeline.Pipeline? = null
        if (continuous) {
            soundingAtTap = audibleTrack()  // before the cancel, which clears the commit window
            // The list is non-empty here; the clamp is loadTracks' own.
            val skipFade = skipFadeAtTap { tracks[startIndex.coerceIn(tracks.indices)] }
            cancelSpeculation()  // §SC16
            stampSkipFade(skipFade)
        }

        // Display parity: the try opens before the claim, so a throw anywhere between the claim and
        // the dispatch still stops the claimed pipeline; the blocking stop runs after the dispatch, so the latch is set first.
        try {
            if (continuous) claimedStagedDsd = withdrawStagedSwapForPick()

            // Clear stale recovery state from a prior failed recovery or detach.
            // Prevents Trigger C from overriding a manual track start, and prevents
            // a stale deferred seek from applying to the wrong track.
            // tryRecovery() re-stages both immediately after if this is a recovery call.
            setRecoveryBookmark(null)
            setPendingRecoverySeekMs(null)


            // Clean up any prior prewarm state (recovery re-entry, or fresh start after error)
            prewarmContextJob?.cancel()
            prewarmJob?.cancel()
            // Unblock any in-flight prewarm open immediately.
            prewarmOpenGuard?.cancel()
            prewarmController?.cancel()
            // Close the strand window: the old mirror collector is dead (its scope was
            // cancelled above), so the bridge value retains whatever the old collector
            // last wrote. Write false explicitly — symmetric with cleanupQueue().
            _isPrewarmActive.value = false
            activePrewarmedPayload.getAndSet(null)?.release()

            queueMode = true

            val controller = PrewarmController(
                pipelineBuilder = { request, openGuard -> buildPipelineForPrewarm(request, openGuard) },
                currentGeneration = queueCoordinator.currentGeneration,
            )
            prewarmController = controller
            prewarmContextJob = scope.launch {
                launch {
                    // A fresh controller's StateFlow opens at Idle, and
                    // handlePrewarmUpdated answers Idle with a PublishSnapshot - which, at a pick's tap, would publish the
                    // NEW queue inside the pick's window. The leading Idle is dropped for a pick only (the coordinator's
                    // own context is already Idle after handlePlayQueue's cancelPrewarm); a later Idle passes through.
                    // A non-pick start keeps the leading Idle exactly as before.
                    val updates = if (continuous) {
                        controller.context.dropWhile { it == PrewarmContext.Idle }
                    } else {
                        controller.context
                    }
                    updates.collect { ctx ->
                        dispatchQueueEvent(QueueEvent.PrewarmUpdated(ctx))
                    }
                }
                launch {
                    controller.isPrewarmActive.collect { active ->
                        _isPrewarmActive.value = active
                    }
                }
            }

            dispatchQueueEvent(
                QueueEvent.PlayQueue(tracks, startIndex, continuous, fromOverride = soundingAtTap, keepOrder = keepOrder),
            )
        } finally {
            claimedStagedDsd?.stopAndJoin()
        }
        if (!keepOrder) askBeatOrder(shuffled)
    }

    /**
     * The single cut-over decision (the removal entries reuse it; no second copy). True only
     * when the list is non-empty ([tracksNonEmpty]), the active session is a [PacedStreamingSession], the active
     * policy is WIDE, no structural latch is set ([PlaybackQueueCoordinator.structuralConfigStale]) and the session is
     * not paused. Every term is read once, on the caller's thread; a false term gives the cold path.
     */
    private fun cutsOverOnTap(tracksNonEmpty: Boolean): Boolean {
        if (!tracksNonEmpty) return false
        val session = getActiveSession() as? PacedStreamingSession ?: return false
        return getActiveFidelityPolicy() == FidelityPolicy.WIDE &&
            !queueCoordinator.structuralConfigStale &&
            !session.isPauseRequested
    }


    /**
     * The tap's decision, stamped with what it was decided for: the skip-fade length [frames] (output frames), the tap
     * target's id and the [cancellationEpoch] the tap's own [cancelSpeculation] left. The T14 enqueue honours it only
     * for a cut to the same target in the same epoch ([takeTappedSkipFadeFrames]). It is single-use: the first T14
     * enqueue that reads it consumes it (honoured only for the stamped target in the stamped epoch on a float payload),
     * and [startQueuePlayback] clears it on entry (a continuous pick then re-stamps its own decision), so a decision never carries past the cut it was made for.
     */
    private class TappedSkip(
        val frames: Long, val targetUri: String?, val epoch: Int, val commits: Long, val beats: SkipBeatRead?,
    )

    /** The stamp as read for the cut the enqueue just built; written and read under [commitGuardLock] in one hold, never carried across cuts. */
    private var cutSkipFadeFrames = 0L

    /** The honoured stamp's [TappedSkip.commits], set with [cutSkipFadeFrames] and read back with it; meaningless while that is 0. */
    private var cutSkipCommits = 0L

    private val tappedSkip = java.util.concurrent.atomic.AtomicReference<TappedSkip?>(null)

    /**
     * Decide the skip fade at the tap, BEFORE [cancelSpeculation] (which zeroes the transition ledger this reads). The
     * skip fade reaches only an eligible config (Wide, float, RESERVOIR, S > 0: [PassageConfig.skipEligible], so off Wide
     * nothing else is read), with no transition pending and the host IDLE with its segment (the two-branch limit).
     * Sf = min(S*R, dA/2, dB/2) over the audible track's and the tap target's declared durations in output frames; an
     * unknown duration, or an Sf under the 20 ms floor, gives 0. The pacing thread re-validates the rest when it applies the fade.
     * [target] names the track the tap selects; it is evaluated only when everything else passes.
     */
    private fun skipFadeAtTap(target: () -> OneFilePlaybackRequest?): SkipDecision? {
        val session = getActiveSession() as? PacedStreamingSession ?: return null
        val config = session.passageConfig
        if (!config.skipEligible) return null
        if (!session.skipFadeReady) return null
        val rate = session.outputRateHz
        // The ledger and the commit count are read in the same hold as the queue (a drain-swap commit advances the pointer
        // and bumps the count under this lock), so the decision is one coherent view, and the pacing thread can
        // tell a commit that landed after it.
        // An immediate cut not yet applied means the queue no longer names the track in the ring: no beat match then.
        // Only a beat match asks, so with no grid resolver the coordinator is not read.
        var cutPending = false
        val (from, to, pendingAndCommits) = synchronized(queueLock) {
            cutPending = resolveTempoGridLive != null && queueCoordinator.isImmediateCutPending
            Triple(queueManager.currentTrack(), target(), pendingTransitionCount.get() to session.drainCommits.get())
        }
        if (pendingAndCommits.first != 0) return null
        val dA = from?.let { declaredFramesOf(it, rate) } ?: return null
        val dB = to?.let { declaredFramesOf(it, rate) } ?: return null
        val sf = minOf(config.skipSeconds.toLong() * rate, dA / 2, dB / 2)
        if (sf < session.skipFadeFloorFrames) return null
        val beats = if (cutPending) null else readSkipBeats(from!!, to!!)
        return SkipDecision(sf, to!!.uriString, pendingAndCommits.second, beats)
    }

    // What one tap decided: the skip fade's length, the track it was decided for, the commit count read with the queue
    // and the read of the two tracks' beats.
    private class SkipDecision(val frames: Long, val targetUri: String?, val commits: Long, val beats: SkipBeatRead?)

    // One tap's read of the two beat grids. [match] stays null until both are read, and for good if either is missing.
    private class SkipBeatRead {
        @Volatile var match: SkipMatch? = null
        @Volatile var finished = false // set after [match]; a finished read with no match lacks a grid
    }

    /** The read of the honoured stamp, taken by [takeTappedSkipFadeFrames] as far as it had got; never awaited. */
    private var cutSkipMatch: SkipMatch? = null

    private fun readSkipBeats(from: OneFilePlaybackRequest, to: OneFilePlaybackRequest): SkipBeatRead? {
        val resolve = resolveTempoGridLive ?: return null
        if (!from.isLibrarySong() || !to.isLibrarySong()) return null
        val source = prewarmSourceMetadata ?: diagnosticsPublisher.diagnostics.value.source
        // Native FLAC, DSD, and PCM in a WAV container seek to the exact sample. The metadata names no container for
        // PCM, so WAV is told by the track's MIME type.
        val exactSeek = source != null && (
            source.decoderPath == DecoderPath.SOFTWARE_FLAC || source.decoderPath == DecoderPath.DSD_DSF_PARSER ||
                source.decoderPath == DecoderPath.DSD_DFF_PARSER ||
                (from.mimeType in WAV_MIME_TYPES && source.codec == "PCM")
            )
        val read = SkipBeatRead()
        scope.launch(Dispatchers.IO) {
            val a = resolve(from.id)
            val b = resolve(to.id)
            if (a != null && b != null) {
                read.match = SkipMatch(a, b.head, exactSeek) { diagnosticsPublisher.updatePassageStretch(it) }
            }
            read.finished = true
        }
        return read
    }

    /** Stamp the tap's decision after the tap's [cancelSpeculation], with the epoch that call left. Nothing is written for none. */
    private fun stampSkipFade(decided: SkipDecision?) {
        if (decided != null) {
            tappedSkip.set(TappedSkip(decided.frames, decided.targetUri, cancellationEpoch.get(), decided.commits, decided.beats))
        }
    }

    /**
     * The T14 enqueue's read of the tap's decision: honoured only for a cut to the stamped target in the stamped epoch,
     * on a float payload; anything else reads 0. Every read consumes the stamp, honoured or not, so a later non-skip
     * cut to the same target in the same epoch cannot replay it.
     */
    private fun takeTappedSkipFadeFrames(payload: SessionPayload, toUri: String?): Long {
        cutSkipMatch = null
        val t = tappedSkip.getAndSet(null) ?: return 0L
        if (t.targetUri != toUri || t.epoch != cancellationEpoch.get()) return 0L
        // A join form is never a cut payload (the cut lane builds none): it carries no skip fade.
        if (payload !is SessionPayload.FloatPayload && payload !is SessionPayload.DsdPcmFloatPayload) return 0L
        cutSkipCommits = t.commits
        t.beats?.let { read ->
            val finished = read.finished
            cutSkipMatch = read.match
            if (!finished && cutSkipMatch == null) Log.i(TAG, "skip beats not read by the cut")
        }
        return t.frames
    }

    fun skipNext() {
        if (!queueMode) return
        val skipFade = skipFadeAtTap { queueManager.nextTrack() }
        cancelSpeculation()  // §SC16
        stampSkipFade(skipFade)
        dispatchQueueEvent(QueueEvent.SkipNext)
    }

    fun skipPrevious(elapsedMs: Long = 0L) {
        if (!queueMode) return
        val skipFade = skipFadeAtTap {
            if (elapsedMs > QueueManager.PREVIOUS_TRACK_THRESHOLD_MS) queueManager.currentTrack()
            else queueManager.previousTrack() ?: queueManager.currentTrack()
        }
        cancelSpeculation()  // §SC16
        stampSkipFade(skipFade)
        dispatchQueueEvent(QueueEvent.SkipPrevious(elapsedMs))
    }

    fun setRepeatMode(mode: RepeatMode) {
        if (!queueMode) return
        dispatchQueueEvent(QueueEvent.SetRepeatMode(mode))
    }

    /** Also acts with no session running (after a stop, or a return to USB) while the queue holds tracks. */
    fun setShuffleMode(mode: ShuffleMode) {
        if (!queueMode && !(usbOwnsOutputLive() && synchronized(queueLock) { queueManager.currentTrack() } != null)) return
        val turnsOn = mode == ShuffleMode.ON && synchronized(queueLock) { queueManager.shuffleMode } != ShuffleMode.ON
        dispatchQueueEvent(QueueEvent.SetShuffleMode(mode))
        if (turnsOn) askBeatOrder()
    }

    /** Append tracks to end of current queue. */
    fun appendToQueue(tracks: List<OneFilePlaybackRequest>) {
        if (!queueMode) return
        dispatchQueueEvent(QueueEvent.AppendTracks(tracks))
    }

    /** Insert tracks after currently playing track. */
    fun playNext(tracks: List<OneFilePlaybackRequest>) {
        if (!queueMode) return
        dispatchQueueEvent(QueueEvent.InsertAfterCurrent(tracks))
    }

    /** Jump to a specific track by raw queue index. Queue browser UI.
     *  Whether [cancelSpeculation] returned the
     *  pointer rides on the jump, so a tap on the sounding track inside a commit window restarts it. */
    fun jumpToQueueIndex(rawIndex: Int) {
        if (!queueMode) return
        // Ahead of the tap's side effects below. cancelSpeculation bumps cancellationEpoch, which gates the
        // pick's skip-fade stamp (takeTappedSkipFadeFrames) and the drain-swap staging, and clears the commit-window
        // ledger; a rail tap on the old queue must not do that to a pending pick (the T14 cut itself is fenced by the
        // generation). The same guard as dispatchQueueEvent's, asked with a probe of the event.
        if (dropsStaleRailEvent(QueueEvent.JumpTo(rawIndex, false))) return
        val skipFade = skipFadeAtTap {
            val tracks = queueManager.snapshot().tracks
            if (tracks.isEmpty()) null else tracks[rawIndex.coerceIn(tracks.indices)]
        }
        val pointerReturned = cancelSpeculation()
        stampSkipFade(skipFade)
        dispatchQueueEvent(QueueEvent.JumpTo(rawIndex, pointerReturned))
    }

    /** Remove a track by raw queue index. Queue browser UI.
     *  Inside a commit window, the committed track's removal is carried out at its
     *  audible boundary ([removeCommittedCurrentLocked]); both removals route there.
     *  Outside a window, a removal of the current track on a queue that keeps a track
     *  cuts over under [cutsOverOnTap] ([removeCurrentOrEdit]); every other removal is today's dispatch. */
    fun removeFromQueue(rawIndex: Int) {
        if (!queueMode) return
        removeCurrentOrEdit(
            probe = QueueEvent.RemoveTrack(rawIndex),
            resolveRaw = { rawIndex },
            eventFor = { continuous -> QueueEvent.RemoveTrack(rawIndex, continuous) },
        )
    }

    /** Remove a track by stable entry id (identity-targeted). Queue rail swipe-delete.
     *  The same cut-over as [removeFromQueue]; the id
     *  is resolved to a raw index under [queueLock] ([removeCurrentOrEdit]) and the event carries the id. */
    fun removeFromQueueByEntryId(entryId: Long) {
        if (!queueMode) return
        removeCurrentOrEdit(
            probe = QueueEvent.RemoveTrackByEntryId(entryId),
            resolveRaw = { queueManager.rawIndexOfEntryId(entryId) },
            eventFor = { continuous -> QueueEvent.RemoveTrackByEntryId(entryId, continuous) },
        )
    }

    /**
     * The one body of both remove entries. Asks the stale-rail guard first,
     * ahead of any tap side effect: a removal in a pending cut's window must not run [cancelSpeculation]. Then, in ONE
     * [queueLock] hold, decides the cut-over: [resolveRaw] names the entry's raw index, it is the current one, the queue
     * keeps a track (size > 1; removing the only track stops the queue as today, with no cancel and no stamp), no
     * commit window is open ([pendingTransitionCount] 0 and no [audibleFromLocked], so
     * [removeCommittedCurrentLocked] still sees its ledger), and the fade's target is read: the track
     * [QueueManager.removeTrack] will make current (the raw next, or the previous when the last raw entry goes).
     * [cutsOverOnTap] is asked outside the hold (it reads the session and policy and takes no queue lock; no lock-order
     * hazard either way). When continuous it runs the tap trio ([skipFadeAtTap] before [cancelSpeculation], §SC16, then
     * [stampSkipFade]), withdraws the staged swap and staged DSD pipeline as a pair ([withdrawStagedSwapForPick]) and
     * dispatches the event with `continuous = true`, stopping the claimed pipeline in a `finally` after the dispatch, as
     * [startQueuePlayback]. That withdrawal is the only one: [applyEditLocked] withdraws only when the generation did
     * not move, and a current removal bumps it. Otherwise it dispatches exactly today's event.
     */
    private fun removeCurrentOrEdit(
        probe: QueueEvent,
        resolveRaw: () -> Int,
        eventFor: (continuous: Boolean) -> QueueEvent,
    ) {
        if (dropsStaleRailEvent(probe)) return
        val target = synchronized(queueLock) {
            val raw = resolveRaw()
            val snap = queueManager.snapshot()
            val tracks = snap.tracks
            if (raw < 0 || raw != snap.currentIndex || tracks.size < 2 ||
                pendingTransitionCount.get() != 0 || audibleFromLocked() != null
            ) {
                null
            } else {
                tracks[if (raw + 1 < tracks.size) raw + 1 else raw - 1]
            }
        }
        if (target == null || !cutsOverOnTap(true)) {
            dispatchQueueEvent(eventFor(false))
            return
        }
        val skipFade = skipFadeAtTap { target }
        cancelSpeculation()  // §SC16
        stampSkipFade(skipFade)
        var claimedStagedDsd: com.voxmachinaaudio.player.audio.dsd.BufferedDsdByteSourcePipeline.Pipeline? = null
        try {
            claimedStagedDsd = withdrawStagedSwapForPick()
            dispatchQueueEvent(eventFor(true))
        } finally {
            claimedStagedDsd?.stopAndJoin()
        }
    }

    /**
     * Move a track by DISPLAY indices. Queue rail reorder.
     *
     * No generation change. Caller must have verified the prewarm
     * gate is closed before dispatching ([PlaybackViewModel.queueReorderEnabled]).
     */
    fun moveQueueEntry(fromDisplay: Int, toDisplay: Int) {
        if (!queueMode) return
        dispatchQueueEvent(QueueEvent.MoveTrack(fromDisplay, toDisplay))
    }

    fun stopQueuePlayback() {
        setRecoveryBookmark(null)  // User-initiated — no recovery
        setPendingRecoverySeekMs(null)
        cancelSpeculation()  // §SC16

        dispatchQueueEvent(QueueEvent.Stop)
        cleanupQueue()
    }


    fun shutdown() {
        // No cleanupQueue() here: PlaybackEngine.shutdown()
        // already calls cleanupQueue() at step 1 before executeInvalidateSession().
        // Calling it again here would race with SLM's async cleanupSessionState on IO.
        // Scope cancellation is sufficient for shutdown.
        scope.coroutineContext[kotlinx.coroutines.Job]?.cancel()
    }
}

/**
 * The commit-time audible-from decision, pure. A drain-swap commit records its
 * `fromTrack` (with that track's entry id at dispatch) as the audible track of its commit window whenever it has one,
 * under every fidelity policy and on every payload (PCM, byte, DoP, native DSD, modulated DSD); a Passage's commit is
 * one such commit. Null only when the commit names no `fromTrack`. The commit callback calls it and records the result
 * in the hold that advances the pointer ([QueueEventBridge] `commitCallback`).
 */
internal fun audibleFromAtCommit(
    fromTrack: OneFilePlaybackRequest?,
    fromEntryId: Long?,
): QueueEventBridge.AudibleFrom? = fromTrack?.let { QueueEventBridge.AudibleFrom(it, fromEntryId) }

/**
 * The halt copy for a run of `MODULATED_DSD` refusals. It must
 * keep the phrase "No compatible tracks" so the coordinator's `inferCodeFromHumanized` assigns the
 * queue-exhausted code, and it names the policy so the cause is not mistaken for the generic exhaustion.
 * It states its WHY (every track in the run was refused by the policy's own rules, each refusal carrying
 * its reason) and its RECOURSE (another policy lets playback proceed, as may a rate the DAC and the tracks
 * admit: a source-rate-family or multichannel refusal is not cured by a different rate). It blames neither the device nor the phone, and asks for
 * nothing.
 */
internal const val MODULATED_DSD_HALT_RECAP =
    "No compatible tracks found under the ${ErrorCode.MODULATED_POLICY_PHRASE}: each was refused by the policy's own rules. " +
        "Another policy lets playback proceed, as may a DSD rate the DAC and the tracks admit. Playback halted."

/**
 * The rejection-ladder halt-message selection predicate. Extracted to a
 * package-level pure function, mirroring
 * [com.voxmachinaaudio.player.engine.workflow.shouldRouteNetworkStreamToFlac]'s
 * own "extracted so the ROUTING LOGIC can be pinned in isolation" precedent —
 * [QueueEventBridge] itself requires an Android [android.content.Context] and
 * cannot be constructed in a JVM unit test (see
 * [com.voxmachinaaudio.player.engine.queue.DsdFailureDispatchTest]'s own
 * class KDoc on this constraint), so the decision is pulled
 * out where it is directly testable.
 *
 * The pure formatter for [RejectionLadder.TripVerdict]. Every one of [QueueEventBridge.rejectionLadder]'s 9 call
 * sites in this file (8 `recordRejection` + 1 `reset`) and
 * [com.voxmachinaaudio.player.engine.session.SessionCreationDispatcher]'s
 * own 8 sites (5 `recordRejection` + 3 `reset`, wired via
 * [com.voxmachinaaudio.player.engine.PlaybackEngine] — 17 total)
 * feeds its trip result here — this function itself derives nothing; it only
 * formats whatever [RejectionLadder.recordRejection] already computed FROM
 * ITS BOUNDED WINDOW of the actual pushed causes. There is no parallel
 * accumulator that could desync from the window here or anywhere upstream
 * (a sibling
 * `consecutiveAuthRejections` counter wired at only one call site
 * could report a stale all-auth verdict once other sites moved the raw
 * ladder count without it).
 *
 * @param allAuthRejections [RejectionLadder.TripVerdict.allAuth] — `true`
 *   only when every one of the window's [RejectionLadder]-threshold-many
 *   slots held a non-null, auth-rejection-bearing [ProbeFailureReason] (see
 *   [com.voxmachinaaudio.player.engine.workflow.isAuthRejectionFact]). A
 *   single non-auth or `null` slot anywhere in the window forces this false.
 * @param rejectionReason [RejectionLadder.TripVerdict.freshestReason] — the
 *   reason passed to the call that tripped the ladder. May be `null` when
 *   that call site has no typed reason in hand.
 * @return When [allAuthRejections] holds and [rejectionReason] is present:
 *   the terse terminal auth-recap ("Authentication continues to be declined.
 *   Playback halted.") — NOT a fourth recitation of the full teaching
 *   paragraph. The first three per-rejection surfaces already taught the auth
 *   fact in full (realm, re-enter credentials, reverse-proxy recourse) via
 *   [ProbeFailureReason.userVisibleCopy]; this fourth/terminal recital confirms
 *   the auth fact and the terminal state without repeating the recourse a
 *   fourth time. The halt
 *   still reaches the listener AS AN AUTH FACT, not a generic halt. Otherwise:
 *   the generic halt copy, unchanged for a mixed or non-auth run.
 */
internal fun rejectionLadderHaltMessage(
    allAuthRejections: Boolean,
    rejectionReason: ProbeFailureReason?,
    allCreedRefusals: Boolean = false,
): String = if (allCreedRefusals) {
    // Every refusal in the window was the creed's own. The words
    // contain "No compatible tracks", so the coordinator's humanizer classes it exactly as the generic
    // halt (queue exhausted, E30). [MODULATED_DSD_HALT_RECAP] is the shared constant, as the auth recap.
    MODULATED_DSD_HALT_RECAP
} else if (allAuthRejections && rejectionReason != null) {
    // Terminal (fourth) recital: terse — see @return. The trip gate is
    // unchanged (all-auth window + a freshest reason present); only the recap text
    // is shortened, so recitals 1-3 keep the full teaching paragraph upstream.
    // [TERMINAL_AUTH_HALT_RECAP] is the SHARED constant that
    // PlaybackCoordinator.humanizeRawError's auth-prefix arm keys off (via
    // collapsedLeadingSentence) to classify this halt as an auth fact
    // (NETWORK_PROBE_FAILED), not the generic "Playback error [E07]" — emitter and
    // classifier point at one constant so they cannot drift.
    TERMINAL_AUTH_HALT_RECAP
} else {
    "No compatible tracks found. Playback halted."
}

/**
 * Releases a built payload the immediate-cut commit did NOT hand to the pacing thread. For every payload but the modulated one this is `payload.release()` alone. A
 * [SessionPayload.ModulatedPayload] is different: the cut door wraps its reader in a producer pipeline, STARTS it,
 * and installs it as the active DSD pipeline before the acknowledgement, so a commit that then ends Wedged,
 * Superseded or by an exception leaves a running producer over a reader the release is about to close. A closed
 * [com.voxmachinaaudio.player.audio.dsd.ModulatingDsdByteReader] reads zero and is not exhausted, so that
 * producer would loop (`sleep(1)`, thread priority -18) until the session's teardown. The pipeline is therefore
 * STOPPED first ([com.voxmachinaaudio.player.audio.dsd.BufferedDsdByteSourcePipeline.Pipeline.stopAndJoin],
 * which also closes the reader, idempotently), and only then is the payload released.
 *
 * The pipeline is recognised by IDENTITY of its upstream with the payload's own reader, so it is exactly the one
 * this commit started: a pipeline a later cut installed over this one's has already stopped it (the later cut's own
 * `stopAndJoin` of the active pipeline), and then nothing matches and nothing is stopped twice.
 * [activeDsdPipeline] is the bridge's active DSD pipeline at the moment of the release.
 */
internal fun releaseUnownedPayload(
    payload: SessionPayload,
    activeDsdPipeline: com.voxmachinaaudio.player.audio.dsd.BufferedDsdByteSourcePipeline.Pipeline?,
) {
    if (payload is SessionPayload.ModulatedPayload) {
        activeDsdPipeline?.takeIf { it.upstream === payload.reader }?.stopAndJoin()
    }
    payload.release()
}

/**
 * The skip card for a track whose pipeline could not be built: the queue's
 * own cold path and the session dispatcher's typed cold-build failure raise the same copy through this
 * one function. `<Title>` is the request's display name; `<Artist>` falls back to "Unknown Artist".
 */
internal fun humanizedPipelineSkipMessage(request: OneFilePlaybackRequest): String {
    val title = request.displayName
    val artist = request.artist ?: "Unknown Artist"
    return "Track skipped: $title - $artist - file missing or deleted. Refresh the Census."
}

/**
 * The typed Wide refusal for a PCM source the probe's admission rejected for its channel layout. Under Wide the classifier owns the layout verdict ([TrackRejectionReason.WIDE_NO_STEREO_MIXDOWN]),
 * but the cold probe and the prewarm door run admission against the stereo pair first and reject a 4ch / 8ch source
 * as a bare "Rejected". This names what the Wide listener must see instead: non-null only under Wide, when the
 * rejection includes the layout reason and [sourceChannelCount] is a count with no stereo mixdown. Pure.
 */
internal fun wideChannelRefusalReason(
    policy: FidelityPolicy,
    reasons: List<com.voxmachinaaudio.player.engine.policy.AdmissionReason>,
    sourceChannelCount: Int?,
): com.voxmachinaaudio.player.engine.regime.TrackRejectionReason? {
    if (policy != FidelityPolicy.WIDE) return null
    if (com.voxmachinaaudio.player.engine.policy.AdmissionReason.UNSUPPORTED_CHANNEL_LAYOUT !in reasons) return null
    val channels = sourceChannelCount ?: return null
    if (channels == 1 || channels == 2 || RegimeClassifier.hasStereoMixdown(channels, null)) return null
    return com.voxmachinaaudio.player.engine.regime.TrackRejectionReason.WIDE_NO_STEREO_MIXDOWN
}

/** Internal control flow of the join staging hold: the live pipeline or the swappable refused the continuation. */
private class JoinStageRefused : RuntimeException()

/** The rate a per-track classify requests, with the rate-switch mode that produced it (null under Wide, where no switch is attempted). */
internal data class RequestedRate(val rateHz: Int, val rateSwitchMode: RateSwitchMode?)

/**
 * The rate a per-track classify REQUESTS, one rule for the cold start (`executeQueueStartTrack`) and the next-track
 * prewarm (`classifyNextTrackRegime`), so the two cannot drift.
 *
 * - WIDE: the scan-time baseline, with no per-track rate switching; the classifier resolves the Wide pair from it
 *   ([com.voxmachinaaudio.player.engine.regime.resolveWideOutputPair]: the target's rate, else this). [rateSwitchModeOf] is not consulted.
 * - Every other policy: the source rate, unless the rate-switch mode is `BASELINE_LOCKED`, which keeps the scan baseline.
 *   The `!= BASELINE_LOCKED` predicate is intentionally enum-agnostic: both UAC1_PROVISIONAL and UAC2_PROVISIONAL resolve to the
 *   source rate. A future `when(mode)` rewrite MUST keep UAC1_PROVISIONAL on the source-rate arm.
 */
internal inline fun requestedRateFor(
    policy: FidelityPolicy,
    sourceRateHz: Int,
    scanRateHz: Int,
    rateSwitchModeOf: () -> RateSwitchMode,
): RequestedRate =
    if (policy == FidelityPolicy.WIDE) {
        RequestedRate(scanRateHz, null)
    } else {
        val mode = rateSwitchModeOf()
        RequestedRate(if (mode != RateSwitchMode.BASELINE_LOCKED) sourceRateHz else scanRateHz, mode)
    }
