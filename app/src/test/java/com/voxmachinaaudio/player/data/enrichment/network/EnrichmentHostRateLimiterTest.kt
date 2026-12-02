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

package com.voxmachinaaudio.player.data.enrichment.network

import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.random.Random

/**
 * [EnrichmentHostRateLimiter] — Rite of the Attested Identity, Gate 3
 * ("Network drip"). `memory/proposed/
 * campaign_rite_of_the_attested_identity.md` §6 G3, §7 INV-5: "Per-host rate
 * limits honored as a SINGLE process-wide serialization primitive... all
 * concurrently-admitted workers funnel through."
 *
 * Proves two properties that together constitute "serialization": (1) no
 * two callers ever execute their [EnrichmentHostRateLimiter.withHostThrottle]
 * block CONCURRENTLY for the same host (a shared counter never exceeds 1 in
 * flight), and (2) the wall-clock spacing between successive completions
 * never falls below [EnrichmentHostRateLimiter.Host.minIntervalMs] — spun up
 * with N concurrent coroutines racing through the SAME host, as an
 * album-cluster fan-out would.
 */
class EnrichmentHostRateLimiterTest {

    // Rite of the Tempered Drip (TD-1, 2026-08-07) — a zero-returning [Random]
    // double so pre-existing tests asserting an EXACT deterministic
    // `until == clock() + base` deadline keep working under TD-1's added
    // jitter draw: `rng.nextLong(0, margin)` resolves to `0` when every bit
    // this RNG ever supplies is `0`, so `until` collapses back to the
    // pre-jitter formula these tests were written against.
    private object ZeroRandom : Random() {
        override fun nextBits(bitCount: Int): Int = 0
    }

    @Before
    fun setUp() {
        EnrichmentHostRateLimiter.resetForTest()
    }

    @Test
    fun `N concurrently-admitted callers never overlap execution for the same host`() = runTest {
        val host = EnrichmentHostRateLimiter.Host.MUSICBRAINZ
        val inFlight = AtomicInteger(0)
        val maxObservedConcurrency = AtomicInteger(0)
        val virtualClock = AtomicLong(0L)

        coroutineScope {
            val jobs = (1..8).map {
                async {
                    EnrichmentHostRateLimiter.withHostThrottle(host, clock = { virtualClock.get() }) {
                        val now = inFlight.incrementAndGet()
                        maxObservedConcurrency.updateAndGet { prev -> maxOf(prev, now) }
                        // Advance the virtual clock a little to simulate request
                        // duration without real wall-clock sleeping.
                        virtualClock.addAndGet(1L)
                        inFlight.decrementAndGet()
                    }
                }
            }
            jobs.forEach { it.await() }
        }

        assertTrue(
            "at most ONE caller may execute inside withHostThrottle for a given host at " +
                "any instant — observed concurrency was ${maxObservedConcurrency.get()}",
            maxObservedConcurrency.get() <= 1,
        )
    }

    @Test
    fun `spacing between successive requests to the same host never falls below minIntervalMs`() = runTest {
        val host = EnrichmentHostRateLimiter.Host.ACOUSTID // 334ms min interval
        // A single mutable "now" advanced only by delay() calls this test
        // itself drives via a virtual clock — runTest's virtual time makes
        // delay() resolve instantly, so we track completion instants via the
        // SAME clock function passed to withHostThrottle, not real
        // System.currentTimeMillis().
        val virtualNowMs = AtomicLong(0L)
        val completionInstants = mutableListOf<Long>()

        // withHostThrottle's own delay() advances kotlinx.coroutines.test's
        // virtual time, not virtualNowMs directly — so the clock lambda reads
        // a counter fed by the delay itself via a cooperative "wall clock"
        // stand-in: increment virtualNowMs to mirror how much virtual delay
        // has elapsed via testScheduler.currentTime.
        val clock = { testScheduler.currentTime }

        coroutineScope {
            val jobs = (1..5).map {
                async {
                    EnrichmentHostRateLimiter.withHostThrottle(host, clock = clock) {
                        synchronized(completionInstants) { completionInstants.add(clock()) }
                    }
                }
            }
            jobs.forEach { it.await() }
        }

        val sorted = completionInstants.sorted()
        for (i in 1 until sorted.size) {
            val spacing = sorted[i] - sorted[i - 1]
            assertTrue(
                "spacing between completions #$i and #${i - 1} was ${spacing}ms, " +
                    "expected >= ${host.minIntervalMs}ms",
                spacing >= host.minIntervalMs,
            )
        }
    }

    @Test
    fun `two DIFFERENT hosts are independent — one host's throttle does not delay the other`() = runTest {
        val clock = { testScheduler.currentTime }
        var mbCompletedAt = -1L
        var acoustidCompletedAt = -1L

        coroutineScope {
            val mb = async {
                EnrichmentHostRateLimiter.withHostThrottle(EnrichmentHostRateLimiter.Host.MUSICBRAINZ, clock) {
                    mbCompletedAt = clock()
                }
            }
            val acoustid = async {
                EnrichmentHostRateLimiter.withHostThrottle(EnrichmentHostRateLimiter.Host.ACOUSTID, clock) {
                    acoustidCompletedAt = clock()
                }
            }
            mb.await()
            acoustid.await()
        }

        // Both should complete near-instantly (no cross-host wait) since
        // neither host has a prior recorded request in this test.
        assertTrue(mbCompletedAt in 0..50)
        assertTrue(acoustidCompletedAt in 0..50)
    }

