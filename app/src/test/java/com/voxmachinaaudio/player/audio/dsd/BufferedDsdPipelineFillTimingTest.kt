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

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.TimeUnit

/**
 * Rite of the Shaped Bit, Gate 2-A - `BufferedDsdByteSourcePipeline.Pipeline.startAndAwaitFill` and
 * `fillElapsedNanos`: the first-fill measurement of the modulated session family. Real producer thread
 * over a scripted reader; the clock is injected so no figure here is a wall-clock measurement.
 * Attestation standard: `Doctrine/test_attestation_charter.md`.
 */
class BufferedDsdPipelineFillTimingTest {

    private class ScriptedReader(private val bytesPerCall: Int, private val finite: Boolean = false) : DsdByteReader {
        override val channelCount = 2
        override val dsdRateHz = DsdRate.DSD64.bitRateHz
        override val dsdRate: DsdRate? = DsdRate.DSD64
        override val isSeekable = false
        @Volatile var closed = false
        @Volatile var exhausted = false
        override val isExhausted: Boolean get() = exhausted
        override fun readBytes(output: ByteArray, bytesPerChannel: Int): Int {
            if (bytesPerCall == 0) {
                Thread.sleep(2)
                return 0
            }
            val n = minOf(bytesPerCall, bytesPerChannel)
            if (finite) exhausted = true
            return n
        }
        override fun seekTo(dsdByteOffsetPerChannel: Long) = 0L
        override fun close() { closed = true }
    }

    private fun wrap(reader: DsdByteReader) = BufferedDsdByteSourcePipeline.wrap(
        upstream = reader, channelCount = 2, dsdRateHz = DsdRate.DSD64.bitRateHz, dsdRate = DsdRate.DSD64,
        bufferCapacityFrames = 4096, minReadyFrames = 512, threadName = "fill-timing-test",
    )

    /**
     * TA1 (what tested): A pipeline never started reads `fillElapsedNanos == -1`; started through
     *   `startAndAwaitFill(5, SECONDS, clock)` over a reader that fills the ring, the call returns true and
     *   `fillElapsedNanos` equals the injected clock's second reading minus its first (here 5 000 - 100
     *   = 4 900); the producer was started by the call (thread alive or finished).
     * TA2 (user-observable): The first-fill cost reported for a modulated session is the real
     *   start-to-ready interval, and a pipeline nobody timed reports "not measured", not a made-up figure.
     * TA3 (semantics): The member's KDoc (-1 while unfilled; written only by `startAndAwaitFill`).
     */
    @Test
    fun `a released latch records the injected clock's elapsed time`() {
        val pipeline = wrap(ScriptedReader(bytesPerCall = 1024))
        assertEquals(-1L, pipeline.fillElapsedNanos)
        val readings = ArrayDeque(listOf(100L, 5_000L))
        val released = pipeline.startAndAwaitFill(5, TimeUnit.SECONDS) { readings.removeFirst() }
        try {
            assertTrue(released)
            assertEquals(4_900L, pipeline.fillElapsedNanos)
            assertTrue(readings.isEmpty())
        } finally {
            pipeline.stopAndJoin()
        }
    }

    /**
     * TA1 (what tested): Over a reader that never delivers a byte, `startAndAwaitFill(50, MILLISECONDS)`
     *   returns false, `fillElapsedNanos` stays -1, and the pipeline can still be stopped, which closes
     *   the reader.
     * TA2 (user-observable): A source that cannot fill in time is reported as unfilled (the caller keeps
     *   its own proceed-or-fail policy) and its reader is released on stop - no stuck thread, no leak.
     * TA3 (semantics): The member's KDoc (a timeout leaves the field at -1) and the pipeline's stop contract.
     */
    @Test
    fun `a timeout leaves the field unmeasured and the pipeline stoppable`() {
        val reader = ScriptedReader(bytesPerCall = 0)
        val pipeline = wrap(reader)
        val released = pipeline.startAndAwaitFill(50, TimeUnit.MILLISECONDS)
        assertFalse(released)
        assertEquals(-1L, pipeline.fillElapsedNanos)
        pipeline.stopAndJoin()
        assertTrue(reader.closed)
    }

