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

package com.voxmachinaaudio.player.persistence

import android.content.Context
import android.util.Log
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.preferencesOf
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.first
import java.io.IOException

private val Context.silentPetitionDataStore by preferencesDataStore(
    name = "silent_petition_prefs",
)

/**
 * DataStore-backed persistence for the silent review petition: the two
 * install-scoped facts the in-app review card needs.
 *
 * **Third sibling of the single-flag DataStore idiom** ([QuietSurfacePreferenceStore],
 * [LoudnessAcquisitionPreferenceStore]): own DataStore file (`silent_petition_prefs`),
 * never shared, so the flags can never collide on a key or a file schema (the
 * house collision rule). Unlike its siblings this store carries NO `StateFlow` and
 * no hydration machinery: its only reader is a sequential coroutine that takes one
 * `first()` read per evaluation ([readOnce]), hydrated by construction — there is no
 * Compose reader and therefore no stale-`false` window to gate.
 *
 * Two keys:
 *  - [KEY_NAME_PETITIONED] — set after `launchReviewFlow` has been CALLED (never
 *    before: never-swallow outranks never-twice). One-way for
 *    the life of the install; there is no reset but [clearAllForTest].
 *  - [KEY_NAME_BASELINE_MS] — the Sanctum audible-ms sum recorded at the first
 *    evaluation under this version; written once, never rewritten.
 *
 * Install-scoped; excluded from backup/transfer (see `data_extraction_rules.xml`) because the
 * Sanctum it is baselined against does not travel either.
 *
 * @param dataStore the backing store; the [Context] constructor supplies the production
 *  one, tests supply a file-backed or failing one.
 */
class SilentPetitionStore internal constructor(
    private val dataStore: DataStore<Preferences>,
) {
    constructor(context: Context) : this(context.applicationContext.silentPetitionDataStore)

    /** The persisted facts as of one read. */
    data class State(val petitioned: Boolean, val baselineMs: Long?)

    /**
     * One cold read straight off the DataStore file — a single `first()`, no
     * subscription. **Fail-closed:** an unreadable store ([IOException], e.g. a
     * corrupt preferences file) is reported as `petitioned = true` for that evaluation
     * (logged at debug), so a damaged store can neither crash a silent petition nor
     * produce an endless card.
     */
    suspend fun readOnce(): State {
        val prefs = dataStore.data
            .catch { e ->
                if (e !is IOException) throw e
                Log.d(TAG, "silent_petition_prefs unreadable; treating as petitioned (fail-closed)", e)
                emit(preferencesOf(keyPetitioned to true))
            }
            .first()
        return State(
            petitioned = prefs[keyPetitioned] ?: false,
            baselineMs = prefs[keyBaselineMs],
        )
    }

    /**
     * Record the baseline — write-once in fact: a second call finds the key present and is a
     * no-op, so the stored baseline can never be moved. Awaited; a throwing edit propagates.
     */
    suspend fun writeBaseline(baselineMs: Long) {
        dataStore.edit { prefs -> if (keyBaselineMs !in prefs) prefs[keyBaselineMs] = baselineMs }
    }

    /**
     * Record that the review flow has been launched. Awaited; idempotent — writing
     * `true` over `true` changes nothing observable. A throwing edit propagates.
     */
    suspend fun markPetitioned() {
        dataStore.edit { prefs -> prefs[keyPetitioned] = true }
    }

    /** Test-only teardown — clears both keys (mirrors the siblings' `clearAllForTest`). */
    suspend fun clearAllForTest() {
        dataStore.edit { prefs -> prefs.clear() }
    }

    private val keyPetitioned = booleanPreferencesKey(KEY_NAME_PETITIONED)
    private val keyBaselineMs = longPreferencesKey(KEY_NAME_BASELINE_MS)

    private companion object {
        const val TAG = "SilentPetitionStore"
        const val KEY_NAME_PETITIONED = "petitioned"
        const val KEY_NAME_BASELINE_MS = "baseline_ms"
    }
}
