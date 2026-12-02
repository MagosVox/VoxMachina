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

import com.voxmachinaaudio.player.audio.DescriptorScanner
import com.voxmachinaaudio.player.audio.Uac1EndpointSetCurHelper
import com.voxmachinaaudio.player.audio.UsbIsoMath
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Rite of the Reported Rate (G1) — the pure half of the SetCurWitness: the plausibility
 * rule ([UsbIsoMath.isInformativeReadback]) and the INV-RR-1.1 series verdict table
 * ([seriesStep] / [deadlineVerdict] / [transferRefusalKind]). Every ordering the campaign
 * doc §6 makes explicit is a cell here; the configurator test drives the same table
 * through the IO seam with timing.
 *
 * Campaign document: `memory/completed/campaign_rite_of_the_reported_rate.md`; the INV-RR ids in
 * the TA3 lines are its §6 invariants.
 *
 * Notation (campaign doc §6): M = match (plausible, == requested), X = mismatch (plausible,
 * != requested), A = absence (null / 0 / above the ceiling).
 */
class SetCurWitnessTest {

    private val requested = 44_100
    private val m = requested
    private val x = 48_000
    private val x2 = 96_000

    private fun series(vararg raws: Int?): List<SetCurWitnessRead> =
        raws.mapIndexed { i, r -> SetCurWitnessRead(rawHz = r, elapsedMs = 1L, atMs = i * 25L) }

    /** Runs the online table over the prefix sequence; returns the first Stop verdict or null. */
    private fun online(vararg raws: Int?): SetCurWitnessVerdict? {
        val reads = series(*raws)
        for (n in 1..reads.size) {
            val step = seriesStep(requested, reads.subList(0, n))
            if (step is SeriesStep.Stop) return step.verdict
        }
        return null
    }

    private fun refusedReporting(hz: Int) =
        SetCurWitnessVerdict.Refused(SetCurRefusalKind.REPORTED_DIFFERENT_RATE, hz)

    // ─── plausibility (F1 as amended) ─────────────────────────────────────────────

    /**
     * TA1: Calls `UsbIsoMath.isInformativeReadback` over null, 0, -1, 1, 7 999, 0x1100, 44 100, the
     *   ceiling and ceiling + 1; asserts only null / <= 0 / > ceiling are absence, and that a
     *   high-byte-truncated 2 822 400 (0x1100) reaches `deadlineVerdict` as a REFUSED report.
     * TA2: A DAC that reports an unusually low sample rate, one no request would ask for, is
     *   refused with a banner, never played at the wrong rate; only an answer carrying no usable
     *   rate (empty, zero or beyond any admitted rate) is treated as no answer.
     * TA3: INV-RR-1.1 (every plausible REPORT stays fail-closed; absence alone is
     *   accepted-unverified).
     */
    @Test
    fun `plausibility - null, zero and above-ceiling are absence - everything from 1 up to the ceiling is a report, including sub-floor values`() {
        assertFalse(UsbIsoMath.isInformativeReadback(null))
        assertFalse(UsbIsoMath.isInformativeReadback(0))
        assertFalse(UsbIsoMath.isInformativeReadback(-1))
        // The lower edge is NOT the admission floor: a register reading
        // 1..7999 is a REPORT of a rate the Engine would never admit — refused by the series, as
        // the shipped code refused it. Raising the edge would move refuse → accept.
        assertTrue(UsbIsoMath.isInformativeReadback(1))
        assertTrue(UsbIsoMath.isInformativeReadback(7_999))
        assertTrue("a high-byte-truncated 2 822 400 reads 0x1100 = 4352 — a report, refused", UsbIsoMath.isInformativeReadback(0x1100))
        assertEquals(refusedReporting(0x1100), deadlineVerdict(2_822_400, series(0x1100)))
        assertTrue(UsbIsoMath.isInformativeReadback(44_100))
        assertTrue(UsbIsoMath.isInformativeReadback(UsbIsoMath.RATE_CEILING_HZ))
        assertFalse(UsbIsoMath.isInformativeReadback(UsbIsoMath.RATE_CEILING_HZ + 1))
    }

