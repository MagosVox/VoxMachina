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

import com.voxmachinaaudio.player.audio.PayloadFormat
import com.voxmachinaaudio.player.audio.source.PipelineDomain
import com.voxmachinaaudio.player.audio.transform.ResampleMode
import com.voxmachinaaudio.player.audio.transform.ResamplerFilterMode
import com.voxmachinaaudio.player.engine.policy.TransformationRequirement
import com.voxmachinaaudio.player.audio.device.DsdTransportOverride
import com.voxmachinaaudio.player.engine.dsp.CrossfeedPreset
import com.voxmachinaaudio.player.engine.dsp.CrossfeedVoicing
import com.voxmachinaaudio.player.common.FidelityPolicy

/**
 * **Structural Truth** — the structural sub-tier of the diagnostic Static
 * tier (amended `diag.T1`).
 *
 * Fields are fixed for the session unless updated by a formally lawful
 * session mutation path declared by the engine architecture (today: hot-swap
 * of an in-chain DSP stage, which is a transactional commit performed under
 * engine lock — not an ad-hoc mutation). Constructed by SessionFactory at
 * session-build time and held inside [ClassificationInputSnapshot] for the
 * lifetime of the session.
 *
 * The fidelity computer reads structural inputs (dspChain, fidelityPolicy,
 * dvcEnabled) from this type per amended `diag.F1` and `diag.F2`. Stages
 * absent from [dspChain] do not contribute to the fidelity tier regardless
 * of their dynamic state (per new `diag.F4` Stage Applicability).
 *
 * Introduced in Phase Ia of the Constitutional Amendment. Phase Ib migrates
 * `RenderFidelityComputer` to consume [ClassificationInputSnapshot]. Phase
 * Ic migrates SessionFactory to construct one. Until Phase Ic completes,
 * this type exists alongside [RenderTruth.PcmRender] without yet being
 * constructed from production code.
 *
 * @property outputSampleRateHz DAC output rate, fixed by the chosen alt.
 * @property outputBitDepth Output bit depth (16/24/32 for PCM; ignored for DSD).
 * @property outputChannelCount Output channel count.
 * @property payloadFormat USB payload format (S16_LE / S24_3LE / S32_LE / S24_IN_32 / S24_IN_32_LSB / DOP_24 / DSD_RAW).
 * @property pipelineDomain FLOAT32 / INTEGER_PASSTHROUGH / DOP / DSD_NATIVE.
 * @property sourceSampleRateHz Source file's native rate.
 * @property channelTransforms Structural transforms applied (mono-to-stereo, downmix, etc.).
 * @property resamplerMode Iron Furnace resample mode if resampling is in the chain, else null.
 * @property resampleRatio Output/source rate ratio if resampling, else null.
 * @property dspChain Ordered list of [DspStage] values actually wired into THIS
 *   session's signal path. The fidelity computer iterates this list and
 *   ignores stages absent from it. Hot-swap commits update this in-place
 *   per the lawful mutation path declared in amended `diag.T1`.
 * @property fidelityPolicy The policy this session was built under (WIDE /
 *   SOURCE_MATCHING / BIT_PERFECT). Captured at session-build, never re-read
 *   mid-session. Mid-session toggles set `structuralConfigStale` and the
 *   next track-build picks up the new value.
 * @property dsdTransportOverride The per-DAC override that ACTED on this session
 *   (Auto / ForceDoP / ForceDoPCeiling / ForcePcm): the EFFECTIVE value under the
 *   session's policy ([com.voxmachinaaudio.player.audio.device.effectiveDsdTransportOverride]),
 *   so a policy that does not honour the override records Auto, never the stored
 *   value it ignored. Same capture-and-defer doctrine as fidelityPolicy.
 * @property dvcEnabled Whether DVC is engaged for this session. Captured
 *   at session-build; mid-session toggles trigger immediate session teardown
 *   + rebuild (structural classification per Honored
 *   Intent preserved). The DVC live dB level lives in [DynamicTruthSnapshot],
 *   not here.
 * @property dsdOutputRateHz Final PCM rate for DSD-origin sessions forced
 *   to PCM fallback. Null for non-DSD-origin sessions.
 * @property dsdIntermediateRateHz Decimator output rate for two-stage DSD
 *   fallback paths (Sovereign Reach). Null when not applicable.
 * @property convolverIrName Loaded IR display name when [dspChain] contains
 *   `CONVOLVER`. Null otherwise.
 * @property convolverIrTaps Per-channel IR length when [dspChain] contains `CONVOLVER`.
 * @property convolverIrPartitions Number of partitions in the live convolver.
 * @property convolverIrPeakGainDb The IR kernel's peak gain in dB (max|H| of its frequency response).
 * @property convolverIrPeakGainHz The frequency of that peak in Hz (null when silent or unmeasured).
 * @property convolverIrFileFrames The IR file's own per-channel frame count, before resample and cap: the fact
 *   that states a cut (the kept kernel shorter than its file).
 */
