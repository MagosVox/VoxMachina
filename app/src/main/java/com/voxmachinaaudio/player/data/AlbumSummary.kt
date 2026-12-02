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
 * Lightweight album projection for library browsing.
 *
 * @param year Release year, if available. Used
 *   for artist-mode sort order in [ObscuraAlbumRow] (descending year, then name). Defaults
 *   to `null` to preserve all existing construction sites that predate this field.
 * @param fidelity Aggregated source-fidelity stamp for the album's witnessed track cohort, or
 *   `null` when all tracks are unwitnessed.
 *   Defaults to `null` to preserve all existing construction sites that predate this field.
 */
data class AlbumSummary(
    val albumName: String,
    val albumId: Long,
    val artistName: String,
    val albumArtUri: String?,
    val trackCount: Int,
    val totalDurationMs: Long,
    val year: Int? = null,
    val fidelity: AlbumFidelity? = null,
)
