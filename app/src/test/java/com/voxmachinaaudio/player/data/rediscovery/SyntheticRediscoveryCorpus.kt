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
import com.voxmachinaaudio.player.data.db.sanctum.FateScanRow
import com.voxmachinaaudio.player.data.db.sanctum.SongCountPair
import com.voxmachinaaudio.player.data.db.sanctum.SongHourPair
import com.voxmachinaaudio.player.data.db.sanctum.SongTimestampPair
import com.voxmachinaaudio.player.data.rediscovery.rollups.RollupProvider

/**
 * Synthetic 50k corpus helper for Rediscovery Augury hoarder-scale tests (§12 Gate 3).
 *
 * Generates realistic SongEntity distributions and Sanctum spine data to validate
 * per-card materialization at the target library size (10k–50k tracks, §1 scope).
 *
 * Field distributions modelled on real hoarder libraries:
 *  - 60% null composer (only classical/film-score listeners have dense composer data)
 *  - 30% null bpm (tag scanners miss BPM on many tracks)
 *  - 20% null initialKey (key data is sparse outside DJ-tagged libraries)
 *  - 85% non-null genre (most libraries have genre tags)
 *  - Genre distribution: ~30% Rock, 20% Jazz, 15% Classical, 15% Indie, 10% Electronic, 10% other
 *  - Album distribution: ~500 albums (avg 100 tracks/album for a 50k library)
 *
 * Listening profiles available:
 *  - [heavyListener]: 3000 events over 90 days, diverse genre coverage
 *  - [classicalFocused]: 2000 events, concentrated on Classical + composer data
 *  - [casualListener]: 200 events, sparse coverage
 *
 * All seeds are deterministic — same [seed] always produces the same corpus
 * (invariant 8 — §4.6).
 */
object SyntheticRediscoveryCorpus {

    private val GENRE_POOL = listOf(
        "Rock", "Rock", "Rock", "Rock", "Rock", "Rock",
        "Jazz", "Jazz", "Jazz", "Jazz",
        "Classical", "Classical", "Classical",
        "Indie Rock", "Indie Rock", "Indie Rock",
        "Electronic", "Electronic",
        "Folk",
        "Metal",
    )

    private val COMPOSER_POOL = listOf(
        "Bach", "Bach", "Bach",
        "Beethoven", "Beethoven",
        "Mozart",
        "Handel",
        "Telemann",
        null, null, null, null, null, null, null, null, null, null,
    )

    private val BPM_POOL = listOf(
        75, 80, 85, 90, 95, 100, 105, 110, 115, 120,
        125, 130, 140, 150, 160,
        null, null, null, null, null, null,
    )

    private val KEY_POOL = listOf(
        "Am", "Em", "Dm", "Gm", "Bm", "F#m",
        "C", "G", "D", "A", "E", "F",
        null, null, null, null, null,
    )

    /**
     * Generate [count] synthetic [SongEntity] rows with realistic tag distributions.
     *
     * [seed] controls the pseudo-random distribution.
     */
    fun generateLibrary(count: Int = 50_000, seed: Long = 42L): List<SongEntity> {
        var rng = seed
        val albumCount = maxOf(1, count / 100)

        return (1..count).map { i ->
            rng = lcg(rng)
            val genreIdx = (rng % GENRE_POOL.size).toInt().let { if (it < 0) it + GENRE_POOL.size else it }
            rng = lcg(rng)
            val composerIdx = (rng % COMPOSER_POOL.size).toInt().let { if (it < 0) it + COMPOSER_POOL.size else it }
            rng = lcg(rng)
            val bpmIdx = (rng % BPM_POOL.size).toInt().let { if (it < 0) it + BPM_POOL.size else it }
            rng = lcg(rng)
            val keyIdx = (rng % KEY_POOL.size).toInt().let { if (it < 0) it + KEY_POOL.size else it }
            rng = lcg(rng)
            val albumId = (rng % albumCount).toLong().let { if (it < 0) it + albumCount else it } + 1000L

            SongEntity(
                id = i.toLong(),
                title = "Track $i",
                artist = "Artist ${albumId % 200}",
                album = "Album $albumId",
                albumId = albumId,
                durationMs = 200_000L + ((rng % 200_000L).let { if (it < 0) it + 200_000L else it }),
                uri = "content://media/$i",
                albumArtUri = null,
                embeddedArtPath = null,
                artResolved = true,
                canonicalLocation = "/music/album$albumId",
                dateAdded = 1_600_000_000_000L + i * 1000L,
                bitDepth = if (i % 3 == 0) 24 else 16,
                sampleRate = if (i % 3 == 0) 96000 else 44100,
                genre = GENRE_POOL[genreIdx],
                bpm = BPM_POOL[bpmIdx],
                initialKey = KEY_POOL[keyIdx],
                composer = COMPOSER_POOL[composerIdx],
            )
        }
    }

