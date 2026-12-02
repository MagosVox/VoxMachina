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

package com.voxmachinaaudio.player.data

/**
 * Tree node representing a single directory in the user's music library.
 *
 * [tracks] contains only songs stored directly in this folder (not recursive).
 * [subfolders] are sorted alphabetically by [name] at build time by [FolderTreeBuilder].
 */
data class FolderNode(
    val path: String,                      // absolute directory path
    val name: String,                      // leaf directory name (display label)
    val subfolders: List<FolderNode>,
    val tracks: List<Song>,                // direct-child tracks only, not recursive
)
