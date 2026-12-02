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

package com.voxmachinaaudio.player.network

import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Interceptor
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.TimeUnit

/**
 * Tests for [RedactingHttpLogger] — Native Tongues Gate A, R-G1-2.
 *
 * `redact` is exercised directly (no logcat capture needed — [Log] calls are
 * unmockable in a plain JVM unit test without Robolectric, and the redaction
 * LOGIC is fully contained in [RedactingHttpLogger.redact]). A separate
 * `intercept` test proves the interceptor is a transparent pass-through of
 * request/response bodies (it must never alter the actual network call —
 * only what is logged).
 */
class RedactingHttpLoggerTest {

    private val logger = RedactingHttpLogger()

    // ---------------------------------------------------------------------
    // redact() — one test per auth param, mixed, and none
    // ---------------------------------------------------------------------

    @Test
    fun `u param value is redacted, name preserved`() {
        val url = "http://nas.local:4040/rest/stream.view?u=alice&v=1.16.1".toHttpUrl()
        val redacted = logger.redact(url)
        assertTrue(redacted.contains("u=%5Bredacted%5D") || redacted.contains("u=[redacted]"))
        assertFalse(redacted.contains("u=alice"))
        assertTrue("non-auth param must survive untouched", redacted.contains("v=1.16.1"))
    }

    @Test
    fun `p param value is redacted, name preserved`() {
        val url = "http://nas.local:4040/rest/stream.view?p=hunter2".toHttpUrl()
        val redacted = logger.redact(url)
        assertFalse(redacted.contains("hunter2"))
        assertTrue(redacted.contains("p="))
    }

    @Test
    fun `t param value is redacted, name preserved`() {
        val url = "http://nas.local:4040/rest/stream.view?t=deadbeefcafe".toHttpUrl()
        val redacted = logger.redact(url)
        assertFalse(redacted.contains("deadbeefcafe"))
        assertTrue(redacted.contains("t="))
    }

    @Test
    fun `s param value is redacted, name preserved`() {
        val url = "http://nas.local:4040/rest/stream.view?s=abc123salt".toHttpUrl()
        val redacted = logger.redact(url)
        assertFalse(redacted.contains("abc123salt"))
        assertTrue(redacted.contains("s="))
    }

    @Test
    fun `apiKey param value is redacted, name preserved`() {
        val url = "http://nas.local:4040/rest/stream.view?apiKey=sk-live-secret".toHttpUrl()
        val redacted = logger.redact(url)
        assertFalse(redacted.contains("sk-live-secret"))
        assertTrue(redacted.contains("apiKey="))
    }

    @Test
    fun `jwt param value is redacted, name preserved`() {
        val url = "https://jelly.local:8096/art?jwt=eyJhbGciOiJI.secret.body".toHttpUrl()
        val redacted = logger.redact(url)
        assertFalse(redacted.contains("eyJhbGciOiJI"))
        assertTrue(redacted.contains("jwt="))
    }

    @Test
    fun `api_key param value is redacted, name preserved`() {
        val url = "http://jelly.local:8096/Items?api_key=sk-jelly-secret".toHttpUrl()
        val redacted = logger.redact(url)
        assertFalse(redacted.contains("sk-jelly-secret"))
        assertTrue(redacted.contains("api_key="))
    }

    @Test
    fun `ApiKey param value is redacted, name preserved`() {
        val url = "http://jelly.local:8096/Items?ApiKey=sk-jelly-secret2".toHttpUrl()
        val redacted = logger.redact(url)
        assertFalse(redacted.contains("sk-jelly-secret2"))
        assertTrue(redacted.contains("ApiKey="))
    }

    @Test
    fun `token param value is redacted, name preserved`() {
        val url = "http://jelly.local:8096/Items?token=eyJraWQiOiJ.jelly.secret".toHttpUrl()
        val redacted = logger.redact(url)
        assertFalse(redacted.contains("eyJraWQiOiJ"))
        assertTrue(redacted.contains("token="))
    }

    @Test
    fun `X-Plex-Token param value is redacted, name preserved`() {
        val url = "http://plex.local:32400/library/sections?X-Plex-Token=plex-secret-token".toHttpUrl()
        val redacted = logger.redact(url)
        assertFalse(redacted.contains("plex-secret-token"))
        assertTrue(redacted.contains("X-Plex-Token="))
    }

    @Test
    fun `deviceJWT param value is redacted, name preserved`() {
        // Native Tongues G4, W-B11 cure — PlexAccountApiClient.pollPinOnce now
        // sends a signed device-assertion JWT as this query param (traced to
        // MyPlexJWTLogin._checkLogin, cached reference myplex.py ~:2431-2450).
        val url = "https://clients.plex.tv/api/v2/pins/12345?deviceJWT=eyJhbGciOiJFZERTQSJ9.secret.body".toHttpUrl()
        val redacted = logger.redact(url)
        assertFalse(redacted.contains("eyJhbGciOiJFZERTQSJ9"))
        assertTrue(redacted.contains("deviceJWT="))
    }

