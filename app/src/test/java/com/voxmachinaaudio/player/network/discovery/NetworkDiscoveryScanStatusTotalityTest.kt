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
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

/**
 * Unit tests for ScanStatus state-machine totality — Charitable Wire H4
 * (Risen Wire Gate 3, P2-D; hardened Gate 4 cure pass — Logis P1).
 *
 * Invariants under test (Charitable Wire §III.4 + Gate 1 invariant 3):
 * - Start-failure (multicast lock acquisition throws) → [ScanStatus.Failed]; no lock
 *   held, no receive loop running.
 * - Receive-loop exception → [ScanStatus.Failed] after NonCancellable teardown
 *   (lock released); the Failed terminal is not clobbered by a late scan-window Idle.
 * - Graceful cancellation (scope teardown) → [ScanStatus.Idle] — the only
 *   failure-free non-window path to Idle; the Idle carries the LAST COMPLETED
 *   scan's timestamp (null if none) — a torn-down mid-flight window never stamps
 *   a completion time (Gate 4 cure pass honesty rule).
 * - Rescan-failure → [ScanStatus.Failed] (existing behavior, pinned here alongside
 *   the start-failure sibling for the totality contract).
 *
 * House idiom: [FakeSsdpClient]-style fakes + [NoOpMulticastLockProvider], no real
 * sockets (sibling of [NetworkDiscoveryTest] / [NetworkDiscoveryManagerRescanTest]).
 * Gate 4 hardening: every fixture injects [SchedulerTimeSource] (the production
 * default measures REAL time, which does not advance with `advanceTimeBy` — a
 * fixture without it silently exercises a frozen scan window), and every test
 * cancels its manager scope before returning, per the manager-scope-cancel
 * discipline documented in [NetworkDiscoveryDozeWindowTest] — an open deadline
 * loop otherwise stalls `runTest`'s completion drain.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class NetworkDiscoveryScanStatusTotalityTest {

    // ---------------------------------------------------------------------------
    // Fakes
    // ---------------------------------------------------------------------------

    /** Lock provider whose acquire() throws — simulates WifiManager refusal. */
    private class ThrowingLockProvider : MulticastLockProvider {
        var releaseCount = 0
        override fun acquire(): Unit = throw IllegalStateException("Multicast lock refused by OS")
        override fun release() { releaseCount++ }
    }

    /** Lock provider that counts acquire/release for teardown-symmetry assertions. */
    private class CountingLockProvider : MulticastLockProvider {
        var acquireCount = 0
        var releaseCount = 0
        override fun acquire() { acquireCount++ }
        override fun release() { releaseCount++ }
    }

    /** SsdpClient whose responses flow throws after subscription — receive-loop failure. */
    private class FailingFlowSsdpClient : SsdpClient() {
        var closeCount = 0
        override val responses: Flow<SsdpEvent> = flow {
            throw IOException("socket torn down by OS")
        }
        override fun close() { closeCount++ }
    }

    /** SsdpClient driven by an external flow — never fails, never completes. */
    private class DrivenSsdpClient(
        private val flow: MutableSharedFlow<SsdpResponse>,
    ) : SsdpClient() {
        var closeCount = 0
        override val responses: Flow<SsdpEvent> = flow.map { SsdpEvent.Discovered(it) }
        // A no-op send is a send that succeeded: this double therefore claims a live
        // socket, so a rescan is admitted rather than dropped as a session-start tap.
        override val hasLiveSocket: Boolean get() = true
        override suspend fun sendMSearchNow() = Unit
        override fun close() { closeCount++ }
    }

    private class NoOpFetcher : DeviceDescriptionFetcher(
        httpClient = okhttp3.OkHttpClient(),
        domParser = com.voxmachinaaudio.player.network.xml.DomXmlParser(),
    ) {
        override suspend fun fetch(usn: String, location: String): DiscoveredDevice? = null
    }

    // ---------------------------------------------------------------------------
    // Start-failure → Failed
    // ---------------------------------------------------------------------------

    @Test
    fun `start-failure - lock acquisition throws - transitions to Failed`() = runTest {
        val scope = CoroutineScope(UnconfinedTestDispatcher(testScheduler) + SupervisorJob())
        val ssdp = DrivenSsdpClient(MutableSharedFlow(extraBufferCapacity = 8))
        val lock = ThrowingLockProvider()
        val manager = NetworkDiscoveryManager.createForTest(
            scope = scope,
            ssdpClient = ssdp,
            fetcher = NoOpFetcher(),
            lockProvider = lock,
            timeSource = SchedulerTimeSource(testScheduler),
        )

        manager.start()
        advanceUntilIdle()

        val status = manager.scanStatus.value
        assertTrue("Lock acquisition failure must end in Failed, got $status", status is ScanStatus.Failed)
        assertTrue(
            "Failed reason must name the multicast lock",
            (status as ScanStatus.Failed).reason.contains("Multicast unavailable"),
        )
        assertEquals("No release for a lock never acquired", 0, lock.releaseCount)
        assertEquals("Receive loop must not have been entered — no client close", 0, ssdp.closeCount)
        scope.cancel()
        advanceUntilIdle()
    }

    @Test
    fun `start-failure leaves manager restartable - a later start can run`() = runTest {
        val scope = CoroutineScope(UnconfinedTestDispatcher(testScheduler) + SupervisorJob())
        val responseFlow = MutableSharedFlow<SsdpResponse>(extraBufferCapacity = 8)
        val ssdp = DrivenSsdpClient(responseFlow)
        var throwOnAcquire = true
        val lock = object : MulticastLockProvider {
            override fun acquire() {
                if (throwOnAcquire) throw IllegalStateException("refused")
            }
            override fun release() = Unit
        }
        val manager = NetworkDiscoveryManager.createForTest(
            scope = scope,
            ssdpClient = ssdp,
            fetcher = NoOpFetcher(),
            lockProvider = lock,
            timeSource = SchedulerTimeSource(testScheduler),
        )

        manager.start()
        advanceUntilIdle()
        assertTrue(manager.scanStatus.value is ScanStatus.Failed)

        // The failed start must not wedge the idempotency guard — a later start runs.
        // No advanceUntilIdle after this start: the unconfined dispatcher runs the
        // coroutine eagerly to its first suspension, and advancing virtual time would
        // close the scan window and legitimately transition Scanning → Idle.
        throwOnAcquire = false
        manager.start()
        assertTrue(
            "Second start after a start-failure must reach Scanning, got ${manager.scanStatus.value}",
            manager.scanStatus.value is ScanStatus.Scanning,
        )
        scope.cancel()
        advanceUntilIdle()
    }

    // ---------------------------------------------------------------------------
    // I9 (Rite of the Cleared Dockets G3, "The Answered Tap") — a failure
    // still shows Failed AND the consult surface reads not-running afterwards,
    // for both failure classes (call 8's isRunning; H4 terminals unchanged).
    // ---------------------------------------------------------------------------

    @Test
    fun `I9 - a lock failure shows Failed and isRunning reads false afterwards`() = runTest {
        val scope = CoroutineScope(UnconfinedTestDispatcher(testScheduler) + SupervisorJob())
        val ssdp = DrivenSsdpClient(MutableSharedFlow(extraBufferCapacity = 8))
        val lock = ThrowingLockProvider()
        val manager = NetworkDiscoveryManager.createForTest(
            scope = scope,
            ssdpClient = ssdp,
            fetcher = NoOpFetcher(),
            lockProvider = lock,
            timeSource = SchedulerTimeSource(testScheduler),
        )

        manager.start()
        advanceUntilIdle()

        assertTrue("H4 unchanged — a lock failure still ends in Failed", manager.scanStatus.value is ScanStatus.Failed)
        assertFalse(
            "I9: a lock failure must leave isRunning reading false — the worker's " +
                "consult must find something to retry",
            manager.isRunning,
        )
        scope.cancel()
        advanceUntilIdle()
    }

    @Test
    fun `I9 - a receive-loop exception shows Failed and isRunning reads false afterwards`() = runTest {
        val scope = CoroutineScope(UnconfinedTestDispatcher(testScheduler) + SupervisorJob())
        val ssdp = FailingFlowSsdpClient()
        val lock = CountingLockProvider()
        val manager = NetworkDiscoveryManager.createForTest(
            scope = scope,
            ssdpClient = ssdp,
            fetcher = NoOpFetcher(),
            lockProvider = lock,
            timeSource = SchedulerTimeSource(testScheduler),
        )

        manager.start()
        advanceUntilIdle()

        assertTrue("H4 unchanged — a loop exception still ends in Failed", manager.scanStatus.value is ScanStatus.Failed)
        assertFalse(
            "I9: a receive-loop exception must leave isRunning reading false — the " +
                "same consult surface must not distinguish the two failure classes",
            manager.isRunning,
        )
        scope.cancel()
        advanceUntilIdle()
    }

    // ---------------------------------------------------------------------------
    // I10 (call 11, the Scanning-first amendment) — a REPEAT lock failure with
    // an equal reason string re-renders Failed per attempt, with a genuine
    // Scanning emission between every pair (never conflated away by
    // MutableStateFlow's equality check on two identical Failed values).
    // ---------------------------------------------------------------------------

    /**
     * TA1 (what tested): three successive [NetworkDiscoveryManager.start] calls
     * against a lock that refuses the first two attempts with the IDENTICAL
     * message and admits the third — the shape a Scan tap retry produces when
     * `NetworkBrowseSession.wake()` re-runs `onDiscoveryStart()` against a
     * still-persistent failure (a VPN lockdown, a permanently refused grant).
     * Asserts the full emission LIST collected from cold: `Idle(null)`,
     * `Scanning`, `Failed`, `Scanning`, `Failed`, `Scanning` — six emissions,
     * not four.
     *
     * TA2 (user-observable): a listener retrying a Scan after an identical
     * persistent failure sees the glass genuinely flicker "Searching… → Scan
     * failed" on EVERY tap, never a silent no-op after the first.
     *
     * TA3 (semantics): call 11's own amendment — without the synchronous
     * `Scanning` write [start] performs before its coroutine launches, two
     * back-to-back [ScanStatus.Failed] instances with an equal `reason` are
     * the same `data class` value as far as `MutableStateFlow` is concerned,
     * and the second attempt's Failed produces NO emission a collector ever
     * observes (StateFlow's documented no-op-on-equal-value contract).
     * Mutation-check (disclosed, per `Doctrine/test_attestation_charter.md`):
     * removing the synchronous `bumpAndWrite { ScanStatus.Scanning }` this
     * rite adds ahead of `scope.launch` collapses the expected list to
     * `Idle(null), Scanning, Failed, Scanning` — the SECOND Failed vanishes —
     * and this test alone fails; no other test in this suite (all `.value`
     * terminal reads) would catch that regression.
     */
    @Test
    fun `I10 - a repeat lock failure with an equal reason re-renders Failed - Scanning between every attempt`() = runTest {
        val scope = CoroutineScope(UnconfinedTestDispatcher(testScheduler) + SupervisorJob())
        val ssdp = DrivenSsdpClient(MutableSharedFlow(extraBufferCapacity = 8))
        var failuresLeft = 2
        val lock = object : MulticastLockProvider {
            override fun acquire() {
                if (failuresLeft > 0) {
                    failuresLeft--
                    throw IllegalStateException("refused")
                }
            }
            override fun release() = Unit
        }
        val manager = NetworkDiscoveryManager.createForTest(
            scope = scope,
            ssdpClient = ssdp,
            fetcher = NoOpFetcher(),
            lockProvider = lock,
            timeSource = SchedulerTimeSource(testScheduler),
        )

        val emissions = mutableListOf<ScanStatus>()
        val collector = scope.launch { manager.scanStatus.collect { emissions.add(it) } }
        runCurrent()

        manager.start() // attempt 1 — fails.
        advanceUntilIdle()
        manager.start() // attempt 2 — the retry tap's wake(); fails with the SAME reason.
        advanceUntilIdle()
        manager.start() // attempt 3 — lock now admits; reaches Scanning and blocks in the
        // receive loop (DrivenSsdpClient never completes), so no further emission lands.
        runCurrent()

        val failedReason = "Multicast unavailable: refused"
        assertEquals(
            "the equal-reason repeat must still re-render — six emissions, not four",
            listOf(
                ScanStatus.Idle(lastScanAt = null),
                ScanStatus.Scanning,
                ScanStatus.Failed(failedReason),
                ScanStatus.Scanning,
                ScanStatus.Failed(failedReason),
                ScanStatus.Scanning,
            ),
            emissions,
        )

        collector.cancel()
        scope.cancel()
        advanceUntilIdle()
    }

    // ---------------------------------------------------------------------------
    // I10 (b2) — the button's `enabled = !is Scanning` predicate (pre-existing,
    // StreamingLibraryContentLogicTest) is disabled for the WHOLE lock wait,
    // not merely from the loop's own opening burst: pinned here on the manager
    // by proving the Scanning write lands SYNCHRONOUSLY, before the launched
    // coroutine has been dispatched even once.
    // ---------------------------------------------------------------------------

    @Test
    fun `I10 b2 - Scanning is written synchronously - before the lock-acquisition coroutine ever dispatches`() = runTest {
        val scope = CoroutineScope(StandardTestDispatcher(testScheduler) + SupervisorJob())
        val ssdp = DrivenSsdpClient(MutableSharedFlow(extraBufferCapacity = 8))
        val lock = CountingLockProvider()
        val manager = NetworkDiscoveryManager.createForTest(
            scope = scope,
            ssdpClient = ssdp,
            fetcher = NoOpFetcher(),
            lockProvider = lock,
            timeSource = SchedulerTimeSource(testScheduler),
        )

        assertTrue("cold-start is Idle", manager.scanStatus.value is ScanStatus.Idle)

        manager.start()
        // Deliberately no runCurrent()/advanceUntilIdle() yet — StandardTestDispatcher
        // has not run one step of the launched coroutine's body, so lockProvider.acquire()
        // has not even been called. Scanning must already be showing.
        assertTrue(
            "Scanning must land synchronously, in start()'s own guarded block — not " +
                "deferred to the launched coroutine's first write",
            manager.scanStatus.value is ScanStatus.Scanning,
        )

        advanceUntilIdle()
        scope.cancel()
        advanceUntilIdle()
    }

    @Test
    fun `receive-loop exception - transitions to Failed with lock released`() = runTest {
        val scope = CoroutineScope(UnconfinedTestDispatcher(testScheduler) + SupervisorJob())
        val ssdp = FailingFlowSsdpClient()
        val lock = CountingLockProvider()
        val manager = NetworkDiscoveryManager.createForTest(
            scope = scope,
            ssdpClient = ssdp,
            fetcher = NoOpFetcher(),
            lockProvider = lock,
            timeSource = SchedulerTimeSource(testScheduler),
        )

        manager.start()
        advanceUntilIdle()

        val status = manager.scanStatus.value
        assertTrue("Receive-loop exception must end in Failed, got $status", status is ScanStatus.Failed)
        assertTrue(
            "Failed reason must carry the network error",
            (status as ScanStatus.Failed).reason.contains("Network error"),
        )
        assertEquals("Lock must have been acquired once", 1, lock.acquireCount)
        assertEquals("NonCancellable teardown must release the lock", 1, lock.releaseCount)
        assertEquals("NonCancellable teardown must close the client", 1, ssdp.closeCount)
        scope.cancel()
        advanceUntilIdle()
    }

    @Test
    fun `receive-loop failure Failed terminal is not clobbered by the scan-window Idle`() = runTest {
        val scope = CoroutineScope(UnconfinedTestDispatcher(testScheduler) + SupervisorJob())
        val manager = NetworkDiscoveryManager.createForTest(
            scope = scope,
            ssdpClient = FailingFlowSsdpClient(),
            fetcher = NoOpFetcher(),
            lockProvider = CountingLockProvider(),
            timeSource = SchedulerTimeSource(testScheduler),
        )

        manager.start()
        advanceUntilIdle()
        assertTrue(manager.scanStatus.value is ScanStatus.Failed)

        // Advance well past SCAN_WINDOW_MS — with the scheduler-bound time source
        // the deadline clock ADVANCES in lock-step, so a live (un-cancelled) window
        // sibling would genuinely reach its close CAS here; the (cancelled) sibling
        // must not resurrect an Idle over the Failed terminal.
        advanceTimeBy(NetworkDiscoveryManager.SCAN_WINDOW_MS * 2)
        advanceUntilIdle()
        assertFalse(
            "Failure must never masquerade as Idle (H4 totality)",
            manager.scanStatus.value is ScanStatus.Idle,
        )
        assertTrue(manager.scanStatus.value is ScanStatus.Failed)
        scope.cancel()
        advanceUntilIdle()
    }

    // ---------------------------------------------------------------------------
    // Graceful cancellation → Idle (teardown timestamp)
    // ---------------------------------------------------------------------------

    @Test
    fun `graceful scope cancellation - Idle carries the last COMPLETED scan timestamp - not teardown now`() = runTest {
        val scope = CoroutineScope(UnconfinedTestDispatcher(testScheduler) + SupervisorJob())
        val responseFlow = MutableSharedFlow<SsdpResponse>(extraBufferCapacity = 8)
        val ssdp = DrivenSsdpClient(responseFlow)
        val lock = CountingLockProvider()
        var fakeTime = 42_000L
        val manager = NetworkDiscoveryManager.createForTest(
            scope = scope,
            ssdpClient = ssdp,
            fetcher = NoOpFetcher(),
            lockProvider = lock,
            now = { fakeTime },
            timeSource = SchedulerTimeSource(testScheduler),
        )

        // Phase 1: drive the FIRST scan window to genuine completion at t=42_000
        // (SchedulerTimeSource advances the deadline clock with virtual time).
        manager.start()
        assertTrue(manager.scanStatus.value is ScanStatus.Scanning)
        advanceTimeBy(NetworkDiscoveryManager.SCAN_WINDOW_MS + NetworkDiscoveryManager.SCAN_WINDOW_POLL_MS)
        runCurrent()
        val completed = manager.scanStatus.value
        assertTrue("Setup: first window must complete, got $completed", completed is ScanStatus.Idle)
        assertEquals(42_000L, (completed as ScanStatus.Idle).lastScanAt)

        // Phase 2: open a SECOND window via rescan, then cancel the scope mid-window
        // with the clock moved on. The teardown Idle must carry the COMPLETED scan's
        // timestamp (42_000), never the teardown-time now() (77_000) — a torn-down
        // window is not a completed scan (Gate 4 cure pass honesty rule).
        fakeTime = 50_000L
        manager.rescan()
        assertTrue(manager.scanStatus.value is ScanStatus.Scanning)

        fakeTime = 77_000L
        scope.cancel()
        advanceUntilIdle()

        val status = manager.scanStatus.value
        assertTrue("Graceful cancel must end in Idle, got $status", status is ScanStatus.Idle)
        assertEquals(
            "Idle must preserve the last COMPLETED scan's timestamp — a mid-window teardown must not stamp now()",
            42_000L,
            (status as ScanStatus.Idle).lastScanAt,
        )
        assertEquals("Teardown must release the lock", 1, lock.releaseCount)
        assertEquals("Teardown must close the client", 1, ssdp.closeCount)
    }

    @Test
    fun `graceful scope cancellation before any completed window - Idle carries null lastScanAt`() = runTest {
        val scope = CoroutineScope(UnconfinedTestDispatcher(testScheduler) + SupervisorJob())
        val ssdp = DrivenSsdpClient(MutableSharedFlow(extraBufferCapacity = 8))
        val lock = CountingLockProvider()
        val manager = NetworkDiscoveryManager.createForTest(
            scope = scope,
            ssdpClient = ssdp,
            fetcher = NoOpFetcher(),
            lockProvider = lock,
            now = { 42_000L },
            timeSource = SchedulerTimeSource(testScheduler),
        )

        // No time advance: the first (and only) window never completes.
        manager.start()
        assertTrue(manager.scanStatus.value is ScanStatus.Scanning)

        scope.cancel()
        advanceUntilIdle()

        val status = manager.scanStatus.value
        assertTrue("Graceful cancel must end in Idle, got $status", status is ScanStatus.Idle)
        assertEquals(
            "No window ever completed — Idle must carry null, not a fabricated completion time",
            null,
            (status as ScanStatus.Idle).lastScanAt,
        )
        assertEquals("Teardown must release the lock", 1, lock.releaseCount)
        assertEquals("Teardown must close the client", 1, ssdp.closeCount)
    }

    // ---------------------------------------------------------------------------
    // G3 CODA Y1 pin (post-seal Errant Y1 cure) — a cancellation observed while
    // start()'s own pruneExpiredDeadlines is contended on devicesMutex must still
    // reach the NonCancellable finally, not escape the launched body ahead of the
    // receive loop's try/finally. Uses the disclosed devicesMutexForTest seam
    // (Fabricator send-back, G3 CODA pin brief) on a StandardTestDispatcher, where
    // a coroutine suspended at Mutex.lock() resumes — and a cancel observed there
    // throws CancellationException — deterministically.
    // ---------------------------------------------------------------------------

    /**
     * TA1 (what tested): a test coroutine locks [NetworkDiscoveryManager.devicesMutexForTest]
     *   before [NetworkDiscoveryManager.start] is called; `start()` runs to
     *   `pruneExpiredDeadlines`'s `devicesMutex.withLock` and parks on the held
     *   mutex (confirmed by the lock having been acquired exactly once with no
     *   receive-loop collection yet observed); [NetworkDiscoveryManager.stopAndJoin]
     *   is then invoked, cancelling the parked coroutine at that suspension.
     *   Asserts the run settles at a terminal [ScanStatus.Idle] (never left resting
     *   at [ScanStatus.Scanning]), the multicast lock's release count equals its
     *   acquire count, and [NetworkDiscoveryManager.isRunning] reads `false`.
     *
     * TA2 (user-observable): a listener who leaves the Streaming sub-tab (releasing
     *   the browse session, triggering [NetworkDiscoveryManager.stopAndJoin]) at the
     *   exact instant discovery's own housekeeping is contending for its internal
     *   device-list lock never sees the Scan control wedge stuck disabled, and never
     *   leaves the WiFi multicast lock silently held past that session's own
     *   teardown — the discovery tier tears down cleanly no matter when the stop
     *   lands.
     *
     * TA3 (semantics): pins the G3 CODA post-seal Errant Y1 cure — [start]'s KDoc,
     *   "Exactly one terminal now covers the WHOLE launched body": the interface
     *   rebuild and the cross-session deadline prune run INSIDE the receive loop's
     *   own `try`, ahead of `collect`, so a cancellation observed on their
     *   contended slow path reaches the same `NonCancellable` `finally` a
     *   cancellation observed inside `collect` already did — never escaping the
     *   launched coroutine before the `try` is entered (the pre-cure hole: lock
     *   left held, no terminal written, `_scanStatus` stuck at the attempt's own
     *   synchronous `Scanning`).
     */
    @Test
    fun `Y1 pin - a cancel observed while pruneExpiredDeadlines is contended on devicesMutex still reaches the NonCancellable finally`() = runTest {
        val scope = CoroutineScope(StandardTestDispatcher(testScheduler) + SupervisorJob())
        val ssdp = DrivenSsdpClient(MutableSharedFlow(extraBufferCapacity = 8))
        val lock = CountingLockProvider()
        val manager = NetworkDiscoveryManager.createForTest(
            scope = scope,
            ssdpClient = ssdp,
            fetcher = NoOpFetcher(),
            lockProvider = lock,
            timeSource = SchedulerTimeSource(testScheduler),
        )

        // (a)+(b): a test coroutine holds devicesMutexForTest ahead of start().
        val holder = scope.launch { manager.devicesMutexForTest.lock() }
        runCurrent()

        // (c): start() — Scanning admits synchronously, the launched body begins.
        manager.start()
        // (d): the launched body runs to pruneExpiredDeadlines's withLock and
        // parks — maybeRebuildSsdpClientForInterface() is a no-op in the
        // test-factory posture (wifiInterfaceResolver defaults to null in
        // createForTest, not wired here), so the prune is the first real
        // suspension the launched body reaches. Confirmed below: the lock was
        // acquired exactly once and the receive loop never got as far as closing
        // the client (no collection has happened yet).
        runCurrent()
        assertEquals("multicast lock acquired once before the parked prune", 1, lock.acquireCount)
        assertEquals("no teardown has run yet — parked, not failed", 0, lock.releaseCount)
        assertTrue(
            "still resting at the synchronous Scanning admission while parked on the held mutex",
            manager.scanStatus.value is ScanStatus.Scanning,
        )

        // (e): stopAndJoin() cancels the parked prune's suspension.
        val stopper = scope.launch { manager.stopAndJoin() }
        // (f): the cancellation is delivered and the NonCancellable finally runs
        // to completion — nothing in this test-factory posture suspends inside it
        // (no scanWindowJob was ever assigned; ssdpClient.close() and
        // lockProvider.release() are both non-suspending fakes).
        runCurrent()

        // (g): release the test hold — pruneExpiredDeadlines never entered its own
        // body (it was cancelled while still parked at the lock acquisition), so
        // nothing else is waiting on this release but the housekeeping below.
        manager.devicesMutexForTest.unlock()
        advanceUntilIdle()

        val status = manager.scanStatus.value
        assertTrue("terminal must be Idle, not left resting at Scanning", status is ScanStatus.Idle)
        assertEquals(
            "multicast lock release count must equal acquire count — no leak past this session's own teardown",
            lock.acquireCount,
            lock.releaseCount,
        )
        assertFalse("isRunning must read false once the NonCancellable finally has completed", manager.isRunning)

        holder.join()
        stopper.join()
        scope.cancel()
        advanceUntilIdle()
    }
}
