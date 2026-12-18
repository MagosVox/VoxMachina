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



package com.voxmachinaaudio.player.network.subsonic

import com.voxmachinaaudio.player.data.LibraryViewMode
import com.voxmachinaaudio.player.data.db.AttestationSource
import com.voxmachinaaudio.player.data.db.FakeServerEndpointDossierDao
import com.voxmachinaaudio.player.data.db.ServerLane
import com.voxmachinaaudio.player.network.credential.CredentialProviderRegistry
import com.voxmachinaaudio.player.network.library.BrowsePageResult
import com.voxmachinaaudio.player.network.library.BrowseSort
import com.voxmachinaaudio.player.ui.screens.gatedClientSortKeys
import com.voxmachinaaudio.player.ui.screens.sortNetworkTracks
import com.voxmachinaaudio.player.network.library.ContainersHeader
import com.voxmachinaaudio.player.network.library.GreyedReason
import com.voxmachinaaudio.player.network.library.NetworkContainer
import com.voxmachinaaudio.player.network.library.NetworkTrack
import com.voxmachinaaudio.player.network.library.ViewOffer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.atomic.AtomicBoolean

/**
 * The Subsonic Folders view over a mock server with a folder tree: the real-folders check and the
 * offer it settles (live on a server with real folders, greyed on one whose tree repeats Artists and
 * Albums), the Folders root, and the mixed folder-and-track directory walk.
 */
class SubsonicLibrarySourceFoldersTest {

    private val serverId = "folders-server"
    private val foldersClass = "subsonic-real-folders"
    private lateinit var server: FoldersServer
    private lateinit var dao: FakeServerEndpointDossierDao
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val trustChanged = mutableListOf<String>()

    @Before
    fun setUp() {
        server = FoldersServer()
        dao = FakeServerEndpointDossierDao()
    }

    @After
    fun tearDown() {
        scope.cancel()
        CredentialProviderRegistry.resetForTest()
        server.stop()
    }

    private fun source(withDossier: Boolean = true, http: OkHttpClient = OkHttpClient()): SubsonicLibrarySource {
        val host = server.start()
        CredentialProviderRegistry.register(
            serverId,
            SubsonicCredentialProvider("archmagos", "secret", SubsonicAuthScheme.TokenSalt, host),
        )
        return SubsonicLibrarySource(
            SubsonicApiClient(host, http), serverId, "Folders Server",
            dossierDao = if (withDossier) dao else null,
            onTrustChanged = { trustChanged += it },
            probeScope = scope,
        )
    }

    private fun SubsonicLibrarySource.foldersOffer(): ViewOffer? = browseViews().value[LibraryViewMode.FOLDERS]

    private fun SubsonicLibrarySource.settledOffer(): ViewOffer {
        val deadline = System.nanoTime() + 15_000_000_000L
        while (foldersOffer() == ViewOffer.Checking && System.nanoTime() < deadline) Thread.sleep(10)
        return foldersOffer()!!
    }

    private suspend fun SubsonicLibrarySource.collect(containerId: String): List<BrowsePageResult> =
        browseTracks(containerId, 500, BrowseSort.ServerDefault).toList()

    /** A visit to the albums root: it starts the checks and lists no folders itself. */
    private suspend fun SubsonicLibrarySource.visitedOffer(): ViewOffer {
        collect(SubsonicLibrarySource.ROOT_CONTAINER_ID)
        return settledOffer()
    }

    private fun SubsonicLibrarySource.waitUntilLive() {
        val deadline = System.nanoTime() + 15_000_000_000L
        while (foldersOffer() !is ViewOffer.Live && System.nanoTime() < deadline) Thread.sleep(10)
    }

    private fun List<BrowsePageResult>.containers(): List<NetworkContainer> =
        filterIsInstance<BrowsePageResult.Page>().flatMap { it.containers }

    private fun List<BrowsePageResult>.tracks(): List<NetworkTrack> =
        filterIsInstance<BrowsePageResult.Page>().flatMap { it.tracks }

    private fun recordFolders(capable: Boolean) = runBlocking {
        dao.recordWitness(
            serverId = serverId, lane = ServerLane.SUBSONIC, endpointClass = foldersClass, serverVersionOrBuild = null,
            rangeSupported = capable, attestationSource = AttestationSource.LIVE_PROBE, attestedAtMs = 1L,
        )
    }

    // ------------------------------------------------------------ the real-folders check

    @Test
    fun `with no recorded row Folders starts as Checking, and without a dossier it starts greyed unanswered`() = runBlocking {
        assertEquals(ViewOffer.Checking, source().foldersOffer())
        server.stop()
        server = FoldersServer()
        assertEquals(ViewOffer.Greyed(GreyedReason.UNANSWERED), source(withDossier = false).foldersOffer())
    }

    @Test
    fun `index ids that are not artist ids make Folders live and record the row`() = runBlocking {
        server.realFolders()
        val source = source()

        assertEquals(ViewOffer.Live(SubsonicLibrarySource.FOLDERS_CONTAINER_ID), source.visitedOffer())

        assertEquals(true, dao.byKey(serverId, foldersClass)!!.rangeSupported)
        assertEquals(1, server.musicFolderRequests().size)
        assertEquals("a real verdict runs the whole probe again", 2, server.indexesRequests().size)
        assertEquals("an unmatched entry is confirmed against a second read", 2, server.artistsRequests().size)
    }

    @Test
    fun `index ids that all are artist ids grey Folders as repeating Artists and record not capable`() = runBlocking {
        val source = source()

        assertEquals(ViewOffer.Greyed(GreyedReason.FOLDERS_REPEAT_ARTISTS), source.visitedOffer())
        assertEquals(false, dao.byKey(serverId, foldersClass)!!.rangeSupported)
    }

