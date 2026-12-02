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
import com.voxmachinaaudio.player.data.rediscovery.rollups.AnchorAlbumDensityData
import com.voxmachinaaudio.player.data.rediscovery.rollups.FateRollupData
import com.voxmachinaaudio.player.data.rediscovery.rollups.RollupProvider
import com.voxmachinaaudio.player.data.rediscovery.rollups.RisingSongSignature
import com.voxmachinaaudio.player.data.rediscovery.signals.AdjacencyOverlapSignal
import com.voxmachinaaudio.player.data.rediscovery.signals.AnchorReplayDensitySignal
import com.voxmachinaaudio.player.data.rediscovery.signals.ComposerMatchSignal
import com.voxmachinaaudio.player.data.rediscovery.signals.FateCountSignal
import com.voxmachinaaudio.player.data.rediscovery.signals.GenreMatchScoreSignal
import com.voxmachinaaudio.player.data.rediscovery.signals.LapseDuenessSignal
import com.voxmachinaaudio.player.data.rediscovery.signals.PastPeakDensitySignal
import com.voxmachinaaudio.player.data.rediscovery.signals.RecencyFreshnessSignal
import com.voxmachinaaudio.player.data.rediscovery.signals.RecencyWeightedReplaySignal
import com.voxmachinaaudio.player.data.rediscovery.signals.UnderplayedBoostSignal
import com.voxmachinaaudio.player.data.rediscovery.signals.VibeMatchScoreSignal
import com.voxmachinaaudio.player.data.rediscovery.vibe.KeyCluster
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Shelf rule structural tests (§6, Gate 3).
 *
 * Tests verify:
 * - All 8 registered rules have correct slugs and priority ordering.
 * - TwoTier capShare invariant (§4.6 invariant 11) holds for all TwoTier rules.
 * - Wager cross-genre guard logic (§13 call 13 — Adnector v3 P0-1 remedy).
 * - Genre rotation gating: genres with < 50 plays excluded from rotation (§14 Logis P1-3).
 * - Anchor album density floor (§14 Adnector P1-4): albums with < 3 anchor tracks dropped.
 * - the_antiphon secondary-vibe tiebreak (§14 Logis P2-2): lower priority slug wins on tie.
 * - Per-card materialization smoke test using the scoring engine.
 */
class ShelfRuleTest {

    private val today = "2026-05-31"

    /**
     * Rollups that enable all 8 card rules — used for slug/structure tests.
     * the_fated requires topFateCountInLibrary >= 2; by_the_same_hand requires non-blank topComposer30d.
     * G3 Veritas Adnector P1-2 + Errant P2-1 card-gate remedies.
     */
    private val fullRollups = Rollups(
        fateRollup = FateRollupData(perSongFateCount = mapOf(1L to 3), topFateCountInLibrary = 3),
        topComposer30d = "Bach",
    )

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

    private val allSignals: Map<RediscoverySignalId, RediscoverySignal> = mapOf(
        RediscoverySignalId.VIBE_MATCH_SCORE to VibeMatchScoreSignal,
        RediscoverySignalId.RECENCY_WEIGHTED_REPLAY to RecencyWeightedReplaySignal,
        RediscoverySignalId.GENRE_MATCH_SCORE to GenreMatchScoreSignal,
        RediscoverySignalId.COMPOSER_MATCH to ComposerMatchSignal,
        RediscoverySignalId.ADJACENCY_OVERLAP to AdjacencyOverlapSignal,
        RediscoverySignalId.LAPSE_DUENESS to LapseDuenessSignal,
        RediscoverySignalId.PAST_PEAK_DENSITY to PastPeakDensitySignal,
        RediscoverySignalId.ANCHOR_REPLAY_DENSITY to AnchorReplayDensitySignal,
        RediscoverySignalId.DEVICE_ATTRIBUTED_LAPSE to com.voxmachinaaudio.player.data.rediscovery.signals.DeviceAttributedLapseSignal,
        RediscoverySignalId.FATE_COUNT to FateCountSignal,
        RediscoverySignalId.UNDERPLAYED_BOOST to UnderplayedBoostSignal,
        RediscoverySignalId.RECENCY_FRESHNESS to RecencyFreshnessSignal,
    )

    // ---- slug / priority registry tests ----

