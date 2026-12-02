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

package com.voxmachinaaudio.player.data.rediscovery.rollups

/**
 * Typed projection data classes for Sanctum DAO rollup queries.
 *
 * These are pure data carriers for Room query result projections — NOT TypedParams subclasses.
 * They live in the rollups subpackage as typed projection types consumed by [RollupProvider].
 *
 * Note: TypedParams subclasses (LapseAnchorParams, RisingFavoritesParams, AnchorAlbumParams,
 * FateRollupParams) are declared in SignalParams.kt in the parent package because Kotlin
 * sealed interface subclasses must reside in the same package as the sealed declaration.
 */

/**
 * Per-song fate-count rollup produced by [RollupProvider].
 *
 * FateRollup is part of the daily precompute; per-song fate-counts
 * are computed once from the Sanctum spine and persisted here so signals avoid re-scanning
 * the events table during materialization (signals are pure, no I/O outside
 * RediscoveryContext).
 *
 * @param perSongFateCount Map from songId to fateCount (songs not present = 0 fateCount).
 * @param topFateCountInLibrary Maximum fateCount across all songs. Card gates on this >= 2
 *   before scoring.
 */
public data class FateRollupData(
    val perSongFateCount: Map<Long, Int>,
    val topFateCountInLibrary: Int,
)

/**
 * Per-album anchor-density rollup for from_same_shelf.
 *
 * Anchor track = wholeTrackCount(song, last30d) >= 5.
 * Top 10 anchor albums by anchor-track density; albums with fewer than 3 anchor tracks
 * are excluded.
 *
 * @param topAnchorAlbumCount The anchor-track count of the top album — divisor for AnchorReplayDensity signal.
 * @param anchorAlbumDensities Map from albumId to anchor-track count (only top-10 included).
 */
public data class AnchorAlbumDensityData(
    val topAnchorAlbumCount: Int,
    val anchorAlbumDensities: Map<Long, Int>,
)

/**
 * Signature of one rising song — used by AdjacencyOverlapSignal.
 *
 * Captures the 4 overlap dimensions declared in the signal spec:
 * (genre, keyCluster, tempoBand, composer). A null dimension is not counted as a match.
 *
 * tempoBand: BPM quantized to 20-BPM buckets (bucket = bpm / 20 * 20, integer division).
 * keyCluster: the KeyCluster the song's initialKey resolves to, or null if unmappable.
 */
public data class RisingSongSignature(
    val genre: String?,
    val keyCluster: com.voxmachinaaudio.player.data.rediscovery.vibe.KeyCluster?,
    val tempoBand: Int?,
    val composer: String?,
)