data class StructuralTruth(
    val outputSampleRateHz: Int,
    val outputBitDepth: Int,
    val outputChannelCount: Int,
    val payloadFormat: PayloadFormat,
    val pipelineDomain: PipelineDomain,

    val sourceSampleRateHz: Int,
    val channelTransforms: List<TransformationRequirement>,

    val resamplerMode: ResampleMode?,
    val resampleRatio: Double?,

    val fidelityPolicy: FidelityPolicy,
    val dsdTransportOverride: DsdTransportOverride,
    val dvcEnabled: Boolean,

    val dspChain: List<DspStage>,

    val dsdOutputRateHz: Int? = null,
    val dsdIntermediateRateHz: Int? = null,

    val crossfeedPreset: CrossfeedPreset? = null,
    /** The voicing the crossfeed processor runs (the preset's own, or the custom one); null when crossfeed is off. */
    val crossfeedVoicing: CrossfeedVoicing? = null,

    // ---- Auditory Compensation structural metadata (when AUDITORY_COMPENSATION is in dspChain) ----
    val auditoryCompReferenceLevelDb: Float? = null,

    val convolverIrName: String? = null,
    val convolverIrTaps: Int? = null,
    val convolverIrPartitions: Int? = null,
    val convolverIrPeakGainDb: Float? = null,
    val convolverIrPeakGainHz: Float? = null,
    val convolverIrFileFrames: Int? = null,

    // ---- ReplayGain structural metadata ----
    /** Whether RG was enabled when this session was built. Captured at session-build,
     *  never re-read mid-session. Mid-session toggles mark structuralConfigStale.
     *  Same doctrine as [dvcEnabled]. */
    val replayGainEnabled: Boolean = false,
) {
    /**
     * Convenience: true when [DspStage.RESAMPLER_IRON_FURNACE] is wired into
     * the chain. Equivalent to checking `RESAMPLER_IRON_FURNACE in dspChain`,
     * provided as a property for the common predicate.
     */
    val resampled: Boolean
        get() = DspStage.RESAMPLER_IRON_FURNACE in dspChain

    /**
     * The sample rate at which DSP stages (EQ, Crossfeed, AuditoryComp, Convolver) process
     * audio.
     *
     * Post-Truthful-Cadence: DSP stages are inserted AFTER the Iron Furnace
     * resampler in the pipeline (DSD_TO_PCM_DECIMATION → RESAMPLER → EQ/CROSSFEED/AUDITORY_COMP → DAC).
     * They therefore see the spec rate ([outputSampleRateHz]), not the source/intermediate rate.
     *
     * - **Normal PCM, no resampler**: [sourceSampleRateHz] == [outputSampleRateHz].
     *   FrequencyResponseCurve and all DSP processors see the correct rate (unchanged).
     * - **Normal PCM with resampler**: DSP stages run at [outputSampleRateHz] (DAC output rate),
     *   downstream of Iron Furnace.
     * - **DSD-PCM fallback (Sovereign Reach)**: DSP stages run at [outputSampleRateHz] (e.g.
     *   352 800 Hz for DSD128 on TC44Grip) — not the decimator intermediate rate. Iron Furnace
     *   resamples source-domain audio to spec rate before EQ/Crossfeed/AuditoryComp see it.
     *
     * FrequencyResponseCurve consumes this to draw its biquad math — with the getter returning
     * [outputSampleRateHz], the frequency axis automatically tracks the actual processing rate.
     *
     * This is a pure derivation from [outputSampleRateHz] — no new stored state.
     * Previously returned [sourceSampleRateHz]; flipped to
     * [outputSampleRateHz] because post-resampler processors operate in the spec domain.
     */
    val dspStageProcessingRateHz: Int
        get() = outputSampleRateHz
}