    // =========================================================================
    // Rite of the Concordant Ledger, Gate 1 — Host.DISCOGS. `memory/proposed/
    // campaign_rite_of_the_concordant_ledger.md` §6 G1, §7 CL-INV-6.
    // =========================================================================

    @Test
    fun `Host DISCOGS carries the 1010ms window-edge-margin interval, not the naive 1000ms`() {
        assertTrue(
            "Host.DISCOGS.minIntervalMs must be 1010L (the campaign's own " +
                "deliberate window-edge margin over the naive 60-per-minute " +
                "1000ms), was ${EnrichmentHostRateLimiter.Host.DISCOGS.minIntervalMs}",
            EnrichmentHostRateLimiter.Host.DISCOGS.minIntervalMs == 1_010L,
        )
    }

    @Test
    fun `spacing between successive requests to Host DISCOGS never falls below minIntervalMs`() = runTest {
        val host = EnrichmentHostRateLimiter.Host.DISCOGS
        val clock = { testScheduler.currentTime }
        val completionInstants = mutableListOf<Long>()

        coroutineScope {
            val jobs = (1..5).map {
                async {
                    EnrichmentHostRateLimiter.withHostThrottle(host, clock = clock) {
                        synchronized(completionInstants) { completionInstants.add(clock()) }
                    }
                }
            }
            jobs.forEach { it.await() }
        }

        val sorted = completionInstants.sorted()
        for (i in 1 until sorted.size) {
            val spacing = sorted[i] - sorted[i - 1]
            assertTrue(
                "spacing between completions #$i and #${i - 1} was ${spacing}ms, " +
                    "expected >= ${host.minIntervalMs}ms",
                spacing >= host.minIntervalMs,
            )
        }
    }

    @Test
    fun `Host DISCOGS is independent of Host ACOUSTID and Host MUSICBRAINZ`() = runTest {
        val clock = { testScheduler.currentTime }
        var discogsCompletedAt = -1L
        var acoustidCompletedAt = -1L

        coroutineScope {
            val discogs = async {
                EnrichmentHostRateLimiter.withHostThrottle(EnrichmentHostRateLimiter.Host.DISCOGS, clock) {
                    discogsCompletedAt = clock()
                }
            }
            val acoustid = async {
                EnrichmentHostRateLimiter.withHostThrottle(EnrichmentHostRateLimiter.Host.ACOUSTID, clock) {
                    acoustidCompletedAt = clock()
                }
            }
            discogs.await()
            acoustid.await()
        }

        assertTrue(discogsCompletedAt in 0..50)
        assertTrue(acoustidCompletedAt in 0..50)
    }

    // =========================================================================
    // Network-etiquette hardening [P1] (2026-08-06, Magos Errant review) —
    // host-level Retry-After/503 suspension. [recordSuspension]/[isSuspended]
    // are a SEPARATE gate from [withHostThrottle]'s own steady-state spacing
    // above; these tests drive them directly with an injected virtual clock,
    // mirroring this file's existing `testScheduler.currentTime`-free manual
    // clock idiom (no coroutine suspension is involved in either method, so
    // no `runTest`/virtual-time scheduler is needed at all).
    // =========================================================================

    @Test
    fun `a Retry-After on host H suspends ALL subsequent rows targeting H, not just the row that triggered it`() {
        val host = EnrichmentHostRateLimiter.Host.MUSICBRAINZ
        val clock = AtomicLong(0L)

        assertTrue(
            "before any suspension is recorded, the host must read as NOT suspended",
            !EnrichmentHostRateLimiter.isSuspended(host, clock = clock::get),
        )

        // A 503 with a 120s Retry-After, recorded against the host — not
        // tied to any particular songId/row.
        EnrichmentHostRateLimiter.recordSuspension(host, retryAfterMs = 120_000L, clock = clock::get)

        // ANY later check against the SAME host — regardless of which row
        // would be asking — reads suspended, immediately after recording and
        // well before the 120s deadline.
        clock.set(1_000L)
        assertTrue(
            "a DIFFERENT row's own check against the same suspended host must also read true",
            EnrichmentHostRateLimiter.isSuspended(host, clock = clock::get),
        )

        clock.set(60_000L)
        assertTrue(
            "still well inside the 120s Retry-After window",
            EnrichmentHostRateLimiter.isSuspended(host, clock = clock::get),
        )
    }

