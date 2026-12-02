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

package com.voxmachinaaudio.player.data.rediscovery

import com.voxmachinaaudio.player.data.rediscovery.rollups.AnchorAlbumDensityData
import com.voxmachinaaudio.player.data.rediscovery.rollups.FateRollupData
import com.voxmachinaaudio.player.data.rediscovery.rollups.RisingSongSignature
import com.voxmachinaaudio.player.data.rediscovery.vibe.VibeChunkSignature

/**
 * Immutable snapshot of all pre-computed rollup data for one materialization run.
 *
 * Invariant 8: the engine is deterministic from
 * (rules, library snapshot, sanctum snapshot, dayKey, chunk, surface).
 * All runtime state consumed by signals must arrive here — no direct DB access
 * during scoring.
 *
 * All fields match the shared rollup vocabulary exactly to prevent cascading-rename drift.
 */
public data class RediscoveryContext(
    /** ISO-8601 date string e.g. "2026-05-31". Derived via LocalDate at materialization start. */
    val dayKey: String,
    /** Active chunk at materialization time; null for daily-anchored runs. */
    val chunk: Chunk?,
    /** Pre-computed rollup aggregates from the daily precompute pass. */
    val rollups: Rollups,
)

/**
 * Container for all pre-computed rollup values consumed by signals.
 *
 * Fields are fully typed and populated by [RollupProvider].
 *
 * Rollup divisor numerical specs: every
 * top-N divisor is derived from the sanctum+library snapshot atomically at precompute
 * start and propagated here unchanged.
 *
 * Measurement window for ChunkSignatures: 14 days. This window balances recency (captures
 * current listening habits) with sample density (14 days ensures enough events per chunk
 * for statistically meaningful genre/bpm/key histograms even for weekly listeners).
 */
public data class Rollups(
    /**
     * Top 3 genres by wholeTrackCount(last30d) after canonical-set collapse.
     * Rotation seeded by (dayKey hash) mod 3 for the_genre_codex.
     *
     * Rotation guard: genres with
     * wholeTrackCount(last30d) < 50 are excluded from this list before indexing,
     * preventing the_genre_codex from hiding on rotation days for sparse-cohort users.
     */
    val topGenres30d: List<String>? = null,

    /**
     * Top 3 rising songs by wholeTrackCount(last7d)/max(wholeTrackCount(trailing28d),1) ratio,
     * expressed as [RisingSongSignature] records carrying the 4 overlap dimensions
     * (genre, keyCluster, tempoBand, composer) for use by AdjacencyOverlapSignal.
     */
    val risingFavorites: List<RisingSongSignature>? = null,

    /**
     * Threshold for PastPeakDensity denominator — 75th percentile of wholeTrackCount(all-time)
     * over songs the user has played at all.
     */
    val lapseAnchorThreshold: Int? = null,

    /**
     * Anchor album density rollup for from_same_shelf.
     *
     * Contains the top-10 anchor albums by anchor-track count, where an anchor track is
     * a song with wholeTrackCount(last30d) >= 5. Albums with fewer than 3 anchor tracks
     * are excluded.
     * [AnchorAlbumDensityData.topAnchorAlbumCount] is the divisor for AnchorReplayDensity signal.
     */
    val anchorAlbumDensity: AnchorAlbumDensityData? = null,

    /**
     * FateRollup — per-song fate-count and topFateCountInLibrary.
     *
     * Computed once per dayKey from the Sanctum spine at precompute time.
     * Card gates on topFateCountInLibrary >= 2 before scoring.
     */
    val fateRollup: FateRollupData? = null,

    /**
     * Top composer by wholeTrackCount(last30d) for by_the_same_hand.
     */
    val topComposer30d: String? = null,

    /**
     * Per-chunk vibe signatures computed from the Sanctum spine.
     * Key = Chunk. Measurement window: 14 days (see class KDoc).
     */
    val chunkSignatures: Map<Chunk, VibeChunkSignature>? = null,

    /**
     * Per-song list of days-since-now for whole_track events in the last 90 days.
     *
     * Key = songId; value = ordered list of integer "days since today" values (0 = today,
     * 1 = yesterday, ...). Drives RecencyWeightedReplaySignal, PastPeakDensitySignal,
     * LapseDuenessSignal, RecencyFreshnessSignal, UnderplayedBoostSignal, FateCountSignal.
     *
     * Songs with no plays in last 90 days are absent from this map (treated as empty list).
     */
    val recencyReplayIndex: Map<Long, List<Int>>? = null,

    /**
     * All-time whole-track count per song.
     *
     * Key = songId; value = count. Songs with no whole_track events are absent (treated as 0).
     * Drives UnderplayedBoostSignal, partition filters, and predicates.
     */
    val wholeTrackCountAllTime: Map<Long, Int>? = null,

    /**
     * Days since last whole_track event per song.
     *
     * Key = songId; value = integer days since last play. Int.MAX_VALUE = never played.
     * Missing entry is equivalent to Int.MAX_VALUE.
     * Drives LapseDuenessSignal, RecencyFreshnessSignal.
     */
    val daysSinceLastWholeTrack: Map<Long, Int>? = null,
)
