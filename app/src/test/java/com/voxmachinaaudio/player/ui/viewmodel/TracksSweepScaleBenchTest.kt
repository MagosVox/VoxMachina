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

import com.sun.management.ThreadMXBean
import com.voxmachinaaudio.player.data.db.AttestationSource
import com.voxmachinaaudio.player.data.db.FakeServerEndpointDossierDao
import com.voxmachinaaudio.player.data.db.ServerLane
import com.voxmachinaaudio.player.network.credential.CredentialProviderRegistry
import com.voxmachinaaudio.player.network.library.Advertised
import com.voxmachinaaudio.player.network.library.BrowsePageResult
import com.voxmachinaaudio.player.network.library.BrowseSort
import com.voxmachinaaudio.player.network.library.LibrarySource
import com.voxmachinaaudio.player.network.library.NetworkTrack
import com.voxmachinaaudio.player.network.subsonic.PagedSongsServer
import com.voxmachinaaudio.player.network.subsonic.SubsonicApiClient
import com.voxmachinaaudio.player.network.subsonic.SubsonicAuthScheme
import com.voxmachinaaudio.player.network.subsonic.SubsonicCredentialProvider
import com.voxmachinaaudio.player.network.subsonic.SubsonicLibrarySource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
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
import java.lang.management.ManagementFactory

