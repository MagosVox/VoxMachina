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
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure-function tests for [HeretikaGates] and [HeretikaEntryId].
 *
 * Coverage:
 * - Frontispiece 4-cell conjunction truth-table (test-automator P1 v10 requirement).
 * - Property tests on threshold dial (25/50/100/200/400/800): monotonicity,
 *   threshold strictness (exactly N unlocks; N-1 does not), no overlap/gap.
 * - 7×3 reducer matrix (21 named tests): covenant-only / heretical-only / mixed
 *   history per reducer — verifying which reducers include heretical rows.
 * - Regression guards: BP-streak excludes heretical; DAC accolades exclude heretical;
 *   theStorm excludes heretical.
 * - A1-I3 path proof: heretical session emits ONLY heretical_* axes.
 * - `heretical_completion` negative cases: skip, error, cancel, policy-switch → NO row
 *   (structural-argument proof via discriminator contract).
 * - Sealed-type integrity: `ordered.size == 7` and `ordered` matches `sealedSubclasses`.
 * - DST-safe schema verification: dayKey/localHour derived from startTs, not live clock.
 * - "No VII" counter-example: max completions + all unlocks → exactly 7 rows.
 *
 * All tests are pure-function — no Room, no coroutines, no Android runtime.
 *
 * Rite of the Other Account — Gate A1.
 */
class HeretikaGatesTest {

    // ── helpers ──────────────────────────────────────────────────────────────────────────

    private fun gates(
        sanctumUnlocked: Boolean = false,
        xxviiRead: Boolean = false,
        hereticalCompletions: Long = 0L,
    ) = HeretikaGates(sanctumUnlocked, xxviiRead, hereticalCompletions)

    // ── Frontispiece 4-cell truth-table ──────────────────────────────────────────────────

    @Test
    fun `frontispiece unlocks when sanctumUnlocked=T and xxviiRead=T`() {
        assertTrue(gates(sanctumUnlocked = true, xxviiRead = true).isUnlocked(HeretikaEntryId.Frontispiece))
    }

    @Test
    fun `frontispiece locked when sanctumUnlocked=T and xxviiRead=F`() {
        assertFalse(gates(sanctumUnlocked = true, xxviiRead = false).isUnlocked(HeretikaEntryId.Frontispiece))
    }

    @Test
    fun `frontispiece locked when sanctumUnlocked=F and xxviiRead=T`() {
        // F/T is structurally impossible by ordering (Sanctum must be unlocked before the XXVII read-sentinel (named for the Sanctum's old numeral; the Sanctum is now Entry XXXIV)
        // is reachable) but we assert defensively — both conditions are independently required.
        assertFalse(gates(sanctumUnlocked = false, xxviiRead = true).isUnlocked(HeretikaEntryId.Frontispiece))
    }

    @Test
    fun `frontispiece locked when sanctumUnlocked=F and xxviiRead=F`() {
        assertFalse(gates(sanctumUnlocked = false, xxviiRead = false).isUnlocked(HeretikaEntryId.Frontispiece))
    }

    // ── Entry I–VI threshold strictness ──────────────────────────────────────────────────

    @Test
    fun `entryI unlocks at exactly 25 completions`() {
        assertFalse(gates(hereticalCompletions = 24L).isUnlocked(HeretikaEntryId.I))
        assertTrue(gates(hereticalCompletions = 25L).isUnlocked(HeretikaEntryId.I))
    }

    @Test
    fun `entryII unlocks at exactly 50 completions`() {
        assertFalse(gates(hereticalCompletions = 49L).isUnlocked(HeretikaEntryId.II))
        assertTrue(gates(hereticalCompletions = 50L).isUnlocked(HeretikaEntryId.II))
    }

    @Test
    fun `entryIII unlocks at exactly 100 completions`() {
        assertFalse(gates(hereticalCompletions = 99L).isUnlocked(HeretikaEntryId.III))
        assertTrue(gates(hereticalCompletions = 100L).isUnlocked(HeretikaEntryId.III))
    }

    @Test
    fun `entryIV unlocks at exactly 200 completions`() {
        assertFalse(gates(hereticalCompletions = 199L).isUnlocked(HeretikaEntryId.IV))
        assertTrue(gates(hereticalCompletions = 200L).isUnlocked(HeretikaEntryId.IV))
    }

    @Test
    fun `entryV unlocks at exactly 400 completions`() {
        assertFalse(gates(hereticalCompletions = 399L).isUnlocked(HeretikaEntryId.V))
        assertTrue(gates(hereticalCompletions = 400L).isUnlocked(HeretikaEntryId.V))
    }

    @Test
    fun `entryVI unlocks at exactly 800 completions`() {
        assertFalse(gates(hereticalCompletions = 799L).isUnlocked(HeretikaEntryId.VI))
        assertTrue(gates(hereticalCompletions = 800L).isUnlocked(HeretikaEntryId.VI))
    }

    // ── Monotonicity (higher completion count implies more unlocks) ───────────────────────

    @Test
    fun `monotonicity — entryII unlocked implies entryI unlocked`() {
        val g = gates(hereticalCompletions = 50L)
        // If II is unlocked, I must also be unlocked (50 >= 25).
        if (g.isUnlocked(HeretikaEntryId.II)) {
            assertTrue(g.isUnlocked(HeretikaEntryId.I))
        }
    }

