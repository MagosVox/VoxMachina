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

package com.voxmachinaaudio.player.ui.viewmodel

import com.voxmachinaaudio.player.data.sanctum.LaurelCatalog
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Rite of the Dated Laurel (G5 reducer-side) — pure-function coverage of
 * [enrichLaurelWithStamps] and [enrichDacLaurelWithStamps].
 *
 * **Package placement:** `ui.viewmodel` — same as [SanctumViewModel] so the
 * `internal` enrichment helpers are reachable without reflection.
 *
 * Per [[feedback-no-async-integration-tests-for-diagnostic-ui]] — pure
 * functions; no Room, no coroutines, no AndroidViewModel harness.
 *
 * Coverage map (mirrors campaign doc §G5 File 2):
 *
 *  Listener side:
 *   1. Empty stamps + any current rank → conferredAt null, priors bare
 *   2. Current rank stamped only → conferredAt set, priors bare
 *   3. All stamps present → current + all priors dated
 *   4. Mixed pre/post-feature → dates appear where stamps exist
 *   5. OneShot laurel → priors always empty
 *   6. Cross-class priors → Magister-Sovereign carries 11 priors across 4 classes
 *   7. Ratio-shape ladder (Wider Measure) → enrichment is generic over construction method
 *
 *  DAC side:
 *   8. Non-tiered DAC laurel → priors always empty, conferredAt populated
 *   9. Tiered service — current Forged → priors empty
 *  10. Tiered service — current Tempered → priors = [Forged]
 *  11. Tiered service — current Hallowed (all stamped) → priors = [Forged, Tempered] in order
 *  12. Tiered service — current Hallowed (mixed) → current dated, priors bare
 *  13. Per-DAC partition — two DACs at same tier, no stamp leakage across deviceKey
 */
class DatedLaurelReducerTest {

    // ── Listener-side helpers ──

    /** Build an EarnedLaurel as the ladder evaluators would for a given axis/rank. */
    private fun listenerLaurel(
        axisId: String,
        rankLabel: String,
    ): EarnedLaurel {
        val axis = LaurelCatalog.allAxes.first { it.axisId == axisId }
        val rank = axis.ranks.first { it.rankLabel == rankLabel }
        return EarnedLaurel(
            rankPath = "${rank.rankLabel} of ${axis.axisName}",
            statLine = "test stat",
            citation = rank.citation,
            color = LaurelColor.Blue,
            classSortKey = rank.classSortKey,
            axisSortKey = axis.axisName,
        )
    }

    /** Build an EarnedLaurel as `buildOneShot` would (axisSortKey == axisId). */
    private fun oneShotLaurel(axisId: String): EarnedLaurel {
        val os = LaurelCatalog.allOneShots.first { it.axisId == axisId }
        return EarnedLaurel(
            rankPath = os.rankPath,
            statLine = "",
            citation = os.citation,
            color = os.color,
            classSortKey = 0,
            axisSortKey = os.axisId,
        )
    }

    // ── Test 1 ──
    @Test
    fun `empty stamps yield null conferredAt and bare priors`() {
        val laurel = listenerLaurel("bp_path", "Acolyte-Primus")
        val enriched = enrichLaurelWithStamps(laurel, emptyMap())
        assertNull(enriched.conferredAt)
        // Acolyte-Primus has at least one lower-threshold rank (Aspirant).
        assertTrue("Below-threshold priors must exist", enriched.priorRanks.isNotEmpty())
        enriched.priorRanks.forEach { assertNull(it.conferredAt) }
    }

    // ── Test 2 ──
    @Test
    fun `only current rank stamped — current dated, priors bare`() {
        val laurel = listenerLaurel("bp_path", "Acolyte-Primus")
        val stamps = mapOf("bp_path/Acolyte-Primus" to 1_000L)
        val enriched = enrichLaurelWithStamps(laurel, stamps)
        assertEquals(1_000L, enriched.conferredAt)
        enriched.priorRanks.forEach { assertNull(it.conferredAt) }
    }

    // ── Test 3 ──
    @Test
    fun `all stamps present — current and priors all dated`() {
        val axis = LaurelCatalog.bitPerfectPath
        val current = axis.ranks.last()
        val laurel = listenerLaurel(axis.axisId, current.rankLabel)
        // Stamp every rank at a unique timestamp.
        val stamps: Map<String, Long> = axis.ranks
            .mapIndexed { idx, r -> "${axis.axisId}/${r.rankLabel}" to (idx.toLong() + 1L) * 100L }
            .toMap()
        val enriched = enrichLaurelWithStamps(laurel, stamps)
        assertEquals(stamps["${axis.axisId}/${current.rankLabel}"], enriched.conferredAt)
        // All priors dated (every below-threshold rank has a stamp).
        enriched.priorRanks.forEach { p ->
            assertEquals(stamps["${axis.axisId}/${p.rankLabel}"], p.conferredAt)
        }
    }

