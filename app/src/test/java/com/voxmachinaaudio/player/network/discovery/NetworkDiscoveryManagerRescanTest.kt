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

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Unit tests for [NetworkDiscoveryManager.rescan] — Gate 4 deliverable 30.
 *
 * Invariant I40: calls within 5000 ms of the last admitted rescan are silently dropped.
 * Monotonic [SystemClock.elapsedRealtime] is injectable via the [now] seam.
 *
 * Covers:
 * 1. [ScanStatus] transitions on a successful rescan.
 * 2. Rate-limit: second rescan within 5 s is dropped (no [ScanStatus.Scanning] re-emit).
 * 3. Rate-limit: rescan after 5 s passes is admitted.
 * 4. Failed rescan (SsdpClient throws) → [ScanStatus.Failed].
 */
@OptIn(ExperimentalCoroutinesApi::class)
class NetworkDiscoveryManagerRescanTest {

    // ---------------------------------------------------------------------------
    // Fake SsdpClient — controllable sendMSearchNow
    // ---------------------------------------------------------------------------

    private class FakeSsdpClient(
        private val throwOnSend: Boolean = false,
        /**
         * Witnessed Search: whether the double claims an open socket. `true` (the
         * default — a no-op send is a send that succeeded) admits rescans; `false`
         * models the session-start gap (loop running, socket not yet open).
         */
        socketLive: Boolean = true,
    ) : SsdpClient() {
        var sendCallCount = 0
        var socketLive: Boolean = socketLive

        private val _responses = MutableSharedFlow<SsdpEvent>(extraBufferCapacity = 16)
        override val responses: Flow<SsdpEvent> = _responses
        override val hasLiveSocket: Boolean get() = socketLive

        override suspend fun sendMSearchNow() {
            sendCallCount++
            if (throwOnSend) throw java.io.IOException("Simulated network failure")
        }

        override fun close() { /* no-op */ }
    }

    /**
     * Fixup 2 double: a loop whose cancellation takes time to unwind — the shape of
     * the real client's blocking receive, which keeps the socket open for up to its
     * timeout after `job.cancel()`. `responses` parks until cancelled, then holds
     * in a NonCancellable block until [unwind] completes; the socket claim stays
     * live for that whole span.
     */
    private class UnwindingSsdpClient(
        private val unwind: CompletableDeferred<Unit>,
        /** When > 0, [sendMSearchNow] suspends this long after counting — the shape of the real burst's inter-copy delay. */
        private val burstDelayMs: Long = 0L,
    ) : SsdpClient() {
        var sendCallCount = 0
        private var live = false
        override val hasLiveSocket: Boolean get() = live
        override val responses: Flow<SsdpEvent> = flow {
            live = true
            try {
                awaitCancellation()
            } finally {
                withContext(NonCancellable) { unwind.await() }
                live = false
            }
        }
        override suspend fun sendMSearchNow() {
            sendCallCount++
            if (burstDelayMs > 0) delay(burstDelayMs)
        }
        override fun close() = Unit
    }

    private class NoOpFetcher : DeviceDescriptionFetcher(
        httpClient = okhttp3.OkHttpClient(),
        domParser = com.voxmachinaaudio.player.network.xml.DomXmlParser(),
    ) {
        override suspend fun fetch(usn: String, location: String): DiscoveredDevice? = null
    }

    // ---------------------------------------------------------------------------
    // Helpers
    // ---------------------------------------------------------------------------

    private fun makeManager(
        ssdpClient: FakeSsdpClient,
        now: () -> Long,
    ): NetworkDiscoveryManager {
        val dispatcher = UnconfinedTestDispatcher()
        val scope = CoroutineScope(dispatcher + SupervisorJob())
        return NetworkDiscoveryManager.createForTest(
            scope = scope,
            ssdpClient = ssdpClient,
            fetcher = NoOpFetcher(),
            now = now,
        )
    }

    // ---------------------------------------------------------------------------
    // Tests
    // ---------------------------------------------------------------------------

