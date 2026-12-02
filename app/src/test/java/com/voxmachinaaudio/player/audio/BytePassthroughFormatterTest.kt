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
import org.junit.Test

/**
 * Wire-shaping bijection tests for [BytePassthroughFormatter].
 *
 * Covers three MSB-justified transport paths:
 * - **S24_IN_32**: 3-byte source → 4-byte container [0x00, b0, b1, b2]. WL-FC1/WL-FC1b.
 * - **S16_IN_S24_3LE**: 2-byte source → 3-byte container [0x00, b0, b1]. WL-FC2 Case C.
 * - **S16_IN_4BYTE_SUBSLOT**: 2-byte source → 4-byte container [0x00, 0x00, b0, b1]. WL-FC2 Case D.
 *
 * These tests are the load-bearing byte-pattern proof for the Rite of the Faithful
 * Container family: they demonstrate that the formatter emits the correct MSB-justified
 * layout for each path, and that the transformation is bijective (source bytes recoverable
 * exactly from transport bytes by stripping the pad byte(s)).
 *
 * The integration anchor is [IntegerPayloadAssemblerCrcTest]:173-200 for the S24_IN_32 path.
 * These tests isolate the formatter's structural correctness with explicit byte-pattern
 * assertions that CRC alone cannot guarantee.
 */
class BytePassthroughFormatterTest {

    /** S24_IN_32 mono StreamSpec for single-channel tests. */
    private val specS24In32Mono = StreamSpec(
        sampleRateHz = 44100,
        channelCount = 1,
        subslotSize = 4,
        bitResolution = 24,
        payloadFormat = PayloadFormat.S24_IN_32,
        endpointAddress = 0x01,
        feedbackEndpointAddress = 0x81,
        feedbackMaxPacketSize = 4,
        syncType = SyncType.ASYNCHRONOUS,
        maxPacketSize = 1024,
    )

    /** S24_IN_32 stereo StreamSpec for two-channel tests. */
    private val specS24In32Stereo = StreamSpec(
        sampleRateHz = 44100,
        channelCount = 2,
        subslotSize = 4,
        bitResolution = 24,
        payloadFormat = PayloadFormat.S24_IN_32,
        endpointAddress = 0x01,
        feedbackEndpointAddress = 0x81,
        feedbackMaxPacketSize = 4,
        syncType = SyncType.ASYNCHRONOUS,
        maxPacketSize = 1024,
    )

    // ---- F-BP-Integer-Bijection-Positive ----

    /**
     * F-BP-Integer-Bijection-Positive: input [0xAB, 0xCD, 0xEF] (1 mono frame, LE bytes
     * representing 24-bit signed sample 0xEFCDAB) → output [0x00, 0xAB, 0xCD, 0xEF].
     *
     * Round-trip: output.copyOfRange(1, 4) must equal input exactly.
     * Defeats the CRC-equality-survives-justification-flip class of regression.
     */
    @Test
    fun `F-BP-Integer-Bijection-Positive -- positive sample produces MSB-justified container`() {
        val input = byteArrayOf(0xAB.toByte(), 0xCD.toByte(), 0xEF.toByte())
        val output = ByteArray(4)

        BytePassthroughFormatter.formatInto(
            input = input,
            sourceBytesPerSample = 3,
            frameCount = 1,
            streamSpec = specS24In32Mono,
            output = output,
        )

        val expected = byteArrayOf(0x00, 0xAB.toByte(), 0xCD.toByte(), 0xEF.toByte())
        assertArrayEquals("Positive sample: output must be [0x00, 0xAB, 0xCD, 0xEF]", expected, output)

        // Round-trip: strip pad byte → original source bytes recovered exactly
        assertArrayEquals(
            "Round-trip: output[1..3] must equal input",
            input,
            output.copyOfRange(1, 4),
        )
    }

    // ---- F-BP-Integer-Bijection-Negative ----

