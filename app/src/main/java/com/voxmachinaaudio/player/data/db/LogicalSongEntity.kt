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
 * One row per logical recording grouping. Members are joined via
 * [SongLogicalMembershipEntity].
 *
 * `fingerprint` is intentionally NOT UNIQUE: two distinct logical groups MAY
 * share a fingerprint when the user has explicitly split a member into its own
 * singleton group via [SongSplitOverrideEntity]. Uniqueness is enforced at the
 * grouping-pass layer per fingerprint among non-split songs, NOT at the schema
 * layer (splits could not be represented otherwise).
 */
@Entity(tableName = "logical_song")
data class LogicalSongEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0L,
    val fingerprint: String,
)
