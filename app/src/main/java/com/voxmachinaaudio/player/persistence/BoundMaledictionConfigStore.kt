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
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.map

private val Context.boundMaledictionDataStore by preferencesDataStore(
    name = "bound_malediction_config",
)

/**
 * DataStore-backed persistence for the Bound Malediction Daemon master enable flag.
 *
 * Android-edge (Charter §I.6). Mirrors [EqConfigStore] / [ConvolverConfigStore] /
 * [DsdOverrideStore] shape — per-feature ConfigStore pattern. Vox does NOT have a
 * SettingsRepository pattern; this is the precedented approach.
 *
 * [enabled] is exposed as [StateFlow] (not a cold [kotlinx.coroutines.flow.Flow]) so
 * that [kotlinx.coroutines.flow.combine] callers at the PlaybackService boundary
 * receive an immediate replay emission — combine() requires every upstream to emit at
 * least once before the combined flow emits.
 *
 * Default is `true`: the daemon runs unless the user explicitly disables it.
 */
class BoundMaledictionConfigStore(
    private val context: Context,
    scope: CoroutineScope,
) {

    private val KEY_ENABLED = booleanPreferencesKey("bound_malediction_enabled")

    /**
     * Whether the Bound Malediction Daemon is enabled. Defaults to `true`.
     * Exposed as [StateFlow] for replay-guaranteed combine() semantics.
     */
    val enabled: StateFlow<Boolean> = context.boundMaledictionDataStore.data
        .map { prefs -> prefs[KEY_ENABLED] ?: true }
        .stateIn(
            scope = scope,
            started = SharingStarted.Eagerly,
            initialValue = true,
        )

    /** Persist the enabled flag. */
    suspend fun setEnabled(enabled: Boolean) {
        context.boundMaledictionDataStore.edit { prefs ->
            prefs[KEY_ENABLED] = enabled
        }
    }
}
