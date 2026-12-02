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

import com.voxmachinaaudio.player.audio.DescriptorProfile
import com.voxmachinaaudio.player.audio.dsd.DsdCapabilityScanner
import com.voxmachinaaudio.player.audio.dsd.DsdRate
import com.voxmachinaaudio.player.common.FidelityPolicy

/**
 * Routes DSD sources to the appropriate transport path based on fidelity policy
 * and DAC capabilities.
 *
 * Implements the DSD policy:
 * - **BIT_PERFECT**: Native DSD only. Reject if DAC lacks native DSD alt.
 * - **SOURCE_MATCHING**: Three-tier cascade: Native → DoP → PCM fallback.
 * - **WIDE**: Single route: PCM decimation to the Wide pair - never Native, never DoP. The rate is the Wide pair's, resolved by the classifier; the router names only the route.
 * - **MODULATED_DSD**: Native DSD only, stereo only; no DoP, no PCM tail.
 *
 * The cascade is sequential, not ranked. Native > DoP > PCM is fixed policy.
 *
 * Testable in isolation — no Android dependencies.
 */
object DsdRegimeRouter {

    /** The route's nominal PCM rate under WIDE; never opened - the classifier replaces it with the Wide pair. */
    private const val WIDE_PLACEHOLDER_RATE_HZ = 44100

    /**
     * Route a DSD source to the best available transport path.
     *
     * @param dsdRate DSD rate classification of the source.
     * @param policy Active fidelity policy.
     * @param dacProfile DSD capabilities of the connected DAC.
     * @return Routing decision with transport path details.
     */
    fun route(
        dsdRate: DsdRate,
        policy: FidelityPolicy,
        dacProfile: DsdCapabilityScanner.DacDsdProfile,
        preferDopOverNative: Boolean = false,
        channelCount: Int = 2,
    ): DsdRouteResult {
        return when (policy) {
            FidelityPolicy.BIT_PERFECT -> routeBitPerfect(dsdRate, dacProfile, channelCount)
            FidelityPolicy.SOURCE_MATCHING -> routeCascade(dsdRate, dacProfile, preferDopOverNative)
            FidelityPolicy.WIDE -> routeWide(dsdRate)
            FidelityPolicy.MODULATED_DSD -> routeModulatedDsd(dsdRate, dacProfile, channelCount)
            FidelityPolicy.HERETICAL -> error("unreachable — HERETICAL forks at the service; the engine never receives it")
            FidelityPolicy.PENITENT -> error("unreachable — PENITENT forks at the service before reaching engine regime routing")
        }
    }

    /**
     * BIT_PERFECT: native DSD only. DoP is a transport encoding (PCM container),
     * not native delivery. Reject if DAC lacks native DSD alt.
     *
     * Two rejections live here under BIT_PERFECT policy:
     *  - [TrackRejectionReason.NO_NATIVE_DSD] — DAC has no native DSD alt for the
     *    declared rate.
     *  - [TrackRejectionReason.MULTICHANNEL_DSD_NOT_BIT_PERFECT] — source declares
     *    `channelCount > 2`. Bit-perfect delivery of multichannel DSD requires
     *    per-channel native streams that exceed standard stereo native-DSD alt
     *    capability; DoP is intrinsically stereo. Downmix is admissible under
     *    WIDE / SOURCE_MATCHING via existing channel-downmix machinery, never
     *    under BIT_PERFECT.
     *
     * Under SOURCE_MATCHING (and WIDE, which decimates directly) the route never reaches
     * either rejection. Humanization logic depends on this invariant.
     */
    private fun routeBitPerfect(
        dsdRate: DsdRate,
        dacProfile: DsdCapabilityScanner.DacDsdProfile,
        channelCount: Int,
    ): DsdRouteResult {
        // Multichannel DSD under BP is doctrinally inadmissible.
        // The check fires before native-rate matching so the rejection reason names
        // the policy-level mismatch rather than the capability mismatch (Charter B2).
        if (channelCount > 2) {
            return DsdRouteResult.Rejected(
                TrackRejectionReason.MULTICHANNEL_DSD_NOT_BIT_PERFECT
            )
        }
        // Tier 1: Native DSD
        if (dsdRate in dacProfile.nativeDsdRates) {
            val profile = dacProfile.nativeProfiles[dsdRate]
                ?: error("DSD profile map inconsistency: $dsdRate in nativeDsdRates but absent from nativeProfiles — scan() invariant violated")
            return DsdRouteResult.Native(dsdRate, profile)
        }
        // No fallback under BIT_PERFECT — reject
        return DsdRouteResult.Rejected(TrackRejectionReason.NO_NATIVE_DSD)
    }

