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
import com.voxmachinaaudio.player.data.db.FakeNetworkTrackWitnessDao
import com.voxmachinaaudio.player.network.jellyfin.JellyfinLibraryServer.Dir
import com.voxmachinaaudio.player.network.jellyfin.JellyfinLibraryServer.Leaf
import com.voxmachinaaudio.player.network.jellyfin.JellyfinLibraryServer.Node
import com.voxmachinaaudio.player.network.jellyfin.JellyfinLibraryServer.Song
import com.voxmachinaaudio.player.network.jellyfin.JellyfinLibraryServer.View
import com.voxmachinaaudio.player.network.library.BROWSE_STOPPED_ITEMS_CAUSE
import com.voxmachinaaudio.player.network.library.BrowsePageResult
import com.voxmachinaaudio.player.network.library.BrowseSort
import com.voxmachinaaudio.player.network.library.ContainersHeader
import com.voxmachinaaudio.player.network.library.FolderTreeResult
import com.voxmachinaaudio.player.network.library.NetworkTrack
import com.voxmachinaaudio.player.network.library.ViewOffer
import com.voxmachinaaudio.player.ui.screens.gatedClientSortKeys
import com.voxmachinaaudio.player.ui.screens.sortNetworkTracks
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * The Jellyfin Folders view over a mock server with a library tree: the offer, which libraries the
 * root counts, the one listing call a folder makes and how its mixed pages decode, paging that is
 * never cut, the folder sort, file names read from the server's path, and Play folder as one
 * subtree sweep.
 */
class JellyfinLibrarySourceFoldersTest {

    private lateinit var h: JellyfinSourceHarness
    private lateinit var dao: FakeNetworkTrackWitnessDao
    private val fake get() = h.fake
    private val source get() = h.source

    private fun song(id: String, title: String, path: String?, track: Int? = null, disc: Int? = null, created: String? = null, artist: String = "Mechanicum", album: String = "Litanies") =
        Song(id, title, path = path, track = track, disc = disc, dateCreated = created, artist = artist, album = album)

    private val loose = song("s-loose", "Loose Song", "/music/loose.flac")
    private val anthem = song("s-anthem", "Rock Anthem", "/music/Rock/02 anthem.flac")
    private val ballad = song("s-ballad", "Rock Ballad", "D:\\Music\\Rock\\01 ballad.flac")
    private val deep = song("s-deep", "Deep Cut", "/music/Rock/Band/zz deep.flac")
    private val encore = song("s-encore", "Encore", "/music/Rock/Band/Live/00 encore.flac")
    private val blue = song("s-blue", "Blue Hour", null)

    private fun libraryTree(): Map<String, List<Node>> = mapOf(
        "lib-music" to listOf(Dir("f-rock", "Rock"), Dir("f-jazz", "Jazz"), Dir("al-1", "Ritual", "MusicAlbum"), Dir("ar-1", "Mechanicum", "MusicArtist"), Leaf(loose)),
        "f-rock" to listOf(Dir("f-band", "Band"), Leaf(anthem), Leaf(ballad)),
        "f-band" to listOf(Leaf(deep), Dir("f-live", "Live")),
        "f-live" to listOf(Leaf(encore)),
        "f-jazz" to listOf(Leaf(blue)),
    )

    @Before
    fun setUp() {
        dao = FakeNetworkTrackWitnessDao()
        h = JellyfinSourceHarness(witnessDao = dao)
        fake.views = listOf(View("lib-music", "Music", "music"), View("lib-films", "Films", "movies"), View("lib-misc", "Misc", null))
        fake.tree = libraryTree()
        fake.playlists = listOf("p1" to "Evening")
    }

    @After
    fun tearDown() = h.stop()

    private fun listingRequests(): List<RecordedRequest> = fake.requests.filter { it.requestUrl!!.encodedPath == "/Items" }
    private fun RecordedRequest.q(name: String) = requestUrl!!.queryParameter(name)

    private suspend fun open(id: String, pageSize: Int = 500) = h.collect(id, pageSize)

    // ------------------------------------------------------------ the offer

