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

package com.voxmachinaaudio.player.ui.screens

import com.voxmachinaaudio.player.audio.SyncType
import com.voxmachinaaudio.player.audio.TransportConfig
import com.voxmachinaaudio.player.audio.UsbSpeedClass
import com.voxmachinaaudio.player.audio.diagnostics.EngineDiagnosticsPublisher
import com.voxmachinaaudio.player.audio.diagnostics.PacingDiagnostics
import com.voxmachinaaudio.player.audio.diagnostics.SessionStartPhase
import com.voxmachinaaudio.player.engine.session.SetCurWitness
import com.voxmachinaaudio.player.engine.session.SetCurWitnessRead
import com.voxmachinaaudio.player.engine.session.SetCurWitnessVerdict
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Rite of the Reported Rate (G1) — chain-level proof of the Advanced Diagnostics rate-witness
 * row. [AdvancedDiagnosticsScreenRateWitnessRowTest] pins [selectRateWitnessRow] over
 * hand-fed arguments; this class drives the REAL [EngineDiagnosticsPublisher] through the
 * session life (`markSessionStarting` -> `setStaticTier` -> `updatePeriodicTier` ->
 * `recordSetCurWitness` -> `resetSession`) and reads the row through [rateWitnessRowFor],
 * the very adapter the screen's call site invokes. A publisher change that moves
 * `transportConfig`, `pacing` or the start phase out from under the selector's inputs fails
 * here, where the hand-fed cells cannot see it.
 *
 * Campaign document: `memory/completed/campaign_rite_of_the_reported_rate.md`.
 *
 * That the call site invokes [rateWitnessRowFor] (and nothing else) is pinned textually in
 * [com.voxmachinaaudio.player.engine.session.ReportedRateSourceGrepTest].
 */
class AdvancedDiagnosticsScreenRateWitnessRowChainTest {

    private fun witness(requested: Int) = SetCurWitness(
        requestedRateHz = requested,
        setCurRc = 3,
        setCurElapsedMs = 3L,
        settleMs = 50L,
        budgetMs = SetCurWitness.READ_SERIES_BUDGET_MS,
        intervalMs = SetCurWitness.READ_SERIES_INTERVAL_MS,
        reads = listOf(SetCurWitnessRead(rawHz = requested, elapsedMs = 1L, atMs = 0L)),
        verdict = SetCurWitnessVerdict.Verified,
    )

    private fun transportConfig() = TransportConfig(
        alternateSetting = 1,
        endpointAddress = 0x01,
        feedbackEndpointAddress = 0,
        usbSpeedClass = UsbSpeedClass.HIGH,
        syncType = SyncType.ASYNCHRONOUS,
        maxPacketSize = 388,
        bytesPerFrame = 8,
        endpointInterval = 1,
        packetRateHz = 8000,
        nominalPacketLengthBytes = 384,
    )

    private fun pacing(setCurWitness: SetCurWitness?) = PacingDiagnostics(
        framesEmitted = 0L, targetFrames = 0L, elapsedMs = 0L,
        framesPerChunk = 0, driftNs = 0L, peakDriftNs = 0L,
        peakPositiveDriftNs = 0L, positiveDriftOver250usCount = 0L,
        positiveDriftOver500usCount = 0L, positiveDriftOver1msCount = 0L,
        positiveDriftOver2msCount = 0L, lateChunkCount = 0L,
        emptyReadCount = 0L, firstFrameArrivalMs = null, preRollFrames = 0L,
        sessionThreadPriority = 0, wakeLockHeld = false,
        setCurWitness = setCurWitness,
    )

    private fun EngineDiagnosticsPublisher.adopt() = setStaticTier(
        source = null,
        render = null,
        device = null,
        resamplerConfig = null,
        transportConfig = transportConfig(),
    )

