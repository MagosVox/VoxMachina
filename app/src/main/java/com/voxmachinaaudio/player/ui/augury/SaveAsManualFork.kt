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

package com.voxmachinaaudio.player.ui.augury

import com.voxmachinaaudio.player.data.PlaylistRepository
import kotlinx.coroutines.flow.first

/**
 * Save-as-manual fork implementation for Augury cards.
 *
 * Freezes the current card materialization into [PlaylistRepository] as a manual playlist.
 * The forked title includes a date-stamp suffix to ensure uniqueness across days and
 * avoid the silent-rejection bug at [PlaylistRepository.createPlaylist] line 85 when
 * the same card is forked on different days.
 *
 * **Title fork format:**
 *   `"{cardTitle} · {YYYY-MM-DD}"`
 *
 * Examples:
 *   - "The Fated · 2026-05-31"
 *   - "By the Same Hand: Ralph Vaughan Williams · 2026-05-31"
 *   - "The Krautrock Codex · 2026-05-31"
 *   - "Late Night Lo-Fi · 2026-05-31"
 *
 * **Subtitle NOT persisted:** the subtitle is contextual framing that belongs
 * to the Augury surface; it is not meaningful outside the daily-rotation context.
 *
 * **Same-day collision:** if the user forks the same card twice on
 * the same day, the second fork attempts to create a playlist with an identical name.
 * [PlaylistRepository.createPlaylist] silently rejects the second attempt (line 85:
 * `if (current.any { it.name == name }) return@edit`). This is the declared behavior —
 * the date-stamp ensures uniqueness across days; same-day duplicates are a no-op.
 * The caller should show a Toast or no-op gracefully; this function returns a sealed
 * [SaveForkResult] to allow the caller to distinguish the two outcomes.
 *
 * **Sanctum-inviolate:** this function writes to [PlaylistRepository] (DataStore-backed),
 * not to the Sanctum event spine. No Sanctum mutations are performed here.
 */
public object SaveAsManualFork {

    /**
     * Builds the forked playlist title from [cardTitle] and [dayKey].
     *
     * The template interpolation (e.g. composer name, genre name in the card title) must
     * already be resolved in [cardTitle] before calling this function. The date-stamp
     * suffix `" · {YYYY-MM-DD}"` is appended to whatever title is provided.
     *
     * Exposed as a pure function for unit-testing.
     */
    public fun buildForkedTitle(cardTitle: String, dayKey: String): String =
        "$cardTitle · $dayKey"

    /**
     * Executes the fork: builds the title and calls [PlaylistRepository.createPlaylist].
     *
     * Returns [SaveForkResult.Created] if the playlist was created, or
     * [SaveForkResult.AlreadyExists] if a playlist with the same name already exists
     * (same card forked on the same day — the date-stamp makes same-day duplicates
     * the only collision vector).
     *
     * @param repository The playlist repository.
     * @param cardTitle The resolved display title of the card (template variables substituted).
     * @param dayKey The ISO-8601 dayKey of the materialization (e.g. "2026-05-31").
     * @param songIds Ordered list of song IDs to snapshot into the new playlist.
     */
    public suspend fun fork(
        repository: PlaylistRepository,
        cardTitle: String,
        dayKey: String,
        songIds: List<Long>,
    ): SaveForkResult {
        val forkedTitle = buildForkedTitle(cardTitle, dayKey)

        // Read current playlists to check for collision.
        // PlaylistRepository.createPlaylist silently rejects duplicates, so we
        // pre-check to return a meaningful result to the caller.
        val current = repository.playlists.first()
        if (current.any { playlist -> playlist.name == forkedTitle }) {
            return SaveForkResult.AlreadyExists(forkedTitle)
        }

        repository.createPlaylist(forkedTitle)

        // Add songs to the newly-created playlist.
        val created = repository.playlists.first()
            .firstOrNull { playlist -> playlist.name == forkedTitle }
            ?: return SaveForkResult.AlreadyExists(forkedTitle) // defensive

        repository.addSongs(created.id, songIds)
        return SaveForkResult.Created(forkedTitle)
    }
}

/** Result of a [SaveAsManualFork.fork] operation. */
public sealed interface SaveForkResult {
    /** Playlist was created successfully. */
    public data class Created(val name: String) : SaveForkResult

    /**
     * A playlist with this name already exists (same card forked on the same day).
     * Caller should no-op gracefully or show a brief Toast.
     */
    public data class AlreadyExists(val name: String) : SaveForkResult
}
