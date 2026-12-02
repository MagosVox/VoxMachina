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

package com.voxmachinaaudio.player.network.plex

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
 * Unit tests for [PlexAccountApiClient] — PIN link flow (deliverable 2) and
 * `/api/v2/resources` resolution (deliverable 3), Native Tongues G4 Gate B.
 *
 * **`PLEX_TV_AUTHORITY` cannot be redirected to [MockWebServer] (it is a
 * fixed literal, by design — class KDoc).** These tests instead construct
 * [PlexAccountApiClient] normally but assert against its PARSING logic using
 * a locally-reachable [MockWebServer] is not possible for the fixed-host
 * calls; the fixed-host discipline itself is covered by
 * [PlexAccountApiClientHostPinTest]'s source-grep. This file therefore tests
 * the PARSING/RETRY logic in isolation via [okhttp3.Interceptor]-substituted
 * responses on a real [OkHttpClient] pointed at [PLEX_TV_AUTHORITY] is
 * avoided (no live network in unit tests) — instead, [FakeInterceptorClient]
 * rewrites every request's URL to the local [MockWebServer] transparently,
 * preserving path/query/headers, letting the class's own literal-prefix
 * construction run unmodified while the actual socket connects locally.
 */
class PlexAccountApiClientTest {

    private lateinit var server: MockWebServer
    private lateinit var client: PlexAccountApiClient
    private val identity = PlexClientIdentity("device-id", "Pixel", "14", "1.0")
    private val keyPair = PlexEd25519.generate()

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        val redirectingClient = OkHttpClient.Builder()
            .addInterceptor { chain ->
                val original = chain.request()
                val redirected = original.url.newBuilder()
                    .scheme("http")
                    .host(server.hostName)
                    .port(server.port)
                    .build()
                chain.proceed(original.newBuilder().url(redirected).build())
            }
            .build()
        client = PlexAccountApiClient(redirectingClient)
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    // ---- PIN flow -----------------------------------------------------------

    @Test
    fun `createPin parses id and code, unauthenticated`() = runBlocking {
        server.enqueue(MockResponse().setBody("""{"id":42,"code":"ABCD"}"""))
        val pin = client.createPin(identity, keyPair)
        assertEquals(42L, pin.id)
        assertEquals("ABCD", pin.code)
        val recorded = server.takeRequest()
        assertNull("must be unauthenticated -- no token minted yet", recorded.getHeader("X-Plex-Token"))
        assertEquals("device-id", recorded.getHeader("X-Plex-Client-Identifier"))
    }

    @Test
    fun `createPin sends a flat jwk-only JSON body, no strong key (W-B12 cure, MyPlexJWTLogin _getCode non-oauth branch)`() = runBlocking {
        server.enqueue(MockResponse().setBody("""{"id":42,"code":"ABCD"}"""))
        client.createPin(identity, keyPair)
        val recorded = server.takeRequest()
        assertTrue("strong must NOT ride the URL", !recorded.path!!.contains("strong"))
        val body = org.json.JSONObject(recorded.body.readUtf8())
        // W-B12: strong is REMOVED entirely -- MyPlexJWTLogin.pin (~:2313-2320)
        // raises BadRequest for oauth=True, so the 4-char-PIN-at-plex.tv/link
        // flow this method serves is structurally always the non-oauth branch
        // (_getCode ~:2417-2420, {'jwk': ...} only -- no 'strong' key at all).
        assertTrue("strong must be ABSENT from the body entirely, not merely false", !body.has("strong"))
        // FLAT -- jwk is a sibling top-level key, NOT wrapped in device_authentication
        // (that wrapper was invented; ground truth is MyPlexJWTLogin._getCode
        // ~:2409-2420).
        assertTrue("jwk must be a top-level key, not wrapped", !body.has("device_authentication"))
        val jwk = body.getJSONObject("jwk")
        assertEquals("OKP", jwk.getString("kty"))
        assertEquals("Ed25519", jwk.getString("crv"))
        assertEquals(PlexEd25519.base64Url(keyPair.publicKeyBytes), jwk.getString("x"))
        assertEquals("sig", jwk.getString("use"))
        assertEquals("EdDSA", jwk.getString("alg"))
        assertEquals(keyPair.kid, jwk.getString("kid"))
    }

