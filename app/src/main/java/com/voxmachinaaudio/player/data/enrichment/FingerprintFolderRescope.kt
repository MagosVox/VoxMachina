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

package com.voxmachinaaudio.player.data.enrichment

import com.voxmachinaaudio.player.data.db.ExcludedFingerprintFolderDao
import com.voxmachinaaudio.player.data.db.ExcludedFingerprintFolderEntity

/**
 * The AcoustID leg's folder-scope re-scope use case.
 *
 * Faithful mirror of [com.voxmachinaaudio.player.data.enrichment.discogs.DiscogsFolderRescope]
 * for the fingerprint (AcoustID) leg's own [ExcludedFingerprintFolderDao] /
 * `excluded_fingerprint_folders` set — same exclusion-set semantics, same
 * [toRemove]-gated wake. See that sibling's class KDoc for the full
 * "why toRemove, not toAdd" argument (it applies identically here).
 *
 * **This leg's wake is latency-tightening, not a correctness fix.**
 * The AcoustID persistent [com.voxmachinaaudio.player.data.enrichment.scan.EnrichmentScanner]
 * loop already re-derives its candidate set every ≤5 s poll tick, so a
 * re-inclusion self-heals within one tick even absent this wake; the wake
 * simply makes it prompt.
 */
object FingerprintFolderRescope {

    /**
     * Diff [currentExclusions] against [newExclusions], issue the minimal
     * [ExcludedFingerprintFolderDao] writes to reach it, then wake the AcoustID
     * driver iff ≥1 folder was re-included ([toRemove] non-empty). [wakeDriver]
     * is injected for unit-test observability, mirroring [DiscogsFolderRescope.apply].
     */
    suspend fun apply(
        dao: ExcludedFingerprintFolderDao,
        currentExclusions: Set<String>,
        newExclusions: Set<String>,
        wakeDriver: () -> Unit,
    ) {
        // Re-included folders widen the fingerprint scope; newly excluded folders shrink it.
        val toRemove = currentExclusions - newExclusions
        val toAdd = newExclusions - currentExclusions
        toRemove.forEach { dao.include(it) }
        toAdd.forEach { dao.exclude(ExcludedFingerprintFolderEntity(it)) }
        if (toRemove.isNotEmpty()) wakeDriver()
    }
}
