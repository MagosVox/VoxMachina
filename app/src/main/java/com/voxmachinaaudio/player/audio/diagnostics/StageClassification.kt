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
 * Canonical in-code stage classification table.
 *
 * **The single source of truth for how each pipeline stage is classified
 * against the fidelity tier system.**
 * The
 * canonical classification table must be a real, named, pinned code
 * artifact — no "or equivalent" softness, no parallel sources of truth in
 * docs that can drift apart from the code.
 *
 * Codex Machina Entry XXI documents this table in user-facing prose, but
 * **this file is the authority for per-stage tier classification**. Codex
 * Entry XXI must mirror this table's per-stage assignments, not redefine
 * them. Any divergence between the Codex text and this code on the per-stage
 * axis is a doctrinal bug to be repaired in this file's favor unless the
 * Codex amendment is itself the purpose.
 *
 * **Authority does not extend to the path-level axis.** Codex Entry XXI's
 * Sourced-Byte criterion (WL-SB1) — every wire byte must be sourced, empty,
 * or below the byte-sink abstraction — is a session-assembly condition that
 * this table neither expresses nor witnesses. For path-level fidelity, the
 * Codex is canonical; this file governs only how each in-chain stage
 * classifies. See the path-vs-stage layering note below the per-stage tier
 * definitions for the full division.
 *
 * The Constitutional Amendment's `RenderFidelityComputer` reads its tier
 * decisions from this table only — no inline tier logic, no "helpful"
 * shortcuts, no per-stage if/else outside this file. This enforces the
 * canonical-authority pinning of amended `diag.F2`.
 *
 * ## Per-stage tier semantics
 *
 * Each [DspStage] maps to one [StageTier]:
 *
 *   - [StageTier.BIT_PERFECT] — bijective per channel; no information lost.
 *     The signal entering the stage equals the signal leaving it (modulo
 *     channel-shape transforms that duplicate or rearrange but never
 *     interpret).
 *
 *   - [StageTier.LOSSLESS_PROCESSING] — perceptually transparent (audiophile
 *     convention, NOT strict information-theoretic losslessness — see Codex
 *     Entry XXI "On Losslessness"). Sub-LSB precision may be discarded;
 *     bandwidth above the new Nyquist may be discarded; gain operations may
 *     modify sample values even when transparent. The tier disqualifies
 *     [StageTier.BIT_PERFECT] but does NOT activate DSP_ACTIVE.
 *
 *   - [StageTier.DSP_ACTIVE] — interpretive content shaping. Frequency
 *     response is altered; stereo image is altered; or the signal is
 *     decimated by a non-bijective filter. Always disqualifies BIT_PERFECT
 *     and dominates LOSSLESS_PROCESSING in tier aggregation.
 *
 * Per-stage tier classification governs how `RenderFidelityComputer`
 * aggregates a `dspChain`. Path-level fidelity additionally depends on
 * session-level transport conditions defined by Codex Entry XXI's
 * Sourced-Byte criterion (WL-SB1) — every wire byte must be sourced from
 * the source audio (or a deterministic transform thereof), be a deterministic
 * zero pad, or be transport framing below the byte-sink abstraction — which
 * are enforced at session assembly, outside both this table and the
 * aggregator. Three patterns are observable in the current code:
 * `createIntegerSession` enforces format-match at construction via
 * `require(byteSource.sampleRateHz == spec.sampleRateHz)`, so an
 * `INTEGER_BYPASS` stage's per-stage BP classification rides on a
 * session-assembly precondition that already realizes WL-SB1;
 * `createDopSession`, `createDsdNativeSession` and `createModulatedDsdSession`
 * bypass the aggregator entirely with hardcoded `LOSSLESS_PROCESSING`,
 * `BIT_PERFECT` and `DSD_MODULATED` respectively; the float-pipeline path consults the aggregator and gets
 * its transport-condition enforcement via the stages it includes (e.g.,
 * `RESAMPLER_IRON_FURNACE` classifies LP and so any rate-mismatched path
 * cannot read BP by aggregation regardless of session-assembly
 * enforcement). The per-stage table cannot, by itself, witness WL-SB1;
 * per-stage classification and session-assembly enforcement together
 * produce the path-level verdict.
 *
 * ## Aggregation rules (used by RenderFidelityComputer)
 *
 * The fidelity computer iterates `StructuralTruth.dspChain`, calls
 * [classify] on each in-chain stage, and aggregates the results:
 *
 *   - If any stage classifies as [StageTier.DSD_MODULATED], the chain is
 *     DSD_MODULATED; it dominates even DSP_ACTIVE (a modulated chain's downmix
 *     stage must not demote it).
 *   - Otherwise, if any stage classifies as [StageTier.DSP_ACTIVE], the chain is
 *     DSP_ACTIVE.
 *   - Otherwise, if any stage classifies as [StageTier.LOSSLESS_PROCESSING],
 *     the chain is LOSSLESS_PROCESSING.
 *   - Otherwise (all stages BP), the chain is BIT_PERFECT.
 *
 * The `_ATT` suffix is added orthogonally based on whether DVC is engaged
 * (`StructuralTruth.dvcEnabled == true`); DSD_MODULATED has no `_ATT` twin
 * and is returned as-is. The DIGITALLY_ATTENUATED tier
 * is structurally unreachable under the sharpened quantization doctrine
 * but remains a defined slot.
 *
 * ## Adding a new stage
 *
 * 1. Add the new value to [DspStage].
 * 2. Add a `when` branch in [classify] returning the correct [StageTier].
 * 3. Add a unit test row in `StageClassificationTest`.
 * 4. Update Codex Entry XXI to match.
 *
 * The exhaustive `when` over the sealed enum guarantees the compiler
 * catches a missing classification at the moment of stage addition. There
 * is no default branch.
 */