    @Test
    fun `createPin throws MalformedEnvelope when code is missing`() = runBlocking {
        server.enqueue(MockResponse().setBody("""{"id":42}"""))
        val thrown = runCatching { client.createPin(identity, keyPair) }.exceptionOrNull()
        assertTrue(thrown is PlexApiException.MalformedEnvelope)
    }

    @Test
    fun `pollPinOnce returns null authToken while pending, non-null once approved`() = runBlocking {
        server.enqueue(MockResponse().setBody("""{"id":42,"code":"ABCD"}"""))
        val pending = client.pollPinOnce(identity, 42L, "header.claims.signature")
        assertNull(pending.authToken)

        server.enqueue(MockResponse().setBody("""{"id":42,"code":"ABCD","authToken":"eyJsecrettoken"}"""))
        val approved = client.pollPinOnce(identity, 42L, "header.claims.signature")
        assertEquals("eyJsecrettoken", approved.authToken)
    }

    @Test
    fun `pollPinOnce sends deviceJWT as a query parameter (W-B11 cure, MyPlexJWTLogin _checkLogin)`() = runBlocking {
        server.enqueue(MockResponse().setBody("""{"id":42,"code":"ABCD"}"""))
        client.pollPinOnce(identity, 42L, "header.claims.signature")
        val recorded = server.takeRequest()
        assertTrue(
            "expected deviceJWT query param carrying the pre-signed assertion",
            recorded.path!!.contains("deviceJWT=header.claims.signature"),
        )
    }

    // ---- /api/v2/resources ----------------------------------------------------

    @Test
    fun `getResources drops relay=true connections at the parser (GT-3)`() = runBlocking {
        server.enqueue(
            MockResponse().setBody(
                """[{"clientIdentifier":"cid1","name":"MyServer","owned":true,"connections":[
                    {"uri":"https://1-2-3-4.plex.direct:32400","address":"1.2.3.4","port":32400,"local":false,"https":true,"relay":false},
                    {"uri":"https://relay.plex.tv/whatever","address":"relay","port":443,"local":false,"https":true,"relay":true}
                ]}]""",
            ),
        )
        val resources = client.getResources(identity, "token")
        assertEquals(1, resources.size)
        assertEquals(1, resources[0].connections.size)
        assertTrue(resources[0].connections[0].uri.contains("plex.direct"))
    }

    @Test
    fun `getResources yields empty list, not an exception, when the account has no reachable server`() = runBlocking {
        server.enqueue(MockResponse().setBody("[]"))
        val resources = client.getResources(identity, "token")
        assertTrue(resources.isEmpty())
    }

