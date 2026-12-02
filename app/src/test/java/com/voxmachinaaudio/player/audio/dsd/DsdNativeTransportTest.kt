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
import com.voxmachinaaudio.player.audio.PayloadFormat
import com.voxmachinaaudio.player.audio.SyncType
import com.voxmachinaaudio.player.engine.session.AssembleResult
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.InputStream

/**
 * Gate 3 tests: DSD Native transport components.
 *
 * Covers DsdByteSource, DsdNativePayloadAssembler, DsdCapabilityScanner,
 * and PayloadFormat.DSD_RAW.
 */
class DsdNativeTransportTest {

    // ---- PayloadFormat ----

    @Test
    fun `PayloadFormat -- DSD_RAW exists`() {
        val raw = PayloadFormat.DSD_RAW
        assertEquals("DSD_RAW", raw.name)
    }

    @Test
    fun `PayloadFormat -- DOP_24 exists`() {
        val dop = PayloadFormat.DOP_24
        assertEquals("DOP_24", dop.name)
    }

    // ---- DsdByteSource: basic de-interleaving ----

    @Test
    fun `DsdByteSource -- reads de-interleaved stereo DSF data`() {
        val blockData = byteArrayOf(
            0xAA.toByte(), 0xBB.toByte(),
            0xCC.toByte(), 0xDD.toByte(),
        )
        val info = makeDsfInfo(blockSize = 2, dataSize = 4L, channels = 2, sampleCount = 16)
        val source = DsdByteSource(ByteArrayInputStream(blockData), info)

        val output = ByteArray(4)
        val read = source.readBytes(output, 2)

        assertEquals(2, read)
        assertEquals(0xAA.toByte(), output[0])
        assertEquals(0xBB.toByte(), output[1])
        assertEquals(0xCC.toByte(), output[2])
        assertEquals(0xDD.toByte(), output[3])
    }

    @Test
    fun `DsdByteSource -- reads de-interleaved DFF byte-interleaved data`() {
        val dffData = byteArrayOf(
            0xAA.toByte(), 0xCC.toByte(),
            0xBB.toByte(), 0xDD.toByte(),
        )
        val info = makeDffInfo(dataSize = 4L, channels = 2, sampleCount = 16)
        val source = DsdByteSource(ByteArrayInputStream(dffData), info)

        val output = ByteArray(4)
        val read = source.readBytes(output, 2)

        assertEquals(2, read)
        assertEquals(0xAA.toByte(), output[0])
        assertEquals(0xBB.toByte(), output[1])
        assertEquals(0xCC.toByte(), output[2])
        assertEquals(0xDD.toByte(), output[3])
    }

    @Test
    fun `DsdByteSource -- exhaustion on empty stream`() {
        val info = makeDsfInfo(blockSize = 4096, dataSize = 0L, channels = 1, sampleCount = 0)
        val source = DsdByteSource(ByteArrayInputStream(ByteArray(0)), info)

        val output = ByteArray(8)
        val read = source.readBytes(output, 8)
        assertEquals(0, read)
        assertTrue(source.isExhausted)
    }

    // ---- DsdByteSource: multi-refill reads (Finding 3) ----

    @Test
    fun `DsdByteSource -- multi-refill preserves channel separation`() {
        // 3 block groups, blockSize=4: requires multiple refills if bytesPerChannel > 4
        val data = ByteArray(3 * 4 * 2)  // 3 groups x 4 bytes/ch x 2 channels
        // Group 0: ch0=[10,11,12,13] ch1=[20,21,22,23]
        // Group 1: ch0=[30,31,32,33] ch1=[40,41,42,43]
        // Group 2: ch0=[50,51,52,53] ch1=[60,61,62,63]
        for (g in 0 until 3) {
            for (b in 0 until 4) {
                data[g * 8 + b] = ((g * 2 + 1) * 10 + b).toByte()           // ch0
                data[g * 8 + 4 + b] = ((g * 2 + 2) * 10 + b).toByte()      // ch1
            }
        }

        val info = makeDsfInfo(blockSize = 4, dataSize = data.size.toLong(), channels = 2, sampleCount = 96)
        val source = DsdByteSource(ByteArrayInputStream(data), info)

        // Request 10 bytes/ch — spans 3 block groups (3x4=12 available, drain 10)
        val output = ByteArray(20)
        val read = source.readBytes(output, 10)
        assertEquals(10, read)

        val expectedCh0 = byteArrayOf(10, 11, 12, 13, 30, 31, 32, 33, 50, 51)
        val expectedCh1 = byteArrayOf(20, 21, 22, 23, 40, 41, 42, 43, 60, 61)
        assertArrayEquals(expectedCh0, output.sliceArray(0 until 10))
        assertArrayEquals(expectedCh1, output.sliceArray(10 until 20))
    }

    @Test
    fun `DsdByteSource -- channels are distinct across multiple reads`() {
        val blockSize = 8
        val numGroups = 4
        val data = ByteArray(numGroups * blockSize * 2)
        for (g in 0 until numGroups) {
            for (b in 0 until blockSize) {
                data[g * blockSize * 2 + b] = (g * 10 + b).toByte()                      // ch0
                data[g * blockSize * 2 + blockSize + b] = (100 + g * 10 + b).toByte()    // ch1
            }
        }

        val info = makeDsfInfo(blockSize = blockSize, dataSize = data.size.toLong(), channels = 2, sampleCount = numGroups * blockSize * 8L)
        val source = DsdByteSource(ByteArrayInputStream(data), info)

        val chunkSize = 6
        val output = ByteArray(chunkSize * 2)
        val allCh0 = mutableListOf<Byte>()
        val allCh1 = mutableListOf<Byte>()

        while (!source.isExhausted) {
            val read = source.readBytes(output, chunkSize)
            if (read == 0) break
            allCh0.addAll(output.slice(0 until read))
            allCh1.addAll(output.slice(chunkSize until chunkSize + read))
        }

        assertTrue("ch0 must not contain ch1 data", allCh0.all { (it.toInt() and 0xFF) < 100 })
        assertTrue("ch1 must not contain ch0 data", allCh1.all { (it.toInt() and 0xFF) >= 100 })
    }

    // ---- DsdByteSource: short/partial InputStream reads (Finding 3) ----

    @Test
    fun `DsdByteSource -- handles partial InputStream reads`() {
        val blockSize = 4
        val data = byteArrayOf(
            0x11, 0x22, 0x33, 0x44,
            0x55, 0x66, 0x77, 0x88.toByte(),
        )
        val trickyStream = ChunkedInputStream(data, maxChunkSize = 3)
        val info = makeDsfInfo(blockSize = blockSize, dataSize = data.size.toLong(), channels = 2, sampleCount = 32)
        val source = DsdByteSource(trickyStream, info)

        val output = ByteArray(8)
        val read = source.readBytes(output, 4)
        assertEquals(4, read)

        assertEquals(0x11.toByte(), output[0])
        assertEquals(0x22.toByte(), output[1])
        assertEquals(0x33.toByte(), output[2])
        assertEquals(0x44.toByte(), output[3])
        assertEquals(0x55.toByte(), output[4])
        assertEquals(0x66.toByte(), output[5])
        assertEquals(0x77.toByte(), output[6])
        assertEquals(0x88.toByte(), output[7])
    }

