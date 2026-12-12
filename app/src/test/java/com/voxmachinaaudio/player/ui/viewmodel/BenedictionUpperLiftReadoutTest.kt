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

package com.voxmachinaaudio.player.ui.viewmodel

import com.voxmachinaaudio.player.audio.tempered.TemperedConstants
import com.voxmachinaaudio.player.bt.BtCodec
import com.voxmachinaaudio.player.common.FidelityPolicy
import com.voxmachinaaudio.player.data.loudness.IdentityReason
import com.voxmachinaaudio.player.data.loudness.TemperedDisplay
import com.voxmachinaaudio.player.data.loudness.TemperedResolution
import com.voxmachinaaudio.player.data.loudness.TemperedRow
import com.voxmachinaaudio.player.data.loudness.TemperedTier
import com.voxmachinaaudio.player.heretical.diagnostics.HereticalDiagnostics
import com.voxmachinaaudio.player.heretical.diagnostics.HereticalDiagnosticsSnapshot
import com.voxmachinaaudio.player.heretical.diagnostics.HereticalRoute
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Locale
import kotlin.math.abs
import kotlin.math.log10

/**
 * Rite of the Basshead's Coda G3 ("The listener is told"), the readout, the Pipeline Card row and the heretical figure, under the Regent's "Existing row and line":
 * the tab's ONE line and the card's ONE row each gain the upper band's figure `20*log10(1 + g)`, `g` = `Tempered.upperGain`; nothing is added beside them.
 *
 * **Hand figures** (every line below is `String.format(Locale.ROOT, "%+.1f", ...)` of the figure):
 * - `g = 0.48`: `1 + g = 1.48`, `log10(1.48) = 0.170262`, `20 * 0.170262 = 3.40524`, which prints `+3.4`.
 * - `g = 0.0057` (below the print floor): `log10(1.0057) = 0.0024684`, `x 20 = 0.049368`, which would print `+0.0`, so the clause is ABSENT.
 * - `g = 0.0058` (just above it): `log10(1.0058) = 0.0025116`, `x 20 = 0.050232`, which prints `+0.1`, so the clause is PRESENT.
 * - lift `+9.9`, net `-5.6` (the line's own figures, supplied directly): nothing returned reads "loudness -5.6 dB"; `returned = 4.4f` with net `-4.4` is a whole-cost return
 *   (`|-4.4 + 4.4| < 0.05`, "loudness is unchanged"); `returned = 4.4f` with net `-5.6` leaves `-5.6 + 4.4 = -1.2`, "after Loudness Normalization returned 4.4 dB".
 *
 * TA1 (what tested): [deriveBenedictionReadout] on the USB path (a [TemperedResolution.Tempered] with `upperGain` set) and on the heretical path ([HereticalStageTruth] with its
 *   upper figure set, named `upperLiftDb`, dB, 0 where withheld), in the three returned-level cases with the term running (the clause "and highs up to +3.4 dB" joins the lift) and with it withheld (the three
 *   pre-gate strings, pinned as literals); the print-floor boundary both sides; the "reached its limit" suffix with and without the term; [benedictionCardRowTextOf] and
 *   [benedictionCardRowText] with and without the term (null inputs stay null; one row, one string); a `Locale.setDefault(de-DE)` sweep (decimal point, never a comma);
 *   the figure the line prints, resolved through [TemperedResolution.resolve] on a real row, equals `20*log10(1 + resolution.upperGain)` to one decimal, and a row without upper
 *   figures prints none; [hereticalStageTruthOf] maps the snapshot's upper figure (`temperedUpperLiftDb`).
 * TA2 (user-observable): a listener on BassPrint who has the upper band raised is told by the one line and the one card row how far the highs are lifted, in the same decibels and
 *   the same words on either output path; a listener whose track has the term withheld reads exactly what they read before this gate, so no raise is claimed that did not happen.
 * TA3 (semantics): the campaign's L7 (the surfaces state the term; displayed = applied, G4-I5 and Returned Level L5), F7's "Existing row and line" (no second row, no new control),
 *   `ui_canonical_registry.md` section V (voice by text role).
 */
