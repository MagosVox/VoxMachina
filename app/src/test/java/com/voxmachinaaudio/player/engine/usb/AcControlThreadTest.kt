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

package com.voxmachinaaudio.player.engine.usb

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * JVM path-level proof for [AcControlThread] — Rite of the Undivided Claim, G1, §7 test plan.
 *
 * Pure JVM, no Android framework, no live USB device. Simulates the claim→transfer→release
 * bracket with plain in-memory flags recording ordering, mirroring the injected-lambda test
 * seam every real claim site uses.
 */
class AcControlThreadTest {

    /** Simulates a claim→transfer→release bracket that records entry/exit ordering into
     *  [log], with an artificial hold time to widen the window a race would need to land in. */
    private fun recordedBracket(id: String, log: MutableList<String>, holdMs: Long = 20L): () -> Boolean {
        return {
            synchronized(log) { log.add("$id:claim") }
            Thread.sleep(holdMs)
            synchronized(log) { log.add("$id:release") }
            true
        }
    }

    // ── Serialization: runOnAc vs acDispatcher never interleave ──────────────────────

    @Test
    fun `two contending tasks — one via runOnAc, one via acDispatcher — never interleave their bracket`() {
        val funnel = AcControlThread()
        val log = mutableListOf<String>()

        try {
            runBlocking {
                val fromRunOnAc = async(Dispatchers.IO) {
                    funnel.runOnAc(2000L, { false }, recordedBracket("session-config", log))
                }
                val fromDispatcher = async(Dispatchers.IO) {
                    withContext(funnel.acDispatcher) {
                        recordedBracket("hvc", log)()
                    }
                }
                fromRunOnAc.await()
                fromDispatcher.await()
            }

            // Both brackets ran (4 log entries total).
            assertEquals(4, log.size)

            // No interleave: each bracket's claim must be immediately followed by its own
            // release before the other bracket's claim appears.
            val firstId = log[0].substringBefore(":")
            assertEquals("$firstId:claim", log[0])
            assertEquals("$firstId:release", log[1])
            val secondId = log[2].substringBefore(":")
            assertTrue("second bracket's owner differs from the first", secondId != firstId)
            assertEquals("$secondId:claim", log[2])
            assertEquals("$secondId:release", log[3])
        } finally {
            funnel.shutdown()
        }
    }

    @Test
    fun `many contending runOnAc submissions from multiple threads never interleave`() {
        val funnel = AcControlThread()
        val log = mutableListOf<String>()
        val threadCount = 8
        val latch = CountDownLatch(threadCount)
        val threads = (0 until threadCount).map { i ->
            Thread {
                try {
                    funnel.runOnAc(2000L, { false }, recordedBracket("t$i", log, holdMs = 5L))
                } finally {
                    latch.countDown()
                }
            }
        }
        try {
            threads.forEach { it.start() }
            latch.await()

            assertEquals(threadCount * 2, log.size)
            // Walk the log in claim/release pairs — every claim must be immediately
            // followed by ITS OWN release (never another owner's claim in between).
            var i = 0
            while (i < log.size) {
                val owner = log[i].substringBefore(":")
                assertEquals("$owner:claim", log[i])
                assertEquals("$owner:release", log[i + 1])
                i += 2
            }
        } finally {
            funnel.shutdown()
        }
    }

    // ── Release-on-throw ──────────────────────────────────────────────────────────────

    @Test
    fun `a block that throws still releases — funnel does not leak the AC thread`() {
        val funnel = AcControlThread()
        try {
            val released = AtomicBoolean(false)
            var caught: Throwable? = null
            try {
                funnel.runOnAc<Unit>(2000L, { }) {
                    try {
                        throw IllegalStateException("simulated transfer failure")
                    } finally {
                        released.set(true)
                    }
                }
            } catch (e: Throwable) {
                caught = e
            }

            assertTrue("release must run even when block throws", released.get())
            assertTrue("the real exception must surface, not be swallowed", caught is IllegalStateException)

            // The AC thread itself must still be alive/usable after the throw (not leaked
            // or wedged) — a subsequent submission must succeed normally.
            val subsequentRan = AtomicBoolean(false)
            val result = funnel.runOnAc(2000L, { false }) {
                subsequentRan.set(true)
                true
            }
            assertTrue(subsequentRan.get())
            assertTrue(result)
        } finally {
            funnel.shutdown()
        }
    }

    // ── Teardown-safety (INV-G) ────────────────────────────────────────────────────────

