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

package com.voxmachinaaudio.player.data.rediscovery.schedule.workmanager

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

private val Context.rediscoveryPrefsDataStore: DataStore<Preferences>
    by preferencesDataStore(name = "rediscovery_schedule")

/**
 * DataStore-backed preference store for Rediscovery Augury scheduling state.
 *
 * Stores Rediscovery Augury scheduling state AND install-time-fixup sentinels that close
 * upgrade-cohort gaps in adjacent work (duplicate-appearance prune, augury timestamp fixup).
 *
 *  - [lastPrecomputeDayKey]: the ISO-8601 date string ("2026-05-31") of the last
 *    successfully completed daily precompute pass. Used by [RediscoveryColdLaunchHandler]
 *    to detect dayKey advances and trigger on-demand precompute.
 *  - [auguryUnlockAnnounced]: one-shot boolean; true once the unlock toast has been shown
 *    on this device. Written by [AuguryUnlockAnnouncer.checkAndAnnounce]
 *    on the first non-empty Shelves emission.
 *  - [auguryDisclosureExpanded]: persisted expanded/collapsed state of the Auguries
 *    disclosure card on the Playlists tab.
 *    Default false (collapsed). Last-gesture-wins; null transition handled at VM layer
 *    via [stateIn] nullable seed.
 *  - [witnessedWirePruneCompleted]: one-shot sentinel for the duplicate-appearance prune.
 *  - [auguryFixupCompleted]: one-shot sentinel for the install-time augury
 *    timestamp fixup. True once the fixup has run on this device. Prevents the
 *    approximate `sanctum_events` row from being written
 *    more than once per device.
 *
 * **Backup posture:** excluded from Android Auto Backup. The last-precompute dayKey is
 * device-local runtime state; restoring it from a backup would suppress a legitimate
 * cold-launch trigger on a freshly-installed or restored device. See
 * `data_extraction_rules.xml` and `backup_rules.xml` for the exclusion declarations.
 *
 * DI idiom: [from] factory pins application context; direct [DataStore] constructor
 * for test injection.
 */
public class RediscoveryPreferenceStore(
    private val store: DataStore<Preferences>,
) {

    /**
     * ISO-8601 date string of the last successful daily precompute (e.g. "2026-05-31").
     * Null / empty string = precompute has never completed on this device.
     */
    public val lastPrecomputeDayKey: Flow<String?> =
        store.data.map { it[KEY_LAST_PRECOMPUTE_DAY_KEY] }

    /**
     * One-shot flag: true once the unlock-announcement toast has been shown on this device
     * (one-shot per device, not per chunk transition, not per launch).
     */
    public val auguryUnlockAnnounced: Flow<Boolean> =
        store.data.map { it[KEY_AUGURY_UNLOCK_ANNOUNCED] ?: false }

    /**
     * Persisted expanded/collapsed state of the Auguries disclosure card on the
     * Playlists tab. Default false (collapsed).
     * Last-gesture-wins. Mirrors the [auguryUnlockAnnounced] one-shot pattern.
     */
    public val auguryDisclosureExpanded: Flow<Boolean> =
        store.data.map { it[KEY_AUGURY_DISCLOSURE_EXPANDED] ?: false }

    /**
     * One-shot flag: true once the duplicate-appearance prune has
     * executed on this device.
     *
     * Earlier builds had no `shelf_appearances` UNIQUE constraint AND no application-level
     * idempotency — WorkManager retries inflated the fatigue ledger.
     * `pruneDuplicateAppearances()` cleans this once at first opportunity, gated by this
     * flag so subsequent cold launches skip the no-op DELETE.
     */
    public val witnessedWirePruneCompleted: Flow<Boolean> =
        store.data.map { it[KEY_WITNESSED_WIRE_PRUNE_COMPLETED] ?: false }

    /**
     * One-shot flag: true once the install-time augury timestamp fixup has
     * executed on this device.
     *
     * The fixup writes an approximate `sanctum_events` row with `axis='augury_unlock'`
     * for devices where [auguryUnlockAnnounced] is true but no such row exists in the
     * Sanctum. This closes the upgrade-cohort gap for users who unlocked Augury before
     * the fixup shipped. The sentinel prevents the fixup
     * from re-firing on subsequent launches.
     */
    public val auguryFixupCompleted: Flow<Boolean> =
        store.data.map { it[KEY_AUGURY_FIXUP_COMPLETED] ?: false }

    /** Record a completed precompute pass for [dayKey]. */
    public suspend fun setLastPrecomputeDayKey(dayKey: String) {
        store.edit { it[KEY_LAST_PRECOMPUTE_DAY_KEY] = dayKey }
    }

    /** Mark the unlock announcement as shown — one-shot, never reset in normal operation. */
    public suspend fun setAuguryUnlockAnnounced() {
        store.edit { it[KEY_AUGURY_UNLOCK_ANNOUNCED] = true }
    }

    /** Write the new expanded/collapsed state of the Auguries disclosure card. */
    public suspend fun setAuguryDisclosureExpanded(expanded: Boolean) {
        store.edit { it[KEY_AUGURY_DISCLOSURE_EXPANDED] = expanded }
    }

    /**
     * Mark the duplicate-appearance prune as completed — one-shot,
     * never reset in normal operation. Idempotent across reinstalls (DataStore-persisted).
     */
    public suspend fun setWitnessedWirePruneCompleted() {
        store.edit { it[KEY_WITNESSED_WIRE_PRUNE_COMPLETED] = true }
    }

    /**
     * Mark the augury timestamp fixup as completed — one-shot, never reset
     * in normal operation. Idempotent across reinstalls (DataStore-persisted).
     */
    public suspend fun setAuguryFixupCompleted() {
        store.edit { it[KEY_AUGURY_FIXUP_COMPLETED] = true }
    }

    /**
     * Atomically flip the persisted expanded/collapsed state of the Auguries disclosure
     * card.
     *
     * DataStore's [androidx.datastore.preferences.core.edit] block executes the
     * read-modify-write under a serialized writer queue per DataStore contract — two
     * concurrent invocations cannot interleave; their net effect is two flips, not one.
     * A non-atomic `first()` + `setAuguryDisclosureExpanded(!current)`
     * pattern could read pre-toggle twice under near-simultaneous
     * taps and collapse to a single net flip.
     */
    public suspend fun toggleAuguryDisclosureExpanded() {
        store.edit { prefs ->
            val current = prefs[KEY_AUGURY_DISCLOSURE_EXPANDED] ?: false
            prefs[KEY_AUGURY_DISCLOSURE_EXPANDED] = !current
        }
    }

    public companion object {
        /** Production factory — pins application context internally. */
        public fun from(context: Context): RediscoveryPreferenceStore =
            RediscoveryPreferenceStore(context.applicationContext.rediscoveryPrefsDataStore)

        private val KEY_LAST_PRECOMPUTE_DAY_KEY: Preferences.Key<String> =
            stringPreferencesKey("last_precompute_day_key")

        private val KEY_AUGURY_UNLOCK_ANNOUNCED: Preferences.Key<Boolean> =
            booleanPreferencesKey("augury_unlock_announced")

        private val KEY_AUGURY_DISCLOSURE_EXPANDED: Preferences.Key<Boolean> =
            booleanPreferencesKey("augury_disclosure_expanded")

        private val KEY_WITNESSED_WIRE_PRUNE_COMPLETED: Preferences.Key<Boolean> =
            booleanPreferencesKey("witnessed_wire_prune_completed")

        private val KEY_AUGURY_FIXUP_COMPLETED: Preferences.Key<Boolean> =
            booleanPreferencesKey("augury_fixup_completed")
    }
}
