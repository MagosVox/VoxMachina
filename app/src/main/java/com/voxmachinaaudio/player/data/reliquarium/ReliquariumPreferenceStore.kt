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

package com.voxmachinaaudio.player.data.reliquarium

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

private val Context.reliquariumDataStore: DataStore<Preferences>
    by preferencesDataStore(name = "reliquarium_state")

/**
 * Single-purpose DataStore for the Reliquarium — the Threshold Page discovery substrate.
 *
 * Carries the twelve-dot discovery bitmap ([reliquariumDotsFoundBitmap]).
 * The dot bitmap is install-bound, per-discovery state:
 * a backup-restored device whose restore was taken mid-discovery correctly resets the
 * dots and the listener re-hunts, having not yet earned the chamber. The unlock
 * completion gate is carried via a `sanctum_events` one-shot sentinel,
 * NOT in this store, so unlock is
 * carried across a restore.
 *
 * **Backup posture:** excluded from Android Auto Backup (both
 * `data_extraction_rules.xml` for API 31+ and `backup_rules.xml` for API < 31).
 * The discovery bitmap is in-flight install-bound state; a backup-restored device
 * must re-hunt the twelve dots.
 *
 * **Monotonic OR semantics:** [setDotFound] ORs the new bit into the existing bitmap;
 * bits never clear in normal operation. No migration required for existing devices —
 * the default is 0 (no dots found), which is the correct starting state.
 *
 * DI idiom: [from] factory pins application context; direct [DataStore] constructor
 * for test injection.
 */
public class ReliquariumPreferenceStore(
    private val store: DataStore<Preferences>,
) {

    /**
     * 12-bit discovery bitmap.
     *
     * Bit index 0 = 12 o'clock touch zone, increasing clockwise to bit 11 = 11 o'clock.
     * Default 0 (no dots found). Monotonically OR'd — bits never clear in normal
     * operation.
     *
     * Popcount gives the number of distinct dots found so far (0..12).
     */
    public val reliquariumDotsFoundBitmap: Flow<Int> =
        store.data.map { it[KEY_DOTS_FOUND_BITMAP] ?: 0 }

    /**
     * Record that the dot at [bitIndex] (0..11) has been found.
     *
     * Monotonically ORs the bit into the stored bitmap — idempotent for already-set
     * bits; re-touching a set dot is a no-op at this layer (the caller guards on
     * fresh-vs-repeat before invoking haptic / opacity step).
     *
     * @param bitIndex 0 (12 o'clock) through 11 (11 o'clock), clockwise.
     */
    public suspend fun setDotFound(bitIndex: Int) {
        require(bitIndex in 0..11) { "bitIndex must be in 0..11, got $bitIndex" }
        store.edit { prefs ->
            val current = prefs[KEY_DOTS_FOUND_BITMAP] ?: 0
            prefs[KEY_DOTS_FOUND_BITMAP] = current or (1 shl bitIndex)
        }
    }

    /**
     * DEBUG-only: wipe the dot bitmap back to 0 so the discovery puzzle can be
     * re-armed for testing. Must never be called from non-DEBUG code paths.
     */
    public suspend fun resetDotsForDebug() {
        store.edit { it[KEY_DOTS_FOUND_BITMAP] = 0 }
    }

    public companion object {
        /** Production factory — pins application context internally. */
        public fun from(context: Context): ReliquariumPreferenceStore =
            ReliquariumPreferenceStore(context.applicationContext.reliquariumDataStore)

        private val KEY_DOTS_FOUND_BITMAP: Preferences.Key<Int> =
            intPreferencesKey("reliquarium_dots_found_bitmap")
    }
}
