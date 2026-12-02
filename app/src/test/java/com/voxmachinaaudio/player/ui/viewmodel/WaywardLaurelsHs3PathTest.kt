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

import androidx.room.Room
import com.voxmachinaaudio.player.data.db.AppDatabase
import com.voxmachinaaudio.player.data.db.sanctum.SanctumEventDao
import com.voxmachinaaudio.player.data.db.sanctum.SanctumEventEntity
import com.voxmachinaaudio.player.data.sanctum.LaurelCatalog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * H-S3 gate path test — "The Edge of the Eye" one-shot fires when
 * `sanctumUnlocked && xxviiRead && hFirstSessionTs != null` (Logis P0 — G3 fixup).
 *
 * ## Invariant
 *
 * H-S3 ([LaurelCatalog.hS3EdgeOfTheEye]) is the one-shot conferred when:
 *  1. `sanctumUnlocked` — the listener has tapped the ten-tap unlock sequence
 *     (`axis='ui_gesture' AND value='ten_taps'` row exists).
 *  2. `xxviiRead` — the listener has opened the Codex XXXIV page
 *     (`axis='one_shot' AND value='codex_xxvii_read'` row exists).
 *  3. `hFirstSessionTs != null` — at least one heretical session has started
 *     (`axis='heretical_session_start'` row exists).
 *
 * Absence of any single condition suppresses the one-shot. Presence of all three
 * fires it exactly once (the `recordOneShotIfAbsent` dedup ensures this; the gate
 * itself just evaluates the predicate and calls [addWaywardOneShot]).
 *
 * ## Approach
 *
 * The gate predicate is replicated directly against a real in-memory [SanctumEventDao]
 * (same technique as [WaywardLaurelsBuildDacCardIntegrationTest]). The DAO query is the
 * contract; testing it against Room (not a mock) proves the DB schema matches the predicate.
 *
 * Rite of the Wayward Laurels — G3 fixup, §III.C.9 H-S3. Origin: Logis P0.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class WaywardLaurelsHs3PathTest {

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

    private val dao: SanctumEventDao get() = db.sanctumEventDao()

    private suspend fun seedRow(axis: String, value: String, startTs: Long = 1_000L) {
        dao.insert(
            SanctumEventEntity(
                startTs = startTs,
                endTs = startTs,
                dayKey = "2026-01-01",
                axis = axis,
                value = value,
                deviceKey = null,
                localHour = 0,
            )
        )
    }

    /**
     * Replicates the H-S3 three-way gate predicate from [SanctumViewModel.computeListenerLaurelsState].
     *
     * Returns true only when all three conditions hold simultaneously:
     *  - `sanctumUnlocked`: `firstTenTapsTs()` returns non-null.
     *  - `xxviiRead`: `existsForAxisValue("one_shot","codex_xxvii_read")` returns true.
     *  - `hFirstSessionTs != null`: `firstHereticalSessionStartTs()` returns non-null.
     */
    private suspend fun hS3GateFires(): Boolean {
        val tenTapsTs = dao.firstTenTapsTs()
        val sanctumUnlocked = tenTapsTs != null
        val xxviiRead = dao.existsForAxisValue("one_shot", "codex_xxvii_read")
        val hFirstSessionTs = dao.firstHereticalSessionStartTs()
        return sanctumUnlocked && xxviiRead && (hFirstSessionTs != null)
    }

    // ─── Positive case: all three conditions satisfied ───────────────────────────────

    /**
     * H-S3 positive: with all three precondition rows seeded, the gate fires.
     *
     * Represents the listener who:
     * - Has tapped ten-taps unlock (Codex Heretika visible),
     * - Has opened and read the Codex XXXIV page (xxvii_read recorded),
     * - Has started at least one heretical session (heretical journey is live).
     */
    @Test
    fun `H-S3 gate fires when sanctumUnlocked, xxviiRead, and hFirstSessionTs are all satisfied`() = runBlocking {
        seedRow("ui_gesture", "ten_taps", startTs = 1_000L)               // sanctumUnlocked
        seedRow("one_shot", "codex_xxvii_read", startTs = 2_000L)         // xxviiRead
        seedRow("heretical_session_start", "start", startTs = 3_000L)     // hFirstSessionTs

        val fires = hS3GateFires()

        assertTrue(
            "H-S3 (Edge of the Eye) must fire when sanctumUnlocked && xxviiRead && hFirstSessionTs != null",
            fires,
        )
        // Confirm the one-shot is registered in the catalog.
        assertNotNull("LaurelCatalog.hS3EdgeOfTheEye must be non-null", LaurelCatalog.hS3EdgeOfTheEye)
    }

    // ─── Negative cases: gate stays dark when any condition is absent ─────────────────

    /**
     * H-S3 negative: without the ten_taps unlock row, sanctumUnlocked is false → gate suppressed.
     */
    @Test
    fun `H-S3 gate suppressed when sanctumUnlocked is false`() = runBlocking {
        // No ten_taps row.
        seedRow("one_shot", "codex_xxvii_read", startTs = 2_000L)
        seedRow("heretical_session_start", "start", startTs = 3_000L)

        val fires = hS3GateFires()

        assertFalse("H-S3 must stay dark when ten_taps row is absent (sanctumUnlocked = false)", fires)
    }

    /**
     * H-S3 negative: without the codex_xxvii_read row, xxviiRead is false → gate suppressed.
     */
    @Test
    fun `H-S3 gate suppressed when xxviiRead is false`() = runBlocking {
        seedRow("ui_gesture", "ten_taps", startTs = 1_000L)
        // No codex_xxvii_read row.
        seedRow("heretical_session_start", "start", startTs = 3_000L)

        val fires = hS3GateFires()

        assertFalse("H-S3 must stay dark when codex_xxvii_read row is absent", fires)
    }

    /**
     * H-S3 negative: without any heretical_session_start row, hFirstSessionTs is null → gate suppressed.
     */
    @Test
    fun `H-S3 gate suppressed when no heretical session has started`() = runBlocking {
        seedRow("ui_gesture", "ten_taps", startTs = 1_000L)
        seedRow("one_shot", "codex_xxvii_read", startTs = 2_000L)
        // No heretical_session_start row.

        val fires = hS3GateFires()

        assertFalse("H-S3 must stay dark when no heretical_session_start row exists", fires)
    }

    /**
     * H-S3 negative: completely empty DB — all three conditions absent → gate suppressed.
     */
    @Test
    fun `H-S3 gate suppressed when DB is entirely empty`() = runBlocking {
        val fires = hS3GateFires()
        assertFalse("H-S3 must stay dark when DB is empty", fires)
    }
}
