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
import java.util.UUID

private val Context.deviceIdDataStore: DataStore<Preferences>
    by preferencesDataStore(name = "device_id")

/**
 * Single-purpose DataStore holding the Engine's stable, install-scoped
 * DeviceId.
 *
 * **The token-eviction law (why this store exists and why it must never
 * rotate).** Jellyfin's `AuthenticateByName`/Quick-Connect token issuance
 * ties an access token to the DeviceId presented in the `Authorization:
 * MediaBrowser ... DeviceId="..."` header: the server permits at
 * most **one active access token per DeviceId**, and retains at most **~10
 * active tokens per user** by default, evicting the least-recently-used
 * token when that ceiling is crossed. A DeviceId minted fresh on every
 * request, session, or app launch would (a) silently orphan its own prior
 * token on the server every time, forcing a re-auth the client never asked
 * for, and (b) at volume, LRU-evict *other legitimate clients'* sessions on
 * a shared account — a correctness bug that presents as a stranger's phone
 * mysteriously logging out. The cure is structural, not disciplinary:
 * **mint once, persist forever, never re-mint.** This store is that
 * guarantee's sole keeper.
 *
 * **Mint-once semantics.** [deviceId] mints a fresh
 * [UUID.randomUUID]-derived identifier the first time it is ever called
 * against a given install's DataStore, persists it immediately, and returns
 * the SAME value on every call thereafter — for the lifetime of the install
 * (uninstall/reinstall or app-data-clear mints a new one, which is correct:
 * a fresh install is, from Jellyfin's perspective, a new client). There is
 * no re-mint path anywhere in this class; adding one would violate the law above.
 *
 * **Concurrency.** The mint race (two concurrent first-callers both
 * observing no persisted value) is closed by [DataStore.updateData]'s own
 * internal transactional serialization — concurrent `edit {}` transforms
 * against the same DataStore instance are queued and applied one at a time,
 * so only the first transform to run ever sees a null value and mints; every
 * later transform (including ones already in flight when the first
 * committed) observes the now-persisted value and leaves it untouched. No
 * additional external lock is needed or added.
 *
 * DI idiom mirrors [LibraryUpgradeStateStore]: primary constructor takes
 * [Context] (application context pinned internally, DataStore resolved via
 * the file-scope [preferencesDataStore] delegate); the internal secondary
 * constructor accepts a pre-built [DataStore] directly for test injection,
 * bypassing the Context delegate entirely.
 */
class DeviceIdStore private constructor(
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
     * Secondary constructor for test injection — accepts a [DataStore]
     * directly, bypassing the Context property-delegate entirely. No
     * Android Context is required on this path.
     */
    internal constructor(testStore: DataStore<Preferences>) : this(
        contextDataStore = testStore,
        unused = Unit,
    )

    /**
     * Context reference. Marked @Volatile for safe publication: this field
     * is written exactly once in the primary constructor body, but Kotlin
     * `var` fields without @Volatile have no JMM happens-before guarantee
     * for cross-thread visibility. JLS 17.5 final-field publication applies
     * only to `final` fields — not Kotlin `var`.
     */
    @Volatile private var _contextRef: Context? = null

    private val effectiveDataStore: DataStore<Preferences>
        get() = contextDataStore ?: _contextRef!!.deviceIdDataStore

    /**
     * Returns the install's stable DeviceId, minting and persisting it via
     * [UUID.randomUUID] on the first call ever made against this install's
     * DataStore. Every subsequent call — from this or any later process —
     * returns the identical, previously-minted value. See the class KDoc
     * for the token-eviction law this guarantee exists to satisfy.
     */
    suspend fun deviceId(): String {
        val existing = effectiveDataStore.data.first()[KEY_DEVICE_ID]
        if (existing != null) return existing
        val minted = effectiveDataStore.edit { prefs ->
            if (prefs[KEY_DEVICE_ID] == null) {
                prefs[KEY_DEVICE_ID] = UUID.randomUUID().toString()
            }
        }
        return minted[KEY_DEVICE_ID]
            ?: error("DeviceIdStore: mint-once edit did not persist a DeviceId")
    }

    private companion object {
        val KEY_DEVICE_ID: Preferences.Key<String> =
            stringPreferencesKey("device_id")
    }
}
