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

package com.voxmachinaaudio.player.network.plex

import com.voxmachinaaudio.player.data.LibraryViewMode
import com.voxmachinaaudio.player.network.library.BrowsePageResult
import com.voxmachinaaudio.player.network.library.BrowseSort
import com.voxmachinaaudio.player.network.library.GreyedReason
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
 * The Plex source's browse views over a mock server: which views are offered and where each
 * opens, one music section against several, the sort tiers of each listing, and what each root
 * and each artist page lists.
 */
class PlexLibrarySourceViewsTest {

    private lateinit var h: PlexSourceHarness
    private val source get() = h.source
    private val fake get() = h.fake

    @Before
    fun setUp() {
        h = PlexSourceHarness()
        fake.musicFixture()
    }

    @After
    fun tearDown() = h.stop()

    private fun List<com.voxmachinaaudio.player.network.library.NetworkContainer>.rows() = filterNot { source.isPlaylistsContainer(it.id) }

    // ------------------------------------------------------------ the offers

    @Test
    fun `Albums, Album Artists and Tracks are live, each at a root of its own`() {
        val offers = h.settledOffers()
        val live = listOf(LibraryViewMode.ALBUMS, LibraryViewMode.ALBUM_ARTISTS, LibraryViewMode.TRACKS)
        for (view in live) assertTrue("$view is live: ${offers[view]}", offers[view] is ViewOffer.Live)
        assertEquals("one root per view", live.size, live.map { h.root(it) }.toSet().size)
    }

    @Test
    fun `Artists is greyed with the no-performer-roles reason, since Plex does not separate performers`() {
        assertEquals(ViewOffer.Greyed(GreyedReason.NO_PERFORMER_ROLES), h.settledOffers()[LibraryViewMode.ARTISTS])
    }

    @Test
    fun `Folders is not live, and choosing a view never asks the server for a folder listing`() {
        val folders = h.settledOffers()[LibraryViewMode.FOLDERS]
        assertFalse("Folders offer: $folders", folders is ViewOffer.Live)
        println("PLEX-FOLDERS-OFFER: $folders")
        assertTrue(fake.requests.none { it.path!!.contains("/folder") })
    }

    @Test
    fun `a view chosen before, but greyed here, falls back to Albums, and a fresh install opens on Albums`() {
        val offers = h.settledOffers()
        val albums = ResolvedNetworkView(LibraryViewMode.ALBUMS, h.root(LibraryViewMode.ALBUMS))
        assertEquals(albums, resolveNetworkEntryView(LibraryViewMode.ARTISTS, offers))
        assertEquals(albums, resolveNetworkEntryView(LibraryViewMode.FOLDERS, offers))
        assertEquals(albums, resolveNetworkEntryView(LibraryViewMode.ALBUMS, offers))
        for (view in listOf(LibraryViewMode.ALBUM_ARTISTS, LibraryViewMode.TRACKS)) {
            assertEquals(ResolvedNetworkView(view, h.root(view)), resolveNetworkEntryView(view, offers))
        }
    }

    // ------------------------------------------------------------ one music section against several

    @Test
    fun `one music section opens its view directly, and a movie section beside it is never offered`() = runBlocking<Unit> {
        fake.sections = listOf(PlexLibraryServer.Section("1", "Music"), PlexLibraryServer.Section("9", "Films", "movie"))

        val albums = h.collect(h.root(LibraryViewMode.ALBUMS))

        assertEquals(listOf("First", "Second", "Third"), albums.containers().rows().map { it.title })
        albums.completed()
        assertEquals(listOf("1"), fake.requests.filter { it.pathOnly().endsWith("/all") }.map { it.pathOnly().split("/")[3] }.distinct())
        val tracks = h.collect(h.root(LibraryViewMode.TRACKS))
        assertEquals(4, tracks.tracks().size)
        assertTrue("Tracks opens the song list itself, with no section row", tracks.containers().rows().isEmpty())
    }

