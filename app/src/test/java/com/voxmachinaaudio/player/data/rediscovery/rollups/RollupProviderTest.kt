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
import com.voxmachinaaudio.player.data.db.sanctum.FateScanRow
import com.voxmachinaaudio.player.data.db.sanctum.SongCountPair
import com.voxmachinaaudio.player.data.db.sanctum.SongHourPair
import com.voxmachinaaudio.player.data.db.sanctum.SongTimestampPair
import com.voxmachinaaudio.player.data.rediscovery.Chunk
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Unit tests for [RollupProvider] pure computation functions (§8.2, Gate 3).
 */
class RollupProviderTest {

    private val nowMs = 1_748_649_600_000L // 2026-05-31T00:00:00Z in millis

    private fun ms(daysAgo: Int): Long = nowMs - (daysAgo * 86_400_000L)

    private fun song(
        id: Long,
        genre: String? = null,
        bpm: Int? = null,
        initialKey: String? = null,
        composer: String? = null,
        albumId: Long = 100L,
    ) = SongEntity(
        id = id,
        title = "Track $id",
        artist = "Artist",
        album = "Album",
        albumId = albumId,
        durationMs = 240_000L,
        uri = "content://media/$id",
        albumArtUri = null,
        embeddedArtPath = null,
        artResolved = true,
        canonicalLocation = "/music",
        dateAdded = 0L,
        bitDepth = null,
        sampleRate = null,
        genre = genre,
        bpm = bpm,
        initialKey = initialKey,
        composer = composer,
    )

    // ---- buildWholeTrackCountAllTime ----

    @Test
    fun `buildWholeTrackCountAllTime maps song to count`() {
        val counts = listOf(SongCountPair(1L, 5), SongCountPair(2L, 3))
        val result = RollupProvider.buildWholeTrackCountAllTime(counts)
        assertEquals(5, result[1L])
        assertEquals(3, result[2L])
    }

    // ---- buildDaysSinceLastWholeTrack ----

    @Test
    fun `buildDaysSinceLastWholeTrack computes days correctly`() {
        val lastTs = mapOf(1L to ms(7))
        val result = RollupProvider.buildDaysSinceLastWholeTrack(lastTs, nowMs)
        assertEquals(7, result[1L])
    }

    @Test
    fun `buildDaysSinceLastWholeTrack floors to 0 for today`() {
        val lastTs = mapOf(1L to nowMs)
        val result = RollupProvider.buildDaysSinceLastWholeTrack(lastTs, nowMs)
        assertEquals(0, result[1L])
    }

    // ---- buildRecencyReplayIndex ----

    @Test
    fun `buildRecencyReplayIndex groups by song and computes days-since`() {
        val rows = listOf(
            SongTimestampPair(1L, ms(5)),
            SongTimestampPair(1L, ms(10)),
            SongTimestampPair(2L, ms(3)),
        )
        val result = RollupProvider.buildRecencyReplayIndex(rows, nowMs)
        assertEquals(listOf(5, 10), result[1L])
        assertEquals(listOf(3), result[2L])
    }

    // ---- buildLapseAnchorThreshold ----

    @Test
    fun `buildLapseAnchorThreshold computes 75th percentile`() {
        val counts = mapOf(1L to 2, 2L to 4, 3L to 6, 4L to 8)
        val threshold = RollupProvider.buildLapseAnchorThreshold(counts)
        assertTrue("75th percentile of (2,4,6,8) should be >= 6", threshold >= 6)
    }

    @Test
    fun `buildLapseAnchorThreshold returns 1 for empty cohort`() {
        assertEquals(1, RollupProvider.buildLapseAnchorThreshold(emptyMap()))
    }

    // ---- buildTopGenres30d ----

    @Test
    fun `buildTopGenres30d returns top 3 genres with at least 50 plays`() {
        val songById = mapOf(
            1L to song(1L, genre = "Jazz"),
            2L to song(2L, genre = "Rock"),
            3L to song(3L, genre = "Metal"),
            4L to song(4L, genre = "Folk"),
        )
        val counts = listOf(
            SongCountPair(1L, 60),
            SongCountPair(2L, 55),
            SongCountPair(3L, 49),
            SongCountPair(4L, 51),
        )
        val result = RollupProvider.buildTopGenres30d(counts, songById)
        assertEquals(3, result.size)
        assertTrue("Jazz must be in top genres", "Jazz" in result)
        assertTrue("Rock must be in top genres", "Rock" in result)
        assertFalse("Metal with 49 plays must be excluded by genre-rotation gate", "Metal" in result)
    }

