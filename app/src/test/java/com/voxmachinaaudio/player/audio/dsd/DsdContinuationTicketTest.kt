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
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Rite of the Unfolded Descent, G2-B coda (CC1 + CC3): the STATE MACHINE of [DsdContinuationTicket], the ticket a same-format gapless join rides on, the pre-read helper [primedDsdReader] the join PREWARM runs on its
 * own thread, and the key and the primed reader that travel with them, proved on the plain JVM with scripted readers. The ticket is staged PRIMED (its reader already holds the first chunk) and has three states: STAGED
 * (uncrossed), CROSSED and DEAD. The ticket's own monitor is the single linearization point between the producer's crossing and any cancellation, so these tests are the transition table: who may move it, from where, and
 * what each terminal state does to the reader it owns. The priming machinery of the G2-B seal (`beginPriming`, `finishPriming`, `expirePriming`, `endVerdict`, the in-flight outcomes) is CUT with the producer-side pre-read;
 * its tests were retired with it. Each test carries TA1 (the mechanical assertion), TA2 (what a listener loses), TA3 (the invariant it binds), per Doctrine/test_attestation_charter.md.
 */
class DsdContinuationTicketTest {

    private val key = DsdJoinKey(5_644_800L, 2)
    private val guard = AtomicBoolean(true)

    private fun reader(bytes: Int = 8_192) = ExtendableDsdReader(2, bytes)

    /** A ticket the way the prewarm stages one: over the PRIMED reader of [r]. */
    private fun ticket(r: DsdByteReader) = DsdContinuationTicket(requireNotNull(primedDsdReader(r)), key) { guard.get() }

    // TA1: walks a primed ticket through STAGED -> CROSSED, asserting at each step the state and the predicates (state STAGED and isLive true until the crossing; after it state CROSSED, isCrossed true, isLive still true);
    //      cross() returns the ticket's own reader (the primed one), which serves the pre-read chunk first, planar at the primed count, and then reads through to the incoming track; a crossed ticket cannot cross again and
    //      cannot be cancelled (cancel() false, the state unchanged, nothing closed); the reader is NOT closed by any live transition (the crossing hands its ownership to the decimator's swappable).
    // TA2: the hand-over from one DSD track to the next is a sequence the player takes in order, once; the first chunk of the next track is neither lost nor played twice.
    // TA3: the DsdContinuationTicket KDoc state table (STAGED always primed -> CROSSED); G2-B contract 11.10 item 6 and the coda contract 11.15 item 2 (the pre-read is the prewarm's: the ticket is staged primed).
    @Test
    fun `a ticket moves from staged to crossed once and the crossing serves the primed chunk first`() {
        val r = reader()
        val t = ticket(r)
        assertEquals("the prewarm's pre-read read the first chunk once", 1, r.calls)
        assertEquals(DsdContinuationTicket.State.STAGED, t.state)
        assertEquals(DsdContinuationTicket.State.STAGED, t.state); assertFalse(t.isCrossed); assertTrue(t.isLive)

        val crossed = t.cross()
        assertNotNull(crossed)
        assertSame("the crossing hands the ticket's own (primed) reader to the decimator", t.reader, crossed)
        assertEquals(DsdContinuationTicket.State.CROSSED, t.state)
        assertTrue(t.isCrossed); assertEquals(DsdContinuationTicket.State.CROSSED, t.state); assertTrue("a crossed ticket is a verdict in flight", t.isLive)
        val out = ByteArray(8_192 * 2)
        assertEquals("the primed chunk is served first, at its own (chunk) count", 4_096, crossed!!.readBytes(out, 8_192))
        for (c in 0 until 2) for (i in 0 until 4_096) assertEquals(ExtendableDsdReader.byteAt(c, i), out[c * 4_096 + i])
        assertEquals("then the reader beneath", 4_096, crossed.readBytes(out, 8_192))
        for (c in 0 until 2) for (i in 0 until 4_096) assertEquals(ExtendableDsdReader.byteAt(c, 4_096 + i), out[c * 4_096 + i])
        assertEquals("a live ticket never closes its reader", 0, r.closeCount)

        assertNull("a crossed ticket cannot cross again", t.cross())
        assertFalse("and cannot be cancelled", t.cancel())
        assertEquals(DsdContinuationTicket.State.CROSSED, t.state)
        assertEquals(0, r.closeCount)
    }