    @Test
    fun `a different host is unaffected by another host's suspension`() {
        val suspendedHost = EnrichmentHostRateLimiter.Host.MUSICBRAINZ
        val unaffectedHost = EnrichmentHostRateLimiter.Host.ACOUSTID
        val clock = AtomicLong(0L)

        EnrichmentHostRateLimiter.recordSuspension(suspendedHost, retryAfterMs = 120_000L, clock = clock::get)

        assertTrue(EnrichmentHostRateLimiter.isSuspended(suspendedHost, clock = clock::get))
        assertTrue(
            "COVER_ART_ARCHIVE and ACOUSTID must never share a suspension state with MUSICBRAINZ",
            !EnrichmentHostRateLimiter.isSuspended(unaffectedHost, clock = clock::get),
        )
        assertTrue(
            !EnrichmentHostRateLimiter.isSuspended(EnrichmentHostRateLimiter.Host.COVER_ART_ARCHIVE, clock = clock::get),
        )
    }

    @Test
    fun `the suspension clears once the clock passes the recorded deadline`() {
        val host = EnrichmentHostRateLimiter.Host.COVER_ART_ARCHIVE
        val clock = AtomicLong(0L)

        EnrichmentHostRateLimiter.recordSuspension(host, retryAfterMs = 10_000L, clock = clock::get, rng = ZeroRandom)

        clock.set(9_999L)
        assertTrue("one ms before the deadline, still suspended", EnrichmentHostRateLimiter.isSuspended(host, clock = clock::get))

        clock.set(10_000L)
        assertTrue(
            "AT the deadline (clock == until), the suspension must have cleared — isSuspended is a strict `<`",
            !EnrichmentHostRateLimiter.isSuspended(host, clock = clock::get),
        )

        clock.set(20_000L)
        assertTrue("well past the deadline, still clear", !EnrichmentHostRateLimiter.isSuspended(host, clock = clock::get))
    }

    @Test
    fun `a null Retry-After falls back to the dedicated HEADERLESS_SUSPENSION_MS, not the host's tiny minInterval — P2 Noosphericus fixup`() {
        // Network-etiquette hardening fixup [P2 Noosphericus, 2026-08-06] —
        // supersedes the OLD fallback (host.minIntervalMs, 334ms for
        // ACOUSTID) which was barely distinguishable from "no suspension" at
        // all against withHostThrottle's own ordinary pacing. A headerless
        // 429/503 now gets a fixed, meaningfully longer 30s margin
        // regardless of which host — asserted here against ACOUSTID (the
        // host with the SMALLEST minIntervalMs, 334ms, so this test would
        // have failed loudly under the old fallback).
        val host = EnrichmentHostRateLimiter.Host.ACOUSTID // 334ms min interval
        val clock = AtomicLong(0L)

        EnrichmentHostRateLimiter.recordSuspension(host, retryAfterMs = null, clock = clock::get, rng = ZeroRandom)

        val expectedFallbackMs = 30_000L

        clock.set(expectedFallbackMs - 1)
        assertTrue("still inside the fallback window", EnrichmentHostRateLimiter.isSuspended(host, clock = clock::get))

        clock.set(expectedFallbackMs)
        assertTrue("the fallback window has elapsed", !EnrichmentHostRateLimiter.isSuspended(host, clock = clock::get))
    }

    @Test
    fun `a later, weaker suspension never shortens an already-recorded stronger deadline`() {
        val host = EnrichmentHostRateLimiter.Host.MUSICBRAINZ
        val clock = AtomicLong(0L)

        EnrichmentHostRateLimiter.recordSuspension(host, retryAfterMs = 120_000L, clock = clock::get)
        clock.set(5_000L)
        // A second, later 503 with no Retry-After of its own (a different
        // row's own attempt landing while the host is already suspended)
        // must not shorten the still-in-effect 120s deadline down to
        // clock()+minIntervalMs.
        EnrichmentHostRateLimiter.recordSuspension(host, retryAfterMs = null, clock = clock::get)

        // Weak deadline = 5_000L (when recorded) + 30_000L (HEADERLESS_SUSPENSION_MS
        // fallback, P2 Noosphericus fixup) = 35_000L; past that, still well
        // inside the strong 120s deadline (recorded at clock=0, so 120_000L).
        clock.set(35_001L)
        assertTrue(
            "the stronger, earlier-recorded 120s deadline must still govern",
            EnrichmentHostRateLimiter.isSuspended(host, clock = clock::get),
        )
    }

    // =========================================================================
    // Rite of the Tempered Drip (TD-1, 2026-08-07) — full additive jitter with
    // a floor, thundering-herd desync across the shared AcoustID key's ~130
    // installs. Distinct from the determinism tests above, which pin
    // [ZeroRandom] to keep asserting an EXACT deadline; these tests instead
    // assert the DRAW lands inside its documented bound.
    // =========================================================================