/**
 * **Dynamic Truth Snapshot** — the dynamic sub-tier of the diagnostic Static
 * tier (amended `diag.T1`).
 *
 * Composed atomic snapshot of every stage's user-controllable dynamic state.
 * Updated transactionally on every commit (per-stage update or hot-swap)
 * under the engine lock and emitted as a single new value on the
 * `classificationInput` flow held by the engine's diagnostic surface.
 *
 * The fidelity computer reads dynamic state (each stage's `masterEnabled`)
 * from this type per amended `diag.F5` (Classification Purity). UI consumers
 * subscribe to per-stage projections of this snapshot for granular
 * recomposition; only the classifier reads the unified [ClassificationInputSnapshot].
 *
 * Introduced in Phase Ia. Phase Ib uses it in the fidelity computer. Phase
 * Ic constructs it from SessionFactory.
 *
 * @property eq EQ row dynamic state.
 * @property convolver Convolver row dynamic state.
 * @property dvc Live DVC dB level. The master enable lives in [StructuralTruth.dvcEnabled].
 * @property channelBalance Live per-channel balance.
 * @property ironFurnace Live Iron Furnace filter mode.
 */
data class DynamicTruthSnapshot(
    val eq: EqDynamicState,
    val convolver: ConvolverDynamicState,
    val dvc: DvcDynamicState,
    val channelBalance: ChannelBalanceDynamicState,
    val ironFurnace: IronFurnaceDynamicState,
)

/**
 * EQ stage dynamic state for [DynamicTruthSnapshot].
 *
 * The [masterEnabled] flag is the only field the fidelity computer reads
 * (per amended `diag.F2` and new `diag.F4`); other fields are surfaced for
 * the pipeline card EQ row.
 *
 * carries only user-driven
 * fields. Processor-derived values (`peakBandGainDb`, `autoAttenuationDb`)
 * were doctrinally misplaced here and have been removed — those values are
 * published on the diagnostics surface via
 * [com.voxmachinaaudio.player.audio.diagnostics.EqDiagnostics]. Future
 * consumers needing them must subscribe to [EqDiagnostics], not to
 * [DynamicTruthSnapshot.eq]. This keeps the dynamic sub-tier honest: it
 * carries the *user's intent* (knobs), not the *processor's measurement*
 * (derived readouts).
 */
data class EqDynamicState(
    /** EQ master enable. Live, hot-swappable per Tempered Ear. Per `diag.F4`,
     *  contributes DSP_ACTIVE only when the EQUALIZER stage is in dspChain. */
    val masterEnabled: Boolean,
    /** Total preamp dB applied. */
    val preampDb: Float = 0f,
    /** User headroom dB applied. */
    val userHeadroomDb: Float = 0f,
)

/**
 * Convolver stage dynamic state for [DynamicTruthSnapshot].
 *
 * Note: there is NO `bypassed` field — Convolver has no bypass state.
 *
 * Convolver is on or off, same as EQ.
 *
 * The IR-related fields ([loadedIrName], [activeIrSampleRateHz], etc.) carry
 * enough shape that future work (IR auto-resample on
 * session rate change) can populate them without restructuring the row.
 */
