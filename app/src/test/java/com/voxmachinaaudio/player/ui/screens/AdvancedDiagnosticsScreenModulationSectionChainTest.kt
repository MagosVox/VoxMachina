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

import com.voxmachinaaudio.player.audio.diagnostics.EngineDiagnosticsPublisher
import com.voxmachinaaudio.player.audio.diagnostics.ModulatorAdmissionDiagnostics
import com.voxmachinaaudio.player.audio.dsd.DsdRate
import com.voxmachinaaudio.player.doctrine.ModulatedRenderFixtures
import com.voxmachinaaudio.player.ui.diagnostics.ModulationStageDerivation.SectionGroup
import com.voxmachinaaudio.player.ui.diagnostics.ModulationStageDerivation.SectionRow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test

/**
 * Rite of the Beheld Loop (G1, Amendments A and B) - chain-level proof of the Advanced Diagnostics
 * DSD MODULATION section, which always shows all five groups.
 * [AdvancedDiagnosticsScreenModulationSectionTest] pins [modulationSectionGroupsFor] over hand-fed
 * values; this class drives the REAL [EngineDiagnosticsPublisher] through the order its writers are
 * called in production (`updateModulatedRates`, `updateModulatorAdmission`, `setStaticTier`,
 * `updateModulatorWatch`, `clearSourceRenderForTransition`, `resetSession`) and asserts the FULL
 * ordered output of the very function the screen's call site lays out, against hand-written
 * literals: swapping the stored rate and the cap, dropping a group, hiding a group whose data is
 * absent, or reordering the groups fails here. Attestation standard:
 * `Doctrine/test_attestation_charter.md`.
 */
class AdvancedDiagnosticsScreenModulationSectionChainTest {

    private val dash = "—"

    private fun admission(verdict: String, fillElapsedMs: Long = 800L) =
        ModulatorAdmissionDiagnostics(verdict, fillElapsedMs, timedOut = false, modulatorLoad = 0.5, loadWindow = "WHOLE_FILL")

    private fun EngineDiagnosticsPublisher.adoptModulated() = setStaticTier(
        source = null,
        render = ModulatedRenderFixtures.modulated(),
        device = null,
        resamplerConfig = null,
        transportConfig = null,
    )

