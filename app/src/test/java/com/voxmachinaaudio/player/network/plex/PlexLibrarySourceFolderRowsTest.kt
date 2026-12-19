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

import com.voxmachinaaudio.player.data.db.AttestationSource
import com.voxmachinaaudio.player.data.db.FakeNetworkTrackWitnessDao
import com.voxmachinaaudio.player.data.db.FakeServerEndpointDossierDao
import com.voxmachinaaudio.player.data.db.NetworkTrackWitnessDao
import com.voxmachinaaudio.player.data.db.ServerLane
import com.voxmachinaaudio.player.data.LibraryViewMode
import com.voxmachinaaudio.player.network.jellyfin.JellyfinLibraryServer
import com.voxmachinaaudio.player.network.jellyfin.JellyfinSourceHarness
import com.voxmachinaaudio.player.network.library.BROWSE_STOPPED_ITEMS_CAUSE
import com.voxmachinaaudio.player.network.library.FolderTreeResult
import com.voxmachinaaudio.player.network.library.GreyedReason
import com.voxmachinaaudio.player.network.library.ViewOffer
import com.voxmachinaaudio.player.network.plex.PlexLibraryServer.FolderRow.Dir
import com.voxmachinaaudio.player.network.plex.PlexLibraryServer.FolderRow.File
import com.voxmachinaaudio.player.network.plex.PlexLibraryServer.FolderRow.Stub
import com.voxmachinaaudio.player.network.plex.PlexLibraryServer.Song
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The rougher edges of the Plex folder listing: song rows that arrive as stubs and are hydrated, folder
 * keys passed back untouched, the Folders check asking every music section, a fault that is none of
 * Plex's own ending Play folder in a named failure, and the stores a faulting stamp must not crash.
 */
class PlexLibrarySourceFolderRowsTest {

    private var h = PlexSourceHarness(dossier = FakeServerEndpointDossierDao())
    private val fake get() = h.fake
    private val source get() = h.source
    private var jf: JellyfinSourceHarness? = null

    @After
    fun tearDown() {
        h.stop()
        jf?.stop()
    }

    private fun song(id: String, title: String = id, dir: String = "/m") = Song(id = id, title = title, file = "$dir/$title.flac")

    private fun foldersOffer() = source.browseViews().value[LibraryViewMode.FOLDERS]

    private fun reopen(dossier: FakeServerEndpointDossierDao = FakeServerEndpointDossierDao(), witness: NetworkTrackWitnessDao? = null): FakeServerEndpointDossierDao {
        h.stop()
        h = PlexSourceHarness(dossier = dossier, witnessDao = witness)
        return dossier
    }

    // ------------------------------------------------------------ stub rows

    @Test
    fun `stub song rows are hydrated in one comma-listed call and listed in the server's order`() = runBlocking<Unit> {
        fake.hydration = mapOf("a" to song("a", "Alpha"), "b" to song("b", "Bravo"), "c" to song("c", "Charlie"))
        fake.folderTree = mapOf("1" to mapOf("" to listOf(Stub("c", "Charlie"), Stub("a", "Alpha"), File(song("w", "Whole")), Stub("b", "Bravo"))))

        val results = h.collect(PlexLibrarySource.FOLDERS_CONTAINER_ID)

        assertEquals(listOf("Charlie", "Alpha", "Whole", "Bravo"), results.tracks().map { it.title })
        results.completed()
        val asked = fake.hydrationRequests()
        assertEquals("one hydration for the page", 1, asked.size)
        assertEquals("/library/metadata/c,a,b", asked.single().pathOnly())
        assertTrue("every hydrated song is playable", results.tracks().all { it.uri.isNotEmpty() })
    }

    @Test
    fun `a stub the server will not give whole ends the listing in the named stop, never short and silent`() = runBlocking<Unit> {
        fake.hydration = mapOf("a" to song("a", "Alpha"))
        fake.folderTree = mapOf("1" to mapOf("" to listOf(Stub("a", "Alpha"), Stub("gone", "Missing"), File(song("w", "Whole")))))

        val results = h.collect(PlexLibrarySource.FOLDERS_CONTAINER_ID)

        assertEquals(BROWSE_STOPPED_ITEMS_CAUSE, results.partial().cause)
        assertTrue("no Completed ended it", results.none { it is com.voxmachinaaudio.player.network.library.BrowsePageResult.Completed })
    }

