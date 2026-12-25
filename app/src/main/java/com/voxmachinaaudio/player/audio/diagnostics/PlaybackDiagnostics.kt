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
import com.voxmachinaaudio.player.common.FidelityPolicy
import com.voxmachinaaudio.player.common.PipelineDiagnostics
import com.voxmachinaaudio.player.engine.coordinator.CoordinatorSnapshot
import com.voxmachinaaudio.player.engine.output.OutputPathState
import com.voxmachinaaudio.player.engine.workflow.OneFilePlaybackSnapshot

/**
 * A beat-matched crossfade's figures: [stretch] output frames per held frame (s) and the [heldFrames] of the outgoing
 * track it consumed (h), in output frames.
 */
data class CrossfadeStretch(val stretch: Double, val heldFrames: Int)

/**
 * The single observable diagnostic surface of the engine.
 *
 * All consumers — debug, harness, UI — observe this structure.
 * No consumer queries engine internals directly.
 *
 * Null fields indicate that tier is not yet populated:
 *   source/render/device: null before session open
 *   transport/pacing/decoder: null before streaming begins
 *   coordinator/workflow: populated from first coordinator event
 *
 * Sub-charter Law U1, P2, P3.
 */
data class PlaybackDiagnostics(
    val source: SourceMetadata? = null,
    val render: RenderTruth? = null,
    val device: DeviceDiagnostics? = null,
    val resamplerConfig: ResamplerConfiguration? = null,
    /** Static transport configuration — settled at session assembly. Law T4. */
    val transportConfig: TransportConfig? = null,

    val transport: TransportDiagnostics? = null,
    val pacing: PacingDiagnostics? = null,

    val coordinator: CoordinatorSnapshot? = null,
    val workflow: OneFilePlaybackSnapshot? = null,
    /** Queue state snapshot. Sub-charter Law D1. */
    val queue: QueueSnapshot? = null,

    /** Current output path state. Derived from CoordinatorSnapshot by OutputPathController (F4). */
    val outputPath: OutputPathState? = null,

    /** EQ diagnostic snapshot. Null when EQ is not actively processing. See [eqStatus] for reason. */
    val eq: EqDiagnostics? = null,
    /** Why EQ is inactive. Distinguishes flat, disabled, and absent. */
    val eqStatus: EqStatus = EqStatus.ABSENT,

    /** Live fidelity policy — may differ from session-baked policy if changed mid-session. */
    val configuredFidelityPolicy: FidelityPolicy? = null,

    // --- DSD Modulated: the typed voice. Not render truth: a
    // field beside the policy, engine-held state and the watch's readings. ---
    /** The listener's stored creed target rate. Never lowered by the Engine; null while the store is UNSET
     *  (the derivation resolves it to the DAC's lowest rate) and before the first publication. */
    val modulatedStoredRate: DsdRate? = null,
    /**
     * The Engine-held, connection-scoped step-down cap on the creed's target rate, or null when none
     * is set. The effective rate is the lower of [modulatedStoredRate] and this, on the DAC's own rates (see
     * `effectiveModulatedRate`); the picker's confession reads this published state.
     */
    val modulatedRateCap: DsdRate? = null,
    /** The modulator-cost watch's last reading (session-scoped), or null outside a modulated session. */
    val modulatorWatch: ModulatorWatchDiagnostics? = null,
    /** The last modulated launch's first-fill witness; survives [EngineDiagnosticsPublisher.resetSession]. */
    val modulatorAdmission: ModulatorAdmissionDiagnostics? = null,

    /**
     * Current state of the Bound Malediction Daemon. DORMANT when the daemon is not
     * running (no USB grant, not audibly playing, kill-switch off, or daemon has not yet
     * been created). BOUND when the daemon holds a live AudioTrack anchor.
     *
     * Published through [PlaybackDiagnostics] per `diag.P3` ("engine publishes, consumers
     * observe; no parallel state machines"). Updated by [EngineDiagnosticsPublisher.updateDaemonState]
     * which is called from PlaybackService whenever the daemon's stateFlow emits.
     * Ward V two-state surface.
     */
    val daemonState: DaemonState = DaemonState.DORMANT,

    // --- Library resolution ---
    /**
     * Diagnostic carrier for graceful-fallback library resolution. Populated
     * when the ViewModel-layer resolver substituted a dead canonical with a
     * surviving sibling from the same logical group; null otherwise.
     *
     * **Static tier** per `diag.T1` — settled at session build, mutates only
     * via session rebuild. Stored verbatim INCLUDING null: the engine
     * overwrites (does not OR) this field at session-build time, so a
     * non-substituted track following a substituted track publishes null.
     *
     * Sub-charter Law `diag.U1` (top-level field set extension).
     */
    val libraryResolution: LibraryResolutionDiagnostics? = null,

    // --- Beat-matched crossfade (diag.X1) ---
    /**
     * The stretch of the crossfade into the playing track, null when that transition was not beat-matched. Set at the
     * audible boundary, or for a beat-matched skip when its mix starts with the match; cleared by a skip without a
     * match, a cold start, a stop and a session reset.
     */
    val passageStretch: CrossfadeStretch? = null,

    // --- Library availability (diag.X1) ---
    /**
     * Number of SAF library roots currently skipped from the walk because the decode probe
     * found them unreachable (drive disconnected). Contributes to the distinguishing diagnostic
     * between "skipped: drive disconnected" and "skipped: file missing."
     *
     * Zero when all roots are reachable or the coordinator is not yet initialized.
     * Non-zero indicates one or more physically-removed SAF drives are held in the library
     * grant list. Their rows remain cached (LR4 — hide ≠ delete) and are withheld from
     * both the walk and the browse/shuffle feed until the drive reconnects.
     *
     * **Witnessable in diagnostic export** per `diag.X1`.
     * Distinguishes "skipped: drive disconnected" (rootsSkippedUnreachable > 0) from
     * "skipped: file missing" (the existing SessionOutcome.SKIPPED / Excision skip-card
     * at PlaybackQueueCoordinator:742-748, which fires during playback on a present-but-
     * missing file).
     *
     * diag.X1.
     */
    val rootsSkippedUnreachable: Int = 0,

    // --- Session-start phase ---
    /**
     * Typed session-starting truth for the tap→sound window.
     *
     * [SessionStartPhase.STARTING] from the instant a cold-start `StartTrack`
     * dispatches (tap-synchronous, alongside the source/render
     * clear) until the start attempt resolves — session assembled
     * ([EngineDiagnosticsPublisher.setStaticTier]) or terminally failed /
     * stopped ([EngineDiagnosticsPublisher.clearSessionStarting] at every
     * `QueueEvent.SessionTerminated` dispatch and at stop-session entry).
     *
     * Before this field existed, NOTHING was published between tap and
     * `TransportState.Playing`: `OneFilePlaybackState.PROBING` /
     * `BUILDING_PIPELINE` are FSM-internal and never reach a UI surface, so
     * the transport rendered PlayArrow (= stopped) for the whole network open
     * (up to several seconds against a slow DLNA server). This field is the
     * honest report: "a start is in flight."
     *
     * Both arms publish it — the local-file window carries the Engine's blind
     * dwell budget: roughly
     * 260–310 ms depending on path (a cold tap vs. a cross-regime tap/skip or
     * regime-break auto-advance — not subslot-dependent since the
     * pre-open settle is flat), zero on a same-regime cut or drain-swap; the network
     * window is the cure target.
     *
     * Sub-charter Law `diag.U1` (top-level field set extension).
     */
    val sessionStartPhase: SessionStartPhase = SessionStartPhase.IDLE,

    // --- Mid-stream stall ---
    /**
     * Typed mid-play starvation truth for the producer-starved window.
     *
     * [StreamStallPhase.STALLED] while the pacing loop is reading zero frames
     * from the decode ring (the starved-iteration branches in
     * [com.voxmachinaaudio.player.engine.session.PacedStreamingSession]) —
     * position frozen, silence (or reservoir tail) on the wire. Cleared the
     * instant a read produces frames again, at every starvation-debt reset
     * (seek, pause-resume, drain-swap), at Phase-1 emission exit, and
     * unconditionally by the session's terminal `finally`
     * (via the session's `onStreamStallChanged` callback) plus
     * [EngineDiagnosticsPublisher.resetSession] — STALLED cannot latch.
     *
     * Before this field existed, a mid-play network stall was invisible until
     * the 5s starvation fuse killed the session: silence, frozen position,
     * then an error card. This field is the honest mid-window report: "the
     * source has stopped feeding; the Engine is holding."
     *
     * Both arms publish it — a local-file starvation long enough to render a
     * frame of the affordance is itself worth witnessing; the network stall is
     * the cure target.
     *
     * Sub-charter Law `diag.U1` (top-level field set extension).
     */
    val streamStallPhase: StreamStallPhase = StreamStallPhase.NONE,

    // --- SET_CUR witness history ---
    /**
     * The last [SET_CUR_WITNESS_HISTORY_MAX] UAC1 [com.voxmachinaaudio.player.engine.session.SetCurWitness]
     * records, one per D0-set session open, newest LAST.
     *
     * NOT session-scoped: [EngineDiagnosticsPublisher.resetSession] PRESERVES it (as it
     * preserves `device` and `rootsSkippedUnreachable`), so a dossier exported after an E06
     * has ended the session still carries the refused session's record — the live record
     * (`pacing.setCurWitness`) is cleared with its session, and the exporter emits no Coordinator
     * error list. Appended by the SessionLifecycleManager from the session's TERMINAL
     * snapshot (`StreamingSession.snapshots.value`), never from the periodic collector,
     * which drops snapshots once teardown begins. Event tier (`diag.T3`), process-lifetime:
     * never cleared by the session lifecycle (only `EngineDiagnosticsPublisher.reset()`
     * clears it, and it has no production caller today, so the history ends with the
     * process) — the HVC SET_CUR ring precedent; a
     * cross-device history is what a bench reads.
     *
     * Exported as `[SETCUR_WITNESS_HISTORY]`. Sub-charter Law `diag.U1` (top-level field
     * set extension).
     */
    val setCurWitnessHistory: List<com.voxmachinaaudio.player.engine.session.SetCurWitness> = emptyList(),

    // --- Clip counts ---
    /**
     * The ONE per-session clip carrier, with a per-site breakdown (`dvcClamps`, `headroomClamps`,
     * `packerClamps`, `hereticalPackerClamps`, `hereticalSourceClamps`, `total`). Count-only: a DETECTOR on
     * clamps that already existed; it adds no limiter, no level change and no output-bit change, and a
     * nonzero count is a confession, not a tier -- it does NOT move `LOSSLESS_PROCESSING` and does NOT enter
     * the `diag.F2` aggregation. The count definition lives on
     * [com.voxmachinaaudio.player.common.SessionClipLedger].
     *
     * Session-scoped: reset at session start (the publisher is handed a fresh ledger) and cleared by
     * [EngineDiagnosticsPublisher.resetSession]. Null before any session publishes. The native
     * volume-control count is folded in at the periodic publication from `transport.dvcClampCount`.
     * Sub-charter Law `diag.U1` (top-level field set extension).
     */
    val clipCounts: com.voxmachinaaudio.player.common.SessionClipCounts? = null,
) : PipelineDiagnostics