class BenedictionUpperLiftReadoutTest {

    private fun tempered(
        liftDb: Double = 9.9, netDb: Double = -5.6, reaches: Boolean = true, upperGain: Double = 0.48,
    ) = TemperedResolution.Tempered(
        liftDb = liftDb, shelfGain = 2.0, boundLinear = 1.1, headroomLinear = 0.9, netLevelDb = netDb, reachesTarget = reaches,
        tiers = setOf(TemperedTier.LIFT, TemperedTier.SYNTHESIS, TemperedTier.SHAPING), upperGain = upperGain,
    )

    private fun usb(resolution: TemperedResolution, returned: Float = 0f) = deriveBenedictionReadout(
        BenedictionReadoutInputs(
            enabled = true, display = TemperedDisplay(resolution, 7), liveNotch = 7, sourceIsDsd = false, policyRefuses = false, heretical = false,
            demotesAtRememberedNotch = false, returnedDb = returned, gate = BenedictionGate.OPEN,
        ),
    ).heardLine

    private fun truth(liftDb: Double = 9.9, netDb: Double = -5.6, returned: Float = 0f, reaches: Boolean = true, upperGain: Double = 0.48) = HereticalStageTruth(
        active = true, liftDb = liftDb, netLevelDb = netDb, returnedDb = returned, reachesTarget = reaches, dryReason = null, builtNotch = 7, upperLiftDb = if (upperGain > 0.0) upperDb(upperGain) else 0.0,
    )

    private fun heretical(t: HereticalStageTruth) = deriveBenedictionReadout(
        BenedictionReadoutInputs(
            enabled = true, display = null, liveNotch = 7, sourceIsDsd = false, policyRefuses = false, heretical = true, demotesAtRememberedNotch = false, hereticalStage = t, gate = BenedictionGate.OPEN,
        ),
    ).heardLine

    /** The card row from a gain: the figure the surfaces are handed is the dB lift, 0 where the term is withheld. */
    private fun card(lift: Double?, net: Double?, returned: Float, g: Double) = benedictionCardRowTextOf(lift, net, returned, if (g > 0.0) upperDb(g) else 0.0)

    private fun upperDb(g: Double) = 20.0 * log10(1.0 + g)

    // ---- the line, term running, three cases, both lanes ----

    @Test
    fun `with the term running the line names the highs in each of the three returned-level cases`() {
        // g = 0.48 -> +3.4 dB (hand figure in the class KDoc).
        assertEquals("Low bass raised +9.9 dB and highs up to +3.4 dB, against the midrange; loudness \u22125.6 dB.", usb(tempered(), 0f))
        assertEquals(
            "Low bass raised +9.9 dB and highs up to +3.4 dB, against the midrange. Loudness Normalization returns the level this costs, so loudness is unchanged.",
            usb(tempered(netDb = -4.4), 4.4f),
        )
        assertEquals("Low bass raised +9.9 dB and highs up to +3.4 dB, against the midrange; loudness \u22121.2 dB after Loudness Normalization returned 4.4 dB.", usb(tempered(), 4.4f))
        // the heretical lane shows the same wording, from its own truth
        assertEquals("Low bass raised +9.9 dB and highs up to +3.4 dB, against the midrange; loudness \u22125.6 dB.", heretical(truth()))
        assertEquals(
            "Low bass raised +9.9 dB and highs up to +3.4 dB, against the midrange. Loudness Normalization returns the level this costs, so loudness is unchanged.",
            heretical(truth(netDb = -4.4, returned = 4.4f)),
        )
        assertEquals(
            "Low bass raised +9.9 dB and highs up to +3.4 dB, against the midrange; loudness \u22121.2 dB after Loudness Normalization returned 4.4 dB.",
            heretical(truth(returned = 4.4f)),
        )
    }

