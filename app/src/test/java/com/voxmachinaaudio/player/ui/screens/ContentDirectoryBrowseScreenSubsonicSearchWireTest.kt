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
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import com.voxmachinaaudio.player.data.LibraryViewMode
import com.voxmachinaaudio.player.network.credential.CredentialProviderRegistry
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
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * The real server-browse screen over the real Subsonic source and a scripted server, searching
 * from each view: a song, artist or album-artist search shows the running count while it gathers,
 * then the whole result in title order with the sort chip; an album search shows its rows as they
 * arrive and settles into title order with the chip; a search the server repeats ends partial,
 * shows its banner and the gathered rows in the default order, and offers no sort chip.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], qualifiers = "w360dp-h2400dp")
class ContentDirectoryBrowseScreenSubsonicSearchWireTest {

    @get:Rule
    val rule = createComposeRule()

    private lateinit var server: MockWebServer
    private val serverId = "subsonic-search-wire"
    private val gate = CountDownLatch(1)
    private val gateReached = CountDownLatch(1)

    /** The search3 body for a kind at an offset; set per test. */
    @Volatile private var searchBody: (kind: String, offset: Int) -> String = { _, _ -> "" }

    /** The offset of the kind whose answer waits for [gate]. */
    @Volatile private var held: Pair<String, Int>? = null