    @Test
    fun `Folders is live at its own root, with no request made to decide it`() {
        val offer = source.browseViews().value[LibraryViewMode.FOLDERS]
        assertEquals(ViewOffer.Live(JellyfinLibrarySource.FOLDERS_CONTAINER_ID), offer)
        assertEquals(JellyfinLibrarySource.FOLDERS_CONTAINER_ID, h.root(LibraryViewMode.FOLDERS))
        assertTrue("an offer is never probed: ${fake.requests.map { it.path }}", fake.requests.isEmpty())
        val roots = LibraryViewMode.values().mapNotNull { (source.browseViews().value[it] as? ViewOffer.Live)?.rootContainerId }
        assertEquals("one root per live view", roots.size, roots.toSet().size)
    }

    // ------------------------------------------------------------ the root: only music libraries count

    @Test
    fun `one music library lists its contents directly, with the playlists folder first and the other libraries ignored`() = runBlocking<Unit> {
        val results = open(h.root(LibraryViewMode.FOLDERS))

        assertEquals(listOf("playlists", "folder:f-rock", "folder:f-jazz", "folder:al-1", "folder:ar-1"), results.containers().map { it.id })
        assertEquals(listOf("Loose Song"), results.tracks().map { it.title })
        assertEquals(1, results.completed().totalTracks)
        assertEquals(listOf("/UserViews", "/Items"), fake.requests.map { it.requestUrl!!.encodedPath })
        assertEquals("lib-music", listingRequests().single().q("ParentId"))
    }

    @Test
    fun `several music libraries list one row each, first, and open that library's contents`() = runBlocking<Unit> {
        fake.views = listOf(
            View("lib-music", "Music", "music"), View("lib-films", "Films", "movies"),
            View("lib-live", "Live Sets", "music"), View("lib-music", "Music again", "music"),
        )
        fake.tree = libraryTree() + ("lib-live" to listOf(Dir("f-gigs", "Gigs"), Leaf(blue)))

        val root = open(h.root(LibraryViewMode.FOLDERS))

        assertEquals(listOf("playlists", "folder:lib-music", "folder:lib-live"), root.containers().map { it.id })
        assertEquals(listOf("Music", "Live Sets"), root.containers().drop(1).map { it.title })
        assertTrue(root.tracks().isEmpty())
        root.completed()
        assertTrue("the rows come from /UserViews alone: ${fake.requests.map { it.path }}", listingRequests().isEmpty())

        val live = open("folder:lib-live")
        assertEquals(listOf("folder:f-gigs"), live.containers().map { it.id })
        assertEquals(listOf("Blue Hour"), live.tracks().map { it.title })
        assertEquals("lib-live", listingRequests().last().q("ParentId"))
        assertEquals(listOf("folder:f-rock", "folder:f-jazz", "folder:al-1", "folder:ar-1"), open("folder:lib-music").containers().map { it.id })
    }

    @Test
    fun `only CollectionType music counts, so a server with no music library completes the root empty`() = runBlocking<Unit> {
        fake.views = listOf(View("lib-films", "Films", "movies"), View("lib-misc", "Misc", null), View("lib-mv", "Videos", "musicvideos"), View("lib-up", "Loud", "Music"))

        val results = open(h.root(LibraryViewMode.FOLDERS))

        assertEquals(listOf("playlists"), results.containers().map { it.id })
        assertTrue(results.tracks().isEmpty())
        results.completed()
        assertTrue(listingRequests().isEmpty())
    }

    @Test
    fun `a fault reading the libraries is a typed error, never an empty root`() = runBlocking<Unit> {
        fake.failWhen = { it.requestUrl!!.encodedPath == "/UserViews" }

        val results = open(h.root(LibraryViewMode.FOLDERS))

        val error = results.oneTerminal() as BrowsePageResult.Error
        assertTrue(error.cause.isNotBlank())
        assertTrue(results.tracks().isEmpty())
    }

    // ------------------------------------------------------------ one call per listing

    @Test
    fun `a listing asks for its parent, explicitly not recursive, with the four item types`() = runBlocking<Unit> {
        open("folder:f-rock")

        val call = listingRequests().single()
        assertEquals("f-rock", call.q("ParentId"))
        assertEquals("false", call.q("Recursive"))
        assertEquals("Folder,MusicAlbum,MusicArtist,Audio", call.q("IncludeItemTypes"))
        assertNull("a listing is never a search", call.q("searchTerm"))
    }

