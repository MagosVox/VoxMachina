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

package com.voxmachinaaudio.player.data.sanctum

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertNotNull
import org.junit.Test

/**
 * Invariant tests for [LaurelCatalog] structural correctness.
 *
 * These tests guard against accidental threshold misordering in all ladder axes.
 * [LadderAxis.evaluate] uses `lastOrNull { value >= threshold }` which requires
 * ascending threshold order to return the highest rank correctly. A duplicate or
 * out-of-order threshold would silently evaluate to the wrong rank without these guards.
 *
 * Wider Measure G2.5 extends this file with per-axis boundary tests for the five
 * new ladders: twilight_watch, disciplined_hand, unhastened, full_cycle, cantors_anchor.
 *
 * Rite of the Kindled Cog — follow-on polish pass. Wider Measure G2.5 additions.
 */
class LaurelCatalogTest {

    @Test
    fun `all ladder axes have strictly ascending thresholds`() {
        LaurelCatalog.allAxes.forEach { axis ->
            val thresholds = axis.ranks.map { it.threshold }
            assertEquals(
                "Axis '${axis.axisId}' must have ranks in strictly ascending threshold order",
                thresholds.sorted(),
                thresholds,
            )
        }
    }

    @Test
    fun `all ladder axes have no duplicate thresholds`() {
        LaurelCatalog.allAxes.forEach { axis ->
            val thresholds = axis.ranks.map { it.threshold }
            assertEquals(
                "Axis '${axis.axisId}' must not have duplicate thresholds",
                thresholds.distinct(),
                thresholds,
            )
        }
    }

    @Test
    fun `all ladder axes have exactly 12 ranks`() {
        LaurelCatalog.allAxes.forEach { axis ->
            assertEquals(
                "Axis '${axis.axisId}' must have exactly 12 ranks",
                12,
                axis.ranks.size,
            )
        }
    }

    @Test
    fun `evaluate returns null when value is below first rank threshold`() {
        LaurelCatalog.allAxes.forEach { axis ->
            val firstThreshold = axis.ranks.first().threshold
            if (firstThreshold > 0L) {
                val result = axis.evaluate(firstThreshold - 1L)
                assertEquals(
                    "Axis '${axis.axisId}': evaluate(below first threshold) must return null",
                    null,
                    result,
                )
            }
        }
    }

    @Test
    fun `evaluate returns last rank when value meets or exceeds final threshold`() {
        LaurelCatalog.allAxes.forEach { axis ->
            val lastRank = axis.ranks.last()
            val result = axis.evaluate(lastRank.threshold)
            assertEquals(
                "Axis '${axis.axisId}': evaluate(last threshold) must return last rank",
                lastRank,
                result,
            )
        }
    }

    // ── Wider Measure G2.5 — per-axis boundary tests for the five new ladders ──

    @Test
    fun `twilight_watch — below first threshold returns null`() {
        val below = LaurelCatalog.hoursToMs(2.0) - 1L
        assertNull(LaurelCatalog.twilightWatch.evaluate(below))
    }

    @Test
    fun `twilight_watch — at each rank boundary returns correct rank`() {
        val axis = LaurelCatalog.twilightWatch
        axis.ranks.forEach { rank ->
            val result = axis.evaluate(rank.threshold)
            assertNotNull("twilight_watch: evaluate(${rank.threshold}) must not be null", result)
            assertEquals(
                "twilight_watch: evaluate(${rank.threshold}) must return rank '${rank.rankLabel}'",
                rank.rankLabel,
                result!!.rankLabel,
            )
        }
    }

    @Test
    fun `twilight_watch — far above Magister-Sovereign returns Magister-Sovereign`() {
        val result = LaurelCatalog.twilightWatch.evaluate(LaurelCatalog.hoursToMs(100_000.0))
        assertEquals("Magister-Sovereign", result!!.rankLabel)
    }

    @Test
    fun `disciplined_hand — below first threshold (2999 bp) returns null`() {
        assertNull(LaurelCatalog.disciplinedHand.evaluate(2_999L))
    }

    @Test
    fun `disciplined_hand — at first threshold (3000 bp) returns Acolyte-Aspirant`() {
        val result = LaurelCatalog.disciplinedHand.evaluate(3_000L)
        assertEquals("Acolyte-Aspirant", result!!.rankLabel)
    }

    @Test
    fun `disciplined_hand — at each rank boundary returns correct rank`() {
        val axis = LaurelCatalog.disciplinedHand
        axis.ranks.forEach { rank ->
            val result = axis.evaluate(rank.threshold)
            assertEquals(
                "disciplined_hand: at threshold ${rank.threshold} should be '${rank.rankLabel}'",
                rank.rankLabel,
                result!!.rankLabel,
            )
        }
    }

    @Test
    fun `disciplined_hand — at 9900 returns Magister-Sovereign`() {
        assertEquals("Magister-Sovereign", LaurelCatalog.disciplinedHand.evaluate(9_900L)!!.rankLabel)
    }

    @Test
    fun `disciplined_hand — above Magister-Sovereign (10000) returns Magister-Sovereign`() {
        assertEquals("Magister-Sovereign", LaurelCatalog.disciplinedHand.evaluate(10_000L)!!.rankLabel)
    }

    @Test
    fun `unhastened — below first threshold (2999 bp) returns null`() {
        assertNull(LaurelCatalog.unhastened.evaluate(2_999L))
    }

