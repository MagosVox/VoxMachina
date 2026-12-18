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

import com.voxmachinaaudio.player.network.library.Advertised
import com.voxmachinaaudio.player.network.library.BrowsePageResult
import com.voxmachinaaudio.player.network.library.BrowseSort
import com.voxmachinaaudio.player.network.library.LibrarySource
import com.voxmachinaaudio.player.network.library.NetworkContainer
import com.voxmachinaaudio.player.network.library.NetworkTrack
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * How the browse view model accumulates pages: each page extends what is held, a snapshot
 * already published never changes under its reader, every page is observable, and a partial
 * result replaces what was gathered.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ContentDirectoryBrowseViewModelAppendTest {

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

    private fun container(id: String) = NetworkContainer(id = id, title = "C $id", childCount = 1)

    private class ScriptedSource(private val script: List<BrowsePageResult>) : LibrarySource {
        override val serverId = "s"
        override val friendlyName = "S"
        override fun browseTracks(containerId: String, requestedPageSize: Int, sort: BrowseSort): Flow<BrowsePageResult> =
            flow { script.forEach { emit(it) } }

        override fun sortCapabilities(containerId: String): Set<BrowseSort> = emptySet()
        override fun supportsSearch(): Boolean = false
    }

    private fun page(vararg ids: String) =
        BrowsePageResult.Page(tracks = ids.map(::track), containers = emptyList())

    @Test
    fun `pages extend the held tracks in arrival order`() {
        val vm = ContentDirectoryBrowseViewModel()
        vm.startBrowse(ScriptedSource(listOf(page("a", "b"), page("c"), BrowsePageResult.Completed(3, 0))), "x")

        val state = vm.browseState.value
        assertEquals(listOf("a", "b", "c"), state.tracks.map { it.id })
        assertTrue(state.isComplete)
        assertFalse(state.isLoading)
    }

    @Test
    fun `a state published after one page does not grow when the next page arrives`() {
        val gate = kotlinx.coroutines.flow.MutableSharedFlow<BrowsePageResult>(extraBufferCapacity = 8)
        val source = object : LibrarySource {
            override val serverId = "s"
            override val friendlyName = "S"
            override fun browseTracks(containerId: String, requestedPageSize: Int, sort: BrowseSort): Flow<BrowsePageResult> = gate
            override fun sortCapabilities(containerId: String): Set<BrowseSort> = emptySet()
            override fun supportsSearch(): Boolean = false
        }
        val vm = ContentDirectoryBrowseViewModel()
        vm.startBrowse(source, "x")

        gate.tryEmit(page("a", "b"))
        val afterOne = vm.browseState.value
        val tracksAfterOne = afterOne.tracks
        gate.tryEmit(page("c"))
        val afterTwo = vm.browseState.value

        assertEquals(listOf("a", "b"), tracksAfterOne.map { it.id })
        assertEquals(listOf("a", "b"), afterOne.tracks.map { it.id })
        assertEquals(listOf("a", "b", "c"), afterTwo.tracks.map { it.id })
    }

    @Test
    fun `every page is a distinct observable state`() = runTest(UnconfinedTestDispatcher()) {
        val gate = kotlinx.coroutines.flow.MutableSharedFlow<BrowsePageResult>(extraBufferCapacity = 8)
        val source = object : LibrarySource {
            override val serverId = "s"
            override val friendlyName = "S"
            override fun browseTracks(containerId: String, requestedPageSize: Int, sort: BrowseSort): Flow<BrowsePageResult> = gate
            override fun sortCapabilities(containerId: String): Set<BrowseSort> = emptySet()
            override fun supportsSearch(): Boolean = false
        }
        val vm = ContentDirectoryBrowseViewModel()
        val seen = mutableListOf<Int>()
        val job = launch { vm.browseState.collect { seen += it.tracks.size } }
        vm.startBrowse(source, "x")

        gate.tryEmit(page("a"))
        gate.tryEmit(page("b"))
        gate.tryEmit(page("c", "d"))

        job.cancel()
        assertEquals(listOf(0, 1, 2, 4), seen.distinct())
    }

    @Test
    fun `pages extend the held containers too`() {
        val vm = ContentDirectoryBrowseViewModel()
        vm.startBrowse(
            ScriptedSource(
                listOf(
                    BrowsePageResult.Page(emptyList(), listOf(container("1"))),
                    BrowsePageResult.Page(listOf(track("t")), listOf(container("2"))),
                    BrowsePageResult.Completed(1, 2),
                ),
            ),
            "x",
        )

        assertEquals(listOf("1", "2"), vm.browseState.value.containers.map { it.id })
        assertEquals(listOf("t"), vm.browseState.value.tracks.map { it.id })
    }

    @Test
    fun `a partial result replaces what was gathered and keeps the cause`() {
        val vm = ContentDirectoryBrowseViewModel()
        vm.startBrowse(
            ScriptedSource(
                listOf(
                    page("a", "b"),
                    BrowsePageResult.PartialWithError(tracks = listOf(track("a")), containers = emptyList(), cause = "cut"),
                ),
            ),
            "x",
        )

        val state = vm.browseState.value
        assertEquals(listOf("a"), state.tracks.map { it.id })
        assertTrue(state.hasPartialResults)
        assertEquals("cut", state.partialError)
        assertFalse(state.isLoading)
    }

    @Test
    fun `a new browse starts from nothing held`() {
        val vm = ContentDirectoryBrowseViewModel()
        vm.startBrowse(ScriptedSource(listOf(page("a"), BrowsePageResult.Completed(1, 0))), "x")
        vm.startBrowse(ScriptedSource(listOf(page("z"))), "y")

        assertEquals(listOf("z"), vm.browseState.value.tracks.map { it.id })
    }
}