    /**
     * TA1: Asserts `RATE_ADMISSION_HZ` is 8 000..6 000 000, `RATE_CEILING_HZ` is its upper bound,
     *   `DescriptorScanner.expandContinuousRange` honours the band edges, every probe rate and the
     *   DoP DSD1024 / DSD2048 carriers are informative, and a wrong carrier echo is judged REFUSED
     *   at the deadline.
     * TA2: A DSD1024 or DSD2048 (DoP) session on a DAC that echoes a wrong carrier rate is refused
     *   with a banner, never read as 'no answer' and silently played at the wrong rate.
     * TA3: INV-RR-1.1 / INV-RR-1.2 (no false verification) and the Engine's admission band
     *   (`UsbIsoMath.RATE_ADMISSION_HZ`).
     */
    @Test
    fun `plausibility - the ceiling is the admission band's upper bound, so every requestable rate is a report`() {
        assertEquals(8_000..6_000_000, UsbIsoMath.RATE_ADMISSION_HZ)
        assertEquals(UsbIsoMath.RATE_ADMISSION_HZ.last, UsbIsoMath.RATE_CEILING_HZ)
        assertEquals(6_000_000, UsbIsoMath.RATE_CEILING_HZ)
        // Band-to-scanner pin: ONLY the `expandContinuousRange` site is pinned here — reverting
        // it to a narrower literal fails below. The discrete Type I parse and the private
        // `addSampleRateRange` read the same band but are not exercised by this test.
        assertTrue(DescriptorScanner.expandContinuousRange(44_100, 6_000_000).contains(1_536_000))
        assertTrue("a bound above the band admits nothing", DescriptorScanner.expandContinuousRange(44_100, 6_000_001).isEmpty())
        assertTrue("a bound below the band admits nothing", DescriptorScanner.expandContinuousRange(7_999, 48_000).isEmpty())
        assertTrue(DescriptorScanner.expandContinuousRange(8_000, 48_000).contains(44_100))
        // The first cut of the ceiling, FALLBACK_PROBE_RATES.max() =
        // 1 536 000, lay below the DoP DSD1024/DSD2048 carriers the Engine requests.
        assertTrue(UsbIsoMath.FALLBACK_PROBE_RATES.all { UsbIsoMath.isInformativeReadback(it) })
        assertTrue("DoP DSD1024 carrier echo is a REPORT", UsbIsoMath.isInformativeReadback(2_822_400))
        assertTrue("DoP DSD2048 carrier echo is a REPORT", UsbIsoMath.isInformativeReadback(5_644_800))
        assertEquals("a wrong report above the old ceiling is still judged — refused at the deadline",
            refusedReporting(5_644_800), deadlineVerdict(2_822_400, series(5_644_800)))
    }

    /**
     * TA1: Asserts a byte-reversed 48 000 (0x80BB00 = 8 436 480) is absence while a byte-reversed
     *   44 100 (0x44AC00 = 4 500 480) is a plausible REPORT refused at the deadline.
     * TA2: A DAC that reports its rate with the wrong byte order is either treated as silent
     *   (unverified) or refused with the 'different sample rate' banner, per what the value decodes
     *   to; it is never silently treated as verified.
     * TA3: INV-RR-1.1 and the Ancient Voice Coda R7 (byte-reversed readback deferral, narrowed and
     *   recorded in the campaign doc).
     */
    @Test
    fun `plausibility - a byte-reversed register is absence only when it decodes outside the band (Coda R7 NARROWED, not closed)`() {
        // 48000 = 0x00BB80 LE [80 BB 00]; reversed bytes [00 BB 80] decode as 0x80BB00 = 8 436 480 → absence.
        assertEquals(8_436_480, 0x80BB00)
        assertFalse(UsbIsoMath.isInformativeReadback(0x80BB00))
        // 44100 = 0x00AC44 LE [44 AC 00]; reversed [00 AC 44] = 0x44AC00 = 4 500 480 → IN band → a REPORT
        // of a different rate, judged by the series and refused at the deadline, as before the rite.
        assertEquals(4_500_480, 0x44AC00)
        assertTrue(UsbIsoMath.isInformativeReadback(0x44AC00))
        assertEquals(refusedReporting(0x44AC00), deadlineVerdict(requested, series(0x44AC00)))
    }

