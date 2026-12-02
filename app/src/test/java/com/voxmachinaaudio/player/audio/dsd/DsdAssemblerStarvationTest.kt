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

import com.voxmachinaaudio.player.audio.source.PcmByteBuffer
import com.voxmachinaaudio.player.engine.session.AssembleResult
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Tests the Law A3 starvation guard for DSD assemblers.
 *
 * After a seek, the ring buffer is flushed. The consumer reads 0 bytes
 * before the producer refills. This MUST return [AssembleResult.Starved],
 * not [AssembleResult.Exhausted]. False Exhausted causes immediate track skip.
 *
 * Covers both [DopPayloadAssembler] and [DsdNativePayloadAssembler].
 */
class DsdAssemblerStarvationTest {

    /** Fake DsdByteReader backed by a PcmByteBuffer — simulates BufferedDsdByteReader. */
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
                is com.voxmachinaaudio.player.audio.source.PcmIngressResult.Read -> {
                    // De-interleave into output: [ch0_bytes][ch1_bytes]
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

    // ---- DopPayloadAssembler: Law A3 ----

    @Test
    fun `DoP -- zero bytes from non-exhausted source returns Starved`() {
        // Empty buffer, no EOS → simulates post-seek state
        val buffer = PcmByteBuffer(bytesPerFrame = 2, capacityFrames = 100)
        val reader = FakeBufferedDsdReader(channelCount = 2, buffer = buffer)

        val assembler = DopPayloadAssembler(
            dsdSource = reader,
            channelCount = 2,
            framesPerChunk = 16,
        )
        val packedBuf = ByteArray(16 * 2 * 3)  // framesPerChunk * channels * 3 bytes
        val result = assembler.assembleChunk(16, packedBuf)
        assertTrue("Empty buffer without EOS should return Starved, got $result",
            result is AssembleResult.Starved)
    }

    @Test
    fun `DoP -- zero bytes from exhausted source returns Exhausted`() {
        val buffer = PcmByteBuffer(bytesPerFrame = 2, capacityFrames = 100)
        buffer.signalEndOfStream()
        val reader = FakeBufferedDsdReader(channelCount = 2, buffer = buffer)

        val assembler = DopPayloadAssembler(
            dsdSource = reader,
            channelCount = 2,
            framesPerChunk = 16,
        )
        val packedBuf = ByteArray(16 * 2 * 3)
        val result = assembler.assembleChunk(16, packedBuf)
        assertTrue("EOS source should return Exhausted, got $result",
            result is AssembleResult.Exhausted)
    }

    // ---- DsdNativePayloadAssembler: Law A3 ----

    @Test
    fun `Native -- zero bytes from non-exhausted source returns Starved`() {
        val buffer = PcmByteBuffer(bytesPerFrame = 2, capacityFrames = 100)
        val reader = FakeBufferedDsdReader(channelCount = 2, buffer = buffer)

        val assembler = DsdNativePayloadAssembler(
            dsdSource = reader,
            channelCount = 2,
            bytesPerFrame = 2,  // 1 byte per channel per frame
            dsdBytesPerSample = 1,
        )
        val packedBuf = ByteArray(16 * 2)
        val result = assembler.assembleChunk(16, packedBuf)
        assertTrue("Empty buffer without EOS should return Starved, got $result",
            result is AssembleResult.Starved)
    }

    @Test
    fun `Native -- zero bytes from exhausted source returns Exhausted`() {
        val buffer = PcmByteBuffer(bytesPerFrame = 2, capacityFrames = 100)
        buffer.signalEndOfStream()
        val reader = FakeBufferedDsdReader(channelCount = 2, buffer = buffer)

        val assembler = DsdNativePayloadAssembler(
            dsdSource = reader,
            channelCount = 2,
            bytesPerFrame = 2,
            dsdBytesPerSample = 1,
        )
        val packedBuf = ByteArray(16 * 2)
        val result = assembler.assembleChunk(16, packedBuf)
        assertTrue("EOS source should return Exhausted, got $result",
            result is AssembleResult.Exhausted)
    }

    // ---- DsdNativePayloadAssembler: clearExhaustion is a no-op ----

    @Test
    fun `Native -- clearExhaustion does not reset dsdSource buffer`() {
        val buffer = PcmByteBuffer(bytesPerFrame = 2, capacityFrames = 100)
        val data = ByteArray(10) { it.toByte() }
        buffer.write(data, 0, 5)
        val reader = FakeBufferedDsdReader(channelCount = 2, buffer = buffer)

        val assembler = DsdNativePayloadAssembler(
            dsdSource = reader,
            channelCount = 2,
            bytesPerFrame = 2,
            dsdBytesPerSample = 1,
        )

        assembler.clearExhaustion()

        assertTrue("buffer must still hold frames after clearExhaustion",
            buffer.availableFrames > 0)
    }

    @Test
    fun `Native -- clearExhaustion does not clear endOfStream`() {
        val buffer = PcmByteBuffer(bytesPerFrame = 2, capacityFrames = 100)
        buffer.signalEndOfStream()
        val reader = FakeBufferedDsdReader(channelCount = 2, buffer = buffer)

        val assembler = DsdNativePayloadAssembler(
            dsdSource = reader,
            channelCount = 2,
            bytesPerFrame = 2,
            dsdBytesPerSample = 1,
        )

        assembler.clearExhaustion()

        assertTrue("isExhausted must remain true after clearExhaustion on EOS source",
            assembler.isExhausted)
    }

    // ---- DopPayloadAssembler: clearExhaustion is a no-op ----

    @Test
    fun `DoP -- clearExhaustion does not reset dsdSource buffer`() {
        val buffer = PcmByteBuffer(bytesPerFrame = 2, capacityFrames = 100)
        val data = ByteArray(10) { it.toByte() }
        buffer.write(data, 0, 5)
        val reader = FakeBufferedDsdReader(channelCount = 2, buffer = buffer)

        val assembler = DopPayloadAssembler(
            dsdSource = reader,
            channelCount = 2,
            framesPerChunk = 16,
        )

        assembler.clearExhaustion()

        assertTrue("buffer must still hold frames after clearExhaustion",
            buffer.availableFrames > 0)
    }

    @Test
    fun `DoP -- clearExhaustion does not touch _isExhausted`() {
        val buffer = PcmByteBuffer(bytesPerFrame = 2, capacityFrames = 100)
        buffer.signalEndOfStream()
        val reader = FakeBufferedDsdReader(channelCount = 2, buffer = buffer)

        val assembler = DopPayloadAssembler(
            dsdSource = reader,
            channelCount = 2,
            framesPerChunk = 16,
        )

        // Drive assembler into exhausted state via assembleChunk
        val packedBuf = ByteArray(16 * 2 * 3)
        assembler.assembleChunk(16, packedBuf)
        assertTrue("assembler must be exhausted after EOS source drains",
            assembler.isExhausted)

        assembler.clearExhaustion()

        assertTrue("isExhausted must remain true after clearExhaustion",
            assembler.isExhausted)
    }
}
