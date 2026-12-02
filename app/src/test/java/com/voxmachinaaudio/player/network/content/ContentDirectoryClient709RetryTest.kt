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
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.TimeUnit

/**
 * Unit tests for the Charitable Wire H2 single-retry path (Risen Wire Gate 3):
 * on UPnP error 709 ("Unsupported or invalid sort criteria") from a Browse issued
 * with empty `<SortCriteria>`, [ContentDirectoryClient.browse] retries exactly once
 * with `<SortCriteria>+dc:title</SortCriteria>`.
 *
 * Charitable Wire Gate 2 invariants:
 * 1. Single retry on 709; second-attempt fault propagates as [BrowseOutcome.Fault];
 *    never a loop.
 * 2. The retry preserves all other Browse arguments byte-identically
 *    (ObjectID, BrowseFlag, Filter, StartingIndex, RequestedCount).
 * 3. A successful retry response parses through the same two-phase DIDL-Lite path —
 *    indistinguishable from a first-attempt success.
 *
 * MockWebServer suite (house idiom, sibling of [ContentDirectoryClientTest]).
 */
class ContentDirectoryClient709RetryTest {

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
    // Retry path — 709 then success
    // ---------------------------------------------------------------------------

    @Test
    fun `709 on empty SortCriteria triggers exactly one retry with +dc-title and returns Success`() = runTest {
        server.enqueue(soapFault709())
        server.enqueue(didlSuccess())

        val outcome = client.browse(server.url("/cd/control").toString(), "0", 0, 10)

        assertTrue("Retry after 709 must yield Success but got $outcome", outcome is BrowseOutcome.Success)
        val result = (outcome as BrowseOutcome.Success).result
        assertEquals("Two-phase parse must produce the item from the retry response", 1, result.items.size)
        assertEquals("Retry Track", result.items[0].title)

        assertEquals("Exactly two requests: first attempt + one retry", 2, server.requestCount)
        val firstBody = server.takeRequest().body.readUtf8()
        val retryBody = server.takeRequest().body.readUtf8()
        assertTrue(
            "First attempt must carry empty SortCriteria",
            firstBody.contains("<SortCriteria></SortCriteria>"),
        )
        assertTrue(
            "Retry must carry the +dc:title fallback",
            retryBody.contains("<SortCriteria>+dc:title</SortCriteria>"),
        )
    }

    @Test
    fun `retry preserves all other Browse arguments byte-identically`() = runTest {
        server.enqueue(soapFault709())
        server.enqueue(didlSuccess())

        client.browse(server.url("/cd/control").toString(), "music/albums", 40, 25)

        val firstBody = server.takeRequest().body.readUtf8()
        val retryBody = server.takeRequest().body.readUtf8()
        // Invariant 2: the two envelopes differ in the SortCriteria element ONLY.
        assertEquals(
            "Retry envelope must be byte-identical to the first outside <SortCriteria>",
            firstBody.replace("<SortCriteria></SortCriteria>", "<SortCriteria>+dc:title</SortCriteria>"),
            retryBody,
        )
        for (fragment in listOf(
            "<ObjectID>music/albums</ObjectID>",
            "<BrowseFlag>BrowseDirectChildren</BrowseFlag>",
            "<Filter>*</Filter>",
            "<StartingIndex>40</StartingIndex>",
            "<RequestedCount>25</RequestedCount>",
        )) {
            assertTrue("Retry must preserve $fragment", retryBody.contains(fragment))
        }
    }

    // ---------------------------------------------------------------------------
    // Single retry — never a loop
    // ---------------------------------------------------------------------------

    @Test
    fun `second 709 propagates as Fault — exactly two requests, never a loop`() = runTest {
        server.enqueue(soapFault709())
        server.enqueue(soapFault709())

        val outcome = client.browse(server.url("/cd/control").toString(), "0", 0, 10)

        assertTrue("Second-attempt 709 must propagate as Fault but got $outcome", outcome is BrowseOutcome.Fault)
        assertEquals(709, (outcome as BrowseOutcome.Fault).upnpErrorCode)
        assertEquals("No third attempt is ever issued", 2, server.requestCount)
    }

    @Test
    fun `non-709 fault does not trigger a retry`() = runTest {
        server.enqueue(soapFault(code = 701, description = "No such object"))

        val outcome = client.browse(server.url("/cd/control").toString(), "0", 0, 10)

        assertTrue("701 must propagate as Fault", outcome is BrowseOutcome.Fault)
        assertEquals(701, (outcome as BrowseOutcome.Fault).upnpErrorCode)
        assertEquals("Only 709 is retried — 701 must not produce a second request", 1, server.requestCount)
    }

