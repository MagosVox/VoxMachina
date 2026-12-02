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

package com.voxmachinaaudio.player.audio.transform

import com.voxmachinaaudio.player.audio.source.PcmByteSource
import com.voxmachinaaudio.player.audio.source.SeekablePcmByteSource
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * Pure unit tests for [MonoToStereoByteSource].
 *
 * Covers: constructor guard, duplication law (16/24/32-bit), sequential reads,
 * partial reads, EOS propagation, seek passthrough, non-seekable upstream throw,
 * close propagation, and scratch buffer growth.
 *
 * No Android framework dependencies — pure JVM.
 *
 * Rite of the True Mirror §Scope #4.1 — byte-domain peer verification.
 */
class MonoToStereoByteSourceTest {

    // ---- Fake helpers -------------------------------------------------------

    private class FakeMonoByteSrc(
        override val sampleRateHz: Int = 44100,
        override val channelCount: Int = 1,
        override val bitDepth: Int = 16,
        override val bytesPerSample: Int = 2,
        override val bytesPerFrame: Int = 2,
        private val data: ByteArray = ByteArray(0),
    ) : PcmByteSource {
        var readPos = 0
        var closed = false
        override val isExhausted: Boolean get() = readPos >= data.size

        override fun readBytes(target: ByteArray, requestedFrames: Int): Int {
            if (isExhausted) return 0
            val available = (data.size - readPos) / bytesPerSample
            val actual = minOf(requestedFrames, available)
            if (actual == 0) return 0
            data.copyInto(target, 0, readPos, readPos + actual * bytesPerSample)
            readPos += actual * bytesPerSample
            return actual
        }

        override fun close() {
            closed = true
        }
    }

    private class FakeSeekableMonoByteSrc(
        override val bytesPerSample: Int = 2,
        private val data: ByteArray = ByteArray(0),
    ) : SeekablePcmByteSource {
        override val sampleRateHz = 44100
        override val channelCount = 1
        override val bitDepth = 16
        override val bytesPerFrame = bytesPerSample
        var seekTarget = -1L
        var closed = false
        private var readPos = 0
        override val isExhausted get() = readPos >= data.size

        override fun readBytes(target: ByteArray, requestedFrames: Int): Int {
            if (isExhausted) return 0
            val avail = (data.size - readPos) / bytesPerSample
            val actual = minOf(requestedFrames, avail)
            if (actual == 0) return 0
            data.copyInto(target, 0, readPos, readPos + actual * bytesPerSample)
            readPos += actual * bytesPerSample
            return actual
        }

        override fun seekTo(framePosition: Long) {
            seekTarget = framePosition
            readPos = (framePosition * bytesPerSample).toInt().coerceAtMost(data.size)
        }

        override fun close() {
            closed = true
        }
    }

    // ---- Constructor guard --------------------------------------------------

