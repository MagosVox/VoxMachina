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
import com.voxmachinaaudio.player.data.db.FakeServerEndpointDossierDao
import com.voxmachinaaudio.player.data.db.ServerLane
import com.voxmachinaaudio.player.network.credential.CredentialProviderRegistry
import com.voxmachinaaudio.player.network.library.BrowsePageResult
import com.voxmachinaaudio.player.network.library.BrowseSort
import com.voxmachinaaudio.player.network.library.GreyedReason
import com.voxmachinaaudio.player.network.library.NetworkContainer
import com.voxmachinaaudio.player.network.library.ViewOffer
import com.voxmachinaaudio.player.network.library.NetworkTrack
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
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

/**
 * The Subsonic Artists view over a mock server shaped like a live OpenSubsonic library: the
 * artist-roles check and the offer it settles, the artists root, and one artist's songs found by
 * name search and filtered by artist id.
 */
class SubsonicLibrarySourceArtistsTest {

    private val serverId = "artists-server"
    private val quotedEmpty = "\"\""
    private val rolesClass = "subsonic-artist-roles"
    private lateinit var server: ArtistsServer
    private lateinit var dao: FakeServerEndpointDossierDao
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val trustChanged = mutableListOf<String>()

    @Before
    fun setUp() {
        server = ArtistsServer()
        dao = FakeServerEndpointDossierDao()
        server.artists = listOf(
            ArtistsServer.Artist("a1", "Zed Performer", listOf("artist", "maincredit")),
            ArtistsServer.Artist("a2", "Composer Only", listOf("composer")),
            ArtistsServer.Artist("a3", "Alpha Band", listOf("albumartist", "artist", "composer", "maincredit"), albumCount = 0),
        )
        server.songs = listOf(
            ArtistsServer.Song("s1", "Opening", listOf("a1"), listOf("Zed Performer"), album = "First"),
            ArtistsServer.Song("s2", "Closing", listOf("a1", "a3"), listOf("Zed Performer", "Alpha Band"), album = "First"),
            ArtistsServer.Song("s3", "Other", listOf("a1"), listOf("Zed Performer"), album = "Second"),
        )
    }

    @After
    fun tearDown() {
        scope.cancel()
        CredentialProviderRegistry.resetForTest()
        server.stop()
    }

    private fun source(
        withDossier: Boolean = true,
        http: OkHttpClient = OkHttpClient(),
        checkScope: CoroutineScope = scope,
    ): SubsonicLibrarySource {
        val host = server.start()
        CredentialProviderRegistry.register(
            serverId,
            SubsonicCredentialProvider("archmagos", "secret", SubsonicAuthScheme.TokenSalt, host),
        )
        return SubsonicLibrarySource(
            SubsonicApiClient(host, http), serverId, "Artists Server",
            dossierDao = if (withDossier) dao else null,
            onTrustChanged = { trustChanged += it },
            probeScope = checkScope,
        )
    }

    private fun SubsonicLibrarySource.artistsOffer(): ViewOffer? = browseViews().value[LibraryViewMode.ARTISTS]

    /** Waits for the Artists offer to leave [ViewOffer.Checking]; the check runs on its own scope. */
    private fun SubsonicLibrarySource.settledOffer(): ViewOffer {
        val deadline = System.nanoTime() + 15_000_000_000L
        while (artistsOffer() == ViewOffer.Checking && System.nanoTime() < deadline) Thread.sleep(10)
        return artistsOffer()!!
    }

    private suspend fun SubsonicLibrarySource.rolesCheckedByVisit(): ViewOffer {
        browseTracks(SubsonicLibrarySource.ROOT_CONTAINER_ID, 500, BrowseSort.ServerDefault).toList()
        return settledOffer()
    }

    private suspend fun SubsonicLibrarySource.collect(containerId: String): List<BrowsePageResult> =
        browseTracks(containerId, 500, BrowseSort.ServerDefault).toList()

