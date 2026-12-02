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

import com.voxmachinaaudio.player.audio.PackedAudioBuffer
import com.voxmachinaaudio.player.audio.PayloadFormat
import com.voxmachinaaudio.player.audio.StreamSpec
import com.voxmachinaaudio.player.audio.SyncType
import com.voxmachinaaudio.player.audio.dsd.DopPayloadAssembler
import com.voxmachinaaudio.player.audio.dsd.DsdByteReader
import com.voxmachinaaudio.player.audio.dsd.DsdNativePayloadAssembler
import com.voxmachinaaudio.player.audio.dsd.DsdRate
import com.voxmachinaaudio.player.audio.diagnostics.IntegrityLedger
import com.voxmachinaaudio.player.audio.source.BufferedPcmByteSource
import com.voxmachinaaudio.player.audio.source.BufferedPcmFloatSource
import com.voxmachinaaudio.player.audio.source.PcmByteBuffer
import com.voxmachinaaudio.player.audio.source.PcmFloatBuffer
import com.voxmachinaaudio.player.audio.source.SourceFormat
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Assembler frame law contract tests — all four pipeline domains.
 *
 * Charter Law A4: samples == frames × channelCount.
 * NativeUsbByteSink frame law: bytes.size == frameCount × bytesPerFrame.
 *
 * These tests pin the contract that was broken by the Tempered Forge
 * performance pass (201d1a0) and caught by the remediation audit.
 * The short-read path (last chunk of a track) is the critical case:
 * the assembler must return a correctly-sized buffer, not a full-sized
 * buffer with a partial frameCount.
 */
class AssemblerFrameLawTest {

    // =====================================================================
    // Shared infrastructure
    // =====================================================================

    /** Assert the frame law: bytes.size == frameCount × bytesPerFrame. */
    private fun assertFrameLaw(packed: PackedAudioBuffer, bytesPerFrame: Int, context: String) {
        assertEquals(
            "$context: bytes.size (${packed.bytes.size}) must equal " +
                "frameCount (${packed.frameCount}) × bytesPerFrame ($bytesPerFrame)",
            packed.frameCount * bytesPerFrame,
            packed.bytes.size,
        )
    }

    // ---- Float domain fixtures ----

    private val floatSpec24 = StreamSpec(
        sampleRateHz = 44100, channelCount = 2, subslotSize = 3,
        bitResolution = 24, payloadFormat = PayloadFormat.S24_3LE,
        endpointAddress = 1, feedbackEndpointAddress = 0,
        syncType = SyncType.ASYNCHRONOUS, maxPacketSize = 576,
    )

    private val floatSpec16 = StreamSpec(
        sampleRateHz = 48000, channelCount = 2, subslotSize = 2,
        bitResolution = 16, payloadFormat = PayloadFormat.S16_LE,
        endpointAddress = 1, feedbackEndpointAddress = 0,
        syncType = SyncType.ASYNCHRONOUS, maxPacketSize = 384,
    )

    private val floatSpec32 = StreamSpec(
        sampleRateHz = 96000, channelCount = 2, subslotSize = 4,
        bitResolution = 32, payloadFormat = PayloadFormat.S32_LE,
        endpointAddress = 1, feedbackEndpointAddress = 0,
        syncType = SyncType.ASYNCHRONOUS, maxPacketSize = 768,
    )

    // ---- Integer domain fixtures ----

    private val intSpec24 = StreamSpec(
        sampleRateHz = 96000, channelCount = 2, subslotSize = 3,
        bitResolution = 24, payloadFormat = PayloadFormat.S24_3LE,
        endpointAddress = 1, feedbackEndpointAddress = 0,
        syncType = SyncType.ASYNCHRONOUS, maxPacketSize = 576,
    )

    private val intSpec16 = StreamSpec(
        sampleRateHz = 44100, channelCount = 2, subslotSize = 2,
        bitResolution = 16, payloadFormat = PayloadFormat.S16_LE,
        endpointAddress = 1, feedbackEndpointAddress = 0,
        syncType = SyncType.ASYNCHRONOUS, maxPacketSize = 384,
    )

