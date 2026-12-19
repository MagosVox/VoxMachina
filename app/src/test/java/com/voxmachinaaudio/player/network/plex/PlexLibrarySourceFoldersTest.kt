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
import com.voxmachinaaudio.player.data.db.FakeNetworkTrackWitnessDao
import com.voxmachinaaudio.player.data.db.FakeServerEndpointDossierDao
import com.voxmachinaaudio.player.network.library.BROWSE_SAME_ITEMS_CAUSE
import com.voxmachinaaudio.player.network.library.BROWSE_STOPPED_ITEMS_CAUSE
import com.voxmachinaaudio.player.network.library.BrowsePageResult
import com.voxmachinaaudio.player.network.library.BrowseSort
import com.voxmachinaaudio.player.network.library.ContainersHeader
import com.voxmachinaaudio.player.network.library.FOLDER_SORTABLE_KEYS
import com.voxmachinaaudio.player.network.library.GreyedReason
import com.voxmachinaaudio.player.network.library.ViewOffer
import com.voxmachinaaudio.player.network.plex.PlexLibraryServer.FolderRow.Dir
import com.voxmachinaaudio.player.network.plex.PlexLibraryServer.FolderRow.File
import com.voxmachinaaudio.player.network.plex.PlexLibraryServer.Song
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The Plex Folders view over a mock file tree: the check that offers it, one music section against
 * several, a drill into a folder by its `parent` token, folders against tracks, paging to completion
 * with the named stops, de-duplicated folder rows, stamped tracks, and the folder sort's own choices.
 */
class PlexLibrarySourceFoldersTest {

    private val dao = FakeServerEndpointDossierDao()
    private val witness = FakeNetworkTrackWitnessDao()
    private var h = PlexSourceHarness(dossier = dao, witnessDao = witness)
    private val fake get() = h.fake
    private val source get() = h.source

    @After
    fun tearDown() = h.stop()

    private fun song(name: String, dir: String) = Song(id = "id-$name", title = name.substringBefore('.'), file = "$dir/$name", partKey = "/library/parts/$name/1/file.flac")

    /** A top level of two folders and a loose song; `alpha` holds a song and a subfolder; `Beta` a song. */
    private fun tree(section: String = "1") {
        fake.folderTree = mapOf(
            section to mapOf(
                "" to listOf(Dir("/m/alpha", "alpha"), Dir("/m/Beta", "Beta"), File(song("z-root.flac", "/m"))),
                "/m/alpha" to listOf(File(song("01.flac", "/m/alpha")), Dir("/m/alpha/deep", "deep")),
                "/m/alpha/deep" to listOf(File(song("00.flac", "/m/alpha/deep"))),
                "/m/Beta" to listOf(File(song("02.flac", "/m/Beta"))),
            ),
        )
    }

    private fun foldersOffer() = source.browseViews().value[LibraryViewMode.FOLDERS]

    private suspend fun openRoot() = h.collect("0").completed()

    // ------------------------------------------------------------ the check

    @Test
    fun `only Folders starts Checking, the other views live from construction`() {
        val offers = source.browseViews().value
        assertEquals(ViewOffer.Checking, offers[LibraryViewMode.FOLDERS])
        assertEquals(ViewOffer.Live("0"), offers[LibraryViewMode.ALBUMS])
        assertEquals(ViewOffer.Live("albumartists"), offers[LibraryViewMode.ALBUM_ARTISTS])
        assertEquals(ViewOffer.Live("tracks"), offers[LibraryViewMode.TRACKS])
        assertEquals(0, fake.requests.size)
        assertTrue(offers.values.count { it is ViewOffer.Checking } == 1)
    }