    /** A ring large enough for the producer's 100 ms chunk (35 280 bytes per channel at DSD64). */
    private fun wrapLarge(reader: DsdByteReader) = BufferedDsdByteSourcePipeline.wrap(
        upstream = reader, channelCount = 2, dsdRateHz = DsdRate.DSD64.bitRateHz, dsdRate = DsdRate.DSD64,
        bufferCapacityFrames = 1 shl 20, minReadyFrames = 512, threadName = "fill-snapshot-test",
    )

    private fun modulating(clockStep: Long): Pair<ModulatingDsdByteReader, ScriptedModulatorUnit> {
        val unit = ScriptedModulatorUnit(channels = 2)
        val clock = java.util.concurrent.atomic.AtomicLong(0L)
        unit.processHook = { clock.addAndGet(clockStep); null }
        val decoder = ScriptedPcmSource(totalFrames = 10_000_000L)
        val reader = ModulatingDsdByteReader(
            decoder = decoder, target = DsdRate.DSD64, feed = decoder,
            modulatorFactory = DsdModulatorFactory { _, _, _ -> unit },
            nanoClock = clock::get,
        )
        return reader to unit
    }

    /**
     * TA1 (what tested): Over a [ModulatingDsdByteReader] (a fake clock that advances 1 000 000 ns per
     *   unit call), the pipeline's `fillSnapshot` is captured at the instant the fill latch releases:
     *   after `startAndAwaitFill` it is non-null, its `bytesProduced` is at least the fill target (512
     *   bytes per channel), its `processNanos` equals 1 000 000 x the unit calls then made and is
     *   positive, `decoderZeroReads` is 0; and the snapshot does NOT change while the producer goes on
     *   (the same object is read again after the ring has had time to fill further): the first release
     *   wins, so the verdict and its figures describe the same instant.
     * TA2 (user-observable): The admission judgement of a modulated launch reads one consistent
     *   reading of the first fill, not counters that kept moving while it was being read.
     * TA3 (semantics): `Pipeline.fillSnapshot` (Gate 2-B ITEM 7: atomic fill snapshot, first release wins).
     *   DECLARED fakes: the scripted unit and decoder, the fake clock.
     */
    @Test
    fun `the fill snapshot is captured at the latch release and does not move afterwards`() {
        val (reader, _) = modulating(clockStep = 1_000_000L)
        val pipeline = wrapLarge(reader)
        try {
            assertTrue(pipeline.startAndAwaitFill(5, TimeUnit.SECONDS))
            val snap = pipeline.fillSnapshot
            assertTrue("a snapshot must exist after a released fill", snap != null)
            snap!!
            assertTrue("bytesProduced covers the fill target: ${snap.bytesProduced}", snap.bytesProduced >= 512L)
            assertTrue(snap.processNanos > 0L)
            assertEquals(0L, snap.processNanos % 1_000_000L)
            assertEquals(0L, snap.decoderZeroReads)
            Thread.sleep(100)
            assertTrue("the snapshot is the same reading", snap === pipeline.fillSnapshot)
            assertEquals(snap, pipeline.fillSnapshot)
        } finally {
            pipeline.stopAndJoin()
        }
    }

