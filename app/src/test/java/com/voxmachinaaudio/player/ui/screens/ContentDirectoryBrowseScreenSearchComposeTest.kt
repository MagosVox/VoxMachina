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

package com.voxmachinaaudio.player.ui.screens

import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import com.voxmachinaaudio.player.data.LibraryViewMode
import com.voxmachinaaudio.player.network.library.BrowsePageResult
import com.voxmachinaaudio.player.network.library.BrowseSort
import com.voxmachinaaudio.player.network.library.ContainersHeader
import com.voxmachinaaudio.player.network.library.LibrarySource
import com.voxmachinaaudio.player.network.library.NetworkContainer
import com.voxmachinaaudio.player.network.library.ViewOffer
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.flowOf
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Drives the server-browse search field against a fake source: a lane with views submits the
 * per-view search id and shows the per-view placeholder, shows no field on Folders, shows a
 * search that ended with only a cause, and says that a search-only root cannot list
 * its tracks; a lane without views behaves as before.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class ContentDirectoryBrowseScreenSearchComposeTest {

    @get:Rule
    val rule = createComposeRule()

    private class FakeSource(
        offers: Map<LibraryViewMode, ViewOffer>,
        private val searchResult: (String) -> List<BrowsePageResult> = { emptyList() },
        /** The lane's own answer to [LibrarySource.tracksRootIsSearchOnly]. */
        private val searchOnly: Boolean = true,
    ) : LibrarySource {
        override val serverId = "fake"
        override val friendlyName = "Fake"
        val offers = MutableStateFlow(offers)
        val loads = mutableListOf<String>()

        override fun browseTracks(containerId: String, requestedPageSize: Int, sort: BrowseSort): Flow<BrowsePageResult> {
            loads += containerId
            if (isSearchContainer(containerId)) return flowOf(*searchResult(containerId).toTypedArray())
            val containers = when (containerId) {
                "0" -> listOf(NetworkContainer("album:1", "Psalms", 5))
                "tracks" -> listOf(NetworkContainer("playlists", "Server Playlists", null))
                "folders" -> listOf(NetworkContainer("dir:1", "Music", 3))
                else -> emptyList()
            }
            return flowOf(
                BrowsePageResult.Page(emptyList(), containers),
                BrowsePageResult.Completed(0, containers.size),
            )
        }

        override fun sortCapabilities(containerId: String): Set<BrowseSort> = emptySet()
        override fun supportsSearch(): Boolean = true
        override fun supportsPlaylists(): Boolean = true
        override fun browseViews(): StateFlow<Map<LibraryViewMode, ViewOffer>> = offers
        override fun searchContainerId(query: String): String = "plain:$query"
        override fun searchContainerId(query: String, view: LibraryViewMode): String = "view:${view.name}:$query"
        override fun isSearchContainer(containerId: String): Boolean =
            containerId.startsWith("plain:") || containerId.startsWith("view:")
        override fun gatheredSort(containerId: String): BrowseSort? = if (containerId == "tracks") BrowseSort.TITLE else null
        override fun tracksRootIsSearchOnly(): Boolean = searchOnly
        override fun containersHeader(containerId: String): ContainersHeader = ContainersHeader.FOLDERS
    }

    private val liveViews = mapOf(
        LibraryViewMode.ALBUMS to ViewOffer.Live("0"),
        LibraryViewMode.ALBUM_ARTISTS to ViewOffer.Live("artists"),
        LibraryViewMode.TRACKS to ViewOffer.Live("tracks"),
        LibraryViewMode.FOLDERS to ViewOffer.Live("folders"),
    )

    private fun show(source: FakeSource, initial: LibraryViewMode = LibraryViewMode.ALBUMS, root: String = "0") {
        rule.setContent {
            ContentDirectoryBrowseScreen(
                source = source,
                rootContainerId = root,
                onBack = {},
                onNetworkTrackTap = { _, _, _, _ -> },
                initialViewMode = initial,
                heldViewMode = null,
                onViewHeld = {},
                onViewChosen = {},
            )
        }
        rule.waitForIdle()
    }

    private fun submit(text: String) {
        rule.onNode(hasSetTextAction()).performTextInput(text)
        rule.onNodeWithContentDescription("Search").performClick()
        rule.waitForIdle()
    }

    @Test
    fun `a submit in Albums sends the Albums search id`() {
        val source = FakeSource(liveViews)
        show(source, LibraryViewMode.ALBUMS, "0")

        submit("psalm")

        assertTrue(source.loads.toString(), "view:ALBUMS:psalm" in source.loads)
        assertTrue(source.loads.toString(), source.loads.none { it.startsWith("plain:") })
    }

    @Test
    fun `a submit in Tracks sends the Tracks search id`() {
        val source = FakeSource(liveViews)
        show(source, LibraryViewMode.TRACKS, "tracks")

        submit("psalm")

        assertTrue(source.loads.toString(), "view:TRACKS:psalm" in source.loads)
    }

    @Test
    fun `a submit in Album Artists sends the Album Artists search id`() {
        val source = FakeSource(liveViews)
        show(source, LibraryViewMode.ALBUM_ARTISTS, "artists")

        submit("psalm")

        assertTrue(source.loads.toString(), "view:ALBUM_ARTISTS:psalm" in source.loads)
    }

    @Test
    fun `the placeholder in Albums names what is searched`() {
        show(FakeSource(liveViews), LibraryViewMode.ALBUMS, "0")

        rule.onNodeWithText("Search for album name").assertIsDisplayed()
    }

    @Test
    fun `the placeholder in Album Artists names what is searched`() {
        show(FakeSource(liveViews), LibraryViewMode.ALBUM_ARTISTS, "artists")

        rule.onNodeWithText("Search for album artist name").assertIsDisplayed()
    }

    @Test
    fun `the placeholder in Tracks names what is searched`() {
        show(FakeSource(liveViews), LibraryViewMode.TRACKS, "tracks")

        rule.onNodeWithText("Search").assertIsDisplayed()
    }

    @Test
    fun `Folders shows no search field`() {
        val source = FakeSource(liveViews)
        show(source, LibraryViewMode.FOLDERS, "folders")

        rule.onAllNodes(hasSetTextAction()).assertCountEquals(0)
        rule.onAllNodes(hasSetTextAction()).assertCountEquals(0)
        rule.onNodeWithText("Music").assertIsDisplayed()
    }

    @Test
    fun `a search-only root with no tracks says songs are found by search under the playlists row`() {
        val source = FakeSource(liveViews)
        show(source, LibraryViewMode.TRACKS, "tracks")

        val line = "On this server, songs are found by search."
        rule.onNodeWithText(line).assertIsDisplayed()
        val playlists = rule.onNodeWithText("Server Playlists").assertIsDisplayed().fetchSemanticsNode().boundsInRoot.top
        val message = rule.onNodeWithText(line).fetchSemanticsNode().boundsInRoot.top
        assertTrue("playlists row above the message: $playlists $message", playlists < message)
    }

    @Test
    fun `a gathered root with no tracks on a lane that is not search-only does not say songs are found by search`() {
        val source = FakeSource(liveViews, searchOnly = false)
        show(source, LibraryViewMode.TRACKS, "tracks")

        rule.onNodeWithText("Server Playlists").assertIsDisplayed()
        rule.onAllNodesWithText("On this server, songs are found by search.").assertCountEquals(0)
    }

    @Test
    fun `a search that ended with a cause and no results shows the cause alone`() {
        val cause = "This server needs at least two characters to search."
        val source = FakeSource(liveViews, searchResult = {
            listOf(BrowsePageResult.PartialWithError(emptyList(), emptyList(), cause))
        })
        show(source, LibraryViewMode.ALBUMS, "0")

        submit("a")

        assertTrue(source.loads.toString(), "view:ALBUMS:a" in source.loads)
        rule.onAllNodesWithText(cause).assertCountEquals(1)
        rule.onAllNodesWithText("Nothing answers this search.").assertCountEquals(0)
    }

    @Test
    fun `a partial search with results keeps the warning banner and the results`() {
        val cause = "The server sent the same results twice; the results gathered so far are shown."
        val source = FakeSource(liveViews, searchResult = {
            listOf(
                BrowsePageResult.Page(emptyList(), listOf(NetworkContainer("album:9", "Hymnal", 2))),
                BrowsePageResult.PartialWithError(emptyList(), listOf(NetworkContainer("album:9", "Hymnal", 2)), cause),
            )
        })
        show(source, LibraryViewMode.ALBUMS, "0")

        submit("hy")

        rule.onNodeWithText("Hymnal").assertIsDisplayed()
        rule.onAllNodesWithText(cause).assertCountEquals(1)
        rule.onAllNodesWithText("Nothing answers this search.").assertCountEquals(0)
    }

    @Test
    fun `a completed search with no results says nothing answers it`() {
        val source = FakeSource(liveViews, searchResult = { listOf(BrowsePageResult.Completed(0, 0)) })
        show(source, LibraryViewMode.ALBUMS, "0")

        submit("zz")

        rule.onNodeWithText("Nothing answers this search.").assertIsDisplayed()
    }

    @Test
    fun `a root that is not search-only shows no such message`() {
        val source = FakeSource(liveViews)
        show(source, LibraryViewMode.ALBUMS, "0")

        rule.onAllNodesWithText("On this server, songs are found by search.").assertCountEquals(0)
    }

    @Test
    fun `a lane without views keeps its own placeholder and the one-argument search id`() {
        val source = FakeSource(emptyMap())
        show(source, LibraryViewMode.ALBUMS, "0")

        rule.onNodeWithText("Search this server").assertIsDisplayed()
        submit("psalm")

        assertTrue(source.loads.toString(), "plain:psalm" in source.loads)
        assertTrue(source.loads.toString(), source.loads.none { it.startsWith("view:") })
    }
}