    // TA1: cancel() on a STAGED ticket returns true, moves it to DEAD and closes the reader exactly once; a second cancel() is true and closes nothing more; a dead ticket cannot cross and is not live; cancel(false) kills it
    //      WITHOUT closing the reader (the caller withdraws a ticket the producer never saw and still owns the reader). After the crossing cancel() returns FALSE (REFUSED), the state is unchanged and the reader is not closed.
    // TA2: removing or replacing the next track before the hand-over withdraws it cleanly (no leaked file), and once the hand-over has begun the player refuses to pretend it can be undone.
    // TA3: G2-B contract 11.10 item 5 ("cancelPendingSwap refuses after the crossing") and "Restart A cold"; the ticket's single linearization point.
    @Test
    fun `cancel is accepted before the crossing and refused after it`() {
        val r = reader()
        val t = ticket(r)
        assertTrue("cancel accepted", t.cancel())
        assertEquals(DsdContinuationTicket.State.DEAD, t.state)
        assertFalse(t.isLive)
        assertEquals("reader closed once", 1, r.closeCount)
        assertTrue("cancel is idempotent", t.cancel())
        assertEquals(1, r.closeCount)
        assertNull("a dead ticket cannot cross", t.cross())

        val keep = reader()
        val k = ticket(keep)
        assertTrue(k.cancel(closeTheReader = false))
        assertEquals(DsdContinuationTicket.State.DEAD, k.state)
        assertEquals("a withdrawn ticket leaves the reader to its caller", 0, keep.closeCount)

        val c = reader()
        val crossed = ticket(c)
        assertNotNull(crossed.cross())
        assertFalse("cancel after the crossing is REFUSED", crossed.cancel())
        assertEquals(DsdContinuationTicket.State.CROSSED, crossed.state)
        assertEquals("the crossed reader is not closed by a refused cancel", 0, c.closeCount)
    }

    // TA1: the crossing guard. A ticket whose guard says no (the staged request is no longer current: the generation moved on) is DISCARDED at cross(): cross() returns null, the state is DEAD, the reader is closed once,
    //      and a later cross() stays null; with the guard saying yes it crosses.
    // TA2: a hand-over prepared for a queue that has since changed (a skip, a new queue, an edit) never splices the stale track in; the stale track's file is closed.
    // TA3: G2-B contract 11.10 item 5 (generation guard at the crossing; "a stale generation is discarded"); the ticket carries the swappable's guard, not a second copy (cure contract 11.11 item 5).
    @Test
    fun `a stale guard kills the ticket at the crossing and closes its reader`() {
        val stale = reader()
        val t = ticket(stale)
        guard.set(false)
        assertNull("a stale ticket does not cross", t.cross())
        assertEquals(DsdContinuationTicket.State.DEAD, t.state)
        assertEquals(1, stale.closeCount)
        assertNull(t.cross())
        guard.set(true)

        val fresh = ticket(reader())
        assertNotNull("with the guard current it crosses", fresh.cross())
    }

    // TA1: abandon(): a STAGED ticket goes DEAD and the reader is closed once (the host closed, or the live source was replaced: the consumer resolves the ticket to a cold start); a CROSSED ticket goes DEAD WITHOUT closing
    //      the reader (the crossing swappable owns it now: closing it here would double-close); a DEAD ticket is left alone and closes nothing. No read is ever in flight on an uncrossed ticket (A's producer never reads B
    //      before the cross), so the close is immediate.
    // TA2: when playback stops while a next track is being prepared, the prepared file is released exactly once, and a track that has already begun to play is not closed under the player.
    // TA3: the ticket OWNERSHIP rule (the ticket owns the reader until the crossing; every uncrossed terminal state closes it); G2-B contract 11.10 item 6 ("a dead ticket resolves to a cold start").
    @Test
    fun `abandon closes an uncrossed reader once and never a crossed one`() {
        val r = reader()
        val t = ticket(r)
        t.abandon()
        assertEquals(DsdContinuationTicket.State.DEAD, t.state)
        assertEquals("closed once", 1, r.closeCount)
        t.abandon()
        assertEquals("idempotent", 1, r.closeCount)

        val c = reader()
        val crossed = ticket(c)
        assertNotNull(crossed.cross())
        crossed.abandon()
        assertEquals(DsdContinuationTicket.State.DEAD, crossed.state)
        assertEquals("a crossed reader is the decimator's, not the ticket's", 0, c.closeCount)
        crossed.abandon()
        assertEquals(0, c.closeCount)
    }