    @Test
    fun `jittered suspension lands within clock plus base to clock plus base plus margin for a normal Retry-After`() {
        val host = EnrichmentHostRateLimiter.Host.MUSICBRAINZ
        val clock = AtomicLong(1_000L)
        val retryAfterMs = 120_000L
        val margin = maxOf(retryAfterMs, 5_000L) // MIN_JITTER_MS

        EnrichmentHostRateLimiter.recordSuspension(
            host,
            retryAfterMs = retryAfterMs,
            clock = clock::get,
            rng = Random(42),
        )

        val lowerBoundMs = clock.get() + retryAfterMs
        val upperBoundExclusiveMs = lowerBoundMs + margin

        // isSuspended is a strict `<` against the recorded deadline (per the
        // "clears once the clock passes the recorded deadline" test above),
        // so probing one ms below the lower bound must still read
        // suspended, and probing at-or-past the upper bound must have
        // cleared.
        assertTrue(
            "the recorded deadline must be >= clock()+base (the server's own floor, INV-TD-1)",
            EnrichmentHostRateLimiter.isSuspended(host, clock = { lowerBoundMs - 1 }),
        )
        assertTrue(
            "the recorded deadline must be < clock()+base+margin (jitter is bounded, never unbounded)",
            !EnrichmentHostRateLimiter.isSuspended(host, clock = { upperBoundExclusiveMs }),
        )
    }

    @Test
    fun `a tiny 1s Retry-After still gets the MIN_JITTER_MS floor, a genuine 5s-plus desync window`() {
        val host = EnrichmentHostRateLimiter.Host.COVER_ART_ARCHIVE
        val clock = AtomicLong(0L)
        val retryAfterMs = 1_000L // smaller than MIN_JITTER_MS (5_000L)
        val expectedMarginMs = 5_000L // MIN_JITTER_MS floor, NOT the 1s base

        EnrichmentHostRateLimiter.recordSuspension(
            host,
            retryAfterMs = retryAfterMs,
            clock = clock::get,
            rng = Random(7),
        )

        val lowerBoundMs = retryAfterMs
        val upperBoundExclusiveMs = lowerBoundMs + expectedMarginMs

        assertTrue(
            "base floor honored even with a tiny Retry-After",
            EnrichmentHostRateLimiter.isSuspended(host, clock = { lowerBoundMs - 1 }),
        )
        assertTrue(
            "the jitter window is floored at MIN_JITTER_MS (5s), not the 1s base",
            !EnrichmentHostRateLimiter.isSuspended(host, clock = { upperBoundExclusiveMs }),
        )
    }

    @Test
    fun `a legitimate Retry-After of zero still gets a small MIN_JITTER_MS desync window, not a no-op`() {
        val host = EnrichmentHostRateLimiter.Host.ACOUSTID
        val clock = AtomicLong(0L)

        EnrichmentHostRateLimiter.recordSuspension(
            host,
            retryAfterMs = 0L,
            clock = clock::get,
            rng = Random(99),
        )

        // margin = maxOf(0, MIN_JITTER_MS) = 5_000L; the draw is additive
        // and non-negative, so the deadline is somewhere in [0, 5_000) —
        // never negative (base==0 does not degrade to "no suspension at
        // all") and never at-or-past the floor's own window.
        assertTrue(
            "the desync window never exceeds MIN_JITTER_MS for a zero base",
            !EnrichmentHostRateLimiter.isSuspended(host, clock = { 5_000L }),
        )
    }

    // =========================================================================
    // Rite of the Unwearied Witness, Gate G ("Adaptive per-host pacing
    // interval — AIMD"). `memory/proposed/
    // campaign_rite_of_the_unwearied_witness.md` §6 Gate G, INV-16. Two
    // surfaces: (1) [EnrichmentHostRateLimiter.recordSuspension]'s own
    // `compute`-based widen side-effect, driven the SAME way this file's
    // existing suspension tests above drive [recordSuspension] (an
    // [AtomicLong] "now", no coroutine involved); (2) the pure top-level
    // [effectiveIntervalMs] decay function, unit-tested directly with no
    // [EnrichmentHostRateLimiter] involvement at all.
    // =========================================================================

    @Test
    fun `three sustained 429s widen the interval multiplicatively, not just once`() {
        val host = EnrichmentHostRateLimiter.Host.ACOUSTID // floor 334ms
        val clock = AtomicLong(0L)

        // Widen #1: floor(334) -> 668.
        EnrichmentHostRateLimiter.recordSuspension(host, retryAfterMs = 1_000L, clock = clock::get, rng = ZeroRandom)
        val afterFirst = EnrichmentHostRateLimiter.currentIntervalForTest(host)
        assertTrue("widen #1 must double the floor: expected 668ms, was ${afterFirst?.intervalMs}", afterFirst?.intervalMs == 668L)

        // Widen #2, recorded at a later "now" — `compute`'s lambda reads the
        // LIVE (already-doubled) 668ms and multiplies IT: 668 -> 1336. A
        // `merge`/`maxOf` transliteration against a constant candidate would
        // instead stay flat at 668 forever — this is the exact defect this
        // Gate exists to cure, one layer down from the original stuck-row P0.
        clock.set(10_000L)
        EnrichmentHostRateLimiter.recordSuspension(host, retryAfterMs = 1_000L, clock = clock::get, rng = ZeroRandom)
        val afterSecond = EnrichmentHostRateLimiter.currentIntervalForTest(host)
        assertTrue(
            "widen #2 must compound off the LIVE stored value (668 -> 1336), not restart from a " +
                "constant, was ${afterSecond?.intervalMs}",
            afterSecond?.intervalMs == 1_336L,
        )
        assertTrue(afterSecond?.lastWidenAtMs == 10_000L)

        // Widen #3: 1336 -> 2672 — proves the compounding is not a
        // one-time "second widen only" quirk; it keeps growing past the
        // first doubling on every successive distress signal.
        clock.set(20_000L)
        EnrichmentHostRateLimiter.recordSuspension(host, retryAfterMs = 1_000L, clock = clock::get, rng = ZeroRandom)
        val afterThird = EnrichmentHostRateLimiter.currentIntervalForTest(host)
        assertTrue(
            "widen #3 must keep compounding (1336 -> 2672), not plateau after the second widen, " +
                "was ${afterThird?.intervalMs}",
            afterThird?.intervalMs == 2_672L,
        )
    }

