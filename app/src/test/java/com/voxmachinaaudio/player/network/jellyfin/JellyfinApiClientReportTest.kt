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

package com.voxmachinaaudio.player.network.jellyfin

import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Unit tests for [JellyfinApiClient]'s `/Sessions/Playing*` report endpoints
 * — Native Tongues G2 Gate B, Wave 2b (R-G2-4,
 * `memory/proposed/campaign_rite_of_the_second_tongue.md` §2.5, §4). Idiom
 * mirrors [JellyfinApiClientTest]: real MockWebServer round trips, request
 * body/header assertions against what actually left the client.
 */
class JellyfinApiClientReportTest {

    private lateinit var server: MockWebServer
    private lateinit var client: JellyfinApiClient
    private lateinit var hostAuthority: String

    private val headers = mapOf(
        "Authorization" to "MediaBrowser Client=\"VoxMachina\", Device=\"Pixel 8\", " +
            "DeviceId=\"device-1\", Version=\"2.1.0\", Token=\"tok-1\"",
    )

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        hostAuthority = server.url("/").toString().removeSuffix("/")
        client = JellyfinApiClient(hostAuthority, OkHttpClient())
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    // ---- positionMsToTicks conversion (R-G2-4: 100ns units) -----------------

    @Test
    fun `positionMsToTicks converts milliseconds to 100ns ticks`() {
        assertEquals(0L, JellyfinApiClient.positionMsToTicks(0L))
        assertEquals(10_000L, JellyfinApiClient.positionMsToTicks(1L))
        assertEquals(1_230_000_000L, JellyfinApiClient.positionMsToTicks(123_000L))
    }

    // ---- reportPlaying --------------------------------------------------------

    @Test
    fun `reportPlaying posts to Sessions Playing with ItemId, PlaySessionId, PositionTicks, PlayMethod`() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(204))
        client.reportPlaying(headers, itemId = "item-1", playSessionId = "session-abc", positionMs = 5_000L)

        val recorded = server.takeRequest()
        assertEquals("POST", recorded.method)
        assertTrue(recorded.path!!.startsWith("/Sessions/Playing"))
        assertTrue(!recorded.path!!.contains("/Progress") && !recorded.path!!.contains("/Stopped"))

        val body = JSONObject(recorded.body.readUtf8())
        assertEquals("item-1", body.getString("ItemId"))
        assertEquals("session-abc", body.getString("PlaySessionId"))
        assertEquals(50_000_000L, body.getLong("PositionTicks"))
        assertEquals("DirectPlay", body.getString("PlayMethod"))
        assertTrue(body.getBoolean("CanSeek"))
    }

    @Test
    fun `reportPlaying carries the caller's Authorization header verbatim`() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(204))
        client.reportPlaying(headers, itemId = "item-1", playSessionId = "session-abc", positionMs = 0L)

        val recorded = server.takeRequest()
        assertEquals(headers["Authorization"], recorded.getHeader("Authorization"))
    }

    @Test
    fun `reportPlaying PlayMethod override is honored`() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(204))
        client.reportPlaying(headers, "item-1", "session-abc", 0L, playMethod = "DirectStream")

        val body = JSONObject(server.takeRequest().body.readUtf8())
        assertEquals("DirectStream", body.getString("PlayMethod"))
    }

    @Test
    fun `reportPlaying 401 throws AuthRejected`() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(401))
        val thrown = runCatching {
            client.reportPlaying(headers, "item-1", "session-abc", 0L)
        }.exceptionOrNull()
        assertTrue(thrown is JellyfinApiException.AuthRejected)
    }

    // ---- reportProgress ---------------------------------------------------

    @Test
    fun `reportProgress posts to Sessions Playing Progress with ItemId, PlaySessionId, PositionTicks`() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(204))
        client.reportProgress(headers, itemId = "item-1", playSessionId = "session-abc", positionMs = 12_340L)

        val recorded = server.takeRequest()
        assertEquals("POST", recorded.method)
        assertTrue(recorded.path!!.startsWith("/Sessions/Playing/Progress"))

        val body = JSONObject(recorded.body.readUtf8())
        assertEquals("item-1", body.getString("ItemId"))
        assertEquals("session-abc", body.getString("PlaySessionId"))
        assertEquals(123_400_000L, body.getLong("PositionTicks"))
        // Progress carries no PlayMethod/CanSeek — those are Playing-only fields.
        assertTrue(!body.has("PlayMethod"))
    }

    @Test
    fun `reportProgress 500 throws OpsFailure`() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(500).setBody("boom"))
        val thrown = runCatching {
            client.reportProgress(headers, "item-1", "session-abc", 0L)
        }.exceptionOrNull()
        assertTrue(thrown is JellyfinApiException.OpsFailure)
    }

    // ---- reportStopped ------------------------------------------------------

    @Test
    fun `reportStopped posts to Sessions Playing Stopped with ItemId, PlaySessionId, PositionTicks`() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(204))
        client.reportStopped(headers, itemId = "item-1", playSessionId = "session-abc", positionMs = 99_000L)

        val recorded = server.takeRequest()
        assertEquals("POST", recorded.method)
        assertTrue(recorded.path!!.startsWith("/Sessions/Playing/Stopped"))

        val body = JSONObject(recorded.body.readUtf8())
        assertEquals("item-1", body.getString("ItemId"))
        assertEquals("session-abc", body.getString("PlaySessionId"))
        assertEquals(990_000_000L, body.getLong("PositionTicks"))
    }

    @Test
    fun `reportStopped sends exactly the positionMs it is given — no internal fallback`() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(204))
        client.reportStopped(headers, "item-1", "session-abc", positionMs = 0L)

        val body = JSONObject(server.takeRequest().body.readUtf8())
        assertEquals(0L, body.getLong("PositionTicks"))
    }
}