    @Test
    fun `one index id absent from the artists is enough to be capable`() = runBlocking {
        server.indexEntries = mapOf("1" to server.artists + ("loose-dir" to "Loose Directory"))

        assertEquals(ViewOffer.Live(SubsonicLibrarySource.FOLDERS_CONTAINER_ID), source().visitedOffer())
    }

    @Test
    fun `only the first twenty index ids are compared`() = runBlocking {
        server.artists = (1..20).map { "ar-$it" to "Artist $it" }
        // The first twenty repeat artists; the twenty-first does not, and is never looked at.
        server.indexEntries = mapOf("1" to server.artists + ("path-21" to "Beyond"))

        assertEquals(ViewOffer.Greyed(GreyedReason.FOLDERS_REPEAT_ARTISTS), source().visitedOffer())
    }


    @Test
    fun `no music folders is undecided, leaves Folders live and records nothing`() = runBlocking {
        server.realFolders()
        server.musicFolders = emptyList()
        val source = source()

        assertEquals(ViewOffer.Live(SubsonicLibrarySource.FOLDERS_CONTAINER_ID), source.visitedOffer())
        assertNull(dao.byKey(serverId, foldersClass))
    }

    @Test
    fun `empty indexes is undecided, leaves Folders live and records nothing`() = runBlocking {
        server.indexEntries = emptyMap()
        val source = source()

        assertEquals(ViewOffer.Live(SubsonicLibrarySource.FOLDERS_CONTAINER_ID), source.visitedOffer())
        assertNull(dao.byKey(serverId, foldersClass))
    }

    @Test
    fun `an undecided check records nothing and asks again on the next root opening`() = runBlocking {
        server.realFolders()
        server.musicFolders = emptyList()
        val source = source()
        assertEquals(ViewOffer.Live(SubsonicLibrarySource.FOLDERS_CONTAINER_ID), source.visitedOffer())
        assertNull(dao.byKey(serverId, foldersClass))

        server.musicFolders = listOf(FoldersServer.MusicFolder("1", "Music"))
        server.requests.clear()
        source.collect(SubsonicLibrarySource.ROOT_CONTAINER_ID)
        val deadline = System.nanoTime() + 15_000_000_000L
        while (dao.byKey(serverId, foldersClass) == null && System.nanoTime() < deadline) Thread.sleep(10)

        assertEquals("asked again", 1, server.musicFolderRequests().size)
        assertEquals(ViewOffer.Live(SubsonicLibrarySource.FOLDERS_CONTAINER_ID), source.foldersOffer())
        assertEquals(true, dao.byKey(serverId, foldersClass)!!.rangeSupported)
    }

    @Test
    fun `an undecided check never shows Checking again once it has settled live`() = runBlocking {
        server.realFolders()
        server.indexEntries = emptyMap()
        server.looseSongs = emptyMap()
        val source = source()
        val seen = java.util.concurrent.CopyOnWriteArrayList<ViewOffer?>()
        val collector = scope.launch(Dispatchers.Unconfined) {
            source.browseViews().map { it[LibraryViewMode.FOLDERS] }.distinctUntilChanged().collect { seen += it }
        }

        assertEquals(ViewOffer.Live(SubsonicLibrarySource.FOLDERS_CONTAINER_ID), source.visitedOffer())
        server.requests.clear()
        source.collect(SubsonicLibrarySource.ROOT_CONTAINER_ID)
        Thread.sleep(500)
        collector.cancel()

        assertTrue("asked again", server.musicFolderRequests().isNotEmpty())
        assertTrue("never greyed: $seen", seen.none { it is ViewOffer.Greyed })
        assertEquals("Checking is shown once, before the first answer", 1, seen.count { it == ViewOffer.Checking })
    }

    // ------------------------------------------------------------ the id-and-name probe

    @Test
    fun `an index entry with the artist's id but another name is a real folder`() = runBlocking {
        // An Airsonic-like server: numeric ids of two separate tables collide.
        server.artists = listOf("11" to "Alpha Band", "12" to "Beta Choir")
        server.indexEntries = mapOf("1" to listOf("11" to "Rock", "12" to "Beta Choir"))
        val source = source()

        assertEquals(ViewOffer.Live(SubsonicLibrarySource.FOLDERS_CONTAINER_ID), source.visitedOffer())
        assertEquals(true, dao.byKey(serverId, foldersClass)!!.rangeSupported)
    }

    @Test
    fun `an index entry with the artist's name but another id is a real folder`() = runBlocking {
        server.artists = listOf("ar-1" to "Alpha Band")
        server.indexEntries = mapOf("1" to listOf("path/alpha" to "Alpha Band"))

        assertEquals(ViewOffer.Live(SubsonicLibrarySource.FOLDERS_CONTAINER_ID), source().visitedOffer())
    }

    @Test
    fun `names match trimmed and ignoring case, so a repeated tree is still not capable`() = runBlocking {
        server.artists = listOf("ar-1" to "Alpha Band", "ar-2" to "Beta Choir")
        server.indexEntries = mapOf("1" to listOf("ar-1" to "  alpha BAND ", "ar-2" to "beta choir"))
        val source = source()

        assertEquals(ViewOffer.Greyed(GreyedReason.FOLDERS_REPEAT_ARTISTS), source.visitedOffer())
        assertEquals("all matched: one read of the artists", 1, server.artistsRequests().size)
    }

    @Test
    fun `an entry unmatched on the first read but matched on the fresh read records not capable`() = runBlocking {
        server.artists = listOf("ar-1" to "Alpha Band")
        // The artist list gained the entry between the two reads: the second read decides.
        server.artistsOnRefetch = listOf("ar-1" to "Alpha Band", "path-1" to "Rock")
        server.indexEntries = mapOf("1" to listOf("ar-1" to "Alpha Band", "path-1" to "Rock"))
        val source = source()

        assertEquals(ViewOffer.Greyed(GreyedReason.FOLDERS_REPEAT_ARTISTS), source.visitedOffer())
        assertEquals(2, server.artistsRequests().size)
        assertEquals(false, dao.byKey(serverId, foldersClass)!!.rangeSupported)
    }

