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

/**
 * Periodic pacing truth from the session loop.
 *
 * Replaces the pacing fields currently embedded in SessionDiagnostics.
 * SessionDiagnostics remains for session-terminal summary use.
 * PacingDiagnostics is the live periodic surface.
 */
data class PacingDiagnostics(
    val framesEmitted: Long,
    val targetFrames: Long,
    val elapsedMs: Long,
    val framesPerChunk: Int,
    val driftNs: Long,
    val peakDriftNs: Long,
    /** Peak positive drift observed during the session, in nanoseconds. */
    val peakPositiveDriftNs: Long,
    /** Positive-drift excursions over 250µs. Scheduler-pressure indicator, not symmetric jitter. */
    val positiveDriftOver250usCount: Long,
    /** Positive-drift excursions over 500µs. Scheduler-pressure indicator, not symmetric jitter. */
    val positiveDriftOver500usCount: Long,
    /** Positive-drift excursions over 1ms. Scheduler-pressure indicator, not symmetric jitter. */
    val positiveDriftOver1msCount: Long,
    /** Positive-drift excursions over 2ms. Scheduler-pressure indicator, not symmetric jitter. */
    val positiveDriftOver2msCount: Long,
    val lateChunkCount: Long,
    val emptyReadCount: Long,
    val firstFrameArrivalMs: Long?,
    val preRollFrames: Long,
    val sessionThreadPriority: Int,
    /** kernel-granted nice value of the native USB
     *  worker thread after cross-thread elevation attempt. -19 = succeeded; 0 = default. */
    val sessionWorkerNicePriority: Int = Int.MIN_VALUE,
    /** wall-clock ms in native readiness CV wait.
     *  ~0 = prompt; ~500 = timeout ceiling. -1L = sentinel (non-USB or pre-open error). */
    val workerTidHandshakeWaitMs: Long = -1L,
    val wakeLockHeld: Boolean,
    /** Kotlin-side SET_CUR control transfer result. */
    val setCurSucceeded: Boolean = false,
    /** Raw controlTransfer return code. Positive = bytes transferred, negative = errno. */
    val setCurResultCode: Int = 0,
    /** Clock rate read back via GET_CUR after SET_CUR, in Hz. Null if unsupported or skipped. */
    val clockReadbackRateHz: Int? = null,
    /** Whether readback matched the requested rate. Null if readback unsupported/skipped. */
    val clockReadbackMatch: Boolean? = null,
    /** CS_CLOCK_VALID_CONTROL poll result after SET_CUR + readback. */
    val clockValidPollResult: com.voxmachinaaudio.player.engine.session.ClockValidPollResult =
        com.voxmachinaaudio.player.engine.session.ClockValidPollResult.UNSUPPORTED,
    /** Wall-clock ms spent polling clock lock status. */
    val clockValidPollElapsedMs: Long = 0,
    /** Proof state derived from session evidence. */
    val clockProofState: com.voxmachinaaudio.player.engine.regime.RateSwitchState =
        com.voxmachinaaudio.player.engine.regime.RateSwitchState.UNPROVEN,
    /** Evidence that produced the proof state. */
    val clockProofEvidence: com.voxmachinaaudio.player.engine.regime.ClockProofEvidence =
        com.voxmachinaaudio.player.engine.regime.ClockProofEvidence.NONE,
    /** Rate switch outcome for this session. Per-session truth. */
    val rateSwitchOutcome: com.voxmachinaaudio.player.engine.regime.RateSwitchOutcome =
        com.voxmachinaaudio.player.engine.regime.RateSwitchOutcome.BASELINE,
    /** Whether a provisional SET_CUR was attempted before session assembly. */
    val provisionalSetCurAttempted: Boolean = false,
    /** Whether the provisional SET_CUR was accepted (control transfer >= 0). */
    val provisionalSetCurAccepted: Boolean = false,
    /** Rate requested by the provisional SET_CUR (0 if not attempted). */
    val provisionalRequestedRateHz: Int = 0,
    /** Number of SET_CUR(CS_CLOCK_SELECTOR_CONTROL) transfers attempted this session. */
    val selectorControlsIssued: Int = 0,
    /** Number of SET_CUR(CS_CLOCK_SELECTOR_CONTROL) transfers that returned an error. */
    val selectorControlsFailed: Int = 0,
    /**
     * rate (Hz) the UAC1 post-`sink.open()` endpoint
     * SET_CUR proceeded at (USB Audio 1.0 §5.2.3.2.3.1). 0 when no SET_CUR was issued
     * (D0-clear endpoints or UAC2 sessions) and 0 on a REFUSED witness. The UI rate-switch
     * row reads this for the [com.voxmachinaaudio.player.engine.regime.RateSwitchOutcome.UAC1_SWITCHED]
     * label; the exporter emits it on the [CLOCK] axis.
     */
    val uac1RateSwitchAcceptedHz: Int = 0,
    /**
     * The UAC1 SetCurWitness record, relayed from
     * [com.voxmachinaaudio.player.engine.session.SessionDiagnostics.setCurWitness].
     * Null on a UAC2 or D0-clear session. Admitted to the diag.X1 bounded set: the exporter emits every sub-field `(null)` when absent, the
     * Advanced Diagnostics CLOCK section renders one classified "Rate Witness" line when
     * present. The record, not `clockProofEvidence`, carries UNVERIFIED_ACCEPT.
     */
    val setCurWitness: com.voxmachinaaudio.player.engine.session.SetCurWitness? = null,
    /** Pipeline depth in frames for ADAPTIVE position correction.
     *  Reservoir fill + in-flight, converted to frames. 0 for INLINE. */
    val pipelineDepthFrames: Long = 0,
    /** Track-relative position: framesEmitted - trackOffsetFrames. §PS6 position duality. */
    val trackPositionFrames: Long = framesEmitted,
    /** Current track duration in output-domain frames. §PS7 engine truth. */
    val trackDurationFrames: Long = targetFrames,
    /**
     * §SC1: Deployed truth. Computed once here — no consumer performs its own subtraction. Clamped at the known duration:
     * the room's decay plays out past the last content frame (D1), and the published position never runs past the track.
     * The frame accounting ([framesEmitted], [trackPositionFrames]) is not clamped.
     */
    val trackDeployedFrames: Long = (trackPositionFrames - pipelineDepthFrames).coerceAtLeast(0)
        .let { if (trackDurationFrames > 0) minOf(it, trackDurationFrames) else it },
    /**
     * Symptom 2 v4 — track-generation coherence token (snapshot-captured via
     * `SessionDiagnostics.trackGenerationAtSnapshot`). Publication consumers
     * compare this against `QueueSnapshot.currentGeneration` on each emission to
     * prove the (queue, pacing) pair is from the same track epoch. Mismatch →
     * pacing is stale; position/duration should not be trusted. Level-triggered
     * coherence, replaces v3's edge-triggered URI-change reset logic.
     */
    val trackGeneration: Long = 0L,
    /** §SC2: Transport strategy settled at sink open. Never inferred from depth. */
    val isReservoirStrategy: Boolean = false,
    /** Sealed Witness: pipeline integrity digest. Live periodic surface (diag.T2).
     *  Null for non-bit-perfect sessions. */
    val integrity: IntegrityDigest? = null,
    /** Applied RG gain in dB.
     *  ReplayGain-SPECIFIC — unchanged by the digital-sink normalization gain. Kept for the
     *  [com.voxmachinaaudio.player.ui.screens.AdvancedDiagnosticsScreen] RG-only
     *  diagnostics row, which reads this field directly and must not silently
     *  change meaning. See [normalizationDb] for the source-aware DIGITAL pipeline-card
     *  projection.
     *
     *  **Invariant:** non-null iff [NormalizationSource.REPLAYGAIN] is
     *  the currently active `normalizationSource` AND it contributes non-unity gain,
     *  on EITHER sink ([com.voxmachinaaudio.player.engine.gain.RgSink.DIGITAL] or
     *  [com.voxmachinaaudio.player.engine.gain.RgSink.HARDWARE] — see [rgSink] for
     *  which). Source-gated at the [com.voxmachinaaudio.player.engine.session
     *  .SessionLifecycleManager] projection site against the RAW live
     *  `GainController.normalizationSource`, not the DIGITAL-gated
     *  `activeDigitalNormalization`. */
    val replayGainDb: Float? = null,
    /**
     * The DIGITAL-sink normalization gain in dB, selected by
     * [normalizationSource] — mirrors the HARDWARE accessors' ([com.voxmachinaaudio.player.engine.PlaybackEngine.normalizationGainDbForHvc],
     * [com.voxmachinaaudio.player.engine.PlaybackEngine.heardNormalizationGainDbForHvc]) source-select shape but projects the DIGITAL (PCM-scalar) arm instead of the
     * HARDWARE (SET_CUR) arm. `null` when no source is active on DIGITAL (source is
     * NONE, or the session has no active normalization). Additive sibling of
     * [replayGainDb] — does not replace it.
     */
    val normalizationDb: Float? = null,
    /**
     * The [com.voxmachinaaudio.player.engine.gain.NormalizationSource]
     * active when [normalizationDb] was captured. Null exactly when [normalizationDb]
     * is null (mutually consistent pair). Lets the pipeline card pick the
     * stage title ("REPLAY GAIN" vs "LOUDNESS") without re-deriving source state.
     */
    val normalizationSource: com.voxmachinaaudio.player.engine.gain.NormalizationSource? = null,
    /**
     * The [NormalizationSource.LOUDNESS] gain in dB,
     * sink-agnostic (mirrors [replayGainDb]'s shape, not [normalizationDb]'s DIGITAL-only
     * gate) — periodic-tier (T2) snapshot copy, NOT the live
     * [com.voxmachinaaudio.player.engine.PlaybackEngine.rgSinkFlow] — do not use for
     * live-collection needs.
     *
     * **Invariant:** non-null iff [NormalizationSource.LOUDNESS] is
     * the currently active `normalizationSource` AND it contributes non-unity gain, on
     * EITHER sink (see [rgSink] for which). Source-gated at the SLM projection site
     * against the RAW live `GainController.normalizationSource`: the field is not merely
     * "unity-gated," it is
     * gated on the feature actually being the active selection, so a HARDWARE-sink
     * selection renders correctly and a stale cross-source value can never leak into
     * this field once the source switches away.
     */
    val loudnessDb: Float? = null,
    /**
     * what held [loudnessDb] below the normaliser's want, read with it (the same displayed
     * state, one derivation): [com.voxmachinaaudio.player.engine.gain.NormalizationLimit.NO_PEAK] (no valid peak, DIGITAL),
     * `PEAK_CEILING` (held at the file's peak, DIGITAL), `HARDWARE_BOUND` (held at the hardware maximum), or `NONE`. Null exactly
     * when [loudnessDb] is null. [loudnessDb] is the level APPLIED, after the give-back credit and the sink's limit.
     */
    val loudnessLimit: com.voxmachinaaudio.player.engine.gain.NormalizationLimit? = null,
    /**
     * The share of BassPrint's level cost the normaliser actually returned, in dB (zero when
     * nothing flows or the sink's limit took it). Non-null while the [NormalizationSource.LOUDNESS] source is the displayed one
     * (so BassPrint's readout can state the level actually applied), null otherwise.
     */
    val loudnessReturnedDb: Float? = null,
    /**
     * The sink ([com.voxmachinaaudio.player.engine.gain.RgSink])
     * carrying normalization at capture time, regardless of which [NormalizationSource]
     * is active — periodic-tier (T2) snapshot copy, NOT the live
     * [com.voxmachinaaudio.player.engine.PlaybackEngine.rgSinkFlow] — do not use for
     * live-collection needs.
     */
    val rgSink: com.voxmachinaaudio.player.engine.gain.RgSink = com.voxmachinaaudio.player.engine.gain.RgSink.DISABLED,
    /**
     * The tempered resolution shown for what is heard, with the notch it was
     * resolved at, captured per tick beside [normalizationDb]. Null before any publication and on the heretical path
     * (a heretical stage truth rides the session's own diagnostics snapshot). The surface derives the heard-track line, the Pipeline Card row and the "applying" signal
     * from it, per tick; nothing is latched.
     */
    val temperedDisplay: com.voxmachinaaudio.player.data.loudness.TemperedDisplay? = null,
    /**
     * The playing session's source is a DSD file (native, DoP or decimated), captured with [temperedDisplay]. The
     * "applying" signal is masked to it: only a DSD source rebuilds its regime on a release (§5.6 item 3).
     */
    val temperedSourceIsDsd: Boolean = false,
)
