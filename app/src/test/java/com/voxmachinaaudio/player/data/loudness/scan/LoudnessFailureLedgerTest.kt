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

package com.voxmachinaaudio.player.data.loudness.scan

import androidx.room.Room
import com.voxmachinaaudio.player.data.db.AppDatabase
import com.voxmachinaaudio.player.data.loudness.LoudnessRetryBackoff
import com.voxmachinaaudio.player.data.loudness.LoudnessScanFailureEntity
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * Rite of the Released Measure, G1 — the one failure helper both scan arms share
 * (`memory/proposed/campaign_rite_of_the_released_measure.md` §4.3: "lifted to one shared helper used by both arms
 * (no second copy)"). The helper's two operations, proven directly against a real in-memory ledger: the arms' path
 * tests ([QueueDomainScannerReleasedMeasureTest], [BackfillPassReleasedMeasureTest]) prove they are called.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class LoudnessFailureLedgerTest {

    private lateinit var db: AppDatabase

    @Before
    fun setUp() {
        db = Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(), AppDatabase::class.java)
            .fallbackToDestructiveMigration()
            .allowMainThreadQueries()
            .build()
    }

    @After
    fun tearDown() {
        if (::db.isInitialized) db.close()
    }

    // TA1: recordFailure is called for a song with no ledger row (prior 0) and then with the prior count read back,
    //      up to the threshold; asserts failCount 1, 2, 3, a lastFailedAtMs at or after the call, and parked false
    //      until the post-increment count reaches FAILURE_PARK_THRESHOLD.
    // TA2: a file is tried a bounded number of times and then left alone.
    // TA3: I5 and INV-17 (retry parking), the unchanged Backfill behavior after the move; F2(a).
    @Test
    fun `recordFailure increments the count and parks at the threshold`() = runBlocking {
        val dao = db.loudnessScanFailureDao()
        val before = System.currentTimeMillis()
        var prior = 0
        for (expected in 1..LoudnessScanFailureEntity.FAILURE_PARK_THRESHOLD) {
            LoudnessFailureLedger.recordFailure(dao, songId = 7L, priorFailCount = prior)
            val row = dao.findBySongId(7L)!!
            assertEquals(expected, row.failCount)
            assertTrue(row.lastFailedAtMs >= before)
            assertEquals(LoudnessRetryBackoff.shouldPark(expected), row.parked)
            assertEquals(expected == LoudnessScanFailureEntity.FAILURE_PARK_THRESHOLD, row.parked)
            prior = row.failCount
        }
    }

    // TA1: isRetryEligible over a null row, a row that failed just now, a row whose backoff window is long elapsed,
    //      and a row sitting exactly at the window's edge; asserts true, false, true, true.
    // TA2: a file that just failed is not retried until its backoff has run; a file never seen is always tried.
    // TA3: campaign section 4.3 (queue arm honours the same retry backoff Backfill does); LoudnessRetryBackoff.
    @Test
    fun `isRetryEligible honours the backoff window and treats no row as eligible`() {
        val now = 1_000_000_000L
        assertTrue("no row: always eligible", LoudnessFailureLedger.isRetryEligible(null, now))

        val fresh = LoudnessScanFailureEntity(songId = 1L, failCount = 1, lastFailedAtMs = now, parked = false)
        assertFalse("failed this instant: inside the window", LoudnessFailureLedger.isRetryEligible(fresh, now))

        val old = fresh.copy(lastFailedAtMs = 0L)
        assertTrue("backoff long elapsed", LoudnessFailureLedger.isRetryEligible(old, now))

        val edge = fresh.copy(lastFailedAtMs = now - LoudnessRetryBackoff.backoffDurationMs(1))
        assertTrue("exactly at the window's edge is eligible (>=)", LoudnessFailureLedger.isRetryEligible(edge, now))
        assertFalse(
            "one millisecond short of the edge is not",
            LoudnessFailureLedger.isRetryEligible(edge.copy(lastFailedAtMs = edge.lastFailedAtMs + 1), now),
        )
    }

    // TA1: asserts the helper is the ONLY definition: no private recordFailure remains in BackfillWorker.kt and
    //      QueueDomainScanner.kt calls LoudnessFailureLedger (a structural census, comments blanked).
    // TA2: a retry-policy change lands in one place, so the two scanners can never drift to different parking rules.
    // TA3: campaign section 4.3 ("no second copy").
    @Test
    fun `no second copy of the failure recording remains in either arm`() {
        val root = listOf(java.io.File("src/main/java"), java.io.File("app/src/main/java")).first { it.isDirectory }
        fun code(rel: String) = java.io.File(root, "com/voxmachinaaudio/player/data/loudness/scan/$rel").readLines()
            .filterNot { it.trimStart().let { t -> t.startsWith("//") || t.startsWith("*") || t.startsWith("/*") } }
            .joinToString("\n")

        val backfill = code("BackfillWorker.kt")
        val queue = code("QueueDomainScanner.kt")
        assertFalse("BackfillWorker keeps no private recordFailure", Regex("""fun\s+recordFailure\(""").containsMatchIn(backfill))
        assertFalse("QueueDomainScanner defines no recordFailure", Regex("""fun\s+recordFailure\(""").containsMatchIn(queue))
        assertTrue(backfill.contains("LoudnessFailureLedger.recordFailure("))
        assertTrue(queue.contains("LoudnessFailureLedger.recordFailure("))
        assertTrue(backfill.contains("LoudnessFailureLedger.isRetryEligible("))
        assertTrue(queue.contains("LoudnessFailureLedger.isRetryEligible("))
    }

    // TA1: a row stamped one hour ahead of the clock, at fail counts 1 and 2; asserts the ledger calls it eligible, and
    //      agrees with LoudnessRetryBackoff.isRetryEligible for the same inputs (the ledger delegates).
    // TA2: both arms, which read the ledger, retry a track whose stamp a rolled-back clock left in the future.
    // TA3: Rite of the Released Measure G2, I18.
    @Test
    fun `a future-dated stamp is eligible and the ledger agrees with the backoff function`() {
        val now = 1_000_000_000L
        for (count in 1..2) {
            val row = LoudnessScanFailureEntity(songId = 1L, failCount = count, lastFailedAtMs = now + 3_600_000L, parked = false)
            assertTrue(LoudnessFailureLedger.isRetryEligible(row, now))
            assertEquals(
                LoudnessRetryBackoff.isRetryEligible(count, row.lastFailedAtMs, now),
                LoudnessFailureLedger.isRetryEligible(row, now),
            )
        }
    }
}
