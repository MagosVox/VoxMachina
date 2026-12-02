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

private typealias ModelRing = ModelLuminousRing

/**
 * Rite of the Sounding Line G1 -- "`reset()` makes the next poll a discard" (lock L3, the hot-lease entry).
 *
 * The ring is MODELLED with the native CopySince semantics (luminous_ring.cpp 110-216; architecture.md "The Luminous
 * Ring" inv. 8): the call that finds the ring unarmed ARMS it, resumes at the head, copies zero entries and reports no
 * presentation; an armed call copies from the requested seq (lapped when more than `capacity - 16` behind, resuming at
 * `head - maxEntries`). Every expected value below is derived from the model's own inputs (how many entries were
 * published, with which stamps), never from the reader under test.
 *
 * The model also writes the OWNED flag (native kCopyOwned: a producer holds the ring), so `Frame.owned` is true.
 * NOT modelled (native behaviours omitted): the epoch-stop inside a copy (an entry newer than the header epoch ends
 * the copy), the overwrite-retry lap (a slot overwritten or mid-write during the copy), and lease expiry (the ring
 * stays armed once armed; "hot" is set by a throwaway reader's first call). The model's ring never overwrites slots.
 */
class LuminousRingReaderDiscardOnResetTest {

    private companion object {
        const val CAPACITY = ModelLuminousRing.CAPACITY   // the model's ring capacity (the lapped threshold is CAPACITY - 16, as native)
        const val MAX_PER_POLL = 32      // the reader's buffer holds this many entries
        const val SPAN = ModelLuminousRing.SPAN
        const val SPS = 48_000L
    }

    private fun hotRing(published: Int): ModelRing = ModelRing().apply {
        publish(published)
        pres = LuminousContentClock.Presentation(1, LuminousRingFormat.PRESENTATION_TIMESTAMP, true, SPS, 5_000L, 1_000_000_000L)
        // The bar's earlier poll armed the ring (the lease is live): a throwaway reader's arming call.
        LuminousRingReader(this, MAX_PER_POLL).poll(1L)
        seqsSeen.clear()
    }

    private fun newReader(ring: LuminousRingSource) = LuminousRingReader(ring, MAX_PER_POLL)

    private fun assertDiscardFrame(f: LuminousRingReader.Frame) {
        assertTrue("the discard is a successful call", f.ok)
        assertEquals("a discard delivers no entries", 0, f.entryCount)
        assertEquals("a discard reports no presentation", LuminousRingFormat.PRESENTATION_NONE, f.presentationKind)
        assertTrue("a discard places no clock", f.contentStamp.isNaN())
        assertFalse(f.playing)
        assertTrue("the discard frame still reports the producer's ownership", f.owned)
    }

    /**
     * TA1 (what tested): a hot ring with a LAPPED backlog (100 published, reader cap 32, ring capacity 64). Asserts the first
     *   poll after reset() makes the native call (seq 0 requested), delivers 0 entries and no presentation, even though the
     *   model, polled by a never-reset reader, would hand over 32 stale entries (checked as the control in the same test).
     * TA2 (user-observable): switching to the stage while the bar has the ring hot never draws the last 64 ms of the past.
     * TA3 (semantics): lock L3 hot-lease entry; architecture.md Luminous Ring inv. 8 (arming call: no stale backlog).
     *   The expectation (0 entries) comes from the arming semantics, and the control proves the backlog was really there.
     */
    @Test
    fun a_reset_poll_on_a_hot_lapped_ring_delivers_no_backlog_and_no_presentation() {
        val control = hotRing(100)
        val stale = newReader(control).poll(2L)
        assertEquals("control: a plain hot poll WOULD deliver the lapped backlog", MAX_PER_POLL, stale.entryCount)

        val ring = hotRing(100)
        val reader = newReader(ring)
        reader.reset()
        val f = reader.poll(2L)
        assertEquals("the discard still makes the native call (it renews the lease)", listOf(0L), ring.seqsSeen)
        assertDiscardFrame(f)
    }