    // ---- DsdByteSource: dataSize boundary (Finding 2) ----

    @Test
    fun `DsdByteSource -- stops at dataSize boundary, ignores trailing bytes`() {
        val blockSize = 4
        val data = byteArrayOf(
            0x11, 0x22, 0x33, 0x44,
            0x55, 0x66, 0x77, 0x88.toByte(),
            0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(),  // trailing metadata
        )
        val info = makeDsfInfo(blockSize = blockSize, dataSize = 8L, channels = 2, sampleCount = 32)
        val source = DsdByteSource(ByteArrayInputStream(data), info)

        val output = ByteArray(8)
        val read1 = source.readBytes(output, 4)
        assertEquals(4, read1)

        val read2 = source.readBytes(output, 4)
        assertEquals(0, read2)
        assertTrue(source.isExhausted)

        for (i in 0 until 8) {
            assertTrue("No trailing data should leak: byte $i", output[i] != 0xFF.toByte())
        }
    }

    // ---- DsdByteSource: EOF partial group (Finding 3) ----

    @Test
    fun `DsdByteSource -- handles EOF mid-block-group gracefully`() {
        val blockSize = 4
        val data = byteArrayOf(0x11, 0x22, 0x33, 0x44)  // only ch0 block, ch1 missing
        val info = makeDsfInfo(blockSize = blockSize, dataSize = 4L, channels = 2, sampleCount = 32)
        val source = DsdByteSource(ByteArrayInputStream(data), info)

        val output = ByteArray(8)
        val read = source.readBytes(output, 4)
        // ch0 has 4 bytes, ch1 has 0. Either partial drain or exhaustion. No crash.
        assertTrue(read == 0 || read <= 4)
    }

    // ---- DsdNativePayloadAssembler ----

    @Test
    fun `DsdNativePayloadAssembler -- silence uses 0x69 idle pattern`() {
        val info = makeDsfInfo(blockSize = 4096, dataSize = 0L, channels = 2, sampleCount = 0)
        val dsdSource = DsdByteSource(ByteArrayInputStream(ByteArray(0)), info)
        val assembler = DsdNativePayloadAssembler(dsdSource, 2, 2)

        val buf = ByteArray(20)
        val result = assembler.assembleSilence(10, 2, buf)

        assertEquals(10, result.frameCount)
        for (i in 0 until 20) {
            assertEquals("Byte $i should be DSD idle", 0x69.toByte(), buf[i])
        }
    }

    // ---- DsdCapabilityScanner ----

    @Test
    fun `DsdCapabilityScanner -- detects DSD64 DoP from 176400 Hz S24_3LE profile`() {
        val profile = makeProfile(sampleRates = setOf(44100, 48000, 88200, 96000, 176400), subslotSize = 3)
        val result = DsdCapabilityScanner.scan(listOf(profile))

        assertTrue(result.hasDsdSupport)
        assertTrue(DsdRate.DSD64 in result.dopCapableRates)
        assertEquals(profile, result.dopProfiles[DsdRate.DSD64])
    }

    @Test
    fun `DsdCapabilityScanner -- detects DSD128 DoP from 352800 Hz profile`() {
        val profile = makeProfile(sampleRates = setOf(176400, 352800), subslotSize = 3)
        val result = DsdCapabilityScanner.scan(listOf(profile))

        assertTrue(DsdRate.DSD64 in result.dopCapableRates)
        assertTrue(DsdRate.DSD128 in result.dopCapableRates)
    }

    @Test
    fun `DsdCapabilityScanner -- rejects S16_LE profiles for DoP (need 24-bit)`() {
        val profile = makeProfile(sampleRates = setOf(176400, 352800), subslotSize = 2)
        val result = DsdCapabilityScanner.scan(listOf(profile))

        assertFalse(result.hasDsdSupport)
        assertTrue(result.dopCapableRates.isEmpty())
    }

    @Test
    fun `DsdCapabilityScanner -- no DoP if no carrier rates present`() {
        val profile = makeProfile(sampleRates = setOf(44100, 48000, 96000), subslotSize = 3)
        val result = DsdCapabilityScanner.scan(listOf(profile))

        assertFalse(result.hasDsdSupport)
    }

    @Test
    fun `DsdCapabilityScanner -- native DSD64 detected via FORMAT_TYPE_RAW_DATA (standards path)`() {
        // Rate 88200 maps to DSD64 through DsdCapabilityScanner.nativeDsdRateOf; RAW_DATA format triggers standards path.
        val profile = DescriptorProfile(
            interfaceNumber = 2,
            alternateSetting = 3,
            endpointAddress = 0x07,
            feedbackEndpointAddress = 0x87,
            syncType = SyncType.ASYNCHRONOUS,
            channelCount = 2,
            subslotSize = 4,
            bitResolution = 32,
            maxPacketSize = 1024,
            sampleRates = setOf(88200),
            formatType = DescriptorProfile.FORMAT_TYPE_RAW_DATA,
        )
        val result = DsdCapabilityScanner.scan(listOf(profile))

        assertTrue(DsdRate.DSD64 in result.nativeDsdRates)
    }

    @Test
    fun `DsdCapabilityScanner -- PCM profile with subslotSize 4 does not trigger native DSD`() {
        // 88200 Hz / 32-bit PCM is a common hi-res PCM configuration, not native DSD.
        // Without bmFormats bit 31 (FORMAT_TYPE_RAW_DATA), no native DSD detection fires.
        val profile = makeProfile(sampleRates = setOf(88200), subslotSize = 4)
        val result = DsdCapabilityScanner.scan(listOf(profile))

        assertTrue(result.nativeDsdRates.isEmpty())
    }

    @Test
    fun `DsdCapabilityScanner -- DoP carrier rate on PCM profile yields DoP not native`() {
        // 176400 Hz / 32-bit PCM is a DoP carrier for DSD64. Must be detected as DoP,
        // not native DSD. Native DSD requires FORMAT_TYPE_RAW_DATA.
        val profile = makeProfile(sampleRates = setOf(176400), subslotSize = 4)
        val result = DsdCapabilityScanner.scan(listOf(profile))

        assertTrue(result.nativeDsdRates.isEmpty())
        assertTrue(DsdRate.DSD64 in result.dopCapableRates)
    }

    @Test
    fun `DsdCapabilityScanner -- TC44Grip profiles detect DSD64 through DSD256 DoP`() {
        val profile = makeProfile(
            sampleRates = setOf(44100, 48000, 88200, 96000, 176400, 192000, 352800, 384000, 705600, 768000),
            subslotSize = 3,
        )
        val result = DsdCapabilityScanner.scan(listOf(profile))

        assertTrue(DsdRate.DSD64 in result.dopCapableRates)
        assertTrue(DsdRate.DSD128 in result.dopCapableRates)
        assertTrue(DsdRate.DSD256 in result.dopCapableRates)
    }

