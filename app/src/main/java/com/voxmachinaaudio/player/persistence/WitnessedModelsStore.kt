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
import androidx.datastore.preferences.core.stringSetPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn

private val Context.witnessedModelsDataStore by preferencesDataStore(
    name = "witnessed_models",
)

/**
 * Contract for the DataStore-backed DAC witness set.
 *
 * Implemented by [WitnessedModelsStore] in production. Test code may inject
 * a fake implementation without constructing a real DataStore.
 */
public interface WitnessStore {
    /** The set of DAC identity keys the listener has witnessed. `null` = loading sentinel. */
    val witnessedModels: kotlinx.coroutines.flow.StateFlow<Set<String>?>

    /** Returns `true` if [key] is already in the witnessed set. */
    suspend fun isWitnessed(key: String): Boolean

    /** Adds [key] to the witnessed set. No-op if already present. */
    suspend fun markWitnessed(key: String)
}

/**
 * DataStore-backed persistence for the set of DAC identity keys that have been
 * witnessed.
 *
 * Android-edge (Charter §I.6). Matches the [BoundMaledictionConfigStore] /
 * [EqConfigStore] pattern — singleton via top-level `dataStore` delegate.
 * DI-grep: hilt=no — top-level delegate is the correct pattern for this project.
 *
 * **Null loading sentinel:** [witnessedModels] starts as `null` until the first
 * DataStore emission arrives. Callers MUST treat `null` as "loading" — NOT as
 * "empty set". The glyph-visibility predicate in `SettingsScreen` gates on
 * `witnessedModels != null` to prevent cold-start glyph flicker.
 *
 * **Single-writer guarantee:** DataStore Preferences is internally serialized;
 * concurrent `markWitnessed` calls are safe.
 *
 * **DI idiom:** Primary constructor takes [Context] (production path). For test
 * injection use the internal secondary constructor that accepts a pre-built
 * [DataStore] directly, bypassing the Context delegate entirely — matches the
 * [LibraryUpgradeStateStore] pattern.
 */
public class WitnessedModelsStore private constructor(
    private val contextRef: Context?,
    private val injectedDataStore: DataStore<Preferences>?,
    scope: CoroutineScope,
) : WitnessStore {

    /**
     * Primary constructor — production path.
     * Uses the top-level [Context.witnessedModelsDataStore] delegate.
     */
    public constructor(context: Context, scope: CoroutineScope) : this(
        contextRef = context,
        injectedDataStore = null,
        scope = scope,
    )

    /**
     * Test-injection constructor — bypasses the Context delegate.
     * Accepts a pre-built [DataStore<Preferences>] directly.
     */
    internal constructor(
        dataStore: DataStore<Preferences>,
        scope: CoroutineScope,
    ) : this(
        contextRef = null,
        injectedDataStore = dataStore,
        scope = scope,
    )

    private val dataStore: DataStore<Preferences>
        get() = injectedDataStore ?: checkNotNull(contextRef).witnessedModelsDataStore

    /**
     * Preferences key for the witnessed identity-key set.
     * Named `"witnessed_models_v1"` — if the schema ever changes the key name
     * changes, orphaning old data rather than silently misreading it.
     */
    private val WITNESSED_MODELS = stringSetPreferencesKey("witnessed_models_v1")

    /**
     * The set of DAC identity keys the listener has witnessed.
     *
     * - `null` — loading sentinel; DataStore emission has not yet arrived.
     *   Callers MUST NOT treat this as an empty set.
     * - Non-null — the persisted set (possibly empty if no witnesses committed yet).
     *
     * Exposed as [StateFlow] with [SharingStarted.WhileSubscribed] so the
     * upstream DataStore subscription runs only while there are active collectors.
     */
    override val witnessedModels: StateFlow<Set<String>?> =
        dataStore.data
            .map { prefs -> prefs[WITNESSED_MODELS] ?: emptySet() }
            .stateIn(
                scope = scope,
                started = SharingStarted.WhileSubscribed(5_000),
                initialValue = null,
            )

    /**
     * Returns `true` if [key] is already in the witnessed set.
     *
     * Reads the witnessed set from DataStore via `data.first()` — a read-only
     * snapshot without acquiring the write lock. Safe to call from a background
     * coroutine before the [witnessedModels] StateFlow has emitted.
     */
    override suspend fun isWitnessed(key: String): Boolean {
        val current = dataStore.data.first()[WITNESSED_MODELS] ?: emptySet()
        return key in current
    }

    /**
     * Adds [key] to the witnessed set. No-op if [key] is already present.
     *
     * DataStore's internal single-writer serialization prevents concurrent
     * interleaving across callers.
     */
    override suspend fun markWitnessed(key: String) {
        dataStore.edit { prefs ->
            val current = prefs[WITNESSED_MODELS] ?: emptySet()
            prefs[WITNESSED_MODELS] = current + key
        }
    }
}
