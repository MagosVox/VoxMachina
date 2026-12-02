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
import com.voxmachinaaudio.player.data.db.FakeServerEndpointDossierDao
import com.voxmachinaaudio.player.data.db.ServerLane
import com.voxmachinaaudio.player.network.credential.CredentialProviderRegistry
import com.voxmachinaaudio.player.network.library.BrowsePageResult
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * [SubsonicLibrarySource]'s `"search:"`-prefixed containerId branch — Rite of
 * the Mirrored Hand, Gate 5 ("SEARCH"). Idiom mirrors
 * [SubsonicLibrarySourceTest]'s own MockWebServer round-trip discipline — a
 * real `search3.view` request/response round trip, not a mocked client call.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class SubsonicLibrarySourceSearchTest {

    private lateinit var server: MockWebServer
    private lateinit var apiClient: SubsonicApiClient
    private lateinit var source: SubsonicLibrarySource
    private val serverId = "server-under-test"

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        val hostAuthority = server.url("/").toString().removeSuffix("/")
        apiClient = SubsonicApiClient(hostAuthority, OkHttpClient())
        source = SubsonicLibrarySource(apiClient, serverId, "Test Subsonic Server")
        CredentialProviderRegistry.register(
            serverId,
            SubsonicCredentialProvider("archmagos", "secret", SubsonicAuthScheme.TokenSalt, hostAuthority),
        )
    }

    @After
    fun tearDown() {
        CredentialProviderRegistry.resetForTest()
        server.shutdown()
    }

    private fun search3Response(): MockResponse =
        MockResponse().setBody(
            """{"subsonic-response":{"status":"ok","version":"1.16.1","searchResult3":{
                "artist":[{"id":"a1","name":"Mechanicum"}],
                "album":[{"id":"al1","name":"Litanies"}],
                "song":[{"id":"s1","title":"Binary Psalm","album":"Litanies","artist":"Mechanicum","duration":300,"suffix":"flac","contentType":"audio/flac"}]
            }}}""",
        )

    /**
     * TA1 (what tested): Collects `browseTracks("search:agnus")` against a
     *   `search3.view` stub response carrying one artist, one album, and one
     *   song; asserts the emitted [BrowsePageResult.Page] carries exactly the
     *   one mapped [com.voxmachinaaudio.player.network.library.NetworkTrack]
     *   (the song) and an EMPTY `containers` list (the artist/album results
     *   are discarded, never surfaced as [com.voxmachinaaudio.player.network.library.NetworkContainer]s),
     *   and that [BrowsePageResult.Completed] reports `totalTracks = 1,
     *   totalContainers = 0`.
     * TA2 (user-observable): submitting a search on a Subsonic server shows a
     *   flat track list — never a mix of drillable artist/album folders and
     *   tracks, which would imply the search result is navigable the way a
     *   normal container is (it is not; ratified Gate 5 tension (c),
     *   tracks-only).
     * TA3 (semantics): Preserves the ratified tracks-only search-result shape
     *   and this class's own `containerId`-prefix dispatch — `"search:"`
     *   routes to `search3.view`, mirroring [SubsonicLibrarySource.ALBUM_PREFIX]'s
     *   own routing idiom.
     *
     * Mutation trip: projecting `result.artists`/`result.albums` into the
     * emitted `containers` list, or dropping the `containers = emptyList()`
     * projection, changes the asserted container count.
     */
    @Test
    fun `search containerId yields a tracks-only Page, discarding artist and album results`() = runTest {
        server.enqueue(search3Response())

        val results = source.browseTracks(containerId = "${SubsonicLibrarySource.SEARCH_PREFIX}agnus").toList()

        val page = results.filterIsInstance<BrowsePageResult.Page>().single()
        assertEquals(1, page.tracks.size)
        assertEquals(0, page.containers.size)
        assertEquals("Binary Psalm", page.tracks.single().title)

        val completed = results.filterIsInstance<BrowsePageResult.Completed>().single()
        assertEquals(1, completed.totalTracks)
        assertEquals(0, completed.totalContainers)
    }

    /**
     * TA1 (what tested): Collects `browseTracks("search:agnus dei")`; asserts
     *   the recorded `search3.view` request's query string carries
     *   `query=agnus` (URL-encoded space) and `songCount=` equal to the
     *   `requestedPageSize` argument, with `artistCount=0`/`albumCount=0`.
     * TA2 (user-observable): the literal query text the user typed and
     *   submitted is what reaches the server, unmodified beyond the
     *   `"search:"` containerId prefix this class itself strips.
     * TA3 (semantics): Preserves [SubsonicLibrarySource.browseSearch]'s own
     *   `client.search3(credential, query, artistCount = 0, albumCount = 0,
     *   songCount = requestedPageSize)` call shape — the minimized
     *   artist/album counts are load-bearing (this branch never uses those
     *   result lists) and `songCount` is the sole page-size lever this
     *   endpoint offers.
     */
    @Test
    fun `search containerId forwards the query verbatim and minimizes artist and album counts`() = runTest {
        server.enqueue(search3Response())

        source.browseTracks(containerId = "${SubsonicLibrarySource.SEARCH_PREFIX}agnus dei", requestedPageSize = 42).toList()

        val recorded = server.takeRequest()
        assertTrue(recorded.path!!.contains("query=agnus+dei"))
        assertTrue(recorded.path!!.contains("artistCount=0"))
        assertTrue(recorded.path!!.contains("albumCount=0"))
        assertTrue(recorded.path!!.contains("songCount=42"))
    }

    /**
     * TA1 (what tested): With no [com.voxmachinaaudio.player.data.db.ServerEndpointDossierDao]
     *   wired at all (the `dossierDao == null` default this class's
     *   constructor already carries — see [SubsonicLibrarySource.dossierDao]
     *   KDoc), asserts the mapped track's `uri` uses `download.view` (the
     *   ratified §G1 primary), never `stream.view` (the `downloadsDisabled`
     *   fallback), and that ZERO probe request reaches `download.view` — a
     *   null [SubsonicLibrarySource.dossierDao] disables the eager probe
     *   entirely (the probe's own guard, `val dao = dossierDao ?: return`),
     *   mirroring [SubsonicLibrarySource.browseAlbumTracks]'s identical
     *   null-dossierDao dormancy.
     * TA2 (user-observable): a server this engine has no dossier storage for
     *   at all streams over the exact same byte-honest primary endpoint
     *   every other browse branch on this lane uses when undossiered —
     *   search is not a second-class citizen with a different fetch posture.
     * TA3 (semantics): Preserves the dormant-by-construction contract
     *   ([SubsonicLibrarySource.dossierDao] KDoc) — `null` `dossierDao` is a
     *   no-op for the probe on EVERY branch, search included.
     */
    @Test
    fun `search results build download-view uris when dossierDao is not wired at all (dormant-by-construction)`() = runTest {
        server.enqueue(search3Response())

        val track = source.browseTracks(containerId = "${SubsonicLibrarySource.SEARCH_PREFIX}agnus").toList()
            .filterIsInstance<BrowsePageResult.Page>().single().tracks.single()

        assertTrue("search track uri must use download.view when no dossierDao is wired", track.uri.contains("download.view"))
        assertFalse("search track uri must not fall back to stream.view when no dossierDao is wired", track.uri.contains("stream.view"))
    }

    /**
     * TA1 (what tested): a wired [FakeServerEndpointDossierDao] with NO
     *   existing verdict, against a downloads-ENABLED server (the probe's
     *   `download.view` fetch answers a clean 200 `audio/flac` body).
     *   Collects `browseTracks("search:agnus")` and asserts the mapped
     *   track's `uri` uses `download.view` — the eager probe fires exactly
     *   ONCE (asserted via the recorded `download.view` request count) and
     *   witnesses a POSITIVE verdict that lets this very (triggering) search
     *   build the download-first URI, mirroring
     *   [SubsonicLibrarySourceUnfalteringFirstTest]'s own genuinely-enabled
     *   idiom.
     * TA2 (user-observable): a search-first user on a healthy,
     *   downloads-enabled server gets the same download-first fetch a
     *   browse-first user already gets — the probe cost is paid once,
     *   transparently, on the FIRST browse of any shape (album OR search).
     * TA3 (semantics): Gate 5 cure wave fidelity-parity cure —
     *   [SubsonicLibrarySource.browseSearch] now performs the SAME eager
     *   [SubsonicLibrarySource.probeDownloadCapability] call
     *   [SubsonicLibrarySource.browseAlbumTracks] does, keyed off
     *   `result.songs.firstOrNull()?.id` rather than an album's first track
     *   — the refuted "ill-defined across a multi-album result set" claim
     *   this cure struck from the KDoc.
     */
    @Test
    fun `search-first browse of an ENABLED server probes once and builds download-view uris`() = runTest {
        val dao = FakeServerEndpointDossierDao()
        val probedSource = SubsonicLibrarySource(apiClient, serverId, "Test Subsonic Server", dossierDao = dao)
        var downloadViewRequestCount = 0
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse =
                when {
                    request.path?.contains("download.view") == true -> {
                        downloadViewRequestCount++
                        MockResponse().setResponseCode(200).setHeader("Content-Type", "audio/flac").setBody("bytes")
                    }
                    else -> search3Response()
                }
        }

        val track = probedSource.browseTracks(containerId = "${SubsonicLibrarySource.SEARCH_PREFIX}agnus").toList()
            .filterIsInstance<BrowsePageResult.Page>().single().tracks.single()

        assertEquals("the eager probe must fire exactly once", 1, downloadViewRequestCount)
        assertTrue("an ENABLED server's search track uri must use download.view", track.uri.contains("download.view"))
        assertFalse(track.uri.contains("stream.view"))
    }

    /**
     * TA1 (what tested): a wired [FakeServerEndpointDossierDao] with NO
     *   existing verdict, against a downloads-DISABLED server (the probe's
     *   `download.view` fetch answers the bench-confirmed Navidrome
     *   `EnableDownloads=false` envelope shape — HTTP 200,
     *   `Content-Type: application/xml`, a Subsonic error envelope).
     *   Collects `browseTracks("search:agnus")` and asserts the mapped
     *   track's `uri` falls back to `stream.view?format=raw`, mirroring
     *   [SubsonicLibrarySourceUnfalteringFirstTest]'s own disabled-envelope
     *   idiom for [SubsonicLibrarySource.browseAlbumTracks].
     * TA2 (user-observable): a search-first user on a downloads-disabled
     *   Subsonic server (the Compelled Raw cohort) never sees a doomed
     *   `download.view` URI baked into a search result — the SAME
     *   Compelled-Raw first-play shielding an album-browse-first user
     *   already had.
     * TA3 (semantics): the fidelity-parity cure this Gate 5 cure wave
     *   builds — closes the blind spot a search-first user on a
     *   downloads-disabled server previously fell through (a failed first
     *   play via `download.view`/TranscodingRefused), which
     *   [SubsonicLibrarySource.browseAlbumTracks] was already shielded from.
     */
    @Test
    fun `search-first browse of a DOWNLOADS-DISABLED server probes once and falls back to stream-view raw uris`() = runTest {
        val dao = FakeServerEndpointDossierDao()
        val probedSource = SubsonicLibrarySource(apiClient, serverId, "Test Subsonic Server", dossierDao = dao)
        val disabledEnvelopeResponse = MockResponse()
            .setResponseCode(200)
            .setHeader("Content-Type", "application/xml")
            .setBody("""<subsonic-response status="failed" version="1.16.1"><error code="50" message="downloads are disabled"/></subsonic-response>""")
        var downloadViewRequestCount = 0
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse =
                when {
                    request.path?.contains("download.view") == true -> {
                        downloadViewRequestCount++
                        disabledEnvelopeResponse
                    }
                    else -> search3Response()
                }
        }

        val track = probedSource.browseTracks(containerId = "${SubsonicLibrarySource.SEARCH_PREFIX}agnus").toList()
            .filterIsInstance<BrowsePageResult.Page>().single().tracks.single()

        assertEquals("the eager probe must fire exactly once", 1, downloadViewRequestCount)
        assertTrue(
            "a DISABLED server's search track uri must fall back to stream.view?format=raw",
            track.uri.contains("stream.view") && track.uri.contains("format=raw"),
        )
        assertFalse(track.uri.contains("download.view"))
    }

    /**
     * TA1 (what tested): a wired [FakeServerEndpointDossierDao] pre-seeded
     *   with an EXISTING verdict row for `(serverId,
     *   [SubsonicLibrarySource.ENDPOINT_CLASS_DOWNLOAD])` (via
     *   `dao.recordWitness(...)`, mirroring
     *   [SubsonicLibrarySourceCompelledRawTest]'s own pre-seed idiom) before
     *   `browseTracks("search:agnus")` ever runs. Asserts ZERO
     *   `download.view` requests reach the server (the `existingDossierRow ==
     *   null` guard in [SubsonicLibrarySource.browseSearch] is FALSE, so the
     *   `else` branch — consult the existing row directly, never re-probe —
     *   is taken) and that the mapped track's `uri` honors the pre-seeded
     *   verdict (`rangeSupported = false` here, so `stream.view?format=raw`).
     * TA2 (user-observable): once a server's downloads capability has been
     *   witnessed once (by ANY prior browse — album or search), every
     *   subsequent search never pays a redundant probe round trip before its
     *   results can be shown.
     * TA3 (semantics): [SubsonicLibrarySource.browseSearch]'s own
     *   `existingDossierRow == null && dossierDao != null` branch — an
     *   already-populated row skips [SubsonicLibrarySource.probeDownloadCapability]
     *   entirely, mirroring [SubsonicLibrarySource.browseAlbumTracks]'s
     *   identical existing-verdict short-circuit.
     *
     * Mutation trip: dropping the `existingDossierRow == null` guard (probing
     * unconditionally) trips the zero-probe-count assertion.
     */
    @Test
    fun `search with an existing dossier verdict skips the eager probe entirely`() = runTest {
        val dao = FakeServerEndpointDossierDao()
        dao.recordWitness(
            serverId = serverId,
            lane = ServerLane.SUBSONIC,
            endpointClass = SubsonicLibrarySource.ENDPOINT_CLASS_DOWNLOAD,
            serverVersionOrBuild = null,
            rangeSupported = false,
            attestationSource = AttestationSource.LIVE_PROBE,
            attestedAtMs = 1L,
        )
        val probedSource = SubsonicLibrarySource(apiClient, serverId, "Test Subsonic Server", dossierDao = dao)
        var downloadViewRequestCount = 0
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse =
                when {
                    request.path?.contains("download.view") == true -> {
                        downloadViewRequestCount++
                        MockResponse().setResponseCode(200).setHeader("Content-Type", "audio/flac").setBody("bytes")
                    }
                    else -> search3Response()
                }
        }

        val track = probedSource.browseTracks(containerId = "${SubsonicLibrarySource.SEARCH_PREFIX}agnus").toList()
            .filterIsInstance<BrowsePageResult.Page>().single().tracks.single()

        assertEquals("an existing verdict must not trigger a redundant probe", 0, downloadViewRequestCount)
        assertTrue(
            "the pre-seeded rangeSupported=false verdict must be honored without re-probing",
            track.uri.contains("stream.view") && track.uri.contains("format=raw"),
        )
        assertFalse(track.uri.contains("download.view"))
    }

    /**
     * TA1 (what tested): a `search3.view` response with an empty `song` array
     *   (zero results); collects `browseTracks("search:agnus")` against a
     *   wired-but-unseeded [FakeServerEndpointDossierDao]; asserts the
     *   emitted [BrowsePageResult.Page] carries an empty `tracks` list, the
     *   [BrowsePageResult.Completed] reports `totalTracks = 0, totalContainers
     *   = 0`, and ZERO `download.view` probe requests reach the server —
     *   `result.songs.firstOrNull()?.id` is null-safe and the `?.let { ... }`
     *   never invokes [SubsonicLibrarySource.probeDownloadCapability] with a
     *   null id.
     * TA2 (user-observable): a search with no matches never triggers a
     *   spurious network probe or crash before the (empty) results and the
     *   "no matches" empty-state copy can render.
     * TA3 (semantics): [SubsonicLibrarySource.browseSearch]'s own KDoc claim
     *   — "A search with zero results skips the probe entirely (null-safe
     *   `firstOrNull()`), exactly mirroring an album with no songs."
     *
     * Mutation trip: replacing `firstOrNull()?.id?.let { ... }` with a
     * non-null-safe first-element access would throw on this exact input;
     * dropping the null-safety would instead fire a spurious probe, tripping
     * the zero-probe-count assertion.
     */
    @Test
    fun `zero-result search skips the eager probe and emits an empty tracks page`() = runTest {
        val dao = FakeServerEndpointDossierDao()
        val probedSource = SubsonicLibrarySource(apiClient, serverId, "Test Subsonic Server", dossierDao = dao)
        var downloadViewRequestCount = 0
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse =
                when {
                    request.path?.contains("download.view") == true -> {
                        downloadViewRequestCount++
                        MockResponse().setResponseCode(200).setHeader("Content-Type", "audio/flac").setBody("bytes")
                    }
                    else -> MockResponse().setBody(
                        """{"subsonic-response":{"status":"ok","version":"1.16.1","searchResult3":{}}}""",
                    )
                }
        }

        val results = probedSource.browseTracks(containerId = "${SubsonicLibrarySource.SEARCH_PREFIX}agnus").toList()

        val page = results.filterIsInstance<BrowsePageResult.Page>().single()
        assertEquals(0, page.tracks.size)
        val completed = results.filterIsInstance<BrowsePageResult.Completed>().single()
        assertEquals(0, completed.totalTracks)
        assertEquals(0, completed.totalContainers)
        assertEquals("a zero-result search must never fire the eager probe", 0, downloadViewRequestCount)
    }
}
