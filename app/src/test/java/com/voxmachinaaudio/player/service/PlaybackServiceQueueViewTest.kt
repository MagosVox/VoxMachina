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

import com.voxmachinaaudio.player.audio.diagnostics.PlaybackDiagnostics
import com.voxmachinaaudio.player.data.loudness.scan.QueueOrderPublisher
import com.voxmachinaaudio.player.engine.PlaybackEngine
import com.voxmachinaaudio.player.engine.queue.LaneShuffle
import com.voxmachinaaudio.player.engine.queue.QueueEventBridge
import com.voxmachinaaudio.player.engine.queue.QueueManager
import com.voxmachinaaudio.player.engine.queue.RepeatMode
import com.voxmachinaaudio.player.engine.queue.ShuffleMode
import com.voxmachinaaudio.player.engine.workflow.OneFilePlaybackRequest
import com.voxmachinaaudio.player.heretical.HereticalLifecycleManager
import com.voxmachinaaudio.player.heretical.HereticalPipeline
import com.voxmachinaaudio.player.heretical.HereticalQueueSource
import java.util.concurrent.atomic.AtomicLong
import kotlin.random.Random
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import sun.misc.Unsafe

/**
 * The queue a screen and the background scan read while the Android path owns the output, with nothing playing to move
 * it. Real: the service's edit requests, its snapshot, [publishQueueView], [diagnosticsWithLaneQueue] and
 * [QueueOrderPublisher]. DECLARED fakes (TA3): the Unsafe-allocated service, engine, bridge and pipeline, the lane's
 * shuffle reading, and the engine's diagnostics. NOT exercised: the two lines that start these in the service and the
 * view model.
 * Attestation standard: Doctrine/test_attestation_charter.md.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class PlaybackServiceQueueViewTest {

    private val scope = CoroutineScope(Dispatchers.Unconfined)

    @After
    fun tearDown() { scope.cancel() }

    private val unsafe = Unsafe::class.java.getDeclaredField("theUnsafe")
        .let { it.isAccessible = true; it.get(null) as Unsafe }

    private fun <T> allocate(type: Class<T>): T = type.cast(unsafe.allocateInstance(type))!!

    private fun field(owner: Class<*>, instance: Any, name: String, value: Any?) =
        owner.getDeclaredField(name).apply { isAccessible = true }.set(instance, value)

    /** Every draw takes the first place, so a shuffle is a known reorder. */
    private class FirstPlace : Random() {
        override fun nextBits(bitCount: Int): Int = 0
    }

    private val queue = QueueManager(
        (1..5).map { OneFilePlaybackRequest(id = it.toLong(), uriString = "content://t/$it", displayName = "s$it") },
        RepeatMode.OFF, ShuffleMode.OFF, FirstPlace(),
    )

    private fun service(): PlaybackService {
        val bridge = allocate(QueueEventBridge::class.java)
        field(QueueEventBridge::class.java, bridge, "queueManager", queue)
        field(QueueEventBridge::class.java, bridge, "queueLock", Any())
        val noLane: () -> LaneShuffle? = { null }
        field(QueueEventBridge::class.java, bridge, "getLaneShuffle", noLane)
        val engine = allocate(PlaybackEngine::class.java)
        field(PlaybackEngine::class.java, engine, "queueEventBridge", bridge)
        val pipeline = allocate(HereticalPipeline::class.java)
        field(HereticalPipeline::class.java, pipeline, "lifecycleManager", allocate(HereticalLifecycleManager::class.java))
        val service = allocate(PlaybackService::class.java)
        field(PlaybackService::class.java, service, "engine", engine)
        field(PlaybackService::class.java, service, "hereticalPipeline", pipeline)
        field(PlaybackService::class.java, service, "queueViewRevision", AtomicLong(1L shl 32))
        field(PlaybackService::class.java, service, "queueViewSignals", MutableSharedFlow<Unit>(replay = 1, extraBufferCapacity = 8))
        val heretical = Class.forName("com.voxmachinaaudio.player.service.PlaybackService\$OutputOwner\$Heretical")
            .getDeclaredField("INSTANCE").apply { isAccessible = true }.get(null)
        field(PlaybackService::class.java, service, "outputOwner", heretical)
        return service
    }

    @Suppress("UNCHECKED_CAST")
    private fun signalsOf(service: PlaybackService) =
        PlaybackService::class.java.getDeclaredField("queueViewSignals").apply { isAccessible = true }
            .get(service) as MutableSharedFlow<Unit>

    /**
     * TA1: the published queue built twice with nothing changed carries one revision; after the current entry or the
     *   order of the entries changes it carries a higher one, which then stands again.
     * TA2: a swipe on the cover is not snapped back by a renewal of the same queue.
     * TA3: local contract: the revision moves with the display entry ids and the current index alone.
     * Breaks caught: a revision raised at every build; one that stays when the order or the index moves.
     */
    @Test
    fun `the revision rises only when the entries or the current index change`() {
        val service = service()
        fun revision() = service.currentSharedQueueSnapshot()!!.currentGeneration
        val first = revision()
        assertEquals("nothing changed", first, revision())
        queue.advance()
        val advanced = revision()
        assertEquals("the index moved", true, advanced > first)
        assertEquals(advanced, revision())
        queue.moveDisplayEntry(3, 4)
        val moved = revision()
        assertEquals("the order changed", true, moved > advanced)
        assertEquals(moved, revision())
    }

    /**
     * TA1: the queue adapter the service hands the Android path, over a queue holding one song twice in a row: its
     *   advanceIfNext, previous and advance each move the published view's current index, with a higher revision.
     * TA2: the shown queue moves to the second copy of a song queued twice in a row.
     * TA3: local contract: every pointer move of the adapter signals the view. DECLARED FAKE: the adapter is allocated
     *   by its class name and handed the allocated service, its one capture.
     * Breaks caught: a pointer move the view never hears of.
     */
    @Test
    fun `every pointer move of the Android path's queue adapter moves the published view`() {
        val service = service()
        val type = Class.forName("com.voxmachinaaudio.player.service.PlaybackService\$onCreate\$queueManagerAdapter\$1")
        val adapter = allocate(type) as HereticalQueueSource
        type.declaredFields.single { it.type == PlaybackService::class.java }.apply { isAccessible = true }.set(adapter, service)
        val twice = OneFilePlaybackRequest(id = 1L, uriString = "content://t/1", displayName = "s1")
        queue.loadTracks(listOf(twice, twice, twice.copy(id = 2L, uriString = "content://t/2")), startIndex = 0)
        val view = publishQueueView(signalsOf(service), scope) { service.currentSharedQueueSnapshot() }
        var last = 0L
        fun assertShown(index: Int) {
            val shown = view.value!!
            assertEquals(index, shown.currentDisplayIndex)
            assertEquals("a higher revision", true, shown.currentGeneration > last)
            last = shown.currentGeneration
        }

        assertEquals(true, adapter.advanceIfNext(adapter.currentEntryId!!, queue.trueNextEntryId()!!))
        assertShown(1)
        adapter.previous()
        assertShown(0)
        adapter.advance()
        assertShown(1)
    }

    /**
     * TA1: the service's revision of the published queue is declared to start at 2 to the 32nd.
     * TA2: the list and the scan never mistake the Android path's queue for one already seen under USB.
     * TA3: STRUCTURE ONLY, DECLARED LIMIT: the service is allocated without its initialisers in every test here.
     * Breaks caught: a revision starting low enough to meet the engine queue's generation.
     */
    @Test
    fun `the published queue's revision starts above any the engine's queue reaches`() {
        val source = serviceSource()
        assertEquals(1, Regex("""queueViewRevision = [\w.]*AtomicLong\(1L shl 32\)""").findAll(source).count())
    }

    private fun serviceSource() = generateSequence(java.io.File(System.getProperty("user.dir") ?: ".").absoluteFile) { it.parentFile }
        .flatMap { sequenceOf(java.io.File(it, "app/src/main/java"), java.io.File(it, "src/main/java")) }
        .map { java.io.File(it, "com/voxmachinaaudio/player/service/PlaybackService.kt") }
        .first { it.isFile }.readText().replace("\r\n", "\n")

    private fun managerOrder() = queue.displayOrderSnapshot().first.map { it.request.id }

    /**
     * TA1: with nothing playing, Shuffle is pressed and then an entry moved: after each, the diagnostics the screen
     *   reads carry the queue manager's order, and the scan's publisher gives the same order with a higher revision.
     *   With the path's view withdrawn both fall back to the engine's queue.
     * TA2: the list reorders when Shuffle is pressed on a paused song, and upcoming songs are measured in the order they
     *   will play.
     * TA3: queue.Q10 and the publisher's scope: the queue read is that of the path owning the output.
     * Breaks caught: an edit that signals nothing, the engine's queue shown or scanned on the Android path, a fixed
     *   revision that the publisher ignores.
     */
    @Test
    fun `a paused shuffle and edit reach the shown queue and the scan order`() {
        val service = service()
        val view = publishQueueView(signalsOf(service), scope) { service.currentSharedQueueSnapshot() }
        val engineSide = MutableStateFlow(PlaybackDiagnostics())
        val shown = combine(engineSide, view) { engine, lane -> diagnosticsWithLaneQueue(engine, lane) }
            .stateIn(scope, SharingStarted.Eagerly, engineSide.value)
        val scan = QueueOrderPublisher(shown, scope, Dispatchers.Unconfined).queueOrder
        fun shownOrder() = shown.value.queue!!.displayOrder.map { it.request.id }

        val natural = managerOrder()
        service.requestSetShuffleMode(ShuffleMode.ON)
        assertNotEquals("fixture: the shuffle moved something", natural, managerOrder())
        assertEquals(managerOrder(), shownOrder())
        assertEquals(managerOrder(), scan.value.playOrderSongIds)
        val first = scan.value.generation

        service.requestMoveQueueEntry(3, 1)
        assertEquals(managerOrder(), shownOrder())
        assertEquals(managerOrder(), scan.value.playOrderSongIds)
        assertEquals("the revision rose", true, scan.value.generation > first)

        assertEquals(null, diagnosticsWithLaneQueue(PlaybackDiagnostics(), null).queue)
        val engines = shown.value
        assertEquals("with no published view the engine's own stands", engines, diagnosticsWithLaneQueue(engines, null))
    }
}
