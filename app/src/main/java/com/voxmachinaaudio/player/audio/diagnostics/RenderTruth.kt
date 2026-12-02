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
import com.voxmachinaaudio.player.engine.policy.TransformationRequirement

/**
 * Sealed render truth — what the engine delivered to the DAC.
 *
 * Each variant carries only the fields truthful for its domain.
 * PCM sessions produce [PcmRender]. DSD sessions produce [DsdRender].
 * No fabricated fields — DSD has no "outputBitDepth" in the PCM sense.
 *
 * Consumers pattern-match on variant for display and fidelity logic.
 *
 * [DsdRender] is constructed by SessionFactory for DoP and DSD Native sessions.
 * [ModulatedDsdRender] composes a [DsdRender] wire with its PCM source for modulated-DSD sessions.
 *
 * Sub-charter Law SR1, SR3, Law T1.
 */
sealed interface RenderTruth {
    val fidelity: RenderFidelity
    val pipelineDomain: PipelineDomain
    val digitalVolumeEnabled: Boolean
    val digitalVolumeDb: Float

    /**
     * Net pre-EQ gain in dB across all active paths (E1: Gain Staging card,
     * PlaybackDiagnostics, RenderPipelineCard). Scoped exception: the tempered stage's per-track `H_t` (its own lift's room, never above the file's own peak) is not pre-EQ gain in this sense and is not counted (architecture.md arch.DSP.1(d)); the stage is
     * named in the chain instead (DspStage.TEMPERED).
     *
     * - EQ-active float sessions: preamp + userHeadroom + autoAttenuation
     * - Non-EQ float sessions: safety-net headroom (-4 dB)
     * - Integer / DSD Native / DoP: 0
     *
     * Positive when preamp dominates, negative when headroom/attenuation dominate.
     */
    val effectivePreGainDb: Float

    /** User preamp setting in dB. 0 when EQ absent. (E1: Gain Staging card, Status Strip, PlaybackDiagnostics) */
    val preampDb: Float

    /** User headroom policy in dB. -4 when EQ absent. (E1: Gain Staging card, Status Strip, PlaybackDiagnostics) */
    val userHeadroomDb: Float

    /** Auto-attenuation from peak EQ gain in dB (≤ 0). 0 when no EQ boost. (E1: Gain Staging card, PlaybackDiagnostics) */
    val autoAttenuationDb: Float