    @Test
    fun `a stub the server will not give whole fails Play folder, and a whole tree of stubs plays in order`() = runBlocking<Unit> {
        fake.hydration = mapOf("a" to song("a", "Alpha"), "b" to song("b", "Bravo"))
        fake.folderTree = mapOf("1" to mapOf("" to listOf(Stub("b", "Bravo"), Stub("a", "Alpha"))))
        val ok = source.folderTreeTracks("sectionfolders:1") {}
        assertEquals(listOf("Bravo", "Alpha"), (ok as FolderTreeResult.Tracks).tracks.map { it.title })

        fake.hydration = mapOf("a" to song("a", "Alpha"))
        assertTrue(source.folderTreeTracks("sectionfolders:1") {} is FolderTreeResult.Failed)
    }

    @Test
    fun `a track row with no id and a folder row with no query are malformed, ending the listing as a fault`() = runBlocking<Unit> {
        fake.folderTree = mapOf("1" to mapOf("" to listOf(Dir("x", "NoQuery", query = ""))))
        val folder = h.collect(PlexLibrarySource.FOLDERS_CONTAINER_ID)
        assertTrue("a fault, not a listing: ${folder.last()}", folder.last() !is com.voxmachinaaudio.player.network.library.BrowsePageResult.Completed)
    }

    // ------------------------------------------------------------ opaque folder keys

    @Test
    fun `a folder key with plus, percent-encoded plus, colon and extra parameters opens its folder and round-trips through the container id`() = runBlocking<Unit> {
        val query = "parent=a%2Bb%3Ac+d&type=music&sort=title%3Aasc"
        fake.folderTree = mapOf(
            "1" to mapOf(
                "" to listOf(Dir("a+b:c d", "Odd", query = query)),
                "a+b:c d" to listOf(File(song("o1", "Inside"))),
            ),
        )
        val top = h.collect(PlexLibrarySource.FOLDERS_CONTAINER_ID)
        val odd = top.containers().first { it.title == "Odd" }.id
        assertEquals("folder:1:$query", odd)

        val inside = h.collect(odd)

        assertEquals(listOf("Inside"), inside.tracks().map { it.title })
        val sent = fake.folderRequests().last()
        assertEquals("the query went back exactly as the server gave it", query, sent.requestUrl!!.encodedQuery!!.substringBefore("&X-Plex-Container"))
        assertEquals("music", sent.param("type"))
        assertTrue(source.isFolderListing(odd))
        assertEquals(listOf("Inside"), (source.folderTreeTracks(odd) {} as FolderTreeResult.Tracks).tracks.map { it.title })
    }

    // ------------------------------------------------------------ the check asks every section

    private fun twoSections() {
        fake.secondSection()
        fake.folderTree = mapOf(
            "1" to mapOf("" to listOf(Dir("/a", "A"))),
            "2" to mapOf("" to listOf(Dir("/b", "B"))),
        )
    }

    @Test
    fun `the first section refusing and the second answering makes Folders live, recorded, and the walk stops there`() = runBlocking<Unit> {
        val dao = reopen()
        twoSections()
        fake.folderStatusBySection = mapOf("1" to 403)

        h.collect("0").completed()

        awaitTrue("Folders live") { foldersOffer() is ViewOffer.Live }
        assertTrue(dao.recordedCalls.any { it.endpointClass == PlexLibrarySource.ENDPOINT_CLASS_FOLDERS && it.rangeSupported == true })
        assertEquals(listOf("/library/sections/1/folder", "/library/sections/2/folder"), fake.folderRequests().map { it.pathOnly() })
    }

    @Test
    fun `a first section that answers ends the probe, the second never asked`() = runBlocking<Unit> {
        reopen()
        twoSections()

        h.collect("0").completed()

        awaitTrue("Folders live") { foldersOffer() is ViewOffer.Live }
        assertEquals(listOf("/library/sections/1/folder"), fake.folderRequests().map { it.pathOnly() })
    }