    // ---- DSD packet size computation ----

    private fun dsdCeilingPacketBytes(dsdRateHz: Long, channelCount: Int, packetRateHz: Int = 8000): Long {
        val bytesPerSec = dsdRateHz / 8 * channelCount
        return (bytesPerSec + packetRateHz - 1) / packetRateHz
    }

    @Test fun `DSD64 stereo -- ceiling 89 bytes per packet`() = assertEquals(89L, dsdCeilingPacketBytes(2_822_400L, 2))
    @Test fun `DSD128 stereo -- ceiling 177 bytes per packet`() = assertEquals(177L, dsdCeilingPacketBytes(5_644_800L, 2))
    @Test fun `DSD256 stereo -- ceiling 353 bytes per packet`() = assertEquals(353L, dsdCeilingPacketBytes(11_289_600L, 2))
    @Test fun `DSD64 mono -- ceiling 45 bytes per packet`() = assertEquals(45L, dsdCeilingPacketBytes(2_822_400L, 1))
    @Test fun `DSD128 mono -- ceiling 89 bytes per packet`() = assertEquals(89L, dsdCeilingPacketBytes(5_644_800L, 1))
    @Test fun `DSD256 mono -- ceiling 177 bytes per packet`() = assertEquals(177L, dsdCeilingPacketBytes(11_289_600L, 1))

    // ---- Helpers ----

    private fun makeDsfInfo(
        blockSize: Int,
        dataSize: Long,
        channels: Int = 2,
        sampleCount: Long = 1000L,
    ) = DsdStreamInfo(
        sampleRateHz = 2_822_400L,
        channelCount = channels,
        sampleCountPerChannel = sampleCount,
        dsdRate = DsdRate.DSD64,
        durationMs = 1000,
        blockSizePerChannel = blockSize,
        dataOffset = 0,
        dataSize = dataSize,
        interleaveMode = DsdInterleaveMode.BLOCK_PER_CHANNEL,
        bitOrder = DsdBitOrder.LSB_FIRST,
    )

    private fun makeDffInfo(
        dataSize: Long,
        channels: Int = 2,
        sampleCount: Long = 1000L,
    ) = DsdStreamInfo(
        sampleRateHz = 2_822_400L,
        channelCount = channels,
        sampleCountPerChannel = sampleCount,
        dsdRate = DsdRate.DSD64,
        durationMs = 1000,
        blockSizePerChannel = 0,
        dataOffset = 0,
        dataSize = dataSize,
        interleaveMode = DsdInterleaveMode.BYTE_INTERLEAVED,
        bitOrder = DsdBitOrder.MSB_FIRST,
    )

    private fun makeProfile(
        sampleRates: Set<Int>,
        subslotSize: Int,
    ) = DescriptorProfile(
        interfaceNumber = 2,
        alternateSetting = 2,
        endpointAddress = 0x07,
        feedbackEndpointAddress = 0x87,
        syncType = SyncType.ASYNCHRONOUS,
        channelCount = 2,
        subslotSize = subslotSize,
        bitResolution = subslotSize * 8,
        maxPacketSize = 1024,
        sampleRates = sampleRates,
    )

    // ---- DsdByteSource seek tests ----

    @Test
    fun `DsdByteSource seekTo -- snaps to DSF block boundary`() {
        // 2 blocks of 8 bytes each per channel, stereo: [ch0_b0:8][ch1_b0:8][ch0_b1:8][ch1_b1:8] = 32 bytes
        val blockSize = 8
        val data = ByteArray(32) { it.toByte() }
        val info = makeDsfInfo(blockSize = blockSize, dataSize = 32L, channels = 2,
            sampleCount = blockSize.toLong() * 2 * 8)  // 2 blocks × 8 bytes × 8 bits

        val source = DsdByteSource(
            streamFactory = { ByteArrayInputStream(data) },
            stream = ByteArrayInputStream(data),
            streamInfo = info,
        )

        // Seek to byte 5 per channel — should snap down to block boundary (byte 0)
        val actual = source.seekTo(5)
        assertEquals("Should snap to block boundary", 0L, actual)

        // Seek to byte 9 per channel — should snap to byte 8 (block 1)
        val actual2 = source.seekTo(9)
        assertEquals("Should snap to second block", 8L, actual2)
    }

    @Test
    fun `DsdByteSource seekTo -- returns exact offset for DFF (byte-interleaved)`() {
        val data = ByteArray(20) { it.toByte() }
        val info = DsdStreamInfo(
            sampleRateHz = 2822400L,
            channelCount = 2,
            sampleCountPerChannel = 80L,
            dsdRate = DsdRate.DSD64,
            durationMs = 1000L,
            dataOffset = 0L,
            dataSize = 20L,
            blockSizePerChannel = 0,
            interleaveMode = DsdInterleaveMode.BYTE_INTERLEAVED,
            bitOrder = DsdBitOrder.MSB_FIRST,
        )

        val source = DsdByteSource(
            streamFactory = { ByteArrayInputStream(data) },
            stream = ByteArrayInputStream(data),
            streamInfo = info,
        )

        val actual = source.seekTo(7)
        assertEquals("DFF should return exact offset", 7L, actual)
    }

    @Test
    fun `DsdByteSource seekTo -- reads correct data after seek`() {
        // 2 DSF blocks: block0=[0x10..0x17 per ch], block1=[0x20..0x27 per ch]
        val blockSize = 8
        // DSF layout: [ch0_block0:8][ch1_block0:8][ch0_block1:8][ch1_block1:8]
        val data = ByteArray(32)
        // Block 0: ch0 = 0x10-0x17, ch1 = 0x18-0x1F
        for (i in 0 until 8) { data[i] = (0x10 + i).toByte() }
        for (i in 0 until 8) { data[8 + i] = (0x18 + i).toByte() }
        // Block 1: ch0 = 0x20-0x27, ch1 = 0x28-0x2F
        for (i in 0 until 8) { data[16 + i] = (0x20 + i).toByte() }
        for (i in 0 until 8) { data[24 + i] = (0x28 + i).toByte() }

        val info = makeDsfInfo(blockSize = blockSize, dataSize = 32L, channels = 2,
            sampleCount = blockSize.toLong() * 2 * 8)

        val source = DsdByteSource(
            streamFactory = { ByteArrayInputStream(data) },
            stream = ByteArrayInputStream(data),
            streamInfo = info,
        )

        // Seek to block 1 (byte offset 8 per channel)
        val actual = source.seekTo(8)
        assertEquals(8L, actual)

        // Read block 1 data
        val output = ByteArray(16)  // 8 bytes × 2 channels
        val read = source.readBytes(output, 8)
        assertEquals(8, read)
        // ch0 should be 0x20-0x27
        assertEquals(0x20.toByte(), output[0])
        assertEquals(0x27.toByte(), output[7])
        // ch1 should be 0x28-0x2F
        assertEquals(0x28.toByte(), output[8])
        assertEquals(0x2F.toByte(), output[15])
    }

