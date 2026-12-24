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
import com.voxmachinaaudio.player.audio.dsd.DsdDecimator
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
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
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.sin

/**
 * Rite of the Released Measure, G3a trimmed, Logis P0-1 (I21 at the entry point): the REAL
 * [LoudnessMeasurementDecoder.measure] driven on a synthetic DSF, through `measureDsd` into the bounded read loop, with the
 * native decimator replaced by a fake through the decoder's `dsdDecimatorFactory` seam (C13). The loop, the
 * [BoundedPcmFloatSource], the pool and the real [com.voxmachinaaudio.player.audio.dsd.DsdToPcmSource] are all real; the
 * header parse and the byte-source open go through a small content provider onto the fixture file.
 *
 * **What blocks, said plainly.** The byte source the decoder opens is a real stream over a real file and cannot be made to
 * block, so the read is blocked INSIDE THE FAKE DECIMATOR's `process` call. That call runs inside the bounded read (the read
 * is `DsdToPcmSource.readInterleaved` on a pool thread), so it is exactly where a stuck native or I/O read would sit as far
 * as the caller, the ceiling, the cancel path and the split close are concerned. The proof that `closeUnblock` was issued is
 * that the byte-source descriptors opened after the header parse become invalid while the read is still blocked.
 *
 * Deterministic: the ceiling is measured on an injected clock that the blocked `process` advances (no real seconds pass), the
 * pool slice is 5 ms, the fixture is 60 blocks (0.7 s of DSD64, so the gated integrated loudness exists), every wait is
 * `await(10 s)` or a yield-spin that returns at once on the passing path.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class LoudnessMeasurementDecoderDsdBoundedMeasureTest {

    class DsdProvider : ContentProvider() {
        override fun onCreate() = true
        override fun query(uri: Uri, p: Array<out String>?, s: String?, a: Array<out String>?, o: String?): Cursor? = null
        override fun getType(uri: Uri): String? = null
        override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
            val f = file ?: throw FileNotFoundException(uri.toString())
            return ParcelFileDescriptor.open(f, ParcelFileDescriptor.MODE_READ_ONLY).also { pfds += it }
        }
        override fun insert(uri: Uri, values: ContentValues?): Uri? = null
        override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?) = 0
        override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?) = 0

        companion object {
            @Volatile var file: File? = null
            val pfds = CopyOnWriteArrayList<ParcelFileDescriptor>()
        }
    }

    private companion object {
        const val AUTH = "vm.dsd.bounded.measure"
        const val WAIT_S = 10L
        const val BLOCKS = 60
    }

    private class Clock {
        private val ns = AtomicLong(0L)
        fun advanceMs(ms: Long) { ns.addAndGet(ms * 1_000_000L) }
        val reader: () -> Long = { ns.get() }
    }

    /**
     * A decimator that turns every DSD byte into one frame (DSD64 to 352.8 kHz is 8 bits per frame) of a sine. [onProcess]
     * is called with the 1-based call number inside `process`; [readActive] is true exactly while a `process` call is
     * inside it, so a `close` under a live call is counted rather than inferred.
     */
    private class FakeDecimator(
        private val signal: ((Long) -> Float)? = null,
        private val onProcess: (Int) -> Unit,
    ) : DsdDecimator {
        override val bytesPerFrame = 1
        override val leadingTrimFrames = 0
        val calls = AtomicInteger(0)
        val processThreads = CopyOnWriteArrayList<Thread>()
        val readActive = java.util.concurrent.atomic.AtomicBoolean(false)
        val closes = AtomicInteger(0)
        val closesUnderRead = AtomicInteger(0)
        val closeThread = AtomicReference<Thread?>(null)
        val closed = CountDownLatch(1)
        private var phase = 0L

        override fun framesFor(dsdBytes: Int) = dsdBytes / 2

        override fun process(dsdData: ByteArray, dsdBytes: Int, pcmOut: FloatArray, maxOutputFrames: Int): Int {
            val n = calls.incrementAndGet()
            processThreads += Thread.currentThread()
            readActive.set(true)
            try {
                onProcess(n)
                for (f in 0 until maxOutputFrames) {
                    val v = signal?.invoke(phase++) ?: (0.2f * sin((phase++) * 0.05f))
                    pcmOut[f * 2] = v
                    pcmOut[f * 2 + 1] = v
                }
                return maxOutputFrames
            } finally {
                readActive.set(false)
            }
        }

        override fun flush(pcmOut: FloatArray, maxOutputFrames: Int) = 0
        override fun reset() {}
        override fun close() {
            if (readActive.get()) closesUnderRead.incrementAndGet()
            closeThread.set(Thread.currentThread())
            closes.incrementAndGet()
            closed.countDown()
        }
    }

    private val tempFiles = mutableListOf<File>()

    @Before
    fun setUp() {
        Robolectric.setupContentProvider(DsdProvider::class.java, AUTH)
        DsdProvider.pfds.clear()
        DsdProvider.file = writeSyntheticDsf(BLOCKS).also { tempFiles += it }
    }

    @After
    fun tearDown() {
        DsdProvider.file = null
        tempFiles.forEach { it.delete() }
    }

    /** A stereo DSD64 DSF of [blocks] 4096-byte blocks per channel; the header declares exactly that many samples. */
    private fun writeSyntheticDsf(blocks: Int, sampleCount: Long = blocks * 4096L * 8): File {
        val file = File.createTempFile("dsd_bounded_measure", ".dsf")
        val payload = blocks * 4096L * 2
        val dsdChunkSize = 28L
        val fmtChunkSize = 52L
        val dataChunkSize = payload + 12L
        val buf = ByteBuffer.allocate(92 + payload.toInt()).order(ByteOrder.LITTLE_ENDIAN)
        buf.put("DSD ".toByteArray(Charsets.US_ASCII)); buf.putLong(dsdChunkSize)
        buf.putLong(dsdChunkSize + fmtChunkSize + dataChunkSize); buf.putLong(0L)
        buf.put("fmt ".toByteArray(Charsets.US_ASCII)); buf.putLong(fmtChunkSize)
        buf.putInt(1); buf.putInt(0); buf.putInt(2); buf.putInt(2); buf.putInt(2_822_400); buf.putInt(1)
        buf.putLong(sampleCount); buf.putInt(4096); buf.putInt(0)
        buf.put("data".toByteArray(Charsets.US_ASCII)); buf.putLong(dataChunkSize)
        repeat(payload.toInt()) { buf.put(0x69.toByte()) }
        FileOutputStream(file).use { it.write(buf.array()) }
        return file
    }

    private fun pool(clock: Clock) = BoundedCallPool(
        poolSize = 2, closeThreads = 2, closeQueueCap = 8, nanoTime = clock.reader, waitSliceMs = 5L,
    )

    private fun decoder(clock: Clock, pool: BoundedCallPool, fake: FakeDecimator) = LoudnessMeasurementDecoder(
        RuntimeEnvironment.getApplication(),
        nanoTime = clock.reader,
        calls = pool,
        dsdDecimatorFactory = { _, _, _ -> fake },
    )

    private fun measure(dec: LoudnessMeasurementDecoder) = dec.measure(
        uriString = "content://$AUTH/a.dsf", displayName = "dsd-bounded", requestMimeType = "audio/dsf", producerPriority = 5,
    )

    private fun awaitTrue(what: String, cond: () -> Boolean) {
        val deadline = System.nanoTime() + WAIT_S * 1_000_000_000L
        while (!cond()) {
            if (System.nanoTime() > deadline) fail("never held: $what")
            Thread.yield()
        }
    }

    /** Descriptors opened after the header parse's: the byte source's. */
    private fun byteSourceDescriptors(): List<ParcelFileDescriptor> = DsdProvider.pfds.drop(1)

    // TA1: the real measure() on a 60-block DSF with a fake decimator that never blocks; asserts a non-null Result with
    //      decimationDerived and MEASURED, that every decimator call ran on a measure-bounded pool thread (never the
    //      calling thread), that the decimator was closed exactly once, INLINE on the calling thread, never under a read,
    //      and that the byte-source descriptors end closed.
    // TA2: a healthy DSD file is measured exactly as before the bound, and its descriptor and decimator are freed once.
    // TA3: I21 (the normal path through measureDsd into the bounded loop), C1 (inline decimator close), C13 (the seam).
    @Test
    fun `a normal DSD decode through measure is MEASURED with the fake decimator, read on pool threads and closed once inline`() {
        val clock = Clock()
        val pool = pool(clock)
        val fake = FakeDecimator { }
        val dec = decoder(clock, pool, fake)

        val result = measure(dec)

        assertNotNull("a measurement", result)
        assertTrue(result!!.decimationDerived)
        assertEquals(MeasureEndReason.MEASURED, dec.endReason)
        assertTrue("the decimator was driven", fake.calls.get() >= 60)
        assertTrue(
            "every read ran on a pool thread, never the calling thread",
            fake.processThreads.all { it.name.startsWith("measure-bounded") && it !== Thread.currentThread() },
        )
        assertEquals("closed exactly once", 1, fake.closes.get())
        assertSame("closed inline on the calling thread (no read in flight)", Thread.currentThread(), fake.closeThread.get())
        assertEquals(0, fake.closesUnderRead.get())
        awaitTrue("the byte source descriptors were closed") { byteSourceDescriptors().all { !it.fileDescriptor.valid() } }
        assertTrue("a byte source was opened", byteSourceDescriptors().isNotEmpty())
        awaitTrue("permits back") { pool.freePermits == 2 }
    }

    // TA1: the second decimator call (inside the first bounded read) advances the clock past the 5 s read ceiling and blocks
    //      on a latch; asserts measure() returns null with STALLED while that call is still blocked (the caller is
    //      released), the byte-source descriptors were closed (closeUnblock issued) while the decimator is still open;
    //      then releases the call and asserts the decimator is closed exactly once, afterwards, never under a read, on
    //      a pool thread (the stranded read's own).
    // TA2: a DSD source stuck in a read releases the scan, which charges a stall; its descriptor is closed at once and the
    //      native decimator is freed only after the stuck read has left it.
    // TA3: I21 at the entry point (a read blocked past the ceiling releases the caller), I20, the split-close rule.
    @Test
    fun `a DSD read blocked past the ceiling ends measure STALLED, closes the byte source, and frees the decimator only after the read returns`() {
        val clock = Clock()
        val pool = pool(clock)
        val gate = CountDownLatch(1)
        val fake = FakeDecimator { n -> if (n == 2) { clock.advanceMs(6_000); gate.await() } }
        val dec = decoder(clock, pool, fake)

        val result = measure(dec)

        assertNull(result)
        assertEquals(MeasureEndReason.STALLED, dec.endReason)
        assertEquals("the caller was released while the read is still blocked", 1L, gate.count)
        awaitTrue("closeUnblock issued: the byte-source descriptors closed") {
            byteSourceDescriptors().isNotEmpty() && byteSourceDescriptors().all { !it.fileDescriptor.valid() }
        }
        assertEquals("the decimator is still open under the blocked read", 0, fake.closes.get())
        assertTrue(fake.readActive.get())

        gate.countDown()
        assertTrue("the decimator is closed after the read returned", fake.closed.await(WAIT_S, TimeUnit.SECONDS))
        awaitTrue("permits back") { pool.freePermits == 2 }
        assertEquals(1, fake.closes.get())
        assertEquals("never closed under a live read", 0, fake.closesUnderRead.get())
        assertTrue("closed by the stranded read's pool thread", fake.closeThread.get()!!.name.startsWith("measure-bounded"))
        assertEquals("the verdict stands", MeasureEndReason.STALLED, dec.endReason)
    }

    // TA1: the second decimator call cancels the decoder and blocks; asserts measure() returns null with CANCELLED while
    //      the call is blocked (released within a wait slice), the byte-source descriptors closed, the decimator open;
    //      then, on release, the decimator is closed exactly once and never under the read.
    // TA2: a skip or a queue move mid-DSD-read releases the scan at once, charges nothing, and frees its resources in order.
    // TA3: I21 at the entry point (cancel releases a bounded read), I3 (CANCELLED is never a failure), the split-close rule.
    @Test
    fun `a cancel during a blocked DSD read ends measure CANCELLED and the decimator is freed only after the read returns`() {
        val clock = Clock()
        val pool = pool(clock)
        val gate = CountDownLatch(1)
        lateinit var dec: LoudnessMeasurementDecoder
        val fake = FakeDecimator { n -> if (n == 2) { dec.cancel(); gate.await() } }
        dec = decoder(clock, pool, fake)

        val result = measure(dec)

        assertNull(result)
        assertEquals(MeasureEndReason.CANCELLED, dec.endReason)
        assertEquals(1L, gate.count)
        awaitTrue("closeUnblock issued: the byte-source descriptors closed") {
            byteSourceDescriptors().isNotEmpty() && byteSourceDescriptors().all { !it.fileDescriptor.valid() }
        }
        assertEquals("the decimator is still open under the blocked read", 0, fake.closes.get())

        gate.countDown()
        assertTrue(fake.closed.await(WAIT_S, TimeUnit.SECONDS))
        awaitTrue("permits back") { pool.freePermits == 2 }
        assertEquals(1, fake.closes.get())
        assertEquals(0, fake.closesUnderRead.get())
        assertEquals(MeasureEndReason.CANCELLED, dec.endReason)
    }

    // TA1: the real measure() on a 16 s DSF with the real tempo tap, the fake decimator emitting clicks at 120 BPM;
    //      asserts a 0.5 s beat at both ends against the true length, the same head and no tail against a length one
    //      second longer, and that the tap holds the header's own 16 s as the stated total.
    // TA2: a DSD track can be beat matched, under the same length rule as any other.
    // TA3: local contract: the DSD arm feeds the tempo tap and states the header's total to it.
    @Test
    fun `a DSD measure feeds the tempo tap, which estimates from the decimated signal`() {
        val rate = 352_800
        val frames = rate * 16L
        DsdProvider.file = writeSyntheticDsf(blocks = ((frames + 4095) / 4096).toInt(), sampleCount = frames * 8)
            .also { tempFiles += it }
        val random = kotlin.random.Random(3)
        val clicks: (Long) -> Float = { if (it % (rate / 2) < rate / 200) random.nextFloat() - 0.5f else 0f }
        val tap = TempoDecodeTap()
        val clock = Clock()

        val result = decoder(clock, pool(clock), FakeDecimator(clicks) { }).measure(
            uriString = "content://$AUTH/a.dsf", displayName = "dsd-tempo", requestMimeType = "audio/dsf",
            producerPriority = 5, tempoTap = tap,
        )

        assertNotNull(result)
        val estimate = tap.estimate(16_000L)
        assertEquals("$estimate", 0.5, estimate.head.periodSec, 0.001)
        assertEquals("$estimate", 0.5, estimate.tail.periodSec, 0.001)
        assertEquals(estimate.copy(tail = com.voxmachinaaudio.player.audio.assay.BeatGrid.NONE), tap.estimate(17_000L))
        val stated = TempoDecodeTap::class.java.getDeclaredField("statedSeconds").apply { isAccessible = true }
        assertEquals(16.0, stated.getDouble(tap), 1e-9)
    }
}
