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

import com.voxmachinaaudio.player.data.db.SongEntity
import com.voxmachinaaudio.player.data.db.sanctum.AlbumCountPair
import com.voxmachinaaudio.player.data.db.sanctum.FateScanRow
import com.voxmachinaaudio.player.data.db.sanctum.SongCountPair
import com.voxmachinaaudio.player.data.db.sanctum.SongHourPair
import com.voxmachinaaudio.player.data.db.sanctum.SongTimestampPair
import com.voxmachinaaudio.player.data.rediscovery.Chunk
import com.voxmachinaaudio.player.data.rediscovery.Rollups
import com.voxmachinaaudio.player.data.rediscovery.vibe.CanonicalGenreFallback
import com.voxmachinaaudio.player.data.rediscovery.vibe.GenreCount
import com.voxmachinaaudio.player.data.rediscovery.vibe.KeyCluster
import com.voxmachinaaudio.player.data.rediscovery.vibe.VibeChunkSignature
import kotlin.math.sqrt

/**
 * Pure computation functions for building [Rollups] from raw DAO query results.
 *
 * All functions are pure — they receive raw DAO projections and library snapshots and return
 * typed rollup values. No I/O, no DB access. The production caller (WorkManager)
 * executes the DAO queries and feeds results here.
 *
 * Rollup divisor numerical specs:
 *  - [lapseAnchorThreshold]: 75th percentile of wholeTrackCountAllTime over played songs
 *  - [topFateCountInLibrary]: max fateCount across all songs (FateRollupData.topFateCountInLibrary)
 *  - [topAnchorAlbumCount]: anchor-track count of the densest anchor album
 *  - [topGenres30d]: top 3 genres with >= 50 plays (genre-rotation guard)
 *  - [risingFavorites]: top 3 by last7d / max(trailing28d, 1) ratio
 *  - [topComposer30d]: top composer by wholeTrackCount(last30d)
 *
 * ChunkSignature measurement window: 14 days (see [RediscoveryContext.Rollups] KDoc).
 */
public object RollupProvider {

    /**
     * Build [Rollups.wholeTrackCountAllTime] from all-time counts.
     */
    public fun buildWholeTrackCountAllTime(counts: List<SongCountPair>): Map<Long, Int> =
        counts.associate { it.songId to it.cnt }

    /**
     * Build [Rollups.daysSinceLastWholeTrack] from the per-song most-recent timestamp.
     *
     * [nowMs] is the epoch-millis at precompute start (injected for determinism).
     * [perSongLastTs] maps songId to the last whole_track startTs from the DAO.
     * Songs not present in the map are absent from the result (callers treat as Int.MAX_VALUE).
     */
    public fun buildDaysSinceLastWholeTrack(
        perSongLastTs: Map<Long, Long>,
        nowMs: Long,
    ): Map<Long, Int> = perSongLastTs.mapValues { (_, lastTs) ->
        ((nowMs - lastTs) / MS_PER_DAY).toInt().coerceAtLeast(0)
    }

    /**
     * Build [Rollups.recencyReplayIndex] from timestamped whole_track events in the last 90 days.
     *
     * [rows] is ordered by songId, startTs from the DAO query. Each entry maps songId to
     * a list of "days since now" integers (rounded down).
     * [nowMs] injected for determinism.
     */
    public fun buildRecencyReplayIndex(
        rows: List<SongTimestampPair>,
        nowMs: Long,
    ): Map<Long, List<Int>> {
        val result = mutableMapOf<Long, MutableList<Int>>()
        for (row in rows) {
            val daysSince = ((nowMs - row.startTs) / MS_PER_DAY).toInt().coerceAtLeast(0)
            result.getOrPut(row.songId) { mutableListOf() }.add(daysSince)
        }
        return result
    }

    /**
     * Build [Rollups.lapseAnchorThreshold] — 75th percentile of all-time play counts
     * over songs the user has played at all.
     *
     * Returns 1 if the played cohort is empty (safe divisor).
     */
    public fun buildLapseAnchorThreshold(allTimeCounts: Map<Long, Int>): Int {
        val counts = allTimeCounts.values.filter { it > 0 }.sorted()
        if (counts.isEmpty()) return 1
        val p75Index = ((counts.size - 1) * 0.75).toInt()
        return maxOf(1, counts[p75Index])
    }

