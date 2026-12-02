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

// Rite of the Undecimated Voice — Gate B.
// HereticalNativeDsdSource adapter unit tests.
// No Android dependencies; pure JVM.
package com.voxmachinaaudio.player.heretical.dsd

import com.voxmachinaaudio.player.heretical.source.PcmByteBuffer
import com.voxmachinaaudio.player.heretical.source.PcmIngressResult
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Unit tests for [HereticalNativeDsdSource].
 *
 * ## What is under test
 *
 * 1. **bytesPerChannel bridging**: `read(buf, 0, maxBytes)` calls
 *    `reader.readBytes(output, bytesPerChannel=maxBytes/channelCount)`.
 * 2. **MSB_FIRST passthrough (no bit-reversal)**: bytes arrive bit-unchanged. The fake reader
 *    returns planar data; the adapter transposes to interleaved — expected values reflect
 *    correct planar→interleaved layout.
 * 3. **LSB_FIRST bit-reversal**: every byte is transformed through [DsdBitUtils.BIT_REVERSE]
 *    AFTER the planar→interleaved transpose.
 * 4. **Offset path correctness**: non-zero `offsetInBytes` writes to the correct slice.
 * 5. **isExhausted delegation**: the adapter's `isExhausted` reflects the reader's.
 * 6. **close delegation**: `close()` forwards to the reader.
 * 7. **Zero-length guard**: `read(buf, 0, 0)` returns 0 without invoking the reader.
 * 8. **Zero channelCount guard**: pathological channelCount=0 returns 0 without invoking reader.
 * 9. **Real BufferedDsdByteReader — interleave correctness**: drives a REAL [BufferedDsdByteReader]
 *    through [HereticalNativeDsdSource.read] and asserts the output is BYTE-INTERLEAVED
 *    `[L0, R0, L1, R1, ...]`, not planar `[L0, L1, R0, R1, ...]`.
 * 10. **Real BufferedDsdByteReader — interleave + bit-reversal**: asserts the output is both
 *     correctly interleaved AND bit-reversed when bitOrder is [DsdBitOrder.LSB_FIRST].
 * 11. **Partial read near EOS — correct byte-interleaved transpose of exactly `frames` bytes**:
 *     drives [HereticalNativeDsdSource.read] with a [FakeDsdByteReader] whose `data` is smaller
 *     than `bytesPerChannel * channelCount` (simulating a short emission cycle near end-of-stream).
 *     Asserts the return value equals `frames * channelCount`, the output is the correctly
 *     byte-interleaved transpose of exactly the `frames` bytes delivered, and no stale/garbage
 *     bytes beyond that range are written. (Scrutator [P2] — second-audit finding.)
 *
 * Undecimated Voice Gate B + consolidated fixup pass.
 */
class HereticalNativeDsdSourceTest {

    // ── Fake DsdByteReader ────────────────────────────────────────────────────────────

