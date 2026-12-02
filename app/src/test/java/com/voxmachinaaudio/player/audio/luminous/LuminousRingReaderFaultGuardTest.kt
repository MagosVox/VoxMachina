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

package com.voxmachinaaudio.player.audio.luminous

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Rite of the Luminous Immersion, G3 -- the reader's fault guard (G1 docket; invariant P14): a fault on the managed
 * side of the native read yields an EMPTY frame and never reaches the UI.
 *
 * A modelled source (the injected [LuminousRingSource]) throws on demand; the healthy copy is a valid, empty,
 * current-version header. Plain JVM, no sleeps, no clock: `poll` takes its time as an argument.
 *
 * Not covered: the JNI side's own fencing of C++ exceptions (native tests), and an `Error` that is neither a
 * `LinkageError` nor a `RuntimeException`, which the guard does not catch by design.
 */
class LuminousRingReaderFaultGuardTest {

    private class Source(var behaviour: () -> Unit = {}) : LuminousRingSource {
        var calls = 0
        val seqs = mutableListOf<Long>()

        override fun copySince(seq: Long, buffer: ByteBuffer): Int {
            calls++
            seqs += seq
            behaviour()
            buffer.order(ByteOrder.LITTLE_ENDIAN)
            for (i in 0 until LuminousRingFormat.HEADER_BYTES) buffer.put(i, 0)
            buffer.putInt(LuminousRingFormat.H_VERSION, LuminousRingFormat.FORMAT_VERSION)
            buffer.putInt(LuminousRingFormat.H_ENTRY_COUNT, 0)
            buffer.putInt(LuminousRingFormat.H_EPOCH, 1)
            return 0
        }
    }

    /**
     * TA1 (what tested): a source that throws a `RuntimeException` (an `IllegalStateException`, then a
     *   `NullPointerException`) makes `poll` return a frame with `ok == false`, no entries, an unplaced clock
     *   (NaN), not owned, and does not propagate; the next poll calls the source again with the SAME cursor (a retry,
     *   not a stop) and, the source now healthy, returns `ok == true`.
     * TA2 (user-observable): a one-off native fault leaves the stage drawing a flat line for a frame, never a crash,
     *   and the trace resumes by itself on the next frame.
     * TA3 (semantics): P14 ("a reader fault yields an empty frame; the UI never crashes from the ring"); the
     *   RuntimeException arm is retry-next-poll. NOT covered: the stage's drawing of the empty frame (a device
     *   matter; the frame contract is what is proved).
     */
    @Test
    fun aRuntimeFault_givesAnEmptyFrame_andIsRetriedNextPoll() {
        val src = Source { throw IllegalStateException("modelled managed-side refusal") }
        val reader = LuminousRingReader(source = src)

        val a = reader.poll(1_000_000_000L)
        assertFalse(a.ok)
        assertEquals(0, a.entryCount)
        assertFalse(a.owned)
        assertTrue(a.contentStamp.isNaN())
        assertEquals(1, src.calls)

        src.behaviour = { throw NullPointerException("modelled") }
        val b = reader.poll(1_016_000_000L)
        assertFalse("a second, different RuntimeException is the same", b.ok)
        assertEquals("every poll retried the source", 2, src.calls)

        src.behaviour = {}
        val c = reader.poll(1_032_000_000L)
        assertTrue("the ring answered: the frame is ok again", c.ok)
        assertEquals(3, src.calls)
        assertEquals("the cursor was never advanced by a fault", listOf(0L, 0L, 0L), src.seqs)
    }

    /**
     * TA1 (what tested): a source that throws an `UnsatisfiedLinkError` (a `LinkageError`: the native library will
     *   not link) makes the first `poll` return `ok == false`; thereafter every poll returns `ok == false` with NO
     *   further call of the source (the stop is sticky; a `NoClassDefFoundError` is a `LinkageError` too and is
     *   treated alike); `reset()` clears the stop, and the next poll calls the source again and, healthy, is `ok`.
     * TA2 (user-observable): on a build where the native library cannot load, the immersive stage draws a flat line
     *   and the app does not retry a failing link sixty times a second; after the stage is torn down and rebuilt it
     *   tries once more.
     * TA3 (semantics): P14 and the guard's contract (`linkFailed` sticky, cleared by `reset`, the stage's
     *   `reader.reset()` at each (re)start). NOT covered: that the stage calls `reset()` at start (structural pin in
     *   `LuminousPointHistoryTest`).
     */
    @Test
    fun aLinkageError_isAStickyStop_thatResetClears() {
        val src = Source { throw UnsatisfiedLinkError("modelled: library will not link") }
        val reader = LuminousRingReader(source = src)

        assertFalse(reader.poll(1_000_000_000L).ok)
        assertEquals(1, src.calls)
        for (i in 1..5) {
            val f = reader.poll(1_000_000_000L + i * 16_000_000L)
            assertFalse(f.ok)
            assertEquals(0, f.entryCount)
            assertTrue(f.contentStamp.isNaN())
        }
        assertEquals("a sticky stop makes no further source call", 1, src.calls)

        src.behaviour = {}
        assertFalse("still stopped while healthy: only reset clears it", reader.poll(1_200_000_000L).ok)
        assertEquals(1, src.calls)

        reader.reset()
        val after = reader.poll(1_216_000_000L)
        assertTrue("reset cleared the stop and the ring answered", after.ok)
        assertEquals(2, src.calls)

        val noClass = Source { throw NoClassDefFoundError("modelled") }
        val r2 = LuminousRingReader(source = noClass)
        assertFalse(r2.poll(0L).ok)
        assertFalse(r2.poll(16_000_000L).ok)
        assertEquals("NoClassDefFoundError is a LinkageError: sticky", 1, noClass.calls)
    }
}