    /**
     * Build [Rollups.topGenres30d] — top 3 genres by wholeTrackCount(last30d) after
     * canonical-set collapse, gated on >= 50 plays
     * to avoid the_genre_codex hiding on rotation days for sparse-cohort users.
     *
     * [countsLast30d] is the per-song count for the last 30 days.
     * [songById] is the library snapshot for genre lookup.
     */
    public fun buildTopGenres30d(
        countsLast30d: List<SongCountPair>,
        songById: Map<Long, SongEntity>,
    ): List<String> {
        val genreCounts = mutableMapOf<String, Int>()
        for (pair in countsLast30d) {
            val genre = songById[pair.songId]?.genre ?: continue
            val canonical = CanonicalGenreFallback.resolveForMatching(genre)
            genreCounts[canonical] = (genreCounts[canonical] ?: 0) + pair.cnt
        }
        // Stable tiebreak by genre string ASC to ensure
        // deterministic output when multiple genres have equal play counts.
        return genreCounts.entries
            .filter { (_, cnt) -> cnt >= GENRE_ROTATION_MIN_PLAYS }
            .sortedWith(compareByDescending<Map.Entry<String, Int>> { it.value }.thenBy { it.key })
            .take(TOP_GENRES_COUNT)
            .map { (genre, _) -> genre }
    }

    /**
     * Build [Rollups.topComposer30d] — top composer by wholeTrackCount(last30d).
     *
     * [countsLast30d] is the per-song count for the last 30 days.
     * [songById] is the library snapshot for composer lookup.
     */
    public fun buildTopComposer30d(
        countsLast30d: List<SongCountPair>,
        songById: Map<Long, SongEntity>,
    ): String? {
        val composerCounts = mutableMapOf<String, Int>()
        for (pair in countsLast30d) {
            val composer = songById[pair.songId]?.composer ?: continue
            composerCounts[composer] = (composerCounts[composer] ?: 0) + pair.cnt
        }
        // Stable tiebreak by composer ASC for determinism.
        return composerCounts.entries
            .sortedWith(compareByDescending<Map.Entry<String, Int>> { it.value }.thenBy { it.key })
            .firstOrNull()?.key
    }

    /**
     * Top composer and their 30d whole-track count
     * (token `{ComposerPlays30d}`).
     *
     * Sibling to [buildTopComposer30d]; same aggregation + tiebreak; returns both name and count
     * for materialization-time snapshot. Additive — no caller churn on the original accessor.
     */
    public fun buildTopComposerWithPlayCount30d(
        countsLast30d: List<SongCountPair>,
        songById: Map<Long, SongEntity>,
    ): Pair<String, Int>? {
        val composerCounts = mutableMapOf<String, Int>()
        for (pair in countsLast30d) {
            val composer = songById[pair.songId]?.composer ?: continue
            composerCounts[composer] = (composerCounts[composer] ?: 0) + pair.cnt
        }
        return composerCounts.entries
            .sortedWith(compareByDescending<Map.Entry<String, Int>> { it.value }.thenBy { it.key })
            .firstOrNull()
            ?.let { it.key to it.value }
    }

    /**
     * Top-3 genre 30d play counts, post-canonical-collapse
     * (token `{GenrePlays30d}`).
     *
     * Canonical-collapse symmetry: applies
     * [CanonicalGenreFallback.resolveForMatching] BEFORE counting, matching the collapse semantics
     * of [buildTopGenres30d] (line 120). The rotated target genre key snapshotted by the
     * materializer is the canonical form; asymmetric collapse here would null-lookup and
     * degrade the card.
     *
     * Same `GENRE_ROTATION_MIN_PLAYS` floor + same top-3 cap + same tiebreak as
     * [buildTopGenres30d]. Returns canonical-genre → 30d play count map.
     */
    public fun buildTopGenrePlayCounts30d(
        countsLast30d: List<SongCountPair>,
        songById: Map<Long, SongEntity>,
    ): Map<String, Int> {
        val genreCounts = mutableMapOf<String, Int>()
        for (pair in countsLast30d) {
            val genre = songById[pair.songId]?.genre ?: continue
            val canonical = CanonicalGenreFallback.resolveForMatching(genre)
            genreCounts[canonical] = (genreCounts[canonical] ?: 0) + pair.cnt
        }
        return genreCounts.entries
            .filter { (_, cnt) -> cnt >= GENRE_ROTATION_MIN_PLAYS }
            .sortedWith(compareByDescending<Map.Entry<String, Int>> { it.value }.thenBy { it.key })
            .take(TOP_GENRES_COUNT)
            .associate { (genre, cnt) -> genre to cnt }
    }

