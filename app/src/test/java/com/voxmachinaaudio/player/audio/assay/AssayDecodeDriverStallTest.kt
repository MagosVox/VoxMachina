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

package com.voxmachinaaudio.player.audio.assay

import com.voxmachinaaudio.player.audio.PcmFloatSource
import com.voxmachinaaudio.player.audio.source.BufferedSourcePipeline
import com.voxmachinaaudio.player.audio.source.PcmFloatBuffer
import com.voxmachinaaudio.player.audio.source.SourceFormat
import com.voxmachinaaudio.player.data.Song
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.sin

/**
 * Rite of the Released Measure, G1: the assay driver's stall fuse (campaign section 4.1; I1, I2, I7). Drives the
 * REAL AssayDecodeDriver.run() through its openPipelineOverride seam with a synthetic pipeline and an injected clock
 * the source advances one fake second per read, so no test waits on the real clock. A read-count valve cancels the
 * driver if the fuse is missing, so a regression fails an assertion instead of hanging.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class AssayDecodeDriverStallTest {

    private class Clock { var ns = 0L; fun step() { ns += 1_000_000_000L } }

    private class Source(
        private val script: List<Int>,
        private val exhaustAtEnd: Boolean,
        private val clock: Clock,
        private val onValve: () -> Unit,
    ) : PcmFloatSource {
        override val sampleRateHz = 48_000
        override val channelCount = 2
        override val sourceBitDepth = 16
        var reads = 0
        override val isExhausted: Boolean get() = exhaustAtEnd && reads >= script.size
        override fun readInterleaved(target: FloatArray, requestedFrames: Int): Int {
            clock.step()
            val i = reads++
            if (i >= 3_000) onValve()
            val n = minOf(script.getOrElse(i) { 0 }, requestedFrames)
            for (k in 0 until n * channelCount) target[k] = 0.3f * sin(k * 0.01f)
            return n
        }
        override fun close() {}
    }

    private fun song(uri: String) = Song(
        id = 1L, title = "Stall Fixture", artist = "A", album = "B", albumId = 1L, durationMs = 10_000L, uri = uri,
        albumArtUri = null, folderPath = "/f", dateAdded = 0L, isDsd = false, mimeType = "audio/flac",
    )

    private fun pipeline(source: PcmFloatSource) = BufferedSourcePipeline.Pipeline(
        source = source, producerThread = Thread {}, format = SourceFormat(48_000, 2, 16),
        readyLatch = CountDownLatch(0), stopFlag = AtomicBoolean(false), upstream = source,
        buffer = PcmFloatBuffer(channelCount = 2, capacityFrames = 480),
    )

    private fun run(uri: String, script: List<Int>, exhaustAtEnd: Boolean, clock: Clock): AssayResult? {
        lateinit var driver: AssayDecodeDriver
        val source = Source(script, exhaustAtEnd, clock) { driver.cancel() }
        driver = AssayDecodeDriver(
            context = RuntimeEnvironment.getApplication(),
            song = song(uri),
            gate = AssayDecodeGate(),
            nanoTime = { clock.ns },
            openPipelineOverride = { pipeline(source) },
        )
        return driver.run()
    }

    // TA1: a zero-frame, never-exhausted source on a content uri; asserts run() returns null and the fake clock
    //      stopped between 5 s and a few steps past it.
    // TA2: a wedged assay no longer holds the broker slot, which halts every scan including Backfill.
    // TA3: I1 and L1 (assay), ceiling 5 s local (L5).
    @Test
    fun `a zero-frame source ends the assay at the local ceiling with a null result`() {
        val clock = Clock()
        assertNull(run("content://media/external/audio/media/1", emptyList(), false, clock))
        val ms = clock.ns / 1_000_000L
        assertTrue("elapsed $ms", ms >= 5_000L && ms <= 8_000L)
    }

    // TA1: the same starving source on an https uri; asserts it outlasts 5 s and ends at 30 s.
    // TA2: a slow network assay is not killed at the local budget.
    // TA3: I7 (30 s for http, taken from song.uri).
    @Test
    fun `an http uri gets the 30 second ceiling`() {
        val clock = Clock()
        assertNull(run("https://host/a.flac", emptyList(), false, clock))
        val ms = clock.ns / 1_000_000L
        assertTrue("elapsed $ms", ms >= 30_000L && ms <= 33_000L)
    }

    // TA1: six gaps of five starved reads (four fake seconds each, under the ceiling, ~24 s cumulative) between
    //      frame-bearing slices, then end of stream; asserts a sealed non-null result.
    // TA2: a slow-but-alive source is assayed, never mistaken for a dead one.
    // TA3: I2 (any read above zero resets the stall clock), assay loop.
    @Test
    fun `gaps each under the ceiling but cumulatively longer never stall the assay`() {
        val clock = Clock()
        val script = buildList { repeat(6) { addAll(listOf(0, 0, 0, 0, 0)); add(3_840) } }
        val result = run("content://media/external/audio/media/1", script, true, clock)
        assertNotNull("cumulative ${clock.ns / 1_000_000L} ms of starvation must not stall", result)
        assertEquals(true, result!!.sealed)
        assertTrue(clock.ns / 1_000_000L > 15_000L)
    }

    // TA1: a source that yields four frames per read for 1,000 reads, then end of stream; asserts a sealed result
    //      within 2 s of wall clock.
    // TA2: an Assay is no longer padded by a fixed sleep per slice, so it finishes as fast as the decode allows.
    // TA3: Rite of the Wakeful Assay, Proof (the per-slice sleep is gone). Bites on base: 1,000 sleeps of 5 ms is a
    //      floor of at least 5 s.
    @Test
    fun `a thousand frame-bearing slices finish without a per-slice sleep`() {
        val clock = Clock()
        val startNs = System.nanoTime()
        val result = run("content://media/external/audio/media/1", List(1_000) { 4 }, true, clock)
        val ms = (System.nanoTime() - startNs) / 1_000_000L
        assertNotNull(result)
        assertEquals(true, result!!.sealed)
        assertTrue("1,000 slices took $ms ms", ms < 2_000L)
    }
}
