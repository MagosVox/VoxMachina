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
import com.voxmachinaaudio.player.engine.dsp.EqMode
import com.voxmachinaaudio.player.engine.dsp.FilterType
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import org.json.JSONArray
import org.json.JSONObject

private val Context.eqPresetDataStore by preferencesDataStore(name = "eq_presets")

/**
 * DataStore-backed persistence for user-saved EQ presets. Android-edge (Charter §I.6).
 *
 * No factory presets — user builds their own. Presets are mode-specific:
 * a Graphic preset cannot be loaded in Parametric mode and vice versa.
 */
class EqPresetStore(private val context: Context) {

    data class EqPreset(
        /** Stable UUID — survives rename. Used by DeviceEqBindingStore. */
        val id: String = java.util.UUID.randomUUID().toString(),
        val name: String,
        val mode: EqMode,
        val bands: List<BiquadBand>,
    )

    private val KEY_PRESETS = stringPreferencesKey("user_presets")

    /** All user-saved presets, reactive. */
    val presets: Flow<List<EqPreset>> = context.eqPresetDataStore.data.map { prefs ->
        val json = prefs[KEY_PRESETS] ?: "[]"
        parsePresets(json)
    }

    /** Save a preset. Overwrites if name already exists for the same mode (preserves id). */
    suspend fun save(name: String, mode: EqMode, bands: List<BiquadBand>) {
        context.eqPresetDataStore.edit { prefs ->
            val current = parsePresets(prefs[KEY_PRESETS] ?: "[]").toMutableList()
            val existingId = current.find { it.name == name && it.mode == mode }?.id
            current.removeAll { it.name == name && it.mode == mode }
            current.add(EqPreset(id = existingId ?: java.util.UUID.randomUUID().toString(), name = name, mode = mode, bands = bands))
            prefs[KEY_PRESETS] = serializePresets(current)
        }
    }

    /** Delete a preset by name and mode. */
    suspend fun delete(name: String, mode: EqMode) {
        context.eqPresetDataStore.edit { prefs ->
            val current = parsePresets(prefs[KEY_PRESETS] ?: "[]").toMutableList()
            current.removeAll { it.name == name && it.mode == mode }
            prefs[KEY_PRESETS] = serializePresets(current)
        }
    }

    /** Rename a preset. No-op if the old name doesn't exist. */
    suspend fun rename(oldName: String, newName: String, mode: EqMode) {
        context.eqPresetDataStore.edit { prefs ->
            val current = parsePresets(prefs[KEY_PRESETS] ?: "[]").toMutableList()
            val index = current.indexOfFirst { it.name == oldName && it.mode == mode }
            if (index >= 0) {
                current[index] = current[index].copy(name = newName)
                prefs[KEY_PRESETS] = serializePresets(current)
            }
        }
    }

    private fun serializePresets(presets: List<EqPreset>): String {
        val arr = JSONArray()
        presets.forEach { preset ->
            val obj = JSONObject()
            obj.put("id", preset.id)
            obj.put("name", preset.name)
            obj.put("mode", preset.mode.name)
            val bandsArr = JSONArray()
            preset.bands.forEach { band ->
                val b = JSONObject()
                b.put("frequency", band.frequency.toDouble())
                b.put("gainDb", band.gainDb.toDouble())
                b.put("q", band.q.toDouble())
                b.put("type", band.type.name)
                b.put("enabled", band.enabled)
                bandsArr.put(b)
            }
            obj.put("bands", bandsArr)
            arr.put(obj)
        }
        return arr.toString()
    }

    private fun parsePresets(json: String): List<EqPreset> {
        return try {
            val arr = JSONArray(json)
            (0 until arr.length()).map { i ->
                val obj = arr.getJSONObject(i)
                // Backward-compat: old presets without id get a new UUID
                val id = obj.optString("id", "").ifEmpty { java.util.UUID.randomUUID().toString() }
                val name = obj.getString("name")
                val mode = EqMode.valueOf(obj.getString("mode"))
                val bandsArr = obj.getJSONArray("bands")
                val bands = (0 until bandsArr.length()).map { j ->
                    val b = bandsArr.getJSONObject(j)
                    BiquadBand(
                        frequency = b.getDouble("frequency").toFloat(),
                        gainDb = b.getDouble("gainDb").toFloat(),
                        q = b.getDouble("q").toFloat(),
                        type = FilterType.valueOf(b.getString("type")),
                        enabled = b.getBoolean("enabled"),
                    )
                }
                EqPreset(id, name, mode, bands)
            }
        } catch (e: Exception) {
            emptyList()
        }
    }
}
