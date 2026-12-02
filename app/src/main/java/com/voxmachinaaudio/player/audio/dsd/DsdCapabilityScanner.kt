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

package com.voxmachinaaudio.player.audio.dsd

import com.voxmachinaaudio.player.audio.DescriptorProfile
import com.voxmachinaaudio.player.audio.UsbIsoMath

/**
 * Detects DSD capabilities from scanned USB descriptor profiles.
 *
 * - **DSD Native**: Standards-based detection via `bmFormats` bit 31
 *   (`TYPE_I_RAW_DATA`) in the AS_GENERAL descriptor (UAC2 Audio Data Formats §2.3.1.7.5).
 *   No heuristic — PCM profile rates overlap DoP carrier rates, making heuristic detection
 *   unsafe (a 88200 Hz / 32-bit PCM alt is common hi-res PCM, not native DSD).
 *
 * - **DoP**: Inferred from PCM alternate settings (`bFormatType = TYPE_I_PCM`).
 *   An alt that supports a DoP carrier rate (176.4 kHz, 352.8 kHz, 705.6 kHz)
 *   with ≥24-bit subslot can carry DoP frames. The DAC detects markers automatically.
 */
object DsdCapabilityScanner {

    /**
     * DSD capability profile for a connected DAC.
     *
     * @param nativeDsdRates DSD rates supported via native DSD alt settings
     *   (standards-based: `bmFormats` bit 31 in AS_GENERAL descriptor).
     * @param dopCapableRates DSD rates playable via DoP, inferred from PCM alt
     *   settings that support the required carrier rate with ≥24-bit subslot.
     * @param dopProfiles Map from [DsdRate] to the [DescriptorProfile] to use for DoP.
     * @param nativeProfiles Map from [DsdRate] to the [DescriptorProfile] used for native DSD: the FIRST alternate
     *   that credits the rate, advertised or not. The sacred three read this map (the router's native arm), and its
     *   first-alternate-wins rule is unchanged since before the creed.
     * @param withheldNativeRates Every native rate the DAC ADVERTISES and the scanner did not credit, with its
     *   CERTAIN cause ([WithheldCause]). The Engine withholds an advertised capability only on absolute
     *   certainty; these two causes are the only ones, and a rate credited through any alternate is never here.
     * @param fallbackCreditedNativeRates The native rates in [nativeDsdRates] credited ONLY through alternates whose
     *   rate list is the Engine's own probe list ([DescriptorProfile.sampleRatesFromFallback]: the clock-range query
     *   failed), never through an alternate whose rates the device advertised. They stay in [nativeDsdRates] (the
     *   sacred three's crediting is unchanged) and are the one set the creed's target list leaves out
     *   ([com.voxmachinaaudio.player.engine.regime.modulatedRateDacRefusal]): the creed offers an ADVERTISED
     *   rate, never a guessed one. A rate any advertised alternate also credits is never here.
     * @param advertisedNativeProfiles The creed's lookup source: for each rate an ADVERTISED alternate credits, the
     *   first such alternate - never a fallback alternate. Read through [creedNativeProfile], never directly; a rate
     *   absent here is read from [nativeProfiles]. Empty by default.
     */
    data class DacDsdProfile(
        val nativeDsdRates: Set<DsdRate> = emptySet(),
        val dopCapableRates: Set<DsdRate> = emptySet(),
        val dopProfiles: Map<DsdRate, DescriptorProfile> = emptyMap(),
        val nativeProfiles: Map<DsdRate, DescriptorProfile> = emptyMap(),
        val withheldNativeRates: Map<DsdRate, WithheldCause> = emptyMap(),
        val fallbackCreditedNativeRates: Set<DsdRate> = emptySet(),
        val advertisedNativeProfiles: Map<DsdRate, DescriptorProfile> = emptyMap(),
    ) {
        /**
         * The native alternate the CREED resolves [rate] to: the first
         * alternate the device ADVERTISED for the rate and, only when none did, the first alternate that credits it
         * ([nativeProfiles]). The sacred three never call this; they read [nativeProfiles]. Null when no alternate
         * credits the rate.
         */
        fun creedNativeProfile(rate: DsdRate): DescriptorProfile? = advertisedNativeProfiles[rate] ?: nativeProfiles[rate]

        val hasDsdSupport: Boolean get() = nativeDsdRates.isNotEmpty() || dopCapableRates.isNotEmpty()

        /**
         * The DAC advertises native DSD ONLY in a container the Engine cannot send: nothing is credited and
         * every advertised native rate was withheld for [WithheldCause.CONTAINER]. The copy that says "no native
         * DSD" would blame the DAC for what is the Engine's own limit; the surfaces use this to say so truthfully.
         */
        val advertisesOnlyUnsendableNativeDsd: Boolean
            get() = nativeDsdRates.isEmpty() && withheldNativeRates.isNotEmpty() &&
                withheldNativeRates.values.all { it == WithheldCause.CONTAINER }
    }

