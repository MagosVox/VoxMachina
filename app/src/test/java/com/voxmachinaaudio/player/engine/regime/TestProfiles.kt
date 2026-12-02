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
import com.voxmachinaaudio.player.audio.DescriptorProfile.Companion.FORMAT_TYPE_RAW_DATA
import com.voxmachinaaudio.player.audio.PayloadFormat
import com.voxmachinaaudio.player.audio.StreamSpec
import com.voxmachinaaudio.player.audio.SyncType

/**
 * Shared test profiles for a generic **"weakling DAC"** — a limited,
 * 48 kHz-family-dominant test fixture with the structure of a typical
 * UAC2 device. Four alternate settings:
 *   Alt 1: sub=2, bit=16, S16_LE
 *   Alt 2: sub=3, bit=24, S24_3LE
 *   Alt 3: sub=4, bit=32, S32_LE
 *   Alt 4: sub=4, bit=32, S32_LE, formatType=RAW_DATA (DSD native alt)
 *
 * All share: stereo, async, `{44100, 48000, 96000, 192000}` advertised
 * sample rates, maxPacketSize=1024.
 *
 * **History:** this fixture was originally labeled `allTC44Grip()` because
 * it was modeled after the TC44Grip descriptor *structure*. However, the
 * advertised rate set is a simplified subset — the real TC44Grip lattice
 * is 10 rates from 44.1 kHz up to 768 kHz. The mislabel went unnoticed
 * under Rite of Clemency because DSD PCM fallback always returned 44.1 kHz
 * on this set (the only 44.1 kHz-family rate present), which matched RoC's
 * selection behavior regardless of what the real hardware advertised.
 * Sovereign Reach surfaced the drift: under SR the cross-family `.max()`
 * path fires for DSD fallback, returning 192 kHz instead of 44.1 kHz — a
 * correct behavior for the fixture as it actually exists, but one that
 * would not occur on real TC44Grip hardware (where the short-circuit would
 * fire instead). Renamed to `weaklingDac()` to make the fixture's limited
 * capability honest about what it models.
 *
 * The `VENDOR_ID` / `PRODUCT_ID` constants remain 0x3302/0x43DB — TC44Grip's
 * real USB IDs — because the tests use `DeviceQuirkRegistry.profileFor` to
 * look up quirk behavior, and the quirk lookup is keyed on those IDs.
 * Conceptually: "a weakling DAC that happens to exhibit TC44Grip's USB
 * quirks under admission." This is test-fixture pragmatism, not a claim
 * about real hardware.
 */
object TestProfiles {

    private const val VENDOR_ID = 0x3302
    private const val PRODUCT_ID = 0x43DB
    private val SAMPLE_RATES = setOf(44100, 48000, 96000, 192000)

    fun alt1S16(): DescriptorProfile = DescriptorProfile(
        interfaceNumber = 1,
        alternateSetting = 1,
        endpointAddress = 0x01,
        feedbackEndpointAddress = 0x81,
        feedbackMaxPacketSize = 4,
        syncType = SyncType.ASYNCHRONOUS,
        channelCount = 2,
        subslotSize = 2,
        bitResolution = 16,
        maxPacketSize = 1024,
        sampleRates = SAMPLE_RATES,
        endpointInterval = 1,
        vendorId = VENDOR_ID,
        productId = PRODUCT_ID,
    )

    fun alt2S24(): DescriptorProfile = DescriptorProfile(
        interfaceNumber = 1,
        alternateSetting = 2,
        endpointAddress = 0x01,
        feedbackEndpointAddress = 0x81,
        feedbackMaxPacketSize = 4,
        syncType = SyncType.ASYNCHRONOUS,
        channelCount = 2,
        subslotSize = 3,
        bitResolution = 24,
        maxPacketSize = 1024,
        sampleRates = SAMPLE_RATES,
        endpointInterval = 1,
        vendorId = VENDOR_ID,
        productId = PRODUCT_ID,
    )

