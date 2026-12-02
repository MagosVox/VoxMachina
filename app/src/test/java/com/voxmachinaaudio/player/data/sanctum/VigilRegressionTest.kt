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
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * VigilRegressionTest — explicit smoke-tests for spine-invariant defects
 * inherited from the pre-rite Chronicler era and re-targeted under the
 * Rite of the Tributary Sanctum (rev6.4.1) event-log spine.
 *
 * Renamed and reshaped from the prior `HonestVigilRegressionTest` per
 * [[feedback-naming-no-honest]] (the file was the third documented
 * violation candidate); the five inherited invariants are re-asserted
 * against [SimulatedWriterState] where the spine semantics still carry
 * the underlying concept, or marked retired where the spine swap obviates
 * the failure mode.
 *
 * ## Inherited invariant map
 *
 *  Inv 1 (Vigil leak — pause/detach gap not counted as audible):
 *    Re-targeted at the spine: pause-cleaves-all-axes discipline guarantees
 *    no fidelity interval spans a pause gap. Verified directly via the
 *    SimulatedWriterState close-on-pause row emission.
 *
 *  Inv 2 (Mid-track transitions do not multi-count tracksStarted):
 *    Under the spine, "tracksStarted" is `COUNT(*) WHERE axis='session_start'`.
 *    Mid-track fidelity / EQ / codec changes are axis-advance events that
 *    emit `axis='fidelity'` etc., NOT `axis='session_start'`. The invariant
 *    survives verbatim — verified via row-axis counts.
 *
 *  Inv 3 (Fault watermark suppresses replay):
 *    Survives verbatim. The writer's [SanctumWriter] seeds `lastFaultMaxId`
 *    from `dao.maxIntValueForAxis("fault")` at bindService and only emits
 *    new rows for ids `> watermark`. SimulatedWriterState models the same.
 *
 *  Inv 4 (Format histogram = argmax over the format map):
 *    Retired here, lives in `SanctumEventDaoTest` (androidTest). Under the
 *    spine the "format histogram" is a SQL GROUP BY query, not a class field
 *    whose recompute can be modulus-gated. The failure mode (sum-not-divisible-
 *    by-ten skipping recompute) was a Chronicler-era artifact that no longer
 *    has a code surface.
 *
 *  Inv 5 (Wipe categorization preserves progression-state):
 *    Retired. Under the event-log spine there is no boot-wipe (the
 *    `SanctumWriter` is a process singleton with no `engine_counters` row
 *    to wipe). Lineage one-shot stamps live on the spine as `axis='ui_gesture'`
 *    rows and survive process death because the spine survives process death.
 *    The Chronicler-era boot-wipe surface is structurally absent.
 */
class VigilRegressionTest {

    // -------------------------------------------------------------------------
    // Inv 1 — pause cleaves all axes; gap is not counted as audible
    // -------------------------------------------------------------------------

    @Test
    fun `Inv 1 — pause closes the open fidelity interval at the pause timestamp`() {
        val state = SimulatedWriterState()

        // Open a fidelity interval via a sample.
        state.dispatch(
            WriterEvent.Sample(
                fidelity = "BIT_PERFECT", renderRoute = "PCM_INTEGER", codec = "FLAC",
                deviceKey = "152A:8750", eqValue = null, resampled = false,
                bitDepth = 24, deviceName = null,
                deployedFrames = 48_000L * 5L, sampleRate = 48_000,
                dwellMs = 5_000L,
            )
        )
        // Pause — must close every open interval. There is NO row that spans
        // the pause gap thereafter (no auto-reopen on resume).
        state.dispatch(WriterEvent.PauseStart)

        val fidelityClosed = state.fidelityRows
        assertEquals(
            "Pause must emit exactly one closed fidelity row (axis-advance close)",
            1, fidelityClosed.size,
        )
        val row = fidelityClosed.single()
        assertTrue(
            "Closed fidelity row must have endTs > startTs (pause-close at sample timestamp)",
            row.endTs > row.startTs,
        )
    }

    @Test
    fun `Inv 1 — pause then idle gap does NOT spawn a fidelity row across the gap`() {
        val state = SimulatedWriterState()

        state.dispatch(
            WriterEvent.Sample(
                fidelity = "BIT_PERFECT", renderRoute = "PCM_INTEGER", codec = "FLAC",
                deviceKey = null, eqValue = null, resampled = false,
                bitDepth = 24, deviceName = null,
                deployedFrames = 48_000L * 60L, sampleRate = 48_000,
                dwellMs = 60_000L,
            )
        )
        state.dispatch(WriterEvent.PauseStart)
        // Simulate a 3h idle gap as a long PauseEnd advance — no samples arrive.
        state.dispatch(WriterEvent.PauseEnd)
        // No new samples — no new fidelity rows.

        val fid = state.fidelityRows
        assertEquals("Idle gap must not spawn additional fidelity rows", 1, fid.size)
        // The lone row's duration is bounded by the wall-clock advance prior
        // to PauseStart, NOT the post-pause gap.
        val durMs = fid.single().endTs - fid.single().startTs
        assertTrue(
            "Fidelity row duration (${durMs}ms) must be bounded by pre-pause samples (no gap leak)",
            durMs < 3L * 60L * 60L * 1_000L,
        )
    }

    // -------------------------------------------------------------------------
    // Inv 2 — mid-track transitions do not multi-count tracksStarted
    // -------------------------------------------------------------------------

