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

import com.voxmachinaaudio.player.data.rediscovery.rollups.FateRollupData
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Slug registry integrity tests (§4.7, §14 closure-pass obligation — Juris v3
 * closure P2 narrow gap).
 *
 * Four axes:
 * 1. Literal-string snapshot — catches silent constant-value renames that
 *    lockstep with both registry and rules.
 * 2. ACTIVE ∩ RESERVED must be empty — no slug can serve two roles.
 * 3. Registry returns empty at Gate 1 — Gate 3 populates.
 * 4. Forward-compat: every registered slug is in ACTIVE_SLUGS and never in
 *    RESERVED_CUT_SLUGS. Trivially passes at Gate 1 (empty registry).
 */
class AuguryShelfSlugsTest {

    @Test
    fun `ACTIVE_SLUGS literal snapshot matches the eight launch cards`() {
        // §14 closure-pass obligation: exact set literal catches silent constant-value
        // renames (e.g. CHUNK_VIBE = "chunk-vibe" after a typo fix) that would drift
        // from the persisted shelf_appearances / shelf_materializations rows.
        assertEquals(
            setOf(
                "chunk_vibe",
                "the_antiphon",
                "the_fated",
                "from_same_shelf",
                "by_the_same_hand",
                "lapsed_beloveds",
                "the_forges_wager",
                "the_genre_codex",
            ),
            AuguryShelfSlugs.ACTIVE_SLUGS,
        )
    }

    @Test
    fun `ACTIVE_SLUGS and RESERVED_CUT_SLUGS are disjoint`() {
        // A slug cannot serve as both active and cut-reserved. Intersection must be empty.
        val intersection = AuguryShelfSlugs.ACTIVE_SLUGS intersect AuguryShelfSlugs.RESERVED_CUT_SLUGS
        assertTrue(
            "ACTIVE_SLUGS ∩ RESERVED_CUT_SLUGS must be empty — found: $intersection",
            intersection.isEmpty(),
        )
    }

    /**
     * Rollups that enable all 8 cards for slug-compliance testing.
     * the_fated requires topFateCountInLibrary >= 2 (§6.11 gate).
     * by_the_same_hand requires non-blank topComposer30d (§6.7 gate).
     */
    private val fullRollups = Rollups(
        fateRollup = FateRollupData(
            perSongFateCount = mapOf(1L to 3),
            topFateCountInLibrary = 3,
        ),
        topComposer30d = "Bach",
    )

    @Test
    fun `registry contains all 8 active slugs at Gate 3`() {
        // Gate 3 card-level gates: the_fated requires topFateCount >= 2; by_the_same_hand
        // requires non-blank topComposer30d. Use fullRollups to enable all 8 cards.
        // (G3 Veritas Adnector P1-2 + Errant P2-1 remedy — card gates are at registry level.)
        val registered = RediscoveryShelfRegistry.all(fullRollups).map { it.slug }.toSet()
        assertEquals(
            "Registry must contain exactly the 8 active slugs at Gate 3 with full rollups",
            AuguryShelfSlugs.ACTIVE_SLUGS,
            registered,
        )
    }

    @Test
    fun `every registered slug is in ACTIVE_SLUGS and not in RESERVED_CUT_SLUGS`() {
        // Forward-compat test. At Gate 3, failing here means a newly registered rule uses a cut slug.
        val registered = RediscoveryShelfRegistry.all(fullRollups).map { it.slug }.toSet()
        for (slug in registered) {
            assertTrue(
                "Registered slug '$slug' is not in ACTIVE_SLUGS — add it or correct the slug",
                slug in AuguryShelfSlugs.ACTIVE_SLUGS,
            )
            assertFalse(
                "Registered slug '$slug' is in RESERVED_CUT_SLUGS — cut from launch, never reused (§4.7, §13 call 7)",
                slug in AuguryShelfSlugs.RESERVED_CUT_SLUGS,
            )
        }
    }
}