object StageClassification {

    fun classify(stage: DspStage): StageTier = when (stage) {
        DspStage.SOURCE_DECODE -> StageTier.BIT_PERFECT
        DspStage.MONO_TO_STEREO -> StageTier.BIT_PERFECT
        DspStage.INTEGER_BYPASS -> StageTier.BIT_PERFECT
        DspStage.DSD_NATIVE -> StageTier.BIT_PERFECT

        DspStage.PCM_PACKER_S32_LE -> StageTier.LOSSLESS_PROCESSING
        DspStage.HEADROOM_APPLIER -> StageTier.LOSSLESS_PROCESSING
        DspStage.RESAMPLER_IRON_FURNACE -> StageTier.LOSSLESS_PROCESSING
        DspStage.PCM_PACKER_DITHERED -> StageTier.LOSSLESS_PROCESSING
        DspStage.APPLY_GAIN_DITHERED -> StageTier.LOSSLESS_PROCESSING
        DspStage.APPLY_GAIN_S32 -> StageTier.LOSSLESS_PROCESSING
        DspStage.CHANNEL_BALANCE -> StageTier.LOSSLESS_PROCESSING
        DspStage.DVC_GAIN -> StageTier.LOSSLESS_PROCESSING
        DspStage.DUCKING -> StageTier.LOSSLESS_PROCESSING
        DspStage.DOP_TRANSPORT -> StageTier.LOSSLESS_PROCESSING

        DspStage.DOWNMIX_TO_STEREO -> StageTier.DSP_ACTIVE
        DspStage.STEREO_TO_MONO_FOLD -> StageTier.DSP_ACTIVE
        DspStage.DSD_TO_PCM_DECIMATION -> StageTier.DSP_ACTIVE
        DspStage.EQUALIZER -> StageTier.DSP_ACTIVE
        DspStage.CONVOLVER -> StageTier.DSP_ACTIVE
        DspStage.CROSSFEED -> StageTier.DSP_ACTIVE
        DspStage.AUDITORY_COMPENSATION -> StageTier.DSP_ACTIVE
        DspStage.TEMPERED -> StageTier.DSP_ACTIVE

        // ---- DSD_MODULATED (its own tier) ----
        DspStage.PCM_TO_DSD_MODULATION -> StageTier.DSD_MODULATED
    }
}

/**
 * Canonical enumeration of every pipeline stage that can appear in a
 * session's signal path. Used by [StructuralTruth.dspChain]
 * and [StageClassification].
 *
 * **Adding a new stage requires updating both this enum and
 * [StageClassification.classify] in the same change**, plus the
 * Codex Entry XXI table. The exhaustive `when` over this enum is the
 * compiler-enforced contract that the canonical authority and the live
 * stage list cannot drift.
 *
 * Stages are listed in approximate signal-path order:
 *   1. Source decode
 *   2. Channel transforms (mono → stereo fan-out; multichannel → stereo downmix)
 *   3. DSD-to-PCM decimation (only when DSD source must fall back to PCM)
 *   4. Float-domain DSP (HeadroomApplier, EQ, Convolver, Crossfeed, etc.)
 *   5. Resampling (Iron Furnace cascade: FFT lowpass, polyphase, halfbands)
 *   6. Float-to-int packing (PcmPacker, with or without dither)
 *   7. Integer-domain post-reservoir gain (ApplyGain — DVC, Channel Balance, ducking)
 *   8. Format-specific terminal stages (DSD Native, DoP transport, integer bypass)
 */