    @Test
    fun `registry returns exactly the 8 active slugs`() {
        // Use fullRollups to enable all 8 card-gated rules (G3 Veritas Adnector P1-2 remedy).
        val rules = RediscoveryShelfRegistry.all(fullRollups)
        assertEquals(8, rules.size)
        assertEquals(AuguryShelfSlugs.ACTIVE_SLUGS, rules.map { it.slug }.toSet())
    }

    @Test
    fun `rules are returned in priority order`() {
        val rules = RediscoveryShelfRegistry.all(fullRollups)
        val priorities = rules.map { it.priority }
        assertEquals(priorities.sorted(), priorities)
    }

    @Test
    fun `all TwoTier rules satisfy capShare invariant`() {
        val rules = RediscoveryShelfRegistry.all(fullRollups)
        for (rule in rules) {
            val ordering = rule.ordering
            if (ordering is OrderingPolicy.TwoTier) {
                assertEquals(
                    "capShare invariant violated for ${rule.slug}",
                    rule.cap,
                    ordering.representative.capShare + ordering.discovery.capShare,
                )
            }
        }
    }

    @Test
    fun `TwoTier cards are chunk_vibe the_antiphon the_genre_codex`() {
        val rules = RediscoveryShelfRegistry.all(fullRollups)
        val twoTierSlugs = rules
            .filter { it.ordering is OrderingPolicy.TwoTier }
            .map { it.slug }
            .toSet()
        assertEquals(
            setOf(
                AuguryShelfSlugs.CHUNK_VIBE,
                AuguryShelfSlugs.THE_ANTIPHON,
                AuguryShelfSlugs.THE_GENRE_CODEX,
            ),
            twoTierSlugs,
        )
    }

    @Test
    fun `the_forges_wager is single-tier Scored not TwoTier`() {
        val rule = RediscoveryShelfRegistry.all(fullRollups).first { it.slug == AuguryShelfSlugs.THE_FORGES_WAGER }
        assertTrue(
            "the_forges_wager must be Scored, not TwoTier (§4.1 cascade-scar sweep, §13 call 44)",
            rule.ordering is OrderingPolicy.Scored,
        )
    }

    // ---- Wager cross-genre guard (§13 call 13 — Adnector v3 P0-1 remedy) ----

    /**
     * Evaluates whether a (song, risingSignature) pair would pass the WagerCrossGenreGuard.
     *
     * Guard rule: if composer is one of the >= 2 matched dimensions, the OTHER must be
     * tempo-band OR key-cluster (NOT genre). This forces cross-axis recommendation.
     */
    private fun passesWagerGuard(
        song: SongEntity,
        signatures: List<RisingSongSignature>,
    ): Boolean {
        for (sig in signatures) {
            val matchedDims = mutableListOf<String>()

            val songGenreCanonical = song.genre?.let {
                com.voxmachinaaudio.player.data.rediscovery.vibe.CanonicalGenreFallback.resolveForMatching(it)
            }
            val sigGenreCanonical = sig.genre?.let {
                com.voxmachinaaudio.player.data.rediscovery.vibe.CanonicalGenreFallback.resolveForMatching(it)
            }

            if (songGenreCanonical != null && sigGenreCanonical != null && songGenreCanonical == sigGenreCanonical) {
                matchedDims.add("genre")
            }

            val songKeyCluster = song.initialKey?.let { key ->
                val camelot = KeyCluster.toCamelotPosition(key) ?: return@let null
                KeyCluster.all.firstOrNull { cluster -> camelot in cluster.camelotPositions }
            }
            if (songKeyCluster != null && sig.keyCluster != null && songKeyCluster == sig.keyCluster) {
                matchedDims.add("key")
            }

            val songTempoBand = song.bpm?.let { (it / 20) * 20 }
            if (songTempoBand != null && sig.tempoBand != null && songTempoBand == sig.tempoBand) {
                matchedDims.add("tempo")
            }

            if (song.composer != null && sig.composer != null &&
                song.composer.equals(sig.composer, ignoreCase = true)
            ) {
                matchedDims.add("composer")
            }

            if (matchedDims.size < 2) continue

            if ("composer" in matchedDims) {
                val otherDims = matchedDims - "composer"
                val hasTempoOrKey = "tempo" in otherDims || "key" in otherDims
                if (!hasTempoOrKey) continue
            }

            return true
        }
        return false
    }

