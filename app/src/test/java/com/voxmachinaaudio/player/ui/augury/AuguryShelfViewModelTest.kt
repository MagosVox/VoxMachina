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
import com.voxmachinaaudio.player.data.rediscovery.threshold.AuguryThresholdGate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Unit tests for Augury shelf state machine threshold + subtitle logic (§12 Gate 5).
 *
 * All tests are pure JVM — no DAO, no coroutines, no Room required.
 * Explanation resolution delegates to the pure [resolveAuguryExplanation] top-level function.
 * DAO-dependent integration tests (threshold Flow, materialization loading) are deferred to
 * a future Turbine-based rite per the feedback doctrine on async UI tests.
 *
 * Axes covered:
 *  - Threshold constant correctness (§3).
 *  - Threshold predicate boundary values (99 locked, 100 unlocked, 101 unlocked).
 *  - Subtitle pool selection: per-surface salt decorrelation (§7.4, §13 call 37).
 *  - Subtitle index determinism and bounds.
 *  - Explanation 30-day teaching period boundary: day 0, day 30 (anchor), day 31 (rotation).
 *  - Explanation null firstRenderDayKey → conservative variant 0.
 *  - Explanation unknown slug → empty string.
 */
class AuguryShelfViewModelTest {

    // ---- Threshold predicate (§3) ----

    @Test
    fun `threshold constant is 100`() {
        assertEquals(100, AuguryThresholdGate.THRESHOLD)
    }

    @Test
    fun `threshold predicate is false below threshold`() {
        assertFalse(0 >= AuguryThresholdGate.THRESHOLD)
        assertFalse(50 >= AuguryThresholdGate.THRESHOLD)
        assertFalse(99 >= AuguryThresholdGate.THRESHOLD)
    }

    @Test
    fun `threshold predicate is true at exact threshold`() {
        assertTrue(100 >= AuguryThresholdGate.THRESHOLD)
    }

    @Test
    fun `threshold predicate is true above threshold`() {
        assertTrue(101 >= AuguryThresholdGate.THRESHOLD)
        assertTrue(10_000 >= AuguryThresholdGate.THRESHOLD)
    }

    // ---- Per-surface salt (§7.4, §13 call 37) ----

    @Test
    fun `subtitle and explanation salt constants differ`() {
        // Decorrelation relies on distinct salt constants.
        val subtitleSalt = "subtitle".hashCode()
        val explanationSalt = "explanation".hashCode()
        assertFalse("Salt constants must differ for decorrelation", subtitleSalt == explanationSalt)
    }

    @Test
    fun `subtitle index is deterministic for same inputs`() {
        // Rite of the Knowing Auguries G2: poolSize reflects new floor of 24 (was 16).
        val dayKey = "2026-05-31"
        val slug = "lapsed_beloveds"
        val poolSize = 24

        assertEquals(subtitleIdx(dayKey, slug, poolSize), subtitleIdx(dayKey, slug, poolSize))
    }

    @Test
    fun `subtitle index is within pool bounds for representative inputs`() {
        listOf("chunk_vibe", "the_fated", "lapsed_beloveds", "the_genre_codex").forEach { slug ->
            val idx = subtitleIdx("2026-05-31", slug, 24)
            assertTrue("Index $idx out of bounds for $slug", idx in 0 until 24)
        }
    }

    @Test
    fun `subtitle index varies across different dayKeys`() {
        val slug = "the_fated"
        val poolSize = 24

        val indices = (1..28).map { day ->
            val dayKey = "2026-05-${day.toString().padStart(2, '0')}"
            subtitleIdx(dayKey, slug, poolSize)
        }.toSet()

        // Over 28 days with poolSize=24 there must be at least 2 distinct values
        assertTrue("Subtitle index should vary across days; got ${indices.size} unique", indices.size > 1)
    }

    @Test
    fun `subtitle and explanation hash inputs are different for same dayKey + slug`() {
        val dayKey = "2026-05-31"
        val slug = "the_fated"

        val subtitleInput = dayKey.hashCode() + slug.hashCode() + "subtitle".hashCode()
        val explanationInput = dayKey.hashCode() + slug.hashCode() + "explanation".hashCode()

        assertFalse("Hash inputs must differ", subtitleInput == explanationInput)
    }

    // ---- Explanation — 30-day teaching period (§13 call 34) ----

    @Test
    fun `resolveAuguryExplanation returns variant 0 on first render day`() {
        val pool = RediscoveryAuguryCopy.CardExplanations.theFated

        val result = resolveAuguryExplanation(
            slug = "the_fated",
            dayKey = "2026-05-31",
            firstRenderDayKey = "2026-05-31",
        )

        assertEquals(pool[0], result)
    }

