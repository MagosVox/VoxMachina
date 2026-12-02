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

package com.voxmachinaaudio.player.data.rediscovery.db

import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

/**
 * Persisted materialization snapshot for one shelf on one day.
 *
 * **Primary key and uniqueness design:**
 *
 * The entity uses a surrogate autoincrement PK + UNIQUE INDEX on (slug, dayKey, chunk)
 * rather than a composite PK. Two reasons:
 *
 *  1. Room's annotation processor disallows nullable columns in `@Entity(primaryKeys = [...])`
 *     (a Room limitation, not a SQLite one); composite PK is therefore unavailable when chunk
 *     must be nullable at the Kotlin level.
 *
 *  2. More critically: SQLite UNIQUE indices do NOT treat NULL as equal to NULL. Per the
 *     SQLite documentation (https://www.sqlite.org/lang_createindex.html): "For the purposes
 *     of unique indices, all NULL values are considered different from all other values,
 *     including other NULLs." A UNIQUE INDEX on (slug, dayKey, chunk) with nullable chunk
 *     would therefore permit multiple (slug, dayKey, NULL) rows, silently destroying the
 *     "one materialization per (slug, dayKey)" invariant for DAILY-refresh shelves.
 *
 * **Resolution — NOT NULL chunk with empty-string sentinel:**
 * [chunk] is declared NOT NULL. DAILY-refresh rows store `chunk = ""` (empty string).
 * CHUNK_TRANSITION rows store the chunk name (`"DAWN"`, `"MORNING"`, `"DAY"`, `"EVENING"`,
 * or `"LATE"` — matching [com.voxmachinaaudio.player.data.rediscovery.Chunk.name]).
 * The UNIQUE INDEX then correctly enforces one row per (slug, dayKey, sentinel-or-chunk-name).
 *
 * [songIds]: JSON array of Long songIds in render order.
 * [hidden]: 1 = shelf hidden (below floor or no matching vibe), 0 = visible.
 * [hiddenReason]: diagnostic string when hidden; null when visible.
 * [materializedAtMs]: epoch millis at materialization completion.
 * [wagerModeBySongId]: JSON map {songId: "A"|"B"} for the_forges_wager row only
 *   Null for all other slugs.
 * [firstRenderDayKey]: first dayKey on which this slug rendered non-hidden; gates the
 *   30-day single-variant teaching period.
 *
 * **Honest-context-snapshot columns (schema 27 + 28):**
 * These nullable columns are written at materialization time when rollup context is
 * available, and consumed at render time by [TemplateSubstitution] to resolve pool tokens.
 * The read path substitutes from the row — no rollup re-querying at render.
 *
 * Schema 27:
 * [matchedVibeSlug]: for chunk_vibe — the matched primary vibe's slug; for the_antiphon —
 *   the matched secondary vibe's slug. Null for all other slugs.
 * [composerForTitle]: for by_the_same_hand — [Rollups.topComposer30d] at materialization.
 *   Null for all other slugs.
 * [genreForTitle]: for the_genre_codex — the dayKey-rotated target genre string.
 *   Null for all other slugs.
 * [anchorAlbumCount]: for from_same_shelf — size of [Rollups.AnchorAlbumDensity.topAnchorAlbums]
 *   at materialization. Null for all other slugs.
 *
 * Schema 28:
 * [topFateCountAtMaterialization]: for the_fated — library-wide max fate-count. Null for
 *   all other slugs.
 * [topAnchorDensityAtMaterialization]: for from_same_shelf — anchor-track count of the
 *   densest anchor album. Null for all other slugs.
 * [composerPlays30d]: for by_the_same_hand — 30-day whole-track play count of the top
 *   composer. Null for all other slugs.
 * [longestLapseDaysAtMaterialization]: for lapsed_beloveds — days-since-last-whole-track
 *   for the top-scoring song. Null for all other slugs.
 * [genrePlays30d]: for the_genre_codex — 30-day play count of the rotated target genre
 *   (post-canonical-collapse). Null for all other slugs.
 */
@Entity(
    tableName = "shelf_materializations",
    indices = [
        Index(value = ["slug", "dayKey", "chunk"], unique = true),
    ],
)
public data class ShelfMaterializationEntity(
    @PrimaryKey(autoGenerate = true)
    val id: Long = 0,
    val slug: String,
    val dayKey: String,
    /** NOT NULL — empty string "" for DAILY-refresh rows; Chunk.name for CHUNK_TRANSITION rows. */
    val chunk: String,
    val songIds: String,
    val hidden: Int,
    val hiddenReason: String?,
    val materializedAtMs: Long,
    val wagerModeBySongId: String?,
    val firstRenderDayKey: String?,
    // All are nullable, with no DEFAULT NULL clause.
    /** Matched vibe slug for chunk_vibe (primary) or the_antiphon (secondary). Null for all other slugs. */
    val matchedVibeSlug: String? = null,
    /** Top composer by 30d whole_track count for by_the_same_hand. Null for all other slugs. */
    val composerForTitle: String? = null,
    /** Rotated target genre for the_genre_codex. Null for all other slugs. */
    val genreForTitle: String? = null,
    /** Anchor album count for from_same_shelf subtitle. Null for all other slugs. */
    val anchorAlbumCount: Int? = null,
    /** Library-wide max fate-count for the_fated. Null for all other slugs. */
    val topFateCountAtMaterialization: Int? = null,
    /** Densest-anchor-album track count for from_same_shelf. Null for all other slugs. */
    val topAnchorDensityAtMaterialization: Int? = null,
    /** 30d play count of the top composer for by_the_same_hand. Null for all other slugs. */
    val composerPlays30d: Int? = null,
    /** Days-since-last-whole-track for the top-scoring lapsed_beloveds song. Null for all other slugs. */
    val longestLapseDaysAtMaterialization: Int? = null,
    /** 30d play count of the rotated target genre for the_genre_codex, post-canonical-collapse. Null for all other slugs. */
    val genrePlays30d: Int? = null,
)
