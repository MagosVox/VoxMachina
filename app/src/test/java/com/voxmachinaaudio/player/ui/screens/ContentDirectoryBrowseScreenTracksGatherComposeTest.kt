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

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performClick
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.key
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.layout.height
import com.voxmachinaaudio.player.data.LibraryViewMode
import com.voxmachinaaudio.player.network.library.Advertised
import com.voxmachinaaudio.player.network.library.BrowsePageResult
import com.voxmachinaaudio.player.network.library.BrowseSort
import com.voxmachinaaudio.player.network.library.ContainersHeader
import com.voxmachinaaudio.player.network.library.GreyedReason
import com.voxmachinaaudio.player.network.library.LibrarySource
import com.voxmachinaaudio.player.network.library.NetworkContainer
import com.voxmachinaaudio.player.network.library.NetworkTrack
import com.voxmachinaaudio.player.network.library.ViewOffer
import com.voxmachinaaudio.player.ui.viewmodel.NetworkContainerCrumb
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

/**
 * The Tracks root as the screen shows it: a running count while the songs are gathered and no
 * rows, then the whole list in title order; a partial list in title order under its banner;
 * the Server Playlists row pinned above; the search-only line for a root that gathered nothing;
 * and a held view that is no longer live restoring to its root rather than its children.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [33])
class ContentDirectoryBrowseScreenTracksGatherComposeTest {

    @get:Rule
    val rule = createComposeRule()

    private class GatherSource(
        offers: Map<LibraryViewMode, ViewOffer>,
        /** The lane's own answer to [LibrarySource.tracksRootIsSearchOnly]; the search-only line shows only when it is true. */
        private val searchOnly: Boolean = true,
    ) : LibrarySource {
        override val serverId = "fake"
        override val friendlyName = "Fake"
        val offers = MutableStateFlow(offers)
        val loads = mutableListOf<String>()
        val feed = MutableSharedFlow<BrowsePageResult>(extraBufferCapacity = 64)

        override fun browseTracks(containerId: String, requestedPageSize: Int, sort: BrowseSort): Flow<BrowsePageResult> {
            loads += containerId
            return if (containerId == "tracks") feed else kotlinx.coroutines.flow.flowOf(
                BrowsePageResult.Page(emptyList(), listOf(NetworkContainer("album:1", "Psalms", 5))),
                BrowsePageResult.Completed(0, 1),
            )
        }

        override fun sortCapabilities(containerId: String): Set<BrowseSort> = emptySet()
        override fun clientSortCapabilities(containerId: String): Set<BrowseSort> =
            if (containerId == "tracks") setOf(BrowseSort.TITLE, BrowseSort.ARTIST, BrowseSort.RECENT) else emptySet()
        override fun supportsSearch(): Boolean = false
        override fun supportsPlaylists(): Boolean = true
        override fun browseViews(): StateFlow<Map<LibraryViewMode, ViewOffer>> = offers
        override fun gatheredSort(containerId: String): BrowseSort? = if (containerId == "tracks") BrowseSort.TITLE else null
        override fun tracksRootIsSearchOnly(): Boolean = searchOnly
        override fun containersHeader(containerId: String): ContainersHeader = ContainersHeader.FOLDERS
    }

    private val offers = mapOf(
        LibraryViewMode.ALBUMS to ViewOffer.Live("0"),
        LibraryViewMode.TRACKS to ViewOffer.Live("tracks"),
    )

    private fun track(title: String, artist: String = "Performer") = NetworkTrack(
        serverId = "fake", id = "id-$title", uri = "http://x/$title", title = title, artist = artist, album = "Album",
        albumArtUri = null, durationMs = 1_000L,
        advertised = Advertised.Didl(protocolInfo = "http-get:*:audio/flac:*", allResourcesTranscoded = false),
    )

    private fun page(vararg titles: String) = BrowsePageResult.Page(titles.map(::track), emptyList())

    private fun show(
        source: GatherSource,
        held: LibraryViewMode? = null,
        children: List<NetworkContainerCrumb> = emptyList(),
        initial: LibraryViewMode = LibraryViewMode.TRACKS,
        root: String = "tracks",
        sortMode: BrowseSort = BrowseSort.ServerDefault,
    ) {
        rule.setContent {
            ContentDirectoryBrowseScreen(
                source = source,
                rootContainerId = root,
                onBack = {},
                onNetworkTrackTap = { _, _, _, _ -> },
                initialContainerStack = children,
                initialSortMode = sortMode,
                initialViewMode = initial,
                heldViewMode = held,
                onViewHeld = {},
                onViewChosen = {},
            )
        }
        rule.waitForIdle()
    }

    private fun GatherSource.emit(result: BrowsePageResult) {
        rule.waitUntil(5_000) { feed.subscriptionCount.value > 0 }
        feed.tryEmit(result)
        rule.waitForIdle()
    }

    private fun top(text: String) = rule.onNodeWithText(text).assertIsDisplayed().fetchSemanticsNode().boundsInRoot.top

    /** A source whose root lists three folder rows with counts 1, 2 and 0. */
    private class CountSource : LibrarySource {
        override val serverId = "fake"
        override val friendlyName = "Fake"
        override fun browseTracks(containerId: String, requestedPageSize: Int, sort: BrowseSort): Flow<BrowsePageResult> =
            kotlinx.coroutines.flow.flowOf(
                BrowsePageResult.Page(
                    emptyList(),
                    listOf(NetworkContainer("c1", "One Row", 1), NetworkContainer("c2", "Two Rows", 2), NetworkContainer("c0", "No Rows", 0)),
                ),
                BrowsePageResult.Completed(0, 3),
            )

        override fun sortCapabilities(containerId: String): Set<BrowseSort> = emptySet()
        override fun clientSortCapabilities(containerId: String): Set<BrowseSort> = emptySet()
        override fun supportsSearch(): Boolean = false
        override fun browseViews(): StateFlow<Map<LibraryViewMode, ViewOffer>> =
            MutableStateFlow(mapOf(LibraryViewMode.ALBUMS to ViewOffer.Live("0")))
        override fun containersHeader(containerId: String): ContainersHeader = ContainersHeader.FOLDERS
    }

    @Test
    fun `a container row reads its count as 1 item, 2 items and 0 items`() {
        val source = CountSource()
        rule.setContent {
            ContentDirectoryBrowseScreen(
                source = source, rootContainerId = "0", onBack = {}, onNetworkTrackTap = { _, _, _, _ -> },
                initialViewMode = LibraryViewMode.ALBUMS, heldViewMode = null, onViewHeld = {}, onViewChosen = {},
            )
        }
        rule.waitUntil(5_000) { rule.onAllNodesWithText("One Row", substring = true).fetchSemanticsNodes().isNotEmpty() }
        rule.onNodeWithText("1 item", substring = true).assertIsDisplayed()
        rule.onAllNodesWithText("1 items", substring = true).assertCountEquals(0)
        rule.onNodeWithText("2 items", substring = true).assertIsDisplayed()
        rule.onNodeWithText("0 items", substring = true).assertIsDisplayed()
    }

    @Test
    fun `while songs are gathered the screen shows a running count and no rows`() {
        val source = GatherSource(offers)
        show(source)

        source.emit(page("Zeta", "Alpha", "Mu"))
        rule.onNodeWithText("Gathering tracks: 3").assertIsDisplayed()
        rule.onAllNodesWithText("Alpha").assertCountEquals(0)

        source.emit(page("Beta", "Gamma"))
        rule.onNodeWithText("Gathering tracks: 5").assertIsDisplayed()
        rule.onAllNodesWithText("Beta").assertCountEquals(0)
    }

    @Test
    fun `the count groups its thousands`() {
        val source = GatherSource(offers)
        show(source)

        source.emit(BrowsePageResult.Page((1..1_204).map { track("T%05d".format(it)) }, emptyList()))

        rule.onNodeWithText("Gathering tracks: 1,204").assertIsDisplayed()
    }

    @Test
    fun `on completion the count is replaced by the whole list in title order`() {
        val source = GatherSource(offers)
        show(source)
        source.emit(page("Zeta", "Alpha"))
        source.emit(page("Mu"))

        source.emit(BrowsePageResult.Completed(3, 0))
        rule.waitUntil(5_000) { rule.onAllNodesWithText("Alpha").fetchSemanticsNodes().isNotEmpty() }

        rule.onAllNodesWithText("Gathering tracks", substring = true).assertCountEquals(0)
        val alpha = top("Alpha")
        val mu = top("Mu")
        val zeta = top("Zeta")
        assertTrue("title order: $alpha $mu $zeta", alpha < mu && mu < zeta)
    }

    @Test
    fun `a partial result shows what was gathered in title order under its banner`() {
        val source = GatherSource(offers)
        show(source)
        source.emit(page("Zeta", "Alpha"))

        source.emit(
            BrowsePageResult.PartialWithError(
                tracks = listOf(track("Zeta"), track("Alpha")),
                containers = emptyList(),
                cause = "The server sent the same results twice; the results gathered so far are shown.",
            ),
        )
        rule.waitUntil(5_000) { rule.onAllNodesWithText("Alpha").fetchSemanticsNodes().isNotEmpty() }

        rule.onNodeWithText("The server sent the same results twice; the results gathered so far are shown.").assertIsDisplayed()
        assertTrue(top("Alpha") < top("Zeta"))
        rule.onAllNodesWithText("Gathering tracks", substring = true).assertCountEquals(0)
    }

    @Test
    fun `the Server Playlists row stays pinned above while the count shows and above the rows after`() {
        val source = GatherSource(offers)
        show(source)
        source.emit(BrowsePageResult.Page(listOf(track("Zeta")), listOf(NetworkContainer("playlists", "Server Playlists", null))))

        val playlists = top("Server Playlists")
        val count = top("Gathering tracks: 1")
        assertTrue("playlists above the count: $playlists $count", playlists < count)

        source.emit(BrowsePageResult.Completed(1, 1))
        rule.waitUntil(5_000) { rule.onAllNodesWithText("Zeta").fetchSemanticsNodes().isNotEmpty() }
        assertTrue(top("Server Playlists") < top("Zeta"))
    }

    @Test
    fun `a root that completes with no songs states that songs are found by search and shows no count`() {
        val source = GatherSource(offers)
        show(source)
        source.emit(BrowsePageResult.Page(emptyList(), listOf(NetworkContainer("playlists", "Server Playlists", null))))
        source.emit(BrowsePageResult.Completed(0, 1))
        rule.waitForIdle()

        rule.onNodeWithText("On this server, songs are found by search.").assertIsDisplayed()
        rule.onAllNodesWithText("Gathering tracks", substring = true).assertCountEquals(0)
    }

    // Added with the capability: a lane whose tracks root is not search-only never shows the line,
    // however empty the gathered root completes.
    @Test
    fun `a root that completes with no songs on a lane that is not search-only shows the playlists row and no search-only line`() {
        val source = GatherSource(offers, searchOnly = false)
        show(source)
        source.emit(BrowsePageResult.Page(emptyList(), listOf(NetworkContainer("playlists", "Server Playlists", null))))
        source.emit(BrowsePageResult.Completed(0, 1))
        rule.waitForIdle()

        rule.onNodeWithText("Server Playlists").assertIsDisplayed()
        rule.onAllNodesWithText("On this server, songs are found by search.").assertCountEquals(0)
        rule.onAllNodesWithText("Gathering tracks", substring = true).assertCountEquals(0)
    }

    @Test
    fun `a held view that is no longer live restores to its own root and not its children`() {
        val greyedTracks = mapOf(
            LibraryViewMode.ALBUMS to ViewOffer.Live("0"),
            LibraryViewMode.TRACKS to ViewOffer.Greyed(GreyedReason.UNANSWERED),
        )
        val source = GatherSource(greyedTracks)

        show(
            source,
            held = LibraryViewMode.TRACKS,
            children = listOf(NetworkContainerCrumb("album:1", "Psalms")),
            initial = LibraryViewMode.TRACKS,
            root = "0",
        )

        assertEquals("only the resolved root loads, never the held child", listOf("0"), source.loads)
        rule.onNodeWithText("Psalms").assertIsDisplayed()
    }

    @Test
    fun `a held view that is still live restores its children`() {
        val source = GatherSource(
            mapOf(LibraryViewMode.ALBUMS to ViewOffer.Live("0"), LibraryViewMode.TRACKS to ViewOffer.Live("tracks")),
        )

        show(
            source,
            held = LibraryViewMode.ALBUMS,
            children = listOf(NetworkContainerCrumb("album:1", "Psalms")),
            initial = LibraryViewMode.ALBUMS,
            root = "0",
        )

        assertEquals(listOf("album:1"), source.loads)
    }

    private fun GatherSource.complete(vararg tracks: NetworkTrack) {
        emit(BrowsePageResult.Page(tracks.toList(), emptyList()))
        emit(BrowsePageResult.Completed(tracks.size, 0))
        rule.waitUntil(5_000) { rule.onAllNodesWithText(tracks.first().title).fetchSemanticsNodes().isNotEmpty() }
    }

    @Test
    fun `a sort change keeps the ordered list on screen, never shows the count again, and ends in the new order`() {
        val source = GatherSource(offers)
        show(source)
        source.complete(track("Zeta", "A"), track("Alpha", "Z"), track("Mu", "M"))
        assertTrue(top("Alpha") < top("Mu") && top("Mu") < top("Zeta"))

        rule.onNodeWithContentDescription("Sort options").performClick()
        rule.waitForIdle()
        rule.onNodeWithText("Artist").performClick()
        rule.waitForIdle()

        rule.onAllNodesWithText("Gathering tracks", substring = true).assertCountEquals(0)
        rule.onNodeWithText("Alpha").assertIsDisplayed()
        rule.waitUntil(5_000) { top("Zeta") < top("Alpha") }
        assertTrue("artist order: A, M, Z", top("Zeta") < top("Mu") && top("Mu") < top("Alpha"))
        assertEquals("a re-sort never browses again", listOf("tracks"), source.loads)
    }

    @Test
    @Config(sdk = [33], qualifiers = "w360dp-h2400dp")
    fun `a list holding one track twice keeps both rows through a sort change and ends in the new order`() {
        val source = GatherSource(offers)
        show(source)
        val zeta = track("Zeta", "A")
        source.complete(zeta, track("Alpha", "Z"), zeta, track("Mu", "M"))
        fun rowTops(title: String) = rule.onAllNodesWithText(title, substring = true).fetchSemanticsNodes().map { it.boundsInRoot.top }
        assertEquals("both Zeta rows in title order", 2, rowTops("Zeta").size)
        assertTrue(rowTops("Alpha").single() < rowTops("Mu").single() && rowTops("Mu").single() < rowTops("Zeta").min())

        rule.onNodeWithContentDescription("Sort options").performClick()
        rule.waitForIdle()
        rule.onNodeWithText("Artist").performClick()
        rule.waitForIdle()

        rule.waitUntil(5_000) { rowTops("Zeta").max() < rowTops("Alpha").single() }
        assertEquals("both Zeta rows stay", 2, rowTops("Zeta").size)
        assertTrue("artist order: A, A, M, Z", rowTops("Zeta").max() < rowTops("Mu").single() && rowTops("Mu").single() < rowTops("Alpha").single())
        assertEquals("a re-sort never browses again", listOf("tracks"), source.loads)
    }

    @Test
    fun `the sort menu omits the option the list already opens in`() {
        val source = GatherSource(offers)
        show(source)
        source.complete(track("Zeta"), track("Alpha"))

        rule.onNodeWithContentDescription("Sort options").performClick()
        rule.waitForIdle()

        rule.onNodeWithText("Artist").assertIsDisplayed()
        rule.onAllNodesWithText("Title").assertCountEquals(0)
    }

    @Test
    fun `returning to a held Tracks root shows the whole ordered list on the first frame with no new browse`() {
        val source = GatherSource(offers)
        var shown by mutableStateOf(true)
        rule.setContent {
            if (shown) {
                ContentDirectoryBrowseScreen(
                    source = source, rootContainerId = "tracks", onBack = {}, onNetworkTrackTap = { _, _, _, _ -> },
                    initialViewMode = LibraryViewMode.TRACKS, heldViewMode = null, onViewHeld = {}, onViewChosen = {},
                )
            }
        }
        rule.waitForIdle()
        source.complete(track("Zeta"), track("Alpha"), track("Mu"))
        rule.waitForIdle()

        rule.runOnIdle { shown = false }
        rule.waitForIdle()
        rule.onAllNodesWithText("Alpha").assertCountEquals(0)
        rule.runOnIdle { shown = true }
        rule.waitForIdle()

        rule.onNodeWithText("Alpha").assertIsDisplayed()
        rule.onAllNodesWithText("Gathering tracks", substring = true).assertCountEquals(0)
        assertTrue(top("Alpha") < top("Mu") && top("Mu") < top("Zeta"))
        assertEquals("the return makes no request", listOf("tracks"), source.loads)
    }

    @Test
    fun `an unanswered check shows its banner once, the playlists row and no count`() {
        val source = GatherSource(offers)
        show(source)
        source.emit(BrowsePageResult.Page(emptyList(), listOf(NetworkContainer("playlists", "Server Playlists", null))))
        val cause = "This server did not answer; songs are found by search for now."
        source.emit(BrowsePageResult.PartialWithError(emptyList(), listOf(NetworkContainer("playlists", "Server Playlists", null)), cause))
        rule.waitForIdle()

        rule.onNodeWithText(cause).assertIsDisplayed()
        rule.onNodeWithText("Server Playlists").assertIsDisplayed()
        rule.onAllNodesWithText("Gathering tracks", substring = true).assertCountEquals(0)
    }

    @Test
    fun `a credential rejection during the check reaches the auth screen`() {
        val source = GatherSource(offers)
        show(source)
        source.emit(BrowsePageResult.Page(emptyList(), emptyList()))
        source.emit(BrowsePageResult.Error(cause = "The server rejected this request.", isAuthRequired = true, realm = null))
        rule.waitForIdle()

        rule.onNodeWithText("This server requires credentials", substring = true).assertIsDisplayed()
        rule.onAllNodesWithText("Gathering tracks", substring = true).assertCountEquals(0)
    }

    private fun sixty() = (0 until 60).map { track("${'A' + (it % 26)}track %02d".format(it)) }.toTypedArray()

    @Test
    fun `the letter sidebar shows on a title-ordered list of more than 50 tracks and a letter lands on its first track`() {
        val source = GatherSource(offers)
        show(source)
        source.emit(BrowsePageResult.Page(sixty().toList(), emptyList()))
        rule.onAllNodesWithText("M").assertCountEquals(0)
        source.emit(BrowsePageResult.Completed(60, 0))
        rule.waitUntil(5_000) { rule.onAllNodesWithText("M").fetchSemanticsNodes().isNotEmpty() }

        rule.onNodeWithText("M").performClick()
        rule.waitForIdle()

        rule.onNodeWithText("Mtrack 12").assertIsDisplayed()
    }

    @Test
    fun `no sidebar on 50 tracks or fewer`() {
        val source = GatherSource(offers)
        show(source)
        source.complete(*sixty().take(50).toTypedArray())

        rule.onAllNodesWithText("M").assertCountEquals(0)
    }

    @Test
    fun `no sidebar once the list is ordered by artist`() {
        val source = GatherSource(offers)
        show(source)
        source.complete(*sixty())
        rule.waitUntil(5_000) { rule.onAllNodesWithText("M").fetchSemanticsNodes().isNotEmpty() }

        rule.onNodeWithContentDescription("Sort options").performClick()
        rule.waitForIdle()
        rule.onNodeWithText("Artist").performClick()
        rule.waitForIdle()

        rule.waitUntil(5_000) { rule.onAllNodesWithText("M").fetchSemanticsNodes().isEmpty() }
    }

    @Test
    fun `a gathered list with a persisted Title sort shows the Default label on its chip`() {
        val source = GatherSource(offers)
        show(source, sortMode = BrowseSort.TITLE)
        source.complete(track("Zeta", "A"), track("Alpha", "Z"))

        rule.onNodeWithText("Default").assertIsDisplayed()
        rule.onAllNodesWithText("Title").assertCountEquals(0)
    }
}
