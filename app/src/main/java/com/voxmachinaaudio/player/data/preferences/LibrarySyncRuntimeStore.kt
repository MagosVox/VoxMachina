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
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.first

private val Context.librarySyncRuntimeDataStore: DataStore<Preferences>
    by preferencesDataStore(name = "library_sync_runtime")

/**
 * Single-purpose DataStore for library-sync runtime state that must NOT survive device
 * migration, cross-device Auto Backup restore, or cloud backup. Distinct from
 * [LibraryUpgradeStateStore] (schema-version sentinels) and [CanonicalPreferenceStore]
 * (user preferences) — scope discipline per Charter §I.6.
 *
 * **Why excluded from backup:** The persisted MediaStore version map is device-specific.
 * After a cross-device restore, the new device's MediaStore has its own version tokens;
 * restoring the old device's map would suppress the mismatch arm on first sync
 * (predicate sees "stable version") → the MS-diff would run against an empty or stale cache
 * using the wrong version baseline. The backup exclusion forces arm (e) on the restored
 * device, causing the first sync to skip deletion defensively until a stable baseline is
 * established. See `data_extraction_rules.xml` and `backup_rules.xml` for the exclusion
 * declarations.
 *
 * Today: holds [lastSeenMediaStoreVersionMap], a per-volume MediaStore version map
 * serialized as a pipe-delimited string (`"vol1=v1|vol2=v2"`). The empty string /
 * unparseable string is returned as an empty map (treated as "no baseline").
 *
 * DI idiom: primary constructor takes [Context] (application context pinned internally).
 * For test injection use the internal secondary constructor that accepts a pre-built
 * [DataStore] directly, bypassing the Context-delegate entirely.
 */
open class LibrarySyncRuntimeStore private constructor(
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
     * Context reference. Marked @Volatile for safe publication: written exactly once in
     * the primary constructor body. @Volatile is correct for write-once-after-construction
     * fields read from any thread. JLS 17.5 final-field publication applies only to `final`
     * fields — not Kotlin `var`. Matches [LibraryUpgradeStateStore] convention.
     */
    @Volatile private var _contextRef: Context? = null

    private val effectiveDataStore: DataStore<Preferences>
        get() = contextDataStore ?: _contextRef!!.librarySyncRuntimeDataStore

    /**
     * Returns the persisted per-volume MediaStore version map.
     *
     * Serialization: `"vol1=v1|vol2=v2"` pipe-delimited. Empty string or any unparseable
     * entry returns an empty map (treated as "no baseline" by [mediaStoreHealth]).
     * Callers wrap this in `runCatching` with a healthy-default for Direct Boot / DataStore
     * corruption defense.
     */
    open suspend fun lastSeenMediaStoreVersionMap(): Map<String, String> {
        val raw = effectiveDataStore.data.first()[KEY_VERSION_MAP] ?: return emptyMap()
        if (raw.isBlank()) return emptyMap()
        return parseVersionMap(raw)
    }

    /**
     * Persist the per-volume MediaStore version map.
     *
     * Serialized as `"vol1=v1|vol2=v2"`. Called AFTER a successful MS-diff completes
     * (persist-after-diff prevents process-death-poison-pill).
     * Only called when the map actually changed from the prior baseline.
     */
    open suspend fun setLastSeenMediaStoreVersionMap(map: Map<String, String>) {
        effectiveDataStore.edit { it[KEY_VERSION_MAP] = serializeVersionMap(map) }
    }

    /**
     * Clear the persisted version map.
     *
     * Called by [LibrarySyncManager.fullRescan] after `songDao.deleteAll()` and before
     * `sync()`, so the post-rescan sync starts from a clean baseline.
     */
    suspend fun clearLastSeenMediaStoreVersionMap() {
        effectiveDataStore.edit { it.remove(KEY_VERSION_MAP) }
    }

    private companion object {
        val KEY_VERSION_MAP: Preferences.Key<String> =
            stringPreferencesKey("last_seen_mediastore_version_map")

        /**
         * Serialize a [Map<String, String>] to pipe-delimited `"vol=version|vol2=version2"`.
         * `=` within keys or values is not escaped — volume names are UUID-derived (no `=`)
         * and version tokens are opaque integer strings (no `=`). Pipe separator is safe
         * because neither volume names nor version tokens contain `|`.
         */
        fun serializeVersionMap(map: Map<String, String>): String =
            map.entries.joinToString("|") { (vol, ver) -> "$vol=$ver" }

        /**
         * Parse pipe-delimited `"vol=version|vol2=version2"` back to [Map<String, String>].
         * Entries that do not contain `=` or have a blank key are silently skipped.
         * Returns empty map on empty/blank input.
         */
        fun parseVersionMap(raw: String): Map<String, String> {
            if (raw.isBlank()) return emptyMap()
            val map = mutableMapOf<String, String>()
            for (entry in raw.split("|")) {
                val eqIdx = entry.indexOf('=')
                if (eqIdx <= 0) continue           // blank key or no separator → skip
                val key = entry.substring(0, eqIdx)
                val value = entry.substring(eqIdx + 1)
                if (key.isNotBlank()) map[key] = value
            }
            return map
        }
    }
}
