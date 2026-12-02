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

package com.voxmachinaaudio.player.ui.diagnostics

import com.voxmachinaaudio.player.audio.diagnostics.ModulatorAdmissionDiagnostics
import com.voxmachinaaudio.player.audio.diagnostics.ModulatorWatchDiagnostics
import com.voxmachinaaudio.player.audio.dsd.DsdRate
import com.voxmachinaaudio.player.doctrine.ModulatedRenderFixtures
import com.voxmachinaaudio.player.ui.diagnostics.ModulationStageDerivation.SectionRow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Locale

/**
 * Rite of the Beheld Loop (G1) - the row functions of the Advanced Diagnostics DSD MODULATION section
 * in [ModulationStageDerivation]: the unit, rate, watch, loop-event and admission groups. Every
 * expected string is hand-written from the published figures, never produced by calling the code
 * under test. Attestation standard: `Doctrine/test_attestation_charter.md`.
 */
class ModulationSectionRowsTest {

    private val dash = "—"

    private fun watch(
        verdict: String = "HEALTHY",
        gated: Boolean = false,
        samples: Int = 25,
        spanMs: Long = 2_500L,
        busyFraction: Double? = 0.4567,
        decoderShare: Double? = 0.1234,
        overloads: Long = 2L,
        clips: Long = 17L,
        nonFinite: Long = 0L,
    ) = ModulatorWatchDiagnostics(verdict, gated, samples, spanMs, busyFraction, decoderShare, overloads, clips, nonFinite)

    private fun admission(
        verdict: String = "HEALTHY",
        fillElapsedMs: Long = 812L,
        timedOut: Boolean = false,
        modulatorLoad: Double? = 0.5,
        loadWindow: String? = "STEADY_EXCLUDING_WARMUP",
    ) = ModulatorAdmissionDiagnostics(verdict, fillElapsedMs, timedOut, modulatorLoad, loadWindow, wholeFillLoad = 0.9)

    /**
     * TA1 (what tested): [ModulationStageDerivation.unitRows] for the DSD256, 7th-order, "x64",
     *   -6.02 dB, trimmed fixture returns exactly four rows labelled "Modulation", "Oversample",
     *   "Mod Headroom", "Mod Delay" with the text of the Signal Path card's derivation; for a
     *   DSD128 / 3rd-order / untrimmed unit the target, oversample and delay rows change to
     *   "DSD128 · 3rd order", "147/80 → ×32" and "not trimmed".
     * TA2 (user-observable): The DSD MODULATION section states, under short plain labels, the same
     *   rate, loop order, oversampling, headroom reference and delay posture that the Signal Path
     *   card states for the stream - one account of the unit, in two places, never two stories.
     * TA3 (semantics): `charter.I` (fidelity truth); `diag.P4` (no figure is invented: each row is
     *   the render truth's own text); `ui_canonical_registry.md` §V.V4 (plain technical register).
     */
    @Test
    fun `the unit group is the four existing rows under their short labels`() {
        assertEquals(
            listOf(
                SectionRow("Modulation", "DSD256 · 7th order"),
                SectionRow("Oversample", "×64"),
                SectionRow("Mod Headroom", "−6.02 dB · intrinsic — SACD 50 % modulation reference"),
                SectionRow("Mod Delay", "trimmed"),
            ),
            ModulationStageDerivation.unitRows(ModulatedRenderFixtures.modulated()),
        )
        val other = ModulationStageDerivation.unitRows(
            ModulatedRenderFixtures.modulated(rate = DsdRate.DSD128, oversampleStage = "147/80 -> x32", loopOrder = 3, leadingDelayTrimmed = false),
        )
        assertEquals(
            listOf("DSD128 · 3rd order", "147/80 → ×32", "−6.02 dB · intrinsic — SACD 50 % modulation reference", "not trimmed"),
            other.map { it.value },
        )
    }