    @Test
    fun `an entry still unmatched on the second read is a real folder`() = runBlocking {
        server.realFolders()
        val source = source()

        assertTrue(source.visitedOffer() is ViewOffer.Live)
        assertEquals(2, server.artistsRequests().size)
    }

    @Test
    fun `shortcut entries are folders of the root and of the probe sample`() = runBlocking {
        server.realFolders()
        server.indexEntries = mapOf("1" to listOf("rock" to "Rock"))
        server.shortcuts = mapOf("1" to listOf("rock" to "Rock", "fav" to "Favourites"))
        val source = source()

        val results = source.collect(SubsonicLibrarySource.FOLDERS_CONTAINER_ID)

        assertEquals("a shortcut repeating an index id shows once", listOf("playlists", "dir:rock", "dir:fav"), results.containers().map { it.id })
    }

    @Test
    fun `an index of only shortcut entries still decides the probe`() = runBlocking {
        server.realFolders()
        server.indexEntries = emptyMap()
        server.shortcuts = mapOf("1" to listOf("fav" to "Favourites"))
        val source = source()

        assertTrue(source.visitedOffer() is ViewOffer.Live)
        assertEquals(true, dao.byKey(serverId, foldersClass)!!.rangeSupported)
    }

    @Test
    fun `a directory child with no isDir, no suffix and no content type is a folder`() = runBlocking {
        server.realFolders()
        server.omitsIsDir = true
        val source = source()

        val rock = source.collect("dir:rock")

        assertEquals(listOf("dir:rock/band"), rock.containers().map { it.id })
        assertEquals("a child with a suffix stays a song", listOf("Rock Anthem", "Rock Ballad"), rock.tracks().map { it.title })
    }

    @Test
    fun `a server fault in the check records nothing and greys Folders as unanswered`() = runBlocking {
        server.realFolders()
        server.fault = FoldersServer.Fault.HTTP_500
        val source = source()

        assertEquals(ViewOffer.Greyed(GreyedReason.UNANSWERED), source.visitedOffer())
        assertNull(dao.byKey(serverId, foldersClass))
    }

    @Test
    fun `a credential rejection in the first check greys Folders unanswered, records nothing, and the root shows the auth error`() = runBlocking {
        server.realFolders()
        server.fault = FoldersServer.Fault.AUTH_REJECTED
        val source = source()

        val results = source.collect(SubsonicLibrarySource.FOLDERS_CONTAINER_ID)
        Thread.sleep(500)

        assertTrue((results.last() as BrowsePageResult.Error).isAuthRequired)
        assertEquals(ViewOffer.Greyed(GreyedReason.UNANSWERED), source.foldersOffer())
        assertNull(dao.byKey(serverId, foldersClass))
    }

    @Test
    fun `a credential rejection after Folders was live restores the live offer`() = runBlocking {
        server.realFolders()
        val source = source()
        assertTrue(source.visitedOffer() is ViewOffer.Live)
        dao.deleteForEndpoint(serverId, foldersClass)
        server.fault = FoldersServer.Fault.AUTH_REJECTED

        source.collect(SubsonicLibrarySource.ROOT_CONTAINER_ID)
        Thread.sleep(500)

        assertEquals(ViewOffer.Live(SubsonicLibrarySource.FOLDERS_CONTAINER_ID), source.foldersOffer())
        assertNull(dao.byKey(serverId, foldersClass))
    }

    @Test
    fun `a trust fault in the first check reports trust changed, greys unanswered and records nothing`() = runBlocking {
        server.realFolders()
        val pin = com.voxmachinaaudio.player.network.trust.TlsTrustLadder.PinMismatchException("h", 443, serverId)
        val http = OkHttpClient.Builder().addInterceptor {
            throw javax.net.ssl.SSLHandshakeException("refused").also { e -> e.initCause(pin) }
        }.build()
        val source = source(http = http)

        source.collect(SubsonicLibrarySource.ROOT_CONTAINER_ID)
        val deadline = System.nanoTime() + 15_000_000_000L
        while (trustChanged.isEmpty() && System.nanoTime() < deadline) Thread.sleep(10)
        Thread.sleep(300)

        assertEquals(ViewOffer.Greyed(GreyedReason.UNANSWERED), source.foldersOffer())
        assertTrue("trust changed reported", trustChanged.isNotEmpty() && trustChanged.all { it == serverId })
        assertNull(dao.byKey(serverId, foldersClass))
    }

    @Test
    fun `a trust fault after Folders was live restores the live offer`() = runBlocking {
        server.realFolders()
        val refuse = AtomicBoolean(false)
        val pin = com.voxmachinaaudio.player.network.trust.TlsTrustLadder.PinMismatchException("h", 443, serverId)
        val http = OkHttpClient.Builder().addInterceptor { chain ->
            if (refuse.get()) throw javax.net.ssl.SSLHandshakeException("refused").also { e -> e.initCause(pin) }
            chain.proceed(chain.request())
        }.build()
        val source = source(http = http)
        assertTrue(source.visitedOffer() is ViewOffer.Live)
        dao.deleteForEndpoint(serverId, foldersClass)
        refuse.set(true)

        source.collect(SubsonicLibrarySource.ROOT_CONTAINER_ID)
        val deadline = System.nanoTime() + 15_000_000_000L
        while (trustChanged.isEmpty() && System.nanoTime() < deadline) Thread.sleep(10)
        Thread.sleep(300)

        assertEquals(ViewOffer.Live(SubsonicLibrarySource.FOLDERS_CONTAINER_ID), source.foldersOffer())
        assertNull(dao.byKey(serverId, foldersClass))
    }

