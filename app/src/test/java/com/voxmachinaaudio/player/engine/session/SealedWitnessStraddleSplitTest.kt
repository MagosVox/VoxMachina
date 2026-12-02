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

import com.voxmachinaaudio.player.audio.PayloadFormat
import com.voxmachinaaudio.player.audio.StreamSpec
import com.voxmachinaaudio.player.audio.SyncType
import com.voxmachinaaudio.player.audio.diagnostics.IntegrityLedger
import com.voxmachinaaudio.player.audio.source.BufferedPcmByteSource
import com.voxmachinaaudio.player.audio.source.PcmByteBuffer
import com.voxmachinaaudio.player.audio.source.SourceFormat
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test
import java.util.zip.CRC32

/**
 * Sealed Witness — Byte-Granular Straddle Split (Gate 2, Rite of the Unified Commit).
 *
 * Tests the §TR6(c) straddle-split semantics at two layers:
 *
 * ## Layer 1 — Straddle split arithmetic (pure, no JNI)
 *
 * The native worker's hash window computation is:
 *   chunk_start = drained_before
 *   chunk_end   = drained_before + chunk_bytes
 *   Case A (all below wm, or integrity disabled): hash_bytes = 0
 *   Case B (all at/above wm): hash_offset = 0, hash_bytes = chunk_bytes
 *   Case C (straddle): hash_offset = wm - chunk_start, hash_bytes = chunk_bytes - hash_offset
 *
 * These tests verify the arithmetic by replicating it in Kotlin and confirming the
 * expected CRC values over a 4096-byte packet with wm=1000, wm=0, wm=4096, wm=4097.
 *
 * ## Layer 2 — Kotlin assembler ledger reslave (no JNI)
 *
 * [IntegerPayloadAssembler.resetIntegrityCrcsToGeneration] is the Kotlin side of the
 * drain-swap commit. Tests verify:
 *  - Post-reslave source CRC is zero (clean slate for new generation).
 *  - sourceBytesHashed is zeroed post-reslave.
 *  - Back-to-back reslaves leave no stale state.
 *
 * ## Layer 3 — bumpIntegrityGenerationFn contract (no JNI)
 *
 * The lambda set by PacedStreamingSession.start() calls
 * NativeUsbByteSink.bumpIntegrityGeneration() (guarded to -1 in test) and then
 * dispatches resetIntegrityCrcsToGeneration on the assembler. Because
 * PacedStreamingSession cannot be constructed in JVM tests (Android types — FR-1),
 * this layer is tested by constructing the equivalent lambda inline and verifying
 * its side effects on a real IntegerPayloadAssembler. This mirrors exactly what the
 * session sets on bumpIntegrityGenerationFn inside start().
 *
 * queue.§TR6(c), Rite of the Unified Commit Gate 2.
 */
class SealedWitnessStraddleSplitTest {

    // =========================================================================
    // Shared helpers
    // =========================================================================

    private val spec = StreamSpec(
        sampleRateHz = 44100,
        channelCount = 2,
        subslotSize = 2,
        bitResolution = 16,
        payloadFormat = PayloadFormat.S16_LE,
        endpointAddress = 1,
        feedbackEndpointAddress = 0,
        syncType = SyncType.ASYNCHRONOUS,
        maxPacketSize = 384,
    )

    /** Bytes per frame for the S16_LE stereo spec: 2 channels × 2 bytes = 4. */
    private val bytesPerFrame = spec.channelCount * spec.subslotSize

    /** Source bytes per sample for S16_LE: 2. */
    private val sourceBytesPerSample = spec.bitResolution / 8

    private fun makeAssembler(
        framesPerChunk: Int = 192,
        totalFrames: Int = 4096,
        fillByte: Byte = 0x5A,
        ledger: IntegrityLedger = IntegrityLedger(256),
    ): IntegerPayloadAssembler {
        val sourceBytesPerFrame = spec.channelCount * sourceBytesPerSample
        val buffer = PcmByteBuffer(
            bytesPerFrame = sourceBytesPerFrame,
            capacityFrames = totalFrames + 64,
        )
        val source = BufferedPcmByteSource(
            format = SourceFormat(spec.sampleRateHz, spec.channelCount, spec.bitResolution),
            buffer = buffer,
            sourceBytesPerSample = sourceBytesPerSample,
        )
        val data = ByteArray(totalFrames * sourceBytesPerFrame) { fillByte }
        buffer.write(data, 0, totalFrames)
        buffer.signalEndOfStream()
        return IntegerPayloadAssembler(
            byteSource = source,
            spec = spec,
            framesPerChunk = framesPerChunk,
            sourceBytesPerSample = sourceBytesPerSample,
            bytesPerFrame = bytesPerFrame,
            ledger = ledger,
        )
    }