    /**
     * TA1: Asserts a plausible 48 000 readback on a 44 100 request is informative and the deadline
     *   verdict is REFUSED reporting 48 000.
     * TA2: A DAC that answers with another real sample rate is refused with the 'reported a
     *   different sample rate' banner, not accepted because the rate was never in its advertised
     *   list.
     * TA3: INV-RR-1.1 (fail-closed for every REPORT) and the campaign negative scope (no
     *   set-membership rule).
     */
    @Test
    fun `plausibility - a value the bound alt never declared is STILL a report`() {
        // A 44.1-only alt whose register reads 48 000 is reporting 48 000: X, judged by the series.
        assertTrue(UsbIsoMath.isInformativeReadback(48_000))
        assertEquals(refusedReporting(48_000), deadlineVerdict(requested, series(48_000)))
    }

    // ─── INV-RR-1.1 online rules 1–4 ──────────────────────────────────────────────

    /**
     * TA1: Runs the online series table over the prefix M M and asserts VERIFIED at the second
     *   read; a single M asserts no verdict.
     * TA2: A DAC that confirms the requested rate twice starts playing immediately and the Advanced
     *   Diagnostics line reads 'Verified'.
     * TA3: INV-RR-1.1 rule 4 (two consecutive informative matches early-stop VERIFIED).
     */
    @Test
    fun `rule 4 - M M early-stops VERIFIED at the second read`() {
        assertEquals(SetCurWitnessVerdict.Verified, online(m, m))
        assertNull("one match alone does not verify", online(m))
    }

    /**
     * TA1: Runs the online table over M A M (absence as null, 0 and above-ceiling) and asserts
     *   VERIFIED.
     * TA2: A DAC that confirms the rate, gives no usable answer to one readback, then confirms
     *   again still verifies promptly; the listener's track start is not delayed to the deadline.
     * TA3: INV-RR-1.1 rule 4 (absence between matches does not break the run).
     */
    @Test
    fun `rule 4 - M A M early-stops VERIFIED - absence between matches does not break the run (ambiguity a)`() {
        assertEquals(SetCurWitnessVerdict.Verified, online(m, null, m))
        assertEquals(SetCurWitnessVerdict.Verified, online(m, 0, m))
        assertEquals(SetCurWitnessVerdict.Verified, online(m, UsbIsoMath.RATE_CEILING_HZ + 1, m))
    }

    /**
     * TA1: Runs the online table over X, X X, X X2 X and X A X (no match yet) and asserts no
     *   verdict.
     * TA2: A DAC that is slow to commit the new rate (still echoing the old one for a few
     *   milliseconds) is not refused prematurely; playback starts once it settles.
     * TA3: INV-RR-1.1 rule 2 (a mismatch before any match is 'not yet committed') -- the stale /
     *   slow-commit cure.
     */
    @Test
    fun `rule 2 - X before any match continues (the slow-commit cure)`() {
        assertNull(online(x))
        assertNull(online(x, x))
        assertNull(online(x, x2, x))
        assertNull(online(x, null, x))
    }

    /**
     * TA1: Runs the online table over X M M and asserts VERIFIED at the third read.
     * TA2: A slow-committing DAC that settles on the requested rate verifies and plays, instead of
     *   showing an E06 banner.
     * TA3: INV-RR-1.1 rules 2 and 4.
     */
    @Test
    fun `rule 2 then 4 - X M M verifies at the third read`() {
        assertEquals(SetCurWitnessVerdict.Verified, online(x, m, m))
    }

