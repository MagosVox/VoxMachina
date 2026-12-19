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

import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.printToString
import com.voxmachinaaudio.player.data.LibraryViewMode
import com.voxmachinaaudio.player.network.credential.CredentialProviderRegistry
import com.voxmachinaaudio.player.network.jellyfin.JellyfinLibraryServer.Song as JfSong
import com.voxmachinaaudio.player.network.jellyfin.JellyfinSourceHarness
import com.voxmachinaaudio.player.network.library.LibrarySource
import com.voxmachinaaudio.player.network.library.NetworkTrack
import com.voxmachinaaudio.player.network.plex.PlexLibraryServer.Song as PxSong
import com.voxmachinaaudio.player.network.plex.PlexSourceHarness
import com.voxmachinaaudio.player.network.subsonic.SubsonicApiClient
import com.voxmachinaaudio.player.network.subsonic.SubsonicAuthScheme
import com.voxmachinaaudio.player.network.subsonic.SubsonicCredentialProvider
import com.voxmachinaaudio.player.network.subsonic.SubsonicLibrarySource
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * A playlist may hold one song twice, as two entries with one track id. The real screen opens such a
 * playlist on each lane: both rows are on screen, and tapping one plays the whole list in order.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], qualifiers = "w360dp-h2400dp")
class ContentDirectoryBrowseScreenRepeatedSongWireTest {

    @get:Rule
    val rule = createComposeRule()

    private val cleanups = mutableListOf<() -> Unit>()

    @After
    fun tearDown() = cleanups.reversed().forEach { it() }

    private fun show(source: LibrarySource, container: String = "0", onTap: (NetworkTrack, List<NetworkTrack>, Int, String?) -> Unit = { _, _, _, _ -> }) {
        rule.setContent {
            ContentDirectoryBrowseScreen(
                source = source,
                rootContainerId = container,
                onBack = {},
                onNetworkTrackTap = onTap,
                initialViewMode = LibraryViewMode.ALBUMS,
                heldViewMode = null,
                onViewHeld = {},
                onViewChosen = {},
            )
        }
        rule.waitForIdle()
        waitFor("the playlists row") { count("Server Playlists") > 0 }
        rule.onNodeWithText("Server Playlists").performClick()
        waitFor("the playlist") { count("Evening") > 0 }
        rule.onNodeWithText("Evening", substring = true).performClick()
    }

    private fun waitFor(what: String, seconds: Long = 25, done: () -> Boolean) {
        val deadline = System.nanoTime() + seconds * 1_000_000_000L
        while (!done() && System.nanoTime() < deadline) {
            rule.waitForIdle()
            Thread.sleep(20)
        }
        rule.waitForIdle()
        assertTrue("timed out waiting for $what: ${if (done()) "" else rule.onRoot().printToString(maxDepth = 12).lines().filter { it.contains("Text =") || it.contains("ContentDescription") }.joinToString(" ; ").take(2500)}", done())
    }

    private fun count(text: String) = rule.onAllNodesWithText(text, substring = true).fetchSemanticsNodes().size

    /** Both Alpha rows and the Beta row are up, and a tap on the second Alpha row plays the list in entry order, starting at that row's position. */
    private fun assertBothRowsAndPlayable(tapped: List<Pair<String, List<String>>>) {
        waitFor("the three rows") { count("Alpha Chant") == 2 && count("Beta Chant") == 1 }
        rule.onAllNodesWithText("Alpha Chant", substring = true).assertCountEquals(2)
        rule.onAllNodesWithText("Alpha Chant", substring = true)[1].performClickCompat()
        waitFor("the tap to play") { tapped.isNotEmpty() }
        assertEquals(listOf("Alpha Chant", "Beta Chant", "Alpha Chant"), tapped.single().second)
        assertEquals("the second Alpha row starts the queue at its own position, not at the first equal copy", "Alpha Chant@2", tapped.single().first)
    }

    private fun androidx.compose.ui.test.SemanticsNodeInteraction.performClickCompat() = performClick()

    @Test
    fun `a Jellyfin playlist holding one song twice shows both rows and plays them in order`() {
        val h = JellyfinSourceHarness(serverId = "jf-repeat")
        cleanups += { h.stop() }
        h.fake.playlists = listOf("p1" to "Evening")
        h.fake.playlistSongs = mapOf(
            "p1" to listOf(
                JfSong("A", "Alpha Chant", albumId = "al1", track = 1, disc = 1),
                JfSong("B", "Beta Chant", albumId = "al1", track = 2, disc = 1),
                JfSong("A", "Alpha Chant", albumId = "al1", track = 1, disc = 1),
            ),
        )
        val tapped = mutableListOf<Pair<String, List<String>>>()
        show(h.source) { t, all, at, _ -> tapped += "${t.title}@$at" to all.map { it.title } }
        assertBothRowsAndPlayable(tapped)
    }

    @Test
    fun `a Plex playlist holding one song twice shows both rows and plays them in order`() {
        val h = PlexSourceHarness(serverId = "px-repeat")
        cleanups += { h.stop() }
        h.fake.playlists = listOf("p1" to "Evening")
        h.fake.playlistSongs = mapOf(
            "p1" to listOf(
                PxSong("A", "Alpha Chant"),
                PxSong("B", "Beta Chant"),
                PxSong("A", "Alpha Chant"),
            ),
        )
        val tapped = mutableListOf<Pair<String, List<String>>>()
        show(h.source, h.root(LibraryViewMode.ALBUMS)) { t, all, at, _ -> tapped += "${t.title}@$at" to all.map { it.title } }
        assertBothRowsAndPlayable(tapped)
    }

    @Test
    fun `a Subsonic playlist holding one song twice shows both rows and plays them in order`() {
        val server = MockWebServer()
        val requests = java.util.concurrent.CopyOnWriteArrayList<RecordedRequest>()
        fun song(id: String, title: String) =
            """{"id":"$id","title":"$title","album":"Chants","artist":"Choir","suffix":"flac","contentType":"audio/flac","duration":60,"size":1000}"""
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                requests += request
                val path = request.path.orEmpty()
                val body = if (path.contains("getPlaylists.view")) {
                    """"playlists":{"playlist":[{"id":"p1","name":"Evening","songCount":3}]}"""
                } else if (path.contains("getPlaylist.view")) {
                    """"playlist":{"id":"p1","name":"Evening","songCount":3,"entry":[${song("A", "Alpha Chant")},${song("B", "Beta Chant")},${song("A", "Alpha Chant")}]}"""
                } else {
                    """"x":{}"""
                }
                return MockResponse().setBody("""{"subsonic-response":{"status":"ok","version":"1.16.1",$body}}""")
            }
        }
        server.start()
        val host = server.url("/").toString().removeSuffix("/")
        CredentialProviderRegistry.register("sub-repeat", SubsonicCredentialProvider("archmagos", "secret", SubsonicAuthScheme.TokenSalt, host))
        cleanups += { CredentialProviderRegistry.resetForTest(); server.shutdown() }
        val source = SubsonicLibrarySource(SubsonicApiClient(host, OkHttpClient()), "sub-repeat", "Sub")
        val tapped = mutableListOf<Pair<String, List<String>>>()
        show(source, "0") { t, all, at, _ -> tapped += "${t.title}@$at" to all.map { it.title } }
        assertBothRowsAndPlayable(tapped)
    }
}
