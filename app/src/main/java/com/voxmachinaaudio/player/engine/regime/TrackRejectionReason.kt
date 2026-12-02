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

package com.voxmachinaaudio.player.engine.regime

/**
 * Named cause for explicit track rejection.
 *
 * Policy outcome, not malfunction. Each value represents a specific
 * admission failure — the first stage that produced zero survivors.
 *
 * Charter Laws:
 * - B2 (Reasons named): every rejection carries a machine-actionable reason.
 * - D3 (Enum types for classified states): enum, not string — exhaustive matching enforced.
 * - I.1 (Build for truth): no "unknown" reason. Fail at the seam that failed.
 * - VI.1 (No silent fallback): rejection is explicit, never swallowed.
 * - P4 (No fabrication): unknown = null; absent > fabricated.
 */
enum class TrackRejectionReason {
    /** No descriptor profiles were provided to the classifier. */
    NO_PROFILES_AVAILABLE,

    /** All profiles were removed by the device blacklist. */
    ALL_EXCLUDED_BY_BLACKLIST,

    /** No profile supports the requested sample rate. */
    NO_SAMPLE_RATE_MATCH,

    /** No profile matches the requested channel count. */
    NO_CHANNEL_MATCH,

    /** No known packer exists for surviving subslot/bitResolution combos. */
    NO_KNOWN_PACKER,

    /** Nominal packet length exceeds maxPacketSize for all survivors. */
    PACKET_GEOMETRY_EXCEEDED,

    /** Byte-capped decode buffer provides insufficient headroom at this rate. */
    INSUFFICIENT_BUFFER_HEADROOM,

    /** BIT_PERFECT — no candidate delivers source format exactly. */
    NO_EXACT_REGIME,

    /** BIT_PERFECT — source is lossy (MP3, AAC, etc.). Bit-perfect delivery
     *  requires a lossless or uncompressed source. */
    LOSSY_NOT_BIT_PERFECT,

    /** DSD source under BIT_PERFECT — DAC has no native DSD alternate setting.
     *  DoP is not acceptable under BIT_PERFECT (transport encoding, not native). */
    NO_NATIVE_DSD,

    /** DSD source with `channelCount > 2` under BIT_PERFECT — bit-perfect delivery
     *  of multichannel DSD requires per-channel native DSD streams which exceed
     *  standard 2-channel DAC native-DSD alt-setting capability. DoP is intrinsically
     *  stereo (16-bit-pair-per-channel encoding presumes a stereo carrier). Downmix
     *  to stereo is admissible under WIDE_SIGNAL_PATH or SOURCE_MATCHING via the
     *  existing channel-downmix machinery (`MultichannelToStereoPcmSource` etc.),
     *  but not under BIT_PERFECT.
     *
     *  The mismatch is surfaced explicitly per Charter B2, never silently routed
     *  through DoP on a capable DAC. */
    MULTICHANNEL_DSD_NOT_BIT_PERFECT,

    /** DSD source — DAC has no PCM alt at the required DoP carrier rate
     *  (176.4kHz for DSD64, 352.8kHz for DSD128, 705.6kHz for DSD256). */
    NO_DOP_CARRIER,

    /** DSD source forced to PCM fallback (by EQ or digital volume), but the DAC
     *  advertises no PCM rates at all. Any DAC with at
     *  least one PCM rate is accepted; this fires only on a PCM-incapable device.
     *  The user can resolve this by disabling digital volume and EQ to enable a
     *  direct DSD transport. */
    DSD_NO_FALLBACK_RATE,

    /**
     * `WIDE` policy, DSD source: the DAC offers no Wide pair - no witnessed PCM output alternate (or no scan
     * baseline to name the Auto rate from) - so a DSD track cannot be conformed to the one PCM output Wide holds.
     * Wide never falls back to native DSD or DoP (its creed is one PCM output, DSD included), so the track is
     * refused typed and never silenced (charter VI.1).
     */
    WIDE_NO_PCM_OUTPUT,

    /**
     * `WIDE` policy: the source's channel layout has no stereo mixdown. Under Wide every source plays in
     * stereo at the Wide pair - mono fanned out, 3.0 and 5.1 mixed down - so a layout the Engine cannot
     * mix down (anything else beyond stereo, e.g. 4 or 8 channels) is refused typed, never played wrongly.
     */
    WIDE_NO_STEREO_MIXDOWN,

    /** Wide's selected depth has no jointly admitted PCM alternate at the effective output rate. */
    WIDE_OUTPUT_TARGET_CONFLICT,