    private fun makeFloatAssembler(
        spec: StreamSpec,
        framesPerChunk: Int,
        totalFrames: Int,
        signalEos: Boolean = true,
    ): FloatPayloadAssembler {
        val buffer = PcmFloatBuffer(channelCount = spec.channelCount, capacityFrames = totalFrames + 64)
        val source = BufferedPcmFloatSource(
            format = SourceFormat(spec.sampleRateHz, spec.channelCount, spec.bitResolution),
            buffer = buffer,
        )
        val floats = FloatArray(totalFrames * spec.channelCount) { 0.25f }
        buffer.write(floats, 0, totalFrames)
        if (signalEos) buffer.signalEndOfStream()
        return FloatPayloadAssembler(
            source = source, spec = spec, framesPerChunk = framesPerChunk,
            bitPerfect = true, eqProcessorProvider = { null },
            ledger = IntegrityLedger(16),
        )
    }

    private fun makeIntegerAssembler(
        spec: StreamSpec,
        framesPerChunk: Int,
        totalFrames: Int,
        sourceBytesPerSample: Int,
        signalEos: Boolean = true,
    ): IntegerPayloadAssembler {
        val bytesPerFrame = spec.channelCount * sourceBytesPerSample
        val buffer = PcmByteBuffer(bytesPerFrame = bytesPerFrame, capacityFrames = totalFrames + 64)
        val source = BufferedPcmByteSource(
            format = SourceFormat(spec.sampleRateHz, spec.channelCount, spec.bitResolution),
            buffer = buffer,
            sourceBytesPerSample = sourceBytesPerSample,
        )
        val bytes = ByteArray(totalFrames * bytesPerFrame) { 0x42 }
        buffer.write(bytes, 0, totalFrames)
        if (signalEos) buffer.signalEndOfStream()
        return IntegerPayloadAssembler(
            byteSource = source, spec = spec, framesPerChunk = framesPerChunk,
            sourceBytesPerSample = sourceBytesPerSample,
            bytesPerFrame = spec.channelCount * spec.subslotSize,
        )
    }

    // ---- DSD fixtures ----

    private class FiniteDsdReader(
        private var remainingBytesPerCh: Int,
        override val channelCount: Int = 2,
        override val dsdRateHz: Long = 2_822_400L,
        override val dsdRate: DsdRate? = DsdRate.DSD64,
        override val isSeekable: Boolean = false,
    ) : DsdByteReader {
        private var _exhausted = false
        override val isExhausted: Boolean get() = _exhausted

        override fun readBytes(output: ByteArray, bytesPerChannel: Int): Int {
            if (remainingBytesPerCh <= 0) { _exhausted = true; return 0 }
            val toRead = minOf(bytesPerChannel, remainingBytesPerCh)
            // Fill with DSD idle pattern
            for (ch in 0 until channelCount) {
                for (i in 0 until toRead) {
                    output[ch * toRead + i] = 0x69
                }
            }
            remainingBytesPerCh -= toRead
            if (remainingBytesPerCh <= 0) _exhausted = true
            return toRead
        }

        override fun seekTo(dsdByteOffsetPerChannel: Long): Long = 0L
        override fun close() {}
    }

    // =====================================================================
    // FLOAT DOMAIN — Frame law tests
    // =====================================================================

    @Test
    fun `float S24 full chunk satisfies frame law`() {
        val framesPerChunk = 441  // 10ms at 44.1kHz
        val assembler = makeFloatAssembler(floatSpec24, framesPerChunk, framesPerChunk * 3)
        val bytesPerFrame = floatSpec24.channelCount * floatSpec24.subslotSize
        val packedBuf = ByteArray(framesPerChunk * bytesPerFrame)

        val result = assembler.assembleChunk(framesPerChunk, packedBuf)
        assertTrue(result is AssembleResult.Produced)
        val produced = result as AssembleResult.Produced
        assertEquals(framesPerChunk, produced.framesProduced)
        assertFrameLaw(produced.packed, bytesPerFrame, "float S24 full chunk")
    }

