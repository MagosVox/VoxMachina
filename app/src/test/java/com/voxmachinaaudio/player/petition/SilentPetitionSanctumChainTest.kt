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

package com.voxmachinaaudio.player.petition

import androidx.activity.ComponentActivity
import androidx.room.Room
import com.voxmachinaaudio.player.data.db.AppDatabase
import com.voxmachinaaudio.player.data.db.sanctum.SanctumEventEntity
import com.google.android.play.core.review.ReviewInfo
import com.google.android.play.core.review.testing.FakeReviewManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.concurrent.CopyOnWriteArrayList

/**
 * The petition against the REAL Sanctum chain: an in-memory [AppDatabase], the real
 * `SanctumEventDao.observeChangeTicker()` and the real `sumAllAudibleDurationMsUnion()` injected
 * into [SilentPetition] (every other petition test drives the Sanctum through a double).
 * `memory/completed/campaign_rite_of_the_silent_petition.md` §2 step 3, §1.6, §6 I2
 * (Veritas fold, Scrutator P1: chain coverage). Same in-memory Room + Robolectric pattern as
 * `ChartaProvenanceDaoTest`.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class SilentPetitionSanctumChainTest {

    private lateinit var db: AppDatabase
    private lateinit var activity: ComponentActivity
    private val events: MutableList<String> = CopyOnWriteArrayList()

    @Before
    fun setUp() {
        SilentPetition.resetLatchForTest()
        db = Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(), AppDatabase::class.java)
            .fallbackToDestructiveMigration()
            .allowMainThreadQueries()
            .build()
        activity = Robolectric.buildActivity(ComponentActivity::class.java).setup().get()
    }

    @After
    fun tearDown() {
        if (::db.isInitialized) db.close()
        SilentPetition.resetLatchForTest()
    }

    private fun row(axis: String, startTs: Long, durationMs: Long) = SanctumEventEntity(
        startTs = startTs,
        endTs = startTs + durationMs,
        dayKey = "2026-10-21",
        axis = axis,
        value = "x",
        localHour = 12,
    )

    private suspend fun awaitUntil(what: String, condition: () -> Boolean) {
        withTimeout(20_000) { while (!condition()) delay(20) }
            .also { assertTrue(what, condition()) }
    }

    /**
     * TA1 (what tested): Injects the real `observeChangeTicker()` / `sumAllAudibleDurationMsUnion()`
     *   of an in-memory Sanctum into `SilentPetition` and inserts closed interval rows — a
     *   `fidelity` row of 40 min, then a `heretical_listening` row of 19 min 59.999 s (total
     *   3 599 999 ms) — asserting no request is made once the reader has SEEN that sum; then inserts
     *   a 1 ms `penitent_listening` row (total exactly one hour) and asserts exactly one request,
     *   and, on completing it, one launch followed by the commit.
     *
     * TA2 (user-observable): After an hour of audible listening as the Sanctum has recorded it —
     *   covenant and wayward alike — and not a millisecond before, Play's card is raised once.
     *
     * TA3 (semantics): Preserves campaign §1.6 (the counter is the Sanctum's own
     *   `sumAllAudibleDurationMsUnion`, fidelity + heretical + penitent), §6 I2 (the hour is the
     *   Sanctum's), §2 step 3 (a change tick re-reads the sum), and §1.10 (launch precedes commit).
     */
    @Test
    fun `the real Sanctum chain raises the card at the first insert that crosses the hour`() = runBlocking {
        val dao = db.sanctumEventDao()
        val dataStore = InMemoryPreferencesDataStore(events)
        val validInfo: ReviewInfo = FakeReviewManager(RuntimeEnvironment.getApplication())
            .requestReviewFlow().result
        val manager = ControllableReviewManager(events, validInfo) { dataStore.isPetitioned }

        val lastSumRef = java.util.concurrent.atomic.AtomicLong(-1L)
        val petition = SilentPetition(
            store = dataStore.storeView(),
            audibleMsReader = { dao.sumAllAudibleDurationMsUnion().also { lastSumRef.set(it) } },
            ticker = dao.observeChangeTicker(),
            reviewManagerFactory = { manager },
        )
        val evaluation: Job = launch(Dispatchers.Default) { petition.runOnce(activity) }

        try {
            awaitUntil("empty Sanctum read by the entry evaluation") { lastSumRef.get() == 0L }

            dao.insert(row("fidelity", 1_000L, 2_400_000L))
            dao.insert(row("heretical_listening", 10_000_000L, 1_199_999L))
            awaitUntil("reader has seen 3 599 999 ms") { lastSumRef.get() == 3_599_999L }
            // Negative settle. The reader has already observed 3 599 999 before this wait, so a
            // short delay can only FALSE-PASS against a mutant that requests late — never false-fail
            // the real code. The positive assertions below carry the proof.
            delay(150)
            assertEquals("below the hour: no request", 0, manager.requestCount)

            dao.insert(row("penitent_listening", 20_000_000L, 1L))
            awaitUntil("the crossing insert raises the request") { manager.requestCount == 1 }
            assertEquals(3_600_000L, lastSumRef.get())

            manager.succeedRequest()
            awaitUntil("launch then commit") { dataStore.isPetitioned }
            assertEquals(listOf(EVENT_REQUEST, EVENT_LAUNCH, EVENT_COMMIT), events.toList())
            assertEquals(1, manager.requestCount)
            assertEquals(1, manager.launchCount)
        } finally {
            evaluation.cancel()
        }
    }
}