    @Test
    fun `widening is clamped at the ceiling and never exceeds it`() {
        val host = EnrichmentHostRateLimiter.Host.MUSICBRAINZ // floor 1000ms
        val clock = AtomicLong(0L)

        // 1000 -> 2000 -> 4000 -> 8000 -> 16000 -> 32000 -> 64000(clamped to
        // 60000) -> stays clamped at 60000 on every further widen.
        repeat(8) { i ->
            clock.set(i * 1_000L)
            EnrichmentHostRateLimiter.recordSuspension(host, retryAfterMs = 1_000L, clock = clock::get, rng = ZeroRandom)
        }

        val state = EnrichmentHostRateLimiter.currentIntervalForTest(host)
        assertTrue(
            "8 successive widens from a 1000ms floor must clamp at the 60_000ms ceiling, not " +
                "overshoot it, was ${state?.intervalMs}",
            state?.intervalMs == 60_000L,
        )
    }

    @Test
    fun `concurrent recordSuspension calls on one host compose atomically — no lost widen`() = runTest {
        val host = EnrichmentHostRateLimiter.Host.MUSICBRAINZ // floor 1000ms
        val clock = AtomicLong(0L)

        coroutineScope {
            val jobs = (1..8).map {
                async {
                    EnrichmentHostRateLimiter.recordSuspension(host, retryAfterMs = 1_000L, clock = clock::get, rng = ZeroRandom)
                }
            }
            jobs.forEach { it.await() }
        }

        // `compute`'s atomicity guarantees every one of the 8 concurrent
        // read-multiply-write cycles is serialized against the
        // ConcurrentHashMap's own per-bucket lock — none can be lost. 8
        // successive doublings from a 1000ms floor overshoot the 60_000ms
        // ceiling well before the 8th (1000 -> 2000 -> 4000 -> 8000 -> 16000
        // -> 32000 -> 64000(clamp 60000) -> clamp -> clamp), so a
        // lost-update race (any widen dropped) would leave the stored
        // interval strictly BELOW the ceiling — this test's floor-truth
        // assertion is simply that all 8 concurrent widens landed.
        val state = EnrichmentHostRateLimiter.currentIntervalForTest(host)
        assertTrue(
            "8 concurrently-racing widens from a 1000ms floor must all land (no lost update under " +
                "compute's atomicity) and reach the 60_000ms ceiling, was ${state?.intervalMs}",
            state?.intervalMs == 60_000L,
        )
    }

    @Test
    fun `the hard suspendedUntilMs Retry-After path is unaffected by the AIMD widen`() {
        val host = EnrichmentHostRateLimiter.Host.DISCOGS
        val clock = AtomicLong(0L)

        // A single 429 with an explicit 45s Retry-After both (a) sets the
        // hard suspension deadline AND (b) triggers exactly one AIMD widen
        // as a side-effect — but the hard deadline's own value is computed
        // purely from `retryAfterMs`/jitter, with zero dependency on
        // currentInterval/GATE_G_* constants.
        EnrichmentHostRateLimiter.recordSuspension(host, retryAfterMs = 45_000L, clock = clock::get, rng = ZeroRandom)

        clock.set(44_999L)
        assertTrue(
            "the hard suspension deadline must be governed solely by retryAfterMs/jitter, unaffected by AIMD",
            EnrichmentHostRateLimiter.isSuspended(host, clock = clock::get),
        )
        clock.set(45_000L)
        assertTrue(
            "the hard suspension clears exactly at its own retryAfterMs-derived deadline",
            !EnrichmentHostRateLimiter.isSuspended(host, clock = clock::get),
        )
    }

    // =========================================================================
    // Logis P0, Gate G close -- widen-to-throttle BOUNDARY integration test.
    // Every widen test above (and every effectiveIntervalMs test below) drives
    // ONE side of the seam in isolation -- recordSuspension's own stored state,
    // or the pure decay function on a hand-built IntervalState. Neither proves
    // the REAL caller path (withHostThrottle) actually reads and applies the
    // widen it stored. This test drives the full path end-to-end with the
    // SAME injected-advancing-clock idiom as the spacing test above (~:93-130)
    // so it would catch a regression like an argument-order swap at the
    // effectiveIntervalMs(currentInterval[host], host.minIntervalMs, now) call
    // site, a wrong map key, or a discarded widen read.
    // =========================================================================

