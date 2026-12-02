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
import com.voxmachinaaudio.player.audio.PayloadFormat
import com.voxmachinaaudio.player.audio.SyncType
import com.voxmachinaaudio.player.audio.device.DeviceQuirkProfile
import com.voxmachinaaudio.player.audio.device.DeviceQuirkRegistry
import com.voxmachinaaudio.player.audio.device.SetCurBehavior
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Phase 1 tests: admission filtering — purely eliminative.
 */
class RegimeAdmissionFilterTest {

    private val tc44GripQuirk = DeviceQuirkRegistry.profileFor(0x3302, 0x43DB)

    // --- Rejection paths ---

    @Test
    fun `empty profiles yields NO_PROFILES_AVAILABLE`() {
        val result = RegimeAdmissionFilter.admit(
            profiles = emptyList(),
            requestedSampleRateHz = 48000,
            requestedChannelCount = 2,
            quirkProfile = DeviceQuirkRegistry.DEFAULT,
        )
        assertTrue(result.admitted.isEmpty())
        assertEquals(TrackRejectionReason.NO_PROFILES_AVAILABLE, result.rejectionReason)
    }

    @Test
    fun `all profiles blacklisted yields ALL_EXCLUDED_BY_BLACKLIST`() {
        val quirk = DeviceQuirkProfile(
            vendorId = 0, productId = 0, displayName = "Test",
            postSetCurDelayMs = 0L, clockRangeQueryReliable = true,
            setCurBehavior = SetCurBehavior.SKIP,
            stableSampleRatesHz = setOf(48000),
            blacklistedAlternateSettings = setOf(1, 2, 3, 4),
        )
        val result = RegimeAdmissionFilter.admit(
            profiles = TestProfiles.weaklingDac(),
            requestedSampleRateHz = 48000,
            requestedChannelCount = 2,
            quirkProfile = quirk,
        )
        assertTrue(result.admitted.isEmpty())
        assertEquals(TrackRejectionReason.ALL_EXCLUDED_BY_BLACKLIST, result.rejectionReason)
        assertEquals(4, result.excluded)
    }

    @Test
    fun `request 88200Hz yields NO_SAMPLE_RATE_MATCH`() {
        val result = RegimeAdmissionFilter.admit(
            profiles = TestProfiles.weaklingDac(),
            requestedSampleRateHz = 88200,
            requestedChannelCount = 2,
            quirkProfile = tc44GripQuirk,
        )
        assertTrue(result.admitted.isEmpty())
        assertEquals(TrackRejectionReason.NO_SAMPLE_RATE_MATCH, result.rejectionReason)
    }

    @Test
    fun `request 6-channel yields NO_CHANNEL_MATCH`() {
        val result = RegimeAdmissionFilter.admit(
            profiles = TestProfiles.weaklingDac(),
            requestedSampleRateHz = 48000,
            requestedChannelCount = 6,
            quirkProfile = tc44GripQuirk,
        )
        assertTrue(result.admitted.isEmpty())
        assertEquals(TrackRejectionReason.NO_CHANNEL_MATCH, result.rejectionReason)
    }

    @Test
    fun `exotic sub5 bit20 yields NO_KNOWN_PACKER`() {
        val exotic = DescriptorProfile(
            interfaceNumber = 1, alternateSetting = 1, endpointAddress = 0x01,
            feedbackEndpointAddress = 0x81, syncType = SyncType.ASYNCHRONOUS,
            channelCount = 2, subslotSize = 5, bitResolution = 20,
            maxPacketSize = 1024, sampleRates = setOf(48000), endpointInterval = 1,
        )
        val result = RegimeAdmissionFilter.admit(
            profiles = listOf(exotic),
            requestedSampleRateHz = 48000,
            requestedChannelCount = 2,
            quirkProfile = DeviceQuirkRegistry.DEFAULT,
        )
        assertTrue(result.admitted.isEmpty())
        assertEquals(TrackRejectionReason.NO_KNOWN_PACKER, result.rejectionReason)
    }

    @Test
    fun `maxPacketSize too small yields PACKET_GEOMETRY_EXCEEDED`() {
        val tiny = TestProfiles.alt3S32().copy(maxPacketSize = 10)
        val result = RegimeAdmissionFilter.admit(
            profiles = listOf(tiny),
            requestedSampleRateHz = 48000,
            requestedChannelCount = 2,
            quirkProfile = DeviceQuirkRegistry.DEFAULT,
        )
        assertTrue(result.admitted.isEmpty())
        assertEquals(TrackRejectionReason.PACKET_GEOMETRY_EXCEEDED, result.rejectionReason)
    }

