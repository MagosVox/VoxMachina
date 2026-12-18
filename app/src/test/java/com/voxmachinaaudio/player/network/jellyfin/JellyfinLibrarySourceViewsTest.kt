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

package com.voxmachinaaudio.player.network.jellyfin

import com.voxmachinaaudio.player.data.LibraryViewMode
import com.voxmachinaaudio.player.network.jellyfin.JellyfinLibraryServer.Album
import com.voxmachinaaudio.player.network.jellyfin.JellyfinLibraryServer.Artist
import com.voxmachinaaudio.player.network.jellyfin.JellyfinLibraryServer.Song
import com.voxmachinaaudio.player.network.library.BrowsePageResult
import com.voxmachinaaudio.player.network.library.BrowseSort
import com.voxmachinaaudio.player.network.library.ContainersHeader
import com.voxmachinaaudio.player.network.library.ViewOffer
import com.voxmachinaaudio.player.ui.screens.ResolvedNetworkView
import com.voxmachinaaudio.player.ui.screens.resolveNetworkEntryView
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * The Jellyfin source's browse views over a mock server: which views are offered and where each
 * opens, the headers and sort tiers of each listing, the Server Playlists row in every root, and
 * what each root and each artist page lists.
 */
class JellyfinLibrarySourceViewsTest {

    private lateinit var h: JellyfinSourceHarness
    private val source get() = h.source
    private val fake get() = h.fake

    private val shownViews = listOf(
        LibraryViewMode.ALBUMS, LibraryViewMode.ALBUM_ARTISTS, LibraryViewMode.ARTISTS, LibraryViewMode.TRACKS, LibraryViewMode.FOLDERS,
    )

    @Before
    fun setUp() {
        h = JellyfinSourceHarness()
        fake.artists = listOf(
            Artist("a1", "Zed Performer"),
            Artist("a2", "Composer Only", isAlbumArtist = false),
            Artist("a3", "Alpha Band"),
        )
        fake.albums = listOf(
            Album("al1", "First", listOf("a1"), artistIds = listOf("a1", "a2")),
            Album("al2", "Second", listOf("a1")),
            Album("al3", "Third", listOf("a3")),
        )
        fake.setSongs(
            listOf(
                Song("s1", "Opening", albumId = "al1", album = "First", artistIds = listOf("a1"), albumArtistIds = listOf("a1"), disc = 1, track = 1),
                Song("s2", "Closing", albumId = "al1", album = "First", artistIds = listOf("a1", "a2"), albumArtistIds = listOf("a1"), disc = 1, track = 2),
                Song("s3", "Other", albumId = "al2", album = "Second", artistIds = listOf("a1"), albumArtistIds = listOf("a1"), disc = 1, track = 1),
                Song("s4", "Third Song", albumId = "al3", album = "Third", artistIds = listOf("a3"), albumArtistIds = listOf("a3"), disc = 1, track = 1),
            ),
        )
        fake.playlists = listOf("p1" to "Evening")
    }

    @After
    fun tearDown() = h.stop()

    // ------------------------------------------------------------ the offers

    @Test
    fun `Albums, Album Artists, Artists, Tracks and Folders are live, each at a root of its own`() {
        val offers = source.browseViews().value
        for (view in shownViews) assertTrue("$view is live: ${offers[view]}", offers[view] is ViewOffer.Live)
        val roots = shownViews.map { h.root(it) }
        assertEquals("one root per view", roots.size, roots.toSet().size)
    }

    @Test
    fun `Folders is live at the Folders root`() {
        val folders = source.browseViews().value[LibraryViewMode.FOLDERS]
        assertEquals(ViewOffer.Live(JellyfinLibrarySource.FOLDERS_CONTAINER_ID), folders)
    }

    @Test
    fun `a view chosen before, but not live, falls back to Albums and a fresh install opens on Albums`() {
        val offers = source.browseViews().value
        val albums = ResolvedNetworkView(LibraryViewMode.ALBUMS, h.root(LibraryViewMode.ALBUMS))
        assertEquals(albums, resolveNetworkEntryView(LibraryViewMode.FOLDERS, offers - LibraryViewMode.FOLDERS))
        // The persisted default of someone who never chose is Albums.
        assertEquals(albums, resolveNetworkEntryView(LibraryViewMode.ALBUMS, offers))
        for (view in shownViews) {
            assertEquals(ResolvedNetworkView(view, h.root(view)), resolveNetworkEntryView(view, offers))
        }
    }

