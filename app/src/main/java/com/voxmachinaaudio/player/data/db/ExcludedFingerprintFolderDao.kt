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

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import kotlinx.coroutines.flow.Flow

/**
 * DAO for [ExcludedFingerprintFolderEntity] — the fingerprint-scope exclusion
 * set.
 *
 * Consumed by [com.voxmachinaaudio.player.data.enrichment.FingerprintCandidateDao.fingerprintCandidates]'s
 * `NOT EXISTS` correlated subquery — this DAO itself is the write/observe
 * surface for the scope-picker UI, not the read path the candidate filter
 * uses (that reads `excluded_fingerprint_folders` directly in SQL, never
 * through this interface, per the same "the DAO is the SQL shape, not a
 * Kotlin round-trip" discipline [FingerprintCandidateDao] itself documents).
 */
@Dao
interface ExcludedFingerprintFolderDao {

    /** Exclude a folder subtree from the fingerprint stage. Idempotent. */
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun exclude(entity: ExcludedFingerprintFolderEntity)

    /** Re-include a previously excluded folder subtree. No-op if absent. */
    @Query("DELETE FROM excluded_fingerprint_folders WHERE folderPath = :folderPath")
    suspend fun include(folderPath: String)

    /** Clear every exclusion — restores "all library folders". */
    @Query("DELETE FROM excluded_fingerprint_folders")
    suspend fun includeAll()

    /** Reactive snapshot of every excluded folder prefix — drives the picker + entry subtext. */
    @Query("SELECT * FROM excluded_fingerprint_folders")
    fun allFlow(): Flow<List<ExcludedFingerprintFolderEntity>>

    /** One-shot snapshot, used by tests and non-reactive callers. */
    @Query("SELECT * FROM excluded_fingerprint_folders")
    suspend fun all(): List<ExcludedFingerprintFolderEntity>
}
