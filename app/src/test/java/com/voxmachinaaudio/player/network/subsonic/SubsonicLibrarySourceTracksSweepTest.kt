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

import com.voxmachinaaudio.player.data.db.AttestationSource
import com.voxmachinaaudio.player.data.db.FakeNetworkTrackWitnessDao
import com.voxmachinaaudio.player.data.db.FakeServerEndpointDossierDao
import com.voxmachinaaudio.player.data.db.ServerLane
import com.voxmachinaaudio.player.network.credential.CredentialProviderRegistry
import com.voxmachinaaudio.player.network.library.BrowsePageResult
import com.voxmachinaaudio.player.network.library.NetworkTrack
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * The Subsonic Tracks root over a mock server: the paging probe and the dossier row it writes,
 * and the empty-query song sweep that runs when the row says the server pages.
 */
class SubsonicLibrarySourceTracksSweepTest {

    private val serverId = "tracks-sweep-server"
    /** The two-character query `""` that asks a server for every song. */
    private val QUOTED_EMPTY = "\"\""
    private val pagedClass = "subsonic-search3-paged"
    private val legacyClass = "subsonic-search3-empty-query"
    private lateinit var songs: PagedSongsServer
    private lateinit var dao: FakeServerEndpointDossierDao
    private lateinit var witnessDao: FakeNetworkTrackWitnessDao

    @Before
    fun setUp() {
        songs = PagedSongsServer(total = 0)
        dao = FakeServerEndpointDossierDao()
        witnessDao = FakeNetworkTrackWitnessDao()
    }

    @After
    fun tearDown() {
        CredentialProviderRegistry.resetForTest()
        songs.stop()
    }

    private fun source(): SubsonicLibrarySource {
        val host = songs.start()
        CredentialProviderRegistry.register(
            serverId,
            SubsonicCredentialProvider("archmagos", "secret", SubsonicAuthScheme.TokenSalt, host),
        )
        return SubsonicLibrarySource(
            SubsonicApiClient(host, OkHttpClient()), serverId, "Sweep Server",
            witnessDao = witnessDao, dossierDao = dao,
        )
    }

    private suspend fun seedPaged(capable: Boolean) = dao.recordWitness(
        serverId = serverId, lane = ServerLane.SUBSONIC, endpointClass = pagedClass,
        serverVersionOrBuild = null, rangeSupported = capable,
        attestationSource = AttestationSource.LIVE_PROBE, attestedAtMs = 1L,
    )

    private suspend fun seedLegacy(value: Boolean) = dao.recordWitness(
        serverId = serverId, lane = ServerLane.SUBSONIC, endpointClass = legacyClass,
        serverVersionOrBuild = null, rangeSupported = value,
        attestationSource = AttestationSource.LIVE_PROBE, attestedAtMs = 1L,
    )

    private suspend fun SubsonicLibrarySource.loadTracksRoot() = browseTracks(SubsonicLibrarySource.TRACKS_CONTAINER_ID).toList()

    private fun List<BrowsePageResult>.tracks(): List<NetworkTrack> =
        filterIsInstance<BrowsePageResult.Page>().flatMap { it.tracks }

    private suspend fun pagedRow() = dao.byKey(serverId, pagedClass)

    // ---- the probe ----------------------------------------------------------------------

    @Test
    fun `a server that pages is probed with the quoted empty query at offsets 0 and 1 and the row is written capable`() = runBlocking {
        songs.total = 5
        val source = source()

        source.loadTracksRoot()

        val probes = songs.probeRequests()
        assertEquals(2, probes.size)
        with(songs) {
            assertEquals(2, probes[0].songCount())
            assertEquals(0, probes[0].songOffset())
            assertEquals(1, probes[1].songCount())
            assertEquals(1, probes[1].songOffset())
        }
        assertEquals(QUOTED_EMPTY, probes[0].requestUrl!!.queryParameter("query"))
        assertEquals(QUOTED_EMPTY, probes[1].requestUrl!!.queryParameter("query"))
        assertEquals(true, pagedRow()!!.rangeSupported)
    }

    @Test
    fun `a server that ignores the offset is written not capable and the root states search-only`() = runBlocking {
        songs.total = 5
        songs.honorsOffsets = false
        val source = source()

        val results = source.loadTracksRoot()

        assertEquals(false, pagedRow()!!.rangeSupported)
        assertTrue(results.tracks().isEmpty())
        assertTrue(results.last() is BrowsePageResult.Completed)
        assertTrue("no sweep request on a server that cannot page", songs.sweepRequests().isEmpty())
    }

