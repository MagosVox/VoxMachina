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
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.first

private val Context.libraryUpgradeStateDataStore: DataStore<Preferences>
    by preferencesDataStore(name = "library_upgrade_state")

/**
 * Single-purpose DataStore for library-upgrade-state bookkeeping. Distinct from
 * [CanonicalPreferenceStore] (canonical-copy policy) — scope discipline per Charter §I.6.
 *
 * Today: holds the niche-tag schema-version sentinel (one-shot trigger for
 * re-extraction of pre-existing niche-tag fallback rows).
 * Future: any other library-upgrade-state keys land here, not in the
 * canonical-preference store, to keep key namespaces non-overlapping.
 *
 * DI idiom: primary constructor takes [Context] (application context is pinned
 * internally). For test injection use the internal secondary constructor that accepts
 * a pre-built [DataStore] directly, bypassing the Context-delegate entirely.
 */
class LibraryUpgradeStateStore private constructor(
    private val contextDataStore: DataStore<Preferences>?,
    @Suppress("UNUSED_PARAMETER") unused: Unit,
) {
    /**
     * Primary constructor — production path. Takes [Context] and uses the
     * application-context property-delegate to obtain the DataStore.
     */
    constructor(context: Context) : this(contextDataStore = null, unused = Unit) {
        _contextRef = context.applicationContext
    }

    /**
     * Secondary constructor for test injection — accepts a [DataStore] directly,
     * bypassing the Context property-delegate entirely. No Android Context is required
     * on this path; the [contextDataStore] parameter drives all reads and writes.
     */
    internal constructor(testStore: DataStore<Preferences>) : this(
        contextDataStore = testStore,
        unused = Unit,
    )

    /**
     * Context reference. Marked @Volatile for safe publication: this field is written
     * exactly once in the primary constructor body, but Kotlin `var` fields without
     * @Volatile have no JMM happens-before guarantee for cross-thread visibility. Even
     * though current callers are main-thread-bound, @Volatile is the correct primitive
     * for write-once-after-construction fields that are read from any thread. JLS 17.5
     * final-field publication applies only to `final` fields — not Kotlin `var`.
     */
    @Volatile private var _contextRef: Context? = null

    private val effectiveDataStore: DataStore<Preferences>
        get() = contextDataStore ?: _contextRef!!.libraryUpgradeStateDataStore

    /**
     * Returns the current niche-tag schema version sentinel.
     *
     * A value of 0 (the default) means the sentinel has never been written —
     * the one-shot re-extraction pass has not yet run. The pass sets this to 1
     * after the sentinel pass completes.
     */
    suspend fun nicheTagSchemaVersion(): Int =
        effectiveDataStore.data.first()[KEY_SCHEMA_VERSION] ?: 0

    /**
     * Persist the niche-tag schema version sentinel.
     *
     * Called after the one-shot re-extraction pass completes.
     * Expected values: 1 (pass has run). Future passes increment this counter.
     */
    suspend fun setNicheTagSchemaVersion(v: Int) {
        effectiveDataStore.edit { it[KEY_SCHEMA_VERSION] = v }
    }

    /**
     * One-shot reconcile trigger for the granted-tree migration. Defaults to
     * `true` so both fresh installs and upgrade installs fire the reconciler
     * exactly once; the reconciler clears the flag on success.
     */
    suspend fun needsGrantedTreeReconcile(): Boolean =
        effectiveDataStore.data.first()[KEY_NEEDS_GRANTED_TREE_RECONCILE] ?: true

    suspend fun setNeedsGrantedTreeReconcile(v: Boolean) {
        effectiveDataStore.edit { it[KEY_NEEDS_GRANTED_TREE_RECONCILE] = v }
    }

    /** Reconciler retry counter for the granted-tree migration. */
    suspend fun reconcileRetryCount(): Int =
        effectiveDataStore.data.first()[KEY_RECONCILE_RETRY_COUNT] ?: 0

    suspend fun setReconcileRetryCount(v: Int) {
        effectiveDataStore.edit { it[KEY_RECONCILE_RETRY_COUNT] = v }
    }

    /** Sentinel for the give-up artwork-directory pending state. */
    suspend fun giveupArtdirPending(): Boolean =
        effectiveDataStore.data.first()[KEY_GIVEUP_ARTDIR_PENDING] ?: false

    suspend fun setGiveupArtdirPending(v: Boolean) {
        effectiveDataStore.edit { it[KEY_GIVEUP_ARTDIR_PENDING] = v }
    }

    private companion object {
        val KEY_SCHEMA_VERSION: Preferences.Key<Int> =
            intPreferencesKey("library_niche_tag_schema_version")
        val KEY_NEEDS_GRANTED_TREE_RECONCILE: Preferences.Key<Boolean> =
            booleanPreferencesKey("needs_granted_tree_reconcile")
        val KEY_RECONCILE_RETRY_COUNT: Preferences.Key<Int> =
            intPreferencesKey("reconcile_retry_count")
        val KEY_GIVEUP_ARTDIR_PENDING: Preferences.Key<Boolean> =
            booleanPreferencesKey("giveup_artdir_pending")
    }
}
