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

import org.junit.Assert.assertEquals
import org.junit.Assert.fail
import org.junit.Test

/**
 * Invariant 11 enforcement test: TwoTier.representative.capShare + TwoTier.discovery.capShare
 * == shelf.cap (§4.6 invariant 11, §13 call 31 — Adnector v3 closure P2-NEW-1 remedy).
 *
 * Validation is enforced at [RediscoveryShelfRule] construction via its init block.
 */
class OrderingPolicyCapShareTest {

    private fun buildPartition(
        capShare: Int,
        minHitsFloor: Int = 5,
    ) = Partition(
        filter = PartitionFilter.WholeTrackPositive,
        components = emptyList(),
        guards = ShelfGuards(),
        minHitsFloor = minHitsFloor,
        capShare = capShare,
    )

    private fun buildRule(
        repCapShare: Int,
        discCapShare: Int,
        cap: Int = 100,
    ) = RediscoveryShelfRule(
        slug = AuguryShelfSlugs.CHUNK_VIBE,
        title = "test",
        priority = 10,
        outputKind = OutputKind.TRACKS,
        candidatePredicate = Predicate.AlwaysTrue,
        ordering = OrderingPolicy.TwoTier(
            representative = buildPartition(repCapShare),
            discovery = buildPartition(discCapShare),
        ),
        guards = ShelfGuards(),
        cap = cap,
        minHitsFloor = 5,
        refresh = Refresh.CHUNK_TRANSITION,
    )

    @Test
    fun `mismatched capShare is rejected at construction`() {
        // 30 + 50 = 80 != 100 — must throw.
        try {
            buildRule(repCapShare = 30, discCapShare = 50, cap = 100)
            fail("Expected IllegalArgumentException for mismatched capShare (30 + 50 != 100)")
        } catch (e: IllegalArgumentException) {
            // expected — invariant 11 enforced in RediscoveryShelfRule init block
        }
    }

    @Test
    fun `matching capShare is accepted`() {
        // 30 + 70 == 100 — must succeed without exception.
        val rule = buildRule(repCapShare = 30, discCapShare = 70, cap = 100)
        val twoTier = rule.ordering as OrderingPolicy.TwoTier
        assertEquals(30, twoTier.representative.capShare)
        assertEquals(70, twoTier.discovery.capShare)
        assertEquals(100, rule.cap)
    }

    @Test
    fun `capShare zero-plus-max is accepted`() {
        // Edge case: 0 + 100 == 100 is mathematically valid (degenerate single-tier via TwoTier).
        val rule = buildRule(repCapShare = 0, discCapShare = 100, cap = 100)
        val twoTier = rule.ordering as OrderingPolicy.TwoTier
        assertEquals(0, twoTier.representative.capShare)
        assertEquals(100, twoTier.discovery.capShare)
    }

    @Test
    fun `non-100 cap with matching sum is accepted`() {
        // cap=50 with 20+30=50 is valid.
        val rule = buildRule(repCapShare = 20, discCapShare = 30, cap = 50)
        assertEquals(50, rule.cap)
    }

    @Test
    fun `non-100 cap with mismatching sum is rejected`() {
        // cap=50, but 20+40=60 != 50 — must throw.
        try {
            buildRule(repCapShare = 20, discCapShare = 40, cap = 50)
            fail("Expected IllegalArgumentException for mismatched capShare (20 + 40 != 50)")
        } catch (e: IllegalArgumentException) {
            // expected
        }
    }

    @Test
    fun `Scored ordering is never validated for capShare`() {
        // Scored ordering has no capShare invariant — no exception.
        val rule = RediscoveryShelfRule(
            slug = AuguryShelfSlugs.THE_FATED,
            title = "The Fated",
            priority = 25,
            outputKind = OutputKind.TRACKS,
            candidatePredicate = Predicate.AlwaysTrue,
            ordering = OrderingPolicy.Scored(emptyList()),
            guards = ShelfGuards(),
            cap = 100,
            minHitsFloor = 20,
            refresh = Refresh.DAILY,
        )
        assertEquals(100, rule.cap)
    }
}