    // TA1: the reduction itself: the ticket has exactly the three states STAGED, CROSSED and DEAD (the enum's values, by name), its constructor takes exactly (reader, key, crossGuard) - no duration, no expected
    //      generation, no callbacks - and it carries NO priming state (no field named priming, primed or watchdog): the pre-read is the prewarm's, the ticket is staged primed.
    // TA2: none directly (structural); a second pending slot with a second generation guard beside the swappable's is how two answers to "is this still the right next track" would come to disagree.
    // TA3: the G2-B Veritas Reductor P1 and the cure contract 11.11 item 5; the coda contract 11.15 item 2 (the priming machinery is cut).
    @Test
    fun `the ticket is reduced to three states and carries no request and no priming of its own`() {
        assertEquals(listOf("STAGED", "CROSSED", "DEAD"), DsdContinuationTicket.State.values().map { it.name })
        val ctor = DsdContinuationTicket::class.java.declaredConstructors.single { !it.isSynthetic }
        assertEquals(listOf(DsdByteReader::class.java, DsdJoinKey::class.java, kotlin.jvm.functions.Function0::class.java), ctor.parameterTypes.toList())
        val fields = DsdContinuationTicket::class.java.declaredFields.map { it.name }
        for (gone in listOf("durationFrames", "expectedGeneration", "generationFn", "onCommitted", "onDead", "priming", "primedBuffer", "primedCount")) {
            assertFalse("the ticket must not carry $gone", fields.contains(gone))
        }
        val methods = DsdContinuationTicket::class.java.declaredMethods.map { it.name }
        for (gone in listOf("beginPriming", "finishPriming", "expirePriming", "endVerdict", "cancelReader", "isPrimed", "getPrimedOrCrossed")) {
            assertFalse("the ticket must not have $gone", methods.contains(gone))
        }
    }

    // TA1: primedDsdReader (the join prewarm's step, run on the CALLER's thread): on a healthy reader it reads the first chunk ONCE (4096 bytes per channel, or what the reader has) and returns a reader that serves exactly
    //      those bytes first and then reads through; the source reader is not closed. On a reader that THROWS on its first read it returns null; on a reader at its end (a read of 0) it returns null; in both the caller
    //      still owns the reader (closeCount 0: the helper closes nothing, the prewarm closes it and takes its fallback). The read happens on the calling thread (the thread name of the read is the caller's).
    // TA2: a next track that cannot be read at the moment the first ends never costs the first track a sample: the failure is the prewarm's, and the next track starts the ordinary way.
    // TA3: the coda contract 11.15 item 2 ("A pre-read failure takes the prewarm's existing legacy or cold fallback"); the ticket is staged primed.
    @Test
    fun `the prewarm pre-read primes a healthy reader and refuses a failed or empty one on the callers thread`() {
        val healthy = reader()
        val primed = primedDsdReader(healthy)
        assertNotNull(primed)
        assertEquals(1, healthy.calls)
        assertEquals(0, healthy.closeCount)
        val out = ByteArray(8_192 * 2)
        assertEquals(4_096, primed!!.readBytes(out, 8_192))
        for (c in 0 until 2) for (i in 0 until 4_096) assertEquals(ExtendableDsdReader.byteAt(c, i), out[c * 4_096 + i])
        assertEquals(1, healthy.calls)
        assertEquals(4_096, primed.readBytes(out, 8_192))
        assertEquals(2, healthy.calls)

        val failing = ExtendableDsdReader(2, 8_192, failFromIndex = 0, failWithoutExtension = true)
        assertNull("a throwing first read stages nothing", primedDsdReader(failing))
        assertEquals(1, failing.calls)
        assertEquals("the caller closes it, not the helper", 0, failing.closeCount)

        val empty = ExtendableDsdReader(2, 0)
        assertNull("a reader already at its end stages nothing", primedDsdReader(empty))
        assertEquals(0, empty.closeCount)

        var readOn: String? = null
        val spy = object : DsdByteReader by ExtendableDsdReader(2, 100) {
            override fun readBytes(output: ByteArray, bytesPerChannel: Int): Int { readOn = Thread.currentThread().name; throw IOException("scripted") }
        }
        val here = Thread.currentThread().name
        assertNull(primedDsdReader(spy))
        assertEquals("the pre-read runs on the calling thread", here, readOn)
    }