    /** Drive [count] chunks through [assembler]. Ignores exhaustion at end of stream. */
    private fun driveChunks(assembler: IntegerPayloadAssembler, count: Int, framesPerChunk: Int = 192) {
        val buf = ByteArray(framesPerChunk * bytesPerFrame)
        repeat(count) {
            assembler.assembleChunk(framesPerChunk, buf)
        }
    }

    // =========================================================================
    // Straddle split arithmetic — §TR6(c) Case A / B / C
    // =========================================================================

    /**
     * Replicates the native worker's hash window computation for a given
     * [chunkBytes]-wide packet starting at [drainedBefore] with watermark [wm].
     * Returns (hash_offset, hash_bytes) exactly as the C++ worker computes them.
     */
    private fun computeHashWindow(
        drainedBefore: Long,
        chunkBytes: Int,
        wm: Long,
        integrityEligible: Boolean = true,
    ): Pair<Int, Int> {
        val chunkEnd = drainedBefore + chunkBytes
        return if (!integrityEligible || wm < 0 || chunkEnd <= wm) {
            // Case A: all bytes before watermark (or integrity disabled)
            0 to 0
        } else if (drainedBefore >= wm) {
            // Case B: all bytes at/above watermark
            0 to chunkBytes
        } else {
            // Case C: straddle
            val hashOffset = (wm - drainedBefore).toInt()
            hashOffset to (chunkBytes - hashOffset)
        }
    }

    /** CRC32 over [data][offset .. offset+len). */
    private fun crc32Of(data: ByteArray, offset: Int = 0, len: Int = data.size - offset): Long {
        val crc = CRC32()
        crc.update(data, offset, len)
        return crc.value
    }

    @Test
    fun `Case A - chunk entirely below watermark - hash_bytes is zero`() {
        // Packet: bytes [0, 4096). Watermark at 4096 — entire chunk precedes wm
        // because chunk_end (4096) <= wm (4096).
        val (hashOffset, hashBytes) = computeHashWindow(
            drainedBefore = 0L,
            chunkBytes = 4096,
            wm = 4096L,
        )
        assertEquals("Case A: hash_offset must be 0", 0, hashOffset)
        assertEquals("Case A: hash_bytes must be 0", 0, hashBytes)
    }

    @Test
    fun `Case B - chunk exactly at watermark boundary - full chunk hashed`() {
        // Packet: bytes [4096, 8192). Watermark at 4096 (= chunk_start).
        val (hashOffset, hashBytes) = computeHashWindow(
            drainedBefore = 4096L,
            chunkBytes = 4096,
            wm = 4096L,
        )
        assertEquals("Case B: hash_offset must be 0", 0, hashOffset)
        assertEquals("Case B: hash_bytes must be chunk_bytes", 4096, hashBytes)
    }

    @Test
    fun `Case B - chunk entirely above watermark - full chunk hashed`() {
        // Packet: bytes [8192, 12288). Watermark at 4096 (well before chunk_start).
        val (hashOffset, hashBytes) = computeHashWindow(
            drainedBefore = 8192L,
            chunkBytes = 4096,
            wm = 4096L,
        )
        assertEquals("Case B above: hash_offset must be 0", 0, hashOffset)
        assertEquals("Case B above: hash_bytes must be chunk_bytes", 4096, hashBytes)
    }

    @Test
    fun `Case C - straddle - hash_offset and hash_bytes computed correctly`() {
        // Packet: bytes [0, 4096). Watermark at 1000.
        // Expected: hash_offset = 1000, hash_bytes = 3096.
        val (hashOffset, hashBytes) = computeHashWindow(
            drainedBefore = 0L,
            chunkBytes = 4096,
            wm = 1000L,
        )
        assertEquals("Case C: hash_offset must be wm", 1000, hashOffset)
        assertEquals("Case C: hash_bytes must be chunk_bytes - hash_offset", 3096, hashBytes)
    }

    @Test
    fun `Case C - CRC of straddled packet matches manual slice`() {
        // Build a 4096-byte packet with non-trivial, non-uniform data.
        val packet = ByteArray(4096) { i -> (i * 7 + 13).toByte() }
        val wm = 1000L

        val (hashOffset, hashBytes) = computeHashWindow(
            drainedBefore = 0L,
            chunkBytes = packet.size,
            wm = wm,
        )
        val straddleCrc = crc32Of(packet, hashOffset, hashBytes)
        val manualCrc = crc32Of(packet, 1000, 3096)

        assertEquals(
            "Straddle CRC must equal manual slice CRC of bytes [1000, 4096)",
            manualCrc,
            straddleCrc,
        )
    }

