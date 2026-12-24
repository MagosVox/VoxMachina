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

package com.voxmachinaaudio.player.audio.diagnostics

import com.voxmachinaaudio.player.audio.TransportConfig
import com.voxmachinaaudio.player.audio.TransportDiagnostics
import com.voxmachinaaudio.player.audio.dsd.DsdRate
import com.voxmachinaaudio.player.audio.dsd.ModulatedStreamSpec
import com.voxmachinaaudio.player.common.FidelityPolicy
import com.voxmachinaaudio.player.common.SessionClipCounts
import com.voxmachinaaudio.player.common.SessionClipLedger
import com.voxmachinaaudio.player.engine.coordinator.CoordinatorSnapshot
import com.voxmachinaaudio.player.engine.output.OutputPathState
import com.voxmachinaaudio.player.engine.policy.TransformationRequirement
import com.voxmachinaaudio.player.engine.queue.TrackTransitionEvent
import com.voxmachinaaudio.player.engine.session.SessionDiagnostics
import com.voxmachinaaudio.player.engine.workflow.OneFilePlaybackSnapshot
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/**
 * Single publisher for the unified [PlaybackDiagnostics] surface.
 *
 * All consumers — debug, harness, UI — observe [diagnostics].
 * No consumer queries engine internals directly.
 *
 * Three snapshot tiers:
 * - **Static**: settled at session open ([SourceMetadata], [RenderTruth],
 *   [DeviceDiagnostics], [ResamplerConfiguration], [TransportConfig]). Set once, not updated.
 * - **Periodic**: updated every ~100ms during streaming ([TransportDiagnostics],
 *   [PacingDiagnostics]).
 * - **Event-driven**: updated on state transitions ([CoordinatorSnapshot],
 *   [OneFilePlaybackSnapshot]).
 *
 * Law T5: periodic snapshots are assembled as a coherent structure before
 * publication — no partial updates observable by consumers.
 *
 * L8: All updates use StateFlow.update {} for CAS-safe read-modify-write.
 *
 * Sub-charter Law P1, P2, P3, U1.
 */
class EngineDiagnosticsPublisher {

    private companion object {
        private const val TAG = "EngineDiagnosticsPub"
    }

    private val _diagnostics = MutableStateFlow(PlaybackDiagnostics())

    /** The single observable diagnostic surface. */
    val diagnostics: StateFlow<PlaybackDiagnostics> = _diagnostics.asStateFlow()

    private val _trackTransitions = MutableSharedFlow<TrackTransitionEvent>(replay = 1, extraBufferCapacity = 8)

    /**
     * Dedicated SharedFlow for track transition events.
     * Not embedded in [PlaybackDiagnostics]. Sub-charter Law D2.
     */
    val trackTransitions: SharedFlow<TrackTransitionEvent> = _trackTransitions.asSharedFlow()


    /**
     * Set the static tier fields. Called once when the session is assembled.
     * These fields do not change during the session.
     */
    fun setStaticTier(
        source: SourceMetadata?,
        render: RenderTruth?,
        device: DeviceDiagnostics?,
        resamplerConfig: ResamplerConfiguration?,
        transportConfig: TransportConfig?,
        libraryResolution: LibraryResolutionDiagnostics? = null,
    ) {
        _diagnostics.update { it.copy(
            source = source,
            render = render,
            device = device,
            resamplerConfig = resamplerConfig,
            transportConfig = transportConfig,
            // Stored verbatim, INCLUDING null.
            // Overwrites (not OR-s) — previous session's value is not retained
            // when the current request carries no substitution.
            libraryResolution = libraryResolution,
            passageStretch = null,
            // session assembly resolves the start attempt —
            // the tap→sound window is over. Clearing here (not only at
            // SessionTerminated) prevents a stale STARTING from surviving the
            // whole playing session.
            sessionStartPhase = SessionStartPhase.IDLE,
        ) }
    }