    /**
     * Build [Rollups.risingFavorites] — top 3 songs by wholeTrackCount(last7d) /
     * max(wholeTrackCount(trailing28d), 1) ratio, expressed as [RisingSongSignature].
     *
     * [countsLast7d] and [countsTrailing28d] are per-song counts from the DAO.
     * [songById] is the library snapshot for genre/bpm/key/composer lookup.
     */
    public fun buildRisingFavorites(
        countsLast7d: List<SongCountPair>,
        countsTrailing28d: List<SongCountPair>,
        songById: Map<Long, SongEntity>,
    ): List<RisingSongSignature> {
        val trailing28dMap = countsTrailing28d.associate { it.songId to it.cnt }
        return countsLast7d
            .map { pair ->
                val trailing = maxOf(trailing28dMap[pair.songId] ?: 0, 1)
                pair.songId to (pair.cnt.toDouble() / trailing)
            }
            // Stable tiebreak by songId ASC for determinism.
            .sortedWith(compareByDescending<Pair<Long, Double>> { it.second }.thenBy { it.first })
            .take(RISING_FAVORITES_COUNT)
            .mapNotNull { (songId, _) ->
                val song = songById[songId] ?: return@mapNotNull null
                RisingSongSignature(
                    genre = song.genre,
                    keyCluster = song.initialKey?.let { key ->
                        val camelot = KeyCluster.toCamelotPosition(key) ?: return@let null
                        KeyCluster.all.firstOrNull { cluster -> camelot in cluster.camelotPositions }
                    },
                    tempoBand = song.bpm?.let { (it / 20) * 20 },
                    composer = song.composer,
                )
            }
    }

    /**
     * Build [Rollups.anchorAlbumDensity] — top-10 anchor albums by anchor-track density.
     *
     * Anchor track = wholeTrackCount(song, last30d) >= 5.
     * Albums with fewer than 3 anchor tracks are excluded.
     *
     * [countsLast30d] is the per-song 30-day count. [songById] for albumId lookup.
     */
    public fun buildAnchorAlbumDensity(
        countsLast30d: List<SongCountPair>,
        songById: Map<Long, SongEntity>,
    ): AnchorAlbumDensityData {
        val albumAnchorCounts = mutableMapOf<Long, Int>()
        for (pair in countsLast30d) {
            if (pair.cnt < ANCHOR_TRACK_MIN_PLAYS) continue
            val albumId = songById[pair.songId]?.albumId ?: continue
            albumAnchorCounts[albumId] = (albumAnchorCounts[albumId] ?: 0) + 1
        }

        // Stable tiebreak by albumId ASC for determinism.
        val top10 = albumAnchorCounts.entries
            .filter { (_, cnt) -> cnt >= ANCHOR_ALBUM_MIN_TRACKS }
            .sortedWith(compareByDescending<Map.Entry<Long, Int>> { it.value }.thenBy { it.key })
            .take(ANCHOR_ALBUM_TOP_N)
            .associate { (albumId, cnt) -> albumId to cnt }

        val topCount = top10.values.maxOrNull() ?: 0
        return AnchorAlbumDensityData(
            topAnchorAlbumCount = maxOf(1, topCount),
            anchorAlbumDensities = top10,
        )
    }

    /**
     * Build [Rollups.fateRollup] — per-song fate-count and topFateCountInLibrary.
     *
     * A "fate" event for song X is a whole_track for X whose 2 immediately-preceding events
     * (in temporal order) are session_start rows WITHOUT matching whole_track rows.
     *
     * [rows] is the result of sessionEventsForFateScan — all session-axis rows.
     * Defense-in-depth: rows are sorted internally by startTs ASC; caller need not pre-order.
     */
    public fun buildFateRollup(rows: List<FateScanRow>): FateRollupData {
        if (rows.isEmpty()) return FateRollupData(emptyMap(), 0)

        // Defense-in-depth: sort internally regardless of caller ordering.
        val sortedRows = rows.sortedBy { it.startTs }

        val fateCountBySong = mutableMapOf<Long, Int>()
        val recentWindow = ArrayDeque<FateScanRow>(FATE_WINDOW_SIZE)

        for (row in sortedRows) {
            if (row.axis == AXIS_SESSION && row.value == VALUE_WHOLE_TRACK && row.songId != null) {
                if (recentWindow.size >= FATE_PRECEDING_COUNT) {
                    // Direct index reads instead of takeLast()
                    // to avoid per-event List allocation. The deque contains at most FATE_WINDOW_SIZE
                    // entries; reads are O(1).
                    val size = recentWindow.size
                    val allSkips = (size - FATE_PRECEDING_COUNT until size).all { idx ->
                        val prev = recentWindow[idx]
                        prev.axis == AXIS_SESSION && prev.value == VALUE_SESSION_START
                    }
                    if (allSkips) {
                        fateCountBySong[row.songId] = (fateCountBySong[row.songId] ?: 0) + 1
                    }
                }
            }
            if (recentWindow.size >= FATE_WINDOW_SIZE) recentWindow.removeFirst()
            recentWindow.addLast(row)
        }

        val topCount = fateCountBySong.values.maxOrNull() ?: 0
        return FateRollupData(
            perSongFateCount = fateCountBySong,
            topFateCountInLibrary = topCount,
        )
    }