    @Test
    fun `extreme sample rate yields INSUFFICIENT_BUFFER_HEADROOM (Stage 7)`() {
        // Stage 7 math at 1ch, rate R (bufferBytesPerFrame = channelCount*4 = 4):
        //   byteCapFrames = MAX_DECODE_BUFFER_BYTES / 4 = 2_097_152 / 4 = 524_288
        //   decodeBufferMs = 524_288 * 1000 / R
        // Failure when decodeBufferMs < MIN_VIABLE_BUFFER_MS (100ms) → R > 5_242_880.
        // Using R = 5_300_000: decodeBufferMs = 524_288_000 / 5_300_000 ≈ 98.9ms < 100 ✗
        //
        // A large maxPacketSize (16384) is needed so Stage 6 (geometry) does not fire first
        // at this extreme rate: maxPacketLengthBytes = ceil(5_300_000 / 8000) * 4 = 2_650 bytes,
        // which exceeds the default 1024 but fits in 16384.
        val extremeRate = DescriptorProfile(
            interfaceNumber = 1, alternateSetting = 1,
            endpointAddress = 0x01, feedbackEndpointAddress = 0x81,
            feedbackMaxPacketSize = 4, syncType = SyncType.ASYNCHRONOUS,
            channelCount = 1, subslotSize = 4, bitResolution = 32,
            maxPacketSize = 16384, sampleRates = setOf(5_300_000),
            endpointInterval = 1,
        )
        val result = RegimeAdmissionFilter.admit(
            profiles = listOf(extremeRate),
            requestedSampleRateHz = 5_300_000,
            requestedChannelCount = 1,
            quirkProfile = DeviceQuirkRegistry.DEFAULT,
        )
        assertTrue(result.admitted.isEmpty())
        assertEquals(TrackRejectionReason.INSUFFICIENT_BUFFER_HEADROOM, result.rejectionReason)
    }

    // --- TC44Grip success path ---

    @Test
    fun `TC44Grip 48kHz stereo admits 3, excludes Alt 4`() {
        val result = RegimeAdmissionFilter.admit(
            profiles = TestProfiles.weaklingDac(),
            requestedSampleRateHz = 48000,
            requestedChannelCount = 2,
            quirkProfile = tc44GripQuirk,
        )
        assertNull(result.rejectionReason)
        assertEquals(3, result.admitted.size)
        assertEquals(1, result.excluded)

        // Verify no Alt 4 in admitted
        val admittedAlts = result.admitted.map { it.profile.alternateSetting }.toSet()
        assertTrue(1 in admittedAlts)
        assertTrue(2 in admittedAlts)
        assertTrue(3 in admittedAlts)
        assertTrue(4 !in admittedAlts)
    }

    @Test
    fun `TC44Grip admitted candidates carry correct PayloadFormats`() {
        val result = RegimeAdmissionFilter.admit(
            profiles = TestProfiles.weaklingDac(),
            requestedSampleRateHz = 48000,
            requestedChannelCount = 2,
            quirkProfile = tc44GripQuirk,
        )
        val byAlt = result.admitted.associateBy { it.profile.alternateSetting }
        assertEquals(PayloadFormat.S16_LE, byAlt[1]?.payloadFormat)
        assertEquals(PayloadFormat.S24_3LE, byAlt[2]?.payloadFormat)
        assertEquals(PayloadFormat.S32_LE, byAlt[3]?.payloadFormat)
    }

    // --- Channel count 0 convention ---

    @Test
    fun `channelCount 0 profile not eliminated by channel filter`() {
        val unspecified = TestProfiles.alt2S24().copy(channelCount = 0)
        val result = RegimeAdmissionFilter.admit(
            profiles = listOf(unspecified),
            requestedSampleRateHz = 48000,
            requestedChannelCount = 2,
            quirkProfile = DeviceQuirkRegistry.DEFAULT,
        )
        assertNull(result.rejectionReason)
        assertEquals(1, result.admitted.size)
    }

    // --- inferPayloadFormat ---

    @Test
    fun `inferPayloadFormat all known combinations`() {
        assertEquals(PayloadFormat.S16_LE, RegimeAdmissionFilter.inferPayloadFormat(2, 16))
        assertEquals(PayloadFormat.S16_LE, RegimeAdmissionFilter.inferPayloadFormat(2, 8))
        assertEquals(PayloadFormat.S24_3LE, RegimeAdmissionFilter.inferPayloadFormat(3, 24))
        assertEquals(PayloadFormat.S24_IN_32, RegimeAdmissionFilter.inferPayloadFormat(4, 24))
        assertEquals(PayloadFormat.S32_LE, RegimeAdmissionFilter.inferPayloadFormat(4, 32))
    }

    @Test
    fun `inferPayloadFormat unknown returns null`() {
        assertNull(RegimeAdmissionFilter.inferPayloadFormat(5, 20))
        assertNull(RegimeAdmissionFilter.inferPayloadFormat(3, 16))
        assertNull(RegimeAdmissionFilter.inferPayloadFormat(1, 8))
    }

