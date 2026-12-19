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

import com.voxmachinaaudio.player.data.LibraryViewMode
import com.voxmachinaaudio.player.network.jellyfin.JellyfinApiClient
import com.voxmachinaaudio.player.network.jellyfin.JellyfinLibrarySource
import com.voxmachinaaudio.player.network.library.BrowsePageResult
import com.voxmachinaaudio.player.network.library.BrowseSort
import com.voxmachinaaudio.player.network.library.LibrarySource
import com.voxmachinaaudio.player.network.plex.PlexLibraryServer
import com.voxmachinaaudio.player.network.plex.PlexSourceHarness
import com.voxmachinaaudio.player.network.plex.completed
import com.voxmachinaaudio.player.network.plex.containers
import com.voxmachinaaudio.player.network.plex.musicFixture
import com.voxmachinaaudio.player.network.plex.secondSection
import com.voxmachinaaudio.player.network.subsonic.SubsonicApiClient
import com.voxmachinaaudio.player.network.subsonic.SubsonicLibrarySource
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Which containers carry a Play All row ([playRowKind]) and how the row shows ([playRowState],
 * [canPlayTracks]), over a table of container ids on each lane's real source: roots, section
 * containers, artist and performer pages, album pages, playlists, folders and every search tag.
 */
class NetworkPlayRowTest {

    private val http = OkHttpClient()
    private val subsonic = SubsonicLibrarySource(SubsonicApiClient("http://localhost:1", http), "sub", "Subsonic")
    private val jellyfin = JellyfinLibrarySource(JellyfinApiClient("http://localhost:1", http), "jf", "Jellyfin")

    /** A lane that answers only the interface defaults, as the DLNA lane does. */
    private object Defaults : LibrarySource {
        override val serverId = "dlna"
        override val friendlyName = "DLNA"
        override fun browseTracks(containerId: String, requestedPageSize: Int, sort: BrowseSort): Flow<BrowsePageResult> =
            throw UnsupportedOperationException()
        override fun sortCapabilities(containerId: String): Set<BrowseSort> = emptySet()
        override fun supportsSearch(): Boolean = false
    }

    private fun assertKinds(source: LibrarySource, lane: String, table: Map<PlayRowKind, List<String>>) {
        for ((kind, ids) in table) {
            for (id in ids) assertEquals("$lane `$id`", kind, playRowKind(source, id))
        }
    }

    @Test
    fun `Subsonic gives the row to the Tracks view, album pages and artist pages only`() {
        val performer = SubsonicLibrarySource.PERFORMER_PREFIX + SubsonicLibrarySource.lengthPrefixed("p1", "Name")
        assertKinds(
            subsonic, "Subsonic",
            mapOf(
                PlayRowKind.TRACKS_VIEW to listOf("tracks"),
                PlayRowKind.ALBUM_PAGE to listOf("album:1", "album:al-Box"),
                PlayRowKind.ARTIST_PAGE to listOf("artist:1", performer),
                PlayRowKind.NONE to listOf(
                    "0", "artists", "performers", "playlists", "playlist:1", "folders", "musicfolder:1", "dir:rock", "dir:rock/band",
                    "search:t:x", "search:ar:x", "search:aa:x", "search:al:x", "search:x", "",
                ),
            ),
        )
    }

    @Test
    fun `Jellyfin gives the row to the Tracks view, album pages and artist pages only`() {
        assertKinds(
            jellyfin, "Jellyfin",
            mapOf(
                PlayRowKind.TRACKS_VIEW to listOf("tracks"),
                PlayRowKind.ALBUM_PAGE to listOf("album:1"),
                PlayRowKind.ARTIST_PAGE to listOf("artist:1", "performer:1"),
                PlayRowKind.NONE to listOf(
                    "0", "albumartists", "artists", "playlists", "playlist:1", "folders", "folder:1",
                    jellyfin.searchContainerId("x"), jellyfin.searchContainerId("x", LibraryViewMode.ALBUMS),
                    jellyfin.searchContainerId("x", LibraryViewMode.ALBUM_ARTISTS), jellyfin.searchContainerId("x", LibraryViewMode.ARTISTS),
                    jellyfin.searchContainerId("x", LibraryViewMode.TRACKS),
                ),
            ),
        )
    }

    @Test
    fun `DLNA, answering only the defaults, has no Play All row anywhere`() {
        for (id in listOf("0", "tracks", "album:1", "artist:1", "playlists", "folders", "search:x", "12345", "")) {
            assertEquals("DLNA `$id`", PlayRowKind.NONE, playRowKind(Defaults, id))
        }
    }