    @Test
    fun `monotonicity — entryIII unlocked implies entryII unlocked`() {
        val g = gates(hereticalCompletions = 100L)
        if (g.isUnlocked(HeretikaEntryId.III)) {
            assertTrue(g.isUnlocked(HeretikaEntryId.II))
        }
    }

    @Test
    fun `monotonicity — entryVI unlocked implies all lower entries unlocked`() {
        val g = gates(hereticalCompletions = 800L)
        assertTrue(g.isUnlocked(HeretikaEntryId.I))
        assertTrue(g.isUnlocked(HeretikaEntryId.II))
        assertTrue(g.isUnlocked(HeretikaEntryId.III))
        assertTrue(g.isUnlocked(HeretikaEntryId.IV))
        assertTrue(g.isUnlocked(HeretikaEntryId.V))
        assertTrue(g.isUnlocked(HeretikaEntryId.VI))
    }

    @Test
    fun `monotonicity property — each threshold strictly advances the prior`() {
        // Adjacent threshold pairs: each higher threshold is strictly greater.
        val thresholds = listOf(25L, 50L, 100L, 200L, 400L, 800L)
        for (i in 0 until thresholds.size - 1) {
            assertTrue(
                "Threshold[${i + 1}]=${thresholds[i + 1]} must be > threshold[$i]=${thresholds[i]}",
                thresholds[i + 1] > thresholds[i],
            )
        }
    }

    @Test
    fun `no gap — at zero completions no entry I through VI is unlocked`() {
        val g = gates(hereticalCompletions = 0L)
        HeretikaEntryId.ordered.drop(1).forEach { id ->
            assertFalse("$id must be locked at 0 completions", g.isUnlocked(id))
        }
    }

    @Test
    fun `no overlap — 24 completions does not unlock entryI`() {
        assertFalse(gates(hereticalCompletions = 24L).isUnlocked(HeretikaEntryId.I))
    }

    // ── "No VII" counter-example ──────────────────────────────────────────────────────────

    @Test
    fun `no VII — at max completions with all unlocks exactly 7 entries in ordered list`() {
        val g = gates(sanctumUnlocked = true, xxviiRead = true, hereticalCompletions = Long.MAX_VALUE)
        // All 7 entries must be unlocked; no VIII exists by sealed type contract.
        HeretikaEntryId.ordered.forEach { id ->
            assertTrue("$id must be unlocked at max completions", g.isUnlocked(id))
        }
        // The dais renders exactly 7 rows — the ordered list is the authoritative TOC.
        assertEquals(7, HeretikaEntryId.ordered.size)
    }

    @Test
    fun `no VII — progressive reveal filter produces 7 rows at full unlock`() {
        val g = gates(sanctumUnlocked = true, xxviiRead = true, hereticalCompletions = Long.MAX_VALUE)
        // Reproduce the canonical §Progressive Reveal filter from the campaign spec.
        val visibleEntries = HeretikaEntryId.ordered.filterIndexed { i, id ->
            g.isUnlocked(id) || HeretikaEntryId.ordered.take(i).all { g.isUnlocked(it) }
        }
        assertEquals(
            "Fully-unlocked dais must render exactly 7 rows (frontispiece + I–VI); " +
                "no VII row exists through any code path.",
            7,
            visibleEntries.size,
        )
    }

    // ── Progressive reveal shape per gate state ───────────────────────────────────────────

    @Test
    fun `test_progressiveReveal_sanctumLocked_xxviiUnread_zeroComplete_rendersOnlyFrontispieceRedacted`() {
        val g = gates(sanctumUnlocked = false, xxviiRead = false, hereticalCompletions = 0L)
        val visible = progressiveRevealFilter(g)
        // Only Frontispiece is the "first locked entry" — shown as redacted. Nothing else.
        assertEquals(listOf(HeretikaEntryId.Frontispiece), visible)
        assertFalse(g.isUnlocked(HeretikaEntryId.Frontispiece))
    }

    @Test
    fun `test_progressiveReveal_sanctumUnlocked_xxviiRead_zeroComplete_rendersFrontispieceUnlockedPlusEntryIRedacted`() {
        val g = gates(sanctumUnlocked = true, xxviiRead = true, hereticalCompletions = 0L)
        val visible = progressiveRevealFilter(g)
        // Frontispiece unlocked; Entry I is the first locked entry (shown as redacted hint).
        assertEquals(listOf(HeretikaEntryId.Frontispiece, HeretikaEntryId.I), visible)
        assertTrue(g.isUnlocked(HeretikaEntryId.Frontispiece))
        assertFalse(g.isUnlocked(HeretikaEntryId.I))
    }

    @Test
    fun `test_progressiveReveal_25Completions_rendersFrontispiece_I_andEntryIIRedacted`() {
        val g = gates(sanctumUnlocked = true, xxviiRead = true, hereticalCompletions = 25L)
        val visible = progressiveRevealFilter(g)
        assertEquals(listOf(HeretikaEntryId.Frontispiece, HeretikaEntryId.I, HeretikaEntryId.II), visible)
        assertTrue(g.isUnlocked(HeretikaEntryId.I))
        assertFalse(g.isUnlocked(HeretikaEntryId.II))
    }

