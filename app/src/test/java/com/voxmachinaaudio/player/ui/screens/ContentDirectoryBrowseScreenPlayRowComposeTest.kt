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

import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import com.voxmachinaaudio.player.data.LibraryViewMode
import com.voxmachinaaudio.player.network.library.Advertised
import com.voxmachinaaudio.player.network.library.BrowsePageResult
import com.voxmachinaaudio.player.network.library.BrowseSort
import com.voxmachinaaudio.player.network.library.ContainersHeader
import com.voxmachinaaudio.player.network.library.LibrarySource
import com.voxmachinaaudio.player.network.library.NetworkContainer
import com.voxmachinaaudio.player.network.library.NetworkTrack
import com.voxmachinaaudio.player.network.library.ViewOffer
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Play All and Shuffle All on the real server-browse screen over a scripted lane: the Tracks view
 * and an album page carry the row (greyed while the list loads, lit when it is whole, dropped when
 * it completes empty or fails); Play hands the tracks in the order shown, Shuffle a permutation of
 * them; the Now Playing scope label rides with the call; and no other container carries the row.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [33], qualifiers = "w360dp-h2400dp")
class ContentDirectoryBrowseScreenPlayRowComposeTest {

    @get:Rule
    val rule = createComposeRule()

    /** A lane scripted per container: each container's results are fed by the test. */
    private class Lane : LibrarySource {
        override val serverId = "fake"
        override val friendlyName = "Fake"
        val feeds = HashMap<String, MutableSharedFlow<BrowsePageResult>>()
        fun feed(containerId: String) = feeds.getOrPut(containerId) { MutableSharedFlow(extraBufferCapacity = 64) }

        override fun browseTracks(containerId: String, requestedPageSize: Int, sort: BrowseSort): Flow<BrowsePageResult> = feed(containerId)
        override fun sortCapabilities(containerId: String): Set<BrowseSort> = emptySet()
        override fun supportsSearch(): Boolean = true
        override fun supportsPlaylists(): Boolean = true
        override fun tracksRootIsSearchOnly(): Boolean = true
        override fun browseViews(): StateFlow<Map<LibraryViewMode, ViewOffer>> = MutableStateFlow(emptyMap())
        override fun gatheredSort(containerId: String): BrowseSort? =
            if (containerId == "tracks" || containerId == "artists" || containerId.startsWith("artist:") || containerId.startsWith("search:t:")) BrowseSort.TITLE else null
        override fun isArtistPage(containerId: String): Boolean = containerId.startsWith("artist:")
        override fun isAlbumPage(containerId: String): Boolean = containerId.startsWith("album:")
        override fun isFolderListing(containerId: String): Boolean = containerId == "folders" || containerId.startsWith("dir:")
        override fun searchContainerId(query: String): String = "search:t:$query"
        override fun isSearchContainer(containerId: String): Boolean = containerId.startsWith("search:")
        override fun containersHeader(containerId: String): ContainersHeader =
            if (containerId == "artists") ContainersHeader.ARTISTS else ContainersHeader.ALBUMS
    }

    private fun track(title: String) = NetworkTrack(
        serverId = "fake", id = "id-$title", uri = "http://x/$title", title = title, artist = "Performer", album = "Album",
        albumArtUri = null, durationMs = 1_000L,
        advertised = Advertised.Didl(protocolInfo = "http-get:*:audio/flac:*", allResourcesTranscoded = false),
    )

    private class Played(val first: NetworkTrack, val queue: List<NetworkTrack>, val scope: String?)

    private val played = CopyOnWriteArrayList<Played>()

    private fun show(lane: Lane, root: String, view: LibraryViewMode = LibraryViewMode.TRACKS) {
        rule.setContent {
            ContentDirectoryBrowseScreen(
                source = lane,
                rootContainerId = root,
                onBack = {},
                onNetworkTrackTap = { _, _, _, _ -> },
                initialViewMode = view,
                heldViewMode = null,
                onViewHeld = {},
                onViewChosen = {},
                onPlayTracks = { first, queue, scope -> played += Played(first, queue, scope) },
            )
        }
        rule.waitForIdle()
    }

    private fun Lane.emit(containerId: String, result: BrowsePageResult) {
        rule.runOnIdle { feed(containerId).tryEmit(result) }
        rule.waitForIdle()
    }

    private fun shown(text: String) = rule.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty()

    private fun rowShown() = rule.onAllNodesWithContentDescription("Play All").fetchSemanticsNodes().isNotEmpty()

