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

package com.voxmachinaaudio.player.engine.session

import com.voxmachinaaudio.player.audio.Uac1EndpointSetCurHelper
import com.voxmachinaaudio.player.audio.UsbIsoMath
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Rite of the Reported Rate (G1) — [Uac1StreamConfigurator.configurePostOpen] driven on
 * pure JVM through the `Uac1EndpointIo` seam with scripted fakes (FR-1: this suite uses
 * scripted fakes, not a mock framework; the `Uac2ClockPollTest` ScriptedIo idiom). Proof artifact (i) of the
 * campaign doc §5 G1: the in-band REFUSED outcome and every INV-RR-1.1 ordering WITH timing
 * — settle before the first read, the deadline anchored at settle end, no read at or after
 * the deadline, the straddling transfer, exactly one SET_CUR per open. Robolectric 4.13 is in the
 * module and `PacedStreamingSessionRefusedChainTest` drives the real session; this class stays a
 * configurator unit test by design (scripted fakes through the seam, no Android types).
 *
 * Campaign document: `memory/completed/campaign_rite_of_the_reported_rate.md` (the INV-RR ids in
 * the TA3 lines are its §6 invariants). `charter.E4` (the SET_CUR is explicit and logged) is
 * cited where issuance or its record is the subject; the D0 gate (issue only where the endpoint
 * declares the control) is the Ancient Voice Coda's invariant and is cited as such.
 *
 * The fake clock advances ONLY through `sleepFn` and (optionally) a slow `controlTransferFn`,
 * never through real time, so deadline cells terminate instantly and deterministically.
 */
class Uac1StreamConfiguratorTest {

    private val ep = 0x01
    private val requested = 44_100
    private val m = requested
    private val x = 48_000

    private class ScriptedIo(
        private val setCurRc: Int = 3,
        /** GET_CUR answers in order; the last repeats. `null` = fewer than 3 bytes returned. */
        private val getCurScript: List<Int?> = listOf(null),
        /** Fake-clock advance per SET_CUR transfer (a device that blocks to its timeout). */
        private val setCurAdvancesClockBy: Long = 0L,
        /** Fake-clock advance per GET_CUR transfer. */
        private val getCurAdvancesClockBy: Long = 0L,
        /** False models a clock that does not advance across sleeps — the only way the defensive cap can fire. */
        private val clockAdvancesOnSleep: Boolean = true,
    ) {
        data class TransferArgs(val requestType: Int, val request: Int, val value: Int, val index: Int, val length: Int, val timeout: Int)

        val transfers = mutableListOf<TransferArgs>()
        val sleeps = mutableListOf<Long>()
        var fakeNow = 0L
            private set
        private var step = 0

        val setCurCount get() = transfers.count { it.requestType == Uac1EndpointSetCurHelper.SET_CUR_REQUEST_TYPE }
        val getCurCount get() = transfers.count { it.requestType == Uac1EndpointSetCurHelper.GET_CUR_REQUEST_TYPE }

        fun build(): Uac1EndpointIo = Uac1EndpointIo(
            controlTransferFn = { rt, req, v, idx, buf, len, to ->
                transfers.add(TransferArgs(rt, req, v, idx, len, to))
                if (rt == Uac1EndpointSetCurHelper.SET_CUR_REQUEST_TYPE) {
                    fakeNow += setCurAdvancesClockBy
                    setCurRc
                } else {
                    fakeNow += getCurAdvancesClockBy
                    val answer = getCurScript.getOrElse(step) { getCurScript.last() }
                    step++
                    if (answer == null) 0 else {
                        val enc = Uac1EndpointSetCurHelper.encodeSamplingFrequency(answer)
                        enc.copyInto(buf); 3
                    }
                }
            },
            sleepFn = { ms -> sleeps.add(ms); if (clockAdvancesOnSleep) fakeNow += ms },
            nowMs = { fakeNow },
        )
    }