    /**
     * TA1 (what tested): [ModulationStageDerivation.unitRows] with a null render returns exactly four
     *   rows labelled "Modulation", "Oversample", "Mod Headroom", "Mod Delay", in that order, each
     *   with the value "—"; the labels are the ones the non-null output carries.
     * TA2 (user-observable): The DSD MODULATION section always shows. When no modulated render is
     *   playing (nothing playing yet, between tracks, or a PCM or native DSD stream) the listener
     *   reads the four unit rows as "—" (not published), never a rate, an oversampling factor or a
     *   headroom figure belonging to nothing, and never a row that has quietly vanished.
     * TA3 (semantics): `diag.P4` (absence is stated as "—", never a stand-in number); Rite of the
     *   Beheld Loop campaign Amendment A (the section never hides: absent data reads "—"); the
     *   `ModulationStageDerivation.unitRows` KDoc (every row reads "—" while the render is null).
     */
    @Test
    fun `the unit group reads a dash on every row when there is no modulated render`() {
        val rows = ModulationStageDerivation.unitRows(null)
        assertEquals(
            listOf(
                SectionRow("Modulation", dash),
                SectionRow("Oversample", dash),
                SectionRow("Mod Headroom", dash),
                SectionRow("Mod Delay", dash),
            ),
            rows,
        )
        assertEquals(
            listOf("Modulation", "Oversample", "Mod Headroom", "Mod Delay"),
            ModulationStageDerivation.unitRows(ModulatedRenderFixtures.modulated()).map { it.label },
        )
    }

    /**
     * TA1 (what tested): [ModulationStageDerivation.rateRows] with (null, null) returns
     *   "Stored Rate" = "unset" and "Rate Cap" = "none"; with (DSD128, DSD64) returns "DSD128" and
     *   "DSD64"; with (DSD256, null) returns "DSD256" and "none".
     * TA2 (user-observable): A listener who has chosen no DSD rate reads "unset" (the DAC's lowest
     *   applies), not a blank or a guessed rate; a rate the Engine is holding down shows beside the
     *   rate the listener chose, so a hold is never mistaken for the listener's choice.
     * TA3 (semantics): `diag.P4` (unknown is stated, never fabricated); the stored rate is never
     *   rewritten by the Engine (`ModulatedRateCap.kt` `effectiveModulatedRate` KDoc); the section
     *   prints no effective-rate row (campaign fork F2).
     */
    @Test
    fun `the rate group names the stored rate and the cap, with unset and none for absence`() {
        assertEquals(
            listOf(SectionRow("Stored Rate", "unset"), SectionRow("Rate Cap", "none")),
            ModulationStageDerivation.rateRows(null, null),
        )
        assertEquals(
            listOf(SectionRow("Stored Rate", "DSD128"), SectionRow("Rate Cap", "DSD64")),
            ModulationStageDerivation.rateRows(DsdRate.DSD128, DsdRate.DSD64),
        )
        assertEquals(
            listOf(SectionRow("Stored Rate", "DSD256"), SectionRow("Rate Cap", "none")),
            ModulationStageDerivation.rateRows(DsdRate.DSD256, null),
        )
    }

    /**
     * TA1 (what tested): [ModulationStageDerivation.watchRows] for a published reading (HEALTHY,
     *   not gated, 25 samples over 2 500 ms, busy 0.4567, decoder share 0.1234) returns the five
     *   rows "Watch Verdict" HEALTHY, "Watch Gated" No, "Mod Busy" 0.457, "Decoder Share" 0.123,
     *   "Watch Window" "25 samples / 2500 ms"; a gated reading prints "Yes"; one sample prints
     *   "1 sample"; a verdict with a cause suffix prints verbatim; null fractions print "—".
     * TA2 (user-observable): The listener reads the modulator watch's own verdict and the figures
     *   it judged, at the precision of the export, and a window the watch could not measure shows
     *   "—" rather than a made-up number.
     * TA3 (semantics): `diag.P4` (unknown is "—", absent > fabricated); the `ModulatorDiagnostics.kt`
     *   KDoc (every figure is what the watch published); `ModulatorWatchDiagnostics` KDoc (a figure
     *   is null when the window had no span).
     */
    @Test
    fun `the watch group prints the published reading and a dash for a figure the watch lacked`() {
        assertEquals(
            listOf(
                SectionRow("Watch Verdict", "HEALTHY"),
                SectionRow("Watch Gated", "No"),
                SectionRow("Mod Busy", "0.457"),
                SectionRow("Decoder Share", "0.123"),
                SectionRow("Watch Window", "25 samples / 2500 ms"),
            ),
            ModulationStageDerivation.watchRows(watch()),
        )
        val gated = ModulationStageDerivation.watchRows(
            watch(verdict = "UNCERTAIN_STARVATION:DECODER_BOUND", gated = true, samples = 1, spanMs = 0L, busyFraction = null, decoderShare = null),
        )
        assertEquals(
            listOf(
                SectionRow("Watch Verdict", "UNCERTAIN_STARVATION:DECODER_BOUND"),
                SectionRow("Watch Gated", "Yes"),
                SectionRow("Mod Busy", dash),
                SectionRow("Decoder Share", dash),
                SectionRow("Watch Window", "1 sample / 0 ms"),
            ),
            gated,
        )
    }