    @Test
    fun `rescan transitions scanStatus Idle → Scanning → Idle`() = runTest {
        // Uses StandardTestDispatcher (via makeManagerStd) so the 5 s delay is controllable
        // via advanceTimeBy. fakeTime is advanced to match the moment compareAndSet fires.
        var fakeTime = 10_000L
        val ssdp = FakeSsdpClient()
        val manager = makeManagerStd(ssdp, now = { fakeTime })

        manager.rescan()
        // scanStatus is set to Scanning synchronously before the scope.launch call;
        // confirm it is Scanning before advancing time.
        assertTrue(
            "scanStatus must be Scanning immediately after rescan(), got ${manager.scanStatus.value}",
            manager.scanStatus.value is ScanStatus.Scanning,
        )

        // Advance clock + fake now() past the scan window so compareAndSet resolves.
        fakeTime = 10_000L + NetworkDiscoveryManager.SCAN_WINDOW_MS
        advanceTimeBy(NetworkDiscoveryManager.SCAN_WINDOW_MS)
        advanceUntilIdle()

        val status = manager.scanStatus.value
        assertTrue(
            "scanStatus must be Idle after successful rescan, got $status",
            status is ScanStatus.Idle,
        )
        val idle = status as ScanStatus.Idle
        assertEquals("lastScanAt must equal fakeTime at window-close", fakeTime, idle.lastScanAt)
    }

    @Test
    fun `second rescan within 5s rate-limit window is dropped`() = runTest {
        var fakeTime = 0L
        val ssdp = FakeSsdpClient()
        val manager = makeManager(ssdp, now = { fakeTime })

        // First rescan admitted
        manager.rescan()
        advanceUntilIdle()
        assertEquals(1, ssdp.sendCallCount)

        // Advance only 4999 ms — still inside rate window
        fakeTime = 4_999L
        manager.rescan()
        advanceUntilIdle()

        assertEquals("Second call within 5s must be rate-limited", 1, ssdp.sendCallCount)
    }

    @Test
    fun `rescan after rate-limit window passes is admitted`() = runTest {
        var fakeTime = 0L
        val ssdp = FakeSsdpClient()
        val manager = makeManager(ssdp, now = { fakeTime })

        // First rescan
        manager.rescan()
        advanceUntilIdle()
        assertEquals(1, ssdp.sendCallCount)

        // Advance past 5000 ms
        fakeTime = 5_001L
        manager.rescan()
        advanceUntilIdle()

        assertEquals("Rescan after window must be admitted", 2, ssdp.sendCallCount)
    }

    @Test
    fun `failed rescan transitions to ScanStatus Failed`() = runTest {
        var fakeTime = 0L
        val ssdp = FakeSsdpClient(throwOnSend = true)
        val manager = makeManager(ssdp, now = { fakeTime })

        manager.rescan()
        advanceUntilIdle()

        val status = manager.scanStatus.value
        assertTrue(
            "scanStatus must be Failed after ssdpClient throws, got $status",
            status is ScanStatus.Failed,
        )
    }

    @Test
    fun `first rescan always admitted even when lastScanAt is -1`() = runTest {
        var fakeTime = 100L
        val ssdp = FakeSsdpClient()
        val manager = makeManager(ssdp, now = { fakeTime })

        // Cold-start — lastRescanElapsedMs is -1
        manager.rescan()
        advanceUntilIdle()

        assertEquals("First rescan must always be admitted", 1, ssdp.sendCallCount)
    }

    // ---------------------------------------------------------------------------
    // I48 — bounded scan-window tests (StandardTestDispatcher + virtual time)
    // ---------------------------------------------------------------------------