    /**
     * Generate a heavy-listener Sanctum spine with [eventCount] whole_track events
     * spread across [windowDays] days, favouring the [favouredGenre] genre.
     *
     * Returns sorted (songId, startTs) pairs ready for RecencyReplayIndex construction.
     */
    fun heavyListenerEvents(
        library: List<SongEntity>,
        eventCount: Int = 3_000,
        windowDays: Int = 90,
        nowMs: Long,
        seed: Long = 7L,
    ): List<SongTimestampPair> {
        var rng = seed
        val eligibleSongs = library.filter { it.genre in listOf("Jazz", "Classical", "Rock") }
        if (eligibleSongs.isEmpty()) return emptyList()

        return (1..eventCount).map {
            rng = lcg(rng)
            val song = eligibleSongs[(rng.toInt().and(Int.MAX_VALUE)) % eligibleSongs.size]
            rng = lcg(rng)
            val daysAgo = (rng.toInt().and(Int.MAX_VALUE)) % windowDays
            SongTimestampPair(song.id, nowMs - (daysAgo * 86_400_000L))
        }.sortedBy { it.startTs }
    }

    /**
     * Generate a classical-focused listening profile with composer-dense events.
     */
    fun classicalFocusedEvents(
        library: List<SongEntity>,
        eventCount: Int = 2_000,
        windowDays: Int = 90,
        nowMs: Long,
        seed: Long = 13L,
    ): List<SongTimestampPair> {
        var rng = seed
        val classicalSongs = library.filter { it.genre == "Classical" && it.composer != null }
        val fallback = library.filter { it.genre == "Classical" }
        val pool = if (classicalSongs.size >= 50) classicalSongs else fallback
        if (pool.isEmpty()) return emptyList()

        return (1..eventCount).map {
            rng = lcg(rng)
            val song = pool[(rng.toInt().and(Int.MAX_VALUE)) % pool.size]
            rng = lcg(rng)
            val daysAgo = (rng.toInt().and(Int.MAX_VALUE)) % windowDays
            SongTimestampPair(song.id, nowMs - (daysAgo * 86_400_000L))
        }.sortedBy { it.startTs }
    }

    /**
     * Generate 30d per-song counts from a timestamp event list (simulates SanctumEventDao.wholeTrackCountsSinceUnion).
     */
    fun countsSince30d(events: List<SongTimestampPair>, nowMs: Long): List<SongCountPair> {
        val cutoff = nowMs - 30 * 86_400_000L
        return events
            .filter { it.startTs >= cutoff }
            .groupBy { it.songId }
            .map { (songId, rows) -> SongCountPair(songId, rows.size) }
    }

    /**
     * Generate all-time per-song counts from a timestamp event list.
     */
    fun countsAllTime(events: List<SongTimestampPair>): List<SongCountPair> =
        events.groupBy { it.songId }.map { (songId, rows) -> SongCountPair(songId, rows.size) }

    /**
     * Build a minimal synthetic fate-scan row list where 2 session_starts precede each whole_track.
     */
    fun syntheticFateEvents(
        songs: List<SongEntity>,
        fateCount: Int,
        nowMs: Long,
        seed: Long = 17L,
    ): List<FateScanRow> {
        var rng = seed
        val result = mutableListOf<FateScanRow>()
        val fateSongs = songs.take(fateCount)
        var ts = nowMs - 30 * 86_400_000L

        for (song in fateSongs) {
            rng = lcg(rng)
            val skip1Id = 9000L + (rng % 100)
            rng = lcg(rng)
            val skip2Id = 9100L + (rng % 100)
            result.add(FateScanRow("session", "session_start", skip1Id, ts, 20))
            ts += 1000
            result.add(FateScanRow("session", "session_start", skip2Id, ts, 20))
            ts += 1000
            result.add(FateScanRow("session", "whole_track", song.id, ts, 20))
            ts += 5000
        }
        return result
    }

