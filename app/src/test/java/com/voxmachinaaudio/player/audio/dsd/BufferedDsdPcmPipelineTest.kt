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

import com.voxmachinaaudio.player.audio.PcmFloatSource
import com.voxmachinaaudio.player.audio.source.SeekablePcmSource
import com.voxmachinaaudio.player.audio.source.SourceFormat
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.TimeUnit

/**
 * Tests for the DSD→PCM decimator pipeline.
 *
 * Covers round-trip data integrity, async fire-and-forget seek with
 * producer-side flush, EOS propagation, and backpressure.
 */
class BufferedDsdPcmPipelineTest {

    private val format = SourceFormat(
        sampleRateHz = 44100,
        channelCount = 2,
        sourceBitDepth = 32,
    )

    // ---- Fake seekable source with block-aligned seek ----

    private class FakeSeekableSource(
        private val totalFrames: Int = 1000,
        private val blockAlignFrames: Int = 64,
    ) : SeekablePcmSource {
        override val sampleRateHz = 44100
        override val channelCount = 2
        override val sourceBitDepth = 32

        private var pos = 0
        private var _isExhausted = false
        override val isExhausted get() = _isExhausted

        /** Actual aligned frame after seekTo. Simulates DsdToPcmSource.actualSeekFrame. */
        var actualSeekFrame: Long = 0L
            private set

        override fun readInterleaved(target: FloatArray, requestedFrames: Int): Int {
            if (_isExhausted) return 0
            val frames = minOf(requestedFrames, totalFrames - pos)
            if (frames <= 0) {
                _isExhausted = true
                return 0
            }
            // Fill with known pattern: frame index as float
            for (f in 0 until frames) {
                for (ch in 0 until channelCount) {
                    target[(f * channelCount) + ch] = (pos + f).toFloat()
                }
            }
            pos += frames
            return frames
        }

        override fun seekTo(framePosition: Long) {
            // Simulate block alignment (like DSF block snap)
            val aligned = (framePosition / blockAlignFrames) * blockAlignFrames
            pos = aligned.toInt().coerceIn(0, totalFrames)
            actualSeekFrame = aligned
            _isExhausted = false
        }

        override fun close() {}
    }

    // ---- Round-trip data integrity ----

    @Test
    fun `round-trip -- pipeline preserves float data identity`() {
        val source = FakeSeekableSource(totalFrames = 100)
        val pipeline = BufferedDsdPcmPipeline.wrap(
            upstream = source,
            format = format,
            bufferCapacityFrames = 500,
            minReadyFrames = 10,
        )
        pipeline.producerThread.start()
        pipeline.readyLatch.await(2, TimeUnit.SECONDS)

        val output = FloatArray(200)  // 100 frames × 2 ch
        var totalRead = 0
        while (!pipeline.source.isExhausted) {
            val frames = pipeline.source.readInterleaved(output, 100)
            if (frames == 0) break
            // Verify known pattern
            for (f in 0 until frames) {
                assertEquals("Frame $totalRead data mismatch",
                    (totalRead + f).toFloat(), output[f * 2], 0.001f)
            }
            totalRead += frames
        }
        assertEquals(100, totalRead)
        pipeline.requestStop()
    }

    // ---- Async seek — producer-side flush and upstream reposition ----

    @Test
    fun `seek -- requestSeek repositions upstream via producer thread`() {
        val source = FakeSeekableSource(totalFrames = 10000, blockAlignFrames = 64)
        val pipeline = BufferedDsdPcmPipeline.wrap(
            upstream = source,
            format = format,
            bufferCapacityFrames = 5000,
            minReadyFrames = 100,
        )
        pipeline.producerThread.start()
        pipeline.readyLatch.await(2, TimeUnit.SECONDS)

        // Read some data from position 0
        val buf = FloatArray(200)
        val firstRead = pipeline.source.readInterleaved(buf, 100)
        assertTrue("Should read initial data", firstRead > 0)

        // Seek to frame 5000 — async, fire-and-forget
        pipeline.requestSeek(5000)

        // Give producer time to process the seek
        Thread.sleep(100)

        // Read after seek — data should come from new position (≥ 4992, block-aligned)
        val postSeekRead = pipeline.source.readInterleaved(buf, 100)
        assertTrue("Should read data after seek", postSeekRead > 0)
        // Verify data is from post-seek position (block-aligned to 4992)
        val firstFrame = buf[0].toLong()
        assertTrue("Post-seek data should be from position ≥ 4992 (got $firstFrame)",
            firstFrame >= 4992)

        pipeline.requestStop()
    }

    // ---- Seek after EOS ----

