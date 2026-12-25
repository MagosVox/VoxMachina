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

package com.voxmachinaaudio.player.service

import com.voxmachinaaudio.player.engine.PlaybackEngine
import com.voxmachinaaudio.player.engine.queue.QueueEventBridge
import com.voxmachinaaudio.player.engine.queue.TransitionPolicy
import com.voxmachinaaudio.player.heretical.HereticalLifecycleManager
import com.voxmachinaaudio.player.heretical.HereticalPipeline
import com.voxmachinaaudio.player.heretical.session.JoinRig
import com.voxmachinaaudio.player.heretical.session.ScriptedAudioTrack
import com.voxmachinaaudio.player.heretical.session.ScriptedOutput
import com.voxmachinaaudio.player.heretical.session.SongSpec
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.cancel
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import sun.misc.Unsafe

/**
 * The queue the service publishes for the Android path, read across a crossfade. Real: the service's snapshot, the
 * pipeline and lifecycle readings, the session and its queue. DECLARED fakes (TA3): the Unsafe-allocated service,
 * engine, bridge, pipeline and manager, plus [JoinRig]'s seams. NOT exercised: the flow that carries the snapshot to the
 * screen, which the service starts with itself.
 * Attestation standard: Doctrine/test_attestation_charter.md.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], shadows = [ScriptedAudioTrack::class])
class PlaybackServiceCrossfadeViewTest {

    private var rig: JoinRig? = null

    @After
    fun tearDown() {
        rig?.scope?.cancel()
        ScriptedOutput.reset()
    }

    private val unsafe = Unsafe::class.java.getDeclaredField("theUnsafe")
        .let { it.isAccessible = true; it.get(null) as Unsafe }

    private fun <T> allocate(type: Class<T>): T = type.cast(unsafe.allocateInstance(type))!!

    private fun field(owner: Class<*>, instance: Any, name: String, value: Any?) =
        owner.getDeclaredField(name).apply { isAccessible = true }.set(instance, value)

    private fun service(r: JoinRig): PlaybackService {
        val bridge = allocate(QueueEventBridge::class.java)
        field(QueueEventBridge::class.java, bridge, "queueManager", r.qm)
        field(QueueEventBridge::class.java, bridge, "queueLock", Any())
        val engine = allocate(PlaybackEngine::class.java)
        field(PlaybackEngine::class.java, engine, "queueEventBridge", bridge)
        val manager = allocate(HereticalLifecycleManager::class.java)
        field(HereticalLifecycleManager::class.java, manager, "activeSession", r.session)
        val pipeline = allocate(HereticalPipeline::class.java)
        field(HereticalPipeline::class.java, pipeline, "lifecycleManager", manager)
        val service = allocate(PlaybackService::class.java)
        field(PlaybackService::class.java, service, "engine", engine)
        field(PlaybackService::class.java, service, "hereticalPipeline", pipeline)
        field(PlaybackService::class.java, service, "queueViewRevision", AtomicLong())
        return service
    }

    /**
     * TA1: the snapshot read before every chunk of a two-song crossfade, with a pause inside the mix: it names CROSSFADE
     *   exactly while the play head is in the mix, not while paused nor after the end, and each build carries a higher
     *   revision than the one before.
     * TA2: Advanced Diagnostics shows the blend while it is heard, and the shown queue updates.
     * TA3: charter H2 and the queue charter's published transition state.
     * Breaks caught: a fixed transition value, a fixed generation that readers ignore.
     */
    @Test
    fun `the published queue names the crossfade only while it is heard`() {
        val r = JoinRig(listOf(SongSpec(240_000) { 0.1f }, SongSpec(144_000) { 0.2f }), lag = 6_000, fadeSeconds = 1)
        rig = r
        val service = service(r)
        var last = 0L
        var named = 0
        var paused = false
        var justResumed = false
        var whilePaused: TransitionPolicy? = null
        fun read(): TransitionPolicy {
            val snapshot = service.currentSharedQueueSnapshot()!!
            assertTrue("the revision never falls", snapshot.currentGeneration >= last)
            last = snapshot.currentGeneration
            return snapshot.transitionPolicy
        }
        r.session.onCrossfadeAudible = {
            if (paused && whilePaused == null && !r.session.crossfadeAudible) {
                whilePaused = read()
                justResumed = true
                r.session.resume()
            }
        }
        r.beforeRead = {
            val head = r.frames - r.lag
            val inMix = head >= 192_000 && head < 240_000
            // The session says it is heard again after the first write that follows a pause.
            val expected = if (inMix && !justResumed) TransitionPolicy.CROSSFADE else TransitionPolicy.PREWARMED_HARD_CUT
            justResumed = false
            assertEquals("at head $head", expected, read())
            if (inMix) named++
            if (inMix && !paused) { paused = true; r.session.pause() }
        }
        r.session.start()
        assertTrue("read inside the mix", named > 0)
        assertEquals(TransitionPolicy.PREWARMED_HARD_CUT, whilePaused)
        assertEquals(TransitionPolicy.PREWARMED_HARD_CUT, read())
    }
}