    /**
     * Update source metadata at the audible track boundary.
     * Called at Phase B (§TR6(b)) when the active track changes via drain-swap.
     * The render, device, and transport config remain unchanged (same regime) - with ONE
     * exception: a modulated-DSD session, whose per-track modulator facts are republished by
     * [updateModulatedTrackMetadata] instead (see its KDoc for why).
     */
    fun updateSourceMetadata(
        source: SourceMetadata,
        channelTransforms: List<TransformationRequirement>? = null,
        dsdiffChannelOrderWitnessed: Boolean = false,
    ) {
        _diagnostics.update { current ->
            // The second exception to "the render is never republished on same-regime
            // swaps": under Wide the stereo conform is per source (a 1ch, 2ch, 3.0 and 5.1 track share one regime),
            // so the PCM render's channel stages are the CURRENT track's. Published atomically with the source;
            // a non-PCM render, or no stages supplied (any other policy), is left exactly as it was.
            val render = current.render as? RenderTruth.PcmRender
            if (channelTransforms == null || render == null) {
                current.copy(source = source)
            } else {
                current.copy(
                    source = source,
                    render = render.copy(
                        channelTransforms = channelTransforms,
                        // Non-empty stages come only from the Wide conform (QueueEventBridge.wideConformStagesOf): its fixed gain.
                        channelConformFixedGain = channelTransforms.isNotEmpty(),
                        dsdiffChannelOrderWitnessed = dsdiffChannelOrderWitnessed,
                    ),
                )
            }
        }
    }

    /**
     * The modulated exception to "the render is never
     * republished on same-regime swaps". A modulated-to-modulated swap between tracks of differing
     * source rate, depth or family is the SAME regime (the wire facts - DSD rate, channels, packed
     * rate, tier - are track-independent), but the render's source and the modulator's own facts
     * (oversampling chain, headroom, loop order, delay posture) are PER TRACK: they were stamped once
     * at session adoption and would describe track A while B plays. This republishes them at the
     * same audible-boundary instants as [updateSourceMetadata] (Phase B and the T14 cut commit), in
     * ONE atomic update with `source`, so no reader sees B's source beside A's chain.
     *
     * The facts come from [spec], the committed track's own payload spec - already the unit's
     * description for exactly that (source, target) pair - so nothing is re-derived here and the
     * native describe is not called a second time. The wire half, the tier and the domain are left
     * untouched. When the active render is not a [RenderTruth.ModulatedDsdRender] this degrades to
     * [updateSourceMetadata] (a superset of it), never fabricating a render.
     */
    fun updateModulatedTrackMetadata(source: SourceMetadata, spec: ModulatedStreamSpec) {
        _diagnostics.update { current ->
            val render = current.render as? RenderTruth.ModulatedDsdRender
                ?: return@update current.copy(source = source)
            current.copy(
                source = source,
                render = render.copy(
                    source = source,
                    headroomDb = spec.headroomDb,
                    oversampleStage = spec.oversampleLabel,
                    loopOrder = spec.description.loopOrder,
                    leadingDelayTrimmed = spec.description.leadingDelayTrimmed,
                ),
            )
        }
    }

    /**
     * Update resampler configuration after a
     * T14 pacing-thread commit. Called on the engine/bridge thread after T14Result.Success
     * to reflect the new resampler state (active or bypass) without touching the other
     * static-tier fields (source, render, device, transportConfig remain unchanged).
     *
     * also called from the pacing thread via the
     * [com.voxmachinaaudio.player.audio.source.HotSwappableResamplerSource.onFilterModeApplied]
     * callback registered in [com.voxmachinaaudio.player.engine.session.SessionCreationDispatcher]
     * after a filter-mode close+rebuild completes. [kotlinx.coroutines.flow.StateFlow.update] is
     * CAS-safe from any thread; no additional synchronisation required.
     */
    fun updateResamplerConfig(config: ResamplerConfiguration?) {
        _diagnostics.update { it.copy(resamplerConfig = config) }
    }

