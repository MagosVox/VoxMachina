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
 * Rite of the Luminous Immersion G1 -- the reader facade (`LuminousRingReader`) against a MODELLED ring (an injected
 * [LuminousRingSource] that writes the copy-out the native ring documents), under virtual time.
 *
 * The modelled copy-out is built here from the documented layout (the header and entry fields of luminous_ring.h, pinned to the
 * Kotlin constants by [LuminousRingFormatNativeMirrorTest]); the expected values are the entries the test itself put in.
 */
class LuminousRingReaderEpochTest {

    private class E(val epoch: Int, val stamp: Long, val span: Int = 1008, val maxL: Float = 0.25f)

    private class FakeRing : LuminousRingSource {
        val seqsSeen = mutableListOf<Long>()
        var epoch = 1
        var entries: List<E> = emptyList()
        var nextSeq = 0L
        var flags = 0
        var version = LuminousRingFormat.FORMAT_VERSION
        var refuse = false
        var pres: LuminousContentClock.Presentation? = null
        var calls = 0

        override fun copySince(seq: Long, buffer: ByteBuffer): Int {
            calls++
            seqsSeen += seq
            if (refuse) return -1
            buffer.order(ByteOrder.LITTLE_ENDIAN)
            for (i in 0 until LuminousRingFormat.HEADER_BYTES) buffer.put(i, 0)
            buffer.putInt(LuminousRingFormat.H_VERSION, version)
            buffer.putInt(LuminousRingFormat.H_ENTRY_COUNT, entries.size)
            var f = flags
            val p = pres
            if (p != null) f = f or LuminousRingFormat.COPY_PRESENTATION_VALID
            buffer.putInt(LuminousRingFormat.H_FLAGS, f)
            buffer.putInt(LuminousRingFormat.H_EPOCH, epoch)
            buffer.putLong(LuminousRingFormat.H_NEXT_SEQ, nextSeq)
            if (p != null) {
                buffer.putInt(LuminousRingFormat.H_PRES_EPOCH, p.epoch)
                buffer.put(LuminousRingFormat.H_PRES_KIND, p.kind.toByte())
                buffer.put(LuminousRingFormat.H_PRES_PLAYING, if (p.playing) 1 else 0)
                buffer.put(LuminousRingFormat.H_PRES_VALID, 1)
                buffer.putInt(LuminousRingFormat.H_PRES_SPS, p.stampsPerSecond.toInt())
                buffer.putLong(LuminousRingFormat.H_PRES_HEARD_STAMP, p.heardStamp)
                buffer.putLong(LuminousRingFormat.H_PRES_AT_NS, p.atNs)
            }
            entries.forEachIndexed { i, e ->
                val base = LuminousRingFormat.HEADER_BYTES + i * LuminousRingFormat.ENTRY_BYTES
                buffer.putInt(base + LuminousRingFormat.E_EPOCH, e.epoch)
                buffer.putLong(base + LuminousRingFormat.E_STAMP, e.stamp)
                buffer.putInt(base + LuminousRingFormat.E_SPAN, e.span)
                buffer.putFloat(base + LuminousRingFormat.E_MAX_L, e.maxL)
            }
            return entries.size
        }
    }

    /**
     * TA1 (what tested): a copy holds three entries of epoch 1 (the old track, discarded) followed by two of epoch 2, the ring's
     *   current epoch. Asserts the frame exposes exactly the two epoch-2 entries (entryEpoch 2, the stamps the test wrote),
     *   reports epochChanged, and that the next poll with no new entries reports no change.
     * TA2 (user-observable): after a seek, skip, sink swap or track recreate, only what is now being played is drawn; the
     *   abandoned content (decoded, never heard) never flashes onto the stage.
     * TA3 (semantics): campaign section 5.1 Epoch ("A reader never draws across an epoch, so content that was discarded and
     *   never heard is never shown") and the reader's rule "drops any entry that does not belong to the ring's current epoch".
     */
    @Test
    fun entries_of_an_older_epoch_are_dropped_and_the_change_is_reported_once() {
        val ring = FakeRing().apply {
            epoch = 2
            entries = listOf(E(1, 0), E(1, 1008), E(1, 2016), E(2, 0, maxL = 0.5f), E(2, 1008, maxL = 0.75f))
            nextSeq = 5
        }
        val reader = LuminousRingReader(source = ring)
        val f = reader.poll(nowNs = 1_000_000_000L)
        assertTrue(f.ok)
        assertEquals(2, f.entryCount)
        assertEquals(2, f.entryEpoch(0)); assertEquals(2, f.entryEpoch(1))
        assertEquals(0L, f.stamp(0)); assertEquals(1008L, f.stamp(1))
        assertEquals(0.5f, f.maxL(0), 0f); assertEquals(0.75f, f.maxL(1), 0f)
        assertTrue(f.epochChanged)

        ring.entries = emptyList()
        val g = reader.poll(nowNs = 1_016_000_000L)
        assertEquals(0, g.entryCount)
        assertFalse("the epoch did not move again", g.epochChanged)
    }