    @Test
    fun `with the term withheld the line is exactly the pre-gate string in each case, on both lanes`() {
        // Pinned literals, taken from BenedictionReadout.kt before the gate.
        val none = 0.0
        assertEquals("Low bass raised +9.9 dB, loudness \u22125.6 dB.", usb(tempered(upperGain = none), 0f))
        assertEquals("Low bass raised +9.9 dB. Loudness Normalization returns the level this costs, so loudness is unchanged.", usb(tempered(netDb = -4.4, upperGain = none), 4.4f))
        assertEquals("Low bass raised +9.9 dB, loudness \u22121.2 dB after Loudness Normalization returned 4.4 dB.", usb(tempered(upperGain = none), 4.4f))
        assertEquals("Low bass raised +9.9 dB, loudness \u22125.6 dB.", heretical(truth(upperGain = none)))
        assertEquals("Low bass raised +9.9 dB. Loudness Normalization returns the level this costs, so loudness is unchanged.", heretical(truth(netDb = -4.4, returned = 4.4f, upperGain = none)))
        assertEquals("Low bass raised +9.9 dB, loudness \u22121.2 dB after Loudness Normalization returned 4.4 dB.", heretical(truth(returned = 4.4f, upperGain = none)))
    }

    @Test
    fun `a figure that would print as 0_0 is absent, and the first that prints 0_1 is present`() {
        assertEquals("below the floor: 0.049368 prints +0.0", "+0.0", String.format(Locale.ROOT, "%+.1f", upperDb(0.0057)))
        assertEquals("Low bass raised +9.9 dB, loudness \u22125.6 dB.", usb(tempered(upperGain = 0.0057)))
        assertEquals("Low bass raised +9.9 dB, loudness \u22125.6 dB.", usb(tempered(upperGain = 0.001)))
        assertEquals("Low bass raised +9.9 dB, loudness \u22125.6 dB.", heretical(truth(upperGain = 0.0057)))
        assertEquals("above the floor: 0.050232 prints +0.1", "+0.1", String.format(Locale.ROOT, "%+.1f", upperDb(0.0058)))
        assertEquals("Low bass raised +9.9 dB and highs up to +0.1 dB, against the midrange; loudness \u22125.6 dB.", usb(tempered(upperGain = 0.0058)))
        assertEquals("Low bass raised +9.9 dB and highs up to +0.1 dB, against the midrange; loudness \u22125.6 dB.", heretical(truth(upperGain = 0.0058)))
        // a figure that is not finite or is negative is never a raise (nothing is printed, never "NaN")
        assertEquals("Low bass raised +9.9 dB, loudness \u22125.6 dB.", usb(tempered(upperGain = Double.NaN)))
        assertEquals("Low bass raised +9.9 dB, loudness \u22125.6 dB.", usb(tempered(upperGain = -0.2)))
    }

    @Test
    fun `the limit suffix survives with and without the term`() {
        val tail = " The lift has reached its limit, short of the level you chose."
        assertEquals("Low bass raised +9.9 dB and highs up to +3.4 dB, against the midrange; loudness \u22125.6 dB.$tail", usb(tempered(reaches = false), 0f))
        assertEquals("Low bass raised +9.9 dB, loudness \u22125.6 dB.$tail", usb(tempered(reaches = false, upperGain = 0.0), 0f))
        assertEquals(
            "Low bass raised +9.9 dB and highs up to +3.4 dB, against the midrange; loudness \u22121.2 dB after Loudness Normalization returned 4.4 dB.$tail",
            heretical(truth(reaches = false, returned = 4.4f)),
        )
        assertEquals("Low bass raised +9.9 dB, loudness \u22125.6 dB.$tail", heretical(truth(reaches = false, upperGain = 0.0)))
    }

