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

package com.voxmachinaaudio.player.data.enrichment.submission

import android.content.Context
import android.content.SharedPreferences
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey

/**
 * Encrypted storage for the listener's **personal** AcoustID API key.
 *
 * **Distinct from [com.voxmachinaaudio.player.BuildConfig.ACOUSTID_API_KEY]**
 * — that is the app-level `client` key
 * [com.voxmachinaaudio.player.data.enrichment.network.AcoustIdApiClient]
 * uses for `/v2/lookup` reads. This class stores the listener's OWN key,
 * obtained from their acoustid.org account sign-in, entered by the listener
 * themselves. Submission
 * authenticates with BOTH: `client` = the app key, `user` = this class's
 * stored value (the user's own key only, never the app key, goes in the
 * `user` parameter; the app `client` key still identifies the
 * application to AcoustID per its own protocol, unchanged from lookup).
 *
 * **Mirrors [com.voxmachinaaudio.player.audio.scrobble.lastfm.LastFmKeystore]'s
 * exact structure** — `EncryptedSharedPreferences` + `MasterKey(AES256_GCM)`,
 * a process-singleton `object`, `Context`-parameterized methods (Android
 * [Context] required — the "edge" layer per charter I.6). A single key today
 * (no username/session-state sibling the scrobble keystores carry) — `delete`
 * and `deleteAll` are therefore equivalent, both kept for interface parity
 * with the sibling keystores and so a future second field (e.g. a cached
 * acoustid.org username) has an unambiguous "wipe everything" call site
 * already in place.
 *
 * [com.voxmachinaaudio.player.MainActivity]'s
 * `acoustIdSubmissionVm` factory binds [load]/[store]/[delete] to
 * [com.voxmachinaaudio.player.ui.viewmodel.AcoustIdSubmissionViewModel]'s
 * `loadKey`/`storeKey`/`clearKey` seams, driven by the listener's own
 * key-entry/remove-key actions on [com.voxmachinaaudio.player.ui.screens.enrichment.AcoustIdSubmissionScreen].
 */
object AcoustIdKeystore {

    private const val PREFS_NAME = "acoustid_submission_secure_prefs"
    private const val KEY_USER_KEY = "acoustid_user_key"

    /** Stores the listener's personal AcoustID API key, replacing any prior value. */
    fun store(context: Context, key: String) {
        prefs(context).edit().putString(KEY_USER_KEY, key).apply()
    }

    /** Loads the listener's personal AcoustID API key, or `null` if none is stored. */
    fun load(context: Context): String? =
        prefs(context).getString(KEY_USER_KEY, null)

    /** Clears the stored personal AcoustID API key. */
    fun delete(context: Context) {
        prefs(context).edit().remove(KEY_USER_KEY).apply()
    }

    /** Wipes all state this keystore holds — today identical to [delete] (single-key
     *  store), kept as its own entry point for parity with the sibling keystores'
     *  "sign-out is total" contract and any future second field. */
    fun deleteAll(context: Context) {
        prefs(context).edit()
            .remove(KEY_USER_KEY)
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