    @Test
    fun `every section refusing with 403 or 404 greys Folders as not listing its folders, recorded`() = runBlocking<Unit> {
        val dao = reopen()
        twoSections()
        fake.folderStatusBySection = mapOf("1" to 403, "2" to 404)

        h.collect("0").completed()

        awaitTrue("Folders greyed") { foldersOffer() == ViewOffer.Greyed(GreyedReason.NO_FOLDERS_LISTED) }
        assertTrue(dao.recordedCalls.any { it.endpointClass == PlexLibrarySource.ENDPOINT_CLASS_FOLDERS && it.rangeSupported == false })
        assertEquals(2, fake.folderRequests().size)
    }

    @Test
    fun `one fault and one refusal with no answer is unanswered, nothing recorded, asked again`() = runBlocking<Unit> {
        val dao = reopen()
        twoSections()
        fake.folderStatusBySection = mapOf("1" to 500, "2" to 403)

        h.collect("0").completed()

        awaitTrue("Folders greyed") { foldersOffer() == ViewOffer.Greyed(GreyedReason.UNANSWERED) }
        assertTrue(dao.recordedCalls.isEmpty())

        fake.folderStatusBySection = emptyMap()
        h.collect("0").completed()
        awaitTrue("Folders live on the next visit") { foldersOffer() is ViewOffer.Live }
    }

    // ------------------------------------------------------------ an empty answer decides nothing

    private fun emptyTree(vararg sections: String) {
        fake.folderTree = sections.associateWith { mapOf("" to emptyList<PlexLibraryServer.FolderRow>()) }
    }

    @Test
    fun `every answering section empty greys Folders as not listing its folders, records nothing, and goes live once a row appears`() = runBlocking<Unit> {
        val dao = reopen()
        twoSections()
        emptyTree("1", "2")

        h.collect("0").completed()

        awaitTrue("Folders greyed") { foldersOffer() == ViewOffer.Greyed(GreyedReason.NO_FOLDERS_LISTED) }
        assertTrue("nothing recorded", dao.recordedCalls.isEmpty())
        assertEquals("both sections asked", 2, fake.folderRequests().size)

        fake.folderTree = mapOf("1" to mapOf("" to listOf(Dir("/a", "A"))), "2" to mapOf("" to emptyList()))
        h.collect("0").completed()
        awaitTrue("Folders live once a row is listed") { foldersOffer() is ViewOffer.Live }
        assertTrue(dao.recordedCalls.any { it.endpointClass == PlexLibrarySource.ENDPOINT_CLASS_FOLDERS && it.rangeSupported == true })
    }

    @Test
    fun `an empty first section and rows in the second make Folders live, recorded`() = runBlocking<Unit> {
        val dao = reopen()
        twoSections()
        fake.folderTree = mapOf("1" to mapOf("" to emptyList()), "2" to mapOf("" to listOf(Dir("/b", "B"))))

        h.collect("0").completed()

        awaitTrue("Folders live") { foldersOffer() is ViewOffer.Live }
        assertTrue(dao.recordedCalls.any { it.endpointClass == PlexLibrarySource.ENDPOINT_CLASS_FOLDERS && it.rangeSupported == true })
        assertEquals(2, fake.folderRequests().size)
    }

    @Test
    fun `an empty section and a refusal greys Folders as not listing its folders, nothing recorded`() = runBlocking<Unit> {
        val dao = reopen()
        twoSections()
        fake.folderTree = mapOf("1" to mapOf("" to emptyList()))
        fake.folderStatusBySection = mapOf("2" to 403)

        h.collect("0").completed()

        awaitTrue("Folders greyed") { foldersOffer() == ViewOffer.Greyed(GreyedReason.NO_FOLDERS_LISTED) }
        assertTrue("nothing recorded", dao.recordedCalls.isEmpty())
    }