    private fun List<BrowsePageResult>.containers(): List<NetworkContainer> = flatMap {
        when (it) {
            is BrowsePageResult.Page -> it.containers
            is BrowsePageResult.PartialWithError -> emptyList()
            else -> emptyList()
        }
    }

    private fun List<BrowsePageResult>.tracks(): List<NetworkTrack> =
        filterIsInstance<BrowsePageResult.Page>().flatMap { it.tracks }

    /** One ordinary call first, so the client has seen the type the server declares (a name query needs it). */
    private suspend fun SubsonicLibrarySource.learnServerType() {
        collect(SubsonicLibrarySource.ARTISTS_CONTAINER_ID)
        server.requests.clear()
    }

    private fun songQueries() = server.songRequests().map { it.requestUrl!!.queryParameter("query") }.distinct()

    private fun performerId(id: String, name: String) =
        SubsonicLibrarySource.PERFORMER_PREFIX + SubsonicLibrarySource.lengthPrefixed(id, name)

    // ------------------------------------------------------------ the roles check

    @Test
    fun `with no recorded row Artists starts as Checking, and without a dossier it starts greyed unanswered`() = runBlocking {
        assertEquals(ViewOffer.Checking, source().artistsOffer())
        server.stop()
        server = ArtistsServer()
        assertEquals(ViewOffer.Greyed(GreyedReason.UNANSWERED), source(withDossier = false).artistsOffer())
    }

    @Test
    fun `roles on an artist and artists on a song make Artists live and record the row`() = runBlocking {
        val source = source()

        assertEquals(ViewOffer.Live(SubsonicLibrarySource.PERFORMERS_CONTAINER_ID), source.rolesCheckedByVisit())

        assertEquals(true, dao.byKey(serverId, rolesClass)!!.rangeSupported)
        val probe = server.roleProbeRequests().single()
        val url = probe.requestUrl!!
        assertEquals(quotedEmpty, url.queryParameter("query"))
        assertEquals(listOf("20", "0", "20"), listOf("artistCount", "albumCount", "songCount").map { url.queryParameter(it) })
    }

    @Test
    fun `artists without roles grey Artists as not marking performers and record not capable`() = runBlocking {
        server.sendsRoles = false
        val source = source()

        assertEquals(ViewOffer.Greyed(GreyedReason.NO_PERFORMER_ROLES), source.rolesCheckedByVisit())
        assertEquals(false, dao.byKey(serverId, rolesClass)!!.rangeSupported)
    }

    @Test
    fun `a song without the artists array greys Artists the same way`() = runBlocking {
        server.sendsSongArtists = false
        val source = source()

        assertEquals(ViewOffer.Greyed(GreyedReason.NO_PERFORMER_ROLES), source.rolesCheckedByVisit())
        assertEquals(false, dao.byKey(serverId, rolesClass)!!.rangeSupported)
    }

    @Test
    fun `no artist back leaves the check undecided, records nothing, and greys Artists as listing no artists`() = runBlocking {
        server.artists = emptyList()
        val source = source()

        val offer = source.rolesCheckedByVisit()

        assertEquals(ViewOffer.Greyed(GreyedReason.NO_ARTISTS_LISTED), offer)
        assertNull(dao.byKey(serverId, rolesClass))
    }

    @Test
    fun `a server fault in the check records nothing and greys Artists as unanswered`() = runBlocking {
        server.fault = ArtistsServer.Fault.HTTP_500
        val source = source()

        assertEquals(ViewOffer.Greyed(GreyedReason.UNANSWERED), source.rolesCheckedByVisit())
        assertNull(dao.byKey(serverId, rolesClass))
    }