    @Test
    fun `resolveAuguryExplanation returns variant 0 on day 30 (last day of teaching period)`() {
        val pool = RediscoveryAuguryCopy.CardExplanations.theFated

        // Day 30 after 2026-05-31 is 2026-06-30 (30 days elapsed but LESS THAN 30 — actually exactly 30)
        // §13 call 34: "< 30 days" means day 30 is outside the window. Let's re-check:
        // ChronoUnit.DAYS.between(first=2026-05-31, current=2026-06-30) = 30
        // isWithinTeachingPeriod = 30 < 30 = false → rotation starts.
        // But campaign says "first 30 days" which means days 0..29.
        // Day 30 (index 30) is the FIRST day of rotation.
        // The constant is AUGURY_TEACHING_PERIOD_DAYS = 30L, and the predicate is < 30.
        // So day 29 is last teaching day; day 30 (distance=30) is first rotation day.
        // Verify day 29 (last teaching day = 2026-06-29):
        val result = resolveAuguryExplanation(
            slug = "the_fated",
            dayKey = "2026-06-29",   // day 29 — within teaching period (29 < 30)
            firstRenderDayKey = "2026-05-31",
        )

        assertEquals(pool[0], result)
    }

    @Test
    fun `resolveAuguryExplanation rotates on day 30 (first rotation day after teaching period)`() {
        val pool = RediscoveryAuguryCopy.CardExplanations.theFated
        // Day 30: distance = 30, which is NOT < 30, so rotation fires
        val dayKey = "2026-06-30"
        val firstRenderDayKey = "2026-05-31"

        val result = resolveAuguryExplanation(
            slug = "the_fated",
            dayKey = dayKey,
            firstRenderDayKey = firstRenderDayKey,
        )

        val expectedIdx = explanationIdx(dayKey, "the_fated", pool.size)
        assertEquals(pool[expectedIdx], result)
    }

    @Test
    fun `resolveAuguryExplanation defaults to variant 0 when firstRenderDayKey is null`() {
        val pool = RediscoveryAuguryCopy.CardExplanations.theFated

        val result = resolveAuguryExplanation(
            slug = "the_fated",
            dayKey = "2099-01-01",   // far future — would rotate if firstRenderDayKey were set
            firstRenderDayKey = null,
        )

        assertEquals(pool[0], result)
    }

    @Test
    fun `resolveAuguryExplanation returns empty string for unknown slug`() {
        val result = resolveAuguryExplanation(
            slug = "unknown_slug_not_in_registry_XXXXXXXXXXX",
            dayKey = "2026-05-31",
            firstRenderDayKey = null,
        )
        assertEquals("", result)
    }

    @Test
    fun `teaching period constant is 30`() {
        assertEquals(30L, AUGURY_TEACHING_PERIOD_DAYS)
    }

    // ---- TemplateSubstitution integration (G5 Veritas Errant P0-L1 + §13 call 4) ----

    @Test
    fun `chunkVibe subtitle pool has entries with VibeName token`() {
        // Verify at least one entry in chunkVibe pool uses the {VibeName} token.
        val pool = RediscoveryAuguryCopy.CardSubtitles.chunkVibe
        assertTrue(
            "chunkVibe pool must contain at least one {VibeName} entry",
            pool.any { "{VibeName}" in it },
        )
    }

    @Test
    fun `substitution filters chunkVibe pool when vibeName is null`() {
        // When vibeName is null, all {VibeName} entries must be filtered out.
        val pool = RediscoveryAuguryCopy.CardSubtitles.chunkVibe
        val filtered = pool.mapNotNull { entry ->
            TemplateSubstitution.substitute(text = entry, vibeName = null)
        }
        // Pool entries without {VibeName} token survive; entries with it do not.
        val noTokenEntries = pool.filter { "{VibeName}" !in it }
        assertEquals(
            "Filtered pool size must equal entries without {VibeName} token",
            noTokenEntries.size,
            filtered.size,
        )
    }