    // ── Test 4 ──
    @Test
    fun `mixed pre and post feature stamps — dates appear only where stamps exist`() {
        val axis = LaurelCatalog.bitPerfectPath
        val current = axis.ranks.last()
        val laurel = listenerLaurel(axis.axisId, current.rankLabel)
        // Stamp current + last prior, leave all others unstamped.
        val priorList = axis.ranks.filter { it.threshold < current.threshold }
        val stampedPrior = priorList.last()
        val stamps = mapOf(
            "${axis.axisId}/${current.rankLabel}" to 9_000L,
            "${axis.axisId}/${stampedPrior.rankLabel}" to 4_500L,
        )
        val enriched = enrichLaurelWithStamps(laurel, stamps)
        assertEquals(9_000L, enriched.conferredAt)
        val stampedEntries = enriched.priorRanks.filter { it.conferredAt != null }
        assertEquals(1, stampedEntries.size)
        assertEquals(stampedPrior.rankLabel, stampedEntries.single().rankLabel)
        assertEquals(4_500L, stampedEntries.single().conferredAt)
    }

    // ── Test 5 ──
    @Test
    fun `OneShot laurel priors always empty regardless of stamp state`() {
        val laurel = oneShotLaurel("ten_taps")
        // Stamp the one-shot.
        val stamps = mapOf("ten_taps/oneshot" to 12_345L)
        val enriched = enrichLaurelWithStamps(laurel, stamps)
        assertEquals(12_345L, enriched.conferredAt)
        assertEquals("OneShot laurels never carry priors", emptyList<PriorRank>(), enriched.priorRanks)
    }

    // ── Test 6 ──
    @Test
    fun `cross-class priors — top-rank laurel surfaces every below-threshold rank in axis`() {
        val axis = LaurelCatalog.bitPerfectPath
        val top = axis.ranks.last()
        val laurel = listenerLaurel(axis.axisId, top.rankLabel)
        val enriched = enrichLaurelWithStamps(laurel, emptyMap())
        // All ranks below the top should appear as priors. For 12-rank ladders
        // that is 11 priors. Verify count + that the set spans multiple
        // classSortKey values (cross-class).
        val expectedPriors = axis.ranks.filter { it.threshold < top.threshold }
        assertEquals(expectedPriors.size, enriched.priorRanks.size)
        val classes = expectedPriors.map { it.classSortKey }.toSet()
        assertTrue(
            "Cross-class priors must span more than one classSortKey",
            classes.size >= 2,
        )
    }

    // ── Test 7 — ratio-shape (Wider Measure) ──
    @Test
    fun `ratio-shape ladder enrichment is generic over construction method`() {
        val axis = LaurelCatalog.disciplinedHand
        // Pick a mid-threshold rank to exercise both priors and dating.
        val current = axis.ranks[axis.ranks.size / 2]
        val laurel = EarnedLaurel(
            rankPath = "${current.rankLabel} of ${axis.axisName}",
            statLine = "99.9% of your audible hours have crossed unaltered",
            citation = current.citation,
            color = LaurelColor.WarmWhite,
            classSortKey = current.classSortKey,
            axisSortKey = axis.axisName,
        )
        val stamps = mapOf("${axis.axisId}/${current.rankLabel}" to 7_777L)
        val enriched = enrichLaurelWithStamps(laurel, stamps)
        assertEquals(7_777L, enriched.conferredAt)
        // Priors include every lower-threshold rank in this ratio ladder.
        val expectedPriorCount =
            axis.ranks.count { it.threshold < current.threshold }
        assertEquals(expectedPriorCount, enriched.priorRanks.size)
    }

    // ── DAC-side helpers ──

    private fun dacLaurel(title: String): DacLaurel = DacLaurel(
        title = title,
        color = LaurelColor.WarmWhite,
        citation = "test citation",
    )