    fun alt3S32(): DescriptorProfile = DescriptorProfile(
        interfaceNumber = 1,
        alternateSetting = 3,
        endpointAddress = 0x01,
        feedbackEndpointAddress = 0x81,
        feedbackMaxPacketSize = 4,
        syncType = SyncType.ASYNCHRONOUS,
        channelCount = 2,
        subslotSize = 4,
        bitResolution = 32,
        maxPacketSize = 1024,
        sampleRates = SAMPLE_RATES,
        endpointInterval = 1,
        vendorId = VENDOR_ID,
        productId = PRODUCT_ID,
    )

    fun alt4DsdNative(): DescriptorProfile = DescriptorProfile(
        interfaceNumber = 1,
        alternateSetting = 4,
        endpointAddress = 0x02,
        feedbackEndpointAddress = 0x82,
        feedbackMaxPacketSize = 4,
        syncType = SyncType.ASYNCHRONOUS,
        channelCount = 2,
        subslotSize = 4,
        bitResolution = 32,
        maxPacketSize = 1024,
        sampleRates = SAMPLE_RATES,
        endpointInterval = 1,
        vendorId = VENDOR_ID,
        productId = PRODUCT_ID,
        formatType = FORMAT_TYPE_RAW_DATA,
    )

    /**
     * All 4 profiles of the generic "weakling DAC" fixture, as the scanner
     * would report them. See the class-level KDoc for the history of this
     * fixture (was `allTC44Grip()`; renamed for honesty about its limited
     * 48 kHz-family-dominant rate set).
     */
    fun weaklingDac(): List<DescriptorProfile> = listOf(
        alt1S16(), alt2S24(), alt3S32(), alt4DsdNative()
    )

    // ---------------------------------------------------------------------------
    // Gate 2b fixtures — Rite of the Single Voice (2026-04-28)
    // ---------------------------------------------------------------------------

    /**
     * A DAC with channelCount=1 profiles at standard rates (S16, S24, S32 alts).
     * All three alts are 1ch, async, maxPacketSize=1024, rates={44100, 48000, 96000, 192000}.
     * Viable for mono passthrough at 48kHz.
     */
    fun monoCapableDac(): List<DescriptorProfile> = listOf(
        DescriptorProfile(
            interfaceNumber = 1, alternateSetting = 1,
            endpointAddress = 0x01, feedbackEndpointAddress = 0x81,
            feedbackMaxPacketSize = 4, syncType = SyncType.ASYNCHRONOUS,
            channelCount = 1, subslotSize = 2, bitResolution = 16,
            maxPacketSize = 1024, sampleRates = SAMPLE_RATES,
            endpointInterval = 1, vendorId = VENDOR_ID, productId = PRODUCT_ID,
        ),
        DescriptorProfile(
            interfaceNumber = 1, alternateSetting = 2,
            endpointAddress = 0x01, feedbackEndpointAddress = 0x81,
            feedbackMaxPacketSize = 4, syncType = SyncType.ASYNCHRONOUS,
            channelCount = 1, subslotSize = 3, bitResolution = 24,
            maxPacketSize = 1024, sampleRates = SAMPLE_RATES,
            endpointInterval = 1, vendorId = VENDOR_ID, productId = PRODUCT_ID,
        ),
        DescriptorProfile(
            interfaceNumber = 1, alternateSetting = 3,
            endpointAddress = 0x01, feedbackEndpointAddress = 0x81,
            feedbackMaxPacketSize = 4, syncType = SyncType.ASYNCHRONOUS,
            channelCount = 1, subslotSize = 4, bitResolution = 32,
            maxPacketSize = 1024, sampleRates = SAMPLE_RATES,
            endpointInterval = 1, vendorId = VENDOR_ID, productId = PRODUCT_ID,
        ),
    )