    @Test
    fun `a library of exactly one song lists it, records nothing, and is probed again next visit`() = runBlocking {
        songs.total = 1
        val source = source()

        val results = source.loadTracksRoot()

        assertNull("an undecided check writes no row", pagedRow())
        assertEquals("one request is enough to see it is undecided", 1, songs.probeRequests().size)
        assertTrue(songs.sweepRequests().isEmpty())
        assertEquals(listOf("s0"), results.tracks().map { it.id })
        assertTrue(results.last() is BrowsePageResult.Completed)
        assertEquals(1, (results.last() as BrowsePageResult.Completed).totalTracks)
        assertTrue(results.none { it is BrowsePageResult.PartialWithError })

        songs.total = 5
        songs.requests.clear()
        val later = source.loadTracksRoot()
        assertEquals(2, songs.probeRequests().size)
        assertEquals(true, pagedRow()!!.rangeSupported)
        assertEquals(5, later.tracks().size)
    }

    @Test
    fun `an empty library leaves no row and completes with no tracks`() = runBlocking {
        songs.total = 0
        val source = source()

        val results = source.loadTracksRoot()

        assertNull(pagedRow())
        assertTrue(results.tracks().isEmpty())
        assertTrue(results.last() is BrowsePageResult.Completed)
        assertTrue(songs.sweepRequests().isEmpty())
    }

    @Test
    fun `the empty page that carries the playlists folder is emitted before the check goes to the wire`() = runBlocking {
        songs.total = 5
        val source = source()
        var firstSeen = false
        var probesWhenFirstPageArrived = -1

        source.browseTracks(SubsonicLibrarySource.TRACKS_CONTAINER_ID).collect {
            if (!firstSeen) {
                firstSeen = true
                probesWhenFirstPageArrived = songs.probeRequests().size
                assertTrue(it is BrowsePageResult.Page)
            }
        }

        assertEquals(0, probesWhenFirstPageArrived)
    }

    @Test
    fun `an HTTP fault on the first probe request records nothing and the next load probes again`() = runBlocking {
        songs.total = 5
        songs.probeFault = PagedSongsServer.ProbeFault.HTTP_500_FIRST
        val source = source()

        source.loadTracksRoot()
        assertNull("a fault must not write a row, least of all false", pagedRow())
        assertTrue(songs.sweepRequests().isEmpty())

        songs.probeFault = PagedSongsServer.ProbeFault.NONE
        songs.requests.clear()
        val results = source.loadTracksRoot()

        assertEquals(2, songs.probeRequests().size)
        assertEquals(true, pagedRow()!!.rangeSupported)
        assertEquals(5, results.tracks().size)
    }

    @Test
    fun `a fault on the second probe request alone records nothing`() = runBlocking {
        songs.total = 5
        songs.probeFault = PagedSongsServer.ProbeFault.HTTP_500_SECOND
        val source = source()

        source.loadTracksRoot()

        assertNull(pagedRow())
    }

    @Test
    fun `a dropped connection and a failed envelope record nothing`() = runBlocking {
        songs.total = 5
        songs.probeFault = PagedSongsServer.ProbeFault.DISCONNECT_FIRST
        val source = source()
        source.loadTracksRoot()
        assertNull(pagedRow())

        songs.requests.clear()
        songs.probeFault = PagedSongsServer.ProbeFault.FAILED_ENVELOPE_FIRST
        source.loadTracksRoot()
        assertNull(pagedRow())
    }

    @Test
    fun `a fault ends the root in a partial result with no rows that says the check did not answer`() = runBlocking {
        songs.total = 5
        songs.probeFault = PagedSongsServer.ProbeFault.HTTP_500_FIRST
        val source = source()

        val results = source.loadTracksRoot()

        assertTrue(results.tracks().isEmpty())
        assertTrue(results.none { it is BrowsePageResult.Error })
        assertTrue(results.none { it is BrowsePageResult.Completed })
        val partial = results.last() as BrowsePageResult.PartialWithError
        assertEquals("This server did not answer; songs are found by search for now.", partial.cause)
        assertTrue(partial.tracks.isEmpty())
        assertEquals("the playlists folder rides on the partial result too", listOf("playlists"), partial.containers.map { it.id })
        assertEquals(listOf("playlists"), results.filterIsInstance<BrowsePageResult.Page>().flatMap { it.containers }.map { it.id })
    }

    @Test
    fun `a credential rejection during the check ends in the typed auth error and records nothing`() = runBlocking {
        songs.total = 5
        songs.probeFault = PagedSongsServer.ProbeFault.AUTH_REJECTED_FIRST
        val source = source()

        val results = source.loadTracksRoot()

        val error = results.last() as BrowsePageResult.Error
        assertTrue(error.isAuthRequired)
        assertNull(pagedRow())
        assertTrue(songs.sweepRequests().isEmpty())
        assertTrue(results.none { it is BrowsePageResult.PartialWithError })
    }