    @Before
    fun setUp() {
        server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                if (path.contains("download.view")) {
                    return MockResponse().setHeader("Content-Type", "audio/flac").setBody("bytes")
                }
                if (!path.contains("search3.view")) {
                    return ok(""""albumList2":{"album":[]}""")
                }
                val url = request.requestUrl!!
                val query = url.queryParameter("query").orEmpty()
                val kind = when {
                    (url.queryParameter("songCount")?.toIntOrNull() ?: 0) > 0 -> "song"
                    (url.queryParameter("albumCount")?.toIntOrNull() ?: 0) > 0 -> "album"
                    else -> "artist"
                }
                if (query.isEmpty()) return ok(""""searchResult3":{}""")
                val offset = url.queryParameter("${kind}Offset")?.toIntOrNull() ?: 0
                if (held == kind to offset) {
                    gateReached.countDown()
                    gate.await(60, TimeUnit.SECONDS)
                }
                return ok(""""searchResult3":{${searchBody(kind, offset)}}""")
            }
        }
        server.start()
        val host = server.url("/").toString().removeSuffix("/")
        CredentialProviderRegistry.register(
            serverId,
            SubsonicCredentialProvider("archmagos", "secret", SubsonicAuthScheme.TokenSalt, host),
        )
    }

    @After
    fun tearDown() {
        gate.countDown()
        CredentialProviderRegistry.resetForTest()
        server.shutdown()
    }

    private fun ok(body: String) = MockResponse().setBody("""{"subsonic-response":{"status":"ok","version":"1.16.1",$body}}""")

    private fun song(id: String, title: String) =
        """{"id":"$id","title":"$title","album":"Litanies","artist":"Mechanicum","duration":60,"suffix":"flac","contentType":"audio/flac"}"""

    private fun songs(items: List<Pair<String, String>>) = """"song":[${items.joinToString(",") { song(it.first, it.second) }}]"""

    private fun album(id: String, name: String) = """{"id":"$id","name":"$name","artist":"Mechanicum","songCount":3,"duration":100}"""

    private fun artist(id: String, name: String) = """{"id":"$id","name":"$name","albumCount":1}"""

    private fun show(view: LibraryViewMode, root: String) {
        val host = server.url("/").toString().removeSuffix("/")
        val source = SubsonicLibrarySource(SubsonicApiClient(host, OkHttpClient()), serverId, "Wire Server")
        rule.setContent {
            ContentDirectoryBrowseScreen(
                source = source,
                rootContainerId = root,
                onBack = {},
                onNetworkTrackTap = { _, _, _, _ -> },
                initialViewMode = view,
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

    private fun topOf(text: String) = rule.onNodeWithText(text, substring = true).fetchSemanticsNode().boundsInRoot.top

    private fun sortChipShown() = rule.onAllNodesWithContentDescription("Sort options").fetchSemanticsNodes().isNotEmpty()

    @Test
    fun `a song search counts while it gathers, then lists the whole result in title order with the sort chip`() {
        val firstPage = listOf("s1" to "Zeta psalm", "s2" to "Alpha psalm", "s3" to "Mu psalm")
        val secondPage = listOf("s4" to "Beta psalm", "s5" to "Omega psalm")
        searchBody = { kind, offset ->
            if (kind != "song") "" else when (offset) {
                0 -> songs(firstPage)
                3 -> songs(secondPage)
                else -> ""
            }
        }
        held = "song" to 3
        show(LibraryViewMode.TRACKS, "tracks")

        submit("psalm")
        waitFor("the second page to be asked") { gateReached.count == 0L }
        waitFor("the count of the first page") { shown("Gathering tracks: 3") }
        for (t in firstPage + secondPage) rule.onAllNodesWithText(t.second, substring = true).assertCountEquals(0)
        assertTrue("no sort chip while gathering", !sortChipShown())

        gate.countDown()
        waitFor("the whole list") { (firstPage + secondPage).all { shown(it.second) } }
        rule.onAllNodesWithText("Gathering tracks", substring = true).assertCountEquals(0)
        val expected = listOf("Alpha psalm", "Beta psalm", "Mu psalm", "Omega psalm", "Zeta psalm")
        assertTrue("title order: ${expected.map { topOf(it) }}", expected.map { topOf(it) }.zipWithNext().all { (a, b) -> a < b })
        assertTrue("the sort chip is offered on a whole result", sortChipShown())
    }

    @Test
    fun `an Album Artists search counts while it gathers, then lists the artists in name order`() {
        val firstPage = listOf("a1" to "Zeta Choir", "a2" to "Alpha Choir")
        val secondPage = listOf("a3" to "Mu Choir")
        searchBody = { kind, offset ->
            if (kind != "artist") "" else when (offset) {
                0 -> """"artist":[${firstPage.joinToString(",") { artist(it.first, it.second) }}]"""
                2 -> """"artist":[${secondPage.joinToString(",") { artist(it.first, it.second) }}]"""
                else -> ""
            }
        }
        held = "artist" to 2
        show(LibraryViewMode.ALBUM_ARTISTS, "artists")

        submit("choir")
        waitFor("the second page to be asked") { gateReached.count == 0L }
        waitFor("the count of the first page") { shown("Gathering artists: 2") }
        assertTrue("no sort chip while gathering", !sortChipShown())

        gate.countDown()
        waitFor("the whole list") { (firstPage + secondPage).all { shown(it.second) } }
        rule.onAllNodesWithText("Gathering artists", substring = true).assertCountEquals(0)
        val expected = listOf("Alpha Choir", "Mu Choir", "Zeta Choir")
        assertTrue("name order: ${expected.map { topOf(it) }}", expected.map { topOf(it) }.zipWithNext().all { (a, b) -> a < b })
        // Bare artist rows carry only a name, so Title is the one key and the chip stays hidden, as on Jellyfin and Plex.
        assertTrue("no sort chip over bare artist rows", !sortChipShown())
    }

    @Test
    fun `an album search shows its rows as they arrive, then settles into title order with the sort chip`() {
        val firstPage = listOf("al1" to "Zeta Psalms", "al2" to "Mu Psalms")
        val secondPage = listOf("al3" to "Alpha Psalms")
        searchBody = { kind, offset ->
            if (kind != "album") "" else when (offset) {
                0 -> """"album":[${firstPage.joinToString(",") { album(it.first, it.second) }}]"""
                2 -> """"album":[${secondPage.joinToString(",") { album(it.first, it.second) }}]"""
                else -> ""
            }
        }
        held = "album" to 2
        show(LibraryViewMode.ALBUMS, "0")

        submit("psalm")
        waitFor("the first page of rows") { shown("Zeta Psalms") && shown("Mu Psalms") }
        waitFor("the second page to be asked") { gateReached.count == 0L }
        rule.onAllNodesWithText("Gathering", substring = true).assertCountEquals(0)
        rule.onAllNodesWithText("Alpha Psalms", substring = true).assertCountEquals(0)
        assertTrue("arrival order while loading", topOf("Zeta Psalms") < topOf("Mu Psalms"))

        gate.countDown()
        waitFor("the last row") { shown("Alpha Psalms") }
        waitFor("the settled order") { topOf("Alpha Psalms") < topOf("Mu Psalms") && topOf("Mu Psalms") < topOf("Zeta Psalms") }
        assertTrue("the sort chip is offered on a whole result", sortChipShown())
    }

    @Test
    fun `a song search the server repeats ends partial, shows its banner and the gathered rows in the default order, with no sort chip`() {
        val page = listOf("s1" to "Zeta psalm", "s2" to "Alpha psalm")
        searchBody = { kind, _ -> if (kind == "song") songs(page) else "" }
        show(LibraryViewMode.TRACKS, "tracks")

        submit("psalm")
        waitFor("the banner") { shown("The server sent the same results twice; the results gathered so far are shown.") }
        waitFor("the rows") { shown("Zeta psalm") && shown("Alpha psalm") }
        rule.waitForIdle()

        assertTrue("the gathered default order (title)", topOf("Alpha psalm") < topOf("Zeta psalm"))
        assertTrue("a partial result offers no user sort", !sortChipShown())
        rule.onAllNodesWithText("Gathering tracks", substring = true).assertCountEquals(0)
    }
}
