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

package com.voxmachinaaudio.player.audio

import com.voxmachinaaudio.player.audio.hvc.ControlPresence

/**
 * Pure description of a single USB audio streaming alternate setting.
 *
 * Contains only what the device advertises. No policy. No opinion.
 * One instance per alternate setting that offers audio streaming.
 */
data class DescriptorProfile(
    val interfaceNumber: Int,
    val alternateSetting: Int,
    val endpointAddress: Int,
    val feedbackEndpointAddress: Int,
    /** Feedback endpoint wMaxPacketSize from descriptor (0 = not available). */
    val feedbackMaxPacketSize: Int = 0,
    /** Feedback endpoint bInterval. Reporting period = 2^(bInterval-1) microframes. */
    val feedbackEndpointInterval: Int = 1,
    val syncType: SyncType,
    val channelCount: Int,
    val subslotSize: Int,
    val bitResolution: Int,
    val maxPacketSize: Int,
    val sampleRates: Set<Int>,
    /**
     * USB endpoint bInterval value, clamped ≥ 1.
     * For high-speed isochronous: period = 2^(bInterval-1) × 125µs.
     *   bInterval=1 → 125µs → 8000 packets/sec
     *   bInterval=2 → 250µs → 4000 packets/sec
     *   bInterval=3 → 500µs → 2000 packets/sec
     *   bInterval=4 → 1ms   → 1000 packets/sec
     * For full-speed isochronous: period = bInterval × 1ms (typically 1).
     */
    val endpointInterval: Int = 1,
    /**
     * Inferred USB speed class. Determines isochronous timing semantics.
     * Not authoritative — derived from bcdUSB + bInterval (UAC2) or packet
     * geometry (UAC1). See [UsbSpeedClass].
     */
    val usbSpeedClass: UsbSpeedClass = UsbSpeedClass.HIGH,
    /** True — speed class is inferred (not authoritative bus speed). */
    val usbSpeedClassInferred: Boolean = true,
    /** UAC2 clock source entity ID resolved for this alt, or -1 if unknown. */
    val clockSourceId: Int = -1,
    /** Audio Control interface number for control requests, or -1 if unknown. */
    val acInterfaceNumber: Int = -1,
    /** True if channelCount was inferred (stereo assumption), not declared by descriptor. */
    val channelCountAssumed: Boolean = false,
    /** USB vendor ID from UsbDevice.vendorId. Populated at scan time. */
    val vendorId: Int = -1,
    /** USB product ID from UsbDevice.productId. Populated at scan time. */
    val productId: Int = -1,
    /**
     * UAC bFormatType from AS_FORMAT_TYPE descriptor.
     * 0x01 = TYPE_I_PCM (standard audio), 0x06 = TYPE_I_RAW_DATA (DSD native).
     * PCM admission excludes RAW_DATA alts; DSD native scanner excludes PCM alts.
     */
    val formatType: Int = FORMAT_TYPE_PCM,
    /** True if this profile was parsed from a UAC1 (USB Audio 1.0) descriptor set. */
    val isUac1: Boolean = false,
    /**
     * Classification of the clock topology path resolved at scan time.
     * NOT_UAC2 for UAC1 devices or when no terminal clock link exists.
     */
    val clockResolutionPath: ClockResolutionPath = ClockResolutionPath.NOT_UAC2,
    /**
     * Selector controls to issue at session start (SET_CUR CS_CLOCK_SELECTOR_CONTROL),
     * root-to-leaf order. Empty for direct clock paths or UAC1 devices.
     */
    val selectorControls: List<SelectorControl> = emptyList(),
    /**
     * USB Audio 1.0 §4.6.1.2 (Table 4-21): the class-specific AS isochronous endpoint
     * descriptor's bmAttributes bit D0 (UAC_EP_CS_ATTR_SAMPLE_RATE = 0x01). When set,
     * the endpoint exposes the Sampling Frequency Control and a SET_CUR is required to
     * select the rate; when clear, the endpoint runs at the rate its alt selected
     * (SET_INTERFACE-only). The configurator keys SET_CUR on this spec field, never on
     * a rate-count proxy. Defaults false (no control / non-UAC1 alt).
     */
    val endpointSamplingFreqControl: Boolean = false,
    /**
     * Format Type descriptor continuous-frequency bounds when bSamFreqType==0
     * ([tLower, tUpper], 3-byte little-endian: Data Formats 1.0 §2.2.5 Table 2-2, byte order by
     * extension of USB 2.0 §8.1). Null for discrete (bSamFreqType>0) alts.
     * This is the reachability authority for continuous-range rates: a requested rate is
     * reachable iff it is in [sampleRates] (discrete) OR within this range. [sampleRates]
     * retains the canonical expansion for UI rate-enumeration consumers.
     */
    val continuousRange: IntRange? = null,
    /**
     * UAC2 Clock Validity Control (`CS_CLOCK_VALID_CONTROL`, selector 0x02) presence on the
     * clock-source entity actually driving this alt (resolved via the same
     * `resolvedClockSourceId` that produces [clockSourceId] — never a flat device-wide
     * scalar, which would mis-attribute validity on multi-clock-source selector topologies).
     * [ControlPresence.ABSENT] when the entity's descriptor declared D3:D2 = `00`, when the
     * descriptor was too short to carry `bmControls`, or when no clock source was resolved
     * for this alt. Consumption collapses `present = != ABSENT` (a spec-illegal `11` counts
     * as present).
     *
     * Additive field — all existing [DescriptorProfile] construction sites compile unchanged.
     */
    val clockValidityControl: ControlPresence = ControlPresence.ABSENT,
    /**
     * `wTerminalType` of the Output Terminal this alt's signal path ends in (bytes 4-5,
     * little-endian: USB Audio 1.0 §4.3.2.2 Table 4-4; USB Audio 2.0 Table 4-10). The scanner
     * follows the path upstream from the alt's `bTerminalLink` (an Input Terminal) through the
     * units between. Null when no Output Terminal's path reaches the linked terminal, when the
     * alt declares no terminal link, or when Output Terminals of more than one type are
     * reachable (no choice among them is stated). Terminal Types 1.0 Table 2-6 names 0x0605
     * "S/PDIF interface" and 0x0602 "Digital audio interface"; every other value is data.
     *
     * Dossier-only: nothing in admission, ranking,
     * policy or copy reads it. Additive, defaulted: every existing construction compiles unchanged.
     */
    val terminalType: Int? = null,
    /**
     * USB Audio 1.0 §4.6.1.2 (Table 4-21, p.62): the class-specific AS isochronous endpoint
     * descriptor's bmAttributes bit D1, Pitch Control. UAC1 only (UAC2 `bmAttributes` defines
     * only D7 (Audio 2.0 Table 4-34); Pitch Control lives in the endpoint's `bmControls` and is
     * not transcribed); false when the descriptor is absent. A forward witness whose only future
     * consumer is a bench-owed issuance docket; nothing reads it today.
     */
    val pitchControl: Boolean = false,
    /**
     * True when the Engine's UAC2 clock-range query for this alt FAILED, so [sampleRates] is not a range the device
     * reported: it is the Engine's own probe list ([UsbIsoMath.FALLBACK_PROBE_RATES]) after six of the query's seven
     * failure paths, and EMPTY after the seventh (an invalid Audio Control interface number aborts the query before
     * any probe rate is substituted; the flag is still true, and an empty list credits no native rate). The flag is
     * set from the query's result, never from the list's content. Per alt (the scan-wide
     * `ScannerResult.clockRangeQuerySucceeded` is OR-aggregated across alts and
     * cannot say which alt's rates were guessed). False for every UAC1 alt, for a quirk profile's stable rates,
     * and for any alt whose rates the device advertised. Read by [com.voxmachinaaudio.player.audio.dsd.DsdCapabilityScanner]
     * to keep a guessed native rate out of the creed's target set. Defaults
     * false: every existing construction compiles unchanged.
     */
    val sampleRatesFromFallback: Boolean = false,
    /**
     * The capture stream that answers this alt, read from the descriptors (see [AnsweringWitness]).
     * Null unless the alt is UAC2, has an asynchronous OUT data endpoint and no feedback endpoint:
     * every other profile is field-identical to one scanned before this field existed. The export prints it; the
     * session reads it to claim the capture interface and [NativeUsbByteSink.open] reads it to hand the capture
     * geometry to native, so a profile copy on any path to the sink must carry it.
     */
    val answering: AnsweringWitness? = null,
) {
    companion object {
        const val FORMAT_TYPE_PCM = 0x01
        const val FORMAT_TYPE_RAW_DATA = 0x06
    }
}
