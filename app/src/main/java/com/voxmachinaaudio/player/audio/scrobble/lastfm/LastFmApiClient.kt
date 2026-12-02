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

import android.util.Log
import com.voxmachinaaudio.player.audio.scrobble.ScrobbleMetadata
import com.voxmachinaaudio.player.audio.scrobble.UserAgentInterceptor
import com.voxmachinaaudio.player.audio.scrobble.db.PendingScrobbleEntity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.FormBody
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.security.MessageDigest

/**
 * Thin HTTP client for the Last.fm API v2.
 * All methods are suspend and dispatch blocking OkHttp calls onto [Dispatchers.IO].
 *
 * [UserAgentInterceptor] is applied via the default [OkHttpClient] so all
 * outbound requests carry `VoxMachina/<version> Android/<release>`.
 */
open class LastFmApiClient(
    internal val apiKey: String,
    private val apiSecret: String,
    private val client: OkHttpClient = OkHttpClient.Builder()
        .addInterceptor(UserAgentInterceptor())
        .build(),
) {

    companion object {
        private const val TAG = "LastFmApiClient"
        private const val BASE_URL = "https://ws.audioscrobbler.com/2.0/"

        val BUILD_API_KEY: String get() = com.voxmachinaaudio.player.BuildConfig.LASTFM_API_KEY
        val BUILD_API_SECRET: String get() = com.voxmachinaaudio.player.BuildConfig.LASTFM_API_SECRET
    }


    /** [auth.getToken] — returns a request token for the auth flow. */
    suspend fun getToken(): String {
        val params = mapOf("method" to "auth.getToken", "api_key" to apiKey)
        val signed = params + ("api_sig" to buildApiSig(params))
        val json = post(signed)
        return json.getString("token")
    }

    /** [auth.getSession] — exchanges a request token for a session key + username. */
    suspend fun getSession(token: String): LastFmSession {
        val params = mapOf(
            "method" to "auth.getSession",
            "api_key" to apiKey,
            "token" to token,
        )
        val signed = params + ("api_sig" to buildApiSig(params))
        val json = post(signed)
        val session = json.getJSONObject("session")
        return LastFmSession(
            sessionKey = session.getString("key"),
            username = session.getString("name"),
        )
    }

    /** [user.getInfo] — returns the username for the authenticated session. */
    suspend fun getUserInfo(sessionKey: String): String {
        val params = mapOf(
            "method" to "user.getInfo",
            "api_key" to apiKey,
            "sk" to sessionKey,
        )
        val signed = params + ("api_sig" to buildApiSig(params))
        val json = post(signed)
        return json.getJSONObject("user").getString("name")
    }

    /** [track.updateNowPlaying] — notifies Last.fm of the currently playing track. */
    open suspend fun updateNowPlaying(meta: ScrobbleMetadata, sessionKey: String) {
        val params = buildTrackParams(meta) + mapOf(
            "method" to "track.updateNowPlaying",
            "api_key" to apiKey,
            "sk" to sessionKey,
        )
        val signed = params + ("api_sig" to buildApiSig(params))
        post(signed)
    }

    /**
     * [track.scrobble] — submits up to 50 scrobble entries in a single batch.
     * Returns counts of accepted vs ignored entries.
     */
    suspend fun scrobbleBatch(
        entries: List<PendingScrobbleEntity>,
        sessionKey: String,
    ): ScrobbleBatchResult {
        require(entries.size in 1..50) { "Batch size must be 1..50, was ${entries.size}" }

        val params = mutableMapOf(
            "method" to "track.scrobble",
            "api_key" to apiKey,
            "sk" to sessionKey,
        )
        entries.forEachIndexed { i, e ->
            params["artist[$i]"] = e.artist
            params["track[$i]"] = e.trackTitle
            params["timestamp[$i]"] = (e.timestampMs / 1000).toString()
            e.album?.let { params["album[$i]"] = it }
            e.albumArtist?.let { params["albumArtist[$i]"] = it }
            e.trackNumber?.let { params["trackNumber[$i]"] = it.toString() }
            e.mbid?.let { params["mbid[$i]"] = it }
            if (e.durationMs > 0) params["duration[$i]"] = (e.durationMs / 1000).toString()
        }

        val signed = params + ("api_sig" to buildApiSig(params))
        val json = post(signed)

        val scrobbles = json.getJSONObject("scrobbles")
        val attr = scrobbles.getJSONObject("@attr")
        return ScrobbleBatchResult(
            accepted = attr.getInt("accepted"),
            ignored = attr.getInt("ignored"),
        )
    }


    private fun buildTrackParams(meta: ScrobbleMetadata): Map<String, String> = buildMap {
        put("artist", meta.artist)
        put("track", meta.trackTitle)
        meta.album?.let { put("album", it) }
        meta.albumArtist?.let { put("albumArtist", it) }
        if (meta.durationMs > 0) put("duration", (meta.durationMs / 1000).toString())
        meta.trackNumber?.let { put("trackNumber", it.toString()) }
        meta.mbid?.let { put("mbid", it) }
    }

    /**
     * Computes the `api_sig` parameter per Last.fm signing rules:
     * 1. Sort params alphabetically by key (excluding `format` and `api_sig`).
     * 2. Concatenate as key1value1key2value2... + apiSecret.
     * 3. MD5 hex digest.
     */
    internal fun buildApiSig(params: Map<String, String>): String {
        val filtered = params.filter { it.key != "format" && it.key != "api_sig" }
        val sorted = filtered.toSortedMap()
        val concatenated = sorted.entries.joinToString("") { "${it.key}${it.value}" } + apiSecret
        return md5Hex(concatenated)
    }

    private fun md5Hex(input: String): String {
        val digest = MessageDigest.getInstance("MD5")
        val bytes = digest.digest(input.toByteArray(Charsets.UTF_8))
        return bytes.joinToString("") { "%02x".format(it) }
    }

    private suspend fun post(params: Map<String, String>): JSONObject = withContext(Dispatchers.IO) {
        val bodyBuilder = FormBody.Builder()
        params.forEach { (k, v) -> bodyBuilder.add(k, v) }
        bodyBuilder.add("format", "json")

        val request = Request.Builder()
            .url(BASE_URL)
            .post(bodyBuilder.build())
            .build()

        val response = client.newCall(request).execute()
        val bodyString = response.body.string()

        if (!response.isSuccessful) {
            Log.e(TAG, "Last.fm API error ${response.code}: $bodyString")
            throw LastFmApiException(response.code, bodyString)
        }

        val json = JSONObject(bodyString)
        if (json.has("error")) {
            val code = json.getInt("error")
            val message = json.optString("message", "Unknown error")
            Log.e(TAG, "Last.fm API logical error $code: $message")
            throw LastFmApiException(code, message)
        }

        json
    }
}

/** Wraps Last.fm API-level errors (HTTP or logical). */
class LastFmApiException(val code: Int, message: String) : Exception("Last.fm error $code: $message")

data class LastFmSession(val sessionKey: String, val username: String)

data class ScrobbleBatchResult(val accepted: Int, val ignored: Int)
