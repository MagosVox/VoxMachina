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
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToIndex
import com.voxmachinaaudio.player.data.LibraryViewMode
import com.voxmachinaaudio.player.network.library.Advertised
import com.voxmachinaaudio.player.network.library.BrowsePageResult
import com.voxmachinaaudio.player.network.library.BrowseSort
import com.voxmachinaaudio.player.network.library.LibrarySource
import com.voxmachinaaudio.player.network.library.NetworkTrack
import com.voxmachinaaudio.player.network.library.ViewOffer
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * An artist's page on the real server-browse screen: Play All and Shuffle All wait for a
 * complete list, the Albums tab says so when the artist has songs but no albums, and a tab
 * switch returns the list to the top.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [33])
class ContentDirectoryBrowseScreenArtistPageComposeTest {

    @get:Rule
    val rule = createComposeRule()

    private class ArtistSource : LibrarySource {
        override val serverId = "fake"
        override val friendlyName = "Fake"
        val feed = MutableSharedFlow<BrowsePageResult>(extraBufferCapacity = 64)

        override fun browseTracks(containerId: String, requestedPageSize: Int, sort: BrowseSort): Flow<BrowsePageResult> = feed
        override fun sortCapabilities(containerId: String): Set<BrowseSort> = emptySet()
        override fun supportsSearch(): Boolean = false
        override fun browseViews(): StateFlow<Map<LibraryViewMode, ViewOffer>> = MutableStateFlow(emptyMap())
        override fun gatheredSort(containerId: String): BrowseSort? = BrowseSort.TITLE
        override fun isArtistPage(containerId: String): Boolean = true
    }

    private fun track(title: String) = NetworkTrack(
        serverId = "fake", id = "id-$title", uri = "http://x/$title", title = title, artist = "Performer", album = "Album",
        albumArtUri = null, durationMs = 1_000L,
        advertised = Advertised.Didl(protocolInfo = "http-get:*:audio/flac:*", allResourcesTranscoded = false),
    )

    private fun show(source: ArtistSource) {
        rule.setContent {
            ContentDirectoryBrowseScreen(
                source = source,
                rootContainerId = "artist:1",
                onBack = {},
                onNetworkTrackTap = { _, _, _, _ -> },
                initialViewMode = LibraryViewMode.ALBUMS,
                heldViewMode = null,
                onViewHeld = {},
                onViewChosen = {},
            )
        }
        rule.waitForIdle()
    }

    private fun ArtistSource.emit(result: BrowsePageResult) {
        rule.runOnIdle { feed.tryEmit(result) }
        rule.waitForIdle()
    }

    private fun shown(text: String) = rule.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty()

    @Test
    fun `Play All and Shuffle All stay disabled until the tracks are complete`() {
        val source = ArtistSource()
        show(source)
        source.emit(BrowsePageResult.Page(listOf(track("One"), track("Two")), emptyList()))

        rule.onNodeWithContentDescription("Play All").assertIsNotEnabled()
        rule.onNodeWithContentDescription("Shuffle All").assertIsNotEnabled()

        source.emit(BrowsePageResult.Completed(2, 0))
        rule.waitUntil(10_000) {
            runCatching { rule.onNodeWithContentDescription("Play All").assertIsEnabled() }.isSuccess
        }
        rule.onNodeWithContentDescription("Shuffle All").assertIsEnabled()
    }

    @Test
    fun `Play All and Shuffle All stay disabled after a partial result`() {
        val source = ArtistSource()
        show(source)
        source.emit(BrowsePageResult.Page(listOf(track("One"), track("Two")), emptyList()))
        source.emit(BrowsePageResult.PartialWithError(listOf(track("One"), track("Two")), emptyList(), "cut"))
        Thread.sleep(500)
        rule.waitForIdle()

        rule.onNodeWithContentDescription("Play All").assertIsNotEnabled()
        rule.onNodeWithContentDescription("Shuffle All").assertIsNotEnabled()
    }

    @Test
    fun `the Albums tab says so when the artist has songs and no albums`() {
        val source = ArtistSource()
        show(source)
        source.emit(BrowsePageResult.Page(listOf(track("One")), emptyList()))
        source.emit(BrowsePageResult.Completed(1, 0))

        rule.waitUntil(10_000) { shown("No albums are listed for this artist; its songs are under Tracks.") }
        rule.onNodeWithText("No albums are listed for this artist; its songs are under Tracks.").assertIsDisplayed()
    }

    @Test
    fun `a tab switch returns the list to the top`() {
        val source = ArtistSource()
        show(source)
        source.emit(BrowsePageResult.Page((0 until 80).map { track("Song %02d".format(it)) }, emptyList()))
        source.emit(BrowsePageResult.Completed(80, 0))
        rule.onNodeWithText("Tracks").performClick()
        rule.waitUntil(10_000) { shown("Song 00") }

        rule.onNode(hasScrollAction()).performScrollToIndex(60)
        rule.waitForIdle()
        assertTrue("scrolled away from the first row", !shown("Song 00"))

        rule.onNodeWithText("Albums").performClick()
        rule.waitForIdle()
        rule.onNodeWithText("Tracks").performClick()
        rule.waitForIdle()

        rule.onNodeWithText("Song 00").assertIsDisplayed()
    }
}