    @Test
    fun `DsdByteSource seekTo -- seek to zero restarts from beginning`() {
        val blockSize = 8
        val data = ByteArray(16)
        for (i in 0 until 8) { data[i] = (0xAA).toByte() }      // ch0
        for (i in 0 until 8) { data[8 + i] = (0xBB).toByte() }  // ch1

        val info = makeDsfInfo(blockSize = blockSize, dataSize = 16L, channels = 2,
            sampleCount = blockSize.toLong() * 8)

        val source = DsdByteSource(
            streamFactory = { ByteArrayInputStream(data) },
            stream = ByteArrayInputStream(data),
            streamInfo = info,
        )

        // Read first block
        val output1 = ByteArray(16)
        source.readBytes(output1, 8)
        assertTrue(source.isExhausted || source.readBytes(ByteArray(16), 8) == 0)

        // Seek back to 0
        val actual = source.seekTo(0)
        assertEquals(0L, actual)
        assertFalse(source.isExhausted)

        // Read again — same data
        val output2 = ByteArray(16)
        val read = source.readBytes(output2, 8)
        assertEquals(8, read)
        assertArrayEquals(output1, output2)
    }

    @Test
    fun `DsdByteSource seekTo -- negative offset clamped to zero`() {
        val blockSize = 8
        val data = ByteArray(16) { it.toByte() }
        val info = makeDsfInfo(blockSize = blockSize, dataSize = 16L, channels = 2,
            sampleCount = blockSize.toLong() * 8)

        val source = DsdByteSource(
            streamFactory = { ByteArrayInputStream(data) },
            stream = ByteArrayInputStream(data),
            streamInfo = info,
        )

        val actual = source.seekTo(-100)
        assertEquals("Negative offset should clamp to 0", 0L, actual)
    }

    @Test
    fun `DsdByteSource seekTo -- short skip returns actual position`() {
        // Simulate a stream that's shorter than expected (truncated file)
        val blockSize = 8
        val shortData = ByteArray(8)  // Only 8 bytes, but dataSize claims 32
        val info = makeDsfInfo(blockSize = blockSize, dataSize = 32L, channels = 2,
            sampleCount = blockSize.toLong() * 2 * 8)

        val source = DsdByteSource(
            streamFactory = { ByteArrayInputStream(shortData) },
            stream = ByteArrayInputStream(shortData),
            streamInfo = info,
        )

        // Seek to block 1 (would need 16 bytes skipped, but stream only has 8)
        val actual = source.seekTo(8)
        // Should return actual position (0, since skip fell short of the data region)
        assertTrue("Actual offset should be <= requested", actual <= 8L)
    }

    @Test
    fun `DopPayloadAssembler seekTo -- returns aligned DoP frame and resets marker`() {
        val blockSize = 8
        // 2 blocks, stereo
        val data = ByteArray(32) { (it % 256).toByte() }
        val info = makeDsfInfo(blockSize = blockSize, dataSize = 32L, channels = 2,
            sampleCount = blockSize.toLong() * 2 * 8)

        val dsdSource = DsdByteSource(
            streamFactory = { ByteArrayInputStream(data) },
            stream = ByteArrayInputStream(data),
            streamInfo = info,
        )
        val assembler = DopPayloadAssembler(
            dsdSource = dsdSource,
            channelCount = 2,
            framesPerChunk = 4,  // Each frame = 2 DSD bytes per channel
            reverseBits = false,
        )

        // Seek to DoP frame 5 → DSD byte 10 per ch → snaps to block boundary (byte 8) → DoP frame 4
        val actual = assembler.seekTo(5)
        assertEquals("Should snap to aligned DoP frame", 4L, actual)
    }

    // ---- Short-read frame law regression tests (The Steady Flame) ----

    /**
     * DsdNativePayloadAssembler must produce correctly-sized PackedAudioBuffer
     * on short reads (end of stream / drain boundary). Regression test for
     * frame law violation: bytes.size must == frameCount × bytesPerFrame.
     */
    @Test
    fun `DsdNativePayloadAssembler -- short read satisfies frame law`() {
        // 2ch stereo, dsdBytesPerSample=1, bytesPerFrame=2
        // DSF block layout: [ch0_block(4 bytes)][ch1_block(4 bytes)] = 8 bytes total
        // That gives 4 DSD bytes per channel = 4 frames.
        // Request 10 frames — assembler must produce <=4 and size buffer correctly.
        val channelCount = 2
        val bytesPerFrame = channelCount  // 1 byte/sample × 2 channels
        val blockSize = 4  // Small blocks for test
        val dsdBytesPerCh = 4

        // DSF layout: [ch0_block][ch1_block]
        val data = byteArrayOf(
            0x11, 0x22, 0x33, 0x44,          // ch0 block
            0x55, 0x66, 0x77, 0x78,          // ch1 block
        )

        val info = makeDsfInfo(blockSize = blockSize, dataSize = data.size.toLong(),
            channels = channelCount, sampleCount = (dsdBytesPerCh * 8).toLong())
        val dsdSource = DsdByteSource(ByteArrayInputStream(data), info)
        val assembler = DsdNativePayloadAssembler(dsdSource, channelCount, bytesPerFrame)

        // Request 10 frames but source only has 4 frames worth of data
        val packedBuf = ByteArray(10 * bytesPerFrame)
        val result = assembler.assembleChunk(10, packedBuf)

        assertTrue("Should produce data", result is AssembleResult.Produced)
        val produced = result as AssembleResult.Produced
        assertTrue("Should produce <= 4 frames, got ${produced.framesProduced}",
            produced.framesProduced <= 4)
        // Frame law: bytes.size == frameCount × bytesPerFrame
        assertEquals("Frame law: bytes.size must match frameCount × bytesPerFrame",
            produced.packed.frameCount * bytesPerFrame, produced.packed.bytes.size)
    }

    /**
     * DopPayloadAssembler must produce correctly-sized PackedAudioBuffer
     * on short reads. Same regression test for DoP path.
     */
    @Test
    fun `DopPayloadAssembler -- short read satisfies frame law`() {
        // 2ch stereo, DoP frame = 3 bytes × 2ch = 6 bytes/frame
        // Each DoP frame consumes 2 DSD bytes per channel.
        // Provide 4 DSD bytes per channel (enough for 2 DoP frames)
        // but request 10 DoP frames.
        val channelCount = 2
        val dopBytesPerFrame = 3 * channelCount  // 24-bit container × 2ch
        val blockSize = 4  // Small blocks for test
        val dsdBytesPerCh = 4  // 2 DoP frames × 2 DSD bytes/frame

        // DSF layout: [ch0_block(4 bytes)][ch1_block(4 bytes)]
        val data = byteArrayOf(
            0x55, 0x66, 0x77, 0x78,  // ch0 block
            0x11, 0x22, 0x33, 0x44,  // ch1 block
        )

        val info = makeDsfInfo(blockSize = blockSize, dataSize = data.size.toLong(),
            channels = channelCount, sampleCount = (dsdBytesPerCh * 8).toLong())
        val dsdSource = DsdByteSource(ByteArrayInputStream(data), info)
        val assembler = DopPayloadAssembler(dsdSource, channelCount, 10, reverseBits = true)

        val packedBuf = ByteArray(10 * dopBytesPerFrame)
        val result = assembler.assembleChunk(10, packedBuf)

        assertTrue("Should produce data", result is AssembleResult.Produced)
        val produced = result as AssembleResult.Produced
        assertTrue("Should produce <= 2 DoP frames, got ${produced.framesProduced}",
            produced.framesProduced <= 2)
        // Frame law: bytes.size == frameCount × bytesPerFrame
        assertEquals("Frame law: bytes.size must match frameCount × dopBytesPerFrame",
            produced.packed.frameCount * dopBytesPerFrame, produced.packed.bytes.size)
    }

