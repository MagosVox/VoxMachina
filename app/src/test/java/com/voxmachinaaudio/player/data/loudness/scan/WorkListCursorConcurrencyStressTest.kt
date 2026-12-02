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
import com.voxmachinaaudio.player.data.loudness.LoudnessMeasurementDecoder
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * [QueueDomainScanner.WorkListCursor] concurrency stress test — Rite of the
 * Unbidden Level, Gate 2 Veritas fixup batch (Logis [P2]). `memory/proposed/
 * campaign_rite_of_the_unbidden_level.md` §6.3 (work-stealing), §16.
 *
 * N real OS threads hammering [QueueDomainScanner.WorkListCursor.next]
 * concurrently against a SINGLE anchor generation — proves the
 * `@Synchronized` guard actually serializes correctly under real thread
 * contention (not merely single-threaded coroutine interleaving, which the
 * rest of this gate's suite exercises). Asserts:
 *  - No position served twice (no double-serve).
 *  - No position skipped (every position in the fan-out list is served
 *    exactly once across however many threads drain the cursor).
 *  - The invariant holds per-generation: re-anchoring mid-stress (a second
 *    stress wave after [QueueDomainScanner.forceAnchorForTest]) produces its
 *    own independent no-double-serve/no-skip guarantee against the NEW list,
 *    unaffected by the prior generation's already-drained cursor state.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class WorkListCursorConcurrencyStressTest {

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

    private fun admittedInputs() = ScanGovernor.ScanGovernorInputs(
        isCharging = false,
        batteryLevelPercent = 80,
        isPowerSaveMode = false,
        coreCount = 8,
        isLowRamDevice = false,
        thermalStatus = ScanGovernor.ThermalStatus.NONE,
        msSinceThermalRecovery = null,
        sessionActive = false,
        assayInFlight = false,
        isInteractive = false,
    )

    private fun makeScanner(): QueueDomainScanner {
        val diagnostics = MutableStateFlow(com.voxmachinaaudio.player.audio.diagnostics.PlaybackDiagnostics(queue = null))
        val publisher = QueueOrderPublisher(diagnostics, CoroutineScope(Dispatchers.Unconfined))
        return QueueDomainScanner(
            queueOrderPublisher = publisher,
            songDao = db.songDao(),
            loudnessDao = db.loudnessMeasurementDao(),
            decoderFactory = { LoudnessMeasurementDecoder(RuntimeEnvironment.getApplication()) },
            broker = LoudnessDecodeBroker(),
            governorInputs = ::admittedInputs,
            workerCount = { 2 },
        )
    }

    /**
     * Drain [cursor] with [threadCount] real OS threads until exhausted,
     * recording every served [QueueFanOut.Position] with its serving thread.
     * Returns the flat list of all served positions (may be smaller than the
     * full work-list size only if [next] legitimately ran dry across all
     * threads simultaneously, which the assertions below rule out for a
     * correctly-guarded cursor).
     */
    private fun drainConcurrently(
        cursor: QueueDomainScanner.WorkListCursor,
        threadCount: Int,
    ): List<QueueFanOut.Position> {
        val served = ConcurrentHashMap.newKeySet<QueueFanOut.Position>()
        val servedList = java.util.Collections.synchronizedList(mutableListOf<QueueFanOut.Position>())
        val duplicateCount = AtomicInteger(0)
        val pool = Executors.newFixedThreadPool(threadCount)
        val startLatch = CountDownLatch(1)
        val doneLatch = CountDownLatch(threadCount)

        repeat(threadCount) {
            pool.submit {
                startLatch.await()
                while (true) {
                    val position = cursor.next() ?: break
                    if (!served.add(position)) {
                        duplicateCount.incrementAndGet()
                    }
                    servedList.add(position)
                }
                doneLatch.countDown()
            }
        }
        startLatch.countDown()
        doneLatch.await(30, TimeUnit.SECONDS)
        pool.shutdown()

        assertEquals("no position may ever be served to two threads (no double-serve)", 0, duplicateCount.get())
        return servedList.toList()
    }

    @Test
    fun `N threads draining one cursor serve every position exactly once — no double-serve, no skip`() {
        val scanner = makeScanner()
        scanner.forceAnchorForTest(
            QueueOrderSnapshot(
                playOrderSongIds = (1L..50L).toList(),
                generation = 1L,
                currentDisplayIndex = 25,
            ),
        )
        val cursor = scanner.WorkListCursor()
        val expected = scanner.currentWorkList()

        val served = drainConcurrently(cursor, threadCount = 8)

        assertEquals("every position must be served, none skipped", expected.size, served.size)
        assertEquals("the served SET must equal the expected work list (order not asserted under concurrency)", expected.toSet(), served.toSet())
    }

    @Test
    fun `high thread count against a small work list still serves exactly once each`() {
        val scanner = makeScanner()
        scanner.forceAnchorForTest(
            QueueOrderSnapshot(playOrderSongIds = listOf(1L, 2L, 3L), generation = 1L, currentDisplayIndex = 1),
        )
        val cursor = scanner.WorkListCursor()
        val expected = scanner.currentWorkList()

        // 16 threads racing for only 3 positions — maximal contention.
        val served = drainConcurrently(cursor, threadCount = 16)

        assertEquals(expected.size, served.size)
        assertEquals(expected.toSet(), served.toSet())
    }

    @Test
    fun `re-anchoring mid-stress produces an independent no-double-serve guarantee on the new generation`() {
        val scanner = makeScanner()
        scanner.forceAnchorForTest(
            QueueOrderSnapshot(playOrderSongIds = (1L..20L).toList(), generation = 1L, currentDisplayIndex = 10),
        )
        val cursor = scanner.WorkListCursor()

        // First wave — drain the first generation fully.
        val firstExpected = scanner.currentWorkList()
        val firstServed = drainConcurrently(cursor, threadCount = 4)
        assertEquals(firstExpected.toSet(), firstServed.toSet())

        // Re-anchor to a fresh, differently-shaped queue.
        scanner.forceAnchorForTest(
            QueueOrderSnapshot(playOrderSongIds = (100L..130L).toList(), generation = 2L, currentDisplayIndex = 5),
        )
        val secondExpected = scanner.currentWorkList()

        // Second wave on the SAME cursor instance — WorkListCursor rebuilds
        // lazily from the live generation (class KDoc), so this must produce
        // its own correct no-double-serve/no-skip result against the NEW list,
        // completely independent of the already-drained first generation.
        val secondServed = drainConcurrently(cursor, threadCount = 8)
        assertEquals("second generation must serve every position of the NEW list exactly once", secondExpected.size, secondServed.size)
        assertEquals(secondExpected.toSet(), secondServed.toSet())
    }
}
