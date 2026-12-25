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

import com.voxmachinaaudio.player.common.FidelityPolicy
import com.voxmachinaaudio.player.data.loudness.HereticalGainResolver
import com.voxmachinaaudio.player.engine.gain.NormalizationSource
import com.voxmachinaaudio.player.audio.ReplayGainMode
import com.voxmachinaaudio.player.heretical.HereticalQueueSource
import com.voxmachinaaudio.player.heretical.session.HereticalMeasuredLoudness
import com.voxmachinaaudio.player.heretical.session.ManagedQueue
import com.voxmachinaaudio.player.heretical.session.RgComputed
import java.util.concurrent.atomic.AtomicBoolean
import com.voxmachinaaudio.player.common.PlaybackController
import com.voxmachinaaudio.player.engine.PlaybackEngine
import com.voxmachinaaudio.player.engine.queue.QueueEventBridge
import com.voxmachinaaudio.player.heretical.HereticalLifecycleManager
import com.voxmachinaaudio.player.heretical.HereticalPipeline
import com.voxmachinaaudio.player.heretical.session.HereticalStreamingSession
import com.voxmachinaaudio.player.heretical.session.JoinRig
import com.voxmachinaaudio.player.heretical.session.ScriptedAudioTrack
import com.voxmachinaaudio.player.heretical.session.ScriptedOutput
import com.voxmachinaaudio.player.heretical.session.SongSpec
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import sun.misc.Unsafe
import java.lang.reflect.Proxy

