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
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Substrate-enforcement tests for [RediscoveryShelfRegistry.slugRefreshMap] and
 * [RediscoveryShelfRegistry.slugChunkPairsForChunk] (Adnector A4 fix, 2026-05-31).
 *
 * Prior to this seam the `AuguryShelfViewModel.buildCardStates` function hand-listed
 * the slug+chunk pairs inline — one line per card, hardcoded chunk-name vs empty
 * sentinel. That made the slug-chunk-pair contract a cascade-grep obligation rather
 * than a substrate-derived fact: adding a 9th card would have been silently dropped
 * from the materializer reader query if the inline list was not updated in lockstep
 * with the registry's `Refresh` declaration.
 *
 * These tests are the substrate-enforcement guard: the map must contain every
 * [AuguryShelfSlugs.ACTIVE_SLUGS] slug exactly once, and its value must match the
 * rule function's own `refresh = ...` declaration at the registry-source seam.
 *
 * Add a 9th card → forget to add a `slugRefreshMap` entry → this test fails at
 * `slugRefreshMap covers exactly ACTIVE_SLUGS`. Add a 9th card with wrong refresh
 * cadence → `slugRefreshMap matches each rule's declared refresh` catches it.
 */
class RediscoveryShelfRegistrySlugChunkPairTest {

    /** Cohort-bearing rollup fixture so all 8 conditionally-present rules are included. */
    private val activeFixture: Rollups = Rollups(
        topComposer30d = "Ralph Vaughan Williams",
        fateRollup = FateRollupData(
            perSongFateCount = emptyMap(),
            topFateCountInLibrary = 5,
        ),
        anchorAlbumDensity = AnchorAlbumDensityData(
            topAnchorAlbumCount = 0,
            anchorAlbumDensities = emptyMap(),
        ),
    )

    // ---- A4 invariants on slugRefreshMap ----

    @Test
    fun `slugRefreshMap covers exactly ACTIVE_SLUGS — no missing, no extra`() {
        val mapKeys = RediscoveryShelfRegistry.slugRefreshMap.keys
        assertEquals(
            "slugRefreshMap keys must equal AuguryShelfSlugs.ACTIVE_SLUGS exactly. " +
                "Missing: ${AuguryShelfSlugs.ACTIVE_SLUGS - mapKeys} ; " +
                "Extra: ${mapKeys - AuguryShelfSlugs.ACTIVE_SLUGS}",
            AuguryShelfSlugs.ACTIVE_SLUGS,
            mapKeys,
        )
    }

    @Test
    fun `slugRefreshMap matches each rule's declared refresh`() {
        // Construct the active rule list with a cohort-bearing fixture so all 8 rules
        // are returned. Compare each rule's own `refresh` field with the map.
        val rules = RediscoveryShelfRegistry.all(activeFixture, chunk = Chunk.EVENING, dayKey = "2026-05-31")
        val mismatches = mutableListOf<String>()
        rules.forEach { rule ->
            val declared = RediscoveryShelfRegistry.slugRefreshMap[rule.slug]
            if (declared == null) {
                mismatches += "rule '${rule.slug}' has no entry in slugRefreshMap"
            } else if (declared != rule.refresh) {
                mismatches += "rule '${rule.slug}' declares refresh=${rule.refresh} " +
                    "but slugRefreshMap says $declared"
            }
        }
        assertTrue(
            "slugRefreshMap must mirror each rule's `refresh = ...` declaration. " +
                "Mismatches:\n${mismatches.joinToString("\n")}",
            mismatches.isEmpty(),
        )
    }

    // ---- slugChunkPairsForChunk derivation ----

    @Test
    fun `slugChunkPairsForChunk returns ACTIVE_SLUGS keyed pairs`() {
        val pairs = RediscoveryShelfRegistry.slugChunkPairsForChunk(Chunk.EVENING)
        assertEquals(
            "slugChunkPairsForChunk must return one entry per ACTIVE_SLUGS slug",
            AuguryShelfSlugs.ACTIVE_SLUGS,
            pairs.map { it.first }.toSet(),
        )
        assertEquals(
            "slugChunkPairsForChunk must not duplicate slugs",
            pairs.size,
            pairs.map { it.first }.toSet().size,
        )
    }

    @Test
    fun `slugChunkPairsForChunk routes CHUNK_TRANSITION rules to chunk name`() {
        val pairs = RediscoveryShelfRegistry.slugChunkPairsForChunk(Chunk.LATE).toMap()
        assertEquals("CHUNK_TRANSITION chunk_vibe must carry chunk name", "LATE", pairs[AuguryShelfSlugs.CHUNK_VIBE])
        assertEquals("CHUNK_TRANSITION the_antiphon must carry chunk name", "LATE", pairs[AuguryShelfSlugs.THE_ANTIPHON])
    }

    @Test
    fun `slugChunkPairsForChunk routes DAILY rules to empty sentinel`() {
        val pairs = RediscoveryShelfRegistry.slugChunkPairsForChunk(Chunk.LATE).toMap()
        val dailySlugs = listOf(
            AuguryShelfSlugs.THE_FATED,
            AuguryShelfSlugs.FROM_SAME_SHELF,
            AuguryShelfSlugs.BY_THE_SAME_HAND,
            AuguryShelfSlugs.LAPSED_BELOVEDS,
            AuguryShelfSlugs.THE_FORGES_WAGER,
            AuguryShelfSlugs.THE_GENRE_CODEX,
        )
        dailySlugs.forEach { slug ->
            assertEquals(
                "DAILY rule '$slug' must carry empty-string sentinel (§4.5, §13 call 46)",
                "",
                pairs[slug],
            )
        }
    }

    @Test
    fun `slugChunkPairsForChunk varies by chunk for CHUNK_TRANSITION rules only`() {
        val pairsDawn = RediscoveryShelfRegistry.slugChunkPairsForChunk(Chunk.DAWN).toMap()
        val pairsLate = RediscoveryShelfRegistry.slugChunkPairsForChunk(Chunk.LATE).toMap()
        assertEquals("DAWN", pairsDawn[AuguryShelfSlugs.CHUNK_VIBE])
        assertEquals("LATE", pairsLate[AuguryShelfSlugs.CHUNK_VIBE])
        // DAILY rules should be chunk-invariant.
        assertEquals(pairsDawn[AuguryShelfSlugs.THE_FATED], pairsLate[AuguryShelfSlugs.THE_FATED])
        assertEquals(pairsDawn[AuguryShelfSlugs.THE_GENRE_CODEX], pairsLate[AuguryShelfSlugs.THE_GENRE_CODEX])
    }
}
