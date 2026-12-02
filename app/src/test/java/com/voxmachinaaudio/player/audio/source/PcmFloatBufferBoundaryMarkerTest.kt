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

package com.voxmachinaaudio.player.audio.source

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Rite of the Unfolded Descent, G2-B: the track-boundary MARKER of [PcmFloatBuffer] and the read truncation of [BufferedPcmFloatSource], on the plain JVM.
 * A same-format gapless join continues ONE decimator, so track A and track B share one ring; the producer records the boundary as an absolute write index and the consumer's read stops there until the
 * swappable above commits its staged continuation ([PcmFloatBuffer.consumeBoundary]). The ring is a small one (capacity 16 frames, mono or stereo) so the writes wrap many times, and every frame carries its
 * own absolute index as its value so a misplaced boundary shows as a wrong value, not merely a wrong count. No native library; no peer code (L7).
 * Each test carries TA1 (the mechanical assertion), TA2 (what a listener loses), TA3 (the invariant it binds), per Doctrine/test_attestation_charter.md.
 */
class PcmFloatBufferBoundaryMarkerTest {

    private val channels = 2
    private fun format() = SourceFormat(sampleRateHz = 352_800, channelCount = channels, sourceBitDepth = 32)

    /** Writes frames [from, from + count) (value = absolute frame index, per channel offset by 0.5 * ch); returns the frames the ring accepted. */
    private fun write(buffer: PcmFloatBuffer, from: Long, count: Int): Int {
        val data = FloatArray(count * channels)
        for (f in 0 until count) for (c in 0 until channels) data[f * channels + c] = (from + f).toFloat() + c * 0.5f
        return when (val r = buffer.write(data, 0, count)) {
            is PcmIngressResult.Wrote -> r.frames
            else -> 0
        }
    }

    private fun readFrames(source: BufferedPcmFloatSource, request: Int): FloatArray {
        val buf = FloatArray(request * channels)
        val n = source.readInterleaved(buf, request)
        return buf.copyOf(n * channels)
    }

    private fun assertFrames(label: String, first: Long, frames: FloatArray) {
        for (f in 0 until frames.size / channels) for (c in 0 until channels) {
            assertEquals("$label: frame $f ch $c", (first + f).toFloat() + c * 0.5f, frames[f * channels + c], 0f)
        }
    }

    // TA1: a 16-frame ring is driven through 100 frames in writes of 5 and 7 frames (cut so they land on indices 40 and 77) with reads of 3 to 6 frames between them, so the write and read positions wrap
    //      repeatedly; a marker is placed after frame 40 and two requests after frame 77 (absolute write indices). Asserts writtenFrames is the absolute count at every step, every frame read carries its own
    //      absolute index (a misplaced boundary or a wrap error shows as a wrong value), the read stops at 40 with isAtBoundary true, a read there returns 0, consumeBoundary then
    //      moves on, the duplicate request at 77 is recorded once (pendingBoundaryCount 1), the read stops at 77, and after both are consumed the 100 frames have all been read.
    // TA2: the place where track A ends and track B begins is a sample index, not a time or a chunk: however the ring wraps, the listener's first frame of the next track is the one the producer marked.
    // TA3: contract 11.10 item 3 (a marker with absolute counters and a FIFO of boundary indices; the NOVEL piece); the native sink's marker FIFO shape template.
    @Test
    fun `markers are absolute write indices that survive writes and the ring wrapping`() {
        val buffer = PcmFloatBuffer(channels, 16)
        val source = BufferedPcmFloatSource(format(), buffer)
        var written = 0L
        var read = 0L
        var placed40 = false
        var placed77 = false
        var consumed40 = false
        var consumed77 = false
        var guard = 0
        while (read < 100 && guard++ < 10_000) {
            if (written < 100) {
                val limit = when { written < 40 -> 40L; written < 77 -> 77L; else -> 100L }
                val want = if ((written / 7) % 2 == 0L) 5 else 7
                val n = write(buffer, written, minOf(want.toLong(), limit - written).toInt())
                written += n
                assertEquals(written, buffer.writtenFrames)
                if (!placed40 && written == 40L) {
                    assertTrue(buffer.placeBoundaryMarker()); placed40 = true
                }
                if (!placed77 && written == 77L) {
                    assertTrue(buffer.placeBoundaryMarker()); assertTrue(buffer.placeBoundaryMarker()); placed77 = true
                }
            }
            val got = readFrames(source, 3 + (guard % 4))
            assertFrames("read at $read", read, got)
            read += got.size / channels
            if (read == 40L && !consumed40) {
                assertTrue(buffer.isAtBoundary)
                assertEquals("a read at the marker returns 0", 0, readFrames(source, 4).size)
                assertTrue(buffer.consumeBoundary()); consumed40 = true
                assertFalse("the next marker (77) is not here", buffer.isAtBoundary)
                assertEquals(if (placed77) 1 else 0, buffer.pendingBoundaryCount)
            }
            if (read == 77L && !consumed77) {
                assertTrue(buffer.isAtBoundary)
                assertEquals("the duplicate request at 77 was recorded once", 1, buffer.pendingBoundaryCount)
                assertTrue(buffer.consumeBoundary()); consumed77 = true
                assertEquals(0, buffer.pendingBoundaryCount)
            }
        }
        assertTrue(placed40 && placed77 && consumed40 && consumed77)
        assertEquals(100L, read)
        assertEquals(100L, buffer.writtenFrames)
        assertEquals(100L, buffer.readFrames)
    }