    // ------------------------------------------------------------ headers, sort tiers, gathering

    @Test
    fun `each root and page carries the header of what it lists`() = runBlocking<Unit> {
        assertEquals(ContainersHeader.ALBUMS, source.containersHeader(h.root(LibraryViewMode.ALBUMS)))
        assertEquals(ContainersHeader.ARTISTS, source.containersHeader(h.root(LibraryViewMode.ALBUM_ARTISTS)))
        assertEquals(ContainersHeader.ARTISTS, source.containersHeader(h.root(LibraryViewMode.ARTISTS)))
        val artistPage = h.rowId(h.root(LibraryViewMode.ALBUM_ARTISTS), "Zed Performer")
        val performerPage = h.rowId(h.root(LibraryViewMode.ARTISTS), "Zed Performer")
        assertEquals(ContainersHeader.ALBUMS, source.containersHeader(artistPage))
        assertEquals(ContainersHeader.ALBUMS, source.containersHeader(performerPage))
        val albumPage = h.rowId(h.root(LibraryViewMode.ALBUMS), "First")
        assertEquals(ContainersHeader.FOLDERS, source.containersHeader(albumPage))
        assertEquals(ContainersHeader.FOLDERS, source.containersHeader("playlists"))
        assertEquals(ContainersHeader.FOLDERS, source.containersHeader("something-else"))
        assertEquals(ContainersHeader.FOLDERS, source.containersHeader(h.root(LibraryViewMode.FOLDERS)))
        assertEquals(ContainersHeader.FOLDERS, source.containersHeader("${JellyfinLibrarySource.FOLDER_PREFIX}f1"))
        for (view in shownViews) {
            val search = source.searchContainerId("q", view)
            val header = source.containersHeader(search)
            when (view) {
                LibraryViewMode.ALBUMS -> assertEquals(ContainersHeader.ALBUMS, header)
                LibraryViewMode.ALBUM_ARTISTS, LibraryViewMode.ARTISTS -> assertEquals(ContainersHeader.ARTISTS, header)
                else -> assertEquals(ContainersHeader.FOLDERS, header)
            }
        }
    }

    @Test
    fun `an artist's page is an artist page and gathers whole in title order, a root or album is not`() = runBlocking<Unit> {
        val artistPage = h.rowId(h.root(LibraryViewMode.ALBUM_ARTISTS), "Zed Performer")
        val performerPage = h.rowId(h.root(LibraryViewMode.ARTISTS), "Zed Performer")
        val albumPage = h.rowId(h.root(LibraryViewMode.ALBUMS), "First")
        for (id in listOf(artistPage, performerPage)) {
            assertTrue(id, source.isArtistPage(id))
            assertEquals(id, BrowseSort.TITLE, source.gatheredSort(id))
        }
        for (id in shownViews.map { h.root(it) }.filter { it != h.root(LibraryViewMode.TRACKS) } + albumPage + "playlists" + source.searchContainerId("q", LibraryViewMode.TRACKS)) {
            assertFalse(id, source.isArtistPage(id))
        }
        assertEquals(BrowseSort.TITLE, source.gatheredSort(h.root(LibraryViewMode.TRACKS)))
        assertEquals(BrowseSort.TITLE, source.gatheredSort(h.root(LibraryViewMode.ARTISTS)))
        assertEquals(null, source.gatheredSort(h.root(LibraryViewMode.ALBUM_ARTISTS)))
        assertEquals(null, source.gatheredSort(h.root(LibraryViewMode.ALBUMS)))
        assertEquals(null, source.gatheredSort(albumPage))
        assertEquals(null, source.gatheredSort("playlists"))
    }