    /**
     * Builds a manager whose coroutines run on a [StandardTestDispatcher] driven
     * by the [TestScope]'s scheduler. Virtual time advances via [advanceTimeBy] /
     * [advanceUntilIdle]. Required for delay-sensitive I48 assertions.
     */
    private fun TestScope.makeManagerStd(
        ssdpClient: SsdpClient,
        now: () -> Long,
    ): NetworkDiscoveryManager {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val scope = CoroutineScope(dispatcher + SupervisorJob())
        return NetworkDiscoveryManager.createForTest(
            scope = scope,
            ssdpClient = ssdpClient,
            fetcher = NoOpFetcher(),
            now = now,
            // H6 (P2-B): the scan window now closes on a real-elapsed TimeSource
            // deadline; bind it to the test scheduler so advanceTimeBy drives it.
            timeSource = SchedulerTimeSource(testScheduler),
        )
    }

    /**
     * I48 — [start] scan window: status transitions Scanning → Idle after SCAN_WINDOW_MS.
     * The collection loop must keep running (not cancelled) after the window closes.
     */
    @Test
    fun `start() scan window closes after SCAN_WINDOW_MS and transitions to Idle`() = runTest {
        var fakeTime = 0L
        val ssdp = FakeSsdpClient()
        val manager = makeManagerStd(ssdp, now = { fakeTime })

        manager.start()
        // runCurrent() starts the outer coroutine and executes up to the first suspension
        // points — sets _scanStatus = Scanning, launches the window-timer sibling coroutine
        // (which suspends at delay), and suspends the collection loop on the empty flow.
        // Crucially this does NOT advance virtual time, so delay(SCAN_WINDOW_MS) is still pending.
        runCurrent()

        // Status must be Scanning — the window timer has not fired yet.
        assertTrue(
            "scanStatus must be Scanning immediately after start(), got ${manager.scanStatus.value}",
            manager.scanStatus.value is ScanStatus.Scanning,
        )

        // Advance to just before the window closes — must still be Scanning.
        advanceTimeBy(NetworkDiscoveryManager.SCAN_WINDOW_MS - 1)
        runCurrent()
        assertTrue(
            "scanStatus must still be Scanning before window expires",
            manager.scanStatus.value is ScanStatus.Scanning,
        )

        // Advance past the window; set fakeTime so now() returns a meaningful timestamp.
        fakeTime = NetworkDiscoveryManager.SCAN_WINDOW_MS
        advanceTimeBy(1)
        runCurrent()

        val status = manager.scanStatus.value
        assertTrue(
            "scanStatus must be Idle after SCAN_WINDOW_MS, got $status",
            status is ScanStatus.Idle,
        )
        val idle = status as ScanStatus.Idle
        assertEquals(
            "lastScanAt must reflect fakeTime at window-close",
            fakeTime,
            idle.lastScanAt,
        )
    }

    /**
     * I48 — [rescan] scan window: status stays Scanning for the full window, then transitions.
     */
    @Test
    fun `rescan() stays Scanning for full SCAN_WINDOW_MS then transitions to Idle`() = runTest {
        var fakeTime = 10_000L
        val ssdp = FakeSsdpClient()
        val manager = makeManagerStd(ssdp, now = { fakeTime })

        // _scanStatus is set to Scanning synchronously inside rescan() before scope.launch.
        manager.rescan()
        // runCurrent() runs the launched coroutine up to its delay() suspension point
        // (sendMSearchNow executes, then the coroutine suspends on delay) — no time advance.
        runCurrent()

        // After sendMSearchNow() returns but before the delay completes — still Scanning.
        assertTrue(
            "scanStatus must be Scanning while delay is pending, got ${manager.scanStatus.value}",
            manager.scanStatus.value is ScanStatus.Scanning,
        )

        // Advance to just before window close — still Scanning.
        advanceTimeBy(NetworkDiscoveryManager.SCAN_WINDOW_MS - 1)
        runCurrent()
        assertTrue(
            "scanStatus must still be Scanning before SCAN_WINDOW_MS elapses",
            manager.scanStatus.value is ScanStatus.Scanning,
        )

        // Advance past the window; fakeTime captures the timestamp compareAndSet will record.
        fakeTime = 10_000L + NetworkDiscoveryManager.SCAN_WINDOW_MS
        advanceTimeBy(1)
        runCurrent()

        val status = manager.scanStatus.value
        assertTrue(
            "scanStatus must be Idle after scan window, got $status",
            status is ScanStatus.Idle,
        )
    }

