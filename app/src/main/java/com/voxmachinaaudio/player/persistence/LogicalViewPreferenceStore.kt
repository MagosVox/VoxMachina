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
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn

private val Context.logicalViewDataStore by preferencesDataStore(
    name = "logical_view_preference",
)

/**
 * DataStore-backed persistence for the Library logical-view toggle.
 *
 * Android-edge (Charter §I.6). Mirrors the per-feature ConfigStore pattern.
 *
 * Persists three states via two keys:
 *  - `set` = true  + `enabled` = true  → user explicitly chose ON
 *  - `set` = true  + `enabled` = false → user explicitly chose OFF
 *  - `set` = false                     → never set; effective default is
 *    derived live from `song_logical_membership` row count (ON when any
 *    membership row exists, OFF otherwise).
 *
 * Once the user explicitly picks a state via the Library overflow menu, the
 * persisted choice wins for subsequent sessions; the live-count predicate
 * only governs the "never set" path.
 */
class LogicalViewPreferenceStore(
    private val context: Context,
    scope: CoroutineScope,
) {

    private val KEY_SET = booleanPreferencesKey("logical_view_user_set")
    private val KEY_ENABLED = booleanPreferencesKey("logical_view_enabled")

    /** True iff the user has explicitly set the toggle (either ON or OFF). */
    val userSet: StateFlow<Boolean> = context.logicalViewDataStore.data
        .map { prefs -> prefs[KEY_SET] ?: false }
        .stateIn(scope, SharingStarted.Eagerly, false)

    /**
     * The user's persisted choice. Only meaningful when [userSet] is true.
     * When [userSet] is false this emits its DataStore default `false` and
     * the caller must combine with the live membership-count predicate.
     */
    val userChoice: StateFlow<Boolean> = context.logicalViewDataStore.data
        .map { prefs -> prefs[KEY_ENABLED] ?: false }
        .stateIn(scope, SharingStarted.Eagerly, false)

    /** Persist an explicit choice. Sets [userSet] = true. */
    suspend fun setEnabled(enabled: Boolean) {
        context.logicalViewDataStore.edit { prefs ->
            prefs[KEY_SET] = true
            prefs[KEY_ENABLED] = enabled
        }
    }

    /** Erase the explicit choice (returns to live-count default). Test/debug only. */
    suspend fun clear() {
        context.logicalViewDataStore.edit { prefs ->
            prefs.remove(KEY_SET)
            prefs.remove(KEY_ENABLED)
        }
    }

    companion object {
        /**
         * Pure resolver: combine a user-set marker, user choice, and live
         * membership-row presence into the effective toggle value.
         *
         * Rule: explicit choice wins; otherwise default ON when any membership
         * row exists, OFF when none.
         */
        fun resolveEffective(userSet: Boolean, userChoice: Boolean, hasMemberships: Boolean): Boolean =
            if (userSet) userChoice else hasMemberships

        /**
         * Convenience: combine three [Flow]s into the effective live toggle
         * stream. Provided as a helper so the ViewModel and tests share the
         * same composition.
         */
        fun effectiveFlow(
            userSet: Flow<Boolean>,
            userChoice: Flow<Boolean>,
            hasMemberships: Flow<Boolean>,
        ): Flow<Boolean> = kotlinx.coroutines.flow.combine(userSet, userChoice, hasMemberships) { s, c, m ->
            resolveEffective(s, c, m)
        }
    }
}
