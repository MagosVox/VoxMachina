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
 * A single excluded folder subtree, keyed by its `canonicalLocation`-shaped
 * prefix (the same string shape [SongEntity.canonicalLocation] carries).
 *
 * **Blocklist, not allowlist.** The folder-scope surface persists
 * what is *excluded*, never what is *included* — the folder set visible to
 * the picker is derived live from the current scan, so an allowlist would
 * silently drop any newly-scanned folder out of scope (stale-subset bug). An
 * absent row means "in scope"; a present row means "excluded". Empty table ⇒
 * every folder is fingerprinted.
 *
 * **Subtree-bounded.** [folderPath] is matched against
 * [SongEntity.canonicalLocation] via the SAME trailing-slash-bounded
 * `startsWith` primitive [com.voxmachinaaudio.player.data.LibrarySyncManager.isWithinGrantedScope]
 * uses for the granted-scope predicate (one prefix-matcher) — see
 * [com.voxmachinaaudio.player.data.enrichment.FingerprintCandidateDao.fingerprintCandidates]'s
 * `NOT EXISTS` correlated subquery, which mirrors that same semantics in SQL.
 * Excluding a folder excludes its whole subtree; an exact match on
 * [folderPath] itself is also excluded (a leaf folder with no children is
 * excludable on its own).
 *
 * No foreign key: a folder path is not a row-scoped reference to any single
 * [SongEntity] — it is a path prefix shared by an arbitrary, changing set of
 * songs. An excluded row for a folder that no longer exists in the granted
 * scope is simply inert (its prefix matches nothing); it is never cleaned up
 * automatically (no reconciliation-driven deletion).
 *
 * No cascade concern follows from the above: there is no parent row whose
 * deletion should cascade here.
 */
@Entity(tableName = "excluded_fingerprint_folders")
data class ExcludedFingerprintFolderEntity(
    @PrimaryKey val folderPath: String,
) {
    init {
        // Blank-guard — an empty [folderPath] is a prefix of EVERY
        // [SongEntity.canonicalLocation] under both
        // [FingerprintCandidateDao.fingerprintCandidates]'s SQL `SUBSTR(...,
        // 1, LENGTH('') + 1) = '/'` clause AND
        // [com.voxmachinaaudio.player.data.LibrarySyncManager.isWithinGrantedScope]'s
        // own `"$canonicalLocation/".startsWith("/")` check (both true for
        // ANY non-blank location) — a single blank row would silently
        // exclude the WHOLE library from fingerprinting, not one folder.
        // Enforced at the entity constructor so no insert path (this DAO's
        // [ExcludedFingerprintFolderDao.exclude], a future migration, a test
        // fixture) can ever construct one.
        require(folderPath.isNotBlank()) {
            "ExcludedFingerprintFolderEntity.folderPath must not be blank " +
                "(a blank prefix would exclude every canonicalLocation, not one folder)"
        }
    }
}