    @Test
    fun `float S24 short read satisfies frame law`() {
        val framesPerChunk = 441
        val totalFrames = 111  // less than one chunk
        val assembler = makeFloatAssembler(floatSpec24, framesPerChunk, totalFrames)
        val bytesPerFrame = floatSpec24.channelCount * floatSpec24.subslotSize
        val packedBuf = ByteArray(framesPerChunk * bytesPerFrame)

        val result = assembler.assembleChunk(framesPerChunk, packedBuf)
        assertTrue(result is AssembleResult.Produced)
        val produced = result as AssembleResult.Produced
        assertEquals(totalFrames, produced.framesProduced)
        assertFrameLaw(produced.packed, bytesPerFrame, "float S24 short read")
    }

    @Test
    fun `float S16 short read satisfies frame law`() {
        val framesPerChunk = 480
        val totalFrames = 137
        val assembler = makeFloatAssembler(floatSpec16, framesPerChunk, totalFrames)
        val bytesPerFrame = floatSpec16.channelCount * floatSpec16.subslotSize
        val packedBuf = ByteArray(framesPerChunk * bytesPerFrame)

        val result = assembler.assembleChunk(framesPerChunk, packedBuf)
        assertTrue(result is AssembleResult.Produced)
        assertFrameLaw((result as AssembleResult.Produced).packed, bytesPerFrame, "float S16 short read")
    }

    @Test
    fun `float S32 short read satisfies frame law`() {
        val framesPerChunk = 960
        val totalFrames = 346
        val assembler = makeFloatAssembler(floatSpec32, framesPerChunk, totalFrames)
        val bytesPerFrame = floatSpec32.channelCount * floatSpec32.subslotSize
        val packedBuf = ByteArray(framesPerChunk * bytesPerFrame)

        val result = assembler.assembleChunk(framesPerChunk, packedBuf)
        assertTrue(result is AssembleResult.Produced)
        assertFrameLaw((result as AssembleResult.Produced).packed, bytesPerFrame, "float S32 short read")
    }

    @Test
    fun `float drain boundary - full then short then exhausted`() {
        val framesPerChunk = 100
        val totalFrames = 250  // 2 full chunks + 50-frame short read
        val assembler = makeFloatAssembler(floatSpec24, framesPerChunk, totalFrames)
        val bytesPerFrame = floatSpec24.channelCount * floatSpec24.subslotSize
        val packedBuf = ByteArray(framesPerChunk * bytesPerFrame)

        // Chunk 1: full
        val r1 = assembler.assembleChunk(framesPerChunk, packedBuf) as AssembleResult.Produced
        assertEquals(framesPerChunk, r1.framesProduced)
        assertFrameLaw(r1.packed, bytesPerFrame, "float drain chunk 1")

        // Chunk 2: full
        val r2 = assembler.assembleChunk(framesPerChunk, packedBuf) as AssembleResult.Produced
        assertEquals(framesPerChunk, r2.framesProduced)
        assertFrameLaw(r2.packed, bytesPerFrame, "float drain chunk 2")

        // Chunk 3: short (50 frames remaining)
        val r3 = assembler.assembleChunk(framesPerChunk, packedBuf) as AssembleResult.Produced
        assertEquals(50, r3.framesProduced)
        assertFrameLaw(r3.packed, bytesPerFrame, "float drain chunk 3 (short)")

        // Chunk 4: exhausted
        val r4 = assembler.assembleChunk(framesPerChunk, packedBuf)
        assertTrue("Should be Exhausted after all frames consumed", r4 is AssembleResult.Exhausted)
    }

    @Test
    fun `float single frame satisfies frame law`() {
        val framesPerChunk = 441
        val assembler = makeFloatAssembler(floatSpec24, framesPerChunk, 1)
        val bytesPerFrame = floatSpec24.channelCount * floatSpec24.subslotSize
        val packedBuf = ByteArray(framesPerChunk * bytesPerFrame)

        val result = assembler.assembleChunk(framesPerChunk, packedBuf) as AssembleResult.Produced
        assertEquals(1, result.framesProduced)
        assertFrameLaw(result.packed, bytesPerFrame, "float single frame")
    }

    // =====================================================================
    // INTEGER DOMAIN — Frame law tests
    // =====================================================================

