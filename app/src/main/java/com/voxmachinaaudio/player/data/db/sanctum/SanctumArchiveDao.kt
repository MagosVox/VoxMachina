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

package com.voxmachinaaudio.player.data.db.sanctum

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import com.voxmachinaaudio.player.data.db.SANCTUM_PAGE_SIZE
import com.voxmachinaaudio.player.data.db.drainKeyset

/**
 * Bulk SELECT/DELETE/INSERT primitives across the Sanctum event-log spine.
 *
 * Sole consumer is the archive Export (collect → seal → SAF write) and Import
 * (SAF read → unseal → replace). Single-table contract (select, delete, insert).
 *
 * REPLACE conflict strategy on [insertAllEvents] mirrors the existing
 * per-row DAO pattern; combined with a preceding [deleteAllEvents],
 * restore is wholesale overwrite of `sanctum_events`. Library cache
 * tables (songs, scan-dir cache, etc.) are device-bound and rebuild
 * from MediaStore — untouched here.
 */
@Dao
interface SanctumArchiveDao {

    /** Every event row, read as [selectEventsPage] pages in `id` order ([drainKeyset]). */
    suspend fun selectAllEvents(): List<SanctumEventEntity> =
        drainKeyset(SANCTUM_PAGE_SIZE, { it.id }, ::selectEventsPage)

    /** One bounded page of [selectAllEvents]: the rows after [afterId] in `id` order ([SANCTUM_PAGE_SIZE]). */
    @Query("SELECT * FROM sanctum_events WHERE id > :afterId ORDER BY id LIMIT :limit")
    suspend fun selectEventsPage(afterId: Long, limit: Int): List<SanctumEventEntity>

    @Query("DELETE FROM sanctum_events")
    suspend fun deleteAllEvents()

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertAllEvents(rows: List<SanctumEventEntity>)
}
