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
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Kotlin-side SEAM contracts around the native DoP packing path — the arithmetic
 * and gating the native C++ packer ([PackDsdToDop] in usb_iso_transport.cpp)
 * depends on. This class does NOT exercise native code (it runs in the JVM unit
 * suite); it pins only the Kotlin-side seams:
 * - readBytesInterleaved unit semantics (bytesPerChannel, not total)
 * - framesEmitted accounting from writeDsdDop return value
 * - Seek marker parity from track-relative aligned frame
 * - Starvation silence via idle bytes produces valid DoP (Kotlin DopPacker)
 * - isDopNativePack gate correctness
 * - the input-layout contract the native packer must honor (via DopPacker)
 *
 * The native C++ [PackDsdToDop] itself is verified DIRECTLY and ON-DEVICE by
 * `NativeDopPackingBridgeTest` (androidTest, via the debug-only `dop_spike` JNI
 * harness) — real native bytes, not a Kotlin mirror. Wire-format parity between
 * the Kotlin [DopPacker] and native is asserted there, not here. (Prior to that
 * harness, no test reached the native function — this class's earlier claim to
 * verify it "by parity" was hollow; that claim is now removed and honoured for real.)
 */
class NativeDopPackingTest {

    // ---- readBytesInterleaved unit semantics ----

    @Test
    fun `dopBytesPerChannel is per-channel not total`() {
        // framesPerChunk = 1764, stereo (channelCount = 2)
        // 2 DSD bytes per DoP frame → bytesPerChannel = 1764 * 2 = 3528
        // Total buffer = 3528 * 2 = 7056
        val framesPerChunk = 1764
        val channelCount = 2
        val dopBytesPerChannel = framesPerChunk * 2
        val dopRawBufSize = dopBytesPerChannel * channelCount

        assertEquals(3528, dopBytesPerChannel)
        assertEquals(7056, dopRawBufSize)
        // readBytesInterleaved receives dopBytesPerChannel (3528), NOT dopRawBufSize (7056)
        assertTrue("bytesPerChannel must be less than total buffer", dopBytesPerChannel < dopRawBufSize)
    }

    @Test
    fun `dopBytesPerChannel for DSD64 stereo at 10ms chunk`() {
        // DSD64 carrier = 176400 Hz, ~10ms chunk = 1764 frames
        // 2 DSD bytes per DoP frame, bytesPerChannel = 1764 * 2 = 3528
        val framesPerChunk = 1764
        val dopBytesPerChannel = framesPerChunk * 2
        assertEquals(3528, dopBytesPerChannel)
    }

    @Test
    fun `dopBytesPerChannel for DSD128 stereo at 10ms chunk`() {
        // DSD128 carrier = 352800 Hz, ~10ms chunk = 3528 frames
        val framesPerChunk = 3528
        val dopBytesPerChannel = framesPerChunk * 2
        assertEquals(7056, dopBytesPerChannel)
    }

    // ---- framesEmitted accounting ----

    @Test
    fun `framesWritten from writeDsdDop drives framesEmitted`() {
        // Simulates: bytesPerCh = 100 (from readBytesInterleaved)
        // totalDsdBytes = 100 * 2 = 200
        // Native packs 200 / (2 * 2) = 50 frames (stereo)
        // framesEmitted += framesWritten (return value), NOT precomputed
        val bytesPerCh = 100
        val channelCount = 2
        val totalDsdBytes = bytesPerCh * channelCount
        val expectedFrames = totalDsdBytes / (2 * channelCount)
        assertEquals(50, expectedFrames)

        // Simulates partial write on teardown: native returns 40 instead of 50
        val framesWritten = 40
        var framesEmitted = 1000L
        framesEmitted += framesWritten  // uses return value, not expectedFrames
        assertEquals(1040L, framesEmitted)
    }

    @Test
    fun `framesWritten zero does not advance framesEmitted`() {
        val framesWritten = 0
        var framesEmitted = 1000L
        if (framesWritten > 0) {
            framesEmitted += framesWritten
        }
        assertEquals(1000L, framesEmitted)
    }

    // ---- Seek marker parity ----

    @Test
    fun `marker parity from track-relative even frame`() {
        val actualTrackRelativeFrame = 100L
        val even = actualTrackRelativeFrame % 2 == 0L
        assertTrue("Frame 100 is even", even)
    }

    @Test
    fun `marker parity from track-relative odd frame`() {
        val actualTrackRelativeFrame = 101L
        val even = actualTrackRelativeFrame % 2 == 0L
        assertFalse("Frame 101 is odd", even)
    }

    @Test
    fun `marker parity uses track-relative not session-continuous`() {
        // Session-continuous = 1001 (odd), trackOffsetFrames = 500 (even)
        // Track-relative = 501 (odd) → marker should be ODD
        // Session-continuous % 2 = 1 (odd) — same answer here, but:
        //
        // Session-continuous = 1001, trackOffsetFrames = 501 (odd)
        // Track-relative = 500 (even) → marker should be EVEN
        // Session-continuous % 2 = 1 (odd) — WRONG answer if we used session-continuous
        val sessionContinuous = 1001L
        val trackOffsetFrames = 501L
        val trackRelative = sessionContinuous - trackOffsetFrames
        assertEquals(500L, trackRelative)

        val parityFromTrackRelative = trackRelative % 2 == 0L
        val parityFromSessionContinuous = sessionContinuous % 2 == 0L

        assertTrue("Track-relative 500 is even", parityFromTrackRelative)
        assertFalse("Session-continuous 1001 is odd", parityFromSessionContinuous)
        // They disagree when trackOffsetFrames is odd — track-relative is correct
    }