    // ── Test 8 ──
    @Test
    fun `non-tiered DAC laurel has empty priors and populated conferredAt`() {
        val laurel = dacLaurel("The Bit-Perfect Bearer")
        val stamps = mapOf("3302:43DB/The Bit-Perfect Bearer" to 1_111L)
        val enriched = enrichDacLaurelWithStamps(
            laurel = laurel,
            deviceKey = "3302:43DB",
            dacFirstSeenTs = 999L,
            dacStamps = stamps,
        )
        assertEquals(1_111L, enriched.conferredAt)
        assertEquals(emptyList<PriorRank>(), enriched.priorRanks)
    }

    // ── Test 9 — tiered, current Forged ──
    @Test
    fun `tiered service — Forged-Vessel has no priors`() {
        val enriched = enrichDacLaurelWithStamps(
            laurel = dacLaurel("Forged-Vessel"),
            deviceKey = "3302:43DB",
            dacFirstSeenTs = 0L,
            dacStamps = mapOf("3302:43DB/Forged-Vessel" to 100L),
        )
        assertEquals(100L, enriched.conferredAt)
        assertEquals(emptyList<PriorRank>(), enriched.priorRanks)
    }

    // ── Test 10 — tiered, current Tempered ──
    @Test
    fun `tiered service — Tempered-Vessel surfaces Forged-Vessel prior`() {
        val stamps = mapOf(
            "3302:43DB/Forged-Vessel" to 100L,
            "3302:43DB/Tempered-Vessel" to 500L,
        )
        val enriched = enrichDacLaurelWithStamps(
            laurel = dacLaurel("Tempered-Vessel"),
            deviceKey = "3302:43DB",
            dacFirstSeenTs = 0L,
            dacStamps = stamps,
        )
        assertEquals(500L, enriched.conferredAt)
        assertEquals(1, enriched.priorRanks.size)
        assertEquals("Forged-Vessel", enriched.priorRanks.single().rankLabel)
        assertEquals(100L, enriched.priorRanks.single().conferredAt)
    }

    // ── Test 11 — tiered, Hallowed all stamped ──
    @Test
    fun `tiered service — Hallowed-Vessel surfaces Forged then Tempered in order when stamped`() {
        val stamps = mapOf(
            "3302:43DB/Forged-Vessel" to 100L,
            "3302:43DB/Tempered-Vessel" to 500L,
            "3302:43DB/Hallowed-Vessel" to 999L,
        )
        val enriched = enrichDacLaurelWithStamps(
            laurel = dacLaurel("Hallowed-Vessel"),
            deviceKey = "3302:43DB",
            dacFirstSeenTs = 0L,
            dacStamps = stamps,
        )
        assertEquals(999L, enriched.conferredAt)
        assertEquals(2, enriched.priorRanks.size)
        assertEquals("Forged-Vessel", enriched.priorRanks[0].rankLabel)
        assertEquals(100L, enriched.priorRanks[0].conferredAt)
        assertEquals("Tempered-Vessel", enriched.priorRanks[1].rankLabel)
        assertEquals(500L, enriched.priorRanks[1].conferredAt)
    }

    // ── Test 12 — tiered, Hallowed mixed ──
    @Test
    fun `tiered service — Hallowed with mixed stamps shows date for current, bare for unstamped priors`() {
        val stamps = mapOf(
            // Forged + Tempered pre-feature (unstamped); only Hallowed stamped.
            "3302:43DB/Hallowed-Vessel" to 999L,
        )
        val enriched = enrichDacLaurelWithStamps(
            laurel = dacLaurel("Hallowed-Vessel"),
            deviceKey = "3302:43DB",
            dacFirstSeenTs = 0L,
            dacStamps = stamps,
        )
        assertEquals(999L, enriched.conferredAt)
        assertEquals(2, enriched.priorRanks.size)
        enriched.priorRanks.forEach { assertNull("Pre-feature priors render bare", it.conferredAt) }
    }

    // ── Test 13 — per-DAC partition ──
    @Test
    fun `per-DAC partition — same tier on two DACs reads only its own stamps`() {
        val stamps = mapOf(
            "3302:43DB/Forged-Vessel" to 100L,
            "1234:5678/Forged-Vessel" to 200L,
        )
        val a = enrichDacLaurelWithStamps(
            laurel = dacLaurel("Forged-Vessel"),
            deviceKey = "3302:43DB",
            dacFirstSeenTs = 0L,
            dacStamps = stamps,
        )
        val b = enrichDacLaurelWithStamps(
            laurel = dacLaurel("Forged-Vessel"),
            deviceKey = "1234:5678",
            dacFirstSeenTs = 0L,
            dacStamps = stamps,
        )
        assertEquals(100L, a.conferredAt)
        assertEquals(200L, b.conferredAt)
    }