    @Test
    fun `integer S24 full chunk satisfies frame law`() {
        val framesPerChunk = 480
        val assembler = makeIntegerAssembler(intSpec24, framesPerChunk, framesPerChunk * 3, sourceBytesPerSample = 3)
        val bytesPerFrame = intSpec24.channelCount * intSpec24.subslotSize
        val packedBuf = ByteArray(framesPerChunk * bytesPerFrame)

        val result = assembler.assembleChunk(framesPerChunk, packedBuf) as AssembleResult.Produced
        assertEquals(framesPerChunk, result.framesProduced)
        assertFrameLaw(result.packed, bytesPerFrame, "integer S24 full chunk")
    }

    @Test
    fun `integer S24 short read satisfies frame law`() {
        val framesPerChunk = 480
        val totalFrames = 111
        val assembler = makeIntegerAssembler(intSpec24, framesPerChunk, totalFrames, sourceBytesPerSample = 3)
        val bytesPerFrame = intSpec24.channelCount * intSpec24.subslotSize
        val packedBuf = ByteArray(framesPerChunk * bytesPerFrame)

        val result = assembler.assembleChunk(framesPerChunk, packedBuf) as AssembleResult.Produced
        assertEquals(totalFrames, result.framesProduced)
        assertFrameLaw(result.packed, bytesPerFrame, "integer S24 short read")
    }

    @Test
    fun `integer S16 short read satisfies frame law`() {
        val framesPerChunk = 441
        val totalFrames = 77
        val assembler = makeIntegerAssembler(intSpec16, framesPerChunk, totalFrames, sourceBytesPerSample = 2)
        val bytesPerFrame = intSpec16.channelCount * intSpec16.subslotSize
        val packedBuf = ByteArray(framesPerChunk * bytesPerFrame)

        val result = assembler.assembleChunk(framesPerChunk, packedBuf) as AssembleResult.Produced
        assertEquals(totalFrames, result.framesProduced)
        assertFrameLaw(result.packed, bytesPerFrame, "integer S16 short read")
    }

    @Test
    fun `integer drain boundary - full then short then exhausted`() {
        val framesPerChunk = 100
        val totalFrames = 250
        val assembler = makeIntegerAssembler(intSpec24, framesPerChunk, totalFrames, sourceBytesPerSample = 3)
        val bytesPerFrame = intSpec24.channelCount * intSpec24.subslotSize
        val packedBuf = ByteArray(framesPerChunk * bytesPerFrame)

        val r1 = assembler.assembleChunk(framesPerChunk, packedBuf) as AssembleResult.Produced
        assertFrameLaw(r1.packed, bytesPerFrame, "integer drain chunk 1")

        val r2 = assembler.assembleChunk(framesPerChunk, packedBuf) as AssembleResult.Produced
        assertFrameLaw(r2.packed, bytesPerFrame, "integer drain chunk 2")

        val r3 = assembler.assembleChunk(framesPerChunk, packedBuf) as AssembleResult.Produced
        assertEquals(50, r3.framesProduced)
        assertFrameLaw(r3.packed, bytesPerFrame, "integer drain chunk 3 (short)")

        assertTrue(assembler.assembleChunk(framesPerChunk, packedBuf) is AssembleResult.Exhausted)
    }

    // =====================================================================
    // DoP DOMAIN — Frame law tests
    // =====================================================================

    @Test
    fun `DoP full chunk satisfies frame law`() {
        val framesPerChunk = 16
        val dopBytesPerFrame = 3 * 2  // 24-bit × 2ch
        val dsdBytesPerChunk = framesPerChunk * 2  // DSD_BYTES_PER_DOP_SAMPLE = 2
        val reader = FiniteDsdReader(remainingBytesPerCh = dsdBytesPerChunk * 3)
        val assembler = DopPayloadAssembler(
            dsdSource = reader, channelCount = 2, framesPerChunk = framesPerChunk,
        )
        val packedBuf = ByteArray(framesPerChunk * dopBytesPerFrame)

        val result = assembler.assembleChunk(framesPerChunk, packedBuf) as AssembleResult.Produced
        assertEquals(framesPerChunk, result.framesProduced)
        assertFrameLaw(result.packed, dopBytesPerFrame, "DoP full chunk")
    }