    @Test
    fun `a recorded row decides the offer at once and is never probed`() = runBlocking {
        recordFolders(true)
        val source = source()

        assertEquals(ViewOffer.Live(SubsonicLibrarySource.FOLDERS_CONTAINER_ID), source.settledOffer())
        source.collect(SubsonicLibrarySource.ROOT_CONTAINER_ID)
        Thread.sleep(300)
        assertTrue(server.artistsRequests().isEmpty())
        assertTrue(server.indexesRequests().isEmpty())
    }

    @Test
    fun `a recorded not capable row greys Folders at once`() = runBlocking {
        recordFolders(false)
        val source = source()

        assertEquals(ViewOffer.Greyed(GreyedReason.FOLDERS_REPEAT_ARTISTS), source.settledOffer())
    }

    @Test
    fun `once live an undecided, unanswered or faulted check leaves Folders live and never shows Checking again`() = runBlocking {
        server.realFolders()
        val source = source()
        assertTrue(source.visitedOffer() is ViewOffer.Live)
        val seen = java.util.concurrent.CopyOnWriteArrayList<ViewOffer?>()
        val collector = scope.launch(Dispatchers.Unconfined) { source.browseViews().collect { seen += it[LibraryViewMode.FOLDERS] } }

        for (change in listOf<() -> Unit>(
            { server.musicFolders = emptyList() },
            { server.musicFolders = listOf(FoldersServer.MusicFolder("1", "Music")); server.indexEntries = emptyMap() },
            { server.indexEntries = mapOf("1" to listOf("rock" to "Rock")); server.fault = FoldersServer.Fault.HTTP_500 },
        )) {
            dao.deleteForEndpoint(serverId, foldersClass)
            change()
            source.collect(SubsonicLibrarySource.ROOT_CONTAINER_ID)
            Thread.sleep(500)
            assertTrue("still live: ${source.foldersOffer()}", source.foldersOffer() is ViewOffer.Live)
        }
        collector.cancel()

        assertTrue("never Checking or greyed after live: $seen", seen.all { it is ViewOffer.Live })
    }

    @Test
    fun `a recorded not capable verdict still greys a live Folders`() = runBlocking {
        server.realFolders()
        val source = source()
        assertTrue(source.visitedOffer() is ViewOffer.Live)
        dao.deleteForEndpoint(serverId, foldersClass)
        server.navidrome()

        source.collect(SubsonicLibrarySource.ROOT_CONTAINER_ID)
        val deadline = System.nanoTime() + 15_000_000_000L
        while (source.foldersOffer() is ViewOffer.Live && System.nanoTime() < deadline) Thread.sleep(10)

        assertEquals(ViewOffer.Greyed(GreyedReason.FOLDERS_REPEAT_ARTISTS), source.foldersOffer())
    }

    // ------------------------------------------------------------ the Folders root

    @Test
    fun `one music folder lists its top-level entries and loose songs, with the playlists folder first`() = runBlocking {
        server.realFolders()
        val results = source().collect(SubsonicLibrarySource.FOLDERS_CONTAINER_ID)

        assertEquals(listOf("playlists", "dir:rock", "dir:jazz"), results.containers().map { it.id })
        assertEquals(listOf("Loose Song"), results.tracks().map { it.title })
        assertTrue(results.last() is BrowsePageResult.Completed)
        assertEquals("1", server.listedFolderIds().last())
    }

    @Test
    fun `several music folders list one row per folder, each opening that folder's entries`() = runBlocking {
        server.manyFolders()
        val source = source()

        val root = source.collect(SubsonicLibrarySource.FOLDERS_CONTAINER_ID)
        assertEquals(listOf("playlists", "musicfolder:1", "musicfolder:2"), root.containers().map { it.id })
        assertEquals(listOf("Music", "Podcasts").sorted(), root.containers().drop(1).map { it.title }.sorted())
        assertTrue("the rows are listed from getMusicFolders alone", server.listedFolderIds().isEmpty())

        val second = source.collect("musicfolder:2")
        assertEquals(listOf("dir:pod"), second.containers().map { it.id })
        assertEquals("2", server.listedFolderIds().last())
        val first = source.collect("musicfolder:1")
        assertEquals(listOf("dir:rock", "dir:jazz"), first.containers().map { it.id })
    }

    @Test
    fun `a directory walk lists folders and tracks mixed in one page and opens them down the tree`() = runBlocking {
        server.realFolders()
        val source = source()

        val rock = source.collect("dir:rock")
        assertEquals(1, rock.filterIsInstance<BrowsePageResult.Page>().size)
        val page = rock.filterIsInstance<BrowsePageResult.Page>().single()
        assertEquals(listOf("dir:rock/band"), page.containers.map { it.id })
        assertEquals(listOf("Rock Anthem", "Rock Ballad"), page.tracks.map { it.title })
        val done = rock.last() as BrowsePageResult.Completed
        assertEquals(2, done.totalTracks)
        assertEquals(1, done.totalContainers)
        assertEquals("rock", server.directoryRequests().last().requestUrl!!.queryParameter("id"))

        val band = source.collect("dir:rock/band")
        assertEquals(listOf("dir:rock/band/live"), band.containers().map { it.id })
        assertEquals(listOf("Deep Cut"), band.tracks().map { it.title })
        assertEquals("Band", rock.containers().single().title)

        val live = source.collect("dir:rock/band/live")
        assertEquals(listOf("Encore"), live.tracks().map { it.title })
        assertTrue(live.containers().isEmpty())
    }