    @Test
    fun `Plex with one music library gives the row to its Tracks view, album pages and artist pages only`() = runBlocking<Unit> {
        val h = PlexSourceHarness(serverId = "plex-playrow-one")
        try {
            h.fake.musicFixture()
            val source = h.source
            // The roots are browsed once, as the screen does, so the source has learned the library count.
            for (view in listOf(LibraryViewMode.ALBUMS, LibraryViewMode.ALBUM_ARTISTS, LibraryViewMode.TRACKS)) h.collect(h.root(view)).completed()
            assertKinds(
                source, "Plex one library",
                mapOf(
                    PlayRowKind.TRACKS_VIEW to listOf(h.root(LibraryViewMode.TRACKS), "sectiontracks:1"),
                    PlayRowKind.ALBUM_PAGE to listOf("album:al1"),
                    PlayRowKind.ARTIST_PAGE to listOf("artist:ar1"),
                    PlayRowKind.NONE to listOf(
                        h.root(LibraryViewMode.ALBUMS), h.root(LibraryViewMode.ALBUM_ARTISTS), "sectionalbums:1", "sectionartists:1",
                        "playlists", "playlist:p1", "folders", "sectionfolders:1", "folder:/m/alpha",
                        source.searchContainerId("x"), source.searchContainerId("x", LibraryViewMode.TRACKS),
                        source.searchContainerId("x", LibraryViewMode.ALBUMS), source.searchContainerId("x", LibraryViewMode.ALBUM_ARTISTS),
                        source.searchContainerId("x", LibraryViewMode.FOLDERS),
                    ),
                ),
            )
        } finally {
            h.stop()
        }
    }

    @Test
    fun `Plex with several music libraries has no row on the library-row roots, and one inside each library's Tracks list`() = runBlocking<Unit> {
        val h = PlexSourceHarness(serverId = "plex-playrow-several")
        try {
            h.fake.musicFixture()
            h.fake.secondSection()
            val source = h.source
            val tracksRoot = h.root(LibraryViewMode.TRACKS)
            val rowsOfTracksRoot = h.collect(tracksRoot).also { it.completed() }.containers().filterNot { source.isPlaylistsContainer(it.id) }
            assertEquals("one row per library on the Tracks root", listOf("Music", "Live Sets"), rowsOfTracksRoot.map { it.title })
            for (view in listOf(LibraryViewMode.ALBUMS, LibraryViewMode.ALBUM_ARTISTS, LibraryViewMode.TRACKS)) {
                val root = h.root(view)
                h.collect(root).completed()
                assertEquals("several-library $view root", PlayRowKind.NONE, playRowKind(source, root))
            }
            for (row in rowsOfTracksRoot) {
                assertEquals("inside library `${row.title}` (${row.id})", PlayRowKind.TRACKS_VIEW, playRowKind(source, row.id))
            }
            val albumsRows = h.collect(h.root(LibraryViewMode.ALBUMS)).containers().filterNot { source.isPlaylistsContainer(it.id) }
            for (row in albumsRows) assertEquals("Albums section `${row.id}`", PlayRowKind.NONE, playRowKind(source, row.id))
            val artistRows = h.collect(h.root(LibraryViewMode.ALBUM_ARTISTS)).containers().filterNot { source.isPlaylistsContainer(it.id) }
            for (row in artistRows) assertEquals("Album Artists section `${row.id}`", PlayRowKind.NONE, playRowKind(source, row.id))
            assertEquals(PlayRowKind.ALBUM_PAGE, playRowKind(source, "album:al1"))
            assertEquals(PlayRowKind.ARTIST_PAGE, playRowKind(source, "artist:ar1"))
            assertEquals(PlayRowKind.NONE, playRowKind(source, source.searchContainerId("x", LibraryViewMode.TRACKS)))
        } finally {
            h.stop()
        }
    }

    @Test
    fun `a Plex Folders root keeps no row whether one library or several`() = runBlocking<Unit> {
        val h = PlexSourceHarness(serverId = "plex-playrow-folders")
        try {
            h.fake.musicFixture()
            h.fake.secondSection()
            assertEquals(PlayRowKind.NONE, playRowKind(h.source, "folders"))
            assertEquals(PlayRowKind.NONE, playRowKind(h.source, "sectionfolders:1"))
        } finally {
            h.stop()
        }
    }

    // ---------------------------------------------------------------- the gate