    // TA1: 10 frames are written, a marker is placed, 10 more are written; reads of 100 frames return exactly 10, then 0 (the marker holds the second 10 frames behind it); the 10 frames behind are then
    //      still available (availableFrames == 10) and, once consumeBoundary() returns true, a read returns exactly them and no more. consumeBoundary() when the read position is NOT at a marker returns false and
    //      consumes nothing (the marker stays pending); a source with no marker reads exactly as it did (a 100-frame request returns all that is buffered).
    // TA2: at the end of track A the listener hears every frame of A and none of B until the player has committed to B; B's first frame follows A's last with nothing between, and nothing of B leaks into A's tail.
    // TA3: contract 11.10 item 3 ("BufferedPcmFloatSource truncates reads at a marker"; "SwappablePcmSource commits ... when its read reaches it, without getAndSet or closing the ring").
    @Test
    fun `a read is truncated at the marker and passes it only when the boundary is consumed`() {
        val buffer = PcmFloatBuffer(channels, 64)
        val source = BufferedPcmFloatSource(format(), buffer)
        assertEquals(10, write(buffer, 0, 10))
        assertTrue(buffer.placeBoundaryMarker())
        assertEquals(10, write(buffer, 10, 10))

        val first = readFrames(source, 100)
        assertEquals("a read stops at the marker", 10, first.size / channels)
        assertFrames("track A", 0, first)
        assertEquals("at the marker the read returns 0", 0, readFrames(source, 100).size)
        assertEquals("the frames behind the marker are still buffered", 10, buffer.availableFrames)
        assertFalse("not exhausted: frames wait behind the marker", source.isExhausted)

        assertTrue(buffer.isAtBoundary)
        assertTrue(buffer.consumeBoundary())
        assertFalse("the marker is consumed once", buffer.consumeBoundary())
        val second = readFrames(source, 100)
        assertEquals(10, second.size / channels)
        assertFrames("track B", 10, second)

        val plain = PcmFloatBuffer(channels, 64)
        assertEquals(20, write(plain, 0, 20))
        assertFalse(plain.consumeBoundary())
        assertEquals(0, plain.pendingBoundaryCount)
        assertFalse(plain.isAtBoundary)
        assertEquals(20, readFrames(BufferedPcmFloatSource(format(), plain), 100).size / channels)

        val mid = PcmFloatBuffer(channels, 64)
        write(mid, 0, 8); mid.placeBoundaryMarker(); write(mid, 8, 8)
        assertFalse("not at the marker yet: nothing to consume", mid.consumeBoundary())
        assertEquals("the pending marker survives a refused consume", 1, mid.pendingBoundaryCount)
    }