    @Test
    fun `a directory of only tracks, and one of only folders, each list what they hold`() = runBlocking {
        server.realFolders()
        val source = source()

        val jazz = source.collect("dir:jazz")
        assertEquals(listOf("Blue Hour"), jazz.tracks().map { it.title })
        assertTrue(jazz.containers().isEmpty())
        server.directories = server.directories + ("empty" to emptyList())
        val empty = source.collect("dir:empty")
        assertTrue(empty.last() is BrowsePageResult.Completed)
        assertTrue(empty.tracks().isEmpty() && empty.containers().isEmpty())
    }


    @Test
    fun `a duplicate id in a directory shows once, folders and tracks alike`() = runBlocking {
        server.realFolders()
        val source = source()

        server.duplicateIn = "rock"
        val folderTwice = source.collect("dir:rock")
        assertEquals(listOf("dir:rock/band"), folderTwice.containers().map { it.id })
        assertEquals(listOf("Rock Anthem", "Rock Ballad"), folderTwice.tracks().map { it.title })

        server.duplicateIn = "rock/band"
        val trackTwice = source.collect("dir:rock/band")
        assertEquals(listOf("Deep Cut"), trackTwice.tracks().map { it.title })
        assertEquals((trackTwice.last() as BrowsePageResult.Completed).totalTracks, 1)
    }

    @Test
    fun `several music folders of the same id list one row`() = runBlocking {
        server.manyFolders()
        server.musicFolders = server.musicFolders + FoldersServer.MusicFolder("2", "Podcasts again")

        val root = source().collect(SubsonicLibrarySource.FOLDERS_CONTAINER_ID)

        assertEquals(listOf("playlists", "musicfolder:1", "musicfolder:2"), root.containers().map { it.id })
    }

    @Test
    fun `loose index songs are tracks of the folder root, with the download address`() = runBlocking {
        server.realFolders()
        val results = source().collect(SubsonicLibrarySource.FOLDERS_CONTAINER_ID)

        val loose = results.tracks().single()
        assertEquals("Loose Song", loose.title)
        assertEquals("loose-1", loose.id)
        assertTrue(loose.uri.contains("download.view"))
    }

    @Test
    fun `an empty index lists no folders and completes empty`() = runBlocking {
        server.realFolders()
        server.indexEntries = emptyMap()
        server.looseSongs = emptyMap()

        val results = source().collect(SubsonicLibrarySource.FOLDERS_CONTAINER_ID)

        assertEquals(listOf("playlists"), results.containers().map { it.id })
        assertTrue(results.tracks().isEmpty())
        assertTrue(results.last() is BrowsePageResult.Completed)
    }

    @Test
    fun `no music folders completes the root empty`() = runBlocking {
        server.realFolders()
        server.musicFolders = emptyList()

        val results = source().collect(SubsonicLibrarySource.FOLDERS_CONTAINER_ID)

        assertEquals(listOf("playlists"), results.containers().map { it.id })
        assertTrue(results.last() is BrowsePageResult.Completed)
    }

    @Test
    fun `an unknown directory id answers failed and shows an error, never an empty folder`() = runBlocking {
        server.realFolders()

        val results = source().collect("dir:no-such-directory")

        assertTrue(results.last() is BrowsePageResult.Error)
        assertTrue(results.none { it is BrowsePageResult.Completed })
    }

    @Test
    fun `a fault in a folder listing is typed, never an empty folder`() = runBlocking {
        server.realFolders()
        val source = source()
        server.fault = FoldersServer.Fault.HTTP_500

        val results = source.collect("dir:rock")

        assertTrue(results.last() is BrowsePageResult.Error)
        assertTrue(results.none { it is BrowsePageResult.Completed })
    }

    // ------------------------------------------------------------ downloads

    @Test
    fun `downloads are resolved once for a directory of several songs, and the recorded row serves the next`() = runBlocking {
        server.realFolders()
        val source = source()

        val rock = source.collect("dir:rock")
        assertEquals("one probe for the directory's songs", 1, server.downloadRequests().size)
        assertTrue(rock.tracks().all { it.uri.contains("download.view") })

        source.collect("dir:jazz")
        assertEquals("the recorded row answers the next directory", 1, server.downloadRequests().size)
    }

    @Test
    fun `a downloads-disabled server's directory tracks fall back to stream raw uris`() = runBlocking {
        server.realFolders()
        server.downloadsEnabled = false

        val results = source().collect("dir:rock")

        assertEquals(1, server.downloadRequests().size)
        assertTrue(results.tracks().none { it.uri.contains("download.view") })
        assertTrue(results.tracks().all { it.uri.contains("stream.view") })
    }

    @Test
    fun `a directory with no songs resolves no downloads`() = runBlocking {
        server.realFolders()
        server.directories = server.directories + ("only-folders" to listOf(FoldersServer.Entry("sub", "Sub", true, "only-folders")))

        source().collect("dir:only-folders")

        assertTrue(server.downloadRequests().isEmpty())
    }

    // ------------------------------------------------------------ headers, sorting, search

    @Test
    fun `Folders ids read the FOLDERS header, sort on the client, and search as songs`() {
        val source = source()

        for (id in listOf(SubsonicLibrarySource.FOLDERS_CONTAINER_ID, "musicfolder:1", "dir:rock")) {
            assertEquals(id, ContainersHeader.FOLDERS, source.containersHeader(id))
            assertTrue("$id sorts on the client", source.clientSortCapabilities(id).isNotEmpty())
            assertNull("$id is not a gathered root", source.gatheredSort(id))
            assertTrue(!source.isSearchContainer(id))
            assertTrue("$id is a folder listing", source.isFolderListing(id))
        }
        for (id in listOf("0", "artists", "performers", "tracks", "playlists", "album:x", "artist:x", "performer:x", "search:t:q")) {
            assertTrue("$id is no folder listing", !source.isFolderListing(id))
        }
        assertEquals(source.searchContainerId("x", LibraryViewMode.TRACKS), source.searchContainerId("x", LibraryViewMode.FOLDERS))
    }
    // ------------------------------------------------------------ the probe's second run

