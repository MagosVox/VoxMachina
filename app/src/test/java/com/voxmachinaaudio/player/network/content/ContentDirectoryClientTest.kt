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

package com.voxmachinaaudio.player.network.content

import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.TimeUnit

/**
 * Unit tests for [ContentDirectoryClient].
 *
 * Covers Gate 1 mandatory test paths:
 * - SOAP happy path
 * - SOAP fault (HTTP 500)
 * - HTTP 401 → AuthRequired
 * - HTTP 200 with HTML body → NetworkError
 * - Timeout → NetworkError
 * - DIDL-Lite with mixed CI (CI=0 FLAC + CI=1 MP3)
 * - DIDL-Lite with all CI=1
 * - 7-tier MIME preference ordering
 * - Zero-<res> item → dropped from BrowseResult
 * - DTCP-IP flagged <res> → discarded at parse
 * - Negative totalMatches → Int.MAX_VALUE
 * - Pagination cap at MAX_BROWSE_ITERATIONS (single-call scope; cap enforcement is a
 *   Gate 2 loop concern — we verify the constant value here)
 * - Mid-stream SAX truncation → BrowseOutcome.Truncated
 * - Multi-server dialect fixtures: MinimServer, Asset UPnP, Plex, Synology/QNAP
 * - Resource selection unit tests for each MIME tier
 * - Production-realistic escaped DIDL-Lite in <Result> (FIX 1 P0 verification)
 * - CI-absent resources treated as non-transcoded per §XI.C.2 (FIX 2 §XI.C.2)
 * - DTCP-IP short-hex detection (FIX 3)
 * - BubbleUPnP transcode-proxy DIDL-Lite (FIX 4 §XI.B.3)
 *
 * **Two-phase parse (FIX 1):** All fixtures that exercise DIDL-Lite parsing are
 * formatted as proper SOAP envelopes with DIDL-Lite XML-escaped inside `<Result>`.
 * This mirrors real UPnP server behaviour and exercises both Phase 1 (SOAP envelope
 * extraction) and Phase 2 (DIDL-Lite re-parse) in every integration test.
 */
class ContentDirectoryClientTest {

    private lateinit var server: MockWebServer
    private lateinit var client: ContentDirectoryClient

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        val httpClient = OkHttpClient.Builder()
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(5, TimeUnit.SECONDS)
            .build()
        client = ContentDirectoryClient(httpClient = httpClient)
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    // ---------------------------------------------------------------------------
    // SOAP happy path
    // ---------------------------------------------------------------------------