    /**
     * Phase If — live fidelity recompute seam after DSP hot-swap (per
     * amended `diag.T1` lawful in-session mutation; per new `diag.F5` no
     * UI-side reclassification). Pending full DiagnosticSurface phase.
     *
     * [convolver] is the live room (null: no room): a PCM render states it in the same copy as the fidelity, so one export never pairs
     * a live fidelity with a stale room. Every convolver field of [RenderTruth.PcmRender] (active, IR name, taps, partitions, peak
     * gain dB and Hz, file frames, source rate) is written together, and each is gated on [ConvolverDynamicState.masterEnabled]
     * here: a room that is off (or never built, or failed to build) states no keys and reads `convolverActive=false`, though the
     * dynamic state may still carry the merely-loaded IR. A null [convolver] is no room, the same as off: every room field is
     * written null and `convolverActive=false`.
     */
    fun updateRenderFidelity(fidelity: RenderFidelity, convolver: ConvolverDynamicState?) {
        _diagnostics.update { current ->
            val r = current.render ?: return@update current
            val newRender = when (r) {
                is RenderTruth.PcmRender -> {
                    val room = convolver?.takeIf { it.masterEnabled }
                    r.copy(
                        fidelity = fidelity,
                        convolverActive = room != null,
                        convolverIrName = room?.loadedIrName,
                        convolverIrTaps = room?.activeIrTaps,
                        convolverPartitions = room?.activeIrPartitions,
                        convolverPeakGainDb = room?.activeIrPeakGainDb,
                        convolverPeakGainHz = room?.activeIrPeakGainHz,
                        convolverIrFileFrames = room?.activeIrFileFrames,
                        convolverIrSourceRateHz = room?.loadedIrSourceSampleRateHz,
                    )
                }
                is RenderTruth.DsdRender -> r.copy(fidelity = fidelity)
                // The tier lives on the wire half. This setter applies whatever it is given; the
                // guard is upstream: DspChainManager.recomputeLiveFidelity is a no-op (null) for
                // any pipeline domain but FLOAT32, so ClassificationTruthManager returns before it
                // publishes, and a live recompute never reaches a modulated session. (The DSP
                // stages are refused under its policy in any case.)
                is RenderTruth.ModulatedDsdRender -> r.copy(wire = r.wire.copy(fidelity = fidelity))
            }
            current.copy(render = newRender)
        }
    }

    /**
     * Publish device diagnostics independently of session creation.
     *
     * Called from `UsbConnectionManager.executeOpenConnectionAndScan()` once the
     * descriptor + DSD scanners have completed and the volatile fields are
     * populated. Allows Advanced Diagnostics and override UIs to render
     * capability data before any track plays.
     *
     * Static-tier semantics still apply: the device value should not change
     * during a session. At session creation, [setStaticTier] will refresh
     * this field with a session-accurate version (same VID/PID and
     * capabilities, possibly different `chosenAltSetting`/`regimeSelection`
     * if the session picks a different alt than the scan-time probe).
     */
    fun setDeviceCapabilities(device: DeviceDiagnostics) {
        _diagnostics.update { it.copy(device = device) }
    }

    /**
     * Clear device diagnostics on USB detach.
     *
     * NOT called on session teardown — the device persists across sessions
     * as long as the DAC is connected. Invoked by `UsbConnectionManager.onDeviceDetached`
     * via the `onDeviceCapabilitiesChanged(null)` callback.
     */
    fun clearDeviceCapabilities() {
        _diagnostics.update { it.copy(device = null) }
    }


    /**
     * Update the periodic tier atomically.
     *
     * Law T5: all periodic fields are assembled as a coherent snapshot
     * before publication. No consumer ever sees transport from tick N
     * with pacing from tick N-1.
     */
    fun updatePeriodicTier(
        transport: TransportDiagnostics?,
        pacing: PacingDiagnostics?,
    ) {
        _diagnostics.update { it.copy(
            transport = transport,
            pacing = pacing,
            // G-CLIP: the same publication carries the clip counts (coherent with the transport reading).
            clipCounts = foldClipCounts(transport, it.clipCounts),
        ) }
    }

    // ---- Clip carrier ----

    /** The current session's carrier; null between sessions. Written at session start, cleared at teardown. */
    @Volatile
    private var clipLedger: SessionClipLedger? = null

    /**
     * Hand the publisher the session's ONE clip carrier (reset at session start: a fresh [SessionClipLedger]
     * per session, so the previous session's counts are replaced, never carried). Pass null to detach.
     * Publishes the reading at once; the periodic tier keeps it current, folding in the native
     * volume-control count from the transport reading.
     */
    fun attachClipLedger(ledger: SessionClipLedger?) {
        clipLedger = ledger
        _diagnostics.update { it.copy(clipCounts = foldClipCounts(it.transport, null)) }
    }

