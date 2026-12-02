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
import com.voxmachinaaudio.player.audio.scrobble.UserAgentInterceptor
import com.voxmachinaaudio.player.audio.scrobble.db.PendingScrobbleEntity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject

/**
 * Thin HTTP client for the ListenBrainz submission API.
 *
 * All network I/O runs on [Dispatchers.IO]. JSON payloads are assembled
 * with [org.json.JSONObject] — no third-party serialisation dependency.
 *
 * [executeSubmit] throws [ListenBrainzAuthException] on HTTP 401 and
 * [ListenBrainzRateLimitException] on HTTP 429 so the worker can discriminate auth
 * failures from transient failures without brittle message-string matching.
 *
 * [UserAgentInterceptor] applied to the default [OkHttpClient] so all
 * outbound requests carry `VoxMachina/<version> Android/<release>`.
 */
class ListenBrainzApiClient(
    private val client: OkHttpClient = OkHttpClient.Builder()
        .addInterceptor(UserAgentInterceptor())
        .build(),
) {

    /**
     * Validates a user token against the ListenBrainz API.
     *
     * @return [ListenBrainzValidationResult] with [ListenBrainzValidationResult.valid] = true
     *         and the associated [ListenBrainzValidationResult.username] on success,
     *         or valid = false with a diagnostic [ListenBrainzValidationResult.message] on failure.
     */
    suspend fun validateToken(token: String): ListenBrainzValidationResult =
        withContext(Dispatchers.IO) {
            val request = Request.Builder()
                .url("$BASE_URL/1/validate-token")
                .header("Authorization", "Token $token")
                .get()
                .build()

            val response = client.newCall(request).execute()
            val body = response.body.string()
            val json = JSONObject(body)

            ListenBrainzValidationResult(
                valid = json.optBoolean("valid", false),
                username = json.optString("user_name").takeIf { it.isNotEmpty() },
                message = json.optString("message").takeIf { it.isNotEmpty() },
            )
        }

    /**
     * Submits a "now playing" notification for the given track.
     */
    suspend fun submitNowPlaying(meta: ScrobbleMetadata, token: String): Unit =
        withContext(Dispatchers.IO) {
            val payload = buildSubmitPayload("playing_now", listOf(buildListenEntry(meta)))
            executeSubmit(payload, token)
        }

    /**
     * Submits a batch of pending scrobbles as an "import" listen type.
     *
     * @return [SubmitResult] indicating whether the server accepted the payload.
     */
    suspend fun submitBatch(
        entries: List<PendingScrobbleEntity>,
        token: String,
    ): SubmitResult = withContext(Dispatchers.IO) {
        val listenArray = JSONArray()
        for (entry in entries) {
            val listen = buildListenEntry(
                artist = entry.artist,
                trackTitle = entry.trackTitle,
                album = entry.album,
                durationMs = entry.durationMs,
                trackNumber = entry.trackNumber,
                mbid = entry.mbid,
            )
            listen.put("listened_at", entry.timestampMs / 1000)
            listenArray.put(listen)
        }

        val payload = JSONObject().apply {
            put("listen_type", "import")
            put("payload", listenArray)
        }

        val response = executeSubmit(payload, token)
        val body = response.body.string()
        val json = JSONObject(body)

        SubmitResult(
            accepted = response.isSuccessful,
            message = json.optString("status").takeIf { it.isNotEmpty() },
        )
    }


    private fun buildSubmitPayload(listenType: String, listens: List<JSONObject>): JSONObject {
        val array = JSONArray()
        for (listen in listens) array.put(listen)
        return JSONObject().apply {
            put("listen_type", listenType)
            put("payload", array)
        }
    }

    private fun buildListenEntry(meta: ScrobbleMetadata): JSONObject =
        buildListenEntry(
            artist = meta.artist,
            trackTitle = meta.trackTitle,
            album = meta.album,
            durationMs = meta.durationMs,
            trackNumber = meta.trackNumber,
            mbid = meta.mbid,
        )

    private fun buildListenEntry(
        artist: String,
        trackTitle: String,
        album: String?,
        durationMs: Long,
        trackNumber: Int?,
        mbid: String?,
    ): JSONObject {
        val additionalInfo = JSONObject().apply {
            if (mbid != null) put("recording_mbid", mbid)
            put("duration_ms", durationMs)
            if (trackNumber != null) put("tracknumber", trackNumber)
        }

        val trackMetadata = JSONObject().apply {
            put("artist_name", artist)
            put("track_name", trackTitle)
            if (album != null) put("release_name", album)
            put("additional_info", additionalInfo)
        }

        return JSONObject().apply {
            put("track_metadata", trackMetadata)
        }
    }

    /**
     * Executes a submit-listens HTTP POST and returns the response.
     *
     * Typed exceptions are thrown at this
     * single choke point rather than at [submitBatch] / [submitNowPlaying] so both callers
     * are covered uniformly:
     * - HTTP 401 → [ListenBrainzAuthException] — worker catches, returns Result.failure().
     * - HTTP 429 → [ListenBrainzRateLimitException] — worker catches, returns Result.retry().
     * - Now Playing path: [ListenBrainzTarget.nowPlaying] wraps [submitNowPlaying] in
     *   catch(Exception), so both typed exceptions are safely absorbed there without a new
     *   catch site.
     */
    private fun executeSubmit(payload: JSONObject, token: String): okhttp3.Response {
        val requestBody = payload.toString()
            .toRequestBody("application/json; charset=utf-8".toMediaType())

        val request = Request.Builder()
            .url("$BASE_URL/1/submit-listens")
            .header("Authorization", "Token $token")
            .post(requestBody)
            .build()

        val response = client.newCall(request).execute()
        // On 401/429 the body is unread by callers; closing here returns the
        // connection to the OkHttp pool instead of leaving it on GC finalization.
        when (response.code) {
            401 -> {
                val msg = "ListenBrainz auth rejected (HTTP 401): ${response.message}"
                response.close()
                throw ListenBrainzAuthException(msg)
            }
            429 -> {
                val msg = "ListenBrainz rate limited (HTTP 429): ${response.message}"
                response.close()
                throw ListenBrainzRateLimitException(msg)
            }
        }
        return response
    }

    companion object {
        internal const val BASE_URL = "https://api.listenbrainz.org"
    }
}

/**
 * Result of a token validation request.
 */
data class ListenBrainzValidationResult(
    val valid: Boolean,
    val username: String?,
    val message: String?,
)

/**
 * Result of a batch submission request.
 */
data class SubmitResult(
    val accepted: Boolean,
    val message: String?,
)
