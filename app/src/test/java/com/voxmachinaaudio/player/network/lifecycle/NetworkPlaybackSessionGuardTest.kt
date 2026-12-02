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

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Unit tests for [NetworkPlaybackSessionGuard] — Risen Wire Gate 4 cure pass
 * (Juris P0: active network playback must be a browse-session consumer).
 *
 * Invariants under test:
 * - Exactly-once pairing: a network session start acquires ONCE; the session
 *   end releases ONCE — repeated equal signals (consecutive network tracks
 *   within one engine session emit no edges, but a defensive repeat must be
 *   inert) neither re-acquire nor re-release.
 * - No leak across consecutive network playback spans: N full cycles leave the
 *   underlying browse-session consumer count at zero with N starts / N stops.
 * - [NetworkPlaybackSessionGuard.releaseIfHeld] releases iff held; idempotent;
 *   inert when nothing is held (the onDestroy backstop can never unbalance the
 *   refcount).
 * - The [NetworkPlaybackSessionGuard.isNetworkPlaybackActive] truth table:
 *   network-sourced track AND (USB session OR heretical session).
 *
 * House idiom: real [NetworkBrowseSession] with counter lambdas,
 * StandardTestDispatcher for deterministic worker stepping (sibling of
 * [NetworkBrowseSessionTest]).
 */
@OptIn(ExperimentalCoroutinesApi::class)
class NetworkPlaybackSessionGuardTest {

    private class Harness(scope: CoroutineScope) {
        var starts = 0
        var stops = 0
        var discoveryStarts = 0
        var discoveryStops = 0
        // Rite of the Cleared Dockets G3: isDiscoveryRunning is required with
        // no default — this flag mirrors the manager-truth contract, driven
        // by the SAME two callbacks this harness already counts, so every
        // discoveryStarts/discoveryStops assertion below is unaffected.
        private var discoveryRunning = false
        val session = NetworkBrowseSession(
            scope = scope,
            onSessionStart = { starts++ },
            onSessionStop = { stops++ },
            onDiscoveryStart = { discoveryStarts++; discoveryRunning = true },
            onDiscoveryStop = { discoveryStops++; discoveryRunning = false },
            isDiscoveryRunning = { discoveryRunning },
        )
        val guard = NetworkPlaybackSessionGuard(session)

        /** Session-tier consumer count. */
        fun sessionCount(): Int = session.consumerCountForTest()

        /** Discovery-tier consumer count. */
        fun discoveryCount(): Int = session.discoveryConsumerCountForTest()
    }

    private fun TestScope.makeScope(): CoroutineScope =
        CoroutineScope(StandardTestDispatcher(testScheduler) + SupervisorJob())

    // ---------------------------------------------------------------------------
    // Exactly-once pairing
    // ---------------------------------------------------------------------------

    @Test
    fun `network session start acquires exactly once - end releases exactly once`() = runTest {
        val scope = makeScope()
        val h = Harness(scope)

        h.guard.onNetworkPlaybackActiveChanged(true)
        runCurrent()
        assertTrue(h.guard.isHeldForTest())
        assertEquals("Network session start must acquire once", 1, h.session.consumerCountForTest())
        assertEquals(1, h.starts)
        assertEquals(0, h.stops)

        h.guard.onNetworkPlaybackActiveChanged(false)
        runCurrent()
        assertFalse(h.guard.isHeldForTest())
        assertEquals("Network session end must release the single hold", 0, h.session.consumerCountForTest())
        assertEquals(1, h.starts)
        assertEquals(1, h.stops)
        scope.cancel()
    }

    @Test
    fun `repeated active signals do not stack acquires - consecutive network tracks are one hold`() = runTest {
        val scope = makeScope()
        val h = Harness(scope)

        // The service collector is distinct-until-changed, so repeats should not
        // arrive — but the guard must be safe against them regardless (defensive
        // exactly-once, Juris P0 pairing requirement).
        h.guard.onNetworkPlaybackActiveChanged(true)
        h.guard.onNetworkPlaybackActiveChanged(true)
        h.guard.onNetworkPlaybackActiveChanged(true)
        runCurrent()
        assertEquals("Repeated true must hold exactly ONE acquire", 1, h.session.consumerCountForTest())
        assertEquals(1, h.starts)

        h.guard.onNetworkPlaybackActiveChanged(false)
        h.guard.onNetworkPlaybackActiveChanged(false)
        runCurrent()
        assertEquals("Repeated false must release exactly once — never negative", 0, h.session.consumerCountForTest())
        assertEquals(1, h.stops)
        scope.cancel()
    }

    @Test
    fun `no leak across consecutive playback spans - N cycles leave zero consumers`() = runTest {
        val scope = makeScope()
        val h = Harness(scope)

        repeat(5) {
            h.guard.onNetworkPlaybackActiveChanged(true)
            runCurrent()
            h.guard.onNetworkPlaybackActiveChanged(false)
            runCurrent()
        }

        assertEquals("Every acquire must be paired — zero residual consumers", 0, h.session.consumerCountForTest())
        assertEquals(5, h.starts)
        assertEquals(5, h.stops)
        assertFalse(h.session.sessionActive.value)
        scope.cancel()
    }