    @Test
    fun `several music sections show a row per section, then the view inside, and never ask another section`() = runBlocking<Unit> {
        fake.secondSection()
        for (view in listOf(LibraryViewMode.ALBUMS, LibraryViewMode.ALBUM_ARTISTS, LibraryViewMode.TRACKS)) {
            val root = h.collect(h.root(view))
            assertEquals("$view: one row per music section, no movie section", listOf("Music", "Live Sets"), root.containers().rows().map { it.title })
            assertTrue("$view: the root lists no song", root.tracks().isEmpty())
            root.completed()
        }
        fake.requests.clear()

        val live = h.rowId(h.root(LibraryViewMode.ALBUMS), "Live Sets")
        val albums = h.collect(live)
        assertEquals(listOf("Gigs"), albums.containers().rows().map { it.title })
        albums.completed()
        assertTrue("only section 2 was asked: ${fake.requests.map { it.path }}", fake.requests.filter { it.pathOnly().endsWith("/all") }.all { it.pathOnly() == "/library/sections/2/all" })
        assertTrue(fake.allRequests("9", section = "2").isNotEmpty())

        val music = h.rowId(h.root(LibraryViewMode.ALBUMS), "Music")
        fake.requests.clear()
        assertEquals(listOf("First", "Second", "Third"), h.collect(music).containers().rows().map { it.title })
        assertTrue(fake.requests.filter { it.pathOnly().endsWith("/all") }.all { it.pathOnly() == "/library/sections/1/all" })

        val liveTracks = h.collect(h.rowId(h.root(LibraryViewMode.TRACKS), "Live Sets"))
        assertEquals(listOf("Encore", "Soundcheck"), liveTracks.tracks().map { it.title }.sorted())
        liveTracks.completed()
        val liveArtists = h.collect(h.rowId(h.root(LibraryViewMode.ALBUM_ARTISTS), "Live Sets"))
        assertEquals(listOf("Gig Band"), liveArtists.containers().rows().map { it.title })
    }

    // ------------------------------------------------------------ the roots

    @Test
    fun `Albums lists every album once, Album Artists the artists, Tracks every song, each from its own listing`() = runBlocking<Unit> {
        assertEquals(listOf("First", "Second", "Third"), h.collect(h.root(LibraryViewMode.ALBUMS)).containers().rows().map { it.title })
        assertEquals(listOf("Zed Performer", "Alpha Band"), h.collect(h.root(LibraryViewMode.ALBUM_ARTISTS)).containers().rows().map { it.title })
        assertEquals(listOf("Opening", "Closing", "Other", "Third Song"), h.collect(h.root(LibraryViewMode.TRACKS)).tracks().map { it.title })
        assertTrue(fake.allRequests("9").isNotEmpty())
        assertTrue(fake.allRequests("8").isNotEmpty())
        assertTrue(fake.allRequests("10").isNotEmpty())
    }

    @Test
    fun `Server Playlists leads the listing of every live view's root`() = runBlocking<Unit> {
        for (view in listOf(LibraryViewMode.ALBUMS, LibraryViewMode.ALBUM_ARTISTS, LibraryViewMode.TRACKS)) {
            val results = h.collect(h.root(view))
            val first = results.filterIsInstance<BrowsePageResult.Page>().first().containers.first()
            assertEquals("$view", "Server Playlists", first.title)
            assertTrue("$view", source.isPlaylistsContainer(first.id))
            assertEquals("$view: exactly one playlists row", 1, results.containers().count { source.isPlaylistsContainer(it.id) })
            results.completed()
        }
    }

    @Test
    fun `an empty section completes every root, with the playlists row alone`() = runBlocking<Unit> {
        fake.library.artists = emptyList()
        fake.library.albums = emptyList()
        fake.library.setSongs(emptyList())
        for (view in listOf(LibraryViewMode.ALBUMS, LibraryViewMode.ALBUM_ARTISTS, LibraryViewMode.TRACKS)) {
            val results = h.collect(h.root(view))
            assertEquals("$view", emptyList<String>(), results.tracks().map { it.id })
            assertEquals("$view", listOf("Server Playlists"), results.containers().map { it.title })
            results.completed()
        }
    }

    // ------------------------------------------------------------ sort tiers and gathering

    @Test
    fun `the Tracks root gathers in title order, an artist page gathers whole, an album page is not gathered`() = runBlocking<Unit> {
        val artistPage = h.rowId(h.root(LibraryViewMode.ALBUM_ARTISTS), "Zed Performer")
        val albumPage = h.rowId(h.root(LibraryViewMode.ALBUMS), "First")
        assertTrue(source.isArtistPage(artistPage))
        assertEquals(BrowseSort.TITLE, source.gatheredSort(artistPage))
        assertFalse(source.isArtistPage(albumPage))
        assertFalse(source.isArtistPage(h.root(LibraryViewMode.TRACKS)))
        assertEquals(BrowseSort.TITLE, source.gatheredSort(h.root(LibraryViewMode.TRACKS)))
        assertEquals(null, source.gatheredSort(albumPage))
        assertEquals(null, source.gatheredSort("playlists"))
    }

