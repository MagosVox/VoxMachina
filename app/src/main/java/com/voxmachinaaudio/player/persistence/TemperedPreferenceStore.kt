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
import androidx.datastore.preferences.preferencesDataStore
import com.voxmachinaaudio.player.audio.tempered.TemperedConstants
import com.voxmachinaaudio.player.engine.gain.NormalizationSource
import kotlinx.coroutines.flow.first

private val Context.temperedPreferenceDataStore by preferencesDataStore(
    name = "tempered_preference",
)

/**
 * DataStore-backed persistence for the Basshead's Benediction's two surface values: the toggle and the notch.
 * Shaped as [TransitionPreferenceStore] is, less its
 * instance flows (the view model's mirror is the surface's source of truth, so nothing collects them): instance writers plus
 * companion one-shot readers for the process-start seed in `PlaybackService.onCreate`, so the engine holds the listener's
 * setting before any session builds, with no UI present (a widget's play constructs the Service alone).
 *
 * - [enabled]: the toggle. **Default false** (no gate, off by default).
 * - [notch]: the slider's position, an `Int` clamped to 1 … [TemperedConstants.NOTCHES]. **An absent key reads
 *   [DEFAULT_NOTCH] (7)**, the scale's "typical contemporary EDM" anchor, so the first time the toggle is turned on it
 *   lands on 7 and no first-run flag is needed. The slider has no 0: the toggle owns off, and the notch is stored on its
 *   own and survives the toggle.
 *
 * The engine receives [effectiveNotch], `enabled AND gateOpen ? notch : 0` ([gateOpen]); its 0 … 10,
 * and every "slider above 0" gate are unchanged. Out-of-range stored values are clamped on read.
 *
 * Retired key: the legacy `give_back_dialog_shown` preference is no longer read or written (the one-time dialog is gone).
 * An old persisted value is silently ignored; no migration.
 */
class TemperedPreferenceStore(
    private val context: Context,
) {
    private val keyEnabled = booleanPreferencesKey(KEY_NAME_ENABLED)
    private val keyNotch = intPreferencesKey(KEY_NAME_NOTCH)

    /** Persist the toggle. */
    suspend fun setEnabled(enabled: Boolean) {
        context.temperedPreferenceDataStore.edit { prefs -> prefs[keyEnabled] = enabled }
    }

    /** Persist the notch. Read back clamped to 1 … [TemperedConstants.NOTCHES]. */
    suspend fun setNotch(notch: Int) {
        context.temperedPreferenceDataStore.edit { prefs -> prefs[keyNotch] = notch }
    }

    companion object {
        /** The toggle's default: off (LB1). */
        const val DEFAULT_ENABLED = false

        /** The notch an absent key reads: 7. */
        const val DEFAULT_NOTCH = 7

        /** The slider's lowest notch: there is no 0, the toggle owns off. */
        const val MIN_NOTCH = 1

        /** The slider's highest notch. */
        const val MAX_NOTCH = TemperedConstants.NOTCHES

        private const val KEY_NAME_ENABLED = "enabled"
        private const val KEY_NAME_NOTCH = "notch"

        /** Clamp a stored or supplied notch to [MIN_NOTCH] … [MAX_NOTCH]; null (absent) is [DEFAULT_NOTCH]. */
        fun clampNotch(stored: Int?): Int = (stored ?: DEFAULT_NOTCH).coerceIn(MIN_NOTCH, MAX_NOTCH)

        /**
         * The gate: BassPrint takes effect only while Loudness Normalization is the
         * normalization source IN FORCE and the path is not Penitent (which forces ReplayGain, so the stored source may say LOUDNESS while
         * it is not in force there). The ONE predicate: the surface, the readout and every feed to the engine's field read it.
         */
        fun gateOpen(source: NormalizationSource, penitent: Boolean): Boolean =
            source == NormalizationSource.LOUDNESS && !penitent

        /**
         * What the engine is handed: the notch while the toggle is on AND the gate is open ([gateOpen]), 0 (off) otherwise. The gate
         * never changes the stored toggle or level. There is no two-argument form: every site that feeds the engine has a gate input.
         */
        fun effectiveNotch(enabled: Boolean, notch: Int, gateOpen: Boolean): Int =
            if (enabled && gateOpen) clampNotch(notch) else 0

        /** One-shot direct read of the toggle, for `PlaybackService.onCreate`'s synchronous seed. */
        suspend fun readEnabledOnce(context: Context): Boolean =
            context.temperedPreferenceDataStore.data.first()[booleanPreferencesKey(KEY_NAME_ENABLED)] ?: DEFAULT_ENABLED

        /** One-shot direct read of the remembered notch (clamped; absent reads [DEFAULT_NOTCH]); sibling of [readEnabledOnce]. */
        suspend fun readNotchOnce(context: Context): Int =
            clampNotch(context.temperedPreferenceDataStore.data.first()[intPreferencesKey(KEY_NAME_NOTCH)])

        /** Test-only teardown seam: clears every persisted key (the delegate is a `Context`-scoped singleton). */
        suspend fun clearAllForTest(context: Context) {
            context.temperedPreferenceDataStore.edit { prefs -> prefs.clear() }
        }
    }
}
