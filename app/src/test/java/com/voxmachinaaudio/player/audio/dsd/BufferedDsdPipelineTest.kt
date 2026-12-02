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
import com.voxmachinaaudio.player.audio.source.PcmIngressResult
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Tests for the buffered DSD ingress pipeline.
 *
 * Covers BufferedDsdByteReader (interleave/de-interleave round-trip),
 * BufferedDsdByteSourcePipeline (producer thread + seek coordination),
 * and integration with PcmByteBuffer.
 */
class BufferedDsdPipelineTest {

    // ---- BufferedDsdByteReader: round-trip data integrity ----

    @Test
    fun `round-trip stereo -- interleave and de-interleave preserves identity`() {
        val channelCount = 2
        val buffer = PcmByteBuffer(bytesPerFrame = channelCount, capacityFrames = 100)

        val reader = BufferedDsdByteReader(
            channelCount = channelCount,
            dsdRateHz = 2_822_400L,
            dsdRate = DsdRate.DSD64,
            buffer = buffer,
        )

        // Write interleaved data: [ch0_b0, ch1_b0, ch0_b1, ch1_b1, ch0_b2, ch1_b2]
        val interleaved = byteArrayOf(0x11, 0xAA.toByte(), 0x22, 0xBB.toByte(), 0x33, 0xCC.toByte())
        buffer.write(interleaved, 0, 3)  // 3 frames of 2 bytes

        // Read de-interleaved: [ch0: 11 22 33][ch1: AA BB CC]
        val output = ByteArray(6)
        val actualBytesPerCh = reader.readBytes(output, 3)
        assertEquals(3, actualBytesPerCh)

        // ch0 at offset 0: 0x11, 0x22, 0x33
        assertEquals(0x11.toByte(), output[0])
        assertEquals(0x22.toByte(), output[1])
        assertEquals(0x33.toByte(), output[2])
        // ch1 at offset 3: 0xAA, 0xBB, 0xCC
        assertEquals(0xAA.toByte(), output[3])
        assertEquals(0xBB.toByte(), output[4])
        assertEquals(0xCC.toByte(), output[5])
    }

    @Test
    fun `round-trip mono -- single channel passthrough`() {
        val channelCount = 1
        val buffer = PcmByteBuffer(bytesPerFrame = channelCount, capacityFrames = 100)

        val reader = BufferedDsdByteReader(
            channelCount = channelCount,
            dsdRateHz = 2_822_400L,
            dsdRate = DsdRate.DSD64,
            buffer = buffer,
        )

        val data = byteArrayOf(0x11, 0x22, 0x33, 0x44)
        buffer.write(data, 0, 4)  // 4 frames of 1 byte

        val output = ByteArray(4)
        val actual = reader.readBytes(output, 4)
        assertEquals(4, actual)
        assertArrayEquals(data, output)
    }

    // ---- Short read ----

    @Test
    fun `short read -- returns available frames without corruption`() {
        val channelCount = 2
        val buffer = PcmByteBuffer(bytesPerFrame = channelCount, capacityFrames = 100)

        val reader = BufferedDsdByteReader(
            channelCount = channelCount,
            dsdRateHz = 2_822_400L,
            dsdRate = DsdRate.DSD64,
            buffer = buffer,
        )

        // Write only 2 frames
        val interleaved = byteArrayOf(0x11, 0xAA.toByte(), 0x22, 0xBB.toByte())
        buffer.write(interleaved, 0, 2)

        // Request 10, get 2
        val output = ByteArray(20)
        val actual = reader.readBytes(output, 10)
        assertEquals(2, actual)

        // De-interleaved: ch0=[0x11, 0x22], ch1=[0xAA, 0xBB]
        assertEquals(0x11.toByte(), output[0])
        assertEquals(0x22.toByte(), output[1])
        assertEquals(0xAA.toByte(), output[2])
        assertEquals(0xBB.toByte(), output[3])
    }

    // ---- EOS propagation (H4 law) ----