    /** DETECTOR fold: ledger sites + the transport's `dvcClampCount`; [fallback] when neither exists. */
    private fun foldClipCounts(transport: TransportDiagnostics?, fallback: SessionClipCounts?): SessionClipCounts? {
        val dvc = transport?.dvcClampCount ?: 0L
        val ledger = clipLedger
        return when {
            ledger != null -> ledger.snapshot(dvc)
            transport != null -> SessionClipCounts(dvcClamps = dvc)
            else -> fallback
        }
    }


    /** Update coordinator snapshot on coordinator state change. */
    fun updateCoordinator(coordinator: CoordinatorSnapshot?) {
        _diagnostics.update { it.copy(coordinator = coordinator) }
    }

    /** Update workflow snapshot on workflow state change. */
    fun updateWorkflow(workflow: OneFilePlaybackSnapshot?) {
        _diagnostics.update { it.copy(workflow = workflow) }
    }

    /**
     * Update the library-resolution diagnostic carrier.
     *
     * Stored verbatim, INCLUDING null. The previous session's value is NOT
     * retained when the current request carries no substitution — overwrites
     * (does not OR). Static tier per `diag.T1`; called from the engine
     * session-build / track-transition seam where the incoming
     * [com.voxmachinaaudio.player.engine.workflow.OneFilePlaybackRequest]
     * is first materialized as the active track.
     */
    fun updateLibraryResolution(libraryResolution: LibraryResolutionDiagnostics?) {
        _diagnostics.update { it.copy(libraryResolution = libraryResolution) }
    }

    /** The crossfade into the track now audible: its stretch, or null when it was not beat-matched. */
    fun updatePassageStretch(passageStretch: CrossfadeStretch?) {
        _diagnostics.update { it.copy(passageStretch = passageStretch) }
    }

    /** Update queue snapshot on queue state change. Sub-charter Law D1. */
    fun updateQueue(queue: QueueSnapshot?) {
        _diagnostics.update { it.copy(queue = queue) }
    }

    /** Update output path state. Derived by OutputPathController (F4). */
    fun updateOutputPath(outputPath: OutputPathState) {
        _diagnostics.update { it.copy(outputPath = outputPath) }
    }

    /** Update EQ diagnostic snapshot with discriminated status. */
    fun updateEq(eq: EqDiagnostics?, status: EqStatus) {
        _diagnostics.update { it.copy(eq = eq, eqStatus = status) }
    }

    /** Update the configured (live) fidelity policy. May differ from session-baked policy. */
    fun updateConfiguredPolicy(policy: FidelityPolicy) {
        _diagnostics.update { it.copy(configuredFidelityPolicy = policy) }
    }

    /**
     * Publish the creed's two engine-held rate facts: the listener's [stored] target rate and
     * the connection-scoped step-down [cap] (null = none). Called by the Engine at every change of
     * either; engine-lifetime state, so [resetSession] leaves it alone.
     */
    fun updateModulatedRates(stored: DsdRate?, cap: DsdRate?) {
        _diagnostics.update { it.copy(modulatedStoredRate = stored, modulatedRateCap = cap) }
    }

    /**
     * Publish the modulator-cost watch's reading. Session-scoped: cleared by
     * [resetSession]. [verdict] is the stable label of the verdict (`ModulatorCostVerdict.label()`).
     */
    fun updateModulatorWatch(
        verdict: String,
        gated: Boolean,
        samples: Int,
        spanNanos: Long,
        busyFraction: Double?,
        decoderShare: Double?,
        overloads: Long,
        clips: Long,
        nonFinite: Long,
    ) {
        _diagnostics.update {
            it.copy(
                modulatorWatch = ModulatorWatchDiagnostics(
                    verdict = verdict,
                    gated = gated,
                    samples = samples,
                    spanMs = spanNanos / 1_000_000L,
                    busyFraction = busyFraction,
                    decoderShare = decoderShare,
                    overloads = overloads,
                    clips = clips,
                    nonFinite = nonFinite,
                ),
            )
        }
    }

    /** Publish the pre-admission witness of a modulated launch's first fill. */
    fun updateModulatorAdmission(admission: ModulatorAdmissionDiagnostics) {
        _diagnostics.update { it.copy(modulatorAdmission = admission) }
    }