    /**
     * Why an advertised native rate was not credited. Both causes are CERTAIN (arithmetic or what the sink can
     * send); a guess is never a cause.
     */
    enum class WithheldCause {
        /** Every alternate carrying the rate has an endpoint too small for its widest stereo packet (arithmetic). */
        GEOMETRY,

        /** The rate is advertised only in a container other than 32 bits per slot, the only one the sink can send. */
        CONTAINER,
    }

    /** DoP carrier rates mapped to DSD rates. */
    private val DOP_CARRIER_MAP = mapOf(
        176400 to DsdRate.DSD64,
        352800 to DsdRate.DSD128,
        705600 to DsdRate.DSD256,
        1411200 to DsdRate.DSD512,
        2822400 to DsdRate.DSD1024,
        5644800 to DsdRate.DSD2048,
    )

    /**
     * The only native-DSD container the Engine can send: 32 bits per slot (`NativeUsbByteSink` requires
     * `subslotSize == 4` for DSD_RAW). A RAW alternate in any other container (16-bit, 24-bit) is not
     * credited: its packed rates mean different DSD rates, and no transport path carries it.
     */
    const val NATIVE_DSD_SUBSLOT_BYTES = 4

    /** The wire rate of [dsdRate] in a native alternate whose slots are [subslotSize] bytes: bit rate / 8 / subslot. */
    fun packedRateHz(dsdRate: DsdRate, subslotSize: Int): Int = (dsdRate.bitRateHz / 8 / subslotSize).toInt()

    /**
     * The DSD rate a native alternate's advertised [packedRateHz] means in [subslotSize]-byte slots: the
     * inverse of [packedRateHz], `bit rate = packed rate x 8 x subslot size`. Null when it names no DSD rate.
     * The slot width is part of the key: 1 411 200 in 32-bit slots is DSD1024, in 16-bit slots DSD512.
     */
    fun nativeDsdRateOf(packedRateHz: Int, subslotSize: Int): DsdRate? =
        DsdRate.fromBitRateHz(packedRateHz.toLong() * 8L * subslotSize)

    /** The widest stereo packet [dsdRate] needs on [profile] fits its endpoint ([UsbIsoMath.packetGeometryFits]). */
    private fun stereoGeometryFits(profile: DescriptorProfile, dsdRate: DsdRate): Boolean =
        UsbIsoMath.packetGeometryFits(profile, packedRateHz(dsdRate, profile.subslotSize), 2)

