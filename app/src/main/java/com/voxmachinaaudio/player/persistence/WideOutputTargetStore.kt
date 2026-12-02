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
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.voxmachinaaudio.player.common.WideOutputTarget
import kotlinx.coroutines.flow.first

private val Context.wideOutputTargets by preferencesDataStore(name = "wide_output_targets")

/** Per-DAC Wide choices. Both axes are read and written in one DataStore transaction. */
class WideOutputTargetStore internal constructor(private val dataStore: DataStore<Preferences>) {
    constructor(context: Context) : this(context.applicationContext.wideOutputTargets)

    private fun rateKey(vendorId: Int, productId: Int) = intPreferencesKey("rate:$vendorId:$productId")
    private fun depthKey(vendorId: Int, productId: Int) = intPreferencesKey("depth:$vendorId:$productId")
    private fun read(prefs: Preferences, vendorId: Int, productId: Int) = WideOutputTarget(
        rateHz = prefs[rateKey(vendorId, productId)],
        depthBits = prefs[depthKey(vendorId, productId)],
    )

    suspend fun load(vendorId: Int, productId: Int): WideOutputTarget =
        read(dataStore.data.first(), vendorId, productId)

    /** One cold-start seed; pipeline attempts subsequently read the service's immutable cache. */
    suspend fun loadAll(): Map<Pair<Int, Int>, WideOutputTarget> {
        val prefs = dataStore.data.first()
        return prefs.asMap().keys.mapNotNull { key ->
            val parts = key.name.split(':')
            if (parts.size != 3 || parts[0] !in setOf("rate", "depth")) return@mapNotNull null
            val vid = parts[1].toIntOrNull() ?: return@mapNotNull null
            val pid = parts[2].toIntOrNull() ?: return@mapNotNull null
            vid to pid
        }.distinct().associateWith { (vid, pid) -> read(prefs, vid, pid) }
    }

    /** Null clears an axis to Auto; invalid persisted values are never silently normalized on read. */
    suspend fun save(vendorId: Int, productId: Int, target: WideOutputTarget) {
        dataStore.edit { prefs ->
            target.rateHz?.let { prefs[rateKey(vendorId, productId)] = it }
                ?: prefs.remove(rateKey(vendorId, productId))
            target.depthBits?.let { prefs[depthKey(vendorId, productId)] = it }
                ?: prefs.remove(depthKey(vendorId, productId))
        }
    }
}
