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

package com.voxmachinaaudio.player.data.loudness

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import com.voxmachinaaudio.player.audio.PcmFloatSource
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import kotlin.math.sin

/**
 * Rite of the Released Measure, G3a, I20 and I21 through the REAL [LoudnessMeasurementDecoder]: every blocking open and
 * DSD chunk read goes through a [BoundedCallPool], and the caller's wait ends at the ceiling or on cancel.
 *
 * **How the open is blocked.** The decoder builds its own resolver and has no open seam, so a plain [ContentProvider]
 * registered with Robolectric stands in for the storage provider: its `getType` (the MIME probe) and `openFile` (the DSD
 * header parse and the byte-source open) block on latches the test releases. The blocked hook runs on a pool thread; it
 * advances the injected clock past the 30 s open ceiling (or cancels the decoder) and then waits, so the caller's wait
 * ends while the hook is still blocked, and no real seconds pass. The pool is a small private one with a 5 ms slice.
 *
 * **What the JVM cannot reach, said plainly.** `FlacPcmSource`, `FfmpegPcmSource` and `DsdToPcmSource` need the native
 * library, so the PCM pipeline open cannot be made to succeed late here (the assay's `openPipelineOverride` seam covers
 * the late-pipeline close in [com.voxmachinaaudio.player.audio.assay.AssayDecodeDriverBoundedCallsTest]) and
 * `measureDsd` cannot reach its read loop. The DSD read path (I21) is therefore driven at the seam below it: the real
 * [LoudnessMeasurementDecoder.runAccumulationLoop] over the real [BoundedPcmFloatSource], with the same wiring
 * `measureDsd` builds (the loop's quiesce is the bounded source's close), pinned in
 * [ReleasedMeasureG3aSourcePinsTest].
 *
 * Every wait is `await(10 s)` or a yield-spin that returns at once on the passing path.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class LoudnessMeasurementDecoderBoundedCallsTest {

    class BlockingProvider : ContentProvider() {
        override fun onCreate() = true
        override fun query(uri: Uri, p: Array<out String>?, s: String?, a: Array<out String>?, o: String?): Cursor? = null

        override fun getType(uri: Uri): String? {
            getTypeCalls.incrementAndGet()
            return onGetType?.invoke(uri)
        }

        override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
            val n = openCalls.incrementAndGet()
            return onOpenFile?.invoke(n) ?: throw FileNotFoundException(uri.toString())
        }

        override fun insert(uri: Uri, values: ContentValues?): Uri? = null
        override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?) = 0
        override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?) = 0

        companion object {
            @Volatile var onGetType: ((Uri) -> String?)? = null
            @Volatile var onOpenFile: ((Int) -> ParcelFileDescriptor?)? = null
            val getTypeCalls = AtomicInteger(0)
            val openCalls = AtomicInteger(0)
        }
    }

    private companion object {
        const val AUTH = "vm.bounded.calls"
        const val WAIT_S = 10L
        const val OPEN_CEILING_MS = 30_000L
    }

    private class Clock {
        private val ns = AtomicLong(0L)
        fun advanceMs(ms: Long) { ns.addAndGet(ms * 1_000_000L) }
        val reader: () -> Long = { ns.get() }
    }

    private val tempFiles = mutableListOf<File>()

    @Before
    fun setUp() {
        Robolectric.setupContentProvider(BlockingProvider::class.java, AUTH)
        BlockingProvider.onGetType = null
        BlockingProvider.onOpenFile = null
        BlockingProvider.getTypeCalls.set(0)
        BlockingProvider.openCalls.set(0)
    }

    @After
    fun tearDown() {
        BlockingProvider.onGetType = null
        BlockingProvider.onOpenFile = null
        tempFiles.forEach { it.delete() }
    }

    private fun pool(clock: Clock, size: Int = 2) = BoundedCallPool(
        poolSize = size, closeThreads = 2, closeQueueCap = 8, nanoTime = clock.reader, waitSliceMs = 5L,
    )

    private fun decoder(clock: Clock, pool: BoundedCallPool) =
        LoudnessMeasurementDecoder(RuntimeEnvironment.getApplication(), nanoTime = clock.reader, calls = pool)

    private fun awaitTrue(what: String, cond: () -> Boolean) {
        val deadline = System.nanoTime() + WAIT_S * 1_000_000_000L
        while (!cond()) {
            if (System.nanoTime() > deadline) fail("never held: $what")
            Thread.yield()
        }
    }

    private fun measure(dec: LoudnessMeasurementDecoder, uri: String, mime: String?) =
        dec.measure(uriString = uri, displayName = "bounded", requestMimeType = mime, producerPriority = 5)

    // ---------------------------------------------------------------- the open: probe

    // TA1: a MIME probe (no MIME hint, so ContentResolver.getType is called) whose provider advances the clock past the
    //      30 s open ceiling and blocks; asserts measure() returns null with STALLED while the provider is still blocked,
    //      the stranded call holds one permit, and that releasing the provider afterwards changes nothing (no later
    //      open is attempted, the reason stays STALLED, the permit returns).
    // TA2: a provider that never answers cannot hold the scan; the track is charged as a stall (volume present) and the
    //      scanner moves on, and the provider's eventual answer cannot start a decode after the caller has left.
    // TA3: I20 (an open releases its caller at the ceiling; a late return is never published); decoder KDoc: TimedOut is STALLED.
    @Test
    fun `a MIME probe that never answers ends STALLED at the open ceiling and its late answer starts nothing`() {
        val clock = Clock()
        val pool = pool(clock)
        val dec = decoder(clock, pool)
        val gate = CountDownLatch(1)
        BlockingProvider.onGetType = { clock.advanceMs(OPEN_CEILING_MS + 1_000); gate.await(); "audio/flac" }

        val result = measure(dec, "content://$AUTH/x.bin", mime = null)

        assertNull(result)
        assertEquals(MeasureEndReason.STALLED, dec.endReason)
        assertEquals("released while the provider was still blocked", 1, gate.count)
        assertEquals(1, pool.freePermits)

        gate.countDown()
        awaitTrue("permit returned") { pool.freePermits == 2 }
        assertEquals("the late answer opened nothing", 0, BlockingProvider.openCalls.get())
        assertEquals(MeasureEndReason.STALLED, dec.endReason)
    }

    // TA1: the same blocked probe, but the provider calls decoder.cancel() instead of advancing the clock; asserts null,
    //      CANCELLED (never STALLED or FAILED), returned while the provider was still blocked.
    // TA2: a skip or a queue move releases the scan at once from a stuck provider and charges the track nothing.
    // TA3: I20 (cancel releases an open at once; this also cures the docketed D4b cancel bridge for the open); I3.
    @Test
    fun `a cancel during a blocked MIME probe releases the decode as CANCELLED`() {
        val clock = Clock()
        val pool = pool(clock)
        val dec = decoder(clock, pool)
        val gate = CountDownLatch(1)
        BlockingProvider.onGetType = { dec.cancel(); gate.await(); "audio/flac" }

        val result = measure(dec, "content://$AUTH/x.bin", mime = null)

        assertNull(result)
        assertEquals(MeasureEndReason.CANCELLED, dec.endReason)
        assertEquals(1, gate.count)

        gate.countDown()
        awaitTrue("permit returned") { pool.freePermits == 2 }
    }

    // TA1: a thread interrupt delivered to the measuring thread while it waits on a blocked probe; asserts null,
    //      CANCELLED, and the thread's interrupt flag restored (then cleared).
    // TA2: a worker shut down mid-wait stops, is not charged, and still knows it was interrupted.
    // TA3: I20 (an InterruptedException in the sliced wait is a cancel; the flag is restored).
    @Test
    fun `an interrupt of the measuring thread during a blocked open is CANCELLED with the flag restored`() {
        val clock = Clock()
        val pool = pool(clock)
        val dec = decoder(clock, pool)
        val gate = CountDownLatch(1)
        val caller = Thread.currentThread()
        BlockingProvider.onGetType = { caller.interrupt(); gate.await(); "audio/flac" }

        try {
            val result = measure(dec, "content://$AUTH/x.bin", mime = null)

            assertNull(result)
            assertEquals(MeasureEndReason.CANCELLED, dec.endReason)
            assertTrue(Thread.currentThread().isInterrupted)
        } finally {
            Thread.interrupted()
            gate.countDown()
        }
        awaitTrue("permit returned") { pool.freePermits == 2 }
    }

    // ---------------------------------------------------------------- the open: rejection

    // TA1: a pool of one whose only permit is held by a latch-blocked call; asserts measure() with a MIME hint (so the
    //      probe is a pure pool call) returns null with REJECTED and never touches the provider, then that after the
    //      holder is released a healthy call on the same decoder class gets a real verdict (FAILED, on an unopenable
    //      fixture), not REJECTED or STALLED.
    // TA2: a scan that finds every pool thread stranded gives no verdict on the track; once a thread is free the same
    //      track is tried and judged on its own merits.
    // TA3: I20 (a full pool rejects; a rejected open charges nothing; REJECTED is a new end reason, distinct from FAILED).
    @Test
    fun `a full pool gives REJECTED without touching the provider and a healthy call after release is judged on its merits`() {
        val clock = Clock()
        val pool = pool(clock, size = 1)
        val entered = CountDownLatch(1)
        val gate = CountDownLatch(1)
        val holder = thread(isDaemon = true) {
            pool.call<Int>(Long.MAX_VALUE, { false }) { entered.countDown(); gate.await(); 0 }
        }
        assertTrue(entered.await(WAIT_S, TimeUnit.SECONDS))

        val dec = decoder(clock, pool)
        val rejected = measure(dec, "content://$AUTH/x.flac", mime = "audio/flac")

        assertNull(rejected)
        assertEquals(MeasureEndReason.REJECTED, dec.endReason)
        assertEquals(0, BlockingProvider.getTypeCalls.get())
        assertEquals(0, BlockingProvider.openCalls.get())

        gate.countDown()
        holder.join(WAIT_S * 1_000)
        awaitTrue("permit returned") { pool.freePermits == 1 }

        val healthy = decoder(clock, pool)
        assertNull(measure(healthy, "content://com.example.nonexistent/unreachable.flac", mime = "audio/flac"))
        assertEquals(MeasureEndReason.FAILED, healthy.endReason)
    }

    // TA1: a decoder instance rejected once and then run on a free pool; asserts the REJECTED reason does not leak into
    //      the next measure() (reset at entry).
    // TA2: a track that was merely skipped for a full pool is not charged for it on the next, successful try.
    // TA3: decoder KDoc: the reason is reset at measure entry.
    @Test
    fun `REJECTED does not leak into the next measure on the same instance`() {
        val clock = Clock()
        val pool = pool(clock, size = 1)
        val entered = CountDownLatch(1)
        val gate = CountDownLatch(1)
        val holder = thread(isDaemon = true) {
            pool.call<Int>(Long.MAX_VALUE, { false }) { entered.countDown(); gate.await(); 0 }
        }
        assertTrue(entered.await(WAIT_S, TimeUnit.SECONDS))
        val dec = decoder(clock, pool)
        assertNull(measure(dec, "content://com.example.nonexistent/a.flac", mime = "audio/flac"))
        assertEquals(MeasureEndReason.REJECTED, dec.endReason)

        gate.countDown()
        holder.join(WAIT_S * 1_000)
        awaitTrue("permit returned") { pool.freePermits == 1 }

        assertNull(measure(dec, "content://com.example.nonexistent/a.flac", mime = "audio/flac"))
        assertEquals(MeasureEndReason.FAILED, dec.endReason)
    }

    // ---------------------------------------------------------------- the open: DSD header and byte source

    private fun writeSyntheticDsf(): File {
        val file = File.createTempFile("bounded_calls_fixture", ".dsf").also { tempFiles += it }
        val payload = 4096L * 2
        val dsdChunkSize = 28L
        val fmtChunkSize = 52L
        val dataChunkSize = payload + 12L
        val buf = ByteBuffer.allocate(92 + payload.toInt()).order(ByteOrder.LITTLE_ENDIAN)
        buf.put("DSD ".toByteArray(Charsets.US_ASCII)); buf.putLong(dsdChunkSize)
        buf.putLong(dsdChunkSize + fmtChunkSize + dataChunkSize); buf.putLong(0L)
        buf.put("fmt ".toByteArray(Charsets.US_ASCII)); buf.putLong(fmtChunkSize)
        buf.putInt(1); buf.putInt(0); buf.putInt(2); buf.putInt(2); buf.putInt(2_822_400); buf.putInt(1)
        buf.putLong(2_822_400L); buf.putInt(4096); buf.putInt(0)
        buf.put("data".toByteArray(Charsets.US_ASCII)); buf.putLong(dataChunkSize)
        repeat(payload.toInt()) { buf.put(0x69.toByte()) }
        FileOutputStream(file).use { it.write(buf.array()) }
        return file
    }

    /**
     * A provider script for the DSD arm: open number [blockOn] (1 = the header parse, 2 = the byte-source open) runs
     * [onBlocked] then waits on [gate]; every open then returns a fresh descriptor on the fixture, recorded in [pfds].
     */
    private fun scriptDsdOpens(
        file: File,
        blockOn: Int,
        gate: CountDownLatch,
        pfds: MutableList<ParcelFileDescriptor>,
        onBlocked: () -> Unit,
    ) {
        BlockingProvider.onOpenFile = { n ->
            if (n == blockOn) {
                onBlocked()
                gate.await()
            }
            ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY).also { synchronized(pfds) { pfds += it } }
        }
    }

    // TA1: the DSD header parse (open 1) blocks past the ceiling; asserts null and STALLED while the provider is still
    //      blocked and that the byte source (open 2) is never opened even after the late return.
    // TA2: a DSD file whose header read hangs releases the scan and is charged as a stall.
    // TA3: I20 / I21 (the DSD header parse is a bounded open; TimedOut is STALLED).
    @Test
    fun `a DSD header parse that never returns ends STALLED and opens no byte source`() {
        val clock = Clock()
        val pool = pool(clock)
        val dec = decoder(clock, pool)
        val gate = CountDownLatch(1)
        val pfds = mutableListOf<ParcelFileDescriptor>()
        scriptDsdOpens(writeSyntheticDsf(), blockOn = 1, gate = gate, pfds = pfds) { clock.advanceMs(OPEN_CEILING_MS + 1_000) }

        val result = measure(dec, "content://$AUTH/a.dsf", mime = "audio/dsf")

        assertNull(result)
        assertEquals(MeasureEndReason.STALLED, dec.endReason)
        assertEquals(1, gate.count)

        gate.countDown()
        awaitTrue("permit returned") { pool.freePermits == 2 }
        assertEquals("only the header open was ever made", 1, BlockingProvider.openCalls.get())
    }

    // TA1: the DSD byte-source open (open 2) blocks past the ceiling; asserts null and STALLED while blocked; then,
    //      after the provider returns a descriptor LATE, that the byte source built from it is closed by the discard
    //      hook (the late descriptor reads invalid) and was never published (no third open, no decimator construction).
    // TA2: a descriptor opened by a call the scan already left is closed, not leaked for the process life.
    // TA3: I20 (a late return is closed and never published) at the byte-source site.
    @Test
    fun `a DSD byte-source open that returns late is closed, never published`() {
        val clock = Clock()
        val pool = pool(clock)
        val dec = decoder(clock, pool)
        val gate = CountDownLatch(1)
        val pfds = mutableListOf<ParcelFileDescriptor>()
        scriptDsdOpens(writeSyntheticDsf(), blockOn = 2, gate = gate, pfds = pfds) { clock.advanceMs(OPEN_CEILING_MS + 1_000) }

        val result = measure(dec, "content://$AUTH/a.dsf", mime = "audio/dsf")

        assertNull(result)
        assertEquals(MeasureEndReason.STALLED, dec.endReason)
        assertEquals(1, gate.count)
        assertEquals("header parse and the blocked open", 2, BlockingProvider.openCalls.get())

        gate.countDown()
        awaitTrue("permit returned") { pool.freePermits == 2 }
        val late = synchronized(pfds) { pfds[1] }
        awaitTrue("the late byte source's descriptor was closed") { !late.fileDescriptor.valid() }
        assertEquals("nothing was opened after the discard", 2, BlockingProvider.openCalls.get())
        assertEquals(MeasureEndReason.STALLED, dec.endReason)
    }

    // TA1: the DSD byte-source open blocks and the decoder is cancelled from inside the provider; asserts null and
    //      CANCELLED while blocked, and that the late byte source is closed all the same.
    // TA2: a skipped track's late descriptor is closed too.
    // TA3: I20 (cancel releases a DSD open; its late return is closed).
    @Test
    fun `a cancel during a blocked DSD byte-source open is CANCELLED and the late byte source is closed`() {
        val clock = Clock()
        val pool = pool(clock)
        val dec = decoder(clock, pool)
        val gate = CountDownLatch(1)
        val pfds = mutableListOf<ParcelFileDescriptor>()
        scriptDsdOpens(writeSyntheticDsf(), blockOn = 2, gate = gate, pfds = pfds) { dec.cancel() }

        val result = measure(dec, "content://$AUTH/a.dsf", mime = "audio/dsf")

        assertNull(result)
        assertEquals(MeasureEndReason.CANCELLED, dec.endReason)
        assertEquals(1, gate.count)

        gate.countDown()
        awaitTrue("permit returned") { pool.freePermits == 2 }
        val late = synchronized(pfds) { pfds[1] }
        awaitTrue("the late byte source's descriptor was closed") { !late.fileDescriptor.valid() }
    }

    // ---------------------------------------------------------------- I21: the DSD read loop

    /** A finite healthy source: [reads] reads of 640 frames of a sine, then exhausted. */
    private class FiniteSource(private val reads: Int) : PcmFloatSource {
        override val sampleRateHz = 8_000
        override val channelCount = 2
        override val sourceBitDepth = 16
        private var done = 0
        override val isExhausted: Boolean get() = done >= reads
        override fun readInterleaved(target: FloatArray, requestedFrames: Int): Int {
            if (done >= reads) return 0
            val n = minOf(640, requestedFrames)
            for (f in 0 until n) for (c in 0 until 2) target[f * 2 + c] = 0.2f * sin((done * 640 + f) * 0.1f)
            done++
            return n
        }
        override fun close() {}
    }

    private class BlockingSource(private val onRead: () -> Unit) : PcmFloatSource {
        override val sampleRateHz = 8_000
        override val channelCount = 2
        override val sourceBitDepth = 16
        override val isExhausted: Boolean get() = false
        val active = AtomicBoolean(false)
        override fun readInterleaved(target: FloatArray, requestedFrames: Int): Int {
            active.set(true)
            try {
                onRead()
                return 0
            } finally {
                active.set(false)
            }
        }
        override fun close() {}
    }

    private class Closes(private val source: BlockingSource? = null) {
        val unblock = AtomicInteger(0)
        val last = AtomicInteger(0)
        val lastUnderRead = AtomicInteger(0)
        val lastThread = AtomicReference<Thread?>(null)
        val unblockLatch = CountDownLatch(1)
        val lastLatch = CountDownLatch(1)
        val closeUnblock: () -> Unit = { unblock.incrementAndGet(); unblockLatch.countDown() }
        val closeLast: () -> Unit = {
            if (source?.active?.get() == true) lastUnderRead.incrementAndGet()
            lastThread.set(Thread.currentThread())
            last.incrementAndGet()
            lastLatch.countDown()
        }
    }

    private fun bounded(
        inner: PcmFloatSource,
        pool: BoundedCallPool,
        closes: Closes,
        cancel: AtomicBoolean = AtomicBoolean(false),
    ) = BoundedPcmFloatSource(
        inner = inner, pool = pool, ceilingNs = 5_000_000_000L, cancelled = { cancel.get() }, readPriority = null,
        label = "DSD decimator of bounded", closeUnblock = closes.closeUnblock, closeLast = closes.closeLast,
    )

    private fun loop(dec: LoudnessMeasurementDecoder, src: BoundedPcmFloatSource) = dec.runAccumulationLoop(
        source = src, displayName = "bounded", durationMs = 0L, onProgress = {}, fingerprintTap = null,
        networkSourced = false, onCancelledQuiesce = { src.close() },
    )

    // TA1: the real accumulation loop over a bounded source whose inner read advances the clock past the 5 s read
    //      ceiling and blocks; asserts the loop returns null with STALLED while the read is still blocked, that the byte
    //      source close (closeUnblock) was issued and the decimator close (closeLast) was NOT; then, on release,
    //      closeLast runs exactly once on a measure-bounded thread and never under the read.
    // TA2: a DSD byte source stuck in I/O releases the scan, which is charged as a stall; the native decimator is freed
    //      only after the stuck read has left it.
    // TA3: I21 (a blocked DSD read releases the scan) with the same wiring measureDsd builds (the loop's quiesce is the
    //      bounded source's close).
    @Test
    fun `a blocked DSD chunk read ends the loop STALLED, closes the byte source, and frees the decimator only after the read returns`() {
        val clock = Clock()
        val pool = pool(clock)
        val dec = decoder(clock, pool)
        val gate = CountDownLatch(1)
        lateinit var inner: BlockingSource
        inner = BlockingSource { clock.advanceMs(6_000); gate.await() }
        val closes = Closes(inner)
        val src = bounded(inner, pool, closes)

        val result = loop(dec, src)

        assertNull(result)
        assertEquals(MeasureEndReason.STALLED, dec.endReason)
        assertEquals("the read is still blocked", 1, gate.count)
        assertTrue(closes.unblockLatch.await(WAIT_S, TimeUnit.SECONDS))
        assertEquals("the decimator is not closed under the read", 0, closes.last.get())

        gate.countDown()
        assertTrue(closes.lastLatch.await(WAIT_S, TimeUnit.SECONDS))
        awaitTrue("permit returned") { pool.freePermits == 2 }
        assertEquals(1, closes.last.get())
        assertEquals(0, closes.lastUnderRead.get())
        assertTrue(closes.lastThread.get()!!.name.startsWith("measure-bounded"))
    }

    // TA1: the same loop, the inner read cancelling the decode (the bounded source's cancel flag) and blocking; asserts
    //      null with CANCELLED (the decoder's own flag is set by the loop so the wrapper reads it first), and a
    //      deferred decimator close after release.
    // TA2: a supersession mid-chunk releases the scan and is not charged.
    // TA3: I20 / I21 (cancel releases a bounded read; CANCELLED is never a failure).
    @Test
    fun `a cancel during a blocked DSD chunk read ends the loop CANCELLED`() {
        val clock = Clock()
        val pool = pool(clock)
        val dec = decoder(clock, pool)
        val gate = CountDownLatch(1)
        val cancel = AtomicBoolean(false)
        val inner = BlockingSource { cancel.set(true); gate.await() }
        val closes = Closes(inner)
        val src = bounded(inner, pool, closes, cancel)

        val result = loop(dec, src)

        assertNull(result)
        assertEquals(MeasureEndReason.CANCELLED, dec.endReason)
        assertEquals(1, gate.count)

        gate.countDown()
        assertTrue(closes.lastLatch.await(WAIT_S, TimeUnit.SECONDS))
        assertEquals(1, closes.last.get())
    }

    // TA1: the same loop over a pool whose only permit is held; asserts null with REJECTED and no decimator-close left
    //      deferred (the quiesce took the normal path: closeLast ran once).
    // TA2: a scan that finds the pool full gives no verdict on the track and frees its resources.
    // TA3: I20 (a rejected read charges nothing: REJECTED).
    @Test
    fun `a rejected DSD chunk read ends the loop REJECTED`() {
        val clock = Clock()
        val pool = pool(clock, size = 1)
        val entered = CountDownLatch(1)
        val gate = CountDownLatch(1)
        val holder = thread(isDaemon = true) {
            pool.call<Int>(Long.MAX_VALUE, { false }) { entered.countDown(); gate.await(); 0 }
        }
        assertTrue(entered.await(WAIT_S, TimeUnit.SECONDS))
        val dec = decoder(clock, pool)
        val inner = BlockingSource { }
        val closes = Closes(inner)
        val src = bounded(inner, pool, closes)

        val result = loop(dec, src)

        assertNull(result)
        assertEquals(MeasureEndReason.REJECTED, dec.endReason)
        assertTrue(closes.lastLatch.await(WAIT_S, TimeUnit.SECONDS))
        assertEquals(1, closes.last.get())

        gate.countDown()
        holder.join(WAIT_S * 1_000)
    }

    // TA1: a healthy finite source through the bounded source whose closeUnblock (the byte-source close) blocks on a latch
    //      forever; asserts the loop returns a non-null measurement with MEASURED (a measurement that completed is
    //      committed), and that the close the DSD arm calls afterwards returns at once (the byte-source close is queued,
    //      never awaited); closeLast (the native decimator, no I/O) runs inline and is NOT blocked; then releases the
    //      blocked close and asserts it ran.
    // TA2: a descriptor whose close hangs cannot cost the listener a finished measurement or hold the scan.
    // TA3: I20 (a measurement completed before a blocked close is still committed; the byte-source close is never
    //      awaited). Changed in G3a trimmed (C1): closeLast no longer blocks in this test, because with no read in flight
    //      it runs INLINE on the caller (a native decimator close does no I/O), so a latch-blocked closeLast would now
    //      correctly hold the caller; the contract this test proves moved to closeUnblock alone.
    @Test
    fun `a measurement that completed is returned even when the close blocks, and the close is never awaited`() {
        val clock = Clock()
        val pool = pool(clock)
        val dec = decoder(clock, pool)
        val gate = CountDownLatch(1)
        val unblockRan = CountDownLatch(1)
        val lastRan = CountDownLatch(1)
        val src = BoundedPcmFloatSource(
            inner = FiniteSource(reads = 6), pool = pool, ceilingNs = 5_000_000_000L, cancelled = { false },
            readPriority = null, label = "DSD decimator of bounded",
            closeUnblock = { gate.await(); unblockRan.countDown() },
            closeLast = { lastRan.countDown() },
        )

        val result = dec.runAccumulationLoop(
            source = src, displayName = "bounded", durationMs = 0L, onProgress = {}, fingerprintTap = null,
            networkSourced = false, onCancelledQuiesce = { src.close() },
        )
        assertNotNull("the completed measurement is committed", result)
        assertEquals(MeasureEndReason.MEASURED, dec.endReason)

        src.close() // what measureDsd does after the loop: returns at once although the close blocks
        assertEquals("the byte-source close is still blocked, and the caller was not held", 1, gate.count)
        assertEquals("the decimator close ran inline, before close() returned", 0L, lastRan.count)

        gate.countDown()
        assertTrue(unblockRan.await(WAIT_S, TimeUnit.SECONDS))
    }
}
