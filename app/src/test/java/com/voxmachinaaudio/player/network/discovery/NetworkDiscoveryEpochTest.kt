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
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Unit tests for the [NetworkDiscoveryManager] scan-epoch discipline (Rite of
 * the Numbered Scan, D-WS-9) — pins that the retired successor-join discipline
 * (SW-P1-5) cannot express, because a joined predecessor never reaches a write
 * attempt at all. These pin the NEW discipline's own refusal mechanism — see
 * `scanEpoch`'s KDoc for the bump-and-write / compare-and-write /
 * close-and-stamp discipline these pins exercise.
 *
 * `NetworkDiscoveryManagerRescanTest` and `NetworkDiscoveryDozeWindowTest`
 * remain the pins of record for I40 rate-limiting and the Doze-aware window;
 * this file is additive, not a replacement.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class NetworkDiscoveryEpochTest {

    // ---------------------------------------------------------------------------
    // Doubles
    // ---------------------------------------------------------------------------

    /** Mirrors `NetworkDiscoveryManagerRescanTest.FakeSsdpClient` — controllable send + liveness. */
    private class FakeSsdpClient(
        socketLive: Boolean = true,
    ) : SsdpClient() {
        var sendCallCount = 0
        var socketLive: Boolean = socketLive
        private val _responses = MutableSharedFlow<SsdpEvent>(extraBufferCapacity = 16)
        override val responses: Flow<SsdpEvent> = _responses
        override val hasLiveSocket: Boolean get() = socketLive
        override suspend fun sendMSearchNow() {
            sendCallCount++
        }
        override fun close() { /* no-op */ }
    }

    /**
     * D-WS-7 double: its FIRST `sendMSearchNow()` call synchronously calls back
     * into a successor `rescan()` (modelling the successor's fully-synchronous
     * admission-and-epoch-bump landing in the narrow window while this call is
     * already in flight) and then throws a genuine failure; every subsequent
     * call succeeds normally. Neither the callback nor the throw suspends, so
     * the interleaving is deterministic under `StandardTestDispatcher` — no
     * real thread race is needed to reproduce the epoch's refusal.
     */
    private class RacingSendSsdpClient(
        private val onFirstSend: () -> Unit,
    ) : SsdpClient() {
        var sendCallCount = 0
        override val hasLiveSocket: Boolean = true
        override val responses: Flow<SsdpEvent> = MutableSharedFlow(extraBufferCapacity = 16)
        override suspend fun sendMSearchNow() {
            sendCallCount++
            if (sendCallCount == 1) {
                onFirstSend()
                throw java.io.IOException("Simulated interface loss mid-send")
            }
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
     * G2 CODA (E1/E3) double: its `responses` flow throws a foreign
     * `SocketException` the instant it is collected, and its [close] calls
     * back into [onClose] BEFORE flipping its own [hasLiveSocket] to `false`.
     *
     * Models the manager-observable TERMINAL VALUE of a first-receive
     * failure — the `Failed` terminal stands, never a masqueraded `Idle` —
     * NOT the real client's own liveness timeline (Magos Noosphericus, G2
     * CODA Veritas pass 2, N-2): [hasLiveSocket] here is `true` from
     * construction, a state no real client exhibits before [start] ever
     * runs, and stays `true` straight through the manager's own [close]
     * call — whereas the real client's `responses` flow has already
     * collapsed ITS OWN liveness to `false`, inside its own `finally`,
     * before a first-receive fault is ever delivered to the manager's catch
     * clause. Docketed **D-CD-18**: the genuinely reachable production danger
     * window — the up-to-`RECEIVE_TIMEOUT_MS` period the receive sits
     * BLOCKED, before any exception fires, named in
     * [SsdpClient.sendMSearchNow]'s own KDoc — is exercised by neither case
     * below that shares this double.
     *
     * [close] is invoked by the manager's own teardown AFTER
     * `scanWindowJob?.cancelAndJoin()` has already read (and retired)
     * whatever sibling was assigned at that moment, so a tap admitted from
     * inside [onClose] is a proxy for a sibling admitted reentrant on the
     * teardown — un-joined, its own dispatch deferred to whenever the test
     * dispatcher next runs it.
     */
    private class LoopFailureReentrantSsdpClient(
        private val onClose: () -> Unit,
    ) : SsdpClient() {
        var sendCallCount = 0
        private var live = true
        override val hasLiveSocket: Boolean get() = live
        override val responses: Flow<SsdpEvent> = kotlinx.coroutines.flow.flow {
            throw java.net.SocketException("Simulated foreign socket failure")
        }
        override suspend fun sendMSearchNow() {
            sendCallCount++
        }
        override fun close() {
            onClose()
            live = false
        }
    }

    // ---------------------------------------------------------------------------
    // D-WS-6 — the sibling's own rescanWindowOpen() re-read
    // ---------------------------------------------------------------------------

    /**
     * TA1 (what tested): starts a session, lets its window close, then calls
     * `rescan()` — admitted synchronously — and flips the double's
     * `hasLiveSocket` to `false` BETWEEN the synchronous `rescan()` call and
     * `runCurrent()` (the sibling coroutine's first dispatch). Asserts the
     * sibling's own `rescanWindowOpen()` re-read catches the flip: it writes
     * `Idle(lastCompletedScanAtMs)` under its own epoch and returns before
     * `sendMSearchNow` is ever called — `sendCallCount` stays at the
     * pre-rescan value, and `scanStatus` never shows `Failed`.
     *
     * TA2 (user-observable): a manual Scan tap that lands in the narrow gap
     * where the session has just torn down (an IO-thread-pool dispatch delay
     * long enough to complete cancel, receive unwind, sibling join, close, and
     * the teardown's own terminal write — the receive timeout alone is 2 s)
     * never shows a false "Scan failed" for a search that was never sent; the
     * glass instead settles back on the last real completed-scan state.
     *
     * TA3 (semantics): preserves Witnessed Search D-WS-6 (Rite of the
     * Numbered Scan, D-WS-9, campaign doc call 6c) — a re-read reads the SAME
     * fact through the SAME predicate (`rescanWindowOpen()`) rescan() itself
     * used to admit the sibling; no `Failed` is minted for a search never
     * attempted.
     */
    @Test
    fun `D-WS-6 -- rescan sibling re-reads rescanWindowOpen and un-writes its stale Scanning without sending or minting Failed`() = runTest {
        var fakeTime = 0L
        val dispatcher = StandardTestDispatcher(testScheduler)
        val scope = CoroutineScope(dispatcher + SupervisorJob())
        val ssdp = FakeSsdpClient()
        val manager = NetworkDiscoveryManager.createForTest(
            scope = scope,
            ssdpClient = ssdp,
            fetcher = NoOpFetcher(),
            now = { fakeTime },
            timeSource = SchedulerTimeSource(testScheduler),
        )

        manager.start()
        runCurrent()
        assertTrue("session must be Scanning", manager.scanStatus.value is ScanStatus.Scanning)

        // Let the session's own window close so lastCompletedScanAtMs is a
        // known, non-null value the sibling below must carry forward.
        fakeTime = NetworkDiscoveryManager.SCAN_WINDOW_MS + 1
        advanceTimeBy(NetworkDiscoveryManager.SCAN_WINDOW_MS + 1)
        runCurrent()
        val sessionClosed = manager.scanStatus.value
        assertTrue("session window must have closed, got $sessionClosed", sessionClosed is ScanStatus.Idle)
        val completedAt = (sessionClosed as ScanStatus.Idle).lastScanAt

        fakeTime += 5_001L // past the 5 s rescan rate limit (I40)
        manager.rescan()
        assertTrue("rescan() admits and writes Scanning synchronously", manager.scanStatus.value is ScanStatus.Scanning)
        // D-WS-6: the double flips live = false between rescan() and
        // runCurrent() — the sibling's own re-read of rescanWindowOpen() must
        // see it, not the fact rescan() read a moment earlier.
        ssdp.socketLive = false
        runCurrent()

        val after = manager.scanStatus.value
        assertFalse("no Failed is minted for a search never attempted, got $after", after is ScanStatus.Failed)
        assertTrue("the sibling un-writes its own stale Scanning to Idle, got $after", after is ScanStatus.Idle)
        assertEquals(
            "the un-write carries the last COMPLETED scan's timestamp, not a fresh one",
            completedAt,
            (after as ScanStatus.Idle).lastScanAt,
        )
        assertEquals("no send is attempted once liveness has gone stale", 0, ssdp.sendCallCount)

        scope.cancel()
    }

    // ---------------------------------------------------------------------------
    // E5 (Rite of the Cleared Dockets G2 post-seal Errant, carried to G3) — a
    // D-WS-6 stand-down must not leave a dead rate-limit zone behind it.
    // ---------------------------------------------------------------------------

    /**
     * TA1 (what tested): the SAME D-WS-6 stand-down as the case above, followed
     * IMMEDIATELY (no time advance — well inside [RESCAN_RATE_LIMIT_MS]) by a
     * second `rescan()` tap. Asserts the second tap is ADMITTED — reaches
     * `Scanning` synchronously — rather than silently rate-limited.
     *
     * TA2 (user-observable): the retry tap this gate builds — a Scan tap after
     * a stood-down attempt that accomplished nothing — is never refused for up
     * to 5 seconds by a rate limiter the FIRST, fruitless tap alone stamped.
     *
     * TA3 (semantics, Fixup 1 F4 retrue — Veritas pass 1, Reductor P1): pins
     * E5's cure — [writeIfCurrent]'s `clearRateLimit = true` argument (folded
     * from the former standalone `writeIfCurrentAndClearRateLimit`, which
     * duplicated [writeIfCurrent] body-for-body around this one inserted
     * statement) resets `lastRescanElapsedMs` to "no admitted rescan" inside
     * the SAME epoch-gated step as the stand-down's own status un-write.
     * Mutation, RUN (not merely disclosed — see the mutation ledger,
     * `g3_mut_M3_*` and, on this folded shape, `g3_mut_M3b_*`): reverting the
     * stand-down site to `clearRateLimit = false` (the plain [writeIfCurrent]
     * shape it replaced) makes this case FAIL, alone — the second `rescan()`
     * reads `lastRescanElapsedMs` still stamped from the first, fruitless tap
     * and drops silently.
     */
    @Test
    fun `E5 -- a D-WS-6 stand-down clears the rate limit so the very next tap is not refused`() = runTest {
        var fakeTime = 0L
        val dispatcher = StandardTestDispatcher(testScheduler)
        val scope = CoroutineScope(dispatcher + SupervisorJob())
        val ssdp = FakeSsdpClient()
        val manager = NetworkDiscoveryManager.createForTest(
            scope = scope,
            ssdpClient = ssdp,
            fetcher = NoOpFetcher(),
            now = { fakeTime },
            timeSource = SchedulerTimeSource(testScheduler),
        )

        manager.start()
        runCurrent()
        fakeTime = NetworkDiscoveryManager.SCAN_WINDOW_MS + 1
        advanceTimeBy(NetworkDiscoveryManager.SCAN_WINDOW_MS + 1)
        runCurrent()

        fakeTime += 5_001L // past the 5 s rescan rate limit (I40)
        manager.rescan() // admitted; stamps the rate limiter
        ssdp.socketLive = false // D-WS-6: the sibling's own re-read stands down
        runCurrent()
        assertTrue(
            "the fruitless tap must stand down to Idle first, got ${manager.scanStatus.value}",
            manager.scanStatus.value is ScanStatus.Idle,
        )

        // The very next tap, at the SAME fakeTime — zero elapsed, well inside
        // RESCAN_RATE_LIMIT_MS. Without E5, this would be silently dropped.
        ssdp.socketLive = true
        manager.rescan()
        assertTrue(
            "E5: a stand-down must not leave the next tap rate-limited — it must " +
                "be admitted and write Scanning synchronously, got ${manager.scanStatus.value}",
            manager.scanStatus.value is ScanStatus.Scanning,
        )

        scope.cancel()
    }

    // ---------------------------------------------------------------------------
    // D-WS-7 — a genuine predecessor Failed after a successor bumped the epoch
    // ---------------------------------------------------------------------------

    /**
     * TA1 (what tested): a predecessor `rescan()` sibling's `sendMSearchNow()`
     * synchronously triggers a successor `rescan()` call (bumping the epoch
     * and writing a fresh `Scanning`) before genuinely throwing. Asserts the
     * predecessor's own `Failed` write — attempted immediately afterward under
     * its now-stale epoch — is refused (status shows the successor's
     * `Scanning`, never the predecessor's `Failed`), and that the successor's
     * OWN window subsequently closes to `Idle` normally.
     *
     * TA2 (user-observable): two Scan taps close enough together that the
     * first one's underlying send fails for a genuine reason (e.g. the Wi-Fi
     * interface vanished mid-send) AFTER the second tap has already been
     * admitted never show a stale "Scan failed" banner for the superseded
     * first tap — the glass tracks only the newer, still-live search.
     *
     * TA3 (semantics): preserves Witnessed Search D-WS-7 (Rite of the Numbered
     * Scan, D-WS-9) — a genuine predecessor `Failed` after a successor bumped
     * the epoch is refused structurally; the `CancellationException` rethrow
     * inside `rescan()`'s sibling is idiom, not the guard against a stale
     * writer, so this test deliberately exercises a NON-cancellation failure
     * path that the rethrow alone could not have caught. This double's
     * synchronous callback is a proxy for the multi-threaded interleave; it
     * discriminates `writeIfCurrent`'s refusal, not the thread race.
     */
    @Test
    fun `D-WS-7 -- a genuine predecessor Failed after a successor bumped the epoch is refused, the successor's Idle lands`() = runTest {
        var fakeTime = 0L
        lateinit var manager: NetworkDiscoveryManager
        val dispatcher = StandardTestDispatcher(testScheduler)
        val scope = CoroutineScope(dispatcher + SupervisorJob())
        val ssdp = RacingSendSsdpClient(onFirstSend = {
            // Synchronous, from inside the predecessor's own in-flight send —
            // models the successor's fully-synchronous admission-and-bump
            // landing in the narrow window before the predecessor's genuine
            // failure is even thrown.
            fakeTime = 5_001L
            manager.rescan()
        })
        manager = NetworkDiscoveryManager.createForTest(
            scope = scope,
            ssdpClient = ssdp,
            fetcher = NoOpFetcher(),
            now = { fakeTime },
            timeSource = SchedulerTimeSource(testScheduler),
        )

        manager.rescan() // predecessor — admitted (cold start, no rate limit yet)
        runCurrent()

        val afterPredecessor = manager.scanStatus.value
        assertFalse(
            "the predecessor's stale Failed must not land, got $afterPredecessor",
            afterPredecessor is ScanStatus.Failed,
        )
        assertTrue(
            "the successor's Scanning must stand instead, got $afterPredecessor",
            afterPredecessor is ScanStatus.Scanning,
        )
        assertEquals(
            "both the predecessor's failed send and the successor's own send were genuinely attempted",
            2,
            ssdp.sendCallCount,
        )

        // Let the successor's own window close.
        fakeTime = 5_001L + NetworkDiscoveryManager.SCAN_WINDOW_MS
        advanceTimeBy(NetworkDiscoveryManager.SCAN_WINDOW_MS)
        advanceUntilIdle()

        val after = manager.scanStatus.value
        assertTrue("the successor's own window closes to Idle, got $after", after is ScanStatus.Idle)
        assertEquals(fakeTime, (after as ScanStatus.Idle).lastScanAt)

        scope.cancel()
    }

    // ---------------------------------------------------------------------------
    // Late CAS — a predecessor whose completion races a successor's epoch bump
    // ---------------------------------------------------------------------------

    /**
     * TA1 (what tested): a predecessor `start()` window sibling's OWN
     * window-close `now()` call — injected as the test's `now` seam,
     * one-shot-guarded — synchronously triggers a successor `rescan()` call
     * (bumping the epoch and writing a fresh `Scanning`) before returning
     * `closedAt` to the predecessor. Asserts the predecessor's own
     * `Scanning → Idle` write, attempted immediately after inside
     * `closeWindowIfCurrent` under its now-stale epoch, is refused — status
     * shows the successor's `Scanning`, never the predecessor's `Idle` — and
     * that `lastCompletedScanAtMs` is not stamped by the predecessor (only by
     * the successor's later, successful close).
     *
     * TA2 (user-observable): a completed scan's "last scanned" timestamp never
     * regresses to an earlier, superseded window's close time when a fresh
     * manual Scan lands in the same instant the previous automatic window was
     * finishing — the displayed timestamp always advances, never flickers
     * backward.
     *
     * TA3 (semantics): preserves Cleared Dockets' I5 (Rite of the Cleared
     * Dockets §4, G2) — no status write from a sibling whose epoch has been
     * superseded lands, on any path, including a predecessor that reaches its
     * own write attempt WITHOUT ever being interrupted by cancellation (the
     * one race class the retired successor-join discipline handled via
     * happens-before ordering, and that cooperative Kotlin cancellation alone
     * cannot reproduce on a single-threaded scheduler once a predecessor has
     * already exited its last suspension point). This reentrant construction is
     * a proxy for the multi-threaded interleave; it discriminates
     * `closeWindowIfCurrent`'s refusal, not the thread race.
     */
    @Test
    fun `late-CAS -- a predecessor completing after a successor bumped the epoch through now() is refused, no completion stamp lands`() = runTest {
        var fakeTime = 0L
        var triggered = false
        lateinit var manager: NetworkDiscoveryManager
        val dispatcher = StandardTestDispatcher(testScheduler)
        val scope = CoroutineScope(dispatcher + SupervisorJob())
        val ssdp = FakeSsdpClient()
        val now: () -> Long = {
            if (!triggered) {
                triggered = true
                // Fires from inside the predecessor's own synchronous window-
                // close tail (its closedAt = now() call), immediately before
                // its closeWindowIfCurrent — models the successor's fully-
                // synchronous admission-and-bump landing in that exact gap.
                fakeTime = NetworkDiscoveryManager.SCAN_WINDOW_MS + 5_001L
                manager.rescan()
            }
            fakeTime
        }
        manager = NetworkDiscoveryManager.createForTest(
            scope = scope,
            ssdpClient = ssdp,
            fetcher = NoOpFetcher(),
            now = now,
            timeSource = SchedulerTimeSource(testScheduler),
        )

        manager.start() // predecessor
        runCurrent()
        assertTrue(manager.scanStatus.value is ScanStatus.Scanning)

        fakeTime = NetworkDiscoveryManager.SCAN_WINDOW_MS
        advanceTimeBy(NetworkDiscoveryManager.SCAN_WINDOW_MS)
        runCurrent()

        // The predecessor's own window-close now() call fired the nested
        // successor rescan() first; the predecessor's own closeWindowIfCurrent
        // is refused — status must show the SUCCESSOR's Scanning, not the
        // predecessor's Idle.
        val afterPredecessor = manager.scanStatus.value
        assertTrue(
            "the successor's Scanning must stand, the predecessor's refused Idle must not land, got $afterPredecessor",
            afterPredecessor is ScanStatus.Scanning,
        )

        // Let the successor's own window close.
        advanceTimeBy(NetworkDiscoveryManager.SCAN_WINDOW_MS)
        advanceUntilIdle()
        val after = manager.scanStatus.value
        assertTrue("the successor's own window closes to Idle, got $after", after is ScanStatus.Idle)
        assertEquals(
            "the completion stamp is the successor's, never the refused predecessor's",
            fakeTime,
            (after as ScanStatus.Idle).lastScanAt,
        )

        scope.cancel()
    }

    // ---------------------------------------------------------------------------
    // Late CAS — the predecessor's refused write must not leak a completion stamp
    // ---------------------------------------------------------------------------

    /**
     * TA1 (what tested): the stamp half of the SAME epoch-gate mechanism its
     * late-CAS sibling above also discriminates — this case fails the SAME
     * mutation (striking the epoch gate inside `closeWindowIfCurrent`; see the
     * class mutation ledger), not a second, independently-discriminated one.
     * Same reentrant construction as the sibling case (a predecessor `start()`
     * window sibling's own window-close `now()` call synchronously triggers a
     * successor `rescan()`, bumping the epoch and writing a fresh `Scanning`
     * before the predecessor's own `closedAt` is even returned), but this case
     * adds SCENARIO coverage the sibling case's own final assertion cannot
     * isolate on its own (that assertion is confounded by the SUCCESSOR's
     * later, genuine close, which stamps `lastCompletedScanAtMs` again
     * regardless of what the predecessor did): a graceful
     * [NetworkDiscoveryManager.stopAndJoin] forced immediately after the
     * predecessor's refused write — BEFORE the successor's own window ever
     * closes, so nothing has genuinely completed yet — and the assertion that
     * the resulting teardown rests at `Idle(lastScanAt = null)`. Had the
     * predecessor's refused `Scanning → Idle` write leaked a stamp into
     * `lastCompletedScanAtMs` from outside `closeWindowIfCurrent`'s own
     * monitor step (the shape [closeWindowIfCurrent]'s KDoc names as the
     * closed hazard — Fixup 2, Logis pass-2 P0, I8), this teardown would
     * instead rest at `Idle(lastScanAt = <the predecessor's stale closedAt>)`.
     *
     * TA2 (user-observable): a session stopped in the same narrow window a
     * fresh manual Scan superseded a window that was itself closing never
     * shows "last scanned" ticking to a time nothing actually finished
     * scanning at — an unstarted session's "last scanned" reads exactly as
     * empty as it would on a first-ever launch.
     *
     * TA3 (semantics): preserves Cleared Dockets' I8 (Rite of the Cleared
     * Dockets §4, G2) — `lastCompletedScanAtMs` stamps only for a window that
     * ran its course under the current epoch. This reentrant construction is a
     * proxy for the multi-threaded interleave; it discriminates
     * `closeWindowIfCurrent`'s refusal via the SAME epoch-gate mechanism as
     * its late-CAS sibling above, not a second mechanism and not the thread
     * race itself — its value is the SCENARIO it adds (the stamp is not
     * leaked from a refused write, and a teardown forced before the
     * successor's own window closes rests at `Idle(lastScanAt = null)`), which
     * the sibling case's own confounded final assertion cannot isolate.
     */
    @Test
    fun `late-CAS -- the predecessor's refused write does not stamp lastCompletedScanAtMs, a teardown before the successor completes rests at Idle(null)`() = runTest {
        var fakeTime = 0L
        var triggered = false
        lateinit var manager: NetworkDiscoveryManager
        val dispatcher = StandardTestDispatcher(testScheduler)
        val scope = CoroutineScope(dispatcher + SupervisorJob())
        val ssdp = FakeSsdpClient()
        val now: () -> Long = {
            if (!triggered) {
                triggered = true
                // Same reentrant shape as the sibling case above — fires from
                // inside the predecessor's own closedAt = now() call.
                fakeTime = NetworkDiscoveryManager.SCAN_WINDOW_MS + 5_001L
                manager.rescan()
            }
            fakeTime
        }
        manager = NetworkDiscoveryManager.createForTest(
            scope = scope,
            ssdpClient = ssdp,
            fetcher = NoOpFetcher(),
            now = now,
            timeSource = SchedulerTimeSource(testScheduler),
        )

        manager.start() // predecessor
        runCurrent()
        assertTrue(manager.scanStatus.value is ScanStatus.Scanning)

        fakeTime = NetworkDiscoveryManager.SCAN_WINDOW_MS
        advanceTimeBy(NetworkDiscoveryManager.SCAN_WINDOW_MS)
        runCurrent()

        val afterPredecessor = manager.scanStatus.value
        assertTrue(
            "the successor's Scanning must stand, the predecessor's refused Idle must not land, got $afterPredecessor",
            afterPredecessor is ScanStatus.Scanning,
        )

        // Tear down NOW, before the successor's own window ever closes —
        // nothing has genuinely completed. A leaked stamp from the
        // predecessor's refused write would surface here; the successor's
        // own (later) close cannot mask it because that close never runs.
        manager.stopAndJoin()
        val afterTeardown = manager.scanStatus.value
        assertTrue(
            "graceful teardown before any window completed, got $afterTeardown",
            afterTeardown is ScanStatus.Idle,
        )
        assertEquals(
            "no completion stamp landed from the predecessor's refused write",
            null,
            (afterTeardown as ScanStatus.Idle).lastScanAt,
        )

        scope.cancel()
    }

    // ---------------------------------------------------------------------------
    // D-WS-6, loop-failure mode — the terminal's Failed must not be un-written
    // ---------------------------------------------------------------------------

    /**
     * TA1 (what tested): a session whose receive loop dies to a foreign
     * `SocketException` (the ONLY mode the sealed rite's own KDocs say the
     * D-WS-6 gap belongs to — a graceful stop is caught synchronously by the
     * job arm of [rescanWindowOpen] instead). The double's [close] — called by
     * the manager's teardown AFTER `scanWindowJob?.cancelAndJoin()` has
     * already read and retired the loop's own window sibling — re-enters
     * [NetworkDiscoveryManager.rescan] before flipping [hasLiveSocket] to
     * `false`: at that instant `discoveryJob` is still non-null and active
     * (the coroutine has caught the exception internally, not been
     * cancelled) and the socket still reads live, so [rescanWindowOpen] admits
     * the tap. That tap's own window sibling is assigned to [scanWindowJob]
     * strictly AFTER the join already read that field, so it is never joined,
     * and its dispatch (its first act, the re-read of [rescanWindowOpen]) is
     * deferred on `StandardTestDispatcher`'s FIFO queue until after the
     * teardown's own terminal `Failed` write lands. Asserts the terminal
     * `Failed("Network error…")` STANDS and the reentrant sibling stood down
     * with no send.
     *
     * TA2 (user-observable): a discovery session whose network died mid-scan,
     * hit by a Scan tap in the exact instant its teardown is closing the dead
     * socket, still shows "Scan failed" — not a bare, unexplained "Idle" that
     * silently drops the Scan button until the next session cycle (the
     * F-WS-1 dead-button shape, this time with no failure banner to explain
     * it).
     *
     * TA3 (semantics): pins Rite of the Cleared Dockets G2's H4 totality ("a
     * failure never masquerades as Idle") and I5 ("no status write from a
     * superseded sibling lands, on any path") in the ONE mode the sealed
     * rite's own D-WS-6 pin (above) cannot reach — that pin's tap lands after
     * a window has already closed gracefully to `Idle`, so its stand-down and
     * a genuine teardown terminal coincide and the pin cannot discriminate
     * "restore the teardown's terminal" from "write `Idle(lastCompleted)`".
     * This case gives the teardown a real `Failed` terminal to protect. The
     * `close()`-reentrant admission point is a proxy for the escaped-join
     * interleave a genuine multi-threaded IO-pool dispatch delay would
     * otherwise require (production reaches the SHAPE this proxy exercises,
     * not this exact admission point — G2 CODA Errant, "Pin direction";
     * disclosed per `Doctrine/test_attestation_charter.md` §TA3, "What
     * semantics the test preserves" — a proxy construction must name what it
     * discriminates, not the thread race it stands in for). See
     * [LoopFailureReentrantSsdpClient]'s own KDoc for the further divergence
     * this double carries on `hasLiveSocket`'s TIMELINE specifically (not
     * merely the admission point) and the blocked-receive coverage gap
     * (D-CD-18) it leaves — shared by this case and its no-tap sibling below.
     * Mutation: reverting the G2 CODA's admission-time capture back to the
     * sibling's own in-body `val mine = scanEpoch.get()` must make this case
     * FAIL — the stand-down then un-writes the terminal's `Failed` to `Idle`.
     */
    @Test
    fun `D-WS-6 loop-failure mode -- a tap reentrant on the teardown's close() stands down without un-writing the terminal's Failed`() = runTest {
        var fakeTime = 0L
        lateinit var manager: NetworkDiscoveryManager
        val dispatcher = StandardTestDispatcher(testScheduler)
        val scope = CoroutineScope(dispatcher + SupervisorJob())
        val ssdp = LoopFailureReentrantSsdpClient(onClose = {
            // Synchronous, from inside the teardown's own `ssdpClient.close()`
            // call — models a Scan tap landing in the reentrant window between
            // the teardown's `scanWindowJob?.cancelAndJoin()` read and its own
            // terminal bump.
            manager.rescan()
        })
        manager = NetworkDiscoveryManager.createForTest(
            scope = scope,
            ssdpClient = ssdp,
            fetcher = NoOpFetcher(),
            now = { fakeTime },
            timeSource = SchedulerTimeSource(testScheduler),
        )

        manager.start()
        runCurrent()

        val after = manager.scanStatus.value
        assertTrue(
            "the loop-failure terminal must stand — a reentrant, un-joined sibling's stand-down must not un-write it, got $after",
            after is ScanStatus.Failed,
        )
        assertEquals("the reentrant sibling stood down before any send was attempted", 0, ssdp.sendCallCount)

        scope.cancel()
    }

    // ---------------------------------------------------------------------------
    // start()'s own window-sibling admission — no reentrant tap
    // ---------------------------------------------------------------------------

    /**
     * TA1 (what tested): a session whose receive loop dies to a foreign
     * `SocketException` on the very FIRST collection — no reentrant tap of any
     * kind, [LoopFailureReentrantSsdpClient]'s `onClose` a no-op. Asserts
     * `start()`'s own scan-window sibling — the one [scanWindowJob] is assigned
     * to at admission, `mine` captured from `start()`'s own `bumpAndWrite {
     * Scanning }` — never un-writes the teardown's `Failed` terminal, and that
     * no send is attempted (`start()`'s own sibling never sends in any case;
     * this pins the STATUS side of the same discipline W2 pins on the SEND
     * side).
     *
     * TA2 (user-observable): a discovery session whose network dies on the very
     * first receive — no Scan tap involved at all — still shows "Scan failed",
     * never a bare "Idle" masking the failure.
     *
     * TA3 (semantics): preserves Rite of the Cleared Dockets G2's H4 totality
     * and I5, on `start()`'s OWN admission path rather than `rescan()`'s (the
     * shape W2 and the sealed D-WS-6 pin both exercise via `rescan()`). Per
     * `Doctrine/test_attestation_charter.md` §TA3, disclosed here rather than
     * asserted: this case is ADDITIVE regression coverage on `start()`'s
     * teardown ordering (IC-1/IC-2, this fixup's own invariant table) — it is
     * NOT a capture-timing discriminator the way W2 is. THIS case exercises
     * only ONE of the two arms `start()`'s own sibling's retirement has: (a)
     * no reentrant admission intervenes, so `scanWindowJob?.cancelAndJoin()`
     * retires the SAME job it admitted, in ITS OWN teardown — a predecessor
     * cancelled while suspended at its own `delay()` is aborted by
     * `CancellationException` at that suspension point before it ever reaches
     * `closeWindowIfCurrent`, and a predecessor cancelled before its first
     * dispatch never runs its body at all (the same before-dispatch-
     * cancellation contract the receive-loop's own fetch-cleanup KDoc names).
     * Arm (b) — the `rescan()`-replace path, retired instead by a bare
     * `scanWindowJob?.cancel()` — is NOT exercised here; see the SEVENTH
     * `NetworkDiscoveryEpochTest` case for arm (b).
     *
     * **G2 CODA post-seal Errant (X1) — retrue.** Neither arm's cancellation
     * checkpoint is what retires `start()`'s sibling; the epoch compare inside
     * `closeWindowIfCurrent` is (see `start()`'s own capture-line comment for
     * the full argument — not restated here). No mutation of this rite's own
     * mechanisms trips THIS case: reverting the admission-time capture to an
     * in-body `scanEpoch.get()` still leaves the sibling refused (arm (a),
     * exercised here, never even reaches a stale-epoch question — it is
     * retired by its own teardown's join before it can act); striking the
     * teardown's `scanWindowJob?.cancelAndJoin()` still refuses the sibling's
     * write by the epoch compare against the terminal's own later bump;
     * striking the epoch gate inside `closeWindowIfCurrent` still refuses the
     * write via its `is Scanning` guard once the terminal has written `Failed`.
     * This case cannot fail unless the terminal `bumpAndWrite { Failed }`
     * itself is removed — which `NetworkDiscoveryScanStatusTotalityTest`
     * already pins independently. What this case actually pins is narrower:
     * the terminal's existence and its survival past a same-teardown sibling,
     * on `start()`'s OWN admission path rather than `rescan()`'s. The
     * genuinely discriminating twin to W2, for `start()`'s OWN capture line,
     * would require the SAME
     * reentrant-orphaning proxy shape — but `start()` self-guards
     * (`discoveryJob?.isActive == true` is a no-op) against exactly the
     * reentrant admission that would be needed to construct it, so no such
     * twin exists to build without exercising `rescan()`'s capture instead
     * (Logis P1's own residual, carried — not resolved by this case). See
     * [LoopFailureReentrantSsdpClient]'s own KDoc for the `hasLiveSocket`
     * timeline divergence this proxy carries (D-CD-18) — shared with its
     * loop-failure-mode sibling above.
     */
    @Test
    fun `start()'s own window sibling -- a loop failure on the very first session with no tap leaves the terminal Failed standing`() = runTest {
        var fakeTime = 0L
        lateinit var manager: NetworkDiscoveryManager
        val dispatcher = StandardTestDispatcher(testScheduler)
        val scope = CoroutineScope(dispatcher + SupervisorJob())
        val ssdp = LoopFailureReentrantSsdpClient(onClose = {})
        manager = NetworkDiscoveryManager.createForTest(
            scope = scope,
            ssdpClient = ssdp,
            fetcher = NoOpFetcher(),
            now = { fakeTime },
            timeSource = SchedulerTimeSource(testScheduler),
        )

        manager.start()
        advanceUntilIdle()

        val after = manager.scanStatus.value
        assertTrue(
            "the loop-failure terminal must stand, got $after",
            after is ScanStatus.Failed,
        )
        assertEquals("start()'s own sibling never sends in any case", 0, ssdp.sendCallCount)

        scope.cancel()
    }

    // ---------------------------------------------------------------------------
    // G2 CODA post-seal Errant (X2) — a reentrant start() during the dying
    // session's own teardown must be refused until the terminal has landed.
    // ---------------------------------------------------------------------------

    /**
     * TA1 (what tested): a session whose receive loop dies to a foreign
     * `SocketException`, with a Scan tap's [NetworkDiscoveryManager.start]
     * re-entering from inside the teardown's own `ssdpClient.close()` call —
     * the exact reentrant window [discoveryJob]'s post-write nulling (G2 CODA
     * post-seal Errant, X2) exists to close. Asserts three things from inside
     * [LoopFailureReentrantSsdpClient]'s `onClose` callback, BEFORE the
     * teardown's own terminal has written: (a) [NetworkDiscoveryManager.isRunning]
     * still reads `true` — [discoveryJob] has not yet been nulled; (b) the
     * reentrant [NetworkDiscoveryManager.start] call is refused by its own
     * `discoveryJob?.isActive == true` guard — no second job is launched, so
     * `scanStatus` is untouched by the reentrant call and still shows the
     * ORIGINAL session's `Scanning`. After the teardown completes: (c) the
     * original session's `Failed` terminal stands, and
     * [NetworkDiscoveryManager.isRunning] now reads `false`.
     *
     * TA2 (user-observable): a Scan tap landing in the exact instant a dead
     * session's socket is closing produces no spurious second "Searching…"
     * flash a stray, un-refused restart would otherwise show, and the "Scan
     * failed" banner it eventually sees names the ORIGINAL failure, never a
     * phantom second session's.
     *
     * TA3 (semantics, Fixup 1 F2 retrue — Veritas pass 1, Juris/Logis P0,
     * Reductor P1): pins a NARROWER fact than a prior wording of this block
     * claimed. What this test actually proves, verified against evidence
     * (mutation M4, `git diff ... | md5sum` restoration proof): a reentrant
     * [NetworkDiscoveryManager.start] call nested SYNCHRONOUSLY inside the
     * dying session's own `ssdpClient.close()` call is refused by
     * [NetworkDiscoveryManager.start]'s own `discoveryJob?.isActive == true`
     * guard, REGARDLESS of whether [discoveryJob] is nulled before or after
     * the teardown's terminal write — `close()` runs, and returns, strictly
     * before either candidate null-write position, so neither statement order
     * is visible to a callback nested inside it. **This test does NOT
     * discriminate the G2 CODA post-seal Errant's X2 statement-order fix**:
     * M4 (reverting the null-write to its pre-Errant position, immediately
     * after `runCatching { lockProvider.release() }`) produced 0/9 failures
     * in this class, including this case — a prior TA3 wording's claim that
     * reversion "must fail assertions (a) and (b)" is empirically false and
     * has been struck. The X2 reorder's own cure — the ASYNCHRONOUS race
     * (a worker restart genuinely dispatched on a separate turn, landing in
     * the gap between the terminal write and the null-write) — remains
     * argued STRUCTURALLY, at the teardown `finally`'s own comment and at
     * [scanEpoch]'s KDoc, and is witnessed by NO built test; no hook exists
     * in the current suite to construct that asynchronous admission (it would
     * require a genuinely separately-scheduled second `start()` racing the
     * teardown under controlled `runCurrent()` sequencing, not a nested
     * synchronous callback). What this case DOES keep proving, and is worth
     * keeping for: the synchronous-nested reentrancy shape is real (a Scan
     * tap's [NetworkBrowseSession.wake] could in principle be delivered
     * through a callback nested this deeply) and IS refused, independent of
     * the X2 ordering — a distinct, narrower invariant from the one a prior
     * wording of this TA3 claimed.
     */
    @Test
    fun `G2 CODA X2 -- a reentrant start() from inside the dying session's own teardown is refused until the terminal lands`() = runTest {
        var fakeTime = 0L
        lateinit var manager: NetworkDiscoveryManager
        val dispatcher = StandardTestDispatcher(testScheduler)
        val scope = CoroutineScope(dispatcher + SupervisorJob())
        var isRunningDuringClose: Boolean? = null
        var statusDuringClose: ScanStatus? = null
        val ssdp = LoopFailureReentrantSsdpClient(onClose = {
            // Synchronous, from inside the teardown's own `ssdpClient.close()`
            // call — models a Scan-tap-driven start() (NetworkBrowseSession's
            // wake() -> onDiscoveryStart() -> this) landing in the reentrant
            // window between the socket close and the teardown's own
            // terminal bump.
            isRunningDuringClose = manager.isRunning
            manager.start()
            statusDuringClose = manager.scanStatus.value
        })
        manager = NetworkDiscoveryManager.createForTest(
            scope = scope,
            ssdpClient = ssdp,
            fetcher = NoOpFetcher(),
            now = { fakeTime },
            timeSource = SchedulerTimeSource(testScheduler),
        )

        manager.start()
        runCurrent()

        assertEquals(
            "X2: discoveryJob must still read active — not yet nulled — while the " +
                "dying session's terminal write is pending",
            true,
            isRunningDuringClose,
        )
        assertTrue(
            "X2: the reentrant start() must be refused by its own isActive guard — " +
                "status must still show the ORIGINAL session's Scanning, not a fresh " +
                "restart's, got $statusDuringClose",
            statusDuringClose is ScanStatus.Scanning,
        )

        val after = manager.scanStatus.value
        assertTrue(
            "the original session's Failed terminal must stand after teardown, got $after",
            after is ScanStatus.Failed,
        )
        assertFalse("isRunning must read false once the terminal has landed", manager.isRunning)

        scope.cancel()
    }

    // ---------------------------------------------------------------------------
    // A rescan admitted while start()'s own window sibling is mid-delay()
    // ---------------------------------------------------------------------------

    /**
     * TA1 (what tested): `start()` admits its own window sibling A and lets it
     * run to A's own FIRST suspension (`advanceScanWindow`'s opening `delay()`
     * — confirmed, not merely assumed, to be A's earliest possible suspension:
     * `advanceScanWindow`'s only statement ahead of that `delay()` is a
     * non-suspending `timeSource.markNow()`, and its `while` guard is true on
     * the first check since `SCAN_WINDOW_MS > 0`). While A sits there,
     * `rescan()` (the SAME [FakeSsdpClient] double, live throughout) admits a
     * successor B and cancels A via `scanWindowJob?.cancel()` — a bare cancel,
     * never a join. Asserts that at A's own ORIGINAL deadline (`SCAN_WINDOW_MS`
     * past `start()`), the status is STILL `Scanning` — A's
     * `closeWindowIfCurrent` never lands, A having been cancelled at its own
     * `delay()` before it ever reaches that call — and that only at B's OWN
     * deadline (`SCAN_WINDOW_MS` past `rescan()`) does `Idle` land, stamped
     * with B's own close time, never A's.
     *
     * TA2 (user-observable): a manual Scan tap struck while an earlier,
     * still-open scan window is silently ticking down never leaves the glass
     * reading "Scanning" past the ORIGINAL window's own countdown with nothing
     * actually happening — the countdown the user now sees is the tap's own,
     * and "last scanned" advances to the tap's own completion time, never the
     * superseded window's.
     *
     * TA3 (semantics — G2 CODA post-seal Errant X1 retrue): pins that a
     * superseded predecessor's close ([closeWindowIfCurrent]) is refused
     * across a [rescan] replace — redundant, BY DESIGN, with the two late-CAS
     * cases elsewhere in this file (they pin the same refusal via a stale-CAS
     * write rather than via a cancelled sibling), kept here as a distinct
     * ORDERING scenario: A's own deadline fires with `Scanning` still
     * standing (never `Idle`), and only B's later deadline actually closes
     * the window. This does NOT pin capture-timing (A never reaches
     * `closeWindowIfCurrent` on this interleave at all — it is cancelled
     * first) and does NOT pin that `advanceScanWindow`'s cancellation
     * checkpoint is what retires A: on the walk, A is refused by the epoch
     * compare regardless of whether or where it is cancelled, because
     * [rescan] bumps [scanEpoch] before it cancels A (see `start()`'s own
     * capture-line comment for the full argument).
     */
    @Test
    fun `a rescan admitted while start()'s own window sibling is suspended in its window delay -- the sibling stands down at that suspension, ordering pinned`() = runTest {
        var fakeTime = 0L
        val dispatcher = StandardTestDispatcher(testScheduler)
        val scope = CoroutineScope(dispatcher + SupervisorJob())
        val ssdp = FakeSsdpClient()
        val manager = NetworkDiscoveryManager.createForTest(
            scope = scope,
            ssdpClient = ssdp,
            fetcher = NoOpFetcher(),
            now = { fakeTime },
            timeSource = SchedulerTimeSource(testScheduler),
        )

        manager.start()
        runCurrent()
        assertTrue("session must be Scanning, A admitted", manager.scanStatus.value is ScanStatus.Scanning)

        // Let virtual time pass while A sits inside advanceScanWindow's own
        // delay() -- well short of A's own SCAN_WINDOW_MS deadline -- so A's
        // original deadline and B's (rescan's own) deadline land at
        // distinguishable virtual times below.
        fakeTime = 3_000L
        advanceTimeBy(3_000L)
        runCurrent()
        assertTrue(
            "A must still be open, mid-delay, not yet closed",
            manager.scanStatus.value is ScanStatus.Scanning,
        )

        // rescan() admits B and cancels A with a bare cancel() -- no join.
        manager.rescan()
        runCurrent()
        assertTrue("B's own Scanning must stand after admission", manager.scanStatus.value is ScanStatus.Scanning)
        assertEquals("B's own send must have been attempted", 1, ssdp.sendCallCount)

        // A's ORIGINAL deadline (SCAN_WINDOW_MS past start()) -- A must never
        // reach closeWindowIfCurrent; status must still show Scanning (B's).
        advanceTimeBy(NetworkDiscoveryManager.SCAN_WINDOW_MS - 3_000L + 1)
        runCurrent()
        val atAsDeadline = manager.scanStatus.value
        assertTrue(
            "A's own closeWindowIfCurrent never lands -- status must still be Scanning at A's original deadline, got $atAsDeadline",
            atAsDeadline is ScanStatus.Scanning,
        )

        // B's OWN deadline (SCAN_WINDOW_MS past rescan()) -- only now does
        // Idle land, stamped with B's own close time.
        fakeTime = 3_000L + NetworkDiscoveryManager.SCAN_WINDOW_MS
        advanceTimeBy(3_000L)
        advanceUntilIdle()
        val after = manager.scanStatus.value
        assertTrue("B's own window closes to Idle, got $after", after is ScanStatus.Idle)
        assertEquals(
            "the completion stamp is B's own close time, never A's",
            fakeTime,
            (after as ScanStatus.Idle).lastScanAt,
        )

        scope.cancel()
    }
}
