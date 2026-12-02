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

import com.voxmachinaaudio.player.audio.PayloadFormat
import com.voxmachinaaudio.player.audio.PcmFloatSource
import com.voxmachinaaudio.player.audio.source.BufferedSourcePipeline

import com.voxmachinaaudio.player.audio.source.SourceFormat
import com.voxmachinaaudio.player.engine.regime.AdmissionCase
import com.voxmachinaaudio.player.engine.regime.TransportRegime
import com.voxmachinaaudio.player.engine.session.SessionPayload
import com.voxmachinaaudio.player.engine.workflow.OneFilePlaybackRequest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicBoolean

class TrackQueueTest {

    private fun request(name: String) = OneFilePlaybackRequest(
        uriString = "content://test/$name",
        displayName = name,
    )

    // ---- TrackQueue construction ----

    @Test
    fun `empty queue -- currentIndex is -1`() {
        val queue = TrackQueue(
            tracks = emptyList(),
            currentIndex = -1,
            repeatMode = RepeatMode.OFF,
            shuffleMode = ShuffleMode.OFF,
            shuffleOrder = null,
        )
        assertEquals(-1, queue.currentIndex)
        assertTrue(queue.tracks.isEmpty())
    }

    @Test
    fun `single track -- currentIndex is 0`() {
        val queue = TrackQueue(
            tracks = listOf(request("track1")),
            currentIndex = 0,
            repeatMode = RepeatMode.OFF,
            shuffleMode = ShuffleMode.OFF,
            shuffleOrder = null,
        )
        assertEquals(0, queue.currentIndex)
        assertEquals(1, queue.tracks.size)
    }

    @Test
    fun `multiple tracks -- valid index range`() {
        val tracks = listOf(request("a"), request("b"), request("c"))
        val queue = TrackQueue(
            tracks = tracks,
            currentIndex = 1,
            repeatMode = RepeatMode.OFF,
            shuffleMode = ShuffleMode.OFF,
            shuffleOrder = null,
        )
        assertEquals(3, queue.tracks.size)
        assertTrue(queue.currentIndex in queue.tracks.indices)
    }

    // ---- RepeatMode values ----

    @Test
    fun `RepeatMode -- OFF, ONE, ALL all present`() {
        val values = RepeatMode.entries
        assertEquals(3, values.size)
        assertTrue(values.contains(RepeatMode.OFF))
        assertTrue(values.contains(RepeatMode.ONE))
        assertTrue(values.contains(RepeatMode.ALL))
    }

    // ---- ShuffleMode values ----

    @Test
    fun `ShuffleMode -- OFF, ON both present`() {
        val values = ShuffleMode.entries
        assertEquals(2, values.size)
        assertTrue(values.contains(ShuffleMode.OFF))
        assertTrue(values.contains(ShuffleMode.ON))
    }

    // ---- TransitionPolicy entries ----

    /**
     * TA1 (what tested): Reads TransitionPolicy.entries; asserts it contains PREWARMED_HARD_CUT and
     *   CROSSFADE and has exactly two values (modified by the Woven Passage G1a: the enum widened from
     *   one value to two, by design).
     *
     * TA2 (user-observable): The set of transitions the engine can name is exactly today's gapless cut
     *   plus the Wide crossfade; a listener never meets a transition kind this campaign did not declare.
     *   (That CROSSFADE is never reported while none sounds is pinned by the coordinator test.)
     *
     * TA3 (semantics): Preserves the lock's "Close loop, open G1a" delegation: CROSSFADE is added and
     *   swept at G1a; _transitionPolicy stays PREWARMED_HARD_CUT until G1b-i.
     */
    @Test
    fun `TransitionPolicy -- PREWARMED_HARD_CUT and CROSSFADE are the two policies`() {
        val values = TransitionPolicy.entries
        assertTrue(values.contains(TransitionPolicy.PREWARMED_HARD_CUT))
        assertTrue(values.contains(TransitionPolicy.CROSSFADE))
        assertEquals(2, values.size)
    }

    // ---- TransitionFeasibility values ----

    @Test
    fun `TransitionFeasibility -- all three values present`() {
        val values = TransitionFeasibility.entries
        assertEquals(3, values.size)
        assertTrue(values.contains(TransitionFeasibility.SAME_RENDER_REGIME))
        assertTrue(values.contains(TransitionFeasibility.REGIME_BREAK))
        assertTrue(values.contains(TransitionFeasibility.UNKNOWN))
    }

