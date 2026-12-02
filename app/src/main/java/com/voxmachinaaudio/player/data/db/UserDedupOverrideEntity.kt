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
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey

/**
 * User's chosen canonical copy per fingerprint. Survives group dissolve and
 * rebuild — the row is fingerprint-keyed, not group-keyed, so the next dedup
 * pass re-applies the canonical-copy policy on whichever members survive.
 *
 * `canonicalSongId` is nullable. ON DELETE SET NULL: when the chosen canonical
 * is scan-deleted, the override row remains but its preference falls through
 * to the rest of the canonical-copy policy ladder (bitDepth -> dateModified ->
 * lowest songId) on the next pass.
 */
@Entity(
    tableName = "user_dedup_overrides",
    foreignKeys = [
        ForeignKey(
            entity = SongEntity::class,
            parentColumns = ["id"],
            childColumns = ["canonicalSongId"],
            onDelete = ForeignKey.SET_NULL,
        ),
    ],
    indices = [Index("canonicalSongId")],
)
data class UserDedupOverrideEntity(
    @PrimaryKey val fingerprint: String,
    val canonicalSongId: Long?,
)
