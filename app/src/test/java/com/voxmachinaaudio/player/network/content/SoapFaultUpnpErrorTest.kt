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
 * Tests for UPnP error code extraction from SOAP fault bodies (WL-9 / UDA §3.2.5).
 *
 * Verifies [SoapFaultHandler]'s `<UPnPError>` extraction and [BrowseOutcome.Fault]'s
 * [userMessage] mapping through the full [ContentDirectoryClient.browse] path.
 *
 * **Invariant WL-9:** SOAP faults with `<detail>/<UPnPError>` extract numeric
 * `errorCode` + string `errorDescription` per UDA §3.2.5. UPnP error codes map to
 * user-readable diagnostic strings via [userMessage].
 */
class SoapFaultUpnpErrorTest {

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
    // WL-9 — errorCode 720 extraction + mapped userMessage
    // ---------------------------------------------------------------------------

    @Test
    fun `SOAP fault with UPnPError 720 extracts errorCode and maps to user message`() = runTest {
        server.enqueue(
            MockResponse()
                .setResponseCode(500)
                .setHeader("Content-Type", "text/xml; charset=utf-8")
                .setBody(SOAP_FAULT_720),
        )
        val outcome = client.browse(server.url("/cd/control").toString(), "0", 0, 10)

        assertTrue("Expected Fault but got $outcome", outcome is BrowseOutcome.Fault)
        val fault = outcome as BrowseOutcome.Fault
        assertEquals("upnpErrorCode must be 720", 720, fault.upnpErrorCode)
        assertEquals(
            "upnpErrorDescription must match server value",
            "Cannot process the request",
            fault.upnpErrorDescription,
        )
        assertEquals(
            "userMessage must map 720 to the prescribed string",
            "The server cannot process this folder.",
            fault.userMessage(),
        )
    }

    // ---------------------------------------------------------------------------
    // WL-9 — errorCode 701 extraction + mapped userMessage
    // ---------------------------------------------------------------------------

    @Test
    fun `SOAP fault with UPnPError 701 extracts errorCode and maps to user message`() = runTest {
        server.enqueue(
            MockResponse()
                .setResponseCode(500)
                .setHeader("Content-Type", "text/xml; charset=utf-8")
                .setBody(SOAP_FAULT_701),
        )
        val outcome = client.browse(server.url("/cd/control").toString(), "0", 0, 10)

        assertTrue("Expected Fault but got $outcome", outcome is BrowseOutcome.Fault)
        val fault = outcome as BrowseOutcome.Fault
        assertEquals("upnpErrorCode must be 701", 701, fault.upnpErrorCode)
        assertEquals(
            "upnpErrorDescription must match server value",
            "No such object",
            fault.upnpErrorDescription,
        )
        assertEquals(
            "userMessage must map 701 to the prescribed string",
            "This folder no longer exists on the server. Return to the library and scan again.",
            fault.userMessage(),
        )
    }

    // ---------------------------------------------------------------------------
    // WL-9 — fault WITHOUT <UPnPError> falls back to faultString
    // ---------------------------------------------------------------------------

    @Test
    fun `SOAP fault without UPnPError detail has null codes and falls back to faultString`() = runTest {
        server.enqueue(
            MockResponse()
                .setResponseCode(500)
                .setHeader("Content-Type", "text/xml; charset=utf-8")
                .setBody(SOAP_FAULT_NO_UPNP_ERROR),
        )
        val outcome = client.browse(server.url("/cd/control").toString(), "0", 0, 10)

        assertTrue("Expected Fault but got $outcome", outcome is BrowseOutcome.Fault)
        val fault = outcome as BrowseOutcome.Fault
        assertNull("upnpErrorCode must be null when <UPnPError> absent", fault.upnpErrorCode)
        assertNull("upnpErrorDescription must be null when <UPnPError> absent", fault.upnpErrorDescription)
        // G7 cure: faultString is server-supplied raw text and stays in the
        // log — glass gets the authored fallback sentence.
        assertEquals(
            "userMessage must be the authored fallback when upnpErrorCode is null",
            "The server reported an error it could not recover from.",
            fault.userMessage(),
        )
    }

    // ---------------------------------------------------------------------------
    // WL-9 — fault with empty <UPnPError> (no inner errorCode) → null codes
    // ---------------------------------------------------------------------------

