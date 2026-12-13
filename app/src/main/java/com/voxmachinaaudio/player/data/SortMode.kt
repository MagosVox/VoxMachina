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
 * Library sort modes.
 *
 * [RECENT]: sort by per-row recency witness — see [recencyWitness] with
 * [FallbackPolicy.DateAddedOnZero]. The enum name matches the displayed label
 * ("Recent"). String-persisted; legacy `"DATE_ADDED"` values are migrated
 * read-side in `PlaybackViewModel` via `migrateLegacySortName`.
 *
 * [OLDEST]: [RECENT]'s ascending twin (oldest first). Same recency witness and
 * same fallback; tracks with equal witnesses keep their incoming order.
 * String-persisted; no migration required.
 *
 * [ALBUM_ARTIST]: sort by the file's
 * `albumArtist` tag, falling back to `artist` when null or blank (via
 * [Song.effectiveAlbumArtist]). Groups compilation tracks under their shared
 * album-artist (e.g. "Various Artists") rather than scattering them by per-track
 * performer. String-persisted; no legacy migration required.
 *
 * [TRACK_NUMBER]: **folder-browser-only**,
 * mirrors [FILENAME]'s scope. Sorts by the embedded track/disc tag (disc→track→title),
 * independent of the on-disk file name — the only sort that reconstructs album sequence
 * for title-named-file / clean-tag folders. String-persisted; no legacy migration
 * required.
 */
enum class SortMode {
    TITLE,
    ARTIST,
    ALBUM,
    ALBUM_ARTIST,
    FOLDER,
    RECENT,
    OLDEST,
    FILENAME,
    TRACK_NUMBER,
}