    @Test
    fun `rapid session-boundary churn settling before the worker wakes is coalesced`() = runTest {
        val scope = makeScope()
        val h = Harness(scope)

        h.guard.onNetworkPlaybackActiveChanged(true)
        runCurrent()
        assertEquals(1, h.starts)

        // Format-change rebuild boundary: release + immediate re-acquire land
        // before the worker wakes — the count never observably reaches zero, so
        // the discovery loop must not cycle.
        h.guard.onNetworkPlaybackActiveChanged(false)
        h.guard.onNetworkPlaybackActiveChanged(true)
        runCurrent()

        assertEquals("Coalesced rebuild boundary must not restart the session", 1, h.starts)
        assertEquals("Coalesced rebuild boundary must not stop the session", 0, h.stops)
        assertTrue(h.session.sessionActive.value)
        assertEquals(1, h.session.consumerCountForTest())
        scope.cancel()
    }

    // ---------------------------------------------------------------------------
    // releaseIfHeld — the onDestroy backstop
    // ---------------------------------------------------------------------------

    @Test
    fun `releaseIfHeld releases a live hold exactly once and is idempotent`() = runTest {
        val scope = makeScope()
        val h = Harness(scope)

        h.guard.onNetworkPlaybackActiveChanged(true)
        runCurrent()
        assertEquals(1, h.session.consumerCountForTest())

        h.guard.releaseIfHeld()
        runCurrent()
        assertEquals("Backstop must release the hold", 0, h.session.consumerCountForTest())
        assertEquals(1, h.stops)

        // Second call: nothing held — must be a strict no-op (no unbalanced release).
        h.guard.releaseIfHeld()
        runCurrent()
        assertEquals(0, h.session.consumerCountForTest())
        assertEquals("Idempotent — no second stop", 1, h.stops)
        scope.cancel()
    }

    @Test
    fun `releaseIfHeld with nothing held is inert`() = runTest {
        val scope = makeScope()
        val h = Harness(scope)

        h.guard.releaseIfHeld()
        runCurrent()

        assertEquals(0, h.starts)
        assertEquals(0, h.stops)
        assertEquals(0, h.session.consumerCountForTest())
        scope.cancel()
    }

    @Test
    fun `guard hold coexists with UI consumers without disturbing their refcount`() = runTest {
        val scope = makeScope()
        val h = Harness(scope)

        // UI consumer (Streaming sub-tab) holds a session; playback starts too.
        h.session.acquire()
        runCurrent()
        h.guard.onNetworkPlaybackActiveChanged(true)
        runCurrent()
        assertEquals(2, h.session.consumerCountForTest())
        assertEquals("One shared session, not two", 1, h.starts)

        // Playback ends: the UI consumer's session must survive.
        h.guard.onNetworkPlaybackActiveChanged(false)
        runCurrent()
        assertEquals(1, h.session.consumerCountForTest())
        assertEquals("UI consumer still holds — no stop", 0, h.stops)
        assertTrue(h.session.sessionActive.value)

        h.session.release()
        runCurrent()
        assertEquals(0, h.session.consumerCountForTest())
        assertEquals(1, h.stops)
        scope.cancel()
    }

    // ---------------------------------------------------------------------------
    // Lane-aware discovery hold (Walked Seam Gate 2 — NT-I14)
    // ---------------------------------------------------------------------------

    @Test
    fun `native playback holds the session tier without the discovery tier`() = runTest {
        val scope = makeScope()
        val h = Harness(scope)

        h.guard.onNetworkPlaybackActiveChanged(active = true, needsDiscovery = false)
        runCurrent()
        assertTrue(h.guard.isHeldForTest())
        assertEquals("Native playback holds the session tier", 1, h.sessionCount())
        assertEquals("Native playback must NOT hold the discovery tier", 0, h.discoveryCount())
        assertEquals("Session started once", 1, h.starts)
        assertEquals("SSDP discovery must never start for native playback", 0, h.discoveryStarts)
        assertEquals(false, h.guard.heldDiscoveryForTest())

        h.guard.onNetworkPlaybackActiveChanged(active = false, needsDiscovery = false)
        runCurrent()
        assertEquals(0, h.sessionCount())
        assertEquals(0, h.discoveryCount())
        assertEquals(1, h.stops)
        assertEquals(0, h.discoveryStops)
        scope.cancel()
    }

