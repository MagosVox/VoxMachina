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

package com.voxmachinaaudio.player.audio.diagnostics

import com.voxmachinaaudio.player.audio.DescriptorProfile
import com.voxmachinaaudio.player.audio.SyncType
import com.voxmachinaaudio.player.audio.UsbSpeedClass
import com.voxmachinaaudio.player.ui.viewmodel.serializeProfiles
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Unit tests for [ProfileMapper.toPublicSlice] and [serializeProfiles].
 *
 * **Coverage (Test 9 per campaign spec):**
 * - ASYNCHRONOUS syncType + PCM formatType → sync="async", fmt="pcm", uac=2
 * - ADAPTIVE syncType + DSD_RAW formatType + isUac1=true → sync="adaptive", fmt="dsd_raw", uac=1
 * - SYNCHRONOUS syncType + PCM → sync="sync", fmt="pcm"
 * - NONE syncType → sync="none" slice (kept, not skipped)
 * - formatType=0x02 (non-{0x01,0x06}) → [Result.failure] (skipped alt)
 * - continuousRange=null → range field is null
 * - continuousRange=44100..192000 → range=[44100,192000]
 * - sampleRates unsorted → sorted ascending in PublicProfile
 * - UsbSpeedClass.HIGH → speed="high" (regression guard for .name.lowercase())
 * - UsbSpeedClass.FULL → speed="full"
 * - 17-profile list → cappedProfiles has 16 (truncation by executeWitnessCommit)
 * - 0-valid-profile list → serializeProfiles returns "[]"
 *
 * Rite of the Witnessing — G2 Test 9.
 */
class ProfileMapperTest {

    // -------------------------------------------------------------------------
    // Builder helper
    // -------------------------------------------------------------------------

    private fun profile(
        interfaceNumber: Int = 1,
        alternateSetting: Int = 1,
        syncType: SyncType = SyncType.ASYNCHRONOUS,
        formatType: Int = DescriptorProfile.FORMAT_TYPE_PCM,
        isUac1: Boolean = false,
        channelCount: Int = 2,
        subslotSize: Int = 4,
        bitResolution: Int = 32,
        sampleRates: Set<Int> = setOf(44_100, 96_000),
        continuousRange: IntRange? = null,
        usbSpeedClass: UsbSpeedClass = UsbSpeedClass.HIGH,
    ): DescriptorProfile = DescriptorProfile(
        interfaceNumber = interfaceNumber,
        alternateSetting = alternateSetting,
        endpointAddress = 0x01,
        feedbackEndpointAddress = 0x81,
        syncType = syncType,
        channelCount = channelCount,
        subslotSize = subslotSize,
        bitResolution = bitResolution,
        maxPacketSize = 512,
        sampleRates = sampleRates,
        formatType = formatType,
        isUac1 = isUac1,
        continuousRange = continuousRange,
        usbSpeedClass = usbSpeedClass,
    )

    // -------------------------------------------------------------------------
    // Sync type mapping
    // -------------------------------------------------------------------------

    @Test
    fun `ASYNCHRONOUS syncType maps to async string`() {
        val result = ProfileMapper.toPublicSlice(profile(syncType = SyncType.ASYNCHRONOUS))
        assertTrue("Should be success", result.isSuccess)
        assertEquals("async", (result as Result.Success).value.syncType)
    }

    @Test
    fun `ADAPTIVE syncType maps to adaptive string`() {
        val result = ProfileMapper.toPublicSlice(profile(syncType = SyncType.ADAPTIVE))
        assertTrue("Should be success", result.isSuccess)
        assertEquals("adaptive", (result as Result.Success).value.syncType)
    }

    @Test
    fun `SYNCHRONOUS syncType maps to sync string`() {
        val result = ProfileMapper.toPublicSlice(profile(syncType = SyncType.SYNCHRONOUS))
        assertTrue("Should be success", result.isSuccess)
        assertEquals("sync", (result as Result.Success).value.syncType)
    }

    @Test
    fun `NONE syncType maps to none string`() {
        val result = ProfileMapper.toPublicSlice(profile(syncType = SyncType.NONE))
        assertTrue("Should be success", result.isSuccess)
        assertEquals("none", (result as Result.Success).value.syncType)
    }

    // -------------------------------------------------------------------------
    // Format type mapping
    // -------------------------------------------------------------------------

