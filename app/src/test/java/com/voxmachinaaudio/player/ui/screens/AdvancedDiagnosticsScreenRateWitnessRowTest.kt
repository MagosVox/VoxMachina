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

import com.voxmachinaaudio.player.audio.diagnostics.SessionStartPhase
import com.voxmachinaaudio.player.engine.session.SetCurRefusalKind
import com.voxmachinaaudio.player.engine.session.SetCurWitness
import com.voxmachinaaudio.player.engine.session.SetCurWitnessRead
import com.voxmachinaaudio.player.engine.session.SetCurWitnessVerdict
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Rite of the Reported Rate (G1) — which SetCurWitness the Advanced Diagnostics CLOCK section
 * shows, and under which label. Side-effect-free selector tests, the house substitute for
 * Compose UI tests (see [AdvancedDiagnosticsScreenLegibleGainRowTest]).
 *
 * The property under test: a retained record (no device / session / time identity) never
 * renders under the live label, and never renders at all while a session is adopted — including
 * the start-up window, when `pacing` is still null. The selector takes four inputs; `pacing`
 * itself is not one of them (a stale `pacing` after `resetSession()` is the discriminating cell).
 * The property holds except in two declared cases, both pre-existing defects outside this screen,
 * in which an earlier session's record shows under the live label. They are filed at
 * `memory/known-issues/defect_slm_collector_republishes_pacing_after_reset.md` (the first, pinned
 * through the real publisher in [AdvancedDiagnosticsScreenRateWitnessRowChainTest]) and
 * `memory/known-issues/defect_slm_cleanup_phases_unguarded_skip_reset_session.md` (the second,
 * pinned in `SessionLifecycleManagerSetCurWitnessHistoryTest`).
 *
 * Campaign document: `memory/completed/campaign_rite_of_the_reported_rate.md` (the INV-RR-1.x ids
 * cited in the TA3 lines are its §6 invariants).
 *
 * "The gate" below means the Rate Witness / Last Witness row gate recorded in
 * `diagnostic_surface_charter_decisions.md` (the `setCurWitnessHistory` entry, `diag.T3` /
 * `diag.U1`).
 */
class AdvancedDiagnosticsScreenRateWitnessRowTest {

    private fun witness(
        requested: Int = 44_100,
        verdict: SetCurWitnessVerdict = SetCurWitnessVerdict.Verified,
        reads: List<SetCurWitnessRead> = listOf(
            SetCurWitnessRead(rawHz = requested, elapsedMs = 1L, atMs = 0L),
            SetCurWitnessRead(rawHz = requested, elapsedMs = 1L, atMs = 25L),
        ),
        setCurElapsedMs: Long = 3L,
        settleMs: Long = 50L,
    ) = SetCurWitness(
        requestedRateHz = requested,
        setCurRc = 3,
        setCurElapsedMs = setCurElapsedMs,
        settleMs = settleMs,
        budgetMs = SetCurWitness.READ_SERIES_BUDGET_MS,
        intervalMs = SetCurWitness.READ_SERIES_INTERVAL_MS,
        reads = reads,
        verdict = verdict,
    )

    private val live = witness(requested = 96_000)
    private val older = witness(requested = 44_100)
    private val newest = witness(requested = 48_000)

    // ---- the selector ----

    /**
     * TA1: feeds [selectRateWitnessRow] a present live record, `sessionAdopted = true`, phase
     *   IDLE and a two-record history; asserts the pair is the live label and the LIVE record,
     *   not the newest history entry.
     * TA2: while the listener's USB DAC session is playing, the CLOCK section's "Rate Witness"
     *   line reports what THIS session's sample-rate request did, never an earlier session's
     *   outcome.
     * TA3: `diag.T3` / `diag.U1` (the Rate Witness row gate in the decisions register): the live
     *   record renders under the live label iff a session is adopted and the record is present.
     */
    @Test
    fun `an adopted session's own record renders under the live label`() {
        val row = selectRateWitnessRow(
            liveWitness = live,
            startPhase = SessionStartPhase.IDLE,
            sessionAdopted = true,
            history = listOf(older, newest),
        )
        assertEquals("Rate Witness", row?.first)
        assertEquals("the live record, not the retained newest", live, row?.second)
    }

    /**
     * TA1: feeds the selector `liveWitness = null`, `sessionAdopted = true`, phase IDLE and a
     *   two-record history; asserts null (nothing rendered). Covers a UAC2 or D0-clear adopted
     *   session AND the SET_CUR / settle / read-series start-up window (the phase returned to
     *   IDLE at adoption, the pacing snapshot not yet published).
     * TA2: while a new session is connecting, or while a DAC that issues no rate request is
     *   playing, the listener sees no witness line at all -- not a stale outcome from the
     *   previous track or device presented beside the rows of the session now playing.
     * TA3: `diag.T3` / `diag.U1` row gate: a retained record never renders beside an adopted session.
     */
    @Test
    fun `an adopted session with no record of its own renders nothing - history is suppressed`() {
        // The start phase returns to IDLE at adoption (setStaticTier), BEFORE the session's
        // start() issues SET_CUR; pacing is published only at the first periodic snapshot,
        // AFTER the read series. Only the adopted static tier is published in between.
        assertNull(
            selectRateWitnessRow(
                liveWitness = null,
                startPhase = SessionStartPhase.IDLE,
                sessionAdopted = true,
                history = listOf(older, newest),
            ),
        )
    }

