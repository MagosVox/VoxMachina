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

import com.voxmachinaaudio.player.data.LibraryViewMode
import com.voxmachinaaudio.player.network.library.Advertised
import com.voxmachinaaudio.player.network.library.BrowsePageResult
import com.voxmachinaaudio.player.network.library.BrowseSort
import com.voxmachinaaudio.player.network.library.LibrarySource
import com.voxmachinaaudio.player.network.library.NetworkTrack
import com.voxmachinaaudio.player.network.library.ViewOffer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * What the browse view model keeps: a call for the container already published complete (on a lane
 * that offers views) changes nothing and asks nothing; one extra slot keeps a gathered root, with
 * its ordering, across a visit elsewhere; every other container browses afresh when returned to.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ContentDirectoryBrowseViewModelHeldRootsTest {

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

    private class CountingSource(
        private val offered: Map<LibraryViewMode, ViewOffer>,
        private val partialFor: Set<String> = emptySet(),
        private val emptyFor: Set<String> = emptySet(),
        /** True: a search container, like the root, has a gathered ordering, so only the search guard keeps it from being held. */
        private val searchesAreGathered: Boolean = false,
    ) : LibrarySource {
        override val serverId = "s"
        override val friendlyName = "S"
        val collects = mutableListOf<Pair<String, BrowseSort>>()

        override fun browseTracks(containerId: String, requestedPageSize: Int, sort: BrowseSort): Flow<BrowsePageResult> = flow {
            collects += containerId to sort
            val tracks = listOf(NetworkTrack(
                serverId = "s", id = "$containerId-1", uri = "u", title = "t", artist = null, album = null,
                albumArtUri = null, durationMs = 1L,
                advertised = Advertised.Didl(protocolInfo = "p", allResourcesTranscoded = false),
            ))
            emit(BrowsePageResult.Page(if (containerId in emptyFor) emptyList() else tracks, emptyList()))
            if (containerId in partialFor) {
                emit(BrowsePageResult.PartialWithError(tracks, emptyList(), "cut"))
            } else if (containerId != "never-ends") {
                emit(BrowsePageResult.Completed(1, 0))
            }
        }

        override fun sortCapabilities(containerId: String): Set<BrowseSort> = emptySet()
        override fun supportsSearch(): Boolean = false
        override fun browseViews(): StateFlow<Map<LibraryViewMode, ViewOffer>> = MutableStateFlow(offered)
        override fun gatheredSort(containerId: String): BrowseSort? =
            if (containerId == "tracks" || containerId == "performers" || isArtistPage(containerId) || (searchesAreGathered && isSearchContainer(containerId))) BrowseSort.TITLE else null
        override fun isArtistPage(containerId: String): Boolean = containerId.startsWith("artist:")
    }

    private val twoViews = mapOf(
        LibraryViewMode.ALBUMS to ViewOffer.Live("0"),
        LibraryViewMode.TRACKS to ViewOffer.Live("tracks"),
        LibraryViewMode.FOLDERS to ViewOffer.Greyed(com.voxmachinaaudio.player.network.library.GreyedReason.UNANSWERED),
    )

    @Test
    fun `starting the container already published complete changes nothing and asks nothing`() {
        val source = CountingSource(twoViews)
        val vm = ContentDirectoryBrowseViewModel()
        vm.startBrowse(source, "0")
        val first = vm.browseState.value
        assertTrue(first.isComplete)

        vm.startBrowse(source, "0")

        assertEquals(1, source.collects.size)
        assertSame(first, vm.browseState.value)
    }

    @Test
    fun `a drilled container published complete is not browsed again either`() {
        val source = CountingSource(twoViews)
        val vm = ContentDirectoryBrowseViewModel()
        vm.startBrowse(source, "album:1")
        vm.startBrowse(source, "album:1")

        assertEquals(1, source.collects.size)
    }

    @Test
    fun `a lane that offers no views browses again on every call`() {
        val source = CountingSource(emptyMap())
        val vm = ContentDirectoryBrowseViewModel()
        vm.startBrowse(source, "0")
        vm.startBrowse(source, "0")

        assertEquals(2, source.collects.size)
    }

    @Test
    fun `a partial result is browsed again`() {
        val source = CountingSource(twoViews, partialFor = setOf("0"))
        val vm = ContentDirectoryBrowseViewModel()
        vm.startBrowse(source, "0")
        assertTrue(vm.browseState.value.hasPartialResults)

        vm.startBrowse(source, "0")

        assertEquals(2, source.collects.size)
    }

    @Test
    fun `an unfinished container is browsed again`() {
        val source = CountingSource(mapOf(LibraryViewMode.ALBUMS to ViewOffer.Live("never-ends")))
        val vm = ContentDirectoryBrowseViewModel()
        vm.startBrowse(source, "never-ends")
        vm.startBrowse(source, "never-ends")

        assertEquals(2, source.collects.size)
    }

    @Test
    fun `a change of sort is a different key and browses afresh`() {
        val source = CountingSource(twoViews)
        val vm = ContentDirectoryBrowseViewModel()
        vm.startBrowse(source, "0", BrowseSort.ServerDefault)
        vm.startBrowse(source, "0", BrowseSort.TITLE)

        assertEquals(listOf("0" to BrowseSort.ServerDefault, "0" to BrowseSort.TITLE), source.collects)
    }

    @Test
    fun `Albums then Album Artists then Albums browses Albums again`() {
        val source = CountingSource(twoViews)
        val vm = ContentDirectoryBrowseViewModel()
        vm.startBrowse(source, "0")
        vm.startBrowse(source, "artists")
        vm.startBrowse(source, "0")

        assertEquals(listOf("0", "artists", "0"), source.collects.map { it.first })
    }

    @Test
    fun `a gathered root is republished whole after a search crumb and Back, with no request`() {
        val source = CountingSource(twoViews)
        val vm = ContentDirectoryBrowseViewModel()
        vm.startBrowse(source, "tracks")
        val gathered = vm.browseState.value
        vm.startBrowse(source, "search:t:psalm")
        assertEquals(listOf("tracks", "search:t:psalm"), source.collects.map { it.first })

        vm.startBrowse(source, "tracks")

        assertEquals("only the search made a request", 2, source.collects.size)
        assertSame(gathered, vm.browseState.value)
        assertTrue(vm.browseState.value.isComplete)
    }

    @Test
    fun `a search is never held while a gathered root is, so it browses afresh when returned to and the root still republishes`() {
        val source = CountingSource(twoViews, searchesAreGathered = true)
        val vm = ContentDirectoryBrowseViewModel()
        vm.startBrowse(source, "tracks")
        val root = vm.browseState.value
        vm.startBrowse(source, "search:t:psalm")
        assertTrue(vm.browseState.value.isComplete)
        vm.startBrowse(source, "0")

        vm.startBrowse(source, "search:t:psalm")

        assertEquals("the search asked again, the root asked once", listOf("tracks", "search:t:psalm", "0", "search:t:psalm"), source.collects.map { it.first })
        vm.startBrowse(source, "tracks")
        assertEquals("the root came back with no request", 4, source.collects.size)
        assertSame(root, vm.browseState.value)
    }

    @Test
    fun `a same-key search already published complete republishes with no refetch`() {
        val source = CountingSource(twoViews, searchesAreGathered = true)
        val vm = ContentDirectoryBrowseViewModel()
        vm.startBrowse(source, "tracks")
        vm.startBrowse(source, "search:t:psalm")
        val searched = vm.browseState.value
        assertTrue(searched.isComplete)

        vm.startBrowse(source, "search:t:psalm")

        assertEquals(listOf("tracks", "search:t:psalm"), source.collects.map { it.first })
        assertSame(searched, vm.browseState.value)
    }

    @Test
    fun `a gathered root is republished after a view switch and return`() {
        val source = CountingSource(twoViews)
        val vm = ContentDirectoryBrowseViewModel()
        vm.startBrowse(source, "tracks")
        vm.startBrowse(source, "0")

        vm.startBrowse(source, "tracks")

        assertEquals(listOf("tracks", "0"), source.collects.map { it.first })
        assertEquals("tracks-1", vm.browseState.value.tracks.single().id)
    }

    @Test
    fun `the ordering rides with the republished gathered root`() {
        val source = CountingSource(twoViews)
        val vm = ContentDirectoryBrowseViewModel()
        vm.startBrowse(source, "tracks")
        val state = vm.browseState.value
        val ordering = GatheredOrdering(state.tracks, BrowseSort.TITLE, state.tracks.reversed())
        vm.holdOrdering(ordering)
        assertSame(ordering, vm.browseState.value.ordering)

        vm.startBrowse(source, "0")
        vm.startBrowse(source, "tracks")

        assertSame(ordering, vm.browseState.value.ordering)
        assertEquals(1, source.collects.count { it.first == "tracks" })
    }

    @Test
    fun `Tracks and Artists are each held, so switching between them asks for neither again`() {
        val source = CountingSource(twoViews)
        val vm = ContentDirectoryBrowseViewModel()
        vm.startBrowse(source, "tracks")
        val tracksState = vm.browseState.value
        vm.startBrowse(source, "performers")
        val artistsState = vm.browseState.value

        vm.startBrowse(source, "tracks")
        assertEquals(tracksState.tracks.map { it.id }, vm.browseState.value.tracks.map { it.id })
        vm.startBrowse(source, "performers")
        assertEquals(artistsState.tracks.map { it.id }, vm.browseState.value.tracks.map { it.id })

        assertEquals(listOf("tracks", "performers"), source.collects.map { it.first })
    }

    @Test
    fun `only the eight most recent artist pages are held, the oldest evicted first, and the roots are never evicted`() {
        val source = CountingSource(twoViews)
        val vm = ContentDirectoryBrowseViewModel()
        vm.startBrowse(source, "tracks")
        for (n in 0 until 10) vm.startBrowse(source, "artist:$n")
        source.collects.clear()

        vm.startBrowse(source, "artist:9")
        vm.startBrowse(source, "artist:2")
        vm.startBrowse(source, "tracks")
        assertTrue("held pages and the root are republished: ${source.collects}", source.collects.isEmpty())

        vm.startBrowse(source, "artist:0")
        vm.startBrowse(source, "artist:1")
        assertEquals("the two oldest pages were evicted and browse afresh", listOf("artist:0", "artist:1"), source.collects.map { it.first })
    }

    @Test
    fun `only one gathered root is kept per root id, a different gathered key browses afresh`() {
        val source = CountingSource(twoViews)
        val vm = ContentDirectoryBrowseViewModel()
        vm.startBrowse(source, "tracks", BrowseSort.ServerDefault)
        vm.startBrowse(source, "0")

        vm.startBrowse(source, "tracks", BrowseSort.TITLE)

        assertEquals(2, source.collects.count { it.first == "tracks" })
    }

    @Test
    fun `an ordering for tracks that are not the current ones is ignored`() {
        val source = CountingSource(twoViews)
        val vm = ContentDirectoryBrowseViewModel()
        vm.startBrowse(source, "tracks")

        vm.holdOrdering(GatheredOrdering(listOf(track("other")), BrowseSort.TITLE, listOf(track("other"))))

        assertNull(vm.browseState.value.ordering)
    }

    @Test
    fun `a fresh browse starts with no ordering`() {
        val source = CountingSource(twoViews)
        val vm = ContentDirectoryBrowseViewModel()
        vm.startBrowse(source, "album:1")
        assertNull(vm.browseState.value.ordering)
        assertFalse(vm.browseState.value.hasPartialResults)
        assertNotNull(vm.browseState.value.tracks)
    }

    @Test
    fun `a same-key start while the sweep is still gathering keeps it running and keeps what it has`() {
        val feed = kotlinx.coroutines.flow.MutableSharedFlow<BrowsePageResult>(extraBufferCapacity = 8)
        var collects = 0
        val source = object : LibrarySource {
            override val serverId = "s"
            override val friendlyName = "S"
            override fun browseTracks(containerId: String, requestedPageSize: Int, sort: BrowseSort): Flow<BrowsePageResult> =
                flow { collects++; feed.collect { emit(it) } }

            override fun sortCapabilities(containerId: String): Set<BrowseSort> = emptySet()
            override fun supportsSearch(): Boolean = false
            override fun browseViews(): StateFlow<Map<LibraryViewMode, ViewOffer>> = MutableStateFlow(twoViews)
            override fun gatheredSort(containerId: String): BrowseSort? = BrowseSort.TITLE
        }
        val vm = ContentDirectoryBrowseViewModel()
        vm.startBrowse(source, "tracks")
        feed.tryEmit(BrowsePageResult.Page(listOf(track("a"), track("b")), emptyList()))
        assertEquals(2, vm.browseState.value.tracks.size)

        vm.startBrowse(source, "tracks")

        assertEquals("no second collect", 1, collects)
        assertEquals("the count is not reset", 2, vm.browseState.value.tracks.size)
        assertTrue(vm.browseState.value.isLoading)

        feed.tryEmit(BrowsePageResult.Page(listOf(track("c")), emptyList()))
        feed.tryEmit(BrowsePageResult.Completed(3, 0))
        assertEquals(listOf("a", "b", "c"), vm.browseState.value.tracks.map { it.id })
        assertTrue(vm.browseState.value.isComplete)
    }

    @Test
    fun `an empty gathered root is not held, Albums then Tracks browses Tracks again`() {
        val source = CountingSource(twoViews, emptyFor = setOf("tracks"))
        val vm = ContentDirectoryBrowseViewModel()
        vm.startBrowse(source, "tracks")
        assertTrue(vm.browseState.value.isComplete && vm.browseState.value.tracks.isEmpty())
        vm.startBrowse(source, "0")

        vm.startBrowse(source, "tracks")

        assertEquals(listOf("tracks", "0", "tracks"), source.collects.map { it.first })
    }

    @Test
    fun `a partial gathered root is not held either`() {
        val source = CountingSource(twoViews, partialFor = setOf("tracks"))
        val vm = ContentDirectoryBrowseViewModel()
        vm.startBrowse(source, "tracks")
        vm.startBrowse(source, "0")

        vm.startBrowse(source, "tracks")

        assertEquals(listOf("tracks", "0", "tracks"), source.collects.map { it.first })
    }
}