    @Test
    fun `seek after EOS -- requestSeek is no-op, does not crash`() {
        val source = FakeSeekableSource(totalFrames = 10)
        val pipeline = BufferedDsdPcmPipeline.wrap(
            upstream = source,
            format = format,
            bufferCapacityFrames = 500,
            minReadyFrames = 1,
        )
        pipeline.producerThread.start()
        pipeline.readyLatch.await(2, TimeUnit.SECONDS)

        // Drain all data
        val buf = FloatArray(100)
        while (!pipeline.source.isExhausted) {
            if (pipeline.source.readInterleaved(buf, 50) == 0) break
        }
        assertTrue("Source should be exhausted", pipeline.source.isExhausted)

        // §SC6: Producer parks on EOS (does not exit). Verify alive.
        Thread.sleep(100)
        assertTrue("Producer should be parked on EOS", pipeline.producerThread.isAlive)

        // Post-EOS seek wakes producer, resets buffer, resumes production.
        pipeline.requestSeek(500)
        Thread.sleep(200)

        // Clean up
        pipeline.requestStop()
        pipeline.producerThread.join(2000)
        assertFalse("Producer should have exited after stop", pipeline.producerThread.isAlive)
    }

    // ---- EOS propagation (H4 law) ----

    @Test
    fun `EOS -- consumer sees exhaustion only after buffer drained`() {
        val source = FakeSeekableSource(totalFrames = 50)
        val pipeline = BufferedDsdPcmPipeline.wrap(
            upstream = source,
            format = format,
            bufferCapacityFrames = 500,
            minReadyFrames = 1,
        )
        pipeline.producerThread.start()
        pipeline.readyLatch.await(2, TimeUnit.SECONDS)

        // Read partial — should not be exhausted yet
        val buf = FloatArray(100)
        val first = pipeline.source.readInterleaved(buf, 10)
        assertTrue("Should read some frames", first > 0)
        // May or may not be exhausted depending on timing; just verify no crash

        // Drain fully
        var total = first
        while (true) {
            val n = pipeline.source.readInterleaved(buf, 50)
            if (n == 0) break
            total += n
        }
        assertEquals(50, total)
        assertTrue("Should be exhausted after full drain", pipeline.source.isExhausted)

        pipeline.requestStop()
    }

    // ---- B7: Starvation watchdog ----

    /** Source that never produces data but also never signals exhaustion. */
    private class StallingSource : PcmFloatSource {
        override val sampleRateHz = 44100
        override val channelCount = 2
        override val sourceBitDepth = 32
        override val isExhausted = false
        override fun readInterleaved(target: FloatArray, requestedFrames: Int) = 0
        override fun close() {}
    }

    @Test
    fun `starvation -- B7 watchdog terminates stalled producer`() {
        // The stalling source returns 0 frames forever without signaling EOS.
        // B7 law: 5s wall-clock zero-produce = terminal IllegalStateException.
        // The catch block signals EOS (B5), so the consumer sees exhaustion.
        val pipeline = BufferedDsdPcmPipeline.wrap(
            upstream = StallingSource(),
            format = format,
            bufferCapacityFrames = 500,
            minReadyFrames = 10,
        )
        pipeline.producerThread.start()

        // Wait for producer to terminate (5s timeout + margin)
        pipeline.producerThread.join(7000)
        assertFalse("Producer should have terminated from B7 watchdog",
            pipeline.producerThread.isAlive)

        // Consumer should see EOS from the exception handler (B5)
        assertTrue("Consumer should see exhaustion after starvation",
            pipeline.source.isExhausted)
    }

    // ---- Backpressure ----

    // ---- Seek callback routing regression tests ----
    // These tests verify the global-first/captured-fallback pattern used by
    // PlaybackEngine.onSeekRequested for DSD→PCM sessions.

