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
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Unit tests for [JellyfinApiClient] — envelope parsing, typed errors,
 * lenient cross-version JSON tolerance, and the pre-auth endpoints Gate B
 * builds. Native Tongues G2 Gate B (`memory/proposed/campaign_rite_of_the_second_tongue.md`
 * §4). MockWebServer idiom mirrors [com.voxmachinaaudio.player.network.subsonic.SubsonicApiClientTest].
 */
class JellyfinApiClientTest {

    private lateinit var server: MockWebServer
    private lateinit var client: JellyfinApiClient
    private lateinit var hostAuthority: String

    private val identity = JellyfinDeviceIdentity(
        deviceModel = "Pixel 8",
        deviceId = "device-id-1",
        versionName = "2.1.0",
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

    // ---- /System/Info/Public — golden JSON, lenient parse -----------------

    /** Constructed from the documented Jellyfin `SystemInfo`/`PublicSystemInfo`
     *  schema — a plausible 10.9.x response body. Not captured off a live
     *  server; marked constructed per campaign brief instruction. */
    private val systemInfoPublic10_9 = """
        {
          "LocalAddress": "http://192.168.1.50:8096",
          "ServerName": "Vault",
          "Version": "10.9.7",
          "ProductName": "Jellyfin Server",
          "OperatingSystem": "Linux",
          "Id": "3b1e9c2a4f5d4e6f8a9b0c1d2e3f4a5b"
        }
    """.trimIndent()

    /** Constructed 10.11.x-shaped response — additive fields relative to
     *  10.9 (the documented cross-version drift this parse must tolerate). */
    private val systemInfoPublic10_11 = """
        {
          "LocalAddress": "http://192.168.1.50:8096",
          "ServerName": "Vault",
          "Version": "10.11.11",
          "ProductName": "Jellyfin Server",
          "OperatingSystem": "Linux",
          "Id": "3b1e9c2a4f5d4e6f8a9b0c1d2e3f4a5b",
          "StartupWizardCompleted": true,
          "OperatingSystemDisplayName": "Linux 6.1"
        }
    """.trimIndent()

    @Test
    fun `getSystemInfoPublic parses 10_9-shaped golden JSON`() = runBlocking {
        server.enqueue(MockResponse().setBody(systemInfoPublic10_9))
        val info = client.getSystemInfoPublic(identity)
        assertEquals("Vault", info.serverName)
        assertEquals("10.9.7", info.version)
        assertEquals("3b1e9c2a4f5d4e6f8a9b0c1d2e3f4a5b", info.serverId)
    }

    @Test
    fun `getSystemInfoPublic parses 10_11-shaped golden JSON, ignoring additive fields`() = runBlocking {
        server.enqueue(MockResponse().setBody(systemInfoPublic10_11))
        val info = client.getSystemInfoPublic(identity)
        assertEquals("Vault", info.serverName)
        assertEquals("10.11.11", info.version)
        assertEquals("3b1e9c2a4f5d4e6f8a9b0c1d2e3f4a5b", info.serverId)
    }

    @Test
    fun `getSystemInfoPublic call carries no Token field (unauthenticated)`() = runBlocking {
        server.enqueue(MockResponse().setBody(systemInfoPublic10_9))
        client.getSystemInfoPublic(identity)
        val recorded = server.takeRequest()
        val header = recorded.getHeader("Authorization")
        assertTrue(header != null && header.startsWith("MediaBrowser"))
        assertEquals(-1, header!!.indexOf("Token"))
    }

    @Test
    fun `getSystemInfoPublic with unrecognized fields still parses known ones (lenient)`() = runBlocking {
        server.enqueue(
            MockResponse().setBody(
                """{"ServerName":"Vault","Version":"10.10.0","Id":"xyz","SomeFutureField":{"nested":true}}""",
            ),
        )
        val info = client.getSystemInfoPublic(identity)
        assertEquals("Vault", info.serverName)
        assertEquals("10.10.0", info.version)
    }

    @Test
    fun `getSystemInfoPublic missing all fields returns nulls, not a thrown exception`() = runBlocking {
        server.enqueue(MockResponse().setBody("{}"))
        val info = client.getSystemInfoPublic(identity)
        assertNull(info.serverName)
        assertNull(info.version)
        assertNull(info.serverId)
    }

    // ---- AuthenticateByName -------------------------------------------------

    @Test
    fun `authenticateByName success parses AccessToken and User Id`() = runBlocking {
        server.enqueue(
            MockResponse().setBody(
                """{"AccessToken":"tok-123","User":{"Id":"user-456"},"ServerId":"srv-789"}""",
            ),
        )
        val result = client.authenticateByName(identity, "archmagos", "secret")
        assertEquals("tok-123", result.accessToken)
        assertEquals("user-456", result.userId)
        assertEquals("srv-789", result.serverId)
    }

    @Test
    fun `authenticateByName request body carries Username and Pw`() = runBlocking {
        server.enqueue(MockResponse().setBody("""{"AccessToken":"t","User":{"Id":"u"}}"""))
        client.authenticateByName(identity, "archmagos", "s3cret")
        val recorded = server.takeRequest()
        val body = recorded.body.readUtf8()
        assertTrue(body.contains("\"Username\":\"archmagos\""))
        assertTrue(body.contains("\"Pw\":\"s3cret\""))
    }

    @Test
    fun `authenticateByName pre-auth request header carries no Token field`() = runBlocking {
        server.enqueue(MockResponse().setBody("""{"AccessToken":"t","User":{"Id":"u"}}"""))
        client.authenticateByName(identity, "archmagos", "s3cret")
        val recorded = server.takeRequest()
        val header = recorded.getHeader("Authorization")!!
        assertEquals(-1, header.indexOf("Token"))
    }

    @Test
    fun `authenticateByName 401 throws AuthRejected`() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(401).setBody(""))
        val thrown = runCatching { client.authenticateByName(identity, "archmagos", "wrong") }.exceptionOrNull()
        assertTrue(thrown is JellyfinApiException.AuthRejected)
        assertEquals(401, (thrown as JellyfinApiException.AuthRejected).httpCode)
    }

    @Test
    fun `authenticateByName 500 throws OpsFailure, not AuthRejected`() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(500).setBody("internal error"))
        val thrown = runCatching { client.authenticateByName(identity, "archmagos", "secret") }.exceptionOrNull()
        assertTrue(thrown is JellyfinApiException.OpsFailure)
        assertEquals(500, (thrown as JellyfinApiException.OpsFailure).httpCode)
    }

    @Test
    fun `authenticateByName 200 missing AccessToken throws MalformedEnvelope`() = runBlocking {
        server.enqueue(MockResponse().setBody("""{"User":{"Id":"u"}}"""))
        val thrown = runCatching { client.authenticateByName(identity, "a", "b") }.exceptionOrNull()
        assertTrue(thrown is JellyfinApiException.MalformedEnvelope)
    }

    // Rite of the Trued Token — a JSON-null credential/identity must THROW, not
    // install the literal string "null" as the live session token / user id.

    @Test
    fun `authenticateByName 200 JSON-null AccessToken throws MalformedEnvelope, never installs the string null`() = runBlocking {
        server.enqueue(MockResponse().setBody("""{"AccessToken":null,"User":{"Id":"u"}}"""))
        val thrown = runCatching { client.authenticateByName(identity, "a", "b") }.exceptionOrNull()
        assertTrue(thrown is JellyfinApiException.MalformedEnvelope)
    }

    @Test
    fun `authenticateByName 200 JSON-null User Id throws MalformedEnvelope`() = runBlocking {
        server.enqueue(MockResponse().setBody("""{"AccessToken":"t","User":{"Id":null}}"""))
        val thrown = runCatching { client.authenticateByName(identity, "a", "b") }.exceptionOrNull()
        assertTrue(thrown is JellyfinApiException.MalformedEnvelope)
    }

    // ---- Quick Connect --------------------------------------------------------

    @Test
    fun `quickConnectEnabled parses bare true body`() = runBlocking {
        server.enqueue(MockResponse().setBody("true"))
        assertTrue(client.quickConnectEnabled(identity))
    }

    @Test
    fun `quickConnectEnabled parses bare false body`() = runBlocking {
        server.enqueue(MockResponse().setBody("false"))
        assertEquals(false, client.quickConnectEnabled(identity))
    }

    @Test
    fun `quickConnectEnabled malformed body throws MalformedEnvelope`() = runBlocking {
        server.enqueue(MockResponse().setBody("""{"Enabled":true}"""))
        val thrown = runCatching { client.quickConnectEnabled(identity) }.exceptionOrNull()
        assertTrue(thrown is JellyfinApiException.MalformedEnvelope)
    }

    @Test
    fun `quickConnectEnabled surfaces a 401 as AuthRejected (advisory-status field report)`() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(401).setBody(""))
        val thrown = runCatching { client.quickConnectEnabled(identity) }.exceptionOrNull()
        assertTrue(thrown is JellyfinApiException.AuthRejected)
    }

    @Test
    fun `quickConnectInitiate parses Code and Secret`() = runBlocking {
        server.enqueue(MockResponse().setBody("""{"Code":"ABCDEF","Secret":"secret-xyz","DeviceId":"d1"}"""))
        val initiation = client.quickConnectInitiate(identity)
        assertEquals("ABCDEF", initiation.code)
        assertEquals("secret-xyz", initiation.secret)
    }

    @Test
    fun `quickConnectInitiate missing Secret throws MalformedEnvelope`() = runBlocking {
        server.enqueue(MockResponse().setBody("""{"Code":"ABCDEF"}"""))
        val thrown = runCatching { client.quickConnectInitiate(identity) }.exceptionOrNull()
        assertTrue(thrown is JellyfinApiException.MalformedEnvelope)
    }

    @Test
    fun `quickConnectInitiate JSON-null Secret throws MalformedEnvelope, never polls on the string null`() = runBlocking {
        server.enqueue(MockResponse().setBody("""{"Code":"ABCDEF","Secret":null}"""))
        val thrown = runCatching { client.quickConnectInitiate(identity) }.exceptionOrNull()
        assertTrue(thrown is JellyfinApiException.MalformedEnvelope)
    }

    @Test
    fun `quickConnectInitiate JSON-null Code throws MalformedEnvelope`() = runBlocking {
        server.enqueue(MockResponse().setBody("""{"Code":null,"Secret":"secret-xyz"}"""))
        val thrown = runCatching { client.quickConnectInitiate(identity) }.exceptionOrNull()
        assertTrue(thrown is JellyfinApiException.MalformedEnvelope)
    }

    @Test
    fun `quickConnectConnect pending poll returns authenticated=false`() = runBlocking {
        server.enqueue(MockResponse().setBody("""{"Authenticated":false,"Secret":"s"}"""))
        val poll = client.quickConnectConnect(identity, "s")
        assertEquals(false, poll.authenticated)
    }

    @Test
    fun `quickConnectConnect approved poll returns authenticated=true`() = runBlocking {
        server.enqueue(MockResponse().setBody("""{"Authenticated":true,"Secret":"s"}"""))
        val poll = client.quickConnectConnect(identity, "s")
        assertEquals(true, poll.authenticated)
    }

    @Test
    fun `quickConnectConnect missing Authenticated field defaults to false (lenient, not thrown)`() = runBlocking {
        server.enqueue(MockResponse().setBody("""{"Secret":"s"}"""))
        val poll = client.quickConnectConnect(identity, "s")
        assertEquals(false, poll.authenticated)
    }

    @Test
    fun `quickConnectConnect secret is sent as a query parameter`() = runBlocking {
        server.enqueue(MockResponse().setBody("""{"Authenticated":false}"""))
        client.quickConnectConnect(identity, "the-secret")
        val recorded = server.takeRequest()
        assertTrue(recorded.path!!.contains("secret=the-secret"))
    }

    @Test
    fun `authenticateWithQuickConnect success parses AccessToken and User Id`() = runBlocking {
        server.enqueue(MockResponse().setBody("""{"AccessToken":"qc-tok","User":{"Id":"qc-user"}}"""))
        val result = client.authenticateWithQuickConnect(identity, "the-secret")
        assertEquals("qc-tok", result.accessToken)
        assertEquals("qc-user", result.userId)
    }

    @Test
    fun `authenticateWithQuickConnect request body carries Secret`() = runBlocking {
        server.enqueue(MockResponse().setBody("""{"AccessToken":"t","User":{"Id":"u"}}"""))
        client.authenticateWithQuickConnect(identity, "the-secret")
        val recorded = server.takeRequest()
        assertTrue(recorded.body.readUtf8().contains("\"Secret\":\"the-secret\""))
    }

    @Test
    fun `authenticateWithQuickConnect 401 throws AuthRejected`() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(401).setBody(""))
        val thrown = runCatching { client.authenticateWithQuickConnect(identity, "wrong") }.exceptionOrNull()
        assertTrue(thrown is JellyfinApiException.AuthRejected)
    }
}