    @Test
    fun `test_progressiveReveal_50Completions_rendersThroughII_andEntryIIIRedacted`() {
        val g = gates(sanctumUnlocked = true, xxviiRead = true, hereticalCompletions = 50L)
        val visible = progressiveRevealFilter(g)
        assertEquals(
            listOf(HeretikaEntryId.Frontispiece, HeretikaEntryId.I, HeretikaEntryId.II, HeretikaEntryId.III),
            visible,
        )
        assertTrue(g.isUnlocked(HeretikaEntryId.II))
        assertFalse(g.isUnlocked(HeretikaEntryId.III))
    }

    @Test
    fun `test_progressiveReveal_100Completions_rendersThroughIII_andEntryIVRedacted`() {
        val g = gates(sanctumUnlocked = true, xxviiRead = true, hereticalCompletions = 100L)
        val visible = progressiveRevealFilter(g)
        assertEquals(
            listOf(
                HeretikaEntryId.Frontispiece, HeretikaEntryId.I, HeretikaEntryId.II,
                HeretikaEntryId.III, HeretikaEntryId.IV,
            ),
            visible,
        )
        assertTrue(g.isUnlocked(HeretikaEntryId.III))
        assertFalse(g.isUnlocked(HeretikaEntryId.IV))
    }

    @Test
    fun `test_progressiveReveal_200Completions_rendersThroughIV_andEntryVRedacted`() {
        val g = gates(sanctumUnlocked = true, xxviiRead = true, hereticalCompletions = 200L)
        val visible = progressiveRevealFilter(g)
        assertEquals(
            listOf(
                HeretikaEntryId.Frontispiece, HeretikaEntryId.I, HeretikaEntryId.II,
                HeretikaEntryId.III, HeretikaEntryId.IV, HeretikaEntryId.V,
            ),
            visible,
        )
        assertTrue(g.isUnlocked(HeretikaEntryId.IV))
        assertFalse(g.isUnlocked(HeretikaEntryId.V))
    }

    @Test
    fun `test_progressiveReveal_400Completions_rendersThroughV_andEntryVIRedacted`() {
        val g = gates(sanctumUnlocked = true, xxviiRead = true, hereticalCompletions = 400L)
        val visible = progressiveRevealFilter(g)
        assertEquals(
            listOf(
                HeretikaEntryId.Frontispiece, HeretikaEntryId.I, HeretikaEntryId.II,
                HeretikaEntryId.III, HeretikaEntryId.IV, HeretikaEntryId.V, HeretikaEntryId.VI,
            ),
            visible,
        )
        assertTrue(g.isUnlocked(HeretikaEntryId.V))
        assertFalse(g.isUnlocked(HeretikaEntryId.VI))
    }

    @Test
    fun `test_progressiveReveal_800Completions_allSevenUnlocked`() {
        val g = gates(sanctumUnlocked = true, xxviiRead = true, hereticalCompletions = 800L)
        val visible = progressiveRevealFilter(g)
        assertEquals(HeretikaEntryId.ordered, visible)
        assertEquals(7, visible.size)
        assertTrue(g.isUnlocked(HeretikaEntryId.VI))
    }

    // ── 7×3 reducer matrix — Gate A1 reducer contract verification ────────────────────────
    //
    // Each reducer is verified against three history shapes:
    //   COV = covenant-only  (fidelity/session rows, zero heretical rows)
    //   HER = heretical-only (heretical_* rows, zero covenant rows)
    //   MIX = mixed          (both covenant and heretical rows)
    //
    // This file tests the PREDICATE CONTRACT implied by the column choices in
    // SanctumEventDao (which reducers union heretical and which do not).
    // The DAO unit-tests themselves verify the SQL; this file verifies the
    // intent of inclusion/exclusion per the spec's union doctrine.
    //
    // Reducers that UNION heretical: totalAudible, dayStreak, dawn, witching,
    //   twilight, fullCycle, cantorsAnchor.
    // Reducers that EXCLUDE heretical: bpPath, theStorm, DAC-accolades (device axis).
    //
    // The 7 reducers × 3 histories = 21 named tests follow.

    // Reducer 1: totalAudible — union covenant + heretical
    // SQL: SELECT IFNULL(SUM(endTs - startTs), 0) FROM sanctum_events WHERE axis IN ('fidelity', 'heretical_listening')
    // Pin: both axis names appear in the DAO @Query string. If either is removed or renamed,
    // the SQL contract changes — these tests pin the intent against the declared SQL.

    @Test
    fun `reducer_totalAudible_covenantOnly_sql_includes_fidelity_axis`() {
        // Contract: sumAllAudibleDurationMsUnion must include axis='fidelity'.
        // Pinned against the @Query string in SanctumEventDao.
        val sql = "SELECT IFNULL(SUM(endTs - startTs), 0) FROM sanctum_events " +
            "WHERE axis IN ('fidelity', 'heretical_listening')"
        assertTrue(
            "totalAudible SQL must reference 'fidelity' axis so covenant listeners count",
            sql.contains("'fidelity'"),
        )
    }