    private fun run(io: ScriptedIo, d0: Boolean = true, settleMs: Long = 50L): Uac1SetCurOutcome =
        Uac1StreamConfigurator.configurePostOpen(
            io = io.build(), endpointAddress = ep, endpointSamplingFreqControl = d0,
            requestedRateHz = requested, settleMs = settleMs, settleSource = "test",
        )

    private fun refusedReporting(hz: Int) = SetCurWitnessVerdict.Refused(SetCurRefusalKind.REPORTED_DIFFERENT_RATE, hz)

    // ─── plan ─────────────────────────────────────────────────────────────────────

    /**
     * TA1: Calls `Uac1StreamConfigurator.planFor(false, 96000)` and asserts `Plan.NoSetCur`.
     * TA2: A UAC1 DAC that does not declare a settable endpoint rate gets no rate request at all;
     *   playback starts without an E06 banner.
     * TA3: the Ancient Voice Coda (`memory/completed/campaign_rite_of_the_ancient_voice_coda.md`)
     *   Invariant 11 ("Every SET_CUR decision on the spec authority — D0 (not rate count)") and its
     *   G2 configurator rule "D0-clear → no SET_CUR".
     */
    @Test
    fun `D0-clear yields NoSetCur regardless of rate`() {
        assertEquals(Uac1StreamConfigurator.Plan.NoSetCur, Uac1StreamConfigurator.planFor(false, 96_000))
    }

    /**
     * TA1: Calls `planFor(true, rate)` for 48 000, 96 000 and 64 000 and asserts
     *   `Plan.IssueSetCur(rate)` with the exact rate.
     * TA2: A DAC that declares a settable rate is asked for exactly the rate of the track --
     *   including a same-rate session -- so what the listener's DAC runs at is what was requested.
     * TA3: the Ancient Voice Coda (`memory/completed/campaign_rite_of_the_ancient_voice_coda.md`)
     *   Invariant 11 ("Every SET_CUR decision on the spec authority — D0 (not rate count)") and its
     *   G2 configurator rule "D0-set, non-baseline → endpoint SET_CUR" (its Invariant 6
     *   baseline-skip is superseded by the Remembered Rate,
     *   `memory/completed/campaign_rite_of_the_remembered_rate.md`: D0-set always issues).
     */
    @Test
    fun `D0-set always yields IssueSetCur with the EXACT rate - same-rate, discrete, continuous in-range`() {
        assertEquals(Uac1StreamConfigurator.Plan.IssueSetCur(48_000), Uac1StreamConfigurator.planFor(true, 48_000))
        assertEquals(Uac1StreamConfigurator.Plan.IssueSetCur(96_000), Uac1StreamConfigurator.planFor(true, 96_000))
        assertEquals(Uac1StreamConfigurator.Plan.IssueSetCur(64_000), Uac1StreamConfigurator.planFor(true, 64_000))
    }

    /**
     * TA1: Runs `configurePostOpen` with D0 clear on scripted fakes; asserts succeeded, rc 0,
     *   acceptedRateHz 0, a null witness, and no transfer or sleep issued.
     * TA2: A D0-clear DAC starts without delay and the Advanced Diagnostics shows no Rate Witness
     *   line (nothing was asked, so nothing is claimed).
     * TA3: `diag.X1` (absence is explicit, not fabricated) and INV-RR-1.2 (no false verification).
     */
    @Test
    fun `D0-clear issues NO transfer, no sleep - succeeded, rc 0, acceptedRateHz 0, no witness`() {
        val io = ScriptedIo()
        val out = run(io, d0 = false)
        assertTrue(out.succeeded)
        assertEquals(0, out.resultCode)
        assertEquals(0, out.acceptedRateHz)
        assertNull(out.witness)
        assertTrue(io.transfers.isEmpty())
        assertTrue(io.sleeps.isEmpty())
    }