    private fun waitUntilEnabled(description: String) = rule.waitUntil(15_000) {
        runCatching { rule.onNodeWithContentDescription(description).assertIsEnabled() }.isSuccess
    }

    private fun waitForPlayed(count: Int) = rule.waitUntil(15_000) { played.size >= count }

    private fun titles(list: List<NetworkTrack>) = list.map { it.title }

    @Test
    fun `the Tracks view row is greyed from the first frame, lit once the list is whole, and Play hands over the tracks in the order shown`() {
        val lane = Lane()
        show(lane, "tracks")

        assertTrue("the row is drawn before any page arrives", rowShown())
        rule.onNodeWithContentDescription("Play All").assertIsNotEnabled()
        rule.onNodeWithContentDescription("Shuffle All").assertIsNotEnabled()

        lane.emit("tracks", BrowsePageResult.Page(listOf(track("Zeta"), track("Alpha"), track("Mu")), emptyList()))
        rule.onNodeWithContentDescription("Play All").assertIsNotEnabled()
        rule.onNodeWithContentDescription("Shuffle All").assertIsNotEnabled()

        lane.emit("tracks", BrowsePageResult.Completed(3, 0))
        waitUntilEnabled("Play All")
        rule.onNodeWithContentDescription("Shuffle All").assertIsEnabled()
        rule.waitUntil(10_000) { shown("3 tracks") }

        rule.onNodeWithContentDescription("Play All").performClick()
        waitForPlayed(1)
        val play = played.last()
        assertEquals("the title order the list is shown in", listOf("Alpha", "Mu", "Zeta"), titles(play.queue))
        assertEquals("Alpha", play.first.title)
        assertEquals("a Tracks view carries no Now Playing scope label", null, play.scope)
    }

    @Test
    fun `Shuffle All on the Tracks view hands over a permutation of the shown list, starting with its own first track`() {
        val lane = Lane()
        show(lane, "tracks")
        val rows = (0 until 40).map { "Song %02d".format(it) }
        lane.emit("tracks", BrowsePageResult.Page(rows.reversed().map { track(it) }, emptyList()))
        lane.emit("tracks", BrowsePageResult.Completed(rows.size, 0))
        waitUntilEnabled("Shuffle All")

        rule.onNodeWithContentDescription("Shuffle All").performClick()
        waitForPlayed(1)

        val shuffle = played.last()
        assertEquals("a permutation of exactly the shown list", rows, titles(shuffle.queue).sorted())
        assertEquals(shuffle.queue.first(), shuffle.first)
        assertEquals(null, shuffle.scope)
    }

    @Test
    fun `an album page carries the row, in the order shown, and Play and Shuffle name the album as the scope`() {
        val lane = Lane()
        show(lane, "0", LibraryViewMode.ALBUMS)
        lane.emit("0", BrowsePageResult.Page(emptyList(), listOf(NetworkContainer("album:1", "Psalms of Iron", 3))))
        lane.emit("0", BrowsePageResult.Completed(0, 1))
        rule.onNodeWithText("Psalms of Iron").performClick()
        rule.waitForIdle()

        assertTrue("the row is drawn while the album loads", rowShown())
        rule.onNodeWithContentDescription("Play All").assertIsNotEnabled()
        lane.emit("album:1", BrowsePageResult.Page(listOf(track("Zeta Verse"), track("Alpha Verse"), track("Mu Verse")), emptyList()))
        lane.emit("album:1", BrowsePageResult.Completed(3, 0))
        waitUntilEnabled("Play All")

        rule.onNodeWithContentDescription("Play All").performClick()
        waitForPlayed(1)
        assertEquals("the album's own order, not re-sorted", listOf("Zeta Verse", "Alpha Verse", "Mu Verse"), titles(played.last().queue))
        assertEquals("Psalms of Iron", played.last().scope)

        rule.onNodeWithContentDescription("Shuffle All").performClick()
        waitForPlayed(2)
        assertEquals(listOf("Alpha Verse", "Mu Verse", "Zeta Verse"), titles(played.last().queue).sorted())
        assertEquals("Psalms of Iron", played.last().scope)
    }

