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
import com.voxmachinaaudio.player.engine.dsp.EqMode
import kotlinx.coroutines.flow.first
import org.json.JSONArray
import org.json.JSONObject

private val Context.deviceEqBindingDataStore by preferencesDataStore(name = "device_eq_bindings")

/**
 * Maps USB DAC device identity to a saved EQ preset.
 *
 * Separate from [EqPresetStore] — presets are global, bindings are per-device.
 * Binding uses the preset's stable UUID (survives rename).
 *
 * Device key: (vendorId, productId, serialNumber?).
 * VID+PID is the floor (always available from USB descriptor).
 * Serial disambiguates multiples of the same DAC (nullable — some DACs omit it).
 */
class DeviceEqBindingStore(private val context: Context) {

    /**
     * A binding from a USB device to an EQ preset.
     */
    data class DeviceEqBinding(
        val vendorId: Int,
        val productId: Int,
        val serialNumber: String?,
        val presetId: String,
        val mode: EqMode,
    )

    private val KEY_BINDINGS = stringPreferencesKey("device_bindings")

    /**
     * Find a binding for the given device.
     * Matches on VID + PID. If serial is non-null, also matches serial.
     * Returns null if no binding exists.
     */
    suspend fun findBinding(vendorId: Int, productId: Int, serialNumber: String? = null): DeviceEqBinding? {
        val bindings = loadBindings()
        // Prefer exact match (VID + PID + serial), fall back to VID + PID only
        return bindings.find { b ->
            b.vendorId == vendorId && b.productId == productId && b.serialNumber == serialNumber
        } ?: bindings.find { b ->
            b.vendorId == vendorId && b.productId == productId
                && b.serialNumber == null && serialNumber == null
        }
    }

    /**
     * Save a binding for the given device → preset.
     * Overwrites any existing binding for the same device key.
     */
    suspend fun saveBinding(
        vendorId: Int,
        productId: Int,
        serialNumber: String?,
        presetId: String,
        mode: EqMode,
    ) {
        context.deviceEqBindingDataStore.edit { prefs ->
            val current = parseBindings(prefs[KEY_BINDINGS] ?: "[]").toMutableList()
            current.removeAll { it.vendorId == vendorId && it.productId == productId
                && it.serialNumber == serialNumber }
            current.add(DeviceEqBinding(vendorId, productId, serialNumber, presetId, mode))
            prefs[KEY_BINDINGS] = serializeBindings(current)
        }
    }

    /**
     * Clear a binding for the given device. No-op if no binding exists.
     */
    suspend fun clearBinding(vendorId: Int, productId: Int, serialNumber: String? = null) {
        context.deviceEqBindingDataStore.edit { prefs ->
            val current = parseBindings(prefs[KEY_BINDINGS] ?: "[]").toMutableList()
            current.removeAll { it.vendorId == vendorId && it.productId == productId
                && it.serialNumber == serialNumber }
            prefs[KEY_BINDINGS] = serializeBindings(current)
        }
    }

    private suspend fun loadBindings(): List<DeviceEqBinding> {
        val prefs = context.deviceEqBindingDataStore.data.first()
        return parseBindings(prefs[KEY_BINDINGS] ?: "[]")
    }

    private fun serializeBindings(bindings: List<DeviceEqBinding>): String {
        val arr = JSONArray()
        bindings.forEach { b ->
            val obj = JSONObject()
            obj.put("vendorId", b.vendorId)
            obj.put("productId", b.productId)
            if (b.serialNumber != null) obj.put("serial", b.serialNumber)
            obj.put("presetId", b.presetId)
            obj.put("mode", b.mode.name)
            arr.put(obj)
        }
        return arr.toString()
    }

    private fun parseBindings(json: String): List<DeviceEqBinding> {
        return try {
            val arr = JSONArray(json)
            (0 until arr.length()).map { i ->
                val obj = arr.getJSONObject(i)
                DeviceEqBinding(
                    vendorId = obj.getInt("vendorId"),
                    productId = obj.getInt("productId"),
                    serialNumber = if (obj.has("serial")) obj.getString("serial") else null,
                    presetId = obj.getString("presetId"),
                    mode = EqMode.valueOf(obj.getString("mode")),
                )
            }
        } catch (e: Exception) {
            emptyList()
        }
    }
}