    /**
     * A DAC with both channelCount=1 and channelCount=2 profiles.
     * Alt 1/2/3: 1ch (S16/S24/S32), rates=SAMPLE_RATES.
     * Alt 4/5/6: 2ch (S16/S24/S32), rates=SAMPLE_RATES.
     * Viability pre-pass should find the 1ch alts viable → effectiveChannelCount=1 (prefer mono).
     */
    fun monoAndStereoDac(): List<DescriptorProfile> = listOf(
        DescriptorProfile(
            interfaceNumber = 1, alternateSetting = 1,
            endpointAddress = 0x01, feedbackEndpointAddress = 0x81,
            feedbackMaxPacketSize = 4, syncType = SyncType.ASYNCHRONOUS,
            channelCount = 1, subslotSize = 2, bitResolution = 16,
            maxPacketSize = 1024, sampleRates = SAMPLE_RATES,
            endpointInterval = 1, vendorId = VENDOR_ID, productId = PRODUCT_ID,
        ),
        DescriptorProfile(
            interfaceNumber = 1, alternateSetting = 2,
            endpointAddress = 0x01, feedbackEndpointAddress = 0x81,
            feedbackMaxPacketSize = 4, syncType = SyncType.ASYNCHRONOUS,
            channelCount = 1, subslotSize = 3, bitResolution = 24,
            maxPacketSize = 1024, sampleRates = SAMPLE_RATES,
            endpointInterval = 1, vendorId = VENDOR_ID, productId = PRODUCT_ID,
        ),
        DescriptorProfile(
            interfaceNumber = 1, alternateSetting = 3,
            endpointAddress = 0x01, feedbackEndpointAddress = 0x81,
            feedbackMaxPacketSize = 4, syncType = SyncType.ASYNCHRONOUS,
            channelCount = 1, subslotSize = 4, bitResolution = 32,
            maxPacketSize = 1024, sampleRates = SAMPLE_RATES,
            endpointInterval = 1, vendorId = VENDOR_ID, productId = PRODUCT_ID,
        ),
        DescriptorProfile(
            interfaceNumber = 1, alternateSetting = 4,
            endpointAddress = 0x01, feedbackEndpointAddress = 0x81,
            feedbackMaxPacketSize = 4, syncType = SyncType.ASYNCHRONOUS,
            channelCount = 2, subslotSize = 2, bitResolution = 16,
            maxPacketSize = 1024, sampleRates = SAMPLE_RATES,
            endpointInterval = 1, vendorId = VENDOR_ID, productId = PRODUCT_ID,
        ),
        DescriptorProfile(
            interfaceNumber = 1, alternateSetting = 5,
            endpointAddress = 0x01, feedbackEndpointAddress = 0x81,
            feedbackMaxPacketSize = 4, syncType = SyncType.ASYNCHRONOUS,
            channelCount = 2, subslotSize = 3, bitResolution = 24,
            maxPacketSize = 1024, sampleRates = SAMPLE_RATES,
            endpointInterval = 1, vendorId = VENDOR_ID, productId = PRODUCT_ID,
        ),
        DescriptorProfile(
            interfaceNumber = 1, alternateSetting = 6,
            endpointAddress = 0x01, feedbackEndpointAddress = 0x81,
            feedbackMaxPacketSize = 4, syncType = SyncType.ASYNCHRONOUS,
            channelCount = 2, subslotSize = 4, bitResolution = 32,
            maxPacketSize = 1024, sampleRates = SAMPLE_RATES,
            endpointInterval = 1, vendorId = VENDOR_ID, productId = PRODUCT_ID,
        ),
    )