    /**
     * TA1 (what tested): the epoch moves with nothing yet written in the new epoch (a seek flush before new audio): a copy
     *   whose entries are all of the old epoch. Asserts entryCount 0 and epochChanged, and that the content clock is unplaced
     *   (NaN) until a presentation of the new epoch arrives, after which it is placed at that presentation.
     * TA2 (user-observable): on a seek the old trace clears at once; the stage shows nothing until the new position has content.
     * TA3 (semantics): section 5.1 Epoch and Placement (a presentation of a finished epoch places nothing).
     */
    @Test
    fun a_bump_with_no_new_content_clears_the_trace_and_unplaces_the_clock_until_the_new_epoch_reports() {
        val sps = 48_000L
        val ring = FakeRing().apply {
            epoch = 1
            entries = listOf(E(1, 0), E(1, 1008))
            nextSeq = 2
            pres = LuminousContentClock.Presentation(1, LuminousRingFormat.PRESENTATION_TIMESTAMP, true, sps, 2016, 1_000_000_000L)
        }
        val reader = LuminousRingReader(source = ring)
        val a = reader.poll(1_000_000_000L)
        assertEquals(2, a.entryCount)
        assertEquals(2016.0, a.contentStamp, 1.0)

        ring.epoch = 2
        ring.entries = listOf(E(1, 2016))        // the old epoch's last entry, still in the copy
        ring.nextSeq = 3
        val b = reader.poll(1_016_000_000L)      // the presentation is still epoch 1's
        assertEquals(0, b.entryCount)
        assertTrue(b.epochChanged)
        assertTrue("an epoch-1 presentation must not place epoch 2", b.contentStamp.isNaN())

        ring.pres = LuminousContentClock.Presentation(2, LuminousRingFormat.PRESENTATION_HEAD, true, sps, 0, 1_032_000_000L)
        val c = reader.poll(1_032_000_000L)
        assertEquals(0.0, c.contentStamp, 1.0)
        assertEquals(LuminousRingFormat.PRESENTATION_HEAD, c.presentationKind)
    }

    /**
     * TA1 (what tested): three polls against a ring whose copy-out reports next-seq 7, then 12. Asserts the first poll asks for
     *   seq 0, the second for seq 7, the third for seq 12 (the cursor is the header's next-seq, exactly), and that every poll
     *   makes exactly one native copy (the call that renews the producer's lease).
     * TA2 (user-observable): every slice of the music is drawn once, none twice, none skipped, while the stage is reading; and
     *   the stage's reading is what keeps the audio thread tapping.
     * TA3 (semantics): section 5.1 "a native copySince(seq, buffer) called once per frame"; Arm by lease ("the reader's copy
     *   renews the lease").
     */
    @Test
    fun each_poll_is_one_native_copy_from_the_previous_next_seq() {
        val ring = FakeRing()
        val reader = LuminousRingReader(source = ring)
        ring.nextSeq = 7; reader.poll(1L)
        ring.nextSeq = 12; reader.poll(2L)
        reader.poll(3L)
        assertEquals(listOf(0L, 7L, 12L), ring.seqsSeen)
        assertEquals(3, ring.calls)
    }

    /**
     * TA1 (what tested): a native refusal (negative count), then a copy with a mismatched format version. Asserts both produce
     *   an empty, not-ok frame (no entries, no placement), and that a good copy afterwards recovers.
     * TA2 (user-observable): a layout skew between the native ring and the app never paints garbage on the stage; it paints
     *   nothing.
     * TA3 (semantics): campaign section 5.1 "The entry ... fixed whole at G1"; the format version guard (LuminousRingFormat).
     */
    @Test
    fun a_refused_or_version_mismatched_copy_yields_an_empty_frame_and_recovers() {
        val ring = FakeRing().apply { entries = listOf(E(1, 0)); epoch = 1; nextSeq = 1 }
        val reader = LuminousRingReader(source = ring)
        ring.refuse = true
        assertFalse(reader.poll(1L).ok)
        ring.refuse = false
        ring.version = LuminousRingFormat.FORMAT_VERSION + 1
        val bad = reader.poll(2L)
        assertFalse(bad.ok); assertEquals(0, bad.entryCount)
        ring.version = LuminousRingFormat.FORMAT_VERSION
        val good = reader.poll(3L)
        assertTrue(good.ok); assertEquals(1, good.entryCount)
    }

    /**
     * TA1 (what tested): a presentation of kind WIRE (3, the USB wire position) reaches the frame: `presentationKind` is WIRE, the content
     *   clock is placed at the published position, and `playing` follows the record.
     * TA2 (user-observable): on USB the stage is placed by the wire position exactly as an Android route is by its timestamp.
     * TA3 (semantics): campaign R7 and G2 (the reader treats every kind as a true position; only the producer's latch tells them apart).
     */
    @Test
    fun a_wire_presentation_places_the_clock_and_is_reported_as_wire() {
        val ring = FakeRing().apply {
            epoch = 1; entries = listOf(E(1, 0)); nextSeq = 1
            pres = LuminousContentClock.Presentation(1, LuminousRingFormat.PRESENTATION_WIRE, true, 88_200L, 4_410L, 1_000_000_000L)
        }
        val f = LuminousRingReader(source = ring).poll(1_000_000_000L)
        assertEquals(LuminousRingFormat.PRESENTATION_WIRE, f.presentationKind)
        assertEquals(4_410.0, f.contentStamp, 1.0)
        assertTrue(f.playing)
    }

    /**
     * TA1 (what tested): the copy-out carries the lapped flag (the reader fell behind the ring). Asserts the frame reports
     *   lapped, so the stage knows there is a gap, and still returns the entries that were copied.
     * TA2 (user-observable): after a stall the waveform resumes with a visible break rather than silently splicing old and new.
     * TA3 (semantics): section 5.1 "An overrun reports loss rather than returning stale data".
     */
    @Test
    fun a_lapped_copy_is_reported_as_a_gap() {
        val ring = FakeRing().apply { epoch = 1; entries = listOf(E(1, 100000), E(1, 101008)); nextSeq = 9000; flags = LuminousRingFormat.COPY_LAPPED }
        val f = LuminousRingReader(source = ring).poll(1L)
        assertTrue(f.lapped)
        assertEquals(2, f.entryCount)
    }
}