data class ConvolverDynamicState(
    /** Convolver master enable. Live, hot-swappable. Per `diag.F4`,
     *  contributes DSP_ACTIVE only when the CONVOLVER stage is in dspChain. */
    val masterEnabled: Boolean,
    /** Loaded IR display name. Null when no IR loaded. */
    val loadedIrName: String? = null,
    /** The IR's native rate as loaded from disk. Null when no IR loaded. */
    val loadedIrSourceSampleRateHz: Int? = null,
    /** Rate at which the IR is currently being convolved (= session rate when
     *  IR auto-resample lands; for Phase Ia this equals loadedIrSourceSampleRateHz). */
    val activeIrSampleRateHz: Int? = null,
    /** Per-channel IR length currently in use. */
    val activeIrTaps: Int? = null,
    /** Number of frequency-domain partitions currently in use. */
    val activeIrPartitions: Int? = null,
    /** The active IR kernel's peak gain in dB (max|H| of its frequency response). */
    val activeIrPeakGainDb: Float? = null,
    /** The frequency, in Hz at the active rate, of that peak (the louder channel's on a stereo kernel). Null when silent or unmeasured. */
    val activeIrPeakGainHz: Float? = null,
    /** The active IR file's own per-channel frame count, before resample and cap (states a cut). */
    val activeIrFileFrames: Int? = null,
    /** The room is wanted but its native build failed and no room is built: the failure, stated. Null otherwise. */
    val roomBuildFailure: RoomBuildFailure? = null,
)

/**
 * A room the Engine was asked to play and could not build at [rateHz]. [Reason.BUILD]: the native build threw (any Throwable from the
 * build). [Reason.REFIT]: the IR could not be fitted to the rate. The record gives the reason; whether it shows is
 * derived from live state (the room is wanted and none is built), so it never outlives the cause.
 */
data class RoomBuildFailure(val rateHz: Int, val reason: Reason) {
    enum class Reason { BUILD, REFIT }
}

/**
 * DVC dynamic state for [DynamicTruthSnapshot]. The master enable lives in
 * [StructuralTruth.dvcEnabled]; this carries only the live gain dB level.
 */
data class DvcDynamicState(
    /** Live DVC gain dB level. Updates continuously as the user moves the
     *  volume slider; no rebuild required. */
    val gainDb: Float,
)

/** Channel Balance dynamic state for [DynamicTruthSnapshot]. */
data class ChannelBalanceDynamicState(
    /** Live left channel attenuation dB (≤ 0). */
    val leftDb: Float,
    /** Live right channel attenuation dB (≤ 0). */
    val rightDb: Float,
)

/** Iron Furnace dynamic state for [DynamicTruthSnapshot]. */
data class IronFurnaceDynamicState(
    /** Live filter mode (MATHEMATICAL / MINIMUM_PHASE / APODIZING / BRICKWALL).
     *  Hot-reconfigurable. */
    val filterMode: ResamplerFilterMode,
)

/**
 * **Classification Input Snapshot** — the unified atomic input to the
 * fidelity computer per amended `diag.T5(b)` and new `diag.F5`
 * (Classification Purity).
 *
 * Composes BOTH [StructuralTruth] AND [DynamicTruthSnapshot] under one
 * monotonic [version] stamp. Every commit (structural change via lawful
 * hot-swap, or per-stage dynamic update, or both atomically in a single
 * hot-swap transaction) builds a new snapshot under the engine lock and
 * emits it as a single value on the engine's `classificationInput` flow.
 *
 * The fidelity computer's signature is
 * `compute(input: ClassificationInputSnapshot): RenderFidelity` and **this
 * is the sole sacred seam** — the classifier reads from exactly one source
 * and from no other. There is no two-read pattern that could expose the
 * cross-sub-tier temporal seam this type exists to forbid.
 *
 * Introduced in Phase Ia. Phase Ib makes the fidelity computer consume it.
 * Phase Ic makes SessionFactory build it.
 *
 * @property structural The structural sub-tier (captured at session-build,
 *   immutable except via lawful hot-swap mutation paths).
 * @property dynamic The dynamic sub-tier (composed atomic snapshot of every
 *   stage's live state).
 * @property version Monotonic version stamp; bumped on every commit.
 *   Available for assertion / debugging that consumers read a coherent
 *   snapshot, never a half-applied update.
 */
data class ClassificationInputSnapshot(
    val structural: StructuralTruth,
    val dynamic: DynamicTruthSnapshot,
    val version: Long,
)
