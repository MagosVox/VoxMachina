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

import android.content.Context
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.os.PowerManager
import android.util.Log
import com.voxmachinaaudio.player.VoxLog
import com.voxmachinaaudio.player.audio.DescriptorProfile
import com.voxmachinaaudio.player.audio.PcmFloatSource
import com.voxmachinaaudio.player.audio.ScannerResult
import com.voxmachinaaudio.player.audio.SetInterfaceRefusal
import com.voxmachinaaudio.player.audio.StreamSpec
import com.voxmachinaaudio.player.audio.profileFor
import com.voxmachinaaudio.player.audio.decode.FfmpegIntegerPcmSource
import com.voxmachinaaudio.player.audio.decode.FlacIntegerPcmSource
import com.voxmachinaaudio.player.audio.diagnostics.ClassificationInputSnapshot
import com.voxmachinaaudio.player.audio.diagnostics.EqDiagnostics
import com.voxmachinaaudio.player.audio.diagnostics.EqStatus
import com.voxmachinaaudio.player.audio.diagnostics.RenderTruth
import com.voxmachinaaudio.player.audio.diagnostics.ResamplerConfiguration
import com.voxmachinaaudio.player.audio.diagnostics.SourceMetadata
import com.voxmachinaaudio.player.audio.diagnostics.SourceMetadataFactory
import com.voxmachinaaudio.player.audio.transform.ResampleMode
import com.voxmachinaaudio.player.audio.transform.TransformationFactory
import com.voxmachinaaudio.player.audio.transform.wideStereoConformApplies
import com.voxmachinaaudio.player.audio.wavpack.MultichannelWvdsdUnsupportedException
import com.voxmachinaaudio.player.audio.source.BufferedByteSourcePipeline
import com.voxmachinaaudio.player.audio.source.BufferedSourcePipeline
import com.voxmachinaaudio.player.audio.source.SeekablePcmByteSource
import com.voxmachinaaudio.player.audio.source.SourceFormat
import com.voxmachinaaudio.player.audio.source.HotSwappableResamplerSource
import com.voxmachinaaudio.player.audio.source.SwappableByteSource
import com.voxmachinaaudio.player.audio.source.SwappablePcmSource
import com.voxmachinaaudio.player.engine.EngineError
import com.voxmachinaaudio.player.engine.ErrorCode
import com.voxmachinaaudio.player.engine.workflow.NetworkIntegerStreamRouting
import com.voxmachinaaudio.player.engine.workflow.NetworkPipelineOpenException
import com.voxmachinaaudio.player.engine.workflow.collapsedSummaryLine
import com.voxmachinaaudio.player.engine.workflow.userVisibleCopy
import com.voxmachinaaudio.player.engine.coordinator.CoordinatorEvent
import com.voxmachinaaudio.player.engine.dsp.ConvolverIr
import com.voxmachinaaudio.player.engine.dsp.ConvolverProcessor
import com.voxmachinaaudio.player.engine.dsp.DspChainManager
import com.voxmachinaaudio.player.engine.dsp.EqProcessor
import com.voxmachinaaudio.player.engine.gain.GainController
import com.voxmachinaaudio.player.engine.queue.QueueEvent
import com.voxmachinaaudio.player.common.CodecClass
import com.voxmachinaaudio.player.common.FidelityPolicy
import com.voxmachinaaudio.player.common.honoursDsdTransportOverride
import com.voxmachinaaudio.player.common.refusesProcessorChain
import com.voxmachinaaudio.player.engine.regime.monoDupeFanOut
import com.voxmachinaaudio.player.engine.regime.integerBypassEligible
import com.voxmachinaaudio.player.engine.regime.integerBypassShapeMatches
import com.voxmachinaaudio.player.engine.regime.RateSwitchMode
import com.voxmachinaaudio.player.engine.regime.RegimeClassifier
import com.voxmachinaaudio.player.engine.regime.RegimeSelection
import com.voxmachinaaudio.player.engine.regime.TrackRejectionReason
import com.voxmachinaaudio.player.engine.regime.TransportRegime
import com.voxmachinaaudio.player.engine.regime.label
import com.voxmachinaaudio.player.engine.regime.modulatedCreedRefusedOnlyForUnreadRates
import com.voxmachinaaudio.player.engine.regime.shouldResetProvisionalDiagnostics
import com.voxmachinaaudio.player.engine.usb.UsbConnectionManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import java.util.concurrent.TimeUnit

/**
 * Owns the session-creation lifecycle for [com.voxmachinaaudio.player.engine.PlaybackEngine].
 *
 * One launch ([Launch]) per coordinator epoch — with one declared
 * exception: a BASELINE_LOCKED re-entry (Guardrail 1's provisional-rate rejection
 * re-invoking [executeCreateSession] on the SAME epoch) creates a second `Launch` on
 * that epoch and becomes current; the outer `Launch`'s call stack unwinds by `return`
 * without ever reaching a [publishTerminal] site (its terminal gate is never
 * invoked), so exactly one terminal per epoch still reaches the coordinator. Four
 * PURE domain builders ([buildDop], [buildNative], [buildInteger] with its nested
 * [tryBuildIntegerSession] / [tryBuildIntegerSessionFromPrewarm], [buildFloat])
 * each return a [SessionBuild] and perform no shared write; the ONE installer
 * ([installBuild]) publishes a build under [installLock] and dispatches
 * `SessionCreated` outside it; every coordinator terminal a launch produces passes
 * the launch's one-terminal gate ([publishTerminal]). Pure classification helpers
 * ([maybeOverrideDsdSpecForDsp], [buildDsdPcmFallbackRegime])
 * and the adoption seam ([adoptSession]) are unchanged in kind.
 *
 * **Single-flight invariant, now a tripwire:** [sessionCreationJob]
 * is cancelled under [installLock] before a new creation coroutine is launched, and
 * the new coroutine joins the cancelled prior job before proceeding. The
 * coordinator never issues a `CreateSession` while a launch is live (a StartRequested
 * during STOPPING is held until the terminal), so an active prior job at the latch is
 * logged as a tripwire, never silently raced.
 *
 * **Prewarm slot:** claimed atomically ([claimPrewarmPayload]) at most once per
 * launch: at context creation, or at a pre-launch rejection (Guardrail 1's early DSP
 * override, the baseline re-classify, Guardrail 2's abort, a pre-launch fault ended by the entry catch — each releases the payload
 * it would have claimed instead of leaving it parked, since a rejected launch cannot
 * count on a following StartTrack; a pre-launch fault in a cancelled launch releases nothing, the newer
 * StartTrack owning the swap). Whichever site claims, the launch (then its
 * build) is the payload's sole owner until adoption or release.
 */
