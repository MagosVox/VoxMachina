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

import com.voxmachinaaudio.player.audio.assay.BeatGrid
import com.voxmachinaaudio.player.audio.assay.TempoGrid
import com.voxmachinaaudio.player.common.FidelityPolicy
import com.voxmachinaaudio.player.engine.session.PacedStreamingSession
import com.voxmachinaaudio.player.engine.session.PassageBeats
import com.voxmachinaaudio.player.engine.session.StreamingSession
import com.voxmachinaaudio.player.engine.session.beatsOf
import com.voxmachinaaudio.player.engine.session.fillUnstubbedSeams
import com.voxmachinaaudio.player.engine.workflow.OneFilePlaybackRequest
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.CopyOnWriteArrayList

/**
 * The bridge's one read of the two tracks' beats. RIG: the allocated bridge shell of the publish tests with a real
 * queue and a counting resolver. The read is driven directly: a config that could use it needs a native output, which
 * the JVM has none of.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class QueueEventBridgeTempoBeatsTest {

    private val job = Job()
    private val asked = CopyOnWriteArrayList<Long>()

    private fun set(target: Any, clazz: Class<*>, name: String, value: Any?) {
        clazz.getDeclaredField(name).also { it.isAccessible = true }.set(target, value)
    }

    private fun track(id: Long, server: String? = null) = OneFilePlaybackRequest(
        id = id, uriString = "file:///$id.flac", displayName = "$id", durationMs = 100_000L, sourceServerId = server,
    )

    private fun grid(head: BeatGrid, tail: BeatGrid) = TempoGrid(head, tail, 0.0, 0.0, emptyList())

    private fun bridge(queue: QueueManager, grids: Map<Long, TempoGrid>, session: StreamingSession? = null): QueueEventBridge {
        val bridge = ModulatedBuilderHarness.wideShell()
        fillUnstubbedSeams(bridge, QueueEventBridge::class.java)
        val b = QueueEventBridge::class.java
        set(bridge, b, "getActiveSession", { session })
        set(bridge, b, "queueManager", queue)
        set(bridge, b, "queueLock", Any())
        set(bridge, b, "passagePublishLock", Any())
        set(bridge, b, "scope", CoroutineScope(Dispatchers.Unconfined + job))
        val resolve: suspend (Long) -> TempoGrid? = { asked += it; grids[it] }
        set(bridge, b, "resolveTempoGridLive", resolve)
        return bridge
    }

    /** One call of the bridge's read, then waits for whatever it launched. */
    private fun QueueEventBridge.beats(): PassageBeats? {
        val read = QueueEventBridge::class.java.getDeclaredMethod("passageBeats").apply { isAccessible = true }
        val now = read.invoke(this) as PassageBeats?
        runBlocking { withTimeout(4_000) { job.children.toList().forEach { it.join() } } }
        return now
    }

    /**
     * TA1: a two-track queue read three times; asserts each row is asked for once and the beats are the outgoing
     *   track's tail and the next one's head; then the queue advances and the new pair is read.
     * TA2: the library is read once per transition, not on every republish.
     * TA3: local contract: one fetch per (outgoing, next) pair.
     */
    @Test
    fun `each pair is fetched once and carries the outgoing tail and the next head`() {
        val queue = QueueManager(listOf(track(1L), track(2L), track(3L)))
        val grids = mapOf(
            1L to grid(BeatGrid(0.9, 0.1), BeatGrid(0.5, 0.125)),
            2L to grid(BeatGrid(0.52, 0.25), BeatGrid(0.6, 0.0)),
            3L to grid(BeatGrid(0.62, 0.5), BeatGrid.NONE),
        )
        val bridge = bridge(queue, grids)
        bridge.beats()
        assertEquals(beatsOf(0.5, 0.125, 0.52, 0.25), bridge.beats())
        bridge.beats()
        assertEquals(listOf(1L, 2L), asked.toList())
        queue.advance()
        bridge.beats()
        assertEquals(beatsOf(0.6, 0.0, 0.62, 0.5), bridge.beats())
        assertEquals(listOf(1L, 2L, 2L, 3L), asked.toList())
    }

    /**
     * TA1: a pair whose next row is missing at the fetch and written afterwards; then pairs with a server track and
     *   with no next track.
     * TA2: a row that turns up late leaves that one transition unmatched; streamed tracks are never looked up.
     * TA3: local contract: a pair is not read again, and only library songs have rows.
     */
    @Test
    fun `a late row is not read again and only library pairs are read`() {
        val grids = HashMap<Long, TempoGrid>()
        grids[1L] = grid(BeatGrid.NONE, BeatGrid(0.5, 0.125))
        val bridge = bridge(QueueManager(listOf(track(1L), track(2L))), grids)
        bridge.beats()
        grids[2L] = grid(BeatGrid(0.5, 0.25), BeatGrid.NONE)
        assertNull(bridge.beats())
        assertEquals(listOf(1L, 2L), asked.toList())

        asked.clear()
        assertNull(bridge(QueueManager(listOf(track(1L), track(2L, server = "s"))), grids).beats())
        assertNull(bridge(QueueManager(listOf(track(1L))), grids).beats())
        assertEquals(emptyList<Long>(), asked.toList())
    }

    /**
     * TA1: a session of each non-Wide classification, a two-track queue and a counting resolver, publishing the config.
     * TA2: outside Wide nothing about beats is looked up.
     * TA3: local contract: off Wide the resolver is never called.
     */
    @Test
    fun `off Wide a publish never calls the resolver`() {
        for (policy in listOf(FidelityPolicy.SOURCE_MATCHING, FidelityPolicy.BIT_PERFECT, null)) {
            val unsafe = sun.misc.Unsafe::class.java.getDeclaredField("theUnsafe")
                .let { it.isAccessible = true; it.get(null) as sun.misc.Unsafe }
            val session = unsafe.allocateInstance(PacedStreamingSession::class.java) as PacedStreamingSession
            session.policyClassifiedUnder = policy
            val bridge = bridge(QueueManager(listOf(track(1L), track(2L))), emptyMap(), session)
            bridge.publishPassageConfig("boundary")
            runBlocking { withTimeout(4_000) { job.children.toList().forEach { it.join() } } }
            assertEquals("$policy", emptyList<Long>(), asked.toList())
        }
    }
}