    @Test
    fun `EOS -- only when buffer drained AND EOS signalled`() {
        val channelCount = 2
        val buffer = PcmByteBuffer(bytesPerFrame = channelCount, capacityFrames = 100)

        val reader = BufferedDsdByteReader(
            channelCount = channelCount,
            dsdRateHz = 2_822_400L,
            dsdRate = DsdRate.DSD64,
            buffer = buffer,
        )

        val interleaved = byteArrayOf(0x11, 0x22, 0x33, 0x44)
        buffer.write(interleaved, 0, 2)
        buffer.signalEndOfStream()

        // EOS signalled but data still available — not exhausted
        assertFalse(reader.isExhausted)

        // Drain the data
        val output = ByteArray(4)
        val actual = reader.readBytes(output, 2)
        assertEquals(2, actual)

        // Now exhausted: EOS + drained
        assertTrue(reader.isExhausted)

        // Subsequent read returns 0
        assertEquals(0, reader.readBytes(output, 2))
    }

    // ---- Seek resets EOS ----

    @Test
    fun `seek resets EOS -- consumer can read new data after seek`() {
        val channelCount = 2
        val buffer = PcmByteBuffer(bytesPerFrame = channelCount, capacityFrames = 100)

        val reader = BufferedDsdByteReader(
            channelCount = channelCount,
            dsdRateHz = 2_822_400L,
            dsdRate = DsdRate.DSD64,
            buffer = buffer,
        )

        // Fill and signal EOS
        val data = byteArrayOf(0x11, 0x22)
        buffer.write(data, 0, 1)
        buffer.signalEndOfStream()

        // Drain
        val output = ByteArray(2)
        reader.readBytes(output, 1)
        assertTrue(reader.isExhausted)

        // Simulate seek: resetForSeek clears EOS
        buffer.resetForSeek()
        assertFalse(reader.isExhausted)

        // Write new data after reset
        val newData = byteArrayOf(0x55, 0x66)
        buffer.write(newData, 0, 1)

        // Read succeeds
        val actual = reader.readBytes(output, 1)
        assertEquals(1, actual)
        assertEquals(0x55.toByte(), output[0])
        assertEquals(0x66.toByte(), output[1])
    }

    // ---- Backpressure ----

    @Test
    fun `backpressure -- full buffer returns BufferFull`() {
        val channelCount = 2
        val buffer = PcmByteBuffer(bytesPerFrame = channelCount, capacityFrames = 4)

        // Fill to capacity
        val data = ByteArray(8) { it.toByte() }
        val r1 = buffer.write(data, 0, 4)
        assertTrue(r1 is PcmIngressResult.Wrote)
        assertEquals(4, (r1 as PcmIngressResult.Wrote).frames)

        // Buffer full — cannot write more
        val r2 = buffer.write(data, 0, 1)
        assertTrue(r2 is PcmIngressResult.BufferFull)
    }

    // ---- Pipeline end-to-end: producer interleaves, consumer de-interleaves ----

    @Test
    fun `pipeline end-to-end -- producer fills, consumer reads correct de-interleaved data`() {
        // Create a fake DsdByteSource that returns known de-interleaved data
        val channelCount = 2
        val ch0Data = byteArrayOf(0x11, 0x22, 0x33, 0x44)
        val ch1Data = byteArrayOf(0xAA.toByte(), 0xBB.toByte(), 0xCC.toByte(), 0xDD.toByte())

        // DsdByteReader output layout: [ch0_4bytes][ch1_4bytes]
        val sourceData = ch0Data + ch1Data

        val fakeSource = object : DsdByteReader {
            override val channelCount = channelCount
            override val dsdRateHz = 2_822_400L
            override val dsdRate = DsdRate.DSD64
            override val isSeekable = false
            private var read = false
            override val isExhausted get() = read
            override fun readBytes(output: ByteArray, bytesPerChannel: Int): Int {
                if (read) return 0
                read = true
                val bpc = minOf(bytesPerChannel, 4)
                System.arraycopy(sourceData, 0, output, 0, bpc)       // ch0
                System.arraycopy(sourceData, 4, output, bpc, bpc)     // ch1
                return bpc
            }
            override fun seekTo(dsdByteOffsetPerChannel: Long) = 0L
            override fun close() {}
        }

        val pipeline = BufferedDsdByteSourcePipeline.wrap(
            upstream = fakeSource,
            channelCount = channelCount,
            dsdRateHz = 2_822_400L,
            dsdRate = DsdRate.DSD64,
            bufferCapacityFrames = 1000,
            minReadyFrames = 1,
        )
        pipeline.producerThread.start()
        pipeline.readyLatch.await(2, java.util.concurrent.TimeUnit.SECONDS)

        val output = ByteArray(8)
        val actual = pipeline.source.readBytes(output, 4)
        assertEquals(4, actual)

        // Verify de-interleaved: ch0=[11 22 33 44] ch1=[AA BB CC DD]
        assertEquals(0x11.toByte(), output[0])
        assertEquals(0x22.toByte(), output[1])
        assertEquals(0x33.toByte(), output[2])
        assertEquals(0x44.toByte(), output[3])
        assertEquals(0xAA.toByte(), output[4])
        assertEquals(0xBB.toByte(), output[5])
        assertEquals(0xCC.toByte(), output[6])
        assertEquals(0xDD.toByte(), output[7])

        pipeline.requestStop()
    }

