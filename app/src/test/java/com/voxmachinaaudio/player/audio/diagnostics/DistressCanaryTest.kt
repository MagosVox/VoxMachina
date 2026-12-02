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

import com.voxmachinaaudio.player.audio.TransportDiagnostics
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Compound-condition unit tests for [DistressCanary].
 *
 * Verifies all gates: RESERVOIR-only strategy, startup window, seek
 * window (auto-detected via seekSilenceFrames delta), three-signal
 * AND, the 3-second sustained threshold, and session-restart reset.
 *
 * All time math is session-relative — the canary reads `pacing.elapsedMs`
 * directly. No wall-clock argument is passed in.
 *
 * Rite of Restraint, Phase E + Magos audit P2#1/P2#2 fixes.
 */
class DistressCanaryTest {

    private fun pacing(
        elapsedMs: Long,
        firstFrameMs: Long? = 0L,
        lateChunks: Long = 0L,
        emptyReads: Long = 0L,
        isReservoir: Boolean = true,
        framesEmitted: Long = 1_000L,
    ): PacingDiagnostics = PacingDiagnostics(
        framesEmitted = framesEmitted,
        targetFrames = 100_000L,
        elapsedMs = elapsedMs,
        framesPerChunk = 256,
        driftNs = 0L,
        peakDriftNs = 0L,
        peakPositiveDriftNs = 0L,
        positiveDriftOver250usCount = 0L,
        positiveDriftOver500usCount = 0L,
        positiveDriftOver1msCount = 0L,
        positiveDriftOver2msCount = 0L,
        lateChunkCount = lateChunks,
        emptyReadCount = emptyReads,
        firstFrameArrivalMs = firstFrameMs,
        preRollFrames = 0L,
        sessionThreadPriority = -19,
        wakeLockHeld = true,
        isReservoirStrategy = isReservoir,
    )

    private fun transport(
        starvationFrames: Long = 0L,
        seekFrames: Long = 0L,
    ): TransportDiagnostics = TransportDiagnostics(
        starvationSilenceFrames = starvationFrames,
        seekSilenceFrames = seekFrames,
    )

    private fun diag(
        pacing: PacingDiagnostics? = pacing(elapsedMs = 5_000L),
        transport: TransportDiagnostics? = transport(),
    ): PlaybackDiagnostics = PlaybackDiagnostics(
        pacing = pacing,
        transport = transport,
    )

    @Test
    fun `null pacing returns false`() {
        val canary = DistressCanary()
        assertFalse(canary.update(diag(pacing = null)))
    }

    @Test
    fun `non-RESERVOIR strategy returns false`() {
        val canary = DistressCanary()
        val d = diag(
            pacing = pacing(
                elapsedMs = 10_000L,
                isReservoir = false,
                lateChunks = 100,
                emptyReads = 100,
            ),
        )
        assertFalse(canary.update(d))
    }

    @Test
    fun `startup window blocks distress within 2 seconds of first frame`() {
        val canary = DistressCanary()
        // First frame arrived at session-elapsed t=0, current session-elapsed t=1500ms.
        // Strong distress signals — but startup gate blocks.
        val d = diag(
            pacing = pacing(
                elapsedMs = 1_500L,
                firstFrameMs = 0L,
                lateChunks = 100,
                emptyReads = 100,
            ),
            transport = transport(starvationFrames = 1000),
        )
        assertFalse(canary.update(d))
    }

    @Test
    fun `null firstFrameArrivalMs blocks distress`() {
        val canary = DistressCanary()
        val d = diag(
            pacing = pacing(
                elapsedMs = 10_000L,
                firstFrameMs = null,
                lateChunks = 100,
                emptyReads = 100,
            ),
            transport = transport(starvationFrames = 1000),
        )
        assertFalse(canary.update(d))
    }

    @Test
    fun `single-signal distress does not fire`() {
        val canary = DistressCanary()
        // Prime: snapshot baseline at session-elapsed 5000ms (past startup).
        canary.update(diag(pacing = pacing(elapsedMs = 5_000L, firstFrameMs = 0L)))
        // At t=8000, only late_chunks delta is positive — empty_reads + starvation are zero.
        val d = diag(
            pacing = pacing(elapsedMs = 8_000L, firstFrameMs = 0L, lateChunks = 50),
            transport = transport(starvationFrames = 0),
        )
        assertFalse(canary.update(d))
    }

    @Test
    fun `all three signals firing for 3 seconds triggers distress`() {
        val canary = DistressCanary()
        // Prime: t=5000ms session-elapsed, baseline. Past startup window.
        canary.update(diag(pacing = pacing(elapsedMs = 5_000L, firstFrameMs = 0L)))
        // t=5500ms: deltas appear (signals start firing).
        val d1 = diag(
            pacing = pacing(elapsedMs = 5_500L, firstFrameMs = 0L, lateChunks = 5, emptyReads = 5),
            transport = transport(starvationFrames = 100),
        )
        assertFalse(canary.update(d1)) // not yet sustained
        // t=6500ms: deltas continue (1s sustained, not enough)
        val d2 = diag(
            pacing = pacing(elapsedMs = 6_500L, firstFrameMs = 0L, lateChunks = 10, emptyReads = 10),
            transport = transport(starvationFrames = 200),
        )
        assertFalse(canary.update(d2))
        // t=8500ms: deltas continue (3s sustained → fire)
        val d3 = diag(
            pacing = pacing(elapsedMs = 8_500L, firstFrameMs = 0L, lateChunks = 15, emptyReads = 15),
            transport = transport(starvationFrames = 300),
        )
        assertTrue(canary.update(d3))
    }

