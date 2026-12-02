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

/**
 * One row per (slug, songId, dayKey) appearance — the fatigue-decay ledger.
 *
 * No surrogate primary key — the table is append-only; all reads are range-queries
 * over (slug, songId) or dayKey, served by the two declared indices.
 *
 * Prune policy: dayKey < today−7 AND slug IN active_slugs — executed at the
 * daily precompute pass. Slug-removal rows: DELETE WHERE slug NOT IN
 * active_slugs. Slug-rename requires an explicit migration.
 *
 * [INDEX(slug, songId)]: supports fatigueDecay lookups (given slug + songId, find
 *   recent dayKeys).
 * [INDEX(dayKey)]: supports prune-by-age sweep.
 */
@Entity(
    tableName = "shelf_appearances",
    indices = [
        Index(value = ["slug", "songId"]),
        Index(value = ["dayKey"]),
    ],
)
public data class ShelfAppearanceEntity(
    @androidx.room.PrimaryKey(autoGenerate = true)
    val id: Long = 0,
    val slug: String,
    val songId: Long,
    val dayKey: String,
)