    /**
     * Minimal fake [DsdByteReader] that writes known bytes into the output buffer
     * and tracks the `bytesPerChannel` argument it received.
     *
     * The fake mimics the real [BufferedDsdByteReader.readBytes] contract: it fills
     * `output[0..bytesPerChannel*channelCount)` with its data bytes (PLANAR layout —
     * `[ch0_N_bytes][ch1_N_bytes]`) and returns the number of FRAMES read (= bytesPerChannel
     * for dsdBytesPerSample==1). The adapter is responsible for transposing planar→interleaved.
     *
     * @param data Planar byte array written into the output buffer on [readBytes].
     *   Layout: `[ch0_N_bytes][ch1_N_bytes]` (first half = ch0, second half = ch1 for stereo).
     * @param channels The channelCount property value.
     */
    private class FakeDsdByteReader(
        private val data: ByteArray,
        override val channelCount: Int = 2,
        private var exhausted: Boolean = false,
    ) : DsdByteReader {
        init {
            require(channelCount <= 0 || data.size % channelCount == 0) {
                "FakeDsdByteReader: data.size (${data.size}) must be a multiple of " +
                    "channelCount ($channelCount) — planar layout requires equal bytes per channel. " +
                    "Truncation in readBytes would silently corrupt test expectations."
            }
        }
        override val dsdRateHz: Long = 2_822_400L
        override val dsdRate: DsdRate = DsdRate.DSD64
        override val isExhausted: Boolean get() = exhausted
        override val isSeekable: Boolean = false

        var lastBytesPerChannel: Int = -1
        var closeCalled: Boolean = false
        var readCalled: Boolean = false

        /**
         * Returns the number of FRAMES read (= bytes per channel), matching the real
         * [BufferedDsdByteReader.readBytes] return-value contract.
         */
        override fun readBytes(output: ByteArray, bytesPerChannel: Int): Int {
            readCalled = true
            lastBytesPerChannel = bytesPerChannel
            val totalBytes = bytesPerChannel * channelCount
            val toFill = minOf(data.size, output.size, totalBytes)
            data.copyInto(output, endIndex = toFill)
            if (toFill == 0) exhausted = true
            // Return frames (= bytesPerChannel), not total bytes — matches the real reader contract.
            return toFill / channelCount
        }

        override fun seekTo(dsdByteOffsetPerChannel: Long): Long = 0L
        override fun close() { closeCalled = true }
    }

    // ── 1. bytesPerChannel bridging ───────────────────────────────────────────────────

    @Test
    fun read_computesBytesPerChannel_stereo() {
        // maxBytes = 28224, channelCount = 2 → bytesPerChannel = 14112
        val reader = FakeDsdByteReader(ByteArray(28_224), channelCount = 2)
        val source = HereticalNativeDsdSource(reader, DsdBitOrder.MSB_FIRST)
        val buf = ByteArray(28_224)
        source.read(buf, 0, 28_224)
        assertEquals("bytesPerChannel must be maxBytes / channelCount = 14112",
            14_112, reader.lastBytesPerChannel)
    }

    @Test
    fun read_computesBytesPerChannel_mono() {
        // maxBytes = 4096, channelCount = 1 → bytesPerChannel = 4096
        val reader = FakeDsdByteReader(ByteArray(4_096), channelCount = 1)
        val source = HereticalNativeDsdSource(reader, DsdBitOrder.MSB_FIRST)
        val buf = ByteArray(4_096)
        source.read(buf, 0, 4_096)
        assertEquals("Mono: bytesPerChannel must equal maxBytes", 4_096, reader.lastBytesPerChannel)
    }

    // ── 2. MSB_FIRST passthrough (no bit-reversal, planar→interleaved transpose) ─────

    @Test
    fun read_msbFirst_bytesPassthroughUnchanged() {
        // Fake reader returns PLANAR data for stereo:
        //   ch0 bytes: [0x01, 0xAB]  (at output[0], output[1])
        //   ch1 bytes: [0xFF, 0x00]  (at output[2], output[3])
        // The adapter transposes to INTERLEAVED: [ch0_b0, ch1_b0, ch0_b1, ch1_b1]
        //   = [0x01, 0xFF, 0xAB, 0x00]
        // MSB_FIRST: no bit-reversal applied.
        val data = byteArrayOf(0x01, 0xAB.toByte(), 0xFF.toByte(), 0x00)
        val expected = byteArrayOf(0x01, 0xFF.toByte(), 0xAB.toByte(), 0x00)
        val reader = FakeDsdByteReader(data, channelCount = 2)
        val source = HereticalNativeDsdSource(reader, DsdBitOrder.MSB_FIRST)
        val buf = ByteArray(4)
        val n = source.read(buf, 0, 4)
        assertEquals("Must return 4 bytes written", 4, n)
        assertArrayEquals("MSB_FIRST: planar input must be transposed to interleaved, no bit-reverse",
            expected, buf)
    }

    // ── 3. LSB_FIRST bit-reversal (applied after planar→interleaved transpose) ───────

