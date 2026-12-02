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

package com.voxmachinaaudio.player.ui.screens.annex

import com.voxmachinaaudio.player.audio.DescriptorProfile
import com.voxmachinaaudio.player.audio.SyncType
import com.voxmachinaaudio.player.audio.device.DeviceQuirkRegistry
import com.voxmachinaaudio.player.audio.device.DsdTransportOverride
import com.voxmachinaaudio.player.audio.dsd.DsdRate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * JVM unit tests for the pure helper functions in [AnnexDsdRateLogic].
 *
 * Rite of the Artificer's Annex — Gate A, Logis P0 path-level proof artifact.
 *
 * Covers:
 * - [annexFormatRateHz]: integer-kHz vs fractional formatting.
 * - [annexComputeMismatchReason]: each [DsdTransportOverride] variant, capability-present and absent.
 * - [annexComputeAdmissiblePcmRates]: admitted vs filtered rates against descriptor profiles.
 */
class AnnexDsdRateLogicTest {

    // -------------------------------------------------------------------------
    // annexFormatRateHz
    // -------------------------------------------------------------------------

    @Test
    fun `formatRateHz integer kHz formats without decimal`() {
        assertEquals("192 kHz", annexFormatRateHz(192_000))
    }

    @Test
    fun `formatRateHz integer kHz 48 formats without decimal`() {
        assertEquals("48 kHz", annexFormatRateHz(48_000))
    }

    @Test
    fun `formatRateHz 44100 formats as 44 point 1 kHz`() {
        assertEquals("44.1 kHz", annexFormatRateHz(44_100))
    }

    @Test
    fun `formatRateHz 88200 formats as 88 point 2 kHz`() {
        assertEquals("88.2 kHz", annexFormatRateHz(88_200))
    }

    @Test
    fun `formatRateHz 176400 formats as 176 point 4 kHz`() {
        assertEquals("176.4 kHz", annexFormatRateHz(176_400))
    }

    // -------------------------------------------------------------------------
    // annexComputeMismatchReason — Auto
    // -------------------------------------------------------------------------

    @Test
    fun `mismatchReason Auto preferDoP false is null`() {
        assertNull(
            annexComputeMismatchReason(
                override = DsdTransportOverride.Auto(preferDoP = false),
                dopCapableRates = emptyList(),
                admissiblePcmRates = emptyList(),
            )
        )
    }

    @Test
    fun `mismatchReason Auto preferDoP true is null`() {
        assertNull(
            annexComputeMismatchReason(
                override = DsdTransportOverride.Auto(preferDoP = true),
                dopCapableRates = emptyList(),
                admissiblePcmRates = emptyList(),
            )
        )
    }

    // -------------------------------------------------------------------------
    // annexComputeMismatchReason — ForceDoP
    // -------------------------------------------------------------------------

    @Test
    fun `mismatchReason ForceDoP with no dopCapableRates returns non-null reason`() {
        val reason = annexComputeMismatchReason(
            override = DsdTransportOverride.ForceDoP,
            dopCapableRates = emptyList(),
            admissiblePcmRates = emptyList(),
        )
        assertNotNull(reason)
        assertEquals("This DAC has no DoP path.", reason)
    }

    @Test
    fun `mismatchReason ForceDoP with dopCapableRates present returns null`() {
        assertNull(
            annexComputeMismatchReason(
                override = DsdTransportOverride.ForceDoP,
                dopCapableRates = listOf(DsdRate.DSD64, DsdRate.DSD128),
                admissiblePcmRates = emptyList(),
            )
        )
    }

    // -------------------------------------------------------------------------
    // annexComputeMismatchReason — ForceDoPCeiling
    // -------------------------------------------------------------------------

    @Test
    fun `mismatchReason ForceDoPCeiling maxDsdRate not in dopCapableRates returns non-null`() {
        // DSD256 is NOT in the DoP-capable list — only DSD64 and DSD128 are.
        val reason = annexComputeMismatchReason(
            override = DsdTransportOverride.ForceDoPCeiling(DsdRate.DSD256),
            dopCapableRates = listOf(DsdRate.DSD64, DsdRate.DSD128),
            admissiblePcmRates = emptyList(),
        )
        assertNotNull(reason)
        assertEquals("This DAC has no DoP path for DSD256.", reason)
    }

    @Test
    fun `mismatchReason ForceDoPCeiling maxDsdRate in dopCapableRates returns null`() {
        assertNull(
            annexComputeMismatchReason(
                override = DsdTransportOverride.ForceDoPCeiling(DsdRate.DSD128),
                dopCapableRates = listOf(DsdRate.DSD64, DsdRate.DSD128),
                admissiblePcmRates = emptyList(),
            )
        )
    }

    // -------------------------------------------------------------------------
    // annexComputeMismatchReason — ForcePcm
    // -------------------------------------------------------------------------