    @Test
    fun `FORMAT_TYPE_PCM (0x01) maps to pcm`() {
        val result = ProfileMapper.toPublicSlice(profile(formatType = DescriptorProfile.FORMAT_TYPE_PCM))
        assertTrue("Should be success", result.isSuccess)
        assertEquals("pcm", (result as Result.Success).value.formatType)
    }

    @Test
    fun `FORMAT_TYPE_RAW_DATA (0x06) maps to dsd_raw`() {
        val result = ProfileMapper.toPublicSlice(
            profile(formatType = DescriptorProfile.FORMAT_TYPE_RAW_DATA),
        )
        assertTrue("Should be success", result.isSuccess)
        assertEquals("dsd_raw", (result as Result.Success).value.formatType)
    }

    @Test
    fun `formatType 0x02 (non-standard) produces failure (skipped alt)`() {
        val result = ProfileMapper.toPublicSlice(profile(formatType = 0x02))
        assertTrue("Should be failure for unsupported formatType", result.isFailure)
        val err = (result as Result.Failure).error
        assertTrue(err is ProfileMapper.SkipReason.UnsupportedFormatType)
        assertEquals(0x02, (err as ProfileMapper.SkipReason.UnsupportedFormatType).rawFormatType)
    }

    // -------------------------------------------------------------------------
    // UAC version
    // -------------------------------------------------------------------------

    @Test
    fun `isUac1=false produces uac=2`() {
        val result = ProfileMapper.toPublicSlice(profile(isUac1 = false))
        assertEquals(2, (result as Result.Success).value.uac)
    }

    @Test
    fun `isUac1=true produces uac=1`() {
        val result = ProfileMapper.toPublicSlice(profile(isUac1 = true))
        assertEquals(1, (result as Result.Success).value.uac)
    }

    // -------------------------------------------------------------------------
    // Continuous range
    // -------------------------------------------------------------------------

    @Test
    fun `continuousRange null produces null range in PublicProfile`() {
        val result = ProfileMapper.toPublicSlice(profile(continuousRange = null))
        val pub = (result as Result.Success).value
        assertEquals("range should be null for discrete-rate profile", null, pub.continuousRange)
    }

    @Test
    fun `continuousRange 44100 to 192000 preserved`() {
        val result = ProfileMapper.toPublicSlice(profile(continuousRange = 44_100..192_000))
        val pub = (result as Result.Success).value
        assertEquals(44_100..192_000, pub.continuousRange)
    }

    // -------------------------------------------------------------------------
    // Sample rates: sorted ascending
    // -------------------------------------------------------------------------

    @Test
    fun `sample rates sorted ascending in PublicProfile`() {
        val result = ProfileMapper.toPublicSlice(
            profile(sampleRates = setOf(192_000, 44_100, 96_000)),
        )
        val pub = (result as Result.Success).value
        assertEquals(listOf(44_100, 96_000, 192_000), pub.sampleRates)
    }

    // -------------------------------------------------------------------------
    // USB speed class — rev7 regression guard for .name.lowercase() correctness
    // -------------------------------------------------------------------------

    @Test
    fun `UsbSpeedClass HIGH maps to high`() {
        val result = ProfileMapper.toPublicSlice(profile(usbSpeedClass = UsbSpeedClass.HIGH))
        assertEquals("high", (result as Result.Success).value.usbSpeedClass)
    }

    @Test
    fun `UsbSpeedClass FULL maps to full`() {
        val result = ProfileMapper.toPublicSlice(profile(usbSpeedClass = UsbSpeedClass.FULL))
        assertEquals("full", (result as Result.Success).value.usbSpeedClass)
    }

    // -------------------------------------------------------------------------
    // ASYNCHRONOUS + DSD_RAW + isUac1 compound case
    // -------------------------------------------------------------------------

    @Test
    fun `ADAPTIVE DSD_RAW isUac1 true → sync=adaptive fmt=dsd_raw uac=1`() {
        val result = ProfileMapper.toPublicSlice(
            profile(
                syncType = SyncType.ADAPTIVE,
                formatType = DescriptorProfile.FORMAT_TYPE_RAW_DATA,
                isUac1 = true,
            ),
        )
        val pub = (result as Result.Success).value
        assertEquals("adaptive", pub.syncType)
        assertEquals("dsd_raw", pub.formatType)
        assertEquals(1, pub.uac)
    }

    // -------------------------------------------------------------------------
    // serializeProfiles: empty list
    // -------------------------------------------------------------------------

    @Test
    fun `serializeProfiles with empty list returns empty JSON array`() {
        val json = serializeProfiles(emptyList())
        assertEquals("[]", json)
    }

