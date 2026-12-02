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
import org.junit.Before
import org.junit.Test
import java.util.concurrent.TimeUnit

/**
 * Tests for UDN prefix normalization in [DeviceDescriptionFetcher] (B1 / WL-5).
 *
 * **Invariant WL-5:** UDN normalization is robust to `urn:uuid:` and `uuid:` prefix variants.
 *
 * Tests the three input variants:
 * 1. `uuid:abc` — stripped to `abc`.
 * 2. `urn:uuid:abc` — stripped to `abc` (longer prefix first — B1 fix).
 * 3. Bare `abc` (no prefix) — unchanged.
 *
 * A regression case is also included to verify the pre-fix behavior was incorrect:
 * `urn:uuid:abc` without the fix would produce `urn:abc` (removing only `uuid:`).
 */
@OptIn(ExperimentalCoroutinesApi::class)
class UdnNormalizationTest {

    private lateinit var server: MockWebServer
    private lateinit var fetcher: DeviceDescriptionFetcher

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        val client = OkHttpClient.Builder()
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(5, TimeUnit.SECONDS)
            .build()
        fetcher = DeviceDescriptionFetcher(
            httpClient = client,
            ioDispatcher = UnconfinedTestDispatcher(),
        )
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    @Test
    fun `uuid prefix is stripped — uuid-abc normalizes to abc`() = runTest {
        val url = server.url("/desc.xml").toString()
        server.enqueue(MockResponse().setBody(descriptionXmlWithUdn("uuid:abc")))

        val device = fetcher.fetch(usn = "uuid:abc", location = url)

        assertNotNull("Device must be parsed", device)
        assertEquals("uuid: prefix must be stripped", "abc", device!!.uuid)
    }

    @Test
    fun `urn-uuid prefix is stripped — urn-uuid-abc normalizes to abc`() = runTest {
        val url = server.url("/desc.xml").toString()
        server.enqueue(MockResponse().setBody(descriptionXmlWithUdn("urn:uuid:abc")))

        val device = fetcher.fetch(usn = "urn:uuid:abc", location = url)

        assertNotNull("Device must be parsed", device)
        assertEquals(
            "urn:uuid: prefix must be fully stripped (B1 — longer prefix first)",
            "abc",
            device!!.uuid,
        )
    }

    @Test
    fun `bare UDN without prefix passes through unchanged`() = runTest {
        val url = server.url("/desc.xml").toString()
        server.enqueue(MockResponse().setBody(descriptionXmlWithUdn("bare-uuid-value")))

        val device = fetcher.fetch(usn = "bare-uuid-value", location = url)

        assertNotNull("Device must be parsed", device)
        assertEquals(
            "Bare UDN without any prefix must be returned unchanged",
            "bare-uuid-value",
            device!!.uuid,
        )
    }

    @Test
    fun `urn-uuid prefix with real UUID format strips correctly`() = runTest {
        val uuid = "550e8400-e29b-41d4-a716-446655440000"
        val url = server.url("/desc.xml").toString()
        server.enqueue(MockResponse().setBody(descriptionXmlWithUdn("urn:uuid:$uuid")))

        val device = fetcher.fetch(usn = "urn:uuid:$uuid", location = url)

        assertNotNull(device)
        assertEquals(
            "urn:uuid: prefix must be stripped from real UUID value",
            uuid,
            device!!.uuid,
        )
    }

    @Test
    fun `uuid prefix with real UUID format strips correctly`() = runTest {
        val uuid = "550e8400-e29b-41d4-a716-446655440000"
        val url = server.url("/desc.xml").toString()
        server.enqueue(MockResponse().setBody(descriptionXmlWithUdn("uuid:$uuid")))

        val device = fetcher.fetch(usn = "uuid:$uuid", location = url)

        assertNotNull(device)
        assertEquals(
            "uuid: prefix must be stripped from real UUID value",
            uuid,
            device!!.uuid,
        )
    }

    // ---------------------------------------------------------------------------
    // XML fixture helper
    // ---------------------------------------------------------------------------

    private fun descriptionXmlWithUdn(udn: String) = """
        <?xml version="1.0" encoding="utf-8"?>
        <root xmlns="urn:schemas-upnp-org:device-1-0">
          <device>
            <UDN>$udn</UDN>
            <friendlyName>Test Device</friendlyName>
            <manufacturer>Test Corp</manufacturer>
            <serviceList>
              <service>
                <serviceType>urn:schemas-upnp-org:service:ContentDirectory:1</serviceType>
                <serviceId>urn:upnp-org:serviceId:ContentDirectory</serviceId>
                <controlURL>/cd/control</controlURL>
                <eventSubURL>/cd/event</eventSubURL>
                <SCPDURL>/cd/scpd.xml</SCPDURL>
              </service>
            </serviceList>
          </device>
        </root>
    """.trimIndent()
}