    @Test
    fun `an empty section and a fault is unanswered, nothing recorded`() = runBlocking<Unit> {
        val dao = reopen()
        twoSections()
        fake.folderTree = mapOf("1" to mapOf("" to emptyList()))
        fake.folderStatusBySection = mapOf("2" to 500)

        h.collect("0").completed()

        awaitTrue("Folders greyed") { foldersOffer() == ViewOffer.Greyed(GreyedReason.UNANSWERED) }
        assertTrue(dao.recordedCalls.isEmpty())
    }

    @Test
    fun `one empty music section greys Folders, and a listing the same section later gives is offered`() = runBlocking<Unit> {
        val dao = reopen()
        emptyTree("1")

        h.collect("0").completed()
        awaitTrue("Folders greyed") { foldersOffer() == ViewOffer.Greyed(GreyedReason.NO_FOLDERS_LISTED) }
        assertTrue(dao.recordedCalls.isEmpty())

        fake.folderTree = mapOf("1" to mapOf("" to listOf(File(song("w", "Whole")))))
        h.collect("0").completed()
        awaitTrue("Folders live") { foldersOffer() is ViewOffer.Live }
    }

    @Test
    fun `no music section at all greys Folders as not listing its folders, nothing asked or recorded`() = runBlocking<Unit> {
        val dao = reopen()
        fake.sections = listOf(PlexLibraryServer.Section("9", "Films", "movie"))

        h.collect("0").completed()
        awaitTrue("Folders greyed") { foldersOffer() == ViewOffer.Greyed(GreyedReason.NO_FOLDERS_LISTED) }
        assertEquals("no folder listing is asked of a movie section", 0, fake.folderRequests().size)
        assertTrue(dao.recordedCalls.isEmpty())
    }

    @Test
    fun `a section whose only top-level row is a stub that hydrates to an album lists nothing showable, so Folders is greyed and nothing recorded`() = runBlocking<Unit> {
        val dao = reopen()
        fake.hydration = mapOf("x" to song("x", "NotATrack"))
        fake.hydratesAsAlbum = setOf("x")
        fake.folderTree = mapOf("1" to mapOf("" to listOf(Stub("x", "NotATrack"))))

        h.collect("0").completed()

        awaitTrue("Folders greyed") { foldersOffer() == ViewOffer.Greyed(GreyedReason.NO_FOLDERS_LISTED) }
        assertTrue("nothing recorded", dao.recordedCalls.isEmpty())
    }

    private fun noFalseVerdict(dao: FakeServerEndpointDossierDao) =
        assertTrue("no false verdict: ${dao.recordedCalls}", dao.recordedCalls.none { it.rangeSupported == false })

    @Test
    fun `a stub-only folder page whose hydration is refused with 403 or 404 is undecided, never a refusal`() = runBlocking<Unit> {
        for (status in listOf(403, 404)) {
            val dao = reopen()
            fake.hydrationStatus = status
            fake.hydration = mapOf("a" to song("a", "Alpha"))
            fake.folderTree = mapOf("1" to mapOf("" to listOf(Stub("a", "Alpha"))))

            h.collect("0").completed()

            awaitTrue("Folders greyed after $status") { foldersOffer() == ViewOffer.Greyed(GreyedReason.NO_FOLDERS_LISTED) }
            assertTrue("the stubs were asked for after $status", fake.hydrationRequests().isNotEmpty())
            assertTrue("nothing recorded after $status: ${dao.recordedCalls}", dao.recordedCalls.isEmpty())
        }
    }

    @Test
    fun `every section's hydration refused is undecided, not a refusal`() = runBlocking<Unit> {
        val dao = reopen()
        twoSections()
        fake.hydrationStatus = 403
        fake.hydration = mapOf("a" to song("a", "Alpha"), "b" to song("b", "Bravo"))
        fake.folderTree = mapOf("1" to mapOf("" to listOf(Stub("a", "Alpha"))), "2" to mapOf("" to listOf(Stub("b", "Bravo"))))

        h.collect("0").completed()

        awaitTrue("Folders greyed") { foldersOffer() == ViewOffer.Greyed(GreyedReason.NO_FOLDERS_LISTED) }
        assertEquals(2, fake.folderRequests().size)
        noFalseVerdict(dao)
        assertTrue(dao.recordedCalls.isEmpty())
    }