    @Test
    fun `SOAP fault with empty UPnPError element has null codes`() = runTest {
        server.enqueue(
            MockResponse()
                .setResponseCode(500)
                .setHeader("Content-Type", "text/xml; charset=utf-8")
                .setBody(SOAP_FAULT_EMPTY_UPNP_ERROR),
        )
        val outcome = client.browse(server.url("/cd/control").toString(), "0", 0, 10)

        assertTrue("Expected Fault but got $outcome", outcome is BrowseOutcome.Fault)
        val fault = outcome as BrowseOutcome.Fault
        assertNull("upnpErrorCode must be null when <UPnPError> has no inner errorCode", fault.upnpErrorCode)
    }

    // ---------------------------------------------------------------------------
    // Unit tests for userMessage() on well-known error codes
    // ---------------------------------------------------------------------------

    @Test
    fun `userMessage maps all well-known UPnP error codes correctly`() {
        // G7 Linguistica re-verify cure (2026-08-27): the table is authored
        // user copy — complete sentences, no protocol vocabulary on glass.
        val cases = mapOf(
            401 to "This server does not support browsing its folders.",
            402 to "The server rejected the browse request.",
            403 to "The server's state is out of step. Try the folder again.",
            501 to "The server could not complete the request.",
            600 to "The server rejected the request. Try the folder again.",
            601 to "The server rejected the request. Try the folder again.",
            602 to "The server does not support this operation.",
            701 to "This folder no longer exists on the server. Return to the library and scan again.",
            709 to "The server could not sort this folder's entries.",
            720 to "The server cannot process this folder.",
        )
        for ((code, expected) in cases) {
            val fault = BrowseOutcome.Fault(
                faultString = "raw fault",
                faultCode = "s:Client",
                upnpErrorCode = code,
                upnpErrorDescription = "server text",
            )
            assertEquals(
                "userMessage for code $code must be '$expected'",
                expected,
                fault.userMessage(),
            )
        }
    }

    @Test
    fun `userMessage for unknown code includes code and description`() {
        val fault = BrowseOutcome.Fault(
            faultString = "raw fault",
            faultCode = null,
            upnpErrorCode = 888,
            upnpErrorDescription = "proprietary error",
        )
        val msg = fault.userMessage()
        // G7 cure: the code number survives (support-ticket anchor); the raw
        // server-supplied description is log-only, never on glass.
        assertTrue("Unknown code must include code number", msg.contains("888"))
        assertTrue(
            "Raw server description must NOT reach glass",
            !msg.contains("proprietary error"),
        )
    }

    @Test
    fun `userMessage for unknown code with null description includes no description placeholder`() {
        val fault = BrowseOutcome.Fault(
            faultString = "raw",
            faultCode = null,
            upnpErrorCode = 999,
            upnpErrorDescription = null,
        )
        val msg = fault.userMessage()
        // G7 cure: no raw-description placeholder on glass; the authored
        // sentence carries the code number alone.
        assertTrue("Must contain the code number", msg.contains("999"))
        assertTrue(
            "The 'no description' placeholder is retired from glass",
            !msg.contains("no description"),
        )
    }

    // ---------------------------------------------------------------------------
    // Fixtures
    // ---------------------------------------------------------------------------

    companion object {

        val SOAP_FAULT_720 = """<?xml version="1.0" encoding="utf-8"?>
<s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/">
  <s:Body>
    <s:Fault>
      <faultcode>s:Client</faultcode>
      <faultstring>UPnPError</faultstring>
      <detail>
        <UPnPError xmlns="urn:schemas-upnp-org:control-1-0">
          <errorCode>720</errorCode>
          <errorDescription>Cannot process the request</errorDescription>
        </UPnPError>
      </detail>
    </s:Fault>
  </s:Body>
</s:Envelope>"""

        val SOAP_FAULT_701 = """<?xml version="1.0" encoding="utf-8"?>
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

        val SOAP_FAULT_NO_UPNP_ERROR = """<?xml version="1.0" encoding="utf-8"?>
<s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/">
  <s:Body>
    <s:Fault>
      <faultcode>s:Client</faultcode>
      <faultstring>Action failed</faultstring>
    </s:Fault>
  </s:Body>
</s:Envelope>"""

        val SOAP_FAULT_EMPTY_UPNP_ERROR = """<?xml version="1.0" encoding="utf-8"?>
<s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/">
  <s:Body>
    <s:Fault>
      <faultcode>s:Client</faultcode>
      <faultstring>UPnPError</faultstring>
      <detail>
        <UPnPError xmlns="urn:schemas-upnp-org:control-1-0">
        </UPnPError>
      </detail>
    </s:Fault>
  </s:Body>
</s:Envelope>"""
    }
}
