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
 * Decoded text tags from a RIFF `LIST INFO` chunk.
 *
 * Sub-chunks recognized:
 *  - `INAM` → [title]
 *  - `IART` → [artist]
 *  - `IPRD` → [album]
 *  - `ICRD` → [year] (4-digit year scanned from value text)
 *  - `IGNR` → [genre]
 *  - `ITRK` → [trackNumber] (numeric prefix; non-numeric → null)
 *
 * Sub-chunk text is null-terminated and decoded as ISO-8859-1 per RIFF convention.
 */
data class RiffInfoTags(
    val title: String?,
    val artist: String?,
    val album: String?,
    val year: Int?,
    val genre: String?,
    val trackNumber: Int?,
) {
    /** True when at least one of title / artist / album is non-blank. */
    fun hasUsableTags(): Boolean =
        !title.isNullOrBlank() || !artist.isNullOrBlank() || !album.isNullOrBlank()
}
