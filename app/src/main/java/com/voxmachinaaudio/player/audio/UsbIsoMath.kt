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

/**
 * Pure Kotlin USB isochronous math.
 *
 * Computes packet rate and nominal packet length from endpoint
 * descriptor parameters. No Android dependencies — testable on plain JVM.
 *
 * High-speed USB: microframe interval is 125µs.
 * bInterval specifies every 2^(bInterval-1) microframes.
 * Packets/second = 8000 / 2^(bInterval-1).
 *
 * Sub-charter Law T4.
 */
object UsbIsoMath {

    /**
     * Packet rate in Hz from endpoint bInterval and USB speed class.
     *
     * High-speed / SuperSpeed: 8000 / 2^(bInterval-1).
     *   bInterval=1 → 8000 Hz, bInterval=4 → 1000 Hz.
     * Full-speed: 1000 / bInterval.
     *   bInterval=1 → 1000 Hz, bInterval=5 → 200 Hz.
     *
     * Single source of truth — native `ResolvePacketPeriodHz` is deleted;
     * the resolved rate is passed via JNI.
     */
    fun packetRateHz(endpointInterval: Int, speedClass: UsbSpeedClass): Int {
        require(endpointInterval in 1..16) {
            "bInterval out of range: $endpointInterval (valid: 1..16)"
        }
        return when (speedClass) {
            UsbSpeedClass.HIGH, UsbSpeedClass.SUPER ->
                8000 / (1 shl (endpointInterval - 1))
            UsbSpeedClass.FULL ->
                1000 / endpointInterval
        }
    }

    /**
     * Nominal frames per packet for this sample rate and packet rate.
     *
     * Integer division — remainder frames are distributed across
     * packets by the pacing loop, not computed here.
     */
    fun framesPerPacket(sampleRateHz: Int, packetRateHz: Int): Int {
        require(packetRateHz > 0) { "packetRateHz must be positive" }
        return sampleRateHz / packetRateHz
    }

    /**
     * Nominal packet length in bytes (floor — average packet size).
     *
     * framesPerPacket × bytesPerFrame.
     */
    fun nominalPacketLengthBytes(
        sampleRateHz: Int,
        packetRateHz: Int,
        bytesPerFrame: Int,
    ): Int = framesPerPacket(sampleRateHz, packetRateHz) * bytesPerFrame

    /**
     * Maximum packet length in bytes (ceiling — largest packet for fractional rates).
     *
     * For rates that don't divide evenly into the packet rate (e.g. 44100/8000),
     * the transport alternates between floor and ceiling frame counts.
     * Admission must check against the ceiling to prevent overflow.
     */
    fun maxPacketLengthBytes(
        sampleRateHz: Int,
        packetRateHz: Int,
        bytesPerFrame: Int,
    ): Int {
        require(packetRateHz > 0) { "packetRateHz must be positive" }
        val maxFrames = (sampleRateHz + packetRateHz - 1) / packetRateHz
        return maxFrames * bytesPerFrame
    }

    /**
     * The ONE packet-geometry predicate (Stage 6 of the admission filter; the native-DSD arms of the
     * regime classifier; the DAC leg of the modulated creed; the native-alternate choice of the DSD
     * capability scanner): whether the largest packet [sampleRateHz] x [channelCount] can ever need fits
     * the endpoint's [DescriptorProfile.maxPacketSize]. For fractional rates the transport alternates
     * between floor and ceiling frames, so the CEILING is checked ([maxPacketLengthBytes]). A bInterval
     * outside 1..16 is no geometry at all: it does not fit; nor does one whose packet rate is not positive
     * (a high- or super-speed bInterval of 14..16 floors 8000 / 2^(bInterval-1) to 0). The predicate
     * answers false for those and never throws: it runs at scan time, where a throw would fail a whole
     * device scan.
     *
     * [sampleRateHz] is the rate on the wire: the PCM rate, or for native DSD the PACKED rate
     * (bit rate / 8 / subslot size).
     */
    fun packetGeometryFits(profile: DescriptorProfile, sampleRateHz: Int, channelCount: Int): Boolean {
        if (profile.endpointInterval !in 1..16) return false
        val packetRateHz = packetRateHz(profile.endpointInterval, profile.usbSpeedClass)
        if (packetRateHz <= 0) return false
        val maxBytes = maxPacketLengthBytes(
            sampleRateHz = sampleRateHz,
            packetRateHz = packetRateHz,
            bytesPerFrame = FrameMath.bytesPerFrame(channelCount, profile.subslotSize),
        )
        return maxBytes <= profile.maxPacketSize
    }