    /**
     * TA1: drives the REAL [EngineDiagnosticsPublisher] through `recordSetCurWitness` ->
     *   `markSessionStarting` -> `setStaticTier` (real TransportConfig) -> `updatePeriodicTier`
     *   -> `recordSetCurWitness` -> `resetSession`, and at each state asserts the row
     *   [rateWitnessRowFor] returns ("Last Witness" newest -> null at STARTING -> null once
     *   adopted -> "Rate Witness" live -> "Last Witness" with the recorded witness) and the
     *   final history `[earlier, current]`.
     * TA2: across a whole track the listener sees the previous outcome under the label
     *   "Last Witness" with no track playing, nothing while the next session connects, this
     *   session's own outcome under the label "Rate Witness" while it plays, and that outcome
     *   under the label "Last Witness" once it ends --
     *   never a stale outcome presented as the live record -- in the ordinary order of events;
     *   the first of the two declared exceptions is shown in the last test of this file.
     * TA3: `diag.T3` / `diag.U1` (the `setCurWitnessHistory` entry and its Rate Witness row
     *   gate in `diagnostic_surface_charter_decisions.md`): the row reads the real publisher's
     *   `transportConfig`, `pacing`, start phase and history.
     */
    @Test
    fun `the row follows the published session life from retained record to live record and back`() {
        val publisher = EngineDiagnosticsPublisher()
        val earlier = witness(requested = 44_100)
        val current = witness(requested = 96_000)

        // Pre-dispatch: no session adopted, one retained record from an earlier session.
        publisher.recordSetCurWitness(earlier)
        var diag = publisher.diagnostics.value
        assertEquals(SessionStartPhase.IDLE, diag.sessionStartPhase)
        assertEquals("Last Witness", rateWitnessRowFor(diag)?.first)
        assertEquals(earlier, rateWitnessRowFor(diag)?.second)

        // StartTrack dispatched: a start is in flight -> the retained record is withheld.
        publisher.markSessionStarting()
        diag = publisher.diagnostics.value
        assertEquals(SessionStartPhase.STARTING, diag.sessionStartPhase)
        assertNull("STARTING before adoption", rateWitnessRowFor(diag))

        // Adopted: phase back to IDLE, pacing still null, transportConfig published. The
        // SET_CUR / settle / read-series window -- the retained record must stay withheld.
        publisher.adopt()
        diag = publisher.diagnostics.value
        assertEquals(SessionStartPhase.IDLE, diag.sessionStartPhase)
        assertNull(diag.pacing)
        assertNotNull("setStaticTier publishes transportConfig at adoption", diag.transportConfig)
        assertNull("adopted, pacing not yet published", rateWitnessRowFor(diag))

        // First periodic snapshot carrying the UAC1 record: the live label.
        publisher.updatePeriodicTier(transport = null, pacing = pacing(current))
        diag = publisher.diagnostics.value
        assertEquals("Rate Witness", rateWitnessRowFor(diag)?.first)
        assertEquals(current, rateWitnessRowFor(diag)?.second)

        // Terminal append while pacing is still published: the live record still wins.
        publisher.recordSetCurWitness(current)
        diag = publisher.diagnostics.value
        assertEquals("Rate Witness", rateWitnessRowFor(diag)?.first)
        assertEquals(current, rateWitnessRowFor(diag)?.second)

        // Teardown: the live record goes with pacing; the retained one is shown, newest.
        publisher.resetSession()
        diag = publisher.diagnostics.value
        assertNull("resetSession nulls transportConfig", diag.transportConfig)
        assertNull("resetSession nulls pacing", diag.pacing)
        assertEquals("Last Witness", rateWitnessRowFor(diag)?.first)
        assertEquals(current, rateWitnessRowFor(diag)?.second)
        assertEquals(listOf(earlier, current), diag.setCurWitnessHistory)
    }

    /**
     * TA1: after a full life (record appended, session reset), calls `markSessionStarting` (the
     *   next track's StartTrack dispatch) and then `resetSession()` (the OLD session's cleanup
     *   clearing STARTING during a skip-track open), asserting [rateWitnessRowFor] returns
     *   "Last Witness" with the recorded witness.
     * TA2: when the listener skips a track, the Advanced Diagnostics may truthfully show the
     *   previous session's outcome as "Last Witness" until the next track's session connects,
     *   in the ordinary order of events -- never the live label; the first of the two declared
     *   exceptions is shown in the last test of this file.
     * TA3: `diag.T3` / `diag.U1` row gate ("IDLE as published"): the old session's
     *   `resetSession()` clears STARTING during a skip-track open, so the retained record is
     *   what the gate shows until the next adoption; the withdrawal at adoption is asserted in
     *   the first test of this file.
     */
    @Test
    fun `a skip-track open shows the retained record once the old session's cleanup has run`() {
        val publisher = EngineDiagnosticsPublisher()
        val earlier = witness(requested = 44_100)
        val current = witness(requested = 96_000)

        // A full life: an earlier record, then this session's record appended, session torn down.
        publisher.recordSetCurWitness(earlier)
        publisher.adopt()
        publisher.updatePeriodicTier(transport = null, pacing = pacing(current))
        publisher.recordSetCurWitness(current)
        publisher.resetSession()

        // Skip: the next StartTrack is dispatched, then the OLD session's cleanup runs.
        publisher.markSessionStarting()
        publisher.resetSession()
        val diag = publisher.diagnostics.value
        assertEquals("the old session's resetSession clears STARTING", SessionStartPhase.IDLE, diag.sessionStartPhase)
        assertEquals("Last Witness", rateWitnessRowFor(diag)?.first)
        assertEquals("the newest retained record", current, rateWitnessRowFor(diag)?.second)
    }