/** Bound of [PlaybackDiagnostics.setCurWitnessHistory] (records, not lines — each carries up to ~20 reads). */
const val SET_CUR_WITNESS_HISTORY_MAX: Int = 8

/**
 * Two-state session-start surface.
 *
 * Deliberately NOT derived from `OneFilePlaybackState` (PROBING / BUILDING_PIPELINE):
 * those are workflow-FSM internals that do not exist yet at tap time on the
 * cold-start path (the orchestrator is constructed mid-coroutine), and the DSD
 * StreamPayload path skips the orchestrator entirely. This is a queue-dispatch-level
 * truth, published from the same tap-synchronous site as the source/render clear.
 */
enum class SessionStartPhase {
    /** No start attempt in flight. */
    IDLE,
    /** A `StartTrack` has dispatched and has not yet resolved (assembled or terminal). */
    STARTING,
}

/**
 * Two-state mid-stream stall surface.
 *
 * Mirrors [SessionStartPhase]'s two-value shape. Deliberately NOT derived from
 * transport or workflow state: the starvation edge lives on the pacing thread
 * ([com.voxmachinaaudio.player.engine.session.PacedStreamingSession]'s
 * `AssembleResult.Starved` / DoP empty-read branches), which is the only place
 * that knows the ring produced zero frames. Published through the session's
 * `onStreamStallChanged` callback → [EngineDiagnosticsPublisher.markStreamStalled]
 * / [EngineDiagnosticsPublisher.clearStreamStalled] (`diag.P3` — engine
 * publishes, consumers observe; no parallel state machines).
 */
