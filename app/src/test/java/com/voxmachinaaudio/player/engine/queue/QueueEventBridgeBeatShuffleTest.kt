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

package com.voxmachinaaudio.player.engine.queue

import com.voxmachinaaudio.player.audio.dsd.DsdContinuationTicket
import com.voxmachinaaudio.player.audio.source.SwappablePcmSource
import com.voxmachinaaudio.player.common.FidelityPolicy
import com.voxmachinaaudio.player.engine.workflow.OneFilePlaybackRequest
import kotlin.random.Random
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * A shuffle arranged by tempo, through the bridge's public entries: a press, a queue start and an audible boundary.
 *
 * RIG: [QueueShell]. Declared fakes: the shell, and the beat resolver, which returns fixed periods for the ids asked
 * and can be held open so that the queue changes between the read and the landing.
 *
 * With [ZeroRandom] a shuffle of s0..s4 from s0 is s0 s2 s3 s4 s1. The periods make the arranged order s0 s1 s4 s2 s3:
 * tail of s0 matches the head of s1 only, its tail the head of s4 only, its tail the head of s2 only; s3 has no beat.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class QueueEventBridgeBeatShuffleTest {

    private class Beats(private val ends: Map<Long, BeatOrder.Ends>) {
        val calls = CopyOnWriteArrayList<List<Long>>()
        private val jobs = LinkedBlockingQueue<Job>()
        @Volatile var gate: CompletableDeferred<Unit>? = null
        @Volatile var fails = false

        val resolve: suspend (List<Long>) -> Map<Long, BeatOrder.Ends> = { ids ->
            val job = currentCoroutineContext()[Job]!!
            calls.add(ids)
            jobs.add(job)
            gate?.await()
            check(!fails) { "test: the read fails" }
            ends.filterKeys { it in ids }
        }

        fun hold() {
            gate = CompletableDeferred()
        }

        /** The coroutine of the next read, once it has started. */
        fun awaitRead(): Job = requireNotNull(jobs.poll(5, TimeUnit.SECONDS)) { "no beats were read" }

        /** Lets a held read go and waits for what follows it. */
        fun land(job: Job = awaitRead()) {
            gate?.complete(Unit)
            runBlocking { withTimeout(5_000) { job.join() } }
        }
    }

    private fun ends(head: Double, tail: Double) = BeatOrder.Ends(headPeriodSec = head, tailPeriodSec = tail)

    private val periods = mapOf(
        1L to ends(0.7, 0.5), 2L to ends(0.5, 0.4), 3L to ends(0.6, 0.8), 5L to ends(0.4, 0.6),
    )

    private val natural = listOf("s0", "s1", "s2", "s3", "s4")
    private val plain = listOf("s0", "s2", "s3", "s4", "s1")
    private val arranged = listOf("s0", "s1", "s4", "s2", "s3")

    private fun track(i: Int) =
        OneFilePlaybackRequest(id = i + 1L, uriString = "content://t/s$i", displayName = "s$i", durationMs = 10_000L)

    private val tracks = (0..4).map(::track)

    private fun shell(beats: Beats, list: List<OneFilePlaybackRequest> = tracks) =
        QueueShell(QueueManager(list, random = ZeroRandom()), ends = beats.resolve)

    private fun QueueShell.order() = manager.displayOrderSnapshot().first.map { it.request.displayName }
    private fun QueueShell.entries() = manager.displayOrderSnapshot().first.map { it.entryId }
    private fun QueueShell.published() = publisher.diagnostics.value.queue
    private fun QueueShell.press(mode: ShuffleMode = ShuffleMode.ON) = bridge.setShuffleMode(mode)

    private fun settle() = Thread.sleep(300)

    private fun eventually(what: String, condition: () -> Boolean) {
        val deadline = System.nanoTime() + 5_000_000_000L
        while (!condition() && System.nanoTime() < deadline) Thread.sleep(5)
        assertTrue(what, condition())
    }

    /**
     * TA1: a press that turns shuffle on, with the read held; asserts the plain shuffle stands before the read returns,
     *   then the arranged order, the same entry ids, current entry and generation, no restart or stop, and the published
     *   next song.
     * TA2: Shuffle takes effect at once, the playing song is not touched, and the list then settles with every song once.
     * TA3: queue.Q10.
     */
    @Test
    fun `a press shuffles at once and then arranges the upcoming songs`() {
        val beats = Beats(periods)
        val r = shell(beats)
        beats.hold()
        r.press()
        val read = beats.awaitRead()
        assertEquals(plain, r.order())
        assertEquals(setOf(1L, 2L, 3L, 4L, 5L), beats.calls.single().toSet())
        val generation = r.coordinator.currentGeneration.get()

        beats.land(read)

        assertEquals(arranged, r.order())
        assertEquals(listOf(0L, 1L, 4L, 2L, 3L), r.entries())
        assertEquals(0L, r.manager.currentEntryId())
        assertEquals(generation, r.coordinator.currentGeneration.get())
        assertTrue(r.restarts.isEmpty())
        assertEquals(0, r.stops.get())
        assertEquals("s1", r.published()?.nextTrack?.displayName)
        assertTrue("${r.escaped}", r.escaped.isEmpty())
    }

    /**
     * TA1: a successor staged while the read is held; the arrangement changes the true next; asserts the staged ticket
     *   is cancelled and its reader closed once.
     * TA2: the song prepared to follow is dropped when it no longer follows, so the listed next song is the one heard.
     * TA3: queue.Q10; a staged swap is withdrawn when the true next changes.
     */
    @Test
    fun `a staged successor is withdrawn when the arrangement changes the next song`() {
        val beats = Beats(periods)
        val r = shell(beats)
        beats.hold()
        r.press()
        val read = beats.awaitRead()
        r.stage("primed")
        beats.land(read)

        assertEquals(arranged, r.order())
        assertEquals(DsdContinuationTicket.State.DEAD, r.ticket.state)
        assertEquals(1, r.reader.closeCount)
        assertFalse(r.swappable.hasPendingSwap)
    }

    /**
     * TA1: the same press with each term of the condition false (another pipeline owns the output, Bit-Perfect, Source
     *   Matching, both crossfade lengths 0): the order is the plain shuffle of the same draws and no beats are read. With
     *   only the transition length, or only the skip length, above 0 it is arranged.
     * TA2: without a crossfade under Wide on USB, Shuffle is what it was.
     * TA3: queue.Q10, the condition of the arrangement.
     */
    @Test
    fun `with the condition false a press gives the plain shuffle and reads nothing`() {
        val falsified = listOf<Pair<String, (QueueShell) -> Unit>>(
            "not USB" to { it.usbOwns = false },
            "Bit-Perfect" to { it.policy = FidelityPolicy.BIT_PERFECT },
            "Source Matching" to { it.policy = FidelityPolicy.SOURCE_MATCHING },
            "no crossfade" to { it.skipSeconds = 0 },
        )
        for ((label, falsify) in falsified) {
            val beats = Beats(periods)
            val r = shell(beats)
            falsify(r)
            r.press()
            settle()
            assertEquals(label, plain, r.order())
            assertTrue(label, beats.calls.isEmpty())
        }
        for ((transition, skip) in listOf(2 to 0, 0 to 2)) {
            val beats = Beats(periods)
            val r = shell(beats)
            r.transitionSeconds = transition
            r.skipSeconds = skip
            r.press()
            beats.land()
            assertEquals("$transition/$skip", arranged, r.order())
        }
    }

    /**
     * TA1: with the read held, one thing changes: the output leaves USB, the policy leaves Wide, both lengths go to 0, a
     *   song is added, the current song moves on, shuffle is turned off, or a cut becomes pending; asserts the landing
     *   leaves the queue as that change left it, publishes nothing and restarts nothing.
     * TA2: an arrangement never reorders a queue the listener has since changed.
     * TA3: queue.Q10: dropped whole.
     */
    @Test
    fun `a landing is dropped whole when what it was asked for no longer holds`() {
        val changes = listOf<Triple<String, List<String>, (QueueShell) -> Unit>>(
            Triple("not USB", plain, { r: QueueShell -> r.usbOwns = false }),
            Triple("not Wide", plain, { r: QueueShell -> r.policy = FidelityPolicy.BIT_PERFECT }),
            Triple("no crossfade", plain, { r: QueueShell -> r.skipSeconds = 0 }),
            Triple("a song added", listOf("s0", "x", "s2", "s3", "s4", "s1"), { r: QueueShell -> r.bridge.appendToQueue(listOf(track(0).copy(id = 9L, displayName = "x"))) }),
            Triple("a song put next", listOf("s0", "x", "s2", "s3", "s4", "s1"), { r: QueueShell -> r.bridge.playNext(listOf(track(0).copy(id = 9L, displayName = "x"))) }),
            Triple("the current song moved on", plain, { r: QueueShell -> r.manager.advance() }),
            Triple("shuffle turned off", natural, { r: QueueShell -> r.press(ShuffleMode.OFF) }),
            Triple("a cut made since", plain, { r: QueueShell -> r.coordinator.currentGeneration.incrementAndGet(); r.setCutPending(true) }),
        )
        for ((label, expected, change) in changes) {
            val beats = Beats(periods)
            val r = shell(beats)
            beats.hold()
            r.press()
            val read = beats.awaitRead()
            change(r)
            val before = r.published()
            val generation = r.coordinator.currentGeneration.get()
            beats.land(read)
            settle()

            assertEquals(label, expected, r.order())
            assertSame(label, before, r.published())
            assertEquals(label, generation, r.coordinator.currentGeneration.get())
            assertTrue(label, r.restarts.isEmpty())
            assertEquals("$label: not asked again", 1, beats.calls.size)
        }
    }

    /** s4 heads at 0.8 s, the tail of s2: the order started from s2 differs from the order started from s0. */
    private val handOverPeriods = periods + (5L to ends(0.8, 0.6))

    /** The plain shuffle with its next song kept and the songs after it arranged from s2. */
    private val keptNext = listOf("s0", "s2", "s4", "s3", "s1")

    private val handOvers = listOf<Pair<String, (QueueShell) -> Unit>>(
        "join crossed" to { r -> r.stage("crossed") },
        "commit in flight" to { r ->
            r.stage("primed")
            SwappablePcmSource::class.java.getDeclaredField("commitInFlight").also { it.isAccessible = true }
                .set(r.swappable, true)
        },
        "transition pending" to { r ->
            r.stage("primed")
            r.bridge.pendingTransitionCount.set(1)
        },
    )

    /** Every queue snapshot published from now on. */
    private fun QueueShell.publishes(): List<Any?> {
        val seen = CopyOnWriteArrayList<Any?>()
        publisher.diagnostics.map { it.queue }.distinctUntilChanged().drop(1).onEach { seen.add(it) }
            .launchIn(CoroutineScope(Dispatchers.Unconfined))
        return seen
    }

    /**
     * TA1: for each of a crossed join, a commit in flight and a pending transition, with shuffle ON (a press) and OFF (a
     *   shuffled start), the hand-over begins while the read is held; asserts the next song keeps its place, the songs
     *   after it are arranged from its tail, the staged ticket stands, no restart or stop and one publish; for the two
     *   terms ahead of the commit, then commits the staged song and reaches its audible boundary, and asserts that the
     *   song is current in its old place with the arranged song published as next.
     * TA2: Shuffle pressed while one song hands over to the next arranges at once; the song already on its way is the
     *   one heard, with no restart.
     * TA3: queue.Q10: during a hand-over the next entry keeps its place and the order starts from it.
     */
    @Test
    fun `during a hand-over the next song keeps its place and the order starts from it`() {
        for ((term, begin) in handOvers) for (shuffleOn in listOf(true, false)) {
            val label = "$term, shuffle ${if (shuffleOn) "on" else "off"}"
            val beats = Beats(handOverPeriods)
            val r = if (shuffleOn) shell(beats) else emptyShell(beats)
            beats.hold()
            if (shuffleOn) r.press() else start(r, listOf(0, 2, 3, 4, 1).map(::track), shuffled = true)
            val read = beats.awaitRead()
            begin(r)
            val ticketState = r.ticket.state
            val next = r.manager.trueNextEntryId()
            val staged = requireNotNull(r.manager.nextTrack())
            val generation = r.coordinator.currentGeneration.get()
            val stops = r.stops.get()
            val published = r.publishes()

            beats.land(read)

            assertEquals(label, keptNext, r.order())
            assertEquals(label, next, r.manager.trueNextEntryId())
            assertEquals(label, ticketState, r.ticket.state)
            assertEquals(label, 0, r.reader.closeCount)
            assertTrue(label, r.swappable.hasPendingSwap)
            assertTrue(label, r.restarts.isEmpty())
            assertEquals(label, stops, r.stops.get())
            assertEquals(label, generation, r.coordinator.currentGeneration.get())
            assertEquals("$label: published once", 1, published.size)

            // A pending transition is already committed: see the press made after a commit, below.
            if (term == "transition pending") continue
            boundary(r, commit(r, staged))

            assertEquals("$label: the hand-over lands on the kept song", "s2", r.published()?.currentTrack?.displayName)
            assertEquals("$label: in its old place", 1, r.published()?.currentDisplayIndex)
            assertEquals(label, "s4", r.published()?.nextTrack?.displayName)
            assertEquals(label, keptNext, r.order())
            assertEquals(label, stops, r.stops.get())
        }
    }

    /**
     * TA1: a shuffled queue commits its next song; before the audible boundary shuffle is turned off and on again, and
     *   the arrangement lands; asserts the song after the committed one keeps its place, the rest is arranged from its
     *   tail, and the boundary applies the committed song.
     * TA2: Shuffle pressed while the new song is on its way to the speaker arranges at once and skips nothing.
     * TA3: queue.Q10: during a pending transition the next entry keeps its place and the order starts from it.
     */
    @Test
    fun `a press between the commit and its boundary keeps the next song`() {
        val beats = Beats(periods + (5L to ends(0.4, 0.6)) + (3L to ends(0.6, 0.8)))
        val r = shell(beats)
        r.manager.setShuffleMode(ShuffleMode.ON)
        val commands = commit(r, requireNotNull(r.manager.nextTrack()))
        r.press(ShuffleMode.OFF)
        beats.hold()
        r.press()
        val read = beats.awaitRead()
        assertEquals(listOf("s2", "s1", "s3", "s4", "s0"), r.order())

        beats.land(read)

        assertEquals(listOf("s2", "s1", "s4", "s3", "s0"), r.order())
        boundary(r, commands)
        assertEquals("s2", r.published()?.currentTrack?.displayName)
        assertEquals("s1", r.published()?.nextTrack?.displayName)
        assertTrue(r.restarts.isEmpty())
    }

    /**
     * TA1: a press whose arrangement lands during a pending transition, then Play next, then the transition's audible
     *   boundary and a settled transport; asserts the inserted song stays next, the order stands and nothing more is read.
     * TA2: a song queued to play next after the press is never moved by it later.
     * TA3: queue.Q10: an arrangement is made once; nothing is held for later.
     */
    @Test
    fun `play next after a press in a hand-over keeps its place`() {
        val beats = Beats(handOverPeriods)
        val r = shell(beats)
        beats.hold()
        r.press()
        val read = beats.awaitRead()
        r.bridge.pendingTransitionCount.set(1)
        beats.land(read)
        r.bridge.pendingTransitionCount.set(0)

        r.bridge.playNext(listOf(track(0).copy(id = 9L, displayName = "x")))
        val expected = listOf("s0", "x", "s2", "s4", "s3", "s1")
        assertEquals(expected, r.order())

        boundary(r)
        r.bridge.publishPassageConfig("start")
        settle()

        assertEquals(expected, r.order())
        assertEquals(1, beats.calls.size)
    }

    /** The queue's own commit of the song that was staged, as the drain swap makes it, with its transition counted. */
    private fun commit(r: QueueShell, staged: OneFilePlaybackRequest): List<QueueCommand> {
        val commands = r.coordinator.commitDrainSwap(r.manager.currentTrack(), staged, r.coordinator.currentGeneration.get())
        assertTrue("$commands", commands.none { it is QueueCommand.StopSession })
        r.bridge.pendingTransitionCount.set(1)
        return commands
    }

    /** The audible boundary of a hand-over, through the bridge's own entry. */
    private fun boundary(r: QueueShell, commands: List<QueueCommand> = emptyList()) {
        r.bridge.pendingTransitions.add(
            QueueEventBridge.PendingTransition(
                generation = r.coordinator.currentGeneration.get(), newTrackOffsetFrames = 0L, newDurationFrames = 100L,
                trackName = "t", request = r.manager.currentTrack()!!, sourceMetadata = null, fileDurationMs = null,
                fromTrack = null, epoch = r.bridge.cancellationEpoch.get(), displayCommands = commands,
            ),
        )
        r.bridge.pendingTransitionCount.set(1)
        r.bridge.handleBoundaryEvent(r.bridge.cancellationEpoch.get())
    }

    /**
     * TA1: a Shuffle All on a playing session while a join is crossed, so that its cut is pending and the hand-over open
     *   when the arrangement lands; asserts the second song keeps its place, the rest is arranged from its tail, and
     *   nothing is published ahead of the cut.
     * TA2: Shuffle All pressed just as one song runs into the next still arranges the new queue from its second song.
     * TA3: queue.Q10: the next entry keeps its place and the order starts from it, under the start's own cut.
     */
    @Test
    fun `a shuffle all under a crossed join is arranged from the second song`() {
        val beats = Beats(handOverPeriods)
        val r = shell(beats)
        r.playingSession()
        r.stage("crossed")
        r.bridge.startQueuePlayback(listOf(0, 2, 3, 4, 1).map(::track), 0, shuffled = true)
        beats.land()

        assertEquals(keptNext, r.order())
        assertNull(r.published())
        assertTrue(r.restarts.isEmpty())
    }

    /**
     * TA1: three songs whose shuffle equals their natural order; with the read held, shuffle is turned off; asserts the
     *   list stands, and, without the second press, that the same read moves the matching song up.
     * TA2: Shuffle turned off again before the arrangement lands leaves the natural order alone.
     * TA3: queue.Q10: dropped when the press it answers has been undone.
     */
    @Test
    fun `shuffle turned off before the landing moves nothing even when the order is unchanged`() {
        val three = (0..2).map(::track)
        val matching = mapOf(1L to ends(0.7, 0.5), 2L to ends(2.0, 0.9), 3L to ends(0.5, 0.9))
        for (turnedOff in listOf(true, false)) {
            val beats = Beats(matching)
            val r = QueueShell(QueueManager(three, random = IdentityRandom()), ends = beats.resolve)
            beats.hold()
            r.press()
            val read = beats.awaitRead()
            assertEquals(listOf("s0", "s1", "s2"), r.order())
            if (turnedOff) r.press(ShuffleMode.OFF)
            beats.land(read)

            assertEquals(if (turnedOff) listOf("s0", "s1", "s2") else listOf("s0", "s2", "s1"), r.order())
        }
    }

    /** Every draw is the highest, so each swap of the shuffle is with itself and the order stays natural. */
    private class IdentityRandom : Random() {
        override fun nextBits(bitCount: Int): Int = 0
        override fun nextInt(until: Int): Int = until - 1
    }

    /**
     * TA1: a press on a queue with nothing playing (queue mode off, as after Stop or a return from the Android mixer),
     *   with USB owning the output and without.
     * TA2: the button answers when nothing is playing, and the list shows the shuffle.
     * TA3: queue.Q10; with another pipeline as owner the press is left to it.
     */
    @Test
    fun `a press on an idle queue takes effect only when USB owns the output`() {
        val beats = Beats(periods)
        val r = shell(beats)
        r.setSessionActive(false)
        r.set("queueMode", false)
        r.press()
        beats.land()
        assertEquals(arranged, r.order())
        assertEquals("s1", r.published()?.nextTrack?.displayName)

        val elsewhere = shell(Beats(periods))
        elsewhere.setSessionActive(false)
        elsewhere.set("queueMode", false)
        elsewhere.usbOwns = false
        elsewhere.press()
        assertEquals(natural, elsewhere.order())
        assertNull(elsewhere.published())
    }

    /**
     * TA1: shuffle turned on under Bit-Perfect; then Wide with a crossfade is chosen and published; asserts nothing moves
     *   and nothing is read; the next press turns shuffle off (natural order, nothing read), and the press after arranges.
     *   Then the policy leaves Wide again and the order stays.
     * TA2: choosing a mode never reshuffles the queue; only Shuffle does.
     * TA3: queue.Q10: no change of mode or slider reorders the queue.
     */
    @Test
    fun `a change of mode or slider moves nothing and the next press does`() {
        val beats = Beats(periods)
        val r = shell(beats)
        r.policy = FidelityPolicy.BIT_PERFECT
        r.press()
        r.policy = FidelityPolicy.WIDE
        for ((transition, skip) in listOf(0 to 0, 4 to 4)) {
            r.transitionSeconds = transition
            r.skipSeconds = skip
            r.bridge.publishPassageConfig("policy")
        }
        settle()
        assertEquals(plain, r.order())
        assertTrue(beats.calls.isEmpty())

        r.press(ShuffleMode.OFF)
        settle()
        assertEquals(natural, r.order())
        assertTrue(beats.calls.isEmpty())

        r.press()
        beats.land()
        assertEquals(arranged, r.order())

        r.policy = FidelityPolicy.BIT_PERFECT
        r.bridge.publishPassageConfig("policy")
        settle()
        assertEquals(arranged, r.order())
        assertEquals(1, beats.calls.size)
    }

    private fun start(
        r: QueueShell, list: List<OneFilePlaybackRequest>, index: Int = 0,
        shuffled: Boolean = false, keepOrder: Boolean = false,
    ) {
        r.setSessionActive(false)
        r.set("queueMode", false)
        r.bridge.startQueuePlayback(list, index, shuffled = shuffled, keepOrder = keepOrder)
    }

    private fun emptyShell(beats: Beats) = shell(beats, emptyList())

    /**
     * TA1: a start of an already shuffled list with shuffle OFF (a Shuffle All), with the read held; asserts the first
     *   song stays current, every name keeps its entry id, and the arranged order; and a start of a natural list with the
     *   shuffle button ON.
     * TA2: Shuffle All and a song tapped with Shuffle on start at once and continue in matched order.
     * TA3: queue.Q10: asked by a start made by hand that is shuffled or made while shuffle is on.
     */
    @Test
    fun `a start made by hand is arranged when shuffled or when shuffle is on`() {
        val beats = Beats(periods)
        val r = emptyShell(beats)
        beats.hold()
        start(r, listOf(0, 2, 3, 4, 1).map(::track), shuffled = true)
        val read = beats.awaitRead()
        val ids = r.order().zip(r.entries()).toMap()
        val current = r.manager.currentEntryId()
        beats.land(read)
        assertEquals(arranged, r.order())
        assertEquals(arranged.map { ids.getValue(it) }, r.entries())
        assertEquals(current, r.manager.currentEntryId())
        assertEquals("s1", r.published()?.nextTrack?.displayName)

        val buttonBeats = Beats(periods)
        val button = emptyShell(buttonBeats)
        button.manager.setShuffleMode(ShuffleMode.ON)
        start(button, tracks)
        buttonBeats.land()
        assertEquals(arranged, button.order())
    }

    /**
     * TA1: a start in natural order with shuffle OFF, and a shuffled start under Bit-Perfect; asserts the order given and
     *   that nothing is read.
     * TA2: an album or a playlist played in order is never reordered, and the Bit-Perfect playlist is always plain.
     * TA3: queue.Q10.
     */
    @Test
    fun `a start in order and a Bit-Perfect start are left alone`() {
        val beats = Beats(periods)
        val inOrder = emptyShell(beats)
        start(inOrder, tracks)
        val bitPerfect = emptyShell(beats)
        bitPerfect.policy = FidelityPolicy.BIT_PERFECT
        start(bitPerfect, plain.map { tracks[it.drop(1).toInt()] }, shuffled = true)
        settle()
        assertEquals(natural, inOrder.order())
        assertEquals(plain, bitPerfect.order())
        assertTrue(beats.calls.isEmpty())
    }

    /**
     * TA1: a shuffled queue, then a start of its own tracks at raw index 3 that keeps the order, under Wide with a
     *   crossfade on USB; that entry lies further on in the play order; asserts it alone is brought forward to before the
     *   pointer's entry, the others keep their order, every song keeps its entry id and nothing is read.
     * TA2: when the DAC comes back the song that was playing plays, and the rest of the queue follows as it was.
     * TA3: queue.Q10: a restart at an entry further on in a shuffled order only brings that entry forward.
     */
    @Test
    fun `a restart keeps the order and the entry ids`() {
        val beats = Beats(periods)
        val r = shell(beats)
        r.policy = FidelityPolicy.BIT_PERFECT
        r.press()
        r.policy = FidelityPolicy.WIDE
        val ids = r.ids()

        start(r, r.manager.snapshot().tracks, index = 3, keepOrder = true)
        settle()

        assertEquals(listOf("s3", "s0", "s2", "s4", "s1"), r.order())
        assertEquals(ids, r.ids())
        assertEquals("s3", r.manager.currentTrack()?.displayName)
        assertEquals(3L, r.manager.currentEntryId())
        assertTrue(beats.calls.isEmpty())
    }

    private val ten = (0..9).map(::track)

    /** A ten-song queue with nothing read, its pointer moved [steps] songs on. */
    private fun tenShell(beats: Beats, steps: Int, shuffleFirst: Boolean = false): QueueShell {
        val r = shell(beats, ten)
        if (shuffleFirst) r.manager.setShuffleMode(ShuffleMode.ON)
        repeat(steps) { r.manager.advance() }
        return r
    }

    private fun QueueShell.ids() = manager.displayOrderSnapshot().first.associate { it.request.displayName to it.entryId }

    private fun QueueShell.upcoming(): List<String> {
        val (entries, current) = manager.displayOrderSnapshot()
        return entries.drop(current + 1).map { it.request.displayName }
    }

    /**
     * TA1: a song at raw 0 is left with shuffle OFF, the pointer moves on to raw 5, shuffle is turned on there, which
     *   puts raw 0 last, and raw 0 is restarted keeping the order; asserts raw 0 is current, the pointer's song follows it
     *   and then the songs that were upcoming in their order, under their entry ids, and that playing to the end reaches
     *   each of them.
     * TA2: when the DAC comes back to the song left on it, the listener would otherwise never hear the eight songs that
     *   were still to come between the song then playing and that one.
     * TA3: queue.Q10: a restart at an entry further on in a shuffled order only brings that entry forward, so that none
     *   is passed over.
     */
    @Test
    fun `a restart at a song further on passes over no unplayed song`() {
        val beats = Beats(periods)
        val r = tenShell(beats, steps = 5)
        r.usbOwns = false
        r.press()
        r.usbOwns = true
        assertEquals("s5", r.manager.currentTrack()?.displayName)
        val before = r.upcoming()
        assertEquals("raw 0 lies well after the pointer", before.lastIndex, before.indexOf("s0"))
        val ids = r.ids()

        start(r, r.manager.snapshot().tracks, index = 0, keepOrder = true)
        settle()

        assertEquals("s0", r.manager.currentTrack()?.displayName)
        assertEquals(ids["s0"], r.manager.currentEntryId())
        val remaining = listOf("s5") + (before - "s0")
        assertEquals(remaining, r.upcoming())
        assertEquals(ids, r.ids())
        val heard = mutableListOf("s0")
        while (r.manager.nextTrack() != null && heard.size <= ten.size) {
            r.manager.advance()
            heard.add(r.manager.currentTrack()!!.displayName)
        }
        assertEquals(listOf("s0") + remaining, heard)
        assertTrue(beats.calls.isEmpty())
    }

    /**
     * TA1: the next song is committed and the session dies before its boundary, shuffle is turned on while idle, and the
     *   song still heard is restarted keeping the order; asserts the committed song is upcoming, directly after it.
     * TA2: a song the queue had moved to but the listener never heard is not lost when playback comes back.
     * TA3: queue.Q10: a restart brings the entry forward so that none is passed over.
     */
    @Test
    fun `a restart after an unheard commit keeps the committed song upcoming`() {
        val r = shell(Beats(periods))
        commit(r, requireNotNull(r.manager.nextTrack()))
        assertEquals("s1", r.manager.currentTrack()?.displayName)
        r.setSessionActive(false)
        r.bridge.pendingTransitionCount.set(0)
        r.usbOwns = false
        r.press()
        r.usbOwns = true
        assertEquals("the song heard now lies after the pointer", "s0", r.upcoming().last())
        val ids = r.ids()

        start(r, r.manager.snapshot().tracks, index = 0, keepOrder = true)

        assertEquals("s0", r.manager.currentTrack()?.displayName)
        assertEquals(listOf("s1", "s2", "s3", "s4"), r.upcoming())
        assertEquals(ids, r.ids())
    }

    /**
     * TA1: a shuffled queue two songs in; restarts keeping the order at the entry before the pointer and at the one under
     *   it; asserts the play order and entry ids stand and the pointer is on that entry.
     * TA2: coming back to a song already reached leaves the list as it was.
     * TA3: queue.Q10: only an entry further on in a shuffled order is brought forward.
     */
    @Test
    fun `a restart at or behind the pointer moves nothing`() {
        for (index in listOf(2, 3)) {
            val r = shell(Beats(periods))
            r.manager.setShuffleMode(ShuffleMode.ON)
            repeat(2) { r.manager.advance() }
            assertEquals("s3", r.manager.currentTrack()?.displayName)
            val ids = r.ids()

            start(r, r.manager.snapshot().tracks, index = index, keepOrder = true)

            assertEquals("raw $index", plain, r.order())
            assertEquals("raw $index", ids, r.ids())
            assertEquals("raw $index", "s$index", r.manager.currentTrack()?.displayName)
        }
    }

    /**
     * TA1: with shuffle OFF, restarts keeping the order at entries after and before the pointer; asserts the natural
     *   order stands and the pointer is at the raw index.
     * TA2: without Shuffle the list keeps its order and playback goes on from the song resumed.
     * TA3: queue.Q10: no restart of the queue's own tracks reorders the queue.
     */
    @Test
    fun `a restart with shuffle off moves only the pointer`() {
        for (index in listOf(8, 0)) {
            val r = tenShell(Beats(periods), steps = 5)
            val ids = r.ids()

            start(r, r.manager.snapshot().tracks, index = index, keepOrder = true)

            assertEquals("raw $index", ten.map { it.displayName }, r.order())
            assertEquals("raw $index", ids, r.ids())
            assertEquals("raw $index", index, r.manager.snapshot().currentIndex)
        }
    }

    /**
     * TA1: a jump, through the queue's own event, to the last song of a shuffled order; asserts it is current and no
     *   entry moved.
     * TA2: tapping a song far down a shuffled list plays it where it stands.
     * TA3: queue.Q10: bringing an entry forward belongs to the restart alone.
     */
    @Test
    fun `a tapped song is jumped to with nothing moved`() {
        val r = tenShell(Beats(periods), steps = 0, shuffleFirst = true)
        r.setSessionActive(false)
        val order = r.order()
        val ids = r.ids()
        assertEquals("s1", order.last())

        r.coordinator.onEvent(QueueEvent.JumpTo(1, false))

        assertEquals("s1", r.manager.currentTrack()?.displayName)
        assertEquals(order, r.order())
        assertEquals(ids, r.ids())
    }

    /**
     * TA1: a skip leaves its cut pending; shuffle is pressed in that generation; asserts the upcoming songs are arranged
     *   from the cut's target, which stays current, and that the cut then commits and publishes that queue.
     * TA2: Shuffle pressed just after Skip arranges the list, and the song skipped to is the one heard.
     * TA3: queue.Q10: dropped for a cut made after it was asked, not for one already pending.
     */
    @Test
    fun `a press while a skip's cut is pending is arranged`() {
        val beats = Beats(periods)
        val r = shell(beats)
        r.coordinator.onEvent(QueueEvent.SkipNext)
        assertTrue(r.coordinator.isImmediateCutPending)
        val generation = r.coordinator.currentGeneration.get()
        beats.hold()
        r.press()
        val read = beats.awaitRead()
        assertEquals(listOf("s1", "s2", "s3", "s4", "s0"), r.order())

        beats.land(read)

        val expected = listOf("s1", "s4", "s2", "s3", "s0")
        assertEquals(expected, r.order())
        assertEquals("s1", r.manager.currentTrack()?.displayName)
        assertTrue(r.restarts.isEmpty())
        val cut = r.coordinator.commitImmediateCut(tracks[0], tracks[1], generation)
        val published = cut.filterIsInstance<QueueCommand.PublishSnapshot>().single().snapshot
        assertEquals("s1", published.currentTrack?.displayName)
        assertEquals("s4", published.nextTrack?.displayName)
        assertEquals(expected, published.displayOrder.map { it.request.displayName })
    }

    /**
     * TA1: a press with the read held, then a skip before the landing; asserts the plain shuffle stands, nothing more is
     *   published and nothing restarts.
     * TA2: a Skip made before the arrangement arrives is not followed by the list moving under it.
     * TA3: queue.Q10: dropped when a cut made after it was asked is pending.
     */
    @Test
    fun `a skip made after the press drops the arrangement`() {
        val beats = Beats(periods)
        val r = shell(beats)
        beats.hold()
        r.press()
        val read = beats.awaitRead()
        r.coordinator.onEvent(QueueEvent.SkipNext)
        val before = r.published()

        beats.land(read)

        assertEquals(plain, r.order())
        assertEquals("s2", r.manager.currentTrack()?.displayName)
        assertSame(before, r.published())
        assertTrue(r.restarts.isEmpty())
    }

    /**
     * TA1: the same queue with s2 a server song whose periods would match nothing differently if asked for; asserts its
     *   id is never asked for and the arranged order; a read that fails leaves the plain shuffle and lets nothing escape.
     * TA2: streamed songs are never looked up and keep their random place; a library read that fails changes nothing.
     * TA3: queue.Q10; only library songs have beat rows.
     */
    @Test
    fun `server songs are never asked for and a failed read changes nothing`() {
        val beats = Beats(periods + (3L to ends(0.5, 0.4)))
        val r = shell(beats, tracks.map { if (it.id == 3L) it.copy(sourceServerId = "server") else it })
        r.press()
        beats.land()
        assertFalse(3L in beats.calls.single())
        assertEquals(arranged, r.order())

        val failing = Beats(periods).apply { fails = true }
        val f = shell(failing)
        f.press()
        failing.land()
        settle()
        assertEquals(plain, f.order())
        assertTrue("${f.escaped}", f.escaped.isEmpty())
    }

    /**
     * TA1: a queue of 600: the only two matching heads are on raw tracks 5 and 505, and a song beyond the first 500
     *   upcoming is removed while the read is held. Asserts at most 501 ids are asked, track 505 among none of them,
     *   the landing still happens, and only track 5 moves.
     * TA2: a very long queue is arranged at its front; the rest stays plainly random.
     * TA3: queue.Q10: at most the next 500 entries are arranged.
     */
    @Test
    fun `only the next five hundred songs are arranged`() {
        val many = (0 until 600).map(::track)
        val periods = (0 until 600).associate { i ->
            i + 1L to when (i) {
                5, 505 -> ends(0.5, 0.5)
                0 -> ends(3.0, 0.5)
                else -> ends(2.0, 0.5)
            }
        }
        val beats = Beats(periods)
        val r = shell(beats, many)
        beats.hold()
        r.press()
        val read = beats.awaitRead()
        r.manager.removeTrack(550)
        beats.land(read)

        assertTrue("${beats.calls.single().size}", beats.calls.single().size <= 501)
        assertFalse(506L in beats.calls.single())
        val expected = listOf(0, 5) + (2..4) + (6..599).filter { it != 550 } + 1
        assertEquals(expected.map { "s$it" }, r.order())
    }

    /**
     * TA1: a pick on a playing Wide session, started shuffled, so that its cut is pending when the arrangement lands:
     *   once with the cut not yet published (nothing may be published), once with the queue published before the landing
     *   (the arranged order is published).
     * TA2: picking Shuffle All while music plays arranges the new queue, and the screen never shows the new queue before
     *   the new song is cut in.
     * TA3: queue.Q10: dropped when a cut made after it was asked is pending; its own start's cut is not one.
     */
    @Test
    fun `the arrangement lands under the cut of its own start`() {
        for (publishedFirst in listOf(false, true)) {
            val beats = Beats(periods)
            val r = shell(beats) // a cut needs a song to leave
            r.playingSession()
            beats.hold()
            r.bridge.startQueuePlayback(listOf(0, 2, 3, 4, 1).map(::track), 0, shuffled = true)
            val read = beats.awaitRead()
            assertTrue("fixture: the start is a cut", r.coordinator.isImmediateCutPending)
            assertNull("fixture: the cut has published nothing", r.published())
            if (publishedFirst) r.bridge.publishQueueAfterReturn()
            beats.land(read)

            assertEquals(arranged, r.order())
            if (publishedFirst) {
                assertNotNull(r.published())
                assertEquals("s1", r.published()?.nextTrack?.displayName)
            } else {
                assertNull(r.published())
            }
        }
    }
}