    @Test
    fun `without a dossier Folders is greyed unanswered from the start and nothing is asked`() = runBlocking<Unit> {
        h.stop()
        h = PlexSourceHarness()
        tree()
        assertEquals(ViewOffer.Greyed(GreyedReason.UNANSWERED), foldersOffer())
        openRoot()
        Thread.sleep(200)
        assertTrue(fake.folderRequests().isEmpty())
        assertEquals(ViewOffer.Greyed(GreyedReason.UNANSWERED), foldersOffer())
    }

    @Test
    fun `a first root browse asks the folder listing once, Folders turns live, and the answer is recorded`() = runBlocking<Unit> {
        tree()
        openRoot()

        awaitTrue("Folders live") { foldersOffer() == ViewOffer.Live(PlexLibrarySource.FOLDERS_CONTAINER_ID) }
        assertEquals(1, fake.folderRequests().size)
        assertEquals("the check asks the first music section's top level", "/library/sections/1/folder", fake.folderRequests().single().pathOnly())
        assertNull(fake.folderRequests().single().param("parent"))
        assertTrue(dao.recordedCalls.any { it.endpointClass == PlexLibrarySource.ENDPOINT_CLASS_FOLDERS && it.rangeSupported == true })
        assertEquals("the other three stay live", ViewOffer.Live("0"), source.browseViews().value[LibraryViewMode.ALBUMS])
    }

    @Test
    fun `a fault on the folder listing greys Folders unanswered, records nothing, and the next root browse asks again`() = runBlocking<Unit> {
        tree()
        fake.folderStatus = 500
        openRoot()
        awaitTrue("Folders greyed") { foldersOffer() == ViewOffer.Greyed(GreyedReason.UNANSWERED) }
        assertTrue("nothing recorded", dao.recordedCalls.isEmpty())

        fake.folderStatus = null
        openRoot()
        awaitTrue("Folders live on the next visit") { foldersOffer() is ViewOffer.Live }
        assertEquals(2, fake.folderRequests().size)
    }

    @Test
    fun `a 403 or 404 on the folder listing greys Folders as not listing its folders, and records it as not capable`() = runBlocking<Unit> {
        for (status in listOf(403, 404)) {
            h.stop()
            val own = FakeServerEndpointDossierDao()
            h = PlexSourceHarness(dossier = own)
            tree()
            fake.folderStatus = status
            openRoot()
            awaitTrue("Folders greyed after $status") { foldersOffer() == ViewOffer.Greyed(GreyedReason.NO_FOLDERS_LISTED) }
            assertTrue(
                "recorded as not capable after $status",
                own.recordedCalls.any { it.endpointClass == PlexLibrarySource.ENDPOINT_CLASS_FOLDERS && it.rangeSupported == false },
            )
        }
    }

    @Test
    fun `a recorded refusal is not asked again on the next root browse, and a second source on the same dossier starts greyed with it`() = runBlocking<Unit> {
        tree()
        fake.folderStatus = 404
        openRoot()
        awaitTrue("Folders greyed") { foldersOffer() == ViewOffer.Greyed(GreyedReason.NO_FOLDERS_LISTED) }
        val asked = fake.folderRequests().size

        fake.folderStatus = null
        openRoot()
        Thread.sleep(300)
        assertEquals("no second ask", asked, fake.folderRequests().size)
        assertEquals(ViewOffer.Greyed(GreyedReason.NO_FOLDERS_LISTED), foldersOffer())

        val kept = dao
        h.stop()
        h = PlexSourceHarness(dossier = kept)
        awaitTrue("the second source greyed from the row") { foldersOffer() == ViewOffer.Greyed(GreyedReason.NO_FOLDERS_LISTED) }
        assertEquals("the second source asked nothing", 0, fake.folderRequests().size)
    }

