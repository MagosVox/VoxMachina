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

package com.voxmachinaaudio.player.ui.augury

import com.voxmachinaaudio.player.data.rediscovery.copy.RediscoveryAuguryCopy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Unit tests for [AuguryDetailViewModel] explanation resolution (§10.3, §12 Gate 5).
 *
 * All tests delegate to [resolveAuguryExplanation] which is pure and requires no DAO.
 * DAO-dependent paths (song list loading) require an instrumented test environment.
 *
 * Axes covered:
 *  - All 8 card slugs resolve a non-empty explanation (pool ≥ 6 per Rite of the Knowing Auguries G2; was ≥4 under parent crusade §4.6.5).
 *  - Rotation activates on day 30 (ChronoUnit.DAYS.between == AUGURY_TEACHING_PERIOD_DAYS).
 *  - Rotation is dayKey-seeded and differs across days.
 *  - Rotation uses "explanation" surface salt, not "subtitle" salt.
 */
class AuguryDetailViewModelTest {

    // ---- All slugs resolve non-empty explanation ----

    @Test
    fun `chunk_vibe explanation is non-empty`() {
        assertExplanationNonEmpty("chunk_vibe")
    }

    @Test
    fun `the_antiphon explanation is non-empty`() {
        assertExplanationNonEmpty("the_antiphon")
    }

    @Test
    fun `the_fated explanation is non-empty`() {
        assertExplanationNonEmpty("the_fated")
    }

    @Test
    fun `from_same_shelf explanation is non-empty`() {
        assertExplanationNonEmpty("from_same_shelf")
    }

    @Test
    fun `by_the_same_hand explanation is non-empty`() {
        assertExplanationNonEmpty("by_the_same_hand")
    }

    @Test
    fun `lapsed_beloveds explanation is non-empty`() {
        assertExplanationNonEmpty("lapsed_beloveds")
    }

    @Test
    fun `the_forges_wager explanation is non-empty`() {
        assertExplanationNonEmpty("the_forges_wager")
    }

    @Test
    fun `the_genre_codex explanation is non-empty`() {
        assertExplanationNonEmpty("the_genre_codex")
    }

    // ---- All 8 pools have ≥ 6 variants (Rite of the Knowing Auguries G2 — was ≥4 under §4.6.5) ----

    @Test
    fun `all explanation pools have at least 6 variants`() {
        val pools = mapOf(
            "chunk_vibe" to RediscoveryAuguryCopy.CardExplanations.chunkVibe,
            "the_antiphon" to RediscoveryAuguryCopy.CardExplanations.theAntiphon,
            "the_fated" to RediscoveryAuguryCopy.CardExplanations.theFated,
            "from_same_shelf" to RediscoveryAuguryCopy.CardExplanations.fromSameShelf,
            "by_the_same_hand" to RediscoveryAuguryCopy.CardExplanations.byTheSameHand,
            "lapsed_beloveds" to RediscoveryAuguryCopy.CardExplanations.lapsedBeloveds,
            "the_forges_wager" to RediscoveryAuguryCopy.CardExplanations.theForgesWager,
            "the_genre_codex" to RediscoveryAuguryCopy.CardExplanations.theGenreCodex,
        )
        pools.forEach { (slug, pool) ->
            assertTrue("$slug explanation pool must have ≥ 6 variants; has ${pool.size}", pool.size >= 6)
        }
    }

    // ---- Rotation boundary ----

    @Test
    fun `explanation uses variant 0 on day before rotation boundary`() {
        // Teaching period: < 30 days. Day 29 (distance=29) is still within.
        val pool = RediscoveryAuguryCopy.CardExplanations.theFated
        val result = resolveAuguryExplanation(
            slug = "the_fated",
            dayKey = "2026-06-29",   // 29 days after 2026-05-31
            firstRenderDayKey = "2026-05-31",
        )
        assertEquals("variant 0 on day 29", pool[0], result)
    }

    @Test
    fun `explanation rotation fires on day 30 (distance == TEACHING_PERIOD_DAYS)`() {
        val pool = RediscoveryAuguryCopy.CardExplanations.theFated
        val dayKey = "2026-06-30"   // exactly 30 days after 2026-05-31
        val firstRenderDayKey = "2026-05-31"

        val result = resolveAuguryExplanation(
            slug = "the_fated",
            dayKey = dayKey,
            firstRenderDayKey = firstRenderDayKey,
        )

        val expectedIdx = ((dayKey.hashCode() + "the_fated".hashCode() + "explanation".hashCode()) and Int.MAX_VALUE) % pool.size
        assertEquals(pool[expectedIdx], result)
    }

    @Test
    fun `explanation rotation is deterministic for same dayKey`() {
        val result1 = resolveAuguryExplanation("the_fated", "2026-07-15", "2026-05-31")
        val result2 = resolveAuguryExplanation("the_fated", "2026-07-15", "2026-05-31")
        assertEquals(result1, result2)
    }

    @Test
    fun `explanation rotation produces different results across multiple days`() {
        // Verify that multiple days in rotation produce at least 2 distinct explanations
        val pool = RediscoveryAuguryCopy.CardExplanations.theFated
        if (pool.size < 2) return // trivially satisfied with pool size 1; skip

        // Sample 30 days in the rotation window (day 30+)
        val seen = (0..29).map { offset ->
            val dayKey = "2026-08-${(1 + offset).toString().padStart(2, '0')}"
            resolveAuguryExplanation("the_fated", dayKey, "2026-05-31")
        }.toSet()

        assertTrue("Rotation must produce multiple variants over 30 days", seen.size > 1)
    }

    // ---- Helpers ----

    private fun assertExplanationNonEmpty(slug: String) {
        val result = resolveAuguryExplanation(
            slug = slug,
            dayKey = "2026-05-31",
            firstRenderDayKey = "2026-05-31",
        )
        assertTrue("Explanation for $slug must be non-empty", result.isNotBlank())
    }
}
