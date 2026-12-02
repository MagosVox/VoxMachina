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

package com.voxmachinaaudio.player.data.sanctum

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * SanctumWriter unit tests — exercised against [SimulatedWriterState], a
 * faithful pure-function analog of the live writer's WriterState machine.
 *
 * **Approach rationale.** The live [SanctumWriter] is a process-singleton
 * whose only public seam is `bindEngine(engine: PlaybackEngine)`, which
 * spawns four collector coroutines on a process-lifetime SupervisorJob
 * scope. Exercising it in isolation requires either (a) building a
 * full FakePlaybackEngine + runTest harness OR (b) constructing a pure
 * analog of the question handlers and asserting against the same logic.
 *
 * Per [[feedback-no-async-integration-tests-for-diagnostic-ui]] (UI state
 * machines observing session lifecycle StateFlows are flaky-by-design
 * across runTest/Turbine timing choices), this suite chooses (b). The
 * [SimulatedWriterState] in [SanctumPropertyTestHarness] mirrors
 * [SanctumWriter.WriterState] handler-for-handler: per-axis open intervals,
 * per-session BP/Convolver flags, fault watermark, drain-swap memo,
 * 45s-forgiveness gate with the `audibleMs > 0L` third conjunct, pause-
 * cleaves-all-axes discipline. Any drift between the live writer and the
 * simulator would surface as a property-test invariant violation in
 * [SanctumInvariantPropertyTest].
 *
 * **Coverage map** (each maps to a deliverable from the campaign doc rev6.4.1
 * §Gates → G4):
 *  - Per-axis no-op on unchanged values
 *  - Track-transition emission (session_start + qualified session row)
 *  - Qualified-engagement gate boundary (45s edge + audibleMs > 0L conjunct)
 *  - Pause-cleaves-all-axes discipline + no-auto-reopen on resume
 *  - Fault watermark seed + monotonic suppression
 *  - Per-session bitmask flag accumulation (BP_PURE, CONVOLVER) and reset
 *  - In-memory open-interval discipline (close-row endTs > startTs)
 *  - Drain-swap memo defense (onTrackEnded reads the per-sample memo)
 *  - Session-completed memo reset symmetry
 */
class SanctumWriterTest {

    private fun bpFlacSample(
        dwellMs: Long = 1_000L,
        deployedFrames: Long = 48_000L,
        sampleRate: Int = 48_000,
        deviceKey: String? = null,
        convolverActive: Boolean = false,
        bitDepth: Int? = 24,
        fidelity: String? = "BIT_PERFECT",
    ) = WriterEvent.Sample(
        fidelity = fidelity, renderRoute = "PCM_INTEGER", codec = "FLAC",
        deviceKey = deviceKey, eqValue = null, resampled = false,
        bitDepth = bitDepth, deviceName = null,
        convolverActive = convolverActive,
        deployedFrames = deployedFrames, sampleRate = sampleRate,
        dwellMs = dwellMs,
    )

    // ── Per-axis no-op on unchanged values ──

    @Test
    fun `per-axis no-op produces one fidelity row on first emission and none on identical follow-ups`() {
        val state = SimulatedWriterState()
        repeat(5) { state.dispatch(bpFlacSample()) }
        // No transitions yet — only the initial OPEN of each axis. NO closed
        // row should have been emitted because no axis value changed.
        assertEquals(
            "Identical samples must not emit per-axis rows (no-op-on-unchanged)",
            0, state.fidelityRows.size,
        )
        // A change-then-back-to-original produces TWO rows (close-of-orig + close-of-new).
        state.dispatch(bpFlacSample(fidelity = "LOSSLESS_PROCESSING"))
        state.dispatch(bpFlacSample(fidelity = "BIT_PERFECT"))
        assertEquals(
            "Two fidelity changes must emit two closed rows",
            2, state.fidelityRows.size,
        )
    }

    // ── Track transition emission ──

    @Test
    fun `track transition emits a session_start row`() {
        val state = SimulatedWriterState()
        state.dispatch(WriterEvent.TrackTransition(newSongId = 1L, newTrackDurationMs = 120_000L))
        assertEquals(1, state.sessionStartRows.size)
    }

