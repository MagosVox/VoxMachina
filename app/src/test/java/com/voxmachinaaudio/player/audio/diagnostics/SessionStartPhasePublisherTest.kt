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

package com.voxmachinaaudio.player.audio.diagnostics

import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test

/**
 * Risen Wire Gate 6 (The Seamless Voice), parity ledger §8 [P0] — typed
 * session-starting state on the diagnostic surface.
 *
 * Contract under test ([EngineDiagnosticsPublisher.markSessionStarting] KDoc):
 * STARTING is published at StartTrack dispatch and resolved by exactly three
 * families of events — session assembly ([EngineDiagnosticsPublisher.setStaticTier]),
 * terminal resolution ([EngineDiagnosticsPublisher.clearSessionStarting],
 * mark-guarded at every `QueueEvent.SessionTerminated` dispatch — the bridge
 * choke point for its own start-coroutine terminals, SessionCreationDispatcher's
 * own funnel for its pre-assembly aborts — plus the unconditional stop-session
 * clear), and teardown ([EngineDiagnosticsPublisher.resetSession] / reset).
 * STARTING must not survive any of them — a latched STARTING would pin the
 * transport glow.
 *
 * The QueueEventBridge / SessionCreationDispatcher call sites themselves
 * (tap-synchronous mark at executeQueueStartTrack entry; mark-guarded clear in
 * dispatchQueueEvent on mark-carrying SessionTerminated; SCD flow-entry
 * capture + funnel clear) are not unit-reachable without a full bridge/SCD
 * assembly — a Logis-accepted structural constraint. Path-level coverage of
 * that seam is owed to the Gate 6 device-proof, which has NOT been executed;
 * nothing in this file substitutes for it. What IS pinned here is every pure
 * decision those sites delegate to, plus the publisher-level repro shapes.
 *
 * The mark-token supersession guard (mechanical-wave Logis [P1] cure — a
 * cancelled start's late terminal clear must not extinguish a newer attempt's
 * STARTING) is pinned below both at the pure decision core
 * ([SessionStartClearGuard.shouldClear]) and through the publisher's own
 * [EngineDiagnosticsPublisher.clearSessionStarting] token path. The Logis
 * re-verify [P1] cure (18th STARTING-clear site: SCD's Guardrail-2 pre-assembly
 * abort rode the choke point's null-clear and extinguished a newer start's
 * STARTING) is pinned at [SessionStartClearGuard.terminalClearsAtChokePoint],
 * at [EngineDiagnosticsPublisher.currentSessionStartMark], and as the
 * publisher-level SCD-repro shape (mark, snapshot entry, newer mark, stale
 * entry-clear suppressed).
 */
class SessionStartPhasePublisherTest {

    @Test
    fun `initial phase is IDLE`() {
        val publisher = EngineDiagnosticsPublisher()
        assertEquals(SessionStartPhase.IDLE, publisher.diagnostics.value.sessionStartPhase)
    }

    @Test
    fun `markSessionStarting publishes STARTING`() {
        val publisher = EngineDiagnosticsPublisher()
        publisher.markSessionStarting()
        assertEquals(SessionStartPhase.STARTING, publisher.diagnostics.value.sessionStartPhase)
    }

    @Test
    fun `clearSessionStarting resolves STARTING to IDLE`() {
        val publisher = EngineDiagnosticsPublisher()
        publisher.markSessionStarting()
        publisher.clearSessionStarting()
        assertEquals(SessionStartPhase.IDLE, publisher.diagnostics.value.sessionStartPhase)
    }

    @Test
    fun `clearSessionStarting is idempotent -- no-op emission when already IDLE`() {
        val publisher = EngineDiagnosticsPublisher()
        val before = publisher.diagnostics.value
        publisher.clearSessionStarting()
        // Same instance — the guarded update took the no-change branch, so no
        // spurious StateFlow emission reaches collectors.
        assertSame(before, publisher.diagnostics.value)
    }