    @Test
    fun `a credential rejection in the check records nothing and the root shows the auth error`() = runBlocking {
        server.fault = ArtistsServer.Fault.AUTH_REJECTED
        val source = source()

        val results = source.collect(SubsonicLibrarySource.PERFORMERS_CONTAINER_ID)
        Thread.sleep(500)

        assertTrue((results.last() as BrowsePageResult.Error).isAuthRequired)
        assertEquals("a first check that fails on credentials or trust greys as unanswered", ViewOffer.Greyed(GreyedReason.UNANSWERED), source.artistsOffer())
        assertNull(dao.byKey(serverId, rolesClass))
    }

    @Test
    fun `a trust fault in the check reports trust changed and records nothing`() = runBlocking {
        val pin = com.voxmachinaaudio.player.network.trust.TlsTrustLadder.PinMismatchException("h", 443, serverId)
        val http = OkHttpClient.Builder().addInterceptor {
            throw javax.net.ssl.SSLHandshakeException("refused").also { e -> e.initCause(pin) }
        }.build()
        val source = source(http = http)

        source.collect(SubsonicLibrarySource.ROOT_CONTAINER_ID)
        val deadline = System.nanoTime() + 15_000_000_000L
        while (trustChanged.isEmpty() && System.nanoTime() < deadline) Thread.sleep(10)

        assertEquals("a first check that fails on credentials or trust greys as unanswered", ViewOffer.Greyed(GreyedReason.UNANSWERED), source.artistsOffer())
        assertTrue("trust changed reported", trustChanged.isNotEmpty() && trustChanged.all { it == serverId })
        assertNull(dao.byKey(serverId, rolesClass))
    }

    @Test
    fun `a recorded row decides the offer at once and is never probed`() = runBlocking {
        dao.recordWitness(
            serverId = serverId, lane = ServerLane.SUBSONIC, endpointClass = rolesClass, serverVersionOrBuild = null,
            rangeSupported = true, attestationSource = com.voxmachinaaudio.player.data.db.AttestationSource.LIVE_PROBE, attestedAtMs = 1L,
        )
        val source = source()

        assertEquals(ViewOffer.Live(SubsonicLibrarySource.PERFORMERS_CONTAINER_ID), source.settledOffer())
        source.rolesCheckedByVisit()
        assertTrue(server.roleProbeRequests().isEmpty())
    }

    @Test
    fun `an unanswered check asks again on the next visit`() = runBlocking {
        server.fault = ArtistsServer.Fault.HTTP_500
        val source = source()
        source.rolesCheckedByVisit()
        server.fault = null

        val offer = source.rolesCheckedByVisit()
        val deadline = System.nanoTime() + 15_000_000_000L
        while (source.artistsOffer() !is ViewOffer.Live && System.nanoTime() < deadline) Thread.sleep(10)

        assertTrue("was $offer then ${source.artistsOffer()}", source.artistsOffer() is ViewOffer.Live)
        assertEquals(true, dao.byKey(serverId, rolesClass)!!.rangeSupported)
    }

    // ------------------------------------------------------------ the artists root

    @Test
    fun `the artists root keeps only artists marked with the artist role, with the playlists folder first`() = runBlocking {
        val results = source().collect(SubsonicLibrarySource.PERFORMERS_CONTAINER_ID)

        val ids = results.containers().map { it.id }
        assertEquals("playlists", ids.first())
        assertEquals(
            listOf(performerId("a1", "Zed Performer"), performerId("a3", "Alpha Band")),
            ids.filter { it.startsWith(SubsonicLibrarySource.PERFORMER_PREFIX) },
        )
        assertTrue(results.last() is BrowsePageResult.Completed)
        assertEquals(listOf("0", "3"), server.artistSweepRequests().map { it.requestUrl!!.queryParameter("artistOffset") })
        assertEquals(quotedEmpty, server.artistSweepRequests().first().requestUrl!!.queryParameter("query"))
    }