    @Test
    fun `qualified track at transition emits axis='session' value='whole_track' row`() {
        val state = SimulatedWriterState()
        // Track 1: 60s long, played 60s @ 48k = 2_880_000 deployed frames → audibleMs=60_000.
        // Threshold = 60_000 - 45_000 = 15_000; 60_000 >= 15_000 → qualifies.
        state.dispatch(WriterEvent.TrackTransition(newSongId = 1L, newTrackDurationMs = 60_000L))
        state.dispatch(
            bpFlacSample(deployedFrames = 48_000L * 60L, sampleRate = 48_000, dwellMs = 60_000L)
        )
        state.dispatch(WriterEvent.TrackTransition(newSongId = 2L, newTrackDurationMs = 60_000L))
        assertEquals(
            "Qualified track must emit exactly one 'whole_track' row",
            1, state.sessionRows.size,
        )
    }

    // ── Qualified-engagement gate boundary ──

    @Test
    fun `gate qualifies when audibleMs equals trackDurMs minus 45000 (boundary inclusive)`() {
        val state = SimulatedWriterState()
        val trackDurMs = 120_000L
        val audibleMs = trackDurMs - 45_000L  // 75_000ms — boundary inclusive

        state.dispatch(WriterEvent.TrackTransition(newSongId = 1L, newTrackDurationMs = trackDurMs))
        state.dispatch(
            bpFlacSample(
                deployedFrames = 48_000L * audibleMs / 1000L,
                sampleRate = 48_000,
                dwellMs = audibleMs,
            )
        )
        state.dispatch(WriterEvent.SessionCompleted)
        assertEquals(
            "audibleMs == trackDurMs - 45_000 must qualify (boundary inclusive)",
            1, state.sessionRows.size,
        )
    }

    @Test
    fun `gate rejects when audibleMs is one ms below trackDurMs minus 45000`() {
        val state = SimulatedWriterState()
        val trackDurMs = 120_000L
        // 1ms below boundary: 74_999ms. Need integer-frame arithmetic to drop below.
        val audibleMs = trackDurMs - 45_001L

        state.dispatch(WriterEvent.TrackTransition(newSongId = 1L, newTrackDurationMs = trackDurMs))
        state.dispatch(
            bpFlacSample(
                // 74_999 ms @ 48k sr = 3_599_952 frames → /48 = 74_999 ms exactly.
                deployedFrames = 48L * audibleMs,
                sampleRate = 48_000,
                dwellMs = audibleMs,
            )
        )
        state.dispatch(WriterEvent.SessionCompleted)
        assertEquals(
            "1ms below boundary must reject",
            0, state.sessionRows.size,
        )
    }

    @Test
    fun `gate fallthrough — trackDurMs zero produces no row`() {
        val state = SimulatedWriterState()
        state.dispatch(WriterEvent.TrackTransition(newSongId = 1L, newTrackDurationMs = 0L))
        state.dispatch(bpFlacSample(deployedFrames = 48_000L * 60L, sampleRate = 48_000, dwellMs = 60_000L))
        state.dispatch(WriterEvent.SessionCompleted)
        assertEquals(
            "trackDurMs == 0 must produce no row (transparent fallthrough)",
            0, state.sessionRows.size,
        )
    }

    @Test
    fun `short-track edge — 30s track with any nonzero play qualifies`() {
        val state = SimulatedWriterState()
        val trackDurMs = 30_000L
        state.dispatch(WriterEvent.TrackTransition(newSongId = 1L, newTrackDurationMs = trackDurMs))
        // 1ms audible — threshold = -15_000, 1 >= -15_000 = true; audibleMs>0 conjunct holds.
        state.dispatch(bpFlacSample(deployedFrames = 48L, sampleRate = 48_000, dwellMs = 1L))
        state.dispatch(WriterEvent.SessionCompleted)
        assertEquals("30s track + 1ms play must qualify (short-track edge)", 1, state.sessionRows.size)
    }

