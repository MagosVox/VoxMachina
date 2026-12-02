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
import com.voxmachinaaudio.player.audio.device.DeviceQuirkProfile
import com.voxmachinaaudio.player.audio.device.DeviceQuirkRegistry
import com.voxmachinaaudio.player.common.WideOutputTarget

/**
 * The Wide pair a source is conformed to: the output rate and the depth axis, resolved ONCE.
 *
 * [rateHz] is what every Wide classify site requests: the target's rate, or - when the target names none, or
 * names a rate this connection's DAC refused - the scan baseline (Wide Auto).
 * [depthBits] is the target's depth (null = Auto: the highest witnessed depth, `RegimeRanker.rankWide`).
 * [effectiveTarget] is the target with a refused rate cleared to Auto - what the classifier's consumption
 * and witness filters read, so a refused rate is never opened and never filters alternates.
 */
internal data class WideOutputPair(
    val rateHz: Int,
    val depthBits: Int?,
    val effectiveTarget: WideOutputTarget,
)

/**
 * The one resolver of the Wide output pair, read by every site that classifies under Wide - PCM and DSD,
 * cold start, prewarm, the baseline re-classify and the DSP-coercion fallback.
 *
 * A chosen rate the DAC refused on this connection ([refusedRatesHz], the connection's
 * `provisionalRejectedRates`) is never opened: it resolves Auto, the scan baseline, for the rest of the
 * connection. The baseline can never be refused - it is the rate
 * the scan opened, and rule E of `computeRateSwitchMode` precedes the refused set's only writer - so the
 * Auto pair is always reachable.
 *
 * Pure. The scan-time spec and the probe classify do not call it.
 */
internal fun resolveWideOutputPair(
    target: WideOutputTarget,
    scanBaselineRateHz: Int,
    refusedRatesHz: Set<Int>,
): WideOutputPair {
    val effective = if (target.rateHz != null && target.rateHz in refusedRatesHz) target.copy(rateHz = null) else target
    return WideOutputPair(
        rateHz = effective.rateHz ?: scanBaselineRateHz,
        depthBits = effective.depthBits,
        effectiveTarget = effective,
    )
}

/** A complete pair admitted on this descriptor at its own declared transport shape. */
internal data class WidePcmWitness(
    val profile: DescriptorProfile,
    val rateHz: Int,
    val channelCount: Int,
)

/**
 * Whether an alternate's channel count is a witnessed one: a UAC2 hint of 0 or beyond 16 is recorded
 * as stereo with `channelCountAssumed`, and no Wide pair rests on an assumed channel count. The one
 * predicate the door, the picker and the runtime classifier share.
 */
internal fun wideProfileIsWitnessed(profile: DescriptorProfile): Boolean =
    !profile.channelCountAssumed && profile.channelCount > 0

/** Which axes of the saved Wide pair a source actually consumes. */
internal data class WideConsumedAxes(val rate: Boolean, val depth: Boolean) {
    val any: Boolean get() = rate || depth

    companion object {
        val NONE = WideConsumedAxes(rate = false, depth = false)
    }
}

/**
 * The one statement of which Wide axes a source consumes: the
 * classifier's witness filter and the picker's "tracks are skipped" line both read it. Every source consumes
 * the same axes - a PCM source and the DSD-to-PCM fallback alike (DSD under Wide always
 * resolves to the pair):
 *
 * - Depth: consumed whenever the target names one.
 * - Rate: consumed when the target's rate is set and not refused ([refusedRatesHz]; a refused rate reads as Auto).
 *
 * Callers apply this only under the Wide policy.
 */
internal fun wideConsumedAxes(target: WideOutputTarget, refusedRatesHz: Set<Int>): WideConsumedAxes =
    WideConsumedAxes(
        rate = target.rateHz != null && target.rateHz !in refusedRatesHz,
        depth = target.depthBits != null,
    )

/**
 * Wide's capability projection, not source admission. Probe each alternate independently, at its
 * own declared channel count, and keep a witness only where that count IS the Wide wire at the witness's
 * rate ([wideWireChannelCount]): the classifier plays every source on that one
 * wire, so a pair carried only by a multichannel alternate, or - on a DAC with a stereo alternate - only by a mono
 * one, is never a Wide pair. A mono-only DAC keeps its mono pairs. [profiles] is the DAC's full list and [quirkProfile]
 * its quirk, as the picker, the door and the classifier each hold them. Extra rates let a saved continuous-range value
 * join the same admitted view without expanding the entire range into picker entries.
 */
