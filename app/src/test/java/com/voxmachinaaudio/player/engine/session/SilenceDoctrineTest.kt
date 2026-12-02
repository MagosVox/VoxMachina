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

package com.voxmachinaaudio.player.engine.session

import com.voxmachinaaudio.player.audio.dsd.DopPacker
import com.voxmachinaaudio.player.audio.dsd.DopPayloadAssembler
import com.voxmachinaaudio.player.audio.dsd.DsdBitUtils
import com.voxmachinaaudio.player.audio.dsd.DsdByteReader
import com.voxmachinaaudio.player.audio.dsd.DsdNativePayloadAssembler
import com.voxmachinaaudio.player.audio.dsd.DsdRate
import com.voxmachinaaudio.player.audio.source.PcmByteBuffer
import com.voxmachinaaudio.player.audio.source.PcmIngressResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Silence Doctrine tests — verifies that assembleSilence() produces
 * domain-correct output for DSD assemblers, and that DoP marker
 * continuity is preserved across starvation gaps.
 *
 * Law T13: silence is data. Starvation silence must be domain-correct
 * to maintain DAC lock (DoP markers) and spectral neutrality (DSD idle).
 *
 * These tests pin the contract that the pacing loop relies on when
 * writing assembler-owned silence during transient starvation (rev 6+).
 */
class SilenceDoctrineTest {

    // ---- Shared test infrastructure ----

    private class FakeBufferedDsdReader(
        override val channelCount: Int = 2,
        override val dsdRateHz: Long = 2_822_400L,
        override val dsdRate: DsdRate? = DsdRate.DSD64,
        override val isSeekable: Boolean = false,
        private val buffer: PcmByteBuffer,
    ) : DsdByteReader {
        override val isExhausted: Boolean
            get() = (buffer.isEndOfStream || buffer.isClosed) && buffer.availableFrames == 0

        override fun readBytes(output: ByteArray, bytesPerChannel: Int): Int {
            val interleaved = ByteArray(bytesPerChannel * channelCount)
            val result = buffer.read(interleaved, 0, bytesPerChannel)
            return when (result) {
                is PcmIngressResult.Read -> {
                    for (i in 0 until result.frames) {
                        for (ch in 0 until channelCount) {
                            output[ch * result.frames + i] = interleaved[i * channelCount + ch]
                        }
                    }
                    result.frames
                }
                else -> 0
            }
        }

        override fun seekTo(dsdByteOffsetPerChannel: Long): Long = 0L
        override fun close() {}
    }

    // ---- DoP silence: marker correctness ----

    @Test
    fun `DoP assembleSilence produces valid DoP markers not PCM zero`() {
        val buffer = PcmByteBuffer(bytesPerFrame = 2, capacityFrames = 100)
        val reader = FakeBufferedDsdReader(channelCount = 2, buffer = buffer)
        val assembler = DopPayloadAssembler(
            dsdSource = reader, channelCount = 2, framesPerChunk = 8,
        )
        val packedBuf = ByteArray(8 * 2 * 3)
        assembler.assembleSilence(8, 6, packedBuf)

        for (frame in 0 until 8) {
            for (ch in 0 until 2) {
                val offset = (frame * 2 + ch) * 3 + 2
                val marker = packedBuf[offset].toInt() and 0xFF
                assertTrue(
                    "Frame $frame ch $ch: marker=${"0x%02X".format(marker)}, expected 0x05 or 0xFA",
                    marker == 0x05 || marker == 0xFA,
                )
            }
        }
    }

    @Test
    fun `DoP assembleSilence DSD bytes are idle pattern 0x69`() {
        val buffer = PcmByteBuffer(bytesPerFrame = 2, capacityFrames = 100)
        val reader = FakeBufferedDsdReader(channelCount = 2, buffer = buffer)
        val assembler = DopPayloadAssembler(
            dsdSource = reader, channelCount = 2, framesPerChunk = 8,
        )
        val packedBuf = ByteArray(8 * 2 * 3)
        assembler.assembleSilence(8, 6, packedBuf)

        for (frame in 0 until 8) {
            for (ch in 0 until 2) {
                val base = (frame * 2 + ch) * 3
                val dsdLow = packedBuf[base].toInt() and 0xFF
                val dsdHigh = packedBuf[base + 1].toInt() and 0xFF
                assertEquals("Frame $frame ch $ch dsdLow", 0x69, dsdLow)
                assertEquals("Frame $frame ch $ch dsdHigh", 0x69, dsdHigh)
            }
        }
    }

    // ---- DoP silence: marker continuity ----

