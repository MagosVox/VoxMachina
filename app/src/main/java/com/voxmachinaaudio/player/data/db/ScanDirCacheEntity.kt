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

/**
 * Per-directory mtime cache for the SAF scan path.
 *
 * Keyed by the composite (treeAuthority, parentDocId) coordinate pair used by
 * the SAF walker. The walker writes
 * [latestMtime] (the max [DocumentsContract.Document.COLUMN_LAST_MODIFIED]
 * observed across the directory's children); the next sync skips a
 * subtree whose recorded mtime has not advanced.
 */
@Entity(
    tableName = "filesystem_dir_cache",
    primaryKeys = ["treeAuthority", "parentDocId"],
)
data class ScanDirCacheEntity(
    val treeAuthority: String,
    val parentDocId: String,
    val latestMtime: Long,
)