enum class StreamStallPhase {
    /** The source is feeding — no starvation window open. */
    NONE,
    /** The pacing loop is starved: zero frames from the ring, position frozen. */
    STALLED,
}

/**
 * Two-state diagnostic surface for the Bound Malediction Daemon (Ward V).
 *
 * Defined here in the `audio/diagnostics` (engine) layer so [PlaybackDiagnostics]
 * has no upward dependency on `service/scheduler`. [PlaybackEngine] accepts only
 * this engine-layer type in [PlaybackEngine.updateDaemonState]; the service-layer
 * `BoundMaledictionDaemon.State` is mapped to [DaemonState] in `PlaybackService`
 * (the service edge) before the call, preserving `charter.§I.6`
 * ("Android belongs at the edge — engine never imports from service").
 *
 * Charter `PE1` — `charter.§I.6` ("Android belongs at the edge").
 */
public enum class DaemonState {
    /** The daemon holds a live silent AudioTrack anchor. */
    BOUND,
    /** The daemon is dormant — bound to the machine spirit's will but not yet awakened. No AudioTrack anchor held. */
    DORMANT,
}

/**
 * Five-state EQ doctrine. Resolves all EQ activity ambiguities.
 *
 * ABSENT and DISABLED route to non-EQ float path. FLAT routes to non-EQ float path
 * (processor not instantiated — config is a no-op). GAIN_STAGING_ONLY and ACTIVE
 * require EQ processor instantiation.
 *
 * The safety-net headroom for ABSENT/DISABLED/FLAT sessions is reported via
 * [RenderTruth.effectivePreGainDb], not EQ diagnostics.
 */
