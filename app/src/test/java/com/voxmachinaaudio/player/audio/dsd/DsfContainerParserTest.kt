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

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

class DsfContainerParserTest {

    // ---- DsdRate ----

    @Test
    fun `DsdRate -- all rates have correct bitRateHz`() {
        assertEquals(2_822_400L, DsdRate.DSD64.bitRateHz)
        assertEquals(5_644_800L, DsdRate.DSD128.bitRateHz)
        assertEquals(11_289_600L, DsdRate.DSD256.bitRateHz)
        assertEquals(22_579_200L, DsdRate.DSD512.bitRateHz)
    }

    @Test
    fun `DsdRate -- multipliers are powers of 64`() {
        assertEquals(64, DsdRate.DSD64.multiplier)
        assertEquals(128, DsdRate.DSD128.multiplier)
        assertEquals(256, DsdRate.DSD256.multiplier)
        assertEquals(512, DsdRate.DSD512.multiplier)
    }

    @Test
    fun `DsdRate -- fromBitRateHz resolves known rates`() {
        assertEquals(DsdRate.DSD64, DsdRate.fromBitRateHz(2_822_400L))
        assertEquals(DsdRate.DSD128, DsdRate.fromBitRateHz(5_644_800L))
        assertEquals(DsdRate.DSD256, DsdRate.fromBitRateHz(11_289_600L))
    }

    @Test
    fun `DsdRate -- fromBitRateHz returns null for unknown rate`() {
        assertNull(DsdRate.fromBitRateHz(44100L))
        assertNull(DsdRate.fromBitRateHz(0L))
    }

    // ---- Synthetic DSF parsing ----

    @Test
    fun `parse -- minimal synthetic DSD64 stereo DSF`() {
        val dsf = buildSyntheticDsf(
            channelType = 2,
            channelCount = 2,
            sampleRateHz = 2_822_400,
            sampleCountPerChannel = 2_822_400L * 10, // 10 seconds
            dataPayloadSize = 4096L * 2, // minimal
        )
        val meta = DsfContainerParser.parse(ByteArrayInputStream(dsf))

        assertEquals(2, meta.channelCount)
        assertEquals(2, meta.channelType)
        assertEquals(2_822_400L, meta.sampleRateHz)
        assertEquals(1, meta.bitsPerSample)
        assertEquals(DsdRate.DSD64, meta.dsdRate)
        assertEquals(2_822_400L * 10, meta.sampleCountPerChannel)
        assertEquals(4096, meta.blockSizePerChannel)
        assertEquals(1, meta.formatVersion)
        assertEquals(0, meta.formatId)
        assertEquals(10_000L, meta.durationMs)
        assertEquals(92L, meta.dataOffset) // 28 + 52 + 12
    }

    @Test
    fun `parse -- DSD128 stereo`() {
        val dsf = buildSyntheticDsf(
            channelType = 2,
            channelCount = 2,
            sampleRateHz = 5_644_800,
            sampleCountPerChannel = 5_644_800L * 5,
            dataPayloadSize = 4096L * 2,
        )
        val meta = DsfContainerParser.parse(ByteArrayInputStream(dsf))

        assertEquals(DsdRate.DSD128, meta.dsdRate)
        assertEquals(5_644_800L, meta.sampleRateHz)
        assertEquals(5_000L, meta.durationMs)
    }

    @Test
    fun `parse -- 6 channel DSD64`() {
        val dsf = buildSyntheticDsf(
            channelType = 7,
            channelCount = 6,
            sampleRateHz = 2_822_400,
            sampleCountPerChannel = 2_822_400L,
            dataPayloadSize = 4096L * 6,
        )
        val meta = DsfContainerParser.parse(ByteArrayInputStream(dsf))

        assertEquals(6, meta.channelCount)
        assertEquals(7, meta.channelType)
        assertEquals(DsdRate.DSD64, meta.dsdRate)
    }

    @Test
    fun `DsdRate -- DSD1024 and DSD2048 resolve correctly`() {
        assertEquals(DsdRate.DSD1024, DsdRate.fromBitRateHz(45_158_400L))
        assertEquals(DsdRate.DSD2048, DsdRate.fromBitRateHz(90_316_800L))
    }

    @Test
    fun `parse -- zero sampleCountPerChannel falls back to dataSize-derived duration`() {
        // Some encoders (notably high-rate DSD1024 tools) write sampleCountPerChannel=0.
        // Duration must be derived from dataSize instead.
        // Use DSD64 rate with a 1-second stereo payload (352,800 bytes/ch × 2 = 705,600 bytes)
        // so the expected durationMs is exactly 1000 without allocating hundreds of MB.
        val sampleRateHz = 2_822_400
        val channelCount = 2
        val bytesPerChannel = sampleRateHz / 8 // 1 second of DSD64 per channel
        val dataPayloadSize = bytesPerChannel.toLong() * channelCount
        val dsf = buildSyntheticDsf(
            channelCount = channelCount,
            sampleRateHz = sampleRateHz,
            sampleCountPerChannel = 0L,
            dataPayloadSize = dataPayloadSize,
        )
        val meta = DsfContainerParser.parse(ByteArrayInputStream(dsf))

        // sampleCountPerChannel must be derived from dataSize, not left as 0
        assertEquals(dataPayloadSize * 8L / channelCount, meta.sampleCountPerChannel)
        assertEquals(1_000L, meta.durationMs)
    }

    @Test(expected = DsfParseException::class)
    fun `parse -- rejects non-DSF file`() {
        val garbage = ByteArray(128) { 0xFF.toByte() }
        DsfContainerParser.parse(ByteArrayInputStream(garbage))
    }

