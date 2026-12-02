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

package com.voxmachinaaudio.player.data.db

import androidx.room.Entity
import androidx.room.PrimaryKey

/**
 * A single Discogs-lookup-excluded folder subtree, keyed by its
 * `canonicalLocation`-shaped prefix (the same string shape
 * [SongEntity.canonicalLocation] carries).
 *
 * **Mirrors [ExcludedFingerprintFolderEntity]** — same blocklist-not-allowlist
 * semantics, same subtree-bounded-prefix matching contract, same
 * no-foreign-key/no-cascade posture, same blank-guard rationale. See that
 * class's own KDoc for the full argument on each point; not restated here
 * beyond what differs.
 *
 * **A SEPARATE table from `excluded_fingerprint_folders` — deliberately,
 * not a reuse.** Fingerprint-scope excludes a folder from AUDIO
 * fingerprinting/egress (the AcoustID path's concern); Discogs never
 * fingerprints or egresses audio at all — its own scope question is "should
 * this folder's EXISTING TEXT TAGS be looked up against Discogs," a
 * materially different consent/scope axis a listener may reasonably set
 * independently of the fingerprint one (e.g. excluding a folder from
 * AcoustID's audio fingerprint for privacy while still wanting Discogs'
 * text-only lookup for it, or vice versa).
 */
@Entity(tableName = "excluded_discogs_folders")
data class ExcludedDiscogsFolderEntity(
    @PrimaryKey val folderPath: String,
) {
    init {
        // Blank-guard — mirrors ExcludedFingerprintFolderEntity's own init
        // block (same "a blank prefix matches every canonicalLocation,
        // silently excluding the WHOLE library" hazard, same SQL shape
        // DiscogsAdmissionCandidateDao's own NOT EXISTS clause uses).
        require(folderPath.isNotBlank()) {
            "ExcludedDiscogsFolderEntity.folderPath must not be blank " +
                "(a blank prefix would exclude every canonicalLocation, not one folder)"
        }
    }
}
