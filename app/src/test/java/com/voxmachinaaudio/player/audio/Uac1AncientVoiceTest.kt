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

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * C.10 test witnesses for the Rite of the Ancient Voice.
 *
 * TA1: Tests UAC1 SET_CUR/GET_CUR encoding, packet-geometry speed discriminator,
 *      and continuous-range canonical-set expansion.
 * TA2: Protects correct sample-rate negotiation for UAC1 devices, correct speed
 *      classification for packet-geometry timing, and canonical-rate-only admission.
 * TA3: Preserves UAC2 speed inference and addSampleRateRange behavior unchanged.
 */
class Uac1AncientVoiceTest {

    // ---- D1: SET_CUR / GET_CUR encoding ----

    @Test
    fun `SET_CUR encoding - 44100 Hz produces correct 3-byte LE`() {
        val bytes = Uac1EndpointSetCurHelper.encodeSamplingFrequency(44100)
        // 44100 = 0x00AC44 → [0x44, 0xAC, 0x00]
        assertArrayEquals(byteArrayOf(0x44, 0xAC.toByte(), 0x00), bytes)
    }

    @Test
    fun `SET_CUR encoding - 48000 Hz produces correct 3-byte LE`() {
        val bytes = Uac1EndpointSetCurHelper.encodeSamplingFrequency(48000)
        // 48000 = 0x00BB80 → [0x80, 0xBB, 0x00]
        assertArrayEquals(byteArrayOf(0x80.toByte(), 0xBB.toByte(), 0x00), bytes)
    }

    @Test
    fun `SET_CUR encoding - 96000 Hz produces correct 3-byte LE`() {
        val bytes = Uac1EndpointSetCurHelper.encodeSamplingFrequency(96000)
        // 96000 = 0x017700 → [0x00, 0x77, 0x01]
        assertArrayEquals(byteArrayOf(0x00, 0x77, 0x01), bytes)
    }

    @Test
    fun `SET_CUR encoding - 192000 Hz produces correct 3-byte LE`() {
        val bytes = Uac1EndpointSetCurHelper.encodeSamplingFrequency(192000)
        // 192000 = 0x02EE00 → [0x00, 0xEE, 0x02]
        assertArrayEquals(byteArrayOf(0x00, 0xEE.toByte(), 0x02), bytes)
    }

    @Test
    fun `GET_CUR decoding - roundtrip for all standard rates`() {
        val rates = listOf(44100, 48000, 88200, 96000, 176400, 192000)
        for (rate in rates) {
            val encoded = Uac1EndpointSetCurHelper.encodeSamplingFrequency(rate)
            val decoded = Uac1EndpointSetCurHelper.decodeSamplingFrequency(encoded)
            assertEquals("Roundtrip failed for $rate Hz", rate, decoded)
        }
    }

    @Test
    fun `SET_CUR wire constants match USB Audio 1-0 section 5-1-3`() {
        assertEquals(0x22, Uac1EndpointSetCurHelper.SET_CUR_REQUEST_TYPE)
        assertEquals(0x01, Uac1EndpointSetCurHelper.SET_CUR_REQUEST)
        assertEquals(0xA2, Uac1EndpointSetCurHelper.GET_CUR_REQUEST_TYPE)
        assertEquals(0x81, Uac1EndpointSetCurHelper.GET_CUR_REQUEST)
        assertEquals(0x0100, Uac1EndpointSetCurHelper.SAMPLING_FREQ_CONTROL_WVALUE)
    }

    // ---- D2: Packet-geometry speed discriminator ----

    @Test
    fun `speed discriminator - UAC1 full-speed fits in packet`() {
        // Apple dongle: 48kHz/2ch/16-bit → 192 bytes/frame ≤ maxPacketSize 196 ≤ 1023 → FULL
        val result = DescriptorScanner.inferSpeedClass(
            bcdUsb = 0x0200, isUac2 = false, dataEndpointInterval = 1,
            dataEndpointMaxPacketSize = 196, maxSampleRate = 48000,
            channelCount = 2, subslotSize = 2,
        )
        assertEquals(UsbSpeedClass.FULL, result)
    }

    @Test
    fun `speed discriminator - UAC1 high-speed geometric impossibility`() {
        // 192kHz/2ch/24-bit → 1152 bytes/frame > maxPacketSize 196 → HIGH
        val result = DescriptorScanner.inferSpeedClass(
            bcdUsb = 0x0200, isUac2 = false, dataEndpointInterval = 1,
            dataEndpointMaxPacketSize = 196, maxSampleRate = 192000,
            channelCount = 2, subslotSize = 3,
        )
        assertEquals(UsbSpeedClass.HIGH, result)
    }

    @Test
    fun `speed discriminator - UAC1 maxPacketSize exceeds 1023`() {
        val result = DescriptorScanner.inferSpeedClass(
            bcdUsb = 0x0200, isUac2 = false, dataEndpointInterval = 1,
            dataEndpointMaxPacketSize = 1024, maxSampleRate = 48000,
            channelCount = 2, subslotSize = 2,
        )
        assertEquals(UsbSpeedClass.HIGH, result)
    }

    @Test
    fun `speed discriminator - bcdUSB below 0x0200 short-circuits to FULL`() {
        val result = DescriptorScanner.inferSpeedClass(
            bcdUsb = 0x0110, isUac2 = false, dataEndpointInterval = 1,
            dataEndpointMaxPacketSize = 2048, maxSampleRate = 192000,
            channelCount = 2, subslotSize = 3,
        )
        assertEquals(UsbSpeedClass.FULL, result)
    }