    /**
     * Chunk size near 10ms that lands on a whole packet-cycle boundary.
     *
     * This prevents a chronic short final packet on fractional-rate families
     * such as 44.1kHz, where a naive 480-frame chunk spans 11 service intervals
     * but only contains 10.88ms of audio.
     *
     * Examples:
     * - 48kHz @ 8000Hz packet rate -> 480 frames
     * - 44.1kHz @ 1000Hz packet rate -> 441 frames
     * - 44.1kHz @ 8000Hz packet rate -> 441 frames
     */
    fun alignedChunkFrames(sampleRateHz: Int, packetRateHz: Int): Int {
        require(sampleRateHz > 0) { "sampleRateHz must be positive" }
        require(packetRateHz > 0) { "packetRateHz must be positive" }

        val baseChunkFrames = maxOf(1, sampleRateHz / 100) // ~10ms
        val cycleFrames = sampleRateHz / gcd(sampleRateHz, packetRateHz)
        val multiples = (baseChunkFrames + cycleFrames - 1) / cycleFrames
        return maxOf(cycleFrames, multiples * cycleFrames)
    }

    /**
     * Candidate sample rates used when a device does not support GET_RANGE.
     *
     * [DescriptorScanner] adds these wholesale to the device's discovered rate set when
     * the GET_RANGE control transfer fails or is unsupported. Rates are **not** individually
     * verified against the device at scan time — [clockRangeQuerySucceeded] in
     * [ScannerResult] will be false, indicating fallback assumption rather than
     * device-confirmed capability. Downstream admission filtering (RegimeAdmissionFilter
     * Stage 3) and SET_CUR at session open provide the runtime gate.
     *
     * Separate from [DeviceQuirkProfile.stableSampleRatesHz] which governs ranking preference.
     *
     * Includes DoP carrier rates (176400, 352800, 705600, 1411200 Hz) and their
     * 48 kHz-family counterparts up to PCM1536 (1536000 Hz, 32× 48 kHz).
     */
    val FALLBACK_PROBE_RATES: List<Int> = listOf(
        44100, 48000, 88200, 96000, 176400, 192000,
        352800, 384000, 705600, 768000,
        1411200, 1536000,
    )

    /**
     * The Engine's RATE ADMISSION band: the bounds within which
     * [DescriptorScanner] admits a descriptor sampling frequency into a profile's `sampleRates`
     * (discrete rates at the Type I parse; continuous-range bounds in `addSampleRateRange` /
     * `expandContinuousRange`). It does NOT govern reachability: the stored `continuousRange`
     * is kept raw, and it — not the expansion — remains the authority downstream
     * (`RegimeAdmissionFilter`, `RegimeClassifier`, `SessionCreationDispatcher` all call
     * `continuousRange.contains`); a bound outside the band yields an EMPTY expansion, not a
     * refused range. The rates the Engine is known to request — the DoP DSD2048 carrier
     * (5 644 800 Hz) and native DSD2048 in an S32 container (2 822 400 Hz) — sit under its
     * upper bound. Native DSD's packed rate is `bitRateHz / 8 / subslotSize`
     * (`RegimeClassifier`) against a rate derivation that assumes a 32-bit container
     * (`DsdCapabilityScanner.nativeDsdRateOf`): only a 1-byte-subslot RAW alt at DSD2048
     * (11 289 600 Hz) would exceed the ceiling, and such an alt already contradicts the derivation's
     * assumption — a declared edge. Sited here, version-neutral, as
     * the ONE source for the scanner's admission and for [RATE_CEILING_HZ].
     *
     * The specifications' own field bounds are wider and are NOT the bound used here: USB
     * Audio 1.0 §5.2.3.2.3.1 (p.96, prose — Table 5-58, p.96, gives the Control Selector and
     * the 3-byte size) states the CUR range as 0..0x7FFFFF; USB Audio Data Formats 1.0 §2.2.5
     * (p.10) states the 3-byte descriptor field as 0..16 777 215 Hz. This band is the Engine's,
     * declared.
     */
    val RATE_ADMISSION_HZ: IntRange = 8_000..6_000_000

    /**
     * The CEILING of the plausibility rule below = the admission band's upper bound. It is
     * deliberately NOT derived from [FALLBACK_PROBE_RATES]: that list is a PROBE list, its top
     * (1 536 000 Hz) lies below rates the Engine itself requests (the DoP DSD carriers), and
     * a ceiling drawn from it would read a correct carrier echo as absence.
     */
    val RATE_CEILING_HZ: Int get() = RATE_ADMISSION_HZ.last