    @Test
    fun `a listing and a subtree sweep both pin the same ascending SortBy on every page`() = runBlocking<Unit> {
        bigFolder(dirs = 3, songs = 9)
        fake.maxPerAnswer = 4

        open("folder:f-big", pageSize = 5)
        val listing = listingRequests().filter { it.q("Recursive") == "false" }
        fake.requests.clear()
        tree("folder:f-big")
        val sweep = listingRequests().filter { it.q("Recursive") == "true" }

        assertTrue("a listing of 12 rows is several pages: ${listing.size}", listing.size > 1)
        assertTrue("a sweep of 9 rows is several pages: ${sweep.size}", sweep.size > 1)
        for (call in listing + sweep) {
            assertEquals("SortName,DateCreated", call.q("SortBy"))
            assertEquals("Ascending", call.q("SortOrder"))
        }
    }

    @Test
    fun `the item types a folder listing asks for are exactly the types its shape check accepts`() = runBlocking<Unit> {
        open("folder:f-rock")
        val asked = listingRequests().single().q("IncludeItemTypes")!!.split(",").toSet()
        assertEquals(setOf("Folder", "MusicAlbum", "MusicArtist", "Audio"), asked)

        // Every type asked for is accepted when a row of it comes back.
        fake.tree = fake.tree + ("f-types" to asked.filter { it != "Audio" }.map { Dir("t-$it", "Row $it", it) } + Leaf(blue))
        val accepted = open("folder:f-types")
        assertEquals(asked.size - 1, accepted.containers().size)
        accepted.completed()

        // A type it did not ask for, sent anyway by a server that does not filter, is refused.
        for (outside in listOf("Season", "Playlist", "Video")) {
            fake.ignoresIncludeItemTypes = true
            fake.tree = fake.tree + ("f-outside" to listOf(Dir("t-out", "Row $outside", outside), Leaf(blue)))
            val refused = open("folder:f-outside").last()
            assertTrue("$outside is refused: $refused", refused is BrowsePageResult.Error || refused is BrowsePageResult.PartialWithError)
            assertTrue(open("folder:f-outside").tracks().isEmpty())
        }
    }

    @Test
    fun `a page of folders and songs decodes per row, and a folder opens down the tree`() = runBlocking<Unit> {
        val rock = open("folder:f-rock")

        val page = rock.filterIsInstance<BrowsePageResult.Page>().single()
        assertEquals(listOf("folder:f-band"), page.containers.map { it.id })
        assertEquals(listOf("Band"), page.containers.map { it.title })
        assertEquals(listOf("Rock Anthem", "Rock Ballad"), page.tracks.map { it.title })
        val done = rock.completed()
        assertEquals(2, done.totalTracks)
        assertEquals(1, done.totalContainers)

        val band = open("folder:f-band")
        assertEquals(listOf("folder:f-live"), band.containers().map { it.id })
        assertEquals(listOf("Deep Cut"), band.tracks().map { it.title })
        assertEquals(listOf("Encore"), open("folder:f-live").tracks().map { it.title })
        assertTrue(open("folder:f-live").containers().isEmpty())
    }

    @Test
    fun `an album and an artist folder are browse-into rows, not tracks`() = runBlocking<Unit> {
        val root = open("folder:lib-music")

        assertTrue(root.containers().map { it.id }.containsAll(listOf("folder:al-1", "folder:ar-1")))
        assertEquals(listOf("Loose Song"), root.tracks().map { it.title })
        fake.tree = fake.tree + ("al-1" to listOf(Leaf(blue)))
        assertEquals(listOf("Blue Hour"), open("folder:al-1").tracks().map { it.title })
    }

    @Test
    fun `an empty folder completes empty, an unknown one is a typed fault`() = runBlocking<Unit> {
        fake.tree = fake.tree + ("f-void" to emptyList())

        val empty = open("folder:f-void")
        assertTrue(empty.tracks().isEmpty() && empty.containers().isEmpty())
        empty.completed()

        fake.failWhen = { it.q("ParentId") == "f-rock" }
        val broken = open("folder:f-rock")
        assertTrue(broken.last() is BrowsePageResult.Error)
    }