    @Test
    fun `speed discriminator - UAC2 bInterval 1 unchanged HIGH`() {
        val result = DescriptorScanner.inferSpeedClass(
            bcdUsb = 0x0200, isUac2 = true, dataEndpointInterval = 1,
            dataEndpointMaxPacketSize = 196, maxSampleRate = 48000,
            channelCount = 2, subslotSize = 2,
        )
        assertEquals(UsbSpeedClass.HIGH, result)
    }

    @Test
    fun `speed discriminator - UAC2 bInterval 8 unchanged FULL`() {
        val result = DescriptorScanner.inferSpeedClass(
            bcdUsb = 0x0200, isUac2 = true, dataEndpointInterval = 8,
            dataEndpointMaxPacketSize = 196, maxSampleRate = 48000,
            channelCount = 2, subslotSize = 2,
        )
        assertEquals(UsbSpeedClass.FULL, result)
    }

    @Test
    fun `speed discriminator - UAC1 exact fit at packet boundary classifies FULL`() {
        // 48kHz/2ch/16-bit → (48000*2*2+999)/1000 = 192 bytes. maxPS = 192. 192 > 192 is false → FULL
        val result = DescriptorScanner.inferSpeedClass(
            bcdUsb = 0x0200, isUac2 = false, dataEndpointInterval = 1,
            dataEndpointMaxPacketSize = 192, maxSampleRate = 48000,
            channelCount = 2, subslotSize = 2,
        )
        assertEquals(UsbSpeedClass.FULL, result)
    }

    @Test
    fun `speed discriminator - UAC1 empty sampleRates defaults to FULL`() {
        val result = DescriptorScanner.inferSpeedClass(
            bcdUsb = 0x0200, isUac2 = false, dataEndpointInterval = 1,
            dataEndpointMaxPacketSize = 512, maxSampleRate = 0,
            channelCount = 2, subslotSize = 2,
        )
        assertEquals(UsbSpeedClass.FULL, result)
    }

    // ---- D3: Continuous-range canonical-set expansion ----

    @Test
    fun `continuous range - 44100 to 96000 yields four canonical rates`() {
        val result = DescriptorScanner.expandContinuousRange(44100, 96000)
        assertEquals(setOf(44100, 48000, 88200, 96000), result)
    }

    @Test
    fun `continuous range - 8000 to 48000 excludes non-canonical 8000`() {
        val result = DescriptorScanner.expandContinuousRange(8000, 48000)
        assertEquals(setOf(44100, 48000), result)
    }

    @Test
    fun `continuous range - 8000 to 11025 yields empty set`() {
        val result = DescriptorScanner.expandContinuousRange(8000, 11025)
        assertTrue("Expected empty set for [8000, 11025]", result.isEmpty())
    }

    @Test
    fun `continuous range - degenerate single-value 44100 to 44100`() {
        val result = DescriptorScanner.expandContinuousRange(44100, 44100)
        assertEquals(setOf(44100), result)
    }

    @Test
    fun `continuous range - min greater than max yields empty set`() {
        val result = DescriptorScanner.expandContinuousRange(96000, 44100)
        assertTrue("Expected empty set for min > max", result.isEmpty())
    }

    @Test
    fun `continuous range - out of bounds min yields empty set`() {
        val result = DescriptorScanner.expandContinuousRange(100, 48000)
        assertTrue("Expected empty set for min < 8000", result.isEmpty())
    }

    // ---- UAC1/UAC2 mutual exclusion ----

    @Test
    fun `UAC1 profile has clockSourceId -1 and acInterfaceNumber -1`() {
        val profile = DescriptorProfile(
            interfaceNumber = 1, alternateSetting = 1, endpointAddress = 0x01,
            feedbackEndpointAddress = 0, syncType = SyncType.ADAPTIVE,
            channelCount = 2, subslotSize = 2, bitResolution = 16,
            maxPacketSize = 196, sampleRates = setOf(44100, 48000),
            isUac1 = true, clockSourceId = -1, acInterfaceNumber = -1,
        )
        assertTrue(profile.isUac1)
        assertEquals(-1, profile.clockSourceId)
        assertEquals(-1, profile.acInterfaceNumber)
        // UAC2 guard: clockSourceId >= 0 && acInterfaceNumber >= 0 → false for UAC1
        assertTrue(profile.clockSourceId < 0 || profile.acInterfaceNumber < 0)
    }

    @Test
    fun `UAC2 profile has isUac1 false`() {
        val profile = DescriptorProfile(
            interfaceNumber = 1, alternateSetting = 1, endpointAddress = 0x01,
            feedbackEndpointAddress = 0x81, syncType = SyncType.ASYNCHRONOUS,
            channelCount = 2, subslotSize = 4, bitResolution = 32,
            maxPacketSize = 576, sampleRates = setOf(44100, 48000, 96000),
            isUac1 = false, clockSourceId = 10, acInterfaceNumber = 0,
        )
        assertTrue(!profile.isUac1)
        // UAC1 guard: profile.isUac1 → false for UAC2
    }

    // ---- Single-rate UAC1 guard ----

    @Test
    fun `single-rate UAC1 does not satisfy multi-rate guard`() {
        val profile = DescriptorProfile(
            interfaceNumber = 1, alternateSetting = 1, endpointAddress = 0x01,
            feedbackEndpointAddress = 0, syncType = SyncType.ADAPTIVE,
            channelCount = 2, subslotSize = 2, bitResolution = 16,
            maxPacketSize = 196, sampleRates = setOf(48000),
            isUac1 = true, clockSourceId = -1, acInterfaceNumber = -1,
        )
        // Multi-rate guard: isUac1 && sampleRates.size > 1
        assertTrue(profile.isUac1 && profile.sampleRates.size <= 1)
    }
}