enum class EqStatus {
    /** EQ processor is active and at least one band alters the signal (an enabled high-pass or low-pass band, whatever its gain, or a peak or shelf at non-zero gain). */
    ACTIVE,
    /**
     * EQ enabled, no band alters the signal (every band disabled, or a peak or shelf at zero gain; no enabled high-pass or low-pass), preamp == 0, headroom == default.
     * Config is effectively a no-op. Processor not instantiated.
     * Distinct from ABSENT (user could change settings, transport allows EQ)
     * and from DISABLED (user hasn't toggled off, config just happens to be a no-op).
     */
    FLAT,
    /**
     * EQ enabled, bands flat, but preamp or headroom is non-default.
     * Processor instantiated for gain staging only — no band alters the signal.
     * Applies only when the EQ path is actually instantiated.
     */
    GAIN_STAGING_ONLY,
    /** EQ is explicitly disabled by the user. Could enable it. Processor not instantiated. */
    DISABLED,
    /**
     * EQ not instantiated. Transport or policy prevents it (BIT_PERFECT,
     * DSD Native, DoP, Integer Passthrough). User cannot enable it.
     */
    ABSENT,
}

/**
 * EQ diagnostic snapshot. Law D1: fields named for meaning.
 * Published when EQ is active (ACTIVE or GAIN_STAGING_ONLY).
 */
data class EqDiagnostics(
    val mode: com.voxmachinaaudio.player.engine.dsp.EqMode,
    val bandCount: Int,
    val activeBandCount: Int,
    val peakGainDb: Float,
    /** Lowest frequency among bands with maximum gain (tiebreak). */
    val peakGainFrequencyHz: Float,
    val autoAttenuationDb: Float,
    /** User preamp setting in dB. */
    val preampDb: Float = 0f,
    /** User headroom policy in dB. */
    val userHeadroomDb: Float = com.voxmachinaaudio.player.engine.dsp.EqConfiguration.DEFAULT_HEADROOM_DB,
    /** Net pre-EQ gain: preamp + userHeadroom + autoAttenuation (the tempered stage's `H_t` is not pre-EQ gain: arch.DSP.1(d)). */
    val effectivePreGainDb: Float = 0f,
)
