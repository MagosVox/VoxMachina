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

package com.voxmachinaaudio.player.data.preferences

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

private val Context.mementoDataStore: DataStore<Preferences>
    by preferencesDataStore(name = "memento_prefs")

/**
 * Memento Mori DataStore — its own file (`memento_prefs`), single-purpose: persists the
 * furled/unfurled disclosure state of the Codex XXXVII loss scroll
 * ([com.voxmachinaaudio.player.ui.screens.MementoLossScroll]) and nothing else.
 * Mirrors [SanctumPreferenceStore]'s `from(Context)` factory / direct-constructor DI
 * idiom.
 *
 * The expanded/collapsed toggle is UI chrome, not earned progress — it carries no
 * doctrinal weight and is intentionally install-bound (not carried by the `.vox-annal`
 * archive). The reveal gate itself does not depend on this store: Codex XXXVII's
 * unlock sentinel is [com.voxmachinaaudio.player.data.db.sanctum.SanctumLossLedgerDao.firstLossGraduatedFlow],
 * which survives restore via the carried `sanctum_loss_ledger` table.
 */
class MementoPreferenceStore(
    private val store: DataStore<Preferences>,
) {
    /**
     * Reactive stream of the loss scroll's expanded state.
     *
     * Emits `false` (furled) until the listener taps to unfurl, at which point
     * [setExpanded] persists `true` and this flow emits the new state.
     */
    val scrollExpanded: Flow<Boolean> =
        store.data.map { it[KEY_SCROLL_EXPANDED] ?: false }

    /** Persist the loss scroll's expanded/collapsed (furled/unfurled) state. */
    suspend fun setExpanded(value: Boolean) {
        store.edit { it[KEY_SCROLL_EXPANDED] = value }
    }

    companion object {
        /**
         * Production factory — pins application context internally; the property
         * delegate resolves the singleton DataStore for `memento_prefs.preferences_pb`.
         */
        fun from(context: Context): MementoPreferenceStore =
            MementoPreferenceStore(context.applicationContext.mementoDataStore)

        private val KEY_SCROLL_EXPANDED: Preferences.Key<Boolean> =
            booleanPreferencesKey("mementoScrollExpanded")
    }
}