    @Test
    fun read_lsbFirst_bytesBitReversed() {
        // Fake reader returns PLANAR data for stereo:
        //   ch0 bytes: [0x01, 0xAA]  (output[0], output[1])
        //   ch1 bytes: [0xFF, 0x00]  (output[2], output[3])
        // Transpose to INTERLEAVED: [0x01, 0xFF, 0xAA, 0x00]
        // Then bit-reverse each byte (LSB_FIRST):
        //   0x01 (00000001) → 0x80 (10000000)
        //   0xFF             → 0xFF (identity)
        //   0xAA (10101010) → 0x55 (01010101)
        //   0x00             → 0x00
        // Expected: [0x80, 0xFF, 0x55, 0x00]
        val data = byteArrayOf(0x01, 0xAA.toByte(), 0xFF.toByte(), 0x00)
        val expected = byteArrayOf(0x80.toByte(), 0xFF.toByte(), 0x55, 0x00)

        val reader = FakeDsdByteReader(data, channelCount = 2)
        val source = HereticalNativeDsdSource(reader, DsdBitOrder.LSB_FIRST)
        val buf = ByteArray(4)
        val n = source.read(buf, 0, 4)

        assertEquals("Must return 4 bytes written", 4, n)
        assertArrayEquals("LSB_FIRST: bytes must be interleaved then bit-reversed via DsdBitUtils.BIT_REVERSE",
            expected, buf)
    }

    @Test
    fun read_lsbFirst_lut_roundtrip_is_identity() {
        // Bit-reversing a byte twice must yield the original.
        val lut = DsdBitUtils.BIT_REVERSE
        for (i in 0..255) {
            val reversed = lut[i].toInt() and 0xFF
            val doubleReversed = lut[reversed].toInt() and 0xFF
            assertEquals("BIT_REVERSE applied twice must equal original for $i", i, doubleReversed)
        }
    }

    // ── 4. Offset path correctness ────────────────────────────────────────────────────

    @Test
    fun read_nonZeroOffset_writesIntoCorrectSlice() {
        // Fake reader returns PLANAR stereo data (bytesPerChannel=2):
        //   ch0 bytes: [0x11, 0x22]  (output[0], output[1])
        //   ch1 bytes: [0x33, 0x44]  (output[2], output[3])
        // Transpose to interleaved: [0x11, 0x33, 0x22, 0x44]
        // With offsetInBytes=2: written at buf[2..5], positions 0,1 untouched.
        val data = byteArrayOf(0x11, 0x22, 0x33, 0x44)
        val reader = FakeDsdByteReader(data, channelCount = 2)
        val source = HereticalNativeDsdSource(reader, DsdBitOrder.MSB_FIRST)
        val buf = ByteArray(6) // larger buffer; offset=2; 4 bytes written at [2..5]
        buf[0] = 0xCC.toByte()
        buf[1] = 0xDD.toByte()
        val n = source.read(buf, 2, 4) // offsetInBytes=2, maxBytes=4
        assertEquals("Must return 4 bytes", 4, n)
        // Positions 0,1 must be untouched
        assertEquals("buf[0] must be 0xCC", 0xCC.toByte(), buf[0])
        assertEquals("buf[1] must be 0xDD", 0xDD.toByte(), buf[1])
        // Positions 2..5 must hold interleaved output
        assertEquals("buf[2] must be 0x11 (ch0_b0)", 0x11.toByte(), buf[2])
        assertEquals("buf[3] must be 0x33 (ch1_b0)", 0x33.toByte(), buf[3])
        assertEquals("buf[4] must be 0x22 (ch0_b1)", 0x22.toByte(), buf[4])
        assertEquals("buf[5] must be 0x44 (ch1_b1)", 0x44.toByte(), buf[5])
    }