    /**
     * TA1 (what tested): [ModulationStageDerivation.watchRows] and [ModulationStageDerivation.loopEventRows]
     *   with a null reading return five and three rows whose every value is "—", under the same
     *   labels as a present reading; [ModulationStageDerivation.loopEventRows] for (2, 17, 0) returns
     *   "Overloads" 2, "Clips" 17, "Non-Finite" 0, and for 1 234 567 clips prints "1234567" (no grouping).
     * TA2 (user-observable): While a modulated session's render is present but the watch has not
     *   yet published its first reading, the watch and loop-event rows read "—" (not published),
     *   never a zero that looks like a measurement; the loop-event counts are plain whole numbers a
     *   listener can copy.
     * TA3 (semantics): `diag.P4` (unknown is "—", never zero); `ModulatorWatchDiagnostics` KDoc (the
     *   loop-event totals are session-cumulative, published with the watch).
     */
    @Test
    fun `the watch and loop-event groups read a dash on every row before the first publication`() {
        val watchRows = ModulationStageDerivation.watchRows(null)
        assertEquals(listOf("Watch Verdict", "Watch Gated", "Mod Busy", "Decoder Share", "Watch Window"), watchRows.map { it.label })
        assertEquals(List(5) { dash }, watchRows.map { it.value })
        val loopRows = ModulationStageDerivation.loopEventRows(null)
        assertEquals(listOf("Overloads", "Clips", "Non-Finite"), loopRows.map { it.label })
        assertEquals(List(3) { dash }, loopRows.map { it.value })

        assertEquals(
            listOf(SectionRow("Overloads", "2"), SectionRow("Clips", "17"), SectionRow("Non-Finite", "0")),
            ModulationStageDerivation.loopEventRows(watch()),
        )
        assertEquals("1234567", ModulationStageDerivation.loopEventRows(watch(clips = 1_234_567L))[1].value)
    }

