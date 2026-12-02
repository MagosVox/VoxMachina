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
 * Engine-computed classification of render integrity.
 * Computed once at pipeline assembly time.
 * Never computed by a consumer.
 *
 * Sub-charter Law SR4, Law F1, Law F2.
 *
 * sharpened quantization doctrine:
 * BIT_PERFECT is reachable only via integer bypass with format-matched
 * source/DAC and zero processing, OR via DSD Native to a DSD-capable DAC.
 * Any quantization step (float→int conversion at PcmPacker, multiply +
 * truncation at the gain stage, bit depth reduction) disqualifies
 * BIT_PERFECT and produces at least LOSSLESS_PROCESSING. Dither is the
 * optimal technique within a quantization step, not a separate transform
 * — its presence or absence does not change the tier classification.
 */
enum class RenderFidelity {
    /**
     * Signal delivered to DAC without alteration.
     * ALL conditions must hold:
     *   source rate == output rate
     *   no channel transforms
     *   no headroom applied
     *   no DSP active
     *   no quantization step (only reachable via integer
     *     bypass with no DVC, or DSD Native to a DSD-capable DAC)
     */
    BIT_PERFECT,

    /**
     * Originally: BIT_PERFECT policy active but digital volume toggle is ON.
     * The engine matched formats exactly but the signal is digitally attenuated.
     *
     * This tier is **structurally unreachable**
     * under the sharpened quantization doctrine. DVC engagement always
     * involves a multiply followed by truncation back to the output integer
     * width — that truncation is itself a quantization step, which sets
     * `quantized = true` and routes the resolver through the
     * LOSSLESS_PROCESSING_ATT branch. The tier is **preserved**
     * as a defined slot
     * for any future feature that might need a "DVC-only attenuation with
     * no other processing" classification — e.g. a hypothetical zero-
     * quantization gain stage, or a hardware DAC that performs the multiply
     * itself. The enum value is not retired.
     */
    DIGITALLY_ATTENUATED,

    /**
     * Perceptually transparent transformations applied (audiophile convention;
     * see Codex Machina Entry XXI "On Losslessness" for the doctrinal
     * distinction from strict information-theoretic losslessness).
     *
     * The signal is mathematically faithful within the threshold of human
     * perception but not strictly bijective — sub-LSB information may be
     * discarded during quantization, bandwidth above the new Nyquist may be
     * discarded during resampling, and gain operations may modify sample
     * values even when the modification is transparent.
     *
     * At least one of:
     *   resampling occurred (the Iron Furnace cascade in any of its four modes; the tier is mode-qualified,
     *     held to parity or better with libsoxr VHQ on the measures that mode is held to)
     *   channel transform applied
     *   headroom attenuation applied
     *   quantization step occurred (float→int at
     *     PcmPacker, multiply+truncate at the gain stage; Honest Quantization
     *     §PK1 + II: both sites dithered via TPDF, ~−141 dBFS noise floor)
     *
     * No interpretive content shaping (no DSP_ACTIVE stages).
     */
    LOSSLESS_PROCESSING,

    /** Lossless processing + digital volume toggle ON. */
    LOSSLESS_PROCESSING_ATT,

    /**
     * DSP modules active.
     * Takes precedence over LOSSLESS_PROCESSING.
     */
    DSP_ACTIVE,

    /** DSP active + digital volume toggle ON. */
    DSP_ACTIVE_ATT,

    /**
     * PCM modulated to native DSD by the Engine's delta-sigma unit (the MODULATED_DSD
     * policy): its own tier,
     * never a sub-badge of DSP_ACTIVE, which would conflate EQ'd PCM with modulated PCM.
     *
     * Badge text "DSD MODULATED". APPENDED as the SEVENTH value: the widget persists this
     * enum's ordinal, so no existing ordinal may move. Hardcoded at
     * `SessionFactory.createModulatedDsdSession`, never derived from the live policy; the
     * aggregator reaches it only through the modulation stage's own tier. No `_ATT` twin:
     * digital volume is refused under the policy that produces this tier.
     */
    DSD_MODULATED,
}
