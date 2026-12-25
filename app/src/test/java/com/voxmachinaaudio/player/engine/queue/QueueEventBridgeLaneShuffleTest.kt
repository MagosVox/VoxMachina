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

import com.voxmachinaaudio.player.engine.workflow.OneFilePlaybackRequest
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * The tempo arrangement of a shuffle while the Android path owns the output. Real: the bridge's ask and landing, the
 * queue, the arrangement. DECLARED fakes (TA3): [QueueShell]'s seams, the beat read and the lane's two readings.
 * Attestation standard: Doctrine/test_attestation_charter.md.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class QueueEventBridgeLaneShuffleTest {

    /** Every draw takes the first place: the plain shuffle of s0..s4 from s0 is s0, s2, s3, s4, s1. */
    private class FirstPlace : kotlin.random.Random() {
        override fun nextBits(bitCount: Int): Int = 0
    }

    private class Lane : LaneShuffle {
        @Volatile override var isLive = true
        @Volatile override var isHandOverOpen = false
        val arranged = AtomicInteger()
        override fun onArranged() { arranged.incrementAndGet() }
    }

    private val reads = CopyOnWriteArrayList<List<Long>>()
    @Volatile private var gate: CompletableDeferred<Unit>? = null

    private fun ends(head: Double, tail: Double) = BeatOrder.Ends(headPeriodSec = head, tailPeriodSec = tail)

    // s1's opening matches the endings of s0 and of s2; nothing else matches either.
    private val periods = mapOf(1L to ends(0.9, 0.5), 2L to ends(0.5, 0.9), 3L to ends(0.7, 0.5))

    private val plain = listOf("s0", "s2", "s3", "s4", "s1")

    private fun shell(lane: Lane?): QueueShell {
        val tracks = (0..4).map { OneFilePlaybackRequest(id = it + 1L, uriString = "content://t/s$it", displayName = "s$it", durationMs = 10_000L) }
        return QueueShell(QueueManager(tracks, random = FirstPlace()), ends = { ids ->
            reads.add(ids)
            gate?.await()
            periods.filterKeys { it in ids }
        }).also {
            it.usbOwns = false
            it.policy = com.voxmachinaaudio.player.common.FidelityPolicy.HERETICAL
            it.lane = lane
            it.manager.setShuffleMode(ShuffleMode.ON)
        }
    }

    private fun QueueShell.order() = manager.displayOrderSnapshot().first.map { it.request.displayName }

    private fun until(what: String, condition: () -> Boolean) {
        val deadline = System.nanoTime() + 5_000_000_000L
        while (!condition() && System.nanoTime() < deadline) Thread.sleep(5)
        assertTrue(what, condition())
    }

    /**
     * TA1: the Android path asks after turning shuffle on: the upcoming songs are arranged by tempo, the path is told
     *   once, and nothing is restarted, published or prepared by the other path. With a song written ahead of the heard
     *   one, the next song keeps its place and the order is arranged after it.
     * TA2: Shuffle on Heretical lines up matching songs, and never pulls away the one already being faded in.
     * TA3: queue.Q10.
     * Breaks caught: the lane not admitted, its landing sent down the other path, the unheard song moved.
     */
    @Test
    fun `the lane's shuffle is arranged and an unheard song keeps its place`() {
        for (unheard in listOf(false, true)) {
            val lane = Lane().apply { isHandOverOpen = unheard }
            val r = shell(lane)
            assertEquals(plain, r.order())
            val published = r.publisher.diagnostics.value.queue
            r.bridge.askBeatOrderForLane()
            until("unheard=$unheard: arranged") { lane.arranged.get() == 1 }
            val expected = if (unheard) listOf("s0", "s2", "s1") else listOf("s0", "s1")
            assertEquals("unheard=$unheard: ${r.order()}", expected, r.order().take(expected.size))
            assertEquals(plain.toSet(), r.order().toSet())
            assertEquals(published, r.publisher.diagnostics.value.queue)
            assertEquals(emptyList<String>(), r.restarts)
        }
    }

    /**
     * TA1: with the path not live, or both lengths at 0, nothing is read and the plain shuffle stands; a path that stops
     *   being live while the beats are read lands nothing.
     * TA2: without a crossfade, or once another output has taken over, Shuffle is left as it was.
     * TA3: queue.Q10, the condition.
     * Breaks caught: the condition dropped at the ask or at the landing.
     */
    @Test
    fun `without a live lane or a length nothing is arranged`() {
        val dead = shell(Lane().apply { isLive = false })
        dead.bridge.askBeatOrderForLane()
        val bare = shell(Lane()).also { it.transitionSeconds = 0; it.skipSeconds = 0 }
        bare.bridge.askBeatOrderForLane()
        Thread.sleep(200)
        assertTrue(reads.isEmpty())
        assertEquals(listOf(plain, plain), listOf(dead.order(), bare.order()))

        val lane = Lane()
        val leaving = shell(lane)
        gate = CompletableDeferred()
        leaving.bridge.askBeatOrderForLane()
        until("the beats are being read") { reads.isNotEmpty() }
        lane.isLive = false
        gate!!.complete(Unit)
        Thread.sleep(300)
        assertEquals(plain, leaving.order())
        assertEquals(0, lane.arranged.get())
    }
}