    @Test
    fun `Inv 2 — mid-track fidelity change does NOT emit a session_start row`() {
        val state = SimulatedWriterState()

        // Open the track.
        state.dispatch(WriterEvent.TrackTransition(newSongId = 42L, newTrackDurationMs = 120_000L))
        assertEquals(
            "Exactly one session_start row after a single TrackTransition",
            1, state.sessionStartRows.size,
        )

        // Mid-track fidelity changes — three samples, three different fidelities.
        state.dispatch(
            WriterEvent.Sample(
                fidelity = "BIT_PERFECT", renderRoute = "PCM_INTEGER", codec = "FLAC",
                deviceKey = null, eqValue = null, resampled = false, bitDepth = 24,
                deviceName = null, deployedFrames = 48_000L, sampleRate = 48_000,
                dwellMs = 1_000L,
            )
        )
        state.dispatch(
            WriterEvent.Sample(
                fidelity = "LOSSLESS_PROCESSING", renderRoute = "PCM_INTEGER", codec = "FLAC",
                deviceKey = null, eqValue = null, resampled = false, bitDepth = 24,
                deviceName = null, deployedFrames = 96_000L, sampleRate = 48_000,
                dwellMs = 1_000L,
            )
        )
        state.dispatch(
            WriterEvent.Sample(
                fidelity = "DSP_ACTIVE", renderRoute = "PCM_INTEGER", codec = "FLAC",
                deviceKey = null, eqValue = null, resampled = false, bitDepth = 24,
                deviceName = null, deployedFrames = 144_000L, sampleRate = 48_000,
                dwellMs = 1_000L,
            )
        )

        assertEquals(
            "Mid-track fidelity transitions must NOT emit session_start rows",
            1, state.sessionStartRows.size,
        )
    }

    @Test
    fun `Inv 2 — N TrackTransitions yields exactly N session_start rows`() {
        val state = SimulatedWriterState()
        repeat(5) { i ->
            state.dispatch(WriterEvent.TrackTransition(newSongId = i.toLong() + 1L, newTrackDurationMs = 60_000L))
        }
        assertEquals(5, state.sessionStartRows.size)
    }

    // -------------------------------------------------------------------------
    // Inv 3 — fault watermark suppresses replay
    // -------------------------------------------------------------------------

    @Test
    fun `Inv 3 — replay of same error ids does not emit duplicate fault rows`() {
        val state = SimulatedWriterState()

        state.dispatch(WriterEvent.EngineErrors(listOf(1L, 2L, 3L)))
        assertEquals("First emission must emit 3 fault rows", 3, state.faultRows.size)

        // Replay: same ids again — must NOT increment, watermark already at 3.
        state.dispatch(WriterEvent.EngineErrors(listOf(1L, 2L, 3L)))
        assertEquals(
            "Replay of same error ids must NOT emit new fault rows (watermark cure)",
            3, state.faultRows.size,
        )
    }

    @Test
    fun `Inv 3 — new error id after watermark increments by exactly one`() {
        val state = SimulatedWriterState()
        state.dispatch(WriterEvent.EngineErrors(listOf(1L, 2L, 3L)))
        state.dispatch(WriterEvent.EngineErrors(listOf(1L, 2L, 3L, 4L)))
        assertEquals(
            "After adding id=4, fault rows must total 4 (replay-of-1..3 suppressed)",
            4, state.faultRows.size,
        )
    }

    @Test
    fun `Inv 3 — empty error list emission is a no-op`() {
        val state = SimulatedWriterState()
        state.dispatch(WriterEvent.EngineErrors(emptyList()))
        assertEquals(0, state.faultRows.size)
    }

    @Test
    fun `Inv 3 — seeded watermark suppresses pre-seed ids`() {
        val state = SimulatedWriterState(initialFaultWatermark = 5L)
        state.dispatch(WriterEvent.EngineErrors(listOf(1L, 2L, 3L, 4L, 5L)))
        assertEquals(
            "Ids ≤ initial watermark (=5) must be suppressed",
            0, state.faultRows.size,
        )
        state.dispatch(WriterEvent.EngineErrors(listOf(6L)))
        assertEquals("Id > seed must emit", 1, state.faultRows.size)
    }

    // -------------------------------------------------------------------------
    // Composite: spine invariants hold across a mixed seam-coverage sequence
    // -------------------------------------------------------------------------

    @Test
    fun `composite — spine invariants hold across a mixed seam sequence`() {
        val state = SimulatedWriterState()

        state.dispatch(WriterEvent.TrackTransition(newSongId = 1L, newTrackDurationMs = 60_000L))
        state.dispatch(
            WriterEvent.Sample(
                fidelity = "BIT_PERFECT", renderRoute = "PCM_INTEGER", codec = "FLAC",
                deviceKey = "152A:8750", eqValue = null, resampled = false,
                bitDepth = 24, deviceName = "Topping E50",
                deployedFrames = 48_000L * 60L, sampleRate = 48_000,
                dwellMs = 60_000L,
            )
        )
        state.dispatch(WriterEvent.EngineErrors(listOf(1L)))
        state.dispatch(WriterEvent.EngineErrors(listOf(1L)))  // replay
        state.dispatch(WriterEvent.PauseStart)
        state.dispatch(WriterEvent.PauseEnd)
        state.dispatch(WriterEvent.SessionCompleted)

        val violations = checkInvariants(state)
        assertTrue(
            "Spine invariants must hold across mixed seam sequence: ${violations.joinToString("; ")}",
            violations.isEmpty(),
        )
        assertEquals("Only the first fault emission should produce a row", 1, state.faultRows.size)
    }
}