    /**
     * TA1 (what tested): a hot ring in its first moments (6 published; seq 0 would return the oldest 6, the "up to ~2 s
     *   stale after launch" case). Asserts the poll after reset() delivers 0 entries and no presentation; control proves 6
     *   entries stamped 0..5*1008 were there.
     * TA2 (user-observable): just after launch the stage does not replay the opening seconds when entered from the bar.
     * TA3 (semantics): lock L3 hot-lease entry (early branch); a reader's cursor 0 is not a licence to read the oldest entries.
     */
    @Test
    fun a_reset_poll_on_a_hot_early_ring_delivers_no_oldest_entries() {
        val control = hotRing(6)
        val c = newReader(control).poll(2L)
        assertEquals(6, c.entryCount)
        assertEquals(0L, c.stamp(0))
        assertEquals(5L * SPAN, c.stamp(5))

        val ring = hotRing(6)
        val reader = newReader(ring)
        reader.reset()
        assertDiscardFrame(reader.poll(2L))
    }

    /**
     * TA1 (what tested): after the discard on a hot lapped ring (100 published), 5 more entries are published (seq 100..104),
     *   then polled. Asserts exactly 5 entries stamped 100*SPAN..104*SPAN, requested from seq 100 (the head at the discard),
     *   epochChanged FALSE and lapped FALSE (the discard caused neither), and the presentation now places the clock.
     * TA2 (user-observable): the stage's first drawn frame continues from the moment it was entered, with no gap marker and no
     *   history wipe flicker.
     * TA3 (semantics): L3 "advances its cursor to the head"; expected stamps and seq come from the modelled publish count.
     */
    @Test
    fun the_poll_after_the_discard_delivers_only_what_was_published_after_it() {
        val ring = hotRing(100)
        val reader = newReader(ring)
        reader.reset()
        reader.poll(2L)                                   // the discard (epochChanged is true here, as the arming call's is)
        ring.publish(5)
        val f = reader.poll(3L)
        assertEquals(listOf(0L, 100L), ring.seqsSeen)
        assertTrue(f.ok)
        assertEquals(5, f.entryCount)
        for (k in 0 until 5) assertEquals((100L + k) * SPAN, f.stamp(k))
        assertFalse("the discard must not leave an epoch change behind", f.epochChanged)
        assertFalse("the discard must not leave a lapped report behind", f.lapped)
        assertTrue("ownership is reported after the discard", f.owned)
        assertEquals(LuminousRingFormat.PRESENTATION_TIMESTAMP, f.presentationKind)
        assertFalse("the clock is placed once the presentation arrives", f.contentStamp.isNaN())
    }

    /**
     * TA1 (what tested): a hot ring whose backlog (40 published) is LARGER than the reader's buffer (32) but BELOW the lap
     *   threshold (capacity 64 - 16 = 48), so the discard call's copy is capped at 32 entries and its next-seq header is
     *   32, not the head. After the discard 3 entries are published (seq 40..42). Asserts the poll after the discard asks
     *   for seq 40 (the head the discard call observed) and delivers exactly those 3 stamped 40..42*1008, none of the 8
     *   stale entries 32..39.
     * TA2 (user-observable): entering the stage never draws a burst of old points, however deep the hot ring's backlog.
     * TA3 (semantics): L3 "advances its cursor to the head"; the head is the copy header's head-seq (what the native call
     *   observed), because next-seq is capped by the buffer. Expectation comes from the model's publish count; it fails
     *   against a cursor taken from next-seq.
     */
    @Test
    fun a_backlog_larger_than_the_reader_buffer_but_not_lapped_still_resumes_at_the_head() {
        val ring = hotRing(40)
        val reader = newReader(ring)
        reader.reset()
        assertDiscardFrame(reader.poll(2L))
        ring.publish(3)
        val f = reader.poll(3L)
        assertEquals(listOf(0L, 40L), ring.seqsSeen)
        assertEquals(3, f.entryCount)
        for (k in 0 until 3) assertEquals((40L + k) * SPAN, f.stamp(k))
        assertFalse(f.lapped)
    }