    /**
     * TA1: Runs the online table over M X and M X M; asserts REFUSED reporting X at the X, never
     *   reaching the second M.
     * TA2: A DAC that confirms the rate and then reports a different one is refused with the
     *   'reported a different sample rate' banner at once; the listener is not played the wrong
     *   rate.
     * TA3: INV-RR-1.1 rule 3 (mismatch after a match is fatal; the transient-flicker risk is
     *   declared, F4 tripwire watches it).
     */
    @Test
    fun `rule 3 - M X refuses IMMEDIATELY, reporting X`() {
        assertEquals(refusedReporting(x), online(m, x))
        assertEquals("M X M refuses at the X, never reaches the second M", refusedReporting(x), online(m, x, m))
    }

    /**
     * TA1: Runs the online table over M A X and asserts REFUSED reporting X.
     * TA2: A DAC that goes silent for a read between a confirmation and a contradicting report is
     *   still refused, not excused by the gap.
     * TA3: INV-RR-1.1 rules 1 and 3 (absence never revokes a match).
     */
    @Test
    fun `rule 3 - M A X refuses at the X (absence did not revoke the match)`() {
        assertEquals(refusedReporting(x), online(m, null, x))
    }

    /**
     * TA1: Runs the online table over absence-only and absence-then-mismatch prefixes and asserts
     *   no verdict.
     * TA2: A DAC that does not answer a readback is not refused for silence alone; the series
     *   continues to its deadline.
     * TA3: INV-RR-1.1 rule 1 (absence never forms a verdict and never revokes one) and `diag.X1`
     *   (silence is data).
     */
    @Test
    fun `rule 1 - absence never forms a verdict online`() {
        assertNull(online(null))
        assertNull(online(null, 0, null, UsbIsoMath.RATE_CEILING_HZ + 1))
        assertNull(online(x, null))
        assertNull(online(m, null))
    }

    /**
     * TA1: Asserts `seriesStep` returns Continue for M A and Stop(Verified) for M A M.
     * TA2: A single silent readback does not decide a session's fate; the next real answer does.
     * TA3: INV-RR-1.1 rule 4 (ambiguity a: M A M early-stops).
     */
    @Test
    fun `online - a verdict depends only on the latest read being informative`() {
        // After M, an absence read changes nothing; the NEXT informative read decides.
        assertEquals(SeriesStep.Continue, seriesStep(requested, series(m, null)))
        assertEquals(SeriesStep.Stop(SetCurWitnessVerdict.Verified), seriesStep(requested, series(m, null, m)))
    }

    // ─── INV-RR-1.1 rule 5 — the deadline ────────────────────────────────────────

    /**
     * TA1: Asserts the online table gives no verdict for M A and `deadlineVerdict` gives VERIFIED.
     * TA2: A DAC that confirmed the rate and then fell silent until the deadline plays, shown as
     *   'Verified'.
     * TA3: INV-RR-1.1 rule 5 (at the deadline the last informative read decides).
     */
    @Test
    fun `rule 5 - M A deadline is VERIFIED (last informative read matched)`() {
        assertNull(online(m, null))
        assertEquals(SetCurWitnessVerdict.Verified, deadlineVerdict(requested, series(m, null)))
    }

    /**
     * TA1: Asserts no online verdict for X M and `deadlineVerdict` gives VERIFIED.
     * TA2: A DAC that corrected itself to the requested rate before the deadline plays, shown as
     *   'Verified'.
     * TA3: INV-RR-1.1 rule 5.
     */
    @Test
    fun `rule 5 - X M deadline is VERIFIED`() {
        assertNull(online(x, m))
        assertEquals(SetCurWitnessVerdict.Verified, deadlineVerdict(requested, series(x, m)))
    }

    /**
     * TA1: Asserts `deadlineVerdict` over X A is REFUSED reporting X.
     * TA2: A DAC that only ever reported a different rate is refused with the 'different sample
     *   rate' banner at the deadline.
     * TA3: INV-RR-1.1 rule 5 and the campaign negative scope (no warn-and-continue on a plausible
     *   mismatch).
     */
    @Test
    fun `rule 5 - X A deadline is REFUSED reporting X`() {
        assertEquals(refusedReporting(x), deadlineVerdict(requested, series(x, null)))
    }

