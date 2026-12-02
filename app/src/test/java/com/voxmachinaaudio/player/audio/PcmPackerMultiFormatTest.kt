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
import org.junit.Assert.fail
import org.junit.Test

/**
 * Proof tests for multi-format PCM packer paths:
 * S32_LE, S24_IN_32 (MSB), S24_IN_32_LSB.
 */
class PcmPackerMultiFormatTest {

    // ---- Specs ----

    private val specS32 = StreamSpec(
        sampleRateHz = 48000,
        channelCount = 2,
        subslotSize = 4,
        bitResolution = 32,
        payloadFormat = PayloadFormat.S32_LE,
        endpointAddress = 0x07,
        feedbackEndpointAddress = 0x81,
        feedbackMaxPacketSize = 4,
        syncType = SyncType.ASYNCHRONOUS,
        maxPacketSize = 1024,
    )

    private val specS24In32Msb = StreamSpec(
        sampleRateHz = 48000,
        channelCount = 2,
        subslotSize = 4,
        bitResolution = 24,
        payloadFormat = PayloadFormat.S24_IN_32,
        endpointAddress = 0x07,
        feedbackEndpointAddress = 0x81,
        feedbackMaxPacketSize = 4,
        syncType = SyncType.ASYNCHRONOUS,
        maxPacketSize = 1024,
    )

    private val specS24In32Lsb = StreamSpec(
        sampleRateHz = 48000,
        channelCount = 2,
        subslotSize = 4,
        bitResolution = 24,
        payloadFormat = PayloadFormat.S24_IN_32_LSB,
        endpointAddress = 0x07,
        feedbackEndpointAddress = 0x81,
        feedbackMaxPacketSize = 4,
        syncType = SyncType.ASYNCHRONOUS,
        maxPacketSize = 1024,
    )

    // ========================================================================
    // S32_LE tests
    // ========================================================================

    @Test
    fun `S32_LE silence produces all-zero output`() {
        val input = floatArrayOf(0.0f, 0.0f, 0.0f, 0.0f)
        val result = PcmPacker.pack(input, specS32)

        assertEquals(2, result.frameCount)
        assertEquals(16, result.bytes.size) // 2 frames × 2ch × 4 bytes
        assertEquals(0L, result.clippedSamples)
        assertArrayEquals(ByteArray(16), result.bytes)
    }

    @Test
    fun `S32_LE full scale packs correctly`() {
        // +1.0 → 2_147_483_647 = 0x7FFFFFFF → LE: FF FF FF 7F
        // -1.0 → round(-1.0 * 2_147_483_647) = -2_147_483_647 = 0x80000001 → LE: 01 00 00 80
        val input = floatArrayOf(1.0f, -1.0f)
        val result = PcmPacker.pack(input, specS32)

        assertEquals(1, result.frameCount)
        assertEquals(8, result.bytes.size)
        assertEquals(0L, result.clippedSamples)

        // Left: +1.0 → 0x7FFFFFFF LE
        assertEquals(0xFF.toByte(), result.bytes[0])
        assertEquals(0xFF.toByte(), result.bytes[1])
        assertEquals(0xFF.toByte(), result.bytes[2])
        assertEquals(0x7F.toByte(), result.bytes[3])

        // Right: -1.0 → -2_147_483_647 = 0x80000001 LE
        assertEquals(0x01.toByte(), result.bytes[4])
        assertEquals(0x00.toByte(), result.bytes[5])
        assertEquals(0x00.toByte(), result.bytes[6])
        assertEquals(0x80.toByte(), result.bytes[7])
    }

    @Test
    fun `S32_LE half scale packs correctly`() {
        // +0.5 → round(0.5 * 2_147_483_647) = 1_073_741_824 = 0x40000000
        // LE: 00 00 00 40
        val input = floatArrayOf(0.5f, 0.5f)
        val result = PcmPacker.pack(input, specS32)

        assertEquals(1, result.frameCount)
        assertEquals(0L, result.clippedSamples)

        assertEquals(0x00.toByte(), result.bytes[0])
        assertEquals(0x00.toByte(), result.bytes[1])
        assertEquals(0x00.toByte(), result.bytes[2])
        assertEquals(0x40.toByte(), result.bytes[3])
    }

    @Test
    fun `S32_LE frame law holds`() {
        val bytesPerFrame = FrameMath.bytesPerFrame(specS32.channelCount, specS32.subslotSize)
        assertEquals(8, bytesPerFrame)

        val input = FloatArray(20) { 0.25f }
        val result = PcmPacker.pack(input, specS32)

        assertEquals(10, result.frameCount)
        assertEquals(10 * bytesPerFrame, result.bytes.size)
    }

