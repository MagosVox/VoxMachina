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

package com.voxmachinaaudio.player.network.plex

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.IOException

/**
 * Unit tests for [PlexPinFlow] — Native Tongues G4 Gate C, rite doc §4
 * deliverable 5(a). A pure fake clock/delay lets this suite exercise the
 * multi-minute timeout/re-sign cadence without real wall-clock time.
 */
class PlexPinFlowTest {

    private class FakeClock(private var nowMs: Long = 0L) {
        fun now(): Long = nowMs
        fun advance(ms: Long) {
            nowMs += ms
        }
    }

    @Test
    fun `returns the token on the first poll that yields one`() = runBlocking {
        val clock = FakeClock()
        var pollCalls = 0
        val token = PlexPinFlow.pollUntilApprovedOrTimeout(
            timeoutMs = 60_000L,
            nowMs = clock::now,
            delayFn = { clock.advance(it) },
            signFreshAssertion = { "assertion-1" },
            pollOnce = { _ -> pollCalls++; "eyJapproved" },
        )
        assertEquals("eyJapproved", token)
        assertEquals(1, pollCalls)
    }

    @Test
    fun `polls repeatedly at the interval until approved`() = runBlocking {
        val clock = FakeClock()
        var pollCalls = 0
        val token = PlexPinFlow.pollUntilApprovedOrTimeout(
            timeoutMs = 60_000L,
            pollIntervalMs = 1_000L,
            nowMs = clock::now,
            delayFn = { clock.advance(it) },
            signFreshAssertion = { "assertion-1" },
            pollOnce = { _ -> pollCalls++; if (pollCalls < 5) null else "eyJapproved" },
        )
        assertEquals("eyJapproved", token)
        assertEquals(5, pollCalls)
    }

    @Test
    fun `returns null on timeout without ever approving -- never throws`() = runBlocking {
        val clock = FakeClock()
        val token = PlexPinFlow.pollUntilApprovedOrTimeout(
            timeoutMs = 5_000L,
            pollIntervalMs = 1_000L,
            nowMs = clock::now,
            delayFn = { clock.advance(it) },
            signFreshAssertion = { "assertion-1" },
            pollOnce = { _ -> null },
        )
        assertNull(token)
    }

    @Test
    fun `signs exactly once when the poll approves before the refresh margin elapses`() = runBlocking {
        val clock = FakeClock()
        var signCalls = 0
        PlexPinFlow.pollUntilApprovedOrTimeout(
            timeoutMs = 60_000L,
            assertionRefreshMs = 4 * 60_000L,
            nowMs = clock::now,
            delayFn = { clock.advance(it) },
            signFreshAssertion = { signCalls++; "assertion-$signCalls" },
            pollOnce = { _ -> "eyJapproved" },
        )
        assertEquals("a fast approval must not re-sign", 1, signCalls)
    }

    @Test
    fun `re-signs a fresh assertion once the refresh margin elapses mid-poll (W-B11 carried cure)`() = runBlocking {
        val clock = FakeClock()
        var signCalls = 0
        var pollCalls = 0
        val presentedAssertions = mutableListOf<String>()
        val token = PlexPinFlow.pollUntilApprovedOrTimeout(
            timeoutMs = 10 * 60_000L, // 10 minutes -- outlives the 4-minute refresh margin
            pollIntervalMs = 60_000L, // 1-minute polls for a compact test trace
            assertionRefreshMs = 4 * 60_000L,
            nowMs = clock::now,
            delayFn = { clock.advance(it) },
            signFreshAssertion = { signCalls++; "assertion-$signCalls" },
            pollOnce = { assertion ->
                pollCalls++
                presentedAssertions.add(assertion)
                if (pollCalls < 6) null else "eyJapproved"
            },
        )
        assertEquals("eyJapproved", token)
        assertTrue("must have re-signed at least once across a 6-minute-plus poll window", signCalls >= 2)
        assertEquals("assertion-1", presentedAssertions.first())
        assertTrue(
            "the LAST presented assertion must be a re-signed one, not the stale first one",
            presentedAssertions.last() != "assertion-1",
        )
    }

    @Test
    fun `never presents a null or blank assertion to pollOnce`() = runBlocking {
        val clock = FakeClock()
        val presented = mutableListOf<String>()
        PlexPinFlow.pollUntilApprovedOrTimeout(
            timeoutMs = 5_000L,
            pollIntervalMs = 1_000L,
            nowMs = clock::now,
            delayFn = { clock.advance(it) },
            signFreshAssertion = { "assertion" },
            pollOnce = { assertion -> presented.add(assertion); null },
        )
        assertTrue(presented.isNotEmpty())
        assertTrue(presented.all { it.isNotBlank() })
    }

    // -- Gate C cure wave W-C13 (Ergonomicus P1) ----------------------------
    // A poll attempt (or a mid-loop re-sign) that itself THROWS must be
    // classified distinctly from the loop simply completing its bounded
    // window unapproved -- never silently collapsed into the same `null`
    // the timeout case returns (which the UI renders as "that code
    // expired", false self-blame on the listener for a dropped connection).

    @Test
    fun `a poll attempt that throws surfaces PlexPinNetworkFaultException, not a null timeout`() = runBlocking {
        val clock = FakeClock()
        val cause = IOException("connection reset")
        try {
            PlexPinFlow.pollUntilApprovedOrTimeout(
                timeoutMs = 5_000L,
                pollIntervalMs = 1_000L,
                nowMs = clock::now,
                delayFn = { clock.advance(it) },
                signFreshAssertion = { "assertion-1" },
                pollOnce = { _ -> throw cause },
            )
            fail("expected PlexPinFlow.PlexPinNetworkFaultException")
        } catch (e: PlexPinFlow.PlexPinNetworkFaultException) {
            assertSame(cause, e.cause)
        }
    }