    @Test
    fun `the artists root pages by raw size, dedupes by id, and sorts nothing itself`() = runBlocking {
        server.artists = (0 until 1_203).map { ArtistsServer.Artist("p$it", "Name %04d".format(it), listOf("artist")) }
        val results = source().collect(SubsonicLibrarySource.PERFORMERS_CONTAINER_ID)

        assertEquals(1_203, results.containers().count { it.id.startsWith(SubsonicLibrarySource.PERFORMER_PREFIX) })
        assertEquals(listOf("0", "500", "1000", "1203"), server.artistSweepRequests().map { it.requestUrl!!.queryParameter("artistOffset") })
    }

    @Test
    fun `a server that repeats the artists page ends in the named partial result with what was gathered`() = runBlocking {
        server.artists = (0 until 1_203).map { ArtistsServer.Artist("p$it", "Name %04d".format(it), listOf("artist")) }
        server.ignoresArtistOffset = true

        val results = source().collect(SubsonicLibrarySource.PERFORMERS_CONTAINER_ID)

        val partial = results.last() as BrowsePageResult.PartialWithError
        assertEquals("The server sent the same results twice; the results gathered so far are shown.", partial.cause)
        assertEquals(500, partial.containers.count { it.id.startsWith(SubsonicLibrarySource.PERFORMER_PREFIX) })
    }

    @Test
    fun `a fault in the artists sweep before any row stays typed, after rows it is the stopped-answering partial`() = runBlocking {
        server.fault = ArtistsServer.Fault.HTTP_500
        val results = source().collect(SubsonicLibrarySource.PERFORMERS_CONTAINER_ID)

        assertTrue(results.last() is BrowsePageResult.Error)
        assertTrue(results.none { it is BrowsePageResult.Completed })
    }

    // ------------------------------------------------------------ one artist's songs

    @Test
    fun `an artist drill searches by the name and keeps only songs crediting the id, as albums once each`() = runBlocking {
        // Another artist's song whose title holds the name is over-fetched by the name query.
        server.songs = server.songs + ArtistsServer.Song("s9", "Zed Performer Tribute", listOf("zz"), listOf("Someone Else"), album = "Tribute")
        val source = source()
        source.learnServerType()

        val results = source.collect(performerId("a1", "Zed Performer"))

        val request = server.songRequests().first().requestUrl!!
        assertEquals("Zed Performer", request.queryParameter("query"))
        assertTrue("getArtist is never used", server.requests.none { it.path.orEmpty().contains("getArtist") })
        assertEquals(
            listOf("album:al-First", "album:al-Second"),
            results.containers().map { it.id },
        )
        assertEquals("the Tracks tab's songs come from the same sweep", listOf("Opening", "Closing", "Other"), results.tracks().map { it.title })
        assertTrue(results.last() is BrowsePageResult.Completed)
    }

    @Test
    fun `an album opened from an artist opens whole, with every song on it`() = runBlocking {
        val results = source().collect("album:al-First")

        // No track numbers on the wire: title order, as the local album page.
        assertEquals(listOf("Closing", "Opening"), results.tracks().map { it.title })
    }

    @Test
    fun `a one-byte name gathers the whole song list by the empty query and filters it by id`() = runBlocking {
        server.artists = server.artists + ArtistsServer.Artist("x1", "X", listOf("artist"))
        server.songs = server.songs + ArtistsServer.Song("s7", "Lone", listOf("x1"), listOf("X"), album = "Solo")
        val source = source()

        val results = source.collect(performerId("x1", "X"))

        assertEquals(quotedEmpty, server.songRequests().first().requestUrl!!.queryParameter("query"))
        assertEquals(
            listOf("album:al-Solo"),
            results.containers().map { it.id },
        )
    }

    @Test
    fun `an artist with no credited songs ends in the named line, never an empty folder`() = runBlocking {
        val source = source()
        source.learnServerType()
        val results = source.collect(performerId("nobody", "Nobody Here"))

        val error = results.last() as BrowsePageResult.Error
        assertEquals("No songs by this artist were found on this server.", error.cause)
        assertTrue(results.none { it is BrowsePageResult.Completed })
    }

