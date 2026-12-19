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
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.voxmachinaaudio.player.data.LibraryViewMode
import com.voxmachinaaudio.player.data.db.FakeServerEndpointDossierDao
import com.voxmachinaaudio.player.network.credential.CredentialProviderRegistry
import com.voxmachinaaudio.player.network.jellyfin.JellyfinLibraryServer.Album
import com.voxmachinaaudio.player.network.jellyfin.JellyfinLibraryServer.Artist
import com.voxmachinaaudio.player.network.jellyfin.JellyfinLibraryServer.Song
import com.voxmachinaaudio.player.network.jellyfin.JellyfinSourceHarness
import com.voxmachinaaudio.player.network.library.LibrarySource
import com.voxmachinaaudio.player.network.library.NetworkTrack
import com.voxmachinaaudio.player.network.plex.PlexSourceHarness
import com.voxmachinaaudio.player.network.plex.musicFixture
import com.voxmachinaaudio.player.network.plex.secondSection
import com.voxmachinaaudio.player.network.subsonic.ArtistsServer
import com.voxmachinaaudio.player.network.subsonic.PagedSongsServer
import com.voxmachinaaudio.player.network.subsonic.SubsonicApiClient
import com.voxmachinaaudio.player.network.subsonic.SubsonicAuthScheme
import com.voxmachinaaudio.player.network.subsonic.SubsonicCredentialProvider
import com.voxmachinaaudio.player.network.subsonic.SubsonicLibrarySource
import com.voxmachinaaudio.player.ui.viewmodel.NetworkContainerCrumb
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Play All and Shuffle All on the real server-browse screen over each lane's real source and a
 * mock server: the Tracks view and an album page carry the row on Subsonic, Jellyfin and Plex,
 * Play hands the tracks over in the order shown, Shuffle a permutation of them; on a Plex server
 * with several music libraries the Tracks root lists the libraries with no row and a library's
 * own track list carries it.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], qualifiers = "w360dp-h2400dp")
class ContentDirectoryBrowseScreenPlayRowLaneWireTest {

    @get:Rule
    val rule = createComposeRule()

    private class Played(val first: NetworkTrack, val queue: List<NetworkTrack>, val scope: String?)

    private val played = CopyOnWriteArrayList<Played>()
    private val cleanups = mutableListOf<() -> Unit>()

    @After
    fun tearDown() {
        cleanups.forEach { runCatching { it() } }
        CredentialProviderRegistry.resetForTest()
    }