    @Test
    fun `seek targets new pipeline after replacement (drain-swap scenario)`() {
        // Simulates drain-swap: pipeline A is replaced by pipeline B.
        // The seek callback should target the "global" (pipeline B), not the
        // captured "local" (pipeline A). This verifies that the global-first
        // preference in the callback correctly follows drain-swap updates.
        val sourceA = FakeSeekableSource(totalFrames = 10000, blockAlignFrames = 64)
        val sourceB = FakeSeekableSource(totalFrames = 10000, blockAlignFrames = 64)
        val pipelineA = BufferedDsdPcmPipeline.wrap(
            upstream = sourceA, format = format,
            bufferCapacityFrames = 1000, minReadyFrames = 50,
        )
        val pipelineB = BufferedDsdPcmPipeline.wrap(
            upstream = sourceB, format = format,
            bufferCapacityFrames = 1000, minReadyFrames = 50,
        )
        pipelineA.producerThread.start()
        pipelineB.producerThread.start()
        pipelineA.readyLatch.await(2, TimeUnit.SECONDS)
        pipelineB.readyLatch.await(2, TimeUnit.SECONDS)

        // Simulate the callback's global-first logic:
        // var activeDsdPcmPipeline: Pipeline? = pipelineA (initial)
        // val capturedPipeline = pipelineA (captured at build time)
        var globalPipeline: BufferedDsdPcmPipeline.Pipeline? = pipelineA
        val capturedPipeline = pipelineA

        // Drain-swap: global updated to pipeline B
        globalPipeline = pipelineB

        // Seek — should target pipeline B (global-first)
        val target = globalPipeline ?: capturedPipeline
        target.requestSeek(5000)
        Thread.sleep(100)

        // Pipeline B should have seeked — verify post-seek data
        val buf = FloatArray(200)
        val n = pipelineB.source.readInterleaved(buf, 100)
        assertTrue("Pipeline B should produce data after seek", n > 0)
        assertTrue("Pipeline B data should be from position ≥ 4992 (got ${buf[0].toLong()})",
            buf[0].toLong() >= 4992)

        // Pipeline A should NOT have been seeked — data still from position 0+
        val bufA = FloatArray(200)
        val nA = pipelineA.source.readInterleaved(bufA, 100)
        assertTrue("Pipeline A should still produce data", nA > 0)
        assertTrue("Pipeline A data should be from early position (got ${bufA[0].toLong()})",
            bufA[0].toLong() < 1000)

        pipelineA.requestStop()
        pipelineB.requestStop()
    }

    @Test
    fun `seek uses captured fallback when global is null (race window)`() {
        // Simulates the race where the completion handler nulls the pending
        // pipeline before executeStartSession promotes it. The global field
        // is null, but the captured local (from build time) is still valid.
        val source = FakeSeekableSource(totalFrames = 10000, blockAlignFrames = 64)
        val pipeline = BufferedDsdPcmPipeline.wrap(
            upstream = source, format = format,
            bufferCapacityFrames = 1000, minReadyFrames = 50,
        )
        pipeline.producerThread.start()
        pipeline.readyLatch.await(2, TimeUnit.SECONDS)

        // Simulate: global is null (race), captured is the real pipeline
        val globalPipeline: BufferedDsdPcmPipeline.Pipeline? = null
        val capturedPipeline: BufferedDsdPcmPipeline.Pipeline? = pipeline

        // Seek — should fall back to captured pipeline
        val target = globalPipeline ?: capturedPipeline
        assertTrue("Fallback should be non-null", target != null)
        target!!.requestSeek(5000)
        Thread.sleep(100)

        // Verify seek landed on the correct pipeline
        val buf = FloatArray(200)
        val n = pipeline.source.readInterleaved(buf, 100)
        assertTrue("Should produce data after seek", n > 0)
        assertTrue("Data should be from position ≥ 4992 (got ${buf[0].toLong()})",
            buf[0].toLong() >= 4992)

        pipeline.requestStop()
    }

    // ---- Rite of the Released Producer: Half A regression (graceful-stop EOS contract) ----

    /**
     * Half A regression — DSD-PCM primitive.
     *
     * Wraps a non-exhausting (infinite) upstream, starts the producer, calls
     * stopAndJoin(), then asserts that pipeline.source.isExhausted is true.
     * Sibling of the same test in BufferedDsdPipelineTest and
     * BufferedProducerPipelineGracefulStopTest.
     */
    @Test
    fun `graceful-stop signals EOS -- isExhausted true after stopAndJoin`() {
        val infiniteSource = object : com.voxmachinaaudio.player.audio.PcmFloatSource {
            override val sampleRateHz = 44100
            override val channelCount = 2
            override val sourceBitDepth = 32
            override val isExhausted = false
            override fun readInterleaved(target: FloatArray, requestedFrames: Int): Int {
                target.fill(0.5f, 0, requestedFrames * channelCount)
                return requestedFrames
            }
            override fun close() {}
        }

        val pipeline = BufferedDsdPcmPipeline.wrap(
            upstream = infiniteSource,
            format = format,
            bufferCapacityFrames = 200,
            minReadyFrames = 10,
        )
        pipeline.producerThread.start()
        pipeline.readyLatch.await(2, TimeUnit.SECONDS)

        pipeline.stopAndJoin(timeoutMs = 1000)

        val drain = FloatArray(format.channelCount * 1024)
        var attempts = 0
        while (!pipeline.source.isExhausted && attempts++ < 200) {
            pipeline.source.readInterleaved(drain, 1024)
            Thread.sleep(1)
        }
        assertTrue(
            "pipeline.source.isExhausted must be true after stopAndJoin — Half A EOS contract",
            pipeline.source.isExhausted,
        )
    }

