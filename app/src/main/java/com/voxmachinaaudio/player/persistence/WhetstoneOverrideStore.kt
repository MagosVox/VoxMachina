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
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map

private val Context.whetstoneOverrideStore: DataStore<Preferences> by preferencesDataStore(
    name = "whetstone_overrides",
)

/**
 * DataStore-backed per-DAC persistence for the Wright's Whetstone mode.
 *
 * Keyed on `(vendorId, productId)` as `whetstone_raw:VID:PID`. Stores a boolean:
 * - `false` (default) = **Honed** — TPDF dither (the engine default for non-BP float sessions).
 * - `true` = **The Burr** — round without dither; TPDF suppressed.
 *
 * **Broadened scope :** the stored bit is
 * meaningful on EVERY sub-32-bit WIDE/SOURCE_MATCHING session on this DAC — not only
 * when a downward depth is chosen.  The engine  gates dither on
 * `outputBitDepthBits < 32` (§PK1); a stored Burr is honoured wherever that condition
 * holds.  At 32-bit output the packer never dithers, so the stored bit is moot for those
 * sessions regardless.
 *
 * **Bit-perfect is untouched:** a stored `rawTruncation = true` has ZERO effect on any
 * BIT_PERFECT session.  The engine's BP early-return (`shouldDitherProgramAudio`:
 * `if (bitPerfect) return false`) fires before the stored bit is consulted — the
 * broadened scope cannot leak into the sacred path.
 *
 * **No migration :** the escape hatch for a user who wants dither
 * back after the broadening is the Whetstone toggle itself — one tap to Honed.
 *
 * Modelled on [DsdOverrideStore]: per-entry preferences key,
 * defensive decode on read, no-op guard on unchanged writes.
 *
 * **arch.DSP.5:** the boolean stored here is the MODE only — a fresh [RandomDitherSource][com.voxmachinaaudio.player.audio.dither.RandomDitherSource]
 * is constructed per session-build at [SessionFactory][com.voxmachinaaudio.player.engine.session.SessionFactory].
 * The store NEVER caches a DitherSource instance.
 */
class WhetstoneOverrideStore(private val context: Context) {

    companion object {
        private const val TAG = "WhetstoneOverrideStore"

        private fun keyFor(vendorId: Int, productId: Int) =
            booleanPreferencesKey("whetstone_raw:$vendorId:$productId")
    }

    /**
     * Load the stored Whetstone mode for a specific DAC.
     *
     * Returns `false` (Honed / TPDF) if no entry exists — defensive decode preserves
     * the safe default (dither on).
     *
     * @param vendorId  USB vendor ID of the connected DAC.
     * @param productId USB product ID of the connected DAC.
     * @return `true` = The Burr (round, no dither); `false` = Honed (TPDF).
     */
    suspend fun load(vendorId: Int, productId: Int): Boolean {
        return try {
            val prefs = context.whetstoneOverrideStore.data.first()
            prefs[keyFor(vendorId, productId)] ?: false
        } catch (e: Exception) {
            Log.e(TAG, "Failed to load Whetstone mode for $vendorId:$productId: ${e.message}")
            false
        }
    }

    /**
     * Persist the Whetstone mode for a specific DAC.
     *
     * `true` = The Burr (round without dither — disables TPDF on all sub-32-bit sessions
     * at session build).  `false` = Honed (TPDF — restore the engine default; removes the
     * entry to keep storage clean).  Idempotent — DataStore handles dedup internally.
     *
     * @param vendorId  USB vendor ID of the connected DAC.
     * @param productId USB product ID of the connected DAC.
     * @param rawTruncation `true` to enable The Burr; `false` to restore Honed.
     */
    suspend fun save(vendorId: Int, productId: Int, rawTruncation: Boolean) {
        try {
            context.whetstoneOverrideStore.edit { prefs ->
                if (rawTruncation) {
                    prefs[keyFor(vendorId, productId)] = true
                } else {
                    // Remove the entry rather than storing false — cleaner storage,
                    // matches the DsdOverrideStore pattern of removing rather than
                    // writing a "no-op" value.
                    prefs.remove(keyFor(vendorId, productId))
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to save Whetstone mode for $vendorId:$productId: ${e.message}")
        }
    }

    /**
     * Observe the stored Whetstone mode (The Burr = no dither) for a specific DAC as a [Flow].
     *
     * Emits whenever the entry changes. Emits `false` when no entry is stored
     * (Honed / TPDF is the safe default).
     *
     * @param vendorId  USB vendor ID of the connected DAC.
     * @param productId USB product ID of the connected DAC.
     * @return A cold [Flow] of booleans; `true` = The Burr (no dither), `false` = Honed (TPDF).
     */
    fun observe(vendorId: Int, productId: Int): Flow<Boolean> =
        context.whetstoneOverrideStore.data.map { prefs ->
            prefs[keyFor(vendorId, productId)] ?: false
        }
}