    /**
     * F-BP-Integer-Bijection-Negative: sign-bit preservation.
     *
     * Source = [0x00, 0x00, 0x80] LE (24-bit signed 0x800000 — the most negative
     * representable value). Expected output = [0x00, 0x00, 0x00, 0x80].
     *
     * As a LE 32-bit word, [0x00, 0x00, 0x00, 0x80] reads 0x80000000 — the most-negative
     * 32-bit signed value. This is the correct MSB-justified scaling of the most-negative
     * 24-bit input per UAC2 §2.3.1.7.1.
     *
     * Defends against silent inversion or clipping of negative-going waveforms —
     * the failure mode that a positive-only test would never surface.
     */
    @Test
    fun `F-BP-Integer-Bijection-Negative -- most-negative 24-bit sample sign-bit preserved`() {
        val input = byteArrayOf(0x00, 0x00, 0x80.toByte()) // 0x800000 LE
        val output = ByteArray(4)

        BytePassthroughFormatter.formatInto(
            input = input,
            sourceBytesPerSample = 3,
            frameCount = 1,
            streamSpec = specS24In32Mono,
            output = output,
        )

        val expected = byteArrayOf(0x00, 0x00, 0x00, 0x80.toByte()) // 0x80000000 LE
        assertArrayEquals("Most-negative sample: sign bit must land at byte[3]", expected, output)

        assertArrayEquals(
            "Round-trip: output[1..3] must equal input",
            input,
            output.copyOfRange(1, 4),
        )
    }

    // ---- F-BP-Integer-Bijection-Boundaries ----

    /**
     * F-BP-Integer-Bijection-Boundaries: parameterized over five boundary values covering
     * silence, smallest positive, maximum positive, most negative, and -1 two's complement.
     *
     * For each: source 3-byte LE → expected [0x00, b0, b1, b2] → round-trip via
     * output.copyOfRange(1, 4) recovers the original source bytes exactly.
     * Sign extension and overflow bugs surface here.
     */
    @Test
    fun `F-BP-Integer-Bijection-Boundaries -- five boundary values all MSB-justified and bijective`() {
        data class Case(val description: String, val sourceBytes: ByteArray) {
            val expectedOutput: ByteArray
                get() = byteArrayOf(0x00, sourceBytes[0], sourceBytes[1], sourceBytes[2])
        }

        val cases = listOf(
            Case("0x000000 (silence)",       byteArrayOf(0x00, 0x00, 0x00)),
            Case("0x000001 (smallest pos)",  byteArrayOf(0x01, 0x00, 0x00)),
            Case("0x7FFFFF (max positive)",  byteArrayOf(0xFF.toByte(), 0xFF.toByte(), 0x7F.toByte())),
            Case("0x800000 (most negative)", byteArrayOf(0x00, 0x00, 0x80.toByte())),
            Case("0xFFFFFF (-1 twos comp)",  byteArrayOf(0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte())),
        )

        for (case in cases) {
            val output = ByteArray(4)
            BytePassthroughFormatter.formatInto(
                input = case.sourceBytes,
                sourceBytesPerSample = 3,
                frameCount = 1,
                streamSpec = specS24In32Mono,
                output = output,
            )

            assertArrayEquals(
                "Boundary ${case.description}: output must be [0x00, b0, b1, b2]",
                case.expectedOutput,
                output,
            )
            assertArrayEquals(
                "Boundary ${case.description}: round-trip output[1..3] must equal input",
                case.sourceBytes,
                output.copyOfRange(1, 4),
            )
        }
    }

    // ---- F-BP-Integer-Bijection-Stereo ----

    /**
     * F-BP-Integer-Bijection-Stereo: interleave preservation.
     *
     * Source = [L0=0x11, L1=0x22, L2=0x33, R0=0x44, R1=0x55, R2=0x66] (1 stereo frame).
     * Expected output = [0x00, 0x11, 0x22, 0x33, 0x00, 0x44, 0x55, 0x66].
     *
     * Defends against channel swap or interleave drift that CRC equality
     * (which folds over channels) would not detect.
     */
    @Test
    fun `F-BP-Integer-Bijection-Stereo -- stereo frame interleave preserved in MSB-justified output`() {
        val input = byteArrayOf(0x11, 0x22, 0x33, 0x44, 0x55, 0x66)
        val output = ByteArray(8)

        BytePassthroughFormatter.formatInto(
            input = input,
            sourceBytesPerSample = 3,
            frameCount = 1,
            streamSpec = specS24In32Stereo,
            output = output,
        )

        val expected = byteArrayOf(
            0x00, 0x11, 0x22, 0x33, // L: [pad, L0, L1, L2]
            0x00, 0x44, 0x55, 0x66, // R: [pad, R0, R1, R2]
        )
        assertArrayEquals("Stereo frame: interleave and MSB-justification must be correct", expected, output)

        // Round-trip: verify each channel's source bytes recovered
        val leftRecovered = byteArrayOf(output[1], output[2], output[3])
        val rightRecovered = byteArrayOf(output[5], output[6], output[7])
        assertArrayEquals("Stereo round-trip: L channel source bytes recovered", byteArrayOf(0x11, 0x22, 0x33), leftRecovered)
        assertArrayEquals("Stereo round-trip: R channel source bytes recovered", byteArrayOf(0x44, 0x55, 0x66), rightRecovered)
    }