    @Test
    fun `an artist page sorts on the phone, an album page has no sort, search sorts on the phone, and no listing is in both tiers`() = runBlocking<Unit> {
        val artistPage = h.rowId(h.root(LibraryViewMode.ALBUM_ARTISTS), "Zed Performer")
        val performerPage = h.rowId(h.root(LibraryViewMode.ARTISTS), "Zed Performer")
        val albumPage = h.rowId(h.root(LibraryViewMode.ALBUMS), "First")

        for (id in listOf(artistPage, performerPage)) {
            assertEquals("server tier of $id", emptySet<BrowseSort>(), source.sortCapabilities(id))
            assertTrue("client tier of $id", BrowseSort.TITLE in source.clientSortCapabilities(id))
        }
        assertEquals(emptySet<BrowseSort>(), source.sortCapabilities(albumPage))
        assertEquals("an album lists in disc and track order", emptySet<BrowseSort>(), source.clientSortCapabilities(albumPage))
        for (view in shownViews) {
            val search = source.searchContainerId("q", view)
            assertEquals("server tier of $search", emptySet<BrowseSort>(), source.sortCapabilities(search))
            assertTrue("client tier of $search", BrowseSort.TITLE in source.clientSortCapabilities(search))
        }
        val everyId = shownViews.map { h.root(it) } + listOf(artistPage, performerPage, albumPage, "playlists", "playlist:p1") +
            shownViews.map { source.searchContainerId("q", it) }
        for (id in everyId) {
            assertTrue(
                "$id is in one tier only",
                source.sortCapabilities(id).isEmpty() || source.clientSortCapabilities(id).isEmpty(),
            )
        }
        assertEquals("a playlist keeps its own order", emptySet<BrowseSort>(), source.clientSortCapabilities("playlist:p1"))
    }

    @Test
    fun `each view has its own search id, every one is a search container, and a plain page is not`() = runBlocking<Unit> {
        val ids = shownViews.map { source.searchContainerId("psalms", it) }
        // Folders has no search of its own: it uses the song search, the Tracks view's.
        assertEquals(source.searchContainerId("psalms", LibraryViewMode.TRACKS), source.searchContainerId("psalms", LibraryViewMode.FOLDERS))
        assertEquals("one search id per searchable view", shownViews.size - 1, ids.toSet().size)
        for (id in ids) assertTrue(id, source.isSearchContainer(id))
        assertTrue(source.isSearchContainer(source.searchContainerId("psalms")))
        for (view in shownViews) assertFalse(h.root(view), source.isSearchContainer(h.root(view)))
        assertFalse(source.isSearchContainer(h.rowId(h.root(LibraryViewMode.ALBUMS), "First")))
        // A query carrying separators and prefix lookalikes still round-trips as a search id.
        for (query in listOf("a&b/c?d=e", "artist:1", "search:x", "0")) {
            for (view in shownViews) assertTrue("$query in $view", source.isSearchContainer(source.searchContainerId(query, view)))
        }
    }

    // ------------------------------------------------------------ the roots

    @Test
    fun `Server Playlists leads the listing of every view's root`() = runBlocking<Unit> {
        for (view in shownViews) {
            val results = h.collect(h.root(view))
            val first = results.filterIsInstance<BrowsePageResult.Page>().first().containers.first()
            assertEquals("$view", "Server Playlists", first.title)
            assertTrue("$view", source.isPlaylistsContainer(first.id))
            assertEquals("$view: exactly one playlists row", 1, results.containers().count { source.isPlaylistsContainer(it.id) })
            results.completed()
        }
    }

    @Test
    fun `Albums lists every album once, Album Artists only the album artists, Artists everyone credited`() = runBlocking<Unit> {
        assertEquals(
            listOf("First", "Second", "Third"),
            h.collect(h.root(LibraryViewMode.ALBUMS)).containers().filterNot { source.isPlaylistsContainer(it.id) }.map { it.title },
        )
        assertEquals(
            listOf("Zed Performer", "Alpha Band"),
            h.collect(h.root(LibraryViewMode.ALBUM_ARTISTS)).containers().filterNot { source.isPlaylistsContainer(it.id) }.map { it.title },
        )
        assertEquals(
            listOf("Zed Performer", "Composer Only", "Alpha Band"),
            h.collect(h.root(LibraryViewMode.ARTISTS)).containers().filterNot { source.isPlaylistsContainer(it.id) }.map { it.title },
        )
        assertTrue("album artists asked of the album-artist endpoint", fake.albumArtistRequests().isNotEmpty())
        assertTrue("performers asked of the all-artists endpoint", fake.artistRequests().isNotEmpty())
    }