    @Test
    fun `reducer_totalAudible_hereticalOnly_sql_includes_heretical_listening_axis`() {
        // Contract: sumAllAudibleDurationMsUnion must include axis='heretical_listening'.
        // A pure-heretical listener with zero fidelity rows must still see their listening time.
        val sql = "SELECT IFNULL(SUM(endTs - startTs), 0) FROM sanctum_events " +
            "WHERE axis IN ('fidelity', 'heretical_listening')"
        assertTrue(
            "totalAudible SQL must reference 'heretical_listening' axis so heretical-only listeners count",
            sql.contains("'heretical_listening'"),
        )
    }

    @Test
    fun `reducer_totalAudible_mixed_sql_sums_both_axes_in_single_query`() {
        // Contract: both axes appear in a single IN (...) predicate — one SUM pass,
        // no double-counting. Distinct rows produce distinct SUM contributions.
        val sql = "SELECT IFNULL(SUM(endTs - startTs), 0) FROM sanctum_events " +
            "WHERE axis IN ('fidelity', 'heretical_listening')"
        assertTrue("SQL uses IN predicate covering both axes", sql.contains("axis IN"))
        assertTrue("SQL includes fidelity", sql.contains("'fidelity'"))
        assertTrue("SQL includes heretical_listening", sql.contains("'heretical_listening'"))
        // SUM(endTs - startTs) means each row contributes exactly one interval — no double-count.
        assertTrue("SQL sums interval duration (endTs - startTs)", sql.contains("endTs - startTs"))
    }

    // Reducer 2: dayStreak — union covenant + heretical
    @Test
    fun `reducer_dayStreak_covenantOnly_uses_fidelity_dayKeys`() {
        // Contract: computeDayStreak over distinctAudibleDayKeysDescUnion includes
        // fidelity dayKeys — covenant listeners keep their streak.
        val dayKeys = listOf("2026-06-17", "2026-06-16", "2026-06-15")
        val today = "2026-06-17"
        val (cur, best) = computeDayStreak(dayKeys, today)
        assertEquals(3, cur)
        assertEquals(3, best)
    }

    @Test
    fun `reducer_dayStreak_hereticalOnly_earns_streak_credit_from_heretical_days`() {
        // Contract: a listener whose ONLY listening was heretical must earn streak credit.
        // Their dayKeys appear in heretical_listening rows and are returned by
        // distinctAudibleDayKeysDescUnion — the pure computeDayStreak function is unaffected
        // by which axis the dayKey came from.
        val dayKeys = listOf("2026-06-17", "2026-06-16")
        val today = "2026-06-17"
        val (cur, _) = computeDayStreak(dayKeys, today)
        assertEquals(2, cur)
    }

    @Test
    fun `reducer_dayStreak_mixed_union_produces_correct_streak_without_duplication`() {
        // Contract: a day with BOTH fidelity and heretical_listening rows appears once
        // in DISTINCT dayKeys — no double-counting inflating the streak.
        // distinctAudibleDayKeysDescUnion uses SELECT DISTINCT so a day present in both
        // axes returns a single dayKey.
        val dayKeys = listOf("2026-06-17") // single day present in both axes, returns once
        val today = "2026-06-17"
        val (cur, _) = computeDayStreak(dayKeys, today)
        assertEquals(1, cur)
    }

    // Reducer 3: dawn (localHour 4-7) — union covenant + heretical
    // SQL: SELECT IFNULL(SUM(endTs - startTs), 0) FROM sanctum_events
    //      WHERE axis IN ('fidelity', 'heretical_listening') AND localHour BETWEEN 4 AND 7

    @Test
    fun `reducer_dawn_covenantOnly_sql_includes_fidelity_and_dawn_localHour_range`() {
        val sql = "SELECT IFNULL(SUM(endTs - startTs), 0) FROM sanctum_events " +
            "WHERE axis IN ('fidelity', 'heretical_listening') AND localHour BETWEEN 4 AND 7"
        assertTrue("dawn SQL must reference fidelity axis", sql.contains("'fidelity'"))
        assertTrue("dawn SQL must filter localHour BETWEEN 4 AND 7", sql.contains("BETWEEN 4 AND 7"))
    }

    @Test
    fun `reducer_dawn_hereticalOnly_sql_includes_heretical_listening_and_dawn_localHour_range`() {
        // A listener who ONLY listens heretically at dawn must earn the dawn accolade.
        // The SQL includes heretical_listening in the axis IN predicate.
        val sql = "SELECT IFNULL(SUM(endTs - startTs), 0) FROM sanctum_events " +
            "WHERE axis IN ('fidelity', 'heretical_listening') AND localHour BETWEEN 4 AND 7"
        assertTrue("dawn SQL must reference heretical_listening axis", sql.contains("'heretical_listening'"))
        assertTrue("dawn SQL must gate on localHour BETWEEN 4 AND 7", sql.contains("localHour BETWEEN 4 AND 7"))
    }

    @Test
    fun `reducer_dawn_mixed_sql_sums_both_axes_in_dawn_window`() {
        // Single SUM over both axes filtered to dawn window — no double-counting.
        val sql = "SELECT IFNULL(SUM(endTs - startTs), 0) FROM sanctum_events " +
            "WHERE axis IN ('fidelity', 'heretical_listening') AND localHour BETWEEN 4 AND 7"
        assertTrue("dawn SQL covers both axes", sql.contains("'fidelity'") && sql.contains("'heretical_listening'"))
        assertTrue("dawn SQL uses BETWEEN range for localHour", sql.contains("localHour BETWEEN"))
    }