    /**
     * `MODULATED_DSD` policy - the creed cannot carry this source.
     *
     * MULTICHANNEL ONLY, plus the caller-defect refusals: multichannel DSD under the creed (stereo
     * native DSD only; the E32 reason names Bit Perfect and would be false here), a PCM source
     * whose channel layout has no stereo downmix, and the two inputs the creed's PCM arm cannot be
     * classified without (a source format, a target rate). A DSD file whose rate the DAC does not
     * carry natively is refused as [NO_NATIVE_DSD] - that cause is true under the creed as well.
     * The PCM causes each have their own reason below ([MODULATED_DSD_NO_NATIVE_ALT],
     * [MODULATED_DSD_SOURCE_RATE_FAMILY], [MODULATED_DSD_OVERSAMPLING_FLOOR]).
     *
     * Charter VI.1 (no silent fallback): refusal, never degradation.
     */
    MODULATED_DSD_UNDELIVERABLE,

    /**
     * `MODULATED_DSD` policy, PCM source: the DAC has no native DSD alternate at the creed's target
     * rate. The creed never ranks a PCM alternate, so without
     * that alternate there is nothing to carry the modulated stream. The cause is the DAC's and the
     * policy's together (charter B2): the copy names the creed and the missing alternate.
     */
    MODULATED_DSD_NO_NATIVE_ALT,

    /**
     * `MODULATED_DSD` policy, PCM source: the source rate is outside the two families the modulator
     * converts exactly (44.1 kHz x 2^i and 48 kHz x 2^i, i in -2..4; e.g. 32 kHz, 37.8 kHz, 50 kHz,
     * 64 kHz). Generalising the rational stage to any ratio is a coda, not a silent approximation.
     */
    MODULATED_DSD_SOURCE_RATE_FAMILY,

    /**
     * `MODULATED_DSD` policy, PCM source: the target DSD rate is below the modulator's minimum
     * oversampling ratio (target rate / source rate < 8) for this source rate, e.g. 705.6 kHz or
     * 768 kHz PCM into DSD64. The track is refused typed rather than modulated badly.
     */
    MODULATED_DSD_OVERSAMPLING_FLOOR,
    ;

    /**
     * True for the four `MODULATED_DSD` refusals: the reasons that exist only
     * under the creed. An EXHAUSTIVE `when` over every reason, so a new reason cannot be left unclassed
     * (the compiler refuses the build). [NO_NATIVE_DSD] is false here because the reason is shared with
     * BIT_PERFECT (the policy is not carried by the reason); the creed's DSD-FILE refusal is classed by
     * [isCreedRefusal], which is told whether the creed is the live policy.
     */
    val isModulatedDsdRefusal: Boolean
        get() = when (this) {
            MODULATED_DSD_UNDELIVERABLE,
            MODULATED_DSD_NO_NATIVE_ALT,
            MODULATED_DSD_SOURCE_RATE_FAMILY,
            MODULATED_DSD_OVERSAMPLING_FLOOR -> true

            NO_PROFILES_AVAILABLE,
            ALL_EXCLUDED_BY_BLACKLIST,
            NO_SAMPLE_RATE_MATCH,
            NO_CHANNEL_MATCH,
            NO_KNOWN_PACKER,
            PACKET_GEOMETRY_EXCEEDED,
            INSUFFICIENT_BUFFER_HEADROOM,
            NO_EXACT_REGIME,
            LOSSY_NOT_BIT_PERFECT,
            NO_NATIVE_DSD,
            MULTICHANNEL_DSD_NOT_BIT_PERFECT,
            NO_DOP_CARRIER,
            DSD_NO_FALLBACK_RATE,
            WIDE_OUTPUT_TARGET_CONFLICT,
            WIDE_NO_PCM_OUTPUT,
            WIDE_NO_STEREO_MIXDOWN -> false
        }

    /**
     * True when this refusal is the creed's own: one of the four `MODULATED_DSD` reasons, or - only when
     * [underCreed] (the creed is the live policy) - [NO_NATIVE_DSD], which is how a DSD FILE the DAC cannot
     * carry natively is refused under the creed (the router returns it; the creed has no DoP tail). The
     * rejection ladder derives its creed-kind verdict from the window of pushed causes with this
     * predicate, so a run of refusals that are ALL the creed's halts with the creed's own words.
     */
    fun isCreedRefusal(underCreed: Boolean): Boolean =
        isModulatedDsdRefusal || (underCreed && this == NO_NATIVE_DSD)
}
