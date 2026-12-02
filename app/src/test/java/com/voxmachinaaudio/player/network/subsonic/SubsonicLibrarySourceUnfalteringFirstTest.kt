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

import com.voxmachinaaudio.player.data.db.FakeServerEndpointDossierDao
import com.voxmachinaaudio.player.network.VoxNetworkModule
import com.voxmachinaaudio.player.network.credential.CredentialProviderRegistry
import com.voxmachinaaudio.player.network.library.BrowsePageResult
import com.voxmachinaaudio.player.network.stream.NetworkInputStream
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.newSingleThreadContext
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

/**
 * End-to-end coverage for Rite of the Unfaltering First, Leg A (eager
 * learning) — `memory/proposed/campaign_rite_of_the_unfaltering_first.md`
 * §8. Mirrors [SubsonicLibrarySourceCompelledRawTest]'s idiom exactly: a
 * REAL production write path (a genuine [SubsonicLibrarySource.probeDownloadCapability]
 * probe, through the real [NetworkInputStream.open] door, against a
 * MockWebServer answering the bench-confirmed Navidrome shapes) rather than
 * a mocked collaborator.
 */
class SubsonicLibrarySourceUnfalteringFirstTest {

    private lateinit var server: MockWebServer
    private lateinit var apiClient: SubsonicApiClient
    private val serverId = "unfaltering-first-server-under-test"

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

    /** Bench-confirmed Navidrome `EnableDownloads=false` shape (§7 Tier-1 bench,
     *  F-b/F-c) — HTTP 200, `Content-Type: application/xml`, a Subsonic error
     *  envelope. The probe threads no `advertisedMimeType` (§8.2 point 2), so
     *  this lands as [com.voxmachinaaudio.player.network.stream.StreamOpenOutcome.Success]
     *  with an envelope-shaped `observedContentType` — arm-3. */
    private val disabledEnvelopeResponse = MockResponse()
        .setResponseCode(200)
        .setHeader("Content-Type", "application/xml")
        .setBody("""<subsonic-response status="failed" version="1.16.1"><error code="50" message="downloads are disabled"/></subsonic-response>""")

    private fun albumJsonThreeSongsIncludingDsd(albumId: String) = MockResponse().setBody(
        """{"subsonic-response":{"status":"ok","version":"1.16.1","album":{
            "id":"$albumId","name":"Litanies","songCount":3,
            "song":[
                {"id":"s1","title":"Binary Psalm","suffix":"flac","contentType":"audio/flac"},
                {"id":"s2","title":"Second Verse","suffix":"flac","contentType":"audio/flac"},
                {"id":"s3","title":"DSD Hymnal","suffix":"dsf","contentType":"audio/x-dsf"}
            ]
        }}}""",
    )

    private fun albumJsonOneSong(albumId: String, songId: String) = MockResponse().setBody(
        """{"subsonic-response":{"status":"ok","version":"1.16.1","album":{
            "id":"$albumId","name":"Second Album","songCount":1,
            "song":[{"id":"$songId","title":"Track","suffix":"flac","contentType":"audio/flac"}]
        }}}""",
    )

    /**
     * TA1 (what tested): dispatches by request path — the album's `getAlbum`
     *   fetch answers with 3 songs (including one DSD-suffix track, the
     *   render-door proxy — SessionCreationDispatcher consumes whatever URI
     *   the frozen queue holds, so proving every emitted URI is byte-honest
     *   at THIS layer is the correct-altitude test for "the DSD render door
     *   never freezes a doomed URI"); the probe's `download.view` fetch
     *   answers the bench-confirmed disabled-envelope shape. Collects the
     *   FULL page and asserts every one of the 3 emitted [NetworkTrack.uri]
     *   values is `stream.view?format=raw`, zero `download.view`.
     * TA2 (user-observable): a user opening a downloads-disabled server's
     *   album for the first time — including a DSD album — never sees a
     *   single doomed track in the resulting queue, not even the first one.
     * TA3 (semantics): §8.1 W-A/W-A' cured; UF-A1 (probe fires once);
     *   convergent-P0 regression (a fire-and-forget persist would leave this
     *   batch's URIs built from the STALE absent verdict — this test fails
     *   under that shape); §8.5 "all seven doors... cured at the source."
     */
    @Test
    fun `first browse of a downloads-disabled server -- every emitted track URI (DSD included) is byte-honest on the TRIGGERING browse`() = runBlocking {
        val dao = FakeServerEndpointDossierDao()
        val source = SubsonicLibrarySource(apiClient, serverId, "Test Server", dossierDao = dao)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse =
                if (request.path?.contains("download.view") == true) {
                    disabledEnvelopeResponse
                } else {
                    albumJsonThreeSongsIncludingDsd("al1")
                }
        }

