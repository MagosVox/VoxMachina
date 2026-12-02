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

package com.voxmachinaaudio.player.data.rediscovery.vibe

import com.voxmachinaaudio.player.data.rediscovery.Chunk
import com.voxmachinaaudio.player.data.rediscovery.copy.RediscoveryAuguryCopy.VibeCatalog
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Integration tests for the Gate 2 VibeCatalog population (§7.3 starter catalog).
 *
 * Asserts structural invariants across the wired [VibeCatalog.iconic] and
 * [VibeCatalog.baseGenres] lists. These tests are the canonical Gate 2 acceptance
 * gate for catalog correctness — they fire before Veritas.
 */
class VibeCatalogIntegrationTest {

    /** Expected ICONIC vibe count per §7.3 starter catalog (19 unique instances). */
    private val expectedIconicCount = 19

    @Test
    fun `iconic vibes catalog is populated`() {
        assertTrue(
            "VibeCatalog.iconic must not be empty after Gate 2 wiring",
            VibeCatalog.iconic.isNotEmpty(),
        )
        assertEquals(
            "VibeCatalog.iconic must contain exactly $expectedIconicCount instances per §7.3",
            expectedIconicCount,
            VibeCatalog.iconic.size,
        )
    }

    @Test
    fun `base genre vibes catalog has one entry per BaseGenreFamily`() {
        assertEquals(
            "VibeCatalog.baseGenres.size must equal BaseGenreFamily.entries.size",
            BaseGenreFamily.entries.size,
            VibeCatalog.baseGenres.size,
        )
    }

    @Test
    fun `every iconic vibe has a subtitle pool of at least 24 variants`() {
        // Rite of the Knowing Auguries G2: pool floor raised ≥16 → ≥24 per §7.1.
        for (vibe in VibeCatalog.iconic) {
            val pool = VibeCatalog.subtitlePoolsBySlug[vibe.slug]
            assertTrue(
                "ICONIC vibe '${vibe.slug}' has no entry in subtitlePoolsBySlug",
                pool != null,
            )
            assertTrue(
                "ICONIC vibe '${vibe.slug}' subtitle pool has ${pool!!.size} entries — minimum 24 required",
                pool.size >= 24,
            )
        }
    }

    @Test
    fun `every base genre vibe has a subtitle pool of at least 24 variants`() {
        // Rite of the Knowing Auguries G2: pool floor raised ≥16 → ≥24 per §7.1.
        for (vibe in VibeCatalog.baseGenres) {
            val pool = VibeCatalog.subtitlePoolsBySlug[vibe.slug]
            assertTrue(
                "BASE_GENRE vibe '${vibe.slug}' has no entry in subtitlePoolsBySlug",
                pool != null,
            )
            assertTrue(
                "BASE_GENRE vibe '${vibe.slug}' subtitle pool has ${pool!!.size} entries — minimum 24 required",
                pool.size >= 24,
            )
        }
    }

    @Test
    fun `every iconic vibe slug is unique`() {
        val slugs = VibeCatalog.iconic.map { it.slug }
        val uniqueSlugs = slugs.toSet()
        assertEquals(
            "Duplicate slugs found in VibeCatalog.iconic: ${slugs.groupBy { it }.filter { it.value.size > 1 }.keys}",
            uniqueSlugs.size,
            slugs.size,
        )
    }

    @Test
    fun `every base genre vibe slug is unique`() {
        val slugs = VibeCatalog.baseGenres.map { it.slug }
        val uniqueSlugs = slugs.toSet()
        assertEquals(
            "Duplicate slugs found in VibeCatalog.baseGenres: ${slugs.groupBy { it }.filter { it.value.size > 1 }.keys}",
            uniqueSlugs.size,
            slugs.size,
        )
    }

    @Test
    fun `iconic and base genre slug sets are disjoint`() {
        val iconicSlugs = VibeCatalog.iconic.map { it.slug }.toSet()
        val baseSlugs = VibeCatalog.baseGenres.map { it.slug }.toSet()
        val overlap = iconicSlugs intersect baseSlugs
        assertTrue(
            "Slug overlap between iconic and base-genre catalogs: $overlap",
            overlap.isEmpty(),
        )
    }

    @Test
    fun `every iconic vibe declares kind ICONIC`() {
        for (vibe in VibeCatalog.iconic) {
            assertEquals(
                "Expected VibeKind.ICONIC for vibe '${vibe.slug}'",
                VibeKind.ICONIC,
                vibe.kind,
            )
        }
    }