    /**
     * Update the Bound Malediction Daemon state (Ward V diagnostic surface).
     *
     * Called from PlaybackService (via PlaybackEngine) whenever the daemon's stateFlow emits.
     * Per `diag.P3`: engine publishes, consumers observe; no parallel state machines.
     * The [DaemonState] (BOUND / DORMANT) is the sole public two-state surface;
     * the daemon's `releasingInFlight` internal guard is not surfaced.
     */
    fun updateDaemonState(state: DaemonState) {
        _diagnostics.update { it.copy(daemonState = state) }
    }

    /**
     * Update the count of SAF roots skipped from the walk because the decode probe found
     * them unreachable (drive disconnected); diag.X1.
     *
     * Called from PlaybackService after each [MountWitnessCoordinator.probeRoots] call,
     * carrying [unreachableRoots.size]. Zero when all roots are reachable.
     *
     * Witnesses "skipped: drive disconnected" distinctly from "skipped: file missing"
     * (the SessionOutcome.SKIPPED skip-card path at PlaybackQueueCoordinator:742).
     *
     * Charter §I.6: called at the service edge; engine diagnostics publisher accepts the
     * primitive count so the engine layer has no dependency on the coordinator or SAF.
     */
    fun updateRootsSkippedUnreachable(count: Int) {
        _diagnostics.update { it.copy(rootsSkippedUnreachable = count) }
    }

    /**
     * append a UAC1
     * [com.voxmachinaaudio.player.engine.session.SetCurWitness] to the
     * teardown-surviving history (bounded at [SET_CUR_WITNESS_HISTORY_MAX], newest LAST).
     * CAS-atomic (Law L8) — the HVC ring's read-modify-write is deliberately NOT the model.
     * Called by the SessionLifecycleManager from the session's terminal snapshot;
     * [resetSession] preserves the field.
     */
    fun recordSetCurWitness(witness: com.voxmachinaaudio.player.engine.session.SetCurWitness) {
        _diagnostics.update {
            it.copy(setCurWitnessHistory = (it.setCurWitnessHistory + witness).takeLast(SET_CUR_WITNESS_HISTORY_MAX))
        }
    }

    /** Emit track transition event on dedicated SharedFlow. Sub-charter Law D2. */
    fun emitTrackTransition(event: TrackTransitionEvent) {
        _trackTransitions.tryEmit(event)
    }

    /**
     * Reset session-scoped fields only. Called on session teardown.
     *
     * Preserves queue, outputPath, coordinator — these are independent of session
     * lifecycle (Law D1: queue state persists across sessions).
     * Preserves trackTransitions SharedFlow (event-driven, unaffected).
     *
     * Preserves `device`: the connected DAC's
     * capabilities outlive any single session. The device field is cleared
     * separately by [clearDeviceCapabilities] when the DAC physically
     * detaches.
     *
     * Preserves `setCurWitnessHistory`: the record
     * of a refused SET_CUR must outlive the session it ended, or the dossier exported
     * after the E06 carries nothing. `pacing.setCurWitness` — the LIVE
     * record — is cleared with `pacing` as before.
     */
    fun resetSession() {
        clipLedger = null
        _diagnostics.update { it.copy(
            source = null,
            render = null,
            resamplerConfig = null,
            transportConfig = null,
            transport = null,
            pacing = null,
            // Library resolution is static-tier and
            // session-scoped. Cleared on teardown alongside the other static
            // fields per `diag.T1`.
            libraryResolution = null,
            passageStretch = null,
            // The watch's reading is session-scoped. The creed's rate facts (engine
            // lifetime) and the last admission witness (the record a refused launch leaves) stay.
            modulatorWatch = null,
            // G-CLIP: the clip counts are session-scoped; the carrier detaches with the session.
            clipCounts = null,
            // session teardown resolves any in-flight start.
            sessionStartPhase = SessionStartPhase.IDLE,
            // teardown ends any open
            // starvation window — STALLED must not survive the session that
            // reported it (belt over the session-finally clear).
            streamStallPhase = StreamStallPhase.NONE,
        ) }
    }