    @Test
    fun read_nonZeroOffset_lsbFirst_bitReverseApplied() {
        // Fake returns PLANAR stereo (bytesPerChannel=1):
        //   ch0 byte: [0x01]  →  ch1 byte: [0xAA]
        // Transpose: [0x01, 0xAA] → bit-reverse: [0x80, 0x55]
        // Written at offsetInBytes=2: buf[2]=0x80, buf[3]=0x55.
        val data = byteArrayOf(0x01, 0xAA.toByte()) // planar: ch0=[0x01], ch1=[0xAA]
        val reader = FakeDsdByteReader(data, channelCount = 2)
        val source = HereticalNativeDsdSource(reader, DsdBitOrder.LSB_FIRST)
        val buf = ByteArray(4)
        source.read(buf, 2, 2) // offsetInBytes=2, maxBytes=2
        assertEquals("buf[2] must be bit-reversed 0x80", 0x80.toByte(), buf[2])
        assertEquals("buf[3] must be bit-reversed 0x55", 0x55.toByte(), buf[3])
    }

    // ── 5. isExhausted delegation ─────────────────────────────────────────────────────

    @Test
    fun isExhausted_delegatesToReader_notExhausted() {
        val reader = FakeDsdByteReader(ByteArray(4), channelCount = 2, exhausted = false)
        val source = HereticalNativeDsdSource(reader, DsdBitOrder.MSB_FIRST)
        assertFalse("isExhausted must be false when reader is not exhausted", source.isExhausted)
    }

    @Test
    fun isExhausted_delegatesToReader_exhausted() {
        val reader = FakeDsdByteReader(ByteArray(0), channelCount = 2, exhausted = true)
        val source = HereticalNativeDsdSource(reader, DsdBitOrder.MSB_FIRST)
        assertTrue("isExhausted must be true when reader is exhausted", source.isExhausted)
    }

    // ── 6. close delegation ───────────────────────────────────────────────────────────

    @Test
    fun close_forwardsToReader() {
        val reader = FakeDsdByteReader(ByteArray(0), channelCount = 2)
        val source = HereticalNativeDsdSource(reader, DsdBitOrder.MSB_FIRST)
        source.close()
        assertTrue("close() must forward to the underlying reader", reader.closeCalled)
    }

    // ── 7. Zero-length guard ──────────────────────────────────────────────────────────

    @Test
    fun read_maxBytesZero_returnsZeroWithoutCallingReader() {
        val reader = FakeDsdByteReader(ByteArray(100), channelCount = 2)
        val source = HereticalNativeDsdSource(reader, DsdBitOrder.MSB_FIRST)
        val n = source.read(ByteArray(0), 0, 0)
        assertEquals("maxBytes=0 must return 0", 0, n)
        assertFalse("reader.readBytes must NOT be called for maxBytes=0", reader.readCalled)
    }

    // ── 8. bytesPerChannel floor guard ───────────────────────────────────────────────
    //
    // When maxBytes / channelCount < 1 (e.g. maxBytes=1, channelCount=2), bytesPerChannel=0
    // → read must return 0 without calling reader.

    @Test
    fun read_bytesPerChannelZero_returnsZeroWithoutCallingReader() {
        val reader = FakeDsdByteReader(ByteArray(4), channelCount = 2)
        val source = HereticalNativeDsdSource(reader, DsdBitOrder.MSB_FIRST)
        // maxBytes=1, channelCount=2 → bytesPerChannel = 1/2 = 0
        val n = source.read(ByteArray(4), 0, 1)
        assertEquals("bytesPerChannel=0 must return 0", 0, n)
        assertFalse("reader.readBytes must NOT be called when bytesPerChannel=0", reader.readCalled)
    }

