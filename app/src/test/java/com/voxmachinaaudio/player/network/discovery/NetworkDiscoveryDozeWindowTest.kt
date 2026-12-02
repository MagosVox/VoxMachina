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

package com.voxmachinaaudio.player.network.discovery

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TimeMark
import kotlin.time.TimeSource

/**
 * Doze-aware scan-window tests — Charitable Wire H6 (P2-B), Risen Wire Gate 4.
 *
 * The scan window closes on a REAL-elapsed monotonic deadline, not on
 * `delay(SCAN_WINDOW_MS)` wall-suspension. These tests model the two clock
 * divergences:
 * - **Doze:** the coroutine `delay` clock advances (polls fire) while the
 *   injected real-time source stands still → the window must STAY OPEN.
 * - **Doze exit:** the real clock jumps past the deadline → the FIRST poll
 *   thereafter must close the window (Scanning → Idle).
 *
 * H4 totality is preserved under the new timing shape: the Failed terminal is
 * never clobbered by a deadline-loop Idle (sibling of
 * [NetworkDiscoveryScanStatusTotalityTest], which pins the totality contract
 * itself).
 *
 * House idiom: fake SSDP clients, no real sockets, StandardTestDispatcher.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class NetworkDiscoveryDozeWindowTest {

    // ---------------------------------------------------------------------------
    // Fakes
    // ---------------------------------------------------------------------------

    /**
     * Manually-advanced [TimeSource] — models the REAL clock independently of
     * the test scheduler's virtual clock. Freezing it while virtual time runs
     * is the Doze condition's inverse image under `runTest`: delays fire, real
     * time does not pass.
     */
    private class ManualTimeSource : TimeSource {
        var nowMs: Long = 0L
        override fun markNow(): TimeMark {
            val originMs = nowMs
            return object : TimeMark {
                override fun elapsedNow(): Duration = (nowMs - originMs).milliseconds
            }
        }
    }

    private class FakeSsdpClient(
        private val throwOnSend: Boolean = false,
    ) : SsdpClient() {
        private val events = MutableSharedFlow<SsdpEvent>(extraBufferCapacity = 8)
        override val responses: Flow<SsdpEvent> = events
        // This double's send "succeeds" (or throws on demand): it claims a live
        // socket, so a rescan is admitted rather than dropped as a session-start tap.
        override val hasLiveSocket: Boolean get() = true
        override suspend fun sendMSearchNow() {
            if (throwOnSend) throw java.io.IOException("Simulated network failure")
        }
        override fun close() = Unit
    }

    private class NoOpFetcher : DeviceDescriptionFetcher(
        httpClient = okhttp3.OkHttpClient(),
        domParser = com.voxmachinaaudio.player.network.xml.DomXmlParser(),
    ) {
        override suspend fun fetch(usn: String, location: String): DiscoveredDevice? = null
    }

    /**
     * Builds a manager on an explicit, caller-owned scope. Tests that leave a
     * frozen-clock window OPEN at the end MUST cancel this scope before the
     * test body returns: `runTest`'s own completion drain (`advanceUntilIdle`)
     * would otherwise spin forever on the deadline loop's endlessly-rescheduled
     * polls — real elapsed time never passes while the manual clock is frozen.
     */
    private fun TestScope.makeManagerScope(): CoroutineScope =
        CoroutineScope(StandardTestDispatcher(testScheduler) + SupervisorJob())

    private fun makeManager(
        scope: CoroutineScope,
        ssdpClient: SsdpClient,
        timeSource: TimeSource,
        now: () -> Long = { 0L },
    ): NetworkDiscoveryManager = NetworkDiscoveryManager.createForTest(
        scope = scope,
        ssdpClient = ssdpClient,
        fetcher = NoOpFetcher(),
        now = now,
        timeSource = timeSource,
    )

    // ---------------------------------------------------------------------------
    // Doze: real clock frozen → window stays open
    // ---------------------------------------------------------------------------

    @Test
    fun `start() window stays Scanning while real time is suspended - Doze`() = runTest {
        val realClock = ManualTimeSource()
        val scope = makeManagerScope()
        val manager = makeManager(scope, FakeSsdpClient(), realClock)

        manager.start()
        runCurrent()
        assertTrue(manager.scanStatus.value is ScanStatus.Scanning)

        // Virtual (delay) time races far past the window; real time stands still.
        // Every poll observes zero real elapsed — the window must not close.
        advanceTimeBy(NetworkDiscoveryManager.SCAN_WINDOW_MS * 3)
        runCurrent()
        assertTrue(
            "Window closure is gated on REAL elapsed time — frozen clock must keep Scanning, " +
                "got ${manager.scanStatus.value}",
            manager.scanStatus.value is ScanStatus.Scanning,
        )

        // The window is deliberately left OPEN — kill the loop so runTest's
        // completion drain terminates (see makeManagerScope KDoc).
        scope.cancel()
    }

    @Test
    fun `start() window closes on first poll after real deadline passes - Doze exit`() = runTest {
        val realClock = ManualTimeSource()
        var fakeNow = 0L
        val scope = makeManagerScope()
        val manager = makeManager(scope, FakeSsdpClient(), realClock, now = { fakeNow })

        manager.start()
        runCurrent()
        advanceTimeBy(NetworkDiscoveryManager.SCAN_WINDOW_MS * 3)
        runCurrent()
        assertTrue(manager.scanStatus.value is ScanStatus.Scanning)

        // Doze exit: real time has actually passed while the device dozed.
        realClock.nowMs += NetworkDiscoveryManager.SCAN_WINDOW_MS + 1
        fakeNow = 90_000L
        advanceTimeBy(NetworkDiscoveryManager.SCAN_WINDOW_POLL_MS)
        runCurrent()

        val status = manager.scanStatus.value
        assertTrue(
            "First poll after Doze exit must close the window, got $status",
            status is ScanStatus.Idle,
        )
        assertEquals(90_000L, (status as ScanStatus.Idle).lastScanAt)
        scope.cancel()
    }

    @Test
    fun `rescan() window is equally Doze-gated`() = runTest {
        val realClock = ManualTimeSource()
        var fakeNow = 0L
        val scope = makeManagerScope()
        val manager = makeManager(scope, FakeSsdpClient(), realClock, now = { fakeNow })

        manager.rescan()
        runCurrent()
        assertTrue(manager.scanStatus.value is ScanStatus.Scanning)

        // Frozen real clock: stays Scanning regardless of virtual time.
        advanceTimeBy(NetworkDiscoveryManager.SCAN_WINDOW_MS * 2)
        runCurrent()
        assertTrue(manager.scanStatus.value is ScanStatus.Scanning)

        // Real deadline passes → next poll closes.
        realClock.nowMs += NetworkDiscoveryManager.SCAN_WINDOW_MS + 1
        fakeNow = 55_000L
        advanceTimeBy(NetworkDiscoveryManager.SCAN_WINDOW_POLL_MS)
        runCurrent()

        val status = manager.scanStatus.value
        assertTrue("Rescan window must close after real deadline, got $status", status is ScanStatus.Idle)
        assertEquals(55_000L, (status as ScanStatus.Idle).lastScanAt)
        scope.cancel()
    }

    // ---------------------------------------------------------------------------
    // H4 totality preserved under the new timing shape
    // ---------------------------------------------------------------------------

    @Test
    fun `Failed terminal is not clobbered by the deadline loop after real clock passes`() = runTest {
        val realClock = ManualTimeSource()
        val scope = makeManagerScope()
        val manager = makeManager(scope, FakeSsdpClient(throwOnSend = true), realClock)

        manager.rescan()
        advanceUntilIdle()
        assertTrue(manager.scanStatus.value is ScanStatus.Failed)

        // Advance BOTH clocks well past the window — no Idle may overwrite Failed
        // (H4 totality: Failed is terminal for this scan; last-writer discipline).
        realClock.nowMs += NetworkDiscoveryManager.SCAN_WINDOW_MS * 2
        advanceTimeBy(NetworkDiscoveryManager.SCAN_WINDOW_MS * 2)
        advanceUntilIdle()

        assertFalse(
            "Failure must never masquerade as Idle under the Doze-aware window (H4)",
            manager.scanStatus.value is ScanStatus.Idle,
        )
        assertTrue(manager.scanStatus.value is ScanStatus.Failed)
        scope.cancel()
    }

    // ---------------------------------------------------------------------------
    // stopAndJoin cancels a pending window (session-scope teardown)
    // ---------------------------------------------------------------------------

    @Test
    fun `stopAndJoin during an open window tears down gracefully to Idle`() = runTest {
        val realClock = ManualTimeSource()
        var fakeNow = 0L
        val scope = makeManagerScope()
        val manager = makeManager(scope, FakeSsdpClient(), realClock, now = { fakeNow })

        manager.start()
        runCurrent()
        assertTrue(manager.scanStatus.value is ScanStatus.Scanning)

        // Stop mid-window (real deadline never reached): graceful teardown —
        // Idle, never Failed, no stranded poll loop. Honesty rule (Gate 4 cure
        // pass): the interrupted window is NOT a completed scan, and no window
        // ever completed in this session — the teardown Idle must carry null,
        // not the teardown-time now() (33_000), which would masquerade as a
        // finished scan on the next session's "No servers found" copy.
        fakeNow = 33_000L
        manager.stopAndJoin()
        advanceUntilIdle()

        val status = manager.scanStatus.value
        assertTrue("Session stop must rest at Idle, got $status", status is ScanStatus.Idle)
        assertEquals(
            "Mid-window teardown must not stamp a completion time",
            null,
            (status as ScanStatus.Idle).lastScanAt,
        )
        scope.cancel()
    }
}
