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

import com.voxmachinaaudio.player.BuildConfig
import java.net.URLEncoder

/**
 * Manages the Last.fm OAuth flow logic.
 * Pure Kotlin — the actual Activity / intent launching is done at the edge
 * (`MainActivity.SettingsRoute`), not here. Charter I.6: "Android at the edge."
 *
 * The deep-link callback URI
 * appended to the auth URL so Last.fm redirects back to our custom scheme
 * on user approval.
 */
class LastFmAuthHelper(
    private val apiClient: LastFmApiClient,
) {

    companion object {
        /**
         * Custom URI for the Last.fm OAuth deep-link callback.
         *
         * Read from `BuildConfig.LASTFM_CALLBACK_URI`, which `app/build.gradle.kts`
         * generates from `lastfmCallbackScheme` + `lastfmCallbackHost`.
         * The same strings set the manifest placeholders read by `AndroidManifest.xml`'s
         * `<data>` element. MainActivity's callback guards match against this value.
         */
        // Not `const val` — BuildConfig fields are Java static final, not Kotlin
        // compile-time constants, so the value must be read at class init.
        val LASTFM_CALLBACK_URI: String = BuildConfig.LASTFM_CALLBACK_URI
    }

    /** Step 1: fetch a request token from the Last.fm API. */
    suspend fun fetchRequestToken(): String = apiClient.getToken()

    /**
     * Step 2: build the URL the user must visit to authorize the app.
     * Appends URL-encoded callback URI so Last.fm redirects to our custom scheme
     * on user approval.
     */
    fun buildAuthUrl(token: String): String {
        val encodedCallback = URLEncoder.encode(LASTFM_CALLBACK_URI, "UTF-8")
        return "https://www.last.fm/api/auth/?api_key=${apiClient.apiKey}&token=$token&cb=$encodedCallback"
    }

    /** Step 3: exchange the authorized token for a persistent session. */
    suspend fun completeAuth(token: String): LastFmSession = apiClient.getSession(token)
}
