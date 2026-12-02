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

import com.voxmachinaaudio.player.engine.session.AssembleResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * DoP seek correctness tests for [DopPayloadAssembler].
 *
 * Covers four gaps not exercised by [DsdAssemblerStarvationTest]:
 *  1. Odd-aligned seek → markerEven=false → first chunk uses MARKER_ODD
 *  2. Even-aligned seek → markerEven=true → first chunk uses MARKER_EVEN
 *  3. Seek after EOS → _isExhausted cleared → assembleChunk produces data
 *  4. Block-boundary snap → markerEven reflects snapped frame, not requested frame
 *
 * The fake source implements the base [DsdByteReader] interface (not
 * [BufferedDsdByteReader]), so [DopPayloadAssembler] always takes the
 * non-interleaved path through [DopPacker.pack].  The fake must therefore
 * supply de-interleaved, per-channel-sequential byte data.
 *
 * Marker byte position in the packed output (S24_3LE, [DopPacker.pack]):
 *   each 24-bit sample = [dsdLow(0), dsdHigh(1), marker(2)]
 *   For stereo, the first frame occupies bytes 0-5:
 *     ch0 = [0,1,2], ch1 = [3,4,5]
 *   → first-frame marker is at output[2] (channel 0 MSB).
 */
class DopPayloadAssemblerSeekTest {

    // -----------------------------------------------------------------------
    // Fake source
    // -----------------------------------------------------------------------

    /**
     * Minimal [DsdByteReader] for seek tests.
     *
     * @param bytes         Pre-loaded de-interleaved DSD bytes
     *                      ([ch0 bytes][ch1 bytes]...). Shared pool — the fake
     *                      maintains a read cursor per call.
     * @param seekResponse  Lambda invoked by [seekTo]; its return value becomes
     *                      the actual aligned byte offset reported back to the
     *                      assembler.
     * @param eosAfterBytes Number of per-channel bytes to deliver before
     *                      signalling EOS. Int.MAX_VALUE = never exhaust.
     */
    private class FakeDsdByteReader(
        override val channelCount: Int = 2,
        override val dsdRateHz: Long = 2_822_400L,
        override val dsdRate: DsdRate? = DsdRate.DSD64,
        override val isSeekable: Boolean = true,
        private val bytes: ByteArray = ByteArray(0),
        private val seekResponse: (Long) -> Long = { it },
        initialEosAfterBytes: Int = Int.MAX_VALUE,
    ) : DsdByteReader {

        private var eosAfterBytes: Int = initialEosAfterBytes
        private var readCursor = 0
        private var totalBytesDeliveredPerChannel = 0
        private var _isExhausted = false

        override val isExhausted: Boolean get() = _isExhausted

        /**
         * Returns de-interleaved bytes to the caller.
         *
         * The [bytes] array is assumed to already be in per-channel-sequential
         * layout: [ch0 segment][ch1 segment]...  We advance [readCursor] by
         * the total bytes consumed (bytesPerChannel × channelCount) and copy
         * the slice into [output].
         */
        override fun readBytes(output: ByteArray, bytesPerChannel: Int): Int {
            if (_isExhausted) return 0
            val totalNeeded = bytesPerChannel * channelCount
            if (readCursor + totalNeeded > bytes.size) {
                _isExhausted = true
                return 0
            }
            // Enforce eosAfterBytes ceiling
            if (totalBytesDeliveredPerChannel + bytesPerChannel > eosAfterBytes) {
                _isExhausted = true
                return 0
            }
            System.arraycopy(bytes, readCursor, output, 0, totalNeeded)
            readCursor += totalNeeded
            totalBytesDeliveredPerChannel += bytesPerChannel
            return bytesPerChannel
        }

        override fun seekTo(dsdByteOffsetPerChannel: Long): Long {
            // Reset read state so the fake produces data again after seek.
            readCursor = 0
            totalBytesDeliveredPerChannel = 0
            _isExhausted = false
            return seekResponse(dsdByteOffsetPerChannel)
        }

        override fun close() {}

        /** Reset for Test 3: clear EOS and lift the per-channel byte ceiling. */
        fun resetEos() {
            _isExhausted = false
            readCursor = 0
            totalBytesDeliveredPerChannel = 0
            eosAfterBytes = Int.MAX_VALUE
        }
    }