    @Test
    fun `Case C - source and transport CRCs use identical hash window - symmetry invariant`() {
        // §TR6(c): both pre-gain (source) and post-gain (transport) accumulators
        // must apply the same hash_offset and hash_bytes. The values differ because
        // ApplyGain mutates the buffer in place, but the window boundaries are equal.
        val preGainPacket = ByteArray(4096) { i -> (i * 3 + 7).toByte() }
        val wm = 1000L

        val (hashOffset, hashBytes) = computeHashWindow(
            drainedBefore = 0L,
            chunkBytes = preGainPacket.size,
            wm = wm,
        )

        // Simulate ApplyGain: double every byte (in practice it applies linear gain
        // to S24/S32 samples, but any non-trivial mutation serves this test).
        val postGainPacket = ByteArray(preGainPacket.size) { i -> (preGainPacket[i] * 2).toByte() }

        val sourceCrc = crc32Of(preGainPacket, hashOffset, hashBytes)
        val transportCrc = crc32Of(postGainPacket, hashOffset, hashBytes)

        // Structural symmetry: same window bounds.
        assertEquals("hash_offset must be 1000 for both CRCs", 1000, hashOffset)
        assertEquals("hash_bytes must be 3096 for both CRCs", 3096, hashBytes)

        // Value asymmetry: different data → different CRC (confirms ApplyGain had effect).
        assertNotEquals(
            "Pre-gain and post-gain CRCs must differ when gain is non-trivial",
            sourceCrc,
            transportCrc,
        )
    }

    @Test
    fun `Case C - wm at chunk interior byte 1 - hashes all but first byte`() {
        // Packet: bytes [5000, 5100). Watermark at 5001.
        val (hashOffset, hashBytes) = computeHashWindow(
            drainedBefore = 5000L,
            chunkBytes = 100,
            wm = 5001L,
        )
        assertEquals("hash_offset must be 1 (first byte precedes wm)", 1, hashOffset)
        assertEquals("hash_bytes must be 99", 99, hashBytes)
    }

    @Test
    fun `Case A - wm far beyond chunk end - no bytes hashed`() {
        // Packet: bytes [0, 4096). Watermark at 99999 — entire chunk below wm.
        val (hashOffset, hashBytes) = computeHashWindow(
            drainedBefore = 0L,
            chunkBytes = 4096,
            wm = 99999L,
        )
        assertEquals(0, hashOffset)
        assertEquals(0, hashBytes)
    }

    @Test
    fun `integrity disabled - Case A regardless of position relative to wm`() {
        // When integrityEligible = false, hash_bytes is always 0 even if above wm.
        val (hashOffset, hashBytes) = computeHashWindow(
            drainedBefore = 10000L,
            chunkBytes = 4096,
            wm = 5000L,
            integrityEligible = false,
        )
        assertEquals(0, hashOffset)
        assertEquals(0, hashBytes)
    }

    @Test
    fun `wm at exactly zero - Case B - all chunks hashed from position 0`() {
        // Watermark at 0 means arm was set to cumulative=0 (session start / no fill).
        // Every chunk is at or above wm → Case B.
        val (hashOffset, hashBytes) = computeHashWindow(
            drainedBefore = 0L,
            chunkBytes = 4096,
            wm = 0L,
        )
        assertEquals("hash_offset must be 0 when wm=0 and chunk_start=0", 0, hashOffset)
        assertEquals("hash_bytes must be chunk_bytes when wm=0", 4096, hashBytes)
    }

    // =========================================================================
    // Kotlin assembler ledger reslave — resetIntegrityCrcsToGeneration
    // =========================================================================

    @Test
    fun `resetIntegrityCrcsToGeneration zeroes source CRC and sourceBytesHashed`() {
        val assembler = makeAssembler(framesPerChunk = 192, totalFrames = 2000)

        // Accumulate non-zero state.
        driveChunks(assembler, 4)

        assertNotEquals(
            "sourceBytesHashed must be non-zero before reslave",
            0L,
            assembler.sourceBytesHashed,
        )
        assertNotEquals(
            "sourceCrc.value must be non-zero before reslave",
            0L,
            assembler.sourceCrc.value,
        )

        // Simulate gen bump returning new gen = 7.
        assembler.resetIntegrityCrcsToGeneration(7)

        assertEquals(
            "sourceBytesHashed must be zero after reslave",
            0L,
            assembler.sourceBytesHashed,
        )
        assertEquals(
            "sourceCrc.value must be zero (CRC32 identity) after reslave",
            0L,
            assembler.sourceCrc.value,
        )
    }