    @Test
    fun `setStaticTier resolves STARTING -- session assembled ends the tap-to-sound window`() {
        val publisher = EngineDiagnosticsPublisher()
        publisher.markSessionStarting()
        publisher.setStaticTier(
            source = null,
            render = null,
            device = null,
            resamplerConfig = null,
            transportConfig = null,
        )
        assertEquals(SessionStartPhase.IDLE, publisher.diagnostics.value.sessionStartPhase)
    }

    @Test
    fun `resetSession resolves STARTING -- teardown ends any in-flight start`() {
        val publisher = EngineDiagnosticsPublisher()
        publisher.markSessionStarting()
        publisher.resetSession()
        assertEquals(SessionStartPhase.IDLE, publisher.diagnostics.value.sessionStartPhase)
    }

    @Test
    fun `reset resolves STARTING`() {
        val publisher = EngineDiagnosticsPublisher()
        publisher.markSessionStarting()
        publisher.reset()
        assertEquals(SessionStartPhase.IDLE, publisher.diagnostics.value.sessionStartPhase)
    }

    @Test
    fun `clearSourceRenderForTransition does NOT resolve STARTING -- same-dispatch sibling`() {
        // The Sundered Echo clear and the starting mark fire back-to-back at
        // StartTrack dispatch; the clear must not eat the mark (order at the
        // call site is clear-then-mark, but the operations must be independent).
        val publisher = EngineDiagnosticsPublisher()
        publisher.markSessionStarting()
        publisher.clearSourceRenderForTransition()
        assertEquals(SessionStartPhase.STARTING, publisher.diagnostics.value.sessionStartPhase)
    }

    // ---- Mark-token supersession guard (mechanical-wave Logis [P1] cure) ----

    @Test
    fun `SessionStartClearGuard -- stale token after a newer mark refuses the clear`() {
        // Start A holds mark N; a newer start has marked N+1 — A's late clear no-ops.
        org.junit.Assert.assertFalse(SessionStartClearGuard.shouldClear(clearToken = 1L, latestMark = 2L))
    }

    @Test
    fun `SessionStartClearGuard -- matching token permits the clear`() {
        org.junit.Assert.assertTrue(SessionStartClearGuard.shouldClear(clearToken = 2L, latestMark = 2L))
    }

    @Test
    fun `SessionStartClearGuard -- null token is an unconditional clear`() {
        org.junit.Assert.assertTrue(SessionStartClearGuard.shouldClear(clearToken = null, latestMark = 7L))
    }

    @Test
    fun `stale clear after a newer mark is a no-op -- the new attempt's STARTING survives`() {
        val publisher = EngineDiagnosticsPublisher()
        val markA = publisher.markSessionStarting()
        // Start A is superseded: a NEW StartTrack marks before A's cancelled
        // coroutine dispatches its terminal (the no-spec branch runs with no
        // suspension point between the supersede-cancel and the dispatch).
        publisher.markSessionStarting()

        publisher.clearSessionStarting(markA)

        assertEquals(
            "a cancelled start's late terminal must not extinguish the newer attempt's STARTING",
            SessionStartPhase.STARTING,
            publisher.diagnostics.value.sessionStartPhase,
        )
    }

    @Test
    fun `matching clear resolves the attempt it belongs to`() {
        val publisher = EngineDiagnosticsPublisher()
        val mark = publisher.markSessionStarting()

        publisher.clearSessionStarting(mark)

        assertEquals(SessionStartPhase.IDLE, publisher.diagnostics.value.sessionStartPhase)
    }

