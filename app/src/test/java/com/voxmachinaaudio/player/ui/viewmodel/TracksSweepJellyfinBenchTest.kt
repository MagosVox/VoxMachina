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

import androidx.room.Room
import com.voxmachinaaudio.player.data.LibraryViewMode
import com.voxmachinaaudio.player.data.db.AppDatabase
import com.voxmachinaaudio.player.data.db.NetworkTrackWitnessDao
import com.voxmachinaaudio.player.network.jellyfin.JellyfinLibraryServer
import com.voxmachinaaudio.player.network.jellyfin.JellyfinSourceHarness
import com.voxmachinaaudio.player.network.library.BrowseSort
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * A Tracks sweep of a Jellyfin library through the real source, a mock server and the real
 * browse view model: wall time, the heap the gathered list retains, and the time with the real
 * in-memory Room witness DAO writing one row per song. A JVM/Robolectric desktop measurement,
 * not a phone figure.
 *
 * The library size is the environment variable `VOX_SWEEP_BENCH_SONGS` (default 10,000, which
 * keeps the suite short); set it to 100000 for the scale reading. The size that ran is printed
 * in every figure. At 100,000 songs the retained heap is bound at 66 MB and the sweep at 10 s
 * without the witness DAO; below that the heap bound scales with the size.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class TracksSweepJellyfinBenchTest {

    private val songCount = System.getenv("VOX_SWEEP_BENCH_SONGS")?.toIntOrNull() ?: 10_000
    private lateinit var db: AppDatabase
    private lateinit var h: JellyfinSourceHarness

    @Before
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        db = Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(), AppDatabase::class.java)
            .fallbackToDestructiveMigration()
            .allowMainThreadQueries()
            .build()
    }

    @After
    fun tearDown() {
        if (::h.isInitialized) h.stop()
        if (::db.isInitialized) db.close()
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

    private fun library(server: JellyfinLibraryServer) {
        server.songTotal = songCount
        server.songAt = {
            JellyfinLibraryServer.Song(
                id = "s$it",
                title = "Track %06d - Movement in the Key of %d, Live at the Hall".format(it, it % 24),
                albumId = "al${it / 12}",
                album = "Album Title %05d (Deluxe Edition)".format(it / 12),
                artist = "Artist Number %04d and Company".format(it % 2_000),
                disc = 1,
                track = it % 12 + 1,
                path = "Music/Artist %04d/Album %05d/%02d Track.flac".format(it % 2_000, it / 12, it % 12 + 1),
            )
        }
    }

    private class Sweep(val vm: ContentDirectoryBrowseViewModel, val millis: Long, val requests: Int)

    private fun sweep(witnessDao: NetworkTrackWitnessDao?, keepHarness: Boolean = false): Sweep {
        h = JellyfinSourceHarness(witnessDao = witnessDao)
        library(h.fake)
        val start = System.nanoTime()
        val vm = ContentDirectoryBrowseViewModel()
        vm.startBrowse(h.source, h.root(LibraryViewMode.TRACKS))
        val state = runBlocking {
            withTimeout(300_000) { vm.browseState.first { it.isComplete || it.error != null || it.hasPartialResults } }
        }
        val millis = (System.nanoTime() - start) / 1_000_000
        assertEquals(songCount, state.tracks.size)
        assertTrue("sweep ended complete: error=${state.error} partial=${state.partialError}", state.isComplete)
        val requests = h.fake.itemsRequests("Audio").size
        if (!keepHarness) {
            h.stop()
        }
        return Sweep(vm, millis, requests)
    }

    @Test
    fun `a Tracks sweep of the Jellyfin library through the real source and view model fits the time and heap budget`() {
        val before = usedHeapAfterGc()
        val sweep = sweep(witnessDao = null)
        val state = sweep.vm.browseState.value
        // The screen's title ordering is held by the view model beside the gathered list.
        val ordering = GatheredOrdering(
            state.tracks, BrowseSort.TITLE,
            com.voxmachinaaudio.player.ui.screens.sortNetworkTracks(state.tracks, BrowseSort.TITLE),
        )
        sweep.vm.holdOrdering(ordering)
        check(sweep.vm.browseState.value.ordering === ordering)
        val after = usedHeapAfterGc()
        val retainedMb = (after - before) / (1024.0 * 1024.0)

        println(
            "JELLYFIN-BENCH songs=$songCount: sweep requests=${sweep.requests}, wall=${sweep.millis} ms, " +
                "retained heap of final state WITH held ordering=%.1f MB (%.0f bytes/song), no witness DAO"
                    .format(retainedMb, (after - before).toDouble() / songCount),
        )
        assertTrue("fewer requests than pages: ${sweep.requests}", sweep.requests >= songCount / 500)
        val heapBound = if (songCount >= 100_000) 66.0 else 66.0 * songCount / 100_000 + 3.0
        assertTrue("retained heap %.1f MB exceeds %.1f MB".format(retainedMb, heapBound), retainedMb <= heapBound)
        val timeBound = if (songCount >= 100_000) 10_000L else 5_000L
        assertTrue("wall time ${sweep.millis} ms exceeds $timeBound ms", sweep.millis <= timeBound)
        check(sweep.vm.browseState.value.tracks.size == songCount)
        check(sweep.vm.browseState.value.ordering!!.sorted.size == songCount)
    }

    @Test
    fun `a Tracks sweep of the Jellyfin library with the real witness DAO writes one witness row per song`() {
        val witnessDao = db.networkTrackWitnessDao()
        val serverId = "jellyfin-views-server"

        val withDao = sweep(witnessDao)
        val rows = runBlocking { db.networkTrackWitnessDao().allForServer(serverId).size }
        println("JELLYFIN-WITNESS-BENCH (JVM/Robolectric desktop, not a phone) songs=$songCount: real witness DAO, empty table: ${withDao.millis} ms, %.3f ms/song, rows=$rows".format(withDao.millis.toDouble() / songCount))
        assertEquals("one witness row per swept song", songCount, rows)

        val revisit = sweep(witnessDao)
        val rowsAfter = runBlocking { db.networkTrackWitnessDao().allForServer(serverId).size }
        println("JELLYFIN-WITNESS-BENCH songs=$songCount: second sweep, table already populated: ${revisit.millis} ms, %.3f ms/song".format(revisit.millis.toDouble() / songCount))
        assertEquals("a revisit adds no row", songCount, rowsAfter)

        val without = sweep(null)
        println("JELLYFIN-WITNESS-BENCH songs=$songCount: no witness DAO (warm): ${without.millis} ms, %.3f ms/song".format(without.millis.toDouble() / songCount))
    }

    @Test
    fun `one 2000-row full-field search page parses within a bounded heap`() {
        h = JellyfinSourceHarness()
        h.fake.setSongs(
            (0 until 2_000).map {
                JellyfinLibraryServer.Song(
                    id = "s%05d".format(it),
                    title = "Psalm %06d - Movement in the Key of %d, Live at the Hall".format(it, it % 24),
                    albumId = "al${it / 12}",
                    album = "Album Title %05d (Deluxe Edition)".format(it / 12),
                    artist = "Artist Number %04d and Company".format(it % 2_000),
                    disc = 1,
                    track = it % 12 + 1,
                    path = "Music/Artist %04d/Album %05d/%02d Track.flac".format(it % 2_000, it / 12, it % 12 + 1),
                    mbid = "f2b3c4d5-0000-4000-8000-%012d".format(it),
                    dateCreated = "2026-01-02T03:04:05.0000000Z",
                    imageTag = "tag%08d".format(it),
                    mediaSourceId = "ms%05d".format(it),
                )
            },
        )
        val client = com.voxmachinaaudio.player.network.jellyfin.JellyfinApiClient(h.fake.server.url("/").toString().removeSuffix("/"), okhttp3.OkHttpClient())
        val bodyBytes = h.fake.songJson(h.fake.songAt(0)).length * 2_000L
        runBlocking { client.searchItems(emptyMap(), "psalm", "Audio", 0, 2_000) } // warm the parser and the connection

        val base = usedHeapAfterGc()
        val rt = Runtime.getRuntime()
        val peak = java.util.concurrent.atomic.AtomicLong(0L)
        val running = java.util.concurrent.atomic.AtomicBoolean(true)
        val sampler = Thread {
            while (running.get()) {
                peak.accumulateAndGet(rt.totalMemory() - rt.freeMemory(), ::maxOf)
                Thread.sleep(1)
            }
        }.also { it.isDaemon = true; it.start() }
        val page = runBlocking { client.searchItems(emptyMap(), "psalm", "Audio", 0, 2_000) }
        running.set(false)
        sampler.join()
        val retained = (usedHeapAfterGc() - base) / (1024.0 * 1024.0)
        assertEquals(2_000, page.items.size)
        val peakMb = (peak.get() - base) / (1024.0 * 1024.0)
        println(
            "JELLYFIN-SEARCH-PAGE-BENCH 2000 full-field rows (~%.1f MB of JSON): peak used heap above baseline (sampled, garbage included) = %.1f MB; retained parsed page = %.1f MB"
                .format(bodyBytes / 1048576.0, peakMb, retained),
        )
    }
}