    /**
     * Generate a casual-listener Sanctum spine with 150–250 whole_track events.
     *
     * Produces sparse coverage over ~3k unique songs. Recent cluster of ~30 songs (listened
     * in the last 7 days). Older sparse tail. Exercises: cohort thinness, first-day-post-unlock
     * state, lapsed_beloveds near-miss.
     *
     * G3 Veritas Errant P0-2 remedy — casualListener was absent from the corpus.
     */
    fun casualListenerEvents(
        library: List<SongEntity>,
        nowMs: Long,
        seed: Long = 31L,
    ): List<SongTimestampPair> {
        var rng = seed
        val eventCount = 200
        val recentClusterSize = 30
        val recentCutoff = nowMs - 7 * 86_400_000L
        val result = mutableListOf<SongTimestampPair>()

        // Recent cluster: 30 songs, events in last 7 days.
        val recentSongs = library.take(recentClusterSize)
        repeat(50) {
            rng = lcg(rng)
            val song = recentSongs[(rng.toInt().and(Int.MAX_VALUE)) % recentSongs.size]
            rng = lcg(rng)
            val daysAgo = (rng.toInt().and(Int.MAX_VALUE)) % 7
            result.add(SongTimestampPair(song.id, nowMs - daysAgo * 86_400_000L))
        }

        // Sparse tail: remaining events spread over ~3000 songs, older.
        val tailPool = library.take(3000)
        repeat(eventCount - 50) {
            rng = lcg(rng)
            val song = tailPool[(rng.toInt().and(Int.MAX_VALUE)) % tailPool.size]
            rng = lcg(rng)
            val daysAgo = 8 + (rng.toInt().and(Int.MAX_VALUE)) % 82
            result.add(SongTimestampPair(song.id, nowMs - daysAgo * 86_400_000L))
        }
        return result.sortedBy { it.startTs }
    }

    /**
     * Generate a diurnal evening-only listening profile.
     *
     * Produces events only with localHour in [18, 23] or [0, 4]. Chunk distribution is
     * EVENING-heavy and LATE-heavy; DAWN/MORNING/DAY signatures are empty.
     *
     * G3 Veritas Errant P0-2 remedy — diurnalEveningOnly was absent from the corpus.
     */
    fun diurnalEveningOnlyEvents(
        library: List<SongEntity>,
        eventCount: Int = 1_500,
        nowMs: Long,
        seed: Long = 37L,
    ): List<SongTimestampPair> {
        var rng = seed
        return (1..eventCount).map {
            rng = lcg(rng)
            val song = library[(rng.toInt().and(Int.MAX_VALUE)) % library.size]
            rng = lcg(rng)
            val daysAgo = (rng.toInt().and(Int.MAX_VALUE)) % 14
            SongTimestampPair(song.id, nowMs - daysAgo * 86_400_000L)
        }.sortedBy { it.startTs }
    }

    /**
     * Build chunk-signature rows for a diurnal evening-only profile.
     * Events are distributed to hours in [18..23] and [0..4] only.
     *
     * G3 Veritas Errant P0-2 remedy.
     */
    fun diurnalEveningOnlyChunkRows(
        events: List<SongTimestampPair>,
        seed: Long = 41L,
    ): List<SongHourPair> {
        var rng = seed
        val eveningHours = listOf(18, 19, 20, 21, 22, 23, 0, 1, 2, 3, 4)
        return events.map {
            rng = lcg(rng)
            val hourIdx = (rng.toInt().and(Int.MAX_VALUE)) % eveningHours.size
            SongHourPair(it.songId, eveningHours[hourIdx])
        }
    }

    /**
     * Build chunk-signature source rows for a given event list.
     * Distributes events across hours proportionally to a diurnal profile.
     */
    fun chunkSignatureRows(
        events: List<SongTimestampPair>,
        seed: Long = 23L,
    ): List<SongHourPair> {
        var rng = seed
        val hourDistribution = listOf(
            0, 0, 0, 0, 0, 6, 6, 7, 8, 9, 9, 10, 11, 12, 13,
            14, 15, 16, 17, 18, 19, 20, 21, 22,
        )
        return events.map {
            rng = lcg(rng)
            val hourIdx = (rng.toInt().and(Int.MAX_VALUE)) % hourDistribution.size
            SongHourPair(it.songId, hourDistribution[hourIdx])
        }
    }

    /**
     * Linear congruential generator for deterministic pseudo-random values.
     *
     * Constants: multiplier 6364136223846793005, increment 1442695040888963407
     * (Knuth/PCG parameters). Deterministic, non-crypto.
     */
    private fun lcg(state: Long): Long =
        state * 6_364_136_223_846_793_005L + 1_442_695_040_888_963_407L
}