    /**
     * TA1: Asserts no online verdict for X X2 and `deadlineVerdict` is REFUSED reporting the last
     *   value.
     * TA2: The dossier and the Last Witness line report the DAC's final answer, not an earlier one.
     * TA3: INV-RR-1.1 rule 5 (the last informative read decides; the copy reports the last value).
     */
    @Test
    fun `rule 5 - X(a) X(b) deadline is REFUSED reporting the LAST value, b`() {
        assertNull(online(x, x2))
        assertEquals(refusedReporting(x2), deadlineVerdict(requested, series(x, x2)))
    }

    /**
     * TA1: Asserts `deadlineVerdict` over A X is REFUSED reporting X.
     * TA2: A DAC that was silent and then reported a wrong rate is refused with the 'different
     *   sample rate' banner.
     * TA3: INV-RR-1.1 rule 5.
     */
    @Test
    fun `rule 5 - A X deadline is REFUSED reporting X`() {
        assertEquals(refusedReporting(x), deadlineVerdict(requested, series(null, x)))
    }

    /**
     * TA1: Asserts `deadlineVerdict` over absence-only reads (and over no reads) is
     *   UnverifiedAccept.
     * TA2: A DAC that never answers a readback still plays, and the Advanced Diagnostics reads
     *   'Unverified, accepted' -- never 'Verified', and never an error banner.
     * TA3: INV-RR-1.1 rule 5 and INV-RR-1.2 (no false verification; UNVERIFIED_ACCEPT is named in
     *   the readout).
     */
    @Test
    fun `rule 5 - A only is UNVERIFIED_ACCEPT, never fatal, never verified`() {
        assertEquals(SetCurWitnessVerdict.UnverifiedAccept, deadlineVerdict(requested, series(null)))
        assertEquals(SetCurWitnessVerdict.UnverifiedAccept, deadlineVerdict(requested, series(null, 0, 0x80BB00)))
        assertEquals("no reads at all (never happens in production — first read is unconditional) is still not fatal",
            SetCurWitnessVerdict.UnverifiedAccept, deadlineVerdict(requested, emptyList()))
    }

    /**
     * TA1: Asserts `deadlineVerdict` over a single M is VERIFIED.
     * TA2: A same-rate session where the DAC already reports the requested rate reads "Verified"
     *   (the label does not distinguish a rate the DAC just took from one it already held).
     * TA3: INV-RR-1.1 rule 5 (declared: same label as the UAC2 precedent).
     */
    @Test
    fun `rule 5 - a single M at the deadline is VERIFIED (same label for a rate just taken and a rate already held, as UAC2)`() {
        assertEquals(SetCurWitnessVerdict.Verified, deadlineVerdict(requested, series(m)))
    }

    // ─── transfer refusal kind (the "no response" INFERENCE) ─────────────────────

    /**
     * TA1: Asserts `transferRefusalKind` returns TRANSFER_REFUSED below the elapsed floor and
     *   NO_RESPONSE at and above it.
     * TA2: A DAC that fails the rate request at once shows 'refused'; one that blocks for the full
     *   timeout shows 'did not answer' -- a labelled inference, never stated as a witnessed
     *   silence.
     * TA3: INV-RR-1.4 (no-response labelled as an inference from elapsed time).
     */
    @Test
    fun `transferRefusalKind - a prompt failure is refused, a timeout-length failure is no response`() {
        assertEquals(SetCurRefusalKind.TRANSFER_REFUSED, transferRefusalKind(0L))
        assertEquals(SetCurRefusalKind.TRANSFER_REFUSED, transferRefusalKind(SetCurWitness.NO_RESPONSE_ELAPSED_FLOOR_MS - 1))
        assertEquals(SetCurRefusalKind.NO_RESPONSE, transferRefusalKind(SetCurWitness.NO_RESPONSE_ELAPSED_FLOOR_MS))
        assertEquals(SetCurRefusalKind.NO_RESPONSE, transferRefusalKind(1000L))
    }

    // ─── record accessors and constants ───────────────────────────────────────────

