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

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Direct unit coverage for the shared [sendCounted] helper — Rite of the
 * Cleared Dockets, G1, F5. This is the ONE place the count-and-accumulate
 * send loop lives now (previously copy-pasted at [SsdpClient.sendMSearch],
 * [com.voxmachinaaudio.player.network.plex.GdmClient.sendMSearch], and
 * [com.voxmachinaaudio.player.network.jellyfin.JellyfinDiscoveryProbe.probe]'s
 * own send loop) — exercised here against a bare counting/failing lambda,
 * not a real socket. Every test's TA2 speaks in terms of what a listener's
 * SSDP/GDM/Jellyfin discovery search experiences, since this helper is the
 * shared engine behind all three lanes' probe bursts.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class CountedSendTest {

    /**
     * TA1 (what tested): Calls [sendCounted] with `attempts = 3` and a lambda
     *   that never throws; asserts `sent == 3`, the lambda ran exactly 3
     *   times, and `lastFailure` is `null`.
     *
     * TA2 (user-observable): An ordinary, unremarkable discovery search on a
     *   healthy LAN sends every probe copy it means to and never logs a
     *   phantom send failure.
     *
     * TA3 (semantics): Preserves [sendCounted]'s own KDoc "Failure handling"
     *   contract — the success path leaves no failure residue.
     */
    @Test
    fun `every attempt succeeds -- sent equals attempts, no failure recorded`() = runTest {
        var calls = 0
        val result = sendCounted(attempts = 3) { calls++ }
        assertEquals(3, result.sent)
        assertEquals(3, calls)
        assertNull(result.lastFailure)
    }

    /**
     * TA1 (what tested): Calls [sendCounted] with `attempts = 3` and a lambda
     *   that always throws; asserts `sent == 0`, all 3 attempts ran, and
     *   `lastFailure` carries the LAST attempt's exception message.
     *
     * TA2 (user-observable): When every copy of a discovery probe fails to
     *   leave the device (no WiFi, permission denial), the caller's
     *   throw-iff-zero-copies-sent boundary (D-WS-1 at the SSDP/GDM sites,
     *   [DiscoveryPrefillOutcome.CouldNotSearch] at the Jellyfin site) has a
     *   real, non-null failure to report to the listener rather than a bare
     *   "search failed" with no detail.
     *
     * TA3 (semantics): Preserves [sendCounted]'s own KDoc — `lastFailure` is
     *   the most recent attempt's failure, matching every one of the three
     *   call sites' pre-existing accumulator behaviour before this helper
     *   replaced them.
     */
    @Test
    fun `every attempt fails -- sent is zero, lastFailure is the LAST attempt's error`() = runTest {
        var calls = 0
        val result = sendCounted(attempts = 3) {
            calls++
            throw IllegalStateException("boom $calls")
        }
        assertEquals(0, result.sent)
        assertEquals(3, calls)
        assertEquals("boom 3", result.lastFailure?.message)
    }

    /**
     * TA1 (what tested): Calls [sendCounted] with `attempts = 4`, failing only
     *   the second attempt; asserts `sent == 3` (the three that succeeded),
     *   all 4 attempts ran, and `lastFailure` carries the one failure's
     *   message.
     *
     * TA2 (user-observable): A discovery burst that loses exactly one copy on
     *   a lossy WiFi link still reaches the wire with its other copies — the
     *   whole reason a multi-copy burst exists (WiFi power-save/datagram loss
     *   should not sink an entire search over one dropped packet).
     *
     * TA3 (semantics): Preserves the SSDP/GDM/Jellyfin burst's shared
     *   "one failed copy never aborts the remaining attempts" contract.
     */
    @Test
    fun `a partial failure still counts every success and survives the failed copies`() = runTest {
        var calls = 0
        val result = sendCounted(attempts = 4) {
            calls++
            if (calls == 2) throw IllegalStateException("copy 2 failed")
        }
        assertEquals(3, result.sent)
        assertEquals(4, calls)
        assertEquals("copy 2 failed", result.lastFailure?.message)
    }

    /**
     * TA1 (what tested): Calls [sendCounted] with `attempts = 3`, all failing;
     *   asserts [SendCount]'s `onAttemptFailure` callback fired exactly once
     *   per attempt with indices `0, 1, 2` in order.
     *
     * TA2 (user-observable): Each of the three call sites' own diagnostic log
     *   line (SSDP's "copy N/M", GDM's own, the Jellyfin probe's own) fires
     *   once per genuinely failed copy — a listener filing a bug report with
     *   logs sees an accurate per-copy failure count, not a miscounted or
     *   collapsed one.
     *
     * TA3 (semantics): Preserves [sendCounted]'s own KDoc "Failure handling" —
     *   the shared loop counts and calls back; per-site logging voice stays
     *   at the call site, never generalized inside this helper.
     */
    @Test
    fun `onAttemptFailure is invoked once per failed attempt with its own index`() = runTest {
        val failedIndices = mutableListOf<Int>()
        sendCounted(
            attempts = 3,
            onAttemptFailure = { i, _ -> failedIndices.add(i) },
        ) { throw IllegalStateException("always fails") }
        assertEquals(listOf(0, 1, 2), failedIndices)
    }

    /**
     * TA1 (what tested): Calls [sendCounted] with a `deadlineNanos` already in
     *   the past before the first attempt; asserts `sent == 0`, the lambda
     *   never ran at all, and `lastFailure` is `null` (skipped, not failed).
     *
     * TA2 (user-observable): A Jellyfin discovery search whose bounded window
     *   has already elapsed by the time a send would fire never sends a
     *   probe copy after its own stated time budget — the class KDoc's
     *   window promise is not silently overrun by a queued attempt.
     *
     * TA3 (semantics): Preserves [sendCounted]'s own KDoc "Deadline" contract
     *   — a skipped attempt is never counted as sent NOR logged as a `send`
     *   failure, distinct from an attempt that actually ran and threw.
     */
    @Test
    fun `a deadline already past before the first attempt skips every send -- sent is zero`() = runTest {
        var calls = 0
        val result = sendCounted(
            attempts = 3,
            deadlineNanos = System.nanoTime() - 1,
        ) { calls++ }
        assertEquals(0, result.sent)
        assertEquals(0, calls)
        assertNull(result.lastFailure)
    }

    /**
     * TA1 (what tested): Calls [sendCounted] with `attempts = 5`,
     *   `spacingMs = 50`, and a real (non-virtual-clock) ~120ms deadline;
     *   asserts at least one attempt landed, fewer than all 5 landed, and
     *   `sent` equals the actual call count.
     *
     * TA2 (user-observable): A Jellyfin discovery search's bounded window
     *   elapsing mid-burst stops sending further probe copies rather than
     *   overrunning the window the class KDoc documents — the search ends
     *   when it says it will.
     *
     * TA3 (semantics): Preserves [sendCounted]'s own KDoc "Deadline" — an
     *   attempt whose turn arrives at or past the deadline is skipped, never
     *   sent, mirroring [com.voxmachinaaudio.player.network.jellyfin.JellyfinDiscoveryProbe]'s
     *   own bounded-window discipline this helper's deadline parameter exists
     *   to serve.
     */
    @Test
    fun `a deadline crossed mid-burst stops further attempts, keeping what already sent`() = kotlinx.coroutines.runBlocking {
        // Real time, not virtual (runTest's virtual clock never advances
        // System.nanoTime() itself, which is the clock sendCounted's deadline
        // check actually reads) -- spacingMs=50 with a ~120ms real deadline
        // allows the first attempt through immediately plus roughly one or
        // two spaced repeats before the deadline check skips the rest.
        var calls = 0
        val deadline = System.nanoTime() + 120_000_000L // ~120ms from now
        val result = sendCounted(
            attempts = 5,
            spacingMs = 50L,
            deadlineNanos = deadline,
        ) { calls++ }
        assertTrue("expected at least one attempt to land, got $calls", calls >= 1)
        assertTrue("expected the burst to stop short of all 5 attempts, got $calls", calls < 5)
        assertEquals(calls, result.sent)
    }

    /**
     * TA1 (what tested): Launches a coroutine calling [sendCounted] with
     *   `attempts = 5, spacingMs = 1_000`, lets the first (unspaced) attempt
     *   land, cancels the job while it is suspended in the inter-copy
     *   [kotlinx.coroutines.delay], and asserts the job ends cancelled and
     *   completed (not hung, not silently finished with a [SendCount]).
     *
     * TA2 (user-observable): A listener dismissing the enroll dialog or
     *   switching lanes mid-burst sees the search actually stop — the
     *   coroutine cancellation the UI relies on to tear down promptly is not
     *   swallowed by this shared send loop and reinterpreted as an ordinary
     *   send failure.
     *
     * TA3 (semantics): Preserves [sendCounted]'s own KDoc "Cancellation" —
     *   `runCatching` wraps only the `send` lambda, never the surrounding
     *   `delay` or deadline check, so cancellation during the inter-copy wait
     *   propagates immediately and unconverted.
     */
    @Test
    fun `cancellation mid-spacing propagates, is never swallowed as a send failure`() = runTest {
        var calls = 0
        val job = launch {
            sendCounted(attempts = 5, spacingMs = 1_000L) { calls++ }
        }
        runCurrent() // let the first (unspaced) attempt land, then suspend in delay()
        assertEquals(1, calls)
        job.cancel()
        job.join()
        assertTrue("cancelling mid-spacing must actually cancel the job", job.isCancelled)
        // The job must not have silently completed with a SendCount despite
        // being cancelled mid-delay.
        assertTrue(job.isCompleted)
    }
}