    @Test
    fun `one section's hydration refused and another showable makes Folders live, recorded`() = runBlocking<Unit> {
        val dao = reopen()
        twoSections()
        fake.hydrationStatus = 403
        fake.hydration = mapOf("a" to song("a", "Alpha"))
        fake.folderTree = mapOf("1" to mapOf("" to listOf(Stub("a", "Alpha"))), "2" to mapOf("" to listOf(Dir("/b", "B"))))

        h.collect("0").completed()

        awaitTrue("Folders live") { foldersOffer() is ViewOffer.Live }
        assertTrue(dao.recordedCalls.any { it.endpointClass == PlexLibrarySource.ENDPOINT_CLASS_FOLDERS && it.rangeSupported == true })
    }

    @Test
    fun `a 5xx on hydration is a fault, unanswered and unrecorded, unless a later section lists`() = runBlocking<Unit> {
        val dao = reopen()
        fake.hydrationStatus = 500
        fake.hydration = mapOf("a" to song("a", "Alpha"))
        fake.folderTree = mapOf("1" to mapOf("" to listOf(Stub("a", "Alpha"))))
        h.collect("0").completed()
        awaitTrue("Folders unanswered") { foldersOffer() == ViewOffer.Greyed(GreyedReason.UNANSWERED) }
        assertTrue(dao.recordedCalls.isEmpty())

        val own = reopen()
        twoSections()
        fake.hydrationStatus = 500
        fake.hydration = mapOf("a" to song("a", "Alpha"))
        fake.folderTree = mapOf("1" to mapOf("" to listOf(Stub("a", "Alpha"))), "2" to mapOf("" to listOf(Dir("/b", "B"))))
        h.collect("0").completed()
        awaitTrue("Folders live from the later section") { foldersOffer() is ViewOffer.Live }
        assertEquals(2, fake.folderRequests().size)
        assertTrue(own.recordedCalls.any { it.rangeSupported == true })
    }

    @Test
    fun `a rejected credential on the hydration call ends the probe there, the next section never asked`() = runBlocking<Unit> {
        val dao = reopen()
        twoSections()
        fake.hydrationStatus = 401
        fake.hydration = mapOf("a" to song("a", "Alpha"))
        fake.folderTree = mapOf("1" to mapOf("" to listOf(Stub("a", "Alpha"))), "2" to mapOf("" to listOf(Dir("/b", "B"))))

        h.collect("0")

        awaitTrue("Folders greyed unanswered") { foldersOffer() == ViewOffer.Greyed(GreyedReason.UNANSWERED) }
        assertEquals(1, fake.folderRequests().size)
        assertTrue(dao.recordedCalls.isEmpty())
    }

    // ------------------------------------------------------------ a stub that hydrates to something else

    @Test
    fun `a stub that hydrates to an album is dropped like a typed non-track row, and the listing completes`() = runBlocking<Unit> {
        fake.hydration = mapOf("a" to song("a", "Alpha"), "x" to song("x", "NotATrack"), "b" to song("b", "Bravo"))
        fake.hydratesAsAlbum = setOf("x")
        fake.folderTree = mapOf("1" to mapOf("" to listOf(Stub("a", "Alpha"), Stub("x", "NotATrack"), Stub("b", "Bravo"))))

        val results = h.collect(PlexLibrarySource.FOLDERS_CONTAINER_ID)

        assertEquals(listOf("Alpha", "Bravo"), results.tracks().map { it.title })
        results.completed()
    }

    @Test
    fun `a stub the server does not return at all still ends the listing in the named stop`() = runBlocking<Unit> {
        fake.hydration = mapOf("a" to song("a", "Alpha"), "x" to song("x", "NotATrack"))
        fake.hydratesAsAlbum = setOf("x")
        fake.folderTree = mapOf("1" to mapOf("" to listOf(Stub("a", "Alpha"), Stub("x", "NotATrack"), Stub("lost", "Lost"))))

        assertEquals(BROWSE_STOPPED_ITEMS_CAUSE, h.collect(PlexLibrarySource.FOLDERS_CONTAINER_ID).partial().cause)
    }