    @Test
    fun `a mid-loop re-sign that throws surfaces PlexPinNetworkFaultException`() = runBlocking {
        val clock = FakeClock()
        val cause = IOException("nonce fetch failed")
        var signCalls = 0
        try {
            PlexPinFlow.pollUntilApprovedOrTimeout(
                timeoutMs = 10 * 60_000L,
                pollIntervalMs = 60_000L,
                assertionRefreshMs = 4 * 60_000L,
                nowMs = clock::now,
                delayFn = { clock.advance(it) },
                signFreshAssertion = {
                    signCalls++
                    if (signCalls > 1) throw cause
                    "assertion-1"
                },
                pollOnce = { _ -> null },
            )
            fail("expected PlexPinFlow.PlexPinNetworkFaultException")
        } catch (e: PlexPinFlow.PlexPinNetworkFaultException) {
            assertSame(cause, e.cause)
        }
    }

    @Test
    fun `the very first sign call throwing surfaces PlexPinNetworkFaultException before any poll`() = runBlocking {
        val clock = FakeClock()
        val cause = IOException("initial nonce fetch failed")
        var pollCalls = 0
        try {
            PlexPinFlow.pollUntilApprovedOrTimeout(
                timeoutMs = 5_000L,
                pollIntervalMs = 1_000L,
                nowMs = clock::now,
                delayFn = { clock.advance(it) },
                signFreshAssertion = { throw cause },
                pollOnce = { _ -> pollCalls++; null },
            )
            fail("expected PlexPinFlow.PlexPinNetworkFaultException")
        } catch (e: PlexPinFlow.PlexPinNetworkFaultException) {
            assertSame(cause, e.cause)
            assertEquals("must never poll with no assertion ever signed", 0, pollCalls)
        }
    }

    // -- Rite of the Walked Seam, Gate 3, P1-13 (robustness) -----------------
    // A cancelled parent coroutine (e.g. the enroll screen dismissed
    // mid-sign/mid-poll) must propagate kotlinx.coroutines.CancellationException
    // unrewrapped -- rewrapping it into PlexPinNetworkFaultException (a plain
    // Exception, not a CancellationException) breaks structured concurrency:
    // a caller's own coroutine scope no longer recognises the failure as
    // cooperative cancellation, so cleanup/propagation semantics that rely on
    // catching (or NOT catching) CancellationException specifically go wrong.
    // RED before the cure: all three catch (e: Exception) blocks caught
    // CancellationException too (it IS an Exception) and rewrapped it.

    @Test
    fun `the initial sign call being cancelled propagates CancellationException unwrapped`() = runBlocking {
        val clock = FakeClock()
        val cancellation = CancellationException("screen dismissed")
        try {
            PlexPinFlow.pollUntilApprovedOrTimeout(
                timeoutMs = 5_000L,
                pollIntervalMs = 1_000L,
                nowMs = clock::now,
                delayFn = { clock.advance(it) },
                signFreshAssertion = { throw cancellation },
                pollOnce = { _ -> fail("must never poll with no assertion ever signed"); null },
            )
            fail("expected CancellationException to propagate")
        } catch (e: PlexPinFlow.PlexPinNetworkFaultException) {
            fail("CancellationException must never be rewrapped as PlexPinNetworkFaultException, got $e")
        } catch (e: CancellationException) {
            assertSame(cancellation, e)
        }
    }

    @Test
    fun `a mid-loop re-sign being cancelled propagates CancellationException unwrapped`() = runBlocking {
        val clock = FakeClock()
        val cancellation = CancellationException("screen dismissed mid-poll")
        var signCalls = 0
        try {
            PlexPinFlow.pollUntilApprovedOrTimeout(
                timeoutMs = 10 * 60_000L,
                pollIntervalMs = 60_000L,
                assertionRefreshMs = 4 * 60_000L,
                nowMs = clock::now,
                delayFn = { clock.advance(it) },
                signFreshAssertion = {
                    signCalls++
                    if (signCalls > 1) throw cancellation
                    "assertion-1"
                },
                pollOnce = { _ -> null },
            )
            fail("expected CancellationException to propagate")
        } catch (e: PlexPinFlow.PlexPinNetworkFaultException) {
            fail("CancellationException must never be rewrapped as PlexPinNetworkFaultException, got $e")
        } catch (e: CancellationException) {
            assertSame(cancellation, e)
        }
    }

    @Test
    fun `a poll attempt being cancelled propagates CancellationException unwrapped`() = runBlocking {
        val clock = FakeClock()
        val cancellation = CancellationException("screen dismissed during poll")
        try {
            PlexPinFlow.pollUntilApprovedOrTimeout(
                timeoutMs = 5_000L,
                pollIntervalMs = 1_000L,
                nowMs = clock::now,
                delayFn = { clock.advance(it) },
                signFreshAssertion = { "assertion-1" },
                pollOnce = { _ -> throw cancellation },
            )
            fail("expected CancellationException to propagate")
        } catch (e: PlexPinFlow.PlexPinNetworkFaultException) {
            fail("CancellationException must never be rewrapped as PlexPinNetworkFaultException, got $e")
        } catch (e: CancellationException) {
            assertSame(cancellation, e)
        }
    }
}