    @Test
    fun `buildTopGenres30d returns empty for no qualifying genres`() {
        val songById = mapOf(1L to song(1L, genre = "Jazz"))
        val counts = listOf(SongCountPair(1L, 30))
        val result = RollupProvider.buildTopGenres30d(counts, songById)
        assertTrue(result.isEmpty())
    }

    // ---- buildTopComposer30d ----

    @Test
    fun `buildTopComposer30d returns top composer`() {
        val songById = mapOf(
            1L to song(1L, composer = "Bach"),
            2L to song(2L, composer = "Telemann"),
            3L to song(3L, composer = "Bach"),
        )
        val counts = listOf(
            SongCountPair(1L, 10),
            SongCountPair(2L, 5),
            SongCountPair(3L, 8),
        )
        val result = RollupProvider.buildTopComposer30d(counts, songById)
        assertEquals("Bach", result)
    }

    @Test
    fun `buildTopComposer30d returns null for empty library`() {
        assertNull(RollupProvider.buildTopComposer30d(emptyList(), emptyMap()))
    }

    // ---- buildAnchorAlbumDensity ----

    @Test
    fun `buildAnchorAlbumDensity excludes albums with fewer than 3 anchor tracks`() {
        val songById = mapOf(
            1L to song(1L, albumId = 10L),
            2L to song(2L, albumId = 10L),
            3L to song(3L, albumId = 10L),
            4L to song(4L, albumId = 20L),
            5L to song(5L, albumId = 20L),
        )
        val counts = listOf(
            SongCountPair(1L, 5),
            SongCountPair(2L, 6),
            SongCountPair(3L, 7),
            SongCountPair(4L, 5),
            SongCountPair(5L, 5),
        )
        val result = RollupProvider.buildAnchorAlbumDensity(counts, songById)
        assertTrue("Album 10 with 3 anchor tracks must be included", 10L in result.anchorAlbumDensities)
        assertFalse("Album 20 with only 2 anchor tracks must be excluded (floor >= 3)", 20L in result.anchorAlbumDensities)
    }

    @Test
    fun `buildAnchorAlbumDensity excludes tracks with fewer than 5 plays`() {
        val songById = mapOf(1L to song(1L, albumId = 10L))
        val counts = listOf(SongCountPair(1L, 4))
        val result = RollupProvider.buildAnchorAlbumDensity(counts, songById)
        assertTrue("Album with 0 anchor tracks must not appear", result.anchorAlbumDensities.isEmpty())
    }

    // ---- buildFateRollup ----

    @Test
    fun `buildFateRollup returns empty for no session events`() {
        val result = RollupProvider.buildFateRollup(emptyList())
        assertTrue(result.perSongFateCount.isEmpty())
        assertEquals(0, result.topFateCountInLibrary)
    }

    @Test
    fun `buildFateRollup counts 2-skip fate events correctly`() {
        val rows = listOf(
            FateScanRow("session", "session_start", 9L, ms(3), 20),
            FateScanRow("session", "session_start", 8L, ms(3), 20),
            FateScanRow("session", "whole_track", 1L, ms(3), 20),
        )
        val result = RollupProvider.buildFateRollup(rows)
        assertEquals(1, result.perSongFateCount[1L])
        assertEquals(1, result.topFateCountInLibrary)
    }

    @Test
    fun `buildFateRollup does not count 1-skip as fate event`() {
        val rows = listOf(
            FateScanRow("session", "session_start", 9L, ms(3), 20),
            FateScanRow("session", "whole_track", 1L, ms(3), 20),
        )
        val result = RollupProvider.buildFateRollup(rows)
        assertNull("1-skip must not be counted as a fate event", result.perSongFateCount[1L])
    }

    @Test
    fun `buildFateRollup accumulates multiple fate events for same song`() {
        val rows = listOf(
            FateScanRow("session", "session_start", 9L, ms(5), 20),
            FateScanRow("session", "session_start", 8L, ms(5), 20),
            FateScanRow("session", "whole_track", 1L, ms(5), 20),
            FateScanRow("session", "session_start", 7L, ms(3), 20),
            FateScanRow("session", "session_start", 6L, ms(3), 20),
            FateScanRow("session", "whole_track", 1L, ms(3), 20),
        )
        val result = RollupProvider.buildFateRollup(rows)
        assertEquals(2, result.perSongFateCount[1L])
        assertEquals(2, result.topFateCountInLibrary)
    }

    // ---- buildChunkSignatures ----

    @Test
    fun `buildChunkSignatures attributes events to correct chunks`() {
        val songById = mapOf(1L to song(1L, genre = "Jazz"))
        val rows = listOf(
            SongHourPair(1L, 6),
            SongHourPair(1L, 6),
            SongHourPair(1L, 20),
        )
        val result = RollupProvider.buildChunkSignatures(rows, songById)
        assertEquals(2, result[Chunk.DAWN]?.totalTrackCount)
        assertEquals(1, result[Chunk.EVENING]?.totalTrackCount)
    }