    @Test
    fun `DLNA playback holds both the session and discovery tiers`() = runTest {
        val scope = makeScope()
        val h = Harness(scope)

        h.guard.onNetworkPlaybackActiveChanged(active = true, needsDiscovery = true)
        runCurrent()
        assertEquals(1, h.sessionCount())
        assertEquals("DLNA playback must hold the discovery tier", 1, h.discoveryCount())
        assertEquals(1, h.starts)
        assertEquals(1, h.discoveryStarts)
        assertEquals(true, h.guard.heldDiscoveryForTest())
        scope.cancel()
    }

    @Test
    fun `DLNA to native transition drops discovery without dropping session or leaking`() = runTest {
        val scope = makeScope()
        val h = Harness(scope)

        // A gapless track change from a DLNA track to a native track within one
        // engine session flips needsDiscovery true -> false.
        h.guard.onNetworkPlaybackActiveChanged(active = true, needsDiscovery = true)
        runCurrent()
        assertEquals(1, h.discoveryCount())
        assertEquals(1, h.discoveryStarts)

        h.guard.onNetworkPlaybackActiveChanged(active = true, needsDiscovery = false)
        runCurrent()

        assertEquals("Session tier must not drop across the transition", 1, h.sessionCount())
        assertEquals("Discovery tier released on transition to native", 0, h.discoveryCount())
        assertEquals("No session restart across the transition", 1, h.starts)
        assertEquals("No session stop across the transition", 0, h.stops)
        assertEquals("Discovery stopped exactly once", 1, h.discoveryStops)
        assertEquals("Discovery started only for the DLNA span", 1, h.discoveryStarts)
        assertTrue(h.session.sessionActive.value)
        assertEquals(false, h.guard.heldDiscoveryForTest())

        // Ending native playback releases the single remaining hold cleanly.
        h.guard.onNetworkPlaybackActiveChanged(active = false, needsDiscovery = false)
        runCurrent()
        assertEquals("No leaked session consumer", 0, h.sessionCount())
        assertEquals("No leaked discovery consumer", 0, h.discoveryCount())
        assertEquals(1, h.stops)
        scope.cancel()
    }

    @Test
    fun `native to DLNA transition adds discovery without leaking`() = runTest {
        val scope = makeScope()
        val h = Harness(scope)

        h.guard.onNetworkPlaybackActiveChanged(active = true, needsDiscovery = false)
        runCurrent()
        assertEquals(0, h.discoveryCount())
        assertEquals(0, h.discoveryStarts)

        h.guard.onNetworkPlaybackActiveChanged(active = true, needsDiscovery = true)
        runCurrent()

        assertEquals("Session tier stays at one hold", 1, h.sessionCount())
        assertEquals("Discovery tier acquired on transition to DLNA", 1, h.discoveryCount())
        assertEquals("No session restart across the transition", 1, h.starts)
        assertEquals("No session stop across the transition", 0, h.stops)
        assertEquals("Discovery started exactly once", 1, h.discoveryStarts)
        assertEquals(true, h.guard.heldDiscoveryForTest())

        h.guard.onNetworkPlaybackActiveChanged(active = false, needsDiscovery = true)
        runCurrent()
        assertEquals(0, h.sessionCount())
        assertEquals(0, h.discoveryCount())
        assertEquals("Discovery stopped exactly once", 1, h.discoveryStops)
        assertEquals(1, h.stops)
        scope.cancel()
    }

    @Test
    fun `releaseIfHeld mirrors the native-tier acquire (needsDiscovery=false)`() = runTest {
        val scope = makeScope()
        val h = Harness(scope)

        h.guard.onNetworkPlaybackActiveChanged(active = true, needsDiscovery = false)
        runCurrent()
        assertEquals(1, h.sessionCount())
        assertEquals(0, h.discoveryCount())

        // Backstop must release with needsDiscovery=false — never touch the
        // discovery tier it never acquired (no unbalanced discovery release).
        h.guard.releaseIfHeld()
        runCurrent()
        assertEquals(0, h.sessionCount())
        assertEquals(0, h.discoveryCount())
        assertEquals(1, h.stops)
        assertEquals("Backstop must not stop a discovery tier that was never held", 0, h.discoveryStops)
        scope.cancel()
    }

    // ---------------------------------------------------------------------------
    // isNetworkPlaybackActive truth table
    // ---------------------------------------------------------------------------

    @Test
    fun `isNetworkPlaybackActive - network track requires a live session on either arm`() {
        val f = NetworkPlaybackSessionGuard.Companion::isNetworkPlaybackActive

        // Network-sourced track: active iff some session is live.
        assertTrue(f("uuid-1", true, false))
        assertTrue(f("uuid-1", false, true))
        assertTrue(f("uuid-1", true, true))
        // Queue persists across sessions (Law D1): a network track with NO live
        // session must NOT hold — otherwise a stopped queue pins the socket forever.
        assertFalse(f("uuid-1", false, false))

        // Local track (null serverId): never active, regardless of session state.
        assertFalse(f(null, true, false))
        assertFalse(f(null, false, true))
        assertFalse(f(null, true, true))
        assertFalse(f(null, false, false))
    }
}