    @Test
    fun `a row already written is read and no probe request is sent`() = runBlocking {
        songs.total = 3
        seedPaged(capable = true)
        val source = source()

        source.loadTracksRoot()

        assertTrue(songs.probeRequests().isEmpty())
    }

    @Test
    fun `a not-capable row is honoured without a re-probe and without a sweep`() = runBlocking {
        songs.total = 3
        seedPaged(capable = false)
        val source = source()

        val results = source.loadTracksRoot()

        assertTrue(songs.search3Requests().isEmpty())
        assertTrue(results.tracks().isEmpty())
    }

    @Test
    fun `the retired legacy row is never read, whether true or false`() = runBlocking {
        songs.total = 4
        seedLegacy(value = false)
        val source = source()
        val withFalse = source.loadTracksRoot()
        assertEquals("legacy false must not keep the sweep off", 4, withFalse.tracks().size)
        assertEquals(2, songs.probeRequests().size)

        // A fresh server and dao with the legacy row true and the real server not paging.
        tearDown()
        setUp()
        songs.total = 4
        songs.honorsOffsets = false
        seedLegacy(value = true)
        val source2 = source()
        val withTrue = source2.loadTracksRoot()
        assertTrue("legacy true must not turn the sweep on", withTrue.tracks().isEmpty())
        assertEquals(false, pagedRow()!!.rangeSupported)
    }

    @Test
    fun `the probe never writes the retired legacy row`() = runBlocking {
        songs.total = 4
        val source = source()

        source.loadTracksRoot()

        assertNull(dao.byKey(serverId, legacyClass))
    }

    @Test
    fun `without a dossier the root probes nothing and says its check did not answer`() = runBlocking {
        songs.total = 4
        val host = songs.start()
        CredentialProviderRegistry.register(
            serverId,
            SubsonicCredentialProvider("archmagos", "secret", SubsonicAuthScheme.TokenSalt, host),
        )
        val bare = SubsonicLibrarySource(SubsonicApiClient(host, OkHttpClient()), serverId, "Bare")

        val results = bare.loadTracksRoot()

        assertTrue(results.tracks().isEmpty())
        assertTrue(songs.search3Requests().isEmpty())
        assertTrue(results.last() is BrowsePageResult.PartialWithError)
    }

    // ---- the sweep ----------------------------------------------------------------------

    @Test
    fun `a capable server is swept at 500 per page by raw offset until an empty page`() = runBlocking {
        songs.total = 1_203
        seedPaged(capable = true)
        val source = source()

        val results = source.loadTracksRoot()

        val sweeps = songs.sweepRequests()
        with(songs) {
            assertEquals(listOf(0, 500, 1000, 1203), sweeps.map { it.songOffset() })
            assertTrue(sweeps.all { it.songCount() == 500 })
        }
        sweeps.forEach {
            assertEquals(QUOTED_EMPTY, it.requestUrl!!.queryParameter("query"))
            assertEquals("0", it.requestUrl!!.queryParameter("artistCount"))
            assertEquals("0", it.requestUrl!!.queryParameter("albumCount"))
        }
        assertEquals(1_203, results.tracks().size)
        val completed = results.filterIsInstance<BrowsePageResult.Completed>().single()
        assertEquals(1_203, completed.totalTracks)
        assertTrue(results.last() is BrowsePageResult.Completed)
    }

    @Test
    fun `a short page is not the end and offsets advance by the raw size`() = runBlocking {
        songs.total = 450
        songs.maxPerAnswer = 100
        seedPaged(capable = true)
        val source = source()

        val results = source.loadTracksRoot()

        with(songs) {
            assertEquals(listOf(0, 100, 200, 300, 400, 450), sweepRequests().map { it.songOffset() })
        }
        assertEquals(450, results.tracks().size)
        assertTrue(results.last() is BrowsePageResult.Completed)
    }

    @Test
    fun `the sweep has no page cap, it runs past 500 pages`() = runBlocking {
        songs.total = 520
        songs.maxPerAnswer = 1
        seedPaged(capable = true)
        val source = source()

        val results = source.loadTracksRoot()

        assertEquals(520, results.tracks().size)
        assertEquals(521, songs.sweepRequests().size)
        assertTrue(results.last() is BrowsePageResult.Completed)
        assertTrue(results.none { it is BrowsePageResult.PartialWithError })
    }