    @Test
    fun `a row tap on the Tracks view and on an album page carries the container's label`() {
        val lane = Lane()
        val taps = CopyOnWriteArrayList<String?>()
        rule.setContent {
            ContentDirectoryBrowseScreen(
                source = lane, rootContainerId = "0", onBack = {},
                onNetworkTrackTap = { _, _, _, label -> taps += label },
                initialViewMode = LibraryViewMode.ALBUMS, heldViewMode = null, onViewHeld = {}, onViewChosen = {},
            )
        }
        rule.waitForIdle()
        lane.emit("0", BrowsePageResult.Page(emptyList(), listOf(NetworkContainer("album:1", "Psalms of Iron", 2))))
        lane.emit("0", BrowsePageResult.Completed(0, 1))
        rule.waitUntil(10_000) { shown("Psalms of Iron") }
        rule.onNodeWithText("Psalms of Iron").performClick()
        rule.waitForIdle()
        lane.emit("album:1", BrowsePageResult.Page(listOf(track("Verse One"), track("Verse Two")), emptyList()))
        lane.emit("album:1", BrowsePageResult.Completed(2, 0))
        rule.waitUntil(10_000) { rule.onAllNodesWithText("Verse One", substring = true).fetchSemanticsNodes().isNotEmpty() }
        rule.onNodeWithText("Verse One", substring = true).performClick()
        rule.waitUntil(10_000) { taps.isNotEmpty() }
        assertEquals(listOf<String?>("Psalms of Iron"), taps.toList())
    }

    @Test
    fun `a Tracks view that completes empty drops the row`() {
        val lane = Lane()
        show(lane, "tracks")
        assertTrue(rowShown())

        lane.emit("tracks", BrowsePageResult.Completed(0, 0))
        rule.waitUntil(10_000) { !rowShown() }
    }

    @Test
    fun `a Tracks view that ends in an error drops the row`() {
        val lane = Lane()
        show(lane, "tracks")
        assertTrue(rowShown())

        lane.emit("tracks", BrowsePageResult.Error("The server is down", isAuthRequired = false, realm = null))
        rule.waitUntil(10_000) { !rowShown() }
    }

    @Test
    fun `a partial Tracks view keeps the row drawn and greyed`() {
        val lane = Lane()
        show(lane, "tracks")
        lane.emit("tracks", BrowsePageResult.Page(listOf(track("One"), track("Two")), emptyList()))
        lane.emit("tracks", BrowsePageResult.PartialWithError(listOf(track("One"), track("Two")), emptyList(), "cut"))
        Thread.sleep(500)
        rule.waitForIdle()

        assertTrue("the row stays drawn over a partial list", rowShown())
        rule.onNodeWithContentDescription("Play All").assertIsNotEnabled()
        rule.onNodeWithContentDescription("Shuffle All").assertIsNotEnabled()
        assertTrue(played.isEmpty())
    }

    @Test
    fun `an artist page keeps its row and names the artist as the scope`() {
        val lane = Lane()
        show(lane, "0", LibraryViewMode.ALBUMS)
        lane.emit("0", BrowsePageResult.Page(emptyList(), listOf(NetworkContainer("artist:1", "Mechanicum", 3))))
        lane.emit("0", BrowsePageResult.Completed(0, 1))
        rule.waitUntil(10_000) { shown("Mechanicum") }
        rule.onNodeWithText("Mechanicum").performClick()
        rule.waitForIdle()
        lane.emit("artist:1", BrowsePageResult.Page(listOf(track("Zeta"), track("Alpha")), emptyList()))
        lane.emit("artist:1", BrowsePageResult.Completed(2, 0))
        waitUntilEnabled("Play All")

        rule.onNodeWithContentDescription("Play All").performClick()
        waitForPlayed(1)
        assertEquals(listOf("Alpha", "Zeta"), titles(played.last().queue))
        assertEquals("Mechanicum", played.last().scope)

        rule.onNodeWithContentDescription("Shuffle All").performClick()
        waitForPlayed(2)
        assertEquals(listOf("Alpha", "Zeta"), titles(played.last().queue).sorted())
        assertEquals("Mechanicum", played.last().scope)
    }

    @Test
    fun `a search result carries no row`() {
        val lane = Lane()
        show(lane, "tracks")
        lane.emit("tracks", BrowsePageResult.Page(listOf(track("One")), emptyList()))
        lane.emit("tracks", BrowsePageResult.Completed(1, 0))
        waitUntilEnabled("Play All")

        rule.onNode(hasSetTextAction()).performTextInput("psalm")
        rule.onNodeWithContentDescription("Search").performClick()
        rule.waitForIdle()
        lane.emit("search:t:psalm", BrowsePageResult.Page(listOf(track("Psalm One"), track("Psalm Two")), emptyList()))
        lane.emit("search:t:psalm", BrowsePageResult.Completed(2, 0))
        rule.waitUntil(10_000) { shown("Psalm One") || rule.onAllNodesWithText("Psalm One", substring = true).fetchSemanticsNodes().isNotEmpty() }

        assertTrue("no Play All over a search", !rowShown())
        assertTrue("no Shuffle All over a search", rule.onAllNodesWithContentDescription("Shuffle All").fetchSemanticsNodes().isEmpty())
    }