    @Test
    fun `an artist page sorts on the phone, an album page has no sort chip, and no listing is in both tiers`() = runBlocking<Unit> {
        val artistPage = h.rowId(h.root(LibraryViewMode.ALBUM_ARTISTS), "Zed Performer")
        val albumPage = h.rowId(h.root(LibraryViewMode.ALBUMS), "First")

        assertEquals("server tier of the artist page", emptySet<BrowseSort>(), source.sortCapabilities(artistPage))
        assertTrue("client tier of the artist page", BrowseSort.TITLE in source.clientSortCapabilities(artistPage))
        assertEquals(emptySet<BrowseSort>(), source.sortCapabilities(albumPage))
        assertEquals("an album lists in disc and track order", emptySet<BrowseSort>(), source.clientSortCapabilities(albumPage))
        assertEquals("a playlist keeps its own order", emptySet<BrowseSort>(), source.clientSortCapabilities("playlist:p1"))
        for (id in listOf(h.root(LibraryViewMode.ALBUMS), h.root(LibraryViewMode.ALBUM_ARTISTS), h.root(LibraryViewMode.TRACKS), artistPage, albumPage, "playlists", "playlist:p1")) {
            assertTrue("$id is in one tier only", source.sortCapabilities(id).isEmpty() || source.clientSortCapabilities(id).isEmpty())
        }
    }

    @Test
    fun `each searchable view has its own search id, every one is a search container, and a plain page is not`() = runBlocking<Unit> {
        val views = listOf(LibraryViewMode.ALBUMS, LibraryViewMode.ALBUM_ARTISTS, LibraryViewMode.TRACKS)
        val ids = views.map { source.searchContainerId("psalms", it) }
        assertEquals("one search id per searchable view", views.size, ids.toSet().size)
        for (id in ids) assertTrue(id, source.isSearchContainer(id))
        for (view in views) assertFalse(h.root(view), source.isSearchContainer(h.root(view)))
        assertFalse(source.isSearchContainer(h.rowId(h.root(LibraryViewMode.ALBUMS), "First")))
        for (query in listOf("a&b/c?d=e", "artist:1", "search:x", "0")) {
            for (view in views) assertTrue("$query in $view", source.isSearchContainer(source.searchContainerId(query, view)))
        }
        assertNotEquals(source.searchContainerId("q", LibraryViewMode.ALBUMS), source.searchContainerId("q", LibraryViewMode.TRACKS))
    }

    // ------------------------------------------------------------ artist pages

    @Test
    fun `an artist page lists the artist's albums, then each album's songs, and completes once`() = runBlocking<Unit> {
        val page = h.rowId(h.root(LibraryViewMode.ALBUM_ARTISTS), "Zed Performer")
        fake.requests.clear()

        val results = h.collect(page)

        assertEquals(listOf("First", "Second"), results.containers().map { it.title })
        assertEquals(listOf("Opening", "Closing", "Other"), results.tracks().map { it.title })
        assertEquals(BrowsePageResult.Completed(totalTracks = 3, totalContainers = 2), results.completed())
        assertEquals("the artist's albums, then one call per album: ${fake.childrenRequests().map { it.path }}", 3, fake.childrenRequests().size)
        assertTrue(fake.childrenRequests().first().pathOnly().contains("ar1"))
        assertTrue("only documented routes", fake.forbiddenRequests().isEmpty())
    }

    @Test
    fun `an album opened from an artist page lists its songs in disc and track order`() = runBlocking<Unit> {
        val page = h.rowId(h.root(LibraryViewMode.ALBUM_ARTISTS), "Zed Performer")
        val album = h.collect(page).containers().first { it.title == "First" }.id
        fake.requests.clear()

        val results = h.collect(album)

        assertEquals(listOf("Opening", "Closing"), results.tracks().map { it.title })
        results.completed()
        assertEquals(1, fake.childrenRequests().size)
    }
}