    /**
     * I48 — if [rescan] throws during sendMSearchNow(), status goes to Failed and the
     * delayed Idle transition must NOT clobber it.
     */
    @Test
    fun `rescan() Failed state is not clobbered by delayed Idle when sendMSearchNow throws`() =
        runTest {
            var fakeTime = 0L
            val ssdp = FakeSsdpClient(throwOnSend = true)
            val manager = makeManagerStd(ssdp, now = { fakeTime })

            manager.rescan()
            advanceUntilIdle()

            // Status must be Failed immediately (the coroutine returned early, no delay ran).
            assertTrue(
                "scanStatus must be Failed after sendMSearchNow throws, got ${manager.scanStatus.value}",
                manager.scanStatus.value is ScanStatus.Failed,
            )

            // Advance well past SCAN_WINDOW_MS — no Idle must overwrite Failed.
            advanceTimeBy(NetworkDiscoveryManager.SCAN_WINDOW_MS * 2)
            advanceUntilIdle()

            assertFalse(
                "Failed state must not be clobbered by a delayed Idle transition",
                manager.scanStatus.value is ScanStatus.Idle,
            )
            assertTrue(
                "scanStatus must still be Failed after window time passes",
                manager.scanStatus.value is ScanStatus.Failed,
            )
        }

    // ---------------------------------------------------------------------------
    // C4 — rapid-rescan sibling cancellation
    // ---------------------------------------------------------------------------

    /**
     * C4: when rescan() is called a second time (after the rate-limit window has passed),
     * the prior scan-window sibling coroutine is cancelled and a fresh one is launched.
     * The Idle timestamp must reflect the SECOND window's close time, not the first's.
     */
    @Test
    fun `rapid successive rescans cancel prior window sibling and produce correct final Idle timestamp`() =
        runTest {
            // First rescan at t=0; rate-limit is 5s; second rescan at t=5001.
            var fakeTime = 0L
            val ssdp = FakeSsdpClient()
            val manager = makeManagerStd(ssdp, now = { fakeTime })

            // First rescan admitted at fakeTime=0
            manager.rescan()
            runCurrent()
            assertTrue("First rescan must be Scanning", manager.scanStatus.value is ScanStatus.Scanning)

            // Advance past rate-limit window (5001ms) but not past SCAN_WINDOW_MS (8000ms)
            fakeTime = 5_001L
            advanceTimeBy(5_001L)
            runCurrent()
            // First window's sibling is still pending (5001 < 8000)
            assertTrue("Still Scanning after 5001ms", manager.scanStatus.value is ScanStatus.Scanning)

            // Second rescan admitted — cancels the first sibling, launches a new one
            manager.rescan()
            runCurrent()
            assertTrue("Still Scanning after second rescan", manager.scanStatus.value is ScanStatus.Scanning)

            // Advance through the SECOND window's full duration from the new baseline
            // (not from t=0). The second window started at t=5001ms in virtual time.
            // Advance SCAN_WINDOW_MS more:
            fakeTime = 5_001L + NetworkDiscoveryManager.SCAN_WINDOW_MS
            advanceTimeBy(NetworkDiscoveryManager.SCAN_WINDOW_MS)
            advanceUntilIdle()

            val status = manager.scanStatus.value
            assertTrue(
                "After second window closes, status must be Idle, got $status",
                status is ScanStatus.Idle,
            )
            val idle = status as ScanStatus.Idle
            assertEquals(
                "Idle timestamp must reflect the second window's close time",
                fakeTime,
                idle.lastScanAt,
            )
        }

    // ---------------------------------------------------------------------------
    // Rite of the Witnessed Search (SW-P1-5)
    // ---------------------------------------------------------------------------