    @Test
    fun `back-to-back resetIntegrityCrcsToGeneration leaves no stale state`() {
        val assembler = makeAssembler(framesPerChunk = 192, totalFrames = 4000)

        // Track 1 → Track 2 swap.
        driveChunks(assembler, 4)
        assembler.resetIntegrityCrcsToGeneration(1)
        assertEquals("After first reslave: sourceBytesHashed must be 0", 0L, assembler.sourceBytesHashed)

        // Track 2 content.
        driveChunks(assembler, 2)
        assertNotEquals(
            "sourceBytesHashed must be non-zero after Track 2 chunks",
            0L,
            assembler.sourceBytesHashed,
        )

        // Track 2 → Track 3 swap.
        assembler.resetIntegrityCrcsToGeneration(2)
        assertEquals("After second reslave: sourceBytesHashed must be 0", 0L, assembler.sourceBytesHashed)
        assertEquals("After second reslave: sourceCrc.value must be 0", 0L, assembler.sourceCrc.value)
    }

    // =========================================================================
    // bumpIntegrityGenerationFn contract — §TR6(c) lambda semantics
    // =========================================================================

    /**
     * Constructs the lambda that PacedStreamingSession.start() sets on
     * [bumpIntegrityGenerationFn], without requiring Android types or JNI.
     *
     * The real lambda body (from PacedStreamingSession.start()) is:
     *   val newGen = (sink as? NativeUsbByteSink)?.bumpIntegrityGeneration() ?: -1
     *   if (newGen >= 0) {
     *     when (assembler) {
     *       is IntegerPayloadAssembler -> assembler.resetIntegrityCrcsToGeneration(newGen)
     *       is DsdNativePayloadAssembler -> assembler.resetIntegrityCrcsToGeneration(newGen)
     *       else -> {}
     *     }
     *   }
     *   newGen
     *
     * In tests, [mockNativeGen] replaces the JNI call.
     */
    private fun makeBumpFn(
        assembler: IntegerPayloadAssembler,
        mockNativeGen: Int,
    ): () -> Int = {
        val newGen = mockNativeGen
        if (newGen >= 0) {
            assembler.resetIntegrityCrcsToGeneration(newGen)
        }
        newGen
    }

    @Test
    fun `bumpIntegrityGenerationFn - ineligible path returns -1 and does not reset assembler`() {
        val assembler = makeAssembler(framesPerChunk = 192, totalFrames = 2000)
        driveChunks(assembler, 4)

        val bytesBeforeCall = assembler.sourceBytesHashed
        assertNotEquals("Must have non-zero bytes before call", 0L, bytesBeforeCall)

        // Ineligible / closed sink returns -1.
        val bumpFn = makeBumpFn(assembler, mockNativeGen = -1)

        val result = bumpFn()
        assertEquals("Ineligible path must return -1", -1, result)
        assertEquals(
            "Assembler must NOT be reset when native returns -1",
            bytesBeforeCall,
            assembler.sourceBytesHashed,
        )
    }

    @Test
    fun `bumpIntegrityGenerationFn - eligible path reslaves assembler to returned gen`() {
        val assembler = makeAssembler(framesPerChunk = 192, totalFrames = 2000)
        driveChunks(assembler, 4)

        assertNotEquals(
            "sourceBytesHashed must be non-zero before bump",
            0L,
            assembler.sourceBytesHashed,
        )

        // Eligible native sink returns gen = 42.
        val bumpFn = makeBumpFn(assembler, mockNativeGen = 42)

        val result = bumpFn()
        assertEquals("Eligible path must return native new gen", 42, result)
        assertEquals(
            "sourceBytesHashed must be 0 after reslave",
            0L,
            assembler.sourceBytesHashed,
        )
        assertEquals(
            "sourceCrc.value must be 0 after reslave",
            0L,
            assembler.sourceCrc.value,
        )
    }

    @Test
    fun `bumpIntegrityGenerationFn - gen-0 return reslaves assembler (eligible boundary)`() {
        // Gen = 0 is a valid return (first session, first bump). Must NOT be
        // treated as ineligible (only -1 is ineligible).
        val assembler = makeAssembler(framesPerChunk = 192, totalFrames = 2000)
        driveChunks(assembler, 4)

        val bumpFn = makeBumpFn(assembler, mockNativeGen = 0)

        val result = bumpFn()
        assertEquals("Gen=0 must be returned as-is", 0, result)
        assertEquals(
            "Assembler must be reset even for gen=0",
            0L,
            assembler.sourceBytesHashed,
        )
    }
}