    /**
     * Producer-side contract test — Standing Compact Law (Burnished Container Gate 2).
     *
     * Any non-null result must be in the permitted allowlist. New tokens added to
     * inferPayloadFormat's `when` arms MUST be explicitly added to the allowlist here.
     * This catches unknown drift at test-time.
     *
     * The full matrix `(subslotSize ∈ {1,2,3,4}, bitResolution ∈ {16,24,32})` is exercised.
     * `S24_IN_32_LSB` is included as defensive over-inclusion: it is not currently emitted
     * by `inferPayloadFormat`, but if a future descriptor variant adds it, this test should
     * NOT fail. The allowlist tightening's purpose is to catch unknown WL-FC-family-or-new-token
     * drift, not to over-constrain to currently-shipped behavior.
     */
    @Test
    fun `inferPayloadFormat never emits WL-FC family or DSD tokens over full descriptor matrix`() {
        val allowlist = setOf(
            null,
            PayloadFormat.S16_LE,
            PayloadFormat.S24_3LE,
            PayloadFormat.S24_IN_32,
            PayloadFormat.S24_IN_32_LSB,
            PayloadFormat.S32_LE,
        )
        val subslotSizes = listOf(1, 2, 3, 4)
        val bitResolutions = listOf(16, 24, 32)
        for (subslot in subslotSizes) {
            for (bitRes in bitResolutions) {
                val result = RegimeAdmissionFilter.inferPayloadFormat(subslot, bitRes)
                assertTrue(
                    "inferPayloadFormat($subslot, $bitRes) returned $result — not in allowlist. " +
                        "Any new token added to the function's `when` MUST be added here explicitly. " +
                        "This catches unknown drift at test-time rather than allowing silent passthrough.",
                    result in allowlist,
                )
            }
        }
    }

    // --- Continuous-range admission (Rite of the Ancient Voice Coda, T1b binder leg) ---

    /**
     * A non-canonical in-band continuous rate (64000 within [44100, 192000]) must be ADMITTED
     * by Stage 3 — not rejected as NO_SAMPLE_RATE_MATCH — even though it is absent from the
     * discrete set. This is the binding seam (Gate B); the classifier (Gate A) admitting the
     * same rate is proved in [RateSwitchModeTest]/[SessionCreationDispatcherTest]. Together
     * they witness Invariant 5 (both gates share one vocabulary).
     */
    @Test
    fun `continuous in-band non-canonical rate is admitted by Stage 3`() {
        val continuous = DescriptorProfile(
            interfaceNumber = 1, alternateSetting = 1, endpointAddress = 0x01,
            feedbackEndpointAddress = 0, syncType = SyncType.ADAPTIVE,
            channelCount = 2, subslotSize = 2, bitResolution = 16,
            maxPacketSize = 1024, sampleRates = setOf(44100, 192000),
            isUac1 = true, clockSourceId = -1, acInterfaceNumber = -1,
            endpointSamplingFreqControl = true, continuousRange = 44100..192000,
        )
        val result = RegimeAdmissionFilter.admit(
            profiles = listOf(continuous),
            requestedSampleRateHz = 64000, // non-canonical, in-range, not in discrete set
            requestedChannelCount = 2,
            quirkProfile = DeviceQuirkRegistry.DEFAULT,
        )
        assertNull("64000 must not be rejected as NO_SAMPLE_RATE_MATCH", result.rejectionReason)
        assertEquals(1, result.admitted.size)
        assertEquals(1, result.admitted.first().profile.alternateSetting)
    }

    @Test
    fun `out-of-range rate on a continuous profile still yields NO_SAMPLE_RATE_MATCH`() {
        val continuous = DescriptorProfile(
            interfaceNumber = 1, alternateSetting = 1, endpointAddress = 0x01,
            feedbackEndpointAddress = 0, syncType = SyncType.ADAPTIVE,
            channelCount = 2, subslotSize = 2, bitResolution = 16,
            maxPacketSize = 1024, sampleRates = setOf(44100, 192000),
            isUac1 = true, clockSourceId = -1, acInterfaceNumber = -1,
            endpointSamplingFreqControl = true, continuousRange = 44100..192000,
        )
        val result = RegimeAdmissionFilter.admit(
            profiles = listOf(continuous),
            requestedSampleRateHz = 384000, // above tUpper
            requestedChannelCount = 2,
            quirkProfile = DeviceQuirkRegistry.DEFAULT,
        )
        assertTrue(result.admitted.isEmpty())
        assertEquals(TrackRejectionReason.NO_SAMPLE_RATE_MATCH, result.rejectionReason)
    }
}
