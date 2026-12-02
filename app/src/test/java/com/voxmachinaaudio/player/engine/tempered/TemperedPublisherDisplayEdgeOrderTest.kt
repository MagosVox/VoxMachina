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

package com.voxmachinaaudio.player.engine.tempered

import com.voxmachinaaudio.player.common.FidelityPolicy
import com.voxmachinaaudio.player.data.loudness.IdentityReason
import com.voxmachinaaudio.player.data.loudness.TemperedResolution
import com.voxmachinaaudio.player.data.loudness.TemperedTier
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * TA statement (JVM unit tier, real threads, no Android): the P2-4 cure. [TemperedPublisher.display]'s compare, write and
 * `onDisplayedActiveChanged` delivery are one critical section, so under concurrent writers (`onBoundaryReached` from the
 * bridge coroutine, `atReset` and `coldStart` from the pacing and build threads) the delivered edges strictly alternate
 * true/false and the last edge equals whether the final `displayed` is Tempered. Proves the edge ORDER equals the write
 * order; it does not prove which write wins (that is scheduling). Threads start on a [CyclicBarrier] and join, with no
 * sleeps; bounded to a few hundred iterations per thread.
 */
class TemperedPublisherDisplayEdgeOrderTest {

    private val tempered = TemperedResolution.Tempered(
        liftDb = 3.2, shelfGain = 0.45, boundLinear = 1.1, headroomLinear = 0.9, netLevelDb = -0.6,
        reachesTarget = true, tiers = setOf(TemperedTier.LIFT, TemperedTier.SYNTHESIS, TemperedTier.SHAPING),
    )
    private val identity = TemperedResolution.Identity(IdentityReason.SLIDER_AT_ZERO)

    /**
     * TA1: 4 boundary writers alternate Tempered/Identity 300 times each while one thread hammers `atReset` and `coldStart(0)`
     *   (both publish identity here: no held row); the recorded edges alternate strictly and end at `displayed is Tempered`.
     * TA2: the live fidelity readout can never be left showing the opposite of what the listener hears.
     * TA3: the `displayLock` critical section; edges delivered in write order.
     */
    @Test(timeout = 20_000)
    fun `concurrent display writers deliver strictly alternating edges ending at the final state`() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val p = TemperedPublisher(scope, { null }, { 0 }, { FidelityPolicy.SOURCE_MATCHING })
        val edges = ConcurrentLinkedQueue<Boolean>()
        p.onDisplayedActiveChanged = { edges.add(it) }

        val writers = 4
        val iterations = 300
        val barrier = CyclicBarrier(writers + 1)
        val failures = ConcurrentLinkedQueue<Throwable>()
        val threads = (0 until writers).map { w ->
            thread {
                try {
                    barrier.await(10, TimeUnit.SECONDS)
                    repeat(iterations) { i ->
                        p.onBoundaryReached(if ((i + w) % 2 == 0) tempered else identity)
                    }
                } catch (t: Throwable) { failures.add(t) }
            }
        } + thread {
            try {
                barrier.await(10, TimeUnit.SECONDS)
                repeat(iterations) { i -> if (i % 2 == 0) p.atReset() else p.coldStart(0L) }
            } catch (t: Throwable) { failures.add(t) }
        }
        threads.forEach { it.join(15_000) }
        assertTrue("writers failed: $failures", failures.isEmpty())

        val seq = edges.toList()
        assertTrue("some edges were delivered", seq.isNotEmpty())
        assertEquals("the first edge turns the stage on", true, seq.first())
        seq.zipWithNext().forEachIndexed { i, (a, b) ->
            assertTrue("edges $i,${i + 1} repeat $a", a != b)
        }
        assertEquals("the last edge equals the final display", p.displayed is TemperedResolution.Tempered, seq.last())

        // The last write to complete is the one shown: a final single-threaded write after the joins.
        p.onBoundaryReached(tempered)
        assertEquals(tempered, p.displayed)
        assertEquals(true, edges.last())
        p.onBoundaryReached(identity)
        assertEquals(identity, p.displayed)
        assertEquals(false, edges.last())
        assertEquals(identity, p.atReset()) // the resolve-and-show path: what it returns is what is displayed
        assertEquals(p.atReset(), p.displayed)
    }
}