    // ---- TransitionCommitPath values ----

    @Test
    fun `TransitionCommitPath -- all three values present`() {
        val values = TransitionCommitPath.entries
        assertEquals(3, values.size)
        assertTrue(values.contains(TransitionCommitPath.SOURCE_SWAP))
        assertTrue(values.contains(TransitionCommitPath.TRANSPORT_CYCLE))
        assertTrue(values.contains(TransitionCommitPath.COLD_START))
    }

    // ---- PrewarmContext states ----

    @Test
    fun `PrewarmContext -- Idle constructable`() {
        val ctx: PrewarmContext = PrewarmContext.Idle
        assertTrue(ctx is PrewarmContext.Idle)
    }

    @Test
    fun `PrewarmContext -- Building constructable with generation`() {
        val ctx = PrewarmContext.Building(
            request = request("next"),
            generation = 42L,
        )
        assertEquals(42L, ctx.generation)
        assertEquals("next", ctx.request.displayName)
    }

    @Test
    fun `PrewarmContext -- Ready carries generation, regime, and feasibility`() {
        val fakePipeline = createFakePipeline()
        val regime = TransportRegime(
            alternateSetting = 2, sampleRateHz = 48000, channelCount = 2,
            bitResolution = 24, subslotSize = 3, payloadFormat = PayloadFormat.S24_3LE,
            descriptorBitDepth = 24, realizedCase = AdmissionCase.NATIVE,
        )
        val ctx = PrewarmContext.Ready(
            request = request("next"),
            payload = SessionPayload.FloatPayload(fakePipeline),
            regime = regime,
            feasibility = TransitionFeasibility.SAME_RENDER_REGIME,
            generation = 7L,
        )
        assertEquals(7L, ctx.generation)
        assertEquals(regime, ctx.regime)
        assertEquals(TransitionFeasibility.SAME_RENDER_REGIME, ctx.feasibility)
        assertNotNull(ctx.payload)
    }

    @Test
    fun `PrewarmContext -- Failed does not imply transition`() {
        val ctx = PrewarmContext.Failed(
            request = request("failed"),
            reason = "test failure",
            generation = 99L,
        )
        assertEquals(99L, ctx.generation)
        assertEquals("test failure", ctx.reason)
        // Failed state exists — coordinator must check conditions before transitioning
    }

    // ---- QueueManager snapshot ----

    @Test
    fun `QueueManager -- snapshot returns correct initial state`() {
        val tracks = listOf(request("a"), request("b"))
        val mgr = QueueManager(tracks, RepeatMode.ALL, ShuffleMode.OFF)
        val snap = mgr.snapshot()
        assertEquals(2, snap.tracks.size)
        assertEquals(0, snap.currentIndex)
        assertEquals(RepeatMode.ALL, snap.repeatMode)
        assertEquals(ShuffleMode.OFF, snap.shuffleMode)
        assertNull(snap.shuffleOrder)
    }

    @Test
    fun `QueueManager -- empty queue snapshot`() {
        val mgr = QueueManager(emptyList())
        val snap = mgr.snapshot()
        assertEquals(-1, snap.currentIndex)
        assertTrue(snap.tracks.isEmpty())
        assertNull(mgr.currentTrack())
    }

    // ---- Helper ----

    private fun createFakePipeline(): BufferedSourcePipeline.Pipeline {
        val fakeSource = object : PcmFloatSource {
            override val sampleRateHz = 48000
            override val channelCount = 2
            override val sourceBitDepth = 24
            override val isExhausted = false
            override fun readInterleaved(target: FloatArray, requestedFrames: Int) = 0
            override fun close() {}
        }
        return BufferedSourcePipeline.Pipeline(
            source = fakeSource,
            producerThread = Thread {},
            format = SourceFormat(48000, 2, 24),
            readyLatch = CountDownLatch(0),
            stopFlag = AtomicBoolean(false),
            upstream = fakeSource,
            buffer = com.voxmachinaaudio.player.audio.source.PcmFloatBuffer(channelCount = 2, capacityFrames = 480),
        )
    }
}