    @Test
    fun `tokenless clear stays unconditional AT THE PUBLISHER -- stop and teardown semantics`() {
        // Null remains an unconditional clear at the publisher API (stop-session
        // entry, teardown). The Logis re-verify [P1] change is upstream of this:
        // the bridge choke point simply no longer CALLS with null for terminal
        // events (see terminalClearsAtChokePoint pins below).
        val publisher = EngineDiagnosticsPublisher()
        publisher.markSessionStarting()

        publisher.clearSessionStarting()

        assertEquals(SessionStartPhase.IDLE, publisher.diagnostics.value.sessionStartPhase)
    }

    // ---- Logis re-verify [P1] cure (18th STARTING-clear site: SCD pre-assembly abort) ----

    @Test
    fun `currentSessionStartMark is 0 before any mark`() {
        val publisher = EngineDiagnosticsPublisher()
        assertEquals(0L, publisher.currentSessionStartMark())
    }

    @Test
    fun `currentSessionStartMark tracks each issued mark -- monotonic, equals the mark return`() {
        val publisher = EngineDiagnosticsPublisher()
        val first = publisher.markSessionStarting()
        assertEquals(first, publisher.currentSessionStartMark())
        val second = publisher.markSessionStarting()
        assertEquals(second, publisher.currentSessionStartMark())
        org.junit.Assert.assertTrue("marks must be strictly monotonic", second > first)
    }

    @Test
    fun `currentSessionStartMark is a pure read -- does not disturb phase or the mark`() {
        val publisher = EngineDiagnosticsPublisher()
        publisher.markSessionStarting()
        val before = publisher.diagnostics.value
        publisher.currentSessionStartMark()
        publisher.currentSessionStartMark()
        assertSame(before, publisher.diagnostics.value)
        assertEquals(1L, publisher.currentSessionStartMark())
    }

    @Test
    fun `choke-point rule -- null-mark terminal does not clear at the bridge`() {
        // The pure rule QueueEventBridge.dispatchQueueEvent delegates to: a
        // null-mark SessionTerminated no longer clears at the choke point — the
        // dispatcher owns its clear (SCD funnel) or none is owed (SLM
        // post-assembly terminal, already resolved by setStaticTier).
        org.junit.Assert.assertFalse(SessionStartClearGuard.terminalClearsAtChokePoint(startMark = null))
    }

    @Test
    fun `choke-point rule -- mark-carrying terminal clears at the bridge`() {
        org.junit.Assert.assertTrue(SessionStartClearGuard.terminalClearsAtChokePoint(startMark = 3L))
    }

    @Test
    fun `SCD-repro shape -- superseded flow's entry-mark clear is suppressed, STARTING survives`() {
        // The Logis full-repro at publisher level: flow A (executeCreateSession)
        // enters while attempt N is STARTING and snapshots the entry mark; a new
        // StartTrack supersedes (mark N+1) while A's launched job — with zero
        // suspension points in its try-body — runs its Guardrail-2 abort to
        // completion; A's funnel clear carries the stale entry mark and must
        // no-op. (The path through the real bridge/SCD assembly is not
        // unit-reachable — device-proof owed; see class KDoc.)
        val publisher = EngineDiagnosticsPublisher()
        publisher.markSessionStarting()
        val entrySnapshot = publisher.currentSessionStartMark()
        publisher.markSessionStarting()

        publisher.clearSessionStarting(entrySnapshot)

        assertEquals(
            "a superseded pre-assembly abort must not extinguish the newer start's STARTING",
            SessionStartPhase.STARTING,
            publisher.diagnostics.value.sessionStartPhase,
        )
    }

    @Test
    fun `SCD current-flow shape -- un-superseded entry-mark clear resolves STARTING`() {
        // The complementary leg: when NO newer start marked after flow entry,
        // the funnel clear behaves exactly as the old choke-point clear did.
        val publisher = EngineDiagnosticsPublisher()
        publisher.markSessionStarting()
        val entrySnapshot = publisher.currentSessionStartMark()

        publisher.clearSessionStarting(entrySnapshot)

        assertEquals(SessionStartPhase.IDLE, publisher.diagnostics.value.sessionStartPhase)
    }
}