    /**
     * MODULATED_DSD: a DSD FILE under the creed is carried native or refused typed:
     * native through the creed's OWN alternate lookup
     * ([DsdCapabilityScanner.DacDsdProfile.creedNativeProfile], the advertised alternate when one exists),
     * or `Rejected(NO_NATIVE_DSD)` when the rate is not natively credited or has no alternate. It does not call
     * [tryNative], which is the sacred three's first-alternate read and stays theirs. No [tryDoP] (DoP
     * acceptance is unwitnessable), no PCM tail (a DSD file is never decimated under the creed).
     * `preferDopOverNative` is deliberately not a parameter: the override is collapsed to Auto
     * by the classifier under the creed. Multichannel DSD is refused as
     * [TrackRejectionReason.MODULATED_DSD_UNDELIVERABLE] (the creed outputs stereo native DSD
     * only).
     */
    private fun routeModulatedDsd(
        dsdRate: DsdRate,
        dacProfile: DsdCapabilityScanner.DacDsdProfile,
        channelCount: Int,
    ): DsdRouteResult {
        if (channelCount > 2) {
            return DsdRouteResult.Rejected(TrackRejectionReason.MODULATED_DSD_UNDELIVERABLE)
        }
        // The creed resolves the alternate through ITS OWN lookup (the advertised alternate when one exists);
        // tryNative is the sacred three's first-alternate read and stays theirs.
        if (dsdRate !in dacProfile.nativeDsdRates) return DsdRouteResult.Rejected(TrackRejectionReason.NO_NATIVE_DSD)
        val profile = dacProfile.creedNativeProfile(dsdRate)
            ?: return DsdRouteResult.Rejected(TrackRejectionReason.NO_NATIVE_DSD)
        return DsdRouteResult.Native(dsdRate, profile)
    }

    /**
     * WIDE: every DSD source is decimated to the Wide pair (a single-route policy, in the shape of
     * [routeModulatedDsd]): no Native, no DoP, whatever the DAC advertises. The [DsdRouteResult.PcmFallback]
     * rate is a placeholder - the classifier resolves the pair (`resolveWideOutputPair`) and re-enters PCM
     * classification at it. `preferDopOverNative` is deliberately not a parameter: the override does not act
     * under Wide.
     */
    private fun routeWide(dsdRate: DsdRate): DsdRouteResult =
        DsdRouteResult.PcmFallback(dsdRate, WIDE_PLACEHOLDER_RATE_HZ)

    /**
     * SOURCE_MATCHING: three-tier cascade.
     * Default order: Native → DoP → PCM decimation. First available wins.
     * When [preferDopOverNative] is true, order becomes: DoP → Native → PCM.
     */
    private fun routeCascade(
        dsdRate: DsdRate,
        dacProfile: DsdCapabilityScanner.DacDsdProfile,
        preferDopOverNative: Boolean,
    ): DsdRouteResult {
        return if (preferDopOverNative) {
            tryDoP(dsdRate, dacProfile)
                ?: tryNative(dsdRate, dacProfile)
                ?: DsdRouteResult.PcmFallback(dsdRate, 44100)
        } else {
            tryNative(dsdRate, dacProfile)
                ?: tryDoP(dsdRate, dacProfile)
                ?: DsdRouteResult.PcmFallback(dsdRate, 44100)
        }
    }

    private fun tryNative(
        dsdRate: DsdRate,
        dacProfile: DsdCapabilityScanner.DacDsdProfile,
    ): DsdRouteResult.Native? {
        if (dsdRate !in dacProfile.nativeDsdRates) return null
        val profile = dacProfile.nativeProfiles[dsdRate] ?: return null
        return DsdRouteResult.Native(dsdRate, profile)
    }

    private fun tryDoP(
        dsdRate: DsdRate,
        dacProfile: DsdCapabilityScanner.DacDsdProfile,
    ): DsdRouteResult.DoP? {
        if (dsdRate !in dacProfile.dopCapableRates) return null
        val profile = dacProfile.dopProfiles[dsdRate] ?: return null
        val carrierRateHz = com.voxmachinaaudio.player.audio.dsd.DopPacker.carrierRateHz(dsdRate.bitRateHz)
        return DsdRouteResult.DoP(dsdRate, profile, carrierRateHz)
    }
}

/**
 * Result of DSD regime routing. Each variant carries the information needed
 * by the session factory to create the appropriate session.
 */
sealed interface DsdRouteResult {
    /** DSD-native alt available. Raw bitstream to DAC. BIT_PERFECT fidelity. */
    data class Native(val dsdRate: DsdRate, val profile: DescriptorProfile) : DsdRouteResult

    /** DoP via PCM alt at carrier rate. LOSSLESS_PROCESSING fidelity. */
    data class DoP(
        val dsdRate: DsdRate,
        val profile: DescriptorProfile,
        val carrierRateHz: Int,
    ) : DsdRouteResult

    /** DSD→PCM decimation. Lossy conversion. Re-enters PCM classifier. */
    data class PcmFallback(val dsdRate: DsdRate, val targetRateHz: Int) : DsdRouteResult

    /** No viable path. Track rejected. */
    data class Rejected(val reason: TrackRejectionReason) : DsdRouteResult
}