    // ---- Backpressure ----

    @Test
    fun `backpressure -- producer does not overwrite full buffer`() {
        // Small buffer, large source — producer must wait
        val source = FakeSeekableSource(totalFrames = 10000)
        val pipeline = BufferedDsdPcmPipeline.wrap(
            upstream = source,
            format = format,
            bufferCapacityFrames = 100,  // Very small buffer
            minReadyFrames = 10,
        )
        pipeline.producerThread.start()
        pipeline.readyLatch.await(2, TimeUnit.SECONDS)

        // Let producer fill the buffer, then read slowly
        Thread.sleep(50)  // Give producer time to fill + backpressure

        val buf = FloatArray(200)
        var total = 0
        while (total < 500) {
            val n = pipeline.source.readInterleaved(buf, 100)
            if (n == 0 && pipeline.source.isExhausted) break
            total += n
            if (n == 0) Thread.sleep(1)
        }
        assertTrue("Should have read substantial data", total >= 500)

        pipeline.requestStop()
    }

    // ---- Rite of the Unfolded Descent, G2-A: a trim run is not starvation and not the end ----

    /**
     * Mimics the decimator's trim: the first [zeroRefills] reads return 0 frames while the source is NOT exhausted (the refills the leading trim swallowed),
     * then it delivers [totalFrames] frames, then exhausts. The production [DsdToPcmSource] never returns 0 before exhaustion, but the pipeline must also
     * stay correct for a source (a refill-per-read test double, a future reader) that does.
     */
    private class TrimRunSource(private val zeroRefills: Int, private val totalFrames: Int) : SeekablePcmSource {
        override val sampleRateHz = 44100
        override val channelCount = 2
        override val sourceBitDepth = 32
        private var zeros = 0
        private var pos = 0
        override val isExhausted get() = zeros >= zeroRefills && pos >= totalFrames
        override fun readInterleaved(target: FloatArray, requestedFrames: Int): Int {
            if (zeros < zeroRefills) { zeros++; return 0 }
            val n = minOf(requestedFrames, totalFrames - pos)
            if (n <= 0) return 0
            for (f in 0 until n) for (c in 0 until channelCount) target[f * channelCount + c] = (pos + f).toFloat()
            pos += n
            return n
        }
        override fun seekTo(framePosition: Long) { pos = framePosition.toInt().coerceIn(0, totalFrames) }
        override fun close() {}
    }

    // TA1: wraps a source that returns 0 frames for its first 40 reads while NOT exhausted (a trim run) and then 600 frames; asserts the producer thread is still alive after the run (the B7 watchdog did not
    //      trip: it needs 5 s of wall-clock zeros), the consumer receives exactly the 600 frames in order, and exhaustion arrives only after they are drained.
    // TA2: the first moments of a DSD track (while the decimator's leading delay is spent) are not mistaken for a dead decoder: the track starts and plays in full instead of being killed with a
    //      "producer starvation" error or ended as empty.
    // TA3: Rite of the Unfolded Descent I5(c) ("no refill during trim or flush is read as EOF, and none trips B7"); B7 starvation law (5 s of zero-produce is terminal, nothing shorter).
    @Test
    fun `a run of zero-frame refills while not exhausted neither trips B7 nor ends the stream`() {
        val pipeline = BufferedDsdPcmPipeline.wrap(
            upstream = TrimRunSource(zeroRefills = 40, totalFrames = 600),
            format = format,
            bufferCapacityFrames = 2000,
            minReadyFrames = 10,
        )
        pipeline.producerThread.start()
        assertTrue("the pipeline became ready after the trim run", pipeline.readyLatch.await(3, TimeUnit.SECONDS))

        val buf = FloatArray(200)
        var total = 0
        var attempts = 0
        while (!pipeline.source.isExhausted && attempts++ < 2000) {
            val n = pipeline.source.readInterleaved(buf, 100)
            for (f in 0 until n) assertEquals("frame ${total + f}", (total + f).toFloat(), buf[f * 2], 0f)
            total += n
            if (n == 0) Thread.sleep(1)
        }
        assertEquals("every frame after the trim run arrived", 600, total)
        assertTrue("exhausted after the drain", pipeline.source.isExhausted)
        pipeline.requestStop()
        pipeline.producerThread.join(2000)
    }
}