    // ── 9. Real BufferedDsdByteReader — byte-interleaved output ──────────────────────
    //
    // This test drives a REAL heretical BufferedDsdByteReader (backed by its PcmByteBuffer ring)
    // through HereticalNativeDsdSource.read() and asserts the output is BYTE-INTERLEAVED [L/R/L/R],
    // NOT planar [all-L / all-R].
    //
    // The ring buffer stores data interleaved (bytesPerFrame = channelCount = 2).
    // We write distinguishable per-channel patterns so a planar/interleaved confusion fails loudly:
    //   L bytes: 0x10, 0x11, 0x12, 0x13
    //   R bytes: 0xA0, 0xA1, 0xA2, 0xA3
    // Feed into the ring interleaved: [L0,R0, L1,R1, L2,R2, L3,R3]
    //   = [0x10,0xA0, 0x11,0xA1, 0x12,0xA2, 0x13,0xA3]
    //
    // Expected adapter output (ENCODING_DSD AudioTrack frame order, same as ring layout):
    //   [0x10, 0xA0, 0x11, 0xA1, 0x12, 0xA2, 0x13, 0xA3]
    //
    // If the adapter mistakenly de-interleaved and re-emitted planar:
    //   [0x10, 0x11, 0x12, 0x13, 0xA0, 0xA1, 0xA2, 0xA3]  ← wrong, test would fail loudly.

    @Test
    fun read_realBufferedReader_outputIsByteInterleaved() {
        val channelCount = 2
        val framesInRing = 4
        // Ring stores 1 DSD byte per channel per frame → bytesPerFrame = channelCount.
        val ring = PcmByteBuffer(bytesPerFrame = channelCount, capacityFrames = framesInRing)

        // Write 4 frames of interleaved DSD bytes: [L0,R0, L1,R1, L2,R2, L3,R3].
        val interleaved = byteArrayOf(
            0x10, 0xA0.toByte(),
            0x11, 0xA1.toByte(),
            0x12, 0xA2.toByte(),
            0x13, 0xA3.toByte(),
        )
        val writeResult = ring.write(interleaved, 0, framesInRing)
        assertTrue("Ring write must succeed", writeResult is PcmIngressResult.Wrote)
        ring.signalEndOfStream()

        val reader = BufferedDsdByteReader(
            channelCount = channelCount,
            dsdRateHz = 2_822_400L,
            dsdRate = DsdRate.DSD64,
            buffer = ring,
        )
        val source = HereticalNativeDsdSource(reader, DsdBitOrder.MSB_FIRST)

        val buf = ByteArray(8)
        val n = source.read(buf, 0, 8)

        assertEquals("Must return 8 bytes (4 frames × 2 channels)", 8, n)
        // Interleaved output: each frame = [L_byte, R_byte]
        assertArrayEquals(
            "Output must be byte-interleaved [L0,R0,L1,R1,...], not planar [L0..L3,R0..R3]",
            interleaved,
            buf,
        )
    }

    // ── 10. Real BufferedDsdByteReader — interleave + bit-reversal ───────────────────
    //
    // Same ring setup as test 9, but with DsdBitOrder.LSB_FIRST.
    // The adapter must produce interleaved output AND bit-reverse each byte.
    //
    // Input ring (interleaved): [0x10, 0xA0, 0x11, 0xA1, 0x12, 0xA2, 0x13, 0xA3]
    //
    // Bit-reverse table (DsdBitUtils.BIT_REVERSE):
    //   0x10 (00010000) → 0x08 (00001000)
    //   0xA0 (10100000) → 0x05 (00000101)
    //   0x11 (00010001) → 0x88 (10001000)
    //   0xA1 (10100001) → 0x85 (10000101)
    //   0x12 (00010010) → 0x48 (01001000)
    //   0xA2 (10100010) → 0x45 (01000101)
    //   0x13 (00010011) → 0xC8 (11001000)
    //   0xA3 (10100011) → 0xC5 (11000101)
    //
    // Expected: [0x08, 0x05, 0x88, 0x85, 0x48, 0x45, 0xC8, 0xC5]
    //           (interleaved AND bit-reversed — the test catches any case where
    //            bit-reversal fires before or instead of interleaving)

