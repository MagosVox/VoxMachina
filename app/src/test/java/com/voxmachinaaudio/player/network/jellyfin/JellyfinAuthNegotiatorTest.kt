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
 * [JellyfinAuthNegotiator] — Native Tongues G2 Gate B enrollment-time
 * negotiation: password rung, the full caller-driven Quick Connect
 * sequence, and R-G2-2's advisory-probe degrade discipline.
 */
class JellyfinAuthNegotiatorTest {

    private lateinit var server: MockWebServer
    private lateinit var client: JellyfinApiClient

    private val identity = JellyfinDeviceIdentity(
        deviceModel = "Pixel 8",
        deviceId = "device-1",
        versionName = "2.1.0",
    )

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        client = JellyfinApiClient(server.url("/").toString().removeSuffix("/"), OkHttpClient())
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    // ---- fingerprint --------------------------------------------------------

    @Test
    fun `fingerprint returns null on any failure, never throws`() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(500).setBody("boom"))
        val result = JellyfinAuthNegotiator.fingerprint(client, identity)
        assertNull(result)
    }

    @Test
    fun `fingerprint parses a clean System-Info-Public body`() = runBlocking {
        server.enqueue(MockResponse().setBody("""{"ServerName":"Vault","Version":"10.9.7","Id":"srv-1"}"""))
        val result = JellyfinAuthNegotiator.fingerprint(client, identity)
        assertEquals("Vault", result?.serverName)
        assertEquals("10.9.7", result?.version)
    }

    // ---- password rung --------------------------------------------------------

    @Test
    fun `negotiatePassword success invokes onNegotiated before returning Success`() = runBlocking {
        server.enqueue(MockResponse().setBody("""{"ServerName":"Vault","Version":"10.9.7","Id":"srv-1"}"""))
        server.enqueue(MockResponse().setBody("""{"AccessToken":"tok","User":{"Id":"user-1"},"ServerId":"srv-1"}"""))

        var landed: JellyfinAuthNegotiator.NegotiatedAuth? = null
        val result = JellyfinAuthNegotiator.negotiatePassword(client, identity, "archmagos", "secret") {
            landed = it
        }

        assertTrue(result is JellyfinAuthNegotiator.Result.Success)
        assertEquals("tok", (result as JellyfinAuthNegotiator.Result.Success).accessToken)
        assertEquals("tok", landed?.accessToken)
        assertEquals("user-1", landed?.userId)
        assertEquals(JellyfinCredentialShapeKind.PASSWORD, landed?.credentialShape)
        assertEquals("10.9.7", landed?.serverVersionOrBuild)
    }

    @Test
    fun `negotiatePassword survives a failed fingerprint probe (corroboration only)`() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(500).setBody("boom")) // fingerprint fails
        server.enqueue(MockResponse().setBody("""{"AccessToken":"tok","User":{"Id":"user-1"}}"""))

        var landed: JellyfinAuthNegotiator.NegotiatedAuth? = null
        val result = JellyfinAuthNegotiator.negotiatePassword(client, identity, "archmagos", "secret") {
            landed = it
        }

        assertTrue(result is JellyfinAuthNegotiator.Result.Success)
        assertNull(landed?.serverVersionOrBuild)
    }

    @Test
    fun `negotiatePassword 401 returns CredentialRejected, onNegotiated never invoked`() = runBlocking {
        server.enqueue(MockResponse().setBody("{}")) // fingerprint (empty, lenient)
        server.enqueue(MockResponse().setResponseCode(401).setBody(""))

        var called = false
        val result = JellyfinAuthNegotiator.negotiatePassword(client, identity, "archmagos", "wrong") {
            called = true
        }

        assertEquals(JellyfinAuthNegotiator.Result.CredentialRejected, result)
        assertEquals(false, called)
    }

    @Test
    fun `negotiatePassword network failure returns Unreachable, never CredentialRejected`() = runBlocking {
        server.shutdown() // every subsequent call fails at the transport
        val deadClient = JellyfinApiClient("http://127.0.0.1:1", OkHttpClient())

        val result = JellyfinAuthNegotiator.negotiatePassword(deadClient, identity, "archmagos", "secret") {}

        assertEquals(JellyfinAuthNegotiator.Result.Unreachable, result)
    }

    // ---- Quick Connect: advisory availability probe (R-G2-2) ------------------

    @Test
    fun `quickConnectAvailability Available when Enabled returns true`() = runBlocking {
        server.enqueue(MockResponse().setBody("true"))
        val availability = JellyfinAuthNegotiator.quickConnectAvailability(client, identity)
        assertEquals(JellyfinAuthNegotiator.QuickConnectAvailability.Available, availability)
    }

    @Test
    fun `quickConnectAvailability degrades to Unavailable when Enabled returns false`() = runBlocking {
        server.enqueue(MockResponse().setBody("false"))
        val availability = JellyfinAuthNegotiator.quickConnectAvailability(client, identity)
        assertEquals(JellyfinAuthNegotiator.QuickConnectAvailability.Unavailable, availability)
    }

    @Test
    fun `quickConnectAvailability degrades to Unavailable on a 401 (field-report shape)`() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(401).setBody(""))
        val availability = JellyfinAuthNegotiator.quickConnectAvailability(client, identity)
        assertEquals(JellyfinAuthNegotiator.QuickConnectAvailability.Unavailable, availability)
    }

    @Test
    fun `quickConnectAvailability degrades to Unavailable on a malformed body`() = runBlocking {
        server.enqueue(MockResponse().setBody("""{"unexpected":"shape"}"""))
        val availability = JellyfinAuthNegotiator.quickConnectAvailability(client, identity)
        assertEquals(JellyfinAuthNegotiator.QuickConnectAvailability.Unavailable, availability)
    }

    // ---- Quick Connect: full happy path (Initiate -> poll -> exchange) --------

    @Test
    fun `quick connect full happy path — initiate, pending poll, approved poll, exchange`() = runBlocking {
        // Initiate
        server.enqueue(MockResponse().setBody("""{"Code":"ABCDEF","Secret":"qc-secret"}"""))
        val initiation = JellyfinAuthNegotiator.initiateQuickConnect(client, identity)
        assertEquals("ABCDEF", initiation?.code)
        assertEquals("qc-secret", initiation?.secret)

        // First poll: still pending.
        server.enqueue(MockResponse().setBody("""{"Authenticated":false}"""))
        val firstPoll = JellyfinAuthNegotiator.pollQuickConnectOnce(client, identity, initiation!!.secret)
        assertEquals(JellyfinAuthNegotiator.QuickConnectPollOutcome.Pending, firstPoll)

        // Second poll: user approved.
        server.enqueue(MockResponse().setBody("""{"Authenticated":true}"""))
        val secondPoll = JellyfinAuthNegotiator.pollQuickConnectOnce(client, identity, initiation.secret)
        assertEquals(JellyfinAuthNegotiator.QuickConnectPollOutcome.Approved, secondPoll)

        // Exchange.
        server.enqueue(MockResponse().setBody("""{"ServerName":"Vault","Version":"10.9.7"}""")) // fingerprint
        server.enqueue(MockResponse().setBody("""{"AccessToken":"qc-tok","User":{"Id":"qc-user"}}"""))
        var landed: JellyfinAuthNegotiator.NegotiatedAuth? = null
        val result = JellyfinAuthNegotiator.completeQuickConnect(client, identity, initiation.secret) {
            landed = it
        }

        assertTrue(result is JellyfinAuthNegotiator.Result.Success)
        assertEquals("qc-tok", landed?.accessToken)
        assertEquals("qc-user", landed?.userId)
        assertEquals(JellyfinCredentialShapeKind.TOKEN_ONLY, landed?.credentialShape)
    }

    @Test
    fun `pollQuickConnectOnce returns Failed on a transport error, never throws`() = runBlocking {
        server.shutdown()
        val deadClient = JellyfinApiClient("http://127.0.0.1:1", OkHttpClient())
        val outcome = JellyfinAuthNegotiator.pollQuickConnectOnce(deadClient, identity, "s")
        assertEquals(JellyfinAuthNegotiator.QuickConnectPollOutcome.Failed, outcome)
    }

    @Test
    fun `initiateQuickConnect returns null on failure rather than throwing`() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(500).setBody("boom"))
        val initiation = JellyfinAuthNegotiator.initiateQuickConnect(client, identity)
        assertNull(initiation)
    }

    @Test
    fun `completeQuickConnect 401 returns CredentialRejected`() = runBlocking {
        server.enqueue(MockResponse().setBody("{}")) // fingerprint
        server.enqueue(MockResponse().setResponseCode(401).setBody(""))

        val result = JellyfinAuthNegotiator.completeQuickConnect(client, identity, "wrong-secret") {}

        assertEquals(JellyfinAuthNegotiator.Result.CredentialRejected, result)
    }
}