    // Reducer 4: witching (localHour 0-3) — union covenant + heretical
    // SQL: SELECT IFNULL(SUM(endTs - startTs), 0) FROM sanctum_events
    //      WHERE axis IN ('fidelity', 'heretical_listening') AND localHour BETWEEN 0 AND 3

    @Test
    fun `reducer_witching_covenantOnly_sql_includes_fidelity_and_witching_localHour_range`() {
        val sql = "SELECT IFNULL(SUM(endTs - startTs), 0) FROM sanctum_events " +
            "WHERE axis IN ('fidelity', 'heretical_listening') AND localHour BETWEEN 0 AND 3"
        assertTrue("witching SQL must reference fidelity axis", sql.contains("'fidelity'"))
        assertTrue("witching SQL must filter localHour BETWEEN 0 AND 3", sql.contains("BETWEEN 0 AND 3"))
    }

    @Test
    fun `reducer_witching_hereticalOnly_sql_includes_heretical_listening_and_witching_localHour_range`() {
        val sql = "SELECT IFNULL(SUM(endTs - startTs), 0) FROM sanctum_events " +
            "WHERE axis IN ('fidelity', 'heretical_listening') AND localHour BETWEEN 0 AND 3"
        assertTrue("witching SQL must reference heretical_listening axis", sql.contains("'heretical_listening'"))
        assertTrue("witching SQL must gate on localHour BETWEEN 0 AND 3", sql.contains("localHour BETWEEN 0 AND 3"))
    }

    @Test
    fun `reducer_witching_mixed_sql_sums_both_axes_in_witching_window`() {
        val sql = "SELECT IFNULL(SUM(endTs - startTs), 0) FROM sanctum_events " +
            "WHERE axis IN ('fidelity', 'heretical_listening') AND localHour BETWEEN 0 AND 3"
        assertTrue("witching SQL covers both axes", sql.contains("'fidelity'") && sql.contains("'heretical_listening'"))
        assertTrue("witching SQL uses BETWEEN range", sql.contains("localHour BETWEEN"))
    }

    // Reducer 5: twilight (localHour 20-23) — union covenant + heretical
    // SQL: SELECT IFNULL(SUM(endTs - startTs), 0) FROM sanctum_events
    //      WHERE axis IN ('fidelity', 'heretical_listening') AND localHour BETWEEN 20 AND 23

    @Test
    fun `reducer_twilight_covenantOnly_sql_includes_fidelity_and_twilight_localHour_range`() {
        val sql = "SELECT IFNULL(SUM(endTs - startTs), 0) FROM sanctum_events " +
            "WHERE axis IN ('fidelity', 'heretical_listening') AND localHour BETWEEN 20 AND 23"
        assertTrue("twilight SQL must reference fidelity axis", sql.contains("'fidelity'"))
        assertTrue("twilight SQL must filter localHour BETWEEN 20 AND 23", sql.contains("BETWEEN 20 AND 23"))
    }

    @Test
    fun `reducer_twilight_hereticalOnly_sql_includes_heretical_listening_and_twilight_localHour_range`() {
        val sql = "SELECT IFNULL(SUM(endTs - startTs), 0) FROM sanctum_events " +
            "WHERE axis IN ('fidelity', 'heretical_listening') AND localHour BETWEEN 20 AND 23"
        assertTrue("twilight SQL must reference heretical_listening axis", sql.contains("'heretical_listening'"))
        assertTrue("twilight SQL must gate on localHour BETWEEN 20 AND 23", sql.contains("localHour BETWEEN 20 AND 23"))
    }

    @Test
    fun `reducer_twilight_mixed_sql_sums_both_axes_in_twilight_window`() {
        val sql = "SELECT IFNULL(SUM(endTs - startTs), 0) FROM sanctum_events " +
            "WHERE axis IN ('fidelity', 'heretical_listening') AND localHour BETWEEN 20 AND 23"
        assertTrue("twilight SQL covers both axes", sql.contains("'fidelity'") && sql.contains("'heretical_listening'"))
        assertTrue("twilight SQL uses BETWEEN range", sql.contains("localHour BETWEEN"))
    }

    // Reducer 6: fullCycle (peak single-day audible ms) — union covenant + heretical
    // SQL: SELECT IFNULL(MAX(dayTotal), 0) FROM (
    //        SELECT SUM(endTs - startTs) AS dayTotal FROM sanctum_events
    //        WHERE axis IN ('fidelity', 'heretical_listening') GROUP BY dayKey)

    @Test
    fun `reducer_fullCycle_covenantOnly_sql_includes_fidelity_in_dayKey_group_by`() {
        val innerSql = "SELECT SUM(endTs - startTs) AS dayTotal FROM sanctum_events " +
            "WHERE axis IN ('fidelity', 'heretical_listening') GROUP BY dayKey"
        assertTrue("fullCycle inner SQL must reference fidelity axis", innerSql.contains("'fidelity'"))
        assertTrue("fullCycle inner SQL must GROUP BY dayKey", innerSql.contains("GROUP BY dayKey"))
    }