    @Test
    fun `canPlayTracks is true only for a complete, whole, settled, non-empty listing`() {
        for (complete in listOf(false, true)) for (partial in listOf(false, true)) for (gathering in listOf(false, true)) for (has in listOf(false, true)) {
            assertEquals(
                "complete=$complete partial=$partial gathering=$gathering has=$has",
                complete && !partial && !gathering && has,
                canPlayTracks(complete, partial, gathering, has),
            )
        }
    }

    private val newKinds = listOf(PlayRowKind.TRACKS_VIEW, PlayRowKind.ALBUM_PAGE)

    @Test
    fun `no state of any kind is enabled unless the listing is complete, not partial, not gathering and non-empty`() {
        for (kind in PlayRowKind.values()) for (complete in listOf(false, true)) for (partial in listOf(false, true))
            for (error in listOf(false, true)) for (gathering in listOf(false, true)) for (count in listOf(0, 1, 5)) {
                val state = playRowState(kind, complete, partial, error, gathering, count)
                val allowed = kind != PlayRowKind.NONE && complete && !partial && !gathering && count > 0
                assertEquals("$kind complete=$complete partial=$partial error=$error gathering=$gathering count=$count", allowed, state == PlayRowState.ENABLED)
            }
    }

    @Test
    fun `the Tracks view and the album page row is greyed while loading or gathering, from the first frame`() {
        for (kind in newKinds) {
            assertEquals("$kind before the first page", PlayRowState.DISABLED, playRowState(kind, false, false, false, false, 0))
            assertEquals("$kind while loading with rows", PlayRowState.DISABLED, playRowState(kind, false, false, false, false, 40))
            assertEquals("$kind while gathering", PlayRowState.DISABLED, playRowState(kind, false, false, false, true, 500))
            assertEquals("$kind gathering with nothing yet", PlayRowState.DISABLED, playRowState(kind, false, false, false, true, 0))
        }
    }

    @Test
    fun `the Tracks view and the album page row lights on completion with tracks`() {
        for (kind in newKinds) assertEquals(kind.name, PlayRowState.ENABLED, playRowState(kind, true, false, false, false, 12))
    }

    @Test
    fun `the Tracks view and the album page row is dropped when the list completes empty or ends in an error`() {
        for (kind in newKinds) {
            assertEquals("$kind completes empty", PlayRowState.HIDDEN, playRowState(kind, true, false, false, false, 0))
            assertEquals("$kind errors before any row", PlayRowState.HIDDEN, playRowState(kind, false, false, true, false, 0))
            assertEquals("$kind errors with rows", PlayRowState.HIDDEN, playRowState(kind, false, false, true, false, 30))
        }
    }

    @Test
    fun `a partial listing keeps the Tracks view and album page row greyed, never lit`() {
        for (kind in newKinds + PlayRowKind.ARTIST_PAGE) {
            assertEquals("$kind partial", PlayRowState.DISABLED, playRowState(kind, false, true, false, false, 30))
            assertEquals("$kind partial and complete flag", PlayRowState.DISABLED, playRowState(kind, true, true, false, false, 30))
        }
        assertEquals(PlayRowState.HIDDEN, playRowState(PlayRowKind.NONE, false, true, false, false, 30))
    }

    @Test
    fun `the artist page keeps its row drawn, greyed until the list is whole`() {
        assertEquals(PlayRowState.DISABLED, playRowState(PlayRowKind.ARTIST_PAGE, false, false, false, true, 0))
        assertEquals(PlayRowState.DISABLED, playRowState(PlayRowKind.ARTIST_PAGE, false, true, false, false, 4))
        assertEquals(PlayRowState.DISABLED, playRowState(PlayRowKind.ARTIST_PAGE, true, false, false, false, 0))
        assertEquals(PlayRowState.ENABLED, playRowState(PlayRowKind.ARTIST_PAGE, true, false, false, false, 4))
    }

    @Test
    fun `a container with no row is hidden whatever the state`() {
        for (complete in listOf(false, true)) for (count in listOf(0, 9)) {
            assertEquals(PlayRowState.HIDDEN, playRowState(PlayRowKind.NONE, complete, false, false, false, count))
        }
    }

    // ---------------------------------------------------------------- the queue label

    private fun label(source: LibrarySource, vararg stack: Pair<String, String>): String? =
        networkQueueLabel(source, stack.toList(), playRowKind(source, stack.last().first))

    private val root = "0" to "Browse"

    private fun assertLabels(source: LibrarySource, lane: String, named: List<List<Pair<String, String>>>, unnamed: List<List<Pair<String, String>>>) {
        for (stack in named) assertEquals("$lane ${stack.map { it.first }}", stack.last().second, label(source, *stack.toTypedArray()))
        for (stack in unnamed) assertEquals("$lane ${stack.map { it.first }}", null, label(source, *stack.toTypedArray()))
    }