    // TA1: the marker bookkeeping (pending count, at-boundary, read and write axes) tracks a model. A 32-frame ring is driven through a scripted sequence (write,
    //      read, place, a duplicate place, a refused consume, a taken consume, flush, resetForSeek) while a MODEL (the FIFO of marker indices, the written and read counts) computes the expected state:
    //      the pending count, whether the read position IS the first marker, and the read and write counts. After EVERY step the buffer equals the model's, with markers pending and without, so state left stale after the
    //      last marker is consumed, after a marker is placed or after a flush fails here. A second phase runs a producer thread placing markers and writing while the
    //      consumer reads (readUpToBoundary through the source) and consumes: after the producer ends and the consumer drains, no marker is left stranded behind the read position (pendingBoundaryCount 0).
    // TA2: a DSD join still stops exactly at the track boundary: the listener hears neither a cut before the boundary nor a leak of the next track across it.
    // TA3: Juris P2-4 of the second sitting (11.12): the marker state equals the model; contract 11.10 item 3 (read truncation at the marker).
    @Test
    fun `the marker state tracks the model with and without markers and a read never strands a marker`() {
        val buffer = PcmFloatBuffer(channels, 32)
        val source = BufferedPcmFloatSource(format(), buffer)
        var written = 0L
        var read = 0L
        val fifo = ArrayDeque<Long>()
        fun check(step: String) {
            assertEquals("$step: pending markers", fifo.size, buffer.pendingBoundaryCount)
            assertEquals("$step: at the first marker", fifo.firstOrNull() == read, buffer.isAtBoundary)
            assertEquals("$step: read axis", read, buffer.readFrames)
            assertEquals("$step: write axis", written, buffer.writtenFrames)
        }
        fun bigRead(step: String) {
            val dist = fifo.firstOrNull()?.let { it - read } ?: Long.MAX_VALUE
            val expected = minOf(dist, written - read).toInt()
            val got = (buffer.readUpToBoundary(FloatArray(1000 * channels), 0, 1000) as PcmIngressResult.Read).frames
            assertEquals("$step: a large request returns exactly the distance to the first marker (or what is buffered)", expected, got)
            read += got.toLong(); check(step)
        }
        check("empty")
        bigRead("empty ring")
        written += write(buffer, 0, 10); check("write 10")
        assertTrue(buffer.placeBoundaryMarker()); fifo.addLast(written); check("marker at 10")
        assertTrue(buffer.placeBoundaryMarker()); check("duplicate marker at 10 is recorded once")
        written += write(buffer, 10, 8); check("write 8 behind the marker")
        read += readFrames(source, 4).size / channels; check("read 4")
        assertFalse("consume refused away from the marker", buffer.consumeBoundary()); check("consume refused")
        bigRead("to the marker")
        assertEquals("the read stopped at the marker", 10L, read); check("read to the marker")
        assertTrue(buffer.consumeBoundary()); fifo.removeFirst(); check("last marker consumed")
        bigRead("behind the consumed marker")
        assertEquals(0, buffer.pendingBoundaryCount)
        assertTrue(buffer.placeBoundaryMarker()); fifo.addLast(written); check("marker placed after the last was consumed")
        buffer.flush(); fifo.clear(); read = written; check("flush clears")
        written += write(buffer, 100, 6)
        assertTrue(buffer.placeBoundaryMarker()); fifo.addLast(written); check("marker after flush")
        bigRead("up to the marker after a flush")
        bigRead("at the marker: nothing")
        buffer.resetForSeek(); fifo.clear(); read = written; check("resetForSeek clears")

        val concurrent = PcmFloatBuffer(channels, 64)
        val csource = BufferedPcmFloatSource(format(), concurrent)
        val producer = Thread {
            var at = 0L
            repeat(300) {
                if (write(concurrent, at, 3) == 3) at += 3 else Thread.yield()
                if (it % 7 == 0) concurrent.placeBoundaryMarker()
            }
        }
        producer.start()
        val deadline = System.nanoTime() + 5_000_000_000L
        while (producer.isAlive && System.nanoTime() < deadline) {
            if (concurrent.isAtBoundary) concurrent.consumeBoundary() else readFrames(csource, 5)
        }
        producer.join(2_000)
        assertFalse("the producer finished", producer.isAlive)
        var drain = 0
        while (drain++ < 1_000) {
            if (concurrent.isAtBoundary) concurrent.consumeBoundary() else if (readFrames(csource, 64).isEmpty()) break
        }
        assertEquals("no marker is stranded behind the read position", 0, concurrent.pendingBoundaryCount)
    }

