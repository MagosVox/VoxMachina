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
 * Risen Wire Gate 6, stall-visibility wave (parity ledger §8 [P1], Ergonomicus
 * process-P0) — typed mid-stream stall state on the diagnostic surface.
 *
 * Contract under test ([EngineDiagnosticsPublisher.markStreamStalled] /
 * [EngineDiagnosticsPublisher.clearStreamStalled] KDocs): STALLED is published
 * from the pacing loop's starved iterations (level-triggered — re-marked every
 * iteration, deduped by the publisher's value guard) and resolved by recovery /
 * starvation-debt resets, the session's terminal `finally`, and teardown
 * ([EngineDiagnosticsPublisher.resetSession] / reset). STALLED must not latch —
 * a latched STALLED would pin the transport glow after the stall ended.
 *
 * No mark-token guard exists here, by design (contrast [SessionStartClearGuard]):
 * a stale clear racing a newer session's mark self-heals within ~1ms because
 * the still-starving pacing loop re-asserts STALLED on its next iteration.
 * That property depends on the level-triggered mark, which is pinned below via
 * the idempotence tests (a re-mark of an already-STALLED surface is a no-op
 * emission, so the per-iteration call is lawful).
 *
 * The PacedStreamingSession call sites themselves (starved-branch mark, the
 * eight debt-reset clears, Phase-1 exit clear, terminal-finally clear) are not
 * unit-reachable without live USB construction — coverage of that seam is owed
 * to the Gate 6 device-proof.
 */
class StreamStallPhasePublisherTest {

    @Test
    fun `initial phase is NONE`() {
        val publisher = EngineDiagnosticsPublisher()
        assertEquals(StreamStallPhase.NONE, publisher.diagnostics.value.streamStallPhase)
    }

    @Test
    fun `markStreamStalled publishes STALLED`() {
        val publisher = EngineDiagnosticsPublisher()
        publisher.markStreamStalled()
        assertEquals(StreamStallPhase.STALLED, publisher.diagnostics.value.streamStallPhase)
    }

    @Test
    fun `clearStreamStalled resolves STALLED to NONE`() {
        val publisher = EngineDiagnosticsPublisher()
        publisher.markStreamStalled()
        publisher.clearStreamStalled()
        assertEquals(StreamStallPhase.NONE, publisher.diagnostics.value.streamStallPhase)
    }

    @Test
    fun `markStreamStalled is idempotent -- level-triggered re-mark emits nothing`() {
        // The pacing loop re-marks on EVERY starved iteration (~1/ms). The
        // value guard must return the same instance so re-marks are free of
        // spurious StateFlow emissions — the lawfulness of the level trigger.
        val publisher = EngineDiagnosticsPublisher()
        publisher.markStreamStalled()
        val before = publisher.diagnostics.value
        publisher.markStreamStalled()
        assertSame(before, publisher.diagnostics.value)
    }

    @Test
    fun `clearStreamStalled is idempotent -- no-op emission when already NONE`() {
        val publisher = EngineDiagnosticsPublisher()
        val before = publisher.diagnostics.value
        publisher.clearStreamStalled()
        assertSame(before, publisher.diagnostics.value)
    }

    @Test
    fun `resetSession resolves STALLED -- teardown ends any open stall window`() {
        val publisher = EngineDiagnosticsPublisher()
        publisher.markStreamStalled()
        publisher.resetSession()
        assertEquals(StreamStallPhase.NONE, publisher.diagnostics.value.streamStallPhase)
    }

    @Test
    fun `reset resolves STALLED`() {
        val publisher = EngineDiagnosticsPublisher()
        publisher.markStreamStalled()
        publisher.reset()
        assertEquals(StreamStallPhase.NONE, publisher.diagnostics.value.streamStallPhase)
    }

    @Test
    fun `stall and session-start phases are independent surfaces`() {
        // A stall mid-play and a start attempt are causally-disjoint truths:
        // marking one must not disturb the other (the glow ORs them; the
        // publisher must not couple them).
        val publisher = EngineDiagnosticsPublisher()
        publisher.markSessionStarting()
        publisher.markStreamStalled()
        assertEquals(SessionStartPhase.STARTING, publisher.diagnostics.value.sessionStartPhase)
        assertEquals(StreamStallPhase.STALLED, publisher.diagnostics.value.streamStallPhase)

        publisher.clearSessionStarting()
        assertEquals(
            "resolving the start must not eat the stall",
            StreamStallPhase.STALLED,
            publisher.diagnostics.value.streamStallPhase,
        )

        publisher.clearStreamStalled()
        assertEquals(StreamStallPhase.NONE, publisher.diagnostics.value.streamStallPhase)
    }

    @Test
    fun `setStaticTier does NOT clear STALLED -- assembly is not a recovery`() {
        // Session assembly resolves the START phase (the tap→sound window is
        // over) but says nothing about the ring being fed. The stall surface is
        // owned by the pacing loop's own clears (recovery, debt resets,
        // terminal finally) plus resetSession — pin that setStaticTier leaves
        // it untouched so a future refactor cannot silently couple them.
        val publisher = EngineDiagnosticsPublisher()
        publisher.markStreamStalled()
        publisher.setStaticTier(
            source = null,
            render = null,
            device = null,
            resamplerConfig = null,
            transportConfig = null,
        )
        assertEquals(StreamStallPhase.STALLED, publisher.diagnostics.value.streamStallPhase)
    }
}
