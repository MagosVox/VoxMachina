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

package com.voxmachinaaudio.player.network.lifecycle

import com.voxmachinaaudio.player.network.discovery.DeviceDescriptionFetcher
import com.voxmachinaaudio.player.network.discovery.DiscoveredDevice
import com.voxmachinaaudio.player.network.discovery.MulticastLockProvider
import com.voxmachinaaudio.player.network.discovery.NetworkDiscoveryManager
import com.voxmachinaaudio.player.network.discovery.ScanStatus
import com.voxmachinaaudio.player.network.discovery.SchedulerTimeSource
import com.voxmachinaaudio.player.network.discovery.SsdpClient
import com.voxmachinaaudio.player.network.discovery.SsdpEvent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Unit tests for [NetworkBrowseSession] — Charitable Wire H6 (P2-A), Risen
 * Wire Gate 4.
 *
 * Invariants under test (Charitable Wire Gate 6 invariants 1–3 + H6 scope):
 * - 0→1 consumer edge starts the session exactly once; N concurrent consumers
 *   share one session (no second start).
 * - 1→0 consumer edge stops the session exactly once; a non-final release
 *   stops nothing.
 * - Re-acquisition after a full stop restarts the session.
 * - Unbalanced release is clamped (no negative count, no spurious stop).
 * - Acquire/release settling before the worker wakes produces zero churn;
 *   consumer-handoff interleavings (release + acquire) never tear the loop
 *   down while a consumer remains.
 * - Wired to a real [NetworkDiscoveryManager] (fake sockets): session start
 *   acquires the multicast lock and enters Scanning; session stop releases the
 *   lock, closes the client, and rests at Idle; re-acquire restarts the loop.
 *
 * House idiom: fakes + no real sockets, StandardTestDispatcher for
 * deterministic worker stepping. [NetworkBrowseSession] is instance-scoped
 * (no process-wide singleton state) — no resetForTest discipline applies.
 *
 * **Rite of the First Tongue Gate A addendum (R-G1-5) — CONSTRUCTION-ONLY.**
 * The `transfer`-tier tests below (`acquireTransfer`/`releaseTransfer`/
 * [NetworkBrowseSession.withTransferWork]/[NetworkBrowseSession.transferActive])
 * verify the counter machinery in isolation ONLY: edge-triggering, independence
 * from the session/discovery tiers, unbalanced-release clamping, and joint
 * `countsForTest()` atomicity extended to the triple. Gate A ships ZERO
 * production acquirers of the transfer tier — no end-to-end proof that a real
 * `browseTracks` page fetch or enrollment probe drives [transferActive] true,
 * and no proof that [ForegroundServiceTypePolicy]'s dataSync predicate is
 * genuinely exercised by native-lane transfer work, exists yet. That proof
 * lands at Gate B Veritas once `SubsonicLibrarySource` wires the first
 * acquirer. Do not read the counter-level green here as NT-I14 discharge for
 * native browse — see [NetworkBrowseSession]'s own KDoc, "Third tier" section.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class NetworkBrowseSessionTest {

    // ---------------------------------------------------------------------------
    // Counter-lambda harness
    // ---------------------------------------------------------------------------

    private class Harness(scope: CoroutineScope) {
        var starts = 0
        var stops = 0
        // Rite of the Cleared Dockets G3: isDiscoveryRunning is required with
        // no default — this local flag mirrors the manager-truth contract
        // for a harness with no real NetworkDiscoveryManager behind it,
        // toggled only by the default discovery no-op callbacks below.
        private var discoveryRunning = false
        val session = NetworkBrowseSession(
            scope = scope,
            onSessionStart = { starts++ },
            onSessionStop = { stops++ },
            onDiscoveryStart = { discoveryRunning = true },
            onDiscoveryStop = { discoveryRunning = false },
            isDiscoveryRunning = { discoveryRunning },
        )
    }

    private fun TestScope.makeScope(): CoroutineScope =
        CoroutineScope(StandardTestDispatcher(testScheduler) + SupervisorJob())

    // ---------------------------------------------------------------------------
    // Refcount edges
    // ---------------------------------------------------------------------------

    @Test
    fun `first acquire starts the session exactly once`() = runTest {
        val scope = makeScope()
        val h = Harness(scope)

        h.session.acquire()
        runCurrent()

        assertEquals("0→1 edge must start once", 1, h.starts)
        assertEquals(0, h.stops)
        assertTrue(h.session.sessionActive.value)
        assertEquals(1, h.session.consumerCountForTest())
        scope.cancel()
    }

    @Test
    fun `second concurrent acquire does not start a second session`() = runTest {
        val scope = makeScope()
        val h = Harness(scope)

        h.session.acquire()
        runCurrent()
        h.session.acquire()
        runCurrent()

        assertEquals("N consumers share ONE session — no second start", 1, h.starts)
        assertEquals(0, h.stops)
        assertEquals(2, h.session.consumerCountForTest())
        scope.cancel()
    }

    @Test
    fun `non-final release stops nothing - final release stops exactly once`() = runTest {
        val scope = makeScope()
        val h = Harness(scope)

        h.session.acquire()
        h.session.acquire()
        runCurrent()

        h.session.release()
        runCurrent()
        assertEquals("Non-final release must not stop the session", 0, h.stops)
        assertTrue(h.session.sessionActive.value)

        h.session.release()
        runCurrent()
        assertEquals("1→0 edge must stop exactly once", 1, h.stops)
        assertEquals(1, h.starts)
        assertFalse(h.session.sessionActive.value)
        assertEquals(0, h.session.consumerCountForTest())
        scope.cancel()
    }

    @Test
    fun `re-acquire after full stop restarts the session`() = runTest {
        val scope = makeScope()
        val h = Harness(scope)

        h.session.acquire()
        runCurrent()
        h.session.release()
        runCurrent()
        assertEquals(1, h.starts)
        assertEquals(1, h.stops)

        h.session.acquire()
        runCurrent()
        assertEquals("Re-acquisition must restart", 2, h.starts)
        assertEquals(1, h.stops)
        assertTrue(h.session.sessionActive.value)
        scope.cancel()
    }

    @Test
    fun `unbalanced release is clamped - no spurious stop and no negative count`() = runTest {
        val scope = makeScope()
        val h = Harness(scope)

        h.session.release() // never acquired
        runCurrent()
        assertEquals(0, h.starts)
        assertEquals("Unbalanced release must never stop", 0, h.stops)
        assertEquals("Count must clamp at zero", 0, h.session.consumerCountForTest())

        // The clamp must not poison a subsequent legitimate acquire.
        h.session.acquire()
        runCurrent()
        assertEquals(1, h.starts)
        assertEquals(1, h.session.consumerCountForTest())
        scope.cancel()
    }

    // ---------------------------------------------------------------------------
    // Churn / interleaving
    // ---------------------------------------------------------------------------

    @Test
    fun `acquire then release settling before the worker wakes produces zero churn`() = runTest {
        val scope = makeScope()
        val h = Harness(scope)

        // Both land before any runCurrent — the worker observes the settled
        // count (0) and must touch nothing.
        h.session.acquire()
        h.session.release()
        runCurrent()

        assertEquals("Settled-at-zero must start nothing", 0, h.starts)
        assertEquals(0, h.stops)
        assertFalse(h.session.sessionActive.value)
        scope.cancel()
    }

    @Test
    fun `consumer handoff - release plus acquire before worker wakes keeps the session running`() =
        runTest {
            val scope = makeScope()
            val h = Harness(scope)

            // Consumer A (Streaming sub-tab) holds the session.
            h.session.acquire()
            runCurrent()
            assertEquals(1, h.starts)

            // Navigation handoff: A releases and B (ContentDirectoryBrowse)
            // acquires before the worker runs — count never settles at zero.
            h.session.release()
            h.session.acquire()
            runCurrent()

            assertEquals("Handoff must not restart the session", 1, h.starts)
            assertEquals("Handoff must not stop the session", 0, h.stops)
            assertTrue(h.session.sessionActive.value)
            assertEquals(1, h.session.consumerCountForTest())
            scope.cancel()
        }

    // ---------------------------------------------------------------------------
    // Transfer tier (Rite of the First Tongue Gate A, R-G1-5) — CONSTRUCTION-ONLY.
    // Counter-level only; see the class KDoc addendum above for what these
    // tests do NOT prove.
    // ---------------------------------------------------------------------------

    private class TransferHarness(scope: CoroutineScope) {
        var transferStarts = 0
        var transferStops = 0
        // See Harness's own comment — same mirror, needed because the
        // "transfer tier is independent" test below calls plain acquire().
        private var discoveryRunning = false
        val session = NetworkBrowseSession(
            scope = scope,
            onSessionStart = {},
            onSessionStop = {},
            onDiscoveryStart = { discoveryRunning = true },
            onDiscoveryStop = { discoveryRunning = false },
            isDiscoveryRunning = { discoveryRunning },
            onTransferStart = { transferStarts++ },
            onTransferStop = { transferStops++ },
        )
    }

    @Test
    fun `first acquireTransfer starts the transfer tier exactly once`() = runTest {
        val scope = makeScope()
        val h = TransferHarness(scope)

        h.session.acquireTransfer()
        runCurrent()

        assertEquals("0→1 edge must start once", 1, h.transferStarts)
        assertEquals(0, h.transferStops)
        assertTrue(h.session.transferActive.value)
        assertEquals(1, h.session.transferConsumerCountForTest())
        scope.cancel()
    }

    @Test
    fun `second concurrent acquireTransfer does not start a second transfer tier`() = runTest {
        val scope = makeScope()
        val h = TransferHarness(scope)

        h.session.acquireTransfer()
        runCurrent()
        h.session.acquireTransfer()
        runCurrent()

        assertEquals("N consumers share ONE transfer start — no second start", 1, h.transferStarts)
        assertEquals(0, h.transferStops)
        assertEquals(2, h.session.transferConsumerCountForTest())
        scope.cancel()
    }

    @Test
    fun `non-final releaseTransfer stops nothing - final releaseTransfer stops exactly once`() = runTest {
        val scope = makeScope()
        val h = TransferHarness(scope)

        h.session.acquireTransfer()
        h.session.acquireTransfer()
        runCurrent()

        h.session.releaseTransfer()
        runCurrent()
        assertEquals("Non-final release must not stop the transfer tier", 0, h.transferStops)
        assertTrue(h.session.transferActive.value)

        h.session.releaseTransfer()
        runCurrent()
        assertEquals("1→0 edge must stop exactly once", 1, h.transferStops)
        assertEquals(1, h.transferStarts)
        assertFalse(h.session.transferActive.value)
        assertEquals(0, h.session.transferConsumerCountForTest())
        scope.cancel()
    }

    @Test
    fun `re-acquireTransfer after full stop restarts the transfer tier`() = runTest {
        val scope = makeScope()
        val h = TransferHarness(scope)

        h.session.acquireTransfer()
        runCurrent()
        h.session.releaseTransfer()
        runCurrent()
        assertEquals(1, h.transferStarts)
        assertEquals(1, h.transferStops)

        h.session.acquireTransfer()
        runCurrent()
        assertEquals("Re-acquisition must restart", 2, h.transferStarts)
        assertEquals(1, h.transferStops)
        assertTrue(h.session.transferActive.value)
        scope.cancel()
    }

    @Test
    fun `unbalanced releaseTransfer is clamped - no spurious stop and no negative count`() = runTest {
        val scope = makeScope()
        val h = TransferHarness(scope)

        h.session.releaseTransfer() // never acquired
        runCurrent()
        assertEquals(0, h.transferStarts)
        assertEquals("Unbalanced release must never stop", 0, h.transferStops)
        assertEquals("Count must clamp at zero", 0, h.session.transferConsumerCountForTest())

        // The clamp must not poison a subsequent legitimate acquire.
        h.session.acquireTransfer()
        runCurrent()
        assertEquals(1, h.transferStarts)
        assertEquals(1, h.session.transferConsumerCountForTest())
        scope.cancel()
    }

    @Test
    fun `transfer tier is independent of session and discovery tiers`() = runTest {
        val scope = makeScope()
        val h = TransferHarness(scope)

        // acquireTransfer alone must never touch the session/discovery counts —
        // the tier this ruling adds is NOT a sub-lifecycle of the session tier
        // (unlike discovery), per R-G1-5.
        h.session.acquireTransfer()
        runCurrent()

        assertTrue(h.session.transferActive.value)
        assertFalse("Transfer must not imply session", h.session.sessionActive.value)
        assertFalse("Transfer must not imply discovery", h.session.discoveryActive.value)
        assertEquals(0, h.session.consumerCountForTest())
        assertEquals(0, h.session.discoveryConsumerCountForTest())

        // Conversely, ordinary session/discovery acquisition must never touch
        // the transfer count.
        h.session.acquire()
        runCurrent()
        assertEquals(1, h.session.transferConsumerCountForTest())
        assertEquals(1, h.session.consumerCountForTest())

        scope.cancel()
    }

    @Test
    fun `withTransferWork acquires for the block span and releases on normal return`() = runTest {
        val scope = makeScope()
        val h = TransferHarness(scope)
        var sawActiveInsideBlock = false

        val result = h.session.withTransferWork {
            runCurrent()
            sawActiveInsideBlock = h.session.transferActive.value
            "ok"
        }
        runCurrent()

        assertEquals("ok", result)
        assertTrue("Transfer tier must be active while the block runs", sawActiveInsideBlock)
        assertFalse("Transfer tier must stop after the block returns", h.session.transferActive.value)
        assertEquals(0, h.session.transferConsumerCountForTest())
        scope.cancel()
    }

    @Test
    fun `withTransferWork releases even when the block throws`() = runTest {
        val scope = makeScope()
        val h = TransferHarness(scope)

        try {
            h.session.withTransferWork<Unit> {
                runCurrent()
                throw IllegalStateException("boom")
            }
            org.junit.Assert.fail("expected the block's exception to propagate")
        } catch (e: IllegalStateException) {
            assertEquals("boom", e.message)
        }
        runCurrent()

        assertFalse("finally-guaranteed release must still run", h.session.transferActive.value)
        assertEquals(0, h.session.transferConsumerCountForTest())
        scope.cancel()
    }

    // ---------------------------------------------------------------------------
    // Wired to a real NetworkDiscoveryManager (fake sockets)
    // ---------------------------------------------------------------------------

    private class CountingLockProvider : MulticastLockProvider {
        var acquireCount = 0
        var releaseCount = 0
        override fun acquire() { acquireCount++ }
        override fun release() { releaseCount++ }
    }

    /** SsdpClient driven by an external flow — no real sockets; counts closes. */
    private class DrivenSsdpClient : SsdpClient() {
        var closeCount = 0
        private val events = MutableSharedFlow<SsdpEvent>(extraBufferCapacity = 8)
        override val responses: Flow<SsdpEvent> = events
        override fun close() { closeCount++ }
    }

    private class NoOpFetcher : DeviceDescriptionFetcher(
        httpClient = okhttp3.OkHttpClient(),
        domParser = com.voxmachinaaudio.player.network.xml.DomXmlParser(),
    ) {
        override suspend fun fetch(usn: String, location: String): DiscoveredDevice? = null
    }

    @Test
    fun `session lifecycle drives discovery - lock and loop start on acquire and tear down on last release`() =
        runTest {
            val scope = makeScope()
            val lock = CountingLockProvider()
            val ssdp = DrivenSsdpClient()
            val manager = NetworkDiscoveryManager.createForTest(
                scope = scope,
                ssdpClient = ssdp,
                fetcher = NoOpFetcher(),
                lockProvider = lock,
                now = { 7_000L },
                timeSource = SchedulerTimeSource(testScheduler),
            )
            // Native Tongues G0 build (g): discovery is wired via the
            // onDiscoveryStart/onDiscoveryStop pair, not onSessionStart/Stop —
            // the two-tier decoupling this test now pins.
            val session = NetworkBrowseSession(
                scope = scope,
                onSessionStart = {},
                onSessionStop = {},
                onDiscoveryStart = { manager.start() },
                onDiscoveryStop = { manager.stopAndJoin() },
                isDiscoveryRunning = { manager.isRunning },
            )

            // Zero sessions held — nothing running (CW Gate 6 invariant 1).
            runCurrent()
            assertEquals(0, lock.acquireCount)

            // First acquire (default needsDiscovery=true): lock held, loop scanning
            // (invariant 2). Both tiers rise together for a discovery-needing consumer.
            session.acquire()
            runCurrent()
            assertEquals("Session start must acquire the multicast lock once", 1, lock.acquireCount)
            assertTrue(manager.scanStatus.value is ScanStatus.Scanning)
            assertTrue(session.sessionActive.value)
            assertTrue(session.discoveryActive.value)

            // Second consumer: no double lock acquisition (invariant 3).
            session.acquire()
            runCurrent()
            assertEquals("Refcounted — no second lock acquisition", 1, lock.acquireCount)

            // Non-final release: loop untouched.
            session.release()
            advanceUntilIdle()
            assertEquals(0, lock.releaseCount)
            assertEquals(0, ssdp.closeCount)

            // Final release: graceful teardown — lock released, client closed,
            // status Idle with the teardown timestamp (H4 graceful path).
            session.release()
            advanceUntilIdle()
            assertEquals("Last release must release the lock", 1, lock.releaseCount)
            assertEquals("Last release must close the SSDP client", 1, ssdp.closeCount)
            val status = manager.scanStatus.value
            assertTrue("Session stop is graceful — Idle, never Failed; got $status", status is ScanStatus.Idle)
            assertEquals(7_000L, (status as ScanStatus.Idle).lastScanAt)
            assertFalse(session.sessionActive.value)
            assertFalse(session.discoveryActive.value)

            // Re-acquire: the manager restarts — a fresh lock hold, Scanning again.
            session.acquire()
            runCurrent()
            assertEquals("Re-acquired session must re-acquire the lock", 2, lock.acquireCount)
            assertTrue(manager.scanStatus.value is ScanStatus.Scanning)

            scope.cancel()
        }

    // ---------------------------------------------------------------------------
    // NT-I14 pins — Native Tongues G0 build (g): discovery decoupled from
    // "browse session alive" (L30). The multicast lock's lifetime tracks ONLY
    // the discovery-needing consumer count, never the generic session count.
    // ---------------------------------------------------------------------------

    @Test
    fun `NT-I14 - lock released when the last discovery-needing consumer releases even while the session stays alive`() =
        runTest {
            val scope = makeScope()
            val lock = CountingLockProvider()
            val ssdp = DrivenSsdpClient()
            val manager = NetworkDiscoveryManager.createForTest(
                scope = scope,
                ssdpClient = ssdp,
                fetcher = NoOpFetcher(),
                lockProvider = lock,
                now = { 7_000L },
                timeSource = SchedulerTimeSource(testScheduler),
            )
            val session = NetworkBrowseSession(
                scope = scope,
                onSessionStart = {},
                onSessionStop = {},
                onDiscoveryStart = { manager.start() },
                onDiscoveryStop = { manager.stopAndJoin() },
                isDiscoveryRunning = { manager.isRunning },
            )

            // Consumer A needs discovery (e.g. DLNA); consumer B does not (the
            // future native-lane seam this class opens).
            session.acquire(needsDiscovery = true)
            session.acquire(needsDiscovery = false)
            runCurrent()
            assertEquals(1, lock.acquireCount)
            assertTrue(session.sessionActive.value)
            assertTrue(session.discoveryActive.value)
            assertEquals(2, session.consumerCountForTest())
            assertEquals(1, session.discoveryConsumerCountForTest())

            // A releases: discovery's only consumer is gone — the lock is
            // released and SSDP stops, but the SESSION stays alive because B
            // still holds it.
            session.release(needsDiscovery = true)
            advanceUntilIdle()
            assertEquals("Discovery's last release must release the lock", 1, lock.releaseCount)
            assertEquals("Discovery's last release must close the SSDP client", 1, ssdp.closeCount)
            assertFalse("Discovery tier must stop", session.discoveryActive.value)
            assertTrue("Session tier must stay alive — B still holds it", session.sessionActive.value)
            assertEquals(1, session.consumerCountForTest())
            assertEquals(0, session.discoveryConsumerCountForTest())

            // B releases last: the session tier itself now stops too.
            session.release(needsDiscovery = false)
            advanceUntilIdle()
            assertFalse(session.sessionActive.value)
            assertEquals("no second lock release — B never held discovery", 1, lock.releaseCount)
            assertEquals(0, session.consumerCountForTest())

            scope.cancel()
        }

    @Test
    fun `NT-I14 - lock is never acquired for a session that never starts discovery`() = runTest {
        val scope = makeScope()
        val lock = CountingLockProvider()
        val ssdp = DrivenSsdpClient()
        val manager = NetworkDiscoveryManager.createForTest(
            scope = scope,
            ssdpClient = ssdp,
            fetcher = NoOpFetcher(),
            lockProvider = lock,
            now = { 7_000L },
            timeSource = SchedulerTimeSource(testScheduler),
        )
        var sessionStarts = 0
        val session = NetworkBrowseSession(
            scope = scope,
            onSessionStart = { sessionStarts++ },
            onSessionStop = {},
            onDiscoveryStart = { manager.start() },
            onDiscoveryStop = { manager.stopAndJoin() },
            isDiscoveryRunning = { manager.isRunning },
        )

        // A native-lane-shaped consumer: holds a browse session but never
        // needs SSDP discovery.
        session.acquire(needsDiscovery = false)
        runCurrent()

        assertEquals("Session bookkeeping must still run", 1, sessionStarts)
        assertTrue(session.sessionActive.value)
        assertFalse("Discovery must never start for a needsDiscovery=false consumer", session.discoveryActive.value)
        assertEquals("Multicast lock must never be acquired", 0, lock.acquireCount)
        assertTrue("SSDP scan status must stay untouched (Idle, never Scanning)", manager.scanStatus.value is ScanStatus.Idle)

        session.release(needsDiscovery = false)
        advanceUntilIdle()
        assertFalse(session.sessionActive.value)
        assertEquals("No lock was ever acquired, so none is released", 0, lock.releaseCount)

        scope.cancel()
    }

    // ---------------------------------------------------------------------------
    // F1 (Fixup 1, Rite of the Cleared Dockets G3 Veritas pass 1 — Scrutator
    // P0 / Ergonomicus conditional P0 / Logis P1 / Noosphericus P1,
    // convergent): the worker's discovery-start arm spends at most ONE
    // attempt per wake, never re-entering the SAME wake's start arm no matter
    // how many times [isDiscoveryRunning] reads false on a later pass of the
    // SAME `while (true)` iteration.
    // ---------------------------------------------------------------------------

    /**
     * TA1 (what tested): a harness whose [NetworkBrowseSession]'s
     * `isDiscoveryRunning` NEVER observes success on its own (always reads
     * `false`, modelling a launched discovery attempt whose async death lands
     * before the worker's own next re-read on every pass — the exact race
     * Fixup 1's ledger, mutation M5, constructs) — `onDiscoveryStart` counts
     * its own calls. Asserts: one `acquire(needsDiscovery = true)` +
     * `runCurrent()` (one wake) produces EXACTLY one discovery-start call, not
     * an unbounded run inside that same wake; a SEPARATE, later `wake()` +
     * `runCurrent()` produces exactly a SECOND call — the per-wake bound does
     * not become a permanent latch, and a genuinely new trigger still
     * retries. Guarded against the defect's own shape: if a regression
     * removed the bound, `onDiscoveryStart` would be re-entered synchronously
     * and unboundedly inside the FIRST wake alone — this harness's own
     * `isDiscoveryRunning` callback flips to `true` once the call count
     * exceeds 2, so a regressed loop still converges (stability check
     * satisfied) and the test FAILS BY COUNT, with a message, rather than
     * hanging `runCurrent()` — a hang discriminates nothing (house rule,
     * `feedback_mutation_ledger_read_the_failure_message.md`).
     *
     * TA2 (user-observable): a single Scan tap (or the Streaming sub-tab's own
     * session-acquire) against a persistently, fast-failing multicast lock
     * must produce ONE retry attempt, not an uncontrolled Searching/Scan-failed
     * flicker the listener cannot start, pause, or stop (Ergonomicus's Q11
     * finding, Veritas pass 1) — the button and status row settle after one
     * attempt per tap, exactly as the retry mechanism promises.
     *
     * TA3 (semantics): pins the F1 cure — [NetworkBrowseSession]'s worker
     * spends its `wantedDiscovery && !discoveryRunning` branch at most once
     * per outer `wakeSignal` iteration (a per-wake local, reset fresh on
     * every new wake), never re-entering it on a later pass of the SAME
     * wake's inner reconciliation loop. Mutation M5 (posed, not predicted;
     * see the Fixup 1 mutation ledger): striking the per-wake bound and
     * reverting the consult to bare `isDiscoveryRunning()` reopens the
     * same-wake re-entry this test exists to refuse.
     */
    @Test
    fun `F1 - one discovery start per wake even when isDiscoveryRunning never observes success`() = runTest {
        val scope = makeScope()
        var discoveryStartCalls = 0
        var terminate = false
        val session = NetworkBrowseSession(
            scope = scope,
            onSessionStart = {},
            onSessionStop = {},
            onDiscoveryStart = {
                discoveryStartCalls++
                if (discoveryStartCalls > 2) {
                    // Guard against the defect's own shape (see TA1): a
                    // regressed, unbounded worker would keep re-entering this
                    // arm inside the SAME wake forever. Flip the consult to
                    // "running" once this test's own budget (one start per
                    // wake, exercised twice) is exceeded, so a regressed loop
                    // still converges and the assertion below fails BY COUNT
                    // — never a silent hang.
                    terminate = true
                }
            },
            onDiscoveryStop = {},
            isDiscoveryRunning = { terminate },
        )

        session.acquire(needsDiscovery = true)
        runCurrent()
        assertEquals(
            "one wake (the acquire's own 0->1 edge) must produce exactly ONE " +
                "discovery start, even though isDiscoveryRunning never reports success",
            1,
            discoveryStartCalls,
        )

        session.wake()
        runCurrent()
        assertEquals(
            "a SECOND, independent wake must still retry — the F1 bound is per-wake, not permanent",
            2,
            discoveryStartCalls,
        )

        scope.cancel()
    }

    // ---------------------------------------------------------------------------
    // F1b (Fixup 2, Archmagos verification of Fixup 1 — P1 BLOCKING): the F1
    // per-wake latch must not itself livelock the discovery-STOP arm. A
    // same-wake acquire-then-release churn must settle the worker cleanly,
    // never spin the `!wantedDiscovery && discoveryRunning` branch forever.
    // ---------------------------------------------------------------------------

    /**
     * TA1 (what tested): a harness whose `isDiscoveryRunning` always reads
     * `false` — [NetworkBrowseSession]'s worker must therefore rely ENTIRELY
     * on its own [onDiscoveryStart]'s F1 latch to know discovery is (was)
     * running. `onDiscoveryStart`'s own callback calls [NetworkBrowseSession.release]
     * (`needsDiscovery = true`) on itself, REENTRANT on the SAME pass —
     * deterministic, JVM-only proxy (house idiom, cf.
     * `LoopFailureReentrantSsdpClient`'s `onClose`) for the real-thread race
     * the Fixup 1 report mis-filed as a flake: a consumer releasing its
     * discovery-needing hold BEFORE the worker's own next pass reads
     * `counts` again, landing the release strictly between two passes of the
     * SAME outer `wakeSignal` iteration. Asserts, after ONE
     * `acquire(needsDiscovery = true)` + `runCurrent()`: `sessionActive`
     * reads `false` (the worker reached and completed the session-stop
     * branch — proof the discovery-stop arm did NOT spin ahead of it
     * forever), `onDiscoveryStart` fired exactly once, `onDiscoveryStop`
     * fired at most once. Guarded against the defect's own shape: a
     * regressed, uncleared latch would match the discovery-stop arm on
     * EVERY subsequent pass of the SAME wake, a tight non-suspending spin no
     * `runCurrent()` could return from on its own — `onDiscoveryStop`'s own
     * callback throws `CancellationException` once its call count exceeds 2,
     * forcibly cancelling the worker's job so the loop is forced to exit and
     * the assertions below fail BY COUNT / BY STATE, with a message, rather
     * than hanging the test runner (a hang discriminates nothing).
     *
     * TA2 (user-observable): navigating away from the Streaming sub-tab (or
     * any rapid session churn) immediately after a Scan-tap-triggered retry
     * must not leave the tab's `DisposableEffect` teardown wedged — the
     * consumer count must genuinely reach zero and the session state must
     * genuinely settle, not spin invisibly on a background worker thread
     * while the UI believes the session has already torn down.
     *
     * TA3 (semantics): pins the F1b cure — [startedThisWake] is cleared once
     * the discovery-STOP arm has actually run (not left standing after a
     * same-wake release), so the OR against it in the per-pass consult
     * cannot latch the stop arm open past its own genuine transition, and
     * the reconciliation loop still reaches `!wantedSession && sessionRunning`
     * on the SAME wake. Mutation M6 (posed, not predicted; see the Fixup 2
     * mutation ledger): reverting the cure (the stop arm no longer clears
     * [startedThisWake]) reopens the livelock this test exists to refuse.
     */
    @Test
    fun `F1b - a release reentrant on the worker's own discovery-start pass does not livelock the stop arm`() = runTest {
        val scope = makeScope()
        var discoveryStartCalls = 0
        var discoveryStopCalls = 0
        lateinit var session: NetworkBrowseSession
        session = NetworkBrowseSession(
            scope = scope,
            onSessionStart = {},
            onSessionStop = {},
            onDiscoveryStart = {
                discoveryStartCalls++
                // Reentrant proxy for the real-thread race the F1b walk
                // describes (see TA1) — releasing from inside this callback
                // lands the release deterministically, between THIS pass and
                // the worker's NEXT pass, on the same single-threaded
                // StandardTestDispatcher.
                session.release(needsDiscovery = true)
            },
            onDiscoveryStop = {
                discoveryStopCalls++
                if (discoveryStopCalls > 2) {
                    // Guard against the defect's own shape (see TA1): force
                    // the worker's job to end once this test's own budget is
                    // exceeded, so a regressed livelock fails BY STATE
                    // (sessionActive still true below) rather than hanging.
                    throw kotlinx.coroutines.CancellationException("F1b guard: onDiscoveryStop exceeded budget")
                }
            },
            isDiscoveryRunning = { false },
        )

        session.acquire(needsDiscovery = true)
        runCurrent()

        assertFalse(
            "the worker must settle sessionActive=false once the same-wake release has fully unwound",
            session.sessionActive.value,
        )
        assertEquals("the start arm must fire exactly once for the transient consumer", 1, discoveryStartCalls)
        assertTrue(
            "the stop arm must not spin — at most one genuine stop call for one same-wake release, got $discoveryStopCalls",
            discoveryStopCalls in 0..1,
        )

        scope.cancel()
    }

    // ---------------------------------------------------------------------------
    // I11 (Rite of the Cleared Dockets G3, "The Answered Tap") — the worker
    // never runs two discovery starts concurrently: a wake() while discovery
    // is already running is a safe no-op.
    // ---------------------------------------------------------------------------

    @Test
    fun `I11 - wake while discovery is already running is a no-op - no second discovery start`() = runTest {
        val scope = makeScope()
        val lock = CountingLockProvider()
        val ssdp = DrivenSsdpClient()
        val manager = NetworkDiscoveryManager.createForTest(
            scope = scope,
            ssdpClient = ssdp,
            fetcher = NoOpFetcher(),
            lockProvider = lock,
            now = { 7_000L },
            timeSource = SchedulerTimeSource(testScheduler),
        )
        var discoveryStartCalls = 0
        val session = NetworkBrowseSession(
            scope = scope,
            onSessionStart = {},
            onSessionStop = {},
            onDiscoveryStart = { discoveryStartCalls++; manager.start() },
            onDiscoveryStop = { manager.stopAndJoin() },
            isDiscoveryRunning = { manager.isRunning },
        )

        session.acquire(needsDiscovery = true)
        runCurrent()
        assertEquals("the first acquire must start discovery exactly once", 1, discoveryStartCalls)
        assertTrue("discovery must be genuinely running before the wake below", manager.isRunning)

        // I11: a tap arriving while the loop is genuinely running must be a
        // safe no-op — the worker's own stability check
        // (`wantedDiscovery == discoveryRunning`) breaks the reconciliation
        // loop before the transition `when` is ever reached, and even if it
        // were reached, NetworkDiscoveryManager.start()'s own
        // `discoveryJob?.isActive == true` guard is the second line of
        // defence against a double start (serialisation contract, I11).
        session.wake()
        runCurrent()
        assertEquals(
            "a wake while discovery is running must never re-run onDiscoveryStart",
            1,
            discoveryStartCalls,
        )
        assertTrue(manager.scanStatus.value is ScanStatus.Scanning)

        session.release(needsDiscovery = true)
        advanceUntilIdle()
        scope.cancel()
    }

    // ---------------------------------------------------------------------------
    // Logis P1 cure — compound counter atomicity (Native Tongues G0 Veritas
    // cure wave). Real threads, real dispatcher, no runTest scheduler: the
    // scheduler serializes worker steps around `runCurrent()`/`advanceUntilIdle()`
    // calls and can never reproduce the torn intermediate read a genuinely
    // concurrent IO-dispatched worker could observe against two independently
    // written AtomicIntegers. This test hammers real acquire()/release() calls
    // from two real threads against a worker running on a real dispatcher and
    // asserts the invariant from a third observer thread.
    //
    // **Observer correction (coordinator/Senioris finding, post-first-run):**
    // the observer must NOT read [NetworkBrowseSession.discoveryActive] and
    // [NetworkBrowseSession.sessionActive] as two SEPARATE StateFlow reads —
    // those are two independently-published volatiles, and a legal
    // interleaving exists where the observer's discoveryActive read is
    // ordered before the worker's teardown, the worker then completes BOTH
    // teardown writes, and the observer's SUBSEQUENT sessionActive read lands
    // after — reporting a "violation" no production state pair ever actually
    // held simultaneously. Spanning an invariant across two separate
    // publications with a racing two-read observer cannot verify anything.
    // The invariant this class actually guarantees atomically is
    // `discovery <= session` on ONE [NetworkBrowseSession.countsForTest]
    // snapshot (the cure this test exists to pin) — that is what the hot
    // loop below asserts. The [sessionActive]/[discoveryActive]/[transferActive]
    // StateFlows are asserted ONLY at the quiescent point after all hammers
    // and the worker have settled, where a racing read is not a concern.
    //
    // Rite of the First Tongue Gate A extension: a THIRD hammer thread drives
    // the independent transfer tier concurrently with the session/discovery
    // hammers, against the SAME worker/AtomicReference<Counts>, to pin that
    // widening [Counts] to a triple did not reintroduce a torn-read window
    // for the session/discovery pair, and that the transfer tier's own count
    // settles correctly under the same concurrent pressure.
    // ---------------------------------------------------------------------------

    @Test
    fun `real-thread hammering of acquire-release never observes discovery exceeding session on one snapshot`() {
        val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
        // AtomicBoolean, not a plain var: this harness's single worker
        // coroutine may hop real IO-pool threads across suspension points,
        // and a plain local captured by three separate lambdas has no
        // visibility guarantee across that hop the way a class field's
        // @Volatile would provide.
        val discoveryRunning = AtomicBoolean(false)
        val session = NetworkBrowseSession(
            scope = scope,
            onSessionStart = {},
            onSessionStop = {},
            onDiscoveryStart = { discoveryRunning.set(true) },
            onDiscoveryStop = { discoveryRunning.set(false) },
            isDiscoveryRunning = { discoveryRunning.get() },
        )

        val iterationsPerHammer = 15_000
        val startLatch = CountDownLatch(1)
        val hammersDone = CountDownLatch(3)
        val violation = AtomicBoolean(false)
        val executor = Executors.newFixedThreadPool(4)

        try {
            val hammer = Runnable {
                startLatch.await()
                repeat(iterationsPerHammer) {
                    session.acquire()
                    session.release()
                }
                hammersDone.countDown()
            }
            val transferHammer = Runnable {
                startLatch.await()
                repeat(iterationsPerHammer) {
                    session.acquireTransfer()
                    session.releaseTransfer()
                }
                hammersDone.countDown()
            }
            val observer = Runnable {
                startLatch.await()
                // Poll until all hammers report done, bounded so a stuck
                // hammer thread can never hang the test. Each iteration reads
                // ALL THREE counts from the SAME snapshot via countsForTest() —
                // the sanctioned joint read (see that accessor's KDoc) — so
                // this assertion is against one atomically-published Counts
                // instance, never a race between two separate publications.
                var boundedPolls = 0
                while (hammersDone.count > 0L && boundedPolls < 2_000_000) {
                    val (sessionCount, discoveryCount, transferCount) = session.countsForTest()
                    if (discoveryCount > sessionCount || transferCount < 0) {
                        violation.set(true)
                        break
                    }
                    boundedPolls++
                }
            }

            executor.execute(hammer)
            executor.execute(hammer)
            executor.execute(transferHammer)
            val observerFuture = executor.submit(observer)
            startLatch.countDown()

            val settled = hammersDone.await(30, TimeUnit.SECONDS)
            assertTrue("hammer threads must settle within the bound", settled)
            observerFuture.get(10, TimeUnit.SECONDS)

            // Quiescent point: every acquire is now paired with its release
            // and no hammer thread is still mutating the counts, so polling
            // the worker to catch up and asserting the three SEPARATE
            // StateFlows here is sound — no race is possible in this window.
            val quiescentDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
            while (System.nanoTime() < quiescentDeadline &&
                (session.sessionActive.value || session.discoveryActive.value || session.transferActive.value)
            ) {
                Thread.sleep(5)
            }
        } finally {
            executor.shutdownNow()
            scope.cancel()
        }

        assertFalse(
            "discovery count must never exceed session count (and transfer must never go " +
                "negative) on a single countsForTest() snapshot (the torn-read window the " +
                "atomic Counts triple closes)",
            violation.get(),
        )
        // The session settles back to fully idle once every acquire is paired
        // with its release, regardless of interleaving.
        assertEquals(0, session.consumerCountForTest())
        assertEquals(0, session.discoveryConsumerCountForTest())
        assertEquals(0, session.transferConsumerCountForTest())
        assertFalse("worker must settle sessionActive=false at quiescence", session.sessionActive.value)
        assertFalse("worker must settle discoveryActive=false at quiescence", session.discoveryActive.value)
        assertFalse("worker must settle transferActive=false at quiescence", session.transferActive.value)
    }
}
