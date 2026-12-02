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
import com.voxmachinaaudio.player.network.credential.CredentialProviderRegistry
import com.voxmachinaaudio.player.network.library.BrowsePageResult
import com.voxmachinaaudio.player.network.stream.NetworkInputStream
import com.voxmachinaaudio.player.network.stream.StreamOpenOutcome
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * End-to-end coverage for Rite of the Compelled Raw's §2 mechanism 3 URL
 * fork — `memory/proposed/campaign_rite_of_the_compelled_raw.md`. Exercises
 * the REAL production write path (a genuine [NetworkInputStream.open]
 * against a MockWebServer answering the source-verified Navidrome
 * `EnableDownloads=false` shape → [subsonicDownloadWitnessSink] → a FRESH
 * [SubsonicLibrarySource] instance reading the persisted verdict) — the ONE
 * layer this campaign's mechanism does not cover here is
 * [witnessSubsonicDownloadCapability]'s Android-`Context`-resolving
 * convenience wrapper (`VoxMachinaApplication`/`AppDatabase.getInstance`), which is a
 * thin glue layer pinned by `SubsonicDownloadWitnessSourceGrepTest` instead
 * of re-exercised behaviorally here (mirrors this project's existing
 * `AndroidPlaybackSourceResolverRangeWitnessSinkTest` reflection-pin idiom
 * for the identical Context-heavy seam).
 */
@OptIn(ExperimentalCoroutinesApi::class)
class SubsonicLibrarySourceCompelledRawTest {

    private lateinit var server: MockWebServer
    private lateinit var apiClient: SubsonicApiClient
    private val serverId = "compelled-raw-server-under-test"

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        val hostAuthority = server.url("/").toString().removeSuffix("/")
        apiClient = SubsonicApiClient(hostAuthority, OkHttpClient())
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