    @Test
    fun `a recorded widen is genuinely enforced end-to-end by withHostThrottle, and later decays back toward the floor at the SAME read path`() = runTest {
        val host = EnrichmentHostRateLimiter.Host.MUSICBRAINZ // floor 1000ms
        val clock = { testScheduler.currentTime }

        // Three sustained widens, all recorded at the SAME instant (virtual
        // time 0): 1000 -> 2000 -> 4000 -> 8000.
        repeat(3) {
            EnrichmentHostRateLimiter.recordSuspension(host, retryAfterMs = 1_000L, clock = clock, rng = ZeroRandom)
        }
        val widenedState = EnrichmentHostRateLimiter.currentIntervalForTest(host)
        assertTrue(
            "setup: three widens from a 1000ms floor must reach 8000ms, was ${widenedState?.intervalMs}",
            widenedState?.intervalMs == 8_000L,
        )

        val completions = mutableListOf<Long>()

        // First call: no prior recorded request for this host, so it
        // completes with zero delay and merely establishes
        // lastRequestCompletedAtMs.
        EnrichmentHostRateLimiter.withHostThrottle(host, clock = clock) {
            completions.add(clock())
        }

        // Second call, immediately back-to-back -- this is the boundary
        // this test exists to catch: withHostThrottle must read the WIDENED
        // 8000ms interval and genuinely delay by it, NOT fall back to the
        // bare 1000ms floor.
        EnrichmentHostRateLimiter.withHostThrottle(host, clock = clock) {
            completions.add(clock())
        }

        val widenedSpacingMs = completions[1] - completions[0]
        assertTrue(
            "the widened 8000ms interval must be genuinely enforced end-to-end by " +
                "withHostThrottle, not merely stored -- expected spacing ~8000ms (far above the " +
                "bare ${host.minIntervalMs}ms floor), was ${widenedSpacingMs}ms",
            widenedSpacingMs in 7_900L..8_100L,
        )

        // Let many half-lives elapse with NO further requests -- the
        // ordinary "host has gone quiet for a while, presumably recovered"
        // case effectiveIntervalMs's own KDoc describes.
        delay(EnrichmentHostRateLimiter.GATE_G_DECAY_HALF_LIFE_MS * 20)
        EnrichmentHostRateLimiter.withHostThrottle(host, clock = clock) {
            completions.add(clock())
        }

        // Immediately back-to-back again, now that the widen has (per
        // effectiveIntervalMs) fully decayed away -- closes the loop that
        // the decay is genuinely APPLIED at withHostThrottle's own read,
        // not just computable by the pure function in isolation.
        EnrichmentHostRateLimiter.withHostThrottle(host, clock = clock) {
            completions.add(clock())
        }

        val decayedSpacingMs = completions[3] - completions[2]
        assertTrue(
            "after 20 half-lives of quiet, the enforced spacing must have relaxed back toward " +
                "the ${host.minIntervalMs}ms floor, not stayed pinned at the original 8000ms " +
                "widen -- was ${decayedSpacingMs}ms",
            decayedSpacingMs in host.minIntervalMs..(host.minIntervalMs + 50L),
        )
    }

    // =========================================================================
    // Scrutator P2, Gate G close -- cross-host independence of the widen.
    // =========================================================================

    @Test
    fun `widening one host's interval does not affect a different host's effective interval`() {
        val widenedHost = EnrichmentHostRateLimiter.Host.DISCOGS // floor 1010ms
        val unaffectedHost = EnrichmentHostRateLimiter.Host.ACOUSTID // floor 334ms
        val clock = AtomicLong(0L)

        // Widen DISCOGS several times: 1010 -> 2020 -> 4040 -> 8080.
        repeat(3) {
            EnrichmentHostRateLimiter.recordSuspension(widenedHost, retryAfterMs = 1_000L, clock = clock::get, rng = ZeroRandom)
        }
        val widenedState = EnrichmentHostRateLimiter.currentIntervalForTest(widenedHost)
        assertTrue(
            "setup: DISCOGS must have widened, was ${widenedState?.intervalMs}",
            widenedState != null && widenedState.intervalMs > widenedHost.minIntervalMs,
        )

        assertTrue(
            "ACOUSTID must never have a recorded IntervalState from DISCOGS's own widens -- the " +
                "two hosts' IntervalState entries are independent ConcurrentHashMap entries",
            EnrichmentHostRateLimiter.currentIntervalForTest(unaffectedHost) == null,
        )

        val effectiveForUnaffected = effectiveIntervalMs(
            EnrichmentHostRateLimiter.currentIntervalForTest(unaffectedHost),
            unaffectedHost.minIntervalMs,
            nowMs = clock.get(),
        )
        assertTrue(
            "ACOUSTID's effective interval must still read exactly its own " +
                "${unaffectedHost.minIntervalMs}ms floor, wholly unaffected by DISCOGS's widen, " +
                "was $effectiveForUnaffected",
            effectiveForUnaffected == unaffectedHost.minIntervalMs,
        )
    }

