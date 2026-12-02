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

import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

/**
 * Debug-build scoring trace — one row per (slug, dayKey, songId) scored during
 * materialization.
 *
 * This entity is always registered in the Room schema (no build-type-conditional
 * entity registration — there is no established project precedent for that pattern).
 * The WRITE code path (populating rows) is gated by BuildConfig.DEBUG at the
 * materialization call site. The table exists and is queryable in all
 * build types; rows are only written in debug builds.
 *
 * Retention: 7 days, swept at daily precompute.
 *
 * [INDEX(slug, dayKey)]: supports lookup of all trace rows for a given
 *   (slug, dayKey) pair — the primary debug query surface.
 *
 * [componentScores]: JSON map of signal-id → score for each component evaluated.
 * [dropReason]: null if song was kept; non-null string describes the floor that
 *   caused the drop.
 */
@Entity(
    tableName = "shelf_materialization_trace",
    indices = [
        Index(value = ["slug", "dayKey"]),
    ],
)
public data class ShelfMaterializationTraceEntity(
    @PrimaryKey(autoGenerate = true)
    val id: Long = 0,
    val slug: String,
    val dayKey: String,
    val songId: Long,
    val componentScores: String,
    val fatigue: Double,
    val finalScore: Double,
    val dropReason: String?,
)
