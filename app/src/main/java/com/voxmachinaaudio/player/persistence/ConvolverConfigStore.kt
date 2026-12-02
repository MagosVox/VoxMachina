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
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.voxmachinaaudio.player.engine.dsp.ConvolverConfiguration
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

private val Context.convolverDataStore by preferencesDataStore(name = "convolver_config")

/**
 * DataStore-backed persistence for convolver configuration. Android-edge
 * (Charter §I.6).
 *
 * Stores the three user-controllable convolver fields (master enable,
 * active IR URI, active IR display name). The IR sample buffer itself is
 * NOT persisted here — only the URI and display name persist. When the service
 * starts it opens the URI again, after the seed, and loads the room (the startup
 * restore); if the file cannot be opened, or not in
 * time, the card says so and the URI and name stay here.
 *
 * Read ONCE per engine instance, by the service's cold seed when it starts (with the other three saved DSP settings), to seed the
 * engine's wanted room; from then on it is a sink, written behind the engine's intent. Nothing reads it
 * back to the engine after the seed.
 *
 * Mirrors [EqConfigStore]'s shape exactly. Uses individual typed preferences
 * keys instead of a JSON blob because the convolver's configuration surface
 * is small enough to not need a structured serializer.
 *
 * Note: the legacy `convolver_bypassed` preference key is no longer read or
 * written (the convolver has no
 * bypass). Old persisted values are silently ignored — they don't
 * influence the new on/off-only configuration.
 */
class ConvolverConfigStore(private val context: Context) {

    private val KEY_ENABLED = booleanPreferencesKey("convolver_enabled")
    private val KEY_IR_URI = stringPreferencesKey("convolver_ir_uri")
    private val KEY_IR_DISPLAY_NAME = stringPreferencesKey("convolver_ir_display_name")

    /** Current convolver configuration, reactive. Defaults to all-off / no-IR. */
    val configuration: Flow<ConvolverConfiguration> = context.convolverDataStore.data.map { prefs ->
        ConvolverConfiguration(
            enabled = prefs[KEY_ENABLED] ?: false,
            activeIrUri = prefs[KEY_IR_URI],
            activeIrDisplayName = prefs[KEY_IR_DISPLAY_NAME],
        )
    }

    /** Persist convolver configuration. */
    suspend fun save(config: ConvolverConfiguration) {
        context.convolverDataStore.edit { prefs ->
            prefs[KEY_ENABLED] = config.enabled
            if (config.activeIrUri != null) {
                prefs[KEY_IR_URI] = config.activeIrUri
            } else {
                prefs.remove(KEY_IR_URI)
            }
            if (config.activeIrDisplayName != null) {
                prefs[KEY_IR_DISPLAY_NAME] = config.activeIrDisplayName
            } else {
                prefs.remove(KEY_IR_DISPLAY_NAME)
            }
        }
    }
}
