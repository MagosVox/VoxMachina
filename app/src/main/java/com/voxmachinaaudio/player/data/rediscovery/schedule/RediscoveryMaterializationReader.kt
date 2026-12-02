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

package com.voxmachinaaudio.player.data.rediscovery.schedule

import com.voxmachinaaudio.player.data.rediscovery.db.RediscoveryDao
import com.voxmachinaaudio.player.data.rediscovery.db.ShelfMaterializationEntity
import org.json.JSONArray
import org.json.JSONObject
import java.time.LocalDate

/**
 * Read-side accessor for shelf materialization rows with stale-yesterday-while-recomputing
 * policy.
 *
 * When today's materialization for a slug is not yet present (precompute still running),
 * falls back to yesterday's row and returns it as [MaterializationResult.Stale]. Staleness
 * is signaled by the sealed subtype identity itself — there is no `staleFlag` field
 * (see [MaterializationResult.kt]). When precompute completes, the row is replaced atomically (via
 * [RediscoveryDao.upsertMaterialization]); the next read will return [MaterializationResult.Fresh].
 *
 * **No partial render across stale/fresh boundary:** the caller must
 * either use today's row or yesterday's row; mixing is not permitted. This reader returns
 * a sealed result per slug — the UI layer renders all returned results uniformly.
 *
 * **Chunk sentinel discipline:** DAILY-refresh rows carry `chunk = ""`
 * (empty string sentinel). CHUNK_TRANSITION rows carry the [Chunk.name] string. Callers
 * must pass the correct chunk argument per the shelf's [Refresh] cadence.
 */
public class RediscoveryMaterializationReader(
    private val rediscoveryDao: RediscoveryDao,
) {

    /**
     * Read the best available materialization for [slug] on [today] with [chunk].
     *
     * Priority:
     *  1. Today's non-hidden row → [MaterializationResult.Fresh] (hidden = false).
     *  2. Today's hidden row → [MaterializationResult.Fresh] (hidden = true).
     *  3. Yesterday's NON-HIDDEN row → [MaterializationResult.Stale]. Hidden yesterday rows
     *     do not surface as stale — they fall through to Absent.
     *  4. Neither → [MaterializationResult.Absent].
     *
     * [chunk]: pass `""` (empty string) for DAILY-refresh shelves;
     *          pass the [Chunk.name] for CHUNK_TRANSITION shelves.
     */
    public suspend fun readMaterialization(
        slug: String,
        today: LocalDate,
        chunk: String,
    ): MaterializationResult {
        val todayKey = today.toString()
        val todayRow = rediscoveryDao.getMaterialization(slug, todayKey, chunk)

        if (todayRow != null) {
            return MaterializationResult.Fresh(
                slug = slug,
                dayKey = todayKey,
                chunk = chunk,
                songIds = decodeSongIds(todayRow.songIds),
                hidden = todayRow.hidden != 0,
                hiddenReason = todayRow.hiddenReason,
                wagerModeBySongId = decodeWagerModes(todayRow.wagerModeBySongId),
                firstRenderDayKey = todayRow.firstRenderDayKey,
                // Schema-27 honest-context-snapshot fields.
                matchedVibeSlug = todayRow.matchedVibeSlug,
                composerForTitle = todayRow.composerForTitle,
                genreForTitle = todayRow.genreForTitle,
                anchorAlbumCount = todayRow.anchorAlbumCount,
                // Schema-28 honest-context-snapshot fields.
                topFateCount = todayRow.topFateCountAtMaterialization,
                topAnchorDensity = todayRow.topAnchorDensityAtMaterialization,
                composerPlays30d = todayRow.composerPlays30d,
                longestLapseDays = todayRow.longestLapseDaysAtMaterialization,
                genrePlays30d = todayRow.genrePlays30d,
            )
        }

        // Today's row absent — fall back to yesterday (stale-yesterday policy).
        val yesterdayKey = today.minusDays(1).toString()
        val yesterdayRow = rediscoveryDao.getMaterialization(slug, yesterdayKey, chunk)

        if (yesterdayRow != null && yesterdayRow.hidden == 0) {
            return MaterializationResult.Stale(
                slug = slug,
                staleDayKey = yesterdayKey,
                chunk = chunk,
                songIds = decodeSongIds(yesterdayRow.songIds),
                wagerModeBySongId = decodeWagerModes(yesterdayRow.wagerModeBySongId),
                // Schema-27 honest-context-snapshot fields — propagated from stale row.
                matchedVibeSlug = yesterdayRow.matchedVibeSlug,
                composerForTitle = yesterdayRow.composerForTitle,
                genreForTitle = yesterdayRow.genreForTitle,
                anchorAlbumCount = yesterdayRow.anchorAlbumCount,
                // Schema-28 honest-context-snapshot fields — propagated from stale row.
                topFateCount = yesterdayRow.topFateCountAtMaterialization,
                topAnchorDensity = yesterdayRow.topAnchorDensityAtMaterialization,
                composerPlays30d = yesterdayRow.composerPlays30d,
                longestLapseDays = yesterdayRow.longestLapseDaysAtMaterialization,
                genrePlays30d = yesterdayRow.genrePlays30d,
                // Propagate firstRenderDayKey so the
                // teaching-period gate evaluates from row truth rather than the
                // prior null default (which landed in the teaching-period branch by
                // coincidence-of-numbers between stale-row age and the 30-day gate).
                firstRenderDayKey = yesterdayRow.firstRenderDayKey,
            )
        }

        return MaterializationResult.Absent(slug = slug)
    }

    /**
     * Read all available materializations for [today], returning one result per slug.
     *
     * Applies the same stale-yesterday fallback policy as [readMaterialization] per slug.
     * Useful for bulk UI population.
     */
    public suspend fun readAllMaterializations(
        today: LocalDate,
        slugsWithChunks: List<Pair<String, String>>,
    ): List<MaterializationResult> =
        slugsWithChunks.map { (slug, chunk) -> readMaterialization(slug, today, chunk) }


    private fun decodeSongIds(json: String): List<Long> = runCatching {
        val arr = JSONArray(json)
        (0 until arr.length()).map { arr.getLong(it) }
    }.getOrDefault(emptyList())

    private fun decodeWagerModes(json: String?): Map<String, String>? {
        json ?: return null
        return runCatching {
            val obj = JSONObject(json)
            obj.keys().asSequence().associateWith { obj.getString(it) }
        }.getOrNull()
    }
}
