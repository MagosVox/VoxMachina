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

import com.voxmachinaaudio.player.audio.PayloadFormat
import com.voxmachinaaudio.player.audio.diagnostics.ModulatorAdmissionDiagnostics
import com.voxmachinaaudio.player.audio.diagnostics.ModulatorWatchDiagnostics
import com.voxmachinaaudio.player.audio.diagnostics.PlaybackDiagnostics
import com.voxmachinaaudio.player.audio.diagnostics.RenderFidelity
import com.voxmachinaaudio.player.audio.diagnostics.RenderTruth
import com.voxmachinaaudio.player.audio.dsd.DsdRate
import com.voxmachinaaudio.player.common.FidelityPolicy
import com.voxmachinaaudio.player.doctrine.ModulatedRenderFixtures
import com.voxmachinaaudio.player.ui.diagnostics.ModulationStageDerivation.SectionGroup
import com.voxmachinaaudio.player.ui.diagnostics.ModulationStageDerivation.SectionRow
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Rite of the Beheld Loop (G1, Amendment A) - what the groups of the Advanced Diagnostics DSD
 * MODULATION section read, in what order and under which heading: the truth table of
 * [modulationSectionGroupsFor] over render (modulated / not) x modulatorWatch (null / present) x
 * modulatorAdmission (null / present). The section and all five groups show in every cell; the
 * watch and loop-event rows read figures only with a modulated render AND a published watch.
 * Side-effect-free selector tests, the house substitute for Compose UI tests (see
 * [AdvancedDiagnosticsScreenRateWitnessRowTest]). Expected groups are hand-written literals.
 * Attestation standard: `Doctrine/test_attestation_charter.md`.
 */
class AdvancedDiagnosticsScreenModulationSectionTest {

    private val dash = "—"

    private val modulatedRender = ModulatedRenderFixtures.modulated()
    private val watch = ModulatorWatchDiagnostics("HEALTHY", false, 25, 2_500L, 0.4, 0.1, 3L, 5L, 7L)
    private val admission = ModulatorAdmissionDiagnostics("HEALTHY", 800L, false, 0.5, "WHOLE_FILL")

    private fun diag(
        render: RenderTruth?,
        watch: ModulatorWatchDiagnostics?,
        admission: ModulatorAdmissionDiagnostics?,
    ) = PlaybackDiagnostics(
        render = render,
        modulatorWatch = watch,
        modulatorAdmission = admission,
        modulatedStoredRate = DsdRate.DSD128,
        modulatedRateCap = null,
    )

    private val unitGroup = SectionGroup(
        null,
        listOf(
            SectionRow("Modulation", "DSD256 · 7th order"),
            SectionRow("Oversample", "×64"),
            SectionRow("Mod Headroom", "−6.02 dB · intrinsic — SACD 50 % modulation reference"),
            SectionRow("Mod Delay", "trimmed"),
        ),
    )
    private val unitAbsent = SectionGroup(
        null,
        listOf(
            SectionRow("Modulation", dash), SectionRow("Oversample", dash),
            SectionRow("Mod Headroom", dash), SectionRow("Mod Delay", dash),
        ),
    )
    private val rateGroup = SectionGroup(null, listOf(SectionRow("Stored Rate", "DSD128"), SectionRow("Rate Cap", "none")))
    private val watchPending = SectionGroup(
        null,
        listOf(
            SectionRow("Watch Verdict", dash), SectionRow("Watch Gated", dash), SectionRow("Mod Busy", dash),
            SectionRow("Decoder Share", dash), SectionRow("Watch Window", dash),
        ),
    )
    private val loopPending = SectionGroup(
        null,
        listOf(SectionRow("Overloads", dash), SectionRow("Clips", dash), SectionRow("Non-Finite", dash)),
    )
    private val watchPublished = SectionGroup(
        null,
        listOf(
            SectionRow("Watch Verdict", "HEALTHY"), SectionRow("Watch Gated", "No"), SectionRow("Mod Busy", "0.400"),
            SectionRow("Decoder Share", "0.100"), SectionRow("Watch Window", "25 samples / 2500 ms"),
        ),
    )
    private val loopPublished = SectionGroup(
        null,
        listOf(SectionRow("Overloads", "3"), SectionRow("Clips", "5"), SectionRow("Non-Finite", "7")),
    )
    private val admissionGroup = SectionGroup(
        "Last Modulated Launch",
        listOf(
            SectionRow("Admission", "HEALTHY"),
            SectionRow("Fill Time", "800 ms"),
            SectionRow("Timed Out", "No"),
            SectionRow("Mod Load", "0.500"),
            SectionRow("Load Window", "WHOLE_FILL"),
        ),
    )