    /**
     * A rescan against a REAL [SsdpClient] with no loop running (no socket) is
     * dropped: no status write, no window, no completion stamp. The pre-rite
     * revision ran a window on a silent no-op send and stamped a completed scan
     * for a search that never left the device; Fixup 1 reported it `Failed`;
     * Fixup 2 (Veritas pass 2) ruled a tap with no live loop lifecycle churn, not a
     * failure to announce — the Scan button only exists on a screen whose session
     * owns the loop.
     */
    @Test
    fun `Witnessed Search -- rescan with no live SSDP socket is dropped and stamps no completion`() = runTest {
        var fakeTime = 0L
        val dispatcher = StandardTestDispatcher(testScheduler)
        val scope = CoroutineScope(dispatcher + SupervisorJob())
        val manager = NetworkDiscoveryManager.createForTest(
            scope = scope,
            ssdpClient = SsdpClient(), // real client, never collected → no socket
            fetcher = NoOpFetcher(),
            now = { fakeTime },
            timeSource = SchedulerTimeSource(testScheduler),
        )
        val before = manager.scanStatus.value
        assertTrue(before is ScanStatus.Idle && (before as ScanStatus.Idle).lastScanAt == null)

        manager.rescan()
        advanceUntilIdle()
        assertEquals("a tap with no live socket is dropped: no status write", before, manager.scanStatus.value)

        fakeTime = NetworkDiscoveryManager.SCAN_WINDOW_MS * 2
        advanceTimeBy(NetworkDiscoveryManager.SCAN_WINDOW_MS * 2)
        advanceUntilIdle()
        assertEquals(
            "no window may run and stamp Idle for a search that never left the device",
            before,
            manager.scanStatus.value,
        )
        scope.cancel()
    }

    /**
     * Fixup 3 (Logis pass-3 P1): a sibling cancelled INSIDE its burst. The real burst
     * spaces its copies with `delay`, so a cancel-and-join arriving there lands as a
     * `CancellationException` thrown out of `sendMSearchNow` — which the sibling's
     * `catch (e: Exception)` would otherwise turn into a transient `Failed` before the
     * teardown's own terminal overwrote it. The double parks the burst; the assertion
     * is taken while [stopAndJoin] is still held in the loop's unwind, the only moment
     * the transient could show.
     */
    @Test
    fun `Witnessed Search -- a sibling cancelled inside its burst is not a failed scan`() = runTest {
        var fakeTime = 0L
        val unwind = CompletableDeferred<Unit>()
        val ssdp = UnwindingSsdpClient(unwind, burstDelayMs = 300L)
        val manager = makeManagerStd(ssdp, now = { fakeTime })

        manager.start()
        runCurrent()
        assertTrue(manager.scanStatus.value is ScanStatus.Scanning)

        manager.rescan()
        runCurrent()
        assertEquals("the rescan sibling entered its burst", 1, ssdp.sendCallCount)

        val stopping = launch { manager.stopAndJoin() }
        runCurrent()
        assertFalse("stopAndJoin must be parked in the loop's unwind", stopping.isCompleted)
        val midStop = manager.scanStatus.value
        assertFalse(
            "a sibling cancelled inside its burst must not write Failed, got $midStop",
            midStop is ScanStatus.Failed,
        )
        assertTrue("status stays Scanning until the teardown's own terminal, got $midStop", midStop is ScanStatus.Scanning)

        unwind.complete(Unit)
        advanceUntilIdle()
        assertTrue(stopping.isCompleted)
        val after = manager.scanStatus.value
        assertTrue("teardown rests at Idle, got $after", after is ScanStatus.Idle)
        assertEquals("no completion stamp for a torn-down burst", null, (after as ScanStatus.Idle).lastScanAt)

        fakeTime = NetworkDiscoveryManager.SCAN_WINDOW_MS * 2
        advanceTimeBy(NetworkDiscoveryManager.SCAN_WINDOW_MS * 2)
        advanceUntilIdle()
        assertEquals("a joined sibling never writes later", after, manager.scanStatus.value)
    }

