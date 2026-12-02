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

private val Context.sanctumDataStore: DataStore<Preferences>
    by preferencesDataStore(name = "sanctum_unlocked")

/**
 * Sanctum-family DataStore.
 *
 * Holds two keys: the Sanctum Anamnesium unlock sentinel ([sanctumUnlocked]) and the
 * rumble-beat summons guard ([heretikaSummonsAnnounced], Augury-parity asymmetric provenance
 * pattern). Further keys are not derivable from this exception and need their own amendment.
 *
 * Holds the Sanctum Anamnesium unlock sentinel — [sanctumUnlocked] —
 * that persists whether the listener has performed the Veil-welding
 * 10-tap rite on the Vox logo in Settings. Defaults to `false`.
 *
 * ## Backup posture
 * `sanctum_unlocked.preferences_pb` is **excluded** from Android Auto Backup
 * (both `data_extraction_rules.xml` for API 31+ and `backup_rules.xml` for
 * API < 31). **The SENTINEL is install-bound.** A backup-restored device must
 * perform the 10-tap rite anew.
 *
 * The Sanctum **RECORD** (the `sanctum_events` event-log spine in `voxmachina_library`) is
 * ALSO excluded from Auto Backup. The sentinel-vs-record split stands; the *execution
 * mechanism* for record survival is manual SAF Export/Import, NOT Auto Backup. Auto Backup
 * surfaced last-writer-wins multi-device drift: two devices on the same
 * Google account each maintain independent Sanctum state, with the cloud
 * snapshot holding whichever device backed up last, capable of silently
 * overwriting the other device's history on data-clear-and-restore. Silent
 * data loss is unacceptable in a record-keeping surface.
 *
 * ## DI idiom
 * Production callers use [from] to obtain an instance from a [Context]; the
 * companion factory pins the application context internally and constructs
 * the store via the property delegate. Tests construct directly with a
 * pre-built [DataStore] via the public constructor.
 *
 * The `sanctumUnlocked` property initializer runs during the primary constructor, before any
 * secondary constructor body could assign state; hence the factory shape.
 */
class SanctumPreferenceStore(
    private val store: DataStore<Preferences>,
) {
    /**
     * Reactive stream of the Sanctum unlock state.
     *
     * Emits `false` until the listener performs the 10-tap rite for the first
     * time, at which point [setSanctumUnlocked] writes `true` and this flow
     * emits once. Never reverts to `false` in normal use (no re-lock path; a future wipe
     * would clear this as a side effect).
     */
    val sanctumUnlocked: Flow<Boolean> =
        store.data.map { it[KEY_SANCTUM_UNLOCKED] ?: false }

    /**
     * Persist the Sanctum unlock state.
     *
     * Called exactly once — at tap 10 of the Veil-welding rite — with `value = true`.
     * A future wipe would call this with `value = false` to re-lock.
     */
    suspend fun setSanctumUnlocked(value: Boolean) {
        store.edit { it[KEY_SANCTUM_UNLOCKED] = value }
    }

    /**
     * Reactive stream of the Heretika Frontispiece summons-announce guard.
     *
     * Emits `false` until the listener crosses the XXVII read-sentinel (named for the Sanctum's old numeral; the Sanctum is now Entry XXXIV) and the
     * `HeretikaFrontispieceUnlockAnnouncer` records the false→true transition,
     * at which point [setHeretikaSummonsAnnounced] writes `true` and this flow
     * emits once. Never reverts to `false` in normal use.
     *
     * **Persist-first** trade-off (mirror of `AuguryUnlockAnnouncer.kt:116-136`):
     * the announcer persists this guard BEFORE emitting the `SharedFlow<Unit>`
     * that drives the toast + haptic. Process death between persist and emit
     * leaves the guard set without the listener having seen the summons —
     * accepted. The trade-off favors no-double-fire across device
     * lifetime over guaranteed-delivery.
     *
     * **Backup posture:** install-bound. This key shares the store-level posture
     * declared above (`sanctum_unlocked.preferences_pb` excluded from Auto Backup
     * and not carried by the `.vox-annal` manual archive) — it is an announcement
     * guard, not earned-progress, and is intentionally not carried across devices
     * (laws_compendium `§sanctum.SF1` — not a reveal gate, so the carriage MUST
     * does not apply; `§sanctum.SF3` — sentinel-vs-record exclusion posture).
     */
    val heretikaSummonsAnnounced: Flow<Boolean> =
        store.data.map { it[KEY_HERETIKA_SUMMONS_ANNOUNCED] ?: false }

    /**
     * Persist the Heretika Frontispiece summons-announce guard.
     *
     * Called exactly once — by `HeretikaFrontispieceUnlockAnnouncer.checkAndAnnounce`
     * at the false→true transition — with `value = true`. There is no re-lock
     * path in normal operation; a future wipe would clear this as a side
     * effect.
     */
    suspend fun setHeretikaSummonsAnnounced(value: Boolean) {
        store.edit { it[KEY_HERETIKA_SUMMONS_ANNOUNCED] = value }
    }

    companion object {
        /**
         * Production factory — pins application context internally; the property
         * delegate resolves the singleton DataStore for `sanctum_unlocked.preferences_pb`.
         */
        fun from(context: Context): SanctumPreferenceStore =
            SanctumPreferenceStore(context.applicationContext.sanctumDataStore)

        private val KEY_SANCTUM_UNLOCKED: Preferences.Key<Boolean> =
            booleanPreferencesKey("sanctum_unlocked")

        private val KEY_HERETIKA_SUMMONS_ANNOUNCED: Preferences.Key<Boolean> =
            booleanPreferencesKey("heretika_summons_announced")
    }
}
