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
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.voxmachinaaudio.player.data.LibraryViewMode
import com.voxmachinaaudio.player.data.db.FakeServerEndpointDossierDao
import com.voxmachinaaudio.player.network.credential.CredentialProviderRegistry
import com.voxmachinaaudio.player.network.library.BrowseSort
import com.voxmachinaaudio.player.network.library.ViewOffer
import com.voxmachinaaudio.player.network.subsonic.ArtistsServer
import com.voxmachinaaudio.player.network.subsonic.SubsonicApiClient
import com.voxmachinaaudio.player.network.subsonic.SubsonicAuthScheme
import com.voxmachinaaudio.player.network.subsonic.SubsonicCredentialProvider
import com.voxmachinaaudio.player.network.subsonic.SubsonicLibrarySource
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * An album page opened from an album artist or from a performer lists its songs in disc and track
 * order, shows no sort chip, and ignores a sort held from the views (here Artist, on the views).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class ContentDirectoryBrowseScreenAlbumOrderWireTest {

    @get:Rule
    val rule = createComposeRule()

    private val serverId = "album-order-wire-server"
    private val server = ArtistsServer()
    private val dao = FakeServerEndpointDossierDao()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val tapped = mutableListOf<Pair<String, List<String>>>()

    @After
    fun tearDown() {
        scope.cancel()
        CredentialProviderRegistry.resetForTest()
        server.stop()
    }

    private fun newSource(): SubsonicLibrarySource {
        server.artists = listOf(ArtistsServer.Artist("a1", "Zed Performer", listOf("albumartist", "artist", "maincredit")))
        // The titles read Bonus, Opening; the album's own order is Opening (disc 1), Bonus (disc 2).
        server.songs = listOf(
            ArtistsServer.Song("s3", "Bonus", listOf("a1"), listOf("Zed Performer"), album = "First", track = 1, disc = 2),
            ArtistsServer.Song("s1", "Opening", listOf("a1"), listOf("Zed Performer"), album = "First", track = 1, disc = 1),
        )
        val host = server.start()
        CredentialProviderRegistry.register(
            serverId,
            SubsonicCredentialProvider("archmagos", "secret", SubsonicAuthScheme.TokenSalt, host),
        )
        return SubsonicLibrarySource(SubsonicApiClient(host, OkHttpClient()), serverId, "Wire Server", dossierDao = dao, probeScope = scope)
    }

    private fun show(source: SubsonicLibrarySource) {
        rule.setContent {
            ContentDirectoryBrowseScreen(
                source = source,
                rootContainerId = "0",
                onBack = {},
                onNetworkTrackTap = { track, queue, _, _ -> tapped += track.title to queue.map { it.title } },
                initialSortMode = BrowseSort.ARTIST,
                initialViewMode = LibraryViewMode.ALBUMS,
                heldViewMode = null,
                onViewHeld = {},
                onViewChosen = {},
            )
        }
        rule.waitForIdle()
    }

    private fun waitFor(what: String, seconds: Long = 25, done: () -> Boolean) {
        val deadline = System.nanoTime() + seconds * 1_000_000_000L
        while (!done() && System.nanoTime() < deadline) {
            rule.waitForIdle()
            Thread.sleep(20)
        }
        rule.waitForIdle()
        assertTrue("timed out waiting for $what", done())
    }

    private fun shown(text: String) = rule.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty()

    private fun top(text: String) = rule.onNodeWithText(text).fetchSemanticsNode().boundsInRoot.top

    private fun assertAlbumOrderAndNoChip() {
        waitFor("the album's songs") { shown("Opening") && shown("Bonus") }
        assertTrue("disc one before disc two, against the titles' order", top("Opening") < top("Bonus"))
        rule.onAllNodesWithContentDescription("Sort options").assertCountEquals(0)
        rule.onNodeWithText("Bonus").performClick()
        waitFor("the tap") { tapped.isNotEmpty() }
        assertEquals("Bonus", tapped[0].first)
        assertEquals("the queue is in disc, track, title order", listOf("Opening", "Bonus"), tapped[0].second)
    }

    @Test
    fun `an album opened from an album artist lists in disc and track order with no sort chip`() {
        val source = newSource()
        show(source)
        waitFor("the roles check") { source.browseViews().value[LibraryViewMode.ARTISTS] is ViewOffer.Live }
        rule.onNodeWithText("Artists").performClick()
        rule.waitForIdle()
        rule.onAllNodesWithText("Album Artists").onFirst().performClick()
        waitFor("the album artists") { shown("Zed Performer") }
        rule.onNodeWithText("Zed Performer").performClick()
        waitFor("the artist's albums") { shown("First") }

        rule.onNodeWithText("First").performClick()

        assertAlbumOrderAndNoChip()
    }

    @Test
    fun `an album opened from a performer lists in disc and track order with no sort chip`() {
        val source = newSource()
        show(source)
        waitFor("the roles check") { source.browseViews().value[LibraryViewMode.ARTISTS] is ViewOffer.Live }
        rule.onNodeWithText("Artists").performClick()
        rule.waitForIdle()
        rule.onAllNodesWithText("Artists")[1].performClick()
        waitFor("the artists") { shown("Zed Performer") }
        rule.onNodeWithText("Zed Performer").performClick()
        waitFor("the performer's albums") { shown("First") }

        rule.onNodeWithText("First").performClick()

        assertAlbumOrderAndNoChip()
    }
}