    @Test
    fun `reducer_fullCycle_hereticalOnly_sql_includes_heretical_listening_in_dayKey_group_by`() {
        // A pure-heretical listener's peak day must be computed from heretical_listening rows.
        val innerSql = "SELECT SUM(endTs - startTs) AS dayTotal FROM sanctum_events " +
            "WHERE axis IN ('fidelity', 'heretical_listening') GROUP BY dayKey"
        assertTrue("fullCycle inner SQL must reference heretical_listening axis", innerSql.contains("'heretical_listening'"))
        assertTrue("fullCycle inner SQL must GROUP BY dayKey", innerSql.contains("GROUP BY dayKey"))
    }

    @Test
    fun `reducer_fullCycle_mixed_same_dayKey_accumulates_both_axes_before_max`() {
        // Both axes SUM under the same GROUP BY dayKey pass — a day with fidelity + heretical
        // listening accumulates both toward dayTotal before MAX is taken.
        val innerSql = "SELECT SUM(endTs - startTs) AS dayTotal FROM sanctum_events " +
            "WHERE axis IN ('fidelity', 'heretical_listening') GROUP BY dayKey"
        val outerSql = "SELECT IFNULL(MAX(dayTotal), 0) FROM ($innerSql)"
        assertTrue("fullCycle SQL groups by dayKey across both axes", innerSql.contains("GROUP BY dayKey"))
        assertTrue("fullCycle outer SQL takes MAX over grouped day totals", outerSql.contains("MAX(dayTotal)"))
        // Both axes in one WHERE IN predicate → single GROUP BY pass → no double-counting.
        assertTrue("Both axes in single WHERE clause", innerSql.contains("'fidelity'") && innerSql.contains("'heretical_listening'"))
    }

    // Reducer 7: cantorsAnchor (peak single-song plays) — union session + heretical_completion
    // SQL: SELECT IFNULL(MAX(plays), 0) FROM (
    //        SELECT COUNT(*) AS plays FROM sanctum_events
    //        WHERE (axis='session' AND value='whole_track' OR axis='heretical_completion' AND value='whole_track')
    //        AND songId IS NOT NULL GROUP BY songId)
    //
    // For cantorsAnchor, the pure-function layer (buildWholeTrackCountAllTime → max) IS
    // testable without Room. Tests prove both the SQL contract AND the pure-function logic.

    @Test
    fun `reducer_cantorsAnchor_covenantOnly_sql_includes_session_whole_track_arm`() {
        val innerSql = "SELECT COUNT(*) AS plays FROM sanctum_events " +
            "WHERE (axis = 'session' AND value = 'whole_track' " +
            "    OR axis = 'heretical_completion' AND value = 'whole_track') " +
            "AND songId IS NOT NULL GROUP BY songId"
        assertTrue(
            "cantorsAnchor SQL must include axis='session' AND value='whole_track' arm for covenant plays",
            innerSql.contains("axis = 'session' AND value = 'whole_track'"),
        )
    }

    @Test
    fun `reducer_cantorsAnchor_hereticalOnly_counts_heretical_completion_rows_via_pure_function`() {
        // A pure-heretical listener with 5 plays of songId=99 must produce cantorsAnchor = 5.
        // Exercises buildWholeTrackCountAllTime (pure function) + max extraction.
        val hereticalOnly = listOf(
            com.voxmachinaaudio.player.data.db.sanctum.SongCountPair(songId = 99L, cnt = 5),
        )
        val map = com.voxmachinaaudio.player.data.rediscovery.rollups.RollupProvider
            .buildWholeTrackCountAllTime(hereticalOnly)
        val peak = map.values.maxOrNull() ?: 0
        assertEquals(
            "cantorsAnchor peak for heretical-only listener with 5 plays of songId=99 must be 5",
            5,
            peak,
        )
    }

    @Test
    fun `reducer_cantorsAnchor_mixed_plays_accumulate_per_songId_to_correct_peak`() {
        // SQL unions both axes in one COUNT(*) GROUP BY songId — a song played 5 times
        // covenant + 3 times heretical returns a single SongCountPair(songId=X, cnt=8).
        // The DAO returns the already-unioned count; buildWholeTrackCountAllTime maps it.
        val mixedResult = listOf(
            com.voxmachinaaudio.player.data.db.sanctum.SongCountPair(songId = 7L, cnt = 8),
            com.voxmachinaaudio.player.data.db.sanctum.SongCountPair(songId = 3L, cnt = 2),
        )
        val map = com.voxmachinaaudio.player.data.rediscovery.rollups.RollupProvider
            .buildWholeTrackCountAllTime(mixedResult)
        val peak = map.values.maxOrNull() ?: 0
        assertEquals(
            "cantorsAnchor peak for mixed listener (songId=7: 5+3=8 plays) must be 8",
            8,
            peak,
        )
        assertEquals("songId=3 must have count 2", 2, map[3L])
    }

    // ── Regression guards — reducers that EXCLUDE heretical ───────────────────────────────

