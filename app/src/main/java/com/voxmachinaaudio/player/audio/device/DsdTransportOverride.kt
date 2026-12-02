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

package com.voxmachinaaudio.player.audio.device

import com.voxmachinaaudio.player.audio.dsd.DsdRate
import com.voxmachinaaudio.player.common.FidelityPolicy
import com.voxmachinaaudio.player.common.honoursDsdTransportOverride

/**
 * DSD transport override.
 *
 * The user's per-DAC declaration of how DSD sources should be transported
 * to this specific DAC. Replaces the prior global `preferDopOverNative`
 * boolean with a richer, per-DAC choice that includes "force DoP", "force
 * DoP up to a ceiling rate", and "force PCM at a configured rate".
 *
 * The four modes are mutually exclusive. `Auto` carries the prior
 * `preferDoP` boolean as a sub-checkbox so users who want soft DoP
 * preference get the same behavior as before, just selected via this
 * sealed type instead of a separate global setting.
 *
 * Force modes are **contained heresies** when combined with the
 * `BIT_PERFECT` fidelity policy: the user explicitly declares intent and
 * the engine confesses the cost on the fidelity badge (LP for DoP,
 * DSP_ACTIVE for PCM). EQ is intentionally NOT a heresy because it
 * forces the float pipeline upstream of the BP routing decision —
 * there's nothing to "confess" because BP is unreachable in the first
 * place. See Codex Entry III.
 *
 * Persisted per `(vendorId, productId)` via [DsdOverrideStore]. VID/PID
 * coarseness across hardware revisions or firmware personalities is a
 * known vendor-side limitation, out of scope for Vox to disambiguate.
 *
 */
sealed class DsdTransportOverride {
    /**
     * Soft routing — Vox picks the best transport per the configured
     * fidelity policy. The optional [preferDoP] boolean reorders the
     * SOURCE_MATCHING cascade to try DoP before Native (still falls
     * through to Native if DoP unavailable). This is the default and
     * preserves all prior behavior.
     */
    data class Auto(val preferDoP: Boolean) : DsdTransportOverride()

    /**
     * Hard DoP — skip Native entirely, use DoP for any DSD rate the DAC
     * can carry, fall back to PCM at the DAC's highest advertised rate
     * if DoP is unavailable for the source rate. The "maniac case" of a
     * DAC whose Native DSD implementation is known-buggy or simply
     * distrusted.
     */
    data object ForceDoP : DsdTransportOverride()

    /**
     * Hard DoP with a ceiling — DoP only for source rates ≤ [maxDsdRate],
     * falling back to PCM at the **ceiling's natural DoP carrier rate**
     * (not the DAC's max) for higher sources. Honors the user's stated
     * CPU restraint: a ceiling of DSD128 means "I tolerate at most this
     * much processing per second," so the fallback rate stays at
     * 352.8 kHz instead of jumping to whatever the DAC's max is.
     *
     * If the natural carrier rate isn't advertised by the DAC, falls
     * through to the highest-admissible rate ≤ the carrier rate.
     */
    data class ForceDoPCeiling(val maxDsdRate: DsdRate) : DsdTransportOverride()

    /**
     * Hard PCM — always decimate + resample to [outputRateHz], skipping
     * Native and DoP entirely. The most CPU-restrained option for users
     * with weak phones who simply want playback at any cost.
     */
    data class ForcePcm(val outputRateHz: Int) : DsdTransportOverride()

    companion object {
        /** Default override when no per-DAC preference is stored. */
        val DEFAULT: DsdTransportOverride = Auto(preferDoP = false)

        /**
         * Encode an override to a compact string for DataStore persistence.
         * Format:
         *   `AUTO:false` / `AUTO:true`
         *   `FORCE_DOP`
         *   `FORCE_DOP_CEILING:DSD128`
         *   `FORCE_PCM:192000`
         */
        fun encode(override: DsdTransportOverride): String = when (override) {
            is Auto -> "AUTO:${override.preferDoP}"
            ForceDoP -> "FORCE_DOP"
            is ForceDoPCeiling -> "FORCE_DOP_CEILING:${override.maxDsdRate.name}"
            is ForcePcm -> "FORCE_PCM:${override.outputRateHz}"
        }

        /**
         * Decode an override from its string form. Returns [DEFAULT] on
         * any parse failure (defensive — invalid stored data doesn't
         * crash playback, it just falls back to Auto).
         */
        fun decode(encoded: String?): DsdTransportOverride {
            if (encoded.isNullOrEmpty()) return DEFAULT
            return try {
                val parts = encoded.split(":", limit = 2)
                when (parts[0]) {
                    "AUTO" -> Auto(preferDoP = parts.getOrNull(1)?.toBooleanStrictOrNull() ?: false)
                    "FORCE_DOP" -> ForceDoP
                    "FORCE_DOP_CEILING" -> {
                        val rateName = parts.getOrNull(1) ?: return DEFAULT
                        val rate = runCatching { DsdRate.valueOf(rateName) }.getOrNull() ?: return DEFAULT
                        ForceDoPCeiling(rate)
                    }
                    "FORCE_PCM" -> {
                        val rate = parts.getOrNull(1)?.toIntOrNull() ?: return DEFAULT
                        ForcePcm(rate)
                    }
                    else -> DEFAULT
                }
            } catch (_: Exception) {
                DEFAULT
            }
        }
    }
}

/**
 * The override that ACTS under [policy]: [stored] when the policy honours it
 * ([honoursDsdTransportOverride], Source Matching alone), else the collapsed value the classifier routes a
 * DSD file by - [DsdTransportOverride.DEFAULT], `Auto(preferDoP = false)`. The stored value is never written;
 * this is derived at each read, so leaving the policy restores the listener's choice untouched.
 *
 * Its readers: the classifier's collapse sites, the `StructuralTruth` record, and [dsdOverrideEditActs], through
 * which the divergence detector and the setter reach it under every policy.
 */
fun effectiveDsdTransportOverride(policy: FidelityPolicy, stored: DsdTransportOverride): DsdTransportOverride =
    if (policy.honoursDsdTransportOverride()) stored else DsdTransportOverride.DEFAULT

/**
 * Whether an edit of the override from [before] to [after] ACTS on a session under [policy]: the one decision
 * both the setter (cancel a pending swap) and the divergence detector (set the structural latch) share.
 *
 * The compare is on the EFFECTIVE values under EVERY policy.
 * Where the override cannot act (`WIDE`, `BIT_PERFECT`,
 * `MODULATED_DSD`) both effective values are `Auto(preferDoP = false)` and always equal: no transport cycle, no
 * swap cancel. Under `SOURCE_MATCHING`, the one policy that honours it, the effective value is the stored value
 * and any edit acts.
 */
internal fun dsdOverrideEditActs(policy: FidelityPolicy, before: DsdTransportOverride, after: DsdTransportOverride): Boolean =
    effectiveDsdTransportOverride(policy, before) != effectiveDsdTransportOverride(policy, after)