    /**
     * TA1: feeds the selector `liveWitness = null`, phase STARTING, `sessionAdopted = false`
     *   and a two-record history; asserts null.
     * TA2: during a track-start the listener never sees the previous session's rate outcome
     *   offered as if it described the session now opening.
     * TA3: `diag.T3` / `diag.U1` row gate: a retained record never renders beside a new session.
     */
    @Test
    fun `a start in flight before adoption renders nothing - the retained record never shows beside a new session`() {
        assertNull(
            selectRateWitnessRow(
                liveWitness = null,
                startPhase = SessionStartPhase.STARTING,
                sessionAdopted = false,
                history = listOf(older, newest),
            ),
        )
    }

    /**
     * TA1: feeds the selector a PRESENT live record with phase STARTING, `sessionAdopted =
     *   false` and a history; asserts null -- a live record without an adopted session is
     *   never rendered while a start is in flight.
     * TA2: a late diagnostics update from a finished session, seen while the next track is
     *   opening, shows the listener nothing rather than a finished session's outcome.
     * TA3: `diag.T3` / `diag.U1` row gate: neither label renders without an adopted session
     *   and an IDLE phase.
     */
    @Test
    fun `a present live record without an adopted session and a start in flight renders nothing`() {
        assertNull(
            selectRateWitnessRow(
                liveWitness = live,
                startPhase = SessionStartPhase.STARTING,
                sessionAdopted = false,
                history = listOf(older, live),
            ),
        )
    }

    /**
     * TA1: feeds the selector `liveWitness = null`, phase IDLE, `sessionAdopted = false` and a
     *   two-record history; asserts the label "Last Witness" and the newest (LAST) record.
     * TA2: after a refusal ends a session, the listener's Advanced Diagnostics still shows the
     *   outcome of the last sample-rate request, declared "Last" so it cannot be mistaken for
     *   the result of a session that is playing.
     * TA3: `diag.T3` / `diag.U1` row gate: with no session adopted the newest retained record shows,
     *   the LABEL declaring it retained (the record carries no device identity).
     */
    @Test
    fun `no session adopted and a retained history renders the newest record under the retained label`() {
        val row = selectRateWitnessRow(
            liveWitness = null,
            startPhase = SessionStartPhase.IDLE,
            sessionAdopted = false,
            history = listOf(older, newest),
        )
        assertEquals("Last Witness", row?.first)
        assertEquals("the newest retained record (newest LAST)", newest, row?.second)
    }

    /**
     * TA1: the stale-`pacing` race cell (no session adopted). Feeds a PRESENT live record (a pacing snapshot
     *   published after `resetSession()`), `sessionAdopted = false`, phase IDLE, and a
     *   history that contains that same record; asserts "Last Witness" with that record --
     *   never the live label.
     * TA2: if a late diagnostics update outlives its session, the listener sees the finished
     *   session's outcome labelled "Last Witness", never "Rate Witness", which would claim a
     *   session that no longer exists.
     * TA3: `diag.T3` / `diag.U1` row gate: the live label requires an adopted session. The
     *   collector-vs-cleanup race that publishes the stale `pacing` is pre-existing (campaign
     *   §10 docket; `memory/known-issues/defect_slm_collector_republishes_pacing_after_reset.md`);
     *   this cell pins that the gate is robust to it.
     */
    @Test
    fun `a stale pacing record with no session adopted renders under the retained label - never the live label`() {
        val row = selectRateWitnessRow(
            liveWitness = live,
            startPhase = SessionStartPhase.IDLE,
            sessionAdopted = false,
            history = listOf(older, live),
        )
        assertEquals("Last Witness", row?.first)
        assertEquals(live, row?.second)
    }

    /**
     * TA1: feeds the selector a PRESENT live record, `sessionAdopted = true`, phase STARTING (a
     *   skip-track mark issued while the old session is still adopted) and a non-empty history;
     *   asserts "Rate Witness" with the live record -- adoption outranks the start phase.
     * TA2: when the listener skips a track while the old session is still playing, that session's
     *   own "Rate Witness" line stays on the screen until its session ends; it is neither
     *   blanked nor relabelled "Last Witness" while the DAC is still playing it.
     * TA3: `diag.T3` / `diag.U1` row gate: the live label requires an adopted session and a
     *   present record, whatever the start phase; the start phase gates only the retained row.
     */
    @Test
    fun `an adopted session with a start in flight still renders its own record under the live label`() {
        val row = selectRateWitnessRow(
            liveWitness = live,
            startPhase = SessionStartPhase.STARTING,
            sessionAdopted = true,
            history = listOf(older, newest),
        )
        assertEquals("Rate Witness", row?.first)
        assertEquals(live, row?.second)
    }