    @Test
    fun `a song repeated across pages is listed once`() = runBlocking {
        songs.total = 1_000
        // Position 500..: every song of page two is the same as page one's first 500 ids except the last 10.
        songs.duplicateOfPositionOnSweep = { if (it in 500..989) it - 500 else it }
        seedPaged(capable = true)
        val source = source()

        val results = source.loadTracksRoot()

        val ids = results.tracks().map { it.id }
        assertEquals(ids.size, ids.toSet().size)
        assertEquals(510, ids.size)
        assertTrue(results.last() is BrowsePageResult.Completed)
    }

    @Test
    fun `a server that ignores offsets ends in the named partial result holding what was gathered`() = runBlocking {
        songs.total = 600
        seedPaged(capable = true)
        val source = source()
        // Passes the probe but then answers the first page for every sweep offset.
        songs.duplicateOfPositionOnSweep = { it % 500 }

        val results = source.loadTracksRoot()

        val partial = results.filterIsInstance<BrowsePageResult.PartialWithError>().single()
        assertEquals(500, partial.tracks.size)
        assertEquals("The server sent the same results twice; the results gathered so far are shown.", partial.cause)
        assertTrue(results.none { it is BrowsePageResult.Completed })
        assertTrue(results.last() === partial)
    }

    @Test
    fun `download capability is probed once per sweep and every page's songs are witnessed`() = runBlocking {
        songs.total = 1_203
        seedPaged(capable = true)
        val source = source()

        val results = source.loadTracksRoot()

        assertEquals("one download probe for the whole sweep", 1, songs.downloadRequests().size)
        assertEquals(1_203, witnessDao.touchCalls.size)
        assertEquals((0 until 1_203).map { "s$it" }.toSet(), witnessDao.touchCalls.map { it.nativeId }.toSet())
        assertTrue(results.tracks().all { it.uri.contains("download.view") })
    }

    @Test
    fun `a downloads-disabled server's sweep tracks fall back to stream raw uris`() = runBlocking {
        songs.total = 700
        songs.downloadsEnabled = false
        seedPaged(capable = true)
        val source = source()

        val results = source.loadTracksRoot()

        assertEquals(1, songs.downloadRequests().size)
        val tracks = results.tracks()
        assertEquals(700, tracks.size)
        assertTrue(tracks.all { it.uri.contains("stream.view") && it.uri.contains("format=raw") })
    }

    @Test
    fun `a transport failure mid-sweep ends in a partial result with the pages gathered so far`() = runBlocking {
        songs.total = 1_200
        seedPaged(capable = true)
        val source = source()
        songs.gatedOffset = null
        val failing = object : okhttp3.mockwebserver.Dispatcher() {
            override fun dispatch(request: okhttp3.mockwebserver.RecordedRequest): okhttp3.mockwebserver.MockResponse {
                val offset = request.requestUrl?.queryParameter("songOffset")?.toIntOrNull() ?: 0
                return if (offset >= 500 && request.path.orEmpty().contains("search3.view")) {
                    okhttp3.mockwebserver.MockResponse().setResponseCode(500)
                } else {
                    songs.dispatch(request)
                }
            }
        }
        songs.server.dispatcher = failing

        val results = source.loadTracksRoot()

        val partial = results.filterIsInstance<BrowsePageResult.PartialWithError>().single()
        assertEquals(500, partial.tracks.size)
        assertEquals("The server stopped answering; only part of the library is shown.", partial.cause)
    }

    @Test
    fun `a sweep fault before any song stays a typed error`() = runBlocking {
        songs.total = 1_200
        seedPaged(capable = true)
        val source = source()
        val failing = object : okhttp3.mockwebserver.Dispatcher() {
            override fun dispatch(request: okhttp3.mockwebserver.RecordedRequest): okhttp3.mockwebserver.MockResponse =
                if (request.path.orEmpty().contains("search3.view")) {
                    okhttp3.mockwebserver.MockResponse().setResponseCode(500)
                } else {
                    songs.dispatch(request)
                }
        }
        songs.server.dispatcher = failing

        val results = source.loadTracksRoot()

        assertTrue(results.last() is BrowsePageResult.Error)
        assertTrue(results.none { it is BrowsePageResult.PartialWithError })
    }