    /**
     * TA1 (what tested): the same follow-up on a hot EARLY ring (6 published), and a reset on a reader that had been
     *   polling for a while (cursor 6 -> 9) before being reset. Asserts the follow-up requests the head at the discard
     *   (not the stale old cursor, not 0) and receives only the later entries; a second reset() before the poll still
     *   yields exactly one discard, and the poll after it is not discarded.
     * TA2 (user-observable): leaving and re-entering the stage repeatedly never replays or loses the live edge.
     * TA3 (semantics): L3 "reset() marks the next poll as a discard"; the cursor is advanced to the head, not retained.
     */
    @Test
    fun a_previously_polling_reader_resets_to_the_head_and_a_double_reset_is_one_discard() {
        val ring = hotRing(6)
        val reader = newReader(ring)
        reader.poll(2L)                                   // delivers the 6; cursor 6
        ring.publish(3)
        assertEquals(3, reader.poll(3L).entryCount)       // cursor 9
        ring.publish(4)                                   // 4 unseen entries (seq 9..12) are the backlog to be discarded
        ring.seqsSeen.clear()

        reader.reset(); reader.reset()
        assertDiscardFrame(reader.poll(4L))
        ring.publish(2)                                   // seq 13..14
        val f = reader.poll(5L)
        assertEquals("discard asks 0 (reset cursor), the follow-up asks the head at the discard", listOf(0L, 13L), ring.seqsSeen)
        assertEquals(2, f.entryCount)
        assertEquals(13L * SPAN, f.stamp(0)); assertEquals(14L * SPAN, f.stamp(1))
        assertTrue(f.owned)
        assertFalse(f.epochChanged); assertFalse(f.lapped)
    }

    /**
     * TA1 (what tested): a COLD ring (never armed) with entries already in it, on a reader that is reset first, versus a
     *   fresh reader never reset on an identical ring (the pre-rite stage entry). Asserts the two sequences (poll, poll)
     *   agree frame for frame on entryCount, epochChanged, lapped, presentationKind and the seqs requested, and that both
     *   match the literal arming expectation: first poll empty with no presentation, second poll exactly the entries
     *   published after arming (stamps from the model).
     * TA2 (user-observable): with the toggle off or the ring cold, the stage is frame for frame what it is today.
     * TA3 (semantics): L3 "On a cold ring this is the arming call itself"; the pre-rite baseline is the oracle, run
     *   from the same model, not from the code under test's discard flag.
     */
    @Test
    fun on_a_cold_ring_reset_poll_poll_equals_the_pre_rite_arming_sequence() {
        fun run(withReset: Boolean): Pair<ModelRing, List<List<Any>>> {
            val ring = ModelRing().apply {
                publish(40)
                pres = LuminousContentClock.Presentation(1, LuminousRingFormat.PRESENTATION_TIMESTAMP, true, SPS, 5_000L, 1_000_000_000L)
            }
            val reader = newReader(ring)
            if (withReset) reader.reset()
            val seen = mutableListOf<List<Any>>()
            fun snap(f: LuminousRingReader.Frame) {
                seen += listOf(f.ok, f.entryCount, f.epochChanged, f.lapped, f.presentationKind, f.contentStamp.isNaN())
            }
            snap(reader.poll(2L))
            ring.publish(3)
            val second = reader.poll(3L)
            snap(second)
            assertEquals(3, second.entryCount)
            for (k in 0 until 3) assertEquals((40L + k) * SPAN, second.stamp(k))
            return ring to seen
        }
        val (ringReset, withReset) = run(true)
        val (ringPlain, plain) = run(false)
        assertEquals(plain, withReset)
        assertEquals(ringPlain.seqsSeen, ringReset.seqsSeen)
        assertEquals(listOf(0L, 40L), ringReset.seqsSeen)
        assertEquals("first poll: arming, nothing, no presentation", 0, withReset[0][1])
        assertEquals(LuminousRingFormat.PRESENTATION_NONE, withReset[0][4])
    }