    /**
     * TA1: the collector race through the REAL [EngineDiagnosticsPublisher], in the order the
     *   publisher's writers are called in production (`SessionLifecycleManager` collector ->
     *   `finally` append -> `cleanupSessionState` reset): `setStaticTier` (adoption),
     *   `updatePeriodicTier` carrying a record W, `recordSetCurWitness(W)` (the session's
     *   `finally` appends it), then `resetSession()`, then `updatePeriodicTier` carrying W AGAIN
     *   (the stale republish); asserts the stale `pacing` really is published over a null
     *   `transportConfig` and that [rateWitnessRowFor] returns "Last Witness" with W.
     * TA2: if a late diagnostics update outlives its session, the listener's Advanced
     *   Diagnostics shows the finished session's outcome under the label "Last Witness", never
     *   "Rate Witness", which would claim a session that no longer exists.
     * TA3: `diag.T3` / `diag.U1` row gate ("IDLE as published"); the race is the filed defect
     *   `memory/known-issues/defect_slm_collector_republishes_pacing_after_reset.md` (first cell),
     *   which this cell pins as survived by the gate, not cured.
     */
    @Test
    fun `a stale pacing republished after resetSession with no session adopted renders under the retained label - never the live label`() {
        val publisher = EngineDiagnosticsPublisher()
        val w = witness(requested = 96_000)

        publisher.adopt()
        publisher.updatePeriodicTier(transport = null, pacing = pacing(w))
        publisher.recordSetCurWitness(w)
        publisher.resetSession()
        publisher.updatePeriodicTier(transport = null, pacing = pacing(w))

        val diag = publisher.diagnostics.value
        assertNull("resetSession nulled transportConfig and nothing re-adopted", diag.transportConfig)
        assertEquals("the stale pacing is published after the reset", w, diag.pacing?.setCurWitness)
        assertEquals("Last Witness" to w, rateWitnessRowFor(diag))
    }

    /**
     * TA1: drives the REAL [EngineDiagnosticsPublisher] in the order its writers are called in
     *   production -- `setStaticTier` (adoption), `updatePeriodicTier` carrying a record W,
     *   `recordSetCurWitness(W)` (the session's `finally` append), `resetSession()`, a stale
     *   `updatePeriodicTier` carrying W again (the filed race), then the NEXT session's
     *   `setStaticTier` -- and asserts that `setStaticTier` leaves the stale `pacing` in place and
     *   that [rateWitnessRowFor] then returns the live label "Rate Witness" with W. This cell PINS
     *   the masquerade of the filed defect
     *   `memory/known-issues/defect_slm_collector_republishes_pacing_after_reset.md` as the
     *   publisher produces it today. It fails if the publisher changes (`setStaticTier`
     *   clears `pacing`, or a late `updatePeriodicTier` after `resetSession()` is refused), first
     *   at `setStaticTier does not clear pacing`, or if the screen stops showing that record
     *   under the live label; a cure confined to `SessionLifecycleManager` leaves it green and
     *   the curing rite deletes this test by name. The bound in TA2 is derived as follows, for a
     *   UAC1 DAC that declares a settable rate: 1 000 ms (the SET_CUR transfer timeout,
     *   `Uac1EndpointSetCurHelper.TRANSFER_TIMEOUT_MS`) + 500 ms
     *   (`SetCurWitness.READ_SERIES_BUDGET_MS`) + 1 000 ms (exactly one GET_CUR that may
     *   straddle the deadline, because a read starts only while `now < deadline`) + 25 ms
     *   (`SetCurWitness.READ_SERIES_INTERVAL_MS`) = 2 525 ms, plus the settle, which is the
     *   "Post-Communion Stabilization" setting in the Artificer's Annex (`postSetCurDelayMs`;
     *   default 50 ms gives 2 575 ms, slider maximum 500 ms gives 3 025 ms). It bounds only that
     *   rate-request block: sink open precedes it, the silent pre-roll and the first snapshot
     *   follow it, and it is an app-side bound, not a conduit bound. The figure is app-side at
     *   nominal timeouts; kernel unlink latency and a quirk linger lie outside it
     *   (`SetCurWitness.kt`, beside the series constants).
     * TA2: For the first moments of the next track on a USB device that accepts a sample-rate
     *   request, the Rate Witness line may still show the previous track's record, until the new
     *   track's first diagnostics update. Of that wait only the device's answer to the rate
     *   request is bounded here: at most 2 525 ms plus the Post-Communion Stabilization setting
     *   (2 575 ms at its default, 3 025 ms at its maximum). Opening the device and the silent
     *   start before sound are part of the wait and are not bounded by it.
     * TA3: `diag.T3` / `diag.U1` (the Rate Witness row gate, register entry of 2026-10-13) and the
     *   known-issue above by path, which owns the cure.
     */
    @Test
    fun `a stale pacing surviving into the next adoption shows the previous record under the live label - declared known, pins the publisher as it is`() {
        val publisher = EngineDiagnosticsPublisher()
        val w = witness(requested = 96_000)

        publisher.adopt()
        publisher.updatePeriodicTier(transport = null, pacing = pacing(w))
        publisher.recordSetCurWitness(w)
        publisher.resetSession()
        publisher.updatePeriodicTier(transport = null, pacing = pacing(w)) // the filed race

        publisher.adopt() // the next session's setStaticTier
        val diag = publisher.diagnostics.value
        assertNotNull(diag.transportConfig)
        assertEquals("setStaticTier does not clear pacing", w, diag.pacing?.setCurWitness)
        assertEquals(
            "the previous session's record under the live label - declared, pinned",
            "Rate Witness" to w,
            rateWitnessRowFor(diag),
        )
    }
}