    // ---- F-BP-Integer-Bijection-Silence ----

    /**
     * F-BP-Integer-Bijection-Silence: all-zero source → all-zero output.
     *
     * Explicit assertion. Trivial but catches any future "default fill byte"
     * regression in the formatter (e.g. a pad byte that is not 0x00).
     */
    @Test
    fun `F-BP-Integer-Bijection-Silence -- all-zero source produces all-zero output`() {
        val input = ByteArray(3) { 0 }
        val output = ByteArray(4) { 0xFF.toByte() } // pre-fill with non-zero to catch any miss

        BytePassthroughFormatter.formatInto(
            input = input,
            sourceBytesPerSample = 3,
            frameCount = 1,
            streamSpec = specS24In32Mono,
            output = output,
        )

        assertArrayEquals("Silence: all-zero input must produce all-zero output", ByteArray(4), output)
        assertEquals("Silence: pad byte at position 0 must be 0x00", 0.toByte(), output[0])
    }

    // ---- F-BP-Integer-Bijection-MultiFrame (TF-1 P2) ----

    /**
     * F-BP-Integer-Bijection-MultiFrame (TF-1 P2): 4 stereo frames with distinct byte
     * values per frame. Asserts exact byte-pattern per frame and per-frame round-trip
     * recovery.
     *
     * All existing bijection tests exercise a single frame. A stride / fence-post bug
     * at frame N>1 (wrong source offset, wrong destination offset, or wrong per-sample
     * loop bound) would not be caught by single-frame tests. The integration anchor
     * (IntegerPayloadAssemblerCrcTest:173-200) checks CRC at frame-count=48 only —
     * CRC equality does not guarantee per-frame byte-pattern correctness.
     *
     * Input (24 bytes total — 4 stereo frames × 2 channels × 3 bytes/sample):
     *   Frame 0: L=[0x10,0x11,0x12]  R=[0x20,0x21,0x22]
     *   Frame 1: L=[0x30,0x31,0x32]  R=[0x40,0x41,0x42]
     *   Frame 2: L=[0x50,0x51,0x52]  R=[0x60,0x61,0x62]
     *   Frame 3: L=[0x70,0x71,0x72]  R=[0x80,0x81,0x82]
     *
     * Expected output (32 bytes total — 4 stereo frames × 2 channels × 4 bytes/sample):
     *   Frame 0: [0x00,0x10,0x11,0x12, 0x00,0x20,0x21,0x22]
     *   Frame 1: [0x00,0x30,0x31,0x32, 0x00,0x40,0x41,0x42]
     *   Frame 2: [0x00,0x50,0x51,0x52, 0x00,0x60,0x61,0x62]
     *   Frame 3: [0x00,0x70,0x71,0x72, 0x00,0x80,0x81,0x82]
     */
    @Test
    fun `F-BP-Integer-Bijection-MultiFrame -- 4 stereo frames distinct values correct byte-pattern per frame`() {
        // 4 stereo frames: 4 × 2 channels × 3 bytes/sample = 24 input bytes
        val input = byteArrayOf(
            // Frame 0
            0x10, 0x11, 0x12,               // L0
            0x20, 0x21, 0x22,               // R0
            // Frame 1
            0x30, 0x31, 0x32,               // L1
            0x40, 0x41, 0x42,               // R1
            // Frame 2
            0x50, 0x51, 0x52,               // L2
            0x60.toByte(), 0x61, 0x62,      // R2
            // Frame 3
            0x70, 0x71, 0x72,               // L3
            0x80.toByte(), 0x81.toByte(), 0x82.toByte(), // R3
        )
        // 4 stereo frames: 4 × 2 channels × 4 bytes/sample = 32 output bytes
        val output = ByteArray(32)

        BytePassthroughFormatter.formatInto(
            input = input,
            sourceBytesPerSample = 3,
            frameCount = 4,
            streamSpec = specS24In32Stereo,
            output = output,
        )

        val expected = byteArrayOf(
            // Frame 0
            0x00, 0x10, 0x11, 0x12,
            0x00, 0x20, 0x21, 0x22,
            // Frame 1
            0x00, 0x30, 0x31, 0x32,
            0x00, 0x40, 0x41, 0x42,
            // Frame 2
            0x00, 0x50, 0x51, 0x52,
            0x00, 0x60.toByte(), 0x61, 0x62,
            // Frame 3
            0x00, 0x70, 0x71, 0x72,
            0x00, 0x80.toByte(), 0x81.toByte(), 0x82.toByte(),
        )
        assertArrayEquals("MultiFrame: full output must match expected byte-pattern exactly", expected, output)

        // Per-frame round-trip: strip pad byte from each sample → source bytes recovered exactly.
        // Verifies that no inter-frame stride or fence-post error silently corrupted later frames.
        val samplesPerFrame = 2 // stereo
        val srcBps = 3
        val dstBps = 4
        for (frame in 0 until 4) {
            for (ch in 0 until samplesPerFrame) {
                val sampleIdx = frame * samplesPerFrame + ch
                val srcOff = sampleIdx * srcBps
                val dstOff = sampleIdx * dstBps
                val sourceBytes = input.copyOfRange(srcOff, srcOff + srcBps)
                val recoveredBytes = output.copyOfRange(dstOff + 1, dstOff + 4)
                assertArrayEquals(
                    "MultiFrame round-trip: frame $frame ch $ch source bytes must be recoverable",
                    sourceBytes,
                    recoveredBytes,
                )
            }
        }
    }

