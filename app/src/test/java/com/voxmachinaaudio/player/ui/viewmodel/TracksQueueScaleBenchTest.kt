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


package com.voxmachinaaudio.player.ui.viewmodel

import com.voxmachinaaudio.player.data.db.AttestationSource
import com.voxmachinaaudio.player.data.db.FakeServerEndpointDossierDao
import com.voxmachinaaudio.player.data.db.ServerLane
import com.voxmachinaaudio.player.engine.queue.PlaybackQueueCoordinator
import com.voxmachinaaudio.player.engine.queue.QueueCommand
import com.voxmachinaaudio.player.engine.queue.QueueEvent
import com.voxmachinaaudio.player.engine.queue.QueueManager
import com.voxmachinaaudio.player.engine.workflow.OneFilePlaybackRequest
import com.voxmachinaaudio.player.network.credential.CredentialProviderRegistry
import com.voxmachinaaudio.player.network.library.NetworkTrack
import com.voxmachinaaudio.player.network.library.toPlaybackRequest
import com.voxmachinaaudio.player.network.subsonic.PagedSongsServer
import com.voxmachinaaudio.player.network.subsonic.SubsonicApiClient
import com.voxmachinaaudio.player.network.subsonic.SubsonicAuthScheme
import com.voxmachinaaudio.player.network.subsonic.SubsonicCredentialProvider
import com.voxmachinaaudio.player.network.subsonic.SubsonicLibrarySource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Retained heap of a 100,000-song queue built from a held Tracks list, stage by stage, with
 * everything earlier still live: the held browse list (swept through the real Subsonic source
 * and view model), the tap's copy of it, the request mapping a tap uses
 * ([toPlaybackRequest]), the queue ([QueueManager.loadTracks] through the coordinator's
 * play-queue event), the coordinator's published snapshot with its display order, two more
 * such snapshots (the engine's mirrored state and the diagnostics publish), and the
 * shuffled copy with its own request mapping (Shuffle All after Play All).
 *
 * Each figure is the retained heap after a forced collection, so it is the live peak of the
 * chain at that stage, not a sampled transient. Not driven here: the Android service's shared
 * queue snapshot, the media session and notification publishers, the view model's flow
 * collectors and the Compose layer.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class TracksQueueScaleBenchTest {

    private val serverId = "bench-queue-server"

    @Before
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
    }

    @After
    fun tearDown() {
        CredentialProviderRegistry.resetForTest()
        Dispatchers.resetMain()
    }

    private fun usedHeapAfterGc(): Long {
        val rt = Runtime.getRuntime()
        var last = Long.MAX_VALUE
        repeat(8) {
            System.gc()
            System.runFinalization()
            Thread.sleep(50)
            val used = rt.totalMemory() - rt.freeMemory()
            if (used >= last && it >= 3) return used
            last = used
        }
        return rt.totalMemory() - rt.freeMemory()
    }

    private fun mb(bytes: Long) = bytes / (1024.0 * 1024.0)

    @Test
    fun `the held 100000-song list plus the queue built from it stays inside the memory bar`() {
        val songCount = 100_000
        val songs = PagedSongsServer(
            total = songCount,
            titleOf = { "Track %06d - Movement in the Key of %d, Live at the Hall".format(it, it % 24) },
            artistOf = { "Artist Number %04d and Company".format(it % 2_000) },
            albumOf = { "Album Title %05d (Deluxe Edition)".format(it / 12) },
        )
        val host = songs.start()
        CredentialProviderRegistry.register(
            serverId,
            SubsonicCredentialProvider("archmagos", "secret", SubsonicAuthScheme.TokenSalt, host),
        )
        val dao = FakeServerEndpointDossierDao()
        runBlocking {
            dao.recordWitness(
                serverId = serverId, lane = ServerLane.SUBSONIC, endpointClass = "subsonic-search3-paged",
                serverVersionOrBuild = null, rangeSupported = true,
                attestationSource = AttestationSource.LIVE_PROBE, attestedAtMs = 1L,
            )
        }
        val http = OkHttpClient()
        val source = SubsonicLibrarySource(SubsonicApiClient(host, http), serverId, "Bench", dossierDao = dao)

        val start = System.nanoTime()
        val baseline = usedHeapAfterGc()
        val vm = ContentDirectoryBrowseViewModel()
        vm.startBrowse(source, SubsonicLibrarySource.TRACKS_CONTAINER_ID)
        val state = runBlocking {
            withTimeout(60_000) { vm.browseState.first { it.isComplete || it.error != null || it.hasPartialResults } }
        }
        assertTrue("sweep ended complete", state.isComplete)
        val held = state.tracks
        assertEquals(songCount, held.size)
        songs.stop()
        http.dispatcher.executorService.shutdown()
        http.connectionPool.evictAll()
        val afterHeld = usedHeapAfterGc()

        // Tap copy, then the mapping the tap runs.
        val tapCopy: List<NetworkTrack> = ArrayList(held)
        val requests: List<OneFilePlaybackRequest> = tapCopy.map { it.toPlaybackRequest(source) }
        val afterRequests = usedHeapAfterGc()

        // Queue load and the published snapshot, through the coordinator's play-queue event.
        val manager = QueueManager(emptyList())
        val coordinator = PlaybackQueueCoordinator(manager)
        val commands = coordinator.onEvent(QueueEvent.PlayQueue(requests, 0))
        val published = commands.filterIsInstance<QueueCommand.PublishSnapshot>().single().snapshot
        assertEquals(songCount, published.queueSize)
        assertEquals(songCount, published.displayOrder.size)
        val afterQueue = usedHeapAfterGc()

        // Two more snapshots held at once (engine mirror, diagnostics publish).
        val mirror = coordinator.snapshot()
        val diagnostics = coordinator.snapshot()
        val afterSnapshots = usedHeapAfterGc()

        // Shuffle All after Play All: shuffled list, its own mapping, loaded while the first queue is live.
        val shuffledList = tapCopy.shuffled()
        val shuffledRequests = shuffledList.map { it.toPlaybackRequest(source) }
        val secondManager = QueueManager(emptyList())
        val secondCoordinator = PlaybackQueueCoordinator(secondManager)
        val secondPublished = secondCoordinator.onEvent(QueueEvent.PlayQueue(shuffledRequests, 0))
            .filterIsInstance<QueueCommand.PublishSnapshot>().single().snapshot
        val afterShuffle = usedHeapAfterGc()
        val wallMs = (System.nanoTime() - start) / 1_000_000

        println(
            "BENCH 100k queue chain (retained, cumulative, wall=${wallMs} ms): " +
                "held list=%.1f MB; +tap copy and request mapping=%.1f MB (stage +%.1f); +queue load and published snapshot=%.1f MB (stage +%.1f); "
                    .format(mb(afterHeld - baseline), mb(afterRequests - baseline), mb(afterRequests - afterHeld), mb(afterQueue - baseline), mb(afterQueue - afterRequests)) +
                "+two more snapshots=%.1f MB (stage +%.1f); +shuffled copy, its own mapping, second queue and snapshot, first queue still live=%.1f MB (stage +%.1f)"
                    .format(mb(afterSnapshots - baseline), mb(afterSnapshots - afterQueue), mb(afterShuffle - baseline), mb(afterShuffle - afterSnapshots)),
        )

        // Keep every stage reachable across the readings above.
        check(held.size == songCount && tapCopy.size == songCount && requests.size == songCount)
        check(published.displayOrder.size == songCount && mirror.displayOrder.size == songCount && diagnostics.displayOrder.size == songCount)
        check(secondPublished.displayOrder.size == songCount && shuffledRequests.size == songCount && manager.snapshot().tracks.size == songCount)
        check(secondManager.snapshot().tracks.size == songCount)

        val peakMb = mb(afterShuffle - baseline)
        assertTrue("held list alone %.1f MB exceeds 66 MB".format(mb(afterHeld - baseline)), mb(afterHeld - baseline) <= 66.0)
        assertTrue("whole chain %.1f MB, printed above, exceeds the sanity ceiling".format(peakMb), peakMb <= 600.0)
    }
}
