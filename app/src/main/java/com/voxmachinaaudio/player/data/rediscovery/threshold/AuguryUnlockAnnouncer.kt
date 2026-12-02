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

package com.voxmachinaaudio.player.data.rediscovery.threshold

import com.voxmachinaaudio.player.data.db.sanctum.SanctumEventDao
import com.voxmachinaaudio.player.data.db.sanctum.SanctumEventEntity
import com.voxmachinaaudio.player.data.rediscovery.schedule.workmanager.RediscoveryPreferenceStore
import com.voxmachinaaudio.player.data.sanctum.AUGURY_UNLOCK_PRECISE_BIT
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.first
import java.time.LocalDate
import java.time.ZoneId

/**
 * Emits a one-shot announcement signal on the first non-empty
 * [com.voxmachinaaudio.player.ui.augury.AuguryShelfState.Shelves] emission.
 *
 * Fires on the first non-empty Shelves emission, not on the 99 → 100 whole_track
 * count-crossing, which announced a section that then rendered empty on fresh-history
 * devices (six of eight shelves require time-depth or pattern-depth that doesn't exist
 * in the first month). The caller invokes only when a non-empty Shelves emission is
 * being produced, so the toast aligns with what the user can see.
 *
 * **One-shot per device:** the announcement fires exactly once per device lifetime.
 * [RediscoveryPreferenceStore.auguryUnlockAnnounced] persists the fired state; once
 * true it is never reset in normal operation. Devices that already announced under the
 * prior count-crossing contract keep the preference set — no re-fire occurs. A
 * re-install or data clear resets the preference, allowing the announcement to fire
 * again on a fresh device.
 *
 * **Toast only — no haptic:** a toast+haptic combination would enact
 * the gamification pattern the catalog's editorial rules explicitly forbid.
 *
 * **Precise `sanctum_events` co-write:**
 * at the false → true transition of [RediscoveryPreferenceStore.auguryUnlockAnnounced],
 * [checkAndAnnounce] also inserts a `sanctum_events` row with
 * `axis='augury_unlock'`, `intValue=[AUGURY_UNLOCK_PRECISE_BIT]` (bit 0 = 1, precise
 * event-time write). This is the substrate for the eventual "first
 * Augury arrived on {date}" ceremony.
 *
 * **Install-time approximate fixup:**
 * [maybeRunInstallFixup] writes ONE approximate row (`intValue = 0L`, `value =
 * "approximate"`) for devices where [RediscoveryPreferenceStore.auguryUnlockAnnounced]
 * is already true but no `augury_unlock` Sanctum row yet exists. This closes the
 * upgrade-cohort gap for users who unlocked before the fixup shipped. The fixup is gated by
 * [RediscoveryPreferenceStore.auguryFixupCompleted] and runs at most once per device.
 *
 * **Asymmetric provenance:** precise rows carry [AUGURY_UNLOCK_PRECISE_BIT]; approximate
 * (fixup) rows carry `intValue = 0L`. The eventual UI consumer
 * distinguishes via bit-AND at the consumption seam.
 *
 * **Usage:** the ViewModel calls [checkAndAnnounce] after emitting a non-empty
 * Shelves state. The UI collects [announcementSignal] and shows a one-shot Toast.
 * App init calls [maybeRunInstallFixup] once at first launch under the new version.
 *
 * @param preferenceStore Preference store carrying [RediscoveryPreferenceStore.auguryUnlockAnnounced]
 *   and [RediscoveryPreferenceStore.auguryFixupCompleted].
 * @param sanctumEventDao DAO for writing `sanctum_events` rows. Used for the precise
 *   co-write and the install-time approximate fixup.
 */