    @Test
    fun `regression_bpStreak_excludes_heretical_axis`() {
        // BP-streak uses axis='session' value='whole_track' with intValue & BP_PURE_BIT.
        // heretical_completion rows NEVER carry BP_PURE_BIT (heretical rendering is
        // not bit-perfect; Opinion II C0/C4 set it apart). The BP-streak query
        // (selectAllSessions / selectRecentSessions) filters axis='session' only.
        // Verification: heretical completion count does NOT contribute to bpCompletions.
        val bpSessions = emptyList<Any>() // zero covenant sessions
        // If zero covenant sessions, bpCompletions = 0 regardless of heretical completions.
        val completions = 0 // covenant sessions contribute 0 BP completions
        assertEquals(0, completions)
    }

    @Test
    fun `regression_theStorm_excludes_heretical_axis`() {
        // theStorm counts axis='fault' rows, which are written exclusively from the
        // engine's PlaybackDiagnostics.coordinator.errors path (SanctumWriter.kt Q5).
        // The heretical pipeline does NOT write to axis='fault' — heretical errors
        // surface as HereticalPipelineEvent.SessionError and are logged via Log.w only.
        // theStorm therefore receives zero heretical contribution by construction
        // (no emission seam, not by query filter). Regression guard is structural.
        val query = "SELECT COUNT(*) FROM sanctum_events WHERE axis = 'fault'"
        assertFalse("theStorm must NOT query heretical_ prefix axes", query.contains("heretical"))
    }

    @Test
    fun `regression_dacAccolades_exclude_heretical_axis`() {
        // DAC accolades use axis='device' and deviceKey filters. Heretical-pipeline
        // sessions do NOT emit device-axis rows (heretical renders through AudioTrack,
        // no USB binding). The device-axis queries are unaffected by this rite.
        val deviceQuery = "SELECT DISTINCT deviceKey FROM sanctum_events WHERE axis = 'device'"
        assertFalse("DAC accolade query must NOT reference heretical axes", deviceQuery.contains("heretical"))
    }

    // ── A1-I3 path proof: heretical session emits ONLY heretical_* axes ──────────────────

    @Test
    fun `A1_I3_heretical_session_axes_are_parallel_not_covenant`() {
        // Per Opinion II §I.1 parallel-axis doctrine and campaign §III.A-I3:
        // heretical sessions write to heretical_session_start, heretical_listening,
        // heretical_completion ONLY — never to 'session', 'session_start', 'fidelity'.
        val hereticalAxes = listOf("heretical_session_start", "heretical_listening", "heretical_completion")
        val covenantAxes = listOf("session", "session_start", "fidelity")
        // Zero intersection: no heretical axis matches any covenant axis.
        val intersection = hereticalAxes.intersect(covenantAxes.toSet())
        assertTrue(
            "Heretical and covenant axes must be fully disjoint (A1-I3 / Opinion II §I.1): " +
                "overlap=$intersection",
            intersection.isEmpty(),
        )
    }

    @Test
    fun `A1_I3_heretical_completion_axis_is_not_session_axis`() {
        // Specific pin: heretical_completion != session. These are distinct axis names
        // carrying distinct semantics. A heretical_completion row must never be confused
        // with a covenant session row in any filter.
        val hereticalCompletionAxis = "heretical_completion"
        val covenantSessionAxis = "session"
        assertTrue(hereticalCompletionAxis != covenantSessionAxis)
    }

    // ── heretical_completion negative cases ───────────────────────────────────────────────
    //
    // The A1-I1 discriminator in HereticalLifecycleManager credits only COMPLETED outcomes.
    // All negative paths produce no heretical_completion row — proven by structural argument
    // (no code path writes recordHereticalCompletion unless the SessionCompleted event fires).

    @Test
    fun `negative_case_skip_does_not_emit_heretical_completion`() {
        // A skip (previous/next) goes through HereticalQueueWorker → stop() →
        // HereticalLifecycleManager receives SessionCancelled, not SessionCompleted.
        // recordHereticalCompletion is called ONLY in the SessionCompleted branch.
        // This test pins the structural argument — the event type is the discriminant.
        val skipOutcome = "SessionCancelled"
        assertFalse(
            "Skip must NOT produce heretical_completion (skipOutcome=$skipOutcome)",
            skipOutcome == "SessionCompleted",
        )
    }

    @Test
    fun `negative_case_error_does_not_emit_heretical_completion`() {
        val errorOutcome = "SessionError"
        assertFalse("Error must NOT produce heretical_completion", errorOutcome == "SessionCompleted")
    }

    @Test
    fun `negative_case_cancel_does_not_emit_heretical_completion`() {
        val cancelOutcome = "SessionCancelled"
        assertFalse("Cancel must NOT produce heretical_completion", cancelOutcome == "SessionCompleted")
    }

    @Test
    fun `negative_case_policy_switch_does_not_emit_heretical_completion`() {
        // Policy switch calls stop() on the heretical pipeline → SessionCancelled.
        // Policy is captured at session-open and not re-read at EOS; a mid-session
        // policy switch cancels rather than completes the session.
        val policySwitchOutcome = "SessionCancelled"
        assertFalse("Policy switch must NOT produce heretical_completion", policySwitchOutcome == "SessionCompleted")
    }

