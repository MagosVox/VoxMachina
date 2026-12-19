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
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.voxmachinaaudio.player.data.LibraryViewMode
import com.voxmachinaaudio.player.network.library.BrowsePageResult
import com.voxmachinaaudio.player.network.library.BrowseSort
import com.voxmachinaaudio.player.network.library.ContainersHeader
import com.voxmachinaaudio.player.network.library.GreyedReason
import com.voxmachinaaudio.player.network.library.LibrarySource
import com.voxmachinaaudio.player.network.library.NetworkContainer
import com.voxmachinaaudio.player.network.library.ViewOffer
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.flowOf
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Drives the server-browse screen against a fake source that offers views: the entry view is
 * resolved once and reported, a pick of a live view reloads once under that view's root, a tap
 * on a greyed chip never reports a pick, the selector is shown at the root only, and the
 * playlists row leads the rows under the header the source names for the container.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class ContentDirectoryBrowseScreenViewsComposeTest {

    @get:Rule
    val rule = createComposeRule()

    private class FakeSource(
        offers: Map<LibraryViewMode, ViewOffer>,
    ) : LibrarySource {
        override val serverId = "fake"
        override val friendlyName = "Fake"
        val offers = MutableStateFlow(offers)
        val loads = mutableListOf<String>()

        override fun browseTracks(containerId: String, requestedPageSize: Int, sort: BrowseSort): Flow<BrowsePageResult> {
            loads += containerId
            val containers = when (containerId) {
                "artists" -> listOf(
                    NetworkContainer("playlists", "Server Playlists", null),
                    NetworkContainer("artist:1", "Mechanicum", 2),
                )
                "0" -> listOf(NetworkContainer("album:1", "Psalms", 5))
                "folders" -> listOf(
                    NetworkContainer("playlists", "Server Playlists", null),
                    NetworkContainer("dir:1", "Music", 3),
                )
                else -> emptyList()
            }
            return flowOf(
                BrowsePageResult.Page(emptyList(), containers),
                BrowsePageResult.Completed(0, containers.size),
            )
        }

        override fun sortCapabilities(containerId: String): Set<BrowseSort> = emptySet()
        override fun supportsSearch(): Boolean = false
        override fun supportsPlaylists(): Boolean = true
        override fun browseViews(): StateFlow<Map<LibraryViewMode, ViewOffer>> = offers
        override fun containersHeader(containerId: String): ContainersHeader = when (containerId) {
            "0", "artist:1" -> ContainersHeader.ALBUMS
            "artists" -> ContainersHeader.ARTISTS
            else -> ContainersHeader.FOLDERS
        }
    }

    private val liveAlbumsAndArtists = mapOf(
        LibraryViewMode.ALBUMS to ViewOffer.Live("0"),
        LibraryViewMode.ALBUM_ARTISTS to ViewOffer.Live("artists"),
        LibraryViewMode.ARTISTS to ViewOffer.Greyed(GreyedReason.UNANSWERED),
        LibraryViewMode.TRACKS to ViewOffer.Greyed(GreyedReason.UNANSWERED),
        LibraryViewMode.FOLDERS to ViewOffer.Greyed(GreyedReason.FOLDERS_REPEAT_ARTISTS),
    )

    private class Calls {
        val held = mutableListOf<LibraryViewMode>()
        val chosen = mutableListOf<LibraryViewMode>()
    }

    private fun show(
        source: FakeSource,
        calls: Calls,
        initial: LibraryViewMode = LibraryViewMode.ALBUMS,
        held: LibraryViewMode? = null,
        root: String = "0",
    ) {
        rule.setContent {
            ContentDirectoryBrowseScreen(
                source = source,
                rootContainerId = root,
                onBack = {},
                onNetworkTrackTap = { _, _, _, _ -> },
                initialViewMode = initial,
                heldViewMode = held,
                onViewHeld = { calls.held += it },
                onViewChosen = { calls.chosen += it },
            )
        }
        rule.waitForIdle()
    }

    @Test
    fun `entry opens the persisted live view's root and reports it once`() {
        val source = FakeSource(liveAlbumsAndArtists)
        val calls = Calls()
        show(source, calls, initial = LibraryViewMode.ALBUM_ARTISTS)

        assertEquals(listOf("artists"), source.loads)
        assertEquals(listOf(LibraryViewMode.ALBUM_ARTISTS), calls.held)
        assertTrue(calls.chosen.isEmpty())
    }

    @Test
    fun `entry with a greyed persisted view falls back to Albums`() {
        val source = FakeSource(liveAlbumsAndArtists)
        val calls = Calls()
        show(source, calls, initial = LibraryViewMode.FOLDERS)

        assertEquals(listOf("0"), source.loads)
        assertEquals(listOf(LibraryViewMode.ALBUMS), calls.held)
    }

    @Test
    fun `a held view wins over the standing view on entry`() {
        val source = FakeSource(liveAlbumsAndArtists)
        val calls = Calls()
        show(source, calls, initial = LibraryViewMode.ALBUMS, held = LibraryViewMode.ALBUM_ARTISTS)

        assertEquals(listOf("artists"), source.loads)
        assertEquals(listOf(LibraryViewMode.ALBUM_ARTISTS), calls.held)
    }

    @Test
    fun `a lane with no offers shows no selector and browses the given root`() {
        val source = FakeSource(emptyMap())
        val calls = Calls()
        show(source, calls)

        assertEquals(listOf("0"), source.loads)
        assertTrue(calls.held.isEmpty())
        rule.onAllNodesWithText("Tracks").assertCountEquals(0)
    }

    @Test
    fun `picking Album Artists reports the pick and reloads once under its root`() {
        val source = FakeSource(liveAlbumsAndArtists)
        val calls = Calls()
        show(source, calls)
        assertEquals(listOf("0"), source.loads)

        rule.onAllNodesWithText("Artists").onFirst().performClick()
        rule.onNodeWithText("Album Artists").performClick()
        rule.waitForIdle()

        assertEquals(listOf(LibraryViewMode.ALBUM_ARTISTS), calls.chosen)
        assertEquals(listOf("0", "artists"), source.loads)
        rule.onNodeWithText("Mechanicum").assertIsDisplayed()
    }

    @Test
    fun `a greyed chip tap shows its reason and never reports a pick or reloads`() {
        val source = FakeSource(liveAlbumsAndArtists)
        val calls = Calls()
        show(source, calls)

        rule.onNodeWithText("Folders").performClick()
        rule.waitForIdle()
        rule.onNodeWithText("This server's folders repeat Artists and Albums").assertIsDisplayed()
        rule.onNodeWithText("Tracks").performClick()
        rule.waitForIdle()

        assertTrue(calls.chosen.isEmpty())
        assertEquals(listOf("0"), source.loads)
    }

    @Test
    fun `a chip whose offer is checking never reports a pick`() {
        val source = FakeSource(
            mapOf(
                LibraryViewMode.ALBUMS to ViewOffer.Live("0"),
                LibraryViewMode.TRACKS to ViewOffer.Checking,
            ),
        )
        val calls = Calls()
        show(source, calls)

        rule.onNodeWithText("Tracks").performClick()
        rule.waitForIdle()
        rule.onNodeWithText("Checking this server").assertIsDisplayed()

        assertTrue(calls.chosen.isEmpty())
        assertEquals(listOf("0"), source.loads)
    }

    @Test
    fun `the selector is hidden once a child container is open`() {
        val source = FakeSource(liveAlbumsAndArtists)
        val calls = Calls()
        show(source, calls, initial = LibraryViewMode.ALBUM_ARTISTS)
        rule.onNodeWithText("Folders").assertIsDisplayed()

        rule.onNodeWithText("Mechanicum").performClick()
        rule.waitForIdle()

        assertEquals(listOf("artists", "artist:1"), source.loads)
        rule.onAllNodesWithText("Folders").assertCountEquals(0)
    }

    @Test
    fun `under a non-folder header the playlists row sits above the header and the header heads the rest`() {
        val source = FakeSource(liveAlbumsAndArtists)
        val calls = Calls()
        show(source, calls, initial = LibraryViewMode.ALBUM_ARTISTS)

        val playlists = rule.onNodeWithText("Server Playlists").assertIsDisplayed().fetchSemanticsNode().boundsInRoot.top
        val header = rule.onNodeWithText("ARTISTS").assertIsDisplayed().fetchSemanticsNode().boundsInRoot.top
        val artist = rule.onNodeWithText("Mechanicum").assertIsDisplayed().fetchSemanticsNode().boundsInRoot.top

        assertTrue("playlists row above header: $playlists $header", playlists < header)
        assertTrue("header above the first artist: $header $artist", header < artist)
        rule.onAllNodesWithText("FOLDERS").assertCountEquals(0)
    }

    @Test
    fun `under the folders header the playlists row stays beneath the header`() {
        val source = FakeSource(emptyMap())
        val calls = Calls()
        show(source, calls, root = "folders")

        val header = rule.onNodeWithText("FOLDERS").assertIsDisplayed().fetchSemanticsNode().boundsInRoot.top
        val playlists = rule.onNodeWithText("Server Playlists").assertIsDisplayed().fetchSemanticsNode().boundsInRoot.top
        val folder = rule.onNodeWithText("Music").assertIsDisplayed().fetchSemanticsNode().boundsInRoot.top

        assertTrue("header above playlists row: $header $playlists", header < playlists)
        assertTrue("playlists row above the folder: $playlists $folder", playlists < folder)
    }
}