    @Test
    fun `S32_LE clipping is explicit and counted`() {
        // 1.5f exceeds range → must be clamped to 0x7FFFFFFF, counted
        val input = floatArrayOf(1.5f, -1.5f)
        val result = PcmPacker.pack(input, specS32)

        assertEquals(2L, result.clippedSamples)

        // Positive clamp → 0x7FFFFFFF LE
        assertEquals(0xFF.toByte(), result.bytes[0])
        assertEquals(0xFF.toByte(), result.bytes[1])
        assertEquals(0xFF.toByte(), result.bytes[2])
        assertEquals(0x7F.toByte(), result.bytes[3])

        // Negative clamp → 0x80000000 LE (-2_147_483_648)
        assertEquals(0x00.toByte(), result.bytes[4])
        assertEquals(0x00.toByte(), result.bytes[5])
        assertEquals(0x00.toByte(), result.bytes[6])
        assertEquals(0x80.toByte(), result.bytes[7])
    }

    @Test
    fun `S32_LE uses double precision near full scale`() {
        // Float32 cannot represent 2_147_483_647 exactly (mantissa is 24 bits).
        // Double precision ensures we get the correct integer result.
        // 0.99999f as float32 → in double: 0.999989986... × 2_147_483_647 ≈ 2_147_462_164
        // Verify we get a sensible non-clamped result (not accidentally overflowed)
        val input = floatArrayOf(0.99999f, 0.99999f)
        val result = PcmPacker.pack(input, specS32)

        assertEquals(0L, result.clippedSamples)
        // The packed value should be close to but not exactly 0x7FFFFFFF
        // MSB should be 0x7F (positive, near full scale)
        assertEquals(0x7F.toByte(), result.bytes[3])
    }

    // ========================================================================
    // S24_IN_32 MSB tests
    // ========================================================================

    @Test
    fun `S24_IN_32 MSB silence produces all-zero output`() {
        val input = floatArrayOf(0.0f, 0.0f, 0.0f, 0.0f)
        val result = PcmPacker.pack(input, specS24In32Msb)

        assertEquals(2, result.frameCount)
        assertEquals(16, result.bytes.size) // 2 frames × 2ch × 4 bytes
        assertEquals(0L, result.clippedSamples)
        assertArrayEquals(ByteArray(16), result.bytes)
    }

    @Test
    fun `S24_IN_32 MSB full scale positive packs correctly`() {
        // +1.0 → 0x7FFFFF (same quantization as S24_3LE)
        // MSB-justified: [pad=0x00] [0xFF] [0xFF] [0x7F]
        val input = floatArrayOf(1.0f, 1.0f)
        val result = PcmPacker.pack(input, specS24In32Msb)

        assertEquals(1, result.frameCount)
        assertEquals(0L, result.clippedSamples)

        // Left channel
        assertEquals(0x00.toByte(), result.bytes[0]) // LSB pad
        assertEquals(0xFF.toByte(), result.bytes[1]) // bits 7:0
        assertEquals(0xFF.toByte(), result.bytes[2]) // bits 15:8
        assertEquals(0x7F.toByte(), result.bytes[3]) // bits 23:16 (MSB)
    }

    @Test
    fun `S24_IN_32 MSB full scale negative packs correctly`() {
        // -1.0 → -8_388_607 = 0xFF800001 (32-bit) → low 24 = 0x800001
        // MSB-justified: [pad=0x00] [0x01] [0x00] [0x80]
        val input = floatArrayOf(-1.0f, -1.0f)
        val result = PcmPacker.pack(input, specS24In32Msb)

        assertEquals(0L, result.clippedSamples)

        assertEquals(0x00.toByte(), result.bytes[0]) // LSB pad
        assertEquals(0x01.toByte(), result.bytes[1]) // bits 7:0
        assertEquals(0x00.toByte(), result.bytes[2]) // bits 15:8
        assertEquals(0x80.toByte(), result.bytes[3]) // bits 23:16
    }

    @Test
    fun `S24_IN_32 MSB half scale packs correctly`() {
        // +0.5 → 0x400000 = 4_194_304
        // MSB-justified: [pad=0x00] [0x00] [0x00] [0x40]
        val input = floatArrayOf(0.5f, 0.5f)
        val result = PcmPacker.pack(input, specS24In32Msb)

        assertEquals(0L, result.clippedSamples)

        assertEquals(0x00.toByte(), result.bytes[0]) // LSB pad
        assertEquals(0x00.toByte(), result.bytes[1]) // bits 7:0
        assertEquals(0x00.toByte(), result.bytes[2]) // bits 15:8
        assertEquals(0x40.toByte(), result.bytes[3]) // bits 23:16
    }