    @Test
    fun `short-track zero-frame edge — third conjunct excludes audibleMs equals zero`() {
        val state = SimulatedWriterState()
        val trackDurMs = 30_000L
        state.dispatch(WriterEvent.TrackTransition(newSongId = 1L, newTrackDurationMs = trackDurMs))
        // Zero deployed frames → audibleMs = 0. Third conjunct (audibleMs > 0L) excludes.
        state.dispatch(bpFlacSample(deployedFrames = 0L, sampleRate = 48_000, dwellMs = 1_000L))
        state.dispatch(WriterEvent.SessionCompleted)
        assertEquals("30s track + zero frames must reject (audibleMs>0 conjunct)", 0, state.sessionRows.size)
    }

    // ── Pause-cleaves-all-axes discipline ──

    @Test
    fun `pause emits close rows for every open axis at pause timestamp`() {
        val state = SimulatedWriterState()
        state.dispatch(bpFlacSample(deviceKey = "152A:8750", dwellMs = 5_000L))

        // Five axes opened by the sample: fidelity, render_route, codec, device, bitdepth.
        // (eq=null, resampled=null/false, device_name=null → not opened.)
        state.dispatch(WriterEvent.PauseStart)

        val closed = state.emittedRows.filter { it.endTs > it.startTs }
        val closedAxes = closed.map { it.axis }.toSet()
        assertTrue("fidelity must close on pause", "fidelity" in closedAxes)
        assertTrue("render_route must close on pause", "render_route" in closedAxes)
        assertTrue("codec must close on pause", "codec" in closedAxes)
        assertTrue("device must close on pause", "device" in closedAxes)
        assertTrue("bitdepth must close on pause", "bitdepth" in closedAxes)
    }

    @Test
    fun `resume does NOT auto-reopen axes`() {
        val state = SimulatedWriterState()
        state.dispatch(bpFlacSample(deviceKey = "152A:8750", dwellMs = 5_000L))
        state.dispatch(WriterEvent.PauseStart)
        val rowsAfterPause = state.emittedRows.size
        state.dispatch(WriterEvent.PauseEnd)
        // No new rows — axes do not auto-reopen.
        assertEquals(
            "PauseEnd must not emit any new rows (no auto-reopen)",
            rowsAfterPause, state.emittedRows.size,
        )
    }

    // ── Fault watermark ──

    @Test
    fun `fault watermark seed suppresses pre-seed ids`() {
        val state = SimulatedWriterState(initialFaultWatermark = 100L)
        state.dispatch(WriterEvent.EngineErrors(listOf(50L, 75L, 100L)))
        assertEquals("Ids <= seed must be suppressed", 0, state.faultRows.size)
        state.dispatch(WriterEvent.EngineErrors(listOf(101L)))
        assertEquals(1, state.faultRows.size)
    }

    @Test
    fun `fault watermark is monotonic — rebind replay suppressed`() {
        val state = SimulatedWriterState()
        state.dispatch(WriterEvent.EngineErrors(listOf(1L, 2L, 3L)))
        assertEquals(3, state.faultRows.size)
        // Replay same ids (rebind StateFlow snapshot) — must NOT increment.
        state.dispatch(WriterEvent.EngineErrors(listOf(1L, 2L, 3L)))
        assertEquals(3, state.faultRows.size)
    }

    // ── Per-session bitmask flag accumulation ──

    @Test
    fun `bpPureThisSession flips false on non-BP fidelity sample`() {
        val state = SimulatedWriterState()
        state.dispatch(WriterEvent.TrackTransition(newSongId = 1L, newTrackDurationMs = 60_000L))
        assertTrue("Initial bpPure must be true after track open", state.currentBpPureFlag)
        state.dispatch(bpFlacSample(fidelity = "LOSSLESS_PROCESSING"))
        assertFalse("bpPure must flip false on non-BP fidelity", state.currentBpPureFlag)
    }

    @Test
    fun `bpPureThisSession remains true through BIT_PERFECT and DIGITALLY_ATTENUATED only`() {
        val state = SimulatedWriterState()
        state.dispatch(WriterEvent.TrackTransition(newSongId = 1L, newTrackDurationMs = 60_000L))
        state.dispatch(bpFlacSample(fidelity = "BIT_PERFECT"))
        state.dispatch(bpFlacSample(fidelity = "DIGITALLY_ATTENUATED"))
        assertTrue(
            "BP_PURE preserves under BIT_PERFECT + DIGITALLY_ATTENUATED",
            state.currentBpPureFlag,
        )
    }

