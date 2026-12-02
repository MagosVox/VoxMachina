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
 * Physical-song -> logical-song mapping. ONE-SONG-ONE-GROUP invariant:
 * `songId` is the SOLE primary key (a composite `(songId, logicalSongId)` PK
 * would permit one song in multiple groups, which contradicts the
 * one-song-one-group rule).
 *
 * `songId` references `songs(id)` ON DELETE CASCADE: scan-deleted songs
 * automatically lose their membership row. `logicalSongId` references
 * `logical_song(id)` ON DELETE CASCADE: deleting a logical group cleans up
 * memberships transitively.
 *
 * Index on `logicalSongId` because grouping queries pivot on it
 * (`SELECT * FROM song_logical_membership WHERE logicalSongId = ?`).
 */
@Entity(
    tableName = "song_logical_membership",
    foreignKeys = [
        ForeignKey(
            entity = SongEntity::class,
            parentColumns = ["id"],
            childColumns = ["songId"],
            onDelete = ForeignKey.CASCADE,
        ),
        ForeignKey(
            entity = LogicalSongEntity::class,
            parentColumns = ["id"],
            childColumns = ["logicalSongId"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
    indices = [Index("logicalSongId")],
)
data class SongLogicalMembershipEntity(
    @PrimaryKey val songId: Long,
    val logicalSongId: Long,
)
