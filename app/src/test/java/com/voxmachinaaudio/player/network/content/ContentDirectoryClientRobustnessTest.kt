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
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.TimeUnit

/**
 * Robustness-wave tests for [ContentDirectoryClient] (R-1 / R-7 / R-10).
 *
 * - R-1: oversized SOAP bodies (success and fault paths) are refused with a
 *   typed [BrowseOutcome.NetworkError] carrying the size-ceiling reason —
 *   never buffered whole on the server's say-so.
 * - R-7: a server that reports N objects while its Result decodes to zero DIDL
 *   object elements yields [BrowseOutcome.Truncated] (silent empty library
 *   cure); a SOAP fault under HTTP 200 yields the typed [BrowseOutcome.Fault].
 * - R-10: negative durations parse as absent.
 */
class ContentDirectoryClientRobustnessTest {

    private lateinit var server: MockWebServer
    private lateinit var client: ContentDirectoryClient

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        client = ContentDirectoryClient(
            httpClient = OkHttpClient.Builder()
                .connectTimeout(5, TimeUnit.SECONDS)
                .readTimeout(30, TimeUnit.SECONDS)
                .build(),
        )
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    private suspend fun browse(): BrowseOutcome = client.browse(
        controlUrl = server.url("/cd/control").toString(),
        containerId = "0",
        startingIndex = 0,
        requestedCount = 200,
    )

    // ---------------------------------------------------------------------------
    // R-1 — body-size ceilings
    // ---------------------------------------------------------------------------