    // ─── SET_CUR transfer failure — REFUSED in-band, no series ───────────────────

    /**
     * TA1: Runs `configurePostOpen` with SET_CUR rc -1 returning at once; asserts a
     *   Refused(TRANSFER_REFUSED) verdict returned in-band, no GET_CUR, no settle slept,
     *   acceptedRateHz 0, settleMs 0.
     * TA2: A DAC that refuses the rate request at once yields the 'refused the sample rate request'
     *   E06 banner and a 'Last Witness' record -- never a Rate Switch line claiming the rate
     *   switched.
     * TA3: INV-RR-1.1 (rc != 3 is REFUSED with no series), INV-RR-1.2 (acceptedRateHz 0 on REFUSED)
     *   and `charter.E4`.
     */
    @Test
    fun `rc not 3, prompt - REFUSED(refused) in-band, no GET_CUR, no settle, succeeded false, acceptedRateHz 0`() {
        val io = ScriptedIo(setCurRc = -1)
        val out = run(io)
        assertFalse(out.succeeded)
        assertEquals(-1, out.resultCode)
        assertEquals("REFUSED carries acceptedRateHz 0 so UAC1_SWITCHED is never painted on an E06 dossier",
            0, out.acceptedRateHz)
        val w = out.witness!!
        assertEquals(SetCurWitnessVerdict.Refused(SetCurRefusalKind.TRANSFER_REFUSED, null), w.verdict)
        assertTrue(w.reads.isEmpty())
        assertEquals(1, io.setCurCount)
        assertEquals(0, io.getCurCount)
        assertTrue("no settle is slept on a refused transfer", io.sleeps.isEmpty())
        assertEquals("the record carries SERVED time — no settle ran, none is recorded", 0L, w.settleMs)
    }

    /**
     * TA1: Runs `configurePostOpen` with SET_CUR rc -1 after the fake clock advanced 1000 ms (a
     *   transfer that blocked to its timeout: usbfs returns -ETIMEDOUT after the full interval,
     *   `devio.c` :1154-1163, returned at :1263, and Android passes it on as -1); asserts
     *   Refused(NO_RESPONSE), setCurElapsedMs 1000 and rc -1. The kind is decided from elapsed
     *   time alone, so the rc is not what is classified.
     * TA2: A DAC (or bridge) that never answers shows the 'did not answer the sample rate request'
     *   banner, a labelled inference from the elapsed time, not a claim of a witnessed silence.
     * TA3: INV-RR-1.4 (no-response is an inference from elapsed time) and INV-RR-1.1.
     */
    @Test
    fun `rc not 3 after blocking to the transfer timeout - REFUSED(no response), an inference from elapsed`() {
        val io = ScriptedIo(setCurRc = -1, setCurAdvancesClockBy = 1000L)
        val out = run(io)
        val w = out.witness!!
        assertEquals(SetCurWitnessVerdict.Refused(SetCurRefusalKind.NO_RESPONSE, null), w.verdict)
        assertEquals(1000L, w.setCurElapsedMs)
        assertEquals(-1, w.setCurRc)
    }

    // ─── the series: timing law ───────────────────────────────────────────────────

    /**
     * TA1: Runs `configurePostOpen` against a DAC echoing the requested rate; asserts the sleeps
     *   are [settle 50, interval 25], reads at atMs 0 and 25, VERIFIED, acceptedRateHz = requested,
     *   one SET_CUR.
     * TA2: A healthy UAC1 DAC starts playing after about the settle plus one read interval and the
     *   Advanced Diagnostics reads 'Verified'.
     * TA3: INV-RR-1.1 (settle before the first read; M M early-stop) and INV-RR-1.3 (bounded,
     *   declared blocking).
     */
    @Test
    fun `healthy device - settle, then M M verifies at the second read with exactly one interval slept`() {
        val io = ScriptedIo(getCurScript = listOf(m))
        val out = run(io, settleMs = 50L)
        assertTrue(out.succeeded)
        assertEquals(3, out.resultCode)
        assertEquals(requested, out.acceptedRateHz)
        val w = out.witness!!
        assertEquals(SetCurWitnessVerdict.Verified, w.verdict)
        assertEquals(2, w.reads.size)
        assertEquals(listOf(50L, 25L), io.sleeps)                      // settle first, then ONE interval
        assertEquals(listOf(0L, 25L), w.reads.map { it.atMs })          // atMs is relative to settle end
        assertEquals(50L, w.settleMs)
        assertEquals(m, w.finalInformativeHz)
        assertEquals(1, io.setCurCount)
    }

