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

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * Rite of the Unfolded Descent, G2-B (contract 11.10 items 3, 4, 6, 8): the same-format JOIN state machine of [DsdToPcmSource] (HOLD, the crossing record N_A, the truncated read, the containment of a failing
 * incoming track), proved on the plain JVM through the G2-A decimator seam with [JoinDecimator] (byte- and history-dependent) and [ExtendableDsdReader] (the reader beneath the source, extended at the crossing).
 * The engine lane only: the heretical twin and the loudness lane construct the source with `holdPermitted = false` and never HOLD.
 * Each test carries TA1 (the mechanical assertion), TA2 (what a listener loses), TA3 (the invariant it binds), per Doctrine/test_attestation_charter.md.
 */
class DsdToPcmSourceJoinTest {

    private data class Shape(val rate: DsdRate, val outHz: Int, val bpf: Int)

    private val shapes = listOf(
        Shape(DsdRate.DSD64, 352_800, 1),
        Shape(DsdRate.DSD128, 352_800, 2),
        Shape(DsdRate.DSD512, 705_600, 4),
    )

    private class Rig(val source: DsdToPcmSource, val reader: ExtendableDsdReader, val dec: JoinDecimator, val factoryCalls: IntArray)

    private fun rig(
        shape: Shape,
        endBytes: Int,
        channels: Int = 2,
        trim: Int = 156,
        hold: Boolean = true,
        script: List<Int> = emptyList(),
        failFrom: Int = Int.MAX_VALUE,
        flushCap: Int = Int.MAX_VALUE,
        failWithoutExtension: Boolean = false,
    ): Rig {
        val reader = ExtendableDsdReader(channels, endBytes, script, shape.rate, failFrom, failWithoutExtension)
        val dec = JoinDecimator(channels, shape.bpf, trim, flushCap)
        val calls = intArrayOf(0)
        val src = DsdToPcmSource(reader, DsdBitOrder.MSB_FIRST, shape.outHz, hold) { _, _, _ -> calls[0]++; dec }
        return Rig(src, reader, dec, calls)
    }

    /** Reads `request`-frame calls until one returns 0 (a HOLD, the pending boundary, or the end); returns the interleaved samples. */
    private fun readUntilZero(r: Rig, request: Int): FloatArray {
        val ch = r.source.channelCount
        val buf = FloatArray(request * ch)
        val out = ArrayList<Float>()
        var guard = 0
        while (guard++ < 1_000_000) {
            val n = r.source.readInterleaved(buf, request)
            for (i in 0 until n * ch) out.add(buf[i])
            if (n == 0) return out.toFloatArray()
        }
        fail("never answered 0")
        return FloatArray(0)
    }

    /** The whole stream from a source that was never held: drains to exhaustion. */
    private fun drainToEnd(r: Rig, request: Int): FloatArray {
        val out = ArrayList<Float>()
        val ch = r.source.channelCount
        val buf = FloatArray(request * ch)
        var guard = 0
        while (guard++ < 1_000_000) {
            val n = r.source.readInterleaved(buf, request)
            for (i in 0 until n * ch) out.add(buf[i])
            assertTrue("a read returned 0 before the source was exhausted", n > 0 || r.source.isExhausted)
            if (r.source.isExhausted) return out.toFloatArray()
        }
        fail("never exhausted")
        return FloatArray(0)
    }