    /**
     * Fixup 2 (Scrutator pass-2 P1): the session-stop window. After [stopAndJoin]
     * has cancelled the loop but before the blocking receive has unwound, the real
     * socket is still open. A tap there must be dropped — it would otherwise send a
     * burst nobody collects and launch a sibling no join covers. The double holds
     * the loop in a NonCancellable unwind (the shape of the 2 s receive timeout) so
     * the window is open deterministically.
     */
    @Test
    fun `Witnessed Search -- a rescan while the loop is stopping is dropped, and teardown rests at Idle`() = runTest {
        var fakeTime = 0L
        val unwind = CompletableDeferred<Unit>()
        val ssdp = UnwindingSsdpClient(unwind)
        val manager = makeManagerStd(ssdp, now = { fakeTime })

        manager.start()
        runCurrent()
        assertTrue(manager.scanStatus.value is ScanStatus.Scanning)

        val stopping = launch { manager.stopAndJoin() }
        runCurrent()
        assertFalse("stopAndJoin must be parked in the loop's unwind", stopping.isCompleted)
        assertTrue("the double still holds its socket open during the unwind", ssdp.hasLiveSocket)

        manager.rescan()
        runCurrent()
        assertEquals("a tap during the stop window never sends", 0, ssdp.sendCallCount)

        unwind.complete(Unit)
        advanceUntilIdle()
        assertTrue(stopping.isCompleted)
        val after = manager.scanStatus.value
        assertTrue("teardown rests at Idle, got $after", after is ScanStatus.Idle)
        assertEquals("no completion stamp for a torn-down window", null, (after as ScanStatus.Idle).lastScanAt)

        fakeTime = NetworkDiscoveryManager.SCAN_WINDOW_MS * 2
        advanceTimeBy(NetworkDiscoveryManager.SCAN_WINDOW_MS * 2)
        advanceUntilIdle()
        assertEquals("no orphaned sibling may stamp later", after, manager.scanStatus.value)
    }

    /**
     * After [NetworkDiscoveryManager.stopAndJoin] returns, the cancelled scan-window
     * sibling has been JOINED: no later advance of time lets it stamp a completion
     * over the teardown's Idle(lastCompleted = null).
     */
    @Test
    fun `Witnessed Search -- stopAndJoin joins the window sibling so it can never stamp after teardown`() = runTest {
        var fakeTime = 0L
        val ssdp = FakeSsdpClient()
        val manager = makeManagerStd(ssdp, now = { fakeTime })

        manager.start()
        runCurrent()
        assertTrue(manager.scanStatus.value is ScanStatus.Scanning)

        // Tear down mid-window: the honest teardown rests at Idle(null).
        manager.stopAndJoin()
        runCurrent()
        val afterStop = manager.scanStatus.value
        assertTrue("teardown must rest at Idle, got $afterStop", afterStop is ScanStatus.Idle)
        assertEquals("a torn-down window never stamps a completion", null, (afterStop as ScanStatus.Idle).lastScanAt)

        // Advance well past the window: the joined sibling cannot resurrect and stamp.
        fakeTime = NetworkDiscoveryManager.SCAN_WINDOW_MS * 2
        advanceTimeBy(NetworkDiscoveryManager.SCAN_WINDOW_MS * 2)
        advanceUntilIdle()
        val later = manager.scanStatus.value
        assertTrue(later is ScanStatus.Idle)
        assertEquals("no completion stamp may appear after stopAndJoin returned", null, (later as ScanStatus.Idle).lastScanAt)
    }

