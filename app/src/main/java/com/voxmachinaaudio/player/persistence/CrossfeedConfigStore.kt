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
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.voxmachinaaudio.player.engine.dsp.CrossfeedConfiguration
import com.voxmachinaaudio.player.engine.dsp.CrossfeedPreset
import com.voxmachinaaudio.player.engine.dsp.CrossfeedVoicing
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

private val Context.crossfeedDataStore by preferencesDataStore(name = "crossfeed_config")

/**
 * DataStore-backed persistence for crossfeed configuration. Android-edge
 * (Charter §I.6).
 *
 * Stores the user-controllable crossfeed fields (master enable, preset
 * selection, and the custom voicing's cut frequency and level). The preset is
 * stored as its enum name and parsed back via [CrossfeedPreset.valueOf]; the
 * custom voicing is two integers, read back through [CrossfeedVoicing.of], and
 * absent keys read as Natural's numbers.
 *
 * Mirrors [ConvolverConfigStore]'s shape exactly.
 */
class CrossfeedConfigStore(private val context: Context) {

    private val KEY_ENABLED = booleanPreferencesKey("crossfeed_enabled")
    private val KEY_PRESET = stringPreferencesKey("crossfeed_preset")
    private val KEY_CUSTOM_CUT_HZ = intPreferencesKey("crossfeed_custom_cut_hz")
    private val KEY_CUSTOM_LEVEL_TENTHS_DB = intPreferencesKey("crossfeed_custom_level_tenths_db")

    /** Current crossfeed configuration, reactive. Defaults to disabled / MEDIUM preset, Custom at Natural's numbers. */
    val configuration: Flow<CrossfeedConfiguration> = context.crossfeedDataStore.data.map { prefs ->
        CrossfeedConfiguration(
            enabled = prefs[KEY_ENABLED] ?: false,
            preset = prefs[KEY_PRESET]?.let { name ->
                try { CrossfeedPreset.valueOf(name) } catch (_: IllegalArgumentException) { CrossfeedPreset.MEDIUM }
            } ?: CrossfeedPreset.MEDIUM,
            custom = CrossfeedVoicing.of(
                prefs[KEY_CUSTOM_CUT_HZ] ?: CrossfeedPreset.DEFAULT_CUSTOM.cutHz,
                prefs[KEY_CUSTOM_LEVEL_TENTHS_DB] ?: CrossfeedPreset.DEFAULT_CUSTOM.levelTenthsDb,
            ),
        )
    }

    /** Persist crossfeed configuration. */
    suspend fun save(config: CrossfeedConfiguration) {
        context.crossfeedDataStore.edit { prefs ->
            prefs[KEY_ENABLED] = config.enabled
            prefs[KEY_PRESET] = config.preset.name
            prefs[KEY_CUSTOM_CUT_HZ] = config.custom.cutHz
            prefs[KEY_CUSTOM_LEVEL_TENTHS_DB] = config.custom.levelTenthsDb
        }
    }
}