    @Test
    fun `after shutdown, runOnAc returns onUnavailable — no exception escapes`() {
        val funnel = AcControlThread()
        funnel.shutdown()

        val onUnavailableCalled = AtomicBoolean(false)
        val blockCalled = AtomicBoolean(false)

        val result = funnel.runOnAc(
            timeoutMs = 500L,
            onUnavailable = { onUnavailableCalled.set(true); "unavailable" },
        ) {
            blockCalled.set(true)
            "ran"
        }

        assertEquals("unavailable", result)
        assertTrue(onUnavailableCalled.get())
        assertFalse("block must never run after shutdown", blockCalled.get())
    }

    @Test
    fun `runOnAc returns onUnavailable on timeout — thread not wedged`() {
        // Exercises the TimeoutException branch (Logis gate-close [P2]) — the exact path the
        // two INV-H timeout [P1]s lived on. A block that overruns its pinned timeout must
        // return onUnavailable, NOT throw, and must not wedge the AC thread.
        val funnel = AcControlThread()
        try {
            val slowBlockFinished = AtomicBoolean(false)
            val onUnavailableCalled = AtomicBoolean(false)

            val result = funnel.runOnAc(
                timeoutMs = 100L,
                onUnavailable = { onUnavailableCalled.set(true); "timed-out" },
            ) {
                // Overruns the 100ms budget; get(timeout) throws TimeoutException → caught →
                // onUnavailable. The task keeps running on the AC thread (a raw claim cannot
                // be safely interrupted mid-transfer) and completes shortly after.
                Thread.sleep(300L)
                slowBlockFinished.set(true)
                "ran"
            }

            assertEquals("timed-out", result)
            assertTrue("onUnavailable must fire on timeout", onUnavailableCalled.get())

            // AC thread must not be wedged: a subsequent submission queues behind the
            // still-finishing slow task, then runs normally.
            val subsequentRan = AtomicBoolean(false)
            val r2 = funnel.runOnAc(2000L, { false }) { subsequentRan.set(true); true }
            assertTrue(subsequentRan.get())
            assertTrue(r2)
            assertTrue("the overrunning block should have completed on the AC thread", slowBlockFinished.get())
        } finally {
            funnel.shutdown()
        }
    }

    // ── Regression: the validity poll's claim succeeds under contention ───────────────

    @Test
    fun `poll-shaped claim succeeds under HVC contention — the exact field defect this rite cures`() {
        // Simulates the field defect's shape: a slow HVC SET_CUR dispatch (acDispatcher)
        // is in flight when the clock-validity poll (runOnAc) tries to claim the AC
        // interface. Pre-rite, the poll's unguarded raw claimInterface(force=true) could
        // be silently stolen by the concurrent HVC claim, and the poll returned
        // UNSUPPORTED without ever completing its transfer. Post-rite, the poll's claim
        // is funneled through the same AC thread as the HVC dispatch, so it queues
        // instead of being stolen — it always eventually claims and completes.
        val funnel = AcControlThread()
        try {
            val pollClaimed = AtomicBoolean(false)
            val pollCompleted = AtomicBoolean(false)
            val hvcStarted = CountDownLatch(1)

            runBlocking {
                val hvcJob = async(Dispatchers.IO) {
                    withContext(funnel.acDispatcher) {
                        hvcStarted.countDown()
                        Thread.sleep(50L) // slow SET_CUR, held on the AC thread
                        true
                    }
                }
                hvcStarted.await()
                // The poll's claim attempt lands WHILE the HVC dispatch holds the thread.
                // Pre-rite this claim could steal the interface out from under the HVC
                // transfer; post-rite it simply queues behind it on the AC thread.
                val pollResult = funnel.runOnAc(
                    timeoutMs = 600L,
                    onUnavailable = { "UNSUPPORTED" },
                ) {
                    pollClaimed.set(true)
                    Thread.sleep(10L)
                    pollCompleted.set(true)
                    "VALID"
                }
                hvcJob.await()

                assertEquals(
                    "poll must complete VALID, never fall back to UNSUPPORTED under contention",
                    "VALID",
                    pollResult,
                )
            }

            assertTrue(pollClaimed.get())
            assertTrue(pollCompleted.get())
        } finally {
            funnel.shutdown()
        }
    }

    // ── AcFunnel conformance ────────────────────────────────────────────────────────

    @Test
    fun `AcControlThread satisfies AcFunnel by forwarding to runOnAc`() {
        val funnel: AcFunnel = AcControlThread()
        val calls = AtomicInteger(0)
        val result = funnel.run(500L, { -1 }) {
            calls.incrementAndGet()
            42
        }
        assertEquals(42, result)
        assertEquals(1, calls.get())
        (funnel as AcControlThread).shutdown()
    }