    /**
     * TA1: Runs with settle 0; asserts VERIFIED, no zero-length settle sleep, and at least one
     *   GET_CUR.
     * TA2: A tester who sets the Post-Communion Stabilization setting to zero still gets a real
     *   readback of the DAC's rate, never a session accepted without having asked.
     * TA3: INV-RR-1.1 (the first read is unconditional, whatever the user's settle override).
     */
    @Test
    fun `settle override 0 - the first read is still unconditional (ambiguity b)`() {
        val io = ScriptedIo(getCurScript = listOf(m))
        val out = run(io, settleMs = 0L)
        assertEquals(SetCurWitnessVerdict.Verified, out.witness!!.verdict)
        assertTrue("no settle sleep", io.sleeps.none { it == 0L })
        assertTrue(io.getCurCount >= 1)
    }

    /**
     * TA1: Runs against a DAC that never returns a readback; asserts UNVERIFIED_ACCEPT, succeeded,
     *   acceptedRateHz = requested, 20 reads at 25 ms spacing all before the 500 ms deadline, the
     *   cap not fired, and the clock ending at settle + budget.
     * TA2: A DAC that cannot report its rate plays after a bounded wait, and the Advanced
     *   Diagnostics says 'Unverified, accepted' rather than claiming a verification that did not
     *   happen.
     * TA3: INV-RR-1.1 rule 5 (absence-only is UNVERIFIED_ACCEPT), INV-RR-1.2 and INV-RR-1.3
     *   (wall-clock-primary deadline).
     */
    @Test
    fun `absence only - UNVERIFIED_ACCEPT at the deadline - reads recur every interval, none at or after the deadline`() {
        val io = ScriptedIo(getCurScript = listOf(null))
        val out = run(io, settleMs = 50L)
        assertTrue("accepted — nothing contradicted the request", out.succeeded)
        assertEquals("acceptedRateHz stays requested on UNVERIFIED_ACCEPT (else UAC1_SWITCHED collapses)",
            requested, out.acceptedRateHz)
        val w = out.witness!!
        assertEquals(SetCurWitnessVerdict.UnverifiedAccept, w.verdict)
        assertNull(w.finalInformativeHz)
        val budget = SetCurWitness.READ_SERIES_BUDGET_MS
        val interval = SetCurWitness.READ_SERIES_INTERVAL_MS
        assertEquals("one read per interval across the whole budget", (budget / interval).toInt(), w.reads.size)
        assertTrue("no read issued at or after the deadline", w.reads.all { it.atMs < budget })
        assertEquals(budget - interval, w.reads.last().atMs)
        assertTrue("the defensive cap did not fire", w.reads.size < SetCurWitness.READ_SERIES_MAX_READS)
        // Deadline anchored at settle END: the fake clock ends at settle + budget exactly.
        assertEquals(50L + budget, io.fakeNow)
    }