    // ---------------------------------------------------------------------
    // Walked Seam G7 (P2-5) — newly-covered credential params + casing
    // ---------------------------------------------------------------------

    @Test
    fun `salt long-form param value is redacted, name preserved`() {
        val url = "http://nas.local:4040/rest/stream.view?salt=abc123salt&v=1.16.1".toHttpUrl()
        val redacted = logger.redact(url)
        assertFalse(redacted.contains("abc123salt"))
        assertTrue(redacted.contains("salt="))
    }

    @Test
    fun `password long-form param value is redacted, name preserved`() {
        val url = "http://nas.local:4040/rest/stream.view?password=hunter2&v=1.16.1".toHttpUrl()
        val redacted = logger.redact(url)
        assertFalse(redacted.contains("hunter2"))
        assertTrue(redacted.contains("password="))
    }

    @Test
    fun `access_token param value is redacted, name preserved`() {
        val url = "https://server/api?access_token=oauth-bearer-secret&page=1".toHttpUrl()
        val redacted = logger.redact(url)
        assertFalse(redacted.contains("oauth-bearer-secret"))
        assertTrue(redacted.contains("access_token="))
        assertTrue("non-auth param must survive untouched", redacted.contains("page=1"))
    }

    @Test
    fun `credential param names match case-insensitively`() {
        // Query-param names are not case-normalized by servers; the former exact-case
        // membership test leaked a value spelled with any non-canonical casing.
        val url = ("http://nas.local:4040/rest/stream.view" +
            "?Token=cap-secret&APIKEY=upper-secret&Salt=mixed-secret&Password=Caps1")
            .toHttpUrl()
        val redacted = logger.redact(url)
        assertFalse("Token (capitalized) must be redacted", redacted.contains("cap-secret"))
        assertFalse("APIKEY (upper) must be redacted", redacted.contains("upper-secret"))
        assertFalse("Salt (capitalized) must be redacted", redacted.contains("mixed-secret"))
        assertFalse("Password (capitalized) must be redacted", redacted.contains("Caps1"))
    }

    @Test
    fun `non-auth param untouched even when adjacent to newly redacted names`() {
        val url = ("http://jelly.local:8096/Items" +
            "?api_key=sk-jelly-secret&ApiKey=sk-jelly-secret2&token=jelly-tok" +
            "&X-Plex-Token=plex-tok&IncludeItemTypes=Audio&Recursive=true").toHttpUrl()
        val redacted = logger.redact(url)

        assertFalse(redacted.contains("sk-jelly-secret"))
        assertFalse(redacted.contains("jelly-tok"))
        assertFalse(redacted.contains("plex-tok"))
        assertTrue(
            "non-auth param must survive untouched even amid the widened redaction set",
            redacted.contains("IncludeItemTypes=Audio"),
        )
        assertTrue(redacted.contains("Recursive=true"))
    }

    @Test
    fun `mixed auth and non-auth params -- only auth values redacted`() {
        val url = ("http://nas.local:4040/rest/getAlbumList2.view" +
            "?u=alice&t=deadbeef&s=saltvalue&v=1.16.1&f=json&size=500").toHttpUrl()
        val redacted = logger.redact(url)

        assertFalse(redacted.contains("alice"))
        assertFalse(redacted.contains("deadbeef"))
        assertFalse(redacted.contains("saltvalue"))
        assertTrue("param names must survive", redacted.contains("u="))
        assertTrue(redacted.contains("t="))
        assertTrue(redacted.contains("s="))
        assertTrue("non-auth values must survive verbatim", redacted.contains("v=1.16.1"))
        assertTrue(redacted.contains("f=json"))
        assertTrue(redacted.contains("size=500"))
    }

    @Test
    fun `no query params -- URL unchanged`() {
        val url = "http://nas.local:4040/rest/ping.view".toHttpUrl()
        val redacted = logger.redact(url)
        assertEquals(url.toString(), redacted)
    }

    @Test
    fun `query params present but none are auth-named -- all values survive`() {
        val url = "http://nas.local:4040/rest/getArtists.view?f=json&v=1.16.1".toHttpUrl()
        val redacted = logger.redact(url)
        assertTrue(redacted.contains("f=json"))
        assertTrue(redacted.contains("v=1.16.1"))
        assertFalse(redacted.contains("redacted"))
    }

    @Test
    fun `scheme host port and path survive verbatim`() {
        val url = "https://music.example.com:4040/rest/stream.view?t=secret".toHttpUrl()
        val redacted = logger.redact(url)
        assertTrue(redacted.startsWith("https://music.example.com:4040/rest/stream.view"))
    }

    // ---------------------------------------------------------------------
    // redactHeaderValue() — preventive header wall, R-G2-1 (Native Tongues
    // Gate A). Pins the whole-header-value-on-scheme-match contract ahead
    // of any header logging this class gains.
    // ---------------------------------------------------------------------

