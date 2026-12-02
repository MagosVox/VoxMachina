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
import androidx.datastore.preferences.core.floatPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.voxmachinaaudio.player.engine.dsp.AuditoryCompConfiguration
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

private val Context.auditoryCompDataStore by preferencesDataStore(name = "auditory_comp_config")

/**
 * DataStore-backed persistence for auditory compensation configuration.
 * Android-edge (Charter I.6).
 *
 * Stores the two user-controllable fields (master enable, reference listening
 * level in dB SPL). Mirrors [CrossfeedConfigStore]'s shape exactly.
 */
class AuditoryCompConfigStore(private val context: Context) {

    private val KEY_ENABLED = booleanPreferencesKey("auditory_comp_enabled")
    private val KEY_REFERENCE_DB = floatPreferencesKey("auditory_comp_reference_db")

    /** Current auditory compensation configuration, reactive. Defaults to disabled / 75 dB SPL. */
    val configuration: Flow<AuditoryCompConfiguration> = context.auditoryCompDataStore.data.map { prefs ->
        AuditoryCompConfiguration(
            enabled = prefs[KEY_ENABLED] ?: false,
            referenceLevelDb = prefs[KEY_REFERENCE_DB] ?: 75f,
        )
    }

    /** Persist auditory compensation configuration. */
    suspend fun save(config: AuditoryCompConfiguration) {
        context.auditoryCompDataStore.edit { prefs ->
            prefs[KEY_ENABLED] = config.enabled
            prefs[KEY_REFERENCE_DB] = config.referenceLevelDb
        }
    }
}