    @Test
    fun `the figures print with a decimal point under a comma locale, and no negative zero is printed for the highs`() {
        val saved = Locale.getDefault()
        try {
            Locale.setDefault(Locale.GERMANY)
            assertEquals("Low bass raised +9.9 dB and highs up to +3.4 dB, against the midrange; loudness \u22125.6 dB.", usb(tempered()))
            assertEquals("Low bass raised +9.9 dB and highs up to +3.4 dB, against the midrange; loudness \u22125.6 dB.", heretical(truth()))
            val card = card(9.9, -5.6, 0f, 0.48)!!
            assertTrue(card, card.contains("highs +3.4 dB against the midrange") && !card.contains(","))
        } finally {
            Locale.setDefault(saved)
        }
        // g > 0 but tiny never yields "-0.0" or "+0.0" in the clause: the clause is absent instead
        for (g in listOf(1e-9, 1e-4, 0.0057)) {
            val l = usb(tempered(upperGain = g))
            assertFalse(l, l.contains("highs") || l.contains("\u22120.0 dB and") || l.contains("+0.0 dB and"))
        }
    }

    @Test
    fun `the shared lift function is 20 log10 of one plus g, and zero for a withheld, negative or non-finite gain`() {
        assertEquals(upperDb(0.48), com.voxmachinaaudio.player.engine.tempered.temperedUpperLiftDb(0.48), 1e-12)
        assertEquals("1.48 -> 3.40524", 3.40524, com.voxmachinaaudio.player.engine.tempered.temperedUpperLiftDb(0.48), 1e-4)
        for (g in listOf(0.0, -0.3, Double.NaN, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY)) {
            assertEquals("g=$g", 0.0, com.voxmachinaaudio.player.engine.tempered.temperedUpperLiftDb(g), 0.0)
        }
    }

    // ---- the Pipeline Card row ----

    @Test
    fun `the card row gains the highs figure between the lift and the loudness, and is today's string without the term`() {
        assertEquals("bass +9.9 dB · highs +3.4 dB against the midrange · loudness \u22125.6 dB", card(9.9, -5.6, 0f, 0.48))
        assertEquals("bass +9.9 dB · highs +3.4 dB against the midrange · loudness \u22121.2 dB", card(9.9, -5.6, 4.4f, 0.48))
        assertEquals("+9.9 dB · loudness \u22125.6 dB", card(9.9, -5.6, 0f, 0.0))
        assertEquals("+9.9 dB · loudness \u22121.2 dB", card(9.9, -5.6, 4.4f, 0.0))
        assertEquals("below the print floor: no highs figure", "+9.9 dB · loudness \u22125.6 dB", card(9.9, -5.6, 0f, 0.0057))
        // the whole cost returned: the figure's sign is the sum's, the lift and highs are as before
        val whole = card(9.9, -4.4, 4.4f, 0.48)!!
        assertTrue(whole, whole.startsWith("bass +9.9 dB · highs +3.4 dB against the midrange · loudness ") && whole.endsWith(" dB"))
        // null inputs still give null, with the term as without
        assertNull(card(null, -5.6, 0f, 0.48))
        assertNull(card(9.9, null, 0f, 0.48))
        assertNull(card(null, null, 0f, 0.0))
    }

    @Test
    fun `the engine card reads the figure off the displayed resolution and still gives one row, one string`() {
        val d = TemperedDisplay(tempered(), 7)
        val row = benedictionCardRowText(d, 4.4f)
        assertEquals("bass +9.9 dB · highs +3.4 dB against the midrange · loudness \u22121.2 dB", row)
        assertEquals("the engine card and the heretical card share one wording", row, card(9.9, -5.6, 4.4f, 0.48))
        assertEquals("one row: a single line, no break, no second row's label", 1, row!!.lines().size)
        assertFalse("the label is the card's existing one, the figure rides in its value", row.contains(BENEDICTION_CARD_ROW_LABEL))
        assertEquals("+9.9 dB · loudness \u22125.6 dB", benedictionCardRowText(TemperedDisplay(tempered(upperGain = 0.0), 7)))
        assertNull(benedictionCardRowText(TemperedDisplay(TemperedResolution.Identity(IdentityReason.NOT_MEASURED), 7), 1f))
        assertNull(benedictionCardRowText(null, 1f))
    }