    // ── Rite of the Undivided Claim, G2 (§19/§20 Sub-1′) — bounded-contention absorption ──
    //
    // G1's per-call-site timeouts were sized to exactly the wrapped op's own worst case
    // (zero slack). Because `hvcDispatchMutex` encloses `withContext(acDispatcher)`
    // (PlaybackService.kt), at most ONE HVC bracket is ever queued on the AC executor
    // ahead of a pre-open op (INV-K′) — so sizing each pre-open funnel timeout to
    // own-worst-case + AC_FUNNEL_CONTENTION_MARGIN_MS (900ms, one HVC-bracket-worst-case
    // + claim/release/dispatch slack — see Uac2StreamConfigurator.kt KDoc) ABSORBS that one
    // bracket instead of spuriously timing out into onUnavailable. These four tests
    // reproduce the exact per-site timeout formula Uac2StreamConfigurator.configurePreOpen
    // uses (own-worst-case + 900ms) against a real HVC-bracket-shaped co-queued task, one
    // per pre-open funnel site (selector, SET_CUR, clock readback, clock-valid poll) — the
    // regression the Regent-ordered Errant caught after G1's gate-close. Formula sites
    // verified unchanged by the Rite of the Fresh Witness (2026-09-09, B4):
    // Uac2StreamConfigurator.kt:388 (selector) and :455 (SET_CUR) — both still
    // own-worst-case + AC_FUNNEL_CONTENTION_MARGIN_MS; the excised skip arm sat before
    // these sites and never touched them.

    private companion object {
        /** Pinned to the production constant (now `internal`) so a drift in the margin is
         *  caught here, not silently — Adnector Interrogus gate-close [P2]. */
        private const val G2_CONTENTION_MARGIN_MS =
            com.voxmachinaaudio.player.engine.session.Uac2StreamConfigurator.AC_FUNNEL_CONTENTION_MARGIN_MS
    }

    /** Occupies the AC thread via [AcControlThread.acDispatcher] for [holdMs], simulating
     *  a co-queued `dispatchHvcSetCurLocked` HVC bracket ahead of a pre-open op. */
    private fun CoroutineScope.occupyWithHvcBracket(
        funnel: AcControlThread,
        holdMs: Long,
        started: CountDownLatch,
    ): Deferred<Boolean> = async(Dispatchers.IO) {
        withContext(funnel.acDispatcher) {
            started.countDown()
            Thread.sleep(holdMs)
            true
        }
    }

    @Test
    fun `G2 selector funnel timeout absorbs one co-queued HVC bracket — no onUnavailable`() = runBlocking {
        val funnel = AcControlThread()
        try {
            // Selector site formula: 1000ms × selectorCount + margin. selectorCount=2 here.
            val selectorTimeoutMs = 1000L * 2 + G2_CONTENTION_MARGIN_MS
            val hvcStarted = CountDownLatch(1)
            val hvcJob = occupyWithHvcBracket(funnel, holdMs = 600L, started = hvcStarted)
            hvcStarted.await()

            val unavailableCalled = AtomicBoolean(false)
            val ran = AtomicBoolean(false)
            val result = funnel.runOnAc(
                timeoutMs = selectorTimeoutMs,
                onUnavailable = { unavailableCalled.set(true); false },
            ) { ran.set(true); true }
            hvcJob.await()

            assertTrue("selector op must complete, never fall to onUnavailable under one bounded bracket", ran.get())
            assertFalse("no spurious onUnavailable under bounded contention", unavailableCalled.get())
            assertTrue(result)
        } finally {
            funnel.shutdown()
        }
    }

    @Test
    fun `G2 SET_CUR funnel timeout absorbs one co-queued HVC bracket — no onUnavailable`() = runBlocking {
        val funnel = AcControlThread()
        try {
            // SET_CUR site formula: 1000ms + margin.
            val setCurTimeoutMs = 1000L + G2_CONTENTION_MARGIN_MS
            val hvcStarted = CountDownLatch(1)
            val hvcJob = occupyWithHvcBracket(funnel, holdMs = 600L, started = hvcStarted)
            hvcStarted.await()

            val unavailableCalled = AtomicBoolean(false)
            val result = funnel.runOnAc(
                timeoutMs = setCurTimeoutMs,
                onUnavailable = { unavailableCalled.set(true); -1 },
            ) { 0 }
            hvcJob.await()

            assertFalse("no spurious onUnavailable under bounded contention", unavailableCalled.get())
            assertEquals(0, result)
        } finally {
            funnel.shutdown()
        }
    }