    @Test
    fun `oversized 200 browse body is refused with a typed size-ceiling NetworkError`() = runTest {
        // 9 MiB body — over the 8 MiB XML ceiling. The breach fires before any
        // parse, so the content is irrelevant; only the size matters.
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "text/xml; charset=utf-8")
                .setBody("x".repeat(9 * 1024 * 1024)),
        )

        val outcome = browse()

        assertTrue("Expected NetworkError but got $outcome", outcome is BrowseOutcome.NetworkError)
        val error = outcome as BrowseOutcome.NetworkError
        assertTrue(
            "message must name the size ceiling, got: ${error.message}",
            error.message.contains("size ceiling"),
        )
        assertEquals(200, error.httpCode)
    }

    @Test
    fun `oversized 500 fault body is refused with a typed size-ceiling NetworkError`() = runTest {
        server.enqueue(
            MockResponse()
                .setResponseCode(500)
                .setHeader("Content-Type", "text/xml; charset=utf-8")
                .setBody("x".repeat(9 * 1024 * 1024)),
        )

        val outcome = browse()

        assertTrue("Expected NetworkError but got $outcome", outcome is BrowseOutcome.NetworkError)
        assertTrue((outcome as BrowseOutcome.NetworkError).message.contains("size ceiling"))
    }

    @Test
    fun `at-size browse body under the ceiling still succeeds`() = runTest {
        // A normal-size valid envelope proves the bounded read is transparent
        // on the healthy path (the boundary itself is pinned in BoundedBodyTest).
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "text/xml; charset=utf-8")
                .setBody(browseResponseEnvelope(escapedDidl = ONE_ITEM_DIDL, numberReturned = 1)),
        )

        val outcome = browse()

        assertTrue("Expected Success but got $outcome", outcome is BrowseOutcome.Success)
        assertEquals(1, (outcome as BrowseOutcome.Success).result.items.size)
    }

    // ---------------------------------------------------------------------------
    // R-7 — zero-parse honesty
    // ---------------------------------------------------------------------------

    @Test
    fun `numberReturned greater than zero with zero parsed objects yields Truncated not empty Success`() = runTest {
        // Valid-but-empty DIDL with NumberReturned=5: the server claims objects
        // its Result never carried as elements — previously a silent Success(empty).
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "text/xml; charset=utf-8")
                .setBody(browseResponseEnvelope(escapedDidl = EMPTY_DIDL, numberReturned = 5)),
        )

        val outcome = browse()

        assertTrue("Expected Truncated but got $outcome", outcome is BrowseOutcome.Truncated)
        val truncated = outcome as BrowseOutcome.Truncated
        assertTrue(
            "cause must name the honest discrepancy, got: ${truncated.cause}",
            truncated.cause.contains("5 objects") && truncated.cause.contains("none were parseable"),
        )
        assertTrue(truncated.result.items.isEmpty())
    }

    @Test
    fun `legitimately empty page with numberReturned zero stays Success`() = runTest {
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "text/xml; charset=utf-8")
                .setBody(browseResponseEnvelope(escapedDidl = EMPTY_DIDL, numberReturned = 0)),
        )

        val outcome = browse()

        assertTrue("Expected Success but got $outcome", outcome is BrowseOutcome.Success)
    }

    @Test
    fun `filtered-to-empty page with objects observed stays Success -- filters are not parse failures`() = runTest {
        // One video item: numberReturned=1, the element PARSED but the audio
        // filter dropped it — an honest empty page, not a zero-parse lie.
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "text/xml; charset=utf-8")
                .setBody(browseResponseEnvelope(escapedDidl = ONE_VIDEO_DIDL, numberReturned = 1)),
        )

        val outcome = browse()

        assertTrue("Expected Success but got $outcome", outcome is BrowseOutcome.Success)
        assertTrue((outcome as BrowseOutcome.Success).result.items.isEmpty())
    }

    @Test
    fun `SOAP fault under HTTP 200 yields the typed Fault outcome`() = runTest {
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "text/xml; charset=utf-8")
                .setBody(FAULT_ENVELOPE),
        )

        val outcome = browse()

        assertTrue("Expected Fault but got $outcome", outcome is BrowseOutcome.Fault)
        assertEquals(701, (outcome as BrowseOutcome.Fault).upnpErrorCode)
    }

    // ---------------------------------------------------------------------------
    // R-10 — duration clamp
    // ---------------------------------------------------------------------------

    @Test
    fun `parseDurationMs refuses a negative result and accepts a positive one`() {
        assertNull(ContentDirectoryClient.parseDurationMs("-1:00:00"))
        assertEquals(5_000L, ContentDirectoryClient.parseDurationMs("0:00:05"))
    }

    // ---------------------------------------------------------------------------
    // Fixtures
    // ---------------------------------------------------------------------------

    private fun browseResponseEnvelope(escapedDidl: String, numberReturned: Int): String =
        """<?xml version="1.0" encoding="utf-8"?>
<s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/">
  <s:Body>
    <u:BrowseResponse xmlns:u="urn:schemas-upnp-org:service:ContentDirectory:1">
      <Result>$escapedDidl</Result>
      <NumberReturned>$numberReturned</NumberReturned>
      <TotalMatches>$numberReturned</TotalMatches>
      <UpdateID>1</UpdateID>
    </u:BrowseResponse>
  </s:Body>
</s:Envelope>"""

    private companion object {
        const val EMPTY_DIDL =
            "&lt;DIDL-Lite xmlns=\"urn:schemas-upnp-org:metadata-1-0/DIDL-Lite/\"&gt;&lt;/DIDL-Lite&gt;"

        const val ONE_ITEM_DIDL =
            "&lt;DIDL-Lite xmlns=\"urn:schemas-upnp-org:metadata-1-0/DIDL-Lite/\" " +
                "xmlns:dc=\"http://purl.org/dc/elements/1.1/\"&gt;" +
                "&lt;item id=\"1\" parentID=\"0\"&gt;&lt;dc:title&gt;T&lt;/dc:title&gt;" +
                "&lt;res protocolInfo=\"http-get:*:audio/flac:*\"&gt;http://nas/a.flac&lt;/res&gt;" +
                "&lt;/item&gt;&lt;/DIDL-Lite&gt;"

        const val ONE_VIDEO_DIDL =
            "&lt;DIDL-Lite xmlns=\"urn:schemas-upnp-org:metadata-1-0/DIDL-Lite/\" " +
                "xmlns:dc=\"http://purl.org/dc/elements/1.1/\" " +
                "xmlns:upnp=\"urn:schemas-upnp-org:metadata-1-0/upnp/\"&gt;" +
                "&lt;item id=\"1\" parentID=\"0\"&gt;&lt;dc:title&gt;M&lt;/dc:title&gt;" +
                "&lt;upnp:class&gt;object.item.videoItem&lt;/upnp:class&gt;" +
                "&lt;res protocolInfo=\"http-get:*:video/mp4:*\"&gt;http://nas/m.mp4&lt;/res&gt;" +
                "&lt;/item&gt;&lt;/DIDL-Lite&gt;"

        val FAULT_ENVELOPE = """<?xml version="1.0" encoding="utf-8"?>
<s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/">
  <s:Body>
    <s:Fault>
      <faultcode>s:Client</faultcode>
      <faultstring>UPnPError</faultstring>
      <detail>
        <UPnPError xmlns="urn:schemas-upnp-org:control-1-0">
          <errorCode>701</errorCode>
          <errorDescription>No such object</errorDescription>
        </UPnPError>
      </detail>
    </s:Fault>
  </s:Body>
</s:Envelope>"""
    }
}