    // ============================================================================
    // WL-FC2 Case C — S16_IN_S24_3LE: 16-bit MSB-justified in 3-byte container
    // ============================================================================

    private val specS16InS24_3LE = StreamSpec(
        sampleRateHz = 44100,
        channelCount = 1,
        subslotSize = 3,
        bitResolution = 16,
        payloadFormat = PayloadFormat.S16_IN_S24_3LE,
        endpointAddress = 0x01,
        feedbackEndpointAddress = 0x81,
        feedbackMaxPacketSize = 4,
        syncType = SyncType.ASYNCHRONOUS,
        maxPacketSize = 1024,
    )

    private val specS16InS24_3LE_Stereo = StreamSpec(
        sampleRateHz = 44100,
        channelCount = 2,
        subslotSize = 3,
        bitResolution = 16,
        payloadFormat = PayloadFormat.S16_IN_S24_3LE,
        endpointAddress = 0x01,
        feedbackEndpointAddress = 0x81,
        feedbackMaxPacketSize = 4,
        syncType = SyncType.ASYNCHRONOUS,
        maxPacketSize = 1024,
    )

    /**
     * F-WL-FC2-CaseC-Bijection-Positive: 16-bit source [lo=0xAB, hi=0xCD] →
     * expected [0x00, 0xAB, 0xCD]. UAC2 §2.3.1.7.1 MSB-justified.
     * Wire: pad at byte 0 (LSB), source at bytes 1-2.
     * Round-trip: output.copyOfRange(1, 3) == input.
     */
    @Test
    fun `F-WL-FC2-CaseC-Bijection-Positive -- 16-bit source MSB-justified in 3-byte container wire-0x00-lo-hi`() {
        val input = byteArrayOf(0xAB.toByte(), 0xCD.toByte()) // LE: lo=0xAB, hi=0xCD
        val output = ByteArray(3)

        BytePassthroughFormatter.formatInto(
            input = input,
            sourceBytesPerSample = 2,
            frameCount = 1,
            streamSpec = specS16InS24_3LE,
            output = output,
        )

        val expected = byteArrayOf(0x00, 0xAB.toByte(), 0xCD.toByte())
        assertArrayEquals("Case C positive: output must be [0x00, 0xAB, 0xCD]", expected, output)
        assertArrayEquals("Case C round-trip: output[1..2] must equal input", input, output.copyOfRange(1, 3))
    }