    @Test
    fun `Authorization header with MediaBrowser scheme is whole-value redacted`() {
        val redacted = RedactingHttpLogger.redactHeaderValue(
            "Authorization",
            "MediaBrowser Client=\"VoxMachina\", Device=\"Pixel\", DeviceId=\"abc-123\", " +
                "Version=\"1.0\", Token=\"secret-tok\"",
        )
        assertEquals(RedactingHttpLogger.REDACTED_HEADER_VALUE, redacted)
        assertFalse(redacted.contains("secret-tok"))
        assertFalse(redacted.contains("abc-123"))
    }

    @Test
    fun `lowercase authorization header name is also whole-value redacted`() {
        val redacted = RedactingHttpLogger.redactHeaderValue(
            "authorization",
            "Bearer some-jellyfin-token",
        )
        assertEquals(RedactingHttpLogger.REDACTED_HEADER_VALUE, redacted)
    }

    @Test
    fun `mixed-case Authorization header name is also whole-value redacted`() {
        val redacted = RedactingHttpLogger.redactHeaderValue(
            "AUTHORIZATION",
            "Basic dXNlcjpwYXNz",
        )
        assertEquals(RedactingHttpLogger.REDACTED_HEADER_VALUE, redacted)
    }

    @Test
    fun `non-Authorization headers survive redactHeaderValue untouched`() {
        assertEquals(
            "application/json",
            RedactingHttpLogger.redactHeaderValue("Content-Type", "application/json"),
        )
        assertEquals(
            "VoxMachina/1.0",
            RedactingHttpLogger.redactHeaderValue("User-Agent", "VoxMachina/1.0"),
        )
    }

    // ---------------------------------------------------------------------
    // X-Plex-Token HEADER redaction — Native Tongues G4 Gate A, GT-2.
    // Distinct from the pre-existing X-Plex-Token QUERY-PARAM redaction
    // pinned above (`AUTH_PARAM_NAMES`) — this is the HEADER carrier
    // (`memory/proposed/campaign_rite_of_the_guarded_tongue.md` §3
    // "Credential carriage: HEADER ONLY").
    // ---------------------------------------------------------------------

    @Test
    fun `X-Plex-Token header value is whole-value redacted`() {
        val redacted = RedactingHttpLogger.redactHeaderValue("X-Plex-Token", "plex-secret-token")
        assertEquals(RedactingHttpLogger.REDACTED_HEADER_VALUE, redacted)
        assertFalse(redacted.contains("plex-secret-token"))
    }

    @Test
    fun `lowercase x-plex-token header name is also whole-value redacted`() {
        val redacted = RedactingHttpLogger.redactHeaderValue("x-plex-token", "plex-secret-token")
        assertEquals(RedactingHttpLogger.REDACTED_HEADER_VALUE, redacted)
    }

    @Test
    fun `Authorization header redaction is unaffected by the X-Plex-Token addition`() {
        val redacted = RedactingHttpLogger.redactHeaderValue("Authorization", "Bearer some-token")
        assertEquals(RedactingHttpLogger.REDACTED_HEADER_VALUE, redacted)
    }

    @Test
    fun `redactHeaderValue never leaks a sub-field regex extraction of Token`() {
        // A comma/quote-bearing Client or Device value must not confuse a naive
        // Token="..." regex approach into under- or over-redacting — this class
        // never attempts sub-field extraction at all: the WHOLE value is gone.
        val redacted = RedactingHttpLogger.redactHeaderValue(
            "Authorization",
            "MediaBrowser Client=\"Vox, \"\"Machina\"\"\", Token=\"leak-me\"",
        )
        assertFalse(redacted.contains("leak-me"))
        assertFalse(redacted.contains("Vox"))
        assertEquals(RedactingHttpLogger.REDACTED_HEADER_VALUE, redacted)
    }

    // ---------------------------------------------------------------------
    // intercept() — transparent pass-through of the actual request/response
    // ---------------------------------------------------------------------

    @Test
    fun `intercept does not alter the request or response passed to proceed`() {
        val request = Request.Builder()
            .url("http://nas.local:4040/rest/stream.view?u=alice&t=secret")
            .build()

        var proceedRequest: Request? = null
        val chain = object : Interceptor.Chain {
            override fun request(): Request = request
            override fun proceed(request: Request): Response {
                proceedRequest = request
                return Response.Builder()
                    .request(request)
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("ok")
                    .build()
            }
            override fun connection() = null
            override fun call(): okhttp3.Call = throw UnsupportedOperationException()
            override fun connectTimeoutMillis() = 2000
            override fun withConnectTimeout(timeout: Int, unit: TimeUnit) = this
            override fun readTimeoutMillis() = 2000
            override fun withReadTimeout(timeout: Int, unit: TimeUnit) = this
            override fun writeTimeoutMillis() = 2000
            override fun withWriteTimeout(timeout: Int, unit: TimeUnit) = this
        }

        val response = logger.intercept(chain)

        assertEquals(200, response.code)
        assertEquals(
            "the interceptor must forward the ORIGINAL request untouched — " +
                "redaction is a logging-only concern, never a request mutation",
            request,
            proceedRequest,
        )
    }
}
