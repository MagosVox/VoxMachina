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

package com.voxmachinaaudio.player.data.rediscovery.db

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction

/**
 * Debug-only DAO for [ShelfMaterializationTraceEntity].
 *
 * The trace table is always present in the schema; write paths are gated by
 * BuildConfig.DEBUG at the call site. This DAO is obtained from AppDatabase only
 * from debug-build code paths — production code does not call it.
 *
 * Retention: 7 days. Daily precompute sweeps via [pruneTracesBefore].
 */
@Dao
public interface RediscoveryDebugDao {

    /** Insert one trace row (gated by BuildConfig.DEBUG at the call site). */
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    public suspend fun insertTrace(entity: ShelfMaterializationTraceEntity)

    /** Batch insert trace rows — @Transaction keeps one Flow event per batch. */
    @Transaction
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    public suspend fun insertTraces(entities: List<ShelfMaterializationTraceEntity>)

    /** Fetch all trace rows for a (slug, dayKey) pair — primary debug query surface. */
    @Query(
        "SELECT * FROM shelf_materialization_trace " +
            "WHERE slug = :slug AND dayKey = :dayKey"
    )
    public suspend fun getTraces(slug: String, dayKey: String): List<ShelfMaterializationTraceEntity>

    /** Prune trace rows older than [cutoffDayKey] (7-day retention). */
    @Query(
        "DELETE FROM shelf_materialization_trace " +
            "WHERE dayKey < :cutoffDayKey"
    )
    public suspend fun pruneTracesBefore(cutoffDayKey: String)
}