    /**
     * TA1: Runs with a GET_CUR that blocks 1000 ms; asserts exactly one read of 1000 ms,
     *   UNVERIFIED_ACCEPT, and the sleeps [50, 25] (one tail interval). The 1000 ms is
     *   `Uac1EndpointSetCurHelper.TRANSFER_TIMEOUT_MS` (a GET_CUR's nominal bound is its 1 000 ms
     *   transfer timeout; at the kernel, URB unlink latency and a 200 ms quirk linger can extend
     *   the measured elapsed (`devio.c` :1156, :1225-1227 at v7.3-rc7), so the figure is app-side
     *   at nominal timeouts); the 50 is the settle this test passes to `run`; the 25 is
     *   `SetCurWitness.READ_SERIES_INTERVAL_MS`. Only one read can straddle the 500 ms budget
     *   (`SetCurWitness.READ_SERIES_BUDGET_MS`) because a read begins only while the deadline
     *   has not passed.
     * TA2: A DAC whose readback stalls delays the track start by a bounded amount, never an
     *   unbounded hang: the wait can run up to one second past the budget, once.
     * TA3: INV-RR-1.3 (total post-open blocking is bounded; exactly one transfer can straddle the
     *   deadline).
     */
    @Test
    fun `slow device - a GET_CUR that straddles the deadline is the only read - one transfer can straddle (INV-RR-1_3)`() {
        val io = ScriptedIo(getCurScript = listOf(null), getCurAdvancesClockBy = 1000L)
        val out = run(io, settleMs = 50L)
        val w = out.witness!!
        assertEquals(1, w.reads.size)
        assertEquals(1000L, w.reads[0].elapsedMs)
        assertEquals(SetCurWitnessVerdict.UnverifiedAccept, w.verdict)
        assertEquals("tail sleep: the interval is slept once after the straddling read", listOf(50L, 25L), io.sleeps)
    }

    // ─── the series: verdict table through the seam ──────────────────────────────

    /**
     * TA1: Runs against a DAC echoing 48 000 then the requested rate; asserts VERIFIED with three
     *   reads and succeeded.
     * TA2: A DAC slow to commit the new rate still plays without an error banner.
     * TA3: INV-RR-1.1 rule 2 (a mismatch before any match is not yet committed).
     */
    @Test
    fun `X then M M - the slow-commit cure verifies at the third read`() {
        val io = ScriptedIo(getCurScript = listOf(x, m))
        val out = run(io)
        assertEquals(SetCurWitnessVerdict.Verified, out.witness!!.verdict)
        assertEquals(3, out.witness!!.reads.size)
        assertTrue(out.succeeded)
    }

    /**
     * TA1: Runs against a DAC answering match, absence, then 48 000; asserts a
     *   Refused(REPORTED_DIFFERENT_RATE, 48 000) verdict after three reads, succeeded false, rc 3,
     *   acceptedRateHz 0.
     * TA2: A DAC that contradicts its own confirmation is refused with the 'reported a different
     *   sample rate' banner immediately.
     * TA3: INV-RR-1.1 rule 3 and INV-RR-1.2 (acceptedRateHz 0 on REFUSED).
     */
    @Test
    fun `M A X - refused at the X, immediately, reporting X - succeeded false, acceptedRateHz 0`() {
        val io = ScriptedIo(getCurScript = listOf(m, null, x))
        val out = run(io)
        assertFalse(out.succeeded)
        assertEquals(3, out.resultCode)
        assertEquals(0, out.acceptedRateHz)
        val w = out.witness!!
        assertEquals(refusedReporting(x), w.verdict)
        assertEquals(3, w.reads.size)
        assertEquals(x, w.finalInformativeHz)
    }

    /**
     * TA1: Runs against a DAC that always echoes 48 000; asserts a Refused(REPORTED_DIFFERENT_RATE,
     *   48 000) verdict after budget / interval reads and succeeded false.
     * TA2: A DAC stuck on another rate is refused with the 'different sample rate' banner after the
     *   bounded wait, not played at the wrong rate.
     * TA3: INV-RR-1.1 rule 5 (the last informative read decides).
     */
    @Test
    fun `X forever - REFUSED at the deadline reporting the last value, the stuck-register case`() {
        val io = ScriptedIo(getCurScript = listOf(x))
        val out = run(io)
        assertFalse(out.succeeded)
        assertEquals(refusedReporting(x), out.witness!!.verdict)
        assertEquals((SetCurWitness.READ_SERIES_BUDGET_MS / SetCurWitness.READ_SERIES_INTERVAL_MS).toInt(),
            out.witness!!.reads.size)
    }