    @Test
    fun `fault without UPnPError code does not trigger a retry`() = runTest {
        server.enqueue(
            MockResponse()
                .setResponseCode(500)
                .setHeader("Content-Type", "text/xml; charset=utf-8")
                .setBody(
                    """<?xml version="1.0" encoding="utf-8"?>
<s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/">
  <s:Body>
    <s:Fault>
      <faultcode>s:Client</faultcode>
      <faultstring>Generic fault, no UPnPError detail</faultstring>
    </s:Fault>
  </s:Body>
</s:Envelope>""",
                ),
        )

        val outcome = client.browse(server.url("/cd/control").toString(), "0", 0, 10)

        assertTrue(outcome is BrowseOutcome.Fault)
        assertEquals("No numeric code means no 709 match — no retry", 1, server.requestCount)
    }

    @Test
    fun `success on first attempt issues a single request with empty SortCriteria`() = runTest {
        server.enqueue(didlSuccess())

        val outcome = client.browse(server.url("/cd/control").toString(), "0", 0, 10)

        assertTrue(outcome is BrowseOutcome.Success)
        assertEquals("Conformant servers pay zero extra round-trips", 1, server.requestCount)
        val body = server.takeRequest().body.readUtf8()
        assertTrue("First attempt always sends empty SortCriteria", body.contains("<SortCriteria></SortCriteria>"))
        assertFalse("The fallback must not appear on the first attempt", body.contains("+dc:title"))
    }

    // ---------------------------------------------------------------------------
    // Constants
    // ---------------------------------------------------------------------------

    @Test
    fun `H2 constants match the ContentDirectory sort-criteria contract`() {
        assertEquals(709, ContentDirectoryClient.UPNP_ERROR_INVALID_SORT_CRITERIA)
        assertEquals("+dc:title", ContentDirectoryClient.SORT_CRITERIA_FALLBACK)
    }

    // ---------------------------------------------------------------------------
    // Fixtures
    // ---------------------------------------------------------------------------

    private fun soapFault709(): MockResponse =
        soapFault(code = 709, description = "Unsupported or invalid sort criteria")

    private fun soapFault(code: Int, description: String): MockResponse = MockResponse()
        .setResponseCode(500)
        .setHeader("Content-Type", "text/xml; charset=utf-8")
        .setBody(
            """<?xml version="1.0" encoding="utf-8"?>
<s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/">
  <s:Body>
    <s:Fault>
      <faultcode>s:Client</faultcode>
      <faultstring>UPnPError</faultstring>
      <detail>
        <UPnPError xmlns="urn:schemas-upnp-org:control-1-0">
          <errorCode>$code</errorCode>
          <errorDescription>$description</errorDescription>
        </UPnPError>
      </detail>
    </s:Fault>
  </s:Body>
</s:Envelope>""",
        )

    /** Minimal valid SOAP Browse response with one item, DIDL-Lite escaped in `<Result>`. */
    private fun didlSuccess(): MockResponse {
        val didl = """<DIDL-Lite xmlns="urn:schemas-upnp-org:metadata-1-0/DIDL-Lite/" """ +
            """xmlns:dc="http://purl.org/dc/elements/1.1/" """ +
            """xmlns:upnp="urn:schemas-upnp-org:metadata-1-0/upnp/">""" +
            """<item id="1" parentID="0" restricted="1">""" +
            """<dc:title>Retry Track</dc:title>""" +
            """<upnp:class>object.item.audioItem.musicTrack</upnp:class>""" +
            """<res protocolInfo="http-get:*:audio/flac:*">http://192.168.1.20:8200/retry.flac</res>""" +
            """</item></DIDL-Lite>"""
        val escaped = didl
            .replace("&", "&amp;")
            .replace("<", "&lt;")
            .replace(">", "&gt;")
        return MockResponse()
            .setResponseCode(200)
            .setHeader("Content-Type", "text/xml; charset=utf-8")
            .setBody(
                """<?xml version="1.0" encoding="utf-8"?>
<s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/">
  <s:Body>
    <u:BrowseResponse xmlns:u="urn:schemas-upnp-org:service:ContentDirectory:1">
      <Result>$escaped</Result>
      <NumberReturned>1</NumberReturned>
      <TotalMatches>1</TotalMatches>
      <UpdateID>1</UpdateID>
    </u:BrowseResponse>
  </s:Body>
</s:Envelope>""",
            )
    }
}