    // ---- Seek: no post-seek data loss from pacing-side clearExhaustion ----

    @Test
    fun `seek does not lose post-seek data written before clearBufferEos`() {
        // Regression: the old PacedStreamingSession seek path called
        // dopReader.clearBufferEos() (→ buffer.resetForSeek()) after the seek latch
        // returned. The producer had already called buffer.resetForSeek() before
        // counting down the latch and may have written fresh post-seek data by the
        // time the pacing thread ran. The second resetForSeek discarded that data.
        // With the fix, clearExhaustion() is a no-op on both assemblers. This test
        // verifies that the pacing-side call (clearExhaustion on DopPayloadAssembler)
        // does not discard data already written by the producer into the ring buffer.
        val channelCount = 2
        val buffer = PcmByteBuffer(bytesPerFrame = channelCount, capacityFrames = 200)

        val reader = BufferedDsdByteReader(
            channelCount = channelCount,
            dsdRateHz = 2_822_400L,
            dsdRate = DsdRate.DSD64,
            buffer = buffer,
        )

        val assembler = DopPayloadAssembler(
            dsdSource = reader,
            channelCount = channelCount,
            framesPerChunk = 16,
        )

        // Producer calls buffer.resetForSeek() then writes post-seek data.
        buffer.resetForSeek()
        val postSeekData = ByteArray(channelCount * 50) { it.toByte() }
        buffer.write(postSeekData, 0, 50)

        // Pacing thread calls clearExhaustion() — must be a no-op.
        assembler.clearExhaustion()

        // Post-seek data must still be present in the ring buffer.
        assertTrue("ring buffer must retain post-seek data after clearExhaustion",
            buffer.availableFrames > 0)
    }

    // ---- Rite of the Released Producer: Half A regression (graceful-stop EOS contract) ----

    /**
     * Half A regression — DSD byte primitive.
     *
     * Wraps a non-exhausting (infinite) upstream, starts the producer, calls
     * stopAndJoin(), then asserts that pipeline.source.isExhausted is true.
     *
     * The defect was: the producer's finally block did not call
     * buffer.signalEndOfStream(), so isExhausted stayed false after graceful
     * stop. The pacing loop would then stall for ≤5s waiting for data that
     * would never arrive, instead of completing cleanly.
     */
    @Test
    fun `graceful-stop signals EOS -- isExhausted true after stopAndJoin`() {
        val channelCount = 2
        val infiniteSource = object : DsdByteReader {
            override val channelCount = channelCount
            override val dsdRateHz = 2_822_400L
            override val dsdRate = DsdRate.DSD64
            override val isSeekable = false
            override val isExhausted = false
            override fun readBytes(output: ByteArray, bytesPerChannel: Int): Int {
                // Return constant data forever — never signals exhaustion.
                for (ch in 0 until channelCount) {
                    for (i in 0 until bytesPerChannel) {
                        output[ch * bytesPerChannel + i] = 0x69.toByte()
                    }
                }
                return bytesPerChannel
            }
            override fun seekTo(dsdByteOffsetPerChannel: Long) = 0L
            override fun close() {}
        }

        val pipeline = BufferedDsdByteSourcePipeline.wrap(
            upstream = infiniteSource,
            channelCount = channelCount,
            dsdRateHz = 2_822_400L,
            dsdRate = DsdRate.DSD64,
            bufferCapacityFrames = 200,
            minReadyFrames = 10,
        )
        pipeline.producerThread.start()
        pipeline.readyLatch.await(2, java.util.concurrent.TimeUnit.SECONDS)

        pipeline.stopAndJoin(timeoutMs = 1000)

        // Drain the ring buffer so isExhausted can reach true.
        val drain = ByteArray(channelCount * 1024)
        var attempts = 0
        while (!pipeline.source.isExhausted && attempts++ < 200) {
            pipeline.source.readBytes(drain, 1024)
            Thread.sleep(1)
        }
        assertTrue(
            "pipeline.source.isExhausted must be true after stopAndJoin — Half A EOS contract",
            pipeline.source.isExhausted,
        )
    }

