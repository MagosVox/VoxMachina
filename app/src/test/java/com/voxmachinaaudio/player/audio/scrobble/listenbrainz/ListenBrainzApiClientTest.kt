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

package com.voxmachinaaudio.player.audio.scrobble.listenbrainz

import com.voxmachinaaudio.player.audio.scrobble.ScrobbleMetadata
import com.voxmachinaaudio.player.audio.scrobble.db.PendingScrobbleEntity
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Unit tests for [ListenBrainzApiClient] JSON payload construction and response parsing.
 *
 * Uses an OkHttp [Interceptor] to capture outbound requests and return
 * canned responses — no network, no MockWebServer dependency.
 *
 * Rite of Attestation — Gate C tests.
 */
class ListenBrainzApiClientTest {

    // -- helpers ---------------------------------------------------------

    /** Interceptor that captures the last request body and returns a canned response. */
    private class CapturingInterceptor(private val responseJson: String) : Interceptor {
        var lastRequestBody: String? = null
            private set
        var lastAuthHeader: String? = null
            private set
        var lastUrl: String? = null
            private set

        override fun intercept(chain: Interceptor.Chain): Response {
            val request = chain.request()
            lastUrl = request.url.toString()
            lastAuthHeader = request.header("Authorization")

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

    private fun clientWith(interceptor: CapturingInterceptor): OkHttpClient =
        OkHttpClient.Builder().addInterceptor(interceptor).build()

    // -- validateToken ---------------------------------------------------

    @Test
    fun `validateToken parses valid response`() = runBlocking {
        val interceptor = CapturingInterceptor(
            """{"valid": true, "user_name": "archmagos"}"""
        )
        val api = ListenBrainzApiClient(clientWith(interceptor))

        val result = api.validateToken("test-token")

        assertTrue(result.valid)
        assertEquals("archmagos", result.username)
        assertEquals("Token test-token", interceptor.lastAuthHeader)
        assertTrue(interceptor.lastUrl!!.endsWith("/1/validate-token"))
    }

    @Test
    fun `validateToken parses invalid response`() = runBlocking {
        val interceptor = CapturingInterceptor(
            """{"valid": false, "message": "Invalid token."}"""
        )
        val api = ListenBrainzApiClient(clientWith(interceptor))

        val result = api.validateToken("bad-token")

        assertFalse(result.valid)
        assertEquals("Invalid token.", result.message)
    }

    // -- submitNowPlaying ------------------------------------------------

    @Test
    fun `submitNowPlaying sends correct JSON payload`() = runBlocking {
        val interceptor = CapturingInterceptor("""{"status": "ok"}""")
        val api = ListenBrainzApiClient(clientWith(interceptor))

        val meta = ScrobbleMetadata(
            artist = "Mechanicum",
            trackTitle = "Litany of Ignition",
            album = "Forgeworld Anthems",
            albumArtist = null,
            durationMs = 240_000,
            trackNumber = 3,
            mbid = null,
        )

        api.submitNowPlaying(meta, "my-token")

        val body = JSONObject(interceptor.lastRequestBody!!)
        assertEquals("playing_now", body.getString("listen_type"))

        val listen = body.getJSONArray("payload").getJSONObject(0)
        val trackMeta = listen.getJSONObject("track_metadata")
        assertEquals("Mechanicum", trackMeta.getString("artist_name"))
        assertEquals("Litany of Ignition", trackMeta.getString("track_name"))
        assertEquals("Forgeworld Anthems", trackMeta.getString("release_name"))

        val info = trackMeta.getJSONObject("additional_info")
        assertEquals(240_000, info.getLong("duration_ms"))
        assertEquals(3, info.getInt("tracknumber"))
        assertFalse(info.has("recording_mbid"))

        assertEquals("Token my-token", interceptor.lastAuthHeader)
        assertTrue(interceptor.lastUrl!!.endsWith("/1/submit-listens"))
    }

    @Test
    fun `submitNowPlaying includes MBID when present`() = runBlocking {
        val interceptor = CapturingInterceptor("""{"status": "ok"}""")
        val api = ListenBrainzApiClient(clientWith(interceptor))

        val meta = ScrobbleMetadata(
            artist = "Mechanicum",
            trackTitle = "Binary Psalm",
            album = null,
            albumArtist = null,
            durationMs = 180_000,
            trackNumber = null,
            mbid = "abc-123-def",
        )

        api.submitNowPlaying(meta, "tok")

        val body = JSONObject(interceptor.lastRequestBody!!)
        val info = body.getJSONArray("payload")
            .getJSONObject(0)
            .getJSONObject("track_metadata")
            .getJSONObject("additional_info")

        assertEquals("abc-123-def", info.getString("recording_mbid"))
    }

    @Test
    fun `submitNowPlaying omits release_name when album is null`() = runBlocking {
        val interceptor = CapturingInterceptor("""{"status": "ok"}""")
        val api = ListenBrainzApiClient(clientWith(interceptor))

        val meta = ScrobbleMetadata(
            artist = "Mechanicum",
            trackTitle = "Sine Wave",
            album = null,
            albumArtist = null,
            durationMs = 60_000,
            trackNumber = null,
        )

        api.submitNowPlaying(meta, "tok")

        val trackMeta = JSONObject(interceptor.lastRequestBody!!)
            .getJSONArray("payload")
            .getJSONObject(0)
            .getJSONObject("track_metadata")

        assertFalse(trackMeta.has("release_name"))
    }

    @Test
    fun `submitNowPlaying omits tracknumber when null`() = runBlocking {
        val interceptor = CapturingInterceptor("""{"status": "ok"}""")
        val api = ListenBrainzApiClient(clientWith(interceptor))

        val meta = ScrobbleMetadata(
            artist = "Mechanicum",
            trackTitle = "Void",
            album = "X",
            albumArtist = null,
            durationMs = 100_000,
            trackNumber = null,
        )

        api.submitNowPlaying(meta, "tok")

        val info = JSONObject(interceptor.lastRequestBody!!)
            .getJSONArray("payload")
            .getJSONObject(0)
            .getJSONObject("track_metadata")
            .getJSONObject("additional_info")

        assertFalse(info.has("tracknumber"))
    }

    // -- submitBatch -----------------------------------------------------

    @Test
    fun `submitBatch sends import listen_type with listened_at`() = runBlocking {
        val interceptor = CapturingInterceptor("""{"status": "ok"}""")
        val api = ListenBrainzApiClient(clientWith(interceptor))

        val entries = listOf(
            PendingScrobbleEntity(
                id = 1,
                serviceId = "listenbrainz",
                artist = "Alpha",
                trackTitle = "One",
                album = "Album A",
                albumArtist = null,
                durationMs = 200_000,
                trackNumber = 1,
                mbid = null,
                timestampMs = 1_700_000_000_000, // epoch ms
            ),
            PendingScrobbleEntity(
                id = 2,
                serviceId = "listenbrainz",
                artist = "Beta",
                trackTitle = "Two",
                album = null,
                albumArtist = null,
                durationMs = 300_000,
                trackNumber = null,
                mbid = "mbid-xyz",
                timestampMs = 1_700_001_000_000,
            ),
        )

        val result = api.submitBatch(entries, "batch-tok")

        assertTrue(result.accepted)
        assertEquals("ok", result.message)

        val body = JSONObject(interceptor.lastRequestBody!!)
        assertEquals("import", body.getString("listen_type"))

        val payload = body.getJSONArray("payload")
        assertEquals(2, payload.length())

        // First entry
        val first = payload.getJSONObject(0)
        assertEquals(1_700_000_000, first.getLong("listened_at"))
        assertEquals("Alpha", first.getJSONObject("track_metadata").getString("artist_name"))
        assertFalse(
            first.getJSONObject("track_metadata")
                .getJSONObject("additional_info")
                .has("recording_mbid")
        )

        // Second entry — has MBID, no album
        val second = payload.getJSONObject(1)
        assertEquals(1_700_001_000, second.getLong("listened_at"))
        assertEquals(
            "mbid-xyz",
            second.getJSONObject("track_metadata")
                .getJSONObject("additional_info")
                .getString("recording_mbid")
        )
        assertFalse(second.getJSONObject("track_metadata").has("release_name"))
    }
}