    // TA1: a marker placed on an EMPTY ring (nothing written yet: index 0) is at the boundary at once, and a marker placed after the last write while the consumer has read everything is at the boundary too
    //      (isAtBoundary, read returns 0); two markers back to back with a write between them are consumed in FIFO order, each exactly at its own index (10, then 25).
    // TA2: a one-frame track, or a join at the very start or the very end of the ring, still places the boundary on the right frame.
    // TA3: contract 11.10 item 3 (FIFO of boundary indices); the edge cases of an absolute-counter marker.
    @Test
    fun `markers at the edges and in a fifo order are consumed at their own indices`() {
        val empty = PcmFloatBuffer(channels, 32)
        assertTrue(empty.placeBoundaryMarker())
        assertTrue(empty.isAtBoundary)
        assertEquals(0, readFrames(BufferedPcmFloatSource(format(), empty), 4).size)

        val buffer = PcmFloatBuffer(channels, 64)
        val source = BufferedPcmFloatSource(format(), buffer)
        write(buffer, 0, 10); buffer.placeBoundaryMarker()
        write(buffer, 10, 15); buffer.placeBoundaryMarker()
        write(buffer, 25, 5)
        assertEquals(2, buffer.pendingBoundaryCount)
        assertEquals(10, readFrames(source, 99).size / channels)
        assertTrue(buffer.consumeBoundary())
        assertEquals(15, readFrames(source, 99).size / channels)
        assertTrue(buffer.isAtBoundary)
        assertTrue(buffer.consumeBoundary())
        assertEquals(5, readFrames(source, 99).size / channels)

        val tail = PcmFloatBuffer(channels, 16)
        val tailSource = BufferedPcmFloatSource(format(), tail)
        write(tail, 0, 6)
        assertEquals(6, readFrames(tailSource, 9).size / channels)
        assertTrue(tail.placeBoundaryMarker())
        assertTrue("every written frame was read and the marker follows the last", tail.isAtBoundary)
        assertEquals(0, readFrames(tailSource, 9).size)
    }

    // TA1: with a marker pending and unread frames behind it, each of flush() (the producer's seek), resetForSeek() (the post-EOS seek) and close() clears the marker FIFO (pendingBoundaryCount 0), makes the read
    //      axis catch up to the write axis (readFrames == writtenFrames, never rewound; writtenFrames does not fall), and a read afterwards is NOT truncated by the stale marker: frames written after the flush at
    //      write index 12 are all returned by a 100-frame request. A marker placed AFTER the flush is at its new index (12 + k). placeBoundaryMarker on a closed buffer returns false and records nothing.
    // TA2: a seek between the crossing and the consumer's read never leaves a stale boundary in the ring: the music at the new position plays through, and no ghost "next track" is committed at an index that no
    //      longer exists.
    // TA3: contract 11.10 item 3 ("the marker FIFO clears on flush(), resetForSeek() and close"); item 11 ("a seek between the marker and the read clears them"); the absolute counters are monotone.
    @Test
    fun `a flush a reset for seek and a close each clear the markers and a seek between the marker and the read leaves no stale boundary`() {
        for (how in listOf("flush", "resetForSeek", "close")) {
            val buffer = PcmFloatBuffer(channels, 64)
            val source = BufferedPcmFloatSource(format(), buffer)
            write(buffer, 0, 8)
            buffer.placeBoundaryMarker()
            write(buffer, 8, 4)
            assertEquals(1, buffer.pendingBoundaryCount)
            val writtenBefore = buffer.writtenFrames
            when (how) {
                "flush" -> buffer.flush()
                "resetForSeek" -> buffer.resetForSeek()
                else -> buffer.close()
            }
            assertEquals("$how: markers cleared", 0, buffer.pendingBoundaryCount)
            assertEquals("$how: the write axis never falls", writtenBefore, buffer.writtenFrames)
            assertEquals("$how: the read axis caught up to the write axis", buffer.writtenFrames, buffer.readFrames)
            assertFalse("$how: not at a boundary", buffer.isAtBoundary)
            if (how == "close") {
                assertFalse("a closed buffer records no marker", buffer.placeBoundaryMarker())
                assertEquals(0, buffer.pendingBoundaryCount)
                continue
            }
            assertEquals(20, write(buffer, 100, 20))
            assertEquals("$how: a stale marker would cut this read at 8", 20, readFrames(source, 100).size / channels)
            write(buffer, 120, 5)
            assertTrue(buffer.placeBoundaryMarker())
            assertEquals("$how: a new marker names the new write index", 5, readFrames(source, 100).size / channels)
            assertTrue("$how: the read stopped at the new marker", buffer.isAtBoundary)
        }
    }

    private fun readCount(r: PcmIngressResult): Int = (r as PcmIngressResult.Read).frames