    /**
     * TA1: feeds the selector `liveWitness = null`, phase IDLE, `sessionAdopted = false` and an
     *   empty history; asserts null.
     * TA2: a listener who has never had a sample-rate request recorded sees no witness line, not
     *   an empty or placeholder one.
     * TA3: `diag.X1` (Silence Is Data) governs EXPORTS; the on-screen line is a derived scalar
     *   and is absent, not fabricated, when no record exists (`diag.T3` row gate).
     */
    @Test
    fun `no session adopted and an empty history renders nothing`() {
        assertNull(
            selectRateWitnessRow(
                liveWitness = null,
                startPhase = SessionStartPhase.IDLE,
                sessionAdopted = false,
                history = emptyList(),
            ),
        )
    }

    /**
     * TA1: asserts the two label constants' exact text and that each is at most 14 characters.
     *   The rule that a label of at most 14 characters holds one line at 320dp is held by this
     *   character count, not by a render.
     * TA2: both labels hold one line beside their value on the narrowest phone; the listener
     *   reads "Rate Witness" for a session that is playing and "Last Witness" for a retained
     *   one, neither clipped.
     * TA3: the campaign §5 G1-row label-length ruling (a label of at most 14 characters holds
     *   one line at 320dp) and the `diag.T3` / `diag.U1` row gate (the label is how a retained
     *   record declares itself).
     */
    @Test
    fun `the labels are distinct and each is within the 14-character limit`() {
        assertEquals("Rate Witness", RATE_WITNESS_LIVE_LABEL)
        assertEquals("Last Witness", RATE_WITNESS_RETAINED_LABEL)
        assertTrue(RATE_WITNESS_RETAINED_LABEL.length <= 14)
        assertTrue(RATE_WITNESS_LIVE_LABEL.length <= 14)
    }

    // ---- the value (format unchanged by the label change) ----

    /**
     * TA1: formats a Verified two-read witness (3 ms SET_CUR, 50 ms settle, 26 ms series) and
     *   asserts the exact line "Verified · 2 reads · 79 ms".
     * TA2: the listener reads that the DAC confirmed the requested rate, after how many reads
     *   and how many milliseconds were actually served.
     * TA3: campaign INV-RR-1.1 (the series verdict table; the readout is a classified scalar,
     *   never an enum name).
     */
    @Test
    fun `value - Verified, read count and served total`() {
        // 3 (SET_CUR) + 50 (settle) + series (last read at 25 + its 1 ms transfer = 26)
        assertEquals("Verified · 2 reads · 79 ms", formatRateWitnessValue(witness()))
    }

    /**
     * TA1: formats an UnverifiedAccept witness with one read and asserts the exact line
     *   "Unverified, accepted · 1 read · 55 ms" (singular "read").
     * TA2: when the DAC never gave a usable answer but the request was accepted, the listener
     *   reads "Unverified, accepted" -- never "Verified".
     * TA3: campaign INV-RR-1.1 (`UNVERIFIED_ACCEPT` is never "verified") and INV-RR-1.2
     *   (no false verification).
     */
    @Test
    fun `value - a single read is singular`() {
        val one = witness(
            verdict = SetCurWitnessVerdict.UnverifiedAccept,
            reads = listOf(SetCurWitnessRead(rawHz = null, elapsedMs = 2L, atMs = 0L)),
        )
        assertEquals("Unverified, accepted · 1 read · 55 ms", formatRateWitnessValue(one))
    }

    /**
     * TA1: formats the three refusal kinds (no answer, transfer refused, reported different
     *   rate) and asserts each exact line, none of which contains an enum name.
     * TA2: after a refusal the listener reads in plain words whether the DAC did not answer,
     *   refused, or reported a different rate (with that rate in Hz).
     * TA3: campaign INV-RR-1.4 (three summaries only; the no-response word is an inference
     *   from elapsed time).
     */
    @Test
    fun `value - the three refusals are classified, never an enum name`() {
        val noAnswer = witness(
            verdict = SetCurWitnessVerdict.Refused(SetCurRefusalKind.NO_RESPONSE, null),
            reads = emptyList(), setCurElapsedMs = 1000L, settleMs = 0L,
        )
        val refused = witness(
            verdict = SetCurWitnessVerdict.Refused(SetCurRefusalKind.TRANSFER_REFUSED, null),
            reads = emptyList(), setCurElapsedMs = 4L, settleMs = 0L,
        )
        val reported = witness(
            verdict = SetCurWitnessVerdict.Refused(SetCurRefusalKind.REPORTED_DIFFERENT_RATE, 48_000),
            reads = listOf(SetCurWitnessRead(rawHz = 48_000, elapsedMs = 1L, atMs = 0L)),
        )
        assertEquals("Refused, no answer · 0 reads · 1000 ms", formatRateWitnessValue(noAnswer))
        assertEquals("Refused · 0 reads · 4 ms", formatRateWitnessValue(refused))
        assertEquals("Refused, reports 48000 Hz · 1 read · 54 ms", formatRateWitnessValue(reported))
    }
}