    private val admissionAbsent = SectionGroup(
        "Last Modulated Launch",
        listOf(
            SectionRow("Admission", dash),
            SectionRow("Fill Time", dash),
            SectionRow("Timed Out", dash),
            SectionRow("Mod Load", dash),
            SectionRow("Load Window", dash),
        ),
    )

    /**
     * TA1 (what tested): Feeds [modulationSectionGroupsFor] every one of the eight combinations of a
     *   modulated render (present / absent), a published watch (present / absent) and a retained
     *   admission record (present / absent), and asserts for each the FULL ordered list of five
     *   groups against a hand-written literal: unit, rate, watch, loop events, then the admission
     *   group under the heading "Last Modulated Launch". The unit rows are the render's figures
     *   with a modulated render and "—" without; the watch and loop-event rows are the published
     *   figures only with a modulated render and a watch, and "—" otherwise (a published watch
     *   without a modulated render reads "—"); the admission rows are the record's figures with a
     *   record and "—" without. The rate rows are the stored rate DSD128 and the cap "none" in
     *   every cell.
     * TA2 (user-observable): The DSD MODULATION section never disappears. With nothing modulated
     *   playing and no launch recorded, the listener still reads every label with "—" beside it (and
     *   the stored rate and cap); while a Modulated session plays they read its unit, watch and
     *   loop-event figures (the watch rows "—" until the first figures arrive); with no modulated
     *   session playing, a watch reading left from a prior session is not shown as if it described
     *   what is playing now; after a launch they read its admission record under a heading that
     *   names it the last launch's. A missing figure is never mistaken for a zero or a healthy
     *   verdict.
     * TA3 (semantics): Rite of the Beheld Loop campaign Amendment A (section 8: the section never
     *   hides; all five groups show in the section 3 order; absent data reads "—"); Amendment B
     *   (section 9, the Regent's F4 (a) ruling, 2026-10-27: the watch and loop-event rows read "—"
     *   without a modulated render, because the watch carries no session identity and the render
     *   type is its only attribution, diag.P4); `diag.P4` (unpublished is "—", never a stand-in).
     */
    @Test
    fun `every cell yields all five groups and absent data reads a dash`() {
        for (modulated in listOf(true, false)) {
            for (hasWatch in listOf(true, false)) {
                for (hasAdmission in listOf(true, false)) {
                    val actual = modulationSectionGroupsFor(
                        diag(
                            render = if (modulated) modulatedRender else null,
                            watch = if (hasWatch) watch else null,
                            admission = if (hasAdmission) admission else null,
                        ),
                    )
                    val cell = "modulated=$modulated watch=$hasWatch admission=$hasAdmission"
                    val expected = listOf(
                        if (modulated) unitGroup else unitAbsent,
                        rateGroup,
                        if (modulated && hasWatch) watchPublished else watchPending,
                        if (modulated && hasWatch) loopPublished else loopPending,
                        if (hasAdmission) admissionGroup else admissionAbsent,
                    )
                    assertEquals(cell, expected, actual)
                }
            }
        }
    }