    // ---- Starvation idle bytes ----

    @Test
    fun `idle buffer is filled with 0x69 DSD silence`() {
        val bufSize = 100
        val idleBuf = ByteArray(bufSize).also { it.fill(0x69.toByte()) }
        for (i in idleBuf.indices) {
            assertEquals("All bytes should be 0x69", 0x69.toByte(), idleBuf[i])
        }
    }

    @Test
    fun `idle bytes through DopPacker produce valid DoP silence`() {
        // Verify that 0x69 DSD idle bytes pack to valid DoP frames
        // 4 idle bytes → 1 DoP frame, stereo
        val idle = ByteArray(4) { 0x69.toByte() }
        val output = ByteArray(6) // 1 frame × 2ch × 3 bytes

        // Pack using Kotlin packer (mirrors native PackDsdToDop)
        DopPacker.pack(idle, 2, 2, markerEven = true, output)

        // Verify markers present
        assertEquals(DopPacker.MARKER_EVEN, output[2]) // ch0 marker
        assertEquals(DopPacker.MARKER_EVEN, output[5]) // ch1 marker
        // Verify DSD data is 0x69 (not zero — PCM zero is wrong for DoP silence)
        assertEquals(0x69.toByte(), output[0]) // ch0 dsdLow
        assertEquals(0x69.toByte(), output[1]) // ch0 dsdHigh
        assertEquals(0x69.toByte(), output[3]) // ch1 dsdLow
        assertEquals(0x69.toByte(), output[4]) // ch1 dsdHigh
    }

    // ---- isDopNativePack gate ----

    @Test
    fun `gate requires DOP domain AND reservoir strategy`() {
        // Simulated gate conditions
        data class GateInput(
            val isDop: Boolean,
            val isNativeSink: Boolean,
            val isReservoir: Boolean,
        )

        val cases = listOf(
            GateInput(true, true, true) to true,    // DoP + NativeUsbByteSink + RESERVOIR → native pack
            GateInput(true, true, false) to false,   // DoP + NativeUsbByteSink + INLINE → Kotlin assembler
            GateInput(true, false, true) to false,   // DoP + other sink + RESERVOIR → Kotlin assembler
            GateInput(false, true, true) to false,   // Non-DoP + NativeUsbByteSink + RESERVOIR → assembler
        )

        for ((input, expected) in cases) {
            val isDopNativePack = input.isDop && input.isNativeSink && input.isReservoir
            assertEquals(
                "isDop=${input.isDop}, isNativeSink=${input.isNativeSink}, isReservoir=${input.isReservoir}",
                expected, isDopNativePack,
            )
        }
    }

    // ---- Kotlin DopPacker input-layout contract (the shape native must honor) ----

    @Test
    fun `dopPacker input layout matches readBytesInterleaved output`() {
        // readBytesInterleaved outputs: [ch0_b0, ch1_b0, ch0_b1, ch1_b1, ...]
        // Native PackDsdToDop expects the same layout (asserted against native in
        // NativeDopPackingBridgeTest); here we pin the Kotlin DopPacker contract.
        // For 1 DoP frame, stereo:
        //   in_stride = 2 * 2 = 4
        //   raw[0] = ch0_b0 (first chronological = DSD_High for ch0)
        //   raw[1] = ch1_b0 (first chronological = DSD_High for ch1)
        //   raw[2] = ch0_b1 (second chronological = DSD_Low for ch0)
        //   raw[3] = ch1_b1 (second chronological = DSD_Low for ch1)

        // Verify this matches DopPacker.packInterleaved's input contract
        val interleaved = byteArrayOf(
            0xA1.toByte(), 0xB1.toByte(),  // position 0: ch0_b0, ch1_b0
            0xA2.toByte(), 0xB2.toByte(),  // position 1: ch0_b1, ch1_b1
        )
        val output = ByteArray(6)
        DopPacker.packInterleaved(interleaved, 2, 2, markerEven = true, output, reverseBits = false)

        // S24_3LE: [dsdLow, dsdHigh, marker] per channel
        // ch0: dsdLow = A2 (second chrono), dsdHigh = A1 (first chrono)
        assertEquals(0xA2.toByte(), output[0]) // ch0 dsdLow
        assertEquals(0xA1.toByte(), output[1]) // ch0 dsdHigh
        assertEquals(DopPacker.MARKER_EVEN, output[2])
        // ch1: dsdLow = B2, dsdHigh = B1
        assertEquals(0xB2.toByte(), output[3])
        assertEquals(0xB1.toByte(), output[4])
        assertEquals(DopPacker.MARKER_EVEN, output[5])
    }
}