    // -----------------------------------------------------------------------
    // Helpers
    // -----------------------------------------------------------------------

    /**
     * Build a packed output buffer sized for [framesPerChunk] DoP frames at
     * [channelCount] channels.  Each frame is [DopPacker.DOP_BYTES_PER_SAMPLE]
     * bytes × channelCount.
     */
    private fun packedBuf(framesPerChunk: Int, channelCount: Int): ByteArray =
        ByteArray(framesPerChunk * DopPacker.DOP_BYTES_PER_SAMPLE * channelCount)

    /**
     * Build a de-interleaved DSD byte array large enough for [framesPerChunk]
     * frames with [channelCount] channels, filled with a known pattern so the
     * exact data values do not matter (we only assert on marker bytes).
     */
    private fun dsdBytes(framesPerChunk: Int, channelCount: Int): ByteArray {
        val bytesPerChannel = framesPerChunk * DopPacker.DSD_BYTES_PER_DOP_SAMPLE
        return ByteArray(bytesPerChannel * channelCount) { i -> (i + 1).toByte() }
    }

    // -----------------------------------------------------------------------
    // Test 1: odd-aligned seek → first chunk uses MARKER_ODD
    // -----------------------------------------------------------------------

    @Test
    fun `seekTo odd-aligned frame -- markerEven becomes false, first chunk uses MARKER_ODD`() {
        val channelCount = 2
        val framesPerChunk = 16

        val source = FakeDsdByteReader(
            channelCount = channelCount,
            bytes = dsdBytes(framesPerChunk, channelCount),
            // Seek response: return byte offset 202, which gives alignedFrame = 202/2 = 101 (odd).
            seekResponse = { 202L },
        )

        val assembler = DopPayloadAssembler(
            dsdSource = source,
            channelCount = channelCount,
            framesPerChunk = framesPerChunk,
        )

        // Verify initial state is even (default).
        // Drive a no-op initial seek to odd frame 101 via byte offset 202.
        val alignedFrame = assembler.seekTo(frame = 101L)
        assertEquals("alignedFrame must equal 101 (202 / DSD_BYTES_PER_DOP_SAMPLE)", 101L, alignedFrame)

        val packed = packedBuf(framesPerChunk, channelCount)
        val result = assembler.assembleChunk(framesPerChunk, packed)

        assertTrue("assembleChunk must produce data after seek", result is AssembleResult.Produced)

        // S24_3LE layout: [dsdLow(0), dsdHigh(1), marker(2)] per channel per frame.
        // First frame, channel 0 marker is at index 2.
        val firstFrameMarker = packed[2]
        assertEquals(
            "First frame after odd-aligned seek must use MARKER_ODD",
            DopPacker.MARKER_ODD, firstFrameMarker,
        )
    }

    // -----------------------------------------------------------------------
    // Test 2: even-aligned seek → first chunk uses MARKER_EVEN
    // -----------------------------------------------------------------------

    @Test
    fun `seekTo even-aligned frame -- markerEven stays true, first chunk uses MARKER_EVEN`() {
        val channelCount = 2
        val framesPerChunk = 16

        val source = FakeDsdByteReader(
            channelCount = channelCount,
            bytes = dsdBytes(framesPerChunk, channelCount),
            // Seek response: return byte offset 200, alignedFrame = 200/2 = 100 (even).
            seekResponse = { 200L },
        )

        val assembler = DopPayloadAssembler(
            dsdSource = source,
            channelCount = channelCount,
            framesPerChunk = framesPerChunk,
        )

        val alignedFrame = assembler.seekTo(frame = 100L)
        assertEquals("alignedFrame must equal 100 (200 / DSD_BYTES_PER_DOP_SAMPLE)", 100L, alignedFrame)

        val packed = packedBuf(framesPerChunk, channelCount)
        val result = assembler.assembleChunk(framesPerChunk, packed)

        assertTrue("assembleChunk must produce data after seek", result is AssembleResult.Produced)

        // First frame, channel 0 marker at index 2.
        val firstFrameMarker = packed[2]
        assertEquals(
            "First frame after even-aligned seek must use MARKER_EVEN",
            DopPacker.MARKER_EVEN, firstFrameMarker,
        )
    }

    // -----------------------------------------------------------------------
    // Test 3: seek after EOS → _isExhausted cleared, assembleChunk produces data
    // -----------------------------------------------------------------------