    @Test
    fun `G3 provisional-probe budget absorbs prior selector+SET_CUR stack plus HVC bracket — no onUnavailable`() = runBlocking {
        // Behavioral proof of the FIFTH-site (provisional SET_CUR probe) device-aware budget
        // (Logis gate-close [P0]). Unlike the four post-join sites (≤1 HVC bracket), the probe
        // runs pre-join and can co-queue behind a PRIOR session's pre-open stack. Worst real
        // footprint ahead of it: prior selector (~1000, N=1) + prior SET_CUR (~1000) + one HVC
        // bracket (~600) ≈ 2600ms — which EXCEEDS the old G2 budget (1000+900=1900), so this
        // scenario genuinely exercises contention the pre-G3 sizing could not survive.
        val funnel = AcControlThread()
        try {
            // Fifth-site formula for N=1: own SET_CUR + worst prior selector + worst prior SET_CUR + margin.
            val probeBudgetMs = 1000L + 1000L * 1 + 1000L + G2_CONTENTION_MARGIN_MS  // 3900
            val priorStarted = CountDownLatch(1)
            val priorStack = occupyWithHvcBracket(funnel, holdMs = 2600L, started = priorStarted)
            priorStarted.await()

            val unavailableCalled = AtomicBoolean(false)
            val ran = AtomicBoolean(false)
            val result = funnel.runOnAc(
                timeoutMs = probeBudgetMs,
                onUnavailable = { unavailableCalled.set(true); -1 },
            ) { ran.set(true); 0 }
            priorStack.await()

            assertTrue("probe must complete under the worst prior selector+SET_CUR+HVC stack", ran.get())
            assertFalse(
                "no spurious probe timeout → no silent BASELINE reclassify → no wrong-rate playback",
                unavailableCalled.get(),
            )
            assertEquals(0, result)
        } finally {
            funnel.shutdown()
        }
    }

    @Test
    fun `G2 clock-readback funnel timeout absorbs one co-queued HVC bracket — no onUnavailable`() = runBlocking {
        val funnel = AcControlThread()
        try {
            // Clock readback site formula: 250ms + margin (was zero-slack pre-G2 —
            // the quiet-garble path §20 flags: a spurious timeout here silently skips
            // Gate B rate-verification).
            val readbackTimeoutMs = 250L + G2_CONTENTION_MARGIN_MS
            val hvcStarted = CountDownLatch(1)
            val hvcJob = occupyWithHvcBracket(funnel, holdMs = 600L, started = hvcStarted)
            hvcStarted.await()

            val unavailableCalled = AtomicBoolean(false)
            val result: Int? = funnel.runOnAc(
                timeoutMs = readbackTimeoutMs,
                onUnavailable = { unavailableCalled.set(true); null },
            ) { 96000 }
            hvcJob.await()

            assertFalse("no spurious onUnavailable under bounded contention", unavailableCalled.get())
            assertEquals(96000, result)
        } finally {
            funnel.shutdown()
        }
    }

    @Test
    fun `G2 clock-valid poll funnel timeout absorbs one co-queued HVC bracket — no onUnavailable`() = runBlocking {
        val funnel = AcControlThread()
        try {
            // Poll site formula: CLOCK_VALID_POLL_BUDGET_MS(500) + 250ms transfer margin +
            // contention margin. Per §20, the poll is NOT exempt — an independent HVC
            // resync can arrive at the poll's own submission moment.
            val pollTimeoutMs = 500L + 250L + G2_CONTENTION_MARGIN_MS
            val hvcStarted = CountDownLatch(1)
            val hvcJob = occupyWithHvcBracket(funnel, holdMs = 600L, started = hvcStarted)
            hvcStarted.await()

            val unavailableCalled = AtomicBoolean(false)
            val result = funnel.runOnAc(
                timeoutMs = pollTimeoutMs,
                onUnavailable = { unavailableCalled.set(true); "UNSUPPORTED" },
            ) { "VALID" }
            hvcJob.await()

            assertFalse("no spurious onUnavailable under bounded contention", unavailableCalled.get())
            assertEquals("VALID", result)
        } finally {
            funnel.shutdown()
        }
    }

    @Test
    fun `G2 genuine device-reject returns fast — never waits out the enlarged budget`() {
        // A completed block (real device NAK/STALL, not funnel contention) must return
        // immediately — the enlarged G2 timeout only matters for the queue-wait case.
        val funnel = AcControlThread()
        try {
            val start = System.currentTimeMillis()
            val unavailableCalled = AtomicBoolean(false)
            val result = funnel.runOnAc(
                timeoutMs = 1000L + G2_CONTENTION_MARGIN_MS,
                onUnavailable = { unavailableCalled.set(true); -1 },
            ) { -1 } // genuine rejection: block completes fast with a negative rc
            val elapsedMs = System.currentTimeMillis() - start

            assertEquals(-1, result)
            assertFalse("a completed (even failing) block must never invoke onUnavailable", unavailableCalled.get())
            assertTrue("genuine reject must return fast, not after the enlarged budget", elapsedMs < 500L)
        } finally {
            funnel.shutdown()
        }
    }
}