    /**
     * PCM render truth — display-side render metadata. Constructed by
     * [SessionFactory][com.voxmachinaaudio.player.engine.session.SessionFactory]
     * for both float32 and integer passthrough sessions.
     *
     * **Constitutional Amendment Phase Id**: the legacy
     * classification flags `dspActive` and `quantized` were retired from
     * this type. The fidelity computer now reads from
     * [com.voxmachinaaudio.player.audio.diagnostics.ClassificationInputSnapshot]
     * directly per amended `diag.F1` and new `diag.F5` (Classification Purity).
     * The remaining fields on this type are display-only — consumed by
     * `RenderPipelineCard`, the debug snapshot, and other UI projections.
     */
    data class PcmRender(
        val outputSampleRateHz: Int,
        val outputBitDepth: Int,
        val outputChannelCount: Int,
        val payloadFormat: PayloadFormat,
        val resamplerMode: ResampleMode?,
        val resampleRatio: Double?,
        val channelTransforms: List<TransformationRequirement>,
        val headroomDb: Float?,
        override val fidelity: RenderFidelity,
        override val pipelineDomain: PipelineDomain = PipelineDomain.FLOAT32,
        override val digitalVolumeDb: Float = 0f,
        override val digitalVolumeEnabled: Boolean = false,
        /**
         * Case B path only (EQ-off, non-BP doctrinal headroom).
         *
         * This field is read by the UI ONLY for the Case B
         * (EQ-off, float-pipeline doctrinal headroom) path in `RenderPipelineCard`.
         * The Case A (EQ-on) path computes the effective pre-gain locally from
         * three live sources (`pipelineCardRowsState.eqPreampDb`,
         * `pipelineCardRowsState.eqUserHeadroomDb`, `EqDiagnostics.autoAttenuationDb`)
         * to avoid stale display when EQ is toggled mid-session.
         *
         * `SessionFactory` continues to write this field at session-build time;
         * deletion is NOT authorised — the field remains the authoritative static
         * value for the Case B headroom display and for legacy snapshot consumers.
         */
        override val effectivePreGainDb: Float = headroomDb ?: 0f,
        /**
         * UI dormant for Case A live path.
         *
         * `SessionFactory` writes this field at session build.
         * The pipeline card does NOT read this field for Case A (EQ-on) display;
         * it reads `pipelineCardRowsState.eqPreampDb` instead (live, sourced from
         * `DynamicTruthSnapshot.eq.preampDb` via `classificationInputFlow`).
         * Deletion is NOT authorised — `SessionFactory` still populates it and
         * other diagnostic consumers (PlaybackDiagnostics, debug snapshot) may read it.
         */
        override val preampDb: Float = 0f,
        /**
         * UI dormant for Case A live path.
         *
         * `SessionFactory` writes this field at session build.
         * The pipeline card does NOT read this field for Case A (EQ-on) display;
         * it reads `pipelineCardRowsState.eqUserHeadroomDb` instead (live, sourced
         * from `DynamicTruthSnapshot.eq.userHeadroomDb` via `classificationInputFlow`).
         *
         * Default 0f (absent), not DEFAULT_HEADROOM_DB. Integer bypass and BIT_PERFECT
         * apply no headroom — reporting -4 dB would violate Law P4 (no fabrication).
         * Non-EQ float sessions pass the safety-net value explicitly via SessionFactory.
         * Deletion is NOT authorised.
         */
        override val userHeadroomDb: Float = 0f,
        /**
         * UI dormant for Case A live path.
         *
         * `SessionFactory` writes this field at session build.
         * The pipeline card does NOT read this field for Case A (EQ-on) display;
         * it reads `EqDiagnostics.autoAttenuationDb` instead (live, hot-swap-updated
         * via `PlaybackEngine.updateEqConfiguration`). `EqDiagnostics` is now the
         * sole PIPELINE CARD consumer of `autoAttenuationDb` (other UI surfaces —
         * `AdvancedDiagnosticsScreen`, `MainActivity` badge logic — also read from
         * `EqDiagnostics`, not from this field). The classifier does NOT read it
         * (Classification Purity, `diag.F5`). Deletion is NOT authorised.
         */
        override val autoAttenuationDb: Float = 0f,
        /**
         * Honest Quantization §PK1: true when the Kotlin PcmPacker dithers
         * its float→int quantization at the reservoir-write boundary. Active
         * for non-BIT_PERFECT float pipeline sessions under 32-bit output
         * depth (S32_LE exempt — float32→int32 is lossless at practical
         * amplitudes). Always false for integer bypass sessions (they don't
         * go through PcmPacker) and DSD sessions.
         *
         * **Display-only.** Not a classification input — the fidelity
         * computer reads dither stage presence from `dspChain` per Phase Ic.
         *
         * **This is a proxy** — it means "a quantization step exists," NOT
         * "TPDF dither was applied." See [programDitherApplied] for the
         * truthful per-session dither decision.
         *
         * Consumer: RenderPipelineCard "DITHER · PACKER" stage row.
         */
        val packerDitherActive: Boolean = false,
        /**
         * TRUE iff TPDF dither is actually applied to program audio for this
         * session — the real [shouldDitherProgramAudio][com.voxmachinaaudio.player.engine.session.shouldDitherProgramAudio]
         * result captured at session build.
         *
         * Distinct from [packerDitherActive], which only flags that a
         * quantization step exists (i.e. `!bitPerfect && bitResolution < 32`).
         * That proxy stays `true` even when The Burr (no dither) is
         * selected, because a quantization step is still present — but no
         * TPDF noise is injected. This field tells the truth:
         *
         * - `true`  — Honed mode: TPDF dither is injected at the PcmPacker
         *             reservoir-write boundary.
         * - `false` — The Burr (dither disabled — round without TPDF), 32-bit output
         *             (packer never dithers — §PK1), BIT_PERFECT bypass, integer
         *             passthrough, or any session where [shouldDitherProgramAudio]
         *             returned false.
         *
         * **Display-only.** Not a classification input.
         *
         * Consumer: DiagnosticsTextExporter (text surface); RenderPipelineCard "DITHER · PACKER" stage row — UI wiring deferred; the field is truth-bearing now.
         */
        val programDitherApplied: Boolean = false,
        /**
         * Honest Quantization II: true when the native post-reservoir
         * `ApplyGain` stage dithers its integer multiply-truncate quantization
         * step. Active for any PCM session (float-derived integer OR pure
         * integer bypass) with DVC engaged at sub-unity gain, under 32-bit
         * output depth (S32_LE exempt — same precision-headroom rule as
         * packer dither). Always false for DSD sessions and sessions with
         * DVC disengaged.
         *
         * The `ApplyGain` stage runs on the native transport worker thread
         * AFTER the reservoir, AFTER PcmPacker. On float pipeline + DVC
         * sessions, both `packerDitherActive` and `gainDitherActive` are
         * true — the path is honestly double-dithered. Each dither
         * decorrelates a different independent quantization event. See
         * Codex Machina "On Double Dithering" for the doctrine.
         *
         * **Display-only.** Not a classification input.
         *
         * Consumer: RenderPipelineCard "DITHER · GAIN" stage row.
         */
        val gainDitherActive: Boolean = false,
        /**
         * The final PCM rate delivered to the DAC for a DSD-origin session
         * that was forced to PCM fallback by EQ, digital volume, or absent
         * Native/DoP support.
         *
         * **Null** when this session is not a DSD-derived PCM fallback.
         * Non-null for any DSD→PCM fallback session, regardless of whether
         * Sovereign Reach's Iron Furnace stage was engaged between the
         * decimator and the DAC.
         *
         * Renamed from `dsdFallbackRateHz` by Sovereign Reach (the old name
         * became ambiguous once a two-stage path existed). Paired with
         * [dsdIntermediateRateHz] on the pipeline card: "intermediate →
         * output" row labels.
         *
         * Consumer: `RenderPipelineCard` DSD-branch row labels, debug surface.
         */
        val dsdOutputRateHz: Int? = null,
        /**
         * Sovereign Reach: the decimator's output rate (always 44.1 kHz
         * family, byte-aligned to the DSD source), non-null **only** when
         * Iron Furnace was inserted between the decimator and the DAC —
         * i.e. when the decimator's intermediate rate differed from the
         * session spec rate and `TransformationFactory.applyIfNeeded`
         * wrapped the swappable-wrapped pipeline source in a
         * `NativeResamplingPcmSource`.
         *
         * Null for all other sessions:
         *  - Non-DSD-origin sessions (no decimator in the path).
         *  - DSD-origin sessions where intermediate == output (44.1 kHz-
         *    family-complete DACs like real TC44Grip — the classifier's
         *    short-circuit returns the intermediate directly, admission
         *    sees matching rates, IF is skipped).
         *  - DoP / DSD Native sessions (no PCM conversion at all).
         *
         * Consumer: `RenderPipelineCard` DSD-branch dual-stage rendering —
         * DECIMATION row shows `source → intermediate`, RESAMPLE row shows
         * `intermediate → output` when this field is non-null.
         */
        val dsdIntermediateRateHz: Int? = null,
        /**
         * Channel Balance: per-channel attenuation in dB
         * captured at session creation. Negative values (≤ 0) indicate
         * attenuation; 0 indicates centered (no attenuation).
         *
         * Centered balance (both 0.0) bypasses the gain stage's per-sample
         * math via the native unity-bypass fast path. When either value is
         * engaged (|value| > 0.05 dB) under DVC, the post-reservoir
         * `ApplyGain` performs a multiply-and-truncate which is a
         * quantization step (LP_ATT badge — same doctrine as DVC).
         *
         * **Display-only after Phase Id.** The fidelity classifier reads
         * Channel Balance presence from the `CHANNEL_BALANCE` stage in
         * `dspChain` (added by SessionFactory when DVC is engaged AND
         * non-zero balance). The pipeline card's BALANCE row reads the
         * LIVE engine values, not these captured ones, since the slider
         * is mid-session adjustable.
         */
        val channelBalanceLeftDb: Float = 0f,
        val channelBalanceRightDb: Float = 0f,
        /**
         * Whether the session was built with crossfeed active. Baked at
         * session-construction time; NOT updated by [recomputeLiveFidelity].
         * Used by the crossfeedInChain predicate in [PlaybackViewModel] to
         * keep Apply Now available after mid-session crossfeed disable.
         */
        val crossfeedActive: Boolean = false,
        /**
         * Whether the session was built with auditory compensation active.
         * Baked at session-construction time; NOT updated by [recomputeLiveFidelity].
         */
        val auditoryCompActive: Boolean = false,
        /**
         * True when a [com.voxmachinaaudio.player.engine.dsp.ConvolverProcessor]
         * is in the float pipeline. Set by SessionFactory at session construction and republished live, with the other convolver
         * fields below, at every hot-swap commit (`EngineDiagnosticsPublisher.updateRenderFidelity`), gated on the room being on.
         * Read by `DiagnosticsTextExporter`, `SanctumWriter`, `TheConsignment`, `RenderPipelineCard` and the ViewModel's
         * `convolverInChain` (it is NOT an input of `RegimeClassifier` or `RenderFidelityComputer`).
         *
         * Convolver is on or off — there is no bypass state.
         * If the
         * processor exists in the chain, it is convolving.
         */
        val convolverActive: Boolean = false,
        /**
         * IR display name surfaced on the pipeline card CONVOLUTION row when
         * [convolverActive] is true. Set at session construction
         * from the room intent the build snapshotted (its IR is the engine's wanted `DspChainManager.loadedConvolverIr`, read once for the whole build), then republished live at every hot-swap commit. Null when
         * no convolver is active.
         */
        val convolverIrName: String? = null,
        /**
         * Per-channel IR length in samples, set at session construction and
         * republished live at every hot-swap commit. Surfaced on the pipeline card CONVOLUTION row alongside the
         * partition count. Null when no convolver is active.
         */
        val convolverIrTaps: Int? = null,
        /**
         * Number of frequency-domain partitions of the committed kernel, as native counts them:
         * (taps + seg_len - 1) / seg_len with seg_len = fft_size - block_size and fft_size = max(2 * block, 1024); ceil(taps / blockSize)
         * at the shipped block (1024), not below 512. Carried from native, never derived. Surfaced on the pipeline card so the
         * user can see the computational footprint of the loaded IR. Null
         * when no convolver is active.
         */
        val convolverPartitions: Int? = null,
        /**
         * The convolver kernel's peak gain in dB: 20 * log10(max|H(f)|) over its
         * frequency response, measured natively when the room is created (the committed kernel's, live across a flip). The export
         * key keeps its historical name; the figure is the kernel's peak gain, not the
         * largest tap. A readout only. [Float.NEGATIVE_INFINITY] for an all-zero IR
         * (silent convolver). Null when no convolver is active.
         */
        val convolverPeakGainDb: Float? = null,
        /**
         * The frequency, in Hz at the session rate, at which [convolverPeakGainDb]'s maximum is reached (the lowest such
         * frequency; a flat response reads 0 Hz). On a stereo kernel it is the louder channel's, as the dB is. Null when no
         * convolver is active, and for an all-zero IR.
         */
        val convolverPeakGainHz: Float? = null,
        /**
         * The IR file's own per-channel frame count, before resample and cap, set at session construction and republished live at every hot-swap commit. With
         * [convolverIrSourceRateHz], [convolverIrTaps] and [outputSampleRateHz] it states whether the kept room is shorter than
         * its file (the export derives the cut and the two durations). Null when no convolver is active.
         */
        val convolverIrFileFrames: Int? = null,
        /** The IR file's own sample rate (before the resample to the session rate). Null when no convolver is active. */
        val convolverIrSourceRateHz: Int? = null,
        /**
         * True iff
         * this session's channel-conform layout was derived from a WITNESSED DSDIFF declared
         * channel order (`dsdInfo?.declaredChannelOrder is DsdiffChannelOrderResolution.Resolved`
         * at the sacred decimator-construction site), never from the count-only
         * `ChannelLayout.inferFromChannelCount` assumption. Drives `RenderPipelineCard`'s
         * "Order" caveat sub-row (via [com.voxmachinaaudio.player.ui.components
         * .deriveSacredChannelConform]): `true` → "Witnessed (declared in file)"; `false`
         * (default) → unchanged "Assumed (channel count only)" for every other multichannel
         * cohort. DSDIFF-only — the WavPack caveat is
         * untouched by this flag. Mirrors `HereticalDiagnostics.channelOrderWitnessed`.
         */
        val dsdiffChannelOrderWitnessed: Boolean = false,
        /**
         * `true` iff [channelTransforms] were written by the Wide conform
         * (`TransformationFactory.conformToWidePair`), whose multichannel downmix carries a FIXED per-layout gain that
         * never clips. Source Matching's admission downmix is the unscaled BS.775 sum with a counted clamp and leaves
         * this `false`. The card names the downmix gain only when this is set, so the fact travels on the same render
         * truth as the stages and cannot disagree with them.
         */
        val channelConformFixedGain: Boolean = false,
    ) : RenderTruth

