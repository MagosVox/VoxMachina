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

import com.voxmachinaaudio.player.data.db.SongEntity

/**
 * A pure scoring function for one signal dimension.
 *
 * Signals are pure [0,1] functions — no I/O outside [RediscoveryContext].
 * Signals receive only [SongEntity] (engine type-bound to Rediscovery Augury).
 */
public fun interface RediscoverySignal {
    /**
     * Evaluate this signal for [song] in the given [ctx] with typed [params].
     *
     * Returns a value in [0.0, 1.0]. Must be pure — same inputs always produce the
     * same output. No network calls, no DB queries beyond
     * what is pre-computed into [RediscoveryContext].
     */
    public fun evaluate(song: SongEntity, ctx: RediscoveryContext, params: TypedParams): Double
}

/**
 * Stable identity keys for every signal in the Rediscovery Augury kit.
 *
 * Adding or removing entries here is a component-weight change and must be audited.
 */
public enum class RediscoverySignalId {
    /** VibeMatchScore: per-vibe weighted blend of (genre, bpm, key) axes. */
    VIBE_MATCH_SCORE,
    /** RecencyWeightedReplay: min(1.0, Σ exp(−daysSinceWholeTrack / 30)). */
    RECENCY_WEIGHTED_REPLAY,
    /** GenreMatchScore: 1.0 if song.genre matches rotated target genre. */
    GENRE_MATCH_SCORE,
    /** ComposerMatch: 1.0 if song.composer matches target composer. */
    COMPOSER_MATCH,
    /** AdjacencyOverlap: count of overlapping (genre, key-cluster, tempo-band, composer) dims ÷ 4. */
    ADJACENCY_OVERLAP,
    /** LapseDueness: 1 − exp(−daysSinceLastWholeTrack / 60). */
    LAPSE_DUENESS,
    /** PastPeakDensity: clamp(maxDensityPast30dWindow / lapseAnchorThreshold, 0, 1). */
    PAST_PEAK_DENSITY,
    /** AnchorReplayDensity: wholeTrackCount(albumId, last30d) / topAnchorAlbumCount. */
    ANCHOR_REPLAY_DENSITY,
    /** DeviceAttributedLapse: LapseDueness filtered to device-keyed whole_tracks. */
    DEVICE_ATTRIBUTED_LAPSE,
    /**
     * FateCount: min(1.0, songFateCount / max(2, topFateCountInLibrary)).
     *
     * The card-level gate ensures topFateCountInLibrary ≥ 2;
     * clamp is defense-in-depth for any future consumer.
     */
    FATE_COUNT,
    /** UnderplayedBoost: 1 / (1 + wholeTrackCount(song)). */
    UNDERPLAYED_BOOST,
    /** RecencyFreshness: 1 − exp(−daysSinceLastWholeTrack / 30); 1.0 if never played. */
    RECENCY_FRESHNESS,
}