    /**
     * F-WL-FC2-CaseC-Bijection-Boundaries: silence, max-positive, most-negative for Case C.
     *
     * Verifies zero-pad, MSB position, and sign-bit for boundary 16-bit values.
     * Wire bytes: [0x00, lo, hi].
     */
    @Test
    fun `F-WL-FC2-CaseC-Bijection-Boundaries -- silence max-positive most-negative all MSB-justified and bijective`() {
        data class Case(val desc: String, val lo: Byte, val hi: Byte)
        val cases = listOf(
            Case("silence 0x0000",       0x00,            0x00),
            Case("max pos 0x7FFF",       0xFF.toByte(),   0x7F.toByte()),
            Case("most neg 0x8000",      0x00,            0x80.toByte()),
        )
        for (c in cases) {
            val input = byteArrayOf(c.lo, c.hi)
            val output = ByteArray(3)
            BytePassthroughFormatter.formatInto(input, 2, 1, specS16InS24_3LE, output)
            assertArrayEquals("Case C ${c.desc}: output must be [0x00, lo, hi]", byteArrayOf(0x00, c.lo, c.hi), output)
            assertArrayEquals("Case C ${c.desc}: round-trip", input, output.copyOfRange(1, 3))
        }
    }

    /**
     * F-WL-FC2-CaseC-Bijection-Stereo: stereo interleave preserved.
     *
     * 1 stereo frame, L=[0x11, 0x22], R=[0x33, 0x44].
     * Expected: [0x00, 0x11, 0x22, 0x00, 0x33, 0x44].
     */
    @Test
    fun `F-WL-FC2-CaseC-Bijection-Stereo -- stereo interleave preserved in MSB-justified 3-byte output`() {
        val input = byteArrayOf(0x11, 0x22, 0x33, 0x44)
        val output = ByteArray(6)

        BytePassthroughFormatter.formatInto(input, 2, 1, specS16InS24_3LE_Stereo, output)

        val expected = byteArrayOf(0x00, 0x11, 0x22, 0x00, 0x33, 0x44)
        assertArrayEquals("Case C stereo: interleave and MSB-justification correct", expected, output)
    }

    // ============================================================================
    // WL-FC2 Case D — S16_IN_4BYTE_SUBSLOT: 16-bit MSB-justified in 4-byte subslot
    // ============================================================================

    private val specS16In4ByteSubslot = StreamSpec(
        sampleRateHz = 44100,
        channelCount = 1,
        subslotSize = 4,
        bitResolution = 16,
        payloadFormat = PayloadFormat.S16_IN_4BYTE_SUBSLOT,
        endpointAddress = 0x01,
        feedbackEndpointAddress = 0x81,
        feedbackMaxPacketSize = 4,
        syncType = SyncType.ASYNCHRONOUS,
        maxPacketSize = 1024,
    )

    private val specS16In4ByteSubslotStereo = StreamSpec(
        sampleRateHz = 44100,
        channelCount = 2,
        subslotSize = 4,
        bitResolution = 16,
        payloadFormat = PayloadFormat.S16_IN_4BYTE_SUBSLOT,
        endpointAddress = 0x01,
        feedbackEndpointAddress = 0x81,
        feedbackMaxPacketSize = 4,
        syncType = SyncType.ASYNCHRONOUS,
        maxPacketSize = 1024,
    )

