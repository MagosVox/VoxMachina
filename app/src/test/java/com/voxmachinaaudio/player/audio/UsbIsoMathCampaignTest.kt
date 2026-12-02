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
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Tests for campaign-added UsbIsoMath functions:
 * - Chunk alignment (Voice of the Sacred Engine)
 * - Ceiling packet geometry (Hidden Constants Purification)
 * - Fallback probe rates
 * - Speed-class-aware packet rate
 */
class UsbIsoMathCampaignTest {

    // ---- Chunk alignment ----

    @Test
    fun `aligned chunk at 44100Hz high-speed produces 441 frames`() {
        val chunk = UsbIsoMath.alignedChunkFrames(44100, 8000)
        assertEquals("44100/8000 GCD=100, cycle=441/80, chunk=441", 441, chunk)
    }

    @Test
    fun `aligned chunk at 48000Hz high-speed produces 480 frames`() {
        val chunk = UsbIsoMath.alignedChunkFrames(48000, 8000)
        assertEquals("48000/8000 GCD=8000, cycle=6, base=480", 480, chunk)
    }

    @Test
    fun `aligned chunk at 96000Hz high-speed produces 960 frames`() {
        val chunk = UsbIsoMath.alignedChunkFrames(96000, 8000)
        assertEquals(960, chunk)
    }

    @Test
    fun `aligned chunk at 192000Hz high-speed produces 1920 frames`() {
        val chunk = UsbIsoMath.alignedChunkFrames(192000, 8000)
        assertEquals(1920, chunk)
    }

    @Test
    fun `aligned chunk at 88200Hz high-speed produces 882 frames`() {
        // 88200/8000 GCD=200, cycle=441/40
        val chunk = UsbIsoMath.alignedChunkFrames(88200, 8000)
        assertEquals(882, chunk)
    }

    @Test
    fun `aligned chunk at 44100Hz full-speed produces 441 frames`() {
        val chunk = UsbIsoMath.alignedChunkFrames(44100, 1000)
        assertEquals(441, chunk)
    }

    @Test
    fun `aligned chunk is always positive`() {
        for (rate in UsbIsoMath.FALLBACK_PROBE_RATES) {
            val chunk = UsbIsoMath.alignedChunkFrames(rate, 8000)
            assertTrue("Chunk for $rate Hz must be > 0, got $chunk", chunk > 0)
        }
    }

    // ---- Ceiling packet geometry ----

    @Test
    fun `max packet length at 44100Hz is ceiling, not floor`() {
        // 44100/8000 = 5.5125 → ceiling = 6 frames
        val maxLen = UsbIsoMath.maxPacketLengthBytes(44100, 8000, 6) // 2ch * 3 bytes = 6 bytes/frame
        assertEquals(6 * 6, maxLen) // 6 frames * 6 bytes/frame = 36
    }

    @Test
    fun `max packet length at 48000Hz equals nominal`() {
        // 48000/8000 = 6.0 → ceiling = floor = 6 frames
        val maxLen = UsbIsoMath.maxPacketLengthBytes(48000, 8000, 6)
        assertEquals(6 * 6, maxLen)
    }

    @Test
    fun `max packet length exceeds nominal for fractional rates`() {
        val nominal = UsbIsoMath.nominalPacketLengthBytes(44100, 8000, 6)
        val max = UsbIsoMath.maxPacketLengthBytes(44100, 8000, 6)
        assertTrue("Max ($max) must be >= nominal ($nominal) for fractional rates", max >= nominal)
    }

    // ---- Fallback probe rates ----

    @Test
    fun `fallback rates contain all 12 standard rates including ultra-high`() {
        val expected = listOf(
            44100, 48000, 88200, 96000, 176400, 192000,
            352800, 384000, 705600, 768000,
            1411200, 1536000,
        )
        assertEquals(expected, UsbIsoMath.FALLBACK_PROBE_RATES)
    }

    @Test
    fun `fallback rates have no duplicates`() {
        assertEquals(12, UsbIsoMath.FALLBACK_PROBE_RATES.size)
        assertEquals(UsbIsoMath.FALLBACK_PROBE_RATES.size, UsbIsoMath.FALLBACK_PROBE_RATES.toSet().size)
    }

    @Test
    fun `ultra-high probe rates produce clean aligned chunks`() {
        // 1411200 / 8000: GCD = 1600, cycle = 882, chunk = 14112 (exact 10ms)
        assertEquals(14112, UsbIsoMath.alignedChunkFrames(1411200, 8000))
        // 1536000 / 8000: GCD = 8000, cycle = 192, chunk = 15360 (exact 10ms)
        assertEquals(15360, UsbIsoMath.alignedChunkFrames(1536000, 8000))
    }

    @Test
    fun `ultra-high probe rates produce non-overflowing packet geometry`() {
        // Ceiling packet at 1411200 Hz stereo S32_LE (8 bytes/frame): 177 frames * 8 = 1416 bytes
        val maxPacket1411 = UsbIsoMath.maxPacketLengthBytes(1411200, 8000, 8)
        assertTrue("1411200 Hz max packet must be > 0", maxPacket1411 > 0)
        assertTrue("1411200 Hz max packet must be < 4096 (USB HS limit)", maxPacket1411 < 4096)
        // Ceiling packet at 1536000 Hz stereo S32_LE (8 bytes/frame): 192 frames * 8 = 1536 bytes
        val maxPacket1536 = UsbIsoMath.maxPacketLengthBytes(1536000, 8000, 8)
        assertTrue("1536000 Hz max packet must be > 0", maxPacket1536 > 0)
        assertTrue("1536000 Hz max packet must be < 4096 (USB HS limit)", maxPacket1536 < 4096)
    }

    // ---- Speed-class-aware packet rate ----

    @Test
    fun `high-speed bInterval=1 gives 8000 Hz`() {
        assertEquals(8000, UsbIsoMath.packetRateHz(1, UsbSpeedClass.HIGH))
    }

    @Test
    fun `high-speed bInterval=4 gives 1000 Hz`() {
        assertEquals(1000, UsbIsoMath.packetRateHz(4, UsbSpeedClass.HIGH))
    }

    @Test
    fun `full-speed bInterval=1 gives 1000 Hz`() {
        assertEquals(1000, UsbIsoMath.packetRateHz(1, UsbSpeedClass.FULL))
    }

    @Test
    fun `SUPER uses same formula as HIGH`() {
        for (interval in 1..4) {
            assertEquals(
                "SUPER must match HIGH for bInterval=$interval",
                UsbIsoMath.packetRateHz(interval, UsbSpeedClass.HIGH),
                UsbIsoMath.packetRateHz(interval, UsbSpeedClass.SUPER),
            )
        }
    }
}