    @Test
    fun `S24_IN_32 MSB frame law holds`() {
        val bytesPerFrame = FrameMath.bytesPerFrame(specS24In32Msb.channelCount, specS24In32Msb.subslotSize)
        assertEquals(8, bytesPerFrame)

        val input = FloatArray(20) { 0.25f }
        val result = PcmPacker.pack(input, specS24In32Msb)

        assertEquals(10, result.frameCount)
        assertEquals(10 * bytesPerFrame, result.bytes.size)
    }

    // ========================================================================
    // S24_IN_32 LSB tests
    // ========================================================================

    @Test
    fun `S24_IN_32 LSB full scale positive packs correctly`() {
        // +1.0 → 0x7FFFFF
        // LSB-justified: [0xFF] [0xFF] [0x7F] [pad=0x00]
        val input = floatArrayOf(1.0f, 1.0f)
        val result = PcmPacker.pack(input, specS24In32Lsb)

        assertEquals(1, result.frameCount)
        assertEquals(0L, result.clippedSamples)

        // Left channel
        assertEquals(0xFF.toByte(), result.bytes[0]) // bits 7:0
        assertEquals(0xFF.toByte(), result.bytes[1]) // bits 15:8
        assertEquals(0x7F.toByte(), result.bytes[2]) // bits 23:16
        assertEquals(0x00.toByte(), result.bytes[3]) // MSB pad (positive → 0x00)
    }

    @Test
    fun `S24_IN_32 LSB full scale negative packs with sign extension`() {
        // -1.0 → -8_388_607 = 0xFF800001 (32-bit) → low 24 = 0x800001
        // LSB-justified: [0x01] [0x00] [0x80] [pad=0xFF] (sign-extended)
        val input = floatArrayOf(-1.0f, -1.0f)
        val result = PcmPacker.pack(input, specS24In32Lsb)

        assertEquals(0L, result.clippedSamples)

        assertEquals(0x01.toByte(), result.bytes[0]) // bits 7:0
        assertEquals(0x00.toByte(), result.bytes[1]) // bits 15:8
        assertEquals(0x80.toByte(), result.bytes[2]) // bits 23:16
        assertEquals(0xFF.toByte(), result.bytes[3]) // MSB pad (negative → sign-extended)
    }

    @Test
    fun `S24_IN_32 LSB frame law holds`() {
        val bytesPerFrame = FrameMath.bytesPerFrame(specS24In32Lsb.channelCount, specS24In32Lsb.subslotSize)
        assertEquals(8, bytesPerFrame)

        val input = FloatArray(20) { 0.25f }
        val result = PcmPacker.pack(input, specS24In32Lsb)

        assertEquals(10, result.frameCount)
        assertEquals(10 * bytesPerFrame, result.bytes.size)
    }

    // ========================================================================
    // Cross-format rejection tests
    // ========================================================================

    @Test
    fun `S32_LE spec with subslotSize 3 is rejected`() {
        val bad = specS32.copy(subslotSize = 3)
        try {
            PcmPacker.pack(floatArrayOf(0.0f, 0.0f), bad)
            fail("Expected IllegalArgumentException for S32_LE with subslotSize=3")
        } catch (e: IllegalArgumentException) {
            // Expected
        }
    }

    @Test
    fun `S24_IN_32 spec with bitResolution 32 is rejected`() {
        val bad = specS24In32Msb.copy(bitResolution = 32)
        try {
            PcmPacker.pack(floatArrayOf(0.0f, 0.0f), bad)
            fail("Expected IllegalArgumentException for S24_IN_32 with bitResolution=32")
        } catch (e: IllegalArgumentException) {
            // Expected
        }
    }

    @Test
    fun `S24_3LE spec rejected by S32_LE path`() {
        // A spec declaring S24_3LE but with subslotSize=4 should fail
        val bad = StreamSpec(
            sampleRateHz = 48000,
            channelCount = 2,
            subslotSize = 4,
            bitResolution = 24,
            payloadFormat = PayloadFormat.S24_3LE,
            endpointAddress = 0x07,
            feedbackEndpointAddress = 0x81,
            feedbackMaxPacketSize = 4,
            syncType = SyncType.ASYNCHRONOUS,
            maxPacketSize = 1024,
        )
        try {
            PcmPacker.pack(floatArrayOf(0.0f, 0.0f), bad)
            fail("Expected IllegalArgumentException for S24_3LE with subslotSize=4")
        } catch (e: IllegalArgumentException) {
            // Expected
        }
    }
}
