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

import com.voxmachinaaudio.player.audio.source.PcmByteBuffer
import com.voxmachinaaudio.player.audio.wavpack.WavpackDecodingDsdByteSource
import com.voxmachinaaudio.player.audio.wavpack.WavpackDsdBridgeApi
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * Rite of the Unfolded Descent, G2-A: the cross-reader PLANAR STRIDE CONTRACT of [DsdByteReader.readBytes]. Every reader of DSD bytes
 * lays a read out as `[ch0 n bytes][ch1 n bytes]...` where `n` is the RETURNED count, so the one consumer ([DsdToPcmSource], which decodes
 * channel `c` at `c * n`) is right for every return, full or short. The WavPack and DST readers once laid the final short read out at the
 * REQUESTED stride (4096) while returning n < 4096, so every channel after the first was decimated from the wrong bytes (Scrutator G2 P1(b)).
 *
 * One stream of 6_000 bytes per channel (three channels, so a channel above the second is exercised) is read in 4_096-byte requests from
 * each reader kind: the reads are 4_096 and 1_904, then 0. The same driver checks every reader, and a reader that lays the short read out
 * at the requested stride is proven to FAIL the driver (the planted-defect positive control).
 *
 * MIRROR: `heretical/dsd/DsdByteReaderStrideContractTest.kt` (the Swappable arm is engine-only: the heretical lane has no swappable reader).
 * Each test carries TA1 (the mechanical assertion), TA2 (what a listener loses), TA3 (the invariant it binds).
 */
class DsdByteReaderStrideContractTest {

    private val channels = 3
    private val total = 6_000
    private val request = 4_096

    /** The stream: byte `i` of channel `c`. */
    private fun streamByte(c: Int, i: Int): Byte = ((i * 13 + c * 71 + 3) and 0xFF).toByte()

    private fun info(compression: String) = DsdStreamInfo(
        sampleRateHz = 2_822_400L,
        channelCount = channels,
        sampleCountPerChannel = total * 8L,
        dsdRate = DsdRate.DSD64,
        durationMs = 1_000L,
        blockSizePerChannel = if (compression == "DST ") 0 else 4096,
        dataOffset = 0L,
        dataSize = total.toLong() * channels,
        compressionType = compression,
    )

    /** Emission cycles of 4_096 then 1_904 bytes per channel, tail poisoned with 0xEE, then EOF. */
    private class CycleScript(private val channels: Int, private val total: Int) {
        private var pos = 0
        fun next(outBuf: ByteArray, streamByte: (Int, Int) -> Byte): Int {
            if (pos >= total) return 0
            val valid = minOf(4096, total - pos)
            outBuf.fill(0xEE.toByte())
            for (c in 0 until channels) for (i in 0 until valid) outBuf[c * 4096 + i] = streamByte(c, pos + i)
            pos += valid
            return valid
        }
    }

    private fun wavpackReader(): DsdByteReader {
        val script = CycleScript(channels, total)
        val bridge = object : WavpackDsdBridgeApi {
            override fun readEmissionCycle(handle: Long, outBuf: ByteArray): Int = script.next(outBuf, ::streamByte)
            override fun seekTo(handle: Long, dsdByteOffsetPerChannel: Long): Long = dsdByteOffsetPerChannel
            override fun close(handle: Long) {}
            override fun lastError(handle: Long): String = ""
            override fun channels(handle: Long): Int = channels
        }
        return WavpackDecodingDsdByteSource(1L, info("WVDSD"), bridge)
    }

    private fun dstReader(): DsdByteReader {
        val script = CycleScript(channels, total)
        val bridge = object : DstBridgeApi {
            override fun readEmissionCycle(handle: Long, outBuf: ByteArray): Int = script.next(outBuf, ::streamByte)
            override fun seekTo(handle: Long, dsdByteOffsetPerChannel: Long): Long = dsdByteOffsetPerChannel
            override fun cancel(handle: Long) {}
            override fun close(handle: Long) {}
            override fun lastError(handle: Long): String = ""
            override fun channels(handle: Long): Int = channels
            override fun dsdBitRateHz(handle: Long): Long = 2_822_400L
        }
        return DstDecodingDsdByteSource(1L, info("DST "), bridge)
    }

    private fun bufferedReader(): DsdByteReader {
        val buffer = PcmByteBuffer(bytesPerFrame = channels, capacityFrames = total)
        val interleaved = ByteArray(total * channels)
        for (i in 0 until total) for (c in 0 until channels) interleaved[i * channels + c] = streamByte(c, i)
        buffer.write(interleaved, 0, total)
        buffer.signalEndOfStream()
        return BufferedDsdByteReader(channelCount = channels, dsdRateHz = 2_822_400L, dsdRate = DsdRate.DSD64, buffer = buffer)
    }