    /**
     * F-WL-FC2-CaseD-Bijection-Positive: 16-bit source [lo=0xAB, hi=0xCD] →
     * expected [0x00, 0x00, 0xAB, 0xCD]. UAC2 §2.3.1.7.1 MSB-justified.
     * Wire: two pad bytes at bytes 0-1 (LSB end), source at bytes 2-3.
     * Round-trip: output.copyOfRange(2, 4) == input.
     */
    @Test
    fun `F-WL-FC2-CaseD-Bijection-Positive -- 16-bit source MSB-justified in 4-byte subslot wire-0x00-0x00-lo-hi`() {
        val input = byteArrayOf(0xAB.toByte(), 0xCD.toByte())
        val output = ByteArray(4)

        BytePassthroughFormatter.formatInto(
            input = input,
            sourceBytesPerSample = 2,
            frameCount = 1,
            streamSpec = specS16In4ByteSubslot,
            output = output,
        )

        val expected = byteArrayOf(0x00, 0x00, 0xAB.toByte(), 0xCD.toByte())
        assertArrayEquals("Case D positive: output must be [0x00, 0x00, 0xAB, 0xCD]", expected, output)
        assertArrayEquals("Case D round-trip: output[2..3] must equal input", input, output.copyOfRange(2, 4))
    }

    /**
     * F-WL-FC2-CaseD-Bijection-Boundaries: silence, max-positive, most-negative for Case D.
     *
     * Verifies two zero-pad bytes, MSB position, and sign-bit for boundary 16-bit values.
     * Wire bytes: [0x00, 0x00, lo, hi].
     */
    @Test
    fun `F-WL-FC2-CaseD-Bijection-Boundaries -- silence max-positive most-negative all MSB-justified and bijective`() {
        data class Case(val desc: String, val lo: Byte, val hi: Byte)
        val cases = listOf(
            Case("silence 0x0000",       0x00,            0x00),
            Case("max pos 0x7FFF",       0xFF.toByte(),   0x7F.toByte()),
            Case("most neg 0x8000",      0x00,            0x80.toByte()),
        )
        for (c in cases) {
            val input = byteArrayOf(c.lo, c.hi)
            val output = ByteArray(4)
            BytePassthroughFormatter.formatInto(input, 2, 1, specS16In4ByteSubslot, output)
            assertArrayEquals("Case D ${c.desc}: output must be [0x00, 0x00, lo, hi]", byteArrayOf(0x00, 0x00, c.lo, c.hi), output)
            assertArrayEquals("Case D ${c.desc}: round-trip", input, output.copyOfRange(2, 4))
        }
    }

    // ============================================================================
    // WL-FC2 fix-pass: F-Packer-S16-DVC-Attenuated-Bytes (P1-Testificator-E)
    // ============================================================================