    @Test
    fun `DoP short read satisfies frame law`() {
        val framesPerChunk = 16
        val dopBytesPerFrame = 3 * 2
        // Provide only 5 DSD bytes per channel → 2 DoP frames (2 DSD bytes per DoP sample, rounded down)
        val reader = FiniteDsdReader(remainingBytesPerCh = 5)
        val assembler = DopPayloadAssembler(
            dsdSource = reader, channelCount = 2, framesPerChunk = framesPerChunk,
        )
        val packedBuf = ByteArray(framesPerChunk * dopBytesPerFrame)

        val result = assembler.assembleChunk(framesPerChunk, packedBuf) as AssembleResult.Produced
        assertTrue("Short DoP should produce < framesPerChunk", result.framesProduced < framesPerChunk)
        assertFrameLaw(result.packed, dopBytesPerFrame, "DoP short read")
    }

    // =====================================================================
    // DSD NATIVE DOMAIN — Frame law tests
    // =====================================================================

    @Test
    fun `DSD Native full chunk satisfies frame law`() {
        val framesPerChunk = 32
        val bytesPerFrame = 2  // 1 byte per sample × 2ch
        val reader = FiniteDsdReader(remainingBytesPerCh = framesPerChunk * 3)
        val assembler = DsdNativePayloadAssembler(
            dsdSource = reader, channelCount = 2, bytesPerFrame = bytesPerFrame,
            dsdBytesPerSample = 1,
        )
        val packedBuf = ByteArray(framesPerChunk * bytesPerFrame)

        val result = assembler.assembleChunk(framesPerChunk, packedBuf) as AssembleResult.Produced
        assertEquals(framesPerChunk, result.framesProduced)
        assertFrameLaw(result.packed, bytesPerFrame, "DSD Native full chunk")
    }

    @Test
    fun `DSD Native short read satisfies frame law`() {
        val framesPerChunk = 32
        val bytesPerFrame = 2
        val reader = FiniteDsdReader(remainingBytesPerCh = 7)  // < framesPerChunk
        val assembler = DsdNativePayloadAssembler(
            dsdSource = reader, channelCount = 2, bytesPerFrame = bytesPerFrame,
            dsdBytesPerSample = 1,
        )
        val packedBuf = ByteArray(framesPerChunk * bytesPerFrame)

        val result = assembler.assembleChunk(framesPerChunk, packedBuf) as AssembleResult.Produced
        assertTrue("Short DSD Native should produce < framesPerChunk", result.framesProduced < framesPerChunk)
        assertFrameLaw(result.packed, bytesPerFrame, "DSD Native short read")
    }

    // =====================================================================
    // SILENCE — Frame law tests (all domains)
    // =====================================================================

    @Test
    fun `float assembleSilence satisfies frame law`() {
        val framesPerChunk = 441
        val assembler = makeFloatAssembler(floatSpec24, framesPerChunk, 0, signalEos = false)
        val bytesPerFrame = floatSpec24.channelCount * floatSpec24.subslotSize
        val packedBuf = ByteArray(framesPerChunk * bytesPerFrame)

        val silence = assembler.assembleSilence(framesPerChunk, bytesPerFrame, packedBuf)
        assertFrameLaw(silence, bytesPerFrame, "float silence")
    }

    @Test
    fun `integer assembleSilence satisfies frame law`() {
        val framesPerChunk = 480
        val assembler = makeIntegerAssembler(intSpec24, framesPerChunk, 0, sourceBytesPerSample = 3, signalEos = false)
        val bytesPerFrame = intSpec24.channelCount * intSpec24.subslotSize
        val packedBuf = ByteArray(framesPerChunk * bytesPerFrame)

        val silence = assembler.assembleSilence(framesPerChunk, bytesPerFrame, packedBuf)
        assertFrameLaw(silence, bytesPerFrame, "integer silence")
    }

    @Test
    fun `integer silence is all zeros`() {
        val framesPerChunk = 64
        val assembler = makeIntegerAssembler(intSpec24, framesPerChunk, 0, sourceBytesPerSample = 3, signalEos = false)
        val bytesPerFrame = intSpec24.channelCount * intSpec24.subslotSize
        val packedBuf = ByteArray(framesPerChunk * bytesPerFrame)

        val silence = assembler.assembleSilence(framesPerChunk, bytesPerFrame, packedBuf)
        assertTrue("Integer silence must be all zeros",
            silence.bytes.all { it == 0.toByte() })
    }

