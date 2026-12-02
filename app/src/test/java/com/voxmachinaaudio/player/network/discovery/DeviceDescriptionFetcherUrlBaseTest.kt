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

package com.voxmachinaaudio.player.network.discovery

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import java.util.concurrent.TimeUnit

/**
 * Tests for `<URLBase>` resolution in [DeviceDescriptionFetcher] (WL-11 / P1 #3).
 *
 * **Invariant WL-11:** Relative URLs in device description (controlURL, SCPDURL,
 * eventSubURL) resolve against `<URLBase>` when present, else against description
 * LOCATION. Honors UDA 1.0 + 1.1 server emission.
 *
 * All tests use MockWebServer. The fetcher's SSRF guard requires the URLs to resolve
 * to loopback (127.0.0.1), which is LAN-routable per WL-10.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class DeviceDescriptionFetcherUrlBaseTest {

    private lateinit var server: MockWebServer
    private lateinit var client: OkHttpClient

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        client = OkHttpClient.Builder()
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(5, TimeUnit.SECONDS)
            .build()
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    // ---------------------------------------------------------------------------
    // WL-11: URLBase present + relative controlURL → resolves against URLBase
    // ---------------------------------------------------------------------------

    /**
     * When the description contains `<URLBase>` pointing to a different path prefix
     * and the `<controlURL>` is relative, the resolved control URL must use URLBase
     * as the resolution base.
     *
     * This test uses `server.url(...)` for both the LOCATION and the URLBase to
     * keep addresses loopback-routable (SSRF guard passes).
     */
    @Test
    fun `relative controlURL resolves against URLBase when URLBase is present`() = runTest {
        val locationUrl = server.url("/desc.xml").toString()
        // URLBase uses the same host but a different path root.
        val urlBase = server.url("/upnp/").toString()
        val description = buildDescription(
            urlBase = urlBase,
            controlUrl = "cd_control",
        )
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "text/xml; charset=utf-8")
                .setBody(description),
        )

        val fetcher = DeviceDescriptionFetcher(
            httpClient = client,
            ioDispatcher = UnconfinedTestDispatcher(),
        )

        val device = fetcher.fetch(usn = "uuid:urlbase-001", location = locationUrl)

        assertNotNull("Description with URLBase must parse to a non-null device", device)
        // The resolved controlUrl must be URLBase + relative path.
        val expectedControlUrl = server.url("/upnp/cd_control").toString()
        assertEquals(
            "controlUrl must resolve relative path against URLBase",
            expectedControlUrl,
            device!!.controlUrl,
        )
    }

    // ---------------------------------------------------------------------------
    // WL-11: No URLBase + relative controlURL → resolves against LOCATION (regression)
    // ---------------------------------------------------------------------------

    @Test
    fun `relative controlURL resolves against LOCATION when URLBase is absent`() = runTest {
        val locationUrl = server.url("/desc.xml").toString()
        val description = buildDescription(
            urlBase = null,
            controlUrl = "cd_control",
        )
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "text/xml; charset=utf-8")
                .setBody(description),
        )

        val fetcher = DeviceDescriptionFetcher(
            httpClient = client,
            ioDispatcher = UnconfinedTestDispatcher(),
        )

        val device = fetcher.fetch(usn = "uuid:urlbase-002", location = locationUrl)

        assertNotNull("Description without URLBase must parse to a non-null device", device)
        // No URLBase → relative controlUrl resolves against LOCATION's scheme+host+port.
        // LOCATION is /desc.xml → resolving "cd_control" against it yields /cd_control.
        val expectedControlUrl = server.url("/cd_control").toString()
        assertEquals(
            "Without URLBase, controlUrl must resolve against LOCATION base",
            expectedControlUrl,
            device!!.controlUrl,
        )
    }

    // ---------------------------------------------------------------------------
    // WL-11: URLBase present + absolute controlURL → absolute wins
    // ---------------------------------------------------------------------------

    @Test
    fun `absolute controlURL is used as-is even when URLBase is present`() = runTest {
        val locationUrl = server.url("/desc.xml").toString()
        val urlBase = server.url("/upnp/").toString()
        // The absolute controlUrl uses the same host (loopback) so SSRF guard passes.
        val absoluteControlUrl = server.url("/absolute/cd_control").toString()
        val description = buildDescription(
            urlBase = urlBase,
            controlUrl = absoluteControlUrl,
        )
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "text/xml; charset=utf-8")
                .setBody(description),
        )

        val fetcher = DeviceDescriptionFetcher(
            httpClient = client,
            ioDispatcher = UnconfinedTestDispatcher(),
        )

        val device = fetcher.fetch(usn = "uuid:urlbase-003", location = locationUrl)

        assertNotNull("Description with absolute controlUrl must parse to non-null device", device)
        assertEquals(
            "Absolute controlUrl must be used as-is regardless of URLBase",
            absoluteControlUrl,
            device!!.controlUrl,
        )
    }

    // ---------------------------------------------------------------------------
    // Helpers
    // ---------------------------------------------------------------------------

    companion object {

        /**
         * Builds a minimal valid UPnP device description XML.
         *
         * @param urlBase Optional `<URLBase>` element value (null = omit the element).
         * @param controlUrl Value for the ContentDirectory `<controlURL>`.
         */
        private fun buildDescription(urlBase: String?, controlUrl: String): String {
            val urlBaseElement = if (urlBase != null) "<URLBase>$urlBase</URLBase>" else ""
            return """<?xml version="1.0"?>
<root xmlns="urn:schemas-upnp-org:device-1-0">
  $urlBaseElement
  <device>
    <deviceType>urn:schemas-upnp-org:device:MediaServer:1</deviceType>
    <friendlyName>Test NAS</friendlyName>
    <manufacturer>Test Corp</manufacturer>
    <UDN>uuid:urlbase-test-device</UDN>
    <serviceList>
      <service>
        <serviceType>urn:schemas-upnp-org:service:ContentDirectory:1</serviceType>
        <serviceId>urn:upnp-org:serviceId:ContentDirectory</serviceId>
        <SCPDURL>/cd/scpd.xml</SCPDURL>
        <controlURL>$controlUrl</controlURL>
        <eventSubURL>/cd/event</eventSubURL>
      </service>
    </serviceList>
  </device>
</root>"""
        }
    }
}