    // TA1: for each rate shape (1, 2, 4 DSD bytes per output frame; permitted source, trim 156) a stereo track A of 10_001 bytes per channel is read in 777-frame calls until one answers 0; asserts the source is HOLDING
    //      with isExhausted FALSE, that the decimator was never flushed (flushBegins 0), reset (0 resets) or closed, the reader was not closed, and deliveredFrames equals floor(10_001 / bpf) - 156 (the frames of A
    //      that left the filter); then ten further reads each answer 0 and still no flush begins and the state is unchanged (a HOLD is stable, not a retry loop).
    // TA2: at the end of track A the player does not yet know whether track B will follow in the same format; the filter is kept warm and A's last half-window is not thrown away or played as a ramp-down, so the
    //      join can be seamless when B arrives (and ends cleanly when it does not).
    // TA3: contract 11.10 item 4 (HOLD: neither flushes nor exhausts; returns 0 with isExhausted=false); the G2-A KDoc rule it amends ("never 0 unless exhausted"), now pinned here as amended.
    @Test
    fun `a permitted source HOLDs at the end of its bytes without flushing or exhausting`() {
        for (shape in shapes) {
            val bytes = 10_001
            val r = rig(shape, bytes)
            readUntilZero(r, 777)
            val label = "bpf ${shape.bpf}"
            assertTrue("$label: holding", r.source.isHolding)
            assertFalse("$label: not exhausted", r.source.isExhausted)
            assertEquals("$label: no flush", 0, r.dec.flushBegins)
            assertEquals("$label: no reset", 0, r.dec.resets)
            assertEquals("$label: decimator open", 0, r.dec.closeCount)
            assertEquals("$label: reader open", 0, r.reader.closeCount)
            assertEquals("$label: delivered", (bytes / shape.bpf - 156).toLong(), r.source.deliveredFrames)
            val buf = FloatArray(777 * 2)
            repeat(10) {
                assertEquals("$label: a HOLD answers 0", 0, r.source.readInterleaved(buf, 777))
                assertTrue(r.source.isHolding)
                assertFalse(r.source.isExhausted)
            }
            assertEquals(0, r.dec.flushBegins)
            assertEquals(0, r.dec.flushCalls)
            assertEquals("$label: the HOLD read no further byte", bytes, r.reader.pos)
        }
    }

    // TA1: for each rate shape and for A and B lengths that ARE and ARE NOT whole frames (A = 9_000, 9_001, 9_003 bytes per channel at the shape's bytes-per-frame; B = 7_000 and 7_001), on a stereo decimator with
    //      a trim of 156, the join is run in 777-frame reads: A to its HOLD, the reader extended to A+B (the crossing as the decimator sees it), crossHold(), then read on. Asserts (1) N_A: the A section ends at EXACTLY
    //      floor(A / bpf) delivered frames (the read that reaches it is SHORT, returns exactly the frames up to N_A and not one more, and takeBoundary() is true once, false again), so the straddling frame is B's;
    //      (2) the next read before takeBoundary() answers 0 with the source not exhausted; (3) the WHOLE joined stream (A section then B section) equals, sample for sample, the stream of one reader over the
    //      byte concatenation A+B with no HOLD at all (I5 (a)); (4) the total is floor((A+B)/bpf) + (1 if (A+B) is not a whole frame) frames; (5) NO RESET, ONE flush (flushBegins 1, at the very end), trim not re-armed
    //      (the whole equality would break), the decimator factory was called ONCE (the join builds zero new decimators), decimator closed 0 times before close().
    // TA2: at a gapless DSD join track B continues the filter that track A ran: no click, no gap, no dropped or doubled sample at the boundary, whether or not the first track's length is a whole number of filter
    //      frames, and the sample that straddles the boundary plays as the incoming track's first.
    // TA3: Rite of the Unfolded Descent I5 (a) (one-stream decimation equals the byte concatenation); I3 (a join builds no new decimator); contract 11.10 item 3 (N_A = delivered_at_cross + leadingTrimFrames, exact for
    //      lengths that are and are not divisible by bytesPerFrame; the straddling frame goes to B; no reset, flush or trim re-arm at a join) and item 8 (the plain-JVM proof list).
    @Test
    fun `a crossed HOLD joins exactly at N_A and equals the one stream decimation of the byte concatenation`() {
        for (shape in shapes) for (lenA in listOf(9_000, 9_001, 9_003)) for (lenB in listOf(7_000, 7_001)) for (script in listOf(emptyList<Int>(), List(4_000) { 1_000 })) {
            val label = "bpf ${shape.bpf} A=$lenA B=$lenB script=${script.firstOrNull()}"
            val joined = rig(shape, lenA, script = script)
            val head = readUntilZero(joined, 777)
            assertTrue("$label: HOLD", joined.source.isHolding)
            val nA = (lenA / shape.bpf).toLong()
            assertEquals("$label: delivered before the crossing", nA - 156, joined.source.deliveredFrames)
            assertEquals(head.size / 2, joined.source.deliveredFrames.toInt())

            joined.reader.extendTo(lenA + lenB)
            joined.source.crossHold()
            assertFalse("$label: the HOLD is crossed", joined.source.isHolding)
            val buf = FloatArray(777 * 2)
            val out = ArrayList<Float>()
            head.forEach { out.add(it) }
            // Read until the boundary is reached: that read is SHORT and lands on N_A exactly.
            var atBoundary = false
            var guard = 0
            while (!atBoundary && guard++ < 100_000) {
                val n = joined.source.readInterleaved(buf, 777)
                for (i in 0 until n * 2) out.add(buf[i])
                if (joined.source.deliveredFrames == nA) {
                    atBoundary = true
                    assertTrue("$label: the read that reaches N_A is short (the straddling remainder is B's)", n in 1..777)
                }
            }
            assertTrue("$label: the boundary was reached", atBoundary)
            assertEquals("$label: the A section is exactly N_A frames", nA, (out.size / 2).toLong())
            assertEquals("$label: the pending boundary answers 0, not exhausted", 0, joined.source.readInterleaved(buf, 777))
            assertFalse(joined.source.isExhausted)
            assertTrue("$label: takeBoundary once", joined.source.takeBoundary())
            assertFalse("$label: takeBoundary only once", joined.source.takeBoundary())
            // B's own end is a HOLD again (the source is permitted): the producer would end it; here the test does.
            out.addAll(readUntilZero(joined, 777).toList())
            assertTrue("$label: B's end HOLDs", joined.source.isHolding)
            joined.source.endHold()
            out.addAll(drainToEnd(joined, 777).toList())

            val whole = rig(shape, lenA + lenB, hold = false, script = script)
            val expected = drainToEnd(whole, 777)
            assertEquals(label, expected.size, out.size)
            assertArrayEquals("$label: the join differs from the byte concatenation", expected, out.toFloatArray(), 0f)
            val total = (lenA + lenB) / shape.bpf + (if ((lenA + lenB) % shape.bpf != 0) 1 else 0)
            assertEquals("$label: total frames", total, out.size / 2)
            assertEquals("$label: no reset", 0, joined.dec.resets)
            assertEquals("$label: one flush, at the end", 1, joined.dec.flushBegins)
            assertEquals("$label: the join built no decimator", 1, joined.factoryCalls[0])
            assertEquals("$label: the decimator lives on", 0, joined.dec.closeCount)
        }
    }