    /**
     * TA1: Runs against a DAC answering 48 000, match, then absence; asserts VERIFIED,
     *   finalInformativeHz = requested, succeeded.
     * TA2: A DAC that corrects itself and then falls silent plays and is shown as verified.
     * TA3: INV-RR-1.1 rule 5 (the last informative read decides).
     */
    @Test
    fun `X then M then absence to the deadline - VERIFIED by the last informative read`() {
        val io = ScriptedIo(getCurScript = listOf(x, m, null))
        val out = run(io)
        assertEquals(SetCurWitnessVerdict.Verified, out.witness!!.verdict)
        assertEquals(m, out.witness!!.finalInformativeHz)
        assertTrue(out.succeeded)
    }

    /**
     * TA1: Runs against a DAC answering 0x80BB00 then 0; asserts UNVERIFIED_ACCEPT, the raw
     *   0x80BB00 kept in the first read and marked not informative, and no finalInformativeHz.
     * TA2: A DAC that returns an implausible rate (above the Engine's ceiling) plays as
     *   'Unverified, accepted'; the dossier still shows what it said.
     * TA3: INV-RR-1.2 (an implausible raw value is never published as the readback; carried in the
     *   record as raw, labelled absence) and `diag.X1`.
     */
    @Test
    fun `an implausible above-ceiling reading then nothing - absence throughout, UNVERIFIED_ACCEPT, raw value kept in the record`() {
        // A byte-reversed 48 000 decodes to 0x80BB00 = 8 436 480, outside the admission band.
        val io = ScriptedIo(getCurScript = listOf(0x80BB00, 0))
        val out = run(io)
        val w = out.witness!!
        assertEquals(SetCurWitnessVerdict.UnverifiedAccept, w.verdict)
        assertEquals("the raw value is carried, labelled absence", 0x80BB00, w.reads[0].rawHz)
        assertFalse(w.reads[0].informative)
        assertNull(w.finalInformativeHz)
        assertFalse(UsbIsoMath.isInformativeReadback(w.reads[0].rawHz))
    }

    /**
     * TA1: Runs against a DAC answering 0x44AC00 (4 500 480); asserts a
     *   Refused(REPORTED_DIFFERENT_RATE) verdict, succeeded false and finalInformativeHz 4 500 480.
     * TA2: A DAC reporting a different but usable sample rate, even one that is a byte-reversed
     *   reading of another rate, is refused with the 'different sample rate' banner, not played.
     * TA3: INV-RR-1.1 (every plausible REPORT stays fail-closed) and the Ancient Voice Coda R7
     *   (narrowed).
     */
    @Test
    fun `a different usable rate - a byte-reversed 44100 is a REPORT of 4500480 Hz and refuses at the deadline, as before the rite`() {
        val io = ScriptedIo(getCurScript = listOf(0x44AC00))
        val out = run(io)
        assertFalse(out.succeeded)
        assertEquals(refusedReporting(0x44AC00), out.witness!!.verdict)
        assertEquals(4_500_480, out.witness!!.finalInformativeHz)
    }