    // ---- DsdByteSource: exhaustion timing (Law A3) ----

    @Test
    fun `DsdByteSource -- exhaustion flag not set while data available`() {
        // One complete block group: ch0=4 bytes, ch1=4 bytes. Total=8 bytes.
        val blockSize = 4
        val data = byteArrayOf(0x11, 0x22, 0x33, 0x44, 0x55, 0x66, 0x77, 0x78)
        val info = makeDsfInfo(blockSize = blockSize, dataSize = 8L, channels = 2, sampleCount = 32)
        val source = DsdByteSource(ByteArrayInputStream(data), info)

        val output = ByteArray(8)
        // First read: full data available (4 bytes per ch)
        val r1 = source.readBytes(output, 4)
        assertEquals(4, r1)
        // Law A3: source must not claim exhausted while returning valid data.
        assertFalse("isExhausted must be false after returning data", source.isExhausted)

        // Second read: nothing left, now truly exhausted
        val r2 = source.readBytes(output, 4)
        assertEquals(0, r2)
        assertTrue(source.isExhausted)

        // Third read: still exhausted, still 0
        val r3 = source.readBytes(output, 4)
        assertEquals(0, r3)
        assertTrue(source.isExhausted)
    }

    // ---- PcmByteBuffer: resetForSeek ----

    @Test
    fun `PcmByteBuffer -- resetForSeek clears EOS and data`() {
        val buffer = com.voxmachinaaudio.player.audio.source.PcmByteBuffer(
            bytesPerFrame = 2,
            capacityFrames = 100,
        )
        val data = ByteArray(10) { it.toByte() }
        buffer.write(data, 0, 5) // 5 frames of 2 bytes
        buffer.signalEndOfStream()

        assertTrue(buffer.isEndOfStream)
        assertEquals(5, buffer.availableFrames)

        // resetForSeek should clear both
        buffer.resetForSeek()
        assertFalse(buffer.isEndOfStream)
        assertEquals(0, buffer.availableFrames)

        // Buffer should accept new writes after reset
        val result = buffer.write(data, 0, 3)
        assertTrue(result is com.voxmachinaaudio.player.audio.source.PcmIngressResult.Wrote)
        assertEquals(3, buffer.availableFrames)
    }

    /**
     * InputStream that delivers data in small chunks to simulate partial reads.
     * Exercises the accumulation loop in DsdByteSource.ensureChannelData().
     */
    private class ChunkedInputStream(
        private val data: ByteArray,
        private val maxChunkSize: Int = 3,
    ) : InputStream() {
        private var pos = 0

        override fun read(): Int {
            if (pos >= data.size) return -1
            return data[pos++].toInt() and 0xFF
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (pos >= data.size) return -1
            val toRead = minOf(len, maxChunkSize, data.size - pos)
            System.arraycopy(data, pos, b, off, toRead)
            pos += toRead
            return toRead
        }
    }

    // ---- Sealed Witness: DSD reconciled CRC verification ----

    @Test
    fun `DsdNativePayloadAssembler -- DSF DSD128 reconciledCrc matches transport bytes`() {
        // DSF DSD128: dsdBytesPerSample=2, reverseBits=true, stereo
        // Source layout (readBuffer): per-channel blocks
        // Transport layout (packedBuf): interleaved + bit-reversed
        val channelCount = 2
        val dsdBytesPerSample = 2
        val bytesPerFrame = channelCount * dsdBytesPerSample  // 4
        val blockSize = 4
        val dsdBytesPerCh = 4

        val data = byteArrayOf(
            0x11, 0x22, 0x33, 0x44,          // ch0 block
            0x55, 0x66, 0x77, 0x78.toByte(),  // ch1 block
        )

        val info = makeDsfInfo(
            blockSize = blockSize, dataSize = data.size.toLong(),
            channels = channelCount, sampleCount = (dsdBytesPerCh * 8).toLong(),
        )
        val dsdSource = DsdByteSource(ByteArrayInputStream(data), info)
        val assembler = DsdNativePayloadAssembler(
            dsdSource, channelCount, bytesPerFrame,
            dsdBytesPerSample = dsdBytesPerSample, reverseBits = true,
        )

        assertFalse("Should not be unverifiable", assembler.isUnverifiableDsf)
        assertTrue("Reconciled CRC should be allocated", assembler.reconciledCrc != null)

        val packedBuf = ByteArray(10 * bytesPerFrame)
        val result = assembler.assembleChunk(10, packedBuf)
        assertTrue(result is AssembleResult.Produced)
        val produced = result as AssembleResult.Produced

        // Compute expected transport CRC: hash the actual transport-ready bytes
        val expectedTransportCrc = java.util.zip.CRC32()
        expectedTransportCrc.update(produced.packed.bytes, 0, produced.packed.bytes.size)

        assertEquals(
            "Reconciled CRC must equal CRC of transport-ready bytes",
            expectedTransportCrc.value, assembler.reconciledCrc!!.value,
        )

        // Source CRC should differ (different byte order + no reversal)
        assertTrue(
            "Source CRC should differ from reconciled (different layout)",
            assembler.sourceCrc.value != assembler.reconciledCrc!!.value,
        )
    }

    @Test
    fun `DsdNativePayloadAssembler -- DSF DSD64 reconciledCrc matches transport bytes`() {
        // DSF DSD64: dsdBytesPerSample=1, reverseBits=true, stereo
        // Bit reversal only (no transpose for dsdBytesPerSample==1)
        val channelCount = 2
        val bytesPerFrame = channelCount  // 1 byte/sample × 2ch
        val blockSize = 8
        val dsdBytesPerCh = 8

        val data = byteArrayOf(
            0x11, 0x22, 0x33, 0x44, 0x55, 0x66, 0x77, 0x78.toByte(),  // ch0
            0xAA.toByte(), 0xBB.toByte(), 0xCC.toByte(), 0xDD.toByte(),
            0xEE.toByte(), 0xFF.toByte(), 0x12, 0x34,                  // ch1
        )

        val info = makeDsfInfo(
            blockSize = blockSize, dataSize = data.size.toLong(),
            channels = channelCount, sampleCount = (dsdBytesPerCh * 8).toLong(),
        )
        val dsdSource = DsdByteSource(ByteArrayInputStream(data), info)
        val assembler = DsdNativePayloadAssembler(
            dsdSource, channelCount, bytesPerFrame,
            dsdBytesPerSample = 1, reverseBits = true,
        )

        assertTrue("Reconciled CRC should be allocated", assembler.reconciledCrc != null)

        val packedBuf = ByteArray(20 * bytesPerFrame)
        val result = assembler.assembleChunk(20, packedBuf)
        assertTrue(result is AssembleResult.Produced)
        val produced = result as AssembleResult.Produced

        val expectedTransportCrc = java.util.zip.CRC32()
        expectedTransportCrc.update(produced.packed.bytes, 0, produced.packed.bytes.size)

        assertEquals(
            "Reconciled CRC must equal CRC of transport-ready bytes (bit-reversed)",
            expectedTransportCrc.value, assembler.reconciledCrc!!.value,
        )
    }