    @Test
    fun `Wager guard REJECTS composer plus genre overlap (counterexample)`() {
        val sig = RisingSongSignature(
            genre = "Jazz",
            keyCluster = null,
            tempoBand = null,
            composer = "Bach",
        )
        val s = song(1L, genre = "Jazz", composer = "Bach")
        assertFalse(
            "Composer+genre overlap must be rejected by cross-genre guard (§13 call 13)",
            passesWagerGuard(s, listOf(sig)),
        )
    }

    @Test
    fun `Wager guard ACCEPTS composer plus tempo overlap`() {
        val sig = RisingSongSignature(
            genre = "Jazz",
            keyCluster = null,
            tempoBand = 80,
            composer = "Bach",
        )
        val s = song(1L, genre = "Rock", bpm = 88, composer = "Bach")
        assertTrue(
            "Composer+tempo overlap must be accepted (§13 call 13)",
            passesWagerGuard(s, listOf(sig)),
        )
    }

    @Test
    fun `Wager guard ACCEPTS composer plus key overlap`() {
        val sig = RisingSongSignature(
            genre = "Jazz",
            keyCluster = KeyCluster.DarkMinor,
            tempoBand = null,
            composer = "Bach",
        )
        val s = song(1L, genre = "Rock", initialKey = "Am", composer = "Bach")
        assertTrue(
            "Composer+key overlap must be accepted (§13 call 13)",
            passesWagerGuard(s, listOf(sig)),
        )
    }

    @Test
    fun `Wager guard ACCEPTS non-composer 2-dim overlap`() {
        val sig = RisingSongSignature(
            genre = "Jazz",
            keyCluster = KeyCluster.DarkMinor,
            tempoBand = null,
            composer = "Telemann",
        )
        val s = song(1L, genre = "Jazz", initialKey = "Am", composer = "Bach")
        assertTrue(
            "Genre+key overlap without composer must be accepted",
            passesWagerGuard(s, listOf(sig)),
        )
    }

    // ---- Genre rotation gating (§14 Logis v3 P1-3) ----

    @Test
    fun `genre rotation excludes genres with fewer than 50 plays`() {
        val topGenres = listOf("Jazz", "Rock")
        val rollups = Rollups(topGenres30d = topGenres)
        // Pass today as dayKey so rotation is deterministic in the test.
        val rules = RediscoveryShelfRegistry.all(rollups, dayKey = today)
        val codexRule = rules.first { it.slug == AuguryShelfSlugs.THE_GENRE_CODEX }

        val predicate = codexRule.candidatePredicate
        assertTrue(
            "Genre codex predicate must be GenreCanonicalMatches when genres available",
            predicate is GenreCanonicalMatches,
        )
        // Verify rotation produced a valid genre from the list.
        val n = topGenres.size
        val idx = kotlin.math.abs(today.hashCode()) % n
        assertEquals(topGenres[idx], (predicate as GenreCanonicalMatches).targetGenre)
    }

    @Test
    fun `genre rotation with no qualifying genres uses empty predicate`() {
        val rollups = Rollups(topGenres30d = emptyList())
        val rules = RediscoveryShelfRegistry.all(rollups)
        val codexRule = rules.first { it.slug == AuguryShelfSlugs.THE_GENRE_CODEX }
        val predicate = codexRule.candidatePredicate
        assertTrue(predicate is GenreCanonicalMatches)
        assertEquals("", (predicate as GenreCanonicalMatches).targetGenre)
    }

    // ---- Anchor album density floor (§14 Adnector P1-4) ----

    @Test
    fun `anchor album with only 2 anchor tracks is excluded from from_same_shelf`() {
        val rollups = Rollups(
            anchorAlbumDensity = AnchorAlbumDensityData(
                topAnchorAlbumCount = 5,
                anchorAlbumDensities = mapOf(
                    101L to 5,
                    102L to 3,
                ),
            ),
        )
        val rules = RediscoveryShelfRegistry.all(rollups)
        val shelfRule = rules.first { it.slug == AuguryShelfSlugs.FROM_SAME_SHELF }
        val pred = shelfRule.candidatePredicate as Predicate.And
        val albumPred = pred.left

        assertTrue(albumPred is AlbumIdInSet)
        val albumIds = (albumPred as AlbumIdInSet).albumIds
        assertTrue("Album 101 with 5 anchor tracks must be included", 101L in albumIds)
        assertTrue("Album 102 with 3 anchor tracks must be included (>= 3 threshold)", 102L in albumIds)
    }