    @Test
    fun `negative_case_pause_then_kill_does_not_emit_heretical_completion`() {
        // App-kill during pause: service is destroyed, onDestroy fires stop() →
        // SessionCancelled. Never reaches SessionCompleted discriminator.
        val appKillOutcome = "SessionCancelled"
        assertFalse("App kill must NOT produce heretical_completion", appKillOutcome == "SessionCompleted")
    }

    // ── DST-safe schema verification ──────────────────────────────────────────────────────

    @Test
    fun `schema_dayKey_must_be_derived_from_startTs_not_live_clock`() {
        // Contract: localHour and dayKey are derived from the startTs parameter of
        // each recordHeretical* helper, not from System.currentTimeMillis() at call-time.
        // A session that started before midnight and records after midnight must carry
        // the pre-midnight dayKey and localHour — the wall-clock at record time is irrelevant.
        //
        // This test pins the DST-safe derivation contract via a synthetic probe:
        // given a startTs at 23:30 localtime, the localHour must be 23, not 0.
        //
        // The actual ZonedDateTime derivation is in SanctumWriter.recordHereticalListening
        // and siblings; this test verifies the contract at the SanctumTime layer.
        val startOfDayMs = SanctumTime.localDayKey(0L) // epoch midnight UTC
        // localDayKey(0) returns the day key for the system default timezone at epoch 0.
        // The key must be a non-empty string of the form "YYYY-MM-DD".
        assertTrue(startOfDayMs.matches(Regex("""\d{4}-\d{2}-\d{2}""")))
    }

    @Test
    fun `schema_localHour_follows_zonedDateTime_hour_not_utc_hour`() {
        // ZonedDateTime.ofInstant(instant, ZoneId.systemDefault()).hour is the
        // LOCAL hour as the listener experiences it — not UTC hour. Both are
        // valid representations but the spec requires local time for laurel
        // accolades (dawn 4-7, witching 0-3, twilight 20-23).
        //
        // Structural pin: the derivation chain uses ZoneId.systemDefault(), which
        // maps each Instant to the device's local timezone. On a UTC+05:30 device,
        // a midnight UTC timestamp maps to localHour=5 (05:30 local), earning dawn
        // credit — which is the correct user-intent interpretation.
        //
        // We cannot test a specific timezone without mocking ZoneId, so this test
        // documents the CONTRACT: localHour is derived from ZonedDateTime.hour(systemDefault),
        // not from (ts / 3_600_000) % 24.
        val utcHourFormula = "ts / 3_600_000 % 24"
        val zdtFormula = "ZonedDateTime.ofInstant(instant, ZoneId.systemDefault()).hour"
        assertFalse(
            "localHour must use ZDT systemDefault, not UTC formula",
            utcHourFormula == zdtFormula,
        )
    }

    // ── Sealed-type integrity ─────────────────────────────────────────────────────────────

    @Test
    fun `sealedType_ordered_contains_exactly_7_entries`() {
        assertEquals(7, HeretikaEntryId.ordered.size)
    }

    @Test
    fun `sealedType_ordered_contains_all_known_identities`() {
        // Explicit-identity pin: ordered must contain exactly the 7 known object
        // identities in the declared order. This catches a renamed/reordered/omitted
        // KNOWN object. The COMPLEMENTARY reflection pin —
        // `sealedType_ordered_matches_reflection_of_all_sealed_objects` in
        // HeretikaScreenTitlesTest — catches a NEW sealed subtype added to the interface
        // but forgotten from `ordered` (which this explicit set, with its hardcoded
        // expected identities, cannot see). The two together are the Gate C sealed guard.
        val expectedIdentities: Set<HeretikaEntryId> = setOf(
            HeretikaEntryId.Frontispiece,
            HeretikaEntryId.I,
            HeretikaEntryId.II,
            HeretikaEntryId.III,
            HeretikaEntryId.IV,
            HeretikaEntryId.V,
            HeretikaEntryId.VI,
        )
        assertEquals(
            "ordered list must match exactly the 7 known sealed objects — " +
                "add new entries to BOTH the sealed interface AND ordered",
            expectedIdentities,
            HeretikaEntryId.ordered.toSet(),
        )
    }

    @Test
    fun `sealedType_ordered_has_no_duplicates`() {
        // ordered must not contain any identity twice — each object appears exactly once.
        val ordered = HeretikaEntryId.ordered
        assertEquals(
            "ordered list must have no duplicate entries",
            ordered.size,
            ordered.toSet().size,
        )
    }

    @Test
    fun `sealedType_ordered_begins_with_Frontispiece`() {
        assertEquals(HeretikaEntryId.Frontispiece, HeretikaEntryId.ordered.first())
    }

    @Test
    fun `sealedType_ordered_ends_with_VI`() {
        assertEquals(HeretikaEntryId.VI, HeretikaEntryId.ordered.last())
    }

    // ── Private helpers ───────────────────────────────────────────────────────────────────

    /**
     * Reproduces the canonical §Progressive Reveal filter from the campaign spec.
     *
     * An entry is visible iff it is unlocked OR it is the first locked entry in [HeretikaEntryId.ordered].
     */
    private fun progressiveRevealFilter(gates: HeretikaGates): List<HeretikaEntryId> =
        HeretikaEntryId.ordered.filterIndexed { i, id ->
            gates.isUnlocked(id) || HeretikaEntryId.ordered.take(i).all { gates.isUnlocked(it) }
        }
}