    /**
     * The PLAUSIBILITY rule, applied to a
     * sampling-frequency GET_CUR readback on BOTH UAC paths (the UAC1 3-byte endpoint control,
     * the UAC2 4-byte Clock Source control).
     *
     * A readback is INFORMATIVE — a device's REPORT of its sampling-frequency setting, per
     * USB Audio 1.0 §5.2.3.2.3.1 p.96 ("It will report the rounded setting when queried
     * during a Get Control request") — iff `0 < value ≤ RATE_CEILING_HZ`. Every plausible
     * value is a report, whether or not the bound alt declared it: a 44.1-only alt whose
     * register reads 48 000 is reporting 48 000, and a register reading 4 352 (a high-byte-
     * truncated 2 822 400) is reporting a rate the Engine would never admit — judged by the
     * series and REFUSED (the lower edge is deliberately NOT the admission floor: raising it
     * would move refuse → accept, the fail-open direction).
     * Only these readings are ABSENCE: a transfer failure (null); the zero register (an Engine
     * rule, shared with mainline `sound/usb/clock.c` :514-519, which treats a zero readback as
     * "failed to read current rate"; the zero-register rule is not a specification clause,
     * since the specification's range includes 0); a NEGATIVE value (the
     * UAC2 4-byte readback is parsed signed — `ClockReadbackHelper.parseRateFromBuffer`); and a
     * value above the ceiling, which no admitted request could have produced. In short: null,
     * ≤ 0, or > ceiling. A byte-reversed register is absence only when it decodes above the
     * ceiling (a reversed 48 000 is 8 436 480); one that decodes under it (a reversed 44 100 is
     * 4 500 480) is a REPORT of a different rate and is refused by the series. No
     * set-membership, no "near enough", no device tables. Sited beside both decoders
     * ([ClockReadbackHelper], [Uac1EndpointSetCurHelper]) and the band, version-neutral.
     */
    fun isInformativeReadback(valueHz: Int?): Boolean =
        valueHz != null && valueHz > 0 && valueHz <= RATE_CEILING_HZ

    private tailrec fun gcd(a: Int, b: Int): Int =
        if (b == 0) kotlin.math.abs(a) else gcd(b, a % b)

    /**
     * Feedback packet width in bytes this session will request over the wire —
     * a Kotlin replica of native's `InitFeedbackDrainLocked` width rule
     * (`usb_iso_transport.cpp`): descriptor `wMaxPacketSize` if present
     * (> 0), else the speed-class fallback table below, clamped to the
     * native feedback buffer capacity. 0 when there is no feedback endpoint
     * — no SYNC/ADAPTIVE session ever shows a plausible width for an
     * endpoint it lacks.
     *
     * Lawful under Law T4 only with a drift guard:
     * the clamp literal below is census-pinned equal to native's
     * `kFeedbackBufferSize`, and the fallback table is census-pinned equal
     * to [NativeUsbByteSink]'s `feedbackPacketSize` speed-class `when`. The
     * house-DAC bench compares this exported value against native's
     * "Feedback drain: … packetSize=" log line — "same inputs, same rule,
     * pinned, bench-compared," not "cannot disagree."
     *
     * Also gates on
     * [syncType] — native's `InitFeedbackDrainLocked` never arms the
     * drain for a non-ASYNC sync type, so a SYNC/ADAPTIVE session
     * must never show a plausible requested width for a drain that will
     * never actually request anything over the wire, even if its descriptor
     * happens to report a feedback endpoint address.
     *
     * [syncType] is the typed
     * [SyncType] enum, not native's raw ABI int. This function has no JNI
     * contact whatsoever — carrying the native encoding past the boundary
     * that owns it, only to re-hardcode a second copy of `1` here to compare
     * against, would reproduce, in the opposite direction, the defect of carrying the
     * discovery-state int past its boundary. The gate
     * compares directly against [SyncType.ASYNCHRONOUS]; the raw encoding
     * ([SyncType.toNativeSyncType]) now has exactly one caller, at the sole
     * JNI site ([NativeUsbByteSink.open]) where the ABI encoding is real.
     *
     */
    fun feedbackWidthRequested(
        descriptorMaxPacketSize: Int,
        speedClass: UsbSpeedClass,
        feedbackEndpointAddress: Int,
        syncType: SyncType,
    ): Int {
        // A session whose drain reads the capture stream (the answering mode) has no feedback endpoint, so this
        // stays 0 for it: its capture packets carry no declared feedback width.
        if (feedbackEndpointAddress <= 0 || syncType != SyncType.ASYNCHRONOUS) return 0
        val raw = if (descriptorMaxPacketSize > 0) {
            descriptorMaxPacketSize
        } else {
            when (speedClass) {
                UsbSpeedClass.FULL -> 3   // 10.14 format, 3 bytes
                UsbSpeedClass.HIGH -> 4   // 16.16 format, 4 bytes
                UsbSpeedClass.SUPER -> 4  // Same microframe timing as HIGH
            }
        }
        // Clamp literal census-pinned equal to native kFeedbackBufferSize
        // (usb_iso_transport.cpp).
        return minOf(raw, 4)
    }
}