    /**
     * Scan descriptor profiles for DSD capabilities.
     *
     * @param profiles All PCM profiles from the existing descriptor scanner.
     *
     * A native rate is credited on what the DAC advertises, DSD64 to DSD1024 on the same evidence, subject only
     * to the two CERTAIN gates: the 32-bit container and the packet geometry ([UsbIsoMath.packetGeometryFits]:
     * the endpoint must carry the widest stereo packet). A rate that fails a gate is absent from
     * [DacDsdProfile.nativeDsdRates] and recorded in [DacDsdProfile.withheldNativeRates] with its cause.
     *
     * A rate credited ONLY through alternates whose rate list the Engine substituted
     * ([DescriptorProfile.sampleRatesFromFallback]) is still credited (the sacred three read [DacDsdProfile.nativeDsdRates]
     * unchanged) and is also recorded in [DacDsdProfile.fallbackCreditedNativeRates], the set the creed leaves out.
     * [DacDsdProfile.nativeProfiles] stays first-alternate-wins for the sacred three; the creed's preference for an
     * advertised alternate over a fallback one for the same rate lives beside it, in
     * [DacDsdProfile.advertisedNativeProfiles].
     *
     * @return DSD capability profile for the DAC.
     */
    fun scan(profiles: List<DescriptorProfile>): DacDsdProfile {
        val dopCapable = mutableSetOf<DsdRate>()
        val dopProfiles = mutableMapOf<DsdRate, DescriptorProfile>()

        for (profile in profiles) {
            // DoP uses PCM alts only (marker bytes make it look like PCM to the DAC)
            if (profile.formatType == DescriptorProfile.FORMAT_TYPE_RAW_DATA) continue
            // DoP requires ≥24-bit subslot (3 bytes) for marker + 16 DSD bits
            if (profile.subslotSize < 3) continue

            for (rate in profile.sampleRates) {
                val dsdRate = DOP_CARRIER_MAP[rate] ?: continue
                if (dsdRate !in dopCapable) {
                    dopCapable.add(dsdRate)
                    dopProfiles[dsdRate] = profile
                }
            }
        }

        // Native DSD — primary path: standards-based via bmFormats bit 31 (FORMAT_TYPE_RAW_DATA)
        // in AS_GENERAL descriptor. UAC2 Audio Data Formats §2.3.1.7.5.
        val nativeDsd = mutableSetOf<DsdRate>()
        val nativeProfiles = mutableMapOf<DsdRate, DescriptorProfile>()
        val withheld = mutableMapOf<DsdRate, WithheldCause>()
        val creditedViaFallback = mutableSetOf<DsdRate>()
        val advertisedProfiles = mutableMapOf<DsdRate, DescriptorProfile>()
        for (profile in profiles) {
            if (profile.formatType != DescriptorProfile.FORMAT_TYPE_RAW_DATA) continue
            for (rate in profile.sampleRates) {
                // Slot width is part of the rate key. Only the 32-bit container can be sent: an alternate in any
                // other container advertises native rates that are withheld, with the container as the cause.
                val dsdRate = nativeDsdRateOf(rate, profile.subslotSize) ?: continue
                if (profile.subslotSize != NATIVE_DSD_SUBSLOT_BYTES) {
                    withheld.putIfAbsent(dsdRate, WithheldCause.CONTAINER)
                    continue
                }
                // A rate is credited only through an alternate that can carry its widest stereo packet; the
                // first such alternate wins, so a sibling RAW alternate that passes is preferred over an
                // earlier one that does not. A rate no alternate can carry is NOT credited: for every reader
                // it is the same as a DAC without that native rate (the classifier's cascade, the modulated
                // picker and the creed-witness trigger all follow from the set). GEOMETRY is the more specific
                // cause (the DAC does offer the sendable container), so it replaces a CONTAINER record.
                if (!stereoGeometryFits(profile, dsdRate)) {
                    withheld[dsdRate] = WithheldCause.GEOMETRY
                    continue
                }
                if (profile.sampleRatesFromFallback) creditedViaFallback.add(dsdRate) else advertisedProfiles.putIfAbsent(dsdRate, profile)
                // The first alternate wins for the sacred three, advertised or not: byte-identical to the scan
                // before the creed. The creed's advertised-preferring choice is recorded BESIDE it, never in place.
                if (dsdRate !in nativeDsd) {
                    nativeDsd.add(dsdRate)
                    nativeProfiles[dsdRate] = profile
                }
            }
        }
        // A rate credited through ANY alternate was not withheld.
        withheld.keys.removeAll(nativeDsd)
        // A rate any ADVERTISED alternate credits is not a guess, whatever other alternates say.
        creditedViaFallback.removeAll(advertisedProfiles.keys)

        return DacDsdProfile(
            nativeDsdRates = nativeDsd,
            dopCapableRates = dopCapable,
            dopProfiles = dopProfiles,
            nativeProfiles = nativeProfiles,
            withheldNativeRates = withheld,
            fallbackCreditedNativeRates = creditedViaFallback,
            advertisedNativeProfiles = advertisedProfiles,
        )
    }
}
