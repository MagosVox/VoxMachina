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

package com.voxmachinaaudio.player.data.rediscovery.signals

import com.voxmachinaaudio.player.data.db.SongEntity
import com.voxmachinaaudio.player.data.rediscovery.Chunk
import com.voxmachinaaudio.player.data.rediscovery.NoParams
import com.voxmachinaaudio.player.data.rediscovery.RediscoveryContext
import com.voxmachinaaudio.player.data.rediscovery.Rollups
import com.voxmachinaaudio.player.data.rediscovery.AnchorAlbumParams
import com.voxmachinaaudio.player.data.rediscovery.ComposerParams
import com.voxmachinaaudio.player.data.rediscovery.FateRollupParams
import com.voxmachinaaudio.player.data.rediscovery.GenreParams
import com.voxmachinaaudio.player.data.rediscovery.LapseAnchorParams
import com.voxmachinaaudio.player.data.rediscovery.RisingFavoritesParams
import com.voxmachinaaudio.player.data.rediscovery.rollups.AnchorAlbumDensityData
import com.voxmachinaaudio.player.data.rediscovery.rollups.FateRollupData
import com.voxmachinaaudio.player.data.rediscovery.rollups.RisingSongSignature
import com.voxmachinaaudio.player.data.rediscovery.vibe.KeyCluster
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.exp

/**
 * Unit tests for all 12 Rediscovery Augury signal implementations (§5, Gate 3).
 *
 * Tests operate on synthetic SongEntity + RediscoveryContext. No DB access.
 * All signals are pure per invariant 1 (§4.6).
 */
class SignalUnitTest {

    private val today = "2026-05-31"

