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

import androidx.lifecycle.viewModelScope
import com.voxmachinaaudio.player.data.LibraryViewMode
import com.voxmachinaaudio.player.network.library.Advertised
import com.voxmachinaaudio.player.network.library.BrowsePageResult
import com.voxmachinaaudio.player.network.library.BrowseSort
import com.voxmachinaaudio.player.network.library.LibrarySource
import com.voxmachinaaudio.player.network.library.NetworkTrack
import com.voxmachinaaudio.player.network.library.ViewOffer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Leaving an artist page whose gather is still running to open a child of it keeps the gather
 * running, unseen: it lands in the hold on completion, and coming back re-attaches to it or
 * shows the hold. Every other browse is cancelled on leaving, and every detached gather ends
 * with a source change, an eviction, or the view model.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ContentDirectoryBrowseViewModelDetachedGatherTest {

    @Before
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    private fun track(id: String) = NetworkTrack(
        serverId = "s", id = id, uri = "http://x/$id", title = "T $id", artist = "A", album = "B",
        albumArtUri = null, durationMs = 1_000L,
        advertised = Advertised.Didl(protocolInfo = "http-get:*:audio/flac:*", allResourcesTranscoded = false),
    )

    private val views = mapOf(LibraryViewMode.ALBUMS to ViewOffer.Live("0"), LibraryViewMode.TRACKS to ViewOffer.Live("tracks"))

    /** Artist pages and the tracks root gather from a feed the test drives; any other container completes at once with one track. */
    private class FeedSource(private val views: Map<LibraryViewMode, ViewOffer>, private val name: String = "s") : LibrarySource {
        override val serverId = name
        override val friendlyName = name
        val feeds = HashMap<String, MutableSharedFlow<BrowsePageResult>>()
        val collects = HashMap<String, Int>()

        fun feed(id: String) = feeds.getOrPut(id) { MutableSharedFlow(extraBufferCapacity = 64) }
        private fun fed(id: String) = id.startsWith("artist:") || id == "tracks"

        override fun browseTracks(containerId: String, requestedPageSize: Int, sort: BrowseSort): Flow<BrowsePageResult> {
            collects[containerId] = (collects[containerId] ?: 0) + 1
            return if (fed(containerId)) {
                flow { feed(containerId).collect { emit(it) } }
            } else {
                flowOf(
                    BrowsePageResult.Page(listOf(NetworkTrack("s", "child-$containerId", "u", "child", null, null, null, 1L, Advertised.Didl("p", false))), emptyList()),
                    BrowsePageResult.Completed(1, 0),
                )
            }
        }

        override fun sortCapabilities(containerId: String): Set<BrowseSort> = emptySet()
        override fun supportsSearch(): Boolean = false
        override fun browseViews(): StateFlow<Map<LibraryViewMode, ViewOffer>> = MutableStateFlow(views)
        override fun gatheredSort(containerId: String): BrowseSort? = if (fed(containerId)) BrowseSort.TITLE else null
        override fun isArtistPage(containerId: String): Boolean = containerId.startsWith("artist:")
    }

    private fun FeedSource.subscribers(id: String) = feed(id).subscriptionCount.value

    private fun FeedSource.emit(id: String, result: BrowsePageResult) {
        feed(id).tryEmit(result)
    }

    /** A page of tracks that also lists the albums album:0 to album:9, the page's own children. */
    private fun page(vararg ids: String) = BrowsePageResult.Page(
        ids.map(::track),
        (0 until 10).map { com.voxmachinaaudio.player.network.library.NetworkContainer("album:$it", "Album $it", 1) },
    )

    @Test
    fun `returning to a page whose gather kept running re-attaches without a second collection`() {
        val source = FeedSource(views)
        val vm = ContentDirectoryBrowseViewModel()
        vm.startBrowse(source, "artist:1")
        source.emit("artist:1", page("a"))
        vm.startBrowse(source, "album:1")
        source.emit("artist:1", page("b"))

        vm.startBrowse(source, "artist:1")

        assertEquals("one collection only", 1, source.collects["artist:1"])
        assertEquals(listOf("a", "b"), vm.browseState.value.tracks.map { it.id })
        assertTrue(vm.browseState.value.isLoading)
        source.emit("artist:1", page("c"))
        source.emit("artist:1", BrowsePageResult.Completed(3, 0))
        assertEquals(listOf("a", "b", "c"), vm.browseState.value.tracks.map { it.id })
        assertTrue(vm.browseState.value.isComplete)
    }

    @Test
    fun `a gather that completes while detached is held and shown at once on return`() {
        val source = FeedSource(views)
        val vm = ContentDirectoryBrowseViewModel()
        vm.startBrowse(source, "artist:1")
        source.emit("artist:1", page("a"))
        vm.startBrowse(source, "album:1")
        source.emit("artist:1", page("b"))
        source.emit("artist:1", BrowsePageResult.Completed(2, 0))

        vm.startBrowse(source, "artist:1")

        assertEquals("never collected again", 1, source.collects["artist:1"])
        assertTrue(vm.browseState.value.isComplete)
        assertEquals(listOf("a", "b"), vm.browseState.value.tracks.map { it.id })
    }

    @Test
    fun `a detached gather never changes what the child shows`() {
        val source = FeedSource(views)
        val vm = ContentDirectoryBrowseViewModel()
        vm.startBrowse(source, "artist:1")
        source.emit("artist:1", page("a"))
        vm.startBrowse(source, "album:1")
        val childState = vm.browseState.value
        assertEquals(listOf("child-album:1"), childState.tracks.map { it.id })

        source.emit("artist:1", page("b", "c"))
        source.emit("artist:1", BrowsePageResult.Completed(3, 0))

        assertSame("the screen state is the child's, untouched", childState, vm.browseState.value)
    }

    @Test
    fun `at most eight detached gathers run, the oldest cancelled first`() {
        val source = FeedSource(views)
        val vm = ContentDirectoryBrowseViewModel()
        for (n in 0 until 10) {
            vm.startBrowse(source, "artist:$n")
            source.emit("artist:$n", page("p$n"))
            vm.startBrowse(source, "album:$n")
        }

        val running = (0 until 10).filter { source.subscribers("artist:$it") > 0 }
        assertEquals((2 until 10).toList(), running)
    }

    @Test
    fun `a different source ends every detached gather`() {
        val source = FeedSource(views)
        val other = FeedSource(views, name = "other")
        val vm = ContentDirectoryBrowseViewModel()
        vm.startBrowse(source, "artist:1")
        source.emit("artist:1", page("a"))
        vm.startBrowse(source, "album:1")
        assertEquals(1, source.subscribers("artist:1"))

        vm.startBrowse(other, "0")

        assertEquals(0, source.subscribers("artist:1"))
    }

    @Test
    fun `clearing the view model ends every detached gather`() {
        val source = FeedSource(views)
        val vm = ContentDirectoryBrowseViewModel()
        vm.startBrowse(source, "artist:1")
        source.emit("artist:1", page("a"))
        vm.startBrowse(source, "album:1")
        assertEquals(1, source.subscribers("artist:1"))

        vm.viewModelScope.cancel()

        assertEquals(0, source.subscribers("artist:1"))
    }

    @Test
    fun `a gathered container that is not an artist page is still cancelled on leaving`() {
        val source = FeedSource(views)
        val vm = ContentDirectoryBrowseViewModel()
        vm.startBrowse(source, "tracks")
        source.emit("tracks", page("a"))
        assertEquals(1, source.subscribers("tracks"))

        vm.startBrowse(source, "album:1")

        assertEquals(0, source.subscribers("tracks"))
        vm.startBrowse(source, "tracks")
        assertEquals("browsed afresh", 2, source.collects["tracks"])
    }

    @Test
    fun `a detached page cancelled by eviction browses afresh on return`() {
        val source = FeedSource(views)
        val vm = ContentDirectoryBrowseViewModel()
        for (n in 0 until 10) {
            vm.startBrowse(source, "artist:$n")
            source.emit("artist:$n", page("p$n"))
            vm.startBrowse(source, "album:$n")
        }

        vm.startBrowse(source, "artist:0")

        assertEquals(2, source.collects["artist:0"])
    }

    @Test
    fun `a detached gather that ends in an error removes itself, and returning browses afresh`() {
        val source = FeedSource(views)
        val vm = ContentDirectoryBrowseViewModel()
        vm.startBrowse(source, "artist:1")
        source.emit("artist:1", page("a"))
        vm.startBrowse(source, "album:1")

        source.emit("artist:1", BrowsePageResult.Error(cause = "boom", isAuthRequired = false, realm = null))
        vm.startBrowse(source, "artist:1")

        assertEquals("the ended run is not re-attached", 2, source.collects["artist:1"])
    }

    @Test
    fun `a detached gather that ends in a partial result removes itself, and returning browses afresh`() {
        val source = FeedSource(views)
        val vm = ContentDirectoryBrowseViewModel()
        vm.startBrowse(source, "artist:1")
        source.emit("artist:1", page("a"))
        vm.startBrowse(source, "album:1")

        source.emit("artist:1", BrowsePageResult.PartialWithError(listOf(track("a")), emptyList(), "cut"))
        vm.startBrowse(source, "artist:1")

        assertEquals(2, source.collects["artist:1"])
    }

    @Test
    fun `going back from an artist page to its parent cancels its gather`() {
        val source = FeedSource(views)
        val vm = ContentDirectoryBrowseViewModel()
        vm.startBrowse(source, "artists")
        vm.startBrowse(source, "artist:1")
        source.emit("artist:1", page("a"))
        assertEquals(1, source.subscribers("artist:1"))

        vm.startBrowse(source, "artists")

        assertEquals("cancelled, not detached", 0, source.subscribers("artist:1"))
    }

    @Test
    fun `switching to another view root or a search cancels an artist page's gather`() {
        for (destination in listOf("0", "tracks", "search:t:psalm")) {
            val source = FeedSource(views)
            val vm = ContentDirectoryBrowseViewModel()
            vm.startBrowse(source, "artist:1")
            source.emit("artist:1", page("a"))

            vm.startBrowse(source, destination)

            assertEquals("leaving for $destination cancels", 0, source.subscribers("artist:1"))
        }
    }

    @Test
    fun `a container the page does not list is not its own album, so leaving for it cancels`() {
        val source = FeedSource(views)
        val vm = ContentDirectoryBrowseViewModel()
        vm.startBrowse(source, "artist:1")
        source.emit("artist:1", page("a"))

        vm.startBrowse(source, "album:77")

        assertEquals(0, source.subscribers("artist:1"))
    }

    @Test
    fun `opening one of the page's own albums is the only way to detach`() {
        val source = FeedSource(views)
        val vm = ContentDirectoryBrowseViewModel()
        vm.startBrowse(source, "artist:1")
        source.emit("artist:1", page("a"))

        vm.startBrowse(source, "album:9")

        assertEquals("detached, still running", 1, source.subscribers("artist:1"))
    }
}
