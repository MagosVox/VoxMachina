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
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.voxmachinaaudio.player.data.LibraryViewMode
import com.voxmachinaaudio.player.network.jellyfin.JellyfinLibraryServer.Album
import com.voxmachinaaudio.player.network.jellyfin.JellyfinLibraryServer.Artist
import com.voxmachinaaudio.player.network.jellyfin.JellyfinLibraryServer.Dir
import com.voxmachinaaudio.player.network.jellyfin.JellyfinLibraryServer.Leaf
import com.voxmachinaaudio.player.network.jellyfin.JellyfinLibraryServer.Song
import com.voxmachinaaudio.player.network.jellyfin.JellyfinLibraryServer.View
import com.voxmachinaaudio.player.network.jellyfin.JellyfinSourceHarness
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
 * The real server-browse screen over the real Jellyfin source and a mock server: choosing
 * Tracks, an album artist's page with its Albums and Tracks tabs, Play All, a page whose
 * tracks sweep fails part-way, the empty-library copy, the Artists view gathered and ordered
 * by name, and the search bar answering from the view it is typed in.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class ContentDirectoryBrowseScreenJellyfinWireTest {

    @get:Rule
    val rule = createComposeRule()

    private val h = JellyfinSourceHarness(serverId = "jellyfin-wire-server")
    private val fake get() = h.fake
    private val searchOnlyLine = "On this server, songs are found by search."

    @After
    fun tearDown() = h.stop()

    private fun library() {
        fake.artists = listOf(Artist("a1", "Zed Performer"), Artist("a3", "Alpha Band"))
        fake.albums = listOf(Album("al1", "First", listOf("a1")), Album("al3", "Third", listOf("a3")))
        fake.setSongs(
            listOf(
                Song("s1", "Opening", albumId = "al1", album = "First", artistIds = listOf("a1"), albumArtistIds = listOf("a1"), disc = 1, track = 1),
                Song("s2", "Closing", albumId = "al1", album = "First", artistIds = listOf("a1"), albumArtistIds = listOf("a1"), disc = 1, track = 2),
                Song("s3", "Third Song", albumId = "al3", album = "Third", artistIds = listOf("a3"), albumArtistIds = listOf("a3"), disc = 1, track = 1),
            ),
        )
        fake.playlists = listOf("p1" to "Evening")
    }

    private fun show(
        view: LibraryViewMode = LibraryViewMode.ALBUMS,
        onTap: (com.voxmachinaaudio.player.network.library.NetworkTrack, List<com.voxmachinaaudio.player.network.library.NetworkTrack>, Int, String?) -> Unit = { _, _, _, _ -> },
        onPlayTracks: (com.voxmachinaaudio.player.network.library.NetworkTrack, List<com.voxmachinaaudio.player.network.library.NetworkTrack>, String?) -> Unit = { _, _, _ -> },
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

    private fun shown(text: String) = rule.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty()

    /** True when a row whose merged text starts with [text] is on screen (a song row reads "title, artist, length"). */
    private fun shown(text: String, merged: Boolean) =
        if (merged) rule.onAllNodesWithText(text, substring = true).fetchSemanticsNodes().isNotEmpty() else shown(text)

    @Test
    fun `choosing Tracks gathers every song and lists them in title order, with the playlists row and no search-only line`() {
        fake.playlists = listOf("p1" to "Evening")
        fake.setSongs((0 until 1_203).map { Song("s$it", "Song %05d".format(1_202 - it)) })
        show(LibraryViewMode.ALBUMS)

        rule.onNodeWithText("Tracks").performClick()
        waitFor("the songs to list") { shown("Song 00000") }

        val starts = fake.starts(fake.itemsRequests("Audio"))
        assertEquals("the sweep starts at the first song and advances by the rows it was sent", 0, starts.first())
        assertTrue("one sweep of the whole library: $starts", starts.size > 1 && starts == starts.sorted() && starts.toSet().size == starts.size)
        rule.onAllNodesWithText("Gathering tracks", substring = true).assertCountEquals(0)
        rule.onNodeWithText("Server Playlists").assertIsDisplayed()
        rule.onNodeWithText("Song 00000").assertIsDisplayed()
        rule.onAllNodesWithText("Song 01202").assertCountEquals(0)
        rule.onAllNodesWithText(searchOnlyLine).assertCountEquals(0)
    }

    @Test
    fun `an empty library with playlists never says songs are found by search`() {
        fake.playlists = listOf("p1" to "Evening")
        show(LibraryViewMode.TRACKS)

        waitFor("the playlists row") { shown("Server Playlists") }
        waitFor("the empty sweep to have been asked") { fake.itemsRequests("Audio").isNotEmpty() }
        Thread.sleep(300)
        rule.waitForIdle()

        rule.onNodeWithText("Server Playlists").assertIsDisplayed()
        rule.onAllNodesWithText("Gathering tracks", substring = true).assertCountEquals(0)
        rule.onAllNodesWithText(searchOnlyLine).assertCountEquals(0)
    }

    @Test
    fun `an album artist's page shows its albums, gathers its tracks, and Play All plays them`() {
        library()
        val played = mutableListOf<List<String>>()
        show(LibraryViewMode.ALBUMS) { _, all, _ -> played += all.map { it.title } }

        rule.onAllNodesWithText("Artists").onFirst().performClick()
        rule.onNodeWithText("Album Artists").performClick()
        waitFor("the album artists") { shown("Zed Performer") }
        rule.onNodeWithText("Zed Performer").performClick()
        waitFor("the artist's albums") { shown("First") }
        rule.onAllNodesWithText("Third").assertCountEquals(0)

        rule.onNodeWithText("Tracks").performClick()
        waitFor("the artist's tracks") { shown("Closing") }
        rule.onAllNodesWithText("Third Song").assertCountEquals(0)

        rule.onNodeWithContentDescription("Play All").performClick()
        waitFor("Play All to start") { played.size == 1 }
        assertEquals(listOf("Closing", "Opening"), played[0].sorted())
        rule.onAllNodesWithText(searchOnlyLine).assertCountEquals(0)
    }

    @Test
    @Config(sdk = [33], qualifiers = "w360dp-h2400dp")
    fun `an artist page counts the tracks it gathers on the Albums tab too, then drops the count`() {
        library()
        fake.maxPerAnswer = 1
        show(LibraryViewMode.ALBUMS)
        rule.onAllNodesWithText("Artists").onFirst().performClick()
        rule.onNodeWithText("Album Artists").performClick()
        waitFor("the album artists") { shown("Zed Performer") }
        fake.holdWhen = { with(fake) { it.param("IncludeItemTypes") == "Audio" && it.startIndex() >= 1 } }

        rule.onNodeWithText("Zed Performer").performClick()
        waitFor("the count on the Albums tab") { shown("Gathering tracks: 1") }
        waitFor("a tracks page to be held") { fake.holding > 0 }
        rule.onAllNodesWithText("Opening").assertCountEquals(0)

        fake.release()
        waitFor("the count to go") { rule.onAllNodesWithText("Gathering tracks", substring = true).fetchSemanticsNodes().isEmpty() }
    }

    @Test
    fun `an artist page whose tracks sweep fails keeps its Albums tab`() {
        library()
        show(LibraryViewMode.ALBUMS)
        rule.onAllNodesWithText("Artists").onFirst().performClick()
        rule.onNodeWithText("Album Artists").performClick()
        waitFor("the album artists") { shown("Zed Performer") }
        fake.failWhen = { with(fake) { it.param("IncludeItemTypes") == "Audio" } }

        rule.onNodeWithText("Zed Performer").performClick()
        waitFor("the albums tab to hold the albums") { shown("First") }
        waitFor("the tracks sweep to have failed") { fake.itemsRequests("Audio").isNotEmpty() }
        Thread.sleep(300)
        rule.waitForIdle()

        rule.onNodeWithText("First").assertIsDisplayed()
        rule.onAllNodesWithText(searchOnlyLine).assertCountEquals(0)
    }

    // ------------------------------------------------------------ the Artists view, gathered and ordered by name

    /** [count] artists named so the first letter cycles through the alphabet, served in reverse of name order, [perAnswer] to an answer. */
    private fun scrambledArtists(count: Int, perAnswer: Int = 100) {
        fake.artists = (0 until count).map { Artist("a%03d".format(it), "${'A' + it % 26}rtist %03d".format(it)) }.reversed()
        fake.maxPerAnswer = perAnswer
    }

    private fun top(text: String) = rule.onNodeWithText(text).assertIsDisplayed().fetchSemanticsNode().boundsInRoot.top

    /** The top of the one row whose text starts with [text]. */
    private fun topOf(text: String) = rule.onNodeWithText(text, substring = true).fetchSemanticsNode().boundsInRoot.top

    private fun artistRequests() = fake.artistRequests().size

    @Test
    fun `the Artists view counts the artists while it gathers, then lists them in name order`() {
        scrambledArtists(120)
        fake.holdWhen = { with(fake) { it.requestUrl!!.encodedPath == "/Artists" && it.startIndex() >= 100 } }
        show(LibraryViewMode.ARTISTS)

        waitFor("the count of the first page") { shown("Gathering artists: 100") }
        rule.onAllNodesWithText("Artist 000").assertCountEquals(0)
        rule.onAllNodesWithText("Prtist 119").assertCountEquals(0)
        rule.onNodeWithText("Server Playlists").assertIsDisplayed()
        rule.onAllNodesWithContentDescription("Sort options").assertCountEquals(0)

        fake.release()
        waitFor("the artists to list") { shown("Artist 000") }
        rule.onAllNodesWithText("Gathering artists", substring = true).assertCountEquals(0)
        assertTrue("name order: ${top("Artist 000")} ${top("Artist 026")}", top("Artist 000") < top("Artist 026"))
        assertTrue("the playlists row stays above", top("Server Playlists") < top("Artist 000"))
        assertEquals("two answers of the artists listing", 2, artistRequests())
        rule.onAllNodesWithText(searchOnlyLine).assertCountEquals(0)
    }

    @Test
    fun `the Artists view carries a letter rail over fifty artists, and a letter lands on its first artist`() {
        scrambledArtists(120, perAnswer = 500)
        show(LibraryViewMode.ARTISTS)

        waitFor("the artists to list") { shown("Artist 000") }
        waitFor("the letter rail") { shown("M") }
        rule.onNodeWithText("M").performClick()
        rule.waitForIdle()

        rule.onNodeWithText("Mrtist 012").assertIsDisplayed()
    }

    @Test
    fun `the rail is absent on fifty artists`() {
        scrambledArtists(50, perAnswer = 500)
        show(LibraryViewMode.ARTISTS)

        waitFor("the artists to list") { shown("Artist 000") }

        rule.onAllNodesWithText("M").assertCountEquals(0)
    }

    @Test
    fun `the rail is present on fifty-one artists`() {
        scrambledArtists(51, perAnswer = 500)
        show(LibraryViewMode.ARTISTS)

        waitFor("the artists to list") { shown("Artist 000") }

        waitFor("the letter rail") { shown("M") }
    }

    @Test
    fun `the Artists view holds its ordered list on return, with no new request`() {
        scrambledArtists(120, perAnswer = 500)
        var visible by mutableStateOf(true)
        rule.setContent {
            if (visible) {
                ContentDirectoryBrowseScreen(
                    source = h.source,
                    rootContainerId = h.root(LibraryViewMode.ARTISTS),
                    onBack = {},
                    onNetworkTrackTap = { _, _, _, _ -> },
                    initialViewMode = LibraryViewMode.ARTISTS,
                    heldViewMode = null,
                    onViewHeld = {},
                    onViewChosen = {},
                )
            }
        }
        waitFor("the artists to list") { shown("Artist 000") }
        val asked = artistRequests()

        rule.runOnIdle { visible = false }
        rule.waitForIdle()
        rule.onAllNodesWithText("Artist 000").assertCountEquals(0)
        rule.runOnIdle { visible = true }
        rule.waitForIdle()

        rule.onNodeWithText("Artist 000").assertIsDisplayed()
        rule.onAllNodesWithText("Gathering artists", substring = true).assertCountEquals(0)
        assertTrue(top("Artist 000") < top("Artist 026"))
        assertEquals("the return makes no request", asked, artistRequests())
    }

    @Test
    fun `an Artists view with no artists says so, with the playlists row and no count or sort chip`() {
        fake.artists = emptyList()
        fake.playlists = listOf("p1" to "Evening")
        show(LibraryViewMode.ARTISTS)

        waitFor("the empty line") { shown("This server listed no artists.") }
        rule.onNodeWithText("Server Playlists").assertIsDisplayed()
        rule.onAllNodesWithText("Gathering artists", substring = true).assertCountEquals(0)
        rule.onAllNodesWithContentDescription("Sort options").assertCountEquals(0)
        rule.onAllNodesWithText(searchOnlyLine).assertCountEquals(0)
    }

    @Test
    fun `the Artists view offers no sort chip, since name order is its own order and no other key applies`() {
        scrambledArtists(120, perAnswer = 500)
        show(LibraryViewMode.ARTISTS)

        waitFor("the artists to list") { shown("Artist 000") }

        rule.onAllNodesWithContentDescription("Sort options").assertCountEquals(0)
    }

    @Test
    fun `Album Artists stays as it was, showing its rows as they arrive in the server's order, with no count and no rail`() {
        scrambledArtists(120)
        fake.holdWhen = { with(fake) { it.requestUrl!!.encodedPath == "/Artists/AlbumArtists" && it.startIndex() >= 100 } }
        show(LibraryViewMode.ALBUM_ARTISTS)

        waitFor("the first page's rows while the next page is out") { shown("Prtist 119") }
        rule.onAllNodesWithText("Gathering artists", substring = true).assertCountEquals(0)
        fake.release()
        waitFor("the last rows") { fake.albumArtistRequests().size == 2 }
        rule.waitForIdle()

        assertTrue("the server's order, not name order: P before O", top("Prtist 119") < top("Ortist 118"))
        rule.onAllNodesWithText("M").assertCountEquals(0)
        rule.onAllNodesWithText("Gathering artists", substring = true).assertCountEquals(0)
    }

    // ------------------------------------------------------------ the search bar, from each view

    private fun submit(text: String) {
        rule.onNode(hasSetTextAction()).performTextInput(text)
        rule.onNodeWithContentDescription("Search").performClick()
        rule.waitForIdle()
    }

    @Test
    fun `a search typed in Album Artists lists the matching artists, and a tap opens that artist's page`() {
        library()
        show(LibraryViewMode.ALBUM_ARTISTS)
        waitFor("the artists") { shown("Zed Performer") }

        submit("zed")
        waitFor("the artist search to ask the artist endpoint") { fake.albumArtistRequests().any { with(fake) { it.param("searchTerm") == "zed" } } }
        waitFor("the result row") { shown("Zed Performer") }
        rule.onAllNodesWithText("Alpha Band").assertCountEquals(0)
        assertTrue("no song search was made", fake.itemsRequests("Audio").none { with(fake) { it.param("searchTerm") != null } })

        rule.onNodeWithText("Zed Performer").performClick()
        waitFor("the artist's albums") { shown("First") }
        rule.onAllNodesWithText("Third").assertCountEquals(0)
    }

    @Test
    fun `a search typed in Albums lists the matching albums, and a tap opens that album's songs`() {
        library()
        show(LibraryViewMode.ALBUMS)
        waitFor("the albums") { shown("First") }

        submit("third")
        waitFor("the album search") { fake.itemsRequests("MusicAlbum").any { with(fake) { it.param("searchTerm") == "third" } } }
        waitFor("the result row") { shown("Third") }
        rule.onAllNodesWithText("First").assertCountEquals(0)
        with(fake) {
            val probe = itemsRequests("MusicAlbum").first { it.param("searchTerm") != null }
            assertEquals("the one cheap probe leads the search", "2000", probe.param("Limit"))
            assertEquals("6000", probe.param("StartIndex"))
        }

        rule.onNodeWithText("Third").performClick()
        waitFor("the album's songs") { shown("Third Song") }
        rule.onAllNodesWithText("Opening").assertCountEquals(0)
    }

    @Test
    fun `a search typed in Tracks lists the matching songs, and a tap plays that song`() {
        library()
        val tapped = mutableListOf<String>()
        show(LibraryViewMode.TRACKS, onTap = { track, _, _, _ -> tapped += track.id })
        waitFor("the songs") { shown("Closing") }

        submit("clos")
        waitFor("the song search") { fake.itemsRequests("Audio").any { with(fake) { it.param("searchTerm") == "clos" } } }
        waitFor("only the matching song remains") { !shown("Opening") && shown("Closing") }
        rule.onAllNodesWithText(searchOnlyLine).assertCountEquals(0)

        rule.onNodeWithText("Closing").performClick()
        waitFor("the tap") { tapped.isNotEmpty() }
        assertEquals(listOf("s2"), tapped)
    }

    @Test
    fun `a search typed in Artists lists the matching credits, and a tap opens that performer's page`() {
        library()
        fake.artists = fake.artists + Artist("a9", "Guest Singer", isAlbumArtist = false)
        fake.albums = fake.albums + Album("al9", "Duets", listOf("a1"), artistIds = listOf("a1", "a9"))
        show(LibraryViewMode.ARTISTS)
        waitFor("the artists") { shown("Guest Singer") }

        submit("guest")
        waitFor("the artist search") { fake.artistRequests().any { with(fake) { it.param("searchTerm") == "guest" } } }
        waitFor("the result row") { !shown("Zed Performer") && shown("Guest Singer") }

        rule.onNodeWithText("Guest Singer").performClick()
        waitFor("the performer's albums") { shown("Duets") }
        assertTrue("the performer page asks by ArtistIds", fake.itemsRequests("MusicAlbum").any { with(fake) { it.param("ArtistIds") == "a9" } })
    }

    @Test
    @Config(sdk = [33], qualifiers = "w360dp-h2400dp")
    fun `song search results open in title order, not the server's order, with the Tracks root's chip`() {
        fake.setSongs(listOf(Song("s1", "Zeta Psalm"), Song("s2", "Alpha Psalm"), Song("s3", "Hymn"), Song("s4", "Mu Psalm")))
        fake.albums = listOf(Album("al1", "Zeta Psalms", listOf("a1")), Album("al2", "Alpha Psalms", listOf("a1")))
        show(LibraryViewMode.TRACKS)
        waitFor("the songs") { shown("Hymn", merged = true) }

        submit("psalm")
        waitFor("the results") { shown("Alpha Psalm", true) && shown("Zeta Psalm", true) && shown("Mu Psalm", true) && !shown("Hymn", true) }
        rule.waitForIdle()

        assertTrue(
            "title order: Alpha ${topOf("Alpha Psalm")} Mu ${topOf("Mu Psalm")} Zeta ${topOf("Zeta Psalm")}",
            topOf("Alpha Psalm") < topOf("Mu Psalm") && topOf("Mu Psalm") < topOf("Zeta Psalm"),
        )
        // The chip is the Tracks root's: the opening order reads Default, and the menu omits Title.
        rule.onNodeWithText("Default").assertIsDisplayed()
        rule.onNodeWithContentDescription("Sort options").performClick()
        rule.waitForIdle()
        rule.onNodeWithText("Artist").assertIsDisplayed()
        rule.onAllNodesWithText("Title").assertCountEquals(0)
    }

    @Test
    @Config(sdk = [33], qualifiers = "w360dp-h2400dp")
    fun `album search results open in title order too, and with Title the only key the sort chip is hidden`() {
        fake.albums = listOf(Album("al1", "Zeta Psalms", listOf("a1")), Album("al2", "Alpha Psalms", listOf("a1")))
        show(LibraryViewMode.ALBUMS)
        waitFor("the albums") { shown("Zeta Psalms") }

        submit("psalm")
        waitFor("the results") { fake.itemsRequests("MusicAlbum").any { with(fake) { it.param("searchTerm") != null } } }
        waitFor("both rows") { shown("Alpha Psalms") && shown("Zeta Psalms") }
        rule.waitForIdle()

        assertTrue("title order", top("Alpha Psalms") < top("Zeta Psalms"))
        rule.onAllNodesWithContentDescription("Sort options").assertCountEquals(0)
        rule.onAllNodesWithText("Gathering", substring = true).assertCountEquals(0)
    }

    @Test
    @Config(sdk = [33], qualifiers = "w360dp-h2400dp")
    fun `album search results with another key to offer open reading Title, with no Default entry`() {
        fake.albums = listOf(
            Album("al1", "Zeta Psalms", listOf("a1"), albumArtist = "Second Band"),
            Album("al2", "Alpha Psalms", listOf("a1"), albumArtist = "First Band"),
        )
        show(LibraryViewMode.ALBUMS)
        waitFor("the albums") { shown("Zeta Psalms") }

        submit("psalm")
        waitFor("the results") { fake.itemsRequests("MusicAlbum").any { with(fake) { it.param("searchTerm") != null } } }
        waitFor("both rows") { shown("Alpha Psalms") && shown("Zeta Psalms") }
        rule.waitForIdle()

        assertTrue("title order", top("Alpha Psalms") < top("Zeta Psalms"))
        rule.onNodeWithText("Title").assertIsDisplayed()
        rule.onNodeWithContentDescription("Sort options").performClick()
        rule.waitForIdle()
        rule.onAllNodesWithText("Default").assertCountEquals(0)
    }

    @Test
    @Config(sdk = [33], qualifiers = "w360dp-h2400dp")
    fun `an album search shows its rows as they arrive, with no count, then settles into title order`() {
        fake.albums = listOf(
            Album("al1", "Zeta Psalms", listOf("a1")),
            Album("al2", "Mu Psalms", listOf("a1")),
            Album("al3", "Alpha Psalms", listOf("a1")),
            Album("al4", "Hymns", listOf("a1")),
        )
        fake.maxPerAnswer = 2
        show(LibraryViewMode.ALBUMS)
        waitFor("the albums") { shown("Hymns") }
        // the server clamps its pages below the search window, so the search is matched on the device from the view's own listing
        fake.holdWhen = { with(fake) { it.param("searchTerm") == null && it.param("IncludeItemTypes") == "MusicAlbum" && it.startIndex() == 2 } }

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

    // ------------------------------------------------------------ song and artist searches: a count, then the whole list at once

    private fun titleOrder(titles: List<String>): List<String> = sortNetworkTracks(
        titles.mapIndexed { i, t ->
            com.voxmachinaaudio.player.network.library.NetworkTrack(
                serverId = "x", id = "s$i", uri = "u", title = t, artist = null, album = null, albumArtUri = null, durationMs = null,
                advertised = com.voxmachinaaudio.player.network.library.Advertised.SourceFile("flac", null),
            )
        },
        com.voxmachinaaudio.player.network.library.BrowseSort.TITLE,
    ).map { it.title }

    @Test
    @Config(sdk = [33], qualifiers = "w360dp-h2400dp")
    fun `a song search counts while it gathers, lists and offers nothing to tap, then lists the whole result at once in title order`() {
        val titles = listOf("Zulu psalm", "\u00e9cho psalm", "alpha psalm", "Beta Psalm", "\u00c9clair psalm")
        fake.setSongs(titles.mapIndexed { i, t -> Song("s$i", t) } + Song("h", "Hymn"))
        fake.maxPerAnswer = 2
        val tapped = mutableListOf<String>()
        show(LibraryViewMode.TRACKS, onTap = { track, _, _, _ -> tapped += track.id })
        waitFor("the songs") { shown("Hymn", merged = true) }
        // the server clamps its pages below the search window, so the search is matched on the device from the view's own listing
        fake.holdWhen = { with(fake) { it.param("searchTerm") == null && it.param("IncludeItemTypes") == "Audio" && it.startIndex() == 4 } }

        submit("psalm")
        waitFor("the count of the two pages in") { shown("Gathering tracks: 4") }
        waitFor("the last page to be out") { fake.holding > 0 }
        rule.waitForIdle()

        for (t in titles) rule.onAllNodesWithText(t, substring = true).assertCountEquals(0)
        rule.onAllNodesWithText("Hymn", substring = true).assertCountEquals(0)
        rule.onAllNodesWithContentDescription("Sort options").assertCountEquals(0)
        assertTrue("nothing was tapped", tapped.isEmpty())

        fake.release()
        waitFor("the list") { titles.any { shown(it, true) } }
        for (t in titles) assertTrue("the whole list is up on its first frame: $t", shown(t, true))
        rule.onAllNodesWithText("Gathering tracks", substring = true).assertCountEquals(0)
        assertEquals("the Title sort's order", titleOrder(titles), titles.sortedBy { topOf(it) })
        rule.onNodeWithText("Default").assertIsDisplayed()
        assertTrue("nothing was tapped by the arrival", tapped.isEmpty())

        rule.onNodeWithText("Beta Psalm", substring = true).performClick()
        waitFor("the tap") { tapped.isNotEmpty() }
        assertEquals(listOf("s3"), tapped)
    }

    @Test
    @Config(sdk = [33], qualifiers = "w360dp-h2400dp")
    fun `a song search on the device path counts while it gathers, lists nothing, then lists the whole result at once in title order`() {
        // A search answered with no total is matched on the phone, in the library's own listing.
        fake.declaresTotal = false
        fake.maxPerAnswer = 2
        val titles = listOf("Zulu psalm", "alpha psalm", "Beta Psalm", "\u00e9cho psalm", "Mu psalm")
        fake.setSongs(listOf(Song("h0", "Hymn")) + titles.mapIndexed { i, t -> Song("p$i", t) } + Song("h1", "Litany"))
        val tapped = mutableListOf<String>()
        show(LibraryViewMode.TRACKS, onTap = { track, _, _, _ -> tapped += track.id })
        waitFor("the songs") { shown("Litany", merged = true) }
        fake.holdWhen = { with(fake) { it.param("searchTerm") == null && it.param("IncludeItemTypes") == "Audio" && it.startIndex() == 4 } }

        submit("psalm")
        waitFor("the count of the pages in") { shown("Gathering tracks: 3") }
        waitFor("a listing page to be out") { fake.holding > 0 }
        rule.waitForIdle()
        for (t in titles) rule.onAllNodesWithText(t, substring = true).assertCountEquals(0)
        rule.onAllNodesWithContentDescription("Sort options").assertCountEquals(0)
        assertTrue("the search went to the device, not the server", fake.itemsRequests("Audio").none { with(fake) { it.param("searchTerm") != null && it.startIndex() > 0 && it.startIndex() < 6_000 } })
        assertTrue("nothing was tapped", tapped.isEmpty())

        fake.release()
        waitFor("the list") { titles.any { shown(it, true) } }
        for (t in titles) assertTrue("the whole list is up on its first frame: $t", shown(t, true))
        rule.onAllNodesWithText("Gathering tracks", substring = true).assertCountEquals(0)
        assertEquals("the Title sort's order", titleOrder(titles), titles.sortedBy { topOf(it) })
        rule.onNodeWithText("Default").assertIsDisplayed()
        assertTrue(tapped.isEmpty())
    }

    private fun artistSearchCountsThenListsInNameOrder(view: LibraryViewMode, path: String) {
        scrambledArtists(120)
        show(view)
        waitFor("the root list") { shown("Prtist 119", merged = true) || shown("Artist 000") }
        fake.holdWhen = { with(fake) { it.requestUrl!!.encodedPath == path && it.param("searchTerm") != null && it.startIndex() >= 100 } }

        submit("rtist")
        waitFor("the count of the first page") { shown("Gathering artists: 100") }
        waitFor("the second page to be out") { fake.holding > 0 }
        rule.onAllNodesWithText("rtist 0", substring = true).assertCountEquals(0)
        rule.onAllNodesWithContentDescription("Sort options").assertCountEquals(0)

        fake.release()
        waitFor("the artists to list") { shown("Artist 000") }
        rule.onAllNodesWithText("Gathering artists", substring = true).assertCountEquals(0)
        assertTrue("name order ${top("Artist 000")} ${top("Artist 026")}", top("Artist 000") < top("Artist 026"))
        rule.onAllNodesWithContentDescription("Sort options").assertCountEquals(0)
        waitFor("the letter rail") { shown("M") }
    }

    @Test
    @Config(sdk = [33], qualifiers = "w360dp-h2400dp")
    fun `an Artists search counts the artists while it gathers, then lists them all in name order with the rail`() =
        artistSearchCountsThenListsInNameOrder(LibraryViewMode.ARTISTS, "/Artists")

    @Test
    @Config(sdk = [33], qualifiers = "w360dp-h2400dp")
    fun `an Album Artists search counts the artists while it gathers, then lists them all in name order with the rail`() =
        artistSearchCountsThenListsInNameOrder(LibraryViewMode.ALBUM_ARTISTS, "/Artists/AlbumArtists")

    private fun artistSearchRail(view: LibraryViewMode, count: Int, rail: Boolean) {
        scrambledArtists(count, perAnswer = 500)
        show(view)
        waitFor("the artists") { shown("Artist 000") || shown("Prtist", merged = true) || shown("Zrtist", merged = true) }
        submit("rtist")
        waitFor("the artist search") { fake.artistRequests().plus(fake.albumArtistRequests()).any { with(fake) { it.param("searchTerm") == "rtist" } } }
        waitFor("the result list") { shown("Artist 000") }
        Thread.sleep(300)
        rule.waitForIdle()

        assertEquals("$count results: rail", rail, shown("M"))
    }

    @Test
    @Config(sdk = [33], qualifiers = "w360dp-h2400dp")
    fun `an Artists search over fifty results carries no letter rail`() = artistSearchRail(LibraryViewMode.ARTISTS, 50, rail = false)

    @Test
    @Config(sdk = [33], qualifiers = "w360dp-h2400dp")
    fun `an Artists search over fifty-one results carries the letter rail`() = artistSearchRail(LibraryViewMode.ARTISTS, 51, rail = true)

    @Test
    @Config(sdk = [33], qualifiers = "w360dp-h2400dp")
    fun `an Album Artists search over fifty-one results carries the letter rail`() = artistSearchRail(LibraryViewMode.ALBUM_ARTISTS, 51, rail = true)

    @Test
    @Config(sdk = [33], qualifiers = "w360dp-h2400dp")
    fun `search results are ordered as the Title sort orders them, mixed case and accents included`() {
        val titles = listOf("\u00e9cho psalm", "Zebra psalm", "alpha psalm", "\u00c9clair psalm", "Beta Psalm", "bravo psalm", "Zulu psalm", "\u00e6gis psalm")
        fake.setSongs(titles.mapIndexed { i, t -> Song("s$i", t) } + Song("h", "Hymn"))
        show(LibraryViewMode.TRACKS)
        waitFor("the songs") { shown("Hymn") }

        submit("psalm")
        waitFor("every result") { titles.all { shown(it, true) } && !shown("Hymn", true) }
        rule.waitForIdle()

        val expected = sortNetworkTracks(
            titles.mapIndexed { i, t ->
                com.voxmachinaaudio.player.network.library.NetworkTrack(
                    serverId = "x", id = "s$i", uri = "u", title = t, artist = null, album = null, albumArtUri = null, durationMs = null,
                    advertised = com.voxmachinaaudio.player.network.library.Advertised.SourceFile("flac", null),
                )
            },
            com.voxmachinaaudio.player.network.library.BrowseSort.TITLE,
        ).map { it.title }
        assertEquals("the screen's order is the Title sort's", expected, titles.sortedBy { topOf(it) })
    }

    // ------------------------------------------------------------ the Folders view

    private fun folderLibrary() {
        fake.views = listOf(View("lib-music", "Music", "music"), View("lib-films", "Films", "movies"))
        fake.playlists = listOf("p1" to "Evening")
        fake.tree = mapOf(
            "lib-music" to listOf(Dir("f-rock", "Rock"), Dir("f-jazz", "Jazz")),
            "f-rock" to listOf(
                Dir("f-band", "Band"),
                Leaf(Song("r1", "Rock Anthem", path = "/m/rock/anthem.flac")),
                Leaf(Song("r2", "Rock Ballad", path = "/m/rock/ballad.flac")),
            ),
            "f-band" to listOf(Leaf(Song("b1", "Deep Cut", path = "/m/rock/band/deep.flac"))),
            "f-jazz" to listOf(Leaf(Song("j1", "Blue Hour", path = "/m/jazz/blue.flac"))),
        )
    }

    private fun songRows(): List<RecordedRequest> = fake.requests.filter { it.requestUrl!!.encodedPath == "/Items" }

    private fun RecordedRequest.q(name: String) = requestUrl!!.queryParameter(name)

    private fun hasSearchBar() = rule.onAllNodes(hasSetTextAction()).fetchSemanticsNodes().isNotEmpty()

    @Test
    fun `the Folders chip lists the one music library directly, opens a folder of folders and songs, and plays a song, with no search bar`() {
        folderLibrary()
        val tapped = mutableListOf<String>()
        show(LibraryViewMode.ALBUMS, onTap = { t, _, _, _ -> tapped += t.title })
        assertTrue("the Albums view carries a search bar", hasSearchBar())

        rule.onNodeWithText("Folders").performClick()
        waitFor("the library's folders") { shown("Rock") && shown("Jazz") }

        rule.onNodeWithText("Server Playlists").assertIsDisplayed()
        rule.onNodeWithText("FOLDERS").assertIsDisplayed()
        assertTrue(
            "the Playlists row sits above the FOLDERS header",
            rule.onNodeWithText("Server Playlists").fetchSemanticsNode().boundsInRoot.top <
                rule.onNodeWithText("FOLDERS").fetchSemanticsNode().boundsInRoot.top,
        )
        assertTrue("no search bar in Folders", !hasSearchBar())
        rule.onAllNodesWithText("Search").assertCountEquals(0)
        rule.onAllNodesWithText("Films").assertCountEquals(0)

        rule.onNodeWithText("Rock").performClick()
        waitFor("a folder listing folders and songs mixed") { shown("Rock Anthem", true) }
        rule.onNodeWithText("Band").assertIsDisplayed()
        assertTrue("no search bar in a folder", !hasSearchBar())
        val call = songRows().last()
        assertEquals("f-rock", call.q("ParentId"))
        assertEquals("false", call.q("Recursive"))
        assertEquals("Folder,MusicAlbum,MusicArtist,Audio", call.q("IncludeItemTypes"))

        rule.onNodeWithText("Band").performClick()
        waitFor("the nested folder") { shown("Deep Cut", true) }
        rule.onAllNodesWithText("Deep Cut", substring = true).onFirst().performClick()
        waitFor("the song tap") { tapped.isNotEmpty() }
        assertEquals(listOf("Deep Cut"), tapped)
    }

    @Test
    fun `several music libraries show one row each on the Folders root`() {
        folderLibrary()
        fake.views = fake.views + View("lib-live", "Live Sets", "music")
        fake.tree = fake.tree + ("lib-live" to listOf(Dir("f-gigs", "Gigs")))
        show(LibraryViewMode.ALBUMS)

        rule.onNodeWithText("Folders").performClick()
        waitFor("the library rows") { shown("Music") && shown("Live Sets") }
        rule.onAllNodesWithText("Rock").assertCountEquals(0)
        rule.onAllNodesWithText("Films").assertCountEquals(0)

        rule.onNodeWithText("Live Sets").performClick()
        waitFor("that library's folders") { shown("Gigs") }
        assertTrue(!hasSearchBar())
    }

    @Test
    fun `a folder lists its songs in Title order by default`() {
        folderLibrary()
        fake.tree = fake.tree + ("f-rock" to listOf(
            Leaf(Song("t-z", "Zulu", path = "/m/a.flac")),
            Leaf(Song("t-a", "Alpha", path = "/m/z.flac")),
            Leaf(Song("t-m", "Mike", path = "/m/m.flac")),
        ))
        show(LibraryViewMode.ALBUMS)
        rule.onNodeWithText("Folders").performClick()
        waitFor("the root") { shown("Rock") }

        rule.onNodeWithText("Rock").performClick()
        waitFor("the songs") { shown("Zulu", true) && shown("Alpha", true) && shown("Mike", true) }

        fun top(t: String) = rule.onAllNodesWithText(t, substring = true).onFirst().fetchSemanticsNode().boundsInRoot.top
        assertTrue("Alpha above Mike above Zulu", top("Alpha") < top("Mike") && top("Mike") < top("Zulu"))
        rule.onAllNodesWithText("Default").assertCountEquals(0)
    }

    @Test
    fun `Play folder queues the whole nested tree in file-name order from one recursive call, whatever the titles and path styles, and Shuffle queues the same set`() {
        folderLibrary()
        fake.tree = fake.tree + mapOf(
            "f-rock" to listOf(
                Dir("f-b", "Bravo"),
                Dir("f-a", "Alpha"),
                Leaf(Song("r1", "Zulu Title", path = "/m/rock/charlie.flac")),
                Leaf(Song("r2", "Alpha Title", path = "D:\\m\\rock\\Bravo.flac")),
            ),
            "f-a" to listOf(Leaf(Song("a1", "Mike Title", path = "/m/rock/a/alpha.flac")), Leaf(Song("a2", "Echo Title", path = "/m/rock/a/echo.flac"))),
            "f-b" to listOf(Leaf(Song("b1", "Yankee Title", path = "/m/rock/b/Delta.flac")), Leaf(Song("b2", "Aardvark Title", path = null))),
        )
        val played = mutableListOf<List<String>>()
        show(LibraryViewMode.ALBUMS, onPlayTracks = { _, all, _ -> played += all.map { it.title } })
        rule.onNodeWithText("Folders").performClick()
        waitFor("the root") { shown("Rock") }
        rule.onNodeWithText("Rock").performClick()
        waitFor("the folder") { shown("Alpha Title", true) }
        fake.requests.clear()
        fake.maxPerAnswer = 2

        rule.onNodeWithContentDescription("Play folder").performClick()
        waitFor("Play folder to start") { played.size == 1 }

        assertEquals(
            "file names, case-insensitive, across depth; a song with no path by its title",
            listOf("Aardvark Title", "Mike Title", "Alpha Title", "Zulu Title", "Yankee Title", "Echo Title"),
            played[0],
        )
        val calls = songRows()
        assertEquals("one recursive call per page, no walk: ${calls.map { it.q("ParentId") }}", listOf(0, 2, 4), with(fake) { starts(calls) })
        assertTrue(calls.all { it.q("ParentId") == "f-rock" && it.q("Recursive") == "true" && it.q("IncludeItemTypes") == "Audio" })

        rule.onNodeWithContentDescription("Shuffle folder").performClick()
        waitFor("Shuffle folder to start") { played.size == 2 }
        assertEquals(played[0].sorted(), played[1].sorted())
        assertEquals(6, played[1].size)
    }

    @Test
    fun `the Folders root offers no Play folder, and a folder with no song in its tree says so and plays nothing`() {
        folderLibrary()
        fake.tree = fake.tree + mapOf("f-rock" to listOf(Dir("f-band", "Band")), "f-band" to emptyList())
        val played = mutableListOf<List<String>>()
        show(LibraryViewMode.ALBUMS, onPlayTracks = { _, all, _ -> played += all.map { it.title } })
        rule.onNodeWithText("Folders").performClick()
        waitFor("the root") { shown("Rock") }
        rule.onAllNodesWithContentDescription("Play folder").assertCountEquals(0)
        rule.onAllNodesWithContentDescription("Shuffle folder").assertCountEquals(0)

        rule.onNodeWithText("Rock").performClick()
        waitFor("the folder") { shown("Band") }
        rule.onNodeWithContentDescription("Play folder").assertIsEnabled()
        rule.onNodeWithContentDescription("Play folder").performClick()

        waitFor("the notice") { shown("No tracks in this folder") }
        assertTrue(played.isEmpty())
    }

    @Test
    fun `a fault in the Play folder gather plays nothing and shows its cause under the row`() {
        folderLibrary()
        val played = mutableListOf<List<String>>()
        show(LibraryViewMode.ALBUMS, onPlayTracks = { _, all, _ -> played += all.map { it.title } })
        rule.onNodeWithText("Folders").performClick()
        waitFor("the root") { shown("Rock") }
        rule.onNodeWithText("Rock").performClick()
        waitFor("the folder") { shown("Rock Anthem", true) }
        fake.failWhen = { it.q("Recursive") == "true" }
        val cause = (kotlinx.coroutines.runBlocking { h.source.folderTreeTracks("folder:f-rock") {} }
            as com.voxmachinaaudio.player.network.library.FolderTreeResult.Failed).cause

        rule.onNodeWithContentDescription("Play folder").performClick()

        waitFor("the cause line") { shown(cause) }
        assertTrue(played.isEmpty())
        rule.onNodeWithContentDescription("Play folder").assertIsEnabled()
    }
}
