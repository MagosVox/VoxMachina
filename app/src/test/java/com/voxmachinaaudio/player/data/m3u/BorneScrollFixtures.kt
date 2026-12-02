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

package com.voxmachinaaudio.player.data.m3u

import com.voxmachinaaudio.player.data.PlaylistRepository.Playlist
import com.voxmachinaaudio.player.data.PlaylistRepository.PlaylistEntry
import com.voxmachinaaudio.player.data.db.LoudnessAnchorScanRow

/**
 * Shared test builders for the Rite of the Borne Scroll suites (G1). Plain builders only — no
 * assertions, no fakes with behavior — so every suite states its own fixture inline.
 */
internal fun anchorRow(
    id: Long,
    dir: String = "/storage/emulated/0/Music",
    name: String = "a.flac",
    title: String = "Title",
    artist: String = "Artist",
    durationMs: Long = 180_000L,
) = LoudnessAnchorScanRow(
    songId = id,
    title = title,
    artist = artist,
    durationMs = durationMs,
    bitDepth = 16,
    sampleRate = 44_100,
    mimeType = "audio/flac",
    fileSize = 1_000L,
    canonicalLocation = dir,
    fileName = name,
)

internal fun resolvedEntry(id: Long): PlaylistEntry = PlaylistEntry.Resolved(id)

internal fun ghostEntry(path: String, title: String? = null, artist: String? = null): PlaylistEntry =
    PlaylistEntry.Ghost(path, title, artist)

internal fun playlistOf(name: String, vararg entries: PlaylistEntry, id: String = "pl-$name") =
    Playlist(id = id, name = name, entries = entries.toList())
