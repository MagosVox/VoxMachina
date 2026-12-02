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

package com.voxmachinaaudio.player.data.enrichment.submission

import com.voxmachinaaudio.player.data.enrichment.SubmittableFingerprintCandidate
import com.voxmachinaaudio.player.data.enrichment.network.EnrichmentHostRateLimiter
import kotlinx.coroutines.test.runTest
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * [AcoustIdSubmissionClient] — Rite of the Offered Signature, Gate 1
 * ("Submission plumbing, ships DORMANT"). `memory/proposed/
 * campaign_rite_of_the_offered_signature.md` §3, §6 G1, §7 OS-INV-1/OS-INV-3.
 *
 * **All HTTP is a fake [MockWebServer] — NEVER the real AcoustID service**
 * (same posture as [com.voxmachinaaudio.player.data.enrichment.network.AcoustIdApiClientTest]).
 * [AcoustIdSubmissionClient.baseUrl] is constructor-injectable exactly so
 * this test can point it at [server].
 */
class AcoustIdSubmissionClientTest {

    private lateinit var server: MockWebServer

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        EnrichmentHostRateLimiter.resetForTest()
    }

    @After
    fun tearDown() {
        server.close()
    }

    private fun candidate(
        songId: Long = 1L,
        fingerprint: String = "AQADtEmy",
        durationSeconds: Int = 180,
        title: String = "Title",
        artist: String = "Artist",
        album: String = "Album",
    ) = SubmittableFingerprintCandidate(
        songId = songId,
        fingerprint = fingerprint,
        durationSeconds = durationSeconds,
        title = title,
        artist = artist,
        album = album,
    )

    @Test
    fun `submit POSTs to v2 submit with client, user, and indexed fingerprint-duration tuples`() = runTest {
        server.enqueue(MockResponse(code = 200, body = """{"status":"ok","submissions":[]}"""))
        val client = AcoustIdSubmissionClient(appClientKey = "app-key", client = OkHttpClient(), baseUrl = server.url("/").toString().trimEnd('/'))

        client.submit(listOf(candidate()), userKey = "user-key")

        val request = server.takeRequest()
        assertEquals("POST", request.method)
        assertTrue(request.url.toString().contains("/v2/submit"))
        val body = request.body?.utf8().orEmpty()
        assertTrue(body.contains("client=app-key"))
        assertTrue(body.contains("user=user-key"))
        // Optional AcoustID clientversion — top-level, present, non-blank.
        assertTrue(body.contains("clientversion="))
        assertTrue(body.contains("fingerprint.0=AQADtEmy"))
        assertTrue(body.contains("duration.0=180"))
        assertTrue(body.contains("track.0=Title"))
        assertTrue(body.contains("artist.0=Artist"))
        assertTrue(body.contains("album.0=Album"))
    }

    @Test
    fun `a batch of multiple candidates is indexed 0, 1, 2, …`() = runTest {
        server.enqueue(MockResponse(code = 200, body = """{"status":"ok","submissions":[]}"""))
        val client = AcoustIdSubmissionClient(appClientKey = "k", client = OkHttpClient(), baseUrl = server.url("/").toString().trimEnd('/'))

        client.submit(
            listOf(
                candidate(songId = 1L, fingerprint = "fp0"),
                candidate(songId = 2L, fingerprint = "fp1"),
                candidate(songId = 3L, fingerprint = "fp2"),
            ),
            userKey = "user-key",
        )

        val body = server.takeRequest().body?.utf8().orEmpty()
        assertTrue(body.contains("fingerprint.0=fp0"))
        assertTrue(body.contains("fingerprint.1=fp1"))
        assertTrue(body.contains("fingerprint.2=fp2"))
    }

    @Test
    fun `blank title-artist-album are omitted from the batch, never sent as empty values — no metadata floor either way`() = runTest {
        server.enqueue(MockResponse(code = 200, body = """{"status":"ok","submissions":[]}"""))
        val client = AcoustIdSubmissionClient(appClientKey = "k", client = OkHttpClient(), baseUrl = server.url("/").toString().trimEnd('/'))

        client.submit(listOf(candidate(title = "", artist = "", album = "")), userKey = "user-key")

        val body = server.takeRequest().body?.utf8().orEmpty()
        assertTrue(body.contains("fingerprint.0="))
        assertTrue(body.contains("duration.0="))
        assertTrue(!body.contains("track.0="))
        assertTrue(!body.contains("artist.0="))
        assertTrue(!body.contains("album.0="))
    }

    @Test
    fun `a successful ok response with per-tuple acks parses to Ok with the raw AcoustID status strings`() = runTest {
        val responseBody = """
            {
              "status": "ok",
              "submissions": [
                { "index": 0, "id": "sub-id-1", "status": "pending" },
                { "index": 1, "id": "sub-id-2", "status": "imported" }
              ]
            }
        """.trimIndent()
        server.enqueue(MockResponse(code = 200, body = responseBody))
        val client = AcoustIdSubmissionClient(appClientKey = "k", client = OkHttpClient(), baseUrl = server.url("/").toString().trimEnd('/'))

        val result = client.submit(
            listOf(candidate(fingerprint = "a"), candidate(fingerprint = "b")),
            userKey = "user-key",
        ) as AcoustIdSubmitResult.Ok

        assertEquals(2, result.acks.size)
        assertEquals(SubmissionAck(index = 0, id = "sub-id-1", status = "pending"), result.acks[0])
        assertEquals(SubmissionAck(index = 1, id = "sub-id-2", status = "imported"), result.acks[1])
    }

    @Test
    fun `a non-2xx HTTP response parses to Error with the status code`() = runTest {
        server.enqueue(MockResponse(code = 500))
        val client = AcoustIdSubmissionClient(appClientKey = "k", client = OkHttpClient(), baseUrl = server.url("/").toString().trimEnd('/'))

        val result = client.submit(listOf(candidate()), userKey = "user-key")

        assertTrue(result is AcoustIdSubmitResult.Error)
        assertEquals(500, (result as AcoustIdSubmitResult.Error).code)
    }

    @Test
    fun `an unparseable body on a 200 response parses to Error`() = runTest {
        server.enqueue(MockResponse(code = 200, body = "not json"))
        val client = AcoustIdSubmissionClient(appClientKey = "k", client = OkHttpClient(), baseUrl = server.url("/").toString().trimEnd('/'))

        val result = client.submit(listOf(candidate()), userKey = "user-key")

        assertTrue(result is AcoustIdSubmitResult.Error)
    }

    @Test
    fun `a blank app client key fails fast to FeatureFatal — NO request is issued`() = runTest {
        val client = AcoustIdSubmissionClient(appClientKey = "", client = OkHttpClient(), baseUrl = server.url("/").toString().trimEnd('/'))

        val result = client.submit(listOf(candidate()), userKey = "user-key")

        assertTrue(result is AcoustIdSubmitResult.FeatureFatal)
        assertEquals(0, server.requestCount)
    }

    @Test
    fun `a blank personal user key fails fast to FeatureFatal — NO request is issued (OS-INV-1)`() = runTest {
        val client = AcoustIdSubmissionClient(appClientKey = "app-key", client = OkHttpClient(), baseUrl = server.url("/").toString().trimEnd('/'))

        val result = client.submit(listOf(candidate()), userKey = "")

        assertTrue(result is AcoustIdSubmitResult.FeatureFatal)
        assertEquals(0, server.requestCount)
    }

    @Test
    fun `a 429 response records a host suspension using the server's own Retry-After header`() = runTest {
        server.enqueue(MockResponse(code = 429).newBuilder().addHeader("Retry-After", "5").build())
        val client = AcoustIdSubmissionClient(appClientKey = "k", client = OkHttpClient(), baseUrl = server.url("/").toString().trimEnd('/'))

        val result = client.submit(listOf(candidate()), userKey = "user-key")

        assertTrue(result is AcoustIdSubmitResult.Error)
        assertEquals(429, (result as AcoustIdSubmitResult.Error).code)
        assertTrue(EnrichmentHostRateLimiter.isSuspended(EnrichmentHostRateLimiter.Host.ACOUSTID))
    }

    @Test
    fun `submit checks isSuspended BEFORE dispatching — an already-suspended host issues NO request, resolves Suspended`() = runTest {
        EnrichmentHostRateLimiter.recordSuspension(EnrichmentHostRateLimiter.Host.ACOUSTID, retryAfterMs = 60_000L)
        val client = AcoustIdSubmissionClient(appClientKey = "k", client = OkHttpClient(), baseUrl = server.url("/").toString().trimEnd('/'))

        val result = client.submit(listOf(candidate()), userKey = "user-key")

        assertTrue(result is AcoustIdSubmitResult.Suspended)
        assertEquals(0, server.requestCount)
    }

    @Test
    fun `an empty candidate list is a no-op Ok — no request issued`() = runTest {
        val client = AcoustIdSubmissionClient(appClientKey = "app-key", client = OkHttpClient(), baseUrl = server.url("/").toString().trimEnd('/'))

        val result = client.submit(emptyList(), userKey = "user-key")

        assertTrue(result is AcoustIdSubmitResult.Ok)
        assertTrue((result as AcoustIdSubmitResult.Ok).acks.isEmpty())
        assertEquals(0, server.requestCount)
    }

    // ---- submissionStatus — Rite of the Retired Offering, Gate 1 ----

    @Test
    fun `submissionStatus GETs v2 submission_status with client and REPEATED id params`() = runTest {
        server.enqueue(MockResponse(code = 200, body = """{"status":"ok","submissions":[]}"""))
        val client = AcoustIdSubmissionClient(appClientKey = "app-key", client = OkHttpClient(), baseUrl = server.url("/").toString().trimEnd('/'))

        client.submissionStatus(listOf("sub-1", "sub-2", "sub-3"))

        val request = server.takeRequest()
        assertEquals("GET", request.method)
        assertTrue(request.url.toString().contains("/v2/submission_status"))
        assertEquals("app-key", request.url.queryParameter("client"))
        assertEquals(listOf("sub-1", "sub-2", "sub-3"), request.url.queryParameterValues("id"))
    }

    @Test
    fun `submissionStatus parses per-id status and discards result-mbid into a carried, never-persisted field`() = runTest {
        val responseBody = """
            {
              "status": "ok",
              "submissions": [
                { "id": "sub-1", "status": "imported", "result": { "id": "mbid-abc" } },
                { "id": "sub-2", "status": "pending" }
              ]
            }
        """.trimIndent()
        server.enqueue(MockResponse(code = 200, body = responseBody))
        val client = AcoustIdSubmissionClient(appClientKey = "k", client = OkHttpClient(), baseUrl = server.url("/").toString().trimEnd('/'))

        val result = client.submissionStatus(listOf("sub-1", "sub-2")) as AcoustIdSubmissionStatusResult.Ok

        assertEquals(2, result.statuses.size)
        assertEquals(SubmissionStatusEntry(id = "sub-1", status = "imported", resultMbid = "mbid-abc"), result.statuses["sub-1"])
        assertEquals(SubmissionStatusEntry(id = "sub-2", status = "pending", resultMbid = null), result.statuses["sub-2"])
    }

    @Test
    fun `submissionStatus an empty id list is a no-op Ok — no request issued`() = runTest {
        val client = AcoustIdSubmissionClient(appClientKey = "app-key", client = OkHttpClient(), baseUrl = server.url("/").toString().trimEnd('/'))

        val result = client.submissionStatus(emptyList())

        assertTrue(result is AcoustIdSubmissionStatusResult.Ok)
        assertTrue((result as AcoustIdSubmissionStatusResult.Ok).statuses.isEmpty())
        assertEquals(0, server.requestCount)
    }

    @Test
    fun `submissionStatus a blank app key fails fast to FeatureFatal — no request issued`() = runTest {
        val client = AcoustIdSubmissionClient(appClientKey = "", client = OkHttpClient(), baseUrl = server.url("/").toString().trimEnd('/'))

        val result = client.submissionStatus(listOf("sub-1"))

        assertTrue(result is AcoustIdSubmissionStatusResult.FeatureFatal)
        assertEquals(0, server.requestCount)
    }

    @Test
    fun `submissionStatus checks isSuspended BEFORE dispatching — shares the host budget with submit and lookup`() = runTest {
        EnrichmentHostRateLimiter.recordSuspension(EnrichmentHostRateLimiter.Host.ACOUSTID, retryAfterMs = 60_000L)
        val client = AcoustIdSubmissionClient(appClientKey = "k", client = OkHttpClient(), baseUrl = server.url("/").toString().trimEnd('/'))

        val result = client.submissionStatus(listOf("sub-1"))

        assertTrue(result is AcoustIdSubmissionStatusResult.Suspended)
        assertEquals(0, server.requestCount)
    }

    @Test
    fun `submissionStatus a non-2xx response parses to Error with the status code`() = runTest {
        server.enqueue(MockResponse(code = 500))
        val client = AcoustIdSubmissionClient(appClientKey = "k", client = OkHttpClient(), baseUrl = server.url("/").toString().trimEnd('/'))

        val result = client.submissionStatus(listOf("sub-1"))

        assertTrue(result is AcoustIdSubmissionStatusResult.Error)
        assertEquals(500, (result as AcoustIdSubmissionStatusResult.Error).code)
    }
}