    // ---- Rite of the Released Producer: FIX 1 regression (consumer-closed orphan spin) ----

    /**
     * FIX 1 regression — DSD byte primitive: consumer-closed exits producer.
     *
     * Starts the producer on a non-exhausting upstream, then closes the
     * consumer ring buffer (simulating cancelPendingSwap / stale-gen discard).
     * Asserts:
     *   1. The producer thread terminates within a bounded wait.
     *   2. The upstream's close() was called (native handle released).
     *
     * The defect was: PcmIngressResult.Closed broke only the inner write loop;
     * the outer while(!stopFlag) loop continued, causing the producer to spin
     * decoding the entire track into a closed buffer at priority -18, then park
     * holding the native handle (orphan leak).
     */
    @Test
    fun `consumer-closed exits producer -- no orphan spin`() {
        val channelCount = 2
        var upstreamCloseCalled = false

        val infiniteSource = object : DsdByteReader {
            override val channelCount = channelCount
            override val dsdRateHz = 2_822_400L
            override val dsdRate = DsdRate.DSD64
            override val isSeekable = false
            override val isExhausted = false
            override fun readBytes(output: ByteArray, bytesPerChannel: Int): Int {
                for (ch in 0 until channelCount) {
                    for (i in 0 until bytesPerChannel) {
                        output[ch * bytesPerChannel + i] = 0x55.toByte()
                    }
                }
                return bytesPerChannel
            }
            override fun seekTo(dsdByteOffsetPerChannel: Long) = 0L
            override fun close() { upstreamCloseCalled = true }
        }

        val pipeline = BufferedDsdByteSourcePipeline.wrap(
            upstream = infiniteSource,
            channelCount = channelCount,
            dsdRateHz = 2_822_400L,
            dsdRate = DsdRate.DSD64,
            bufferCapacityFrames = 200,
            minReadyFrames = 10,
        )
        pipeline.producerThread.start()
        pipeline.readyLatch.await(2, java.util.concurrent.TimeUnit.SECONDS)

        // Close the consumer ring buffer — simulates cancelPendingSwap closing
        // the reader, or SwappableDsdByteSource.tryCommitPending src.close().
        pipeline.buffer.close()

        // Producer must exit within 2s — it should observe Closed on the next
        // buffer.write() call and set consumerClosed=true, exiting the outer loop.
        pipeline.producerThread.join(2000)

        assertFalse(
            "Producer thread must not be alive after consumer buffer closed",
            pipeline.producerThread.isAlive,
        )
        assertTrue(
            "upstream.close() must have been called (native handle released)",
            upstreamCloseCalled,
        )
    }

    /**
     * FIX 1 regression — post-EOS park arm: consumer-closed releases a PARKED producer.
     *
     * Covers the short-track staging scenario: a staged track whose whole stream
     * fits in the ring buffer. Its producer reaches the post-EOS park during the
     * staging window; a cancelled/superseded swap then closes the buffer. The
     * write-path Closed branch cannot fire (there is no write in the park), so the
     * park's `!buffer.isClosed` guard + `consumerClosed = true` must release it.
     *
     * Asserts the parked producer exits and upstream.close() runs (handle released).
     */
    @Test
    fun `consumer-closed releases parked producer -- post-EOS park arm`() {
        val channelCount = 2
        var upstreamCloseCalled = false
        val reachedEos = java.util.concurrent.atomic.AtomicBoolean(false)

        // Finite source: emits a small budget that fits the ring buffer, then
        // exhausts — driving the producer into the post-EOS park.
        val finiteSource = object : DsdByteReader {
            private var framesLeft = 40
            override val channelCount = channelCount
            override val dsdRateHz = 2_822_400L
            override val dsdRate = DsdRate.DSD64
            override val isSeekable = false
            override val isExhausted get() = framesLeft <= 0
            override fun readBytes(output: ByteArray, bytesPerChannel: Int): Int {
                if (framesLeft <= 0) { reachedEos.set(true); return 0 }
                val n = minOf(bytesPerChannel, framesLeft)
                for (ch in 0 until channelCount) {
                    for (i in 0 until n) output[ch * n + i] = 0x33.toByte()
                }
                framesLeft -= n
                return n
            }
            override fun seekTo(dsdByteOffsetPerChannel: Long) = 0L
            override fun close() { upstreamCloseCalled = true }
        }

        val pipeline = BufferedDsdByteSourcePipeline.wrap(
            upstream = finiteSource,
            channelCount = channelCount,
            dsdRateHz = 2_822_400L,
            dsdRate = DsdRate.DSD64,
            bufferCapacityFrames = 200,
            minReadyFrames = 10,
        )
        pipeline.producerThread.start()

        // Wait until the producer has drained the finite source and entered the
        // post-EOS park (it returns 0 with isExhausted=true → parks).
        var spins = 0
        while (!reachedEos.get() && spins++ < 200) Thread.sleep(5)
        assertTrue("Producer must reach EOS and park before close", reachedEos.get())
        Thread.sleep(50) // ensure it is inside the 50ms park sleep loop

        // Close the consumer ring buffer — the parked producer must observe
        // buffer.isClosed and exit (the write-path Closed branch cannot fire here).
        pipeline.buffer.close()

        pipeline.producerThread.join(2000)
        assertFalse(
            "Parked producer must not be alive after consumer buffer closed",
            pipeline.producerThread.isAlive,
        )
        assertTrue(
            "upstream.close() must have been called from the post-EOS park exit path",
            upstreamCloseCalled,
        )
    }