    @Test
    fun `a real verdict re-runs the whole probe, and a second run that says not real records not capable`() = runBlocking {
        server.artists = listOf("ar-1" to "Alpha Band")
        server.indexEntries = mapOf("1" to listOf("path" to "Rock"))
        server.indexEntriesOnRerun = mapOf("1" to listOf("ar-1" to "Alpha Band"))
        val source = source()

        assertEquals(ViewOffer.Greyed(GreyedReason.FOLDERS_REPEAT_ARTISTS), source.visitedOffer())

        assertEquals(2, server.indexesRequests().size)
        assertEquals(2, server.artistsRequests().size)
        assertEquals(false, dao.byKey(serverId, foldersClass)!!.rangeSupported)
    }

    @Test
    fun `a not-real verdict stops after one run`() = runBlocking {
        val source = source()

        assertEquals(ViewOffer.Greyed(GreyedReason.FOLDERS_REPEAT_ARTISTS), source.visitedOffer())

        assertEquals(1, server.indexesRequests().size)
        assertEquals(1, server.artistsRequests().size)
    }

    // ------------------------------------------------------------ video

    @Test
    fun `video children are skipped in a directory and in the index's loose songs`() = runBlocking {
        server.realFolders()
        server.looseSongs = mapOf(
            "1" to listOf(
                FoldersServer.Entry("loose-1", "Loose Song", false, "1"),
                FoldersServer.Entry("loose-v", "Loose Clip", false, "1", isVideo = true),
            ),
        )
        server.directories = server.directories + ("rock" to server.directories.getValue("rock") + FoldersServer.Entry("rock-v", "Rock Clip", false, "rock", isVideo = true))
        val source = source()

        assertEquals(listOf("Loose Song"), source.collect(SubsonicLibrarySource.FOLDERS_CONTAINER_ID).tracks().map { it.title })
        assertEquals(listOf("Rock Anthem", "Rock Ballad"), source.collect("dir:rock").tracks().map { it.title })
    }

    // ------------------------------------------------------------ the folder tree

    private suspend fun SubsonicLibrarySource.tree(id: String, progress: (Int) -> Unit = {}) =
        folderTreeTracks(id, progress)

    private fun com.voxmachinaaudio.player.network.library.FolderTreeResult?.titles(): List<String> =
        (this as com.voxmachinaaudio.player.network.library.FolderTreeResult.Tracks).tracks.map { it.title }

    @Test
    fun `a directory's tree is its own tracks, then each subfolder's in pre-order`() = runBlocking {
        server.realFolders()
        val source = source()

        assertEquals(
            listOf("Rock Anthem", "Rock Ballad", "Deep Cut", "Encore"),
            source.tree("dir:rock").titles(),
        )
        assertEquals(listOf("rock", "rock/band", "rock/band/live"), server.directoryRequests().map { it.requestUrl!!.queryParameter("id") })
    }

    @Test
    fun `a music folder's tree starts at its index and walks every top-level directory by name`() = runBlocking {
        server.realFolders()
        val source = source()

        assertEquals(
            listOf("Loose Song", "Blue Hour", "Rock Anthem", "Rock Ballad", "Deep Cut", "Encore"),
            source.tree("musicfolder:1").titles(),
        )
        assertEquals("1", server.listedFolderIds().last())
    }

    @Test
    fun `siblings are walked depth first, the first level by name`() = runBlocking {
        server.realFolders()
        server.directories = mapOf(
            "top" to listOf(
                FoldersServer.Entry("a", "A", true, "top"),
                FoldersServer.Entry("b", "B", true, "top"),
                FoldersServer.Entry("t0", "Top Song", false, "top"),
            ),
            "a" to listOf(FoldersServer.Entry("a/x", "AX", true, "a"), FoldersServer.Entry("a1", "A One", false, "a")),
            "a/x" to listOf(FoldersServer.Entry("ax1", "AX One", false, "a/x")),
            "b" to listOf(FoldersServer.Entry("b1", "B One", false, "b")),
        )

        assertEquals(listOf("Top Song", "A One", "AX One", "B One"), source().tree("dir:top").titles())
    }

    @Test
    fun `the first level walks by name, ignoring case, whatever order the server gave`() = runBlocking {
        server.realFolders()
        server.directories = mapOf(
            "top" to listOf(
                FoldersServer.Entry("c", "charlie", true, "top"),
                FoldersServer.Entry("a", "Alpha", true, "top"),
                FoldersServer.Entry("b", "bravo", true, "top"),
            ),
            "a" to listOf(FoldersServer.Entry("a1", "A One", false, "a")),
            "b" to listOf(FoldersServer.Entry("b1", "B One", false, "b")),
            "c" to listOf(FoldersServer.Entry("c1", "C One", false, "c")),
        )

        assertEquals(listOf("A One", "B One", "C One"), source().tree("dir:top").titles())
    }

    @Test
    fun `a music folder's first level walks by name too`() = runBlocking {
        server.realFolders()

        val titles = source().tree("musicfolder:1").titles()

        assertEquals(listOf("Loose Song", "Blue Hour", "Rock Anthem", "Rock Ballad", "Deep Cut", "Encore"), titles)
    }

    @Test
    fun `deeper levels walk by name, ignoring case, whatever order the server gave`() = runBlocking {
        server.realFolders()
        server.directories = mapOf(
            "top" to listOf(FoldersServer.Entry("sub", "Sub", true, "top")),
            "sub" to listOf(
                FoldersServer.Entry("z", "zeta", true, "sub"),
                FoldersServer.Entry("a", "Alpha", true, "sub"),
                FoldersServer.Entry("b", "beta", true, "sub"),
            ),
            "z" to listOf(FoldersServer.Entry("z1", "Z One", false, "z")),
            "a" to listOf(FoldersServer.Entry("a1", "A One", false, "a")),
            "b" to listOf(FoldersServer.Entry("b1", "B One", false, "b")),
        )

        assertEquals(listOf("A One", "B One", "Z One"), source().tree("dir:top").titles())
    }

