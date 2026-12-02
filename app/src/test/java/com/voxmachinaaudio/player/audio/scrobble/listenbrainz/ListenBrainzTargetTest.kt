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
import kotlinx.coroutines.runBlocking
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

/**
 * Unit tests for [ListenBrainzTarget].
 *
 * Verifies that the target delegates to [ListenBrainzApiClient] when a token
 * is present and silently no-ops when the token is null or the API throws.
 *
 * Rite of Attestation — Gate C tests.
 */
class ListenBrainzTargetTest {

    private val sampleMeta = ScrobbleMetadata(
        artist = "Mechanicum",
        trackTitle = "Litany of Ignition",
        album = "Forgeworld Anthems",
        albumArtist = null,
        durationMs = 240_000,
        trackNumber = 1,
    )

    // -- interceptor helpers ---------------------------------------------

    private class TrackingInterceptor : Interceptor {
        var callCount = 0
            private set
        var lastBody: String? = null
            private set
        var lastToken: String? = null
            private set
        var shouldThrow: IOException? = null

        override fun intercept(chain: Interceptor.Chain): Response {
            shouldThrow?.let { throw it }
            callCount++
            val request = chain.request()
            lastToken = request.header("Authorization")
            val buffer = okio.Buffer()
            request.body?.writeTo(buffer)
            lastBody = buffer.readUtf8()

            return Response.Builder()
                .request(request)
                .protocol(Protocol.HTTP_1_1)
                .code(200)
                .message("OK")
                .body("""{"status":"ok"}""".toResponseBody("application/json".toMediaType()))
                .build()
        }
    }

    private fun apiClientWith(interceptor: TrackingInterceptor): ListenBrainzApiClient =
        ListenBrainzApiClient(
            OkHttpClient.Builder().addInterceptor(interceptor).build()
        )

    // -- tests -----------------------------------------------------------

    @Test
    fun `serviceId is listenbrainz`() {
        val target = ListenBrainzTarget(
            ListenBrainzApiClient(), // won't be called
            tokenProvider = { "tok" },
        )
        assertEquals("listenbrainz", target.serviceId)
    }

    @Test
    fun `nowPlaying delegates to API client when token present`() = runBlocking {
        val interceptor = TrackingInterceptor()
        val target = ListenBrainzTarget(
            apiClient = apiClientWith(interceptor),
            tokenProvider = { "my-token" },
        )

        target.nowPlaying(sampleMeta)

        assertEquals(1, interceptor.callCount)
        assertEquals("Token my-token", interceptor.lastToken)

        val body = JSONObject(interceptor.lastBody!!)
        assertEquals("playing_now", body.getString("listen_type"))
    }

    @Test
    fun `nowPlaying no-ops when token is null`() = runBlocking {
        val interceptor = TrackingInterceptor()
        val target = ListenBrainzTarget(
            apiClient = apiClientWith(interceptor),
            tokenProvider = { null },
        )

        target.nowPlaying(sampleMeta)

        assertEquals(0, interceptor.callCount)
    }

    @Test
    fun `nowPlaying swallows API exceptions`() = runBlocking {
        val interceptor = TrackingInterceptor().apply {
            shouldThrow = IOException("Network down")
        }
        val target = ListenBrainzTarget(
            apiClient = apiClientWith(interceptor),
            tokenProvider = { "tok" },
        )

        // Should not throw
        target.nowPlaying(sampleMeta)
        assertTrue("Exception was swallowed", true)
    }
}