    @Test
    fun `DsdNativePayloadAssembler -- DFF DSD64 has no reconciledCrc`() {
        // DFF DSD64: dsdBytesPerSample=1, reverseBits=false
        // No transforms — source layout == transport layout
        val channelCount = 2
        val bytesPerFrame = channelCount
        val data = ByteArray(16) { (it + 1).toByte() }

        val info = makeDffInfo(dataSize = data.size.toLong(), channels = channelCount)
        val dsdSource = DsdByteSource(ByteArrayInputStream(data), info)
        val assembler = DsdNativePayloadAssembler(
            dsdSource, channelCount, bytesPerFrame,
            dsdBytesPerSample = 1, reverseBits = false,
        )

        assertTrue("reconciledCrc should be null for DFF DSD64", assembler.reconciledCrc == null)
        assertFalse("Should not be unverifiable", assembler.isUnverifiableDsf)
    }

    @Test
    fun `DsdNativePayloadAssembler -- DFF DSD128 reconciledCrc matches transport bytes`() {
        // DFF DSD128: dsdBytesPerSample=2, reverseBits=false
        // Transpose needed but no reversal
        val channelCount = 2
        val dsdBytesPerSample = 2
        val bytesPerFrame = channelCount * dsdBytesPerSample  // 4
        val blockSize = 8
        val dsdBytesPerCh = 8

        val data = ByteArray(32) { (it + 1).toByte() }

        val info = makeDffInfo(
            dataSize = data.size.toLong(), channels = channelCount,
            sampleCount = (dsdBytesPerCh * 8).toLong(),
        )
        val dsdSource = DsdByteSource(ByteArrayInputStream(data), info)
        val assembler = DsdNativePayloadAssembler(
            dsdSource, channelCount, bytesPerFrame,
            dsdBytesPerSample = dsdBytesPerSample, reverseBits = false,
        )

        assertTrue("reconciledCrc should be allocated for transpose", assembler.reconciledCrc != null)

        val packedBuf = ByteArray(20 * bytesPerFrame)
        val result = assembler.assembleChunk(20, packedBuf)
        assertTrue(result is AssembleResult.Produced)
        val produced = result as AssembleResult.Produced

        val expectedTransportCrc = java.util.zip.CRC32()
        expectedTransportCrc.update(produced.packed.bytes, 0, produced.packed.bytes.size)

        assertEquals(
            "Reconciled CRC must equal CRC of transport-ready bytes (transposed)",
            expectedTransportCrc.value, assembler.reconciledCrc!!.value,
        )
    }

    // ---- Sealed Witness: six targeted CRC correctness tests ----

    @Test
    fun `DsdNativePayloadAssembler -- DFF DSD64 sourceCrc accumulates and reconciledCrc is null`() {
        // DFF DSD64: reverseBits=false, dsdBytesPerSample=1.
        // reconciledCrc is null — no transforms allocated.
        // buildIntegrity() falls back to entry.crc for checkpoint comparison.
        // In production, BufferedDsdByteReader + interleaved fast path ensures
        // readBuffer IS in wire order, so sourceCrc == native checkpoint CRC.
        // This test verifies: sourceCrc accumulates, reconciledCrc stays null,
        // ledger entry is appended with source CRC, and sourceBytesHashed is correct.
        val channelCount = 2
        val bytesPerFrame = channelCount
        val data = ByteArray(16) { (it + 1).toByte() }

        val info = makeDffInfo(dataSize = data.size.toLong(), channels = channelCount)
        val dsdSource = DsdByteSource(ByteArrayInputStream(data), info)
        val assembler = DsdNativePayloadAssembler(
            dsdSource, channelCount, bytesPerFrame,
            dsdBytesPerSample = 1, reverseBits = false,
        )

        assertNull("reconciledCrc must be null for DFF DSD64", assembler.reconciledCrc)
        assertEquals("sourceCrc starts at 0", 0L, assembler.sourceCrc.value)

        val packedBuf = ByteArray(20 * bytesPerFrame)
        val result = assembler.assembleChunk(20, packedBuf)
        assertTrue("Should produce data", result is AssembleResult.Produced)
        val produced = result as AssembleResult.Produced

        assertTrue("sourceCrc must be non-zero after assembly", assembler.sourceCrc.value != 0L)
        val sourceBytes = produced.framesProduced * channelCount
        assertEquals("sourceBytesHashed must equal source bytes consumed",
            sourceBytes.toLong(), assembler.sourceBytesHashed)

        // Ledger entry: reconciledCrc is null, crc is the source CRC
        val entry = assembler.ledger.lookup(0, assembler.sourceBytesHashed)
        assertNotNull("Ledger entry must exist", entry)
        assertEquals(assembler.sourceCrc.value, entry!!.crc)
        assertNull("Ledger reconciledCrc must be null for DFF DSD64", entry.reconciledCrc)
    }

