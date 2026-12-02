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
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.voxmachinaaudio.player.engine.dsp.BiquadBand
import com.voxmachinaaudio.player.engine.dsp.EqConfiguration
import com.voxmachinaaudio.player.engine.dsp.EqMode
import com.voxmachinaaudio.player.engine.dsp.FilterType
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import org.json.JSONArray
import org.json.JSONObject

private val Context.eqDataStore by preferencesDataStore(name = "eq_config")

/**
 * DataStore-backed persistence for EQ configuration. Android-edge (Charter §I.6).
 *
 * Stores the active EQ configuration (mode, bands, enabled flag).
 * Restored on app start, applied at session assembly.
 */
class EqConfigStore(private val context: Context) {

    private val KEY_CONFIG = stringPreferencesKey("eq_configuration")

    /** Current EQ configuration, reactive. Defaults to flat 10-band Graphic. */
    val configuration: Flow<EqConfiguration> = context.eqDataStore.data.map { prefs ->
        val json = prefs[KEY_CONFIG]
        if (json != null) parseConfig(json) else defaultConfig()
    }

    /** Persist EQ configuration. */
    suspend fun save(config: EqConfiguration) {
        context.eqDataStore.edit { prefs ->
            prefs[KEY_CONFIG] = serializeConfig(config)
        }
    }

    private fun defaultConfig(): EqConfiguration = EqConfiguration(
        mode = EqMode.GRAPHIC,
        bands = emptyList(),
        enabled = false,
    )

    private fun serializeConfig(config: EqConfiguration): String {
        val obj = JSONObject()
        obj.put("mode", config.mode.name)
        obj.put("enabled", config.enabled)
        obj.put("preampDb", config.preampDb.toDouble())
        obj.put("userHeadroomDb", config.userHeadroomDb.toDouble())
        val bandsArr = JSONArray()
        config.bands.forEach { band ->
            val b = JSONObject()
            b.put("frequency", band.frequency.toDouble())
            b.put("gainDb", band.gainDb.toDouble())
            b.put("q", band.q.toDouble())
            b.put("type", band.type.name)
            b.put("enabled", band.enabled)
            bandsArr.put(b)
        }
        obj.put("bands", bandsArr)
        return obj.toString()
    }

    private fun parseConfig(json: String): EqConfiguration {
        return try {
            val obj = JSONObject(json)
            val mode = EqMode.valueOf(obj.getString("mode"))
            val enabled = obj.getBoolean("enabled")
            // Backward-compatible: old configs without preampDb/userHeadroomDb
            // parse with safe defaults. No user data loss on upgrade.
            val preampDb = obj.optDouble("preampDb", 0.0).toFloat()
            val userHeadroomDb = obj.optDouble(
                "userHeadroomDb",
                EqConfiguration.DEFAULT_HEADROOM_DB.toDouble(),
            ).toFloat()
            val bandsArr = obj.getJSONArray("bands")
            val bands = (0 until bandsArr.length()).map { i ->
                val b = bandsArr.getJSONObject(i)
                BiquadBand(
                    frequency = b.getDouble("frequency").toFloat(),
                    gainDb = b.getDouble("gainDb").toFloat(),
                    q = b.getDouble("q").toFloat(),
                    type = FilterType.valueOf(b.getString("type")),
                    enabled = b.getBoolean("enabled"),
                )
            }
            EqConfiguration(mode, bands, enabled, preampDb, userHeadroomDb)
        } catch (e: Exception) {
            defaultConfig()
        }
    }
}