    /**
     * Finer-grained
     * variant for the **T14 / drain-swap (same-regime)** transition path. Nulls
     * `source` and `passageStretch` — leaves `render` untouched.
     *
     * Why `render` stays: the T14 drain-swap path at `QueueEventBridge.kt` Phase B
     * republishes `source` (via [updateSourceMetadata] at the :1252 audible
     * boundary) but (a MODULATED session excepted, below) never republishes `render` because same-regime T14 leaves
     * the rendering pipeline untouched (see [updateSourceMetadata] KDoc above:
     * *"the render, device, and transport config remain unchanged (same
     * regime)"*). Nulling render at the T14 entry would strand the badge
     * permanently because nothing republishes it on the T14 path — only
     * [setStaticTier] (cold-start session assembly) and [updateRenderFidelity]
     * (DSP hot-swap) ever write `render` - with ONE exception: a MODULATED session's per-track
     * facts (headroom, oversample chain, loop order, trim) change with the source, so
     * [updateModulatedTrackMetadata] republishes the modulated `render` at the commit (see the
     * amended [updateSourceMetadata] KDoc). Cross-regime skips fall through to
     * cold-start (which uses the full [clearSourceRenderForTransition] below
     * and is followed by a fresh [setStaticTier] that publishes the new
     * render).
     *
     * Called from QueueEventBridge.executeQueueImmediateCutSwap entry.
     */
    fun clearSourceForTransition() {
        _diagnostics.update { it.copy(source = null, passageStretch = null) }
        android.util.Log.i(TAG, "diag.source cleared for transition (T14)")
    }

    /**
     * null `source` + `render` + `passageStretch` at the start
     * of any track transition so the Pipeline Card / fidelity badge surface goes
     * blank until the new track's [SourceMetadata] / [RenderTruth] publish.
     *
     * Preserves all other fields (`device`, `resamplerConfig`, `transportConfig`,
     * `transport`, `pacing`, `coordinator`, `workflow`, `queue`, `outputPath`,
     * `eq`, `eqStatus`, `configuredFidelityPolicy`, `daemonState`,
     * `libraryResolution`) — these belong to either the device, the session-in-
     * progress, or the queue, not the per-track audio truth.
     *
     * `libraryResolution` is NOT cleared here despite being session-and-track-
     * scoped because `setStaticTier` / `updateLibraryResolution` atomically
     * overwrites it at new-track build time, making a pre-clear redundant.
     *
     * Called from [QueueEventBridge] transition entry points: cold-start
     * (`executeQueueStartTrack`), immediate-cut fall-through to cold-start, and
     * stop-session (`executeQueueStopSession`:
     * a terminal-but-not-detached state where the badge would
     * otherwise pin prior track values indefinitely). The T14 immediate-cut head
     * uses the finer-grained [clearSourceForTransition] above. The pre-existing
     * [resetSession] above stays unchanged for full-teardown semantics.
     *
     * Implements Diagnostic Surface Charter §T1 second-mutation-path amendment:
     * the inter-track transition window is a lawful second mutation path
     * for `source` / `render` static-tier fields, alongside hot-swap-of-in-chain-
     * DSP-stage. P4-consistent: when the value is genuinely absent (transition in
     * flight, new values not yet published), null is the only honest report.
     */
    fun clearSourceRenderForTransition() {
        _diagnostics.update { it.copy(source = null, render = null, passageStretch = null) }
        android.util.Log.i(TAG, "diag.source+render cleared for transition (cold-start / stop)")
    }

    /**
     * Monotonic mark counter for the [markSessionStarting] / [clearSessionStarting]
     * supersession guard. Each mark bumps
     * it and returns the new value as that start attempt's token; a token-carrying
     * clear no-ops unless its token is still the latest mark — see
     * [SessionStartClearGuard.shouldClear] for the pure decision and the exact
     * stale-clear interleave it closes. `@Volatile` Long, not AtomicLong: marks are
     * serialized through `QueueEventBridge.executeQueueStartTrack` entry (one
     * StartTrack dispatch at a time on the dispatch path), so no concurrent
     * increment exists to lose; volatility supplies cross-thread read visibility
     * for the guarded clears arriving from the start coroutine's IO thread.
     */
    @Volatile private var sessionStartLatestMark: Long = 0L