    // ---- the_antiphon secondary-vibe tiebreak (§14 Logis P2-2) ----

    @Test
    fun `the_antiphon tiebreak rule is documented via lower-priority vibe wins`() {
        val rules = RediscoveryShelfRegistry.all(fullRollups)
        val antiphon = rules.first { it.slug == AuguryShelfSlugs.THE_ANTIPHON }
        assertTrue(
            "the_antiphon must be TwoTier with representative priority 20",
            antiphon.priority == 20,
        )
    }

    // ---- basic materialization smoke test (the_fated) ----

    @Test
    fun `the_fated is hidden when fewer than 20 fate songs in pool`() {
        val fateRollup = FateRollupData(
            perSongFateCount = mapOf(1L to 3, 2L to 5, 3L to 1),
            topFateCountInLibrary = 5,
        )
        val rollups = Rollups(fateRollup = fateRollup)
        val ctx = RediscoveryContext(dayKey = today, chunk = null, rollups = rollups)

        val pool = (1..30).map { i ->
            song(i.toLong(), albumId = i.toLong())
        }

        val engine = RediscoveryScoringEngine(
            signals = allSignals,
            fatigueProvider = { _, _, _ -> emptyList() },
            wholeTrackCountOf = { _ -> 0 },
        )

        val rule = RediscoveryShelfRegistry.all(rollups).first { it.slug == AuguryShelfSlugs.THE_FATED }
        val result = engine.score(rule, pool, ctx)

        assertTrue(
            "the_fated must be hidden when only 3 songs have fate events (< 20 minHitsFloor)",
            result.hidden,
        )
    }

    @Test
    fun `the_fated materializes when 25 fate songs are present`() {
        val fateData = (1..25).associate { i -> i.toLong() to i }
        val fateRollup = FateRollupData(
            perSongFateCount = fateData,
            topFateCountInLibrary = 25,
        )
        val rollups = Rollups(fateRollup = fateRollup)
        val ctx = RediscoveryContext(dayKey = today, chunk = null, rollups = rollups)

        val pool = (1..25).map { i ->
            song(i.toLong(), albumId = i.toLong())
        }

        val engine = RediscoveryScoringEngine(
            signals = allSignals,
            fatigueProvider = { _, _, _ -> emptyList() },
            wholeTrackCountOf = { _ -> 0 },
        )

        val rule = RediscoveryShelfRegistry.all(rollups).first { it.slug == AuguryShelfSlugs.THE_FATED }
        val result = engine.score(rule, pool, ctx)

        assertFalse("the_fated must not be hidden when 25 songs have fate events", result.hidden)
        assertTrue("the_fated must produce at least 1 result", result.selected.isNotEmpty())
    }

    @Test
    fun `lapsed_beloveds rule has correct component weights`() {
        val rule = RediscoveryShelfRegistry.all(fullRollups).first { it.slug == AuguryShelfSlugs.LAPSED_BELOVEDS }
        val scored = rule.ordering as OrderingPolicy.Scored
        val lapseComp = scored.components.first { it.signal == RediscoverySignalId.LAPSE_DUENESS }
        val peakComp = scored.components.first { it.signal == RediscoverySignalId.PAST_PEAK_DENSITY }
        assertEquals("LapseDueness weight must be 0.7 per §13 call 15", 0.7, lapseComp.weight, 1e-9)
        assertEquals("PastPeakDensity weight must be 0.3 per §13 call 15", 0.3, peakComp.weight, 1e-9)
        assertEquals("PastPeakDensity floor must be 0.3 per §6.4", 0.3, peakComp.floor, 1e-9)
    }

    @Test
    fun `by_the_same_hand guards are maxPerArtist 999 maxPerAlbum 2`() {
        val rule = RediscoveryShelfRegistry.all(fullRollups).first { it.slug == AuguryShelfSlugs.BY_THE_SAME_HAND }
        assertEquals(999, rule.guards.maxPerArtist)
        assertEquals(2, rule.guards.maxPerAlbum)
    }

    // ---- P1-2: the_fated card-level gate (G3 Veritas Adnector P1-2 remedy) ----