    // ---- Backpressure seek-break ----

    @Test
    fun `backpressure seek-break -- producer escapes full buffer on seek request`() {
        // Small buffer that fills quickly. Producer blocks in backpressure loop.
        // A seek request must break the backpressure loop so the producer can
        // process the seek. Without the break, seek deadlocks.
        val channelCount = 2
        val totalBytes = 10000  // Large source

        val fakeSource = object : DsdByteReader {
            override val channelCount = channelCount
            override val dsdRateHz = 2_822_400L
            override val dsdRate = DsdRate.DSD64
            override val isSeekable = true
            private var pos = 0
            private var _isExhausted = false
            override val isExhausted get() = _isExhausted
            var lastSeekOffset = -1L
                private set

            override fun readBytes(output: ByteArray, bytesPerChannel: Int): Int {
                if (_isExhausted) return 0
                val bpc = minOf(bytesPerChannel, totalBytes - pos)
                if (bpc <= 0) { _isExhausted = true; return 0 }
                for (i in 0 until bpc) {
                    for (ch in 0 until channelCount) {
                        output[ch * bpc + i] = (pos + i).toByte()
                    }
                }
                pos += bpc
                return bpc
            }

            override fun seekTo(dsdByteOffsetPerChannel: Long): Long {
                lastSeekOffset = dsdByteOffsetPerChannel
                pos = dsdByteOffsetPerChannel.toInt().coerceIn(0, totalBytes)
                _isExhausted = false
                return dsdByteOffsetPerChannel
            }

            override fun close() {}
        }

        val pipeline = BufferedDsdByteSourcePipeline.wrap(
            upstream = fakeSource,
            channelCount = channelCount,
            dsdRateHz = 2_822_400L,
            dsdRate = DsdRate.DSD64,
            bufferCapacityFrames = 20,  // Very small — fills instantly
            minReadyFrames = 5,
        )
        pipeline.producerThread.start()
        pipeline.readyLatch.await(2, java.util.concurrent.TimeUnit.SECONDS)

        // Let producer fill buffer + enter backpressure
        Thread.sleep(50)

        // Request seek — must break backpressure within 2s
        val seekResult = pipeline.seekTo(500)

        // If we get here, the seek didn't deadlock
        assertTrue("Seek should have been processed (got offset $seekResult)",
            seekResult >= 0)
        assertTrue("Upstream should have been seeked",
            fakeSource.lastSeekOffset >= 0)

        pipeline.requestStop()
    }

    // ---- BufferedDsdByteReader: isSeekable upstream delegation (WL-16 fix-pass) ----