    private val unit = SectionGroup(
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
    private val rate = SectionGroup(null, listOf(SectionRow("Stored Rate", "DSD128"), SectionRow("Rate Cap", "DSD64")))
    private val rateUnset = SectionGroup(null, listOf(SectionRow("Stored Rate", "unset"), SectionRow("Rate Cap", "none")))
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
            SectionRow("Watch Verdict", "HEALTHY"), SectionRow("Watch Gated", "No"), SectionRow("Mod Busy", "0.457"),
            SectionRow("Decoder Share", "0.123"), SectionRow("Watch Window", "25 samples / 2500 ms"),
        ),
    )
    private val loopPublished = SectionGroup(
        null,
        listOf(SectionRow("Overloads", "2"), SectionRow("Clips", "17"), SectionRow("Non-Finite", "0")),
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

    private fun admissionGroup(verdict: String, fillTime: String) = SectionGroup(
        "Last Modulated Launch",
        listOf(
            SectionRow("Admission", verdict),
            SectionRow("Fill Time", fillTime),
            SectionRow("Timed Out", "No"),
            SectionRow("Mod Load", "0.500"),
            SectionRow("Load Window", "WHOLE_FILL"),
        ),
    )

    /**
     * TA1 (what tested): Drives the REAL [EngineDiagnosticsPublisher] through the production order of
     *   a launch: the admitting launch publishes its own admission record (`updateModulatorAdmission`)
     *   BEFORE its session is adopted (`setStaticTier`), and a refused launch publishes its record and
     *   leaves no adoption. The walk is: the idle state of a fresh Engine (before any launch) ->
     *   `updateModulatedRates` (DSD128, cap DSD64) -> a refused launch (`updateModulatorAdmission`
     *   with no figure for the fill time, no adoption) -> an admitted launch (its own
     *   `updateModulatorAdmission`, then `setStaticTier` with a modulated render) ->
     *   `updateModulatorWatch` -> `clearSourceRenderForTransition` -> `resetSession` (the prior
     *   session's teardown) -> the next admitted launch (its own record, then `setStaticTier`) ->
     *   `updateModulatorWatch` -> `resetSession` -> a later refused launch. At each state it asserts
     *   the full ordered output of [modulationSectionGroupsFor] against hand-written groups, always
     *   five. Expected: on the fresh Engine [unit "—", rate "unset" / "none", watch "—", loop events
     *   "—", admission "—"]; with the rates published the same with the rate rows filled; after the
     *   refused launch the admission group holds its record and no session group has changed; when
     *   the admitted launch is adopted [unit, rate, pending watch, pending loop events, that
     *   launch's admission]; the published watch and loop-event figures after the watch publishes;
     *   after the transition clear the unit, watch and loop-event rows all read "—" although the
     *   watch is still published (it is withheld while the render is absent); after the teardown's
     *   `resetSession`, `modulatorWatch` null, the unit, watch and loop-event rows read "—" and the
     *   rate and admission groups are unchanged; after the next launch is adopted the unit figures
     *   and its own record, with the watch and loop-event rows pending until its first watch
     *   publication; after the final `resetSession` the unit, watch and loop-event rows "—", the
     *   record and the rates unchanged; the later refused launch's record then replaces the retained
     *   one. The re-adoption follows the production order at a cold start: the tap-time transition
     *   clear, then the prior session's `cleanupSessionState` -> `resetSession`, then the next
     *   launch's record, then its `setStaticTier`.
     * TA2 (user-observable): The DSD MODULATION section is on screen from the first moment the
     *   Engine runs, every figure "—" until it exists. After a refused Modulated launch the listener
     *   can read what the launch's first fill did, under a heading naming it the last launch's,
     *   beside the stored rate and cap in the right rows, while the unit, watch and loop-event rows
     *   stay "—" because nothing is playing; while a Modulated session plays they see its unit,
     *   rate, watch and loop-event rows and that launch's own record; between tracks (cold-start
     *   transition) the unit, watch and loop-event figures read "—" (not shown), never the prior
     *   run's last reading; after the session ends the unit, watch and loop-event figures read "—"
     *   and the rate rows and the last launch's record stay, until the next launch replaces that
     *   record; once the prior session's teardown has run (`resetSession`), a new session's watch
     *   rows read "—" until its own first watch publication, never the previous session's last
     *   reading. (If `cleanupSessionState` throws before `resetSession`, the prior watch survives
     *   under the next modulated render; the defect is declared in the `selectRateWitnessRow`
     *   KDoc and this test does not exercise it.)
     * TA3 (semantics): Rite of the Beheld Loop campaign Amendment A (section 8: the section never
     *   hides; all five groups show in the section 3 order; absent data reads "—") and the section 3
     *   lifetime table (unit: session; rate: engine; watch and loop events: session; admission:
     *   retained); Amendment B (section 9, the Regent's F4 (a) ruling: the watch and loop-event
     *   rows read "—" without a modulated render, because the watch carries no session identity and
     *   the render type is its only attribution); the `EngineDiagnosticsPublisher.resetSession`
     *   body and its inline comment (the watch is nulled; the rate facts and the admission record
     *   stay); the `updateModulatorWatch` KDoc ("cleared by resetSession"); the
     *   `updateModulatedRates` KDoc ("resetSession leaves it alone"); the
     *   `ModulatorAdmissionDiagnostics` KDoc ("kept across a session reset"); the
     *   `clearSourceRenderForTransition` KDoc (render is nulled by both); `diag.P4` (absence, not
     *   stand-ins: an unpublished figure is "—", never the last session's reading); and the
     *   `SessionCreationDispatcher` modulated arm, which publishes the launch's admission record
     *   before it installs the session and throws on a CostStarvation verdict before any
     *   adoption.
     */
    @Test
    fun `the full ordered output follows the published life - watch and render clear, admission and rates survive`() {
        val publisher = EngineDiagnosticsPublisher()
        val refused = admission("COST_STARVATION", fillElapsedMs = -1L)
        val admittedFirst = admission("HEALTHY", fillElapsedMs = 812L)
        val admittedSecond = admission("HEALTHY", fillElapsedMs = 790L)
        val refusedLater = admission("COST_STARVATION", fillElapsedMs = 650L)

        // A fresh Engine, before any launch: all five groups, every figure absent.
        assertEquals(
            listOf(unitAbsent, rateUnset, watchPending, loopPending, admissionAbsent),
            modulationSectionGroupsFor(publisher.diagnostics.value),
        )

        // The engine publishes its rate facts; no launch has reached its admission check.
        publisher.updateModulatedRates(stored = DsdRate.DSD128, cap = DsdRate.DSD64)
        assertEquals(
            listOf(unitAbsent, rate, watchPending, loopPending, admissionAbsent),
            modulationSectionGroupsFor(publisher.diagnostics.value),
        )

        // A launch is refused at admission: it publishes its record, then fails before any adoption.
        publisher.updateModulatorAdmission(refused)
        assertNull(publisher.diagnostics.value.render)
        assertEquals(
            listOf(unitAbsent, rate, watchPending, loopPending, admissionGroup("COST_STARVATION", dash)),
            modulationSectionGroupsFor(publisher.diagnostics.value),
        )

        // The next launch is admitted: its own record is published, then its session is adopted. The
        // watch has not published.
        publisher.updateModulatorAdmission(admittedFirst)
        publisher.adoptModulated()
        assertNull(publisher.diagnostics.value.modulatorWatch)
        assertEquals(
            listOf(unit, rate, watchPending, loopPending, admissionGroup("HEALTHY", "812 ms")),
            modulationSectionGroupsFor(publisher.diagnostics.value),
        )

        // The watch publishes (2 500 000 000 ns span -> 2500 ms).
        publisher.updateModulatorWatch(
            verdict = "HEALTHY", gated = false, samples = 25, spanNanos = 2_500_000_000L,
            busyFraction = 0.4567, decoderShare = 0.1234, overloads = 2L, clips = 17L, nonFinite = 0L,
        )
        assertEquals(
            listOf(unit, rate, watchPublished, loopPublished, admissionGroup("HEALTHY", "812 ms")),
            modulationSectionGroupsFor(publisher.diagnostics.value),
        )

        // A cold-start transition nulls the render but not the watch: the watch stays published
        // (the export reads it) but the rows withhold it, so the unit, watch and loop-event rows all
        // read "—" and the prior run's reading is not shown as the current one.
        publisher.clearSourceRenderForTransition()
        assertNotNull("the transition clear leaves the watch published", publisher.diagnostics.value.modulatorWatch)
        assertEquals(
            listOf(unitAbsent, rate, watchPending, loopPending, admissionGroup("HEALTHY", "812 ms")),
            modulationSectionGroupsFor(publisher.diagnostics.value),
        )

        // Production order at a cold start: the tap-time clear above, then the prior session's
        // teardown (SessionLifecycleManager.cleanupSessionState -> resetSession) before the next
        // launch. The watch goes with the old session; the rates and the record stay.
        publisher.resetSession()
        assertNull("the prior session's teardown clears the watch", publisher.diagnostics.value.modulatorWatch)
        assertEquals(
            listOf(unitAbsent, rate, watchPending, loopPending, admissionGroup("HEALTHY", "812 ms")),
            modulationSectionGroupsFor(publisher.diagnostics.value),
        )

        // The next launch is admitted: its own record replaces the retained one, then its session
        // is adopted. The watch rows read "—" until the new session's watch publishes, never the
        // old session's last reading.
        publisher.updateModulatorAdmission(admittedSecond)
        publisher.adoptModulated()
        assertNull(publisher.diagnostics.value.modulatorWatch)
        assertEquals(
            listOf(unit, rate, watchPending, loopPending, admissionGroup("HEALTHY", "790 ms")),
            modulationSectionGroupsFor(publisher.diagnostics.value),
        )
        publisher.updateModulatorWatch(
            verdict = "HEALTHY", gated = false, samples = 25, spanNanos = 2_500_000_000L,
            busyFraction = 0.4567, decoderShare = 0.1234, overloads = 2L, clips = 17L, nonFinite = 0L,
        )
        assertEquals(
            listOf(unit, rate, watchPublished, loopPublished, admissionGroup("HEALTHY", "790 ms")),
            modulationSectionGroupsFor(publisher.diagnostics.value),
        )

        // Teardown: the watch and the render go; the rates and the admission record stay.
        publisher.resetSession()
        val afterReset = publisher.diagnostics.value
        assertNull("resetSession clears the watch", afterReset.modulatorWatch)
        assertNull("resetSession clears the render", afterReset.render)
        assertSame("the admission record survives", admittedSecond, afterReset.modulatorAdmission)
        assertEquals(
            listOf(unitAbsent, rate, watchPending, loopPending, admissionGroup("HEALTHY", "790 ms")),
            modulationSectionGroupsFor(afterReset),
        )

        // A later launch is refused: its record overwrites the retained one, and nothing is adopted.
        publisher.updateModulatorAdmission(refusedLater)
        assertEquals(
            listOf(unitAbsent, rate, watchPending, loopPending, admissionGroup("COST_STARVATION", "650 ms")),
            modulationSectionGroupsFor(publisher.diagnostics.value),
        )
    }
}