    // ------------------------------------------------------------ paging

    /** A folder of [dirs] folders then [songs] songs, in one listing. */
    private fun bigFolder(dirs: Int, songs: Int) {
        fake.tree = fake.tree + ("f-big" to
            (0 until dirs).map { Dir("d%03d".format(it), "Dir %03d".format(it)) } +
            (0 until songs).map { Leaf(song("b%04d".format(it), "Big %04d".format(it), "/m/big/%04d.flac".format(it))) })
    }

    @Test
    fun `a folder of many pages is gathered whole, in order, with one terminal and no repeated row`() = runBlocking<Unit> {
        bigFolder(dirs = 12, songs = 13)

        val results = open("folder:f-big", pageSize = 5)

        assertEquals((0 until 12).map { "folder:d%03d".format(it) }, results.containers().map { it.id })
        assertEquals((0 until 13).map { "b%04d".format(it) }, results.tracks().map { it.id })
        assertEquals(25, results.completed().totalTracks + results.completed().totalContainers)
        assertEquals(listOf(0, 5, 10, 15, 20), with(fake) { starts(listingRequests().filter { it.q("ParentId") == "f-big" }) })
        assertTrue("every page kept to the limit", listingRequests().all { it.q("Limit") == "5" })
    }

    @Test
    fun `a folder needing more than 500 pages is not cut`() = runBlocking<Unit> {
        bigFolder(dirs = 5, songs = 520)

        val results = open("folder:f-big", pageSize = 1)

        assertEquals(5, results.containers().size)
        assertEquals(520, results.tracks().size)
        results.completed()
        assertEquals(525, listingRequests().size)
    }

    @Test
    fun `a server that declares no total ends the listing on its empty page, whole`() = runBlocking<Unit> {
        bigFolder(dirs = 3, songs = 7)
        fake.declaresTotal = false

        val results = open("folder:f-big", pageSize = 4)

        assertEquals(7, results.tracks().size)
        assertEquals(3, results.containers().size)
        results.completed()
    }

    @Test
    fun `a listing that shifts under the sweep shows no row twice and ends partial, never complete`() = runBlocking<Unit> {
        bigFolder(dirs = 10, songs = 15)
        fake.servedFrom = { type, start -> if (type == "Tree" && start == 10) 9 else start }

        val results = open("folder:f-big", pageSize = 10)

        val partial = results.partial()
        assertEquals(BROWSE_STOPPED_ITEMS_CAUSE, partial.cause)
        val ids = partial.tracks.map { it.id } + partial.containers.map { it.id }
        assertEquals(ids.size, ids.toSet().size)
        assertEquals(24, ids.size)
        val pageIds = results.pageTracks().map { it.id } + results.pageContainers().map { it.id }
        assertEquals("no page repeated a row", pageIds.size, pageIds.toSet().size)
    }

    @Test
    fun `a total above the rows the server holds ends partial with every row gathered`() = runBlocking<Unit> {
        bigFolder(dirs = 4, songs = 21)
        fake.reportedTotal = { _, total -> total + 5 }

        val results = open("folder:f-big", pageSize = 10)

        val partial = results.partial()
        assertEquals(BROWSE_STOPPED_ITEMS_CAUSE, partial.cause)
        assertEquals(21, partial.tracks.size)
        assertEquals(4, partial.containers.size)
    }

    @Test
    fun `a fault on a later page ends once, partial, with the rows gathered so far`() = runBlocking<Unit> {
        bigFolder(dirs = 0, songs = 25)
        fake.failWhen = { it.q("ParentId") == "f-big" && it.q("StartIndex") == "10" }

        val results = open("folder:f-big", pageSize = 10)

        val partial = results.partial()
        assertEquals(10, partial.tracks.size)
        assertTrue(partial.cause.isNotBlank())
    }

    @Test
    fun `a server that ignores the start index ends in the named partial, never a loop`() = runBlocking<Unit> {
        bigFolder(dirs = 0, songs = 25)
        fake.honorsStartIndex = false

        val results = open("folder:f-big", pageSize = 10)

        assertEquals(10, results.partial().tracks.size)
        assertEquals("two asks, then it stops", 2, listingRequests().size)
    }

    // ------------------------------------------------------------ sort

