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
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.TimeUnit

/**
 * Verifies invariant WL-8: the SOAPAction HTTP header transmits the action URN
 * enclosed in double quotes per UPnP UDA 1.1 §3.2.1.
 *
 * **Background:**
 * UPnP Device Architecture 1.1 §3.2.1 mandates that the SOAPAction header value
 * be enclosed in double quotes:
 *
 * > `SOAPAction: "urn:schemas-upnp-org:service:serviceType:v#actionName"`
 *
 * Permissive servers (MinimServer, Asset UPnP, Synology) accept the unquoted form.
 * Strict-conformance servers do not. BubbleUPnP returned a SOAP `<s:Fault>` with a
 * `<UPnPError>` body when the header was unquoted; this was confirmed during live
 * hardware testing on 2026-04-24. The fix (adding escaped `"` around the URN in
 * `ContentDirectoryClient.SOAP_ACTION`) is guarded here.
 *
 * **WL-8:** SOAPAction HTTP header transmits the action URN enclosed in double quotes
 * per UPnP UDA 1.1 §3.2.1. Quoted form is mandatory for strict-conformance servers;
 * permissive servers tolerate either form.
 */
class SoapActionHeaderFormatTest {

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

    /**
     * WL-8 guard: SOAPAction header is double-quoted per UPnP UDA 1.1 §3.2.1.
     *
     * Issues a [ContentDirectoryClient.browse] call against MockWebServer, captures
     * the recorded request, and asserts both the outer double-quote wrapping and the
     * exact URN content. Strict UPnP servers (BubbleUPnP confirmed) reject the
     * unquoted form with a UPnPError fault; permissive servers accept both.
     */
    @Test
    fun `SOAPAction header is double-quoted per UPnP UDA 1 1 section 3 2 1`() = runTest {
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "text/xml; charset=utf-8")
                .setBody(MINIMAL_SOAP_RESPONSE),
        )

        client.browse(server.url("/cd/control").toString(), "0", 0, 10)

        val recorded = server.takeRequest()
        val soapAction = recorded.headers["SOAPAction"]

        assertTrue(
            "SOAPAction header must be present",
            soapAction != null,
        )
        assertTrue(
            "SOAPAction header must start with '\"' per UPnP UDA 1.1 §3.2.1 — got: $soapAction",
            soapAction!!.startsWith("\""),
        )
        assertTrue(
            "SOAPAction header must end with '\"' per UPnP UDA 1.1 §3.2.1 — got: $soapAction",
            soapAction.endsWith("\""),
        )

        val unquoted = soapAction.removeSurrounding("\"")
        assertEquals(
            "SOAPAction URN (stripped of mandatory quotes) must equal the ContentDirectory Browse action",
            "urn:schemas-upnp-org:service:ContentDirectory:1#Browse",
            unquoted,
        )
    }

    companion object {
        /**
         * Minimal valid SOAP BrowseResponse. The test only needs the request recorded
         * by MockWebServer; the response content is a well-formed envelope so that
         * [ContentDirectoryClient] does not short-circuit before issuing the request.
         */
        private val MINIMAL_SOAP_RESPONSE = """<?xml version="1.0" encoding="utf-8"?>
<s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/">
  <s:Body>
    <u:BrowseResponse xmlns:u="urn:schemas-upnp-org:service:ContentDirectory:1">
      <Result>&lt;DIDL-Lite xmlns=&quot;urn:schemas-upnp-org:metadata-1-0/DIDL-Lite/&quot;
               xmlns:dc=&quot;http://purl.org/dc/elements/1.1/&quot;
               xmlns:upnp=&quot;urn:schemas-upnp-org:metadata-1-0/upnp/&quot;&gt;
      &lt;/DIDL-Lite&gt;</Result>
      <NumberReturned>0</NumberReturned>
      <TotalMatches>0</TotalMatches>
      <UpdateID>1</UpdateID>
    </u:BrowseResponse>
  </s:Body>
</s:Envelope>"""
    }
}