    @Test
    fun `a trust fault in the check is a browse failure that reports trust changed, never the unanswered banner`() = runBlocking {
        songs.total = 5
        val host = songs.start()
        CredentialProviderRegistry.register(
            serverId, SubsonicCredentialProvider("archmagos", "secret", SubsonicAuthScheme.TokenSalt, host),
        )
        val pin = com.voxmachinaaudio.player.network.trust.TlsTrustLadder.PinMismatchException("h", 443, serverId)
        val http = OkHttpClient.Builder().addInterceptor {
            throw javax.net.ssl.SSLHandshakeException("refused").also { e -> e.initCause(pin) }
        }.build()
        val changed = mutableListOf<String>()
        val source = SubsonicLibrarySource(
            SubsonicApiClient(host, http), serverId, "Trust", witnessDao = witnessDao, dossierDao = dao,
            onTrustChanged = { changed += it },
        )

        val results = source.loadTracksRoot()

        assertTrue(results.last() is BrowsePageResult.Error)
        assertTrue(results.none { it is BrowsePageResult.PartialWithError })
        assertTrue("trust changed reported for this server only", changed.isNotEmpty() && changed.all { it == serverId })
        assertNull(pagedRow())
    }

    @Test
    fun `a plain TLS refusal in the check is a browse failure too, not the unanswered banner`() = runBlocking {
        songs.total = 5
        val host = songs.start()
        CredentialProviderRegistry.register(
            serverId, SubsonicCredentialProvider("archmagos", "secret", SubsonicAuthScheme.TokenSalt, host),
        )
        val http = OkHttpClient.Builder().addInterceptor { throw javax.net.ssl.SSLHandshakeException("refused") }.build()
        val source = SubsonicLibrarySource(SubsonicApiClient(host, http), serverId, "Trust", dossierDao = dao)

        val results = source.loadTracksRoot()

        assertTrue(results.last() is BrowsePageResult.Error)
        assertNull(pagedRow())
    }

    @Test
    fun `the first page leads with the Server Playlists folder when the lane lists playlists`() = runBlocking {
        songs.total = 3
        seedPaged(capable = true)
        val source = source()

        val results = source.loadTracksRoot()

        val firstPage = results.filterIsInstance<BrowsePageResult.Page>().first()
        assertEquals(listOf("playlists"), firstPage.containers.map { it.id })
        assertEquals(1, results.filterIsInstance<BrowsePageResult.Page>().sumOf { it.containers.size })
    }

    @Test
    fun `an auth rejection mid-sweep keeps its standard cause and is not called a stop in answering`() = runBlocking {
        songs.total = 1_200
        seedPaged(capable = true)
        val source = source()
        songs.server.dispatcher = object : okhttp3.mockwebserver.Dispatcher() {
            override fun dispatch(request: okhttp3.mockwebserver.RecordedRequest): okhttp3.mockwebserver.MockResponse {
                val offset = request.requestUrl?.queryParameter("songOffset")?.toIntOrNull() ?: 0
                return if (offset >= 500 && request.path.orEmpty().contains("search3.view")) {
                    okhttp3.mockwebserver.MockResponse().setBody(
                        """{"subsonic-response":{"status":"failed","version":"1.16.1","error":{"code":40,"message":"Wrong username or password"}}}""",
                    )
                } else {
                    songs.dispatch(request)
                }
            }
        }

        val results = source.loadTracksRoot()

        val partial = results.filterIsInstance<BrowsePageResult.PartialWithError>().single()
        assertEquals(500, partial.tracks.size)
        assertEquals("The server rejected this request.", partial.cause)
    }

    @Test
    fun `a trust fault mid-sweep keeps its standard cause and reports trust changed`() = runBlocking {
        songs.total = 1_200
        seedPaged(capable = true)
        val host = songs.start()
        CredentialProviderRegistry.register(
            serverId, SubsonicCredentialProvider("archmagos", "secret", SubsonicAuthScheme.TokenSalt, host),
        )
        val pin = com.voxmachinaaudio.player.network.trust.TlsTrustLadder.PinMismatchException("h", 443, serverId)
        val http = OkHttpClient.Builder().addInterceptor { chain ->
            if (chain.request().url.queryParameter("songOffset") == "500") {
                throw javax.net.ssl.SSLHandshakeException("refused").also { e -> e.initCause(pin) }
            }
            chain.proceed(chain.request())
        }.build()
        val changed = mutableListOf<String>()
        val source = SubsonicLibrarySource(
            SubsonicApiClient(host, http), serverId, "Trust", witnessDao = witnessDao, dossierDao = dao,
            onTrustChanged = { changed += it },
        )

        val results = source.loadTracksRoot()

        val partial = results.filterIsInstance<BrowsePageResult.PartialWithError>().single()
        assertEquals(500, partial.tracks.size)
        assertEquals("The server could not be reached.", partial.cause)
        assertTrue("trust changed reported for this server only", changed.isNotEmpty() && changed.all { it == serverId })
    }
}