    /**
     * mark a session start attempt in flight.
     *
     * Called tap-synchronously from `QueueEventBridge.executeQueueStartTrack` entry,
     * alongside [clearSourceRenderForTransition] — the same proven channel that
     * blanks the Pipeline Card at transition intent. The transport surface derives
     * its "starting" glow affordance from this field via
     * `PlaybackViewModel.isSessionStarting`.
     *
     * Cleared by [clearSessionStarting] — mark-guarded at every
     * `QueueEvent.SessionTerminated` dispatch (the QueueEventBridge choke point
     * clears with the start coroutine's captured mark and does not clear on a
     * null-mark event; SessionCreationDispatcher's pre-assembly aborts clear at
     * their own sites with a flow-entry mark from [currentSessionStartMark]),
     * unconditionally at stop-session entry,
     * by [setStaticTier] (session assembled), and by [resetSession] / [reset]
     * (teardown). Every start attempt therefore resolves: assembled, terminated,
     * or torn down. A CANCELLED start's LATE terminal dispatch, however, must
     * NOT resolve a NEWER attempt's mark — the mark token plus
     * [clearSessionStarting]'s guard is what closes that clobber (a superseded
     * start's clear finds a newer mark and no-ops, so the new attempt's
     * STARTING survives until its OWN resolution).
     *
     * @return this attempt's mark token — pass it to [clearSessionStarting] at
     *   terminal dispatches that belong to THIS attempt.
     */
    fun markSessionStarting(): Long {
        val token = sessionStartLatestMark + 1
        sessionStartLatestMark = token
        _diagnostics.update { it.copy(sessionStartPhase = SessionStartPhase.STARTING) }
        android.util.Log.i(TAG, "diag.sessionStartPhase = STARTING (StartTrack dispatch, mark=$token)")
        return token
    }

    /**
     * read-only snapshot of the
     * latest issued start mark.
     *
     * For external terminal dispatchers (SessionCreationDispatcher) that do not
     * hold a [markSessionStarting] return value but must attribute a
     * `QueueEvent.SessionTerminated` to the start attempt current at their
     * flow's ENTRY: capture this once at flow entry and pass it to
     * [clearSessionStarting] at the terminal dispatch. If the flow is
     * superseded mid-run (a newer StartTrack marks after the capture), its
     * clear carries a stale mark and no-ops — the newer attempt's STARTING
     * survives. Read-only by contract: marks are issued only by
     * [markSessionStarting]; never feed this value anywhere but
     * [clearSessionStarting].
     */
    fun currentSessionStartMark(): Long = sessionStartLatestMark

    /**
     * resolve the session start attempt. Idempotent.
     * See [markSessionStarting] for the full lifecycle contract.
     *
     * @param markToken The mark token of the start attempt this clear belongs to
     *   ([markSessionStarting]'s return value, or [currentSessionStartMark]
     *   captured at the dispatching flow's entry), or null for an unconditional
     *   clear. Null is reserved for sites that end the start lifecycle
     *   regardless of which attempt is current — stop-session entry and
     *   teardown. Terminal `QueueEvent.SessionTerminated` dispatches must NOT
     *   ride a null clear: a terminal belongs to ONE start attempt and must
     *   carry that attempt's mark so a superseded flow's clear no-ops (
     *   SessionCreationDispatcher's pre-assembly
     *   Guardrail-2 abort riding the bridge choke point's null-clear would
     *   extinguish a NEWER start's STARTING). A token-carrying clear no-ops
     *   when a NEWER mark exists — the stale-terminal-after-cancel guard
     *   ([SessionStartClearGuard.shouldClear]).
     */
    fun clearSessionStarting(markToken: Long? = null) {
        if (!SessionStartClearGuard.shouldClear(markToken, sessionStartLatestMark)) {
            android.util.Log.i(
                TAG,
                "diag.sessionStartPhase clear SUPPRESSED (stale mark=$markToken, latest=$sessionStartLatestMark)",
            )
            return
        }
        _diagnostics.update {
            if (it.sessionStartPhase == SessionStartPhase.IDLE) it
            else it.copy(sessionStartPhase = SessionStartPhase.IDLE)
        }
    }

