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

import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import com.voxmachinaaudio.player.data.LibraryViewMode
import com.voxmachinaaudio.player.data.db.FakeServerEndpointDossierDao
import com.voxmachinaaudio.player.network.credential.CredentialProviderRegistry
import com.voxmachinaaudio.player.network.subsonic.PagedSongsServer
import com.voxmachinaaudio.player.network.subsonic.SubsonicApiClient
import com.voxmachinaaudio.player.network.subsonic.SubsonicAuthScheme
import com.voxmachinaaudio.player.network.subsonic.SubsonicCredentialProvider
import com.voxmachinaaudio.player.network.subsonic.SubsonicLibrarySource
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * The real server-browse screen over the real Subsonic source and a mock server, from choosing
 * Tracks to the list: the paging probe on the wire, the sweep at offsets 0, 500, ..., the running
 * count while the sweep is held mid-way, and the whole list in title order on completion; and
 * the paths where the server cannot page or its check does not answer.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class ContentDirectoryBrowseScreenTracksWireTest {

    @get:Rule
    val rule = createComposeRule()

    private val serverId = "tracks-wire-server"
    private val pagedClass = "subsonic-search3-paged"
    private lateinit var songs: PagedSongsServer
    private val dao = FakeServerEndpointDossierDao()

    @After
    fun tearDown() {
        CredentialProviderRegistry.resetForTest()
        songs.stop()
    }

    private fun startServer(total: Int, descending: Boolean = true): String {
        songs = PagedSongsServer(total, titleOf = { if (descending) "Song %05d".format(total - 1 - it) else "Song %05d".format(it) })
        val host = songs.start()
        CredentialProviderRegistry.register(
            serverId,
            SubsonicCredentialProvider("archmagos", "secret", SubsonicAuthScheme.TokenSalt, host),
        )
        return host
    }

    private fun newSource(host: String) =
        SubsonicLibrarySource(SubsonicApiClient(host, OkHttpClient()), serverId, "Wire Server", dossierDao = dao)

    private fun showTracks(source: SubsonicLibrarySource) {
        rule.setContent { TracksScreen(source) }
        rule.waitForIdle()
    }

    @androidx.compose.runtime.Composable
    private fun TracksScreen(source: SubsonicLibrarySource) {
        ContentDirectoryBrowseScreen(
            source = source,
            rootContainerId = "tracks",
            onBack = {},
            onNetworkTrackTap = { _, _, _, _ -> },
            initialViewMode = LibraryViewMode.TRACKS,
            heldViewMode = null,
            onViewHeld = {},
            onViewChosen = {},
        )
    }

    private fun top(text: String) = rule.onNodeWithText(text).assertIsDisplayed().fetchSemanticsNode().boundsInRoot.top

    @Test
    fun `choosing Tracks probes, sweeps by offset, counts while gathering, then lists every song in title order`() {
        val host = startServer(total = 1_203)
        songs.gatedOffset = 500
        showTracks(newSource(host))

        // The sweep reaches its second page and is held there.
        // The condition does not read the screen, so the main looper is idled by hand between polls.
        val deadline = System.nanoTime() + 25_000_000_000L
        while (songs.gateReached.count > 0L && System.nanoTime() < deadline) {
            rule.waitForIdle()
            Thread.sleep(20)
        }
        assertEquals("the sweep reached its second page; wire: ${songs.requests.map { it.path!!.substringAfter("/rest/").take(60) }}", 0L, songs.gateReached.count)
        rule.waitForIdle()
        with(songs) {
            assertEquals("probe: two songs from 0, then one from 1", listOf(2 to 0, 1 to 1), probeRequests().map { it.songCount() to it.songOffset() })
            assertEquals(listOf(0, 500), sweepRequests().map { it.songOffset() })
        }
        assertEquals(true, runBlocking { dao.byKey(serverId, pagedClass) }!!.rangeSupported)
        rule.waitUntil(5_000) { rule.onAllNodesWithText("Gathering tracks: 500").fetchSemanticsNodes().isNotEmpty() }
        rule.onNodeWithText("Gathering tracks: 500").assertIsDisplayed()
        rule.onAllNodesWithText("Song 00000").assertCountEquals(0)

        songs.releaseGate()
        rule.waitUntil(30_000) { rule.onAllNodesWithText("Song 00000").fetchSemanticsNodes().isNotEmpty() }

        with(songs) { assertEquals(listOf(0, 500, 1000, 1203), sweepRequests().map { it.songOffset() }) }
        rule.onAllNodesWithText("Gathering tracks", substring = true).assertCountEquals(0)
        // The server answered in descending title order; the list is ascending.
        rule.onNodeWithText("Song 00000").assertIsDisplayed()
        rule.onAllNodesWithText("Song 01202").assertCountEquals(0)
        assertEquals("one download probe for the whole sweep", 1, songs.downloadRequests().size)
        rule.onAllNodesWithText("On this server, songs are found by search.").assertCountEquals(0)
    }

    @Test
    fun `an unheld sweep of 1203 songs reaches the whole list in title order`() {
        val host = startServer(total = 1_203)
        showTracks(newSource(host))

        rule.waitUntil(30_000) { rule.onAllNodesWithText("Song 00000").fetchSemanticsNodes().isNotEmpty() }

        with(songs) { assertEquals(listOf(0, 500, 1000, 1203), sweepRequests().map { it.songOffset() }) }
        rule.onNodeWithText("Song 00000").assertIsDisplayed()
        rule.onAllNodesWithText("Song 01202").assertCountEquals(0)
    }

    @Test
    fun `a server that cannot page lists the playlists row and the search-only line and is never swept`() {
        val host = startServer(total = 50)
        songs.honorsOffsets = false
        showTracks(newSource(host))

        rule.waitUntil(15_000) {
            rule.onAllNodesWithText("On this server, songs are found by search.").fetchSemanticsNodes().isNotEmpty()
        }

        assertEquals(false, runBlocking { dao.byKey(serverId, pagedClass) }!!.rangeSupported)
        assertTrue(songs.sweepRequests().isEmpty())
        rule.onNodeWithText("Server Playlists").assertIsDisplayed()
        rule.onAllNodesWithText("Gathering tracks", substring = true).assertCountEquals(0)
    }

    @Test
    fun `a probe fault writes no row, shows the unanswered-check banner, and the next entry probes again and sweeps`() {
        val host = startServer(total = 40, descending = false)
        songs.probeFault = PagedSongsServer.ProbeFault.HTTP_500_FIRST
        var generation by mutableStateOf(0)
        val first = newSource(host)
        val second = newSource(host)
        rule.setContent { key(generation) { TracksScreen(if (generation == 0) first else second) } }

        val banner = "This server did not answer; songs are found by search for now."
        rule.waitUntil(15_000) { rule.onAllNodesWithText(banner).fetchSemanticsNodes().isNotEmpty() }
        assertNull("a fault records nothing", runBlocking { dao.byKey(serverId, pagedClass) })
        assertTrue(songs.sweepRequests().isEmpty())
        rule.onNodeWithText("Server Playlists").assertIsDisplayed()
        rule.onAllNodesWithText("On this server, songs are found by search.").assertCountEquals(0)

        songs.probeFault = PagedSongsServer.ProbeFault.NONE
        songs.requests.clear()
        rule.runOnIdle { generation = 1 }
        rule.waitUntil(15_000) { rule.onAllNodesWithText("Song 00000").fetchSemanticsNodes().isNotEmpty() }

        assertEquals("the next entry probes again", 2, songs.probeRequests().size)
        assertEquals(true, runBlocking { dao.byKey(serverId, pagedClass) }!!.rangeSupported)
        assertEquals(listOf(0, 40), songs.sweepRequests().map { with(songs) { it.songOffset() } })
        rule.onAllNodesWithText(banner).assertCountEquals(0)
    }

    @Test
    fun `a credential rejection during the check reaches the auth screen and writes no row`() {
        val host = startServer(total = 40)
        songs.probeFault = PagedSongsServer.ProbeFault.AUTH_REJECTED_FIRST
        showTracks(newSource(host))

        rule.waitUntil(15_000) {
            rule.onAllNodesWithText("This server requires credentials", substring = true).fetchSemanticsNodes().isNotEmpty()
        }

        assertNull(runBlocking { dao.byKey(serverId, pagedClass) })
        assertTrue(songs.sweepRequests().isEmpty())
    }

    @Test
    fun `an empty library leaves no row and ends on the search-only line with no tracks`() {
        val host = startServer(total = 0)
        showTracks(newSource(host))

        rule.waitUntil(15_000) {
            rule.onAllNodesWithText("On this server, songs are found by search.").fetchSemanticsNodes().isNotEmpty()
        }

        assertNull(runBlocking { dao.byKey(serverId, pagedClass) })
        assertTrue(songs.sweepRequests().isEmpty())
        rule.onAllNodesWithText("Gathering tracks", substring = true).assertCountEquals(0)
    }
}