    @Test(expected = DsfParseException::class)
    fun `parse -- rejects truncated file`() {
        DsfContainerParser.parse(ByteArrayInputStream(ByteArray(10)))
    }

    @Test(expected = DsfParseException::class)
    fun `parse -- rejects wrong format version`() {
        val dsf = buildSyntheticDsf(formatVersion = 2)
        DsfContainerParser.parse(ByteArrayInputStream(dsf))
    }

    // ---- Real file tests (skipped if files not present) ----

    @Test
    fun `parse -- real DSD64 stereo file`() {
        val file = File("../08 - David Elias - Crossing - Morning Light Western Town (DSD64 2.0).dsf")
        if (!file.exists()) return // Skip if test files not present

        val meta = file.inputStream().use { DsfContainerParser.parse(it) }

        assertEquals(DsdRate.DSD64, meta.dsdRate)
        assertEquals(2_822_400L, meta.sampleRateHz)
        assertEquals(2, meta.channelCount)
        assertEquals(2, meta.channelType)
        assertEquals(1, meta.bitsPerSample)
        assertEquals(4096, meta.blockSizePerChannel)
        assert(meta.durationMs > 0) { "Duration should be positive" }
        assert(meta.dataSize > 0) { "Data size should be positive" }
    }

    @Test
    fun `parse -- real DSD64 multichannel file`() {
        val file = File("../09 - David Elias - Crossing - Morning Light Western Town (DSD64 MCH).dsf")
        if (!file.exists()) return

        val meta = file.inputStream().use { DsfContainerParser.parse(it) }

        assertEquals(DsdRate.DSD64, meta.dsdRate)
        assertEquals(2_822_400L, meta.sampleRateHz)
        assert(meta.channelCount > 2) { "Multichannel file should have >2 channels" }
        assert(meta.durationMs > 0) { "Duration should be positive" }
    }

    // ---- Synthetic DSF builder ----

    internal fun buildSyntheticDsf(
        channelType: Int = 2,
        channelCount: Int = 2,
        sampleRateHz: Int = 2_822_400,
        sampleCountPerChannel: Long = 2_822_400L,
        dataPayloadSize: Long = 4096L * 2,
        formatVersion: Int = 1,
        bitsPerSample: Int = 1,
        metadataOffset: Long = 0L,
        totalFileSizeOverride: Long? = null,
        dataChunkSizeOverride: Long? = null,
    ): ByteArray {
        val dsdChunkSize = 28L
        val fmtChunkSize = 52L
        val dataChunkSize = dataChunkSizeOverride ?: (dataPayloadSize + 12L)
        val totalFileSize = totalFileSizeOverride ?: (dsdChunkSize + fmtChunkSize + dataChunkSize)

        val buf = ByteBuffer.allocate(92 + dataPayloadSize.toInt())
            .order(ByteOrder.LITTLE_ENDIAN)

        // DSD chunk
        buf.put("DSD ".toByteArray(Charsets.US_ASCII))
        buf.putLong(dsdChunkSize)
        buf.putLong(totalFileSize)
        buf.putLong(metadataOffset)

        // fmt chunk
        buf.put("fmt ".toByteArray(Charsets.US_ASCII))
        buf.putLong(fmtChunkSize)
        buf.putInt(formatVersion)
        buf.putInt(0) // format ID = DSD raw
        buf.putInt(channelType)
        buf.putInt(channelCount)
        buf.putInt(sampleRateHz)
        buf.putInt(bitsPerSample) // Sony DSF v1.01 byte-ordering field
        buf.putLong(sampleCountPerChannel)
        buf.putInt(4096) // block size per channel
        buf.putInt(0) // reserved

        // data chunk header
        buf.put("data".toByteArray(Charsets.US_ASCII))
        buf.putLong(dataChunkSize)

        // data payload (silence = 0x69 pattern, doesn't matter for header parsing)
        repeat(dataPayloadSize.toInt()) { buf.put(0x69.toByte()) }

        return buf.array()
    }

    // ---- Triune Witness G1: bps={1,8} byte-ordering field ----

    @Test
    fun `parse -- bps=1 emits bitOrder LSB_FIRST`() {
        val dsf = buildSyntheticDsf(bitsPerSample = 1)
        val meta = DsfContainerParser.parse(ByteArrayInputStream(dsf))
        assertEquals(1, meta.bitsPerSample)
        assertEquals(DsdBitOrder.LSB_FIRST, meta.bitOrder)
    }

    @Test
    fun `parse -- bps=8 MSB-first DSF accepted with bitOrder MSB_FIRST`() {
        // The tester's pathology: SACD-ISO-extracted DSF with bps=8 (MSB-first byte packing).
        // Pre-rite: rejected by parser. Post-G1: accepted; bitOrder propagated.
        val dsf = buildSyntheticDsf(bitsPerSample = 8)
        val meta = DsfContainerParser.parse(ByteArrayInputStream(dsf))
        assertEquals(8, meta.bitsPerSample)
        assertEquals(DsdBitOrder.MSB_FIRST, meta.bitOrder)
        // Audio props remain spec-faithful regardless of bit-order.
        assertEquals(DsdRate.DSD64, meta.dsdRate)
        assertEquals(2_822_400L, meta.sampleRateHz)
    }

    @Test
    fun `parse -- bps not in 1 or 8 throws`() {
        for (bad in intArrayOf(0, 2, 3, 4, 7, 9, 16, 24, 32)) {
            try {
                DsfContainerParser.parse(ByteArrayInputStream(buildSyntheticDsf(bitsPerSample = bad)))
                throw AssertionError("Expected DsfParseException for bps=$bad")
            } catch (e: DsfParseException) {
                // expected
            }
        }
    }
}
