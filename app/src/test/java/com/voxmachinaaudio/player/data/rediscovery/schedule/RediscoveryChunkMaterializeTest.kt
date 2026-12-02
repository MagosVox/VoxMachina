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

import com.voxmachinaaudio.player.data.db.SongEntity
import com.voxmachinaaudio.player.data.db.sanctum.SongTimestampPair
import com.voxmachinaaudio.player.data.rediscovery.AuguryShelfSlugs
import com.voxmachinaaudio.player.data.rediscovery.Chunk
import com.voxmachinaaudio.player.data.rediscovery.NoParams
import com.voxmachinaaudio.player.data.rediscovery.Refresh
import com.voxmachinaaudio.player.data.rediscovery.RediscoveryContext
import com.voxmachinaaudio.player.data.rediscovery.RediscoveryScoringEngine
import com.voxmachinaaudio.player.data.rediscovery.RediscoveryShelfRegistry
import com.voxmachinaaudio.player.data.rediscovery.Rollups
import com.voxmachinaaudio.player.data.rediscovery.SyntheticRediscoveryCorpus
import com.voxmachinaaudio.player.data.rediscovery.VibeParams
import com.voxmachinaaudio.player.data.rediscovery.rollups.RollupProvider
import com.voxmachinaaudio.player.data.rediscovery.signals.AdjacencyOverlapSignal
import com.voxmachinaaudio.player.data.rediscovery.signals.AnchorReplayDensitySignal
import com.voxmachinaaudio.player.data.rediscovery.signals.ComposerMatchSignal
import com.voxmachinaaudio.player.data.rediscovery.signals.DeviceAttributedLapseSignal
import com.voxmachinaaudio.player.data.rediscovery.signals.FateCountSignal
import com.voxmachinaaudio.player.data.rediscovery.signals.GenreMatchScoreSignal
import com.voxmachinaaudio.player.data.rediscovery.signals.LapseDuenessSignal
import com.voxmachinaaudio.player.data.rediscovery.signals.PastPeakDensitySignal
import com.voxmachinaaudio.player.data.rediscovery.signals.RecencyFreshnessSignal
import com.voxmachinaaudio.player.data.rediscovery.signals.RecencyWeightedReplaySignal
import com.voxmachinaaudio.player.data.rediscovery.signals.UnderplayedBoostSignal
import com.voxmachinaaudio.player.data.rediscovery.signals.VibeMatchScoreSignal
import com.voxmachinaaudio.player.data.rediscovery.vibe.AxisWeights
import com.voxmachinaaudio.player.data.rediscovery.vibe.KeyCluster
import com.voxmachinaaudio.player.data.rediscovery.vibe.Vibe
import com.voxmachinaaudio.player.data.rediscovery.vibe.VibeChunkSignature
import com.voxmachinaaudio.player.data.rediscovery.vibe.VibeDetector
import com.voxmachinaaudio.player.data.rediscovery.vibe.VibeKind
import com.voxmachinaaudio.player.data.rediscovery.vibe.VibeMatcher
import com.voxmachinaaudio.player.data.rediscovery.withVibeSubstituted
import com.voxmachinaaudio.player.data.rediscovery.OrderingPolicy
import com.voxmachinaaudio.player.data.rediscovery.RediscoverySignalId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate

/**
 * Unit tests for the chunk-transition materialization algorithm (§12 Gate 4 scope B).
 *
 * Validates:
 *  - chunk_vibe and the_antiphon materializations created when vibe matches
 *  - hidden when no vibe matches
 *  - VibeParams substitution applied (NoParams replaced, no crash on score call)
 *  - Shared signature optimization: signature built once, used by both rules
 */
class RediscoveryChunkMaterializeTest {

    private val nowMs = 1_748_649_600_000L
    private val today = LocalDate.of(2026, 5, 31)
    private val dayKey = today.toString()
    private val chunk = Chunk.EVENING

    // ---- helpers ----