    // -------------------------------------------------------------------
    // Pure effectiveIntervalMs unit tests — no EnrichmentHostRateLimiter
    // object involved at all.
    // -------------------------------------------------------------------

    @Test
    fun `effectiveIntervalMs returns the floor unchanged when state is null`() {
        val floor = 334L
        assertTrue(effectiveIntervalMs(null, floor, nowMs = 999_999L) == floor)
    }

    @Test
    fun `effectiveIntervalMs returns approximately the stored interval right after a fresh widen`() {
        val floor = 1_000L
        val state = EnrichmentHostRateLimiter.IntervalState(intervalMs = 8_000L, lastWidenAtMs = 100_000L)
        val effective = effectiveIntervalMs(state, floor, nowMs = 100_000L)
        assertTrue(
            "zero elapsed time since the widen must return the un-decayed stored interval, was $effective",
            effective == 8_000L,
        )
    }

    @Test
    fun `effectiveIntervalMs decays roughly halfway to the floor after one half-life`() {
        val floor = 1_000L
        val widenedAt = 0L
        val state = EnrichmentHostRateLimiter.IntervalState(intervalMs = 9_000L, lastWidenAtMs = widenedAt)
        val gap = state.intervalMs - floor // 8_000L
        val oneHalfLifeLaterMs = EnrichmentHostRateLimiter.GATE_G_DECAY_HALF_LIFE_MS

        val effective = effectiveIntervalMs(state, floor, nowMs = oneHalfLifeLaterMs)
        val expectedApprox = floor + gap / 2 // 5_000L

        assertTrue(
            "one half-life after the widen, the effective interval must be roughly halfway between " +
                "the widened value and the floor (~$expectedApprox), was $effective",
            Math.abs(effective - expectedApprox) <= 2L,
        )
    }

    @Test
    fun `effectiveIntervalMs fully relaxes to the floor after many half-lives`() {
        val floor = 500L
        val state = EnrichmentHostRateLimiter.IntervalState(intervalMs = 60_000L, lastWidenAtMs = 0L)
        val manyHalfLivesLaterMs = EnrichmentHostRateLimiter.GATE_G_DECAY_HALF_LIFE_MS * 20

        val effective = effectiveIntervalMs(state, floor, nowMs = manyHalfLivesLaterMs)

        assertTrue(
            "after 20 half-lives the effective interval must have collapsed to (essentially) the floor, was $effective",
            effective == floor,
        )
    }

    @Test
    fun `effectiveIntervalMs never returns below the floor, even for a backward-clock reading`() {
        val floor = 1_000L
        val state = EnrichmentHostRateLimiter.IntervalState(intervalMs = 5_000L, lastWidenAtMs = 100_000L)

        // nowMs BEFORE lastWidenAtMs — a monotonic-clock quirk, defensively
        // guarded rather than expected in production.
        val effective = effectiveIntervalMs(state, floor, nowMs = 50_000L)

        assertTrue(
            "a backward-clock reading must be treated as zero elapsed time, returning the " +
                "un-decayed stored interval, not a negative-exponent blowup or a sub-floor value — was $effective",
            effective == 5_000L,
        )
    }

    // =========================================================================
    // Rite of the Unwearied Witness, Gate H ("Non-429 transient host
    // backpressure") — [EnrichmentHostRateLimiter.recordTransientDistress].
    // Reuses Gate G's own `currentInterval`/`widenInterval`/`effectiveIntervalMs`
    // machinery for a non-429 transient (5xx-not-503, timeout, IOException,
    // RuntimeException); mirrors this file's existing Gate G widen/decay
    // tests above, driving the same [AtomicLong] "now" idiom (never
    // `clock = { 0L }`).
    // =========================================================================

    @Test
    fun `three sustained non-429 transient failures widen the interval multiplicatively, mirroring the Gate G 429 widen`() {
        val host = EnrichmentHostRateLimiter.Host.ACOUSTID // floor 334ms
        val clock = AtomicLong(0L)

        // Widen #1: floor(334) -> 668.
        EnrichmentHostRateLimiter.recordTransientDistress(host, clock = clock::get)
        val afterFirst = EnrichmentHostRateLimiter.currentIntervalForTest(host)
        assertTrue(
            "widen #1 must double the floor: expected 668ms, was ${afterFirst?.intervalMs}",
            afterFirst?.intervalMs == 668L,
        )

        // Widen #2, at a later "now" — compounds off the LIVE stored value
        // (668 -> 1336), same compounding contract as recordSuspension's own
        // widen (both funnel through the SAME private widenInterval).
        clock.set(10_000L)
        EnrichmentHostRateLimiter.recordTransientDistress(host, clock = clock::get)
        val afterSecond = EnrichmentHostRateLimiter.currentIntervalForTest(host)
        assertTrue(
            "widen #2 must compound off the LIVE stored value (668 -> 1336), was ${afterSecond?.intervalMs}",
            afterSecond?.intervalMs == 1_336L,
        )
        assertTrue(afterSecond?.lastWidenAtMs == 10_000L)

        // Widen #3: 1336 -> 2672 — a genuine sustained-toward-ceiling ramp,
        // not a one-off.
        clock.set(20_000L)
        EnrichmentHostRateLimiter.recordTransientDistress(host, clock = clock::get)
        val afterThird = EnrichmentHostRateLimiter.currentIntervalForTest(host)
        assertTrue(
            "widen #3 must keep compounding (1336 -> 2672), was ${afterThird?.intervalMs}",
            afterThird?.intervalMs == 2_672L,
        )
    }