    // -------------------------------------------------------------------------
    // 17 profiles → truncated to 16 by executeWitnessCommit cap logic
    //
    // The truncation is applied in executeWitnessCommit, not in serializeProfiles
    // directly. We exercise the cap logic here by building 17 PublicProfile values,
    // sorting and taking 16, then verifying serializeProfiles receives 16 objects.
    // -------------------------------------------------------------------------

    @Test
    fun `17 profiles truncated to 16 by if-alt sort and cap`() {
        // Build 17 valid descriptor profiles with increasing (if, alt) pairs.
        val rawProfiles = (0 until 17).map { i ->
            profile(interfaceNumber = 1, alternateSetting = i + 1)
        }

        // Mimic the executeWitnessCommit cap logic: map → filter success → sort → take 16
        val mapped = rawProfiles
            .map { ProfileMapper.toPublicSlice(it) }
            .filterIsInstance<Result.Success<ProfileMapper.PublicProfile>>()
            .map { it.value }

        val cappedProfiles = if (mapped.size > 16) {
            mapped.sortedWith(compareBy({ it.interfaceNumber }, { it.alternateSetting })).take(16)
        } else {
            mapped
        }

        assertEquals("Should have capped at 16 profiles", 16, cappedProfiles.size)

        // serializeProfiles over 16 profiles should produce a non-empty JSON array
        val json = serializeProfiles(cappedProfiles)
        assertTrue("JSON must start with [", json.startsWith("["))
        assertTrue("JSON must end with ]", json.endsWith("]"))
        // Count the number of top-level profile objects — each starts with {"alt":
        val objectCount = json.split("{\"alt\":").size - 1
        assertEquals("16 profile objects in JSON", 16, objectCount)
    }

    // -------------------------------------------------------------------------
    // 0-valid profiles (all skipped by filter)
    // -------------------------------------------------------------------------

    @Test
    fun `0 valid profiles after filter produces empty serializeProfiles output`() {
        // Unsupported formatType → all filtered out
        val rawProfiles = (0 until 3).map { i ->
            profile(interfaceNumber = 1, alternateSetting = i + 1, formatType = 0x02)
        }

        val validProfiles = rawProfiles
            .map { ProfileMapper.toPublicSlice(it) }
            .filterIsInstance<Result.Success<ProfileMapper.PublicProfile>>()
            .map { it.value }

        assertTrue("Valid profile list should be empty", validProfiles.isEmpty())
        assertEquals("[]", serializeProfiles(validProfiles))
    }

    // -------------------------------------------------------------------------
    // End to end: sync=none alts → toPublicSlice → serializeProfiles (vector V11)
    // -------------------------------------------------------------------------

    @Test
    fun `NONE-sync two-alt UAC1 full-speed interface serializes to the V11 canonical string`() {
        val raw = listOf(
            profile(
                interfaceNumber = 4, alternateSetting = 2, syncType = SyncType.NONE,
                isUac1 = true, subslotSize = 2, bitResolution = 16,
                sampleRates = setOf(96_000, 44_100, 48_000), usbSpeedClass = UsbSpeedClass.FULL,
            ),
            profile(
                interfaceNumber = 4, alternateSetting = 1, syncType = SyncType.NONE,
                isUac1 = true, subslotSize = 3, bitResolution = 24,
                sampleRates = setOf(96_000, 44_100, 48_000), usbSpeedClass = UsbSpeedClass.FULL,
            ),
        )
        val slices = raw
            .map { ProfileMapper.toPublicSlice(it) }
            .filterIsInstance<Result.Success<ProfileMapper.PublicProfile>>()
            .map { it.value }
        assertEquals("Both NONE alts must survive the mapper", 2, slices.size)

        val json = serializeProfiles(slices)
        val expected =
            """[{"alt":1,"bits":24,"channels":2,"fmt":"pcm","if":4,"range":null,"rates":[44100,48000,96000],"speed":"full","subslot":3,"sync":"none","uac":1},{"alt":2,"bits":16,"channels":2,"fmt":"pcm","if":4,"range":null,"rates":[44100,48000,96000],"speed":"full","subslot":2,"sync":"none","uac":1}]"""
        assertEquals(expected, json)
        assertEquals(285, json.toByteArray(Charsets.UTF_8).size)
        val hex = java.security.MessageDigest.getInstance("SHA-256")
            .digest(json.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
        assertEquals("77f704fdaa80cb7007278d5cca5b2706dcf2680b57123a505cb5c2d479bdb32a", hex)
    }
}