internal class SessionCreationDispatcher(
    private val appContext: Context,
    private val scope: CoroutineScope,
    private val usbConnectionManager: UsbConnectionManager,
    private val dspChainManager: DspChainManager,
    private val gainController: GainController,
    private val fidelityPolicyLive: () -> FidelityPolicy,
    private val digitalVolumeEnabledLive: () -> Boolean,
    /** Live RG enabled flag for StructuralTruth capture. */
    private val replayGainEnabledLive: () -> Boolean,
    private val dsdTransportOverrideLive: () -> com.voxmachinaaudio.player.audio.device.DsdTransportOverride,
    private val resamplerFilterModeLive: () -> com.voxmachinaaudio.player.audio.transform.ResamplerFilterMode,
    private val wideOutputTargetLive: () -> com.voxmachinaaudio.player.common.WideOutputTarget = { com.voxmachinaaudio.player.common.WideOutputTarget.AUTO },
    /** Whetstone mode. `true` = The Burr (no dither); `false` = Honed (TPDF). */
    private val whetstoneRawTruncationLive: () -> Boolean,
    private val activeDsdStreamInfo: () -> com.voxmachinaaudio.player.audio.dsd.DsdStreamInfo?,
    private val activeTrackUriString: () -> String?,
    /**
     * The network server identity for the track [activeTrackUriString] names —
     * `null` for local/DLNA tracks (DLNA's identity is a device UUID, not a
     * network serverId; [com.voxmachinaaudio.player.network.credential.CredentialProviderRegistry.lookup]
     * misses it and NetworkInputStream.open proceeds unauthenticated).
     * Mirrors [activeTrackUriString]'s wiring exactly — sourced from
     * [com.voxmachinaaudio.player.engine.workflow.OneFilePlaybackRequest.sourceServerId]
     * at the same QueueEventBridge write sites.
     */
    private val activeTrackServerId: () -> String? = { null },
    /**
     * Sibling mirrors of
     * [activeTrackServerId], sourced from the same
     * [com.voxmachinaaudio.player.engine.workflow.OneFilePlaybackRequest.mimeType]/
     * [com.voxmachinaaudio.player.engine.workflow.OneFilePlaybackRequest.serverDeclaredTranscode]
     * at the identical write sites. Consumed at the DSD→PCM cold-start
     * fallback arm below so [com.voxmachinaaudio.player.network.util.FidelityWitness]
     * Leg 1/Leg 2 are armed at that door too. `null`/`false` for local/DLNA
     * tracks — byte-identical at zero enrollment.
     */
    private val activeTrackMimeType: () -> String? = { null },
    private val activeTrackServerDeclaredTranscode: () -> Boolean = { false },
    /** Symptom 2 v4 — generation to write into the session at adoption time. */
    private val queueSessionGeneration: () -> Long,
    private val pendingDsdByteSource: () -> com.voxmachinaaudio.player.audio.dsd.DsdByteSource?,
    private val consumePendingDsdByteSource: () -> com.voxmachinaaudio.player.audio.dsd.DsdByteSource?,
    private val pendingDvSnapshot: () -> Boolean?,
    private val consumePendingDvSnapshot: () -> Boolean?,
    private val queueMode: () -> Boolean,
    private val prewarmSourceMetadata: () -> SourceMetadata?,
    /**
     * The decoder
     * that ACTUALLY produced the prewarmed integer-bypass bytes (stamped by
     * [com.voxmachinaaudio.player.engine.queue.QueueEventBridge.tryBuildIntegerPipelineForPrewarm]
     * at the moment it opens the real decoder), threaded alongside
     * [prewarmSourceMetadata] rather than re-derived from it. `null` for local-file
     * prewarms (where [prewarmSourceMetadata]'s own `decoderPath` is already
     * correct) and whenever no integer prewarm has been built since the last reset.
     * Consumed ONLY by [tryBuildIntegerSessionFromPrewarm] — see that function's
     * KDoc for the divergence this closes.
     */
    private val prewarmIntegerDecoderPath: () -> com.voxmachinaaudio.player.audio.diagnostics.DecoderPath? = { null },
    private val prewarmTargetFrames: () -> Long,
    private val prewarmFileDurationMs: () -> Long?,
    private val orchestrator: () -> com.voxmachinaaudio.player.engine.workflow.OneFilePlaybackOrchestrator?,
    private val currentScannerResult: () -> ScannerResult?,
    private val provisionalRejectedRates: () -> Set<Int>,
    private val currentScanLog: () -> List<String>,
    private val activeClassificationInput: () -> ClassificationInputSnapshot?,
    private val classificationInputLock: Any,
    private val trialJob: () -> Job?,
    /**
     * The SLM's start-ownership claim for the adopted session
     * ([SessionLifecycleManager.sessionStartOwner]). Read ONCE, under [installLock],
     * by [installBuild] section 5 to choose its arm: START_PATH means the pacing loop
     * owns the session's cleanup and terminal; null or NO_OWNER_CLEANUP means no start
     * ever ran (the FSM dropped `SessionCreated`, or a stop's cleanup claimed first)
     * and the launch must report CANCELLED itself. Never claimed from this class.
     */
    private val sessionStartOwner: () -> SessionLifecycleManager.StartOwner?,
    private val postSetCurDelayOverrideMs: () -> Long?,
    private val reservoirSizeMb: () -> Int?,
    private val postSetInterfaceDelayOverrideMs: () -> Int?,
    private val setInterfaceRetryCountOverride: () -> Int?,
    private val forceIfaceResetOverride: () -> Boolean?,
    private val getActiveSessionSpec: () -> StreamSpec?,
    private val setActiveSessionSpec: (StreamSpec?) -> Unit,
    private val getLastKnownOutputRateHz: () -> Int,
    private val setLastKnownOutputRateHz: (Int) -> Unit,
    // The one-owner claim of the queue's prewarm slot
    // (`QueueEventBridge.claimPrewarmPayload`, getAndSet(null)). Invoked at most once
    // per launch: at context creation, or — releasing whatever it claims — at one of
    // the pre-launch rejection sites (three, and the entry catch's skip). Never read, never written otherwise.
    private val claimPrewarmPayload: () -> SessionPayload?,
    private val getActiveSessionPipeline: () -> BufferedSourcePipeline.Pipeline?,
    // The adopted float prewarm pipeline is published by the
    // installer (section 3) — the SLM's start path does not read the slot.
    private val setActiveSessionPipeline: (BufferedSourcePipeline.Pipeline?) -> Unit,
    private val getActiveDsdPcmPipeline: () -> com.voxmachinaaudio.player.audio.dsd.BufferedDsdPcmPipeline.Pipeline?,
    private val setActiveDsdPipeline: (com.voxmachinaaudio.player.audio.dsd.BufferedDsdByteSourcePipeline.Pipeline?) -> Unit,
    private val setActiveSwappableSource: (SwappablePcmSource?) -> Unit,
    private val setActiveSwappableByteSource: (SwappableByteSource?) -> Unit,
    private val setActiveSwappableDsdByteSource: (com.voxmachinaaudio.player.audio.dsd.SwappableDsdByteSource?) -> Unit,
    private val setActiveByteSessionPipeline: (BufferedByteSourcePipeline.Pipeline?) -> Unit,
    private val setPendingDsdPcmPipeline: (com.voxmachinaaudio.player.audio.dsd.BufferedDsdPcmPipeline.Pipeline?) -> Unit,
    private val setQueueIntegerBypassActive: (Boolean) -> Unit,
    private val setActiveRenderMetadata: (RenderTruth?) -> Unit,
    private val setActiveClassificationInput: (ClassificationInputSnapshot?) -> Unit,
    private val setActiveTransportRegime: (TransportRegime?) -> Unit,
    private val setActiveResamplerConfig: (com.voxmachinaaudio.player.audio.diagnostics.ResamplerConfiguration?) -> Unit,
    private val setActiveSession: (StreamingSession?) -> Unit,
    private val setTrackOffsetFrames: (Long) -> Unit,
    private val setCurrentTrackDurationFrames: (Long) -> Unit,
    private val clearPendingTransitions: () -> Unit,
    // Single-owner rejection ladder. [recordRejection]
    // delegates to [com.voxmachinaaudio.player.engine.queue.RejectionLadder.recordRejection]
    // on the SAME holder QueueEventBridge's own ladder sites feed — one owner, wired
    // from PlaybackEngine, so no site (here or in QueueEventBridge) can desync a
    // second accumulator. This dispatcher has no typed ProbeFailureReason at any of
    // its own call sites (USB-profile / spec-availability failures, not network
    // probe failures) — every call here passes null (safe-direction: a null window
    // slot forces the trip-time allAuth verdict false).
    private val recordRejection: (com.voxmachinaaudio.player.engine.workflow.ProbeFailureReason?) -> com.voxmachinaaudio.player.engine.queue.RejectionLadder.TripVerdict?,
    /**
     * The classification-rejection door of the same ladder: the typed
     * [com.voxmachinaaudio.player.engine.regime.TrackRejectionReason] enters the SAME window, so a run
     * of the creed's own refusals halts with the creed's words. Used at the one site here that holds a
     * classifier reason (the baseline re-classify); the other sites hold none and use [recordRejection].
     */
    private val recordClassifyRejection: (com.voxmachinaaudio.player.engine.regime.TrackRejectionReason) -> com.voxmachinaaudio.player.engine.queue.RejectionLadder.TripVerdict?,
    private val resetRejectionLadder: () -> Unit,
    private val onBoundaryReached: (epoch: Int) -> Unit,
    private val diagnosticsPublisher: com.voxmachinaaudio.player.audio.diagnostics.EngineDiagnosticsPublisher,
    private val buildDeviceDiagnostics: (DescriptorProfile, List<String>, RegimeSelection?) -> com.voxmachinaaudio.player.audio.diagnostics.DeviceDiagnostics,
    private val dispatchCoordinatorEvent: (CoordinatorEvent) -> Unit,
    // `PlaybackCoordinator.isLaunchAborted` — consulted once, at
    // entry, under installLock (lock order installLock → coordinator monitor).
    private val isLaunchAborted: (Long) -> Boolean,
    private val dispatchQueueEvent: (QueueEvent) -> Unit,
    private val addCoordinatorError: (String) -> Unit,
    private val addCoordinatorEngineError: (EngineError) -> Unit,
    private val currentRegimeSelection: () -> RegimeSelection?,
    private val setCurrentRegimeSelection: (RegimeSelection?) -> Unit,
    private val clearStructuralConfigStale: () -> Unit,
    /** Re-raises the latch; used only to restore a Wide edit that landed between the compare and the clear. */
    private val forceStructuralConfigStale: () -> Unit,
    // Per-session override spec (written by executeQueueStartTrack)
    private val getSessionOverrideSpec: () -> StreamSpec?,
    private val setSessionOverrideSpec: (StreamSpec?) -> Unit,
    private val computeLinearGain: () -> Pair<Float, Float>,
    /** Read-only access to PlaybackEngine.trackOffsetFrames for seek callbacks. */
    private val trackOffsetFrames: () -> Long,
    /** Write-back: updates PlaybackEngine.sessionDsdTransportOverride at session assembly. */
    private val setSessionDsdTransportOverride: (com.voxmachinaaudio.player.audio.device.DsdTransportOverride) -> Unit,
    /**
     * The EFFECTIVE target DSD rate of the MODULATED_DSD creed for a source of the given rate:
     * the stored choice, capped by the Engine-held step-down cap and
     * lifted to the lowest admissible rate for that source (`effectiveModulatedRate`), with the DAC leg
     * (a stored rate the DAC cannot take is clamped DOWN; an unset store is the DAC's lowest;
     * null when the DAC can carry nothing at or below the stored choice). Every classify call site, the
     * session capture and the latch-clear predicate read this one derivation.
     */
    private val modulatedTargetDsdRateEffective: (sourceRateHz: Int?) -> com.voxmachinaaudio.player.audio.dsd.DsdRate?,
    /** Write-back: updates PlaybackEngine.sessionModulatedTargetDsdRate (and the source rate it was derived
     *  for) at session assembly (mirrors [setSessionDsdTransportOverride]). */
    private val setSessionModulatedTargetDsdRate: (com.voxmachinaaudio.player.audio.dsd.DsdRate?, sourceRateHz: Int?) -> Unit,
    /**
     * The pre-admission step-down: called when the first fill of a
     * modulated launch proves the rate unsustainable. The Engine steps down from the launched rate,
     * sets the cap to the next lower rate only when that rate is below the effective rate, or when no
     * effective rate is known (otherwise the restart resumes at the effective rate), raises the error bubble, then returns the RESTART to run once this launch has
     * published its terminal (it hops to the Engine's command context and is refused if the queue
     * generation has moved); null ONLY at the floor (no lower eligible rate) - the launch then halts typed
     * (E17, whose "no lower rate" copy is true there). When the live policy left the creed during the first
     * fill the floor was not reached: the Engine returns the same restart WITHOUT a cap or a confession and the
     * track is rebuilt cold under the live policy. REQUIRED, no default: a missing binding would silently halt every
     * unsustainable launch at its first step (`ModulatorCostPinsTest` pins the engine's binding).
     */
    private val modulatedAdmissionStepDown: (ModulatorUnsustainableAtAdmission) -> (() -> Unit)?,
    private val getScrobbleListener: () -> com.voxmachinaaudio.player.audio.scrobble.ScrobbleEventListener?,
    /** Called after a session is adopted (all 4 build paths). Receives the SourceMetadata
     *  for the adopted session so PlaybackEngine can seed the RG scalar. */
    private val onSessionMetaReady: (com.voxmachinaaudio.player.audio.diagnostics.SourceMetadata?) -> Unit,
    /**
     * Called after a session is adopted, at the single `runLaunch` site, immediately after
     * [onSessionMetaReady] (additive only, never replacing it).
     * Receives the adopted track's `songId` (MediaStore row id, [OneFilePlaybackRequest.id])
     * so [PlaybackEngine] can prefetch [com.voxmachinaaudio.player.data.loudness.LoudnessMeasurementDao.findBySongId]
     * and run [com.voxmachinaaudio.player.data.loudness.GainSourceCascade] — the
     * measured-gain wiring. Deliberately a SEPARATE lambda
     * from [onSessionMetaReady] rather than a widened signature on that existing callback:
     * [onSessionMetaReady] is a delicate, 4-call-site, multi-thread-context seam (§TR6(a)/(b) boundary ordering),
     * so it is left byte-for-byte untouched. `0L` (the [OneFilePlaybackRequest.id] default for
     * non-library callers — file picker, future streaming) is passed through verbatim; the
     * receiver treats `0L` as "no measurable songId" (mirrors [OneFilePlaybackRequest.id]'s
     * own KDoc: "Default 0 for non-library callers").
     *
     * [PlaybackEngine]'s wired implementation only has an audible effect when
     * [com.voxmachinaaudio.player.engine.gain.GainController.normalizationSource]
     * == LOUDNESS — the consent-gated writer sets it, from the
     * persisted store via [com.voxmachinaaudio.player.service.PlaybackService.setNormalizationSource].
     */
    private val onSessionSongIdReady: (Long) -> Unit = {},
    /**
     * The cold start's tempered resolution, read before
     * the session is built. Called once per launch at assembly entry, on the build coroutine (never main), with the
     * launching request's songId (`0L` for a non-library track) and whether the session's regime is fixed native DSD
     * or DoP (such a session publishes identity) and the session's output rate, the rate the stage is built at (`ctx.spec = effectiveSpec`), the second key of tier 2's rate term. The receiver bounds its own wait and
     * lands a late read in its pending slot; it never throws. Its return seeds the float build's stage.
     */
    private val onTemperedColdStart: (Long, Boolean, Int, FidelityPolicy) -> com.voxmachinaaudio.player.data.loudness.TemperedResolution? = { _, _, _, _ -> null },
    /**
     * The published resolution, re-resolved at a mid-track reset site (the seek
     * binder). Pacing thread, no I/O.
     */
    private val temperedAtReset: () -> com.voxmachinaaudio.player.data.loudness.TemperedResolution? = { null },
    /**
     * The float build's stage failed to construct and the session proceeds without it; the
     * publisher withdraws (identity, until the next cold start) so the readout never shows a stage that is not there.
     */
    private val onTemperedStageUnavailable: () -> Unit = { },
    /**
     * Whether a DSD launch of the song
     * must first read its tempered row (no row in hand, and the resolution could run under the policy); no I/O.
     */
    private val temperedLaunchNeedsRead: (Long, FidelityPolicy) -> Boolean = { _, _ -> false },
    /** Whether the song resolves to a running stage under the policy at the given notch, from rows in hand (no I/O). */
    private val temperedResolvableHeld: (Long, FidelityPolicy, Int) -> Boolean = { _, _, _ -> false },
    /** The engine's live BassPrint notch, read once per launch entry where a DSD payload's demotion is decided; the BASELINE_LOCKED re-entry takes its own. */
    private val temperedSliderLive: () -> Int = { 0 },
    /** Write-back: the notch a DSD payload's regime was decided at (null for a PCM payload), set beside [setSessionDsdTransportOverride]. */
    private val setSessionTemperedRegimeNotch: (Int?) -> Unit = { },
    /**
     * Read the song's tempered row off-thread, bounded, then run the continuation on the read's IO coroutine (a
     * timed-out or failed read runs it too; a cancelled read never does), or at once on the caller's thread when
     * nothing is read (no resolver, or no song id).
     */
    private val temperedReadForLaunch: (Long, () -> Unit) -> Unit = { _, then -> then() },
    /**
     * The "session start" publish site for the Passage config. Bound to
     * [PacedStreamingSession.onTransportSettled] at install, so it runs on the pacing thread once the
     * sink is open and the transport strategy settled. Wired by [PlaybackEngine] to the bridge's
     * exception-fenced publish.
     */
    private val onSessionTransportSettled: () -> Unit = {},
    /**
     * Bound to [PacedStreamingSession.onPassageEdgeHardwareStep] at install. The engine's one HARDWARE resync,
     * owed at each queued crossfade's pop and at a seek's disposal of a non-empty queue; the engine fires it only under HARDWARE.
     */
    private val onPassageEdgeHardwareStep: () -> Unit = {},
    /** Invoked by [onT14ResamplerCommitted] to rebuild dspChain membership and push
     *  updated ResamplerConfiguration. [activeDspProcessingRateHz] is session-invariant
     *  spec rate; no T14 write occurs here.
     *  Delegates to [com.voxmachinaaudio.player.engine.ClassificationTruthManager.recomputeLiveFidelity].
     *  Called on the engine/bridge coroutine thread after T14Result.Success. */
    private val recomputeLiveFidelity: () -> Unit,
    /**
     * Supplier for the active StartTrack request's [LibraryResolutionDiagnostics]
     * sidecar (or null when the active track was not substituted). Read at
     * [adoptSession] time and passed verbatim into
     * [com.voxmachinaaudio.player.audio.diagnostics.EngineDiagnosticsPublisher.setStaticTier]
     * so the cold-start / first-track adoption path publishes the substituted
     * sidecar correctly without depending on the §TR6(b) drain-swap seam.
     *
     * **Overwrite semantics:** the supplier
     * returns whatever the bridge currently holds, including null. setStaticTier
     * stores verbatim (never OR-s); the previous session's value is NOT retained
     * when the current request carries no substitution.
     *
     * `charter.D1` (session is narrow) preserved: this is a thin reader of
     * upstream state — the engine session's responsibilities are unchanged;
     * only the diagnostic sidecar (a Static-tier nullable field) is widened.
     */
    private val activeLibraryResolution: () -> com.voxmachinaaudio.player.audio.diagnostics.LibraryResolutionDiagnostics? = { null },
    /**
     * Supplier for the active StartTrack request's song id (0 for a request with no library row), the bridge's sidecar
     * beside [activeLibraryResolution], with the same overwrite terms. Read only through [launchSongId], when the launch
     * has no orchestrator (a cold native/DoP DSD start).
     */
    private val activeStartTrackSongId: () -> Long = { 0L },
    /**
     * Called on the pacing thread when the session resampler APPLIES a filter mode (the mode that now runs). The engine
     * publishes it to the Pipeline Card's feed, so the card names the running mode, not the stored preference.
     */
    private val onRunningFilterModeChanged: (com.voxmachinaaudio.player.audio.transform.ResamplerFilterMode) -> Unit = {},
    /**
     * Called when a filter mode was refused or fell back for a conversion (a late drain-time refusal, or a build under
     * MATHEMATICAL because the preference exceeds the ceiling for the pair). The engine keeps the last record; the
     * ViewModel DERIVES the divergence between the picker and the running mode from it against live state.
     */
    private val onResamplerRefusal: (com.voxmachinaaudio.player.common.ResamplerRefusalRecord) -> Unit = {},
) {

    companion object {
        private const val TAG = "SessionCreationDispatcher"

        /**
         * Where the creed's rate is set: the closing pointer of each E36 expand sentence (a statement of
         * where the control lives, never an ask).
         */
        private const val RATE_SET_POINTER = "The rate is set under the Sacred Paths in Settings."

        /**
         * A source sample rate in the format line's kHz convention (three decimals, trailing zeros and the point
         * trimmed: "44.1 kHz", "22.05 kHz", "11.025 kHz", "48 kHz"): the ONE spelling
         * ([com.voxmachinaaudio.player.ui.diagnostics.ModulationStageDerivation.formatLine] reads it
         * too), so the Now Playing line and the refusal sentences cannot disagree.
         */
        internal fun sourceRateKhzLabel(hz: Int): String =
            String.format(java.util.Locale.ROOT, "%.3f", hz / 1000.0).trimEnd('0').trimEnd('.') + " kHz"

        /**
         * Translate a track rejection into a user-facing message.
         *
         * @param dacDsdProfile DSD capability of the connected DAC. Required only for
         *   [TrackRejectionReason.NO_NATIVE_DSD] to distinguish "no DSD at all" from
         *   "source rate exceeds DAC ceiling." A null profile and an empty
         *   [DacDsdProfile.nativeDsdRates] fall back to the "no DSD" wording, EXCEPT a DAC that advertises
         *   native DSD only in a container the Engine cannot send
         *   ([DacDsdProfile.advertisesOnlyUnsendableNativeDsd]), which has its own line
         *   ([ErrorCode.UNSENDABLE_NATIVE_DSD_PHRASE]: the Engine's limit, not the DAC's).
         */
        fun humanizeRejection(
            reason: TrackRejectionReason,
            source: SourceMetadata,
            trackName: String,
            artist: String? = null,
            dacDsdProfile: com.voxmachinaaudio.player.audio.dsd.DsdCapabilityScanner.DacDsdProfile? = null,
        ): String {
            val shortName = trackName.substringBeforeLast('.').take(30)
            return when (reason) {
                TrackRejectionReason.NO_SAMPLE_RATE_MATCH ->
                    "Track skipped — DAC does not support ${source.sampleRateHz / 1000}kHz ($shortName)"
                TrackRejectionReason.NO_CHANNEL_MATCH ->
                    "Track skipped — DAC does not support ${source.channelCount}ch ($shortName)"
                TrackRejectionReason.LOSSY_NOT_BIT_PERFECT ->
                    "Track skipped — $shortName — ${artist ?: "unknown"} — Lossy sources (${source.codec}) are inadmissible for Bit Perfect (Entry III, Codex Machina)"
                TrackRejectionReason.NO_EXACT_REGIME ->
                    "Track skipped — no exact ${source.bitDepth ?: "?"}bit/${source.sampleRateHz / 1000}kHz match ($shortName)"
                TrackRejectionReason.NO_KNOWN_PACKER ->
                    "Track skipped — unsupported format ($shortName)"
                TrackRejectionReason.PACKET_GEOMETRY_EXCEEDED ->
                    "Track skipped — exceeds DAC packet capacity ($shortName)"
                TrackRejectionReason.ALL_EXCLUDED_BY_BLACKLIST ->
                    "Track skipped — all device profiles blacklisted ($shortName)"
                TrackRejectionReason.NO_PROFILES_AVAILABLE ->
                    "Track skipped — no device profiles available ($shortName)"
                TrackRejectionReason.INSUFFICIENT_BUFFER_HEADROOM ->
                    "Track skipped — insufficient buffer headroom at ${source.sampleRateHz / 1000}kHz ($shortName)"
                TrackRejectionReason.NO_NATIVE_DSD ->
                    if (dacDsdProfile != null && dacDsdProfile.advertisesOnlyUnsendableNativeDsd) {
                        // The DAC advertises native DSD only in a container the Engine cannot send: its limit, not the DAC's.
                        // Bound to E28 by the shared constant: PlaybackCoordinator.inferSkipCode has an arm on it.
                        "Track skipped — $shortName — ${artist ?: "unknown"} — ${ErrorCode.UNSENDABLE_NATIVE_DSD_PHRASE}"
                    } else if (dacDsdProfile != null && dacDsdProfile.nativeDsdRates.isNotEmpty()) {
                        "Track skipped — $shortName — ${artist ?: "unknown"} — Exceeds DAC's supported native DSD rates"
                    } else {
                        "Track skipped — $shortName — ${artist ?: "unknown"} — DAC has no native DSD support"
                    }
                TrackRejectionReason.NO_DOP_CARRIER ->
                    "Track skipped — DAC has no DoP carrier rate ($shortName)"
                TrackRejectionReason.DSD_NO_FALLBACK_RATE ->
                    "Track skipped — DSD source requires PCM fallback (digital volume or EQ active), but this DAC advertises no PCM rates. Disabling digital volume and EQ may enable a direct DSD transport. ($shortName)"
                TrackRejectionReason.MULTICHANNEL_DSD_NOT_BIT_PERFECT ->
                    // Charter B2 truth-bearing rejection — message names both the channel count and the policy that
                    // refused it, plus the WIDE / SOURCE_MATCHING escape via downmix.
                    "Track skipped — $shortName — ${artist ?: "unknown"} — Multichannel DSD (${source.channelCount}ch) inadmissible under Bit Perfect; switch fidelity policy to WIDE or SOURCE_MATCHING for stereo downmix"
                // The creed's four refusals. Every arm carries
                // [ErrorCode.MODULATED_POLICY_PHRASE], the substring PlaybackCoordinator.inferSkipCode keys
                // on in the untyped fallback; the TYPED door ([rejectionErrorCode]) does not depend
                // on it. Names the policy and the fact; never the device.
                TrackRejectionReason.MODULATED_DSD_UNDELIVERABLE ->
                    "Track skipped — $shortName — ${artist ?: "unknown"} — The ${ErrorCode.MODULATED_POLICY_PHRASE} cannot carry this source"
                TrackRejectionReason.MODULATED_DSD_NO_NATIVE_ALT ->
                    if (modulatedCreedRefusedOnlyForUnreadRates(dacDsdProfile)) {
                        // The refusal is for want of READ rates, not for want of a native input; the line
                        // says what is true and claims nothing of the DAC.
                        "Track skipped — $shortName — ${artist ?: "unknown"} — The ${ErrorCode.MODULATED_POLICY_PHRASE} is waiting: the attached DAC's sample rates could not be read"
                    } else {
                        "Track skipped — $shortName — ${artist ?: "unknown"} — The ${ErrorCode.MODULATED_POLICY_PHRASE} found no native DSD input on the DAC at or below the chosen rate"
                    }
                TrackRejectionReason.MODULATED_DSD_SOURCE_RATE_FAMILY ->
                    "Track skipped — $shortName — ${artist ?: "unknown"} — The ${ErrorCode.MODULATED_POLICY_PHRASE} does not carry ${sourceRateKhzLabel(source.sampleRateHz)} sources"
                TrackRejectionReason.MODULATED_DSD_OVERSAMPLING_FLOOR ->
                    "Track skipped — $shortName — ${artist ?: "unknown"} — The DSD rate in use is too low for ${sourceRateKhzLabel(source.sampleRateHz)} sources under the ${ErrorCode.MODULATED_POLICY_PHRASE}"
                TrackRejectionReason.WIDE_OUTPUT_TARGET_CONFLICT ->
                    // The cause is the Wide output choice meeting this track: no output format matching it
                    // carries the rate and channels in use. Bound to E37 by the shared constant
                    // (PlaybackCoordinator.inferSkipCode has an arm on it). Names no device.
                    "Track skipped — $shortName — ${artist ?: "unknown"} — No output format ${ErrorCode.WIDE_OUTPUT_TARGET_PHRASE} carries the sample rate and channel count in use for this track"
                TrackRejectionReason.WIDE_NO_PCM_OUTPUT ->
                    // Wide holds one PCM output, DSD included; this DAC offers no PCM output to hold it.
                    // Bound to E38 by the shared phrase (PlaybackCoordinator.inferSkipCode has an arm on it).
                    "Track skipped — $shortName — ${artist ?: "unknown"} — Wide plays DSD as PCM, and this DAC ${ErrorCode.WIDE_NO_PCM_OUTPUT_PHRASE}"
                TrackRejectionReason.WIDE_NO_STEREO_MIXDOWN ->
                    // Wide plays every source in stereo; this layout has none. Bound to E39 by the
                    // shared phrase (PlaybackCoordinator.inferSkipCode has an arm on it).
                    "Track skipped — $shortName — ${artist ?: "unknown"} — Wide has ${ErrorCode.WIDE_NO_STEREO_MIXDOWN_PHRASE} for a ${source.channelCount}-channel layout"
            }
        }

        /**
         * The digital-volume leg of the float-domain decision, closed on the session's policy. The caller passes the build's `assemblyPolicy`, the one policy the whole build is made under. A pending snapshot was
         * captured under whichever policy was live at capture time; a policy that refuses software volume
         * (the creed) makes the leg false no matter what the snapshot says, so a stale `true` can never
         * force a DSD file into the float domain. Pure: the policy and the snapshot are arguments.
         */
        internal fun effectiveDvLeg(dvSnapshot: Boolean, policy: FidelityPolicy): Boolean =
            GainController.effective(dvSnapshot, policy)

        /**
         * The TYPED door from a track rejection to the policy refusals' codes, keyed on the REASON, never on
         * the copy (the same selector shape as
         * `QueueEventBridge.dsdRefusalErrorCode`). E36 ([ErrorCode.SKIP_MODULATED_DSD]) for every creed
         * refusal: the multichannel / caller-defect reason and the three PCM causes; and the Wide refusals: E37 (the output choice), E38 (no PCM output), E39 (no stereo
         * mixdown). The substring door in `PlaybackCoordinator.inferSkipCode` stays as the fallback for the
         * untyped path.
         */
        internal fun rejectionErrorCode(reason: TrackRejectionReason): String? = when (reason) {
            TrackRejectionReason.MODULATED_DSD_UNDELIVERABLE,
            TrackRejectionReason.MODULATED_DSD_NO_NATIVE_ALT,
            TrackRejectionReason.MODULATED_DSD_SOURCE_RATE_FAMILY,
            TrackRejectionReason.MODULATED_DSD_OVERSAMPLING_FLOOR -> ErrorCode.SKIP_MODULATED_DSD
            TrackRejectionReason.WIDE_OUTPUT_TARGET_CONFLICT -> ErrorCode.SKIP_WIDE_OUTPUT_TARGET
            TrackRejectionReason.WIDE_NO_PCM_OUTPUT -> ErrorCode.SKIP_WIDE_NO_PCM_OUTPUT
            TrackRejectionReason.WIDE_NO_STEREO_MIXDOWN -> ErrorCode.SKIP_WIDE_NO_STEREO_MIXDOWN
            else -> null
        }

        /**
         * The coordinator [EngineError] for a track rejection that has a typed door, or null when the
         * reason has none (the caller then takes the untyped `addCoordinatorError(String)` path
         * exactly as before). Summary is the humanized message with its `[E36]` .. `[E39]` suffix; the detail
         * is one teaching sentence for the reason ([rejectionDetail]), never the enum name -
         * the same typed-door law the sibling doors keep with `userVisibleCopy()`.
         */
        internal fun rejectionEngineError(
            reason: TrackRejectionReason,
            source: SourceMetadata,
            trackName: String,
            artist: String? = null,
            dacDsdProfile: com.voxmachinaaudio.player.audio.dsd.DsdCapabilityScanner.DacDsdProfile? = null,
            id: Long = System.nanoTime(),
        ): EngineError? {
            val code = rejectionErrorCode(reason) ?: return null
            return EngineError(
                id = id,
                code = code,
                summary = "${humanizeRejection(reason, source, trackName, artist, dacDsdProfile)} [$code]",
                detail = rejectionDetail(reason, dacDsdProfile),
            )
        }

        /**
         * The expand text of a typed refusal: one full plain sentence per reason, no internal
         * identifier (elevated
         * register - explanatory copy, `registry.V`). Each sentence states only what the refusal
         * witnessed and what the policy does: the DAC reason says no native input was FOUND at or below
         * the chosen rate (a missing profile maps here too, and so does a chosen rate below the DAC's
         * lowest - the Engine never clamps UP) and that the policy never falls back to DoP or PCM; the
         * floor reason names the chosen DSD rate as too low for the source, never the source as
         * unreachable. None blames the device or the phone. Reasons without a creed door return a
         * neutral sentence; the caller never reaches it ([rejectionErrorCode] is null for them first). The
         * three Wide refusals (E37-E39) each state the policy's rule and what to do about it; none names a device.
         * The DAC reason has a second sentence for a DAC whose rates were never READ
         * ([modulatedCreedRefusedOnlyForUnreadRates]): it says the rates could not be read, not that no input
         * was found, and the policy waits for them.
         */
        internal fun rejectionDetail(
            reason: TrackRejectionReason,
            dacDsdProfile: com.voxmachinaaudio.player.audio.dsd.DsdCapabilityScanner.DacDsdProfile? = null,
        ): String = when (reason) {
            TrackRejectionReason.MODULATED_DSD_UNDELIVERABLE ->
                "The ${ErrorCode.MODULATED_POLICY_PHRASE} delivers stereo audio only, and this track could not be rendered to it as stereo."
            TrackRejectionReason.MODULATED_DSD_NO_NATIVE_ALT ->
                if (modulatedCreedRefusedOnlyForUnreadRates(dacDsdProfile)) {
                    "The attached DAC's sample rates could not be read, so the Engine cannot tell which DSD rates it accepts, and the ${ErrorCode.MODULATED_POLICY_PHRASE} delivers to nothing else: it never falls back to DoP or to PCM. The policy waits until the rates are read."
                } else {
                    "The Engine found no native DSD input on this DAC at or below the chosen DSD rate, and the ${ErrorCode.MODULATED_POLICY_PHRASE} delivers to nothing else: it never falls back to DoP or to PCM. $RATE_SET_POINTER"
                }
            TrackRejectionReason.MODULATED_DSD_SOURCE_RATE_FAMILY ->
                "The ${ErrorCode.MODULATED_POLICY_PHRASE} converts only sources at 44.1 kHz or 48 kHz and their doublings and halvings, and this track's sample rate is neither."
            TrackRejectionReason.MODULATED_DSD_OVERSAMPLING_FLOOR ->
                "The DSD rate in use is too low to modulate this track's sample rate; a higher DSD rate selected under the policy may allow it to play. $RATE_SET_POINTER"
            TrackRejectionReason.WIDE_OUTPUT_TARGET_CONFLICT ->
                "The Wide policy holds one output format, and no format matching its output choice carries the sample rate and channel count of the Wide output. Choose another output beneath the policy, or switch to Source Matching."
            TrackRejectionReason.WIDE_NO_PCM_OUTPUT ->
                "The Wide policy plays DSD as PCM at its one output format, and this DAC ${ErrorCode.WIDE_NO_PCM_OUTPUT_PHRASE}. Where the DAC accepts the DSD rate, Source Matching plays DSD in the DAC's own DSD format."
            TrackRejectionReason.WIDE_NO_STEREO_MIXDOWN ->
                "The Wide policy plays every track on one output format, mixing 3.0 and 5.1 sources down to it, and it has no mixdown for this track's channel layout. Where the DAC carries the layout, Source Matching plays it as it is."
            else -> "This track could not be delivered to the ${ErrorCode.MODULATED_POLICY_PHRASE}."
        }

        /**
         * Humanize a session exception into an [EngineError].
         * Uses both exception class and message for classification.
         * Returns a fully-formed EngineError (pre-built path for coordinator).
         */
        fun humanizeSessionError(e: Exception): EngineError {
            // NetworkPipelineOpenException carries a typed ProbeFailureReason. Bypass string-pattern humanization; return the typed
            // EngineError directly, so the user-visible copy renders from the typed reason.
            if (e is NetworkPipelineOpenException) {
                // Keyed on the REASON, the
                // same selector as the QueueEventBridge typed-reason doors - a container
                // refusal takes E35, every true network reason keeps E15.
                val refusalCode = com.voxmachinaaudio.player.engine.queue.QueueEventBridge.dsdRefusalErrorCode(e.reason)
                return EngineError(
                    id = System.nanoTime(),
                    code = refusalCode,
                    // Collapsed leading sentence
                    // in summary, full teaching copy in detail — same
                    // split as the QueueEventBridge typed-reason doors.
                    summary = "${e.reason.collapsedSummaryLine()} [$refusalCode]",
                    detail = e.reason.userVisibleCopy(),
                    typedReason = e.reason,
                )
            }
            val raw = "${e.javaClass.simpleName}: ${e.message}"
            val msg = e.message ?: ""
            val (summary, code) = when {
                // Typed discrimination — checked before any message-substring match.
                // Fires on the ceiling-exceeded refusal, the probe-vs-native divergence refusal, and the native
                // open()-time channel-layout refusals (kUnsupportedChannels / kGroupInconsistent) raised in OpenFd.
                // `e.message` IS the summary, not a second paraphrase of it — every one of this exception's
                // construction sites (ceiling check, divergence compare, and the two native-open causes) builds a
                // listener-ready sentence naming the actual problem, so inventing a generic summary here would only
                // let the two drift apart. The full detail (`raw`, below) still carries the exception class name for
                // on-expand diagnostics.
                e is MultichannelWvdsdUnsupportedException
                    -> "Track skipped — ${e.message.orEmpty().ifBlank {
                        "WavPack-DSD channel layout could not be verified"
                    }}" to ErrorCode.SKIP_MULTICHANNEL_WVDSD
                // A resampler build that yields no handle (memory ceiling, or the
                // native build failing) is a typed refusal keyed by CLASS to E23. Every door ends at this arm with the
                // same exception: the constructor's own (a build that fails on the pacing thread) or the one admission
                // built from the two rates (SourceAdmissionResult.Rejected.resamplerRefusal, carried by the probe
                // outcome). The cold-start door calls this function on it directly; the queue's build and prewarm
                // doors and TransformationFactory THROW it, their callers catch, and the cold-start door's re-probe
                // brings it here. e.message is the listener-ready sentence.
                e is com.voxmachinaaudio.player.audio.transform.ResamplerBuildRefusedException
                    -> "Track skipped — ${e.message.orEmpty()}" to ErrorCode.SKIP_UNSUPPORTED
                // A DSD decimator build that yields no handle (a rate pair no plan
                // was designed for, a channel count or memory ceiling the core refuses) is the same shape of typed
                // refusal, keyed by CLASS to E23 as the resampler's is. e.message is the listener-ready sentence.
                e is com.voxmachinaaudio.player.audio.dsd.DsdDecimatorBuildRefusedException
                    -> "Track skipped — ${e.message.orEmpty()}" to ErrorCode.SKIP_UNSUPPORTED
                // A
                // DIFFERENT typed refusal from the WavPack one above — this fires from a
                // pure-Kotlin table lookup against a DSDIFF CHNL-declared 4CC list, never
                // a native-ABI cause. e.message already carries the listener-ready sentence.
                e is com.voxmachinaaudio.player.audio.transform.DsdiffChannelOrderRefusedException
                    -> "Track skipped — ${e.message.orEmpty().ifBlank {
                        "DSDIFF declared channel order could not be resolved"
                    }}" to ErrorCode.SKIP_MULTICHANNEL_DSDIFF_DECLARED
                // The transport's under-one-frame refusal is a typed
                // transport error, NOT a lost connection. Checked BEFORE the generic open-failed arm below, whose
                // text this message carries too ("Native transport open failed: <marker>"). The detail stays raw.
                msg.contains(ErrorCode.TRANSPORT_PACKET_BELOW_FRAME_MARKER)
                    -> ErrorCode.TRANSPORT_PACKET_BELOW_FRAME_SUMMARY to ErrorCode.TRANSPORT_ERROR
                // A SET_INTERFACE refusal whose errno is not device-gone is a refused
                // open of the stream (the sentence names no culprit), not a lost connection. Checked BEFORE the generic open-failed arm below;
                // a device-gone refusal falls through to it (E01).
                SetInterfaceRefusal.parse(msg)?.kind.let { it != null && it != SetInterfaceRefusal.Kind.DEVICE_GONE }
                    -> ErrorCode.SET_INTERFACE_REFUSED_SUMMARY to ErrorCode.TRANSPORT_ERROR
                msg.contains("Native transport write failed:") || msg.contains("Native DoP write failed:")
                    || msg.contains("Native transport open failed:") || msg.contains("Transport is not open")
                    -> "Connection to DAC lost" to ErrorCode.DAC_DISCONNECTED
                // The admission floor, keyed by CLASS (typed discrimination,
                // before any marker match - the exception's text carries the generic stall marker too).
                e is ModulatorUnsustainableAtAdmission
                    -> com.voxmachinaaudio.player.engine.regime.modulatedAdmissionFloorSummary(e.rate.displayName) to
                        ErrorCode.MODULATED_STALL
                // The modulated-stream stall fuse. Checked BEFORE the E02
                // "starvation" arm and keyed on a marker that shares no text with it. CAUSE-NEUTRAL by
                // design: it says the stream stalled, never why.
                // Thrown by the modulated session's stall fuse
                // (PacedStreamingSession.starvationMessageFor) and by the producer-failure raise.
                msg.contains(ErrorCode.MODULATED_STALL_MARKER)
                    -> "The modulated stream stalled — playback stopped." to ErrorCode.MODULATED_STALL
                msg.contains("starvation")
                    -> "File unreadable — no audio data produced" to ErrorCode.FILE_UNREADABLE
                msg.contains("Frame law violation:")
                    -> "Transport error — packet size mismatch" to ErrorCode.TRANSPORT_ERROR
                msg.contains("Integer bypass requires") || msg.contains("Source still not admissible")
                    -> "Format mismatch — track incompatible with current session" to ErrorCode.FORMAT_MISMATCH
                msg.contains("USB claim interface failed") || msg.contains("claimInterface")
                    -> "Cannot access DAC — another app may be using it" to ErrorCode.DAC_BUSY
                // The same shared summary the production
                // Coordinator route uses — one function, two callers.
                com.voxmachinaaudio.player.engine.SetCurRefusalCopy.matches(msg)
                    -> com.voxmachinaaudio.player.engine.SetCurRefusalCopy.summarize(msg)
                // A DSD-file producer's Error, raised at the consumer (ErrorCode.DSD_FILE_READ_FAILED_MARKER): no evidence
                // that the file is unsupported or corrupt, so it takes the cause-neutral sentence the coordinator's
                // table uses for the same marker (checked before the parse-failure arm below).
                msg.contains(ErrorCode.DSD_FILE_READ_FAILED_MARKER)
                    -> "DSD file could not be processed" to ErrorCode.TRANSPORT_ERROR
                // DSD container parse failures (DsfParseException / DffParseException)
                msg.contains("Not a DSF") || msg.contains("Not a DSDIFF") || msg.contains("Missing FS")
                    || msg.contains("Missing CHNL") || msg.contains("Missing DSD data")
                    || e.javaClass.simpleName.contains("ParseException")
                    -> "DSD file could not be read — unsupported or corrupt" to ErrorCode.TRANSPORT_ERROR
                // Decoder / file access failures — before ISE catch-all
                msg.contains("File not found")
                    -> "File not found — may have been moved or deleted" to ErrorCode.TRANSPORT_ERROR
                msg.contains("open failed:")
                    -> "File could not be decoded" to ErrorCode.TRANSPORT_ERROR
                e is IllegalStateException
                    -> "Playback error — engine state violation" to ErrorCode.PLAYBACK_ERROR
                e is NullPointerException
                    -> "Unexpected error during playback" to ErrorCode.PLAYBACK_ERROR
                else -> "Playback error" to ErrorCode.PLAYBACK_ERROR
            }
            return EngineError(
                id = System.nanoTime(),
                code = code,
                summary = "$summary [$code]",
                detail = raw,
            )
        }

        /**
         * Compute rate switch mode for per-track classification. Reachability only — this
         * function asks "is the requested rate advertised on this device", never "does the
         * bound endpoint need SET_CUR" (that is the configurator's D0 concern). See USB Audio 1.0 §5.2.3.2.3.1 (completeness); the continuous-range
         * entitlement this reachability consults is USB Audio Data Formats 1.0 §2.2.5 Tables 2-1/2-2.
         *
         * - PROVEN: registry says rateSwitchPrior=KNOWN_SWITCHABLE
         * - UAC1_PROVISIONAL: UAC1 device, rate advertised (discrete OR within continuous
         *   range), not baseline, no prior failure. Reachable ⟹ provisional; configurator
         *   decides SET_CUR (D0-set) vs SET_INTERFACE-only (D0-clear), post-`sink.open()`.
         * - UAC2_PROVISIONAL: UAC2 device, GET_RANGE witnessed (`clockRangeQuerySucceeded`),
         *   rate advertised, not baseline, no prior failure. Pre-session SET_CUR probe.
         * - BASELINE_LOCKED: no evidence, registry-locked, not advertised, baseline, or
         *   provisional already failed this connection.
         */
        fun computeRateSwitchMode(
            quirkProfile: com.voxmachinaaudio.player.audio.device.DeviceQuirkProfile,
            scanResult: ScannerResult?,
            sourceRateHz: Int,
            scanRateHz: Int,
            provisionalRejectedRates: Set<Int>,
        ): RateSwitchMode {
            val profiles = scanResult?.profiles ?: emptyList()
            // Reuse the already-computed canonical per-profile truth (DescriptorProfile.isUac1
            // = !isUac2, i.e. audioSpecVersion < 0x0200, set at DescriptorScanner assemble).
            // Device-global: all profiles of one device agree. Do NOT re-derive a device-level
            // threshold. Consume the published field; .any is false on empty profiles, which is
            // correctly unreachable.
            val isUac1 = profiles.any { it.isUac1 }
            // Reachability vocabulary shared by EVERY in-band gate: advertised iff discrete-set
            // membership OR within any alt's continuous range.
            fun advertised(r: Int) =
                profiles.any { r in it.sampleRates || it.continuousRange?.contains(r) == true }
            return when {
                quirkProfile.setCurBehavior ==
                    com.voxmachinaaudio.player.audio.device.SetCurBehavior.SKIP ->
                    RateSwitchMode.BASELINE_LOCKED                                       // A
                quirkProfile.rateSwitchPrior ==
                    com.voxmachinaaudio.player.audio.device.RateSwitchPrior.KNOWN_LOCKED ->
                    RateSwitchMode.BASELINE_LOCKED                                       // B
                quirkProfile.rateSwitchPrior ==
                    com.voxmachinaaudio.player.audio.device.RateSwitchPrior.KNOWN_SWITCHABLE ->
                    RateSwitchMode.PROVEN                                                // C
                sourceRateHz in provisionalRejectedRates -> RateSwitchMode.BASELINE_LOCKED  // D
                sourceRateHz == scanRateHz -> RateSwitchMode.BASELINE_LOCKED             // E
                !advertised(sourceRateHz) -> RateSwitchMode.BASELINE_LOCKED              // F
                isUac1 -> RateSwitchMode.UAC1_PROVISIONAL                                // G
                scanResult?.clockRangeQuerySucceeded == true ->
                    RateSwitchMode.UAC2_PROVISIONAL                                      // I
                else -> RateSwitchMode.BASELINE_LOCKED                                   // J
            }
        }
    }


    /** Tracked session creation coroutine. Serializes rapid track switches
     *  to prevent concurrent nativeOpenIsoOutput calls on the singleton native transport.
     *  Written only under [installLock] (the launch-decision latch
     *  and [cancelSessionCreationJob]); read from IO/Main. */
    @Volatile private var sessionCreationJob: Job? = null

    /**
     * The active [HotSwappableResamplerSource] for the current float session.
     * Non-null iff a float session was built with [buildFloat] and published by
     * [installBuild]. Nulled in teardown paths alongside [setActiveSwappableSource].
     * Pacing-thread-owned after session start; written on session-creation thread.
     */
    @Volatile internal var sessionResampler: HotSwappableResamplerSource? = null


    private val currentProfiles: List<DescriptorProfile>
        get() = usbConnectionManager.currentProfiles

    private val currentDevice: UsbDevice?
        get() = usbConnectionManager.currentDevice

    private val currentConnection: UsbDeviceConnection?
        get() = usbConnectionManager.currentConnection

    private val currentSpec: StreamSpec?
        get() = usbConnectionManager.currentSpec

    private val currentDsdProfile: com.voxmachinaaudio.player.audio.dsd.DsdCapabilityScanner.DacDsdProfile?
        get() = usbConnectionManager.currentDsdProfile

    private val digitalVolumeDb: Float
        get() = gainController.digitalVolumeDb

    private val channelBalanceLeftDb: Float
        get() = gainController.channelBalanceLeftDb

    private val channelBalanceRightDb: Float
        get() = gainController.channelBalanceRightDb

    private val eqConfiguration: com.voxmachinaaudio.player.engine.dsp.EqConfiguration?
        get() = dspChainManager.eqConfiguration

    private val crossfeedConfiguration: com.voxmachinaaudio.player.engine.dsp.CrossfeedConfiguration?
        get() = dspChainManager.crossfeedConfiguration

    private val auditoryCompConfiguration: com.voxmachinaaudio.player.engine.dsp.AuditoryCompConfiguration?
        get() = dspChainManager.auditoryCompConfiguration

    private var activeEqProcessor: com.voxmachinaaudio.player.engine.dsp.EqProcessor?
        get() = dspChainManager.activeEqProcessor
        set(value) { dspChainManager.activeEqProcessor = value }

    private var activeConvolverProcessor: com.voxmachinaaudio.player.engine.dsp.ConvolverProcessor?
        get() = dspChainManager.activeConvolverProcessor
        set(value) { dspChainManager.activeConvolverProcessor = value }

    private var activeCrossfeedProcessor: com.voxmachinaaudio.player.engine.dsp.CrossfeedProcessor?
        get() = dspChainManager.activeCrossfeedProcessor
        set(value) { dspChainManager.activeCrossfeedProcessor = value }

    private var activeAuditoryCompProcessor: com.voxmachinaaudio.player.engine.dsp.AuditoryCompProcessor?
        get() = dspChainManager.activeAuditoryCompProcessor
        set(value) { dspChainManager.activeAuditoryCompProcessor = value }

    private var activeDspProcessingRateHz: Int
        get() = dspChainManager.activeDspProcessingRateHz
        set(value) { dspChainManager.activeDspProcessingRateHz = value }


    /**
     * The one lock. Cancel excludes publish:
     * [cancelSessionCreationJob], the launch-decision latch in [executeCreateSession]
     * and the installer's three locked sections ([installBuild] 1/3/5) all take it, so
     * after a cancel returns no locked section can begin and none is in progress
     * Lock order, complete: `installLock → coordinator monitor` (only
     * [isLaunchAborted] at entry; the locked sections never dispatch) and
     * `installLock → {eq,convolver,crossfeed,auditoryComp}HotSwapLock → nativeCallLock`
     * (section 3's [DspChainManager.adoptSessionProcessors], bounded native destroys —
     * the named exception). No reverse path exists.
     *
     * NO call to [publishTerminal] may sit inside a `synchronized(installLock)` block:
     * its coordinator dispatch can synthesize the held successor's `CreateSession`
     * and run that launch's whole synchronous pre-launch on the calling thread.
     * The shape at every site is decide under the lock → leave the lock → drop
     * locals → publish. Pinned (SingleLifecycleSourceGrepTest).
     *
     * CALLER CENSUS: the lock is entered by
     * (i) [executeCreateSession]'s entry; (ii) the launch decision; (iii)
     * [cancelSessionCreationJob] — reached from
     * `SessionLifecycleManager.executeStopSession` / `executeInvalidateSession` and
     * from PlaybackEngine teardown, i.e. from Main, from queue coroutines, AND from the
     * pacing thread itself via `QueueEventBridge.drainPostCallbackCommands` →
     * `executeQueueStopSession` → `StopRequested`; (iv) the installer's sections
     * 1/3/5. Section 3 holds it across four processor `destroy()` calls, each bounded
     * by at most one in-flight `process()` block under `nativeCallLock` — the
     * pacing-thread wait is therefore bounded but real. Any future addition to a
     * locked section must re-justify itself against that caller.
     */
    private val installLock = Any()

    /**
     * One launch. Created as the FIRST statement of
     * [executeCreateSession] under [installLock]; carried by
     * [SessionCreationContext.launch] into the builders and the installer.
     *
     * @property epoch the coordinator's launch epoch carried on `CreateSession`.
     * @property guard THIS launch's network-open guard — it exists before the
     *   provisional probe, so a StopSession's cancel reaches the probe window; every
     *   consult in the body reads it through [SessionCreationContext.openGuard].
     * @property startMark the diagnostics start mark current at entry; every terminal
     *   this launch publishes rides a mark-guarded clear.
     */
    private class Launch(
        val epoch: Long,
        val guard: com.voxmachinaaudio.player.network.stream.NetworkOpenGuard,
        val startMark: Long,
    ) {
        /** The one-terminal-per-launch CAS gate. First publisher wins. */
        val terminal = java.util.concurrent.atomic.AtomicBoolean(false)

        /**
         * The prewarm payload this launch claimed at context creation,
         * held until the build adopts it or a section releases it — exactly one owner
         * at any instant, released at most once.
         */
        val claimedPayload = java.util.concurrent.atomic.AtomicReference<SessionPayload?>(null)

        /** Release the claimed payload if this launch still owns it. Idempotent. */
        fun releaseClaimedPayload() {
            claimedPayload.getAndSet(null)?.release()
        }

        /** Ownership of the claimed payload passed to the build (adopted). */
        fun forgetClaimedPayload() {
            claimedPayload.set(null)
        }
    }

    /**
     * The launch most recently entered. Its guard is what
     * [cancelSessionCreationJob] cancels; [currentLaunchTerminalGate] hands its
     * terminal gate to the SLM at start. Written only under [installLock].
     */
    @Volatile private var currentLaunch: Launch? = null

    /**
     * The launch whose coroutine is [sessionCreationJob]. Consulted by the
     * launch-decision tripwire. Written only under [installLock].
     */
    @Volatile private var sessionCreationJobLaunch: Launch? = null

    /**
     * Cancel any in-flight session creation launch. Called by PlaybackEngine teardown
     * paths and by `SessionLifecycleManager.executeStopSession`
     * BEFORE `activeSession?.stop()`, unconditionally. Under [installLock]: after
     * this returns no locked installer section can begin and none is in progress.
     */
    fun cancelSessionCreationJob() {
        synchronized(installLock) {
            sessionCreationJob?.cancel()
            // Job.cancel() never interrupts a blocking Call.execute() and the builder
            // tree has no suspension points — cancel the in-flight network open
            // directly so teardown does not wait out the full connect/read timeout.
            currentLaunch?.guard?.cancel()
            // Between a successor's entry
            // (`currentLaunch = created`) and its launch decision the two name different
            // launches — cancel the running job's own guard too (an idempotent latch).
            sessionCreationJobLaunch?.guard?.cancel()
            sessionCreationJob = null
        }
    }

    /**
     * The one terminal gate per launch. Every
     * coordinator terminal a launch can produce passes here: the entry abort, the
     * launch-decision abort, every failure publication (pre-launch ladder, builders,
     * the outer catch via [failLaunch]), the installer's drops, the CE catch, and the
     * pacing loop's `finally` through [currentLaunchTerminalGate]. The first wins and
     * is never rewritten; a second is logged and suppressed.
     *
     * A cancelled launch must report: a successor's own `SessionCreated` can no longer
     * carry the FSM out of STOPPING. A CANCELLED terminal is `Log`-only, never a
     * toast. No queue-side event rides a cancelled launch — the queue coordinator's
     * own jump/skip/stop handlers write its bookkeeping at command-issue time, and a
     * CANCELLED `QueueEvent.SessionTerminated` whose generation "matches" would clear
     * the SUCCESSOR's flag. Genuine failures keep their queue-side dispatch as before.
     *
     * Never call under [installLock]: the coordinator dispatch can run the held
     * successor's whole synchronous pre-launch on this thread.
     *
     * By construction exactly ONE party publishes each launch's
     * coordinator terminal: the launch itself (entry abort, launch-decision abort, the
     * BASELINE_LOCKED re-entry consult, [failLaunch], the entry catch of [executeCreateSession],
     * installer sections 1/3/5(c)) OR
     * the SLM pacing loop's `finally` through [currentLaunchTerminalGate] (sections
     * 5(a)/5(b), decided by the SLM's start-ownership claim) — the CAS below remains a
     * tripwire only.
     */
    private fun publishTerminal(launch: Launch, outcome: SessionOutcome, detail: String? = null) {
        if (!launch.terminal.compareAndSet(false, true)) {
            Log.w(TAG, "Launch ${launch.epoch}: second terminal ($outcome) suppressed — the first stands (Single Lifecycle INV-11)")
            return
        }
        diagnosticsPublisher.clearSessionStarting(launch.startMark)
        dispatchCoordinatorEvent(CoordinatorEvent.SessionTerminated(outcome, detail))
    }

    /**
     * Classify a thrown fault. A fault inside a launch the
     * listener already abandoned (guard cancelled) is witnessed in the log and never
     * hidden, but it is not the listener's fault to see: no toast, CANCELLED to the FSM.
     * A fault in a live launch is ERROR with its inbox entry.
     * The generic ERROR branch below carries no queue-side dispatch.
     *
     * Three typed faults of the modulated family take their own routes here, in the one live-fault
     * branch (so the launch guard is consulted once, not again): [ModulatorUnsustainableAtAdmission]
     * steps the Engine down by a restart published AFTER this launch's terminal (the restart itself hops
     * to the Engine's command context, never running inside this catch), or halts typed at the floor;
     * [PrewarmColdBuildFailed] takes the ORDINARY cold-path failure route (skip card, rejection
     * ladder, SKIPPED) - a track whose pipeline cannot be built is a skipped track, not an engine fault;
     * and [ModulatedSourceRateRefused] (the decoder opened at a rate other than the classified one)
     * refuses the TRACK on the creed's source-rate reason: the classifier's own card, one rejection
     * pushed into the ladder, and a skip terminal.
     */
    private fun failLaunch(launch: Launch, error: Exception, detail: String? = null) {
        if (launch.guard.isCancelled) {
            // VoxLog.e is the bounded stack-trace logger — android.util.Log
            // with a throwable routes through getStackTraceString, which VoxLog's own KDoc
            // names as an OOM risk precisely on a JobCancellationException.
            VoxLog.e(TAG, "Launch ${launch.epoch} superseded; fault witnessed, not surfaced", error)
            publishTerminal(launch, SessionOutcome.CANCELLED, null)
        } else {
            // A claimed prewarm no arm could adopt was released and its cold build did not come
            // back Ready. A track whose pipeline cannot be built is a skipped track (skip card, ladder, SKIPPED),
            // not an engine fault.
            if (error is PrewarmColdBuildFailed) {
                skipTrackAfterColdBuildFailure(launch)
                return
            }
            if (error is ModulatedSourceRateRefused) {
                skipTrackAfterSourceRateRefusal(launch, error)
                return
            }
            // A live launch whose first fill proved its rate unsustainable steps the creed
            // down BY RESTART (at the pending start position, both carriers preserved) after this
            // launch's own terminal. With no lower rate it falls through: the class-keyed humanizer arm
            // names the floor, so the halt is the typed E17 (never E02). A creed left during the fill is
            // not the floor: the Engine hands back the same restart (no cap, no confession) and the track
            // is rebuilt cold under the live policy, so this branch never states a floor that was not reached.
            if (error is ModulatorUnsustainableAtAdmission) {
                val restart = modulatedAdmissionStepDown(error)
                if (restart != null) {
                    Log.w(TAG, "Launch ${launch.epoch}: first fill unsustainable at ${error.rate.displayName} " +
                        "(modulator load ${"%.2f".format(error.modulatorLoad)}) - restarting at the stepped-down rate")
                    publishTerminal(launch, SessionOutcome.CANCELLED)
                    restart()
                    return
                }
            }
            VoxLog.e(TAG, "Session creation failed", error)
            addCoordinatorEngineError(humanizeSessionError(error))
            publishTerminal(launch, SessionOutcome.ERROR, detail)
        }
    }

    /**
     * The ordinary cold-path failure route for a pipeline that could not be built
     * ([PrewarmColdBuildFailed]): the same skip card the queue's own cold path raises for a pipeline
     * build failure, one rejection pushed into the ladder (a null reason: no typed cause in hand), and
     * the launch's terminal - SKIPPED below the halt threshold, ERROR with the halt copy at it - published
     * through the launch's gate and then the queue's, exactly as this dispatcher's other pre-assembly
     * skips. Never a bare fault: the listener's queue advances.
     */
    private fun skipTrackAfterColdBuildFailure(launch: Launch) {
        val request = orchestrator()?.request()
        orchestrator()?.cleanup()
        addCoordinatorError(
            request?.let { com.voxmachinaaudio.player.engine.queue.humanizedPipelineSkipMessage(it) }
                ?: "Track skipped - the file is missing or was deleted. Refresh the Census.",
        )
        finishLaunchAsSkip(launch, recordRejection(null))
    }

    /**
     * The decoder of a modulated launch opened at a rate other than the one the track was classified at
     * ([ModulatedSourceRateRefused]): the TRACK is refused on the creed's source-rate reason,
     * with the very card the classifier's own refusal raises (E36, the decoder's rate in the words), one
     * classification rejection pushed into the ladder, and the launch's terminal published as a skip.
     */
    private fun skipTrackAfterSourceRateRefusal(launch: Launch, error: ModulatedSourceRateRefused) {
        val request = orchestrator()?.request()
        val meta = orchestrator()?.sourceMetadata()
        orchestrator()?.cleanup()
        val displayName = request?.displayName ?: "unknown"
        val card = meta?.let {
            rejectionEngineError(error.reason, it.copy(sampleRateHz = error.decoderRateHz), displayName, request?.artist, currentDsdProfile)
        }
        if (card != null) {
            addCoordinatorEngineError(card)
        } else {
            addCoordinatorError("Track skipped — $displayName — The ${ErrorCode.MODULATED_POLICY_PHRASE} cannot carry this source")
        }
        finishLaunchAsSkip(launch, recordClassifyRejection(error.reason))
    }

    /**
     * Publishes the terminal of a launch that refused its own track before assembly: SKIPPED below the
     * ladder's halt threshold, ERROR with the halt copy at it - through the launch's gate and then the
     * queue's, as this dispatcher's other pre-assembly skips do.
     */
    private fun finishLaunchAsSkip(launch: Launch, trip: com.voxmachinaaudio.player.engine.queue.RejectionLadder.TripVerdict?) {
        if (trip != null) {
            val haltMessage = com.voxmachinaaudio.player.engine.queue.rejectionLadderHaltMessage(
                trip.allAuth, trip.freshestReason, trip.allCreedRefusals,
            )
            addCoordinatorError(haltMessage)
            publishTerminal(launch, SessionOutcome.ERROR, haltMessage)
            dispatchSessionTerminatedWithStartClear(QueueEvent.SessionTerminated(SessionOutcome.ERROR, 0L), launch.startMark)
        } else {
            publishTerminal(launch, SessionOutcome.SKIPPED, null)
            dispatchSessionTerminatedWithStartClear(QueueEvent.SessionTerminated(SessionOutcome.SKIPPED, 0L), launch.startMark)
        }
    }

    /** The rate of the source this launch plays, or null when no source is probed: the key the effective creed rate is derived for. */
    private fun launchSourceRateHz(): Int? = orchestrator()?.sourceMetadata()?.sampleRateHz

    /**
     * The pacing loop's terminal is the launch's terminal
     * too. `SessionLifecycleManager.executeStartSession` reads this inside the
     * installer's section-4 cascade, on the launch's own thread, when [currentLaunch]
     * is that launch by construction (a successor enters only after this launch's
     * terminal, or is held/refused by the FSM until then); the pacing loop's `finally`
     * invokes the returned gate so the post-start terminal passes [publishTerminal].
     * Chosen over a field on `CoordinatorEvent.SessionCreated` to keep the coordinator's
     * events free of dispatcher-private types.
     */
    fun currentLaunchTerminalGate(): ((SessionOutcome, String?) -> Unit)? =
        currentLaunch?.let { launch ->
            { outcome: SessionOutcome, detail: String? -> publishTerminal(launch, outcome, detail) }
        }

    /**
     * Single funnel for every
     * `QueueEvent.SessionTerminated` this dispatcher emits.
     *
     * The bridge choke point (`QueueEventBridge.dispatchQueueEvent`) does not
     * clears the typed starting phase for null-mark terminals, so this funnel
     * owns the clear: it resolves the starting phase with the mark captured at
     * the dispatching flow's ENTRY ([EngineDiagnosticsPublisher.currentSessionStartMark]),
     * then dispatches the terminal. The mark guard makes a STALE flow's clear a
     * no-op — a superseded [executeCreateSession] instance (its launched job's
     * try-body has no suspension point, so `sessionCreationJob?.cancel()` cannot
     * stop a Guardrail-2 abort already in flight) finds a newer mark at the
     * publisher and leaves the NEWER start's STARTING glowing. A current flow's
     * clear behaves exactly as the old choke-point clear did. All of this
     * dispatcher's terminal sites are pre-assembly aborts (the session was never
     * adopted, so [EngineDiagnosticsPublisher.setStaticTier] never resolved the
     * attempt) — the clear here is what resolves them; were a post-assembly site
     * ever routed through, its clear would be a harmless double-clear (already
     * IDLE).
     */
    private fun dispatchSessionTerminatedWithStartClear(
        event: QueueEvent.SessionTerminated,
        startMarkAtEntry: Long,
    ) {
        diagnosticsPublisher.clearSessionStarting(startMarkAtEntry)
        dispatchQueueEvent(event)
    }


    /** Context bundle for domain-routed session creation. Assembled once in the preamble,
     *  consumed by the dispatched builder. No nullable source — each builder acquires its own. */
    private data class SessionCreationContext(
        val device: UsbDevice,
        val connection: UsbDeviceConnection,
        val profile: DescriptorProfile,
        val spec: StreamSpec,
        val prewarmPayload: SessionPayload?,
        val prewarmSourceMetadata: SourceMetadata?,
        val prewarmTargetFrames: Long,
        val prewarmFileDurationMs: Long?,
        val digitalVolumeEnabled: Boolean,
        // Channel Balance: per-channel attenuation captured at
        // session creation time, threaded into SessionFactory's `quantized`
        // derivation for integer bypass paths and into RenderTruth.PcmRender
        // for the BALANCE pipeline-card row.
        val channelBalanceLeftDb: Float,
        val channelBalanceRightDb: Float,
        // THIS launch's open guard
        // (`launch.guard`), carried by the context so every network open and every
        // consult in the body reads its OWN guard — never a lane field a supersede
        // may have reassigned.
        val openGuard: com.voxmachinaaudio.player.network.stream.NetworkOpenGuard,
        // The owning launch — its terminal gate and its
        // claimed prewarm payload travel with the context into the installer.
        val launch: Launch,
        // The ONE policy base of this session build, captured once in the
        // preamble of [executeCreateSession]: the policy the spec was CLASSIFIED under or, for a
        // scan-probe spec that carries none, the live policy at that instant. Non-null. Every build-arm policy read
        // resolves to it (the cold build's Wide conform, the integer admission, the processor-chain enablers, the
        // fidelity stamps), so a flip after the capture cannot tear one build across two policies.
        val assemblyPolicy: FidelityPolicy,
        // The classified-under policy as the track actually carried it: null for a scan-probe spec (null is ineligible
        // for the Passage). Read ONLY to stamp the session's own classification; every build read uses [assemblyPolicy].
        val policyClassifiedUnder: FidelityPolicy?,
        // The cold start's tempered resolution, seeding the float build's stage (null: none).
        val temperedAtStart: com.voxmachinaaudio.player.data.loudness.TemperedResolution? = null,
        // The room's intent as this build read it, ONCE, right after the adoption gate rose (the wanted
        // configuration and the wanted IR together); the float build reads the room from it, never from the live engine.
        val roomIntent: DspChainManager.RoomIntent,
    )

    /**
     * Result of building a cold DSD payload for queue StartTrack.
     */
    private data class DsdPayloadResult(
        val payload: SessionPayload.StreamPayload,
        val targetFrames: Long,
        val fileDurationMs: Long?,
        val sourceMetadata: SourceMetadata,
    )


    /**
     * Create the session for the launch named by [epoch].
     *
     * Shape: (0) Before any record: a DSD launch whose tempered row is not in hand is
     * deferred ([deferForTemperedRead]) and returns here with NO [Launch] record for the bounded read (at most the
     * cold-read timeout); its re-entry, [temperedSettled] true and only while it is still the newest epoch, starts
     * again at (1), so its record, its abort check and its start mark are all taken at the re-entry.
     * (1) FIRST statement of a launch that proceeds, under [installLock]: create this launch's [Launch]
     * record and publish it as [currentLaunch] — the guard exists before the probe —
     * then, still locked, ask the coordinator [isLaunchAborted]; leave the lock; an
     * aborted launch reports CANCELLED through [publishTerminal] and returns.
     * (2) The synchronous pre-launch section (device/spec guards, DSP override, the
     * provisional probe), every terminal of which passes the launch's gate.
     * (3) The launch decision under the lock: the prior job is cancelled through the
     * same section as [cancelSessionCreationJob] (the single-flight latch, now a
     * tripwire), and the coroutine is launched only if THIS launch's guard is still
     * live; a cancelled launch reports CANCELLED after leaving the lock.
     * (4) Inside the coroutine: the prewarm slot is claimed atomically at context
     * creation (the one shared write a launch performs before its builders), a
     * pure builder assembles a [SessionBuild], and [installBuild] publishes it.
     *
     * [rateSwitchOverride] non-null marks the BASELINE_LOCKED self re-entry from the
     * provisional probe. It runs under the SAME epoch (the coordinator issued one
     * `CreateSession`) and creates its own [Launch] record, which becomes current; the
     * outer invocation returns immediately after the re-entry and publishes nothing.
     *
     * [wideTargetCapture] non-null is the re-entry's carrier for the outer launch's Wide capture, the
     * target as the listener held it: the re-entry's latch compare reads it, and its DSP decision resolves
     * the pair from it with the refused rate cleared ([resolveWideOutputPair]).
     *
     * The entry catch: for an Exception thrown by the synchronous section ([createSessionBody]),
     * on every entry (the coordinator command, inline or released from a hold, the deferred re-entry and the
     * BASELINE_LOCKED re-entry, each a call of this function), it ends the open record of this epoch whose terminal is
     * not yet published: CANCELLED when its guard was cancelled, otherwise the unclaimed prewarm payload is released,
     * the pending DV snapshot cleared and the track skipped by [skipTrackAfterColdBuildFailure]. An Exception raised
     * when no record of this epoch is open, or after its terminal is set, is rethrown to the caller. A cancellation is
     * rethrown.
     */
    fun executeCreateSession(
        epoch: Long,
        rateSwitchOverride: RateSwitchMode? = null,
        wideTargetCapture: com.voxmachinaaudio.player.common.WideOutputTarget? = null,
        // True on the re-entry of a launch deferred for its tempered row read.
        temperedSettled: Boolean = false,
    ) {
        try {
            createSessionBody(epoch, rateSwitchOverride, wideTargetCapture, temperedSettled)
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            // Every throw of the body precedes the adopting claim (inside the launched coroutine), so the payload
            // released here is this launch's unclaimed one.
            val launch = currentLaunch?.takeIf { it.epoch == epoch && !it.terminal.get() }
            when {
                launch == null -> {
                    VoxLog.e(TAG, "Launch $epoch: pre-launch fault with no open launch record - rethrown to the caller", e)
                    throw e
                }
                launch.guard.isCancelled -> {
                    VoxLog.e(TAG, "Launch $epoch superseded; pre-launch fault witnessed, not surfaced", e)
                    publishTerminal(launch, SessionOutcome.CANCELLED, null)
                }
                else -> {
                    VoxLog.e(TAG, "Launch $epoch: pre-launch fault - the track is skipped", e)
                    claimPrewarmPayload()?.release()
                    consumePendingDvSnapshot()
                    skipTrackAfterColdBuildFailure(launch)
                }
            }
        }
    }

    /** The body of [executeCreateSession], whose entry catch ends the launch it can name. */
    private fun createSessionBody(
        epoch: Long,
        rateSwitchOverride: RateSwitchMode?,
        wideTargetCapture: com.voxmachinaaudio.player.common.WideOutputTarget?,
        temperedSettled: Boolean,
    ) {
        if (rateSwitchOverride == null && !temperedSettled) {
            newestCreateEpoch = epoch
            if (deferForTemperedRead(epoch)) return
        }
        val (launch, abortedAtEntry) = synchronized(installLock) {
            val created = Launch(
                epoch = epoch,
                guard = com.voxmachinaaudio.player.network.stream.NetworkOpenGuard(),
                // Attribute every terminal this launch publishes to the start attempt
                // current at ENTRY: a stale launch's
                // clear finds a newer mark and no-ops, so a newer start's STARTING survives.
                startMark = diagnosticsPublisher.currentSessionStartMark(),
            )
            currentLaunch = created
            created to isLaunchAborted(epoch)
        }
        if (abortedAtEntry) {
            Log.i(TAG, "Launch $epoch aborted at entry — a StopSession interrupted it before its guard existed (Single Lifecycle A2)")
            publishTerminal(launch, SessionOutcome.CANCELLED)
            return
        }

        // Fast-halt carve-out: a null currentDevice or currentConnection
        // means the DAC was unplugged mid-queue (or never present). Terminal for the
        // entire queue — laddering through the ladder's threshold-many tracks just to
        // halt is noise. Skip the rejection ladder; dispatch ERROR
        // immediately so the user sees one halt card instead of multiple skip cards.
        // The spec-null case below keeps the ladder — spec-null is a race-shaped
        // failure that may recover; device/connection-null is genuinely terminal.
        val device = currentDevice ?: run {
            resetRejectionLadder()
            addCoordinatorError("Playback halted — DAC disconnected.")
            publishTerminal(launch, SessionOutcome.ERROR, "Playback halted — DAC disconnected.")
            dispatchSessionTerminatedWithStartClear(
                QueueEvent.SessionTerminated(SessionOutcome.ERROR, 0L), launch.startMark)
            return
        }
        val connection = currentConnection ?: run {
            resetRejectionLadder()
            addCoordinatorError("Playback halted — DAC connection lost.")
            publishTerminal(launch, SessionOutcome.ERROR, "Playback halted — DAC connection lost.")
            dispatchSessionTerminatedWithStartClear(
                QueueEvent.SessionTerminated(SessionOutcome.ERROR, 0L), launch.startMark)
            return
        }
        // Per-track override (SOURCE_MATCHING/BIT_PERFECT) takes precedence over scan-time spec.
        val trackClassifiedSpec = getSessionOverrideSpec()
        val spec = trackClassifiedSpec ?: currentSpec ?: run {
            val displayName = orchestrator()?.request()?.displayName ?: "unknown"
            addCoordinatorError("Track skipped — no playback spec available ($displayName)")
            // No typed ProbeFailureReason at this site — null (safe-direction).
            val specTrip = recordRejection(null)
            if (specTrip != null) {
                val haltMessage = com.voxmachinaaudio.player.engine.queue.rejectionLadderHaltMessage(specTrip.allAuth, specTrip.freshestReason)
                addCoordinatorError(haltMessage)
                publishTerminal(launch, SessionOutcome.ERROR, haltMessage)
                dispatchSessionTerminatedWithStartClear(
                QueueEvent.SessionTerminated(SessionOutcome.ERROR, 0L), launch.startMark)
            } else {
                publishTerminal(launch, SessionOutcome.SKIPPED, null)
                dispatchSessionTerminatedWithStartClear(
                QueueEvent.SessionTerminated(SessionOutcome.SKIPPED, 0L), launch.startMark)
            }
            return
        }
        setSessionOverrideSpec(null)  // Consumed — clear for next track
        // A song really starts here (the launch passed its entry, device, connection and spec guards), so a
        // startup restore of the saved room still pending is out of time: dropped now, before the room's intent is first read below
        // (no-op when none is pending). The tempered deferral returns above without reading the room; its re-entry passes this point.
        // Nothing waits for the restore. The BASELINE_LOCKED re-entry is spawned only after this point, so its call is a no-op.
        dspChainManager.abandonRoomRestore()
        // The policy this spec was CLASSIFIED under - the `policy` stamped on the published
        // selection the per-track classify set beside the override spec. A spec from the scan probe (no override
        // spec; the probe stamps WIDE) carries none, and the base takes the live policy at this instant.
        // [assemblyPolicy] is the session's ONE policy base, captured once, here, and
        // non-null. It is carried on the context and handed to the early override, the DV leg, the in-lock revalidation
        // and the latch-clear (as its classified-under policy: the clear compares it against the live policy, so
        // a flip after this capture leaves the latch set, for a scan-probe spec as for any other).
        // The nullable classified-under policy is KEPT beside the non-null base: it alone answers "was this track actually
        // classified" (null is ineligible, the live preference never grants a hold).
        val policyClassifiedUnder: FidelityPolicy? = if (trackClassifiedSpec != null) {
            (currentRegimeSelection() as? RegimeSelection.Selected)?.policy
        } else null
        val assemblyPolicy: FidelityPolicy = policyClassifiedUnder ?: fidelityPolicyLive()

        // The snapshot and the session's policy are read TOGETHER, here,
        // once. The pending snapshot may have been captured under a different policy than the one the
        // session is built under; [effectiveDvLeg] closes it on that policy's software-volume posture. Both
        // [maybeOverrideDsdSpecForDsp] calls (the early one below and the in-lock one in runLaunch)
        // receive this one value, so they cannot disagree about it.
        val dvEnabled = effectiveDvLeg(
            dvSnapshot = consumePendingDvSnapshot() ?: digitalVolumeEnabledLive(),
            policy = assemblyPolicy,
        )
        // The room's intent (the wanted configuration and the wanted IR), read here, together, under the
        // engine's hot-swap lock, so no delta act can fall between the two reads. THIS read feeds the early override below ONLY:
        // the float build reads its own, taken in runLaunch right after the adoption gate rises (after the prior-job join, so an
        // act that landed during that wait is present from frame 0). Guardrail 2's in-lock call reads the LIVE intent
        // (lock-free: it runs under classificationInputLock), so a room act mid-build can still diverge.
        val roomIntentAtAssemblyStart = dspChainManager.roomIntentSnapshot()

        // Guardrail 1: early DSP override decision.
        val overrideAtAssemblyStart = dsdTransportOverrideLive()
        val wideTargetAtAssemblyStart = wideTargetCapture
            ?: (currentRegimeSelection() as? RegimeSelection.Selected)?.wideOutputTargetSnapshot
            ?: wideOutputTargetLive()
        // The pair the DSP decision resolves: a rate the DAC refused on this connection resolves Auto. The refused
        // set is snapshotted once, here, so the early and in-lock decisions agree. The latch compare below keeps
        // the un-neutralized capture.
        val refusedRatesAtAssemblyStart = provisionalRejectedRates()
        // Whether this DSD track resolves to a running stage, snapshotted ONCE from
        // the rows in hand (a launch deferred for its read re-entered with it in hand), so the early and in-lock
        // decisions below agree.
        // The notch is read once here and recorded at assembly, so the session's first snapshot compares the notch the
        // regime was decided at (null for a PCM payload).
        val temperedNotchAtAssemblyStart: Int? = if (isDsdPayload(spec)) temperedSliderLive() else null
        val temperedResolvableAtAssemblyStart = temperedNotchAtAssemblyStart != null &&
            temperedResolvableHeld(launchSongId(), assemblyPolicy, temperedNotchAtAssemblyStart)
        val earlyOverrideResult = maybeOverrideDsdSpecForDsp(
            spec, dvEnabled, wideTargetAtAssemblyStart, refusedRatesAtAssemblyStart, assemblyPolicy,
            temperedResolvable = temperedResolvableAtAssemblyStart,
            roomIntent = roomIntentAtAssemblyStart,
        )
        if (earlyOverrideResult is DspOverrideResult.Refused) {
            Log.w(TAG, "DSD DSP override: the PCM fallback is refused (${earlyOverrideResult.reason}) — track rejected (caller-thread early path)")
            // A rejected launch releases the payload it would have
            // claimed — the halt path (max consecutive rejections) and the last track of
            // a non-repeating queue issue no further StartTrack to swap it out.
            claimPrewarmPayload()?.release()
            // The classifier's typed refusal, through the one reason-to-text table the baseline re-classify uses.
            val earlySourceMeta = orchestrator()?.sourceMetadata()
            val earlyName = orchestrator()?.request()?.displayName ?: "unknown"
            val earlyArtist = orchestrator()?.request()?.artist
            val earlyTyped = earlySourceMeta?.let {
                rejectionEngineError(earlyOverrideResult.reason, it, earlyName, earlyArtist, currentDsdProfile)
            }
            if (earlyTyped != null) {
                addCoordinatorEngineError(earlyTyped)
            } else if (earlySourceMeta != null) {
                addCoordinatorError(humanizeRejection(earlyOverrideResult.reason, earlySourceMeta, earlyName, earlyArtist, currentDsdProfile))
            } else {
                addCoordinatorError("Track skipped — incompatible with current DAC configuration ($earlyName)")
            }
            val dspOverrideTrip = recordClassifyRejection(earlyOverrideResult.reason)
            if (dspOverrideTrip != null) {
                val haltMessage = com.voxmachinaaudio.player.engine.queue.rejectionLadderHaltMessage(dspOverrideTrip.allAuth, dspOverrideTrip.freshestReason, dspOverrideTrip.allCreedRefusals)
                addCoordinatorError(haltMessage)
                publishTerminal(launch, SessionOutcome.ERROR, haltMessage)
                dispatchSessionTerminatedWithStartClear(QueueEvent.SessionTerminated(
                    SessionOutcome.ERROR, 0L
                ), launch.startMark)
            } else {
                // Rejection-counted below-threshold dispatch
                // flips COMPLETED → SKIPPED on both Coordinator + Queue legs to
                // close the _immediateCutPending suppression hazard at
                // PlaybackQueueCoordinator.kt:855. Halt-threshold arm above stays
                // ERROR. PlaybackCoordinator FSM maps SKIPPED → TERMINAL_COMPLETED
                // so the Coordinator-side semantics are preserved.
                publishTerminal(launch, SessionOutcome.SKIPPED, null)
                dispatchSessionTerminatedWithStartClear(QueueEvent.SessionTerminated(
                    SessionOutcome.SKIPPED, 0L
                ), launch.startMark)
            }
            return
        }
        val effectiveSpec = (earlyOverrideResult as DspOverrideResult.Spec).spec
        // The live DSD transport override (and the Wide pair) is
        // snapshotted on the same synchronous (non-suspending) caller thread, immediately BEFORE the
        // early DSP decision above, so that decision and the in-lock revalidation read one value.
        // effectiveSpec.payloadFormat (DOP_24 / DSD_RAW) was determined by classifyDsdRegime in
        // QueueEventBridge, which consumed dsdTransportOverrideLive().
        // GUARANTEE (narrow): the capture is on the same synchronous chain, without a barrier
        // excluding concurrent Main-thread writes. A @Volatile toggle landing in the gap between
        // classifyDsdRegime and that capture would shift the snapshot to the post-toggle value — a
        // PRE-EXISTING residual race that this capture neither closes nor regresses (it is outside the
        // IO-assembly-window scope). The capture closes the dominant case: a toggle arriving AFTER the
        // snapshot, during IO assembly, which the clear predicate detects as a post-derivation toggle.
        // The creed's rate leg of the same snapshot. The creed's
        // DSD-transport axis is inert, but its live target rate is not - a rate change between
        // here and the in-lock clear must leave the latch set (see [structuralLatchClearable]).
        val modulatedRateAtAssemblyStart = modulatedTargetDsdRateEffective(launchSourceRateHz())

        if (shouldResetProvisionalDiagnostics(rateSwitchOverride)) {
            usbConnectionManager.currentProvisionalSetCurAttempted = false
            usbConnectionManager.currentProvisionalSetCurAccepted = false
            usbConnectionManager.currentProvisionalRequestedRateHz = 0
        }

        // No matching USB profile for the active spec. Note: an earlier branch below
        // mutates `provisionalRejectedRates` before re-invoking
        // executeCreateSession(BASELINE_LOCKED); when that re-entry lands here the
        // rejected-rate mutation is intentionally preserved — the rate WAS
        // provisionally rejected and that fact stays recorded. Surface-and-return
        // does not unroll that state.
        // The profile is found by the spec's whole
        // identity, (endpoint address, alt number), never by alt number alone -- two interfaces
        // may share an alt number. A spec without an alt identity keeps the endpoint + sync +
        // subslot + bit-resolution lookup. See profileFor.
        val profile = profileFor(effectiveSpec, currentProfiles) ?: run {
            val displayName = orchestrator()?.request()?.displayName ?: "unknown"
            addCoordinatorError("Track skipped — no matching USB profile for active spec ($displayName)")
            // No typed ProbeFailureReason at this site — null (safe-direction).
            val profileTrip = recordRejection(null)
            if (profileTrip != null) {
                val haltMessage = com.voxmachinaaudio.player.engine.queue.rejectionLadderHaltMessage(profileTrip.allAuth, profileTrip.freshestReason)
                addCoordinatorError(haltMessage)
                publishTerminal(launch, SessionOutcome.ERROR, haltMessage)
                dispatchSessionTerminatedWithStartClear(
                QueueEvent.SessionTerminated(SessionOutcome.ERROR, 0L), launch.startMark)
            } else {
                publishTerminal(launch, SessionOutcome.SKIPPED, null)
                dispatchSessionTerminatedWithStartClear(
                QueueEvent.SessionTerminated(SessionOutcome.SKIPPED, 0L), launch.startMark)
            }
            return
        }

        val rateSwitchMode = rateSwitchOverride
            ?: computeRateSwitchMode(
                currentScannerResult()?.quirkProfile ?: com.voxmachinaaudio.player.audio.device.DeviceQuirkRegistry.DEFAULT,
                currentScannerResult(),
                effectiveSpec.sampleRateHz,
                currentSpec?.sampleRateHz ?: effectiveSpec.sampleRateHz,
                provisionalRejectedRates(),
            )

        // UAC2_PROVISIONAL only — the pre-session SET_CUR probe is clock-entity-addressed and
        // must precede sink.open(). UAC1_PROVISIONAL flows PAST this block to session
        // construction; the UAC1 post-open configurator is its sole SET_CUR site.
        if (rateSwitchMode == RateSwitchMode.UAC2_PROVISIONAL) {
            usbConnectionManager.currentProvisionalSetCurAttempted = true
            usbConnectionManager.currentProvisionalRequestedRateHz = effectiveSpec.sampleRateHz
            // Whole claim→transfer→release bracket
            // funneled through the shared AC-control thread.
            // MUST stay a plain blocking call — no suspend/withContext here or in the
            // callee tree — or it re-arms the dexer tripwire
            // (see the CE arm of the outer catch below).
            // This is the FIFTH pre-open AC-funnel site. UNLIKE the four sites inside
            // Uac2StreamConfigurator.configurePreOpen (which run INSIDE the launched coroutine,
            // AFTER the single-flight join drains the prior session), this probe runs INLINE in
            // executeCreateSession BEFORE the single-flight cancel/join. So it can co-queue
            // on the AC executor behind a PRIOR session's still-running pre-open op(s) — a larger
            // contender than the ≤1 HVC bracket the four inner sites face.
            // A spurious timeout here → onUnavailable=-1 → setCurOk=false → silent
            // reclassify to BASELINE rate → track plays at the WRONG sample rate (fidelity-truth
            // violation on a bit-perfect engine — NOT an acceptable "non-fatal" outcome).
            //
            // Device-aware budget: ABSORB the worst prior-session executor footprint
            // instead of relocating the probe (relocation introduced publish-ordering/Guardrail-2
            // hazards). Terms:
            //   1000ms  — own SET_CUR worst-case (SetCurHelper single transfer, same device).
            //   1000×N  — worst prior pre-open op = the clock selector. N = the DEEPEST
            //             selectorControls.size across ALL of this device's profiles (NOT just the
            //             incoming profile's) — the prior (outgoing) session
            //             may have resolved a deeper selector path than the incoming one, and
            //             selectorControls is per-profile (MULTI_HOP topology). Budgeting on the
            //             device max covers N_out for any prior profile. Same DAC (rate change on
            //             one device), so all profiles are known here via currentProfiles.
            //   1000ms  — worst prior SET_CUR: covers the OPTIONAL-setCurBehavior cascade
            //             (selector funnel-timeout → configurePreOpen proceeds to SET_CUR behind
            //             the still-running abandoned selector) CONSERVATIVELY, even though the
            //             no-abandonment induction argues the cascade cannot ignite.
            //   +margin — AC_FUNNEL_CONTENTION_MARGIN_MS = one HVC bracket + slack.
            // Bounded (~3900ms N=1 worst case), non-fatal, rare. onUnavailable
            // = -1 (>= 0 test below → false, same shape a raw claim/STALL failure produces today).
            val setCurOk = usbConnectionManager.runOnAc(
                timeoutMs = 1000L +
                    1000L * (currentProfiles.maxOfOrNull { it.selectorControls.size }
                        ?: profile.selectorControls.size).coerceAtLeast(1) +
                    1000L +
                    Uac2StreamConfigurator.AC_FUNNEL_CONTENTION_MARGIN_MS,
                onUnavailable = { -1 },
            ) {
                com.voxmachinaaudio.player.audio.SetCurHelper.issueSetCurSampleRate(
                    device, connection,
                    profile.clockSourceId, profile.acInterfaceNumber,
                    effectiveSpec.sampleRateHz,
                )
            } >= 0
            usbConnectionManager.currentProvisionalSetCurAccepted = setCurOk

            if (!setCurOk) {
                Log.i(TAG, "Provisional SET_CUR failed at ${effectiveSpec.sampleRateHz} Hz — re-classifying at baseline")
                usbConnectionManager.provisionalRejectedRates =
                    usbConnectionManager.provisionalRejectedRates + effectiveSpec.sampleRateHz

                // Race-shaped: spec can be nulled by concurrent teardown between SET_CUR
                // attempt above and reclassify below. Surface and unwind both legs.
                val scanRate = currentSpec?.sampleRateHz ?: run {
                    val displayName = orchestrator()?.request()?.displayName ?: "unknown"
                    addCoordinatorError("Track skipped — rate switch failed and baseline spec unavailable ($displayName)")
                    // No typed ProbeFailureReason at this site — null (safe-direction).
                    val rateSwitchTrip = recordRejection(null)
                    if (rateSwitchTrip != null) {
                        val haltMessage = com.voxmachinaaudio.player.engine.queue.rejectionLadderHaltMessage(rateSwitchTrip.allAuth, rateSwitchTrip.freshestReason)
                        addCoordinatorError(haltMessage)
                        publishTerminal(launch, SessionOutcome.ERROR, haltMessage)
                        dispatchSessionTerminatedWithStartClear(
                QueueEvent.SessionTerminated(SessionOutcome.ERROR, 0L), launch.startMark)
                    } else {
                        publishTerminal(launch, SessionOutcome.SKIPPED, null)
                        dispatchSessionTerminatedWithStartClear(
                QueueEvent.SessionTerminated(SessionOutcome.SKIPPED, 0L), launch.startMark)
                    }
                    return
                }
                val sourceMeta = orchestrator()?.sourceMetadata()
                val sourceFormat = if (sourceMeta != null) {
                    com.voxmachinaaudio.player.audio.source.SourceFormat(
                        sampleRateHz = sourceMeta.sampleRateHz,
                        channelCount = sourceMeta.channelCount,
                        sourceBitDepth = sourceMeta.bitDepth ?: 16,
                    )
                } else null

                // The baseline re-classify (UAC2_PROVISIONAL failure).
                // `computeRateSwitchMode` runs UNCONDITIONALLY above - BEFORE the domain dispatch
                // `when (effectiveSpec.payloadFormat)` inside the coroutine to buildDop / buildNative - so DSD and
                // DoP sessions DO reach this probe and CAN classify UAC2_PROVISIONAL. The scan baseline is both the
                // requested rate and the Wide Auto pair ([resolveWideOutputPair] inside the classifier): a refused
                // Wide rate resolves to it, and the baseline can never be refused.

                val baselineClassify = RegimeClassifier.classify(
                    // The rate just refused must not be selected again (it is in the connection's
                    // refused set by now): the classifier resolves the pair from the capture and the refused
                    // set, so the baseline resolves Auto, and the re-entry skips the probe.
                    wideOutputTarget = wideTargetAtAssemblyStart,
                    refusedRatesHz = provisionalRejectedRates(),
                    scanBaselineRateHz = scanRate,
                    profiles = currentProfiles,
                    requestedSampleRateHz = scanRate,
                    requestedChannelCount = sourceMeta?.channelCount ?: 2,
                    // Exempt live read: a FRESH classification for the BASELINE_LOCKED re-entry, not part of any build arm.
                    policy = fidelityPolicyLive(),
                    quirkProfile = currentScannerResult()?.quirkProfile
                        ?: com.voxmachinaaudio.player.audio.device.DeviceQuirkRegistry.DEFAULT,
                    sourceFormat = sourceFormat,
                    codecClass = sourceMeta?.codecClass,
                    dacDsdProfile = currentDsdProfile,
                    dsdOverride = dsdTransportOverrideLive(),
                    modulatedTargetRate = modulatedTargetDsdRateEffective(sourceMeta?.sampleRateHz),
                )

                when (baselineClassify) {
                    is RegimeSelection.Selected -> {
                        setSessionOverrideSpec(baselineClassify.streamSpec)
                        setCurrentRegimeSelection(baselineClassify)
                        // A cancel that reached
                        // this launch's guard through executeInvalidateSession or engine
                        // teardown — not through a StopRequested the coordinator marked — is
                        // not recovered by isLaunchAborted(epoch), and the re-entry would mint
                        // a fresh guard for a launch the listener already abandoned. Consult
                        // here, outside every lock, and report CANCELLED through the gate.
                        if (launch.guard.isCancelled) {
                            // Consume-and-clear the per-track override BEFORE reporting CANCELLED — publishTerminal can run
                            // a held successor's whole synchronous pre-launch on THIS thread, and that successor's own
                            // executeCreateSession reads getSessionOverrideSpec() fresh; leaving this abandoned launch's
                            // baseline spec set would ride onto the successor uninspected. Clearing to null (not to the
                            // successor's own spec, which this site never holds) matches the normal path, where the write is
                            // consumed-and-cleared one statement later, on the path this cancel now short-circuits.
                            setSessionOverrideSpec(null)
                            Log.i(TAG, "Launch $epoch: guard cancelled before the BASELINE_LOCKED re-entry — reporting CANCELLED (nuclear fold N3.2)")
                            publishTerminal(launch, SessionOutcome.CANCELLED)
                            return
                        }
                        // Same epoch — one CreateSession, one launch of
                        // record; the re-entry creates its own Launch and becomes current.
                        executeCreateSession(
                            epoch,
                            rateSwitchOverride = RateSwitchMode.BASELINE_LOCKED,
                            wideTargetCapture = wideTargetAtAssemblyStart,
                        )
                    }
                    is RegimeSelection.Rejected -> {
                        orchestrator()?.cleanup()

                        Log.w(TAG, "Baseline re-classify rejected: ${baselineClassify.reason}")
                        // A rejected launch releases the payload it
                        // would have claimed — the halt path (max consecutive rejections)
                        // and the last track of a non-repeating queue issue no further
                        // StartTrack to swap it out.
                        claimPrewarmPayload()?.release()
                        val displayName = orchestrator()?.request()?.displayName ?: "unknown"
                        val artist = orchestrator()?.request()?.artist
                        val skipReason = if (sourceMeta != null) {
                            humanizeRejection(baselineClassify.reason, sourceMeta, displayName, artist, currentDsdProfile)
                        } else {
                            "Track skipped — incompatible with current DAC configuration ($displayName)"
                        }
                        val typedRejection = sourceMeta?.let {
                            rejectionEngineError(baselineClassify.reason, it, displayName, artist, currentDsdProfile)
                        }
                        if (typedRejection != null) addCoordinatorEngineError(typedRejection) else addCoordinatorError(skipReason)

                        // baselineClassify.reason is a TrackRejectionReason, not a
                        // ProbeFailureReason: it enters the ladder's window through the
                        // classification door (no probe reason in hand - the auth verdict stays false).
                        val baselineRejectTrip = recordClassifyRejection(baselineClassify.reason)
                        if (baselineRejectTrip != null) {
                            val haltMessage = com.voxmachinaaudio.player.engine.queue.rejectionLadderHaltMessage(
                                baselineRejectTrip.allAuth, baselineRejectTrip.freshestReason, baselineRejectTrip.allCreedRefusals,
                            )
                            addCoordinatorError(haltMessage)
                            publishTerminal(launch, SessionOutcome.ERROR, haltMessage)
                            dispatchSessionTerminatedWithStartClear(QueueEvent.SessionTerminated(
                                SessionOutcome.ERROR, 0L
                            ), launch.startMark)
                        } else {
                            // Baseline-reclassify rejection below-threshold dispatch flips COMPLETED → SKIPPED on both
                            // Coordinator + Queue legs. Halt-threshold arm above stays ERROR. See the twin site at the early DSP override above.
                            publishTerminal(launch, SessionOutcome.SKIPPED, null)
                            dispatchSessionTerminatedWithStartClear(QueueEvent.SessionTerminated(
                                SessionOutcome.SKIPPED, 0L
                            ), launch.startMark)
                        }
                    }
                }
                return
            } else {
                Log.i(TAG, "Provisional SET_CUR accepted at ${effectiveSpec.sampleRateHz} Hz — proceeding")
            }
        }

        // activeSessionSpec / lastKnownOutputRateHz set AFTER provisional resolved.
        val priorActiveSessionSpec = getActiveSessionSpec()
        val priorLastKnownOutputRateHz = getLastKnownOutputRateHz()
        setActiveSessionSpec(effectiveSpec)
        setLastKnownOutputRateHz(effectiveSpec.sampleRateHz)

        // The launch decision, under the lock. The prior job is
        // cancelled through the same section as cancelSessionCreationJob (the single-flight invariant:
        // never two nativeOpenIsoOutput calls on the singleton
        // native transport), and the coroutine is launched only if THIS launch's guard
        // is still live — a StopSession that swept during the pre-launch section above
        // is honoured here, after leaving the lock.
        val launched = synchronized(installLock) {
            val priorCreationJob = sessionCreationJob
            val priorLaunch = sessionCreationJobLaunch
            if (priorCreationJob != null && priorCreationJob.isActive &&
                priorLaunch != null && !priorLaunch.terminal.get()
            ) {
                // Tripwire: a lawful successor arrives only after the
                // predecessor's terminal gate fired. A live predecessor without a
                // terminal here means a launch reached this decision outside that law.
                Log.w(TAG, "Launch $epoch: predecessor launch ${priorLaunch.epoch} still live without a terminal — cancelling (Single Lifecycle tripwire)")
            }
            priorCreationJob?.cancel()
            // Cancel the prior open's Call directly so the prior job unblocks in
            // milliseconds instead of waiting out its full network timeout.
            priorLaunch?.guard?.cancel()
            if (launch.guard.isCancelled) {
                false
            } else {
                sessionCreationJobLaunch = launch
                sessionCreationJob = scope.launch(Dispatchers.IO) {
                    // Wait for the cancelled prior job to complete its
                    // finally blocks.
                    if (priorCreationJob != null && priorCreationJob.isActive) {
                        Log.i(TAG, "Waiting for prior session creation cleanup before starting new one")
                        try { priorCreationJob.join() } catch (_: Exception) { }
                    }
                    // Capture trialJob AFTER prior creation completes.
                    val priorTrialJob = trialJob()
                    if (priorTrialJob != null && priorTrialJob.isActive) {
                        Log.i(TAG, "Waiting for prior session teardown before creating new session")
                        try { priorTrialJob.join() } catch (_: Exception) { }
                    }
                    runLaunch(
                        launch = launch,
                        device = device,
                        connection = connection,
                        profile = profile,
                        spec = spec,
                        effectiveSpec = effectiveSpec,
                        dvEnabled = dvEnabled,
                        overrideAtAssemblyStart = overrideAtAssemblyStart,
                        modulatedRateAtAssemblyStart = modulatedRateAtAssemblyStart,
                        wideTargetAtAssemblyStart = wideTargetAtAssemblyStart,
                        refusedRatesAtAssemblyStart = refusedRatesAtAssemblyStart,
                        assemblyPolicy = assemblyPolicy,
                        policyClassifiedUnder = policyClassifiedUnder,
                        priorActiveSessionSpec = priorActiveSessionSpec,
                        priorLastKnownOutputRateHz = priorLastKnownOutputRateHz,
                        temperedResolvableAtAssemblyStart = temperedResolvableAtAssemblyStart,
                        temperedNotchAtAssemblyStart = temperedNotchAtAssemblyStart,
                    )
                }
                true
            }
        }
        if (!launched) {
            Log.i(TAG, "Launch $epoch cancelled before its coroutine was launched — reporting CANCELLED (Single Lifecycle A2)")
            publishTerminal(launch, SessionOutcome.CANCELLED)
        }
    }

    /**
     * The launched body of [executeCreateSession] (a plain function so its
     * try/catch/finally lives in a regular JVM method, not in `invokeSuspend()`;
     * the prior-job / trial-job joins stay in the
     * coroutine lambda, which is the suspend context). Raises the launch-counted
     * adoption gate, re-validates under `classificationInputLock` (Guardrail 2),
     * claims the prewarm slot at context creation, dispatches ONE pure builder
     * and installs its build. Every terminal it can produce passes
     * [publishTerminal].
     */
    private fun runLaunch(
        launch: Launch,
        device: UsbDevice,
        connection: UsbDeviceConnection,
        profile: DescriptorProfile,
        spec: StreamSpec,
        effectiveSpec: StreamSpec,
        dvEnabled: Boolean,
        overrideAtAssemblyStart: com.voxmachinaaudio.player.audio.device.DsdTransportOverride,
        modulatedRateAtAssemblyStart: com.voxmachinaaudio.player.audio.dsd.DsdRate?,
        wideTargetAtAssemblyStart: com.voxmachinaaudio.player.common.WideOutputTarget,
        refusedRatesAtAssemblyStart: Set<Int>,
        assemblyPolicy: FidelityPolicy,
        policyClassifiedUnder: FidelityPolicy?,
        priorActiveSessionSpec: StreamSpec?,
        priorLastKnownOutputRateHz: Int,
        temperedResolvableAtAssemblyStart: Boolean,
        temperedNotchAtAssemblyStart: Int?,
    ) {
        try {
            // Raise the session-adopting
            // signal at the VERY TOP of the try-body, before any session publication.
            // Cleared in the `finally` below (fires on success AND
            // on every abort/throw/CancellationException path). This gates DSP hot-swaps
            // out of the [setActiveSession] → [adoptSessionProcessors] window.
            dspChainManager.beginSessionAdoption()

            // The room's intent the float build is made from, read NOW: after the prior-job join
            // and after the gate rose, so an act from the join's wait is present from frame 0 and an act after this point is
            // reconciled when adoption ends. It takes the hot-swap lock, which is lawful here: runLaunch holds neither
            // classificationInputLock nor installLock at this point (the Guardrail 2 block below is a later statement).
            val roomIntentAtAdoption = dspChainManager.roomIntentSnapshot()

            // The tempered row is resolved before the session is built, on this
            // build coroutine (the receiver's wait is bounded; a late row lands in its pending slot). A session
            // left native DSD or DoP is a fixed regime (it publishes identity); the result seeds the float stage.
            val temperedAtStart = onTemperedColdStart(launchSongId(), isDsdPayload(effectiveSpec), effectiveSpec.sampleRateHz, assemblyPolicy)

            // Pin live Channel Balance to local snapshots at assembly entry.
            val balanceLeftSnapshot = channelBalanceLeftDb
            val balanceRightSnapshot = channelBalanceRightDb

            // Capture the live override at session assembly.
            // Write-back to PlaybackEngine.sessionDsdTransportOverride (owned there).
            setSessionDsdTransportOverride(dsdTransportOverrideLive())
            setSessionTemperedRegimeNotch(temperedNotchAtAssemblyStart)
            // Capture the live target rate beside it, so a rate change
            // mid-session diverges from this snapshot -> structural-stale -> TRANSPORT_CYCLE.
            val sessionSourceRateHz = launchSourceRateHz()
            setSessionModulatedTargetDsdRate(modulatedTargetDsdRateEffective(sessionSourceRateHz), sessionSourceRateHz)

            // Latch + Guardrail 2 in-lock re-validation.
            val inLockRevalidationResult = synchronized(classificationInputLock) {
                val revalidated = maybeOverrideDsdSpecForDsp(
                    spec, dvEnabled, wideTargetAtAssemblyStart, refusedRatesAtAssemblyStart, assemblyPolicy,
                    temperedResolvable = temperedResolvableAtAssemblyStart,
                    roomIntent = dspChainManager.liveRoomIntent(),  // LIVE, not the snapshot: Guardrail 2 must see an act that landed mid-build
                ).let { (it as? DspOverrideResult.Spec)?.spec }
                val matches = (revalidated === effectiveSpec) ||
                    (revalidated != null && revalidated == effectiveSpec)
                if (matches) {
                    // Snapshot-equality predicate.
                    // Clear the structural-config-stale latch only when one of these holds:
                    //   (0) The session's assembly policy (the policy the spec was classified under, or for a
                    //       scan-probe spec the live policy captured with it) must still be the live policy: a
                    //       flip between that capture and this clear leaves the latch set, so the session rebuilds
                    //       at the next boundary under the new policy (charter.B6: a clear must not erase a
                    //       forcer). It is never null, so a scan-probe spec is held by a flip like any other.
                    //   (1) BIT_PERFECT and WIDE: the override is inert (it collapses to Auto) and the entire
                    //       DSD-transport axis with it - clear unconditionally to prevent an
                    //       infinite-rebuild regression (e.g. a stored ForceDoP would otherwise
                    //       remain unequal to the auto-collapsed override across every cycle).
                    //       MODULATED_DSD collapses the same axis, but
                    //       its live target rate is not inert: it clears only while the live rate
                    //       still equals the rate captured at assembly start, so a rate change
                    //       mid-assembly leaves the latch set (TRANSPORT_CYCLE rebuilds).
                    //   (2) SOURCE_MATCHING, no mid-assembly toggle: the live override
                    //       still equals the snapshot captured when effectiveSpec was derived,
                    //       so the assembled session renders the transport the listener chose.
                    //   If the live override has diverged from the snapshot (a toggle arrived
                    //   between effectiveSpec derivation and this point), leave the latch stale
                    //   so the next cycle rebuilds the session under the new override value.
                    // Read live at each call: the re-force below must see an edit that landed after the clear.
                    // Exempt live reads: the latch compare IS the comparison of the captured policy against the live one.
                    fun wideEditSinceAssemblyStart(): Boolean =
                        fidelityPolicyLive() == FidelityPolicy.WIDE && wideOutputTargetLive() != wideTargetAtAssemblyStart
                    val policyAtCompare = fidelityPolicyLive()
                    if (!wideEditSinceAssemblyStart() && structuralLatchClearable(
                            policyClassifiedUnder = assemblyPolicy,
                            policy = policyAtCompare,
                            overrideLive = dsdTransportOverrideLive(),
                            overrideAtAssemblyStart = overrideAtAssemblyStart,
                            modulatedRateLive = modulatedTargetDsdRateEffective(launchSourceRateHz()),
                            modulatedRateAtAssemblyStart = modulatedRateAtAssemblyStart,
                        )
                    ) {
                        clearStructuralConfigStale()
                        // An edit lands as cache, then latch. One that arrived between the compare above and
                        // this clear had its latch force cleared with it: re-read, and re-force it, so an
                        // edit is never lost (the next cycle rebuilds at the new pair). The policy is re-read
                        // the same way: [setFidelityPolicy] writes the policy, then forces the latch, outside
                        // the lock - a flip that landed after the compare had its force cleared with it.
                        if (wideEditSinceAssemblyStart() || fidelityPolicyLive() != policyAtCompare) {
                            forceStructuralConfigStale()
                        }
                    }
                    if (revalidated !== spec) {
                        val rewrittenRegime = buildDsdPcmFallbackRegime(
                            spec, dvEnabled, wideTargetAtAssemblyStart, refusedRatesAtAssemblyStart, assemblyPolicy,
                        )
                        if (rewrittenRegime is RegimeSelection.Selected) {
                            setCurrentRegimeSelection(rewrittenRegime)
                        }
                    }
                    true
                } else {
                    Log.w(TAG, "executeCreateSession: Guardrail 2 divergence — caller-thread effectiveSpec " +
                        "(${effectiveSpec.payloadFormat}@${effectiveSpec.sampleRateHz}Hz) diverges from " +
                        "in-lock revalidation (${revalidated?.payloadFormat}@${revalidated?.sampleRateHz}Hz). " +
                        "Aborting session build — will dispatch CoordinatorEvent.SessionTerminated(COMPLETED) " +
                        "to unwind PlaybackCoordinator FSM, then QueueEvent.SessionTerminated(COMPLETED) " +
                        "to advance PlaybackQueueCoordinator.")
                    false
                }
            }

            if (!inLockRevalidationResult) {
                setActiveSessionSpec(priorActiveSessionSpec)
                setLastKnownOutputRateHz(priorLastKnownOutputRateHz)
                Log.w(TAG, "executeCreateSession: Guardrail 2 abort — rolling back activeSessionSpec/" +
                    "lastKnownOutputRateHz, dispatching " +
                    "CoordinatorEvent.SessionTerminated(COMPLETED) to unwind PlaybackCoordinator FSM, " +
                    "then QueueEvent.SessionTerminated(COMPLETED) to advance PlaybackQueueCoordinator. " +
                    "A later StartTrack re-evaluates effectiveSpec with current runtime state.")
                // A rejected launch releases the payload it would
                // have claimed — the halt path (max consecutive rejections) and the last
                // track of a non-repeating queue issue no further StartTrack to swap it
                // out.
                claimPrewarmPayload()?.release()
                publishTerminal(launch, SessionOutcome.COMPLETED, null)
                dispatchSessionTerminatedWithStartClear(QueueEvent.SessionTerminated(
                    SessionOutcome.COMPLETED, 0L
                ), launch.startMark)
                return
            }

            // Same whole-identity lookup as above, over the list
            // as re-read inside the lock; falls back to the profile found above.
            val activeProfile = profileFor(effectiveSpec, currentProfiles) ?: profile

            // The claim IS the ownership transfer. The
            // one shared write a launch performs before its builders — atomic, and the
            // sole dispatcher-side slot access. From this instant the launch owns the
            // payload: adopted by its build, or released by the installer (section 2
            // when not adopted; sections 1/3 on a drop) or by the catch below.
            val claimedPayload = claimPrewarmPayload()
            launch.claimedPayload.set(claimedPayload)

            val claimedContext = SessionCreationContext(
                device = device,
                connection = connection,
                profile = activeProfile,
                spec = effectiveSpec,
                prewarmPayload = claimedPayload,
                prewarmSourceMetadata = prewarmSourceMetadata(),
                prewarmTargetFrames = prewarmTargetFrames(),
                prewarmFileDurationMs = prewarmFileDurationMs(),
                digitalVolumeEnabled = dvEnabled,
                channelBalanceLeftDb = balanceLeftSnapshot,
                channelBalanceRightDb = balanceRightSnapshot,
                openGuard = launch.guard,
                launch = launch,
                assemblyPolicy = assemblyPolicy,
                policyClassifiedUnder = policyClassifiedUnder,
                temperedAtStart = temperedAtStart,
                roomIntent = roomIntentAtAdoption,
            )

            // The ONE foreign-prewarm rule, for every arm and before any arm reads a carrier: a claimed
            // prewarm the arm about to run cannot adopt (another fidelity policy built it) is released, the active
            // orchestrator is built cold, and the claim's carriers are dropped with it ([releaseForeignPrewarm]).
            // The DSD_RAW token is shared by two families (see below); the family is decided ONCE, here, from the
            // claimed context, so the rule and the dispatch cannot disagree about which arm runs.
            val modulatedFamily = effectiveSpec.payloadFormat == com.voxmachinaaudio.player.audio.PayloadFormat.DSD_RAW &&
                usesModulatedFamily(claimedContext)
            val ctx = withoutForeignPrewarm(
                claimedContext,
                when {
                    modulatedFamily -> PrewarmArm.MODULATED
                    effectiveSpec.payloadFormat == com.voxmachinaaudio.player.audio.PayloadFormat.DOP_24 ||
                        effectiveSpec.payloadFormat == com.voxmachinaaudio.player.audio.PayloadFormat.DSD_RAW -> PrewarmArm.DSD_FILE
                    else -> PrewarmArm.PCM_CHAIN
                },
            )

            // Domain dispatch — one pure builder, then the one
            // installer. DOP_24 and DSD_RAW have explicit arms; all PCM tokens (including
            // the WL-FC2 tokens S16_IN_S24_3LE and S16_IN_4BYTE_SUBSLOT) fall to the else
            // arm: integer first, and float ONLY when integer was NotPossible — a
            // superseded integer build never causes a float build (explicit
            // `when`, never an elvis).
            when (effectiveSpec.payloadFormat) {
                com.voxmachinaaudio.player.audio.PayloadFormat.DOP_24 ->
                    installBuild(ctx, buildDop(ctx))
                com.voxmachinaaudio.player.audio.PayloadFormat.DSD_RAW ->
                    // The DSD_RAW token is shared by two families:
                    // a DSD FILE's bytes (buildNative) and PCM the creed modulates (buildModulated).
                    // The family is a fact of the regime the classifier produced for this track
                    // (its sourceKind) or of the prewarm payload the launch claimed - never inferred
                    // from the payload format alone.
                    installBuild(ctx, if (modulatedFamily) buildModulated(ctx) else buildNative(ctx))
                else -> when (val outcome = buildInteger(ctx)) {
                    is IntegerOutcome.Built -> installBuild(ctx, outcome.build)
                    IntegerOutcome.Superseded -> cancelledOrNothing(ctx)
                    IntegerOutcome.NotPossible -> {
                        val floatBuild = buildFloat(ctx)
                        if (floatBuild != null) installBuild(ctx, floatBuild) else cancelledOrNothing(ctx)
                    }
                }
            }
        } catch (e: Exception) {
            // REGRESSION TRIPWIRE.
            //
            // Today the CE arm is structurally unreachable: the try-body contains
            // zero Kotlin suspension points (all builders are plain `fun`; the
            // `.await()` calls inside them are CountDownLatch.await(timeout, TimeUnit),
            // not kotlinx.coroutines.Deferred.await; no nested launch/async/withContext;
            // no suspendCancellableCoroutine). CE from a supersede cancel or
            // cancelSessionCreationJob() teardown can land only at the prior-job /
            // trial-job `.join()` calls above, both of which are swallowed by their own
            // catch(_: Exception) wrappers before this try begins.
            //
            // NOT THE SOLE SUPERSEDE DEFENSE: this
            // tripwire absorbs only THROWN CancellationException. Supersession of a
            // blocking network open signals through a SECOND, independent channel —
            // NetworkOpenGuard cancellation surfaces as a TYPED RETURN
            // (StreamOpenOutcome.NetworkError), which never reaches this catch. That
            // channel is absorbed upstream by the ctx.openGuard.isCancelled consults
            // (the float builder and the integer HTTP helper) and by the
            // installer's three locked consults. Reason about supersede-safety from
            // BOTH mechanisms.
            //
            // The branch ships as forward defense. If a future commit converts ANY builder
            // to `suspend fun`, adds withContext/withTimeout/suspendCancellableCoroutine, or
            // wraps a latch await in coroutine machinery, CE delivery to this catch becomes
            // reachable. At that moment this arm preserves the resource-cleanup quintet the
            // successor's clean-state precondition requires and
            // terminates through the launch's gate, so a launch never yields zero
            // terminals. Shape mirrors the load-bearing site in QueueEventBridge's
            // StartTrack CE catch (grep "Queue StartTrack" CE handling).
            if (e is CancellationException) {
                activeDspProcessingRateHz = getActiveSessionSpec()?.sampleRateHz ?: 48000
                setActiveSessionSpec(null)
                launch.releaseClaimedPayload()
                consumePendingDsdByteSource()?.close()
                publishTerminal(launch, SessionOutcome.CANCELLED)
                throw e
            }
            // Write spec rate (or safe fallback) to activeDspProcessingRateHz
            // on error teardown. The field carries the post-resampler (spec) rate;
            // getActiveSessionSpec()?.sampleRateHz is already the spec rate, so this is correct.
            activeDspProcessingRateHz = getActiveSessionSpec()?.sampleRateHz ?: 48000
            setActiveSessionSpec(null)
            launch.releaseClaimedPayload()
            consumePendingDsdByteSource()?.close()
            failLaunch(launch, e)
        } finally {
            // Clear the session-adopting
            // signal on EVERY exit — success, CancellationException, and every error/abort
            // path. The gate is LAUNCH-COUNTED: each launch's beginSessionAdoption() is
            // paired with exactly ONE endSessionAdoption() here, and the signal reads false
            // only when NO launch is between begin and end — a superseded predecessor's
            // finally can never clear the gate beneath a successor. This clears strictly
            // AFTER adoptSessionProcessors returns (installBuild section 3 runs inside the
            // try-body above); the finally executes after the try-body and catch body both
            // complete. A stray extra end is clamped-and-logged by
            // DspChainManager, but this finally must not rely on that — exactly one end
            // per begin. It never touches sessionCreationJob / currentLaunch, which may
            // already belong to the successor.
            dspChainManager.endSessionAdoption()
        }
    }

    /**
     * The dispatch site's terminal when a builder returned
     * nothing: CANCELLED through the gate if the launch was superseded, else nothing
     * (the builder's own ERROR publication already took the gate; a genuine failure
     * that raced a cancel is never rewritten).
     */
    private fun cancelledOrNothing(ctx: SessionCreationContext) {
        if (ctx.openGuard.isCancelled) {
            Log.i(TAG, "Session build superseded — no build to install, reporting CANCELLED")
            publishTerminal(ctx.launch, SessionOutcome.CANCELLED)
        }
    }


    /** Whether [spec] carries DSD to the DAC (native DSD or DoP). */
    private fun isDsdPayload(spec: StreamSpec): Boolean =
        spec.payloadFormat == com.voxmachinaaudio.player.audio.PayloadFormat.DOP_24 ||
            spec.payloadFormat == com.voxmachinaaudio.player.audio.PayloadFormat.DSD_RAW

    /**
     * The launch's song id, one for every site that names it: the orchestrator's request id when an orchestrator exists
     * (0 when it holds no request), otherwise the active StartTrack request's id from the bridge (a cold native/DoP DSD
     * start builds without one), 0 for a request with no library row.
     */
    private fun launchSongId(): Long {
        val orchestrator = orchestrator() ?: return activeStartTrackSongId()
        return orchestrator.request()?.id ?: 0L
    }

    /** The epoch of the newest CreateSession the coordinator issued; a deferred launch re-enters only while newest. */
    @Volatile private var newestCreateEpoch = Long.MIN_VALUE

    /**
     * A DSD launch whose tempered row is
     * not in hand reads it first, off-thread and bounded, then re-enters [executeCreateSession] inline, as the
     * BASELINE_LOCKED re-entry calls itself on its caller's thread: on the IO continuation of its own read, or, when the
     * read is skipped (the resolver gone since the peek), on this launch's own thread, the StartTrack IO job; the
     * pre-launch section (the provisional UAC probe included) never runs on Main. A read whose coroutine was cancelled (the engine
     * torn down) re-enters nothing. The spec is peeked, never consumed. A re-entry that is no longer the newest launch is
     * dropped (the newer one owns the lifecycle), and an aborted one reports CANCELLED at its own entry. A re-entry that
     * throws is ended by the entry catch of [executeCreateSession], whose public call it is. Returns true when the
     * launch was deferred.
     */
    private fun deferForTemperedRead(epoch: Long): Boolean {
        val trackClassifiedSpec = getSessionOverrideSpec()
        val peek = trackClassifiedSpec ?: currentSpec ?: return false
        if (!isDsdPayload(peek)) return false
        val songId = launchSongId()
        // A peek BEFORE the launch's capture, not a build-arm read: it only decides whether to read the row first. The
        // re-entry captures its own assemblyPolicy and decides the demotion from the rows then in hand.
        val classified = if (trackClassifiedSpec != null) (currentRegimeSelection() as? RegimeSelection.Selected)?.policy else null
        val policyAtTemperedPeek = classified ?: fidelityPolicyLive()
        if (!temperedLaunchNeedsRead(songId, policyAtTemperedPeek)) return false
        Log.i(TAG, "Launch $epoch: DSD track $songId has no tempered row in hand - reading it before the launch")
        temperedReadForLaunch(songId) {
            if (newestCreateEpoch != epoch) {
                Log.i(TAG, "Launch $epoch: superseded during its tempered read (newest $newestCreateEpoch) - dropped")
            } else {
                // A fault the entry catch did not end (no open record, or one thrown by the entry catch's own handler) is
                // logged here, and nothing is ended.
                try {
                    executeCreateSession(epoch, temperedSettled = true)
                } catch (e: Exception) {
                    if (e is CancellationException) throw e
                    VoxLog.e(TAG, "Launch $epoch: deferred re-entry fault the entry catch did not end - logged only", e)
                }
            }
        }
        return true
    }

    /**
     * Session-build-time DSP override.
     *
     * **Pure function:** Does not mutate engine state. Called twice
     * per session build: once on the caller thread (pre-launch) and once inside
     * `synchronized(classificationInputLock)` for Guardrail 2 in-lock re-validation.
     *
     * Returns [DspOverrideResult.Spec] (unchanged for a pass-through, rewritten for the PCM fallback) or
     * [DspOverrideResult.Refused] carrying the classifier's typed reason when the fallback cannot be named.
     */
    fun maybeOverrideDsdSpecForDsp(
        spec: StreamSpec,
        dvEnabled: Boolean,
        wideTargetSnapshot: com.voxmachinaaudio.player.common.WideOutputTarget = wideOutputTargetLive(),
        refusedRatesSnapshot: Set<Int> = provisionalRejectedRates(),
        // REQUIRED, never defaulted to the live policy: a silent live read here is the
        // torn-build fault; every caller passes the session build's assemblyPolicy.
        policySnapshot: FidelityPolicy,
        // REQUIRED: whether the track resolves to a running tempered stage, snapshotted
        // once in the launch's pre-launch section and handed to both calls, so they agree.
        temperedResolvable: Boolean,
        // REQUIRED: the room's intent, snapshotted once for the build and handed to the early call; Guardrail 2's in-lock
        // call passes the LIVE intent, so a room act mid-build still diverges and re-plans.
        roomIntent: DspChainManager.RoomIntent,
    ): DspOverrideResult {
        if (spec.payloadFormat != com.voxmachinaaudio.player.audio.PayloadFormat.DOP_24 &&
            spec.payloadFormat != com.voxmachinaaudio.player.audio.PayloadFormat.DSD_RAW) {
            return DspOverrideResult.Spec(spec)
        }

        // The EFFECTIVE enablers: a stored-on processor is no
        // enabler while the session's policy refuses the processor chain (BIT_PERFECT or the creed), so
        // under the MODULATED_DSD creed the processor enablers never make `needsFloatDomain` true.
        // The session's policy is [policySnapshot]: the build's `assemblyPolicy`,
        // so the early and in-lock calls read one policy. It is REQUIRED, with no live default;
        // every caller passes its session build's policy.
        // `dvEnabled` is closed the same way at its one source: callers pass the value
        // [effectiveDvLeg] returned for that policy, so a snapshot captured
        // under WIDE and consumed under the creed arrives here already false and cannot decimate a
        // DSD file. This function does not re-derive it, so its early and in-lock calls agree.
        val dspPermitted = !policySnapshot.refusesProcessorChain()
        val convolverNeedsFloat = dspPermitted
            && (roomIntent.config?.enabled == true)
            && (roomIntent.ir != null)
        val eqNeedsFloat = dspPermitted
            && (eqConfiguration?.enabled == true)
        val crossfeedNeedsFloat = dspPermitted
            && crossfeedConfiguration?.enabled == true
        val auditoryCompNeedsFloat = dspPermitted
            && auditoryCompConfiguration?.enabled == true
        // A resolvable track demotes; an unmeasured one plays
        // untouched, native.
        val temperedNeedsFloat = dspPermitted && temperedResolvable
        val needsFloatDomain = dvEnabled || convolverNeedsFloat || eqNeedsFloat || crossfeedNeedsFloat ||
            auditoryCompNeedsFloat || temperedNeedsFloat

        if (!needsFloatDomain) return DspOverrideResult.Spec(spec)

        val dsdInfo = activeDsdStreamInfo()
        val dsdRate = dsdInfo?.dsdRate
        if (dsdInfo == null || dsdRate == null) {
            Log.w(TAG, "maybeOverrideDsdSpecForDsp: DSD spec present but activeDsdStreamInfo missing — passing through")
            return DspOverrideResult.Spec(spec)
        }

        // buildDsdPcmFallbackRegime is null only when no DSD stream is active or the source has no rate, both guarded above;
        // the stream info vanishing between the guard and here is treated as the guard treats it: pass through.
        val rewritten = buildDsdPcmFallbackRegime(spec, dvEnabled, wideTargetSnapshot, refusedRatesSnapshot, policySnapshot)
            ?: run {
                Log.w(TAG, "maybeOverrideDsdSpecForDsp: DSD stream info vanished before the PCM rewrite — passing through")
                return DspOverrideResult.Spec(spec)
            }

        val labels = buildList {
            if (dvEnabled) add("digital volume")
            if (convolverNeedsFloat) add("convolver")
            if (eqNeedsFloat) add("equalizer")
            if (crossfeedNeedsFloat) add("crossfeed")
            if (auditoryCompNeedsFloat) add("auditory comp")
            if (temperedNeedsFloat) add("tempered stage")
        }
        val verb = if (labels.size > 1) "require" else "requires"
        return when (rewritten) {
            is RegimeSelection.Selected -> {
                Log.i(TAG, "maybeOverrideDsdSpecForDsp: ${spec.payloadFormat} overridden to PCM at " +
                    "${rewritten.streamSpec.sampleRateHz}Hz " +
                    "(${labels.joinToString(" + ")} $verb float domain, ${dsdRate.displayName} source)")
                DspOverrideResult.Spec(rewritten.streamSpec)
            }
            is RegimeSelection.Rejected -> {
                Log.w(TAG, "maybeOverrideDsdSpecForDsp: PCM re-classify rejected: ${rewritten.reason}")
                DspOverrideResult.Refused(rewritten.reason)
            }
        }
    }

    /**
     * Single source of truth for DSD→PCM fallback classify construction.
     *
     * **Pure function:** reads engine state via lambdas, does not mutate currentRegimeSelection
     * or any other engine state.
     *
     * **Returned policy semantics:** the `policy` field on a
     * returned `RegimeSelection.Selected` carries the user-intent policy
     * ([policySnapshot], the session build's `assemblyPolicy`, always passed: it has no live default),
     * NOT the classifier-internal expediency policy. Callers publishing the returned regime via
     * `setCurrentRegimeSelection` can rely on `selection.policy == policySnapshot` to preserve the Iron
     * Seal invariant, and the stamp the witnesses read agrees with the policy the build used.
     *
     * **Returns null** only when no DSD stream is active or the source carries no rate; every other
     * refusal is the classifier's typed `RegimeSelection.Rejected` ([buildDsdPcmFallbackRegimeCore]).
     */
    fun buildDsdPcmFallbackRegime(
        spec: StreamSpec,
        @Suppress("UNUSED_PARAMETER") dvEnabled: Boolean,
        wideTargetSnapshot: com.voxmachinaaudio.player.common.WideOutputTarget = wideOutputTargetLive(),
        refusedRatesSnapshot: Set<Int> = provisionalRejectedRates(),
        // REQUIRED, never defaulted to the live policy: a silent live read here is the
        // torn-build fault; every caller passes the session build's assemblyPolicy.
        policySnapshot: FidelityPolicy,
    ): RegimeSelection? {
        val dsdInfo = activeDsdStreamInfo() ?: return null
        return buildDsdPcmFallbackRegimeCore(
            spec = spec,
            userPolicy = policySnapshot,
            dsdInfo = dsdInfo,
            wideOutputTarget = wideTargetSnapshot,
            refusedRatesHz = refusedRatesSnapshot,
            // The Wide Auto pair is the scan baseline (never the per-track override spec).
            scanBaselineRateHz = currentSpec?.sampleRateHz,
            profiles = currentProfiles,
            quirkProfile = currentScannerResult()?.quirkProfile
                ?: com.voxmachinaaudio.player.audio.device.DeviceQuirkRegistry.DEFAULT,
        )
    }


    /** Shared session adoption — called by [installBuild] section 3, under
     *  [installLock], for every domain. Sets engine state and publishes diagnostics;
     *  the `SessionCreated` dispatch is the installer's own (section 4, outside the
     *  lock).
     *
     *  [eqProc], [convolverProc], [crossfeedProc], [auditoryCompProc] are the four DSP
     *  processors built by [buildFloat]. They are non-null only for the
     *  float-session path; all other paths (DSD, integer) pass null defaults (no-op).
     *
     *  The window between [setActiveSession] (~L2341) and the completion of
     *  [dspChainManager.adoptSessionProcessors] (~L2387) is gated by two mechanisms:
     *  (1) UI disabled — [sessionAdopting] (exposed via [PlaybackEngine]) drives
     *      `dspMutationEnabled` in the ViewModel, greying out all DSP controls for the
     *      ~2 s cold-start span.
     *  (2) In-lock dispatch backstop — each of the four hot-swap methods checks
     *      [DspChainManager._sessionAdopting] INSIDE its per-processor lock and DROPs the
     *      mutation if set, so a latency-edge tap cannot install into the gap.
     *
     *  Together these ensure the (session ↔ manager) processor mirror is coherent when
     *  any hot-swap observes it. The mirror is not coherent "at all times" in the
     *  unconditional sense — it is coherent because the gate eliminates concurrent
     *  hot-swaps during the installation window.
     *
     *  [sessionAdopting] is launch-counted, not a bare Boolean latch —
     *  [DspChainManager.beginSessionAdoption] / [DspChainManager.endSessionAdoption]
     *  increment/decrement a private count under a lock and publish `count > 0`, so a
     *  superseded predecessor reaching its `finally` early (a builder's typed refusal
     *  or an installer drop) cannot clear the signal beneath a successor still
     *  mid-adoption. */
    private fun adoptSession(
        session: StreamingSession,
        assemblyResult: SessionFactory.SessionAssemblyResult,
        outputTargetFrames: Long,
        sourceMeta: SourceMetadata?,
        eqDiag: EqDiagnostics?,
        eqStatus: EqStatus,
        profile: DescriptorProfile,
        eqProc: com.voxmachinaaudio.player.engine.dsp.EqProcessor? = null,
        convolverProc: com.voxmachinaaudio.player.engine.dsp.ConvolverProcessor? = null,
        crossfeedProc: com.voxmachinaaudio.player.engine.dsp.CrossfeedProcessor? = null,
        auditoryCompProc: com.voxmachinaaudio.player.engine.dsp.AuditoryCompProcessor? = null,
        roomFailedIrRawSamples: FloatArray? = null,
    ) {
        setActiveRenderMetadata(assemblyResult.renderMetadata)
        setActiveClassificationInput(assemblyResult.classificationInput)
        setActiveTransportRegime((currentRegimeSelection() as? RegimeSelection.Selected)?.regime)
        Log.i(TAG, "adoptSession: activeTransportRegime=${(currentRegimeSelection() as? RegimeSelection.Selected)?.regime}")
        setActiveResamplerConfig(assemblyResult.resamplerConfig)
        setActiveSession(session)
        // G-CLIP: the session's clip ledger feeds the published counts for as long as the session runs.
        (session as? PacedStreamingSession)?.let {
            diagnosticsPublisher.attachClipLedger(it.clipLedger)
            // The resampler's dropped input is confessed in the same carrier.
            sessionResampler?.droppedInputSink = it.clipLedger::addResamplerDroppedInput
        }
        setTrackOffsetFrames(0L)
        setCurrentTrackDurationFrames(outputTargetFrames)
        clearPendingTransitions()
        resetRejectionLadder()

        // §SC11: Register boundary callback for Phase B commits.
        (session as? PacedStreamingSession)?.onBoundaryReached =
            { epoch -> onBoundaryReached(epoch) }
        // Wire scrobble listener to session.
        (session as? PacedStreamingSession)?.scrobbleListener = getScrobbleListener()
        // Wire the mid-stream stall
        // callback to the diagnostics publisher's mark/clear pair — the session
        // stays free of any direct publisher dependency (same seam as the
        // scrobble listener above). See PacedStreamingSession.onStreamStallChanged
        // for the invocation contract and the no-token-guard rationale.
        (session as? PacedStreamingSession)?.onStreamStallChanged = { stalled ->
            if (stalled) diagnosticsPublisher.markStreamStalled()
            else diagnosticsPublisher.clearStreamStalled()
        }
        // Live network-source truth
        // for the starvation-ceiling selection. Reuses the SAME predicate + URI
        // truth as the prewarm budget arms (PrewarmController.isHttpUri over
        // activeTrackUriString, which QueueEventBridge rewrites at every
        // cold-start / T14 / drain-swap commit) — live-first read, so mixed
        // local↔network queues stay truthful across same-regime swaps.
        (session as? PacedStreamingSession)?.isNetworkSourced = {
            com.voxmachinaaudio.player.engine.queue.PrewarmController
                .isHttpUri(activeTrackUriString())
        }
        // Seed session's track-generation token at
        // adoption so pacing snapshots published post-adoption carry a generation
        // matching the queue snapshot. Subsequent T14 / drain-swap commits update
        // this directly from the bridge.
        (session as? PacedStreamingSession)?.monotonicAdvanceTrackGeneration(queueSessionGeneration())

        // Mirror DSP processors under hot-swap locks AFTER
        // setActiveSession so that concurrent hot-swap callers see a coherent (manager ↔ session)
        // state. Float-session only — DSD/integer paths leave all four parameters null (no-op).
        (session as? PacedStreamingSession)?.let { pacedSession ->
            dspChainManager.adoptSessionProcessors(
                session = pacedSession,
                eq = eqProc,
                convolver = convolverProc,
                crossfeed = crossfeedProc,
                auditoryComp = auditoryCompProc,
                // The session's own room-build failure, from its seed: the manager's record is written at adoption only.
                roomBuildFailure = assemblyResult.classificationInput?.dynamic?.convolver?.roomBuildFailure,
                roomBuildFailureIrRawSamples = roomFailedIrRawSamples,
            )
        }

        diagnosticsPublisher.setStaticTier(
            source = sourceMeta,
            render = assemblyResult.renderMetadata,
            // Publication: the published selection is what the witnesses read. Its stamp is the policy of the classify or the DSP rewrite that
            // produced it: the assemblyPolicy for a per-track classify and for the in-lock DSP rewrite, but for a scan-probe spec with no
            // rewrite it is the probe's own stamp (WIDE), which can differ. Left as published.
            device = buildDeviceDiagnostics(profile, currentScanLog(), currentRegimeSelection()),
            resamplerConfig = assemblyResult.resamplerConfig,
            transportConfig = assemblyResult.transportConfig,
            // First-track / cold-start / adoption seam. Reads the bridge's
            // active StartTrack libraryResolution; overwrite semantics —
            // null publishes null, no inheritance from prior session.
            libraryResolution = activeLibraryResolution(),
        )
        // Exempt live read: publishes the CONFIGURED policy, which is the live preference by definition.
        diagnosticsPublisher.updateConfiguredPolicy(fidelityPolicyLive())
        diagnosticsPublisher.updateEq(eqDiag, eqStatus)
    }

    /**
     * Drop a session build superseded by a newer launch. Stops the never-adopted [session] —
     * idempotent from any state ([StreamingSession.stop] KDoc); a never-started
     * [PacedStreamingSession] holds no USB claim, sink, or native handle — its
     * private `claimAudioInterfaces()` is called only from `start()` — then
     * destroys any float-build-local DSP processors passed in ([eq], [convolver],
     * [crossfeed], [auditoryComp] — non-null only for a float build; they were built
     * for this build alone and were never adopted).
     *
     * Operates on LOCALS only. Never touches [dspChainManager],
     * [DspChainManager.adoptSessionProcessors], [setActiveSession], or the prewarm
     * slot: the claimed payload's release is the installer's (or the launch's own
     * catch's) decision, made beside this call — never inside it.
     *
     * Ownership rule: a superseded build cleans only what IT privately opened — the
     * cold integer helper's decoder travels as a [SessionBuild.privateCloseables]
     * entry (closed by the installer's drop), while the prewarm helper registers
     * nothing, because the prewarm pipeline belongs to the claimed payload the
     * launch owns and releases on its own path.
     */
    private fun dropSupersededBuild(
        session: StreamingSession,
        eq: EqProcessor? = null,
        convolver: ConvolverProcessor? = null,
        crossfeed: com.voxmachinaaudio.player.engine.dsp.CrossfeedProcessor? = null,
        auditoryComp: com.voxmachinaaudio.player.engine.dsp.AuditoryCompProcessor? = null,
    ) {
        session.stop()
        eq?.destroy()
        convolver?.destroy()
        crossfeed?.destroy()
        auditoryComp?.destroy()
    }


    /** Acquire a wake lock sized for the session duration. */
    private fun acquireSessionWakeLock(outputTargetFrames: Long, sampleRateHz: Int): PowerManager.WakeLock {
        val powerManager = appContext.getSystemService(Context.POWER_SERVICE) as PowerManager
        val wakeLock = powerManager.newWakeLock(
            PowerManager.PARTIAL_WAKE_LOCK,
            "VoxMachina::PlaybackSession",
        )
        val sessionDurationMs = outputTargetFrames / sampleRateHz * 1000L +
            (outputTargetFrames % sampleRateHz) * 1000L / sampleRateHz
        wakeLock.setReferenceCounted(false)
        wakeLock.acquire(sessionDurationMs + 10_000L)
        return wakeLock
    }

    /** Build DSD source metadata from activeDsdStreamInfo. */
    private fun buildDsdSourceMeta(): SourceMetadata? {
        return activeDsdStreamInfo()?.let { info ->
            SourceMetadataFactory.forDsd(
                dsdRateName = info.dsdRate?.displayName ?: "DSD",
                sampleRateHz = info.sampleRateHz.toInt(),
                channelCount = info.channelCount,
                durationMs = info.durationMs,
                // Envelope is parser-stamped on
                // `DsdStreamInfo.dsdContainer`; helper is a trivial passthrough.
                envelope = com.voxmachinaaudio.player.audio.dsd.DsdStreamUtils.deriveDsdEnvelope(info),
            )
        }
    }

    /** Acquire DSD byte source: prewarmed (from StreamPayload) or fresh open. */
    private fun acquireDsdByteSource(
        ctx: SessionCreationContext,
    ): com.voxmachinaaudio.player.audio.dsd.DsdByteReader {
        // Try prewarmed StreamPayload first (DoP or Native — byte source is format-agnostic).
        // StreamPayload.dsdByteSource is DsdByteReader — accepts HttpDsdByteSource.
        val prewarmed = (ctx.prewarmPayload as? SessionPayload.StreamPayload)?.dsdByteSource
        if (prewarmed != null) {
            Log.i(TAG, "DSD session using prewarmed DsdByteSource")
            return prewarmed
        }
        // Try staged pendingDsdByteSource (cold-start DSD from executeQueueStartTrack)
        val staged = consumePendingDsdByteSource()
        if (staged != null) {
            Log.i(TAG, "DSD session using staged DsdByteSource")
            return staged
        }
        // Fresh open
        val trackUri = activeTrackUriString()
            ?: throw java.io.IOException("No track URI for DSD stream")
        val dsdInfo = activeDsdStreamInfo()
            ?: throw java.io.IOException("No DSD stream info")
        // Route through chooseDsdByteSource — single source of dispatch truth for
        // all compressionType values (raw DSD and compressed). This is the cold-start
        // path; prewarm sites in QueueEventBridge call the same function.
        // compressionType trailing-space semantics: trimEnd() inside chooseDsdByteSource.
        return com.voxmachinaaudio.player.audio.dsd.DsdStreamUtils.chooseDsdByteSource(
            streamInfo = dsdInfo,
            streamFactory = { appContext.contentResolver.openInputStream(android.net.Uri.parse(trackUri)) },
            context = appContext,
            uri = android.net.Uri.parse(trackUri),
        ) ?: throw java.io.IOException("Cannot open DSD stream")
    }


    /**
     * What a builder publishes to the shared domain fields — one record, published by
     * [installBuild] section 3 in the order rate → bypass → swappables → resampler →
     * DSD/byte/float pipelines. Every field is null / false
     * for the domains that do not own it; the installer clears the previous domain
     * first, so a null here means "not set", never "leave the old value".
     */
    private class SessionDomain(
        val swappablePcm: SwappablePcmSource? = null,
        val swappableByte: SwappableByteSource? = null,
        val swappableDsd: com.voxmachinaaudio.player.audio.dsd.SwappableDsdByteSource? = null,
        val dsdPipeline: com.voxmachinaaudio.player.audio.dsd.BufferedDsdByteSourcePipeline.Pipeline? = null,
        val byteSessionPipeline: BufferedByteSourcePipeline.Pipeline? = null,
        /**
         * The adopted float prewarm pipeline, published to the SLM's
         * `activeSessionPipeline` (its start path does not read the prewarm slot —
         * B5 claims it at context creation, so the launch wires what it adopted).
         */
        val floatSessionPipeline: BufferedSourcePipeline.Pipeline? = null,
        val resampler: HotSwappableResamplerSource? = null,
        /** The post-resampler (spec) rate; float domain only. */
        val dspProcessingRateHz: Int? = null,
        val integerBypass: Boolean = false,
    )

    /** The float domain's four session-local DSP processors (null elsewhere). */
    private class SessionProcessors(
        val eq: EqProcessor? = null,
        val convolver: ConvolverProcessor? = null,
        val crossfeed: com.voxmachinaaudio.player.engine.dsp.CrossfeedProcessor? = null,
        val auditoryComp: com.voxmachinaaudio.player.engine.dsp.AuditoryCompProcessor? = null,
        /** The failed room's identity ([ConvolverIr.rawSamples]) beside the session's failure; threaded to adoption. */
        val roomFailedIrRawSamples: FloatArray? = null,
    )

    /**
     * One assembled, not-yet-published session build. A builder
     * returns this and performs NO shared write; [installBuild] is the only publisher.
     *
     * @property songId captured at build time from the orchestrator's request (a live
     *   read at seed time could name a successor's track).
     * @property decimatorPipeline the float DSD-decimated pipeline, staged as the
     *   pending DSD→PCM pipeline in section 5 (after the cascade).
     * @property adoptedPayload the claimed prewarm payload this build adopted
     *   (`=== ctx.prewarmPayload`), or null when it built cold / rejected the prewarm.
     * @property seekBinder binds `onSeekRequested` on the session, invoked in section 3
     *   before adoption for every domain (`dispatchSeekAfterStartAndPreservePause` calls `session.seekTo`
     *   directly, so the closure's earlier availability is benign).
     * @property abort the arm's private cleanup (its own pipelines, its wake lock),
     *   captured once; called by the arm's catch AND by the installer's drops.
     * @property privateCloseables what this build privately opened (the integer
     *   decoder) — never the claimed prewarm, which the launch owns separately.
     * @property manualResamplerConfig the float arm's Iron Furnace configuration when
     *   the rates differ; applied in section 5 (after the cascade).
     * @property usesOrchestratorPipeline true for the float domain, whose cold start
     *   consumes the orchestrator's prepared producer pipeline at session start; the
     *   other domains have section 2 stop that pipeline when nothing was claimed.
     */
    private class SessionBuild(
        val assemblyResult: SessionFactory.SessionAssemblyResult,
        val domain: SessionDomain,
        val processors: SessionProcessors,
        val sourceMeta: SourceMetadata?,
        val outputTargetFrames: Long,
        val eqDiag: EqDiagnostics?,
        val eqStatus: EqStatus,
        val songId: Long,
        val decimatorPipeline: com.voxmachinaaudio.player.audio.dsd.BufferedDsdPcmPipeline.Pipeline?,
        val adoptedPayload: SessionPayload?,
        val seekBinder: ((PacedStreamingSession) -> Unit)?,
        val abort: () -> Unit,
        val privateCloseables: List<AutoCloseable>,
        val manualResamplerConfig: ResamplerConfiguration?,
        val usesOrchestratorPipeline: Boolean,
    )

    /**
     * Installer section 5's verdict: decided under
     * [installLock] from the SLM's start-ownership claim, acted on outside it.
     */
    private enum class SectionFiveDisposition {
        /** START_PATH with the guard live: the seeds were written under the lock. */
        SEEDED,

        /**
         * START_PATH with the guard cancelled: the session started and was then stopped;
         * the pacing loop's `finally` owns its cleanup and its terminal.
         */
        STARTED_THEN_STOPPED,

        /**
         * No start ever ran (owner null or NO_OWNER_CLEANUP): the launch drops the
         * build and reports CANCELLED, regardless of the guard.
         */
        DROPPED,
    }

    /**
     * The integer builder's outcome. A nullable cannot encode
     * "superseded before a session existed" (the HTTP helper's post-open check),
     * and a superseded integer build must NEVER fall through to a float build.
     */
    private sealed interface IntegerOutcome {
        class Built(val build: SessionBuild) : IntegerOutcome
        data object Superseded : IntegerOutcome
        data object NotPossible : IntegerOutcome
    }

    /**
     * The nested integer helpers' result ([tryBuildIntegerSession],
     * [tryBuildIntegerSessionFromPrewarm]): an assembled session with the locals the
     * outer builder needs, or a typed refusal. [Superseded] is produced only by the
     * HTTP helper's post-open check (P4).
     */
    private sealed interface IntegerAssembly {
        class Assembled(
            val assemblyResult: SessionFactory.SessionAssemblyResult,
            val bytePipeline: BufferedByteSourcePipeline.Pipeline,
            val swappableByte: SwappableByteSource,
            val sourceMeta: SourceMetadata,
            val privateCloseables: List<AutoCloseable>,
        ) : IntegerAssembly
        data object Superseded : IntegerAssembly
        data object NotPossible : IntegerAssembly
    }


    /**
     * The ONE installer. Every shared engine write on the
     * session-creation path happens here (the atomic slot claim at context
     * creation is the sole exception). Three locked sections, two unlocked gaps, in the
     * order the four arms published:
     *
     * 1. `synchronized(installLock)`: consult. Cancelled → leave the lock, then
     *    `build.abort()`, close the private closeables, release the claimed payload,
     *    [dropSupersededBuild], CANCELLED through the gate, return.
     * 2. Unlocked: release the claimed-not-adopted payload (the 500 ms join); when nothing was claimed and the domain
     *    is not float, stop the orchestrator's prepared producer pipeline.
     * 3. `synchronized(installLock)`: consult → cancelled: drop as in 1 plus
     *    `build.adoptedPayload?.release()` (this build owned it; a successor builds
     *    cold). Else clear the
     *    previous domain once, publish [SessionBuild.domain], bind seek, and
     *    [adoptSession] minus its `SessionCreated` dispatch. The bounded native
     *    destroys inside [DspChainManager.adoptSessionProcessors] are the named
     *    exception; nothing else blocks under the lock.
     * 4. Unlocked: `SessionCreated` — its synchronous cascade (`onEvent` →
     *    `StartSession` → `executeStartSession` with its 2 s latch awaits) runs
     *    outside every lock, where it ran before relative to the field writes.
     * 5. `synchronized(installLock)`: read the SLM's start-ownership claim ONCE
     *    ([sessionStartOwner]) and decide by it — never by the
     *    guard alone. (a) START_PATH with the guard live → the tail in the old order:
     *    the float arm's manual resampler configuration, `onSessionMetaReady`,
     *    `onSessionSongIdReady`, `setPendingDsdPcmPipeline` (after the cascade read
     *    it — preserved exactly). (b) START_PATH with the guard
     *    cancelled → the session started and was then stopped: outside the lock, stop the
     *    eagerly started, never-staged decimator and nothing else — the pacing loop's
     *    `finally` owns the cleanup and publishes the terminal through the gate
     *    (the gate's CAS stays as tripwire). (c) owner null or
     *    NO_OWNER_CLEANUP → no start ever ran (the FSM dropped `SessionCreated`,
     *    or a stop's cleanup claimed first): outside the lock, abort the build's
     *    private producers, stop the decimator, close the private closeables (the cold
     *    integer decoder, the float resampler — closed only here and in sections 1/3,
     *    where the producer truly never started), release the adopted payload,
     *    CANCELLED through the gate — REGARDLESS of the guard. A stop that reached
     *    `installLock` only after this section took it left the guard live; a
     *    guard-keyed drop would then publish no terminal and the FSM would hold
     *    STOPPING for good. Arm (c) needs no [dropSupersededBuild] and no processor
     *    destroy: a never-started [PacedStreamingSession] holds no USB claim, sink or
     *    native handle (`stop()` is flag-only; `claimAudioInterfaces()` runs only from
     *    `start()`), and the mirrored processors are destroyed by the next launch's
     *    section-3 clear.
     *
     *    Concurrency of (c): when the owner is NO_OWNER_CLEANUP the stop thread's
     *    `cleanupSessionState` may be RUNNING concurrently (it stopAndJoins the
     *    published `activeDsdPipeline` / `activeByteSessionPipeline` / …); when the
     *    owner is null that cleanup is en route and runs after. Arm (c) therefore
     *    relies on the pipelines' repeatable stop contracts — `stopAndJoin` = the
     *    requestStop flag + the producer's idempotent `upstream.close()` + a bounded
     *    join; `SessionPayload.release()` = that same flag-and-join, or a close, safe
     *    to call on any payload — the SAME overlap exists between the section-5 drop
     *    and the stop's no-owner cleanup. No lock is added.
     *    For the INTEGER domain specifically, `build.abort()` releases only the
     *    acquired wake lock ([buildInteger]'s `IntegerOutcome.Built` construction:
     *    `abort = { if (wakeLock.isHeld) wakeLock.release() }`) — the published
     *    `activeByteSessionPipeline`'s own `stopAndJoin` on a DROPPED integer build is
     *    NOT the abort's doing; it belongs to the SLM's no-owner `cleanupSessionState`
     *    (running or en route, per the paragraph above), the same as every other
     *    published pipeline this arm never touches directly.
     *
     * [publishTerminal] is never invoked under the lock: each locked section decides,
     * leaves the lock, drops locals, then publishes.
     */
    private fun installBuild(ctx: SessionCreationContext, build: SessionBuild) {
        val launch = ctx.launch
        val session = build.assemblyResult.session

        val droppedBeforeRelease = synchronized(installLock) {
            ctx.openGuard.isCancelled
        }
        if (droppedBeforeRelease) {
            Log.i(TAG, "Session build superseded — dropping quietly (installer section 1)")
            build.abort()
            build.privateCloseables.forEach { closeable -> runCatching { closeable.close() } }
            launch.releaseClaimedPayload()
            dropSupersededBuild(
                session,
                build.processors.eq, build.processors.convolver,
                build.processors.crossfeed, build.processors.auditoryComp,
            )
            publishTerminal(launch, SessionOutcome.CANCELLED)
            return
        }

        if (ctx.prewarmPayload !== build.adoptedPayload) {
            launch.releaseClaimedPayload()
        } else {
            launch.forgetClaimedPayload()
        }
        if (ctx.prewarmPayload == null && !build.usesOrchestratorPipeline) {
            // B10: stopAndJoin waits for producer exit; the pipeline's finally closes upstream.
            orchestrator()?.preparedProducerPipeline()?.stopAndJoin()
        }

        val droppedBeforePublish = synchronized(installLock) {
            if (ctx.openGuard.isCancelled) {
                true
            } else {
                // Clear the previous domain — the union of what the four arms cleared.
                activeEqProcessor?.destroy()
                activeEqProcessor = null
                activeCrossfeedProcessor?.destroy()
                activeCrossfeedProcessor = null
                activeAuditoryCompProcessor?.destroy()
                activeAuditoryCompProcessor = null
                activeConvolverProcessor?.destroy()
                activeConvolverProcessor = null
                setActiveSwappableSource(null)
                setActiveSwappableByteSource(null)
                setActiveSwappableDsdByteSource(null)
                sessionResampler = null
                setActiveDsdPipeline(null)
                setActiveByteSessionPipeline(null)
                // The SLM's float session pipeline: nulled by its own cleanup after a run
                // session, but a build published-then-stopped before start (section 5
                // drop) leaves the reference behind — clear it here so the SLM's start
                // path never mistakes a predecessor's pipeline for this build's prewarm.
                setActiveSessionPipeline(null)

                // Publish this build's domain: rate → bypass → swappables → resampler → pipelines.
                build.domain.dspProcessingRateHz?.let { activeDspProcessingRateHz = it }
                setQueueIntegerBypassActive(build.domain.integerBypass)
                build.domain.swappablePcm?.let { setActiveSwappableSource(it) }
                build.domain.swappableByte?.let { setActiveSwappableByteSource(it) }
                build.domain.swappableDsd?.let { setActiveSwappableDsdByteSource(it) }
                sessionResampler = build.domain.resampler
                build.domain.dsdPipeline?.let { setActiveDsdPipeline(it) }
                build.domain.byteSessionPipeline?.let { setActiveByteSessionPipeline(it) }
                build.domain.floatSessionPipeline?.let { setActiveSessionPipeline(it) }

                (session as? PacedStreamingSession)?.let { paced ->
                    build.seekBinder?.invoke(paced)
                    // The session's own classified policy and the start-publish hook.
                    // The session's OWN classification is the nullable one (null for a scan-probe spec, which is
                    // hold-ineligible); the assemblyPolicy is never stamped here, for the live preference never grants a hold.
                    paced.policyClassifiedUnder = ctx.policyClassifiedUnder
                    paced.onTransportSettled = onSessionTransportSettled
                    paced.onPassageEdgeHardwareStep = onPassageEdgeHardwareStep
                }

                adoptSession(
                    session = session,
                    assemblyResult = build.assemblyResult,
                    outputTargetFrames = build.outputTargetFrames,
                    sourceMeta = build.sourceMeta,
                    eqDiag = build.eqDiag,
                    eqStatus = build.eqStatus,
                    profile = ctx.profile,
                    eqProc = build.processors.eq,
                    convolverProc = build.processors.convolver,
                    crossfeedProc = build.processors.crossfeed,
                    auditoryCompProc = build.processors.auditoryComp,
                    roomFailedIrRawSamples = build.processors.roomFailedIrRawSamples,
                )
                false
            }
        }
        if (droppedBeforePublish) {
            Log.i(TAG, "Session build superseded — dropping quietly (installer section 3)")
            build.abort()
            build.privateCloseables.forEach { closeable -> runCatching { closeable.close() } }
            build.adoptedPayload?.release()
            dropSupersededBuild(
                session,
                build.processors.eq, build.processors.convolver,
                build.processors.crossfeed, build.processors.auditoryComp,
            )
            publishTerminal(launch, SessionOutcome.CANCELLED)
            return
        }

        dispatchCoordinatorEvent(CoordinatorEvent.SessionCreated(session))

        val disposition = synchronized(installLock) {
            // Read ONCE under the lock. The FSM's drop of
            // SessionCreated and a stop's no-owner cleanup are both visible
            // here as "not START_PATH" — the drop is decided by the owner, never by the
            // guard: a stop that took installLock after this section leaves the guard
            // live, and a guard-keyed drop would publish no terminal.
            val owner = sessionStartOwner()
            when {
                owner == null || owner == SessionLifecycleManager.StartOwner.NO_OWNER_CLEANUP -> SectionFiveDisposition.DROPPED
                ctx.openGuard.isCancelled -> SectionFiveDisposition.STARTED_THEN_STOPPED
                else -> {
                    build.manualResamplerConfig?.let { manualResamplerConfig ->
                        setActiveResamplerConfig(manualResamplerConfig)
                        diagnosticsPublisher.setStaticTier(
                            source = build.sourceMeta,
                            render = build.assemblyResult.renderMetadata,
                            // Publication: the published selection, as at adoptSession; the same exception holds (a scan-probe spec with no DSP rewrite carries the probe's own stamp, not the assemblyPolicy).
                            device = buildDeviceDiagnostics(ctx.profile, currentScanLog(), currentRegimeSelection()),
                            resamplerConfig = manualResamplerConfig,
                            transportConfig = build.assemblyResult.transportConfig,
                            // Float-session session-build path. Same semantics as adoptSession seam.
                            libraryResolution = activeLibraryResolution(),
                        )
                    }
                    // Seed RG scalar after session adoption.
                    onSessionMetaReady(build.sourceMeta)
                    // Additive songId seed alongside onSessionMetaReady.
                    onSessionSongIdReady(build.songId)
                    // Stage the DSD→PCM pipeline for executeStartSession to consume.
                    setPendingDsdPcmPipeline(build.decimatorPipeline)
                    SectionFiveDisposition.SEEDED
                }
            }
        }
        when (disposition) {
            SectionFiveDisposition.SEEDED -> Unit
            SectionFiveDisposition.STARTED_THEN_STOPPED -> {
                Log.i(TAG, "Session build stopped after start — the pacing loop owns its terminal (installer section 5)")
                // The decimator was eagerly started by the float builder and never staged
                // (the seeds arm did not run): stop it here. Nothing else — no abort, no
                // private-closeable close, no payload release, no terminal — the session
                // is the SLM loop's, whose finally cleans and publishes through the gate.
                build.decimatorPipeline?.stopAndJoin()
            }
            SectionFiveDisposition.DROPPED -> {
                Log.i(TAG, "Session build published but never started — SessionCreated dropped by the FSM, or stopped before its start; reporting CANCELLED (installer section 5)")
                build.abort()
                build.decimatorPipeline?.stopAndJoin()
                // The private closeables (the cold integer decoder, the float resampler):
                // their producer never started — no start ran for this adoption — so no
                // pipeline finally and no session chain will close them; this build's
                // private closeables do. See the KDoc's arm (c) concurrency note.
                build.privateCloseables.forEach { closeable -> runCatching { closeable.close() } }
                build.adoptedPayload?.release()
                publishTerminal(launch, SessionOutcome.CANCELLED)
            }
        }
    }

    // Domain builders are pure: no shared write.

    /**
     * DoP builder. Assembles a DoP session over a DSD byte source (prewarmed
     * [SessionPayload.StreamPayload], staged cold-start source, or a fresh open) and
     * returns the build; throws on failure after its own private cleanup. No shared
     * write, no consult: the installer decides.
     */
    private fun buildDop(ctx: SessionCreationContext): SessionBuild {
        val dsdInfo = activeDsdStreamInfo()
            ?: throw IllegalStateException("DoP session requested but DSD stream context missing")
        val dsdRate = dsdInfo.dsdRate
            ?: throw IllegalStateException("DoP session requested but DSD rate unknown")

        val dopTargetFrames = dsdInfo.sampleCountPerChannel / 16
        val wakeLock = acquireSessionWakeLock(dopTargetFrames, ctx.spec.sampleRateHz)

        val dsdByteSource = try {
            acquireDsdByteSource(ctx)
        } catch (e: Exception) {
            if (wakeLock.isHeld) wakeLock.release()
            throw e
        }

        var pipelineOrNull: com.voxmachinaaudio.player.audio.dsd.BufferedDsdByteSourcePipeline.Pipeline? = null
        try {
            pipelineOrNull = com.voxmachinaaudio.player.audio.dsd.BufferedDsdByteSourcePipeline.wrap(
                upstream = dsdByteSource,
                channelCount = ctx.spec.channelCount,
                dsdRateHz = dsdInfo.sampleRateHz,
                dsdRate = dsdRate,
            )
            pipelineOrNull.producerThread.start()
            if (!pipelineOrNull.readyLatch.await(2, TimeUnit.SECONDS)) {
                Log.w(TAG, "DSD DoP producer latch timed out — proceeding anyway")
            }
        } catch (e: Exception) {
            VoxLog.e(TAG, "DoP pipeline setup failed", e)
            if (pipelineOrNull != null) {
                pipelineOrNull.stopAndJoin()
            } else {
                try { dsdByteSource.close() } catch (_: Exception) { }
            }
            if (wakeLock.isHeld) wakeLock.release()
            throw e
        }
        val dsdPipeline = checkNotNull(pipelineOrNull)

        val swappableDsd = com.voxmachinaaudio.player.audio.dsd.SwappableDsdByteSource(dsdPipeline.source)

        // The arm's private cleanup, captured once: called by this arm's catch and by
        // the installer's drops (`abort`).
        val abort = { dsdPipeline.stopAndJoin(); if (wakeLock.isHeld) wakeLock.release() }

        try {
            val assemblyResult = SessionFactory.createDopSession(
                device = ctx.device,
                connection = ctx.connection,
                profile = ctx.profile,
                spec = ctx.spec,
                dsdByteSource = swappableDsd,
                dsdStreamInfo = dsdInfo,
                dsdRate = dsdRate,
                targetFrames = dopTargetFrames,
                wakeLock = wakeLock,
                quirkProfile = currentScannerResult()?.quirkProfile
                    ?: com.voxmachinaaudio.player.audio.device.DeviceQuirkRegistry.DEFAULT,
                clockRangeQuerySucceeded = currentScannerResult()?.clockRangeQuerySucceeded ?: false,
                scanBaselineRateHz = currentSpec?.sampleRateHz ?: ctx.spec.sampleRateHz,
                postSetCurDelayOverrideMs = postSetCurDelayOverrideMs(),
                reservoirCapacityOverrideBytes = reservoirSizeMb()?.let { it * 1024 * 1024 },
                postSetInterfaceDelayOverrideMs = postSetInterfaceDelayOverrideMs(),
                setInterfaceRetryCountOverride = setInterfaceRetryCountOverride(),
                forceIfaceResetOverride = forceIfaceResetOverride(),
                runOnAc = usbConnectionManager,
            )

            val dopSourceMeta = buildDsdSourceMeta() ?: ctx.prewarmSourceMetadata ?: orchestrator()?.sourceMetadata()
            Log.i(TAG, "DoP session built: ${dsdRate.displayName} carrier=${ctx.spec.sampleRateHz}Hz")
            return SessionBuild(
                assemblyResult = assemblyResult,
                domain = SessionDomain(swappableDsd = swappableDsd, dsdPipeline = dsdPipeline),
                processors = SessionProcessors(),
                sourceMeta = dopSourceMeta,
                outputTargetFrames = dopTargetFrames,
                eqDiag = null,
                eqStatus = EqStatus.ABSENT,
                songId = launchSongId(),
                decimatorPipeline = null,
                adoptedPayload = ctx.prewarmPayload as? SessionPayload.StreamPayload,
                seekBinder = { dopPacedSession ->
                    dopPacedSession.onSeekRequested = { sessionContinuousFrame ->
                        val trackRelative = (sessionContinuousFrame - trackOffsetFrames()).coerceAtLeast(0)
                        val assemblerSeek = dopPacedSession.assemblerSeekFn
                        if (assemblerSeek != null) {
                            val actualFrame = assemblerSeek.invoke(trackRelative)
                            trackOffsetFrames() + actualFrame
                        } else {
                            // Route seek through the swappable wrapper, NOT
                            // the `dsdPipeline` local. The pipeline is stopped by the T14 DoP branch
                            // (QueueEventBridge.performImmediateCutCommit: setActiveDsdPipeline(null)),
                            // so closing over it produces a stale stopped-pipeline reference after
                            // a same-regime DoP cut. SwappableDsdByteSource.seekTo delegates to
                            // AtomicReference.current.get().seekTo — live read, always the new source
                            // after swapSource. Symmetric with Native DSD's assembler-through-swappable
                            // pattern in buildNative's seek binder.
                            val dsdBytesPerDopSample = 2
                            val dsdByteOffset = trackRelative * dsdBytesPerDopSample
                            val actualDsdOffset = swappableDsd.seekTo(dsdByteOffset)
                            val actualTrackRelativeFrame = actualDsdOffset / dsdBytesPerDopSample
                            dopPacedSession.resetDopMarker(actualTrackRelativeFrame % 2 == 0L)
                            activeEqProcessor?.resetState()
                            activeCrossfeedProcessor?.resetState()
                            activeAuditoryCompProcessor?.resetState()
                            activeConvolverProcessor?.resetState()
                            trackOffsetFrames() + actualTrackRelativeFrame
                        }
                    }
                },
                abort = abort,
                privateCloseables = emptyList(),
                manualResamplerConfig = null,
                usesOrchestratorPipeline = false,
            )
        } catch (e: Exception) {
            VoxLog.e(TAG, "DoP session creation failed", e)
            abort()
            throw e
        }
    }

    /**
     * Native-DSD builder. Twin of [buildDop] over the RAW_DATA alternate setting.
     * No shared write, no consult: the installer decides.
     */
    private fun buildNative(ctx: SessionCreationContext): SessionBuild {
        check(ctx.profile.formatType == DescriptorProfile.FORMAT_TYPE_RAW_DATA) {
            "DSD_RAW session requires RAW_DATA alt (formatType=${ctx.profile.formatType}, alt=${ctx.profile.alternateSetting})"
        }
        val dsdInfo = activeDsdStreamInfo()
            ?: throw IllegalStateException("DSD Native session requested but DSD stream context missing")
        val dsdRate = dsdInfo.dsdRate
            ?: throw IllegalStateException("DSD Native session requested but DSD rate unknown")

        val decimationFactor = (dsdInfo.sampleRateHz / ctx.spec.sampleRateHz).toInt()
        val nativeTargetFrames = dsdInfo.sampleCountPerChannel / decimationFactor
        val wakeLock = acquireSessionWakeLock(nativeTargetFrames, ctx.spec.sampleRateHz)

        val dsdByteSource = try {
            acquireDsdByteSource(ctx)
        } catch (e: Exception) {
            if (wakeLock.isHeld) wakeLock.release()
            throw e
        }

        var pipelineOrNull: com.voxmachinaaudio.player.audio.dsd.BufferedDsdByteSourcePipeline.Pipeline? = null
        try {
            pipelineOrNull = com.voxmachinaaudio.player.audio.dsd.BufferedDsdByteSourcePipeline.wrap(
                upstream = dsdByteSource,
                channelCount = ctx.spec.channelCount,
                dsdRateHz = dsdInfo.sampleRateHz,
                dsdRate = dsdRate,
            )
            pipelineOrNull.producerThread.start()
            if (!pipelineOrNull.readyLatch.await(2, TimeUnit.SECONDS)) {
                Log.w(TAG, "DSD Native producer latch timed out — proceeding anyway")
            }
        } catch (e: Exception) {
            VoxLog.e(TAG, "DSD Native pipeline setup failed", e)
            if (pipelineOrNull != null) {
                pipelineOrNull.stopAndJoin()
            } else {
                try { dsdByteSource.close() } catch (_: Exception) { }
            }
            if (wakeLock.isHeld) wakeLock.release()
            throw e
        }
        val dsdPipeline = checkNotNull(pipelineOrNull)

        val swappableDsd = com.voxmachinaaudio.player.audio.dsd.SwappableDsdByteSource(dsdPipeline.source)

        // The arm's private cleanup, captured once (see buildDop).
        val abort = { dsdPipeline.stopAndJoin(); if (wakeLock.isHeld) wakeLock.release() }

        try {
            val assemblyResult = SessionFactory.createDsdNativeSession(
                device = ctx.device,
                connection = ctx.connection,
                profile = ctx.profile,
                spec = ctx.spec,
                dsdByteSource = swappableDsd,
                dsdStreamInfo = dsdInfo,
                dsdRate = dsdRate,
                targetFrames = nativeTargetFrames,
                wakeLock = wakeLock,
                quirkProfile = currentScannerResult()?.quirkProfile
                    ?: com.voxmachinaaudio.player.audio.device.DeviceQuirkRegistry.DEFAULT,
                clockRangeQuerySucceeded = currentScannerResult()?.clockRangeQuerySucceeded ?: false,
                scanBaselineRateHz = ctx.spec.sampleRateHz,  // DSD Native: self-referential, guard disabled
                postSetCurDelayOverrideMs = postSetCurDelayOverrideMs(),
                reservoirCapacityOverrideBytes = reservoirSizeMb()?.let { it * 1024 * 1024 },
                postSetInterfaceDelayOverrideMs = postSetInterfaceDelayOverrideMs(),
                setInterfaceRetryCountOverride = setInterfaceRetryCountOverride(),
                forceIfaceResetOverride = forceIfaceResetOverride(),
                runOnAc = usbConnectionManager,
            )

            val nativeSourceMeta = buildDsdSourceMeta() ?: ctx.prewarmSourceMetadata ?: orchestrator()?.sourceMetadata()
            Log.i(TAG, "DSD Native session built: ${dsdRate.displayName} packed=${ctx.spec.sampleRateHz}Hz")
            return SessionBuild(
                assemblyResult = assemblyResult,
                domain = SessionDomain(swappableDsd = swappableDsd, dsdPipeline = dsdPipeline),
                processors = SessionProcessors(),
                sourceMeta = nativeSourceMeta,
                outputTargetFrames = nativeTargetFrames,
                eqDiag = null,
                eqStatus = EqStatus.ABSENT,
                songId = launchSongId(),
                decimatorPipeline = null,
                adoptedPayload = ctx.prewarmPayload as? SessionPayload.StreamPayload,
                seekBinder = { nativeSession ->
                    nativeSession.onSeekRequested = { sessionContinuousFrame ->
                        val trackRelative = (sessionContinuousFrame - trackOffsetFrames()).coerceAtLeast(0)
                        val actualFrame = nativeSession.assemblerSeekFn?.invoke(trackRelative) ?: trackRelative
                        trackOffsetFrames() + actualFrame
                    }
                },
                abort = abort,
                privateCloseables = emptyList(),
                manualResamplerConfig = null,
                usesOrchestratorPipeline = false,
            )
        } catch (e: Exception) {
            VoxLog.e(TAG, "DSD Native session creation failed", e)
            abort()
            throw e
        }
    }

    /**
     * [releaseForeignPrewarm] over this launch's context: the claimed payload and its carriers (source metadata,
     * target frames, file duration) are read from [ctx], the rule is applied for [arm] under the build's assemblyPolicy, and the
     * context comes back with the claim replaced when a foreign payload was released. The same instance when nothing
     * was foreign. Skipped (the same instance) when no orchestrator is bound: the arm then fails exactly as it did.
     *
     * What this empties is the CONTEXT's carriers, and only those. The queue bridge's own `@Volatile` prewarm
     * suppliers (`prewarmSourceMetadata()`, read first by the integer cold path, and the `queueEventBridge.prewarm*`
     * fallback of `PlaybackEngine.publishWorkflowSnapshot`) still hold the released payload's values. That is lawful
     * only because they describe the SAME track: source metadata is a property of the file, identical whichever
     * family built it, so the integer cold path reading it first gets the value the orchestrator would give; and the
     * snapshot fallback is consulted only behind `?:`, so the orchestrator's own values (target frames in the
     * source's PCM domain, duration) win as soon as it is built, which this rule has just done.
     */
    private fun withoutForeignPrewarm(ctx: SessionCreationContext, arm: PrewarmArm): SessionCreationContext {
        val orch = orchestrator() ?: return ctx
        val claimed = ClaimedPrewarm(ctx.prewarmPayload, ctx.prewarmSourceMetadata, ctx.prewarmTargetFrames, ctx.prewarmFileDurationMs)
        val kept = releaseForeignPrewarm(
            claimed = claimed,
            arm = arm,
            bitPerfect = ctx.assemblyPolicy == FidelityPolicy.BIT_PERFECT,
            modulatedTarget = ModulatedPayloadFactory.wireRateOf(ctx.spec),
            dsdSourceActive = activeDsdStreamInfo() != null,
            launchCancelled = { ctx.openGuard.isCancelled },
            buildPipeline = { orch.buildPipeline() },
        )
        return if (kept === claimed) ctx else ctx.copy(
            prewarmPayload = kept.payload,
            prewarmSourceMetadata = kept.sourceMetadata,
            prewarmTargetFrames = kept.targetFrames,
            prewarmFileDurationMs = kept.fileDurationMs,
        )
    }

    /**
     * True when this launch builds the MODULATED family: the regime the classifier produced for the
     * track says its bytes are modulated PCM, or the prewarm payload the launch claimed is one.
     * A read of the TRACK's published regime fact, not of a policy: only a later track's classify republishes it,
     * so it stays on the selection. (The selection's policy STAMP is the assemblyPolicy for a per-track classify, but a
     * scan-probe spec with no DSP rewrite carries the probe's own stamp; this read uses the regime, never the stamp.)
     */
    private fun usesModulatedFamily(ctx: SessionCreationContext): Boolean =
        ctx.prewarmPayload is SessionPayload.ModulatedPayload ||
            (currentRegimeSelection() as? RegimeSelection.Selected)?.regime?.sourceKind ==
            com.voxmachinaaudio.player.engine.regime.TransportSourceKind.MODULATED_PCM

    /**
     * Modulated builder: PCM the `MODULATED_DSD` creed turns into
     * DSD, on a native DSD wire. The sibling of [buildNative]; same shape, none of its file-DSD
     * truths.
     *
     * - The payload is ADOPTED from the claimed prewarm (a [SessionPayload.ModulatedPayload] with a
     *   fresh reader), or built cold from the orchestrator's prepared pipeline: its never-started
     *   decoder is CLAIMED (ownership transfer, so no float producer is ever started over it) and
     *   handed to the same [ModulatedPayloadFactory] the prewarm builder uses.
     * - `acquireDsdByteSource` is bypassed (there is no DSD byte source to acquire) and there is no
     *   `require(activeDsdStreamInfo())`: no DSD file exists, and no stream info is set or fabricated.
     * - The byte pipeline is the same [BufferedDsdByteSourcePipeline] the native builder wraps, so the
     *   modulation runs on its own producer thread behind a ring; the time from producer start to the
     *   ring's first fill is measured on the pipeline (`fillElapsedNanos`) and the await (the forged
     *   per-source budget, `prewarmReadyLatchSecondsFor`) proceeds on a timeout exactly as the native
     *   precedent does.
     * - The session's length is the decoder's total source frames re-expressed at the packed wire
     *   rate (multiply-first, Long).
     * - Seek is the native chain's: the assembler's `seekTo` -> the swappable -> the pipeline ->
     *   the reader's `seekTo` (byte offset -> source frame, landed offset returned).
     *
     * Throws on failure after its own private cleanup. No shared write: the installer publishes.
     */
    private fun buildModulated(ctx: SessionCreationContext): SessionBuild {
        check(ctx.profile.formatType == DescriptorProfile.FORMAT_TYPE_RAW_DATA) {
            "Modulated DSD session requires RAW_DATA alt (formatType=${ctx.profile.formatType}, alt=${ctx.profile.alternateSetting})"
        }
        val packedRateHz = ctx.spec.sampleRateHz
        val target = ModulatedPayloadFactory.wireRateOf(ctx.spec) ?: throw IllegalStateException(
            "Modulated DSD session: the packed rate ${packedRateHz}Hz at ${ctx.spec.subslotSize}-byte subslots names no DSD rate",
        )

        // A Ready prewarm outlives a rate change (the swap cancel clears only STAGED swaps), a
        // step-down re-entry crosses the same seam, and so does a change of fidelity policy.
        // By here the dispatcher's one foreign-prewarm rule ([releaseForeignPrewarm], run in runLaunch before
        // this arm) has released the three PCM families this arm cannot adopt - an Integer payload, a Float payload,
        // and a Modulated payload baked at another rate than this wire's - and cold-built the active orchestrator.
        // It deliberately keeps a DSD-file (DoP / Native) payload and a decimator payload: those are not PCM the
        // creed modulates, and the classifier refuses a non-native DSD file upstream, before this arm runs. What ctx
        // still holds is therefore adoptable or absent; [adoptOrClose] stays as the idempotent guard of that fact.
        // Null back means "no payload adopted: claim the orchestrator's prepared pipeline".
        val adopted = (ctx.prewarmPayload as? SessionPayload.ModulatedPayload)
            ?.let { ModulatedPayloadFactory.adoptOrClose(it, target) }
        val payload: SessionPayload.ModulatedPayload
        val sourceMeta: SourceMetadata
        val targetFrames: Long
        if (adopted != null) {
            Log.i(TAG, "Modulated session using prewarmed ModulatedPayload")
            payload = adopted
            sourceMeta = ctx.prewarmSourceMetadata
                ?: throw IllegalStateException("Modulated session: prewarmed payload carries no source metadata")
            // 0 is the sacred "unknown" (a raw TrueHD/MLP whose count failed), accepted as the
            // cold arm below accepts it; the session ends only when the source is exhausted.
            targetFrames = ctx.prewarmTargetFrames
        } else {
            val orch = orchestrator()
                ?: throw IllegalStateException("Modulated session requested but no orchestrator")
            val pipeline = orch.claimPreparedPipeline()
                ?: throw IllegalStateException("Modulated session requested but no prepared pipeline")
            val meta = orch.sourceMetadata()
            if (meta == null) {
                try { pipeline.upstream.close() } catch (_: Exception) { }
                throw IllegalStateException("Modulated session requested but the orchestrator has no source metadata")
            }
            sourceMeta = meta
            val sourceFrames = ModulatedPayloadFactory.totalSourceFrames(pipeline.upstream, orch.targetFrames())
            payload = ModulatedPayloadFactory.build(pipeline, target, expectedSourceRateHz = meta.sampleRateHz)
            targetFrames = ModulatedPayloadFactory.packedTargetFrames(payload.spec, sourceFrames, packedRateHz.toLong())
        }
        val wakeLock = try {
            acquireSessionWakeLock(targetFrames, packedRateHz)
        } catch (e: Exception) {
            payload.close()
            throw e
        }

        var pipelineOrNull: com.voxmachinaaudio.player.audio.dsd.BufferedDsdByteSourcePipeline.Pipeline? = null
        var fillReleased = false
        try {
            pipelineOrNull = com.voxmachinaaudio.player.audio.dsd.BufferedDsdByteSourcePipeline.wrap(
                upstream = payload.reader,
                channelCount = payload.reader.channelCount,
                dsdRateHz = payload.reader.dsdRateHz,
                dsdRate = target,
            )
            // The fill budget is the forged per-source one (an HTTP source's first
            // fill blocks on the network open), read from the same live track URI the stall ceiling uses.
            val fillSeconds = com.voxmachinaaudio.player.engine.queue.PrewarmController
                .prewarmReadyLatchSecondsFor(activeTrackUriString())
            fillReleased = pipelineOrNull.startAndAwaitFill(fillSeconds, TimeUnit.SECONDS)
            if (!fillReleased) {
                Log.w(TAG, "DSD Modulated producer latch timed out after ${fillSeconds}s - judging on the partial counters")
            }
        } catch (e: Exception) {
            VoxLog.e(TAG, "DSD Modulated pipeline setup failed", e)
            if (pipelineOrNull != null) {
                pipelineOrNull.stopAndJoin()
            } else {
                payload.close()
            }
            if (wakeLock.isHeld) wakeLock.release()
            throw e
        }
        val dsdPipeline = checkNotNull(pipelineOrNull)

        // The pre-admission witness: the first fill was timed (fillElapsedNanos). A unit whose
        // own load is at least 1.0 - measured over the fill EXCLUDING its first 200 ms of warm-up - with
        // the decoder never empty is slower than real time by itself, so this rate is already
        // unsustainable, before a note of audio starts (a certain cause whether or not
        // the fill overran). Only where no such steady-state figure exists (no warm-up baseline, which
        // is also the latch-timeout case; a thin remainder: less than MIN_STEADY_AUDIO_NANOS of
        // audio after the warm-up; or a process counter that went backwards) must the fill ALSO have overrun the audio it produced - or
        // timed out - for the whole-fill load to count. The build is abandoned (private cleanup) and the
        // launch reports it typed: the catch in runLaunch steps the Engine down by restarting the track
        // at the lower effective rate, or halts typed (E17) at the floor. The counters are the
        // producer's own snapshot taken at the latch release (one instant, the same one the elapsed time
        // measured); a latch TIMEOUT has no such snapshot and is judged on the live, partial counters -
        // an overrun by definition, never Healthy by default.
        val fillSnapshot = dsdPipeline.fillSnapshot
        val liveCounters = payload.reader.diagnostics()
        val fillProcessNanos = fillSnapshot?.processNanos ?: liveCounters.processNanos
        val fillBytesProduced = fillSnapshot?.bytesProduced ?: liveCounters.bytesProduced
        val fillZeroReads = fillSnapshot?.decoderZeroReads ?: liveCounters.decoderZeroReads
        val fillProducedAudioNanos = com.voxmachinaaudio.player.audio.dsd.ModulatedTimeline
            .nanosForBytes(fillBytesProduced, payload.reader.dsdRateHz)
        // The unit's warm-up baseline (the producer's counters at the first 200 ms of produced audio) lets the
        // verdict measure the load over the fill EXCLUDING the warm-up. Used only alongside the fill snapshot
        // (the same producer, the same instants); a latch timeout has no snapshot and so no baseline.
        val warmupBaseline = if (fillSnapshot != null) {
            dsdPipeline.warmupSnapshot?.let {
                com.voxmachinaaudio.player.engine.regime.ModulatorWarmupBaseline(
                    processNanos = it.processNanos,
                    producedAudioNanos = com.voxmachinaaudio.player.audio.dsd.ModulatedTimeline
                        .nanosForBytes(it.bytesProduced, payload.reader.dsdRateHz),
                )
            }
        } else {
            null
        }
        val admission = com.voxmachinaaudio.player.engine.regime.evaluatePreAdmission(
            fillElapsedNanos = dsdPipeline.fillElapsedNanos,
            timedOut = !fillReleased,
            fillAudioNanos = dsdPipeline.fillAudioNanos,
            processNanos = fillProcessNanos,
            producedAudioNanos = fillProducedAudioNanos,
            decoderZeroReads = fillZeroReads,
            warmup = warmupBaseline,
        )
        // Published from the SAME inputs the verdict read: the load shown is the load the verdict used, with its window.
        diagnosticsPublisher.updateModulatorAdmission(
            com.voxmachinaaudio.player.engine.regime.preAdmissionDiagnostics(
                verdict = admission,
                fillElapsedNanos = dsdPipeline.fillElapsedNanos,
                timedOut = !fillReleased,
                processNanos = fillProcessNanos,
                producedAudioNanos = fillProducedAudioNanos,
                warmup = warmupBaseline,
            ),
        )
        if (admission is com.voxmachinaaudio.player.engine.regime.ModulatorCostVerdict.CostStarvation) {
            dsdPipeline.stopAndJoin()
            if (wakeLock.isHeld) wakeLock.release()
            throw ModulatorUnsustainableAtAdmission(target, sourceMeta.sampleRateHz, admission.modulatorLoad)
        }
        if (admission is com.voxmachinaaudio.player.engine.regime.ModulatorCostVerdict.UncertainStarvation) {
            Log.w(TAG, "Modulated first fill overran (cause not certain: ${admission.cause}); admitting - the " +
                "mid-track verdict takes over")
        }

        val swappableDsd = com.voxmachinaaudio.player.audio.dsd.SwappableDsdByteSource(dsdPipeline.source)

        // The arm's private cleanup, captured once (see buildDop).
        val abort = { dsdPipeline.stopAndJoin(); if (wakeLock.isHeld) wakeLock.release() }

        try {
            val assemblyResult = SessionFactory.createModulatedDsdSession(
                device = ctx.device,
                connection = ctx.connection,
                profile = ctx.profile,
                spec = ctx.spec,
                reader = swappableDsd,
                modulated = payload.spec,
                sourceMeta = sourceMeta,
                targetFrames = targetFrames,
                wakeLock = wakeLock,
                quirkProfile = currentScannerResult()?.quirkProfile
                    ?: com.voxmachinaaudio.player.audio.device.DeviceQuirkRegistry.DEFAULT,
                clockRangeQuerySucceeded = currentScannerResult()?.clockRangeQuerySucceeded ?: false,
                scanBaselineRateHz = ctx.spec.sampleRateHz,  // self-referential, as DSD Native (guard disabled)
                postSetCurDelayOverrideMs = postSetCurDelayOverrideMs(),
                reservoirCapacityOverrideBytes = reservoirSizeMb()?.let { it * 1024 * 1024 },
                postSetInterfaceDelayOverrideMs = postSetInterfaceDelayOverrideMs(),
                setInterfaceRetryCountOverride = setInterfaceRetryCountOverride(),
                forceIfaceResetOverride = forceIfaceResetOverride(),
                runOnAc = usbConnectionManager,
            )

            Log.i(TAG, "DSD Modulated session built: ${sourceMeta.codec} ${sourceMeta.sampleRateHz}Hz -> " +
                "${target.displayName} packed=${ctx.spec.sampleRateHz}Hz ($targetFrames frames, fill=${dsdPipeline.fillElapsedNanos}ns)")
            return SessionBuild(
                assemblyResult = assemblyResult,
                domain = SessionDomain(swappableDsd = swappableDsd, dsdPipeline = dsdPipeline),
                processors = SessionProcessors(),
                sourceMeta = sourceMeta,
                outputTargetFrames = targetFrames,
                eqDiag = null,
                eqStatus = EqStatus.ABSENT,
                songId = launchSongId(),
                decimatorPipeline = null,
                adoptedPayload = adopted,
                seekBinder = { modulatedSession ->
                    modulatedSession.onSeekRequested = { sessionContinuousFrame ->
                        val trackRelative = (sessionContinuousFrame - trackOffsetFrames()).coerceAtLeast(0)
                        val actualFrame = modulatedSession.assemblerSeekFn?.invoke(trackRelative) ?: trackRelative
                        trackOffsetFrames() + actualFrame
                    }
                },
                abort = abort,
                privateCloseables = emptyList(),
                manualResamplerConfig = null,
                usesOrchestratorPipeline = false,
            )
        } catch (e: Exception) {
            VoxLog.e(TAG, "DSD Modulated session creation failed", e)
            abort()
            throw e
        }
    }

    /**
     * Integer-bypass builder. Returns [IntegerOutcome.NotPossible] when the policy,
     * the source, or the assembly does not admit integer bypass (the caller then
     * builds float), [IntegerOutcome.Superseded] when the HTTP helper's post-open
     * check (P4) tripped (the caller reports CANCELLED and builds nothing), else the
     * build. No shared write: the installer decides.
     */
    private fun buildInteger(ctx: SessionCreationContext): IntegerOutcome {
        if (ctx.assemblyPolicy != FidelityPolicy.BIT_PERFECT) return IntegerOutcome.NotPossible

        val sourceMeta = ctx.prewarmSourceMetadata ?: orchestrator()?.sourceMetadata()
        val prewarmedIntegerPipeline = (ctx.prewarmPayload as? SessionPayload.IntegerPayload)?.pipeline

        // Defense-in-depth: spec validation MUST run even when a prewarmed pipeline is present.
        // Short-circuiting on pipeline != null allows a mismatched prewarm (e.g. 44.1k/16-bit
        // built during REGIME_BREAK) to be handed to a session expecting a different spec.
        // If the pipeline's format doesn't match ctx.spec, reject it here and fall through to
        // the cold-build path so the correct session type is constructed.
        val prewarmFormatMatchesSpec = prewarmedIntegerPipeline?.let { pipeline ->
            // Mono-dupe-permissive prewarm adoption.
            // A prewarmed pipeline built for mono source (channelCount=1) is a valid match
            // for a stereo spec (channelCount=2) because tryBuildIntegerSessionFromPrewarm
            // will wrap it in MonoToStereoByteSource post-adoption, emitting channelCount=2.
            // The raw pipeline format stays at channelCount=1 — that is what the prewarm
            // side produced and what the swap layer will swap in. The shape clauses, channel rule included, are the
            // shared integer-bypass core's ([integerBypassShapeMatches]): the classifier, the source-metadata path
            // below and the prewarm side all ask it.
            val matches = integerBypassShapeMatches(
                sampleRateHz = pipeline.format.sampleRateHz,
                bitDepth = pipeline.format.sourceBitDepth,
                channelCount = pipeline.format.channelCount,
                spec = ctx.spec,
            )
            if (!matches) {
                Log.w(TAG, "Integer prewarm pipeline spec mismatch — rejecting prewarm and falling through to cold build. " +
                    "pipeline=${pipeline.format.sampleRateHz}Hz/${pipeline.format.sourceBitDepth}bit/${pipeline.format.channelCount}ch " +
                    "session.spec=${ctx.spec.sampleRateHz}Hz/${ctx.spec.bitResolution}bit/${ctx.spec.channelCount}ch " +
                    "(REGIME_BREAK transition recovery)")
            }
            matches
        } ?: false

        // Mono-dupe-permissive eligibility relaxation.
        // A mono source (channelCount=1) is eligible for integer bypass on a stereo DAC
        // (channelCount=2) because tryBuildIntegerSession wraps it in MonoToStereoByteSource.
        // This is doctrinally correct: byte duplication is Faithful Container Class 0 —
        // sample-value preservation, format-class preservation (PCM→PCM). The rule is the shared core
        // [integerBypassEligible], asked here under the build's assemblyPolicy.
        val eligible = prewarmFormatMatchesSpec ||
            integerBypassEligible(ctx.assemblyPolicy, sourceMeta, ctx.spec)
        if (!eligible) return IntegerOutcome.NotPossible

        val sourceSampleRateHz = orchestrator()?.sourceMetadata()?.sampleRateHz
            ?: (prewarmedIntegerPipeline?.format?.sampleRateHz ?: ctx.spec.sampleRateHz)
        val sourceTargetFrames = if (ctx.prewarmTargetFrames > 0) ctx.prewarmTargetFrames
            else orchestrator()?.targetFrames() ?: 0L
        val outputTargetFrames = if (sourceSampleRateHz != ctx.spec.sampleRateHz && sourceSampleRateHz > 0) {
            sourceTargetFrames * ctx.spec.sampleRateHz.toLong() / sourceSampleRateHz.toLong()
        } else {
            sourceTargetFrames
        }
        val wakeLock = acquireSessionWakeLock(outputTargetFrames, ctx.spec.sampleRateHz)

        // Only dispatch via prewarm path when the prewarm pipeline's format matches ctx.spec.
        // If prewarmedIntegerPipeline != null but prewarmFormatMatchesSpec == false (eligibility
        // fell through via sourceMeta branch), the prewarm was rejected upstream — building from
        // it would hand a mismatched pipeline to the session. Fall through to cold-build; the
        // installer's section 2 releases the rejected prewarm (adoptedPayload stays null).
        val integerResult = if (prewarmedIntegerPipeline != null && prewarmFormatMatchesSpec) {
            Log.i(TAG, "Using prewarmed integer bypass pipeline")
            tryBuildIntegerSessionFromPrewarm(
                ctx.device, ctx.connection, ctx.profile, ctx.spec,
                prewarmedIntegerPipeline, sourceSampleRateHz, outputTargetFrames, wakeLock,
                digitalVolumeEnabled = ctx.digitalVolumeEnabled,
                channelBalanceLeftDb = ctx.channelBalanceLeftDb,
                channelBalanceRightDb = ctx.channelBalanceRightDb,
                assemblyPolicy = ctx.assemblyPolicy,
            )
        } else {
            tryBuildIntegerSession(
                ctx.device, ctx.connection, ctx.profile, ctx.spec,
                sourceSampleRateHz, outputTargetFrames, wakeLock,
                digitalVolumeEnabled = ctx.digitalVolumeEnabled,
                channelBalanceLeftDb = ctx.channelBalanceLeftDb,
                channelBalanceRightDb = ctx.channelBalanceRightDb,
                assemblyPolicy = ctx.assemblyPolicy,
                openGuard = ctx.openGuard,
            )
        }
        val assembled = when (integerResult) {
            IntegerAssembly.Superseded -> {
                if (wakeLock.isHeld) wakeLock.release()
                return IntegerOutcome.Superseded
            }
            IntegerAssembly.NotPossible -> {
                if (wakeLock.isHeld) wakeLock.release()
                return IntegerOutcome.NotPossible
            }
            is IntegerAssembly.Assembled -> integerResult
        }

        // When the prewarm spec was rejected (prewarmFormatMatchesSpec == false), the cold-build
        // path was used. Leave adoptedPayload null so the installer's section 2 releases the
        // mismatched prewarm pipeline — without this, the rejected prewarm would be treated as
        // adopted and leak its native decoder handle + producer thread.
        val adoptedPayload = if (prewarmFormatMatchesSpec) {
            ctx.prewarmPayload as? SessionPayload.IntegerPayload
        } else {
            null
        }

        val bytePipeline = assembled.bytePipeline
        Log.i(TAG, "Integer bypass session built: ${sourceMeta?.codec ?: "prewarmed"} " +
            "${sourceMeta?.bitDepth ?: ctx.spec.bitResolution}bit/${sourceMeta?.sampleRateHz ?: ctx.spec.sampleRateHz}Hz")
        return IntegerOutcome.Built(
            SessionBuild(
                assemblyResult = assembled.assemblyResult,
                domain = SessionDomain(
                    swappableByte = assembled.swappableByte,
                    byteSessionPipeline = bytePipeline,
                    integerBypass = true,
                ),
                processors = SessionProcessors(),
                sourceMeta = assembled.sourceMeta,
                outputTargetFrames = outputTargetFrames,
                eqDiag = null,
                eqStatus = EqStatus.ABSENT,
                songId = launchSongId(),
                decimatorPipeline = null,
                adoptedPayload = adoptedPayload,
                seekBinder = { paced -> bindIntegerSeek(paced, bytePipeline) },
                abort = { if (wakeLock.isHeld) wakeLock.release() },
                privateCloseables = assembled.privateCloseables,
                manualResamplerConfig = null,
                usesOrchestratorPipeline = false,
            ),
        )
    }

    /**
     * Integer-domain seek binding. Called from the installer's seek-bind site and from
     * [rebindIntegerSeek] after a same-regime immediate cut (T14) or drain-swap commit
     * installs a new pipeline. Closing over the pipeline parameter (not an enclosing local)
     * keeps the rebind pattern the single source of truth for seek-callback shape.
     */
    private fun bindIntegerSeek(
        session: PacedStreamingSession,
        pipeline: BufferedByteSourcePipeline.Pipeline,
    ) {
        session.onSeekRequested = { sessionContinuousFrame ->
            val trackRelative = (sessionContinuousFrame - trackOffsetFrames()).coerceAtLeast(0)
            pipeline.requestSeek(trackRelative)
            sessionContinuousFrame
        }
    }

    /**
     * Rebind [PacedStreamingSession.onSeekRequested]
     * for the integer domain after a same-regime immediate cut (T14) or a drain-swap commit.
     * The original binding captures the session-creation-time pipeline by closure; after either
     * path installs a new pipeline, the stale capture routes seek commands to the old (stopped)
     * producer. For T14, the bridge calls this from `QueueEventBridge.enqueueImmediateCutUnderGuard`
     * immediately after `enqueueImmediateCut(...)` returns. For drain-swap, the bridge calls this
     * from inside the `onSwapCommitted` lambda on the pacing thread (§PS3, post-lock).
     */
    fun rebindIntegerSeek(
        session: PacedStreamingSession,
        newPipeline: BufferedByteSourcePipeline.Pipeline,
    ) {
        bindIntegerSeek(session, newPipeline)
    }

    /**
     * Float builder (the general PCM path, DSD→PCM sovereign decimation included).
     * Returns null when it published its own ERROR terminal or when a guarded open
     * was superseded (the dispatch site then reports CANCELLED). No shared
     * write: the installer decides.
     */
    private fun buildFloat(claimedContext: SessionCreationContext): SessionBuild? {
        // At this arm's door: an Integer payload the integer arm rejected (Bit Perfect, spec mismatch) falls
        // through to here, and the float arm adopts neither it nor a modulated one. Released, orchestrator built cold,
        // carriers dropped, so everything below (the prepared source, the target frames, the source metadata) is the
        // orchestrator's own. A no-op for an adopted Float / DsdPcm payload and for no prewarm at all.
        val ctx = withoutForeignPrewarm(claimedContext, PrewarmArm.FLOAT)
        var decimatorPipeline: com.voxmachinaaudio.player.audio.dsd.BufferedDsdPcmPipeline.Pipeline? = null
        // wakeLock is declared nullable beside decimatorPipeline — the same
        // nullable-var-then-assign idiom — because the abort closure below must be
        // definable before the acquisition site. The acquisition site assigns into it.
        var wakeLock: PowerManager.WakeLock? = null
        // The arm's private cleanup, captured once: called by this arm's factory catch
        // and by the installer's drops (`abort`). A no-op on the
        // wake lock until it is held.
        val abort: () -> Unit = { decimatorPipeline?.requestStop(); wakeLock?.let { if (it.isHeld) it.release() } }

        val source: PcmFloatSource
        val targetFrames: Long

        // A DsdJoinPayload is deliberately not read here (see adoptedPayload below): no pipeline to adopt.
        val prewarmDsdPcm = (ctx.prewarmPayload as? SessionPayload.DsdPcmFloatPayload)
        val prewarmPipeline = (ctx.prewarmPayload as? SessionPayload.FloatPayload)?.pipeline
        if (prewarmDsdPcm != null) {
            decimatorPipeline = prewarmDsdPcm.pipeline
            source = prewarmDsdPcm.pipeline.source
            targetFrames = prewarmDsdPcm.targetFrames
        } else if (prewarmPipeline != null) {
            source = prewarmPipeline.source
            targetFrames = if (ctx.prewarmTargetFrames > 0) ctx.prewarmTargetFrames
                else orchestrator()?.targetFrames() ?: 0L
        } else {
            val orch = orchestrator()
            val prepared = orch?.preparedSource()
            if (prepared != null) {
                source = prepared
                targetFrames = orch!!.targetFrames()
            } else {
                // DSD→PCM fallback: orchestrator rejects DSD files.
                pendingDsdByteSource()?.let {
                    it.close()
                    consumePendingDsdByteSource()
                    Log.i(TAG, "Released orphaned staged DSD source (PCM fallback)")
                }
                val dsdInfo = activeDsdStreamInfo()
                val dsdUri = activeTrackUriString()
                if (dsdInfo == null || dsdUri == null || dsdInfo.dsdRate == null) {
                    // Quiet-supersede: sibling-arm
                    // parity with the DSD cold-start arms below — a superseded lane's
                    // missing prepared source is the supersede's own wake, not a
                    // user-worthy fault. The dispatch site reports CANCELLED.
                    if (ctx.openGuard.isCancelled) {
                        Log.i(TAG, "Session build: no prepared source after supersede — quiet abort")
                        return null
                    }
                    publishTerminal(ctx.launch, SessionOutcome.ERROR, "No prepared source")
                    return null
                }
                // (The MODULATED_DSD creed never reaches this guard: its classifier refuses a
                // non-native DSD file typed, upstream, so it is not named in the condition.)
                if (ctx.assemblyPolicy == FidelityPolicy.BIT_PERFECT
                    && !ctx.digitalVolumeEnabled) {
                    Log.w(TAG, "Cold-start DSD→PCM fallback rejected by local policy guard: " +
                        "BIT_PERFECT + DVC off means upstream classifier should have rejected " +
                        "this track with NO_NATIVE_DSD. Enforcing locally.")
                    publishTerminal(
                        ctx.launch,
                        SessionOutcome.ERROR,
                        if (currentDsdProfile?.advertisesOnlyUnsendableNativeDsd == true) {
                            "BIT_PERFECT: the Engine cannot send the native DSD this DAC advertises, and it has no DoP path for ${dsdInfo.dsdRate!!.displayName}"
                        } else {
                            "BIT_PERFECT: this DAC has no native DSD or DoP path for ${dsdInfo.dsdRate!!.displayName}"
                        },
                    )
                    return null
                }
                // URI-scheme dispatch for the Sovereign Decimator byte source. ContentResolver.openInputStream
                // returns null for http:// URIs, which would make the Sovereign Decimator unreachable on the
                // network DSD cold-start PCM-fallback path.
                //
                // Dispatch by scheme:
                //   - http(s)://  → NetworkInputStream + HttpDsdByteSource.
                //   - file://content:// → chooseDsdByteSource, the single source of dispatch
                //     truth for compressionType {DSD, WVDSD, DST}. Direct openDsdByteSource
                //     would bypass the compressed-DSD dispatch.
                //
                // Failure surfaces typed ProbeFailureReason.userVisibleCopy() — the
                // user sees a truthful error category, not a hardcoded internal message.
                // Every arm of the `when` below dispatches userVisibleCopy() uniformly for its user-facing
                // publishTerminal() call: an auth rejection reaches the listener as an auth fact, universally and
                // with no call-chain qualifier, and that governs the whole door, not only its AuthRejected arm.
                // displayMessage() is the diagnostic accessor and stays on the Log.w/i lines only.
                val isHttpDsdUri = dsdUri.startsWith("http://", ignoreCase = true) ||
                    dsdUri.startsWith("https://", ignoreCase = true)
                val decimatorByteSource: com.voxmachinaaudio.player.audio.dsd.DsdByteReader
                if (isHttpDsdUri) {
                    // This HTTP arm constructs HttpDsdByteSource DIRECTLY,
                    // which reads the payload as RAW interleaved DSD bytes.
                    // Compressed-DSD variants (DST — classifiable over HTTP — and WVDSD) require the native
                    // decoders chooseDsdByteSource routes to on the local arm
                    // below, which take a detached FD a forward HTTP stream cannot
                    // supply. HttpDsdByteSource's compare-and-refuse self-witness
                    // checks channelCount/sampleRateHz/dataSize only, so genuine
                    // DST would pass it and DsdToPcmSource would decimate
                    // DST-compressed frames as raw DSD — silent corruption. Refuse
                    // typed, zero HTTP I/O, before any open — the identical guard
                    // QueueEventBridge.buildDsdStreamPayload's HTTP arm carries.
                    if (dsdInfo.compressionType.trimEnd() != "DSD") {
                        val reason = com.voxmachinaaudio.player.engine.workflow.ProbeFailureReason.UnsupportedContainerVariant(
                            "Compressed DSD (${dsdInfo.compressionType.trimEnd()}) over a network stream is not supported — " +
                                "the native decoder requires a local file. A local copy of the file would play.",
                        )
                        Log.w(TAG, "DSD cold-start: compressed-DSD variant '${dsdInfo.compressionType.trimEnd()}' has no HTTP decode path — refused typed")
                        // The teaching copy travels whole; the
                        // coordinator's humanizeRawError renders its leading
                        // sentence as the collapsed bubble line, full copy in detail.
                        publishTerminal(ctx.launch, SessionOutcome.ERROR, reason.userVisibleCopy())
                        return null
                    }
                    // Open via NetworkInputStream + HttpDsdByteSource.
                    // No OneFilePlaybackRequest/orchestrator is in
                    // scope on this DSD→PCM fallback arm (the orchestrator rejected
                    // the DSD file up front) — activeTrackServerId mirrors dsdUri's
                    // own activeTrackUriString() sourcing.
                    // activeTrackMimeType/
                    // activeTrackServerDeclaredTranscode mirror the same
                    // OneFilePlaybackRequest fields at the same write sites, so
                    // FidelityWitness Leg 1 (declared-transcode) and Leg 2
                    // (header-MIME) are armed at this door exactly as they are at
                    // the QueueEventBridge prewarm sibling (buildDsdStreamPayload).
                    val networkOpenOutcome = com.voxmachinaaudio.player.network.stream.NetworkInputStream.open(
                        url = dsdUri,
                        client = com.voxmachinaaudio.player.network.VoxNetworkModule.streamingClient,
                        publisher = null,
                        openGuard = ctx.openGuard,
                        serverId = activeTrackServerId(),
                        advertisedMimeType = activeTrackMimeType(),
                        serverDeclaredTranscode = activeTrackServerDeclaredTranscode(),
                    )
                    // See witnessSubsonicDownloadCapability's
                    // own KDoc. No-op for non-Subsonic-lane / non-downloads-disabled
                    // outcomes. Placed before the quiet-supersede check below: the
                    // server's own typed refusal is true evidence regardless of
                    // whether the user later superseded this session.
                    com.voxmachinaaudio.player.network.subsonic.witnessSubsonicDownloadCapability(
                        appContext, activeTrackServerId(), dsdUri, networkOpenOutcome,
                    )
                    // Quiet-supersede: a latched guard means
                    // THIS launch was superseded by the user's own skip — the open's
                    // failure (or raced success) is the supersede itself, not a network
                    // fault. Never publish ERROR for it: that would mint a persistent
                    // error-inbox entry for a track the user chose to leave (the
                    // tripwire absorbs only thrown CancellationException; guard
                    // cancellation signals via typed return, so it is absorbed HERE).
                    // The dispatch site reports CANCELLED through the launch's gate.
                    if (ctx.openGuard.isCancelled) {
                        (networkOpenOutcome as? com.voxmachinaaudio.player.network.stream.StreamOpenOutcome.Success)
                            ?.stream?.close()
                        Log.i(TAG, "DSD cold-start: open superseded by a newer session request — quiet abort")
                        return null
                    }
                    val networkStream = when (networkOpenOutcome) {
                        is com.voxmachinaaudio.player.network.stream.StreamOpenOutcome.Success -> networkOpenOutcome.stream
                        is com.voxmachinaaudio.player.network.stream.StreamOpenOutcome.AuthRequired -> {
                            // A first-contact 401 with no credential resolved is the same auth
                            // FACT the AuthRejected arm below already dispatches with
                            // userVisibleCopy() — the listener must see "re-enter credentials",
                            // never a raw diagnostic string that no PlaybackCoordinator prefix
                            // rule recognizes and that falls through to the generic halt.
                            val reason = com.voxmachinaaudio.player.engine.workflow.ProbeFailureReason.NetworkAuthRequired(networkOpenOutcome.realm)
                            Log.w(TAG, "DSD cold-start: auth required (realm=${networkOpenOutcome.realm})")
                            publishTerminal(ctx.launch, SessionOutcome.ERROR, reason.userVisibleCopy())
                            return null
                        }
                        is com.voxmachinaaudio.player.network.stream.StreamOpenOutcome.Failed -> {
                            // Uniform with every
                            // other arm on this door — userVisibleCopy() renders every
                            // NetworkOpenFailed case correctly (including httpCode == 401, an
                            // auth fact, reachable here despite StreamOpenOutcome.Failed's
                            // own KDoc invariant should that invariant ever loosen).
                            val reason = com.voxmachinaaudio.player.engine.workflow.ProbeFailureReason.NetworkOpenFailed(networkOpenOutcome.httpCode, networkOpenOutcome.reason)
                            Log.w(TAG, "DSD cold-start: HTTP ${networkOpenOutcome.httpCode} — ${networkOpenOutcome.reason}")
                            publishTerminal(ctx.launch, SessionOutcome.ERROR, reason.userVisibleCopy())
                            return null
                        }
                        is com.voxmachinaaudio.player.network.stream.StreamOpenOutcome.NetworkError -> {
                            // Uniform with every
                            // other arm on this door — see the note above the
                            // `when` for the rationale (userVisibleCopy renders
                            // "Network error — connection lost or server unreachable.").
                            val reason = com.voxmachinaaudio.player.engine.workflow.ProbeFailureReason.NetworkError(networkOpenOutcome.cause)
                            Log.w(TAG, "DSD cold-start: network error — ${networkOpenOutcome.cause.message}")
                            publishTerminal(ctx.launch, SessionOutcome.ERROR, reason.userVisibleCopy())
                            return null
                        }
                        is com.voxmachinaaudio.player.network.stream.StreamOpenOutcome.AuthRejected -> {
                            // Auth-rejection arm. Dispatches .userVisibleCopy() (the auth-fact teaching copy), matching the
                            // TranscodingRefused door below — never .displayMessage() for a copy destined for the user's eye:
                            // displayMessage() ("Authentication rejected: ...") is never recognized by
                            // PlaybackCoordinator.humanizeRawError, so the listener would see the bare "Playback error [E07]" fallback.
                            val reason = com.voxmachinaaudio.player.engine.workflow.probeFailureReasonForAuthRejected(networkOpenOutcome)
                            Log.w(TAG, "DSD cold-start: authentication rejected (HTTP ${networkOpenOutcome.httpCode})")
                            publishTerminal(ctx.launch, SessionOutcome.ERROR, reason.userVisibleCopy())
                            return null
                        }
                        is com.voxmachinaaudio.player.network.stream.StreamOpenOutcome.TranscodingRefused -> {
                            // A REAL, reachable refusal path. This arm
                            // threads advertisedMimeType/serverDeclaredTranscode from
                            // the active-track mirror (activeTrackMimeType()/
                            // activeTrackServerDeclaredTranscode() above), in parity
                            // with the QueueEventBridge prewarm sibling
                            // (buildDsdStreamPayload), so FidelityWitness
                            // Leg 1 (declared-transcode) and Leg 2 (header-MIME) both
                            // refuse a witnessed server transform at this door — under
                            // every policy, ordinary SOURCE_MATCHING/WIDE DSD-fallback
                            // on a non-native-DSD DAC included.
                            val reason = com.voxmachinaaudio.player.engine.workflow.ProbeFailureReason.TranscodingRejected(
                                advertised = networkOpenOutcome.advertised,
                                observed = networkOpenOutcome.observed,
                            )
                            Log.w(TAG, "DSD cold-start: transcoding refused (advertised=${networkOpenOutcome.advertised}, observed=${networkOpenOutcome.observed})")
                            // Dispatch the
                            // ratified teaching copy, not displayMessage — the
                            // coordinator's humanizeRawError recognizes its leading
                            // sentence for the collapsed bubble line and preserves
                            // the full copy in detail (tap-to-expand). displayMessage
                            // stays on the Log line above (diagnostic surface).
                            publishTerminal(ctx.launch, SessionOutcome.ERROR, reason.userVisibleCopy())
                            return null
                        }
                    }
                    // Register the render stream's blocking forward
                    // self-witness read with the SAME openGuard that covered its
                    // open() — a supersede/cancel arriving during this window
                    // closes the stream promptly (< 1s) instead of parking until the
                    // readTimeout floor. See NetworkOpenGuard KDoc "Post-open
                    // closeable extension." (This is also why the existing
                    // `httpSource == null` + `ctx.openGuard.isCancelled` quiet-abort
                    // below has a live path to reach.)
                    ctx.openGuard.registerCloseable(networkStream)
                    val httpSource = try {
                        com.voxmachinaaudio.player.audio.dsd.HttpDsdByteSource.openAndPosition(
                            networkStream = networkStream,
                            streamInfo = dsdInfo,
                        )
                    } catch (e: com.voxmachinaaudio.player.audio.dsd.DsdSelfWitnessRefusedException) {
                        // Read-from-zero
                        // self-witness refused this DSD render connection — its own
                        // delivered bytes did not conform to the DSD container the
                        // track advertised. Sibling refusal shape to the
                        // TranscodingRefused branch above (declared/header legs);
                        // this is the decode-truth leg for the one door
                        // (SessionCreationDispatcher's DSD cold-start arm) that
                        // structurally cannot live at the funnel.
                        val reason = com.voxmachinaaudio.player.engine.workflow.ProbeFailureReason.TranscodingRejected(
                            advertised = e.advertised,
                            observed = e.observed,
                        )
                        Log.w(TAG, "DSD cold-start: self-witness refused (advertised=${e.advertised}, observed=${e.observed})")
                        // Teaching copy on
                        // the wire — see the TranscodingRefused door above.
                        publishTerminal(ctx.launch, SessionOutcome.ERROR, reason.userVisibleCopy())
                        return null
                    } finally {
                        ctx.openGuard.unregisterCloseable(networkStream)
                    }
                    if (httpSource == null) {
                        // Quiet-supersede: positioning fails when
                        // teardown/skip closes the stream under it — not a fault worth an
                        // inbox entry. The dispatch site reports CANCELLED.
                        if (ctx.openGuard.isCancelled) {
                            Log.i(TAG, "DSD cold-start: positioning aborted by supersede — quiet abort")
                            return null
                        }
                        val reason = com.voxmachinaaudio.player.engine.workflow.ProbeFailureReason.NetworkError(
                            java.io.IOException("DSD HTTP stream positioning failed (self-witness transport error)"),
                        )
                        Log.w(TAG, "DSD cold-start: failed to position HTTP stream (self-witness transport error)")
                        // Uniform with every
                        // other arm on this door — see the note above the
                        // outer `when` for the rationale.
                        publishTerminal(ctx.launch, SessionOutcome.ERROR, reason.userVisibleCopy())
                        return null
                    }
                    decimatorByteSource = httpSource
                } else {
                    // Local path — chooseDsdByteSource is the single source of dispatch truth.
                    // Routes WVDSD/DST through native
                    // bridges; raw DSD/DFF through openDsdByteSource.
                    decimatorByteSource = com.voxmachinaaudio.player.audio.dsd.DsdStreamUtils.chooseDsdByteSource(
                        streamInfo = dsdInfo,
                        streamFactory = { appContext.contentResolver.openInputStream(android.net.Uri.parse(dsdUri)) },
                        context = appContext,
                        uri = android.net.Uri.parse(dsdUri),
                    ) ?: run {
                        publishTerminal(ctx.launch, SessionOutcome.ERROR, "Cannot open DSD stream for PCM fallback")
                        return null
                    }
                }
                val intermediateRateHz = RegimeClassifier
                    .selectDsdIntermediateRateHz(dsdInfo.dsdRate!!)
                Log.i(TAG, "DSD cold-start fallback: ${dsdInfo.dsdRate!!.displayName} → " +
                    "${intermediateRateHz}Hz intermediate")
                // The byte chain beneath the ONE decimator:
                //   byte source -> clamp at the declared sample count (the DSF block pad never reaches the decimator)
                //   -> canonicalise (MSB-first bytes, DSDIFF channel order applied to the planes; the permutation
                //   lives here, in the byte domain, so a join continues across a
                //   bit-order or channel-order change) -> the crossing swappable (a same-format join switches the bytes
                //   beneath the decimator without touching it) -> DsdToPcmSource, built MSB-first and HOLD-permitted
                //   (this is the engine producer; only it may hold). A Refused DSDIFF order throws
                //   DsdiffChannelOrderRefusedException BEFORE the decimator exists: the byte source is closed here, the
                //   exception propagating to humanizeSessionError exactly as the PCM-domain wrapper's did.
                val canonicalByteSource = try {
                    com.voxmachinaaudio.player.audio.transform.canonicalDsdReader(
                        com.voxmachinaaudio.player.audio.dsd.clampedAtDeclaredSamples(
                            decimatorByteSource, dsdInfo.sampleCountPerChannel,
                        ),
                        dsdInfo.bitOrder,
                        dsdInfo.declaredChannelOrder,
                    )
                } catch (e: com.voxmachinaaudio.player.audio.transform.DsdiffChannelOrderRefusedException) {
                    decimatorByteSource.close()
                    throw e
                }
                val crossingByteSource = com.voxmachinaaudio.player.audio.dsd.SwappableDsdByteSource(canonicalByteSource)
                val decimatorSource = com.voxmachinaaudio.player.audio.dsd.DsdToPcmSource(
                    crossingByteSource,
                    targetOutputRateHz = intermediateRateHz,
                    holdPermitted = true,
                )
                val decimationRatio = dsdInfo.sampleRateHz / decimatorSource.sampleRateHz
                targetFrames = dsdInfo.sampleCountPerChannel / decimationRatio

                val decimatorFormat = com.voxmachinaaudio.player.audio.source.SourceFormat(
                    sampleRateHz = decimatorSource.sampleRateHz,
                    channelCount = decimatorSource.channelCount,
                    sourceBitDepth = 32,
                )
                decimatorPipeline = com.voxmachinaaudio.player.audio.dsd.BufferedDsdPcmPipeline.wrap(
                    upstream = decimatorSource,
                    format = decimatorFormat,
                    join = com.voxmachinaaudio.player.audio.dsd.DsdJoinHost(
                        key = com.voxmachinaaudio.player.audio.dsd.DsdJoinKey(
                            crossingByteSource.dsdRateHz, crossingByteSource.channelCount,
                        ),
                        source = decimatorSource,
                        crossing = crossingByteSource,
                        // Hold until decided: a queue session's host awaits the verdict (the coordinator declares it); a
                        // session with no queue behind it has no one to decide, so its host is built already declared
                        // no-successor and its hold ends at the track's end in a flush and end of stream.
                        declaredNoSuccessor = !queueMode(),
                    ),
                )
                decimatorPipeline!!.producerThread.start()
                if (!decimatorPipeline!!.readyLatch.await(2, TimeUnit.SECONDS)) {
                    Log.e(TAG, "DSD→PCM decimator producer latch timed out — aborting session")
                    decimatorPipeline!!.stopAndJoin()
                    throw IllegalStateException("DSD→PCM decimator failed to start within 2s")
                }
                source = decimatorPipeline!!.source

                Log.i(TAG, "DSD sovereign decimator: ${dsdInfo.dsdRate!!.displayName} " +
                    "→ ${decimatorSource.sampleRateHz}Hz PCM ($targetFrames frames, buffered)")
            }
        }

        val sourceSampleRateHz = if (source is com.voxmachinaaudio.player.audio.dsd.DsdToPcmSource) {
            source.sampleRateHz
        } else {
            orchestrator()?.sourceMetadata()?.sampleRateHz ?: source.sampleRateHz
        }
        // The DSP processing rate carries the post-resampler (spec) rate.
        // Post-resampler processors (EQ, Crossfeed, AuditoryComp, Convolver) all run at
        // ctx.spec.sampleRateHz — that is the cadence the audio plays at after Iron Furnace.
        // Published to activeDspProcessingRateHz by the installer (section 3).
        val dspProcessingRateHz = ctx.spec.sampleRateHz
        val outputTargetFrames = if (sourceSampleRateHz != ctx.spec.sampleRateHz && sourceSampleRateHz > 0) {
            targetFrames * ctx.spec.sampleRateHz.toLong() / sourceSampleRateHz.toLong()
        } else {
            targetFrames
        }

        // Acquire into a non-nullable local (every downstream read in this function
        // wants a non-null WakeLock) and publish into the nullable var the abort
        // closure reads.
        val heldWakeLock = acquireSessionWakeLock(outputTargetFrames, ctx.spec.sampleRateHz)
        wakeLock = heldWakeLock

        // Domain: float — a SwappablePcmSource wraps the source in queue mode (the
        // drain-swap handle); the installer publishes it and clears the integer/DSD swappables.
        //
        // Under Wide the cold source is conformed to the Wide wire (the classified spec's channelCount) HERE, before the
        // swappable and the resampler (so the resampler runs at the wire shape). One conform covers every cold path above - the
        // adopted PCM / DSD->PCM prewarm, the orchestrator's prepared source, the DSD sovereign decimator - and
        // later swap targets are conformed the same way by the queue bridge, so the swappable only sees one shape.
        // Keyed to the build's `ctx.assemblyPolicy` (the policy the spec was CLASSIFIED under, as the swap path's
        // swapConformPolicy, else the live policy captured with a scan-probe spec, which carries none). A policy flipped to Wide after the
        // capture therefore never conforms a spec classified for another shape: the conform's throw on a channel count
        // with no stereo mixdown is typed-refused before this point under Wide (WIDE_NO_STEREO_MIXDOWN at classify,
        // UNSUPPORTED_CHANNEL_LAYOUT at the probe door), and the flip window is closed by the structural latch (the stale
        // build is rebuilt at the next boundary). The one path that carries no classified Wide wire is the scan-spec
        // fallback ("source metadata unavailable": no per-track classify, so the assembly policy is the live one at the capture) on a DAC whose
        // scan spec has more than 2 channels: the conform applies only when the wire is 1 or 2 (the Wide wire's only
        // shapes); otherwise the source is left unconformed to SessionFactory's own admission, never
        // a generic throw from conformToWidePair's wire check.
        val wideConformApplies = wideStereoConformApplies(ctx.assemblyPolicy) && ctx.spec.channelCount in 1..2
        if (!wideConformApplies && wideStereoConformApplies(ctx.assemblyPolicy)) {
            Log.w(TAG, "Wide conform skipped: scan-spec wire is ${ctx.spec.channelCount}ch (no classified Wide wire); SessionFactory admission decides")
        }
        val preConformedTransforms = if (wideConformApplies) {
            TransformationFactory.wideConformStages(source.channelCount, ctx.spec.channelCount)
        } else emptyList()
        val conformedSource = if (wideConformApplies) {
            TransformationFactory.conformSwapSource(source, ctx.assemblyPolicy, ctx.spec.channelCount)
        } else source
        val swappablePcm: SwappablePcmSource? = if (queueMode()) SwappablePcmSource(conformedSource) else null
        val swappableSource: PcmFloatSource = swappablePcm ?: conformedSource

        // Always-present hot-swappable resampler wrapper.
        // HotSwappableResamplerSource.sampleRateHz always returns outputRateHz, so
        // SourceAdmissionPolicy sees no rate mismatch and inserts no additional resampler.
        // sourceSampleRateHz carries the TRUE native rate for RESAMPLER_IRON_FURNACE chain
        // membership and ResamplerConfiguration diagnostics.
        val filterMode = resamplerFilterModeLive()
        val hotResampler = HotSwappableResamplerSource(
            inner = swappableSource,
            inputRateHz = sourceSampleRateHz,
            outputRateHz = ctx.spec.sampleRateHz,
            filterMode = filterMode,
        )
        hotResampler.onFilterModeApplied = { appliedMode, sourceRateHz ->
            // Use the source rate the resampler delivers via the callback, NOT
            // activeDspProcessingRateHz - that field carries the post-resampler
            // (spec) rate and would silently report
            // Iron Furnace as bypassed when source == spec.
            // The applied mode is the mode that now RUNS: the configuration and the Pipeline Card derive from it.
            updateDiagnosticsResamplerConfig(sourceRateHz, appliedMode)
            onRunningFilterModeChanged(appliedMode)
        }
        // A filter-mode offer accepted at the offer-time ceiling read can still be refused at the drain (the rate
        // changed between offer and drain, or the native build failed). The running resampler and mode are kept; the
        // refusal is a warning in the forge, never silent: typed reason, both rates, the refused mode. (The
        // listener-facing surface for it is the ViewModel's.)
        hotResampler.onFilterModeRefused = { refusedMode, reason ->
            Log.w(
                TAG,
                "Filter-mode change to $refusedMode refused at the drain: ${reason.name} " +
                    "(${hotResampler.inputRateHz} Hz to ${ctx.spec.sampleRateHz} Hz); current mode and resampler kept",
            )
            onResamplerRefusal(
                com.voxmachinaaudio.player.common.ResamplerRefusalRecord(
                    refusedMode.name,
                    if (reason == com.voxmachinaaudio.player.engine.policy.AdmissionReason.RESAMPLER_MEMORY_CEILING)
                        com.voxmachinaaudio.player.common.ResamplerRefusalKind.MEMORY_CEILING
                    else com.voxmachinaaudio.player.common.ResamplerRefusalKind.BUILD_FAILED,
                    hotResampler.inputRateHz, ctx.spec.sampleRateHz,
                ),
            )
        }
        // FIT-FIRST: a pair the preference cannot be built for plays under MATHEMATICAL (never skipped for it); the
        // divergence is published, for a conversion built later in the session (a drain-swap) and for this first one.
        hotResampler.onModeFallback = { preferred, used, sourceRateHz ->
            Log.w(TAG, "Preferred resampler mode $preferred exceeds the memory ceiling for $sourceRateHz Hz to ${ctx.spec.sampleRateHz} Hz; running $used")
            onResamplerRefusal(
                com.voxmachinaaudio.player.common.ResamplerRefusalRecord(
                    preferred.name, com.voxmachinaaudio.player.common.ResamplerRefusalKind.MEMORY_CEILING,
                    sourceRateHz, ctx.spec.sampleRateHz,
                ),
            )
        }
        onRunningFilterModeChanged(hotResampler.filterMode)
        if (hotResampler.filterMode != hotResampler.preferredFilterMode) {
            hotResampler.onModeFallback?.invoke(hotResampler.preferredFilterMode, hotResampler.filterMode, sourceSampleRateHz)
        }
        val sessionSource: PcmFloatSource = hotResampler

        // EQ processor
        val eqConfig = eqConfiguration
        val eqProc = if (eqConfig != null && eqConfig.enabled && !eqConfig.isFlat()
            && !ctx.assemblyPolicy.refusesProcessorChain()
        ) {
            EqProcessor(sampleRateHz = ctx.spec.sampleRateHz)
                .also { it.configure(eqConfig.bands, eqConfig.preampDb, eqConfig.userHeadroomDb, eqConfig.mode) }
        } else null
        // Do NOT write active*Processor here.
        // Manager fields are set under their hot-swap locks in adoptSession via
        // dspChainManager.adoptSessionProcessors() — after setActiveSession so the
        // session reference is coherent for any concurrent hot-swap that runs
        // concurrently with adoption.

        // Convolver processor
        // A room that was wanted and could not be built is stated, never dropped silently (AC-I6): the fact rides to the card.
        val roomBuild = dspChainManager.buildSessionConvolver(
            config = ctx.roomIntent.config,
            ir = ctx.roomIntent.ir,
            sampleRateHz = ctx.spec.sampleRateHz,
            channelCount = ctx.spec.channelCount,
            refusesProcessorChain = ctx.assemblyPolicy.refusesProcessorChain(),
        )
        val convolverProc = roomBuild.processor
        val roomBuildFailure = roomBuild.failure

        // Crossfeed processor
        val crossfeedConfig = crossfeedConfiguration
        val crossfeedProc = if (crossfeedConfig != null
            && crossfeedConfig.enabled
            && !ctx.assemblyPolicy.refusesProcessorChain()
        ) {
            try {
                com.voxmachinaaudio.player.engine.dsp.CrossfeedProcessor(
                    sampleRateHz = ctx.spec.sampleRateHz,
                    preset = crossfeedConfig.preset,
                    custom = crossfeedConfig.custom,
                    channelCount = ctx.spec.channelCount,
                )
            } catch (t: Throwable) {
                VoxLog.e(TAG, "Crossfeed instantiation failed; continuing without crossfeed", t)
                null
            }
        } else null

        val auditoryCompConfig = auditoryCompConfiguration
        val auditoryCompProc = if (auditoryCompConfig != null
            && auditoryCompConfig.enabled
            && !ctx.assemblyPolicy.refusesProcessorChain()
        ) {
            try {
                com.voxmachinaaudio.player.engine.dsp.AuditoryCompProcessor(
                    sampleRateHz = ctx.spec.sampleRateHz,
                    referenceLevelDb = auditoryCompConfig.referenceLevelDb,
                    channelCount = ctx.spec.channelCount,
                )
            } catch (t: Throwable) {
                VoxLog.e(TAG, "AuditoryComp instantiation failed; continuing without auditory comp", t)
                null
            }
        } else null

        // The tempered stage, first in the float chain. Built for every float session whose
        // policy admits the chain, so a later join or reset site can run it; seeded from rest with the cold start's
        // resolution. Per sample, an identity resolution is free (the stage returns before touching a sample); the build
        // itself costs the synthesiser bank's construction, whose gate figures are memoised process-wide by (corner, rate)
        // (`SubOctaveSynthesiser.gateFrames`), so only the first session at a rate pays the gate walk. On failure the
        // session proceeds without the stage, as the sibling stages above do.
        val temperedProc = if (!ctx.assemblyPolicy.refusesProcessorChain()) {
            try {
                com.voxmachinaaudio.player.engine.tempered.TemperedProcessor(ctx.spec.channelCount, ctx.spec.sampleRateHz)
                    .also { it.reset(ctx.temperedAtStart, fromRest = true, trackFrame = 0L) }
            } catch (t: Throwable) {
                VoxLog.e(TAG, "Tempered stage instantiation failed; continuing without the tempered stage", t)
                // The readout follows the stage: the cold start may have published a Tempered resolution.
                runCatching { onTemperedStageUnavailable() }
                null
            }
        } else null

        val assemblyResult: SessionFactory.SessionAssemblyResult
        try {
            assemblyResult = SessionFactory.createSession(
                device = ctx.device,
                connection = ctx.connection,
                profile = ctx.profile,
                spec = ctx.spec,
                source = sessionSource,
                sourceSampleRateHz = sourceSampleRateHz,
                targetFrames = outputTargetFrames,
                wakeLock = heldWakeLock,
                quirkProfile = currentScannerResult()?.quirkProfile
                    ?: com.voxmachinaaudio.player.audio.device.DeviceQuirkRegistry.DEFAULT,
                eqProcessor = eqProc,
                convolverProcessor = convolverProc,
                roomBuildFailure = roomBuildFailure,
                crossfeedProcessor = crossfeedProc,
                auditoryCompProcessor = auditoryCompProc,
                temperedProcessor = temperedProc,
                bitPerfect = ctx.assemblyPolicy == FidelityPolicy.BIT_PERFECT,
                sourceIsDsd = activeDsdStreamInfo() != null,
                clockRangeQuerySucceeded = currentScannerResult()?.clockRangeQuerySucceeded ?: false,
                scanBaselineRateHz = currentSpec?.sampleRateHz ?: ctx.spec.sampleRateHz,
                postSetCurDelayOverrideMs = postSetCurDelayOverrideMs(),
                reservoirCapacityOverrideBytes = reservoirSizeMb()?.let { it * 1024 * 1024 },
                postSetInterfaceDelayOverrideMs = postSetInterfaceDelayOverrideMs(),
                setInterfaceRetryCountOverride = setInterfaceRetryCountOverride(),
                forceIfaceResetOverride = forceIfaceResetOverride(),
                digitalVolumeEnabled = ctx.digitalVolumeEnabled,
                digitalVolumeDb = if (ctx.digitalVolumeEnabled) digitalVolumeDb else 0f,
                fidelityPolicy = ctx.assemblyPolicy,
                dsdTransportOverride = com.voxmachinaaudio.player.audio.device.effectiveDsdTransportOverride(ctx.assemblyPolicy, dsdTransportOverrideLive()),
                channelBalanceLeftDb = if (ctx.digitalVolumeEnabled) channelBalanceLeftDb else 0f,
                channelBalanceRightDb = if (ctx.digitalVolumeEnabled) channelBalanceRightDb else 0f,
                dsdDecimated = decimatorPipeline != null,
                floatPipelineBuffer = decimatorPipeline?.buffer
                    ?: (getActiveSessionPipeline() ?: prewarmPipeline)?.buffer,
                filterMode = resamplerFilterModeLive(),
                replayGainEnabled = replayGainEnabledLive(),
                // Wright's Whetstone: pass mode only.
                // shouldDitherProgramAudio does not gate on
                // source depth; the condition is outputBitDepthBits < 32 (§PK1).
                whetstoneRawTruncation = whetstoneRawTruncationLive(),
                // The SAME resolved-order check the byte-domain canonical adapter (canonicalDsdReader) consumed at the decimator-
                // construction site above, re-read here from the
                // session's live dsdInfo so the Pipeline Card's "Order" caveat never drifts from
                // what the matrix actually applied.
                dsdiffChannelOrderWitnessed = activeDsdStreamInfo()?.declaredChannelOrder is
                    com.voxmachinaaudio.player.audio.transform.DsdiffChannelOrderResolution.Resolved,
                runOnAc = usbConnectionManager,
                preConformedTransforms = preConformedTransforms,
            )
        } catch (e: Exception) {
            abort()
            throw e
        }

        val session = assemblyResult.session

        // Blast-window prevention.
        (session as? PacedStreamingSession)
            ?.let {
                val (left, right) = computeLinearGain()
                it.pendingGainLeft = left
                it.pendingGainRight = right
                it.pendingDuckScale = gainController.duckScaleLinear()
                // A NEW transport is born with nothing in its
                // reservoir, so any boundary still pending has no bytes to wait behind —
                // drop the arm and collapse the displayed state
                // to live (the bridge's own count, the window's other half, was zeroed by
                // resetSessionScopedFields / clearPendingTransitions at the teardown), then
                // capture the split PAIR (factor and ceiling) under the same gate computeLinearGain reads, for
                // the session to push beside pendingGain* right after open. The capture is
                // read under the controller's lock: this runs off the
                // pacing thread, and an unlocked read could interleave a stale value between
                // a concurrent seed's write and its push.
                gainController.boundaryCleared()
                it.pendingNormalization = gainController.effectiveNormalizationPairLocked()
            }

        val capturedDsdPcmPipeline = decimatorPipeline
        val capturedSourceRateHz = sourceSampleRateHz
        val capturedOutputRateHz = ctx.spec.sampleRateHz
        val seekBinder: (PacedStreamingSession) -> Unit = { paced ->
            paced.onSeekRequested = { sessionContinuousFrame ->
                val trackRelative = (sessionContinuousFrame - trackOffsetFrames()).coerceAtLeast(0)
                // Installed-rate-first mapping and
                // installed-first routing: the whole decision lives in SeekRouting.seek;
                // this binder only gathers its inputs.
                SeekRouting.seek(
                    resampler = sessionResampler,
                    activeFloat = getActiveSessionPipeline(),
                    activeDsdPcm = getActiveDsdPcmPipeline(),
                    capturedDsdPcm = capturedDsdPcmPipeline,
                    capturedSourceRateHz = capturedSourceRateHz,
                    outputRateHz = capturedOutputRateHz,
                    trackRelativeOutputFrames = trackRelative,
                )
                activeEqProcessor?.resetState()
                activeCrossfeedProcessor?.resetState()
                activeAuditoryCompProcessor?.resetState()
                activeConvolverProcessor?.resetState()
                // A mid-track reset site - the stage restarts from rest on the
                // re-resolved publication, its added term faded in over 10 ms. No I/O (the publisher's pending slot).
                // The seek's track-relative OUTPUT frame aligns the follower's decimation phase
                // to the scan's grid. The stage runs at the output rate; the scan ran at the source rate. The grids
                // coincide when the two rates share a family (the decimated period dec/fs is equal: 250 µs on the
                // 48 k ladder and 8/16/32 k, 249.4 µs on the 44.1 k ladder), so the phase rule holds for a same-family
                // resampled session; across families (44.1 k ↔ 48 k) no phase aligns them, and the residual is
                // outside Δd's premise (TemperedConstants.SHAPING_SETTLE_RESIDUAL_D_DB).
                paced.resetTemperedStage(temperedAtReset(), fromRest = false, trackFrame = trackRelative)
                // Mid-track seeks do not clear the resampler's native FIR
                // history or Kotlin overflow buffer on their own (the self-heal branch
                // in NativeResamplingPcmSource only fires post-EOS) — without this,
                // stale pre-seek audio survives across the seek. Runs on the pacing
                // thread, sequentially with readInterleaved, so no race with the live
                // hot-swap of the active resampler.
                sessionResampler?.resetResamplerForSeek()
                sessionContinuousFrame
            }
        }

        // EQ diagnostics
        val eqDiag: EqDiagnostics?
        val eqStatus: EqStatus
        if (eqProc != null && eqConfig != null) {
            val activeBands = eqConfig.bands.filter { it.altersSignal() }
            val peakBand = activeBands.filter { !it.type.ignoresGain }.maxByOrNull { it.gainDb }
            eqDiag = EqDiagnostics(
                mode = eqConfig.mode,
                bandCount = eqConfig.bands.size,
                activeBandCount = activeBands.size,
                peakGainDb = eqProc.peakGainDb(),
                peakGainFrequencyHz = peakBand?.frequency ?: 0f,
                autoAttenuationDb = eqProc.autoAttenuationDb(),
                preampDb = eqProc.preampDb(),
                userHeadroomDb = eqProc.userHeadroomDb(),
                effectivePreGainDb = eqProc.effectivePreGainDb(),
            )
            eqStatus = if (activeBands.isNotEmpty()) {
                EqStatus.ACTIVE
            } else {
                EqStatus.GAIN_STAGING_ONLY
            }
        } else {
            eqDiag = null
            eqStatus = when {
                ctx.assemblyPolicy.refusesProcessorChain() ->
                    EqStatus.ABSENT
                eqConfig == null ->
                    EqStatus.ABSENT
                !eqConfig.enabled ->
                    EqStatus.DISABLED
                eqConfig.isFlat() ->
                    EqStatus.FLAT
                else ->
                    EqStatus.ABSENT
            }
        }

        val floatSourceMeta = ctx.prewarmSourceMetadata ?: orchestrator()?.sourceMetadata() ?: buildDsdSourceMeta()

        // Because HotSwappableResamplerSource.sampleRateHz returns outputRateHz,
        // SourceAdmissionPolicy sees no rate mismatch, so assemblyResult.resamplerConfig
        // is null even when the resampler is active. If rates differ, construct the
        // config here; the installer (section 5, after the cascade — the old site's
        // position) pushes it so diagnostics reflect the active Iron Furnace instance.
        val manualResamplerConfig = if (sourceSampleRateHz != ctx.spec.sampleRateHz) {
            // Derived from the built resampler's description (the one builder), under the mode that RUNS.
            ResamplerConfiguration.of(
                com.voxmachinaaudio.player.audio.transform.ResamplePlan(
                    sourceRateHz = sourceSampleRateHz,
                    targetRateHz = ctx.spec.sampleRateHz,
                    filterMode = hotResampler.filterMode,
                ),
                channels = ctx.spec.channelCount,
            )
        } else null

        // Exhaustive, no `else`: every payload family names its disposition. The float arm adopts a Float or a
        // DsdPcm (legacy decimator) payload and nothing else. A DsdJoin payload carries no pipeline - it is the
        // continuation of a LIVE track, meaningless to a session being built - so it is NOT adopted: the installer
        // releases it (closing its reader) and this arm built its DSD-to-PCM source cold above.
        val adoptedPayload: SessionPayload? = when (val claimed = ctx.prewarmPayload) {
            is SessionPayload.FloatPayload -> claimed
            is SessionPayload.DsdPcmFloatPayload -> claimed
            is SessionPayload.DsdJoinPayload -> null
            is SessionPayload.IntegerPayload -> null
            is SessionPayload.DopPayload -> null
            is SessionPayload.NativePayload -> null
            is SessionPayload.ModulatedPayload -> null
            null -> null
        }

        return SessionBuild(
            assemblyResult = assemblyResult,
            domain = SessionDomain(
                swappablePcm = swappablePcm,
                floatSessionPipeline = prewarmPipeline,
                resampler = hotResampler,
                dspProcessingRateHz = dspProcessingRateHz,
                integerBypass = false,
            ),
            processors = SessionProcessors(
                eq = eqProc,
                convolver = convolverProc,
                crossfeed = crossfeedProc,
                auditoryComp = auditoryCompProc,
                roomFailedIrRawSamples = roomBuild.failedIrRawSamples,
            ),
            sourceMeta = floatSourceMeta,
            outputTargetFrames = outputTargetFrames,
            eqDiag = eqDiag,
            eqStatus = eqStatus,
            songId = launchSongId(),
            decimatorPipeline = decimatorPipeline,
            adoptedPayload = adoptedPayload,
            seekBinder = seekBinder,
            abort = abort,
            // Nuclear fold N2: the resampler's native handle is this build's to close on a
            // drop (sections 1/3/5(c)); the started session's chain owns it thereafter.
            // Wrapped as the integer helpers wrap their decoder (PcmFloatSource is not
            // AutoCloseable).
            privateCloseables = listOf(AutoCloseable { hotResampler.close() }),
            manualResamplerConfig = manualResamplerConfig,
            usesOrchestratorPipeline = true,
        )
    }

    /**
     * Attempt to assemble an integer bypass session from a cold-opened decoder.
     *
     * @return [IntegerAssembly.Assembled] with the byte pipeline, its swappable handle
     *   and the decoder as a private closeable; [IntegerAssembly.Superseded] when the
     *   HTTP open's post-open check found the launch superseded;
     *   [IntegerAssembly.NotPossible] when integer bypass cannot be built.
     *   No shared write.
     */
    private fun tryBuildIntegerSession(
        device: UsbDevice,
        connection: UsbDeviceConnection,
        profile: DescriptorProfile,
        spec: StreamSpec,
        sourceSampleRateHz: Int,
        targetFrames: Long,
        wakeLock: PowerManager.WakeLock,
        digitalVolumeEnabled: Boolean,
        channelBalanceLeftDb: Float,
        channelBalanceRightDb: Float,
        assemblyPolicy: FidelityPolicy,
        // The owning launch's guard, threaded by parameter from SessionCreationContext —
        // never a field read. `null` means "never cancelled" — the reflective
        // witness (SessionCreationDispatcherGateAIntegerSessionFidelityWitnessTest, the
        // arity-11 reflective call) passes null; the production call site threads
        // ctx.openGuard. The post-open check consults `openGuard?.isCancelled == true` inside this helper,
        // so a null guard never trips it.
        openGuard: com.voxmachinaaudio.player.network.stream.NetworkOpenGuard? = null,
    ): IntegerAssembly {
        val req = orchestrator()?.request() ?: return IntegerAssembly.NotPossible
        val sourceMeta = prewarmSourceMetadata() ?: orchestrator()?.sourceMetadata() ?: return IntegerAssembly.NotPossible

        // HTTP URI scheme dispatch.
        // FfmpegIntegerPcmSource is FD-only and throws on http(s):// — route HTTP URIs
        // to HttpIntegerStreamSource (AVIO-backed integer path) instead.
        val isHttpUri = req.uriString.startsWith("http://", ignoreCase = true) ||
            req.uriString.startsWith("https://", ignoreCase = true)

        if (isHttpUri) {
            val networkModule = (appContext.applicationContext
                as? com.voxmachinaaudio.player.VoxMachinaApplication)?.networkModule
            if (networkModule == null) {
                Log.w(TAG, "Integer session refused: Application context not configured for network streaming")
                return IntegerAssembly.NotPossible
            }

            // req (the orchestrator's OneFilePlaybackRequest)
            // is already in scope — sourceServerId threads straight through.
            val networkOpenOutcome = com.voxmachinaaudio.player.network.stream.NetworkInputStream.open(
                url = req.uriString,
                client = com.voxmachinaaudio.player.network.VoxNetworkModule.streamingClient,
                publisher = null,
                serverId = req.sourceServerId,
                openGuard = openGuard,
                // req is
                // already in scope for the SAME reason sourceServerId threads through.
                advertisedMimeType = req.mimeType,
                serverDeclaredTranscode = req.serverDeclaredTranscode,
            )
            // See witnessSubsonicDownloadCapability's
            // own KDoc. No-op for non-Subsonic-lane / non-downloads-disabled outcomes.
            com.voxmachinaaudio.player.network.subsonic.witnessSubsonicDownloadCapability(
                appContext, req.sourceServerId, req.uriString, networkOpenOutcome,
            )
            val networkStream = when (networkOpenOutcome) {
                is com.voxmachinaaudio.player.network.stream.StreamOpenOutcome.Success ->
                    networkOpenOutcome.stream
                is com.voxmachinaaudio.player.network.stream.StreamOpenOutcome.AuthRequired -> {
                    Log.w(TAG, "Integer session: auth required for network integer source")
                    return IntegerAssembly.NotPossible
                }
                is com.voxmachinaaudio.player.network.stream.StreamOpenOutcome.Failed -> {
                    Log.w(TAG, "Integer session: HTTP ${networkOpenOutcome.httpCode} — ${networkOpenOutcome.reason}")
                    return IntegerAssembly.NotPossible
                }
                is com.voxmachinaaudio.player.network.stream.StreamOpenOutcome.NetworkError -> {
                    Log.w(TAG, "Integer session: network error — ${networkOpenOutcome.cause.message}")
                    return IntegerAssembly.NotPossible
                }
                is com.voxmachinaaudio.player.network.stream.StreamOpenOutcome.AuthRejected -> {
                    // Sealed-exhaustiveness arm. This is a
                    // background integer-bypass attempt — NotPossible falls through to
                    // the float/resolver path (AndroidPlaybackSourceResolver), whose own
                    // independent open() surfaces the typed auth-fact copy to the user;
                    // no direct user-facing dispatch belongs at this attempt site (mirrors
                    // every sibling arm above).
                    Log.w(TAG, "Integer session: authentication rejected (HTTP ${networkOpenOutcome.httpCode})")
                    return IntegerAssembly.NotPossible
                }
                is com.voxmachinaaudio.player.network.stream.StreamOpenOutcome.TranscodingRefused -> {
                    // FidelityWitness refused a
                    // witnessed server-side transform for this integer render connection.
                    Log.w(TAG, "Integer session: transcoding refused (advertised=${networkOpenOutcome.advertised}, observed=${networkOpenOutcome.observed})")
                    return IntegerAssembly.NotPossible
                }
            }

            // libFLAC-first, ffmpeg-fallback
            // integer-bypass open — the shared helper consults shouldRouteNetworkStreamToFlac
            // on the already-open stream and returns whichever decoder actually produced the
            // source (the label below is taken from THIS result, never
            // re-derived from sourceMeta.decoderPath, which is the FLOAT probe's truth).
            val routeResult = NetworkIntegerStreamRouting.openHttpIntegerStreamWithFlacFallback(
                networkStream = networkStream,
                registry = networkModule.streamHandleRegistry,
                routingMimeType = req.mimeType ?: networkStream.observedContentType,
                logTag = TAG,
                openGuard = openGuard,
                reopenNetworkStream = {
                    // serverDeclaredTranscode is NOT
                    // threaded on this reopen — provably-unreachable-divergent, mirroring the
                    // float lane's identical reopen (AndroidPlaybackSourceResolver.
                    // openNetworkPipeline's own libFLAC-fallback reopen, same omission, same
                    // reasoning). FidelityWitness.declaredTranscodeRefusal already ran once,
                    // upstream of this whole HTTP integer-bypass attempt (before the FIRST
                    // open, above, which itself threads serverDeclaredTranscode); a server-
                    // declared transcode is refused there and this reopen is never reached.
                    // Re-threading it here would be a redundant re-consultation of an oracle
                    // already consulted for the identical request, not a coverage gap.
                    // Both lanes land at "the reopen never sees a live declared-
                    // transcode," but by DIFFERENT mechanisms. THIS (integer) lane's is a
                    // genuine refusal-precedes-reopen guarantee — the in-function primary
                    // open above threads serverDeclaredTranscode and returns NotPossible on
                    // TranscodingRefused before this reopen closure is ever reachable. The
                    // FLOAT lane's is trivial by contrast: AndroidPlaybackSourceResolver.
                    // openNetworkPipeline's primary open never threads the flag from that
                    // call site at all — it is gated further upstream, at
                    // OneFilePlaybackOrchestrator.probe. Do not read the two comments as
                    // proof of one shared mechanism.
                    val reopenOutcome = com.voxmachinaaudio.player.network.stream.NetworkInputStream.open(
                        url = req.uriString,
                        client = com.voxmachinaaudio.player.network.VoxNetworkModule.streamingClient,
                        publisher = null,
                        serverId = req.sourceServerId,
                        openGuard = openGuard,
                        advertisedMimeType = req.mimeType,
                    )
                    com.voxmachinaaudio.player.network.subsonic.witnessSubsonicDownloadCapability(
                        appContext, req.sourceServerId, req.uriString, reopenOutcome,
                    )
                    when (reopenOutcome) {
                        is com.voxmachinaaudio.player.network.stream.StreamOpenOutcome.Success ->
                            reopenOutcome.stream
                        is com.voxmachinaaudio.player.network.stream.StreamOpenOutcome.AuthRequired -> {
                            Log.w(TAG, "Integer session: reopen auth required for network integer fallback")
                            null
                        }
                        is com.voxmachinaaudio.player.network.stream.StreamOpenOutcome.Failed -> {
                            Log.w(TAG, "Integer session: reopen HTTP ${reopenOutcome.httpCode} — ${reopenOutcome.reason}")
                            null
                        }
                        is com.voxmachinaaudio.player.network.stream.StreamOpenOutcome.NetworkError -> {
                            Log.w(TAG, "Integer session: reopen network error — ${reopenOutcome.cause.message}")
                            null
                        }
                        is com.voxmachinaaudio.player.network.stream.StreamOpenOutcome.AuthRejected -> {
                            // Sealed-exhaustiveness arm — see
                            // the primary open's identical arm above for why no direct
                            // user-facing dispatch belongs at this reopen attempt site.
                            Log.w(TAG, "Integer session: reopen authentication rejected (HTTP ${reopenOutcome.httpCode})")
                            null
                        }
                        is com.voxmachinaaudio.player.network.stream.StreamOpenOutcome.TranscodingRefused -> {
                            Log.w(TAG, "Integer session: reopen transcoding refused (advertised=${reopenOutcome.advertised}, observed=${reopenOutcome.observed})")
                            null
                        }
                    }
                },
            ) ?: run {
                Log.w(TAG, "Integer session network source open failed (both decoders)")
                return IntegerAssembly.NotPossible
            }
            val integerSource: SeekablePcmByteSource = routeResult.source
            val builtDecoderPath = if (routeResult.usedLibFlac) {
                com.voxmachinaaudio.player.audio.diagnostics.DecoderPath.SOFTWARE_FLAC
            } else {
                com.voxmachinaaudio.player.audio.diagnostics.DecoderPath.SOFTWARE_FFMPEG
            }

            // Decode-truth self-witness: this render site bypasses the resolver entirely (the
            // whole point of "integer bypass"), so it never reaches
            // AndroidPlaybackSourceResolver's Steps 6-bis/6-ter. Parametric reuse of
            // the SAME comparators against decode truth already available locally
            // post-open — mirroring the resolver's shape, not reimplementing it.
            // A contradiction refuses via THIS site's existing termination idiom
            // (Log + NotPossible, the same shape the TranscodingRefused branch above
            // already established) — the caller falls through to the float
            // session path, whose own fresh open is independently self-witnessed by
            // the resolver on ITS OWN connection (the self-witness holds one layer
            // up, never inherited from this attempt).
            val advertisedMime = req.mimeType
            if (advertisedMime != null &&
                com.voxmachinaaudio.player.audio.source.network.TranscodingDetector
                    .decodedCodecContradictsAdvertised(advertisedMime, routeResult.codecName)
            ) {
                Log.w(TAG, "Integer session: decode-truth witness refused — advertised=$advertisedMime decoded=${routeResult.codecName}")
                integerSource.close()
                return IntegerAssembly.NotPossible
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
                Log.w(TAG, "Integer session: decoded-DSD backstop refused — decoded=${routeResult.codecName}")
                integerSource.close()
                return IntegerAssembly.NotPossible
            }
            if (com.voxmachinaaudio.player.audio.source.network.TranscodingDetector
                    .advertisedFormatContradictsDecoded(
                        advertisedBitDepth = req.advertisedBitDepth,
                        advertisedSamplingRate = req.advertisedSamplingRate,
                        decodedBitDepth = integerSource.bitDepth,
                        decodedSampleRateHz = integerSource.sampleRateHz,
                    )
            ) {
                Log.w(TAG, "Integer session: advertised bit-depth/rate witness refused — " +
                    "advertised=${req.advertisedBitDepth}-bit/${req.advertisedSamplingRate}Hz " +
                    "decoded=${integerSource.bitDepth}-bit/${integerSource.sampleRateHz}Hz")
                integerSource.close()
                return IntegerAssembly.NotPossible
            }
            // Corroboration-weighted witness: a lone single-dimension
            // contradiction admits but
            // is inscribed, never swallowed.
            com.voxmachinaaudio.player.audio.source.network.TranscodingDetector
                .advertisedFormatLoneMismatch(
                    advertisedBitDepth = req.advertisedBitDepth,
                    advertisedSamplingRate = req.advertisedSamplingRate,
                    decodedBitDepth = integerSource.bitDepth,
                    decodedSampleRateHz = integerSource.sampleRateHz,
                )?.let { lone ->
                    Log.w(TAG, "Integer session: lone numeric attestation contradiction — $lone")
                }

            val byteFormat = SourceFormat(
                sampleRateHz = integerSource.sampleRateHz,
                channelCount = integerSource.channelCount,
                sourceBitDepth = integerSource.bitDepth,
                description = req.displayName,
            )
            val bytePipeline = com.voxmachinaaudio.player.audio.source.BufferedByteSourcePipeline.wrap(
                upstream = integerSource,
                format = byteFormat,
                threadName = "integer-producer",
            )

            return try {
                val quirkProfile = currentScannerResult()?.quirkProfile
                    ?: com.voxmachinaaudio.player.audio.device.DeviceQuirkRegistry.DEFAULT
                val swappableByte = SwappableByteSource(bytePipeline.source)

                val result = com.voxmachinaaudio.player.engine.session.SessionFactory.createIntegerSession(
                    device = device,
                    connection = connection,
                    profile = profile,
                    spec = spec,
                    byteSource = swappableByte,
                    sourceBytesPerSample = integerSource.bytesPerSample,
                    sourceSampleRateHz = sourceSampleRateHz,
                    targetFrames = targetFrames,
                    wakeLock = wakeLock,
                    quirkProfile = quirkProfile,
                    clockRangeQuerySucceeded = currentScannerResult()?.clockRangeQuerySucceeded ?: false,
                    scanBaselineRateHz = currentSpec?.sampleRateHz ?: spec.sampleRateHz,
                    postSetCurDelayOverrideMs = postSetCurDelayOverrideMs(),
                    reservoirCapacityOverrideBytes = reservoirSizeMb()?.let { it * 1024 * 1024 },
                    // The Transport Stabilization overrides
                    // (Interface Stilling, Communion Attempts, Force Conduit Reset) reach this
                    // HTTP integer arm exactly as they reach every sibling session path.
                    postSetInterfaceDelayOverrideMs = postSetInterfaceDelayOverrideMs(),
                    setInterfaceRetryCountOverride = setInterfaceRetryCountOverride(),
                    forceIfaceResetOverride = forceIfaceResetOverride(),
                    digitalVolumeEnabled = digitalVolumeEnabled,
                    digitalVolumeDb = if (digitalVolumeEnabled) digitalVolumeDb else 0f,
                    channelBalanceLeftDb = channelBalanceLeftDb,
                    channelBalanceRightDb = channelBalanceRightDb,
                    fidelityPolicy = assemblyPolicy,
                    dsdTransportOverride = com.voxmachinaaudio.player.audio.device.effectiveDsdTransportOverride(assemblyPolicy, dsdTransportOverrideLive()),
                    replayGainEnabled = replayGainEnabledLive(),
                )
                // The integer HTTP open's post-open check, a
                // flow-control decision after a guarded open (not a fence): a superseded
                // launch must never fall through to a float build, so the
                // refusal is typed Superseded, distinct from NotPossible. Nullable
                // receiver (the reflective test passes openGuard = null, meaning
                // "never cancelled"). integerSource is this build's own local, closed here
                // exactly as this path's own catch (below) closes it: the bytePipeline's
                // producer thread has not yet started at this point (it starts downstream,
                // in SessionLifecycleManager) so its own finally-block close of upstream
                // never runs to do the work for us.
                if (openGuard?.isCancelled == true) {
                    Log.i(TAG, "Session build superseded — dropping quietly (P4 integer HTTP)")
                    dropSupersededBuild(result.session)
                    integerSource.close()
                    return IntegerAssembly.Superseded
                }
                // Label per the decoder ACTUALLY built
                // (builtDecoderPath, from routeResult.usedLibFlac), never re-derived
                // from sourceMeta (the float probe's truth, which may diverge on the
                // fallback arm).
                val integerMeta = if (builtDecoderPath == com.voxmachinaaudio.player.audio.diagnostics.DecoderPath.SOFTWARE_FLAC) {
                    SourceMetadataFactory.forFlac(
                        sampleRateHz = integerSource.sampleRateHz,
                        channelCount = integerSource.channelCount,
                        bitDepth = integerSource.bitDepth,
                        durationMs = sourceMeta.durationMs,
                        replayGain = sourceMeta.replayGain,
                    )
                } else {
                    SourceMetadataFactory.forFfmpeg(
                        codecName = sourceMeta.codec,
                        codecClass = sourceMeta.codecClass,
                        sampleRateHz = integerSource.sampleRateHz,
                        channelCount = integerSource.channelCount,
                        bitDepth = integerSource.bitDepth,
                        durationMs = sourceMeta.durationMs,
                        bitrateKbps = sourceMeta.bitrateKbps,
                        replayGain = sourceMeta.replayGain,
                        sampleEncoding = sourceMeta.sampleEncoding,
                    )
                }
                IntegerAssembly.Assembled(
                    assemblyResult = result,
                    bytePipeline = bytePipeline,
                    swappableByte = swappableByte,
                    sourceMeta = integerMeta,
                    privateCloseables = listOf(AutoCloseable { integerSource.close() }),
                )
            } catch (e: Exception) {
                Log.w(TAG, "Integer session creation (HTTP) failed: ${e.message}")
                integerSource.close()
                IntegerAssembly.NotPossible
            }
        }

        val integerSource: SeekablePcmByteSource
        try {
            integerSource = when (sourceMeta.decoderPath) {
                com.voxmachinaaudio.player.audio.diagnostics.DecoderPath.SOFTWARE_FLAC -> {
                    FlacIntegerPcmSource(appContext, android.net.Uri.parse(req.uriString), req.displayName)
                        .also { it.open() }
                }
                com.voxmachinaaudio.player.audio.diagnostics.DecoderPath.SOFTWARE_FFMPEG,
                com.voxmachinaaudio.player.audio.diagnostics.DecoderPath.DSD_DSF_PARSER,
                com.voxmachinaaudio.player.audio.diagnostics.DecoderPath.DSD_DFF_PARSER -> {
                    FfmpegIntegerPcmSource(appContext, android.net.Uri.parse(req.uriString), req.displayName)
                        .also { it.open() }
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Integer source open failed: ${e.message}")
            return IntegerAssembly.NotPossible
        }

        // Raw pipeline is always built with the source's native channelCount=1.
        // The MonoToStereoByteSource wrap (effectiveByteSource) handles the stereo expansion post-wrap.
        val byteFormat = SourceFormat(
            sampleRateHz = integerSource.sampleRateHz,
            channelCount = integerSource.channelCount,  // = 1 for mono source; prewarm-match uses this raw value
            sourceBitDepth = integerSource.bitDepth,
            description = req.displayName,
        )
        val bytePipeline = com.voxmachinaaudio.player.audio.source.BufferedByteSourcePipeline.wrap(
            upstream = integerSource,
            format = byteFormat,
            threadName = "integer-producer",
        )

        return try {
            val quirkProfile = currentScannerResult()?.quirkProfile
                ?: com.voxmachinaaudio.player.audio.device.DeviceQuirkRegistry.DEFAULT
            val swappableByte = SwappableByteSource(bytePipeline.source)

            // Mono-dupe-permissive outer wrap.
            // The installer registers swappableByte (the drain-swap handle), NOT the
            // outer wrapper — mirrors the float-side SwappablePcmSource pattern.
            val monoDupePermissive = monoDupeFanOut(integerSource.channelCount, spec.channelCount)
            val effectiveByteSource: com.voxmachinaaudio.player.audio.source.PcmByteSource =
                if (monoDupePermissive)
                    com.voxmachinaaudio.player.audio.transform.MonoToStereoByteSource(swappableByte)
                else
                    swappableByte

            val result = SessionFactory.createIntegerSession(
                device = device,
                connection = connection,
                profile = profile,
                spec = spec,
                byteSource = effectiveByteSource,
                sourceBytesPerSample = integerSource.bytesPerSample,
                sourceSampleRateHz = sourceSampleRateHz,
                targetFrames = targetFrames,
                wakeLock = wakeLock,
                quirkProfile = quirkProfile,
                clockRangeQuerySucceeded = currentScannerResult()?.clockRangeQuerySucceeded ?: false,
                scanBaselineRateHz = currentSpec?.sampleRateHz ?: spec.sampleRateHz,
                postSetCurDelayOverrideMs = postSetCurDelayOverrideMs(),
                reservoirCapacityOverrideBytes = reservoirSizeMb()?.let { it * 1024 * 1024 },
                postSetInterfaceDelayOverrideMs = postSetInterfaceDelayOverrideMs(),
                setInterfaceRetryCountOverride = setInterfaceRetryCountOverride(),
                forceIfaceResetOverride = forceIfaceResetOverride(),
                digitalVolumeEnabled = digitalVolumeEnabled,
                digitalVolumeDb = if (digitalVolumeEnabled) digitalVolumeDb else 0f,
                channelBalanceLeftDb = channelBalanceLeftDb,
                channelBalanceRightDb = channelBalanceRightDb,
                fidelityPolicy = assemblyPolicy,
                dsdTransportOverride = com.voxmachinaaudio.player.audio.device.effectiveDsdTransportOverride(assemblyPolicy, dsdTransportOverrideLive()),
                replayGainEnabled = replayGainEnabledLive(),
                channelTransforms = if (monoDupePermissive)
                    listOf(com.voxmachinaaudio.player.engine.policy.TransformationRequirement.DUPLICATE_MONO_TO_STEREO)
                else emptyList(),
                runOnAc = usbConnectionManager,
            )
            val integerMeta = if (sourceMeta.decoderPath == com.voxmachinaaudio.player.audio.diagnostics.DecoderPath.SOFTWARE_FLAC) {
                SourceMetadataFactory.forFlac(
                    sampleRateHz = integerSource.sampleRateHz,
                    channelCount = integerSource.channelCount,
                    bitDepth = integerSource.bitDepth,
                    durationMs = sourceMeta.durationMs,
                    replayGain = sourceMeta.replayGain,
                )
            } else {
                SourceMetadataFactory.forFfmpeg(
                    codecName = sourceMeta.codec,
                    codecClass = sourceMeta.codecClass,
                    sampleRateHz = integerSource.sampleRateHz,
                    channelCount = integerSource.channelCount,
                    bitDepth = integerSource.bitDepth,
                    durationMs = sourceMeta.durationMs,
                    bitrateKbps = sourceMeta.bitrateKbps,
                    replayGain = sourceMeta.replayGain,
                    sampleEncoding = sourceMeta.sampleEncoding,
                )
            }
            IntegerAssembly.Assembled(
                assemblyResult = result,
                bytePipeline = bytePipeline,
                swappableByte = swappableByte,
                sourceMeta = integerMeta,
                privateCloseables = listOf(AutoCloseable { integerSource.close() }),
            )
        } catch (e: Exception) {
            Log.w(TAG, "Integer session creation failed: ${e.message}")
            integerSource.close()
            IntegerAssembly.NotPossible
        }
    }

    /**
     * Assemble an integer bypass session from a prewarmed [BufferedByteSourcePipeline.Pipeline]
     * (the claimed prewarm payload's pipeline — never this build's private resource, so no
     * private closeable is registered; the installer releases the claimed payload when the
     * build is dropped or not adopted). No shared write.
     */
    private fun tryBuildIntegerSessionFromPrewarm(
        device: UsbDevice,
        connection: UsbDeviceConnection,
        profile: DescriptorProfile,
        spec: StreamSpec,
        prewarmedPipeline: com.voxmachinaaudio.player.audio.source.BufferedByteSourcePipeline.Pipeline,
        sourceSampleRateHz: Int,
        targetFrames: Long,
        wakeLock: PowerManager.WakeLock,
        digitalVolumeEnabled: Boolean,
        channelBalanceLeftDb: Float,
        channelBalanceRightDb: Float,
        assemblyPolicy: FidelityPolicy,
    ): IntegerAssembly {
        return try {
            val quirkProfile = currentScannerResult()?.quirkProfile
                ?: com.voxmachinaaudio.player.audio.device.DeviceQuirkRegistry.DEFAULT
            val swappableByte = SwappableByteSource(prewarmedPipeline.source)

            // Mono-dupe-permissive outer wrap.
            // Symmetric with tryBuildIntegerSession cold-build path. The prewarmed pipeline's
            // format.channelCount == 1 (raw mono); effectiveByteSource reports channelCount == 2.
            // The installer registers swappableByte (the drain-swap handle), NOT the outer
            // wrapper. The wrap rule is [monoDupeFanOut], the shared integer-bypass core's channel rule.
            val monoDupePermissive =
                monoDupeFanOut(prewarmedPipeline.format.channelCount, spec.channelCount)
            val effectiveByteSource: com.voxmachinaaudio.player.audio.source.PcmByteSource =
                if (monoDupePermissive)
                    com.voxmachinaaudio.player.audio.transform.MonoToStereoByteSource(swappableByte)
                else
                    swappableByte

            val result = SessionFactory.createIntegerSession(
                device = device,
                connection = connection,
                profile = profile,
                spec = spec,
                byteSource = effectiveByteSource,
                sourceBytesPerSample = prewarmedPipeline.format.sourceBitDepth / 8,
                sourceSampleRateHz = sourceSampleRateHz,
                targetFrames = targetFrames,
                wakeLock = wakeLock,
                quirkProfile = quirkProfile,
                clockRangeQuerySucceeded = currentScannerResult()?.clockRangeQuerySucceeded ?: false,
                scanBaselineRateHz = currentSpec?.sampleRateHz ?: spec.sampleRateHz,
                postSetCurDelayOverrideMs = postSetCurDelayOverrideMs(),
                reservoirCapacityOverrideBytes = reservoirSizeMb()?.let { it * 1024 * 1024 },
                postSetInterfaceDelayOverrideMs = postSetInterfaceDelayOverrideMs(),
                setInterfaceRetryCountOverride = setInterfaceRetryCountOverride(),
                forceIfaceResetOverride = forceIfaceResetOverride(),
                digitalVolumeEnabled = digitalVolumeEnabled,
                digitalVolumeDb = if (digitalVolumeEnabled) digitalVolumeDb else 0f,
                channelBalanceLeftDb = channelBalanceLeftDb,
                channelBalanceRightDb = channelBalanceRightDb,
                fidelityPolicy = assemblyPolicy,
                dsdTransportOverride = com.voxmachinaaudio.player.audio.device.effectiveDsdTransportOverride(assemblyPolicy, dsdTransportOverrideLive()),
                replayGainEnabled = replayGainEnabledLive(),
                channelTransforms = if (monoDupePermissive)
                    listOf(com.voxmachinaaudio.player.engine.policy.TransformationRequirement.DUPLICATE_MONO_TO_STEREO)
                else emptyList(),
                runOnAc = usbConnectionManager,
            )

            val fmt = prewarmedPipeline.format
            val existingMeta = prewarmSourceMetadata()
            val integerMeta = selectPrewarmIntegerMeta(
                effectiveDecoderPath = prewarmIntegerDecoderPath() ?: existingMeta?.decoderPath,
                existingMeta = existingMeta,
                fmt = fmt,
                fileDurationMs = prewarmFileDurationMs(),
            )
            IntegerAssembly.Assembled(
                assemblyResult = result,
                bytePipeline = prewarmedPipeline,
                swappableByte = swappableByte,
                sourceMeta = integerMeta,
                privateCloseables = emptyList(),
            )
        } catch (e: Exception) {
            Log.w(TAG, "Integer session from prewarm failed: ${e.message}")
            // Genuine failure: the prewarm is dead; the installer's section 2 releases the
            // claimed payload again after the float build (stopAndJoin is idempotent).
            prewarmedPipeline.stopAndJoin()
            IntegerAssembly.NotPossible
        }
    }

    /**
     * Pure function (no instance-field reads) so the label-selection DECISION is
     * directly unit-testable without the genuinely-infeasible full `createIntegerSession`
     * hardware/native assembly [tryBuildIntegerSessionFromPrewarm] otherwise requires.
     *
     * @param effectiveDecoderPath [prewarmIntegerDecoderPath]`() ?: existingMeta?.decoderPath`
     *   at the call site — the decoder that ACTUALLY produced the prewarmed bytes when
     *   known, else the float-probe fallback (see [tryBuildIntegerSessionFromPrewarm]'s
     *   own inline comment for why the fallback is safe only for local-file prewarms).
     * @param existingMeta The float probe's [SourceMetadata] (may be null).
     * @param fmt The prewarmed pipeline's format (sampleRateHz/channelCount/sourceBitDepth).
     * @param fileDurationMs [prewarmFileDurationMs]`()` at the call site.
     */
    private fun selectPrewarmIntegerMeta(
        effectiveDecoderPath: com.voxmachinaaudio.player.audio.diagnostics.DecoderPath?,
        existingMeta: SourceMetadata?,
        fmt: SourceFormat,
        fileDurationMs: Long?,
    ): SourceMetadata = if (effectiveDecoderPath == com.voxmachinaaudio.player.audio.diagnostics.DecoderPath.SOFTWARE_FLAC) {
        SourceMetadataFactory.forFlac(
            sampleRateHz = fmt.sampleRateHz,
            channelCount = fmt.channelCount,
            bitDepth = fmt.sourceBitDepth,
            durationMs = fileDurationMs,
            replayGain = existingMeta?.replayGain,
        )
    } else if (effectiveDecoderPath != null) {
        SourceMetadataFactory.forFfmpeg(
            codecName = existingMeta?.codec ?: "Unknown",
            codecClass = existingMeta?.codecClass ?: com.voxmachinaaudio.player.common.CodecClass.UNKNOWN,
            sampleRateHz = fmt.sampleRateHz,
            channelCount = fmt.channelCount,
            bitDepth = fmt.sourceBitDepth,
            durationMs = fileDurationMs,
            bitrateKbps = existingMeta?.bitrateKbps,
            replayGain = existingMeta?.replayGain,
            sampleEncoding = existingMeta?.sampleEncoding,
        )
    } else {
        // Reaching here
        // means BOTH prewarmIntegerDecoderPath() and existingMeta were null — an
        // invariant violation for a built IntegerPayload (createIntegerSession just
        // succeeded above the call site, so SOME decoder produced these bytes).
        // A silent forFlac default would be a quiet default toward the favorable label.
        // A throw here is NOT safe — the caller has already committed
        // setActiveSwappableByteSource(swappableByte) for a session that DID build
        // successfully, so refusing this Triple would leak a stale active-swappable
        // pointer to a session the caller then treats as failed. The loud signal is
        // therefore a prominent ERROR log carrying the invariant-violation language
        // explicitly, not a silent fabrication — any operator/QA scan of engine logs
        // surfaces this immediately. The fallback below constructs the NON-ATTESTING
        // ffmpeg/"Unknown" label (never forFlac) precisely BECAUSE the decoder cannot
        // be determined here: a libFLAC attestation asserts a specific decoder backed
        // this Triple, which is exactly the false claim this branch exists to refuse.
        Log.e(
            TAG,
            "selectPrewarmIntegerMeta: INVARIANT VIOLATION — effectiveDecoderPath and " +
                "existingMeta are BOTH null for a built IntegerPayload prewarm adoption " +
                "(prewarmIntegerDecoderPath() and prewarmSourceMetadata() both absent). " +
                "Decoder attestation cannot be determined; falling back without a favorable " +
                "assumption. This should never occur — investigate the prewarm build path " +
                "that produced this Triple.",
        )
        SourceMetadataFactory.forFfmpeg(
            codecName = existingMeta?.codec ?: "Unknown",
            codecClass = existingMeta?.codecClass ?: com.voxmachinaaudio.player.common.CodecClass.UNKNOWN,
            sampleRateHz = fmt.sampleRateHz,
            channelCount = fmt.channelCount,
            bitDepth = fmt.sourceBitDepth,
            durationMs = fileDurationMs,
            bitrateKbps = existingMeta?.bitrateKbps,
            replayGain = null,
            // Invariant-violation branch: the decoder is unknown, so nothing is witnessed.
            sampleEncoding = null,
        )
    }

    // ── T14(b) / §TR6(d) resampler post-commit ──

    /**
     * Shared post-commit helper for any pacing-thread resampler reconfiguration event:
     * T14 immediate-cut commits and §TR6(d) drain-swap commits.
     *
     * Two-duty contract:
     * 1. Call [recomputeLiveFidelity] to rebuild dspChain with correct RESAMPLER_IRON_FURNACE membership.
     * 2. Push updated [ResamplerConfiguration] (or null for bypass) to [EngineDiagnosticsPublisher].
     *
     * Rate-sensitive DSP processors are not rebuilt here
     * ([dspChainManager.recomputeProcessorsForRateChange]). Post-resampler processors
     * (EQ, Crossfeed, AuditoryComp, Convolver) are constructed at [ctx.spec.sampleRateHz] at
     * session-build time and are invariant within a session. [activeDspProcessingRateHz] carries
     * the spec rate, not the source rate; no mid-session write is needed.
     *
     * [newInputRateHz] is the new source rate delivered by the pacing-thread commit; it is used
     * by [updateDiagnosticsResamplerConfig] to build the ResamplerConfiguration accurately.
     */
    internal fun onResamplerReconfigured(newInputRateHz: Int) {
        recomputeLiveFidelity()
        updateDiagnosticsResamplerConfig(newInputRateHz)
    }

    /**
     * T14(b) engine-thread post-commit obligations. Invoked by [QueueEventBridge] after
     * [T14Result.Success] resolves and the post-ack generation re-check passes.
     *
     * Delegates to [onResamplerReconfigured].
     */
    internal fun onT14ResamplerCommitted(newInputRateHz: Int) =
        onResamplerReconfigured(newInputRateHz)

    /**
     * §TR6(d) drain-swap post-commit obligations. Invoked by [QueueEventBridge] from
     * an IO-thread coroutine after [onSwapCommitted] completes (which fires
     * [HotSwappableResamplerSource.reconfigure] synchronously on the pacing thread).
     *
     * Delegates to [onResamplerReconfigured].
     */
    internal fun onDrainSwapResamplerCommitted(newInputRateHz: Int) =
        onResamplerReconfigured(newInputRateHz)

    /**
     * Derive and push [ResamplerConfiguration] for the post-T14 state.
     *
     * The output rate and channel count come from the active session's spec (the rate the DAC runs
     * at), falling back to the scan spec only when no session spec exists.
     *
     * - Active (newInputRateHz ≠ DAC output rate): construct config from filter mode +
     *   rates and push via [setActiveResamplerConfig] + [diagnosticsPublisher.updateResamplerConfig].
     * - Bypass (newInputRateHz == DAC output rate): push null to both.
     */
    private fun updateDiagnosticsResamplerConfig(newInputRateHz: Int, appliedMode: com.voxmachinaaudio.player.audio.transform.ResamplerFilterMode? = null) {
        val outputSpec = getActiveSessionSpec() ?: currentSpec
        val outputRateHz = outputSpec?.sampleRateHz ?: return
        if (newInputRateHz != outputRateHz) {
            // The mode that RUNS: the callback's applied mode, else the session resampler's, else (no session
            // resampler yet) the stored preference. Never the preference over a running mode (a refused offer).
            val fm = appliedMode ?: sessionResampler?.filterMode ?: resamplerFilterModeLive()
            val config = ResamplerConfiguration.of(
                com.voxmachinaaudio.player.audio.transform.ResamplePlan(
                    sourceRateHz = newInputRateHz,
                    targetRateHz = outputRateHz,
                    filterMode = fm,
                ),
                channels = outputSpec.channelCount,
            )
            setActiveResamplerConfig(config)
            diagnosticsPublisher.updateResamplerConfig(config)
        } else {
            // New track's input rate matches the DAC output rate — resampler bypassed.
            setActiveResamplerConfig(null)
            diagnosticsPublisher.updateResamplerConfig(null)
        }
    }
}

/**
 * The in-lock latch-clear predicate of Guardrail 2, reified at package level so the race it guards has a JVM-unit
 * proof artifact independent of the dispatcher constructor.
 *
 * - The session's assembly policy ([policyClassifiedUnder]: the dispatcher's `assemblyPolicy`, the policy the spec was CLASSIFIED under, or for a scan-probe spec the live policy captured with it) must still be the
 *   live [policy]: a flip between that capture and the clear leaves the latch set. It is NEVER null:
 *   a null classified-under policy would read the live policy against itself and clear the latch of a build made under the old one.
 * - `BIT_PERFECT` (a processor-chain-refusing posture) and `WIDE` (every DSD source is conformed to the
 *   Wide pair): the DSD-transport axis is inert - clears unconditionally.
 * - `MODULATED_DSD` (refusing, but it owns a live rate): clears only while the live target rate still equals the rate captured at
 *   assembly start; a rate change between the capture and the clear leaves the latch set.
 * - `SOURCE_MATCHING` (the one policy that honours the override): clears only while the live transport
 *   override still equals the snapshot.
 */
internal fun structuralLatchClearable(
    policyClassifiedUnder: FidelityPolicy,
    policy: FidelityPolicy,
    overrideLive: com.voxmachinaaudio.player.audio.device.DsdTransportOverride,
    overrideAtAssemblyStart: com.voxmachinaaudio.player.audio.device.DsdTransportOverride,
    modulatedRateLive: com.voxmachinaaudio.player.audio.dsd.DsdRate?,
    modulatedRateAtAssemblyStart: com.voxmachinaaudio.player.audio.dsd.DsdRate?,
): Boolean =
    if (policyClassifiedUnder != policy) {
        false
    } else if (policy.refusesProcessorChain()) {
        // The DSD-transport axis is inert under both refusing postures. The creed alone owns a
        // live rate (identity, decided by name): its rate leg must still agree with the snapshot.
        policy != FidelityPolicy.MODULATED_DSD || modulatedRateLive == modulatedRateAtAssemblyStart
    } else if (policy.honoursDsdTransportOverride()) {
        overrideLive == overrideAtAssemblyStart
    } else {
        // WIDE: the override does not act, so no edit of it can be a divergence.
        true
    }

/**
 * Pure-helper extraction of the DSD→PCM fallback regime construction.
 *
 * Reified as a package-level function so the stamp-back invariant
 * — `selection.policy == userPolicy` on the returned `Selected` — has a
 * JVM-unit-testable proof artifact independent of the heavyweight
 * [SessionCreationDispatcher] constructor. The dispatcher method reads its inputs via lambdas and delegates.
 *
 * **Returned policy semantics:** `userPolicy` is
 * stamped back over the classifier-internal expediency policy on the returned
 * `Selected`. `SOURCE_MATCHING` is fed to the classifier only as input expediency
 * — required so the classifier admits the non-bit-matching PCM fallback rate
 * under BIT_PERFECT user intent. The PUBLISHED policy reflects user intent.
 *
 * **The rate:** one rule, [com.voxmachinaaudio.player.engine.regime.dsdPcmFallbackRate],
 * which the classifier's PcmFallback arms ask too. Under `WIDE` it is the Wide pair
 * ([com.voxmachinaaudio.player.engine.regime.resolveWideOutputPair] over [wideOutputTarget],
 * [scanBaselineRateHz] and [refusedRatesHz]); otherwise [com.voxmachinaaudio.player.engine.regime.selectPcmFallbackRateHz]:
 * the decimator's intermediate rate when the DAC advertises it, else the DAC's highest advertised rate.
 *
 * **Returns null** only when the active DSD source carries no `dsdRate` (a caller defect). When no PCM rate can
 * be named (the DAC advertises none, or - under Wide - there is no scan baseline) it returns the classifier's
 * TYPED refusal, a `RegimeSelection.Rejected` stamped with [userPolicy], never a bare null.
 *
 * The DSD transport override takes no part: it does not steer a DSP-forced fallback rate under any policy.
 */
internal fun buildDsdPcmFallbackRegimeCore(
    spec: StreamSpec,
    userPolicy: FidelityPolicy,
    dsdInfo: com.voxmachinaaudio.player.audio.dsd.DsdStreamInfo,
    profiles: List<DescriptorProfile>,
    quirkProfile: com.voxmachinaaudio.player.audio.device.DeviceQuirkProfile,
    wideOutputTarget: com.voxmachinaaudio.player.common.WideOutputTarget = com.voxmachinaaudio.player.common.WideOutputTarget.AUTO,
    refusedRatesHz: Set<Int> = emptySet(),
    scanBaselineRateHz: Int? = null,
): RegimeSelection? {
    val dsdRate = dsdInfo.dsdRate ?: return null
    val outputRateHz = when (val fallback = com.voxmachinaaudio.player.engine.regime.dsdPcmFallbackRate(
        policy = userPolicy,
        dsdRate = dsdRate,
        profiles = profiles,
        wideOutputTarget = wideOutputTarget,
        refusedRatesHz = refusedRatesHz,
        scanBaselineRateHz = scanBaselineRateHz,
    )) {
        is com.voxmachinaaudio.player.engine.regime.DsdPcmFallbackRate.Rate -> fallback.rateHz
        // The classifier's own typed refusal: the same reason its PcmFallback arms give for the same case.
        is com.voxmachinaaudio.player.engine.regime.DsdPcmFallbackRate.Refused -> return RegimeSelection.Rejected(
            reason = fallback.reason,
            policy = userPolicy,
            candidateCount = profiles.size,
            selectionLog = listOf("DSD→PCM fallback: no PCM rate (${fallback.reason})"),
        )
    }

    // Capture user-intent policy ONCE. SOURCE_MATCHING below is a classifier-input
    // expediency: the classifier cannot admit a non-bit-matching PCM rate under
    // BIT_PERFECT, and the DAC-supported PCM fallback rate is by construction
    // non-bit-matching to the DSD source. The PUBLISHED policy on the returned
    // Selected must reflect user intent — every consumer reading regimeSelection.policy
    // (DspChainManager x4 BP-gates, all UI lockout sites, the projector at
    // PlaybackViewModel.kt:3729) treats this axis as session-static user policy.
    //
    // DVC is the SOLE lawful heresy under BIT_PERFECT (RegimeClassifier.classifyDsd, `effectiveOverride`).
    // Preserving BP here keeps the BP-lockout intact for EQ/Convolver/Crossfeed/
    // AuditoryComp at every consumer site, so DVC'd DSD converges symmetrically with
    // DVC'd integer PCM: only volume arithmetic on the wire, all other DSP locked out.
    val effectivePcmPolicy = if (userPolicy == FidelityPolicy.BIT_PERFECT) {
        FidelityPolicy.SOURCE_MATCHING
    } else {
        userPolicy
    }
    val pcmSourceFormat = com.voxmachinaaudio.player.audio.source.SourceFormat(
        sampleRateHz = outputRateHz,
        channelCount = spec.channelCount,
        sourceBitDepth = 24,
    )
    return when (val result = RegimeClassifier.classify(
        profiles = profiles,
        requestedSampleRateHz = outputRateHz,
        requestedChannelCount = spec.channelCount,
        policy = effectivePcmPolicy,
        quirkProfile = quirkProfile,
        sourceFormat = pcmSourceFormat,
        codecClass = CodecClass.UNCOMPRESSED,
        dacDsdProfile = null,
        wideOutputTarget = wideOutputTarget,
        userPolicy = userPolicy,
        refusedRatesHz = refusedRatesHz,
        scanBaselineRateHz = scanBaselineRateHz,
    )) {
        is RegimeSelection.Selected -> result.copy(policy = userPolicy)
        is RegimeSelection.Rejected -> result
    }
}

/**
 * A modulated launch's first fill proved its rate unsustainable.
 * Thrown by `buildModulated` after its private cleanup. The text carries
 * [ErrorCode.MODULATED_STALL_MARKER], so a launch that cannot step down (the floor) halts as the typed
 * E17 through the ordinary fault path; the runLaunch catch intercepts it first when a lower rate exists.
 */
internal class ModulatorUnsustainableAtAdmission(
    val rate: com.voxmachinaaudio.player.audio.dsd.DsdRate,
    val sourceRateHz: Int,
    val modulatorLoad: Double,
) : IllegalStateException(
    // No telemetry in the text (it reaches the listener through the humanizer, which keys this class by
    // type first); the load rides the property, the log and the published admission figures.
    "${ErrorCode.MODULATED_STALL_MARKER}: ${rate.displayName} ${ErrorCode.MODULATED_ADMISSION_FLOOR_MARKER}",
)

/**
 * The cold build of a launch's pipeline failed after its claimed prewarm was not adopted (the one foreign-prewarm rule, [releaseForeignPrewarm],
 * raises it for every arm). Typed so [SessionCreationDispatcher.failLaunch] routes it to the ORDINARY
 * cold-path failure (skip card, rejection ladder, SKIPPED) rather than letting a bare fault halt the queue as E07.
 */
internal class PrewarmColdBuildFailed(
    val outcome: com.voxmachinaaudio.player.engine.workflow.PipelineOutcome,
) : IllegalStateException("Session build: cold build after an unadopted prewarm failed ($outcome)")

/**
 * The build arm a launch is about to run, for the foreign-prewarm rule ([isForeignPrewarm]).
 */
internal enum class PrewarmArm {
    /** The DoP and Native DSD-file arms: their payloads are stream payloads; the installer releases any other. */
    DSD_FILE,

    /** The creed's arm: it adopts a [SessionPayload.ModulatedPayload] baked at the wire's rate, and nothing else. */
    MODULATED,

    /** The PCM chain at its head: the integer arm first (which adopts an [SessionPayload.IntegerPayload] under Bit Perfect), the float arm after it. */
    PCM_CHAIN,

    /**
     * The float arm: it adopts a [SessionPayload.FloatPayload] or a [SessionPayload.DsdPcmFloatPayload] and nothing else
     * (a [SessionPayload.DsdJoinPayload] is released by the installer; its DSD source is built cold).
     */
    FLOAT,
}

/**
 * The claimed prewarm payload and the build-time truth that TRAVELS WITH IT (the carriers): its source metadata, its
 * target frames and its file duration. The carriers describe the payload in the payload's OWN domain - a modulated
 * payload's target frames are PACKED DSD transport frames, not PCM output frames - so they are valid for an arm that
 * ADOPTS the payload and for no other.
 */
internal data class ClaimedPrewarm(
    val payload: SessionPayload?,
    val sourceMetadata: SourceMetadata?,
    val targetFrames: Long,
    val fileDurationMs: Long?,
)

/**
 * Whether the claimed [payload] is FOREIGN to [arm]: a payload the arm would not adopt, of a PCM family, built under a fidelity policy (or, for a Modulated
 * payload, at a DSD rate) that is no longer the live one. A prewarm is built by the prewarm lane on its own orchestrator under the policy live at that moment, and a
 * prewarmed StartTrack skips `buildPipeline`, so the ACTIVE orchestrator is probed but unbuilt; a foreign payload
 * therefore needs a cold build. One table, for every arm:
 *
 *  - [PrewarmArm.DSD_FILE]: nothing is foreign here (a stream payload is theirs; the installer releases the rest).
 *  - [PrewarmArm.MODULATED]: an Integer or Float payload, and a Modulated one baked at a rate other than [modulatedTarget]
 *    ([ModulatedPayloadFactory.adoptable]). A DSD-file payload or a decimator payload is not foreign (the creed's
 *    classifier refuses a non-native DSD file upstream).
 *  - [PrewarmArm.PCM_CHAIN]: a Modulated payload always (the integer arm adopts only an Integer payload, the float arm only
 *    a Float or DsdPcm one), a DsdJoin payload always (it carries no pipeline, no arm adopts it), and an Integer payload when [bitPerfect] is false (only Bit Perfect builds the integer arm).
 *    Under Bit Perfect an Integer payload is the integer arm's to adopt or reject on its spec, and a Float payload is
 *    consumable by the chain: neither is foreign, and the sacred three's behaviour is unchanged.
 *  - [PrewarmArm.FLOAT]: an Integer or a Modulated payload (the float arm adopts neither; an Integer payload gets here
 *    only after the integer arm rejected it), and a DsdJoin payload (nothing to adopt).
 */
internal fun isForeignPrewarm(
    payload: SessionPayload?,
    arm: PrewarmArm,
    bitPerfect: Boolean,
    modulatedTarget: com.voxmachinaaudio.player.audio.dsd.DsdRate?,
): Boolean = when (arm) {
    // A DsdJoinPayload carries no pipeline and is adopted by NO arm: it is foreign to the two PCM arms (the
    // dsdSourceActive guard of releaseForeignPrewarm keeps a live DSD source from the orchestrator rebuild, so there
    // the installer releases it), and it takes the DsdPcm payload's rows elsewhere (DSD_FILE: the installer releases it;
    // MODULATED: the creed classifier refuses a non-native DSD file upstream).
    PrewarmArm.DSD_FILE -> false
    PrewarmArm.MODULATED -> payload is SessionPayload.IntegerPayload ||
        payload is SessionPayload.FloatPayload ||
        (payload is SessionPayload.ModulatedPayload && modulatedTarget != null &&
            !ModulatedPayloadFactory.adoptable(payload, modulatedTarget))
    PrewarmArm.PCM_CHAIN -> payload is SessionPayload.ModulatedPayload ||
        payload is SessionPayload.DsdJoinPayload ||
        (payload is SessionPayload.IntegerPayload && !bitPerfect)
    PrewarmArm.FLOAT -> payload is SessionPayload.IntegerPayload || payload is SessionPayload.ModulatedPayload ||
        payload is SessionPayload.DsdJoinPayload
}

/**
 * The ONE foreign-prewarm rule of the dispatcher, run once for every arm
 * before the arm reads anything: when [claimed] holds a payload that is foreign to [arm] ([isForeignPrewarm]), the
 * payload is released (idempotently, so the installer's later release of the same claimed payload is a no-op) and the
 * active orchestrator is built cold ([buildPipeline]), and the claim is REPLACED by an empty one - no payload and NO
 * carriers - so the arm reads the orchestrator's own truth (source metadata, target frames in the source's PCM
 * domain) exactly as a cold StartTrack does. A carrier of a payload the arm did not adopt can never reach a session.
 * Returns [claimed] untouched (the same instance) when nothing is foreign, so an ADOPTED payload keeps its carriers
 * byte-identically.
 *
 * A DSD source being live ([dsdSourceActive]: the float arm's DSD-to-PCM fallback) is left alone: the orchestrator
 * rejects DSD files, so a rebuild would fail a track that has its own path, and the installer releases that payload.
 *
 * A launch that has been superseded ([launchCancelled]: a read of the launch's `openGuard.isCancelled`) releases its
 * payload but this rule SKIPS ITS OWN cold build: `buildPipeline` reads the orchestrator live, and after a supersede
 * that orchestrator may already be the successor's. The empty claim is returned. The rule does not end the launch and
 * the arm runs on; what reports the launch CANCELLED is the dispatch-site consult (`cancelledOrNothing`) and the
 * installer's consults, AFTER the arm has built. The only consults inside the arms are `buildFloat`'s quiet-supersede
 * consults (on its DSD-to-PCM fallback branch) and the integer helper's post-open consult;
 * `buildDop`, `buildNative` and `buildModulated` hold none.
 *
 * Only the CONTEXT's carriers are emptied; see [SessionCreationDispatcher.withoutForeignPrewarm] for why the queue
 * bridge's own prewarm suppliers, which still hold the released payload's values, are lawful.
 *
 * @throws PrewarmColdBuildFailed when the cold build does not come back Ready (the payload is already released).
 */
internal fun releaseForeignPrewarm(
    claimed: ClaimedPrewarm,
    arm: PrewarmArm,
    bitPerfect: Boolean,
    modulatedTarget: com.voxmachinaaudio.player.audio.dsd.DsdRate?,
    dsdSourceActive: Boolean,
    launchCancelled: () -> Boolean,
    buildPipeline: () -> com.voxmachinaaudio.player.engine.workflow.PipelineOutcome,
): ClaimedPrewarm {
    val payload = claimed.payload
    if (payload == null || dsdSourceActive || !isForeignPrewarm(payload, arm, bitPerfect, modulatedTarget)) return claimed
    Log.w(
        "SessionCreationDispatcher",
        "Foreign prewarm: the claimed ${payload::class.simpleName} is not adoptable by the $arm arm " +
            "(built under another fidelity policy or rate) - released; the orchestrator is cold-built and the " +
            "payload's carriers are dropped",
    )
    payload.release()
    if (launchCancelled()) {
        Log.i("SessionCreationDispatcher", "Foreign prewarm released; the launch was superseded - no cold build (the orchestrator may be the successor's)")
        return ClaimedPrewarm(payload = null, sourceMetadata = null, targetFrames = 0L, fileDurationMs = null)
    }
    val rebuilt = buildPipeline()
    if (rebuilt != com.voxmachinaaudio.player.engine.workflow.PipelineOutcome.Ready) {
        // Typed, so failLaunch takes the ordinary cold-path failure route (skip card, ladder, SKIPPED)
        // instead of a bare fault that would halt as E07.
        throw PrewarmColdBuildFailed(rebuilt)
    }
    return ClaimedPrewarm(payload = null, sourceMetadata = null, targetFrames = 0L, fileDurationMs = null)
}

/**
 * The outcome of [SessionCreationDispatcher.maybeOverrideDsdSpecForDsp]: the
 * spec to build (unchanged for a pass-through, rewritten for the float-domain PCM fallback), or the classifier's TYPED
 * refusal of that rewrite, which the caller carries to the listener through the dispatcher's one reason-to-text table.
 */
sealed interface DspOverrideResult {
    data class Spec(val spec: StreamSpec) : DspOverrideResult
    data class Refused(val reason: TrackRejectionReason) : DspOverrideResult
}