    /** A reader that returns a short read but lays the planes out at the REQUESTED stride: the very defect the contract forbids. */
    private fun requestedStrideReader(): DsdByteReader = object : DsdByteReader {
        private var pos = 0
        override val channelCount = channels
        override val dsdRateHz = 2_822_400L
        override val dsdRate: DsdRate? = DsdRate.DSD64
        override val isSeekable = false
        override val isExhausted get() = pos >= total
        override fun readBytes(output: ByteArray, bytesPerChannel: Int): Int {
            val n = minOf(bytesPerChannel, total - pos)
            for (c in 0 until channels) for (i in 0 until n) output[c * bytesPerChannel + i] = streamByte(c, pos + i)   // WRONG stride for n < request
            pos += n
            return n
        }
        override fun seekTo(dsdByteOffsetPerChannel: Long) = 0L
        override fun close() {}
    }

    /** The driver: every read's planes are at stride = the returned count and equal the stream's slice; the reads total the stream; the last is short; then 0. */
    private fun assertStrideContract(name: String, reader: DsdByteReader) {
        var pos = 0
        val reads = ArrayList<Int>()
        while (true) {
            val out = ByteArray(request * channels) { 0x5A }
            val n = reader.readBytes(out, request)
            if (n == 0) break
            reads.add(n)
            assertTrue("$name: too many reads", reads.size <= 4)
            for (c in 0 until channels) for (i in 0 until n) {
                assertEquals("$name read#${reads.size} (n=$n) ch$c byte $i", streamByte(c, pos + i), out[c * n + i])
            }
            pos += n
        }
        assertEquals("$name: bytes per channel delivered", total, pos)
        assertEquals("$name: the reads", listOf(4_096, 1_904), reads)
        assertTrue("$name: exhausted after the zero read", reader.isExhausted)
    }

    // TA1: reads the 3-channel, 6_000-byte stream from the WavPack reader (fake bridge cycles of 4096 then 1904, stale tail poisoned) in 4096-byte requests; asserts the reads are 4096 and 1904,
    //      each laid out at stride = its returned count and equal to the stream, then 0.
    // TA2: a WavPack-DSD track plays its last fraction of a second on the right channels: the final read no longer feeds channels 1 and up from the wrong bytes (a burst of noise at the end of every track).
    // TA3: Rite of the Unfolded Descent G2-A "WavPack/DST short-final-read stride cure" and the DsdByteReader planar-stride contract; Scrutator G2 P1(b).
    @Test
    fun `WavPack reader honours the planar stride contract on a short final read`() = assertStrideContract("wavpack", wavpackReader())

    // TA1: the same driver on the DST reader (same cycle script).
    // TA2: a DST track's final read is decoded per channel correctly (no noise burst on the last block).
    // TA3: same as the WavPack arm; Crusade of the DST-Compressed Source G4 (byte-layout handoff).
    @Test
    fun `DST reader honours the planar stride contract on a short final read`() = assertStrideContract("dst", dstReader())

    // TA1: the same driver on the ring-buffer reader (BufferedDsdByteReader over an interleaved PcmByteBuffer that signals end of stream after 6000 frames).
    // TA2: buffered DSD playback (the prewarmed and modulated paths) has the same correct tail as the direct readers.
    // TA3: the DsdByteReader planar-stride contract; BufferedDsdPipelineTest 'short read' (existing pin, now generalised to three channels).
    @Test
    fun `buffered reader honours the planar stride contract on a short final read`() = assertStrideContract("buffered", bufferedReader())

    // TA1: wraps each of the three readers in SwappableDsdByteSource (the production chain's holder) and runs the driver: the wrapper must neither re-stride nor re-count a short read.
    // TA2: the queue's gapless swap wrapper, which sits between every DSD reader and the decimator in production, passes the tail through unaltered.
    // TA3: the DsdByteReader planar-stride contract; SwappableDsdByteSource.readBytes delegation (queue.TR6 drain-swap path).
    @Test
    fun `the swappable wrapper preserves the planar stride contract for every reader kind`() {
        assertStrideContract("swappable(wavpack)", SwappableDsdByteSource(wavpackReader()))
        assertStrideContract("swappable(dst)", SwappableDsdByteSource(dstReader()))
        assertStrideContract("swappable(buffered)", SwappableDsdByteSource(bufferedReader()))
    }

    // TA1: POSITIVE CONTROL: the driver is applied to a reader that lays its short final read out at the requested stride; asserts the driver FAILS it (an AssertionError naming the wrong byte).
    // TA2: proves the four tests above can fail on the very defect they exist for, so a green run is evidence and not a blind comparison.
    // TA3: attestation.TA1 witness sensitivity; the PositiveControl_ precedent (ResamplerBridgeExportsTest).
    @Test
    fun `the contract driver fails a reader that strides a short read at the requested count`() {
        try {
            assertStrideContract("planted", requestedStrideReader())
            fail("the driver accepted a requested-stride short read")
        } catch (e: AssertionError) {
            assertTrue("failed for the right reason: ${e.message}", (e.message ?: "").contains("planted"))
        }
    }
}