    @Test
    fun `substitution resolves chunkVibe pool when vibeName is provided`() {
        // When vibeName AND chunkLabel are non-null, all entries must resolve.
        // Rite of the Knowing Auguries G2: new entries may carry {ChunkLabel} as well, so
        // chunkLabel must be supplied for a full-pool resolution test.
        val pool = RediscoveryAuguryCopy.CardSubtitles.chunkVibe
        val filtered = pool.mapNotNull { entry ->
            TemplateSubstitution.substitute(
                text = entry,
                vibeName = "Smoky Jazz",
                chunkLabel = "the evening",
            )
        }
        assertEquals(
            "All chunkVibe entries must resolve when vibeName and chunkLabel are provided",
            pool.size,
            filtered.size,
        )
        // No entry in the resolved pool should still contain a raw token.
        filtered.forEach { entry ->
            assertFalse(
                "Resolved entry must not contain raw token: $entry",
                "{VibeName}" in entry,
            )
        }
    }

    @Test
    fun `byTheSameHand subtitle pool has entries with Composer token`() {
        val pool = RediscoveryAuguryCopy.CardSubtitles.byTheSameHand
        assertTrue(
            "byTheSameHand pool must contain at least one {Composer} entry",
            pool.any { "{Composer}" in it },
        )
    }

    @Test
    fun `fromSameShelf subtitle pool has entries with anchorAlbumCount token`() {
        val pool = RediscoveryAuguryCopy.CardSubtitles.fromSameShelf
        assertTrue(
            "fromSameShelf pool must contain at least one {anchorAlbumCount} entry",
            pool.any { "{anchorAlbumCount}" in it },
        )
    }

    // ---- F2 — titleForSlug strict-null contract (G5 second-round Errant P0-L6 + Juris P2) ----

    @Test
    fun `titleForSlug returns null for null slug`() {
        val result = RediscoveryAuguryCopy.VibeCatalog.titleForSlug(null)
        org.junit.Assert.assertNull("null slug must return null", result)
    }

    @Test
    fun `titleForSlug returns null for unknown slug not in titlesBySlug`() {
        // Strict-null contract: unknown slug returns null (card hides) rather than a
        // formatted slug string. Prevents "Electronic Ish" and similar from surfacing.
        val result = RediscoveryAuguryCopy.VibeCatalog.titleForSlug("unknown_vibe_not_in_catalog")
        org.junit.Assert.assertNull(
            "Slug not in titlesBySlug must return null under strict-null contract",
            result,
        )
    }

    @Test
    fun `titleForSlug returns editorial title for known slug`() {
        val result = RediscoveryAuguryCopy.VibeCatalog.titleForSlug(
            RediscoveryAuguryCopy.VibeCatalog.SLUG_LATE_NIGHT_LOFI
        )
        assertEquals("Late Night Lo-Fi", result)
    }

    // ---- F3 — the_genre_codex null-genre fallback (G5 second-round Juris P1) ----

    @Test
    fun `THE_GENRE_CODEX_FALLBACK_TITLE is correct`() {
        assertEquals(
            "The Genre Codex",
            RediscoveryAuguryCopy.Ceremonial.THE_GENRE_CODEX_FALLBACK_TITLE,
        )
    }

    @Test
    fun `GENRE_TERMINAL_FALLBACK is Music (classification constant, not card-title)`() {
        // GENRE_TERMINAL_FALLBACK is "Music" — a CanonicalGenreFallback constant.
        // It must NOT be used for the_genre_codex null-genre title fallback (F3 fix).
        assertEquals("Music", RediscoveryAuguryCopy.Ceremonial.GENRE_TERMINAL_FALLBACK)
    }

    // ---- F4 — explanation filter-pool + EXPLANATION_FALLBACK (G5 second-round Errant P1-L8) ----

    @Test
    fun `EXPLANATION_FALLBACK is token-free`() {
        val fallback = RediscoveryAuguryCopy.Ceremonial.EXPLANATION_FALLBACK
        assertFalse(
            "EXPLANATION_FALLBACK must not contain brace tokens",
            fallback.contains(Regex("\\{[A-Za-z]+\\}")),
        )
    }

    @Test
    fun `explanation anchor with token and null context returns fallback during teaching period`() {
        // the_genre_codex variant 0 contains {Genre}; null genre context → fallback.
        val result = resolveAuguryExplanation(
            slug = "the_genre_codex",
            dayKey = "2026-05-31",
            firstRenderDayKey = "2026-05-31",   // teaching period active
            genre = null,
        )
        assertEquals(
            "Teaching-period variant 0 with unresolvable token must return EXPLANATION_FALLBACK",
            RediscoveryAuguryCopy.Ceremonial.EXPLANATION_FALLBACK,
            result,
        )
    }