    /**
     * TA1: Builds witnesses from read sequences and asserts `finalInformativeHz` is the last
     *   plausible read (or null) and `seriesElapsedMs` is the last issue time plus its transfer.
     * TA2: The clock readback shown in the dossier is the DAC's last real answer, never an implausible
     *   value, and a total silence shows as absent.
     * TA3: INV-RR-1.2 (an implausible raw value is never published into `clockReadbackRateHz`) and
     *   `diag.X1`.
     */
    @Test
    fun `record - finalInformativeHz is the last PLAUSIBLE read, or null when every read was absence`() {
        fun witness(vararg raws: Int?) = SetCurWitness(
            requestedRateHz = requested, setCurRc = 3, setCurElapsedMs = 2L, settleMs = 50L,
            budgetMs = SetCurWitness.READ_SERIES_BUDGET_MS, intervalMs = SetCurWitness.READ_SERIES_INTERVAL_MS,
            reads = series(*raws), verdict = deadlineVerdict(requested, series(*raws)),
        )
        assertEquals(x2, witness(x, x2, null).finalInformativeHz)
        assertEquals(m, witness(null, m, 0x80BB00).finalInformativeHz)
        assertNull(witness(null, 0).finalInformativeHz)
        assertNull(witness().finalInformativeHz)
        assertEquals("series elapsed = last issue time + its own transfer", 26L, witness(x, m).seriesElapsedMs)
        assertEquals(0L, witness().seriesElapsedMs)
    }

    /**
     * TA1: Asserts the 500 ms budget and 25 ms interval, that the defensive cap exceeds budget /
     *   interval, and that the no-response floor sits below the transfer timeout.
     * TA2: A track start on a UAC1 DAC is delayed by at most the declared, bounded wait (the rate
     *   request, the settle and the read series together).
     * TA3: INV-RR-1.3 (bounded, declared blocking; wall-clock primary) and INV-RR-1.4.
     */
    @Test
    fun `constants - budget and interval mirror the UAC2 clock-valid poll - the cap can never fire before the deadline`() {
        assertEquals(500L, SetCurWitness.READ_SERIES_BUDGET_MS)
        assertEquals(25L, SetCurWitness.READ_SERIES_INTERVAL_MS)
        // With instant transfers the series issues budget/interval reads before the deadline;
        // the defensive cap must exceed that count (wall-clock is the PRIMARY bound).
        val readsBeforeDeadline = (SetCurWitness.READ_SERIES_BUDGET_MS / SetCurWitness.READ_SERIES_INTERVAL_MS).toInt()
        assertTrue(SetCurWitness.READ_SERIES_MAX_READS > readsBeforeDeadline)
        // The no-response inference floor must sit below the transfer timeout it infers from
        // so that a future timeout change may not silently stale the label.
        assertTrue(SetCurWitness.NO_RESPONSE_ELAPSED_FLOOR_MS < Uac1EndpointSetCurHelper.TRANSFER_TIMEOUT_MS)
    }

    /**
     * TA1: Asserts the verdict `toString` values: VERIFIED, UNVERIFIED_ACCEPT,
     *   REFUSED_REPORTED_DIFFERENT_RATE, REFUSED_NO_RESPONSE.
     * TA2: The exported diagnostics dossier names the witnessed state in fixed tokens a tester
     *   can search for.
     * TA3: `diag.U1` / `diag.X1` (the export names every state of the bounded record).
     */
    @Test
    fun `verdict - toString names the state for the exporter, REFUSED carries its kind`() {
        assertEquals("VERIFIED", SetCurWitnessVerdict.Verified.toString())
        assertEquals("UNVERIFIED_ACCEPT", SetCurWitnessVerdict.UnverifiedAccept.toString())
        assertEquals("REFUSED_REPORTED_DIFFERENT_RATE", refusedReporting(x).toString())
        assertEquals("REFUSED_NO_RESPONSE",
            SetCurWitnessVerdict.Refused(SetCurRefusalKind.NO_RESPONSE, null).toString())
    }
}