    /**
     * open the mid-stream stall window.
     *
     * Called from the pacing thread via `PacedStreamingSession.onStreamStallChanged`
     * (wired in `SessionCreationDispatcher.adoptSession`) on EVERY starved
     * iteration, not only the edge. **Level-triggered by design** — the
     * SessionStartClearGuard lesson answered differently: where the start phase
     * needed a mark-token guard (its stale clear raced from another thread and
     * would silence a whole multi-second window), a stale stall clear self-heals
     * within ~1ms because the still-starving pacing loop re-marks on its next
     * iteration. The value guard below keeps re-marks allocation- and
     * emission-free (same instance returned → no StateFlow emission), so the
     * per-iteration call costs a CAS read on an already-starved (silent) loop.
     */
    fun markStreamStalled() {
        val was = _diagnostics.value.streamStallPhase
        _diagnostics.update {
            if (it.streamStallPhase == StreamStallPhase.STALLED) it
            else it.copy(streamStallPhase = StreamStallPhase.STALLED)
        }
        if (was != StreamStallPhase.STALLED) {
            android.util.Log.i(TAG, "diag.streamStallPhase = STALLED (producer starved)")
        }
    }

    /**
     * close the mid-stream stall window.
     *
     * Called from the pacing thread at every recovery / starvation-debt reset
     * site and from the session's terminal `finally` (any exit: completed,
     * cancelled, error), so STALLED cannot latch past the session. Idempotent —
     * the value guard returns the same instance when already NONE (no spurious
     * emission). No mark-token guard needed: see [markStreamStalled] for why
     * the level-triggered mark makes the stale-clear interleave self-healing.
     */
    fun clearStreamStalled() {
        val was = _diagnostics.value.streamStallPhase
        _diagnostics.update {
            if (it.streamStallPhase == StreamStallPhase.NONE) it
            else it.copy(streamStallPhase = StreamStallPhase.NONE)
        }
        if (was != StreamStallPhase.NONE) {
            android.util.Log.i(TAG, "diag.streamStallPhase = NONE (producer recovered / window closed)")
        }
    }

    /**
     * Reset ALL fields. Called on engine shutdown only.
     */
    fun reset() {
        _diagnostics.value = PlaybackDiagnostics()
    }
}

/**
 * Pure decision core for [EngineDiagnosticsPublisher.clearSessionStarting]'s
 * supersession guard.
 *
 * The interleave this closes: start A marks STARTING (mark N); a new StartTrack
 * supersedes it (`queueStartTrackJob?.cancel()` + mark N+1); A's already-running
 * coroutine has no suspension point between the cancel and its terminal
 * `QueueEvent.SessionTerminated` dispatch (e.g. the no-spec branch), so its
 * clear lands AFTER the new mark — and an unguarded clear would extinguish the
 * NEW attempt's STARTING, blanking the transport's starting affordance for the
 * whole network open. With the guard, A's clear carries mark N, sees latest ==
 * N+1, and no-ops; the new attempt's own resolution (assembly, terminal, or
 * teardown) still clears normally.
 *
 * Side-effect-free and directly instantiable — pinned by
 * `SessionStartPhasePublisherTest` (stale clear after newer mark = no-op;
 * matching clear = clears; null token = unconditional).
 */
internal object SessionStartClearGuard {
    /**
     * @param clearToken The clearing site's mark token, or null for an
     *   unconditional clear.
     * @param latestMark The publisher's latest issued mark.
     * @return true when the clear may proceed: no token (unconditional), or the
     *   token IS the latest mark (no newer start attempt has marked since).
     */
    fun shouldClear(clearToken: Long?, latestMark: Long): Boolean =
        clearToken == null || clearToken == latestMark

    /**
     * Choke-point rule: whether a
     * `QueueEvent.SessionTerminated` flowing through
     * `QueueEventBridge.dispatchQueueEvent` clears the starting phase there at
     * all. Only a mark-carrying terminal clears at the choke point — a
     * null-mark terminal belongs to an external dispatcher whose clear
     * responsibility lives at ITS OWN site (SessionCreationDispatcher's
     * flow-entry-mark clear) or does not exist (SessionLifecycleManager's
     * post-assembly terminal, whose attempt
     * [EngineDiagnosticsPublisher.setStaticTier] already resolved). Before
     * this rule the choke point's null path cleared UNCONDITIONALLY — the
     * exact hole a superseded SessionCreationDispatcher Guardrail-2 abort
     * fell through to extinguish a newer start's STARTING.
     */
    fun terminalClearsAtChokePoint(startMark: Long?): Boolean = startMark != null
}