    // ---- displayed = applied ----

    private val lift = setOf(TemperedTier.LIFT)

    /** The hand-worked row of TemperedResolutionUpperTermTest (lift only, notch 10, a = 1): g = min(g0, g_q) with g0 = sqrt(2.5) - 1 = 0.581139 (row A). */
    private fun row(withUpper: Boolean) = TemperedRow(
        fullPeakDbtp = 0.0, lowBandLevelDb = TemperedConstants.notchTargetDb(10) - 10.0 * log10(2.0), lowCornerHz = 63.0, lowPeakDbtp = 20.0 * log10(0.5), sourceEnvelopePeakDbtp = -12.0,
        shelfLowCross = 0.0, shelfLowPower = 1.0, shelfLoudnessCross = 0.5, shelfLoudnessPower = 0.5,
        emptyBand40Db = -10.0, emptyBand50Db = 0.0, emptyBand63Db = 2.0, emptyBand80Db = -3.0,
        synthBand40Db = 0.0, synthBand50Db = 0.0, synthBand63Db = 0.0, synthBand80Db = 0.0,
        shapingPeakDbtp = 3.0, bandReferenceDb = -20.0,
        shapingLoudnessCross = 0.02, shapingShelfLoudnessCross = 0.01, shapingLoudnessPower = 0.005,
        scanSampleRateHz = 48_000,
        upperPeakDbtp = 20.0 * log10(0.2),
        upperLoudnessCross = if (withUpper) 0.2 else null, upperShelfLoudnessCross = if (withUpper) 0.0 else null,
        upperShapingLoudnessCross = if (withUpper) 0.0 else null, upperLoudnessPower = if (withUpper) 0.5 else null,
    )

    @Test
    fun `the USB line prints exactly the figure the resolver applies, and a row without upper figures prints none`() {
        val r = TemperedResolution.resolve(row(withUpper = true), 10, FidelityPolicy.SOURCE_MATCHING, lift, 48_000) as TemperedResolution.Tempered
        assertEquals("row A: g = g0 = 0.581139", 0.581139, r.upperGain, 1e-6)
        val line = usb(r)
        val printed = String.format(Locale.ROOT, "%+.1f", 20.0 * log10(1.0 + r.upperGain))
        assertEquals("+3.98 rounds to +4.0", "+4.0", printed)
        assertTrue(line, line.contains("highs up to $printed dB"))
        // to the printed precision: the figure in the line, parsed, is within half a print step of the applied lift
        val shown = Regex("highs up to ([+-][0-9.]+) dB").find(line)!!.groupValues[1].toDouble()
        assertTrue("shown $shown vs applied ${upperDb(r.upperGain)}", abs(shown - upperDb(r.upperGain)) <= 0.05 + 1e-9)
        assertTrue(benedictionCardRowText(TemperedDisplay(r, 7))!!.contains("highs +${printed.removePrefix("+")} dB against the midrange"))

        // the row with the marker but no K products (a null is never read as 0): the term is withheld, the stage runs as before, and no highs figure is printed
        val none = TemperedResolution.resolve(row(withUpper = false), 10, FidelityPolicy.SOURCE_MATCHING, lift, 48_000) as TemperedResolution.Tempered
        assertEquals(0.0, none.upperGain, 0.0)
        assertFalse(usb(none).contains("highs"))
        assertFalse(benedictionCardRowText(TemperedDisplay(none, 7))!!.contains("highs"))
    }

