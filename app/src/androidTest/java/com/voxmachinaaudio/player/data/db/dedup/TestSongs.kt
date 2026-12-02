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

package com.voxmachinaaudio.player.data.db.dedup

import com.voxmachinaaudio.player.data.db.SongEntity

/**
 * Test fixtures shared across Rite of Collation Gate 1 instrumented tests.
 * Pure helpers, no Room dependency.
 */
internal fun makeSong(
    id: Long,
    title: String = "Title $id",
    artist: String = "Artist",
    album: String = "Album",
    durationMs: Long = 200_000L,
    mimeType: String? = "audio/flac",
    bitDepth: Int? = 16,
    // Granted Tree Gate 2: SongEntity replaced folderPath with canonicalLocation.
    folderPath: String = "/storage/test",
    fileName: String = "song$id.flac",
): SongEntity = SongEntity(
    id = id,
    title = title,
    artist = artist,
    album = album,
    albumId = 0L,
    durationMs = durationMs,
    uri = "content://stub/$id",
    albumArtUri = null,
    embeddedArtPath = null,
    artResolved = false,
    canonicalLocation = folderPath,
    dateAdded = 0L,
    bitDepth = bitDepth,
    sampleRate = 44_100,
    dateModified = 0L,
    mimeType = mimeType,
    fileName = fileName,
)