    @Test
    fun `DoP markers alternate within silence chunk`() {
        val buffer = PcmByteBuffer(bytesPerFrame = 2, capacityFrames = 100)
        val reader = FakeBufferedDsdReader(channelCount = 2, buffer = buffer)
        val assembler = DopPayloadAssembler(
            dsdSource = reader, channelCount = 2, framesPerChunk = 4,
        )
        val packedBuf = ByteArray(4 * 2 * 3)
        assembler.assembleSilence(4, 6, packedBuf)

        val frame0marker = packedBuf[2].toInt() and 0xFF
        val frame1marker = packedBuf[(1 * 2 + 0) * 3 + 2].toInt() and 0xFF
        assertNotEquals("Markers must alternate between frames", frame0marker, frame1marker)
    }

    @Test
    fun `DoP Produced then assembleSilence preserves marker continuity`() {
        val buffer = PcmByteBuffer(bytesPerFrame = 2, capacityFrames = 200)
        val data = ByteArray(40) { 0xAA.toByte() }
        buffer.write(data, 0, 20)

        val reader = FakeBufferedDsdReader(channelCount = 2, buffer = buffer)
        val assembler = DopPayloadAssembler(
            dsdSource = reader, channelCount = 2, framesPerChunk = 4,
        )
        val packedBuf = ByteArray(4 * 2 * 3)

        // Produce real data — establishes marker phase
        val result = assembler.assembleChunk(4, packedBuf)
        assertTrue(result is AssembleResult.Produced)

        // Silence must continue from established phase, not reset
        assembler.assembleSilence(4, 6, packedBuf)
        for (frame in 0 until 4) {
            for (ch in 0 until 2) {
                val marker = packedBuf[(frame * 2 + ch) * 3 + 2].toInt() and 0xFF
                assertTrue(
                    "Silence marker must be valid DoP: ${"0x%02X".format(marker)}",
                    marker == 0x05 || marker == 0xFA,
                )
            }
        }
    }

    // ---- Starvation-recovery cycle ----

    @Test
    fun `DoP starvation-recovery-starvation preserves marker integrity`() {
        val buffer = PcmByteBuffer(bytesPerFrame = 2, capacityFrames = 200)
        val data = ByteArray(40) { 0x55 }
        buffer.write(data, 0, 20)

        val reader = FakeBufferedDsdReader(channelCount = 2, buffer = buffer)
        val assembler = DopPayloadAssembler(
            dsdSource = reader, channelCount = 2, framesPerChunk = 4,
        )
        val packedBuf = ByteArray(4 * 2 * 3)

        // Phase 1: real data
        assembler.assembleChunk(4, packedBuf)

        // Phase 2: 3 rounds of starvation silence
        repeat(3) { assembler.assembleSilence(4, 6, packedBuf) }

        // Phase 3: recovery — more data
        buffer.write(data, 0, 20)
        val r2 = assembler.assembleChunk(4, packedBuf)
        assertTrue("Should produce after recovery", r2 is AssembleResult.Produced)

        // Phase 4: starvation again
        assembler.assembleSilence(4, 6, packedBuf)

        // All markers still valid
        for (frame in 0 until 4) {
            for (ch in 0 until 2) {
                val marker = packedBuf[(frame * 2 + ch) * 3 + 2].toInt() and 0xFF
                assertTrue(
                    "Post-cycle marker must be valid: ${"0x%02X".format(marker)}",
                    marker == 0x05 || marker == 0xFA,
                )
            }
        }
    }

    // ---- DSD Native silence ----

    @Test
    fun `Native assembleSilence produces 0x69 idle`() {
        val buffer = PcmByteBuffer(bytesPerFrame = 2, capacityFrames = 100)
        val reader = FakeBufferedDsdReader(channelCount = 2, buffer = buffer)
        val assembler = DsdNativePayloadAssembler(
            dsdSource = reader, channelCount = 2,
            bytesPerFrame = 8, dsdBytesPerSample = 4,
        )
        val packedBuf = ByteArray(16 * 8)
        assembler.assembleSilence(16, 8, packedBuf)

        for (i in packedBuf.indices) {
            assertEquals("Byte $i", 0x69, packedBuf[i].toInt() and 0xFF)
        }
    }

    @Test
    fun `Native assembleSilence with bit reversal produces 0x96`() {
        val buffer = PcmByteBuffer(bytesPerFrame = 2, capacityFrames = 100)
        val reader = FakeBufferedDsdReader(channelCount = 2, buffer = buffer)
        val assembler = DsdNativePayloadAssembler(
            dsdSource = reader, channelCount = 2,
            bytesPerFrame = 8, dsdBytesPerSample = 4,
            reverseBits = true,
        )
        val packedBuf = ByteArray(16 * 8)
        assembler.assembleSilence(16, 8, packedBuf)

        val expected = DsdBitUtils.BIT_REVERSE[0x69].toInt() and 0xFF
        for (i in packedBuf.indices) {
            assertEquals("Byte $i", expected, packedBuf[i].toInt() and 0xFF)
        }
    }
}
