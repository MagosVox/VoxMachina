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

package com.voxmachinaaudio.player.common

import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import java.io.IOException
import javax.crypto.AEADBadTagException

private const val TAG = "EncryptedPrefs"

// Tink ships its protobuf shaded and not on the compile classpath, so it is matched by name.
private const val TINK_BAD_PROTO = "InvalidProtocolBufferException"

/**
 * Opens the named [EncryptedSharedPreferences] file, resetting it once if its keys are gone.
 * Android deletes an app's Keystore keys at uninstall while kept data survives, so the file
 * can outlive the key that wraps it; it is then deleted and opened fresh (signed out), and a
 * second failure propagates. Only the lost-key signature resets ([AEADBadTagException] or
 * Tink's `InvalidProtocolBufferException`); every other failure propagates untouched.
 */
internal fun openEncryptedPrefsOrReset(context: Context, name: String): SharedPreferences {
    val masterKey = MasterKey.Builder(context)
        .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
        .build()
    fun open() = EncryptedSharedPreferences.create(
        context,
        name,
        masterKey,
        EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
        EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM,
    )
    return try {
        open()
    } catch (e: Exception) {
        if (!isLostKey(e)) throw e
        reset(context, name)
        open()
    }
}

private fun isLostKey(e: Exception): Boolean =
    e is AEADBadTagException || (e is IOException && e.javaClass.simpleName == TINK_BAD_PROTO)

private fun reset(context: Context, name: String) {
    Log.w(TAG, "Encrypted prefs '$name' unreadable with the current key; resetting it")
    context.deleteSharedPreferences(name)
}