    @Test
    fun read_realBufferedReader_outputIsInterleavedAndBitReversed() {
        val channelCount = 2
        val framesInRing = 4
        val ring = PcmByteBuffer(bytesPerFrame = channelCount, capacityFrames = framesInRing)

        val interleaved = byteArrayOf(
            0x10, 0xA0.toByte(),
            0x11, 0xA1.toByte(),
            0x12, 0xA2.toByte(),
            0x13, 0xA3.toByte(),
        )
        ring.write(interleaved, 0, framesInRing)
        ring.signalEndOfStream()

        val reader = BufferedDsdByteReader(
            channelCount = channelCount,
            dsdRateHz = 2_822_400L,
            dsdRate = DsdRate.DSD64,
            buffer = ring,
        )
        val source = HereticalNativeDsdSource(reader, DsdBitOrder.LSB_FIRST)

        val buf = ByteArray(8)
        val n = source.read(buf, 0, 8)

        assertEquals("Must return 8 bytes", 8, n)

        // Verify expected values via the actual LUT (no hard-coding that could mask a LUT bug).
        val lut = DsdBitUtils.BIT_REVERSE
        val expected = ByteArray(8) { i -> lut[interleaved[i].toInt() and 0xFF] }
        assertArrayEquals(
            "Output must be byte-interleaved AND bit-reversed (LSB_FIRST); " +
                "wrong order means either the interleave or reversal step fired out of sequence",
            expected,
            buf,
        )
    }

    // ── 11. Partial read near EOS — correct transpose of exactly `frames` bytes ─────────
    //
    // Scenario: buffer requests maxBytes=8 (for 2 channels), but the reader only has
    // 2 bytes total (1 per channel = 1 frame), simulating a short emission near end-of-stream.
    //
    // FakeDsdByteReader with data=[ch0_byte, ch1_byte] = [0xA1, 0xB2], channelCount=2.
    //   bytesPerChannel = maxBytes / channelCount = 8 / 2 = 4
    //   reader.readBytes(output, bytesPerChannel=4):
    //     toFill = min(data.size=2, output.size, totalBytes=8) = 2
    //     copies data[0..2) → output[0]=0xA1, output[1]=0xB2
    //     returns toFill / channelCount = 2 / 2 = 1 frame
    //
    // HereticalNativeDsdSource.read() must:
    //   - Return 1 * 2 = 2 (frames * channelCount)
    //   - Write exactly the interleaved transpose of 1 frame:
    //       frame 0: output[0]=ch0_b0=0xA1, output[1]=ch1_b0=0xB2
    //       → interleaved: [0xA1, 0xB2]
    //   - NOT write anything at buf[2..7] (stale / garbage tail must be absent)
    //
    // Distinguishable per-channel bytes (0xA1 = ch0, 0xB2 = ch1) make any ch-swap or
    // planar-vs-interleaved confusion fail loudly.

    @Test
    fun read_partialReadNearEos_correctTransposeOfExactFrames() {
        // Planar data: 1 byte ch0 (0xA1) + 1 byte ch1 (0xB2) — total 2 bytes, 1 frame.
        val data = byteArrayOf(0xA1.toByte(), 0xB2.toByte())
        val reader = FakeDsdByteReader(data, channelCount = 2)
        val source = HereticalNativeDsdSource(reader, DsdBitOrder.MSB_FIRST)

        // Buffer larger than the data — sentinel 0xCC fills remaining slots.
        val buf = ByteArray(8) { 0xCC.toByte() }
        val n = source.read(buf, 0, 8) // maxBytes=8, only 1 frame available

        // Return value must equal frames * channelCount = 1 * 2 = 2.
        assertEquals(
            "Partial read must return frames*channelCount = 1*2 = 2",
            2, n,
        )
        // The 2 written bytes must be the byte-interleaved transpose of 1 frame:
        //   buf[0] = ch0_byte0 = 0xA1
        //   buf[1] = ch1_byte0 = 0xB2
        assertEquals("buf[0] must be ch0 byte 0xA1", 0xA1.toByte(), buf[0])
        assertEquals("buf[1] must be ch1 byte 0xB2", 0xB2.toByte(), buf[1])
        // Positions 2..7 must be untouched (no stale/garbage tail written beyond `n` bytes).
        for (i in 2..7) {
            assertEquals(
                "buf[$i] must be sentinel 0xCC — no bytes must be written beyond `n`",
                0xCC.toByte(), buf[i],
            )
        }
    }
}