    // ── Wayward listener helpers (dated-laurel parity, WL-I7) ──

    /** Build a wayward listener ladder EarnedLaurel as evaluateLadder* would (isWayward=true). */
    private fun waywardListenerLaurel(axisId: String, rankLabel: String): EarnedLaurel {
        val axis = LaurelCatalog.allWaywardListenerAxes.first { it.axisId == axisId }
        val rank = axis.ranks.first { it.rankLabel == rankLabel }
        return EarnedLaurel(
            rankPath = "${rank.rankLabel} of ${axis.axisName}",
            statLine = "test stat",
            citation = rank.citation,
            color = LaurelColor.HereticalSulfur,
            classSortKey = rank.classSortKey,
            axisSortKey = axis.axisName,
            isWayward = true,
        )
    }

    /** Build a wayward listener one-shot EarnedLaurel as addWaywardOneShot would. */
    private fun waywardOneShotLaurel(axisId: String): EarnedLaurel {
        val os = LaurelCatalog.allWaywardListenerOneShots.first { it.axisId == axisId }
        return EarnedLaurel(
            rankPath = os.rankPath,
            statLine = "",
            citation = os.citation,
            color = os.color,
            classSortKey = 0,
            axisSortKey = os.axisId,
            isWayward = true,
        )
    }

    // ── WL-I7 Test A — wayward ladder, all stamps present → current + priors dated ──
    @Test
    fun `wayward listener ladder — all stamps present, current and priors dated`() {
        val axis = LaurelCatalog.penitentListenerHours
        val current = axis.ranks.last()
        val laurel = waywardListenerLaurel(axis.axisId, current.rankLabel)
        val stamps: Map<String, Long> = axis.ranks
            .mapIndexed { idx, r -> "${axis.axisId}/${r.rankLabel}" to (idx.toLong() + 1L) * 100L }
            .toMap()
        val enriched = enrichLaurelWithStamps(laurel, stamps)
        assertEquals(stamps["${axis.axisId}/${current.rankLabel}"], enriched.conferredAt)
        assertTrue("Wayward ladder must surface priors", enriched.priorRanks.isNotEmpty())
        enriched.priorRanks.forEach { p ->
            assertEquals(stamps["${axis.axisId}/${p.rankLabel}"], p.conferredAt)
        }
    }

    // ── WL-I7 Test B — wayward ladder resolves with empty stamps (no contamination needed) ──
    @Test
    fun `wayward listener ladder — empty stamps resolves axis, null date, bare priors`() {
        val axis = LaurelCatalog.hereticalListenerHours
        val current = axis.ranks.last()
        val laurel = waywardListenerLaurel(axis.axisId, current.rankLabel)
        val enriched = enrichLaurelWithStamps(laurel, emptyMap())
        assertNull(enriched.conferredAt)
        assertEquals(
            axis.ranks.count { it.threshold < current.threshold },
            enriched.priorRanks.size,
        )
        enriched.priorRanks.forEach { assertNull(it.conferredAt) }
    }

    // ── WL-I7 Test C — wayward one-shot dated, empty priors ──
    @Test
    fun `wayward listener one-shot — dated, priors always empty`() {
        val os = LaurelCatalog.allWaywardListenerOneShots.first()
        val laurel = waywardOneShotLaurel(os.axisId)
        val stamps = mapOf("${os.axisId}/oneshot" to 5_555L)
        val enriched = enrichLaurelWithStamps(laurel, stamps)
        assertEquals(5_555L, enriched.conferredAt)
        assertEquals(emptyList<PriorRank>(), enriched.priorRanks)
    }

    // ── First Bond override — bonus coverage of the Errant rev4 P2 #2 rule ──
    @Test
    fun `First Bond laurel derives conferredAt from dac firstSeenTs, ignoring stamps`() {
        val laurel = dacLaurel(FIRST_BOND_TITLE)
        // dacStamps deliberately omits a First Bond entry — the override
        // path bypasses the stamp lookup.
        val enriched = enrichDacLaurelWithStamps(
            laurel = laurel,
            deviceKey = "3302:43DB",
            dacFirstSeenTs = 42_000L,
            dacStamps = emptyMap(),
        )
        assertEquals(42_000L, enriched.conferredAt)
        assertEquals(emptyList<PriorRank>(), enriched.priorRanks)
    }
}