    /**
     * A DAC with a 1ch alt ONLY at 48000 Hz + a 2ch alt at 44100 Hz.
     * Used for the rate-mismatch viability test: at requestedSampleRateHz=44100,
     * the 1ch alt fails Stage 3 (rate), so effectiveChannelCount=2 → MonoToStereo on 2ch alt.
     */
    fun rateMismatch1chDac(): List<DescriptorProfile> = listOf(
        DescriptorProfile(
            interfaceNumber = 1, alternateSetting = 1,
            endpointAddress = 0x01, feedbackEndpointAddress = 0x81,
            feedbackMaxPacketSize = 4, syncType = SyncType.ASYNCHRONOUS,
            channelCount = 1, subslotSize = 4, bitResolution = 32,
            maxPacketSize = 1024, sampleRates = setOf(48000),
            endpointInterval = 1, vendorId = VENDOR_ID, productId = PRODUCT_ID,
        ),
        DescriptorProfile(
            interfaceNumber = 1, alternateSetting = 2,
            endpointAddress = 0x01, feedbackEndpointAddress = 0x81,
            feedbackMaxPacketSize = 4, syncType = SyncType.ASYNCHRONOUS,
            channelCount = 2, subslotSize = 4, bitResolution = 32,
            maxPacketSize = 1024, sampleRates = setOf(44100),
            endpointInterval = 1, vendorId = VENDOR_ID, productId = PRODUCT_ID,
        ),
    )

    /**
     * A DAC with a 1ch alt (alternateSetting=5) + a 2ch alt at 48kHz.
     * The 1ch alt is intended to be blacklisted by the caller's quirk profile.
     * When blacklisted, the viability pre-pass finds no viable 1ch → effectiveChannelCount=2.
     */
    fun blacklisted1chDac(): List<DescriptorProfile> = listOf(
        DescriptorProfile(
            interfaceNumber = 1, alternateSetting = 5,
            endpointAddress = 0x01, feedbackEndpointAddress = 0x81,
            feedbackMaxPacketSize = 4, syncType = SyncType.ASYNCHRONOUS,
            channelCount = 1, subslotSize = 4, bitResolution = 32,
            maxPacketSize = 1024, sampleRates = SAMPLE_RATES,
            endpointInterval = 1, vendorId = VENDOR_ID, productId = PRODUCT_ID,
        ),
        DescriptorProfile(
            interfaceNumber = 1, alternateSetting = 6,
            endpointAddress = 0x01, feedbackEndpointAddress = 0x81,
            feedbackMaxPacketSize = 4, syncType = SyncType.ASYNCHRONOUS,
            channelCount = 2, subslotSize = 4, bitResolution = 32,
            maxPacketSize = 1024, sampleRates = SAMPLE_RATES,
            endpointInterval = 1, vendorId = VENDOR_ID, productId = PRODUCT_ID,
        ),
    )

    /**
     * A DAC with a 1ch alt FORMAT_TYPE_RAW_DATA (DSD native) + a 2ch PCM alt.
     * Stage 2b excludes RAW_DATA from PCM admission, so viability pre-pass finds
     * no viable 1ch PCM alt → effectiveChannelCount=2 → MonoToStereo on 2ch alt.
     */
    fun rawData1chDac(): List<DescriptorProfile> = listOf(
        DescriptorProfile(
            interfaceNumber = 1, alternateSetting = 1,
            endpointAddress = 0x02, feedbackEndpointAddress = 0x82,
            feedbackMaxPacketSize = 4, syncType = SyncType.ASYNCHRONOUS,
            channelCount = 1, subslotSize = 4, bitResolution = 32,
            maxPacketSize = 1024, sampleRates = SAMPLE_RATES,
            endpointInterval = 1, vendorId = VENDOR_ID, productId = PRODUCT_ID,
            formatType = FORMAT_TYPE_RAW_DATA,
        ),
        DescriptorProfile(
            interfaceNumber = 1, alternateSetting = 2,
            endpointAddress = 0x01, feedbackEndpointAddress = 0x81,
            feedbackMaxPacketSize = 4, syncType = SyncType.ASYNCHRONOUS,
            channelCount = 2, subslotSize = 4, bitResolution = 32,
            maxPacketSize = 1024, sampleRates = SAMPLE_RATES,
            endpointInterval = 1, vendorId = VENDOR_ID, productId = PRODUCT_ID,
        ),
    )

