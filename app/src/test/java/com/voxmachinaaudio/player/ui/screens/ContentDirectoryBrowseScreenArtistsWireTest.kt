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
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.performClick
import com.voxmachinaaudio.player.data.LibraryViewMode
import com.voxmachinaaudio.player.data.db.FakeServerEndpointDossierDao
import com.voxmachinaaudio.player.network.credential.CredentialProviderRegistry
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
 * The real server-browse screen over the real Subsonic source and a mock server, through the
 * Artists view: the chip, the artists sweep, one artist's albums, and that album's songs; the
 * chip lighting up during the visit; and a saved Artists view opening on Albums while it is not live.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class ContentDirectoryBrowseScreenArtistsWireTest {

    @get:Rule
    val rule = createComposeRule()

    private val serverId = "artists-wire-server"
    private val server = ArtistsServer()
    private val dao = FakeServerEndpointDossierDao()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @After
    fun tearDown() {
        scope.cancel()
        CredentialProviderRegistry.resetForTest()
        server.stop()
    }

    private fun newSource(): SubsonicLibrarySource {
        server.artists = listOf(
            ArtistsServer.Artist("a1", "Zed Performer", listOf("artist", "maincredit")),
            ArtistsServer.Artist("a2", "Composer Only", listOf("composer")),
            ArtistsServer.Artist("a3", "Alpha Band", listOf("albumartist", "artist", "composer", "maincredit"), albumCount = 0),
        )
        server.songs = listOf(
            ArtistsServer.Song("s1", "Opening", listOf("a1"), listOf("Zed Performer"), album = "First"),
            ArtistsServer.Song("s2", "Closing", listOf("a1", "a3"), listOf("Zed Performer", "Alpha Band"), album = "First"),
        )
        val host = server.start()
        CredentialProviderRegistry.register(
            serverId,
            SubsonicCredentialProvider("archmagos", "secret", SubsonicAuthScheme.TokenSalt, host),
        )
        return SubsonicLibrarySource(SubsonicApiClient(host, OkHttpClient()), serverId, "Wire Server", dossierDao = dao, probeScope = scope)
    }

    private fun show(source: SubsonicLibrarySource, saved: LibraryViewMode = LibraryViewMode.ALBUMS) {
        rule.setContent {
            ContentDirectoryBrowseScreen(
                source = source,
                rootContainerId = "0",
                onBack = {},
                onNetworkTrackTap = { _, _, _, _ -> },
                initialViewMode = saved,
                heldViewMode = null,
                onViewHeld = {},
                onViewChosen = {},
            )
        }
        rule.waitForIdle()
    }

    /** Idles the paused main looper by hand while [done] is false; the tests' own conditions never read the screen. */
    private fun waitFor(what: String, seconds: Long = 25, done: () -> Boolean) {
        val deadline = System.nanoTime() + seconds * 1_000_000_000L
        while (!done() && System.nanoTime() < deadline) {
            rule.waitForIdle()
            Thread.sleep(20)
        }
        rule.waitForIdle()
        assertTrue("timed out waiting for $what", done())
    }

    private fun SubsonicLibrarySource.artistsLive() = browseViews().value[LibraryViewMode.ARTISTS] is ViewOffer.Live

    private fun shown(text: String) = rule.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty()

    @Test
    fun `the Artists chip leads to the artists, a performer's albums, its gathered tracks, and an album opened whole`() {
        val source = newSource()
        show(source)
        waitFor("the roles check to light Artists up") { source.artistsLive() }

        rule.onNodeWithText("Artists").performClick()
        rule.waitForIdle()
        rule.onAllNodesWithText("Artists")[1].performClick()
        waitFor("the artists to list") { shown("Alpha Band") }

        rule.onNodeWithText("Server Playlists").assertIsDisplayed()
        rule.onAllNodesWithText("Composer Only").assertCountEquals(0)
        rule.onAllNodesWithText("Gathering artists", substring = true).assertCountEquals(0)

        rule.onNodeWithText("Zed Performer").performClick()
        waitFor("the artist's albums") { shown("First") }
        assertEquals("the name is searched, never getArtist", "Zed Performer", server.songRequests().first().requestUrl!!.queryParameter("query"))
        assertTrue(server.requests.none { it.path.orEmpty().contains("getArtist") })
        rule.onNodeWithText("Albums").assertIsDisplayed()

        rule.onNodeWithText("Tracks").performClick()
        waitFor("the artist's tracks") { shown("Closing") }
        assertEquals("the tracks were gathered by the one name sweep", 2, server.songRequests().count { it.requestUrl!!.queryParameter("query") == "Zed Performer" })

        rule.onNodeWithText("Albums").performClick()
        waitFor("the albums tab") { shown("First") }
        rule.onNodeWithText("First").performClick()
        waitFor("the whole album's songs") { shown("Closing") }
        assertTrue(
            "the album is read whole through getAlbum",
            server.requests.any { it.path.orEmpty().contains("getAlbum.view") && it.requestUrl!!.queryParameter("id") == "al-First" },
        )
    }

    @Test
    fun `Play All and Shuffle All start the gathered tracks through the play callback and never open the album`() {
        val source = newSource()
        val played = mutableListOf<Pair<String, List<String>>>()
        var tapped = 0
        rule.setContent {
            ContentDirectoryBrowseScreen(
                source = source,
                rootContainerId = "0",
                onBack = {},
                onNetworkTrackTap = { _, _, _, _ -> tapped++ },
                onPlayTracks = { first, all, _ -> played += first.title to all.map { it.title } },
                initialViewMode = LibraryViewMode.ALBUMS,
                heldViewMode = null,
                onViewHeld = {},
                onViewChosen = {},
                initialContainerStack = emptyList(),
            )
        }
        waitFor("the roles check to light Artists up") { source.artistsLive() }
        rule.onNodeWithText("Artists").performClick()
        rule.waitForIdle()
        rule.onAllNodesWithText("Artists")[1].performClick()
        waitFor("the artists to list") { shown("Zed Performer") }
        rule.onNodeWithText("Zed Performer").performClick()
        waitFor("the artist's albums") { shown("First") }

        rule.onNodeWithContentDescription("Play All").performClick()
        waitFor("Play All to start") { played.size == 1 }
        assertEquals(listOf("Closing", "Opening").sorted(), played[0].second.sorted())
        assertEquals("Play All starts the first of the title-ordered tracks", "Closing", played[0].first)

        rule.onNodeWithContentDescription("Shuffle All").performClick()
        waitFor("Shuffle All to start") { played.size == 2 }
        assertEquals(listOf("Closing", "Opening"), played[1].second.sorted())
        assertEquals("the first track played is the head of the shuffled list", played[1].first, played[1].second.first())
        assertEquals("the plain tap callback was never used", 0, tapped)
    }

    @Test
    fun `an album artist page lists its albums, gathers its tracks, and plays them`() {
        val source = newSource()
        val played = mutableListOf<List<String>>()
        rule.setContent {
            ContentDirectoryBrowseScreen(
                source = source,
                rootContainerId = "0",
                onBack = {},
                onNetworkTrackTap = { _, _, _, _ -> },
                onPlayTracks = { _, all, _ -> played += all.map { it.title } },
                initialViewMode = LibraryViewMode.ALBUMS,
                heldViewMode = null,
                onViewHeld = {},
                onViewChosen = {},
            )
        }
        waitFor("the roles check to settle") { source.artistsLive() }
        rule.onNodeWithText("Artists").performClick()
        rule.waitForIdle()
        rule.onAllNodesWithText("Album Artists").onFirst().performClick()
        waitFor("the album artists") { shown("Zed Performer") }

        rule.onNodeWithText("Zed Performer").performClick()
        waitFor("the artist's albums") { shown("First") }
        assertTrue("an album artist page reads getArtist", server.requests.any { it.path.orEmpty().contains("getArtist.view") })
        rule.onNodeWithText("Tracks").performClick()
        waitFor("the tracks") { shown("Closing") }

        rule.onNodeWithContentDescription("Play All").performClick()
        waitFor("Play All to start") { played.size == 1 }
        assertEquals(listOf("Closing", "Opening"), played[0].sorted())
    }

    @Test
    fun `an Artists root with no artists says so`() {
        kotlinx.coroutines.runBlocking {
            dao.recordWitness(
                serverId = serverId, lane = com.voxmachinaaudio.player.data.db.ServerLane.SUBSONIC,
                endpointClass = SubsonicLibrarySource.ENDPOINT_CLASS_ARTIST_ROLES, serverVersionOrBuild = null,
                rangeSupported = true, attestationSource = com.voxmachinaaudio.player.data.db.AttestationSource.LIVE_PROBE, attestedAtMs = 1L,
            )
        }
        val source = newSource()
        server.artists = emptyList()
        waitForOffer(source)
        show(source, saved = LibraryViewMode.ARTISTS)

        waitFor("the empty line") { shown("This server listed no artists.") }
        rule.onAllNodesWithContentDescription("Sort options").assertCountEquals(0)
    }

    @Test
    fun `the chip shows Checking while the check is out, then lights up without moving the user`() {
        server.holdsRoleProbe = true
        val source = newSource()
        show(source)
        waitFor("the probe to reach the server") { server.probeReached.count == 0L }

        // The Artists chip opens its facet menu, where the Artists facet states why it is not ready.
        rule.onNodeWithText("Artists").performClick()
        rule.waitForIdle()
        rule.onAllNodesWithText("Artists")[1].performClick()
        waitFor("the checking reason") { shown("Checking this server") }

        server.releaseProbe()
        waitFor("Artists to turn live") { source.artistsLive() }
        waitFor("the reason to clear") { !shown("Checking this server") }
        assertTrue("no artists sweep: the visit stayed on Albums", server.artistSweepRequests().isEmpty())
        rule.onAllNodesWithText("Alpha Band").assertCountEquals(0)
    }

    @Test
    fun `a saved Artists view opens on Albums while the check is out and does not jump when it turns live`() {
        server.holdsRoleProbe = true
        val source = newSource()
        show(source, saved = LibraryViewMode.ARTISTS)
        waitFor("the probe to reach the server") { server.probeReached.count == 0L }
        assertTrue("Artists is not live at entry", !source.artistsLive())

        server.releaseProbe()
        waitFor("Artists to turn live") { source.artistsLive() }
        Thread.sleep(300)
        rule.waitForIdle()

        assertTrue("the screen did not jump to Artists", server.artistSweepRequests().isEmpty())
        rule.onAllNodesWithText("Alpha Band").assertCountEquals(0)
    }

    @Test
    fun `a saved Artists view opens on Artists at once when the row is recorded live`() {
        kotlinx.coroutines.runBlocking {
            dao.recordWitness(
                serverId = serverId, lane = com.voxmachinaaudio.player.data.db.ServerLane.SUBSONIC,
                endpointClass = SubsonicLibrarySource.ENDPOINT_CLASS_ARTIST_ROLES, serverVersionOrBuild = null,
                rangeSupported = true, attestationSource = com.voxmachinaaudio.player.data.db.AttestationSource.LIVE_PROBE, attestedAtMs = 1L,
            )
        }
        val source = newSource()
        waitForOffer(source)
        show(source, saved = LibraryViewMode.ARTISTS)

        waitFor("the artists to list") { shown("Alpha Band") }
    }

    private fun waitForOffer(source: SubsonicLibrarySource) {
        val deadline = System.nanoTime() + 15_000_000_000L
        while (!source.artistsLive() && System.nanoTime() < deadline) Thread.sleep(10)
        assertTrue(source.artistsLive())
    }
}