    @Test
    fun `seekTo after EOS -- isExhausted cleared, assembleChunk produces data`() {
        val channelCount = 2
        val framesPerChunk = 4
        // Provide only enough bytes for 2 frames before EOS.
        val eosAtBytes = 2   // 2 bytes per channel → 1 DoP frame (2/DSD_BYTES_PER_DOP_SAMPLE = 1)

        val source = FakeDsdByteReader(
            channelCount = channelCount,
            bytes = dsdBytes(framesPerChunk, channelCount),
            initialEosAfterBytes = eosAtBytes,
            seekResponse = { 0L },
        )

        val assembler = DopPayloadAssembler(
            dsdSource = source,
            channelCount = channelCount,
            framesPerChunk = framesPerChunk,
        )

        // Drive assembler to exhaustion.
        val packed = packedBuf(framesPerChunk, channelCount)
        var exhausted = false
        repeat(10) {
            if (!exhausted) {
                val r = assembler.assembleChunk(framesPerChunk, packed)
                if (r is AssembleResult.Exhausted) exhausted = true
            }
        }
        assertTrue("assembler must reach isExhausted after EOS source drains", assembler.isExhausted)

        // Reset the fake source: clear EOS, reload data, and seek.
        // seekTo on the fake already resets readCursor and _isExhausted.
        // Reload fresh data (eosAfterBytes resets via resetEos).
        source.resetEos()

        // Now seek the assembler — this must clear _isExhausted.
        assembler.seekTo(frame = 0L)
        assertFalse("isExhausted must be false after seekTo", assembler.isExhausted)

        // assembleChunk must now produce frames.
        val result = assembler.assembleChunk(framesPerChunk, packed)
        assertTrue(
            "assembleChunk must return Produced after seek from EOS, got $result",
            result is AssembleResult.Produced,
        )
        val produced = result as AssembleResult.Produced
        assertTrue("frames produced must be > 0", produced.framesProduced > 0)
    }

    // -----------------------------------------------------------------------
    // Test 4: block-boundary snap — markerEven reflects snapped frame
    // -----------------------------------------------------------------------

    @Test
    fun `block-boundary snap -- markerEven reflects snapped frame, not requested frame`() {
        val channelCount = 2
        val framesPerChunk = 16
        // Block size = 8 DSD bytes per channel.  Snap logic: floor to multiple of 8.
        val blockSize = 8L

        val source = FakeDsdByteReader(
            channelCount = channelCount,
            bytes = dsdBytes(framesPerChunk, channelCount),
            seekResponse = { requestedByteOffset ->
                // Snap down to nearest multiple of blockSize.
                (requestedByteOffset / blockSize) * blockSize
            },
        )

        val assembler = DopPayloadAssembler(
            dsdSource = source,
            channelCount = channelCount,
            framesPerChunk = framesPerChunk,
        )

        // Request frame 5.  Byte offset = 5 * DSD_BYTES_PER_DOP_SAMPLE = 10.
        // Source snaps 10 down to 8 (blockSize=8).
        // Assembler computes alignedFrame = 8 / DSD_BYTES_PER_DOP_SAMPLE = 4. Even → markerEven=true.
        val requestedFrame = 5L
        val expectedByteOffset = requestedFrame * DopPacker.DSD_BYTES_PER_DOP_SAMPLE
        val expectedSnappedBytes = (expectedByteOffset / blockSize) * blockSize   // = 8
        val expectedAlignedFrame = expectedSnappedBytes / DopPacker.DSD_BYTES_PER_DOP_SAMPLE  // = 4

        val alignedFrame = assembler.seekTo(frame = requestedFrame)
        assertEquals(
            "seekTo must return snapped frame (4), not requested frame (5)",
            expectedAlignedFrame, alignedFrame,
        )

        val packed = packedBuf(framesPerChunk, channelCount)
        val result = assembler.assembleChunk(framesPerChunk, packed)

        assertTrue("assembleChunk must produce data after block-boundary seek", result is AssembleResult.Produced)

        // alignedFrame 4 is even → markerEven=true → first chunk uses MARKER_EVEN.
        val firstFrameMarker = packed[2]
        assertEquals(
            "First frame after block-snap to even frame must use MARKER_EVEN",
            DopPacker.MARKER_EVEN, firstFrameMarker,
        )
    }
}