    /**
     * Veritas pass 1 (Logis P1): the discriminating case for [NetworkDiscoveryManager.stopAndJoin]'s
     * `cancelAndJoin` — a RESCAN-originated sibling is launched on the manager's scope,
     * not as a child of the receive-loop job, so `job.join()` alone would never wait
     * for it. Torn down mid-window it must never stamp a completion afterwards.
     */
    @Test
    fun `Witnessed Search -- a rescan sibling torn down mid-window by stopAndJoin never stamps afterwards`() = runTest {
        var fakeTime = 0L
        val ssdp = FakeSsdpClient()
        val manager = makeManagerStd(ssdp, now = { fakeTime })

        manager.start()
        runCurrent()
        // Let the session's own window close so the rescan below is the live sibling.
        fakeTime = NetworkDiscoveryManager.SCAN_WINDOW_MS + 1
        advanceTimeBy(NetworkDiscoveryManager.SCAN_WINDOW_MS + 1)
        runCurrent()
        val sessionClosed = manager.scanStatus.value
        assertTrue("session window must have closed, got $sessionClosed", sessionClosed is ScanStatus.Idle)
        val completedAt = (sessionClosed as ScanStatus.Idle).lastScanAt

        fakeTime += 5_001L // past the 5 s rescan rate limit (I40)
        manager.rescan()
        runCurrent()
        assertTrue(manager.scanStatus.value is ScanStatus.Scanning)
        assertEquals(1, ssdp.sendCallCount)

        // Tear down mid-rescan-window: rests at Idle carrying the SESSION window's
        // completion, not the interrupted rescan's.
        manager.stopAndJoin()
        runCurrent()
        val afterStop = manager.scanStatus.value
        assertTrue("teardown must rest at Idle, got $afterStop", afterStop is ScanStatus.Idle)
        assertEquals("an interrupted rescan window never stamps", completedAt, (afterStop as ScanStatus.Idle).lastScanAt)

        fakeTime += NetworkDiscoveryManager.SCAN_WINDOW_MS * 2
        advanceTimeBy(NetworkDiscoveryManager.SCAN_WINDOW_MS * 2)
        advanceUntilIdle()
        val later = manager.scanStatus.value
        assertTrue(later is ScanStatus.Idle)
        assertEquals("the joined rescan sibling cannot stamp after stopAndJoin returned", completedAt, (later as ScanStatus.Idle).lastScanAt)
    }

    /**
     * Veritas pass 1 (Juris P1): a Scan tap inside the session-start gap — the loop
     * is running but its socket is not yet open — is dropped, not reported `Failed`
     * for a search the loop's own opening burst is about to send. It consumes no
     * rate limit: the next tap after the socket opens is admitted.
     */
    @Test
    fun `Witnessed Search -- a rescan during session start is dropped, not Failed, and consumes no rate limit`() = runTest {
        var fakeTime = 0L
        val ssdp = FakeSsdpClient(socketLive = false)
        val manager = makeManagerStd(ssdp, now = { fakeTime })

        manager.start()
        runCurrent()
        val before = manager.scanStatus.value

        manager.rescan()
        runCurrent()
        assertEquals("a session-start tap is dropped: no status write", before, manager.scanStatus.value)
        assertEquals("a dropped tap never sends", 0, ssdp.sendCallCount)
        assertFalse(manager.scanStatus.value is ScanStatus.Failed)

        // The socket opens; the very next tap (no rate-limit elapsed) is admitted.
        ssdp.socketLive = true
        manager.rescan()
        runCurrent()
        assertEquals("a dropped tap must not consume the rate limit", 1, ssdp.sendCallCount)
        assertTrue(manager.scanStatus.value is ScanStatus.Scanning)
    }

    /**
     * C4: confirms that [SsdpClient.sendMSearchNow] was called twice — once per admitted
     * rescan — when two rescans are issued with sufficient time between them.
     */
    @Test
    fun `two successive rescans past rate-limit each call sendMSearchNow once`() = runTest {
        var fakeTime = 0L
        val ssdp = FakeSsdpClient()
        val manager = makeManager(ssdp, now = { fakeTime })

        manager.rescan()
        advanceUntilIdle()
        assertEquals("First rescan must call sendMSearchNow", 1, ssdp.sendCallCount)

        // Advance past rate-limit
        fakeTime = 5_001L
        manager.rescan()
        advanceUntilIdle()
        assertEquals("Second rescan must also call sendMSearchNow", 2, ssdp.sendCallCount)
    }
}