    @Test
    fun `buildChunkSignatures empty rows produce zero-track signatures`() {
        val result = RollupProvider.buildChunkSignatures(emptyList(), emptyMap())
        assertEquals(Chunk.values().size, result.size)
        result.values.forEach { sig -> assertEquals(0, sig.totalTrackCount) }
    }

    // ---- hourToChunk ----

    @Test
    fun `hourToChunk returns correct chunks for boundary hours`() {
        assertEquals(Chunk.LATE, RollupProvider.hourToChunk(4))
        assertEquals(Chunk.DAWN, RollupProvider.hourToChunk(5))
        assertEquals(Chunk.DAWN, RollupProvider.hourToChunk(8))
        assertEquals(Chunk.MORNING, RollupProvider.hourToChunk(9))
        assertEquals(Chunk.MORNING, RollupProvider.hourToChunk(11))
        assertEquals(Chunk.DAY, RollupProvider.hourToChunk(12))
        assertEquals(Chunk.DAY, RollupProvider.hourToChunk(17))
        assertEquals(Chunk.EVENING, RollupProvider.hourToChunk(18))
        assertEquals(Chunk.EVENING, RollupProvider.hourToChunk(20))
        assertEquals(Chunk.LATE, RollupProvider.hourToChunk(21))
        assertEquals(Chunk.LATE, RollupProvider.hourToChunk(23))
        assertEquals(Chunk.LATE, RollupProvider.hourToChunk(0))
    }

    // ---- buildTopGenres30d — <50-play exclusion (G3 Veritas Errant P2-2 remedy) ----

    @Test
    fun `buildTopGenres30d_excludesGenresWithFewerThan50Plays`() {
        // Genre with exactly 49 plays must be excluded; genre with 50 must be included.
        val songById = mapOf(
            1L to song(1L, genre = "Blues"),
            2L to song(2L, genre = "Soul"),
        )
        val counts = listOf(
            SongCountPair(1L, 49), // excluded
            SongCountPair(2L, 50), // included
        )
        val result = RollupProvider.buildTopGenres30d(counts, songById)
        assertFalse("Genre with 49 plays must be excluded by 50-play gate", "Blues" in result)
        assertTrue("Genre with exactly 50 plays must be included", "Soul" in result)
    }

    // ---- P1-1: stable tiebreak — deterministic output on tied input ----

    @Test
    fun `buildTopGenres30d_produces_deterministic_output_on_tied_counts`() {
        // 5 genres all with the same count — ordering must be stable across two runs.
        val genres = listOf("Ambient", "Blues", "Classical", "Electronic", "Folk")
        val songById = genres.mapIndexed { idx, genre -> (idx + 1).toLong() to song((idx + 1).toLong(), genre = genre) }.toMap()
        val counts = genres.mapIndexed { idx, _ -> SongCountPair((idx + 1).toLong(), 60) }

        val result1 = RollupProvider.buildTopGenres30d(counts, songById)
        val result2 = RollupProvider.buildTopGenres30d(counts, songById)

        assertEquals(
            "buildTopGenres30d must produce identical output across two calls with identical input (invariant 8)",
            result1, result2,
        )
        // Tiebreak is genre ASC: with equal counts, genres sort alphabetically.
        assertEquals("Ambient", result1[0])
        assertEquals("Blues", result1[1])
        assertEquals("Classical", result1[2])
    }

    // ---- F2: VibeChunkSignature.topGenres determinism (G3 post-fixup Adnector P1 remedy) ----

    /**
     * buildChunkSignatures must produce byte-identical VibeChunkSignature.topGenres ordering
     * across two calls with identical input, even when genres have tied counts within a chunk.
     *
     * Root cause: RollupProvider.kt:127 used sortedByDescending with no tiebreak —
     * output order for equal-count genres was non-deterministic.
     *
     * G3 Veritas post-fixup Adnector P1 remedy.
     */
    @Test
    fun `buildChunkSignatures_produces_deterministic_topGenres_on_tied_counts`() {
        // Three songs with different genres all assigned to DAWN (hour=6).
        // All have equal count (one event each) to stress the tiebreak.
        val songById = mapOf(
            1L to song(1L, genre = "Blues"),
            2L to song(2L, genre = "Soul"),
            3L to song(3L, genre = "Ambient"),
        )
        val rows = listOf(
            SongHourPair(1L, 6),
            SongHourPair(2L, 6),
            SongHourPair(3L, 6),
        )

        val result1 = RollupProvider.buildChunkSignatures(rows, songById)
        val result2 = RollupProvider.buildChunkSignatures(rows, songById)

        val genres1 = result1[Chunk.DAWN]?.topGenres?.map { it.genre }
        val genres2 = result2[Chunk.DAWN]?.topGenres?.map { it.genre }

        assertEquals(
            "buildChunkSignatures must produce identical topGenres ordering across two calls (invariant 8)",
            genres1,
            genres2,
        )
        // Tiebreak is genre ASC — Ambient < Blues < Soul alphabetically.
        assertEquals("First genre must be Ambient (tiebreak: ASC by key)", "Ambient", genres1?.get(0))
        assertEquals("Second genre must be Blues", "Blues", genres1?.get(1))
        assertEquals("Third genre must be Soul", "Soul", genres1?.get(2))
    }