    // ------------------------------------------------------------ a trust fault or a rejected credential ends the probe at once

    /** A client whose calls to section [sectionKey]'s folder listing fail the TLS handshake. */
    private fun trustFaultOn(vararg sectionKeys: String) = okhttp3.OkHttpClient.Builder()
        .addInterceptor { chain ->
            val path = chain.request().url.encodedPath
            if (sectionKeys.any { path == "/library/sections/$it/folder" }) throw javax.net.ssl.SSLHandshakeException("pin mismatch")
            chain.proceed(chain.request())
        }
        .build()

    private fun reopenWithTrustFault(vararg sectionKeys: String): FakeServerEndpointDossierDao {
        h.stop()
        val dao = FakeServerEndpointDossierDao()
        h = PlexSourceHarness(dossier = dao, http = trustFaultOn(*sectionKeys))
        return dao
    }

    @Test
    fun `a trust fault on the first section ends the probe there, never asking the second, and Folders is not offered`() = runBlocking<Unit> {
        val dao = reopenWithTrustFault("1")
        twoSections()

        h.collect("0").completed()

        awaitTrue("Folders greyed") { foldersOffer() == ViewOffer.Greyed(GreyedReason.UNANSWERED) }
        assertTrue("nothing recorded", dao.recordedCalls.isEmpty())
        assertTrue("the second section was never asked: ${fake.folderRequests().map { it.pathOnly() }}", fake.folderRequests().isEmpty())
        Thread.sleep(200)
        assertEquals(ViewOffer.Greyed(GreyedReason.UNANSWERED), foldersOffer())
    }

    @Test
    fun `a plain fault on the first section and a trust fault on the second surfaces the trust fault, recording nothing`() = runBlocking<Unit> {
        val dao = reopenWithTrustFault("2")
        twoSections()
        fake.folderStatusBySection = mapOf("1" to 500)

        h.collect("0").completed()

        awaitTrue("Folders greyed") { foldersOffer() == ViewOffer.Greyed(GreyedReason.UNANSWERED) }
        assertTrue("nothing recorded, neither a verdict nor a refusal", dao.recordedCalls.isEmpty())
        assertEquals("section 1 was asked and answered 500", listOf("/library/sections/1/folder"), fake.folderRequests().map { it.pathOnly() })
        Thread.sleep(200)
        assertEquals("a trust fault is no refusal: it is asked again, not recorded not-capable", ViewOffer.Greyed(GreyedReason.UNANSWERED), foldersOffer())
    }

    @Test
    fun `a refusal on the first section and a trust fault on the second is not recorded as a refusal`() = runBlocking<Unit> {
        val dao = reopenWithTrustFault("2")
        twoSections()
        fake.folderStatusBySection = mapOf("1" to 403)

        h.collect("0").completed()

        awaitTrue("Folders greyed unanswered") { foldersOffer() == ViewOffer.Greyed(GreyedReason.UNANSWERED) }
        assertTrue(dao.recordedCalls.isEmpty())
    }

    @Test
    fun `a rejected credential on the first section ends the probe there, the second never asked`() = runBlocking<Unit> {
        val dao = reopen()
        twoSections()
        fake.folderStatusBySection = mapOf("1" to 401)

        h.collect("0").completed()

        awaitTrue("Folders greyed") { foldersOffer() == ViewOffer.Greyed(GreyedReason.UNANSWERED) }
        assertTrue(dao.recordedCalls.isEmpty())
        assertEquals(listOf("/library/sections/1/folder"), fake.folderRequests().map { it.pathOnly() })
    }

    // ------------------------------------------------------------ hydration is paged and chunked