    // TA1: HOLD expiry. A permitted source with 9_001 bytes per channel HOLDs; endHold() makes the rest of its reads the flush tail: the tail is drained over many calls (flushCap 11), flushBegins is exactly 1, the source
    //      exhausts only after the flush answered 0, the stream delivered equals, sample for sample, the stream of the SAME bytes through a source that was never held (holdPermitted = false), a read after the end
    //      answers 0 and begins no further flush, and a second endHold() (no HOLD any more) throws IllegalStateException; crossHold() without a hold throws too.
    // TA2: when no same-format track follows, the last track of a queue (or one followed by a different format) ends as every DSD track always did: its tail is played in full and the stream ends cleanly, once.
    // TA3: contract 11.10 item 4 ("HOLD ends in a staged ticket (cross) or in flush+EOS ... on cancel or stop"); G2-A I2(d) (the last source sample leaves the filter before isExhausted); fail-closed.
    @Test
    fun `an expired HOLD flushes exactly once and the stream ends`() {
        for (shape in shapes) {
            val label = "bpf ${shape.bpf}"
            val held = rig(shape, 9_001, flushCap = 11)
            val head = readUntilZero(held, 500)
            assertTrue(held.source.isHolding)
            held.source.endHold()
            assertFalse(held.source.isHolding)
            val tail = drainToEnd(held, 5)
            assertEquals("$label: one flush", 1, held.dec.flushBegins)
            assertTrue("$label: the flush took many calls", held.dec.flushCalls > 3)
            assertEquals(0, held.dec.lastFlushResult)
            assertTrue(held.source.isExhausted)
            val callsAtEnd = held.dec.flushCalls
            assertEquals(0, held.source.readInterleaved(FloatArray(20), 10))
            assertEquals("$label: no further flush after the end", callsAtEnd, held.dec.flushCalls)

            val plain = rig(shape, 9_001, hold = false, flushCap = 11)
            val expected = drainToEnd(plain, 500)
            assertArrayEquals("$label: the held-then-expired stream equals the never-held stream", expected, head + tail, 0f)
            try { held.source.endHold(); fail("a second endHold must throw") } catch (_: IllegalStateException) { }
            try { held.source.crossHold(); fail("crossHold without a hold must throw") } catch (_: IllegalStateException) { }
        }
    }

