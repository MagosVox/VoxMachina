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
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

/**
 * Pure threshold gate for the Rediscovery Augury section.
 *
 * The section threshold is **100 whole_track events** — below this the Augury
 * cards do not render at all; only the BitPerfectCard and a ceremonial footer
 * line are shown.
 *
 * This class is **pure threshold logic with no side effects.** It does not
 * write preferences, does not emit announcements, and does not mutate state.
 * Side effects (unlock announcement) live in [AuguryUnlockAnnouncer].
 *
 * Sanctum-inviolate: reads from [SanctumEventDao] in read-only mode only.
 * No write paths, no delete paths, no insert paths.
 *
 * @param sanctumEventDao Read-only DAO over the Sanctum event spine.
 */
public class AuguryThresholdGate(
    private val sanctumEventDao: SanctumEventDao,
) {

    /**
     * Returns `true` if [wholeTrackCount] meets or exceeds the 100-event floor.
     *
     * This is the canonical threshold predicate. All callers use this method rather
     * than hardcoding the 100 literal, so the floor is maintained in one place.
     */
    public fun isUnlocked(wholeTrackCount: Int): Boolean = wholeTrackCount >= THRESHOLD

    /**
     * Reactive whole_track count from the Sanctum event spine.
     *
     * Emits the current count and re-emits on every Sanctum write (via Room's
     * [androidx.room.InvalidationTracker]). The ViewModel subscribes to this to
     * gate the Augury shelf state machine.
     *
     * **Read-only (Sanctum-inviolate):** this Flow derives from
     * [SanctumEventDao.countWholeTrackSessions], which is a SELECT COUNT query.
     * No mutations are performed here.
     */
    public fun countWholeTracks(): Flow<Int> =
        sanctumEventDao.observeChangeTicker().map {
            sanctumEventDao.countWholeTrackSessions().toInt()
        }

    public companion object {
        /** Minimum whole_track event count to unlock the Augury section. */
        public const val THRESHOLD: Int = 100
    }
}