    @Test
    fun `buildAnchorAlbumDensity_produces_deterministic_output_on_tied_counts`() {
        // 5 albums all with the same anchor-track count — ordering must be stable.
        val albumIds = listOf(500L, 501L, 502L, 503L, 504L)
        val songsPerAlbum = 3
        val songById = albumIds.flatMapIndexed { aIdx, albumId ->
            (1..songsPerAlbum).map { offset ->
                val id = (aIdx * 10 + offset).toLong()
                id to song(id, albumId = albumId)
            }
        }.toMap()
        // All songs have count=5 → each album gets 3 anchor tracks.
        val counts = songById.keys.map { id -> SongCountPair(id, 5) }

        val result1 = RollupProvider.buildAnchorAlbumDensity(counts, songById)
        val result2 = RollupProvider.buildAnchorAlbumDensity(counts, songById)

        assertEquals(
            "buildAnchorAlbumDensity must produce deterministic output on tied input (invariant 8)",
            result1.anchorAlbumDensities.keys.toList(),
            result2.anchorAlbumDensities.keys.toList(),
        )
    }

    // ---- F6: determinism tests for previously-fixed-but-untested sites (G3 post-fixup Logis P2) ----

    /**
     * buildTopComposer30d must produce identical output across two calls when composers have tied counts.
     *
     * The first fixup added stable tiebreak (ASC by composer) at RollupProvider.kt:149
     * but no paired determinism test was added. This closes that gap.
     *
     * G3 Veritas post-fixup Logis P2 remedy.
     */
    @Test
    fun `buildTopComposer30d_produces_deterministic_output_on_tied_counts`() {
        // Three composers with identical play counts — tiebreak must be deterministic (ASC by name).
        val songById = mapOf(
            1L to song(1L, composer = "Telemann"),
            2L to song(2L, composer = "Bach"),
            3L to song(3L, composer = "Handel"),
        )
        val counts = listOf(
            SongCountPair(1L, 10),
            SongCountPair(2L, 10),
            SongCountPair(3L, 10),
        )

        val result1 = RollupProvider.buildTopComposer30d(counts, songById)
        val result2 = RollupProvider.buildTopComposer30d(counts, songById)

        assertEquals(
            "buildTopComposer30d must produce identical output across two calls with identical input (invariant 8)",
            result1,
            result2,
        )
        // Tiebreak is composer ASC: Bach < Handel < Telemann — top must be Bach.
        assertEquals("Top composer with tied counts must be Bach (tiebreak: ASC)", "Bach", result1)
    }

    /**
     * buildRisingFavorites must produce identical output across two calls when songs have tied ratios.
     *
     * The first fixup added stable tiebreak (ASC by songId) at RollupProvider.kt:224
     * but no paired determinism test was added. This closes that gap.
     *
     * G3 Veritas post-fixup Logis P2 remedy.
     */
    @Test
    fun `buildRisingFavorites_produces_deterministic_output_on_tied_ratios`() {
        // Five songs all with last7d count = 3 and trailing28d count = 3 → ratio = 1.0 for all.
        // Tiebreak must select the top 3 by songId ASC.
        val songById = (1L..5L).associateWith { id -> song(id) }
        val countsLast7d = (1L..5L).map { id -> SongCountPair(id, 3) }
        val countsTrailing28d = (1L..5L).map { id -> SongCountPair(id, 3) }

        val result1 = RollupProvider.buildRisingFavorites(countsLast7d, countsTrailing28d, songById)
        val result2 = RollupProvider.buildRisingFavorites(countsLast7d, countsTrailing28d, songById)

        assertEquals(
            "buildRisingFavorites must produce identical output across two calls with identical input (invariant 8)",
            result1,
            result2,
        )
        // Tiebreak is songId ASC — top 3 should be derived from songs 1, 2, 3.
        assertEquals("buildRisingFavorites must return exactly 3 entries", 3, result1.size)
    }
}