    @Test
    fun `DoP assembleSilence satisfies frame law`() {
        val framesPerChunk = 16
        val dopBytesPerFrame = 3 * 2
        val reader = FiniteDsdReader(remainingBytesPerCh = 0)
        val assembler = DopPayloadAssembler(
            dsdSource = reader, channelCount = 2, framesPerChunk = framesPerChunk,
        )
        val packedBuf = ByteArray(framesPerChunk * dopBytesPerFrame)

        val silence = assembler.assembleSilence(framesPerChunk, dopBytesPerFrame, packedBuf)
        assertFrameLaw(silence, dopBytesPerFrame, "DoP silence")
    }

    @Test
    fun `DSD Native assembleSilence satisfies frame law`() {
        val framesPerChunk = 32
        val bytesPerFrame = 2
        val reader = FiniteDsdReader(remainingBytesPerCh = 0)
        val assembler = DsdNativePayloadAssembler(
            dsdSource = reader, channelCount = 2, bytesPerFrame = bytesPerFrame,
            dsdBytesPerSample = 1,
        )
        val packedBuf = ByteArray(framesPerChunk * bytesPerFrame)

        val silence = assembler.assembleSilence(framesPerChunk, bytesPerFrame, packedBuf)
        assertFrameLaw(silence, bytesPerFrame, "DSD Native silence")
    }

    @Test
    fun `DSD Native silence is idle pattern`() {
        val framesPerChunk = 32
        val bytesPerFrame = 2
        val reader = FiniteDsdReader(remainingBytesPerCh = 0)
        val assembler = DsdNativePayloadAssembler(
            dsdSource = reader, channelCount = 2, bytesPerFrame = bytesPerFrame,
            dsdBytesPerSample = 1, reverseBits = false,
        )
        val packedBuf = ByteArray(framesPerChunk * bytesPerFrame)

        val silence = assembler.assembleSilence(framesPerChunk, bytesPerFrame, packedBuf)
        assertTrue("DSD Native silence must be 0x69 (MSB-first idle)",
            silence.bytes.all { it == 0x69.toByte() })
    }

    // =====================================================================
    // EXHAUSTION BOUNDARY — Starved vs Exhausted
    // =====================================================================

    @Test
    fun `float empty buffer not exhausted returns Starved`() {
        val assembler = makeFloatAssembler(floatSpec24, 64, 0, signalEos = false)
        val packedBuf = ByteArray(64 * 6)
        assertTrue(assembler.assembleChunk(64, packedBuf) is AssembleResult.Starved)
    }

    @Test
    fun `float empty buffer exhausted returns Exhausted`() {
        val assembler = makeFloatAssembler(floatSpec24, 64, 0, signalEos = true)
        val packedBuf = ByteArray(64 * 6)
        assertTrue(assembler.assembleChunk(64, packedBuf) is AssembleResult.Exhausted)
    }

    @Test
    fun `integer empty buffer not exhausted returns Starved`() {
        val assembler = makeIntegerAssembler(intSpec24, 64, 0, sourceBytesPerSample = 3, signalEos = false)
        val packedBuf = ByteArray(64 * 6)
        assertTrue(assembler.assembleChunk(64, packedBuf) is AssembleResult.Starved)
    }

    @Test
    fun `integer empty buffer exhausted returns Exhausted`() {
        val assembler = makeIntegerAssembler(intSpec24, 64, 0, sourceBytesPerSample = 3, signalEos = true)
        val packedBuf = ByteArray(64 * 6)
        assertTrue(assembler.assembleChunk(64, packedBuf) is AssembleResult.Exhausted)
    }

    // The 'reservoir cap constant is 50MB' test was cut with TransportBudget.MAX_RESERVOIR_BYTES (struck,
    // Rite of the True Reservoir); the 50 MB bound is tied across native and the store in ReservoirTrueSourceGrepTest.
}
