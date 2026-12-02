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

package com.voxmachinaaudio.player.data.enrichment.discogs

import com.voxmachinaaudio.player.data.db.ExcludedDiscogsFolderDao
import com.voxmachinaaudio.player.data.db.ExcludedDiscogsFolderEntity

/**
 * The Discogs leg's folder-scope re-scope use case.
 *
 * Owns the diff-write + the driver-wake decision for a Discogs folder-scope
 * edit, lifted out of the `MainActivity` Compose closure into a testable
 * domain object (one tested owner for the wake rule), mirroring the
 * injectable-callback shape [DiscogsIdentificationRestart] already uses.
 *
 * **The wake gate is [toRemove], NOT [toAdd].** The picker operates on an EXCLUSION set:
 * [ExcludedDiscogsFolderDao.exclude] INSERTs a row (folder REMOVED from scope);
 * [ExcludedDiscogsFolderDao.include] DELETEs it (folder ADDED BACK to scope).
 * So a folder being newly **excluded** lands in `toAdd` (scope SHRINKS — no new
 * work), and a folder being **re-included** lands in `toRemove` (scope WIDENS —
 * the newly-covered songs are what need a driver). Gating the wake on
 * `toRemove.isNotEmpty()` fires it exactly when re-inclusion admits fresh work,
 * and stays silent on exclusion-only edits that only ever shrink the candidate
 * set.
 */
object DiscogsFolderRescope {

    /**
     * Diff [currentExclusions] against [newExclusions], issue the minimal
     * [ExcludedDiscogsFolderDao] writes to reach it, then wake the Discogs
     * driver iff ≥1 folder was re-included ([toRemove] non-empty). [wakeDriver]
     * is injected so a unit test can assert the wake fired (or did not) without
     * standing up [com.voxmachinaaudio.player.data.enrichment.discogs.scan.DiscogsAcquisitionController].
     */
    suspend fun apply(
        dao: ExcludedDiscogsFolderDao,
        currentExclusions: Set<String>,
        newExclusions: Set<String>,
        wakeDriver: () -> Unit,
    ) {
        val toRemove = currentExclusions - newExclusions // re-included → scope WIDENS
        val toAdd = newExclusions - currentExclusions // newly excluded → scope SHRINKS
        toRemove.forEach { dao.include(it) }
        toAdd.forEach { dao.exclude(ExcludedDiscogsFolderEntity(it)) }
        if (toRemove.isNotEmpty()) wakeDriver()
    }
}