    @Test
    fun `a folder page of 250 stubs hydrates in three requests carrying paging, and lists in server order`() = runBlocking<Unit> {
        val ids = (0 until 250).map { "h%03d".format(it) }
        fake.hydration = ids.associateWith { song(it, "Song $it") }
        fake.folderTree = mapOf("1" to mapOf("" to ids.map { Stub(it, "Song $it") }))

        val results = h.collect(PlexLibrarySource.FOLDERS_CONTAINER_ID, 500)

        assertEquals(ids.map { "Song $it" }, results.tracks().map { it.title })
        results.completed()
        val asked = fake.hydrationRequests()
        assertEquals(3, asked.size)
        assertEquals(listOf(100, 100, 50), asked.map { it.pathOnly().removePrefix("/library/metadata/").split(",").size })
        assertEquals("every id asked once, in order", ids, asked.flatMap { it.pathOnly().removePrefix("/library/metadata/").split(",") })
        for (r in asked) {
            val n = r.pathOnly().removePrefix("/library/metadata/").split(",").size
            assertEquals("start header", "0", r.getHeader("X-Plex-Container-Start"))
            assertEquals("start query", "0", r.param("X-Plex-Container-Start"))
            assertTrue("size header covers the batch", (r.getHeader("X-Plex-Container-Size")?.toIntOrNull() ?: 0) >= n)
            assertEquals("size agrees in the query", r.getHeader("X-Plex-Container-Size"), r.param("X-Plex-Container-Size"))
        }
    }

    // ------------------------------------------------------------ a fault that is not Plex's own

    private class ThrowingWitness(private val inner: FakeNetworkTrackWitnessDao = FakeNetworkTrackWitnessDao()) : NetworkTrackWitnessDao by inner {
        override suspend fun touchExisting(
            serverId: String, nativeId: String, lane: ServerLane, artist: String?, album: String?, title: String?,
            trackNumber: Int?, durationSec: Int?, mbid: String?, locatorPath: String?, locatorBasename: String?,
            witnessTier: com.voxmachinaaudio.player.data.db.WitnessTier, atMs: Long,
        ): Int = throw IllegalStateException("the store is gone")
    }

    @Test
    fun `a store that throws while the walk stamps never fails Plex Play folder, the stamp being best effort`() = runBlocking<Unit> {
        reopen(witness = ThrowingWitness())
        fake.folderTree = mapOf("1" to mapOf("" to listOf(File(song("w", "Whole")))))

        val result = source.folderTreeTracks("sectionfolders:1") {}

        assertEquals(listOf("Whole"), (result as FolderTreeResult.Tracks).tracks.map { it.title })
    }

    @Test
    fun `a body that is not JSON ends Plex Play folder in Failed, never a crash`() = runBlocking<Unit> {
        fake.folderTree = mapOf("1" to mapOf("" to listOf(File(song("w", "Whole")))))
        fake.garbageWhen = { it.pathOnly().endsWith("/folder") }

        val result = source.folderTreeTracks("sectionfolders:1") {}

        assertTrue("$result", result is FolderTreeResult.Failed)
    }

    @Test
    fun `a body that is not JSON ends Jellyfin Play folder in Failed, never a crash`() = runBlocking<Unit> {
        val harness = JellyfinSourceHarness()
        jf = harness
        harness.fake.views = listOf(JellyfinLibraryServer.View("lib", "Music", "music"))
        harness.fake.tree = mapOf(
            "f-root" to listOf(JellyfinLibraryServer.Leaf(JellyfinLibraryServer.Song(id = "j1", title = "One", path = "/srv/music/Root/One.flac"))),
        )
        harness.fake.garbageWhen = { it.requestUrl!!.encodedPath == "/Items" }

        val result = harness.source.folderTreeTracks("folder:f-root") {}

        assertTrue("$result", result is FolderTreeResult.Failed)
    }

    @Test
    fun `a store that throws while Jellyfin's walk stamps never fails its Play folder either`() = runBlocking<Unit> {
        val harness = JellyfinSourceHarness(witnessDao = ThrowingWitness())
        jf = harness
        harness.fake.views = listOf(JellyfinLibraryServer.View("lib", "Music", "music"))
        harness.fake.tree = mapOf(
            "f-root" to listOf(JellyfinLibraryServer.Leaf(JellyfinLibraryServer.Song(id = "j1", title = "One", path = "/srv/music/Root/One.flac"))),
        )

        assertEquals(listOf("One"), (harness.source.folderTreeTracks("folder:f-root") {} as FolderTreeResult.Tracks).tracks.map { it.title })
    }
}