    /**
     * WL-16: [BufferedDsdByteReader] constructed without an upstream (null default)
     * reports `isSeekable = true` — preserving backward-compatible behaviour for
     * local-file DSD sources and test constructions that do not supply an upstream.
     */
    @Test
    fun `isSeekable -- null upstream returns true (backward-compat default)`() {
        val buffer = PcmByteBuffer(bytesPerFrame = 2, capacityFrames = 10)
        val reader = BufferedDsdByteReader(
            channelCount = 2,
            dsdRateHz = 2_822_400L,
            dsdRate = DsdRate.DSD64,
            buffer = buffer,
            // upstream = null (default)
        )
        assertTrue("isSeekable must default to true when upstream is null", reader.isSeekable)
    }

    /**
     * WL-16: [BufferedDsdByteReader] constructed with a non-seekable upstream
     * (e.g. [HttpDsdByteSource]) propagates `isSeekable = false` through the buffer
     * layer. [SessionLifecycleManager] reads this flag to suppress seek attempts on
     * network DSD sessions.
     */
    @Test
    fun `isSeekable -- non-seekable upstream propagates false through buffer layer`() {
        val buffer = PcmByteBuffer(bytesPerFrame = 2, capacityFrames = 10)
        val nonSeekableUpstream = object : DsdByteReader {
            override val channelCount = 2
            override val dsdRateHz = 2_822_400L
            override val dsdRate = DsdRate.DSD64
            override val isSeekable = false
            override val isExhausted = false
            override fun readBytes(output: ByteArray, bytesPerChannel: Int) = 0
            override fun seekTo(dsdByteOffsetPerChannel: Long) = dsdByteOffsetPerChannel
            override fun close() {}
        }

        val reader = BufferedDsdByteReader(
            channelCount = 2,
            dsdRateHz = 2_822_400L,
            dsdRate = DsdRate.DSD64,
            buffer = buffer,
            upstream = nonSeekableUpstream,
        )
        assertFalse(
            "isSeekable must propagate false from a non-seekable upstream (WL-16)",
            reader.isSeekable,
        )
    }

    /**
     * WL-16: [BufferedDsdByteReader] constructed with a seekable upstream reports
     * `isSeekable = true`, confirming the delegation works for the positive case too.
     */
    @Test
    fun `isSeekable -- seekable upstream propagates true`() {
        val buffer = PcmByteBuffer(bytesPerFrame = 2, capacityFrames = 10)
        val seekableUpstream = object : DsdByteReader {
            override val channelCount = 2
            override val dsdRateHz = 2_822_400L
            override val dsdRate = DsdRate.DSD64
            override val isSeekable = true
            override val isExhausted = false
            override fun readBytes(output: ByteArray, bytesPerChannel: Int) = 0
            override fun seekTo(dsdByteOffsetPerChannel: Long) = dsdByteOffsetPerChannel
            override fun close() {}
        }

        val reader = BufferedDsdByteReader(
            channelCount = 2,
            dsdRateHz = 2_822_400L,
            dsdRate = DsdRate.DSD64,
            buffer = buffer,
            upstream = seekableUpstream,
        )
        assertTrue(
            "isSeekable must propagate true from a seekable upstream",
            reader.isSeekable,
        )
    }

    /**
     * WL-16 pipeline integration: [BufferedDsdByteSourcePipeline.wrap] supplies the
     * upstream to [BufferedDsdByteReader] since the fix-pass. Verify that a pipeline
     * wrapping a non-seekable upstream exposes `isSeekable = false` on its source.
     */
    @Test
    fun `isSeekable -- pipeline-wrapped non-seekable upstream exposes false on source`() {
        val nonSeekableUpstream = object : DsdByteReader {
            override val channelCount = 2
            override val dsdRateHz = 2_822_400L
            override val dsdRate = DsdRate.DSD64
            override val isSeekable = false
            override val isExhausted get() = true // immediately exhausted
            override fun readBytes(output: ByteArray, bytesPerChannel: Int) = 0
            override fun seekTo(dsdByteOffsetPerChannel: Long) = dsdByteOffsetPerChannel
            override fun close() {}
        }

        val pipeline = BufferedDsdByteSourcePipeline.wrap(
            upstream = nonSeekableUpstream,
            channelCount = 2,
            dsdRateHz = 2_822_400L,
            dsdRate = DsdRate.DSD64,
            bufferCapacityFrames = 64,
            minReadyFrames = 1,
        )
        // pipeline.source is the BufferedDsdByteReader
        assertFalse(
            "Pipeline source (BufferedDsdByteReader) isSeekable must be false " +
                "when upstream is non-seekable (WL-16)",
            pipeline.source.isSeekable,
        )
        pipeline.requestStop()
    }
}