    /**
     * A DAC with a 1ch alt with an unknown (subslotSize=5, bitResolution=20) packer combo
     * + a 2ch standard alt at 48kHz.
     * Stage 5 (packer) rejects the 1ch alt (inferPayloadFormat returns null) →
     * effectiveChannelCount=2 → MonoToStereo on 2ch alt.
     */
    fun unknownPacker1chDac(): List<DescriptorProfile> = listOf(
        DescriptorProfile(
            interfaceNumber = 1, alternateSetting = 1,
            endpointAddress = 0x01, feedbackEndpointAddress = 0x81,
            feedbackMaxPacketSize = 4, syncType = SyncType.ASYNCHRONOUS,
            channelCount = 1, subslotSize = 5, bitResolution = 20,
            maxPacketSize = 1024, sampleRates = SAMPLE_RATES,
            endpointInterval = 1, vendorId = VENDOR_ID, productId = PRODUCT_ID,
        ),
        DescriptorProfile(
            interfaceNumber = 1, alternateSetting = 2,
            endpointAddress = 0x01, feedbackEndpointAddress = 0x81,
            feedbackMaxPacketSize = 4, syncType = SyncType.ASYNCHRONOUS,
            channelCount = 2, subslotSize = 4, bitResolution = 32,
            maxPacketSize = 1024, sampleRates = SAMPLE_RATES,
            endpointInterval = 1, vendorId = VENDOR_ID, productId = PRODUCT_ID,
        ),
    )

    /**
     * A DAC with a 1ch alt at 192kHz whose maxPacketSize is too small for the geometry
     * + a 2ch alt at 192kHz with full-size maxPacketSize=1024.
     *
     * At 192kHz, endpointInterval=1, HIGH-speed (8000 packets/sec):
     *   maxFrames = ceil(192000 / 8000) = 24
     *   bytesPerFrame (1ch, subslotSize=4) = 1 * 4 = 4
     *   maxPacketLengthBytes = 24 * 4 = 96
     * maxPacketSize=95 < 96 → Stage 6 (geometry) fails for the 1ch alt.
     * The 2ch alt has maxPacketSize=1024, easily passes.
     * effectiveChannelCount=2 → MonoToStereo on 2ch@192k alt.
     */
    fun geometryBound1chDac(): List<DescriptorProfile> = listOf(
        DescriptorProfile(
            interfaceNumber = 1, alternateSetting = 1,
            endpointAddress = 0x01, feedbackEndpointAddress = 0x81,
            feedbackMaxPacketSize = 4, syncType = SyncType.ASYNCHRONOUS,
            channelCount = 1, subslotSize = 4, bitResolution = 32,
            maxPacketSize = 95, sampleRates = setOf(192000),
            endpointInterval = 1, vendorId = VENDOR_ID, productId = PRODUCT_ID,
        ),
        DescriptorProfile(
            interfaceNumber = 1, alternateSetting = 2,
            endpointAddress = 0x01, feedbackEndpointAddress = 0x81,
            feedbackMaxPacketSize = 4, syncType = SyncType.ASYNCHRONOUS,
            channelCount = 2, subslotSize = 4, bitResolution = 32,
            maxPacketSize = 1024, sampleRates = setOf(192000),
            endpointInterval = 1, vendorId = VENDOR_ID, productId = PRODUCT_ID,
        ),
    )