    // TA1: a source built WITHOUT permission (the default, which is what the heretical twin's lane and the loudness lane construct) reaches the end of its bytes, flushes at once and exhausts: isHolding is never true at any
    //      read, flushBegins is 1, a read never answers 0 before exhaustion (the G2-A rule is intact for it), and crossHold()/endHold() throw. A permitted source whose track is SHORTER THAN ITS LEADING TRIM (100 bytes
    //      against a trim of 156) does not HOLD either: it flushes and delivers exactly its own 100 frames, because a track that ends inside its trim has no filter state worth continuing.
    // TA2: a track played through the processing-active lane, or measured for loudness, ends exactly as before: no stalled read at its end, no half-held filter, no waiting for a successor that cannot come.
    // TA3: contract 11.10 item 4 ("Only the engine BufferedDsdPcmPipeline producer may host a HOLD-capable source. The heretical twin and the loudness lane never enter HOLD, by construction and by test");
    //      G2-A "never 0 unless exhausted" for every non-HOLD host; "A shorter than K plus a chunk is refused as a continuation" (the trim half).
    @Test
    fun `an unpermitted source never holds and a track shorter than its trim is not a hold`() {
        for (shape in shapes) {
            val r = rig(shape, 9_001, hold = false)
            val ch = 2
            val buf = FloatArray(777 * ch)
            var guard = 0
            while (!r.source.isExhausted && guard++ < 100_000) {
                val n = r.source.readInterleaved(buf, 777)
                assertFalse("never HOLDing", r.source.isHolding)
                assertTrue("a read returned 0 before the end", n > 0 || r.source.isExhausted)
            }
            assertEquals(1, r.dec.flushBegins)
            try { r.source.crossHold(); fail("crossHold on an unpermitted source must throw") } catch (_: IllegalStateException) { }
            try { r.source.endHold(); fail("endHold on an unpermitted source must throw") } catch (_: IllegalStateException) { }

            val tiny = rig(Shape(DsdRate.DSD64, 352_800, 1), 100, trim = 156, hold = true)
            val delivered = drainToEnd(tiny, 33)
            assertFalse(tiny.source.isHolding)
            assertEquals("a track shorter than the trim flushes and delivers its own frames", 100, delivered.size / 2)
            assertEquals(1, tiny.dec.flushBegins)
        }
    }

    // TA1: containment. After the crossing the incoming track's reader FAILS on its first read (failFromIndex = A's length): the source ends the stream AT N_A: it flushes A's tail (the seed-padded tail the outgoing
    //      track would have had without a successor), delivers exactly N_A = floor(A/bpf) frames in all, equal sample for sample to a never-held source over A's bytes alone (the outgoing track is not truncated by
    //      B's failure, A is whole), is exhausted at N_A and begins one flush (the failure is LOGGED at the catch site, which `DsdJoinReadFailureLogTest` pins; the write-only `joinReadFailure` field was cut at the G2-B cure). A failure BEFORE any crossing (a plain source, a throwing reader) still propagates out of the read.
    // TA2: if the next track's file turns out to be unreadable at the moment the player moves on, the track that is ending still plays to its last sample and the music stops cleanly there; nothing of the ending track
    //      is cut and no noise is played.
    // TA3: contract 11.10 item 6 ("After the crossing, a B read error ends the stream at the marker and never truncates A"); L3 (no content is cut off).
    @Test
    fun `a failing incoming track ends the stream at N_A with the outgoing track whole`() {
        for (shape in shapes) for (lenA in listOf(9_000, 9_001)) {
            val label = "bpf ${shape.bpf} A=$lenA"
            val r = rig(shape, lenA, failFrom = lenA)
            val head = readUntilZero(r, 777)
            assertTrue(r.source.isHolding)
            r.reader.extendTo(lenA + 4_000)
            r.source.crossHold()
            val out = ArrayList<Float>()
            head.forEach { out.add(it) }
            val buf = FloatArray(777 * 2)
            var guard = 0
            while (!r.source.isExhausted && guard++ < 1_000) {
                val n = r.source.readInterleaved(buf, 777)
                for (i in 0 until n * 2) out.add(buf[i])
            }
            assertTrue("$label: the stream ended", r.source.isExhausted)
            assertEquals("$label: exactly N_A frames", lenA / shape.bpf, out.size / 2)
            assertEquals(1, r.dec.flushBegins)
            val plain = rig(shape, lenA, hold = false)
            // A alone completes a carried partial frame (ceil(A / bpf) frames); the join counts A as floor(A / bpf) (the declared target), the straddler being the incoming track's.
            assertArrayEquals("$label: A is whole and equal to its never-joined stream", drainToEnd(plain, 777).copyOf(out.size), out.toFloatArray(), 0f)
        }

        val plainThrow = rig(shapes[0], 5_000, hold = false, failFrom = 100, failWithoutExtension = true)
        try {
            readUntilZero(plainThrow, 64)
            fail("a read failure with no crossing must propagate")
        } catch (_: java.io.IOException) { }
    }

