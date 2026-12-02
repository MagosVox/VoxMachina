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
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onStart

/**
 * Three-way mutually-exclusive choice for the global Canonical Copy
 * tiebreaker setting.
 *
 *  - [HighestBitDepth] — the audiophile default. Highest reported
 *    `bitDepth` wins; null treated as smallest (lossy formats sort
 *    below lossless).
 *  - [MostRecent] — highest `dateModified`. Useful when the user
 *    has re-ripped a library and the newer copies are the ones to
 *    keep.
 *  - [LargestFile] — highest `fileSize`. A practical proxy for
 *    "best uncompressed quality" on libraries where bit depth is
 *    not always tagged.
 *
 * The setting governs the **secondary rung** of the four-rung
 * canonical-copy ladder:
 *  - **(a)** user_dedup_overrides (per-group, group-membership-validated)
 *  - **(b)** primary tiebreaker — this preference
 *  - **(c)** secondary tiebreaker — fixed sequence
 *           `bitDepth → dateModified → fileSize`, **skipping primary**
 *  - **(d)** lowest songId (full determinism)
 *
 * Per-group user overrides are NOT cleared when the preference changes
 * (manual decisions are sticky).
 */
enum class CanonicalPreference {
    HighestBitDepth,
    MostRecent,
    LargestFile,
}

private val Context.canonicalPreferenceDataStore by preferencesDataStore(
    name = "canonical_preference",
)

/**
 * DataStore-backed persistence for the global Canonical Preference.
 *
 * Sibling of [com.voxmachinaaudio.player.persistence.LogicalViewPreferenceStore].
 * Android-edge (Charter §I.6).
 *
 * **Reactive contract — locked:** [preference] is a [Flow] consumed as the **fourth source**
 * of [com.voxmachinaaudio.player.data.MusicRepository.librarySongsLogicalFlow]'s
 * `combine()`. NOT a snapshot read inside the policy lambda — that would
 * break "live re-projection" because a preference change alone would not
 * retrigger emission.
 *
 * **DataStore cold-start ordering — locked:** before the DataStore emits its first value, the policy
 * defaults to [CanonicalPreference.HighestBitDepth] via `onStart`. This
 * declares first-emission-default semantics so the policy never observes
 * a "no preference" state.
 */
class CanonicalPreferenceStore(private val context: Context) {

    private val KEY = stringPreferencesKey("canonical_preference_value")

    /**
     * Reactive preference flow. Cold-start emission is
     * [CanonicalPreference.HighestBitDepth] until DataStore's first
     * value is loaded; thereafter the persisted value, with parse
     * failures (corrupt store) falling back to the default.
     */
    val preference: Flow<CanonicalPreference> = context.canonicalPreferenceDataStore.data
        .map { prefs ->
            val raw = prefs[KEY]
            try {
                if (raw == null) CanonicalPreference.HighestBitDepth
                else CanonicalPreference.valueOf(raw)
            } catch (_: IllegalArgumentException) {
                CanonicalPreference.HighestBitDepth
            }
        }
        .onStart { emit(CanonicalPreference.HighestBitDepth) }
        .distinctUntilChanged()

    /** Persist a new preference. */
    suspend fun setPreference(preference: CanonicalPreference) {
        context.canonicalPreferenceDataStore.edit { prefs ->
            prefs[KEY] = preference.name
        }
    }

    /** Clear the persisted preference (returns to default on next read). Test-only. */
    suspend fun clear() {
        context.canonicalPreferenceDataStore.edit { prefs -> prefs.remove(KEY) }
    }
}
