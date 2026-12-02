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

package com.voxmachinaaudio.player.engine.tempered.listen

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** TA1: the test-side WAV reader and writer (G3c). TA3: float32 round trip bit-exact; integer PCM exact to its scale. */
class WavIoTest {

    private fun header(format: Int, channels: Int, rate: Int, bits: Int, data: ByteArray, extensible: Boolean = false): ByteArray {
        val fmtSize = if (extensible) 40 else 16
        val b = ByteBuffer.allocate(12 + 8 + fmtSize + 8 + data.size).order(ByteOrder.LITTLE_ENDIAN)
        b.put("RIFF".toByteArray()).putInt(b.capacity() - 8).put("WAVE".toByteArray())
        b.put("fmt ".toByteArray()).putInt(fmtSize)
        b.putShort((if (extensible) 0xFFFE else format).toShort()).putShort(channels.toShort()).putInt(rate)
            .putInt(rate * channels * bits / 8).putShort((channels * bits / 8).toShort()).putShort(bits.toShort())
        if (extensible) {
            b.putShort(22).putShort(bits.toShort()).putInt(3)
            b.putShort(format.toShort()).put(byteArrayOf(0, 0, 0, 0, 0x10, 0, 0x80.toByte(), 0, 0, 0xAA.toByte(), 0, 0x38, 0x9B.toByte(), 0x71))
        }
        b.put("data".toByteArray()).putInt(data.size).put(data)
        return b.array()
    }

    @Test
    fun `float32 write then read is bit-exact`() {
        val samples = floatArrayOf(0f, 1f, -1f, 0.123456789f, -3.4e-8f, 0.99999994f)
        val bytes = WavIo.toBytes(WavIo.Wav(96_000, 2, samples))
        val back = WavIo.parse(bytes)
        assertEquals(96_000, back.sampleRateHz)
        assertEquals(2, back.channels)
        assertEquals(3, back.frames)
        assertArrayEquals(samples, back.samples, 0f)
    }

    @Test
    fun `integer PCM 16 24 and 32 bit read to their exact scale`() {
        val d16 = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putShort(16384).putShort(-32768).putShort(0).putShort(32767).array()
        val w16 = WavIo.parse(header(1, 2, 44_100, 16, d16))
        assertArrayEquals(floatArrayOf(0.5f, -1f, 0f, 32767f / 32768f), w16.samples, 0f)

        val d24 = byteArrayOf(0, 0, 0x40, 0, 0, 0x80.toByte(), 0xFF.toByte(), 0xFF.toByte(), 0x7F, 1, 0, 0)
        val w24 = WavIo.parse(header(1, 1, 48_000, 24, d24))
        assertArrayEquals(floatArrayOf(0.5f, -1f, 8388607f / 8388608f, 1f / 8388608f), w24.samples, 0f)

        val d32 = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putInt(1 shl 30).putInt(Int.MIN_VALUE).array()
        val w32 = WavIo.parse(header(1, 1, 192_000, 32, d32))
        assertArrayEquals(floatArrayOf(0.5f, -1f), w32.samples, 0f)
    }

    @Test
    fun `WAVE_FORMAT_EXTENSIBLE reads as its sub-format, integer and float`() {
        val d24 = byteArrayOf(0, 0, 0x40, 0, 0, 0xC0.toByte())
        val ext24 = WavIo.parse(header(1, 2, 96_000, 24, d24, extensible = true))
        assertArrayEquals(floatArrayOf(0.5f, -0.5f), ext24.samples, 0f)

        val dF = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putFloat(0.25f).putFloat(-0.75f).array()
        val extF = WavIo.parse(header(3, 2, 48_000, 32, dF, extensible = true))
        assertArrayEquals(floatArrayOf(0.25f, -0.75f), extF.samples, 0f)
    }

    @Test
    fun `a data chunk longer than the file reads what is there, and an odd chunk before it is skipped`() {
        val plain = header(3, 1, 44_100, 32, ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putFloat(0.5f).putFloat(0.25f).array())
        // Insert a 3-byte (padded to 4) LIST chunk between fmt and data, and truncate the data by one float.
        val b = ByteBuffer.allocate(plain.size + 12).order(ByteOrder.LITTLE_ENDIAN)
        val at = 12 + 8 + 16
        b.put(plain, 0, at).put("LIST".toByteArray()).putInt(3).put(byteArrayOf(1, 2, 3, 0)).put(plain, at, plain.size - at)
        val cut = b.array().copyOf(b.capacity() - 4)
        val w = WavIo.parse(cut)
        assertArrayEquals(floatArrayOf(0.5f), w.samples, 0f)
    }
}