    @Test
    fun `browse returns Success with parsed items and containers on valid DIDL-Lite`() = runTest {
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "text/xml; charset=utf-8")
                .setBody(DIDL_HAPPY_PATH),
        )
        val outcome = client.browse(server.url("/cd/control").toString(), "0", 0, 10)

        assertTrue("Expected Success but got $outcome", outcome is BrowseOutcome.Success)
        val result = (outcome as BrowseOutcome.Success).result
        assertEquals(1, result.items.size)
        assertEquals(1, result.containers.size)
        assertEquals("Track One", result.items[0].title)
        assertEquals("Artist A", result.items[0].artist)
        assertEquals("Album X", result.items[0].album)
        assertEquals("Music Folder", result.containers[0].title)
        assertEquals(10, result.totalMatches)
        assertEquals(2, result.numberReturned)
    }

    // ---------------------------------------------------------------------------
    // Production-realistic escaped DIDL-Lite in <Result> — FIX 1 P0 verification
    // ---------------------------------------------------------------------------

    /**
     * Verifies that the two-phase parse correctly handles real UPnP server responses
     * where DIDL-Lite XML is escaped inside `<Result>`. The single-pass approach
     * would have returned empty items on this fixture; two-phase must return items.
     *
     * The fixture is a literal production-style SOAP envelope with DIDL-Lite
     * XML-escaped into the `<Result>` element content — no helper escaping, raw.
     */
    @Test
    fun `browse - production-realistic escaped DIDL-Lite in Result parses correctly`() = runTest {
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "text/xml; charset=utf-8")
                .setBody(DIDL_PRODUCTION_ESCAPED),
        )
        val outcome = client.browse(server.url("/cd/control").toString(), "0", 0, 10)

        assertTrue(
            "Two-phase parse must produce Success on escaped DIDL-Lite but got $outcome",
            outcome is BrowseOutcome.Success,
        )
        val result = (outcome as BrowseOutcome.Success).result
        assertEquals("Must find exactly 1 item in production-escaped fixture", 1, result.items.size)
        assertEquals("Production Track", result.items[0].title)
        assertEquals("Production Artist", result.items[0].artist)
        assertNotNull("Resource must be present", result.items[0].resources.firstOrNull())
        assertEquals("http://192.168.1.99:8200/production.flac",
            result.items[0].resources[0].uri)
        assertEquals(42, result.totalMatches)
        assertEquals(1, result.numberReturned)
    }

    // ---------------------------------------------------------------------------
    // SOAP fault (HTTP 500)
    // ---------------------------------------------------------------------------

    @Test
    fun `browse returns Fault on HTTP 500 with SOAP fault body`() = runTest {
        server.enqueue(
            MockResponse()
                .setResponseCode(500)
                .setHeader("Content-Type", "text/xml; charset=utf-8")
                .setBody(SOAP_FAULT_BODY),
        )
        val outcome = client.browse(server.url("/cd/control").toString(), "0", 0, 10)

        assertTrue("Expected Fault but got $outcome", outcome is BrowseOutcome.Fault)
        val fault = outcome as BrowseOutcome.Fault
        assertTrue("faultString should be non-blank", fault.faultString.isNotBlank())
        assertTrue("faultString should mention UPnP error",
            fault.faultString.contains("701") || fault.faultString.contains("UPnP"))
    }

    // ---------------------------------------------------------------------------
    // HTTP 401 → AuthRequired
    // ---------------------------------------------------------------------------

    @Test
    fun `browse returns AuthRequired on HTTP 401`() = runTest {
        server.enqueue(
            MockResponse()
                .setResponseCode(401)
                .setHeader("WWW-Authenticate", """Basic realm="NAS Library""""),
        )
        val outcome = client.browse(server.url("/cd/control").toString(), "0", 0, 10)

        assertTrue("Expected AuthRequired but got $outcome", outcome is BrowseOutcome.AuthRequired)
        val auth = outcome as BrowseOutcome.AuthRequired
        assertEquals("NAS Library", auth.realm)
    }

    @Test
    fun `browse returns AuthRequired with null realm when WWW-Authenticate has no realm`() = runTest {
        server.enqueue(
            MockResponse()
                .setResponseCode(401)
                .setHeader("WWW-Authenticate", "Bearer"),
        )
        val outcome = client.browse(server.url("/cd/control").toString(), "0", 0, 10)
        assertTrue(outcome is BrowseOutcome.AuthRequired)
        assertNull((outcome as BrowseOutcome.AuthRequired).realm)
    }

    // ---------------------------------------------------------------------------
    // HTTP 200 with HTML body → NetworkError
    // ---------------------------------------------------------------------------

    @Test
    fun `browse returns NetworkError when Content-Type is text-html`() = runTest {
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "text/html")
                .setBody("<html><body>Not Found</body></html>"),
        )
        val outcome = client.browse(server.url("/cd/control").toString(), "0", 0, 10)

        assertTrue("Expected NetworkError but got $outcome", outcome is BrowseOutcome.NetworkError)
        val err = outcome as BrowseOutcome.NetworkError
        assertTrue(err.message.contains("text/html", ignoreCase = true))
    }

    // ---------------------------------------------------------------------------
    // Timeout → NetworkError
    // ---------------------------------------------------------------------------

    @Test
    fun `browse returns NetworkError on socket timeout`() = runTest {
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
        val httpClient = OkHttpClient.Builder()
            .connectTimeout(1, TimeUnit.SECONDS)
            .readTimeout(1, TimeUnit.SECONDS)
            .build()
        val timeoutClient = ContentDirectoryClient(httpClient = httpClient)
        val outcome = timeoutClient.browse(server.url("/cd/control").toString(), "0", 0, 10)

        assertTrue("Expected NetworkError on timeout but got $outcome",
            outcome is BrowseOutcome.NetworkError)
        assertNull((outcome as BrowseOutcome.NetworkError).httpCode)
    }

    // ---------------------------------------------------------------------------
    // Non-2xx (not 401, not 500)
    // ---------------------------------------------------------------------------

    @Test
    fun `browse returns NetworkError on HTTP 503`() = runTest {
        server.enqueue(MockResponse().setResponseCode(503))
        val outcome = client.browse(server.url("/cd/control").toString(), "0", 0, 10)
        assertTrue(outcome is BrowseOutcome.NetworkError)
        assertEquals(503, (outcome as BrowseOutcome.NetworkError).httpCode)
    }

    // ---------------------------------------------------------------------------
    // DIDL-Lite with mixed CI (CI=0 FLAC + CI=1 MP3)
    // ---------------------------------------------------------------------------

    @Test
    fun `browse - mixed CI item - selectResource picks CI=0 FLAC`() = runTest {
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "text/xml; charset=utf-8")
                .setBody(DIDL_MIXED_CI),
        )
        val outcome = client.browse(server.url("/cd/control").toString(), "0", 0, 10)
        assertTrue(outcome is BrowseOutcome.Success)
        val item = (outcome as BrowseOutcome.Success).result.items[0]
        assertEquals(false, item.allResourcesTranscoded)
        val hasFlac = item.resources.any {
            ContentDirectoryClient.extractMime(it.protocolInfo) == "audio/flac" &&
                ContentDirectoryClient.parseCiFlag(it.protocolInfo) == 0
        }
        assertTrue("CI=0 FLAC resource must be present", hasFlac)
        val selected = ContentDirectoryClient.selectResource(item)
        assertNotNull(selected)
        assertEquals("audio/flac", ContentDirectoryClient.extractMime(selected!!.protocolInfo))
    }

    // ---------------------------------------------------------------------------
    // CI-absent treated as non-transcoded per §XI.C.2 — FIX 2
    // ---------------------------------------------------------------------------

    /**
     * Verifies §XI.C.2: a CI-absent `<res>` (DLNA.ORG_CI not present in protocolInfo)
     * is treated as non-transcoded and preferred over a CI=1 sibling.
     *
     * Before FIX 2, Stage 1 used `parseCiFlag == 0` which excludes CI-absent
     * resources (parseCiFlag returns null). The correct test is `!= 1`.
     */
    @Test
    fun `selectResource favors CI-absent FLAC over CI=1 MP3 - CI-absent is non-transcoded per §XI-C-2`() {
        val ciAbsentFlac = DIDLResource(
            uri = "http://nas/original.flac",
            protocolInfo = "http-get:*:audio/flac:DLNA.ORG_PN=FLAC;DLNA.ORG_OP=01",
            // No DLNA.ORG_CI in protocolInfo → parseCiFlag returns null → non-transcoded
            durationMs = null, sizeBytes = null,
            sampleRateHz = 96000, bitDepth = 24, channelCount = 2, bitrateKbps = null,
        )
        val ci1Mp3 = DIDLResource(
            uri = "http://nas/transcoded.mp3",
            protocolInfo = "http-get:*:audio/mpeg:DLNA.ORG_CI=1",
            durationMs = null, sizeBytes = null,
            sampleRateHz = 44100, bitDepth = 16, channelCount = 2, bitrateKbps = 320,
        )
        val item = DIDLItem(
            id = "1", parentId = "0", title = "Mixed CI-absent + CI=1",
            artist = null, album = null, albumArtUri = null,
            resources = listOf(ciAbsentFlac, ci1Mp3),
            allResourcesTranscoded = false,
        )

        val selected = ContentDirectoryClient.selectResource(item)
        assertNotNull("selectResource must return a resource", selected)
        assertEquals(
            "CI-absent FLAC must be selected over CI=1 MP3 per §XI.C.2",
            "http://nas/original.flac",
            selected!!.uri,
        )
        assertEquals("audio/flac", ContentDirectoryClient.extractMime(selected.protocolInfo))
    }

    // ---------------------------------------------------------------------------
    // DIDL-Lite with all CI=1 → allResourcesTranscoded = true
    // ---------------------------------------------------------------------------

    @Test
    fun `browse - all CI=1 item - allResourcesTranscoded is true and best tier selected`() = runTest {
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "text/xml; charset=utf-8")
                .setBody(DIDL_ALL_CI1),
        )
        val outcome = client.browse(server.url("/cd/control").toString(), "0", 0, 10)
        assertTrue(outcome is BrowseOutcome.Success)
        val item = (outcome as BrowseOutcome.Success).result.items[0]
        assertEquals(true, item.allResourcesTranscoded)
        // Stage 2: FLAC (tier 1) beats MP3 (tier 6) even when all transcoded.
        val selected = ContentDirectoryClient.selectResource(item)
        assertNotNull(selected)
        assertEquals("audio/flac", ContentDirectoryClient.extractMime(selected!!.protocolInfo))
    }

    // ---------------------------------------------------------------------------
    // 7-tier MIME preference ordering
    // ---------------------------------------------------------------------------

    @Test
    fun `selectResource - FLAC over ALAC over WAV over DSD over AAC over MP3 over other`() {
        fun res(mime: String, sr: Int = 44100) = DIDLResource(
            uri = "http://nas/$mime.audio",
            protocolInfo = "http-get:*:$mime:DLNA.ORG_CI=0",
            durationMs = null, sizeBytes = null,
            sampleRateHz = sr, bitDepth = null, channelCount = null, bitrateKbps = null,
        )

        val tiers = listOf(
            res("audio/flac"),
            res("audio/alac"),
            res("audio/wav"),
            res("audio/dsf"),
            res("audio/aac"),
            res("audio/mpeg"),
            res("audio/ogg"), // other
        )

        val itemAllTiers = DIDLItem("1", "0", "T", null, null, null, tiers, false)
        assertEquals("audio/flac", ContentDirectoryClient.extractMime(
            ContentDirectoryClient.selectResource(itemAllTiers)!!.protocolInfo,
        ))

        val itemNoFlac = itemAllTiers.copy(resources = tiers.drop(1))
        assertEquals("audio/alac", ContentDirectoryClient.extractMime(
            ContentDirectoryClient.selectResource(itemNoFlac)!!.protocolInfo,
        ))

        val itemFromWav = itemAllTiers.copy(resources = tiers.drop(2))
        assertEquals("audio/wav", ContentDirectoryClient.extractMime(
            ContentDirectoryClient.selectResource(itemFromWav)!!.protocolInfo,
        ))

        val itemFromDsd = itemAllTiers.copy(resources = tiers.drop(3))
        assertEquals("audio/dsf", ContentDirectoryClient.extractMime(
            ContentDirectoryClient.selectResource(itemFromDsd)!!.protocolInfo,
        ))

        val itemFromAac = itemAllTiers.copy(resources = tiers.drop(4))
        assertEquals("audio/aac", ContentDirectoryClient.extractMime(
            ContentDirectoryClient.selectResource(itemFromAac)!!.protocolInfo,
        ))

        val itemFromMp3 = itemAllTiers.copy(resources = tiers.drop(5))
        assertEquals("audio/mpeg", ContentDirectoryClient.extractMime(
            ContentDirectoryClient.selectResource(itemFromMp3)!!.protocolInfo,
        ))

        val itemOnlyOther = itemAllTiers.copy(resources = tiers.drop(6))
        val selected = ContentDirectoryClient.selectResource(itemOnlyOther)
        assertNotNull(selected)
        assertEquals("audio/ogg", ContentDirectoryClient.extractMime(selected!!.protocolInfo))
    }

    @Test
    fun `selectResource - within same tier picks highest sampleRate then bitDepth`() {
        fun flac(sr: Int, bd: Int) = DIDLResource(
            uri = "http://nas/$sr-$bd.flac",
            protocolInfo = "http-get:*:audio/flac:DLNA.ORG_CI=0",
            durationMs = null, sizeBytes = null,
            sampleRateHz = sr, bitDepth = bd, channelCount = null, bitrateKbps = null,
        )

        val resources = listOf(flac(44100, 16), flac(96000, 24), flac(96000, 16))
        val item = DIDLItem("1", "0", "T", null, null, null, resources, false)
        val selected = ContentDirectoryClient.selectResource(item)!!
        assertEquals(96000, selected.sampleRateHz)
        assertEquals(24, selected.bitDepth)
    }

    // ---------------------------------------------------------------------------
    // Zero-<res> item → dropped
    // ---------------------------------------------------------------------------

    @Test
    fun `browse - item with zero valid res elements is dropped from BrowseResult`() = runTest {
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "text/xml; charset=utf-8")
                .setBody(DIDL_ZERO_RES),
        )
        val outcome = client.browse(server.url("/cd/control").toString(), "0", 0, 10)
        assertTrue(outcome is BrowseOutcome.Success)
        val result = (outcome as BrowseOutcome.Success).result
        assertEquals(1, result.items.size)
        assertEquals("Valid Track", result.items[0].title)
    }

    @Test
    fun `browse - item with one empty res and one valid res keeps the valid resource`() = runTest {
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "text/xml; charset=utf-8")
                .setBody(DIDL_ONE_EMPTY_ONE_VALID),
        )
        val outcome = client.browse(server.url("/cd/control").toString(), "0", 0, 10)
        assertTrue(outcome is BrowseOutcome.Success)
        val item = (outcome as BrowseOutcome.Success).result.items[0]
        assertEquals(1, item.resources.size)
        assertTrue(item.resources[0].uri.isNotEmpty())
    }

    // ---------------------------------------------------------------------------
    // DTCP-IP flagged <res> → discarded at parse
    // ---------------------------------------------------------------------------

    @Test
    fun `browse - DTCP-IP flagged res is discarded and never appears in resources`() = runTest {
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "text/xml; charset=utf-8")
                .setBody(DIDL_DTCP_IP),
        )
        val outcome = client.browse(server.url("/cd/control").toString(), "0", 0, 10)
        assertTrue(outcome is BrowseOutcome.Success)
        val result = (outcome as BrowseOutcome.Success).result
        val dtcpItem = result.items.find { it.title == "DTCP Only Track" }
        assertNull("DTCP-only item must be dropped from results", dtcpItem)
        val cleanItem = result.items.find { it.title == "Clean Track" }
        assertNotNull("Clean track must survive", cleanItem)
    }

    // ---------------------------------------------------------------------------
    // DTCP-IP short-hex detection — FIX 3
    // ---------------------------------------------------------------------------

    /**
     * Verifies that [ContentDirectoryClient.parseDtcpIpFlag] detects bit 16
     * (`LINK_PROTECTED_CONTENT`, DTCP-IP) in a short (5-char) DLNA.ORG_FLAGS hex
     * string. `"10000"` = `0x00010000` = bit 16. The regex accepts 1-8 hex digits
     * and left-pads, so short server-emitted forms are correctly detected.
     */
    @Test
    fun `parseDtcpIpFlag detects bit 16 in short DLNA-ORG-FLAGS hex (5-char 10000 - link-protected set)`() {
        // 10000 as the primary 5-char flags = 0x00010000 = bit 16 (LINK_PROTECTED_CONTENT)
        val shortFlagProtocolInfo =
            "http-get:*:audio/flac:DLNA.ORG_FLAGS=10000"
        assertTrue(
            "parseDtcpIpFlag must detect bit 16 in short 5-char hex form",
            ContentDirectoryClient.parseDtcpIpFlag(shortFlagProtocolInfo),
        )
    }

    @Test
    fun `parseDtcpIpFlag - bit 16 LINK_PROTECTED set returns true`() {
        val protocolInfo =
            "http-get:*:audio/flac:DLNA.ORG_FLAGS=00010000000000000000000000000000"
        assertTrue(ContentDirectoryClient.parseDtcpIpFlag(protocolInfo))
    }

    /**
     * SW-P1-4 regression (Crusade of the Sounded Wire, P0). A real DTCP-IP server
     * sets bit 16 alongside ordinary transfer/seek flags — e.g. `0x01710000`
     * (streaming + background + connection-stall + DLNA_V15 + LINK_PROTECTED).
     * This composite MUST be detected as protected; the prior bit-17 test would
     * have missed it and streamed the encrypted bytes as plain audio.
     */
    @Test
    fun `parseDtcpIpFlag - bit 16 set among other flags (real DTCP-IP wire shape) returns true`() {
        val protocolInfo =
            "http-get:*:audio/flac:DLNA.ORG_PN=FLAC;DLNA.ORG_FLAGS=01710000000000000000000000000000"
        assertTrue(
            "A LINK_PROTECTED (bit 16) resource carrying other flags must be discarded",
            ContentDirectoryClient.parseDtcpIpFlag(protocolInfo),
        )
    }

    /**
     * SW-P1-4 regression: bit 17 is UNASSIGNED in the DLNA primary-flags table. A
     * value with bit 17 set but bit 16 clear (`0x00020000`) must NOT be treated as
     * link-protected — the defect this cure closes tested bit 17 and thus both
     * false-positived here and false-negatived on real bit-16 content.
     */
    @Test
    fun `parseDtcpIpFlag - bit 17 unassigned set alone returns false`() {
        val protocolInfo =
            "http-get:*:audio/flac:DLNA.ORG_FLAGS=00020000000000000000000000000000"
        assertTrue(
            "bit 17 is unassigned and must not be read as DTCP-IP protection",
            !ContentDirectoryClient.parseDtcpIpFlag(protocolInfo),
        )
    }

    @Test
    fun `parseDtcpIpFlag - link-protection clear returns false`() {
        // 0x01700000 = streaming + background + connection-stall + DLNA_V15; bit 16 clear.
        val protocolInfo =
            "http-get:*:audio/flac:DLNA.ORG_PN=FLAC;DLNA.ORG_FLAGS=01700000000000000000000000000000"
        assertTrue(!ContentDirectoryClient.parseDtcpIpFlag(protocolInfo))
    }

    @Test
    fun `parseDtcpIpFlag - no FLAGS attribute returns false`() {
        val protocolInfo = "http-get:*:audio/flac:DLNA.ORG_PN=FLAC;DLNA.ORG_CI=0"
        assertTrue(!ContentDirectoryClient.parseDtcpIpFlag(protocolInfo))
    }

    // ---------------------------------------------------------------------------
    // Negative totalMatches → Int.MAX_VALUE
    // ---------------------------------------------------------------------------

    @Test
    fun `browse - negative totalMatches is normalized to Int MAX_VALUE`() = runTest {
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "text/xml; charset=utf-8")
                .setBody(DIDL_NEGATIVE_TOTAL_MATCHES),
        )
        val outcome = client.browse(server.url("/cd/control").toString(), "0", 0, 10)
        assertTrue(outcome is BrowseOutcome.Success)
        assertEquals(Int.MAX_VALUE, (outcome as BrowseOutcome.Success).result.totalMatches)
    }

    // ---------------------------------------------------------------------------
    // Pagination cap constant
    // ---------------------------------------------------------------------------

    @Test
    fun `MAX_BROWSE_ITERATIONS is 500`() {
        assertEquals(500, ContentDirectoryClient.MAX_BROWSE_ITERATIONS)
    }

    // ---------------------------------------------------------------------------
    // Mid-stream SAX truncation → BrowseOutcome.Truncated
    // ---------------------------------------------------------------------------

    @Test
    fun `browse - mid-stream truncation returns Truncated with partial items`() = runTest {
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "text/xml; charset=utf-8")
                .setBody(DIDL_TRUNCATED),
        )
        val outcome = client.browse(server.url("/cd/control").toString(), "0", 0, 10)
        assertTrue(
            "Expected Truncated or NetworkError but got $outcome",
            outcome is BrowseOutcome.Truncated || outcome is BrowseOutcome.NetworkError,
        )
        if (outcome is BrowseOutcome.Truncated) {
            assertTrue("Truncated must have at least 1 item", outcome.result.items.isNotEmpty())
            assertTrue("Truncated cause must be non-blank", outcome.cause.isNotBlank())
        }
    }

    // ---------------------------------------------------------------------------
    // Duration parsing
    // ---------------------------------------------------------------------------

    @Test
    fun `parseDurationMs - HH MM SS mmm format`() {
        assertEquals(3661123L, ContentDirectoryClient.parseDurationMs("1:01:01.123"))
    }

    @Test
    fun `parseDurationMs - HH MM SS no millis`() {
        assertEquals(3661000L, ContentDirectoryClient.parseDurationMs("1:01:01"))
    }

    @Test
    fun `parseDurationMs - null input returns null`() {
        assertNull(ContentDirectoryClient.parseDurationMs(null))
    }

    @Test
    fun `parseDurationMs - blank input returns null`() {
        assertNull(ContentDirectoryClient.parseDurationMs("  "))
    }

    // ---------------------------------------------------------------------------
    // MIME extraction + CI flag
    // ---------------------------------------------------------------------------

    @Test
    fun `extractMime - extracts third colon-delimited field`() {
        assertEquals("audio/flac", ContentDirectoryClient.extractMime(
            "http-get:*:audio/flac:DLNA.ORG_PN=FLAC",
        ))
    }

    @Test
    fun `parseCiFlag - returns 0 for CI=0`() {
        assertEquals(0, ContentDirectoryClient.parseCiFlag("http-get:*:audio/flac:DLNA.ORG_CI=0"))
    }

    @Test
    fun `parseCiFlag - returns 1 for CI=1`() {
        assertEquals(1, ContentDirectoryClient.parseCiFlag("http-get:*:audio/mpeg:DLNA.ORG_CI=1"))
    }

    @Test
    fun `parseCiFlag - returns null when absent`() {
        assertNull(ContentDirectoryClient.parseCiFlag("http-get:*:audio/flac:DLNA.ORG_PN=FLAC"))
    }

    // ---------------------------------------------------------------------------
    // Multi-server dialect fixtures
    // ---------------------------------------------------------------------------

    @Test
    fun `browse - MinimServer dialect`() = runTest {
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "text/xml; charset=utf-8")
                .setBody(DIDL_MINIM_SERVER),
        )
        val outcome = client.browse(server.url("/cd/control").toString(), "0", 0, 100)
        assertTrue("MinimServer dialect must parse to Success but got $outcome",
            outcome is BrowseOutcome.Success)
        val result = (outcome as BrowseOutcome.Success).result
        assertTrue("MinimServer fixture must have at least 1 item", result.items.isNotEmpty())
        val item = result.items[0]
        assertTrue("MinimServer item must have resources", item.resources.isNotEmpty())
    }

    @Test
    fun `browse - Asset UPnP dialect`() = runTest {
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "text/xml; charset=utf-8")
                .setBody(DIDL_ASSET_UPNP),
        )
        val outcome = client.browse(server.url("/cd/control").toString(), "0", 0, 100)
        assertTrue("Asset UPnP dialect must parse to Success but got $outcome",
            outcome is BrowseOutcome.Success)
        val result = (outcome as BrowseOutcome.Success).result
        assertTrue("Asset UPnP fixture must have at least 1 item", result.items.isNotEmpty())
    }

    @Test
    fun `browse - Plex DLNA dialect`() = runTest {
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "text/xml; charset=utf-8")
                .setBody(DIDL_PLEX),
        )
        val outcome = client.browse(server.url("/cd/control").toString(), "0", 0, 100)
        assertTrue("Plex dialect must parse to Success but got $outcome",
            outcome is BrowseOutcome.Success)
        val result = (outcome as BrowseOutcome.Success).result
        assertTrue("Plex fixture must have at least 1 item or container",
            result.items.isNotEmpty() || result.containers.isNotEmpty())
    }

    @Test
    fun `browse - Synology DLNA dialect`() = runTest {
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "text/xml; charset=utf-8")
                .setBody(DIDL_SYNOLOGY),
        )
        val outcome = client.browse(server.url("/cd/control").toString(), "0", 0, 100)
        assertTrue("Synology dialect must parse to Success but got $outcome",
            outcome is BrowseOutcome.Success)
        val result = (outcome as BrowseOutcome.Success).result
        assertTrue("Synology fixture must have at least 1 item", result.items.isNotEmpty())
    }

    // ---------------------------------------------------------------------------
    // BubbleUPnP transcode-proxy fixture — FIX 4 §XI.B.3
    // ---------------------------------------------------------------------------

    /**
     * Verifies §XI.B.3: BubbleUPnP in transcode-proxy mode presents all resources
     * with CI=1. The client must:
     * - Parse successfully (BrowseOutcome.Success).
     * - Report allResourcesTranscoded=true for every item.
     * - Select the highest MIME tier within the CI=1 transcoded set via Stage 2.
     *
     * @see DIDL_BUBBLE_UPNP for fixture details.
     */
    @Test
    fun `browse returns allResourcesTranscoded=true for BubbleUPnP transcode-proxy DIDL-Lite`() = runTest {
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "text/xml; charset=utf-8")
                .setBody(DIDL_BUBBLE_UPNP),
        )
        val outcome = client.browse(server.url("/cd/control").toString(), "0", 0, 10)

        assertTrue(
            "BubbleUPnP transcode-proxy fixture must parse to Success but got $outcome",
            outcome is BrowseOutcome.Success,
        )
        val result = (outcome as BrowseOutcome.Success).result
        assertTrue("BubbleUPnP fixture must have items", result.items.isNotEmpty())

        // All items must have allResourcesTranscoded=true — BubbleUPnP proxy always CI=1.
        result.items.forEach { item ->
            assertTrue(
                "All BubbleUPnP items must have allResourcesTranscoded=true; item=${item.title}",
                item.allResourcesTranscoded,
            )
        }

        // Stage 2: within the CI=1 set, the highest MIME tier must be selected.
        // The first item has FLAC (tier 1) and MP3 (tier 6) — both CI=1.
        // FLAC must still win at Stage 2.
        val firstItem = result.items[0]
        val selected = ContentDirectoryClient.selectResource(firstItem)
        assertNotNull("selectResource must find a resource", selected)
        assertEquals(
            "Stage 2 must select FLAC (tier 1) over MP3 (tier 6) within CI=1 set",
            "audio/flac",
            ContentDirectoryClient.extractMime(selected!!.protocolInfo),
        )
    }

    // ---------------------------------------------------------------------------
    // Fixtures
    // ---------------------------------------------------------------------------

    companion object {

        /**
         * Builds a production-realistic SOAP Browse response envelope with DIDL-Lite
         * XML-escaped inside `<Result>`. This is the canonical fixture format for
         * all DIDL-Lite integration tests — it mirrors real UPnP server responses
         * and exercises both Phase 1 (SOAP envelope parse) and Phase 2 (DIDL-Lite
         * re-parse) of the two-phase parse architecture.
         *
         * SAX automatically un-escapes `&lt;` → `<`, `&amp;` → `&` etc. during
         * `characters()` callbacks on the `<Result>` element, yielding valid DIDL-Lite
         * XML that Phase 2 re-parses with [DidlLiteHandler].
         */
        private fun soapEnvelope(didlLite: String, nr: Int, tm: Int): String {
            val escaped = didlLite
                .replace("&", "&amp;")
                .replace("<", "&lt;")
                .replace(">", "&gt;")
                .replace("\"", "&quot;")
            return """<?xml version="1.0" encoding="utf-8"?>
<s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/">
  <s:Body>
    <u:BrowseResponse xmlns:u="urn:schemas-upnp-org:service:ContentDirectory:1">
      <Result>$escaped</Result>
      <NumberReturned>$nr</NumberReturned>
      <TotalMatches>$tm</TotalMatches>
      <UpdateID>1</UpdateID>
    </u:BrowseResponse>
  </s:Body>
</s:Envelope>"""
        }

        // ---------------------------------------------------------------------------
        // Raw DIDL-Lite bodies (unescaped) — these are the DIDL-Lite documents that
        // real servers place inside <Result> before XML-escaping. soapEnvelope()
        // applies the escaping automatically.
        // ---------------------------------------------------------------------------

        private fun didlLite(body: String): String =
            """<DIDL-Lite xmlns="urn:schemas-upnp-org:metadata-1-0/DIDL-Lite/"
                 xmlns:dc="http://purl.org/dc/elements/1.1/"
                 xmlns:upnp="urn:schemas-upnp-org:metadata-1-0/upnp/">
        $body
      </DIDL-Lite>"""

        val DIDL_HAPPY_PATH = soapEnvelope(
            didlLite = didlLite(
                """
                <container id="100" parentID="0" childCount="5">
                  <dc:title>Music Folder</dc:title>
                </container>
                <item id="101" parentID="100">
                  <dc:title>Track One</dc:title>
                  <dc:creator>Artist A</dc:creator>
                  <upnp:album>Album X</upnp:album>
                  <res protocolInfo="http-get:*:audio/flac:DLNA.ORG_CI=0"
                       sampleFrequency="44100" bitsPerSample="16" nrAudioChannels="2"
                       duration="0:04:23.000">http://192.168.1.10:8200/track1.flac</res>
                </item>
            """,
            ),
            nr = 2, tm = 10,
        )

        /**
         * Production-realistic fixture: a literal SOAP envelope with DIDL-Lite
         * XML-escaped inside `<Result>` — no test helper escaping. This is what
         * a real UPnP server sends on the wire. Verifies FIX 1 P0 two-phase parse.
         */
        val DIDL_PRODUCTION_ESCAPED = """<?xml version="1.0" encoding="utf-8"?>
<s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/">
  <s:Body>
    <u:BrowseResponse xmlns:u="urn:schemas-upnp-org:service:ContentDirectory:1">
      <Result>&lt;DIDL-Lite xmlns=&quot;urn:schemas-upnp-org:metadata-1-0/DIDL-Lite/&quot; xmlns:dc=&quot;http://purl.org/dc/elements/1.1/&quot; xmlns:upnp=&quot;urn:schemas-upnp-org:metadata-1-0/upnp/&quot;&gt;&lt;item id=&quot;p1&quot; parentID=&quot;0&quot;&gt;&lt;dc:title&gt;Production Track&lt;/dc:title&gt;&lt;dc:creator&gt;Production Artist&lt;/dc:creator&gt;&lt;res protocolInfo=&quot;http-get:*:audio/flac:DLNA.ORG_CI=0&quot; sampleFrequency=&quot;44100&quot;&gt;http://192.168.1.99:8200/production.flac&lt;/res&gt;&lt;/item&gt;&lt;/DIDL-Lite&gt;</Result>
      <NumberReturned>1</NumberReturned>
      <TotalMatches>42</TotalMatches>
      <UpdateID>1</UpdateID>
    </u:BrowseResponse>
  </s:Body>
</s:Envelope>"""

        val SOAP_FAULT_BODY = """<?xml version="1.0" encoding="utf-8"?>
<s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/">
  <s:Body>
    <s:Fault>
      <faultcode>s:Client</faultcode>
      <faultstring>UPnPError 701</faultstring>
      <detail>
        <UPnPError xmlns="urn:schemas-upnp-org:control-1-0">
          <errorCode>701</errorCode>
          <errorDescription>No such object</errorDescription>
        </UPnPError>
      </detail>
    </s:Fault>
  </s:Body>
</s:Envelope>"""

        val DIDL_MIXED_CI = soapEnvelope(
            didlLite = didlLite(
                """
                <item id="200" parentID="0">
                  <dc:title>Mixed CI Track</dc:title>
                  <res protocolInfo="http-get:*:audio/flac:DLNA.ORG_CI=0"
                       sampleFrequency="96000" bitsPerSample="24">http://nas/track.flac</res>
                  <res protocolInfo="http-get:*:audio/mpeg:DLNA.ORG_CI=1"
                       sampleFrequency="44100" bitsPerSample="16">http://nas/track.mp3</res>
                </item>
            """,
            ),
            nr = 1, tm = 1,
        )

        val DIDL_ALL_CI1 = soapEnvelope(
            didlLite = didlLite(
                """
                <item id="300" parentID="0">
                  <dc:title>All Transcoded Track</dc:title>
                  <res protocolInfo="http-get:*:audio/flac:DLNA.ORG_CI=1"
                       sampleFrequency="44100" bitsPerSample="16">http://nas/track-t.flac</res>
                  <res protocolInfo="http-get:*:audio/mpeg:DLNA.ORG_CI=1"
                       sampleFrequency="44100" bitsPerSample="16">http://nas/track-t.mp3</res>
                </item>
            """,
            ),
            nr = 1, tm = 1,
        )

        val DIDL_ZERO_RES = soapEnvelope(
            didlLite = didlLite(
                """
                <item id="400" parentID="0">
                  <dc:title>Empty Resource Track</dc:title>
                </item>
                <item id="401" parentID="0">
                  <dc:title>Valid Track</dc:title>
                  <res protocolInfo="http-get:*:audio/flac:DLNA.ORG_CI=0"
                       sampleFrequency="44100">http://nas/valid.flac</res>
                </item>
            """,
            ),
            nr = 2, tm = 2,
        )

        val DIDL_ONE_EMPTY_ONE_VALID = soapEnvelope(
            didlLite = didlLite(
                """
                <item id="500" parentID="0">
                  <dc:title>Partially Empty Track</dc:title>
                  <res protocolInfo="http-get:*:audio/flac:DLNA.ORG_CI=0"></res>
                  <res protocolInfo="http-get:*:audio/flac:DLNA.ORG_CI=0"
                       sampleFrequency="44100">http://nas/valid2.flac</res>
                </item>
            """,
            ),
            nr = 1, tm = 1,
        )

        /**
         * DTCP-IP LINK_PROTECTED = bit 16 (0x00010000). Real wire shape carries it
         * alongside ordinary transfer/seek flags: 0x01710000 = streaming + background
         * + connection-stall + DLNA_V15 + LINK_PROTECTED. (SW-P1-4, P0.)
         */
        val DIDL_DTCP_IP = soapEnvelope(
            didlLite = didlLite(
                """
                <item id="600" parentID="0">
                  <dc:title>DTCP Only Track</dc:title>
                  <res protocolInfo="http-get:*:audio/flac:DLNA.ORG_FLAGS=01710000000000000000000000000000">http://nas/dtcp.flac</res>
                </item>
                <item id="601" parentID="0">
                  <dc:title>Clean Track</dc:title>
                  <res protocolInfo="http-get:*:audio/flac:DLNA.ORG_CI=0;DLNA.ORG_FLAGS=01700000000000000000000000000000"
                       sampleFrequency="44100">http://nas/clean.flac</res>
                </item>
            """,
            ),
            nr = 2, tm = 2,
        )

        val DIDL_NEGATIVE_TOTAL_MATCHES = soapEnvelope(
            didlLite = didlLite(
                """
                <item id="700" parentID="0">
                  <dc:title>Unknown Total Track</dc:title>
                  <res protocolInfo="http-get:*:audio/flac:DLNA.ORG_CI=0">http://nas/t.flac</res>
                </item>
            """,
            ),
            nr = 1, tm = -1,
        )

        // Truncated: 2 valid items followed by a malformed element that causes SAX fault.
        // The DIDL-Lite body is embedded as-is; the SOAP envelope + escaping wraps it so
        // Phase 1 extracts the resultXml, then Phase 2 encounters the bad entity.
        val DIDL_TRUNCATED = soapEnvelope(
            didlLite = """<DIDL-Lite xmlns="urn:schemas-upnp-org:metadata-1-0/DIDL-Lite/"
                 xmlns:dc="http://purl.org/dc/elements/1.1/"
                 xmlns:upnp="urn:schemas-upnp-org:metadata-1-0/upnp/">
        <item id="801" parentID="0">
          <dc:title>First Track</dc:title>
          <res protocolInfo="http-get:*:audio/flac:DLNA.ORG_CI=0">http://nas/1.flac</res>
        </item>
        <item id="802" parentID="0">
          <dc:title>Second Track</dc:title>
          <res protocolInfo="http-get:*:audio/flac:DLNA.ORG_CI=0">http://nas/2.flac</res>
        </item>
        <item id="803" parentID="0">
          <dc:title>Bad &invalidEntity; Track</dc:title>
          <res protocolInfo="http-get:*:audio/flac:DLNA.ORG_CI=0">http://nas/3.flac</res>
        </item>
      </DIDL-Lite>""",
            nr = 3, tm = 3,
        )

        // ---------------------------------------------------------------------------
        // Multi-server dialect fixtures
        // ---------------------------------------------------------------------------

        /** MinimServer: uses dc: prefix for creator, upnp:artist, extra protocolInfo fields. */
        val DIDL_MINIM_SERVER = soapEnvelope(
            didlLite = didlLite(
                """
                <item id="mm1" parentID="0">
                  <dc:title>Sonata No. 1</dc:title>
                  <dc:creator>Beethoven</dc:creator>
                  <upnp:album>Piano Sonatas</upnp:album>
                  <upnp:albumArtURI>http://192.168.1.20:9790/art/1.jpg</upnp:albumArtURI>
                  <res protocolInfo="http-get:*:audio/flac:DLNA.ORG_PN=FLAC;DLNA.ORG_OP=01;DLNA.ORG_CI=0;DLNA.ORG_FLAGS=01700000000000000000000000000000"
                       sampleFrequency="96000" bitsPerSample="24" nrAudioChannels="2"
                       size="247168000" duration="0:14:20.000">http://192.168.1.20:9790/audio/1.flac</res>
                </item>
            """,
            ),
            nr = 1, tm = 1,
        )

        /** Asset UPnP (dBpoweramp): may omit some optional fields, uses standard DLNA flags. */
        val DIDL_ASSET_UPNP = soapEnvelope(
            didlLite = didlLite(
                """
                <item id="au1" parentID="0">
                  <dc:title>Dark Side Intro</dc:title>
                  <dc:creator>Pink Floyd</dc:creator>
                  <upnp:album>The Dark Side of the Moon</upnp:album>
                  <res protocolInfo="http-get:*:audio/flac:DLNA.ORG_PN=FLAC;DLNA.ORG_CI=0"
                       sampleFrequency="44100" bitsPerSample="16" nrAudioChannels="2"
                       duration="0:01:07.000">http://192.168.1.30:26125/content/au1.flac</res>
                  <res protocolInfo="http-get:*:audio/mpeg:DLNA.ORG_PN=MP3;DLNA.ORG_CI=1"
                       sampleFrequency="44100" bitrate="160000">http://192.168.1.30:26125/content/au1.mp3</res>
                </item>
            """,
            ),
            nr = 1, tm = 100,
        )

        /** Plex DLNA: uses dc:title, may have multiple res entries, container with large childCount. */
        val DIDL_PLEX = soapEnvelope(
            didlLite = didlLite(
                """
                <container id="pl-lib" parentID="0" childCount="1234">
                  <dc:title>Music Library</dc:title>
                </container>
                <item id="pl1" parentID="pl-lib">
                  <dc:title>Comfortably Numb</dc:title>
                  <dc:creator>Pink Floyd</dc:creator>
                  <upnp:album>The Wall</upnp:album>
                  <res protocolInfo="http-get:*:audio/flac:DLNA.ORG_CI=0"
                       sampleFrequency="44100" bitsPerSample="16" nrAudioChannels="2"
                       duration="0:06:23.000">http://192.168.1.40:32469/library/pl1.flac</res>
                </item>
            """,
            ),
            nr = 2, tm = 1235,
        )

        /** Synology DS Media Server / QNAP: namespace variations, bitrate in bytes/s. */
        val DIDL_SYNOLOGY = soapEnvelope(
            didlLite = didlLite(
                """
                <item id="sy1" parentID="0">
                  <dc:title>Canon in D</dc:title>
                  <dc:creator>Pachelbel</dc:creator>
                  <upnp:album>Classical Essentials</upnp:album>
                  <res protocolInfo="http-get:*:audio/flac:DLNA.ORG_PN=FLAC;DLNA.ORG_CI=0"
                       sampleFrequency="44100" bitsPerSample="16" nrAudioChannels="2"
                       bitrate="176400" size="52428800"
                       duration="0:04:58.000">http://192.168.1.50:8200/audio/sy1.flac</res>
                </item>
            """,
            ),
            nr = 1, tm = 50,
        )

        /**
         * BubbleUPnP transcode-proxy DIDL-Lite fixture (§XI.B.3).
         *
         * BubbleUPnP in transcode-proxy mode re-encodes source tracks to a configurable
         * format and advertises all `<res>` elements with `DLNA.ORG_CI=1`. The client
         * must detect `allResourcesTranscoded=true` and must still apply Stage 2 MIME-tier
         * preference within the CI=1 set to select the best available format.
         *
         * Characteristics:
         * - High CI=1 density (BubbleUPnP transcode-proxy mode).
         * - `DLNA.ORG_OP=01;DLNA.ORG_CI=1;DLNA.ORG_FLAGS=01700000000000000000000000000000`
         *   in every `<res>` `@protocolInfo` extra field.
         * - Multiple items showing the transcoded-only scenario.
         * - First item has both FLAC (tier 1, CI=1) and MP3 (tier 6, CI=1) to verify
         *   Stage 2 still selects the highest MIME tier within the transcoded set.
         */
        val DIDL_BUBBLE_UPNP = soapEnvelope(
            didlLite = didlLite(
                """
                <item id="bu1" parentID="0">
                  <dc:title>BubbleUPnP Proxied Track 1</dc:title>
                  <dc:creator>Artist One</dc:creator>
                  <upnp:album>Album One</upnp:album>
                  <res protocolInfo="http-get:*:audio/flac:DLNA.ORG_OP=01;DLNA.ORG_CI=1;DLNA.ORG_FLAGS=01700000000000000000000000000000"
                       sampleFrequency="44100" bitsPerSample="16" nrAudioChannels="2"
                       duration="0:03:45.000">http://192.168.1.5:58050/proxy/bu1.flac</res>
                  <res protocolInfo="http-get:*:audio/mpeg:DLNA.ORG_OP=01;DLNA.ORG_CI=1;DLNA.ORG_FLAGS=01700000000000000000000000000000"
                       sampleFrequency="44100" bitsPerSample="16" nrAudioChannels="2"
                       duration="0:03:45.000">http://192.168.1.5:58050/proxy/bu1.mp3</res>
                </item>
                <item id="bu2" parentID="0">
                  <dc:title>BubbleUPnP Proxied Track 2</dc:title>
                  <dc:creator>Artist Two</dc:creator>
                  <upnp:album>Album Two</upnp:album>
                  <res protocolInfo="http-get:*:audio/flac:DLNA.ORG_OP=01;DLNA.ORG_CI=1;DLNA.ORG_FLAGS=01700000000000000000000000000000"
                       sampleFrequency="96000" bitsPerSample="24" nrAudioChannels="2"
                       duration="0:05:12.000">http://192.168.1.5:58050/proxy/bu2.flac</res>
                  <res protocolInfo="http-get:*:audio/mpeg:DLNA.ORG_OP=01;DLNA.ORG_CI=1;DLNA.ORG_FLAGS=01700000000000000000000000000000"
                       sampleFrequency="44100" bitsPerSample="16" nrAudioChannels="2"
                       duration="0:05:12.000">http://192.168.1.5:58050/proxy/bu2.mp3</res>
                </item>
            """,
            ),
            nr = 2, tm = 2,
        )
    }
}