    private val folderKeys = setOf(
        BrowseSort.TITLE, BrowseSort.ARTIST, BrowseSort.ALBUM, BrowseSort.FILENAME, BrowseSort.TRACK, BrowseSort.RECENT, BrowseSort.OLDEST,
    )

    private fun folderIds() = listOf(JellyfinLibrarySource.FOLDERS_CONTAINER_ID, "folder:lib-music", "folder:f-rock")

    @Test
    fun `every folder listing reads the FOLDERS header, sorts on the phone with the folder keys, and is no gathered root, no search`() {
        for (id in folderIds()) {
            assertEquals(id, ContainersHeader.FOLDERS, source.containersHeader(id))
            assertEquals(id, folderKeys, source.clientSortCapabilities(id))
            assertEquals(id, emptySet<BrowseSort>(), source.sortCapabilities(id))
            assertNull("$id is not a gathered root", source.gatheredSort(id))
            assertFalse(source.isSearchContainer(id))
            assertTrue("$id is a folder listing", source.isFolderListing(id))
        }
        val others = listOf(
            JellyfinLibrarySource.ROOT_CONTAINER_ID, JellyfinLibrarySource.ARTISTS_CONTAINER_ID, JellyfinLibrarySource.ALBUM_ARTISTS_CONTAINER_ID,
            JellyfinLibrarySource.TRACKS_CONTAINER_ID, "playlists", "playlist:p1", "album:x", "artist:x", "performer:x", source.searchContainerId("q", LibraryViewMode.FOLDERS),
        )
        for (id in others) assertFalse("$id is no folder listing", source.isFolderListing(id))
        assertEquals(source.searchContainerId("x", LibraryViewMode.TRACKS), source.searchContainerId("x", LibraryViewMode.FOLDERS))
    }

    private fun numbered() {
        fake.tree = fake.tree + ("f-num" to listOf(
            Leaf(song("n1", "Alpha", "/m/01 alpha.flac", track = 1, disc = 1, created = "2024-03-01T00:00:00Z", artist = "Zed", album = "Beta Album")),
            Leaf(song("n2", "beta", "/m/02 beta.flac", track = 2, disc = 1, created = "2020-01-01T00:00:00Z", artist = "Amos", album = "Beta Album")),
            Leaf(song("n3", "Gamma", "/m/02 gamma.flac", track = 1, disc = 2, created = "2022-06-01T00:00:00Z", artist = "Mike", album = "Alpha Album")),
            Leaf(song("n4", "Delta", "/m/zz Delta.flac", disc = 1, created = "2023-01-01T00:00:00Z", artist = "Nina", album = "Gamma Album")),
        ))
    }

    private suspend fun numberedTracks() = open("folder:f-num").tracks()
    private fun List<NetworkTrack>.sortedBy(sort: BrowseSort) = sortNetworkTracks(this, sort).map { it.title }

    @Test
    fun `a folder's songs carry track number, disc number and a file name read from the server's path`() = runBlocking<Unit> {
        numbered()
        val byTitle = numberedTracks().associateBy { it.title }

        assertEquals(1, byTitle.getValue("Gamma").trackNumber)
        assertEquals(2, byTitle.getValue("Gamma").discNumber)
        assertEquals("02 gamma.flac", byTitle.getValue("Gamma").fileName)
        assertNull(byTitle.getValue("Delta").trackNumber)
    }

    @Test
    fun `the file name is the leaf of a POSIX path and of a Windows path, and none when the path is missing or ends in a separator`() = runBlocking<Unit> {
        fake.tree = fake.tree + ("f-names" to listOf(
            Leaf(song("p1", "Posix", "/srv/music/a/01 posix.flac")),
            Leaf(song("p2", "Drive", "D:\\Music\\Rock\\02 drive.flac")),
            Leaf(song("p3", "Mixed", "C:/Music\\Rock/03 mixed.flac")),
            Leaf(song("p4", "Unc", "\\\\nas\\share\\Rock\\04 unc.flac")),
            Leaf(song("p5", "NoPath", null)),
            Leaf(song("p6", "Slash", "/srv/music/dir/")),
        ))

        val byTitle = open("folder:f-names").tracks().associateBy { it.title }

        assertEquals("01 posix.flac", byTitle.getValue("Posix").fileName)
        assertEquals("02 drive.flac", byTitle.getValue("Drive").fileName)
        assertEquals("03 mixed.flac", byTitle.getValue("Mixed").fileName)
        assertEquals("04 unc.flac", byTitle.getValue("Unc").fileName)
        assertNull(byTitle.getValue("NoPath").fileName)
        assertNull(byTitle.getValue("Slash").fileName)
    }