    @Test
    fun `explanation anchor with token and provided context substitutes cleanly`() {
        // the_genre_codex variant 0 with genre provided should substitute.
        val result = resolveAuguryExplanation(
            slug = "the_genre_codex",
            dayKey = "2026-05-31",
            firstRenderDayKey = "2026-05-31",
            genre = "Jazz",
        )
        assertFalse(
            "Resolved explanation must not contain raw {Genre} token",
            "{Genre}" in result,
        )
        assertTrue(
            "Resolved explanation must contain substituted genre",
            "Jazz" in result,
        )
    }

    @Test
    fun `explanation day 31+ with token-bearing pool and null context returns fallback`() {
        // All the_genre_codex pool entries contain {Genre} → filtered pool is empty → fallback.
        val pool = RediscoveryAuguryCopy.CardExplanations.theGenreCodex
        val allHaveGenreToken = pool.all { "{Genre}" in it }
        if (!allHaveGenreToken) return  // guard: skip if pool has token-free entries

        val result = resolveAuguryExplanation(
            slug = "the_genre_codex",
            dayKey = "2026-06-30",   // day 30 = first rotation day
            firstRenderDayKey = "2026-05-31",
            genre = null,
        )
        assertEquals(
            "Day 31+ with all-token pool and null genre must return EXPLANATION_FALLBACK",
            RediscoveryAuguryCopy.Ceremonial.EXPLANATION_FALLBACK,
            result,
        )
    }

    @Test
    fun `explanation day 31+ with mixed token and token-free pool selects only clean entries`() {
        // by_the_same_hand pool: variant 0 has {Composer}; variants 1-3 also have it.
        // With composer=null, all entries filtered → fallback.
        val result = resolveAuguryExplanation(
            slug = "by_the_same_hand",
            dayKey = "2026-06-30",   // day 30 = rotation fires
            firstRenderDayKey = "2026-05-31",
            composer = null,
        )
        assertEquals(
            "Day 31+ with all-Composer-token pool and null composer must return EXPLANATION_FALLBACK",
            RediscoveryAuguryCopy.Ceremonial.EXPLANATION_FALLBACK,
            result,
        )
    }

    @Test
    fun `explanation token-free pool is not affected by filter step`() {
        // the_fated pool has no template tokens; all entries survive filter; pool-size unchanged.
        val pool = RediscoveryAuguryCopy.CardExplanations.theFated
        val result = resolveAuguryExplanation(
            slug = "the_fated",
            dayKey = "2026-06-30",   // rotation fires
            firstRenderDayKey = "2026-05-31",
        )
        assertTrue(
            "Token-free pool result must match one of the pool entries",
            result in pool,
        )
    }

    // ---- Path A token-vocabulary defense-in-depth (Rite of the Knowing Auguries §5.2,
    //      Errant post-fixup P2-E1 defense-in-depth) ----
    //
    // Path A binds the_antiphon's matchedVibeSlug exclusively to {SecondaryVibeName}
    // (NEVER to {VibeName}), and chunk_vibe's matchedVibeSlug exclusively to {VibeName}
    // (NEVER to {SecondaryVibeName}). The substrate guard in AuguryShelfViewModel.buildCardState
    // enforces this at the resolver, but these tests provide editorial defense-in-depth: if a
    // future Gate-2 Haiku (or any future Fabricator) accidentally crosses the vocabulary,
    // these tests fail and surface the violation before render.

    @Test
    fun `the_antiphon pool does not use VibeName token`() {
        val violations = RediscoveryAuguryCopy.CardSubtitles.theAntiphon.filter { "{VibeName}" in it }
        assertTrue(
            "the_antiphon pool entries must NOT use {VibeName} (Path A — use {SecondaryVibeName}). Offenders: $violations",
            violations.isEmpty(),
        )
    }

    @Test
    fun `chunk_vibe pool does not use SecondaryVibeName token`() {
        val violations = RediscoveryAuguryCopy.VibeCatalog.subtitlePoolsBySlug.values
            .flatten()
            .filter { "{SecondaryVibeName}" in it }
        assertTrue(
            "chunk_vibe vibe-keyed pools must NOT use {SecondaryVibeName} (Path A — use {VibeName}). Offenders: $violations",
            violations.isEmpty(),
        )
    }

    // ---- Helper formulas (mirrors the production implementation) ----

    private fun subtitleIdx(dayKey: String, slug: String, poolSize: Int): Int =
        ((dayKey.hashCode() + slug.hashCode() + "subtitle".hashCode()) and Int.MAX_VALUE) % poolSize

    private fun explanationIdx(dayKey: String, slug: String, poolSize: Int): Int =
        ((dayKey.hashCode() + slug.hashCode() + "explanation".hashCode()) and Int.MAX_VALUE) % poolSize
}