    @Test
    fun `a timeout on the folder listing greys Folders unanswered, records nothing, and is asked again`() = runBlocking<Unit> {
        h.stop()
        val quick = okhttp3.OkHttpClient.Builder().callTimeout(1, java.util.concurrent.TimeUnit.SECONDS).build()
        val own = FakeServerEndpointDossierDao()
        h = PlexSourceHarness(dossier = own, http = quick)
        tree()
        fake.holdWhen = { it.pathOnly().endsWith("/folder") }
        openRoot()
        awaitTrue("Folders greyed") { foldersOffer() == ViewOffer.Greyed(GreyedReason.UNANSWERED) }
        assertTrue(own.recordedCalls.isEmpty())

        fake.holdWhen = null
        fake.release()
        openRoot()
        awaitTrue("Folders live on the next visit") { foldersOffer() is ViewOffer.Live }
    }

    @Test
    fun `a rejected credential on the check greys Folders unanswered, never leaves it checking`() = runBlocking<Unit> {
        tree()
        fake.folderStatus = 401
        openRoot()
        awaitTrue("Folders greyed") { foldersOffer() == ViewOffer.Greyed(GreyedReason.UNANSWERED) }
        assertTrue(dao.recordedCalls.isEmpty())
    }

    @Test
    fun `a recorded row decides Folders before any visit`() {
        h.stop()
        val recorded = FakeServerEndpointDossierDao()
        runBlocking {
            recorded.recordWitness("plex-views-server", com.voxmachinaaudio.player.data.db.ServerLane.PLEX, PlexLibrarySource.ENDPOINT_CLASS_FOLDERS, null, true, com.voxmachinaaudio.player.data.db.AttestationSource.LIVE_PROBE, 1L)
        }
        h = PlexSourceHarness(dossier = recorded)
        awaitTrue("Folders live from the row") { foldersOffer() == ViewOffer.Live(PlexLibrarySource.FOLDERS_CONTAINER_ID) }
        assertEquals("no probe was asked", 0, fake.folderRequests().size)
    }

    private fun registerNewSignIn() = com.voxmachinaaudio.player.network.credential.CredentialProviderRegistry.register(
        "plex-views-server",
        PlexCredentialProvider(PlexAccountApiClient(), PlexClientIdentity("device-1", "Pixel", "14", "1.0"), PlexCredentialShape.Opaque("tok-2")),
    )

    @Test
    fun `after a re-sign-in clears the recorded row, a live Folders is checked again and an empty listing greys it`() = runBlocking<Unit> {
        tree()
        openRoot()
        awaitTrue("Folders live") { foldersOffer() is ViewOffer.Live }

        dao.deleteForEndpoint("plex-views-server", PlexLibrarySource.ENDPOINT_CLASS_FOLDERS)
        registerNewSignIn()
        fake.folderTree = mapOf("1" to mapOf("" to emptyList()))
        openRoot()

        awaitTrue("Folders greyed by the fresh check") { foldersOffer() == ViewOffer.Greyed(GreyedReason.NO_FOLDERS_LISTED) }
        assertTrue("an undecided check records nothing", dao.recordedCalls.none { it.endpointClass == PlexLibrarySource.ENDPOINT_CLASS_FOLDERS && it.rangeSupported == false })
    }

    @Test
    fun `a re-sign-in whose listing answers makes Folders live again and records it`() = runBlocking<Unit> {
        tree()
        openRoot()
        awaitTrue("Folders live") { foldersOffer() is ViewOffer.Live }
        val before = fake.folderRequests().size

        dao.deleteForEndpoint("plex-views-server", PlexLibrarySource.ENDPOINT_CLASS_FOLDERS)
        registerNewSignIn()
        openRoot()

        awaitTrue("a fresh /folder ask") { fake.folderRequests().size > before }
        awaitTrue("Folders live again") { foldersOffer() is ViewOffer.Live }
        awaitTrue("recorded again") { runBlocking { dao.byKey("plex-views-server", PlexLibrarySource.ENDPOINT_CLASS_FOLDERS)?.rangeSupported == true } }
    }