    @Test
    fun `Title, Track, File name and the date orders sort a folder's songs, a missing number last`() = runBlocking<Unit> {
        numbered()
        val tracks = numberedTracks()

        assertEquals(listOf("Alpha", "beta", "Delta", "Gamma"), tracks.sortedBy(BrowseSort.TITLE))
        // Delta has no track number, so it is last within its disc, ahead of disc 2.
        assertEquals(listOf("Alpha", "beta", "Delta", "Gamma"), tracks.sortedBy(BrowseSort.TRACK))
        assertEquals(listOf("Alpha", "beta", "Gamma", "Delta"), tracks.sortedBy(BrowseSort.FILENAME))
        assertEquals(listOf("Alpha", "Delta", "Gamma", "beta"), tracks.sortedBy(BrowseSort.RECENT))
        assertEquals(listOf("beta", "Gamma", "Delta", "Alpha"), tracks.sortedBy(BrowseSort.OLDEST))
    }

    @Test
    fun `Artist and Album order a folder's songs by those fields`() = runBlocking<Unit> {
        numbered()
        val tracks = numberedTracks()

        assertEquals(listOf("beta", "Gamma", "Delta", "Alpha"), tracks.sortedBy(BrowseSort.ARTIST))
        assertEquals(listOf("Gamma", "Alpha", "beta", "Delta"), tracks.sortedBy(BrowseSort.ALBUM))
    }

    @Test
    fun `Track, File name and the date orders are offered where songs carry them, and pruned where none does`() = runBlocking<Unit> {
        numbered()
        val caps = source.clientSortCapabilities("folder:f-num")

        val offered = gatedClientSortKeys(true, false, caps, numberedTracks(), emptyList())
        assertTrue(offered.containsAll(setOf(BrowseSort.TITLE, BrowseSort.TRACK, BrowseSort.FILENAME, BrowseSort.RECENT, BrowseSort.OLDEST)))

        fake.tree = fake.tree + ("f-bare" to listOf(Leaf(Song("x1", "Bare One")), Leaf(Song("x2", "Bare Two"))))
        val bare = gatedClientSortKeys(true, false, source.clientSortCapabilities("folder:f-bare"), open("folder:f-bare").tracks(), emptyList())
        assertTrue(BrowseSort.TITLE in bare)
        for (pruned in listOf(BrowseSort.TRACK, BrowseSort.FILENAME, BrowseSort.OLDEST)) assertFalse("$pruned is pruned", pruned in bare)
    }

    // ------------------------------------------------------------ stamps

    @Test
    fun `a listing stamps its songs once each and its folders never`() = runBlocking<Unit> {
        open("folder:f-rock")
        open("folder:lib-music")

        assertEquals(listOf("s-anthem", "s-ballad", "s-loose"), dao.touchCalls.map { it.nativeId })
        assertEquals("02 anthem.flac", dao.touchCalls.first().locatorBasename)
        assertEquals("01 ballad.flac", dao.touchCalls[1].locatorBasename)
    }

    // ------------------------------------------------------------ Play folder

    private suspend fun tree(id: String, progress: (Int) -> Unit = {}) = source.folderTreeTracks(id, progress)

    private fun FolderTreeResult?.titles(): List<String> = (this as FolderTreeResult.Tracks).tracks.map { it.title }

    @Test
    fun `the subtree is one recursive Audio call per page under the folder, never a walk of its subfolders`() = runBlocking<Unit> {
        val result = tree("folder:f-rock")

        assertEquals(listOf("Deep Cut", "Encore", "Rock Anthem", "Rock Ballad"), result.titles().sorted())
        val calls = listingRequests()
        assertEquals(1, calls.size)
        assertEquals("f-rock", calls.single().q("ParentId"))
        assertEquals("true", calls.single().q("Recursive"))
        assertEquals("Audio", calls.single().q("IncludeItemTypes"))
        assertTrue("the subfolders are never asked: ${calls.map { it.q("ParentId") }}", calls.none { it.q("ParentId") in setOf("f-band", "f-live") })
    }