    /**
     * A DAC with a single 1ch alt at a synthetic ultra-high sample rate that forces
     * Stage 7 (resource budget) failure. No 2ch alt — the device is 1ch-only.
     *
     * Stage 7 math for 1ch at rate R (bufferBytesPerFrame = channelCount*4 = 4):
     *   byteCapFrames = MAX_DECODE_BUFFER_BYTES / 4 = 2_097_152 / 4 = 524_288
     *   decodeBufferMs = byteCapFrames * 1000 / R = 524_288_000 / R
     * Failure condition: decodeBufferMs < MIN_VIABLE_BUFFER_MS (100ms) → R > 5_242_880.
     * Using R = 5_300_000: decodeBufferMs = 524_288_000 / 5_300_000 ≈ 98.9ms < 100 ✗
     *
     * Design note: A 2ch fallback at the same extreme rate is impossible to include
     * because Stage 7 at 2ch (bufferBytesPerFrame=8, byteCapFrames=262_144) is even
     * more restrictive — it fails at R > 2_621_440, well below 5_300_000. There is no
     * rate R at which 1ch fails Stage 7 but 2ch passes it. Stage 7 is therefore
     * exercised directly at [RegimeAdmissionFilterTest] with a single-profile call,
     * and exercised in the viability pre-pass here (see RegimeClassifierTest Stage 7 test).
     *
     * In the classifier: mono source + this DAC + requestedSampleRateHz=5_300_000 →
     * viability pre-pass kills the 1ch alt at Stage 7 → no viable 1ch alts →
     * effectiveChannelCount=2 → main admission with requestedChannelCount=2 →
     * Stage 4 eliminates the 1ch alt (channelCount=1 ≠ 2) → Rejected(NO_CHANNEL_MATCH).
     * The channel-remap log entry confirms Stage 7 drove the viability decision.
     */
    fun resourceBound1chDac(): List<DescriptorProfile> = listOf(
        DescriptorProfile(
            interfaceNumber = 1, alternateSetting = 1,
            endpointAddress = 0x01, feedbackEndpointAddress = 0x81,
            feedbackMaxPacketSize = 4, syncType = SyncType.ASYNCHRONOUS,
            channelCount = 1, subslotSize = 4, bitResolution = 32,
            maxPacketSize = 16384, sampleRates = setOf(5_300_000),
            endpointInterval = 1, vendorId = VENDOR_ID, productId = PRODUCT_ID,
        ),
    )

    /**
     * A DAC whose only profile has channelCount=0 (UAC2 "unspecified").
     * channelCount=0 must NOT be treated as explicit mono capability.
     * The viability pre-pass filters strictly on channelCount==1, excluding this alt.
     * With no viable 1ch alts and a mono source, effectiveChannelCount=2.
     * The UAC2 unspecified alt (channelCount=0) is admitted by Stage 4 under requestedChannelCount=2
     * (since `it.channelCount == 0 || it.channelCount == requestedChannelCount`).
     */
    fun uac2UnspecifiedChannelDac(): List<DescriptorProfile> = listOf(
        DescriptorProfile(
            interfaceNumber = 1, alternateSetting = 1,
            endpointAddress = 0x01, feedbackEndpointAddress = 0x81,
            feedbackMaxPacketSize = 4, syncType = SyncType.ASYNCHRONOUS,
            channelCount = 0, subslotSize = 4, bitResolution = 32,
            maxPacketSize = 1024, sampleRates = SAMPLE_RATES,
            endpointInterval = 1, vendorId = VENDOR_ID, productId = PRODUCT_ID,
        ),
    )

    /** Build a StreamSpec from a profile and payload format — test utility. */
    fun buildStreamSpec(
        profile: DescriptorProfile,
        payloadFormat: PayloadFormat,
        sampleRateHz: Int = 48000,
        channelCount: Int = 2,
    ): StreamSpec = StreamSpec(
        sampleRateHz = sampleRateHz,
        channelCount = channelCount,
        subslotSize = profile.subslotSize,
        bitResolution = profile.bitResolution,
        payloadFormat = payloadFormat,
        endpointAddress = profile.endpointAddress,
        feedbackEndpointAddress = profile.feedbackEndpointAddress,
        feedbackMaxPacketSize = profile.feedbackMaxPacketSize,
        syncType = profile.syncType,
        maxPacketSize = profile.maxPacketSize,
    )
}
