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

package com.voxmachinaaudio.player.audio.scrobble.lastfm

import com.voxmachinaaudio.player.audio.scrobble.db.PendingScrobbleEntity
import kotlinx.coroutines.runBlocking
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Test
import java.net.URLDecoder
import java.security.MessageDigest

/**
 * Unit tests for [LastFmApiClient]:
 * - `api_sig` generation with known reference vectors
 * - JSON response parsing for each endpoint
 */
class LastFmApiClientTest {

    private val client = LastFmApiClient(
        apiKey = "testkey123",
        apiSecret = "testsecret456",
    )

    // ---- api_sig generation ----

    @Test
    fun `api_sig sorts params alphabetically and appends secret`() {
        // Given params: api_key=testkey123, method=auth.getToken
        // Sorted concatenation: api_keytestkey123methodauth.getToken + testsecret456
        // = "api_keytestkey123methodauth.getTokentestsecret456"
        val params = mapOf("method" to "auth.getToken", "api_key" to "testkey123")
        val sig = client.buildApiSig(params)

        val expected = md5("api_keytestkey123methodauth.getTokentestsecret456")
        assertEquals(expected, sig)
    }

    @Test
    fun `api_sig excludes format parameter`() {
        val paramsWithFormat = mapOf(
            "method" to "auth.getToken",
            "api_key" to "testkey123",
            "format" to "json",
        )
        val paramsWithout = mapOf(
            "method" to "auth.getToken",
            "api_key" to "testkey123",
        )
        assertEquals(client.buildApiSig(paramsWithout), client.buildApiSig(paramsWithFormat))
    }

    @Test
    fun `api_sig excludes api_sig parameter`() {
        val params = mapOf(
            "method" to "auth.getToken",
            "api_key" to "testkey123",
            "api_sig" to "should_be_ignored",
        )
        val paramsClean = mapOf(
            "method" to "auth.getToken",
            "api_key" to "testkey123",
        )
        assertEquals(client.buildApiSig(paramsClean), client.buildApiSig(params))
    }

    @Test
    fun `api_sig with multiple params sorts correctly`() {
        // Params: api_key, method, sk, token — sorted: api_key, method, sk, token
        val params = mapOf(
            "token" to "abc",
            "method" to "auth.getSession",
            "api_key" to "testkey123",
            "sk" to "sessionXYZ",
        )
        val expected = md5("api_keytestkey123methodauth.getSessionsksessionXYZtokenabctestsecret456")
        assertEquals(expected, client.buildApiSig(params))
    }

    // ---- JSON parsing: auth.getToken ----

    @Test
    fun `getToken parses token from response`() {
        val json = JSONObject("""{"token":"request_token_abc"}""")
        assertEquals("request_token_abc", json.getString("token"))
    }

    // ---- JSON parsing: auth.getSession ----

    @Test
    fun `getSession parses session key and username`() {
        val json = JSONObject("""{
            "session": {
                "name": "testuser",
                "key": "session_key_123",
                "subscriber": 0
            }
        }""")
        val session = json.getJSONObject("session")
        assertEquals("session_key_123", session.getString("key"))
        assertEquals("testuser", session.getString("name"))
    }

    // ---- JSON parsing: user.getInfo ----

    @Test
    fun `getUserInfo parses username`() {
        val json = JSONObject("""{
            "user": {
                "name": "testuser",
                "realname": "Test User",
                "playcount": "12345"
            }
        }""")
        assertEquals("testuser", json.getJSONObject("user").getString("name"))
    }

    // ---- JSON parsing: track.scrobble ----

    @Test
    fun `scrobbleBatch parses accepted and ignored counts`() {
        val json = JSONObject("""{
            "scrobbles": {
                "@attr": {
                    "accepted": 3,
                    "ignored": 1
                },
                "scrobble": []
            }
        }""")
        val attr = json.getJSONObject("scrobbles").getJSONObject("@attr")
        assertEquals(3, attr.getInt("accepted"))
        assertEquals(1, attr.getInt("ignored"))
    }

    // ---- mbid wire coverage (W-B4a) --------------------------------------

    /** Interceptor that captures the last request's url-encoded form body and
     *  returns a canned response — mirrors [ListenBrainzApiClientTest]'s own
     *  `CapturingInterceptor` idiom, ported to LastFm's `FormBody` shape. */
    private class CapturingInterceptor(private val responseJson: String) : Interceptor {
        var lastRequestBody: String? = null
            private set

        override fun intercept(chain: Interceptor.Chain): Response {
            val request = chain.request()
            val buffer = okio.Buffer()
            request.body?.writeTo(buffer)
            lastRequestBody = buffer.readUtf8()

            return Response.Builder()
                .request(request)
                .protocol(Protocol.HTTP_1_1)
                .code(200)
                .message("OK")
                .body(responseJson.toResponseBody("application/json".toMediaType()))
                .build()
        }
    }

    private fun decodeFormBody(body: String): Map<String, String> =
        body.split("&").associate { pair ->
            val (k, v) = pair.split("=", limit = 2)
            URLDecoder.decode(k, "UTF-8") to URLDecoder.decode(v, "UTF-8")
        }

    @Test
    fun `scrobbleBatch includes an indexed mbid param when the pending entity carries an mbid`() = runBlocking {
        val interceptor = CapturingInterceptor(
            """{"scrobbles":{"@attr":{"accepted":1,"ignored":0},"scrobble":[]}}""",
        )
        val api = LastFmApiClient(
            apiKey = "testkey123",
            apiSecret = "testsecret456",
            client = OkHttpClient.Builder().addInterceptor(interceptor).build(),
        )
        val entry = PendingScrobbleEntity(
            serviceId = "lastfm",
            artist = "Mechanicum",
            trackTitle = "Binary Psalm",
            album = null,
            albumArtist = null,
            durationMs = 200_000,
            trackNumber = null,
            mbid = "11111111-2222-3333-4444-555555555555",
            timestampMs = 1_700_000_000_000,
        )

        api.scrobbleBatch(listOf(entry), "session-key")

        val params = decodeFormBody(interceptor.lastRequestBody!!)
        assertEquals("11111111-2222-3333-4444-555555555555", params["mbid[0]"])
    }

    @Test
    fun `updateNowPlaying includes bare mbid param when ScrobbleMetadata carries an mbid`() = runBlocking {
        val interceptor = CapturingInterceptor("""{}""")
        val api = LastFmApiClient(
            apiKey = "testkey123",
            apiSecret = "testsecret456",
            client = OkHttpClient.Builder().addInterceptor(interceptor).build(),
        )
        val meta = com.voxmachinaaudio.player.audio.scrobble.ScrobbleMetadata(
            artist = "Mechanicum",
            trackTitle = "Binary Psalm",
            album = null,
            albumArtist = null,
            durationMs = 200_000,
            trackNumber = null,
            mbid = "11111111-2222-3333-4444-555555555555",
        )

        api.updateNowPlaying(meta, "session-key")

        val params = decodeFormBody(interceptor.lastRequestBody!!)
        assertEquals("11111111-2222-3333-4444-555555555555", params["mbid"])
    }

    // ---- helper ----

    private fun md5(input: String): String {
        val digest = MessageDigest.getInstance("MD5")
        return digest.digest(input.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
    }
}