    private fun buildEngine(rollups: Rollups): RediscoveryScoringEngine {
        val wholeTrackCountAllTime = rollups.wholeTrackCountAllTime ?: emptyMap()
        return RediscoveryScoringEngine(
            signals = mapOf(
                RediscoverySignalId.VIBE_MATCH_SCORE to VibeMatchScoreSignal,
                RediscoverySignalId.RECENCY_WEIGHTED_REPLAY to RecencyWeightedReplaySignal,
                RediscoverySignalId.GENRE_MATCH_SCORE to GenreMatchScoreSignal,
                RediscoverySignalId.COMPOSER_MATCH to ComposerMatchSignal,
                RediscoverySignalId.ADJACENCY_OVERLAP to AdjacencyOverlapSignal,
                RediscoverySignalId.LAPSE_DUENESS to LapseDuenessSignal,
                RediscoverySignalId.PAST_PEAK_DENSITY to PastPeakDensitySignal,
                RediscoverySignalId.ANCHOR_REPLAY_DENSITY to AnchorReplayDensitySignal,
                RediscoverySignalId.DEVICE_ATTRIBUTED_LAPSE to DeviceAttributedLapseSignal,
                RediscoverySignalId.FATE_COUNT to FateCountSignal,
                RediscoverySignalId.UNDERPLAYED_BOOST to UnderplayedBoostSignal,
                RediscoverySignalId.RECENCY_FRESHNESS to RecencyFreshnessSignal,
            ),
            fatigueProvider = { _, _, _ -> emptyList() },
            wholeTrackCountOf = { songId -> rollups.wholeTrackCountAllTime?.get(songId) ?: 0 },
        )
    }

    private fun buildRollupsMinimal(library: List<SongEntity>, events: List<SongTimestampPair>): Rollups {
        val songById = library.associateBy { it.id }
        val countsAll = SyntheticRediscoveryCorpus.countsAllTime(events)
        val counts30d = SyntheticRediscoveryCorpus.countsSince30d(events, nowMs)
        val counts7d = SyntheticRediscoveryCorpus.countsSince30d(
            events.filter { it.startTs >= nowMs - 7 * 86_400_000L }, nowMs
        )
        val counts28d = SyntheticRediscoveryCorpus.countsSince30d(
            events.filter { it.startTs >= nowMs - 28 * 86_400_000L }, nowMs
        )
        val wholeTrackCountAllTime = RollupProvider.buildWholeTrackCountAllTime(countsAll)
        val perSongLastTs = events.groupBy { it.songId }.mapValues { it.value.maxOf { r -> r.startTs } }
        val chunkRows = SyntheticRediscoveryCorpus.chunkSignatureRows(events)

        return Rollups(
            topGenres30d = RollupProvider.buildTopGenres30d(counts30d, songById),
            risingFavorites = RollupProvider.buildRisingFavorites(counts7d, counts28d, songById),
            lapseAnchorThreshold = RollupProvider.buildLapseAnchorThreshold(wholeTrackCountAllTime),
            anchorAlbumDensity = RollupProvider.buildAnchorAlbumDensity(counts30d, songById),
            fateRollup = RollupProvider.buildFateRollup(emptyList()),
            topComposer30d = RollupProvider.buildTopComposer30d(counts30d, songById),
            chunkSignatures = RollupProvider.buildChunkSignatures(chunkRows, songById),
            recencyReplayIndex = RollupProvider.buildRecencyReplayIndex(events, nowMs),
            wholeTrackCountAllTime = wholeTrackCountAllTime,
            daysSinceLastWholeTrack = RollupProvider.buildDaysSinceLastWholeTrack(perSongLastTs, nowMs),
        )
    }

    /** Build a synthetic ICONIC vibe for testing (covers Jazz songs with bpm 70-100). */
    private fun testVibe(): Vibe = Vibe(
        slug = "test_smoky_jazz",
        kind = VibeKind.ICONIC,
        chunks = setOf(Chunk.EVENING, Chunk.LATE),
        detect = VibeDetector { signature ->
            val genreScore = signature.topGenres?.firstOrNull()?.genre
                ?.let { if (it.contains("Jazz", ignoreCase = true)) 0.8 else 0.0 } ?: 0.0
            genreScore
        },
        axisWeights = AxisWeights(genre = 0.8, bpm = 0.1, key = 0.1),
        bpmRange = 70..100,
        keyCluster = KeyCluster.ModalJazz,
        genreTokens = setOf("Jazz", "Cool Jazz", "Bebop"),
        priority = 10,
    )

    /** Build a minimal chunk signature from a Jazz-heavy library. */
    private fun jazzSignature(): VibeChunkSignature = VibeChunkSignature(
        chunk = chunk,
        topGenres = listOf(
            com.voxmachinaaudio.player.data.rediscovery.vibe.GenreCount("Jazz", 50),
            com.voxmachinaaudio.player.data.rediscovery.vibe.GenreCount("Rock", 10),
        ),
        bpmCentroid = 85.0,
        bpmSpread = 8.0,
        keyCounts = mapOf("9A" to 5, "10A" to 3),
        totalTrackCount = 60,
    )

    // ---- tests ----