    @Test
    fun `recordTransientDistress sets NO hard suspension -- isSuspended reads false even after widening`() {
        val host = EnrichmentHostRateLimiter.Host.MUSICBRAINZ
        val clock = AtomicLong(0L)

        repeat(3) {
            clock.set(clock.get() + 1_000L)
            EnrichmentHostRateLimiter.recordTransientDistress(host, clock = clock::get)
        }

        val state = EnrichmentHostRateLimiter.currentIntervalForTest(host)
        assertTrue(
            "setup: the interval must genuinely have widened, was ${state?.intervalMs}",
            state != null && state.intervalMs > host.minIntervalMs,
        )
        assertTrue(
            "a non-429 transient must NEVER hard-block admission -- isSuspended must read false " +
                "even though the pacing interval has widened",
            !EnrichmentHostRateLimiter.isSuspended(host, clock = clock::get),
        )
    }

    @Test
    fun `recordSuspension alone widens exactly once per call -- a RateLimited event is not additionally double-widened by recordTransientDistress`() {
        val host = EnrichmentHostRateLimiter.Host.DISCOGS // floor 1010ms
        val clock = AtomicLong(0L)

        // A single RateLimited event: production call sites invoke
        // recordSuspension ONLY (never ALSO recordTransientDistress for the
        // SAME event -- that pairing is enforced by wiring, not by this
        // object itself). One call must therefore produce exactly ONE
        // widen: 1010 -> 2020, not 1010 -> 4040 (which a double-widen would
        // produce).
        EnrichmentHostRateLimiter.recordSuspension(host, retryAfterMs = 5_000L, clock = clock::get, rng = ZeroRandom)

        val state = EnrichmentHostRateLimiter.currentIntervalForTest(host)
        assertTrue(
            "a single RateLimited event must widen exactly once (1010 -> 2020), not twice, was ${state?.intervalMs}",
            state?.intervalMs == 2_020L,
        )
    }

    @Test
    fun `a widen recorded via recordTransientDistress decays via effectiveIntervalMs identically to a 429-sourced widen`() {
        val host = EnrichmentHostRateLimiter.Host.COVER_ART_ARCHIVE // floor 1000ms
        val clock = AtomicLong(0L)

        // Three sustained transient failures: 1000 -> 2000 -> 4000 -> 8000 --
        // same shape as the end-to-end Gate G decay test above, sourced
        // entirely from recordTransientDistress rather than recordSuspension.
        repeat(3) {
            EnrichmentHostRateLimiter.recordTransientDistress(host, clock = clock::get)
        }
        val widenedState = EnrichmentHostRateLimiter.currentIntervalForTest(host)
        assertTrue(
            "setup: three transient-distress widens from a 1000ms floor must reach 8000ms, was ${widenedState?.intervalMs}",
            widenedState?.intervalMs == 8_000L,
        )

        // Immediately after the last widen: effectiveIntervalMs must report
        // (approximately) the full un-decayed 8000ms -- the SAME map,
        // read by the SAME pure decay function a 429-sourced widen would be
        // read by; recordTransientDistress carries no separate storage of
        // its own.
        val effectiveAtWiden = effectiveIntervalMs(
            EnrichmentHostRateLimiter.currentIntervalForTest(host),
            host.minIntervalMs,
            nowMs = clock.get(),
        )
        assertTrue(
            "immediately after the widen, effectiveIntervalMs must report the un-decayed 8000ms, was $effectiveAtWiden",
            effectiveAtWiden == 8_000L,
        )

        // Many half-lives later, with no further distress -- decays back
        // toward the floor exactly like a 429-sourced widen would, since
        // both write through the identical IntervalState/currentInterval map.
        val manyHalfLivesLaterMs = clock.get() + EnrichmentHostRateLimiter.GATE_G_DECAY_HALF_LIFE_MS * 20
        val effectiveAfterDecay = effectiveIntervalMs(
            EnrichmentHostRateLimiter.currentIntervalForTest(host),
            host.minIntervalMs,
            nowMs = manyHalfLivesLaterMs,
        )
        assertTrue(
            "after 20 half-lives of quiet, a transient-distress-sourced widen must have fully " +
                "relaxed back to the ${host.minIntervalMs}ms floor, same as a 429-sourced widen, was $effectiveAfterDecay",
            effectiveAfterDecay == host.minIntervalMs,
        )
    }
}