    @Test
    fun `every base genre vibe declares kind BASE_GENRE`() {
        for (vibe in VibeCatalog.baseGenres) {
            assertEquals(
                "Expected VibeKind.BASE_GENRE for vibe '${vibe.slug}'",
                VibeKind.BASE_GENRE,
                vibe.kind,
            )
        }
    }

    @Test
    fun `every base genre vibe declares a baseGenreFamily`() {
        for (vibe in VibeCatalog.baseGenres) {
            assertTrue(
                "BASE_GENRE vibe '${vibe.slug}' must declare a non-null baseGenreFamily",
                vibe.baseGenreFamily != null,
            )
        }
    }

    @Test
    fun `base genre vibes cover all BaseGenreFamily enum entries`() {
        val coveredFamilies = VibeCatalog.baseGenres.mapNotNull { it.baseGenreFamily }.toSet()
        val allFamilies = BaseGenreFamily.entries.toSet()
        assertEquals(
            "Missing BaseGenreFamily coverage: ${allFamilies - coveredFamilies}",
            allFamilies,
            coveredFamilies,
        )
    }

    @Test
    fun `VibeMatcher runs against full catalog without throwing`() {
        val allVibes = VibeCatalog.all
        val matcher = VibeMatcher(allVibes)

        // Synthesize a representative chunk signature — all fields populated
        val signature = VibeChunkSignature(
            chunk = Chunk.EVENING,
            topGenres = listOf(
                GenreCount("Jazz", 60),
                GenreCount("Blues", 20),
                GenreCount("Soul", 20),
            ),
            bpmCentroid = 85.0,
            bpmSpread = 8.0,
            keyCounts = mapOf("8A" to 40, "9A" to 30, "7A" to 15, "6A" to 15),
            totalTrackCount = 100,
        )

        // Must not throw; result may or may not claim a primary vibe depending on scoring
        val result = matcher.match(Chunk.EVENING, signature)
        // Structural smoke: primaryScore must be in [0.0, 1.0] and secondaryScore in [0.0, 1.0]
        assertTrue(
            "VibeMatcher.match primaryScore must be in [0.0, 1.0], was ${result.primaryScore}",
            result.primaryScore in 0.0..1.0,
        )
        assertTrue(
            "VibeMatcher.match secondaryScore must be in [0.0, 1.0], was ${result.secondaryScore}",
            result.secondaryScore in 0.0..1.0,
        )
    }

    @Test
    fun `every iconic vibe priority is non-negative`() {
        for (vibe in VibeCatalog.iconic) {
            assertTrue(
                "ICONIC vibe '${vibe.slug}' has negative priority ${vibe.priority}",
                vibe.priority >= 0,
            )
        }
    }

    @Test
    fun `cross-chunk vibes have empty chunks set`() {
        // the_library_hour and hi_fi_devotional are declared cross-chunk (any chunk)
        val crossChunkSlugs = setOf(
            VibeCatalog.SLUG_THE_LIBRARY_HOUR,
            VibeCatalog.SLUG_HI_FI_DEVOTIONAL,
        )
        for (slug in crossChunkSlugs) {
            val vibe = VibeCatalog.iconic.firstOrNull { it.slug == slug }
            assertTrue("Cross-chunk vibe '$slug' missing from iconic catalog", vibe != null)
            assertTrue(
                "Cross-chunk vibe '$slug' must declare empty chunks set (any-chunk semantics)",
                vibe!!.chunks.isEmpty(),
            )
        }
    }

    @Test
    fun `coffee_jazz is listed in both DAWN and MORNING chunks`() {
        val coffeeJazz = VibeCatalog.iconic.firstOrNull { it.slug == VibeCatalog.SLUG_COFFEE_JAZZ }
        assertTrue("coffee_jazz must be present in iconic catalog", coffeeJazz != null)
        assertTrue(
            "coffee_jazz must include Chunk.DAWN",
            Chunk.DAWN in coffeeJazz!!.chunks,
        )
        assertTrue(
            "coffee_jazz must include Chunk.MORNING",
            Chunk.MORNING in coffeeJazz.chunks,
        )
    }

    @Test
    fun `late_night_lofi has minDimensionFloor of 2`() {
        val lofi = VibeCatalog.iconic.firstOrNull { it.slug == VibeCatalog.SLUG_LATE_NIGHT_LOFI }
        assertTrue("late_night_lofi must be present in iconic catalog", lofi != null)
        assertEquals(
            "late_night_lofi minDimensionFloor must be 2 — prevents ambient-only match without BPM",
            2,
            lofi!!.minDimensionFloor,
        )
    }
}