    /**
     * TA1 (what tested): a fresh, never-reset reader on a HOT ring with a backlog (6 published). Asserts its first poll is
     *   NOT a discard: it requests seq 0 and delivers all 6 entries (stamps 0..5*SPAN) and the presentation places the
     *   clock, i.e. the current behaviour is preserved (a new reader's initial state carries no discard flag).
     * TA2 (user-observable): every non-stage reader consumer (and existing tests' readers) behaves exactly as before.
     * TA3 (semantics): current `LuminousRingReader` initial state (nextSeq 0, no discard); the discard is an effect of
     *   reset() only. Expected entries come from the model's publish count.
     */
    @Test
    fun a_reader_never_reset_keeps_its_first_poll_unchanged() {
        val ring = hotRing(6)
        val f = newReader(ring).poll(2L)
        assertEquals(listOf(0L), ring.seqsSeen)
        assertEquals(6, f.entryCount)
        for (k in 0 until 6) assertEquals(k.toLong() * SPAN, f.stamp(k))
        assertTrue(f.epochChanged)
        assertEquals(LuminousRingFormat.PRESENTATION_TIMESTAMP, f.presentationKind)
        assertFalse(f.contentStamp.isNaN())
    }

    private enum class Fault { REFUSE, THROW, VERSION }

    /** Fails the first [failures] calls in the given way, then answers from the model; records every seq asked. */
    private class FaultyFirst(val inner: ModelRing, val fault: Fault, var failures: Int = 1) : LuminousRingSource {
        val seqs = mutableListOf<Long>()
        override fun copySince(seq: Long, buffer: ByteBuffer): Int {
            seqs += seq
            if (failures > 0) {
                failures--
                when (fault) {
                    Fault.REFUSE -> return -1
                    Fault.THROW -> throw IllegalStateException("native fault")
                    Fault.VERSION -> {
                        val n = inner.copySince(seq, buffer)
                        buffer.putInt(LuminousRingFormat.H_VERSION, LuminousRingFormat.FORMAT_VERSION + 1)
                        return n
                    }
                }
            }
            return inner.copySince(seq, buffer)
        }
    }

    private fun discardSurvivesFailedFirstCall(fault: Fault) {
        val ring = hotRing(100)
        val source = FaultyFirst(ring, fault)
        val reader = newReader(source)
        reader.reset()
        val bad = reader.poll(2L)
        assertFalse("the failed call is an empty, not-ok frame", bad.ok)
        assertEquals(0, bad.entryCount)

        val good = reader.poll(3L)                         // the first GOOD poll is the discard
        assertDiscardFrame(good)
        ring.publish(4)
        val next = reader.poll(4L)
        assertEquals(4, next.entryCount)
        for (k in 0 until 4) assertEquals((100L + k) * SPAN, next.stamp(k))
        assertFalse(next.lapped)
        assertEquals("failed call and the discard both ask 0 (cursor untouched by a failure); then the head", listOf(0L, 0L, 100L), source.seqs)
    }

    /**
     * TA1 (what tested): after reset() the source REFUSES (negative) on its first call, then answers normally, on a hot ring
     *   with 100 backlog entries. Asserts the first good poll is still the discard (no entries, no presentation, owned) and
     *   the poll after it delivers exactly the 4 entries published after it (stamps 100..103*1008), requested from seq 100.
     * TA2 (user-observable): a hiccup in the first frame of the stage never lets the old backlog onto the screen.
     * TA3 (semantics): L3 discard flag is consumed by the first poll that passes the refusal and version checks.
     */
    @Test
    fun a_refused_first_call_does_not_consume_the_discard() = discardSurvivesFailedFirstCall(Fault.REFUSE)

    /**
     * TA1 (what tested): as above, the first call THROWS a RuntimeException-family fault (guarded by the reader).
     * TA2 (user-observable): as above.
     * TA3 (semantics): the fault guard (G1 docket) yields an empty frame and leaves the discard pending.
     */
    @Test
    fun a_thrown_first_call_does_not_consume_the_discard() = discardSurvivesFailedFirstCall(Fault.THROW)

    /**
     * TA1 (what tested): as above, the first call returns a copy whose format VERSION mismatches (the model did copy the
     *   backlog and advance its lease; the reader must reject it and keep the discard pending).
     * TA2 (user-observable): as above.
     * TA3 (semantics): the version guard (LuminousRingFormat.FORMAT_VERSION) precedes the discard.
     */
    @Test
    fun a_version_mismatched_first_call_does_not_consume_the_discard() = discardSurvivesFailedFirstCall(Fault.VERSION)
}
