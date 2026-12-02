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

package com.voxmachinaaudio.player.data.enrichment.network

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
 * [AcoustIdApiClient] — Rite of the Attested Identity, Gate 3 ("Network
 * drip"). `memory/proposed/campaign_rite_of_the_attested_identity.md` §6 G3,
 * §7 INV-5.
 *
 * **All HTTP is a fake [MockWebServer] — never the real AcoustID service**
 * (gate instruction: "NEVER call the real AcoustID/MusicBrainz/CAA services
 * from tests"). [AcoustIdApiClient.baseUrl] is constructor-injectable
 * exactly so this test can point it at [server].
 */
class AcoustIdApiClientTest {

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

    @Test
    fun `lookup constructs a v2 lookup request with client, fingerprint, duration, and meta`() = runTest {
        server.enqueue(MockResponse(code = 200, body = """{"status":"ok","results":[]}"""))
        val client = AcoustIdApiClient(apiKey = "fake-key", client = OkHttpClient(), baseUrl = server.url("/").toString().trimEnd('/'))

        client.lookup(fingerprint = "AQADtEmy", durationSeconds = 180)

        val request = server.takeRequest()
        val url = request.url.toString()
        assertTrue(url.contains("/v2/lookup"))
        assertTrue(url.contains("client=fake-key"))
        assertTrue(url.contains("fingerprint=AQADtEmy"))
        assertTrue(url.contains("duration=180"))
        assertTrue(url.contains("meta=recordings"))
        assertEquals("GET", request.method)
    }

    @Test
    fun `a successful response with a matching recording parses to Matched`() = runTest {
        val body = """
            {
              "status": "ok",
              "results": [
                {
                  "id": "acoustid-1",
                  "score": 0.92,
                  "recordings": [ { "id": "recording-mbid-1" } ]
                }
              ]
            }
        """.trimIndent()
        server.enqueue(MockResponse(code = 200, body = body))
        val client = AcoustIdApiClient(apiKey = "k", client = OkHttpClient(), baseUrl = server.url("/").toString().trimEnd('/'))

        val result = client.lookup("fp", 200)

        assertTrue(result is AcoustIdLookupResult.Matched)
        assertEquals("recording-mbid-1", (result as AcoustIdLookupResult.Matched).recordingMbid)
        assertEquals(0.92, result.score, 0.0001)
    }

    @Test
    fun `the highest-scored candidate across multiple results wins`() = runTest {
        val body = """
            {
              "status": "ok",
              "results": [
                { "id": "a", "score": 0.4, "recordings": [ { "id": "low-score-mbid" } ] },
                { "id": "b", "score": 0.95, "recordings": [ { "id": "high-score-mbid" } ] }
              ]
            }
        """.trimIndent()
        server.enqueue(MockResponse(code = 200, body = body))
        val client = AcoustIdApiClient(apiKey = "k", client = OkHttpClient(), baseUrl = server.url("/").toString().trimEnd('/'))

        val result = client.lookup("fp", 200) as AcoustIdLookupResult.Matched

        assertEquals("high-score-mbid", result.recordingMbid)
    }

    @Test
    fun `zero results parses to NoMatch`() = runTest {
        server.enqueue(MockResponse(code = 200, body = """{"status":"ok","results":[]}"""))
        val client = AcoustIdApiClient(apiKey = "k", client = OkHttpClient(), baseUrl = server.url("/").toString().trimEnd('/'))

        val result = client.lookup("fp", 200)

        assertEquals(AcoustIdLookupResult.NoMatch, result)
    }

    @Test
    fun `a non-2xx, non-classified HTTP response parses to Error with the status code`() = runTest {
        // 500 is deliberately NOT one of RB-B's classified codes (401/403
        // feature-fatal, 429/503 rate-limited) — the pre-RB-B fallback shape.
        server.enqueue(MockResponse(code = 500))
        val client = AcoustIdApiClient(apiKey = "k", client = OkHttpClient(), baseUrl = server.url("/").toString().trimEnd('/'))

        val result = client.lookup("fp", 200) as AcoustIdLookupResult.Error

        assertEquals(500, result.code)
    }

    @Test
    fun `an unparseable body on a 200 response parses to Error`() = runTest {
        server.enqueue(MockResponse(code = 200, body = "not json"))
        val client = AcoustIdApiClient(apiKey = "k", client = OkHttpClient(), baseUrl = server.url("/").toString().trimEnd('/'))

        val result = client.lookup("fp", 200)

        assertTrue(result is AcoustIdLookupResult.Error)
    }

    // -- RB-B (error taxonomy) -------------------------------------------------

    @Test
    fun `HTTP 401 classifies as FeatureFatal`() = runTest {
        server.enqueue(MockResponse(code = 401))
        val client = AcoustIdApiClient(apiKey = "k", client = OkHttpClient(), baseUrl = server.url("/").toString().trimEnd('/'))

        val result = client.lookup("fp", 200)

        assertTrue(result is AcoustIdLookupResult.FeatureFatal)
    }

    @Test
    fun `HTTP 403 classifies as FeatureFatal`() = runTest {
        server.enqueue(MockResponse(code = 403))
        val client = AcoustIdApiClient(apiKey = "k", client = OkHttpClient(), baseUrl = server.url("/").toString().trimEnd('/'))

        val result = client.lookup("fp", 200)

        assertTrue(result is AcoustIdLookupResult.FeatureFatal)
    }

    @Test
    fun `HTTP 503 classifies as RateLimited, not Error`() = runTest {
        server.enqueue(MockResponse(code = 503))
        val client = AcoustIdApiClient(apiKey = "k", client = OkHttpClient(), baseUrl = server.url("/").toString().trimEnd('/'))

        val result = client.lookup("fp", 200)

        assertTrue(result is AcoustIdLookupResult.RateLimited)
    }

    @Test
    fun `HTTP 429 classifies as RateLimited and parses a numeric Retry-After header`() = runTest {
        server.enqueue(
            MockResponse(code = 429).newBuilder().addHeader("Retry-After", "30").build(),
        )
        val client = AcoustIdApiClient(apiKey = "k", client = OkHttpClient(), baseUrl = server.url("/").toString().trimEnd('/'))

        val result = client.lookup("fp", 200) as AcoustIdLookupResult.RateLimited

        assertEquals(30_000L, result.retryAfterMs)
    }

    @Test
    fun `RateLimited carries a null retryAfterMs when the header is absent`() = runTest {
        server.enqueue(MockResponse(code = 429))
        val client = AcoustIdApiClient(apiKey = "k", client = OkHttpClient(), baseUrl = server.url("/").toString().trimEnd('/'))

        val result = client.lookup("fp", 200) as AcoustIdLookupResult.RateLimited

        assertEquals(null, result.retryAfterMs)
    }

    @Test
    fun `AcoustID error_code 4 (invalid API key) on a REAL HTTP-400 response classifies as FeatureFatal`() = runTest {
        // RB-B FIXUP [P0 Noosphericus] — AcoustID's real invalid-key
        // convention is HTTP 400 with a body-embedded error.code=4, NOT the
        // synthetic HTTP-200-with-error-body the original test used (which
        // masked this classification being unreachable against the real
        // host — the centerpiece feature-fatal protection RB-B exists for).
        val body = """{"status":"error","error":{"code":4,"message":"Invalid API key"}}"""
        server.enqueue(MockResponse(code = 400, body = body))
        val client = AcoustIdApiClient(apiKey = "k", client = OkHttpClient(), baseUrl = server.url("/").toString().trimEnd('/'))

        val result = client.lookup("fp", 200)

        assertTrue(result is AcoustIdLookupResult.FeatureFatal)
    }

    @Test
    fun `HTTP 400 without a known error code falls through to generic Error, not FeatureFatal`() = runTest {
        val body = """{"status":"error","error":{"code":6,"message":"Invalid fingerprint"}}"""
        server.enqueue(MockResponse(code = 400, body = body))
        val client = AcoustIdApiClient(apiKey = "k", client = OkHttpClient(), baseUrl = server.url("/").toString().trimEnd('/'))

        val result = client.lookup("fp", 200) as AcoustIdLookupResult.Error

        assertEquals(400, result.code)
        // Rite of the Patient Witness, G1 gate-close FIXUP [P2 Scrutator] —
        // this 400 is HTTP-status-origin (classifyHttpFailure), the branch
        // EnrichmentFetchPass.processMbidStage routes to permanent-direct-
        // terminal. Pinning the ORIGIN, not just the numeric code, regression-
        // protects the dual-origin split the routing depends on (a body-
        // origin error.code that numerically equalled 400 must NEVER land in
        // this branch — see AcoustIdLookupResult.Error's own class KDoc).
        assertTrue("a status-derived 400 must be Error.Http, not Error.Body", result is AcoustIdLookupResult.Error.Http)
    }

    @Test
    fun `HTTP 400 with an unparseable body falls through to generic Error`() = runTest {
        server.enqueue(MockResponse(code = 400, body = "not json"))
        val client = AcoustIdApiClient(apiKey = "k", client = OkHttpClient(), baseUrl = server.url("/").toString().trimEnd('/'))

        val result = client.lookup("fp", 200) as AcoustIdLookupResult.Error

        assertEquals(400, result.code)
        // Same dual-origin pin as above — a non-2xx status with an
        // unparseable body is STILL status-derived (the body never gets far
        // enough to be parsed), so this must be Error.Http, not Error.Body.
        assertTrue("a status-derived 400 (unparseable body) must be Error.Http, not Error.Body", result is AcoustIdLookupResult.Error.Http)
    }

    @Test
    fun `a different AcoustID error_code falls through to Error carrying that code`() = runTest {
        val body = """{"status":"error","error":{"code":2,"message":"Invalid parameter"}}"""
        server.enqueue(MockResponse(code = 200, body = body))
        val client = AcoustIdApiClient(apiKey = "k", client = OkHttpClient(), baseUrl = server.url("/").toString().trimEnd('/'))

        val result = client.lookup("fp", 200) as AcoustIdLookupResult.Error

        assertEquals(2, result.code)
        // Rite of the Patient Witness, G1 gate-close FIXUP [P2 Scrutator] —
        // a body-embedded error.code on an HTTP-200 envelope is BODY-origin,
        // the branch EnrichmentFetchPass.processMbidStage routes to the
        // transient/backoff path unconditionally (never permanent-direct-
        // terminal) regardless of its own numeric value — pinning the origin
        // is what protects that routing from a numeric collision with 400/404.
        assertTrue("a body-embedded error.code must be Error.Body, not Error.Http", result is AcoustIdLookupResult.Error.Body)
    }

    @Test
    fun `a blank API key fails fast to FeatureFatal — NO request is issued`() = runTest {
        val client = AcoustIdApiClient(apiKey = "", client = OkHttpClient(), baseUrl = server.url("/").toString().trimEnd('/'))

        val result = client.lookup("fp", 200)

        assertTrue(result is AcoustIdLookupResult.FeatureFatal)
        assertEquals(0, server.requestCount)
    }

    @Test
    fun `a blank (whitespace-only) API key also fails fast`() = runTest {
        val client = AcoustIdApiClient(apiKey = "   ", client = OkHttpClient(), baseUrl = server.url("/").toString().trimEnd('/'))

        val result = client.lookup("fp", 200)

        assertTrue(result is AcoustIdLookupResult.FeatureFatal)
        assertEquals(0, server.requestCount)
    }
}
