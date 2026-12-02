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

package com.voxmachinaaudio.player.data.db

import androidx.room.Room
import com.voxmachinaaudio.player.data.db.sanctum.SanctumEventEntity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * Restore round-trip proof for `SanctumEventDao.auguryUnlockedFlow()`.
 *
 * ## What this test proves
 *
 * After a `.vox-annal` restore, an `augury_unlock` row is present in `sanctum_events`
 * but the DataStore preference `RediscoveryPreferenceStore.auguryUnlockAnnounced` is at
 * its install default (`false`). This test verifies that `auguryUnlockedFlow()` emits
 * `true` in that scenario — proving the Codex "Auguries Vouchsafed" (XXXV) gate
 * derives from the CARRIED fact, not the non-carried DataStore preference.
 *
 * ## Cohorts covered
 *
 * Two `augury_unlock` row variants exist in the wild:
 *
 * 1. **Precise row** — `axis='augury_unlock'`, `value=<DAC slug>`. Written by
 *    [AuguryUnlockAnnouncer.checkAndAnnounce] at the false→true transition of the
 *    preference guard (the co-write side).
 *
 * 2. **Approximate row** — `axis='augury_unlock'`, `value='approximate'`. Written by
 *    [AuguryUnlockAnnouncer.maybeRunInstallFixup] for listeners who upgraded before the
 *    co-write was introduced. The `auguryUnlockedFlow()` query has no `value` filter,
 *    so both rows satisfy the EXISTS predicate.
 *
 * Both cohorts are exercised in independent test cases below.
 *
 * ## DataStore isolation
 *
 * The DataStore preference is NOT consulted in this test. Each test case inserts an
 * `augury_unlock` row directly into the in-memory Room database (simulating a restore
 * path), then asserts `auguryUnlockedFlow().first() == true`. This proves the flow
 * derives exclusively from the row — the preference remains at its default value
 * (`false`) throughout, confirming it plays no role in the gate.
 *
 * ## No schema bump
 *
 * `auguryUnlockedFlow()` is a new query on the existing `sanctum_events` table.
 * No migration is involved. `fallbackToDestructiveMigration()` is used for the
 * in-memory test database (same pattern as [SanctumOneShotAtomicityRobolectricTest]).
 *
 * Rite of the Faithful Annal — execution gate (test deliverable 5b).
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class SanctumEventDaoAuguryUnlockedFlowRobolectricTest {

    private lateinit var db: AppDatabase

    @Before
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())

        db = Room.inMemoryDatabaseBuilder(
            RuntimeEnvironment.getApplication(),
            AppDatabase::class.java,
        )
            .fallbackToDestructiveMigration()
            .allowMainThreadQueries()
            .build()
    }

    @After
    fun tearDown() {
        if (::db.isInitialized) db.close()
        // Pairs @Before's Dispatchers.setMain() — an unpaired setMain leaks the
        // UnconfinedTestDispatcher as the global Main delegate into whichever
        // test class runs next (see QueueDomainScannerTest for the full writeup).
        Dispatchers.resetMain()
    }

    // ─── baseline: no augury_unlock row → false ───────────────────────────────

    @Test
    fun `auguryUnlockedFlow_emits_false_when_no_augury_unlock_row_exists`() = runBlocking {
        val dao = db.sanctumEventDao()

        // Empty DB — no augury_unlock row inserted.
        val result = dao.auguryUnlockedFlow().first()

        assertFalse(
            "auguryUnlockedFlow() must emit false when no augury_unlock row is present " +
                "(empty DB, DataStore preference at default false — both absent).",
            result,
        )
    }

    // ─── cohort 1: precise row (value = DAC slug) → true ─────────────────────

    @Test
    fun `auguryUnlockedFlow_emits_true_for_precise_row_with_dac_slug_value`() = runBlocking {
        val dao = db.sanctumEventDao()

        // Simulate restore: insert a precise augury_unlock row (value = DAC slug).
        // DataStore preference is NOT set — default false throughout.
        dao.insert(
            SanctumEventEntity(
                startTs = 1_700_000_000_000L,
                endTs = 1_700_000_000_000L,
                dayKey = "2025-11-14",
                axis = "augury_unlock",
                value = "topping_e30",
                intValue = null,
                songId = null,
                albumId = null,
                artistId = null,
                deviceKey = null,
                localHour = 20,
            ),
        )

        val result = dao.auguryUnlockedFlow().first()

        assertTrue(
            "auguryUnlockedFlow() must emit true when a precise augury_unlock row exists " +
                "(value='topping_e30', DataStore preference at default false). " +
                "Proves the Auguries Vouchsafed gate derives from the carried row, " +
                "not the install-bound preference. Rite of the Faithful Annal — cohort 1.",
            result,
        )
    }

    // ─── cohort 2: approximate row (value = 'approximate') → true ────────────

    @Test
    fun `auguryUnlockedFlow_emits_true_for_approximate_fixup_row`() = runBlocking {
        val dao = db.sanctumEventDao()

        // Simulate restore: insert an approximate fixup row (value = 'approximate').
        // This is the upgrade-cohort shape written by AuguryUnlockAnnouncer.maybeRunInstallFixup.
        // DataStore preference is NOT set — default false throughout.
        dao.insert(
            SanctumEventEntity(
                startTs = 1_700_000_000_000L,
                endTs = 1_700_000_000_000L,
                dayKey = "2025-11-14",
                axis = "augury_unlock",
                value = "approximate",
                intValue = null,
                songId = null,
                albumId = null,
                artistId = null,
                deviceKey = null,
                localHour = 20,
            ),
        )

        val result = dao.auguryUnlockedFlow().first()

        assertTrue(
            "auguryUnlockedFlow() must emit true when only an approximate fixup row exists " +
                "(value='approximate', DataStore preference at default false). " +
                "The axis-only EXISTS predicate must match both cohorts — no value filter. " +
                "Rite of the Faithful Annal — cohort 2 (upgrade-cohort fixup row).",
            result,
        )
    }

    // ─── both cohort rows present simultaneously → true ──────────────────────

    @Test
    fun `auguryUnlockedFlow_emits_true_when_both_precise_and_approximate_rows_exist`() = runBlocking {
        val dao = db.sanctumEventDao()

        dao.insert(
            SanctumEventEntity(
                startTs = 1_700_000_000_000L,
                endTs = 1_700_000_000_000L,
                dayKey = "2025-11-14",
                axis = "augury_unlock",
                value = "topping_e30",
                intValue = null,
                songId = null,
                albumId = null,
                artistId = null,
                deviceKey = null,
                localHour = 20,
            ),
        )
        dao.insert(
            SanctumEventEntity(
                startTs = 1_700_000_001_000L,
                endTs = 1_700_000_001_000L,
                dayKey = "2025-11-14",
                axis = "augury_unlock",
                value = "approximate",
                intValue = null,
                songId = null,
                albumId = null,
                artistId = null,
                deviceKey = null,
                localHour = 20,
            ),
        )

        val result = dao.auguryUnlockedFlow().first()

        assertTrue(
            "auguryUnlockedFlow() must emit true when both a precise and an approximate " +
                "augury_unlock row exist simultaneously (no value filter on the EXISTS predicate).",
            result,
        )
    }

    // ─── unrelated axis row does NOT unlock ──────────────────────────────────

    @Test
    fun `auguryUnlockedFlow_emits_false_when_only_unrelated_axis_row_exists`() = runBlocking {
        val dao = db.sanctumEventDao()

        // Insert a row with a different axis — must NOT satisfy the predicate.
        dao.insert(
            SanctumEventEntity(
                startTs = 1_700_000_000_000L,
                endTs = 1_700_000_000_000L,
                dayKey = "2025-11-14",
                axis = "session",
                value = "whole_track",
                intValue = null,
                songId = 42L,
                albumId = null,
                artistId = null,
                deviceKey = null,
                localHour = 20,
            ),
        )

        val result = dao.auguryUnlockedFlow().first()

        assertFalse(
            "auguryUnlockedFlow() must emit false when no augury_unlock row exists " +
                "(only an unrelated axis='session' row is present). " +
                "The EXISTS predicate is axis-specific.",
            result,
        )
    }
}