    @Test
    fun `a search that completes empty never says songs are found by search, the Tracks root that does says it`() {
        val line = "On this server, songs are found by search."
        val lane = Lane()
        show(lane, "tracks")
        lane.emit("tracks", BrowsePageResult.Page(emptyList(), listOf(NetworkContainer("playlists", "Server Playlists", null))))
        lane.emit("tracks", BrowsePageResult.Completed(0, 1))
        rule.waitUntil(10_000) { shown(line) }

        rule.onNode(hasSetTextAction()).performTextInput("psalm")
        rule.onNodeWithContentDescription("Search").performClick()
        rule.waitForIdle()
        lane.emit("search:t:psalm", BrowsePageResult.Completed(0, 0))
        rule.waitForIdle()
        Thread.sleep(300)
        rule.waitForIdle()
        assertTrue("no search-only line over a search", !shown(line))
    }

    @Test
    fun `an Albums root, an Artists root and a playlists container carry no row`() {
        val lane = Lane()
        show(lane, "0", LibraryViewMode.ALBUMS)
        lane.emit("0", BrowsePageResult.Page(emptyList(), listOf(NetworkContainer("album:1", "Psalms", 3), NetworkContainer("playlists", "Server Playlists", null))))
        lane.emit("0", BrowsePageResult.Completed(0, 2))
        rule.waitUntil(10_000) { shown("Psalms") }
        assertTrue("no row on the Albums root", !rowShown())

        rule.onNodeWithText("Server Playlists").performClick()
        rule.waitForIdle()
        lane.emit("playlists", BrowsePageResult.Page(emptyList(), listOf(NetworkContainer("playlist:1", "Evening", 2))))
        lane.emit("playlists", BrowsePageResult.Completed(0, 1))
        rule.waitUntil(10_000) { shown("Evening") }
        assertTrue("no row on the playlists listing", !rowShown())

        rule.onNodeWithText("Evening").performClick()
        rule.waitForIdle()
        lane.emit("playlist:1", BrowsePageResult.Page(listOf(track("One"), track("Two")), emptyList()))
        lane.emit("playlist:1", BrowsePageResult.Completed(2, 0))
        rule.waitUntil(10_000) { rule.onAllNodesWithText("One", substring = true).fetchSemanticsNodes().isNotEmpty() }
        assertTrue("no Play All on a playlist page", !rowShown())
    }

    @Test
    fun `an Artists root carries no row`() {
        val lane = Lane()
        show(lane, "artists", LibraryViewMode.ALBUM_ARTISTS)
        lane.emit("artists", BrowsePageResult.Page(emptyList(), listOf(NetworkContainer("artist:1", "Mechanicum", 3))))
        lane.emit("artists", BrowsePageResult.Completed(0, 1))
        rule.waitUntil(10_000) { shown("Mechanicum") }
        assertTrue(!rowShown())
    }

    @Test
    fun `a folder listing keeps its Play folder row and gains no Play All row`() {
        val lane = Lane()
        show(lane, "folders", LibraryViewMode.FOLDERS)
        lane.emit("folders", BrowsePageResult.Page(emptyList(), listOf(NetworkContainer("dir:rock", "Rock", 1))))
        lane.emit("folders", BrowsePageResult.Completed(0, 1))
        rule.waitUntil(10_000) { shown("Rock") }
        assertTrue("no Play All on the Folders root", !rowShown())
        rule.onNodeWithText("Rock").performClick()
        rule.waitForIdle()
        lane.emit("dir:rock", BrowsePageResult.Page(listOf(track("Riff")), emptyList()))
        lane.emit("dir:rock", BrowsePageResult.Completed(1, 0))
        rule.waitUntil(10_000) { rule.onAllNodesWithContentDescription("Play folder").fetchSemanticsNodes().isNotEmpty() }

        assertTrue("no Play All beside Play folder", !rowShown())
        rule.onNodeWithContentDescription("Play folder").assertIsEnabled()
        rule.waitUntil(10_000) {
            runCatching { rule.onNodeWithContentDescription("Play folder").assertIsEnabled() }.isSuccess
        }
    }
}