    @Test
    fun `with no re-sign-in a live Folders stays live through an undecided check`() = runBlocking<Unit> {
        tree()
        openRoot()
        awaitTrue("Folders live") { foldersOffer() is ViewOffer.Live }

        dao.deleteForEndpoint("plex-views-server", PlexLibrarySource.ENDPOINT_CLASS_FOLDERS)
        fake.folderTree = mapOf("1" to mapOf("" to emptyList()))
        val before = fake.folderRequests().size
        openRoot()
        awaitTrue("the check asked again") { fake.folderRequests().size > before }
        Thread.sleep(300)

        assertTrue("still live: ${foldersOffer()}", foldersOffer() is ViewOffer.Live)
    }

    @Test
    fun `a browse after the row is cleared under the old provider, then one under the new provider, still settles fresh`() = runBlocking<Unit> {
        tree()
        openRoot()
        awaitTrue("Folders live") { foldersOffer() is ViewOffer.Live }

        dao.deleteForEndpoint("plex-views-server", PlexLibrarySource.ENDPOINT_CLASS_FOLDERS)
        fake.folderTree = mapOf("1" to mapOf("" to emptyList()))
        val asked = fake.folderRequests().size
        openRoot()
        awaitTrue("the old provider's browse asked again") { fake.folderRequests().size > asked }
        Thread.sleep(200)
        assertTrue("an undecided check keeps a live offer under the same provider", foldersOffer() is ViewOffer.Live)

        registerNewSignIn()
        openRoot()

        awaitTrue("Folders greyed by the fresh check") { foldersOffer() == ViewOffer.Greyed(GreyedReason.NO_FOLDERS_LISTED) }
    }

    // ------------------------------------------------------------ one section against several

    @Test
    fun `one music section lists its top level directly, folders as containers and songs as tracks`() = runBlocking<Unit> {
        tree()
        val results = h.collect(PlexLibrarySource.FOLDERS_CONTAINER_ID)

        assertEquals(listOf("Server Playlists", "alpha", "Beta"), results.containers().map { it.title })
        assertEquals(listOf("z-root"), results.tracks().map { it.title })
        assertEquals("Z-root's file name rides on the track", "z-root.flac", results.tracks().single().fileName)
        results.completed()
        assertEquals(ContainersHeader.FOLDERS, source.containersHeader(PlexLibrarySource.FOLDERS_CONTAINER_ID))
        assertTrue(source.isFolderListing(PlexLibrarySource.FOLDERS_CONTAINER_ID))
    }

    @Test
    fun `several music sections list one row per section under the Folders root, each opening its own top level`() = runBlocking<Unit> {
        tree()
        fake.secondSection()
        fake.folderTree = fake.folderTree + ("2" to mapOf("" to listOf(Dir("/live/gigs", "Gigs"))))

        val root = h.collect(PlexLibrarySource.FOLDERS_CONTAINER_ID)
        assertEquals(listOf("Server Playlists", "Music", "Live Sets"), root.containers().map { it.title })
        assertTrue(root.tracks().isEmpty())
        root.completed()
        assertTrue("no folder listing was asked by the root of several", fake.folderRequests().none { it.pathOnly().contains("sections/2") })

        val live = h.collect(root.containers().first { it.title == "Live Sets" }.id)
        assertEquals(listOf("Gigs"), live.containers().map { it.title })
        assertEquals("/library/sections/2/folder", fake.folderRequests().last().pathOnly())
        assertTrue(source.isFolderListing(root.containers().first { it.title == "Live Sets" }.id))
    }

    // ------------------------------------------------------------ drilling into a folder

    @Test
    fun `a folder opens by its parent token, listing its songs and subfolders`() = runBlocking<Unit> {
        tree()
        val top = h.collect(PlexLibrarySource.FOLDERS_CONTAINER_ID)
        val alpha = top.containers().first { it.title == "alpha" }.id

        val inside = h.collect(alpha)

        assertEquals("/m/alpha", fake.folderRequests().last().param("parent"))
        assertEquals(listOf("deep"), inside.containers().map { it.title })
        assertEquals(listOf("01"), inside.tracks().map { it.title })
        inside.completed()
        assertTrue(source.isFolderListing(alpha))
        assertEquals(ContainersHeader.FOLDERS, source.containersHeader(alpha))
        val deep = inside.containers().single().id
        assertEquals(listOf("00"), h.collect(deep).tracks().map { it.title })
        assertEquals("/m/alpha/deep", fake.folderRequests().last().param("parent"))
    }