    @Test
    fun `duplicate folder and song ids are taken once`() = runBlocking {
        server.realFolders()
        server.duplicateIn = "rock"
        // The same song id also sits in another directory of the tree.
        server.directories = server.directories + ("rock/band/live" to listOf(
            FoldersServer.Entry("live-t1", "Encore", false, "rock/band/live"),
            FoldersServer.Entry("rock-t1", "Rock Anthem", false, "rock/band/live"),
        ))

        assertEquals(listOf("Rock Anthem", "Rock Ballad", "Deep Cut", "Encore"), source().tree("dir:rock").titles())
    }

    @Test
    fun `a cycle in the tree ends, each directory read once`() = runBlocking {
        server.realFolders()
        server.directories = server.directories + ("rock/band/live" to listOf(
            FoldersServer.Entry("live-t1", "Encore", false, "rock/band/live"),
            FoldersServer.Entry("rock", "Rock", true, "rock/band/live"),
        ))

        val titles = source().tree("dir:rock").titles()

        assertEquals(listOf("Rock Anthem", "Rock Ballad", "Deep Cut", "Encore"), titles)
        assertEquals(1, server.directoryRequests().count { it.requestUrl!!.queryParameter("id") == "rock" })
    }

    @Test
    fun `the tree reports the count gathered so far`() = runBlocking {
        server.realFolders()
        val counts = mutableListOf<Int>()

        source().tree("dir:rock") { counts += it }

        assertEquals(listOf(2, 3, 4), counts)
    }

    @Test
    fun `a fault midway is Failed with the cause and no partial tracks`() = runBlocking {
        server.realFolders()
        val source = source()

        val result = source.tree("dir:rock") { server.fault = FoldersServer.Fault.HTTP_500 }

        assertTrue("was $result", result is com.voxmachinaaudio.player.network.library.FolderTreeResult.Failed)
        assertTrue((result as com.voxmachinaaudio.player.network.library.FolderTreeResult.Failed).cause.isNotBlank())
    }

    @Test
    fun `a tree with no song anywhere is an empty Tracks result`() = runBlocking {
        server.realFolders()
        server.directories = server.directories + ("rock" to listOf(FoldersServer.Entry("rock/band", "Band", true, "rock"))) + ("rock/band" to emptyList())

        val result = source().tree("dir:rock")

        assertEquals(emptyList<String>(), result.titles())
    }

    @Test
    fun `an unknown subdirectory fails the whole tree`() = runBlocking {
        server.realFolders()
        server.directories = server.directories - "rock/band"

        val result = source().tree("dir:rock")

        assertTrue("was $result", result is com.voxmachinaaudio.player.network.library.FolderTreeResult.Failed)
    }

    @Test
    fun `a trust fault midway fires the trust trigger and fails the tree`() = runBlocking {
        server.realFolders()
        val refuse = AtomicBoolean(false)
        val pin = com.voxmachinaaudio.player.network.trust.TlsTrustLadder.PinMismatchException("h", 443, serverId)
        val http = OkHttpClient.Builder().addInterceptor { chain ->
            if (refuse.get()) throw javax.net.ssl.SSLHandshakeException("refused").also { e -> e.initCause(pin) }
            chain.proceed(chain.request())
        }.build()
        val source = source(http = http)

        val result = source.tree("dir:rock") { refuse.set(true) }

        assertTrue(result is com.voxmachinaaudio.player.network.library.FolderTreeResult.Failed)
        assertTrue("trust changed reported", trustChanged.isNotEmpty())
    }

    @Test
    fun `the Folders root and every other id have no tree`() = runBlocking {
        server.realFolders()
        val source = source()

        for (id in listOf("folders", "0", "artists", "tracks", "playlists", "album:x", "performer:x", "search:t:q")) {
            assertNull(id, source.tree(id))
        }
        assertTrue(server.requests.isEmpty())
    }

    @Test
    fun `a tree resolves downloads once and carries the download address`() = runBlocking {
        server.realFolders()

        val tracks = (source().tree("dir:rock") as com.voxmachinaaudio.player.network.library.FolderTreeResult.Tracks).tracks

        assertEquals(1, server.downloadRequests().size)
        assertTrue(tracks.all { it.uri.contains("download.view") })
    }

    @Test
    fun `a downloads-disabled server's tree tracks fall back to stream raw uris`() = runBlocking {
        server.realFolders()
        server.downloadsEnabled = false

        val tracks = (source().tree("dir:rock") as com.voxmachinaaudio.player.network.library.FolderTreeResult.Tracks).tracks

        assertTrue(tracks.all { it.uri.contains("stream.view") })
    }

    // ------------------------------------------------------------ track number, disc and file name

    private fun withNumberedTracks() {
        server.realFolders()
        server.directories = server.directories + ("rock" to listOf(
            FoldersServer.Entry("n1", "Gamma", false, "rock", track = 2, discNumber = 2, path = "Rock/Disc 2/02 gamma.flac"),
            FoldersServer.Entry("n2", "Alpha", false, "rock", track = 1, discNumber = 1, path = "Rock/Disc 1/01 Alpha.flac"),
            FoldersServer.Entry("n3", "Delta", false, "rock", track = null, discNumber = 1, path = "Rock/Disc 1/zz Delta.flac"),
            FoldersServer.Entry("n4", "Beta", false, "rock", track = 2, discNumber = 1, path = "Rock/Disc 1/02 beta.flac"),
        ))
    }