internal fun widePcmCapabilityWitnesses(
    profiles: List<DescriptorProfile>,
    quirkProfile: DeviceQuirkProfile = DeviceQuirkRegistry.DEFAULT,
    extraRatesHz: List<Int> = emptyList(),
): List<WidePcmWitness> {
    // Retain Wide's global ladder: another alternate's advertised rate can fall inside
    // this alternate's continuous range. Admission still belongs to one descriptor.
    val rates = (profiles.flatMap { it.sampleRates + listOfNotNull(it.continuousRange?.first,
        it.continuousRange?.last) } + extraRatesHz).filter { it > 0 }.distinct()
    val wireByRate = HashMap<Int, Int>()
    return profiles.flatMap { profile ->
        // An alternate whose channel count the scanner assumed (a UAC2 hint of 0 or beyond 16,
        // recorded as stereo) carries no witness: no pair rests on an assumed channel count.
        if (!wideProfileIsWitnessed(profile)) return@flatMap emptyList()
        val channels = profile.channelCount
        rates.mapNotNull { rate ->
            if (channels != wireByRate.getOrPut(rate) { wideWireChannelCount(profiles, rate, quirkProfile) }) return@mapNotNull null
            RegimeAdmissionFilter.admit(listOf(profile), rate, channels, quirkProfile)
                .admitted.firstOrNull()?.let { WidePcmWitness(it.profile, rate, channels) }
        }
    }
}

/**
 * Same witnessed pairs as the picker. Auto/Auto remains a lawful reset, including on a DSD-only
 * DAC; actual track admission still decides whether a selected pair fits that source's channels.
 */
internal fun wideOutputTargetIsAdmissible(
    target: WideOutputTarget,
    profiles: List<DescriptorProfile>,
    quirkProfile: DeviceQuirkProfile = DeviceQuirkRegistry.DEFAULT,
): Boolean {
    if (target == WideOutputTarget.AUTO) return true
    return widePcmCapabilityWitnesses(profiles, quirkProfile, listOfNotNull(target.rateHz)).any { witness ->
        (target.rateHz == null || witness.rateHz == target.rateHz) &&
            (target.depthBits == null || witness.profile.bitResolution == target.depthBits)
    }
}

/**
 * The channel count of Wide's one wire on this DAC: the mono wire is
 * keyed to the DAC, never to the rate. A DAC with ANY stereo alternate anywhere in its profile list - a PCM alternate
 * of channelCount 2, or the admission filter's unspecified-0 convention, at any rate - ALWAYS has a stereo wire (2);
 * a Wide rate only its mono alternate carries is then refused typed by the classifier's own admission
 * (`NO_CHANNEL_MATCH`), never silently played as mono. The wire is MONO (1) only for a DAC with no stereo alternate
 * at all, and only when a channelCount == 1 alternate is viable at [rateHz] and the quirk; else 2, so the typed
 * `NO_CHANNEL_MATCH` / rate refusal still fires.
 *
 * [allProfiles] is the DAC's FULL, unfiltered profile list - never the classifier's witness-filtered
 * `candidateProfiles` pool, so an assumed-stereo alternate a consuming Wide pin filters out still makes the wire stereo.
 * Depends on the DAC and the pair only, never on the source: every source is conformed to this one shape.
 * The classifier's predicate; the picker reads this same one through [widePcmCapabilityWitnesses]. Pure.
 */
internal fun wideWireChannelCount(
    allProfiles: List<DescriptorProfile>,
    rateHz: Int,
    quirkProfile: DeviceQuirkProfile = DeviceQuirkRegistry.DEFAULT,
): Int {
    val hasStereoAlternate = allProfiles.any {
        it.formatType != DescriptorProfile.FORMAT_TYPE_RAW_DATA && (it.channelCount == 2 || it.channelCount == 0)
    }
    if (hasStereoAlternate) return 2
    val monoProfiles = allProfiles.filter { it.channelCount == 1 }
    val monoViable = monoProfiles.isNotEmpty() &&
        RegimeAdmissionFilter.admit(
            profiles = monoProfiles,
            requestedSampleRateHz = rateHz,
            requestedChannelCount = 1,
            quirkProfile = quirkProfile,
        ).admitted.isNotEmpty()
    return if (monoViable) 1 else 2
}

/**
 * Whether the DAC offers no PCM output at all: a NON-EMPTY list whose every alternate is RAW
 * (the admission filter's Stage 2b predicate, `formatType != RAW_DATA`). An EMPTY list is unread, not PCM-less - the DAC's
 * outputs have not been witnessed, so it is never reported PCM-less. The one statement the classifier's DSD-to-PCM
 * refusal ([TrackRejectionReason.WIDE_NO_PCM_OUTPUT]) and the Wide policy row read.
 */
internal fun dacOffersNoPcmOutput(profiles: List<DescriptorProfile>): Boolean =
    profiles.isNotEmpty() && profiles.all { it.formatType == DescriptorProfile.FORMAT_TYPE_RAW_DATA }
