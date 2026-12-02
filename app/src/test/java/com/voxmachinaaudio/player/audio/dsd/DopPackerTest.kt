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
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * DoP packing correctness tests.
 *
 * Verifies marker byte alternation, DSD data placement in S24_3LE format,
 * carrier rate computation, and multi-channel interleaving.
 *
 * Gate 2 deliverable.
 */
class DopPackerTest {

    // ---- Carrier rate ----

    @Test
    fun `carrierRateHz -- DSD64 yields 176400`() {
        assertEquals(176400, DopPacker.carrierRateHz(2_822_400L))
    }

    @Test
    fun `carrierRateHz -- DSD128 yields 352800`() {
        assertEquals(352800, DopPacker.carrierRateHz(5_644_800L))
    }

    @Test
    fun `carrierRateHz -- DSD256 yields 705600`() {
        assertEquals(705600, DopPacker.carrierRateHz(11_289_600L))
    }

    // ---- Marker alternation ----

    @Test
    fun `pack -- markers alternate starting from EVEN`() {
        // 4 DSD bytes per channel → 2 DoP frames, mono
        val dsd = byteArrayOf(0x11, 0x22, 0x33, 0x44)
        val output = ByteArray(2 * 3)  // 2 frames × 3 bytes

        DopPacker.pack(dsd, 4, 1, markerEven = true, output)

        // Frame 0: marker = 0x05 (EVEN)
        assertEquals(DopPacker.MARKER_EVEN, output[2])  // MSB = marker
        // Frame 1: marker = 0xFA (ODD)
        assertEquals(DopPacker.MARKER_ODD, output[5])
    }

    @Test
    fun `pack -- markers alternate starting from ODD`() {
        val dsd = byteArrayOf(0x11, 0x22, 0x33, 0x44)
        val output = ByteArray(2 * 3)

        DopPacker.pack(dsd, 4, 1, markerEven = false, output)

        assertEquals(DopPacker.MARKER_ODD, output[2])  // Frame 0: ODD
        assertEquals(DopPacker.MARKER_EVEN, output[5])  // Frame 1: EVEN
    }

    // ---- DSD data placement (S24_3LE) ----

    @Test
    fun `pack -- DSD bytes placed correctly in S24_3LE`() {
        // 2 DSD bytes → 1 DoP frame, mono
        // DSD data: high=0xAB, low=0xCD
        val dsd = byteArrayOf(0xAB.toByte(), 0xCD.toByte())
        val output = ByteArray(3)

        DopPacker.pack(dsd, 2, 1, markerEven = true, output)

        // S24_3LE: [LSB, mid, MSB] = [dsdLow, dsdHigh, marker]
        assertEquals(0xCD.toByte(), output[0])  // LSB = dsdLow
        assertEquals(0xAB.toByte(), output[1])  // mid = dsdHigh
        assertEquals(DopPacker.MARKER_EVEN, output[2])  // MSB = marker
    }

    // ---- Multi-channel interleaving ----

    @Test
    fun `pack -- stereo interleaving correct`() {
        // 2 DSD bytes per channel, 2 channels = 1 DoP frame per channel
        // Channel 0: [0xA1, 0xA2], Channel 1: [0xB1, 0xB2]
        val dsd = byteArrayOf(0xA1.toByte(), 0xA2.toByte(), 0xB1.toByte(), 0xB2.toByte())
        val output = ByteArray(2 * 3)  // 1 frame × 2 channels × 3 bytes

        DopPacker.pack(dsd, 2, 2, markerEven = true, output)

        // Frame 0, Channel 0: [dsdLow=0xA2, dsdHigh=0xA1, marker=0x05]
        assertEquals(0xA2.toByte(), output[0])
        assertEquals(0xA1.toByte(), output[1])
        assertEquals(DopPacker.MARKER_EVEN, output[2])

        // Frame 0, Channel 1: [dsdLow=0xB2, dsdHigh=0xB1, marker=0x05]
        assertEquals(0xB2.toByte(), output[3])
        assertEquals(0xB1.toByte(), output[4])
        assertEquals(DopPacker.MARKER_EVEN, output[5])
    }

    // ---- Frame count ----

    @Test
    fun `pack -- returns correct frame count`() {
        // 8 DSD bytes per channel → 4 DoP frames
        val dsd = ByteArray(8)
        val output = ByteArray(4 * 3)

        val frames = DopPacker.pack(dsd, 8, 1, markerEven = true, output)
        assertEquals(4, frames)
    }

    // ---- Marker state tracking ----

    @Test
    fun `packWithState -- even frame count preserves marker state`() {
        val dsd = ByteArray(8)  // 4 frames (even)
        val output = ByteArray(4 * 3)

        val (frames, nextEven) = DopPacker.packWithState(dsd, 8, 1, markerEven = true, output)
        assertEquals(4, frames)
        assertTrue("Even frame count should preserve marker state", nextEven)
    }

    @Test
    fun `packWithState -- odd frame count flips marker state`() {
        val dsd = ByteArray(6)  // 3 frames (odd)
        val output = ByteArray(3 * 3)

        val (frames, nextEven) = DopPacker.packWithState(dsd, 6, 1, markerEven = true, output)
        assertEquals(3, frames)
        assertTrue("Odd frame count should flip marker state", !nextEven)
    }

    // ---- Silence pattern ----

    @Test
    fun `DSD idle pattern 0x69 produces valid DoP silence`() {
        // DSD idle = 0x69 (01101001 = alternating-ish pattern)
        val silence = byteArrayOf(0x69, 0x69)
        val output = ByteArray(3)

        DopPacker.pack(silence, 2, 1, markerEven = true, output)

        // Should produce valid DoP frame with marker + idle data
        assertEquals(DopPacker.MARKER_EVEN, output[2])  // marker present
        assertEquals(0x69.toByte(), output[1])  // dsdHigh = idle
        assertEquals(0x69.toByte(), output[0])  // dsdLow = idle
    }
}