/**
 * Scale checks for a 100,000-song Tracks sweep, in 500-song pages: the time and the retained
 * heap of the gathered list through the real Subsonic source over a mock server and the real
 * browse view model, and that the view model's accumulation is append-only (the bytes it
 * allocates grow in step with the song count, not with its square).
 *
 * Budget: about 65 MB measured for 100,000 songs; bound at 66 MB for measurement noise. The
 * whole sweep at most 10 s. The numbers are printed to the test output.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class TracksSweepScaleBenchTest {

    private val serverId = "bench-server"
    private val pageSize = 500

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

    private class Sweep(val vm: ContentDirectoryBrowseViewModel, val millis: Long)

    @Test
    fun `a 100000-song sweep through the real source and view model fits the time and heap budget`() {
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

        val before = usedHeapAfterGc()
        val start = System.nanoTime()
        val vm = ContentDirectoryBrowseViewModel()
        vm.startBrowse(source, SubsonicLibrarySource.TRACKS_CONTAINER_ID)
        val state = runBlocking {
            withTimeout(60_000) { vm.browseState.first { it.isComplete || it.error != null || it.hasPartialResults } }
        }
        val millis = (System.nanoTime() - start) / 1_000_000
        assertEquals(songCount, state.tracks.size)
        assertTrue("sweep ended complete: error=${state.error} partial=${state.partialError}", state.isComplete)
        val requests = songs.sweepRequests().size
        // The screen's title ordering is held by the view model beside the gathered list.
        val ordering = GatheredOrdering(
            state.tracks, BrowseSort.TITLE,
            com.voxmachinaaudio.player.ui.screens.sortNetworkTracks(state.tracks, BrowseSort.TITLE),
        )
        vm.holdOrdering(ordering)
        check(vm.browseState.value.ordering === ordering)

        songs.stop()
        http.dispatcher.executorService.shutdown()
        http.connectionPool.evictAll()
        val after = usedHeapAfterGc()
        val retainedMb = (after - before) / (1024.0 * 1024.0)

        println(
            "BENCH 100k real lane->VM: sweep requests=$requests, wall=${millis} ms, " +
                "retained heap of final state WITH held ordering=%.1f MB (%.0f bytes/song), song shape: ~38-char title, ~30-char artist, ~35-char album, download.view uri"
                    .format(retainedMb, (after - before).toDouble() / songCount),
        )
        assertEquals(songCount / pageSize + 1, requests)
        assertTrue("wall time $millis ms exceeds 10 s", millis <= 10_000)
        assertTrue("retained heap %.1f MB exceeds 66 MB".format(retainedMb), retainedMb <= 66.0)
        check(state.tracks.size == songCount) // keeps the final state reachable across the second reading
        check(vm.browseState.value.ordering!!.sorted.size == songCount)
    }

    private fun prebuiltPages(songCount: Int): List<BrowsePageResult> =
        (0 until songCount step pageSize).map { from ->
            BrowsePageResult.Page(
                tracks = (from until minOf(songCount, from + pageSize)).map {
                    NetworkTrack(
                        serverId = serverId, id = "s$it", uri = "http://h/rest/download.view?id=s$it", title = "T$it",
                        artist = "A", album = "B", albumArtUri = null, durationMs = 1L,
                        advertised = Advertised.Didl(protocolInfo = "p", allResourcesTranscoded = false),
                    )
                },
                containers = emptyList(),
            )
        }

    private class PrebuiltSource(private val pages: List<BrowsePageResult>) : LibrarySource {
        override val serverId = "bench-server"
        override val friendlyName = "Bench"
        override fun browseTracks(containerId: String, requestedPageSize: Int, sort: BrowseSort): Flow<BrowsePageResult> =
            flow {
                pages.forEach { emit(it) }
                emit(BrowsePageResult.Completed(pages.sumOf { (it as BrowsePageResult.Page).tracks.size }, 0))
            }

        override fun sortCapabilities(containerId: String): Set<BrowseSort> = emptySet()
        override fun supportsSearch(): Boolean = false
    }

    /** Bytes the collecting thread allocates while the view model takes in [songCount] songs. */
    private fun allocatedFor(pages: List<BrowsePageResult>, songCount: Int): Long {
        val mx = ManagementFactory.getThreadMXBean() as ThreadMXBean
        val id = Thread.currentThread().id
        val source = PrebuiltSource(pages.take(songCount / pageSize))
        val vm = ContentDirectoryBrowseViewModel()
        val before = mx.getThreadAllocatedBytes(id)
        vm.startBrowse(source, "x")
        val used = mx.getThreadAllocatedBytes(id) - before
        assertEquals(songCount, vm.browseState.value.tracks.size)
        assertTrue(vm.browseState.value.isComplete)
        return used
    }

    @Test
    fun `the view model's accumulation is append-only, its allocation grows linearly with the songs`() {
        val pages = prebuiltPages(100_000)
        repeat(2) { allocatedFor(pages, 50_000) } // warm the JIT and class loading
        val at25k = allocatedFor(pages, 25_000)
        val at50k = allocatedFor(pages, 50_000)
        val at100k = allocatedFor(pages, 100_000)
        println(
            "BENCH VM-only allocation (collecting thread): 25k=${at25k / 1024} KiB, 50k=${at50k / 1024} KiB, " +
                "100k=${at100k / 1024} KiB, ratio 100k/50k=%.2f".format(at100k.toDouble() / at50k),
        )
        // Copying the whole list per page would allocate 4x going from 50k to 100k songs; append-only is 2x.
        assertTrue("100k/50k allocation ratio ${at100k.toDouble() / at50k}", at100k.toDouble() / at50k < 2.6)
        // And in absolute terms: a full copy per page at 100k songs costs tens of MB; appending costs a few.
        assertTrue("100k allocation ${at100k / 1024} KiB", at100k < 16L * 1024 * 1024)
    }

    @Test
    fun `the screen's title ordering of 100000 gathered songs completes within the time budget`() {
        val tracks = (0 until 100_000).map {
            NetworkTrack(
                serverId = serverId, id = "s$it", uri = "u", title = "Track %06d - Movement in the Key of %d".format((it * 7919) % 100_000, it % 24),
                artist = "A", album = "B", albumArtUri = null, durationMs = 1L,
                advertised = Advertised.Didl(protocolInfo = "p", allResourcesTranscoded = false),
            )
        }
        com.voxmachinaaudio.player.ui.screens.sortNetworkTracks(tracks.take(2_000), BrowseSort.TITLE) // warm up
        val start = System.nanoTime()
        val sorted = com.voxmachinaaudio.player.ui.screens.sortNetworkTracks(tracks, BrowseSort.TITLE)
        val millis = (System.nanoTime() - start) / 1_000_000
        println("BENCH screen-side title ordering of 100k songs: $millis ms")
        assertEquals(100_000, sorted.size)
        assertTrue("title ordering took $millis ms", millis <= 10_000)
    }
}