        val results = source.browseTracks(containerId = "${SubsonicLibrarySource.ALBUM_PREFIX}al1").toList()
        val tracks = results.filterIsInstance<BrowsePageResult.Page>().single().tracks
        assertEquals(3, tracks.size)
        tracks.forEach { track ->
            assertTrue(
                "every track (incl. the DSD one) must be byte-honest on the TRIGGERING browse -- uri was ${track.uri}",
                track.uri.contains("stream.view") && track.uri.contains("format=raw"),
            )
            assertFalse(track.uri.contains("download.view"))
        }
    }

    /**
     * TA1 (what tested): first browse of a genuinely-enabled server (a
     *   clean 200 `audio/flac` answer on the probe's `download.view`
     *   fetch) writes a POSITIVE verdict; a SECOND browse of a DIFFERENT
     *   album counts `download.view` requests against the server and
     *   asserts it stays at exactly the ONE the first browse's probe paid —
     *   zero extra probes.
     * TA2 (user-observable): a healthy, downloads-enabled server pays the
     *   one-time probe cost ONCE, ever — not once per album browsed.
     * TA3 (semantics): UF-A1 (at most once per server); UF-A4's
     *   positive-write (the sealed negative-only sink would leave the row
     *   perpetually absent, re-probing every album — this test fails under
     *   that shape, the Logis-named "positive-write regression test").
     */
    @Test
    fun `second browse of a DIFFERENT album on an ENABLED server issues ZERO extra download-view probes`() = runBlocking {
        val dao = FakeServerEndpointDossierDao()
        val source = SubsonicLibrarySource(apiClient, serverId, "Test Server", dossierDao = dao)
        val downloadViewRequestCount = AtomicInteger(0)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse =
                when {
                    request.path?.contains("download.view") == true -> {
                        downloadViewRequestCount.incrementAndGet()
                        MockResponse().setResponseCode(200).setHeader("Content-Type", "audio/flac").setBody("bytes")
                    }
                    request.path?.contains("al1") == true -> albumJsonOneSong("al1", "s1")
                    else -> albumJsonOneSong("al2", "s2")
                }
        }

        source.browseTracks(containerId = "${SubsonicLibrarySource.ALBUM_PREFIX}al1").toList()
        assertEquals("first browse pays exactly one probe", 1, downloadViewRequestCount.get())

        source.browseTracks(containerId = "${SubsonicLibrarySource.ALBUM_PREFIX}al2").toList()
        assertEquals(
            "second browse of a DIFFERENT album must issue ZERO extra download.view probes -- UF-A1",
            1,
            downloadViewRequestCount.get(),
        )
    }

    /**
     * TA1 (what tested): the probe's `download.view` fetch is answered with
     *   a plain HTTP 500 (neither arm-1's 403 nor an envelope-shaped
     *   Content-Type) — inconclusive. Asserts the dossier row stays absent
     *   (never written) and the browse's own URI falls to the sealed
     *   reactive floor (`download.view`, unchanged).
     * TA2 (user-observable): transient server weather during the probe never
     *   mints a permanent, possibly-wrong verdict — the engine simply tries
     *   again next time the row is read absent.
     * TA3 (semantics): UF-A2 (additive floor — never worse than shipped);
     *   §8.3.
     */
    @Test
    fun `probe-inconclusive (non-403, non-envelope failure) leaves the row absent -- sealed reactive floor unchanged`() = runBlocking {
        val dao = FakeServerEndpointDossierDao()
        val source = SubsonicLibrarySource(apiClient, serverId, "Test Server", dossierDao = dao)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse =
                if (request.path?.contains("download.view") == true) {
                    MockResponse().setResponseCode(500)
                } else {
                    albumJsonOneSong("al1", "s1")
                }
        }

        val results = source.browseTracks(containerId = "${SubsonicLibrarySource.ALBUM_PREFIX}al1").toList()
        val track = results.filterIsInstance<BrowsePageResult.Page>().single().tracks.single()

        assertTrue("inconclusive probe leaves the sealed reactive floor (download.view) unchanged", track.uri.contains("download.view"))
        assertEquals(null, dao.byKey(serverId, SubsonicLibrarySource.ENDPOINT_CLASS_DOWNLOAD))
    }

    /**
     * Polls [okhttp3.Dispatcher.runningCallsCount] on
     * [VoxNetworkModule.probeClient]'s own dispatcher — a `Call` an
     * un-drained-but-UNCLOSED response body would leave permanently
     * registered here (OkHttp only retires a `Call` from the running set
     * once its exchange is finished, which `close()` on the response body
     * triggers even when zero bytes were read). A leaked `Call` would make
     * this stay non-zero forever; a short poll (not an instant check) allows
     * for the exchange-finish callback's own dispatch latency.
     */
    private fun awaitProbeClientQuiescent(timeoutMs: Long = 2000) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (VoxNetworkModule.probeClient.dispatcher.runningCallsCount() > 0 && System.currentTimeMillis() < deadline) {
            Thread.sleep(20)
        }
    }

    /**
     * TA1 (what tested): the probe's `download.view` fetch answers the
     *   bench-confirmed disabled-envelope shape (arm-3 — a LIVE stream is
     *   handed back, per [com.voxmachinaaudio.player.network.subsonic.isDownloadsDisabledFailure]'s
     *   own KDoc, and the probe reads ZERO body bytes from it). Asserts
     *   [VoxNetworkModule.probeClient]'s [okhttp3.Dispatcher.runningCallsCount]
     *   returns to zero — proof the `Call` was closed (its exchange
     *   finished), not left registered/leaked, even though its body was
     *   never drained. **Not** a connection-pool-reuse claim (§8.6 already
     *   names that an un-drained body's connection cannot be pooled for
     *   reuse — a DIFFERENT, accepted residual from "was the Call closed").
     * TA2 (user-observable): the probe never holds a `Call` open past its
     *   own single header-only observation — no accumulating leaked calls on
     *   a server the user browses repeatedly.
     * TA3 (semantics): UF-A3 (close-after-probe, arm-3).
     */
    @Test
    fun `close-after-probe -- arm-3 Success+envelope stream is closed, its Call is not leaked`() = runBlocking {
        val dao = FakeServerEndpointDossierDao()
        val source = SubsonicLibrarySource(apiClient, serverId, "Test Server", dossierDao = dao)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse =
                if (request.path?.contains("download.view") == true) disabledEnvelopeResponse else albumJsonOneSong("al1", "s1")
        }

        source.browseTracks(containerId = "${SubsonicLibrarySource.ALBUM_PREFIX}al1").toList()
        awaitProbeClientQuiescent()

        assertEquals(
            "the probe's Call must be closed (exchange finished), not leaked, even though it read zero body bytes",
            0,
            VoxNetworkModule.probeClient.dispatcher.runningCallsCount(),
        )
    }

    /**
     * TA1 (what tested): the probe's `download.view` fetch answers a clean
     *   200 `audio/flac` body (genuinely-enabled — the positive-write arm).
     *   Same no-leaked-`Call` proof as the arm-3 test above.
     * TA2 (user-observable): same as above, for the ENABLED-server cohort
     *   (the more common case).
     * TA3 (semantics): UF-A3 (close-after-probe, genuinely-enabled Success).
     */
    @Test
    fun `close-after-probe -- a genuinely-enabled Success stream is closed, its Call is not leaked`() = runBlocking {
        val dao = FakeServerEndpointDossierDao()
        val source = SubsonicLibrarySource(apiClient, serverId, "Test Server", dossierDao = dao)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse =
                if (request.path?.contains("download.view") == true) {
                    MockResponse().setResponseCode(200).setHeader("Content-Type", "audio/flac").setBody("bytes")
                } else {
                    albumJsonOneSong("al1", "s1")
                }
        }

        source.browseTracks(containerId = "${SubsonicLibrarySource.ALBUM_PREFIX}al1").toList()
        awaitProbeClientQuiescent()

        assertEquals(
            "the probe's Call must be closed (exchange finished), not leaked",
            0,
            VoxNetworkModule.probeClient.dispatcher.runningCallsCount(),
        )
    }

    /**
     * TA1 (what tested): the probe's `download.view` fetch is answered with
     *   [SocketPolicy.NO_RESPONSE] (the server accepts the connection but
     *   never writes a byte — a hung server). Wraps the browse collection in
     *   its own launched [kotlinx.coroutines.Job], collected on a
     *   SINGLE-THREADED confined dispatcher ([newSingleThreadContext]) —
     *   production-representative of the sole production caller
     *   (`ContentDirectoryBrowseViewModel.startBrowse`'s
     *   `viewModelScope.launch` = `Dispatchers.Main.immediate`, itself
     *   single-threaded). This is the Veritas P0 cure over the prior shape
     *   of this test (which collected on `Dispatchers.IO`, a multi-threaded
     *   pool that masked the defect this test exists to catch — see below).
     *   Lets the job run long enough to be blocked inside the probe's
     *   `open()`, then cancels it and measures how long the cancellation
     *   actually takes to land.
     * TA2 (user-observable): a user who taps a different album while a
     *   downloads-capability probe is hung against an unresponsive server
     *   sees the app respond to the tap immediately — not after a multi-
     *   second stall — even though the app's real collector is single-
     *   threaded.
     * TA3 (semantics): Errant UE-1 (§8.2 point 3-bis, FIRM) + the Veritas P0
     *   main-thread-safety cure this rite drafts as its own remedy. Against
     *   the PRE-CURE shape (probe's blocking `open()` running directly on the
     *   single-threaded collector, no `withContext(Dispatchers.IO)` hop at
     *   all), this test would FAIL — the collector thread is itself blocked
     *   inside `execute()`, so no watcher coroutine could ever be scheduled
     *   to run, and the job cancellation would only land once
     *   `VoxNetworkModule.probeClient`'s own read timeout eventually aborted
     *   the call. Against the FIRST cure-wave shape (the IO hop present, but
     *   the watcher replaced with a same-job `Job.invokeOnCompletion { … }`
     *   handle), this test would ALSO FAIL — the public one-argument
     *   `invokeOnCompletion` overload fires only on the job's FINAL state,
     *   which the `withContext(Dispatchers.IO)` child job (its body a
     *   non-suspending blocked `open()` call) cannot reach until `open()`
     *   itself returns; the cancel is never delivered early, so this
     *   regresses to the read-timeout stall. Against the CURED shape (the
     *   probe hops to `Dispatchers.IO` before blocking, freeing the
     *   single-threaded collector's own thread, and a dedicated child
     *   watcher coroutine parked on `awaitCancellation()` — running
     *   concurrently with the blocked `open()` on a separate IO thread —
     *   delivers the cancel from its own suspension point), this test
     *   PASSES: cancellation lands in milliseconds regardless of how
     *   confined the collecting dispatcher is. This is precisely the
     *   production-representative confinement that proves the IO-hop +
     *   concurrent-watcher cure, not merely an IO hop alone.
     */
    @Test
    fun `supersede-cancel -- a hung probe open() is cancelled by browse-job supersession, not stranded to the read timeout`() = runBlocking {
        val dao = FakeServerEndpointDossierDao()
        val source = SubsonicLibrarySource(apiClient, serverId, "Test Server", dossierDao = dao)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse =
                if (request.path?.contains("download.view") == true) {
                    MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE)
                } else {
                    albumJsonOneSong("al1", "s1")
                }
        }

        newSingleThreadContext("browse-collector-under-test").use { singleThreadedCollector ->
            val browseJob = launch(singleThreadedCollector) {
                source.browseTracks(containerId = "${SubsonicLibrarySource.ALBUM_PREFIX}al1").toList()
            }
            // Let getAlbum complete and the probe's blocking open() begin.
            delay(400)

            val cancelStartMs = System.currentTimeMillis()
            browseJob.cancelAndJoin()
            val cancelElapsedMs = System.currentTimeMillis() - cancelStartMs

            assertTrue(
                "browse-job supersession must unblock the hung probe in milliseconds even when collected on a " +
                    "SINGLE-THREADED dispatcher (production-representative of Dispatchers.Main.immediate) -- the " +
                    "probe's own withContext(Dispatchers.IO) hop is what frees the collector thread to service " +
                    "the cancel; a shape that blocks the collector thread directly strands this to " +
                    "VoxNetworkModule.probeClient's own read timeout (Errant UE-1) -- cancellation took ${cancelElapsedMs}ms",
                cancelElapsedMs < 2000,
            )
        }
    }
}