    @Test
    fun `mismatchReason ForcePcm rate not in admissiblePcmRates returns non-null`() {
        val reason = annexComputeMismatchReason(
            override = DsdTransportOverride.ForcePcm(384_000),
            dopCapableRates = emptyList(),
            admissiblePcmRates = listOf(192_000, 96_000, 48_000),
        )
        assertNotNull(reason)
        assertEquals(
            "This DAC does not advertise an admissible PCM path at 384 kHz.",
            reason,
        )
    }

    @Test
    fun `mismatchReason ForcePcm rate in admissiblePcmRates returns null`() {
        assertNull(
            annexComputeMismatchReason(
                override = DsdTransportOverride.ForcePcm(192_000),
                dopCapableRates = emptyList(),
                admissiblePcmRates = listOf(192_000, 96_000, 48_000),
            )
        )
    }

    @Test
    fun `mismatchReason ForcePcm fractional rate formats correctly in reason string`() {
        val reason = annexComputeMismatchReason(
            override = DsdTransportOverride.ForcePcm(44_100),
            dopCapableRates = emptyList(),
            admissiblePcmRates = emptyList(),
        )
        assertNotNull(reason)
        assertEquals(
            "This DAC does not advertise an admissible PCM path at 44.1 kHz.",
            reason,
        )
    }

    // -------------------------------------------------------------------------
    // annexComputeAdmissiblePcmRates
    // -------------------------------------------------------------------------

    /**
     * Build a minimal stereo S32 LE descriptor profile for the given rate set.
     * Uses SyncType.ASYNCHRONOUS — admission-stage safe for the weakling-DAC pattern.
     */
    private fun stereoS32Profile(sampleRates: Set<Int>): DescriptorProfile = DescriptorProfile(
        interfaceNumber = 1,
        alternateSetting = 1,
        endpointAddress = 0x01,
        feedbackEndpointAddress = 0x81,
        feedbackMaxPacketSize = 4,
        syncType = SyncType.ASYNCHRONOUS,
        channelCount = 2,
        subslotSize = 4,
        bitResolution = 32,
        maxPacketSize = 1024,
        sampleRates = sampleRates,
        endpointInterval = 1,
        vendorId = 0x1234,
        productId = 0x5678,
    )

    @Test
    fun `admissiblePcmRates empty profiles returns empty list`() {
        val result = annexComputeAdmissiblePcmRates(
            profiles = emptyList(),
            quirkProfile = DeviceQuirkRegistry.DEFAULT,
        )
        assertEquals(emptyList<Int>(), result)
    }

    @Test
    fun `admissiblePcmRates profile with standard rates includes all admitted rates sorted descending`() {
        val profiles = listOf(stereoS32Profile(setOf(44_100, 48_000, 96_000, 192_000)))
        val result = annexComputeAdmissiblePcmRates(
            profiles = profiles,
            quirkProfile = DeviceQuirkRegistry.DEFAULT,
        )
        // All four rates are in the profile; all should be admitted for stereo S32.
        // Result must be sorted descending.
        assert(result.isNotEmpty()) { "Expected non-empty admitted rates" }
        for (i in 0 until result.size - 1) {
            assert(result[i] > result[i + 1]) {
                "Expected descending order but found ${result[i]} <= ${result[i + 1]}"
            }
        }
        // All declared rates should be in the result (they all pass admission for this profile).
        assert(192_000 in result) { "192000 should be admitted" }
        assert(96_000 in result) { "96000 should be admitted" }
        assert(48_000 in result) { "48000 should be admitted" }
        assert(44_100 in result) { "44100 should be admitted" }
    }

    @Test
    fun `admissiblePcmRates geometry-failing rate is filtered out`() {
        // A profile whose maxPacketSize is too small to carry 192kHz stereo S32:
        // maxFrames(192k,HIGH) = ceil(192000/8000) = 24; bytesPerFrame = 2*4 = 8;
        // minPacketBytes = 24*8 = 192. maxPacketSize=191 → Stage 6 fails.
        val tinyPacketProfile = DescriptorProfile(
            interfaceNumber = 1,
            alternateSetting = 1,
            endpointAddress = 0x01,
            feedbackEndpointAddress = 0x81,
            feedbackMaxPacketSize = 4,
            syncType = SyncType.ASYNCHRONOUS,
            channelCount = 2,
            subslotSize = 4,
            bitResolution = 32,
            maxPacketSize = 191,
            sampleRates = setOf(192_000, 48_000),
            endpointInterval = 1,
            vendorId = 0x1234,
            productId = 0x5678,
        )
        val result = annexComputeAdmissiblePcmRates(
            profiles = listOf(tinyPacketProfile),
            quirkProfile = DeviceQuirkRegistry.DEFAULT,
        )
        // 192kHz should be filtered (geometry fail); 48kHz should be admitted.
        assert(192_000 !in result) { "192000 should be filtered by geometry stage" }
        assert(48_000 in result) { "48000 should be admitted" }
    }
}