    private fun folderTracks(sort: BrowseSort) = runBlocking {
        val tracks = source().collect("dir:rock").tracks()
        sortNetworkTracks(tracks, sort).map { it.title }
    }

    @Test
    fun `a folder listing hands each song's track number, disc number and file name to its track`() = runBlocking {
        withNumberedTracks()

        val byTitle = source().collect("dir:rock").tracks().associateBy { it.title }

        assertEquals(2, byTitle.getValue("Gamma").trackNumber)
        assertEquals(2, byTitle.getValue("Gamma").discNumber)
        assertEquals("02 gamma.flac", byTitle.getValue("Gamma").fileName)
        assertNull(byTitle.getValue("Delta").trackNumber)
        assertEquals(1, byTitle.getValue("Delta").discNumber)
    }

    @Test
    fun `a folder listing offers Track and File name, and a listing whose songs carry neither does not`() = runBlocking {
        withNumberedTracks()
        val source = source()
        for (id in listOf("musicfolder:1", "dir:rock", SubsonicLibrarySource.FOLDERS_CONTAINER_ID)) {
            val keys = source.clientSortCapabilities(id)
            assertTrue("$id offers Track", BrowseSort.TRACK in keys)
            assertTrue("$id offers File name", BrowseSort.FILENAME in keys)
        }

        val numbered = source.collect("dir:rock").tracks()
        assertEquals(
            setOf(BrowseSort.TITLE, BrowseSort.TRACK, BrowseSort.FILENAME),
            gatedClientSortKeys(true, false, source.clientSortCapabilities("dir:rock"), numbered, emptyList())
                .filterTo(HashSet()) { it in setOf(BrowseSort.TITLE, BrowseSort.TRACK, BrowseSort.FILENAME) },
        )

        // A directory whose songs carry neither (the stock fixture sends no number, disc or path).
        val bare = source.collect("dir:rock/band").tracks()
        val offered = gatedClientSortKeys(true, false, source.clientSortCapabilities("dir:rock/band"), bare, emptyList())
        assertTrue(BrowseSort.TRACK !in offered)
        assertTrue(BrowseSort.FILENAME !in offered)
        assertTrue(BrowseSort.TITLE in offered)
    }

    @Test
    fun `Track orders a folder's songs by disc, then track, a missing number last`() {
        withNumberedTracks()

        assertEquals(listOf("Alpha", "Beta", "Delta", "Gamma"), folderTracks(BrowseSort.TRACK))
    }

    @Test
    fun `File name orders a folder's songs by the leaf of their path, ignoring case`() {
        withNumberedTracks()

        // 01 Alpha, 02 beta, 02 gamma, zz Delta
        assertEquals(listOf("Alpha", "Beta", "Gamma", "Delta"), folderTracks(BrowseSort.FILENAME))
    }

    @Test
    fun `a song sent with no path has no file name, and a path with a trailing separator has none either`() = runBlocking {
        server.realFolders()
        server.directories = server.directories + ("rock" to listOf(
            FoldersServer.Entry("p1", "NoPath", false, "rock"),
            FoldersServer.Entry("p2", "Slash", false, "rock", path = "Rock/Dir/"),
        ))

        val byTitle = source().collect("dir:rock").tracks().associateBy { it.title }

        assertNull(byTitle.getValue("NoPath").fileName)
        assertNull(byTitle.getValue("Slash").fileName)
    }

    private fun withDatedTracks() {
        server.realFolders()
        server.directories = server.directories + ("rock" to listOf(
            FoldersServer.Entry("d1", "Newest", false, "rock", created = "2024-03-01T00:00:00Z"),
            FoldersServer.Entry("d2", "Oldest", false, "rock", created = "2020-01-01T00:00:00Z"),
            FoldersServer.Entry("d3", "Middle", false, "rock", created = "2022-06-01T00:00:00Z"),
            FoldersServer.Entry("d4", "Undated", false, "rock"),
        ))
    }

    @Test
    fun `Oldest is offered on every folder listing and orders a folder's songs oldest first, an undated song leading`() {
        withDatedTracks()
        val source = source()
        for (id in listOf("musicfolder:1", "dir:rock", SubsonicLibrarySource.FOLDERS_CONTAINER_ID)) {
            assertTrue("$id offers Oldest", BrowseSort.OLDEST in source.clientSortCapabilities(id))
        }

        assertEquals(listOf("Undated", "Oldest", "Middle", "Newest"), folderTracks(BrowseSort.OLDEST))
    }

    @Test
    fun `Oldest is pruned from a listing whose songs carry no date, and kept when one does`() = runBlocking {
        withDatedTracks()
        val source = source()
        val dated = source.collect("dir:rock").tracks()
        assertTrue(BrowseSort.OLDEST in gatedClientSortKeys(true, false, source.clientSortCapabilities("dir:rock"), dated, emptyList()))

        val bare = source.collect("dir:rock/band").tracks()
        assertTrue(BrowseSort.OLDEST !in gatedClientSortKeys(true, false, source.clientSortCapabilities("dir:rock/band"), bare, emptyList()))
    }

    @Test
    fun `the first level walks by name whatever the server's order, and equal names keep the server's order`() = runBlocking {
        server.realFolders()
        server.directories = mapOf(
            "top" to listOf(
                FoldersServer.Entry("z2", "same", true, "top"),
                FoldersServer.Entry("a", "Alpha", true, "top"),
                FoldersServer.Entry("z1", "SAME", true, "top"),
            ),
            "a" to listOf(FoldersServer.Entry("a1", "A One", false, "a")),
            "z1" to listOf(FoldersServer.Entry("z1t", "Z1 One", false, "z1")),
            "z2" to listOf(FoldersServer.Entry("z2t", "Z2 One", false, "z2")),
        )

        assertEquals(listOf("A One", "Z2 One", "Z1 One"), source().tree("dir:top").titles())
    }
}