    /**
     * TA1 (what tested): Feeds [modulationSectionGroupsFor] a PCM render and a native DSD render, each
     *   with and without an admission record (and with and without a published watch), and asserts
     *   the unit group is the four "—" rows in every case (never the modulated figures), the rate group
     *   is DSD128 / none, the watch and loop-event rows are "—" even when a watch is published (it
     *   cannot belong to a PCM or native DSD stream), and the admission group is as published.
     * TA2 (user-observable): Playing an ordinary PCM or native DSD track still shows the DSD
     *   MODULATION section, but its unit rows read "—": the section never makes the PCM or native
     *   DSD stream look modulated (no rate in force, no oversampling, no loop order is claimed for it,
     *   and no modulator watch reading from an earlier session is attributed to it).
     * TA3 (semantics): Rite of the Beheld Loop campaign Amendment A (the section never hides; absent
     *   unit data reads "—"); the sibling-variant rule (`ModulatedRenderCensusTest`): a native
     *   `DsdRender` is not a `ModulatedDsdRender`; `charter.I` (never mislabel the stream).
     */
    @Test
    fun `a PCM or native DSD render reads a dash on the unit rows`() {
        val pcm = RenderTruth.PcmRender(
            outputSampleRateHz = 44_100,
            outputBitDepth = 16,
            outputChannelCount = 2,
            payloadFormat = PayloadFormat.S24_3LE,
            resamplerMode = null,
            resampleRatio = null,
            channelTransforms = emptyList(),
            headroomDb = null,
            fidelity = RenderFidelity.BIT_PERFECT,
        )
        val nativeDsd = ModulatedRenderFixtures.nativeDsd()
        for (render in listOf(pcm, nativeDsd)) {
            assertEquals(
                listOf(unitAbsent, rateGroup, watchPending, loopPending, admissionAbsent),
                modulationSectionGroupsFor(diag(render, watch = null, admission = null)),
            )
            assertEquals(
                "a published watch is withheld from the rows without a modulated render",
                listOf(unitAbsent, rateGroup, watchPending, loopPending, admissionAbsent),
                modulationSectionGroupsFor(diag(render, watch = watch, admission = null)),
            )
            assertEquals(
                listOf(unitAbsent, rateGroup, watchPending, loopPending, admissionGroup),
                modulationSectionGroupsFor(diag(render, watch = watch, admission = admission)),
            )
        }
    }

    /**
     * TA1 (what tested): Feeds [modulationSectionGroupsFor] a diagnostics value whose live
     *   `configuredFidelityPolicy` is BIT_PERFECT while the render is modulated, and one whose policy
     *   is MODULATED_DSD while the render is not; asserts each yields five groups, the first with
     *   the unit figures and the second with the four "—" unit rows.
     * TA2 (user-observable): A listener who changes the fidelity policy mid-track still reads the
     *   unit figures of the Modulated session that is actually playing, and does not see unit
     *   figures appear for a stream that is not modulated just because the policy now names the
     *   Modulated one.
     * TA3 (semantics): Campaign lock "Section presence", as amended by Amendment A: the unit rows
     *   follow the session's render, never `configuredFidelityPolicy` (live, may differ from the
     *   session's - `PlaybackDiagnostics` KDoc).
     */
    @Test
    fun `the live policy does not change the unit rows`() {
        val modulatedUnderOtherPolicy = diag(modulatedRender, null, null).copy(configuredFidelityPolicy = FidelityPolicy.BIT_PERFECT)
        val modulatedGroups = modulationSectionGroupsFor(modulatedUnderOtherPolicy)
        assertEquals(5, modulatedGroups.size)
        assertEquals(unitGroup, modulatedGroups.first())
        val creedPolicyNoModulatedRender = diag(null, null, null).copy(configuredFidelityPolicy = FidelityPolicy.MODULATED_DSD)
        val creedGroups = modulationSectionGroupsFor(creedPolicyNoModulatedRender)
        assertEquals(5, creedGroups.size)
        assertEquals(unitAbsent, creedGroups.first())
    }
}