/**
 * The service's removals while one song is still heard and the next is already handed to the output. The service, the
 * pipeline and the engine are allocated without their constructors and given only what these acts read: a real queue, a
 * real lifecycle manager holding a real running session, and a transport that records what it was told.
 * Attestation standard: Doctrine/test_attestation_charter.md.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], shadows = [ScriptedAudioTrack::class])
class PlaybackServiceJoinWindowTest {

    private val scope = CoroutineScope(Dispatchers.Unconfined)
    private var rig: JoinRig? = null

    @After
    fun tearDown() {
        rig?.scope?.cancel()
        scope.cancel()
        ScriptedOutput.reset()
    }

    private val unsafe = Unsafe::class.java.getDeclaredField("theUnsafe")
        .let { it.isAccessible = true; it.get(null) as Unsafe }

    private fun <T> allocate(type: Class<T>): T = type.cast(unsafe.allocateInstance(type))!!

    private fun field(owner: Class<*>, instance: Any, name: String, value: Any?) =
        owner.getDeclaredField(name).apply { isAccessible = true }.set(instance, value)

    /** Every transport call the service made, in order. */
    private val calls = ArrayList<String>()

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

        val transport = Proxy.newProxyInstance(
            PlaybackController::class.java.classLoader, arrayOf(PlaybackController::class.java),
        ) { _, method, _ ->
            calls += method.name
            Unit
        } as PlaybackController

        val service = allocate(PlaybackService::class.java)
        field(PlaybackService::class.java, service, "engine", engine)
        field(PlaybackService::class.java, service, "hereticalPipeline", pipeline)
        field(PlaybackService::class.java, service, "_activePipeline", MutableStateFlow(transport))
        field(PlaybackService::class.java, service, "serviceScope", scope)
        // An edit signals the published queue view; nothing collects it here.
        field(PlaybackService::class.java, service, "queueViewSignals", MutableSharedFlow<Unit>(extraBufferCapacity = 16))
        val heretical = Class.forName("com.voxmachinaaudio.player.service.PlaybackService\$OutputOwner\$Heretical")
            .getDeclaredField("INSTANCE").apply { isAccessible = true }.get(null)
        field(PlaybackService::class.java, service, "outputOwner", heretical)
        return service
    }

    /** Run three songs and call [act] once, when the second is handed over and the first is still heard. */
    private fun inTheWindow(act: (JoinRig, PlaybackService) -> Unit): JoinRig {
        val r = JoinRig(listOf(SongSpec(10_000) { 0.1f }, SongSpec(30_000) { 0.2f }, SongSpec(10_000) { 0.3f }), lag = 12_000)
        rig = r
        r.headKeepsMoving = true
        val service = service(r)
        var done = false
        r.beforeRead = { if (!done && r.inUnheardWindow) { done = true; act(r, service) } }
        r.session.start()
        assertTrue("the window was reached", done)
        return r
    }

    /**
     * TA1: the listener removes the second song in the window: an ordinary removal. The queue stays on the first, the service
     *   does not stop the transport, and the session asks for the first song's restart with the third as next.
     * TA2: removing the next song at the last moment keeps the current song and plays the one after it.
     * TA3: local contract: the queue names the song that is heard.
     */
    @Test
    fun `removing the handed-over song keeps the heard one and takes the next`() {
        val r = inTheWindow { _, service -> service.requestRemoveFromQueue(1) }
        assertEquals(0L, r.qm.currentEntryId())
        assertEquals(2L, r.qm.trueNextEntryId())
        assertEquals(emptyList<String>(), calls)
        assertTrue("a restart is asked", r.session.restartAtFrames != null)
        assertEquals(0, r.heardChanges.size)
    }


    /**
     * TA1: the listener removes the first song, still heard, by row and by entry id: an ordinary removal of the current song.
     *   The transport is stopped and played once, with the queue on the second.
     * TA2: removing the song that is sounding goes to the next one.
     * TA3: as above.
     */
    @Test
    fun `removing the heard song in the window lands on the next`() {
        for (byId in listOf(false, true)) {
            calls.clear()
            var uri: String? = null
            inTheWindow { r, service ->
                if (byId) service.requestRemoveFromQueueByEntryId(0L) else service.requestRemoveFromQueue(0)
                uri = r.qm.currentTrack()?.uriString
                r.session.stop()
            }
            assertEquals("byId=$byId", listOf("stop", "play"), calls.toList())
            assertEquals("content://song/1", uri)
        }
    }

    /**
     * TA1: the service's own level function under loudness normalisation, with the queue on a song measured at -30 LUFS and
     *   cached: a stamp that names no library song, or an unmeasured one, is levelled as unmeasured; a stamp that names a measured
     *   song at -12 LUFS is levelled by that. Only without a stamp is the cached song's level used.
     * TA2: a song is never played at the level of another song's measurement.
     * TA3: local contract: a stamp that names a song keys the loudness by that song, never by the queue's current one.
     */
    @Test
    fun `a stamped song is never levelled by the current song's measurement`() {
        val queue = object : HereticalQueueSource by ManagedQueue(JoinRig(listOf(SongSpec(10) { 0f })).qm) {
            override val currentTrackSongId: Long? get() = 100L
        }
        val service = allocate(PlaybackService::class.java)
        field(PlaybackService::class.java, service, "selectedPolicy", MutableStateFlow(FidelityPolicy.SOURCE_MATCHING))
        field(PlaybackService::class.java, service, "cachedNormalizationSource", NormalizationSource.LOUDNESS)
        field(PlaybackService::class.java, service, "cachedRgMode", ReplayGainMode.TRACK)
        field(PlaybackService::class.java, service, "hereticalQueueSourceRef", queue)
        field(PlaybackService::class.java, service, "cachedHereticalLoudnessSongId", 100L)
        field(PlaybackService::class.java, service, "cachedHereticalMeasuredLufs", -30.0)
        field(PlaybackService::class.java, service, "cachedHereticalMeasuredTruePeakDbtp", -20.0)
        // Holds the background re-read off: there is no database behind this service.
        field(PlaybackService::class.java, service, "hereticalLoudnessRefreshInFlight", AtomicBoolean(true))
        val compute = PlaybackService::class.java.declaredMethods.first { it.name == "computeHereticalGain" }
            .apply { isAccessible = true }

        fun level(stamp: HereticalMeasuredLoudness?) =
            (compute.invoke(service, Float.NaN, 0f, Float.NaN, 0f, false, 0f, stamp) as RgComputed).linear
        fun of(lufs: Double?, peak: Double?) = HereticalGainResolver.resolve(
            NormalizationSource.LOUDNESS, Float.NaN, 0f, Float.NaN, 0f, false, false, ReplayGainMode.TRACK, lufs, peak,
        ).linear

        assertTrue("the two levels can be told apart", of(-30.0, -20.0) != of(null, null))
        assertEquals("no library song", of(null, null), level(HereticalMeasuredLoudness(null, null, null)), 0f)
        assertEquals("unmeasured song", of(null, null), level(HereticalMeasuredLoudness(null, null, 101L)), 0f)
        assertEquals("measured song", of(-12.0, -1.0), level(HereticalMeasuredLoudness(-12.0, -1.0, 101L)), 0f)
        assertEquals("no stamp", of(-30.0, -20.0), level(null), 0f)
    }
}
