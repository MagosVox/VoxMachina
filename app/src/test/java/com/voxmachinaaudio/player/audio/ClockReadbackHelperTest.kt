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

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Tests for [ClockReadbackHelper.parseRateFromBuffer] — the LE byte parsing
 * extracted from the USB control transfer for testability without hardware.
 */
class ClockReadbackHelperTest {

    @Test
    fun `parse 48000 Hz from LE buffer`() {
        // 48000 = 0x0000BB80 → LE: [0x80, 0xBB, 0x00, 0x00]
        val data = byteArrayOf(0x80.toByte(), 0xBB.toByte(), 0x00, 0x00)
        assertEquals(48000, ClockReadbackHelper.parseRateFromBuffer(data))
    }

    @Test
    fun `parse 44100 Hz from LE buffer`() {
        // 44100 = 0x0000AC44 → LE: [0x44, 0xAC, 0x00, 0x00]
        val data = byteArrayOf(0x44, 0xAC.toByte(), 0x00, 0x00)
        assertEquals(44100, ClockReadbackHelper.parseRateFromBuffer(data))
    }

    @Test
    fun `parse 192000 Hz from LE buffer`() {
        // 192000 = 0x0002EE00 → LE: [0x00, 0xEE, 0x02, 0x00]
        val data = byteArrayOf(0x00, 0xEE.toByte(), 0x02, 0x00)
        assertEquals(192000, ClockReadbackHelper.parseRateFromBuffer(data))
    }

    @Test
    fun `parse 96000 Hz from LE buffer`() {
        // 96000 = 0x00017700 → LE: [0x00, 0x77, 0x01, 0x00]
        val data = byteArrayOf(0x00, 0x77, 0x01, 0x00)
        assertEquals(96000, ClockReadbackHelper.parseRateFromBuffer(data))
    }

    @Test
    fun `parse 384000 Hz from LE buffer`() {
        // 384000 = 0x0005DC00 → LE: [0x00, 0xDC, 0x05, 0x00]
        val data = byteArrayOf(0x00, 0xDC.toByte(), 0x05, 0x00)
        assertEquals(384000, ClockReadbackHelper.parseRateFromBuffer(data))
    }

    @Test
    fun `parse 768000 Hz from LE buffer`() {
        // 768000 = 0x000BB800 → LE: [0x00, 0xB8, 0x0B, 0x00]
        val data = byteArrayOf(0x00, 0xB8.toByte(), 0x0B, 0x00)
        assertEquals(768000, ClockReadbackHelper.parseRateFromBuffer(data))
    }

    @Test
    fun `parse 1536000 Hz from LE buffer`() {
        // 1536000 = 0x00177000 → LE: [0x00, 0x70, 0x17, 0x00]
        val data = byteArrayOf(0x00, 0x70, 0x17, 0x00)
        assertEquals(1536000, ClockReadbackHelper.parseRateFromBuffer(data))
    }

    @Test
    fun `parse all-zero buffer returns 0`() {
        val data = byteArrayOf(0x00, 0x00, 0x00, 0x00)
        assertEquals(0, ClockReadbackHelper.parseRateFromBuffer(data))
    }

    @Test
    fun `parse all-FF buffer returns -1 (sign bit set)`() {
        // 0xFFFFFFFF in signed 32-bit = -1
        val data = byteArrayOf(0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte())
        assertEquals(-1, ClockReadbackHelper.parseRateFromBuffer(data))
    }
}