    // ------------------------------------------------------------ paging

    private fun bigDirectory(folders: Int, songs: Int) {
        fake.folderTree = mapOf(
            "1" to mapOf(
                "" to (0 until folders).map { Dir("/m/d%03d".format(it), "Dir %03d".format(it)) } +
                    (0 until songs).map { File(song("t%03d.flac".format(it), "/m")) },
            ),
        )
    }

    @Test
    fun `a directory longer than a page is paged to completion, with every row once and the start moving by the raw count`() = runBlocking<Unit> {
        bigDirectory(12, 13)

        val results = h.collect(PlexLibrarySource.FOLDERS_CONTAINER_ID, 10)

        assertEquals(12, results.containers().filterNot { source.isPlaylistsContainer(it.id) }.size)
        assertEquals(13, results.tracks().size)
        results.completed()
        assertEquals(listOf(0, 10, 20), fake.starts(fake.folderRequests()).distinct().take(3))
    }

    @Test
    fun `a short count under the declared total ends partial with the named stop, and a repeated page with the same-items cause`() = runBlocking<Unit> {
        bigDirectory(3, 22)
        fake.reportedTotal = { _, total -> total + 4 }
        val short = h.collect(PlexLibrarySource.FOLDERS_CONTAINER_ID, 10)
        assertEquals(BROWSE_STOPPED_ITEMS_CAUSE, short.partial().cause)

        fake.reportedTotal = null
        fake.honorsStart = false
        val repeated = h.collect(PlexLibrarySource.FOLDERS_CONTAINER_ID, 10)
        assertEquals(BROWSE_SAME_ITEMS_CAUSE, repeated.partial().cause)
    }

    @Test
    fun `a folder row the server lists twice is shown once, by its key`() = runBlocking<Unit> {
        fake.folderTree = mapOf(
            "1" to mapOf(
                "" to listOf(Dir("/m/a", "A"), Dir("/m/b", "B"), Dir("/m/a", "A")),
            ),
        )

        val results = h.collect(PlexLibrarySource.FOLDERS_CONTAINER_ID, 10)

        val rows = results.containers().filterNot { source.isPlaylistsContainer(it.id) }
        assertEquals(listOf("A", "B"), rows.map { it.title })
        assertEquals(rows.size, rows.map { it.id }.toSet().size)
    }

    @Test
    fun `every song a folder lists is stamped with its server, once`() = runBlocking<Unit> {
        tree()
        h.collect(PlexLibrarySource.FOLDERS_CONTAINER_ID).completed()
        awaitTrue("the stamp") { witness.touchCalls.isNotEmpty() }
        assertEquals(setOf("id-z-root.flac"), witness.touchCalls.map { it.nativeId }.toSet())
        assertTrue(witness.touchCalls.all { it.serverId == h.serverId })
    }

    // ------------------------------------------------------------ the folder sort

    @Test
    fun `a folder listing reads the folder sort's own choices at every level, and no server sort`() {
        for (id in listOf(PlexLibrarySource.FOLDERS_CONTAINER_ID, "sectionfolders:1", "folder:1:/m/alpha")) {
            assertEquals(id, FOLDER_SORTABLE_KEYS, source.clientSortCapabilities(id))
            assertEquals(id, emptySet<BrowseSort>(), source.sortCapabilities(id))
            assertNull(id, source.gatheredSort(id))
        }
        assertFalse(source.isArtistPage("folder:1:/m/alpha"))
    }
}
