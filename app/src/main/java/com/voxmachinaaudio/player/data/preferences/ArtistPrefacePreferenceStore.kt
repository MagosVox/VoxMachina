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
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onStart

// FILE-SCOPE delegate (mirror CanonicalPreferenceStore.kt:60-62 / SanctumPreferenceStore.kt:29
// and every other DataStore-backed store in the codebase).
// Class-body placement breaks DataStore singleton contract — every existing store declares
// the delegate at file scope.
private val Context.artistPrefaceDataStore by preferencesDataStore(name = "artist_preface_preference")

/**
 * DataStore-backed persistence for the "strip leading article from artist sort key" toggle.
 *
 * Mirrors [CanonicalPreferenceStore] shape: file-scope [preferencesDataStore] delegate,
 * [Flow]-based reactive contract, cold-start `.onStart { emit(false) }.distinctUntilChanged()`
 * order (matches CanonicalPreferenceStore.kt:101-102).
 *
 * DataStore name `artist_preface_preference` — no collision with `canonical_preference`.
 */
class ArtistPrefacePreferenceStore(private val context: Context) {

    private val KEY = booleanPreferencesKey("strip_article_on_artist")

    /**
     * Reactive strip-article preference flow. Cold-start emission is `false` (OFF) until
     * DataStore's first value is loaded; thereafter the persisted value. Before any first
     * DataStore emission, sort behavior is unchanged (no article stripping).
     *
     * `.onStart { emit(false) }.distinctUntilChanged()` order: `onStart` prepends the
     * synthetic `false` emission BEFORE `distinctUntilChanged`, which then dedupes against
     * the first real DataStore emission when persisted value is also `false` (suppressing
     * the redundant downstream re-sort). When persisted is `true`, both pass through.
     */
    val stripArticle: Flow<Boolean> = context.artistPrefaceDataStore.data
        .map { it[KEY] ?: false }
        .onStart { emit(false) }
        .distinctUntilChanged()

    /** Persist the new strip-article-on-artist preference value. */
    suspend fun setStripArticle(value: Boolean) {
        context.artistPrefaceDataStore.edit { it[KEY] = value }
    }
}
