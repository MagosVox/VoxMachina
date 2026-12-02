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

/** DAO for [LibraryRootEntity]. */
@Dao
interface LibraryRootDao {
    @Query("SELECT * FROM library_root ORDER BY grantedAt ASC")
    fun observeAll(): Flow<List<LibraryRootEntity>>

    @Query("SELECT * FROM library_root ORDER BY grantedAt ASC")
    suspend fun all(): List<LibraryRootEntity>

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun add(entity: LibraryRootEntity): Long

    @Query("DELETE FROM library_root WHERE treeUri = :treeUri")
    suspend fun remove(treeUri: String): Int

    @Query("UPDATE library_root SET lastScanAt = :timestamp WHERE treeUri = :treeUri")
    suspend fun touchLastScan(treeUri: String, timestamp: Long)

    /**
         * Back-fills [LibraryRootEntity.volumeUuid] for an existing row whose `add()`
         * call returned `-1` (duplicate suppressed by [OnConflictStrategy.IGNORE]).
         *
         * Required because [add] uses [OnConflictStrategy.IGNORE] — a re-grant on an
         * already-persisted row silently no-ops the insert, leaving `volumeUuid` stale.
         * This method targets only the `volumeUuid` column so no other fields are
         * disturbed.
         *
         * Monotone discipline:
         * - null → UUID: **permitted** at grant-time back-fill (and sync-time re-resolve).
         * - UUID → null: **forbidden** — enforced by callers' null-guard before
         *   invocation (ViewModel guard; sync-time logic). Also structurally
         *   enforced by the non-null `uuid: String` parameter — UUID→null overwrite
         *   is impossible at the API boundary.
         * - UUID_A → UUID_B: **forbidden** — enforced at sync-time re-resolve where
         *   the re-grant-toast UX surface exists. Grant-time back-fill does **not**
         *   enforce this case: a re-grant of the same `treeUri` with a different
         *   physical volume's UUID writes unconditionally when `resolvedUuid != null`
         *   (rare; the sync-time pass catches and surfaces the re-grant toast).
         *
         * Consumed at grant-time back-fill and sync-time UUID re-resolve.
         */
    @Query("UPDATE library_root SET volumeUuid = :uuid WHERE treeUri = :treeUri")
    suspend fun updateVolumeUuid(treeUri: String, uuid: String)
}