    @Test
    fun `getResources single-retries a 429 then succeeds`() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(429))
        server.enqueue(MockResponse().setBody("[]"))
        val resources = client.getResources(identity, "token")
        assertTrue(resources.isEmpty())
        assertEquals(2, server.requestCount)
    }

    @Test
    fun `getResources propagates a second consecutive 429 as OpsFailure, never coerced to empty`() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(429))
        server.enqueue(MockResponse().setResponseCode(429))
        val thrown = runCatching { client.getResources(identity, "token") }.exceptionOrNull()
        assertTrue(thrown is PlexApiException.OpsFailure)
        assertEquals(429, (thrown as PlexApiException.OpsFailure).httpCode)
    }

    // ---- Retry-After threading (W-B4, Noosphericus P1 + Logis/Scrutator P2 convergent) ----
    //
    // retryAfterMillisFrom is a thin accessor onto OpsFailure.retryAfterMs,
    // itself already unit-tested in isolation at PlexHttpChokePointTest --
    // these three exercise the FULL getResources retry path end to end, so a
    // future regression in the wiring between the two (not just either half
    // alone) is caught here.

    @Test
    fun `getResources honors a present Retry-After header, does not fall back to the default`() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(429).setHeader("Retry-After", "1"))
        server.enqueue(MockResponse().setBody("[]"))
        val startMs = System.currentTimeMillis()
        val resources = client.getResources(identity, "token")
        val elapsedMs = System.currentTimeMillis() - startMs
        assertTrue(resources.isEmpty())
        assertEquals(2, server.requestCount)
        assertTrue(
            "expected the honored 1s Retry-After to elapse, not an immediate retry",
            elapsedMs >= 900L,
        )
        assertTrue(
            "expected the honored 1s Retry-After, not the 2s DEFAULT_RESOURCES_BACKOFF_MS",
            elapsedMs < PlexAccountApiClient.DEFAULT_RESOURCES_BACKOFF_MS,
        )
    }

    @Test
    fun `getResources falls back to the default backoff when Retry-After is absent`() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(429))
        server.enqueue(MockResponse().setBody("[]"))
        val startMs = System.currentTimeMillis()
        val resources = client.getResources(identity, "token")
        val elapsedMs = System.currentTimeMillis() - startMs
        assertTrue(resources.isEmpty())
        assertTrue(
            "expected the DEFAULT_RESOURCES_BACKOFF_MS fallback to elapse",
            elapsedMs >= PlexAccountApiClient.DEFAULT_RESOURCES_BACKOFF_MS - 100L,
        )
    }

    @Test
    fun `getResources falls back to the default backoff when Retry-After is a garbage value`() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(429).setHeader("Retry-After", "not-a-number"))
        server.enqueue(MockResponse().setBody("[]"))
        val startMs = System.currentTimeMillis()
        val resources = client.getResources(identity, "token")
        val elapsedMs = System.currentTimeMillis() - startMs
        assertTrue(resources.isEmpty())
        assertTrue(
            "expected the DEFAULT_RESOURCES_BACKOFF_MS fallback to elapse for a garbage header",
            elapsedMs >= PlexAccountApiClient.DEFAULT_RESOURCES_BACKOFF_MS - 100L,
        )
    }

    // ---- account probe (PlexCredentialProvider's renewal primitive) ---------

    @Test
    fun `getUser carries X-Plex-Token header, never in the URL`() = runBlocking {
        server.enqueue(MockResponse().setBody("""{"username":"archmagos","email":"a@b.c"}"""))
        val user = client.getUser(identity, "secret-token")
        assertEquals("archmagos", user.username)
        val recorded = server.takeRequest()
        assertEquals("secret-token", recorded.getHeader("X-Plex-Token"))
        assertTrue("token must never ride the URL", !recorded.path!!.contains("secret-token"))
    }

    // ---- JWT device-assertion rotation (GT-D4 item 3) ------------------------

    @Test
    fun `fetchAuthNonce parses the nonce, unauthenticated`() = runBlocking {
        server.enqueue(MockResponse().setBody("""{"nonce":"abc123nonce"}"""))
        val nonce = client.fetchAuthNonce(identity)
        assertEquals("abc123nonce", nonce)
        val recorded = server.takeRequest()
        assertNull("a nonce fetch carries no bearer credential", recorded.getHeader("X-Plex-Token"))
    }

    @Test
    fun `fetchAuthNonce throws MalformedEnvelope when nonce is missing`() = runBlocking {
        server.enqueue(MockResponse().setBody("""{}"""))
        val thrown = runCatching { client.fetchAuthNonce(identity) }.exceptionOrNull()
        assertTrue(thrown is PlexApiException.MalformedEnvelope)
    }

    @Test
    fun `rotateToken sends the jwt body key and parses auth_token (W-B11 cure, MyPlexJWTLogin _exchangePlexJWT)`() = runBlocking {
        server.enqueue(MockResponse().setBody("""{"auth_token":"eyJnewtoken"}"""))
        val newToken = client.rotateToken(identity, "header.claims.signature")
        assertEquals("eyJnewtoken", newToken)
        val recorded = server.takeRequest()
        val body = org.json.JSONObject(recorded.body.readUtf8())
        assertEquals("header.claims.signature", body.getString("jwt"))
        assertTrue("assertion must not survive as the old, invented body key", !body.has("assertion"))
    }

    @Test
    fun `rotateToken throws AuthRejected on a 401 -- the device registration was rejected`() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(401))
        val thrown = runCatching { client.rotateToken(identity, "header.claims.signature") }.exceptionOrNull()
        assertTrue(thrown is PlexApiException.AuthRejected)
    }

    @Test
    fun `rotateToken throws MalformedEnvelope when auth_token is missing`() = runBlocking {
        server.enqueue(MockResponse().setBody("""{}"""))
        val thrown = runCatching { client.rotateToken(identity, "header.claims.signature") }.exceptionOrNull()
        assertTrue(thrown is PlexApiException.MalformedEnvelope)
    }

    // ---- Rite of the Trued Token — JSON-null must never impersonate a value --
    //
    // Plex's pending-PIN poll answers `{"authToken": null}` — the field PRESENT
    // with a JSON-null value. A bare optString would coerce that to the literal
    // "null" (non-empty), read as APPROVED with a bogus token on the first poll
    // (the Regent's field report: "requests a code momentarily but then says
    // Approved, but I have no Plex"). These pin the fold at the wire level.

    @Test
    fun `pollPinOnce reads a present JSON-null authToken as NOT approved (the reported false-approval)`() = runBlocking {
        server.enqueue(MockResponse().setBody("""{"id":42,"code":"ABCD","authToken":null}"""))
        val poll = client.pollPinOnce(identity, 42L, "header.claims.signature")
        assertNull("a pending {\"authToken\":null} must read as not-yet-approved, never the string \"null\"", poll.authToken)
    }

    @Test
    fun `pollPinOnce reads an empty authToken as NOT approved`() = runBlocking {
        server.enqueue(MockResponse().setBody("""{"id":42,"code":"ABCD","authToken":""}"""))
        assertNull(client.pollPinOnce(identity, 42L, "header.claims.signature").authToken)
    }

    @Test
    fun `pollPinOnce preserves a genuine token, including one that spells null`() = runBlocking {
        server.enqueue(MockResponse().setBody("""{"id":42,"authToken":"null"}"""))
        assertEquals("null", client.pollPinOnce(identity, 42L, "header.claims.signature").authToken)
    }

    @Test
    fun `createPin throws MalformedEnvelope on a JSON-null code, never hands back the string null`() = runBlocking {
        server.enqueue(MockResponse().setBody("""{"id":42,"code":null}"""))
        val thrown = runCatching { client.createPin(identity, keyPair) }.exceptionOrNull()
        assertTrue(thrown is PlexApiException.MalformedEnvelope)
    }

    @Test
    fun `fetchAuthNonce throws MalformedEnvelope on a JSON-null nonce`() = runBlocking {
        server.enqueue(MockResponse().setBody("""{"nonce":null}"""))
        val thrown = runCatching { client.fetchAuthNonce(identity) }.exceptionOrNull()
        assertTrue(thrown is PlexApiException.MalformedEnvelope)
    }

    @Test
    fun `rotateToken throws MalformedEnvelope on a JSON-null auth_token, never installs the string null as a credential`() = runBlocking {
        server.enqueue(MockResponse().setBody("""{"auth_token":null}"""))
        val thrown = runCatching { client.rotateToken(identity, "header.claims.signature") }.exceptionOrNull()
        assertTrue(thrown is PlexApiException.MalformedEnvelope)
    }

    @Test
    fun `getResources skips a connection whose uri is JSON-null, never admits the string null as a uri`() = runBlocking {
        server.enqueue(
            MockResponse().setBody(
                """[{"clientIdentifier":"cid1","name":"MyServer","owned":true,"connections":[
                    {"uri":null,"address":"1.2.3.4","port":32400,"local":false,"https":true,"relay":false},
                    {"uri":"https://1-2-3-4.plex.direct:32400","address":"1.2.3.4","port":32400,"local":false,"https":true,"relay":false}
                ]}]""",
            ),
        )
        val resources = client.getResources(identity, "token")
        assertEquals(1, resources.size)
        assertEquals("only the real-uri connection survives", 1, resources[0].connections.size)
        assertTrue(resources[0].connections[0].uri.contains("plex.direct"))
    }

    @Test
    fun `getResources skips a resource whose clientIdentifier is JSON-null`() = runBlocking {
        server.enqueue(
            MockResponse().setBody(
                """[{"clientIdentifier":null,"name":"Ghost","connections":[]},
                    {"clientIdentifier":"cid2","name":"Real","connections":[]}]""",
            ),
        )
        val resources = client.getResources(identity, "token")
        assertEquals(1, resources.size)
        assertEquals("cid2", resources[0].clientIdentifier)
    }
}
