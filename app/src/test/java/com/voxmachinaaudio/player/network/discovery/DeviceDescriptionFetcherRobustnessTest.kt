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
 * Robustness-wave tests for [DeviceDescriptionFetcher] (R-1 / R-9).
 *
 * - R-1: an oversized description document is refused via the bounded body
 *   read; the fetch resolves to null through the existing discard-with-log path.
 * - R-9: a pathological friendlyName is capped at 512 chars at parse.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class DeviceDescriptionFetcherRobustnessTest {

    private lateinit var server: MockWebServer
    private lateinit var fetcher: DeviceDescriptionFetcher

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        fetcher = DeviceDescriptionFetcher(
            httpClient = OkHttpClient.Builder()
                .connectTimeout(5, TimeUnit.SECONDS)
                .readTimeout(30, TimeUnit.SECONDS)
                .build(),
            ioDispatcher = UnconfinedTestDispatcher(),
        )
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    private fun description(friendlyName: String): String =
        """<?xml version="1.0"?>
<root xmlns="urn:schemas-upnp-org:device-1-0">
  <device>
    <deviceType>urn:schemas-upnp-org:device:MediaServer:1</deviceType>
    <friendlyName>$friendlyName</friendlyName>
    <UDN>uuid:robustness-001</UDN>
    <serviceList>
      <service>
        <serviceType>urn:schemas-upnp-org:service:ContentDirectory:1</serviceType>
        <controlURL>${server.url("/cd/control")}</controlURL>
      </service>
    </serviceList>
  </device>
</root>"""

    @Test
    fun `oversized description body is refused -- fetch returns null`() = runTest {
        // 9 MiB body — over the 8 MiB XML ceiling; content irrelevant past the breach.
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "text/xml; charset=utf-8")
                .setBody("x".repeat(9 * 1024 * 1024)),
        )

        val device = fetcher.fetch(
            usn = "uuid:robustness-001",
            location = server.url("/desc.xml").toString(),
        )

        assertNull("oversized description must be discarded", device)
    }

    @Test
    fun `pathological friendlyName is capped at 512 chars`() = runTest {
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "text/xml; charset=utf-8")
                .setBody(description(friendlyName = "N".repeat(4000))),
        )

        val device = fetcher.fetch(
            usn = "uuid:robustness-001",
            location = server.url("/desc.xml").toString(),
        )

        assertNotNull("valid description must still parse", device)
        assertEquals(512, device!!.friendlyName.length)
    }

    @Test
    fun `ordinary friendlyName passes through untrimmed`() = runTest {
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "text/xml; charset=utf-8")
                .setBody(description(friendlyName = "Living Room NAS")),
        )

        val device = fetcher.fetch(
            usn = "uuid:robustness-001",
            location = server.url("/desc.xml").toString(),
        )

        assertEquals("Living Room NAS", device!!.friendlyName)
    }
}