    // TA1: the read is clamped at the marker INSIDE one monitor hold. A marker is placed after 10 frames, 10 more are written behind it, and a request of 100 frames goes to readUpToBoundary: it returns EXACTLY 10
    //      (the distance), readFrames equals the marker index (10), isAtBoundary is true, 10 frames stay buffered; a second request returns Read(0) with the 10 frames still buffered (nothing consumed, nothing
    //      lost); consumeBoundary() then succeeds, and the next request returns the 10 frames behind, each carrying its own absolute index (10..19). POSITIVE CONTROL: the unclamped read() on the same
    //      scene returns 20 and leaves the marker behind the read position (isAtBoundary false, consumeBoundary refused): the stranding the clamp prevents. A closed buffer answers Closed at the marker.
    // TA2: the first sample of the next track is the first one the listener hears after the boundary action, never earlier; the player never misses the moment it should switch tracks.
    // TA3: 11.12 follow-up (the check-then-read race of BufferedPcmFloatSource, closed by readUpToBoundary); contract 11.10 item 3.
    @Test
    fun `a large request stops exactly at the marker and the marker stays consumable`() {
        val buffer = PcmFloatBuffer(channels, 64)
        assertEquals(10, write(buffer, 0, 10))
        assertTrue(buffer.placeBoundaryMarker())
        assertEquals(10, write(buffer, 10, 10))
        val out = FloatArray(100 * channels)
        assertEquals("exactly the distance", 10, readCount(buffer.readUpToBoundary(out, 0, 100)))
        assertFrames("track A", 0, out.copyOf(10 * channels))
        assertEquals(10L, buffer.readFrames)
        assertTrue(buffer.isAtBoundary)
        assertEquals(10, buffer.availableFrames)
        assertEquals("at the marker: Read(0)", 0, readCount(buffer.readUpToBoundary(out, 0, 100)))
        assertEquals("nothing was consumed", 10, buffer.availableFrames)
        assertTrue(buffer.consumeBoundary())
        assertEquals(10, readCount(buffer.readUpToBoundary(out, 0, 100)))
        assertFrames("track B", 10, out.copyOf(10 * channels))

        val control = PcmFloatBuffer(channels, 64)
        write(control, 0, 10); control.placeBoundaryMarker(); write(control, 10, 10)
        assertEquals("control: the unclamped read carries 20 frames across the marker", 20, readCount(control.read(FloatArray(100 * channels), 0, 100)))
        assertFalse("control: the marker is stranded behind the read position", control.isAtBoundary)
        assertFalse(control.consumeBoundary())
        assertEquals(1, control.pendingBoundaryCount)

        val closed = PcmFloatBuffer(channels, 64)
        write(closed, 0, 4); closed.placeBoundaryMarker(); write(closed, 4, 4)
        readCount(closed.readUpToBoundary(out, 0, 100))
        closed.close()
        assertEquals(PcmIngressResult.Closed, closed.readUpToBoundary(out, 0, 100))
    }

    // TA1: THE RACE ITSELF. A producer thread loops placeBoundaryMarker() then write(3 frames) (a marker at every write index, 1200 frames in all) while the consumer thread loops BufferedPcmFloatSource.readInterleaved(100) (the real seam) and
    //      consumeBoundary() with no coordination. The producer records each distinct marker index. After the producer ends and the consumer drains: every distinct marker was consumed exactly at its own index
    //      (consumed count == distinct markers recorded, pendingBoundaryCount 0, none stranded), the frames received are 0..N-1 in order with none lost or repeated, and the total equals the frames written. A read that
    //      crossed a marker placed between a distance check and the read would leave that marker stranded and fail the count. POSITIVE CONTROL: this test was run once against a reverted TWO-STEP readUpToBoundary
    //      (the distance and the read in separate monitor holds, a 50 microsecond park between) and failed 3 runs of 3 (a bare yield was too narrow to catch it); the file was restored; the planted check below refuses a stranded-marker log.
    // TA2: however the producer and the player thread interleave, every track change lands on its own first sample.
    // TA3: 11.12 follow-up (the race closed by readUpToBoundary); contract 11.10 item 3 (absolute markers).
    @Test
    fun `a producer placing markers while the consumer reads never strands a marker`() {
        val buffer = PcmFloatBuffer(channels, 64)
        val source = BufferedPcmFloatSource(format(), buffer)
        val markers = java.util.Collections.synchronizedList(ArrayList<Long>())
        val producer = Thread {
            var at = 0L
            var placedAt = -1L
            while (at < 1_200L) {
                if (placedAt != at && buffer.placeBoundaryMarker()) { markers.add(at); placedAt = at }   // one marker per write index, as the producer places one per crossing
                val w = write(buffer, at, minOf(3L, 1_200L - at).toInt()); at += w; if (w == 0) Thread.yield()
            }
        }
        val received = ArrayList<Float>()
        var consumed = 0
        val target = FloatArray(100 * channels)
        producer.start()
        val deadline = System.nanoTime() + 10_000_000_000L
        var idle = 0
        while ((producer.isAlive || idle < 50) && System.nanoTime() < deadline) {
            val n = source.readInterleaved(target, 100)   // through the SOURCE: the seam the check-then-read race lived in
            for (i in 0 until n) received.add(target[i * channels])
            if (n == 0) {
                if (buffer.consumeBoundary()) { consumed++; idle = 0 } else { idle++; Thread.yield() }
            } else idle = 0
        }
        producer.join(2_000)
        assertFalse(producer.isAlive)
        assertEquals("every distinct marker was consumed at its own index", markers.size, consumed)
        assertEquals("none stranded", 0, buffer.pendingBoundaryCount)
        assertEquals("every written frame was received", 1_200, received.size)
        for (i in received.indices) assertEquals("frame $i in order", i.toFloat(), received[i], 0f)
        fun stranded(distinct: Int, consumedCount: Int, pending: Int) = consumedCount != distinct || pending != 0
        assertTrue("planted: a log with a stranded marker is refused", stranded(5, 4, 1))
        assertFalse(stranded(5, 5, 0))
    }