    @Test
    fun `the subtree pages to completion, counting its progress, with no cap`() = runBlocking<Unit> {
        fake.maxPerAnswer = 2
        val seen = mutableListOf<Int>()

        val result = tree("folder:f-rock") { seen += it }

        assertEquals(4, (result as FolderTreeResult.Tracks).tracks.size)
        assertEquals(listOf(0, 2), with(fake) { starts(listingRequests()) })
        assertEquals(listOf(2, 4), seen)
    }

    @Test
    fun `a subtree over 1000 songs is gathered whole in pages of 500`() = runBlocking<Unit> {
        fake.tree = fake.tree + ("f-huge" to (0 until 1_203).map { Leaf(song("h%04d".format(it), "Huge %04d".format(it), "/m/h/%04d.flac".format(it))) })

        val result = tree("folder:f-huge") as FolderTreeResult.Tracks

        assertEquals(1_203, result.tracks.size)
        assertEquals(1_203, result.tracks.map { it.id }.toSet().size)
        assertEquals(listOf(0, 500, 1000), with(fake) { starts(listingRequests()) })
        assertEquals("every song stamped once", 1_203, dao.touchCalls.map { it.nativeId }.toSet().size)
    }

    @Test
    fun `a subtree's songs are stamped, and a folder with no song gives an empty result`() = runBlocking<Unit> {
        tree("folder:f-rock")
        assertEquals(setOf("s-deep", "s-encore", "s-anthem", "s-ballad"), dao.touchCalls.map { it.nativeId }.toSet())

        fake.tree = fake.tree + ("f-void" to listOf(Dir("f-void2", "Inner"))) + ("f-void2" to emptyList())
        assertTrue((tree("folder:f-void") as FolderTreeResult.Tracks).tracks.isEmpty())
    }

    @Test
    fun `a subtree stopped midway is Failed with the cause and no track`() = runBlocking<Unit> {
        fake.maxPerAnswer = 2
        fake.failWhen = { it.q("StartIndex") == "2" }

        val failed = tree("folder:f-rock") as FolderTreeResult.Failed

        assertTrue(failed.cause.isNotBlank())
    }

    @Test
    fun `a subtree on a server that ignores the offset, or shifts under the sweep, is Failed and never a loop`() = runBlocking<Unit> {
        fake.maxPerAnswer = 2
        fake.honorsStartIndex = false
        assertTrue(tree("folder:f-rock") is FolderTreeResult.Failed)
        assertEquals("two asks, then it stops", 2, listingRequests().size)

        fake.honorsStartIndex = true
        fake.requests.clear()
        fake.maxPerAnswer = 2
        fake.servedFrom = { type, start -> if (type == "Tree" && start == 2) 1 else start }
        assertTrue(tree("folder:f-rock") is FolderTreeResult.Failed)
    }

    @Test
    fun `the Folders root and every other id have no tree`() = runBlocking<Unit> {
        for (id in listOf(JellyfinLibrarySource.FOLDERS_CONTAINER_ID, "playlists", "playlist:p1", "album:x", "artist:x", "tracks", "0", source.searchContainerId("q", LibraryViewMode.FOLDERS))) {
            assertNull(id, tree(id))
        }
        assertTrue(fake.requests.isEmpty())
    }

    @Test
    fun `a music library the user hid from My Media is listed at the Folders root`() = runBlocking<Unit> {
        fake.views = listOf(View("lib-films", "Films", "movies"))
        fake.hiddenViews = listOf(View("lib-music", "Music", "music"))

        val results = open(h.root(LibraryViewMode.FOLDERS))

        assertEquals("the hidden library is the one music library, so its contents list directly", listOf("playlists", "folder:f-rock", "folder:f-jazz", "folder:al-1", "folder:ar-1"), results.containers().map { it.id })
        assertEquals("true", fake.requests.first { it.requestUrl!!.encodedPath == "/UserViews" }.q("includeHidden"))
        assertEquals("lib-music", listingRequests().single().q("ParentId"))
    }
}