    private fun song(
        id: Long,
        artist: String = "artist_$id",
        albumId: Long = 100L,
        genre: String? = null,
        bpm: Int? = null,
        initialKey: String? = null,
        composer: String? = null,
    ) = SongEntity(
        id = id,
        title = "Track $id",
        artist = artist,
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

    private fun ctx(
        recencyReplayIndex: Map<Long, List<Int>> = emptyMap(),
        daysSinceLastWholeTrack: Map<Long, Int> = emptyMap(),
        wholeTrackCountAllTime: Map<Long, Int> = emptyMap(),
        fateRollup: FateRollupData? = null,
        risingFavorites: List<RisingSongSignature> = emptyList(),
    ) = RediscoveryContext(
        dayKey = today,
        chunk = Chunk.EVENING,
        rollups = Rollups(
            recencyReplayIndex = recencyReplayIndex,
            daysSinceLastWholeTrack = daysSinceLastWholeTrack,
            wholeTrackCountAllTime = wholeTrackCountAllTime,
            fateRollup = fateRollup,
            risingFavorites = risingFavorites,
        ),
    )

    private val DELTA = 1e-6

    // ---- RecencyWeightedReplaySignal ----

    @Test
    fun `RecencyWeightedReplay returns 0 for song with no events`() {
        val result = RecencyWeightedReplaySignal.evaluate(song(1L), ctx(), NoParams)
        assertEquals(0.0, result, DELTA)
    }

    @Test
    fun `RecencyWeightedReplay uses sigmoid not min-clamp`() {
        val manyPlays = (0..99).toList()
        val c = ctx(recencyReplayIndex = mapOf(1L to manyPlays))
        val result = RecencyWeightedReplaySignal.evaluate(song(1L), c, NoParams)
        assertTrue("Sigmoid must be < 1.0 even with 100 plays", result < 1.0)
        assertTrue("Sigmoid with 100 recent plays must be > 0.9", result > 0.9)
    }

    @Test
    fun `RecencyWeightedReplay single recent play scores sigmoid(exp(0))`() {
        val rawSum = exp(0.0)
        val expected = rawSum / (rawSum + 3.0)
        val c = ctx(recencyReplayIndex = mapOf(1L to listOf(0)))
        val result = RecencyWeightedReplaySignal.evaluate(song(1L), c, NoParams)
        assertEquals(expected, result, DELTA)
    }

    @Test
    fun `RecencyWeightedReplay single 30-day-old play scores correctly`() {
        val rawSum = exp(-30.0 / 30.0)
        val expected = rawSum / (rawSum + 3.0)
        val c = ctx(recencyReplayIndex = mapOf(1L to listOf(30)))
        val result = RecencyWeightedReplaySignal.evaluate(song(1L), c, NoParams)
        assertEquals(expected, result, DELTA)
    }

    // ---- RecencyFreshnessSignal ----

    @Test
    fun `RecencyFreshness returns 1 for never-played song`() {
        val result = RecencyFreshnessSignal.evaluate(song(1L), ctx(), NoParams)
        assertEquals(1.0, result, DELTA)
    }

    @Test
    fun `RecencyFreshness returns 1 for Int MAX_VALUE days`() {
        val c = ctx(daysSinceLastWholeTrack = mapOf(1L to Int.MAX_VALUE))
        val result = RecencyFreshnessSignal.evaluate(song(1L), c, NoParams)
        assertEquals(1.0, result, DELTA)
    }

    @Test
    fun `RecencyFreshness 30 days ago scores 1 minus exp(-1)`() {
        val expected = 1.0 - exp(-1.0)
        val c = ctx(daysSinceLastWholeTrack = mapOf(1L to 30))
        val result = RecencyFreshnessSignal.evaluate(song(1L), c, NoParams)
        assertEquals(expected, result, DELTA)
    }

    @Test
    fun `RecencyFreshness 1 day ago scores small value`() {
        val expected = 1.0 - exp(-1.0 / 30.0)
        val c = ctx(daysSinceLastWholeTrack = mapOf(1L to 1))
        val result = RecencyFreshnessSignal.evaluate(song(1L), c, NoParams)
        assertEquals(expected, result, DELTA)
    }

    // ---- LapseDuenessSignal ----

    @Test
    fun `LapseDueness returns 0 for never-played song`() {
        val result = LapseDuenessSignal.evaluate(song(1L), ctx(), NoParams)
        assertEquals(0.0, result, DELTA)
    }

    @Test
    fun `LapseDueness 60 days scores 1 minus exp(-1)`() {
        val expected = 1.0 - exp(-60.0 / 60.0)
        val c = ctx(daysSinceLastWholeTrack = mapOf(1L to 60))
        val result = LapseDuenessSignal.evaluate(song(1L), c, NoParams)
        assertEquals(expected, result, DELTA)
    }

    @Test
    fun `LapseDueness increases with more days`() {
        val c30 = ctx(daysSinceLastWholeTrack = mapOf(1L to 30))
        val c60 = ctx(daysSinceLastWholeTrack = mapOf(1L to 60))
        val score30 = LapseDuenessSignal.evaluate(song(1L), c30, NoParams)
        val score60 = LapseDuenessSignal.evaluate(song(1L), c60, NoParams)
        assertTrue("60-day lapse must score higher than 30-day", score60 > score30)
    }

    // ---- UnderplayedBoostSignal ----

    @Test
    fun `UnderplayedBoost returns 1 for never-played song`() {
        val result = UnderplayedBoostSignal.evaluate(song(1L), ctx(), NoParams)
        assertEquals(1.0, result, DELTA)
    }

    @Test
    fun `UnderplayedBoost returns 0_5 for single play`() {
        val c = ctx(wholeTrackCountAllTime = mapOf(1L to 1))
        val result = UnderplayedBoostSignal.evaluate(song(1L), c, NoParams)
        assertEquals(0.5, result, DELTA)
    }

    @Test
    fun `UnderplayedBoost decreases with more plays`() {
        val c1 = ctx(wholeTrackCountAllTime = mapOf(1L to 1))
        val c10 = ctx(wholeTrackCountAllTime = mapOf(1L to 10))
        val s1 = UnderplayedBoostSignal.evaluate(song(1L), c1, NoParams)
        val s10 = UnderplayedBoostSignal.evaluate(song(1L), c10, NoParams)
        assertTrue("More plays must yield lower UnderplayedBoost", s10 < s1)
    }

    // ---- FateCountSignal ----

    @Test
    fun `FateCount returns 0 for song not in fate rollup`() {
        val fateRollup = FateRollupData(perSongFateCount = emptyMap(), topFateCountInLibrary = 5)
        val c = ctx(fateRollup = fateRollup)
        val result = FateCountSignal.evaluate(song(1L), c, FateRollupParams(5))
        assertEquals(0.0, result, DELTA)
    }

    @Test
    fun `FateCount normalises correctly`() {
        val fateRollup = FateRollupData(perSongFateCount = mapOf(1L to 3), topFateCountInLibrary = 6)
        val c = ctx(fateRollup = fateRollup)
        val result = FateCountSignal.evaluate(song(1L), c, FateRollupParams(6))
        assertEquals(0.5, result, DELTA)
    }

    @Test
    fun `FateCount clamps divisor to at least 2`() {
        val fateRollup = FateRollupData(perSongFateCount = mapOf(1L to 1), topFateCountInLibrary = 1)
        val c = ctx(fateRollup = fateRollup)
        val result = FateCountSignal.evaluate(song(1L), c, FateRollupParams(1))
        assertEquals(0.5, result, DELTA)
    }

    @Test
    fun `FateCount caps at 1_0`() {
        val fateRollup = FateRollupData(perSongFateCount = mapOf(1L to 100), topFateCountInLibrary = 2)
        val c = ctx(fateRollup = fateRollup)
        val result = FateCountSignal.evaluate(song(1L), c, FateRollupParams(2))
        assertEquals(1.0, result, DELTA)
    }

    // ---- GenreMatchScoreSignal ----

    @Test
    fun `GenreMatchScore verbatim match returns 1_0`() {
        val s = song(1L, genre = "Jazz")
        val result = GenreMatchScoreSignal.evaluate(s, ctx(), GenreParams("Jazz"))
        assertEquals(1.0, result, DELTA)
    }

    @Test
    fun `GenreMatchScore canonical collapse match returns 1_0`() {
        val s = song(1L, genre = "Bebop")
        val result = GenreMatchScoreSignal.evaluate(s, ctx(), GenreParams("Jazz"))
        assertEquals(1.0, result, DELTA)
    }

    @Test
    fun `GenreMatchScore no match returns 0_0`() {
        val s = song(1L, genre = "Metal")
        val result = GenreMatchScoreSignal.evaluate(s, ctx(), GenreParams("Jazz"))
        assertEquals(0.0, result, DELTA)
    }

    @Test
    fun `GenreMatchScore null genre returns 0_0`() {
        val result = GenreMatchScoreSignal.evaluate(song(1L), ctx(), GenreParams("Jazz"))
        assertEquals(0.0, result, DELTA)
    }

    // ---- ComposerMatchSignal ----

    @Test
    fun `ComposerMatch exact match returns 1_0`() {
        val s = song(1L, composer = "Bach")
        val result = ComposerMatchSignal.evaluate(s, ctx(), ComposerParams("Bach"))
        assertEquals(1.0, result, DELTA)
    }

    @Test
    fun `ComposerMatch case-insensitive match returns 1_0`() {
        val s = song(1L, composer = "bach")
        val result = ComposerMatchSignal.evaluate(s, ctx(), ComposerParams("Bach"))
        assertEquals(1.0, result, DELTA)
    }

    @Test
    fun `ComposerMatch no match returns 0_0`() {
        val s = song(1L, composer = "Telemann")
        val result = ComposerMatchSignal.evaluate(s, ctx(), ComposerParams("Bach"))
        assertEquals(0.0, result, DELTA)
    }

    @Test
    fun `ComposerMatch null composer returns 0_0`() {
        val result = ComposerMatchSignal.evaluate(song(1L), ctx(), ComposerParams("Bach"))
        assertEquals(0.0, result, DELTA)
    }

    // ---- AdjacencyOverlapSignal ----

    @Test
    fun `AdjacencyOverlap returns 0 with no rising signatures`() {
        val result = AdjacencyOverlapSignal.evaluate(song(1L), ctx(), RisingFavoritesParams(emptyList()))
        assertEquals(0.0, result, DELTA)
    }

    @Test
    fun `AdjacencyOverlap single genre match scores 1_0 with dynamic divisor`() {
        // G3 Veritas Adnector P1-3 remedy: dynamic divisor. Signature has only genre non-null;
        // presentDims=1, overlap=1 → score = 1/1 = 1.0 (previously 1/4 = 0.25 with fixed divisor).
        val sig = RisingSongSignature(genre = "Jazz", keyCluster = null, tempoBand = null, composer = null)
        val s = song(1L, genre = "Jazz")
        val result = AdjacencyOverlapSignal.evaluate(s, ctx(), RisingFavoritesParams(listOf(sig)))
        assertEquals(1.0, result, DELTA)
    }

    @Test
    fun `AdjacencyOverlap full 4-dim match scores 1_0`() {
        val sig = RisingSongSignature(
            genre = "Jazz",
            keyCluster = KeyCluster.DarkMinor,
            tempoBand = 80,
            composer = "Bach",
        )
        val s = song(1L, genre = "Jazz", bpm = 88, initialKey = "Am", composer = "Bach")
        val result = AdjacencyOverlapSignal.evaluate(s, ctx(), RisingFavoritesParams(listOf(sig)))
        assertEquals(1.0, result, DELTA)
    }

    @Test
    fun `AdjacencyOverlap takes best of multiple signatures`() {
        // G3 Veritas Adnector P1-3 remedy: dynamic divisor.
        // sig1: genre only → presentDims=1, overlap=1 → score=1/1=1.0.
        // sig2: genre+tempo, song has both → presentDims=2, overlap=2 → score=2/2=1.0.
        // Best = 1.0. (Previously sig2 would have scored 2/4=0.5 with fixed divisor.)
        val sig1 = RisingSongSignature(genre = "Jazz", keyCluster = null, tempoBand = null, composer = null)
        val sig2 = RisingSongSignature(genre = "Jazz", keyCluster = null, tempoBand = 80, composer = null)
        val s = song(1L, genre = "Jazz", bpm = 88)
        val result = AdjacencyOverlapSignal.evaluate(s, ctx(), RisingFavoritesParams(listOf(sig1, sig2)))
        assertEquals(1.0, result, DELTA)
    }

    @Test
    fun `AdjacencyOverlap null dimensions are not counted`() {
        val sig = RisingSongSignature(genre = null, keyCluster = null, tempoBand = null, composer = null)
        val s = song(1L, genre = "Jazz", bpm = 88, initialKey = "Am", composer = "Bach")
        val result = AdjacencyOverlapSignal.evaluate(s, ctx(), RisingFavoritesParams(listOf(sig)))
        assertEquals(0.0, result, DELTA)
    }

    // ---- PastPeakDensitySignal ----

    @Test
    fun `PastPeakDensity returns 0 for song with no events`() {
        val result = PastPeakDensitySignal.evaluate(song(1L), ctx(), LapseAnchorParams(10))
        assertEquals(0.0, result, DELTA)
    }

    @Test
    fun `PastPeakDensity clamps to 1_0 when density exceeds threshold`() {
        val events = (0..9).toList()
        val c = ctx(recencyReplayIndex = mapOf(1L to events))
        val result = PastPeakDensitySignal.evaluate(song(1L), c, LapseAnchorParams(5))
        assertEquals(1.0, result, DELTA)
    }

    @Test
    fun `PastPeakDensity scores proportionally within threshold`() {
        val events = (0..4).toList()
        val c = ctx(recencyReplayIndex = mapOf(1L to events))
        val result = PastPeakDensitySignal.evaluate(song(1L), c, LapseAnchorParams(10))
        assertEquals(0.5, result, DELTA)
    }

    // ---- AnchorReplayDensitySignal ----

    @Test
    fun `AnchorReplayDensity returns 0 for album not in densities`() {
        val params = AnchorAlbumParams(10, mapOf(200L to 8))
        val s = song(1L, albumId = 999L)
        val result = AnchorReplayDensitySignal.evaluate(s, ctx(), params)
        assertEquals(0.0, result, DELTA)
    }

    @Test
    fun `AnchorReplayDensity normalises correctly`() {
        val params = AnchorAlbumParams(10, mapOf(100L to 5))
        val s = song(1L, albumId = 100L)
        val result = AnchorReplayDensitySignal.evaluate(s, ctx(), params)
        assertEquals(0.5, result, DELTA)
    }

    @Test
    fun `AnchorReplayDensity caps at 1_0`() {
        val params = AnchorAlbumParams(5, mapOf(100L to 10))
        val s = song(1L, albumId = 100L)
        val result = AnchorReplayDensitySignal.evaluate(s, ctx(), params)
        assertEquals(1.0, result, DELTA)
    }

    // ---- DeviceAttributedLapseSignal ----

    @Test
    fun `DeviceAttributedLapse returns 0 at G3 (unused signal — no DAC data in rollups)`() {
        val result = DeviceAttributedLapseSignal.evaluate(song(1L), ctx(), NoParams)
        assertEquals(0.0, result, DELTA)
    }
}