    /**
     * TA1 (what tested): [ModulationStageDerivation.admissionRows] for a record (HEALTHY, 812 ms,
     *   not timed out, load 0.5, STEADY_EXCLUDING_WARMUP) returns "Admission" HEALTHY, "Fill
     *   Time" "812 ms", "Timed Out" No, "Mod Load" 0.500, "Load Window" STEADY_EXCLUDING_WARMUP; for a
     *   timed-out record with fillElapsedMs = -1 (the publisher's sentinel) or any other negative,
     *   no load and no window returns "Fill Time" "—", "Timed Out" Yes, "Mod Load" "—", "Load Window"
     *   "—"; for null returns the same five labels ("Admission", "Fill Time", "Timed Out", "Mod
     *   Load", "Load Window"), each with the value "—". The whole-fill load (a published field
     *   outside the lock) is not printed.
     * TA2 (user-observable): After a modulated launch is refused or admitted the listener reads what
     *   that launch's first fill did, as the admission record the screen heads "Last Modulated Launch"
     *   (the heading is the screen's); a fill that produced no timing shows "—" rather than a
     *   fabricated duration; with no record (no modulated launch since the Engine started) the five
     *   rows read "—" under the heading, never a verdict or a time belonging to no launch.
     * TA3 (semantics): `diag.P4` (a missing figure is "—", never invented: -1 is the publisher's
     *   "no figure" sentinel, `preAdmissionDiagnostics`); `ModulatorAdmissionDiagnostics` KDoc (the
     *   record survives a session reset and is overwritten by the next launch); Rite of the Beheld
     *   Loop campaign Amendment A (the section never hides: the group shows "—" rows when empty).
     */
    @Test
    fun `the admission group is the last launch's record, with a dash for each figure or record missing`() {
        assertEquals(
            listOf(
                SectionRow("Admission", "HEALTHY"),
                SectionRow("Fill Time", "812 ms"),
                SectionRow("Timed Out", "No"),
                SectionRow("Mod Load", "0.500"),
                SectionRow("Load Window", "STEADY_EXCLUDING_WARMUP"),
            ),
            ModulationStageDerivation.admissionRows(admission()),
        )
        assertEquals(
            listOf(
                SectionRow("Admission", "COST_STARVATION"),
                SectionRow("Fill Time", dash),
                SectionRow("Timed Out", "Yes"),
                SectionRow("Mod Load", dash),
                SectionRow("Load Window", dash),
            ),
            ModulationStageDerivation.admissionRows(
                admission(verdict = "COST_STARVATION", fillElapsedMs = -1L, timedOut = true, modulatorLoad = null, loadWindow = null),
            ),
        )
        assertEquals(dash, ModulationStageDerivation.admissionRows(admission(fillElapsedMs = -5L))[1].value)
        assertEquals("0 ms", ModulationStageDerivation.admissionRows(admission(fillElapsedMs = 0L))[1].value)
        assertEquals(
            listOf(
                SectionRow("Admission", dash),
                SectionRow("Fill Time", dash),
                SectionRow("Timed Out", dash),
                SectionRow("Mod Load", dash),
                SectionRow("Load Window", dash),
            ),
            ModulationStageDerivation.admissionRows(null),
        )
    }

    /**
     * TA1 (what tested): With the JVM default locale set to a comma-decimal locale (Germany), the
     *   watch and admission figures still print with a point ("0.457", "0.500"); the default is
     *   restored afterwards. Also asserts the twenty-eight rows of all groups (nineteen with figures,
     *   nine more from the null unit and null admission rows) have labels of at most 14 characters
     *   and that no label or value contains the word "loss".
     * TA2 (user-observable): A listener whose phone is set to a comma-decimal language reads the
     *   same figures, in the same form, as the export and as every other listener; the labels fit
     *   the narrow label column on a compact screen.
     * TA3 (semantics): `Locale.ROOT` formatting discipline of the file (`signedDb`); the Rate
     *   Witness label precedent (labels at most 14 characters); the file's KDoc rule that headroom is
     *   never a "loss".
     */
    @Test
    fun `figures ignore the device locale and every label fits the label column`() {
        val saved = Locale.getDefault()
        try {
            Locale.setDefault(Locale.GERMANY)
            assertEquals("0.457", ModulationStageDerivation.watchRows(watch())[2].value)
            assertEquals("0.500", ModulationStageDerivation.admissionRows(admission())[3].value)
        } finally {
            Locale.setDefault(saved)
        }
        val all = ModulationStageDerivation.unitRows(ModulatedRenderFixtures.modulated()) +
            ModulationStageDerivation.rateRows(DsdRate.DSD128, DsdRate.DSD64) +
            ModulationStageDerivation.watchRows(watch()) +
            ModulationStageDerivation.loopEventRows(watch()) +
            ModulationStageDerivation.admissionRows(admission()) +
            ModulationStageDerivation.unitRows(null) +
            ModulationStageDerivation.admissionRows(null)
        assertEquals(28, all.size)
        assertTrue(all.filter { it.label.length > 14 }.toString(), all.all { it.label.length <= 14 })
        assertFalse(all.any { (it.label + it.value).contains("loss", ignoreCase = true) })
    }
}