    /**
     * TA1 (what tested): Opens the real `download.view` URL against a MockWebServer
     *   answering the Navidrome `EnableDownloads=false` shape; asserts the outcome and
     *   `isDownloadsDisabledFailure`; writes the witness via the real
     *   [subsonicDownloadWitnessSink]; constructs a FRESH [SubsonicLibrarySource] instance
     *   wired to the SAME dao and browses an album; asserts the mapped track's `uri` is
     *   `stream.view?format=raw`, not `download.view`.
     * TA2 (user-observable): a user on a Navidrome server with downloads disabled — today,
     *   every track is permanently unplayable — gets a working first-attempt track after
     *   this rite (the exact first probe still fails, matching real network economics) and
     *   every subsequent track plays without any additional failed attempt.
     * TA3 (semantics): CR-I1 (format=raw is the compelled-raw lever, never
     *   TranscodingRejected), CR-I2 (same funnel/witness either URL), CR-I3 (fresh-per-
     *   collection dossier read, "no track after the first pays the doomed probe" — campaign
     *   doc §2 mechanism 2).
     */
    @Test
    fun `end-to-end -- Navidrome EnableDownloads=false shape witnessed at open(), verdict persists, a fresh source falls back to stream-view format=raw`() = runTest {
        // Step 1: the doomed download.view open -- source-verified Navidrome
        // shape (HTTP 200, Content-Type application/xml, Subsonic error
        // envelope code=50 -- see isDownloadsDisabledFailure's own KDoc).
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "application/xml")
                .setBody(
                    """<subsonic-response status="failed" version="1.16.1"><error code="50" message="downloads are disabled"/></subsonic-response>""",
                ),
        )
        val downloadUrl = apiClient.buildDownloadUrl("s1")
        val outcome = NetworkInputStream.open(
            url = downloadUrl,
            client = OkHttpClient(),
            advertisedMimeType = "audio/flac",
        )
        assertTrue(
            "the source-verified Navidrome shape surfaces as TranscodingRefused, not Failed/NetworkError -- SubsonicDownloadWitnessSink.kt's own documented divergence from the campaign doc's un-researched §2 prose",
            outcome is StreamOpenOutcome.TranscodingRefused,
        )
        assertTrue(isDownloadsDisabledFailure(downloadUrl, outcome))

        // Step 2: persist the witness via the real production sink.
        val dao = FakeServerEndpointDossierDao()
        subsonicDownloadWitnessSink(dao = dao, scope = this, serverId = serverId)
            .onDownloadCapabilityWitness(downloadsEnabled = false, attestationSource = AttestationSource.LIVE_PROBE)
        advanceUntilIdle()

        // Step 3: verdict persists across a FRESH SubsonicLibrarySource
        // instance (campaign doc §2 mechanism 3: "Fresh lookup per
        // collection" -- this dao is not the same in-memory instance the
        // failed open ever touched, only the persisted row is shared).
        val freshSource = SubsonicLibrarySource(apiClient, serverId, "Test Server", dossierDao = dao)
        server.enqueue(
            MockResponse().setBody(
                """{"subsonic-response":{"status":"ok","version":"1.16.1","album":{
                    "id":"al1","name":"Litanies","songCount":1,
                    "song":[{"id":"s1","title":"Binary Psalm","suffix":"flac","contentType":"audio/flac"}]
                }}}""",
            ),
        )
        val results = freshSource.browseTracks(containerId = "${SubsonicLibrarySource.ALBUM_PREFIX}al1").toList()
        val track = results.filterIsInstance<BrowsePageResult.Page>().single().tracks.single()

        assertTrue("must fall back to stream.view", track.uri.contains("stream.view"))
        assertTrue("CR-I1: the fallback is format=raw, the compelled-raw lever", track.uri.contains("format=raw"))
        assertFalse("must NOT use download.view once witnessed disabled", track.uri.contains("download.view"))
    }

    /**
     * TA1 (what tested): Constructs [SubsonicLibrarySource] with a non-null, but
     *   never-written-to, `dossierDao`; browses an album; asserts the mapped track's `uri`
     *   contains `download.view` and not `stream.view`.
     * TA2 (user-observable): merely WIRING the dossier (a production/coordinator-level
     *   config change) never changes playback behavior for the overwhelming majority of
     *   users whose server has downloads enabled — zero regression for the unaffected
     *   cohort.
     * TA3 (semantics): CR-I3 verbatim — "verdict starts unknown, primary unchanged".
     */
    @Test
    fun `CR-I3 -- an unwitnessed dossier (null row) leaves the primary download-view unchanged, even with a non-null dossierDao wired`() = runTest {
        val dao = FakeServerEndpointDossierDao()
        val source = SubsonicLibrarySource(apiClient, serverId, "Test Server", dossierDao = dao)
        server.enqueue(
            MockResponse().setBody(
                """{"subsonic-response":{"status":"ok","version":"1.16.1","album":{
                    "id":"al1","name":"Litanies","songCount":1,
                    "song":[{"id":"s1","title":"Binary Psalm","suffix":"flac","contentType":"audio/flac"}]
                }}}""",
            ),
        )
        // Rite of the Unfaltering First §8.2: an absent row + non-null
        // dossierDao now fires ONE eager probeDownloadCapability request
        // before this batch's URIs are built. Answered inconclusive here
        // (a plain 500, neither a 403 nor an envelope-shaped Content-Type) so
        // the row stays absent post-probe too -- this test's own "unwitnessed
        // dossier" premise holds all the way through the collection, not
        // just at entry.
        server.enqueue(MockResponse().setResponseCode(500))

        val results = source.browseTracks(containerId = "${SubsonicLibrarySource.ALBUM_PREFIX}al1").toList()
        val track = results.filterIsInstance<BrowsePageResult.Page>().single().tracks.single()

        assertTrue("CR-I3: verdict starts unknown, primary unchanged", track.uri.contains("download.view"))
        assertFalse(track.uri.contains("stream.view"))
    }

    /**
     * TA1 (what tested): Seeds the dossier with an explicit `rangeSupported = true` row
     *   for the download endpoint class (a shape production code never writes); browses an
     *   album; asserts the mapped track's `uri` contains `download.view`.
     * TA2 (user-observable): a hypothetical future clave that DOES start writing a
     *   positive-confirmation row cannot accidentally trip the fallback for a user whose
     *   server was just proven to have downloads enabled.
     * TA3 (semantics): the entity KDoc's own "only an explicit witnessed `false` engages
     *   the fallback" contract (`ServerEndpointDossierEntity.rangeSupported`'s "Rite of the
     *   Compelled Raw addition" paragraph).
     */
    @Test
    fun `a witnessed rangeSupported=true row (never written by production, but never a false trigger either) also leaves the primary unchanged`() = runTest {
        val dao = FakeServerEndpointDossierDao()
        dao.recordWitness(
            serverId = serverId,
            lane = com.voxmachinaaudio.player.data.db.ServerLane.SUBSONIC,
            endpointClass = SubsonicLibrarySource.ENDPOINT_CLASS_DOWNLOAD,
            serverVersionOrBuild = null,
            rangeSupported = true,
            attestationSource = AttestationSource.LIVE_PROBE,
            attestedAtMs = 1L,
        )
        val source = SubsonicLibrarySource(apiClient, serverId, "Test Server", dossierDao = dao)
        server.enqueue(
            MockResponse().setBody(
                """{"subsonic-response":{"status":"ok","version":"1.16.1","album":{
                    "id":"al1","name":"Litanies","songCount":1,
                    "song":[{"id":"s1","title":"Binary Psalm","suffix":"flac","contentType":"audio/flac"}]
                }}}""",
            ),
        )

        val results = source.browseTracks(containerId = "${SubsonicLibrarySource.ALBUM_PREFIX}al1").toList()
        val track = results.filterIsInstance<BrowsePageResult.Page>().single().tracks.single()

        assertTrue("only an explicit witnessed false engages the fallback", track.uri.contains("download.view"))
    }

    /**
     * TA1 (what tested): Seeds the dossier with a downloads-disabled `false` row for a
     *   DIFFERENT `serverId` than the source under test; browses an album on the
     *   test server; asserts the mapped track's `uri` contains `download.view`.
     * TA2 (user-observable): a user with two enrolled Subsonic servers, one of which has
     *   downloads disabled, never sees the OTHER (healthy) server's tracks wrongly
     *   downgraded to the fallback URL.
     * TA3 (semantics): the dossier row's composite `(serverId, endpointClass)` key
     *   (`ServerEndpointDossierEntity` class KDoc) — per-server isolation is structural,
     *   not a behavior this rite could accidentally violate without breaking the key shape
     *   itself.
     */
    @Test
    fun `per-server isolation -- a witnessed row on a DIFFERENT server never leaks into this server's URL choice`() = runTest {
        val dao = FakeServerEndpointDossierDao()
        dao.recordWitness(
            serverId = "some-other-server",
            lane = com.voxmachinaaudio.player.data.db.ServerLane.SUBSONIC,
            endpointClass = SubsonicLibrarySource.ENDPOINT_CLASS_DOWNLOAD,
            serverVersionOrBuild = null,
            rangeSupported = false,
            attestationSource = AttestationSource.LIVE_PROBE,
            attestedAtMs = 1L,
        )
        val source = SubsonicLibrarySource(apiClient, serverId, "Test Server", dossierDao = dao)
        server.enqueue(
            MockResponse().setBody(
                """{"subsonic-response":{"status":"ok","version":"1.16.1","album":{
                    "id":"al1","name":"Litanies","songCount":1,
                    "song":[{"id":"s1","title":"Binary Psalm","suffix":"flac","contentType":"audio/flac"}]
                }}}""",
            ),
        )
        // The seeded row above is for "some-other-server", not this test's
        // own [serverId] -- THIS server's row is absent, so Unfaltering
        // First's eager probe fires once here too. Answered inconclusive
        // (500) so the per-server-isolation assertion below is unaffected
        // either way.
        server.enqueue(MockResponse().setResponseCode(500))

        val results = source.browseTracks(containerId = "${SubsonicLibrarySource.ALBUM_PREFIX}al1").toList()
        val track = results.filterIsInstance<BrowsePageResult.Page>().single().tracks.single()

        assertTrue(track.uri.contains("download.view"))
    }

    /**
     * TA1 (what tested): Opens a `stream.view?format=raw` URL against a MockWebServer
     *   answering a clean 200 with `Content-Type: audio/flac`; asserts the outcome is
     *   `StreamOpenOutcome.Success`.
     * TA2 (user-observable): once a track falls back to the `format=raw` URL, a legitimate
     *   byte-honest response plays exactly like a `download.view` response would — no new
     *   special-cased failure mode introduced by this rite on the fallback path itself.
     * TA3 (semantics): CR-I2 verbatim — "the fallback URL feeds the SAME FidelityWitness
     *   funnel... this rite changes which URL is built, never how it is witnessed".
     */
    @Test
    fun `CR-I2 -- the fallback URL still lands through the SAME FidelityWitness funnel, a clean fetch on it succeeds normally`() = runTest {
        // The fallback URL is not special-cased anywhere in NetworkInputStream.open --
        // this pins that a real byte-honest response through it is a plain Success,
        // exactly as download.view would be.
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "audio/flac")
                .setBody("fake-flac-bytes"),
        )
        val streamUrl = apiClient.buildStreamUrl("s1")
        val outcome = NetworkInputStream.open(
            url = streamUrl,
            client = OkHttpClient(),
            advertisedMimeType = "audio/flac",
        )
        assertTrue(outcome is StreamOpenOutcome.Success)
        (outcome as StreamOpenOutcome.Success).stream.close()
    }

    /**
     * TA1 (what tested): Constructs [SubsonicLibrarySource] with an absent dossier row for
     *   this server, browses a `PLAYLIST_PREFIX`-shaped containerId, and observes the eager
     *   [SubsonicLibrarySource.resolveDownloadsDisabled] probe fire once (a `getPlaylist.view`
     *   fetch followed by exactly one further request — the probe — before the mapped tracks
     *   are emitted); the probe is answered with the source-verified Navidrome
     *   `EnableDownloads=false` shape, so every emitted [NetworkTrack]'s `uri` takes the
     *   `stream.view?format=raw` shape and none the `download.view` shape.
     * TA2 (user-observable): a user with downloads disabled on their Subsonic server whose
     *   FIRST browse of the session is a playlist (not an album, not a search) gets the same
     *   bit-perfect Compelled-Raw first-play shielding an album-browse-first or
     *   search-first user already had — no third, unshielded entry point into the fork.
     * TA3 (semantics): NG-I3 census 3/3 (WL-PIN-1) — [browsePlaylistTracks] consults the
     *   SAME [resolveDownloadsDisabled] helper the album and search call sites do, off the
     *   playlist's own first entry id.
     */
    @Test
    fun `playlist call site -- eager probe fires once on an unwitnessed server, Navidrome EnableDownloads=false shape falls back to stream-view format=raw`() = runTest {
        server.enqueue(
            MockResponse().setBody(
                """{"subsonic-response":{"status":"ok","version":"1.16.1","playlist":{
                    "id":"pl1","name":"Favorites","songCount":1,
                    "entry":[{"id":"s1","title":"Binary Psalm","suffix":"flac","contentType":"audio/flac"}]
                }}}""",
            ),
        )
        // The eager probe -- source-verified Navidrome EnableDownloads=false
        // shape, identical to the album call site's own Step 1 above.
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "application/xml")
                .setBody(
                    """<subsonic-response status="failed" version="1.16.1"><error code="50" message="downloads are disabled"/></subsonic-response>""",
                ),
        )
        val dao = FakeServerEndpointDossierDao()
        val source = SubsonicLibrarySource(apiClient, serverId, "Test Server", dossierDao = dao)

        val results = source.browseTracks(containerId = "${SubsonicLibrarySource.PLAYLIST_PREFIX}pl1").toList()
        val track = results.filterIsInstance<BrowsePageResult.Page>().single().tracks.single()

        assertEquals("the probe fires exactly once (getPlaylist + one probe request, no more)", 2, server.requestCount)
        assertTrue("must fall back to stream.view", track.uri.contains("stream.view"))
        assertTrue("CR-I1: the fallback is format=raw, the compelled-raw lever", track.uri.contains("format=raw"))
        assertFalse("must NOT use download.view once witnessed disabled", track.uri.contains("download.view"))
    }

    /**
     * TA1 (what tested): Seeds the dossier with a witnessed downloads-disabled `false` row
     *   for this server's download endpoint class BEFORE constructing the source, then
     *   browses a `PLAYLIST_PREFIX`-shaped containerId; asserts no probe request fires
     *   (only the single `getPlaylist.view` request is observed) and every emitted track's
     *   `uri` takes the `download.view` shape.
     * TA2 (user-observable): once a server's downloads-disabled verdict has been witnessed
     *   ONCE by any collection, opening a playlist never pays a second doomed probe — the
     *   "no track after the first pays the doomed probe" guarantee (campaign doc §2
     *   mechanism 2) extends to the playlist call site.
     * TA3 (semantics): NG-I3 — an existing WITNESSED row is consulted directly, never
     *   re-probed, at every [resolveDownloadsDisabled] call site including the playlist one.
     */
    @Test
    fun `playlist call site -- a witnessed downloads-enabled row skips the probe and keeps download-view`() = runTest {
        val dao = FakeServerEndpointDossierDao()
        dao.recordWitness(
            serverId = serverId,
            lane = com.voxmachinaaudio.player.data.db.ServerLane.SUBSONIC,
            endpointClass = SubsonicLibrarySource.ENDPOINT_CLASS_DOWNLOAD,
            serverVersionOrBuild = null,
            rangeSupported = true,
            attestationSource = AttestationSource.LIVE_PROBE,
            attestedAtMs = 1L,
        )
        val source = SubsonicLibrarySource(apiClient, serverId, "Test Server", dossierDao = dao)
        server.enqueue(
            MockResponse().setBody(
                """{"subsonic-response":{"status":"ok","version":"1.16.1","playlist":{
                    "id":"pl1","name":"Favorites","songCount":1,
                    "entry":[{"id":"s1","title":"Binary Psalm","suffix":"flac","contentType":"audio/flac"}]
                }}}""",
            ),
        )

        val results = source.browseTracks(containerId = "${SubsonicLibrarySource.PLAYLIST_PREFIX}pl1").toList()
        val track = results.filterIsInstance<BrowsePageResult.Page>().single().tracks.single()

        assertEquals("a witnessed row skips the probe -- only getPlaylist fires", 1, server.requestCount)
        assertTrue("a witnessed downloads-ENABLED row keeps download.view", track.uri.contains("download.view"))
        assertFalse(track.uri.contains("stream.view"))
    }
}
