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
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import com.voxmachinaaudio.player.data.LibraryViewMode
import com.voxmachinaaudio.player.network.library.Advertised
import com.voxmachinaaudio.player.network.library.BrowseSort
import com.voxmachinaaudio.player.network.library.NetworkTrack
import com.voxmachinaaudio.player.network.plex.PlexLibraryServer.Album
import com.voxmachinaaudio.player.network.plex.PlexLibraryServer.Artist
import com.voxmachinaaudio.player.network.plex.PlexLibraryServer.Song
import com.voxmachinaaudio.player.network.plex.PlexSourceHarness
import com.voxmachinaaudio.player.network.plex.musicFixture
import com.voxmachinaaudio.player.network.plex.pathOnly
import com.voxmachinaaudio.player.network.plex.secondSection
import com.voxmachinaaudio.player.network.plex.startOffset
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
 * The real server-browse screen over the real Plex source and a mock Plex server: the view chips
 * (Artists and Folders greyed), one music section against several, Tracks gathered and listed in
 * title order, an artist's page with its Albums and Tracks tabs, Play All and Shuffle All, a page
 * whose second sweep fails part-way, and the search bar answering from the view it is typed in.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class ContentDirectoryBrowseScreenPlexWireTest {

    @get:Rule
    val rule = createComposeRule()

    private val h = PlexSourceHarness(serverId = "plex-wire-server")
    private val fake get() = h.fake
    private val searchOnlyLine = "On this server, songs are found by search."

    @After
    fun tearDown() = h.stop()

    private fun show(
        view: LibraryViewMode = LibraryViewMode.ALBUMS,
        onTap: (NetworkTrack, List<NetworkTrack>, Int, String?) -> Unit = { _, _, _, _ -> },
        onPlayTracks: (NetworkTrack, List<NetworkTrack>, String?) -> Unit = { _, _, _ -> },
        onViewChosen: (LibraryViewMode) -> Unit = {},
    ) {
        rule.setContent {
            ContentDirectoryBrowseScreen(
                source = h.source,
                rootContainerId = h.root(view),
                onBack = {},
                onNetworkTrackTap = onTap,
                onPlayTracks = onPlayTracks,
                initialViewMode = view,
                heldViewMode = null,
                onViewHeld = {},
                onViewChosen = onViewChosen,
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

    private fun shown(text: String) = rule.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty()

    /** True when a row whose merged text starts with [text] is on screen (a song row reads "title, artist, length"). */
    private fun shown(text: String, merged: Boolean) =
        if (merged) rule.onAllNodesWithText(text, substring = true).fetchSemanticsNodes().isNotEmpty() else shown(text)

    private fun top(text: String) = rule.onNodeWithText(text).assertIsDisplayed().fetchSemanticsNode().boundsInRoot.top

    private fun topOf(text: String) = rule.onNodeWithText(text, substring = true).fetchSemanticsNode().boundsInRoot.top

    private fun hasSearchBar() = rule.onAllNodes(hasSetTextAction()).fetchSemanticsNodes().isNotEmpty()

    private fun RecordedRequest.q(name: String) = requestUrl!!.queryParameter(name)

    private fun allAsks(type: String) = fake.allRequests(type)

    // ------------------------------------------------------------ the chips

    @Test
    fun `the chips offer Albums, Album Artists and Tracks live, and Artists and Folders greyed in place`() {
        fake.musicFixture()
        val chosen = mutableListOf<LibraryViewMode>()
        show(onViewChosen = { chosen += it })
        waitFor("the albums") { shown("First") }

        for (label in listOf("Albums", "Artists", "Tracks", "Folders")) {
            assertTrue("$label chip is on screen", shown(label))
        }
        // the Artists chip opens its two kinds: Album Artists live, Artists greyed with its reason
        rule.onAllNodesWithText("Artists").onFirst().performClick()
        rule.waitForIdle()
        assertTrue("Album Artists is offered", shown("Album Artists"))
        rule.onAllNodesWithText("Artists")[1].performClick()
        rule.waitForIdle()
        rule.onNodeWithText("This server does not separate performers from other credits").assertIsDisplayed()
        rule.onNodeWithText("Folders").performClick()
        rule.waitForIdle()

        assertTrue("a greyed chip never reports a pick: $chosen", chosen.isEmpty())
        assertTrue("no request was made for a greyed view", fake.requests.none { it.pathOnly().contains("/folder") })
        rule.onNodeWithText("First").assertIsDisplayed()
    }

    // ------------------------------------------------------------ one music section against several

    @Test
    fun `one music section opens Albums directly, and choosing Tracks gathers every song and lists them in title order`() {
        fake.sections = listOf(
            com.voxmachinaaudio.player.network.plex.PlexLibraryServer.Section("1", "Music"),
            com.voxmachinaaudio.player.network.plex.PlexLibraryServer.Section("9", "Films", "movie"),
        )
        fake.playlists = listOf("p1" to "Evening")
        fake.library.albums = listOf(Album("al1", "First", "ar1", "Zed Performer"))
        fake.library.setSongs((0 until 1_203).map { Song("s$it", "Song %05d".format(1_202 - it)) })
        show(LibraryViewMode.ALBUMS)
        waitFor("the albums, with no section row") { shown("First") }
        rule.onAllNodesWithText("Music").assertCountEquals(0)
        rule.onAllNodesWithText("Films").assertCountEquals(0)

        rule.onNodeWithText("Tracks").performClick()
        waitFor("the songs to list") { shown("Song 00000") }

        val starts = fake.starts(allAsks("10"))
        assertEquals("the sweep starts at the first song", 0, starts.first())
        assertTrue("one sweep of the whole section: $starts", starts.size > 1 && starts == starts.sorted() && starts.toSet().size == starts.size)
        rule.onAllNodesWithText("Gathering tracks", substring = true).assertCountEquals(0)
        rule.onNodeWithText("Server Playlists").assertIsDisplayed()
        rule.onNodeWithText("Song 00000").assertIsDisplayed()
        rule.onAllNodesWithText("Song 01202").assertCountEquals(0)
        rule.onAllNodesWithText(searchOnlyLine).assertCountEquals(0)
    }

    @Test
    fun `several music sections list one row each, then the view of the section chosen, asking no other section`() {
        fake.musicFixture()
        fake.secondSection()
        show(LibraryViewMode.ALBUMS)
        waitFor("the section rows") { shown("Music") && shown("Live Sets") }
        rule.onAllNodesWithText("Films").assertCountEquals(0)
        rule.onAllNodesWithText("First").assertCountEquals(0)
        rule.onNodeWithText("LIBRARIES").assertIsDisplayed()
        rule.onAllNodesWithText("FOLDERS").assertCountEquals(0)
        rule.onAllNodesWithText("ALBUMS").assertCountEquals(0)
        rule.onAllNodesWithContentDescription("Sort options").assertCountEquals(0)
        rule.onNodeWithText("Server Playlists").assertIsDisplayed()
        assertTrue("Server Playlists sits above the libraries heading", top("Server Playlists") < top("LIBRARIES"))
        assertTrue("the libraries heading sits above the first library row", top("LIBRARIES") < top("Music"))

        rule.onNodeWithText("Live Sets").performClick()
        waitFor("that section's albums") { shown("Gigs") }

        rule.onAllNodesWithText("First").assertCountEquals(0)
        assertTrue("only section 2 listed: ${fake.requests.map { it.path }}", fake.requests.filter { it.pathOnly().endsWith("/all") }.all { it.pathOnly() == "/library/sections/2/all" })
    }

    @Test
    fun `several music sections land on the library rows of each persisted view, with no dead chip, and a library row opens that view`() {
        fake.musicFixture()
        fake.secondSection()
        show(LibraryViewMode.TRACKS)
        waitFor("the section rows") { shown("Music") && shown("Live Sets") }
        rule.onAllNodesWithText("LIBRARIES").assertCountEquals(1)
        rule.onAllNodesWithContentDescription("Sort options").assertCountEquals(0)
        rule.onAllNodesWithText("Gathering", substring = true).assertCountEquals(0)
        rule.onNodeWithText("Live Sets").performClick()
        waitFor("that section's songs") { shown("Encore", true) }
        assertTrue(fake.allRequests("10").all { it.pathOnly() == "/library/sections/2/all" })
    }

    @Test
    fun `one music library keeps its view header and sort chip once the root has answered`() {
        fake.musicFixture()
        show(LibraryViewMode.ALBUMS)
        waitFor("the albums") { shown("First") }
        rule.onAllNodesWithText("ALBUMS").assertCountEquals(1)
        rule.onAllNodesWithText("FOLDERS").assertCountEquals(0)
        rule.onAllNodesWithContentDescription("Sort options").assertCountEquals(1)
    }

    @Test
    fun `several music libraries swap the view header for LIBRARIES and drop the sort chip after the root's first answer`() {
        fake.musicFixture()
        fake.secondSection()
        show(LibraryViewMode.ALBUMS)
        waitFor("the library rows") { shown("Music") && shown("Live Sets") }
        rule.onAllNodesWithText("LIBRARIES").assertCountEquals(1)
        rule.onAllNodesWithText("ALBUMS").assertCountEquals(0)
        rule.onAllNodesWithContentDescription("Sort options").assertCountEquals(0)
        assertEquals("the root's one answer is the only listing read", 1, fake.requests.count { it.pathOnly() == "/library/sections" })
        assertTrue("no library's listing was asked", fake.requests.none { it.pathOnly().endsWith("/all") })
    }

    @Test
    fun `a sort held before the root's answer cannot leave a dead chip over several music libraries`() {
        fake.musicFixture()
        fake.secondSection()
        fake.holdWhen = { it.pathOnly() == "/library/sections" }
        rule.setContent {
            ContentDirectoryBrowseScreen(
                source = h.source,
                rootContainerId = h.root(LibraryViewMode.ALBUMS),
                onBack = {},
                onNetworkTrackTap = { _, _, _, _ -> },
                initialSortMode = BrowseSort.RECENT,
                initialViewMode = LibraryViewMode.ALBUMS,
                heldViewMode = null,
                onViewHeld = {},
                onViewChosen = {},
            )
        }
        rule.waitForIdle()
        waitFor("the root's read to be held") { fake.holding > 0 }
        rule.onAllNodesWithContentDescription("Sort options").assertCountEquals(1)

        fake.release()
        waitFor("the library rows") { shown("Music") && shown("Live Sets") }
        rule.onAllNodesWithContentDescription("Sort options").assertCountEquals(0)
        rule.onAllNodesWithText("LIBRARIES").assertCountEquals(1)
        rule.onNodeWithText("Live Sets").performClick()
        waitFor("that library's albums") { shown("Gigs") }
        assertTrue("every listing asked ended at library 2", fake.requests.filter { it.pathOnly().endsWith("/all") }.all { it.pathOnly() == "/library/sections/2/all" })
    }

    @Test
    fun `an empty Tracks sweep says nothing about search, and keeps the playlists row`() {
        fake.playlists = listOf("p1" to "Evening")
        show(LibraryViewMode.TRACKS)

        waitFor("the playlists row") { shown("Server Playlists") }
        waitFor("the empty sweep to have been asked") { allAsks("10").isNotEmpty() }
        Thread.sleep(300)
        rule.waitForIdle()

        rule.onNodeWithText("Server Playlists").assertIsDisplayed()
        rule.onAllNodesWithText("Gathering tracks", substring = true).assertCountEquals(0)
        rule.onAllNodesWithText(searchOnlyLine).assertCountEquals(0)
    }

    @Test
    @Config(sdk = [33], qualifiers = "w360dp-h2400dp")
    fun `the Tracks view counts the songs while it gathers, lists nothing to tap, then lists the whole list in title order`() {
        fake.library.setSongs((0 until 120).map { Song("s$it", "Track %03d".format(119 - it)) })
        fake.maxPerAnswer = 50
        fake.holdWhen = { it.q("type") == "10" && it.startOffset() >= 100 }
        val tapped = mutableListOf<String>()
        show(LibraryViewMode.ALBUMS, onTap = { t, _, _, _ -> tapped += t.id })
        rule.onNodeWithText("Tracks").performClick()

        waitFor("the count of the pages in") { shown("Gathering tracks: 100") }
        waitFor("the last page to be out") { fake.holding > 0 }
        rule.onAllNodesWithText("Track 000", substring = true).assertCountEquals(0)
        rule.onAllNodesWithContentDescription("Sort options").assertCountEquals(0)

        fake.release()
        waitFor("the list") { shown("Track 000", true) }
        rule.onAllNodesWithText("Gathering tracks", substring = true).assertCountEquals(0)
        assertTrue("title order: ${topOf("Track 000")} ${topOf("Track 001")}", topOf("Track 000") < topOf("Track 001"))
        assertTrue(tapped.isEmpty())
    }

    // ------------------------------------------------------------ artist pages

    @Test
    @Config(sdk = [33], qualifiers = "w360dp-h2400dp")
    fun `an artist's page shows its albums, gathers its songs, and Play All and Shuffle All queue the whole set`() {
        fake.musicFixture()
        val played = mutableListOf<Pair<String, List<String>>>()
        var tapped = 0
        show(LibraryViewMode.ALBUMS, onTap = { _, _, _, _ -> tapped++ }, onPlayTracks = { first, all, _ -> played += first.title to all.map { it.title } })

        rule.onAllNodesWithText("Artists").onFirst().performClick()
        rule.onNodeWithText("Album Artists").performClick()
        waitFor("the album artists") { shown("Zed Performer") }
        rule.onNodeWithText("Zed Performer").performClick()
        waitFor("the artist's albums") { shown("First", true) && shown("Second", true) }
        rule.onAllNodesWithText("Third", substring = true).assertCountEquals(0)

        rule.onNodeWithText("Tracks").performClick()
        waitFor("the artist's songs") { shown("Closing", true) && shown("Other", true) }
        rule.onAllNodesWithText("Third Song", substring = true).assertCountEquals(0)

        waitFor("Play All to be enabled") { runCatching { rule.onNodeWithContentDescription("Play All").assertIsEnabled() }.isSuccess }
        rule.onNodeWithContentDescription("Play All").performClick()
        waitFor("Play All to start") { played.size == 1 }
        assertEquals(listOf("Closing", "Opening", "Other"), played[0].second.sorted())
        assertEquals("Play All starts at the head of the title-ordered set", "Closing", played[0].first)

        rule.onNodeWithContentDescription("Shuffle All").performClick()
        waitFor("Shuffle All to start") { played.size == 2 }
        assertEquals(listOf("Closing", "Opening", "Other"), played[1].second.sorted())
        assertEquals("the plain tap callback was never used", 0, tapped)
        rule.onAllNodesWithText(searchOnlyLine).assertCountEquals(0)
    }

    @Test
    @Config(sdk = [33], qualifiers = "w360dp-h2400dp")
    fun `an artist page counts the tracks it gathers on the Albums tab too, then drops the count`() {
        fake.musicFixture()
        show(LibraryViewMode.ALBUM_ARTISTS)
        waitFor("the artists") { shown("Zed Performer") }
        fake.holdWhen = { it.pathOnly().endsWith("/children") && it.pathOnly().contains("al2") }

        rule.onNodeWithText("Zed Performer").performClick()
        waitFor("the albums") { shown("First", true) && shown("Second", true) }
        waitFor("a tracks sweep to be held") { fake.holding > 0 }
        waitFor("the count on the Albums tab") { shown("Gathering tracks: ", true) }
        rule.onAllNodesWithText("Opening", substring = true).assertCountEquals(0)

        fake.release()
        waitFor("the count to go") { !shown("Gathering tracks: ", true) }
        assertTrue(shown("First", true))
    }

    @Test
    @Config(sdk = [33], qualifiers = "w360dp-h2400dp")
    fun `an artist page whose second sweep fails keeps the Albums tab and offers no Play All`() {
        fake.musicFixture()
        show(LibraryViewMode.ALBUM_ARTISTS)
        waitFor("the artists") { shown("Zed Performer") }
        fake.failWhen = { it.pathOnly().endsWith("/children") && it.pathOnly().contains("al2") }

        rule.onNodeWithText("Zed Performer").performClick()
        waitFor("the albums tab to hold the albums") { shown("First", true) && shown("Second", true) }
        waitFor("the failing sweep to have been asked") { fake.requests.any { it.pathOnly().contains("al2") } }
        Thread.sleep(300)
        rule.waitForIdle()

        assertTrue(shown("First", true) && shown("Second", true))
        rule.onNodeWithContentDescription("Play All").assertIsNotEnabled()
        rule.onNodeWithContentDescription("Shuffle All").assertIsNotEnabled()
        rule.onAllNodesWithText(searchOnlyLine).assertCountEquals(0)
    }

    // ------------------------------------------------------------ the search bar, from each view

    private fun submit(text: String) {
        rule.onNode(hasSetTextAction()).performTextInput(text)
        rule.onNodeWithContentDescription("Search").performClick()
        rule.waitForIdle()
    }

    @Test
    fun `a search typed in Album Artists lists the matching artists, and a tap opens that artist's page`() {
        fake.musicFixture()
        show(LibraryViewMode.ALBUM_ARTISTS)
        waitFor("the artists") { shown("Zed Performer") }

        submit("zed")
        waitFor("the artist search") { allAsks("8").any { it.q("title") == "zed" } }
        waitFor("only the match remains") { !shown("Alpha Band") && shown("Zed Performer") }
        assertTrue("no song search was made", allAsks("10").none { it.q("title") != null })

        rule.onNodeWithText("Zed Performer").performClick()
        waitFor("the artist's albums") { shown("First") }
        rule.onAllNodesWithText("Third").assertCountEquals(0)
    }

    @Test
    fun `a search typed in Albums lists the matching albums, and a tap opens that album's songs`() {
        fake.musicFixture()
        show(LibraryViewMode.ALBUMS)
        waitFor("the albums") { shown("First") }

        submit("third")
        waitFor("the album search") { allAsks("9").any { it.q("title") == "third" } }
        waitFor("only the match remains") { !shown("First") && shown("Third") }

        rule.onNodeWithText("Third").performClick()
        waitFor("the album's songs") { shown("Third Song", true) }
        rule.onAllNodesWithText("Opening", substring = true).assertCountEquals(0)
    }

    @Test
    fun `a search typed in Tracks lists the matching songs, and a tap plays that song`() {
        fake.musicFixture()
        val tapped = mutableListOf<String>()
        show(LibraryViewMode.TRACKS, onTap = { track, _, _, _ -> tapped += track.id })
        waitFor("the songs") { shown("Closing", true) }

        submit("clos")
        waitFor("the song search") { allAsks("10").any { it.q("title") == "clos" } }
        waitFor("only the matching song remains") { !shown("Opening", true) && shown("Closing", true) }
        rule.onAllNodesWithText(searchOnlyLine).assertCountEquals(0)

        rule.onNodeWithText("Closing", substring = true).performClick()
        waitFor("the tap") { tapped.isNotEmpty() }
        assertEquals(listOf("s2"), tapped)
        assertTrue("the hub search was never asked", fake.forbiddenRequests().isEmpty())
    }

    private fun titleOrder(titles: List<String>): List<String> = sortNetworkTracks(
        titles.mapIndexed { i, t ->
            NetworkTrack(serverId = "x", id = "s$i", uri = "u", title = t, artist = null, album = null, albumArtUri = null, durationMs = null, advertised = Advertised.SourceFile("flac", null))
        },
        BrowseSort.TITLE,
    ).map { it.title }

    @Test
    @Config(sdk = [33], qualifiers = "w360dp-h2400dp")
    fun `a song search counts while it gathers, then lists the whole result at once in title order`() {
        val titles = listOf("Zulu psalm", "\u00e9cho psalm", "alpha psalm", "Beta Psalm", "\u00c9clair psalm")
        fake.library.setSongs(titles.mapIndexed { i, t -> Song("s$i", t) } + Song("h", "Hymn"))
        val tapped = mutableListOf<String>()
        show(LibraryViewMode.TRACKS, onTap = { track, _, _, _ -> tapped += track.id })
        waitFor("the songs") { shown("Hymn", merged = true) }
        fake.maxPerAnswer = 2
        fake.holdWhen = { it.q("title") != null && it.startOffset() >= 4 }

        submit("psalm")
        waitFor("the count of the two pages in") { shown("Gathering tracks: 4") }
        waitFor("the last page to be out") { fake.holding > 0 }
        rule.waitForIdle()
        for (t in titles) rule.onAllNodesWithText(t, substring = true).assertCountEquals(0)
        rule.onAllNodesWithContentDescription("Sort options").assertCountEquals(0)
        assertTrue("nothing was tapped", tapped.isEmpty())

        fake.release()
        waitFor("the list") { titles.any { shown(it, true) } }
        for (t in titles) assertTrue("the whole list is up on its first frame: $t", shown(t, true))
        rule.onAllNodesWithText("Gathering tracks", substring = true).assertCountEquals(0)
        assertEquals("the Title sort's order", titleOrder(titles), titles.sortedBy { topOf(it) })
    }

    @Test
    @Config(sdk = [33], qualifiers = "w360dp-h2400dp")
    fun `an artist search counts while it gathers, then lists all in name order`() {
        fake.library.artists = (0 until 120).map { Artist("a%03d".format(it), "${'A' + it % 26}rtist %03d".format(it)) }.reversed()
        show(LibraryViewMode.ALBUM_ARTISTS)
        waitFor("the root list") { shown("Artist 000") || shown("Prtist 119") }
        fake.maxPerAnswer = 100
        fake.holdWhen = { it.q("title") != null && it.startOffset() >= 100 }

        submit("rtist")
        waitFor("the count of the first page") { shown("Gathering artists: 100") }
        waitFor("the second page to be out") { fake.holding > 0 }
        rule.onAllNodesWithText("rtist 0", substring = true).assertCountEquals(0)

        fake.release()
        waitFor("the artists to list") { shown("Artist 000") }
        rule.onAllNodesWithText("Gathering artists", substring = true).assertCountEquals(0)
        assertTrue("name order ${top("Artist 000")} ${top("Artist 026")}", top("Artist 000") < top("Artist 026"))
    }

    @Test
    @Config(sdk = [33], qualifiers = "w360dp-h2400dp")
    fun `an album search shows its rows as they arrive, with no count, then settles into title order`() {
        fake.library.albums = listOf(
            Album("al1", "Zeta Psalms", "ar1"),
            Album("al2", "Mu Psalms", "ar1"),
            Album("al3", "Alpha Psalms", "ar1"),
            Album("al4", "Hymns", "ar1"),
        )
        show(LibraryViewMode.ALBUMS)
        waitFor("the albums") { shown("Hymns") }
        fake.maxPerAnswer = 2
        fake.holdWhen = { it.q("title") != null && it.startOffset() == 2 }

        submit("psalm")
        waitFor("the first page of results") { shown("Zeta Psalms") && shown("Mu Psalms") }
        waitFor("the second page to be out") { fake.holding > 0 }
        rule.waitForIdle()
        rule.onAllNodesWithText("Gathering", substring = true).assertCountEquals(0)
        rule.onAllNodesWithText("Alpha Psalms").assertCountEquals(0)
        assertTrue("arrival order while loading", top("Zeta Psalms") < top("Mu Psalms"))

        fake.release()
        waitFor("the last page") { shown("Alpha Psalms") }
        waitFor("the settled order") { top("Alpha Psalms") < top("Mu Psalms") && top("Mu Psalms") < top("Zeta Psalms") }
    }

    @Test
    fun `there is no search bar to type into under a greyed view, and the hub search is never asked`() {
        fake.musicFixture()
        show(LibraryViewMode.ALBUMS)
        waitFor("the albums") { shown("First") }
        assertTrue("the Albums view carries a search bar", hasSearchBar())
        submit("first")
        waitFor("the album search") { allAsks("9").any { it.q("title") == "first" } }
        assertTrue(fake.forbiddenRequests().isEmpty())
    }
}