    // TA1: the PrimedDsdByteReader contract: the first readBytes serves the primed chunk at its stride (planar, count n) and refuses a request SMALLER than the primed count with IllegalStateException (the decimator's chunk is the
    //      size the pre-read used); exhaustion is false until the primed chunk is served; seekTo discards an unserved primed chunk and forwards the offset; close and cancel forward once; channel count, rate and seekability come from the inner.
    // TA2: the first chunk of the next track reaches the decimator whole and in the right place, so the music of the second track begins on its first sample; a seek never replays a stale chunk.
    // TA3: the PrimedDsdByteReader KDoc; the DsdByteReader planar-stride contract (G2-A: stride = the returned count).
    @Test
    fun `the primed reader serves its chunk first at the right stride`() {
        val inner = ExtendableDsdReader(2, 0, dsdRate = DsdRate.DSD64)
        val primedBytes = ByteArray(6) { (it + 1).toByte() }
        val reader = PrimedDsdByteReader(inner, primedBytes, 3)
        assertEquals(2, reader.channelCount)
        assertEquals(inner.dsdRateHz, reader.dsdRateHz)
        assertTrue(reader.isSeekable)
        assertFalse("the primed chunk is still to be served", reader.isExhausted)
        try {
            reader.readBytes(ByteArray(4), 2)
            org.junit.Assert.fail("a request below the primed count must be refused")
        } catch (_: IllegalStateException) { }
        val out = ByteArray(8)
        assertEquals(3, reader.readBytes(out, 4))
        assertEquals(primedBytes.toList(), out.copyOf(6).toList())
        assertTrue("after the chunk, the inner's exhaustion", reader.isExhausted)

        val innerSeek = ExtendableDsdReader(2, 100)
        val again = PrimedDsdByteReader(innerSeek, ByteArray(4), 2)
        assertEquals(40L, again.seekTo(40L))
        assertEquals(listOf(40L), innerSeek.seeks)
        val buf = ByteArray(32)
        assertEquals("seek discarded the unserved primed chunk: the next read is the inner's", 16, again.readBytes(buf, 16))
        assertEquals(ExtendableDsdReader.byteAt(0, 40), buf[0])
        again.cancel(); again.close()
        assertEquals(1, innerSeek.closeCount)
    }

    // TA1: the format key is (dsdRateHz, channelCount) and nothing else: DsdJoinKey has exactly these two fields (reflection), two keys with the same rate and channels are equal whatever the containers' bit order or DSDIFF
    //      channel order, and a key differs by rate alone or by channel count alone.
    // TA2: a DSF followed by a DFF of the same rate and channel count joins gaplessly; a track of another rate or channel count never does.
    // TA3: the Regent's ruling "Rebind, stay seamless" ("Bit order and DSDIFF channel order are NOT format keys ... The format key is (dsdRateHz, channelCount)").
    @Test
    fun `the join key is the rate and the channel count and nothing else`() {
        val fields = DsdJoinKey::class.java.declaredFields.filter { !java.lang.reflect.Modifier.isStatic(it.modifiers) }.map { it.name }.sorted()
        assertEquals(listOf("channelCount", "dsdRateHz"), fields)
        assertEquals(DsdJoinKey(2_822_400L, 2), DsdJoinKey(2_822_400L, 2))
        assertFalse(DsdJoinKey(2_822_400L, 2) == DsdJoinKey(5_644_800L, 2))
        assertFalse(DsdJoinKey(2_822_400L, 2) == DsdJoinKey(2_822_400L, 6))
        assertSame(key, key)
    }
}