    @Test
    fun `a term withheld at the session rate prints no highs figure and the line is the pre-gate line`() {
        // A session whose Nyquist (3 kHz at 6 kHz) is at or below the corner withholds the term: g = 0, today's figures exactly.
        val r = TemperedResolution.resolve(row(withUpper = true), 10, FidelityPolicy.SOURCE_MATCHING, lift, 6_000) as TemperedResolution.Tempered
        assertEquals(0.0, r.upperGain, 0.0)
        val line = usb(r)
        assertFalse(line, line.contains("highs"))
        assertEquals("Low bass raised ${String.format(Locale.ROOT, "%+.1f", r.liftDb)} dB, loudness ${String.format(Locale.ROOT, "%+.1f", r.netLevelDb)} dB.", line)
    }

    private fun snapshot() = HereticalDiagnosticsSnapshot(
        codec = BtCodec.UNKNOWN, sampleRateHz = 44_100, bitsPerSample = 16, isCodecWitnessed = false, deviceProductName = "Speaker", profile = null,
        outputRoute = HereticalRoute.Speaker, isNativeDsd = false,
    )

    @Test
    fun `the heretical figure maps from the snapshot to the truth to the line and the card, one figure`() {
        val snap = snapshot().copy(
            temperedActive = true, temperedLiftDb = 9.9, temperedNetLevelDb = -5.6, temperedReturnedDb = 4.4f, temperedReachesTarget = true, temperedDryReason = null,
            temperedBuiltNotch = 7, temperedUpperLiftDb = upperDb(0.48),
        )
        val t = hereticalStageTruthOf(HereticalDiagnostics(snap))!!
        assertEquals(upperDb(0.48), t.upperLiftDb!!, 0.0)
        val line = heretical(t)
        val card = benedictionCardRowTextOf(t.liftDb, t.netLevelDb, t.returnedDb, t.upperLiftDb)
        assertTrue(line, line.contains("highs up to +3.4 dB"))
        assertTrue(card!!, card.contains("highs +3.4 dB against the midrange"))
        val export = hereticalStageExportSummary(t)!!
        assertTrue(export, export.contains("upperLiftDb=${upperDb(0.48)}"))
        // a snapshot whose term is withheld carries 0, and every surface says none
        val dry = hereticalStageTruthOf(HereticalDiagnostics(snap.copy(temperedUpperLiftDb = 0.0)))!!
        assertEquals(0.0, dry.upperLiftDb!!, 0.0)
        assertFalse(heretical(dry).contains("highs"))
        assertFalse(benedictionCardRowTextOf(dry.liftDb, dry.netLevelDb, dry.returnedDb, dry.upperLiftDb)!!.contains("highs"))
        assertTrue("the export names the zero rather than going silent", hereticalStageExportSummary(dry)!!.contains("upperLiftDb=0.0"))
    }

    // ---- the forbidden copy, runtime half (the source half is in BenedictionUpperLiftSourcePinTest) ----

    @Test
    fun `no BassPrint line or card row this gate can produce carries a forbidden word`() {
        val strings = mutableListOf<String>()
        for (g in listOf(0.0, 0.0057, 0.0058, 0.2, 0.48, 0.9)) for (returned in listOf(0f, 4.4f, 1.5f)) for (reaches in listOf(true, false)) for (net in listOf(-5.6, -4.4, 0.6)) {
            strings += usb(tempered(netDb = net, reaches = reaches, upperGain = g), returned)
            strings += heretical(truth(netDb = net, returned = returned, reaches = reaches, upperGain = g))
            card(9.9, net, returned, g)?.let { strings += it }
        }
        assertTrue(strings.size > 100)
        for (s in strings) for (word in FORBIDDEN_COPY) {
            assertFalse("'$word' in: $s", s.contains(word, ignoreCase = true))
        }
    }

    companion object {
        /** The campaign's section 16, binding: what must not travel into user-facing copy. Shared with the source pin by value (kept as a literal list in each file). */
        val FORBIDDEN_COPY = listOf("clarity", "masking", "mask", "V shape", "V-shape", "intended voice", "restores", "of 13", "2 %", "2%")
    }
}
