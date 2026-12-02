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

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import com.voxmachinaaudio.player.audio.PcmFloatSource
import com.voxmachinaaudio.player.audio.source.BufferedSourcePipeline
import com.voxmachinaaudio.player.audio.source.PcmFloatBuffer
import com.voxmachinaaudio.player.audio.source.SourceFormat
import com.voxmachinaaudio.player.data.Song
import com.voxmachinaaudio.player.data.loudness.BoundedCallPool
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.io.FileNotFoundException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.thread
import kotlin.math.sin

/**
 * Rite of the Released Measure, G3a, I20 and I22: the assay driver's bounded opens. The REAL `AssayDecodeDriver.run()`
 * through its `openPipelineOverride` seam (which, by design, rides INSIDE the bounded call, so a blocked override is a
 * blocked open) and, for the DSD header probe, a blocking [ContentProvider]. The pool is a small private one on an
 * injected clock that the blocked open advances, so no real seconds pass; the only bounded waits are `await(10 s)` and a
 * yield-spin that return at once on the passing path.
 *
 * TA2 for the file as a whole: an assay whose provider hangs no longer holds the scan governor's assay slot, which halts
 * every scan including Backfill; it ends, and whatever the late open builds is closed instead of leaked.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class AssayDecodeDriverBoundedCallsTest {

    class BlockingProvider : ContentProvider() {
        override fun onCreate() = true
        override fun query(uri: Uri, p: Array<out String>?, s: String?, a: Array<out String>?, o: String?): Cursor? = null
        override fun getType(uri: Uri): String? = null
        override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
            openCalls.incrementAndGet()
            return onOpenFile?.invoke() ?: throw FileNotFoundException(uri.toString())
        }
        override fun insert(uri: Uri, values: ContentValues?): Uri? = null
        override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?) = 0
        override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?) = 0

        companion object {
            @Volatile var onOpenFile: (() -> ParcelFileDescriptor?)? = null
            val openCalls = AtomicInteger(0)
        }
    }

    private companion object {
        const val AUTH = "vm.assay.bounded"
        const val WAIT_S = 10L
        const val OPEN_CEILING_MS = 30_000L
    }

    private class Clock {
        private val ns = AtomicLong(0L)
        fun advanceMs(ms: Long) { ns.addAndGet(ms * 1_000_000L) }
        val reader: () -> Long = { ns.get() }
    }

    @Before
    fun setUp() {
        Robolectric.setupContentProvider(BlockingProvider::class.java, AUTH)
        BlockingProvider.onOpenFile = null
        BlockingProvider.openCalls.set(0)
    }

    @After
    fun tearDown() {
        BlockingProvider.onOpenFile = null
    }

    private fun pool(clock: Clock, size: Int = 2) = BoundedCallPool(
        poolSize = size, closeThreads = 2, closeQueueCap = 8, nanoTime = clock.reader, waitSliceMs = 5L,
    )

    private fun awaitTrue(what: String, cond: () -> Boolean) {
        val deadline = System.nanoTime() + WAIT_S * 1_000_000_000L
        while (!cond()) {
            if (System.nanoTime() > deadline) fail("never held: $what")
            Thread.yield()
        }
    }

    private fun song(uri: String, isDsd: Boolean = false) = Song(
        id = 1L, title = "Bounded Fixture", artist = "A", album = "B", albumId = 1L, durationMs = 10_000L, uri = uri,
        albumArtUri = null, folderPath = "/f", dateAdded = 0L, isDsd = isDsd, mimeType = if (isDsd) "audio/dsf" else "audio/flac",
    )

    /** A source that counts its closes; [exhaustAfter] frame-bearing reads, then exhausted. */
    private class CountingSource(private val exhaustAfter: Int = 0) : PcmFloatSource {
        override val sampleRateHz = 48_000
        override val channelCount = 2
        override val sourceBitDepth = 16
        val closes = AtomicInteger(0)
        private var reads = 0
        override val isExhausted: Boolean get() = reads >= exhaustAfter
        override fun readInterleaved(target: FloatArray, requestedFrames: Int): Int {
            if (reads >= exhaustAfter) return 0
            reads++
            val n = minOf(3_840, requestedFrames)
            for (k in 0 until n * channelCount) target[k] = 0.3f * sin(k * 0.01f)
            return n
        }
        override fun close() { closes.incrementAndGet() }
    }

    private fun pipeline(source: PcmFloatSource, upstream: PcmFloatSource) = BufferedSourcePipeline.Pipeline(
        source = source, producerThread = Thread {}, format = SourceFormat(48_000, 2, 16),
        readyLatch = CountDownLatch(0), stopFlag = AtomicBoolean(false), upstream = upstream,
        buffer = PcmFloatBuffer(channelCount = 2, capacityFrames = 480),
    )

    private class Rig(val driver: AssayDecodeDriver, val gate: AssayDecodeGate)

    private fun rig(
        song: Song,
        clock: Clock,
        calls: BoundedCallPool,
        open: (() -> BufferedSourcePipeline.Pipeline?)?,
    ): Rig {
        val gate = AssayDecodeGate()
        val driver = AssayDecodeDriver(
            context = RuntimeEnvironment.getApplication(),
            song = song,
            gate = gate,
            nanoTime = clock.reader,
            openPipelineOverride = open,
            calls = calls,
        )
        return Rig(driver, gate)
    }

    // TA1: an open (the override, inside the bounded call) that advances the clock past the 30 s open ceiling and blocks
    //      on a latch; asserts run() returns null while the open is still blocked, the assay's gate permit is released
    //      (activePermits 0, so the next assay can start), and then that the late pipeline the open returns when
    //      released has BOTH its upstream and its endpoint closed, once each, and is never started.
    // TA2: an assay whose provider hangs ends at the ceiling and frees the governor's assay slot; what the hung open
    //      eventually builds is closed, not leaked.
    // TA3: I20 (an open releases at the ceiling; a late return is closed and never published) and I22 (the assay ends,
    //      so the caller's finally runs assayFinished).
    @Test
    fun `an open past the ceiling ends the assay, frees the gate, and closes the late pipeline`() {
        val clock = Clock()
        val pool = pool(clock)
        val gate = CountDownLatch(1)
        val upstream = CountingSource()
        val endpoint = CountingSource()
        val rig = rig(song("content://media/external/audio/media/1"), clock, pool) {
            clock.advanceMs(OPEN_CEILING_MS + 1_000)
            gate.await()
            pipeline(endpoint, upstream)
        }

        val result = rig.driver.run()

        assertNull(result)
        assertEquals("the assay ended while the open was still blocked", 1, gate.count)
        assertEquals("the gate permit was released", 0, rig.gate.activePermits)

        gate.countDown()
        awaitTrue("late pipeline closed") { upstream.closes.get() == 1 && endpoint.closes.get() == 1 }
        awaitTrue("permit returned") { pool.freePermits == 2 }
        assertEquals("closed once, never twice", 1, upstream.closes.get())
        assertEquals(1, endpoint.closes.get())
    }

    // TA1: the open cancels the driver from inside and blocks; asserts run() returns null at once while blocked, the
    //      gate is free, and the late pipeline is closed on release.
    // TA2: a superseded assay (the listener moved to another track) leaves at once from a stuck provider.
    // TA3: I20 (cancel releases an open) and I22.
    @Test
    fun `a cancel during a blocked open ends the assay at once and the late pipeline is closed`() {
        val clock = Clock()
        val pool = pool(clock)
        val gate = CountDownLatch(1)
        val upstream = CountingSource()
        val endpoint = CountingSource()
        lateinit var rig: Rig
        rig = rig(song("content://media/external/audio/media/1"), clock, pool) {
            rig.driver.cancel()
            gate.await()
            pipeline(endpoint, upstream)
        }

        assertNull(rig.driver.run())

        assertEquals(1, gate.count)
        assertEquals(0, rig.gate.activePermits)
        gate.countDown()
        awaitTrue("late pipeline closed") { upstream.closes.get() == 1 && endpoint.closes.get() == 1 }
    }

    // TA1: a pool of one whose only permit is held by a blocked call; asserts run() returns null without ever calling the
    //      open (REJECTED), the gate is free; then that after release a healthy assay on a free pool seals a result.
    // TA2: a pool full of stranded threads ends the assay quietly and the next assay, once a thread is free, runs.
    // TA3: I20 (a rejected open is never started), I22.
    @Test
    fun `a full pool rejects the open without calling it, and a healthy assay after release seals`() {
        val clock = Clock()
        val pool = pool(clock, size = 1)
        val entered = CountDownLatch(1)
        val hold = CountDownLatch(1)
        val holder = thread(isDaemon = true) {
            pool.call<Int>(Long.MAX_VALUE, { false }) { entered.countDown(); hold.await(); 0 }
        }
        assertTrue(entered.await(WAIT_S, TimeUnit.SECONDS))
        val opened = AtomicInteger(0)

        val rejected = rig(song("content://media/external/audio/media/1"), clock, pool) {
            opened.incrementAndGet(); null
        }
        assertNull(rejected.driver.run())
        assertEquals("a rejected open never runs", 0, opened.get())
        assertEquals(0, rejected.gate.activePermits)

        hold.countDown()
        holder.join(WAIT_S * 1_000)
        awaitTrue("permit returned") { pool.freePermits == 1 }

        val src = CountingSource(exhaustAfter = 6)
        val healthy = rig(song("content://media/external/audio/media/1"), clock, pool) { pipeline(src, src) }
        val result = healthy.driver.run()
        assertNotNull(result)
        assertEquals(true, result!!.sealed)
    }

    // TA1: the override cancels the driver and then RETURNS its pipeline normally; asserts run() returns null and that
    //      the never-started pipeline's upstream and endpoint are closed, asynchronously (awaited), exactly once.
    // TA2: a track the listener left just as its file opened does not leak its descriptor.
    // TA3: G3a (the cancel-before-start close moved off this thread: discardUnstartedPipeline through closeAsync).
    @Test
    fun `a cancel that lands after the open returns closes the never-started pipeline asynchronously`() {
        val clock = Clock()
        val pool = pool(clock)
        val upstream = CountingSource()
        val endpoint = CountingSource()
        lateinit var rig: Rig
        rig = rig(song("content://media/external/audio/media/1"), clock, pool) {
            rig.driver.cancel()
            pipeline(endpoint, upstream)
        }

        // The cancel flag is observed either by the wait (Cancelled: the late result is discarded) or after delivery
        // (the post-open cancel check closes it): both paths close the pipeline, exactly once.
        assertNull(rig.driver.run())

        awaitTrue("pipeline closed") { upstream.closes.get() >= 1 && endpoint.closes.get() >= 1 }
        awaitTrue("permit returned") { pool.freePermits == 2 }
        assertEquals(1, upstream.closes.get())
        assertEquals(1, endpoint.closes.get())
    }

    // TA1: the assay's DSD header probe (a stream open on a blocking provider) past the ceiling; asserts run() returns
    //      while the provider is still blocked, with a sealed DSD result whose format label is null (as a failing probe
    //      leaves it), and the gate is free.
    // TA2: a DSD file whose header cannot be read still ends its assay and frees the governor.
    // TA3: I20 (the assay's DSD header probe is a bounded open), I22.
    @Test
    fun `a DSD header probe that never returns ends the assay with a null label and frees the gate`() {
        val clock = Clock()
        val pool = pool(clock)
        val gate = CountDownLatch(1)
        val file = File.createTempFile("assay_bounded", ".dsf")
        try {
            BlockingProvider.onOpenFile = {
                clock.advanceMs(OPEN_CEILING_MS + 1_000)
                gate.await()
                ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
            }
            val rig = rig(song("content://$AUTH/a.dsf", isDsd = true), clock, pool, open = null)

            val result = rig.driver.run()

            assertNotNull(result)
            assertEquals(true, result!!.sealed)
            assertEquals(true, result.isDsd)
            assertNull(result.dsdFormatLabel)
            assertEquals("returned while the probe was still blocked", 1, gate.count)
            assertEquals(0, rig.gate.activePermits)
        } finally {
            gate.countDown()
            awaitTrue("permit returned") { pool.freePermits == 2 }
            file.delete()
        }
    }
}