    @Test
    fun `unhastened — at first threshold (3000 bp) returns Acolyte-Aspirant`() {
        assertEquals("Acolyte-Aspirant", LaurelCatalog.unhastened.evaluate(3_000L)!!.rankLabel)
    }

    @Test
    fun `unhastened — at each rank boundary returns correct rank`() {
        val axis = LaurelCatalog.unhastened
        axis.ranks.forEach { rank ->
            val result = axis.evaluate(rank.threshold)
            assertEquals(
                "unhastened: at threshold ${rank.threshold} should be '${rank.rankLabel}'",
                rank.rankLabel,
                result!!.rankLabel,
            )
        }
    }

    @Test
    fun `unhastened — above Magister-Sovereign (10000) returns Magister-Sovereign`() {
        assertEquals("Magister-Sovereign", LaurelCatalog.unhastened.evaluate(10_000L)!!.rankLabel)
    }

    @Test
    fun `full_cycle — below first threshold (0 ms) returns null`() {
        assertNull(LaurelCatalog.fullCycle.evaluate(0L))
    }

    @Test
    fun `full_cycle — at 1h threshold returns Acolyte-Aspirant`() {
        val at1h = LaurelCatalog.hoursToMs(1.0)
        assertEquals("Acolyte-Aspirant", LaurelCatalog.fullCycle.evaluate(at1h)!!.rankLabel)
    }

    @Test
    fun `full_cycle — at each rank boundary returns correct rank`() {
        val axis = LaurelCatalog.fullCycle
        axis.ranks.forEach { rank ->
            val result = axis.evaluate(rank.threshold)
            assertEquals(
                "full_cycle: at threshold ${rank.threshold} should be '${rank.rankLabel}'",
                rank.rankLabel,
                result!!.rankLabel,
            )
        }
    }

    @Test
    fun `full_cycle — far above Magister-Sovereign returns Magister-Sovereign`() {
        val result = LaurelCatalog.fullCycle.evaluate(LaurelCatalog.hoursToMs(24.0))
        assertEquals("Magister-Sovereign", result!!.rankLabel)
    }

    @Test
    fun `cantors_anchor — below first threshold (9 plays) returns null`() {
        assertNull(LaurelCatalog.cantorsAnchor.evaluate(9L))
    }

    @Test
    fun `cantors_anchor — at first threshold (10 plays) returns Acolyte-Aspirant`() {
        assertEquals("Acolyte-Aspirant", LaurelCatalog.cantorsAnchor.evaluate(10L)!!.rankLabel)
    }

    @Test
    fun `cantors_anchor — at each rank boundary returns correct rank`() {
        val axis = LaurelCatalog.cantorsAnchor
        axis.ranks.forEach { rank ->
            val result = axis.evaluate(rank.threshold)
            assertEquals(
                "cantors_anchor: at threshold ${rank.threshold} should be '${rank.rankLabel}'",
                rank.rankLabel,
                result!!.rankLabel,
            )
        }
    }

    @Test
    fun `cantors_anchor — far above Magister-Sovereign (5000 plays) returns Magister-Sovereign`() {
        assertEquals("Magister-Sovereign", LaurelCatalog.cantorsAnchor.evaluate(5_000L)!!.rankLabel)
    }

    // ── allAxes count guard ──

    /**
     * TA1 (what tested): Reads `LaurelCatalog.allAxes.size` and asserts it equals 23 (the 17 original ladders, the
     *   5 Wider Measure ladders and the Modulated Wire). It does not inspect which ladders they are.
     * TA2 (user-observable): Laurels are built by direct reference to each axis value (SanctumViewModel), so
     *   a ladder dropped from `allAxes` is still earned and shown. `allAxes` is read in `app/src/main` only by
     *   `enrichLaurelWithStamps` (the conferred-date and prior-rank lookup), so the dropped ladder's laurel would
     *   silently lose its conferred date and prior ranks; a ladder added to the list without a builder shows
     *   nothing new.
     * TA3 (semantics): The `LaurelCatalog.allAxes` list itself, which is the catalog's set of active axes (the
     *   comment on `allAxes` calls it the canonical stable set). No governing document fixes the number; this is a
     *   local tripwire that makes adding or removing a ladder a deliberate act that must update this figure.
     */
    @Test
    fun `allAxes contains exactly 23 axes after the Modulated Wire`() {
        assertEquals(
            "allAxes should contain 23 axes (17 original + 5 Wider Measure + the Modulated Wire)",
            23,
            LaurelCatalog.allAxes.size,
        )
    }

    /**
     * TA1 (what tested): Reads `LaurelCatalog.allOneShots.size` and asserts it equals 5 (the 4 original one-shots
     *   and the Steward). It does not inspect which one-shots they are.
     * TA2 (user-observable): One-shot laurels are built by direct reference to each one-shot value
     *   (SanctumLaurelReducers), so a one-shot dropped from `allOneShots` is still earned and shown. The list is
     *   read in `app/src/main` only by `enrichLaurelWithStamps` (the conferred-date lookup), so the dropped
     *   one-shot's laurel would silently lose its conferred date; one added without a builder shows nothing new.
     * TA3 (semantics): The `LaurelCatalog.allOneShots` list itself. No governing document fixes the number; this is
     *   a local tripwire that makes adding or removing a one-shot a deliberate act that must update this figure.
     */
    @Test
    fun `allOneShots contains exactly 5 one-shots after Wider Measure G2`() {
        assertEquals(
            "allOneShots should contain 5 one-shots (4 original + Steward)",
            5,
            LaurelCatalog.allOneShots.size,
        )
    }
}