    @Test
    fun `convolverEverThisSession flips true on convolverActive sample`() {
        val state = SimulatedWriterState()
        state.dispatch(WriterEvent.TrackTransition(newSongId = 1L, newTrackDurationMs = 60_000L))
        assertFalse("Initial convolver must be false after track open", state.currentConvolverFlag)
        state.dispatch(bpFlacSample(convolverActive = true))
        assertTrue("Convolver flips true on convolver-active sample", state.currentConvolverFlag)
    }

    @Test
    fun `per-session flags reset at onTrackTransition`() {
        val state = SimulatedWriterState()
        state.dispatch(WriterEvent.TrackTransition(newSongId = 1L, newTrackDurationMs = 60_000L))
        state.dispatch(bpFlacSample(fidelity = "LOSSLESS_PROCESSING", convolverActive = true))
        assertFalse(state.currentBpPureFlag)
        assertTrue(state.currentConvolverFlag)
        state.dispatch(WriterEvent.TrackTransition(newSongId = 2L, newTrackDurationMs = 60_000L))
        assertTrue("bpPure must reset on TrackTransition", state.currentBpPureFlag)
        assertFalse("convolverEver must reset on TrackTransition", state.currentConvolverFlag)
    }

    @Test
    fun `per-session flags clean before next track after SessionCompleted + TrackTransition`() {
        val state = SimulatedWriterState()
        state.dispatch(WriterEvent.TrackTransition(newSongId = 1L, newTrackDurationMs = 60_000L))
        state.dispatch(bpFlacSample(fidelity = "LOSSLESS_PROCESSING", convolverActive = true))
        state.dispatch(WriterEvent.SessionCompleted)
        // SessionCompleted resets memo + open intervals + currentTrack, but NOT the
        // BP / convolver flags themselves. Those flags are reset by the SUBSEQUENT
        // TrackTransition below (which opens the next track). The invariant under
        // test is "flags are clean before the next track's first sample" — the
        // composition of [SessionCompleted, TrackTransition] satisfies it.
        state.dispatch(WriterEvent.TrackTransition(newSongId = 2L, newTrackDurationMs = 60_000L))
        assertTrue(
            "bpPure must be clean before next track's first sample",
            state.currentBpPureFlag,
        )
        assertFalse(
            "convolverEver must be clean before next track's first sample",
            state.currentConvolverFlag,
        )
    }

    // ── Session row bitmask reflects flag state at emission ──

    @Test
    fun `session row intValue records BP_PURE and CONVOLVER bits set on qualified close`() {
        val state = SimulatedWriterState()
        state.dispatch(WriterEvent.TrackTransition(newSongId = 1L, newTrackDurationMs = 60_000L))
        state.dispatch(
            bpFlacSample(
                fidelity = "BIT_PERFECT", convolverActive = true,
                deployedFrames = 48_000L * 60L, sampleRate = 48_000, dwellMs = 60_000L,
            )
        )
        state.dispatch(WriterEvent.SessionCompleted)
        val sessionRow = state.sessionRows.single()
        val attrs = sessionRow.intValue ?: -1L
        assertEquals(
            "Both BP_PURE_BIT + CONVOLVER_BIT must be set",
            BP_PURE_BIT or CONVOLVER_BIT, attrs,
        )
    }

    @Test
    fun `session row intValue records only BP_PURE when convolver inactive`() {
        val state = SimulatedWriterState()
        state.dispatch(WriterEvent.TrackTransition(newSongId = 1L, newTrackDurationMs = 60_000L))
        state.dispatch(
            bpFlacSample(
                fidelity = "BIT_PERFECT", convolverActive = false,
                deployedFrames = 48_000L * 60L, sampleRate = 48_000, dwellMs = 60_000L,
            )
        )
        state.dispatch(WriterEvent.SessionCompleted)
        val attrs = state.sessionRows.single().intValue ?: -1L
        assertEquals(BP_PURE_BIT, attrs)
    }

    // ── In-memory open-interval discipline ──