    @Test
    fun `distress clears when one signal stops`() {
        val canary = DistressCanary()
        canary.update(diag(pacing = pacing(elapsedMs = 5_000L, firstFrameMs = 0L)))
        // t=5500: deltas appear
        canary.update(
            diag(
                pacing = pacing(elapsedMs = 5_500L, firstFrameMs = 0L, lateChunks = 5, emptyReads = 5),
                transport = transport(starvationFrames = 100),
            ),
        )
        // t=8500: distress fires (3s sustained)
        assertTrue(
            canary.update(
                diag(
                    pacing = pacing(elapsedMs = 8_500L, firstFrameMs = 0L, lateChunks = 15, emptyReads = 15),
                    transport = transport(starvationFrames = 300),
                ),
            ),
        )
        // t=9000: empty_reads stops growing (delta = 0). Distress clears.
        assertFalse(
            canary.update(
                diag(
                    pacing = pacing(elapsedMs = 9_000L, firstFrameMs = 0L, lateChunks = 20, emptyReads = 15),
                    transport = transport(starvationFrames = 400),
                ),
            ),
        )
    }

    @Test
    fun `seek detection via seekSilenceFrames delta refreshes seek window`() {
        val canary = DistressCanary()
        // Prime past startup, no seek yet.
        canary.update(diag(pacing = pacing(elapsedMs = 5_000L, firstFrameMs = 0L), transport = transport(seekFrames = 0)))
        // t=10000: seek committed → seekSilenceFrames jumps. The canary detects
        // and refreshes its seek window. Even with strong distress signals it
        // returns false because the seek-detection branch returns early.
        val seekTick = diag(
            pacing = pacing(elapsedMs = 10_000L, firstFrameMs = 0L, lateChunks = 100, emptyReads = 100),
            transport = transport(starvationFrames = 1000, seekFrames = 500),
        )
        assertFalse(canary.update(seekTick))
        // t=11500: still inside the 2s seek window. Distress signals don't fire.
        val withinSeekWindow = diag(
            pacing = pacing(elapsedMs = 11_500L, firstFrameMs = 0L, lateChunks = 200, emptyReads = 200),
            transport = transport(starvationFrames = 2000, seekFrames = 500),
        )
        assertFalse(canary.update(withinSeekWindow))
    }

    @Test
    fun `seek window expires after 2 seconds and distress can fire again`() {
        val canary = DistressCanary()
        canary.update(diag(pacing = pacing(elapsedMs = 5_000L, firstFrameMs = 0L)))
        // Seek at t=10000
        canary.update(
            diag(
                pacing = pacing(elapsedMs = 10_000L, firstFrameMs = 0L),
                transport = transport(seekFrames = 500),
            ),
        )
        // t=12500ms (2.5s later): seek window expired. Re-prime baseline.
        canary.update(
            diag(
                pacing = pacing(elapsedMs = 12_500L, firstFrameMs = 0L),
                transport = transport(seekFrames = 500),
            ),
        )
        // t=13000: distress signals appear (deltas > 0)
        canary.update(
            diag(
                pacing = pacing(elapsedMs = 13_000L, firstFrameMs = 0L, lateChunks = 5, emptyReads = 5),
                transport = transport(starvationFrames = 100, seekFrames = 500),
            ),
        )
        // t=16000ms: 3s sustained → fire
        assertTrue(
            canary.update(
                diag(
                    pacing = pacing(elapsedMs = 16_000L, firstFrameMs = 0L, lateChunks = 15, emptyReads = 15),
                    transport = transport(starvationFrames = 300, seekFrames = 500),
                ),
            ),
        )
    }

    @Test
    fun `session restart auto-resets canary state`() {
        val canary = DistressCanary()
        // Prime + sustain distress on session 1
        canary.update(diag(pacing = pacing(elapsedMs = 5_000L, firstFrameMs = 0L)))
        canary.update(
            diag(
                pacing = pacing(elapsedMs = 5_500L, firstFrameMs = 0L, lateChunks = 5, emptyReads = 5),
                transport = transport(starvationFrames = 100),
            ),
        )
        assertTrue(
            canary.update(
                diag(
                    pacing = pacing(elapsedMs = 8_500L, firstFrameMs = 0L, lateChunks = 15, emptyReads = 15),
                    transport = transport(starvationFrames = 300),
                ),
            ),
        )
        // Session 2 starts: elapsedMs goes back to a small value (fresh session clock).
        // The canary detects the restart and resets internal state. The first call
        // re-snapshots baseline and returns false.
        val freshSession = diag(
            pacing = pacing(elapsedMs = 100L, firstFrameMs = null),
            transport = transport(),
        )
        assertFalse(canary.update(freshSession))
    }

    @Test
    fun `reset clears all internal state`() {
        val canary = DistressCanary()
        canary.update(diag(pacing = pacing(elapsedMs = 5_000L, firstFrameMs = 0L)))
        canary.update(
            diag(
                pacing = pacing(elapsedMs = 5_500L, firstFrameMs = 0L, lateChunks = 5, emptyReads = 5),
                transport = transport(starvationFrames = 100),
            ),
        )
        canary.reset()
        // After reset, the next call must re-snapshot baseline and return false.
        val result = canary.update(
            diag(
                pacing = pacing(elapsedMs = 5_700L, firstFrameMs = 0L, lateChunks = 10, emptyReads = 10),
                transport = transport(starvationFrames = 200),
            ),
        )
        assertFalse(result)
    }
}
