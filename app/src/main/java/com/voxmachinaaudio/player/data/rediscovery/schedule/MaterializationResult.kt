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

import java.time.LocalDate

/**
 * Result type returned by [RediscoveryDailyPrecompute.precompute] and
 * [RediscoveryChunkMaterialize.materializeChunk].
 *
 * The caller (WorkManager worker or cold-launch handler) maps this to
 * [androidx.work.ListenableWorker.Result.success] / [.retry] / [.failure].
 *
 * Determinism: all fields in this result are derived
 * from the inputs supplied to the orchestrator. No clocks are read inside
 * the orchestrators after their initial parameters are established.
 */
public sealed interface PrecomputeOutcome {

    /**
     * All shelves were processed. [materializedCount] non-hidden shelves were
     * written; [hiddenCount] shelves were hidden below their floor.
     */
    public data class Success(
        val dayKey: String,
        val materializedCount: Int,
        val hiddenCount: Int,
        val durationMs: Long,
    ) : PrecomputeOutcome

    /**
     * Orchestrator completed with a non-fatal exception (e.g. transient DB error).
     * WorkManager should retry with exponential backoff.
     */
    public data class Retry(val cause: Throwable) : PrecomputeOutcome

    /**
     * Orchestrator failed with an unrecoverable error. WorkManager should not retry.
     */
    public data class Failure(val cause: Throwable) : PrecomputeOutcome
}

/**
 * Result of [RediscoveryMaterializationReader.readMaterialization].
 *
 * Carries either today's fresh materialization or yesterday's stale snapshot
 * per the stale-yesterday-while-recomputing policy.
 */
public sealed interface MaterializationResult {

    /**
     * Today's snapshot (hidden or non-hidden).
     *
     * [songIds]: ordered list of song IDs in render order.
     * [hidden]: true if the shelf was hidden below its floor.
     * [hiddenReason]: non-null when [hidden] = true.
     * [wagerModeBySongId]: non-null only for the_forges_wager rows.
     * [firstRenderDayKey]: first dayKey on which this slug rendered non-hidden;
     *   gates 30-day teaching period.
     * Schema-27 honest-context-snapshot fields:
     * [matchedVibeSlug]: matched vibe slug for chunk_vibe / the_antiphon; null elsewhere.
     * [composerForTitle]: top composer for by_the_same_hand; null elsewhere.
     * [genreForTitle]: rotated genre for the_genre_codex; null elsewhere.
     * [anchorAlbumCount]: anchor album count for from_same_shelf; null elsewhere.
     *
     * Schema-28 honest-context-snapshot fields:
     * [topFateCount]: library-wide max fate-count for the_fated; null elsewhere.
     * [topAnchorDensity]: densest-album anchor track count for from_same_shelf; null elsewhere.
     * [composerPlays30d]: 30d play count of top composer for by_the_same_hand; null elsewhere.
     * [longestLapseDays]: top-song days-since-last-whole-track for lapsed_beloveds; null elsewhere.
     * [genrePlays30d]: 30d play count of rotated target genre for the_genre_codex; null elsewhere.
     */
    public data class Fresh(
        val slug: String,
        val dayKey: String,
        val chunk: String,
        val songIds: List<Long>,
        val hidden: Boolean,
        val hiddenReason: String?,
        val wagerModeBySongId: Map<String, String>?,
        val firstRenderDayKey: String?,
        val matchedVibeSlug: String? = null,
        val composerForTitle: String? = null,
        val genreForTitle: String? = null,
        val anchorAlbumCount: Int? = null,
        val topFateCount: Int? = null,
        val topAnchorDensity: Int? = null,
        val composerPlays30d: Int? = null,
        val longestLapseDays: Int? = null,
        val genrePlays30d: Int? = null,
    ) : MaterializationResult

    /**
     * Yesterday's non-hidden snapshot. The sealed type identity ITSELF signals staleness —
     * there is no `staleFlag` field. Callers use `is MaterializationResult.Stale` to detect.
     *
     * Today's precompute was not yet available. When precompute completes the row is
     * replaced atomically and a [Fresh] result will be available on the next read
     * (stale-yesterday-while-recomputing).
     *
     * The honest-context-snapshot fields are propagated from the stale row so that
     * template substitution is available for stale cards.
     */
    public data class Stale(
        val slug: String,
        val staleDayKey: String,
        val chunk: String,
        val songIds: List<Long>,
        val wagerModeBySongId: Map<String, String>?,
        val matchedVibeSlug: String? = null,
        val composerForTitle: String? = null,
        val genreForTitle: String? = null,
        val anchorAlbumCount: Int? = null,
        val topFateCount: Int? = null,
        val topAnchorDensity: Int? = null,
        val composerPlays30d: Int? = null,
        val longestLapseDays: Int? = null,
        val genrePlays30d: Int? = null,
        // Propagated from the stale row so the explanation resolver's teaching-period gate evaluates from
        // the row's own first-render timestamp rather than defaulting to "teaching
        // period assumed active." Stale rows are ≤ 1 day old and the teaching gate is 30 days,
        // so "show variant 0" always lands within the teaching window. Any
        // reduction of [com.voxmachinaaudio.player.ui.augury.AUGURY_TEACHING_PERIOD_DAYS]
        // below ~1 day would silently break rotation on stale rows without this field.
        val firstRenderDayKey: String? = null,
    ) : MaterializationResult

    /** No materialization exists for today OR yesterday. Honest absence. */
    public data class Absent(val slug: String) : MaterializationResult
}