    @Test
    fun `DsdNativePayloadAssembler -- DSF DSD64 resetIntegrityCrcs lifecycle`() {
        // DSF DSD64: reverseBits=true, dsdBytesPerSample=1, reconciledCrc allocated.
        // Assemble one chunk, record state, call resetIntegrityCrcs(), verify reset,
        // then assemble again to confirm fresh accumulation.
        val channelCount = 2
        val bytesPerFrame = channelCount
        val blockSize = 8
        val data = ByteArray(blockSize * 2 * 2) { (it + 1).toByte() }  // 2 blocks of data

        val info = makeDsfInfo(blockSize = blockSize, dataSize = data.size.toLong(),
            channels = channelCount, sampleCount = (blockSize * 8).toLong() * 2)
        val dsdSource = DsdByteSource(ByteArrayInputStream(data), info)
        val assembler = DsdNativePayloadAssembler(
            dsdSource, channelCount, bytesPerFrame,
            dsdBytesPerSample = 1, reverseBits = true,
        )

        assertTrue("Pre-condition: reconciledCrc must be allocated for DSF",
            assembler.reconciledCrc != null)

        val packedBuf = ByteArray(20 * bytesPerFrame)
        val result = assembler.assembleChunk(blockSize, packedBuf)
        assertTrue("Pre-condition: first chunk must produce data", result is AssembleResult.Produced)

        val sourceCrcBefore = assembler.sourceCrc.value
        val reconciledCrcBefore = assembler.reconciledCrc!!.value
        val bytesBefore = assembler.sourceBytesHashed
        val genBefore = assembler.ledger.generation

        assertTrue("Pre-condition: sourceCrc must be non-zero after chunk", sourceCrcBefore != 0L)
        assertTrue("Pre-condition: reconciledCrc must be non-zero after chunk", reconciledCrcBefore != 0L)
        assertTrue("Pre-condition: sourceBytesHashed must be non-zero after chunk", bytesBefore > 0L)

        assembler.resetIntegrityCrcs()

        assertEquals("sourceCrc.value must be 0 after resetIntegrityCrcs",
            0L, assembler.sourceCrc.value)
        assertEquals("reconciledCrc.value must be 0 after resetIntegrityCrcs",
            0L, assembler.reconciledCrc!!.value)
        assertEquals("sourceBytesHashed must be 0 after resetIntegrityCrcs",
            0L, assembler.sourceBytesHashed)
        assertEquals("ledger.generation must increment by 1",
            genBefore + 1, assembler.ledger.generation)
        assertNull("Lookup at old generation must return null after reset",
            assembler.ledger.lookup(genBefore, bytesBefore))

        // Assemble another chunk and confirm CRCs accumulate afresh
        val result2 = assembler.assembleChunk(blockSize, packedBuf)
        assertTrue("Second chunk must produce data after reset", result2 is AssembleResult.Produced)
        assertTrue("sourceCrc must be non-zero after second chunk",
            assembler.sourceCrc.value != 0L)
        assertTrue("reconciledCrc must be non-zero after second chunk",
            assembler.reconciledCrc!!.value != 0L)
        assertTrue("sourceBytesHashed must be non-zero after second chunk",
            assembler.sourceBytesHashed > 0L)
    }

    @Test
    fun `DsdNativePayloadAssembler -- DSF DSD64 two chunks produce monotonic ledger with distinct reconciledCrc entries`() {
        // Multi-chunk ledger accumulation: assembles two full chunks from a DSF DSD64 source.
        // Verifies: sourceBytesHashed is strictly monotonic, both ledger entries are independently
        // retrievable at their respective byte positions, and reconciledCrc values are non-null
        // and distinct from each other (running CRC changes with each chunk).
        val channelCount = 2
        val bytesPerFrame = channelCount
        val blockSize = 8
        // Supply enough bytes for at least 2 full chunks of blockSize frames
        val data = ByteArray(blockSize * channelCount * 3) { (it + 1).toByte() }

        val info = makeDsfInfo(blockSize = blockSize, dataSize = data.size.toLong(),
            channels = channelCount, sampleCount = (blockSize * 8).toLong() * 3)
        val dsdSource = DsdByteSource(ByteArrayInputStream(data), info)
        val assembler = DsdNativePayloadAssembler(
            dsdSource, channelCount, bytesPerFrame,
            dsdBytesPerSample = 1, reverseBits = true,
        )

        val buf = ByteArray(blockSize * bytesPerFrame)

        val result1 = assembler.assembleChunk(blockSize, buf)
        assertTrue("Chunk 1 must produce data", result1 is AssembleResult.Produced)
        val bytesAfter1 = assembler.sourceBytesHashed
        val reconciledAfter1 = assembler.reconciledCrc!!.value

        val result2 = assembler.assembleChunk(blockSize, buf)
        assertTrue("Chunk 2 must produce data", result2 is AssembleResult.Produced)
        val bytesAfter2 = assembler.sourceBytesHashed

        assertTrue("sourceBytesHashed must be strictly monotonic across chunks",
            bytesAfter2 > bytesAfter1)

        val gen = assembler.ledger.generation
        val entry1 = assembler.ledger.lookup(gen, bytesAfter1)
        val entry2 = assembler.ledger.lookup(gen, bytesAfter2)

        assertNotNull("Ledger entry for chunk 1 must be retrievable at bytesAfter1=$bytesAfter1", entry1)
        assertNotNull("Ledger entry for chunk 2 must be retrievable at bytesAfter2=$bytesAfter2", entry2)

        assertNotNull("entry1.reconciledCrc must be non-null for DSF", entry1!!.reconciledCrc)
        assertNotNull("entry2.reconciledCrc must be non-null for DSF", entry2!!.reconciledCrc)
        assertTrue("reconciledCrc values at chunk 1 and chunk 2 must differ (running CRC)",
            entry1.reconciledCrc != entry2.reconciledCrc)

        // Sanity: the first entry's reconciledCrc matches the value recorded right after chunk 1
        assertEquals("entry1 reconciledCrc must match assembler state captured after chunk 1",
            reconciledAfter1, entry1.reconciledCrc)
    }

    @Test
    fun `DsdNativePayloadAssembler -- silence byte is 0x96 for DSF and 0x69 for DFF`() {
        // DSD silence/idle: 0x69 in MSB-first (DFF), 0x96 in LSB-first (DSF = BIT_REVERSE[0x69]).
        // Verifies the silence byte matches the format's bit order so there is no spectral
        // discontinuity when the assembler transitions from data to silence.
        val channelCount = 2
        val bytesPerFrame = channelCount
        val framesPerChunk = 12
        val totalBytes = framesPerChunk * bytesPerFrame

        // DSF assembler (reverseBits=true)
        val dsfInfo = makeDsfInfo(blockSize = 8, dataSize = 0L, channels = channelCount)
        val dsfSource = DsdByteSource(ByteArrayInputStream(ByteArray(0)), dsfInfo)
        val dsfAssembler = DsdNativePayloadAssembler(
            dsfSource, channelCount, bytesPerFrame,
            dsdBytesPerSample = 1, reverseBits = true,
        )
        val dsfBuf = ByteArray(totalBytes)
        dsfAssembler.assembleSilence(framesPerChunk, bytesPerFrame, dsfBuf)
        for (i in 0 until totalBytes) {
            assertEquals("DSF silence byte $i must be 0x96 (BIT_REVERSE[0x69])",
                0x96.toByte(), dsfBuf[i])
        }

        // DFF assembler (reverseBits=false)
        val dffInfo = makeDffInfo(dataSize = 0L, channels = channelCount)
        val dffSource = DsdByteSource(ByteArrayInputStream(ByteArray(0)), dffInfo)
        val dffAssembler = DsdNativePayloadAssembler(
            dffSource, channelCount, bytesPerFrame,
            dsdBytesPerSample = 1, reverseBits = false,
        )
        val dffBuf = ByteArray(totalBytes)
        dffAssembler.assembleSilence(framesPerChunk, bytesPerFrame, dffBuf)
        for (i in 0 until totalBytes) {
            assertEquals("DFF silence byte $i must be 0x69 (MSB-first DSD idle)",
                0x69.toByte(), dffBuf[i])
        }
    }