    @Test
    fun `Subsonic names the queue after an album, artist, folder at any depth and playlist, and after nothing else`() {
        assertLabels(
            subsonic, "Subsonic",
            named = listOf(
                listOf(root, "album:1" to "Psalms"),
                listOf(root, "artist:1" to "Mechanicum"),
                listOf(root, "artists" to "Artists", "artist:1" to "Mechanicum"),
                listOf(root, "folders" to "Folders", "musicfolder:1" to "Music"),
                listOf(root, "folders" to "Folders", "musicfolder:1" to "Music", "dir:rock" to "Rock", "dir:rock/band" to "Band"),
                listOf(root, "playlists" to "Server Playlists", "playlist:x" to "Evening"),
            ),
            unnamed = listOf(
                listOf("tracks" to "Browse"), listOf(root), listOf("artists" to "Browse"), listOf("folders" to "Browse"),
                listOf(root, "playlists" to "Server Playlists"),
                listOf(root, "search:t:x" to "Search"), listOf(root, "search:al:x" to "Search"), listOf("tracks" to "Browse", "search:t:x" to "Search"),
            ),
        )
    }

    @Test
    fun `Jellyfin names the queue after an album, artist, folder at any depth and playlist, and after nothing else`() {
        assertLabels(
            jellyfin, "Jellyfin",
            named = listOf(
                listOf(root, "album:1" to "Psalms"),
                listOf(root, "artist:1" to "Mechanicum"),
                listOf(root, "performer:1" to "Guest"),
                listOf("folders" to "Browse", "folder:1" to "Music"),
                listOf("folders" to "Browse", "folder:1" to "Music", "folder:2" to "Rock"),
                listOf(root, "playlists" to "Server Playlists", "playlist:x" to "Evening"),
            ),
            unnamed = listOf(
                listOf("tracks" to "Browse"), listOf(root), listOf("albumartists" to "Browse"), listOf("artists" to "Browse"), listOf("folders" to "Browse"),
                listOf(root, "playlists" to "Server Playlists"),
                listOf(root, jellyfin.searchContainerId("x") to "Search"), listOf("tracks" to "Browse", jellyfin.searchContainerId("x", LibraryViewMode.TRACKS) to "Search"),
            ),
        )
    }

    @Test
    fun `Plex names the queue after an album, artist, folder at any depth and playlist, and after nothing else`() = runBlocking<Unit> {
        val h = PlexSourceHarness(serverId = "plex-label")
        try {
            h.fake.musicFixture()
            val source = h.source
            for (view in listOf(LibraryViewMode.ALBUMS, LibraryViewMode.ALBUM_ARTISTS, LibraryViewMode.TRACKS)) h.collect(h.root(view)).completed()
            assertLabels(
                source, "Plex",
                named = listOf(
                    listOf(root, "album:al1" to "First"),
                    listOf(h.root(LibraryViewMode.ALBUM_ARTISTS) to "Browse", "artist:ar1" to "Zed Performer"),
                    listOf("folders" to "Browse", "folder:/m/alpha" to "alpha"),
                    listOf("folders" to "Browse", "sectionfolders:1" to "Music", "folder:/m/alpha" to "alpha", "folder:/m/alpha/deep" to "deep"),
                    listOf(root, "playlists" to "Server Playlists", "playlist:p1" to "Evening"),
                ),
                unnamed = listOf(
                    listOf(h.root(LibraryViewMode.TRACKS) to "Browse"), listOf(root), listOf(h.root(LibraryViewMode.ALBUM_ARTISTS) to "Browse"),
                    listOf(h.root(LibraryViewMode.TRACKS) to "Browse", "sectiontracks:1" to "Browse"),
                    listOf("folders" to "Browse"), listOf(root, "playlists" to "Server Playlists"),
                    listOf(root, source.searchContainerId("x", LibraryViewMode.TRACKS) to "Search"),
                    listOf(root, source.searchContainerId("x", LibraryViewMode.ALBUMS) to "Search"),
                ),
            )
        } finally {
            h.stop()
        }
    }

    @Test
    fun `a lane answering only the defaults names the queue after nothing`() {
        assertLabels(
            Defaults, "DLNA", named = emptyList(),
            unnamed = listOf(listOf(root), listOf(root, "album:1" to "Psalms"), listOf(root, "12" to "Folder", "13" to "Deeper"), listOf("tracks" to "Browse")),
        )
    }
}