    @Test
    fun `every emitted closed row has endTs strictly greater than startTs`() {
        val state = SimulatedWriterState()
        state.dispatch(bpFlacSample(dwellMs = 2_000L))
        state.dispatch(bpFlacSample(fidelity = "DSP_ACTIVE", dwellMs = 2_000L))
        state.dispatch(bpFlacSample(fidelity = "BIT_PERFECT", dwellMs = 2_000L))
        for (row in state.fidelityRows) {
            assertTrue(
                "closed row endTs=${row.endTs} must be > startTs=${row.startTs}",
                row.endTs > row.startTs,
            )
        }
    }

    // ── Drain-swap memo defense (P0-1) ──

    @Test
    fun `onTrackTransition reads from the per-sample memo, not the post-transition fallback`() {
        val state = SimulatedWriterState()

        // Track 1 plays full duration; the memo holds its deployed frames at
        // the moment the next TrackTransition fires. If the writer reads the
        // post-reset fallback (zero deployed frames), the qualified session
        // row is dropped — the memo defends against the engine's pacing reset
        // racing onto the writer dispatcher.
        state.dispatch(WriterEvent.TrackTransition(newSongId = 1L, newTrackDurationMs = 60_000L))
        state.dispatch(
            bpFlacSample(
                deployedFrames = 48_000L * 60L, sampleRate = 48_000, dwellMs = 60_000L,
            )
        )
        // memo now holds 2_880_000 frames @ 48k.
        assertEquals(48_000L * 60L, state.currentDeployedFramesMemo)

        // Track transition: onTrackEnded must read the memo (full duration)
        // and emit a qualified session row. If it instead read post-reset
        // fallback (0), no row would be emitted.
        state.dispatch(WriterEvent.TrackTransition(newSongId = 2L, newTrackDurationMs = 60_000L))
        assertEquals(
            "Memo must drive the gate; transition-time fallback would drop the row",
            1, state.sessionRows.size,
        )
        // And after transition, memo is reset for the new track.
        assertEquals(
            "Memo must reset to 0 after onTrackEnded reads it",
            0L, state.currentDeployedFramesMemo,
        )
    }

    // ── Session-completed memo reset symmetry (P1) ──

    @Test
    fun `onSessionCompleted resets memo so next session's first onTrackEnded does NOT inherit it`() {
        val state = SimulatedWriterState()

        // First session — fully played track.
        state.dispatch(WriterEvent.TrackTransition(newSongId = 1L, newTrackDurationMs = 60_000L))
        state.dispatch(
            bpFlacSample(deployedFrames = 48_000L * 60L, sampleRate = 48_000, dwellMs = 60_000L)
        )
        state.dispatch(WriterEvent.SessionCompleted)
        // After SessionCompleted: memo must be reset to 0 (fixup-3 symmetry).
        assertEquals(
            "Memo must reset after SessionCompleted",
            0L, state.currentDeployedFramesMemo,
        )
        val sessionsAfterFirst = state.sessionRows.size

        // New session — open a track but cut it short (no samples reach the writer
        // before transition / completion). Memo is still 0; onTrackEnded falls
        // through (no sample rate → returns early).
        state.dispatch(WriterEvent.TrackTransition(newSongId = 2L, newTrackDurationMs = 60_000L))
        state.dispatch(WriterEvent.SessionCompleted)
        assertEquals(
            "Without samples on the new session, no row may be emitted (no memo leak from prior session)",
            sessionsAfterFirst, state.sessionRows.size,
        )
    }

    // ── Composite sanity: full play through a track produces the expected three rows ──

    @Test
    fun `full track playback produces session_start plus session whole_track plus the fidelity close`() {
        val state = SimulatedWriterState()
        state.dispatch(WriterEvent.TrackTransition(newSongId = 1L, newTrackDurationMs = 60_000L))
        state.dispatch(
            bpFlacSample(
                deployedFrames = 48_000L * 60L, sampleRate = 48_000, dwellMs = 60_000L,
            )
        )
        state.dispatch(WriterEvent.SessionCompleted)

        assertEquals(1, state.sessionStartRows.size)
        assertEquals(1, state.sessionRows.size)
        assertNotNull(state.fidelityRows.firstOrNull())
    }

    @Test
    fun `no fault row emits when EngineErrors list is empty`() {
        val state = SimulatedWriterState()
        state.dispatch(WriterEvent.EngineErrors(emptyList()))
        assertNull(state.faultRows.firstOrNull())
    }
}