    @Test
    fun `an artist row of Album Artists and the same artist's row of Artists open different pages`() = runBlocking<Unit> {
        val albumArtist = h.rowId(h.root(LibraryViewMode.ALBUM_ARTISTS), "Zed Performer")
        val performer = h.rowId(h.root(LibraryViewMode.ARTISTS), "Zed Performer")
        assertNotEquals(albumArtist, performer)
    }

    @Test
    fun `Tracks gathers every song in one sweep, as tracks with disc, track number and file name`() = runBlocking<Unit> {
        fake.setSongs(
            listOf(
                Song("s1", "Binary Psalm", disc = 2, track = 5, path = "Mechanicum/Litanies/05 Binary Psalm.flac"),
                Song("s2", "No Fields"),
            ),
        )
        val results = h.collect(h.root(LibraryViewMode.TRACKS))

        val tracks = results.tracks()
        assertEquals(listOf("Binary Psalm", "No Fields"), tracks.map { it.title })
        val first = tracks.first()
        assertEquals(2, first.discNumber)
        assertEquals(5, first.trackNumber)
        assertEquals("05 Binary Psalm.flac", first.fileName)
        assertEquals(null, tracks.last().discNumber)
        assertEquals(null, tracks.last().trackNumber)
        assertEquals(null, tracks.last().fileName)
        assertEquals(2, results.completed().totalTracks)
        assertEquals("the whole library is one sweep of Audio", listOf(0), fake.starts(fake.itemsRequests("Audio")))
    }

    @Test
    fun `an empty library completes every root, and the Tracks root with no track and the playlists row alone`() = runBlocking<Unit> {
        fake.artists = emptyList()
        fake.albums = emptyList()
        fake.setSongs(emptyList())
        for (view in shownViews) {
            val results = h.collect(h.root(view))
            assertEquals("$view", emptyList<String>(), results.tracks().map { it.id })
            assertEquals("$view", listOf("Server Playlists"), results.containers().map { it.title })
            results.completed()
        }
    }

    // ------------------------------------------------------------ artist pages

    @Test
    fun `an album artist's page lists their albums and every song crediting the album artist, then completes once`() = runBlocking<Unit> {
        val page = h.rowId(h.root(LibraryViewMode.ALBUM_ARTISTS), "Zed Performer")
        fake.requests.clear()

        val results = h.collect(page)

        assertEquals(listOf("First", "Second"), results.containers().map { it.title })
        assertEquals(listOf("Opening", "Closing", "Other"), results.tracks().map { it.title })
        assertEquals(BrowsePageResult.Completed(totalTracks = 3, totalContainers = 2), results.completed())
        assertEquals("a1", fake.itemsRequests("MusicAlbum").single().let { with(fake) { it.param("AlbumArtistIds") } })
        assertEquals("a1", fake.itemsRequests("Audio").single().let { with(fake) { it.param("AlbumArtistIds") } })
    }

    @Test
    fun `a performer's page filters by every credit, not the album credit`() = runBlocking<Unit> {
        val page = h.rowId(h.root(LibraryViewMode.ARTISTS), "Composer Only")
        fake.requests.clear()

        val results = h.collect(page)

        assertEquals(listOf("First"), results.containers().map { it.title })
        assertEquals(listOf("Closing"), results.tracks().map { it.title })
        results.completed()
        val album = fake.itemsRequests("MusicAlbum").single()
        val audio = fake.itemsRequests("Audio").single()
        with(fake) {
            assertEquals("a2", album.param("ArtistIds"))
            assertEquals(null, album.param("AlbumArtistIds"))
            assertEquals("a2", audio.param("ArtistIds"))
            assertEquals(null, audio.param("AlbumArtistIds"))
        }
    }

    @Test
    fun `an album opened from an artist page lists its songs in disc and track order, with no sweep of the whole library`() = runBlocking<Unit> {
        val page = h.rowId(h.root(LibraryViewMode.ALBUM_ARTISTS), "Zed Performer")
        val album = h.collect(page).containers().first { it.title == "First" }.id
        fake.requests.clear()

        val results = h.collect(album)

        assertEquals(listOf("Opening", "Closing"), results.tracks().map { it.title })
        results.completed()
        with(fake) { assertEquals("al1", fake.itemsRequests("Audio").single().param("ParentId")) }
    }
}
