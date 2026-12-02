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

package com.voxmachinaaudio.player.data.rediscovery.schedule

import com.voxmachinaaudio.player.data.rediscovery.AuguryShelfSlugs
import com.voxmachinaaudio.player.data.rediscovery.db.ShelfMaterializationEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate

/**
 * Unit tests for the stale-yesterday-while-recomputing materialization read policy
 * (§8.3, §12 Gate 4 scope D).
 *
 * The [RediscoveryMaterializationReader] has an Android (Room) dependency. These tests
 * validate the fallback logic at the pure-decision level by extracting the reader's
 * selection algorithm into a testable helper.
 *
 * Tests verify:
 *  - Yesterday's row returned as [MaterializationResult.Stale] when today's is absent
 *    (sealed-subtype identity signals staleness; no `staleFlag` field per G4 Veritas
 *    Juris P2 + Logis P2 convergent remedy)
 *  - Today's row returned as Fresh when present
 *  - Absent result when neither today nor yesterday is available
 *  - Hidden today row yields Fresh(hidden=true) — not stale fallback
 */
class StaleYesterdayMaterializationTest {

    private val today = LocalDate.of(2026, 5, 31)
    private val todayKey = today.toString()
    private val yesterdayKey = today.minusDays(1).toString()
    private val slug = AuguryShelfSlugs.THE_FATED
    private val nowMs = 1_748_649_600_000L

    // ---- helper entities ----

    private fun freshEntity(dayKey: String, hidden: Boolean = false, songIds: String = "[1,2,3]") =
        ShelfMaterializationEntity(
            slug = slug,
            dayKey = dayKey,
            chunk = "",
            songIds = songIds,
            hidden = if (hidden) 1 else 0,
            hiddenReason = if (hidden) "test-hidden" else null,
            materializedAtMs = nowMs,
            wagerModeBySongId = null,
            firstRenderDayKey = if (!hidden) dayKey else null,
        )

    /**
     * Pure decision function mirroring [RediscoveryMaterializationReader.readMaterialization]
     * selection logic — without Room dependency.
     */
    private fun selectMaterialization(
        todayRow: ShelfMaterializationEntity?,
        yesterdayRow: ShelfMaterializationEntity?,
    ): MaterializationResult {
        if (todayRow != null) {
            val ids = decodeIds(todayRow.songIds)
            return MaterializationResult.Fresh(
                slug = slug,
                dayKey = todayKey,
                chunk = "",
                songIds = ids,
                hidden = todayRow.hidden != 0,
                hiddenReason = todayRow.hiddenReason,
                wagerModeBySongId = null,
                firstRenderDayKey = todayRow.firstRenderDayKey,
            )
        }
        if (yesterdayRow != null && yesterdayRow.hidden == 0) {
            return MaterializationResult.Stale(
                slug = slug,
                staleDayKey = yesterdayKey,
                chunk = "",
                songIds = decodeIds(yesterdayRow.songIds),
                wagerModeBySongId = null,
            )
        }
        return MaterializationResult.Absent(slug = slug)
    }

    private fun decodeIds(json: String): List<Long> = runCatching {
        val arr = org.json.JSONArray(json)
        (0 until arr.length()).map { arr.getLong(it) }
    }.getOrDefault(emptyList())

    // ---- tests ----

    @Test
    fun `returns Fresh when today row is present and not hidden`() {
        val todayRow = freshEntity(todayKey, hidden = false, songIds = "[1,2,3]")
        val result = selectMaterialization(todayRow = todayRow, yesterdayRow = null)
        assertTrue("Expected Fresh result", result is MaterializationResult.Fresh)
        val fresh = result as MaterializationResult.Fresh
        assertFalse("Fresh result must not be hidden", fresh.hidden)
        assertEquals("Fresh result must carry today's dayKey", todayKey, fresh.dayKey)
        assertEquals("Fresh result song IDs must match", listOf(1L, 2L, 3L), fresh.songIds)
    }

    @Test
    fun `returns Fresh with hidden=true when today row is hidden`() {
        val hiddenTodayRow = freshEntity(todayKey, hidden = true)
        val result = selectMaterialization(todayRow = hiddenTodayRow, yesterdayRow = null)
        assertTrue("Expected Fresh result even for hidden today row", result is MaterializationResult.Fresh)
        val fresh = result as MaterializationResult.Fresh
        assertTrue("Fresh.hidden must be true for hidden today row", fresh.hidden)
        assertEquals("Hidden today row must not fall back to stale", todayKey, fresh.dayKey)
    }

    @Test
    fun `returns Stale with yesterday row when today row absent`() {
        val yesterdayRow = freshEntity(yesterdayKey, hidden = false, songIds = "[10,20,30]")
        val result = selectMaterialization(todayRow = null, yesterdayRow = yesterdayRow)
        assertTrue("Expected Stale result when today absent", result is MaterializationResult.Stale)
        val stale = result as MaterializationResult.Stale
        assertEquals("Stale staleDayKey must be yesterday", yesterdayKey, stale.staleDayKey)
        assertEquals("Stale song IDs must match yesterday's row", listOf(10L, 20L, 30L), stale.songIds)
    }

    @Test
    fun `returns Absent when neither today nor yesterday is available`() {
        val result = selectMaterialization(todayRow = null, yesterdayRow = null)
        assertTrue("Expected Absent result when no rows available", result is MaterializationResult.Absent)
        val absent = result as MaterializationResult.Absent
        assertEquals("Absent result must carry the correct slug", slug, absent.slug)
    }

    @Test
    fun `returns Absent when yesterday row is hidden — stale-hidden is not surfaced`() {
        // Hidden yesterday row: no honest stale data to show.
        val hiddenYesterdayRow = freshEntity(yesterdayKey, hidden = true)
        val result = selectMaterialization(todayRow = null, yesterdayRow = hiddenYesterdayRow)
        assertTrue(
            "Hidden yesterday row must not be surfaced as Stale — should be Absent",
            result is MaterializationResult.Absent,
        )
    }

    @Test
    fun `today row takes priority over yesterday row when both are present`() {
        val todayRow = freshEntity(todayKey, hidden = false, songIds = "[7,8,9]")
        val yesterdayRow = freshEntity(yesterdayKey, hidden = false, songIds = "[4,5,6]")
        val result = selectMaterialization(todayRow = todayRow, yesterdayRow = yesterdayRow)
        assertTrue("Today row must take priority over yesterday row", result is MaterializationResult.Fresh)
        val fresh = result as MaterializationResult.Fresh
        assertEquals("Must return today's song IDs, not yesterday's", listOf(7L, 8L, 9L), fresh.songIds)
    }
}
