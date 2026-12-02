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
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.voxmachinaaudio.player.audio.device.DsdTransportOverride
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map

private val Context.dsdOverrideStore: DataStore<Preferences> by preferencesDataStore(
    name = "dsd_overrides",
)

/**
 * DataStore-backed per-DAC persistence for [DsdTransportOverride].
 *
 * Keyed on `(vendorId, productId)`. Each entry is a separate
 * stringPreferencesKey of the form `dsd_override:VID:PID`, encoded via
 * [DsdTransportOverride.encode]. Per-entry keys (rather than a single
 * map blob) keep the DataStore reads cheap and avoid serialization
 * boilerplate — Vox doesn't need to enumerate all stored overrides at
 * once.
 *
 * VID/PID coarseness across hardware revisions / firmware personalities
 * is a known vendor-side limitation, intentionally
 * not addressed here.
 */
class DsdOverrideStore(private val context: Context) {

    companion object {
        private const val TAG = "DsdOverrideStore"

        private fun keyFor(vendorId: Int, productId: Int) =
            stringPreferencesKey("dsd_override:$vendorId:$productId")
    }

    /**
     * Load the stored override for a specific DAC. Returns
     * [DsdTransportOverride.DEFAULT] if no entry exists or the stored
     * value cannot be decoded.
     */
    suspend fun loadOverride(vendorId: Int, productId: Int): DsdTransportOverride {
        return try {
            val prefs = context.dsdOverrideStore.data.first()
            DsdTransportOverride.decode(prefs[keyFor(vendorId, productId)])
        } catch (e: Exception) {
            Log.e(TAG, "Failed to load DSD override for $vendorId:$productId: ${e.message}")
            DsdTransportOverride.DEFAULT
        }
    }

    /**
     * Persist the override for a specific DAC. Idempotent — writing the
     * same value as currently stored is a no-op from the user's
     * perspective (DataStore handles dedup internally).
     */
    suspend fun saveOverride(vendorId: Int, productId: Int, override: DsdTransportOverride) {
        try {
            context.dsdOverrideStore.edit { prefs ->
                prefs[keyFor(vendorId, productId)] = DsdTransportOverride.encode(override)
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to save DSD override for $vendorId:$productId: ${e.message}")
        }
    }

    /**
     * Observe the stored override for a specific DAC as a Flow.
     * Emits whenever the entry changes (e.g., user updates the override
     * for the connected DAC via the UI).
     */
    fun observeOverride(vendorId: Int, productId: Int): Flow<DsdTransportOverride> =
        context.dsdOverrideStore.data.map { prefs ->
            DsdTransportOverride.decode(prefs[keyFor(vendorId, productId)])
        }
}