public class AuguryUnlockAnnouncer(
    private val preferenceStore: RediscoveryPreferenceStore,
    private val sanctumEventDao: SanctumEventDao,
) {

    private val _announcementSignal = MutableSharedFlow<Unit>(replay = 0, extraBufferCapacity = 1)

    /**
     * One-shot announcement signal. Emits a single [Unit] on the first invocation
     * after which the device preference is not yet set.
     *
     * **UI consumption:** collect with `collectLatest` or a `LaunchedEffect` that
     * responds to each emission and shows the unlock toast text from
     * [com.voxmachinaaudio.player.data.rediscovery.copy.RediscoveryAuguryCopy.Ceremonial.UNLOCK_TOAST].
     */
    public val announcementSignal: Flow<Unit> = _announcementSignal.asSharedFlow()

    /**
     * Fire the announcement if the one-shot preference is not yet set.
     *
     * Caller invokes after emitting a non-empty Shelves state. The preference guard
     * blocks re-fire on subsequent invocations.
     *
     * At the false → true transition, also inserts a precise `sanctum_events` row with
     * `axis='augury_unlock'`, `intValue=[AUGURY_UNLOCK_PRECISE_BIT]`.
     * Insertion point: between [RediscoveryPreferenceStore.setAuguryUnlockAnnounced]
     * and the [_announcementSignal] emit, so the row is written only on the actual unlock.
     *
     * @param augurySlug The slug identifier of the augury that triggered the unlock
     *   (e.g. "chunk_vibe"). Written as `value` in the `sanctum_events` row to preserve
     *   which augury was present at unlock time. Passed by the ViewModel caller.
     */
    public suspend fun checkAndAnnounce(augurySlug: String = "unknown") {
        val alreadyAnnounced = preferenceStore.auguryUnlockAnnounced.first()
        if (alreadyAnnounced) return

        // Set the one-shot flag before emitting to prevent re-announcement on
        // rapid re-composition or race conditions.
        preferenceStore.setAuguryUnlockAnnounced()

        // Precise co-write: insert Sanctum event row at the moment of the false → true
        // transition. intValue bit 0 = 1 (AUGURY_UNLOCK_PRECISE_BIT) marks this as an
        // exact event-time write (not an install-time approximation).
        val nowMs = System.currentTimeMillis()
        val dayKey = LocalDate.now(ZoneId.systemDefault()).toString()
        val localHour = java.time.LocalTime.now(ZoneId.systemDefault()).hour
        sanctumEventDao.insert(
            SanctumEventEntity(
                startTs = nowMs,
                endTs = nowMs,
                dayKey = dayKey,
                axis = "augury_unlock",
                value = augurySlug,
                intValue = AUGURY_UNLOCK_PRECISE_BIT,
                localHour = localHour,
            )
        )

        _announcementSignal.tryEmit(Unit)
    }

    /**
     * One-shot install-time fixup for upgrade-cohort devices.
     *
     * Runs at most once per device (gated by [RediscoveryPreferenceStore.auguryFixupCompleted]).
     * If [RediscoveryPreferenceStore.auguryUnlockAnnounced] is true but no `augury_unlock`
     * Sanctum row exists, writes ONE approximate row with `intValue = 0L` (bit 0 clear —
     * approximate, NOT precise) and `value = "approximate"` (self-describing sentinel, no
     * collision with any future legitimate `axis='augury_unlock'` value).
     *
     * The eventual UI consumer reads: "The first Augury arrived on or
     * before {date}" for approximate rows, vs. "The first Augury arrived on {date} — '{slug}'"
     * for precise rows. Asymmetric provenance.
     *
     * Must be called once at app init (e.g. from MainActivity.onCreate or equivalent
     * cold-launch path) after the DAO and preference store are available.
     */
    public suspend fun maybeRunInstallFixup() {
        val fixupAlreadyDone = preferenceStore.auguryFixupCompleted.first()
        if (fixupAlreadyDone) return

        val alreadyAnnounced = preferenceStore.auguryUnlockAnnounced.first()
        if (!alreadyAnnounced) {
            // Augury never unlocked on this device — no fixup row needed.
            // Still persist the sentinel so we don't re-check on every launch.
            preferenceStore.setAuguryFixupCompleted()
            return
        }

        // Check whether a precise row already exists (e.g. this is a re-run in the
        // same session due to a crash between the write and the sentinel). If an
        // augury_unlock row already exists we don't write a second one.
        val existingRowCount = sanctumEventDao.countAuguryUnlockRows()
        if (existingRowCount > 0) {
            preferenceStore.setAuguryFixupCompleted()
            return
        }

        // Write the approximate fixup row.
        val nowMs = System.currentTimeMillis()
        val dayKey = LocalDate.now(ZoneId.systemDefault()).toString()
        val localHour = java.time.LocalTime.now(ZoneId.systemDefault()).hour
        sanctumEventDao.insert(
            SanctumEventEntity(
                startTs = nowMs,
                endTs = nowMs,
                dayKey = dayKey,
                axis = "augury_unlock",
                value = "approximate",
                intValue = 0L,
                localHour = localHour,
            )
        )

        preferenceStore.setAuguryFixupCompleted()
    }
}