    /**
     * DSD render truth — DSD-domain fields only. No fabricated PCM fields.
     *
     * Constructed by SessionFactory for DoP and DSD Native sessions.
     */
    data class DsdRender(
        /** Raw DSD bit rate in Hz. 2_822_400 for DSD64, 5_644_800 for DSD128, etc. */
        val dsdRateHz: Long,
        /** Transport mode: NATIVE (raw bitstream) or DOP (PCM-framed). */
        val transportMode: DsdTransportMode,
        val channelCount: Int,
        /** USB output rate (DoP carrier or native packed rate). For position/duration math. */
        val outputSampleRateHz: Int,
        override val fidelity: RenderFidelity,
        override val pipelineDomain: PipelineDomain,
        override val digitalVolumeDb: Float = 0f,
        override val digitalVolumeEnabled: Boolean = false,
        // DSD paths have no gain staging — all zeros.
        override val effectivePreGainDb: Float = 0f,
        override val preampDb: Float = 0f,
        override val userHeadroomDb: Float = 0f,
        override val autoAttenuationDb: Float = 0f,
    ) : RenderTruth

    /**
     * Modulated-DSD render truth: PCM the Engine modulated to a
     * native DSD wire. COMPOSES the wire's [DsdRender] (the transport facts a DSD consumer reads:
     * rate, channels, output rate, native transport) with the SOURCE the bits came from and the
     * modulator's own facts. It is a SIBLING variant, not an optional field on [DsdRender], so that a
     * consumer that only knows [DsdRender] fails CLOSED (is not matched and draws nothing) rather than
     * OPEN (draws the wire as untouched native DSD).
     *
     * The fidelity and pipeline domain delegate to [wire]; `createModulatedDsdSession` stamps the
     * wire with [RenderFidelity.DSD_MODULATED] and [PipelineDomain.DSD_MODULATED]. Never BIT_PERFECT.
     * The wire's [DsdTransportMode] stays NATIVE: the wire IS native; the source kind is this variant.
     *
     * @property wire the wire-side DSD render (rate, channels, output rate, tier, domain).
     * @property source what the PCM source was (codec, rate, bit depth, channels) - source truth only.
     * @property headroomDb the modulator's intrinsic headroom (from the unit's own description,
     *   never a constant at the call site); the SACD 50 % modulation reference, not a loss.
     * @property oversampleStage the chain label for the Signal Path (e.g. "147/80 -> x64", "x64").
     * @property loopOrder the delta-sigma loop order of the unit that ran (the unit's own description).
     * @property leadingDelayTrimmed whether the unit's leading group delay was discarded (its own
     *   description; true for every unit this Engine builds - carried so the card states it, never assumes it).
     */
    data class ModulatedDsdRender(
        val wire: DsdRender,
        val source: SourceMetadata,
        val headroomDb: Double,
        val oversampleStage: String,
        val loopOrder: Int,
        val leadingDelayTrimmed: Boolean,
    ) : RenderTruth {
        override val fidelity: RenderFidelity get() = wire.fidelity
        override val pipelineDomain: PipelineDomain get() = wire.pipelineDomain
        override val digitalVolumeEnabled: Boolean get() = wire.digitalVolumeEnabled
        override val digitalVolumeDb: Float get() = wire.digitalVolumeDb
        override val effectivePreGainDb: Float get() = wire.effectivePreGainDb
        override val preampDb: Float get() = wire.preampDb
        override val userHeadroomDb: Float get() = wire.userHeadroomDb
        override val autoAttenuationDb: Float get() = wire.autoAttenuationDb
    }
}

/** DSD transport mode for [RenderTruth.DsdRender]. */
enum class DsdTransportMode {
    /** Raw DSD bitstream to DSD-capable alternate setting. BIT_PERFECT under strict doctrine. */
    NATIVE,
    /** DSD bits packed in 24-bit PCM frames with marker bytes. LOSSLESS_PROCESSING under doctrine. */
    DOP,
}