    @Test
    fun `DsdNativePayloadAssembler -- seekTo does not reset CRC state`() {
        // Contract: seekTo() is a source-position operation only. The caller must explicitly
        // call resetIntegrityCrcs() after seekTo() if evidence coverage should restart.
        // This test documents the contract by asserting that CRC state is UNCHANGED by seekTo.
        val channelCount = 2
        val bytesPerFrame = channelCount
        val blockSize = 8
        val data = ByteArray(blockSize * channelCount * 2) { (it + 1).toByte() }

        val info = makeDsfInfo(blockSize = blockSize, dataSize = data.size.toLong(),
            channels = channelCount, sampleCount = (blockSize * 8).toLong() * 2)
        // DsdByteSource with seekTo support (requires streamFactory overload)
        val dsdSource = DsdByteSource(
            streamFactory = { java.io.ByteArrayInputStream(data) },
            stream = java.io.ByteArrayInputStream(data),
            streamInfo = info,
        )
        val assembler = DsdNativePayloadAssembler(
            dsdSource, channelCount, bytesPerFrame,
            dsdBytesPerSample = 1, reverseBits = true,
        )

        val buf = ByteArray(blockSize * bytesPerFrame)
        val result = assembler.assembleChunk(blockSize, buf)
        assertTrue("Pre-condition: chunk must produce data", result is AssembleResult.Produced)

        val sourceCrcBefore = assembler.sourceCrc.value
        val reconciledCrcBefore = assembler.reconciledCrc!!.value
        val bytesBefore = assembler.sourceBytesHashed
        val genBefore = assembler.ledger.generation

        assertTrue("Pre-condition: sourceCrc must be non-zero", sourceCrcBefore != 0L)
        assertTrue("Pre-condition: sourceBytesHashed must be non-zero", bytesBefore > 0L)

        // Seek back to the beginning — this must NOT alter CRC state
        assembler.seekTo(0L)

        assertEquals("seekTo must NOT change sourceCrc.value",
            sourceCrcBefore, assembler.sourceCrc.value)
        assertEquals("seekTo must NOT change reconciledCrc.value",
            reconciledCrcBefore, assembler.reconciledCrc!!.value)
        assertEquals("seekTo must NOT change sourceBytesHashed",
            bytesBefore, assembler.sourceBytesHashed)
        assertEquals("seekTo must NOT change ledger.generation",
            genBefore, assembler.ledger.generation)
    }

    // ── Transform witnessed against an INDEPENDENT from-spec reference ──────────
    // The reconciled-CRC tests above assert CRC(produced.packed.bytes) == reconciledCrc
    // — both hashes of the same buffer, so they hold for ANY transform, including a
    // broken one (Rite of the Settled Judgment audit finding). These two pins compare
    // the produced wire bytes against a reference built with its OWN bit-reversal and
    // its OWN index construction, so a wrong stride OR a corrupted LUT turns them red.
    // A single block per channel makes readBuffer == the container bytes, isolating the
    // assembler's transpose+reversal from DsdByteSource's de-interleaving.

    /** 8-bit reversal from the spec, by a loop — deliberately NOT DsdBitUtils.BIT_REVERSE,
     *  so a corrupted production table diverges here instead of agreeing with itself. */
    private fun reverseByteFromSpec(b: Int): Int {
        var v = b and 0xFF
        var r = 0
        repeat(8) { r = (r shl 1) or (v and 1); v = v shr 1 }
        return r and 0xFF
    }

    @Test
    fun `DsdNativePayloadAssembler -- transpose plus reversal match an independent from-spec reference`() {
        // DSF DSD128 stereo: dsdBytesPerSample=2, reverseBits=true.
        val channelCount = 2
        val dsdBytesPerSample = 2
        val bytesPerFrame = channelCount * dsdBytesPerSample
        val perChannelBytes = 4
        val framesProduced = perChannelBytes / dsdBytesPerSample  // 2

        val ch0 = byteArrayOf(0x11, 0x22, 0x33, 0x44)
        val ch1 = byteArrayOf(0x55, 0x66, 0x77, 0x78.toByte())
        val data = ch0 + ch1

        val info = makeDsfInfo(
            blockSize = perChannelBytes, dataSize = data.size.toLong(),
            channels = channelCount, sampleCount = (perChannelBytes * 8).toLong(),
        )
        val assembler = DsdNativePayloadAssembler(
            DsdByteSource(ByteArrayInputStream(data), info),
            channelCount, bytesPerFrame,
            dsdBytesPerSample = dsdBytesPerSample, reverseBits = true,
        )

        val packedBuf = ByteArray(framesProduced * bytesPerFrame)
        val produced = assembler.assembleChunk(framesProduced, packedBuf) as AssembleResult.Produced

        // Reference: interleave-by-frame from NAMED per-channel blocks (structurally
        // unlike production's flat `ch*stride + f*bps + b` expression), then reverse each
        // byte via the from-spec loop. Diverges if production's stride or LUT is wrong.
        val perCh = listOf(ch0, ch1)
        val expected = ArrayList<Byte>(framesProduced * bytesPerFrame)
        for (f in 0 until framesProduced) {
            for (ch in 0 until channelCount) {
                for (b in 0 until dsdBytesPerSample) {
                    val srcByte = perCh[ch][f * dsdBytesPerSample + b].toInt()
                    expected.add(reverseByteFromSpec(srcByte).toByte())
                }
            }
        }

        org.junit.Assert.assertArrayEquals(
            "Transport bytes must match the independent from-spec transpose+reversal reference",
            expected.toByteArray(),
            produced.packed.bytes.copyOf(framesProduced * bytesPerFrame),
        )
    }

    @Test
    fun `DsdNativePayloadAssembler -- output is interleaved not planar (channel-smear guard)`() {
        // Distinguishable per-channel patterns, no reversal so bytes are unambiguous.
        // Interleaved (correct): 00 00 FF FF | 00 00 FF FF.
        // Planar (the channel-smear class; 49e59270f shipped this shape in the
        // heretical sibling, not here): 00 00 00 00 FF FF FF FF — caught here.
        val channelCount = 2
        val dsdBytesPerSample = 2
        val bytesPerFrame = channelCount * dsdBytesPerSample
        val perChannelBytes = 4
        val framesProduced = perChannelBytes / dsdBytesPerSample

        val data = ByteArray(perChannelBytes) { 0x00 } + ByteArray(perChannelBytes) { 0xFF.toByte() }

        val info = makeDsfInfo(
            blockSize = perChannelBytes, dataSize = data.size.toLong(),
            channels = channelCount, sampleCount = (perChannelBytes * 8).toLong(),
        )
        val assembler = DsdNativePayloadAssembler(
            DsdByteSource(ByteArrayInputStream(data), info),
            channelCount, bytesPerFrame,
            dsdBytesPerSample = dsdBytesPerSample, reverseBits = false,
        )

        val packedBuf = ByteArray(framesProduced * bytesPerFrame)
        val produced = assembler.assembleChunk(framesProduced, packedBuf) as AssembleResult.Produced

        val expected = byteArrayOf(
            0x00, 0x00, 0xFF.toByte(), 0xFF.toByte(),
            0x00, 0x00, 0xFF.toByte(), 0xFF.toByte(),
        )
        org.junit.Assert.assertArrayEquals(
            "Wire bytes must interleave both channels per frame (planar output = channel-smear class, cf. 49e59270f)",
            expected, produced.packed.bytes.copyOf(framesProduced * bytesPerFrame),
        )
    }
}