    @Test
    fun `when songs carry no artists array every drill ends in the named line`() = runBlocking {
        server.sendsSongArtists = false

        val results = source().collect(performerId("a1", "Zed Performer"))

        assertEquals("No songs by this artist were found on this server.", (results.last() as BrowsePageResult.Error).cause)
    }

    @Test
    fun `a name search that keeps nothing runs once more over the whole song list and keeps by id`() = runBlocking {
        server.artists = server.artists + ArtistsServer.Artist("q1", "Quiet Name", listOf("artist"))
        // The song credits q1 but its title, album and credited name do not hold the artist's name.
        server.songs = server.songs + ArtistsServer.Song("s8", "Plain", listOf("q1"), listOf("Someone"), album = "Hush")

        val source = source()
        source.learnServerType()
        val results = source.collect(performerId("q1", "Quiet Name"))

        assertEquals(
            listOf("Quiet Name", quotedEmpty),
            server.songRequests().map { it.requestUrl!!.queryParameter("query") }.distinct(),
        )
        assertEquals(listOf("Plain"), results.tracks().map { it.title })
        assertTrue(results.last() is BrowsePageResult.Completed)
    }

    @Test
    fun `a name search and its fallback that keep nothing end in the named line after exactly two sweeps`() = runBlocking {
        val source = source()
        source.learnServerType()
        val results = source.collect(performerId("nobody", "Nobody Here"))

        assertEquals(
            listOf("Nobody Here", quotedEmpty),
            server.songRequests().map { it.requestUrl!!.queryParameter("query") }.distinct(),
        )
        assertEquals("No songs by this artist were found on this server.", (results.last() as BrowsePageResult.Error).cause)
    }

    @Test
    fun `an album artist page lists the albums from getArtist, then each album's songs`() = runBlocking {
        val results = source().collect("artist:a1")

        assertEquals(listOf("album:al-First", "album:al-Second"), results.containers().map { it.id })
        assertEquals(listOf("Opening", "Closing", "Other"), results.tracks().map { it.title })
        val last = results.last() as BrowsePageResult.Completed
        assertEquals(3, last.totalTracks)
        assertEquals(2, last.totalContainers)
    }

    @Test
    fun `an undecided check greys Artists, and the next root opening checks again and lights it up`() = runBlocking {
        server.artists = emptyList()
        val source = source()
        assertEquals(ViewOffer.Greyed(GreyedReason.NO_ARTISTS_LISTED), source.rolesCheckedByVisit())
        assertNull(dao.byKey(serverId, rolesClass))

        server.artists = listOf(ArtistsServer.Artist("a1", "Zed Performer", listOf("artist")))
        server.requests.clear()
        source.collect(SubsonicLibrarySource.ROOT_CONTAINER_ID)
        val deadline = System.nanoTime() + 15_000_000_000L
        while (source.artistsOffer() !is ViewOffer.Live && System.nanoTime() < deadline) Thread.sleep(10)

        assertEquals("asked again", 1, server.roleProbeRequests().size)
        assertTrue(source.artistsOffer() is ViewOffer.Live)
        assertEquals(true, dao.byKey(serverId, rolesClass)!!.rangeSupported)
    }

    @Test
    fun `once live an undecided, unanswered or faulted check leaves Artists live and never shows Checking again`() = runBlocking {
        val source = source()
        assertTrue(source.rolesCheckedByVisit() is ViewOffer.Live)
        val seen = java.util.concurrent.CopyOnWriteArrayList<ViewOffer?>()
        val collector = scope.launch(Dispatchers.Unconfined) { source.browseViews().collect { seen += it[LibraryViewMode.ARTISTS] } }

        for (change in listOf<() -> Unit>(
            { server.artists = emptyList() },
            { server.artists = listOf(ArtistsServer.Artist("a1", "Zed", listOf("artist"))); server.fault = ArtistsServer.Fault.HTTP_500 },
        )) {
            dao.deleteForEndpoint(serverId, rolesClass)
            change()
            source.collect(SubsonicLibrarySource.ROOT_CONTAINER_ID)
            Thread.sleep(500)
            assertTrue("still live: ${source.artistsOffer()}", source.artistsOffer() is ViewOffer.Live)
        }
        collector.cancel()

        assertTrue("never Checking or greyed after live: $seen", seen.all { it is ViewOffer.Live })
    }