    /**
     * TA1 (what tested): Over a [ModulatingDsdByteReader] at DSD64 (the 200 ms warm-up span is 70 560 bytes
     *   per channel, the producer's read chunk 35 280), a pipeline with a 0.5 s fill target (176 400 bytes per
     *   channel) captures `warmupSnapshot` BEFORE the fill latch releases: it is non-null once the fill
     *   has released, its `bytesProduced` is at least the warm-up span and strictly below the fill snapshot's,
     *   its `processNanos` is positive and at most the fill snapshot's, and it is the same object when read
     *   again after the producer has run on (captured once). A pipeline whose fill target (512 bytes) is
     *   reached BEFORE the warm-up span has NO warm-up snapshot, now or after the producer goes on (it is
     *   never captured after the fill snapshot, which would make it a post-fill figure).
     * TA2 (user-observable): The admission verdict's steady-state load is measured from a baseline taken
     *   inside the fill, never from a figure that already includes the whole fill.
     * TA3 (semantics): `Pipeline.warmupSnapshot` (native fixup item 4: load measured over the fill EXCLUDING
     *   the unit's warm-up); `ModulatorCostPolicy.WARMUP_EXCLUDE_NANOS`. DECLARED fakes: the scripted unit
     *   and decoder, the fake clock.
     */
    @Test
    fun `the warm-up snapshot is captured inside the fill, once, and never after the fill snapshot`() {
        val (reader, _) = modulating(clockStep = 1_000_000L)
        val pipeline = BufferedDsdByteSourcePipeline.wrap(
            upstream = reader, channelCount = 2, dsdRateHz = DsdRate.DSD64.bitRateHz, dsdRate = DsdRate.DSD64,
            bufferCapacityFrames = 1 shl 20, minReadyFrames = 176_400, threadName = "warmup-snapshot-test",
        )
        try {
            assertTrue(pipeline.startAndAwaitFill(5, TimeUnit.SECONDS))
            val warm = pipeline.warmupSnapshot
            val fill = pipeline.fillSnapshot
            assertTrue("a warm-up snapshot must exist after a 0.5 s fill", warm != null)
            assertTrue(fill != null)
            warm!!
            fill!!
            assertTrue("warm-up covers its span: ${warm.bytesProduced}", warm.bytesProduced >= 70_560L)
            assertTrue("warm-up precedes the fill: ${warm.bytesProduced} < ${fill.bytesProduced}", warm.bytesProduced < fill.bytesProduced)
            assertTrue(warm.processNanos > 0L && warm.processNanos <= fill.processNanos)
            Thread.sleep(100)
            assertTrue("captured once", warm === pipeline.warmupSnapshot)
        } finally {
            pipeline.stopAndJoin()
        }

        val (reader2, _) = modulating(clockStep = 1_000_000L)
        val early = wrapLarge(reader2)
        try {
            assertTrue(early.startAndAwaitFill(5, TimeUnit.SECONDS))
            assertEquals(null, early.warmupSnapshot)
            Thread.sleep(150)
            assertEquals("never captured after the fill snapshot", null, early.warmupSnapshot)
        } finally {
            early.stopAndJoin()
        }
    }

    /**
     * TA1 (what tested): A pipeline over a reader that is NOT a modulating reader has no fill snapshot
     *   (null) even after its fill releases; a modulating pipeline that never fills in its budget (a
     *   decoder that always returns nothing) also has none (null) - the timeout is judged by the caller on
     *   the live counters - while the reader's live `diagnostics()` remain readable.
     * TA2 (user-observable): Only a modulated launch is judged by its fill; a native or DoP launch is
     *   never touched by this reading.
     * TA3 (semantics): `Pipeline.fillSnapshot` is the modulated family's alone (null elsewhere).
     */
    @Test
    fun `no fill snapshot exists for a non-modulating reader or an unfilled pipeline`() {
        val plain = wrap(ScriptedReader(bytesPerCall = 1024))
        try {
            assertTrue(plain.startAndAwaitFill(5, TimeUnit.SECONDS))
            assertEquals(null, plain.fillSnapshot)
        } finally {
            plain.stopAndJoin()
        }

        val decoder = ScriptedPcmSource(totalFrames = 10_000_000L).also { it.zeroReadsToServe = Int.MAX_VALUE }
        val starved = ModulatingDsdByteReader(
            decoder = decoder, target = DsdRate.DSD64, feed = decoder,
            modulatorFactory = DsdModulatorFactory { _, _, _ -> ScriptedModulatorUnit(channels = 2) },
        )
        val pipeline = wrapLarge(starved)
        try {
            assertFalse(pipeline.startAndAwaitFill(100, TimeUnit.MILLISECONDS))
            assertEquals(null, pipeline.fillSnapshot)
            assertTrue("the live counters are readable at the timeout", starved.diagnostics().decoderZeroReads > 0L)
        } finally {
            pipeline.stopAndJoin()
        }
    }
}