    // TA1: with NO marker readUpToBoundary equals read(), result for result and sample for sample. Two identical 16-frame rings are driven through one script - writes of 5 and 7 frames (wrapping), reads of 3, 6 and
    //      100 frames (partial, then drained), a read on an EMPTY ring (Read(0)), signalEndOfStream then a read (EndOfStream once drained), then close() and a read (Closed) - one read through read(), the other
    //      through readUpToBoundary: every result and every sample equal. requestedFrames <= 0 returns 0 from BufferedPcmFloatSource without touching the ring (a 0 and a negative request on a ring holding frames:
    //      the frames stay buffered). A flush() and a resetForSeek() with a marker pending leave the NEXT read unrestricted (a 100-frame request returns all 20 frames written after).
    // TA2: ordinary non-joined playback reads exactly as it always did, and a seek never leaves a ghost boundary that cuts the music.
    // TA3: contract 11.10 item 3 ("A source with no marker reads exactly as it always did"; the marker FIFO clears on flush and resetForSeek).
    @Test
    fun `without a marker the clamped read equals the plain read and the edges hold`() {
        val a = PcmFloatBuffer(channels, 16)
        val b = PcmFloatBuffer(channels, 16)
        var at = 0L
        fun both(label: String, request: Int) {
            val ta = FloatArray(request.coerceAtLeast(1) * channels)
            val tb = FloatArray(request.coerceAtLeast(1) * channels)
            val ra = a.read(ta, 0, request)
            val rb = b.readUpToBoundary(tb, 0, request)
            assertEquals("$label: same result", ra, rb)
            assertTrue("$label: same samples", ta.contentEquals(tb))
        }
        val script = listOf(5, 7, -3, 6, 5, -100, 7, -6, -100)
        for (step in script) {
            if (step > 0) {
                val wa = write(a, at, step); val wb = write(b, at, step)
                assertEquals(wa, wb); at += wa
            } else both("read ${-step}", -step)
        }
        both("empty ring", 4)
        write(a, at, 4); write(b, at, 4)
        a.signalEndOfStream(); b.signalEndOfStream()
        both("drain with EOS pending", 100)
        both("after the drain: end of stream", 4)
        assertEquals(PcmIngressResult.EndOfStream, b.readUpToBoundary(FloatArray(8), 0, 4))
        a.close(); b.close()
        both("closed", 4)
        assertEquals(PcmIngressResult.Closed, b.readUpToBoundary(FloatArray(8), 0, 4))

        val held = PcmFloatBuffer(channels, 32)
        val source = BufferedPcmFloatSource(format(), held)
        write(held, 0, 6)
        assertEquals(0, source.readInterleaved(FloatArray(8), 0))
        assertEquals(0, source.readInterleaved(FloatArray(8), -4))
        assertEquals("the frames stayed buffered", 6, held.availableFrames)

        for (how in listOf("flush", "resetForSeek")) {
            val buf = PcmFloatBuffer(channels, 64)
            write(buf, 0, 8); buf.placeBoundaryMarker(); write(buf, 8, 4)
            if (how == "flush") buf.flush() else buf.resetForSeek()
            assertEquals(20, write(buf, 100, 20))
            assertEquals("$how: the next read is unrestricted", 20, readCount(buf.readUpToBoundary(FloatArray(100 * channels), 0, 100)))
        }
    }
}