    /**
     * TA1: Runs with a clock that does not advance across sleeps; asserts the series stops at
     *   READ_SERIES_MAX_READS and the verdict equals the deadline verdict (REFUSED for a stuck 48
     *   000, UNVERIFIED_ACCEPT for silence).
     * TA2: Even if the system clock stalls, the track start never waits indefinitely for a DAC
     *   answer; the outcome shown is the one the deadline would have given.
     * TA3: INV-RR-1.3 (defensive cap exits exactly as the deadline) and INV-RR-1.1.
     */
    @Test
    fun `cap exit - a clock that never advances across sleeps hits the defensive cap, which exits exactly as the deadline (ambiguity c)`() {
        val stuck = ScriptedIo(getCurScript = listOf(48_000), clockAdvancesOnSleep = false)
        val refused = run(stuck)
        assertEquals(SetCurWitness.READ_SERIES_MAX_READS, refused.witness!!.reads.size)
        assertEquals("cap exit → deadlineVerdict: last informative mismatch refuses", refusedReporting(48_000), refused.witness!!.verdict)

        val silent = ScriptedIo(getCurScript = listOf(null), clockAdvancesOnSleep = false)
        val accepted = run(silent)
        assertEquals(SetCurWitness.READ_SERIES_MAX_READS, accepted.witness!!.reads.size)
        assertEquals("cap exit → deadlineVerdict: absence only is UNVERIFIED_ACCEPT", SetCurWitnessVerdict.UnverifiedAccept, accepted.witness!!.verdict)
        assertTrue(accepted.succeeded)
    }

    // ─── wire fidelity ───────────────────────────────────────────────────────────

    /**
     * TA1: Records the control transfers of a healthy run; asserts SET_CUR (0x22 / 0x01 / value
     *   0x0100 / index = endpoint / 3 bytes / 1000 ms), GET_CUR (0xA2 / 0x81 / same shape) and
     *   exactly one SET_CUR. The request layouts are Table 5-56 (Set Endpoint Control Request
     *   Values) and Table 5-57 (Get Endpoint Control Request Values) of USB Audio 1.0; Table 5-58
     *   is the 3-byte Sampling Frequency Control parameter block (body captions, as numbered in
     *   `memory/reference_uac1_spec_audio10_extracted.txt`). The 1000 ms is
     *   `Uac1EndpointSetCurHelper.TRANSFER_TIMEOUT_MS`.
     * TA2: The DAC receives the standard UAC1 sampling-frequency request on its endpoint, so a
     *   conformant DAC changes rate and a listener hears the track at the requested rate.
     * TA3: `charter.E4` and INV-RR-1.3.
     */
    @Test
    fun `wire - SET_CUR then GET_CUR carry the Tables 5-56 and 5-57 request shape, 3 bytes, 1000 ms timeout, to the endpoint`() {
        val io = ScriptedIo(getCurScript = listOf(m))
        run(io)
        val set = io.transfers.first()
        assertEquals(0x22, set.requestType); assertEquals(0x01, set.request)
        assertEquals(0x0100, set.value); assertEquals(ep, set.index)
        assertEquals(3, set.length); assertEquals(1000, set.timeout)
        val get = io.transfers[1]
        assertEquals(0xA2, get.requestType); assertEquals(0x81, get.request)
        assertEquals(0x0100, get.value); assertEquals(ep, get.index)
        assertEquals(3, get.length); assertEquals(1000, get.timeout)
        assertEquals("exactly ONE SET_CUR per open", 1, io.setCurCount)
    }

    /**
     * TA1: Runs three refusal shapes (rc -1, match then mismatch, stuck mismatch) and asserts each
     *   returns a non-null witness in-band without throwing.
     * TA2: A refusal always leaves a record the dossier and 'Last Witness' can show.
     * TA3: INV-RR-1.2 (the record is written once, before the throw) and INV-RR-1.1.
     */
    @Test
    fun `the configurator never throws on a device refusal - delivery belongs to the session`() {
        // Every refusal shape returns in-band; PSS writes the record once, then throws.
        assertNotNull(run(ScriptedIo(setCurRc = -1)).witness)
        assertNotNull(run(ScriptedIo(getCurScript = listOf(m, x))).witness)
        assertNotNull(run(ScriptedIo(getCurScript = listOf(x))).witness)
    }
}