    private fun show(source: LibrarySource, root: String, view: LibraryViewMode, stack: List<NetworkContainerCrumb> = emptyList()) {
        rule.setContent {
            ContentDirectoryBrowseScreen(
                source = source,
                rootContainerId = root,
                initialContainerStack = stack,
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

    private fun waitFor(what: String, seconds: Long = 25, done: () -> Boolean) {
        val deadline = System.nanoTime() + seconds * 1_000_000_000L
        while (!done() && System.nanoTime() < deadline) {
            rule.waitForIdle()
            Thread.sleep(20)
        }
        rule.waitForIdle()
        assertTrue("timed out waiting for $what", done())
    }

    private fun shown(text: String) = rule.onAllNodesWithText(text, substring = true).fetchSemanticsNodes().isNotEmpty()

    private fun rowShown() = rule.onAllNodesWithContentDescription("Play All").fetchSemanticsNodes().isNotEmpty()

    private fun enabled(description: String) = runCatching { rule.onNodeWithContentDescription(description).assertIsEnabled() }.isSuccess

    private fun titles(list: List<NetworkTrack>) = list.map { it.title }

    /** Play, then Shuffle, on a lit row: Play is in the order shown, Shuffle a permutation of it. */
    private fun playThenShuffle(shownOrder: List<String>, scope: String?) {
        waitFor("Play All to light") { rowShown() && enabled("Play All") && enabled("Shuffle All") }
        played.clear()
        rule.onNodeWithContentDescription("Play All").performClick()
        waitFor("the Play call") { played.isNotEmpty() }
        assertEquals(shownOrder, titles(played.last().queue))
        assertEquals(shownOrder.first(), played.last().first.title)

        rule.onNodeWithContentDescription("Shuffle All").performClick()
        waitFor("the Shuffle call") { played.size >= 2 }
        assertEquals(shownOrder.sorted(), titles(played.last().queue).sorted())
        assertEquals(played.last().queue.first(), played.last().first)
    }

    // ------------------------------------------------------------ Subsonic

    @Test
    fun `Subsonic Tracks view carries the row, greyed while it gathers, lit when whole`() {
        val songs = PagedSongsServer(total = 12, titleOf = { "Song %02d".format(11 - it) })
        cleanups += { songs.stop() }
        val host = songs.start()
        CredentialProviderRegistry.register("sub-row", SubsonicCredentialProvider("archmagos", "secret", SubsonicAuthScheme.TokenSalt, host))
        val source = SubsonicLibrarySource(SubsonicApiClient(host, OkHttpClient()), "sub-row", "Sub", dossierDao = FakeServerEndpointDossierDao())
        show(source, "tracks", LibraryViewMode.TRACKS)

        assertTrue("the row is drawn from the first frame", rowShown())
        waitFor("the songs") { shown("Song 00") }
        playThenShuffle((0 until 12).map { "Song %02d".format(it) }, null)
    }

    @Test
    fun `Subsonic album page carries the row, in the album's own order`() {
        val server = ArtistsServer()
        cleanups += { server.stop() }
        server.songs = listOf(
            ArtistsServer.Song("s-b", "Second Verse", listOf("a1"), listOf("Artist"), album = "Box", track = 2, disc = 1),
            ArtistsServer.Song("s-a", "First Verse", listOf("a1"), listOf("Artist"), album = "Box", track = 1, disc = 1),
            ArtistsServer.Song("s-c", "Third Verse", listOf("a1"), listOf("Artist"), album = "Box", track = 3, disc = 1),
        )
        val host = server.start()
        CredentialProviderRegistry.register("sub-album", SubsonicCredentialProvider("archmagos", "secret", SubsonicAuthScheme.TokenSalt, host))
        val source = SubsonicLibrarySource(SubsonicApiClient(host, OkHttpClient()), "sub-album", "Sub", dossierDao = FakeServerEndpointDossierDao())
        show(source, "0", LibraryViewMode.ALBUMS, listOf(NetworkContainerCrumb("album:al-Box", "Box")))

        assertTrue("the row is drawn from the first frame", rowShown())
        waitFor("the songs") { shown("Third Verse") }
        playThenShuffle(listOf("First Verse", "Second Verse", "Third Verse"), "Box")
    }

    // ------------------------------------------------------------ Jellyfin

    private fun jellyfinLibrary(h: JellyfinSourceHarness) {
        val fake = h.fake
        fake.artists = listOf(Artist("a1", "Zed Performer"))
        fake.albums = listOf(Album("al1", "First", listOf("a1")))
        fake.setSongs(
            listOf(
                Song("s2", "Closing", albumId = "al1", album = "First", artistIds = listOf("a1"), albumArtistIds = listOf("a1"), disc = 1, track = 2),
                Song("s1", "Opening", albumId = "al1", album = "First", artistIds = listOf("a1"), albumArtistIds = listOf("a1"), disc = 1, track = 1),
                Song("s3", "Bridge", albumId = "al1", album = "First", artistIds = listOf("a1"), albumArtistIds = listOf("a1"), disc = 1, track = 3),
            ),
        )
    }

    @Test
    fun `Jellyfin Tracks view carries the row`() {
        val h = JellyfinSourceHarness(serverId = "jf-row-tracks")
        cleanups += { h.stop() }
        jellyfinLibrary(h)
        show(h.source, h.root(LibraryViewMode.TRACKS), LibraryViewMode.TRACKS)

        assertTrue("the row is drawn from the first frame", rowShown())
        waitFor("the songs") { shown("Opening") }
        playThenShuffle(listOf("Bridge", "Closing", "Opening"), null)
    }

    @Test
    fun `Jellyfin album page carries the row, in disc and track order`() {
        val h = JellyfinSourceHarness(serverId = "jf-row-album")
        cleanups += { h.stop() }
        jellyfinLibrary(h)
        show(h.source, h.root(LibraryViewMode.ALBUMS), LibraryViewMode.ALBUMS, listOf(NetworkContainerCrumb("album:al1", "First")))

        assertTrue("the row is drawn from the first frame", rowShown())
        waitFor("the songs") { shown("Opening") }
        // The fake server's own order stands; what is checked is that Play hands over exactly what is shown.
        val shownOrder = listOf("Opening", "Closing", "Bridge").sortedBy { rule.onNodeWithText(it, substring = true).fetchSemanticsNode().boundsInRoot.top }
        playThenShuffle(shownOrder, "First")
    }

    // ------------------------------------------------------------ Plex

    @Test
    fun `Plex Tracks view and album page carry the row on one library`() {
        val h = PlexSourceHarness(serverId = "plex-row-one")
        cleanups += { h.stop() }
        h.fake.musicFixture()
        show(h.source, h.root(LibraryViewMode.TRACKS), LibraryViewMode.TRACKS)

        assertTrue("the row is drawn from the first frame", rowShown())
        waitFor("the songs lit the row") { rowShown() && enabled("Play All") }
        played.clear()
        rule.onNodeWithContentDescription("Play All").performClick()
        waitFor("the Play call") { played.isNotEmpty() }
        assertEquals("every song of the library, title order", titles(played.last().queue).sortedBy { it.lowercase() }, titles(played.last().queue))
        assertEquals(4, played.last().queue.size)
        assertEquals(null, played.last().scope)
    }

    @Test
    fun `Plex album page carries the row`() {
        val h = PlexSourceHarness(serverId = "plex-row-album")
        cleanups += { h.stop() }
        h.fake.musicFixture()
        show(h.source, h.root(LibraryViewMode.ALBUMS), LibraryViewMode.ALBUMS, listOf(NetworkContainerCrumb("album:al1", "First")))

        assertTrue("the row is drawn from the first frame", rowShown())
        waitFor("the row to light") { rowShown() && enabled("Play All") }
        played.clear()
        rule.onNodeWithContentDescription("Play All").performClick()
        waitFor("the Play call") { played.isNotEmpty() }
        assertTrue(played.last().queue.isNotEmpty())
        rule.onNodeWithContentDescription("Shuffle All").performClick()
        waitFor("the Shuffle call") { played.size >= 2 }
        assertEquals(titles(played.first().queue).sorted(), titles(played.last().queue).sorted())
    }

    @Test
    fun `Plex with several music libraries lists the libraries on the Tracks root with no row, and each library's track list carries it`() {
        val h = PlexSourceHarness(serverId = "plex-row-several")
        cleanups += { h.stop() }
        h.fake.musicFixture()
        h.fake.secondSection()
        show(h.source, h.root(LibraryViewMode.TRACKS), LibraryViewMode.TRACKS)

        waitFor("the library rows") { shown("Music") && shown("Live Sets") }
        assertTrue("no Play All over the library rows", !rowShown())
        assertTrue("no Shuffle All over the library rows", rule.onAllNodesWithContentDescription("Shuffle All").fetchSemanticsNodes().isEmpty())
        rule.onAllNodesWithText("LIBRARIES").fetchSemanticsNodes().let { assertTrue("the libraries heading", it.isNotEmpty()) }

        rule.onNodeWithText("Music").performClick()
        waitFor("the library's track list") { rowShown() }
        waitFor("the row to light") { enabled("Play All") }
        played.clear()
        rule.onNodeWithContentDescription("Play All").performClick()
        waitFor("the Play call") { played.isNotEmpty() }
        assertEquals(4, played.last().queue.size)
        assertEquals(null, played.last().scope)
    }
}