    @Test
    fun `a recorded not capable verdict still greys a live Artists`() = runBlocking {
        val source = source()
        assertTrue(source.rolesCheckedByVisit() is ViewOffer.Live)
        dao.deleteForEndpoint(serverId, rolesClass)
        server.sendsRoles = false

        source.collect(SubsonicLibrarySource.ROOT_CONTAINER_ID)
        val deadline = System.nanoTime() + 15_000_000_000L
        while (source.artistsOffer() is ViewOffer.Live && System.nanoTime() < deadline) Thread.sleep(10)

        assertEquals(ViewOffer.Greyed(GreyedReason.NO_PERFORMER_ROLES), source.artistsOffer())
    }

    @Test
    fun `a performer page sweeps by the name only on a server that declared itself Navidrome`() = runBlocking {
        val source = source()
        source.learnServerType()

        source.collect(performerId("a1", "Zed Performer"))

        assertEquals(listOf("Zed Performer"), songQueries())
    }

    @Test
    fun `on a server of another type a performer page goes straight to the full sweep kept by id, with no fallback`() = runBlocking {
        server.serverType = "gonic"
        val source = source()
        source.learnServerType()

        val results = source.collect(performerId("a1", "Zed Performer"))

        assertEquals(listOf(quotedEmpty), songQueries())
        assertEquals(listOf("Opening", "Closing", "Other"), results.tracks().map { it.title })
    }

    @Test
    fun `with no declared type, and before any reply, a performer page uses the full sweep`() = runBlocking {
        server.serverType = null
        val declared = source()
        declared.learnServerType()
        declared.collect(performerId("a1", "Zed Performer"))
        assertEquals(listOf(quotedEmpty), songQueries())
    }

    @Test
    fun `before the type is known a performer page uses the full sweep, and a zero-kept result gets no second sweep`() = runBlocking {
        val source = source()

        val results = source.collect(performerId("nobody", "Nobody Here"))

        assertEquals("the very first call has seen no type", listOf(quotedEmpty), songQueries())
        assertEquals("No songs by this artist were found on this server.", (results.last() as BrowsePageResult.Error).cause)
    }

    @Test
    fun `a check whose scope is cancelled never records`() = runBlocking {
        server.holdsRoleProbe = true
        val ownScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val source = source(checkScope = ownScope)
        source.collect(SubsonicLibrarySource.ROOT_CONTAINER_ID)
        val deadline = System.nanoTime() + 15_000_000_000L
        while (server.probeReached.count > 0L && System.nanoTime() < deadline) Thread.sleep(10)

        ownScope.cancel()
        server.releaseProbe()
        Thread.sleep(500)

        assertNull(dao.byKey(serverId, rolesClass))
        assertTrue("the offer never settled: ${source.artistsOffer()}", source.artistsOffer() !is ViewOffer.Live)
    }

    @Test
    fun `songs that none carry artists make a not capable verdict even when artists carry roles`() = runBlocking {
        server.songs = server.songs.map { it.copy(artistIds = null) }
        val source = source()

        assertEquals(ViewOffer.Greyed(GreyedReason.NO_PERFORMER_ROLES), source.rolesCheckedByVisit())
    }

    @Test
    fun `no songs back is undecided, greys Artists as listing no artists and records nothing`() = runBlocking {
        server.songs = emptyList()
        val source = source()

        assertEquals(ViewOffer.Greyed(GreyedReason.NO_ARTISTS_LISTED), source.rolesCheckedByVisit())
        assertNull(dao.byKey(serverId, rolesClass))
    }
}