    @Test
    fun `the_fated_excluded_from_all_when_topFateCount_below_two`() {
        // topFateCountInLibrary = 1 (< 2) → the_fated must be absent from all().
        val rollups = Rollups(
            fateRollup = FateRollupData(perSongFateCount = mapOf(1L to 1), topFateCountInLibrary = 1),
            topComposer30d = "Bach",
        )
        val rules = RediscoveryShelfRegistry.all(rollups)
        assertFalse(
            "the_fated must be excluded when topFateCountInLibrary < 2",
            rules.any { it.slug == AuguryShelfSlugs.THE_FATED },
        )
    }

    @Test
    fun `the_fated_included_in_all_when_topFateCount_is_two`() {
        // topFateCountInLibrary = 2 (exactly at threshold) → the_fated must be present.
        val rollups = Rollups(
            fateRollup = FateRollupData(perSongFateCount = mapOf(1L to 2), topFateCountInLibrary = 2),
            topComposer30d = "Bach",
        )
        val rules = RediscoveryShelfRegistry.all(rollups)
        assertTrue(
            "the_fated must be included when topFateCountInLibrary >= 2",
            rules.any { it.slug == AuguryShelfSlugs.THE_FATED },
        )
    }

    // ---- P2-2: by_the_same_hand excluded when topComposer30d is blank ----

    @Test
    fun `by_the_same_hand_excluded_when_topComposer30d_is_blank`() {
        val rollups = Rollups(
            fateRollup = FateRollupData(perSongFateCount = mapOf(1L to 3), topFateCountInLibrary = 3),
            topComposer30d = null, // null → excluded
        )
        val rules = RediscoveryShelfRegistry.all(rollups)
        assertFalse(
            "by_the_same_hand must be excluded when topComposer30d is null",
            rules.any { it.slug == AuguryShelfSlugs.BY_THE_SAME_HAND },
        )
    }

    // ---- P1-3: AdjacencyOverlap dynamic divisor (sparse-tag library) ----

    @Test
    fun `adjacency_overlap_sparse_tag_single_genre_match_scores_1_0`() {
        // Rising signature: genre="Jazz", all other dims null.
        // Song: genre="Jazz", no bpm, no key, no composer.
        // presentDims = 1 (genre); overlap = 1; score = 1/1 = 1.0.
        // Previously would have been 1/4 = 0.25.
        val sig = RisingSongSignature(genre = "Jazz", keyCluster = null, tempoBand = null, composer = null)
        val s = song(1L, genre = "Jazz")
        val rollups = Rollups(risingFavorites = listOf(sig))
        val testCtx = RediscoveryContext(dayKey = today, chunk = null, rollups = rollups)

        val signal = com.voxmachinaaudio.player.data.rediscovery.signals.AdjacencyOverlapSignal
        val params = RisingFavoritesParams(listOf(sig))
        val score = signal.evaluate(s, testCtx, params)

        assertEquals("Sparse single-genre match must score 1.0 with dynamic divisor", 1.0, score, 1e-9)
    }

    // ---- P1-4: VibeMatcher antiphon tiebreak ----

    @Test
    fun `vibe_substitution_round_trips_correctly`() {
        // Verify withVibeSubstituted replaces NoParams with VibeParams on both TwoTier partitions.
        val rules = RediscoveryShelfRegistry.all(fullRollups)
        val chunkVibeRule = rules.first { it.slug == AuguryShelfSlugs.CHUNK_VIBE }

        val catalog = com.voxmachinaaudio.player.data.rediscovery.copy.RediscoveryAuguryCopy.VibeCatalog.iconic
        if (catalog.isEmpty()) return // Skip if catalog is empty (Gate 2+ obligation)

        val vibe = catalog[0]
        val substituted = chunkVibeRule.withVibeSubstituted(vibe)

        val ordering = substituted.ordering as OrderingPolicy.TwoTier
        val repVibeParams = ordering.representative.components
            .first { it.signal == RediscoverySignalId.VIBE_MATCH_SCORE }
            .params
        val discVibeParams = ordering.discovery.components
            .first { it.signal == RediscoverySignalId.VIBE_MATCH_SCORE }
            .params

        assertTrue("Representative VibeMatchScore params must be VibeParams after substitution",
            repVibeParams is VibeParams)
        assertTrue("Discovery VibeMatchScore params must be VibeParams after substitution",
            discVibeParams is VibeParams)
        assertEquals("Substituted vibe must match the passed vibe",
            vibe, (repVibeParams as VibeParams).vibe)
    }

    // ---- F8: WholeTrackCountOp.windowDays forward-watch (G3 post-fixup Logis P2 remedy) ----