    // TA1: seeks around the join. (1) A seek during a HOLD ends it: holding false, deliveredFrames 0, the decimator reset once, the trim re-armed (the first frame delivered afterwards is decimator frame 156 of its new
    //      life, by value equal to the first frame of a fresh source seeked the same way), the source not exhausted and reads resume. (2) A seek AFTER the crossing and BEFORE the boundary clears the record: takeBoundary()
    //      is false afterwards and the pending boundary does not reappear. (3) A seek after the boundary was taken is a NORMAL seek (reset once, trim re-armed): the K transient of I5 (b), not a join.
    // TA2: seeking while a track is ending or just after a gapless join behaves exactly like a seek anywhere: the music resumes at the new position with the filter's short, bounded warm-up, and no ghost boundary from
    //      the old position fires later.
    // TA3: contract 11.10 item 5 and 11 ("A seek after the commit is a normal seek, with the K transient"; every edit in the window takes the restart-cold route); I5 (b); G2-A "seekTo clears the flush and trim state".
    @Test
    fun `a seek ends a HOLD clears a pending crossing and after the boundary is a normal seek`() {
        val shape = shapes[1]
        // (1) during a HOLD
        val h = rig(shape, 9_000, script = emptyList())
        readUntilZero(h, 777)
        assertTrue(h.source.isHolding)
        h.source.seekTo(4_000)
        assertFalse(h.source.isHolding)
        assertEquals(0L, h.source.deliveredFrames)
        assertEquals(1, h.dec.resets)
        assertFalse(h.source.isExhausted)
        val after = readUntilZero(h, 777)
        val fresh = rig(shape, 9_000)
        fresh.source.seekTo(4_000)
        assertArrayEquals("a seek out of a HOLD equals a fresh seek", readUntilZero(fresh, 777), after, 0f)

        // (2) after the crossing, before the boundary
        val c = rig(shape, 9_000)
        readUntilZero(c, 777)
        c.reader.extendTo(16_000)
        c.source.crossHold()
        c.source.readInterleaved(FloatArray(10 * 2), 10)
        c.source.seekTo(2_000)
        assertFalse("no ghost boundary", c.source.takeBoundary())
        readUntilZero(c, 777)
        assertFalse("no boundary reappears", c.source.takeBoundary())

        // (3) after the boundary is taken
        val d = rig(shape, 9_000)
        readUntilZero(d, 777)
        d.reader.extendTo(16_000)
        d.source.crossHold()
        var guard = 0
        val buf = FloatArray(777 * 2)
        while (!d.source.takeBoundary() && guard++ < 10_000) d.source.readInterleaved(buf, 777)
        assertTrue("the boundary was taken", guard < 10_000)
        val resetsBefore = d.dec.resets
        d.source.seekTo(1_000)
        assertEquals("a seek after the boundary is a normal seek: one reset", resetsBefore + 1, d.dec.resets)
        val n = d.source.readInterleaved(buf, 777)
        assertTrue(n > 0)
        assertFalse(d.source.isHolding)
    }
}