    /**
     * Build [Rollups.chunkSignatures] from whole_track event (songId, localHour) pairs.
     *
     * [rows] is from chunkSignatureSourceSince (last 14 days per measurement window spec).
     * [songById] provides the tag fields (genre, bpm, initialKey) for each song.
     *
     * Chunk boundaries: DAWN 5–9, MORNING 9–12, DAY 12–18, EVENING 18–21, LATE 21–05.
     */
    public fun buildChunkSignatures(
        rows: List<SongHourPair>,
        songById: Map<Long, SongEntity>,
    ): Map<Chunk, VibeChunkSignature> {
        val chunkGenres = mutableMapOf<Chunk, MutableMap<String, Int>>()
        val chunkBpms = mutableMapOf<Chunk, MutableList<Int>>()
        val chunkKeys = mutableMapOf<Chunk, MutableMap<String, Int>>()
        val chunkCounts = mutableMapOf<Chunk, Int>()

        for (row in rows) {
            val song = songById[row.songId] ?: continue
            val chunk = hourToChunk(row.localHour)
            chunkCounts[chunk] = (chunkCounts[chunk] ?: 0) + 1

            song.genre?.let { genre ->
                chunkGenres.getOrPut(chunk) { mutableMapOf() }.also { map ->
                    map[genre] = (map[genre] ?: 0) + 1
                }
            }
            song.bpm?.let { bpm ->
                chunkBpms.getOrPut(chunk) { mutableListOf() }.add(bpm)
            }
            song.initialKey?.let { key ->
                val camelot = KeyCluster.toCamelotPosition(key) ?: return@let
                chunkKeys.getOrPut(chunk) { mutableMapOf() }.also { map ->
                    map[camelot] = (map[camelot] ?: 0) + 1
                }
            }
        }

        return Chunk.values().associate { chunk ->
            val totalCount = chunkCounts[chunk] ?: 0
            val genreMap = chunkGenres[chunk]
            val bpmList = chunkBpms[chunk]
            val keyMap = chunkKeys[chunk]

            // Stable tiebreak by genre key ASC mirrors
            // the pattern used at buildTopGenres30d (lines 125-129), ensuring deterministic output
            // when multiple genres share an equal count within a chunk signature.
            val topGenres = genreMap
                ?.entries
                ?.sortedWith(compareByDescending<Map.Entry<String, Int>> { it.value }.thenBy { it.key })
                ?.map { GenreCount(it.key, it.value) }

            val bpmCentroid = bpmList
                ?.takeIf { it.isNotEmpty() }
                ?.average()

            val bpmSpread = bpmList
                ?.takeIf { it.size >= 2 }
                ?.let { list ->
                    val mean = list.average()
                    val variance = list.sumOf { (it - mean) * (it - mean) } / list.size
                    sqrt(variance)
                }

            chunk to VibeChunkSignature(
                chunk = chunk,
                topGenres = topGenres,
                bpmCentroid = bpmCentroid,
                bpmSpread = bpmSpread,
                keyCounts = keyMap,
                totalTrackCount = totalCount,
            )
        }
    }

    /** Maps localHour to the containing [Chunk]. */
    public fun hourToChunk(hour: Int): Chunk = when (hour) {
        in 5..8 -> Chunk.DAWN
        in 9..11 -> Chunk.MORNING
        in 12..17 -> Chunk.DAY
        in 18..20 -> Chunk.EVENING
        else -> Chunk.LATE
    }


    private const val MS_PER_DAY: Long = 86_400_000L

    /**
     * Genre rotation minimum plays gate.
     * Genres with fewer than 50 plays in last 30d are excluded from TopGenres30d rotation.
     */
    private const val GENRE_ROTATION_MIN_PLAYS: Int = 50

    private const val TOP_GENRES_COUNT: Int = 3
    private const val RISING_FAVORITES_COUNT: Int = 3

    /**
     * Anchor track minimum plays in last30d ("wholeTrackCount(song, last30d) >= 5").
     */
    private const val ANCHOR_TRACK_MIN_PLAYS: Int = 5

    /**
     * Anchor album minimum anchor-track count (density floor).
     * Albums with fewer than 3 anchor tracks are excluded even if in computed top-10.
     */
    private const val ANCHOR_ALBUM_MIN_TRACKS: Int = 3

    private const val ANCHOR_ALBUM_TOP_N: Int = 10

    /**
     * Number of preceding events examined for fate detection (2-skip).
     */
    private const val FATE_PRECEDING_COUNT: Int = 2

    private const val FATE_WINDOW_SIZE: Int = FATE_PRECEDING_COUNT + 1

    private const val AXIS_SESSION: String = "session"
    private const val VALUE_WHOLE_TRACK: String = "whole_track"
    private const val VALUE_SESSION_START: String = "session_start"
}
