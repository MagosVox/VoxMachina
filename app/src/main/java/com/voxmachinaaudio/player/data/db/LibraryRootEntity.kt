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
import androidx.room.Index
import androidx.room.PrimaryKey

/**
 * One row per persisted SAF tree-URI grant.
 *
 * The `volumeUuid` column was added in schema v25.
 */
@Entity(
    tableName = "library_root",
    indices = [Index(value = ["treeUri"], unique = true)],
)
data class LibraryRootEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0L,
    val treeUri: String,
    val displayName: String,
    val authority: String,
    val grantedAt: Long,
    val lastScanAt: Long? = null,
    /**
     * Stable `StorageVolume.uuid` for this grant, populated at grant time and
     * back-filled on first successful sync-time resolution.
     *
     * UUID-null is first-class:
     * - Primary emulated storage always returns null UUID by Android contract.
     * - FAT32 on some OEMs returns null.
     * - Pre-v25 legacy rows are null until first successful resolution.
     * - Vendor-authority grants (Samsung MyFiles, Sony Files, etc.) carry no
     *   UUID-shaped rootDocId segment → permanently null; row anchors by treeUri.
     *
     * Monotone resolution discipline: null→UUID permitted; UUID→null forbidden;
     * UUID_A→UUID_B forbidden (surfaces re-grant prompt instead).
     */
    val volumeUuid: String? = null,
)