    @Test
    fun constructorRejectsNonMonoUpstream() {
        val stereoSrc = object : PcmByteSource {
            override val sampleRateHz = 44100
            override val channelCount = 2
            override val bitDepth = 16
            override val bytesPerSample = 2
            override val bytesPerFrame = 4
            override val isExhausted = false
            override fun readBytes(target: ByteArray, requestedFrames: Int) = 0
            override fun close() {}
        }
        try {
            MonoToStereoByteSource(stereoSrc)
            fail("Expected IllegalArgumentException for non-mono upstream")
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message?.contains("channelCount=2") == true)
        }
    }

    // ---- Property contracts -------------------------------------------------

    @Test
    fun channelCountIs2() {
        val src = MonoToStereoByteSource(FakeMonoByteSrc(bytesPerSample = 2))
        assertEquals(2, src.channelCount)
    }

    @Test
    fun bytesPerFrameIs2xBytesPerSample_16bit() {
        val src = MonoToStereoByteSource(FakeMonoByteSrc(bytesPerSample = 2))
        assertEquals(4, src.bytesPerFrame)
    }

    @Test
    fun bytesPerFrameIs2xBytesPerSample_24bit() {
        val src = MonoToStereoByteSource(FakeMonoByteSrc(bytesPerSample = 3))
        assertEquals(6, src.bytesPerFrame)
    }

    @Test
    fun bytesPerFrameIs2xBytesPerSample_32bit() {
        val src = MonoToStereoByteSource(FakeMonoByteSrc(bytesPerSample = 4))
        assertEquals(8, src.bytesPerFrame)
    }

    // ---- Duplication law — 16-bit -------------------------------------------

    @Test
    fun duplicationLaw_16bit_singleFrame() {
        // upstream: [0x01, 0x02]
        val data = byteArrayOf(0x01, 0x02)
        val upstream = FakeMonoByteSrc(bytesPerSample = 2, data = data)
        val src = MonoToStereoByteSource(upstream)
        val out = ByteArray(4)
        val frames = src.readBytes(out, 1)
        assertEquals(1, frames)
        // Expected: L=[0x01,0x02], R=[0x01,0x02]
        assertArrayEquals(byteArrayOf(0x01, 0x02, 0x01, 0x02), out)
    }

    @Test
    fun duplicationLaw_16bit_multiFrame() {
        // upstream: [0x01,0x02,  0x03,0x04,  0x05,0x06]
        val data = byteArrayOf(0x01, 0x02, 0x03, 0x04, 0x05, 0x06)
        val upstream = FakeMonoByteSrc(bytesPerSample = 2, data = data)
        val src = MonoToStereoByteSource(upstream)
        val out = ByteArray(12)
        val frames = src.readBytes(out, 3)
        assertEquals(3, frames)
        // Frame 0: L=[01,02] R=[01,02]
        // Frame 1: L=[03,04] R=[03,04]
        // Frame 2: L=[05,06] R=[05,06]
        val expected = byteArrayOf(
            0x01, 0x02, 0x01, 0x02,
            0x03, 0x04, 0x03, 0x04,
            0x05, 0x06, 0x05, 0x06,
        )
        assertArrayEquals(expected, out)
    }

    // ---- Duplication law — 24-bit -------------------------------------------

    @Test
    fun duplicationLaw_24bit_singleFrame() {
        val data = byteArrayOf(0x10, 0x20, 0x30)
        val upstream = FakeMonoByteSrc(bytesPerSample = 3, data = data)
        val src = MonoToStereoByteSource(upstream)
        val out = ByteArray(6)
        val frames = src.readBytes(out, 1)
        assertEquals(1, frames)
        assertArrayEquals(byteArrayOf(0x10, 0x20, 0x30, 0x10, 0x20, 0x30), out)
    }

    // ---- Duplication law — 32-bit -------------------------------------------

    @Test
    fun duplicationLaw_32bit_singleFrame() {
        val data = byteArrayOf(0x11, 0x22, 0x33, 0x44.toByte())
        val upstream = FakeMonoByteSrc(bytesPerSample = 4, data = data)
        val src = MonoToStereoByteSource(upstream)
        val out = ByteArray(8)
        val frames = src.readBytes(out, 1)
        assertEquals(1, frames)
        assertArrayEquals(byteArrayOf(0x11, 0x22, 0x33, 0x44.toByte(), 0x11, 0x22, 0x33, 0x44.toByte()), out)
    }

    // ---- Sequential reads ---------------------------------------------------

    @Test
    fun sequentialReadsProduceCorrectData() {
        // 4 mono frames; read 2 then 2
        val data = byteArrayOf(0x01, 0x02, 0x03, 0x04, 0x05, 0x06, 0x07, 0x08)
        val upstream = FakeMonoByteSrc(bytesPerSample = 2, data = data)
        val src = MonoToStereoByteSource(upstream)

        val out1 = ByteArray(8)
        assertEquals(2, src.readBytes(out1, 2))
        assertArrayEquals(byteArrayOf(0x01, 0x02, 0x01, 0x02, 0x03, 0x04, 0x03, 0x04), out1)

        val out2 = ByteArray(8)
        assertEquals(2, src.readBytes(out2, 2))
        assertArrayEquals(byteArrayOf(0x05, 0x06, 0x05, 0x06, 0x07, 0x08, 0x07, 0x08), out2)
    }

    // ---- Partial reads ------------------------------------------------------

    @Test
    fun partialRead_returnsActualFrames() {
        // Only 1 frame available, requesting 3
        val data = byteArrayOf(0xAA.toByte(), 0xBB.toByte())
        val upstream = FakeMonoByteSrc(bytesPerSample = 2, data = data)
        val src = MonoToStereoByteSource(upstream)
        val out = ByteArray(12)
        val frames = src.readBytes(out, 3)
        assertEquals(1, frames)
        // Only first 4 bytes meaningful — the rest are untouched zeros
        assertEquals(0xAA.toByte(), out[0])
        assertEquals(0xBB.toByte(), out[1])
        assertEquals(0xAA.toByte(), out[2])
        assertEquals(0xBB.toByte(), out[3])
    }

    // ---- EOS propagation ----------------------------------------------------

    @Test
    fun isExhaustedPropagatesFromUpstream() {
        val upstream = FakeMonoByteSrc(bytesPerSample = 2, data = ByteArray(0))
        val src = MonoToStereoByteSource(upstream)
        assertTrue(src.isExhausted)
    }

    @Test
    fun readBytes_exhaustedUpstream_returns0() {
        val upstream = FakeMonoByteSrc(bytesPerSample = 2, data = ByteArray(0))
        val src = MonoToStereoByteSource(upstream)
        val out = ByteArray(8)
        assertEquals(0, src.readBytes(out, 2))
    }

    // ---- Seek passthrough ---------------------------------------------------

    @Test
    fun seekTo_delegatesToUpstream() {
        val upstream = FakeSeekableMonoByteSrc(bytesPerSample = 2, data = ByteArray(20))
        val src = MonoToStereoByteSource(upstream)
        src.seekTo(5L)
        assertEquals(5L, upstream.seekTarget)
    }

    @Test
    fun seekTo_nonSeekableUpstream_throwsIllegalState() {
        val nonSeekable = FakeMonoByteSrc(bytesPerSample = 2, data = ByteArray(4))
        val src = MonoToStereoByteSource(nonSeekable)
        try {
            src.seekTo(0L)
            fail("Expected IllegalStateException for non-seekable upstream")
        } catch (e: IllegalStateException) {
            assertTrue(e.message?.contains("not SeekablePcmByteSource") == true)
        }
    }

    // ---- Close propagation --------------------------------------------------

    @Test
    fun closePropagatesUpstream() {
        val upstream = FakeMonoByteSrc(bytesPerSample = 2)
        val src = MonoToStereoByteSource(upstream)
        assertFalse(upstream.closed)
        src.close()
        assertTrue(upstream.closed)
    }

    // ---- Scratch buffer growth ----------------------------------------------

    @Test
    fun scratchBufferGrows_largerRequestSucceeds() {
        // First read small, then larger — scratch must grow
        val data = ByteArray(200) { it.toByte() }  // 100 mono 16-bit frames
        val upstream = FakeMonoByteSrc(bytesPerSample = 2, data = data)
        val src = MonoToStereoByteSource(upstream)

        // Read 2 frames first (scratch = 4 bytes)
        val small = ByteArray(8)
        assertEquals(2, src.readBytes(small, 2))

        // Read 10 frames (scratch must grow to 20 bytes)
        val large = ByteArray(40)
        assertEquals(10, src.readBytes(large, 10))

        // Spot-check frame 0 of the large read (was upstream frame 2)
        val frame2L = data[4]
        val frame2R = data[5]
        assertEquals(frame2L, large[0])
        assertEquals(frame2R, large[1])
        assertEquals(frame2L, large[2])
        assertEquals(frame2R, large[3])
    }
}
