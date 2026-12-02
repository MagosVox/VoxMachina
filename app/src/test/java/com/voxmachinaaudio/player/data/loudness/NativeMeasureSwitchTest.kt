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

import com.voxmachinaaudio.player.audio.PcmFloatSource
import com.voxmachinaaudio.player.audio.assay.FakeLoudnessScanMeterNative
import com.voxmachinaaudio.player.audio.assay.LoudnessAccumulator
import com.voxmachinaaudio.player.audio.assay.LoudnessScanMeterNative
import com.voxmachinaaudio.player.audio.assay.QuickenedMeasureSignals
import com.voxmachinaaudio.player.common.DecodeEndWitness
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * Rite of the Native Measure, lock §2.6, §3 I3 and I5, §6 (JVM): the one switch in
 * [LoudnessMeasurementDecoder.runAccumulationLoop] and the native meter's lifetime, against the real loop body with a
 * [FakeLoudnessScanMeterNative] (its raw state is the Kotlin meter's own, so a native-path result must equal the
 * Kotlin-path result bit for bit).
 *
 * - The switch: at or below 6000 Hz (6000, 5512) the Kotlin meter runs and nothing is created; above it (6001, 8000,
 *   11025, 44100) with the library loaded the native meter is created once and fed every slice; a library that did not
 *   load runs the Kotlin meter; the real bridge on the JVM (where the library never loads) runs the Kotlin meter.
 * - Lifetime: on every exit (measured, cancelled, stalled, rejected, a thrown Exception from the source or from the
 *   native process, a thrown Error, the shape-change failure, a throwing native finish) the handle is destroyed
 *   exactly once, on the loop's own thread, and none is left live; a refused create destroys nothing; on the measured
 *   exit the native finish precedes the destroy, and the result survives the fake's poisoning of every array its
 *   finish wrote.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class NativeMeasureSwitchTest {

    /** A pure-Kotlin source over [x]; [onRead] runs at the start of every read with its 0-based index. */
    private class ArraySource(
        override val sampleRateHz: Int,
        override val channelCount: Int,
        private val x: FloatArray,
        private val stallAfterReads: Int = Int.MAX_VALUE,
        private val shapeChange: Boolean = false,
        private val onRead: (Int) -> Unit = {},
    ) : PcmFloatSource, DecodeEndWitness {
        override val sourceBitDepth = 24
        private var at = 0
        private var reads = 0
        override val isExhausted: Boolean get() = at >= x.size / channelCount
        override val endedAtShapeChange: Boolean get() = shapeChange && isExhausted

        override fun readInterleaved(target: FloatArray, requestedFrames: Int): Int {
            onRead(reads)
            if (reads++ >= stallAfterReads) return 0
            val n = minOf(requestedFrames, x.size / channelCount - at)
            if (n <= 0) return 0
            System.arraycopy(x, at * channelCount, target, 0, n * channelCount)
            at += n
            return n
        }

        override fun close() {}
    }

    private fun music(fs: Int, ch: Int = 2, seconds: Double = 1.3) =
        QuickenedMeasureSignals.make(QuickenedMeasureSignals.Signal.MUSIC, fs, ch, (seconds * fs).toInt() + 37)

    /** A clock that leaps a second per read, so a stall passes its ceiling in a few reads. */
    private class LeapingClock {
        private var now = 0L
        val reader: () -> Long = { now += 1_000_000_000_000L; now }
    }

    private fun decoder(native: LoudnessScanMeterNative, clock: LeapingClock? = null) =
        if (clock == null) LoudnessMeasurementDecoder(RuntimeEnvironment.getApplication(), scanMeterNative = native)
        else LoudnessMeasurementDecoder(RuntimeEnvironment.getApplication(), nanoTime = clock.reader, scanMeterNative = native)

    private class Run(val result: LoudnessMeasurementDecoder.Result?, val endReason: MeasureEndReason, val thrown: Throwable?, val thread: Thread)

    /** Run the real loop on a thread of its own, so the native meter's thread confinement can be read. */
    private fun run(decoder: LoudnessMeasurementDecoder, source: PcmFloatSource, decodeEnd: DecodeEndWitness? = null): Run {
        var result: LoudnessMeasurementDecoder.Result? = null
        var thrown: Throwable? = null
        val t = Thread {
            try {
                result = decoder.runAccumulationLoop(
                    source = source, displayName = "native-measure", durationMs = 0L, onProgress = {},
                    decodeEnd = decodeEnd, onCancelledQuiesce = {},
                )
            } catch (e: Throwable) {
                thrown = e
            }
        }
        t.start()
        t.join(20_000)
        check(!t.isAlive) { "the loop did not end" }
        return Run(result, decoder.endReason, thrown, t)
    }

    /** The all-Kotlin reference: the same loop with a library that never loaded. */
    private fun kotlinReference(fs: Int, x: FloatArray, ch: Int = 2): LoudnessMeasurementDecoder.Result {
        val fake = FakeLoudnessScanMeterNative(fs, loaded = false)
        val r = run(decoder(fake), ArraySource(fs, ch, x))
        assertEquals(0, fake.createCount)
        return checkNotNull(r.result) { "the Kotlin reference measured nothing" }
    }

    private fun assertSameFigures(context: String, expected: LoudnessMeasurementDecoder.Result, actual: LoudnessMeasurementDecoder.Result) {
        assertEquals("$context integrated", expected.integratedLufs.toRawBits(), actual.integratedLufs.toRawBits())
        assertEquals("$context true peak", expected.truePeakDbtp.toRawBits(), actual.truePeakDbtp.toRawBits())
        val e = expected.lowBand
        val a = actual.lowBand
        assertEquals("$context low band presence", e == null, a == null)
        if (e != null && a != null) {
            assertEquals("$context low band", QuickenedMeasureSignals.lowBandFigures(e), QuickenedMeasureSignals.lowBandFigures(a))
        }
    }

    /** Destroyed exactly once, on the loop's thread, nothing left live. */
    private fun assertDestroyedOnce(context: String, fake: FakeLoudnessScanMeterNative, run: Run) {
        assertEquals("$context: one create", 1, fake.createCount)
        assertEquals("$context: one destroy", 1, fake.destroyCount)
        assertEquals("$context: nothing left live", 0, fake.liveCount)
        assertSame("$context: created on the loop's thread", run.thread, fake.createThreads.single())
        assertSame("$context: destroyed on the loop's thread", run.thread, fake.destroyThreads.single())
    }

    // ── The switch ─────────────────────────────────────────────────────────────────────

    @Test
    fun `at or below 6000 Hz the Kotlin meter runs and no native meter is created`() {
        for (fs in intArrayOf(6_000, 5_512)) {
            val fake = FakeLoudnessScanMeterNative(fs, loaded = true)
            val r = run(decoder(fake), ArraySource(fs, 2, music(fs)))
            assertNotNull("$fs Hz measured", r.result)
            assertEquals("$fs Hz: no native create", 0, fake.createCount)
            assertEquals("$fs Hz: no native process", 0, fake.processCalls)
        }
    }

    @Test
    fun `above 6000 Hz with the library loaded the native meter runs every slice and gives the Kotlin figures`() {
        for (fs in intArrayOf(6_001, 8_000, 11_025, 44_100)) {
            val x = music(fs)
            val expected = kotlinReference(fs, x)
            val fake = FakeLoudnessScanMeterNative(fs, loaded = true)
            val r = run(decoder(fake), ArraySource(fs, 2, x))
            assertEquals("$fs Hz measured", MeasureEndReason.MEASURED, r.endReason)
            assertDestroyedOnce("$fs Hz", fake, r)
            val slices = (x.size / 2 + fs * 80 / 1000 - 1) / (fs * 80 / 1000)
            assertEquals("$fs Hz: every slice through the native meter", slices, fake.processCalls)
            assertEquals("$fs Hz: one native finish", 1, fake.finishCalls)
            assertSameFigures("$fs Hz", expected, checkNotNull(r.result))
        }
    }

    @Test
    fun `six channels at 96 kHz through the native meter give the Kotlin figures`() {
        val fs = 96_000
        val x = music(fs, ch = 6, seconds = 0.9)
        val expected = kotlinReference(fs, x, ch = 6)
        val fake = FakeLoudnessScanMeterNative(fs)
        val r = run(decoder(fake), ArraySource(fs, 6, x))
        assertDestroyedOnce("96k 6ch", fake, r)
        assertSameFigures("96k 6ch", expected, checkNotNull(r.result))
    }

    @Test
    fun `a library that did not load runs the Kotlin meter`() {
        val fs = 44_100
        val fake = FakeLoudnessScanMeterNative(fs, loaded = false)
        val r = run(decoder(fake), ArraySource(fs, 2, music(fs)))
        assertNotNull(r.result)
        assertEquals("the load was asked", 1, fake.isLoadedCalls)
        assertEquals("nothing created", 0, fake.createCount)
    }

    @Test
    fun `the real bridge on the JVM, where its library never loads, runs the Kotlin meter`() {
        val fs = 11_025
        val x = music(fs)
        val expected = kotlinReference(fs, x)
        val r = run(LoudnessMeasurementDecoder(RuntimeEnvironment.getApplication()), ArraySource(fs, 2, x))
        assertEquals(MeasureEndReason.MEASURED, r.endReason)
        assertSameFigures("real bridge", expected, checkNotNull(r.result))
    }

    // ── Lifetime ───────────────────────────────────────────────────────────────────────

    @Test
    fun `measured - the finish precedes the one destroy and the result survives the poisoned arrays`() {
        val fs = 11_025
        val x = music(fs)
        val expected = kotlinReference(fs, x)
        val fake = FakeLoudnessScanMeterNative(fs)
        val r = run(decoder(fake), ArraySource(fs, 2, x))
        assertDestroyedOnce("measured", fake, r)
        val h = fake.destroyedHandles.single()
        assertEquals(listOf("finish:$h", "destroy:$h"), fake.events)
        assertSameFigures("after destroy", expected, checkNotNull(r.result))
    }

    @Test
    fun `cancelled mid-stream - destroyed once`() {
        val fs = 11_025
        val fake = FakeLoudnessScanMeterNative(fs)
        val d = decoder(fake)
        fake.onProcess = { if (it == 2) d.cancel() }
        val r = run(d, ArraySource(fs, 2, music(fs)))
        assertNull(r.result)
        assertEquals(MeasureEndReason.CANCELLED, r.endReason)
        assertEquals("no finish on a cancel", 0, fake.finishCalls)
        assertDestroyedOnce("cancelled", fake, r)
    }

    @Test
    fun `stalled - destroyed once`() {
        val fs = 11_025
        val fake = FakeLoudnessScanMeterNative(fs)
        val r = run(decoder(fake, LeapingClock()), ArraySource(fs, 2, music(fs), stallAfterReads = 3))
        assertNull(r.result)
        assertEquals(MeasureEndReason.STALLED, r.endReason)
        assertDestroyedOnce("stalled", fake, r)
    }

    @Test
    fun `rejected read - destroyed once`() {
        val fs = 11_025
        val fake = FakeLoudnessScanMeterNative(fs)
        val r = run(decoder(fake), ArraySource(fs, 2, music(fs)) { if (it == 3) throw BoundedCallException.Rejected() })
        assertNull(r.result)
        assertEquals(MeasureEndReason.REJECTED, r.endReason)
        assertDestroyedOnce("rejected", fake, r)
    }

    @Test
    fun `an Exception from the source - failed, destroyed once`() {
        val fs = 11_025
        val fake = FakeLoudnessScanMeterNative(fs)
        val r = run(decoder(fake), ArraySource(fs, 2, music(fs)) { if (it == 3) throw java.io.IOException("read failed") })
        assertNull(r.result)
        assertEquals(MeasureEndReason.FAILED, r.endReason)
        assertDestroyedOnce("source exception", fake, r)
    }

    @Test
    fun `an Exception from the native process - failed, destroyed once`() {
        val fs = 11_025
        val fake = FakeLoudnessScanMeterNative(fs).apply {
            processFailure = IllegalStateException("loudness scan meter: no such handle")
            processFailureAt = 2
        }
        val r = run(decoder(fake), ArraySource(fs, 2, music(fs)))
        assertNull(r.result)
        assertEquals(MeasureEndReason.FAILED, r.endReason)
        assertDestroyedOnce("native exception", fake, r)
    }

    @Test
    fun `an Error from the native process - it propagates, destroyed once`() {
        val fs = 11_025
        val error = object : Error("native meter error") {}
        val fake = FakeLoudnessScanMeterNative(fs).apply {
            processFailure = error
            processFailureAt = 2
        }
        val r = run(decoder(fake), ArraySource(fs, 2, music(fs)))
        assertSame("the Error propagates", error, r.thrown)
        assertDestroyedOnce("native error", fake, r)
    }

    @Test
    fun `an Error from the source - it propagates, destroyed once`() {
        val fs = 11_025
        val error = object : Error("source error") {}
        val fake = FakeLoudnessScanMeterNative(fs)
        val r = run(decoder(fake), ArraySource(fs, 2, music(fs)) { if (it == 1) throw error })
        assertSame("the Error propagates", error, r.thrown)
        assertDestroyedOnce("source error", fake, r)
    }

    @Test
    fun `a stream that ended at a change of shape - failed, destroyed once`() {
        val fs = 11_025
        val fake = FakeLoudnessScanMeterNative(fs)
        val source = ArraySource(fs, 2, music(fs), shapeChange = true)
        val r = run(decoder(fake), source, decodeEnd = source)
        assertNull(r.result)
        assertEquals(MeasureEndReason.FAILED, r.endReason)
        assertDestroyedOnce("shape change", fake, r)
    }

    @Test
    fun `a throwing native finish - destroyed once`() {
        val fs = 11_025
        val inner = FakeLoudnessScanMeterNative(fs)
        val throwingFinish = object : LoudnessScanMeterNative by inner {
            override fun finish(handle: Long, openFramesSeen: IntArray, openKSums: DoubleArray, openSeriesSums: DoubleArray, peaks: DoubleArray): Int =
                throw IllegalStateException("loudness scan meter: finish failed")
        }
        val r = run(decoder(throwingFinish), ArraySource(fs, 2, music(fs)))
        assertNull("a failed finish is not a measurement", r.result)
        assertDestroyedOnce("throwing finish", inner, r)
    }

    @Test
    fun `a create the native side refuses destroys nothing and measures nothing`() {
        val fs = 11_025
        val fake = FakeLoudnessScanMeterNative(fs).apply { createFailure = IllegalArgumentException("design refused") }
        val r = run(decoder(fake), ArraySource(fs, 2, music(fs)))
        assertNull(r.result)
        assertEquals(MeasureEndReason.FAILED, r.endReason)
        assertEquals(0, fake.createCount)
        assertEquals(0, fake.destroyCount)
        assertEquals(0, fake.processCalls)
    }

    // ── Bite: the fake's poison reaches a result that was not copied out ───────────────

    @Test
    fun `the poison bites - arrays the native finish wrote are overwritten at destroy`() {
        val fs = 11_025
        val fake = FakeLoudnessScanMeterNative(fs)
        val design = LoudnessAccumulator(2, fs, measureLowBand = true)
        val h = fake.create(2, 882, design.blockFrames, design.hopFrames, design.ringCapacity, 2, 3, IntArray(45) { 1 }, DoubleArray(225), DoubleArray(48), IntArray(4), DoubleArray(10), 31, 8)
        val peaks = DoubleArray(9)
        fake.process(h, music(fs, seconds = 0.5), (0.5 * fs).toInt(), IntArray(8), DoubleArray(16), DoubleArray(8 * 31))
        fake.finish(h, IntArray(design.ringCapacity), DoubleArray(design.ringCapacity * 2), DoubleArray(design.ringCapacity * 31), peaks)
        assertTrue("the finish wrote a finite peak", peaks[0].isFinite() && peaks[0] > 0.0)
        fake.destroy(h)
        assertTrue("destroy poisoned the peaks it had written", peaks.all { it.isNaN() })
    }
}