enum class DspStage {
    /**
     * FLAC / FFmpeg / DSD parser native decode. Bijective for lossless codecs. A TrueHD or MLP stream opened as the
     * stereo presentation it inscribes is that presentation decoded, not a downmix: selecting it computes no sample
     * (Charter §I.2 footnote).
     */
    SOURCE_DECODE,

    /** Mono source duplicated to stereo. Bijective per channel. */
    MONO_TO_STEREO,

    /** Multichannel float source downmixed to stereo via fixed ITU-R BS.775 coefficients. Non-bijective channel summation. */
    DOWNMIX_TO_STEREO,

    /** Wide on a DAC with no stereo alternate: stereo folded to mono, (L+R)/2 at a fixed gain. Non-bijective summation. */
    STEREO_TO_MONO_FOLD,

    /** DSD bitstream lowpass-and-decimate to PCM. Lossy interpretive filter. */
    DSD_TO_PCM_DECIMATION,

    /** HeadroomApplier — sub-LSB attenuation for clip avoidance. */
    HEADROOM_APPLIER,

    /** Equalizer (graphic FIR or parametric biquad cascade). */
    EQUALIZER,

    /** Convolver (partitioned overlap-save FIR with user-supplied IR). */
    CONVOLVER,

    /** Crossfeed (Bauer BS2B headphone stereo image relaxation). Reserved. */
    CROSSFEED,

    /** Auditory Compensation (level-aware EQ). Reserved. */
    AUDITORY_COMPENSATION,

    /**
     * The Basshead's Benediction stage (tempered low-band lift with its per-track headroom `H_t`), first in the float
     * chain. Present while its resolution runs; content-shaping, so DSP_ACTIVE.
     */
    TEMPERED,

    /**
     * Iron Furnace resampler: the FFT-lowpass / polyphase / halfband cascade (the minimum-phase modes are the
     * minimum-phase transforms of the same stages). LOSSLESS_PROCESSING in all four modes, mode-qualified: held to
     * parity or better with libsoxr VHQ on the measures each mode is held to (L1 amended, L4). A transform, never
     * bijective; not a content-shaping stage.
     */
    RESAMPLER_IRON_FURNACE,

    /** PcmPacker float → int conversion at < 32-bit width, TPDF dithered. */
    PCM_PACKER_DITHERED,

    /** PcmPacker float → int32 (S32_LE). Precision headroom; no quantization loss. */
    PCM_PACKER_S32_LE,

    /** ApplyGain integer multiply-and-truncate at < 32-bit width, TPDF dithered. */
    APPLY_GAIN_DITHERED,

    /** ApplyGain int32 multiply (S32_LE + DVC). No truncation but still a gain operation. */
    APPLY_GAIN_S32,

    /** Per-channel gain trim. Same mechanism as DVC; orthogonal axis. */
    CHANNEL_BALANCE,

    /** Living Gain / DVC. Classified by the gain-stage quantization tier (LP). */
    DVC_GAIN,

    /** Audio focus ducking via the same ApplyGain mechanism. */
    DUCKING,

    /** Integer bypass: format-matched source bytes pass to USB unchanged. */
    INTEGER_BYPASS,

    /** DSD Native: raw 1-bit PDM to RAW_DATA alt. */
    DSD_NATIVE,

    /** DoP transport: DSD over PCM, S24 container with marker bytes. */
    DOP_TRANSPORT,

    /**
     * PCM to native DSD delta-sigma modulation (the MODULATED_DSD policy)
     * Includes the unit's own sibling-family conversion (exact 147/80 front end for the
     * 48 kHz family), its halfband oversampling and its intrinsic -6.02 dB headroom: the
     * modulator is ONE stage, and no separate HEADROOM_APPLIER or RESAMPLER stage is ever in
     * a modulated chain. Terminal stage (format-specific, like DSD_NATIVE).
     */
    PCM_TO_DSD_MODULATION,
}

/**
 * Per-stage tier classification. Four primary tiers (BIT_PERFECT, LOSSLESS_PROCESSING,
 * DSP_ACTIVE and DSD_MODULATED); the `_ATT` suffix that
 * appears in [RenderFidelity] is added orthogonally by the fidelity computer
 * based on `StructuralTruth.dvcEnabled`, NOT by this table.
 */
enum class StageTier {
    /** Bijective per channel; no information lost. */
    BIT_PERFECT,

    /** Perceptually transparent; sub-audibility transformation. */
    LOSSLESS_PROCESSING,

    /** Interpretive content shaping; frequency or stereo image alteration. */
    DSP_ACTIVE,

    /**
     * PCM modulated to DSD by the Engine's own delta-sigma unit: not bijective, not interpretive
     * shaping, not perceptual-transparency processing - its own tier. It dominates every
     * other tier in aggregation (the chain is the modulated chain; the badge is never a sub-badge).
     */
    DSD_MODULATED,
}