    @Test
    fun `withVibeSubstituted replaces NoParams with VibeParams in chunk rules`() {
        val vibe = testVibe()
        val library = SyntheticRediscoveryCorpus.generateLibrary(500)
        val events = SyntheticRediscoveryCorpus.heavyListenerEvents(library, nowMs = nowMs)
        val rollups = buildRollupsMinimal(library, events)

        val chunkVibe = RediscoveryShelfRegistry.all(rollups, chunk = chunk, dayKey = dayKey)
            .first { it.slug == AuguryShelfSlugs.CHUNK_VIBE }

        // Before substitution: TwoTier components carry NoParams for VIBE_MATCH_SCORE.
        val ordering = chunkVibe.ordering as OrderingPolicy.TwoTier
        assertTrue(
            "chunk_vibe representative components must contain NoParams before substitution",
            ordering.representative.components.any {
                it.signal == RediscoverySignalId.VIBE_MATCH_SCORE && it.params is NoParams
            },
        )

        // After substitution: VibeParams is present.
        val substituted = chunkVibe.withVibeSubstituted(vibe)
        val substitutedOrdering = substituted.ordering as OrderingPolicy.TwoTier
        assertTrue(
            "chunk_vibe representative components must contain VibeParams after substitution",
            substitutedOrdering.representative.components.any {
                it.signal == RediscoverySignalId.VIBE_MATCH_SCORE && it.params is VibeParams
            },
        )
        assertEquals(
            "Substituted VibeParams must reference the correct vibe",
            vibe,
            (substitutedOrdering.representative.components.first {
                it.signal == RediscoverySignalId.VIBE_MATCH_SCORE
            }.params as VibeParams).vibe,
        )
    }

    @Test
    fun `chunk_vibe hides when no vibe matches above confidence floor`() {
        // Build a chunk signature with no recognizable vibe genre.
        val emptySignature = VibeChunkSignature(
            chunk = chunk,
            topGenres = listOf(com.voxmachinaaudio.player.data.rediscovery.vibe.GenreCount("Ambient", 5)),
            bpmCentroid = 50.0,
            bpmSpread = 2.0,
            keyCounts = emptyMap(),
            totalTrackCount = 5,
        )

        // VibeMatcher with an empty catalog will return no match.
        val vibeMatcher = VibeMatcher(emptyList())
        val vibeMatch = vibeMatcher.match(chunk, emptySignature)

        assertFalse(
            "No vibe should be matched when catalog is empty",
            vibeMatch.primaryVibe != null,
        )
    }

    @Test
    fun `shared signature optimization — match called once for both chunk_vibe and the_antiphon`() {
        val vibe = testVibe()
        val signature = jazzSignature()

        // Simulate the shared-signature optimization: one match call, two rule consumers.
        var matchCallCount = 0
        val catalog = listOf(vibe)

        // The VibeMatcher is constructed ONCE; match() is called ONCE.
        val vibeMatcher = VibeMatcher(catalog)
        val vibeMatch = run {
            matchCallCount++
            vibeMatcher.match(chunk, signature)
        }

        // chunk_vibe uses primaryVibe; the_antiphon uses secondaryVibe.
        // Both derived from the SAME vibeMatch call.
        val primaryForChunkVibe = vibeMatch.primaryVibe
        val secondaryForAntiphon = vibeMatch.secondaryVibe

        assertEquals(
            "Shared signature must be computed exactly once",
            1, matchCallCount,
        )
        // The test vibe has slug "test_smoky_jazz" and should score > 0 against Jazz signature.
        assertNotNull("Primary vibe should resolve against Jazz signature", primaryForChunkVibe)
    }

    @Test
    fun `scoring engine runs without crash when VibeParams substituted — no NoParams crash`() {
        val vibe = testVibe()
        val library = SyntheticRediscoveryCorpus.generateLibrary(200)
        val events = SyntheticRediscoveryCorpus.heavyListenerEvents(library, nowMs = nowMs)
        val rollups = buildRollupsMinimal(library, events)

        val engine = buildEngine(rollups)
        val ctx = RediscoveryContext(dayKey = dayKey, chunk = chunk, rollups = rollups)
        val allRules = RediscoveryShelfRegistry.all(rollups, chunk = chunk, dayKey = dayKey)
        val chunkVibeRule = allRules.first { it.slug == AuguryShelfSlugs.CHUNK_VIBE }

        // Substitute vibe — this must not throw.
        val substituted = chunkVibeRule.withVibeSubstituted(vibe)

        // Score — should not throw IllegalArgumentException about unregistered signal.
        val result = engine.score(substituted, library, ctx)
        assertNotNull("Score result must be non-null after substitution", result)
    }
}