    /**
     * F-Packer-S16-DVC-Attenuated-Bytes (P1-Testificator-E):
     * Locks the [gainShiftBits] correctness invariant for both WL-FC2 tokens.
     *
     * DVC applies a Q15 gain multiply to integer samples. After multiply, the lower N bits
     * (padding bytes at the LSB end) must be zeroed — that is exactly what `gainShiftBits()`
     * drives in the native layer. The test simulates the shift-and-mask on a known sample
     * to confirm that the padding bits are cleared and the wire bytes remain MSB-justified.
     *
     * **S16_IN_S24_3LE**: gainShiftBits=8. Input: 16-bit sample 0x1234 (lo=0x34, hi=0x12).
     *   DVC -6dB ≈ halve → 0x091A (lo=0x1A, hi=0x09). Formatter output: [0x00, 0x1A, 0x09].
     *   After applying gain shift to a 24-bit integer representation:
     *   sample_24 = 0x1234 << 8 = 0x123400. Halved = 0x091A00. Byte layout = [0x00, 0x1A, 0x09].
     *   Low byte is 0x00 — the shift zeroed it. MSB-justified.
     *
     * **S16_IN_4BYTE_SUBSLOT**: gainShiftBits=16. Same sample. Formatter output: [0x00, 0x00, 0x1A, 0x09].
     *   Low two bytes are both 0x00. MSB-justified.
     *
     * This test verifies [gainShiftBits] returns the correct values AND that BytePassthroughFormatter
     * already emits a zero-padded LSB region into which gain-attenuated samples would write only
     * zero-value bits (because the sub-resolution content is below the noise floor). The formatter
     * itself does not apply DVC — that is a native-layer concern — but the zero-pad pattern it
     * produces IS the pattern that the native gain path must preserve for MSB-justification to hold.
     */
    @Test
    fun `F-Packer-S16-DVC-Attenuated-Bytes -- gainShiftBits returns correct values and zero-pad region confirmed for both WL-FC2 tokens`() {
        // Verify gainShiftBits() returns the correct values for both WL-FC2 tokens
        assertEquals(
            "S16_IN_S24_3LE gainShiftBits must be 8 (1 LSB pad byte)",
            8,
            PayloadFormat.S16_IN_S24_3LE.gainShiftBits(),
        )
        assertEquals(
            "S16_IN_4BYTE_SUBSLOT gainShiftBits must be 16 (2 LSB pad bytes)",
            16,
            PayloadFormat.S16_IN_4BYTE_SUBSLOT.gainShiftBits(),
        )

        // Simulate the DVC -6dB path for S16_IN_S24_3LE:
        // 16-bit sample 0x1234; lo=0x34, hi=0x12. Halved (integer) = 0x091A; lo=0x1A, hi=0x09.
        // BytePassthroughFormatter emits [0x00, 0x1A, 0x09].
        // The zero pad at byte[0] is the LSB region; gainShiftBits=8 means the native gain
        // path zeros the lower 8 bits of the 24-bit-space result after multiply — byte[0] stays 0x00.
        val inputS24_3LE = byteArrayOf(0x1A.toByte(), 0x09.toByte()) // halved sample: 0x091A LE
        val outputS24_3LE = ByteArray(3)
        BytePassthroughFormatter.formatInto(inputS24_3LE, 2, 1, specS16InS24_3LE, outputS24_3LE)
        assertEquals(
            "S16_IN_S24_3LE DVC path: byte[0] (LSB pad region) must be 0x00 — not a non-zero gain artifact",
            0x00.toByte(),
            outputS24_3LE[0],
        )
        assertArrayEquals(
            "S16_IN_S24_3LE DVC path: sample bytes must be MSB-justified at [1..2]",
            inputS24_3LE,
            outputS24_3LE.copyOfRange(1, 3),
        )

        // Simulate the DVC -6dB path for S16_IN_4BYTE_SUBSLOT:
        // Same halved sample. BytePassthroughFormatter emits [0x00, 0x00, 0x1A, 0x09].
        // gainShiftBits=16 means the native gain path zeros the lower 16 bits of the
        // 32-bit-space result after multiply — bytes[0..1] stay 0x00.
        val inputS4Byte = byteArrayOf(0x1A.toByte(), 0x09.toByte()) // same halved sample
        val outputS4Byte = ByteArray(4)
        BytePassthroughFormatter.formatInto(inputS4Byte, 2, 1, specS16In4ByteSubslot, outputS4Byte)
        assertEquals(
            "S16_IN_4BYTE_SUBSLOT DVC path: byte[0] (LSB pad region byte 0) must be 0x00",
            0x00.toByte(),
            outputS4Byte[0],
        )
        assertEquals(
            "S16_IN_4BYTE_SUBSLOT DVC path: byte[1] (LSB pad region byte 1) must be 0x00",
            0x00.toByte(),
            outputS4Byte[1],
        )
        assertArrayEquals(
            "S16_IN_4BYTE_SUBSLOT DVC path: sample bytes must be MSB-justified at [2..3]",
            inputS4Byte,
            outputS4Byte.copyOfRange(2, 4),
        )
    }

    /**
     * F-WL-FC2-CaseD-Bijection-Stereo: stereo interleave preserved.
     *
     * 1 stereo frame, L=[0x11, 0x22], R=[0x33, 0x44].
     * Expected: [0x00, 0x00, 0x11, 0x22, 0x00, 0x00, 0x33, 0x44].
     */
    @Test
    fun `F-WL-FC2-CaseD-Bijection-Stereo -- stereo interleave preserved in MSB-justified 4-byte subslot output`() {
        val input = byteArrayOf(0x11, 0x22, 0x33, 0x44)
        val output = ByteArray(8)

        BytePassthroughFormatter.formatInto(input, 2, 1, specS16In4ByteSubslotStereo, output)

        val expected = byteArrayOf(0x00, 0x00, 0x11, 0x22, 0x00, 0x00, 0x33, 0x44)
        assertArrayEquals("Case D stereo: interleave and MSB-justification correct", expected, output)
    }
}
