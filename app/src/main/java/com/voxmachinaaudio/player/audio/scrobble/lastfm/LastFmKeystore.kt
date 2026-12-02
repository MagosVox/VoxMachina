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

import android.content.Context
import android.content.SharedPreferences
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey

/**
 * Encrypted storage for Last.fm session credentials and in-flight OAuth state.
 * Android [Context] required — this is the "edge" layer per charter I.6.
 *
 * Also holds the pending request token —
 * so the OAuth round-trip survives a process kill during the browser step.
 */
object LastFmKeystore {

    private const val PREFS_NAME = "lastfm_secure_prefs"
    private const val KEY_SESSION_KEY = "session_key"
    private const val KEY_USERNAME = "username"

    /**
     * Key for the in-flight OAuth request token.
     * Stored before launching the browser; cleared after `completeAuth` succeeds or fails.
     */
    private const val KEY_PENDING_REQUEST_TOKEN = "pending_request_token"

    fun storeSessionKey(context: Context, key: String) {
        prefs(context).edit().putString(KEY_SESSION_KEY, key).apply()
    }

    fun loadSessionKey(context: Context): String? =
        prefs(context).getString(KEY_SESSION_KEY, null)

    fun deleteSessionKey(context: Context) {
        prefs(context).edit().remove(KEY_SESSION_KEY).apply()
    }

    fun storeUsername(context: Context, username: String) {
        prefs(context).edit().putString(KEY_USERNAME, username).apply()
    }

    fun loadUsername(context: Context): String? =
        prefs(context).getString(KEY_USERNAME, null)


    /** Stores the in-flight OAuth request token before launching the browser. */
    fun storePendingRequestToken(context: Context, token: String) {
        prefs(context).edit().putString(KEY_PENDING_REQUEST_TOKEN, token).apply()
    }

    /** Loads the in-flight OAuth request token; returns null if none is stored. */
    fun loadPendingRequestToken(context: Context): String? =
        prefs(context).getString(KEY_PENDING_REQUEST_TOKEN, null)

    /** Clears the in-flight OAuth request token after auth completes or fails. */
    fun clearPendingRequestToken(context: Context) {
        prefs(context).edit().remove(KEY_PENDING_REQUEST_TOKEN).apply()
    }


    fun deleteAll(context: Context) {
        prefs(context).edit()
            .remove(KEY_SESSION_KEY)
            .remove(KEY_USERNAME)
            .remove(KEY_PENDING_REQUEST_TOKEN)
            .apply()
    }

    private fun prefs(context: Context): SharedPreferences {
        val masterKey = MasterKey.Builder(context)
            .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
            .build()
        return EncryptedSharedPreferences.create(
            context,
            PREFS_NAME,
            masterKey,
            EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
            EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM,
        )
    }
}