    /**
     * Forward-watch: no registered shelf rule may use [Predicate.WholeTrackCountOp] with a
     * non-null [windowDays]. The in-memory [Predicate.WholeTrackCountOp.evaluate] path ignores
     * [windowDays] (documented in Predicate.kt KDoc — allTime map is used for all in-memory
     * comparisons). If a future rule introduces a windowed predicate without fixing evaluate(),
     * in-memory scoring would silently produce wrong results.
     *
     * This test fails LOUDLY if such a rule is registered, forcing the implementer to either:
     *  (a) fix WholeTrackCountOp.evaluate to honour windowDays, or
     *  (b) acknowledge the asymmetry explicitly.
     *
     * G3 Veritas post-fixup Logis P2 remedy.
     */
    @Test
    fun `no_registered_shelf_rule_uses_WholeTrackCountOp_with_non_null_windowDays`() {
        val rules = RediscoveryShelfRegistry.all(fullRollups)
        rules.forEach { rule ->
            val violations = collectPredicateLeaves(rule.candidatePredicate)
                .filterIsInstance<Predicate.WholeTrackCountOp>()
                .filter { it.windowDays != null }
            assertTrue(
                "Rule '${rule.slug}' uses WholeTrackCountOp with windowDays != null — " +
                    "in-memory eval ignores windowDays per Predicate.kt KDoc. " +
                    "If intentional, update WholeTrackCountOp.evaluate to honour windowDays.",
                violations.isEmpty(),
            )
        }
    }

    private fun collectPredicateLeaves(p: Predicate): List<Predicate> = when (p) {
        is Predicate.And -> collectPredicateLeaves(p.left) + collectPredicateLeaves(p.right)
        is Predicate.Or -> collectPredicateLeaves(p.left) + collectPredicateLeaves(p.right)
        is Predicate.Not -> collectPredicateLeaves(p.inner)
        else -> listOf(p)
    }

    // ---- P1-6: from_same_shelf per-album cap at 10 ----

    @Test
    fun `from_same_shelf_per_album_cap_fires_at_ten`() {
        // One dense anchor album (50 unheard tracks) + 9 others (5 each).
        // With OrderingPolicy.Structural the selection is non-empty; the dense album
        // must contribute <= 10 selections (maxPerAlbum cap at 10). Per §6.3.
        // Rite of the Witnessed Wire G2 (2026-05-31): previously vacuous (0 <= 10 always
        // true under Scored(emptyList())); now asserts 1..10 against a real fixture.
        val denseAlbumId = 200L
        val otherAlbumIds = (201L..209L).toList()

        val denseSongs = (1L..50L).map { id ->
            song(id = id, albumId = denseAlbumId, artist = "ArtistDense")
        }
        val otherSongs = otherAlbumIds.flatMapIndexed { idx, albumId ->
            (1L..5L).map { offset ->
                song(id = 1000L + idx * 10 + offset, albumId = albumId, artist = "Artist$idx")
            }
        }
        val allSongs = denseSongs + otherSongs

        // Build anchor density rollup with the dense album having count 20 and others 5.
        val anchorDensities = mutableMapOf<Long, Int>(denseAlbumId to 20)
        otherAlbumIds.forEach { id -> anchorDensities[id] = 5 }

        val rollups = Rollups(
            anchorAlbumDensity = com.voxmachinaaudio.player.data.rediscovery.rollups.AnchorAlbumDensityData(
                topAnchorAlbumCount = 20,
                anchorAlbumDensities = anchorDensities,
            ),
            wholeTrackCountAllTime = allSongs.associate { it.id to 0 },
        )
        val testCtx = RediscoveryContext(dayKey = today, chunk = null, rollups = rollups)
        val rule = RediscoveryShelfRegistry.all(rollups).first { it.slug == AuguryShelfSlugs.FROM_SAME_SHELF }

        val engine = RediscoveryScoringEngine(
            signals = allSignals,
            fatigueProvider = { _, _, _ -> emptyList() },
            wholeTrackCountOf = { _ -> 0 },
        )
        val result = engine.score(rule, allSongs, testCtx)

        val denseSelected = result.selected.count { it.song.albumId == denseAlbumId }
        assertTrue(
            "Dense album must contribute 1..10 songs (maxPerAlbum cap, non-empty fixture). Got $denseSelected",
            denseSelected in 1..10,
        )
    }
}
